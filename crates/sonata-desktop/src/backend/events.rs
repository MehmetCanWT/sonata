//! Internal async event handler for completed background tasks in `BackendEngine`.
//!
//! 1. **Feed & Browse Events**: applies stale-guarded YTM, search, album, artist, and collection responses.
//! 2. **Media & Lyrics Events**: updates artwork, negative-cached motion covers, lyrics, and music video state.
//! 3. **Downloads, Servers & Stats**: processes offline store refreshes, self-hosted server probes, and stats DB events.

use super::commands::sync_personal_playlists_state;
use super::state::{linux_core_paths, linux_resolver_profile, upsert_server_profile};
use super::types::{
    format_server_health_badge_for, format_server_speed_badge_for, InternalEvent, NavTarget,
    UiWindowCmd,
};
use super::{library, BackendEngine};
use sonata_core::lyrics::LyricsState;
use sonata_core::providers::ytmusic::YtMusicClient;
use sonata_runtime::player::{PlaybackStreamSource, SessionCommand};
use sonata_runtime::process::LinuxStreamResolver;
use std::collections::HashSet;
use std::sync::Arc;

const MAX_NEGATIVE_MOTION_CACHE: usize = 256;

pub(super) fn ytm_playlist_ids_match(a: &str, b: &str) -> bool {
    let norm_a = crate::settings::normalize_collection_id(a);
    let norm_b = crate::settings::normalize_collection_id(b);
    !norm_a.is_empty() && norm_a == norm_b
}

