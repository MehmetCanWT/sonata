//! UniFFI engine constructor, authentication/session lifecycle, and multi-provider browse methods.
//!
//! 1. **Lifecycle & Auth**: `new`, JS cipher solver wiring, cookie persistence, profile/playlists cache,
//!    language switching, and sign-out via `sonata_core::providers::catalog::CatalogSession`.
//! 2. **Discovery & Browse**: library playlists, home/explore/moods feeds, search, artist/album pages,
//!    radio/endless queues, explicit counterpart resolution, and listening history.

use crate::error::SonataAndroidError;
use crate::media_types::{
    AndroidAccountProfile, AndroidActiveProviderState, AndroidArtistPage, AndroidCatalogProvider,
    AndroidExploreFeed, AndroidHomeCard, AndroidHomeShelf, AndroidMoodCategory, AndroidMoodChip,
    AndroidPlaylist, AndroidTidalDeviceAuthPollOutcome, AndroidTidalDeviceAuthSession,
    AndroidTidalPkceAuthStart, AndroidTrack,
};
use crate::{
    android_core_paths, load_provider_cached_json, playlists_cache_file, profile_cache_file,
    remove_cached_json_from, save_cached_json_in, AndroidCipherBridgeAdapter,
    AndroidJsCipherSolver, SonataAndroidEngine, CACHE_HOME_FILE, CACHE_PLAYLISTS_FILE,
    CACHE_PROFILE_FILE,
};
use sonata_core::auth::ExtractedCookies;
use sonata_core::cache::CacheDb;
use sonata_core::extensions::ExtensionManager;
use sonata_core::playlists::PersonalPlaylistStore;
use sonata_core::providers::catalog::CatalogSession;
use sonata_core::providers::hifi::JsCipherBridge;
use sonata_core::providers::servers::{parse_server_item_id, webdav, ServerKind};
use sonata_core::providers::ytmusic::YtMusicClient;
use sonata_core::providers::{CatalogProvider, StreamQualityTier, Track};
use sonata_core::scrobble::ScrobbleClient;
use std::sync::atomic::AtomicBool;
use std::sync::{Arc, RwLock};

#[uniffi::export(async_runtime = "tokio")]
impl SonataAndroidEngine {
    /// Creates a new Sonata Android engine rooted at the app's private `filesDir` and `cacheDir`.
    #[uniffi::constructor]
    pub fn new(config_dir: String, cache_dir: String) -> Result<Self, SonataAndroidError> {
        let paths = android_core_paths(&config_dir, &cache_dir);
        let http = sonata_core::providers::http_client_builder()
            .connect_timeout(std::time::Duration::from_secs(6))
            .timeout(std::time::Duration::from_secs(20))
            .tcp_nodelay(true)
            .pool_max_idle_per_host(8)
            .user_agent("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/141.0.0.0 Safari/537.36")
            .build()
            .map_err(|e| SonataAndroidError::Internal {
                reason: format!("Failed to initialize HTTP client: {e}"),
            })?;

        // Home shelves are always fetched live; purge any legacy home cache file from prior builds.
        remove_cached_json_from(&paths.cache_dir, CACHE_HOME_FILE);

        let cache_db = CacheDb::open_with_paths(&paths, true);
        let cookies = ExtractedCookies::load_saved_ytm_header(&paths).unwrap_or_default();
        let extensions = Arc::new(ExtensionManager::new(paths.clone(), http.clone()));
        let ytm = YtMusicClient::new(http.clone(), cookies.clone()).with_language("en");
        let catalog = CatalogSession::new(
            http.clone(),
            paths.clone(),
            ytm.clone(),
            cache_db.clone(),
            "en",
            StreamQualityTier::High,
        )
        .with_require_ytm_sign_in_for_browse(true);
        let resolver = Self::build_resolver(
            &http,
            &paths,
            cache_db.clone(),
            &ytm,
            &cookies,
            None,
            extensions.clone(),
            StreamQualityTier::High,
        );
        let personal_playlists = PersonalPlaylistStore::new(&paths);
        let scrobble_client = ScrobbleClient::new();

        Ok(Self {
            http,
            paths,
            cache_db,
            cipher_bridge: RwLock::new(None),
            language: RwLock::new("en".to_string()),
            audio_quality: RwLock::new(StreamQualityTier::High),
            catalog,
            resolver: RwLock::new(resolver),
            server_lock: Arc::new(tokio::sync::Mutex::new(())),
            server_id_seq: std::sync::atomic::AtomicU64::new(1),
            personal_playlists,
            scrobble_lock: Arc::new(tokio::sync::Mutex::new(())),
            scrobble_client,
            stats_db: Arc::new(std::sync::Mutex::new(None)),
            automix_download_lock: Arc::new(tokio::sync::Mutex::new(())),
            automix_downloading: Arc::new(AtomicBool::new(false)),
            automix_last_error: Arc::new(RwLock::new(None)),
            extensions,
        })
    }

