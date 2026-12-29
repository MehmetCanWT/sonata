//! Library browsing, search, playlist mutations, and cache/account management for the Sonata TUI.
//!
//! 1. **Search & Browse**: provider-mode switching, song search across YouTube Music and Spotify, and progressive playlist loading with cache backing.
//! 2. **Library Mutations**: liking/unliking tracks, creating YouTube Music playlists, adding/removing playlist items, and importing Spotify playlists.
//! 3. **Cache & Account**: adjusts active media cache limits and refreshes browser session cookies and playlists.

use super::state::count_tui_playlist_add_targets;
use super::{
    resolve_tui_playlist_add_targets, ActiveModal, App, AppEvent, FocusPane, ServerBrowserState,
    ServerBrowserTab, ServerFormState, SidebarEntry, TuiPlaylistAddTarget,
};
use sonata_core::cache::enforce_media_cache_limit_async;
use sonata_core::playlists::{
    is_personal_track_id, PersonalPlaylistStore, PERSONAL_PLAYLIST_ID_PREFIX,
};
use sonata_core::providers::servers::ServerKind;
use sonata_core::providers::spotify::extract_playlist_id;
use sonata_core::providers::{CatalogProvider, Playlist, ProviderSource, Track};
use sonata_runtime::config::AppConfig;
use sonata_runtime::downloads::{
    download_track_into_store, fetch_liked_tracks_for_provider_sync, sync_liked_tracks_into_store,
    upgrade_lossy_downloads_in_store, DownloadTrackContext, LIKED_MUSIC_COLLECTION_ID,
};
use sonata_runtime::player::SessionCommand;
use std::collections::HashSet;
use std::sync::atomic::Ordering;
use std::sync::Arc;

pub(super) use sonata_core::providers::is_liked_songs_playlist_id;

impl App {
    pub(super) fn apply_liked_set_to_tracks(&self, tracks: &mut [Track]) {
        for track in tracks {
            track.liked = self.liked_track_ids.contains(&track.id);
        }
    }

    pub(super) fn set_visible_tracks_synced(&mut self, mut tracks: Vec<Track>) {
        self.apply_liked_set_to_tracks(&mut tracks);
        self.visible_tracks = tracks;
    }

    pub(super) fn sync_loaded_tracks_liked(&mut self, tracks: &mut [Track]) {
        for track in tracks {
            if track.liked {
                self.liked_track_ids.insert(track.id.clone());
            } else if self.liked_track_ids.contains(&track.id) {
                track.liked = true;
            }
        }
    }

    pub(super) fn apply_track_like_state(&mut self, track_id: &str, liked: bool) {
        if liked {
            self.liked_track_ids.insert(track_id.to_string());
        } else {
            self.liked_track_ids.remove(track_id);
        }
        for t in &mut self.visible_tracks {
            if t.id == track_id {
                t.liked = liked;
            }
        }
        for t in &mut self.playback.queue {
            if t.id == track_id {
                t.liked = liked;
            }
        }
        for t in &mut self.server_tracks {
            if t.id == track_id {
                t.liked = liked;
            }
        }
        for t in &mut self.local_scan.tracks {
            if t.id == track_id {
                t.liked = liked;
            }
        }
        for pl in &mut self.personal_playlists {
            for t in &mut pl.tracks {
                if t.id == track_id {
                    t.liked = liked;
                }
            }
        }
        if !liked
            && self
                .current_playlist_id
                .as_deref()
                .is_some_and(is_liked_songs_playlist_id)
        {
            let prev_sel = self.track_table_state.selected();
            self.visible_tracks.retain(|t| t.id != track_id);
            if self.visible_tracks.is_empty() {
                self.track_table_state.select(None);
            } else if let Some(sel) = prev_sel {
                self.track_table_state
                    .select(Some(sel.min(self.visible_tracks.len() - 1)));
            }
        }
        self.enqueue_session_cmd(SessionCommand::UpdateTrackLiked {
            track_id: track_id.to_string(),
            liked,
        });
    }
    pub(crate) fn cycle_active_provider(&mut self, forward: bool) {
        let order = [
            CatalogProvider::YouTubeMusic,
            CatalogProvider::Deezer,
            CatalogProvider::Tidal,
            CatalogProvider::Qobuz,
        ];
        let cur = self.catalog.active_provider();
        let idx = order.iter().position(|p| *p == cur).unwrap_or(0);
        let next = if forward {
            order[(idx + 1) % order.len()]
        } else {
            order[(idx + order.len() - 1) % order.len()]
        };
        self.set_active_provider(next);
    }

    pub(crate) fn set_active_provider(&mut self, provider: CatalogProvider) {
        let lang = self.config.language;
        let s = sonata_runtime::i18n::strings(lang);
        self.tidal_device_auth = None;
        self.current_playlist_id = None;
        self.visible_tracks.clear();
        self.liked_track_ids.clear();
        let label = provider.display_name().to_string();
        self.status_line = s.provider_active_status.replace("{provider}", &label);
        let catalog = Arc::clone(&self.catalog);
        let tx = self.tx.clone();
        let personal_only = self.config.personal_only_mode;
        tokio::spawn(async move {
            let s = sonata_runtime::i18n::strings(lang);
            if let Err(err) = catalog.set_active_provider(provider, None).await {
                let _ = tx.send(AppEvent::StatusMessage(
                    s.provider_switch_failed.replace("{err}", &err.to_string()),
                ));
                return;
            }
            let (profile, playlists) = if personal_only {
                (None, Vec::new())
            } else {
                let (p, pl) = tokio::join!(
                    catalog.fetch_account_profile(),
                    catalog.fetch_library_playlists()
                );
                (p.ok().flatten(), pl.unwrap_or_default())
            };
            let _ = tx.send(AppEvent::ProviderLibraryLoaded {
                playlists,
                profile,
                message: Some(s.provider_switched_status.replace("{provider}", &label)),
            });
        });
    }

    pub(crate) fn refresh_active_provider_library(&mut self, message: Option<String>) {
        if self.config.personal_only_mode {
            return;
        }
        let catalog = Arc::clone(&self.catalog);
        let tx = self.tx.clone();
        tokio::spawn(async move {
            let (p, pl) = tokio::join!(
                catalog.fetch_account_profile(),
                catalog.fetch_library_playlists()
            );
            let _ = tx.send(AppEvent::ProviderLibraryLoaded {
                playlists: pl.unwrap_or_default(),
                profile: p.ok().flatten(),
                message,
            });
        });
    }

