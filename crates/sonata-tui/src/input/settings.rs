//! Key handlers for settings, theme picker, image warning, text prompts, equalizer, and audio pipeline modals.
//!
//! 1. **Preferences (`handle_settings_key`)**: Navigates and toggles/steps the 40 settings rows and opens sub-modals.
//! 2. **Audio DSP (`handle_equalizer_key`, `handle_audio_pipeline_key`)**: Adjusts 5-band EQ, custom presets, Auto-EQ bindings, and pipeline controls.
//! 3. **Prompts (`handle_text_input_key`, `handle_theme_picker_key`, `handle_image_warning_key`)**: Handles generic prompts and appearance/startup dialogs.

use super::push_plain_char;
use crate::app::{ActiveModal, App, TextInputTarget};
use crate::ui::modals::{
    settings_row_at, settings_row_index, visible_settings_count, SettingsRow, SETTINGS_TAB_COUNT,
};
use crossterm::event::{KeyCode, KeyEvent, KeyModifiers};
use sonata_runtime::config::{EQ_BAND_COUNT, EQ_STEP_DB};

pub(super) fn handle_image_warning_key(app: &mut App, key: KeyEvent) {
    let ActiveModal::ImageWarning(ref mut sel) = app.modal else {
        return;
    };
    match key.code {
        KeyCode::Left | KeyCode::Char('h') => *sel = (*sel + 2) % 3,
        KeyCode::Right | KeyCode::Tab | KeyCode::Char('l') => *sel = (*sel + 1) % 3,
        KeyCode::Char('o') => app.modal = ActiveModal::None,
        KeyCode::Char('d') => {
            app.config.suppress_image_warning = true;
            app.save_config_async();
            app.modal = ActiveModal::None;
        }
        KeyCode::Char('q') | KeyCode::Esc => app.should_quit = true,
        KeyCode::Enter => match *sel {
            0 => app.modal = ActiveModal::None,
            1 => {
                app.config.suppress_image_warning = true;
                app.save_config_async();
                app.modal = ActiveModal::None;
            }
            _ => app.should_quit = true,
        },
        _ => {}
    }
}

pub(super) fn handle_theme_picker_key(app: &mut App, key: KeyEvent) {
    let count = app.themes.len();
    let ActiveModal::ThemePicker(ref mut sel, ref orig) = app.modal else {
        return;
    };
    match key.code {
        KeyCode::Down | KeyCode::Char('j') if count > 0 => {
            let next = (*sel + 1) % count;
            *sel = next;
            app.apply_theme_by_index(next);
        }
        KeyCode::Up | KeyCode::Char('k') if count > 0 => {
            let next = (*sel + count - 1) % count;
            *sel = next;
            app.apply_theme_by_index(next);
        }
        KeyCode::Enter => {
            let s = sonata_runtime::i18n::strings(app.config.language);
            app.config.theme = app.theme.name.clone();
            app.save_config_async();
            app.status_line = format!(
                "{}: {}",
                s.theme_saved,
                sonata_runtime::i18n::display_theme_name(app.config.language, &app.theme.name)
            );
            app.modal = ActiveModal::None;
        }
        KeyCode::Esc | KeyCode::Char('q') => {
            let orig_name = orig.clone();
            if let Some(idx) = app.themes.iter().position(|t| t.name == orig_name) {
                app.apply_theme_by_index(idx);
            }
            app.modal = ActiveModal::None;
        }
        _ => {}
    }
}

