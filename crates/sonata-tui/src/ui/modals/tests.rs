//! Unit tests for TUI modal layout, settings rows, audio DSP/pipeline, help, and sanitization.
//!
//! 1. **Geometry & Sizing**: Verifies settings popup bounds and small-terminal clamping.
//! 2. **Settings & Audio Rendering**: Verifies settings rows, equalizer rendering, and 4-stage audio pipeline output.
//! 3. **Localization & Sanitization**: Verifies localized help lines, import prompts, and ANSI escape stripping.

use super::general::localized_help_lines;
use super::settings::{build_settings_entries, SettingValueKind};
use super::{settings_label_width, settings_popup_rect, sized_popup, SettingsRow};
use crate::App;
use ratatui::layout::Rect;

#[test]
fn settings_modal_is_widened_and_sized_tightly_to_rows() {
    let screen = Rect::new(0, 0, 120, 40);
    let popup = settings_popup_rect(screen, 8);
    assert_eq!(popup.width, 84);
    assert_eq!(popup.height, 13);

    let inner_w = popup.width - 2;
    assert_eq!(settings_label_width(inner_w), 32);
    assert!(settings_label_width(inner_w) >= "YouTube Music Quality Upgrade".len() as u16);

    let medium = Rect::new(0, 0, 80, 24);
    let med_popup = settings_popup_rect(medium, 8);
    assert_eq!(med_popup.width, 76);
    assert_eq!(med_popup.height, 13);
    assert!(
        settings_label_width(med_popup.width - 2) >= "YouTube Music Quality Upgrade".len() as u16
    );
}

#[test]
fn modals_clamp_safely_inside_small_terminals() {
    let tiny = Rect::new(0, 0, 30, 10);
    let settings = settings_popup_rect(tiny, 8);
    assert!(settings.width <= tiny.width);
    assert!(settings.height <= tiny.height);
    assert_eq!(settings_label_width(settings.width.saturating_sub(2)), 10);

    let help = sized_popup(44, 96, 19, tiny);
    assert!(help.width <= tiny.width);
    assert!(help.height <= tiny.height);
}

#[tokio::test]
async fn settings_row_count_matches_built_entries_and_includes_dsp_rows() {
    use sonata_runtime::config::{AppConfig, EqPreset, NormalizationMode};
    use sonata_runtime::i18n::AppLanguage;

    let cfg = AppConfig {
        eq_enabled: true,
        eq_bands_db: EqPreset::BassBoost.bands_db().unwrap(),
        normalization_mode: NormalizationMode::Dynamic,
        audio_device: "pipewire".to_string(),
        audio_exclusive: true,
        automix_enabled: true,
        ..Default::default()
    };
    let (mut app, _srx, _arx) = crate::app::App::new_for_test(cfg);
    app.audio_pipeline.device_fallback_active = true;
    app.audio_pipeline.exclusive_supported = false;

    let entries = build_settings_entries(&app);
    let find_row = |row: SettingsRow| {
        entries
            .iter()
            .find(|e| e.row == row)
            .expect("expected settings row")
    };
    let s = sonata_runtime::i18n::strings(AppLanguage::En);
    assert_eq!(find_row(SettingsRow::Automix).label, s.automix);
    assert_eq!(find_row(SettingsRow::Normalization).label, s.normalization);
    assert_eq!(find_row(SettingsRow::Equalizer).label, s.equalizer_title);
    assert_eq!(find_row(SettingsRow::AudioDevice).label, s.output_device);
    assert_eq!(
        find_row(SettingsRow::AudioDevice).description,
        s.output_device_fallback_notice
    );
    assert_eq!(
        find_row(SettingsRow::AudioExclusive).label,
        s.exclusive_mode
    );
    assert_eq!(
        find_row(SettingsRow::AudioExclusive).description,
        s.exclusive_unsupported_notice
    );
    assert!(matches!(
        &find_row(SettingsRow::AudioExclusive).value,
        SettingValueKind::Text(txt) if txt.contains(s.enabled) && txt.contains(s.output_shared)
    ));
    assert_eq!(
        find_row(SettingsRow::AudioPipeline).label,
        s.audio_pipeline_title
    );

    // Lossless platforms (Deezer) hide YTM-only FLAC upgrade & JioSaavn rows.
    let _ = app
        .catalog
        .set_active_provider(sonata_core::providers::CatalogProvider::Deezer, None)
        .await;
    let deezer_entries = build_settings_entries(&app);
    assert!(
        !deezer_entries.iter().any(|e| matches!(
            e.row,
            SettingsRow::HifiSubstitution
                | SettingsRow::JioSaavn
                | SettingsRow::AutoUpgradeFlac
                | SettingsRow::UpdateDownloadsNow
                | SettingsRow::BrowserSession
        )),
        "YTM-only upgrade rows must be hidden on Deezer"
    );
}

