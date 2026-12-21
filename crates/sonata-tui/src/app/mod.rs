//! Application coordinator, state container, and event dispatcher for the Sonata terminal UI.
//!
//! 1. **Submodules**: exposes `state`, `playback`, and `library`, re-exporting all state and event types from `state`.
//! 2. **App Container**: `App` owns UI state, provider clients, cache database, the shared `PlaybackSessionHandle`, and client-local media tasks.
//! 3. **Lifecycle & Events**: `App::new`, `start_background_init`, `handle_app_event`, `handle_session_event`, `tick_playback`, and `shutdown_playback_tasks` drive the TUI loop.

pub(crate) mod library;
pub(crate) mod playback;
pub(crate) mod state;

pub(crate) use state::*;

use crate::theme::Theme;
use crate::theme_tui::TuiTheme;
use crate::ui::fx::UiEffects;
use ratatui::layout::Rect;
use ratatui::widgets::{ListState, TableState};
use ratatui_image::picker::{Picker, ProtocolType};
use ratatui_image::protocol::StatefulProtocol;
use reqwest::Client;
use sonata_core::auth::ExtractedCookies;
use sonata_core::cache::{
    enforce_media_cache_limit_async, start_media_cache_maintenance, CacheDb,
    MediaCacheMaintenanceHandle,
};
use sonata_core::connect::ConnectCommand;
use sonata_core::lyrics::{LyricsProviderResult, LyricsState};
use sonata_core::paths::CorePaths;
use sonata_core::player::PlaybackState;
use sonata_core::providers::hifi::{
    FastStartMode, ResolverProfile, StreamFallbackMode, UpgradeDelivery,
};
use sonata_core::providers::spotify::SpotifyClient;
use sonata_core::providers::ytmusic::YtMusicClient;
use sonata_core::providers::{build_http_client, CatalogProvider, Playlist, ProviderSource, Track};
use sonata_core::redaction::sensitive_text;
use sonata_core::scrobble::{ScrobbleClient, ScrobbleConfig};
use sonata_core::stats::{StatsDb, StatsSummary, StatsWindow, TasteProfileSummary};
use sonata_core::updater::UpdateCheckResult;
use sonata_runtime::auth::extract_browser_cookies;
use sonata_runtime::automix::AutomixService;
use sonata_runtime::config::{
    sanitize_audio_device, sanitize_crossfade_secs, sanitize_eq_bands, sanitize_eq_preamp_db,
    AppConfig,
};
use sonata_runtime::connect::{
    ConnectHandle, ConnectServerConfig, PairedDeviceInfo, PendingPairRequest,
};
use sonata_runtime::hyprland;
use sonata_runtime::player::{
    AudioDspController, AudioOutputDevice, AudioPipelineTelemetry, ListenTelemetryController,
    MixingState, MpvEvent, PlaybackAudioDriver, PlaybackSession, PlaybackSessionConfig,
    PlaybackSessionHandle, PlaybackStreamSource, SessionCommand, SessionEvent, SessionPolicy,
    TrackMediaLoader,
};
use sonata_runtime::process::LinuxStreamResolver;
use std::collections::VecDeque;
use std::sync::atomic::AtomicU64;
#[cfg(test)]
use std::sync::atomic::AtomicUsize;
#[cfg(test)]
use std::sync::atomic::Ordering;
use std::sync::Arc;
use std::time::{Duration, Instant};
use tokio::sync::{mpsc, watch};

fn linux_core_paths() -> CorePaths {
    AppConfig::default_core_paths()
}

fn linux_resolver_profile(config: &AppConfig) -> ResolverProfile {
    ResolverProfile {
        fast_start: FastStartMode::BoundedRange,
        upgrade_delivery: UpgradeDelivery::CacheBeforeReturn,
        fallback: StreamFallbackMode::ExternalTool,
        bootstrap_timeout: Duration::from_millis(2400),
        jiosaavn_enabled: config.effective_jiosaavn_enabled(),
        cache_limit_bytes: config.cache_limit_bytes(),
    }
}

pub(crate) struct App {
    pub config: AppConfig,
    pub themes: Vec<Theme>,
    pub base_theme: Theme,
    pub theme: TuiTheme,
    pub hyprland_window: Option<String>,
    pub hyprland_probe_inflight: bool,
    pub picker: Picker,
    pub album_art: Option<StatefulProtocol>,
    pub album_art_track_id: Option<String>,
    pub resolved_art_path: Option<std::path::PathBuf>,
    pub kitty_art_png: Option<Vec<u8>>,
    pub motion_cover_path: Option<std::path::PathBuf>,
    pub anim_art_frames: Vec<(Option<StatefulProtocol>, Vec<u8>)>,
    pub anim_art_idx: usize,
    pub anim_fps: f32,
    pub last_anim_step: Instant,
    pub last_art_rect: Option<Rect>,
    pub kitty_drawn_track: Option<(String, Rect)>,
    pub kitty_motion_uploaded_track: Option<String>,
    pub kitty_motion_uploaded_frames: Vec<Option<Rect>>,
    pub kitty_motion_count: usize,
    pub lyrics: LyricsState,
    pub lyrics_providers: Vec<LyricsProviderResult>,
    pub active_lyrics_provider_id: Option<String>,
    pub lyrics_manual_scroll_until: Option<Instant>,
    pub lyrics_scroll_row: f32,
    pub lyrics_scroll_target: f32,
    pub lyrics_scroll_vel: f32,
    pub lyrics_scroll_init: bool,
    pub lyrics_last_step: Instant,
    pub lyrics_prev_active: Option<usize>,
    pub lyrics_cur_active: Option<usize>,
    pub lyrics_changed_at: Instant,
    pub lyrics_offset_ms: i32,
    pub lyrics_cache_rev: u64,
    pub lyrics_layout_cache: Option<TuiLyricsLayoutCache>,
    pub playback: PlaybackState,
    pub muted: bool,
    pub focus: FocusPane,
    pub modal: ActiveModal,
    pub settings_tab: usize,
    pub sidebar_items: Vec<SidebarEntry>,
    pub sidebar_idx: usize,
    pub sidebar_state: ListState,
    pub ytm_playlists: Vec<Playlist>,
    pub spotify_playlists: Vec<Playlist>,
    pub imported_playlists: Vec<Playlist>,
    pub visible_tracks: Vec<Track>,
    pub liked_track_ids: std::collections::HashSet<String>,
    pub current_playlist_id: Option<String>,
    pub tracks_heading: String,
    pub track_table_state: TableState,
    pub ui_rects: UiRects,
    pub dragging_split: Option<SplitTarget>,
    pub last_track_click: Option<(Instant, usize)>,
    pub last_art_click: Option<Instant>,
    pub last_modal_row_click: Option<(Instant, usize)>,
    pub mini_mode: bool,
    pub search_query: String,
    pub status_line: String,
    pub browser_label: String,
    pub ytm_profile: Option<sonata_core::providers::catalog::AccountProfile>,
    pub active_profile: Option<sonata_core::providers::catalog::AccountProfile>,
    pub update_info: Option<UpdateCheckResult>,
    pub should_quit: bool,

    pub http: Client,
    pub paths: CorePaths,
    pub cache_limit_bytes: Arc<AtomicU64>,
    pub cookies: ExtractedCookies,
    pub ytm: YtMusicClient,
    pub catalog: Arc<sonata_runtime::catalog::CatalogSession>,
    pub tidal_device_auth: Option<sonata_core::providers::tidal::TidalDeviceAuthSession>,
    pub upgrading_downloads: bool,
    pub last_smart_sync_at: Instant,
    pub spotify: SpotifyClient,
    pub resolver: LinuxStreamResolver,
    pub cache_db: Option<CacheDb>,
    pub automix_service: AutomixService,
    pub session: PlaybackSessionHandle,
    pub pending_session_cmds: VecDeque<SessionCommand>,
    pub tx: mpsc::UnboundedSender<AppEvent>,
    pub mpris_tx: mpsc::UnboundedSender<crate::mpris::MprisUpdate>,
    pub tracks_req_id: u64,
    pub play_seq: u64,
    pub config_dirty: bool,
    pub listen_telemetry: ListenTelemetryController,
    pub audio_dsp: AudioDspController,
    pub media_loader: TrackMediaLoader,
    pub fx: UiEffects,
    pub download_store: Option<sonata_runtime::downloads::DownloadStore>,
    pub downloaded_tracks: Vec<sonata_runtime::downloads::DownloadedTrack>,
    pub downloaded_collections: Vec<sonata_runtime::downloads::DownloadedCollection>,
    pub synced_collection_ids: std::collections::HashSet<String>,
    pub downloaded_track_ids: std::collections::HashSet<String>,
    pub downloading_track_ids: std::collections::HashSet<String>,
    pub in_flight_collection_owners:
        std::collections::HashMap<String, Vec<sonata_runtime::downloads::DownloadCollectionRef>>,
    pub collection_download_tasks: std::collections::HashMap<String, tokio::task::JoinHandle<()>>,
    pub downloads_total_bytes: u64,
    pub discord_rpc: sonata_runtime::discord::DiscordRpcHandle,
    pub playback_speed: f64,
    pub skip_silence: bool,
    pub video_mode: bool,
    pub sleep_timer_deadline: Option<Instant>,
    pub audio_devices: Vec<AudioOutputDevice>,
    pub audio_pipeline: AudioPipelineTelemetry,
    pub audio_pipeline_opened_from_settings: bool,
    pub eq_save_input: Option<String>,
    pub translated_lyrics: Option<Vec<String>>,
    pub romanized_lyrics: Option<Vec<String>>,
    pub server_client: sonata_core::providers::servers::ServerClient,
    pub server_profiles: Vec<sonata_core::providers::servers::ServerProfile>,
    pub server_statuses: std::collections::HashMap<String, String>,
    pub server_libraries: Vec<sonata_core::providers::servers::ServerLibrary>,
    pub server_artists: Vec<sonata_core::providers::ytmusic::HomeCard>,
    pub server_albums: Vec<sonata_core::providers::ytmusic::HomeCard>,
    pub server_playlists: Vec<Playlist>,
    pub server_tracks: Vec<Track>,
    pub server_folders: Vec<String>,
    pub server_loading: bool,
    pub server_error: Option<String>,
    pub server_browse_req_id: u64,
    pub active_source: TuiLibrarySource,
    pub personal_playlists: Vec<sonata_core::playlists::PersonalPlaylist>,
    pub local_scan: sonata_core::providers::local::LocalScanResult,
    pub local_scanning: bool,
    pub local_scan_req_id: u64,
    pub media_cache_maintenance_handle: Option<MediaCacheMaintenanceHandle>,
    pub server_health:
        std::collections::HashMap<String, sonata_core::providers::servers::ServerHealthReport>,
    pub server_speed_tests:
        std::collections::HashMap<String, sonata_core::providers::servers::ServerSpeedTestReport>,
    pub server_speed_testing: std::collections::HashSet<String>,
    pub scrobble_config: ScrobbleConfig,
    pub scrobble_client: ScrobbleClient,
    pub scrobble_last_error: Option<String>,
    pub stats_db: Option<StatsDb>,
    pub stats_window: StatsWindow,
    pub stats_summary: StatsSummary,
    pub taste_profile: Option<TasteProfileSummary>,
    pub stats_loading: bool,
    pub(crate) motif_inflight_key: Option<(u64, String)>,
    pub(crate) verse_inflight_key: Option<(u64, String, String)>,
    pub connect_handle: Option<ConnectHandle>,
    pub connect_cmd_rx: Option<mpsc::Receiver<ConnectCommand>>,
    pub connect_pair_rx: Option<watch::Receiver<Vec<PendingPairRequest>>>,
    pub connect_sync_needed: bool,
    pub connect_pin: Option<String>,
    pub connect_http_port: Option<u16>,
    pub connect_paired_devices: Vec<PairedDeviceInfo>,
    pub connect_pending_pair: Option<PendingPairRequest>,
    pub connect_error: Option<String>,
    pub pending_connect_seek: Option<(String, f64)>,
    pub last_connect_publish: Instant,
    pub mixing_state: Option<MixingState>,
    pub last_session_persist_at: Option<std::time::Instant>,
    #[cfg(test)]
    pub(crate) suppress_config_save: bool,
    #[cfg(test)]
    pub(crate) config_save_count: AtomicUsize,
    #[cfg(test)]
    pub(crate) test_temp_root: Option<std::path::PathBuf>,
}

#[cfg(test)]
impl Drop for App {
    fn drop(&mut self) {
        if let Some(root) = self.test_temp_root.take() {
            let _ = std::fs::remove_dir_all(root);
        }
    }
}

pub(crate) async fn recv_connect_cmd(
    rx: &mut Option<mpsc::Receiver<ConnectCommand>>,
) -> Option<ConnectCommand> {
    match rx {
        Some(receiver) => receiver.recv().await,
        None => std::future::pending().await,
    }
}

pub(crate) async fn recv_connect_pair_change(
    rx: &mut Option<watch::Receiver<Vec<PendingPairRequest>>>,
) -> Result<(), watch::error::RecvError> {
    match rx {
        Some(receiver) => receiver.changed().await,
        None => std::future::pending().await,
    }
}

impl App {
    pub(crate) fn new(
        config: AppConfig,
        picker: Picker,
        tx: mpsc::UnboundedSender<AppEvent>,
        driver: Arc<dyn PlaybackAudioDriver>,
        mpv_rx: mpsc::Receiver<MpvEvent>,
    ) -> (Self, mpsc::Receiver<SessionEvent>) {
        Self::new_with_paths(config, picker, tx, driver, mpv_rx, linux_core_paths(), true)
    }

    #[cfg(test)]
    pub(crate) fn new_for_test(
        mut config: AppConfig,
    ) -> (
        Self,
        mpsc::Receiver<SessionEvent>,
        mpsc::UnboundedReceiver<AppEvent>,
    ) {
        static TEST_SEQ: AtomicUsize = AtomicUsize::new(0);
        let seq = TEST_SEQ.fetch_add(1, Ordering::Relaxed);
        let temp_root =
            std::env::temp_dir().join(format!("sonata-tui-test-{}-{seq}", std::process::id()));
        let _ = std::fs::create_dir_all(&temp_root);
        config.downloads_dir = Some(temp_root.join("downloads"));
        config.suppress_image_warning = true;
        config.discord_rpc_enabled = false;
        config.local_music_enabled = false;
        let paths = CorePaths::for_app_roots(temp_root.join("cfg"), temp_root.join("cache"));
        let (app_tx, app_rx) = mpsc::unbounded_channel();
        let (_mpv_tx, mpv_rx) = mpsc::channel(8);
        let (mut app, session_rx) = Self::new_with_paths(
            config,
            Picker::halfblocks(),
            app_tx,
            Arc::new(sonata_runtime::player::NoopAudioDriver),
            mpv_rx,
            paths,
            false,
        );
        app.suppress_config_save = true;
        app.test_temp_root = Some(temp_root);
        (app, session_rx, app_rx)
    }