pub(super) fn handle_settings_key(app: &mut App, key: KeyEvent) {
    let n = visible_settings_count(app);
    let cur = match app.modal {
        ActiveModal::Settings(sel) => {
            if n == 0 {
                0
            } else {
                sel.min(n - 1)
            }
        }
        _ => return,
    };
    let cur_row = settings_row_at(app, cur);
    match key.code {
        KeyCode::Esc | KeyCode::Char('q') | KeyCode::Char('S') => {
            app.modal = ActiveModal::None;
        }
        KeyCode::Tab => {
            app.settings_tab = (app.settings_tab + 1) % SETTINGS_TAB_COUNT;
            app.modal = ActiveModal::Settings(0);
        }
        KeyCode::BackTab => {
            app.settings_tab = (app.settings_tab + SETTINGS_TAB_COUNT - 1) % SETTINGS_TAB_COUNT;
            app.modal = ActiveModal::Settings(0);
        }
        KeyCode::Char(c @ '1'..='6') => {
            app.settings_tab = (c as usize) - ('1' as usize);
            app.modal = ActiveModal::Settings(0);
        }
        KeyCode::Char('u') => {
            app.check_for_updates();
        }
        KeyCode::Char('r') => {
            if cur_row == Some(SettingsRow::AudioDevice) {
                app.refresh_audio_devices();
            } else {
                app.refresh_account();
            }
        }
        KeyCode::Down | KeyCode::Char('j') if n > 0 => {
            app.modal = ActiveModal::Settings((cur + 1) % n);
        }
        KeyCode::Up | KeyCode::Char('k') if n > 0 => {
            app.modal = ActiveModal::Settings((cur + n - 1) % n);
        }
        KeyCode::Enter if cur_row == Some(SettingsRow::Equalizer) => {
            app.open_equalizer_modal();
        }
        KeyCode::Right | KeyCode::Char('l') | KeyCode::Enter | KeyCode::Char(' ') => {
            if let Some(row) = cur_row {
                activate_settings_row(app, row);
            }
        }
        KeyCode::Left | KeyCode::Char('h') => {
            if let Some(row) = cur_row {
                step_settings_row_left(app, row);
            }
        }
        KeyCode::Char('d') | KeyCode::Delete if cur_row == Some(SettingsRow::AutomixModels) => {
            app.delete_automix_models();
        }
        _ => {}
    }
    if matches!(app.modal, ActiveModal::Settings(_)) {
        let next_n = visible_settings_count(app);
        if let ActiveModal::Settings(ref mut sel) = app.modal {
            if next_n == 0 {
                *sel = 0;
            } else if *sel >= next_n {
                *sel = next_n - 1;
            }
        }
    }
}

