//! Unified multi-provider catalog session shared by Desktop, TUI, and Android.
//!
//! 1. **Active Provider & Strict Isolation (`CatalogSession`)**: Routes YouTube Music, Tidal,
//!    Qobuz, and Deezer through [`CatalogProviderAdapter`] alongside [`ActiveProviderStore`].
//!    Inactive or signed-out catalog providers are strictly isolated across browse, search,
//!    library, stream, telemetry, and mutation calls.
//! 2. **Centralized Target Resolution**: `provider_from_catalog_id`, `resolve_enabled_target`,
//!    and `resolve_browse_target` eliminate repeated 4-provider prefix dispatch boilerplate.
//! 3. **Native Sign-In Flows**: Exposes Tidal PKCE/Device OAuth2, Qobuz credentials/token,
//!    Deezer ARL, and YouTube Music client updates with atomic `0o600` persistence.

use super::adapter::CatalogProviderAdapter;
use super::{
    AccountProfile, ActiveProviderState, ActiveProviderStore, ArtistPage, ExploreFeed, HomeCard,
    HomeShelf, MoodChip, ProviderAccountStatus, ProviderCapabilities,
};
use crate::auth::ExtractedCookies;
use crate::cache::CacheDb;
use crate::error::CoreError;
use crate::paths::CorePaths;
use crate::providers::deezer::DeezerClient;
use crate::providers::hifi::ResolvedStream;
use crate::providers::qobuz::QobuzClient;
use crate::providers::tidal::{
    TidalClient, TidalDeviceAuthPollOutcome, TidalDeviceAuthSession, TidalPkceAuthStart,
};
use crate::providers::ytmusic::{AlbumDetail, YtMusicClient};
use crate::providers::{
    is_deezer_id, is_qobuz_id, is_tidal_id, is_valid_ytm_video_id, parse_deezer_track_id,
    parse_qobuz_track_id, parse_tidal_track_id, CatalogProvider, Playlist, StreamQualityTier,
    Track,
};
use anyhow::{anyhow, Result};
use reqwest::Client;
use std::sync::{Arc, RwLock};

/// Classifies a catalog ID by its provider namespace prefix (`tidal:`, `qobuz:`, `deezer:`),
/// returning `None` for unprefixed IDs.
pub fn provider_from_catalog_id(id: &str) -> Option<CatalogProvider> {
    let trimmed = id.trim();
    if is_tidal_id(trimmed) {
        Some(CatalogProvider::Tidal)
    } else if is_qobuz_id(trimmed) {
        Some(CatalogProvider::Qobuz)
    } else if is_deezer_id(trimmed) {
        Some(CatalogProvider::Deezer)
    } else {
        None
    }
}

/// Injected adapter set backing [`CatalogSession`] for production or test doubles.
#[derive(Clone)]
pub struct CatalogAdapters {
    pub ytm: Arc<dyn CatalogProviderAdapter>,
    pub tidal: Arc<dyn CatalogProviderAdapter>,
    pub qobuz: Arc<dyn CatalogProviderAdapter>,
    pub deezer: Arc<dyn CatalogProviderAdapter>,
}

/// Unified multi-provider catalog facade shared by `sonata-gpui`, `sonata-tui`, and `sonata-android`.
#[derive(Clone)]
pub struct CatalogSession {
    http: Client,
    paths: CorePaths,
    cache_db: Option<CacheDb>,
    active_provider: Arc<RwLock<CatalogProvider>>,
    ytm: Arc<RwLock<YtMusicClient>>,
    tidal: TidalClient,
    qobuz: QobuzClient,
    deezer: DeezerClient,
    ytm_adapter: Arc<RwLock<Arc<dyn CatalogProviderAdapter>>>,
    tidal_adapter: Arc<dyn CatalogProviderAdapter>,
    qobuz_adapter: Arc<dyn CatalogProviderAdapter>,
    deezer_adapter: Arc<dyn CatalogProviderAdapter>,
    has_real_ytm: bool,
    language: Arc<RwLock<String>>,
    audio_quality: Arc<RwLock<StreamQualityTier>>,
    require_ytm_sign_in_for_browse: bool,
}

impl CatalogSession {
    /// Creates a new multi-provider catalog session backed by persisted provider sessions.
    pub fn new(
        http: Client,
        paths: CorePaths,
        ytm: YtMusicClient,
        cache_db: Option<CacheDb>,
        language: &str,
        audio_quality: StreamQualityTier,
    ) -> Self {
        let lang = language.trim().to_string();
        let active_initial = ActiveProviderStore::load(&paths);
        let tidal = TidalClient::new(http.clone(), paths.clone()).with_language(&lang);
        let qobuz = QobuzClient::new(http.clone(), paths.clone()).with_language(&lang);
        let deezer = DeezerClient::new(http.clone(), paths.clone()).with_language(&lang);

        let ytm_adapter: Arc<dyn CatalogProviderAdapter> = Arc::new(ytm.clone());
        let tidal_adapter: Arc<dyn CatalogProviderAdapter> = Arc::new(tidal.clone());
        let qobuz_adapter: Arc<dyn CatalogProviderAdapter> = Arc::new(qobuz.clone());
        let deezer_adapter: Arc<dyn CatalogProviderAdapter> = Arc::new(deezer.clone());

        let session = Self {
            http,
            paths,
            cache_db,
            active_provider: Arc::new(RwLock::new(active_initial)),
            ytm: Arc::new(RwLock::new(ytm)),
            tidal,
            qobuz,
            deezer,
            ytm_adapter: Arc::new(RwLock::new(ytm_adapter)),
            tidal_adapter,
            qobuz_adapter,
            deezer_adapter,
            has_real_ytm: true,
            language: Arc::new(RwLock::new(lang)),
            audio_quality: Arc::new(RwLock::new(audio_quality)),
            require_ytm_sign_in_for_browse: false,
        };

        session.fallback_active_provider_if_signed_out();
        session
    }

    /// Creates a `CatalogSession` backed by custom [`CatalogAdapters`] (useful for unit tests).
    pub fn from_adapters(
        paths: CorePaths,
        cache_db: Option<CacheDb>,
        language: &str,
        audio_quality: StreamQualityTier,
        adapters: CatalogAdapters,
    ) -> Self {
        let lang = language.trim().to_string();
        let http = crate::providers::build_http_client();
        let active_initial = ActiveProviderStore::load(&paths);
        let ytm =
            YtMusicClient::new(http.clone(), ExtractedCookies::default()).with_language(&lang);
        let tidal =
            TidalClient::with_session(http.clone(), paths.clone(), None, Default::default());
        let qobuz = QobuzClient::with_session(http.clone(), paths.clone(), None);
        let deezer = DeezerClient::with_session(http.clone(), paths.clone(), None);

        let session = Self {
            http,
            paths,
            cache_db,
            active_provider: Arc::new(RwLock::new(active_initial)),
            ytm: Arc::new(RwLock::new(ytm)),
            tidal,
            qobuz,
            deezer,
            ytm_adapter: Arc::new(RwLock::new(adapters.ytm)),
            tidal_adapter: adapters.tidal,
            qobuz_adapter: adapters.qobuz,
            deezer_adapter: adapters.deezer,
            has_real_ytm: false,
            language: Arc::new(RwLock::new(lang)),
            audio_quality: Arc::new(RwLock::new(audio_quality)),
            require_ytm_sign_in_for_browse: false,
        };

        session.fallback_active_provider_if_signed_out();
        session
    }

    /// Configures whether unauthenticated YouTube Music browse/search/radio calls require sign-in.
    ///
    /// Android enables strict signed-in gating (`true`), whereas Desktop and TUI allow
    /// anonymous YouTube Music browsing (`false`) when YouTube Music is the active provider.
    pub fn with_require_ytm_sign_in_for_browse(mut self, required: bool) -> Self {
        self.require_ytm_sign_in_for_browse = required;
        self
    }

    fn fallback_active_provider_if_signed_out(&self) {
        let current = self.active_provider();
        if !self.is_provider_signed_in(current) {
            if let Some(fallback) = self.first_signed_in_provider() {
                let _ = ActiveProviderStore::save(&self.paths, fallback);
                *self
                    .active_provider
                    .write()
                    .unwrap_or_else(|poisoned| poisoned.into_inner()) = fallback;
            }
        }
    }

