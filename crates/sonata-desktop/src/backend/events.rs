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
use sonata_runtime::player::{PlaybackStreamSource, SessionCommand, TrackMediaLoader};
use sonata_runtime::process::LinuxStreamResolver;
use std::collections::HashSet;
use std::sync::Arc;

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
                if let Some(err) = error {
                    self.published.auth.mutate(|a| {
                        a.signing_in = false;
                        a.sign_in_error = Some(err.clone());
                        a.signed_in_browser = None;
                    });
                    if self.published.config.desktop_ytm_browser.as_deref() == Some(&browser_id) {
                        self.published
                            .config
                            .mutate(|c| c.desktop_ytm_browser = None);
                        self.save_config_async();
                    }
                    self.published.status.mutate(|st| st.status_line = err);
                    self.load_home_feed();
                    self.load_explore();
                    return;
                }

                self.cookies = cookies;
                self.ytm = YtMusicClient::new(self.http.clone(), self.cookies.clone())
                    .with_language(self.published.config.language.code());
                self.catalog.set_ytm(self.ytm.clone());
                let prev_ext = self.resolver.extension_manager();
                self.resolver = LinuxStreamResolver::with_profile(
                    self.http.clone(),
                    self.ytm.clone(),
                    self.cookies.clone(),
                    self.cache_db.clone(),
                    linux_core_paths(),
                    linux_resolver_profile(&self.published.config),
                )
                .with_catalog_session(Arc::clone(&self.catalog));
                self.resolver
                    .set_quality_tier(self.published.config.audio_quality)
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

                self.published
                    .config
                    .mutate(|c| c.desktop_ytm_browser = Some(browser_id.clone()));
                self.save_config_async();
                self.ytm_profile = profile.clone();
                let next_provider_state = self
                    .catalog
                    .set_active_provider(
                        sonata_core::providers::CatalogProvider::YouTubeMusic,
                        self.ytm_profile.clone(),
                    )
                    .await
                    .unwrap_or_else(|_| {
                        self.catalog.active_provider_state(self.ytm_profile.clone())
                    });
                self.published.auth.mutate(|a| {
                    a.signing_in = false;
                    a.sign_in_error = None;
                    a.signed_in_browser = Some(browser_id);
                    a.user_profile = profile;
                    a.user_avatar_path = avatar_path;
                    a.provider_state = next_provider_state;
                });

                self.put_library_async("ytm", ytm_playlists.clone());
                self.published
                    .playlists
                    .mutate(|pl| pl.ytm_playlists = ytm_playlists);
                let provider_name = self.catalog.active_provider().display_name();
                let lang = self.published.config.language;
                self.published.status.mutate(|st| {
                    st.status_line =
                        sonata_runtime::i18n::fmt_signed_in_provider(lang, provider_name);
                });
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
                let active_signed_in = self.catalog.is_active_signed_in();
                if let Some(ref p) = profile {
                    if active_provider == sonata_core::providers::CatalogProvider::YouTubeMusic {
                        self.ytm_profile = Some(p.clone());
                    }
                }
                let next_provider_state =
                    self.catalog.active_provider_state(self.ytm_profile.clone());
                self.published.auth.mutate(|a| {
                    if let Some(p) = profile {
                        a.user_profile = Some(p);
                    } else if !active_signed_in {
                        a.user_profile = None;
                        a.user_avatar_path = None;
                    }
                    if avatar_path.is_some() {
                        a.user_avatar_path = avatar_path;
                    }
                    a.provider_state = next_provider_state;
                });
                if let Some(open_id) = self.published.detail.playlist_id.as_deref() {
                    if let Some(matched) = ytm_playlists
                        .iter()
                        .find(|p| ytm_playlist_ids_match(&p.id, open_id))
                    {
                        if let Some(ref thumb) = matched.thumbnail_url {
                            if self.published.detail.playlist_cover_url.as_ref() != Some(thumb) {
                                let next_thumb = thumb.clone();
                                self.published
                                    .detail
                                    .mutate(|d| d.playlist_cover_url = Some(next_thumb));
                            }
                        }
                    }
                }
                self.put_library_async("ytm", ytm_playlists.clone());
                let count = ytm_playlists.len();
                self.published
                    .playlists
                    .mutate(|pl| pl.ytm_playlists = ytm_playlists);
                let lang = self.published.config.language;
                self.published.status.mutate(|st| {
                    st.status_line = sonata_runtime::i18n::fmt_synced_provider_playlists(
                        lang,
                        active_provider.display_name(),
                        count,
                    );
                });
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
                            .published
                            .detail
                            .playlist_id
                            .as_deref()
                            .is_some_and(library::is_liked_songs_playlist_id)
                    {
                        if let Some((idx, mut restored)) = vllm_restore {
                            if !self
                                .published
                                .detail
                                .playlist_tracks
                                .iter()
                                .any(|t| t.id == restored.id)
                            {
                                restored.liked = true;
                                self.published.detail.mutate(|d| {
                                    let insert_at = idx.min(d.playlist_tracks.len());
                                    d.playlist_tracks.insert(insert_at, restored);
                                });
                            }
                        }
                    }
                    self.published.status.mutate(|st| st.status_line = error);
                } else if target_liked {
                    let lang = self.published.config.language;
                    self.published.status.mutate(|st| {
                        st.status_line = sonata_runtime::i18n::fmt_liked_track(lang, &title);
                    });
                    self.trigger_auto_download_liked_track(track).await;
                } else {
                    let lang = self.published.config.language;
                    self.published.status.mutate(|st| {
                        st.status_line = sonata_runtime::i18n::fmt_removed_like(lang, &title);
                    });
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
                let has_shelves = !shelves.is_empty();
                if has_shelves {
                    self.sync_loaded_shelves_liked(&mut shelves);
                }
                self.published.home.mutate(|h| {
                    h.home_loading = false;
                    h.home_error = error;
                    if !chips.is_empty() && chip_selected.is_none() {
                        h.home_chips = chips;
                    }
                    if has_shelves {
                        h.home_shelves = shelves;
                    }
                });
                if has_shelves {
                    let s = sonata_runtime::i18n::strings(self.published.config.language);
                    self.published
                        .status
                        .mutate(|st| st.status_line = s.home_ready.to_string());
                }
            }
            InternalEvent::ExploreLoaded {
                req_id,
                mut shelves,
                mood_tiles,
            } => {
                if req_id != self.explore_req_id {
                    return;
                }
                self.sync_loaded_shelves_liked(&mut shelves);
                self.published.explore.mutate(|ex| {
                    ex.explore_loading = false;
                    ex.explore_shelves = shelves;
                    ex.mood_tiles = mood_tiles;
                });
            }
            InternalEvent::MoodCategoryLoaded {
                req_id,
                title,
                mut shelves,
            } => {
                if req_id != self.mood_req_id {
                    return;
                }
                let lang = self.published.config.language;
                self.published.status.mutate(|st| {
                    st.status_line = sonata_runtime::i18n::fmt_loaded_item(lang, &title)
                });
                self.sync_loaded_shelves_liked(&mut shelves);
                self.published.explore.mutate(|ex| {
                    ex.mood_page_loading = false;
                    ex.mood_page_title = title;
                    ex.mood_page_shelves = shelves;
                });
            }
            InternalEvent::LibraryExtrasLoaded {
                req_id,
                albums,
                artists,
            } => {
                if req_id != self.auth_req_id {
                    return;
                }
                self.published.playlists.mutate(|pl| {
                    pl.library_extras_loading = false;
                    pl.library_albums = albums;
                    pl.library_artists = artists;
                });
            }
            InternalEvent::RadioLoaded {
                req_id,
                mut shelves,
            } => {
                if req_id != self.radio_req_id {
                    return;
                }
                let has_shelves = !shelves.is_empty();
                if has_shelves {
                    self.sync_loaded_shelves_liked(&mut shelves);
                }
                self.published.radio.mutate(|r| {
                    r.radio_loading = false;
                    if has_shelves {
                        r.radio_shelves = shelves;
                    }
                });
            }
            InternalEvent::HistoryLoaded { req_id, mut tracks } => {
                if req_id != self.auth_req_id {
                    return;
                }
                self.sync_loaded_tracks_liked(&mut tracks);
                self.published.history.mutate(|h| {
                    h.history_loading = false;
                    if !tracks.is_empty() {
                        h.history_tracks = tracks.clone();
                    }
                    let mut seen = HashSet::new();
                    let mut merged = Vec::new();
                    for t in h.last_played_tracks.drain(..).chain(tracks) {
                        if !t.id.is_empty() && seen.insert(t.id.clone()) {
                            merged.push(t);
                            if merged.len() >= 50 {
                                break;
                            }
                        }
                    }
                    h.last_played_tracks = merged;
                });
            }
            InternalEvent::RadioQueueReady { tracks, label } => {
                let lang = self.published.config.language;
                if tracks.is_empty() {
                    self.published.status.mutate(|st| {
                        st.status_line = sonata_runtime::i18n::fmt_could_not_start(lang, &label);
                    });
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
                self.published.status.mutate(|st| {
                    st.status_line = sonata_runtime::i18n::fmt_playing_item(lang, &label);
                });
            }
            InternalEvent::AutoplayTracksReady { play_seq, tracks } => {
                if play_seq != self.play_seq {
                    return;
                }
                let s = sonata_runtime::i18n::strings(self.published.config.language);
                if tracks.is_empty() {
                    self.playback_position_secs = 0.0;
                    self.published.playback.mutate(|p| {
                        p.paused = true;
                        p.loading_track = false;
                        p.stream_badge = s.badge_finished.to_string();
                        p.mixing_state = None;
                    });
                    self.published
                        .status
                        .mutate(|st| st.status_line = s.queue_finished.to_string());
                    self.discord_rpc.try_clear_activity();
                    return;
                }
                let mut combined = self.published.queue.queue.clone();
                let start_index = combined.len();
                let mut seen: HashSet<String> = combined.iter().map(|t| t.id.clone()).collect();
                for tr in tracks {
                    if seen.insert(tr.id.clone()) {
                        combined.push(tr);
                    }
                }
                if start_index >= combined.len() {
                    self.playback_position_secs = 0.0;
                    self.published.playback.mutate(|p| {
                        p.paused = true;
                        p.loading_track = false;
                        p.stream_badge = s.badge_finished.to_string();
                        p.mixing_state = None;
                    });
                    self.published
                        .status
                        .mutate(|st| st.status_line = s.queue_finished.to_string());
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
                self.published
                    .status
                    .mutate(|st| st.status_line = s.playing_similar_tracks.to_string());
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
                self.published.detail.mutate(|d| {
                    d.artist_loading = false;
                    d.album_loading = false;
                });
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
                let loaded_nav_and_status = if let Some(ref mut alb) = album {
                    self.sync_loaded_tracks_liked(&mut alb.tracks);
                    Some((
                        NavTarget::Album { id: alb.id.clone() },
                        sonata_runtime::i18n::fmt_loaded_item(
                            self.published.config.language,
                            &alb.title,
                        ),
                    ))
                } else {
                    None
                };
                self.published.detail.mutate(|d| {
                    d.album_loading = false;
                    d.album_error = error;
                    d.album_detail = album;
                });
                if let Some((nav, status_line)) = loaded_nav_and_status {
                    self.published.status.mutate(|st| {
                        st.active_nav = nav;
                        st.status_line = status_line;
                    });
                }
            }
            InternalEvent::SearchSuggestionsLoaded {
                req_id,
                suggestions,
            } => {
                if req_id == self.suggest_req_id {
                    self.published
                        .search
                        .mutate(|s| s.search_suggestions = suggestions);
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
                if let Some(ref mut art) = artist {
                    self.sync_loaded_tracks_liked(&mut art.popular_tracks);
                }
                let s = sonata_runtime::i18n::strings(self.published.config.language);
                let next_status = error
                    .as_ref()
                    .map(|err| format!("{}: {err}", s.artist_failed))
                    .unwrap_or_else(|| s.artist_ready.to_string());
                self.published.detail.mutate(|d| {
                    d.artist_loading = false;
                    d.artist_error = error;
                    d.artist_banner_url = banner_url;
                    d.artist_page = artist;
                });
                self.published
                    .status
                    .mutate(|st| st.status_line = next_status);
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
                if let Some(err) = error {
                    self.published.search.mutate(|s| s.search_loading = false);
                    let s = sonata_runtime::i18n::strings(self.published.config.language);
                    self.published
                        .status
                        .mutate(|st| st.status_line = format!("{}: {err}", s.search_failed));
                    return;
                }
                let count = tracks.len();
                self.sync_loaded_tracks_liked(&mut tracks);
                self.sync_loaded_tracks_liked(&mut rich.songs);
                self.sync_loaded_tracks_liked(&mut rich.videos);
                self.published.search.mutate(|s| {
                    s.search_loading = false;
                    s.search_results = tracks;
                    s.search_rich = rich;
                });
                let lang = self.published.config.language;
                let provider_name = self.catalog.active_provider().display_name();
                self.published.status.mutate(|st| {
                    st.status_line =
                        sonata_runtime::i18n::fmt_found_provider_songs(lang, provider_name, count);
                });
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
                let count = tracks.len();
                let is_liked_songs = library::is_liked_songs_playlist_id(&id);
                let mut liked_cover_update = None;
                if is_liked_songs {
                    let liked_ids: HashSet<String> = tracks.iter().map(|t| t.id.clone()).collect();
                    self.published
                        .liked
                        .mutate(|l| l.liked_track_ids = liked_ids);
                    for t in &mut tracks {
                        t.liked = true;
                    }
                    if let Some(latest_thumb) = tracks.first().and_then(|t| t.thumbnail_url.clone())
                    {
                        liked_cover_update = Some(latest_thumb.clone());
                        if self
                            .published
                            .playlists
                            .ytm_playlists
                            .iter()
                            .any(|p| p.id == "VLLM")
                        {
                            self.published.playlists.mutate(|pl| {
                                if let Some(item) =
                                    pl.ytm_playlists.iter_mut().find(|p| p.id == "VLLM")
                                {
                                    item.thumbnail_url = Some(latest_thumb);
                                }
                            });
                        }
                    }
                } else {
                    self.sync_loaded_tracks_liked(&mut tracks);
                }
                self.published.detail.mutate(|d| {
                    d.playlist_loading = false;
                    d.playlist_id = Some(id.clone());
                    d.playlist_heading = heading;
                    if let Some(thumb) = liked_cover_update {
                        d.playlist_cover_url = Some(thumb);
                    }
                    d.playlist_tracks = tracks.clone();
                });
                let reconcile_source = tracks
                    .first()
                    .map(|t| t.source)
                    .unwrap_or(sonata_core::providers::ProviderSource::YouTubeMusic);
                let reconcile_cover = self
                    .published
                    .detail
                    .playlist_cover_url
                    .clone()
                    .or_else(|| tracks.first().and_then(|t| t.thumbnail_url.clone()));
                let reconcile_heading = self.published.detail.playlist_heading.clone();
                self.reconcile_synced_collection_if_enabled(
                    &id,
                    reconcile_heading,
                    reconcile_source,
                    reconcile_cover,
                    tracks,
                )
                .await;
                let lang = self.published.config.language;
                self.published.status.mutate(|st| {
                    st.status_line = if silent_replace {
                        sonata_runtime::i18n::fmt_synced_tracks(lang, count)
                    } else {
                        sonata_runtime::i18n::fmt_loaded_tracks(lang, count)
                    };
                });
            }
            InternalEvent::CollectionAppended { req_id, mut tracks } => {
                if req_id != self.playlist_req_id || tracks.is_empty() {
                    return;
                }
                if self
                    .published
                    .detail
                    .playlist_id
                    .as_deref()
                    .is_some_and(library::is_liked_songs_playlist_id)
                {
                    self.published.liked.mutate(|l| {
                        for t in &mut tracks {
                            t.liked = true;
                            l.liked_track_ids.insert(t.id.clone());
                        }
                    });
                } else {
                    self.sync_loaded_tracks_liked(&mut tracks);
                }
                self.published
                    .detail
                    .mutate(|d| d.playlist_tracks.extend(tracks));
            }
            InternalEvent::LyricsReady {
                play_seq,
                track_id,
                lyrics,
                providers,
            } => {
                if play_seq == self.play_seq {
                    if let Some(track) = self.current_track().filter(|t| t.id == track_id) {
                        let resolved = TrackMediaLoader::resolve_lyrics_candidates(
                            providers,
                            &self.published.config.lyrics_provider_order,
                            track.duration_secs,
                        );
                        if resolved.active_provider_id.is_some() {
                            self.published.lyrics.mutate(|l| {
                                l.active_lyrics_provider_id = resolved.active_provider_id;
                                l.lyrics = resolved.lyrics;
                                l.lyrics_providers = resolved.providers;
                                l.translated_lyrics = None;
                                l.romanized_lyrics = None;
                            });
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
                                if matches!(self.published.lyrics.lyrics, LyricsState::Loading) {
                                    self.published.lyrics.mutate(|l| {
                                        l.lyrics = LyricsState::NotFound;
                                        l.lyrics_providers.clear();
                                        l.active_lyrics_provider_id = None;
                                    });
                                }
                                return;
                            }
                        }
                        self.published.lyrics.mutate(|l| {
                            l.lyrics = lyrics;
                            l.lyrics_providers.clear();
                            l.active_lyrics_provider_id = None;
                            l.translated_lyrics = None;
                            l.romanized_lyrics = None;
                        });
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
                if let Some(err) = error {
                    self.published.auth.mutate(|a| {
                        a.signing_in = false;
                        a.tidal_device_auth = None;
                        a.sign_in_error = Some(err.clone());
                    });
                    self.published.status.mutate(|st| st.status_line = err);
                    return;
                }
                let next_provider_state =
                    self.catalog.active_provider_state(self.ytm_profile.clone());
                self.published.auth.mutate(|a| {
                    a.signing_in = false;
                    a.tidal_device_auth = None;
                    a.sign_in_error = None;
                    a.user_profile = profile.clone();
                    a.user_avatar_path = avatar_path;
                    a.provider_state = next_provider_state;
                });
                self.clear_provider_catalog_state();
                self.published
                    .playlists
                    .mutate(|pl| pl.ytm_playlists = playlists);
                let name = profile
                    .as_ref()
                    .map(|p| p.name.as_str())
                    .filter(|s| !s.is_empty())
                    .unwrap_or(provider.display_name());
                self.published.status.mutate(|st| {
                    st.status_line = format!("Signed in to {} ({name})", provider.display_name());
                });
                self.load_home_feed();
                self.load_explore();
                self.load_radio_mixes();
                self.load_library_extras();
                self.load_listening_history();
            }
            InternalEvent::TidalDeviceAuthStarted(res) => match res {
                Ok(session) => {
                    let status = format!(
                        "Tidal device code ready: {} ({})",
                        session.user_code, session.verification_uri_complete
                    );
                    self.published.auth.mutate(|a| {
                        a.signing_in = false;
                        a.sign_in_error = None;
                        a.tidal_device_auth = Some(session);
                    });
                    self.published.status.mutate(|st| st.status_line = status);
                }
                Err(err) => {
                    self.published.auth.mutate(|a| {
                        a.signing_in = false;
                        a.tidal_device_auth = None;
                        a.sign_in_error = Some(err.clone());
                    });
                    self.published.status.mutate(|st| st.status_line = err);
                }
            },
            InternalEvent::TidalDeviceAuthPolled {
                device_code,
                result,
            } => {
                if self
                    .published
                    .auth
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
                        let next_provider_state =
                            self.catalog.active_provider_state(self.ytm_profile.clone());
                        let profile_name = profile.name.clone();
                        self.published.auth.mutate(|a| {
                            a.tidal_device_auth = None;
                            a.sign_in_error = None;
                            a.user_profile = Some(profile);
                            a.user_avatar_path = None;
                            a.provider_state = next_provider_state;
                        });
                        self.clear_provider_catalog_state();
                        self.published.status.mutate(|st| {
                            st.status_line = format!("Signed in to Tidal ({profile_name})");
                        });
                        self.refresh_account();
                    }
                    Ok(sonata_core::providers::tidal::TidalDeviceAuthPollOutcome::Expired) => {
                        self.published.auth.mutate(|a| {
                            a.tidal_device_auth = None;
                            a.sign_in_error = Some("Tidal device code expired".to_string());
                        });
                    }
                    Ok(
                        sonata_core::providers::tidal::TidalDeviceAuthPollOutcome::Pending
                        | sonata_core::providers::tidal::TidalDeviceAuthPollOutcome::SlowDown,
                    ) => {}
                    Err(err) => {
                        self.published
                            .auth
                            .mutate(|a| a.sign_in_error = Some(err.clone()));
                    }
                }
            }
            InternalEvent::RemotePlaylistDeleted { playlist_id, error } => {
                if let Some(err) = error {
                    self.published.status.mutate(|st| {
                        st.status_line = format!("Delete playlist failed: {err}");
                    });
                    return;
                }
                let norm = crate::settings::normalize_collection_id(&playlist_id);
                let next_playlists = self.published.playlists.mutate(|pl| {
                    pl.ytm_playlists.retain(|p| {
                        p.id != playlist_id
                            && crate::settings::normalize_collection_id(&p.id) != norm
                    });
                    pl.ytm_playlists.clone()
                });
                self.put_library_async("ytm", next_playlists);
                if let Some(db) = self.cache_db.clone() {
                    let key_raw = super::library::desktop_playlist_cache_key(&playlist_id);
                    let is_ytm =
                        sonata_core::providers::catalog::provider_from_catalog_id(&playlist_id)
                            .is_none();
                    let key_vl = format!("YTM:VL{norm}");
                    let key_norm = format!("YTM:{norm}");
                    tokio::spawn(async move {
                        let _ = tokio::task::spawn_blocking(move || {
                            db.invalidate_playlist(Some(&key_raw));
                            if is_ytm {
                                db.invalidate_playlist(Some(&key_vl));
                                db.invalidate_playlist(Some(&key_norm));
                            }
                        })
                        .await;
                    });
                }
                if self
                    .published
                    .detail
                    .playlist_id
                    .as_deref()
                    .is_some_and(|open| {
                        open == playlist_id
                            || crate::settings::normalize_collection_id(open) == norm
                    })
                {
                    self.published
                        .status
                        .mutate(|st| st.active_nav = NavTarget::Library);
                    self.published.detail.mutate(|d| {
                        d.playlist_id = None;
                        d.playlist_tracks.clear();
                    });
                }
                self.published
                    .status
                    .mutate(|st| st.status_line = "Playlist deleted".to_string());
            }
            InternalEvent::ArtistFollowUpdated {
                channel_id,
                subscribed,
                error,
            } => {
                if let Some(err) = error {
                    let matches_artist =
                        self.published
                            .detail
                            .artist_page
                            .as_ref()
                            .is_some_and(|artist| {
                                artist.channel_id.as_deref() == Some(channel_id.as_str())
                                    || artist.id == channel_id
                            });
                    if matches_artist {
                        self.published.detail.mutate(|d| {
                            if let Some(artist) = d.artist_page.as_mut() {
                                artist.is_subscribed = !subscribed;
                            }
                        });
                    }
                    self.published.status.mutate(|st| {
                        st.status_line = format!("Artist follow update failed: {err}");
                    });
                } else {
                    self.published.status.mutate(|st| {
                        st.status_line = if subscribed {
                            "Following artist".to_string()
                        } else {
                            "Unfollowed artist".to_string()
                        };
                    });
                    self.load_library_extras();
                }
            }
            InternalEvent::LossyDownloadsUpgraded(report) => {
                self.published
                    .downloads
                    .mutate(|d| d.upgrading_downloads = false);
                self.refresh_downloads();
                self.published.status.mutate(|st| {
                    st.status_line = format!(
                        "Downloads upgraded: {} FLAC upgraded ({} checked, {} unavailable, {} failed)",
                        report.upgraded, report.checked, report.unavailable, report.failed
                    );
                });
            }
            InternalEvent::LyricsTranslated {
                play_seq,
                track_id,
                target_lang,
                lines,
            } => {
                if play_seq == self.play_seq
                    && self.published.config.lyrics_translate
                    && self.published.config.language.code() == target_lang
                    && self.current_track().is_some_and(|t| t.id == track_id)
                {
                    self.published
                        .lyrics
                        .mutate(|l| l.translated_lyrics = lines);
                }
            }
            InternalEvent::LyricsRomanized {
                play_seq,
                track_id,
                lines,
            } => {
                if play_seq == self.play_seq
                    && self.published.config.lyrics_romanize
                    && self.current_track().is_some_and(|t| t.id == track_id)
                {
                    self.published.lyrics.mutate(|l| l.romanized_lyrics = lines);
                }
            }
            InternalEvent::MusicVideoCandidateReady {
                play_seq,
                track_id,
                candidate,
            } => {
                if play_seq == self.play_seq
                    && self.current_track().is_some_and(|t| t.id == track_id)
                {
                    self.music_video_candidate = candidate;
                    self.sync_music_video_slice();
                }
            }
            InternalEvent::MusicVideoStreamsReady {
                play_seq,
                track_id,
                video_id,
                result,
            } => {
                if play_seq != self.play_seq
                    || self.current_track().is_none_or(|t| t.id != track_id)
                {
                    return;
                }
                self.published.playback.mutate(|p| p.video_loading = false);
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
                    && self.current_track().is_some_and(|track| {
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
                    self.published.playback.mutate(|p| {
                        p.art_path = art_path;
                        p.ambient_rgb = ambient_rgb;
                    });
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
                if self.published.queue.queue.iter().any(|t| t.id == track_id) {
                    let next_url = url.clone();
                    self.published.queue.mutate(|q| {
                        if let Some(track) = q.queue.iter_mut().find(|t| t.id == track_id) {
                            track.thumbnail_url = Some(next_url);
                        }
                    });
                }
                let _ = self
                    .session
                    .send(SessionCommand::UpdateTrackThumbnail {
                        track_id: track_id.clone(),
                        url,
                    })
                    .await;
                if self
                    .current_track()
                    .is_some_and(|track| track.id == track_id)
                {
                    self.published.playback.mutate(|p| {
                        p.art_path = art_path;
                        p.ambient_rgb = ambient_rgb;
                    });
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
                        .current_track()
                        .is_some_and(|track| track.id == track_id)
                    && tokio::fs::metadata(&path)
                        .await
                        .is_ok_and(|meta| meta.is_file())
                {
                    self.media_loader.mark_motion_cover_ready(&track_id);
                    self.published
                        .playback
                        .mutate(|p| p.motion_cover_path = Some(path));
                }
            }
            InternalEvent::AnimatedArtworkMissing { play_seq, track_id } => {
                self.media_loader
                    .mark_motion_cover_missing(play_seq, self.play_seq, track_id);
            }
            InternalEvent::PlaylistCreated(pl) => {
                let next_playlists = self.published.playlists.mutate(|list| {
                    list.ytm_playlists.push(pl.clone());
                    list.ytm_playlists.clone()
                });
                self.put_library_async("ytm", next_playlists);
                let lang = self.published.config.language;
                self.published.status.mutate(|st| {
                    st.status_line = sonata_runtime::i18n::fmt_created_playlist(lang, &pl.name);
                });
            }
            InternalEvent::PlaylistUpdated {
                playlist_id,
                title,
                cover_updated,
            } => {
                if let Some(ref new_title) = title {
                    let next_playlists = self.published.playlists.mutate(|list| {
                        for pl in &mut list.ytm_playlists {
                            if ytm_playlist_ids_match(&pl.id, &playlist_id) {
                                pl.name = new_title.clone();
                            }
                        }
                        list.ytm_playlists.clone()
                    });
                    if self
                        .published
                        .detail
                        .playlist_id
                        .as_deref()
                        .is_some_and(|id| ytm_playlist_ids_match(id, &playlist_id))
                    {
                        self.published
                            .detail
                            .mutate(|d| d.playlist_heading = new_title.clone());
                    }
                    self.put_library_async("ytm", next_playlists);
                }
                let lang = self.published.config.language;
                let provider_name = self.catalog.active_provider().display_name();
                self.published.status.mutate(|st| {
                    st.status_line = sonata_runtime::i18n::fmt_playlist_updated_provider(
                        lang,
                        provider_name,
                        cover_updated,
                    );
                });
                if let Some(id) = self.published.detail.playlist_id.clone() {
                    let heading = self.published.detail.playlist_heading.clone();
                    let subtitle = self.published.detail.playlist_subtitle.clone();
                    let cover = self.published.detail.playlist_cover_url.clone();
                    let editable = self.published.detail.playlist_editable;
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
                    .published
                    .detail
                    .playlist_id
                    .as_deref()
                    .is_some_and(|open| ytm_playlist_ids_match(open, &playlist_id))
                {
                    self.published
                        .detail
                        .mutate(|d| d.playlist_tracks = previous_tracks);
                }
                self.published.status.mutate(|st| st.status_line = error);
            }
            InternalEvent::PlaylistTrackRemoveFailed {
                playlist_id,
                index,
                track,
                error,
            } => {
                if self.published.detail.playlist_id.as_deref() == Some(playlist_id.as_str())
                    && !self.published.detail.playlist_tracks.iter().any(|t| {
                        t.id == track.id
                            && (t.set_video_id.is_none() || t.set_video_id == track.set_video_id)
                    })
                {
                    self.published.detail.mutate(|d| {
                        let insert_at = index.min(d.playlist_tracks.len());
                        d.playlist_tracks.insert(insert_at, track);
                    });
                }
                self.published.status.mutate(|st| st.status_line = error);
            }
            InternalEvent::AlbumSaveFailed {
                album_id,
                revert_saved,
                error,
            } => {
                if self
                    .published
                    .detail
                    .album_detail
                    .as_ref()
                    .is_some_and(|a| a.id == album_id)
                {
                    self.published.detail.mutate(|d| {
                        if let Some(ref mut album) = d.album_detail {
                            album.saved = revert_saved;
                        }
                    });
                }
                self.published.status.mutate(|st| st.status_line = error);
            }
            InternalEvent::PlaylistSaveFailed {
                playlist_id,
                revert_save,
                previous_entry,
                error,
            } => {
                let norm_target = crate::settings::normalize_collection_id(&playlist_id);
                let next_playlists = self.published.playlists.mutate(|list| {
                    if revert_save {
                        if !list
                            .ytm_playlists
                            .iter()
                            .any(|p| crate::settings::normalize_collection_id(&p.id) == norm_target)
                        {
                            if let Some(prev) = previous_entry {
                                list.ytm_playlists.push(prev);
                            }
                        }
                    } else {
                        list.ytm_playlists.retain(|p| {
                            p.is_owned
                                || crate::settings::normalize_collection_id(&p.id) != norm_target
                        });
                    }
                    list.ytm_playlists.clone()
                });
                self.put_library_async("ytm", next_playlists);
                self.published.status.mutate(|st| st.status_line = error);
            }
            InternalEvent::UpdateChecked(info) => {
                let lang = self.published.config.language;
                self.published.status.mutate(|st| {
                    st.checking_updates = false;
                    if info.update_available {
                        st.status_line = sonata_runtime::i18n::fmt_update_available_ver(
                            lang,
                            &info.latest_version,
                        );
                    }
                    st.update_info = Some(info);
                });
            }
            InternalEvent::UpdateCheckFailed(err) => {
                self.published
                    .status
                    .mutate(|st| st.checking_updates = false);
                tracing::warn!(error = %err, "desktop update check failed");
            }
            InternalEvent::DownloadsLoaded {
                tracks,
                collections,
                synced_collection_ids,
                total_bytes,
            } => {
                let ids: HashSet<String> = tracks.iter().map(|t| t.track_id.clone()).collect();
                let open_dl_tracks =
                    if self.published.detail.playlist_id.as_deref() == Some("SONATA:DOWNLOADS") {
                        Some(tracks.iter().map(|d| d.to_track()).collect::<Vec<_>>())
                    } else {
                        None
                    };
                self.published.downloads.mutate(|d| {
                    d.downloaded_track_ids = ids;
                    d.downloaded_tracks = tracks;
                    d.downloaded_collections = collections;
                    d.synced_collection_ids = synced_collection_ids;
                    d.downloads_total_bytes = total_bytes;
                });
                if let Some(dl_tracks) = open_dl_tracks {
                    self.published
                        .detail
                        .mutate(|d| d.playlist_tracks = dl_tracks);
                }
            }
            InternalEvent::PlaylistTrackAddedToSynced { playlist_id, track } => {
                let norm_id =
                    sonata_runtime::downloads::normalize_collection_ownership_id(&playlist_id)
                        .to_string();
                if self
                    .published
                    .downloads
                    .synced_collection_ids
                    .contains(&norm_id)
                {
                    let title = self
                        .published
                        .playlists
                        .ytm_playlists
                        .iter()
                        .find(|p| {
                            sonata_runtime::downloads::normalize_collection_ownership_id(&p.id)
                                == norm_id
                        })
                        .map(|p| p.name.clone())
                        .or_else(|| {
                            self.published
                                .playlists
                                .personal_playlists
                                .iter()
                                .find(|p| p.id == norm_id)
                                .map(|p| p.name.clone())
                        })
                        .unwrap_or_else(|| self.published.detail.playlist_heading.clone());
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
                if self
                    .published
                    .downloads
                    .synced_collection_ids
                    .contains(&norm_id)
                {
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
                self.published
                    .downloads
                    .mutate(|d| d.downloading_track_ids.remove(&track_id));
                let extra_owners = self.in_flight_collection_owners.remove(&track_id);
                let lang = self.published.config.language;
                match result {
                    Ok(()) => {
                        self.published
                            .downloads
                            .mutate(|d| d.downloaded_track_ids.insert(track_id.clone()));
                        if let (Some(owners), Some(store)) =
                            (extra_owners, self.download_store.clone())
                        {
                            let active_synced =
                                self.published.downloads.synced_collection_ids.clone();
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
                        self.published.status.mutate(|st| {
                            st.status_line =
                                sonata_runtime::i18n::fmt_downloaded_track(lang, &title);
                        });
                        if refresh_after {
                            self.refresh_downloads();
                        }
                    }
                    Err(err) => {
                        self.published.status.mutate(|st| {
                            st.status_line =
                                sonata_runtime::i18n::fmt_download_failed(lang, &title, &err);
                        });
                    }
                }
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
                let lang = self.published.config.language;
                self.published.status.mutate(|st| {
                    st.status_line = sonata_runtime::i18n::fmt_downloaded_collection(
                        lang, saved, &title, errors,
                    );
                });
            }
            InternalEvent::ServerTested { server_id, result } => {
                let s = sonata_runtime::i18n::strings(self.published.config.language);
                let next_status = match &result {
                    Ok(msg) => format!("{}: {msg}", s.server_ok),
                    Err(err) => format!("{}: {err}", s.server_connection_failed),
                };
                self.published.servers.mutate(|sv| {
                    if let Some(sid) = server_id {
                        let badge = match &result {
                            Ok(msg) => msg.clone(),
                            Err(err) => format!("{}: {err}", s.error_label),
                        };
                        sv.server_statuses.insert(sid, badge);
                    }
                    sv.server_test_result = Some(result);
                });
                self.published
                    .status
                    .mutate(|st| st.status_line = next_status);
            }
            InternalEvent::ServerSaved { profile, message } => {
                let active_id = profile.id.clone();
                if let Some(mount) = profile.local_mount_path.as_ref() {
                    let _ = self.win_tx.send(UiWindowCmd::AllowAssetDir(mount.clone()));
                }
                let save_list = self.published.servers.mutate(|sv| {
                    upsert_server_profile(&mut sv.server_profiles, profile);
                    sv.active_server_id = Some(active_id.clone());
                    sv.server_test_result = Some(Ok(message.clone()));
                    sv.server_profiles.clone()
                });
                let save_paths = self.paths.clone();
                let int_tx = self.int_tx.clone();
                let lang = self.published.config.language;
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
                self.published.status.mutate(|st| st.status_line = message);
                self.probe_server_health(active_id.clone());
                self.load_server_browse(active_id, None, None);
            }
            InternalEvent::ServerHealthProbed { server_id, report } => {
                let badge = format_server_health_badge_for(&report, self.published.config.language);
                self.published.servers.mutate(|sv| {
                    sv.server_statuses.insert(server_id.clone(), badge);
                    sv.server_health.insert(server_id, report);
                });
            }
            InternalEvent::ServerSpeedTestFinished { server_id, report } => {
                let lang = self.published.config.language;
                let s = sonata_runtime::i18n::strings(lang);
                let badge = format_server_speed_badge_for(&report, lang);
                self.published.servers.mutate(|sv| {
                    sv.server_speed_testing.remove(&server_id);
                    sv.server_statuses.insert(server_id.clone(), badge.clone());
                    sv.server_speed_tests.insert(server_id, report);
                });
                self.published
                    .status
                    .mutate(|st| st.status_line = format!("{}: {badge}", s.speed_test));
            }
            InternalEvent::LocalMusicScanned { req_id, scan } => {
                if req_id != self.local_scan_req_id || !self.published.config.local_music_enabled {
                    return;
                }
                let track_count = scan.tracks.len();
                let album_count = scan.albums.len();
                self.published.local.mutate(|l| {
                    l.local_scanning = false;
                    l.local_scan = scan;
                });
                let lang = self.published.config.language;
                self.published.status.mutate(|st| {
                    st.status_line = sonata_runtime::i18n::fmt_local_scan_summary(
                        lang,
                        track_count,
                        album_count,
                    );
                });
            }
            InternalEvent::PersonalPlaylistsLoaded(playlists) => {
                let open_pl = self.published.detail.playlist_id.clone();
                let mut next_heading = self.published.detail.playlist_heading.clone();
                let mut next_cover = self.published.detail.playlist_cover_url.clone();
                let mut next_tracks = self.published.detail.playlist_tracks.clone();
                self.published.playlists.mutate(|pl| {
                    sync_personal_playlists_state(
                        &mut pl.personal_playlists,
                        open_pl.as_deref(),
                        &mut next_heading,
                        &mut next_cover,
                        &mut next_tracks,
                        playlists,
                    );
                });
                if open_pl.is_some() {
                    self.published.detail.mutate(|d| {
                        d.playlist_heading = next_heading;
                        d.playlist_cover_url = next_cover;
                        d.playlist_tracks = next_tracks;
                    });
                }
            }
            InternalEvent::StatsDbOpened(db_opt) => {
                self.stats_db = db_opt;
                if self.stats_db.is_some() {
                    self.refresh_listening_stats(self.published.stats.stats_window);
                } else {
                    self.published.stats.mutate(|st| st.stats_loading = false);
                }
            }
            InternalEvent::StatsLoaded { window, summary } => {
                if window == self.published.stats.stats_window {
                    self.published.stats.mutate(|st| {
                        st.stats_summary = summary;
                        st.stats_loading = false;
                    });
                }
            }
            InternalEvent::ScrobbleError(err) => {
                self.scrobble_last_error = err;
                let next_scrobble = self.scrobble_ui_status();
                self.published
                    .stats
                    .mutate(|st| st.scrobble_status = next_scrobble);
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
                let s = sonata_runtime::i18n::strings(self.published.config.language);
                if let Some(err) = error {
                    self.published.servers.mutate(|sv| {
                        sv.server_loading = false;
                        sv.active_server_id = Some(server_id.clone());
                        sv.server_current_folder = folder_path;
                        sv.server_statuses
                            .insert(server_id, format!("{}: {err}", s.error_label));
                    });
                    self.published
                        .status
                        .mutate(|st| st.status_line = format!("{}: {err}", s.server_error));
                    return;
                }
                self.published.servers.mutate(|sv| {
                    sv.server_loading = false;
                    sv.active_server_id = Some(server_id.clone());
                    sv.server_current_folder = folder_path;
                    sv.server_statuses
                        .insert(server_id, s.connected_label.to_string());
                    sv.server_libraries = libraries;
                    sv.server_artists = artists;
                    sv.server_albums = albums;
                    sv.server_playlists = playlists;
                    sv.server_tracks = tracks;
                });
            }
            InternalEvent::AutomixModelsDownloadFinished(res) => {
                self.automix_downloading = false;
                let lang = self.published.config.language;
                let s = sonata_runtime::i18n::strings(lang);
                match res {
                    Ok(_) => {
                        self.automix_error = None;
                        self.published.status.mutate(|st| {
                            st.status_line = s.automix_models_downloaded_notice.to_string();
                        });
                    }
                    Err(err) => {
                        let localized = sonata_runtime::i18n::localize_automix_error(lang, &err);
                        self.automix_error = Some(localized.clone());
                        self.published.status.mutate(|st| {
                            st.status_line =
                                format!("{}: {localized}", s.automix_models_download_failed);
                        });
                    }
                }
                let status = self.automix_service.models_status();
                let err = self.automix_error.clone();
                self.published.connect.mutate(|c| {
                    c.automix_models_ready = status.ready;
                    c.automix_models_downloading = false;
                    c.automix_models_total_bytes = status.total_bytes;
                    c.automix_models_error = err;
                });
            }
            InternalEvent::StatusMessage(msg) => {
                self.published.status.mutate(|st| st.status_line = msg);
            }
        }
    }
}