    fn new_with_paths(
        mut config: AppConfig,
        picker: Picker,
        tx: mpsc::UnboundedSender<AppEvent>,
        driver: Arc<dyn PlaybackAudioDriver>,
        mpv_rx: mpsc::Receiver<MpvEvent>,
        paths: CorePaths,
        enable_integrations: bool,
    ) -> (Self, mpsc::Receiver<SessionEvent>) {
        config.motion_covers = true;
        let themes = Theme::load_for_tui(&paths.themes_dir());
        let base_theme = themes
            .iter()
            .find(|t| t.name.eq_ignore_ascii_case(&config.theme))
            .cloned()
            .unwrap_or_else(Theme::catppuccin_mocha);
        let hyprland_window = None;

        let show_warning =
            picker.protocol_type() == ProtocolType::Halfblocks && !config.suppress_image_warning;
        let modal = if show_warning {
            ActiveModal::ImageWarning(0)
        } else {
            ActiveModal::None
        };

        let http = build_http_client();
        let cache_limit_bytes = Arc::new(AtomicU64::new(config.cache_limit_bytes()));
        let cookies = ExtractedCookies::default();
        let cache_db = CacheDb::open_with_paths(&paths, config.cache_limit_gb > 0);
        let download_store =
            sonata_runtime::downloads::DownloadStore::open(config.effective_downloads_dir()).ok();
        let initial_synced_collection_ids: std::collections::HashSet<String> = download_store
            .as_ref()
            .and_then(|s| s.list_synced_collection_ids().ok())
            .unwrap_or_default()
            .into_iter()
            .collect();
        let discord_cfg = if enable_integrations {
            ListenTelemetryController::discord_config_from(&config)
        } else {
            sonata_runtime::discord::DiscordConfig {
                enabled: false,
                ..sonata_runtime::discord::DiscordConfig::default()
            }
        };
        let discord_rpc = sonata_runtime::discord::DiscordRpcHandle::spawn(discord_cfg);
        let mpris_tx = if enable_integrations {
            crate::mpris::spawn_mpris(tx.clone())
        } else {
            let (mpris_tx, _mpris_rx) = mpsc::unbounded_channel();
            mpris_tx
        };
        let server_client = sonata_core::providers::servers::ServerClient::new();
        let server_profiles =
            sonata_core::providers::servers::load_server_profiles(&paths).unwrap_or_default();
        let personal_playlists = sonata_core::playlists::PersonalPlaylistStore::new(&paths)
            .list()
            .unwrap_or_default();
        let active_source = compute_tui_library_sources(
            config.streaming_enabled(),
            config.local_music_enabled,
            &server_profiles,
        )
        .into_iter()
        .next()
        .unwrap_or(TuiLibrarySource::Local);
        let ytm =
            YtMusicClient::new(http.clone(), cookies.clone()).with_language(config.language.code());
        let catalog = Arc::new(sonata_runtime::catalog::CatalogSession::new(
            http.clone(),
            paths.clone(),
            ytm.clone(),
            cache_db.clone(),
            config.language.code(),
            config.audio_quality,
        ));
        let spotify = SpotifyClient::with_paths(http.clone(), None, paths.clone());
        let resolver = LinuxStreamResolver::with_profile(
            http.clone(),
            ytm.clone(),
            cookies.clone(),
            cache_db.clone(),
            paths.clone(),
            linux_resolver_profile(&config),
        );
        resolver.set_catalog_session(Some(Arc::clone(&catalog)));
        if let Some(ref store) = download_store {
            resolver.set_downloads_store(Some(store.clone()));
        }
        let init_resolver = resolver.clone();
        let init_quality = config.audio_quality;
        tokio::spawn(async move {
            init_resolver.set_quality_tier(init_quality).await;
        });
        let mut playback = PlaybackState::new(config.volume);
        playback.shuffle = config.shuffle;
        playback.repeat = config.repeat_mode;

        let initial_audio_device = sanitize_audio_device(&config.audio_device);
        let initial_audio_exclusive = config.audio_exclusive;

        let automix_service = AutomixService::new(paths.automix_models_dir(), cache_db.clone());
        let mut session_cfg = PlaybackSessionConfig::for_client("tui");
        session_cfg.initial_volume = config.volume;
        session_cfg.initial_shuffle = config.shuffle;
        session_cfg.initial_repeat = config.repeat_mode;
        session_cfg.initial_gapless = config.gapless_enabled;
        session_cfg.initial_crossfade_secs = sanitize_crossfade_secs(config.crossfade_secs);
        session_cfg.initial_automix_enabled = config.automix_enabled;
        session_cfg.initial_motif_enabled = config.motif_enabled;
        session_cfg.initial_verse_enabled = config.verse_enabled;
        session_cfg.set_automix_service(Some(automix_service.clone()));
        session_cfg.initial_eq_enabled = config.eq_enabled;
        session_cfg.initial_eq_bands_db = sanitize_eq_bands(config.eq_bands_db);
        session_cfg.initial_eq_preamp_db = sanitize_eq_preamp_db(config.eq_preamp_db);
        session_cfg.initial_normalization_mode = config.normalization_mode;
        session_cfg.initial_audio_device = initial_audio_device.clone();
        session_cfg.initial_audio_exclusive = initial_audio_exclusive;
        session_cfg.policy = SessionPolicy {
            hifi_substitution: config.hifi_substitution,
            jiosaavn_enabled: config.effective_jiosaavn_enabled(),
            cache_enabled: config.cache_limit_gb > 0,
        };
        let PlaybackSession {
            handle: session,
            events: session_rx,
        } = PlaybackSession::spawn(
            session_cfg,
            driver,
            Arc::new(resolver.clone()) as Arc<dyn PlaybackStreamSource>,
            mpv_rx,
        );

        let initial_provider_cache_key = catalog.active_provider().as_key();
        let initial_liked_cache_key = catalog.active_provider().liked_cache_key();
        let initial_liked_ids: std::collections::HashSet<String> = cache_db
            .as_ref()
            .and_then(|db| db.get_playlist(initial_liked_cache_key))
            .map(|(_, tracks, _)| tracks.into_iter().map(|t| t.id).collect())
            .unwrap_or_default();

        let sidebar_items = vec![SidebarEntry::Search, SidebarEntry::Queue];
        let mut sidebar_state = ListState::default();
        sidebar_state.select(Some(0));
        let mut track_table_state = TableState::default();
        track_table_state.select(Some(0));

        let ytm_playlists = cache_db
            .as_ref()
            .and_then(|db| db.get_library(initial_provider_cache_key))
            .unwrap_or_default();
        let spotify_playlists = cache_db
            .as_ref()
            .and_then(|db| db.get_library("spf"))
            .unwrap_or_default();
        let imported_playlists = cache_db
            .as_ref()
            .and_then(|db| db.get_library("imported"))
            .unwrap_or_default();

        let initial_speed = sonata_runtime::config::sanitize_playback_speed(config.playback_speed);
        let initial_skip_silence = config.skip_silence;
        let initial_gapless = config.gapless_enabled;
        let scrobble_config = ScrobbleConfig::load_from_paths(&paths).unwrap_or_default();
        let scrobble_client = ScrobbleClient::new();
        let connect_sync_needed = config.connect_enabled;
        let init_strings = sonata_runtime::i18n::strings(config.language);
        let initial_heading = init_strings.tui_search_heading_prompt.to_string();
        let initial_status = init_strings.scanning_browser_cookies.to_string();
        let initial_browser_label = init_strings.scanning.to_string();
        let mut app = Self {
            config,
            themes,
            theme: TuiTheme::from_core(&base_theme),
            base_theme,
            hyprland_window,
            hyprland_probe_inflight: false,
            picker,
            album_art: None,
            album_art_track_id: None,
            resolved_art_path: None,
            kitty_art_png: None,
            motion_cover_path: None,
            anim_art_frames: Vec::new(),
            anim_art_idx: 0,
            anim_fps: 16.0,
            last_anim_step: Instant::now(),
            last_art_rect: None,
            kitty_drawn_track: None,
            kitty_motion_uploaded_track: None,
            kitty_motion_uploaded_frames: Vec::new(),
            kitty_motion_count: 0,
            lyrics: LyricsState::Idle,
            lyrics_providers: Vec::new(),
            active_lyrics_provider_id: None,
            lyrics_manual_scroll_until: None,
            lyrics_scroll_row: 0.0,
            lyrics_scroll_target: 0.0,
            lyrics_scroll_vel: 0.0,
            lyrics_scroll_init: false,
            lyrics_last_step: Instant::now(),
            lyrics_prev_active: None,
            lyrics_cur_active: None,
            lyrics_changed_at: Instant::now(),
            lyrics_offset_ms: 0,
            lyrics_cache_rev: 0,
            lyrics_layout_cache: None,
            playback,
            muted: false,
            focus: FocusPane::Sidebar,
            modal,
            settings_tab: 0,
            sidebar_items,
            sidebar_idx: 0,
            sidebar_state,
            ytm_playlists,
            spotify_playlists,
            imported_playlists,
            visible_tracks: Vec::new(),
            liked_track_ids: initial_liked_ids,
            current_playlist_id: None,
            tracks_heading: initial_heading,
            track_table_state,
            ui_rects: UiRects::default(),
            fx: UiEffects::new(),
            dragging_split: None,
            last_track_click: None,
            last_art_click: None,
            last_modal_row_click: None,
            mini_mode: false,
            search_query: String::new(),
            status_line: initial_status,
            browser_label: initial_browser_label,
            ytm_profile: None,
            active_profile: None,
            update_info: None,
            should_quit: false,
            http,
            paths,
            cache_limit_bytes,
            cookies,
            ytm,
            catalog,
            tidal_device_auth: None,
            upgrading_downloads: false,
            last_smart_sync_at: Instant::now(),
            spotify,
            resolver,
            cache_db,
            session,
            pending_session_cmds: VecDeque::new(),
            tx,
            mpris_tx,
            tracks_req_id: 0,
            play_seq: 0,
            config_dirty: false,
            listen_telemetry: ListenTelemetryController::new("tui"),
            audio_dsp: AudioDspController::new(),
            media_loader: TrackMediaLoader::new(),
            download_store,
            downloaded_tracks: Vec::new(),
            downloaded_collections: Vec::new(),
            synced_collection_ids: initial_synced_collection_ids,
            downloaded_track_ids: std::collections::HashSet::new(),
            downloading_track_ids: std::collections::HashSet::new(),
            in_flight_collection_owners: std::collections::HashMap::new(),
            collection_download_tasks: std::collections::HashMap::new(),
            downloads_total_bytes: 0,
            discord_rpc,
            automix_service,
            playback_speed: initial_speed,
            skip_silence: initial_skip_silence,
            video_mode: false,
            sleep_timer_deadline: None,
            audio_devices: Vec::new(),
            audio_pipeline: AudioPipelineTelemetry {
                configured_device: initial_audio_device.clone(),
                active_device: initial_audio_device.clone(),
                audio_exclusive: initial_audio_exclusive,
                exclusive_supported: sonata_runtime::player::mpv::audio_backend_supports_exclusive(
                    &initial_audio_device,
                    None,
                ),
                ..Default::default()
            },
            audio_pipeline_opened_from_settings: false,
            eq_save_input: None,
            translated_lyrics: None,
            romanized_lyrics: None,
            server_client,
            server_profiles,
            server_statuses: std::collections::HashMap::new(),
            server_libraries: Vec::new(),
            server_artists: Vec::new(),
            server_albums: Vec::new(),
            server_playlists: Vec::new(),
            server_tracks: Vec::new(),
            server_folders: Vec::new(),
            server_loading: false,
            server_error: None,
            server_browse_req_id: 0,
            active_source,
            personal_playlists,
            local_scan: sonata_core::providers::local::LocalScanResult::default(),
            local_scanning: false,
            local_scan_req_id: 0,
            media_cache_maintenance_handle: None,
            server_health: std::collections::HashMap::new(),
            server_speed_tests: std::collections::HashMap::new(),
            server_speed_testing: std::collections::HashSet::new(),
            scrobble_config,
            scrobble_client,
            scrobble_last_error: None,
            stats_db: None,
            stats_window: StatsWindow::Week,
            stats_summary: StatsSummary::default(),
            taste_profile: None,
            stats_loading: true,
            motif_inflight_key: None,
            verse_inflight_key: None,
            connect_handle: None,
            connect_cmd_rx: None,
            connect_pair_rx: None,
            connect_sync_needed,
            connect_pin: None,
            connect_http_port: None,
            connect_paired_devices: Vec::new(),
            connect_pending_pair: None,
            connect_error: None,
            pending_connect_seek: None,
            last_connect_publish: Instant::now(),
            mixing_state: None,
            last_session_persist_at: None,
            #[cfg(test)]
            suppress_config_save: false,
            #[cfg(test)]
            config_save_count: AtomicUsize::new(0),
            #[cfg(test)]
            test_temp_root: None,
        };
        app.rebuild_sidebar();
        app.refresh_downloads();
        app.sync_appearance();
        if app.config.local_music_enabled {
            app.scan_local_music();
        }
        app.probe_all_server_health();
        if (initial_speed - sonata_runtime::config::DEFAULT_PLAYBACK_SPEED).abs() > 1e-6 {
            app.enqueue_session_cmd(SessionCommand::SetPlaybackSpeed(initial_speed));
        }
        if initial_skip_silence {
            app.enqueue_session_cmd(SessionCommand::SetSkipSilence(true));
        }
        if !initial_gapless {
            app.enqueue_session_cmd(SessionCommand::SetGapless(false));
        }
        if enable_integrations && hyprland::is_hyprland() {
            let _ = app.ensure_hyprland_window();
        }
        if let Some(mut saved) =
            sonata_runtime::player::load_playback_session(&app.paths.playback_session_path())
        {
            if !app.config.personal_only_mode || saved.retain_personal_only() {
                app.enqueue_session_cmd(SessionCommand::RestoreQueue {
                    tracks: saved.queue,
                    current_index: saved.current_index,
                    history: saved.history,
                    position_secs: saved.position_secs,
                    stream_badge: saved.stream_badge,
                });
            }
        }
        (app, session_rx)
    }

