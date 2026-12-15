//! Account sign-in, library browsing, search, likes, and Hyprland opacity sync for the desktop backend.
//!
//! 1. **Auth & Account**: `start_sign_in`, `refresh_account`, and `sign_out` manage browser cookie extraction and YouTube Music profile state.
//! 2. **Feeds & Browse**: `load_home_feed`, `open_artist`, `open_album`, `open_collection`, and `execute_search` run stale-guarded background queries.
//! 3. **Submodules**: delegates playlist CRUD (`playlists`), offline downloads (`downloads`), local scanning (`local`), server browsing (`servers`), and artwork caching (`art_proxy`).

mod art_proxy;
mod downloads;
mod local;
mod playlists;
mod servers;

pub(super) use art_proxy::{
    cache_self_hosted_art_url, needs_backend_art_proxy, profile_needs_backend_art_proxy,
};

use crate::backend::types::{InternalEvent, NavTarget};
use crate::backend::BackendEngine;
use art_proxy::{
    collect_artist_thumbs, collect_cards_thumbs, proxy_self_hosted_art_map, rewrite_album_thumbs,
    rewrite_artist_thumbs, rewrite_cards_thumbs, rewrite_tracks_thumbs,
};
use sonata_core::auth::ExtractedCookies;
use sonata_core::playlists::PERSONAL_PLAYLIST_ID_PREFIX;
use sonata_core::providers::servers::parse_server_item_id;
use sonata_core::providers::ytmusic::{ArtistPage, HomeShelf, MoodChip, YtMusicClient};
use sonata_core::providers::{ProviderSource, Track};
use sonata_runtime::auth::extract_ytm_cookies_from_browser;
use sonata_runtime::hyprland;
use sonata_runtime::media;
use sonata_runtime::process::LinuxStreamResolver;

fn extract_primary_artist_name(raw: &str) -> String {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return String::new();
    }
    let mut best = trimmed;
    for sep in [
        " • ", " · ", " feat. ", " Feat. ", " ft. ", " Ft. ", " x ", " × ", " & ", ",", ";",
    ] {
        if let Some((head, _)) = best.split_once(sep) {
            let cand = head.trim();
            if !cand.is_empty() {
                best = cand;
            }
        }
    }
    let lower = best.to_ascii_lowercase();
    if lower.ends_with(" plays")
        || lower.ends_with(" listeners")
        || lower.ends_with(" views")
        || lower.ends_with(" songs")
        || lower.ends_with(" tracks")
        || lower.chars().all(|c| c.is_ascii_digit() || c == ',')
    {
        return String::new();
    }
    best.to_string()
}

pub(super) fn is_liked_songs_playlist_id(id: &str) -> bool {
    let trimmed = id.trim();
    matches!(trimmed.strip_prefix("VL").unwrap_or(trimmed), "LM")
        || trimmed == sonata_core::providers::TIDAL_LIKED_ID
        || trimmed == sonata_core::providers::QOBUZ_LIKED_ID
        || trimmed == sonata_core::providers::DEEZER_LIKED_ID
}

impl BackendEngine {
    pub(super) fn sync_loaded_tracks_liked(&mut self, tracks: &mut [Track]) {
        let mut liked_changed = false;
        for track in tracks {
            if track.liked {
                if self.liked_track_ids.insert(track.id.clone()) {
                    liked_changed = true;
                }
            } else if self.liked_track_ids.contains(&track.id) {
                track.liked = true;
            }
        }
        if liked_changed {
            self.revisions.liked = self.revisions.liked.wrapping_add(1);
        }
    }

    pub(super) fn sync_loaded_shelves_liked(&mut self, shelves: &mut [HomeShelf]) {
        let mut liked_changed = false;
        for shelf in shelves {
            self.sync_loaded_tracks_liked(&mut shelf.tracks);
            for card in &mut shelf.cards {
                if let Some(track) = card.track.as_mut() {
                    if track.liked {
                        if self.liked_track_ids.insert(track.id.clone()) {
                            liked_changed = true;
                        }
                    } else if self.liked_track_ids.contains(&track.id) {
                        track.liked = true;
                    }
                }
            }
        }
        if liked_changed {
            self.revisions.liked = self.revisions.liked.wrapping_add(1);
        }
    }

    fn set_track_liked_across_collections(&mut self, track_id: Option<&str>, liked: bool) {
        let update_tracks = |tracks: &mut Vec<Track>| -> bool {
            let mut changed = false;
            for track in tracks.iter_mut() {
                if track_id.is_none_or(|id| track.id == id) && track.liked != liked {
                    track.liked = liked;
                    changed = true;
                }
            }
            changed
        };
        if update_tracks(&mut self.playlist_tracks) {
            self.revisions.detail = self.revisions.detail.wrapping_add(1);
        }
        let search_changed = update_tracks(&mut self.search_results)
            | update_tracks(&mut self.search_rich.songs)
            | update_tracks(&mut self.search_rich.videos);
        if search_changed {
            self.revisions.search = self.revisions.search.wrapping_add(1);
        }
        if update_tracks(&mut self.history_tracks) | update_tracks(&mut self.last_played_tracks) {
            self.revisions.history = self.revisions.history.wrapping_add(1);
        }
        if update_tracks(&mut self.playback.queue) {
            self.revisions.queue = self.revisions.queue.wrapping_add(1);
        }
        update_tracks(&mut self.prefetched_autoplay_tracks);
        if update_tracks(&mut self.server_tracks) {
            self.revisions.servers = self.revisions.servers.wrapping_add(1);
        }
        if update_tracks(&mut self.local_scan.tracks) {
            self.revisions.local = self.revisions.local.wrapping_add(1);
        }
        let mut personal_changed = false;
        for pl in &mut self.personal_playlists {
            personal_changed |= update_tracks(&mut pl.tracks);
        }
        if personal_changed {
            self.revisions.playlists = self.revisions.playlists.wrapping_add(1);
        }

        let update_shelves = |shelves: &mut Vec<HomeShelf>| -> bool {
            let mut changed = false;
            for shelf in shelves {
                changed |= update_tracks(&mut shelf.tracks);
                for card in &mut shelf.cards {
                    if let Some(track) = card.track.as_mut() {
                        if track_id.is_none_or(|id| track.id == id) && track.liked != liked {
                            track.liked = liked;
                            changed = true;
                        }
                    }
                }
            }
            changed
        };

        if update_shelves(&mut self.home_shelves) {
            self.revisions.home = self.revisions.home.wrapping_add(1);
        }
        let mut explore_changed =
            update_shelves(&mut self.explore_shelves) | update_shelves(&mut self.mood_page_shelves);
        if let Some(shelf) = &mut self.shelf_detail {
            explore_changed |= update_tracks(&mut shelf.tracks);
            for card in &mut shelf.cards {
                if let Some(track) = card.track.as_mut() {
                    if track_id.is_none_or(|id| track.id == id) && track.liked != liked {
                        track.liked = liked;
                        explore_changed = true;
                    }
                }
            }
        }
        if explore_changed {
            self.revisions.explore = self.revisions.explore.wrapping_add(1);
        }
        if update_shelves(&mut self.radio_shelves) {
            self.revisions.radio = self.revisions.radio.wrapping_add(1);
        }

        let mut detail_changed = false;
        if let Some(artist) = &mut self.artist_page {
            detail_changed |= update_tracks(&mut artist.popular_tracks);
        }
        if let Some(album) = &mut self.album_detail {
            detail_changed |= update_tracks(&mut album.tracks);
        }
        if detail_changed {
            self.revisions.detail = self.revisions.detail.wrapping_add(1);
        }
    }

    pub(super) fn apply_track_like_state(&mut self, track_id: &str, liked: bool) {
        if liked {
            self.liked_track_ids.insert(track_id.to_string());
        } else {
            self.liked_track_ids.remove(track_id);
        }
        self.revisions.liked = self.revisions.liked.wrapping_add(1);
        self.set_track_liked_across_collections(Some(track_id), liked);

        if !liked
            && self
                .playlist_id
                .as_deref()
                .is_some_and(is_liked_songs_playlist_id)
        {
            self.playlist_tracks.retain(|track| track.id != track_id);
            self.revisions.detail = self.revisions.detail.wrapping_add(1);
        }

        let session = self.session.clone();
        let track_id = track_id.to_string();
        tokio::spawn(async move {
            let _ = session
                .send(sonata_runtime::player::SessionCommand::UpdateTrackLiked { track_id, liked })
                .await;
        });
    }

    pub(super) fn clear_all_track_likes(&mut self) {
        self.liked_track_ids.clear();
        self.revisions.liked = self.revisions.liked.wrapping_add(1);
        self.set_track_liked_across_collections(None, false);
        let session = self.session.clone();
        tokio::spawn(async move {
            let _ = session
                .send(sonata_runtime::player::SessionCommand::ClearTrackLikes)
                .await;
        });
    }

