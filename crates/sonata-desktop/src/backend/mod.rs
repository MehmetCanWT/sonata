//! Headless playback and state engine behind the Tauri desktop client, running on its own Tokio runtime thread.
//!
//! 1. **Engine Lifecycle (`spawn_backend`, `run_backend_loop`)**: initializes providers, audio session,
//!    and multiplexes UI commands, internal events, Connect commands, and playback ticks.
//! 2. **Domain Submodules**: delegates state (`state`), audio/DSP (`audio_dsp`), commands (`commands`),
//!    internal events (`events`), Sonata Connect (`connect`), snapshots (`snapshot`), playback (`playback`),
//!    and library/downloads/servers (`library`).
//! 3. **Types & Re-exports**: exposes `BackendHandle`, `BackendCmd`, `DesktopSnapshot`, `SnapshotRevisions`,
//!    and navigation/status DTO helpers via `types`.

mod audio_dsp;
mod commands;
mod connect;
mod events;
mod library;
pub(crate) mod playback;
mod published;
mod snapshot;
mod state;
#[cfg(test)]
mod tests;
mod types;

pub(crate) use commands::{format_dedup_status, validate_save_queue_as_playlist};
pub(crate) use published::PublishedState;
pub(crate) use sonata_core::providers::ytmusic::{
    AlbumDetail, MoodCategoryTile, MoodChip, RichSearchResult,
};
use sonata_core::providers::CatalogProvider;
pub(crate) use types::{
    BackendCmd, BackendHandle, DesktopSnapshot, NavTarget, ScrobbleUiStatus, SnapshotRevisions,
    UiWindowCmd,
};

use connect::{recv_connect_cmd, recv_connect_pair_change};
use published::{
    AudioSlice, AuthSlice, ConnectSlice, DownloadsSlice, HomeSlice, LikedSlice, LocalSlice,
    PlaybackSlice, PlaylistsSlice, RadioSlice, ServersSlice, StatsSlice, StatusSlice,
    VersionedSlice,
};
use state::{
    default_audio_devices_for, initial_audio_pipeline, linux_core_paths, linux_resolver_profile,
    BackendEngine,
};

use crate::integrations::mpris::{spawn_mpris, MprisSnapshot, MprisUpdate};
use crate::integrations::tray::{spawn_tray, TrayState};
use sonata_core::auth::ExtractedCookies;
use sonata_core::cache::{enforce_media_cache_limit_async, start_media_cache_maintenance, CacheDb};
use sonata_core::player::PlaybackState;
use sonata_core::playlists::PersonalPlaylistStore;
use sonata_core::providers::catalog::{
    ActiveProviderState, ActiveProviderStore, ProviderCapabilities,
};
use sonata_core::providers::servers::{load_server_profiles, ServerClient, ServerProfile};
use sonata_core::providers::ytmusic::YtMusicClient;
use sonata_core::providers::{build_http_client, Playlist};
use sonata_core::scrobble::{ScrobbleClient, ScrobbleConfig};
use sonata_runtime::auth::{list_supported_browsers, BrowserOption};
use sonata_runtime::automix::AutomixService;
use sonata_runtime::catalog::CatalogSession;
use sonata_runtime::config::{
    sanitize_audio_device, sanitize_crossfade_secs, sanitize_eq_bands, sanitize_eq_preamp_db,
    sanitize_playback_speed, AppConfig,
};
use sonata_runtime::discord::{DiscordRpcHandle, DiscordRpcStatus};
use sonata_runtime::downloads::{DownloadStore, DownloadedCollection, DownloadedTrack};
use sonata_runtime::player::{
    AudioDspController, DualDeckMpvDriver, ListenTelemetryController, NoopAudioDriver,
    PlaybackAudioDriver, PlaybackSession, PlaybackSessionConfig, PlaybackStreamSource,
    SessionCommand, SessionPolicy, TrackMediaLoader,
};
use sonata_runtime::process::LinuxStreamResolver;
use std::collections::{HashMap, HashSet};
use std::sync::atomic::{AtomicBool, AtomicU64};
use std::sync::Arc;
use std::time::Duration;
use tokio::sync::{mpsc, watch};