#[tokio::test]
async fn equalizer_and_help_modals_render_cleanly_in_test_backend() {
    use ratatui::backend::TestBackend;
    use ratatui::Terminal;
    use sonata_runtime::config::{AppConfig, EqPreset, NormalizationMode, EQ_BAND_LABELS};

    let cfg = AppConfig {
        eq_enabled: true,
        eq_bands_db: EqPreset::BassBoost.bands_db().unwrap(),
        normalization_mode: NormalizationMode::ReplayGainTrack,
        ..Default::default()
    };
    let (mut app, _srx, _arx) = crate::app::App::new_for_test(cfg);
    app.modal = crate::app::ActiveModal::Equalizer { selected_band: 2 };

    let mut term = Terminal::new(TestBackend::new(90, 30)).expect("terminal");
    term.draw(|f| super::render(f, f.area(), &mut app))
        .expect("draw eq");
    let screen: String = (0..30)
        .map(|y| {
            (0..90)
                .map(|x| term.backend().buffer()[(x, y)].symbol())
                .collect::<String>()
        })
        .collect::<Vec<_>>()
        .join("\n");
    assert!(screen.contains("10-Band Studio Equalizer"));
    assert!(screen.contains("Bass Boost"));
    assert!(screen.contains("-5.0 dB"));
    for lbl in EQ_BAND_LABELS {
        assert!(screen.contains(lbl), "missing band label {lbl}");
    }

    // Tiny terminal does not panic.
    let mut tiny_term = Terminal::new(TestBackend::new(28, 8)).expect("tiny terminal");
    tiny_term
        .draw(|f| super::render(f, f.area(), &mut app))
        .expect("draw tiny eq");

    // Help modal documents 'A' for Equalizer and 'I' for Audio Pipeline.
    app.modal = crate::app::ActiveModal::Help;
    term.draw(|f| super::render(f, f.area(), &mut app))
        .expect("draw help");
    let help_screen: String = (0..30)
        .map(|y| {
            (0..90)
                .map(|x| term.backend().buffer()[(x, y)].symbol())
                .collect::<String>()
        })
        .collect::<Vec<_>>()
        .join("\n");
    assert!(help_screen.contains("Equalizer:"));
    assert!(help_screen.contains("10-Band Studio Equalizer"));
    assert!(help_screen.contains("Signal Path:"));
    assert!(help_screen.contains("Audio Pipeline (Stats for Nerds)"));
}