    pub(super) fn start_sign_in(&mut self, browser_id: String) {
        self.auth_req_id = self.auth_req_id.wrapping_add(1);
        let req_id = self.auth_req_id;
        self.signing_in = true;
        self.sign_in_error = None;
        self.revisions.auth = self.revisions.auth.wrapping_add(1);
        let lang = self.config.language;
        self.status_line = sonata_runtime::i18n::fmt_signing_in_via(lang, &browser_id);

        let http = self.http.clone();
        let paths = self.paths.clone();
        let cache_limit = self.config.cache_limit_bytes();
        let lang_code = lang.code();
        let int_tx = self.int_tx.clone();
        tokio::spawn(async move {
            let bid = browser_id.clone();
            let cookies =
                tokio::task::spawn_blocking(move || extract_ytm_cookies_from_browser(&bid))
                    .await
                    .unwrap_or_default();

            if !cookies.has_ytm_auth() {
                let label = cookies
                    .browser_name
                    .clone()
                    .unwrap_or_else(|| browser_id.clone());
                let _ = int_tx.send(InternalEvent::SignInFinished {
                    req_id,
                    browser_id,
                    cookies,
                    profile: None,
                    avatar_path: None,
                    ytm_playlists: Vec::new(),
                    error: Some(sonata_runtime::i18n::fmt_no_ytm_login_in_browser(
                        lang, &label,
                    )),
                });
                return;
            }

            let ytm = YtMusicClient::new(http.clone(), cookies.clone()).with_language(lang_code);
            let (profile_res, playlists_res) =
                tokio::join!(ytm.fetch_account_profile(), ytm.fetch_library_playlists());

            let profile = profile_res.ok();
            let mut avatar_path = None;
            if let Some(url) = profile.as_ref().and_then(|p| p.avatar_url.as_ref()) {
                let _ = media::fetch_and_decode_art(&http, url, &paths, cache_limit).await;
                let path = media::art_cache_path_in(&paths, url);
                if tokio::fs::try_exists(&path).await.unwrap_or(false) {
                    avatar_path = Some(path);
                }
            }

            let _ = int_tx.send(InternalEvent::SignInFinished {
                req_id,
                browser_id,
                cookies,
                profile,
                avatar_path,
                ytm_playlists: playlists_res.unwrap_or_default(),
                error: None,
            });
        });
    }

    pub(super) fn clear_provider_catalog_state(&mut self) {
        self.ytm_playlists.clear();
        self.library_albums.clear();
        self.library_artists.clear();
        self.library_extras_loading = false;
        self.revisions.playlists = self.revisions.playlists.wrapping_add(1);

        self.history_tracks.clear();
        self.history_loading = false;
        self.revisions.history = self.revisions.history.wrapping_add(1);

        self.home_shelves.clear();
        self.home_chips.clear();
        self.active_home_chip = None;
        self.home_error = None;
        self.revisions.home = self.revisions.home.wrapping_add(1);

        self.explore_shelves.clear();
        self.mood_tiles.clear();
        self.revisions.explore = self.revisions.explore.wrapping_add(1);

        self.radio_shelves.clear();
        self.revisions.radio = self.revisions.radio.wrapping_add(1);

        self.clear_all_track_likes();
    }

    pub(super) async fn set_active_provider(
        &mut self,
        provider: sonata_core::providers::CatalogProvider,
    ) {
        match self
            .catalog
            .set_active_provider(provider, self.ytm_profile.clone())
            .await
        {
            Ok(state) => {
                let next_profile = state
                    .accounts
                    .iter()
                    .find(|a| a.provider == provider && a.signed_in)
                    .and_then(|a| a.profile.clone());
                self.provider_state = state;
                self.user_profile = next_profile;
                self.user_avatar_path = None;
                self.revisions.auth = self.revisions.auth.wrapping_add(1);
                self.clear_provider_catalog_state();
                self.status_line = format!("Active catalog: {}", provider.display_name());
                self.refresh_account();
            }
            Err(err) => {
                self.status_line = format!("Could not switch provider: {err}");
            }
        }
    }

    pub(super) async fn sign_out_provider(
        &mut self,
        provider: sonata_core::providers::CatalogProvider,
    ) {
        if provider == sonata_core::providers::CatalogProvider::YouTubeMusic {
            self.sign_out().await;
            return;
        }
        let state = self
            .catalog
            .sign_out_provider(provider, self.ytm_profile.clone())
            .await;
        let active = state.active_provider;
        let next_profile = state
            .accounts
            .iter()
            .find(|a| a.provider == active && a.signed_in)
            .and_then(|a| a.profile.clone());
        self.provider_state = state;
        self.user_profile = next_profile;
        self.user_avatar_path = None;
        self.tidal_device_auth = None;
        self.revisions.auth = self.revisions.auth.wrapping_add(1);
        self.clear_provider_catalog_state();
        self.status_line = format!("Signed out of {}", provider.display_name());
        self.refresh_account();
    }

    pub(super) fn sign_in_deezer_arl(&mut self, raw_arl: String) {
        self.auth_req_id = self.auth_req_id.wrapping_add(1);
        let req_id = self.auth_req_id;
        self.signing_in = true;
        self.sign_in_error = None;
        self.revisions.auth = self.revisions.auth.wrapping_add(1);
        self.status_line = "Signing in to Deezer...".to_string();
        let catalog = std::sync::Arc::clone(&self.catalog);
        let http = self.http.clone();
        let paths = self.paths.clone();
        let cache_limit = self.config.cache_limit_bytes();
        let int_tx = self.int_tx.clone();
        tokio::spawn(async move {
            match catalog.sign_in_deezer_arl(&raw_arl).await {
                Ok(profile) => {
                    let mut avatar_path = None;
                    if let Some(url) = profile.avatar_url.as_ref() {
                        let _ = media::fetch_and_decode_art(&http, url, &paths, cache_limit).await;
                        let path = media::art_cache_path_in(&paths, url);
                        if tokio::fs::try_exists(&path).await.unwrap_or(false) {
                            avatar_path = Some(path);
                        }
                    }
                    let playlists = catalog.fetch_library_playlists().await.unwrap_or_default();
                    let _ = int_tx.send(InternalEvent::ProviderAuthFinished {
                        req_id,
                        provider: sonata_core::providers::CatalogProvider::Deezer,
                        profile: Some(profile),
                        avatar_path,
                        playlists,
                        error: None,
                    });
                }
                Err(err) => {
                    let _ = int_tx.send(InternalEvent::ProviderAuthFinished {
                        req_id,
                        provider: sonata_core::providers::CatalogProvider::Deezer,
                        profile: None,
                        avatar_path: None,
                        playlists: Vec::new(),
                        error: Some(err.to_string()),
                    });
                }
            }
        });
    }

    pub(super) fn sign_in_qobuz_credentials(
        &mut self,
        email_or_username: String,
        password: String,
    ) {
        self.auth_req_id = self.auth_req_id.wrapping_add(1);
        let req_id = self.auth_req_id;
        self.signing_in = true;
        self.sign_in_error = None;
        self.revisions.auth = self.revisions.auth.wrapping_add(1);
        self.status_line = "Signing in to Qobuz...".to_string();
        let catalog = std::sync::Arc::clone(&self.catalog);
        let http = self.http.clone();
        let paths = self.paths.clone();
        let cache_limit = self.config.cache_limit_bytes();
        let int_tx = self.int_tx.clone();
        tokio::spawn(async move {
            match catalog
                .sign_in_qobuz_credentials(&email_or_username, &password)
                .await
            {
                Ok(profile) => {
                    let mut avatar_path = None;
                    if let Some(url) = profile.avatar_url.as_ref() {
                        let _ = media::fetch_and_decode_art(&http, url, &paths, cache_limit).await;
                        let path = media::art_cache_path_in(&paths, url);
                        if tokio::fs::try_exists(&path).await.unwrap_or(false) {
                            avatar_path = Some(path);
                        }
                    }
                    let playlists = catalog.fetch_library_playlists().await.unwrap_or_default();
                    let _ = int_tx.send(InternalEvent::ProviderAuthFinished {
                        req_id,
                        provider: sonata_core::providers::CatalogProvider::Qobuz,
                        profile: Some(profile),
                        avatar_path,
                        playlists,
                        error: None,
                    });
                }
                Err(err) => {
                    let _ = int_tx.send(InternalEvent::ProviderAuthFinished {
                        req_id,
                        provider: sonata_core::providers::CatalogProvider::Qobuz,
                        profile: None,
                        avatar_path: None,
                        playlists: Vec::new(),
                        error: Some(err.to_string()),
                    });
                }
            }
        });
    }

    pub(super) fn sign_in_qobuz_token(&mut self, token: String) {
        self.auth_req_id = self.auth_req_id.wrapping_add(1);
        let req_id = self.auth_req_id;
        self.signing_in = true;
        self.sign_in_error = None;
        self.revisions.auth = self.revisions.auth.wrapping_add(1);
        self.status_line = "Signing in to Qobuz...".to_string();
        let catalog = std::sync::Arc::clone(&self.catalog);
        let http = self.http.clone();
        let paths = self.paths.clone();
        let cache_limit = self.config.cache_limit_bytes();
        let int_tx = self.int_tx.clone();
        tokio::spawn(async move {
            match catalog.sign_in_qobuz_token(&token).await {
                Ok(profile) => {
                    let mut avatar_path = None;
                    if let Some(url) = profile.avatar_url.as_ref() {
                        let _ = media::fetch_and_decode_art(&http, url, &paths, cache_limit).await;
                        let path = media::art_cache_path_in(&paths, url);
                        if tokio::fs::try_exists(&path).await.unwrap_or(false) {
                            avatar_path = Some(path);
                        }
                    }
                    let playlists = catalog.fetch_library_playlists().await.unwrap_or_default();
                    let _ = int_tx.send(InternalEvent::ProviderAuthFinished {
                        req_id,
                        provider: sonata_core::providers::CatalogProvider::Qobuz,
                        profile: Some(profile),
                        avatar_path,
                        playlists,
                        error: None,
                    });
                }
                Err(err) => {
                    let _ = int_tx.send(InternalEvent::ProviderAuthFinished {
                        req_id,
                        provider: sonata_core::providers::CatalogProvider::Qobuz,
                        profile: None,
                        avatar_path: None,
                        playlists: Vec::new(),
                        error: Some(err.to_string()),
                    });
                }
            }
        });
    }

