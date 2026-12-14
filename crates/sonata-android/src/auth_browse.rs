//! UniFFI engine constructor, authentication/session lifecycle, and YouTube Music browse methods.
//!
//! 1. **Lifecycle & Auth**: `new`, JS cipher solver wiring, cookie persistence, profile/playlists cache,
//!    language switching, and sign-out.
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
use sonata_core::providers::catalog::ActiveProviderStore;
use sonata_core::providers::hifi::JsCipherBridge;
use sonata_core::providers::servers::{parse_server_item_id, webdav, ServerKind};
use sonata_core::providers::{
    is_deezer_id, is_qobuz_id, is_tidal_id, is_valid_ytm_video_id, CatalogProvider, Track,
};
use sonata_core::scrobble::ScrobbleClient;
use std::sync::atomic::AtomicBool;
use std::sync::{Arc, RwLock};

#[uniffi::export(async_runtime = "tokio")]
impl SonataAndroidEngine {
    /// Creates a new Sonata Android engine rooted at the app's private `filesDir` and `cacheDir`.
    #[uniffi::constructor]
    pub fn new(config_dir: String, cache_dir: String) -> Result<Self, SonataAndroidError> {
        let paths = android_core_paths(&config_dir, &cache_dir);
        let http = reqwest::Client::builder()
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
        let active_provider = ActiveProviderStore::load(&paths);
        let extensions = Arc::new(ExtensionManager::new(paths.clone(), http.clone()));
        let session = Self::build_session(
            &http,
            &paths,
            cache_db.clone(),
            active_provider,
            cookies,
            None,
            extensions.clone(),
            "en",
            sonata_core::providers::StreamQualityTier::High,
        );
        let personal_playlists = PersonalPlaylistStore::new(&paths);
        let scrobble_client = ScrobbleClient::new();

        let engine = Self {
            http,
            paths,
            cache_db,
            cipher_bridge: RwLock::new(None),
            language: RwLock::new("en".to_string()),
            audio_quality: RwLock::new(sonata_core::providers::StreamQualityTier::High),
            session: RwLock::new(session),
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
        };
        if !engine.is_provider_signed_in(active_provider) {
            if let Some(signed_in_fallback) = engine.first_signed_in_provider() {
                let _ = ActiveProviderStore::save(&engine.paths, signed_in_fallback);
                let mut guard = engine
                    .session
                    .write()
                    .unwrap_or_else(|poisoned| poisoned.into_inner());
                guard.active_provider = signed_in_fallback;
            }
        }
        Ok(engine)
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
        if !self.is_provider_enabled(CatalogProvider::YouTubeMusic) {
            return false;
        }
        let resolver = self.current_resolver();
        resolver.ensure_prepared_player_js().await.is_some()
    }

    /// Returns whether the currently active catalog provider has an authenticated session.
    pub fn is_signed_in(&self) -> bool {
        self.is_provider_signed_in(self.current_active_provider())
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
        let target: CatalogProvider = provider.into();
        let paths = self.paths.clone();
        tokio::task::spawn_blocking(move || ActiveProviderStore::save(&paths, target))
            .await
            .map_err(|_| SonataAndroidError::Internal {
                reason: "Could not persist active provider selection".to_string(),
            })?
            .map_err(|_| SonataAndroidError::Io {
                reason: "Could not save active provider selection".to_string(),
            })?;
        {
            let mut guard = self
                .session
                .write()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            guard.active_provider = target;
        }
        Ok(self.build_active_provider_state())
    }