pub(crate) fn spawn_backend(
    win_tx: mpsc::UnboundedSender<UiWindowCmd>,
) -> anyhow::Result<BackendHandle> {
    let mut config = AppConfig::load();
    config.eq_bands_db = sanitize_eq_bands(config.eq_bands_db);
    config.eq_preamp_db = sanitize_eq_preamp_db(config.eq_preamp_db);
    config.audio_device = sanitize_audio_device(&config.audio_device);
    let paths = linux_core_paths();
    let available_browsers = list_supported_browsers();

    let cache_db = CacheDb::open_with_paths(&paths, config.cache_limit_gb > 0);
    let initial_browser = config.desktop_ytm_browser.clone();
    let ytm_playlists = if initial_browser.is_some() {
        cache_db
            .as_ref()
            .and_then(|db| db.get_library("ytm"))
            .unwrap_or_default()
    } else {
        Vec::new()
    };

    let mut playback = PlaybackState::new(config.volume);
    playback.shuffle = config.shuffle;
    playback.repeat = config.repeat_mode;

    let download_store = DownloadStore::open(config.effective_downloads_dir()).ok();
    let (downloaded_tracks, downloaded_collections, synced_collection_ids, downloads_total_bytes) =
        if let Some(ref store) = download_store {
            (
                store.list_tracks().unwrap_or_default(),
                store.list_collections().unwrap_or_default(),
                store
                    .list_synced_collection_ids()
                    .unwrap_or_default()
                    .into_iter()
                    .collect(),
                store.total_bytes().unwrap_or(0),
            )
        } else {
            (Vec::new(), Vec::new(), HashSet::new(), 0)
        };
    let downloaded_track_ids: HashSet<String> = downloaded_tracks
        .iter()
        .map(|t| t.track_id.clone())
        .collect();
    let server_profiles = load_server_profiles(&paths).unwrap_or_default();
    let personal_playlists = PersonalPlaylistStore::new(&paths)
        .list()
        .unwrap_or_default();
    let initial_scrobble_cfg = ScrobbleConfig::load_from_paths(&paths).unwrap_or_default();
    let initial_scrobble_status = ScrobbleUiStatus {
        lastfm_enabled: initial_scrobble_cfg.lastfm.enabled,
        lastfm_configured: initial_scrobble_cfg.lastfm.is_configured(),
        lastfm_username: initial_scrobble_cfg.lastfm.username.clone(),
        lastfm_api_key: initial_scrobble_cfg.lastfm.api_key.clone(),
        listenbrainz_enabled: initial_scrobble_cfg.listenbrainz.enabled,
        listenbrainz_configured: initial_scrobble_cfg.listenbrainz.is_configured(),
        listenbrainz_username: initial_scrobble_cfg.listenbrainz.username.clone(),
        last_error: None,
    };
    let active_server_id = server_profiles
        .iter()
        .find(|p| p.enabled)
        .or_else(|| server_profiles.first())
        .map(|p| p.id.clone());
    let initial_discord_status = if config.discord_rpc_enabled {
        DiscordRpcStatus::Disconnected
    } else {
        DiscordRpcStatus::Disabled
    };
    let initial_nav = if config.personal_only_mode {
        NavTarget::Library
    } else {
        NavTarget::Home
    };
    let initial_active_provider = ActiveProviderStore::load(&paths);
    let s = sonata_runtime::i18n::strings(config.language);
    let initial_status = if config.personal_only_mode {
        s.personal_only_active.to_string()
    } else if initial_active_provider == CatalogProvider::YouTubeMusic {
        s.loading_ytm_home.to_string()
    } else {
        sonata_runtime::i18n::fmt_loading_item(
            config.language,
            initial_active_provider.display_name(),
        )
    };

    let initial_bit_transparent_dsp = compute_bit_transparent_dsp_startup(&config);
    let initial_automix_status =
        sonata_core::automix::inspect_models_status(&paths.automix_models_dir(), false, None);

    let initial_provider_state = ActiveProviderState {
        active_provider: initial_active_provider,
        capabilities: ProviderCapabilities::for_provider(initial_active_provider),
        accounts: Vec::new(),
    };
    let initial_published = PublishedState {
        config: VersionedSlice::new(config.clone()),
        status: VersionedSlice::new(StatusSlice {
            active_nav: initial_nav,
            status_line: initial_status,
            discord_status: initial_discord_status,
            ..StatusSlice::default()
        }),
        auth: VersionedSlice::new(AuthSlice {
            available_browsers: available_browsers.clone(),
            signed_in_browser: initial_browser.clone(),
            provider_state: initial_provider_state,
            ..AuthSlice::default()
        }),
        playlists: VersionedSlice::new(PlaylistsSlice {
            ytm_playlists: ytm_playlists.clone(),
            personal_playlists: personal_playlists.clone(),
            ..PlaylistsSlice::default()
        }),
        home: VersionedSlice::new(HomeSlice {
            home_loading: !config.personal_only_mode,
            ..HomeSlice::default()
        }),
        radio: VersionedSlice::new(RadioSlice {
            radio_loading: !config.personal_only_mode,
            ..RadioSlice::default()
        }),
        playback: VersionedSlice::new(PlaybackSlice {
            volume: config.volume,
            shuffle: config.shuffle,
            repeat: config.repeat_mode,
            autoplay: config.autoplay,
            stream_badge: s.idle.to_string(),
            playback_speed: config.playback_speed,
            skip_silence: config.skip_silence,
            bit_transparent_dsp: initial_bit_transparent_dsp,
            ambient_rgb: (28, 28, 34),
            ..PlaybackSlice::default()
        }),
        audio: VersionedSlice::new(AudioSlice {
            audio_devices: default_audio_devices_for(config.language),
            audio_pipeline: initial_audio_pipeline(&config),
        }),
        downloads: VersionedSlice::new(DownloadsSlice {
            downloaded_tracks: downloaded_tracks.clone(),
            downloaded_collections: downloaded_collections.clone(),
            synced_collection_ids: synced_collection_ids.clone(),
            downloaded_track_ids: downloaded_track_ids.clone(),
            downloads_total_bytes,
            ..DownloadsSlice::default()
        }),
        servers: VersionedSlice::new(ServersSlice {
            server_profiles: server_profiles.clone(),
            active_server_id: active_server_id.clone(),
            ..ServersSlice::default()
        }),
        local: VersionedSlice::new(LocalSlice {
            local_scanning: config.local_music_enabled,
            ..LocalSlice::default()
        }),
        stats: VersionedSlice::new(StatsSlice {
            scrobble_status: initial_scrobble_status,
            stats_loading: true,
            ..StatsSlice::default()
        }),
        connect: VersionedSlice::new(ConnectSlice {
            automix_models_ready: initial_automix_status.ready,
            automix_models_total_bytes: initial_automix_status.total_bytes,
            automix_models_error: initial_automix_status.last_error,
            ..ConnectSlice::default()
        }),
        ..PublishedState::default()
    };
    let initial_snapshot = Arc::new(initial_published.snapshot_at_current_revision(0.0));

    let (cmd_tx, cmd_rx) = mpsc::unbounded_channel();
    let (snap_tx, snap_rx) = watch::channel(initial_snapshot);
    let (progress_tx, progress_rx) = watch::channel((0.0_f64, 0.0_f64));
    let mpris_tx = spawn_mpris(cmd_tx.clone(), win_tx.clone());
    let _ = mpris_tx.send(MprisUpdate::Sync(Box::new(MprisSnapshot {
        paused: true,
        volume: config.volume,
        shuffle: config.shuffle,
        repeat: config.repeat_mode,
        ..MprisSnapshot::default()
    })));

    let extensions = sonata_runtime::extensions::create_runtime_extension_manager(
        paths.clone(),
        build_http_client(),
    );
    let extensions_thread = extensions.clone();
    let cmd_tx_thread = cmd_tx.clone();
    let win_tx_thread = win_tx.clone();
    std::thread::Builder::new()
        .name("sonata-backend".into())
        .spawn(move || {
            let Ok(rt) = tokio::runtime::Builder::new_multi_thread()
                .worker_threads(2)
                .max_blocking_threads(8)
                .thread_name("sonata-bg")
                .enable_all()
                .build()
            else {
                return;
            };
            rt.block_on(run_backend_loop(
                config,
                cache_db,
                available_browsers,
                initial_browser,
                ytm_playlists,
                playback,
                download_store,
                downloaded_tracks,
                downloaded_collections,
                synced_collection_ids,
                downloaded_track_ids,
                downloads_total_bytes,
                server_profiles,
                personal_playlists,
                active_server_id,
                cmd_tx_thread,
                cmd_rx,
                snap_tx,
                progress_tx,
                mpris_tx,
                win_tx_thread,
                extensions_thread,
            ));
        })?;

    Ok(BackendHandle {
        cmd_tx,
        snap_rx,
        progress_rx,
        shutdown_completed: Arc::new(AtomicBool::new(false)),
        extensions,
    })
}