    pub(super) fn start_tidal_device_auth(&mut self) {
        self.signing_in = true;
        self.sign_in_error = None;
        self.revisions.auth = self.revisions.auth.wrapping_add(1);
        self.status_line = "Requesting Tidal login code...".to_string();
        let catalog = std::sync::Arc::clone(&self.catalog);
        let int_tx = self.int_tx.clone();
        tokio::spawn(async move {
            let res = catalog
                .start_tidal_device_auth()
                .await
                .map_err(|err| err.to_string());
            let _ = int_tx.send(InternalEvent::TidalDeviceAuthStarted(res));
        });
    }

    pub(super) fn poll_tidal_device_auth(&mut self, device_code: String) {
        let catalog = std::sync::Arc::clone(&self.catalog);
        let int_tx = self.int_tx.clone();
        tokio::spawn(async move {
            let result = catalog
                .poll_tidal_device_auth(&device_code)
                .await
                .map_err(|err| err.to_string());
            let _ = int_tx.send(InternalEvent::TidalDeviceAuthPolled {
                device_code,
                result,
            });
        });
    }

    pub(super) fn select_lyrics_provider(&mut self, provider_id: &str) {
        let Some(found) = self
            .lyrics_providers
            .iter()
            .find(|p| p.provider_id.eq_ignore_ascii_case(provider_id))
            .cloned()
        else {
            return;
        };
        self.active_lyrics_provider_id = Some(found.provider_id.clone());
        self.lyrics = sonata_runtime::player::lyrics_provider_result_to_state(&found);
        self.translated_lyrics = None;
        self.romanized_lyrics = None;
        self.revisions.lyrics = self.revisions.lyrics.wrapping_add(1);
        self.refresh_lyrics_transforms();
    }

    pub(super) fn set_lyrics_provider_order(&mut self, order: Vec<String>) {
        self.config.lyrics_provider_order =
            sonata_runtime::config::sanitize_lyrics_provider_order(order);
        self.revisions.config = self.revisions.config.wrapping_add(1);
        self.save_config_async();
        if !self.lyrics_providers.is_empty() {
            let reordered = sonata_runtime::player::order_lyrics_provider_results(
                std::mem::take(&mut self.lyrics_providers),
                &self.config.lyrics_provider_order,
            );
            if let Some(top) = reordered.first() {
                self.active_lyrics_provider_id = Some(top.provider_id.clone());
                self.lyrics = sonata_runtime::player::lyrics_provider_result_to_state(top);
                self.translated_lyrics = None;
                self.romanized_lyrics = None;
            }
            self.lyrics_providers = reordered;
            self.revisions.lyrics = self.revisions.lyrics.wrapping_add(1);
            self.refresh_lyrics_transforms();
        }
    }

    pub(super) fn toggle_follow_artist(&mut self, channel_id: String, subscribe: bool) {
        let lang = self.config.language;
        let s = sonata_runtime::i18n::strings(lang);
        if self.config.personal_only_mode {
            self.status_line = s.personal_only_short.to_string();
            return;
        }
        if !self.catalog.is_active_signed_in() {
            self.status_line = format!(
                "Sign in to {} first",
                self.catalog.active_provider().display_name()
            );
            return;
        }
        if let Some(artist) = self.artist_page.as_mut() {
            if artist.channel_id.as_deref() == Some(channel_id.as_str()) || artist.id == channel_id
            {
                artist.is_subscribed = subscribe;
                self.revisions.detail = self.revisions.detail.wrapping_add(1);
            }
        }
        let catalog = std::sync::Arc::clone(&self.catalog);
        let int_tx = self.int_tx.clone();
        tokio::spawn(async move {
            let error = catalog
                .set_artist_subscription(&channel_id, subscribe)
                .await
                .err()
                .map(|err| err.to_string());
            let _ = int_tx.send(InternalEvent::ArtistFollowUpdated {
                channel_id,
                subscribed: subscribe,
                error,
            });
        });
    }

    pub(super) fn refresh_account(&mut self) {
        let active = self.catalog.active_provider();
        if active == sonata_core::providers::CatalogProvider::YouTubeMusic
            && !self.ytm.is_authenticated()
        {
            if let Some(browser_id) = self.signed_in_browser.clone() {
                self.start_sign_in(browser_id);
                return;
            }
        }
        let req_id = self.auth_req_id;
        let catalog = std::sync::Arc::clone(&self.catalog);
        let http = self.http.clone();
        let paths = self.paths.clone();
        let cache_limit = self.config.cache_limit_bytes();
        let int_tx = self.int_tx.clone();
        if let Some(db) = self.cache_db.clone() {
            tokio::task::spawn_blocking(move || {
                db.invalidate_playlist(None);
            });
        }
        self.status_line = format!("Refreshing {} library...", active.display_name());

        tokio::spawn(async move {
            if active == sonata_core::providers::CatalogProvider::YouTubeMusic {
                catalog.ytm().invalidate_cache(None).await;
            }
            let (profile_res, playlists_res) = tokio::join!(
                catalog.fetch_account_profile(),
                catalog.fetch_library_playlists()
            );
            let profile = profile_res.ok().flatten();
            let mut avatar_path = None;
            if let Some(url) = profile.as_ref().and_then(|p| p.avatar_url.as_ref()) {
                let _ = media::fetch_and_decode_art(&http, url, &paths, cache_limit).await;
                let path = media::art_cache_path_in(&paths, url);
                if tokio::fs::try_exists(&path).await.unwrap_or(false) {
                    avatar_path = Some(path);
                }
            }
            let _ = int_tx.send(InternalEvent::AccountRefreshed {
                req_id,
                profile,
                avatar_path,
                ytm_playlists: playlists_res.unwrap_or_default(),
            });
        });
        self.load_home_feed();
        self.load_explore();
        self.load_radio_mixes();
        self.load_library_extras();
        self.load_listening_history();
    }

    pub(super) async fn sign_out(&mut self) {
        self.auth_req_id = self.auth_req_id.wrapping_add(1);
        self.signing_in = false;
        self.config.desktop_ytm_browser = None;
        self.revisions.config = self.revisions.config.wrapping_add(1);
        self.save_config_async();
        self.cookies = ExtractedCookies::default();
        self.ytm = YtMusicClient::new(self.http.clone(), self.cookies.clone())
            .with_language(self.config.language.code());
        self.catalog.set_ytm(self.ytm.clone());
        let prev_ext = self.resolver.extension_manager();
        self.resolver = LinuxStreamResolver::with_profile(
            self.http.clone(),
            self.ytm.clone(),
            self.cookies.clone(),
            self.cache_db.clone(),
            super::linux_core_paths(),
            super::linux_resolver_profile(&self.config),
        )
        .with_catalog_session(std::sync::Arc::clone(&self.catalog));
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
            .send(sonata_runtime::player::SessionCommand::UpdateStreamSource(
                std::sync::Arc::new(self.resolver.clone()),
            ))
            .await;
        self.signed_in_browser = None;
        self.ytm_profile = None;
        self.sign_in_error = None;
        self.provider_state = self
            .catalog
            .sign_out_provider(sonata_core::providers::CatalogProvider::YouTubeMusic, None)
            .await;
        let fallback_active = self.provider_state.active_provider;
        self.user_profile = self
            .provider_state
            .accounts
            .iter()
            .find(|a| a.provider == fallback_active && a.signed_in)
            .and_then(|a| a.profile.clone());
        self.user_avatar_path = None;
        self.revisions.auth = self.revisions.auth.wrapping_add(1);

        self.ytm_playlists.clear();
        self.library_albums.clear();
        self.library_artists.clear();
        self.library_extras_loading = false;
        self.revisions.playlists = self.revisions.playlists.wrapping_add(1);

        self.history_tracks.clear();
        self.history_loading = false;
        self.last_played_tracks.clear();
        self.revisions.history = self.revisions.history.wrapping_add(1);

        self.home_shelves.clear();
        self.home_chips.clear();
        self.active_home_chip = None;
        self.home_error = None;
        self.revisions.home = self.revisions.home.wrapping_add(1);

        self.explore_shelves.clear();
        self.mood_tiles.clear();
        self.revisions.explore = self.revisions.explore.wrapping_add(1);

        self.radio_shelves.clear();
        self.revisions.radio = self.revisions.radio.wrapping_add(1);

        self.clear_all_track_likes();
        let cookie_jar = self.paths.yt_cookies_path();
        let _ = tokio::task::spawn_blocking(move || match std::fs::remove_file(cookie_jar) {
            Ok(()) => Ok(()),
            Err(err) if err.kind() == std::io::ErrorKind::NotFound => Ok(()),
            Err(err) => Err(err),
        })
        .await;
        if let Some(db) = self.cache_db.clone() {
            let _ = tokio::task::spawn_blocking(move || {
                db.put_library("ytm", &[]);
                db.invalidate_playlist(Some("YTM:VLLM"));
            })
            .await;
        }
        if matches!(self.active_nav, NavTarget::Playlist(_)) {
            self.active_nav = if self.config.personal_only_mode {
                NavTarget::Library
            } else {
                NavTarget::Home
            };
            self.playlist_id = None;
            self.playlist_heading.clear();
            self.playlist_subtitle.clear();
            self.playlist_cover_url = None;
            self.playlist_editable = false;
            self.playlist_tracks.clear();
            self.playlist_loading = false;
            self.revisions.detail = self.revisions.detail.wrapping_add(1);
        }
        self.status_line = sonata_runtime::i18n::fmt_signed_out_provider(
            self.config.language,
            self.catalog.active_provider().display_name(),
        );
        self.load_home_feed();
        self.load_explore();
        self.load_radio_mixes();
    }