pub(super) fn activate_settings_row(app: &mut App, row: SettingsRow) {
    match row {
        SettingsRow::StreamingPlatform => app.cycle_active_provider(true),
        SettingsRow::ProviderAccounts => app.modal = ActiveModal::ProviderAccounts(0),
        SettingsRow::PersonalOnlyMode => app.toggle_personal_only_mode(),
        SettingsRow::JioSaavn => app.toggle_jiosaavn(),
        SettingsRow::AttributePersonalToYtm => app.toggle_attribute_personal_to_ytm(),
        SettingsRow::LocalMusic => app.modal = ActiveModal::LocalMusicManager(0),
        SettingsRow::Servers => app.modal = ActiveModal::ServerManager(0),
        SettingsRow::AudioQuality => app.cycle_audio_quality(true),
        SettingsRow::HifiSubstitution => app.toggle_hifi_substitution(),
        SettingsRow::Autoplay => app.toggle_autoplay(),
        SettingsRow::PlaybackSpeed => app.step_playback_speed(true),
        SettingsRow::SkipSilence => app.toggle_skip_silence(),
        SettingsRow::GaplessPlayback => app.toggle_gapless(),
        SettingsRow::Crossfade => app.step_crossfade(true),
        SettingsRow::Automix => app.toggle_automix(),
        SettingsRow::AutomixModels => app.trigger_automix_models_action(),
        SettingsRow::SleepTimer => app.cycle_sleep_timer(true),
        SettingsRow::Normalization => app.step_normalization_mode(true),
        SettingsRow::Equalizer => app.toggle_equalizer(),
        SettingsRow::AudioDevice => app.step_audio_device(true),
        SettingsRow::AudioExclusive => app.toggle_audio_exclusive(),
        SettingsRow::AudioPipeline => {
            app.audio_pipeline_opened_from_settings = true;
            app.modal = ActiveModal::AudioPipeline;
        }
        SettingsRow::LyricsTranslate => app.toggle_lyrics_translate(),
        SettingsRow::LyricsRomanize => app.toggle_lyrics_romanize(),
        SettingsRow::Language => app.cycle_language(true),
        SettingsRow::ColorTheme => app.cycle_theme(true),
        SettingsRow::MotionCovers => app.toggle_motion_covers(),
        SettingsRow::TransparentBg => app.toggle_transparent_bg(),
        SettingsRow::HyprOpacity => app.cycle_hyprland_opacity(true),
        SettingsRow::CacheLimit => app.step_cache_limit(true),
        SettingsRow::DownloadsLimit => app.step_downloads_limit(true),
        SettingsRow::DownloadsDir => {
            let s = sonata_runtime::i18n::strings(app.config.language);
            let buf = app
                .config
                .downloads_dir
                .as_ref()
                .map(|p| p.to_string_lossy().into_owned())
                .unwrap_or_default();
            app.modal = ActiveModal::TextInput {
                title: s.downloads_dir.to_string(),
                prompt: s.downloads_path_prompt.to_string(),
                buf,
                target: TextInputTarget::DownloadsDir,
            };
        }
        SettingsRow::ClearDownloads => app.clear_all_downloads(),
        SettingsRow::AutoDownloadLiked => app.toggle_auto_download_liked(),
        SettingsRow::AutoUpgradeFlac => app.toggle_auto_upgrade_downloads_to_flac(),
        SettingsRow::UpdateDownloadsNow => app.upgrade_lossy_downloads(),
        SettingsRow::SmartSyncInterval => app.cycle_smart_sync_interval(true),
        SettingsRow::ActiveUserCounter => app.toggle_active_user_counter(),
        SettingsRow::DiscordRpc => app.toggle_discord_rpc(),
        SettingsRow::LastFm => {
            app.modal = ActiveModal::LastFmConfig(crate::app::LastFmFormState::from_config(
                &app.scrobble_config,
            ));
        }
        SettingsRow::ListenBrainz => {
            app.modal = ActiveModal::ListenBrainzConfig(
                crate::app::ListenBrainzFormState::from_config(&app.scrobble_config),
            );
        }
        SettingsRow::ListeningStats => {
            app.refresh_listening_stats(app.stats_window);
            app.modal = ActiveModal::ListeningStats(crate::app::StatsModalState {
                tab: 0,
                selected: 0,
            });
        }
        SettingsRow::Connect => {
            app.modal = ActiveModal::ConnectManager(0);
        }
        SettingsRow::ConnectName => {
            let s = sonata_runtime::i18n::strings(app.config.language);
            let buf = app.config.effective_connect_device_name().to_string();
            app.modal = ActiveModal::TextInput {
                title: s.connect_device_name.to_string(),
                prompt: s.connect_name_prompt.to_string(),
                buf,
                target: TextInputTarget::ConnectDeviceName,
            };
        }
        SettingsRow::BrowserSession => app.refresh_account(),
        SettingsRow::VersionUpdates => app.check_for_updates(),
        SettingsRow::Extensions => app.modal = ActiveModal::ExtensionManager(0),
    }
}