    /// Signs out only the specified catalog provider without disturbing other connected accounts.
    pub async fn sign_out_provider(
        &self,
        provider: AndroidCatalogProvider,
    ) -> AndroidActiveProviderState {
        let target: CatalogProvider = provider.into();
        let paths = self.paths.clone();
        let cache_db = self.cache_db.clone();
        let prof_file = profile_cache_file(target);
        let pl_file = playlists_cache_file(target);
        let _ = tokio::task::spawn_blocking(move || {
            match target {
                CatalogProvider::YouTubeMusic => {
                    let _ = ExtractedCookies::clear_saved_ytm_header(&paths);
                    remove_cached_json_from(&paths.cache_dir, CACHE_PROFILE_FILE);
                    remove_cached_json_from(&paths.cache_dir, CACHE_HOME_FILE);
                    remove_cached_json_from(&paths.cache_dir, CACHE_PLAYLISTS_FILE);
                }
                CatalogProvider::Tidal => {
                    let _ = std::fs::remove_file(paths.tidal_session_path());
                }
                CatalogProvider::Qobuz => {
                    let _ = std::fs::remove_file(paths.qobuz_session_path());
                }
                CatalogProvider::Deezer => {
                    let _ = std::fs::remove_file(paths.deezer_session_path());
                }
            }
            remove_cached_json_from(&paths.cache_dir, &prof_file);
            remove_cached_json_from(&paths.cache_dir, &pl_file);
            if let Some(ref db) = cache_db {
                db.clear_stream_cache();
            }
        })
        .await;

        match target {
            CatalogProvider::YouTubeMusic => {
                let bridge = self
                    .cipher_bridge
                    .read()
                    .unwrap_or_else(|poisoned| poisoned.into_inner())
                    .clone();
                let lang = self.current_language();
                let quality = self.current_audio_quality();
                let active = self.current_active_provider();
                let next_session = Self::build_session(
                    &self.http,
                    &self.paths,
                    self.cache_db.clone(),
                    active,
                    ExtractedCookies::default(),
                    bridge,
                    self.extensions.clone(),
                    &lang,
                    quality,
                );
                let mut guard = self
                    .session
                    .write()
                    .unwrap_or_else(|poisoned| poisoned.into_inner());
                *guard = next_session;
            }
            CatalogProvider::Tidal => {
                self.current_tidal().clear_session().await;
            }
            CatalogProvider::Qobuz => {
                self.current_qobuz().clear_session().await;
            }
            CatalogProvider::Deezer => {
                self.current_deezer().clear_session().await;
            }
        }
        if self.current_active_provider() == target {
            if let Some(remaining) = self.first_signed_in_provider() {
                let paths_for_active = self.paths.clone();
                let _ = tokio::task::spawn_blocking(move || {
                    ActiveProviderStore::save(&paths_for_active, remaining)
                })
                .await;
                let mut guard = self
                    .session
                    .write()
                    .unwrap_or_else(|poisoned| poisoned.into_inner());
                guard.active_provider = remaining;
            }
        }
        self.build_active_provider_state()
    }

    /// Starts native Tidal OAuth2 Authorization Code + PKCE (S256) sign-in for Android WebView.
    pub fn start_tidal_pkce_auth(&self) -> Result<AndroidTidalPkceAuthStart, SonataAndroidError> {
        let start = self.current_tidal().start_pkce_auth()?;
        Ok(start.into())
    }

    /// Completes native Tidal PKCE sign-in, persists the session, and activates Tidal as the active provider.
    pub async fn complete_tidal_pkce_auth(
        &self,
        redirect_url_or_code: String,
        code_verifier: String,
        client_unique_key: String,
    ) -> Result<AndroidAccountProfile, SonataAndroidError> {
        let profile = self
            .current_tidal()
            .complete_pkce_auth(&redirect_url_or_code, &code_verifier, &client_unique_key)
            .await?;
        let android_profile = AndroidAccountProfile::from(profile);
        let paths = self.paths.clone();
        let prof_clone = android_profile.clone();
        let prof_file = profile_cache_file(CatalogProvider::Tidal);
        let _ = tokio::task::spawn_blocking(move || {
            let _ = ActiveProviderStore::save(&paths, CatalogProvider::Tidal);
            save_cached_json_in(&paths.cache_dir, &prof_file, &prof_clone);
        })
        .await;
        {
            let mut guard = self
                .session
                .write()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            guard.active_provider = CatalogProvider::Tidal;
        }
        Ok(android_profile)
    }

    /// Starts native Tidal OAuth2 Device Authorization Grant (browser link + short code).
    pub async fn start_tidal_device_auth(
        &self,
    ) -> Result<AndroidTidalDeviceAuthSession, SonataAndroidError> {
        let session = self.current_tidal().start_device_auth().await?;
        Ok(session.into())
    }

