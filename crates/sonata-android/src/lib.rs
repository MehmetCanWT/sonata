//! Cancellable async UniFFI Android bridge exposing `sonata-core` to Kotlin and Jetpack Compose.
//!
//! 1. **Engine Lifecycle (`lib`, `auth_browse`)**: `SonataAndroidEngine` owns the shared HTTP client,
//!    `CorePaths`, SQLite `CacheDb`, `YtMusicClient`, and `StreamResolver`, initialized with Android's
//!    private directories and persisted YouTube Music WebView session cookies. Async methods execute
//!    on UniFFI's Tokio runtime (`#[uniffi::export(async_runtime = "tokio")]`) with native Kotlin
//!    coroutine cancellation and no private blocking executor.
//! 2. **FFI Models & Errors (`error`, `media_types`, `domain_types`)**: UniFFI record/enum DTOs,
//!    redacted `SonataAndroidError`, and pure lyrics/FLAC parsers mirroring `sonata-core` contracts.
//! 3. **Domain Submodules (`playlists_playback`, `extensions_media`, `servers`, `personal_stats`,
//!    `automix`)**: Cancellable async operations with blocking disk/SQLite I/O offloaded to
//!    `tokio::task::spawn_blocking`.

mod auth_browse;
mod automix;
mod domain_types;
mod error;
mod extensions_media;
mod media_types;
mod personal_stats;
mod playlists_playback;
mod servers;
#[cfg(test)]
mod tests;

pub use domain_types::{
    AndroidAlbumStat, AndroidArtistStat, AndroidAutomixModelsStatus, AndroidBeatThisMel,
    AndroidDecodedBeats, AndroidDeduplicateResult, AndroidIntroOutroAndRms, AndroidLastFmConfig,
    AndroidListenBrainzConfig, AndroidPersonalPlaylist, AndroidScrobbleConfig, AndroidServerAlbum,
    AndroidServerHealthReport, AndroidServerKind, AndroidServerLibrary, AndroidServerProfile,
    AndroidServerSearchResult, AndroidServerSpeedTestReport, AndroidSolvedCipher,
    AndroidSourceStat, AndroidStatsSummary, AndroidStatsWindow, AndroidTrackAnalysis,
    AndroidTrackStat, AndroidTransitionPlan, AndroidUmxhqStft, AndroidWebDavListing,
};
pub use error::SonataAndroidError;
pub use media_types::{
    parse_flac_header, parse_lyrics_text, parse_ttml_lyrics, AndroidAccountProfile,
    AndroidActiveProviderState, AndroidArtistPage, AndroidAudioQualityTier, AndroidCatalogProvider,
    AndroidExploreFeed, AndroidFlacHeaderMetadata, AndroidHeader, AndroidHomeCard,
    AndroidHomeCardKind, AndroidHomeShelf, AndroidJioSaavnStream, AndroidLyricLine,
    AndroidLyricWord, AndroidLyricsProviderResult, AndroidLyricsSyncKind, AndroidMoodCategory,
    AndroidMoodChip, AndroidMotionMedia, AndroidMusicVideoCandidate, AndroidMusicVideoSyncSegment,
    AndroidPlaylist, AndroidProviderAccountStatus, AndroidProviderCapabilities, AndroidReplayGain,
    AndroidResolvedMusicVideo, AndroidResolvedStream, AndroidTidalDeviceAuthPollOutcome,
    AndroidTidalDeviceAuthSession, AndroidTidalPkceAuthStart, AndroidTrack, AndroidUpdateInfo,
    AndroidVideoQualityStream,
};