    pub(super) fn session_policy(&self) -> SessionPolicy {
        SessionPolicy {
            hifi_substitution: self.config.hifi_substitution,
            jiosaavn_enabled: self.config.effective_jiosaavn_enabled(),
            cache_enabled: self.config.cache_limit_gb > 0,
        }
    }

    pub(super) fn enqueue_session_cmd(&mut self, cmd: SessionCommand) {
        self.pending_session_cmds.push_back(cmd);
    }

    /// Delivers all queued transport commands to [`PlaybackSession`] in strict FIFO order without dropping.
    pub(crate) async fn flush_session_commands(&mut self) {
        while let Some(cmd) = self.pending_session_cmds.pop_front() {
            if self.session.send(cmd).await.is_err() {
                self.pending_session_cmds.clear();
                break;
            }
        }
    }

    pub(crate) fn start_background_init(&mut self) {
        if self.media_cache_maintenance_handle.is_none() {
            self.media_cache_maintenance_handle = Some(start_media_cache_maintenance(
                self.paths.clone(),
                Arc::clone(&self.cache_limit_bytes),
            ));
        }
        let init_paths = self.paths.clone();
        let init_limit = self.config.cache_limit_bytes();
        tokio::spawn(async move {
            enforce_media_cache_limit_async(init_paths, init_limit).await;
        });

        let resolver = self.resolver.clone();
        tokio::spawn(async move {
            resolver.warm().await;
        });

        let stats_paths = self.paths.clone();
        let stats_tx = self.tx.clone();
        tokio::task::spawn_blocking(move || {
            let db = match StatsDb::open_with_paths(&stats_paths) {
                Ok(db) => Some(db),
                Err(err) => {
                    tracing::warn!(client = "tui", error = %err, "failed to open stats.db");
                    None
                }
            };
            let _ = stats_tx.send(AppEvent::StatsDbOpened(db));
        });

        Self::spawn_update_check(self.http.clone(), self.tx.clone());
        sonata_runtime::active_users::spawn_heartbeat(
            self.http.clone(),
            self.paths.clone(),
            self.config.active_user_counter_enabled,
            "tui",
            env!("CARGO_PKG_VERSION"),
        );

        if self.config.personal_only_mode {
            let s = sonata_runtime::i18n::strings(self.config.language);
            let _ = self.tx.send(AppEvent::StatusMessage(
                s.personal_only_streaming_paused.to_string(),
            ));
            return;
        }

        let tx = self.tx.clone();
        let pref_browser = self.config.preferred_browser.clone();
        let saved_spotify_ids = self.config.spotify_playlists.clone();
        let http = self.http.clone();
        let paths = self.paths.clone();
        let lang_code = self.config.language.code();
        let catalog = Arc::clone(&self.catalog);
        let active_provider = catalog.active_provider();

        tokio::spawn(async move {
            let cookies = if active_provider == CatalogProvider::YouTubeMusic {
                tokio::task::spawn_blocking(move || {
                    extract_browser_cookies(pref_browser.as_deref())
                })
                .await
                .unwrap_or_default()
            } else {
                ExtractedCookies::default()
            };

            let ytm = YtMusicClient::new(http.clone(), cookies.clone()).with_language(lang_code);
            if active_provider == CatalogProvider::YouTubeMusic {
                catalog.set_ytm(ytm.clone());
            }
            let spotify = SpotifyClient::with_paths(http, cookies.spotify_sp_dc.clone(), paths);

            let (profile_res, ytm_res, spot_res) =
                if active_provider == CatalogProvider::YouTubeMusic {
                    tokio::join!(
                        catalog.fetch_account_profile(),
                        catalog.fetch_library_playlists(),
                        spotify.fetch_library_playlists()
                    )
                } else {
                    let (p, pl) = tokio::join!(
                        catalog.fetch_account_profile(),
                        catalog.fetch_library_playlists()
                    );
                    (p, pl, Ok(Vec::new()))
                };

            let mut imported_playlists = Vec::new();
            if active_provider == CatalogProvider::YouTubeMusic {
                for pid in saved_spotify_ids {
                    if let Ok((name, tracks)) = spotify.fetch_embed_playlist(&pid).await {
                        imported_playlists.push(Playlist {
                            id: pid,
                            name,
                            source: ProviderSource::Spotify,
                            track_count: Some(tracks.len()),
                            thumbnail_url: None,
                            is_owned: false,
                        });
                    }
                }
            }

            let _ = tx.send(AppEvent::AuthReady {
                cookies,
                active_profile: profile_res.ok().flatten(),
                ytm_playlists: ytm_res.unwrap_or_default(),
                spotify_playlists: spot_res.unwrap_or_default(),
                imported_playlists,
            });
        });
    }

    pub(crate) fn refresh_session_label(&mut self) {
        let s = sonata_runtime::i18n::strings(self.config.language);
        let active = self.catalog.active_provider();
        let state = self.catalog.active_provider_state(self.ytm_profile.clone());
        let active_acct = state.accounts.iter().find(|a| a.provider == active);
        let signed_in = active_acct.is_some_and(|a| a.signed_in) || self.active_profile.is_some();
        let profile_name = self
            .active_profile
            .as_ref()
            .or_else(|| active_acct.and_then(|a| a.profile.as_ref()))
            .map(|p| p.name.trim())
            .filter(|n| !n.is_empty());

        self.browser_label = if signed_in {
            if let Some(name) = profile_name {
                format!("{} · {name}", active.display_name())
            } else if active == CatalogProvider::YouTubeMusic {
                self.cookies
                    .browser_name
                    .clone()
                    .unwrap_or_else(|| active.display_name().to_string())
            } else {
                active.display_name().to_string()
            }
        } else {
            s.guest_no_browser_login.to_string()
        };
    }