    pub(super) fn load_radio_mixes(&mut self) {
        if self.config.personal_only_mode {
            self.radio_loading = false;
            self.revisions.radio = self.revisions.radio.wrapping_add(1);
            return;
        }
        self.radio_req_id = self.radio_req_id.wrapping_add(1);
        let req_id = self.radio_req_id;
        self.radio_loading = true;
        self.revisions.radio = self.revisions.radio.wrapping_add(1);
        let catalog = std::sync::Arc::clone(&self.catalog);
        let int_tx = self.int_tx.clone();
        tokio::spawn(async move {
            let shelves = catalog.fetch_radio_mixes().await.unwrap_or_default();
            let _ = int_tx.send(InternalEvent::RadioLoaded { req_id, shelves });
        });
    }

    pub(super) fn load_listening_history(&mut self) {
        if self.config.personal_only_mode || !self.catalog.is_active_signed_in() {
            self.history_loading = false;
            self.revisions.history = self.revisions.history.wrapping_add(1);
            return;
        }
        let req_id = self.auth_req_id;
        self.history_loading = true;
        self.revisions.history = self.revisions.history.wrapping_add(1);
        let catalog = std::sync::Arc::clone(&self.catalog);
        let int_tx = self.int_tx.clone();
        tokio::spawn(async move {
            let tracks = catalog.fetch_listening_history().await.unwrap_or_default();
            let _ = int_tx.send(InternalEvent::HistoryLoaded { req_id, tracks });
        });
    }

    pub(super) fn load_explore(&mut self) {
        if self.config.personal_only_mode {
            self.explore_loading = false;
            self.revisions.explore = self.revisions.explore.wrapping_add(1);
            return;
        }
        self.explore_req_id = self.explore_req_id.wrapping_add(1);
        let req_id = self.explore_req_id;
        self.explore_loading = true;
        self.revisions.explore = self.revisions.explore.wrapping_add(1);
        let catalog = std::sync::Arc::clone(&self.catalog);
        let int_tx = self.int_tx.clone();
        tokio::spawn(async move {
            if let Ok(feed) = catalog.fetch_explore_feed().await {
                let _ = int_tx.send(InternalEvent::ExploreLoaded {
                    req_id,
                    shelves: feed.shelves,
                    mood_tiles: feed.moods,
                });
            } else {
                let _ = int_tx.send(InternalEvent::ExploreLoaded {
                    req_id,
                    shelves: Vec::new(),
                    mood_tiles: Vec::new(),
                });
            }
        });
    }

    pub(super) fn open_mood_category(&mut self, title: String, browse_id: String, params: String) {
        let lang = self.config.language;
        let s = sonata_runtime::i18n::strings(lang);
        if self.config.personal_only_mode {
            self.status_line = s.personal_only_short.to_string();
            return;
        }
        self.mood_req_id = self.mood_req_id.wrapping_add(1);
        let req_id = self.mood_req_id;
        self.active_nav = NavTarget::MoodCategory {
            title: title.clone(),
            browse_id: browse_id.clone(),
            params: params.clone(),
        };
        self.mood_page_title = title.clone();
        self.mood_page_shelves.clear();
        self.mood_page_loading = true;
        self.revisions.explore = self.revisions.explore.wrapping_add(1);
        self.status_line = sonata_runtime::i18n::fmt_loading_item(lang, &title);
        let catalog = std::sync::Arc::clone(&self.catalog);
        let int_tx = self.int_tx.clone();
        tokio::spawn(async move {
            let mut shelves = if browse_id.is_empty() {
                Vec::new()
            } else {
                catalog
                    .fetch_mood_category(&browse_id, &params)
                    .await
                    .unwrap_or_default()
            };
            if shelves.is_empty() && !params.is_empty() {
                if let Ok((_, chip_shelves)) = catalog.fetch_home_with_chips(Some(&params)).await {
                    shelves = chip_shelves;
                }
            }
            if shelves.is_empty()
                && !title.trim().is_empty()
                && catalog.is_provider_active(sonata_core::providers::CatalogProvider::YouTubeMusic)
            {
                if let Ok(rich) = catalog.ytm().search_rich(&title).await {
                    let s = sonata_runtime::i18n::strings(lang);
                    if !rich.playlists.is_empty() {
                        shelves.push(HomeShelf {
                            title: s.playlists.to_string(),
                            tracks: Vec::new(),
                            cards: rich.playlists,
                        });
                    }
                    if !rich.songs.is_empty() {
                        shelves.push(HomeShelf {
                            title: s.songs.to_string(),
                            tracks: rich.songs,
                            cards: Vec::new(),
                        });
                    }
                }
            }
            let _ = int_tx.send(InternalEvent::MoodCategoryLoaded {
                req_id,
                title,
                shelves,
            });
        });
    }

    pub(super) fn open_mood_by_title(&mut self, title: String) {
        let needle = title.trim().to_lowercase();
        if let Some(tile) = self
            .mood_tiles
            .iter()
            .find(|t| {
                t.title.trim().to_lowercase() == needle
                    || sonata_runtime::i18n::localize_mood_title(self.config.language, &t.title)
                        .trim()
                        .to_lowercase()
                        == needle
            })
            .cloned()
        {
            let display =
                sonata_runtime::i18n::localize_mood_title(self.config.language, &tile.title)
                    .into_owned();
            self.open_mood_category(display, tile.browse_id, tile.params);
            return;
        }
        if let Some(chip) = self
            .home_chips
            .iter()
            .find(|c| {
                c.label.trim().to_lowercase() == needle
                    || sonata_runtime::i18n::localize_mood_title(self.config.language, &c.label)
                        .trim()
                        .to_lowercase()
                        == needle
            })
            .cloned()
        {
            self.active_nav = NavTarget::Home;
            self.load_home_with_chip(Some(chip));
            return;
        }
        self.open_mood_category(title, String::new(), String::new());
    }

    pub(super) fn load_library_extras(&mut self) {
        if self.config.personal_only_mode || !self.catalog.is_active_signed_in() {
            self.library_extras_loading = false;
            self.revisions.playlists = self.revisions.playlists.wrapping_add(1);
            return;
        }
        let req_id = self.auth_req_id;
        self.library_extras_loading = true;
        self.revisions.playlists = self.revisions.playlists.wrapping_add(1);
        let catalog = std::sync::Arc::clone(&self.catalog);
        let int_tx = self.int_tx.clone();
        tokio::spawn(async move {
            let (albums_res, artists_res) = tokio::join!(
                catalog.fetch_saved_albums(),
                catalog.fetch_followed_artists()
            );
            let _ = int_tx.send(InternalEvent::LibraryExtrasLoaded {
                req_id,
                albums: albums_res.unwrap_or_default(),
                artists: artists_res.unwrap_or_default(),
            });
        });
    }

    pub(super) fn record_played_track(&mut self, track: Track) {
        self.last_played_tracks.retain(|t| t.id != track.id);
        self.last_played_tracks.insert(0, track);
        self.last_played_tracks.truncate(50);
        self.revisions.history = self.revisions.history.wrapping_add(1);
    }

    pub(super) fn load_home_feed(&mut self) {
        self.load_home_with_chip(None);
    }

    pub(super) fn load_home_with_chip(&mut self, chip: Option<MoodChip>) {
        if self.config.personal_only_mode {
            self.home_loading = false;
            self.home_error = None;
            self.revisions.home = self.revisions.home.wrapping_add(1);
            return;
        }
        self.home_req_id = self.home_req_id.wrapping_add(1);
        let req_id = self.home_req_id;
        self.home_loading = true;
        self.home_error = None;
        self.active_home_chip = chip.clone();
        self.revisions.home = self.revisions.home.wrapping_add(1);

        let catalog = std::sync::Arc::clone(&self.catalog);
        let int_tx = self.int_tx.clone();
        tokio::spawn(async move {
            let params_opt = chip.as_ref().map(|c| c.params.as_str());
            match catalog.fetch_home_with_chips(params_opt).await {
                Ok((chips, shelves)) => {
                    let _ = int_tx.send(InternalEvent::HomeLoaded {
                        req_id,
                        chips,
                        chip_selected: chip,
                        shelves,
                        error: None,
                    });
                }
                Err(e) => {
                    let _ = int_tx.send(InternalEvent::HomeLoaded {
                        req_id,
                        chips: Vec::new(),
                        chip_selected: chip,
                        shelves: Vec::new(),
                        error: Some(e.to_string()),
                    });
                }
            }
        });
    }

