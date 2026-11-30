//! Headless playback and state engine behind the Tauri desktop client, running on its own Tokio runtime thread.
//!
//! 1. **Types & Handle (`types`)**: defines `BackendCmd`, `UiWindowCmd`, `DesktopSnapshot`, `BackendHandle`, and `InternalEvent`.
//! 2. **Engine Loop (`mod.rs`)**: `run_backend_loop` multiplexes commands, internal task events, and 40ms playback ticks, and publishes snapshots.
//! 3. **Playback (`playback`)**: drives transitions, stream resolution, Hi-Fi upgrades, cover enrichment, precache, and `mpv` events.
//! 4. **Library (`library`)**: handles authentication, home/artist/collection feeds, search, playlist edits, themes, and thumbnail prefetching.

mod library;
pub mod playback;
mod types;

pub use sonata_core::providers::ytmusic::{
    AlbumDetail, MoodCategoryTile, MoodChip, RichSearchResult,
};
use types::parse_connect_normalization_mode;
pub use types::{
    build_connect_snapshot, can_play_track_in_mode, filter_transfer_tracks,
    format_server_health_badge_for, format_server_speed_badge_for, BackendCmd, BackendHandle,
    DesktopSnapshot, NavTarget, ScrobbleUiStatus, UiWindowCmd,
};

use crate::integrations::mpris::{spawn_mpris, MprisUpdate};
use crate::integrations::tray::{spawn_tray, TrayHandle, TrayState};
use reqwest::Client;
use sonata_core::auth::ExtractedCookies;
use sonata_core::cache::{
    clamp_lyric_offset_ms, enforce_media_cache_limit_async, lyric_offset_storage_key,
    start_media_cache_maintenance, CacheDb,
};
use sonata_core::connect::ConnectCommand;
use sonata_core::lyrics::LyricsState;
use sonata_core::paths::CorePaths;
use sonata_core::player::{PlaybackState, PlaybackTaskSet};
use sonata_core::playlists::{
    PersonalPlaylist, PersonalPlaylistStore, PERSONAL_PLAYLIST_ID_PREFIX,
};
use sonata_core::providers::hifi::{
    FastStartMode, ResolvedMusicVideo, ResolverProfile, StreamFallbackMode, UpgradeDelivery,
};
use sonata_core::providers::local::LocalScanResult;
use sonata_core::providers::servers::{
    load_server_profiles, ServerClient, ServerHealthReport, ServerLibrary, ServerProfile,
    ServerSpeedTestReport,
};
use sonata_core::providers::ytmusic::{
    ArtistPage, HomeShelf, MusicVideoCandidate, YtAccountProfile, YtMusicClient,
};
use sonata_core::providers::{build_http_client, Playlist, Track};
use sonata_core::redaction::sensitive_text;
use sonata_core::scrobble::{ScrobbleClient, ScrobbleConfig, ScrobbleTracker};
use sonata_core::stats::{StatsDb, StatsSummary, StatsWindow};
use sonata_runtime::auth::{list_supported_browsers, BrowserOption};
use sonata_runtime::automix::AutomixService;
use sonata_runtime::config::{
    detect_eq_preset, resolve_builtin_eq_preset_bands, sanitize_audio_device,
    sanitize_crossfade_secs, sanitize_eq_bands, sanitize_playback_speed, AppConfig,
    NormalizationMode, DEFAULT_AUDIO_DEVICE, EQ_BAND_COUNT,
};
use sonata_runtime::connect::{
    ConnectHandle, ConnectServerConfig, PairedDeviceInfo, PendingPairRequest,
};
use sonata_runtime::discord::{DiscordRpcHandle, DiscordRpcStatus};
use sonata_runtime::downloads::{DownloadStore, DownloadedCollection, DownloadedTrack};
use sonata_runtime::hyprland;
use sonata_runtime::media;
use sonata_runtime::player::mpv::{audio_backend_supports_exclusive, is_bit_transparent_dsp};
use sonata_runtime::player::{
    AudioOutputDevice, AudioPipelineTelemetry, DualDeckMpvDriver, MixingState, NoopAudioDriver,
    PlaybackAudioDriver, PlaybackSession, PlaybackSessionConfig, PlaybackSessionHandle,
    PlaybackStreamSource, SessionCommand, SessionPolicy,
};
use sonata_runtime::process::LinuxStreamResolver;
use std::collections::{HashMap, HashSet};
use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};
use tokio::sync::{mpsc, watch};
use types::{ExportFingerprint, InternalEvent};

pub(super) fn linux_core_paths() -> CorePaths {
    AppConfig::default_core_paths()
}

pub(super) fn linux_resolver_profile(config: &AppConfig) -> ResolverProfile {
    ResolverProfile {
        fast_start: FastStartMode::BoundedRange,
        upgrade_delivery: UpgradeDelivery::CacheBeforeReturn,
        fallback: StreamFallbackMode::ExternalTool,
        bootstrap_timeout: Duration::from_millis(2400),
        jiosaavn_enabled: config.effective_jiosaavn_enabled(),
        cache_limit_bytes: config.cache_limit_bytes(),
    }
}

#[cfg(test)]
pub(crate) fn filter_playable_tracks_for_mode(
    tracks: Vec<Track>,
    start_index: usize,
    personal_only_mode: bool,
    downloaded_track_ids: &HashSet<String>,
) -> Result<(Vec<Track>, usize), &'static str> {
    filter_playable_tracks_for_mode_for(
        tracks,
        start_index,
        personal_only_mode,
        downloaded_track_ids,
        sonata_runtime::i18n::AppLanguage::En,
    )
}

pub(crate) fn filter_playable_tracks_for_mode_for(
    tracks: Vec<Track>,
    start_index: usize,
    personal_only_mode: bool,
    downloaded_track_ids: &HashSet<String>,
    lang: sonata_runtime::i18n::AppLanguage,
) -> Result<(Vec<Track>, usize), &'static str> {
    let s = sonata_runtime::i18n::strings(lang);
    if tracks.is_empty() {
        return Err(s.no_tracks_to_play);
    }
    if !personal_only_mode {
        return Ok((tracks.clone(), start_index.min(tracks.len() - 1)));
    }
    if let Some(clicked) = tracks.get(start_index) {
        if !can_play_track_in_mode(clicked, true, downloaded_track_ids.contains(&clicked.id)) {
            return Err(s.personal_only_streaming_disabled);
        }
    }
    let target_id = tracks.get(start_index).map(|t| t.id.clone());
    let indexed: Vec<(usize, Track)> = tracks
        .into_iter()
        .enumerate()
        .filter(|(_, t)| can_play_track_in_mode(t, true, downloaded_track_ids.contains(&t.id)))
        .collect();
    if indexed.is_empty() {
        return Err(s.personal_only_no_playable);
    }
    let remapped = indexed
        .iter()
        .position(|(orig_idx, _)| *orig_idx == start_index)
        .or_else(|| {
            target_id
                .as_deref()
                .and_then(|id| indexed.iter().position(|(_, t)| t.id == id))
        })
        .unwrap_or(0);
    let filtered = indexed.into_iter().map(|(_, t)| t).collect();
    Ok((filtered, remapped))
}

pub(crate) fn upsert_server_profile(profiles: &mut Vec<ServerProfile>, profile: ServerProfile) {
    if let Some(existing) = profiles.iter_mut().find(|p| p.id == profile.id) {
        *existing = profile;
    } else {
        profiles.push(profile);
    }
}

pub(crate) fn compute_bit_transparent_dsp(
    config: &AppConfig,
    video_mode: bool,
    playback_speed: f64,
) -> bool {
    let effective_crossfade = if video_mode || config.audio_exclusive {
        0
    } else {
        sanitize_crossfade_secs(config.crossfade_secs)
    };
    is_bit_transparent_dsp(
        config.skip_silence,
        video_mode,
        config.eq_enabled,
        &config.eq_bands_db,
        config.normalization_mode,
        playback_speed,
        effective_crossfade,
    )
}

pub(crate) fn apply_equalizer_state(
    config: &mut AppConfig,
    config_dirty: &mut bool,
    status_line: &mut String,
    lang: sonata_runtime::i18n::AppLanguage,
    enabled: bool,
    bands_db: [f32; EQ_BAND_COUNT],
    persist: bool,
) -> [f32; EQ_BAND_COUNT] {
    let sanitized = sanitize_eq_bands(bands_db);
    config.eq_enabled = enabled;
    config.eq_bands_db = sanitized;
    if persist {
        *config_dirty = true;
        let s = sonata_runtime::i18n::strings(lang);
        *status_line = if enabled {
            format!(
                "{}: {}",
                s.equalizer,
                detect_eq_preset(&sanitized).label_for(lang)
            )
        } else {
            format!("{}: {}", s.equalizer, s.disabled)
        };
    }
    sanitized
}

pub(crate) fn resolve_connect_eq_bands(
    config: &AppConfig,
    preset: Option<&str>,
    bands_db: Option<&[f32]>,
) -> [f32; EQ_BAND_COUNT] {
    if let Some(raw_preset) = preset.map(str::trim).filter(|p| !p.is_empty()) {
        if let Some(resolved) = config.resolve_eq_preset_bands(raw_preset) {
            return resolved;
        }
    }
    if let Some(raw_bands) = bands_db.filter(|b| !b.is_empty()) {
        let mut bands = [0.0_f32; EQ_BAND_COUNT];
        for (slot, val) in bands.iter_mut().zip(raw_bands.iter().copied()) {
            *slot = val;
        }
        return sanitize_eq_bands(bands);
    }
    sanitize_eq_bands(config.eq_bands_db)
}

pub(crate) fn apply_normalization_state(
    config: &mut AppConfig,
    config_dirty: &mut bool,
    status_line: &mut String,
    lang: sonata_runtime::i18n::AppLanguage,
    mode: NormalizationMode,
) {
    config.normalization_mode = mode;
    *config_dirty = true;
    let s = sonata_runtime::i18n::strings(lang);
    *status_line = format!("{}: {}", s.normalization, mode.label_for(lang));
}

pub(crate) fn save_custom_eq_preset_state(
    config: &mut AppConfig,
    status_line: &mut String,
    lang: sonata_runtime::i18n::AppLanguage,
    name: &str,
    bands_db: [f32; EQ_BAND_COUNT],
) -> bool {
    let s = sonata_runtime::i18n::strings(lang);
    match config.upsert_custom_eq_preset(name, bands_db) {
        Some(saved) => {
            *status_line = format!("{}: {}", s.eq_preset_saved, saved.name);
            true
        }
        None => {
            *status_line = s.eq_preset_invalid_name.to_string();
            false
        }
    }
}

pub(crate) fn delete_custom_eq_preset_state(
    config: &mut AppConfig,
    status_line: &mut String,
    lang: sonata_runtime::i18n::AppLanguage,
    name: &str,
) -> bool {
    let s = sonata_runtime::i18n::strings(lang);
    let trimmed = name.trim();
    if resolve_builtin_eq_preset_bands(trimmed).is_some() || trimmed.eq_ignore_ascii_case("Custom")
    {
        *status_line = s.eq_preset_delete_builtin_err.to_string();
        return false;
    }
    if config.delete_custom_eq_preset(trimmed) {
        *status_line = format!("{}: {trimmed}", s.eq_preset_deleted);
        true
    } else {
        *status_line = s.eq_preset_not_found.to_string();
        false
    }
}

pub(crate) fn set_device_auto_eq_enabled_state(
    config: &mut AppConfig,
    last_auto_eq_device: &mut Option<String>,
    status_line: &mut String,
    lang: sonata_runtime::i18n::AppLanguage,
    enabled: bool,
) {
    config.device_auto_eq_enabled = enabled;
    *last_auto_eq_device = None;
    let s = sonata_runtime::i18n::strings(lang);
    *status_line = if enabled {
        s.device_auto_eq_enabled_notice.to_string()
    } else {
        s.device_auto_eq_disabled_notice.to_string()
    };
}

pub(crate) fn set_device_eq_profile_state(
    config: &mut AppConfig,
    status_line: &mut String,
    lang: sonata_runtime::i18n::AppLanguage,
    device: &str,
    preset: Option<&str>,
) -> bool {
    let s = sonata_runtime::i18n::strings(lang);
    let trimmed_device = device.trim();
    if !config.set_device_eq_profile(trimmed_device, preset) {
        *status_line = s.device_eq_bind_failed.to_string();
        return false;
    }
    if let Some(bound_name) = config.device_eq_profiles.get(trimmed_device) {
        *status_line = format!(
            "{}: {} -> {}",
            s.device_eq_bound_notice, trimmed_device, bound_name
        );
    } else {
        *status_line = format!("{}: {}", s.device_eq_unbound_notice, trimmed_device);
    }
    true
}

pub(crate) fn resolve_and_apply_device_auto_eq(
    config: &mut AppConfig,
    last_auto_eq_device: &mut Option<String>,
    status_line: &mut String,
    lang: sonata_runtime::i18n::AppLanguage,
    active_device: &str,
) -> Option<(bool, [f32; EQ_BAND_COUNT])> {
    let device_id = sanitize_audio_device(active_device);
    if last_auto_eq_device.as_deref() == Some(device_id.as_str()) {
        return None;
    }
    *last_auto_eq_device = Some(device_id.clone());
    let (preset_name, bands_db, should_enable_eq) =
        config.resolve_auto_eq_for_device(&device_id)?;
    let sanitized = sanitize_eq_bands(bands_db);
    config.eq_enabled = should_enable_eq;
    config.eq_bands_db = sanitized;
    let s = sonata_runtime::i18n::strings(lang);
    *status_line = format!(
        "{}: {} ({})",
        s.device_auto_eq_applied, preset_name, device_id
    );
    Some((should_enable_eq, sanitized))
}

#[derive(Debug, Clone, Copy)]
pub(crate) enum LyricsOffsetAction {
    Set(i32),
    Step { current_ms: i32, delta_ms: i32 },
}

pub(crate) fn apply_lyrics_offset_update(
    cache_db: Option<&CacheDb>,
    track_id: Option<&str>,
    video_mode: bool,
    action: LyricsOffsetAction,
    status_line: &mut String,
    lang: sonata_runtime::i18n::AppLanguage,
) -> i32 {
    let Some(track_id) = track_id.map(str::trim).filter(|id| !id.is_empty()) else {
        return 0;
    };
    let next_raw = match action {
        LyricsOffsetAction::Set(offset_ms) => offset_ms,
        LyricsOffsetAction::Step {
            current_ms,
            delta_ms,
        } => current_ms.saturating_add(delta_ms),
    };
    let clamped = clamp_lyric_offset_ms(next_raw);
    if let Some(db) = cache_db {
        let key = lyric_offset_storage_key(track_id, video_mode);
        db.set_lyric_offset_ms(&key, clamped);
    }
    let s = sonata_runtime::i18n::strings(lang);
    *status_line = if clamped == 0 {
        s.lyrics_offset_reset.to_string()
    } else if clamped % 100 == 0 {
        format!(
            "{}: {:+.1}s",
            s.lyrics_offset_updated,
            clamped as f64 / 1000.0
        )
    } else {
        format!("{}: {:+}ms", s.lyrics_offset_updated, clamped)
    };
    clamped
}

pub(crate) fn validate_save_queue_as_playlist(
    queue: &[Track],
    name: &str,
    lang: sonata_runtime::i18n::AppLanguage,
) -> Result<(String, Vec<Track>), String> {
    let s = sonata_runtime::i18n::strings(lang);
    if queue.is_empty() {
        return Err(s.queue_save_empty_err.to_string());
    }
    let clean = name.trim();
    if clean.is_empty() {
        return Err(s.queue_save_name_empty_err.to_string());
    }
    Ok((clean.to_string(), queue.to_vec()))
}

pub(crate) fn format_dedup_status(
    lang: sonata_runtime::i18n::AppLanguage,
    playlist_name: &str,
    removed: usize,
) -> String {
    let s = sonata_runtime::i18n::strings(lang);
    if removed == 0 {
        s.playlist_dedup_none.to_string()
    } else {
        format!(
            "{}: {} ({removed})",
            s.playlist_dedup_removed, playlist_name
        )
    }
}

pub(crate) fn sync_personal_playlists_state(
    personal_playlists: &mut Vec<sonata_core::playlists::PersonalPlaylist>,
    open_playlist_id: Option<&str>,
    playlist_heading: &mut String,
    playlist_cover_url: &mut Option<String>,
    playlist_tracks: &mut Vec<Track>,
    loaded: Vec<sonata_core::playlists::PersonalPlaylist>,
) {
    *personal_playlists = loaded;
    if let Some(pid) = open_playlist_id {
        if pid.starts_with(PERSONAL_PLAYLIST_ID_PREFIX) {
            if let Some(pl) = personal_playlists.iter().find(|p| p.id == pid) {
                *playlist_heading = pl.name.clone();
                *playlist_cover_url = pl.tracks.iter().find_map(|t| t.thumbnail_url.clone());
                *playlist_tracks = pl.tracks.clone();
            }
        }
    }
}

pub(crate) fn default_audio_devices_for(
    lang: sonata_runtime::i18n::AppLanguage,
) -> Vec<AudioOutputDevice> {
    let s = sonata_runtime::i18n::strings(lang);
    vec![AudioOutputDevice {
        name: DEFAULT_AUDIO_DEVICE.to_string(),
        description: s.output_device_auto.to_string(),
    }]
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

pub fn spawn_backend(win_tx: mpsc::UnboundedSender<UiWindowCmd>) -> anyhow::Result<BackendHandle> {
    let mut config = AppConfig::load();
    config.eq_bands_db = sanitize_eq_bands(config.eq_bands_db);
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
    let (downloaded_tracks, downloaded_collections, downloads_total_bytes) =
        if let Some(ref store) = download_store {
            (
                store.list_tracks().unwrap_or_default(),
                store.list_collections().unwrap_or_default(),
                store.total_bytes().unwrap_or(0),
            )
        } else {
            (Vec::new(), Vec::new(), 0)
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
    let s = sonata_runtime::i18n::strings(config.language);
    let initial_status = if config.personal_only_mode {
        s.personal_only_active.to_string()
    } else {
        s.loading_ytm_home.to_string()
    };

    let initial_bit_transparent_dsp = compute_bit_transparent_dsp(
        &config,
        false,
        sanitize_playback_speed(config.playback_speed),
    );
    let initial_automix_status =
        sonata_core::automix::inspect_models_status(&paths.automix_models_dir(), false, None);

    let initial_snapshot = Arc::new(DesktopSnapshot {
        snapshot_revision: 0,
        config: config.clone(),
        active_nav: initial_nav,
        status_line: initial_status,
        available_browsers: available_browsers.clone(),
        signed_in_browser: initial_browser.clone(),
        user_profile: None,
        user_avatar_path: None,
        signing_in: false,
        sign_in_error: None,
        ytm_playlists: ytm_playlists.clone(),
        library_albums: Vec::new(),
        library_artists: Vec::new(),
        library_extras_loading: false,
        home_chips: Vec::new(),
        active_home_chip: None,
        home_shelves: Vec::new(),
        home_loading: !config.personal_only_mode,
        home_error: None,
        explore_shelves: Vec::new(),
        mood_tiles: Vec::new(),
        explore_loading: false,
        mood_page_title: String::new(),
        mood_page_shelves: Vec::new(),
        mood_page_loading: false,
        shelf_detail: None,
        radio_shelves: Vec::new(),
        radio_loading: !config.personal_only_mode,
        history_tracks: Vec::new(),
        history_loading: false,
        last_played_tracks: Vec::new(),
        recent_searches: Vec::new(),
        search_suggestions: Vec::new(),
        search_query: String::new(),
        search_results: Vec::new(),
        search_rich: RichSearchResult::default(),
        search_loading: false,
        playlist_id: None,
        playlist_heading: String::new(),
        playlist_subtitle: String::new(),
        playlist_cover_url: None,
        playlist_editable: false,
        playlist_tracks: Vec::new(),
        playlist_loading: false,
        album_detail: None,
        album_loading: false,
        album_error: None,
        artist_page: None,
        artist_banner_url: None,
        artist_loading: false,
        artist_error: None,
        liked_track_ids: HashSet::new(),
        queue: Vec::new(),
        current_index: None,
        paused: true,
        muted: false,
        position_secs: 0.0,
        duration_secs: 0.0,
        volume: config.volume,
        shuffle: config.shuffle,
        repeat: config.repeat_mode,
        autoplay: config.autoplay,
        stream_badge: s.idle.to_string(),
        upgrading_quality: false,
        loading_track: false,
        playback_speed: config.playback_speed,
        skip_silence: config.skip_silence,
        bit_transparent_dsp: initial_bit_transparent_dsp,
        audio_devices: default_audio_devices_for(config.language),
        audio_pipeline: initial_audio_pipeline(&config),
        sleep_timer_remaining_secs: None,
        video_mode: false,
        video_loading: false,
        music_video_candidate: None,
        available_video_qualities: Vec::new(),
        lyrics: LyricsState::Idle,
        lyrics_offset_ms: 0,
        translated_lyrics: None,
        romanized_lyrics: None,
        art_path: None,
        motion_cover_path: None,
        ambient_rgb: (110, 90, 170),
        spotify_notice: None,
        update_info: None,
        checking_updates: false,
        downloaded_tracks: downloaded_tracks.clone(),
        downloaded_collections: downloaded_collections.clone(),
        downloaded_track_ids: downloaded_track_ids.clone(),
        downloading_track_ids: HashSet::new(),
        downloads_total_bytes,
        discord_status: initial_discord_status,
        server_profiles: server_profiles.clone(),
        server_statuses: HashMap::new(),
        server_health: HashMap::new(),
        server_speed_tests: HashMap::new(),
        server_speed_testing: HashSet::new(),
        active_server_id: active_server_id.clone(),
        server_libraries: Vec::new(),
        server_artists: Vec::new(),
        server_albums: Vec::new(),
        server_playlists: Vec::new(),
        server_tracks: Vec::new(),
        server_current_folder: None,
        server_loading: false,
        server_test_result: None,
        local_scan: LocalScanResult::default(),
        local_scanning: config.local_music_enabled,
        personal_playlists: personal_playlists.clone(),
        scrobble_status: initial_scrobble_status,
        stats_window: StatsWindow::Week,
        stats_summary: StatsSummary::default(),
        stats_loading: true,
        connect_running: false,
        connect_http_port: None,
        connect_pin: None,
        connect_paired_devices: Vec::new(),
        connect_pending_pair: None,
        connect_error: None,
        automix_models_ready: initial_automix_status.ready,
        automix_models_downloading: false,
        automix_models_total_bytes: initial_automix_status.total_bytes,
        automix_models_error: initial_automix_status.last_error,
        mixing_state: None,
    });

    let (cmd_tx, cmd_rx) = mpsc::unbounded_channel();
    let (snap_tx, snap_rx) = watch::channel(initial_snapshot.clone());
    let (progress_tx, progress_rx) = watch::channel((0.0_f64, 0.0_f64));
    let mpris_tx = spawn_mpris(cmd_tx.clone(), win_tx.clone());
    let _ = mpris_tx.send(MprisUpdate::Sync(initial_snapshot));

    let cmd_tx_thread = cmd_tx.clone();
    let win_tx_thread = win_tx.clone();
    std::thread::Builder::new()
        .name("sonata-backend".into())
        .spawn(move || {
            let Ok(rt) = tokio::runtime::Builder::new_multi_thread()
                .worker_threads(2)
                .max_blocking_threads(4)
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
            ));
        })?;

    Ok(BackendHandle {
        cmd_tx,
        snap_rx,
        progress_rx,
    })
}