    pub(crate) fn handle_app_event(&mut self, ev: AppEvent) {
        match ev {
            AppEvent::AuthReady {
                cookies,
                active_profile,
                ytm_playlists,
                spotify_playlists,
                imported_playlists,
            } => {
                let active_provider = self.catalog.active_provider();
                self.cookies = cookies;
                if active_provider == CatalogProvider::YouTubeMusic {
                    self.ytm = YtMusicClient::new(self.http.clone(), self.cookies.clone())
                        .with_language(self.config.language.code());
                    self.catalog.set_ytm(self.ytm.clone());
                    if active_profile.is_some() {
                        self.ytm_profile = active_profile.clone();
                    }
                }
                if active_profile.is_some() {
                    self.active_profile = active_profile;
                } else {
                    let state = self.catalog.active_provider_state(self.ytm_profile.clone());
                    self.active_profile = state
                        .accounts
                        .into_iter()
                        .find(|a| a.provider == active_provider && a.signed_in)
                        .and_then(|a| a.profile);
                }
                self.refresh_session_label();
                self.spotify = SpotifyClient::with_paths(
                    self.http.clone(),
                    self.cookies.spotify_sp_dc.clone(),
                    self.paths.clone(),
                );
                let prev_ext = self.resolver.extension_manager();
                let resolver = LinuxStreamResolver::with_profile(
                    self.http.clone(),
                    self.ytm.clone(),
                    self.cookies.clone(),
                    self.cache_db.clone(),
                    self.paths.clone(),
                    linux_resolver_profile(&self.config),
                );
                resolver.set_catalog_session(Some(Arc::clone(&self.catalog)));
                let q_resolver = resolver.clone();
                let q_tier = self.config.audio_quality;
                tokio::spawn(async move {
                    q_resolver.set_quality_tier(q_tier).await;
                });
                if let Some(ext) = prev_ext {
                    resolver.set_extension_manager(ext);
                }
                if let Some(ref store) = self.download_store {
                    resolver.set_downloads_store(Some(store.clone()));
                }
                self.resolver = resolver;
                self.enqueue_session_cmd(SessionCommand::UpdateStreamSource(Arc::new(
                    self.resolver.clone(),
                )
                    as Arc<dyn PlaybackStreamSource>));

                let lib_cache_key = active_provider.as_key();
                if let Some(db) = self.cache_db.clone() {
                    let ytm_cache = ytm_playlists.clone();
                    let spf_cache = spotify_playlists.clone();
                    let imp_cache = imported_playlists.clone();
                    tokio::task::spawn_blocking(move || {
                        db.put_library(lib_cache_key, &ytm_cache);
                        if active_provider == CatalogProvider::YouTubeMusic {
                            db.put_library("spf", &spf_cache);
                            db.put_library("imported", &imp_cache);
                        }
                    });
                }
                self.ytm_playlists = ytm_playlists;
                self.spotify_playlists = spotify_playlists;
                self.imported_playlists = imported_playlists;
                self.rebuild_sidebar();
                let s = sonata_runtime::i18n::strings(self.config.language);
                self.status_line = format!("{} ({})", s.tray_ready, self.browser_label);
            }
            AppEvent::TracksLoaded {
                req_id,
                playlist_id,
                heading,
                mut tracks,
                silent_replace,
            } => {
                if req_id != self.tracks_req_id {
                    return;
                }
                let prev_sel = self.track_table_state.selected();
                self.current_playlist_id = playlist_id;
                self.tracks_heading = heading;
                if self
                    .current_playlist_id
                    .as_deref()
                    .is_some_and(library::is_liked_songs_playlist_id)
                {
                    self.liked_track_ids = tracks.iter().map(|t| t.id.clone()).collect();
                    for t in &mut tracks {
                        t.liked = true;
                    }
                } else {
                    self.sync_loaded_tracks_liked(&mut tracks);
                }
                self.visible_tracks = tracks.clone();
                if self.visible_tracks.is_empty() {
                    self.track_table_state.select(None);
                } else if silent_replace {
                    let next_sel = prev_sel.map_or(0, |s| s.min(self.visible_tracks.len() - 1));
                    self.track_table_state.select(Some(next_sel));
                } else {
                    self.track_table_state.select(Some(0));
                }
                if let Some(ref pid) = self.current_playlist_id {
                    let norm_id = sonata_runtime::downloads::normalize_collection_ownership_id(pid)
                        .to_string();
                    if self.synced_collection_ids.contains(&norm_id)
                        && norm_id != "SONATA:DOWNLOADS"
                    {
                        let title = self.tracks_heading.clone();
                        let source = tracks
                            .first()
                            .map(|t| t.source)
                            .unwrap_or(ProviderSource::YouTubeMusic);
                        let art = tracks.first().and_then(|t| t.thumbnail_url.clone());
                        self.reconcile_synced_collection_if_enabled(
                            &norm_id, title, source, art, tracks,
                        );
                    }
                }
                self.status_line = sonata_runtime::i18n::fmt_loaded_tracks(
                    self.config.language,
                    self.visible_tracks.len(),
                );
            }
            AppEvent::TracksAppended {
                req_id,
                heading,
                mut tracks,
            } => {
                if req_id == self.tracks_req_id && self.tracks_heading == heading {
                    if self
                        .current_playlist_id
                        .as_deref()
                        .is_some_and(library::is_liked_songs_playlist_id)
                    {
                        for t in &mut tracks {
                            t.liked = true;
                            self.liked_track_ids.insert(t.id.clone());
                        }
                    } else {
                        self.sync_loaded_tracks_liked(&mut tracks);
                    }
                    self.visible_tracks.extend(tracks);
                    self.status_line = sonata_runtime::i18n::fmt_loaded_tracks(
                        self.config.language,
                        self.visible_tracks.len(),
                    );
                }
            }
            AppEvent::LyricsReady {
                play_seq,
                track_id,
                lyrics,
                providers,
            } => {
                if play_seq != self.play_seq {
                    return;
                }
                if let Some(track) = self.playback.current_track().filter(|t| t.id == track_id) {
                    let resolved = TrackMediaLoader::resolve_lyrics_candidates(
                        providers,
                        &self.config.lyrics_provider_order,
                        track.duration_secs,
                    );
                    if resolved.active_provider_id.is_some() {
                        self.active_lyrics_provider_id = resolved.active_provider_id;
                        self.lyrics = resolved.lyrics;
                        self.lyrics_providers = resolved.providers;
                    } else {
                        self.active_lyrics_provider_id = None;
                        self.lyrics_providers.clear();
                        if let LyricsState::Synced(ref lines) = lyrics {
                            if !sonata_core::lyrics::has_advancing_timestamps(lines)
                                || !sonata_core::lyrics::synced_lyrics_match_duration(
                                    lines,
                                    track.duration_secs,
                                )
                            {
                                if matches!(self.lyrics, LyricsState::Loading) {
                                    self.lyrics = LyricsState::NotFound;
                                }
                                return;
                            }
                        }
                        self.lyrics = lyrics;
                    }
                    self.reset_lyrics_display_and_refresh_transforms();
                    self.maybe_align_current_lyrics_with_verse();
                }
            }
            AppEvent::VerseLyricsAligned {
                play_seq,
                track_id,
                lyrics_hash,
                lines,
            } => {
                if self
                    .verse_inflight_key
                    .as_ref()
                    .is_some_and(|(seq, tid, h)| {
                        *seq == play_seq && tid == &track_id && h == &lyrics_hash
                    })
                {
                    self.verse_inflight_key = None;
                }
                if play_seq != self.play_seq || !self.config.verse_enabled {
                    return;
                }
                let Some(lines) = lines else {
                    return;
                };
                if lines.is_empty()
                    || !self
                        .playback
                        .current_track()
                        .is_some_and(|t| t.id == track_id)
                {
                    return;
                }
                let current_hash = match &self.lyrics {
                    LyricsState::Plain(plain)
                        if sonata_core::lyrics::should_run_verse_alignment(&self.lyrics) =>
                    {
                        sonata_core::lyrics::align::hash_plain_lyrics(plain)
                    }
                    _ => return,
                };
                if current_hash != lyrics_hash {
                    return;
                }
                self.lyrics = LyricsState::Synced(lines);
                self.reset_lyrics_display_and_refresh_transforms();
                self.listen_telemetry.invalidate_lyrics_export();
                self.export_now_playing();
            }
            AppEvent::MotifAnalysisFinished { play_seq, track_id } => {
                if self
                    .motif_inflight_key
                    .as_ref()
                    .is_some_and(|(seq, tid)| *seq == play_seq && tid == &track_id)
                {
                    self.motif_inflight_key = None;
                }
            }
            AppEvent::LyricsTranslated {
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
                    self.lyrics_cache_rev = self.lyrics_cache_rev.wrapping_add(1);
                }
            }
            AppEvent::LyricsRomanized {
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
                    self.lyrics_cache_rev = self.lyrics_cache_rev.wrapping_add(1);
                }
            }
            AppEvent::ArtworkReady {
                play_seq,
                track_id,
                url,
                image,
                png_bytes,
                art_path,
            } => {
                if play_seq != self.play_seq {
                    return;
                }
                if self.playback.current_track().is_some_and(|track| {
                    track.id == track_id
                        && track.thumbnail_url.as_deref().is_some_and(|orig| {
                            orig == url || sonata_core::media::upscale_artwork_url(orig) == url
                        })
                }) {
                    self.album_art = Some(self.picker.new_resize_protocol(image));
                    self.kitty_art_png = Some(png_bytes);
                    self.kitty_drawn_track = None;
                    self.album_art_track_id = Some(track_id);
                    if art_path.is_some() {
                        self.resolved_art_path = art_path;
                    }
                }
            }
            AppEvent::ArtworkEnhanced {
                play_seq,
                track_id,
                url,
                image,
                png_bytes,
                art_path,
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
                }
                self.enqueue_session_cmd(SessionCommand::UpdateTrackThumbnail {
                    track_id: track_id.clone(),
                    url,
                });
                self.sync_discord_rpc();
                if self
                    .playback
                    .current_track()
                    .is_some_and(|track| track.id == track_id)
                {
                    self.album_art = Some(self.picker.new_resize_protocol(image));
                    self.kitty_art_png = Some(png_bytes);
                    self.kitty_drawn_track = None;
                    self.album_art_track_id = Some(track_id);
                    if art_path.is_some() {
                        self.resolved_art_path = art_path;
                    }
                }
            }
            AppEvent::ArtPathReady {
                play_seq,
                track_id,
                art_path,
            } => {
                if play_seq != self.play_seq {
                    return;
                }
                if self
                    .playback
                    .current_track()
                    .is_some_and(|track| track.id == track_id)
                {
                    self.resolved_art_path = Some(art_path);
                    self.export_now_playing();
                }
            }
            AppEvent::LyricsOffsetLoaded {
                track_id,
                video_mode,
                offset_ms,
            } => {
                let cached = self
                    .media_loader
                    .record_loaded_lyrics_offset(&track_id, video_mode, offset_ms);
                if self.video_mode == video_mode
                    && self
                        .playback
                        .current_track()
                        .is_some_and(|t| t.id == track_id)
                {
                    self.lyrics_offset_ms = cached;
                    self.listen_telemetry.invalidate_lyrics_export();
                    self.export_now_playing();
                }
            }
            AppEvent::ConnectTransferQueueReady {
                result,
                position_secs,
            } => {
                let s = sonata_runtime::i18n::strings(self.config.language);
                let Some((filtered, idx)) = result else {
                    self.status_line = s.connect_handoff_ignored.to_string();
                    return;
                };
                self.pending_connect_seek = filtered
                    .get(idx)
                    .filter(|_| position_secs.is_finite() && position_secs > 0.5)
                    .map(|t| (t.id.clone(), position_secs.max(0.0)));
                self.status_line = s.connect_queue_adopted.to_string();
                self.enqueue_session_cmd(SessionCommand::PlayQueue {
                    tracks: filtered,
                    start_index: idx,
                    push_history: true,
                });
            }
            AppEvent::AnimatedArtworkReady {
                play_seq,
                track_id,
                fps,
                motion_path,
                frames,
            } => {
                if play_seq != self.play_seq {
                    return;
                }
                if self
                    .playback
                    .current_track()
                    .is_some_and(|track| track.id == track_id)
                    && !frames.is_empty()
                {
                    self.media_loader.mark_motion_cover_ready(&track_id);
                    let capped_len = frames.len().min(crate::ui::kitty::MAX_KITTY_MOTION_FRAMES);
                    let frames: Vec<_> = frames.into_iter().take(capped_len).collect();
                    self.motion_cover_path = Some(motion_path);
                    self.kitty_motion_uploaded_frames = vec![None; frames.len()];
                    self.anim_art_frames = frames;
                    self.anim_art_idx = 0;
                    self.anim_fps = fps.clamp(8.0, 24.0);
                    self.last_anim_step = Instant::now();
                    self.kitty_motion_uploaded_track = None;
                    self.kitty_motion_count = 0;
                    self.album_art_track_id = Some(track_id);
                    self.export_now_playing();
                }
            }
            AppEvent::AnimatedArtworkMissing { play_seq, track_id } => {
                self.media_loader
                    .mark_motion_cover_missing(play_seq, self.play_seq, track_id);
            }
            AppEvent::PlaylistCreated(pl) => {
                self.status_line = sonata_runtime::i18n::fmt_created_provider_playlist(
                    self.config.language,
                    self.catalog.active_provider().display_name(),
                    &pl.name,
                );
                self.ytm_playlists.push(pl);
                if let Some(db) = self.cache_db.clone() {
                    let ytm_cache = self.ytm_playlists.clone();
                    let lib_cache_key = self.catalog.active_provider().as_key();
                    tokio::task::spawn_blocking(move || {
                        db.put_library(lib_cache_key, &ytm_cache);
                    });
                }
                self.rebuild_sidebar();
            }
            AppEvent::AutoplayTracksReady { play_seq, tracks } => {
                if play_seq != self.play_seq {
                    return;
                }
                let s = sonata_runtime::i18n::strings(self.config.language);
                if tracks.is_empty() {
                    self.playback.paused = true;
                    self.playback.loading_track = false;
                    self.playback.position_secs = 0.0;
                    self.playback.stream_badge = s.badge_finished.to_string();
                    return;
                }
                let mut combined = self.playback.queue.clone();
                let start_index = combined.len();
                let mut seen: std::collections::HashSet<String> =
                    combined.iter().map(|t| t.id.clone()).collect();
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
                    return;
                }
                self.enqueue_session_cmd(SessionCommand::PlayQueue {
                    tracks: combined,
                    start_index,
                    push_history: false,
                });
                self.status_line = s.autoplay_playing_similar.to_string();
            }
            AppEvent::UpdateChecked(info) => {
                let s = sonata_runtime::i18n::strings(self.config.language);
                if info.update_available {
                    if self.status_line == s.checking_updates {
                        self.status_line = s.update_available_settings_hint.to_string();
                    }
                } else if self.status_line == s.checking_updates {
                    self.status_line = s.sonata_up_to_date.to_string();
                }
                self.update_info = Some(info);
            }
            AppEvent::StatusMessage(msg) => {
                self.status_line = msg;
            }
            AppEvent::LikeMutationFinished {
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
                            .current_playlist_id
                            .as_deref()
                            .is_some_and(library::is_liked_songs_playlist_id)
                    {
                        if let Some((idx, mut restored)) = vllm_restore {
                            if !self.visible_tracks.iter().any(|t| t.id == restored.id) {
                                restored.liked = true;
                                let insert_at = idx.min(self.visible_tracks.len());
                                self.visible_tracks.insert(insert_at, restored);
                                self.track_table_state.select(Some(insert_at));
                            }
                        }
                    }
                    self.status_line = error;
                } else if target_liked {
                    self.status_line = sonata_runtime::i18n::fmt_saved_to_provider_liked(
                        self.config.language,
                        self.catalog.active_provider().display_name(),
                        &title,
                    );
                    self.sync_track_feedback_to_stats(&track, true);
                    self.trigger_auto_download_liked_track(track);
                } else {
                    self.status_line =
                        sonata_runtime::i18n::fmt_removed_from_liked(self.config.language, &title);
                    self.sync_track_feedback_to_stats(&track, false);
                    self.detach_liked_track_and_prune(track_id);
                }
            }
            AppEvent::LikedPlaylistFetched(tracks) => {
                self.sync_liked_music_auto_downloads(tracks, true);
            }
            AppEvent::PlaylistTrackAddedToSynced { playlist_id, track } => {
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
                        .unwrap_or_else(|| self.tracks_heading.clone());
                    let source = track.source;
                    let art = track.thumbnail_url.clone();
                    self.enqueue_synced_collection_tracks(norm_id, title, source, art, vec![track]);
                }
            }
            AppEvent::PlaylistTrackRemovedFromSynced {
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
                        let tx = self.tx.clone();
                        tokio::spawn(async move {
                            if store
                                .detach_collection_and_prune_if_orphaned_async(track_id, norm_id)
                                .await
                                .unwrap_or(false)
                            {
                                library::emit_tui_downloads_loaded(&store, &tx).await;
                            }
                        });
                    }
                }
            }
            AppEvent::DownloadsLoaded {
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
                if matches!(
                    self.sidebar_items.get(self.sidebar_idx),
                    Some(SidebarEntry::Downloads)
                ) && self.current_playlist_id.as_deref() == Some("SONATA:DOWNLOADS")
                {
                    let mut visible: Vec<Track> = self
                        .downloaded_tracks
                        .iter()
                        .map(|d| d.to_track())
                        .collect();
                    self.apply_liked_set_to_tracks(&mut visible);
                    self.visible_tracks = visible;
                }
                self.rebuild_sidebar();
            }
            AppEvent::TrackDownloadFinished {
                track_id,
                title,
                result,
            } => {
                self.downloading_track_ids.remove(&track_id);
                let extra_owners = self.in_flight_collection_owners.remove(&track_id);
                let lang = self.config.language;
                match result {
                    Ok(()) => {
                        self.downloaded_track_ids.insert(track_id.clone());
                        if let (Some(owners), Some(store)) =
                            (extra_owners, self.download_store.clone())
                        {
                            let active_synced = self.synced_collection_ids.clone();
                            let tx = self.tx.clone();
                            tokio::spawn(async move {
                                let mut attached = false;
                                for owner in owners {
                                    let norm =
                                        sonata_runtime::downloads::normalize_collection_ownership_id(
                                            &owner.collection_id,
                                        );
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
                                    library::emit_tui_downloads_loaded(&store, &tx).await;
                                }
                            });
                        }
                        self.status_line = sonata_runtime::i18n::fmt_downloaded_track(lang, &title);
                        self.refresh_downloads();
                    }
                    Err(err) => {
                        self.status_line =
                            sonata_runtime::i18n::fmt_download_failed(lang, &title, &err);
                    }
                }
            }
            AppEvent::CollectionDownloadFinished {
                collection_id,
                title,
                track_ids,
                saved,
                errors,
            } => {
                if let Some(cid) = collection_id {
                    self.collection_download_tasks.remove(&cid);
                }
                for id in track_ids {
                    self.downloading_track_ids.remove(&id);
                }
                self.status_line = sonata_runtime::i18n::fmt_downloaded_collection(
                    self.config.language,
                    saved,
                    &title,
                    errors,
                );
                self.refresh_downloads();
            }
            AppEvent::ServerTested { server_id, result } => {
                let s = sonata_runtime::i18n::strings(self.config.language);
                match result {
                    Ok(summary) => {
                        self.server_statuses.insert(server_id, summary.clone());
                        self.status_line = format!("{}: {summary}", s.server_connected);
                    }
                    Err(err) => {
                        self.server_statuses
                            .insert(server_id, format!("{}: {err}", s.error_label));
                        self.status_line = format!("{}: {err}", s.server_connection_failed);
                    }
                }
                if let ActiveModal::AddServer(ref mut form) = self.modal {
                    form.status = Some(self.status_line.clone());
                }
            }
            AppEvent::ServerSaved { profile, message } => {
                library::upsert_tui_server_profile(&mut self.server_profiles, profile);
                let save_paths = self.paths.clone();
                let save_list = self.server_profiles.clone();
                let tx = self.tx.clone();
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
                        let _ = tx.send(AppEvent::StatusMessage(format!(
                            "{}: {err}",
                            s.server_save_failed
                        )));
                    }
                });
                self.rebuild_sidebar();
                self.probe_all_server_health();
                self.status_line = message;
            }
            AppEvent::ServerHealthProbed { server_id, report } => {
                let badge = format_tui_health_badge_for(self.config.language, &report);
                self.server_statuses.insert(server_id.clone(), badge);
                self.server_health.insert(server_id, report);
            }
            AppEvent::ServerSpeedTestFinished { server_id, report } => {
                self.server_speed_testing.remove(&server_id);
                let badge = format_tui_speed_badge_for(self.config.language, &report);
                self.server_speed_tests.insert(server_id, report);
                let s = sonata_runtime::i18n::strings(self.config.language);
                self.status_line = format!("{}: {badge}", s.speed_test);
            }
            AppEvent::LocalMusicScanned { req_id, scan } => {
                if req_id != self.local_scan_req_id || !self.config.local_music_enabled {
                    return;
                }
                self.local_scanning = false;
                let count = scan.tracks.len();
                let albums = scan.albums.len();
                self.local_scan = scan;
                self.rebuild_sidebar();
                if matches!(
                    self.sidebar_items.get(self.sidebar_idx),
                    Some(SidebarEntry::LocalSongs)
                ) {
                    self.set_visible_tracks_synced(self.local_scan.tracks.clone());
                }
                self.status_line = sonata_runtime::i18n::fmt_local_scan_summary(
                    self.config.language,
                    count,
                    albums,
                );
            }
            AppEvent::PersonalPlaylistsLoaded(playlists) => {
                self.personal_playlists = playlists;
                let s = sonata_runtime::i18n::strings(self.config.language);
                if let Some(pid) = self.current_playlist_id.clone() {
                    if pid.starts_with(sonata_core::playlists::PERSONAL_PLAYLIST_ID_PREFIX) {
                        if let Some(pl) = self.personal_playlists.iter().find(|p| p.id == pid) {
                            self.tracks_heading = format!("[{}] {}", s.personal_tag, pl.name);
                            self.set_visible_tracks_synced(pl.tracks.clone());
                            if self.visible_tracks.is_empty() {
                                self.track_table_state.select(None);
                            } else if self
                                .track_table_state
                                .selected()
                                .is_some_and(|idx| idx >= self.visible_tracks.len())
                            {
                                self.track_table_state
                                    .select(Some(self.visible_tracks.len() - 1));
                            }
                        } else {
                            self.current_playlist_id = None;
                            self.visible_tracks.clear();
                            self.track_table_state.select(None);
                        }
                    }
                }
                self.rebuild_sidebar();
            }
            AppEvent::PersonalPlaylistImported { playlist, all } => {
                self.personal_playlists = all;
                let s = sonata_runtime::i18n::strings(self.config.language);
                self.tracks_req_id = self.tracks_req_id.wrapping_add(1);
                self.current_playlist_id = Some(playlist.id.clone());
                self.tracks_heading = format!("[{}] {}", s.personal_tag, playlist.name);
                self.set_visible_tracks_synced(playlist.tracks.clone());
                self.track_table_state
                    .select((!self.visible_tracks.is_empty()).then_some(0));
                self.rebuild_sidebar();
                if let Some(idx) = self.sidebar_items.iter().position(|entry| {
                    matches!(entry, SidebarEntry::PersonalPlaylist(p) if p.id == playlist.id)
                }) {
                    self.sidebar_idx = idx;
                    self.sidebar_state.select(Some(idx));
                }
                self.status_line = format!(
                    "{}: {} ({} {})",
                    s.playlist_imported,
                    playlist.name,
                    self.visible_tracks.len(),
                    s.tracks
                );
            }
            AppEvent::ServerBrowseLoaded {
                req_id,
                server_id,
                folder_path,
                libraries,
                artists,
                albums,
                playlists,
                tracks,
                folders,
                error,
            } => {
                if req_id != self.server_browse_req_id {
                    return;
                }
                if let ActiveModal::ServerBrowser(ref mut st) = self.modal {
                    if st.server_id != server_id {
                        return;
                    }
                    st.folder_path = folder_path;
                    st.selected = 0;
                }
                self.server_loading = false;
                self.server_error = error.clone();
                self.server_libraries = libraries;
                self.server_artists = artists;
                self.server_albums = albums;
                self.server_playlists = playlists;
                let mut tracks = tracks;
                self.apply_liked_set_to_tracks(&mut tracks);
                self.server_tracks = tracks.clone();
                self.server_folders = folders;
                if let Some(err) = error {
                    let s = sonata_runtime::i18n::strings(self.config.language);
                    self.status_line = format!("{}: {err}", s.server_error);
                } else if !tracks.is_empty() {
                    self.visible_tracks = tracks;
                    self.track_table_state.select(Some(0));
                }
            }
            AppEvent::StatsDbOpened(db_opt) => {
                self.stats_db = db_opt;
                if self.stats_db.is_some() {
                    self.refresh_listening_stats(self.stats_window);
                } else {
                    self.stats_loading = false;
                }
            }
            AppEvent::StatsLoaded { window, summary } => {
                if window == self.stats_window {
                    self.stats_summary = summary;
                    self.stats_loading = false;
                }
            }
            AppEvent::TasteProfileLoaded(profile) => {
                self.taste_profile = profile;
            }
            AppEvent::ScrobbleError(err) => {
                self.scrobble_last_error = err;
            }
            AppEvent::HyprlandWindowReady(addr) => {
                self.hyprland_probe_inflight = false;
                if addr.is_some() {
                    self.hyprland_window = addr;
                    self.sync_appearance();
                }
            }
            AppEvent::DownloadsStoreOpened { store, target_dir } => {
                self.download_store = Some(store.clone());
                self.resolver.set_downloads_store(Some(store));
                self.enqueue_session_cmd(
                    sonata_runtime::player::SessionCommand::UpdateStreamSource(
                        std::sync::Arc::new(self.resolver.clone()),
                    ),
                );
                self.refresh_downloads();
                let s = sonata_runtime::i18n::strings(self.config.language);
                self.status_line = format!("{}: {}", s.downloads_dir, target_dir.display());
            }
            AppEvent::ConnectApprovalFinished { result } => {
                let s = sonata_runtime::i18n::strings(self.config.language);
                match result {
                    Ok(approved) => {
                        if let Some(ref handle) = self.connect_handle {
                            self.connect_paired_devices = handle.paired_devices();
                            self.connect_pending_pair =
                                handle.pending_pair_requests().into_iter().next();
                        }
                        if approved {
                            self.status_line = s.connect_pair_approved.to_string();
                        }
                    }
                    Err(safe) => {
                        self.connect_error = Some(safe.clone());
                        self.status_line = format!("{}: {safe}", s.connect_pair_failed);
                    }
                }
            }
            AppEvent::ConnectUnpairFinished { result } => {
                let s = sonata_runtime::i18n::strings(self.config.language);
                match result {
                    Ok(removed) => {
                        if let Some(ref handle) = self.connect_handle {
                            self.connect_paired_devices = handle.paired_devices();
                        }
                        if removed {
                            self.status_line = s.connect_device_unpaired.to_string();
                        }
                    }
                    Err(safe) => {
                        self.connect_error = Some(safe.clone());
                        self.status_line = format!("{}: {safe}", s.connect_unpair_failed);
                    }
                }
            }
            AppEvent::ProviderLibraryLoaded {
                playlists,
                profile,
                message,
            } => {
                let active = self.catalog.active_provider();
                if active == CatalogProvider::YouTubeMusic && profile.is_some() {
                    self.ytm_profile = profile.clone();
                }
                self.active_profile = profile.or_else(|| {
                    let state = self.catalog.active_provider_state(self.ytm_profile.clone());
                    state
                        .accounts
                        .into_iter()
                        .find(|a| a.provider == active && a.signed_in)
                        .and_then(|a| a.profile)
                });
                self.refresh_session_label();
                let lib_cache_key = active.as_key();
                if let Some(db) = self.cache_db.clone() {
                    let cache_copy = playlists.clone();
                    tokio::task::spawn_blocking(move || {
                        db.put_library(lib_cache_key, &cache_copy);
                    });
                }
                self.ytm_playlists = playlists;
                self.rebuild_sidebar();
                if let Some(msg) = message {
                    self.status_line = msg;
                }
            }
            AppEvent::TidalDeviceAuthStarted(res) => {
                let s = sonata_runtime::i18n::strings(self.config.language);
                match res {
                    Ok(session) => {
                        self.status_line = format!(
                            "{}: {} ({})",
                            s.provider_tidal_code,
                            session.user_code,
                            session.verification_uri_complete
                        );
                        self.tidal_device_auth = Some(session);
                    }
                    Err(err) => {
                        self.status_line = s.provider_tidal_error.replace("{err}", &err);
                    }
                }
            }
            AppEvent::TidalDeviceAuthPolled(res) => {
                let s = sonata_runtime::i18n::strings(self.config.language);
                match res {
                    Ok(true) => {
                        self.tidal_device_auth = None;
                        self.status_line = s.provider_tidal_signed_in.to_string();
                        self.refresh_active_provider_library(None);
                    }
                    Ok(false) => {
                        self.status_line = s.provider_tidal_waiting.to_string();
                    }
                    Err(err) => {
                        if err == s.provider_tidal_expired {
                            self.tidal_device_auth = None;
                            self.status_line = err;
                        } else {
                            self.status_line = s.provider_tidal_poll_failed.replace("{err}", &err);
                        }
                    }
                }
            }
            AppEvent::LosslessUpgradeFinished(report) => {
                let s = sonata_runtime::i18n::strings(self.config.language);
                self.upgrading_downloads = false;
                self.refresh_downloads();
                self.status_line = s
                    .flac_upgrade_summary
                    .replace("{upgraded}", &report.upgraded.to_string())
                    .replace("{unavailable}", &report.unavailable.to_string())
                    .replace("{failed}", &report.failed.to_string());
            }
            AppEvent::RemotePlaylistDeleted {
                playlist_id,
                result,
            } => {
                let s = sonata_runtime::i18n::strings(self.config.language);
                match result {
                    Ok(()) => {
                        self.ytm_playlists.retain(|p| p.id != playlist_id);
                        if self.current_playlist_id.as_deref() == Some(playlist_id.as_str()) {
                            self.current_playlist_id = None;
                            self.visible_tracks.clear();
                        }
                        self.rebuild_sidebar();
                        self.status_line = s.deleted_remote_playlist.to_string();
                    }
                    Err(err) => {
                        self.status_line = format!("{}: {err}", s.delete_failed);
                    }
                }
            }
            AppEvent::Mpris(cmd) => match cmd {
                MprisCmd::SetPaused(paused) => {
                    self.enqueue_session_cmd(SessionCommand::SetPaused(paused));
                }
                MprisCmd::TogglePause => {
                    self.enqueue_session_cmd(SessionCommand::TogglePause);
                }
                MprisCmd::Stop => {
                    self.enqueue_session_cmd(SessionCommand::Stop);
                }
                MprisCmd::NextTrack => {
                    self.enqueue_session_cmd(SessionCommand::Next);
                }
                MprisCmd::PrevTrack => {
                    self.enqueue_session_cmd(SessionCommand::Previous {
                        restart_if_after_secs: Some(4.0),
                    });
                }
                MprisCmd::SeekRelative(secs) => {
                    self.seek(secs);
                }
                MprisCmd::SeekAbsolute(secs) => {
                    self.seek_to(secs);
                }
                MprisCmd::SetVolume(pct) => {
                    self.set_volume(pct, true);
                }
                MprisCmd::SetShuffle(shuffle) => {
                    let delta = self.playback.shuffle != shuffle;
                    if delta {
                        self.enqueue_session_cmd(SessionCommand::ToggleShuffle);
                    }
                }
                MprisCmd::SetRepeat(target) => {
                    self.playback.repeat = target;
                    self.enqueue_session_cmd(SessionCommand::SetRepeat(target));
                }
                MprisCmd::Quit => {
                    self.should_quit = true;
                }
            },
        }
    }

    pub(crate) fn save_config_async(&self) {
        #[cfg(test)]
        {
            self.config_save_count.fetch_add(1, Ordering::Relaxed);
            if self.suppress_config_save {
                return;
            }
        }
        let cfg = self.config.clone();
        if let Ok(handle) = tokio::runtime::Handle::try_current() {
            handle.spawn_blocking(move || {
                if let Err(err) = cfg.save() {
                    tracing::warn!(?err, "failed to save tui config");
                }
            });
        } else {
            let _ = cfg.save();
        }
    }

    pub(crate) fn persist_playback_session_async(&mut self) {
        #[cfg(test)]
        if self.suppress_config_save {
            return;
        }
        let pos = self.interpolated_position();
        let snapshot = sonata_runtime::player::PersistedPlaybackSession::from_playback(
            &self.playback.queue,
            self.playback.current_index,
            &self.playback.history,
            pos,
            None,
            self.playback.stream_badge.clone(),
        );
        let path = self.paths.playback_session_path();
        self.last_session_persist_at = Some(std::time::Instant::now());
        if let Ok(handle) = tokio::runtime::Handle::try_current() {
            handle.spawn_blocking(move || {
                if let Err(err) =
                    sonata_runtime::player::save_playback_session(&path, snapshot.as_ref())
                {
                    tracing::warn!(client = "tui", ?err, "failed to persist playback session");
                }
            });
        } else if let Err(err) =
            sonata_runtime::player::save_playback_session(&path, snapshot.as_ref())
        {
            tracing::warn!(client = "tui", ?err, "failed to persist playback session");
        }
    }

    pub(crate) fn check_for_updates(&mut self) {
        if self
            .update_info
            .as_ref()
            .is_some_and(|info| info.update_available)
        {
            const DEFAULT_RELEASES_URL: &str = "https://github.com/MehmetCanWT/sonata/releases";
            let url = self
                .update_info
                .as_ref()
                .and_then(|info| validated_https_url(&info.release_url))
                .unwrap_or_else(|| DEFAULT_RELEASES_URL.to_string());
            let _ = std::thread::Builder::new()
                .name("sonata-url-open".into())
                .spawn(move || {
                    #[cfg(target_os = "macos")]
                    let mut cmd = {
                        let mut c = std::process::Command::new("open");
                        c.arg(&url);
                        c
                    };
                    #[cfg(target_os = "windows")]
                    let mut cmd = {
                        let mut c = std::process::Command::new("rundll32");
                        c.args(["url.dll,FileProtocolHandler", &url]);
                        c
                    };
                    #[cfg(all(not(target_os = "macos"), not(target_os = "windows")))]
                    let mut cmd = {
                        let mut c = std::process::Command::new("xdg-open");
                        c.arg(&url);
                        c
                    };
                    if let Ok(mut child) = cmd
                        .stdin(std::process::Stdio::null())
                        .stdout(std::process::Stdio::null())
                        .stderr(std::process::Stdio::null())
                        .spawn()
                    {
                        let _ = child.wait();
                    }
                });
            let s = sonata_runtime::i18n::strings(self.config.language);
            self.status_line = s.opened_github_releases.to_string();
            return;
        }
        let s = sonata_runtime::i18n::strings(self.config.language);
        self.status_line = s.checking_updates.to_string();
        Self::spawn_update_check(self.http.clone(), self.tx.clone());
    }

    fn spawn_update_check(http: Client, tx: mpsc::UnboundedSender<AppEvent>) {
        tokio::spawn(async move {
            match sonata_core::updater::check_for_updates_for(
                &http,
                sonata_core::updater::UpdateTarget::Tui,
                sonata_core::updater::CURRENT_VERSION,
            )
            .await
            {
                Ok(info) => {
                    let _ = tx.send(AppEvent::UpdateChecked(info));
                }
                Err(err) => {
                    tracing::warn!(error = %err, "tui update check failed");
                }
            }
        });
    }

    pub(crate) fn cycle_language(&mut self, forward: bool) {
        self.config.language = if forward {
            self.config.language.next()
        } else {
            self.config.language.prev()
        };
        self.save_config_async();
        let catalog = Arc::clone(&self.catalog);
        let lang_code = self.config.language.code();
        let db_opt = self.cache_db.clone();
        tokio::spawn(async move {
            catalog.set_language(lang_code).await;
            if let Some(db) = db_opt {
                let _ = tokio::task::spawn_blocking(move || db.invalidate_playlist(None)).await;
            }
        });
        if self.config.lyrics_translate {
            self.translated_lyrics = None;
            self.lyrics_cache_rev = self.lyrics_cache_rev.wrapping_add(1);
            self.refresh_lyrics_transforms();
        }
        self.status_line = format!(
            "{}: {}",
            sonata_runtime::i18n::strings(self.config.language).language,
            self.config.language.label()
        );
    }

    pub(crate) fn is_lyrics_scrolling(&self) -> bool {
        self.lyrics_scroll_init
            && ((self.lyrics_scroll_row - self.lyrics_scroll_target).abs() > 0.015
                || self.lyrics_scroll_vel.abs() > 0.08)
    }

    pub(crate) fn has_active_animated_artwork(&self) -> bool {
        !self.anim_art_frames.is_empty()
    }

    pub(crate) fn tick_animated_artwork(&mut self) -> bool {
        if self.anim_art_frames.is_empty() {
            return false;
        }
        let step_interval =
            std::time::Duration::from_secs_f32(1.0 / self.anim_fps.clamp(8.0, 24.0));
        if self.last_anim_step.elapsed() >= step_interval {
            self.anim_art_idx = (self.anim_art_idx + 1) % self.anim_art_frames.len();
            self.last_anim_step = Instant::now();
            return true;
        }
        false
    }

    pub(crate) fn tick_playback(&mut self) -> bool {
        if self.playback.paused
            || self.playback.loading_track
            || self.playback.current_track().is_none()
        {
            return false;
        }
        let prev_pos = self.playback.position_secs;
        let next_pos = self.interpolated_position();
        self.playback.position_secs = next_pos;
        if self
            .last_session_persist_at
            .is_none_or(|at| at.elapsed() >= std::time::Duration::from_secs(5))
        {
            self.persist_playback_session_async();
        }
        self.advance_listen_tracking();
        if self.last_connect_publish.elapsed() >= Duration::from_secs(1) {
            self.publish_connect_snapshot();
        }
        let mut visual_dirty = (prev_pos.floor() as i64) != (next_pos.floor() as i64);
        if !visual_dirty {
            if let LyricsState::Synced(ref lines) = self.lyrics {
                if !lines.is_empty() {
                    let eff_pos = sonata_core::cache::apply_lyric_offset_secs(
                        next_pos,
                        self.lyrics_offset_ms,
                    );
                    let active = sonata_core::lyrics::active_line_index(lines, eff_pos);
                    visual_dirty = active != self.lyrics_cur_active
                        || self.lyrics_changed_at.elapsed() < Duration::from_millis(320);
                }
            }
        }
        if self.tick_animated_artwork() {
            visual_dirty = true;
        }
        visual_dirty
    }

    pub(crate) async fn shutdown_playback_tasks(&mut self) {
        self.media_cache_maintenance_handle = None;
        self.finalize_listen_stats();
        for (_, handle) in self.collection_download_tasks.drain() {
            handle.abort();
        }
        if let Some(handle) = self.connect_handle.take() {
            handle.shutdown();
        }
        #[cfg(test)]
        let persist_session_on_shutdown = !self.suppress_config_save;
        #[cfg(not(test))]
        let persist_session_on_shutdown = true;
        let final_session = if persist_session_on_shutdown {
            self.session.snapshot_persistence().await
        } else {
            None
        };
        let session_path = self.paths.playback_session_path();
        let (report, media_joined, _, _) = tokio::join!(
            self.session.shutdown(),
            self.media_loader
                .shutdown(std::time::Duration::from_millis(800)),
            self.discord_rpc.shutdown(),
            async {
                if persist_session_on_shutdown {
                    let _ = tokio::task::spawn_blocking(move || {
                        if let Err(err) = sonata_runtime::player::save_playback_session(
                            &session_path,
                            final_session.as_ref(),
                        ) {
                            tracing::warn!(
                                client = "tui",
                                ?err,
                                "failed to persist playback session on shutdown"
                            );
                        }
                    })
                    .await;
                }
            },
        );
        if !media_joined {
            tracing::warn!("tui media tasks exceeded shutdown timeout and were aborted");
        }
        if !report.tasks_joined_cleanly {
            tracing::warn!("playback session tasks exceeded shutdown timeout and were aborted");
        }
        sonata_runtime::config::kill_all_managed_children_now();
    }

    pub(crate) fn refresh_listening_stats(&mut self, window: StatsWindow) {
        self.stats_window = window;
        let Some(db) = self.stats_db.clone() else {
            self.stats_loading = false;
            return;
        };
        self.stats_loading = true;
        let tx = self.tx.clone();
        let scope = self.catalog.active_provider().as_key().to_string();
        tokio::task::spawn_blocking(move || {
            let summary = db.query_summary(window).unwrap_or_default();
            let taste = load_taste_profile_summary(&db, &scope);
            let _ = tx.send(AppEvent::StatsLoaded { window, summary });
            let _ = tx.send(AppEvent::TasteProfileLoaded(taste));
        });
    }

    pub(crate) fn sync_track_feedback_to_stats(&self, track: &Track, liked: bool) {
        let Some(db) = self.stats_db.clone() else {
            return;
        };
        let track_id = track.id.clone();
        let title = track.title.clone();
        let artist = track.artist.clone();
        let scope = self.catalog.active_provider().as_key().to_string();
        let tx = self.tx.clone();
        tokio::task::spawn_blocking(move || {
            if let Err(err) = db.set_track_feedback(&track_id, &title, &artist, liked, false) {
                tracing::debug!(
                    client = "tui",
                    track_id = %track_id,
                    error = %err,
                    "failed to sync track feedback to stats.db"
                );
            } else {
                let taste = load_taste_profile_summary(&db, &scope);
                let _ = tx.send(AppEvent::TasteProfileLoaded(taste));
            }
        });
    }

    pub(crate) fn save_lastfm_form(&mut self, form: &LastFmFormState) {
        self.scrobble_config.lastfm.enabled = form.enabled;
        self.scrobble_config.lastfm.username = form.username.trim().to_string();
        self.scrobble_config.lastfm.api_key = form.api_key.trim().to_string();
        self.scrobble_config.lastfm.api_secret = form.api_secret.trim().to_string();
        self.scrobble_config.lastfm.session_key = form.session_key.trim().to_string();
        let s = sonata_runtime::i18n::strings(self.config.language);
        self.persist_scrobble_config(s.lastfm_saved);
    }

    pub(crate) fn save_listenbrainz_form(&mut self, form: &ListenBrainzFormState) {
        self.scrobble_config.listenbrainz.enabled = form.enabled;
        self.scrobble_config.listenbrainz.username = form.username.trim().to_string();
        self.scrobble_config.listenbrainz.token = form.token.trim().to_string();
        let s = sonata_runtime::i18n::strings(self.config.language);
        self.persist_scrobble_config(s.listenbrainz_saved);
    }

    pub(crate) fn toggle_lastfm_enabled(&mut self) {
        self.scrobble_config.lastfm.enabled = !self.scrobble_config.lastfm.enabled;
        let s = sonata_runtime::i18n::strings(self.config.language);
        let msg = format!(
            "{}: {}",
            s.lastfm_scrobbling,
            if self.scrobble_config.lastfm.enabled {
                s.enabled
            } else {
                s.disabled
            }
        );
        self.persist_scrobble_config(&msg);
    }

    pub(crate) fn toggle_listenbrainz_enabled(&mut self) {
        self.scrobble_config.listenbrainz.enabled = !self.scrobble_config.listenbrainz.enabled;
        let s = sonata_runtime::i18n::strings(self.config.language);
        let msg = format!(
            "{}: {}",
            s.listenbrainz_scrobbling,
            if self.scrobble_config.listenbrainz.enabled {
                s.enabled
            } else {
                s.disabled
            }
        );
        self.persist_scrobble_config(&msg);
    }

    fn persist_scrobble_config(&mut self, ok_msg: &str) {
        let cfg = self.scrobble_config.clone();
        let paths = self.paths.clone();
        let tx = self.tx.clone();
        let ok_msg = ok_msg.to_string();
        let lang = self.config.language;
        tokio::spawn(async move {
            let res = tokio::task::spawn_blocking(move || cfg.save_to_paths(&paths)).await;
            let s = sonata_runtime::i18n::strings(lang);
            match res {
                Ok(Ok(())) => {
                    let _ = tx.send(AppEvent::ScrobbleError(None));
                    let _ = tx.send(AppEvent::StatusMessage(ok_msg));
                }
                Ok(Err(err)) => {
                    let safe = sensitive_text(&err.to_string());
                    let _ = tx.send(AppEvent::ScrobbleError(Some(safe.clone())));
                    let _ = tx.send(AppEvent::StatusMessage(format!(
                        "{}: {safe}",
                        s.scrobble_save_failed
                    )));
                }
                Err(err) => {
                    let safe = sensitive_text(&err.to_string());
                    let _ = tx.send(AppEvent::ScrobbleError(Some(safe.clone())));
                    let _ = tx.send(AppEvent::StatusMessage(format!(
                        "{}: {safe}",
                        s.scrobble_save_failed
                    )));
                }
            }
        });
    }

    pub(crate) fn toggle_connect(&mut self) {
        self.config.connect_enabled = !self.config.connect_enabled;
        self.save_config_async();
        self.connect_sync_needed = true;
        let s = sonata_runtime::i18n::strings(self.config.language);
        self.status_line = format!(
            "{}: {}",
            s.sonata_connect,
            if self.config.connect_enabled {
                s.enabled
            } else {
                s.disabled
            }
        );
    }

    pub(crate) fn set_connect_device_name(&mut self, name: &str) {
        let trimmed = name.trim();
        self.config.connect_device_name = if trimmed.is_empty() {
            sonata_runtime::config::DEFAULT_CONNECT_DEVICE_NAME.to_string()
        } else {
            trimmed.to_string()
        };
        self.save_config_async();
        if let Some(ref handle) = self.connect_handle {
            handle.set_device_name(self.config.effective_connect_device_name().to_string());
            self.publish_connect_snapshot();
        } else if self.config.connect_enabled {
            self.connect_sync_needed = true;
        }
        let s = sonata_runtime::i18n::strings(self.config.language);
        self.status_line = format!(
            "{}: {}",
            s.connect_device_updated,
            self.config.effective_connect_device_name()
        );
    }

    pub(crate) fn regenerate_connect_pin(&mut self) {
        if let Some(ref handle) = self.connect_handle {
            self.connect_pin = Some(handle.regenerate_pin());
            let s = sonata_runtime::i18n::strings(self.config.language);
            self.status_line = s.connect_pin_refreshed.to_string();
        }
    }

    pub(crate) fn unpair_connect_device(&mut self, device_id: &str) {
        if let Some(ref handle) = self.connect_handle {
            let task = handle.unpair_device_task(device_id);
            let tx = self.tx.clone();
            tokio::spawn(async move {
                let result = task.await.map_err(|err| sensitive_text(&err.to_string()));
                let _ = tx.send(AppEvent::ConnectUnpairFinished { result });
            });
        }
    }

    pub(crate) fn approve_connect_pair(&mut self) {
        let Some(pending) = self.connect_pending_pair.clone() else {
            return;
        };
        if let Some(ref handle) = self.connect_handle {
            let task = handle.approve_pair_request_task(&pending.request_id);
            let tx = self.tx.clone();
            tokio::spawn(async move {
                let result = task.await.map_err(|err| sensitive_text(&err.to_string()));
                let _ = tx.send(AppEvent::ConnectApprovalFinished { result });
            });
        }
    }

    pub(crate) fn reject_connect_pair(&mut self) {
        let Some(pending) = self.connect_pending_pair.clone() else {
            return;
        };
        if let Some(ref handle) = self.connect_handle {
            let s = sonata_runtime::i18n::strings(self.config.language);
            if handle.reject_pair_request(&pending.request_id) {
                self.status_line = s.connect_pair_rejected.to_string();
            }
            self.connect_pending_pair = handle.pending_pair_requests().into_iter().next();
        }
    }

    pub(crate) fn refresh_connect_pair_state(&mut self) {
        if let Some(ref mut rx) = self.connect_pair_rx {
            let pending = rx.borrow_and_update().clone();
            self.connect_pending_pair = pending.into_iter().next();
        }
        if let Some(ref handle) = self.connect_handle {
            self.connect_paired_devices = handle.paired_devices();
        }
    }

    pub(crate) async fn sync_connect_server(&mut self) {
        self.connect_sync_needed = false;
        if self.config.connect_enabled {
            if let Some(ref handle) = self.connect_handle {
                handle.set_device_name(self.config.effective_connect_device_name().to_string());
                self.publish_connect_snapshot();
                return;
            }
        } else {
            if let Some(prev) = self.connect_handle.take() {
                prev.shutdown();
            }
            self.connect_cmd_rx = None;
            self.connect_pair_rx = None;
            self.connect_pin = None;
            self.connect_http_port = None;
            self.connect_paired_devices.clear();
            self.connect_pending_pair = None;
            self.connect_error = None;
            return;
        }
        self.connect_error = None;
        let cfg = ConnectServerConfig {
            device_name: self.config.effective_connect_device_name().to_string(),
            paired_store_path: self.paths.connect_paired_path(),
            ..ConnectServerConfig::default()
        };
        match ConnectHandle::start(cfg).await {
            Ok((handle, cmd_rx)) => {
                self.connect_pin = Some(handle.current_pin());
                self.connect_http_port = Some(handle.http_port());
                self.connect_paired_devices = handle.paired_devices();
                self.connect_pair_rx = Some(handle.subscribe_pair_requests());
                self.connect_pending_pair = handle.pending_pair_requests().into_iter().next();
                self.connect_handle = Some(handle);
                self.connect_cmd_rx = Some(cmd_rx);
                self.publish_connect_snapshot();
            }
            Err(err) => {
                let s = sonata_runtime::i18n::strings(self.config.language);
                let safe = sensitive_text(&err.to_string());
                tracing::warn!(client = "tui", error = %safe, "failed to start Sonata Connect");
                self.connect_error = Some(format!("{}: {safe}", s.connect_start_failed));
            }
        }
    }

    pub(crate) fn publish_connect_snapshot(&mut self) {
        let Some(ref handle) = self.connect_handle else {
            return;
        };
        self.last_connect_publish = Instant::now();
        self.connect_paired_devices = handle.paired_devices();
        self.connect_pin = Some(handle.current_pin());
        self.connect_pending_pair = handle.pending_pair_requests().into_iter().next();
        let snapshot = self.build_connect_state_snapshot();
        handle.update_state(snapshot);
    }

    pub(crate) fn handle_connect_command(&mut self, cmd: ConnectCommand) {
        match cmd {
            ConnectCommand::Play => {
                self.enqueue_session_cmd(SessionCommand::SetPaused(false));
            }
            ConnectCommand::Pause => {
                self.enqueue_session_cmd(SessionCommand::SetPaused(true));
            }
            ConnectCommand::Next => {
                self.enqueue_session_cmd(SessionCommand::Next);
            }
            ConnectCommand::Prev => {
                self.enqueue_session_cmd(SessionCommand::Previous {
                    restart_if_after_secs: Some(4.0),
                });
            }
            ConnectCommand::SeekAbsolute { position_secs } => {
                if position_secs.is_finite() {
                    self.enqueue_session_cmd(SessionCommand::SeekAbsolute(position_secs.max(0.0)));
                }
            }
            ConnectCommand::SetVolume { volume } => {
                self.set_volume(volume, true);
            }
            ConnectCommand::SetEqualizer {
                enabled,
                preset,
                bands_db,
            } => {
                let resolved_bands = self.audio_dsp.resolve_connect_eq_bands(
                    &self.config,
                    preset.as_deref(),
                    bands_db.as_deref(),
                );
                let outcome =
                    self.audio_dsp
                        .apply_equalizer(&mut self.config, enabled, resolved_bands, true);
                self.apply_dsp_outcome(outcome);
            }
            ConnectCommand::SetNormalization { mode } => {
                let Some(parsed) = parse_normalization_mode_wire(&mode) else {
                    return;
                };
                let outcome = self.audio_dsp.apply_normalization(&mut self.config, parsed);
                self.apply_dsp_outcome(outcome);
            }
            ConnectCommand::SetAudioDevice { device } => {
                if device.chars().any(char::is_control) {
                    return;
                }
                let outcome = self.audio_dsp.apply_audio_device(
                    &mut self.config,
                    &mut self.audio_pipeline,
                    &self.audio_devices,
                    &device,
                );
                self.apply_dsp_outcome(outcome);
            }
            ConnectCommand::SetAudioExclusive { enabled } => {
                let outcome = self.audio_dsp.apply_audio_exclusive(
                    &mut self.config,
                    &mut self.audio_pipeline,
                    enabled,
                );
                self.apply_dsp_outcome(outcome);
            }
            ConnectCommand::TransferQueue {
                tracks,
                start_index,
                position_secs,
            } => {
                let local_roots = if self.config.local_music_enabled {
                    self.config.effective_local_music_dirs()
                } else {
                    Vec::new()
                };
                let personal_only_mode = self.config.personal_only_mode;
                let downloaded_track_ids = self.downloaded_track_ids.clone();
                let server_profiles = self.server_profiles.clone();
                let tx = self.tx.clone();
                tokio::task::spawn_blocking(move || {
                    let result = filter_tui_transfer_tracks(
                        tracks,
                        start_index,
                        personal_only_mode,
                        &downloaded_track_ids,
                        &local_roots,
                        &server_profiles,
                    );
                    let _ = tx.send(AppEvent::ConnectTransferQueueReady {
                        result,
                        position_secs,
                    });
                });
            }
        }
    }
}

