//! Unified multi-provider catalog session shared by Sonata Desktop and TUI.
//!
//! 1. **Active Provider & Strict Isolation (`CatalogSession`)**: Owns YouTube Music, Tidal,
//!    Qobuz, and Deezer clients alongside `ActiveProviderStore`. Inactive or signed-out catalog
//!    providers are strictly isolated across browse, search, library, stream, and mutation calls.
//! 2. **Native Sign-In Flows**: Exposes Tidal PKCE/Device OAuth2, Qobuz credentials/token,
//!    Deezer ARL, and YouTube Music client updates with atomic `0o600` persistence.
//! 3. **Cross-Provider Library Parity**: Routes playlists, direct playlist deletion, saved albums,
//!    album favoriting, followed artists, listening history, and radio queues uniformly.

use anyhow::{anyhow, Result};
use reqwest::Client;
use sonata_core::cache::CacheDb;
use sonata_core::error::CoreError;
use sonata_core::paths::CorePaths;
use sonata_core::providers::catalog::{
    AccountProfile, ActiveProviderState, ActiveProviderStore, ArtistPage, ExploreFeed, HomeCard,
    HomeShelf, MoodChip, ProviderAccountStatus, ProviderCapabilities,
};
use sonata_core::providers::deezer::DeezerClient;
use sonata_core::providers::hifi::ResolvedStream;
use sonata_core::providers::qobuz::QobuzClient;
use sonata_core::providers::tidal::{
    TidalClient, TidalDeviceAuthPollOutcome, TidalDeviceAuthSession, TidalPkceAuthStart,
};
use sonata_core::providers::ytmusic::{AlbumDetail, YtMusicClient};
use sonata_core::providers::{
    is_deezer_id, is_qobuz_id, is_tidal_id, is_valid_ytm_video_id, CatalogProvider, Playlist,
    StreamQualityTier, Track,
};
use std::sync::{Arc, RwLock};

