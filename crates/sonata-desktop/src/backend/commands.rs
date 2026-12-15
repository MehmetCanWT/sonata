//! Backend command dispatcher and pure queue/playlist/lyrics helper functions.
//!
//! 1. **Command Routing (`handle_command`)**: processes `BackendCmd` messages across navigation,
//!    playback, DSP settings, playlists, downloads, local scanning, servers, and Connect.
//! 2. **Validation & Sync Helpers**: `filter_playable_tracks_for_mode*`, `apply_lyrics_offset_update`,
//!    `validate_save_queue_as_playlist`, `format_dedup_status`, and `sync_personal_playlists_state`.

use super::audio_dsp::{
    delete_custom_eq_preset_state, save_custom_eq_preset_state, set_device_auto_eq_enabled_state,
    set_device_eq_profile_state,
};
use super::playback;
use super::types::{can_play_track_in_mode, BackendCmd, InternalEvent, NavTarget, UiWindowCmd};
use super::BackendEngine;
use sonata_core::cache::{
    clamp_lyric_offset_ms, enforce_media_cache_limit_async, lyric_offset_storage_key, CacheDb,
};
use sonata_core::playlists::{PersonalPlaylist, PERSONAL_PLAYLIST_ID_PREFIX};
use sonata_core::providers::local::LocalScanResult;
use sonata_core::providers::{ProviderSource, Track};
use sonata_core::redaction::sensitive_text;
use sonata_runtime::config::{sanitize_audio_device, sanitize_crossfade_secs, AppConfig};
use sonata_runtime::player::SessionCommand;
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

#[derive(Debug, Clone, Copy)]
pub(crate) enum LyricsOffsetAction {
    Set(i32),
    Step { current_ms: i32, delta_ms: i32 },
}