fn load_taste_profile_summary(db: &StatsDb, scope: &str) -> Option<TasteProfileSummary> {
    let profile = db
        .load_user_taste_profile(scope)
        .ok()
        .flatten()
        .or_else(|| db.load_user_taste_profile("global").ok().flatten())?;
    if profile.sample_count == 0 {
        return None;
    }
    Some(sonata_core::stats::summarize_taste_profile(&profile))
}

pub(crate) fn validated_https_url(raw: &str) -> Option<String> {
    let trimmed = raw.trim();
    let parsed = reqwest::Url::parse(trimmed).ok()?;
    if parsed.scheme() != "https" || parsed.host_str().is_none() {
        return None;
    }
    Some(parsed.into())
}

#[cfg(test)]
mod tests {
    use super::{validated_https_url, App, AppEvent};
    use sonata_core::connect::{ConnectAudioDevice, ConnectCommand};
    use sonata_core::providers::{ProviderSource, Track};
    use sonata_runtime::config::{AppConfig, CustomEqPreset, EqPreset, NormalizationMode};
    use sonata_runtime::player::{
        AudioOutputDevice, AudioPipelineTelemetry, SessionCommand, SessionEvent,
    };
    use std::sync::atomic::Ordering;

    #[test]
    fn validated_https_url_allows_only_https_with_host() {
        assert_eq!(
            validated_https_url("https://github.com/MehmetCanWT/sonata/releases/tag/v1.0.9")
                .as_deref(),
            Some("https://github.com/MehmetCanWT/sonata/releases/tag/v1.0.9")
        );
        assert!(validated_https_url("http://github.com/MehmetCanWT/sonata").is_none());
        assert!(validated_https_url("file:///etc/passwd").is_none());
        assert!(validated_https_url("javascript:alert(1)").is_none());
        assert!(validated_https_url("-flag").is_none());
        assert!(validated_https_url("").is_none());
    }

