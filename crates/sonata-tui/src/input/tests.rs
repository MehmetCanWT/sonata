//! Unit tests for TUI keyboard routing across settings, audio DSP, lyrics offset, and playlist IO.
//!
//! 1. **Equalizer & Audio Pipeline**: Verifies band step/clamp, custom preset save/delete, device Auto-EQ binding, and pipeline shortcuts.
//! 2. **Settings & Navigation**: Verifies settings row sub-modal navigation, automix toggles, and text input sanitization.
//! 3. **Lyrics & Playlist IO**: Verifies lyrics offset shortcuts and M3U8/JSON import/export/dedup bindings without search collisions.

use super::handle_key;
use crate::app::{ActiveModal, App};
use crate::ui::modals::{settings_row_index, SettingsRow};
use crossterm::event::{KeyCode, KeyEvent, KeyModifiers};
use sonata_runtime::config::{
    AppConfig, EqPreset, NormalizationMode, EQ_BAND_COUNT, EQ_MAX_DB, EQ_MIN_DB,
};
use sonata_runtime::player::{AudioOutputDevice, SessionCommand};
use std::sync::atomic::Ordering;

fn key(code: KeyCode) -> KeyEvent {
    KeyEvent::new(code, KeyModifiers::NONE)
}

#[tokio::test]
async fn equalizer_modal_keybindings_and_deferred_save() {
    let (mut app, _srx, _arx) = App::new_for_test(AppConfig::default());
    app.pending_session_cmds.clear();

    // 'A' opens Equalizer modal on band 0.
    handle_key(&mut app, key(KeyCode::Char('A')));
    assert_eq!(app.modal, ActiveModal::Equalizer { selected_band: 0 });

    // Left wraps 0 -> 9, Right wraps 9 -> 0, Right advances 0 -> 1.
    handle_key(&mut app, key(KeyCode::Left));
    assert_eq!(
        app.modal,
        ActiveModal::Equalizer {
            selected_band: EQ_BAND_COUNT - 1
        }
    );
    handle_key(&mut app, key(KeyCode::Right));
    assert_eq!(app.modal, ActiveModal::Equalizer { selected_band: 0 });
    handle_key(&mut app, key(KeyCode::Char('l')));
    assert_eq!(app.modal, ActiveModal::Equalizer { selected_band: 1 });

    // Up/Down adjusts selected band by ±0.5 dB without flushing config to disk on each step.
    let saves_before = app.config_save_count.load(Ordering::Relaxed);
    handle_key(&mut app, key(KeyCode::Up));
    handle_key(&mut app, key(KeyCode::Char('k')));
    assert_eq!(app.config.eq_bands_db[1], 1.0);
    assert!(app.config_dirty);
    assert_eq!(app.config_save_count.load(Ordering::Relaxed), saves_before);
    assert!(app.pending_session_cmds.iter().any(|cmd| matches!(
        cmd,
        SessionCommand::SetEqualizer { bands_db, .. } if (bands_db[1] - 1.0).abs() < 1e-4
    )));

    handle_key(&mut app, key(KeyCode::Down));
    assert_eq!(app.config.eq_bands_db[1], 0.5);

    // Clamping at EQ_MAX_DB and EQ_MIN_DB.
    app.config.eq_bands_db[1] = EQ_MAX_DB;
    handle_key(&mut app, key(KeyCode::Up));
    assert_eq!(app.config.eq_bands_db[1], EQ_MAX_DB);
    app.config.eq_bands_db[1] = EQ_MIN_DB;
    handle_key(&mut app, key(KeyCode::Down));
    assert_eq!(app.config.eq_bands_db[1], EQ_MIN_DB);

    // Space toggles EQ enabled and persists.
    handle_key(&mut app, key(KeyCode::Char(' ')));
    assert!(app.config.eq_enabled);
    assert!(!app.config_dirty);
    assert!(app.config_save_count.load(Ordering::Relaxed) > saves_before);

    // p / P cycles built-in presets.
    app.config.eq_bands_db = [0.0; EQ_BAND_COUNT];
    handle_key(&mut app, key(KeyCode::Char('p')));
    assert_eq!(app.config.eq_bands_db, EqPreset::Harman.bands_db().unwrap());
    handle_key(&mut app, key(KeyCode::Char('P')));
    assert_eq!(app.config.eq_bands_db, EqPreset::Flat.bands_db().unwrap());

    // n / N cycles normalization mode.
    handle_key(&mut app, key(KeyCode::Char('n')));
    assert_eq!(
        app.config.normalization_mode,
        NormalizationMode::ReplayGainTrack
    );
    handle_key(&mut app, key(KeyCode::Char('N')));
    assert_eq!(app.config.normalization_mode, NormalizationMode::Off);

    // r resets bands to Flat.
    handle_key(&mut app, key(KeyCode::Char('p')));
    assert_ne!(app.config.eq_bands_db, [0.0; EQ_BAND_COUNT]);
    handle_key(&mut app, key(KeyCode::Char('r')));
    assert_eq!(app.config.eq_bands_db, [0.0; EQ_BAND_COUNT]);

    // Live adjust then Esc flushes dirty config and closes modal.
    let saves_before_close = app.config_save_count.load(Ordering::Relaxed);
    handle_key(&mut app, key(KeyCode::Up));
    assert!(app.config_dirty);
    handle_key(&mut app, key(KeyCode::Esc));
    assert_eq!(app.modal, ActiveModal::None);
    assert!(!app.config_dirty);
    assert_eq!(
        app.config_save_count.load(Ordering::Relaxed),
        saves_before_close + 1
    );
}

