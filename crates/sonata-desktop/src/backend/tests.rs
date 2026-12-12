//! Unit tests for desktop backend orchestration, state transitions, DSP, and revisions.
//!
//! 1. **Session & Playback**: verifies track-end heuristics, recovery gating, and negative motion-cover caching.
//! 2. **Audio DSP & Playlists**: exercises equalizer/normalization state, custom presets, Auto-EQ, and personal playlists.
//! 3. **Revisions & Lifecycle**: verifies selective `SnapshotRevisions` updates, Connect commands, and sign-out cleanup.

use super::audio_dsp::{
    apply_equalizer_state, apply_normalization_state, compute_bit_transparent_dsp,
    delete_custom_eq_preset_state, resolve_and_apply_device_auto_eq, resolve_connect_eq_bands,
    save_custom_eq_preset_state, set_device_auto_eq_enabled_state, set_device_eq_profile_state,
};
use super::commands::{
    apply_lyrics_offset_update, filter_playable_tracks_for_mode, format_dedup_status,
    sync_personal_playlists_state, validate_save_queue_as_playlist, LyricsOffsetAction,
};
use super::events::ytm_playlist_ids_match;
use super::state::{initial_audio_pipeline, linux_resolver_profile, upsert_server_profile};
use super::types::{
    BackendCmd, BackendHandle, DesktopSnapshot, InternalEvent, NavTarget, ScrobbleUiStatus,
    SnapshotRevisions, UiWindowCmd,
};
use super::BackendEngine;
use sonata_core::auth::ExtractedCookies;
use sonata_core::cache::{lyric_offset_storage_key, CacheDb};
use sonata_core::connect::ConnectCommand;
use sonata_core::lyrics::LyricsState;
use sonata_core::paths::CorePaths;
use sonata_core::player::{PlaybackGeneration, PlaybackState, PlaybackTaskSet};
use sonata_core::providers::local::LocalScanResult;
use sonata_core::providers::servers::{ServerClient, ServerProfile};
use sonata_core::providers::ytmusic::{AlbumDetail, HomeShelf, RichSearchResult, YtMusicClient};
use sonata_core::providers::{build_http_client, Playlist, Track};
use sonata_core::scrobble::{ScrobbleClient, ScrobbleConfig};
use sonata_core::stats::{StatsSummary, StatsWindow};
use sonata_runtime::automix::AutomixService;
use sonata_runtime::config::{AppConfig, NormalizationMode, EQ_BAND_COUNT};
use sonata_runtime::discord::{DiscordRpcHandle, DiscordRpcStatus};
use sonata_runtime::player::{
    AudioOutputDevice, AudioPipelineTelemetry, PlaybackAudioDriver, PlaybackSession,
    PlaybackSessionConfig, PlaybackStreamSource,
};
use sonata_runtime::process::LinuxStreamResolver;
use std::collections::{HashMap, HashSet};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU64};
use std::sync::Arc;
use std::time::{Duration, Instant};
use tokio::sync::{mpsc, watch};

use crate::integrations::tray::TrayState;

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
        revisions: SnapshotRevisions::default(),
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
        synced_collection_ids: HashSet::new(),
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
        shutdown_completed: Arc::new(AtomicBool::new(false)),
        extensions: Arc::new(sonata_core::extensions::ExtensionManager::new(
            sonata_core::paths::CorePaths::for_app_roots(
                std::env::temp_dir().join("sonata_desktop_test_cfg"),
                std::env::temp_dir().join("sonata_desktop_test_cache"),
            ),
            sonata_core::providers::build_http_client(),
        )),
    };
    let responder = std::thread::spawn(move || {
        if let Some(BackendCmd::Shutdown(done)) = cmd_rx.blocking_recv() {
            let _ = done.try_send(());
        }
        assert!(cmd_rx.try_recv().is_err());
    });
    handle.shutdown_sync();
    // Subsequent lifecycle calls must be a no-op once shutdown has completed.
    handle.shutdown_sync();
    responder.join().expect("responder joined");
}