    /// Registers an Android WebView JavaScript evaluator for deciphering `TVHTML5` `itag=774` / `141` streams.
    pub fn set_js_cipher_solver(&self, solver: Box<dyn AndroidJsCipherSolver>) {
        let bridge: Arc<dyn JsCipherBridge> = Arc::new(AndroidCipherBridgeAdapter {
            solver,
            loaded_hash: std::sync::Mutex::new(None),
        });
        {
            let mut guard = self
                .cipher_bridge
                .write()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            *guard = Some(Arc::clone(&bridge));
        }
        self.current_resolver().set_js_cipher_bridge(bridge);
    }

    /// Pre-fetches, hooks, caches, and loads YouTube's `base.js` into the registered Android cipher solver.
    /// Strictly disabled unless YouTube Music is the active signed-in provider.
    pub async fn warm_cipher_solver(&self) -> bool {
        if !self
            .catalog
            .is_provider_enabled(CatalogProvider::YouTubeMusic)
        {
            return false;
        }
        let resolver = self.current_resolver();
        resolver.ensure_prepared_player_js().await.is_some()
    }

    /// Returns whether the currently active catalog provider has an authenticated session.
    pub fn is_signed_in(&self) -> bool {
        self.catalog.is_active_signed_in()
    }

    /// Returns the active catalog provider, capability flags, and per-provider connection state.
    pub fn get_active_provider_state(&self) -> AndroidActiveProviderState {
        self.build_active_provider_state()
    }

    /// Switches the active primary catalog provider and persists the selection atomically (`0o600`).
    pub async fn set_active_provider(
        &self,
        provider: AndroidCatalogProvider,
    ) -> Result<AndroidActiveProviderState, SonataAndroidError> {
        self.catalog
            .set_active_provider(provider.into(), None)
            .await?;
        Ok(self.build_active_provider_state())
    }

    /// Signs out only the specified catalog provider without disturbing other connected accounts.
    pub async fn sign_out_provider(
        &self,
        provider: AndroidCatalogProvider,
    ) -> AndroidActiveProviderState {
        let target: CatalogProvider = provider.into();
        let cache_dir = self.paths.cache_dir.clone();
        let prof_file = profile_cache_file(target);
        let pl_file = playlists_cache_file(target);
        let _ = tokio::task::spawn_blocking(move || {
            if target == CatalogProvider::YouTubeMusic {
                remove_cached_json_from(&cache_dir, CACHE_PROFILE_FILE);
                remove_cached_json_from(&cache_dir, CACHE_HOME_FILE);
                remove_cached_json_from(&cache_dir, CACHE_PLAYLISTS_FILE);
            }
            remove_cached_json_from(&cache_dir, &prof_file);
            remove_cached_json_from(&cache_dir, &pl_file);
        })
        .await;

        self.catalog.sign_out_provider(target, None).await;
        if target == CatalogProvider::YouTubeMusic {
            let bridge = self
                .cipher_bridge
                .read()
                .unwrap_or_else(|poisoned| poisoned.into_inner())
                .clone();
            let quality = self.current_audio_quality();
            let anon_ytm = self.catalog.ytm();
            let next_resolver = Self::build_resolver(
                &self.http,
                &self.paths,
                self.cache_db.clone(),
                &anon_ytm,
                &ExtractedCookies::default(),
                bridge,
                self.extensions.clone(),
                quality,
            );
            let mut guard = self
                .resolver
                .write()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            *guard = next_resolver;
        }
        self.build_active_provider_state()
    }

