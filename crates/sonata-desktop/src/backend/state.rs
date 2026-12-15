//! Core `BackendEngine` state struct, path/profile constructors, and stats persistence helpers.
//!
//! 1. **Engine State (`BackendEngine`)**: holds configuration, playback session, provider clients,
//!    collections, Connect handle, and per-slice `SnapshotRevisions`.
//! 2. **Path & Policy Helpers**: `linux_core_paths`, `linux_resolver_profile`, `default_audio_devices_for`,
//!    and `initial_audio_pipeline`.
//! 3. **Async Persistence**: `save_config_async`, `put_library_async`, `spawn_open_stats_db`, and
//!    `refresh_listening_stats`.

use super::types::{ExportFingerprint, InternalEvent, NavTarget, SnapshotRevisions, UiWindowCmd};
use crate::integrations::mpris::MprisUpdate;
use crate::integrations::tray::{TrayHandle, TrayState};
use reqwest::Client;
use sonata_core::auth::ExtractedCookies;
use sonata_core::lyrics::{LyricsProviderResult, LyricsState};
use sonata_core::paths::CorePaths;
use sonata_core::player::{PlaybackState, PlaybackTaskSet};
use sonata_core::playlists::PersonalPlaylist;
use sonata_core::providers::catalog::ActiveProviderState;
use sonata_core::providers::hifi::{
    FastStartMode, ResolvedMusicVideo, ResolverProfile, StreamFallbackMode, UpgradeDelivery,
};
use sonata_core::providers::local::LocalScanResult;
use sonata_core::providers::servers::{
    ServerClient, ServerHealthReport, ServerLibrary, ServerProfile, ServerSpeedTestReport,
};
use sonata_core::providers::tidal::TidalDeviceAuthSession;
use sonata_core::providers::ytmusic::{
    AlbumDetail, ArtistPage, HomeCard, HomeShelf, MoodCategoryTile, MoodChip, MusicVideoCandidate,
    RichSearchResult, YtAccountProfile, YtMusicClient,
};
use sonata_core::providers::{Playlist, Track};
use sonata_core::scrobble::{ScrobbleClient, ScrobbleConfig, ScrobbleTracker};
use sonata_core::stats::{StatsDb, StatsSummary, StatsWindow};
use sonata_runtime::auth::BrowserOption;
use sonata_runtime::automix::AutomixService;
use sonata_runtime::catalog::CatalogSession;
use sonata_runtime::config::{sanitize_audio_device, AppConfig, DEFAULT_AUDIO_DEVICE};
use sonata_runtime::connect::{ConnectHandle, PairedDeviceInfo, PendingPairRequest};
use sonata_runtime::discord::DiscordRpcHandle;
use sonata_runtime::downloads::{DownloadStore, DownloadedCollection, DownloadedTrack};
use sonata_runtime::player::mpv::audio_backend_supports_exclusive;
use sonata_runtime::player::{
    save_playback_session, AudioOutputDevice, AudioPipelineTelemetry, MixingState,
    PersistedPlaybackSession, PlaybackSessionHandle,
};
use sonata_runtime::process::LinuxStreamResolver;
use std::collections::{HashMap, HashSet};
use std::path::PathBuf;
use std::sync::atomic::AtomicU64;
use std::sync::Arc;
use std::time::{Duration, Instant};
use tokio::sync::{mpsc, watch};

pub(in crate::backend) fn linux_core_paths() -> CorePaths {
    AppConfig::default_core_paths()
}

pub(in crate::backend) fn linux_resolver_profile(config: &AppConfig) -> ResolverProfile {
    ResolverProfile {
        fast_start: FastStartMode::BoundedRange,
        upgrade_delivery: UpgradeDelivery::CacheBeforeReturn,
        fallback: StreamFallbackMode::ExternalTool,
        bootstrap_timeout: Duration::from_millis(2400),
        jiosaavn_enabled: config.effective_jiosaavn_enabled(),
        cache_limit_bytes: config.cache_limit_bytes(),
    }
}

pub(crate) fn upsert_server_profile(profiles: &mut Vec<ServerProfile>, profile: ServerProfile) {
    if let Some(existing) = profiles.iter_mut().find(|p| p.id == profile.id) {
        *existing = profile;
    } else {
        profiles.push(profile);
    }
}

pub(crate) fn default_audio_devices_for(
    lang: sonata_runtime::i18n::AppLanguage,
) -> Vec<AudioOutputDevice> {
    let s = sonata_runtime::i18n::strings(lang);
    vec![AudioOutputDevice::new(
        DEFAULT_AUDIO_DEVICE,
        s.output_device_auto,
    )]
}