fn compute_bit_transparent_dsp_startup(config: &AppConfig) -> bool {
    AudioDspController::compute_bit_transparent_dsp(
        config,
        false,
        sanitize_playback_speed(config.playback_speed),
    )
}

#[allow(clippy::too_many_arguments)]
async fn run_backend_loop(
    mut config: AppConfig,
    cache_db: Option<CacheDb>,
    available_browsers: Vec<BrowserOption>,
    initial_browser: Option<String>,
    ytm_playlists: Vec<Playlist>,
    playback: PlaybackState,
    download_store: Option<DownloadStore>,
    downloaded_tracks: Vec<DownloadedTrack>,
    downloaded_collections: Vec<DownloadedCollection>,
    synced_collection_ids: HashSet<String>,
    downloaded_track_ids: HashSet<String>,
    downloads_total_bytes: u64,
    server_profiles: Vec<ServerProfile>,
    personal_playlists: Vec<sonata_core::playlists::PersonalPlaylist>,
    active_server_id: Option<String>,
    cmd_tx: mpsc::UnboundedSender<BackendCmd>,
    mut cmd_rx: mpsc::UnboundedReceiver<BackendCmd>,
    snap_tx: watch::Sender<Arc<DesktopSnapshot>>,
    progress_tx: watch::Sender<(f64, f64)>,
    mpris_tx: mpsc::UnboundedSender<MprisUpdate>,
    win_tx: mpsc::UnboundedSender<UiWindowCmd>,
    extensions: Arc<sonata_core::extensions::ExtensionManager>,
) {
    let paths = linux_core_paths();
    let cache_limit_bytes = Arc::new(AtomicU64::new(config.cache_limit_bytes()));
    let _media_cache_maintenance =
        start_media_cache_maintenance(paths.clone(), Arc::clone(&cache_limit_bytes));
    let init_paths = paths.clone();
    let init_limit = config.cache_limit_bytes();
    tokio::spawn(async move {
        enforce_media_cache_limit_async(init_paths, init_limit).await;
    });

    let http = build_http_client();
    let cookies = ExtractedCookies::default();
    let fallback_lang = config.language;
    let initial_lang = tokio::task::spawn_blocking(move || {
        if crate::settings::DesktopSettings::config_path().exists() {
            crate::settings::DesktopSettings::load().language
        } else {
            fallback_lang
        }
    })
    .await
    .unwrap_or(fallback_lang);
    config.language = initial_lang;
    config.eq_bands_db = sanitize_eq_bands(config.eq_bands_db);
    config.eq_preamp_db = sanitize_eq_preamp_db(config.eq_preamp_db);
    config.audio_device = sanitize_audio_device(&config.audio_device);
    let ytm = YtMusicClient::new(http.clone(), cookies.clone()).with_language(initial_lang.code());
    let catalog = Arc::new(CatalogSession::new(
        http.clone(),
        paths.clone(),
        ytm.clone(),
        cache_db.clone(),
        initial_lang.code(),
        config.audio_quality,
    ));
    let initial_provider_state_loop = catalog.active_provider_state(None);
    let initial_active_profile = initial_provider_state_loop
        .accounts
        .iter()
        .find(|a| a.provider == initial_provider_state_loop.active_provider && a.signed_in)
        .and_then(|a| a.profile.clone());
    let mut resolver = LinuxStreamResolver::with_profile(
        http.clone(),
        ytm.clone(),
        cookies.clone(),
        cache_db.clone(),
        paths.clone(),
        linux_resolver_profile(&config),
    )
    .with_catalog_session(Arc::clone(&catalog));
    resolver.set_quality_tier(config.audio_quality).await;
    resolver.set_extension_manager(extensions);
    if let Some(ref store) = download_store {
        resolver = resolver.with_downloads_store(store.clone());
    }
    sonata_runtime::active_users::spawn_heartbeat(
        http.clone(),
        paths.clone(),
        config.active_user_counter_enabled,
        "desktop",
        env!("CARGO_PKG_VERSION"),
    );
    let discord_rpc =
        DiscordRpcHandle::spawn(ListenTelemetryController::discord_config_from(&config));
    let mut discord_status_rx = discord_rpc.subscribe_status();
    let server_client = ServerClient::new().with_cache_dir(paths.cache_dir.clone());
    let warm_resolver = resolver.clone();
    tokio::spawn(async move {
        warm_resolver.warm().await;
    });

    let (mpv_tx, mpv_rx) = mpsc::channel(64);
    let init_strings = sonata_runtime::i18n::strings(initial_lang);
    let active_provider_name = catalog.active_provider().display_name();
    let (driver, initial_status): (Arc<dyn PlaybackAudioDriver>, String) =
        match DualDeckMpvDriver::spawn_desktop(config.volume, mpv_tx).await {
            Ok(ctrl) => (
                Arc::new(ctrl),
                if catalog.active_provider() == CatalogProvider::YouTubeMusic {
                    init_strings.loading_ytm.to_string()
                } else {
                    sonata_runtime::i18n::fmt_loading_item(initial_lang, active_provider_name)
                },
            ),
            Err(e) => (
                Arc::new(NoopAudioDriver),
                format!("{}: {e}", init_strings.audio_warning),
            ),
        };

    let automix_service = AutomixService::new(paths.automix_models_dir(), cache_db.clone());
    let mut session_cfg = PlaybackSessionConfig::for_client("desktop");
    session_cfg.initial_volume = config.volume;
    session_cfg.initial_shuffle = config.shuffle;
    session_cfg.initial_repeat = config.repeat_mode;
    session_cfg.initial_gapless = config.gapless_enabled;
    session_cfg.initial_crossfade_secs = sanitize_crossfade_secs(config.crossfade_secs);
    session_cfg.initial_automix_enabled = config.automix_enabled;
    session_cfg.set_automix_service(Some(automix_service.clone()));
    session_cfg.initial_eq_enabled = config.eq_enabled;
    session_cfg.initial_eq_bands_db = sanitize_eq_bands(config.eq_bands_db);
    session_cfg.initial_eq_preamp_db = sanitize_eq_preamp_db(config.eq_preamp_db);
    session_cfg.initial_normalization_mode = config.normalization_mode;
    session_cfg.initial_audio_device = config.audio_device.clone();
    session_cfg.initial_audio_exclusive = config.audio_exclusive;
    session_cfg.policy = SessionPolicy {
        hifi_substitution: config.hifi_substitution,
        jiosaavn_enabled: config.effective_jiosaavn_enabled(),
        cache_enabled: config.cache_limit_gb > 0,
    };
    let PlaybackSession {
        handle: session,
        events: mut session_rx,
    } = PlaybackSession::spawn(
        session_cfg,
        driver,
        Arc::new(resolver.clone()) as Arc<dyn PlaybackStreamSource>,
        mpv_rx,
    );

    let (int_tx, mut int_rx) = mpsc::unbounded_channel();
    let tray_handle = spawn_tray(cmd_tx, win_tx.clone()).await;
    let initial_liked_key =
        library::desktop_playlist_cache_key(catalog.active_provider().liked_playlist_id());
    let initial_liked_ids: HashSet<String> = if let Some(db) = cache_db.clone() {
        tokio::task::spawn_blocking(move || {
            db.get_playlist(&initial_liked_key)
                .map(|(_, tracks, _)| tracks.into_iter().map(|t| t.id).collect())
                .unwrap_or_default()
        })
        .await
        .unwrap_or_default()
    } else {
        HashSet::new()
    };

    let initial_speed = sonata_runtime::config::sanitize_playback_speed(config.playback_speed);
    let initial_skip_silence = config.skip_silence;
    let initial_bit_transparent_dsp = compute_bit_transparent_dsp_startup(&config);
    if (initial_speed - sonata_runtime::config::DEFAULT_PLAYBACK_SPEED).abs() > 1e-6 {
        let _ = session
            .send(SessionCommand::SetPlaybackSpeed(initial_speed))
            .await;
    }
    if initial_skip_silence {
        let _ = session.send(SessionCommand::SetSkipSilence(true)).await;
    }
    if !config.gapless_enabled {
        let _ = session.send(SessionCommand::SetGapless(false)).await;
    }
    let scrobble_paths = paths.clone();
    let scrobble_config = tokio::task::spawn_blocking(move || {
        ScrobbleConfig::load_from_paths(&scrobble_paths).unwrap_or_default()
    })
    .await
    .unwrap_or_default();
    let scrobble_client = ScrobbleClient::new();

    let personal_only_startup = config.personal_only_mode;
    let initial_nav_loop = if personal_only_startup {
        NavTarget::Library
    } else {
        NavTarget::Home
    };
    let initial_audio_devices = default_audio_devices_for(initial_lang);
    let initial_audio_pipeline = initial_audio_pipeline(&config);
    let mut published = PublishedState {
        status: VersionedSlice::new(StatusSlice {
            active_nav: initial_nav_loop,
            status_line: initial_status,
            ..StatusSlice::default()
        }),
        auth: VersionedSlice::new(AuthSlice {
            available_browsers,
            signed_in_browser: initial_browser.clone(),
            user_profile: initial_active_profile,
            provider_state: initial_provider_state_loop,
            ..AuthSlice::default()
        }),
        playlists: VersionedSlice::new(PlaylistsSlice {
            ytm_playlists,
            personal_playlists,
            ..PlaylistsSlice::default()
        }),
        home: VersionedSlice::new(HomeSlice {
            home_loading: !personal_only_startup,
            ..HomeSlice::default()
        }),
        radio: VersionedSlice::new(RadioSlice {
            radio_loading: !personal_only_startup,
            ..RadioSlice::default()
        }),
        liked: VersionedSlice::new(LikedSlice {
            liked_track_ids: initial_liked_ids,
        }),
        playback: VersionedSlice::new(PlaybackSlice {
            volume: playback.volume,
            shuffle: playback.shuffle,
            repeat: playback.repeat,
            autoplay: config.autoplay,
            playback_speed: initial_speed,
            skip_silence: initial_skip_silence,
            bit_transparent_dsp: initial_bit_transparent_dsp,
            ambient_rgb: (28, 28, 34),
            ..PlaybackSlice::default()
        }),
        audio: VersionedSlice::new(AudioSlice {
            audio_devices: initial_audio_devices,
            audio_pipeline: initial_audio_pipeline,
        }),
        downloads: VersionedSlice::new(DownloadsSlice {
            downloaded_tracks,
            downloaded_collections,
            synced_collection_ids,
            downloaded_track_ids,
            downloads_total_bytes,
            ..DownloadsSlice::default()
        }),
        servers: VersionedSlice::new(ServersSlice {
            server_profiles,
            active_server_id: active_server_id.clone(),
            ..ServersSlice::default()
        }),
        stats: VersionedSlice::new(StatsSlice {
            stats_loading: true,
            ..StatsSlice::default()
        }),
        config: VersionedSlice::new(config),
        ..PublishedState::default()
    };
    let initial_scrobble_status = ScrobbleUiStatus {
        lastfm_enabled: scrobble_config.lastfm.enabled,
        lastfm_configured: scrobble_config.lastfm.is_configured(),
        lastfm_username: scrobble_config.lastfm.username.clone(),
        lastfm_api_key: scrobble_config.lastfm.api_key.clone(),
        listenbrainz_enabled: scrobble_config.listenbrainz.enabled,
        listenbrainz_configured: scrobble_config.listenbrainz.is_configured(),
        listenbrainz_username: scrobble_config.listenbrainz.username.clone(),
        last_error: None,
    };
    published
        .stats
        .mutate(|st| st.scrobble_status = initial_scrobble_status);

    let mut engine = BackendEngine {
        published,
        paths,
        cache_limit_bytes,
        http,
        cookies,
        ytm,
        catalog,
        resolver,
        cache_db,
        session,
        int_tx,
        snap_tx,
        progress_tx,
        mpris_tx,
        win_tx,
        tray_handle,
        last_tray_state: TrayState::default(),
        window_visible: true,
        ui_compact: false,
        hyprland_window: None,
        ytm_profile: None,
        auth_req_id: 0,
        active_queue_playlist_id: None,
        prefetched_autoplay_seed: None,
        prefetched_autoplay_tracks: Vec::new(),
        playback_history: playback.history,
        playback_position_secs: playback.position_secs,
        home_req_id: 0,
        explore_req_id: 0,
        mood_req_id: 0,
        radio_req_id: 0,
        search_req_id: 0,
        suggest_req_id: 0,
        playlist_req_id: 0,
        album_req_id: 0,
        artist_req_id: 0,
        play_seq: 0,
        config_dirty: false,
        listen_telemetry: ListenTelemetryController::new("desktop"),
        audio_dsp: AudioDspController::new(),
        media_loader: TrackMediaLoader::new(),
        sleep_timer_deadline: None,
        last_published_sleep_mins: None,
        music_video_candidate: None,
        resolved_music_video: None,
        audio_stream_badge_backup: None,
        discord_rpc,
        download_store,
        last_smart_sync_at: None,
        in_flight_collection_owners: HashMap::new(),
        collection_download_tasks: HashMap::new(),
        server_client,
        server_req_id: 0,
        local_scan_req_id: 0,
        scrobble_config,
        scrobble_client,
        scrobble_last_error: None,
        stats_db: None,
        connect_handle: None,
        connect_cmd_rx: None,
        connect_pair_rx: None,
        pending_connect_seek: None,
        automix_service,
        automix_downloading: false,
        automix_error: None,
        last_session_persist_at: None,
        #[cfg(test)]
        suppress_config_save: false,
    };

    engine.spawn_open_stats_db();
    engine.sync_connect_server().await;

    if let Some(sid) = active_server_id {
        engine.load_server_browse(sid, None, None);
    }
    engine.probe_all_server_health();
    if engine.published.config.local_music_enabled {
        engine.scan_local_music();
    }

    if !engine.published.config.personal_only_mode {
        if let Some(browser_id) = initial_browser
            .filter(|_| engine.catalog.active_provider() == CatalogProvider::YouTubeMusic)
        {
            engine.start_sign_in(browser_id);
        } else if engine.catalog.is_active_signed_in() {
            engine.refresh_account();
        } else {
            engine.load_home_feed();
            engine.load_explore();
            engine.load_radio_mixes();
        }
    } else {
        let lang = engine.published.config.language;
        let s = sonata_runtime::i18n::strings(lang);
        engine
            .published
            .status
            .mutate(|st| st.status_line = s.personal_only_active.to_string());
    }
    engine.spawn_update_check();
    engine.sync_hyprland_opacity(None);
    let restore_path = engine.paths.playback_session_path();
    let restored_session = tokio::task::spawn_blocking(move || {
        sonata_runtime::player::load_playback_session(&restore_path)
    })
    .await
    .ok()
    .flatten();
    if let Some(mut saved) = restored_session {
        if !engine.published.config.personal_only_mode || saved.retain_personal_only() {
            engine.active_queue_playlist_id = saved.active_queue_playlist_id.clone();
            let _ = engine
                .session
                .send(SessionCommand::RestoreQueue {
                    tracks: saved.queue,
                    current_index: saved.current_index,
                    history: saved.history,
                    position_secs: saved.position_secs,
                    stream_badge: saved.stream_badge,
                })
                .await;
        }
    }
    engine.publish(true).await;

    let mut smooth_tick = tokio::time::interval(Duration::from_millis(250));
    smooth_tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
    let mut listen_tick = tokio::time::interval(Duration::from_secs(1));
    listen_tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
    let mut sleep_tick = tokio::time::interval(Duration::from_secs(1));
    sleep_tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
    let mut smart_sync_tick = tokio::time::interval(Duration::from_secs(60));
    smart_sync_tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);

    loop {
        let active_play = !engine.published.playback.paused
            && !engine.published.playback.loading_track
            && engine.current_track().is_some();

        tokio::select! {
            _ = smooth_tick.tick(), if active_play => {
                if engine.tick_playback() {
                    if engine.window_visible && !engine.ui_compact {
                        let _ = engine
                            .progress_tx
                            .send((engine.playback_position_secs, engine.published.playback.duration_secs));
                    }
                    engine.export_now_playing();
                }
            }
            _ = listen_tick.tick(), if active_play => {
                engine.advance_listen_tracking();
                engine.maybe_persist_playback_session_tick();
                engine.export_now_playing();
                engine.sync_discord_rpc();
                engine.publish_connect_snapshot();
            }
            Some(ccmd) = recv_connect_cmd(&mut engine.connect_cmd_rx) => {
                engine.handle_connect_command(ccmd).await;
                engine.publish(true).await;
            }
            Ok(()) = recv_connect_pair_change(&mut engine.connect_pair_rx) => {
                engine.refresh_connect_pair_state();
                engine.publish(false).await;
            }
            _ = sleep_tick.tick(), if engine.sleep_timer_deadline.is_some() => {
                let remaining = engine.remaining_sleep_secs();
                if remaining.is_none() {
                    engine.sleep_timer_deadline = None;
                    engine.publish(false).await;
                } else if remaining.map(|s| s.div_ceil(60)) != engine.last_published_sleep_mins {
                    engine.publish(false).await;
                }
            }
            _ = smart_sync_tick.tick(), if !engine.published.config.personal_only_mode && (engine.published.config.auto_download_liked || engine.published.config.auto_upgrade_downloads_to_flac) => {
                let interval = Duration::from_secs(u64::from(engine.published.config.smart_sync_interval_hours.max(1)) * 3600);
                let due = engine
                    .last_smart_sync_at
                    .is_none_or(|prev| prev.elapsed() >= interval);
                if due {
                    engine.last_smart_sync_at = Some(std::time::Instant::now());
                    if engine.published.config.auto_download_liked {
                        engine.trigger_auto_download_liked_sync().await;
                    }
                    if engine.published.config.auto_upgrade_downloads_to_flac {
                        engine.upgrade_lossy_downloads().await;
                    }
                }
            }
            Ok(()) = discord_status_rx.changed() => {
                let _ = discord_status_rx.borrow_and_update();
                engine.publish(false).await;
            }
            Some(cmd) = cmd_rx.recv() => {
                if let BackendCmd::Shutdown(done) = cmd {
                    engine.shutdown().await;
                    let _ = done.try_send(());
                    break;
                }
                engine.handle_command(cmd).await;
                while let Ok(more) = cmd_rx.try_recv() {
                    if let BackendCmd::Shutdown(done) = more {
                        engine.shutdown().await;
                        let _ = done.try_send(());
                        return;
                    }
                    engine.handle_command(more).await;
                }
                engine.publish(true).await;
            }
            Some(sev) = session_rx.recv() => {
                engine.handle_session_event(sev).await;
                while let Ok(more) = session_rx.try_recv() {
                    engine.handle_session_event(more).await;
                }
                engine.publish(true).await;
            }
            Some(ev) = int_rx.recv() => {
                engine.handle_internal_event(ev).await;
                while let Ok(more) = int_rx.try_recv() {
                    engine.handle_internal_event(more).await;
                }
                engine.publish(true).await;
            }
            else => break,
        }
    }
}