pub(super) fn step_settings_row_left(app: &mut App, row: SettingsRow) {
    match row {
        SettingsRow::StreamingPlatform => app.cycle_active_provider(false),
        SettingsRow::PersonalOnlyMode => app.toggle_personal_only_mode(),
        SettingsRow::JioSaavn => app.toggle_jiosaavn(),
        SettingsRow::AttributePersonalToYtm => app.toggle_attribute_personal_to_ytm(),
        SettingsRow::LocalMusic => app.toggle_local_music_enabled(),
        SettingsRow::AudioQuality => app.cycle_audio_quality(false),
        SettingsRow::HifiSubstitution => app.toggle_hifi_substitution(),
        SettingsRow::Autoplay => app.toggle_autoplay(),
        SettingsRow::PlaybackSpeed => app.step_playback_speed(false),
        SettingsRow::SkipSilence => app.toggle_skip_silence(),
        SettingsRow::GaplessPlayback => app.toggle_gapless(),
        SettingsRow::Crossfade => app.step_crossfade(false),
        SettingsRow::Automix => app.toggle_automix(),
        SettingsRow::SleepTimer => app.cycle_sleep_timer(false),
        SettingsRow::Normalization => app.step_normalization_mode(false),
        SettingsRow::Equalizer => app.toggle_equalizer(),
        SettingsRow::AudioDevice => app.step_audio_device(false),
        SettingsRow::AudioExclusive => app.toggle_audio_exclusive(),
        SettingsRow::LyricsTranslate => app.toggle_lyrics_translate(),
        SettingsRow::LyricsRomanize => app.toggle_lyrics_romanize(),
        SettingsRow::Language => app.cycle_language(false),
        SettingsRow::ColorTheme => app.cycle_theme(false),
        SettingsRow::MotionCovers => app.toggle_motion_covers(),
        SettingsRow::TransparentBg => app.toggle_transparent_bg(),
        SettingsRow::HyprOpacity => app.cycle_hyprland_opacity(false),
        SettingsRow::CacheLimit => app.step_cache_limit(false),
        SettingsRow::DownloadsLimit => app.step_downloads_limit(false),
        SettingsRow::AutoDownloadLiked => app.toggle_auto_download_liked(),
        SettingsRow::AutoUpgradeFlac => app.toggle_auto_upgrade_downloads_to_flac(),
        SettingsRow::SmartSyncInterval => app.cycle_smart_sync_interval(false),
        SettingsRow::ActiveUserCounter => app.toggle_active_user_counter(),
        SettingsRow::DiscordRpc => app.toggle_discord_rpc(),
        SettingsRow::LastFm => app.toggle_lastfm_enabled(),
        SettingsRow::ListenBrainz => app.toggle_listenbrainz_enabled(),
        SettingsRow::Connect => app.toggle_connect(),
        _ => {}
    }
}

pub(super) fn handle_text_input_key(app: &mut App, key: KeyEvent) {
    let ActiveModal::TextInput {
        ref mut buf,
        target,
        ..
    } = app.modal
    else {
        return;
    };
    match key.code {
        KeyCode::Esc => {
            app.modal = match target {
                TextInputTarget::DownloadsDir => {
                    ActiveModal::Settings(settings_row_index(app, SettingsRow::DownloadsDir))
                }
                TextInputTarget::LocalMusicDir => ActiveModal::LocalMusicManager(0),
                TextInputTarget::ConnectDeviceName => {
                    ActiveModal::Settings(settings_row_index(app, SettingsRow::ConnectName))
                }
                TextInputTarget::DeezerArl | TextInputTarget::QobuzToken => {
                    ActiveModal::ProviderAccounts(0)
                }
            };
        }
        KeyCode::Backspace => {
            buf.pop();
        }
        KeyCode::Enter => {
            let val = buf.trim().to_string();
            app.modal = match target {
                TextInputTarget::DownloadsDir => {
                    let dir = if val.is_empty() {
                        None
                    } else {
                        Some(std::path::PathBuf::from(val))
                    };
                    app.set_downloads_dir(dir);
                    ActiveModal::Settings(settings_row_index(app, SettingsRow::DownloadsDir))
                }
                TextInputTarget::LocalMusicDir => {
                    if !val.is_empty() {
                        app.add_local_music_dir(std::path::PathBuf::from(val));
                    }
                    ActiveModal::LocalMusicManager(0)
                }
                TextInputTarget::ConnectDeviceName => {
                    app.set_connect_device_name(&val);
                    ActiveModal::Settings(settings_row_index(app, SettingsRow::ConnectName))
                }
                TextInputTarget::DeezerArl => {
                    if !val.is_empty() {
                        app.sign_in_deezer_arl(&val);
                    }
                    ActiveModal::ProviderAccounts(1)
                }
                TextInputTarget::QobuzToken => {
                    if !val.is_empty() {
                        app.sign_in_qobuz_token(&val);
                    }
                    ActiveModal::ProviderAccounts(3)
                }
            };
        }
        KeyCode::Char(c) => push_plain_char(buf, key, c),
        _ => {}
    }
}