    fn spawn_token_sign_in<F, Fut>(&mut self, provider_name: &'static str, sign_in: F)
    where
        F: FnOnce(Arc<sonata_runtime::catalog::CatalogSession>) -> Fut + Send + 'static,
        Fut: std::future::Future<
                Output = anyhow::Result<sonata_core::providers::catalog::AccountProfile>,
            > + Send,
    {
        let lang = self.config.language;
        let s = sonata_runtime::i18n::strings(lang);
        let catalog = Arc::clone(&self.catalog);
        let tx = self.tx.clone();
        self.status_line = s.provider_signing_in.replace("{provider}", provider_name);
        tokio::spawn(async move {
            let s = sonata_runtime::i18n::strings(lang);
            match sign_in(Arc::clone(&catalog)).await {
                Ok(profile) => {
                    let playlists = catalog.fetch_library_playlists().await.unwrap_or_default();
                    let name = profile.name.clone();
                    let _ = tx.send(AppEvent::ProviderLibraryLoaded {
                        playlists,
                        profile: Some(profile),
                        message: Some(
                            s.provider_signed_in_as
                                .replace("{provider}", provider_name)
                                .replace("{name}", &name),
                        ),
                    });
                }
                Err(err) => {
                    let safe = sonata_core::redaction::sensitive_text(&err.to_string());
                    let _ = tx.send(AppEvent::StatusMessage(
                        s.provider_signin_failed
                            .replace("{provider}", provider_name)
                            .replace("{err}", &safe),
                    ));
                }
            }
        });
    }

    pub(crate) fn sign_in_deezer_arl(&mut self, arl: &str) {
        let arl = arl.trim().to_string();
        if arl.is_empty() {
            return;
        }
        self.spawn_token_sign_in("Deezer", move |catalog| async move {
            catalog.sign_in_deezer_arl(&arl).await
        });
    }

    pub(crate) fn sign_in_qobuz_token(&mut self, token: &str) {
        let token = token.trim().to_string();
        if token.is_empty() {
            return;
        }
        self.spawn_token_sign_in("Qobuz", move |catalog| async move {
            catalog.sign_in_qobuz_token(&token).await
        });
    }

    pub(crate) fn start_tidal_device_auth(&mut self) {
        let s = sonata_runtime::i18n::strings(self.config.language);
        let catalog = Arc::clone(&self.catalog);
        let tx = self.tx.clone();
        self.status_line = s.provider_tidal_starting.to_string();
        tokio::spawn(async move {
            let res = catalog
                .start_tidal_device_auth()
                .await
                .map_err(|e| sonata_core::redaction::sensitive_text(&e.to_string()));
            let _ = tx.send(AppEvent::TidalDeviceAuthStarted(res));
        });
    }

    pub(crate) fn poll_tidal_device_auth(&mut self) {
        let Some(session) = self.tidal_device_auth.clone() else {
            return;
        };
        let expired_msg = sonata_runtime::i18n::strings(self.config.language)
            .provider_tidal_expired
            .to_string();
        let catalog = Arc::clone(&self.catalog);
        let tx = self.tx.clone();
        tokio::spawn(async move {
            let res = catalog
                .poll_tidal_device_auth(&session.device_code)
                .await
                .map_err(|e| sonata_core::redaction::sensitive_text(&e.to_string()))
                .and_then(|outcome| match outcome {
                    sonata_core::providers::tidal::TidalDeviceAuthPollOutcome::Authorized(_) => {
                        Ok(true)
                    }
                    sonata_core::providers::tidal::TidalDeviceAuthPollOutcome::Pending
                    | sonata_core::providers::tidal::TidalDeviceAuthPollOutcome::SlowDown => {
                        Ok(false)
                    }
                    sonata_core::providers::tidal::TidalDeviceAuthPollOutcome::Expired => {
                        Err(expired_msg)
                    }
                });
            let _ = tx.send(AppEvent::TidalDeviceAuthPolled(res));
        });
    }

    pub(crate) fn sign_out_provider(&mut self, provider: CatalogProvider) {
        let lang = self.config.language;
        let s = sonata_runtime::i18n::strings(lang);
        if provider == CatalogProvider::Tidal {
            self.tidal_device_auth = None;
        }
        if provider == CatalogProvider::YouTubeMusic {
            self.ytm_profile = None;
        }
        let was_active = provider == self.catalog.active_provider();
        if was_active {
            self.active_profile = None;
            self.ytm_playlists.clear();
            self.current_playlist_id = None;
            self.visible_tracks.clear();
            self.rebuild_sidebar();
        }
        let label = provider.display_name().to_string();
        let signed_out_msg = s.provider_signed_out.replace("{provider}", &label);
        self.status_line = signed_out_msg.clone();
        let catalog = Arc::clone(&self.catalog);
        let tx = self.tx.clone();
        let personal_only = self.config.personal_only_mode;
        tokio::spawn(async move {
            catalog.sign_out_provider(provider, None).await;
            let (profile, playlists) = if personal_only {
                (None, Vec::new())
            } else {
                let (p, pl) = tokio::join!(
                    catalog.fetch_account_profile(),
                    catalog.fetch_library_playlists()
                );
                (p.ok().flatten(), pl.unwrap_or_default())
            };
            let _ = tx.send(AppEvent::ProviderLibraryLoaded {
                playlists,
                profile,
                message: Some(signed_out_msg),
            });
        });
    }

    pub(crate) fn cycle_audio_quality(&mut self, forward: bool) {
        let next = if forward {
            self.config.audio_quality.next()
        } else {
            self.config.audio_quality.prev()
        };
        self.config.audio_quality = next;
        self.catalog.set_audio_quality(next);
        let resolver = self.resolver.clone();
        tokio::spawn(async move {
            resolver.set_quality_tier(next).await;
        });
        self.save_config_async();
        let s = sonata_runtime::i18n::strings(self.config.language);
        self.status_line = format!(
            "{}: {}",
            s.audio_quality,
            sonata_runtime::i18n::audio_quality_label(self.config.language, next)
        );
    }

    pub(crate) fn toggle_auto_upgrade_downloads_to_flac(&mut self) {
        self.config.auto_upgrade_downloads_to_flac = !self.config.auto_upgrade_downloads_to_flac;
        self.save_config_async();
        let s = sonata_runtime::i18n::strings(self.config.language);
        self.status_line = format!(
            "{}: {}",
            s.auto_upgrade_downloads_flac,
            if self.config.auto_upgrade_downloads_to_flac {
                s.enabled
            } else {
                s.disabled
            }
        );
    }

    pub(crate) fn upgrade_lossy_downloads(&mut self) {
        if self.upgrading_downloads || self.config.personal_only_mode {
            return;
        }
        let Some(store) = self.download_store.clone() else {
            let s = sonata_runtime::i18n::strings(self.config.language);
            self.status_line = s.downloads_store_unavailable.to_string();
            return;
        };
        self.upgrading_downloads = true;
        let s = sonata_runtime::i18n::strings(self.config.language);
        self.status_line = s.flac_upgrade_checking.to_string();
        let resolver = self.resolver.clone();
        let http = self.http.clone();
        let cache_db = self.cache_db.clone();
        let limit_bytes = self.config.downloads_limit_bytes();
        let lang = self.config.language;
        let tx = self.tx.clone();
        tokio::spawn(async move {
            let ctx = DownloadTrackContext {
                store: &store,
                resolver: &resolver,
                http: &http,
                cache_db: cache_db.as_ref(),
                hifi: true,
                limit_bytes,
                lang,
            };
            let report = upgrade_lossy_downloads_in_store(&ctx).await;
            let _ = tx.send(AppEvent::LosslessUpgradeFinished(report));
        });
    }

    pub(crate) fn cycle_smart_sync_interval(&mut self, forward: bool) {
        let choices = sonata_runtime::config::SMART_SYNC_INTERVAL_OPTIONS;
        let cur = sonata_runtime::config::sanitize_smart_sync_interval_hours(
            self.config.smart_sync_interval_hours,
        );
        let idx = choices.iter().position(|&h| h == cur).unwrap_or(2);
        let next = if forward {
            choices[(idx + 1) % choices.len()]
        } else {
            choices[(idx + choices.len() - 1) % choices.len()]
        };
        self.config.smart_sync_interval_hours = next;
        self.save_config_async();
        let s = sonata_runtime::i18n::strings(self.config.language);
        self.status_line = format!("{}: {}{}", s.smart_sync_interval, next, s.hours_short);
    }

    pub(crate) fn toggle_active_user_counter(&mut self) {
        self.config.active_user_counter_enabled = !self.config.active_user_counter_enabled;
        self.save_config_async();
        if self.config.active_user_counter_enabled {
            sonata_runtime::active_users::spawn_heartbeat(
                self.http.clone(),
                self.paths.clone(),
                true,
                "tui",
                env!("CARGO_PKG_VERSION"),
            );
        }
        let s = sonata_runtime::i18n::strings(self.config.language);
        self.status_line = format!(
            "{}: {}",
            s.active_user_counter,
            if self.config.active_user_counter_enabled {
                s.enabled
            } else {
                s.disabled
            }
        );
    }

    pub(crate) fn smart_sync_tick(&mut self) {
        if self.config.personal_only_mode
            || (!self.config.auto_download_liked && !self.config.auto_upgrade_downloads_to_flac)
        {
            return;
        }
        let interval = std::time::Duration::from_secs(
            u64::from(sonata_runtime::config::sanitize_smart_sync_interval_hours(
                self.config.smart_sync_interval_hours,
            )) * 3600,
        );
        if self.last_smart_sync_at.elapsed() < interval {
            return;
        }
        self.last_smart_sync_at = std::time::Instant::now();
        if self.config.auto_download_liked {
            self.trigger_auto_download_liked_sync();
        }
        if self.config.auto_upgrade_downloads_to_flac
            && self.catalog.active_provider() == CatalogProvider::YouTubeMusic
        {
            self.upgrade_lossy_downloads();
        }
    }

    pub(crate) fn delete_remote_playlist(&mut self, playlist_id: &str) {
        if self.config.personal_only_mode || is_liked_songs_playlist_id(playlist_id) {
            return;
        }
        let catalog = Arc::clone(&self.catalog);
        let pid = playlist_id.to_string();
        let tx = self.tx.clone();
        let s = sonata_runtime::i18n::strings(self.config.language);
        self.status_line = s.deleting_playlist_status.to_string();
        tokio::spawn(async move {
            let res = catalog
                .delete_playlist(&pid)
                .await
                .map_err(|e| sonata_core::redaction::sensitive_text(&e.to_string()));
            let _ = tx.send(AppEvent::RemotePlaylistDeleted {
                playlist_id: pid,
                result: res,
            });
        });
    }

    pub(crate) fn step_cache_limit(&mut self, forward: bool) {
        self.config.cache_limit_gb =
            AppConfig::step_cache_limit_gb(self.config.cache_limit_gb, forward);
        self.save_config_async();
        let limit_bytes = self.config.cache_limit_bytes();
        self.cache_limit_bytes.store(limit_bytes, Ordering::Relaxed);
        self.resolver
            .update_profile(|profile| profile.cache_limit_bytes = limit_bytes);
        if let Some(cache) = &self.cache_db {
            cache.set_enabled(self.config.cache_limit_gb > 0);
        }
        self.enqueue_session_cmd(SessionCommand::UpdatePolicy {
            policy: self.session_policy(),
            trigger_upgrade: false,
        });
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
                AppConfig::cache_limit_label_for(self.config.language, self.config.cache_limit_gb)
            )
        };
    }

    pub(crate) fn trigger_search(&mut self) {
        let q = self.search_query.trim().to_string();
        if q.is_empty() {
            return;
        }
        self.tracks_req_id = self.tracks_req_id.wrapping_add(1);
        let req_id = self.tracks_req_id;
        let lang = self.config.language;
        self.status_line = sonata_runtime::i18n::fmt_searching_for(lang, &q);
        let catalog = Arc::clone(&self.catalog);
        let active_provider = catalog.active_provider();
        let http = self.http.clone();
        let personal_only = self.config.personal_only_mode;
        let jiosaavn_enabled = self.config.effective_jiosaavn_enabled();
        let local_matches: Vec<Track> = if self.config.local_music_enabled {
            let needle = q.to_lowercase();
            self.local_scan
                .tracks
                .iter()
                .filter(|t| {
                    t.title.to_lowercase().contains(&needle)
                        || t.artist.to_lowercase().contains(&needle)
                        || t.album.to_lowercase().contains(&needle)
                })
                .cloned()
                .collect()
        } else {
            Vec::new()
        };
        let server_client = self.server_client.clone();
        let enabled_servers: Vec<sonata_core::providers::servers::ServerProfile> = self
            .server_profiles
            .iter()
            .filter(|p| p.enabled)
            .cloned()
            .collect();
        let tx = self.tx.clone();
        let ext_mgr = self.resolver.extension_manager();
        if let Some(rest) = q.strip_prefix("ext:") {
            if let Some((ext_id, ext_query)) = rest.split_once(' ') {
                let ext_id = ext_id.trim().to_string();
                let ext_query = ext_query.trim().to_string();
                if !ext_id.is_empty() && !ext_query.is_empty() {
                    tokio::spawn(async move {
                        let tracks = if let Some(mgr) = ext_mgr {
                            mgr.search(&ext_id, &ext_query, None, 25)
                                .await
                                .map(|r| r.tracks)
                                .unwrap_or_default()
                        } else {
                            Vec::new()
                        };
                        let _ = tx.send(AppEvent::TracksLoaded {
                            req_id,
                            playlist_id: None,
                            heading: format!("ext:{ext_id}: {ext_query}"),
                            tracks,
                            silent_replace: false,
                        });
                    });
                    return;
                }
            }
        }
        tokio::spawn(async move {
            let mut combined: Vec<Track> = Vec::new();
            let mut seen_ids: std::collections::HashSet<String> = std::collections::HashSet::new();
            let mut seen_keys: std::collections::HashSet<(String, String)> =
                std::collections::HashSet::new();
            let mut push_unique = |tracks: Vec<Track>| {
                for t in tracks {
                    let key = (
                        t.title.trim().to_lowercase(),
                        t.artist.trim().to_lowercase(),
                    );
                    if !t.id.is_empty() && seen_ids.insert(t.id.clone()) && seen_keys.insert(key) {
                        combined.push(t);
                    }
                }
            };
            let jio_fut = async {
                if !personal_only && jiosaavn_enabled {
                    sonata_core::providers::jiosaavn::search_tracks(&http, &q, 8).await
                } else {
                    Vec::new()
                }
            };
            let servers_fut = async {
                let mut tracks = Vec::new();
                for srv in &enabled_servers {
                    if let Ok(res) = server_client.search(srv, &q, 10).await {
                        tracks.extend(res.tracks);
                    }
                }
                tracks
            };
            if personal_only {
                push_unique(local_matches);
                push_unique(servers_fut.await);
            } else if active_provider != CatalogProvider::YouTubeMusic {
                let (cat_res, srv_tracks) = tokio::join!(catalog.search_songs(&q), servers_fut);
                if let Ok(songs) = cat_res {
                    push_unique(songs);
                }
                push_unique(srv_tracks);
                push_unique(local_matches);
            } else {
                let (ytm_tracks, jio_tracks, srv_tracks) =
                    tokio::join!(catalog.search_songs(&q), jio_fut, servers_fut);
                push_unique(ytm_tracks.unwrap_or_default());
                push_unique(jio_tracks);
                push_unique(srv_tracks);
                push_unique(local_matches);
            }
            let s = sonata_runtime::i18n::strings(lang);
            let _ = tx.send(AppEvent::TracksLoaded {
                req_id,
                playlist_id: None,
                heading: format!("{} ({}): {q}", s.search, active_provider.display_name()),
                tracks: combined,
                silent_replace: false,
            });
        });
    }

    pub(crate) fn activate_sidebar_selection(&mut self) {
        let Some(entry) = self.sidebar_items.get(self.sidebar_idx).cloned() else {
            return;
        };
        let lang = self.config.language;
        let s = sonata_runtime::i18n::strings(lang);
        match entry {
            SidebarEntry::Search => {
                self.focus = FocusPane::SearchInput;
            }
            SidebarEntry::Queue => {
                self.tracks_req_id = self.tracks_req_id.wrapping_add(1);
                self.current_playlist_id = None;
                self.tracks_heading = s.playback_queue.to_string();
                let mut tracks = self.playback.queue.clone();
                self.apply_liked_set_to_tracks(&mut tracks);
                self.visible_tracks = tracks;
                self.track_table_state
                    .select(self.playback.current_index.or(Some(0)));
                self.focus = FocusPane::Tracks;
            }
            SidebarEntry::Downloads => {
                self.tracks_req_id = self.tracks_req_id.wrapping_add(1);
                self.current_playlist_id = Some("SONATA:DOWNLOADS".to_string());
                self.tracks_heading = format!("{} ({})", s.downloads, self.downloaded_tracks.len());
                let mut tracks: Vec<Track> = self
                    .downloaded_tracks
                    .iter()
                    .map(|d| d.to_track())
                    .collect();
                self.apply_liked_set_to_tracks(&mut tracks);
                self.visible_tracks = tracks;
                self.track_table_state.select(Some(0));
                self.focus = FocusPane::Tracks;
                self.refresh_downloads();
            }
            SidebarEntry::ListeningStats => {
                self.refresh_listening_stats(self.stats_window);
                self.modal = ActiveModal::ListeningStats(super::StatsModalState {
                    tab: 0,
                    selected: 0,
                });
            }
            SidebarEntry::LocalSongs => {
                self.tracks_req_id = self.tracks_req_id.wrapping_add(1);
                self.current_playlist_id = Some("SONATA:LOCAL_SONGS".to_string());
                self.tracks_heading =
                    format!("{} ({})", s.local_songs, self.local_scan.tracks.len());
                let mut tracks = self.local_scan.tracks.clone();
                self.apply_liked_set_to_tracks(&mut tracks);
                self.visible_tracks = tracks;
                self.track_table_state
                    .select((!self.visible_tracks.is_empty()).then_some(0));
                self.focus = FocusPane::Tracks;
            }
            SidebarEntry::LocalAlbum(idx) => {
                if let Some(mut album) = self.local_scan.albums.get(idx).cloned() {
                    self.tracks_req_id = self.tracks_req_id.wrapping_add(1);
                    self.current_playlist_id = Some(format!("local_album:{}", album.id));
                    self.tracks_heading = format!("[{}] {}", s.local_album, album.name);
                    self.apply_liked_set_to_tracks(&mut album.tracks);
                    self.visible_tracks = album.tracks;
                    self.track_table_state
                        .select((!self.visible_tracks.is_empty()).then_some(0));
                    self.focus = FocusPane::Tracks;
                }
            }
            SidebarEntry::LocalFolder(idx) => {
                if let Some(mut folder) = self.local_scan.folders.get(idx).cloned() {
                    self.tracks_req_id = self.tracks_req_id.wrapping_add(1);
                    self.current_playlist_id = Some(format!("local_folder:{}", folder.name));
                    self.tracks_heading = format!("[{}] {}", s.folder_label, folder.name);
                    self.apply_liked_set_to_tracks(&mut folder.tracks);
                    self.visible_tracks = folder.tracks;
                    self.track_table_state
                        .select((!self.visible_tracks.is_empty()).then_some(0));
                    self.focus = FocusPane::Tracks;
                }
            }
            SidebarEntry::PersonalPlaylist(ppl) => {
                self.tracks_req_id = self.tracks_req_id.wrapping_add(1);
                let mut live = self
                    .personal_playlists
                    .iter()
                    .find(|p| p.id == ppl.id)
                    .cloned()
                    .unwrap_or(ppl);
                self.current_playlist_id = Some(live.id.clone());
                self.tracks_heading = format!("[{}] {}", s.personal_tag, live.name);
                self.apply_liked_set_to_tracks(&mut live.tracks);
                self.visible_tracks = live.tracks;
                self.track_table_state
                    .select((!self.visible_tracks.is_empty()).then_some(0));
                self.focus = FocusPane::Tracks;
            }
            SidebarEntry::Server(profile) => {
                self.open_server_browser(profile);
            }
            SidebarEntry::Playlist(pl) => {
                if self.config.personal_only_mode {
                    self.status_line = s.personal_only_playlists_disabled.to_string();
                    return;
                }
                self.tracks_req_id = self.tracks_req_id.wrapping_add(1);
                let req_id = self.tracks_req_id;
                self.status_line = sonata_runtime::i18n::fmt_loading_item(lang, &pl.name);
                let ytm = self.ytm.clone();
                let catalog = Arc::clone(&self.catalog);
                let spotify = self.spotify.clone();
                let cache_db = self.cache_db.clone();
                let tx = self.tx.clone();
                tokio::spawn(async move {
                    let ytm_pid = if matches!(
                        pl.source,
                        ProviderSource::YouTubeMusic
                            | ProviderSource::Tidal
                            | ProviderSource::Qobuz
                            | ProviderSource::Deezer
                    ) {
                        Some(pl.id.clone())
                    } else {
                        None
                    };
                    let db_key = format!("{}:{}", pl.source.short_tag(), pl.id);
                    let mut had_cached = false;
                    let cached_playlist = if let Some(db) = cache_db.clone() {
                        let key = db_key.clone();
                        tokio::task::spawn_blocking(move || db.get_playlist(&key))
                            .await
                            .ok()
                            .flatten()
                    } else {
                        None
                    };
                    if let Some((cached_name, cached_tracks, is_fresh)) = cached_playlist {
                        had_cached = !cached_tracks.is_empty();
                        let _ = tx.send(AppEvent::TracksLoaded {
                            req_id,
                            playlist_id: ytm_pid.clone(),
                            heading: format!("[{}] {}", pl.source.short_tag(), cached_name),
                            tracks: cached_tracks,
                            silent_replace: false,
                        });
                        if is_fresh {
                            return;
                        }
                    }

                    let heading = format!("[{}] {}", pl.source.short_tag(), pl.name);
                    let mut cached_name = pl.name.clone();
                    let mut resolved_heading = heading.clone();
                    let mut all_tracks: Vec<Track> = Vec::new();
                    let res = match pl.source {
                        ProviderSource::YouTubeMusic => {
                            ytm.fetch_playlist_tracks_progressive(&pl.id, |batch, is_first| {
                                all_tracks.extend(batch.iter().cloned());
                                if !had_cached {
                                    if is_first {
                                        let _ = tx.send(AppEvent::TracksLoaded {
                                            req_id,
                                            playlist_id: ytm_pid.clone(),
                                            heading: heading.clone(),
                                            tracks: batch,
                                            silent_replace: false,
                                        });
                                    } else {
                                        let _ = tx.send(AppEvent::TracksAppended {
                                            req_id,
                                            heading: heading.clone(),
                                            tracks: batch,
                                        });
                                    }
                                }
                            })
                            .await
                        }
                        ProviderSource::Spotify => {
                            spotify
                                .fetch_playlist_tracks_progressive(
                                    &pl.id,
                                    |name, batch, is_first| {
                                        cached_name = name.to_string();
                                        resolved_heading = format!("[SPF] {name}");
                                        all_tracks.extend(batch.iter().cloned());
                                        if !had_cached {
                                            if is_first {
                                                let _ = tx.send(AppEvent::TracksLoaded {
                                                    req_id,
                                                    playlist_id: None,
                                                    heading: resolved_heading.clone(),
                                                    tracks: batch,
                                                    silent_replace: false,
                                                });
                                            } else {
                                                let _ = tx.send(AppEvent::TracksAppended {
                                                    req_id,
                                                    heading: resolved_heading.clone(),
                                                    tracks: batch,
                                                });
                                            }
                                        }
                                    },
                                )
                                .await
                        }
                        ProviderSource::Tidal | ProviderSource::Qobuz | ProviderSource::Deezer => {
                            match catalog.fetch_collection_tracks(&pl.id).await {
                                Ok(tracks) => {
                                    all_tracks = tracks.clone();
                                    if !had_cached {
                                        let _ = tx.send(AppEvent::TracksLoaded {
                                            req_id,
                                            playlist_id: ytm_pid.clone(),
                                            heading: heading.clone(),
                                            tracks,
                                            silent_replace: false,
                                        });
                                    }
                                    Ok(())
                                }
                                Err(e) => Err(anyhow::anyhow!("{e}")),
                            }
                        }
                        ProviderSource::Extension => Err(anyhow::anyhow!(
                            "Playlist source {:?} is not supported in TUI library loader",
                            pl.source
                        )),
                    };
                    match res {
                        Ok(()) => {
                            if let Some(db) = cache_db.clone() {
                                let key = db_key.clone();
                                let name = cached_name.clone();
                                let tracks_to_cache = all_tracks.clone();
                                let _ = tokio::task::spawn_blocking(move || {
                                    db.put_playlist(&key, &name, &tracks_to_cache);
                                })
                                .await;
                            }
                            if had_cached && !all_tracks.is_empty() {
                                let _ = tx.send(AppEvent::TracksLoaded {
                                    req_id,
                                    playlist_id: ytm_pid,
                                    heading: resolved_heading,
                                    tracks: all_tracks.clone(),
                                    silent_replace: true,
                                });
                            }
                            if is_liked_songs_playlist_id(&pl.id) && !all_tracks.is_empty() {
                                let _ = tx.send(AppEvent::LikedPlaylistFetched(all_tracks));
                            }
                        }
                        Err(e) => {
                            let s = sonata_runtime::i18n::strings(lang);
                            let _ = tx.send(AppEvent::StatusMessage(format!(
                                "{}: {e}",
                                s.failed_load_playlist
                            )));
                        }
                    }
                });
                self.focus = FocusPane::Tracks;
            }
        }
    }

    pub(crate) fn import_spotify_playlist(&mut self, input: &str) {
        let lang = self.config.language;
        let s = sonata_runtime::i18n::strings(lang);
        let Some(id) = extract_playlist_id(input) else {
            self.status_line = s.invalid_spotify_url.to_string();
            return;
        };
        if !self.config.spotify_playlists.contains(&id) {
            self.config.spotify_playlists.push(id.clone());
            self.save_config_async();
        }
        self.tracks_req_id = self.tracks_req_id.wrapping_add(1);
        let req_id = self.tracks_req_id;
        let spotify = self.spotify.clone();
        let tx = self.tx.clone();
        self.status_line = s.importing_spotify_playlist.to_string();
        tokio::spawn(async move {
            let res = spotify
                .fetch_playlist_tracks_progressive(&id, |name, batch, is_first| {
                    let heading = format!("[SPF] {name}");
                    if is_first {
                        let _ = tx.send(AppEvent::TracksLoaded {
                            req_id,
                            playlist_id: None,
                            heading,
                            tracks: batch,
                            silent_replace: false,
                        });
                    } else {
                        let _ = tx.send(AppEvent::TracksAppended {
                            req_id,
                            heading,
                            tracks: batch,
                        });
                    }
                })
                .await;
            if let Err(e) = res {
                let s = sonata_runtime::i18n::strings(lang);
                let _ = tx.send(AppEvent::StatusMessage(format!(
                    "{}: {e}",
                    s.spotify_import_failed
                )));
            }
        });
    }

    pub(crate) fn playlist_add_targets_for_selected(&self) -> Vec<TuiPlaylistAddTarget> {
        let Some(track) = self.selected_or_playing_track() else {
            return Vec::new();
        };
        resolve_tui_playlist_add_targets(
            &track,
            &self.personal_playlists,
            &self.ytm_playlists,
            self.config.personal_only_mode,
            self.catalog.is_active_signed_in(),
        )
    }

    pub(crate) fn playlist_add_target_count_for_selected(&self) -> usize {
        let Some(track_id) = self.selected_or_playing_track_id() else {
            return 0;
        };
        count_tui_playlist_add_targets(
            track_id,
            &self.personal_playlists,
            &self.ytm_playlists,
            self.config.personal_only_mode,
            self.catalog.is_active_signed_in(),
        )
    }

    pub(crate) fn toggle_like_selected(&mut self) {
        let Some(track) = self.selected_or_playing_track() else {
            return;
        };
        let target_liked = !self.liked_track_ids.contains(&track.id);
        self.set_like_for_track(track, target_liked);
    }

    fn set_like_for_track(&mut self, track: Track, target_liked: bool) {
        let lang = self.config.language;
        let s = sonata_runtime::i18n::strings(lang);
        let active_provider = self.catalog.active_provider();
        let provider_name = active_provider.display_name();
        if !self.catalog.is_active_signed_in() {
            self.status_line =
                sonata_runtime::i18n::fmt_sign_in_provider_sync_likes(lang, provider_name);
            return;
        }
        if track.is_self_hosted() || is_personal_track_id(&track.id) || track.is_local() {
            self.status_line = s.self_hosted_no_ytm_likes.to_string();
            return;
        }
        let vllm_restore = if !target_liked
            && self
                .current_playlist_id
                .as_deref()
                .is_some_and(is_liked_songs_playlist_id)
        {
            self.visible_tracks
                .iter()
                .position(|t| t.id == track.id)
                .map(|idx| (idx, self.visible_tracks[idx].clone()))
        } else {
            None
        };
        self.apply_track_like_state(&track.id, target_liked);

        let catalog = Arc::clone(&self.catalog);
        let cache_db = self.cache_db.clone();
        let tx = self.tx.clone();
        let track_for_event = track.clone();
        let title = track.title.clone();
        let original_track_id = track.id.clone();
        self.status_line =
            sonata_runtime::i18n::fmt_liking_on_provider(lang, provider_name, target_liked, &title);

        tokio::spawn(async move {
            let s = sonata_runtime::i18n::strings(lang);
            let error = match catalog.set_like_status(&track.id, target_liked).await {
                Ok(()) => {
                    if let Some(db) = cache_db.clone() {
                        let liked_key = active_provider.liked_cache_key();
                        let _ = tokio::task::spawn_blocking(move || {
                            db.invalidate_playlist(Some(liked_key));
                        })
                        .await;
                    }
                    None
                }
                Err(e) => Some(format!("{}: {e}", s.like_sync_failed)),
            };
            let _ = tx.send(AppEvent::LikeMutationFinished {
                track: track_for_event,
                track_id: original_track_id,
                title,
                target_liked,
                vllm_restore,
                error,
            });
        });
    }

    pub(crate) fn open_add_to_playlist_modal(&mut self) {
        let s = sonata_runtime::i18n::strings(self.config.language);
        if self.selected_or_playing_track().is_none() {
            self.status_line = s.select_track_first.to_string();
            return;
        }
        if self.playlist_add_targets_for_selected().is_empty() {
            self.status_line = s.no_playlists_create_hint.to_string();
            return;
        }
        self.modal = ActiveModal::AddToPlaylist(0);
    }

    pub(crate) fn confirm_add_to_playlist(&mut self, pl_idx: usize) {
        let targets = self.playlist_add_targets_for_selected();
        let Some(target) = targets.get(pl_idx).cloned() else {
            return;
        };
        let Some(track) = self.selected_or_playing_track() else {
            return;
        };
        let pl = match target {
            TuiPlaylistAddTarget::Personal(ppl) => {
                self.add_track_to_personal_playlist(&ppl.id, track);
                return;
            }
            TuiPlaylistAddTarget::Ytm(pl) => pl,
        };
        let lang = self.config.language;
        let s = sonata_runtime::i18n::strings(lang);
        if self.config.personal_only_mode
            || is_personal_track_id(&track.id)
            || track.is_self_hosted()
        {
            self.status_line = s.personal_tracks_only_personal_playlists.to_string();
            return;
        }
        let catalog = Arc::clone(&self.catalog);
        let cache_db = self.cache_db.clone();
        let tx = self.tx.clone();
        self.status_line =
            sonata_runtime::i18n::fmt_adding_to_playlist(lang, &track.title, &pl.name);

        tokio::spawn(async move {
            let s = sonata_runtime::i18n::strings(lang);
            match catalog
                .add_tracks_to_playlist(&pl.id, std::slice::from_ref(&track.id))
                .await
            {
                Ok(()) => {
                    if let Some(db) = cache_db.clone() {
                        let key = format!("{}:{}", pl.source.short_tag(), pl.id);
                        let _ = tokio::task::spawn_blocking(move || {
                            db.invalidate_playlist(Some(&key));
                        })
                        .await;
                    }
                    let _ = tx.send(AppEvent::PlaylistTrackAddedToSynced {
                        playlist_id: pl.id.clone(),
                        track: track.clone(),
                    });
                    let _ = tx.send(AppEvent::StatusMessage(
                        sonata_runtime::i18n::fmt_added_to_playlist(lang, &track.title, &pl.name),
                    ));
                }
                Err(e) => {
                    let _ = tx.send(AppEvent::StatusMessage(format!("{}: {e}", s.add_failed)));
                }
            }
        });
    }

    pub(crate) fn remove_selected_from_playlist(&mut self) {
        let lang = self.config.language;
        let s = sonata_runtime::i18n::strings(lang);
        let Some(pl_id) = self.current_playlist_id.clone() else {
            self.status_line = s.open_playlist_to_remove.to_string();
            return;
        };
        if is_liked_songs_playlist_id(&pl_id) {
            if let Some(track) = self
                .track_table_state
                .selected()
                .and_then(|idx| self.visible_tracks.get(idx).cloned())
                .or_else(|| self.selected_or_playing_track())
            {
                self.set_like_for_track(track, false);
            }
            return;
        }
        let Some(idx) = self.track_table_state.selected() else {
            return;
        };
        if pl_id.starts_with(PERSONAL_PLAYLIST_ID_PREFIX) {
            let Some(removed_track) = self.visible_tracks.get(idx).cloned() else {
                return;
            };
            self.visible_tracks.remove(idx);
            if self.visible_tracks.is_empty() {
                self.track_table_state.select(None);
            } else {
                self.track_table_state
                    .select(Some(idx.min(self.visible_tracks.len() - 1)));
            }
            self.remove_track_from_personal_playlist(&pl_id, &removed_track.id);
            return;
        }
        let Some(track) = self.visible_tracks.get(idx).cloned() else {
            return;
        };
        let is_non_ytm = sonata_core::providers::is_tidal_id(&pl_id)
            || sonata_core::providers::is_qobuz_id(&pl_id)
            || sonata_core::providers::is_deezer_id(&pl_id);
        let set_vid = track.set_video_id.clone();
        if !is_non_ytm && set_vid.is_none() {
            self.status_line = s.track_missing_set_video_id_tui.to_string();
            return;
        }

        self.visible_tracks.remove(idx);
        if self.visible_tracks.is_empty() {
            self.track_table_state.select(None);
        } else {
            self.track_table_state
                .select(Some(idx.min(self.visible_tracks.len() - 1)));
        }

        let catalog = Arc::clone(&self.catalog);
        let provider_name = self.catalog.active_provider().display_name();
        let cache_db = self.cache_db.clone();
        let tx = self.tx.clone();
        self.status_line = sonata_runtime::i18n::fmt_removing_from_playlist(lang, &track.title);
        tokio::spawn(async move {
            let s = sonata_runtime::i18n::strings(lang);
            match catalog
                .remove_track_from_playlist(&pl_id, &track.id, set_vid.as_deref())
                .await
            {
                Ok(()) => {
                    if let Some(db) = cache_db.clone() {
                        let tag = sonata_core::providers::catalog::provider_from_catalog_id(&pl_id)
                            .map(|p| p.provider_source().short_tag())
                            .unwrap_or("YTM");
                        let key = format!("{tag}:{pl_id}");
                        let _ = tokio::task::spawn_blocking(move || {
                            db.invalidate_playlist(Some(&key));
                        })
                        .await;
                    }
                    let _ = tx.send(AppEvent::PlaylistTrackRemovedFromSynced {
                        playlist_id: pl_id.clone(),
                        track_id: track.id.clone(),
                    });
                    let _ = tx.send(AppEvent::StatusMessage(
                        sonata_runtime::i18n::fmt_removed_from_provider_playlist(
                            lang,
                            provider_name,
                            &track.title,
                        ),
                    ));
                }
                Err(e) => {
                    let _ = tx.send(AppEvent::StatusMessage(format!("{}: {e}", s.remove_failed)));
                }
            }
        });
    }

    pub(crate) fn create_ytm_playlist(&mut self, title: &str) {
        if self.config.personal_only_mode {
            self.create_personal_playlist(title);
            return;
        }
        let trimmed = title.trim().to_string();
        if trimmed.is_empty() {
            return;
        }
        let lang = self.config.language;
        let active_provider = self.catalog.active_provider();
        if !self.catalog.is_active_signed_in() {
            self.status_line = sonata_runtime::i18n::fmt_sign_in_provider_first(
                lang,
                active_provider.display_name(),
            );
            return;
        }
        let catalog = Arc::clone(&self.catalog);
        let tx = self.tx.clone();
        self.status_line = sonata_runtime::i18n::fmt_creating_playlist(lang, &trimmed);
        tokio::spawn(async move {
            match catalog.create_playlist(&trimmed, "", &[]).await {
                Ok(pid) => {
                    let id = if active_provider == CatalogProvider::YouTubeMusic
                        && !pid.starts_with("VL")
                    {
                        format!("VL{pid}")
                    } else {
                        pid
                    };
                    let pl = Playlist {
                        id,
                        name: trimmed,
                        source: active_provider.provider_source(),
                        track_count: Some(0),
                        thumbnail_url: None,
                        is_owned: true,
                    };
                    let _ = tx.send(AppEvent::PlaylistCreated(pl));
                }
                Err(e) => {
                    let s = sonata_runtime::i18n::strings(lang);
                    let _ = tx.send(AppEvent::StatusMessage(format!(
                        "{}: {e}",
                        s.create_playlist_failed
                    )));
                }
            }
        });
    }

    pub(crate) fn create_personal_playlist(&mut self, name: &str) {
        let trimmed = name.trim().to_string();
        if trimmed.is_empty() {
            return;
        }
        let paths = self.paths.clone();
        let tx = self.tx.clone();
        let lang = self.config.language;
        self.status_line = sonata_runtime::i18n::fmt_creating_personal_playlist(lang, &trimmed);
        tokio::spawn(async move {
            let res = tokio::task::spawn_blocking(move || {
                let store = PersonalPlaylistStore::new(&paths);
                let created = store.create(&trimmed)?;
                let all = store.list()?;
                Ok::<_, sonata_core::error::CoreError>((created, all))
            })
            .await;
            let s = sonata_runtime::i18n::strings(lang);
            match res {
                Ok(Ok((created, all))) => {
                    let _ = tx.send(AppEvent::PersonalPlaylistsLoaded(all));
                    let _ = tx.send(AppEvent::StatusMessage(
                        sonata_runtime::i18n::fmt_created_personal_playlist(lang, &created.name),
                    ));
                }
                Ok(Err(err)) => {
                    let _ = tx.send(AppEvent::StatusMessage(format!(
                        "{}: {err}",
                        s.create_personal_playlist_failed
                    )));
                }
                Err(err) => {
                    let _ = tx.send(AppEvent::StatusMessage(format!(
                        "{}: {err}",
                        s.create_personal_playlist_failed
                    )));
                }
            }
        });
    }

    pub(crate) fn rename_personal_playlist(&mut self, playlist_id: &str, name: &str) {
        let trimmed = name.trim().to_string();
        if trimmed.is_empty() {
            return;
        }
        let paths = self.paths.clone();
        let pid = playlist_id.to_string();
        let tx = self.tx.clone();
        let lang = self.config.language;
        tokio::spawn(async move {
            let res = tokio::task::spawn_blocking(move || {
                let store = PersonalPlaylistStore::new(&paths);
                let updated = store.rename(&pid, &trimmed)?;
                let all = store.list()?;
                Ok::<_, sonata_core::error::CoreError>((updated, all))
            })
            .await;
            let s = sonata_runtime::i18n::strings(lang);
            match res {
                Ok(Ok((updated, all))) => {
                    let _ = tx.send(AppEvent::PersonalPlaylistsLoaded(all));
                    let _ = tx.send(AppEvent::StatusMessage(
                        sonata_runtime::i18n::fmt_renamed_personal_playlist(lang, &updated.name),
                    ));
                }
                Ok(Err(err)) => {
                    let _ = tx.send(AppEvent::StatusMessage(format!(
                        "{}: {err}",
                        s.rename_failed
                    )));
                }
                Err(err) => {
                    let _ = tx.send(AppEvent::StatusMessage(format!(
                        "{}: {err}",
                        s.rename_failed
                    )));
                }
            }
        });
    }

    pub(crate) fn delete_personal_playlist(&mut self, playlist_id: &str) {
        let paths = self.paths.clone();
        let pid = playlist_id.to_string();
        let tx = self.tx.clone();
        let lang = self.config.language;
        if self.current_playlist_id.as_deref() == Some(playlist_id) {
            self.current_playlist_id = None;
            self.visible_tracks.clear();
        }
        tokio::spawn(async move {
            let res = tokio::task::spawn_blocking(move || {
                let store = PersonalPlaylistStore::new(&paths);
                let removed = store.delete(&pid)?;
                let all = store.list()?;
                Ok::<_, sonata_core::error::CoreError>((removed, all))
            })
            .await;
            let s = sonata_runtime::i18n::strings(lang);
            match res {
                Ok(Ok((removed, all))) => {
                    let _ = tx.send(AppEvent::PersonalPlaylistsLoaded(all));
                    if removed {
                        let _ = tx.send(AppEvent::StatusMessage(
                            s.deleted_personal_playlist.to_string(),
                        ));
                    }
                }
                Ok(Err(err)) => {
                    let _ = tx.send(AppEvent::StatusMessage(format!(
                        "{}: {err}",
                        s.delete_failed
                    )));
                }
                Err(err) => {
                    let _ = tx.send(AppEvent::StatusMessage(format!(
                        "{}: {err}",
                        s.delete_failed
                    )));
                }
            }
        });
    }

    pub(crate) fn add_track_to_personal_playlist(&mut self, playlist_id: &str, track: Track) {
        let title = track.title.clone();
        let paths = self.paths.clone();
        let pid = playlist_id.to_string();
        let added_track = track.clone();
        let tx = self.tx.clone();
        let lang = self.config.language;
        tokio::spawn(async move {
            let pid_inner = pid.clone();
            let res = tokio::task::spawn_blocking(move || {
                let store = PersonalPlaylistStore::new(&paths);
                let updated = store.add_track(&pid_inner, track)?;
                let all = store.list()?;
                Ok::<_, sonata_core::error::CoreError>((updated, all))
            })
            .await;
            let s = sonata_runtime::i18n::strings(lang);
            match res {
                Ok(Ok((updated, all))) => {
                    let _ = tx.send(AppEvent::PersonalPlaylistsLoaded(all));
                    let _ = tx.send(AppEvent::PlaylistTrackAddedToSynced {
                        playlist_id: pid,
                        track: added_track,
                    });
                    let _ = tx.send(AppEvent::StatusMessage(
                        sonata_runtime::i18n::fmt_added_to_playlist(lang, &title, &updated.name),
                    ));
                }
                Ok(Err(err)) => {
                    let _ = tx.send(AppEvent::StatusMessage(format!("{}: {err}", s.add_failed)));
                }
                Err(err) => {
                    let _ = tx.send(AppEvent::StatusMessage(format!("{}: {err}", s.add_failed)));
                }
            }
        });
    }

    pub(crate) fn remove_track_from_personal_playlist(
        &mut self,
        playlist_id: &str,
        track_id: &str,
    ) {
        let paths = self.paths.clone();
        let pid = playlist_id.to_string();
        let tid = track_id.to_string();
        let tx = self.tx.clone();
        let lang = self.config.language;
        tokio::spawn(async move {
            let pid_inner = pid.clone();
            let tid_inner = tid.clone();
            let res = tokio::task::spawn_blocking(move || {
                let store = PersonalPlaylistStore::new(&paths);
                let updated = store.remove_track(&pid_inner, &tid_inner)?;
                let all = store.list()?;
                Ok::<_, sonata_core::error::CoreError>((updated, all))
            })
            .await;
            let s = sonata_runtime::i18n::strings(lang);
            match res {
                Ok(Ok((updated, all))) => {
                    let _ = tx.send(AppEvent::PersonalPlaylistsLoaded(all));
                    let _ = tx.send(AppEvent::PlaylistTrackRemovedFromSynced {
                        playlist_id: pid,
                        track_id: tid,
                    });
                    let _ = tx.send(AppEvent::StatusMessage(
                        sonata_runtime::i18n::fmt_removed_track_from_playlist(lang, &updated.name),
                    ));
                }
                Ok(Err(err)) => {
                    let _ = tx.send(AppEvent::StatusMessage(format!(
                        "{}: {err}",
                        s.remove_failed
                    )));
                }
                Err(err) => {
                    let _ = tx.send(AppEvent::StatusMessage(format!(
                        "{}: {err}",
                        s.remove_failed
                    )));
                }
            }
        });
    }

    fn active_personal_playlist_id(&self) -> Option<String> {
        if self.focus == FocusPane::Sidebar {
            match self.sidebar_items.get(self.sidebar_idx) {
                Some(SidebarEntry::PersonalPlaylist(ppl)) => return Some(ppl.id.clone()),
                Some(
                    SidebarEntry::Playlist(_)
                    | SidebarEntry::Downloads
                    | SidebarEntry::LocalSongs
                    | SidebarEntry::LocalAlbum(_)
                    | SidebarEntry::LocalFolder(_)
                    | SidebarEntry::Server(_),
                ) => return None,
                _ => {}
            }
        }
        self.current_playlist_id
            .as_deref()
            .filter(|id| id.starts_with(PERSONAL_PLAYLIST_ID_PREFIX))
            .map(str::to_string)
    }

    fn active_playlist_export_target(&self) -> Option<(String, Vec<Track>)> {
        let s = sonata_runtime::i18n::strings(self.config.language);
        if self.focus == FocusPane::Sidebar {
            if let Some(SidebarEntry::PersonalPlaylist(ppl)) =
                self.sidebar_items.get(self.sidebar_idx)
            {
                let live = self
                    .personal_playlists
                    .iter()
                    .find(|p| p.id == ppl.id)
                    .unwrap_or(ppl);
                return Some((live.name.clone(), live.tracks.clone()));
            }
        }
        if let Some(pid) = self.current_playlist_id.as_deref() {
            if pid.starts_with(PERSONAL_PLAYLIST_ID_PREFIX) {
                if let Some(pl) = self.personal_playlists.iter().find(|p| p.id == pid) {
                    return Some((pl.name.clone(), pl.tracks.clone()));
                }
            }
        }
        if !self.visible_tracks.is_empty() {
            let name = strip_heading_prefix(&self.tracks_heading);
            let title = if name.is_empty() {
                s.playlist.to_string()
            } else {
                name.to_string()
            };
            return Some((title, self.visible_tracks.clone()));
        }
        if !self.playback.queue.is_empty() {
            return Some((s.playback_queue.to_string(), self.playback.queue.clone()));
        }
        None
    }

    pub(crate) fn import_playlist_from_path(&mut self, raw_path: &str) {
        let lang = self.config.language;
        let s = sonata_runtime::i18n::strings(lang);
        let trimmed = raw_path.trim();
        let unquoted = if trimmed.len() >= 2
            && ((trimmed.starts_with('"') && trimmed.ends_with('"'))
                || (trimmed.starts_with('\'') && trimmed.ends_with('\'')))
        {
            &trimmed[1..trimmed.len() - 1]
        } else {
            trimmed
        };
        let clean = unquoted.trim();
        if clean.is_empty() {
            self.status_line = s.playlist_import_failed.to_string();
            return;
        }
        let path = std::path::PathBuf::from(clean);
        let paths = self.paths.clone();
        let tx = self.tx.clone();
        tokio::spawn(async move {
            let res = tokio::task::spawn_blocking(move || {
                let store = PersonalPlaylistStore::new(&paths);
                let imported = store.import_from_file(&path)?;
                let all = store.list()?;
                Ok::<_, sonata_core::error::CoreError>((imported, all))
            })
            .await;
            let s = sonata_runtime::i18n::strings(lang);
            match res {
                Ok(Ok((playlist, all))) => {
                    let _ = tx.send(AppEvent::PersonalPlaylistImported { playlist, all });
                }
                Ok(Err(err)) => {
                    let _ = tx.send(AppEvent::StatusMessage(format!(
                        "{}: {err}",
                        s.playlist_import_failed
                    )));
                }
                Err(err) => {
                    let _ = tx.send(AppEvent::StatusMessage(format!(
                        "{}: {err}",
                        s.playlist_import_failed
                    )));
                }
            }
        });
    }

    pub(crate) fn export_active_playlist(&mut self, format: &str) {
        let lang = self.config.language;
        let s = sonata_runtime::i18n::strings(lang);
        let Some((name, tracks)) = self.active_playlist_export_target() else {
            self.status_line = s.playlist_empty.to_string();
            return;
        };
        let out_dir = self.config.effective_downloads_dir().join("playlists");
        let paths = self.paths.clone();
        let fmt = format.to_string();
        let tx = self.tx.clone();
        tokio::spawn(async move {
            let res = tokio::task::spawn_blocking(move || {
                let store = PersonalPlaylistStore::new(&paths);
                store.export_to_file(&name, &tracks, &fmt, &out_dir)
            })
            .await;
            let s = sonata_runtime::i18n::strings(lang);
            match res {
                Ok(Ok(out_path)) => {
                    let _ = tx.send(AppEvent::StatusMessage(format!(
                        "{}: {}",
                        s.playlist_exported,
                        out_path.display()
                    )));
                }
                Ok(Err(err)) => {
                    let _ = tx.send(AppEvent::StatusMessage(format!("{}: {err}", s.error_label)));
                }
                Err(err) => {
                    let _ = tx.send(AppEvent::StatusMessage(format!("{}: {err}", s.error_label)));
                }
            }
        });
    }

    pub(crate) fn deduplicate_active_personal_playlist(&mut self) {
        let lang = self.config.language;
        let s = sonata_runtime::i18n::strings(lang);
        let Some(pid) = self.active_personal_playlist_id() else {
            self.status_line = s.playlist_dedup_personal_only.to_string();
            return;
        };
        let paths = self.paths.clone();
        let tx = self.tx.clone();
        tokio::spawn(async move {
            let res = tokio::task::spawn_blocking(move || {
                let store = PersonalPlaylistStore::new(&paths);
                let (updated, removed) = store.deduplicate(&pid)?;
                let all = store.list()?;
                Ok::<_, sonata_core::error::CoreError>((updated, removed, all))
            })
            .await;
            let s = sonata_runtime::i18n::strings(lang);
            match res {
                Ok(Ok((updated, removed, all))) => {
                    let _ = tx.send(AppEvent::PersonalPlaylistsLoaded(all));
                    let msg = if removed == 0 {
                        format!("{}: {}", s.playlist_dedup_none, updated.name)
                    } else {
                        format!(
                            "{}: {} (-{removed})",
                            s.playlist_dedup_removed, updated.name
                        )
                    };
                    let _ = tx.send(AppEvent::StatusMessage(msg));
                }
                Ok(Err(err)) => {
                    let _ = tx.send(AppEvent::StatusMessage(format!(
                        "{}: {err}",
                        s.personal_playlist_failed
                    )));
                }
                Err(err) => {
                    let _ = tx.send(AppEvent::StatusMessage(format!(
                        "{}: {err}",
                        s.personal_playlist_task_failed
                    )));
                }
            }
        });
    }

    pub(crate) fn scan_local_music(&mut self) {
        if !self.config.local_music_enabled {
            self.local_scanning = false;
            self.local_scan = Default::default();
            return;
        }
        self.local_scan_req_id = self.local_scan_req_id.wrapping_add(1);
        let req_id = self.local_scan_req_id;
        let dirs = self.config.effective_local_music_dirs();
        self.local_scanning = true;
        let s = sonata_runtime::i18n::strings(self.config.language);
        self.status_line = s.scanning_local_folders.to_string();
        let tx = self.tx.clone();
        tokio::spawn(async move {
            let scan = tokio::task::spawn_blocking(move || {
                sonata_core::providers::local::scan_directories(&dirs)
            })
            .await
            .unwrap_or_default();
            let _ = tx.send(AppEvent::LocalMusicScanned { req_id, scan });
        });
    }

    pub(crate) fn probe_all_server_health(&self) {
        for profile in self.server_profiles.iter().filter(|p| p.enabled).cloned() {
            let client = self.server_client.clone();
            let tx = self.tx.clone();
            tokio::spawn(async move {
                let report = client.probe_server_health(&profile).await;
                let _ = tx.send(AppEvent::ServerHealthProbed {
                    server_id: profile.id,
                    report,
                });
            });
        }
    }

    pub(crate) fn probe_server_health(&mut self, server_id: &str) {
        let Some(profile) = self
            .server_profiles
            .iter()
            .find(|p| p.id == server_id)
            .cloned()
        else {
            return;
        };
        let client = self.server_client.clone();
        let tx = self.tx.clone();
        let lang = self.config.language;
        self.status_line = sonata_runtime::i18n::fmt_checking_item(lang, &profile.name);
        tokio::spawn(async move {
            let report = client.probe_server_health(&profile).await;
            let badge = super::format_tui_health_badge_for(lang, &report);
            let _ = tx.send(AppEvent::ServerHealthProbed {
                server_id: profile.id,
                report,
            });
            let _ = tx.send(AppEvent::StatusMessage(format!(
                "{}: {badge}",
                profile.name
            )));
        });
    }

    pub(crate) fn run_server_speed_test(&mut self, server_id: &str) {
        let Some(profile) = self
            .server_profiles
            .iter()
            .find(|p| p.id == server_id)
            .cloned()
        else {
            return;
        };
        self.server_speed_testing.insert(server_id.to_string());
        self.status_line =
            sonata_runtime::i18n::fmt_speed_test_for(self.config.language, &profile.name);
        let client = self.server_client.clone();
        let tx = self.tx.clone();
        tokio::spawn(async move {
            let report = client.run_speed_test(&profile).await;
            let _ = tx.send(AppEvent::ServerSpeedTestFinished {
                server_id: profile.id,
                report,
            });
        });
    }

    pub(crate) fn refresh_account(&mut self) {
        let s = sonata_runtime::i18n::strings(self.config.language);
        if self.config.personal_only_mode {
            self.status_line = s.personal_only_signin_skipped.to_string();
            return;
        }
        let catalog = Arc::clone(&self.catalog);
        let db_opt = self.cache_db.clone();
        tokio::spawn(async move {
            if let Some(db) = db_opt {
                let _ = tokio::task::spawn_blocking(move || db.invalidate_playlist(None)).await;
            }
            if catalog.is_provider_active(CatalogProvider::YouTubeMusic) {
                catalog.ytm().invalidate_cache(None).await;
            }
        });
        self.status_line = s.refreshing_browser_session.to_string();
        self.start_background_init();
    }

    pub(crate) fn refresh_downloads(&self) {
        let Some(store) = self.download_store.clone() else {
            return;
        };
        let tx = self.tx.clone();
        tokio::spawn(async move {
            emit_tui_downloads_loaded(&store, &tx).await;
        });
    }

    pub(crate) fn toggle_download_selected_track(&mut self) {
        let Some(track) = self.selected_or_playing_track() else {
            return;
        };
        let lang = self.config.language;
        let s = sonata_runtime::i18n::strings(lang);
        let Some(store) = self.download_store.clone() else {
            self.status_line = s.downloads_store_unavailable.to_string();
            return;
        };
        if self.downloaded_track_ids.contains(&track.id) {
            let tid = track.id.clone();
            let title = track.title.clone();
            let tx = self.tx.clone();
            self.status_line = sonata_runtime::i18n::fmt_removing_download(lang, &title);
            tokio::spawn(async move {
                match store.delete_track_async(tid).await {
                    Ok(_) => {
                        emit_tui_downloads_loaded(&store, &tx).await;
                        let _ = tx.send(AppEvent::StatusMessage(
                            sonata_runtime::i18n::fmt_removed_download(lang, &title),
                        ));
                    }
                    Err(err) => {
                        let s = sonata_runtime::i18n::strings(lang);
                        let _ = tx.send(AppEvent::StatusMessage(format!(
                            "{}: {err}",
                            s.failed_remove_download
                        )));
                    }
                }
            });
            return;
        }
        if !self.downloading_track_ids.insert(track.id.clone()) {
            return;
        }
        self.status_line = sonata_runtime::i18n::fmt_downloading_item(lang, &track.title);
        let resolver = self.resolver.clone();
        let http = self.http.clone();
        let cache_db = self.cache_db.clone();
        let hifi = self.config.hifi_substitution;
        let limit_bytes = self.config.downloads_limit_bytes();
        let tx = self.tx.clone();
        tokio::spawn(async move {
            let tid = track.id.clone();
            let title = track.title.clone();
            let ctx = DownloadTrackContext {
                store: &store,
                resolver: &resolver,
                http: &http,
                cache_db: cache_db.as_ref(),
                hifi,
                limit_bytes,
                lang,
            };
            let res = download_track_into_store(&ctx, &track, None)
                .await
                .map_err(|e| sonata_core::redaction::sensitive_text(&e.to_string()));
            let _ = tx.send(AppEvent::TrackDownloadFinished {
                track_id: tid,
                title,
                result: res,
            });
        });
    }

    pub(crate) fn toggle_download_visible_collection(&mut self) {
        let lang = self.config.language;
        let s = sonata_runtime::i18n::strings(lang);
        let Some(store) = self.download_store.clone() else {
            self.status_line = s.downloads_store_unavailable.to_string();
            return;
        };
        let raw_id = self
            .current_playlist_id
            .clone()
            .unwrap_or_else(|| format!("tui:{}", self.tracks_heading));
        if raw_id == "SONATA:DOWNLOADS" {
            self.clear_all_downloads();
            return;
        }
        let norm_id =
            sonata_runtime::downloads::normalize_collection_ownership_id(&raw_id).to_string();
        if self.synced_collection_ids.contains(&norm_id)
            || self.collection_download_tasks.contains_key(&norm_id)
            || self.downloaded_collections.iter().any(|c| {
                sonata_runtime::downloads::normalize_collection_ownership_id(&c.collection_id)
                    == norm_id
            })
        {
            if let Some(handle) = self.collection_download_tasks.remove(&norm_id) {
                handle.abort();
            }
            self.synced_collection_ids.remove(&norm_id);
            for owners in self.in_flight_collection_owners.values_mut() {
                owners.retain(|c| {
                    sonata_runtime::downloads::normalize_collection_ownership_id(&c.collection_id)
                        != norm_id
                });
            }
            self.in_flight_collection_owners
                .retain(|_, owners| !owners.is_empty());
            if norm_id == LIKED_MUSIC_COLLECTION_ID && self.config.auto_download_liked {
                self.config.auto_download_liked = false;
                self.save_config_async();
            }
            let title = self.tracks_heading.clone();
            let tx = self.tx.clone();
            self.status_line = sonata_runtime::i18n::fmt_removing_collection_download(lang, &title);
            tokio::spawn(async move {
                let removed = store
                    .unmark_collection_synced_and_prune_async(norm_id)
                    .await
                    .unwrap_or(0);
                emit_tui_downloads_loaded(&store, &tx).await;
                let _ = tx.send(AppEvent::StatusMessage(
                    sonata_runtime::i18n::fmt_removed_collection_freed(lang, removed),
                ));
            });
            return;
        }
        if self.visible_tracks.is_empty() {
            return;
        }
        let title = self.tracks_heading.clone();
        let tracks = self.visible_tracks.clone();
        let source = tracks
            .first()
            .map(|t| t.source)
            .unwrap_or(ProviderSource::YouTubeMusic);
        let artwork_url = tracks.first().and_then(|t| t.thumbnail_url.clone());
        self.synced_collection_ids.insert(norm_id.clone());
        let col_meta = sonata_runtime::downloads::DownloadCollectionRef {
            collection_id: norm_id.clone(),
            title: title.clone(),
            source,
            artwork_url: artwork_url.clone(),
            position: 0,
        };
        tokio::spawn(async move {
            let _ = store.mark_collection_synced_async(col_meta).await;
        });
        self.enqueue_synced_collection_tracks(norm_id, title, source, artwork_url, tracks);
    }

    pub(crate) fn enqueue_synced_collection_tracks(
        &mut self,
        norm_id: String,
        title: String,
        source: ProviderSource,
        artwork_url: Option<String>,
        tracks: Vec<Track>,
    ) {
        let Some(store) = self.download_store.clone() else {
            return;
        };
        let lang = self.config.language;
        let mut seen_ids = HashSet::new();
        let mut already_downloaded_attach = Vec::new();
        let mut to_download = Vec::new();
        for (idx, track) in tracks.into_iter().enumerate() {
            if track.id.is_empty() || !seen_ids.insert(track.id.clone()) {
                continue;
            }
            let col_ref = sonata_runtime::downloads::DownloadCollectionRef {
                collection_id: norm_id.clone(),
                title: title.clone(),
                source,
                artwork_url: artwork_url.clone(),
                position: idx,
            };
            if self.downloaded_track_ids.contains(&track.id) {
                already_downloaded_attach.push((track.id, col_ref));
            } else if self.downloading_track_ids.contains(&track.id) {
                self.in_flight_collection_owners
                    .entry(track.id)
                    .or_default()
                    .push(col_ref);
            } else {
                self.downloading_track_ids.insert(track.id.clone());
                to_download.push((track, col_ref));
            }
        }
        if !already_downloaded_attach.is_empty() {
            let store_attach = store.clone();
            let tx_attach = self.tx.clone();
            let should_refresh = to_download.is_empty();
            tokio::spawn(async move {
                for (tid, cref) in already_downloaded_attach {
                    let _ = store_attach
                        .attach_track_to_collection_async(tid, cref)
                        .await;
                }
                if should_refresh {
                    emit_tui_downloads_loaded(&store_attach, &tx_attach).await;
                }
            });
        }
        if to_download.is_empty() {
            let s = sonata_runtime::i18n::strings(lang);
            self.status_line = format!("{}: {title}", s.playlist_synced_offline);
            return;
        }
        if let Some(prev) = self.collection_download_tasks.remove(&norm_id) {
            prev.abort();
        }
        let track_ids: Vec<String> = to_download.iter().map(|(t, _)| t.id.clone()).collect();
        self.status_line =
            sonata_runtime::i18n::fmt_downloading_collection(lang, to_download.len(), &title);
        let resolver = self.resolver.clone();
        let http = self.http.clone();
        let cache_db = self.cache_db.clone();
        let hifi = self.config.hifi_substitution;
        let limit_bytes = self.config.downloads_limit_bytes();
        let tx = self.tx.clone();
        let task_col_id = norm_id.clone();
        let handle = tokio::spawn(async move {
            let ctx = DownloadTrackContext {
                store: &store,
                resolver: &resolver,
                http: &http,
                cache_db: cache_db.as_ref(),
                hifi,
                limit_bytes,
                lang,
            };
            let mut saved = 0usize;
            let mut errors = 0usize;
            for (track, col_ref) in to_download {
                match download_track_into_store(&ctx, &track, Some(col_ref)).await {
                    Ok(()) => saved += 1,
                    Err(_) => errors += 1,
                }
            }
            let _ = tx.send(AppEvent::CollectionDownloadFinished {
                collection_id: Some(task_col_id),
                title,
                track_ids,
                saved,
                errors,
            });
        });
        self.collection_download_tasks.insert(norm_id, handle);
    }

    pub(crate) fn reconcile_synced_collection_if_enabled(
        &mut self,
        collection_id: &str,
        title: String,
        source: ProviderSource,
        artwork_url: Option<String>,
        tracks: Vec<Track>,
    ) {
        let norm_id =
            sonata_runtime::downloads::normalize_collection_ownership_id(collection_id).to_string();
        if !self.synced_collection_ids.contains(&norm_id) {
            return;
        }
        if let Some(store) = self.download_store.clone() {
            let keep_ids: HashSet<String> = tracks.iter().map(|t| t.id.clone()).collect();
            let norm_prune = norm_id.clone();
            let tx = self.tx.clone();
            tokio::spawn(async move {
                let existing = store
                    .list_collection_track_ids_async(norm_prune.clone())
                    .await
                    .unwrap_or_default();
                let mut pruned = false;
                for tid in existing {
                    if !keep_ids.contains(&tid)
                        && store
                            .detach_collection_and_prune_if_orphaned_async(tid, norm_prune.clone())
                            .await
                            .unwrap_or(false)
                    {
                        pruned = true;
                    }
                }
                if pruned {
                    emit_tui_downloads_loaded(&store, &tx).await;
                }
            });
        }
        if !tracks.is_empty() {
            self.enqueue_synced_collection_tracks(norm_id, title, source, artwork_url, tracks);
        }
    }

    pub(crate) fn clear_all_downloads(&mut self) {
        let Some(store) = self.download_store.clone() else {
            return;
        };
        let tx = self.tx.clone();
        let lang = self.config.language;
        let s = sonata_runtime::i18n::strings(lang);
        self.status_line = s.clearing_all_offline_downloads.to_string();
        tokio::spawn(async move {
            let _ = store.prune_to_limit_async(0).await;
            let _ = tx.send(AppEvent::DownloadsLoaded {
                tracks: Vec::new(),
                collections: Vec::new(),
                synced_collection_ids: HashSet::new(),
                total_bytes: 0,
            });
            let s = sonata_runtime::i18n::strings(lang);
            let _ = tx.send(AppEvent::StatusMessage(
                s.cleared_all_offline_downloads.to_string(),
            ));
        });
    }

    pub(crate) fn step_downloads_limit(&mut self, forward: bool) {
        const STEPS: &[u8] = &[0, 1, 2, 5, 10, 20, 50, 100];
        let cur = self.config.downloads_limit_gb;
        let idx = STEPS
            .iter()
            .enumerate()
            .min_by_key(|(_, v)| v.abs_diff(cur))
            .map(|(i, _)| i)
            .unwrap_or(4);
        let next = if forward {
            (idx + 1) % STEPS.len()
        } else {
            (idx + STEPS.len() - 1) % STEPS.len()
        };
        self.config.downloads_limit_gb = STEPS[next];
        self.save_config_async();
        let s = sonata_runtime::i18n::strings(self.config.language);
        let label = AppConfig::downloads_limit_label_for(
            self.config.language,
            self.config.downloads_limit_gb,
        );
        self.status_line = format!("{}: {label}", s.downloads_limit);
        if let Some(limit) = self.config.downloads_limit_bytes() {
            if let Some(store) = self.download_store.clone() {
                let tx = self.tx.clone();
                tokio::spawn(async move {
                    let _ = store.prune_to_limit_async(limit).await;
                    emit_tui_downloads_loaded(&store, &tx).await;
                });
            }
        }
    }

    pub(crate) fn toggle_auto_download_liked(&mut self) {
        self.config.auto_download_liked = !self.config.auto_download_liked;
        self.save_config_async();
        let s = sonata_runtime::i18n::strings(self.config.language);
        self.status_line = format!(
            "{}: {}",
            s.auto_download_liked,
            if self.config.auto_download_liked {
                s.enabled
            } else {
                s.disabled
            }
        );
        if self.config.auto_download_liked {
            self.trigger_auto_download_liked_sync();
        } else {
            if let Some(handle) = self
                .collection_download_tasks
                .remove(LIKED_MUSIC_COLLECTION_ID)
            {
                handle.abort();
            }
            self.synced_collection_ids.remove(LIKED_MUSIC_COLLECTION_ID);
        }
    }

    fn liked_collection_title(&self) -> String {
        self.ytm_playlists
            .iter()
            .find(|p| p.id == LIKED_MUSIC_COLLECTION_ID)
            .map(|p| p.name.clone())
            .filter(|name| !name.trim().is_empty())
            .unwrap_or_else(|| {
                sonata_runtime::i18n::strings(self.config.language)
                    .liked_music
                    .to_string()
            })
    }

    pub(crate) fn trigger_auto_download_liked_track(&mut self, track: Track) {
        if !self.config.auto_download_liked
            || self.config.personal_only_mode
            || !self.downloading_track_ids.insert(track.id.clone())
        {
            return;
        }
        let existing_store = self.download_store.clone();
        let target_dir = self.config.effective_downloads_dir();
        let lang = self.config.language;
        let col_ref = sonata_runtime::downloads::DownloadCollectionRef {
            collection_id: LIKED_MUSIC_COLLECTION_ID.to_string(),
            title: self.liked_collection_title(),
            source: ProviderSource::YouTubeMusic,
            artwork_url: track.thumbnail_url.clone(),
            position: 0,
        };
        let resolver = self.resolver.clone();
        let http = self.http.clone();
        let cache_db = self.cache_db.clone();
        let hifi = self.config.hifi_substitution;
        let limit_bytes = self.config.downloads_limit_bytes();
        let tx = self.tx.clone();
        tokio::spawn(async move {
            let tid = track.id.clone();
            let title = track.title.clone();
            let Some(store) =
                resolve_or_open_tui_download_store(existing_store, target_dir, &tx).await
            else {
                let s = sonata_runtime::i18n::strings(lang);
                let _ = tx.send(AppEvent::TrackDownloadFinished {
                    track_id: tid,
                    title,
                    result: Err(s.downloads_store_unavailable.to_string()),
                });
                return;
            };
            let ctx = DownloadTrackContext {
                store: &store,
                resolver: &resolver,
                http: &http,
                cache_db: cache_db.as_ref(),
                hifi,
                limit_bytes,
                lang,
            };
            let res = download_track_into_store(&ctx, &track, Some(col_ref))
                .await
                .map_err(|e| sonata_core::redaction::sensitive_text(&e.to_string()));
            let _ = tx.send(AppEvent::TrackDownloadFinished {
                track_id: tid,
                title,
                result: res,
            });
        });
    }

    pub(crate) fn detach_liked_track_and_prune(&mut self, track_id: String) {
        if !self.config.auto_download_liked {
            return;
        }
        let Some(store) = self.download_store.clone() else {
            return;
        };
        let tx = self.tx.clone();
        tokio::spawn(async move {
            let _ = store
                .detach_collection_and_prune_if_orphaned_async(
                    track_id,
                    LIKED_MUSIC_COLLECTION_ID.to_string(),
                )
                .await;
            emit_tui_downloads_loaded(&store, &tx).await;
        });
    }

    pub(crate) fn sync_liked_music_auto_downloads(
        &mut self,
        tracks: Vec<Track>,
        prune_removed: bool,
    ) {
        if !self.config.auto_download_liked || self.config.personal_only_mode || tracks.is_empty() {
            return;
        }
        let existing_store = self.download_store.clone();
        let target_dir = self.config.effective_downloads_dir();
        let lang = self.config.language;
        let title = self.liked_collection_title();
        let track_ids: Vec<String> = tracks.iter().map(|t| t.id.clone()).collect();
        self.synced_collection_ids
            .insert(LIKED_MUSIC_COLLECTION_ID.to_string());
        for id in &track_ids {
            if !self.downloaded_track_ids.contains(id) {
                self.downloading_track_ids.insert(id.clone());
            }
        }
        let resolver = self.resolver.clone();
        let http = self.http.clone();
        let cache_db = self.cache_db.clone();
        let hifi = self.config.hifi_substitution;
        let limit_bytes = self.config.downloads_limit_bytes();
        let tx = self.tx.clone();
        tokio::spawn(async move {
            let Some(store) =
                resolve_or_open_tui_download_store(existing_store, target_dir, &tx).await
            else {
                let _ = tx.send(AppEvent::CollectionDownloadFinished {
                    collection_id: Some(LIKED_MUSIC_COLLECTION_ID.to_string()),
                    title,
                    track_ids,
                    saved: 0,
                    errors: 0,
                });
                return;
            };
            let artwork_url = tracks.first().and_then(|t| t.thumbnail_url.clone());
            let ctx = DownloadTrackContext {
                store: &store,
                resolver: &resolver,
                http: &http,
                cache_db: cache_db.as_ref(),
                hifi,
                limit_bytes,
                lang,
            };
            let (saved, errors) = sync_liked_tracks_into_store(
                &ctx,
                &title,
                artwork_url,
                tracks,
                prune_removed,
                |_, _, _| {},
            )
            .await;
            let _ = tx.send(AppEvent::CollectionDownloadFinished {
                collection_id: Some(LIKED_MUSIC_COLLECTION_ID.to_string()),
                title,
                track_ids,
                saved,
                errors,
            });
        });
    }

    pub(crate) fn trigger_auto_download_liked_sync(&mut self) {
        if !self.config.auto_download_liked || self.config.personal_only_mode {
            return;
        }
        let existing_store = self.download_store.clone();
        let target_dir = self.config.effective_downloads_dir();
        let lang = self.config.language;
        let title = self.liked_collection_title();
        let catalog = Arc::clone(&self.catalog);
        let cache_db = self.cache_db.clone();
        let resolver = self.resolver.clone();
        let http = self.http.clone();
        let hifi = self.config.hifi_substitution;
        let limit_bytes = self.config.downloads_limit_bytes();
        let tx = self.tx.clone();
        let in_memory_vllm = self
            .current_playlist_id
            .as_deref()
            .is_some_and(is_liked_songs_playlist_id)
            .then(|| self.visible_tracks.clone())
            .filter(|v| !v.is_empty());

        tokio::spawn(async move {
            let Some(store) =
                resolve_or_open_tui_download_store(existing_store, target_dir, &tx).await
            else {
                return;
            };
            let (tracks, live_ok) = fetch_liked_tracks_for_provider_sync(
                &catalog,
                cache_db.clone(),
                &title,
                in_memory_vllm,
            )
            .await;
            if tracks.is_empty() {
                return;
            }
            let track_ids: Vec<String> = tracks.iter().map(|t| t.id.clone()).collect();
            let artwork_url = tracks.first().and_then(|t| t.thumbnail_url.clone());
            let ctx = DownloadTrackContext {
                store: &store,
                resolver: &resolver,
                http: &http,
                cache_db: cache_db.as_ref(),
                hifi,
                limit_bytes,
                lang,
            };
            let (saved, errors) = sync_liked_tracks_into_store(
                &ctx,
                &title,
                artwork_url,
                tracks,
                live_ok,
                |_, _, _| {},
            )
            .await;
            let _ = tx.send(AppEvent::CollectionDownloadFinished {
                collection_id: Some(LIKED_MUSIC_COLLECTION_ID.to_string()),
                title,
                track_ids,
                saved,
                errors,
            });
        });
    }

    pub(crate) fn set_downloads_dir(&mut self, dir: Option<std::path::PathBuf>) {
        let dir = dir.filter(|p| !p.as_os_str().is_empty());
        self.config.downloads_dir = dir;
        self.save_config_async();
        let target_dir = self.config.effective_downloads_dir();
        let s = sonata_runtime::i18n::strings(self.config.language);
        self.status_line = format!("{}: {}", s.downloads_dir, target_dir.display());
        let tx = self.tx.clone();
        tokio::spawn(async move {
            if let Ok(store) =
                sonata_runtime::downloads::DownloadStore::open_async(target_dir.clone()).await
            {
                let _ = tx.send(AppEvent::DownloadsStoreOpened { store, target_dir });
            }
        });
    }

    pub(crate) fn toggle_discord_rpc(&mut self) {
        self.config.discord_rpc_enabled = !self.config.discord_rpc_enabled;
        self.save_config_async();
        self.discord_rpc.try_update_config(
            sonata_runtime::player::ListenTelemetryController::discord_config_from(&self.config),
        );
        self.sync_discord_rpc();
        let s = sonata_runtime::i18n::strings(self.config.language);
        self.status_line = if self.config.discord_rpc_enabled && !self.discord_rpc.is_signed_in() {
            format!(
                "{}: {} · {}",
                s.discord_rpc, s.enabled, s.discord_sign_in_hint
            )
        } else {
            format!(
                "{}: {}",
                s.discord_rpc,
                if self.config.discord_rpc_enabled {
                    s.enabled
                } else {
                    s.disabled
                }
            )
        };
    }

    pub(crate) fn activate_discord_account(&mut self) {
        use sonata_runtime::discord::DiscordRpcStatus;
        let s = sonata_runtime::i18n::strings(self.config.language);
        match self.discord_rpc.status() {
            DiscordRpcStatus::Authorizing => {
                self.discord_rpc.cancel_oauth_login();
                self.status_line = s.cancel.to_string();
            }
            DiscordRpcStatus::Connected { .. }
            | DiscordRpcStatus::Connecting
            | DiscordRpcStatus::Reconnecting => {
                self.discord_rpc.sign_out();
                self.status_line = s.discord_signed_out.to_string();
            }
            DiscordRpcStatus::Error(_) => {
                self.discord_rpc.reconnect();
                self.status_line = s.discord_reconnecting.to_string();
            }
            DiscordRpcStatus::NotSignedIn
            | DiscordRpcStatus::AuthFailed
            | DiscordRpcStatus::Disabled
            | DiscordRpcStatus::Disconnected => {
                if !self.config.discord_rpc_enabled {
                    self.config.discord_rpc_enabled = true;
                    self.save_config_async();
                    self.discord_rpc.try_update_config(
                        sonata_runtime::player::ListenTelemetryController::discord_config_from(
                            &self.config,
                        ),
                    );
                }
                match self.discord_rpc.start_oauth_login() {
                    Ok(_) => {
                        self.status_line = s.discord_oauth_opened.to_string();
                    }
                    Err(err) => {
                        self.status_line = format!("Discord: {err}");
                    }
                }
            }
        }
    }

    pub(crate) fn reconnect_discord_rpc(&mut self) {
        self.discord_rpc.reconnect();
        let s = sonata_runtime::i18n::strings(self.config.language);
        self.status_line = s.discord_reconnecting.to_string();
    }

    pub(crate) fn test_server_form(&mut self, form: &ServerFormState) {
        let mut profile = build_tui_server_profile(form);
        let tx = self.tx.clone();
        self.status_line =
            sonata_runtime::i18n::fmt_testing_item(self.config.language, &profile.name);
        tokio::spawn(async move {
            let res = prepare_and_ping_tui_server(&mut profile).await;
            let _ = tx.send(AppEvent::ServerTested {
                server_id: profile.id,
                result: res,
            });
        });
    }

    pub(crate) fn save_server_form(&mut self, form: &ServerFormState) {
        let mut profile = build_tui_server_profile(form);
        let lang = self.config.language;
        let s = sonata_runtime::i18n::strings(lang);
        let smb_has_mount = profile.kind == ServerKind::Smb && profile.local_mount_path.is_some();
        if profile.base_url.trim().is_empty() && !smb_has_mount {
            self.status_line = s.server_url_empty.to_string();
            return;
        }
        let tx = self.tx.clone();
        self.status_line = sonata_runtime::i18n::fmt_saving_item(lang, &profile.name);
        tokio::spawn(async move {
            if let Err(err) =
                sonata_core::providers::servers::validate_server_transport(&profile).await
            {
                let _ = tx.send(AppEvent::StatusMessage(err.to_string()));
                return;
            }
            let ping_res = prepare_and_ping_tui_server(&mut profile).await;
            let message = match ping_res {
                Ok(msg) => sonata_runtime::i18n::fmt_saved_server(lang, &profile.name, &msg),
                Err(err) => {
                    sonata_runtime::i18n::fmt_saved_server_warning(lang, &profile.name, &err)
                }
            };
            let _ = tx.send(AppEvent::ServerSaved { profile, message });
        });
    }

    pub(crate) fn toggle_server_enabled(&mut self, server_id: &str) {
        let mut changed = None;
        if let Some(profile) = self.server_profiles.iter_mut().find(|p| p.id == server_id) {
            profile.enabled = !profile.enabled;
            changed = Some((profile.enabled, profile.name.clone()));
        }
        if let Some((enabled, name)) = changed {
            let list = self.server_profiles.clone();
            let paths = self.paths.clone();
            self.rebuild_sidebar();
            let tx = self.tx.clone();
            let lang = self.config.language;
            tokio::spawn(async move {
                let _ = tokio::task::spawn_blocking(move || {
                    sonata_core::providers::servers::save_server_profiles(&paths, &list)
                })
                .await;
                let _ = tx.send(AppEvent::StatusMessage(
                    sonata_runtime::i18n::fmt_server_toggled(lang, enabled, &name),
                ));
            });
        }
    }

    pub(crate) fn remove_server_profile(&mut self, server_id: &str) {
        let before = self.server_profiles.len();
        self.server_profiles.retain(|p| p.id != server_id);
        if self.server_profiles.len() == before {
            return;
        }
        self.rebuild_sidebar();
        let list = self.server_profiles.clone();
        let paths = self.paths.clone();
        let tx = self.tx.clone();
        let lang = self.config.language;
        tokio::spawn(async move {
            let _ = tokio::task::spawn_blocking(move || {
                sonata_core::providers::servers::save_server_profiles(&paths, &list)
            })
            .await;
            let s = sonata_runtime::i18n::strings(lang);
            let _ = tx.send(AppEvent::StatusMessage(
                s.removed_music_server_profile.to_string(),
            ));
        });
    }

    pub(crate) fn open_server_browser(
        &mut self,
        profile: sonata_core::providers::servers::ServerProfile,
    ) {
        let tab = if profile.kind == sonata_core::providers::servers::ServerKind::WebDav {
            ServerBrowserTab::Libraries
        } else {
            ServerBrowserTab::Tracks
        };
        let state = ServerBrowserState {
            server_id: profile.id.clone(),
            server_name: profile.name.clone(),
            server_kind: profile.kind,
            tab,
            selected: 0,
            folder_path: None,
        };
        self.tracks_req_id = self.tracks_req_id.wrapping_add(1);
        self.current_playlist_id = Some(format!("server:{}", profile.id));
        self.tracks_heading = format!("{} [{}]", profile.name, profile.kind.short_tag());
        self.modal = ActiveModal::ServerBrowser(state);
        self.load_server_browse(profile.id, None, None);
    }

    pub(crate) fn load_server_browse(
        &mut self,
        server_id: String,
        library_id: Option<String>,
        folder_path: Option<String>,
    ) {
        let Some(profile) = self
            .server_profiles
            .iter()
            .find(|p| p.id == server_id)
            .cloned()
        else {
            return;
        };
        self.server_browse_req_id = self.server_browse_req_id.wrapping_add(1);
        let req_id = self.server_browse_req_id;
        self.server_loading = true;
        self.server_error = None;
        let client = self.server_client.clone();
        let tx = self.tx.clone();
        tokio::spawn(async move {
            if profile.kind == sonata_core::providers::servers::ServerKind::WebDav {
                let raw_folder = folder_path.as_deref().map(|raw| {
                    sonata_core::providers::servers::parse_server_item_id(raw)
                        .map(|r| r.item_id)
                        .unwrap_or_else(|| raw.to_string())
                });
                match sonata_core::providers::servers::webdav::browse_folder(
                    &profile,
                    raw_folder.as_deref(),
                )
                .await
                {
                    Ok(listing) => {
                        let libs = listing
                            .folders
                            .iter()
                            .map(|f| sonata_core::providers::servers::ServerLibrary {
                                id: sonata_core::providers::servers::encode_server_item_id(
                                    sonata_core::providers::servers::ServerKind::WebDav,
                                    &profile.id,
                                    &f.path,
                                ),
                                name: f.name.clone(),
                                kind: "folder".to_string(),
                            })
                            .collect();
                        let folders = listing.folders.into_iter().map(|f| f.path).collect();
                        let _ = tx.send(AppEvent::ServerBrowseLoaded {
                            req_id,
                            server_id,
                            folder_path: raw_folder,
                            libraries: libs,
                            artists: Vec::new(),
                            albums: Vec::new(),
                            playlists: Vec::new(),
                            tracks: listing.tracks,
                            folders,
                            error: None,
                        });
                    }
                    Err(err) => {
                        let _ = tx.send(AppEvent::ServerBrowseLoaded {
                            req_id,
                            server_id,
                            folder_path: raw_folder,
                            libraries: Vec::new(),
                            artists: Vec::new(),
                            albums: Vec::new(),
                            playlists: Vec::new(),
                            tracks: Vec::new(),
                            folders: Vec::new(),
                            error: Some(err.to_string()),
                        });
                    }
                }
                return;
            }

            let lib_arg = folder_path.as_deref().or(library_id.as_deref());
            let libs_fut = client.list_libraries(&profile);
            let artists_fut = client.list_artists(&profile, lib_arg);
            let albums_fut = client.list_albums(&profile, lib_arg, None);
            let playlists_fut = client.list_playlists(&profile);
            let smb_tracks_fut = async {
                if profile.kind == ServerKind::Smb {
                    client
                        .get_playlist_tracks(&profile, lib_arg.unwrap_or("."))
                        .await
                        .unwrap_or_default()
                } else {
                    Vec::new()
                }
            };
            let (libs, artists, albums, playlists, smb_tracks) = tokio::join!(
                libs_fut,
                artists_fut,
                albums_fut,
                playlists_fut,
                smb_tracks_fut
            );
            let error = libs
                .as_ref()
                .err()
                .or(albums.as_ref().err())
                .or(playlists.as_ref().err())
                .map(|e| e.to_string());
            let folders = if profile.kind == ServerKind::Smb {
                libs.as_ref()
                    .map(|items| items.iter().map(|l| l.id.clone()).collect())
                    .unwrap_or_default()
            } else {
                Vec::new()
            };
            let _ = tx.send(AppEvent::ServerBrowseLoaded {
                req_id,
                server_id,
                folder_path: None,
                libraries: libs.unwrap_or_default(),
                artists: artists.unwrap_or_default(),
                albums: albums.unwrap_or_default(),
                playlists: playlists.unwrap_or_default(),
                tracks: smb_tracks,
                folders,
                error,
            });
        });
    }

    pub(crate) fn activate_server_browser_item(&mut self) {
        let ActiveModal::ServerBrowser(st) = self.modal.clone() else {
            return;
        };
        let Some(profile) = self
            .server_profiles
            .iter()
            .find(|p| p.id == st.server_id)
            .cloned()
        else {
            return;
        };
        match st.tab {
            ServerBrowserTab::Tracks => {
                if self.server_tracks.is_empty() {
                    return;
                }
                let idx = st.selected.min(self.server_tracks.len().saturating_sub(1));
                self.set_visible_tracks_synced(self.server_tracks.clone());
                self.track_table_state.select(Some(idx));
                self.modal = ActiveModal::None;
                self.focus = FocusPane::Tracks;
                self.play_selected_track();
            }
            ServerBrowserTab::Libraries => {
                if let Some(lib) = self.server_libraries.get(st.selected).cloned() {
                    if st.server_kind == sonata_core::providers::servers::ServerKind::WebDav {
                        self.load_server_browse(st.server_id, None, Some(lib.id));
                    } else {
                        self.load_server_browse(st.server_id, Some(lib.id), None);
                    }
                }
            }
            ServerBrowserTab::Playlists => {
                let Some(pl) = self.server_playlists.get(st.selected).cloned() else {
                    return;
                };
                self.tracks_req_id = self.tracks_req_id.wrapping_add(1);
                let req_id = self.tracks_req_id;
                let heading = format!("[{}] {}", profile.kind.short_tag(), pl.name);
                self.current_playlist_id = Some(pl.id.clone());
                self.modal = ActiveModal::None;
                self.focus = FocusPane::Tracks;
                self.status_line =
                    sonata_runtime::i18n::fmt_loading_item(self.config.language, &pl.name);
                let client = self.server_client.clone();
                let tx = self.tx.clone();
                tokio::spawn(async move {
                    let tracks = client
                        .get_playlist_tracks(&profile, &pl.id)
                        .await
                        .unwrap_or_default();
                    let _ = tx.send(AppEvent::TracksLoaded {
                        req_id,
                        playlist_id: Some(pl.id),
                        heading,
                        tracks,
                        silent_replace: false,
                    });
                });
            }
            ServerBrowserTab::Albums => {
                let Some(card) = self.server_albums.get(st.selected).cloned() else {
                    return;
                };
                let album_id = card.id.clone();
                if album_id.is_empty() {
                    return;
                }
                self.tracks_req_id = self.tracks_req_id.wrapping_add(1);
                let req_id = self.tracks_req_id;
                let heading = format!("[{}] {}", profile.kind.short_tag(), card.title);
                self.current_playlist_id = Some(album_id.clone());
                self.modal = ActiveModal::None;
                self.focus = FocusPane::Tracks;
                self.status_line =
                    sonata_runtime::i18n::fmt_loading_item(self.config.language, &card.title);
                let client = self.server_client.clone();
                let tx = self.tx.clone();
                tokio::spawn(async move {
                    let tracks = client
                        .get_album(&profile, &album_id)
                        .await
                        .map(|a| a.tracks)
                        .unwrap_or_default();
                    let _ = tx.send(AppEvent::TracksLoaded {
                        req_id,
                        playlist_id: Some(album_id),
                        heading,
                        tracks,
                        silent_replace: false,
                    });
                });
            }
            ServerBrowserTab::Artists => {
                let Some(card) = self.server_artists.get(st.selected).cloned() else {
                    return;
                };
                let artist_id = card.id.clone();
                if artist_id.is_empty() {
                    return;
                }
                self.tracks_req_id = self.tracks_req_id.wrapping_add(1);
                let req_id = self.tracks_req_id;
                let heading = format!("[{}] {}", profile.kind.short_tag(), card.title);
                self.current_playlist_id = Some(artist_id.clone());
                self.modal = ActiveModal::None;
                self.focus = FocusPane::Tracks;
                self.status_line =
                    sonata_runtime::i18n::fmt_loading_item(self.config.language, &card.title);
                let client = self.server_client.clone();
                let tx = self.tx.clone();
                tokio::spawn(async move {
                    let raw_artist_id =
                        sonata_core::providers::servers::parse_server_item_id(&artist_id)
                            .map(|r| r.item_id)
                            .unwrap_or_else(|| artist_id.clone());
                    let albums = client
                        .list_albums(&profile, None, Some(&raw_artist_id))
                        .await
                        .unwrap_or_default();
                    let mut tracks = Vec::new();
                    for album_card in albums.into_iter().take(5) {
                        if !album_card.id.is_empty() {
                            if let Ok(detail) = client.get_album(&profile, &album_card.id).await {
                                tracks.extend(detail.tracks);
                            }
                        }
                    }
                    let _ = tx.send(AppEvent::TracksLoaded {
                        req_id,
                        playlist_id: Some(artist_id),
                        heading,
                        tracks,
                        silent_replace: false,
                    });
                });
            }
        }
    }
}