impl BackendEngine {
    pub(super) async fn handle_internal_event(&mut self, ev: InternalEvent) {
        match ev {
            InternalEvent::SignInFinished {
                req_id,
                browser_id,
                cookies,
                profile,
                avatar_path,
                ytm_playlists,
                error,
            } => {
                if req_id != self.auth_req_id {
                    return;
                }
                self.signing_in = false;
                self.revisions.auth = self.revisions.auth.wrapping_add(1);
                if let Some(err) = error {
                    self.sign_in_error = Some(err.clone());
                    self.signed_in_browser = None;
                    if self.config.desktop_ytm_browser.as_deref() == Some(&browser_id) {
                        self.config.desktop_ytm_browser = None;
                        self.revisions.config = self.revisions.config.wrapping_add(1);
                        self.save_config_async();
                    }
                    self.status_line = err;
                    self.load_home_feed();
                    self.load_explore();
                    return;
                }

                self.sign_in_error = None;
                self.cookies = cookies;
                self.ytm = YtMusicClient::new(self.http.clone(), self.cookies.clone())
                    .with_language(self.config.language.code());
                self.catalog.set_ytm(self.ytm.clone());
                let prev_ext = self.resolver.extension_manager();
                self.resolver = LinuxStreamResolver::with_profile(
                    self.http.clone(),
                    self.ytm.clone(),
                    self.cookies.clone(),
                    self.cache_db.clone(),
                    linux_core_paths(),
                    linux_resolver_profile(&self.config),
                )
                .with_catalog_session(Arc::clone(&self.catalog));
                self.resolver
                    .set_quality_tier(self.config.audio_quality)
                    .await;
                if let Some(ext) = prev_ext {
                    self.resolver.set_extension_manager(ext);
                }
                if let Some(ref store) = self.download_store {
                    self.resolver.set_downloads_store(Some(store.clone()));
                }
                let _ = self
                    .session
                    .send(SessionCommand::UpdateStreamSource(
                        Arc::new(self.resolver.clone()) as Arc<dyn PlaybackStreamSource>,
                    ))
                    .await;

                self.config.desktop_ytm_browser = Some(browser_id.clone());
                self.revisions.config = self.revisions.config.wrapping_add(1);
                self.save_config_async();
                self.signed_in_browser = Some(browser_id);
                self.ytm_profile = profile.clone();
                self.user_profile = profile;
                self.user_avatar_path = avatar_path;
                self.provider_state = self
                    .catalog
                    .set_active_provider(
                        sonata_core::providers::CatalogProvider::YouTubeMusic,
                        self.ytm_profile.clone(),
                    )
                    .await
                    .unwrap_or_else(|_| {
                        self.catalog.active_provider_state(self.ytm_profile.clone())
                    });

                self.put_library_async("ytm", ytm_playlists.clone());
                self.ytm_playlists = ytm_playlists;
                self.revisions.playlists = self.revisions.playlists.wrapping_add(1);
                let provider_name = self.catalog.active_provider().display_name();
                self.status_line = sonata_runtime::i18n::fmt_signed_in_provider(
                    self.config.language,
                    provider_name,
                );
                self.load_home_feed();
                self.load_explore();
                self.load_radio_mixes();
                self.load_library_extras();
                self.load_listening_history();
            }
            InternalEvent::AccountRefreshed {
                req_id,
                profile,
                avatar_path,
                ytm_playlists,
            } => {
                if req_id != self.auth_req_id {
                    return;
                }
                let active_provider = self.catalog.active_provider();
                if let Some(p) = profile {
                    if active_provider == sonata_core::providers::CatalogProvider::YouTubeMusic {
                        self.ytm_profile = Some(p.clone());
                    }
                    self.user_profile = Some(p);
                } else if !self.catalog.is_active_signed_in() {
                    self.user_profile = None;
                    self.user_avatar_path = None;
                }
                if avatar_path.is_some() {
                    self.user_avatar_path = avatar_path;
                }
                self.provider_state = self.catalog.active_provider_state(self.ytm_profile.clone());
                self.revisions.auth = self.revisions.auth.wrapping_add(1);
                if let Some(open_id) = self.playlist_id.as_deref() {
                    if let Some(matched) = ytm_playlists
                        .iter()
                        .find(|p| ytm_playlist_ids_match(&p.id, open_id))
                    {
                        if let Some(ref thumb) = matched.thumbnail_url {
                            if self.playlist_cover_url.as_ref() != Some(thumb) {
                                self.playlist_cover_url = Some(thumb.clone());
                                self.revisions.detail = self.revisions.detail.wrapping_add(1);
                            }
                        }
                    }
                }
                self.put_library_async("ytm", ytm_playlists.clone());
                self.ytm_playlists = ytm_playlists;
                self.revisions.playlists = self.revisions.playlists.wrapping_add(1);
                self.status_line = sonata_runtime::i18n::fmt_synced_provider_playlists(
                    self.config.language,
                    active_provider.display_name(),
                    self.ytm_playlists.len(),
                );
            }
            InternalEvent::LikeMutationFinished {
                track,
                track_id,
                title,
                target_liked,
                vllm_restore,
                error,
            } => {
                if let Some(error) = error {
                    self.apply_track_like_state(&track_id, !target_liked);
                    if !target_liked
                        && self
                            .playlist_id
                            .as_deref()
                            .is_some_and(library::is_liked_songs_playlist_id)
                    {
                        if let Some((idx, mut restored)) = vllm_restore {
                            if !self.playlist_tracks.iter().any(|t| t.id == restored.id) {
                                restored.liked = true;
                                let insert_at = idx.min(self.playlist_tracks.len());
                                self.playlist_tracks.insert(insert_at, restored);
                                self.revisions.detail = self.revisions.detail.wrapping_add(1);
                            }
                        }
                    }
                    self.status_line = error;
                } else if target_liked {
                    self.status_line =
                        sonata_runtime::i18n::fmt_liked_track(self.config.language, &title);
                    self.trigger_auto_download_liked_track(track).await;
                } else {
                    self.status_line =
                        sonata_runtime::i18n::fmt_removed_like(self.config.language, &title);
                    self.detach_liked_track_and_prune(track_id);
                }
            }
            InternalEvent::LikedPlaylistFetched { tracks } => {
                self.sync_liked_music_auto_downloads(tracks, true).await;
            }
            InternalEvent::HomeLoaded {
                req_id,
                chips,
                chip_selected,
                mut shelves,
                error,
            } => {
                if req_id != self.home_req_id {
                    return;
                }
                self.home_loading = false;
                self.home_error = error;
                if !chips.is_empty() && chip_selected.is_none() {
                    self.home_chips = chips;
                }
                if !shelves.is_empty() {
                    self.sync_loaded_shelves_liked(&mut shelves);
                    self.home_shelves = shelves;
                    let s = sonata_runtime::i18n::strings(self.config.language);
                    self.status_line = s.home_ready.to_string();
                }
                self.revisions.home = self.revisions.home.wrapping_add(1);
            }
            InternalEvent::ExploreLoaded {
                req_id,
                mut shelves,
                mood_tiles,
            } => {
                if req_id != self.explore_req_id {
                    return;
                }
                self.explore_loading = false;
                self.sync_loaded_shelves_liked(&mut shelves);
                self.explore_shelves = shelves;
                self.mood_tiles = mood_tiles;
                self.revisions.explore = self.revisions.explore.wrapping_add(1);
            }
            InternalEvent::MoodCategoryLoaded {
                req_id,
                title,
                mut shelves,
            } => {
                if req_id != self.mood_req_id {
                    return;
                }
                self.mood_page_loading = false;
                self.status_line =
                    sonata_runtime::i18n::fmt_loaded_item(self.config.language, &title);
                self.mood_page_title = title;
                self.sync_loaded_shelves_liked(&mut shelves);
                self.mood_page_shelves = shelves;
                self.revisions.explore = self.revisions.explore.wrapping_add(1);
            }
            InternalEvent::LibraryExtrasLoaded {
                req_id,
                albums,
                artists,
            } => {
                if req_id != self.auth_req_id {
                    return;
                }
                self.library_extras_loading = false;
                self.library_albums = albums;
                self.library_artists = artists;
                self.revisions.playlists = self.revisions.playlists.wrapping_add(1);
            }
            InternalEvent::RadioLoaded {
                req_id,
                mut shelves,
            } => {
                if req_id != self.radio_req_id {
                    return;
                }
                self.radio_loading = false;
                if !shelves.is_empty() {
                    self.sync_loaded_shelves_liked(&mut shelves);
                    self.radio_shelves = shelves;
                }
                self.revisions.radio = self.revisions.radio.wrapping_add(1);
            }
            InternalEvent::HistoryLoaded { req_id, mut tracks } => {
                if req_id != self.auth_req_id {
                    return;
                }
                self.history_loading = false;
                self.sync_loaded_tracks_liked(&mut tracks);
                if !tracks.is_empty() {
                    self.history_tracks = tracks.clone();
                }
                let mut seen = HashSet::new();
                let mut merged = Vec::new();
                for t in self.last_played_tracks.drain(..).chain(tracks) {
                    if !t.id.is_empty() && seen.insert(t.id.clone()) {
                        merged.push(t);
                        if merged.len() >= 50 {
                            break;
                        }
                    }
                }
                self.last_played_tracks = merged;
                self.revisions.history = self.revisions.history.wrapping_add(1);
            }
            InternalEvent::RadioQueueReady { tracks, label } => {
                if tracks.is_empty() {
                    self.status_line =
                        sonata_runtime::i18n::fmt_could_not_start(self.config.language, &label);
                    return;
                }
                let _ = self
                    .session
                    .send(SessionCommand::PlayQueue {
                        tracks,
                        start_index: 0,
                        push_history: false,
                    })
                    .await;
                self.status_line =
                    sonata_runtime::i18n::fmt_playing_item(self.config.language, &label);
            }
            InternalEvent::AutoplayTracksReady { play_seq, tracks } => {
                if play_seq != self.play_seq {
                    return;
                }
                let s = sonata_runtime::i18n::strings(self.config.language);
                if tracks.is_empty() {
                    self.playback.paused = true;
                    self.playback.loading_track = false;
                    self.playback.position_secs = 0.0;
                    self.playback.stream_badge = s.badge_finished.to_string();
                    self.status_line = s.queue_finished.to_string();
                    self.mixing_state = None;
                    self.discord_rpc.try_clear_activity();
                    return;
                }
                let mut combined = self.playback.queue.clone();
                let start_index = combined.len();
                let mut seen: HashSet<String> = combined.iter().map(|t| t.id.clone()).collect();
                for tr in tracks {
                    if seen.insert(tr.id.clone()) {
                        combined.push(tr);
                    }
                }
                if start_index >= combined.len() {
                    self.playback.paused = true;
                    self.playback.loading_track = false;
                    self.playback.position_secs = 0.0;
                    self.playback.stream_badge = s.badge_finished.to_string();
                    self.status_line = s.queue_finished.to_string();
                    self.mixing_state = None;
                    self.discord_rpc.try_clear_activity();
                    return;
                }
                let _ = self
                    .session
                    .send(SessionCommand::PlayQueue {
                        tracks: combined,
                        start_index,
                        push_history: false,
                    })
                    .await;
                self.status_line = s.playing_similar_tracks.to_string();
            }
            InternalEvent::AutoplayPrefetched { seed_key, tracks } => {
                if self.prefetched_autoplay_seed.as_deref() == Some(seed_key.as_str()) {
                    self.prefetched_autoplay_tracks = tracks;
                }
            }
            InternalEvent::ArtistResolveFallback { req_id, query } => {
                if req_id != self.album_req_id {
                    return;
                }
                self.artist_loading = false;
                self.album_loading = false;
                self.revisions.detail = self.revisions.detail.wrapping_add(1);
                self.execute_search(&query);
            }
            InternalEvent::AlbumDetailLoaded {
                req_id,
                mut album,
                error,
            } => {
                if req_id != self.album_req_id {
                    return;
                }
                self.album_loading = false;
                self.album_error = error;
                if let Some(ref mut alb) = album {
                    self.sync_loaded_tracks_liked(&mut alb.tracks);
                    self.active_nav = NavTarget::Album(alb.id.clone());
                    self.status_line =
                        sonata_runtime::i18n::fmt_loaded_item(self.config.language, &alb.title);
                }
                self.album_detail = album;
                self.revisions.detail = self.revisions.detail.wrapping_add(1);
            }
            InternalEvent::SearchSuggestionsLoaded {
                req_id,
                suggestions,
            } => {
                if req_id == self.suggest_req_id {
                    self.search_suggestions = suggestions;
                    self.revisions.search = self.revisions.search.wrapping_add(1);
                }
            }
            InternalEvent::ArtistLoaded {
                req_id,
                mut artist,
                banner_url,
                error,
            } => {
                if req_id != self.artist_req_id {
                    return;
                }
                self.artist_loading = false;
                self.artist_error = error;
                self.artist_banner_url = banner_url;
                if let Some(ref mut art) = artist {
                    self.sync_loaded_tracks_liked(&mut art.popular_tracks);
                }
                self.artist_page = artist;
                self.revisions.detail = self.revisions.detail.wrapping_add(1);
                let s = sonata_runtime::i18n::strings(self.config.language);
                self.status_line = self
                    .artist_error
                    .as_ref()
                    .map(|error| format!("{}: {error}", s.artist_failed))
                    .unwrap_or_else(|| s.artist_ready.to_string());
            }
            InternalEvent::SearchLoaded {
                req_id,
                mut tracks,
                mut rich,
                error,
            } => {
                if req_id != self.search_req_id {
                    return;
                }
                self.search_loading = false;
                if let Some(err) = error {
                    self.revisions.search = self.revisions.search.wrapping_add(1);
                    let s = sonata_runtime::i18n::strings(self.config.language);
                    self.status_line = format!("{}: {err}", s.search_failed);
                    return;
                }
                let count = tracks.len();
                self.sync_loaded_tracks_liked(&mut tracks);
                self.sync_loaded_tracks_liked(&mut rich.songs);
                self.sync_loaded_tracks_liked(&mut rich.videos);
                self.search_results = tracks;
                self.search_rich = rich;
                self.revisions.search = self.revisions.search.wrapping_add(1);
                self.status_line = sonata_runtime::i18n::fmt_found_provider_songs(
                    self.config.language,
                    self.catalog.active_provider().display_name(),
                    count,
                );
            }
            InternalEvent::CollectionLoaded {
                req_id,
                id,
                heading,
                mut tracks,
                silent_replace,
            } => {
                if req_id != self.playlist_req_id {
                    return;
                }
                self.playlist_loading = false;
                self.playlist_id = Some(id.clone());
                self.playlist_heading = heading;
                let count = tracks.len();
                if self
                    .playlist_id
                    .as_deref()
                    .is_some_and(library::is_liked_songs_playlist_id)
                {
                    self.liked_track_ids = tracks.iter().map(|t| t.id.clone()).collect();
                    self.revisions.liked = self.revisions.liked.wrapping_add(1);
                    for t in &mut tracks {
                        t.liked = true;
                    }
                    if let Some(latest_thumb) = tracks.first().and_then(|t| t.thumbnail_url.clone())
                    {
                        self.playlist_cover_url = Some(latest_thumb.clone());
                        if let Some(pl) = self.ytm_playlists.iter_mut().find(|p| p.id == "VLLM") {
                            pl.thumbnail_url = Some(latest_thumb);
                            self.revisions.playlists = self.revisions.playlists.wrapping_add(1);
                        }
                    }
                } else {
                    self.sync_loaded_tracks_liked(&mut tracks);
                }
                self.playlist_tracks = tracks.clone();
                self.revisions.detail = self.revisions.detail.wrapping_add(1);
                let reconcile_source = tracks
                    .first()
                    .map(|t| t.source)
                    .unwrap_or(sonata_core::providers::ProviderSource::YouTubeMusic);
                let reconcile_cover = self
                    .playlist_cover_url
                    .clone()
                    .or_else(|| tracks.first().and_then(|t| t.thumbnail_url.clone()));
                self.reconcile_synced_collection_if_enabled(
                    &id,
                    self.playlist_heading.clone(),
                    reconcile_source,
                    reconcile_cover,
                    tracks,
                )
                .await;
                self.status_line = if silent_replace {
                    sonata_runtime::i18n::fmt_synced_tracks(self.config.language, count)
                } else {
                    sonata_runtime::i18n::fmt_loaded_tracks(self.config.language, count)
                };
            }
            InternalEvent::CollectionAppended { req_id, mut tracks } => {
                if req_id != self.playlist_req_id || tracks.is_empty() {
                    return;
                }
                if self
                    .playlist_id
                    .as_deref()
                    .is_some_and(library::is_liked_songs_playlist_id)
                {
                    for t in &mut tracks {
                        t.liked = true;
                        self.liked_track_ids.insert(t.id.clone());
                    }
                    self.revisions.liked = self.revisions.liked.wrapping_add(1);
                } else {
                    self.sync_loaded_tracks_liked(&mut tracks);
                }
                self.playlist_tracks.extend(tracks);
                self.revisions.detail = self.revisions.detail.wrapping_add(1);
            }
            InternalEvent::LyricsReady {
                play_seq,
                track_id,
                lyrics,
                providers,
            } => {
                if play_seq == self.play_seq {
                    if let Some(track) = self.playback.current_track().filter(|t| t.id == track_id)
                    {
                        let ordered = sonata_runtime::player::order_lyrics_provider_results(
                            providers,
                            &self.config.lyrics_provider_order,
                        );
                        let valid_ordered: Vec<_> = ordered
                            .into_iter()
                            .filter(|cand| {
                                if cand.sync_kind == sonata_core::lyrics::LyricsSyncKind::Plain {
                                    return !cand.plain_lyrics.is_empty();
                                }
                                sonata_core::lyrics::has_advancing_timestamps(&cand.lines)
                                    && sonata_core::lyrics::synced_lyrics_match_duration(
                                        &cand.lines,
                                        track.duration_secs,
                                    )
                            })
                            .collect();

                        if let Some(best) = valid_ordered.first() {
                            self.active_lyrics_provider_id = Some(best.provider_id.clone());
                            self.lyrics =
                                sonata_runtime::player::lyrics_provider_result_to_state(best);
                            self.lyrics_providers = valid_ordered;
                            self.translated_lyrics = None;
                            self.romanized_lyrics = None;
                            self.revisions.lyrics = self.revisions.lyrics.wrapping_add(1);
                            self.refresh_lyrics_transforms();
                            return;
                        }

                        if let LyricsState::Synced(ref lines) = lyrics {
                            if !sonata_core::lyrics::has_advancing_timestamps(lines)
                                || !sonata_core::lyrics::synced_lyrics_match_duration(
                                    lines,
                                    track.duration_secs,
                                )
                            {
                                if matches!(self.lyrics, LyricsState::Loading) {
                                    self.lyrics = LyricsState::NotFound;
                                    self.lyrics_providers.clear();
                                    self.active_lyrics_provider_id = None;
                                    self.revisions.lyrics = self.revisions.lyrics.wrapping_add(1);
                                }
                                return;
                            }
                        }
                        self.lyrics = lyrics;
                        self.lyrics_providers.clear();
                        self.active_lyrics_provider_id = None;
                        self.translated_lyrics = None;
                        self.romanized_lyrics = None;
                        self.revisions.lyrics = self.revisions.lyrics.wrapping_add(1);
                        self.refresh_lyrics_transforms();
                    }
                }
            }
            InternalEvent::ProviderAuthFinished {
                req_id,
                provider,
                profile,
                avatar_path,
                playlists,
                error,
            } => {
                if req_id != self.auth_req_id {
                    return;
                }
                self.signing_in = false;
                self.tidal_device_auth = None;
                self.revisions.auth = self.revisions.auth.wrapping_add(1);
                if let Some(err) = error {
                    self.sign_in_error = Some(err.clone());
                    self.status_line = err;
                    return;
                }
                self.sign_in_error = None;
                self.user_profile = profile.clone();
                self.user_avatar_path = avatar_path;
                self.provider_state = self.catalog.active_provider_state(self.ytm_profile.clone());
                self.clear_provider_catalog_state();
                self.ytm_playlists = playlists;
                self.revisions.playlists = self.revisions.playlists.wrapping_add(1);
                let name = profile
                    .as_ref()
                    .map(|p| p.name.as_str())
                    .filter(|s| !s.is_empty())
                    .unwrap_or(provider.display_name());
                self.status_line = format!("Signed in to {} ({name})", provider.display_name());
                self.load_home_feed();
                self.load_explore();
                self.load_radio_mixes();
                self.load_library_extras();
                self.load_listening_history();
            }
            InternalEvent::TidalDeviceAuthStarted(res) => {
                self.signing_in = false;
                self.revisions.auth = self.revisions.auth.wrapping_add(1);
                match res {
                    Ok(session) => {
                        self.sign_in_error = None;
                        self.status_line = format!(
                            "Tidal device code ready: {} ({})",
                            session.user_code, session.verification_uri_complete
                        );
                        self.tidal_device_auth = Some(session);
                    }
                    Err(err) => {
                        self.tidal_device_auth = None;
                        self.sign_in_error = Some(err.clone());
                        self.status_line = err;
                    }
                }
            }
            InternalEvent::TidalDeviceAuthPolled {
                device_code,
                result,
            } => {
                if self
                    .tidal_device_auth
                    .as_ref()
                    .is_none_or(|s| s.device_code != device_code)
                {
                    return;
                }
                match result {
                    Ok(sonata_core::providers::tidal::TidalDeviceAuthPollOutcome::Authorized(
                        profile,
                    )) => {
                        self.tidal_device_auth = None;
                        self.sign_in_error = None;
                        self.user_profile = Some(profile.clone());
                        self.user_avatar_path = None;
                        self.provider_state =
                            self.catalog.active_provider_state(self.ytm_profile.clone());
                        self.revisions.auth = self.revisions.auth.wrapping_add(1);
                        self.clear_provider_catalog_state();
                        self.status_line = format!("Signed in to Tidal ({})", profile.name);
                        self.refresh_account();
                    }
                    Ok(sonata_core::providers::tidal::TidalDeviceAuthPollOutcome::Expired) => {
                        self.tidal_device_auth = None;
                        self.sign_in_error = Some("Tidal device code expired".to_string());
                        self.revisions.auth = self.revisions.auth.wrapping_add(1);
                    }
                    Ok(
                        sonata_core::providers::tidal::TidalDeviceAuthPollOutcome::Pending
                        | sonata_core::providers::tidal::TidalDeviceAuthPollOutcome::SlowDown,
                    ) => {}
                    Err(err) => {
                        self.sign_in_error = Some(err.clone());
                        self.revisions.auth = self.revisions.auth.wrapping_add(1);
                    }
                }
            }
            InternalEvent::RemotePlaylistDeleted { playlist_id, error } => {
                if let Some(err) = error {
                    self.status_line = format!("Delete playlist failed: {err}");
                } else {
                    let norm = crate::settings::normalize_collection_id(&playlist_id);
                    self.ytm_playlists.retain(|p| {
                        p.id != playlist_id
                            && crate::settings::normalize_collection_id(&p.id) != norm
                    });
                    self.revisions.playlists = self.revisions.playlists.wrapping_add(1);
                    self.put_library_async("ytm", self.ytm_playlists.clone());
                    if let Some(db) = self.cache_db.clone() {
                        let key_raw = format!("YTM:{playlist_id}");
                        let key_vl = format!("YTM:VL{norm}");
                        let key_norm = format!("YTM:{norm}");
                        tokio::spawn(async move {
                            let _ = tokio::task::spawn_blocking(move || {
                                db.invalidate_playlist(Some(&key_raw));
                                db.invalidate_playlist(Some(&key_vl));
                                db.invalidate_playlist(Some(&key_norm));
                            })
                            .await;
                        });
                    }
                    if self.playlist_id.as_deref().is_some_and(|open| {
                        open == playlist_id
                            || crate::settings::normalize_collection_id(open) == norm
                    }) {
                        self.active_nav = NavTarget::Library;
                        self.playlist_id = None;
                        self.playlist_tracks.clear();
                        self.revisions.detail = self.revisions.detail.wrapping_add(1);
                    }
                    self.status_line = "Playlist deleted".to_string();
                }
            }
            InternalEvent::ArtistFollowUpdated {
                channel_id,
                subscribed,
                error,
            } => {
                if let Some(err) = error {
                    if let Some(artist) = self.artist_page.as_mut() {
                        if artist.channel_id.as_deref() == Some(channel_id.as_str())
                            || artist.id == channel_id
                        {
                            artist.is_subscribed = !subscribed;
                            self.revisions.detail = self.revisions.detail.wrapping_add(1);
                        }
                    }
                    self.status_line = format!("Artist follow update failed: {err}");
                } else {
                    self.status_line = if subscribed {
                        "Following artist".to_string()
                    } else {
                        "Unfollowed artist".to_string()
                    };
                    self.load_library_extras();
                }
            }
            InternalEvent::LossyDownloadsUpgraded(report) => {
                self.upgrading_downloads = false;
                self.revisions.downloads = self.revisions.downloads.wrapping_add(1);
                self.refresh_downloads();
                self.status_line = format!(
                    "Downloads upgraded: {} FLAC upgraded ({} checked, {} unavailable, {} failed)",
                    report.upgraded, report.checked, report.unavailable, report.failed
                );
            }
            InternalEvent::LyricsTranslated {
                play_seq,
                track_id,
                target_lang,
                lines,
            } => {
                if play_seq == self.play_seq
                    && self.config.lyrics_translate
                    && self.config.language.code() == target_lang
                    && self
                        .playback
                        .current_track()
                        .is_some_and(|t| t.id == track_id)
                {
                    self.translated_lyrics = lines;
                    self.revisions.lyrics = self.revisions.lyrics.wrapping_add(1);
                }
            }
            InternalEvent::LyricsRomanized {
                play_seq,
                track_id,
                lines,
            } => {
                if play_seq == self.play_seq
                    && self.config.lyrics_romanize
                    && self
                        .playback
                        .current_track()
                        .is_some_and(|t| t.id == track_id)
                {
                    self.romanized_lyrics = lines;
                    self.revisions.lyrics = self.revisions.lyrics.wrapping_add(1);
                }
            }
            InternalEvent::MusicVideoCandidateReady {
                play_seq,
                track_id,
                candidate,
            } => {
                if play_seq == self.play_seq
                    && self
                        .playback
                        .current_track()
                        .is_some_and(|t| t.id == track_id)
                {
                    self.music_video_candidate = candidate;
                }
            }
            InternalEvent::MusicVideoStreamsReady {
                play_seq,
                track_id,
                video_id,
                result,
            } => {
                if play_seq != self.play_seq
                    || self
                        .playback
                        .current_track()
                        .is_none_or(|t| t.id != track_id)
                {
                    return;
                }
                self.video_loading = false;
                self.handle_music_video_streams_ready(video_id, result)
                    .await;
            }
            InternalEvent::ArtworkReady {
                play_seq,
                track_id,
                url,
                art_path,
                ambient_rgb,
            } => {
                if play_seq == self.play_seq
                    && self.playback.current_track().is_some_and(|track| {
                        track.id == track_id
                            && (track.thumbnail_url.as_deref() == Some(url.as_str())
                                || track
                                    .thumbnail_url
                                    .as_deref()
                                    .map(sonata_runtime::media::upscale_artwork_url)
                                    .as_deref()
                                    == Some(url.as_str()))
                    })
                {
                    self.art_path = art_path;
                    self.ambient_rgb = ambient_rgb;
                }
                crate::trim_allocator_heap();
            }
            InternalEvent::ArtworkEnhanced {
                play_seq,
                track_id,
                url,
                art_path,
                ambient_rgb,
            } => {
                if play_seq != self.play_seq {
                    return;
                }
                if let Some(track) = self
                    .playback
                    .queue
                    .iter_mut()
                    .find(|track| track.id == track_id)
                {
                    track.thumbnail_url = Some(url.clone());
                    self.revisions.queue = self.revisions.queue.wrapping_add(1);
                }
                let _ = self
                    .session
                    .send(SessionCommand::UpdateTrackThumbnail {
                        track_id: track_id.clone(),
                        url,
                    })
                    .await;
                if self
                    .playback
                    .current_track()
                    .is_some_and(|track| track.id == track_id)
                {
                    self.art_path = art_path;
                    self.ambient_rgb = ambient_rgb;
                    self.sync_discord_rpc();
                }
                crate::trim_allocator_heap();
            }
            InternalEvent::AnimatedArtworkReady {
                play_seq,
                track_id,
                path,
            } => {
                if play_seq == self.play_seq
                    && self
                        .playback
                        .current_track()
                        .is_some_and(|track| track.id == track_id)
                    && tokio::fs::metadata(&path)
                        .await
                        .is_ok_and(|meta| meta.is_file())
                {
                    self.missing_motion_covers.remove(&track_id);
                    self.motion_cover_path = Some(path);
                }
            }
            InternalEvent::AnimatedArtworkMissing { play_seq, track_id } => {
                if !track_id.is_empty() {
                    if self.missing_motion_covers.len() >= MAX_NEGATIVE_MOTION_CACHE {
                        self.missing_motion_covers.clear();
                    }
                    self.missing_motion_covers
                        .insert(track_id, std::time::Instant::now());
                }
                if play_seq == self.play_seq {
                    self.motion_cover_attempted_play_seq = Some(play_seq);
                }
            }
            InternalEvent::PlaylistCreated(pl) => {
                self.ytm_playlists.push(pl.clone());
                self.revisions.playlists = self.revisions.playlists.wrapping_add(1);
                self.put_library_async("ytm", self.ytm_playlists.clone());
                self.status_line =
                    sonata_runtime::i18n::fmt_created_playlist(self.config.language, &pl.name);
            }
            InternalEvent::PlaylistUpdated {
                playlist_id,
                title,
                cover_updated,
            } => {
                if let Some(ref new_title) = title {
                    for pl in &mut self.ytm_playlists {
                        if ytm_playlist_ids_match(&pl.id, &playlist_id) {
                            pl.name = new_title.clone();
                        }
                    }
                    self.revisions.playlists = self.revisions.playlists.wrapping_add(1);
                    if self
                        .playlist_id
                        .as_deref()
                        .is_some_and(|id| ytm_playlist_ids_match(id, &playlist_id))
                    {
                        self.playlist_heading = new_title.clone();
                        self.revisions.detail = self.revisions.detail.wrapping_add(1);
                    }
                    self.put_library_async("ytm", self.ytm_playlists.clone());
                }
                self.status_line = sonata_runtime::i18n::fmt_playlist_updated_provider(
                    self.config.language,
                    self.catalog.active_provider().display_name(),
                    cover_updated,
                );
                if let Some(id) = self.playlist_id.clone() {
                    let heading = self.playlist_heading.clone();
                    let subtitle = self.playlist_subtitle.clone();
                    let cover = self.playlist_cover_url.clone();
                    let editable = self.playlist_editable;
                    self.open_collection(id, heading, subtitle, cover, editable, true)
                        .await;
                }
                if cover_updated {
                    self.refresh_account();
                } else {
                    self.load_library_extras();
                }
            }
            InternalEvent::PlaylistTrackReorderFailed {
                playlist_id,
                previous_tracks,
                error,
            } => {
                if self
                    .playlist_id
                    .as_deref()
                    .is_some_and(|open| ytm_playlist_ids_match(open, &playlist_id))
                {
                    self.playlist_tracks = previous_tracks;
                    self.revisions.detail = self.revisions.detail.wrapping_add(1);
                }
                self.status_line = error;
            }
            InternalEvent::PlaylistTrackRemoveFailed {
                playlist_id,
                index,
                track,
                error,
            } => {
                if self.playlist_id.as_deref() == Some(playlist_id.as_str())
                    && !self.playlist_tracks.iter().any(|t| {
                        t.id == track.id
                            && (t.set_video_id.is_none() || t.set_video_id == track.set_video_id)
                    })
                {
                    let insert_at = index.min(self.playlist_tracks.len());
                    self.playlist_tracks.insert(insert_at, track);
                    self.revisions.detail = self.revisions.detail.wrapping_add(1);
                }
                self.status_line = error;
            }
            InternalEvent::AlbumSaveFailed {
                album_id,
                revert_saved,
                error,
            } => {
                if let Some(ref mut album) = self.album_detail {
                    if album.id == album_id {
                        album.saved = revert_saved;
                        self.revisions.detail = self.revisions.detail.wrapping_add(1);
                    }
                }
                self.status_line = error;
            }
            InternalEvent::PlaylistSaveFailed {
                playlist_id,
                revert_save,
                previous_entry,
                error,
            } => {
                let norm_target = crate::settings::normalize_collection_id(&playlist_id);
                if revert_save {
                    if !self
                        .ytm_playlists
                        .iter()
                        .any(|p| crate::settings::normalize_collection_id(&p.id) == norm_target)
                    {
                        if let Some(prev) = previous_entry {
                            self.ytm_playlists.push(prev);
                        }
                    }
                } else {
                    self.ytm_playlists.retain(|p| {
                        p.is_owned || crate::settings::normalize_collection_id(&p.id) != norm_target
                    });
                }
                self.revisions.playlists = self.revisions.playlists.wrapping_add(1);
                self.put_library_async("ytm", self.ytm_playlists.clone());
                self.status_line = error;
            }
            InternalEvent::UpdateChecked(info) => {
                self.checking_updates = false;
                if info.update_available {
                    self.status_line = sonata_runtime::i18n::fmt_update_available_ver(
                        self.config.language,
                        &info.latest_version,
                    );
                }
                self.update_info = Some(info);
            }
            InternalEvent::UpdateCheckFailed(err) => {
                self.checking_updates = false;
                tracing::warn!(error = %err, "desktop update check failed");
            }
            InternalEvent::DownloadsLoaded {
                tracks,
                collections,
                synced_collection_ids,
                total_bytes,
            } => {
                self.downloaded_track_ids = tracks.iter().map(|t| t.track_id.clone()).collect();
                self.downloaded_tracks = tracks;
                self.downloaded_collections = collections;
                self.synced_collection_ids = synced_collection_ids;
                self.downloads_total_bytes = total_bytes;
                self.revisions.downloads = self.revisions.downloads.wrapping_add(1);
                if self.playlist_id.as_deref() == Some("SONATA:DOWNLOADS") {
                    self.playlist_tracks = self
                        .downloaded_tracks
                        .iter()
                        .map(|d| d.to_track())
                        .collect();
                    self.revisions.detail = self.revisions.detail.wrapping_add(1);
                }
            }
            InternalEvent::PlaylistTrackAddedToSynced { playlist_id, track } => {
                let norm_id =
                    sonata_runtime::downloads::normalize_collection_ownership_id(&playlist_id)
                        .to_string();
                if self.synced_collection_ids.contains(&norm_id) {
                    let title = self
                        .ytm_playlists
                        .iter()
                        .find(|p| {
                            sonata_runtime::downloads::normalize_collection_ownership_id(&p.id)
                                == norm_id
                        })
                        .map(|p| p.name.clone())
                        .or_else(|| {
                            self.personal_playlists
                                .iter()
                                .find(|p| p.id == norm_id)
                                .map(|p| p.name.clone())
                        })
                        .unwrap_or_else(|| self.playlist_heading.clone());
                    let source = track.source;
                    let art = track.thumbnail_url.clone();
                    self.enqueue_synced_collection_tracks(norm_id, title, source, art, vec![track])
                        .await;
                }
            }
            InternalEvent::PlaylistTrackRemovedFromSynced {
                playlist_id,
                track_id,
            } => {
                let norm_id =
                    sonata_runtime::downloads::normalize_collection_ownership_id(&playlist_id)
                        .to_string();
                if self.synced_collection_ids.contains(&norm_id) {
                    if let Some(owners) = self.in_flight_collection_owners.get_mut(&track_id) {
                        owners.retain(|c| {
                            sonata_runtime::downloads::normalize_collection_ownership_id(
                                &c.collection_id,
                            ) != norm_id
                        });
                        if owners.is_empty() {
                            self.in_flight_collection_owners.remove(&track_id);
                        }
                    }
                    if let Some(store) = self.download_store.clone() {
                        let int_tx = self.int_tx.clone();
                        tokio::spawn(async move {
                            if store
                                .detach_collection_and_prune_if_orphaned_async(track_id, norm_id)
                                .await
                                .unwrap_or(false)
                            {
                                let (tracks_res, cols_res, synced_res, bytes_res) = tokio::join!(
                                    store.list_tracks_async(),
                                    store.list_collections_async(),
                                    store.list_synced_collection_ids_async(),
                                    store.total_bytes_async(),
                                );
                                let _ = int_tx.send(InternalEvent::DownloadsLoaded {
                                    tracks: tracks_res.unwrap_or_default(),
                                    collections: cols_res.unwrap_or_default(),
                                    synced_collection_ids: synced_res
                                        .unwrap_or_default()
                                        .into_iter()
                                        .collect(),
                                    total_bytes: bytes_res.unwrap_or(0),
                                });
                            }
                        });
                    }
                }
            }
            InternalEvent::TrackDownloadFinished {
                track_id,
                title,
                result,
                refresh_after,
            } => {
                self.downloading_track_ids.remove(&track_id);
                let extra_owners = self.in_flight_collection_owners.remove(&track_id);
                match result {
                    Ok(()) => {
                        self.downloaded_track_ids.insert(track_id.clone());
                        if let (Some(owners), Some(store)) =
                            (extra_owners, self.download_store.clone())
                        {
                            let active_synced = self.synced_collection_ids.clone();
                            let int_tx = self.int_tx.clone();
                            tokio::spawn(async move {
                                let mut attached = false;
                                for owner in owners {
                                    let norm = sonata_runtime::downloads::normalize_collection_ownership_id(&owner.collection_id);
                                    if active_synced.contains(norm) {
                                        let _ = store
                                            .attach_track_to_collection_async(
                                                track_id.clone(),
                                                owner,
                                            )
                                            .await;
                                        attached = true;
                                    }
                                }
                                if attached {
                                    let (tracks_res, cols_res, synced_res, bytes_res) = tokio::join!(
                                        store.list_tracks_async(),
                                        store.list_collections_async(),
                                        store.list_synced_collection_ids_async(),
                                        store.total_bytes_async(),
                                    );
                                    let _ = int_tx.send(InternalEvent::DownloadsLoaded {
                                        tracks: tracks_res.unwrap_or_default(),
                                        collections: cols_res.unwrap_or_default(),
                                        synced_collection_ids: synced_res
                                            .unwrap_or_default()
                                            .into_iter()
                                            .collect(),
                                        total_bytes: bytes_res.unwrap_or(0),
                                    });
                                }
                            });
                        }
                        self.status_line = sonata_runtime::i18n::fmt_downloaded_track(
                            self.config.language,
                            &title,
                        );
                        if refresh_after {
                            self.refresh_downloads();
                        }
                    }
                    Err(err) => {
                        self.status_line = sonata_runtime::i18n::fmt_download_failed(
                            self.config.language,
                            &title,
                            &err,
                        );
                    }
                }
                self.revisions.downloads = self.revisions.downloads.wrapping_add(1);
            }
            InternalEvent::CollectionDownloadFinished {
                collection_id,
                title,
                saved,
                errors,
            } => {
                if let Some(cid) = collection_id {
                    self.collection_download_tasks.remove(&cid);
                }
                self.refresh_downloads();
                self.status_line = sonata_runtime::i18n::fmt_downloaded_collection(
                    self.config.language,
                    saved,
                    &title,
                    errors,
                );
            }
            InternalEvent::ServerTested { server_id, result } => {
                let s = sonata_runtime::i18n::strings(self.config.language);
                if let Some(sid) = server_id {
                    let badge = match &result {
                        Ok(msg) => msg.clone(),
                        Err(err) => format!("{}: {err}", s.error_label),
                    };
                    self.server_statuses.insert(sid, badge);
                }
                match &result {
                    Ok(msg) => self.status_line = format!("{}: {msg}", s.server_ok),
                    Err(err) => {
                        self.status_line = format!("{}: {err}", s.server_connection_failed);
                    }
                }
                self.server_test_result = Some(result);
                self.revisions.servers = self.revisions.servers.wrapping_add(1);
            }
            InternalEvent::ServerSaved { profile, message } => {
                let active_id = profile.id.clone();
                if let Some(mount) = profile.local_mount_path.as_ref() {
                    let _ = self.win_tx.send(UiWindowCmd::AllowAssetDir(mount.clone()));
                }
                upsert_server_profile(&mut self.server_profiles, profile);
                let save_paths = self.paths.clone();
                let save_list = self.server_profiles.clone();
                let int_tx = self.int_tx.clone();
                let lang = self.config.language;
                tokio::spawn(async move {
                    let save_res = tokio::task::spawn_blocking(move || {
                        sonata_core::providers::servers::save_server_profiles(
                            &save_paths,
                            &save_list,
                        )
                    })
                    .await
                    .unwrap_or_else(|e| {
                        Err(sonata_core::error::CoreError::internal(e.to_string()))
                    });
                    if let Err(err) = save_res {
                        let s = sonata_runtime::i18n::strings(lang);
                        let _ = int_tx.send(InternalEvent::ServerTested {
                            server_id: None,
                            result: Err(format!("{}: {err}", s.server_save_failed)),
                        });
                    }
                });
                self.active_server_id = Some(active_id.clone());
                self.server_test_result = Some(Ok(message.clone()));
                self.revisions.servers = self.revisions.servers.wrapping_add(1);
                self.status_line = message;
                self.probe_server_health(active_id.clone());
                self.load_server_browse(active_id, None, None);
            }
            InternalEvent::ServerHealthProbed { server_id, report } => {
                let badge = format_server_health_badge_for(&report, self.config.language);
                self.server_statuses.insert(server_id.clone(), badge);
                self.server_health.insert(server_id, report);
                self.revisions.servers = self.revisions.servers.wrapping_add(1);
            }
            InternalEvent::ServerSpeedTestFinished { server_id, report } => {
                self.server_speed_testing.remove(&server_id);
                let s = sonata_runtime::i18n::strings(self.config.language);
                let badge = format_server_speed_badge_for(&report, self.config.language);
                self.server_statuses
                    .insert(server_id.clone(), badge.clone());
                self.status_line = format!("{}: {badge}", s.speed_test);
                self.server_speed_tests.insert(server_id, report);
                self.revisions.servers = self.revisions.servers.wrapping_add(1);
            }
            InternalEvent::LocalMusicScanned { req_id, scan } => {
                if req_id != self.local_scan_req_id || !self.config.local_music_enabled {
                    return;
                }
                self.local_scanning = false;
                let track_count = scan.tracks.len();
                let album_count = scan.albums.len();
                self.local_scan = scan;
                self.revisions.local = self.revisions.local.wrapping_add(1);
                self.status_line = sonata_runtime::i18n::fmt_local_scan_summary(
                    self.config.language,
                    track_count,
                    album_count,
                );
            }
            InternalEvent::PersonalPlaylistsLoaded(playlists) => {
                let open_pl = self.playlist_id.clone();
                sync_personal_playlists_state(
                    &mut self.personal_playlists,
                    open_pl.as_deref(),
                    &mut self.playlist_heading,
                    &mut self.playlist_cover_url,
                    &mut self.playlist_tracks,
                    playlists,
                );
                self.revisions.playlists = self.revisions.playlists.wrapping_add(1);
                if open_pl.is_some() {
                    self.revisions.detail = self.revisions.detail.wrapping_add(1);
                }
            }
            InternalEvent::StatsDbOpened(db_opt) => {
                self.stats_db = db_opt;
                if self.stats_db.is_some() {
                    self.refresh_listening_stats(self.stats_window);
                } else {
                    self.stats_loading = false;
                    self.revisions.stats = self.revisions.stats.wrapping_add(1);
                }
            }
            InternalEvent::StatsLoaded { window, summary } => {
                if window == self.stats_window {
                    self.stats_summary = summary;
                    self.stats_loading = false;
                    self.revisions.stats = self.revisions.stats.wrapping_add(1);
                }
            }
            InternalEvent::ScrobbleError(err) => {
                self.scrobble_last_error = err;
                self.revisions.stats = self.revisions.stats.wrapping_add(1);
            }
            InternalEvent::ServerBrowseLoaded {
                req_id,
                server_id,
                folder_path,
                libraries,
                artists,
                albums,
                playlists,
                tracks,
                error,
            } => {
                if req_id != self.server_req_id {
                    return;
                }
                self.server_loading = false;
                self.active_server_id = Some(server_id.clone());
                self.server_current_folder = folder_path;
                self.revisions.servers = self.revisions.servers.wrapping_add(1);
                let s = sonata_runtime::i18n::strings(self.config.language);
                if let Some(err) = error {
                    self.server_statuses
                        .insert(server_id, format!("{}: {err}", s.error_label));
                    self.status_line = format!("{}: {err}", s.server_error);
                    return;
                }
                self.server_statuses
                    .insert(server_id, s.connected_label.to_string());
                self.server_libraries = libraries;
                self.server_artists = artists;
                self.server_albums = albums;
                self.server_playlists = playlists;
                self.server_tracks = tracks;
            }
            InternalEvent::AutomixModelsDownloadFinished(res) => {
                self.automix_downloading = false;
                let s = sonata_runtime::i18n::strings(self.config.language);
                match res {
                    Ok(_) => {
                        self.automix_error = None;
                        self.status_line = s.automix_models_downloaded_notice.to_string();
                    }
                    Err(err) => {
                        let localized = sonata_runtime::i18n::localize_automix_error(
                            self.config.language,
                            &err,
                        );
                        self.automix_error = Some(localized.clone());
                        self.status_line =
                            format!("{}: {localized}", s.automix_models_download_failed);
                    }
                }
                self.revisions.connect = self.revisions.connect.wrapping_add(1);
            }
            InternalEvent::StatusMessage(msg) => {
                self.status_line = msg;
            }
        }
    }
}