#[tokio::test]
async fn settings_rows_handle_normalization_equalizer_and_submodal_indices() {
    let (mut app, _srx, _arx) = App::new_for_test(AppConfig::default());

    // Normalization row cycles forward/backward with Right/Enter/Left.
    app.modal = ActiveModal::Settings(settings_row_index(&app, SettingsRow::Normalization));
    handle_key(&mut app, key(KeyCode::Right));
    assert_eq!(
        app.config.normalization_mode,
        NormalizationMode::ReplayGainTrack
    );
    handle_key(&mut app, key(KeyCode::Enter));
    assert_eq!(
        app.config.normalization_mode,
        NormalizationMode::ReplayGainAlbum
    );
    handle_key(&mut app, key(KeyCode::Left));
    assert_eq!(
        app.config.normalization_mode,
        NormalizationMode::ReplayGainTrack
    );

    // Equalizer row toggles EQ on Left/Right and opens Equalizer modal on Enter.
    app.modal = ActiveModal::Settings(settings_row_index(&app, SettingsRow::Equalizer));
    assert!(!app.config.eq_enabled);
    handle_key(&mut app, key(KeyCode::Right));
    assert!(app.config.eq_enabled);
    handle_key(&mut app, key(KeyCode::Left));
    assert!(!app.config.eq_enabled);
    handle_key(&mut app, key(KeyCode::Enter));
    assert_eq!(app.modal, ActiveModal::Equalizer { selected_band: 0 });

    // Enable Connect so ConnectName is visible too.
    app.config.connect_enabled = true;
    // Verify shifted sub-modal return indices stay aligned.
    for row_enum in [
        SettingsRow::LocalMusic,
        SettingsRow::Servers,
        SettingsRow::AudioPipeline,
        SettingsRow::DownloadsDir,
        SettingsRow::LastFm,
        SettingsRow::ListenBrainz,
        SettingsRow::Connect,
        SettingsRow::ConnectName,
    ] {
        let row = settings_row_index(&app, row_enum);
        app.modal = ActiveModal::Settings(row);
        handle_key(&mut app, key(KeyCode::Enter));
        assert_ne!(app.modal, ActiveModal::Settings(row));
        handle_key(&mut app, key(KeyCode::Esc));
        assert_eq!(app.modal, ActiveModal::Settings(row));
    }
}

#[tokio::test]
async fn audio_pipeline_modal_keybind_and_settings_audio_rows() {
    let (mut app, _srx, _arx) = App::new_for_test(AppConfig::default());
    app.pending_session_cmds.clear();
    app.audio_devices = vec![
        AudioOutputDevice::new("auto", "Auto"),
        AudioOutputDevice::new("alsa/hw:CARD=DAC,DEV=0", "USB DAC"),
    ];

    // Global 'I' opens AudioPipeline modal and 'r' refreshes devices.
    handle_key(&mut app, key(KeyCode::Char('I')));
    assert_eq!(app.modal, ActiveModal::AudioPipeline);
    handle_key(&mut app, key(KeyCode::Char('r')));
    assert!(matches!(
        app.pending_session_cmds.back(),
        Some(SessionCommand::RefreshAudioDevices)
    ));

    // 'o' jumps directly to Settings Audio Output Device row.
    handle_key(&mut app, key(KeyCode::Char('o')));
    assert_eq!(
        app.modal,
        ActiveModal::Settings(settings_row_index(&app, SettingsRow::AudioDevice))
    );

    // Right/Left cycles audio device; 'r' on device row refreshes devices.
    handle_key(&mut app, key(KeyCode::Right));
    assert_eq!(app.config.audio_device, "alsa/hw:CARD=DAC,DEV=0");
    app.pending_session_cmds.clear();
    handle_key(&mut app, key(KeyCode::Char('r')));
    assert!(matches!(
        app.pending_session_cmds.back(),
        Some(SessionCommand::RefreshAudioDevices)
    ));
    handle_key(&mut app, key(KeyCode::Left));
    assert_eq!(app.config.audio_device, "auto");

    // Exclusive mode row toggles on Enter/Right/Left.
    app.modal = ActiveModal::Settings(settings_row_index(&app, SettingsRow::AudioExclusive));
    assert!(!app.config.audio_exclusive);
    handle_key(&mut app, key(KeyCode::Enter));
    assert!(app.config.audio_exclusive);
    handle_key(&mut app, key(KeyCode::Left));
    assert!(!app.config.audio_exclusive);

    // Close global 'I' with Enter/q/I returns to ActiveModal::None.
    app.modal = ActiveModal::None;
    for close_key in [
        KeyCode::Char('I'),
        KeyCode::Esc,
        KeyCode::Char('q'),
        KeyCode::Enter,
    ] {
        handle_key(&mut app, key(KeyCode::Char('I')));
        assert_eq!(app.modal, ActiveModal::AudioPipeline);
        handle_key(&mut app, key(close_key));
        assert_eq!(app.modal, ActiveModal::None);
    }
}