pub(crate) fn initial_audio_pipeline(config: &AppConfig) -> AudioPipelineTelemetry {
    let configured_device = sanitize_audio_device(&config.audio_device);
    AudioPipelineTelemetry {
        source_label: String::new(),
        delivery: "stream".to_string(),
        configured_device: configured_device.clone(),
        active_device: configured_device.clone(),
        audio_exclusive: config.audio_exclusive,
        exclusive_supported: audio_backend_supports_exclusive(&configured_device, None),
        ..AudioPipelineTelemetry::default()
    }
}

pub(super) use sonata_runtime::player::ActiveListenSession;

pub(super) struct BackendEngine {
    pub(super) config: AppConfig,
    pub(super) paths: CorePaths,
    pub(super) cache_limit_bytes: Arc<AtomicU64>,
    pub(super) http: Client,
    pub(super) cookies: ExtractedCookies,
    pub(super) ytm: YtMusicClient,
    pub(super) catalog: Arc<CatalogSession>,
    pub(super) resolver: LinuxStreamResolver,
    pub(super) cache_db: Option<sonata_core::cache::CacheDb>,
    pub(super) session: PlaybackSessionHandle,
    pub(super) int_tx: mpsc::UnboundedSender<InternalEvent>,
    pub(super) snap_tx: watch::Sender<Arc<super::types::DesktopSnapshot>>,
    pub(super) snapshot_revision: u64,
    pub(super) revisions: SnapshotRevisions,
    pub(super) progress_tx: watch::Sender<(f64, f64)>,
    pub(super) mpris_tx: mpsc::UnboundedSender<MprisUpdate>,
    pub(super) win_tx: mpsc::UnboundedSender<UiWindowCmd>,
    pub(super) tray_handle: Option<TrayHandle>,
    pub(super) last_tray_state: TrayState,
    pub(super) window_visible: bool,
    pub(super) ui_compact: bool,
    pub(super) deferred_media_play_seq: Option<u64>,
    pub(super) hyprland_window: Option<String>,
    pub(super) active_nav: NavTarget,
    pub(super) status_line: String,
    pub(super) available_browsers: Vec<BrowserOption>,
    pub(super) signed_in_browser: Option<String>,
    pub(super) ytm_profile: Option<YtAccountProfile>,
    pub(super) user_profile: Option<YtAccountProfile>,
    pub(super) user_avatar_path: Option<PathBuf>,
    pub(super) signing_in: bool,
    pub(super) sign_in_error: Option<String>,
    pub(super) provider_state: ActiveProviderState,
    pub(super) tidal_device_auth: Option<TidalDeviceAuthSession>,
    pub(super) auth_req_id: u64,
    pub(super) ytm_playlists: Vec<Playlist>,
    pub(super) library_albums: Vec<HomeCard>,
    pub(super) library_artists: Vec<HomeCard>,
    pub(super) library_extras_loading: bool,
    pub(super) home_chips: Vec<MoodChip>,
    pub(super) active_home_chip: Option<MoodChip>,
    pub(super) home_shelves: Vec<HomeShelf>,
    pub(super) home_loading: bool,
    pub(super) home_error: Option<String>,
    pub(super) explore_shelves: Vec<HomeShelf>,
    pub(super) mood_tiles: Vec<MoodCategoryTile>,
    pub(super) explore_loading: bool,
    pub(super) mood_page_title: String,
    pub(super) mood_page_shelves: Vec<HomeShelf>,
    pub(super) mood_page_loading: bool,
    pub(super) shelf_detail: Option<HomeShelf>,
    pub(super) radio_shelves: Vec<HomeShelf>,
    pub(super) radio_loading: bool,
    pub(super) history_tracks: Vec<Track>,
    pub(super) history_loading: bool,
    pub(super) last_played_tracks: Vec<Track>,
    pub(super) recent_searches: Vec<String>,
    pub(super) search_suggestions: Vec<String>,
    pub(super) search_query: String,
    pub(super) search_results: Vec<Track>,
    pub(super) search_rich: RichSearchResult,
    pub(super) search_loading: bool,
    pub(super) playlist_id: Option<String>,
    pub(super) playlist_heading: String,
    pub(super) playlist_subtitle: String,
    pub(super) playlist_cover_url: Option<String>,
    pub(super) playlist_editable: bool,
    pub(super) playlist_tracks: Vec<Track>,
    pub(super) playlist_loading: bool,
    pub(super) active_queue_playlist_id: Option<String>,
    pub(super) prefetched_autoplay_seed: Option<String>,
    pub(super) prefetched_autoplay_tracks: Vec<Track>,
    pub(super) album_detail: Option<AlbumDetail>,
    pub(super) album_loading: bool,
    pub(super) album_error: Option<String>,
    pub(super) artist_page: Option<ArtistPage>,
    pub(super) artist_banner_url: Option<String>,
    pub(super) artist_loading: bool,
    pub(super) artist_error: Option<String>,
    pub(super) liked_track_ids: HashSet<String>,
    pub(super) playback: PlaybackState,
    pub(super) muted: bool,
    pub(super) lyrics: LyricsState,
    pub(super) lyrics_providers: Vec<LyricsProviderResult>,
    pub(super) active_lyrics_provider_id: Option<String>,
    pub(super) lyrics_offset_ms: i32,
    pub(super) art_path: Option<PathBuf>,
    pub(super) motion_cover_path: Option<PathBuf>,
    pub(super) motion_cover_attempted_play_seq: Option<u64>,
    pub(super) missing_motion_covers: HashMap<String, Instant>,
    pub(super) ambient_rgb: (u8, u8, u8),
    pub(super) spotify_notice: Option<String>,
    pub(super) update_info: Option<sonata_core::updater::UpdateCheckResult>,
    pub(super) checking_updates: bool,
    pub(super) home_req_id: u64,
    pub(super) explore_req_id: u64,
    pub(super) mood_req_id: u64,
    pub(super) radio_req_id: u64,
    pub(super) search_req_id: u64,
    pub(super) suggest_req_id: u64,
    pub(super) playlist_req_id: u64,
    pub(super) album_req_id: u64,
    pub(super) artist_req_id: u64,
    pub(super) play_seq: u64,
    pub(super) media_tasks: PlaybackTaskSet,
    pub(super) upgrading_quality: bool,
    pub(super) cover_started_play_seq: Option<u64>,
    pub(super) config_dirty: bool,
    pub(super) last_exported_state: Option<ExportFingerprint>,
    pub(super) last_lyrics_export_key: Option<String>,
    pub(super) playback_speed: f64,
    pub(super) skip_silence: bool,
    pub(super) bit_transparent_dsp: bool,
    pub(super) audio_devices: Vec<AudioOutputDevice>,
    pub(super) audio_pipeline: AudioPipelineTelemetry,
    pub(super) mixing_state: Option<MixingState>,
    pub(super) last_auto_eq_device: Option<String>,
    pub(super) sleep_timer_deadline: Option<Instant>,
    pub(super) last_published_sleep_mins: Option<u64>,
    pub(super) video_mode: bool,
    pub(super) video_loading: bool,
    pub(super) music_video_candidate: Option<MusicVideoCandidate>,
    pub(super) resolved_music_video: Option<ResolvedMusicVideo>,
    pub(super) audio_stream_badge_backup: Option<String>,
    pub(super) translated_lyrics: Option<Vec<String>>,
    pub(super) romanized_lyrics: Option<Vec<String>>,
    pub(super) discord_rpc: DiscordRpcHandle,
    pub(super) download_store: Option<DownloadStore>,
    pub(super) downloaded_tracks: Vec<DownloadedTrack>,
    pub(super) downloaded_collections: Vec<DownloadedCollection>,
    pub(super) synced_collection_ids: HashSet<String>,
    pub(super) downloaded_track_ids: HashSet<String>,
    pub(super) downloading_track_ids: HashSet<String>,
    pub(super) upgrading_downloads: bool,
    pub(super) last_smart_sync_at: Option<Instant>,
    pub(super) in_flight_collection_owners:
        HashMap<String, Vec<sonata_runtime::downloads::DownloadCollectionRef>>,
    pub(super) collection_download_tasks: HashMap<String, tokio::task::JoinHandle<()>>,
    pub(super) downloads_total_bytes: u64,
    pub(super) server_client: ServerClient,
    pub(super) server_profiles: Vec<ServerProfile>,
    pub(super) server_statuses: HashMap<String, String>,
    pub(super) server_health: HashMap<String, ServerHealthReport>,
    pub(super) server_speed_tests: HashMap<String, ServerSpeedTestReport>,
    pub(super) server_speed_testing: HashSet<String>,
    pub(super) active_server_id: Option<String>,
    pub(super) server_libraries: Vec<ServerLibrary>,
    pub(super) server_artists: Vec<HomeCard>,
    pub(super) server_albums: Vec<HomeCard>,
    pub(super) server_playlists: Vec<Playlist>,
    pub(super) server_tracks: Vec<Track>,
    pub(super) server_current_folder: Option<String>,
    pub(super) server_loading: bool,
    pub(super) server_req_id: u64,
    pub(super) server_test_result: Option<Result<String, String>>,
    pub(super) local_scan: LocalScanResult,
    pub(super) local_scanning: bool,
    pub(super) local_scan_req_id: u64,
    pub(super) personal_playlists: Vec<PersonalPlaylist>,
    pub(super) scrobble_config: ScrobbleConfig,
    pub(super) scrobble_client: ScrobbleClient,
    pub(super) scrobble_tracker: Option<ScrobbleTracker>,
    pub(super) scrobble_last_error: Option<String>,
    pub(super) active_listen_session: Option<ActiveListenSession>,
    pub(super) stats_db: Option<StatsDb>,
    pub(super) stats_window: StatsWindow,
    pub(super) stats_summary: StatsSummary,
    pub(super) stats_loading: bool,
    pub(super) connect_handle: Option<ConnectHandle>,
    pub(super) connect_cmd_rx: Option<mpsc::Receiver<sonata_core::connect::ConnectCommand>>,
    pub(super) connect_pair_rx: Option<watch::Receiver<Vec<PendingPairRequest>>>,
    pub(super) connect_pin: Option<String>,
    pub(super) connect_http_port: Option<u16>,
    pub(super) connect_paired_devices: Vec<PairedDeviceInfo>,
    pub(super) connect_pending_pair: Option<PendingPairRequest>,
    pub(super) connect_error: Option<String>,
    pub(super) pending_connect_seek: Option<(String, f64)>,
    pub(super) automix_service: AutomixService,
    pub(super) automix_downloading: bool,
    pub(super) automix_error: Option<String>,
    pub(super) last_session_persist_at: Option<Instant>,
    #[cfg(test)]
    pub(super) suppress_config_save: bool,
}