use media_types::lyrics_state_to_android;
use serde::de::DeserializeOwned;
use serde::Serialize;
use sonata_core::auth::{write_private_file_atomic, ExtractedCookies};
use sonata_core::cache::{CacheDb, DEFAULT_CACHE_LIMIT_BYTES};
use sonata_core::extensions::ExtensionManager;
use sonata_core::lyrics;
use sonata_core::paths::CorePaths;
use sonata_core::playlists::PersonalPlaylistStore;
use sonata_core::providers::catalog::ProviderCapabilities;
use sonata_core::providers::deezer::DeezerClient;
use sonata_core::providers::hifi::{
    FastStartMode, JsCipherBridge, ResolverProfile, SolvedCipherPair, StreamFallbackMode,
    StreamResolver, UpgradeDelivery,
};
use sonata_core::providers::qobuz::QobuzClient;
use sonata_core::providers::servers::{
    jellyfin, load_server_profiles, parse_server_item_id, webdav, ServerClient, ServerKind,
    ServerProfile,
};
use sonata_core::providers::tidal::TidalClient;
use sonata_core::providers::ytmusic::YtMusicClient;
use sonata_core::providers::{CatalogProvider, StreamQualityTier};
use sonata_core::scrobble::{ScrobbleClient, ScrobbleConfig};
use sonata_core::stats::StatsDb;
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::atomic::AtomicBool;
use std::sync::{Arc, RwLock};
use std::time::{SystemTime, UNIX_EPOCH};

const CACHE_PROFILE_FILE: &str = "android_profile.json";
const CACHE_HOME_FILE: &str = "android_home.json";
const CACHE_PLAYLISTS_FILE: &str = "android_playlists.json";

pub(crate) fn profile_cache_file(provider: CatalogProvider) -> String {
    format!("android_profile_{}.json", provider.as_key())
}

pub(crate) fn playlists_cache_file(provider: CatalogProvider) -> String {
    format!("android_playlists_{}.json", provider.as_key())
}

pub(crate) fn load_provider_cached_json<T: DeserializeOwned>(
    dir: &Path,
    provider: CatalogProvider,
    partitioned_name: &str,
    legacy_ytm_name: &str,
) -> Option<T> {
    if let Some(value) = load_cached_json_from(dir, partitioned_name) {
        return Some(value);
    }
    if provider == CatalogProvider::YouTubeMusic {
        return load_cached_json_from(dir, legacy_ytm_name);
    }
    None
}

fn save_cached_json_in<T: Serialize>(dir: &Path, file_name: &str, value: &T) {
    let Ok(bytes) = serde_json::to_vec(value) else {
        return;
    };
    let _ = write_private_file_atomic(&dir.join(file_name), &bytes);
}