#[tokio::test]
async fn equalizer_custom_preset_save_delete_cycle_and_device_binding_keys() {
    let (mut app, _srx, _arx) = App::new_for_test(AppConfig::default());
    let s = sonata_runtime::i18n::strings(app.config.language);

    handle_key(&mut app, key(KeyCode::Char('A')));
    assert_eq!(app.modal, ActiveModal::Equalizer { selected_band: 0 });
    handle_key(&mut app, key(KeyCode::Up));
    handle_key(&mut app, key(KeyCode::Up));

    // 's' opens inline save prompt; Esc cancels without saving.
    handle_key(&mut app, key(KeyCode::Char('s')));
    assert_eq!(app.eq_save_input.as_deref(), Some(""));
    handle_key(&mut app, key(KeyCode::Char('X')));
    assert_eq!(app.eq_save_input.as_deref(), Some("X"));
    handle_key(&mut app, key(KeyCode::Esc));
    assert_eq!(app.eq_save_input, None);
    assert_eq!(app.modal, ActiveModal::Equalizer { selected_band: 0 });
    assert!(app.config.custom_eq_presets.is_empty());

    // Reserved built-in name shows error and keeps save prompt open.
    handle_key(&mut app, key(KeyCode::Char('s')));
    for ch in "Flat".chars() {
        handle_key(&mut app, key(KeyCode::Char(ch)));
    }
    handle_key(&mut app, key(KeyCode::Enter));
    assert_eq!(app.status_line, s.eq_preset_invalid_name);
    assert_eq!(app.eq_save_input.as_deref(), Some("Flat"));
    handle_key(&mut app, key(KeyCode::Esc));

    // Valid name saves and closes inline prompt.
    handle_key(&mut app, key(KeyCode::Char('s')));
    for ch in "Studio".chars() {
        handle_key(&mut app, key(KeyCode::Char(ch)));
    }
    handle_key(&mut app, key(KeyCode::Enter));
    assert_eq!(app.eq_save_input, None);
    assert_eq!(app.config.custom_eq_presets.len(), 1);
    assert_eq!(app.config.custom_eq_presets[0].name, "Studio");

    // 'p'/'P' cycles built-ins and custom presets; 'd' protects built-ins and Delete removes custom.
    handle_key(&mut app, key(KeyCode::Char('p')));
    assert_eq!(app.config.eq_bands_db, EqPreset::Flat.bands_db().unwrap());
    handle_key(&mut app, key(KeyCode::Char('d')));
    assert_eq!(app.status_line, s.eq_preset_delete_builtin_err);
    handle_key(&mut app, key(KeyCode::Char('P')));
    assert_eq!(app.current_eq_preset_label(), "Studio");
    handle_key(&mut app, key(KeyCode::Delete));
    assert!(app.config.custom_eq_presets.is_empty());
    assert!(app.status_line.contains(s.eq_preset_deleted));

    // 'b'/'B' cycles device EQ binding and 'a' toggles Auto-EQ.
    assert_eq!(app.config.device_eq_profiles.get("auto"), None);
    handle_key(&mut app, key(KeyCode::Char('b')));
    assert_eq!(
        app.config
            .device_eq_profiles
            .get("auto")
            .map(String::as_str),
        Some("Flat")
    );
    handle_key(&mut app, key(KeyCode::Char('b')));
    assert_eq!(
        app.config
            .device_eq_profiles
            .get("auto")
            .map(String::as_str),
        Some("Harman")
    );
    handle_key(&mut app, key(KeyCode::Char('b')));
    assert_eq!(
        app.config
            .device_eq_profiles
            .get("auto")
            .map(String::as_str),
        Some("Bass Boost")
    );
    handle_key(&mut app, key(KeyCode::Char('B')));
    handle_key(&mut app, key(KeyCode::Char('B')));
    handle_key(&mut app, key(KeyCode::Char('B')));
    assert_eq!(app.config.device_eq_profiles.get("auto"), None);

    assert!(app.config.device_auto_eq_enabled);
    handle_key(&mut app, key(KeyCode::Char('a')));
    assert!(!app.config.device_auto_eq_enabled);
    handle_key(&mut app, key(KeyCode::Char('b')));
    handle_key(&mut app, key(KeyCode::Char('b')));
    handle_key(&mut app, key(KeyCode::Char('b')));
    handle_key(&mut app, key(KeyCode::Char('a')));
    assert!(app.config.device_auto_eq_enabled);
    assert!(app.config.eq_enabled);
    assert_eq!(
        app.config.eq_bands_db,
        EqPreset::BassBoost.bands_db().unwrap()
    );
}