#[tokio::test]
async fn audio_pipeline_modal_renders_four_stages_for_bit_transparent_and_dsp_modes() {
    use ratatui::backend::TestBackend;
    use ratatui::Terminal;
    use sonata_runtime::config::{AppConfig, EqPreset, NormalizationMode};
    use sonata_runtime::player::{AudioOutputDevice, AudioPipelineTelemetry};

    let render_screen = |app: &mut crate::app::App, w: u16, h: u16| -> String {
        let mut term = Terminal::new(TestBackend::new(w, h)).expect("terminal");
        term.draw(|f| super::render(f, f.area(), app))
            .expect("draw pipeline");
        (0..h)
            .map(|y| {
                (0..w)
                    .map(|x| term.backend().buffer()[(x, y)].symbol())
                    .collect::<String>()
            })
            .collect::<Vec<_>>()
            .join("\n")
    };

    // Case 1: Bit-Transparent + Exclusive + Native Rate + Cached FLAC
    let cfg_bt = AppConfig {
        audio_device: "alsa/hw:CARD=DAC,DEV=0".to_string(),
        audio_exclusive: true,
        ..Default::default()
    };
    let (mut app, _srx, _arx) = crate::app::App::new_for_test(cfg_bt);
    app.audio_devices = vec![AudioOutputDevice::new(
        "alsa/hw:CARD=DAC,DEV=0",
        "USB Hi-Fi DAC",
    )];
    app.audio_pipeline = AudioPipelineTelemetry {
        source_label: "Local".to_string(),
        delivery: "cached".to_string(),
        codec: Some("FLAC".to_string()),
        bitrate_kbps: Some(1411),
        input_sample_rate_hz: Some(96000),
        input_bit_depth: Some(24),
        input_channels: Some(2),
        output_sample_rate_hz: Some(96000),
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
    app.modal = crate::app::ActiveModal::AudioPipeline;

    let bt_screen = render_screen(&mut app, 96, 32);
    assert!(bt_screen.contains("Audio Pipeline (Stats for Nerds"));
    assert!(bt_screen.contains("1.  Source"));
    assert!(bt_screen.contains("2.  Decoder"));
    assert!(bt_screen.contains("3.  Processing"));
    assert!(bt_screen.contains("4.  Output"));
    assert!(bt_screen.contains("Bit-Transparent"));
    assert!(bt_screen.contains("Exclusive"));
    assert!(bt_screen.contains("Cached"));
    assert!(bt_screen.contains("FLAC · 1411 kbps"));
    assert!(bt_screen.contains("96 kHz / 24-bit / Stereo"));
    assert!(bt_screen.contains("USB Hi-Fi DAC"));
    assert!(bt_screen.contains("Native Rate"));

    // Case 2: Active DSP + Shared + Resampled + VBR + Fallback
    app.config.audio_exclusive = false;
    app.config.eq_enabled = true;
    app.config.eq_bands_db = EqPreset::BassBoost.bands_db().unwrap();
    app.config.normalization_mode = NormalizationMode::Dynamic;
    app.playback_speed = 1.25;
    app.audio_pipeline = AudioPipelineTelemetry {
        source_label: "YouTube Music".to_string(),
        delivery: "stream".to_string(),
        codec: Some("OPUS".to_string()),
        bitrate_kbps: None,
        input_sample_rate_hz: Some(44100),
        input_bit_depth: Some(16),
        input_channels: Some(2),
        output_sample_rate_hz: Some(48000),
        output_bit_depth: Some(32),
        output_channels: Some(2),
        resampled: true,
        current_ao: Some("pipewire".to_string()),
        configured_device: "alsa/hw:CARD=DAC,DEV=0".to_string(),
        active_device: "auto".to_string(),
        device_fallback_active: true,
        audio_exclusive: false,
        exclusive_supported: false,
        ..Default::default()
    };
    let dsp_screen = render_screen(&mut app, 96, 32);
    assert!(dsp_screen.contains("Active DSP"));
    assert!(dsp_screen.contains("Shared"));
    assert!(dsp_screen.contains("Live Stream"));
    assert!(dsp_screen.contains("OPUS · VBR"));
    assert!(dsp_screen.contains("10-Band EQ (Bass Boost)"));
    assert!(dsp_screen.contains("Dynamic Loudnorm"));
    assert!(dsp_screen.contains("Speed (1.25x)"));
    assert!(dsp_screen.contains("Resampled (44.1 kHz → 48 kHz)"));
    assert!(dsp_screen.contains("Selected output device is unavailable"));

    // Case 3: Exclusive requested on unsupported backend bypasses DSP while showing shared + notice
    app.config.audio_exclusive = true;
    app.audio_pipeline.audio_exclusive = true;
    let excl_unsupported_screen = render_screen(&mut app, 96, 32);
    assert!(excl_unsupported_screen.contains("Bit-Transparent"));
    assert!(excl_unsupported_screen.contains("Shared"));
    assert!(excl_unsupported_screen.contains("Exclusive mode requires a direct ALSA"));

    // Tiny terminal does not panic.
    let _ = render_screen(&mut app, 28, 8);
}

#[tokio::test]
async fn equalizer_modal_renders_custom_presets_save_prompt_and_device_auto_eq() {
    use ratatui::backend::TestBackend;
    use ratatui::Terminal;
    use sonata_runtime::config::AppConfig;

    let render_eq = |app: &mut crate::app::App, w: u16, h: u16| -> String {
        let mut term = Terminal::new(TestBackend::new(w, h)).expect("terminal");
        term.draw(|f| super::render(f, f.area(), app))
            .expect("draw eq");
        (0..h)
            .map(|y| {
                (0..w)
                    .map(|x| term.backend().buffer()[(x, y)].symbol())
                    .collect::<String>()
            })
            .collect::<Vec<_>>()
            .join("\n")
    };

    let mut cfg = AppConfig {
        eq_enabled: true,
        eq_bands_db: [2.0, 0.5, 0.0, -0.5, 1.0, 0.0, 0.0, 0.0, 0.0, 0.0],
        device_auto_eq_enabled: true,
        ..Default::default()
    };
    cfg.upsert_custom_eq_preset("Warm Studio", cfg.eq_bands_db)
        .expect("custom preset");
    assert!(cfg.set_device_eq_profile("auto", Some("Warm Studio")));

    let (mut app, _srx, _arx) = crate::app::App::new_for_test(cfg);
    app.select_custom_eq_preset(0);
    app.modal = crate::app::ActiveModal::Equalizer { selected_band: 0 };

    let screen = render_eq(&mut app, 92, 32);
    assert!(screen.contains("Custom Presets"));
    assert!(screen.contains("[Warm Studio]"));
    assert!(screen.contains("Auto-EQ per Device"));
    assert!(screen.contains("Device Preset"));
    assert!(screen.contains("Warm Studio"));
    assert!(screen.contains("s: Save  d/Del: Delete  a: Auto-EQ  b: Bind Device"));

    app.eq_save_input = Some("Night Mix".to_string());
    let save_screen = render_eq(&mut app, 92, 32);
    assert!(save_screen.contains("Save custom preset name:"));
    assert!(save_screen.contains("> Night Mix"));
    assert!(save_screen.contains("Enter: Save Preset  Esc: Cancel"));

    let _ = render_eq(&mut app, 28, 8);
}

#[test]
fn help_lines_include_localized_lyrics_offset_shortcut() {
    use sonata_runtime::i18n::{strings, AppLanguage};

    for lang in [AppLanguage::En, AppLanguage::Tr, AppLanguage::Ru] {
        let s = strings(lang);
        let lines = localized_help_lines(lang);
        assert!(
            lines.iter().any(|line| line == s.tui_help_lyrics_offset),
            "missing localized lyrics offset help line for {lang:?}"
        );
        assert!(
            lines.iter().any(|line| line == s.tui_help_playlist_io),
            "missing localized playlist IO help line for {lang:?}"
        );
    }
}

#[tokio::test]
async fn import_playlist_modal_renders_localized_prompt_and_hint() {
    use ratatui::backend::TestBackend;
    use ratatui::Terminal;
    use sonata_runtime::config::AppConfig;
    use sonata_runtime::i18n::{strings, AppLanguage};

    let render_screen = |app: &mut crate::app::App, w: u16, h: u16| -> String {
        let mut term = Terminal::new(TestBackend::new(w, h)).expect("terminal");
        term.draw(|f| super::render(f, f.area(), app))
            .expect("draw import modal");
        (0..h)
            .map(|y| {
                (0..w)
                    .map(|x| term.backend().buffer()[(x, y)].symbol())
                    .collect::<String>()
            })
            .collect::<Vec<_>>()
            .join("\n")
    };

    let cfg = AppConfig {
        language: AppLanguage::Tr,
        ..Default::default()
    };
    let (mut app, _srx, _arx) = crate::app::App::new_for_test(cfg);
    app.modal = crate::app::ActiveModal::ImportPlaylist {
        buf: "/tmp/test-list.m3u8".to_string(),
    };
    let s = strings(AppLanguage::Tr);
    let screen = render_screen(&mut app, 84, 24);
    assert!(screen.contains(s.personal_playlists));
    assert!(screen.contains(s.tui_import_playlist_prompt));
    assert!(screen.contains("> /tmp/test-list.m3u8"));
    assert!(screen.contains(s.tui_import_playlist_hint));

    let _ = render_screen(&mut app, 28, 8);

    // Ensure remote/persisted names in AddToPlaylist strip ANSI/OSC escapes.
    app.visible_tracks.push(sonata_core::providers::Track {
        id: "test-track-1".to_string(),
        title: "Test Track".to_string(),
        artist: "Test Artist".to_string(),
        album: String::new(),
        duration_secs: None,
        thumbnail_url: None,
        source: sonata_core::providers::ProviderSource::YouTubeMusic,
        audio_badge: None,
        set_video_id: None,
        liked: false,
        album_id: None,
        is_explicit: false,
    });
    app.focus = crate::app::FocusPane::Tracks;
    app.track_table_state.select(Some(0));
    app.personal_playlists
        .push(sonata_core::playlists::PersonalPlaylist {
            id: "ppl-ansi".to_string(),
            name: "\x1b]52;c;evil\x07SafeName".to_string(),
            tracks: Vec::new(),
            created_at_epoch_secs: 0,
            updated_at_epoch_secs: 0,
        });
    app.modal = crate::app::ActiveModal::AddToPlaylist(0);
    let add_screen = render_screen(&mut app, 84, 24);
    assert!(add_screen.contains("SafeName"));
    assert!(!add_screen.contains("evil"));
}

#[tokio::test]
async fn deezer_playlists_remain_visible_even_with_legacy_spotify_provider_mode() {
    use sonata_core::providers::{CatalogProvider, Playlist, ProviderSource};
    use sonata_runtime::config::{AppConfig, ProviderMode};

    let cfg = AppConfig {
        provider_mode: ProviderMode::Spotify,
        ..Default::default()
    };
    let (mut app, _srx, _arx) = crate::app::App::new_for_test(cfg);
    let _ = app
        .catalog
        .set_active_provider(CatalogProvider::Deezer, None)
        .await;
    app.ytm_playlists = vec![
        Playlist {
            id: sonata_core::providers::DEEZER_LIKED_ID.to_string(),
            name: "Liked Songs".to_string(),
            source: ProviderSource::Deezer,
            track_count: Some(12),
            thumbnail_url: None,
            is_owned: true,
        },
        Playlist {
            id: "deezer:playlist:42".to_string(),
            name: "Late Night Jazz".to_string(),
            source: ProviderSource::Deezer,
            track_count: Some(8),
            thumbnail_url: None,
            is_owned: true,
        },
    ];
    app.rebuild_sidebar();

    let visible_names: Vec<String> = app
        .sidebar_items
        .iter()
        .filter_map(|item| match item {
            crate::app::SidebarEntry::Playlist(p) => Some(p.name.clone()),
            _ => None,
        })
        .collect();
    assert_eq!(visible_names, vec!["Liked Songs", "Late Night Jazz"]);
}

#[tokio::test]
async fn settings_models_status_reports_per_model_health_and_cached_counts() {
    use sonata_core::automix::{SonataModelKind, CLAP_AUDIO_MODEL_VERSION, CLAP_EMBEDDING_DIM};
    use sonata_core::stats::TasteClusterSummary;
    use sonata_runtime::automix::AutomixService;
    use sonata_runtime::config::AppConfig;

    let (mut app, _srx, _arx) = App::new_for_test(AppConfig::default());
    let models_dir = app.paths.automix_models_dir().join("isolated_clap_only");
    let _ = std::fs::remove_dir_all(&models_dir);
    std::fs::create_dir_all(&models_dir).expect("models dir");
    let clap_spec = SonataModelKind::ClapAudio.spec();
    let clap_file = std::fs::File::create(models_dir.join(clap_spec.filename)).expect("file");
    clap_file.set_len(128).expect("set_len");

    let db = app.cache_db.as_ref().expect("cache db");
    let fp16 =
        sonata_core::discovery::profile::encode_embedding_fp16(&vec![0.1; CLAP_EMBEDDING_DIM]);
    db.upsert_clap_embedding("t-c1", "song|artist", CLAP_AUDIO_MODEL_VERSION, &fp16, "[]")
        .expect("upsert clap");

    app.automix_service = AutomixService::new(models_dir, app.cache_db.clone());
    app.discovery_candidate_count = 42;
    app.discovery_last_sync_summary = Some("Discovery ok".to_string());
    app.taste_clusters = Some(TasteClusterSummary {
        cluster_count: 3,
        total_samples: 18,
        top_moods: vec![("energy".to_string(), 0.9)],
    });

    let entries = build_settings_entries(&app);
    assert!(entries.iter().any(|e| e.row == SettingsRow::ClapModel));
    assert!(entries.iter().any(|e| e.row == SettingsRow::Discovery));
    assert!(entries.iter().any(|e| e.row == SettingsRow::HfAutoUpdate));

    let models_row = entries
        .iter()
        .find(|e| e.row == SettingsRow::ModelsStatus)
        .expect("models status row");
    assert!(models_row.adjustable);
    match &models_row.value {
        SettingValueKind::Text(txt) => {
            assert!(txt.contains("CLAP ") && txt.contains("(1)"), "got {txt}");
            assert!(txt.contains("BeatThis ✗"), "got {txt}");
            assert!(txt.contains("SileroVAD ✗"), "got {txt}");
            assert!(txt.contains("Discovery 42"), "got {txt}");
            assert!(txt.contains("Discovery ok"), "got {txt}");
        }
        _ => panic!("expected text value for ModelsStatus"),
    }

    let stats_row = entries
        .iter()
        .find(|e| e.row == SettingsRow::ListeningStats)
        .expect("listening stats row");
    match &stats_row.value {
        SettingValueKind::Text(txt) => {
            assert!(txt.contains("42 disc"), "got {txt}");
            assert!(txt.contains("3c (18)"), "got {txt}");
            assert!(txt.contains("energy"), "got {txt}");
        }
        _ => panic!("expected text value for ListeningStats"),
    }
}

#[tokio::test]
async fn personal_mixes_modal_renders_list_and_tracks() {
    use ratatui::backend::TestBackend;
    use ratatui::Terminal;
    use sonata_core::mixes::{MixKind, MixReason, MixSnapshot, MixTrack};
    use sonata_core::providers::{ProviderSource, Track};
    use sonata_runtime::config::AppConfig;

    let render_mixes = |app: &mut crate::app::App, w: u16, h: u16| -> String {
        let mut term = Terminal::new(TestBackend::new(w, h)).expect("terminal");
        term.draw(|f| super::render(f, f.area(), app))
            .expect("draw personal mixes");
        (0..h)
            .map(|y| {
                (0..w)
                    .map(|x| term.backend().buffer()[(x, y)].symbol())
                    .collect::<String>()
            })
            .collect::<Vec<_>>()
            .join("\n")
    };

    let (mut app, _srx, _arx) = crate::app::App::new_for_test(AppConfig::default());
    let track = Track {
        id: "test-mix-track-1".to_string(),
        title: "Test Mix Song".to_string(),
        artist: "Test Mix Artist".to_string(),
        album: "Test Mix Album".to_string(),
        duration_secs: Some(200),
        thumbnail_url: None,
        source: ProviderSource::YouTubeMusic,
        audio_badge: None,
        set_video_id: None,
        liked: false,
        album_id: None,
        is_explicit: false,
    };
    app.personal_mixes = vec![MixSnapshot {
        id: "mix-on-repeat".to_string(),
        kind: MixKind::OnRepeat,
        title: "On Repeat".to_string(),
        subtitle: "Your synthetic mix".to_string(),
        seed: 42,
        config_version: 1,
        generated_at_unix: 1000,
        is_personalized: true,
        skipped_missing_count: 0,
        used_clap_count: 1,
        used_listening_events: 5,
        tracks: vec![MixTrack {
            track,
            score: 1.0,
            reason: MixReason::PlayedRecently { count: 3, days: 7 },
            cluster_id: None,
        }],
    }];

    app.modal = crate::app::ActiveModal::PersonalMixes {
        selected: 0,
        open_mix_idx: None,
        track_cursor: 0,
    };
    let list_screen = render_mixes(&mut app, 100, 28);
    assert!(list_screen.contains("On Repeat"), "got:\n{list_screen}");
    assert!(list_screen.contains("CLAP"), "got:\n{list_screen}");

    app.modal = crate::app::ActiveModal::PersonalMixes {
        selected: 0,
        open_mix_idx: Some(0),
        track_cursor: 0,
    };
    let tracks_screen = render_mixes(&mut app, 100, 28);
    assert!(
        tracks_screen.contains("Test Mix Song"),
        "got:\n{tracks_screen}"
    );
    assert!(
        tracks_screen.contains("Test Mix Artist"),
        "got:\n{tracks_screen}"
    );
}