async fn run_blocking<T, E, F>(label: &'static str, f: F) -> Result<T, SonataAndroidError>
where
    T: Send + 'static,
    E: Into<SonataAndroidError> + Send + 'static,
    F: FnOnce() -> Result<T, E> + Send + 'static,
{
    tokio::task::spawn_blocking(f)
        .await
        .map_err(|err| SonataAndroidError::Internal {
            reason: format!("{label} task failed: {err}"),
        })?
        .map_err(Into::into)
}

fn load_cached_json_from<T: DeserializeOwned>(dir: &Path, file_name: &str) -> Option<T> {
    let path = dir.join(file_name);
    let data = fs::read(path).ok()?;
    serde_json::from_slice(&data).ok()
}

fn remove_cached_json_from(dir: &Path, file_name: &str) {
    let path: PathBuf = Path::join(dir, file_name);
    let _ = fs::remove_file(path);
}

uniffi::setup_scaffolding!();

fn android_core_paths(config_dir: &str, cache_dir: &str) -> CorePaths {
    CorePaths::for_app_roots(config_dir, cache_dir)
}

fn android_resolver_profile() -> ResolverProfile {
    ResolverProfile {
        fast_start: FastStartMode::DirectUrl,
        upgrade_delivery: UpgradeDelivery::ReturnRemoteStream,
        fallback: StreamFallbackMode::InnerTubeOnly,
        bootstrap_timeout: std::time::Duration::from_millis(8500),
        jiosaavn_enabled: false,
        cache_limit_bytes: DEFAULT_CACHE_LIMIT_BYTES,
    }
}

#[uniffi::export(callback_interface)]
pub trait AndroidJsCipherSolver: Send + Sync {
    fn ensure_loaded(&self, player_hash: String, hooked_script: String) -> bool;
    fn solve(&self, player_hash: String, sig: String, n: String) -> Option<AndroidSolvedCipher>;
}

struct AndroidCipherBridgeAdapter {
    solver: Box<dyn AndroidJsCipherSolver>,
    loaded_hash: std::sync::Mutex<Option<String>>,
}

impl JsCipherBridge for AndroidCipherBridgeAdapter {
    fn ensure_loaded(&self, player_hash: &str, hooked_script: &str) -> bool {
        {
            let guard = self
                .loaded_hash
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            if guard.as_deref() == Some(player_hash) {
                return true;
            }
        }
        let ok = self
            .solver
            .ensure_loaded(player_hash.to_string(), hooked_script.to_string());
        if ok {
            let mut guard = self
                .loaded_hash
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            *guard = Some(player_hash.to_string());
        }
        ok
    }

    fn solve(&self, player_hash: &str, sig: &str, n: &str) -> Option<SolvedCipherPair> {
        let solved = self
            .solver
            .solve(player_hash.to_string(), sig.to_string(), n.to_string())?;
        Some(SolvedCipherPair {
            sig: solved.sig,
            n: solved.n,
        })
    }
}

struct AuthSession {
    active_provider: CatalogProvider,
    cookies: ExtractedCookies,
    ytm: YtMusicClient,
    tidal: TidalClient,
    qobuz: QobuzClient,
    deezer: DeezerClient,
    resolver: StreamResolver,
}

#[derive(uniffi::Object)]
pub struct SonataAndroidEngine {
    http: reqwest::Client,
    paths: CorePaths,
    cache_db: Option<CacheDb>,
    cipher_bridge: RwLock<Option<Arc<dyn JsCipherBridge>>>,
    language: RwLock<String>,
    audio_quality: RwLock<StreamQualityTier>,
    session: RwLock<AuthSession>,
    server_lock: Arc<tokio::sync::Mutex<()>>,
    server_id_seq: std::sync::atomic::AtomicU64,
    personal_playlists: PersonalPlaylistStore,
    scrobble_lock: Arc<tokio::sync::Mutex<()>>,
    scrobble_client: ScrobbleClient,
    stats_db: Arc<std::sync::Mutex<Option<StatsDb>>>,
    automix_download_lock: Arc<tokio::sync::Mutex<()>>,
    automix_downloading: Arc<AtomicBool>,
    automix_last_error: Arc<RwLock<Option<String>>>,
    extensions: Arc<ExtensionManager>,
}

impl SonataAndroidEngine {
    async fn invalidate_cached_playlists(&self) {
        let provider = self.current_active_provider();
        let cache_dir = self.paths.cache_dir.clone();
        let file = playlists_cache_file(provider);
        let _ = tokio::task::spawn_blocking(move || {
            remove_cached_json_from(&cache_dir, &file);
            if provider == CatalogProvider::YouTubeMusic {
                remove_cached_json_from(&cache_dir, CACHE_PLAYLISTS_FILE);
            }
        })
        .await;
    }

    pub(crate) fn current_active_provider(&self) -> CatalogProvider {
        self.session
            .read()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .active_provider
    }

    pub(crate) fn is_provider_signed_in(&self, provider: CatalogProvider) -> bool {
        let guard = self
            .session
            .read()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        match provider {
            CatalogProvider::YouTubeMusic => guard.cookies.has_ytm_auth(),
            CatalogProvider::Tidal => guard.tidal.is_authenticated_sync(),
            CatalogProvider::Qobuz => guard.qobuz.is_authenticated_sync(),
            CatalogProvider::Deezer => guard.deezer.is_authenticated_sync(),
        }
    }

    pub(crate) fn is_provider_enabled(&self, provider: CatalogProvider) -> bool {
        self.current_active_provider() == provider && self.is_provider_signed_in(provider)
    }

    pub(crate) fn first_signed_in_provider(&self) -> Option<CatalogProvider> {
        [
            CatalogProvider::Deezer,
            CatalogProvider::Tidal,
            CatalogProvider::Qobuz,
            CatalogProvider::YouTubeMusic,
        ]
        .into_iter()
        .find(|&p| self.is_provider_signed_in(p))
    }

    pub(crate) fn require_provider_enabled(
        &self,
        provider: CatalogProvider,
    ) -> Result<(), SonataAndroidError> {
        if self.is_provider_enabled(provider) {
            return Ok(());
        }
        let label = match provider {
            CatalogProvider::YouTubeMusic => "YouTube Music",
            CatalogProvider::Tidal => "Tidal",
            CatalogProvider::Qobuz => "Qobuz",
            CatalogProvider::Deezer => "Deezer",
        };
        Err(SonataAndroidError::AuthRequired {
            reason: format!("{label} is disabled or not signed in"),
        })
    }

    pub(crate) fn require_active_signed_in_provider(
        &self,
    ) -> Result<CatalogProvider, SonataAndroidError> {
        let active = self.current_active_provider();
        self.require_provider_enabled(active)?;
        Ok(active)
    }

    pub(crate) fn current_tidal(&self) -> TidalClient {
        self.session
            .read()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .tidal
            .clone()
    }

    pub(crate) fn current_qobuz(&self) -> QobuzClient {
        self.session
            .read()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .qobuz
            .clone()
    }

    pub(crate) fn current_deezer(&self) -> DeezerClient {
        self.session
            .read()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .deezer
            .clone()
    }

    pub(crate) fn build_active_provider_state(&self) -> AndroidActiveProviderState {
        let active_provider = self.current_active_provider();
        let tidal_prof = self
            .current_tidal()
            .cached_profile_sync()
            .map(AndroidAccountProfile::from);
        let qobuz_prof = self
            .current_qobuz()
            .cached_profile_sync()
            .map(AndroidAccountProfile::from);
        let deezer_prof = self
            .current_deezer()
            .cached_profile_sync()
            .map(AndroidAccountProfile::from);
        let accounts = [
            CatalogProvider::YouTubeMusic,
            CatalogProvider::Tidal,
            CatalogProvider::Qobuz,
            CatalogProvider::Deezer,
        ]
        .into_iter()
        .map(|provider| {
            let signed_in = self.is_provider_signed_in(provider);
            let profile = if signed_in {
                match provider {
                    CatalogProvider::YouTubeMusic => {
                        load_provider_cached_json::<AndroidAccountProfile>(
                            &self.paths.cache_dir,
                            provider,
                            &profile_cache_file(provider),
                            CACHE_PROFILE_FILE,
                        )
                    }
                    CatalogProvider::Tidal => tidal_prof.clone().or_else(|| {
                        load_provider_cached_json::<AndroidAccountProfile>(
                            &self.paths.cache_dir,
                            provider,
                            &profile_cache_file(provider),
                            CACHE_PROFILE_FILE,
                        )
                    }),
                    CatalogProvider::Qobuz => qobuz_prof.clone().or_else(|| {
                        load_provider_cached_json::<AndroidAccountProfile>(
                            &self.paths.cache_dir,
                            provider,
                            &profile_cache_file(provider),
                            CACHE_PROFILE_FILE,
                        )
                    }),
                    CatalogProvider::Deezer => deezer_prof.clone().or_else(|| {
                        load_provider_cached_json::<AndroidAccountProfile>(
                            &self.paths.cache_dir,
                            provider,
                            &profile_cache_file(provider),
                            CACHE_PROFILE_FILE,
                        )
                    }),
                }
            } else {
                None
            };
            AndroidProviderAccountStatus {
                provider: provider.into(),
                signed_in,
                profile,
            }
        })
        .collect();
        AndroidActiveProviderState {
            active_provider: active_provider.into(),
            capabilities: ProviderCapabilities::for_provider(active_provider).into(),
            accounts,
        }
    }

    fn server_client(&self) -> ServerClient {
        ServerClient::new().with_cache_dir(self.paths.cache_dir.clone())
    }

    async fn fetch_server_lyrics_internal(&self, track_id: &str) -> Vec<AndroidLyricLine> {
        let Some(item_ref) = parse_server_item_id(track_id) else {
            return Vec::new();
        };
        let Ok(profile) = self.find_server_profile(&item_ref.server_id).await else {
            return Vec::new();
        };
        let raw_opt = match item_ref.kind {
            ServerKind::WebDav => webdav::fetch_lyrics(&profile, &item_ref.item_id)
                .await
                .ok()
                .flatten(),
            ServerKind::Jellyfin => jellyfin::fetch_lyrics(&profile, &item_ref.item_id)
                .await
                .ok()
                .flatten(),
            ServerKind::Subsonic | ServerKind::Smb => None,
        };
        let Some(raw) = raw_opt else {
            return Vec::new();
        };
        lyrics_state_to_android(lyrics::parse_lyrics_auto(&raw))
    }

    async fn load_servers_internal(&self) -> Result<Vec<ServerProfile>, SonataAndroidError> {
        let paths = self.paths.clone();
        let profiles = tokio::task::spawn_blocking(move || load_server_profiles(&paths))
            .await
            .map_err(|err| SonataAndroidError::Internal {
                reason: format!("Server config read task failed: {err}"),
            })??;
        Ok(profiles)
    }

    async fn find_server_profile(
        &self,
        server_id: &str,
    ) -> Result<ServerProfile, SonataAndroidError> {
        let profiles = self.load_servers_internal().await?;
        profiles
            .into_iter()
            .find(|p| p.id == server_id)
            .ok_or_else(|| SonataAndroidError::NotFound {
                reason: format!("Music server `{server_id}` was not found"),
            })
    }

    async fn find_server_for_item(
        &self,
        encoded_id: &str,
    ) -> Result<
        (
            ServerProfile,
            sonata_core::providers::servers::ServerItemRef,
        ),
        SonataAndroidError,
    > {
        let item_ref =
            parse_server_item_id(encoded_id).ok_or_else(|| SonataAndroidError::NotFound {
                reason: format!("Invalid self-hosted server item ID `{encoded_id}`"),
            })?;
        let profile = self.find_server_profile(&item_ref.server_id).await?;
        if profile.kind != item_ref.kind {
            return Err(SonataAndroidError::NotFound {
                reason: format!(
                    "Server `{}` protocol mismatch for item `{encoded_id}`",
                    profile.id
                ),
            });
        }
        Ok((profile, item_ref))
    }

    fn generate_server_id(&self, kind: ServerKind) -> String {
        let nanos = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map_or(0, |d| d.as_nanos());
        let seq = self
            .server_id_seq
            .fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        let prefix = match kind {
            ServerKind::Jellyfin => "jf",
            ServerKind::Subsonic => "sub",
            ServerKind::WebDav => "dav",
            ServerKind::Smb => "smb",
        };
        format!("{prefix}-{nanos}-{seq}")
    }

    async fn ensure_jellyfin_auth_if_needed(
        &self,
        mut profile: ServerProfile,
    ) -> Result<ServerProfile, SonataAndroidError> {
        if profile.kind != ServerKind::Jellyfin {
            return Ok(profile);
        }
        let has_token = profile
            .access_token
            .as_deref()
            .is_some_and(|t| !t.trim().is_empty())
            || profile
                .api_key
                .as_deref()
                .is_some_and(|k| !k.trim().is_empty());
        if has_token {
            return Ok(profile);
        }
        let username = profile
            .username
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty());
        let password = profile.password.as_deref().filter(|s| !s.is_empty());
        if let (Some(user), Some(pass)) = (username, password) {
            let device_id = if profile.id.trim().is_empty() {
                "sonata-android".to_string()
            } else {
                profile.id.clone()
            };
            let auth = jellyfin::authenticate_by_name_with_policy(
                &profile.base_url,
                user,
                pass,
                &device_id,
                profile.allow_insecure_lan_http,
            )
            .await?;
            profile.access_token = Some(auth.access_token);
            if profile
                .user_id
                .as_deref()
                .is_none_or(|id| id.trim().is_empty())
                && !auth.user_id.trim().is_empty()
            {
                profile.user_id = Some(auth.user_id);
            }
        }
        Ok(profile)
    }

    fn current_ytm(&self) -> YtMusicClient {
        self.session
            .read()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .ytm
            .clone()
    }

    fn current_resolver(&self) -> StreamResolver {
        self.session
            .read()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .resolver
            .clone()
    }

    fn current_language(&self) -> String {
        self.language
            .read()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .clone()
    }

    pub(crate) fn current_audio_quality(&self) -> StreamQualityTier {
        *self
            .audio_quality
            .read()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
    }

    #[expect(
        clippy::too_many_arguments,
        reason = "constructs all native provider clients and StreamResolver for AuthSession"
    )]
    fn build_session(
        http: &reqwest::Client,
        paths: &CorePaths,
        cache_db: Option<CacheDb>,
        active_provider: CatalogProvider,
        cookies: ExtractedCookies,
        cipher_bridge: Option<Arc<dyn JsCipherBridge>>,
        extensions: Arc<ExtensionManager>,
        language: &str,
        audio_quality: StreamQualityTier,
    ) -> AuthSession {
        let ytm = YtMusicClient::new(http.clone(), cookies.clone()).with_language(language);
        let tidal = TidalClient::new(http.clone(), paths.clone()).with_language(language);
        let qobuz = QobuzClient::new(http.clone(), paths.clone()).with_language(language);
        let deezer = DeezerClient::new(http.clone(), paths.clone()).with_language(language);
        let resolver = StreamResolver::with_profile(
            http.clone(),
            ytm.clone(),
            cookies.clone(),
            cache_db,
            paths.clone(),
            android_resolver_profile(),
        );
        resolver.set_extension_manager(extensions);
        resolver.set_quality_tier(audio_quality);
        if let Some(bridge) = cipher_bridge {
            resolver.set_js_cipher_bridge(bridge);
        }
        AuthSession {
            active_provider,
            cookies,
            ytm,
            tidal,
            qobuz,
            deezer,
            resolver,
        }
    }

    async fn load_scrobble_config_internal(&self) -> Result<ScrobbleConfig, SonataAndroidError> {
        let paths = self.paths.clone();
        let cfg = tokio::task::spawn_blocking(move || ScrobbleConfig::load_from_paths(&paths))
            .await
            .map_err(|err| SonataAndroidError::Internal {
                reason: format!("Scrobble config read task failed: {err}"),
            })??;
        Ok(cfg)
    }

    fn open_or_get_stats_db_blocking(
        stats_db: &Arc<std::sync::Mutex<Option<StatsDb>>>,
        paths: &CorePaths,
    ) -> Result<StatsDb, SonataAndroidError> {
        let mut guard = stats_db
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        if let Some(existing) = guard.as_ref() {
            return Ok(existing.clone());
        }
        let opened = StatsDb::open_with_paths(paths)?;
        *guard = Some(opened.clone());
        Ok(opened)
    }

    fn current_unix_secs() -> u64 {
        SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map_or(0, |d| d.as_secs())
    }
}