#[tokio::test]
async fn lyrics_offset_normal_mode_keybindings_step_and_reset_without_search_collision() {
    use crate::app::FocusPane;
    use sonata_core::providers::{ProviderSource, Track};

    let (mut app, _srx, _arx) = App::new_for_test(AppConfig::default());
    app.focus = FocusPane::Tracks;
    app.playback.queue = vec![Track {
        id: "test-track-1".to_string(),
        title: "Test Song".to_string(),
        artist: "Test Artist".to_string(),
        album: "Test Album".to_string(),
        album_id: None,
        duration_secs: Some(210),
        thumbnail_url: None,
        source: ProviderSource::YouTubeMusic,
        liked: false,
        is_explicit: false,
        set_video_id: None,
        audio_badge: None,
    }];
    app.playback.current_index = Some(0);

    handle_key(&mut app, key(KeyCode::Char('}')));
    assert_eq!(app.lyrics_offset_ms, 100);
    handle_key(&mut app, key(KeyCode::Char('}')));
    assert_eq!(app.lyrics_offset_ms, 200);
    handle_key(&mut app, key(KeyCode::Char('{')));
    assert_eq!(app.lyrics_offset_ms, 100);
    handle_key(&mut app, key(KeyCode::Char('\\')));
    assert_eq!(app.lyrics_offset_ms, 0);

    // Search input continues to accept '{', '}', and '\\' literally.
    app.focus = FocusPane::SearchInput;
    handle_key(&mut app, key(KeyCode::Char('{')));
    handle_key(&mut app, key(KeyCode::Char('}')));
    handle_key(&mut app, key(KeyCode::Char('\\')));
    assert_eq!(app.search_query, "{}\\");
    assert_eq!(app.lyrics_offset_ms, 0);
}