    pub(super) fn open_artist(&mut self, browse_id: String) {
        self.artist_req_id = self.artist_req_id.wrapping_add(1);
        let req_id = self.artist_req_id;
        self.active_nav = NavTarget::Artist(browse_id.clone());
        self.artist_loading = true;
        self.artist_error = None;
        self.artist_page = None;
        self.artist_banner_url = None;
        self.revisions.detail = self.revisions.detail.wrapping_add(1);
        let s = sonata_runtime::i18n::strings(self.config.language);
        self.status_line = s.loading_artist_generic.to_string();

        if let Some(item_ref) = parse_server_item_id(&browse_id) {
            if let Some(profile) = self
                .server_profiles
                .iter()
                .find(|p| p.id == item_ref.server_id)
                .cloned()
            {
                let client = self.server_client.clone();
                let int_tx = self.int_tx.clone();
                let paths = self.paths.clone();
                let cache_limit = self.config.cache_limit_bytes();
                let fallback_name = self
                    .server_artists
                    .iter()
                    .find(|a| a.id == browse_id)
                    .map(|a| (a.title.clone(), a.thumbnail_url.clone()));
                tokio::spawn(async move {
                    match client
                        .list_albums(&profile, None, Some(&item_ref.item_id))
                        .await
                    {
                        Ok(albums) => {
                            let (name, thumb) = fallback_name.unwrap_or_else(|| {
                                (
                                    albums
                                        .first()
                                        .map(|a| a.subtitle.clone())
                                        .filter(|s| !s.is_empty())
                                        .unwrap_or_else(|| profile.name.clone()),
                                    albums.first().and_then(|a| a.thumbnail_url.clone()),
                                )
                            });
                            let mut page = ArtistPage {
                                id: browse_id,
                                channel_id: None,
                                is_subscribed: false,
                                name,
                                subtitle: profile.kind.display_name().to_string(),
                                description: None,
                                subscribers: None,
                                monthly_listeners: None,
                                thumbnail_url: thumb,
                                shuffle_playlist_id: None,
                                radio_playlist_id: None,
                                latest_release: albums.first().cloned(),
                                popular_tracks: Vec::new(),
                                releases: albums,
                                related_artists: Vec::new(),
                            };
                            let mut art_urls = Vec::new();
                            collect_artist_thumbs(&page, &mut art_urls);
                            let map = proxy_self_hosted_art_map(
                                &client,
                                &profile,
                                art_urls,
                                &paths,
                                cache_limit,
                            )
                            .await;
                            rewrite_artist_thumbs(&mut page, &map, &profile);
                            let _ = int_tx.send(InternalEvent::ArtistLoaded {
                                req_id,
                                artist: Some(page),
                                banner_url: None,
                                error: None,
                            });
                        }
                        Err(err) => {
                            let _ = int_tx.send(InternalEvent::ArtistLoaded {
                                req_id,
                                artist: None,
                                banner_url: None,
                                error: Some(err.to_string()),
                            });
                        }
                    }
                });
                return;
            }
        }

        let fallback_thumb = self
            .library_artists
            .iter()
            .find(|a| a.id == browse_id)
            .and_then(|a| a.thumbnail_url.clone())
            .map(|u| media::upscale_artwork_url(&u));

        let catalog = std::sync::Arc::clone(&self.catalog);
        let int_tx = self.int_tx.clone();
        tokio::spawn(async move {
            let is_native_non_ytm = sonata_core::providers::is_tidal_id(&browse_id)
                || sonata_core::providers::is_qobuz_id(&browse_id)
                || sonata_core::providers::is_deezer_id(&browse_id);
            let artist_res = catalog.fetch_artist_page(&browse_id).await;
            let mut banner_url = if is_native_non_ytm {
                None
            } else {
                catalog.ytm().fetch_artist_banner(&browse_id).await
            };
            match artist_res {
                Ok(mut artist) => {
                    if artist.thumbnail_url.is_none() {
                        artist.thumbnail_url = fallback_thumb.clone();
                    }
                    if !is_native_non_ytm && banner_url.is_none() && !artist.name.trim().is_empty()
                    {
                        if let Ok(Some(uc_id)) =
                            catalog.ytm().resolve_artist_browse_id(&artist.name).await
                        {
                            banner_url = catalog.ytm().fetch_artist_banner(&uc_id).await;
                        }
                    }
                    if artist.thumbnail_url.is_none() {
                        artist.thumbnail_url = banner_url.clone();
                    }
                    let _ = int_tx.send(InternalEvent::ArtistLoaded {
                        req_id,
                        artist: Some(artist),
                        banner_url,
                        error: None,
                    });
                }
                Err(error) => {
                    let _ = int_tx.send(InternalEvent::ArtistLoaded {
                        req_id,
                        artist: None,
                        banner_url: None,
                        error: Some(error.to_string()),
                    });
                }
            }
        });
    }

    pub(super) fn open_artist_by_name(&mut self, name: String) {
        let raw = name.trim();
        if raw.is_empty() {
            return;
        }
        if raw.starts_with("UC") && !raw.contains(' ') {
            self.open_artist(raw.to_string());
            return;
        }
        // Extract primary artist name (avoid passing "Artist A, Artist B" or play-count noise).
        let clean = extract_primary_artist_name(raw);
        let lang = self.config.language;
        let s = sonata_runtime::i18n::strings(lang);
        if clean.is_empty() || clean.eq_ignore_ascii_case("unknown artist") {
            self.status_line = s.artist_info_unavailable.to_string();
            return;
        }
        self.artist_req_id = self.artist_req_id.wrapping_add(1);
        let req_id = self.artist_req_id;
        self.active_nav = NavTarget::Artist(format!("name:{clean}"));
        self.artist_loading = true;
        self.artist_error = None;
        self.artist_page = None;
        self.artist_banner_url = None;
        self.revisions.detail = self.revisions.detail.wrapping_add(1);
        self.status_line = sonata_runtime::i18n::fmt_loading_artist(lang, &clean);
        let catalog = std::sync::Arc::clone(&self.catalog);
        let int_tx = self.int_tx.clone();
        tokio::spawn(async move {
            let mut resolved = catalog.fetch_artist_by_name(&clean).await.ok();
            if resolved.is_none()
                && catalog.is_provider_active(sonata_core::providers::CatalogProvider::YouTubeMusic)
            {
                if let Ok(cat) = catalog.ytm().search_rich(&clean).await {
                    if let Some(first_artist) =
                        cat.artists.into_iter().find(|a| a.id.starts_with("UC"))
                    {
                        resolved = catalog.ytm().fetch_artist_page(&first_artist.id).await.ok();
                    }
                }
            }
            match resolved {
                Some(artist) => {
                    let banner_url = if catalog
                        .is_provider_active(sonata_core::providers::CatalogProvider::YouTubeMusic)
                    {
                        catalog.ytm().fetch_artist_banner(&artist.id).await
                    } else {
                        artist.thumbnail_url.clone()
                    };
                    let _ = int_tx.send(InternalEvent::ArtistLoaded {
                        req_id,
                        artist: Some(artist),
                        banner_url,
                        error: None,
                    });
                }
                None => {
                    let _ = int_tx.send(InternalEvent::ArtistLoaded {
                        req_id,
                        artist: None,
                        banner_url: None,
                        error: Some(sonata_runtime::i18n::fmt_artist_not_found(lang, &clean)),
                    });
                }
            }
        });
    }