    /// Starts native Tidal OAuth2 Authorization Code + PKCE (S256) sign-in for Android WebView.
    pub fn start_tidal_pkce_auth(&self) -> Result<AndroidTidalPkceAuthStart, SonataAndroidError> {
        Ok(self.catalog.start_tidal_pkce_auth()?.into())
    }

    /// Completes native Tidal PKCE sign-in, persists the session, and activates Tidal as the active provider.
    pub async fn complete_tidal_pkce_auth(
        &self,
        redirect_url_or_code: String,
        code_verifier: String,
        client_unique_key: String,
    ) -> Result<AndroidAccountProfile, SonataAndroidError> {
        let profile = self
            .catalog
            .complete_tidal_pkce_auth(&redirect_url_or_code, &code_verifier, &client_unique_key)
            .await?;
        let android_profile = AndroidAccountProfile::from(profile);
        self.cache_provider_profile(CatalogProvider::Tidal, &android_profile)
            .await;
        Ok(android_profile)
    }

    /// Starts native Tidal OAuth2 Device Authorization Grant (browser link + short code).
    pub async fn start_tidal_device_auth(
        &self,
    ) -> Result<AndroidTidalDeviceAuthSession, SonataAndroidError> {
        Ok(self.catalog.start_tidal_device_auth().await?.into())
    }

    /// Polls a pending Tidal Device Authorization Grant once; activates Tidal when authorized.
    pub async fn poll_tidal_device_auth(
        &self,
        device_code: String,
    ) -> Result<AndroidTidalDeviceAuthPollOutcome, SonataAndroidError> {
        let outcome = self.catalog.poll_tidal_device_auth(&device_code).await?;
        let android_outcome = AndroidTidalDeviceAuthPollOutcome::from(outcome);
        if let AndroidTidalDeviceAuthPollOutcome::Authorized { ref profile } = android_outcome {
            self.cache_provider_profile(CatalogProvider::Tidal, profile)
                .await;
        }
        Ok(android_outcome)
    }

    /// Signs into native Qobuz with email/username + password (MD5 hashed in transit, never persisted).
    pub async fn sign_in_qobuz_credentials(
        &self,
        email_or_username: String,
        password: String,
    ) -> Result<AndroidAccountProfile, SonataAndroidError> {
        let profile = self
            .catalog
            .sign_in_qobuz_credentials(&email_or_username, &password)
            .await?;
        let android_profile = AndroidAccountProfile::from(profile);
        self.cache_provider_profile(CatalogProvider::Qobuz, &android_profile)
            .await;
        Ok(android_profile)
    }

    /// Signs into native Qobuz using an existing `user_auth_token` (e.g., from WebView / Google / Apple SSO).
    pub async fn sign_in_qobuz_token(
        &self,
        user_auth_token: String,
    ) -> Result<AndroidAccountProfile, SonataAndroidError> {
        let profile = self.catalog.sign_in_qobuz_token(&user_auth_token).await?;
        let android_profile = AndroidAccountProfile::from(profile);
        self.cache_provider_profile(CatalogProvider::Qobuz, &android_profile)
            .await;
        Ok(android_profile)
    }