#[tokio::test]
async fn playlist_io_import_export_and_dedup_keybindings_without_search_collision() {
    use crate::app::FocusPane;
    use std::time::Duration;

    let (mut app, _srx, mut arx) = App::new_for_test(AppConfig::default());
    let s = sonata_runtime::i18n::strings(app.config.language);
    app.focus = FocusPane::Tracks;

    let temp_root = app.test_temp_root.clone().expect("temp root");
    let import_path = temp_root.join("test-mix.m3u8");
    let m3u8_content = "\
#EXTM3U
#PLAYLIST:Test Mix
#EXTINF:180,Test Artist - Test Song One
#EXT-SONATA-ID:test-track-1
https://music.youtube.com/watch?v=test-track-1
#EXTINF:180,Test Artist - Test Song One (Official Audio)
#EXT-SONATA-ID:test-track-dup
https://music.youtube.com/watch?v=test-track-dup
#EXTINF:200,Test Artist - Test Song Two
#EXT-SONATA-ID:test-track-2
https://music.youtube.com/watch?v=test-track-2
";
    std::fs::write(&import_path, m3u8_content).expect("write test m3u8");

    // 'u' opens ImportPlaylist modal; typing and Esc cancels cleanly.
    handle_key(&mut app, key(KeyCode::Char('u')));
    assert_eq!(
        app.modal,
        ActiveModal::ImportPlaylist { buf: String::new() }
    );
    handle_key(&mut app, key(KeyCode::Char('a')));
    handle_key(&mut app, key(KeyCode::Backspace));
    handle_key(&mut app, key(KeyCode::Esc));
    assert_eq!(app.modal, ActiveModal::None);
    assert!(app.personal_playlists.is_empty());

    // 'u' -> enter path -> Enter imports playlist and opens it.
    handle_key(&mut app, key(KeyCode::Char('u')));
    for ch in import_path.to_string_lossy().chars() {
        handle_key(&mut app, key(KeyCode::Char(ch)));
    }
    handle_key(&mut app, key(KeyCode::Enter));
    assert_eq!(app.modal, ActiveModal::None);

    let deadline = tokio::time::Instant::now() + Duration::from_secs(3);
    while tokio::time::Instant::now() < deadline && app.personal_playlists.is_empty() {
        if let Ok(Some(ev)) = tokio::time::timeout(Duration::from_millis(50), arx.recv()).await {
            app.handle_app_event(ev);
        }
    }
    assert_eq!(app.personal_playlists.len(), 1);
    assert_eq!(app.personal_playlists[0].name, "Test Mix");
    assert_eq!(
        app.current_playlist_id.as_deref(),
        Some(app.personal_playlists[0].id.as_str())
    );
    assert_eq!(app.visible_tracks.len(), 3);
    assert!(app.status_line.contains(s.playlist_imported));

    // 'U' deduplicates active personal playlist and refreshes visible tracks.
    handle_key(&mut app, key(KeyCode::Char('U')));
    let deadline = tokio::time::Instant::now() + Duration::from_secs(3);
    while tokio::time::Instant::now() < deadline
        && (!app.status_line.contains(s.playlist_dedup_removed) || app.visible_tracks.len() != 2)
    {
        if let Ok(Some(ev)) = tokio::time::timeout(Duration::from_millis(50), arx.recv()).await {
            app.handle_app_event(ev);
        }
    }
    assert_eq!(app.visible_tracks.len(), 2);
    assert_eq!(app.personal_playlists[0].tracks.len(), 2);
    assert!(app.status_line.contains(s.playlist_dedup_removed));

    // Second 'U' reports no duplicates found.
    handle_key(&mut app, key(KeyCode::Char('U')));
    let deadline = tokio::time::Instant::now() + Duration::from_secs(3);
    while tokio::time::Instant::now() < deadline && !app.status_line.contains(s.playlist_dedup_none)
    {
        if let Ok(Some(ev)) = tokio::time::timeout(Duration::from_millis(50), arx.recv()).await {
            app.handle_app_event(ev);
        }
    }
    assert!(app.status_line.contains(s.playlist_dedup_none));

    // 'M' exports M3U8 and 'J' exports JSON into downloads_dir/playlists.
    let export_dir = app.config.effective_downloads_dir().join("playlists");
    handle_key(&mut app, key(KeyCode::Char('M')));
    let deadline = tokio::time::Instant::now() + Duration::from_secs(3);
    while tokio::time::Instant::now() < deadline && !app.status_line.contains(s.playlist_exported) {
        if let Ok(Some(ev)) = tokio::time::timeout(Duration::from_millis(50), arx.recv()).await {
            app.handle_app_event(ev);
        }
    }
    let m3u8_out = export_dir.join("Test Mix.m3u8");
    assert!(m3u8_out.is_file());
    let m3u8_written = std::fs::read_to_string(&m3u8_out).expect("read exported m3u8");
    assert!(m3u8_written.contains("#EXTM3U"));
    assert!(m3u8_written.contains("#PLAYLIST:Test Mix"));
    assert!(app.status_line.contains(s.playlist_exported));

    app.status_line.clear();
    handle_key(&mut app, key(KeyCode::Char('J')));
    let deadline = tokio::time::Instant::now() + Duration::from_secs(3);
    while tokio::time::Instant::now() < deadline && !app.status_line.contains(s.playlist_exported) {
        if let Ok(Some(ev)) = tokio::time::timeout(Duration::from_millis(50), arx.recv()).await {
            app.handle_app_event(ev);
        }
    }
    let json_out = export_dir.join("Test Mix.json");
    assert!(json_out.is_file());
    let json_written = std::fs::read_to_string(&json_out).expect("read exported json");
    assert!(json_written.contains("\"version\": 1"));
    assert!(json_written.contains("Test Mix"));
    assert!(app.status_line.contains(s.playlist_exported));

    // 'U' on a non-personal playlist shows localized personal-only notice.
    app.current_playlist_id = Some("VLPL_TEST".to_string());
    handle_key(&mut app, key(KeyCode::Char('U')));
    assert_eq!(app.status_line, s.playlist_dedup_personal_only);

    // SearchInput continues to accept 'u', 'M', 'J', 'U' literally.
    app.focus = FocusPane::SearchInput;
    for ch in ['u', 'M', 'J', 'U'] {
        handle_key(&mut app, key(KeyCode::Char(ch)));
    }
    assert_eq!(app.search_query, "uMJU");
    assert_eq!(app.modal, ActiveModal::None);
}