struct BackendEngine {
    pub(super) config: AppConfig,
    pub(super) paths: CorePaths,
    pub(super) cache_limit_bytes: Arc<AtomicU64>,
    pub(super) http: Client,
    pub(super) cookies: ExtractedCookies,
    pub(super) ytm: YtMusicClient,
    pub(super) ytm_language: sonata_runtime::i18n::AppLanguage,
    pub(super) resolver: LinuxStreamResolver,
    pub(super) cache_db: Option<CacheDb>,
    pub(super) session: PlaybackSessionHandle,
    pub(super) int_tx: mpsc::UnboundedSender<InternalEvent>,
    pub(super) snap_tx: watch::Sender<Arc<DesktopSnapshot>>,
    pub(super) snapshot_revision: u64,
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
    pub(super) user_profile: Option<YtAccountProfile>,
    pub(super) user_avatar_path: Option<PathBuf>,
    pub(super) signing_in: bool,
    pub(super) sign_in_error: Option<String>,
    pub(super) auth_req_id: u64,
    pub(super) ytm_playlists: Vec<Playlist>,
    pub(super) library_albums: Vec<sonata_core::providers::ytmusic::HomeCard>,
    pub(super) library_artists: Vec<sonata_core::providers::ytmusic::HomeCard>,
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
    pub(super) lyrics_offset_ms: i32,
    pub(super) art_path: Option<PathBuf>,
    pub(super) motion_cover_path: Option<PathBuf>,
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
    pub(super) downloaded_track_ids: HashSet<String>,
    pub(super) downloading_track_ids: HashSet<String>,
    pub(super) downloads_total_bytes: u64,
    pub(super) server_client: ServerClient,
    pub(super) server_profiles: Vec<ServerProfile>,
    pub(super) server_statuses: HashMap<String, String>,
    pub(super) server_health: HashMap<String, ServerHealthReport>,
    pub(super) server_speed_tests: HashMap<String, ServerSpeedTestReport>,
    pub(super) server_speed_testing: HashSet<String>,
    pub(super) active_server_id: Option<String>,
    pub(super) server_libraries: Vec<ServerLibrary>,
    pub(super) server_artists: Vec<sonata_core::providers::ytmusic::HomeCard>,
    pub(super) server_albums: Vec<sonata_core::providers::ytmusic::HomeCard>,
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
    pub(super) connect_cmd_rx: Option<mpsc::Receiver<ConnectCommand>>,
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
    #[cfg(test)]
    pub(super) suppress_config_save: bool,
}