    /// Signs into native Deezer using an `arl` session cookie (from WebView login or manual paste).
    pub async fn sign_in_deezer_arl(
        &self,
        arl: String,
    ) -> Result<AndroidAccountProfile, SonataAndroidError> {
        let profile = self.catalog.sign_in_deezer_arl(&arl).await?;
        let android_profile = AndroidAccountProfile::from(profile);
        self.cache_provider_profile(CatalogProvider::Deezer, &android_profile)
            .await;
        Ok(android_profile)
    }

    /// Reads the cached active-provider account profile from disk off the calling thread.
    pub async fn get_cached_account_profile(&self) -> Option<AndroidAccountProfile> {
        let provider = self.catalog.active_provider();
        if !self.catalog.is_provider_signed_in(provider) {
            return None;
        }
        let cache_dir = self.paths.cache_dir.clone();
        let file = profile_cache_file(provider);
        tokio::task::spawn_blocking(move || {
            load_provider_cached_json(&cache_dir, provider, &file, CACHE_PROFILE_FILE)
        })
        .await
        .ok()
        .flatten()
    }

    /// Reads the cached active-provider library playlists from disk off the calling thread.
    pub async fn get_cached_library_playlists(&self) -> Vec<AndroidPlaylist> {
        let provider = self.catalog.active_provider();
        if !self.catalog.is_provider_signed_in(provider) {
            return Vec::new();
        }
        let cache_dir = self.paths.cache_dir.clone();
        let file = playlists_cache_file(provider);
        tokio::task::spawn_blocking(move || {
            load_provider_cached_json(&cache_dir, provider, &file, CACHE_PLAYLISTS_FILE)
                .unwrap_or_default()
        })
        .await
        .unwrap_or_default()
    }

    /// Installs YouTube Music WebView cookies, persists them privately, and activates the session before profile discovery.
    pub async fn set_ytm_cookie_header(
        &self,
        cookie_header: String,
    ) -> Result<Option<AndroidAccountProfile>, SonataAndroidError> {
        let cookies = ExtractedCookies::from_ytm_cookie_header(&cookie_header);
        if !cookies.has_ytm_auth() {
            return Err(SonataAndroidError::AuthRequired {
                reason: "Signed-in YouTube Music cookies (SAPISID) were not found".to_string(),
            });
        }
        let paths_for_save = self.paths.clone();
        let cookies_for_save = cookies.clone();
        let cache_db_for_clear = self.cache_db.clone();
        tokio::task::spawn_blocking(move || {
            cookies_for_save.save_ytm_header(&paths_for_save)?;
            remove_cached_json_from(&paths_for_save.cache_dir, CACHE_PROFILE_FILE);
            remove_cached_json_from(&paths_for_save.cache_dir, CACHE_PLAYLISTS_FILE);
            remove_cached_json_from(
                &paths_for_save.cache_dir,
                &profile_cache_file(CatalogProvider::YouTubeMusic),
            );
            remove_cached_json_from(
                &paths_for_save.cache_dir,
                &playlists_cache_file(CatalogProvider::YouTubeMusic),
            );
            if let Some(ref db) = cache_db_for_clear {
                db.clear_stream_cache();
            }
            Ok::<_, std::io::Error>(())
        })
        .await
        .map_err(|_| SonataAndroidError::Internal {
            reason: "Could not finish saving the YouTube Music session".to_string(),
        })?
        .map_err(|_| SonataAndroidError::Io {
            reason: "Could not save the YouTube Music session".to_string(),
        })?;

        let bridge = self
            .cipher_bridge
            .read()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .clone();
        let lang = self.current_language();
        let quality = self.current_audio_quality();
        let ytm = YtMusicClient::new(self.http.clone(), cookies.clone()).with_language(&lang);
        self.catalog.set_ytm(ytm.clone());
        self.catalog
            .set_active_provider(CatalogProvider::YouTubeMusic, None)
            .await?;

        let next_resolver = Self::build_resolver(
            &self.http,
            &self.paths,
            self.cache_db.clone(),
            &ytm,
            &cookies,
            bridge,
            self.extensions.clone(),
            quality,
        );
        {
            let mut guard = self
                .resolver
                .write()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            *guard = next_resolver;
        }

        // Home refresh fetches the profile after the local session is ready.
        Ok(None)
    }