pub(super) fn handle_equalizer_key(app: &mut App, key: KeyEvent) {
    let ActiveModal::Equalizer {
        ref mut selected_band,
    } = app.modal
    else {
        return;
    };
    if let Some(buf) = app.eq_save_input.as_mut() {
        match key.code {
            KeyCode::Esc => {
                app.eq_save_input = None;
            }
            KeyCode::Backspace => {
                buf.pop();
            }
            KeyCode::Enter => {
                let name = buf.clone();
                if app.save_custom_eq_preset(&name) {
                    app.eq_save_input = None;
                }
            }
            KeyCode::Char(c)
                if !key.modifiers.contains(KeyModifiers::CONTROL)
                    && !key.modifiers.contains(KeyModifiers::ALT) =>
            {
                buf.push(c);
            }
            _ => {}
        }
        return;
    }
    let band = *selected_band;
    match key.code {
        KeyCode::Left | KeyCode::Char('h') => {
            *selected_band = (band + EQ_BAND_COUNT - 1) % EQ_BAND_COUNT;
        }
        KeyCode::Right | KeyCode::Char('l') => {
            *selected_band = (band + 1) % EQ_BAND_COUNT;
        }
        KeyCode::Up | KeyCode::Char('k') => {
            app.adjust_eq_band(band, EQ_STEP_DB);
        }
        KeyCode::Down | KeyCode::Char('j') => {
            app.adjust_eq_band(band, -EQ_STEP_DB);
        }
        KeyCode::Char(' ') => app.toggle_equalizer(),
        KeyCode::Char('p') => app.cycle_eq_preset(true),
        KeyCode::Char('P') => app.cycle_eq_preset(false),
        KeyCode::Char('s') => app.open_eq_save_prompt(),
        KeyCode::Char('d') | KeyCode::Delete => {
            app.delete_selected_custom_eq_preset();
        }
        KeyCode::Char('a') => app.toggle_device_auto_eq(),
        KeyCode::Char('b') => app.cycle_active_device_eq_binding(true),
        KeyCode::Char('B') => app.cycle_active_device_eq_binding(false),
        KeyCode::Char('n') => app.step_normalization_mode(true),
        KeyCode::Char('N') => app.step_normalization_mode(false),
        KeyCode::Char('r') | KeyCode::Char('R') => app.reset_eq_flat(),
        KeyCode::Esc | KeyCode::Char('q') | KeyCode::Char('A') | KeyCode::Enter => {
            app.close_equalizer_modal();
        }
        _ => {}
    }
}

pub(super) fn handle_audio_pipeline_key(app: &mut App, key: KeyEvent) {
    match key.code {
        KeyCode::Char('b') | KeyCode::Char('B') => {
            app.toggle_bit_perfect_mode();
        }
        KeyCode::Char('r') | KeyCode::Char('R') => {
            app.refresh_audio_devices();
        }
        KeyCode::Char('o') | KeyCode::Char('O') => {
            app.audio_pipeline_opened_from_settings = false;
            app.modal = ActiveModal::Settings(settings_row_index(app, SettingsRow::AudioDevice));
        }
        KeyCode::Char('A') => {
            app.audio_pipeline_opened_from_settings = false;
            app.open_equalizer_modal();
        }
        KeyCode::Esc | KeyCode::Char('q') | KeyCode::Char('I') | KeyCode::Enter => {
            app.modal = if app.audio_pipeline_opened_from_settings {
                ActiveModal::Settings(settings_row_index(app, SettingsRow::AudioPipeline))
            } else {
                ActiveModal::None
            };
            app.audio_pipeline_opened_from_settings = false;
        }
        _ => {}
    }
}