fn strip_heading_prefix(heading: &str) -> &str {
    let trimmed = heading.trim();
    if let Some(rest) = trimmed.strip_prefix('[') {
        if let Some((_, after)) = rest.split_once("] ") {
            let clean = after.trim();
            if !clean.is_empty() {
                return clean;
            }
        }
    }
    trimmed
}

fn build_tui_server_profile(
    form: &ServerFormState,
) -> sonata_core::providers::servers::ServerProfile {
    let base_url = form.base_url.trim().trim_end_matches('/').to_string();
    let name = if form.name.trim().is_empty() {
        form.kind.display_name().to_string()
    } else {
        form.name.trim().to_string()
    };
    let clean = |s: &str| {
        let t = s.trim();
        if t.is_empty() {
            None
        } else {
            Some(t.to_string())
        }
    };
    let token = clean(&form.token);
    let slug: String = name
        .chars()
        .filter(|c| c.is_ascii_alphanumeric())
        .map(|c| c.to_ascii_lowercase())
        .take(12)
        .collect();
    let ts = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis())
        .unwrap_or(0);
    let id = form.editing_id.clone().unwrap_or_else(|| {
        format!(
            "{}-{}-{ts}",
            form.kind.short_tag().to_lowercase(),
            if slug.is_empty() { "srv" } else { &slug },
        )
    });
    sonata_core::providers::servers::ServerProfile {
        id,
        name,
        kind: form.kind,
        base_url,
        username: clean(&form.username),
        password: clean(&form.password),
        api_key: if matches!(form.kind, ServerKind::Jellyfin | ServerKind::Subsonic) {
            token.clone()
        } else {
            None
        },
        access_token: None,
        user_id: None,
        bearer_token: if form.kind == ServerKind::WebDav {
            token
        } else {
            None
        },
        library_ids: Vec::new(),
        share: clean(&form.share),
        domain: clean(&form.domain),
        local_mount_path: clean(&form.mount_path).map(std::path::PathBuf::from),
        allow_insecure_lan_http: form.allow_insecure_lan_http,
        enabled: true,
    }
}