    /// Polls a pending Tidal Device Authorization Grant once; activates Tidal when authorized.
    pub async fn poll_tidal_device_auth(
        &self,
        device_code: String,
    ) -> Result<AndroidTidalDeviceAuthPollOutcome, SonataAndroidError> {
        let outcome = self.current_tidal().poll_device_auth(&device_code).await?;
        let android_outcome = AndroidTidalDeviceAuthPollOutcome::from(outcome);
        if let AndroidTidalDeviceAuthPollOutcome::Authorized { ref profile } = android_outcome {
            let paths = self.paths.clone();
            let prof_clone = profile.clone();
            let prof_file = profile_cache_file(CatalogProvider::Tidal);
            let _ = tokio::task::spawn_blocking(move || {
                let _ = ActiveProviderStore::save(&paths, CatalogProvider::Tidal);
                save_cached_json_in(&paths.cache_dir, &prof_file, &prof_clone);
            })
            .await;
            let mut guard = self
                .session
                .write()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            guard.active_provider = CatalogProvider::Tidal;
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
            .current_qobuz()
            .sign_in_with_credentials(&email_or_username, &password)
            .await?;
        let android_profile = AndroidAccountProfile::from(profile);
        let paths = self.paths.clone();
        let prof_clone = android_profile.clone();
        let prof_file = profile_cache_file(CatalogProvider::Qobuz);
        let _ = tokio::task::spawn_blocking(move || {
            let _ = ActiveProviderStore::save(&paths, CatalogProvider::Qobuz);
            save_cached_json_in(&paths.cache_dir, &prof_file, &prof_clone);
        })
        .await;
        {
            let mut guard = self
                .session
                .write()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            guard.active_provider = CatalogProvider::Qobuz;
        }
        Ok(android_profile)
    }

    /// Signs into native Qobuz using an existing `user_auth_token` (e.g., from WebView / Google / Apple SSO).
    pub async fn sign_in_qobuz_token(
        &self,
        user_auth_token: String,
    ) -> Result<AndroidAccountProfile, SonataAndroidError> {
        let profile = self
            .current_qobuz()
            .sign_in_with_token(&user_auth_token)
            .await?;
        let android_profile = AndroidAccountProfile::from(profile);
        let paths = self.paths.clone();
        let prof_clone = android_profile.clone();
        let prof_file = profile_cache_file(CatalogProvider::Qobuz);
        let _ = tokio::task::spawn_blocking(move || {
            let _ = ActiveProviderStore::save(&paths, CatalogProvider::Qobuz);
            save_cached_json_in(&paths.cache_dir, &prof_file, &prof_clone);
        })
        .await;
        {
            let mut guard = self
                .session
                .write()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            guard.active_provider = CatalogProvider::Qobuz;
        }
        Ok(android_profile)
    }

    /// Signs into native Deezer using an `arl` session cookie (from WebView login or manual paste).
    pub async fn sign_in_deezer_arl(
        &self,
        arl: String,
    ) -> Result<AndroidAccountProfile, SonataAndroidError> {
        let profile = self.current_deezer().sign_in_with_arl(&arl).await?;
        let android_profile = AndroidAccountProfile::from(profile);
        let paths = self.paths.clone();
        let prof_clone = android_profile.clone();
        let prof_file = profile_cache_file(CatalogProvider::Deezer);
        let _ = tokio::task::spawn_blocking(move || {
            let _ = ActiveProviderStore::save(&paths, CatalogProvider::Deezer);
            save_cached_json_in(&paths.cache_dir, &prof_file, &prof_clone);
        })
        .await;
        {
            let mut guard = self
                .session
                .write()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            guard.active_provider = CatalogProvider::Deezer;
        }
        Ok(android_profile)
    }

    /// Reads the cached active-provider account profile from disk off the calling thread.
    pub async fn get_cached_account_profile(&self) -> Option<AndroidAccountProfile> {
        let provider = self.current_active_provider();
        if !self.is_provider_signed_in(provider) {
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
        let provider = self.current_active_provider();
        if !self.is_provider_signed_in(provider) {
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
            ActiveProviderStore::save(&paths_for_save, CatalogProvider::YouTubeMusic)?;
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
        let next_session = Self::build_session(
            &self.http,
            &self.paths,
            self.cache_db.clone(),
            CatalogProvider::YouTubeMusic,
            cookies,
            bridge,
            self.extensions.clone(),
            &lang,
            quality,
        );
        {
            let mut guard = self
                .session
                .write()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            *guard = next_session;
        }

        // Home refresh fetches the profile after the local session is ready.
        Ok(None)
    }

    /// Fetches the signed-in active catalog provider's account profile, if authenticated.
    pub async fn get_account_profile(&self) -> Option<AndroidAccountProfile> {
        let provider = self.current_active_provider();
        if !self.is_provider_signed_in(provider) {
            return None;
        }
        let profile = match provider {
            CatalogProvider::YouTubeMusic => self
                .current_ytm()
                .fetch_account_profile()
                .await
                .ok()
                .map(AndroidAccountProfile::from),
            CatalogProvider::Tidal => self
                .current_tidal()
                .fetch_account_profile()
                .await
                .ok()
                .map(AndroidAccountProfile::from),
            CatalogProvider::Qobuz => self
                .current_qobuz()
                .fetch_account_profile()
                .await
                .ok()
                .map(AndroidAccountProfile::from),
            CatalogProvider::Deezer => self
                .current_deezer()
                .fetch_account_profile()
                .await
                .ok()
                .map(AndroidAccountProfile::from),
        };
        if let Some(ref prof) = profile {
            let cache_dir = self.paths.cache_dir.clone();
            let prof_clone = prof.clone();
            let file = profile_cache_file(provider);
            let _ = tokio::task::spawn_blocking(move || {
                save_cached_json_in(&cache_dir, &file, &prof_clone);
            })
            .await;
        }
        profile
    }

    /// Clears the currently active provider's session (preserving other connected accounts).
    pub async fn sign_out(&self) {
        let active = self.current_active_provider();
        let _ = self.sign_out_provider(active.into()).await;
    }

    /// Fetches the signed-in user's library playlists strictly from the active signed-in provider.
    pub async fn fetch_library_playlists(
        &self,
    ) -> Result<Vec<AndroidPlaylist>, SonataAndroidError> {
        let provider = self.require_active_signed_in_provider()?;
        let playlists = match provider {
            CatalogProvider::YouTubeMusic => self.current_ytm().fetch_library_playlists().await?,
            CatalogProvider::Tidal => self.current_tidal().fetch_library_playlists().await?,
            CatalogProvider::Qobuz => self.current_qobuz().fetch_library_playlists().await?,
            CatalogProvider::Deezer => self.current_deezer().fetch_library_playlists().await?,
        };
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
        let provider = self.require_active_signed_in_provider()?;
        let shelves = match provider {
            CatalogProvider::YouTubeMusic => self.current_ytm().fetch_home_feed().await?,
            CatalogProvider::Tidal => self.current_tidal().fetch_home_feed().await?,
            CatalogProvider::Qobuz => self.current_qobuz().fetch_home_feed().await?,
            CatalogProvider::Deezer => self.current_deezer().fetch_home_feed().await?,
        };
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
        self.current_ytm().set_language(&language_code).await;
        self.current_tidal().set_language(&language_code).await;
        self.current_qobuz().set_language(&language_code).await;
        self.current_deezer().set_language(&language_code).await;
    }

    /// Fetches explore shelves and mood/genre tiles strictly from the active signed-in provider.
    pub async fn fetch_explore_feed(&self) -> Result<AndroidExploreFeed, SonataAndroidError> {
        match self.require_active_signed_in_provider()? {
            CatalogProvider::YouTubeMusic => {
                let (shelves, moods) = self.current_ytm().fetch_explore().await?;
                Ok(AndroidExploreFeed {
                    shelves: shelves.into_iter().map(AndroidHomeShelf::from).collect(),
                    moods: moods.into_iter().map(AndroidMoodCategory::from).collect(),
                })
            }
            CatalogProvider::Tidal => {
                let feed = self.current_tidal().fetch_explore_feed().await?;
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
            CatalogProvider::Qobuz => {
                let feed = self.current_qobuz().fetch_explore_feed().await?;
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
            CatalogProvider::Deezer => {
                let feed = self.current_deezer().fetch_explore_feed().await?;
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
        }
    }

    /// Fetches curated shelves for a mood or genre category strictly from the matching active signed-in provider.
    pub async fn fetch_mood_category(
        &self,
        browse_id: String,
        params: String,
    ) -> Result<Vec<AndroidHomeShelf>, SonataAndroidError> {
        if is_tidal_id(&browse_id) || is_tidal_id(&params) {
            self.require_provider_enabled(CatalogProvider::Tidal)?;
            let shelves = self
                .current_tidal()
                .fetch_mood_category(&browse_id, &params)
                .await?;
            return Ok(shelves.into_iter().map(AndroidHomeShelf::from).collect());
        }
        if is_qobuz_id(&browse_id) || is_qobuz_id(&params) {
            self.require_provider_enabled(CatalogProvider::Qobuz)?;
            let shelves = self
                .current_qobuz()
                .fetch_mood_category(&browse_id, &params)
                .await?;
            return Ok(shelves.into_iter().map(AndroidHomeShelf::from).collect());
        }
        if is_deezer_id(&browse_id) || is_deezer_id(&params) {
            self.require_provider_enabled(CatalogProvider::Deezer)?;
            let shelves = self
                .current_deezer()
                .fetch_mood_category(&browse_id, &params)
                .await?;
            return Ok(shelves.into_iter().map(AndroidHomeShelf::from).collect());
        }
        let shelves = match self.require_active_signed_in_provider()? {
            CatalogProvider::YouTubeMusic => {
                self.current_ytm()
                    .fetch_mood_category(&browse_id, &params)
                    .await?
            }
            CatalogProvider::Tidal => {
                self.current_tidal()
                    .fetch_mood_category(&browse_id, &params)
                    .await?
            }
            CatalogProvider::Qobuz => {
                self.current_qobuz()
                    .fetch_mood_category(&browse_id, &params)
                    .await?
            }
            CatalogProvider::Deezer => {
                self.current_deezer()
                    .fetch_mood_category(&browse_id, &params)
                    .await?
            }
        };
        Ok(shelves.into_iter().map(AndroidHomeShelf::from).collect())
    }

    /// Fetches top-level home mood filter chips strictly from the active signed-in provider.
    pub async fn fetch_home_mood_chips(&self) -> Result<Vec<AndroidMoodChip>, SonataAndroidError> {
        let provider = self.require_active_signed_in_provider()?;
        let chips = match provider {
            CatalogProvider::YouTubeMusic => {
                self.current_ytm().fetch_home_with_chips(None).await?.0
            }
            CatalogProvider::Tidal => self.current_tidal().fetch_home_mood_chips().await?,
            CatalogProvider::Qobuz => self.current_qobuz().fetch_home_mood_chips().await?,
            CatalogProvider::Deezer => self.current_deezer().fetch_home_mood_chips().await?,
        };
        Ok(chips.into_iter().map(AndroidMoodChip::from).collect())
    }

    /// Fetches the home feed filtered by an optional mood chip token strictly from the active signed-in provider.
    pub async fn fetch_home_mood_feed(
        &self,
        params: Option<String>,
    ) -> Result<Vec<AndroidHomeShelf>, SonataAndroidError> {
        let provider = self.require_active_signed_in_provider()?;
        let clean = params.as_deref().map(str::trim).filter(|s| !s.is_empty());
        let shelves = match provider {
            CatalogProvider::YouTubeMusic => match clean {
                Some(p) => self.current_ytm().fetch_home_with_chips(Some(p)).await?.1,
                None => self.current_ytm().fetch_home_feed().await?,
            },
            CatalogProvider::Tidal => match clean {
                Some(p) => self.current_tidal().fetch_mood_category(p, p).await?,
                None => self.current_tidal().fetch_home_feed().await?,
            },
            CatalogProvider::Qobuz => match clean {
                Some(p) => self.current_qobuz().fetch_mood_category(p, p).await?,
                None => self.current_qobuz().fetch_home_feed().await?,
            },
            CatalogProvider::Deezer => match clean {
                Some(p) => self.current_deezer().fetch_mood_category(p, p).await?,
                None => self.current_deezer().fetch_home_feed().await?,
            },
        };
        Ok(shelves.into_iter().map(AndroidHomeShelf::from).collect())
    }

    /// Searches songs strictly on the active signed-in provider.
    pub async fn search_songs(
        &self,
        query: String,
    ) -> Result<Vec<AndroidTrack>, SonataAndroidError> {
        let tracks = match self.require_active_signed_in_provider()? {
            CatalogProvider::YouTubeMusic => self.current_ytm().search_songs(&query).await?,
            CatalogProvider::Tidal => self.current_tidal().search_songs(&query).await?,
            CatalogProvider::Qobuz => self.current_qobuz().search_songs(&query).await?,
            CatalogProvider::Deezer => self.current_deezer().search_songs(&query).await?,
        };
        Ok(tracks.into_iter().map(AndroidTrack::from).collect())
    }

    /// Fetches all tracks for a playlist, album, or mix browse ID routed strictly to the enabled signed-in provider.
    pub async fn fetch_collection_tracks(
        &self,
        browse_id: String,
    ) -> Result<Vec<AndroidTrack>, SonataAndroidError> {
        if is_tidal_id(&browse_id) {
            self.require_provider_enabled(CatalogProvider::Tidal)?;
            let tracks = self
                .current_tidal()
                .fetch_collection_tracks(&browse_id)
                .await?;
            return Ok(tracks.into_iter().map(AndroidTrack::from).collect());
        }
        if is_qobuz_id(&browse_id) {
            self.require_provider_enabled(CatalogProvider::Qobuz)?;
            let tracks = self
                .current_qobuz()
                .fetch_collection_tracks(&browse_id)
                .await?;
            return Ok(tracks.into_iter().map(AndroidTrack::from).collect());
        }
        if is_deezer_id(&browse_id) {
            self.require_provider_enabled(CatalogProvider::Deezer)?;
            let tracks = self
                .current_deezer()
                .fetch_collection_tracks(&browse_id)
                .await?;
            return Ok(tracks.into_iter().map(AndroidTrack::from).collect());
        }
        self.require_provider_enabled(CatalogProvider::YouTubeMusic)?;
        let ytm = self.current_ytm();
        let mut tracks = Vec::new();
        ytm.fetch_playlist_tracks_progressive(&browse_id, |batch, _| {
            tracks.extend(batch);
        })
        .await?;
        Ok(tracks.into_iter().map(AndroidTrack::from).collect())
    }

    /// Fetches a full artist page routed strictly by ID origin (WebDAV, Tidal, Qobuz, or YouTube Music).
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
        if is_tidal_id(&browse_id) {
            self.require_provider_enabled(CatalogProvider::Tidal)?;
            let page = self.current_tidal().fetch_artist_page(&browse_id).await?;
            return Ok(AndroidArtistPage::from(page));
        }
        if is_qobuz_id(&browse_id) {
            self.require_provider_enabled(CatalogProvider::Qobuz)?;
            let page = self.current_qobuz().fetch_artist_page(&browse_id).await?;
            return Ok(AndroidArtistPage::from(page));
        }
        if is_deezer_id(&browse_id) {
            self.require_provider_enabled(CatalogProvider::Deezer)?;
            let page = self.current_deezer().fetch_artist_page(&browse_id).await?;
            return Ok(AndroidArtistPage::from(page));
        }
        self.require_provider_enabled(CatalogProvider::YouTubeMusic)?;
        let ytm = self.current_ytm();
        let page = ytm.fetch_artist_page(&browse_id).await?;
        Ok(AndroidArtistPage::from(page))
    }

    /// Resolves an artist name strictly on the active signed-in provider.
    pub async fn resolve_artist_browse_id(
        &self,
        name: String,
    ) -> Result<Option<String>, SonataAndroidError> {
        let id = match self.require_active_signed_in_provider()? {
            CatalogProvider::YouTubeMusic => {
                self.current_ytm().resolve_artist_browse_id(&name).await?
            }
            CatalogProvider::Tidal => self.current_tidal().resolve_artist_browse_id(&name).await?,
            CatalogProvider::Qobuz => self.current_qobuz().resolve_artist_browse_id(&name).await?,
            CatalogProvider::Deezer => {
                self.current_deezer()
                    .resolve_artist_browse_id(&name)
                    .await?
            }
        };
        Ok(id)
    }

    /// Resolves an artist name and fetches its full `AndroidArtistPage` strictly on the active signed-in provider.
    pub async fn fetch_artist_by_name(
        &self,
        name: String,
    ) -> Result<AndroidArtistPage, SonataAndroidError> {
        let page = match self.require_active_signed_in_provider()? {
            CatalogProvider::YouTubeMusic => self.current_ytm().fetch_artist_by_name(&name).await?,
            CatalogProvider::Tidal => self.current_tidal().fetch_artist_by_name(&name).await?,
            CatalogProvider::Qobuz => self.current_qobuz().fetch_artist_by_name(&name).await?,
            CatalogProvider::Deezer => self.current_deezer().fetch_artist_by_name(&name).await?,
        };
        Ok(AndroidArtistPage::from(page))
    }

    /// Resolves an album title + artist name strictly on the active signed-in provider.
    pub async fn resolve_album_browse_id(
        &self,
        album_name: String,
        artist_name: String,
    ) -> Result<Option<String>, SonataAndroidError> {
        let id = match self.require_active_signed_in_provider()? {
            CatalogProvider::YouTubeMusic => {
                self.current_ytm()
                    .resolve_album_browse_id(&album_name, &artist_name)
                    .await?
            }
            CatalogProvider::Tidal => {
                self.current_tidal()
                    .resolve_album_browse_id(&album_name, &artist_name)
                    .await?
            }
            CatalogProvider::Qobuz => {
                self.current_qobuz()
                    .resolve_album_browse_id(&album_name, &artist_name)
                    .await?
            }
            CatalogProvider::Deezer => {
                self.current_deezer()
                    .resolve_album_browse_id(&album_name, &artist_name)
                    .await?
            }
        };
        Ok(id)
    }

    /// Fetches personalized radio & mix shelves strictly from the active signed-in provider.
    pub async fn fetch_radio_mixes(&self) -> Result<Vec<AndroidHomeShelf>, SonataAndroidError> {
        let shelves = match self.require_active_signed_in_provider()? {
            CatalogProvider::YouTubeMusic => self.current_ytm().fetch_radio_mixes().await?,
            CatalogProvider::Tidal => self.current_tidal().fetch_radio_mixes().await?,
            CatalogProvider::Qobuz => self.current_qobuz().fetch_radio_mixes().await?,
            CatalogProvider::Deezer => self.current_deezer().fetch_radio_mixes().await?,
        };
        Ok(shelves.into_iter().map(AndroidHomeShelf::from).collect())
    }

    /// Fetches saved/favorite albums strictly from the active signed-in provider.
    pub async fn fetch_saved_albums(&self) -> Result<Vec<AndroidHomeCard>, SonataAndroidError> {
        let active = self.current_active_provider();
        if !self.is_provider_signed_in(active) {
            return Ok(Vec::new());
        }
        let cards = match active {
            CatalogProvider::YouTubeMusic => Vec::new(),
            CatalogProvider::Tidal => self.current_tidal().fetch_saved_albums().await?,
            CatalogProvider::Qobuz => self.current_qobuz().fetch_saved_albums().await?,
            CatalogProvider::Deezer => self.current_deezer().fetch_saved_albums().await?,
        };
        Ok(cards.into_iter().map(AndroidHomeCard::from).collect())
    }

    /// Fetches followed/favorite artists strictly from the active signed-in provider.
    pub async fn fetch_followed_artists(&self) -> Result<Vec<AndroidHomeCard>, SonataAndroidError> {
        let active = self.current_active_provider();
        if !self.is_provider_signed_in(active) {
            return Ok(Vec::new());
        }
        let cards = match active {
            CatalogProvider::YouTubeMusic => self.current_ytm().fetch_followed_artists().await?,
            CatalogProvider::Tidal => self.current_tidal().fetch_followed_artists().await?,
            CatalogProvider::Qobuz => self.current_qobuz().fetch_followed_artists().await?,
            CatalogProvider::Deezer => self.current_deezer().fetch_followed_artists().await?,
        };
        Ok(cards.into_iter().map(AndroidHomeCard::from).collect())
    }

    /// Fetches remote listening history when the active signed-in provider supports it (YouTube Music, Deezer).
    pub async fn fetch_listening_history(&self) -> Result<Vec<AndroidTrack>, SonataAndroidError> {
        let active = self.current_active_provider();
        if !self.is_provider_signed_in(active) {
            return Ok(Vec::new());
        }
        match active {
            CatalogProvider::YouTubeMusic => {
                let ytm = self.current_ytm();
                let tracks = ytm.fetch_listening_history().await?;
                Ok(tracks.into_iter().map(AndroidTrack::from).collect())
            }
            CatalogProvider::Deezer => {
                let tracks = self.current_deezer().fetch_listening_history().await?;
                Ok(tracks.into_iter().map(AndroidTrack::from).collect())
            }
            CatalogProvider::Tidal | CatalogProvider::Qobuz => Ok(Vec::new()),
        }
    }

    /// Removes `video_id` from YouTube Music listening history only when YTM is active, signed in, and ID is YTM-native.
    pub async fn remove_from_listening_history(
        &self,
        video_id: String,
    ) -> Result<bool, SonataAndroidError> {
        if !self.is_provider_enabled(CatalogProvider::YouTubeMusic) {
            return Ok(false);
        }
        let trimmed = video_id.trim();
        if !is_valid_ytm_video_id(trimmed) {
            return Ok(false);
        }
        let ytm = self.current_ytm();
        Ok(ytm.remove_from_listening_history(trimmed).await?)
    }

    /// Finds an explicit counterpart track only when YTM is active, signed in, and the track is YTM-native.
    pub async fn resolve_explicit_counterpart(&self, track: AndroidTrack) -> Option<AndroidTrack> {
        if !self.is_provider_enabled(CatalogProvider::YouTubeMusic) {
            return None;
        }
        let core_track: Track = track.into();
        if !core_track.is_ytm_native() {
            return None;
        }
        let ytm = self.current_ytm();
        ytm.resolve_explicit_counterpart(&core_track)
            .await
            .map(AndroidTrack::from)
    }

    /// Fetches personalized radio / up-next tracks strictly from the active signed-in provider (never cross-provider).
    pub async fn fetch_radio_queue(
        &self,
        video_id: String,
    ) -> Result<Vec<AndroidTrack>, SonataAndroidError> {
        let trimmed = video_id.trim();
        if is_tidal_id(trimmed) {
            if !self.is_provider_enabled(CatalogProvider::Tidal) {
                return Ok(Vec::new());
            }
            let tracks = self.current_tidal().fetch_radio_queue(trimmed).await?;
            return Ok(tracks.into_iter().map(AndroidTrack::from).collect());
        }
        if is_qobuz_id(trimmed) {
            if !self.is_provider_enabled(CatalogProvider::Qobuz) {
                return Ok(Vec::new());
            }
            let tracks = self.current_qobuz().fetch_radio_queue(trimmed).await?;
            return Ok(tracks.into_iter().map(AndroidTrack::from).collect());
        }
        if is_deezer_id(trimmed) {
            if !self.is_provider_enabled(CatalogProvider::Deezer) {
                return Ok(Vec::new());
            }
            let tracks = self.current_deezer().fetch_radio_queue(trimmed).await?;
            return Ok(tracks.into_iter().map(AndroidTrack::from).collect());
        }
        if !self.is_provider_enabled(CatalogProvider::YouTubeMusic)
            || !is_valid_ytm_video_id(trimmed)
        {
            return Ok(Vec::new());
        }
        let ytm = self.current_ytm();
        let tracks = ytm.fetch_radio_queue(trimmed).await?;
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
        if seed_video_ids.iter().any(|id| is_tidal_id(id))
            || playlist_id.as_deref().is_some_and(is_tidal_id)
        {
            if !self.is_provider_enabled(CatalogProvider::Tidal) {
                return Ok(Vec::new());
            }
            let tracks = self
                .current_tidal()
                .fetch_endless_radio_queue(
                    &seed_video_ids,
                    playlist_id.as_deref(),
                    &exclude_video_ids,
                    &preferred_artists,
                )
                .await?;
            return Ok(tracks.into_iter().map(AndroidTrack::from).collect());
        }
        if seed_video_ids.iter().any(|id| is_qobuz_id(id))
            || playlist_id.as_deref().is_some_and(is_qobuz_id)
        {
            if !self.is_provider_enabled(CatalogProvider::Qobuz) {
                return Ok(Vec::new());
            }
            let tracks = self
                .current_qobuz()
                .fetch_endless_radio_queue(
                    &seed_video_ids,
                    playlist_id.as_deref(),
                    &exclude_video_ids,
                    &preferred_artists,
                )
                .await?;
            return Ok(tracks.into_iter().map(AndroidTrack::from).collect());
        }
        if seed_video_ids.iter().any(|id| is_deezer_id(id))
            || playlist_id.as_deref().is_some_and(is_deezer_id)
        {
            if !self.is_provider_enabled(CatalogProvider::Deezer) {
                return Ok(Vec::new());
            }
            let tracks = self
                .current_deezer()
                .fetch_endless_radio_queue(
                    &seed_video_ids,
                    playlist_id.as_deref(),
                    &exclude_video_ids,
                    &preferred_artists,
                )
                .await?;
            return Ok(tracks.into_iter().map(AndroidTrack::from).collect());
        }
        if !self.is_provider_enabled(CatalogProvider::YouTubeMusic) {
            return Ok(Vec::new());
        }
        let ytm = self.current_ytm();
        let tracks = ytm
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