pub(crate) fn apply_lyrics_offset_update(
    cache_db: Option<&CacheDb>,
    track_id: Option<&str>,
    video_mode: bool,
    action: LyricsOffsetAction,
    status_line: &mut String,
    lang: sonata_runtime::i18n::AppLanguage,
) -> i32 {
    let Some(track_id) = track_id.map(str::trim).filter(|id| !id.is_empty()) else {
        return 0;
    };
    let next_raw = match action {
        LyricsOffsetAction::Set(offset_ms) => offset_ms,
        LyricsOffsetAction::Step {
            current_ms,
            delta_ms,
        } => current_ms.saturating_add(delta_ms),
    };
    let clamped = clamp_lyric_offset_ms(next_raw);
    if let Some(db) = cache_db {
        let key = lyric_offset_storage_key(track_id, video_mode);
        db.set_lyric_offset_ms(&key, clamped);
    }
    let s = sonata_runtime::i18n::strings(lang);
    *status_line = if clamped == 0 {
        s.lyrics_offset_reset.to_string()
    } else if clamped % 100 == 0 {
        format!(
            "{}: {:+.1}s",
            s.lyrics_offset_updated,
            clamped as f64 / 1000.0
        )
    } else {
        format!("{}: {:+}ms", s.lyrics_offset_updated, clamped)
    };
    clamped
}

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
    async fn update_lyrics_offset(&mut self, action: LyricsOffsetAction) {
        let Some(track_id) = self
            .playback
            .current_track()
            .map(|t| t.id.clone())
            .filter(|id| !id.trim().is_empty())
        else {
            if self.lyrics_offset_ms != 0 {
                self.lyrics_offset_ms = 0;
                self.revisions.lyrics = self.revisions.lyrics.wrapping_add(1);
            }
            return;
        };
        let video_mode = self.video_mode;
        let lang = self.config.language;
        let cache_db = self.cache_db.clone();
        let res = tokio::task::spawn_blocking(move || {
            let mut next_status = String::new();
            let clamped = apply_lyrics_offset_update(
                cache_db.as_ref(),
                Some(&track_id),
                video_mode,
                action,
                &mut next_status,
                lang,
            );
            (clamped, next_status)
        })
        .await;
        if let Ok((clamped, next_status)) = res {
            self.lyrics_offset_ms = clamped;
            self.revisions.lyrics = self.revisions.lyrics.wrapping_add(1);
            self.status_line = next_status;
            self.last_lyrics_export_key = None;
            self.export_now_playing();
        }
    }

    pub(super) async fn handle_command(&mut self, cmd: BackendCmd) {
        match cmd {
            BackendCmd::Navigate(target) => {
                self.active_nav = target.clone();
                match target {
                    NavTarget::Home
                        if !self.config.personal_only_mode
                            && self.home_shelves.is_empty()
                            && !self.home_loading =>
                    {
                        self.load_home_feed();
                    }
                    NavTarget::Explore
                        if !self.config.personal_only_mode
                            && self.explore_shelves.is_empty()
                            && !self.explore_loading =>
                    {
                        self.load_explore();
                    }
                    NavTarget::Library => {
                        if !self.config.personal_only_mode
                            && self.library_albums.is_empty()
                            && !self.library_extras_loading
                        {
                            self.load_library_extras();
                        }
                        if self.config.local_music_enabled
                            && self.local_scan.tracks.is_empty()
                            && !self.local_scanning
                        {
                            self.scan_local_music();
                        }
                        if self.active_server_id.is_some()
                            && self.server_libraries.is_empty()
                            && self.server_playlists.is_empty()
                            && self.server_albums.is_empty()
                            && !self.server_loading
                        {
                            if let Some(sid) = self.active_server_id.clone() {
                                self.load_server_browse(sid, None, None);
                            }
                        }
                    }
                    NavTarget::History
                        if !self.config.personal_only_mode && self.history_tracks.is_empty() =>
                    {
                        self.load_listening_history();
                    }
                    NavTarget::Stats => {
                        self.refresh_listening_stats(self.stats_window);
                    }
                    NavTarget::Radio
                        if !self.config.personal_only_mode
                            && self.radio_shelves.is_empty()
                            && !self.radio_loading =>
                    {
                        self.load_radio_mixes();
                    }
                    NavTarget::Playlist(pl_id) => {
                        if pl_id.starts_with(PERSONAL_PLAYLIST_ID_PREFIX) {
                            if let Some(pl) = self
                                .personal_playlists
                                .iter()
                                .find(|p| p.id == pl_id)
                                .cloned()
                            {
                                let s = sonata_runtime::i18n::strings(self.config.language);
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
                        } else if let Some(pl) =
                            self.ytm_playlists.iter().find(|p| p.id == pl_id).cloned()
                        {
                            let s = sonata_runtime::i18n::strings(self.config.language);
                            let provider_label = match pl.source {
                                ProviderSource::Deezer => "Deezer",
                                ProviderSource::Tidal => "Tidal",
                                ProviderSource::Qobuz => "Qobuz",
                                ProviderSource::Spotify => "Spotify",
                                _ => "YouTube Music",
                            };
                            let subtitle = if pl.source == ProviderSource::YouTubeMusic {
                                if pl.id == "VLLM" || pl.id == "LM" {
                                    s.ytm_liked_subtitle.to_string()
                                } else {
                                    s.ytm_playlist_subtitle.to_string()
                                }
                            } else {
                                provider_label.to_string()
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
                    NavTarget::Artist(id) => {
                        if let Some(name) = id.strip_prefix("name:") {
                            self.open_artist_by_name(name.to_string());
                        } else {
                            self.open_artist(id);
                        }
                    }
                    NavTarget::Album(id) => {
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
            BackendCmd::OpenArtist(id) => self.open_artist(id),
            BackendCmd::OpenArtistByName(name) => self.open_artist_by_name(name),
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
            BackendCmd::OpenMoodByTitle(title) => self.open_mood_by_title(title),
            BackendCmd::OpenShelfDetail(shelf) => {
                self.active_nav = NavTarget::ShelfDetail {
                    title: shelf.title.clone(),
                };
                self.shelf_detail = Some(shelf);
                self.revisions.explore = self.revisions.explore.wrapping_add(1);
            }
            BackendCmd::SelectHomeChip(chip) => {
                self.load_home_with_chip(chip);
            }
            BackendCmd::RefreshActivePlaylist => {
                if let Some(id) = self.playlist_id.clone() {
                    let heading = self.playlist_heading.clone();
                    let subtitle = self.playlist_subtitle.clone();
                    let cover = self.playlist_cover_url.clone();
                    let editable = self.playlist_editable;
                    self.open_collection(id, heading, subtitle, cover, editable, true)
                        .await;
                }
            }
            BackendCmd::RefreshHome => {
                self.load_home_with_chip(self.active_home_chip.clone());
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
                if let Some(sid) = self.active_server_id.clone() {
                    self.load_server_browse(sid, None, self.server_current_folder.clone());
                }
            }
            BackendCmd::RefreshHistory => {
                self.load_listening_history();
            }
            BackendCmd::StartTrackRadio(track) => {
                self.start_track_radio(track);
            }
            BackendCmd::StartQuickRadio => {
                self.start_quick_radio();
            }
            BackendCmd::RefreshAccount => {
                self.refresh_account();
            }
            BackendCmd::SignInWithBrowser(browser_id) => {
                self.start_sign_in(browser_id);
            }
            BackendCmd::ClearSignInError => {
                self.sign_in_error = None;
            }
            BackendCmd::SignOut => {
                self.sign_out().await;
            }
            BackendCmd::SetActiveProvider(provider) => {
                self.set_active_provider(provider).await;
            }
            BackendCmd::SignOutProvider(provider) => {
                self.sign_out_provider(provider).await;
            }
            BackendCmd::SignInDeezerArl(arl) => {
                self.sign_in_deezer_arl(arl);
            }
            BackendCmd::SignInQobuzCredentials {
                email_or_username,
                password,
            } => {
                self.sign_in_qobuz_credentials(email_or_username, password);
            }
            BackendCmd::SignInQobuzToken(token) => {
                self.sign_in_qobuz_token(token);
            }
            BackendCmd::StartTidalDeviceAuth => {
                self.start_tidal_device_auth();
            }
            BackendCmd::PollTidalDeviceAuth(device_code) => {
                self.poll_tidal_device_auth(device_code);
            }
            BackendCmd::CancelTidalDeviceAuth => {
                self.tidal_device_auth = None;
                self.revisions.auth = self.revisions.auth.wrapping_add(1);
            }
            BackendCmd::SetAudioQuality(tier) => {
                self.config.audio_quality = tier;
                self.revisions.config = self.revisions.config.wrapping_add(1);
                self.save_config_async();
                self.resolver.set_quality_tier(tier).await;
                self.status_line = format!("Audio quality: {}", tier.display_label());
            }
            BackendCmd::SelectLyricsProvider(provider_id) => {
                self.select_lyrics_provider(&provider_id);
            }
            BackendCmd::SetLyricsProviderOrder(order) => {
                self.set_lyrics_provider_order(order);
            }
            BackendCmd::SetAutoUpgradeDownloadsToFlac(enabled) => {
                self.config.auto_upgrade_downloads_to_flac = enabled;
                self.revisions.config = self.revisions.config.wrapping_add(1);
                self.save_config_async();
                if enabled {
                    self.upgrade_lossy_downloads().await;
                }
            }
            BackendCmd::UpgradeLossyDownloads => {
                self.upgrade_lossy_downloads().await;
            }
            BackendCmd::SetSmartSyncIntervalHours(hours) => {
                let snapped = sonata_runtime::config::sanitize_smart_sync_interval_hours(hours);
                self.config.smart_sync_interval_hours = snapped;
                self.revisions.config = self.revisions.config.wrapping_add(1);
                self.save_config_async();
                self.status_line = format!("Smart offline sync interval: {snapped}h");
            }
            BackendCmd::SetActiveUserCounterEnabled(enabled) => {
                self.config.active_user_counter_enabled = enabled;
                self.revisions.config = self.revisions.config.wrapping_add(1);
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
            BackendCmd::DeleteRemotePlaylist(playlist_id) => {
                self.delete_remote_playlist(playlist_id);
            }
            BackendCmd::ToggleFollowArtist {
                channel_id,
                subscribe,
            } => {
                self.toggle_follow_artist(channel_id, subscribe);
            }
            BackendCmd::FetchSearchSuggestions(q) => {
                self.fetch_search_suggestions(&q);
            }
            BackendCmd::Search(q) => {
                self.execute_search(&q);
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
                    self.config.personal_only_mode,
                    &self.downloaded_track_ids,
                    self.config.language,
                ) {
                    Ok(res) => res,
                    Err(msg) => {
                        self.status_line = msg.to_string();
                        return;
                    }
                };
                for t in &mut tracks {
                    self.hydrate_self_hosted_track_art(t);
                }
                self.active_queue_playlist_id = match self.active_nav {
                    NavTarget::Playlist(ref pid) => Some(pid.clone()),
                    NavTarget::Album(ref aid) => Some(aid.clone()),
                    _ => None,
                };
                let idx = if shuffle {
                    self.playback.shuffle = true;
                    self.config.shuffle = true;
                    self.revisions.config = self.revisions.config.wrapping_add(1);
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
            BackendCmd::PlayQueueIndex(idx) => {
                if self.config.personal_only_mode {
                    if let Some(tr) = self.playback.queue.get(idx) {
                        if !can_play_track_in_mode(
                            tr,
                            true,
                            self.downloaded_track_ids.contains(&tr.id),
                        ) {
                            let s = sonata_runtime::i18n::strings(self.config.language);
                            self.status_line = s.personal_only_streaming_disabled.to_string();
                            return;
                        }
                    }
                }
                let _ = self
                    .session
                    .send(SessionCommand::PlayIndex {
                        index: idx,
                        push_history: true,
                    })
                    .await;
            }
            BackendCmd::PlayTrackNext(track) => {
                if !can_play_track_in_mode(
                    &track,
                    self.config.personal_only_mode,
                    self.downloaded_track_ids.contains(&track.id),
                ) {
                    let s = sonata_runtime::i18n::strings(self.config.language);
                    self.status_line = s.personal_only_streaming_disabled.to_string();
                    return;
                }
                let mut track = track;
                self.hydrate_self_hosted_track_art(&mut track);
                let _ = self
                    .session
                    .send(SessionCommand::PlayTrackNext(track))
                    .await;
            }
            BackendCmd::AddTrackToQueue(track) => {
                if !can_play_track_in_mode(
                    &track,
                    self.config.personal_only_mode,
                    self.downloaded_track_ids.contains(&track.id),
                ) {
                    let s = sonata_runtime::i18n::strings(self.config.language);
                    self.status_line = s.personal_only_streaming_disabled.to_string();
                    return;
                }
                let mut track = track;
                self.hydrate_self_hosted_track_art(&mut track);
                let _ = self
                    .session
                    .send(SessionCommand::AddTrackToQueue(track))
                    .await;
            }
            BackendCmd::RemoveFromQueue(idx) => {
                let _ = self
                    .session
                    .send(SessionCommand::RemoveFromQueue(idx))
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
            BackendCmd::SetPaused(paused) => {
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
            BackendCmd::SeekAbsolute(secs) => {
                let _ = self.session.send(SessionCommand::SeekAbsolute(secs)).await;
            }
            BackendCmd::SeekRelative(delta) => {
                let _ = self.session.send(SessionCommand::SeekRelative(delta)).await;
            }
            BackendCmd::SetVolume(vol) => {
                let clamped = vol.min(100);
                self.muted = false;
                self.playback.volume = clamped;
                self.config.volume = clamped;
                self.config_dirty = true;
                self.revisions.config = self.revisions.config.wrapping_add(1);
                let _ = self.session.send(SessionCommand::SetVolume(clamped)).await;
            }
            BackendCmd::ToggleMute => {
                self.muted = !self.muted;
                let _ = self
                    .session
                    .send(SessionCommand::SetMuted(self.muted))
                    .await;
                let s = sonata_runtime::i18n::strings(self.config.language);
                self.status_line = if self.muted {
                    s.audio_muted.to_string()
                } else {
                    format!("{}: {}%", s.volume_label, self.config.volume)
                };
            }
            BackendCmd::ToggleShuffle => {
                self.playback.shuffle = !self.playback.shuffle;
                self.config.shuffle = self.playback.shuffle;
                self.revisions.config = self.revisions.config.wrapping_add(1);
                self.save_config_async();
                let _ = self
                    .session
                    .send(SessionCommand::SetShuffle(self.playback.shuffle))
                    .await;
                let s = sonata_runtime::i18n::strings(self.config.language);
                self.status_line = format!(
                    "{}: {}",
                    s.shuffle,
                    if self.playback.shuffle {
                        s.on_label
                    } else {
                        s.off
                    }
                );
            }
            BackendCmd::SetShuffle(on) => {
                self.playback.shuffle = on;
                self.config.shuffle = on;
                self.revisions.config = self.revisions.config.wrapping_add(1);
                self.save_config_async();
                let _ = self.session.send(SessionCommand::SetShuffle(on)).await;
            }
            BackendCmd::CycleRepeat => {
                let next = self.playback.repeat.next();
                self.playback.repeat = next;
                self.config.repeat_mode = next;
                self.revisions.config = self.revisions.config.wrapping_add(1);
                self.save_config_async();
                let _ = self.session.send(SessionCommand::SetRepeat(next)).await;
                let s = sonata_runtime::i18n::strings(self.config.language);
                self.status_line = format!(
                    "{}: {}",
                    s.repeat,
                    sonata_runtime::i18n::repeat_mode_label(self.config.language, next)
                );
            }
            BackendCmd::SetRepeat(mode) => {
                self.playback.repeat = mode;
                self.config.repeat_mode = mode;
                self.revisions.config = self.revisions.config.wrapping_add(1);
                self.save_config_async();
                let _ = self.session.send(SessionCommand::SetRepeat(mode)).await;
            }
            BackendCmd::ToggleAutoplay => {
                self.config.autoplay = !self.config.autoplay;
                self.revisions.config = self.revisions.config.wrapping_add(1);
                self.save_config_async();
                let s = sonata_runtime::i18n::strings(self.config.language);
                self.status_line = if self.config.autoplay {
                    s.autoplay_on.to_string()
                } else {
                    s.autoplay_off.to_string()
                };
            }
            BackendCmd::ToggleHiFi => {
                self.config.hifi_substitution = !self.config.hifi_substitution;
                self.revisions.config = self.revisions.config.wrapping_add(1);
                self.save_config_async();
                let _ = self
                    .session
                    .send(SessionCommand::UpdatePolicy {
                        policy: self.session_policy(),
                        trigger_upgrade: self.config.hifi_substitution,
                    })
                    .await;
                let s = sonata_runtime::i18n::strings(self.config.language);
                self.status_line = format!(
                    "{}: {}",
                    s.hifi_upgrade,
                    if self.config.hifi_substitution {
                        s.enabled
                    } else {
                        s.disabled
                    }
                );
            }
            BackendCmd::ToggleJioSaavn => {
                self.config.jiosaavn_enabled = !self.config.jiosaavn_enabled;
                self.revisions.config = self.revisions.config.wrapping_add(1);
                let effective = self.config.effective_jiosaavn_enabled();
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
                let s = sonata_runtime::i18n::strings(self.config.language);
                self.status_line = format!(
                    "{}: {}",
                    s.jiosaavn_module,
                    if self.config.personal_only_mode && self.config.jiosaavn_enabled {
                        s.saved_on_paused_personal
                    } else if self.config.jiosaavn_enabled {
                        s.enabled
                    } else {
                        s.disabled
                    }
                );
            }
            BackendCmd::TogglePersonalOnlyMode => {
                self.config.personal_only_mode = !self.config.personal_only_mode;
                self.revisions.config = self.revisions.config.wrapping_add(1);
                let effective_jio = self.config.effective_jiosaavn_enabled();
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
                let s = sonata_runtime::i18n::strings(self.config.language);
                if self.config.personal_only_mode {
                    self.motion_cover_path = None;
                    self.home_loading = false;
                    self.explore_loading = false;
                    self.radio_loading = false;
                    self.library_extras_loading = false;
                    self.prefetched_autoplay_seed = None;
                    self.prefetched_autoplay_tracks.clear();
                    self.revisions.home = self.revisions.home.wrapping_add(1);
                    self.revisions.explore = self.revisions.explore.wrapping_add(1);
                    self.revisions.radio = self.revisions.radio.wrapping_add(1);
                    if let Some(cur) = self.playback.current_track() {
                        if !can_play_track_in_mode(
                            cur,
                            true,
                            self.downloaded_track_ids.contains(&cur.id),
                        ) {
                            let _ = self.session.send(SessionCommand::Stop).await;
                        }
                    }
                    self.status_line = s.personal_only_enabled_preserved.to_string();
                } else {
                    self.status_line = s.streaming_restored.to_string();
                    if !self.ytm.is_authenticated() {
                        if let Some(browser_id) = self.config.desktop_ytm_browser.clone() {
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
            BackendCmd::SetAutoDownloadLiked(enabled) => {
                if self.config.auto_download_liked != enabled {
                    self.config.auto_download_liked = enabled;
                    self.revisions.config = self.revisions.config.wrapping_add(1);
                    self.save_config_async();
                }
                let s = sonata_runtime::i18n::strings(self.config.language);
                self.status_line = format!(
                    "{}: {}",
                    s.auto_download_liked,
                    if enabled { s.enabled } else { s.disabled }
                );
                if enabled {
                    self.trigger_auto_download_liked_sync().await;
                } else {
                    if let Some(handle) = self
                        .collection_download_tasks
                        .remove(sonata_runtime::downloads::LIKED_MUSIC_COLLECTION_ID)
                    {
                        handle.abort();
                    }
                    self.synced_collection_ids
                        .remove(sonata_runtime::downloads::LIKED_MUSIC_COLLECTION_ID);
                    self.revisions.downloads = self.revisions.downloads.wrapping_add(1);
                }
            }
            BackendCmd::ToggleLocalMusicEnabled => {
                self.config.local_music_enabled = !self.config.local_music_enabled;
                self.revisions.config = self.revisions.config.wrapping_add(1);
                self.save_config_async();
                if self.config.local_music_enabled {
                    self.scan_local_music();
                } else {
                    self.local_scan_req_id = self.local_scan_req_id.wrapping_add(1);
                    self.local_scanning = false;
                    self.local_scan = LocalScanResult::default();
                    self.revisions.local = self.revisions.local.wrapping_add(1);
                    let s = sonata_runtime::i18n::strings(self.config.language);
                    self.status_line = s.local_music_disabled.to_string();
                }
            }
            BackendCmd::AddLocalMusicDir(dir) => {
                let trimmed = dir.to_string_lossy().trim().to_string();
                if !trimmed.is_empty() {
                    let path = PathBuf::from(trimmed);
                    if !self.config.local_music_dirs.contains(&path) {
                        self.config.local_music_dirs.push(path.clone());
                        self.revisions.config = self.revisions.config.wrapping_add(1);
                        self.save_config_async();
                    }
                    let _ = self.win_tx.send(UiWindowCmd::AllowAssetDir(path));
                    self.scan_local_music();
                }
            }
            BackendCmd::RemoveLocalMusicDir(dir) => {
                self.config.local_music_dirs.retain(|d| d != &dir);
                self.revisions.config = self.revisions.config.wrapping_add(1);
                self.save_config_async();
                if self.config.local_music_enabled {
                    self.scan_local_music();
                }
            }
            BackendCmd::ScanLocalMusic => {
                self.scan_local_music();
            }
            BackendCmd::ToggleAttributePersonalToYtm => {
                self.config.scrobble_servers_to_ytm = !self.config.scrobble_servers_to_ytm;
                self.revisions.config = self.revisions.config.wrapping_add(1);
                self.save_config_async();
                let s = sonata_runtime::i18n::strings(self.config.language);
                self.status_line = format!(
                    "{}: {}",
                    s.attribute_personal_to_ytm,
                    if self.config.scrobble_servers_to_ytm {
                        s.enabled
                    } else {
                        s.disabled
                    }
                );
            }
            BackendCmd::StepCacheLimit(forward) => {
                self.config.cache_limit_gb =
                    AppConfig::step_cache_limit_gb(self.config.cache_limit_gb, forward);
                self.revisions.config = self.revisions.config.wrapping_add(1);
                self.save_config_async();
                let limit_bytes = self.config.cache_limit_bytes();
                self.cache_limit_bytes.store(limit_bytes, Ordering::Relaxed);
                self.resolver
                    .update_profile(|profile| profile.cache_limit_bytes = limit_bytes);
                if let Some(cache) = self.cache_db.clone() {
                    let enabled = self.config.cache_limit_gb > 0;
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
                let s = sonata_runtime::i18n::strings(self.config.language);
                self.status_line = if self.config.cache_limit_gb == 0 {
                    s.cache_disabled_cleanup.to_string()
                } else {
                    format!(
                        "{}: {}",
                        s.cache_limit,
                        AppConfig::cache_limit_label_for(
                            self.config.language,
                            self.config.cache_limit_gb
                        )
                    )
                };
            }
            BackendCmd::ToggleMotionCovers => {
                self.config.motion_covers = !self.config.motion_covers;
                self.revisions.config = self.revisions.config.wrapping_add(1);
                self.save_config_async();
                if !self.config.motion_covers {
                    self.motion_cover_path = None;
                } else {
                    self.missing_motion_covers.clear();
                    self.motion_cover_attempted_play_seq = None;
                    self.start_cover_enrichment();
                }
                let s = sonata_runtime::i18n::strings(self.config.language);
                self.status_line = format!(
                    "{}: {}",
                    s.motion_covers,
                    if self.config.motion_covers {
                        s.enabled
                    } else {
                        s.disabled
                    }
                );
            }
            BackendCmd::ToggleReduceMotion => {
                self.config.reduce_motion = !self.config.reduce_motion;
                self.revisions.config = self.revisions.config.wrapping_add(1);
                self.save_config_async();
                let s = sonata_runtime::i18n::strings(self.config.language);
                self.status_line = format!(
                    "{}: {}",
                    s.reduce_motion,
                    if self.config.reduce_motion {
                        s.enabled
                    } else {
                        s.disabled
                    }
                );
            }
            BackendCmd::SetLanguage(lang) => {
                if self.config.language != lang {
                    self.config.language = lang;
                    self.revisions.config = self.revisions.config.wrapping_add(1);
                    self.save_config_async();
                    self.ytm.set_language(lang.code()).await;
                    if let Some(db) = self.cache_db.clone() {
                        tokio::task::spawn_blocking(move || {
                            db.invalidate_playlist(None);
                        });
                    }
                    if self.config.lyrics_translate {
                        self.translated_lyrics = None;
                        self.revisions.lyrics = self.revisions.lyrics.wrapping_add(1);
                        self.refresh_lyrics_transforms();
                    }
                    self.load_home_feed();
                    self.load_explore();
                    self.load_radio_mixes();
                }
            }
            BackendCmd::SetPlaybackSpeed(speed) => {
                let sanitized = sonata_runtime::config::sanitize_playback_speed(speed);
                self.playback_speed = sanitized;
                self.config.playback_speed = sanitized;
                self.revisions.config = self.revisions.config.wrapping_add(1);
                self.refresh_bit_transparent_dsp();
                self.save_config_async();
                let _ = self
                    .session
                    .send(SessionCommand::SetPlaybackSpeed(sanitized))
                    .await;
                self.sync_discord_rpc();
                let s = sonata_runtime::i18n::strings(self.config.language);
                self.status_line = format!("{}: {sanitized:.2}x", s.playback_speed);
            }
            BackendCmd::ToggleSkipSilence => {
                self.config.skip_silence = !self.config.skip_silence;
                self.revisions.config = self.revisions.config.wrapping_add(1);
                self.skip_silence = self.config.skip_silence && !self.video_mode;
                self.refresh_bit_transparent_dsp();
                self.save_config_async();
                let _ = self
                    .session
                    .send(SessionCommand::SetSkipSilence(self.config.skip_silence))
                    .await;
                let s = sonata_runtime::i18n::strings(self.config.language);
                self.status_line = format!(
                    "{}: {}",
                    s.skip_silence,
                    if self.config.skip_silence {
                        s.enabled
                    } else {
                        s.disabled
                    }
                );
            }
            BackendCmd::SetSleepTimer(seconds) => {
                let clamped = seconds.filter(|&s| s > 0).map(|s| s.min(86_400));
                self.sleep_timer_deadline =
                    clamped.and_then(|secs| Instant::now().checked_add(Duration::from_secs(secs)));
                let _ = self
                    .session
                    .send(SessionCommand::SetSleepTimer(clamped))
                    .await;
                let s = sonata_runtime::i18n::strings(self.config.language);
                self.status_line = match clamped {
                    Some(secs) if secs > 0 => {
                        sonata_runtime::i18n::fmt_sleep_timer_set(self.config.language, secs / 60)
                    }
                    _ => s.sleep_timer_off.to_string(),
                };
            }
            BackendCmd::ToggleLyricsTranslate => {
                self.config.lyrics_translate = !self.config.lyrics_translate;
                self.revisions.config = self.revisions.config.wrapping_add(1);
                self.save_config_async();
                if !self.config.lyrics_translate {
                    self.translated_lyrics = None;
                    self.revisions.lyrics = self.revisions.lyrics.wrapping_add(1);
                } else {
                    self.refresh_lyrics_transforms();
                }
                let s = sonata_runtime::i18n::strings(self.config.language);
                self.status_line = format!(
                    "{}: {}",
                    s.translate_lyrics,
                    if self.config.lyrics_translate {
                        s.enabled
                    } else {
                        s.disabled
                    }
                );
            }
            BackendCmd::ToggleLyricsRomanize => {
                self.config.lyrics_romanize = !self.config.lyrics_romanize;
                self.revisions.config = self.revisions.config.wrapping_add(1);
                self.save_config_async();
                if !self.config.lyrics_romanize {
                    self.romanized_lyrics = None;
                    self.revisions.lyrics = self.revisions.lyrics.wrapping_add(1);
                } else {
                    self.refresh_lyrics_transforms();
                }
                let s = sonata_runtime::i18n::strings(self.config.language);
                self.status_line = format!(
                    "{}: {}",
                    s.romanize_lyrics,
                    if self.config.lyrics_romanize {
                        s.enabled
                    } else {
                        s.disabled
                    }
                );
            }
            BackendCmd::SetLyricsOffset { offset_ms } => {
                self.update_lyrics_offset(LyricsOffsetAction::Set(offset_ms))
                    .await;
            }
            BackendCmd::StepLyricsOffset { delta_ms } => {
                let current_ms = self.lyrics_offset_ms;
                self.update_lyrics_offset(LyricsOffsetAction::Step {
                    current_ms,
                    delta_ms,
                })
                .await;
            }
            BackendCmd::SetVideoMode(enabled) => {
                self.set_video_mode_enabled(enabled).await;
            }
            BackendCmd::SetVideoQuality(quality) => {
                self.apply_video_quality(quality).await;
            }
            BackendCmd::ToggleLike(track) => {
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
            BackendCmd::CreateYtmPlaylist(title) => {
                self.create_ytm_playlist(&title);
            }
            BackendCmd::CreatePersonalPlaylist(title) => {
                self.create_personal_playlist(&title);
            }
            BackendCmd::SaveQueueAsPersonalPlaylist(name) => {
                self.save_queue_as_personal_playlist(&name);
            }
            BackendCmd::ImportPersonalPlaylist {
                content,
                fallback_name,
            } => {
                self.import_personal_playlist(content, fallback_name);
            }
            BackendCmd::DeduplicatePersonalPlaylist(playlist_id) => {
                self.deduplicate_personal_playlist(&playlist_id);
            }
            BackendCmd::ExportPlaylist {
                name,
                tracks,
                format,
            } => {
                self.export_playlist(name, tracks, format);
            }
            BackendCmd::DeletePersonalPlaylist(playlist_id) => {
                self.delete_personal_playlist(&playlist_id);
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
            BackendCmd::RemoveTrackFromPlaylist(idx) => {
                self.remove_track_from_playlist(idx);
            }
            BackendCmd::ClickLinkSpotify => {
                let s = sonata_runtime::i18n::strings(self.config.language);
                self.spotify_notice = Some(s.spotify_preview_notice.to_string());
            }
            BackendCmd::CheckForUpdates => {
                self.spawn_update_check();
            }
            BackendCmd::RefreshDownloads => {
                self.refresh_downloads();
            }
            BackendCmd::DownloadTrack { track, collection } => {
                self.download_track(track, collection).await;
            }
            BackendCmd::RemoveDownloadedTrack(track_id) => {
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
            BackendCmd::RemoveDownloadedCollection(collection_id) => {
                self.remove_downloaded_collection(collection_id);
            }
            BackendCmd::SetDownloadsDir(dir) => {
                self.set_downloads_dir(dir).await;
            }
            BackendCmd::StepDownloadsLimit(forward) => {
                self.step_downloads_limit(forward);
            }
            BackendCmd::ClearAllDownloads => {
                self.clear_all_downloads();
            }
            BackendCmd::ToggleDiscordRpc => {
                self.config.discord_rpc_enabled = !self.config.discord_rpc_enabled;
                self.revisions.config = self.revisions.config.wrapping_add(1);
                self.save_config_async();
                self.discord_rpc
                    .try_update_config(playback::discord_config_from(&self.config));
                self.sync_discord_rpc();
                let s = sonata_runtime::i18n::strings(self.config.language);
                self.status_line = format!(
                    "{}: {}",
                    s.discord_rpc,
                    if self.config.discord_rpc_enabled {
                        s.enabled
                    } else {
                        s.disabled
                    }
                );
            }
            BackendCmd::RefreshServers => {
                if let Some(sid) = self.active_server_id.clone() {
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
            BackendCmd::ProbeServerHealth(server_id) => {
                self.probe_server_health(server_id);
            }
            BackendCmd::RunServerSpeedTest(server_id) => {
                self.run_server_speed_test(server_id);
            }
            BackendCmd::ToggleServerEnabled(server_id) => {
                self.toggle_server_enabled(server_id);
            }
            BackendCmd::RemoveServerProfile(server_id) => {
                self.remove_server_profile(server_id);
            }
            BackendCmd::SelectServer {
                server_id,
                library_id,
                folder_path,
            } => {
                self.load_server_browse(server_id, library_id, folder_path);
            }
            BackendCmd::SetWindowAddress(addr) => {
                self.hyprland_window = addr;
                self.sync_hyprland_opacity(None);
            }
            BackendCmd::SetWindowVisible(vis) => {
                let became_visible = vis && !self.window_visible;
                self.window_visible = vis;
                if became_visible {
                    self.resume_deferred_media();
                    let _ = self
                        .progress_tx
                        .send((self.interpolated_position(), self.playback.duration_secs));
                } else if !vis {
                    crate::trim_allocator_heap();
                }
            }
            BackendCmd::SetUiCompact(compact) => {
                let expanded = !compact && self.ui_compact;
                self.ui_compact = compact;
                if expanded && self.window_visible {
                    self.resume_deferred_media();
                }
            }
            BackendCmd::ToggleGapless => {
                self.config.gapless_enabled = !self.config.gapless_enabled;
                self.revisions.config = self.revisions.config.wrapping_add(1);
                self.save_config_async();
                let _ = self
                    .session
                    .send(SessionCommand::SetGapless(self.config.gapless_enabled))
                    .await;
                let s = sonata_runtime::i18n::strings(self.config.language);
                self.status_line = format!(
                    "{}: {}",
                    s.gapless_playback,
                    if self.config.gapless_enabled {
                        s.enabled
                    } else {
                        s.disabled
                    }
                );
            }
            BackendCmd::SetCrossfade(secs) => {
                let clamped = sanitize_crossfade_secs(secs);
                self.config.crossfade_secs = clamped;
                self.revisions.config = self.revisions.config.wrapping_add(1);
                self.refresh_bit_transparent_dsp();
                self.save_config_async();
                let _ = self
                    .session
                    .send(SessionCommand::SetCrossfade(clamped))
                    .await;
                let s = sonata_runtime::i18n::strings(self.config.language);
                self.status_line = if clamped == 0 {
                    format!("{}: {}", s.crossfade, s.off)
                } else {
                    format!("{}: {clamped}s", s.crossfade)
                };
            }
            BackendCmd::ToggleAutomix => {
                self.config.automix_enabled = !self.config.automix_enabled;
                self.revisions.config = self.revisions.config.wrapping_add(1);
                self.save_config_async();
                let _ = self
                    .session
                    .send(SessionCommand::SetAutomix(self.config.automix_enabled))
                    .await;
                let s = sonata_runtime::i18n::strings(self.config.language);
                self.status_line = if self.config.automix_enabled {
                    s.automix_enabled_notice.to_string()
                } else {
                    s.automix_disabled_notice.to_string()
                };
            }
            BackendCmd::DownloadAutomixModels => {
                let s = sonata_runtime::i18n::strings(self.config.language);
                if self.automix_downloading {
                    self.status_line = s.automix_models_downloading_notice.to_string();
                } else {
                    self.automix_downloading = true;
                    self.automix_error = None;
                    self.revisions.connect = self.revisions.connect.wrapping_add(1);
                    self.status_line = s.automix_models_downloading_notice.to_string();
                    let service = self.automix_service.clone();
                    let int_tx = self.int_tx.clone();
                    tokio::spawn(async move {
                        let res = service.download_models().await;
                        let _ = int_tx.send(InternalEvent::AutomixModelsDownloadFinished(res));
                    });
                }
            }
            BackendCmd::DeleteAutomixModels => {
                let s = sonata_runtime::i18n::strings(self.config.language);
                match self.automix_service.delete_models() {
                    Ok(_) => {
                        self.automix_error = None;
                        self.status_line = s.automix_models_deleted_notice.to_string();
                    }
                    Err(err) => {
                        self.automix_error = Some(err.clone());
                        self.status_line = format!("{}: {err}", s.automix_models_delete_failed);
                    }
                }
                self.revisions.connect = self.revisions.connect.wrapping_add(1);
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
                let lang = self.config.language;
                if save_custom_eq_preset_state(
                    &mut self.config,
                    &mut self.status_line,
                    lang,
                    &name,
                    bands_db,
                ) {
                    self.revisions.config = self.revisions.config.wrapping_add(1);
                    self.save_config_async();
                }
            }
            BackendCmd::DeleteCustomEqPreset { name } => {
                let lang = self.config.language;
                if delete_custom_eq_preset_state(
                    &mut self.config,
                    &mut self.status_line,
                    lang,
                    &name,
                ) {
                    self.revisions.config = self.revisions.config.wrapping_add(1);
                    self.save_config_async();
                }
            }
            BackendCmd::SetDeviceAutoEqEnabled { enabled } => {
                let lang = self.config.language;
                set_device_auto_eq_enabled_state(
                    &mut self.config,
                    &mut self.last_auto_eq_device,
                    &mut self.status_line,
                    lang,
                    enabled,
                );
                self.revisions.config = self.revisions.config.wrapping_add(1);
                self.save_config_async();
                if enabled {
                    let active_device = self.effective_active_audio_device();
                    self.maybe_apply_auto_eq_for_device(&active_device).await;
                }
            }
            BackendCmd::SetDeviceEqProfile { device, preset } => {
                let lang = self.config.language;
                let is_binding = preset
                    .as_deref()
                    .map(str::trim)
                    .is_some_and(|p| !p.is_empty());
                if set_device_eq_profile_state(
                    &mut self.config,
                    &mut self.status_line,
                    lang,
                    &device,
                    preset.as_deref(),
                ) {
                    self.revisions.config = self.revisions.config.wrapping_add(1);
                    self.save_config_async();
                    if is_binding && self.config.device_auto_eq_enabled {
                        let active_device = self.effective_active_audio_device();
                        if sanitize_audio_device(&device) == active_device {
                            self.last_auto_eq_device = None;
                            self.maybe_apply_auto_eq_for_device(&active_device).await;
                        }
                    }
                }
            }
            BackendCmd::SetNormalizationMode(mode) => {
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
                match save_res {
                    Ok(()) => {
                        let s = sonata_runtime::i18n::strings(self.config.language);
                        self.scrobble_last_error = None;
                        self.status_line = s.scrobble_saved.to_string();
                    }
                    Err(err) => {
                        let s = sonata_runtime::i18n::strings(self.config.language);
                        let safe = sensitive_text(&err.to_string());
                        self.scrobble_last_error = Some(safe.clone());
                        self.status_line = format!("{}: {safe}", s.scrobble_save_failed);
                    }
                }
                self.revisions.stats = self.revisions.stats.wrapping_add(1);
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
                match save_res {
                    Ok(()) => {
                        let s = sonata_runtime::i18n::strings(self.config.language);
                        self.scrobble_last_error = None;
                        self.status_line = s.scrobble_cleared.to_string();
                    }
                    Err(err) => {
                        let s = sonata_runtime::i18n::strings(self.config.language);
                        let safe = sensitive_text(&err.to_string());
                        self.scrobble_last_error = Some(safe.clone());
                        self.status_line = format!("{}: {safe}", s.scrobble_save_failed);
                    }
                }
                self.revisions.stats = self.revisions.stats.wrapping_add(1);
            }
            BackendCmd::LoadListeningStats(window) => {
                self.refresh_listening_stats(window);
            }
            BackendCmd::ToggleConnect => {
                self.config.connect_enabled = !self.config.connect_enabled;
                self.revisions.config = self.revisions.config.wrapping_add(1);
                self.save_config_async();
                self.sync_connect_server().await;
                let s = sonata_runtime::i18n::strings(self.config.language);
                self.status_line = format!(
                    "{}: {}",
                    s.sonata_connect,
                    if self.config.connect_enabled {
                        s.enabled
                    } else {
                        s.disabled
                    }
                );
            }
            BackendCmd::SetConnectDeviceName(name) => {
                let trimmed = name.trim();
                self.config.connect_device_name = if trimmed.is_empty() {
                    sonata_runtime::config::DEFAULT_CONNECT_DEVICE_NAME.to_string()
                } else {
                    trimmed.to_string()
                };
                self.revisions.config = self.revisions.config.wrapping_add(1);
                self.save_config_async();
                if let Some(ref handle) = self.connect_handle {
                    handle.set_device_name(self.config.effective_connect_device_name().to_string());
                    self.publish_connect_snapshot();
                } else if self.config.connect_enabled {
                    self.sync_connect_server().await;
                }
                let s = sonata_runtime::i18n::strings(self.config.language);
                self.status_line = format!(
                    "{}: {}",
                    s.connect_device_updated,
                    self.config.effective_connect_device_name()
                );
            }
            BackendCmd::RegenerateConnectPin => {
                if let Some(ref handle) = self.connect_handle {
                    let next_pin = handle.regenerate_pin();
                    self.connect_pin = Some(next_pin);
                    self.revisions.connect = self.revisions.connect.wrapping_add(1);
                    let s = sonata_runtime::i18n::strings(self.config.language);
                    self.status_line = s.connect_pin_refreshed.to_string();
                }
            }
            BackendCmd::UnpairConnectDevice(device_id) => {
                if let Some(ref handle) = self.connect_handle {
                    let s = sonata_runtime::i18n::strings(self.config.language);
                    match handle.unpair_device_async(&device_id).await {
                        Ok(removed) => {
                            self.connect_paired_devices = handle.paired_devices();
                            if removed {
                                self.status_line = s.connect_device_unpaired.to_string();
                            }
                        }
                        Err(err) => {
                            let safe = sensitive_text(&err.to_string());
                            self.connect_error = Some(safe.clone());
                            self.status_line = format!("{}: {safe}", s.connect_unpair_failed);
                        }
                    }
                    self.revisions.connect = self.revisions.connect.wrapping_add(1);
                }
            }
            BackendCmd::ApproveConnectPair(request_id) => {
                if let Some(ref handle) = self.connect_handle {
                    let s = sonata_runtime::i18n::strings(self.config.language);
                    match handle.approve_pair_request_async(&request_id).await {
                        Ok(approved) => {
                            self.connect_paired_devices = handle.paired_devices();
                            self.connect_pending_pair =
                                handle.pending_pair_requests().into_iter().next();
                            if approved {
                                self.status_line = s.connect_pair_approved.to_string();
                            }
                        }
                        Err(err) => {
                            let safe = sensitive_text(&err.to_string());
                            self.connect_error = Some(safe.clone());
                            self.status_line = format!("{}: {safe}", s.connect_pair_failed);
                        }
                    }
                    self.revisions.connect = self.revisions.connect.wrapping_add(1);
                }
            }
            BackendCmd::RejectConnectPair(request_id) => {
                if let Some(ref handle) = self.connect_handle {
                    let s = sonata_runtime::i18n::strings(self.config.language);
                    if handle.reject_pair_request(&request_id) {
                        self.status_line = s.connect_pair_rejected.to_string();
                    }
                    self.connect_pending_pair = handle.pending_pair_requests().into_iter().next();
                    self.revisions.connect = self.revisions.connect.wrapping_add(1);
                }
            }
            BackendCmd::Shutdown(_) => {}
        }
    }
}