async fn prepare_and_ping_tui_server(
    profile: &mut sonata_core::providers::servers::ServerProfile,
) -> Result<String, String> {
    sonata_core::providers::servers::validate_server_transport(profile)
        .await
        .map_err(|e| e.to_string())?;
    if profile.kind == sonata_core::providers::servers::ServerKind::Jellyfin
        && profile.api_key.is_none()
        && profile.access_token.is_none()
    {
        if let (Some(user), Some(pass)) = (profile.username.as_deref(), profile.password.as_deref())
        {
            match sonata_core::providers::servers::jellyfin::authenticate_by_name_with_policy(
                &profile.base_url,
                user,
                pass,
                "sonata-tui",
                profile.allow_insecure_lan_http,
            )
            .await
            {
                Ok(auth) => {
                    profile.access_token = Some(auth.access_token);
                    profile.user_id = Some(auth.user_id);
                }
                Err(err) => return Err(err.to_string()),
            }
        }
    }
    let client = sonata_core::providers::servers::ServerClient::new();
    client.ping(profile).await.map_err(|e| e.to_string())
}

#[allow(clippy::too_many_arguments)]
async fn resolve_or_open_tui_download_store(
    existing: Option<sonata_runtime::downloads::DownloadStore>,
    target_dir: std::path::PathBuf,
    tx: &tokio::sync::mpsc::UnboundedSender<AppEvent>,
) -> Option<sonata_runtime::downloads::DownloadStore> {
    if let Some(store) = existing {
        return Some(store);
    }
    let store = sonata_runtime::downloads::DownloadStore::open_async(target_dir.clone())
        .await
        .ok()?;
    let _ = tx.send(AppEvent::DownloadsStoreOpened {
        store: store.clone(),
        target_dir,
    });
    Some(store)
}