#[tokio::test]
async fn settings_automix_rows_toggle_config_and_enqueue_session_command() {
    let (mut app, _srx, _arx) = App::new_for_test(AppConfig::default());
    app.pending_session_cmds.clear();
    assert!(!app.config.automix_enabled);

    app.modal = ActiveModal::Settings(settings_row_index(&app, SettingsRow::Automix));
    handle_key(&mut app, key(KeyCode::Enter));
    assert!(app.config.automix_enabled);
    assert!(matches!(
        app.pending_session_cmds.back(),
        Some(SessionCommand::SetAutomix(true))
    ));

    // AutomixModels row appears once Automix is enabled.
    app.modal = ActiveModal::Settings(settings_row_index(&app, SettingsRow::AutomixModels));
    handle_key(&mut app, key(KeyCode::Delete));
    let s = sonata_runtime::i18n::strings(app.config.language);
    assert_eq!(app.status_line, s.automix_models_deleted_notice);

    app.modal = ActiveModal::Settings(settings_row_index(&app, SettingsRow::Automix));
    handle_key(&mut app, key(KeyCode::Left));
    assert!(!app.config.automix_enabled);
    assert!(matches!(
        app.pending_session_cmds.back(),
        Some(SessionCommand::SetAutomix(false))
    ));
}

#[tokio::test]
async fn text_inputs_ignore_ctrl_alt_and_control_characters() {
    use crate::app::FocusPane;
    let (mut app, _srx, _arx) = App::new_for_test(AppConfig::default());
    app.focus = FocusPane::SearchInput;
    handle_key(
        &mut app,
        KeyEvent::new(KeyCode::Char('u'), KeyModifiers::CONTROL),
    );
    handle_key(
        &mut app,
        KeyEvent::new(KeyCode::Char('x'), KeyModifiers::ALT),
    );
    handle_key(&mut app, key(KeyCode::Char('\x1b')));
    handle_key(&mut app, key(KeyCode::Char('a')));
    assert_eq!(app.search_query, "a");

    app.modal = ActiveModal::CreatePlaylist {
        buf: String::new(),
        personal: true,
    };
    handle_key(
        &mut app,
        KeyEvent::new(KeyCode::Char('k'), KeyModifiers::CONTROL),
    );
    handle_key(&mut app, key(KeyCode::Char('p')));
    assert_eq!(
        app.modal,
        ActiveModal::CreatePlaylist {
            buf: "p".to_string(),
            personal: true,
        }
    );
}

#[tokio::test]
async fn settings_auto_download_liked_row_toggles_config() {
    let (mut app, _srx, _arx) = App::new_for_test(AppConfig::default());
    assert!(!app.config.auto_download_liked);

    app.modal = ActiveModal::Settings(settings_row_index(&app, SettingsRow::AutoDownloadLiked));
    handle_key(&mut app, key(KeyCode::Enter));
    assert!(app.config.auto_download_liked);

    handle_key(&mut app, key(KeyCode::Left));
    assert!(!app.config.auto_download_liked);

    // Tab switches category tabs and resets cursor to 0.
    handle_key(&mut app, key(KeyCode::Tab));
    assert_eq!(app.settings_tab, 1);
    assert_eq!(app.modal, ActiveModal::Settings(0));
}