    /// Fetches the signed-in active catalog provider's account profile, if authenticated.
    pub async fn get_account_profile(&self) -> Option<AndroidAccountProfile> {
        let provider = self.catalog.active_provider();
        let profile = self
            .catalog
            .fetch_account_profile()
            .await
            .ok()
            .flatten()
            .map(AndroidAccountProfile::from);
        if let Some(ref prof) = profile {
            self.cache_provider_profile(provider, prof).await;
        }
        profile
    }

    /// Clears the currently active provider's session (preserving other connected accounts).
    pub async fn sign_out(&self) {
        let active = self.catalog.active_provider();
        let _ = self.sign_out_provider(active.into()).await;
    }

    /// Fetches the signed-in user's library playlists strictly from the active signed-in provider.
    pub async fn fetch_library_playlists(
        &self,
    ) -> Result<Vec<AndroidPlaylist>, SonataAndroidError> {
        let provider = self.catalog.require_active_signed_in_provider()?;
        let playlists = self.catalog.fetch_library_playlists().await?;
        let out: Vec<AndroidPlaylist> = playlists.into_iter().map(AndroidPlaylist::from).collect();
        let cache_dir = self.paths.cache_dir.clone();
        let to_save = out.clone();
        let file = playlists_cache_file(provider);
        let _ = tokio::task::spawn_blocking(move || {
            save_cached_json_in(&cache_dir, &file, &to_save);
        })
        .await;
        Ok(out)
    }

    /// Fetches fresh home/discovery shelves strictly from the active signed-in provider.
    pub async fn fetch_home_feed(&self) -> Result<Vec<AndroidHomeShelf>, SonataAndroidError> {
        let shelves = self.catalog.fetch_home_feed().await?;
        Ok(shelves.into_iter().map(AndroidHomeShelf::from).collect())
    }

    /// Updates the active catalog language (`"tr"`, `"ru"`, or `"en"`) and clears caches when changed.
    pub async fn set_language(&self, language_code: String) {
        {
            let mut guard = self
                .language
                .write()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            *guard = language_code.clone();
        }
        self.catalog.set_language(&language_code).await;
    }

    /// Fetches explore shelves and mood/genre tiles strictly from the active signed-in provider.
    pub async fn fetch_explore_feed(&self) -> Result<AndroidExploreFeed, SonataAndroidError> {
        let feed = self.catalog.fetch_explore_feed().await?;
        Ok(AndroidExploreFeed {
            shelves: feed
                .shelves
                .into_iter()
                .map(AndroidHomeShelf::from)
                .collect(),
            moods: feed
                .moods
                .into_iter()
                .map(AndroidMoodCategory::from)
                .collect(),
        })
    }

    /// Fetches curated shelves for a mood or genre category strictly from the matching active signed-in provider.
    pub async fn fetch_mood_category(
        &self,
        browse_id: String,
        params: String,
    ) -> Result<Vec<AndroidHomeShelf>, SonataAndroidError> {
        let shelves = self
            .catalog
            .fetch_mood_category(&browse_id, &params)
            .await?;
        Ok(shelves.into_iter().map(AndroidHomeShelf::from).collect())
    }

    /// Fetches top-level home mood filter chips strictly from the active signed-in provider.
    pub async fn fetch_home_mood_chips(&self) -> Result<Vec<AndroidMoodChip>, SonataAndroidError> {
        let chips = self.catalog.fetch_home_mood_chips().await?;
        Ok(chips.into_iter().map(AndroidMoodChip::from).collect())
    }

    /// Fetches the home feed filtered by an optional mood chip token strictly from the active signed-in provider.
    pub async fn fetch_home_mood_feed(
        &self,
        params: Option<String>,
    ) -> Result<Vec<AndroidHomeShelf>, SonataAndroidError> {
        let (_, shelves) = self
            .catalog
            .fetch_home_with_chips(params.as_deref())
            .await?;
        Ok(shelves.into_iter().map(AndroidHomeShelf::from).collect())
    }