    pub(super) async fn open_album(
        &mut self,
        album_id: Option<String>,
        title: String,
        artist: String,
        thumbnail_url: Option<String>,
    ) {
        let lang = self.config.language;
        let s = sonata_runtime::i18n::strings(lang);
        if let Some(id) = album_id
            .as_deref()
            .map(str::trim)
            .filter(|id| id.starts_with("local-album:"))
        {
            if let Some(local_alb) = self.local_scan.albums.iter().find(|a| a.id == id) {
                self.album_req_id = self.album_req_id.wrapping_add(1);
                self.album_loading = false;
                self.album_error = None;
                self.album_detail = Some(local_alb.to_album_detail());
                self.revisions.detail = self.revisions.detail.wrapping_add(1);
                self.active_nav = NavTarget::Album(local_alb.id.clone());
                self.status_line = sonata_runtime::i18n::fmt_loaded_item(lang, &local_alb.name);
                return;
            }
        }
        if let Some(id) = album_id
            .as_deref()
            .map(str::trim)
            .filter(|id| parse_server_item_id(id).is_some())
            .map(str::to_string)
        {
            if let Some(item_ref) = parse_server_item_id(&id) {
                if let Some(profile) = self
                    .server_profiles
                    .iter()
                    .find(|p| p.id == item_ref.server_id)
                    .cloned()
                {
                    self.album_req_id = self.album_req_id.wrapping_add(1);
                    let req_id = self.album_req_id;
                    self.active_nav = NavTarget::Album(id.clone());
                    self.album_loading = true;
                    self.album_error = None;
                    self.album_detail = None;
                    self.revisions.detail = self.revisions.detail.wrapping_add(1);
                    let label = if title.trim().is_empty() {
                        s.album
                    } else {
                        title.trim()
                    };
                    self.status_line = sonata_runtime::i18n::fmt_loading_item(lang, label);
                    let client = self.server_client.clone();
                    let int_tx = self.int_tx.clone();
                    let paths = self.paths.clone();
                    let cache_limit = self.config.cache_limit_bytes();
                    tokio::spawn(async move {
                        match client.get_album(&profile, &id).await {
                            Ok(mut album) => {
                                let mut urls = Vec::new();
                                if let Some(u) = &album.cover_url {
                                    urls.push(u.clone());
                                }
                                for t in &album.tracks {
                                    if let Some(u) = &t.thumbnail_url {
                                        urls.push(u.clone());
                                    }
                                }
                                for c in &album.other_versions {
                                    if let Some(u) = &c.thumbnail_url {
                                        urls.push(u.clone());
                                    }
                                }
                                let map = proxy_self_hosted_art_map(
                                    &client,
                                    &profile,
                                    urls,
                                    &paths,
                                    cache_limit,
                                )
                                .await;
                                rewrite_album_thumbs(&mut album, &map, &profile);
                                let _ = int_tx.send(InternalEvent::AlbumDetailLoaded {
                                    req_id,
                                    album: Some(album),
                                    error: None,
                                });
                            }
                            Err(err) => {
                                let _ = int_tx.send(InternalEvent::AlbumDetailLoaded {
                                    req_id,
                                    album: None,
                                    error: Some(err.to_string()),
                                });
                            }
                        }
                    });
                    return;
                }
            }
        }

        if let Some(id) = album_id
            .as_deref()
            .map(str::trim)
            .filter(|id| {
                id.starts_with("MPRE")
                    || id.starts_with(sonata_core::providers::TIDAL_ALBUM_PREFIX)
                    || id.starts_with(sonata_core::providers::QOBUZ_ALBUM_PREFIX)
                    || id.starts_with(sonata_core::providers::DEEZER_ALBUM_PREFIX)
            })
            .map(str::to_string)
        {
            if self.config.personal_only_mode {
                self.status_line = s.personal_only_short.to_string();
                return;
            }
            self.album_req_id = self.album_req_id.wrapping_add(1);
            let req_id = self.album_req_id;
            self.active_nav = NavTarget::Album(id.clone());
            self.album_loading = true;
            self.album_error = None;
            self.album_detail = None;
            self.revisions.detail = self.revisions.detail.wrapping_add(1);
            let label = if title.trim().is_empty() {
                s.album
            } else {
                title.trim()
            };
            self.status_line = sonata_runtime::i18n::fmt_loading_item(lang, label);
            let catalog = std::sync::Arc::clone(&self.catalog);
            let int_tx = self.int_tx.clone();
            let fb_title = (!title.trim().is_empty()).then_some(title);
            let fb_artist = (!artist.trim().is_empty()).then_some(artist);
            let fb_cover = thumbnail_url;
            tokio::spawn(async move {
                match catalog
                    .fetch_album_detail(
                        &id,
                        fb_title.as_deref(),
                        fb_artist.as_deref(),
                        fb_cover.as_deref(),
                    )
                    .await
                {
                    Ok(album) => {
                        let _ = int_tx.send(InternalEvent::AlbumDetailLoaded {
                            req_id,
                            album: Some(album),
                            error: None,
                        });
                    }
                    Err(e) => {
                        let _ = int_tx.send(InternalEvent::AlbumDetailLoaded {
                            req_id,
                            album: None,
                            error: Some(e.to_string()),
                        });
                    }
                }
            });
            return;
        }

        if let Some(id) = album_id
            .map(|s| s.trim().to_string())
            .filter(|id| id.starts_with("OLAK") || id.starts_with("VL") || id.starts_with("PL"))
        {
            let heading = if title.trim().is_empty() {
                s.album.to_string()
            } else {
                title
            };
            self.open_collection(id, heading, artist, thumbnail_url, false, false)
                .await;
            return;
        }

        let clean_title = title.trim().to_string();
        if clean_title.is_empty() {
            if !artist.trim().is_empty() {
                self.open_artist_by_name(artist);
            }
            return;
        }

        if let Some(local_alb) = self.local_scan.albums.iter().find(|a| {
            a.name.eq_ignore_ascii_case(&clean_title)
                && (artist.trim().is_empty() || a.artist.eq_ignore_ascii_case(artist.trim()))
        }) {
            self.album_req_id = self.album_req_id.wrapping_add(1);
            self.album_loading = false;
            self.album_error = None;
            self.album_detail = Some(local_alb.to_album_detail());
            self.revisions.detail = self.revisions.detail.wrapping_add(1);
            self.active_nav = NavTarget::Album(local_alb.id.clone());
            self.status_line = sonata_runtime::i18n::fmt_loaded_item(lang, &local_alb.name);
            return;
        }
        if self.config.personal_only_mode {
            self.status_line = s.personal_only_short.to_string();
            return;
        }

        self.album_req_id = self.album_req_id.wrapping_add(1);
        let req_id = self.album_req_id;
        self.status_line = sonata_runtime::i18n::fmt_opening_album(lang, &clean_title);
        let catalog = std::sync::Arc::clone(&self.catalog);
        let int_tx = self.int_tx.clone();
        tokio::spawn(async move {
            match catalog.resolve_album_browse_id(&clean_title, &artist).await {
                Ok(Some(resolved_id)) => {
                    match catalog
                        .fetch_album_detail(&resolved_id, Some(&clean_title), Some(&artist), None)
                        .await
                    {
                        Ok(album) => {
                            let _ = int_tx.send(InternalEvent::AlbumDetailLoaded {
                                req_id,
                                album: Some(album),
                                error: None,
                            });
                        }
                        Err(e) => {
                            let _ = int_tx.send(InternalEvent::AlbumDetailLoaded {
                                req_id,
                                album: None,
                                error: Some(e.to_string()),
                            });
                        }
                    }
                }
                _ => {
                    let query = if artist.trim().is_empty() {
                        clean_title
                    } else {
                        format!("{clean_title} {artist}")
                    };
                    let _ = int_tx.send(InternalEvent::ArtistResolveFallback { req_id, query });
                }
            }
        });
    }

    pub(super) fn start_track_radio(&mut self, seed: Track) {
        let lang = self.config.language;
        let s = sonata_runtime::i18n::strings(lang);
        if self.config.personal_only_mode {
            self.status_line = s.personal_only_radio_disabled.to_string();
            return;
        }
        self.status_line = sonata_runtime::i18n::fmt_starting_artist_radio(lang, &seed.artist);
        self.active_queue_playlist_id = None;
        let catalog = std::sync::Arc::clone(&self.catalog);
        let int_tx = self.int_tx.clone();
        let label = sonata_runtime::i18n::fmt_artist_radio_label(lang, &seed.artist);
        let excludes: Vec<String> = self
            .last_played_tracks
            .iter()
            .take(25)
            .map(|t| t.id.clone())
            .collect();
        let mut preferred = vec![seed.artist.clone()];
        for artist in self.listener_preferred_artists() {
            if !preferred.iter().any(|a| a.eq_ignore_ascii_case(&artist)) {
                preferred.push(artist);
            }
            if preferred.len() >= 10 {
                break;
            }
        }
        tokio::spawn(async move {
            let mut radio = catalog
                .fetch_endless_radio_queue(
                    std::slice::from_ref(&seed.id),
                    None,
                    &excludes,
                    &preferred,
                )
                .await
                .unwrap_or_default();
            if radio.is_empty() {
                radio = catalog
                    .fetch_radio_queue(&seed.id)
                    .await
                    .unwrap_or_default();
            }
            if radio.is_empty() {
                let query = format!("{} {} mix", seed.artist, seed.title);
                radio = catalog.search_songs(&query).await.unwrap_or_default();
            }
            let mut combined = Vec::with_capacity(radio.len() + 1);
            let mut seen = std::collections::HashSet::new();
            seen.insert(seed.id.clone());
            combined.push(seed);
            for tr in radio {
                if seen.insert(tr.id.clone()) {
                    combined.push(tr);
                }
            }
            let _ = int_tx.send(InternalEvent::RadioQueueReady {
                tracks: combined,
                label,
            });
        });
    }

    pub(super) fn start_quick_radio(&mut self) {
        let s = sonata_runtime::i18n::strings(self.config.language);
        if self.config.personal_only_mode {
            self.status_line = s.personal_only_radio_disabled.to_string();
            return;
        }
        if let Some(cur) = self.playback.current_track().cloned() {
            self.start_track_radio(cur);
            return;
        }
        if let Some(recent) = self.last_played_tracks.first().cloned() {
            self.start_track_radio(recent);
            return;
        }
        if let Some(first_track) = self
            .home_shelves
            .iter()
            .flat_map(|s| s.tracks.iter())
            .next()
            .cloned()
        {
            self.start_track_radio(first_track);
            return;
        }
        let catalog = std::sync::Arc::clone(&self.catalog);
        let int_tx = self.int_tx.clone();
        let label = s.quick_radio.to_string();
        self.status_line = s.starting_quick_radio.to_string();
        tokio::spawn(async move {
            let tracks = catalog
                .search_songs("top hits radio mix")
                .await
                .unwrap_or_default();
            let _ = int_tx.send(InternalEvent::RadioQueueReady { tracks, label });
        });
    }