#[tokio::test]
async fn workspace_mouse_toolbar_source_tabs_and_lyrics_seek() {
    use crossterm::event::{MouseButton, MouseEvent, MouseEventKind};
    use ratatui::backend::TestBackend;
    use ratatui::layout::Rect;
    use ratatui::Terminal;
    use sonata_core::lyrics::{LyricLine, LyricsState};

    let render_ui = |app: &mut App| {
        let mut term = Terminal::new(TestBackend::new(140, 42)).expect("terminal");
        term.draw(|f| crate::ui::render(f, app)).expect("draw");
    };
    let click = |rect: Rect| MouseEvent {
        kind: MouseEventKind::Down(MouseButton::Left),
        column: rect.x,
        row: rect.y,
        modifiers: KeyModifiers::NONE,
    };

    let cfg = AppConfig {
        suppress_image_warning: true,
        ..Default::default()
    };
    let (mut app, _srx, _arx) = App::new_for_test(cfg);
    app.config.local_music_enabled = true;
    app.playback.queue.push(sonata_core::providers::Track {
        id: "test-track-1".to_string(),
        title: "Test Track".to_string(),
        artist: "Test Artist".to_string(),
        album: String::new(),
        duration_secs: Some(120),
        thumbnail_url: None,
        source: sonata_core::providers::ProviderSource::YouTubeMusic,
        audio_badge: None,
        set_video_id: None,
        liked: false,
        album_id: None,
        is_explicit: false,
    });
    app.playback.current_index = Some(0);
    app.lyrics = LyricsState::Synced(vec![
        LyricLine::new(12.5, "Line one"),
        LyricLine::new(24.0, "Line two"),
    ]);
    render_ui(&mut app);
    app.pending_session_cmds.clear();

    // Source tabs switch between YouTube and Local on click.
    let local_tab_rect = app
        .ui_rects
        .sidebar_source_tabs
        .iter()
        .find(|(_, src)| *src == crate::app::TuiLibrarySource::Local)
        .expect("local tab rect")
        .0;
    super::handle_mouse(&mut app, click(local_tab_rect));
    assert_eq!(app.active_source, crate::app::TuiLibrarySource::Local);

    // Shuffle, Repeat, Mute toolbar buttons work directly via mouse.
    let prev_shuffle = app.playback.shuffle;
    let prev_repeat = app.playback.repeat;
    let ev = click(app.ui_rects.ctrl_shuffle);
    super::handle_mouse(&mut app, ev);
    assert_ne!(app.playback.shuffle, prev_shuffle);
    let ev = click(app.ui_rects.ctrl_repeat);
    super::handle_mouse(&mut app, ev);
    assert_ne!(app.playback.repeat, prev_repeat);
    let ev = click(app.ui_rects.ctrl_mute);
    super::handle_mouse(&mut app, ev);
    assert!(app.muted);
    assert!(app
        .pending_session_cmds
        .iter()
        .any(|c| matches!(c, SessionCommand::ToggleMute)));

    // Synced lyrics row click seeks to that timestamp, and +/- adjust lyrics offset.
    let (lyric_rect, lyric_ts) = *app.ui_rects.lyrics_rows.first().expect("lyric row");
    app.pending_session_cmds.clear();
    super::handle_mouse(&mut app, click(lyric_rect));
    assert!(app
        .pending_session_cmds
        .iter()
        .any(|c| matches!(c, SessionCommand::SeekAbsolute(t) if (*t - lyric_ts).abs() < 0.01)));

    let prev_offset = app.lyrics_offset_ms;
    let ev = click(app.ui_rects.ctrl_lyrics_offset_plus);
    super::handle_mouse(&mut app, ev);
    assert!(app.lyrics_offset_ms > prev_offset);
    let ev = click(app.ui_rects.ctrl_lyrics_offset_minus);
    super::handle_mouse(&mut app, ev);
    assert_eq!(app.lyrics_offset_ms, prev_offset);

    // Toolbar modal buttons open Equalizer, Settings, ListeningStats, Help, and Mini mode.
    let ev = click(app.ui_rects.btn_eq);
    super::handle_mouse(&mut app, ev);
    assert!(matches!(app.modal, ActiveModal::Equalizer { .. }));
    app.modal = ActiveModal::None;
    render_ui(&mut app);

    let ev = click(app.ui_rects.btn_stats);
    super::handle_mouse(&mut app, ev);
    assert!(matches!(app.modal, ActiveModal::ListeningStats(_)));
    app.modal = ActiveModal::None;
    render_ui(&mut app);

    let ev = click(app.ui_rects.btn_help);
    super::handle_mouse(&mut app, ev);
    assert!(matches!(app.modal, ActiveModal::Help));
    app.modal = ActiveModal::None;
    render_ui(&mut app);

    let ev = click(app.ui_rects.btn_settings);
    super::handle_mouse(&mut app, ev);
    assert!(matches!(app.modal, ActiveModal::Settings(0)));
    app.modal = ActiveModal::None;
    render_ui(&mut app);

    let ev = click(app.ui_rects.btn_mini);
    super::handle_mouse(&mut app, ev);
    assert!(app.mini_mode);
}