    #[tokio::test]
    async fn build_connect_state_snapshot_populates_audio_settings_and_pipeline() {
        let cfg = AppConfig {
            connect_device_name: "TUI Living Room".to_string(),
            eq_enabled: true,
            eq_bands_db: EqPreset::BassBoost.bands_db().unwrap(),
            custom_eq_presets: vec![CustomEqPreset {
                name: "Warm Vinyl".to_string(),
                bands_db: [2.0, 1.5, 0.0, -0.5, 1.0, 0.0, 0.0, 0.0, 0.0, 0.0],
            }],
            normalization_mode: NormalizationMode::ReplayGainAlbum,
            audio_device: "alsa/hw:CARD=DAC,DEV=0".to_string(),
            audio_exclusive: true,
            crossfade_secs: 3,
            ..Default::default()
        };

        let (mut app, _srx, _arx) = App::new_for_test(cfg);
        app.playback.queue = vec![Track {
            id: "ytm-test-track-1".to_string(),
            title: "Test Track".to_string(),
            artist: "Test Artist".to_string(),
            album: "Test Album".to_string(),
            duration_secs: Some(210),
            thumbnail_url: None,
            source: ProviderSource::YouTubeMusic,
            audio_badge: None,
            set_video_id: None,
            liked: false,
            album_id: None,
            is_explicit: false,
        }];
        app.playback.current_index = Some(0);
        app.playback.paused = false;
        app.audio_devices = vec![
            AudioOutputDevice::new("auto", "Autoselect device"),
            AudioOutputDevice::new("alsa/hw:CARD=DAC,DEV=0", "USB DAC"),
        ];
        app.audio_pipeline = AudioPipelineTelemetry {
            source_label: "Jellyfin".to_string(),
            delivery: "cached".to_string(),
            codec: Some("FLAC".to_string()),
            bitrate_kbps: Some(980),
            input_sample_rate_hz: Some(96_000),
            input_bit_depth: Some(24),
            input_channels: Some(2),
            output_sample_rate_hz: Some(96_000),
            output_bit_depth: Some(24),
            output_channels: Some(2),
            resampled: false,
            current_ao: Some("alsa".to_string()),
            configured_device: "alsa/hw:CARD=DAC,DEV=0".to_string(),
            active_device: "alsa/hw:CARD=DAC,DEV=0".to_string(),
            device_fallback_active: false,
            audio_exclusive: true,
            exclusive_supported: true,
            ..Default::default()
        };

        let snap = app.build_connect_state_snapshot();
        assert_eq!(snap.device_name, "TUI Living Room");
        assert!(snap.playing);

        let settings = snap.audio_settings.expect("audio_settings populated");
        assert!(settings.eq_enabled);
        assert_eq!(settings.eq_preset, "Bass Boost");
        assert_eq!(
            settings.eq_bands_db,
            EqPreset::BassBoost.bands_db().unwrap().to_vec()
        );
        assert_eq!(settings.custom_eq_presets, vec!["Warm Vinyl".to_string()]);
        assert_eq!(settings.normalization_mode, "replaygain_album");
        assert_eq!(settings.audio_device, "alsa/hw:CARD=DAC,DEV=0");
        assert!(settings.audio_exclusive);
        assert_eq!(
            settings.audio_devices,
            vec![
                ConnectAudioDevice {
                    name: "auto".to_string(),
                    description: "Autoselect device".to_string(),
                    kind: sonata_core::player::AudioDeviceKind::SystemDefault,
                    backend: sonata_core::player::AudioBackendKind::Auto,
                    supports_exclusive: cfg!(any(target_os = "windows", target_os = "macos")),
                },
                ConnectAudioDevice {
                    name: "alsa/hw:CARD=DAC,DEV=0".to_string(),
                    description: "USB DAC".to_string(),
                    kind: sonata_core::player::AudioDeviceKind::UsbDac,
                    backend: sonata_core::player::AudioBackendKind::AlsaDirect,
                    supports_exclusive: true,
                },
            ]
        );

        let pipeline = snap.audio_pipeline.expect("audio_pipeline populated");
        assert_eq!(pipeline.source_label, "Jellyfin");
        assert_eq!(pipeline.delivery, "cached");
        assert_eq!(pipeline.codec, "FLAC");
        assert_eq!(pipeline.bitrate_kbps, Some(980));
        assert_eq!(pipeline.input_sample_rate_hz, Some(96_000));
        assert_eq!(pipeline.input_bit_depth, Some(24));
        assert_eq!(pipeline.input_channels, Some(2));
        assert_eq!(pipeline.output_sample_rate_hz, Some(96_000));
        assert_eq!(pipeline.output_bit_depth, Some(24));
        assert_eq!(pipeline.output_channels, Some(2));
        assert!(!pipeline.resampled);
        assert_eq!(pipeline.active_ao, "alsa");
        assert_eq!(pipeline.active_device, "alsa/hw:CARD=DAC,DEV=0");
        assert!(pipeline.audio_exclusive);
        assert!(pipeline.exclusive_supported);
        // Exclusive Mode auto-bypasses software DSP so bit_transparent_dsp is true and dsp_stages empty.
        assert!(pipeline.bit_transparent_dsp);
        assert!(pipeline.dsp_stages.is_empty());
        app.config.audio_exclusive = false;
        let non_excl_pipeline = app
            .build_connect_state_snapshot()
            .audio_pipeline
            .expect("audio_pipeline populated");
        assert_eq!(non_excl_pipeline.dsp_stages.len(), 3);

        // Switching to bit-transparent clears dsp_stages and sets bit_transparent_dsp.
        app.config.eq_enabled = false;
        app.config.normalization_mode = NormalizationMode::Off;
        app.config.crossfade_secs = 0;
        let bt_snap = app.build_connect_state_snapshot();
        let bt_pipeline = bt_snap.audio_pipeline.expect("audio_pipeline populated");
        assert!(bt_pipeline.bit_transparent_dsp);
        assert!(bt_pipeline.dsp_stages.is_empty());
    }