    pub(super) async fn open_collection(
        &mut self,
        id: String,
        title: String,
        subtitle: String,
        thumbnail_url: Option<String>,
        editable: bool,
        force_refresh: bool,
    ) {
        let norm_id = crate::settings::normalize_collection_id(&id);
        let matched_ytm = self
            .ytm_playlists
            .iter()
            .find(|p| crate::settings::normalize_collection_id(&p.id) == norm_id);
        let title = if title.trim().is_empty() {
            matched_ytm.map(|p| p.name.clone()).unwrap_or(title)
        } else {
            title
        };
        let subtitle = if subtitle.trim().is_empty() && matched_ytm.is_some() {
            let s = sonata_runtime::i18n::strings(self.config.language);
            let matched_source = matched_ytm.map(|p| p.source);
            match matched_source {
                Some(ProviderSource::Deezer) => "Deezer".to_string(),
                Some(ProviderSource::Tidal) => "Tidal".to_string(),
                Some(ProviderSource::Qobuz) => "Qobuz".to_string(),
                Some(ProviderSource::Spotify) => "Spotify".to_string(),
                _ => {
                    if is_liked_songs_playlist_id(&id) {
                        s.ytm_liked_subtitle.to_string()
                    } else {
                        s.ytm_playlist_subtitle.to_string()
                    }
                }
            }
        } else {
            subtitle
        };
        let thumbnail_url =
            thumbnail_url.or_else(|| matched_ytm.and_then(|p| p.thumbnail_url.clone()));
        let is_owned_ytm =
            is_liked_songs_playlist_id(&id) || matched_ytm.is_some_and(|p| p.is_owned);

        self.active_nav = NavTarget::Playlist(id.clone());
        self.playlist_id = Some(id.clone());
        self.playlist_heading = title.clone();
        self.playlist_subtitle = subtitle;
        self.playlist_cover_url = thumbnail_url;
        self.playlist_editable = editable || is_owned_ytm;
        self.revisions.detail = self.revisions.detail.wrapping_add(1);

        self.playlist_req_id = self.playlist_req_id.wrapping_add(1);
        let req_id = self.playlist_req_id;

        if id == "SONATA:DOWNLOADS" {
            self.playlist_tracks = self
                .downloaded_tracks
                .iter()
                .map(|d| d.to_track())
                .collect();
            self.playlist_loading = false;
            return;
        }

        if id.starts_with(PERSONAL_PLAYLIST_ID_PREFIX) {
            if let Some(pl) = self.personal_playlists.iter().find(|p| p.id == id) {
                self.playlist_heading = pl.name.clone();
                self.playlist_cover_url = pl.tracks.iter().find_map(|t| t.thumbnail_url.clone());
                self.playlist_editable = true;
                self.playlist_tracks = pl.tracks.clone();
                self.playlist_loading = false;
            } else {
                self.playlist_tracks.clear();
                self.playlist_loading = false;
            }
            return;
        }

        if let Some(item_ref) = parse_server_item_id(&id) {
            if let Some(profile) = self
                .server_profiles
                .iter()
                .find(|p| p.id == item_ref.server_id)
                .cloned()
            {
                self.playlist_tracks.clear();
                self.playlist_loading = true;
                let client = self.server_client.clone();
                let int_tx = self.int_tx.clone();
                let lang = self.config.language;
                let paths = self.paths.clone();
                let cache_limit = self.config.cache_limit_bytes();
                tokio::spawn(async move {
                    match client.get_playlist_tracks(&profile, &id).await {
                        Ok(mut tracks) => {
                            let urls: Vec<String> = tracks
                                .iter()
                                .filter_map(|t| t.thumbnail_url.clone())
                                .collect();
                            let map = proxy_self_hosted_art_map(
                                &client,
                                &profile,
                                urls,
                                &paths,
                                cache_limit,
                            )
                            .await;
                            rewrite_tracks_thumbs(&mut tracks, &map);
                            let _ = int_tx.send(InternalEvent::CollectionLoaded {
                                req_id,
                                id,
                                heading: title,
                                tracks,
                                silent_replace: false,
                            });
                        }
                        Err(err) => {
                            let _ = int_tx.send(InternalEvent::CollectionLoaded {
                                req_id,
                                id,
                                heading: title,
                                tracks: Vec::new(),
                                silent_replace: false,
                            });
                            let s = sonata_runtime::i18n::strings(lang);
                            let _ = int_tx.send(InternalEvent::StatusMessage(format!(
                                "{}: {err}",
                                s.failed_load_server_tracks
                            )));
                        }
                    }
                });
                return;
            }
        }

        if self.config.personal_only_mode {
            self.playlist_tracks.clear();
            self.playlist_loading = false;
            let s = sonata_runtime::i18n::strings(self.config.language);
            self.status_line = s.personal_only_short.to_string();
            return;
        }

        let is_non_ytm_provider = sonata_core::providers::is_tidal_id(&id)
            || sonata_core::providers::is_qobuz_id(&id)
            || sonata_core::providers::is_deezer_id(&id);
        let cache_key = if is_non_ytm_provider {
            id.clone()
        } else {
            format!("YTM:{id}")
        };
        let mut had_cached = false;
        if !force_refresh {
            if let Some(db) = self.cache_db.clone() {
                let key_clone = cache_key.clone();
                if let Ok(Some((cached_name, cached_tracks, _fresh))) =
                    tokio::task::spawn_blocking(move || db.get_playlist(&key_clone)).await
                {
                    if self.playlist_req_id != req_id {
                        return;
                    }
                    had_cached = true;
                    if !cached_name.is_empty() {
                        self.playlist_heading = cached_name;
                    }
                    self.playlist_tracks = cached_tracks;
                    self.playlist_loading = false;
                }
            }
        }

        if !had_cached {
            self.playlist_tracks.clear();
            self.playlist_loading = true;
        }

        let catalog = std::sync::Arc::clone(&self.catalog);
        let cache_db = self.cache_db.clone();
        let int_tx = self.int_tx.clone();
        let lang = self.config.language;
        let silent_replace = had_cached && !force_refresh;

        tokio::spawn(async move {
            if force_refresh {
                if let Some(db) = cache_db.clone() {
                    let key_clone = cache_key.clone();
                    let _ = tokio::task::spawn_blocking(move || {
                        db.invalidate_playlist(Some(&key_clone));
                    })
                    .await;
                }
            }
            let mut all_tracks: Vec<Track> = Vec::new();
            let res = if is_non_ytm_provider {
                match catalog.fetch_collection_tracks(&id).await {
                    Ok(tracks) => {
                        all_tracks = tracks;
                        Ok(())
                    }
                    Err(err) => Err(err),
                }
            } else {
                let ytm = catalog.ytm();
                ytm.invalidate_cache(Some(&id)).await;
                ytm.fetch_playlist_tracks_progressive(&id, |batch, is_first| {
                    if batch.is_empty() {
                        return;
                    }
                    all_tracks.extend(batch.iter().cloned());
                    if !silent_replace {
                        if is_first {
                            let _ = int_tx.send(InternalEvent::CollectionLoaded {
                                req_id,
                                id: id.clone(),
                                heading: title.clone(),
                                tracks: batch,
                                silent_replace: false,
                            });
                        } else {
                            let _ = int_tx.send(InternalEvent::CollectionAppended {
                                req_id,
                                tracks: batch,
                            });
                        }
                    }
                })
                .await
            };

            match res {
                Ok(()) => {
                    if let Some(db) = cache_db {
                        let key_clone = cache_key;
                        let title_clone = title.clone();
                        let tracks_clone = all_tracks.clone();
                        let _ = tokio::task::spawn_blocking(move || {
                            db.put_playlist(&key_clone, &title_clone, &tracks_clone);
                        })
                        .await;
                    }
                    if is_liked_songs_playlist_id(&id) && !all_tracks.is_empty() {
                        let _ = int_tx.send(InternalEvent::LikedPlaylistFetched {
                            tracks: all_tracks.clone(),
                        });
                    }
                    let _ = int_tx.send(InternalEvent::CollectionLoaded {
                        req_id,
                        id,
                        heading: title,
                        tracks: all_tracks,
                        silent_replace,
                    });
                }
                Err(e) if !had_cached => {
                    let _ = int_tx.send(InternalEvent::CollectionLoaded {
                        req_id,
                        id,
                        heading: title,
                        tracks: Vec::new(),
                        silent_replace: false,
                    });
                    let s = sonata_runtime::i18n::strings(lang);
                    let _ = int_tx.send(InternalEvent::StatusMessage(format!(
                        "{}: {e}",
                        s.failed_load_tracks
                    )));
                }
                Err(_) => {}
            }
        });
    }

    pub(super) fn fetch_search_suggestions(&mut self, query: &str) {
        let q = query.trim().to_string();
        if q.is_empty() || self.config.personal_only_mode {
            if !self.search_suggestions.is_empty() {
                self.search_suggestions.clear();
                self.revisions.search = self.revisions.search.wrapping_add(1);
            }
            return;
        }
        if !self
            .catalog
            .is_provider_active(sonata_core::providers::CatalogProvider::YouTubeMusic)
        {
            if !self.search_suggestions.is_empty() {
                self.search_suggestions.clear();
                self.revisions.search = self.revisions.search.wrapping_add(1);
            }
            return;
        }
        self.suggest_req_id = self.suggest_req_id.wrapping_add(1);
        let req_id = self.suggest_req_id;
        let ytm = self.ytm.clone();
        let int_tx = self.int_tx.clone();
        tokio::spawn(async move {
            let suggestions = ytm.fetch_search_suggestions(&q).await;
            let _ = int_tx.send(InternalEvent::SearchSuggestionsLoaded {
                req_id,
                suggestions,
            });
        });
    }