#[tokio::test]
async fn modal_mouse_interactions_across_settings_eq_theme_stats_and_connect() {
    use crossterm::event::{MouseButton, MouseEvent, MouseEventKind};
    use ratatui::backend::TestBackend;
    use ratatui::Terminal;
    use sonata_core::connect::PendingPairRequest;
    use sonata_core::stats::StatsWindow;

    let render_ui = |app: &mut App| {
        let mut term = Terminal::new(TestBackend::new(120, 38)).expect("terminal");
        term.draw(|f| crate::ui::render(f, app)).expect("draw");
    };
    let left_at = |x: u16, y: u16| MouseEvent {
        kind: MouseEventKind::Down(MouseButton::Left),
        column: x,
        row: y,
        modifiers: KeyModifiers::NONE,
    };

    let cfg = AppConfig {
        suppress_image_warning: true,
        ..Default::default()
    };
    let (mut app, _srx, _arx) = App::new_for_test(cfg);

    // Settings row click toggles setting & outside click closes modal.
    let auto_idx = settings_row_index(&app, SettingsRow::AutoDownloadLiked);
    app.modal = ActiveModal::Settings(auto_idx);
    render_ui(&mut app);
    let auto_row_rect = app
        .ui_rects
        .modal
        .rows
        .iter()
        .find(|(_, idx)| *idx == auto_idx)
        .expect("visible settings row rect")
        .0;
    super::handle_mouse(&mut app, left_at(auto_row_rect.x, auto_row_rect.y));
    assert!(app.config.auto_download_liked);
    super::handle_mouse(
        &mut app,
        MouseEvent {
            kind: MouseEventKind::Down(MouseButton::Right),
            column: auto_row_rect.x,
            row: auto_row_rect.y,
            modifiers: KeyModifiers::NONE,
        },
    );
    assert!(!app.config.auto_download_liked);
    super::handle_mouse(&mut app, left_at(0, 0));
    assert_eq!(app.modal, ActiveModal::None);

    // Equalizer slider click, wheel scroll, Reset button, and [×] close.
    app.open_equalizer_modal();
    render_ui(&mut app);
    let (slider_rect, band) = app.ui_rects.modal.eq_sliders[2];
    super::handle_mouse(&mut app, left_at(slider_rect.x, slider_rect.y));
    assert_eq!(
        app.modal,
        ActiveModal::Equalizer {
            selected_band: band
        }
    );
    assert!((app.config.eq_bands_db[band] - EQ_MAX_DB).abs() < 0.01);
    super::handle_mouse(
        &mut app,
        MouseEvent {
            kind: MouseEventKind::ScrollDown,
            column: slider_rect.x,
            row: slider_rect.y,
            modifiers: KeyModifiers::NONE,
        },
    );
    assert!(app.config.eq_bands_db[band] < EQ_MAX_DB);
    let reset_rect = app
        .ui_rects
        .modal
        .buttons
        .iter()
        .find(|(_, a)| *a == crate::app::ModalButtonAction::EqReset)
        .expect("eq reset rect")
        .0;
    super::handle_mouse(&mut app, left_at(reset_rect.x, reset_rect.y));
    assert!((app.config.eq_bands_db[band]).abs() < 0.01);
    let eq_close = app.ui_rects.modal.close_btn;
    super::handle_mouse(&mut app, left_at(eq_close.x, eq_close.y));
    assert_eq!(app.modal, ActiveModal::None);

    // ThemePicker click previews theme, outside click reverts to original.
    let orig_theme = app.theme.name.clone();
    if app.themes.len() > 1 {
        app.modal = ActiveModal::ThemePicker(0, orig_theme.clone());
        render_ui(&mut app);
        let alt_rect = app
            .ui_rects
            .modal
            .rows
            .iter()
            .find(|(_, idx)| *idx == 1)
            .expect("second theme row")
            .0;
        super::handle_mouse(&mut app, left_at(alt_rect.x, alt_rect.y));
        assert_eq!(app.theme.name, app.themes[1].name);
        super::handle_mouse(&mut app, left_at(0, 0));
        assert_eq!(app.modal, ActiveModal::None);
        assert_eq!(app.theme.name, orig_theme);
    }

    // ListeningStats window & subtab clicks update active window and tab.
    app.modal = ActiveModal::ListeningStats(crate::app::StatsModalState {
        tab: 0,
        selected: 0,
    });
    render_ui(&mut app);
    let month_tab = app
        .ui_rects
        .modal
        .tabs
        .iter()
        .find(|(_, idx)| *idx == 1)
        .expect("stats month tab")
        .0;
    super::handle_mouse(&mut app, left_at(month_tab.x, month_tab.y));
    assert_eq!(app.stats_window, StatsWindow::Month);
    let artists_subtab = app
        .ui_rects
        .modal
        .subtabs
        .iter()
        .find(|(_, idx)| *idx == 1)
        .expect("stats artists subtab")
        .0;
    super::handle_mouse(&mut app, left_at(artists_subtab.x, artists_subtab.y));
    assert_eq!(
        app.modal,
        ActiveModal::ListeningStats(crate::app::StatsModalState {
            tab: 1,
            selected: 0,
        })
    );
    app.modal = ActiveModal::None;

    // ConnectPairPrompt renders Approve and Reject clickable rects.
    app.connect_pending_pair = Some(PendingPairRequest {
        request_id: "req-1".to_string(),
        device_id: "dev-1".to_string(),
        device_name: "Test Phone".to_string(),
        created_at_unix: 1,
    });
    render_ui(&mut app);
    assert!(app
        .ui_rects
        .modal
        .buttons
        .iter()
        .any(|(_, a)| *a == crate::app::ModalButtonAction::ConnectPairApprove));
    assert!(app
        .ui_rects
        .modal
        .buttons
        .iter()
        .any(|(_, a)| *a == crate::app::ModalButtonAction::ConnectPairReject));
}