#[test]
fn shutdown_sync_marks_completed_when_backend_disconnects() {
    let (cmd_tx, cmd_rx) = mpsc::unbounded_channel();
    let (_win_tx, _win_rx) = mpsc::unbounded_channel::<UiWindowCmd>();
    let (_snap_tx, snap_rx) = watch::channel(Arc::new(sample_test_snapshot()));
    let (_progress_tx, progress_rx) = watch::channel((0.0_f64, 0.0_f64));
    let handle = BackendHandle {
        cmd_tx,
        snap_rx,
        progress_rx,
        shutdown_completed: Arc::new(AtomicBool::new(false)),
        extensions: Arc::new(sonata_core::extensions::ExtensionManager::new(
            sonata_core::paths::CorePaths::for_app_roots(
                std::env::temp_dir().join("sonata_desktop_test_cfg"),
                std::env::temp_dir().join("sonata_desktop_test_cache"),
            ),
            sonata_core::providers::build_http_client(),
        )),
    };
    let responder = std::thread::spawn(move || {
        let mut cmd_rx = cmd_rx;
        let _cmd = cmd_rx.blocking_recv();
        drop(cmd_rx);
    });
    handle.shutdown_sync();
    responder.join().expect("responder joined");
    assert!(handle
        .shutdown_completed
        .load(std::sync::atomic::Ordering::Acquire));
    handle.shutdown_sync();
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
        [18.0, -15.0, f32::NAN, 1.5, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0],
        false,
    );
    assert!(cfg.eq_enabled);
    assert_eq!(
        live_bands,
        [12.0, -12.0, 0.0, 1.5, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0]
    );
    assert_eq!(
        cfg.eq_bands_db,
        [12.0, -12.0, 0.0, 1.5, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0]
    );
    assert!(!dirty);
    assert_eq!(status, "Ready");

    let committed_bands = apply_equalizer_state(
        &mut cfg,
        &mut dirty,
        &mut status,
        sonata_runtime::i18n::AppLanguage::En,
        true,
        [5.0, 4.5, 3.0, 1.5, 0.0, 0.0, 0.5, 0.5, 1.0, 1.0],
        true,
    );
    assert_eq!(
        committed_bands,
        [5.0, 4.5, 3.0, 1.5, 0.0, 0.0, 0.5, 0.5, 1.0, 1.0]
    );
    assert!(dirty);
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

    cfg.skip_silence = true;
    assert!(!compute_bit_transparent_dsp(&cfg, false, 1.0));
    assert!(compute_bit_transparent_dsp(&cfg, true, 1.0));

    cfg.eq_enabled = true;
    cfg.eq_bands_db = [2.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0];
    assert!(!compute_bit_transparent_dsp(&cfg, true, 1.0));

    cfg.eq_bands_db = [0.0; EQ_BAND_COUNT];
    assert!(compute_bit_transparent_dsp(&cfg, true, 1.0));
    assert!(!compute_bit_transparent_dsp(&cfg, false, 1.0));

    cfg.normalization_mode = NormalizationMode::ReplayGainTrack;
    assert!(!compute_bit_transparent_dsp(&cfg, true, 1.0));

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

    assert!(!save_custom_eq_preset_state(
        &mut cfg,
        &mut status,
        lang,
        "Bass Boost",
        [3.0, 1.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0],
    ));
    assert!(cfg.custom_eq_presets.is_empty());

    assert!(save_custom_eq_preset_state(
        &mut cfg,
        &mut status,
        lang,
        "  Desk Studio  ",
        [18.0, 2.0, -1.5, 0.0, -20.0, 0.0, 0.0, 0.0, 0.0, 0.0],
    ));
    assert_eq!(cfg.custom_eq_presets.len(), 1);
    assert_eq!(cfg.custom_eq_presets[0].name, "Desk Studio");
    assert_eq!(
        cfg.custom_eq_presets[0].bands_db,
        [12.0, 2.0, -1.5, 0.0, -12.0, 0.0, 0.0, 0.0, 0.0, 0.0]
    );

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
        [3.5, 1.5, 0.0, 1.0, 2.5, 0.0, 0.0, 0.0, 0.0, 0.0],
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

    let first = resolve_and_apply_device_auto_eq(
        &mut cfg,
        &mut last_device,
        &mut status,
        lang,
        "pipewire/headphones",
    );
    assert_eq!(
        first,
        Some((true, [3.5, 1.5, 0.0, 1.0, 2.5, 0.0, 0.0, 0.0, 0.0, 0.0]))
    );
    assert!(cfg.eq_enabled);

    cfg.eq_bands_db = [6.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0];
    let dup = resolve_and_apply_device_auto_eq(
        &mut cfg,
        &mut last_device,
        &mut status,
        lang,
        "pipewire/headphones",
    );
    assert_eq!(dup, None);
    assert_eq!(
        cfg.eq_bands_db,
        [6.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0]
    );

    let speakers = resolve_and_apply_device_auto_eq(
        &mut cfg,
        &mut last_device,
        &mut status,
        lang,
        "alsa/speakers",
    );
    assert_eq!(speakers, Some((false, [0.0; EQ_BAND_COUNT])));
    assert!(!cfg.eq_enabled);

    let unbound =
        resolve_and_apply_device_auto_eq(&mut cfg, &mut last_device, &mut status, lang, "auto");
    assert_eq!(unbound, None);

    let back = resolve_and_apply_device_auto_eq(
        &mut cfg,
        &mut last_device,
        &mut status,
        lang,
        "pipewire/headphones",
    );
    assert_eq!(
        back,
        Some((true, [3.5, 1.5, 0.0, 1.0, 2.5, 0.0, 0.0, 0.0, 0.0, 0.0]))
    );

    set_device_auto_eq_enabled_state(&mut cfg, &mut last_device, &mut status, lang, false);
    assert!(!cfg.device_auto_eq_enabled);
    assert_eq!(last_device, None);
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

    let clamped_hi = apply_lyrics_offset_update(
        Some(&db),
        Some("test-track-1"),
        false,
        LyricsOffsetAction::Set(9_500),
        &mut status,
        lang,
    );
    assert_eq!(clamped_hi, sonata_core::cache::MAX_LYRIC_OFFSET_MS);

    let clamped_lo = apply_lyrics_offset_update(
        Some(&db),
        Some("test-track-1"),
        false,
        LyricsOffsetAction::Set(-9_500),
        &mut status,
        lang,
    );
    assert_eq!(clamped_lo, sonata_core::cache::MIN_LYRIC_OFFSET_MS);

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
        assert_eq!(
            validate_save_queue_as_playlist(&[], "My Queue", lang).expect_err("empty queue"),
            s.queue_save_empty_err
        );
        assert_eq!(
            validate_save_queue_as_playlist(std::slice::from_ref(&track), "   ", lang)
                .expect_err("blank name"),
            s.queue_save_name_empty_err
        );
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
    let paths = CorePaths::new(root.join("config"), root.join("cache"));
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

    assert!(format_dedup_status(
        sonata_runtime::i18n::AppLanguage::En,
        &deduped.name,
        removed
    )
    .contains("Removed duplicate tracks"));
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
        preamp_db: f32,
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
    fn set_equalizer(&self, enabled: bool, bands_db: [f32; EQ_BAND_COUNT], preamp_db: f32) {
        self.calls
            .lock()
            .expect("driver calls lock")
            .push(RecordedDriverCall::Equalizer {
                enabled,
                bands_db,
                preamp_db,
            });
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
        resolver,
        cache_db: None,
        session,
        int_tx,
        snap_tx,
        snapshot_revision: 0,
        revisions: SnapshotRevisions::default(),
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
        motion_cover_attempted_play_seq: None,
        missing_motion_covers: HashSet::new(),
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
        last_published_sleep_mins: None,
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
        synced_collection_ids: HashSet::new(),
        downloaded_track_ids: HashSet::new(),
        downloading_track_ids: HashSet::new(),
        in_flight_collection_owners: HashMap::new(),
        collection_download_tasks: HashMap::new(),
        downloads_total_bytes: 0,
        server_client: ServerClient::new(),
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
        last_session_persist_at: None,
        suppress_config_save: true,
    };
    (engine, calls, root)
}