    /// Returns playable tracks and navigable artist, album and playlist cards.
    pub async fn search_catalog(
        &self,
        query: String,
    ) -> Result<AndroidHomeShelf, SonataAndroidError> {
        Ok(self.catalog.search_catalog(&query).await?.into())
    }

    /// Searches songs strictly on the active signed-in provider.
    pub async fn search_songs(
        &self,
        query: String,
    ) -> Result<Vec<AndroidTrack>, SonataAndroidError> {
        let tracks = self.catalog.search_songs(&query).await?;
        Ok(tracks.into_iter().map(AndroidTrack::from).collect())
    }

    /// Fetches all tracks for a playlist, album, or mix browse ID routed strictly to the enabled signed-in provider.
    pub async fn fetch_collection_tracks(
        &self,
        browse_id: String,
    ) -> Result<Vec<AndroidTrack>, SonataAndroidError> {
        let tracks = self.catalog.fetch_collection_tracks(&browse_id).await?;
        Ok(tracks.into_iter().map(AndroidTrack::from).collect())
    }

    /// Fetches a full artist page routed strictly by ID origin (WebDAV, Tidal, Qobuz, Deezer, or YouTube Music).
    pub async fn fetch_artist_page(
        &self,
        browse_id: String,
    ) -> Result<AndroidArtistPage, SonataAndroidError> {
        if let Some(item_ref) = parse_server_item_id(&browse_id) {
            if item_ref.kind == ServerKind::WebDav {
                let profile = self.find_server_profile(&item_ref.server_id).await?;
                if let Some(art) = webdav::fetch_artist_profile(
                    &profile,
                    &item_ref.item_id,
                    Some(&self.paths.cache_dir),
                )
                .await?
                {
                    let subtitle = art.subtitle.unwrap_or_default();
                    return Ok(AndroidArtistPage {
                        id: browse_id,
                        channel_id: None,
                        is_subscribed: false,
                        name: art.name,
                        subtitle,
                        description: art.bio,
                        subscribers: None,
                        monthly_listeners: None,
                        thumbnail_url: art.avatar_url,
                        shuffle_playlist_id: None,
                        radio_playlist_id: None,
                        latest_release: art.albums.first().cloned().map(AndroidHomeCard::from),
                        popular_tracks: art.tracks.into_iter().map(AndroidTrack::from).collect(),
                        releases: art.albums.into_iter().map(AndroidHomeCard::from).collect(),
                        related_artists: art
                            .related_artists
                            .into_iter()
                            .map(AndroidHomeCard::from)
                            .collect(),
                    });
                }
                return Err(SonataAndroidError::NotFound {
                    reason: format!("WebDAV artist `{browse_id}` was not found"),
                });
            }
        }
        let page = self.catalog.fetch_artist_page(&browse_id).await?;
        Ok(AndroidArtistPage::from(page))
    }

    /// Resolves an artist name strictly on the active signed-in provider.
    pub async fn resolve_artist_browse_id(
        &self,
        name: String,
    ) -> Result<Option<String>, SonataAndroidError> {
        Ok(self.catalog.resolve_artist_browse_id(&name).await?)
    }

    /// Resolves an artist name and fetches its full `AndroidArtistPage` strictly on the active signed-in provider.
    pub async fn fetch_artist_by_name(
        &self,
        name: String,
    ) -> Result<AndroidArtistPage, SonataAndroidError> {
        let page = self.catalog.fetch_artist_by_name(&name).await?;
        Ok(AndroidArtistPage::from(page))
    }

    /// Resolves an album title + artist name strictly on the active signed-in provider.
    pub async fn resolve_album_browse_id(
        &self,
        album_name: String,
        artist_name: String,
    ) -> Result<Option<String>, SonataAndroidError> {
        Ok(self
            .catalog
            .resolve_album_browse_id(&album_name, &artist_name)
            .await?)
    }

