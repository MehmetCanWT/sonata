//! Backend command dispatcher and pure queue/playlist/lyrics helper functions.
//!
//! 1. **Command Routing (`handle_command`)**: processes `BackendCmd` messages across navigation,
//!    playback, DSP settings, playlists, downloads, local scanning, servers, and Connect.
//! 2. **Validation & Sync Helpers**: `filter_playable_tracks_for_mode*`, `apply_lyrics_offset_update`,
//!    `validate_save_queue_as_playlist`, `format_dedup_status`, and `sync_personal_playlists_state`.

use super::types::{can_play_track_in_mode, BackendCmd, InternalEvent, NavTarget, UiWindowCmd};
use super::BackendEngine;
use sonata_core::cache::enforce_media_cache_limit_async;
use sonata_core::playlists::{PersonalPlaylist, PERSONAL_PLAYLIST_ID_PREFIX};
use sonata_core::providers::local::LocalScanResult;
use sonata_core::providers::{ProviderSource, Track};
use sonata_core::redaction::sensitive_text;
use sonata_runtime::config::{sanitize_audio_device, sanitize_crossfade_secs, AppConfig};
use sonata_runtime::player::{ListenTelemetryController, LyricsOffsetAction, SessionCommand};
use std::collections::HashSet;
use std::path::PathBuf;
use std::sync::atomic::Ordering;
use std::time::{Duration, Instant};

#[cfg(test)]
pub(crate) fn filter_playable_tracks_for_mode(
    tracks: Vec<Track>,
    start_index: usize,
    personal_only_mode: bool,
    downloaded_track_ids: &HashSet<String>,
) -> Result<(Vec<Track>, usize), &'static str> {
    filter_playable_tracks_for_mode_for(
        tracks,
        start_index,
        personal_only_mode,
        downloaded_track_ids,
        sonata_runtime::i18n::AppLanguage::En,
    )
}

pub(crate) fn filter_playable_tracks_for_mode_for(
    tracks: Vec<Track>,
    start_index: usize,
    personal_only_mode: bool,
    downloaded_track_ids: &HashSet<String>,
    lang: sonata_runtime::i18n::AppLanguage,
) -> Result<(Vec<Track>, usize), &'static str> {
    let s = sonata_runtime::i18n::strings(lang);
    if tracks.is_empty() {
        return Err(s.no_tracks_to_play);
    }
    if !personal_only_mode {
        return Ok((tracks.clone(), start_index.min(tracks.len() - 1)));
    }
    if let Some(clicked) = tracks.get(start_index) {
        if !can_play_track_in_mode(clicked, true, downloaded_track_ids.contains(&clicked.id)) {
            return Err(s.personal_only_streaming_disabled);
        }
    }
    let target_id = tracks.get(start_index).map(|t| t.id.clone());
    let indexed: Vec<(usize, Track)> = tracks
        .into_iter()
        .enumerate()
        .filter(|(_, t)| can_play_track_in_mode(t, true, downloaded_track_ids.contains(&t.id)))
        .collect();
    if indexed.is_empty() {
        return Err(s.personal_only_no_playable);
    }
    let remapped = indexed
        .iter()
        .position(|(orig_idx, _)| *orig_idx == start_index)
        .or_else(|| {
            target_id
                .as_deref()
                .and_then(|id| indexed.iter().position(|(_, t)| t.id == id))
        })
        .unwrap_or(0);
    let filtered = indexed.into_iter().map(|(_, t)| t).collect();
    Ok((filtered, remapped))
}

// LyricsOffsetAction and lyrics offset persistence are owned by `sonata_runtime::player::TrackMediaLoader`.

pub(crate) fn validate_save_queue_as_playlist(
    queue: &[Track],
    name: &str,
    lang: sonata_runtime::i18n::AppLanguage,
) -> Result<(String, Vec<Track>), String> {
    let s = sonata_runtime::i18n::strings(lang);
    if queue.is_empty() {
        return Err(s.queue_save_empty_err.to_string());
    }
    let clean = name.trim();
    if clean.is_empty() {
        return Err(s.queue_save_name_empty_err.to_string());
    }
    Ok((clean.to_string(), queue.to_vec()))
}

pub(crate) fn format_dedup_status(
    lang: sonata_runtime::i18n::AppLanguage,
    playlist_name: &str,
    removed: usize,
) -> String {
    let s = sonata_runtime::i18n::strings(lang);
    if removed == 0 {
        s.playlist_dedup_none.to_string()
    } else {
        format!(
            "{}: {} ({removed})",
            s.playlist_dedup_removed, playlist_name
        )
    }
}

pub(crate) fn sync_personal_playlists_state(
    personal_playlists: &mut Vec<PersonalPlaylist>,
    open_playlist_id: Option<&str>,
    playlist_heading: &mut String,
    playlist_cover_url: &mut Option<String>,
    playlist_tracks: &mut Vec<Track>,
    loaded: Vec<PersonalPlaylist>,
) {
    *personal_playlists = loaded;
    if let Some(pid) = open_playlist_id {
        if pid.starts_with(PERSONAL_PLAYLIST_ID_PREFIX) {
            if let Some(pl) = personal_playlists.iter().find(|p| p.id == pid) {
                *playlist_heading = pl.name.clone();
                *playlist_cover_url = pl.tracks.iter().find_map(|t| t.thumbnail_url.clone());
                *playlist_tracks = pl.tracks.clone();
            }
        }
    }
}

impl BackendEngine {
    fn update_lyrics_offset(&mut self, action: LyricsOffsetAction) {
        let track_id = self.current_track().map(|t| t.id.clone());
        let video_mode = self.published.playback.video_mode;
        let lang = self.published.config.language;
        let cache_db = self.cache_db.clone();
        let Some(update) = self.media_loader.update_lyrics_offset(
            cache_db,
            track_id.as_deref(),
            video_mode,
            action,
            lang,
        ) else {
            if self.published.lyrics.lyrics_offset_ms != 0 {
                self.published.lyrics.mutate(|l| l.lyrics_offset_ms = 0);
            }
            return;
        };
        self.published
            .lyrics
            .mutate(|l| l.lyrics_offset_ms = update.offset_ms);
        self.published
            .status
            .mutate(|st| st.status_line = update.status_line);
        self.listen_telemetry.invalidate_lyrics_export();
        self.export_now_playing();
    }