    #[tokio::test]
    async fn handle_connect_command_handles_audio_controls_and_persists_state() {
        let mut cfg = AppConfig {
            custom_eq_presets: vec![CustomEqPreset {
                name: "Late Desk".to_string(),
                bands_db: [1.5, 0.5, 0.0, -1.0, -2.0, 0.0, 0.0, 0.0, 0.0, 0.0],
            }],
            device_auto_eq_enabled: true,
            ..Default::default()
        };
        cfg.device_eq_profiles
            .insert("alsa/hw:CARD=DAC,DEV=0".to_string(), "Vocal".to_string());

        let (mut app, _srx, _arx) = App::new_for_test(cfg);
        app.audio_devices = vec![
            AudioOutputDevice::new("auto", "Autoselect device"),
            AudioOutputDevice::new("pipewire/alsa_output.pci", "PipeWire Built-in Audio"),
            AudioOutputDevice::new("alsa/hw:CARD=DAC,DEV=0", "USB DAC"),
        ];
        app.pending_session_cmds.clear();
        let mut expected_saves = app.config_save_count.load(Ordering::Relaxed);
        let s = sonata_runtime::i18n::strings(app.config.language);

        // 1. SetEqualizer via built-in preset name
        app.handle_connect_command(ConnectCommand::SetEqualizer {
            enabled: true,
            preset: Some("Bass Boost".to_string()),
            bands_db: None,
        });
        expected_saves += 1;
        assert!(app.config.eq_enabled);
        assert_eq!(
            app.config.eq_bands_db,
            EqPreset::BassBoost.bands_db().unwrap()
        );
        assert_eq!(
            app.config_save_count.load(Ordering::Relaxed),
            expected_saves
        );
        assert_eq!(
            app.status_line,
            format!("{}: {}", s.equalizer, s.eq_preset_bass_boost)
        );
        assert!(matches!(
            app.pending_session_cmds.back(),
            Some(SessionCommand::SetEqualizer {
                enabled: true,
                bands_db,
            }) if *bands_db == EqPreset::BassBoost.bands_db().unwrap()
        ));

        // 1b. SetEqualizer via custom preset name
        app.handle_connect_command(ConnectCommand::SetEqualizer {
            enabled: true,
            preset: Some("late desk".to_string()),
            bands_db: None,
        });
        expected_saves += 1;
        assert_eq!(
            app.config.eq_bands_db,
            [1.5, 0.5, 0.0, -1.0, -2.0, 0.0, 0.0, 0.0, 0.0, 0.0]
        );
        assert_eq!(app.status_line, format!("{}: Late Desk", s.equalizer));

        // 1c. SetEqualizer via raw clamped bands + disabled
        app.handle_connect_command(ConnectCommand::SetEqualizer {
            enabled: false,
            preset: None,
            bands_db: Some(vec![
                20.0,
                -20.0,
                f32::NAN,
                3.0,
                -1.5,
                0.0,
                0.0,
                0.0,
                0.0,
                0.0,
            ]),
        });
        expected_saves += 1;
        assert!(!app.config.eq_enabled);
        assert_eq!(
            app.config.eq_bands_db,
            [12.0, -12.0, 0.0, 3.0, -1.5, 0.0, 0.0, 0.0, 0.0, 0.0]
        );
        assert_eq!(app.status_line, format!("{}: {}", s.equalizer, s.disabled));

        // 2. SetNormalization valid & invalid
        app.handle_connect_command(ConnectCommand::SetNormalization {
            mode: "dynamic".to_string(),
        });
        expected_saves += 1;
        assert_eq!(app.config.normalization_mode, NormalizationMode::Dynamic);
        assert_eq!(
            app.config_save_count.load(Ordering::Relaxed),
            expected_saves
        );
        assert_eq!(
            app.status_line,
            format!("{}: {}", s.normalization, s.norm_dynamic)
        );
        assert!(matches!(
            app.pending_session_cmds.back(),
            Some(SessionCommand::SetNormalizationMode(
                NormalizationMode::Dynamic
            ))
        ));

        app.handle_connect_command(ConnectCommand::SetNormalization {
            mode: "invalid_mode".to_string(),
        });
        assert_eq!(app.config.normalization_mode, NormalizationMode::Dynamic);
        assert_eq!(
            app.config_save_count.load(Ordering::Relaxed),
            expected_saves
        );

        // 3. SetAudioDevice updates config, rejects control chars, and triggers Auto-EQ
        app.handle_connect_command(ConnectCommand::SetAudioDevice {
            device: "bad\ndevice".to_string(),
        });
        assert_eq!(app.config.audio_device, "auto");
        assert_eq!(
            app.config_save_count.load(Ordering::Relaxed),
            expected_saves
        );

        app.handle_connect_command(ConnectCommand::SetAudioDevice {
            device: "pipewire/alsa_output.pci".to_string(),
        });
        expected_saves += 1;
        assert_eq!(app.config.audio_device, "pipewire/alsa_output.pci");
        assert!(!app.audio_pipeline.exclusive_supported);
        assert_eq!(
            app.status_line,
            format!("{}: PipeWire Built-in Audio", s.output_device)
        );
        assert!(matches!(
            app.pending_session_cmds.back(),
            Some(SessionCommand::SetAudioDevice(dev)) if dev == "pipewire/alsa_output.pci"
        ));

        // 4. SetAudioExclusive on unsupported PipeWire surfaces unsupported notice
        app.handle_connect_command(ConnectCommand::SetAudioExclusive { enabled: true });
        expected_saves += 1;
        assert!(app.config.audio_exclusive);
        assert!(app.audio_pipeline.audio_exclusive);
        assert!(app.status_line.contains(s.exclusive_unsupported_notice));
        assert!(matches!(
            app.pending_session_cmds.back(),
            Some(SessionCommand::SetAudioExclusive(true))
        ));

        // Switching to ALSA DAC triggers bound Vocal Auto-EQ and enables exclusive support
        app.handle_connect_command(ConnectCommand::SetAudioDevice {
            device: "alsa/hw:CARD=DAC,DEV=0".to_string(),
        });
        expected_saves += 1; // SetAudioDevice + Auto-EQ applied in one DspUpdateOutcome
        assert_eq!(app.config.audio_device, "alsa/hw:CARD=DAC,DEV=0");
        assert!(app.audio_pipeline.exclusive_supported);
        assert!(app.config.eq_enabled);
        assert_eq!(app.config.eq_bands_db, EqPreset::Vocal.bands_db().unwrap());
        assert!(app.status_line.contains(s.device_auto_eq_applied));
        assert_eq!(
            app.config_save_count.load(Ordering::Relaxed),
            expected_saves
        );
    }