#[test]
fn resolve_connect_eq_bands_supports_presets_custom_and_raw_bands() {
    let mut cfg = AppConfig {
        eq_bands_db: [1.0, 2.0, 0.0, -1.0, 0.5, 0.0, 0.0, 0.0, 0.0, 0.0],
        ..Default::default()
    };
    cfg.upsert_custom_eq_preset(
        "Studio Test",
        [3.0, 1.5, 0.0, -0.5, 2.0, 0.0, 0.0, 0.0, 0.0, 0.0],
    );

    assert_eq!(
        resolve_connect_eq_bands(&cfg, Some("Bass Boost"), None),
        [5.0, 4.5, 3.0, 1.5, 0.0, 0.0, 0.5, 0.5, 1.0, 1.0]
    );
    assert_eq!(
        resolve_connect_eq_bands(&cfg, Some("studio test"), None),
        [3.0, 1.5, 0.0, -0.5, 2.0, 0.0, 0.0, 0.0, 0.0, 0.0]
    );
    assert_eq!(
        resolve_connect_eq_bands(&cfg, None, Some(&[18.0, -15.0, f32::NAN, 1.5])),
        [12.0, -12.0, 0.0, 1.5, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0]
    );
    assert_eq!(
        resolve_connect_eq_bands(&cfg, None, None),
        [1.0, 2.0, 0.0, -1.0, 0.5, 0.0, 0.0, 0.0, 0.0, 0.0]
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
        cfg.upsert_custom_eq_preset(
            "Warm Test",
            [2.5, 1.0, 0.0, -0.5, -1.0, 0.0, 0.0, 0.0, 0.0, 0.0],
        );
        cfg.set_device_eq_profile("alsa/hw:1,0", Some("Warm Test"));
        let (mut engine, calls, root) = build_test_engine(cfg);

        engine
            .handle_connect_command(ConnectCommand::SetEqualizer {
                enabled: true,
                preset: Some("Bass Boost".to_string()),
                bands_db: None,
            })
            .await;
        assert!(engine.config.eq_enabled);
        assert_eq!(
            engine.config.eq_bands_db,
            [5.0, 4.5, 3.0, 1.5, 0.0, 0.0, 0.5, 0.5, 1.0, 1.0]
        );
        assert!(engine.config_dirty);
        assert!(!engine.bit_transparent_dsp);

        engine
            .handle_connect_command(ConnectCommand::SetEqualizer {
                enabled: false,
                preset: None,
                bands_db: None,
            })
            .await;
        assert!(!engine.config.eq_enabled);
        assert!(engine.bit_transparent_dsp);

        engine
            .handle_connect_command(ConnectCommand::SetNormalization {
                mode: "replaygain_album".to_string(),
            })
            .await;
        assert_eq!(
            engine.config.normalization_mode,
            NormalizationMode::ReplayGainAlbum
        );

        engine
            .handle_connect_command(ConnectCommand::SetNormalization {
                mode: "not_a_real_mode".to_string(),
            })
            .await;
        assert_eq!(
            engine.config.normalization_mode,
            NormalizationMode::ReplayGainAlbum
        );

        engine
            .handle_connect_command(ConnectCommand::SetAudioExclusive { enabled: true })
            .await;
        assert!(engine.config.audio_exclusive);
        assert!(engine.audio_pipeline.audio_exclusive);

        engine
            .handle_connect_command(ConnectCommand::SetAudioDevice {
                device: "alsa/hw:1,0".to_string(),
            })
            .await;
        assert_eq!(engine.config.audio_device, "alsa/hw:1,0");
        assert_eq!(engine.audio_pipeline.configured_device, "alsa/hw:1,0");
        assert!(engine.audio_pipeline.exclusive_supported);
        assert!(engine.config.eq_enabled);
        assert_eq!(
            engine.config.eq_bands_db,
            [2.5, 1.0, 0.0, -0.5, -1.0, 0.0, 0.0, 0.0, 0.0, 0.0]
        );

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
            bands_db: [5.0, 4.5, 3.0, 1.5, 0.0, 0.0, 0.5, 0.5, 1.0, 1.0],
            preamp_db: 0.0,
        }));
        assert!(recorded.contains(&RecordedDriverCall::Equalizer {
            enabled: false,
            bands_db: [5.0, 4.5, 3.0, 1.5, 0.0, 0.0, 0.5, 0.5, 1.0, 1.0],
            preamp_db: 0.0,
        }));
        assert!(recorded.contains(&RecordedDriverCall::NormalizationMode(
            NormalizationMode::ReplayGainAlbum
        )));
        assert!(recorded.contains(&RecordedDriverCall::AudioExclusive(true)));
        assert!(recorded.contains(&RecordedDriverCall::AudioDevice("alsa/hw:1,0".to_string())));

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
fn publish_increments_snapshot_revision_and_selective_slice_revisions() {
    let rt = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .expect("runtime");
    rt.block_on(async {
        let (mut engine, _calls, root) = build_test_engine(AppConfig::default());
        let snap_rx = engine.snap_tx.subscribe();

        engine.publish(false).await;
        let snap1 = snap_rx.borrow().clone();
        assert_eq!(snap1.snapshot_revision, 1);

        // Mutate status/loading/scrobble fields; queue & liked revisions must stay unchanged.
        engine.checking_updates = true;
        engine.library_extras_loading = true;
        engine.server_loading = true;
        engine.revisions.servers = engine.revisions.servers.wrapping_add(1);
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
        assert_ne!(snap2.revisions.status, snap1.revisions.status);
        assert_ne!(snap2.revisions.playlists, snap1.revisions.playlists);
        assert_ne!(snap2.revisions.servers, snap1.revisions.servers);
        assert_ne!(snap2.revisions.stats, snap1.revisions.stats);
        assert_eq!(snap2.revisions.queue, snap1.revisions.queue);
        assert_eq!(snap2.revisions.liked, snap1.revisions.liked);
        assert_eq!(snap2.revisions.lyrics, snap1.revisions.lyrics);

        engine.session.shutdown().await;
        let _ = std::fs::remove_dir_all(&root);
    });
}