    pub(super) async fn handle_command(&mut self, cmd: BackendCmd) {
        match cmd {
            BackendCmd::Navigate { target } => {
                self.published
                    .status
                    .mutate(|st| st.active_nav = target.clone());
                match target {
                    NavTarget::Home
                        if !self.published.config.personal_only_mode
                            && self.published.home.home_shelves.is_empty()
                            && !self.published.home.home_loading =>
                    {
                        self.load_home_feed();
                    }
                    NavTarget::Explore
                        if !self.published.config.personal_only_mode
                            && self.published.explore.explore_shelves.is_empty()
                            && !self.published.explore.explore_loading =>
                    {
                        self.load_explore();
                    }
                    NavTarget::Library => {
                        if !self.published.config.personal_only_mode
                            && self.published.playlists.library_albums.is_empty()
                            && !self.published.playlists.library_extras_loading
                        {
                            self.load_library_extras();
                        }
                        if self.published.config.local_music_enabled
                            && self.published.local.local_scan.tracks.is_empty()
                            && !self.published.local.local_scanning
                        {
                            self.scan_local_music();
                        }
                        if self.published.servers.active_server_id.is_some()
                            && self.published.servers.server_libraries.is_empty()
                            && self.published.servers.server_playlists.is_empty()
                            && self.published.servers.server_albums.is_empty()
                            && !self.published.servers.server_loading
                        {
                            if let Some(sid) = self.published.servers.active_server_id.clone() {
                                self.load_server_browse(sid, None, None);
                            }
                        }
                    }
                    NavTarget::History
                        if !self.published.config.personal_only_mode
                            && self.published.history.history_tracks.is_empty() =>
                    {
                        self.load_listening_history();
                    }
                    NavTarget::Stats => {
                        self.refresh_listening_stats(self.published.stats.stats_window);
                    }
                    NavTarget::Radio
                        if !self.published.config.personal_only_mode
                            && self.published.radio.radio_shelves.is_empty()
                            && !self.published.radio.radio_loading =>
                    {
                        self.load_radio_mixes();
                    }
                    NavTarget::Playlist { id: pl_id } => {
                        if pl_id.starts_with(PERSONAL_PLAYLIST_ID_PREFIX) {
                            if let Some(pl) = self
                                .published
                                .playlists
                                .personal_playlists
                                .iter()
                                .find(|p| p.id == pl_id)
                                .cloned()
                            {
                                let s =
                                    sonata_runtime::i18n::strings(self.published.config.language);
                                let thumb = pl.tracks.iter().find_map(|t| t.thumbnail_url.clone());
                                self.open_collection(
                                    pl.id,
                                    pl.name,
                                    s.personal_playlists.to_string(),
                                    thumb,
                                    true,
                                    false,
                                )
                                .await;
                            }
                        } else if let Some(pl) = self
                            .published
                            .playlists
                            .ytm_playlists
                            .iter()
                            .find(|p| p.id == pl_id)
                            .cloned()
                        {
                            let s = sonata_runtime::i18n::strings(self.published.config.language);
                            let subtitle = match pl.source {
                                ProviderSource::YouTubeMusic => {
                                    if sonata_core::providers::is_liked_songs_playlist_id(&pl.id) {
                                        s.ytm_liked_subtitle.to_string()
                                    } else {
                                        s.ytm_playlist_subtitle.to_string()
                                    }
                                }
                                other => other.display_name().to_string(),
                            };
                            self.open_collection(
                                pl.id,
                                pl.name,
                                subtitle,
                                pl.thumbnail_url,
                                true,
                                false,
                            )
                            .await;
                        }
                    }
                    NavTarget::Artist { id } => {
                        if let Some(name) = id.strip_prefix("name:") {
                            self.open_artist_by_name(name.to_string());
                        } else {
                            self.open_artist(id);
                        }
                    }
                    NavTarget::Album { id } => {
                        self.open_album(Some(id), String::new(), String::new(), None)
                            .await;
                    }
                    NavTarget::MoodCategory {
                        title,
                        browse_id,
                        params,
                    } => {
                        self.open_mood_category(title, browse_id, params);
                    }
                    _ => {}
                }
            }
            BackendCmd::OpenCollection {
                id,
                title,
                subtitle,
                thumbnail_url,
                editable,
            } => {
                self.open_collection(id, title, subtitle, thumbnail_url, editable, false)
                    .await;
            }
            BackendCmd::OpenArtist { id } => self.open_artist(id),
            BackendCmd::OpenArtistByName { name } => self.open_artist_by_name(name),
            BackendCmd::OpenAlbum {
                album_id,
                title,
                artist,
                thumbnail_url,
            } => {
                self.open_album(album_id, title, artist, thumbnail_url)
                    .await;
            }
            BackendCmd::OpenMoodCategory {
                title,
                browse_id,
                params,
            } => self.open_mood_category(title, browse_id, params),
            BackendCmd::OpenMoodByTitle { title } => self.open_mood_by_title(title),
            BackendCmd::OpenShelfDetail { shelf } => {
                let title = shelf.title.clone();
                self.published
                    .status
                    .mutate(|st| st.active_nav = NavTarget::ShelfDetail { title });
                self.published
                    .explore
                    .mutate(|ex| ex.shelf_detail = Some(shelf));
            }
            BackendCmd::SelectHomeChip { chip } => {
                self.load_home_with_chip(chip);
            }
            BackendCmd::RefreshActivePlaylist => {
                if let Some(id) = self.published.detail.playlist_id.clone() {
                    let heading = self.published.detail.playlist_heading.clone();
                    let subtitle = self.published.detail.playlist_subtitle.clone();
                    let cover = self.published.detail.playlist_cover_url.clone();
                    let editable = self.published.detail.playlist_editable;
                    self.open_collection(id, heading, subtitle, cover, editable, true)
                        .await;
                }
            }
            BackendCmd::RefreshHome => {
                self.load_home_with_chip(self.published.home.active_home_chip.clone());
                self.load_listening_history();
            }
            BackendCmd::RefreshExplore => {
                self.load_explore();
            }
            BackendCmd::RefreshRadio => {
                self.load_radio_mixes();
            }
            BackendCmd::RefreshLibrary => {
                self.refresh_account();
                self.load_library_extras();
                self.refresh_downloads();
                if let Some(sid) = self.published.servers.active_server_id.clone() {
                    let folder = self.published.servers.server_current_folder.clone();
                    self.load_server_browse(sid, None, folder);
                }
            }
            BackendCmd::RefreshHistory => {
                self.load_listening_history();
            }
            BackendCmd::StartTrackRadio { track } => {
                self.start_track_radio(track);
            }
            BackendCmd::StartQuickRadio => {
                self.start_quick_radio();
            }
            BackendCmd::RefreshAccount => {
                self.refresh_account();
            }
            BackendCmd::SignInWithBrowser { browser_id } => {
                self.start_sign_in(browser_id);
            }
            BackendCmd::ClearSignInError => {
                if self.published.auth.sign_in_error.is_some() {
                    self.published.auth.mutate(|a| a.sign_in_error = None);
                }
            }
            BackendCmd::SignOut => {
                self.sign_out().await;
            }
            BackendCmd::SetActiveProvider { provider } => {
                self.set_active_provider(provider).await;
            }
            BackendCmd::SignOutProvider { provider } => {
                self.sign_out_provider(provider).await;
            }
            BackendCmd::SignInDeezerArl { arl } => {
                self.sign_in_deezer_arl(arl);
            }
            BackendCmd::SignInQobuzCredentials {
                email_or_username,
                password,
            } => {
                self.sign_in_qobuz_credentials(email_or_username, password);
            }
            BackendCmd::SignInQobuzToken { token } => {
                self.sign_in_qobuz_token(token);
            }
            BackendCmd::StartTidalDeviceAuth => {
                self.start_tidal_device_auth();
            }
            BackendCmd::PollTidalDeviceAuth { device_code } => {
                self.poll_tidal_device_auth(device_code);
            }
            BackendCmd::CancelTidalDeviceAuth => {
                self.published.auth.mutate(|a| a.tidal_device_auth = None);
            }
            BackendCmd::SetAudioQuality { tier } => {
                self.published.config.mutate(|c| c.audio_quality = tier);
                self.save_config_async();
                self.resolver.set_quality_tier(tier).await;
                self.published.status.mutate(|st| {
                    st.status_line = format!("Audio quality: {}", tier.display_label())
                });
            }
            BackendCmd::SelectLyricsProvider { provider_id } => {
                self.select_lyrics_provider(&provider_id);
            }
            BackendCmd::SetLyricsProviderOrder { order } => {
                self.set_lyrics_provider_order(order);
            }
            BackendCmd::SetAutoUpgradeDownloadsToFlac { enabled } => {
                self.published
                    .config
                    .mutate(|c| c.auto_upgrade_downloads_to_flac = enabled);
                self.save_config_async();
                if enabled {
                    self.upgrade_lossy_downloads().await;
                }
            }
            BackendCmd::UpgradeLossyDownloads => {
                self.upgrade_lossy_downloads().await;
            }
            BackendCmd::SetSmartSyncIntervalHours { hours } => {
                let snapped = sonata_runtime::config::sanitize_smart_sync_interval_hours(hours);
                self.published
                    .config
                    .mutate(|c| c.smart_sync_interval_hours = snapped);
                self.save_config_async();
                self.published.status.mutate(|st| {
                    st.status_line = format!("Smart offline sync interval: {snapped}h");
                });
            }
            BackendCmd::SetActiveUserCounterEnabled { enabled } => {
                self.published
                    .config
                    .mutate(|c| c.active_user_counter_enabled = enabled);
                self.save_config_async();
                if enabled {
                    sonata_runtime::active_users::spawn_heartbeat(
                        self.http.clone(),
                        self.paths.clone(),
                        true,
                        "desktop",
                        env!("CARGO_PKG_VERSION"),
                    );
                }
            }
            BackendCmd::DeleteRemotePlaylist { playlist_id } => {
                self.delete_remote_playlist(playlist_id);
            }
            BackendCmd::ToggleFollowArtist {
                channel_id,
                subscribe,
            } => {
                self.toggle_follow_artist(channel_id, subscribe);
            }
            BackendCmd::FetchSearchSuggestions { query } => {
                self.fetch_search_suggestions(&query);
            }
            BackendCmd::Search { query } => {
                self.execute_search(&query);
            }
            BackendCmd::PlayTracks {
                tracks,
                start_index,
                shuffle,
            } => {
                if tracks.is_empty() {
                    return;
                }
                let (mut tracks, remapped_start) = match filter_playable_tracks_for_mode_for(
                    tracks,
                    start_index,
                    self.published.config.personal_only_mode,
                    &self.published.downloads.downloaded_track_ids,
                    self.published.config.language,
                ) {
                    Ok(res) => res,
                    Err(msg) => {
                        self.published
                            .status
                            .mutate(|st| st.status_line = msg.to_string());
                        return;
                    }
                };
                for t in &mut tracks {
                    self.hydrate_self_hosted_track_art(t);
                }
                self.active_queue_playlist_id = match self.published.status.active_nav {
                    NavTarget::Playlist { ref id } => Some(id.clone()),
                    NavTarget::Album { ref id } => Some(id.clone()),
                    _ => None,
                };
                let idx = if shuffle {
                    self.published.playback.mutate(|p| p.shuffle = true);
                    self.published.config.mutate(|c| c.shuffle = true);
                    self.save_config_async();
                    let _ = self.session.send(SessionCommand::SetShuffle(true)).await;
                    let nanos = std::time::SystemTime::now()
                        .duration_since(std::time::UNIX_EPOCH)
                        .map(|d| d.subsec_nanos() as usize)
                        .unwrap_or(0);
                    nanos % tracks.len()
                } else {
                    remapped_start.min(tracks.len() - 1)
                };
                let _ = self
                    .session
                    .send(SessionCommand::PlayQueue {
                        tracks,
                        start_index: idx,
                        push_history: false,
                    })
                    .await;
            }
            BackendCmd::PlayQueueIndex { index } => {
                if self.published.config.personal_only_mode {
                    if let Some(tr) = self.published.queue.queue.get(index) {
                        if !can_play_track_in_mode(
                            tr,
                            true,
                            self.published
                                .downloads
                                .downloaded_track_ids
                                .contains(&tr.id),
                        ) {
                            let s = sonata_runtime::i18n::strings(self.published.config.language);
                            self.published.status.mutate(|st| {
                                st.status_line = s.personal_only_streaming_disabled.to_string();
                            });
                            return;
                        }
                    }
                }
                let _ = self
                    .session
                    .send(SessionCommand::PlayIndex {
                        index,
                        push_history: true,
                    })
                    .await;
            }
            BackendCmd::PlayTrackNext { track } => {
                if !can_play_track_in_mode(
                    &track,
                    self.published.config.personal_only_mode,
                    self.published
                        .downloads
                        .downloaded_track_ids
                        .contains(&track.id),
                ) {
                    let s = sonata_runtime::i18n::strings(self.published.config.language);
                    self.published.status.mutate(|st| {
                        st.status_line = s.personal_only_streaming_disabled.to_string();
                    });
                    return;
                }
                let mut track = track;
                self.hydrate_self_hosted_track_art(&mut track);
                let _ = self
                    .session
                    .send(SessionCommand::PlayTrackNext(track))
                    .await;
            }
            BackendCmd::AddTrackToQueue { track } => {
                if !can_play_track_in_mode(
                    &track,
                    self.published.config.personal_only_mode,
                    self.published
                        .downloads
                        .downloaded_track_ids
                        .contains(&track.id),
                ) {
                    let s = sonata_runtime::i18n::strings(self.published.config.language);
                    self.published.status.mutate(|st| {
                        st.status_line = s.personal_only_streaming_disabled.to_string();
                    });
                    return;
                }
                let mut track = track;
                self.hydrate_self_hosted_track_art(&mut track);
                let _ = self
                    .session
                    .send(SessionCommand::AddTrackToQueue(track))
                    .await;
            }
            BackendCmd::RemoveFromQueue { index } => {
                let _ = self
                    .session
                    .send(SessionCommand::RemoveFromQueue(index))
                    .await;
            }
            BackendCmd::MoveQueueItem { from, to } => {
                let _ = self
                    .session
                    .send(SessionCommand::MoveQueueItem { from, to })
                    .await;
            }
            BackendCmd::ClearQueue => {
                let _ = self.session.send(SessionCommand::ClearQueue).await;
            }
            BackendCmd::ShuffleQueue => {
                let _ = self.session.send(SessionCommand::ShuffleQueue).await;
            }
            BackendCmd::TogglePause => {
                let _ = self.session.send(SessionCommand::TogglePause).await;
            }
            BackendCmd::SetPaused { paused } => {
                let _ = self.session.send(SessionCommand::SetPaused(paused)).await;
            }
            BackendCmd::Stop => {
                let _ = self.session.send(SessionCommand::Stop).await;
            }
            BackendCmd::NextTrack => {
                let _ = self.session.send(SessionCommand::Next).await;
            }
            BackendCmd::PrevTrack => {
                let _ = self
                    .session
                    .send(SessionCommand::Previous {
                        restart_if_after_secs: Some(4.0),
                    })
                    .await;
            }
            BackendCmd::SeekAbsolute { secs } => {
                let _ = self.session.send(SessionCommand::SeekAbsolute(secs)).await;
            }
            BackendCmd::SeekRelative { secs } => {
                let _ = self.session.send(SessionCommand::SeekRelative(secs)).await;
            }
            BackendCmd::SetVolume { volume } => {
                let clamped = volume.min(100);
                self.published.playback.mutate(|p| {
                    p.muted = false;
                    p.volume = clamped;
                });
                self.published.config.mutate(|c| c.volume = clamped);
                self.config_dirty = true;
                let _ = self.session.send(SessionCommand::SetVolume(clamped)).await;
            }
            BackendCmd::ToggleMute => {
                let muted = self.published.playback.mutate(|p| {
                    p.muted = !p.muted;
                    p.muted
                });
                let _ = self.session.send(SessionCommand::SetMuted(muted)).await;
                let s = sonata_runtime::i18n::strings(self.published.config.language);
                let vol = self.published.config.volume;
                self.published.status.mutate(|st| {
                    st.status_line = if muted {
                        s.audio_muted.to_string()
                    } else {
                        format!("{}: {}%", s.volume_label, vol)
                    };
                });
            }
            BackendCmd::ToggleShuffle => {
                let next_shuffle = self.published.playback.mutate(|p| {
                    p.shuffle = !p.shuffle;
                    p.shuffle
                });
                self.published.config.mutate(|c| c.shuffle = next_shuffle);
                self.save_config_async();
                let _ = self
                    .session
                    .send(SessionCommand::SetShuffle(next_shuffle))
                    .await;
                let s = sonata_runtime::i18n::strings(self.published.config.language);
                self.published.status.mutate(|st| {
                    st.status_line = format!(
                        "{}: {}",
                        s.shuffle,
                        if next_shuffle { s.on_label } else { s.off }
                    );
                });
            }
            BackendCmd::SetShuffle { shuffle } => {
                self.published.playback.mutate(|p| p.shuffle = shuffle);
                self.published.config.mutate(|c| c.shuffle = shuffle);
                self.save_config_async();
                let _ = self.session.send(SessionCommand::SetShuffle(shuffle)).await;
            }
            BackendCmd::CycleRepeat => {
                let next = self.published.playback.mutate(|p| {
                    let next = p.repeat.next();
                    p.repeat = next;
                    next
                });
                self.published.config.mutate(|c| c.repeat_mode = next);
                self.save_config_async();
                let _ = self.session.send(SessionCommand::SetRepeat(next)).await;
                let lang = self.published.config.language;
                let s = sonata_runtime::i18n::strings(lang);
                self.published.status.mutate(|st| {
                    st.status_line = format!(
                        "{}: {}",
                        s.repeat,
                        sonata_runtime::i18n::repeat_mode_label(lang, next)
                    );
                });
            }
            BackendCmd::SetRepeat { mode } => {
                self.published.playback.mutate(|p| p.repeat = mode);
                self.published.config.mutate(|c| c.repeat_mode = mode);
                self.save_config_async();
                let _ = self.session.send(SessionCommand::SetRepeat(mode)).await;
            }
            BackendCmd::ToggleAutoplay => {
                let autoplay = self.published.config.mutate(|c| {
                    c.autoplay = !c.autoplay;
                    c.autoplay
                });
                self.save_config_async();
                let s = sonata_runtime::i18n::strings(self.published.config.language);
                self.published.status.mutate(|st| {
                    st.status_line = if autoplay {
                        s.autoplay_on.to_string()
                    } else {
                        s.autoplay_off.to_string()
                    };
                });
            }
            BackendCmd::ToggleHiFi => {
                let hifi = self.published.config.mutate(|c| {
                    c.hifi_substitution = !c.hifi_substitution;
                    c.hifi_substitution
                });
                self.save_config_async();
                let _ = self
                    .session
                    .send(SessionCommand::UpdatePolicy {
                        policy: self.session_policy(),
                        trigger_upgrade: hifi,
                    })
                    .await;
                let s = sonata_runtime::i18n::strings(self.published.config.language);
                self.published.status.mutate(|st| {
                    st.status_line = format!(
                        "{}: {}",
                        s.hifi_upgrade,
                        if hifi { s.enabled } else { s.disabled }
                    );
                });
            }
            BackendCmd::ToggleJioSaavn => {
                let jio = self.published.config.mutate(|c| {
                    c.jiosaavn_enabled = !c.jiosaavn_enabled;
                    c.jiosaavn_enabled
                });
                let effective = self.published.config.effective_jiosaavn_enabled();
                self.resolver
                    .update_profile(|profile| profile.jiosaavn_enabled = effective);
                self.save_config_async();
                let _ = self
                    .session
                    .send(SessionCommand::UpdatePolicy {
                        policy: self.session_policy(),
                        trigger_upgrade: effective,
                    })
                    .await;
                let personal_only = self.published.config.personal_only_mode;
                let s = sonata_runtime::i18n::strings(self.published.config.language);
                self.published.status.mutate(|st| {
                    st.status_line = format!(
                        "{}: {}",
                        s.jiosaavn_module,
                        if personal_only && jio {
                            s.saved_on_paused_personal
                        } else if jio {
                            s.enabled
                        } else {
                            s.disabled
                        }
                    );
                });
            }
            BackendCmd::TogglePersonalOnlyMode => {
                let personal_only = self.published.config.mutate(|c| {
                    c.personal_only_mode = !c.personal_only_mode;
                    c.personal_only_mode
                });
                let effective_jio = self.published.config.effective_jiosaavn_enabled();
                self.resolver
                    .update_profile(|profile| profile.jiosaavn_enabled = effective_jio);
                self.save_config_async();
                let _ = self
                    .session
                    .send(SessionCommand::UpdatePolicy {
                        policy: self.session_policy(),
                        trigger_upgrade: false,
                    })
                    .await;
                let s = sonata_runtime::i18n::strings(self.published.config.language);
                if personal_only {
                    self.published
                        .playback
                        .mutate(|p| p.motion_cover_path = None);
                    self.published.home.mutate(|h| h.home_loading = false);
                    self.published
                        .explore
                        .mutate(|ex| ex.explore_loading = false);
                    self.published.radio.mutate(|r| r.radio_loading = false);
                    self.published
                        .playlists
                        .mutate(|pl| pl.library_extras_loading = false);
                    self.prefetched_autoplay_seed = None;
                    self.prefetched_autoplay_tracks.clear();
                    if let Some(cur) = self.current_track() {
                        if !can_play_track_in_mode(
                            cur,
                            true,
                            self.published
                                .downloads
                                .downloaded_track_ids
                                .contains(&cur.id),
                        ) {
                            let _ = self.session.send(SessionCommand::Stop).await;
                        }
                    }
                    self.published.status.mutate(|st| {
                        st.status_line = s.personal_only_enabled_preserved.to_string();
                    });
                } else {
                    self.published
                        .status
                        .mutate(|st| st.status_line = s.streaming_restored.to_string());
                    if !self.ytm.is_authenticated() {
                        if let Some(browser_id) = self.published.config.desktop_ytm_browser.clone()
                        {
                            self.start_sign_in(browser_id);
                        } else {
                            self.load_home_feed();
                            self.load_explore();
                            self.load_radio_mixes();
                        }
                    } else {
                        self.load_home_feed();
                        self.load_explore();
                        self.load_radio_mixes();
                        self.load_library_extras();
                        self.load_listening_history();
                    }
                }
            }
            BackendCmd::SetAutoDownloadLiked { enabled } => {
                if self.published.config.auto_download_liked != enabled {
                    self.published
                        .config
                        .mutate(|c| c.auto_download_liked = enabled);
                    self.save_config_async();
                }
                let s = sonata_runtime::i18n::strings(self.published.config.language);
                self.published.status.mutate(|st| {
                    st.status_line = format!(
                        "{}: {}",
                        s.auto_download_liked,
                        if enabled { s.enabled } else { s.disabled }
                    );
                });
                if enabled {
                    self.trigger_auto_download_liked_sync().await;
                } else {
                    if let Some(handle) = self
                        .collection_download_tasks
                        .remove(sonata_runtime::downloads::LIKED_MUSIC_COLLECTION_ID)
                    {
                        handle.abort();
                    }
                    self.published.downloads.mutate(|d| {
                        d.synced_collection_ids
                            .remove(sonata_runtime::downloads::LIKED_MUSIC_COLLECTION_ID);
                    });
                }
            }
            BackendCmd::ToggleLocalMusicEnabled => {
                let enabled = self.published.config.mutate(|c| {
                    c.local_music_enabled = !c.local_music_enabled;
                    c.local_music_enabled
                });
                self.save_config_async();
                if enabled {
                    self.scan_local_music();
                } else {
                    self.local_scan_req_id = self.local_scan_req_id.wrapping_add(1);
                    self.published.local.mutate(|l| {
                        l.local_scanning = false;
                        l.local_scan = LocalScanResult::default();
                    });
                    let s = sonata_runtime::i18n::strings(self.published.config.language);
                    self.published
                        .status
                        .mutate(|st| st.status_line = s.local_music_disabled.to_string());
                }
            }
            BackendCmd::AddLocalMusicDir { path } => {
                let trimmed = path.to_string_lossy().trim().to_string();
                if !trimmed.is_empty() {
                    let dir = PathBuf::from(trimmed);
                    if !self.published.config.local_music_dirs.contains(&dir) {
                        self.published
                            .config
                            .mutate(|c| c.local_music_dirs.push(dir.clone()));
                        self.save_config_async();
                    }
                    let _ = self.win_tx.send(UiWindowCmd::AllowAssetDir(dir));
                    self.scan_local_music();
                }
            }
            BackendCmd::RemoveLocalMusicDir { path } => {
                self.published
                    .config
                    .mutate(|c| c.local_music_dirs.retain(|d| d != &path));
                self.save_config_async();
                if self.published.config.local_music_enabled {
                    self.scan_local_music();
                }
            }
            BackendCmd::ScanLocalMusic => {
                self.scan_local_music();
            }
            BackendCmd::ToggleAttributePersonalToYtm => {
                let scrobble = self.published.config.mutate(|c| {
                    c.scrobble_servers_to_ytm = !c.scrobble_servers_to_ytm;
                    c.scrobble_servers_to_ytm
                });
                self.save_config_async();
                let s = sonata_runtime::i18n::strings(self.published.config.language);
                self.published.status.mutate(|st| {
                    st.status_line = format!(
                        "{}: {}",
                        s.attribute_personal_to_ytm,
                        if scrobble { s.enabled } else { s.disabled }
                    );
                });
            }
            BackendCmd::StepCacheLimit { up } => {
                let gb = self.published.config.mutate(|c| {
                    c.cache_limit_gb = AppConfig::step_cache_limit_gb(c.cache_limit_gb, up);
                    c.cache_limit_gb
                });
                self.save_config_async();
                let limit_bytes = self.published.config.cache_limit_bytes();
                self.cache_limit_bytes.store(limit_bytes, Ordering::Relaxed);
                self.resolver
                    .update_profile(|profile| profile.cache_limit_bytes = limit_bytes);
                if let Some(cache) = self.cache_db.clone() {
                    let enabled = gb > 0;
                    tokio::task::spawn_blocking(move || {
                        cache.set_enabled(enabled);
                    });
                }
                let _ = self
                    .session
                    .send(SessionCommand::UpdatePolicy {
                        policy: self.session_policy(),
                        trigger_upgrade: false,
                    })
                    .await;
                let paths = self.paths.clone();
                tokio::spawn(async move {
                    enforce_media_cache_limit_async(paths, limit_bytes).await;
                });
                let lang = self.published.config.language;
                let s = sonata_runtime::i18n::strings(lang);
                self.published.status.mutate(|st| {
                    st.status_line = if gb == 0 {
                        s.cache_disabled_cleanup.to_string()
                    } else {
                        format!(
                            "{}: {}",
                            s.cache_limit,
                            AppConfig::cache_limit_label_for(lang, gb)
                        )
                    };
                });
            }
            BackendCmd::ToggleMotionCovers => {
                let motion = self.published.config.mutate(|c| {
                    c.motion_covers = !c.motion_covers;
                    c.motion_covers
                });
                self.save_config_async();
                if !motion {
                    self.published
                        .playback
                        .mutate(|p| p.motion_cover_path = None);
                } else {
                    self.media_loader.clear_motion_cover_negative_cache();
                    self.start_cover_enrichment();
                }
                let s = sonata_runtime::i18n::strings(self.published.config.language);
                self.published.status.mutate(|st| {
                    st.status_line = format!(
                        "{}: {}",
                        s.motion_covers,
                        if motion { s.enabled } else { s.disabled }
                    );
                });
            }
            BackendCmd::ToggleReduceMotion => {
                let reduce = self.published.config.mutate(|c| {
                    c.reduce_motion = !c.reduce_motion;
                    c.reduce_motion
                });
                self.save_config_async();
                let s = sonata_runtime::i18n::strings(self.published.config.language);
                self.published.status.mutate(|st| {
                    st.status_line = format!(
                        "{}: {}",
                        s.reduce_motion,
                        if reduce { s.enabled } else { s.disabled }
                    );
                });
            }
            BackendCmd::SetLanguage { language } => {
                if self.published.config.language != language {
                    self.published.config.mutate(|c| c.language = language);
                    self.save_config_async();
                    self.catalog.set_language(language.code()).await;
                    if let Some(db) = self.cache_db.clone() {
                        tokio::task::spawn_blocking(move || {
                            db.invalidate_playlist(None);
                        });
                    }
                    if self.published.config.lyrics_translate {
                        self.published.lyrics.mutate(|l| l.translated_lyrics = None);
                        self.refresh_lyrics_transforms();
                    }
                    self.published.status.touch();
                    self.load_home_feed();
                    self.load_explore();
                    self.load_radio_mixes();
                }
            }
            BackendCmd::SetPlaybackSpeed { speed } => {
                let sanitized = sonata_runtime::config::sanitize_playback_speed(speed);
                self.published
                    .playback
                    .mutate(|p| p.playback_speed = sanitized);
                self.published
                    .config
                    .mutate(|c| c.playback_speed = sanitized);
                self.refresh_bit_transparent_dsp();
                self.save_config_async();
                let _ = self
                    .session
                    .send(SessionCommand::SetPlaybackSpeed(sanitized))
                    .await;
                self.sync_discord_rpc();
                let s = sonata_runtime::i18n::strings(self.published.config.language);
                self.published.status.mutate(|st| {
                    st.status_line = format!("{}: {sanitized:.2}x", s.playback_speed);
                });
            }
            BackendCmd::ToggleSkipSilence => {
                let skip_cfg = self.published.config.mutate(|c| {
                    c.skip_silence = !c.skip_silence;
                    c.skip_silence
                });
                let video_mode = self.published.playback.video_mode;
                self.published
                    .playback
                    .mutate(|p| p.skip_silence = skip_cfg && !video_mode);
                self.refresh_bit_transparent_dsp();
                self.save_config_async();
                let _ = self
                    .session
                    .send(SessionCommand::SetSkipSilence(skip_cfg))
                    .await;
                let s = sonata_runtime::i18n::strings(self.published.config.language);
                self.published.status.mutate(|st| {
                    st.status_line = format!(
                        "{}: {}",
                        s.skip_silence,
                        if skip_cfg { s.enabled } else { s.disabled }
                    );
                });
            }
            BackendCmd::SetSleepTimer { seconds } => {
                let clamped = seconds.filter(|&s| s > 0).map(|s| s.min(86_400));
                self.sleep_timer_deadline =
                    clamped.and_then(|secs| Instant::now().checked_add(Duration::from_secs(secs)));
                let _ = self
                    .session
                    .send(SessionCommand::SetSleepTimer(clamped))
                    .await;
                let lang = self.published.config.language;
                let s = sonata_runtime::i18n::strings(lang);
                self.published.status.mutate(|st| {
                    st.status_line = match clamped {
                        Some(secs) if secs > 0 => {
                            sonata_runtime::i18n::fmt_sleep_timer_set(lang, secs / 60)
                        }
                        _ => s.sleep_timer_off.to_string(),
                    };
                });
            }
            BackendCmd::ToggleLyricsTranslate => {
                let translate = self.published.config.mutate(|c| {
                    c.lyrics_translate = !c.lyrics_translate;
                    c.lyrics_translate
                });
                self.save_config_async();
                if !translate {
                    self.published.lyrics.mutate(|l| l.translated_lyrics = None);
                } else {
                    self.refresh_lyrics_transforms();
                }
                let s = sonata_runtime::i18n::strings(self.published.config.language);
                self.published.status.mutate(|st| {
                    st.status_line = format!(
                        "{}: {}",
                        s.translate_lyrics,
                        if translate { s.enabled } else { s.disabled }
                    );
                });
            }
            BackendCmd::ToggleLyricsRomanize => {
                let romanize = self.published.config.mutate(|c| {
                    c.lyrics_romanize = !c.lyrics_romanize;
                    c.lyrics_romanize
                });
                self.save_config_async();
                if !romanize {
                    self.published.lyrics.mutate(|l| l.romanized_lyrics = None);
                } else {
                    self.refresh_lyrics_transforms();
                }
                let s = sonata_runtime::i18n::strings(self.published.config.language);
                self.published.status.mutate(|st| {
                    st.status_line = format!(
                        "{}: {}",
                        s.romanize_lyrics,
                        if romanize { s.enabled } else { s.disabled }
                    );
                });
            }
            BackendCmd::SetLyricsOffset { offset_ms } => {
                self.update_lyrics_offset(LyricsOffsetAction::Set(offset_ms));
            }
            BackendCmd::StepLyricsOffset { delta_ms } => {
                let current_ms = self.published.lyrics.lyrics_offset_ms;
                self.update_lyrics_offset(LyricsOffsetAction::Step {
                    current_ms,
                    delta_ms,
                });
            }
            BackendCmd::SetVideoMode { enabled } => {
                self.set_video_mode_enabled(enabled).await;
            }
            BackendCmd::SetVideoQuality { quality } => {
                self.apply_video_quality(quality).await;
            }
            BackendCmd::ToggleLike { track } => {
                self.toggle_like_track(track);
            }
            BackendCmd::ToggleSaveAlbum => {
                self.toggle_save_album();
            }
            BackendCmd::ToggleSavePlaylist {
                id,
                title,
                thumbnail_url,
                save,
            } => {
                self.toggle_save_playlist(id, title, thumbnail_url, save);
            }
            BackendCmd::CreateYtmPlaylist { name } => {
                self.create_ytm_playlist(&name);
            }
            BackendCmd::CreatePersonalPlaylist { name } => {
                self.create_personal_playlist(&name);
            }
            BackendCmd::SaveQueueAsPersonalPlaylist { name } => {
                self.save_queue_as_personal_playlist(&name);
            }
            BackendCmd::ImportPersonalPlaylist {
                content,
                fallback_name,
            } => {
                self.import_personal_playlist(content, fallback_name);
            }
            BackendCmd::DeduplicatePersonalPlaylist { id } => {
                self.deduplicate_personal_playlist(&id);
            }
            BackendCmd::ExportPlaylist {
                name,
                tracks,
                format,
            } => {
                self.export_playlist(name, tracks, format);
            }
            BackendCmd::DeletePersonalPlaylist { id } => {
                self.delete_personal_playlist(&id);
            }
            BackendCmd::EditPlaylist {
                playlist_id,
                title,
                description,
                privacy,
                cover_path,
                cover_base64,
                cover_mime,
            } => {
                self.edit_playlist(
                    playlist_id,
                    title,
                    description,
                    privacy,
                    cover_path,
                    cover_base64,
                    cover_mime,
                );
            }
            BackendCmd::ReorderPlaylistTrack {
                playlist_id,
                from_index,
                to_index,
            }
            | BackendCmd::ReorderPersonalPlaylistTrack {
                playlist_id,
                from_index,
                to_index,
            } => {
                self.reorder_playlist_track(&playlist_id, from_index, to_index);
            }
            BackendCmd::AddTrackToPlaylist {
                track,
                playlist_id,
                playlist_name,
            } => {
                self.add_track_to_playlist(track, playlist_id, playlist_name);
            }
            BackendCmd::AddTrackToPersonalPlaylist { track, playlist_id } => {
                self.add_track_to_personal_playlist(track, playlist_id);
            }
            BackendCmd::RemoveTrackFromPlaylist { index } => {
                self.remove_track_from_playlist(index);
            }
            BackendCmd::ClickLinkSpotify => {
                let s = sonata_runtime::i18n::strings(self.published.config.language);
                self.published
                    .status
                    .mutate(|st| st.spotify_notice = Some(s.spotify_preview_notice.to_string()));
            }
            BackendCmd::CheckForUpdates => {
                self.spawn_update_check();
            }
            BackendCmd::RefreshDownloads => {
                self.refresh_downloads();
            }
            BackendCmd::DownloadTrack {
                track,
                collection_id,
                collection_title,
            } => {
                let collection = collection_id.and_then(|cid| {
                    let trimmed = cid.trim().to_string();
                    if trimmed.is_empty() {
                        None
                    } else {
                        Some(sonata_runtime::downloads::DownloadCollectionRef {
                            collection_id: trimmed,
                            title: collection_title
                                .map(|t| t.trim().to_string())
                                .filter(|t| !t.is_empty())
                                .unwrap_or_else(|| track.album.clone()),
                            source: track.source,
                            artwork_url: track.thumbnail_url.clone(),
                            position: 0,
                        })
                    }
                });
                self.download_track(track, collection).await;
            }
            BackendCmd::RemoveDownloadedTrack { track_id } => {
                self.remove_downloaded_track(track_id);
            }
            BackendCmd::DownloadCollection {
                collection_id,
                title,
                source,
                artwork_url,
                tracks,
            } => {
                self.download_collection(collection_id, title, source, artwork_url, tracks)
                    .await;
            }
            BackendCmd::RemoveDownloadedCollection { collection_id } => {
                self.remove_downloaded_collection(collection_id);
            }
            BackendCmd::SetDownloadsDir { path } => {
                self.set_downloads_dir(path).await;
            }
            BackendCmd::StepDownloadsLimit { up } => {
                self.step_downloads_limit(up);
            }
            BackendCmd::ClearAllDownloads => {
                self.clear_all_downloads();
            }
            BackendCmd::ToggleDiscordRpc => {
                let enabled = self.published.config.mutate(|c| {
                    c.discord_rpc_enabled = !c.discord_rpc_enabled;
                    c.discord_rpc_enabled
                });
                self.save_config_async();
                self.discord_rpc
                    .try_update_config(ListenTelemetryController::discord_config_from(
                        &self.published.config,
                    ));
                self.sync_discord_rpc();
                let s = sonata_runtime::i18n::strings(self.published.config.language);
                self.published.status.mutate(|st| {
                    st.status_line = format!(
                        "{}: {}",
                        s.discord_rpc,
                        if enabled { s.enabled } else { s.disabled }
                    );
                });
            }
            BackendCmd::RefreshServers => {
                if let Some(sid) = self.published.servers.active_server_id.clone() {
                    self.load_server_browse(sid, None, None);
                }
                self.probe_all_server_health();
            }
            BackendCmd::SaveServerProfile {
                id,
                name,
                kind,
                base_url,
                username,
                password,
                api_key,
                bearer_token,
                share,
                domain,
                local_mount_path,
                allow_insecure_lan_http,
            } => {
                self.save_server_profile(
                    id,
                    name,
                    kind,
                    base_url,
                    username,
                    password,
                    api_key,
                    bearer_token,
                    share,
                    domain,
                    local_mount_path,
                    allow_insecure_lan_http,
                );
            }
            BackendCmd::TestServerDraft {
                name,
                kind,
                base_url,
                username,
                password,
                api_key,
                bearer_token,
                share,
                domain,
                local_mount_path,
                allow_insecure_lan_http,
            } => {
                self.test_server_draft(
                    name,
                    kind,
                    base_url,
                    username,
                    password,
                    api_key,
                    bearer_token,
                    share,
                    domain,
                    local_mount_path,
                    allow_insecure_lan_http,
                );
            }
            BackendCmd::ProbeServerHealth { id } => {
                self.probe_server_health(id);
            }
            BackendCmd::RunServerSpeedTest { id } => {
                self.run_server_speed_test(id);
            }
            BackendCmd::ToggleServerEnabled { id } => {
                self.toggle_server_enabled(id);
            }
            BackendCmd::RemoveServerProfile { id } => {
                self.remove_server_profile(id);
            }
            BackendCmd::SelectServer {
                server_id,
                library_id,
                folder_path,
            } => {
                self.load_server_browse(server_id, library_id, folder_path);
            }
            BackendCmd::SetWindowAddress { addr } => {
                self.hyprland_window = addr;
                self.sync_hyprland_opacity(None);
            }
            BackendCmd::SetWindowVisible(vis) => {
                let became_visible = vis && !self.window_visible;
                self.window_visible = vis;
                if became_visible {
                    self.resume_deferred_media();
                    let _ = self.progress_tx.send((
                        self.interpolated_position(),
                        self.published.playback.duration_secs,
                    ));
                } else if !vis {
                    crate::trim_allocator_heap();
                }
            }
            BackendCmd::SetUiCompact { compact } => {
                let expanded = !compact && self.ui_compact;
                self.ui_compact = compact;
                if expanded && self.window_visible {
                    self.resume_deferred_media();
                }
            }
            BackendCmd::ToggleGapless => {
                let gapless = self.published.config.mutate(|c| {
                    c.gapless_enabled = !c.gapless_enabled;
                    c.gapless_enabled
                });
                self.save_config_async();
                let _ = self.session.send(SessionCommand::SetGapless(gapless)).await;
                let s = sonata_runtime::i18n::strings(self.published.config.language);
                self.published.status.mutate(|st| {
                    st.status_line = format!(
                        "{}: {}",
                        s.gapless_playback,
                        if gapless { s.enabled } else { s.disabled }
                    );
                });
            }
            BackendCmd::SetCrossfade { secs } => {
                let clamped = sanitize_crossfade_secs(secs);
                self.published.config.mutate(|c| c.crossfade_secs = clamped);
                self.refresh_bit_transparent_dsp();
                self.save_config_async();
                let _ = self
                    .session
                    .send(SessionCommand::SetCrossfade(clamped))
                    .await;
                let s = sonata_runtime::i18n::strings(self.published.config.language);
                self.published.status.mutate(|st| {
                    st.status_line = if clamped == 0 {
                        format!("{}: {}", s.crossfade, s.off)
                    } else {
                        format!("{}: {clamped}s", s.crossfade)
                    };
                });
            }
            BackendCmd::ToggleAutomix => {
                let automix = self.published.config.mutate(|c| {
                    c.automix_enabled = !c.automix_enabled;
                    c.automix_enabled
                });
                self.save_config_async();
                let _ = self.session.send(SessionCommand::SetAutomix(automix)).await;
                let s = sonata_runtime::i18n::strings(self.published.config.language);
                self.published.status.mutate(|st| {
                    st.status_line = if automix {
                        s.automix_enabled_notice.to_string()
                    } else {
                        s.automix_disabled_notice.to_string()
                    };
                });
            }
            BackendCmd::DownloadAutomixModels => {
                let s = sonata_runtime::i18n::strings(self.published.config.language);
                if self.automix_downloading {
                    self.published.status.mutate(|st| {
                        st.status_line = s.automix_models_downloading_notice.to_string();
                    });
                } else {
                    self.automix_downloading = true;
                    self.automix_error = None;
                    self.published.connect.mutate(|c| {
                        c.automix_models_downloading = true;
                        c.automix_models_error = None;
                    });
                    self.published.status.mutate(|st| {
                        st.status_line = s.automix_models_downloading_notice.to_string();
                    });
                    let service = self.automix_service.clone();
                    let int_tx = self.int_tx.clone();
                    tokio::spawn(async move {
                        let res = service.download_models().await;
                        let _ = int_tx.send(InternalEvent::AutomixModelsDownloadFinished(res));
                    });
                }
            }
            BackendCmd::DeleteAutomixModels => {
                let s = sonata_runtime::i18n::strings(self.published.config.language);
                match self.automix_service.delete_models() {
                    Ok(_) => {
                        self.automix_error = None;
                        self.published.status.mutate(|st| {
                            st.status_line = s.automix_models_deleted_notice.to_string();
                        });
                    }
                    Err(err) => {
                        self.automix_error = Some(err.clone());
                        self.published.status.mutate(|st| {
                            st.status_line = format!("{}: {err}", s.automix_models_delete_failed);
                        });
                    }
                }
                let status = self.automix_service.models_status();
                let err = self.automix_error.clone();
                self.published.connect.mutate(|c| {
                    c.automix_models_ready = status.ready;
                    c.automix_models_total_bytes = status.total_bytes;
                    c.automix_models_error = err;
                });
            }
            BackendCmd::SetEqualizer {
                enabled,
                bands_db,
                persist,
            } => {
                self.apply_equalizer_command(enabled, bands_db, persist)
                    .await;
            }
            BackendCmd::SetEqualizerPreamp { preamp_db, persist } => {
                self.apply_equalizer_preamp_command(preamp_db, persist)
                    .await;
            }
            BackendCmd::SaveCustomEqPreset { name, bands_db } => {
                let mut next_cfg = (*self.published.config).clone();
                let res = self
                    .audio_dsp
                    .save_custom_eq_preset(&mut next_cfg, &name, bands_db);
                if res.ok {
                    self.published.config.set(next_cfg);
                    self.save_config_async();
                }
                self.published
                    .status
                    .mutate(|st| st.status_line = res.status_line);
            }
            BackendCmd::DeleteCustomEqPreset { name } => {
                let mut next_cfg = (*self.published.config).clone();
                let res = self.audio_dsp.delete_custom_eq_preset(&mut next_cfg, &name);
                if res.ok {
                    self.published.config.set(next_cfg);
                    self.save_config_async();
                }
                self.published
                    .status
                    .mutate(|st| st.status_line = res.status_line);
            }
            BackendCmd::SetDeviceAutoEqEnabled { enabled } => {
                let outcome = self
                    .published
                    .config
                    .mutate(|c| self.audio_dsp.set_device_auto_eq_enabled(c, enabled));
                if let Some(status) = outcome.status_line {
                    self.published.status.mutate(|st| st.status_line = status);
                }
                self.save_config_async();
                if enabled {
                    let active_device = self.effective_active_audio_device();
                    self.maybe_apply_auto_eq_for_device(&active_device).await;
                }
            }
            BackendCmd::SetDeviceEqProfile { device, preset } => {
                let devices = self.published.audio.audio_devices.clone();
                let mut next_cfg = (*self.published.config).clone();
                let res = self.audio_dsp.set_device_eq_profile(
                    &mut next_cfg,
                    &devices,
                    &device,
                    preset.as_deref(),
                );
                self.published
                    .status
                    .mutate(|st| st.status_line = res.status_line);
                if res.changed {
                    self.published.config.set(next_cfg);
                    self.save_config_async();
                    if res.should_apply_auto_eq {
                        let active_device = self.effective_active_audio_device();
                        if sanitize_audio_device(&device) == active_device {
                            self.audio_dsp.clear_last_auto_eq_device();
                            self.maybe_apply_auto_eq_for_device(&active_device).await;
                        }
                    }
                }
            }
            BackendCmd::SetNormalizationMode { mode } => {
                self.apply_normalization_command(mode).await;
            }
            BackendCmd::SetAudioDevice { device } => {
                self.apply_audio_device_command(&device).await;
            }
            BackendCmd::SetAudioExclusive { enabled } => {
                self.apply_audio_exclusive_command(enabled).await;
            }
            BackendCmd::ToggleBitPerfectMode => {
                self.toggle_bit_perfect_mode_command().await;
            }
            BackendCmd::RefreshAudioDevices => {
                let _ = self.session.send(SessionCommand::RefreshAudioDevices).await;
            }
            BackendCmd::SaveScrobbleConfig {
                lastfm_enabled,
                lastfm_api_key,
                lastfm_api_secret,
                lastfm_session_key,
                lastfm_username,
                listenbrainz_enabled,
                listenbrainz_token,
                listenbrainz_username,
            } => {
                self.scrobble_config.lastfm.enabled = lastfm_enabled;
                self.scrobble_config.lastfm.api_key = lastfm_api_key.trim().to_string();
                if let Some(secret) = lastfm_api_secret {
                    self.scrobble_config.lastfm.api_secret = secret.trim().to_string();
                }
                if let Some(sk) = lastfm_session_key {
                    self.scrobble_config.lastfm.session_key = sk.trim().to_string();
                }
                self.scrobble_config.lastfm.username = lastfm_username.trim().to_string();

                self.scrobble_config.listenbrainz.enabled = listenbrainz_enabled;
                if let Some(token) = listenbrainz_token {
                    self.scrobble_config.listenbrainz.token = token.trim().to_string();
                }
                self.scrobble_config.listenbrainz.username =
                    listenbrainz_username.trim().to_string();

                let save_cfg = self.scrobble_config.clone();
                let save_paths = self.paths.clone();
                let save_res =
                    tokio::task::spawn_blocking(move || save_cfg.save_to_paths(&save_paths))
                        .await
                        .unwrap_or_else(|e| {
                            Err(sonata_core::error::CoreError::internal(e.to_string()))
                        });
                let s = sonata_runtime::i18n::strings(self.published.config.language);
                match save_res {
                    Ok(()) => {
                        self.scrobble_last_error = None;
                        self.published
                            .status
                            .mutate(|st| st.status_line = s.scrobble_saved.to_string());
                    }
                    Err(err) => {
                        let safe = sensitive_text(&err.to_string());
                        self.scrobble_last_error = Some(safe.clone());
                        self.published.status.mutate(|st| {
                            st.status_line = format!("{}: {safe}", s.scrobble_save_failed);
                        });
                    }
                }
                let next_scrobble = self.scrobble_ui_status();
                self.published
                    .stats
                    .mutate(|st| st.scrobble_status = next_scrobble);
            }
            BackendCmd::ClearScrobbleBackend {
                lastfm,
                listenbrainz,
            } => {
                if lastfm {
                    self.scrobble_config.lastfm = Default::default();
                }
                if listenbrainz {
                    self.scrobble_config.listenbrainz = Default::default();
                }
                let save_cfg = self.scrobble_config.clone();
                let save_paths = self.paths.clone();
                let save_res =
                    tokio::task::spawn_blocking(move || save_cfg.save_to_paths(&save_paths))
                        .await
                        .unwrap_or_else(|e| {
                            Err(sonata_core::error::CoreError::internal(e.to_string()))
                        });
                let s = sonata_runtime::i18n::strings(self.published.config.language);
                match save_res {
                    Ok(()) => {
                        self.scrobble_last_error = None;
                        self.published
                            .status
                            .mutate(|st| st.status_line = s.scrobble_cleared.to_string());
                    }
                    Err(err) => {
                        let safe = sensitive_text(&err.to_string());
                        self.scrobble_last_error = Some(safe.clone());
                        self.published.status.mutate(|st| {
                            st.status_line = format!("{}: {safe}", s.scrobble_save_failed);
                        });
                    }
                }
                let next_scrobble = self.scrobble_ui_status();
                self.published
                    .stats
                    .mutate(|st| st.scrobble_status = next_scrobble);
            }
            BackendCmd::LoadListeningStats { window } => {
                self.refresh_listening_stats(window);
            }
            BackendCmd::ToggleConnect => {
                let connect_enabled = self.published.config.mutate(|c| {
                    c.connect_enabled = !c.connect_enabled;
                    c.connect_enabled
                });
                self.save_config_async();
                self.sync_connect_server().await;
                let s = sonata_runtime::i18n::strings(self.published.config.language);
                self.published.status.mutate(|st| {
                    st.status_line = format!(
                        "{}: {}",
                        s.sonata_connect,
                        if connect_enabled {
                            s.enabled
                        } else {
                            s.disabled
                        }
                    );
                });
            }
            BackendCmd::SetConnectDeviceName { name } => {
                let trimmed = name.trim();
                self.published.config.mutate(|c| {
                    c.connect_device_name = if trimmed.is_empty() {
                        sonata_runtime::config::DEFAULT_CONNECT_DEVICE_NAME.to_string()
                    } else {
                        trimmed.to_string()
                    };
                });
                self.save_config_async();
                if let Some(ref handle) = self.connect_handle {
                    handle.set_device_name(
                        self.published
                            .config
                            .effective_connect_device_name()
                            .to_string(),
                    );
                    self.publish_connect_snapshot();
                } else if self.published.config.connect_enabled {
                    self.sync_connect_server().await;
                }
                let s = sonata_runtime::i18n::strings(self.published.config.language);
                let effective_name = self
                    .published
                    .config
                    .effective_connect_device_name()
                    .to_string();
                self.published.status.mutate(|st| {
                    st.status_line = format!("{}: {effective_name}", s.connect_device_updated);
                });
            }
            BackendCmd::RegenerateConnectPin => {
                if let Some(ref handle) = self.connect_handle {
                    let next_pin = handle.regenerate_pin();
                    self.published
                        .connect
                        .mutate(|c| c.connect_pin = Some(next_pin));
                    let s = sonata_runtime::i18n::strings(self.published.config.language);
                    self.published
                        .status
                        .mutate(|st| st.status_line = s.connect_pin_refreshed.to_string());
                }
            }
            BackendCmd::UnpairConnectDevice { device_id } => {
                if let Some(ref handle) = self.connect_handle {
                    let s = sonata_runtime::i18n::strings(self.published.config.language);
                    match handle.unpair_device_async(&device_id).await {
                        Ok(removed) => {
                            let paired = handle.paired_devices();
                            self.published
                                .connect
                                .mutate(|c| c.connect_paired_devices = paired);
                            if removed {
                                self.published.status.mutate(|st| {
                                    st.status_line = s.connect_device_unpaired.to_string();
                                });
                            }
                        }
                        Err(err) => {
                            let safe = sensitive_text(&err.to_string());
                            self.published
                                .connect
                                .mutate(|c| c.connect_error = Some(safe.clone()));
                            self.published.status.mutate(|st| {
                                st.status_line = format!("{}: {safe}", s.connect_unpair_failed);
                            });
                        }
                    }
                }
            }
            BackendCmd::ApproveConnectPair { request_id } => {
                if let Some(ref handle) = self.connect_handle {
                    let s = sonata_runtime::i18n::strings(self.published.config.language);
                    match handle.approve_pair_request_async(&request_id).await {
                        Ok(approved) => {
                            let paired = handle.paired_devices();
                            let pending = handle.pending_pair_requests().into_iter().next();
                            self.published.connect.mutate(|c| {
                                c.connect_paired_devices = paired;
                                c.connect_pending_pair = pending;
                            });
                            if approved {
                                self.published.status.mutate(|st| {
                                    st.status_line = s.connect_pair_approved.to_string();
                                });
                            }
                        }
                        Err(err) => {
                            let safe = sensitive_text(&err.to_string());
                            self.published
                                .connect
                                .mutate(|c| c.connect_error = Some(safe.clone()));
                            self.published.status.mutate(|st| {
                                st.status_line = format!("{}: {safe}", s.connect_pair_failed);
                            });
                        }
                    }
                }
            }
            BackendCmd::RejectConnectPair { request_id } => {
                if let Some(ref handle) = self.connect_handle {
                    let s = sonata_runtime::i18n::strings(self.published.config.language);
                    if handle.reject_pair_request(&request_id) {
                        self.published.status.mutate(|st| {
                            st.status_line = s.connect_pair_rejected.to_string();
                        });
                    }
                    let pending = handle.pending_pair_requests().into_iter().next();
                    self.published
                        .connect
                        .mutate(|c| c.connect_pending_pair = pending);
                }
            }
            BackendCmd::Shutdown(_) => {}
        }
    }
}