pub(crate) fn upsert_tui_server_profile(
    profiles: &mut Vec<sonata_core::providers::servers::ServerProfile>,
    profile: sonata_core::providers::servers::ServerProfile,
) {
    if let Some(existing) = profiles.iter_mut().find(|p| p.id == profile.id) {
        *existing = profile;
    } else {
        profiles.push(profile);
    }
}

pub(super) async fn emit_tui_downloads_loaded(
    store: &sonata_runtime::downloads::DownloadStore,
    tx: &tokio::sync::mpsc::UnboundedSender<AppEvent>,
) {
    let tracks = store.list_tracks_async().await.unwrap_or_default();
    let collections = store.list_collections_async().await.unwrap_or_default();
    let synced_collection_ids = store
        .list_synced_collection_ids_async()
        .await
        .unwrap_or_default()
        .into_iter()
        .collect();
    let total_bytes = store.total_bytes_async().await.unwrap_or(0);
    let _ = tx.send(AppEvent::DownloadsLoaded {
        tracks,
        collections,
        synced_collection_ids,
        total_bytes,
    });
}

#[cfg(test)]
mod tests {
    use super::upsert_tui_server_profile;
    use sonata_core::providers::servers::ServerProfile;

    fn sample_profile(id: &str, name: &str, enabled: bool) -> ServerProfile {
        ServerProfile {
            id: id.to_string(),
            name: name.to_string(),
            kind: sonata_core::providers::servers::ServerKind::Jellyfin,
            base_url: "https://music.example.com".to_string(),
            enabled,
            username: None,
            password: None,
            api_key: None,
            access_token: None,
            user_id: None,
            bearer_token: None,
            library_ids: Vec::new(),
            share: None,
            domain: None,
            local_mount_path: None,
            allow_insecure_lan_http: false,
        }
    }