    pub(super) fn execute_search(&mut self, query: &str) {
        let q = query.trim().to_string();
        if q.is_empty() {
            return;
        }
        self.active_nav = NavTarget::Search;
        self.search_query = q.clone();
        self.search_suggestions.clear();
        self.recent_searches
            .retain(|existing| !existing.eq_ignore_ascii_case(&q));
        self.recent_searches.insert(0, q.clone());
        self.recent_searches.truncate(10);
        self.search_results.clear();
        self.search_rich = Default::default();
        self.search_loading = true;
        self.revisions.search = self.revisions.search.wrapping_add(1);
        self.search_req_id = self.search_req_id.wrapping_add(1);
        let req_id = self.search_req_id;
        let personal_only = self.config.personal_only_mode;
        let jiosaavn_enabled = self.config.effective_jiosaavn_enabled();
        let provider_name = self.catalog.active_provider().display_name();
        self.status_line = if personal_only {
            sonata_runtime::i18n::fmt_searching_personal(self.config.language, &q)
        } else if jiosaavn_enabled {
            sonata_runtime::i18n::fmt_searching_provider_jiosaavn(
                self.config.language,
                provider_name,
                &q,
            )
        } else {
            sonata_runtime::i18n::fmt_searching_provider(self.config.language, provider_name, &q)
        };

        let catalog = std::sync::Arc::clone(&self.catalog);
        let http = self.http.clone();
        let server_client = self.server_client.clone();
        let needle = q.to_ascii_lowercase();
        let local_matches: Vec<Track> = if self.config.local_music_enabled {
            self.local_scan
                .tracks
                .iter()
                .filter(|t| {
                    t.title.to_ascii_lowercase().contains(&needle)
                        || t.artist.to_ascii_lowercase().contains(&needle)
                        || t.album.to_ascii_lowercase().contains(&needle)
                })
                .cloned()
                .collect()
        } else {
            Vec::new()
        };
        let enabled_servers: Vec<sonata_core::providers::servers::ServerProfile> = self
            .server_profiles
            .iter()
            .filter(|p| p.enabled)
            .cloned()
            .collect();
        let int_tx = self.int_tx.clone();
        let paths = self.paths.clone();
        let cache_limit = self.config.cache_limit_bytes();
        tokio::spawn(async move {
            let servers_fut = async {
                let mut set = tokio::task::JoinSet::new();
                for profile in &enabled_servers {
                    let client = server_client.clone();
                    let profile = profile.clone();
                    let q = q.clone();
                    let paths = paths.clone();
                    set.spawn(async move {
                        let mut sr = client.search(&profile, &q, 20).await.ok()?;
                        let mut urls: Vec<String> = sr
                            .tracks
                            .iter()
                            .filter_map(|t| t.thumbnail_url.clone())
                            .collect();
                        collect_cards_thumbs(&sr.albums, &mut urls);
                        collect_cards_thumbs(&sr.artists, &mut urls);
                        for p in &sr.playlists {
                            if let Some(ref u) = p.thumbnail_url {
                                urls.push(u.clone());
                            }
                        }
                        let map =
                            proxy_self_hosted_art_map(&client, &profile, urls, &paths, cache_limit)
                                .await;
                        rewrite_tracks_thumbs(&mut sr.tracks, &map);
                        rewrite_cards_thumbs(&mut sr.albums, &map, &profile);
                        rewrite_cards_thumbs(&mut sr.artists, &map, &profile);
                        rewrite_cards_thumbs(&mut sr.playlists, &map, &profile);
                        Some(sr)
                    });
                }
                let mut out = Vec::new();
                while let Some(res) = set.join_next().await {
                    if let Ok(item) = res {
                        out.push(item);
                    }
                }
                out
            };

            if personal_only {
                let server_results = servers_fut.await;
                let mut tracks = local_matches;
                let mut rich = crate::backend::RichSearchResult::default();
                for sr in server_results.into_iter().flatten() {
                    tracks.extend(sr.tracks);
                    rich.albums.extend(sr.albums);
                    rich.artists.extend(sr.artists);
                    rich.playlists.extend(sr.playlists);
                }
                rich.songs = tracks.clone();
                let _ = int_tx.send(InternalEvent::SearchLoaded {
                    req_id,
                    tracks,
                    rich,
                    error: None,
                });
                return;
            }

            let jio_fut = async {
                if jiosaavn_enabled {
                    sonata_core::providers::jiosaavn::search_tracks(&http, &q, 10).await
                } else {
                    Vec::new()
                }
            };
            let is_ytm =
                catalog.is_provider_active(sonata_core::providers::CatalogProvider::YouTubeMusic);
            let rich_fut = async {
                if is_ytm {
                    catalog.ytm().search_rich(&q).await
                } else {
                    Ok(crate::backend::RichSearchResult::default())
                }
            };
            let (ytm_res, rich_res, jio_tracks, server_results) =
                tokio::join!(catalog.search_songs(&q), rich_fut, jio_fut, servers_fut);
            let mut rich = rich_res.unwrap_or_default();
            let mut server_tracks = local_matches;
            for sr in server_results.into_iter().flatten() {
                server_tracks.extend(sr.tracks);
                rich.albums.extend(sr.albums);
                rich.artists.extend(sr.artists);
                rich.playlists.extend(sr.playlists);
            }
            match ytm_res {
                Ok(mut tracks) => {
                    tracks.extend(jio_tracks);
                    tracks.extend(server_tracks);
                    // Preserve Top Result / unfiltered ATV songs from `rich.songs`, then merge all
                    // hybrid/filtered YTM songs and secondary providers without dropping them.
                    for st in &tracks {
                        if !rich.songs.iter().any(|existing| existing.id == st.id) {
                            rich.songs.push(st.clone());
                        }
                    }
                    let _ = int_tx.send(InternalEvent::SearchLoaded {
                        req_id,
                        tracks,
                        rich,
                        error: None,
                    });
                }
                Err(e) => {
                    let mut fallback_tracks = jio_tracks;
                    fallback_tracks.extend(server_tracks);
                    if !fallback_tracks.is_empty() {
                        if rich.songs.is_empty() {
                            rich.songs = fallback_tracks.clone();
                        }
                        let _ = int_tx.send(InternalEvent::SearchLoaded {
                            req_id,
                            tracks: fallback_tracks,
                            rich,
                            error: None,
                        });
                    } else {
                        let _ = int_tx.send(InternalEvent::SearchLoaded {
                            req_id,
                            tracks: Vec::new(),
                            rich,
                            error: Some(e.to_string()),
                        });
                    }
                }
            }
        });
    }

    pub(super) fn toggle_save_album(&mut self) {
        let lang = self.config.language;
        let s = sonata_runtime::i18n::strings(lang);
        if self.config.personal_only_mode {
            self.status_line = s.personal_only_short.to_string();
            return;
        }
        if !self.catalog.is_active_signed_in() {
            self.status_line = format!(
                "Sign in to {} first",
                self.catalog.active_provider().display_name()
            );
            return;
        }
        let Some(ref mut album) = self.album_detail else {
            return;
        };
        let save_target_id = album
            .playlist_id
            .clone()
            .filter(|id| !id.trim().is_empty())
            .unwrap_or_else(|| album.id.clone());
        let album_id = album.id.clone();
        let target_save = !album.saved;
        album.saved = target_save;
        self.revisions.detail = self.revisions.detail.wrapping_add(1);
        let title = album.title.clone();
        let catalog = std::sync::Arc::clone(&self.catalog);
        let int_tx = self.int_tx.clone();
        tokio::spawn(async move {
            match catalog.set_album_saved(&save_target_id, target_save).await {
                Ok(()) => {
                    let msg = if target_save {
                        sonata_runtime::i18n::fmt_saved_to_library(lang, &title)
                    } else {
                        sonata_runtime::i18n::fmt_removed_from_library(lang, &title)
                    };
                    let _ = int_tx.send(InternalEvent::StatusMessage(msg));
                }
                Err(e) => {
                    let s = sonata_runtime::i18n::strings(lang);
                    let _ = int_tx.send(InternalEvent::AlbumSaveFailed {
                        album_id,
                        revert_saved: !target_save,
                        error: format!("{}: {e}", s.library_save_failed),
                    });
                }
            }
        });
    }

    pub(super) fn sync_hyprland_opacity(&mut self, opacity_override: Option<f32>) {
        let int_tx_addr = hyprland::is_hyprland();
        let current_addr = self.hyprland_window.clone();
        // Keep Hyprland compositor opacity at 1.0 when native Wayland blur/alpha paints the window directly,
        // or respect explicit Hyprland windowrule/opacity sync if requested.
        let opacity = opacity_override.unwrap_or(1.0).clamp(0.50, 1.00);
        tokio::spawn(async move {
            let addr = if int_tx_addr {
                tokio::task::spawn_blocking(|| {
                    hyprland::find_window_address_for_app("sonata-desktop")
                })
                .await
                .ok()
                .flatten()
                .or(current_addr)
            } else {
                current_addr
            };
            if let Some(addr) = addr {
                hyprland::set_window_opacity(&addr, opacity).await;
            }
        });
    }

    pub(super) fn toggle_like_track(&mut self, track: Track) {
        let target_liked = !self.liked_track_ids.contains(&track.id);
        self.set_track_like_status(track, target_liked);
    }

    pub(super) fn set_track_like_status(&mut self, track: Track, target_liked: bool) {
        let lang = self.config.language;
        let s = sonata_runtime::i18n::strings(lang);
        if self.config.personal_only_mode {
            self.status_line = s.personal_only_short.to_string();
            return;
        }
        if !self.catalog.is_active_signed_in() {
            self.status_line = format!(
                "Sign in to {} to like songs",
                self.catalog.active_provider().display_name()
            );
            return;
        }
        let vllm_restore = if !target_liked
            && self
                .playlist_id
                .as_deref()
                .is_some_and(is_liked_songs_playlist_id)
        {
            self.playlist_tracks
                .iter()
                .position(|t| t.id == track.id)
                .map(|idx| (idx, self.playlist_tracks[idx].clone()))
        } else {
            None
        };
        self.apply_track_like_state(&track.id, target_liked);

        let catalog = std::sync::Arc::clone(&self.catalog);
        let int_tx = self.int_tx.clone();
        let cache_db = self.cache_db.clone();
        let track_for_event = track.clone();
        let title = track.title.clone();
        let original_track_id = track.id.clone();
        tokio::spawn(async move {
            let vid = if !track.is_jiosaavn()
                && !track.is_self_hosted()
                && !track.is_local()
                && !track.is_extension()
            {
                Some(track.id)
            } else {
                let q = format!("{} {}", track.artist, track.title);
                catalog
                    .search_songs(&q)
                    .await
                    .ok()
                    .and_then(|v| v.into_iter().next())
                    .map(|t| t.id)
            };
            let Some(vid) = vid else {
                let s = sonata_runtime::i18n::strings(lang);
                let _ = int_tx.send(InternalEvent::LikeMutationFinished {
                    track: track_for_event,
                    track_id: original_track_id,
                    title,
                    target_liked,
                    vllm_restore,
                    error: Some(s.could_not_match_ytm.to_string()),
                });
                return;
            };
            let error = match catalog.set_like_status(&vid, target_liked).await {
                Ok(()) => {
                    if let Some(db) = cache_db {
                        let _ = tokio::task::spawn_blocking(move || {
                            db.invalidate_playlist(Some("YTM:VLLM"));
                        })
                        .await;
                    }
                    None
                }
                Err(e) => {
                    let s = sonata_runtime::i18n::strings(lang);
                    Some(format!("{}: {e}", s.like_update_failed))
                }
            };
            let _ = int_tx.send(InternalEvent::LikeMutationFinished {
                track: track_for_event,
                track_id: original_track_id,
                title,
                target_liked,
                vllm_restore,
                error,
            });
        });
    }
}