    /// Fetches personalized radio & mix shelves strictly from the active signed-in provider.
    pub async fn fetch_radio_mixes(&self) -> Result<Vec<AndroidHomeShelf>, SonataAndroidError> {
        let shelves = self.catalog.fetch_radio_mixes().await?;
        Ok(shelves.into_iter().map(AndroidHomeShelf::from).collect())
    }

    /// Fetches saved/favorite albums strictly from the active signed-in provider.
    pub async fn fetch_saved_albums(&self) -> Result<Vec<AndroidHomeCard>, SonataAndroidError> {
        if self.catalog.active_provider() == CatalogProvider::YouTubeMusic {
            return Ok(Vec::new());
        }
        let cards = self.catalog.fetch_saved_albums().await?;
        Ok(cards.into_iter().map(AndroidHomeCard::from).collect())
    }

    /// Fetches followed/favorite artists strictly from the active signed-in provider.
    pub async fn fetch_followed_artists(&self) -> Result<Vec<AndroidHomeCard>, SonataAndroidError> {
        let cards = self.catalog.fetch_followed_artists().await?;
        Ok(cards.into_iter().map(AndroidHomeCard::from).collect())
    }

    /// Fetches remote listening history when the active signed-in provider supports it (YouTube Music, Deezer).
    pub async fn fetch_listening_history(&self) -> Result<Vec<AndroidTrack>, SonataAndroidError> {
        let tracks = self.catalog.fetch_listening_history().await?;
        Ok(tracks.into_iter().map(AndroidTrack::from).collect())
    }

    /// Removes `video_id` from YouTube Music listening history only when YTM is active, signed in, and ID is YTM-native.
    pub async fn remove_from_listening_history(
        &self,
        video_id: String,
    ) -> Result<bool, SonataAndroidError> {
        Ok(self
            .catalog
            .remove_from_listening_history(&video_id)
            .await?)
    }

    /// Finds an explicit counterpart track only when YTM is active, signed in, and the track is YTM-native.
    pub async fn resolve_explicit_counterpart(&self, track: AndroidTrack) -> Option<AndroidTrack> {
        let core_track: Track = track.into();
        self.catalog
            .resolve_explicit_counterpart(&core_track)
            .await
            .map(AndroidTrack::from)
    }

    /// Fetches personalized radio / up-next tracks strictly from the active signed-in provider (never cross-provider).
    pub async fn fetch_radio_queue(
        &self,
        video_id: String,
    ) -> Result<Vec<AndroidTrack>, SonataAndroidError> {
        let tracks = self.catalog.fetch_radio_queue(&video_id).await?;
        Ok(tracks.into_iter().map(AndroidTrack::from).collect())
    }

    /// Fetches endless continuation tracks strictly from the active signed-in provider without YTM fallback.
    pub async fn fetch_endless_radio_queue(
        &self,
        seed_video_ids: Vec<String>,
        playlist_id: Option<String>,
        exclude_video_ids: Vec<String>,
        preferred_artists: Vec<String>,
    ) -> Result<Vec<AndroidTrack>, SonataAndroidError> {
        let tracks = self
            .catalog
            .fetch_endless_radio_queue(
                &seed_video_ids,
                playlist_id.as_deref(),
                &exclude_video_ids,
                &preferred_artists,
            )
            .await?;
        Ok(tracks.into_iter().map(AndroidTrack::from).collect())
    }
}

impl SonataAndroidEngine {
    async fn cache_provider_profile(
        &self,
        provider: CatalogProvider,
        profile: &AndroidAccountProfile,
    ) {
        let cache_dir = self.paths.cache_dir.clone();
        let prof_clone = profile.clone();
        let file = profile_cache_file(provider);
        let _ = tokio::task::spawn_blocking(move || {
            save_cached_json_in(&cache_dir, &file, &prof_clone);
        })
        .await;
    }
}