#[test]
fn resume_deferred_media_skips_known_missing_motion_cover() {
    let rt = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .expect("runtime");
    rt.block_on(async {
        let cfg = AppConfig {
            motion_covers: true,
            ..AppConfig::default()
        };
        let (mut engine, _calls, root) = build_test_engine(cfg);
        let track = sample_track("test-motion-missing-1");
        engine.playback.queue = vec![track.clone()];
        engine.playback.current_index = Some(0);
        engine.playback.loading_track = false;
        engine.play_seq = 5;
        engine.cover_started_play_seq = Some(5);
        engine.window_visible = true;

        engine
            .handle_internal_event(InternalEvent::AnimatedArtworkMissing {
                play_seq: 5,
                track_id: track.id.clone(),
            })
            .await;

        assert!(engine.missing_motion_covers.contains(&track.id));
        assert_eq!(engine.motion_cover_attempted_play_seq, Some(5));

        // Toggling tray visibility must not clear cover_started_play_seq or retry missing motion cover.
        engine.resume_deferred_media();
        assert_eq!(engine.cover_started_play_seq, Some(5));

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

        engine.apply_track_like_state(&track.id, false);
        assert!(!engine.liked_track_ids.contains(&track.id));
        assert!(engine.playlist_tracks.is_empty());
        assert!(!engine.search_rich.songs[0].liked);
        assert!(!engine.history_tracks[0].liked);
        assert!(!engine.last_played_tracks[0].liked);
        assert!(!engine.playback.queue[0].liked);

        track.liked = true;
        engine
            .handle_session_event(sonata_runtime::player::SessionEvent::QueueChanged {
                queue: vec![track.clone()],
                current_index: Some(0),
                status: None,
            })
            .await;
        assert!(!engine.playback.queue[0].liked);

        engine
            .handle_internal_event(InternalEvent::LikeMutationFinished {
                track: track.clone(),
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

#[test]
fn sign_out_clears_playlist_loading_and_feeds() {
    let rt = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .expect("runtime");
    rt.block_on(async {
        let (mut engine, _calls, root) = build_test_engine(AppConfig::default());
        engine.active_nav = NavTarget::Playlist("VLLM".to_string());
        engine.playlist_id = Some("VLLM".to_string());
        engine.playlist_heading = "Liked Music".to_string();
        engine.playlist_editable = true;
        engine.library_extras_loading = true;
        engine.history_loading = true;
        engine.home_shelves = vec![HomeShelf {
            title: "Quick picks".to_string(),
            cards: Vec::new(),
            tracks: Vec::new(),
        }];
        engine.playlist_tracks.push(Track {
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
        assert_eq!(engine.active_nav, NavTarget::Home);
        assert!(engine.playlist_id.is_none());
        assert!(engine.playlist_heading.is_empty());
        assert!(engine.playlist_tracks.is_empty());
        assert!(!engine.playlist_editable);
        assert!(!engine.library_extras_loading);
        assert!(!engine.history_loading);
        assert!(engine.home_shelves.is_empty());

        engine.session.shutdown().await;
        let _ = std::fs::remove_dir_all(&root);
    });
}

#[test]
fn open_collection_derives_owned_editable_and_ytm_rollback_restores_state() {
    let rt = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .expect("runtime");
    rt.block_on(async {
        let (mut engine, _calls, root) = build_test_engine(AppConfig::default());
        engine.ytm_playlists = vec![Playlist {
            id: "VLPL-owned-1".to_string(),
            name: "My Mix".to_string(),
            source: sonata_core::providers::ProviderSource::YouTubeMusic,
            track_count: Some(1),
            thumbnail_url: Some("https://example.com/mix.jpg".to_string()),
            is_owned: true,
        }];

        engine
            .open_collection(
                "VLPL-owned-1".to_string(),
                String::new(),
                String::new(),
                None,
                false,
                false,
            )
            .await;
        assert!(engine.playlist_editable);
        assert_eq!(engine.playlist_heading, "My Mix");

        let track = Track {
            id: "test-track-rm-1".to_string(),
            title: "Removed Song".to_string(),
            artist: "Test Artist".to_string(),
            album: "Test Album".to_string(),
            album_id: None,
            duration_secs: Some(180),
            thumbnail_url: None,
            source: sonata_core::providers::ProviderSource::YouTubeMusic,
            liked: false,
            is_explicit: false,
            set_video_id: Some("set-1".to_string()),
            audio_badge: None,
        };
        engine.playlist_id = Some("VLPL-owned-1".to_string());
        engine.playlist_tracks.clear();
        engine
            .handle_internal_event(InternalEvent::PlaylistTrackRemoveFailed {
                playlist_id: "VLPL-owned-1".to_string(),
                index: 0,
                track: track.clone(),
                error: "network error".to_string(),
            })
            .await;
        assert_eq!(engine.playlist_tracks.len(), 1);
        assert_eq!(engine.playlist_tracks[0].id, "test-track-rm-1");

        engine.album_detail = Some(AlbumDetail {
            id: "MPRE-test-1".to_string(),
            title: "Test Album".to_string(),
            subtitle: String::new(),
            release_type: "Album".to_string(),
            artists: Vec::new(),
            year: None,
            duration_text: None,
            cover_url: None,
            playlist_id: Some("OLAK-1".to_string()),
            saved: true,
            tracks: Vec::new(),
            other_versions: Vec::new(),
        });
        engine
            .handle_internal_event(InternalEvent::AlbumSaveFailed {
                album_id: "MPRE-test-1".to_string(),
                revert_saved: false,
                error: "network error".to_string(),
            })
            .await;
        assert!(!engine.album_detail.as_ref().unwrap().saved);

        engine.session.shutdown().await;
        let _ = std::fs::remove_dir_all(&root);
    });
}

#[test]
fn ytm_playlist_ids_match_handles_vl_and_non_vl_ids() {
    assert!(!ytm_playlist_ids_match("PL1", "PL2"));
    assert!(!ytm_playlist_ids_match("LM", "PL1"));
    assert!(ytm_playlist_ids_match("VLPL1", "PL1"));
    assert!(ytm_playlist_ids_match("PL1", "VLPL1"));
    assert!(ytm_playlist_ids_match("VLPL1", "VLPL1"));
    assert!(!ytm_playlist_ids_match("VLPL1", "VLPL2"));
    assert!(!ytm_playlist_ids_match("", ""));
    assert!(!ytm_playlist_ids_match("VL", "VL"));
}

#[test]
fn set_auto_download_liked_and_unlike_prunes_only_unowned_orphan_tracks() {
    use sonata_core::providers::ProviderSource;
    use sonata_runtime::downloads::{DownloadCollectionRef, DownloadStore, DownloadTrackInput};

    let rt = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .expect("runtime");
    rt.block_on(async {
        let (mut engine, _calls, root) = build_test_engine(AppConfig::default());
        assert!(!engine.config.auto_download_liked);

        let store = DownloadStore::open(root.join("downloads")).expect("open store");
        engine.download_store = Some(store.clone());

        let make_track = |id: &str| Track {
            id: id.to_string(),
            title: id.to_string(),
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
        let vllm_ref = |pos: usize| DownloadCollectionRef {
            collection_id: "VLLM".to_string(),
            title: "Liked Music".to_string(),
            source: ProviderSource::YouTubeMusic,
            artwork_url: None,
            position: pos,
        };

        let t_orphan = make_track("test-track-orphan");
        let t_shared = make_track("test-track-shared");
        let t_manual = make_track("test-track-manual");

        store
            .save_track_bytes(
                &DownloadTrackInput {
                    track: t_orphan.clone(),
                    audio_badge: "OPUS".to_string(),
                    bitrate_kbps: Some(160),
                    container: "opus".to_string(),
                    artwork_url: None,
                    collection: Some(vllm_ref(0)),
                },
                &[1_u8; 16],
                None,
            )
            .unwrap();
        store
            .save_track_bytes(
                &DownloadTrackInput {
                    track: t_shared.clone(),
                    audio_badge: "OPUS".to_string(),
                    bitrate_kbps: Some(160),
                    container: "opus".to_string(),
                    artwork_url: None,
                    collection: Some(vllm_ref(1)),
                },
                &[2_u8; 16],
                None,
            )
            .unwrap();
        store
            .attach_track_to_collection(
                &t_shared.id,
                &DownloadCollectionRef {
                    collection_id: "PL_other_1".to_string(),
                    title: "Other Mix".to_string(),
                    source: ProviderSource::YouTubeMusic,
                    artwork_url: None,
                    position: 0,
                },
            )
            .unwrap();
        store
            .save_track_bytes(
                &DownloadTrackInput {
                    track: t_manual.clone(),
                    audio_badge: "OPUS".to_string(),
                    bitrate_kbps: Some(160),
                    container: "opus".to_string(),
                    artwork_url: None,
                    collection: Some(vllm_ref(2)),
                },
                &[3_u8; 16],
                None,
            )
            .unwrap();
        store.mark_manual_download(&t_manual.id).unwrap();

        let prev_rev = engine.revisions.config;
        engine
            .handle_command(BackendCmd::SetAutoDownloadLiked(true))
            .await;
        assert!(engine.config.auto_download_liked);
        assert!(engine.revisions.config > prev_rev);

        for tr in [&t_orphan, &t_shared, &t_manual] {
            engine
                .handle_internal_event(InternalEvent::LikeMutationFinished {
                    track: tr.clone(),
                    track_id: tr.id.clone(),
                    title: tr.title.clone(),
                    target_liked: false,
                    vllm_restore: None,
                    error: None,
                })
                .await;
        }

        tokio::time::sleep(std::time::Duration::from_millis(80)).await;
        assert!(store.get_track(&t_orphan.id).unwrap().is_none());
        assert!(store.get_track(&t_shared.id).unwrap().is_some());
        assert!(store.get_track(&t_manual.id).unwrap().is_some());

        engine.session.shutdown().await;
        let _ = std::fs::remove_dir_all(&root);
    });
}

#[test]
fn reorder_personal_playlist_track_updates_open_playlist_and_persists() {
    use sonata_core::playlists::PersonalPlaylistStore;
    use sonata_core::providers::ProviderSource;

    let rt = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .expect("runtime");
    rt.block_on(async {
        let (mut engine, _calls, root) = build_test_engine(AppConfig::default());
        let store = PersonalPlaylistStore::new(&engine.paths);
        let pl = store.create("Test Reorder Mix").expect("create");
        let mk_track = |id: &str| Track {
            id: id.to_string(),
            title: id.to_string(),
            artist: "Test Artist".to_string(),
            album: "Test Album".to_string(),
            album_id: None,
            duration_secs: Some(120),
            thumbnail_url: None,
            source: ProviderSource::YouTubeMusic,
            liked: false,
            is_explicit: false,
            set_video_id: None,
            audio_badge: None,
        };
        store.add_track(&pl.id, mk_track("test-track-a")).unwrap();
        store.add_track(&pl.id, mk_track("test-track-b")).unwrap();
        let populated = store.add_track(&pl.id, mk_track("test-track-c")).unwrap();

        engine.personal_playlists = vec![populated.clone()];
        engine.playlist_id = Some(pl.id.clone());
        engine.playlist_tracks = populated.tracks.clone();
        let (int_tx, mut int_rx) = mpsc::unbounded_channel();
        engine.int_tx = int_tx;

        engine
            .handle_command(BackendCmd::ReorderPersonalPlaylistTrack {
                playlist_id: pl.id.clone(),
                from_index: 2,
                to_index: 0,
            })
            .await;

        let mut drained = Vec::new();
        for _ in 0..20 {
            tokio::time::sleep(std::time::Duration::from_millis(20)).await;
            while let Ok(ev) = int_rx.try_recv() {
                drained.push(ev);
            }
            if !drained.is_empty() {
                break;
            }
        }
        assert!(!drained.is_empty());
        for ev in drained {
            engine.handle_internal_event(ev).await;
        }

        let order: Vec<&str> = engine
            .playlist_tracks
            .iter()
            .map(|t| t.id.as_str())
            .collect();
        assert_eq!(order, vec!["test-track-c", "test-track-a", "test-track-b"]);

        let persisted = store.list().unwrap();
        let p_ids: Vec<&str> = persisted[0].tracks.iter().map(|t| t.id.as_str()).collect();
        assert_eq!(p_ids, vec!["test-track-c", "test-track-a", "test-track-b"]);

        engine.session.shutdown().await;
        let _ = std::fs::remove_dir_all(&root);
    });
}

#[test]
fn reorder_ytm_playlist_track_updates_optimistically_and_rolls_back_on_failure() {
    use sonata_core::providers::ProviderSource;

    let rt = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .expect("runtime");
    rt.block_on(async {
        let (mut engine, _calls, root) = build_test_engine(AppConfig::default());
        engine.ytm = sonata_core::providers::ytmusic::YtMusicClient::new(
            engine.http.clone(),
            sonata_core::auth::ExtractedCookies::from_ytm_cookie_header("SAPISID=test-token-1"),
        );
        let mk_track = |id: &str, set_id: &str| Track {
            id: id.to_string(),
            title: id.to_string(),
            artist: "Test Artist".to_string(),
            album: "Test Album".to_string(),
            album_id: None,
            duration_secs: Some(120),
            thumbnail_url: None,
            source: ProviderSource::YouTubeMusic,
            liked: false,
            is_explicit: false,
            set_video_id: Some(set_id.to_string()),
            audio_badge: None,
        };
        let initial = vec![
            mk_track("test-ytm-1", "set-1"),
            mk_track("test-ytm-2", "set-2"),
            mk_track("test-ytm-3", "set-3"),
        ];
        engine.playlist_id = Some("VLPL-test-reorder".to_string());
        engine.playlist_tracks = initial.clone();

        engine
            .handle_command(BackendCmd::ReorderPlaylistTrack {
                playlist_id: "VLPL-test-reorder".to_string(),
                from_index: 2,
                to_index: 0,
            })
            .await;

        let reordered: Vec<&str> = engine
            .playlist_tracks
            .iter()
            .map(|t| t.id.as_str())
            .collect();
        assert_eq!(reordered, vec!["test-ytm-3", "test-ytm-1", "test-ytm-2"]);

        engine
            .handle_internal_event(InternalEvent::PlaylistTrackReorderFailed {
                playlist_id: "PL-test-reorder".to_string(),
                previous_tracks: initial,
                error: "network error".to_string(),
            })
            .await;

        let restored: Vec<&str> = engine
            .playlist_tracks
            .iter()
            .map(|t| t.id.as_str())
            .collect();
        assert_eq!(restored, vec!["test-ytm-1", "test-ytm-2", "test-ytm-3"]);
        assert_eq!(engine.status_line, "network error");

        engine.session.shutdown().await;
        let _ = std::fs::remove_dir_all(&root);
    });
}

#[test]
fn desktop_collection_download_dedups_and_toggle_remove_preserves_shared_tracks() {
    use sonata_core::providers::ProviderSource;
    use sonata_runtime::downloads::{DownloadCollectionRef, DownloadStore, DownloadTrackInput};

    let rt = tokio::runtime::Runtime::new().unwrap();
    rt.block_on(async {
        let (mut engine, _calls, root) = build_test_engine(AppConfig::default());
        let dl_root = engine.config.effective_downloads_dir();
        let store = DownloadStore::open(&dl_root).unwrap();

        let mk_track = |id: &str| Track {
            id: id.to_string(),
            title: format!("Track {id}"),
            artist: "Test Artist".to_string(),
            album: String::new(),
            duration_secs: Some(120),
            thumbnail_url: None,
            source: ProviderSource::YouTubeMusic,
            audio_badge: None,
            set_video_id: None,
            liked: false,
            album_id: None,
            is_explicit: false,
        };
        let t_shared = mk_track("test-shared-track");
        let t_only_a = mk_track("test-only-a");

        store
            .save_track_bytes(
                &DownloadTrackInput {
                    track: t_shared.clone(),
                    audio_badge: "OPUS".to_string(),
                    bitrate_kbps: Some(160),
                    container: "opus".to_string(),
                    artwork_url: None,
                    collection: Some(DownloadCollectionRef {
                        collection_id: "PL_B".to_string(),
                        title: "Playlist B".to_string(),
                        source: ProviderSource::YouTubeMusic,
                        artwork_url: None,
                        position: 0,
                    }),
                },
                &[1_u8; 16],
                None,
            )
            .unwrap();
        store
            .mark_collection_synced(&DownloadCollectionRef {
                collection_id: "PL_B".to_string(),
                title: "Playlist B".to_string(),
                source: ProviderSource::YouTubeMusic,
                artwork_url: None,
                position: 0,
            })
            .unwrap();
        store
            .save_track_bytes(
                &DownloadTrackInput {
                    track: t_only_a.clone(),
                    audio_badge: "OPUS".to_string(),
                    bitrate_kbps: Some(160),
                    container: "opus".to_string(),
                    artwork_url: None,
                    collection: None,
                },
                &[2_u8; 16],
                None,
            )
            .unwrap();

        let (int_tx, mut int_rx) = mpsc::unbounded_channel();
        engine.int_tx = int_tx;
        engine.download_store = Some(store.clone());
        engine.downloaded_track_ids.insert(t_shared.id.clone());
        engine.downloaded_track_ids.insert(t_only_a.id.clone());
        engine.synced_collection_ids.insert("PL_B".to_string());

        // Download PL_A with already-downloaded tracks attaches ownership without re-downloading.
        engine
            .download_collection(
                "PL_A".to_string(),
                "Playlist A".to_string(),
                ProviderSource::YouTubeMusic,
                None,
                vec![t_shared.clone()],
            )
            .await;

        assert!(engine.synced_collection_ids.contains("PL_A"));
        assert!(engine.downloading_track_ids.is_empty());

        for _ in 0..20 {
            tokio::time::sleep(std::time::Duration::from_millis(20)).await;
            while let Ok(ev) = int_rx.try_recv() {
                engine.handle_internal_event(ev).await;
            }
            if store.is_collection_synced("PL_A").unwrap()
                && store
                    .list_collection_track_ids("PL_A")
                    .unwrap()
                    .contains(&t_shared.id)
            {
                break;
            }
        }
        assert!(store.is_collection_synced("PL_A").unwrap());
        assert_eq!(
            store.list_collection_track_ids("PL_A").unwrap(),
            vec![t_shared.id.clone()]
        );

        // Removing PL_A preserves t_shared because PL_B still owns it.
        engine.remove_downloaded_collection("PL_A".to_string());
        for _ in 0..20 {
            tokio::time::sleep(std::time::Duration::from_millis(20)).await;
            while let Ok(ev) = int_rx.try_recv() {
                engine.handle_internal_event(ev).await;
            }
            if !store.is_collection_synced("PL_A").unwrap() {
                break;
            }
        }
        assert!(!engine.synced_collection_ids.contains("PL_A"));
        assert!(store.get_track(&t_shared.id).unwrap().is_some());

        engine.session.shutdown().await;
        let _ = std::fs::remove_dir_all(&root);
    });
}

#[test]
fn save_server_profile_preserves_credentials_and_enabled_on_blank_secret_edit() {
    use sonata_core::providers::servers::{ServerKind, ServerProfile};

    let rt = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .expect("tokio rt");
    rt.block_on(async {
        let (mut engine, _calls, root) = build_test_engine(AppConfig::default());
        let existing = ServerProfile {
            id: "srv-smb-1".to_string(),
            name: "Old NAS".to_string(),
            kind: ServerKind::Smb,
            base_url: "smb://127.0.0.1".to_string(),
            enabled: false,
            username: Some("nas-user".to_string()),
            password: Some("test-pass-1".to_string()),
            api_key: Some("test-api-1".to_string()),
            access_token: Some("test-access-1".to_string()),
            user_id: Some("test-uid-1".to_string()),
            bearer_token: Some("test-bearer-1".to_string()),
            library_ids: Vec::new(),
            share: Some("music".to_string()),
            domain: Some("WORKGROUP".to_string()),
            local_mount_path: Some(root.join("smb-mount")),
            allow_insecure_lan_http: false,
        };
        std::fs::create_dir_all(existing.local_mount_path.as_ref().unwrap()).unwrap();
        engine.server_profiles.push(existing.clone());

        let (int_tx, mut int_rx) = mpsc::unbounded_channel();
        engine.int_tx = int_tx;
        engine.save_server_profile(
            Some("srv-smb-1".to_string()),
            "Renamed NAS".to_string(),
            ServerKind::Smb,
            "smb://127.0.0.1/".to_string(),
            Some("nas-user".to_string()),
            None,
            Some("   ".to_string()),
            None,
            None,
            None,
            None,
            false,
        );

        let saved_ev = tokio::time::timeout(Duration::from_secs(3), async {
            loop {
                match int_rx.recv().await {
                    Some(ev @ InternalEvent::ServerSaved { .. }) => break ev,
                    Some(_) => continue,
                    None => panic!("internal channel closed"),
                }
            }
        })
        .await
        .expect("ServerSaved event");

        engine.handle_internal_event(saved_ev).await;
        let updated = engine
            .server_profiles
            .iter()
            .find(|p| p.id == "srv-smb-1")
            .expect("updated profile");
        assert_eq!(updated.name, "Renamed NAS");
        assert!(!updated.enabled);
        assert_eq!(updated.domain.as_deref(), Some("WORKGROUP"));
        assert_eq!(
            updated.local_mount_path.as_ref(),
            existing.local_mount_path.as_ref()
        );
        assert_eq!(updated.password.as_deref(), Some("test-pass-1"));
        assert_eq!(updated.api_key.as_deref(), Some("test-api-1"));
        assert_eq!(updated.bearer_token.as_deref(), Some("test-bearer-1"));
        assert_eq!(updated.access_token.as_deref(), Some("test-access-1"));
        assert_eq!(updated.user_id.as_deref(), Some("test-uid-1"));
        assert_eq!(updated.share.as_deref(), Some("music"));

        engine.session.shutdown().await;
        let _ = std::fs::remove_dir_all(&root);
    });
}

#[test]
fn build_connect_audio_pipeline_marks_eq_preamp_and_standalone_automix_non_transparent() {
    use sonata_runtime::player::AudioPipelineTelemetry;

    let telemetry = AudioPipelineTelemetry::default();
    let mut cfg = AppConfig::default();
    let base = super::types::build_connect_audio_pipeline(&cfg, &telemetry, false, 1.0, false);
    assert!(base.bit_transparent_dsp);

    // eq_enabled && eq_preamp_db != 0.0 with flat bands is non-transparent
    cfg.eq_enabled = true;
    cfg.eq_bands_db = [0.0; EQ_BAND_COUNT];
    cfg.eq_preamp_db = -3.0;
    let preamp_pipe =
        super::types::build_connect_audio_pipeline(&cfg, &telemetry, false, 1.0, false);
    assert!(!preamp_pipe.bit_transparent_dsp);

    // automix_enabled && crossfade_secs == 0 is non-transparent
    cfg.eq_enabled = false;
    cfg.eq_preamp_db = 0.0;
    cfg.crossfade_secs = 0;
    cfg.automix_enabled = true;
    let automix_pipe =
        super::types::build_connect_audio_pipeline(&cfg, &telemetry, false, 1.0, false);
    assert!(!automix_pipe.bit_transparent_dsp);
}

#[test]
fn session_restored_hydrates_paused_state_and_shutdown_persists_session() {
    use sonata_core::providers::ProviderSource;
    use sonata_runtime::player::{load_playback_session, SessionCommand, SessionEvent};

    let rt = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .unwrap();
    rt.block_on(async {
        let cfg = AppConfig {
            personal_only_mode: true,
            ..Default::default()
        };
        let (mut engine, _calls, root) = build_test_engine(cfg);
        engine.suppress_config_save = false;
        engine.active_queue_playlist_id = Some("PL_RESTORE".to_string());

        let mk_track = |id: &str| Track {
            id: id.to_string(),
            title: format!("Title {id}"),
            artist: format!("Artist {id}"),
            album: String::new(),
            duration_secs: Some(210),
            thumbnail_url: None,
            source: ProviderSource::YouTubeMusic,
            audio_badge: None,
            set_video_id: None,
            liked: false,
            album_id: None,
            is_explicit: false,
        };
        let tracks = vec![
            mk_track("local:a.flac"),
            mk_track("local:b.flac"),
            mk_track("local:c.flac"),
        ];

        engine
            .session
            .send(SessionCommand::RestoreQueue {
                tracks: tracks.clone(),
                current_index: Some(1),
                history: vec![0],
                position_secs: 67.5,
                stream_badge: "FLAC".to_string(),
            })
            .await
            .unwrap();
        engine
            .handle_session_event(SessionEvent::SessionRestored {
                queue: tracks,
                current_index: Some(1),
                history: vec![0],
                position_secs: 67.5,
                stream_badge: "FLAC".to_string(),
            })
            .await;

        assert!(engine.playback.paused);
        assert!(!engine.playback.loading_track);
        assert!(engine.playback.active_stream.is_none());
        assert_eq!(engine.playback.queue.len(), 3);
        assert_eq!(engine.playback.current_index, Some(1));
        assert_eq!(engine.playback.history, vec![0]);
        assert!((engine.playback.position_secs - 67.5).abs() < 1e-6);
        assert_eq!(engine.playback.stream_badge, "FLAC");

        let session_path = engine.paths.playback_session_path();
        engine.shutdown().await;

        let persisted =
            load_playback_session(&session_path).expect("shutdown should persist session");
        assert_eq!(
            persisted
                .queue
                .iter()
                .map(|t| t.id.as_str())
                .collect::<Vec<_>>(),
            vec!["local:a.flac", "local:b.flac", "local:c.flac"]
        );
        assert_eq!(persisted.current_index, Some(1));
        assert_eq!(persisted.history, vec![0]);
        assert!((persisted.position_secs - 67.5).abs() < 1e-6);
        assert_eq!(
            persisted.active_queue_playlist_id.as_deref(),
            Some("PL_RESTORE")
        );
        assert_eq!(persisted.stream_badge, "FLAC");

        let _ = std::fs::remove_dir_all(&root);
    });
}