    #[test]
    fn tui_upsert_server_profile_preserves_other_profiles() {
        let mut profiles = vec![
            sample_profile("s1", "One", true),
            sample_profile("s2", "Two", false),
        ];
        upsert_tui_server_profile(&mut profiles, sample_profile("s1", "One Updated", true));
        assert_eq!(profiles[0].name, "One Updated");
        assert!(!profiles[1].enabled);
    }

    #[tokio::test]
    async fn tui_collection_sync_dedups_and_toggle_remove_preserves_shared_and_manual_tracks() {
        use crate::app::App;
        use sonata_core::providers::{ProviderSource, Track};
        use sonata_runtime::config::AppConfig;
        use sonata_runtime::downloads::{DownloadCollectionRef, DownloadStore, DownloadTrackInput};

        let (mut app, _srx, mut arx) = App::new_for_test(AppConfig::default());
        let dl_dir = app.config.effective_downloads_dir();
        let store = DownloadStore::open(&dl_dir).expect("open download store");
        app.download_store = Some(store.clone());

        let mk_track = |id: &str| Track {
            id: id.to_string(),
            title: format!("Title {id}"),
            artist: "Test Artist".to_string(),
            album: String::new(),
            duration_secs: Some(120),
            thumbnail_url: None,
            source: ProviderSource::YouTubeMusic,
            audio_badge: None,
            set_video_id: None,
            liked: false,
            album_id: None,
            is_explicit: false,
        };
        let t_shared = mk_track("test-tui-shared");
        let t_only_a = mk_track("test-tui-only-a");
        let t_manual = mk_track("test-tui-manual");

        let col_b = DownloadCollectionRef {
            collection_id: "PL_TUI_B".to_string(),
            title: "TUI Playlist B".to_string(),
            source: ProviderSource::YouTubeMusic,
            artwork_url: None,
            position: 0,
        };
        let col_a = DownloadCollectionRef {
            collection_id: "PL_TUI_A".to_string(),
            title: "TUI Playlist A".to_string(),
            source: ProviderSource::YouTubeMusic,
            artwork_url: None,
            position: 0,
        };
        store.mark_collection_synced(&col_b).unwrap();
        store
            .save_track_bytes(
                &DownloadTrackInput {
                    track: t_shared.clone(),
                    audio_badge: "OPUS".to_string(),
                    bitrate_kbps: Some(160),
                    container: "opus".to_string(),
                    artwork_url: None,
                    collection: Some(col_b),
                },
                &[1_u8; 16],
                None,
            )
            .unwrap();
        store
            .save_track_bytes(
                &DownloadTrackInput {
                    track: t_only_a.clone(),
                    audio_badge: "OPUS".to_string(),
                    bitrate_kbps: Some(160),
                    container: "opus".to_string(),
                    artwork_url: None,
                    collection: Some(col_a),
                },
                &[2_u8; 16],
                None,
            )
            .unwrap();
        store
            .save_track_bytes(
                &DownloadTrackInput {
                    track: t_manual.clone(),
                    audio_badge: "OPUS".to_string(),
                    bitrate_kbps: Some(160),
                    container: "opus".to_string(),
                    artwork_url: None,
                    collection: None,
                },
                &[3_u8; 16],
                None,
            )
            .unwrap();

        app.downloaded_track_ids = [
            t_shared.id.clone(),
            t_only_a.id.clone(),
            t_manual.id.clone(),
        ]
        .into_iter()
        .collect();
        app.synced_collection_ids.insert("PL_TUI_B".to_string());
        app.current_playlist_id = Some("PL_TUI_A".to_string());
        app.tracks_heading = "TUI Playlist A".to_string();
        app.visible_tracks = vec![t_shared.clone(), t_only_a.clone(), t_manual.clone()];

        // First toggle marks PL_TUI_A synced and attaches ownership without re-downloading.
        app.toggle_download_visible_collection();
        assert!(app.synced_collection_ids.contains("PL_TUI_A"));
        assert!(app.downloading_track_ids.is_empty());

        for _ in 0..20 {
            tokio::time::sleep(std::time::Duration::from_millis(20)).await;
            while let Ok(ev) = arx.try_recv() {
                app.handle_app_event(ev);
            }
            if store.is_collection_synced("PL_TUI_A").unwrap()
                && store
                    .list_collection_track_ids("PL_TUI_A")
                    .unwrap()
                    .contains(&t_shared.id)
            {
                break;
            }
        }
        assert!(store.is_collection_synced("PL_TUI_A").unwrap());
        assert!(store
            .list_collection_track_ids("PL_TUI_A")
            .unwrap()
            .contains(&t_shared.id));

        // Second toggle removes PL_TUI_A: deletes t_only_a, preserves t_shared (PL_TUI_B) & t_manual.
        app.toggle_download_visible_collection();
        assert!(!app.synced_collection_ids.contains("PL_TUI_A"));
        for _ in 0..20 {
            tokio::time::sleep(std::time::Duration::from_millis(20)).await;
            while let Ok(ev) = arx.try_recv() {
                app.handle_app_event(ev);
            }
            if !store.is_collection_synced("PL_TUI_A").unwrap()
                && store.get_track(&t_only_a.id).unwrap().is_none()
            {
                break;
            }
        }
        assert!(!store.is_collection_synced("PL_TUI_A").unwrap());
        assert!(store.get_track(&t_only_a.id).unwrap().is_none());
        assert!(store.get_track(&t_shared.id).unwrap().is_some());
        assert!(store.get_track(&t_manual.id).unwrap().is_some());
    }
}