/// Unified multi-provider catalog facade shared by `sonata-desktop` and `sonata-tui`.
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
    language: Arc<RwLock<String>>,
    audio_quality: Arc<RwLock<StreamQualityTier>>,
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

        let session = Self {
            http,
            paths,
            cache_db,
            active_provider: Arc::new(RwLock::new(active_initial)),
            ytm: Arc::new(RwLock::new(ytm)),
            tidal,
            qobuz,
            deezer,
            language: Arc::new(RwLock::new(lang)),
            audio_quality: Arc::new(RwLock::new(audio_quality)),
        };

        if !session.is_provider_signed_in(active_initial) {
            if let Some(fallback) = session.first_signed_in_provider() {
                let _ = ActiveProviderStore::save(&session.paths, fallback);
                if let Ok(mut guard) = session.active_provider.write() {
                    *guard = fallback;
                }
            }
        }

        session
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
        let mut guard = self
            .ytm
            .write()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        *guard = ytm;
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
        let ytm = self.ytm();
        ytm.set_language(lang).await;
        self.tidal.set_language(lang).await;
        self.qobuz.set_language(lang).await;
        self.deezer.set_language(lang).await;
    }

    /// Returns whether `provider` currently holds an authenticated session.
    pub fn is_provider_signed_in(&self, provider: CatalogProvider) -> bool {
        match provider {
            CatalogProvider::YouTubeMusic => self.ytm().is_authenticated(),
            CatalogProvider::Tidal => self.tidal.is_authenticated_sync(),
            CatalogProvider::Qobuz => self.qobuz.is_authenticated_sync(),
            CatalogProvider::Deezer => self.deezer.is_authenticated_sync(),
        }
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
                profile: ytm_profile,
            },
            ProviderAccountStatus {
                provider: CatalogProvider::Deezer,
                signed_in: self.is_provider_signed_in(CatalogProvider::Deezer),
                profile: self.deezer.cached_profile_sync(),
            },
            ProviderAccountStatus {
                provider: CatalogProvider::Tidal,
                signed_in: self.is_provider_signed_in(CatalogProvider::Tidal),
                profile: self.tidal.cached_profile_sync(),
            },
            ProviderAccountStatus {
                provider: CatalogProvider::Qobuz,
                signed_in: self.is_provider_signed_in(CatalogProvider::Qobuz),
                profile: self.qobuz.cached_profile_sync(),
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
        match target {
            CatalogProvider::YouTubeMusic => {
                let paths = self.paths.clone();
                let _ = tokio::task::spawn_blocking(move || {
                    let _ = sonata_core::auth::ExtractedCookies::clear_saved_ytm_header(&paths);
                })
                .await;
                let lang = self
                    .language
                    .read()
                    .unwrap_or_else(|poisoned| poisoned.into_inner())
                    .clone();
                let anon_ytm = YtMusicClient::new(
                    self.http.clone(),
                    sonata_core::auth::ExtractedCookies::default(),
                )
                .with_language(&lang);
                self.set_ytm(anon_ytm);
            }
            CatalogProvider::Tidal => self.tidal.clear_session().await,
            CatalogProvider::Qobuz => self.qobuz.clear_session().await,
            CatalogProvider::Deezer => self.deezer.clear_session().await,
        }

        if let Some(db) = self.cache_db.clone() {
            let _ = tokio::task::spawn_blocking(move || {
                db.clear_stream_cache();
            })
            .await;
        }

        if self.active_provider() == target {
            if let Some(remaining) = self.first_signed_in_provider() {
                let paths = self.paths.clone();
                let _ = tokio::task::spawn_blocking(move || {
                    ActiveProviderStore::save(&paths, remaining)
                })
                .await;
                let mut guard = self
                    .active_provider
                    .write()
                    .unwrap_or_else(|poisoned| poisoned.into_inner());
                *guard = remaining;
            }
        }

        let effective_ytm_profile = if target == CatalogProvider::YouTubeMusic {
            None
        } else {
            ytm_profile
        };
        self.active_provider_state(effective_ytm_profile)
    }

    // ── Native Provider Auth Flows ──────────────────────────────────────────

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
        self.switch_active_after_sign_in(CatalogProvider::Tidal)
            .await;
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
            self.switch_active_after_sign_in(CatalogProvider::Tidal)
                .await;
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
        self.switch_active_after_sign_in(CatalogProvider::Qobuz)
            .await;
        Ok(profile)
    }

    pub async fn sign_in_qobuz_token(&self, user_auth_token: &str) -> Result<AccountProfile> {
        let profile = self.qobuz.sign_in_with_token(user_auth_token).await?;
        self.switch_active_after_sign_in(CatalogProvider::Qobuz)
            .await;
        Ok(profile)
    }

    pub async fn sign_in_deezer_arl(&self, raw_arl: &str) -> Result<AccountProfile> {
        let profile = self.deezer.sign_in_with_arl(raw_arl).await?;
        self.switch_active_after_sign_in(CatalogProvider::Deezer)
            .await;
        Ok(profile)
    }

    async fn switch_active_after_sign_in(&self, target: CatalogProvider) {
        let paths = self.paths.clone();
        let _ =
            tokio::task::spawn_blocking(move || ActiveProviderStore::save(&paths, target)).await;
        let mut guard = self
            .active_provider
            .write()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        *guard = target;
    }

    // ── Account & Feeds ─────────────────────────────────────────────────────

    pub async fn fetch_account_profile(&self) -> Result<Option<AccountProfile>> {
        let active = self.active_provider();
        if !self.is_provider_signed_in(active) {
            return Ok(None);
        }
        let profile = match active {
            CatalogProvider::YouTubeMusic => self.ytm().fetch_account_profile().await?,
            CatalogProvider::Tidal => self.tidal.fetch_account_profile().await?,
            CatalogProvider::Qobuz => self.qobuz.fetch_account_profile().await?,
            CatalogProvider::Deezer => self.deezer.fetch_account_profile().await?,
        };
        Ok(Some(profile))
    }

    pub async fn fetch_library_playlists(&self) -> Result<Vec<Playlist>> {
        let active = self.active_provider();
        if !self.is_provider_signed_in(active) {
            return Ok(Vec::new());
        }
        match active {
            CatalogProvider::YouTubeMusic => self.ytm().fetch_library_playlists().await,
            CatalogProvider::Tidal => self.tidal.fetch_library_playlists().await,
            CatalogProvider::Qobuz => self.qobuz.fetch_library_playlists().await,
            CatalogProvider::Deezer => self.deezer.fetch_library_playlists().await,
        }
    }

    pub async fn fetch_saved_albums(&self) -> Result<Vec<HomeCard>> {
        let active = self.active_provider();
        if !self.is_provider_signed_in(active) {
            return Ok(Vec::new());
        }
        match active {
            CatalogProvider::YouTubeMusic => {
                let (albums, _) = self.ytm().fetch_library_albums_and_artists().await;
                Ok(albums)
            }
            CatalogProvider::Tidal => self.tidal.fetch_saved_albums().await,
            CatalogProvider::Qobuz => self.qobuz.fetch_saved_albums().await,
            CatalogProvider::Deezer => self.deezer.fetch_saved_albums().await,
        }
    }

    pub async fn fetch_followed_artists(&self) -> Result<Vec<HomeCard>> {
        let active = self.active_provider();
        if !self.is_provider_signed_in(active) {
            return Ok(Vec::new());
        }
        match active {
            CatalogProvider::YouTubeMusic => self.ytm().fetch_followed_artists().await,
            CatalogProvider::Tidal => self.tidal.fetch_followed_artists().await,
            CatalogProvider::Qobuz => self.qobuz.fetch_followed_artists().await,
            CatalogProvider::Deezer => self.deezer.fetch_followed_artists().await,
        }
    }

    pub async fn fetch_home_with_chips(
        &self,
        mood_params: Option<&str>,
    ) -> Result<(Vec<MoodChip>, Vec<HomeShelf>)> {
        let clean = mood_params.map(str::trim).filter(|p| !p.is_empty());
        match self.active_provider() {
            CatalogProvider::YouTubeMusic => self.ytm().fetch_home_with_chips(clean).await,
            CatalogProvider::Tidal => {
                self.require_provider_enabled(CatalogProvider::Tidal)?;
                let chips = self.tidal.fetch_home_mood_chips().await.unwrap_or_default();
                let shelves = match clean {
                    Some(p) => self.tidal.fetch_mood_category(p, p).await?,
                    None => self.tidal.fetch_home_feed().await?,
                };
                Ok((chips, shelves))
            }
            CatalogProvider::Qobuz => {
                self.require_provider_enabled(CatalogProvider::Qobuz)?;
                let chips = self.qobuz.fetch_home_mood_chips().await.unwrap_or_default();
                let shelves = match clean {
                    Some(p) => self.qobuz.fetch_mood_category(p, p).await?,
                    None => self.qobuz.fetch_home_feed().await?,
                };
                Ok((chips, shelves))
            }
            CatalogProvider::Deezer => {
                self.require_provider_enabled(CatalogProvider::Deezer)?;
                let chips = self
                    .deezer
                    .fetch_home_mood_chips()
                    .await
                    .unwrap_or_default();
                let shelves = match clean {
                    Some(p) => self.deezer.fetch_mood_category(p, p).await?,
                    None => self.deezer.fetch_home_feed().await?,
                };
                Ok((chips, shelves))
            }
        }
    }

    pub async fn fetch_explore_feed(&self) -> Result<ExploreFeed> {
        match self.active_provider() {
            CatalogProvider::YouTubeMusic => {
                let (shelves, moods) = self.ytm().fetch_explore().await?;
                Ok(ExploreFeed { shelves, moods })
            }
            CatalogProvider::Tidal => {
                self.require_provider_enabled(CatalogProvider::Tidal)?;
                self.tidal.fetch_explore_feed().await
            }
            CatalogProvider::Qobuz => {
                self.require_provider_enabled(CatalogProvider::Qobuz)?;
                self.qobuz.fetch_explore_feed().await
            }
            CatalogProvider::Deezer => {
                self.require_provider_enabled(CatalogProvider::Deezer)?;
                self.deezer.fetch_explore_feed().await
            }
        }
    }

    pub async fn fetch_mood_category(
        &self,
        browse_id: &str,
        params: &str,
    ) -> Result<Vec<HomeShelf>> {
        if is_tidal_id(browse_id) {
            self.require_provider_enabled(CatalogProvider::Tidal)?;
            return self.tidal.fetch_mood_category(browse_id, params).await;
        }
        if is_qobuz_id(browse_id) {
            self.require_provider_enabled(CatalogProvider::Qobuz)?;
            return self.qobuz.fetch_mood_category(browse_id, params).await;
        }
        if is_deezer_id(browse_id) {
            self.require_provider_enabled(CatalogProvider::Deezer)?;
            return self.deezer.fetch_mood_category(browse_id, params).await;
        }
        match self.active_provider() {
            CatalogProvider::YouTubeMusic => {
                self.ytm().fetch_mood_category(browse_id, params).await
            }
            CatalogProvider::Tidal => {
                self.require_provider_enabled(CatalogProvider::Tidal)?;
                self.tidal.fetch_mood_category(browse_id, params).await
            }
            CatalogProvider::Qobuz => {
                self.require_provider_enabled(CatalogProvider::Qobuz)?;
                self.qobuz.fetch_mood_category(browse_id, params).await
            }
            CatalogProvider::Deezer => {
                self.require_provider_enabled(CatalogProvider::Deezer)?;
                self.deezer.fetch_mood_category(browse_id, params).await
            }
        }
    }

    pub async fn fetch_radio_mixes(&self) -> Result<Vec<HomeShelf>> {
        match self.active_provider() {
            CatalogProvider::YouTubeMusic => self.ytm().fetch_radio_mixes().await,
            CatalogProvider::Tidal => {
                self.require_provider_enabled(CatalogProvider::Tidal)?;
                self.tidal.fetch_radio_mixes().await
            }
            CatalogProvider::Qobuz => {
                self.require_provider_enabled(CatalogProvider::Qobuz)?;
                self.qobuz.fetch_radio_mixes().await
            }
            CatalogProvider::Deezer => {
                self.require_provider_enabled(CatalogProvider::Deezer)?;
                self.deezer.fetch_radio_mixes().await
            }
        }
    }

    pub async fn fetch_listening_history(&self) -> Result<Vec<Track>> {
        let active = self.active_provider();
        if !self.is_provider_signed_in(active) {
            return Ok(Vec::new());
        }
        match active {
            CatalogProvider::YouTubeMusic => self.ytm().fetch_listening_history().await,
            CatalogProvider::Deezer => self.deezer.fetch_listening_history().await,
            CatalogProvider::Tidal | CatalogProvider::Qobuz => Ok(Vec::new()),
        }
    }

    pub async fn search_songs(&self, query: &str) -> Result<Vec<Track>> {
        match self.active_provider() {
            CatalogProvider::YouTubeMusic => self.ytm().search_songs(query).await,
            CatalogProvider::Tidal => {
                self.require_provider_enabled(CatalogProvider::Tidal)?;
                self.tidal.search_songs(query).await
            }
            CatalogProvider::Qobuz => {
                self.require_provider_enabled(CatalogProvider::Qobuz)?;
                self.qobuz.search_songs(query).await
            }
            CatalogProvider::Deezer => {
                self.require_provider_enabled(CatalogProvider::Deezer)?;
                self.deezer.search_songs(query).await
            }
        }
    }

    pub async fn fetch_collection_tracks(&self, browse_id: &str) -> Result<Vec<Track>> {
        if is_tidal_id(browse_id) {
            self.require_provider_enabled(CatalogProvider::Tidal)?;
            return self.tidal.fetch_collection_tracks(browse_id).await;
        }
        if is_qobuz_id(browse_id) {
            self.require_provider_enabled(CatalogProvider::Qobuz)?;
            return self.qobuz.fetch_collection_tracks(browse_id).await;
        }
        if is_deezer_id(browse_id) {
            self.require_provider_enabled(CatalogProvider::Deezer)?;
            return self.deezer.fetch_collection_tracks(browse_id).await;
        }
        if !self.is_provider_active(CatalogProvider::YouTubeMusic) {
            return Err(CoreError::auth_required(
                "YouTube Music is inactive while another provider is selected",
            )
            .into());
        }
        let mut tracks = Vec::new();
        self.ytm()
            .fetch_playlist_tracks_progressive(browse_id, |batch, _| {
                tracks.extend(batch);
            })
            .await?;
        Ok(tracks)
    }

    pub async fn fetch_album_detail(
        &self,
        browse_id: &str,
        fallback_title: Option<&str>,
        fallback_subtitle: Option<&str>,
        fallback_cover: Option<&str>,
    ) -> Result<AlbumDetail> {
        if is_tidal_id(browse_id) || is_qobuz_id(browse_id) || is_deezer_id(browse_id) {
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
            return Ok(AlbumDetail {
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
            });
        }
        if !self.is_provider_active(CatalogProvider::YouTubeMusic) {
            return Err(CoreError::auth_required(
                "YouTube Music is inactive while another provider is selected",
            )
            .into());
        }
        self.ytm().fetch_album_detail(browse_id).await
    }

    pub async fn fetch_artist_page(&self, browse_id: &str) -> Result<ArtistPage> {
        if is_tidal_id(browse_id) {
            self.require_provider_enabled(CatalogProvider::Tidal)?;
            return self.tidal.fetch_artist_page(browse_id).await;
        }
        if is_qobuz_id(browse_id) {
            self.require_provider_enabled(CatalogProvider::Qobuz)?;
            return self.qobuz.fetch_artist_page(browse_id).await;
        }
        if is_deezer_id(browse_id) {
            self.require_provider_enabled(CatalogProvider::Deezer)?;
            return self.deezer.fetch_artist_page(browse_id).await;
        }
        if !self.is_provider_active(CatalogProvider::YouTubeMusic) {
            return Err(CoreError::auth_required(
                "YouTube Music is inactive while another provider is selected",
            )
            .into());
        }
        self.ytm().fetch_artist_page(browse_id).await
    }

    pub async fn fetch_artist_by_name(&self, name: &str) -> Result<ArtistPage> {
        match self.active_provider() {
            CatalogProvider::YouTubeMusic => self.ytm().fetch_artist_by_name(name).await,
            CatalogProvider::Tidal => {
                self.require_provider_enabled(CatalogProvider::Tidal)?;
                self.tidal.fetch_artist_by_name(name).await
            }
            CatalogProvider::Qobuz => {
                self.require_provider_enabled(CatalogProvider::Qobuz)?;
                self.qobuz.fetch_artist_by_name(name).await
            }
            CatalogProvider::Deezer => {
                self.require_provider_enabled(CatalogProvider::Deezer)?;
                self.deezer.fetch_artist_by_name(name).await
            }
        }
    }

    pub async fn resolve_album_browse_id(
        &self,
        album_name: &str,
        artist_name: &str,
    ) -> Result<Option<String>> {
        match self.active_provider() {
            CatalogProvider::YouTubeMusic => {
                self.ytm()
                    .resolve_album_browse_id(album_name, artist_name)
                    .await
            }
            CatalogProvider::Tidal => {
                self.require_provider_enabled(CatalogProvider::Tidal)?;
                self.tidal
                    .resolve_album_browse_id(album_name, artist_name)
                    .await
            }
            CatalogProvider::Qobuz => {
                self.require_provider_enabled(CatalogProvider::Qobuz)?;
                self.qobuz
                    .resolve_album_browse_id(album_name, artist_name)
                    .await
            }
            CatalogProvider::Deezer => {
                self.require_provider_enabled(CatalogProvider::Deezer)?;
                self.deezer
                    .resolve_album_browse_id(album_name, artist_name)
                    .await
            }
        }
    }

    pub async fn fetch_radio_queue(&self, track_id: &str) -> Result<Vec<Track>> {
        let trimmed = track_id.trim();
        if is_tidal_id(trimmed) {
            if !self.is_provider_enabled(CatalogProvider::Tidal) {
                return Ok(Vec::new());
            }
            return self.tidal.fetch_radio_queue(trimmed).await;
        }
        if is_qobuz_id(trimmed) {
            if !self.is_provider_enabled(CatalogProvider::Qobuz) {
                return Ok(Vec::new());
            }
            return self.qobuz.fetch_radio_queue(trimmed).await;
        }
        if is_deezer_id(trimmed) {
            if !self.is_provider_enabled(CatalogProvider::Deezer) {
                return Ok(Vec::new());
            }
            return self.deezer.fetch_radio_queue(trimmed).await;
        }
        if !self.is_provider_active(CatalogProvider::YouTubeMusic)
            || !is_valid_ytm_video_id(trimmed)
        {
            return Ok(Vec::new());
        }
        self.ytm().fetch_radio_queue(trimmed).await
    }

    pub async fn fetch_endless_radio_queue(
        &self,
        seed_ids: &[String],
        playlist_id: Option<&str>,
        exclude_ids: &[String],
        preferred_artists: &[String],
    ) -> Result<Vec<Track>> {
        if seed_ids.iter().any(|id| is_tidal_id(id)) || playlist_id.is_some_and(is_tidal_id) {
            if !self.is_provider_enabled(CatalogProvider::Tidal) {
                return Ok(Vec::new());
            }
            return self
                .tidal
                .fetch_endless_radio_queue(seed_ids, playlist_id, exclude_ids, preferred_artists)
                .await;
        }
        if seed_ids.iter().any(|id| is_qobuz_id(id)) || playlist_id.is_some_and(is_qobuz_id) {
            if !self.is_provider_enabled(CatalogProvider::Qobuz) {
                return Ok(Vec::new());
            }
            return self
                .qobuz
                .fetch_endless_radio_queue(seed_ids, playlist_id, exclude_ids, preferred_artists)
                .await;
        }
        if seed_ids.iter().any(|id| is_deezer_id(id)) || playlist_id.is_some_and(is_deezer_id) {
            if !self.is_provider_enabled(CatalogProvider::Deezer) {
                return Ok(Vec::new());
            }
            return self
                .deezer
                .fetch_endless_radio_queue(seed_ids, playlist_id, exclude_ids, preferred_artists)
                .await;
        }
        if !self.is_provider_active(CatalogProvider::YouTubeMusic) {
            return Ok(Vec::new());
        }
        self.ytm()
            .fetch_endless_radio_queue(seed_ids, playlist_id, exclude_ids, preferred_artists)
            .await
    }

    // ── Mutations ───────────────────────────────────────────────────────────

    pub async fn set_like_status(&self, track_id: &str, liked: bool) -> Result<()> {
        let trimmed = track_id.trim();
        if is_tidal_id(trimmed) {
            self.require_provider_enabled(CatalogProvider::Tidal)?;
            return self.tidal.set_like_status(trimmed, liked).await;
        }
        if is_qobuz_id(trimmed) {
            self.require_provider_enabled(CatalogProvider::Qobuz)?;
            return self.qobuz.set_like_status(trimmed, liked).await;
        }
        if is_deezer_id(trimmed) {
            self.require_provider_enabled(CatalogProvider::Deezer)?;
            return self.deezer.set_like_status(trimmed, liked).await;
        }
        self.require_provider_enabled(CatalogProvider::YouTubeMusic)?;
        self.ytm().set_like_status(trimmed, liked).await
    }

    pub async fn set_artist_subscription(&self, channel_id: &str, subscribed: bool) -> Result<()> {
        let trimmed = channel_id.trim();
        if is_tidal_id(trimmed) {
            self.require_provider_enabled(CatalogProvider::Tidal)?;
            return self
                .tidal
                .set_artist_subscription(trimmed, subscribed)
                .await;
        }
        if is_qobuz_id(trimmed) {
            self.require_provider_enabled(CatalogProvider::Qobuz)?;
            return self
                .qobuz
                .set_artist_subscription(trimmed, subscribed)
                .await;
        }
        if is_deezer_id(trimmed) {
            self.require_provider_enabled(CatalogProvider::Deezer)?;
            return self
                .deezer
                .set_artist_subscription(trimmed, subscribed)
                .await;
        }
        match self.require_active_signed_in_provider()? {
            CatalogProvider::YouTubeMusic => {
                self.ytm()
                    .set_artist_subscription(trimmed, subscribed)
                    .await
            }
            CatalogProvider::Tidal => {
                self.tidal
                    .set_artist_subscription(trimmed, subscribed)
                    .await
            }
            CatalogProvider::Qobuz => {
                self.qobuz
                    .set_artist_subscription(trimmed, subscribed)
                    .await
            }
            CatalogProvider::Deezer => {
                self.deezer
                    .set_artist_subscription(trimmed, subscribed)
                    .await
            }
        }
    }

    pub async fn set_album_saved(&self, album_id: &str, saved: bool) -> Result<()> {
        let trimmed = album_id.trim();
        if is_tidal_id(trimmed) {
            self.require_provider_enabled(CatalogProvider::Tidal)?;
            return self.tidal.set_album_saved(trimmed, saved).await;
        }
        if is_qobuz_id(trimmed) {
            self.require_provider_enabled(CatalogProvider::Qobuz)?;
            return self.qobuz.set_album_saved(trimmed, saved).await;
        }
        if is_deezer_id(trimmed) {
            self.require_provider_enabled(CatalogProvider::Deezer)?;
            return self.deezer.set_album_saved(trimmed, saved).await;
        }
        self.require_provider_enabled(CatalogProvider::YouTubeMusic)?;
        self.ytm().set_playlist_saved(trimmed, saved).await
    }

    pub async fn set_playlist_saved(&self, playlist_id: &str, saved: bool) -> Result<()> {
        let trimmed = playlist_id.trim();
        if is_tidal_id(trimmed) {
            self.require_provider_enabled(CatalogProvider::Tidal)?;
            return self.tidal.set_playlist_saved(trimmed, saved).await;
        }
        if is_qobuz_id(trimmed) {
            self.require_provider_enabled(CatalogProvider::Qobuz)?;
            return self.qobuz.set_playlist_saved(trimmed, saved).await;
        }
        if is_deezer_id(trimmed) {
            self.require_provider_enabled(CatalogProvider::Deezer)?;
            return self.deezer.set_playlist_saved(trimmed, saved).await;
        }
        self.require_provider_enabled(CatalogProvider::YouTubeMusic)?;
        self.ytm().set_playlist_saved(trimmed, saved).await
    }

    pub async fn create_playlist(
        &self,
        title: &str,
        description: &str,
        track_ids: &[String],
    ) -> Result<String> {
        match self.require_active_signed_in_provider()? {
            CatalogProvider::YouTubeMusic => {
                self.ytm()
                    .create_playlist_with_tracks(title, description, track_ids)
                    .await
            }
            CatalogProvider::Tidal => {
                self.tidal
                    .create_playlist(title, description, track_ids)
                    .await
            }
            CatalogProvider::Qobuz => {
                self.qobuz
                    .create_playlist(title, description, track_ids)
                    .await
            }
            CatalogProvider::Deezer => {
                self.deezer
                    .create_playlist(title, description, track_ids)
                    .await
            }
        }
    }

    pub async fn add_tracks_to_playlist(
        &self,
        playlist_id: &str,
        track_ids: &[String],
    ) -> Result<()> {
        if is_tidal_id(playlist_id) {
            self.require_provider_enabled(CatalogProvider::Tidal)?;
            return self
                .tidal
                .add_tracks_to_playlist(playlist_id, track_ids)
                .await;
        }
        if is_qobuz_id(playlist_id) {
            self.require_provider_enabled(CatalogProvider::Qobuz)?;
            return self
                .qobuz
                .add_tracks_to_playlist(playlist_id, track_ids)
                .await;
        }
        if is_deezer_id(playlist_id) {
            self.require_provider_enabled(CatalogProvider::Deezer)?;
            return self
                .deezer
                .add_tracks_to_playlist(playlist_id, track_ids)
                .await;
        }
        self.require_provider_enabled(CatalogProvider::YouTubeMusic)?;
        self.ytm()
            .add_tracks_to_playlist(playlist_id, track_ids)
            .await
    }

    pub async fn remove_track_from_playlist(
        &self,
        playlist_id: &str,
        track_id: &str,
        set_video_id: Option<&str>,
    ) -> Result<()> {
        if is_tidal_id(playlist_id) {
            self.require_provider_enabled(CatalogProvider::Tidal)?;
            return self
                .tidal
                .remove_track_from_playlist(playlist_id, track_id)
                .await;
        }
        if is_qobuz_id(playlist_id) {
            self.require_provider_enabled(CatalogProvider::Qobuz)?;
            return self
                .qobuz
                .remove_track_from_playlist(playlist_id, track_id)
                .await;
        }
        if is_deezer_id(playlist_id) {
            self.require_provider_enabled(CatalogProvider::Deezer)?;
            return self
                .deezer
                .remove_track_from_playlist(playlist_id, track_id)
                .await;
        }
        self.require_provider_enabled(CatalogProvider::YouTubeMusic)?;
        self.ytm()
            .remove_from_playlist(playlist_id, track_id, set_video_id.unwrap_or(""))
            .await
    }

    pub async fn edit_playlist_metadata(
        &self,
        playlist_id: &str,
        title: Option<&str>,
        description: Option<&str>,
        privacy: Option<&str>,
    ) -> Result<()> {
        if is_tidal_id(playlist_id) {
            self.require_provider_enabled(CatalogProvider::Tidal)?;
            return self
                .tidal
                .edit_playlist_metadata(playlist_id, title, description)
                .await;
        }
        if is_qobuz_id(playlist_id) {
            self.require_provider_enabled(CatalogProvider::Qobuz)?;
            return self
                .qobuz
                .edit_playlist_metadata(playlist_id, title, description)
                .await;
        }
        if is_deezer_id(playlist_id) {
            self.require_provider_enabled(CatalogProvider::Deezer)?;
            return self
                .deezer
                .edit_playlist_metadata(playlist_id, title, description)
                .await;
        }
        self.require_provider_enabled(CatalogProvider::YouTubeMusic)?;
        self.ytm()
            .edit_playlist_metadata(playlist_id, title, description, privacy)
            .await
    }

    pub async fn delete_playlist(&self, playlist_id: &str) -> Result<()> {
        if is_tidal_id(playlist_id) {
            self.require_provider_enabled(CatalogProvider::Tidal)?;
            return self.tidal.delete_playlist(playlist_id).await;
        }
        if is_qobuz_id(playlist_id) {
            self.require_provider_enabled(CatalogProvider::Qobuz)?;
            return self.qobuz.delete_playlist(playlist_id).await;
        }
        if is_deezer_id(playlist_id) {
            self.require_provider_enabled(CatalogProvider::Deezer)?;
            return self.deezer.delete_playlist(playlist_id).await;
        }
        self.require_provider_enabled(CatalogProvider::YouTubeMusic)?;
        self.ytm().delete_playlist(playlist_id).await
    }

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
        match active {
            CatalogProvider::YouTubeMusic => {
                if !is_valid_ytm_video_id(trimmed) {
                    return Ok(());
                }
                self.ytm()
                    .report_playback(trimmed, None, duration_secs)
                    .await
            }
            CatalogProvider::Deezer => {
                if !is_deezer_id(trimmed) {
                    return Ok(());
                }
                self.deezer
                    .report_playback(trimmed, playlist_id, duration_secs)
                    .await
            }
            CatalogProvider::Tidal | CatalogProvider::Qobuz => Ok(()),
        }
    }

    /// Resolves a native Tidal, Qobuz, or Deezer stream strictly when that provider is active and signed in.
    ///
    /// Returns `Ok(None)` for non-native-provider IDs (YouTube Music, local, self-hosted, extensions).
    pub async fn resolve_native_provider_stream(
        &self,
        track_id: &str,
        quality_override: Option<StreamQualityTier>,
    ) -> Result<Option<ResolvedStream>> {
        let quality = quality_override.unwrap_or_else(|| self.audio_quality());
        if is_tidal_id(track_id) {
            self.require_provider_enabled(CatalogProvider::Tidal)?;
            let stream = self
                .tidal
                .resolve_stream_with_quality(track_id, quality)
                .await?;
            return Ok(Some(stream));
        }
        if is_qobuz_id(track_id) {
            self.require_provider_enabled(CatalogProvider::Qobuz)?;
            let stream = self
                .qobuz
                .resolve_stream_with_quality(track_id, quality)
                .await?;
            return Ok(Some(stream));
        }
        if is_deezer_id(track_id) {
            self.require_provider_enabled(CatalogProvider::Deezer)?;
            let stream = self
                .deezer
                .resolve_stream_with_quality(track_id, quality)
                .await?;
            return Ok(Some(stream));
        }
        Ok(None)
    }

    /// Returns the canonical Liked Songs collection ID for the active provider.
    pub fn active_liked_collection_id(&self) -> &'static str {
        match self.active_provider() {
            CatalogProvider::YouTubeMusic => "VLLM",
            CatalogProvider::Tidal => sonata_core::providers::TIDAL_LIKED_ID,
            CatalogProvider::Qobuz => sonata_core::providers::QOBUZ_LIKED_ID,
            CatalogProvider::Deezer => sonata_core::providers::DEEZER_LIKED_ID,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::{SystemTime, UNIX_EPOCH};

    #[tokio::test]
    async fn catalog_session_enforces_strict_provider_isolation() {
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let root = std::env::temp_dir().join(format!("sonata_catalog_session_test_{nanos}"));
        let paths = CorePaths::for_app_roots(root.join("cfg"), root.join("cache"));
        let http = Client::new();
        let ytm = YtMusicClient::new(http.clone(), sonata_core::auth::ExtractedCookies::default());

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
            sonata_core::providers::DEEZER_LIKED_ID
        );

        let _ = std::fs::remove_dir_all(&root);
    }
}