    fn adapter(&self, provider: CatalogProvider) -> Arc<dyn CatalogProviderAdapter> {
        match provider {
            CatalogProvider::YouTubeMusic => Arc::clone(
                &self
                    .ytm_adapter
                    .read()
                    .unwrap_or_else(|poisoned| poisoned.into_inner()),
            ),
            CatalogProvider::Tidal => Arc::clone(&self.tidal_adapter),
            CatalogProvider::Qobuz => Arc::clone(&self.qobuz_adapter),
            CatalogProvider::Deezer => Arc::clone(&self.deezer_adapter),
        }
    }

    /// Returns the shared HTTP client.
    pub fn http(&self) -> &Client {
        &self.http
    }

    /// Returns the underlying `CorePaths`.
    pub fn paths(&self) -> &CorePaths {
        &self.paths
    }

    /// Returns a clone of the current `YtMusicClient`.
    pub fn ytm(&self) -> YtMusicClient {
        self.ytm
            .read()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .clone()
    }

    /// Replaces the active `YtMusicClient` (e.g. after browser sign-in or sign-out).
    pub fn set_ytm(&self, ytm: YtMusicClient) {
        {
            let mut guard = self
                .ytm
                .write()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            *guard = ytm.clone();
        }
        let mut adapter_guard = self
            .ytm_adapter
            .write()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        *adapter_guard = Arc::new(ytm);
    }

    /// Returns a clone of the native `TidalClient`.
    pub fn tidal(&self) -> TidalClient {
        self.tidal.clone()
    }

    /// Returns a clone of the native `QobuzClient`.
    pub fn qobuz(&self) -> QobuzClient {
        self.qobuz.clone()
    }

    /// Returns a clone of the native `DeezerClient`.
    pub fn deezer(&self) -> DeezerClient {
        self.deezer.clone()
    }

    /// Returns the currently selected primary catalog provider.
    pub fn active_provider(&self) -> CatalogProvider {
        *self
            .active_provider
            .read()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
    }

    /// Returns the currently configured streaming quality ceiling.
    pub fn audio_quality(&self) -> StreamQualityTier {
        *self
            .audio_quality
            .read()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
    }

    /// Updates the streaming quality ceiling across all providers.
    pub fn set_audio_quality(&self, tier: StreamQualityTier) {
        let mut guard = self
            .audio_quality
            .write()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        *guard = tier;
    }

    /// Updates the catalog language across all native providers.
    pub async fn set_language(&self, lang: &str) {
        {
            let mut guard = self
                .language
                .write()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            *guard = lang.to_string();
        }
        let ytm = self.adapter(CatalogProvider::YouTubeMusic);
        ytm.set_language(lang).await;
        self.tidal_adapter.set_language(lang).await;
        self.qobuz_adapter.set_language(lang).await;
        self.deezer_adapter.set_language(lang).await;
    }

    /// Returns whether `provider` currently holds an authenticated session.
    pub fn is_provider_signed_in(&self, provider: CatalogProvider) -> bool {
        self.adapter(provider).is_signed_in()
    }

    /// Returns whether the currently active provider is signed in.
    pub fn is_active_signed_in(&self) -> bool {
        self.is_provider_signed_in(self.active_provider())
    }

    /// Strict isolation gate: true ONLY when `provider` is the active provider AND signed in.
    pub fn is_provider_enabled(&self, provider: CatalogProvider) -> bool {
        self.active_provider() == provider && self.is_provider_signed_in(provider)
    }

    /// Returns true when `provider` is selected as the active catalog provider.
    pub fn is_provider_active(&self, provider: CatalogProvider) -> bool {
        self.active_provider() == provider
    }

    /// Strict isolation check returning `CoreError::AuthRequired` when `provider` is disabled.
    pub fn require_provider_enabled(&self, provider: CatalogProvider) -> Result<()> {
        if self.active_provider() != provider {
            return Err(CoreError::auth_required(format!(
                "{} is inactive while {} is selected",
                provider.display_name(),
                self.active_provider().display_name()
            ))
            .into());
        }
        if !self.is_provider_signed_in(provider) {
            return Err(CoreError::auth_required(format!(
                "Sign in to {} first",
                provider.display_name()
            ))
            .into());
        }
        Ok(())
    }

    /// Returns the active provider when signed in, or an auth-required error.
    pub fn require_active_signed_in_provider(&self) -> Result<CatalogProvider> {
        let active = self.active_provider();
        self.require_provider_enabled(active)?;
        Ok(active)
    }

    fn is_browse_enabled(&self, provider: CatalogProvider) -> bool {
        if provider == CatalogProvider::YouTubeMusic && !self.require_ytm_sign_in_for_browse {
            self.is_provider_active(provider)
        } else {
            self.is_provider_enabled(provider)
        }
    }

    fn require_browse_provider_enabled(&self, provider: CatalogProvider) -> Result<()> {
        if provider == CatalogProvider::YouTubeMusic && !self.require_ytm_sign_in_for_browse {
            if !self.is_provider_active(provider) {
                return Err(CoreError::auth_required(format!(
                    "{} is inactive while {} is selected",
                    provider.display_name(),
                    self.active_provider().display_name()
                ))
                .into());
            }
            return Ok(());
        }
        self.require_provider_enabled(provider)
    }

    fn require_active_browse_provider(&self) -> Result<CatalogProvider> {
        let active = self.active_provider();
        self.require_browse_provider_enabled(active)?;
        Ok(active)
    }

    /// Resolves `id` by provider prefix (defaulting to YouTube Music) and enforces strict isolation.
    pub fn resolve_enabled_target(&self, id: &str) -> Result<CatalogProvider> {
        let target = provider_from_catalog_id(id).unwrap_or(CatalogProvider::YouTubeMusic);
        self.require_provider_enabled(target)?;
        Ok(target)
    }

    fn resolve_browse_target(&self, id: &str) -> Result<CatalogProvider> {
        let target = provider_from_catalog_id(id).unwrap_or(CatalogProvider::YouTubeMusic);
        self.require_browse_provider_enabled(target)?;
        Ok(target)
    }

    /// Returns the first signed-in provider in deterministic order.
    pub fn first_signed_in_provider(&self) -> Option<CatalogProvider> {
        [
            CatalogProvider::YouTubeMusic,
            CatalogProvider::Deezer,
            CatalogProvider::Tidal,
            CatalogProvider::Qobuz,
        ]
        .into_iter()
        .find(|p| self.is_provider_signed_in(*p))
    }

    /// Builds a snapshot of the active provider, its capabilities, and all 4 provider account statuses.
    pub fn active_provider_state(
        &self,
        ytm_profile: Option<AccountProfile>,
    ) -> ActiveProviderState {
        let active_provider = self.active_provider();
        let capabilities = ProviderCapabilities::for_provider(active_provider);
        let accounts = vec![
            ProviderAccountStatus {
                provider: CatalogProvider::YouTubeMusic,
                signed_in: self.is_provider_signed_in(CatalogProvider::YouTubeMusic),
                profile: ytm_profile
                    .or_else(|| self.adapter(CatalogProvider::YouTubeMusic).cached_profile()),
            },
            ProviderAccountStatus {
                provider: CatalogProvider::Deezer,
                signed_in: self.is_provider_signed_in(CatalogProvider::Deezer),
                profile: self.deezer_adapter.cached_profile(),
            },
            ProviderAccountStatus {
                provider: CatalogProvider::Tidal,
                signed_in: self.is_provider_signed_in(CatalogProvider::Tidal),
                profile: self.tidal_adapter.cached_profile(),
            },
            ProviderAccountStatus {
                provider: CatalogProvider::Qobuz,
                signed_in: self.is_provider_signed_in(CatalogProvider::Qobuz),
                profile: self.qobuz_adapter.cached_profile(),
            },
        ];
        ActiveProviderState {
            active_provider,
            capabilities,
            accounts,
        }
    }