pub(super) struct ActiveListenSession {
    pub(super) play_seq: u64,
    pub(super) track: Track,
    pub(super) started_at_unix: u64,
    pub(super) accumulated_secs: f64,
    pub(super) last_tick: Option<Instant>,
    pub(super) stats_recorded: bool,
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
    downloaded_track_ids: HashSet<String>,
    downloads_total_bytes: u64,
    server_profiles: Vec<ServerProfile>,
    personal_playlists: Vec<PersonalPlaylist>,
    active_server_id: Option<String>,
    cmd_tx: mpsc::UnboundedSender<BackendCmd>,
    mut cmd_rx: mpsc::UnboundedReceiver<BackendCmd>,
    snap_tx: watch::Sender<Arc<DesktopSnapshot>>,
    progress_tx: watch::Sender<(f64, f64)>,
    mpris_tx: mpsc::UnboundedSender<MprisUpdate>,
    win_tx: mpsc::UnboundedSender<UiWindowCmd>,
) {
    // Cache maintenance uses Tokio tasks, so start it inside the backend runtime.
    let paths = linux_core_paths();
    let cache_limit_bytes = Arc::new(AtomicU64::new(config.cache_limit_bytes()));
    start_media_cache_maintenance(paths.clone(), Arc::clone(&cache_limit_bytes));
    let init_paths = paths.clone();
    let init_limit = config.cache_limit_bytes();
    tokio::spawn(async move {
        enforce_media_cache_limit_async(init_paths, init_limit).await;
    });

    let http = build_http_client();
    let cookies = ExtractedCookies::default();
    let initial_lang = if crate::settings::DesktopSettings::config_path().exists() {
        crate::settings::DesktopSettings::load().language
    } else {
        config.language
    };
    config.language = initial_lang;
    config.eq_bands_db = sanitize_eq_bands(config.eq_bands_db);
    config.audio_device = sanitize_audio_device(&config.audio_device);
    let ytm = YtMusicClient::new(http.clone(), cookies.clone()).with_language(initial_lang.code());
    let mut resolver = LinuxStreamResolver::with_profile(
        http.clone(),
        ytm.clone(),
        cookies.clone(),
        cache_db.clone(),
        paths.clone(),
        linux_resolver_profile(&config),
    );
    if let Some(ref store) = download_store {
        resolver = resolver.with_downloads_store(store.clone());
    }
    let discord_rpc = DiscordRpcHandle::spawn(playback::discord_config_from(&config));
    let mut discord_status_rx = discord_rpc.subscribe_status();
    let server_client = ServerClient::new(http.clone());
    let warm_resolver = resolver.clone();
    tokio::spawn(async move {
        warm_resolver.warm().await;
    });

    let (mpv_tx, mpv_rx) = mpsc::channel(64);
    let init_strings = sonata_runtime::i18n::strings(initial_lang);
    let (driver, initial_status): (Arc<dyn PlaybackAudioDriver>, String) =
        match DualDeckMpvDriver::spawn_desktop(config.volume, mpv_tx).await {
            Ok(ctrl) => (Arc::new(ctrl), init_strings.loading_ytm.to_string()),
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
    let initial_liked_ids: HashSet<String> = cache_db
        .as_ref()
        .and_then(|db| db.get_playlist("YTM:VLLM"))
        .map(|(_, tracks, _)| tracks.into_iter().map(|t| t.id).collect())
        .unwrap_or_default();

    let initial_speed = sonata_runtime::config::sanitize_playback_speed(config.playback_speed);
    let initial_skip_silence = config.skip_silence;
    let initial_bit_transparent_dsp = compute_bit_transparent_dsp(&config, false, initial_speed);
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
    let scrobble_config = ScrobbleConfig::load_from_paths(&paths).unwrap_or_default();
    let scrobble_client = ScrobbleClient::new();

    let personal_only_startup = config.personal_only_mode;
    let initial_nav_loop = if personal_only_startup {
        NavTarget::Library
    } else {
        NavTarget::Home
    };
    let initial_audio_devices = default_audio_devices_for(initial_lang);
    let initial_audio_pipeline = initial_audio_pipeline(&config);
    let mut engine = BackendEngine {
        config,
        paths,
        cache_limit_bytes,
        http,
        cookies,
        ytm,
        ytm_language: initial_lang,
        resolver,
        cache_db,
        session,
        int_tx,
        snap_tx,
        snapshot_revision: 0,
        progress_tx,
        mpris_tx,
        win_tx,
        tray_handle,
        last_tray_state: TrayState::default(),
        window_visible: true,
        ui_compact: false,
        deferred_media_play_seq: None,
        hyprland_window: None,
        active_queue_playlist_id: None,
        prefetched_autoplay_seed: None,
        prefetched_autoplay_tracks: Vec::new(),
        active_nav: initial_nav_loop,
        status_line: initial_status,
        available_browsers,
        signed_in_browser: initial_browser.clone(),
        user_profile: None,
        user_avatar_path: None,
        signing_in: false,
        sign_in_error: None,
        auth_req_id: 0,
        ytm_playlists,
        library_albums: Vec::new(),
        library_artists: Vec::new(),
        library_extras_loading: false,
        home_chips: Vec::new(),
        active_home_chip: None,
        home_shelves: Vec::new(),
        home_loading: !personal_only_startup,
        home_error: None,
        explore_shelves: Vec::new(),
        mood_tiles: Vec::new(),
        explore_loading: false,
        mood_page_title: String::new(),
        mood_page_shelves: Vec::new(),
        mood_page_loading: false,
        shelf_detail: None,
        radio_shelves: Vec::new(),
        radio_loading: !personal_only_startup,
        history_tracks: Vec::new(),
        history_loading: false,
        last_played_tracks: Vec::new(),
        recent_searches: Vec::new(),
        search_suggestions: Vec::new(),
        search_query: String::new(),
        search_results: Vec::new(),
        search_rich: RichSearchResult::default(),
        search_loading: false,
        playlist_id: None,
        playlist_heading: String::new(),
        playlist_subtitle: String::new(),
        playlist_cover_url: None,
        playlist_editable: false,
        playlist_tracks: Vec::new(),
        playlist_loading: false,
        album_detail: None,
        album_loading: false,
        album_error: None,
        artist_page: None,
        artist_banner_url: None,
        artist_loading: false,
        artist_error: None,
        liked_track_ids: initial_liked_ids,
        playback,
        muted: false,
        lyrics: LyricsState::Idle,
        lyrics_offset_ms: 0,
        art_path: None,
        motion_cover_path: None,
        ambient_rgb: (110, 90, 170),
        spotify_notice: None,
        update_info: None,
        checking_updates: false,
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
        media_tasks: PlaybackTaskSet::default(),
        upgrading_quality: false,
        cover_started_play_seq: None,
        config_dirty: false,
        last_exported_state: None,
        last_lyrics_export_key: None,
        playback_speed: initial_speed,
        skip_silence: initial_skip_silence,
        bit_transparent_dsp: initial_bit_transparent_dsp,
        audio_devices: initial_audio_devices,
        audio_pipeline: initial_audio_pipeline,
        mixing_state: None,
        last_auto_eq_device: None,
        sleep_timer_deadline: None,
        video_mode: false,
        video_loading: false,
        music_video_candidate: None,
        resolved_music_video: None,
        audio_stream_badge_backup: None,
        translated_lyrics: None,
        romanized_lyrics: None,
        discord_rpc,
        download_store,
        downloaded_tracks,
        downloaded_collections,
        downloaded_track_ids,
        downloading_track_ids: HashSet::new(),
        downloads_total_bytes,
        server_client,
        server_profiles,
        server_statuses: HashMap::new(),
        server_health: HashMap::new(),
        server_speed_tests: HashMap::new(),
        server_speed_testing: HashSet::new(),
        active_server_id: active_server_id.clone(),
        server_libraries: Vec::new(),
        server_artists: Vec::new(),
        server_albums: Vec::new(),
        server_playlists: Vec::new(),
        server_tracks: Vec::new(),
        server_current_folder: None,
        server_loading: false,
        server_req_id: 0,
        server_test_result: None,
        local_scan: LocalScanResult::default(),
        local_scanning: false,
        local_scan_req_id: 0,
        personal_playlists,
        scrobble_config,
        scrobble_client,
        scrobble_tracker: None,
        scrobble_last_error: None,
        active_listen_session: None,
        stats_db: None,
        stats_window: StatsWindow::Week,
        stats_summary: StatsSummary::default(),
        stats_loading: true,
        connect_handle: None,
        connect_cmd_rx: None,
        connect_pair_rx: None,
        connect_pin: None,
        connect_http_port: None,
        connect_paired_devices: Vec::new(),
        connect_pending_pair: None,
        connect_error: None,
        pending_connect_seek: None,
        automix_service,
        automix_downloading: false,
        automix_error: None,
        #[cfg(test)]
        suppress_config_save: false,
    };

    engine.spawn_open_stats_db();
    engine.sync_connect_server().await;

    if let Some(sid) = active_server_id {
        engine.load_server_browse(sid, None, None);
    }
    engine.probe_all_server_health();
    if engine.config.local_music_enabled {
        engine.scan_local_music();
    }

    if !engine.config.personal_only_mode {
        if let Some(browser_id) = initial_browser {
            engine.start_sign_in(browser_id);
        } else {
            engine.load_home_feed();
            engine.load_explore();
            engine.load_radio_mixes();
        }
    } else {
        let s = sonata_runtime::i18n::strings(engine.ytm_language);
        engine.status_line = s.personal_only_active.to_string();
    }
    engine.spawn_update_check();
    engine.sync_hyprland_opacity(None);
    engine.publish(true).await;

    let mut smooth_tick = tokio::time::interval(Duration::from_millis(250));
    smooth_tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
    let mut listen_tick = tokio::time::interval(Duration::from_secs(1));
    listen_tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
    let mut sleep_tick = tokio::time::interval(Duration::from_secs(1));
    sleep_tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);

    loop {
        let active_play = !engine.playback.paused
            && !engine.playback.loading_track
            && engine.playback.current_track().is_some();

        tokio::select! {
            _ = smooth_tick.tick(), if active_play && engine.window_visible && !engine.ui_compact => {
                if engine.tick_playback() {
                    let _ = engine
                        .progress_tx
                        .send((engine.playback.position_secs, engine.playback.duration_secs));
                    engine.export_now_playing();
                    engine.sync_discord_rpc();
                }
            }
            _ = listen_tick.tick(), if active_play => {
                engine.advance_listen_tracking();
                engine.export_now_playing();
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
                if engine.remaining_sleep_secs().is_none() {
                    engine.sleep_timer_deadline = None;
                }
                engine.publish(false).await;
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

async fn recv_connect_cmd(
    rx: &mut Option<mpsc::Receiver<ConnectCommand>>,
) -> Option<ConnectCommand> {
    match rx {
        Some(receiver) => receiver.recv().await,
        None => std::future::pending().await,
    }
}

async fn recv_connect_pair_change(
    rx: &mut Option<watch::Receiver<Vec<PendingPairRequest>>>,
) -> Result<(), watch::error::RecvError> {
    match rx {
        Some(receiver) => receiver.changed().await,
        None => std::future::pending().await,
    }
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

    pub(super) fn put_library_async(&self, source: &'static str, playlists: Vec<Playlist>) {
        if let Some(db) = self.cache_db.clone() {
            tokio::task::spawn_blocking(move || {
                db.put_library(source, &playlists);
            });
        }
    }

    pub(super) fn refresh_bit_transparent_dsp(&mut self) {
        self.bit_transparent_dsp =
            compute_bit_transparent_dsp(&self.config, self.video_mode, self.playback_speed);
    }

    async fn update_lyrics_offset(&mut self, action: LyricsOffsetAction) {
        let Some(track_id) = self
            .playback
            .current_track()
            .map(|t| t.id.clone())
            .filter(|id| !id.trim().is_empty())
        else {
            self.lyrics_offset_ms = 0;
            return;
        };
        let video_mode = self.video_mode;
        let lang = self.config.language;
        let cache_db = self.cache_db.clone();
        let res = tokio::task::spawn_blocking(move || {
            let mut next_status = String::new();
            let clamped = apply_lyrics_offset_update(
                cache_db.as_ref(),
                Some(&track_id),
                video_mode,
                action,
                &mut next_status,
                lang,
            );
            (clamped, next_status)
        })
        .await;
        if let Ok((clamped, next_status)) = res {
            self.lyrics_offset_ms = clamped;
            self.status_line = next_status;
            self.last_lyrics_export_key = None;
            self.export_now_playing();
        }
    }

    pub(super) fn effective_active_audio_device(&self) -> String {
        let pipeline_dev = self.audio_pipeline.active_device.trim();
        if !pipeline_dev.is_empty() {
            sanitize_audio_device(pipeline_dev)
        } else {
            sanitize_audio_device(&self.config.audio_device)
        }
    }

    pub(super) async fn maybe_apply_auto_eq_for_device(&mut self, active_device: &str) -> bool {
        let lang = self.config.language;
        if let Some((enabled, bands_db)) = resolve_and_apply_device_auto_eq(
            &mut self.config,
            &mut self.last_auto_eq_device,
            &mut self.status_line,
            lang,
            active_device,
        ) {
            self.save_config_async();
            self.refresh_bit_transparent_dsp();
            let _ = self
                .session
                .send(SessionCommand::SetEqualizer { enabled, bands_db })
                .await;
            true
        } else {
            false
        }
    }

    async fn apply_equalizer_command(
        &mut self,
        enabled: bool,
        bands_db: [f32; EQ_BAND_COUNT],
        persist: bool,
    ) {
        let sanitized = apply_equalizer_state(
            &mut self.config,
            &mut self.config_dirty,
            &mut self.status_line,
            self.ytm_language,
            enabled,
            bands_db,
            persist,
        );
        self.refresh_bit_transparent_dsp();
        let _ = self
            .session
            .send(SessionCommand::SetEqualizer {
                enabled,
                bands_db: sanitized,
            })
            .await;
    }

    async fn apply_normalization_command(&mut self, mode: NormalizationMode) {
        apply_normalization_state(
            &mut self.config,
            &mut self.config_dirty,
            &mut self.status_line,
            self.ytm_language,
            mode,
        );
        self.refresh_bit_transparent_dsp();
        let _ = self
            .session
            .send(SessionCommand::SetNormalizationMode(mode))
            .await;
    }

    async fn apply_audio_device_command(&mut self, device: &str) {
        let sanitized = sanitize_audio_device(device);
        self.config.audio_device = sanitized.clone();
        self.audio_pipeline.configured_device = sanitized.clone();
        self.audio_pipeline.exclusive_supported =
            audio_backend_supports_exclusive(&sanitized, self.audio_pipeline.current_ao.as_deref());
        self.save_config_async();
        let _ = self
            .session
            .send(SessionCommand::SetAudioDevice(sanitized.clone()))
            .await;
        let s = sonata_runtime::i18n::strings(self.config.language);
        let label = if sanitized == DEFAULT_AUDIO_DEVICE {
            s.output_device_auto
        } else {
            self.audio_devices
                .iter()
                .find(|d| d.name == sanitized)
                .map(|d| d.description.as_str())
                .unwrap_or(sanitized.as_str())
        };
        self.status_line = format!("{}: {}", s.output_device, label);
        self.maybe_apply_auto_eq_for_device(&sanitized).await;
    }

    async fn apply_audio_exclusive_command(&mut self, enabled: bool) {
        self.config.audio_exclusive = enabled;
        self.audio_pipeline.audio_exclusive = enabled;
        self.save_config_async();
        let _ = self
            .session
            .send(SessionCommand::SetAudioExclusive(enabled))
            .await;
        let s = sonata_runtime::i18n::strings(self.config.language);
        self.status_line = format!(
            "{}: {}",
            s.exclusive_mode,
            if enabled { s.enabled } else { s.disabled }
        );
    }

    fn session_policy(&self) -> SessionPolicy {
        SessionPolicy {
            hifi_substitution: self.config.hifi_substitution,
            jiosaavn_enabled: self.config.effective_jiosaavn_enabled(),
            cache_enabled: self.config.cache_limit_gb > 0,
        }
    }

    async fn handle_command(&mut self, cmd: BackendCmd) {
        match cmd {
            BackendCmd::Navigate(target) => {
                self.active_nav = target.clone();
                match target {
                    NavTarget::Home
                        if !self.config.personal_only_mode
                            && self.home_shelves.is_empty()
                            && !self.home_loading =>
                    {
                        self.load_home_feed();
                    }
                    NavTarget::Explore
                        if !self.config.personal_only_mode
                            && self.explore_shelves.is_empty()
                            && !self.explore_loading =>
                    {
                        self.load_explore();
                    }
                    NavTarget::Library => {
                        self.refresh_downloads();
                        if !self.config.personal_only_mode
                            && self.library_albums.is_empty()
                            && !self.library_extras_loading
                        {
                            self.load_library_extras();
                        }
                        if self.config.local_music_enabled
                            && self.local_scan.tracks.is_empty()
                            && !self.local_scanning
                        {
                            self.scan_local_music();
                        }
                        if self.active_server_id.is_some()
                            && self.server_libraries.is_empty()
                            && self.server_playlists.is_empty()
                            && self.server_albums.is_empty()
                            && !self.server_loading
                        {
                            if let Some(sid) = self.active_server_id.clone() {
                                self.load_server_browse(sid, None, None);
                            }
                        }
                    }
                    NavTarget::History
                        if !self.config.personal_only_mode && self.history_tracks.is_empty() =>
                    {
                        self.load_listening_history();
                    }
                    NavTarget::Stats => {
                        self.refresh_listening_stats(self.stats_window);
                    }
                    NavTarget::Radio
                        if !self.config.personal_only_mode
                            && self.radio_shelves.is_empty()
                            && !self.radio_loading =>
                    {
                        self.load_radio_mixes();
                    }
                    NavTarget::Playlist(pl_id) => {
                        if pl_id.starts_with(PERSONAL_PLAYLIST_ID_PREFIX) {
                            if let Some(pl) = self
                                .personal_playlists
                                .iter()
                                .find(|p| p.id == pl_id)
                                .cloned()
                            {
                                let s = sonata_runtime::i18n::strings(self.ytm_language);
                                let thumb = pl.tracks.iter().find_map(|t| t.thumbnail_url.clone());
                                self.open_collection(
                                    pl.id,
                                    pl.name,
                                    s.personal_playlists.to_string(),
                                    thumb,
                                    true,
                                    false,
                                );
                            }
                        } else if let Some(pl) =
                            self.ytm_playlists.iter().find(|p| p.id == pl_id).cloned()
                        {
                            let s = sonata_runtime::i18n::strings(self.ytm_language);
                            let subtitle = if pl.id == "VLLM" {
                                s.ytm_liked_subtitle.to_string()
                            } else {
                                s.ytm_playlist_subtitle.to_string()
                            };
                            self.open_collection(
                                pl.id,
                                pl.name,
                                subtitle,
                                pl.thumbnail_url,
                                true,
                                false,
                            );
                        }
                    }
                    NavTarget::Artist(id) => {
                        if let Some(name) = id.strip_prefix("name:") {
                            self.open_artist_by_name(name.to_string());
                        } else {
                            self.open_artist(id);
                        }
                    }
                    NavTarget::Album(id) => {
                        self.open_album(Some(id), String::new(), String::new(), None);
                    }
                    NavTarget::MoodCategory {
                        title,
                        browse_id,
                        params,
                    } => {
                        self.open_mood_category(title, browse_id, params);
                    }
                    _ => {}
                }
            }
            BackendCmd::OpenCollection {
                id,
                title,
                subtitle,
                thumbnail_url,
                editable,
            } => {
                self.open_collection(id, title, subtitle, thumbnail_url, editable, false);
            }
            BackendCmd::OpenArtist(id) => self.open_artist(id),
            BackendCmd::OpenArtistByName(name) => self.open_artist_by_name(name),
            BackendCmd::OpenAlbum {
                album_id,
                title,
                artist,
                thumbnail_url,
            } => self.open_album(album_id, title, artist, thumbnail_url),
            BackendCmd::OpenMoodCategory {
                title,
                browse_id,
                params,
            } => self.open_mood_category(title, browse_id, params),
            BackendCmd::OpenMoodByTitle(title) => self.open_mood_by_title(title),
            BackendCmd::OpenShelfDetail(shelf) => {
                self.active_nav = NavTarget::ShelfDetail {
                    title: shelf.title.clone(),
                };
                self.shelf_detail = Some(shelf);
            }
            BackendCmd::SelectHomeChip(chip) => {
                self.load_home_with_chip(chip);
            }
            BackendCmd::RefreshActivePlaylist => {
                if let Some(id) = self.playlist_id.clone() {
                    let heading = self.playlist_heading.clone();
                    let subtitle = self.playlist_subtitle.clone();
                    let cover = self.playlist_cover_url.clone();
                    let editable = self.playlist_editable;
                    self.open_collection(id, heading, subtitle, cover, editable, true);
                }
            }
            BackendCmd::RefreshHome => {
                self.load_home_with_chip(self.active_home_chip.clone());
                self.load_listening_history();
            }
            BackendCmd::RefreshExplore => {
                self.load_explore();
            }
            BackendCmd::RefreshRadio => {
                self.load_radio_mixes();
            }
            BackendCmd::RefreshLibrary => {
                self.refresh_account();
                self.load_library_extras();
                self.refresh_downloads();
                if let Some(sid) = self.active_server_id.clone() {
                    self.load_server_browse(sid, None, self.server_current_folder.clone());
                }
            }
            BackendCmd::RefreshHistory => {
                self.load_listening_history();
            }
            BackendCmd::StartTrackRadio(track) => {
                self.start_track_radio(track);
            }
            BackendCmd::StartQuickRadio => {
                self.start_quick_radio();
            }
            BackendCmd::RefreshAccount => {
                self.refresh_account();
            }
            BackendCmd::SignInWithBrowser(browser_id) => {
                self.start_sign_in(browser_id);
            }
            BackendCmd::ClearSignInError => {
                self.sign_in_error = None;
            }
            BackendCmd::SignOut => {
                self.sign_out().await;
            }
            BackendCmd::FetchSearchSuggestions(q) => {
                self.fetch_search_suggestions(&q);
            }
            BackendCmd::Search(q) => {
                self.execute_search(&q);
            }
            BackendCmd::PlayTracks {
                tracks,
                start_index,
                shuffle,
            } => {
                if tracks.is_empty() {
                    return;
                }
                let (tracks, remapped_start) = match filter_playable_tracks_for_mode_for(
                    tracks,
                    start_index,
                    self.config.personal_only_mode,
                    &self.downloaded_track_ids,
                    self.ytm_language,
                ) {
                    Ok(res) => res,
                    Err(msg) => {
                        self.status_line = msg.to_string();
                        return;
                    }
                };
                self.active_queue_playlist_id = match self.active_nav {
                    NavTarget::Playlist(ref pid) => Some(pid.clone()),
                    NavTarget::Album(ref aid) => Some(aid.clone()),
                    _ => None,
                };
                let idx = if shuffle {
                    self.playback.shuffle = true;
                    self.config.shuffle = true;
                    self.save_config_async();
                    let _ = self.session.send(SessionCommand::SetShuffle(true)).await;
                    let nanos = std::time::SystemTime::now()
                        .duration_since(std::time::UNIX_EPOCH)
                        .map(|d| d.subsec_nanos() as usize)
                        .unwrap_or(0);
                    nanos % tracks.len()
                } else {
                    remapped_start.min(tracks.len() - 1)
                };
                let _ = self
                    .session
                    .send(SessionCommand::PlayQueue {
                        tracks,
                        start_index: idx,
                        push_history: false,
                    })
                    .await;
            }
            BackendCmd::PlayQueueIndex(idx) => {
                if self.config.personal_only_mode {
                    if let Some(tr) = self.playback.queue.get(idx) {
                        if !can_play_track_in_mode(
                            tr,
                            true,
                            self.downloaded_track_ids.contains(&tr.id),
                        ) {
                            let s = sonata_runtime::i18n::strings(self.ytm_language);
                            self.status_line = s.personal_only_streaming_disabled.to_string();
                            return;
                        }
                    }
                }
                let _ = self
                    .session
                    .send(SessionCommand::PlayIndex {
                        index: idx,
                        push_history: true,
                    })
                    .await;
            }
            BackendCmd::PlayTrackNext(track) => {
                if !can_play_track_in_mode(
                    &track,
                    self.config.personal_only_mode,
                    self.downloaded_track_ids.contains(&track.id),
                ) {
                    let s = sonata_runtime::i18n::strings(self.ytm_language);
                    self.status_line = s.personal_only_streaming_disabled.to_string();
                    return;
                }
                let _ = self
                    .session
                    .send(SessionCommand::PlayTrackNext(track))
                    .await;
            }
            BackendCmd::AddTrackToQueue(track) => {
                if !can_play_track_in_mode(
                    &track,
                    self.config.personal_only_mode,
                    self.downloaded_track_ids.contains(&track.id),
                ) {
                    let s = sonata_runtime::i18n::strings(self.ytm_language);
                    self.status_line = s.personal_only_streaming_disabled.to_string();
                    return;
                }
                let _ = self
                    .session
                    .send(SessionCommand::AddTrackToQueue(track))
                    .await;
            }
            BackendCmd::RemoveFromQueue(idx) => {
                let _ = self
                    .session
                    .send(SessionCommand::RemoveFromQueue(idx))
                    .await;
            }
            BackendCmd::MoveQueueItem { from, to } => {
                let _ = self
                    .session
                    .send(SessionCommand::MoveQueueItem { from, to })
                    .await;
            }
            BackendCmd::ClearQueue => {
                let _ = self.session.send(SessionCommand::ClearQueue).await;
            }
            BackendCmd::ShuffleQueue => {
                let _ = self.session.send(SessionCommand::ShuffleQueue).await;
            }
            BackendCmd::TogglePause => {
                let _ = self.session.send(SessionCommand::TogglePause).await;
            }
            BackendCmd::SetPaused(paused) => {
                let _ = self.session.send(SessionCommand::SetPaused(paused)).await;
            }
            BackendCmd::Stop => {
                let _ = self.session.send(SessionCommand::Stop).await;
            }
            BackendCmd::NextTrack => {
                let _ = self.session.send(SessionCommand::Next).await;
            }
            BackendCmd::PrevTrack => {
                let _ = self
                    .session
                    .send(SessionCommand::Previous {
                        restart_if_after_secs: Some(4.0),
                    })
                    .await;
            }
            BackendCmd::SeekAbsolute(secs) => {
                let _ = self.session.send(SessionCommand::SeekAbsolute(secs)).await;
            }
            BackendCmd::SeekRelative(delta) => {
                let _ = self.session.send(SessionCommand::SeekRelative(delta)).await;
            }
            BackendCmd::SetVolume(vol) => {
                let clamped = vol.min(100);
                self.muted = false;
                self.playback.volume = clamped;
                self.config.volume = clamped;
                self.config_dirty = true;
                let _ = self.session.send(SessionCommand::SetVolume(clamped)).await;
            }
            BackendCmd::ToggleMute => {
                self.muted = !self.muted;
                let _ = self
                    .session
                    .send(SessionCommand::SetMuted(self.muted))
                    .await;
                let s = sonata_runtime::i18n::strings(self.ytm_language);
                self.status_line = if self.muted {
                    s.audio_muted.to_string()
                } else {
                    format!("{}: {}%", s.volume_label, self.config.volume)
                };
            }
            BackendCmd::ToggleShuffle => {
                self.playback.shuffle = !self.playback.shuffle;
                self.config.shuffle = self.playback.shuffle;
                self.save_config_async();
                let _ = self
                    .session
                    .send(SessionCommand::SetShuffle(self.playback.shuffle))
                    .await;
                let s = sonata_runtime::i18n::strings(self.ytm_language);
                self.status_line = format!(
                    "{}: {}",
                    s.shuffle,
                    if self.playback.shuffle {
                        s.on_label
                    } else {
                        s.off
                    }
                );
            }
            BackendCmd::SetShuffle(on) => {
                self.playback.shuffle = on;
                self.config.shuffle = on;
                self.save_config_async();
                let _ = self.session.send(SessionCommand::SetShuffle(on)).await;
            }
            BackendCmd::CycleRepeat => {
                let next = self.playback.repeat.next();
                self.playback.repeat = next;
                self.config.repeat_mode = next;
                self.save_config_async();
                let _ = self.session.send(SessionCommand::SetRepeat(next)).await;
                let s = sonata_runtime::i18n::strings(self.ytm_language);
                self.status_line = format!(
                    "{}: {}",
                    s.repeat,
                    sonata_runtime::i18n::repeat_mode_label(self.ytm_language, next)
                );
            }
            BackendCmd::SetRepeat(mode) => {
                self.playback.repeat = mode;
                self.config.repeat_mode = mode;
                self.save_config_async();
                let _ = self.session.send(SessionCommand::SetRepeat(mode)).await;
            }
            BackendCmd::ToggleAutoplay => {
                self.config.autoplay = !self.config.autoplay;
                self.save_config_async();
                let s = sonata_runtime::i18n::strings(self.ytm_language);
                self.status_line = if self.config.autoplay {
                    s.autoplay_on.to_string()
                } else {
                    s.autoplay_off.to_string()
                };
            }
            BackendCmd::ToggleHiFi => {
                self.config.hifi_substitution = !self.config.hifi_substitution;
                self.save_config_async();
                let _ = self
                    .session
                    .send(SessionCommand::UpdatePolicy {
                        policy: self.session_policy(),
                        trigger_upgrade: self.config.hifi_substitution,
                    })
                    .await;
                let s = sonata_runtime::i18n::strings(self.ytm_language);
                self.status_line = format!(
                    "{}: {}",
                    s.hifi_upgrade,
                    if self.config.hifi_substitution {
                        s.enabled
                    } else {
                        s.disabled
                    }
                );
            }
            BackendCmd::ToggleJioSaavn => {
                self.config.jiosaavn_enabled = !self.config.jiosaavn_enabled;
                let effective = self.config.effective_jiosaavn_enabled();
                self.resolver
                    .update_profile(|profile| profile.jiosaavn_enabled = effective);
                self.save_config_async();
                let _ = self
                    .session
                    .send(SessionCommand::UpdatePolicy {
                        policy: self.session_policy(),
                        trigger_upgrade: effective,
                    })
                    .await;
                let s = sonata_runtime::i18n::strings(self.ytm_language);
                self.status_line = format!(
                    "{}: {}",
                    s.jiosaavn_module,
                    if self.config.personal_only_mode && self.config.jiosaavn_enabled {
                        s.saved_on_paused_personal
                    } else if self.config.jiosaavn_enabled {
                        s.enabled
                    } else {
                        s.disabled
                    }
                );
            }
            BackendCmd::TogglePersonalOnlyMode => {
                self.config.personal_only_mode = !self.config.personal_only_mode;
                let effective_jio = self.config.effective_jiosaavn_enabled();
                self.resolver
                    .update_profile(|profile| profile.jiosaavn_enabled = effective_jio);
                self.save_config_async();
                let _ = self
                    .session
                    .send(SessionCommand::UpdatePolicy {
                        policy: self.session_policy(),
                        trigger_upgrade: false,
                    })
                    .await;
                let s = sonata_runtime::i18n::strings(self.ytm_language);
                if self.config.personal_only_mode {
                    self.motion_cover_path = None;
                    self.home_loading = false;
                    self.explore_loading = false;
                    self.radio_loading = false;
                    self.library_extras_loading = false;
                    self.prefetched_autoplay_seed = None;
                    self.prefetched_autoplay_tracks.clear();
                    if let Some(cur) = self.playback.current_track() {
                        if !can_play_track_in_mode(
                            cur,
                            true,
                            self.downloaded_track_ids.contains(&cur.id),
                        ) {
                            let _ = self.session.send(SessionCommand::Stop).await;
                        }
                    }
                    self.status_line = s.personal_only_enabled_preserved.to_string();
                } else {
                    self.status_line = s.streaming_restored.to_string();
                    if !self.ytm.is_authenticated() {
                        if let Some(browser_id) = self.config.desktop_ytm_browser.clone() {
                            self.start_sign_in(browser_id);
                        } else {
                            self.load_home_feed();
                            self.load_explore();
                            self.load_radio_mixes();
                        }
                    } else {
                        self.load_home_feed();
                        self.load_explore();
                        self.load_radio_mixes();
                        self.load_library_extras();
                        self.load_listening_history();
                    }
                }
            }
            BackendCmd::ToggleLocalMusicEnabled => {
                self.config.local_music_enabled = !self.config.local_music_enabled;
                self.save_config_async();
                if self.config.local_music_enabled {
                    self.scan_local_music();
                } else {
                    self.local_scan_req_id = self.local_scan_req_id.wrapping_add(1);
                    self.local_scanning = false;
                    self.local_scan = LocalScanResult::default();
                    let s = sonata_runtime::i18n::strings(self.ytm_language);
                    self.status_line = s.local_music_disabled.to_string();
                }
            }
            BackendCmd::AddLocalMusicDir(dir) => {
                let trimmed = dir.to_string_lossy().trim().to_string();
                if !trimmed.is_empty() {
                    let path = PathBuf::from(trimmed);
                    if !self.config.local_music_dirs.contains(&path) {
                        self.config.local_music_dirs.push(path.clone());
                        self.save_config_async();
                    }
                    let _ = self.win_tx.send(UiWindowCmd::AllowAssetDir(path));
                    self.scan_local_music();
                }
            }
            BackendCmd::RemoveLocalMusicDir(dir) => {
                self.config.local_music_dirs.retain(|d| d != &dir);
                self.save_config_async();
                if self.config.local_music_enabled {
                    self.scan_local_music();
                }
            }
            BackendCmd::ScanLocalMusic => {
                self.scan_local_music();
            }
            BackendCmd::ToggleAttributePersonalToYtm => {
                self.config.scrobble_servers_to_ytm = !self.config.scrobble_servers_to_ytm;
                self.save_config_async();
                let s = sonata_runtime::i18n::strings(self.ytm_language);
                self.status_line = format!(
                    "{}: {}",
                    s.attribute_personal_to_ytm,
                    if self.config.scrobble_servers_to_ytm {
                        s.enabled
                    } else {
                        s.disabled
                    }
                );
            }
            BackendCmd::StepCacheLimit(forward) => {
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
                let _ = self
                    .session
                    .send(SessionCommand::UpdatePolicy {
                        policy: self.session_policy(),
                        trigger_upgrade: false,
                    })
                    .await;
                let paths = self.paths.clone();
                tokio::spawn(async move {
                    enforce_media_cache_limit_async(paths, limit_bytes).await;
                });
                let s = sonata_runtime::i18n::strings(self.ytm_language);
                self.status_line = if self.config.cache_limit_gb == 0 {
                    s.cache_disabled_cleanup.to_string()
                } else {
                    format!(
                        "{}: {}",
                        s.cache_limit,
                        AppConfig::cache_limit_label_for(
                            self.ytm_language,
                            self.config.cache_limit_gb
                        )
                    )
                };
            }
            BackendCmd::ToggleMotionCovers => {
                self.config.motion_covers = !self.config.motion_covers;
                self.save_config_async();
                if !self.config.motion_covers {
                    self.motion_cover_path = None;
                } else {
                    self.cover_started_play_seq = None;
                    self.start_cover_enrichment();
                }
                let s = sonata_runtime::i18n::strings(self.ytm_language);
                self.status_line = format!(
                    "{}: {}",
                    s.motion_covers,
                    if self.config.motion_covers {
                        s.enabled
                    } else {
                        s.disabled
                    }
                );
            }
            BackendCmd::ToggleReduceMotion => {
                self.config.reduce_motion = !self.config.reduce_motion;
                self.save_config_async();
                let s = sonata_runtime::i18n::strings(self.ytm_language);
                self.status_line = format!(
                    "{}: {}",
                    s.reduce_motion,
                    if self.config.reduce_motion {
                        s.enabled
                    } else {
                        s.disabled
                    }
                );
            }
            BackendCmd::SetLanguage(lang) => {
                if self.ytm_language != lang || self.config.language != lang {
                    self.ytm_language = lang;
                    self.config.language = lang;
                    self.save_config_async();
                    self.ytm.set_language(lang.code()).await;
                    if let Some(db) = &self.cache_db {
                        db.invalidate_playlist(None);
                    }
                    if self.config.lyrics_translate {
                        self.translated_lyrics = None;
                        self.refresh_lyrics_transforms();
                    }
                    self.load_home_feed();
                    self.load_explore();
                    self.load_radio_mixes();
                }
            }
            BackendCmd::SetPlaybackSpeed(speed) => {
                let sanitized = sonata_runtime::config::sanitize_playback_speed(speed);
                self.playback_speed = sanitized;
                self.config.playback_speed = sanitized;
                self.refresh_bit_transparent_dsp();
                self.save_config_async();
                let _ = self
                    .session
                    .send(SessionCommand::SetPlaybackSpeed(sanitized))
                    .await;
                self.sync_discord_rpc();
                let s = sonata_runtime::i18n::strings(self.ytm_language);
                self.status_line = format!("{}: {sanitized:.2}x", s.playback_speed);
            }
            BackendCmd::ToggleSkipSilence => {
                self.config.skip_silence = !self.config.skip_silence;
                self.skip_silence = self.config.skip_silence && !self.video_mode;
                self.refresh_bit_transparent_dsp();
                self.save_config_async();
                let _ = self
                    .session
                    .send(SessionCommand::SetSkipSilence(self.config.skip_silence))
                    .await;
                let s = sonata_runtime::i18n::strings(self.ytm_language);
                self.status_line = format!(
                    "{}: {}",
                    s.skip_silence,
                    if self.config.skip_silence {
                        s.enabled
                    } else {
                        s.disabled
                    }
                );
            }
            BackendCmd::SetSleepTimer(seconds) => {
                self.sleep_timer_deadline = seconds
                    .filter(|&s| s > 0)
                    .map(|secs| Instant::now() + Duration::from_secs(secs));
                let _ = self
                    .session
                    .send(SessionCommand::SetSleepTimer(seconds))
                    .await;
                let s = sonata_runtime::i18n::strings(self.ytm_language);
                self.status_line = match seconds {
                    Some(secs) if secs > 0 => {
                        sonata_runtime::i18n::fmt_sleep_timer_set(self.ytm_language, secs / 60)
                    }
                    _ => s.sleep_timer_off.to_string(),
                };
            }
            BackendCmd::ToggleLyricsTranslate => {
                self.config.lyrics_translate = !self.config.lyrics_translate;
                self.save_config_async();
                if !self.config.lyrics_translate {
                    self.translated_lyrics = None;
                } else {
                    self.refresh_lyrics_transforms();
                }
                let s = sonata_runtime::i18n::strings(self.ytm_language);
                self.status_line = format!(
                    "{}: {}",
                    s.translate_lyrics,
                    if self.config.lyrics_translate {
                        s.enabled
                    } else {
                        s.disabled
                    }
                );
            }
            BackendCmd::ToggleLyricsRomanize => {
                self.config.lyrics_romanize = !self.config.lyrics_romanize;
                self.save_config_async();
                if !self.config.lyrics_romanize {
                    self.romanized_lyrics = None;
                } else {
                    self.refresh_lyrics_transforms();
                }
                let s = sonata_runtime::i18n::strings(self.ytm_language);
                self.status_line = format!(
                    "{}: {}",
                    s.romanize_lyrics,
                    if self.config.lyrics_romanize {
                        s.enabled
                    } else {
                        s.disabled
                    }
                );
            }
            BackendCmd::SetLyricsOffset { offset_ms } => {
                self.update_lyrics_offset(LyricsOffsetAction::Set(offset_ms))
                    .await;
            }
            BackendCmd::StepLyricsOffset { delta_ms } => {
                let current_ms = self.lyrics_offset_ms;
                self.update_lyrics_offset(LyricsOffsetAction::Step {
                    current_ms,
                    delta_ms,
                })
                .await;
            }
            BackendCmd::SetVideoMode(enabled) => {
                self.set_video_mode_enabled(enabled).await;
            }
            BackendCmd::SetVideoQuality(quality) => {
                self.apply_video_quality(quality).await;
            }
            BackendCmd::ToggleLike(track) => {
                self.toggle_like_track(track);
            }
            BackendCmd::DislikeTrack(track) => {
                self.dislike_track(track);
            }
            BackendCmd::ToggleSaveAlbum => {
                self.toggle_save_album();
            }
            BackendCmd::ToggleSavePlaylist {
                id,
                title,
                thumbnail_url,
                save,
            } => {
                self.toggle_save_playlist(id, title, thumbnail_url, save);
            }
            BackendCmd::CreateYtmPlaylist(title) => {
                self.create_ytm_playlist(&title);
            }
            BackendCmd::CreatePersonalPlaylist(title) => {
                self.create_personal_playlist(&title);
            }
            BackendCmd::SaveQueueAsPersonalPlaylist(name) => {
                self.save_queue_as_personal_playlist(&name);
            }
            BackendCmd::ImportPersonalPlaylist {
                content,
                fallback_name,
            } => {
                self.import_personal_playlist(content, fallback_name);
            }
            BackendCmd::DeduplicatePersonalPlaylist(playlist_id) => {
                self.deduplicate_personal_playlist(&playlist_id);
            }
            BackendCmd::ExportPlaylist {
                name,
                tracks,
                format,
            } => {
                self.export_playlist(name, tracks, format);
            }
            BackendCmd::DeletePersonalPlaylist(playlist_id) => {
                self.delete_personal_playlist(&playlist_id);
            }
            BackendCmd::EditPlaylist {
                playlist_id,
                title,
                cover_path,
            } => {
                self.edit_playlist(playlist_id, title, cover_path);
            }
            BackendCmd::AddTrackToPlaylist {
                track,
                playlist_id,
                playlist_name,
            } => {
                self.add_track_to_playlist(track, playlist_id, playlist_name);
            }
            BackendCmd::AddTrackToPersonalPlaylist { track, playlist_id } => {
                self.add_track_to_personal_playlist(track, playlist_id);
            }
            BackendCmd::RemoveTrackFromPlaylist(idx) => {
                self.remove_track_from_playlist(idx);
            }
            BackendCmd::ClickLinkSpotify => {
                let s = sonata_runtime::i18n::strings(self.ytm_language);
                self.spotify_notice = Some(s.spotify_preview_notice.to_string());
            }
            BackendCmd::CheckForUpdates => {
                self.spawn_update_check();
            }
            BackendCmd::RefreshDownloads => {
                self.refresh_downloads();
            }
            BackendCmd::DownloadTrack { track, collection } => {
                self.download_track(track, collection);
            }
            BackendCmd::RemoveDownloadedTrack(track_id) => {
                self.remove_downloaded_track(track_id);
            }
            BackendCmd::DownloadCollection {
                collection_id,
                title,
                source,
                artwork_url,
                tracks,
            } => {
                self.download_collection(collection_id, title, source, artwork_url, tracks);
            }
            BackendCmd::RemoveDownloadedCollection(collection_id) => {
                self.remove_downloaded_collection(collection_id);
            }
            BackendCmd::SetDownloadsDir(dir) => {
                self.set_downloads_dir(dir);
            }
            BackendCmd::StepDownloadsLimit(forward) => {
                self.step_downloads_limit(forward);
            }
            BackendCmd::ClearAllDownloads => {
                self.clear_all_downloads();
            }
            BackendCmd::ToggleDiscordRpc => {
                self.config.discord_rpc_enabled = !self.config.discord_rpc_enabled;
                self.save_config_async();
                self.discord_rpc
                    .try_update_config(playback::discord_config_from(&self.config));
                self.sync_discord_rpc();
                let s = sonata_runtime::i18n::strings(self.ytm_language);
                self.status_line = format!(
                    "{}: {}",
                    s.discord_rpc,
                    if self.config.discord_rpc_enabled {
                        s.enabled
                    } else {
                        s.disabled
                    }
                );
            }
            BackendCmd::RefreshServers => {
                if let Some(sid) = self.active_server_id.clone() {
                    self.load_server_browse(sid, None, None);
                }
                self.probe_all_server_health();
            }
            BackendCmd::SaveServerProfile {
                id,
                name,
                kind,
                base_url,
                username,
                password,
                api_key,
                bearer_token,
                share,
                domain,
                local_mount_path,
                allow_insecure_lan_http,
            } => {
                self.save_server_profile(
                    id,
                    name,
                    kind,
                    base_url,
                    username,
                    password,
                    api_key,
                    bearer_token,
                    share,
                    domain,
                    local_mount_path,
                    allow_insecure_lan_http,
                );
            }
            BackendCmd::TestServerDraft {
                name,
                kind,
                base_url,
                username,
                password,
                api_key,
                bearer_token,
                share,
                domain,
                local_mount_path,
                allow_insecure_lan_http,
            } => {
                self.test_server_draft(
                    name,
                    kind,
                    base_url,
                    username,
                    password,
                    api_key,
                    bearer_token,
                    share,
                    domain,
                    local_mount_path,
                    allow_insecure_lan_http,
                );
            }
            BackendCmd::ProbeServerHealth(server_id) => {
                self.probe_server_health(server_id);
            }
            BackendCmd::RunServerSpeedTest(server_id) => {
                self.run_server_speed_test(server_id);
            }
            BackendCmd::ToggleServerEnabled(server_id) => {
                self.toggle_server_enabled(server_id);
            }
            BackendCmd::RemoveServerProfile(server_id) => {
                self.remove_server_profile(server_id);
            }
            BackendCmd::SelectServer {
                server_id,
                library_id,
                folder_path,
            } => {
                self.load_server_browse(server_id, library_id, folder_path);
            }
            BackendCmd::SetWindowAddress(addr) => {
                self.hyprland_window = addr;
                self.sync_hyprland_opacity(None);
            }
            BackendCmd::SetWindowVisible(vis) => {
                let became_visible = vis && !self.window_visible;
                self.window_visible = vis;
                if became_visible {
                    self.resume_deferred_media();
                    let _ = self
                        .progress_tx
                        .send((self.interpolated_position(), self.playback.duration_secs));
                } else if !vis {
                    crate::trim_allocator_heap();
                }
            }
            BackendCmd::SetUiCompact(compact) => {
                let expanded = !compact && self.ui_compact;
                self.ui_compact = compact;
                if expanded && self.window_visible {
                    self.resume_deferred_media();
                }
            }
            BackendCmd::ToggleGapless => {
                self.config.gapless_enabled = !self.config.gapless_enabled;
                self.save_config_async();
                let _ = self
                    .session
                    .send(SessionCommand::SetGapless(self.config.gapless_enabled))
                    .await;
                let s = sonata_runtime::i18n::strings(self.ytm_language);
                self.status_line = format!(
                    "{}: {}",
                    s.gapless_playback,
                    if self.config.gapless_enabled {
                        s.enabled
                    } else {
                        s.disabled
                    }
                );
            }
            BackendCmd::SetCrossfade(secs) => {
                let clamped = sanitize_crossfade_secs(secs);
                self.config.crossfade_secs = clamped;
                self.refresh_bit_transparent_dsp();
                self.save_config_async();
                let _ = self
                    .session
                    .send(SessionCommand::SetCrossfade(clamped))
                    .await;
                let s = sonata_runtime::i18n::strings(self.ytm_language);
                self.status_line = if clamped == 0 {
                    format!("{}: {}", s.crossfade, s.off)
                } else {
                    format!("{}: {clamped}s", s.crossfade)
                };
            }
            BackendCmd::ToggleAutomix => {
                self.config.automix_enabled = !self.config.automix_enabled;
                self.save_config_async();
                let _ = self
                    .session
                    .send(SessionCommand::SetAutomix(self.config.automix_enabled))
                    .await;
                let s = sonata_runtime::i18n::strings(self.ytm_language);
                self.status_line = if self.config.automix_enabled {
                    s.automix_enabled_notice.to_string()
                } else {
                    s.automix_disabled_notice.to_string()
                };
            }
            BackendCmd::DownloadAutomixModels => {
                let s = sonata_runtime::i18n::strings(self.ytm_language);
                if self.automix_downloading {
                    self.status_line = s.automix_models_downloading_notice.to_string();
                } else {
                    self.automix_downloading = true;
                    self.automix_error = None;
                    self.status_line = s.automix_models_downloading_notice.to_string();
                    let service = self.automix_service.clone();
                    let http = self.http.clone();
                    let int_tx = self.int_tx.clone();
                    tokio::spawn(async move {
                        let res = service.download_models(&http).await;
                        let _ = int_tx.send(InternalEvent::AutomixModelsDownloadFinished(res));
                    });
                }
            }
            BackendCmd::DeleteAutomixModels => {
                let s = sonata_runtime::i18n::strings(self.ytm_language);
                match self.automix_service.delete_models() {
                    Ok(_) => {
                        self.automix_error = None;
                        self.status_line = s.automix_models_deleted_notice.to_string();
                    }
                    Err(err) => {
                        self.automix_error = Some(err.clone());
                        self.status_line = format!("{}: {err}", s.automix_models_delete_failed);
                    }
                }
            }
            BackendCmd::SetEqualizer {
                enabled,
                bands_db,
                persist,
            } => {
                self.apply_equalizer_command(enabled, bands_db, persist)
                    .await;
            }
            BackendCmd::SaveCustomEqPreset { name, bands_db } => {
                let lang = self.config.language;
                if save_custom_eq_preset_state(
                    &mut self.config,
                    &mut self.status_line,
                    lang,
                    &name,
                    bands_db,
                ) {
                    self.save_config_async();
                }
            }
            BackendCmd::DeleteCustomEqPreset { name } => {
                let lang = self.config.language;
                if delete_custom_eq_preset_state(
                    &mut self.config,
                    &mut self.status_line,
                    lang,
                    &name,
                ) {
                    self.save_config_async();
                }
            }
            BackendCmd::SetDeviceAutoEqEnabled { enabled } => {
                let lang = self.config.language;
                set_device_auto_eq_enabled_state(
                    &mut self.config,
                    &mut self.last_auto_eq_device,
                    &mut self.status_line,
                    lang,
                    enabled,
                );
                self.save_config_async();
                if enabled {
                    let active_device = self.effective_active_audio_device();
                    self.maybe_apply_auto_eq_for_device(&active_device).await;
                }
            }
            BackendCmd::SetDeviceEqProfile { device, preset } => {
                let lang = self.config.language;
                let is_binding = preset
                    .as_deref()
                    .map(str::trim)
                    .is_some_and(|p| !p.is_empty());
                if set_device_eq_profile_state(
                    &mut self.config,
                    &mut self.status_line,
                    lang,
                    &device,
                    preset.as_deref(),
                ) {
                    self.save_config_async();
                    if is_binding && self.config.device_auto_eq_enabled {
                        let active_device = self.effective_active_audio_device();
                        if sanitize_audio_device(&device) == active_device {
                            self.last_auto_eq_device = None;
                            self.maybe_apply_auto_eq_for_device(&active_device).await;
                        }
                    }
                }
            }
            BackendCmd::SetNormalizationMode(mode) => {
                self.apply_normalization_command(mode).await;
            }
            BackendCmd::SetAudioDevice { device } => {
                self.apply_audio_device_command(&device).await;
            }
            BackendCmd::SetAudioExclusive { enabled } => {
                self.apply_audio_exclusive_command(enabled).await;
            }
            BackendCmd::RefreshAudioDevices => {
                let _ = self.session.send(SessionCommand::RefreshAudioDevices).await;
            }
            BackendCmd::SaveScrobbleConfig {
                lastfm_enabled,
                lastfm_api_key,
                lastfm_api_secret,
                lastfm_session_key,
                lastfm_username,
                listenbrainz_enabled,
                listenbrainz_token,
                listenbrainz_username,
            } => {
                self.scrobble_config.lastfm.enabled = lastfm_enabled;
                self.scrobble_config.lastfm.api_key = lastfm_api_key.trim().to_string();
                if let Some(secret) = lastfm_api_secret {
                    self.scrobble_config.lastfm.api_secret = secret.trim().to_string();
                }
                if let Some(sk) = lastfm_session_key {
                    self.scrobble_config.lastfm.session_key = sk.trim().to_string();
                }
                self.scrobble_config.lastfm.username = lastfm_username.trim().to_string();

                self.scrobble_config.listenbrainz.enabled = listenbrainz_enabled;
                if let Some(token) = listenbrainz_token {
                    self.scrobble_config.listenbrainz.token = token.trim().to_string();
                }
                self.scrobble_config.listenbrainz.username =
                    listenbrainz_username.trim().to_string();

                let save_cfg = self.scrobble_config.clone();
                let save_paths = self.paths.clone();
                let save_res =
                    tokio::task::spawn_blocking(move || save_cfg.save_to_paths(&save_paths))
                        .await
                        .unwrap_or_else(|e| {
                            Err(sonata_core::error::CoreError::internal(e.to_string()))
                        });
                match save_res {
                    Ok(()) => {
                        let s = sonata_runtime::i18n::strings(self.ytm_language);
                        self.scrobble_last_error = None;
                        self.status_line = s.scrobble_saved.to_string();
                    }
                    Err(err) => {
                        let s = sonata_runtime::i18n::strings(self.ytm_language);
                        let safe = sensitive_text(&err.to_string());
                        self.scrobble_last_error = Some(safe.clone());
                        self.status_line = format!("{}: {safe}", s.scrobble_save_failed);
                    }
                }
            }
            BackendCmd::ClearScrobbleBackend {
                lastfm,
                listenbrainz,
            } => {
                if lastfm {
                    self.scrobble_config.lastfm = Default::default();
                }
                if listenbrainz {
                    self.scrobble_config.listenbrainz = Default::default();
                }
                let save_cfg = self.scrobble_config.clone();
                let save_paths = self.paths.clone();
                let save_res =
                    tokio::task::spawn_blocking(move || save_cfg.save_to_paths(&save_paths))
                        .await
                        .unwrap_or_else(|e| {
                            Err(sonata_core::error::CoreError::internal(e.to_string()))
                        });
                match save_res {
                    Ok(()) => {
                        let s = sonata_runtime::i18n::strings(self.ytm_language);
                        self.scrobble_last_error = None;
                        self.status_line = s.scrobble_cleared.to_string();
                    }
                    Err(err) => {
                        let s = sonata_runtime::i18n::strings(self.ytm_language);
                        let safe = sensitive_text(&err.to_string());
                        self.scrobble_last_error = Some(safe.clone());
                        self.status_line = format!("{}: {safe}", s.scrobble_save_failed);
                    }
                }
            }
            BackendCmd::LoadListeningStats(window) => {
                self.refresh_listening_stats(window);
            }
            BackendCmd::ToggleConnect => {
                self.config.connect_enabled = !self.config.connect_enabled;
                self.save_config_async();
                self.sync_connect_server().await;
                let s = sonata_runtime::i18n::strings(self.ytm_language);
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
            BackendCmd::SetConnectDeviceName(name) => {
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
                    self.sync_connect_server().await;
                }
                let s = sonata_runtime::i18n::strings(self.ytm_language);
                self.status_line = format!(
                    "{}: {}",
                    s.connect_device_updated,
                    self.config.effective_connect_device_name()
                );
            }
            BackendCmd::RegenerateConnectPin => {
                if let Some(ref handle) = self.connect_handle {
                    let next_pin = handle.regenerate_pin();
                    self.connect_pin = Some(next_pin);
                    let s = sonata_runtime::i18n::strings(self.ytm_language);
                    self.status_line = s.connect_pin_refreshed.to_string();
                }
            }
            BackendCmd::UnpairConnectDevice(device_id) => {
                if let Some(ref handle) = self.connect_handle {
                    let s = sonata_runtime::i18n::strings(self.ytm_language);
                    match handle.unpair_device_async(&device_id).await {
                        Ok(removed) => {
                            self.connect_paired_devices = handle.paired_devices();
                            if removed {
                                self.status_line = s.connect_device_unpaired.to_string();
                            }
                        }
                        Err(err) => {
                            let safe = sensitive_text(&err.to_string());
                            self.connect_error = Some(safe.clone());
                            self.status_line = format!("{}: {safe}", s.connect_unpair_failed);
                        }
                    }
                }
            }
            BackendCmd::ApproveConnectPair(request_id) => {
                if let Some(ref handle) = self.connect_handle {
                    let s = sonata_runtime::i18n::strings(self.ytm_language);
                    match handle.approve_pair_request_async(&request_id).await {
                        Ok(approved) => {
                            self.connect_paired_devices = handle.paired_devices();
                            self.connect_pending_pair =
                                handle.pending_pair_requests().into_iter().next();
                            if approved {
                                self.status_line = s.connect_pair_approved.to_string();
                            }
                        }
                        Err(err) => {
                            let safe = sensitive_text(&err.to_string());
                            self.connect_error = Some(safe.clone());
                            self.status_line = format!("{}: {safe}", s.connect_pair_failed);
                        }
                    }
                }
            }
            BackendCmd::RejectConnectPair(request_id) => {
                if let Some(ref handle) = self.connect_handle {
                    let s = sonata_runtime::i18n::strings(self.ytm_language);
                    if handle.reject_pair_request(&request_id) {
                        self.status_line = s.connect_pair_rejected.to_string();
                    }
                    self.connect_pending_pair = handle.pending_pair_requests().into_iter().next();
                }
            }
            BackendCmd::Shutdown(_) => {}
        }
    }

    async fn handle_internal_event(&mut self, ev: InternalEvent) {
        match ev {
            InternalEvent::SignInFinished {
                req_id,
                browser_id,
                cookies,
                profile,
                avatar_path,
                ytm_playlists,
                error,
            } => {
                if req_id != self.auth_req_id {
                    return;
                }
                self.signing_in = false;
                if let Some(err) = error {
                    self.sign_in_error = Some(err.clone());
                    self.signed_in_browser = None;
                    if self.config.desktop_ytm_browser.as_deref() == Some(&browser_id) {
                        self.config.desktop_ytm_browser = None;
                        self.save_config_async();
                    }
                    self.status_line = err;
                    self.load_home_feed();
                    self.load_explore();
                    return;
                }

                self.sign_in_error = None;
                self.cookies = cookies;
                self.ytm = YtMusicClient::new(self.http.clone(), self.cookies.clone())
                    .with_language(self.ytm_language.code());
                self.resolver = LinuxStreamResolver::with_profile(
                    self.http.clone(),
                    self.ytm.clone(),
                    self.cookies.clone(),
                    self.cache_db.clone(),
                    linux_core_paths(),
                    linux_resolver_profile(&self.config),
                );
                if let Some(ref store) = self.download_store {
                    self.resolver.set_downloads_store(Some(store.clone()));
                }
                let _ = self
                    .session
                    .send(SessionCommand::UpdateStreamSource(
                        Arc::new(self.resolver.clone()) as Arc<dyn PlaybackStreamSource>,
                    ))
                    .await;

                self.config.desktop_ytm_browser = Some(browser_id.clone());
                self.save_config_async();
                self.signed_in_browser = Some(browser_id);
                self.user_profile = profile;
                self.user_avatar_path = avatar_path;

                self.put_library_async("ytm", ytm_playlists.clone());
                self.ytm_playlists = ytm_playlists;
                let s = sonata_runtime::i18n::strings(self.ytm_language);
                self.status_line = s.signed_in_ytm.to_string();
                self.load_home_feed();
                self.load_explore();
                self.load_radio_mixes();
                self.load_library_extras();
                self.load_listening_history();
            }
            InternalEvent::AccountRefreshed {
                profile,
                avatar_path,
                ytm_playlists,
            } => {
                if let Some(p) = profile {
                    self.user_profile = Some(p);
                }
                if avatar_path.is_some() {
                    self.user_avatar_path = avatar_path;
                }
                self.put_library_async("ytm", ytm_playlists.clone());
                self.ytm_playlists = ytm_playlists;
                self.status_line = sonata_runtime::i18n::fmt_synced_ytm_playlists(
                    self.ytm_language,
                    self.ytm_playlists.len(),
                );
            }
            InternalEvent::LikeMutationFinished {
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
                            .playlist_id
                            .as_deref()
                            .is_some_and(library::is_liked_songs_playlist_id)
                    {
                        if let Some((idx, mut restored)) = vllm_restore {
                            if !self.playlist_tracks.iter().any(|t| t.id == restored.id) {
                                restored.liked = true;
                                let insert_at = idx.min(self.playlist_tracks.len());
                                self.playlist_tracks.insert(insert_at, restored);
                            }
                        }
                    }
                    self.status_line = error;
                } else {
                    self.status_line = if target_liked {
                        sonata_runtime::i18n::fmt_liked_track(self.ytm_language, &title)
                    } else {
                        sonata_runtime::i18n::fmt_removed_like(self.ytm_language, &title)
                    };
                }
            }
            InternalEvent::HomeLoaded {
                req_id,
                chips,
                chip_selected,
                mut shelves,
                error,
            } => {
                if req_id != self.home_req_id {
                    return;
                }
                self.home_loading = false;
                self.home_error = error;
                if !chips.is_empty() && chip_selected.is_none() {
                    self.home_chips = chips;
                }
                if !shelves.is_empty() {
                    self.sync_loaded_shelves_liked(&mut shelves);
                    self.home_shelves = shelves;
                    let s = sonata_runtime::i18n::strings(self.ytm_language);
                    self.status_line = s.home_ready.to_string();
                }
            }
            InternalEvent::ExploreLoaded {
                req_id,
                mut shelves,
                mood_tiles,
            } => {
                if req_id != self.explore_req_id {
                    return;
                }
                self.explore_loading = false;
                self.sync_loaded_shelves_liked(&mut shelves);
                self.explore_shelves = shelves;
                self.mood_tiles = mood_tiles;
            }
            InternalEvent::MoodCategoryLoaded {
                req_id,
                title,
                mut shelves,
            } => {
                if req_id != self.mood_req_id {
                    return;
                }
                self.mood_page_loading = false;
                self.status_line = sonata_runtime::i18n::fmt_loaded_item(self.ytm_language, &title);
                self.mood_page_title = title;
                self.sync_loaded_shelves_liked(&mut shelves);
                self.mood_page_shelves = shelves;
            }
            InternalEvent::LibraryExtrasLoaded { albums, artists } => {
                self.library_extras_loading = false;
                self.library_albums = albums;
                self.library_artists = artists;
            }
            InternalEvent::RadioLoaded {
                req_id,
                mut shelves,
            } => {
                if req_id != self.radio_req_id {
                    return;
                }
                self.radio_loading = false;
                if !shelves.is_empty() {
                    self.sync_loaded_shelves_liked(&mut shelves);
                    self.radio_shelves = shelves;
                }
            }
            InternalEvent::HistoryLoaded(mut tracks) => {
                self.history_loading = false;
                self.sync_loaded_tracks_liked(&mut tracks);
                if !tracks.is_empty() {
                    self.history_tracks = tracks.clone();
                }
                let mut seen = HashSet::new();
                let mut merged = Vec::new();
                for t in self.last_played_tracks.drain(..).chain(tracks) {
                    if !t.id.is_empty() && seen.insert(t.id.clone()) {
                        merged.push(t);
                        if merged.len() >= 50 {
                            break;
                        }
                    }
                }
                self.last_played_tracks = merged;
            }
            InternalEvent::RadioQueueReady { tracks, label } => {
                if tracks.is_empty() {
                    self.status_line =
                        sonata_runtime::i18n::fmt_could_not_start(self.ytm_language, &label);
                    return;
                }
                let _ = self
                    .session
                    .send(SessionCommand::PlayQueue {
                        tracks,
                        start_index: 0,
                        push_history: false,
                    })
                    .await;
                self.status_line =
                    sonata_runtime::i18n::fmt_playing_item(self.ytm_language, &label);
            }
            InternalEvent::AutoplayTracksReady { play_seq, tracks } => {
                if play_seq != self.play_seq {
                    return;
                }
                let s = sonata_runtime::i18n::strings(self.ytm_language);
                if tracks.is_empty() {
                    self.playback.paused = true;
                    self.playback.loading_track = false;
                    self.playback.position_secs = 0.0;
                    self.playback.stream_badge = s.badge_finished.to_string();
                    self.status_line = s.queue_finished.to_string();
                    return;
                }
                let mut combined = self.playback.queue.clone();
                let start_index = combined.len();
                let mut seen: HashSet<String> = combined.iter().map(|t| t.id.clone()).collect();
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
                    self.status_line = s.queue_finished.to_string();
                    return;
                }
                let _ = self
                    .session
                    .send(SessionCommand::PlayQueue {
                        tracks: combined,
                        start_index,
                        push_history: false,
                    })
                    .await;
                self.status_line = s.playing_similar_tracks.to_string();
            }
            InternalEvent::AutoplayPrefetched { seed_key, tracks } => {
                if self.prefetched_autoplay_seed.as_deref() == Some(seed_key.as_str()) {
                    self.prefetched_autoplay_tracks = tracks;
                }
            }
            InternalEvent::ArtistResolveFallback(query) => {
                self.artist_loading = false;
                self.album_loading = false;
                self.artist_page = None;
                self.execute_search(&query);
            }
            InternalEvent::AlbumDetailLoaded {
                req_id,
                mut album,
                error,
            } => {
                if req_id != self.album_req_id {
                    return;
                }
                self.album_loading = false;
                self.album_error = error;
                if let Some(ref mut alb) = album {
                    self.sync_loaded_tracks_liked(&mut alb.tracks);
                    self.active_nav = NavTarget::Album(alb.id.clone());
                    self.status_line =
                        sonata_runtime::i18n::fmt_loaded_item(self.ytm_language, &alb.title);
                }
                self.album_detail = album;
            }
            InternalEvent::SearchSuggestionsLoaded {
                req_id,
                suggestions,
            } => {
                if req_id == self.suggest_req_id {
                    self.search_suggestions = suggestions;
                }
            }
            InternalEvent::ArtistLoaded {
                req_id,
                mut artist,
                banner_url,
                error,
            } => {
                if req_id != self.artist_req_id {
                    return;
                }
                self.artist_loading = false;
                self.artist_error = error;
                self.artist_banner_url = banner_url;
                if let Some(ref mut art) = artist {
                    self.sync_loaded_tracks_liked(&mut art.popular_tracks);
                }
                self.artist_page = artist;
                let s = sonata_runtime::i18n::strings(self.ytm_language);
                self.status_line = self
                    .artist_error
                    .as_ref()
                    .map(|error| format!("{}: {error}", s.artist_failed))
                    .unwrap_or_else(|| s.artist_ready.to_string());
            }
            InternalEvent::SearchLoaded {
                req_id,
                mut tracks,
                mut rich,
                error,
            } => {
                if req_id != self.search_req_id {
                    return;
                }
                self.search_loading = false;
                if let Some(err) = error {
                    let s = sonata_runtime::i18n::strings(self.ytm_language);
                    self.status_line = format!("{}: {err}", s.search_failed);
                    return;
                }
                let count = tracks.len();
                self.sync_loaded_tracks_liked(&mut tracks);
                self.sync_loaded_tracks_liked(&mut rich.songs);
                self.sync_loaded_tracks_liked(&mut rich.videos);
                self.search_results = tracks;
                self.search_rich = rich;
                self.status_line =
                    sonata_runtime::i18n::fmt_found_ytm_songs(self.ytm_language, count);
            }
            InternalEvent::CollectionLoaded {
                req_id,
                id,
                heading,
                mut tracks,
                silent_replace,
            } => {
                if req_id != self.playlist_req_id {
                    return;
                }
                self.playlist_loading = false;
                self.playlist_id = Some(id);
                self.playlist_heading = heading;
                let count = tracks.len();
                if self
                    .playlist_id
                    .as_deref()
                    .is_some_and(library::is_liked_songs_playlist_id)
                {
                    self.liked_track_ids = tracks.iter().map(|t| t.id.clone()).collect();
                    for t in &mut tracks {
                        t.liked = true;
                    }
                    if let Some(latest_thumb) = tracks.first().and_then(|t| t.thumbnail_url.clone())
                    {
                        self.playlist_cover_url = Some(latest_thumb.clone());
                        if let Some(pl) = self.ytm_playlists.iter_mut().find(|p| p.id == "VLLM") {
                            pl.thumbnail_url = Some(latest_thumb);
                        }
                    }
                } else {
                    self.sync_loaded_tracks_liked(&mut tracks);
                }
                self.playlist_tracks = tracks;
                self.status_line = if silent_replace {
                    sonata_runtime::i18n::fmt_synced_tracks(self.ytm_language, count)
                } else {
                    sonata_runtime::i18n::fmt_loaded_tracks(self.ytm_language, count)
                };
            }
            InternalEvent::CollectionAppended { req_id, mut tracks } => {
                if req_id != self.playlist_req_id || tracks.is_empty() {
                    return;
                }
                if self
                    .playlist_id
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
                self.playlist_tracks.extend(tracks);
            }
            InternalEvent::LyricsReady {
                play_seq,
                track_id,
                lyrics,
            } => {
                if play_seq == self.play_seq {
                    if let Some(track) = self.playback.current_track().filter(|t| t.id == track_id)
                    {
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
                        self.translated_lyrics = None;
                        self.romanized_lyrics = None;
                        self.refresh_lyrics_transforms();
                    }
                }
            }
            InternalEvent::LyricsTranslated {
                play_seq,
                track_id,
                target_lang,
                lines,
            } => {
                if play_seq == self.play_seq
                    && self.config.lyrics_translate
                    && self.ytm_language.code() == target_lang
                    && self
                        .playback
                        .current_track()
                        .is_some_and(|t| t.id == track_id)
                {
                    self.translated_lyrics = lines;
                }
            }
            InternalEvent::LyricsRomanized {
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
                }
            }
            InternalEvent::MusicVideoCandidateReady {
                play_seq,
                track_id,
                candidate,
            } => {
                if play_seq == self.play_seq
                    && self
                        .playback
                        .current_track()
                        .is_some_and(|t| t.id == track_id)
                {
                    self.music_video_candidate = candidate;
                }
            }
            InternalEvent::MusicVideoStreamsReady {
                play_seq,
                track_id,
                video_id,
                result,
            } => {
                if play_seq != self.play_seq
                    || self
                        .playback
                        .current_track()
                        .is_none_or(|t| t.id != track_id)
                {
                    return;
                }
                self.video_loading = false;
                self.handle_music_video_streams_ready(video_id, result)
                    .await;
            }
            InternalEvent::ArtworkReady {
                play_seq,
                track_id,
                url,
                art_path,
                ambient_rgb,
            } => {
                if play_seq == self.play_seq
                    && self.playback.current_track().is_some_and(|track| {
                        track.id == track_id
                            && (track.thumbnail_url.as_deref() == Some(url.as_str())
                                || track
                                    .thumbnail_url
                                    .as_deref()
                                    .map(media::upscale_artwork_url)
                                    .as_deref()
                                    == Some(url.as_str()))
                    })
                {
                    self.art_path = art_path;
                    self.ambient_rgb = ambient_rgb;
                }
                crate::trim_allocator_heap();
            }
            InternalEvent::ArtworkEnhanced {
                play_seq,
                track_id,
                url,
                art_path,
                ambient_rgb,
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
                let _ = self
                    .session
                    .send(SessionCommand::UpdateTrackThumbnail {
                        track_id: track_id.clone(),
                        url,
                    })
                    .await;
                if self
                    .playback
                    .current_track()
                    .is_some_and(|track| track.id == track_id)
                {
                    self.art_path = art_path;
                    self.ambient_rgb = ambient_rgb;
                    self.sync_discord_rpc();
                }
                crate::trim_allocator_heap();
            }
            InternalEvent::AnimatedArtworkReady {
                play_seq,
                track_id,
                path,
            } => {
                if play_seq == self.play_seq
                    && path.is_file()
                    && self
                        .playback
                        .current_track()
                        .is_some_and(|track| track.id == track_id)
                {
                    self.motion_cover_path = Some(path);
                }
            }
            InternalEvent::PlaylistCreated(pl) => {
                self.ytm_playlists.push(pl.clone());
                self.put_library_async("ytm", self.ytm_playlists.clone());
                self.status_line =
                    sonata_runtime::i18n::fmt_created_playlist(self.ytm_language, &pl.name);
            }
            InternalEvent::PlaylistUpdated {
                playlist_id,
                title,
                cover_updated,
            } => {
                if let Some(ref new_title) = title {
                    for pl in &mut self.ytm_playlists {
                        if pl.id == playlist_id
                            || pl.id.strip_prefix("VL") == playlist_id.strip_prefix("VL")
                        {
                            pl.name = new_title.clone();
                        }
                    }
                    if self.playlist_id.as_deref() == Some(playlist_id.as_str()) {
                        self.playlist_heading = new_title.clone();
                    }
                    self.put_library_async("ytm", self.ytm_playlists.clone());
                }
                let s = sonata_runtime::i18n::strings(self.ytm_language);
                self.status_line = if cover_updated {
                    s.playlist_cover_updated_ytm.to_string()
                } else {
                    s.playlist_updated_ytm.to_string()
                };
                if let Some(id) = self.playlist_id.clone() {
                    let heading = self.playlist_heading.clone();
                    let subtitle = self.playlist_subtitle.clone();
                    let cover = self.playlist_cover_url.clone();
                    let editable = self.playlist_editable;
                    self.open_collection(id, heading, subtitle, cover, editable, true);
                }
                self.load_library_extras();
            }
            InternalEvent::UpdateChecked(info) => {
                self.checking_updates = false;
                if info.update_available {
                    self.status_line = sonata_runtime::i18n::fmt_update_available_ver(
                        self.ytm_language,
                        &info.latest_version,
                    );
                }
                self.update_info = Some(info);
            }
            InternalEvent::UpdateCheckFailed(err) => {
                self.checking_updates = false;
                tracing::warn!(error = %err, "desktop update check failed");
            }
            InternalEvent::DownloadsLoaded {
                tracks,
                collections,
                total_bytes,
            } => {
                self.downloaded_track_ids = tracks.iter().map(|t| t.track_id.clone()).collect();
                self.downloaded_tracks = tracks;
                self.downloaded_collections = collections;
                self.downloads_total_bytes = total_bytes;
                if self.playlist_id.as_deref() == Some("SONATA:DOWNLOADS") {
                    self.playlist_tracks = self
                        .downloaded_tracks
                        .iter()
                        .map(|d| d.to_track())
                        .collect();
                }
            }
            InternalEvent::TrackDownloadFinished {
                track_id,
                title,
                result,
            } => {
                self.downloading_track_ids.remove(&track_id);
                match result {
                    Ok(()) => {
                        self.status_line =
                            sonata_runtime::i18n::fmt_downloaded_track(self.ytm_language, &title);
                        self.refresh_downloads();
                    }
                    Err(err) => {
                        self.status_line = sonata_runtime::i18n::fmt_download_failed(
                            self.ytm_language,
                            &title,
                            &err,
                        );
                    }
                }
            }
            InternalEvent::CollectionDownloadFinished {
                title,
                saved,
                errors,
            } => {
                self.refresh_downloads();
                self.status_line = sonata_runtime::i18n::fmt_downloaded_collection(
                    self.ytm_language,
                    saved,
                    &title,
                    errors,
                );
            }
            InternalEvent::ServerTested { server_id, result } => {
                let s = sonata_runtime::i18n::strings(self.ytm_language);
                if let Some(sid) = server_id {
                    let badge = match &result {
                        Ok(msg) => msg.clone(),
                        Err(err) => format!("{}: {err}", s.error_label),
                    };
                    self.server_statuses.insert(sid, badge);
                }
                match &result {
                    Ok(msg) => self.status_line = format!("{}: {msg}", s.server_ok),
                    Err(err) => {
                        self.status_line = format!("{}: {err}", s.server_connection_failed);
                    }
                }
                self.server_test_result = Some(result);
            }
            InternalEvent::ServerSaved { profile, message } => {
                let active_id = profile.id.clone();
                if let Some(mount) = profile.local_mount_path.as_ref() {
                    let _ = self.win_tx.send(UiWindowCmd::AllowAssetDir(mount.clone()));
                }
                upsert_server_profile(&mut self.server_profiles, profile);
                let save_paths = self.paths.clone();
                let save_list = self.server_profiles.clone();
                let int_tx = self.int_tx.clone();
                let lang = self.ytm_language;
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
                        let _ = int_tx.send(InternalEvent::ServerTested {
                            server_id: None,
                            result: Err(format!("{}: {err}", s.server_save_failed)),
                        });
                    }
                });
                self.active_server_id = Some(active_id.clone());
                self.server_test_result = Some(Ok(message.clone()));
                self.status_line = message;
                self.probe_server_health(active_id.clone());
                self.load_server_browse(active_id, None, None);
            }
            InternalEvent::ServerHealthProbed { server_id, report } => {
                let badge = format_server_health_badge_for(&report, self.ytm_language);
                self.server_statuses.insert(server_id.clone(), badge);
                self.server_health.insert(server_id, report);
            }
            InternalEvent::ServerSpeedTestFinished { server_id, report } => {
                self.server_speed_testing.remove(&server_id);
                let s = sonata_runtime::i18n::strings(self.ytm_language);
                let badge = format_server_speed_badge_for(&report, self.ytm_language);
                self.server_statuses
                    .insert(server_id.clone(), badge.clone());
                self.status_line = format!("{}: {badge}", s.speed_test);
                self.server_speed_tests.insert(server_id, report);
            }
            InternalEvent::LocalMusicScanned { req_id, scan } => {
                if req_id != self.local_scan_req_id || !self.config.local_music_enabled {
                    return;
                }
                self.local_scanning = false;
                let track_count = scan.tracks.len();
                let album_count = scan.albums.len();
                self.local_scan = scan;
                self.status_line = sonata_runtime::i18n::fmt_local_scan_summary(
                    self.ytm_language,
                    track_count,
                    album_count,
                );
            }
            InternalEvent::PersonalPlaylistsLoaded(playlists) => {
                sync_personal_playlists_state(
                    &mut self.personal_playlists,
                    self.playlist_id.as_deref(),
                    &mut self.playlist_heading,
                    &mut self.playlist_cover_url,
                    &mut self.playlist_tracks,
                    playlists,
                );
            }
            InternalEvent::StatsDbOpened(db_opt) => {
                self.stats_db = db_opt;
                if self.stats_db.is_some() {
                    self.refresh_listening_stats(self.stats_window);
                } else {
                    self.stats_loading = false;
                }
            }
            InternalEvent::StatsLoaded { window, summary } => {
                if window == self.stats_window {
                    self.stats_summary = summary;
                    self.stats_loading = false;
                }
            }
            InternalEvent::ScrobbleError(err) => {
                self.scrobble_last_error = err;
            }
            InternalEvent::ServerBrowseLoaded {
                req_id,
                server_id,
                folder_path,
                libraries,
                artists,
                albums,
                playlists,
                tracks,
                error,
            } => {
                if req_id != self.server_req_id {
                    return;
                }
                self.server_loading = false;
                self.active_server_id = Some(server_id.clone());
                self.server_current_folder = folder_path;
                let s = sonata_runtime::i18n::strings(self.ytm_language);
                if let Some(err) = error {
                    self.server_statuses
                        .insert(server_id, format!("{}: {err}", s.error_label));
                    self.status_line = format!("{}: {err}", s.server_error);
                    return;
                }
                self.server_statuses
                    .insert(server_id, s.connected_label.to_string());
                self.server_libraries = libraries;
                self.server_artists = artists;
                self.server_albums = albums;
                self.server_playlists = playlists;
                self.server_tracks = tracks;
            }
            InternalEvent::AutomixModelsDownloadFinished(res) => {
                self.automix_downloading = false;
                let s = sonata_runtime::i18n::strings(self.ytm_language);
                match res {
                    Ok(_) => {
                        self.automix_error = None;
                        self.status_line = s.automix_models_downloaded_notice.to_string();
                    }
                    Err(err) => {
                        self.automix_error = Some(err.clone());
                        self.status_line = format!("{}: {err}", s.automix_models_download_failed);
                    }
                }
            }
            InternalEvent::StatusMessage(msg) => {
                self.status_line = msg;
            }
        }
    }

    fn spawn_open_stats_db(&mut self) {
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

    fn refresh_listening_stats(&mut self, window: StatsWindow) {
        self.stats_window = window;
        let Some(db) = self.stats_db.clone() else {
            self.stats_loading = false;
            return;
        };
        self.stats_loading = true;
        let int_tx = self.int_tx.clone();
        tokio::task::spawn_blocking(move || {
            let summary = db.query_summary(window).unwrap_or_default();
            let _ = int_tx.send(InternalEvent::StatsLoaded { window, summary });
        });
    }

    async fn sync_connect_server(&mut self) {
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
                let s = sonata_runtime::i18n::strings(self.ytm_language);
                let safe = sensitive_text(&err.to_string());
                tracing::warn!(client = "desktop", error = %safe, "failed to start Sonata Connect");
                self.connect_error = Some(format!("{}: {safe}", s.connect_start_failed));
            }
        }
    }

    fn refresh_connect_pair_state(&mut self) {
        if let Some(ref mut rx) = self.connect_pair_rx {
            let pending = rx.borrow_and_update().clone();
            self.connect_pending_pair = pending.into_iter().next();
        }
        if let Some(ref handle) = self.connect_handle {
            self.connect_paired_devices = handle.paired_devices();
        }
    }

    fn publish_connect_snapshot(&mut self) {
        let Some(ref handle) = self.connect_handle else {
            return;
        };
        self.connect_paired_devices = handle.paired_devices();
        self.connect_pin = Some(handle.current_pin());
        self.connect_pending_pair = handle.pending_pair_requests().into_iter().next();
        let snapshot = build_connect_snapshot(
            "",
            self.config.effective_connect_device_name(),
            &self.playback,
            self.muted,
            self.playback.loading_track,
            &self.config,
            &self.audio_devices,
            &self.audio_pipeline,
            self.video_mode,
            self.playback_speed,
            self.skip_silence,
        );
        handle.update_state(snapshot);
    }

    async fn handle_connect_command(&mut self, cmd: ConnectCommand) {
        match cmd {
            ConnectCommand::Play => {
                let _ = self.session.send(SessionCommand::SetPaused(false)).await;
            }
            ConnectCommand::Pause => {
                let _ = self.session.send(SessionCommand::SetPaused(true)).await;
            }
            ConnectCommand::Next => {
                let _ = self.session.send(SessionCommand::Next).await;
            }
            ConnectCommand::Prev => {
                let _ = self
                    .session
                    .send(SessionCommand::Previous {
                        restart_if_after_secs: Some(4.0),
                    })
                    .await;
            }
            ConnectCommand::SeekAbsolute { position_secs } => {
                if position_secs.is_finite() {
                    let _ = self
                        .session
                        .send(SessionCommand::SeekAbsolute(position_secs.max(0.0)))
                        .await;
                }
            }
            ConnectCommand::SetVolume { volume } => {
                let clamped = volume.min(100);
                self.muted = false;
                self.playback.volume = clamped;
                self.config.volume = clamped;
                self.config_dirty = true;
                let _ = self.session.send(SessionCommand::SetVolume(clamped)).await;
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
                let Some((filtered, idx)) = filter_transfer_tracks(
                    tracks,
                    start_index,
                    self.config.personal_only_mode,
                    &self.downloaded_track_ids,
                    &local_roots,
                    &self.server_profiles,
                ) else {
                    let s = sonata_runtime::i18n::strings(self.ytm_language);
                    self.status_line = s.connect_handoff_ignored.to_string();
                    return;
                };
                self.pending_connect_seek = filtered
                    .get(idx)
                    .filter(|_| position_secs.is_finite() && position_secs > 0.5)
                    .map(|t| (t.id.clone(), position_secs.max(0.0)));
                let s = sonata_runtime::i18n::strings(self.ytm_language);
                self.status_line = s.connect_queue_adopted.to_string();
                let _ = self
                    .session
                    .send(SessionCommand::PlayQueue {
                        tracks: filtered,
                        start_index: idx,
                        push_history: true,
                    })
                    .await;
            }
            ConnectCommand::SetEqualizer {
                enabled,
                preset,
                bands_db,
            } => {
                let resolved_bands =
                    resolve_connect_eq_bands(&self.config, preset.as_deref(), bands_db.as_deref());
                self.apply_equalizer_command(enabled, resolved_bands, true)
                    .await;
            }
            ConnectCommand::SetNormalization { mode } => {
                if let Some(parsed) = parse_connect_normalization_mode(&mode) {
                    self.apply_normalization_command(parsed).await;
                } else {
                    tracing::debug!(mode = %mode, "ignoring unknown Connect normalization mode");
                }
            }
            ConnectCommand::SetAudioDevice { device } => {
                self.apply_audio_device_command(&device).await;
            }
            ConnectCommand::SetAudioExclusive { enabled } => {
                self.apply_audio_exclusive_command(enabled).await;
            }
        }
    }

    fn spawn_update_check(&mut self) {
        if self.checking_updates {
            return;
        }
        self.checking_updates = true;
        let http = self.http.clone();
        let int_tx = self.int_tx.clone();
        tokio::spawn(async move {
            match sonata_core::updater::check_for_updates_for(
                &http,
                sonata_core::updater::UpdateTarget::Desktop,
                sonata_core::updater::CURRENT_VERSION,
            )
            .await
            {
                Ok(info) => {
                    let _ = int_tx.send(InternalEvent::UpdateChecked(info));
                }
                Err(err) => {
                    let _ = int_tx.send(InternalEvent::UpdateCheckFailed(err.to_string()));
                }
            }
        });
    }

    async fn publish(&mut self, notify_integrations: bool) {
        self.refresh_bit_transparent_dsp();
        self.export_now_playing();
        self.publish_connect_snapshot();
        if self.config_dirty {
            self.config_dirty = false;
            self.save_config_async();
        }

        let scrobble_status = ScrobbleUiStatus {
            lastfm_enabled: self.scrobble_config.lastfm.enabled,
            lastfm_configured: self.scrobble_config.lastfm.is_configured(),
            lastfm_username: self.scrobble_config.lastfm.username.clone(),
            lastfm_api_key: self.scrobble_config.lastfm.api_key.clone(),
            listenbrainz_enabled: self.scrobble_config.listenbrainz.enabled,
            listenbrainz_configured: self.scrobble_config.listenbrainz.is_configured(),
            listenbrainz_username: self.scrobble_config.listenbrainz.username.clone(),
            last_error: self.scrobble_last_error.clone(),
        };

        let automix_status = self.automix_service.models_status();
        let automix_models_downloading = self.automix_downloading || automix_status.downloading;
        let automix_models_ready = !automix_models_downloading && automix_status.ready;
        let automix_models_error = self.automix_error.clone().or(automix_status.last_error);

        self.snapshot_revision = self.snapshot_revision.wrapping_add(1);

        let snap = Arc::new(DesktopSnapshot {
            snapshot_revision: self.snapshot_revision,
            config: self.config.clone(),
            active_nav: self.active_nav.clone(),
            status_line: self.status_line.clone(),
            available_browsers: self.available_browsers.clone(),
            signed_in_browser: self.signed_in_browser.clone(),
            user_profile: self.user_profile.clone(),
            user_avatar_path: self.user_avatar_path.clone(),
            signing_in: self.signing_in,
            sign_in_error: self.sign_in_error.clone(),
            ytm_playlists: self.ytm_playlists.clone(),
            library_albums: self.library_albums.clone(),
            library_artists: self.library_artists.clone(),
            library_extras_loading: self.library_extras_loading,
            home_chips: self.home_chips.clone(),
            active_home_chip: self.active_home_chip.clone(),
            home_shelves: self.home_shelves.clone(),
            home_loading: self.home_loading,
            home_error: self.home_error.clone(),
            explore_shelves: self.explore_shelves.clone(),
            mood_tiles: self.mood_tiles.clone(),
            explore_loading: self.explore_loading,
            mood_page_title: self.mood_page_title.clone(),
            mood_page_shelves: self.mood_page_shelves.clone(),
            mood_page_loading: self.mood_page_loading,
            shelf_detail: self.shelf_detail.clone(),
            radio_shelves: self.radio_shelves.clone(),
            radio_loading: self.radio_loading,
            history_tracks: self.history_tracks.clone(),
            history_loading: self.history_loading,
            last_played_tracks: self.last_played_tracks.clone(),
            recent_searches: self.recent_searches.clone(),
            search_suggestions: self.search_suggestions.clone(),
            search_query: self.search_query.clone(),
            search_results: self.search_results.clone(),
            search_rich: self.search_rich.clone(),
            search_loading: self.search_loading,
            playlist_id: self.playlist_id.clone(),
            playlist_heading: self.playlist_heading.clone(),
            playlist_subtitle: self.playlist_subtitle.clone(),
            playlist_cover_url: self.playlist_cover_url.clone(),
            playlist_editable: self.playlist_editable,
            playlist_tracks: self.playlist_tracks.clone(),
            playlist_loading: self.playlist_loading,
            album_detail: self.album_detail.clone(),
            album_loading: self.album_loading,
            album_error: self.album_error.clone(),
            artist_page: self.artist_page.clone(),
            artist_banner_url: self.artist_banner_url.clone(),
            artist_loading: self.artist_loading,
            artist_error: self.artist_error.clone(),
            liked_track_ids: self.liked_track_ids.clone(),
            queue: self.playback.queue.clone(),
            current_index: self.playback.current_index,
            paused: self.playback.paused,
            muted: self.muted,
            position_secs: self.session.progress().interpolated_position(),
            duration_secs: self.playback.duration_secs,
            volume: self.playback.volume,
            shuffle: self.playback.shuffle,
            repeat: self.playback.repeat,
            autoplay: self.config.autoplay,
            stream_badge: self.playback.stream_badge.clone(),
            upgrading_quality: self.upgrading_quality,
            loading_track: self.playback.loading_track,
            playback_speed: self.playback_speed,
            skip_silence: self.skip_silence,
            bit_transparent_dsp: self.bit_transparent_dsp,
            audio_devices: self.audio_devices.clone(),
            audio_pipeline: self.audio_pipeline.clone(),
            sleep_timer_remaining_secs: self.remaining_sleep_secs(),
            video_mode: self.video_mode,
            video_loading: self.video_loading,
            music_video_candidate: self.music_video_candidate.clone(),
            available_video_qualities: self
                .resolved_music_video
                .as_ref()
                .map(|mv| mv.qualities.clone())
                .unwrap_or_default(),
            lyrics: self.lyrics.clone(),
            lyrics_offset_ms: self.lyrics_offset_ms,
            translated_lyrics: self.translated_lyrics.clone(),
            romanized_lyrics: self.romanized_lyrics.clone(),
            art_path: self.art_path.clone(),
            motion_cover_path: self.motion_cover_path.clone(),
            ambient_rgb: self.ambient_rgb,
            spotify_notice: self.spotify_notice.clone(),
            update_info: self.update_info.clone(),
            checking_updates: self.checking_updates,
            downloaded_tracks: self.downloaded_tracks.clone(),
            downloaded_collections: self.downloaded_collections.clone(),
            downloaded_track_ids: self.downloaded_track_ids.clone(),
            downloading_track_ids: self.downloading_track_ids.clone(),
            downloads_total_bytes: self.downloads_total_bytes,
            discord_status: self.discord_rpc.status(),
            server_profiles: self.server_profiles.clone(),
            server_statuses: self.server_statuses.clone(),
            server_health: self.server_health.clone(),
            server_speed_tests: self.server_speed_tests.clone(),
            server_speed_testing: self.server_speed_testing.clone(),
            active_server_id: self.active_server_id.clone(),
            server_libraries: self.server_libraries.clone(),
            server_artists: self.server_artists.clone(),
            server_albums: self.server_albums.clone(),
            server_playlists: self.server_playlists.clone(),
            server_tracks: self.server_tracks.clone(),
            server_current_folder: self.server_current_folder.clone(),
            server_loading: self.server_loading,
            server_test_result: self.server_test_result.clone(),
            local_scan: self.local_scan.clone(),
            local_scanning: self.local_scanning,
            personal_playlists: self.personal_playlists.clone(),
            scrobble_status,
            stats_window: self.stats_window,
            stats_summary: self.stats_summary.clone(),
            stats_loading: self.stats_loading,
            connect_running: self.connect_handle.is_some(),
            connect_http_port: self.connect_http_port,
            connect_pin: self.connect_pin.clone(),
            connect_paired_devices: self.connect_paired_devices.clone(),
            connect_pending_pair: self.connect_pending_pair.clone(),
            connect_error: self.connect_error.clone(),
            automix_models_ready,
            automix_models_downloading,
            automix_models_total_bytes: automix_status.total_bytes,
            automix_models_error,
            mixing_state: self.mixing_state.clone(),
        });

        if self.window_visible {
            let live_pos = snap.position_secs;
            let _ = self
                .progress_tx
                .send((live_pos, self.playback.duration_secs));
            let _ = self.snap_tx.send(snap.clone());
        }
        let _ = self.mpris_tx.send(MprisUpdate::Sync(snap));

        if notify_integrations {
            let cur = self.playback.current_track();
            let tray_state = TrayState {
                title: cur.map(|t| t.title.clone()),
                artist: cur.map(|t| t.artist.clone()),
                paused: self.playback.paused,
                has_track: cur.is_some(),
                window_visible: self.window_visible,
                language: self.ytm_language,
            };
            if tray_state != self.last_tray_state {
                self.last_tray_state = tray_state.clone();
                if let Some(tray) = &self.tray_handle {
                    tray.update(tray_state).await;
                }
            }
        }
    }

    async fn shutdown(&mut self) {
        self.finalize_listen_stats();
        if let Some(handle) = self.connect_handle.take() {
            handle.shutdown();
        }
        if let Some(addr) = self.hyprland_window.clone() {
            let _ = tokio::time::timeout(
                Duration::from_millis(500),
                hyprland::set_window_opacity(&addr, 1.0),
            )
            .await;
        }
        media::clear_now_playing();
        let final_cfg = self.config.clone();
        match tokio::task::spawn_blocking(move || final_cfg.save()).await {
            Ok(Ok(())) => {}
            Ok(Err(err)) => tracing::warn!(?err, "failed to save desktop config on shutdown"),
            Err(err) => tracing::warn!(?err, "desktop config save task failed on shutdown"),
        }
        if !self.media_tasks.shutdown(Duration::from_secs(2)).await {
            tracing::warn!("desktop media tasks exceeded shutdown timeout and were aborted");
        }
        self.discord_rpc.shutdown().await;
        let report = self.session.shutdown().await;
        if !report.tasks_joined_cleanly {
            tracing::warn!("playback session tasks exceeded shutdown timeout and were aborted");
        }
        if let Some(tray) = self.tray_handle.take() {
            tray.shutdown().await;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use sonata_core::player::PlaybackGeneration;
    use std::time::Instant;

    #[test]
    fn natural_track_end_requires_near_duration() {
        assert!(PlaybackSession::is_natural_track_end(178.0, 180.0));
        assert!(!PlaybackSession::is_natural_track_end(12.0, 180.0));
        assert!(!PlaybackSession::is_natural_track_end(0.0, 0.0));
    }

    #[test]
    fn loading_or_recent_streams_ignore_stale_errors() {
        assert!(PlaybackSession::should_ignore_stale_track_end(
            true,
            None,
            Duration::from_millis(750),
        ));
        assert!(PlaybackSession::should_ignore_stale_track_end(
            false,
            None,
            Duration::from_millis(750),
        ));
        assert!(PlaybackSession::should_ignore_stale_track_end(
            false,
            Some(Instant::now()),
            Duration::from_millis(750),
        ));
    }

    #[test]
    fn one_recovery_attempt_per_play_sequence() {
        assert!(PlaybackSession::should_attempt_recovery(
            None,
            PlaybackGeneration::new(7)
        ));
        assert!(!PlaybackSession::should_attempt_recovery(
            Some(PlaybackGeneration::new(7)),
            PlaybackGeneration::new(7)
        ));
    }

    fn sample_test_snapshot() -> DesktopSnapshot {
        DesktopSnapshot {
            snapshot_revision: 0,
            config: AppConfig::default(),
            active_nav: NavTarget::Home,
            status_line: String::new(),
            available_browsers: Vec::new(),
            signed_in_browser: None,
            user_profile: None,
            user_avatar_path: None,
            signing_in: false,
            sign_in_error: None,
            ytm_playlists: Vec::new(),
            library_albums: Vec::new(),
            library_artists: Vec::new(),
            library_extras_loading: false,
            home_chips: Vec::new(),
            active_home_chip: None,
            home_shelves: Vec::new(),
            home_loading: false,
            home_error: None,
            explore_shelves: Vec::new(),
            mood_tiles: Vec::new(),
            explore_loading: false,
            mood_page_title: String::new(),
            mood_page_shelves: Vec::new(),
            mood_page_loading: false,
            shelf_detail: None,
            radio_shelves: Vec::new(),
            radio_loading: false,
            history_tracks: Vec::new(),
            history_loading: false,
            last_played_tracks: Vec::new(),
            recent_searches: Vec::new(),
            search_suggestions: Vec::new(),
            search_query: String::new(),
            search_results: Vec::new(),
            search_rich: RichSearchResult::default(),
            search_loading: false,
            playlist_id: None,
            playlist_heading: String::new(),
            playlist_subtitle: String::new(),
            playlist_cover_url: None,
            playlist_editable: false,
            playlist_tracks: Vec::new(),
            playlist_loading: false,
            album_detail: None,
            album_loading: false,
            album_error: None,
            artist_page: None,
            artist_banner_url: None,
            artist_loading: false,
            artist_error: None,
            liked_track_ids: HashSet::new(),
            queue: Vec::new(),
            current_index: None,
            paused: true,
            muted: false,
            position_secs: 0.0,
            duration_secs: 0.0,
            volume: 80,
            shuffle: false,
            repeat: sonata_core::player::RepeatMode::Off,
            autoplay: true,
            stream_badge: String::new(),
            upgrading_quality: false,
            loading_track: false,
            playback_speed: 1.0,
            skip_silence: false,
            bit_transparent_dsp: true,
            audio_devices: Vec::new(),
            audio_pipeline: AudioPipelineTelemetry::default(),
            sleep_timer_remaining_secs: None,
            video_mode: false,
            video_loading: false,
            music_video_candidate: None,
            available_video_qualities: Vec::new(),
            lyrics: LyricsState::Idle,
            lyrics_offset_ms: 0,
            translated_lyrics: None,
            romanized_lyrics: None,
            art_path: None,
            motion_cover_path: None,
            ambient_rgb: (0, 0, 0),
            spotify_notice: None,
            update_info: None,
            checking_updates: false,
            downloaded_tracks: Vec::new(),
            downloaded_collections: Vec::new(),
            downloaded_track_ids: HashSet::new(),
            downloading_track_ids: HashSet::new(),
            downloads_total_bytes: 0,
            discord_status: DiscordRpcStatus::Disconnected,
            server_profiles: Vec::new(),
            server_statuses: HashMap::new(),
            server_health: HashMap::new(),
            server_speed_tests: HashMap::new(),
            server_speed_testing: HashSet::new(),
            active_server_id: None,
            server_libraries: Vec::new(),
            server_artists: Vec::new(),
            server_albums: Vec::new(),
            server_playlists: Vec::new(),
            server_tracks: Vec::new(),
            server_current_folder: None,
            server_loading: false,
            server_test_result: None,
            local_scan: LocalScanResult::default(),
            local_scanning: false,
            personal_playlists: Vec::new(),
            scrobble_status: ScrobbleUiStatus::default(),
            stats_window: StatsWindow::Week,
            stats_summary: StatsSummary::default(),
            stats_loading: false,
            connect_running: false,
            connect_http_port: None,
            connect_pin: None,
            connect_paired_devices: Vec::new(),
            connect_pending_pair: None,
            connect_error: None,
            automix_models_ready: false,
            automix_models_downloading: false,
            automix_models_total_bytes: 0,
            automix_models_error: None,
            mixing_state: None,
        }
    }

    #[test]
    fn shutdown_sync_receives_ack_without_polling() {
        let (cmd_tx, mut cmd_rx) = mpsc::unbounded_channel();
        let (_win_tx, _win_rx) = mpsc::unbounded_channel::<UiWindowCmd>();
        let (_snap_tx, snap_rx) = watch::channel(Arc::new(sample_test_snapshot()));
        let (_progress_tx, progress_rx) = watch::channel((0.0_f64, 0.0_f64));
        let handle = BackendHandle {
            cmd_tx,
            snap_rx,
            progress_rx,
        };
        let responder = std::thread::spawn(move || {
            if let Some(BackendCmd::Shutdown(done)) = cmd_rx.blocking_recv() {
                let _ = done.try_send(());
            }
        });
        handle.shutdown_sync();
        responder.join().expect("responder joined");
    }

    fn sample_track(id: &str) -> Track {
        Track {
            id: id.to_string(),
            title: format!("Track {id}"),
            artist: "Artist".to_string(),
            album: "Album".to_string(),
            album_id: None,
            duration_secs: Some(180),
            thumbnail_url: None,
            liked: false,
            set_video_id: None,
            audio_badge: None,
            is_explicit: false,
            source: sonata_core::providers::ProviderSource::YouTubeMusic,
        }
    }

    #[test]
    fn personal_only_play_tracks_remaps_start_index_after_filtering() {
        let t1 = sample_track("ytm_1");
        let t2 = sample_track("ytm_2");
        let t3 = sample_track("local:song_a");
        let t4 = sample_track("ytm_dl");
        let mut downloaded = HashSet::new();
        downloaded.insert("ytm_dl".to_string());

        let (filtered, idx) =
            filter_playable_tracks_for_mode(vec![t1, t2, t3, t4], 3, true, &downloaded)
                .expect("downloaded track should remain playable");
        assert_eq!(filtered.len(), 2);
        assert_eq!(idx, 1);
        assert_eq!(filtered[idx].id, "ytm_dl");
    }

    #[test]
    fn personal_only_play_tracks_rejects_clicked_streaming_track() {
        let t1 = sample_track("ytm_1");
        let t2 = sample_track("local:song_a");
        let err = filter_playable_tracks_for_mode(vec![t1, t2], 0, true, &HashSet::new())
            .expect_err("streaming click should be rejected");
        assert!(err.contains("Personal Only Mode"));
    }

    fn sample_server_profile(id: &str, name: &str, enabled: bool) -> ServerProfile {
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
    fn upsert_server_profile_preserves_concurrent_changes() {
        let mut profiles = vec![
            sample_server_profile("s1", "Server 1", true),
            sample_server_profile("s2", "Server 2", false),
        ];
        // Concurrent toggle disabled s2; saving s1 must keep s2 disabled.
        upsert_server_profile(
            &mut profiles,
            sample_server_profile("s1", "Server 1 Renamed", true),
        );
        assert_eq!(profiles.len(), 2);
        assert_eq!(profiles[0].name, "Server 1 Renamed");
        assert!(!profiles[1].enabled);

        upsert_server_profile(&mut profiles, sample_server_profile("s3", "Server 3", true));
        assert_eq!(profiles.len(), 3);
    }

    #[test]
    fn equalizer_and_normalization_updates_respect_persist_and_sanitization() {
        let mut cfg = AppConfig::default();
        let mut dirty = false;
        let mut status = "Ready".to_string();

        let live_bands = apply_equalizer_state(
            &mut cfg,
            &mut dirty,
            &mut status,
            sonata_runtime::i18n::AppLanguage::En,
            true,
            [18.0, -15.0, f32::NAN, 1.5, 0.0],
            false,
        );
        assert!(cfg.eq_enabled);
        assert_eq!(live_bands, [12.0, -12.0, 0.0, 1.5, 0.0]);
        assert_eq!(cfg.eq_bands_db, [12.0, -12.0, 0.0, 1.5, 0.0]);
        assert!(
            !dirty,
            "live slider drag (persist: false) must not mark config dirty"
        );
        assert_eq!(status, "Ready");

        let committed_bands = apply_equalizer_state(
            &mut cfg,
            &mut dirty,
            &mut status,
            sonata_runtime::i18n::AppLanguage::En,
            true,
            [4.5, 2.5, 0.0, 0.5, 1.0],
            true,
        );
        assert_eq!(committed_bands, [4.5, 2.5, 0.0, 0.5, 1.0]);
        assert!(dirty, "persist: true must mark config dirty");
        assert!(status.contains("Equalizer"));
        assert!(status.contains("Bass Boost"));

        dirty = false;
        apply_normalization_state(
            &mut cfg,
            &mut dirty,
            &mut status,
            sonata_runtime::i18n::AppLanguage::En,
            NormalizationMode::Dynamic,
        );
        assert_eq!(cfg.normalization_mode, NormalizationMode::Dynamic);
        assert!(dirty);
        assert!(status.contains("Dynamic"));
    }

    #[test]
    fn bit_transparent_dsp_tracks_video_mode_and_active_stages() {
        let mut cfg = AppConfig::default();
        assert!(compute_bit_transparent_dsp(&cfg, false, 1.0));
        assert!(compute_bit_transparent_dsp(&cfg, true, 1.0));

        // Video mode bypasses Skip Silence only.
        cfg.skip_silence = true;
        assert!(!compute_bit_transparent_dsp(&cfg, false, 1.0));
        assert!(compute_bit_transparent_dsp(&cfg, true, 1.0));

        // EQ with non-flat bands remains active in Video Mode.
        cfg.eq_enabled = true;
        cfg.eq_bands_db = [2.0, 0.0, 0.0, 0.0, 0.0];
        assert!(!compute_bit_transparent_dsp(&cfg, true, 1.0));

        // Flat EQ curve does not break bit transparency.
        cfg.eq_bands_db = [0.0; EQ_BAND_COUNT];
        assert!(compute_bit_transparent_dsp(&cfg, true, 1.0));
        assert!(!compute_bit_transparent_dsp(&cfg, false, 1.0));

        // Normalization remains active in Video Mode.
        cfg.normalization_mode = NormalizationMode::ReplayGainTrack;
        assert!(!compute_bit_transparent_dsp(&cfg, true, 1.0));

        // Exclusive Mode bypasses crossfade so bit-transparent detection holds.
        cfg.eq_enabled = false;
        cfg.skip_silence = false;
        cfg.normalization_mode = NormalizationMode::Off;
        cfg.crossfade_secs = 4;
        cfg.audio_exclusive = false;
        assert!(!compute_bit_transparent_dsp(&cfg, false, 1.0));
        cfg.audio_exclusive = true;
        assert!(compute_bit_transparent_dsp(&cfg, false, 1.0));
    }

    #[test]
    fn custom_eq_presets_save_delete_and_protect_builtins() {
        let mut cfg = AppConfig::default();
        let mut status = String::new();
        let lang = sonata_runtime::i18n::AppLanguage::En;

        // Reserved built-in names must be rejected.
        assert!(!save_custom_eq_preset_state(
            &mut cfg,
            &mut status,
            lang,
            "Bass Boost",
            [3.0, 1.0, 0.0, 0.0, 0.0],
        ));
        assert!(cfg.custom_eq_presets.is_empty());
        assert!(status.contains("Invalid") || status.contains("reserved"));

        // Saving a valid custom preset clamps out-of-range gains and trims the name.
        assert!(save_custom_eq_preset_state(
            &mut cfg,
            &mut status,
            lang,
            "  Desk Studio  ",
            [18.0, 2.0, -1.5, 0.0, -20.0],
        ));
        assert_eq!(cfg.custom_eq_presets.len(), 1);
        assert_eq!(cfg.custom_eq_presets[0].name, "Desk Studio");
        assert_eq!(
            cfg.custom_eq_presets[0].bands_db,
            [12.0, 2.0, -1.5, 0.0, -12.0]
        );
        assert!(status.contains("Desk Studio"));

        // Bind a device to the custom preset, then verify deletion prunes the binding.
        assert!(set_device_eq_profile_state(
            &mut cfg,
            &mut status,
            lang,
            "pipewire/desk-dac",
            Some("desk studio"),
        ));
        assert_eq!(
            cfg.device_eq_profiles
                .get("pipewire/desk-dac")
                .map(String::as_str),
            Some("Desk Studio")
        );

        // Built-in preset cannot be deleted.
        assert!(!delete_custom_eq_preset_state(
            &mut cfg,
            &mut status,
            lang,
            "Flat"
        ));
        assert!(status.contains("Built-in"));

        assert!(delete_custom_eq_preset_state(
            &mut cfg,
            &mut status,
            lang,
            "Desk Studio",
        ));
        assert!(cfg.custom_eq_presets.is_empty());
        assert!(!cfg.device_eq_profiles.contains_key("pipewire/desk-dac"));
    }

    #[test]
    fn device_auto_eq_switches_on_device_change_and_deduplicates_same_device() {
        let mut cfg = AppConfig::default();
        let mut last_device: Option<String> = None;
        let mut status = String::new();
        let lang = sonata_runtime::i18n::AppLanguage::En;

        assert!(save_custom_eq_preset_state(
            &mut cfg,
            &mut status,
            lang,
            "Headphones",
            [3.5, 1.5, 0.0, 1.0, 2.5],
        ));
        assert!(set_device_eq_profile_state(
            &mut cfg,
            &mut status,
            lang,
            "pipewire/headphones",
            Some("Headphones"),
        ));
        assert!(set_device_eq_profile_state(
            &mut cfg,
            &mut status,
            lang,
            "alsa/speakers",
            Some("Flat"),
        ));

        // First visit to headphones applies custom preset and enables EQ.
        let first = resolve_and_apply_device_auto_eq(
            &mut cfg,
            &mut last_device,
            &mut status,
            lang,
            "pipewire/headphones",
        );
        assert_eq!(first, Some((true, [3.5, 1.5, 0.0, 1.0, 2.5])));
        assert!(cfg.eq_enabled);
        assert_eq!(last_device.as_deref(), Some("pipewire/headphones"));
        assert!(status.contains("Headphones"));

        // Manual slider edit must not be overwritten by duplicate events for the same device.
        cfg.eq_bands_db = [6.0, 0.0, 0.0, 0.0, 0.0];
        let dup = resolve_and_apply_device_auto_eq(
            &mut cfg,
            &mut last_device,
            &mut status,
            lang,
            "pipewire/headphones",
        );
        assert_eq!(dup, None);
        assert_eq!(cfg.eq_bands_db, [6.0, 0.0, 0.0, 0.0, 0.0]);

        // Switching to a device bound to Flat disables EQ.
        let speakers = resolve_and_apply_device_auto_eq(
            &mut cfg,
            &mut last_device,
            &mut status,
            lang,
            "alsa/speakers",
        );
        assert_eq!(speakers, Some((false, [0.0; EQ_BAND_COUNT])));
        assert!(!cfg.eq_enabled);

        // Switching to an unbound device leaves EQ as-is while still advancing last_device,
        // so returning to headphones re-applies Headphones.
        let unbound =
            resolve_and_apply_device_auto_eq(&mut cfg, &mut last_device, &mut status, lang, "auto");
        assert_eq!(unbound, None);
        assert_eq!(last_device.as_deref(), Some("auto"));

        let back = resolve_and_apply_device_auto_eq(
            &mut cfg,
            &mut last_device,
            &mut status,
            lang,
            "pipewire/headphones",
        );
        assert_eq!(back, Some((true, [3.5, 1.5, 0.0, 1.0, 2.5])));

        // Disabling Auto-EQ resets deduplication and suppresses automatic switching.
        set_device_auto_eq_enabled_state(&mut cfg, &mut last_device, &mut status, lang, false);
        assert!(!cfg.device_auto_eq_enabled);
        assert_eq!(last_device, None);
        assert_eq!(
            resolve_and_apply_device_auto_eq(
                &mut cfg,
                &mut last_device,
                &mut status,
                lang,
                "alsa/speakers",
            ),
            None
        );
    }

    #[test]
    fn lyrics_offset_update_steps_sets_clamps_persists_and_resets() {
        let tmp = std::env::temp_dir().join(format!(
            "sonata_desktop_lyric_offset_test_{}.db",
            std::process::id()
        ));
        let _ = std::fs::remove_file(&tmp);
        let db = CacheDb::open_at(&tmp).expect("open test CacheDb");
        let mut status = String::new();
        let lang = sonata_runtime::i18n::AppLanguage::En;

        // Idle track stays at 0 and writes nothing.
        assert_eq!(
            apply_lyrics_offset_update(
                Some(&db),
                None,
                false,
                LyricsOffsetAction::Step {
                    current_ms: 200,
                    delta_ms: 100
                },
                &mut status,
                lang
            ),
            0
        );

        // Step +100ms twice from 0 -> +200ms.
        let step1 = apply_lyrics_offset_update(
            Some(&db),
            Some("test-track-1"),
            false,
            LyricsOffsetAction::Step {
                current_ms: 0,
                delta_ms: 100,
            },
            &mut status,
            lang,
        );
        assert_eq!(step1, 100);
        assert!(status.contains("Lyrics sync offset updated"));
        assert!(status.contains("+0.1s"));
        assert_eq!(db.get_lyric_offset_ms("test-track-1"), 100);

        let step2 = apply_lyrics_offset_update(
            Some(&db),
            Some("test-track-1"),
            false,
            LyricsOffsetAction::Step {
                current_ms: step1,
                delta_ms: 100,
            },
            &mut status,
            lang,
        );
        assert_eq!(step2, 200);
        assert_eq!(db.get_lyric_offset_ms("test-track-1"), 200);

        // SetLyricsOffset clamps to [-5000, +5000].
        let clamped_hi = apply_lyrics_offset_update(
            Some(&db),
            Some("test-track-1"),
            false,
            LyricsOffsetAction::Set(9_500),
            &mut status,
            lang,
        );
        assert_eq!(clamped_hi, sonata_core::cache::MAX_LYRIC_OFFSET_MS);
        assert_eq!(
            db.get_lyric_offset_ms("test-track-1"),
            sonata_core::cache::MAX_LYRIC_OFFSET_MS
        );

        let clamped_lo = apply_lyrics_offset_update(
            Some(&db),
            Some("test-track-1"),
            false,
            LyricsOffsetAction::Set(-9_500),
            &mut status,
            lang,
        );
        assert_eq!(clamped_lo, sonata_core::cache::MIN_LYRIC_OFFSET_MS);
        assert_eq!(
            db.get_lyric_offset_ms("test-track-1"),
            sonata_core::cache::MIN_LYRIC_OFFSET_MS
        );

        // Video mode uses an isolated storage key.
        let video_offset = apply_lyrics_offset_update(
            Some(&db),
            Some("test-track-1"),
            true,
            LyricsOffsetAction::Set(-300),
            &mut status,
            lang,
        );
        assert_eq!(video_offset, -300);
        assert_eq!(
            db.get_lyric_offset_ms(&lyric_offset_storage_key("test-track-1", true)),
            -300
        );
        assert_eq!(
            db.get_lyric_offset_ms("test-track-1"),
            sonata_core::cache::MIN_LYRIC_OFFSET_MS
        );

        // Reset to 0 updates status line to reset message and clears row.
        let reset = apply_lyrics_offset_update(
            Some(&db),
            Some("test-track-1"),
            false,
            LyricsOffsetAction::Set(0),
            &mut status,
            lang,
        );
        assert_eq!(reset, 0);
        assert_eq!(status, "Lyrics sync offset reset");
        assert_eq!(db.get_lyric_offset_ms("test-track-1"), 0);
        assert_eq!(
            db.get_lyric_offset_ms(&lyric_offset_storage_key("test-track-1", true)),
            -300
        );

        drop(db);
        let _ = std::fs::remove_file(&tmp);
        let _ = std::fs::remove_file(format!("{}-wal", tmp.display()));
        let _ = std::fs::remove_file(format!("{}-shm", tmp.display()));
    }

    #[test]
    fn save_queue_as_playlist_validates_queue_and_name_in_all_languages() {
        let track = sample_track("test-track-1");
        for lang in [
            sonata_runtime::i18n::AppLanguage::En,
            sonata_runtime::i18n::AppLanguage::Tr,
            sonata_runtime::i18n::AppLanguage::Ru,
        ] {
            let s = sonata_runtime::i18n::strings(lang);
            let empty_queue_err = validate_save_queue_as_playlist(&[], "My Queue", lang)
                .expect_err("empty queue must fail");
            assert_eq!(empty_queue_err, s.queue_save_empty_err);

            let empty_name_err =
                validate_save_queue_as_playlist(std::slice::from_ref(&track), "   ", lang)
                    .expect_err("blank name must fail");
            assert_eq!(empty_name_err, s.queue_save_name_empty_err);
        }

        let tracks = vec![sample_track("test-track-1"), sample_track("test-track-2")];
        let (clean, saved_tracks) = validate_save_queue_as_playlist(
            &tracks,
            "  Late Night Mix  ",
            sonata_runtime::i18n::AppLanguage::En,
        )
        .expect("valid queue and name");
        assert_eq!(clean, "Late Night Mix");
        assert_eq!(saved_tracks.len(), 2);
        assert_eq!(saved_tracks[0].id, "test-track-1");
        assert_eq!(saved_tracks[1].id, "test-track-2");
    }

    #[test]
    fn personal_playlist_import_dedup_and_export_syncs_open_playlist_state() {
        let nanos = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0);
        let root = std::env::temp_dir().join(format!(
            "sonata_desktop_pl_io_{}_{}",
            std::process::id(),
            nanos
        ));
        let paths = sonata_core::paths::CorePaths::new(root.join("config"), root.join("cache"));
        let store = sonata_core::playlists::PersonalPlaylistStore::new(&paths);

        let mut t1 = sample_track("test-track-1");
        t1.title = "Signal".to_string();
        t1.artist = "Test Artist".to_string();
        let mut t1_dup = sample_track("test-track-2");
        t1_dup.title = "Signal (Official Audio)".to_string();
        t1_dup.artist = "Test Artist".to_string();
        let mut t2 = sample_track("test-track-3");
        t2.title = "Echo".to_string();
        t2.artist = "Other Artist".to_string();

        let m3u8 = sonata_core::playlists::export_playlist_m3u8("Road Mix", &[t1, t1_dup, t2]);
        let imported = store
            .import_content(&m3u8, "Fallback")
            .expect("import playlist");
        assert_eq!(imported.name, "Road Mix");
        assert_eq!(imported.tracks.len(), 3);

        let mut personal_playlists = store.list().expect("list");
        let mut heading = String::new();
        let mut cover = None;
        let mut open_tracks = Vec::new();
        let initial = personal_playlists.clone();
        sync_personal_playlists_state(
            &mut personal_playlists,
            Some(&imported.id),
            &mut heading,
            &mut cover,
            &mut open_tracks,
            initial,
        );
        assert_eq!(heading, "Road Mix");
        assert_eq!(open_tracks.len(), 3);

        let (deduped, removed) = store.deduplicate(&imported.id).expect("dedup");
        assert_eq!(removed, 1);
        assert_eq!(deduped.tracks.len(), 2);

        let reloaded = store.list().expect("list after dedup");
        sync_personal_playlists_state(
            &mut personal_playlists,
            Some(&imported.id),
            &mut heading,
            &mut cover,
            &mut open_tracks,
            reloaded,
        );
        assert_eq!(open_tracks.len(), 2);
        assert_eq!(personal_playlists[0].tracks.len(), 2);

        let en_removed = format_dedup_status(
            sonata_runtime::i18n::AppLanguage::En,
            &deduped.name,
            removed,
        );
        assert!(en_removed.contains("Removed duplicate tracks"));
        assert!(en_removed.contains("Road Mix"));
        assert_eq!(
            format_dedup_status(sonata_runtime::i18n::AppLanguage::En, &deduped.name, 0),
            "No duplicate tracks found"
        );

        let export_dir = root.join("exports");
        let json_path = store
            .export_to_file(&deduped.name, &open_tracks, "json", &export_dir)
            .expect("export json");
        assert!(json_path.exists());
        let m3u_path = store
            .export_to_file(&deduped.name, &open_tracks, "m3u8", &export_dir)
            .expect("export m3u8");
        assert!(m3u_path.exists());

        let _ = std::fs::remove_dir_all(&root);
    }

    #[derive(Debug, Clone, PartialEq)]
    enum RecordedDriverCall {
        Equalizer {
            enabled: bool,
            bands_db: [f32; EQ_BAND_COUNT],
        },
        NormalizationMode(NormalizationMode),
        AudioDevice(String),
        AudioExclusive(bool),
    }

    struct RecordingAudioDriver {
        calls: Arc<std::sync::Mutex<Vec<RecordedDriverCall>>>,
    }

    impl RecordingAudioDriver {
        fn new() -> (Self, Arc<std::sync::Mutex<Vec<RecordedDriverCall>>>) {
            let calls = Arc::new(std::sync::Mutex::new(Vec::new()));
            (
                Self {
                    calls: calls.clone(),
                },
                calls,
            )
        }
    }

    impl PlaybackAudioDriver for RecordingAudioDriver {
        fn load_stream(&self, _stream: &sonata_core::providers::hifi::ResolvedStream) {}
        fn load_stream_at(
            &self,
            _stream: &sonata_core::providers::hifi::ResolvedStream,
            _start_secs: f64,
        ) {
        }
        fn stop(&self) {}
        fn set_paused(&self, _paused: bool) {}
        fn seek_absolute(&self, _secs: f64) {}
        fn set_volume(&self, _volume: u8) {}
        fn set_equalizer(&self, enabled: bool, bands_db: [f32; EQ_BAND_COUNT]) {
            self.calls
                .lock()
                .expect("driver calls lock")
                .push(RecordedDriverCall::Equalizer { enabled, bands_db });
        }
        fn set_normalization_mode(&self, mode: NormalizationMode) {
            self.calls
                .lock()
                .expect("driver calls lock")
                .push(RecordedDriverCall::NormalizationMode(mode));
        }
        fn set_audio_device(&self, device: &str) {
            self.calls
                .lock()
                .expect("driver calls lock")
                .push(RecordedDriverCall::AudioDevice(device.to_string()));
        }
        fn set_audio_exclusive(&self, enabled: bool) {
            self.calls
                .lock()
                .expect("driver calls lock")
                .push(RecordedDriverCall::AudioExclusive(enabled));
        }
        fn shutdown(&self) -> std::pin::Pin<Box<dyn std::future::Future<Output = ()> + Send + '_>> {
            Box::pin(async {})
        }
    }

    fn build_test_engine(
        config: AppConfig,
    ) -> (
        BackendEngine,
        Arc<std::sync::Mutex<Vec<RecordedDriverCall>>>,
        PathBuf,
    ) {
        let nanos = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0);
        let root = std::env::temp_dir().join(format!(
            "sonata_desktop_connect_test_{}_{}",
            std::process::id(),
            nanos
        ));
        let paths = CorePaths::new(root.join("config"), root.join("cache"));
        let http = build_http_client();
        let cookies = ExtractedCookies::default();
        let ytm = YtMusicClient::new(http.clone(), cookies.clone());
        let resolver = LinuxStreamResolver::with_profile(
            http.clone(),
            ytm.clone(),
            cookies.clone(),
            None,
            paths.clone(),
            linux_resolver_profile(&config),
        );
        let (driver, calls) = RecordingAudioDriver::new();
        let (_mpv_tx, mpv_rx) = mpsc::channel(8);
        let session_cfg = PlaybackSessionConfig::for_client("desktop-test");
        let PlaybackSession {
            handle: session, ..
        } = PlaybackSession::spawn(
            session_cfg,
            Arc::new(driver),
            Arc::new(resolver.clone()) as Arc<dyn PlaybackStreamSource>,
            mpv_rx,
        );
        let (int_tx, _int_rx) = mpsc::unbounded_channel();
        let (snap_tx, _snap_rx) = watch::channel(Arc::new(sample_test_snapshot()));
        let (progress_tx, _progress_rx) = watch::channel((0.0_f64, 0.0_f64));
        let (mpris_tx, _mpris_rx) = mpsc::unbounded_channel();
        let (win_tx, _win_rx) = mpsc::unbounded_channel();
        let discord_rpc = DiscordRpcHandle::spawn_with_socket_discovery(
            sonata_runtime::discord::DiscordConfig {
                enabled: false,
                ..Default::default()
            },
            Vec::new,
        );

        let automix_service = AutomixService::new(paths.automix_models_dir(), None);
        let engine = BackendEngine {
            config: config.clone(),
            paths,
            cache_limit_bytes: Arc::new(AtomicU64::new(0)),
            http: http.clone(),
            cookies,
            ytm,
            ytm_language: config.language,
            resolver,
            cache_db: None,
            session,
            int_tx,
            snap_tx,
            snapshot_revision: 0,
            progress_tx,
            mpris_tx,
            win_tx,
            tray_handle: None,
            last_tray_state: TrayState::default(),
            window_visible: true,
            ui_compact: false,
            deferred_media_play_seq: None,
            hyprland_window: None,
            active_nav: NavTarget::Home,
            status_line: String::new(),
            available_browsers: Vec::new(),
            signed_in_browser: None,
            user_profile: None,
            user_avatar_path: None,
            signing_in: false,
            sign_in_error: None,
            auth_req_id: 0,
            ytm_playlists: Vec::new(),
            library_albums: Vec::new(),
            library_artists: Vec::new(),
            library_extras_loading: false,
            home_chips: Vec::new(),
            active_home_chip: None,
            home_shelves: Vec::new(),
            home_loading: false,
            home_error: None,
            explore_shelves: Vec::new(),
            mood_tiles: Vec::new(),
            explore_loading: false,
            mood_page_title: String::new(),
            mood_page_shelves: Vec::new(),
            mood_page_loading: false,
            shelf_detail: None,
            radio_shelves: Vec::new(),
            radio_loading: false,
            history_tracks: Vec::new(),
            history_loading: false,
            last_played_tracks: Vec::new(),
            recent_searches: Vec::new(),
            search_suggestions: Vec::new(),
            search_query: String::new(),
            search_results: Vec::new(),
            search_rich: RichSearchResult::default(),
            search_loading: false,
            playlist_id: None,
            playlist_heading: String::new(),
            playlist_subtitle: String::new(),
            playlist_cover_url: None,
            playlist_editable: false,
            playlist_tracks: Vec::new(),
            playlist_loading: false,
            active_queue_playlist_id: None,
            prefetched_autoplay_seed: None,
            prefetched_autoplay_tracks: Vec::new(),
            album_detail: None,
            album_loading: false,
            album_error: None,
            artist_page: None,
            artist_banner_url: None,
            artist_loading: false,
            artist_error: None,
            liked_track_ids: HashSet::new(),
            playback: PlaybackState::new(config.volume),
            muted: false,
            lyrics: LyricsState::Idle,
            lyrics_offset_ms: 0,
            art_path: None,
            motion_cover_path: None,
            ambient_rgb: (0, 0, 0),
            spotify_notice: None,
            update_info: None,
            checking_updates: false,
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
            media_tasks: PlaybackTaskSet::default(),
            upgrading_quality: false,
            cover_started_play_seq: None,
            config_dirty: false,
            last_exported_state: None,
            last_lyrics_export_key: None,
            playback_speed: 1.0,
            skip_silence: config.skip_silence,
            bit_transparent_dsp: true,
            audio_devices: vec![
                AudioOutputDevice {
                    name: "auto".to_string(),
                    description: "System Default".to_string(),
                },
                AudioOutputDevice {
                    name: "alsa/hw:1,0".to_string(),
                    description: "Test USB DAC".to_string(),
                },
            ],
            audio_pipeline: initial_audio_pipeline(&config),
            mixing_state: None,
            last_auto_eq_device: None,
            sleep_timer_deadline: None,
            video_mode: false,
            video_loading: false,
            music_video_candidate: None,
            resolved_music_video: None,
            audio_stream_badge_backup: None,
            translated_lyrics: None,
            romanized_lyrics: None,
            discord_rpc,
            download_store: None,
            downloaded_tracks: Vec::new(),
            downloaded_collections: Vec::new(),
            downloaded_track_ids: HashSet::new(),
            downloading_track_ids: HashSet::new(),
            downloads_total_bytes: 0,
            server_client: ServerClient::new(http),
            server_profiles: Vec::new(),
            server_statuses: HashMap::new(),
            server_health: HashMap::new(),
            server_speed_tests: HashMap::new(),
            server_speed_testing: HashSet::new(),
            active_server_id: None,
            server_libraries: Vec::new(),
            server_artists: Vec::new(),
            server_albums: Vec::new(),
            server_playlists: Vec::new(),
            server_tracks: Vec::new(),
            server_current_folder: None,
            server_loading: false,
            server_req_id: 0,
            server_test_result: None,
            local_scan: LocalScanResult::default(),
            local_scanning: false,
            local_scan_req_id: 0,
            personal_playlists: Vec::new(),
            scrobble_config: ScrobbleConfig::default(),
            scrobble_client: ScrobbleClient::new(),
            scrobble_tracker: None,
            scrobble_last_error: None,
            active_listen_session: None,
            stats_db: None,
            stats_window: StatsWindow::Week,
            stats_summary: StatsSummary::default(),
            stats_loading: false,
            connect_handle: None,
            connect_cmd_rx: None,
            connect_pair_rx: None,
            connect_pin: None,
            connect_http_port: None,
            connect_paired_devices: Vec::new(),
            connect_pending_pair: None,
            connect_error: None,
            pending_connect_seek: None,
            automix_service,
            automix_downloading: false,
            automix_error: None,
            suppress_config_save: true,
        };
        (engine, calls, root)
    }

    #[test]
    fn resolve_connect_eq_bands_supports_presets_custom_and_raw_bands() {
        let mut cfg = AppConfig {
            eq_bands_db: [1.0, 2.0, 0.0, -1.0, 0.5],
            ..Default::default()
        };
        cfg.upsert_custom_eq_preset("Studio Test", [3.0, 1.5, 0.0, -0.5, 2.0]);

        assert_eq!(
            resolve_connect_eq_bands(&cfg, Some("Bass Boost"), None),
            [4.5, 2.5, 0.0, 0.5, 1.0]
        );
        assert_eq!(
            resolve_connect_eq_bands(&cfg, Some("studio test"), None),
            [3.0, 1.5, 0.0, -0.5, 2.0]
        );
        assert_eq!(
            resolve_connect_eq_bands(&cfg, None, Some(&[18.0, -15.0, f32::NAN, 1.5])),
            [12.0, -12.0, 0.0, 1.5, 0.0]
        );
        assert_eq!(
            resolve_connect_eq_bands(&cfg, None, None),
            [1.0, 2.0, 0.0, -1.0, 0.5]
        );
    }

    #[test]
    fn handle_connect_command_applies_audio_controls_and_forwards_to_session() {
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .expect("test tokio runtime");

        rt.block_on(async {
            let mut cfg = AppConfig::default();
            cfg.upsert_custom_eq_preset("Warm Test", [2.5, 1.0, 0.0, -0.5, -1.0]);
            cfg.set_device_eq_profile("alsa/hw:1,0", Some("Warm Test"));
            let (mut engine, calls, root) = build_test_engine(cfg);

            // 1. SetEqualizer with built-in preset.
            engine
                .handle_connect_command(ConnectCommand::SetEqualizer {
                    enabled: true,
                    preset: Some("Bass Boost".to_string()),
                    bands_db: None,
                })
                .await;
            assert!(engine.config.eq_enabled);
            assert_eq!(engine.config.eq_bands_db, [4.5, 2.5, 0.0, 0.5, 1.0]);
            assert!(engine.config_dirty);
            assert!(!engine.bit_transparent_dsp);
            assert!(engine.status_line.contains("Bass Boost"));

            // 2. SetEqualizer disabling EQ keeps curve and restores bit transparency.
            engine
                .handle_connect_command(ConnectCommand::SetEqualizer {
                    enabled: false,
                    preset: None,
                    bands_db: None,
                })
                .await;
            assert!(!engine.config.eq_enabled);
            assert_eq!(engine.config.eq_bands_db, [4.5, 2.5, 0.0, 0.5, 1.0]);
            assert!(engine.bit_transparent_dsp);

            // 3. SetNormalization valid & invalid values.
            engine
                .handle_connect_command(ConnectCommand::SetNormalization {
                    mode: "replaygain_album".to_string(),
                })
                .await;
            assert_eq!(
                engine.config.normalization_mode,
                NormalizationMode::ReplayGainAlbum
            );
            assert!(!engine.bit_transparent_dsp);
            assert!(engine.status_line.contains("ReplayGain"));

            engine
                .handle_connect_command(ConnectCommand::SetNormalization {
                    mode: "not_a_real_mode".to_string(),
                })
                .await;
            assert_eq!(
                engine.config.normalization_mode,
                NormalizationMode::ReplayGainAlbum
            );

            // 4. SetAudioExclusive updates config, pipeline, and localized status line.
            engine
                .handle_connect_command(ConnectCommand::SetAudioExclusive { enabled: true })
                .await;
            assert!(engine.config.audio_exclusive);
            assert!(engine.audio_pipeline.audio_exclusive);
            assert!(engine.status_line.contains("Exclusive Mode"));
            assert!(engine.status_line.contains("Enabled"));

            // 5. SetAudioDevice updates config, pipeline, and triggers per-device Auto-EQ.
            engine
                .handle_connect_command(ConnectCommand::SetAudioDevice {
                    device: "alsa/hw:1,0".to_string(),
                })
                .await;
            assert_eq!(engine.config.audio_device, "alsa/hw:1,0");
            assert_eq!(engine.audio_pipeline.configured_device, "alsa/hw:1,0");
            assert!(engine.audio_pipeline.exclusive_supported);
            assert!(engine.config.eq_enabled);
            assert_eq!(engine.config.eq_bands_db, [2.5, 1.0, 0.0, -0.5, -1.0]);
            assert!(engine.status_line.contains("Warm Test"));

            // Allow PlaybackSession task to process queued SessionCommands before shutting down.
            for _ in 0..40 {
                if calls.lock().expect("lock").len() >= 6 {
                    break;
                }
                tokio::time::sleep(Duration::from_millis(10)).await;
            }
            engine.session.shutdown().await;

            let recorded = calls.lock().expect("lock").clone();
            assert!(recorded.contains(&RecordedDriverCall::Equalizer {
                enabled: true,
                bands_db: [4.5, 2.5, 0.0, 0.5, 1.0],
            }));
            assert!(recorded.contains(&RecordedDriverCall::Equalizer {
                enabled: false,
                bands_db: [4.5, 2.5, 0.0, 0.5, 1.0],
            }));
            assert!(recorded.contains(&RecordedDriverCall::NormalizationMode(
                NormalizationMode::ReplayGainAlbum
            )));
            assert!(recorded.contains(&RecordedDriverCall::AudioExclusive(true)));
            assert!(recorded.contains(&RecordedDriverCall::AudioDevice("alsa/hw:1,0".to_string())));
            assert!(recorded.contains(&RecordedDriverCall::Equalizer {
                enabled: true,
                bands_db: [2.5, 1.0, 0.0, -0.5, -1.0],
            }));

            let _ = std::fs::remove_dir_all(&root);
        });
    }

    #[test]
    fn toggle_automix_updates_config_status_and_snapshot_default_false() {
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .expect("runtime");
        rt.block_on(async {
            let (mut engine, _calls, root) = build_test_engine(AppConfig::default());
            assert!(!engine.config.automix_enabled);

            engine.handle_command(BackendCmd::ToggleAutomix).await;
            assert!(engine.config.automix_enabled);
            assert!(engine.status_line.contains("Automix enabled"));

            engine.handle_command(BackendCmd::DeleteAutomixModels).await;
            assert!(engine.status_line.contains("removed"));

            engine.session.shutdown().await;
            let _ = std::fs::remove_dir_all(&root);
        });
    }

    #[test]
    fn publish_increments_snapshot_revision_for_all_structural_updates() {
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .expect("runtime");
        rt.block_on(async {
            let (mut engine, _calls, root) = build_test_engine(AppConfig::default());
            let snap_rx = engine.snap_tx.subscribe();

            engine.publish(false).await;
            let rev1 = snap_rx.borrow().snapshot_revision;
            assert_eq!(rev1, 1);

            // Mutate fields that were previously omitted from manual fingerprinting without changing status_line.
            engine.checking_updates = true;
            engine.library_extras_loading = true;
            engine.server_loading = true;
            engine.scrobble_last_error = Some("rate limited".to_string());
            engine.publish(false).await;
            let snap2 = snap_rx.borrow().clone();
            assert_eq!(snap2.snapshot_revision, 2);
            assert!(snap2.checking_updates);
            assert!(snap2.library_extras_loading);
            assert!(snap2.server_loading);
            assert_eq!(
                snap2.scrobble_status.last_error.as_deref(),
                Some("rate limited")
            );

            engine.session.shutdown().await;
            let _ = std::fs::remove_dir_all(&root);
        });
    }

    #[test]
    fn like_state_propagates_across_collections_rolls_back_vllm_and_survives_queue_sync() {
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .expect("runtime");
        rt.block_on(async {
            let (mut engine, _calls, root) = build_test_engine(AppConfig::default());
            let mut track = Track {
                id: "test-track-like-1".to_string(),
                title: "Test Track".to_string(),
                artist: "Test Artist".to_string(),
                album: "Test Album".to_string(),
                album_id: None,
                duration_secs: Some(180),
                thumbnail_url: None,
                source: sonata_core::providers::ProviderSource::YouTubeMusic,
                liked: true,
                is_explicit: false,
                set_video_id: None,
                audio_badge: None,
            };
            engine.liked_track_ids.insert(track.id.clone());
            engine.playlist_id = Some("VLLM".to_string());
            engine.playlist_tracks = vec![track.clone()];
            engine.search_rich.songs = vec![track.clone()];
            engine.history_tracks = vec![track.clone()];
            engine.last_played_tracks = vec![track.clone()];
            engine.playback.queue = vec![track.clone()];

            // Optimistically unlike: removes from VLLM and clears liked across every collection.
            engine.apply_track_like_state(&track.id, false);
            assert!(!engine.liked_track_ids.contains(&track.id));
            assert!(engine.playlist_tracks.is_empty());
            assert!(!engine.search_rich.songs[0].liked);
            assert!(!engine.history_tracks[0].liked);
            assert!(!engine.last_played_tracks[0].liked);
            assert!(!engine.playback.queue[0].liked);

            // Stale QueueChanged with track.liked = true must NOT revert unlike.
            track.liked = true;
            engine
                .handle_session_event(sonata_runtime::player::SessionEvent::QueueChanged {
                    queue: vec![track.clone()],
                    current_index: Some(0),
                    status: None,
                })
                .await;
            assert!(!engine.playback.queue[0].liked);

            // Rollback on failed YTM unlike restores liked state and VLLM row.
            engine
                .handle_internal_event(InternalEvent::LikeMutationFinished {
                    track_id: track.id.clone(),
                    title: track.title.clone(),
                    target_liked: false,
                    vllm_restore: Some((0, track.clone())),
                    error: Some("network error".to_string()),
                })
                .await;
            assert!(engine.liked_track_ids.contains(&track.id));
            assert_eq!(engine.playlist_tracks.len(), 1);
            assert!(engine.playlist_tracks[0].liked);
            assert!(engine.search_rich.songs[0].liked);
            assert!(engine.playback.queue[0].liked);

            engine.session.shutdown().await;
            let _ = std::fs::remove_dir_all(&root);
        });
    }

    #[test]
    fn sign_out_clears_likes_deletes_cookie_jar_and_ignores_stale_sign_in() {
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .expect("runtime");
        rt.block_on(async {
            let (mut engine, _calls, root) = build_test_engine(AppConfig::default());
            let cookie_jar = engine.paths.yt_cookies_path();
            std::fs::create_dir_all(cookie_jar.parent().unwrap()).unwrap();
            std::fs::write(&cookie_jar, "# Netscape HTTP Cookie File\n").unwrap();
            assert!(cookie_jar.exists());

            let stale_req_id = engine.auth_req_id;
            engine.signing_in = true;
            engine.liked_track_ids.insert("test-track-1".to_string());
            engine.playback.queue.push(Track {
                id: "test-track-1".to_string(),
                title: "Test Song".to_string(),
                artist: "Test Artist".to_string(),
                album: "Test Album".to_string(),
                album_id: None,
                duration_secs: Some(200),
                thumbnail_url: None,
                source: sonata_core::providers::ProviderSource::YouTubeMusic,
                liked: true,
                is_explicit: false,
                set_video_id: None,
                audio_badge: None,
            });

            engine.sign_out().await;
            assert!(!engine.signing_in);
            assert!(engine.liked_track_ids.is_empty());
            assert!(!engine.playback.queue[0].liked);
            assert!(!cookie_jar.exists(), "sign_out must remove yt_cookies.txt");

            // A late SignInFinished from before sign_out must be ignored.
            engine
                .handle_internal_event(InternalEvent::SignInFinished {
                    req_id: stale_req_id,
                    browser_id: "firefox".to_string(),
                    cookies: ExtractedCookies::default(),
                    profile: None,
                    avatar_path: None,
                    ytm_playlists: Vec::new(),
                    error: None,
                })
                .await;
            assert!(engine.signed_in_browser.is_none());

            engine.session.shutdown().await;
            let _ = std::fs::remove_dir_all(&root);
        });
    }
}