impl BackendEngine {
    pub(super) fn save_config_async(&self) {
        #[cfg(test)]
        if self.suppress_config_save {
            return;
        }
        let cfg = self.config.clone();
        tokio::task::spawn_blocking(move || {
            if let Err(err) = cfg.save() {
                tracing::warn!(?err, "failed to save desktop config");
            }
        });
    }

    pub(super) fn persist_playback_session_async(&mut self) {
        #[cfg(test)]
        if self.suppress_config_save {
            return;
        }
        let pos = self.interpolated_position();
        let snapshot = PersistedPlaybackSession::from_playback(
            &self.playback.queue,
            self.playback.current_index,
            &self.playback.history,
            pos,
            self.active_queue_playlist_id.clone(),
            self.playback.stream_badge.clone(),
        );
        let path = self.paths.playback_session_path();
        self.last_session_persist_at = Some(Instant::now());
        tokio::task::spawn_blocking(move || {
            if let Err(err) = save_playback_session(&path, snapshot.as_ref()) {
                tracing::warn!(
                    client = "desktop",
                    ?err,
                    "failed to persist playback session"
                );
            }
        });
    }

    pub(super) fn maybe_persist_playback_session_tick(&mut self) {
        if self
            .last_session_persist_at
            .is_none_or(|at| at.elapsed() >= Duration::from_secs(5))
        {
            self.persist_playback_session_async();
        }
    }