    /// Persists and switches the active catalog provider atomically (`0o600`).
    pub async fn set_active_provider(
        &self,
        target: CatalogProvider,
        ytm_profile: Option<AccountProfile>,
    ) -> Result<ActiveProviderState> {
        let paths = self.paths.clone();
        tokio::task::spawn_blocking(move || ActiveProviderStore::save(&paths, target))
            .await
            .map_err(|err| anyhow!("Could not persist active provider selection: {err}"))??;
        {
            let mut guard = self
                .active_provider
                .write()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            *guard = target;
        }
        Ok(self.active_provider_state(ytm_profile))
    }

    /// Signs out `target` without disturbing other connected providers, falling back to another
    /// signed-in provider when `target` was active.
    pub async fn sign_out_provider(
        &self,
        target: CatalogProvider,
        ytm_profile: Option<AccountProfile>,
    ) -> ActiveProviderState {
        if target == CatalogProvider::YouTubeMusic {
            let paths = self.paths.clone();
            let _ = tokio::task::spawn_blocking(move || {
                let _ = ExtractedCookies::clear_saved_ytm_header(&paths);
            })
            .await;
            if self.has_real_ytm {
                let lang = self
                    .language
                    .read()
                    .unwrap_or_else(|poisoned| poisoned.into_inner())
                    .clone();
                let anon_ytm = YtMusicClient::new(self.http.clone(), ExtractedCookies::default())
                    .with_language(&lang);
                self.set_ytm(anon_ytm);
            } else {
                self.adapter(CatalogProvider::YouTubeMusic)
                    .clear_session()
                    .await;
            }
        } else {
            self.adapter(target).clear_session().await;
        }

        if let Some(db) = self.cache_db.clone() {
            let _ = tokio::task::spawn_blocking(move || {
                db.clear_stream_cache();
            })
            .await;
        }

        if self.active_provider() == target {
            if let Some(remaining) = self.first_signed_in_provider() {
                self.persist_active_provider(remaining).await;
            }
        }

        let effective_ytm_profile = if target == CatalogProvider::YouTubeMusic {
            None
        } else {
            ytm_profile
        };
        self.active_provider_state(effective_ytm_profile)
    }

    pub fn start_tidal_pkce_auth(&self) -> Result<TidalPkceAuthStart> {
        self.tidal.start_pkce_auth()
    }

    pub async fn complete_tidal_pkce_auth(
        &self,
        redirect_url_or_code: &str,
        code_verifier: &str,
        client_unique_key: &str,
    ) -> Result<AccountProfile> {
        let profile = self
            .tidal
            .complete_pkce_auth(redirect_url_or_code, code_verifier, client_unique_key)
            .await?;
        self.persist_active_provider(CatalogProvider::Tidal).await;
        Ok(profile)
    }

    pub async fn start_tidal_device_auth(&self) -> Result<TidalDeviceAuthSession> {
        self.tidal.start_device_auth().await
    }

    pub async fn poll_tidal_device_auth(
        &self,
        device_code: &str,
    ) -> Result<TidalDeviceAuthPollOutcome> {
        let outcome = self.tidal.poll_device_auth(device_code).await?;
        if matches!(outcome, TidalDeviceAuthPollOutcome::Authorized(_)) {
            self.persist_active_provider(CatalogProvider::Tidal).await;
        }
        Ok(outcome)
    }

    pub async fn sign_in_qobuz_credentials(
        &self,
        email_or_username: &str,
        password: &str,
    ) -> Result<AccountProfile> {
        let profile = self
            .qobuz
            .sign_in_with_credentials(email_or_username, password)
            .await?;
        self.persist_active_provider(CatalogProvider::Qobuz).await;
        Ok(profile)
    }

    pub async fn sign_in_qobuz_token(&self, user_auth_token: &str) -> Result<AccountProfile> {
        let profile = self.qobuz.sign_in_with_token(user_auth_token).await?;
        self.persist_active_provider(CatalogProvider::Qobuz).await;
        Ok(profile)
    }

    pub async fn sign_in_deezer_arl(&self, raw_arl: &str) -> Result<AccountProfile> {
        let profile = self.deezer.sign_in_with_arl(raw_arl).await?;
        self.persist_active_provider(CatalogProvider::Deezer).await;
        Ok(profile)
    }

    async fn persist_active_provider(&self, target: CatalogProvider) {
        let paths = self.paths.clone();
        let _ =
            tokio::task::spawn_blocking(move || ActiveProviderStore::save(&paths, target)).await;
        let mut guard = self
            .active_provider
            .write()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        *guard = target;
    }

    pub async fn fetch_account_profile(&self) -> Result<Option<AccountProfile>> {
        let active = self.active_provider();
        if !self.is_provider_signed_in(active) {
            return Ok(None);
        }
        let profile = self.adapter(active).fetch_account_profile().await?;
        Ok(Some(profile))
    }

    pub async fn fetch_library_playlists(&self) -> Result<Vec<Playlist>> {
        let active = self.active_provider();
        if !self.is_provider_signed_in(active) {
            return Ok(Vec::new());
        }
        self.adapter(active).fetch_library_playlists().await
    }

    pub async fn fetch_saved_albums(&self) -> Result<Vec<HomeCard>> {
        let active = self.active_provider();
        if !self.is_provider_signed_in(active) {
            return Ok(Vec::new());
        }
        self.adapter(active).fetch_saved_albums().await
    }

    pub async fn fetch_followed_artists(&self) -> Result<Vec<HomeCard>> {
        let active = self.active_provider();
        if !self.is_provider_signed_in(active) {
            return Ok(Vec::new());
        }
        self.adapter(active).fetch_followed_artists().await
    }

    pub async fn fetch_home_with_chips(
        &self,
        mood_params: Option<&str>,
    ) -> Result<(Vec<MoodChip>, Vec<HomeShelf>)> {
        let active = self.require_active_browse_provider()?;
        let clean = mood_params.map(str::trim).filter(|p| !p.is_empty());
        self.adapter(active).fetch_home_with_chips(clean).await
    }

    pub async fn fetch_home_mood_chips(&self) -> Result<Vec<MoodChip>> {
        let active = self.require_active_browse_provider()?;
        self.adapter(active).fetch_home_mood_chips().await
    }

    pub async fn fetch_home_feed(&self) -> Result<Vec<HomeShelf>> {
        let active = self.require_active_browse_provider()?;
        self.adapter(active).fetch_home_feed().await
    }

    pub async fn fetch_explore_feed(&self) -> Result<ExploreFeed> {
        let active = self.require_active_browse_provider()?;
        self.adapter(active).fetch_explore_feed().await
    }

    pub async fn fetch_mood_category(
        &self,
        browse_id: &str,
        params: &str,
    ) -> Result<Vec<HomeShelf>> {
        let target = provider_from_catalog_id(browse_id)
            .or_else(|| provider_from_catalog_id(params))
            .unwrap_or_else(|| self.active_provider());
        self.require_browse_provider_enabled(target)?;
        self.adapter(target)
            .fetch_mood_category(browse_id, params)
            .await
    }

    pub async fn fetch_radio_mixes(&self) -> Result<Vec<HomeShelf>> {
        let active = self.require_active_browse_provider()?;
        self.adapter(active).fetch_radio_mixes().await
    }

    pub async fn fetch_listening_history(&self) -> Result<Vec<Track>> {
        let active = self.active_provider();
        if !self.is_provider_signed_in(active) {
            return Ok(Vec::new());
        }
        self.adapter(active).fetch_listening_history().await
    }

    /// Removes `video_id` from YouTube Music listening history only when YTM is active,
    /// signed in, and `video_id` is a valid YouTube Music video ID.
    pub async fn remove_from_listening_history(&self, video_id: &str) -> Result<bool> {
        if !self.is_provider_enabled(CatalogProvider::YouTubeMusic) {
            return Ok(false);
        }
        let trimmed = video_id.trim();
        if !is_valid_ytm_video_id(trimmed) {
            return Ok(false);
        }
        self.ytm().remove_from_listening_history(trimmed).await
    }