    #[tokio::test]
    async fn tui_like_sync_prevents_queue_revert_and_rolls_back_vllm_on_error() {
        let (mut app, _srx, _arx) = App::new_for_test(AppConfig::default());
        let mut track = Track {
            id: "test-track-tui-1".to_string(),
            title: "Test Track".to_string(),
            artist: "Test Artist".to_string(),
            album: "Test Album".to_string(),
            album_id: None,
            duration_secs: Some(180),
            thumbnail_url: None,
            source: ProviderSource::YouTubeMusic,
            liked: true,
            is_explicit: false,
            set_video_id: None,
            audio_badge: None,
        };
        app.liked_track_ids.insert(track.id.clone());
        app.current_playlist_id = Some("VLLM".to_string());
        app.visible_tracks = vec![track.clone()];
        app.track_table_state.select(Some(0));
        app.playback.queue = vec![track.clone()];
        app.playback.current_index = Some(0);

        // Optimistically unlike: removes from VLLM, clears liked, enqueues UpdateTrackLiked(false).
        app.apply_track_like_state(&track.id, false);
        assert!(!app.liked_track_ids.contains(&track.id));
        assert!(app.visible_tracks.is_empty());
        assert!(!app.playback.queue[0].liked);
        assert!(matches!(
            app.pending_session_cmds.back(),
            Some(SessionCommand::UpdateTrackLiked { track_id, liked: false })
                if track_id == "test-track-tui-1"
        ));

        // Stale QueueChanged with track.liked = true must NOT revert unlike.
        track.liked = true;
        app.handle_session_event(SessionEvent::QueueChanged {
            queue: vec![track.clone()],
            current_index: Some(0),
            status: None,
        });
        assert!(!app.playback.queue[0].liked);

        // Rollback on failed YTM mutation restores VLLM row and liked flags.
        app.handle_app_event(AppEvent::LikeMutationFinished {
            track: track.clone(),
            track_id: track.id.clone(),
            title: track.title.clone(),
            target_liked: false,
            vllm_restore: Some((0, track.clone())),
            error: Some("network failure".to_string()),
        });
        assert!(app.liked_track_ids.contains(&track.id));
        assert_eq!(app.visible_tracks.len(), 1);
        assert!(app.visible_tracks[0].liked);
        assert!(app.playback.queue[0].liked);
        assert!(matches!(
            app.pending_session_cmds.back(),
            Some(SessionCommand::UpdateTrackLiked { track_id, liked: true })
                if track_id == "test-track-tui-1"
        ));
    }

    #[tokio::test]
    async fn downloads_and_personal_playlist_loads_sync_against_liked_track_ids() {
        use crate::app::SidebarEntry;
        use sonata_core::playlists::PersonalPlaylist;
        use sonata_runtime::downloads::DownloadedTrack;

        let (mut app, _srx, _arx) = App::new_for_test(AppConfig::default());
        let mut stale_dl_track = Track {
            id: "test-track-sync-1".to_string(),
            title: "Test Track".to_string(),
            artist: "Test Artist".to_string(),
            album: "Test Album".to_string(),
            album_id: None,
            duration_secs: Some(180),
            thumbnail_url: None,
            source: ProviderSource::YouTubeMusic,
            liked: true,
            is_explicit: false,
            set_video_id: None,
            audio_badge: None,
        };
        let liked_track = Track {
            id: "test-track-sync-2".to_string(),
            liked: false,
            ..stale_dl_track.clone()
        };
        app.liked_track_ids.insert(liked_track.id.clone());

        // Simulate Downloads view active while receiving DownloadsLoaded with stale liked flags.
        app.sidebar_items = vec![SidebarEntry::Downloads];
        app.sidebar_idx = 0;
        app.current_playlist_id = Some("SONATA:DOWNLOADS".to_string());
        app.handle_app_event(AppEvent::DownloadsLoaded {
            tracks: vec![
                DownloadedTrack {
                    track_id: stale_dl_track.id.clone(),
                    source: ProviderSource::YouTubeMusic,
                    title: stale_dl_track.title.clone(),
                    artist: stale_dl_track.artist.clone(),
                    album: stale_dl_track.album.clone(),
                    duration_secs: Some(180),
                    audio_path: std::path::PathBuf::from("/tmp/test-1.m4a"),
                    relative_path: "audio/test-1.m4a".to_string(),
                    file_size_bytes: 1024,
                    audio_badge: "AAC".to_string(),
                    bitrate_kbps: Some(256),
                    container: "m4a".to_string(),
                    artwork_url: None,
                    artwork_path: None,
                    collection_id: None,
                    collection_title: None,
                    downloaded_at: 1,
                    last_played_at: 1,
                },
                DownloadedTrack {
                    track_id: liked_track.id.clone(),
                    source: ProviderSource::YouTubeMusic,
                    title: liked_track.title.clone(),
                    artist: liked_track.artist.clone(),
                    album: liked_track.album.clone(),
                    duration_secs: Some(180),
                    audio_path: std::path::PathBuf::from("/tmp/test-2.m4a"),
                    relative_path: "audio/test-2.m4a".to_string(),
                    file_size_bytes: 1024,
                    audio_badge: "AAC".to_string(),
                    bitrate_kbps: Some(256),
                    container: "m4a".to_string(),
                    artwork_url: None,
                    artwork_path: None,
                    collection_id: None,
                    collection_title: None,
                    downloaded_at: 1,
                    last_played_at: 1,
                },
            ],
            collections: Vec::new(),
            synced_collection_ids: std::collections::HashSet::new(),
            total_bytes: 2048,
        });
        assert!(!app.visible_tracks[0].liked);
        assert!(app.visible_tracks[1].liked);

        // Simulate Personal Playlist view receiving PersonalPlaylistsLoaded.
        stale_dl_track.liked = true;
        app.current_playlist_id = Some("personal:test-1".to_string());
        app.handle_app_event(AppEvent::PersonalPlaylistsLoaded(vec![PersonalPlaylist {
            id: "personal:test-1".to_string(),
            name: "Test Mix".to_string(),
            tracks: vec![stale_dl_track, liked_track],
            created_at_epoch_secs: 1,
            updated_at_epoch_secs: 1,
        }]));
        assert!(!app.visible_tracks[0].liked);
        assert!(app.visible_tracks[1].liked);
    }

    #[tokio::test]
    async fn refresh_session_label_shows_active_provider_username_instead_of_guest() {
        let (mut app, _srx, _arx) = App::new_for_test(AppConfig::default());
        app.active_profile = None;
        app.refresh_session_label();
        let s = sonata_runtime::i18n::strings(app.config.language);
        assert_eq!(app.browser_label, s.guest_no_browser_login);

        app.active_profile = Some(sonata_core::providers::catalog::AccountProfile {
            name: "MehmetCan".to_string(),
            email: None,
            handle: Some("@mehmetcan".to_string()),
            avatar_url: Some("https://example.com/avatar.png".to_string()),
        });
        app.refresh_session_label();
        assert!(
            app.browser_label.contains("MehmetCan"),
            "expected username in session label, got: {}",
            app.browser_label
        );
        assert_ne!(app.browser_label, s.guest_no_browser_login);
    }

    #[tokio::test]
    async fn animated_artwork_always_enabled_and_advances_when_paused_or_reduce_motion() {
        use std::time::{Duration, Instant};

        let cfg = AppConfig {
            motion_covers: false,
            reduce_motion: true,
            ..AppConfig::default()
        };
        let (mut app, _srx, _arx) = App::new_for_test(cfg);
        assert!(app.config.motion_covers);
        assert!(app.config.reduce_motion);

        app.playback.paused = true;
        assert!(!app.has_active_animated_artwork());
        assert!(!app.tick_animated_artwork());

        app.anim_art_frames = vec![(None, vec![1]), (None, vec![2]), (None, vec![3])];
        app.anim_art_idx = 0;
        app.anim_fps = 12.0;
        app.last_anim_step = Instant::now() - Duration::from_secs(1);

        assert!(app.has_active_animated_artwork());
        assert!(app.tick_animated_artwork());
        assert_eq!(app.anim_art_idx, 1);

        // Immediately after stepping, interval has not elapsed yet.
        assert!(!app.tick_animated_artwork());
        assert_eq!(app.anim_art_idx, 1);

        // Wrap-around still works while paused with reduce_motion enabled.
        app.last_anim_step = Instant::now() - Duration::from_secs(1);
        assert!(app.tick_animated_artwork());
        assert_eq!(app.anim_art_idx, 2);
        app.last_anim_step = Instant::now() - Duration::from_secs(1);
        assert!(app.tick_animated_artwork());
        assert_eq!(app.anim_art_idx, 0);
    }

    #[tokio::test]
    async fn like_mutation_syncs_explicit_feedback_to_stats_db_and_ignores_errors() {
        let (mut app, _srx, _arx) = App::new_for_test(AppConfig::default());
        let db = sonata_core::stats::StatsDb::open_with_paths(&app.paths).expect("stats db");
        app.stats_db = Some(db.clone());

        let track = Track {
            id: "ytm-feedback-1".to_string(),
            title: "Midnight Signal".to_string(),
            artist: "Sonata Synth".to_string(),
            album: "Wave".to_string(),
            album_id: None,
            duration_secs: Some(195),
            thumbnail_url: None,
            source: ProviderSource::YouTubeMusic,
            liked: false,
            is_explicit: false,
            set_video_id: None,
            audio_badge: None,
        };

        // Failed remote mutation must not record feedback.
        app.handle_app_event(AppEvent::LikeMutationFinished {
            track: track.clone(),
            track_id: track.id.clone(),
            title: track.title.clone(),
            target_liked: true,
            vllm_restore: None,
            error: Some("network error".to_string()),
        });
        tokio::time::sleep(std::time::Duration::from_millis(25)).await;
        assert!(db.list_liked_keys().expect("list liked").is_empty());

        // Successful like records track_feedback in StatsDb.
        app.handle_app_event(AppEvent::LikeMutationFinished {
            track: track.clone(),
            track_id: track.id.clone(),
            title: track.title.clone(),
            target_liked: true,
            vllm_restore: None,
            error: None,
        });
        let deadline = tokio::time::Instant::now() + std::time::Duration::from_secs(2);
        while !db
            .list_liked_keys()
            .expect("list liked")
            .iter()
            .any(|k| k == "ytm-feedback-1")
            && tokio::time::Instant::now() < deadline
        {
            tokio::time::sleep(std::time::Duration::from_millis(5)).await;
        }
        assert!(db
            .list_liked_keys()
            .expect("list liked")
            .iter()
            .any(|k| k == "ytm-feedback-1"));

        // Successful unlike clears liked flag in StatsDb.
        app.handle_app_event(AppEvent::LikeMutationFinished {
            track: track.clone(),
            track_id: track.id.clone(),
            title: track.title.clone(),
            target_liked: false,
            vllm_restore: None,
            error: None,
        });
        let deadline = tokio::time::Instant::now() + std::time::Duration::from_secs(2);
        while db
            .list_liked_keys()
            .expect("list liked")
            .iter()
            .any(|k| k == "ytm-feedback-1")
            && tokio::time::Instant::now() < deadline
        {
            tokio::time::sleep(std::time::Duration::from_millis(5)).await;
        }
        assert!(!db
            .list_liked_keys()
            .expect("list liked")
            .iter()
            .any(|k| k == "ytm-feedback-1"));
    }
}