    pub(super) fn put_library_async(&self, source: &'static str, playlists: Vec<Playlist>) {
        if let Some(db) = self.cache_db.clone() {
            tokio::task::spawn_blocking(move || {
                db.put_library(source, &playlists);
            });
        }
    }

    pub(super) fn session_policy(&self) -> sonata_runtime::player::SessionPolicy {
        sonata_runtime::player::SessionPolicy {
            hifi_substitution: self.config.hifi_substitution,
            jiosaavn_enabled: self.config.effective_jiosaavn_enabled(),
            cache_enabled: self.config.cache_limit_gb > 0,
        }
    }

    pub(super) fn spawn_open_stats_db(&mut self) {
        let paths = self.paths.clone();
        let int_tx = self.int_tx.clone();
        tokio::task::spawn_blocking(move || {
            let db = match StatsDb::open_with_paths(&paths) {
                Ok(db) => Some(db),
                Err(err) => {
                    tracing::warn!(client = "desktop", error = %err, "failed to open stats.db");
                    None
                }
            };
            let _ = int_tx.send(InternalEvent::StatsDbOpened(db));
        });
    }

    pub(super) fn refresh_listening_stats(&mut self, window: StatsWindow) {
        self.stats_window = window;
        let Some(db) = self.stats_db.clone() else {
            self.stats_loading = false;
            self.revisions.stats = self.revisions.stats.wrapping_add(1);
            return;
        };
        self.stats_loading = true;
        self.revisions.stats = self.revisions.stats.wrapping_add(1);
        let int_tx = self.int_tx.clone();
        tokio::task::spawn_blocking(move || {
            let summary = db.query_summary(window).unwrap_or_default();
            let _ = int_tx.send(InternalEvent::StatsLoaded { window, summary });
        });
    }
}