    /// Finds an explicit counterpart track only when YTM is active, signed in, and the track is YTM-native.
    pub async fn resolve_explicit_counterpart(&self, track: &Track) -> Option<Track> {
        if !self.is_provider_enabled(CatalogProvider::YouTubeMusic) || !track.is_ytm_native() {
            return None;
        }
        self.ytm().resolve_explicit_counterpart(track).await
    }

    pub async fn search_songs(&self, query: &str) -> Result<Vec<Track>> {
        let active = self.require_active_browse_provider()?;
        self.adapter(active).search_songs(query).await
    }

    /// Returns songs and navigable cards from the same active catalog.
    pub async fn search_catalog(&self, query: &str) -> Result<HomeShelf> {
        let active = self.require_active_browse_provider()?;
        self.adapter(active).search_catalog(query.trim()).await
    }

    pub async fn fetch_collection_tracks(&self, browse_id: &str) -> Result<Vec<Track>> {
        let target = self.resolve_browse_target(browse_id)?;
        self.adapter(target)
            .fetch_collection_tracks(browse_id)
            .await
    }

    pub async fn fetch_album_detail(
        &self,
        browse_id: &str,
        fallback_title: Option<&str>,
        fallback_subtitle: Option<&str>,
        fallback_cover: Option<&str>,
    ) -> Result<AlbumDetail> {
        let target = self.resolve_browse_target(browse_id)?;
        if let Some(detail) = self.adapter(target).fetch_album_detail(browse_id).await? {
            return Ok(detail);
        }

        let tracks = self.fetch_collection_tracks(browse_id).await?;
        let saved_albums = self.fetch_saved_albums().await.unwrap_or_default();
        let saved = saved_albums.iter().any(|card| card.id == browse_id);
        let first = tracks.first();
        let title = fallback_title
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_string)
            .or_else(|| first.map(|t| t.album.clone()).filter(|s| !s.is_empty()))
            .unwrap_or_else(|| browse_id.to_string());
        let artist = first.map(|t| t.artist.clone()).unwrap_or_default();
        let subtitle = fallback_subtitle
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_string)
            .unwrap_or_else(|| artist.clone());
        let cover_url = fallback_cover
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_string)
            .or_else(|| first.and_then(|t| t.thumbnail_url.clone()));
        let total_secs: u64 = tracks.iter().filter_map(|t| t.duration_secs).sum();
        let duration_text = (total_secs > 0).then(|| {
            let mins = total_secs / 60;
            format!("{mins} min")
        });
        let artists = if artist.is_empty() {
            Vec::new()
        } else {
            vec![(artist, None)]
        };
        Ok(AlbumDetail {
            id: browse_id.to_string(),
            title,
            subtitle,
            release_type: "Album".to_string(),
            year: None,
            duration_text,
            cover_url,
            artists,
            tracks,
            other_versions: Vec::new(),
            playlist_id: Some(browse_id.to_string()),
            saved,
        })
    }

    pub async fn fetch_artist_page(&self, browse_id: &str) -> Result<ArtistPage> {
        let target = self.resolve_browse_target(browse_id)?;
        self.adapter(target).fetch_artist_page(browse_id).await
    }

    pub async fn resolve_artist_browse_id(&self, name: &str) -> Result<Option<String>> {
        let active = self.require_active_browse_provider()?;
        self.adapter(active).resolve_artist_browse_id(name).await
    }

    pub async fn fetch_artist_by_name(&self, name: &str) -> Result<ArtistPage> {
        let active = self.require_active_browse_provider()?;
        self.adapter(active).fetch_artist_by_name(name).await
    }

    pub async fn resolve_album_browse_id(
        &self,
        album_name: &str,
        artist_name: &str,
    ) -> Result<Option<String>> {
        let active = self.require_active_browse_provider()?;
        self.adapter(active)
            .resolve_album_browse_id(album_name, artist_name)
            .await
    }

    pub async fn fetch_radio_queue(&self, track_id: &str) -> Result<Vec<Track>> {
        let trimmed = track_id.trim();
        let target = match provider_from_catalog_id(trimmed) {
            Some(provider) => {
                if !self.is_provider_enabled(provider) {
                    return Ok(Vec::new());
                }
                provider
            }
            None => {
                if !self.is_browse_enabled(CatalogProvider::YouTubeMusic)
                    || !is_valid_ytm_video_id(trimmed)
                {
                    return Ok(Vec::new());
                }
                CatalogProvider::YouTubeMusic
            }
        };
        self.adapter(target).fetch_radio_queue(trimmed).await
    }

    pub async fn fetch_endless_radio_queue(
        &self,
        seed_ids: &[String],
        playlist_id: Option<&str>,
        exclude_ids: &[String],
        preferred_artists: &[String],
    ) -> Result<Vec<Track>> {
        let target = seed_ids
            .iter()
            .find_map(|id| provider_from_catalog_id(id))
            .or_else(|| playlist_id.and_then(provider_from_catalog_id))
            .unwrap_or(CatalogProvider::YouTubeMusic);
        if !self.is_browse_enabled(target) {
            return Ok(Vec::new());
        }
        self.adapter(target)
            .fetch_endless_radio_queue(seed_ids, playlist_id, exclude_ids, preferred_artists)
            .await
    }

    pub async fn set_like_status(&self, track_id: &str, liked: bool) -> Result<()> {
        let trimmed = track_id.trim();
        let target = self.resolve_enabled_target(trimmed)?;
        ensure_track_id_matches_provider(target, trimmed)?;
        self.adapter(target).set_like_status(trimmed, liked).await
    }

    /// Sets or clears the YouTube Music dislike signal strictly when YTM is active and signed in.
    pub async fn set_dislike_status(&self, track_id: &str, disliked: bool) -> Result<()> {
        if self.active_provider() != CatalogProvider::YouTubeMusic {
            return Ok(());
        }
        self.require_provider_enabled(CatalogProvider::YouTubeMusic)?;
        self.adapter(CatalogProvider::YouTubeMusic)
            .set_dislike_status(track_id.trim(), disliked)
            .await
    }

    pub async fn set_artist_subscription(&self, channel_id: &str, subscribed: bool) -> Result<()> {
        let trimmed = channel_id.trim();
        let target = match provider_from_catalog_id(trimmed) {
            Some(provider) => {
                self.require_provider_enabled(provider)?;
                provider
            }
            None => self.require_active_signed_in_provider()?,
        };
        self.adapter(target)
            .set_artist_subscription(trimmed, subscribed)
            .await
    }

    pub async fn set_album_saved(&self, album_id: &str, saved: bool) -> Result<()> {
        let trimmed = album_id.trim();
        let target = self.resolve_enabled_target(trimmed)?;
        self.adapter(target).set_album_saved(trimmed, saved).await
    }

    pub async fn set_playlist_saved(&self, playlist_id: &str, saved: bool) -> Result<()> {
        let trimmed = playlist_id.trim();
        let target = self.resolve_enabled_target(trimmed)?;
        self.adapter(target)
            .set_playlist_saved(trimmed, saved)
            .await
    }

    pub async fn create_playlist(
        &self,
        title: &str,
        description: &str,
        track_ids: &[String],
    ) -> Result<String> {
        let target = self.require_active_signed_in_provider()?;
        if !track_ids.is_empty() {
            ensure_track_ids_match_provider(target, track_ids)?;
        }
        self.adapter(target)
            .create_playlist(title, description, track_ids)
            .await
    }

    pub async fn add_tracks_to_playlist(
        &self,
        playlist_id: &str,
        track_ids: &[String],
    ) -> Result<()> {
        let target = self.resolve_enabled_target(playlist_id)?;
        ensure_track_ids_match_provider(target, track_ids)?;
        self.adapter(target)
            .add_tracks_to_playlist(playlist_id, track_ids)
            .await
    }

    pub async fn remove_track_from_playlist(
        &self,
        playlist_id: &str,
        track_id: &str,
        set_video_id: Option<&str>,
    ) -> Result<()> {
        let target = self.resolve_enabled_target(playlist_id)?;
        self.adapter(target)
            .remove_track_from_playlist(playlist_id, track_id, set_video_id)
            .await
    }

    pub async fn edit_playlist_metadata(
        &self,
        playlist_id: &str,
        title: Option<&str>,
        description: Option<&str>,
        privacy: Option<&str>,
    ) -> Result<()> {
        let target = self.resolve_enabled_target(playlist_id)?;
        self.adapter(target)
            .edit_playlist_metadata(playlist_id, title, description, privacy)
            .await
    }

    pub async fn delete_playlist(&self, playlist_id: &str) -> Result<()> {
        let target = self.resolve_enabled_target(playlist_id)?;
        self.adapter(target).delete_playlist(playlist_id).await
    }

    /// Uploads a custom playlist cover image strictly when YouTube Music is active and signed in.
    pub async fn upload_playlist_cover(
        &self,
        playlist_id: &str,
        image_bytes: &[u8],
        mime_type: &str,
    ) -> Result<()> {
        self.require_provider_enabled(CatalogProvider::YouTubeMusic)?;
        self.ytm()
            .upload_playlist_cover(playlist_id, image_bytes, mime_type)
            .await
    }

    /// Reports playback start telemetry strictly to the active signed-in provider (`YouTubeMusic` or `Deezer`).
    pub async fn report_playback(
        &self,
        track_id: &str,
        playlist_id: Option<&str>,
        duration_secs: Option<u64>,
    ) -> Result<()> {
        let trimmed = track_id.trim();
        let active = self.active_provider();
        if !self.is_provider_signed_in(active) {
            return Ok(());
        }
        let valid_for_active = match active {
            CatalogProvider::YouTubeMusic => is_valid_ytm_video_id(trimmed),
            CatalogProvider::Deezer => is_deezer_id(trimmed),
            CatalogProvider::Tidal | CatalogProvider::Qobuz => false,
        };
        if !valid_for_active {
            return Ok(());
        }
        self.adapter(active)
            .report_playback(trimmed, playlist_id, duration_secs)
            .await
    }

    /// Reports real accumulated listening duration strictly to the active signed-in provider (`YouTubeMusic`).
    pub async fn report_watchtime(
        &self,
        track_id: &str,
        listened_secs: u64,
        duration_secs: Option<u64>,
    ) -> Result<()> {
        let trimmed = track_id.trim();
        let active = self.active_provider();
        if !self.is_provider_signed_in(active) {
            return Ok(());
        }
        let valid_for_active = match active {
            CatalogProvider::YouTubeMusic => is_valid_ytm_video_id(trimmed),
            CatalogProvider::Deezer | CatalogProvider::Tidal | CatalogProvider::Qobuz => false,
        };
        if !valid_for_active {
            return Ok(());
        }
        self.adapter(active)
            .report_watchtime(trimmed, listened_secs, duration_secs)
            .await
    }

    /// Resolves a native Tidal, Qobuz, or Deezer stream strictly when that provider is active and signed in.
    ///
    /// Returns `Ok(None)` for non-native-provider IDs (YouTube Music, local, self-hosted, extensions).
    pub async fn resolve_native_provider_stream(
        &self,
        track_id: &str,
        quality_override: Option<StreamQualityTier>,
    ) -> Result<Option<ResolvedStream>> {
        let Some(provider) = provider_from_catalog_id(track_id) else {
            return Ok(None);
        };
        self.require_provider_enabled(provider)?;
        let quality = quality_override.unwrap_or_else(|| self.audio_quality());
        self.adapter(provider)
            .resolve_native_stream(track_id, quality)
            .await
    }

    /// Returns the canonical Liked Songs collection ID for the active provider.
    pub fn active_liked_collection_id(&self) -> &'static str {
        self.active_provider().liked_playlist_id()
    }
}

fn ensure_track_id_matches_provider(provider: CatalogProvider, raw: &str) -> Result<()> {
    let trimmed = raw.trim();
    let valid = match provider {
        CatalogProvider::YouTubeMusic => {
            provider_from_catalog_id(trimmed).is_none() && is_valid_ytm_video_id(trimmed)
        }
        CatalogProvider::Deezer => parse_deezer_track_id(trimmed).is_some(),
        CatalogProvider::Tidal => parse_tidal_track_id(trimmed).is_some(),
        CatalogProvider::Qobuz => parse_qobuz_track_id(trimmed).is_some(),
    };
    if !valid {
        return Err(anyhow!(
            "Track `{trimmed}` does not belong to {}",
            provider.display_name()
        ));
    }
    Ok(())
}

fn ensure_track_ids_match_provider(provider: CatalogProvider, track_ids: &[String]) -> Result<()> {
    for raw in track_ids {
        ensure_track_id_matches_provider(provider, raw)?;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::providers::catalog::adapter::BoxFuture;
    use crate::providers::ProviderSource;
    use std::sync::atomic::{AtomicBool, Ordering};
    use std::sync::Mutex;
    use std::time::{SystemTime, UNIX_EPOCH};

    struct InMemoryFakeAdapter {
        provider: CatalogProvider,
        signed_in: AtomicBool,
        profile: Mutex<Option<AccountProfile>>,
        calls: Mutex<Vec<String>>,
    }

    impl InMemoryFakeAdapter {
        fn new(provider: CatalogProvider, signed_in: bool) -> Arc<Self> {
            Arc::new(Self {
                provider,
                signed_in: AtomicBool::new(signed_in),
                profile: Mutex::new(signed_in.then(|| AccountProfile {
                    name: format!("{} User", provider.display_name()),
                    email: None,
                    handle: None,
                    avatar_url: None,
                })),
                calls: Mutex::new(Vec::new()),
            })
        }

        fn record(&self, label: impl Into<String>) {
            self.calls.lock().unwrap().push(label.into());
        }

        fn take_calls(&self) -> Vec<String> {
            std::mem::take(&mut *self.calls.lock().unwrap())
        }

        fn sample_track(&self, id: &str) -> Track {
            Track {
                id: id.to_string(),
                title: format!("Track {id}"),
                artist: format!("{} Artist", self.provider.display_name()),
                album: "Sample Album".to_string(),
                duration_secs: Some(200),
                thumbnail_url: None,
                source: self.provider.provider_source(),
                audio_badge: None,
                set_video_id: None,
                liked: false,
                album_id: None,
                is_explicit: false,
            }
        }
    }

    impl CatalogProviderAdapter for InMemoryFakeAdapter {
        fn provider(&self) -> CatalogProvider {
            self.provider
        }

        fn is_signed_in(&self) -> bool {
            self.signed_in.load(Ordering::Relaxed)
        }

        fn cached_profile(&self) -> Option<AccountProfile> {
            self.profile.lock().unwrap().clone()
        }

        fn set_language<'a>(&'a self, lang: &'a str) -> BoxFuture<'a, ()> {
            self.record(format!("set_language:{lang}"));
            Box::pin(async {})
        }

        fn clear_session<'a>(&'a self) -> BoxFuture<'a, ()> {
            self.record("clear_session");
            self.signed_in.store(false, Ordering::Relaxed);
            *self.profile.lock().unwrap() = None;
            Box::pin(async {})
        }

        fn fetch_account_profile(&self) -> BoxFuture<'_, Result<AccountProfile>> {
            self.record("fetch_account_profile");
            let prof = self.profile.lock().unwrap().clone();
            Box::pin(async move { prof.ok_or_else(|| anyhow!("not signed in")) })
        }

        fn fetch_library_playlists(&self) -> BoxFuture<'_, Result<Vec<Playlist>>> {
            self.record("fetch_library_playlists");
            let provider = self.provider;
            Box::pin(async move {
                Ok(vec![Playlist {
                    id: provider.liked_playlist_id().to_string(),
                    name: "Liked Songs".to_string(),
                    source: provider.provider_source(),
                    track_count: Some(1),
                    thumbnail_url: None,
                    is_owned: true,
                }])
            })
        }

        fn fetch_saved_albums(&self) -> BoxFuture<'_, Result<Vec<HomeCard>>> {
            self.record("fetch_saved_albums");
            Box::pin(async { Ok(Vec::new()) })
        }

        fn fetch_followed_artists(&self) -> BoxFuture<'_, Result<Vec<HomeCard>>> {
            self.record("fetch_followed_artists");
            Box::pin(async { Ok(Vec::new()) })
        }

        fn fetch_home_with_chips<'a>(
            &'a self,
            mood_params: Option<&'a str>,
        ) -> BoxFuture<'a, Result<(Vec<MoodChip>, Vec<HomeShelf>)>> {
            self.record(format!("fetch_home_with_chips:{mood_params:?}"));
            Box::pin(async { Ok((Vec::new(), Vec::new())) })
        }

        fn fetch_home_mood_chips(&self) -> BoxFuture<'_, Result<Vec<MoodChip>>> {
            self.record("fetch_home_mood_chips");
            Box::pin(async { Ok(Vec::new()) })
        }

        fn fetch_home_feed(&self) -> BoxFuture<'_, Result<Vec<HomeShelf>>> {
            self.record("fetch_home_feed");
            Box::pin(async { Ok(Vec::new()) })
        }

        fn fetch_explore_feed(&self) -> BoxFuture<'_, Result<ExploreFeed>> {
            self.record("fetch_explore_feed");
            Box::pin(async { Ok(ExploreFeed::default()) })
        }

        fn fetch_mood_category<'a>(
            &'a self,
            browse_id: &'a str,
            params: &'a str,
        ) -> BoxFuture<'a, Result<Vec<HomeShelf>>> {
            self.record(format!("fetch_mood_category:{browse_id}:{params}"));
            Box::pin(async { Ok(Vec::new()) })
        }

        fn fetch_radio_mixes(&self) -> BoxFuture<'_, Result<Vec<HomeShelf>>> {
            self.record("fetch_radio_mixes");
            Box::pin(async { Ok(Vec::new()) })
        }

        fn fetch_listening_history(&self) -> BoxFuture<'_, Result<Vec<Track>>> {
            self.record("fetch_listening_history");
            Box::pin(async { Ok(Vec::new()) })
        }

        fn search_songs<'a>(&'a self, query: &'a str) -> BoxFuture<'a, Result<Vec<Track>>> {
            self.record(format!("search_songs:{query}"));
            let id = match self.provider {
                CatalogProvider::YouTubeMusic => "dQw4w9WgXcQ",
                CatalogProvider::Tidal => "tidal:track:1",
                CatalogProvider::Qobuz => "qobuz:track:2",
                CatalogProvider::Deezer => "deezer:track:3",
            };
            let track = self.sample_track(id);
            Box::pin(async move { Ok(vec![track]) })
        }

        fn search_catalog<'a>(&'a self, query: &'a str) -> BoxFuture<'a, Result<HomeShelf>> {
            Box::pin(async move {
                Ok(HomeShelf {
                    title: query.into(),
                    tracks: self.search_songs(query).await?,
                    cards: vec![],
                })
            })
        }

        fn fetch_collection_tracks<'a>(
            &'a self,
            browse_id: &'a str,
        ) -> BoxFuture<'a, Result<Vec<Track>>> {
            self.record(format!("fetch_collection_tracks:{browse_id}"));
            let track = self.sample_track(browse_id);
            Box::pin(async move { Ok(vec![track]) })
        }

        fn fetch_album_detail<'a>(
            &'a self,
            browse_id: &'a str,
        ) -> BoxFuture<'a, Result<Option<AlbumDetail>>> {
            self.record(format!("fetch_album_detail:{browse_id}"));
            Box::pin(async { Ok(None) })
        }

        fn fetch_artist_page<'a>(
            &'a self,
            browse_id: &'a str,
        ) -> BoxFuture<'a, Result<ArtistPage>> {
            self.record(format!("fetch_artist_page:{browse_id}"));
            let id = browse_id.to_string();
            Box::pin(async move {
                Ok(ArtistPage {
                    id,
                    name: "Artist".to_string(),
                    ..Default::default()
                })
            })
        }

        fn resolve_artist_browse_id<'a>(
            &'a self,
            name: &'a str,
        ) -> BoxFuture<'a, Result<Option<String>>> {
            self.record(format!("resolve_artist_browse_id:{name}"));
            Box::pin(async { Ok(None) })
        }

        fn fetch_artist_by_name<'a>(&'a self, name: &'a str) -> BoxFuture<'a, Result<ArtistPage>> {
            self.record(format!("fetch_artist_by_name:{name}"));
            let n = name.to_string();
            Box::pin(async move {
                Ok(ArtistPage {
                    name: n,
                    ..Default::default()
                })
            })
        }

        fn resolve_album_browse_id<'a>(
            &'a self,
            album_name: &'a str,
            artist_name: &'a str,
        ) -> BoxFuture<'a, Result<Option<String>>> {
            self.record(format!(
                "resolve_album_browse_id:{album_name}:{artist_name}"
            ));
            Box::pin(async { Ok(None) })
        }

        fn fetch_radio_queue<'a>(&'a self, track_id: &'a str) -> BoxFuture<'a, Result<Vec<Track>>> {
            self.record(format!("fetch_radio_queue:{track_id}"));
            let track = self.sample_track(track_id);
            Box::pin(async move { Ok(vec![track]) })
        }

        fn fetch_endless_radio_queue<'a>(
            &'a self,
            seed_ids: &'a [String],
            playlist_id: Option<&'a str>,
            _exclude_ids: &'a [String],
            _preferred_artists: &'a [String],
        ) -> BoxFuture<'a, Result<Vec<Track>>> {
            self.record(format!(
                "fetch_endless_radio_queue:{}:{:?}",
                seed_ids.join(","),
                playlist_id
            ));
            let track = self.sample_track(seed_ids.first().map(String::as_str).unwrap_or("seed"));
            Box::pin(async move { Ok(vec![track]) })
        }

        fn set_like_status<'a>(
            &'a self,
            track_id: &'a str,
            liked: bool,
        ) -> BoxFuture<'a, Result<()>> {
            self.record(format!("set_like_status:{track_id}:{liked}"));
            Box::pin(async { Ok(()) })
        }

        fn set_dislike_status<'a>(
            &'a self,
            track_id: &'a str,
            disliked: bool,
        ) -> BoxFuture<'a, Result<()>> {
            self.record(format!("set_dislike_status:{track_id}:{disliked}"));
            Box::pin(async { Ok(()) })
        }

        fn set_artist_subscription<'a>(
            &'a self,
            channel_id: &'a str,
            subscribed: bool,
        ) -> BoxFuture<'a, Result<()>> {
            self.record(format!("set_artist_subscription:{channel_id}:{subscribed}"));
            Box::pin(async { Ok(()) })
        }

        fn set_album_saved<'a>(
            &'a self,
            album_id: &'a str,
            saved: bool,
        ) -> BoxFuture<'a, Result<()>> {
            self.record(format!("set_album_saved:{album_id}:{saved}"));
            Box::pin(async { Ok(()) })
        }

        fn set_playlist_saved<'a>(
            &'a self,
            playlist_id: &'a str,
            saved: bool,
        ) -> BoxFuture<'a, Result<()>> {
            self.record(format!("set_playlist_saved:{playlist_id}:{saved}"));
            Box::pin(async { Ok(()) })
        }

        fn create_playlist<'a>(
            &'a self,
            title: &'a str,
            _description: &'a str,
            _track_ids: &'a [String],
        ) -> BoxFuture<'a, Result<String>> {
            self.record(format!("create_playlist:{title}"));
            let id = format!("{}:playlist:new", self.provider.as_key());
            Box::pin(async move { Ok(id) })
        }

        fn add_tracks_to_playlist<'a>(
            &'a self,
            playlist_id: &'a str,
            track_ids: &'a [String],
        ) -> BoxFuture<'a, Result<()>> {
            self.record(format!(
                "add_tracks_to_playlist:{playlist_id}:{}",
                track_ids.join(",")
            ));
            Box::pin(async { Ok(()) })
        }

        fn remove_track_from_playlist<'a>(
            &'a self,
            playlist_id: &'a str,
            track_id: &'a str,
            _set_video_id: Option<&'a str>,
        ) -> BoxFuture<'a, Result<()>> {
            self.record(format!(
                "remove_track_from_playlist:{playlist_id}:{track_id}"
            ));
            Box::pin(async { Ok(()) })
        }

        fn edit_playlist_metadata<'a>(
            &'a self,
            playlist_id: &'a str,
            title: Option<&'a str>,
            _description: Option<&'a str>,
            _privacy: Option<&'a str>,
        ) -> BoxFuture<'a, Result<()>> {
            self.record(format!("edit_playlist_metadata:{playlist_id}:{title:?}"));
            Box::pin(async { Ok(()) })
        }

        fn delete_playlist<'a>(&'a self, playlist_id: &'a str) -> BoxFuture<'a, Result<()>> {
            self.record(format!("delete_playlist:{playlist_id}"));
            Box::pin(async { Ok(()) })
        }

        fn report_playback<'a>(
            &'a self,
            track_id: &'a str,
            _playlist_id: Option<&'a str>,
            duration_secs: Option<u64>,
        ) -> BoxFuture<'a, Result<()>> {
            self.record(format!("report_playback:{track_id}:{duration_secs:?}"));
            Box::pin(async { Ok(()) })
        }

        fn report_watchtime<'a>(
            &'a self,
            track_id: &'a str,
            listened_secs: u64,
            duration_secs: Option<u64>,
        ) -> BoxFuture<'a, Result<()>> {
            self.record(format!(
                "report_watchtime:{track_id}:{listened_secs}:{duration_secs:?}"
            ));
            Box::pin(async { Ok(()) })
        }

        fn resolve_native_stream<'a>(
            &'a self,
            track_id: &'a str,
            quality: StreamQualityTier,
        ) -> BoxFuture<'a, Result<Option<ResolvedStream>>> {
            self.record(format!("resolve_native_stream:{track_id}:{quality:?}"));
            if self.provider == CatalogProvider::YouTubeMusic {
                return Box::pin(async { Ok(None) });
            }
            let url = format!(
                "https://stream.example/{}/{track_id}",
                self.provider.as_key()
            );
            Box::pin(async move {
                Ok(Some(ResolvedStream {
                    url,
                    badge: "FLAC".to_string(),
                    headers: Vec::new(),
                }))
            })
        }
    }

    fn temp_paths(tag: &str) -> (std::path::PathBuf, CorePaths) {
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let root = std::env::temp_dir().join(format!("sonata_catalog_{tag}_{nanos}"));
        let paths = CorePaths::for_app_roots(root.join("cfg"), root.join("cache"));
        (root, paths)
    }

    fn make_fake_session(
        paths: CorePaths,
        ytm_signed: bool,
        tidal_signed: bool,
        qobuz_signed: bool,
        deezer_signed: bool,
    ) -> (
        CatalogSession,
        Arc<InMemoryFakeAdapter>,
        Arc<InMemoryFakeAdapter>,
        Arc<InMemoryFakeAdapter>,
        Arc<InMemoryFakeAdapter>,
    ) {
        let ytm = InMemoryFakeAdapter::new(CatalogProvider::YouTubeMusic, ytm_signed);
        let tidal = InMemoryFakeAdapter::new(CatalogProvider::Tidal, tidal_signed);
        let qobuz = InMemoryFakeAdapter::new(CatalogProvider::Qobuz, qobuz_signed);
        let deezer = InMemoryFakeAdapter::new(CatalogProvider::Deezer, deezer_signed);
        let session = CatalogSession::from_adapters(
            paths,
            None,
            "en",
            StreamQualityTier::Lossless,
            CatalogAdapters {
                ytm: ytm.clone(),
                tidal: tidal.clone(),
                qobuz: qobuz.clone(),
                deezer: deezer.clone(),
            },
        );
        (session, ytm, tidal, qobuz, deezer)
    }

    #[tokio::test]
    async fn catalog_session_enforces_strict_provider_isolation() {
        let (root, paths) = temp_paths("strict_isolation");
        let http = Client::new();
        let ytm = YtMusicClient::new(http.clone(), ExtractedCookies::default());

        let session =
            CatalogSession::new(http, paths, ytm, None, "en", StreamQualityTier::Lossless);
        assert_eq!(session.active_provider(), CatalogProvider::YouTubeMusic);
        assert!(!session.is_provider_enabled(CatalogProvider::Deezer));
        assert!(session
            .resolve_native_provider_stream("deezer:track:12345", None)
            .await
            .is_err());

        let state = session
            .set_active_provider(CatalogProvider::Deezer, None)
            .await
            .expect("switch to deezer");
        assert_eq!(state.active_provider, CatalogProvider::Deezer);
        assert!(!state.capabilities.supports_music_video);
        assert!(state.capabilities.supports_remote_history);
        assert_eq!(
            session.active_liked_collection_id(),
            crate::providers::DEEZER_LIKED_ID
        );

        let _ = std::fs::remove_dir_all(&root);
    }

    #[tokio::test]
    async fn fake_adapters_route_id_prefixes_and_block_inactive_providers() {
        let (root, paths) = temp_paths("prefix_routing");
        let (session, ytm, tidal, qobuz, deezer) =
            make_fake_session(paths.clone(), true, true, true, true);

        // Active provider starts on YTM (all 4 signed in).
        assert_eq!(session.active_provider(), CatalogProvider::YouTubeMusic);

        // Inactive provider IDs MUST be rejected without invoking the target adapter.
        assert!(session
            .fetch_collection_tracks("tidal:playlist:99")
            .await
            .is_err());
        assert!(session
            .resolve_native_provider_stream("qobuz:track:42", None)
            .await
            .is_err());
        assert!(session
            .set_like_status("deezer:track:77", true)
            .await
            .is_err());
        assert!(tidal.take_calls().is_empty());
        assert!(qobuz.take_calls().is_empty());
        assert!(deezer.take_calls().is_empty());

        // Switching to each provider routes matching IDs and rejects other providers.
        for (provider, id, target_adapter) in [
            (CatalogProvider::Tidal, "tidal:track:10", &tidal),
            (CatalogProvider::Qobuz, "qobuz:track:20", &qobuz),
            (CatalogProvider::Deezer, "deezer:track:30", &deezer),
        ] {
            session
                .set_active_provider(provider, None)
                .await
                .expect("switch active provider");
            assert_eq!(ActiveProviderStore::load(&paths), provider);

            // YTM ID must be blocked while non-YTM provider is active.
            assert!(session.set_like_status("dQw4w9WgXcQ", true).await.is_err());
            assert!(session.fetch_collection_tracks("VLPL123").await.is_err());
            assert!(ytm.take_calls().is_empty());

            // Target provider operations succeed and dispatch to the matching adapter.
            session
                .set_like_status(id, true)
                .await
                .expect("like on active provider");
            let stream = session
                .resolve_native_provider_stream(id, None)
                .await
                .expect("stream result")
                .expect("native stream");
            assert!(stream.url.contains(provider.as_key()));
            let calls = target_adapter.take_calls();
            assert!(calls.contains(&format!("set_like_status:{id}:true")));
            assert!(calls.contains(&format!(
                "resolve_native_stream:{id}:{:?}",
                StreamQualityTier::Lossless
            )));
        }

        let _ = std::fs::remove_dir_all(&root);
    }

    #[tokio::test]
    async fn fake_adapters_sign_out_falls_back_to_next_signed_in_provider() {
        let (root, paths) = temp_paths("sign_out_fallback");
        let (session, ytm, _tidal, _qobuz, deezer) =
            make_fake_session(paths.clone(), true, false, false, true);

        assert_eq!(session.active_provider(), CatalogProvider::YouTubeMusic);
        let state = session
            .sign_out_provider(
                CatalogProvider::YouTubeMusic,
                Some(AccountProfile {
                    name: "Old YTM".to_string(),
                    email: None,
                    handle: None,
                    avatar_url: None,
                }),
            )
            .await;

        assert_eq!(state.active_provider, CatalogProvider::Deezer);
        assert_eq!(ActiveProviderStore::load(&paths), CatalogProvider::Deezer);
        assert!(!session.is_provider_signed_in(CatalogProvider::YouTubeMusic));
        assert!(session.is_provider_signed_in(CatalogProvider::Deezer));
        assert!(ytm.take_calls().contains(&"clear_session".to_string()));
        assert!(state
            .accounts
            .iter()
            .find(|a| a.provider == CatalogProvider::YouTubeMusic)
            .is_some_and(|a| !a.signed_in && a.profile.is_none()));
        assert!(deezer.take_calls().is_empty());

        let _ = std::fs::remove_dir_all(&root);
    }

    #[tokio::test]
    async fn fake_adapters_route_telemetry_and_endless_radio_with_isolation() {
        let (root, paths) = temp_paths("telemetry_radio");
        let (session, ytm, tidal, qobuz, deezer) = make_fake_session(paths, true, true, true, true);

        // YTM active: playback + watchtime work for YTM IDs, reject Deezer IDs silently.
        session
            .report_playback("dQw4w9WgXcQ", None, Some(200))
            .await
            .unwrap();
        session
            .report_watchtime("dQw4w9WgXcQ", 45, Some(200))
            .await
            .unwrap();
        session
            .report_playback("deezer:track:9", None, Some(200))
            .await
            .unwrap();
        let ytm_calls = ytm.take_calls();
        assert_eq!(
            ytm_calls,
            vec![
                "report_playback:dQw4w9WgXcQ:Some(200)",
                "report_watchtime:dQw4w9WgXcQ:45:Some(200)",
            ]
        );
        assert!(deezer.take_calls().is_empty());

        // Deezer active: report_playback routes Deezer IDs; watchtime is ignored; YTM radio returns empty.
        session
            .set_active_provider(CatalogProvider::Deezer, None)
            .await
            .unwrap();
        session
            .report_playback("deezer:track:9", Some("deezer:playlist:1"), Some(180))
            .await
            .unwrap();
        session
            .report_watchtime("dQw4w9WgXcQ", 45, Some(200))
            .await
            .unwrap();
        assert_eq!(
            deezer.take_calls(),
            vec!["report_playback:deezer:track:9:Some(180)"]
        );
        assert!(ytm.take_calls().is_empty());

        // Cross-provider endless radio seeds return empty without calling inactive provider.
        let blocked_ytm = session
            .fetch_endless_radio_queue(&["dQw4w9WgXcQ".to_string()], None, &[], &[])
            .await
            .unwrap();
        assert!(blocked_ytm.is_empty());
        assert!(ytm.take_calls().is_empty());

        // Matching endless radio seed routes to Deezer.
        let dz_radio = session
            .fetch_endless_radio_queue(&["deezer:track:9".to_string()], None, &[], &[])
            .await
            .unwrap();
        assert_eq!(dz_radio.len(), 1);
        assert_eq!(dz_radio[0].source, ProviderSource::Deezer);

        // Tidal playlist_id prefix routes to Tidal only when Tidal is active.
        let blocked_tidal = session
            .fetch_endless_radio_queue(&[], Some("tidal:mix:42"), &[], &[])
            .await
            .unwrap();
        assert!(blocked_tidal.is_empty());
        assert!(tidal.take_calls().is_empty());

        session
            .set_active_provider(CatalogProvider::Tidal, None)
            .await
            .unwrap();
        let tidal_radio = session
            .fetch_endless_radio_queue(&[], Some("tidal:mix:42"), &[], &[])
            .await
            .unwrap();
        assert_eq!(tidal_radio.len(), 1);
        assert!(tidal
            .take_calls()
            .iter()
            .any(|c| c.starts_with("fetch_endless_radio_queue:")));
        assert!(qobuz.take_calls().is_empty());

        let _ = std::fs::remove_dir_all(&root);
    }

    #[tokio::test]
    async fn fake_adapters_dispatch_playlist_mutations_and_strict_ytm_browse_policy() {
        let (root, paths) = temp_paths("mutations_policy");
        let (session, ytm, _tidal, qobuz, _deezer) =
            make_fake_session(paths, false, false, true, false);
        let strict_session = session.clone().with_require_ytm_sign_in_for_browse(true);

        // Startup fallback selected Qobuz since YTM/Tidal/Deezer are signed out.
        assert_eq!(strict_session.active_provider(), CatalogProvider::Qobuz);

        let created = strict_session
            .create_playlist("My Qobuz Mix", "Desc", &["qobuz:track:1".to_string()])
            .await
            .expect("create qobuz playlist");
        assert_eq!(created, "qobuz:playlist:new");
        strict_session
            .add_tracks_to_playlist("qobuz:playlist:new", &["qobuz:track:2".to_string()])
            .await
            .unwrap();
        strict_session
            .edit_playlist_metadata("qobuz:playlist:new", Some("Renamed"), None, None)
            .await
            .unwrap();
        strict_session
            .remove_track_from_playlist("qobuz:playlist:new", "qobuz:track:2", None)
            .await
            .unwrap();
        strict_session
            .delete_playlist("qobuz:playlist:new")
            .await
            .unwrap();
        assert_eq!(
            qobuz.take_calls(),
            vec![
                "create_playlist:My Qobuz Mix",
                "add_tracks_to_playlist:qobuz:playlist:new:qobuz:track:2",
                "edit_playlist_metadata:qobuz:playlist:new:Some(\"Renamed\")",
                "remove_track_from_playlist:qobuz:playlist:new:qobuz:track:2",
                "delete_playlist:qobuz:playlist:new",
            ]
        );

        let shelf = session.search_catalog("  daft punk  ").await.unwrap();
        assert_eq!(shelf.tracks[0].id, "qobuz:track:2");
        assert_eq!(qobuz.take_calls(), vec!["search_songs:daft punk"]);

        // Switching to signed-out YTM with require_ytm_sign_in_for_browse(true) blocks browse.
        strict_session
            .set_active_provider(CatalogProvider::YouTubeMusic, None)
            .await
            .unwrap();
        assert!(strict_session.search_songs("daft punk").await.is_err());
        assert!(strict_session.search_catalog("daft punk").await.is_err());
        assert!(strict_session.fetch_home_feed().await.is_err());
        assert!(ytm.take_calls().is_empty());

        // Anonymous-browse session allows YTM search/home when YTM is active & signed out.
        session
            .set_active_provider(CatalogProvider::YouTubeMusic, None)
            .await
            .unwrap();
        assert!(session.search_songs("daft punk").await.is_ok());
        assert_eq!(ytm.take_calls(), vec!["search_songs:daft punk"]);

        let _ = std::fs::remove_dir_all(&root);
    }

    #[tokio::test]
    async fn fake_adapters_reject_foreign_track_ids_in_playlist_mutations() {
        let (root, paths) = temp_paths("playlist_track_isolation");
        let (session, ytm, tidal, qobuz, deezer) = make_fake_session(paths, true, true, true, true);

        let cases = [
            (
                CatalogProvider::YouTubeMusic,
                "VLPL123",
                "dQw4w9WgXcQ",
                "deezer:track:77",
                &ytm,
            ),
            (
                CatalogProvider::Deezer,
                "deezer:playlist:1",
                "deezer:track:77",
                "dQw4w9WgXcQ",
                &deezer,
            ),
            (
                CatalogProvider::Tidal,
                "tidal:playlist:1",
                "tidal:track:10",
                "qobuz:track:20",
                &tidal,
            ),
            (
                CatalogProvider::Qobuz,
                "qobuz:playlist:1",
                "qobuz:track:20",
                "tidal:track:10",
                &qobuz,
            ),
        ];

        for (provider, pl_id, own_track, foreign_track, adapter) in cases {
            session.set_active_provider(provider, None).await.unwrap();
            let _ = adapter.take_calls();

            assert!(session
                .create_playlist("Mix", "", &[foreign_track.to_string()])
                .await
                .is_err());
            assert!(session
                .add_tracks_to_playlist(pl_id, &[foreign_track.to_string()])
                .await
                .is_err());
            assert!(adapter.take_calls().is_empty());

            session
                .create_playlist("Mix", "", &[own_track.to_string()])
                .await
                .unwrap();
            session
                .add_tracks_to_playlist(pl_id, &[own_track.to_string()])
                .await
                .unwrap();
            let calls = adapter.take_calls();
            assert!(calls.contains(&"create_playlist:Mix".to_string()));
            assert!(calls.contains(&format!("add_tracks_to_playlist:{pl_id}:{own_track}")));
        }

        let _ = std::fs::remove_dir_all(&root);
    }
}
