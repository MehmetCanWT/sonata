//! Keyboard and mouse event dispatcher for the Ratatui terminal interface.
//!
//! 1. **Modal Routing**: Handles key bindings across confirmation, theme picker, settings, server, and playlist modals.
//! 2. **Pane & Playback Controls**: Dispatches focus switching, list navigation, search input, and playback shortcuts.

use crate::app::{ActiveModal, App, FocusPane, SplitTarget};
use crate::ui::modals::{
    SETTINGS_ROW_AUDIO_DEVICE, SETTINGS_ROW_AUDIO_EXCLUSIVE, SETTINGS_ROW_AUDIO_PIPELINE,
    SETTINGS_ROW_AUTOMIX, SETTINGS_ROW_AUTOMIX_MODELS, SETTINGS_ROW_CONNECT,
    SETTINGS_ROW_CONNECT_NAME, SETTINGS_ROW_COUNT, SETTINGS_ROW_DOWNLOADS_DIR,
    SETTINGS_ROW_EQUALIZER, SETTINGS_ROW_LASTFM, SETTINGS_ROW_LISTENBRAINZ,
    SETTINGS_ROW_LOCAL_MUSIC, SETTINGS_ROW_NORMALIZATION, SETTINGS_ROW_SERVERS,
};
use crossterm::event::{KeyCode, KeyEvent, KeyModifiers, MouseButton, MouseEvent, MouseEventKind};
use ratatui::layout::Rect;
use sonata_runtime::config::{EQ_BAND_COUNT, EQ_STEP_DB};
use std::time::{Duration, Instant};

pub fn handle_key(app: &mut App, key: KeyEvent) {
    if key.modifiers.contains(KeyModifiers::CONTROL) && key.code == KeyCode::Char('c') {
        app.should_quit = true;
        return;
    }

    let writable_pl_count = app.playlist_add_targets_for_selected().len();
    match &mut app.modal {
        ActiveModal::ImageWarning(sel) => {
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
            return;
        }
        ActiveModal::ThemePicker(sel, orig) => {
            let count = app.themes.len();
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
                        sonata_runtime::i18n::display_theme_name(
                            app.config.language,
                            &app.theme.name
                        )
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
            return;
        }
        ActiveModal::Settings(sel) => {
            let n = SETTINGS_ROW_COUNT;
            match key.code {
                KeyCode::Esc | KeyCode::Char('q') | KeyCode::Char('S') => {
                    app.modal = ActiveModal::None;
                }
                KeyCode::Char('u') => {
                    app.check_for_updates();
                }
                KeyCode::Char('r') => {
                    if *sel == SETTINGS_ROW_AUDIO_DEVICE {
                        app.refresh_audio_devices();
                    } else {
                        app.refresh_account();
                    }
                }
                KeyCode::Down | KeyCode::Char('j') => *sel = (*sel + 1) % n,
                KeyCode::Up | KeyCode::Char('k') => *sel = (*sel + n - 1) % n,
                KeyCode::Enter if *sel == SETTINGS_ROW_EQUALIZER => {
                    app.open_equalizer_modal();
                }
                KeyCode::Right | KeyCode::Char('l') | KeyCode::Enter | KeyCode::Char(' ') => {
                    match *sel {
                        0 => app.toggle_personal_only_mode(),
                        1 => app.toggle_jiosaavn(),
                        2 => app.toggle_attribute_personal_to_ytm(),
                        SETTINGS_ROW_LOCAL_MUSIC => app.modal = ActiveModal::LocalMusicManager(0),
                        SETTINGS_ROW_SERVERS => app.modal = ActiveModal::ServerManager(0),
                        5 => app.cycle_provider_mode(true),
                        6 => app.toggle_hifi_substitution(),
                        7 => app.toggle_autoplay(),
                        8 => app.step_playback_speed(true),
                        9 => app.toggle_skip_silence(),
                        10 => app.toggle_gapless(),
                        11 => app.step_crossfade(true),
                        SETTINGS_ROW_AUTOMIX => app.toggle_automix(),
                        SETTINGS_ROW_AUTOMIX_MODELS => app.trigger_automix_models_action(),
                        14 => app.cycle_sleep_timer(true),
                        SETTINGS_ROW_NORMALIZATION => app.step_normalization_mode(true),
                        SETTINGS_ROW_EQUALIZER => app.toggle_equalizer(),
                        SETTINGS_ROW_AUDIO_DEVICE => app.step_audio_device(true),
                        SETTINGS_ROW_AUDIO_EXCLUSIVE => app.toggle_audio_exclusive(),
                        SETTINGS_ROW_AUDIO_PIPELINE => {
                            app.audio_pipeline_opened_from_settings = true;
                            app.modal = ActiveModal::AudioPipeline;
                        }
                        20 => app.toggle_lyrics_translate(),
                        21 => app.toggle_lyrics_romanize(),
                        22 => app.cycle_language(true),
                        23 => app.cycle_theme(true),
                        24 => app.toggle_motion_covers(),
                        25 => app.toggle_transparent_bg(),
                        26 => app.cycle_hyprland_opacity(true),
                        27 => app.step_cache_limit(true),
                        28 => app.step_downloads_limit(true),
                        SETTINGS_ROW_DOWNLOADS_DIR => {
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
                                target: crate::app::TextInputTarget::DownloadsDir,
                            };
                        }
                        30 => app.clear_all_downloads(),
                        31 => app.toggle_discord_rpc(),
                        SETTINGS_ROW_LASTFM => {
                            app.modal = ActiveModal::LastFmConfig(
                                crate::app::LastFmFormState::from_config(&app.scrobble_config),
                            );
                        }
                        SETTINGS_ROW_LISTENBRAINZ => {
                            app.modal = ActiveModal::ListenBrainzConfig(
                                crate::app::ListenBrainzFormState::from_config(
                                    &app.scrobble_config,
                                ),
                            );
                        }
                        34 => {
                            app.refresh_listening_stats(app.stats_window);
                            app.modal = ActiveModal::ListeningStats(crate::app::StatsModalState {
                                tab: 0,
                                selected: 0,
                            });
                        }
                        SETTINGS_ROW_CONNECT => {
                            app.modal = ActiveModal::ConnectManager(0);
                        }
                        SETTINGS_ROW_CONNECT_NAME => {
                            let s = sonata_runtime::i18n::strings(app.config.language);
                            let buf = app.config.effective_connect_device_name().to_string();
                            app.modal = ActiveModal::TextInput {
                                title: s.connect_device_name.to_string(),
                                prompt: s.connect_name_prompt.to_string(),
                                buf,
                                target: crate::app::TextInputTarget::ConnectDeviceName,
                            };
                        }
                        37 => app.refresh_account(),
                        38 => app.check_for_updates(),
                        _ => {}
                    }
                }
                KeyCode::Left | KeyCode::Char('h') => match *sel {
                    0 => app.toggle_personal_only_mode(),
                    1 => app.toggle_jiosaavn(),
                    2 => app.toggle_attribute_personal_to_ytm(),
                    SETTINGS_ROW_LOCAL_MUSIC => app.toggle_local_music_enabled(),
                    5 => app.cycle_provider_mode(false),
                    6 => app.toggle_hifi_substitution(),
                    7 => app.toggle_autoplay(),
                    8 => app.step_playback_speed(false),
                    9 => app.toggle_skip_silence(),
                    10 => app.toggle_gapless(),
                    11 => app.step_crossfade(false),
                    SETTINGS_ROW_AUTOMIX => app.toggle_automix(),
                    14 => app.cycle_sleep_timer(false),
                    SETTINGS_ROW_NORMALIZATION => app.step_normalization_mode(false),
                    SETTINGS_ROW_EQUALIZER => app.toggle_equalizer(),
                    SETTINGS_ROW_AUDIO_DEVICE => app.step_audio_device(false),
                    SETTINGS_ROW_AUDIO_EXCLUSIVE => app.toggle_audio_exclusive(),
                    20 => app.toggle_lyrics_translate(),
                    21 => app.toggle_lyrics_romanize(),
                    22 => app.cycle_language(false),
                    23 => app.cycle_theme(false),
                    24 => app.toggle_motion_covers(),
                    25 => app.toggle_transparent_bg(),
                    26 => app.cycle_hyprland_opacity(false),
                    27 => app.step_cache_limit(false),
                    28 => app.step_downloads_limit(false),
                    31 => app.toggle_discord_rpc(),
                    SETTINGS_ROW_LASTFM => app.toggle_lastfm_enabled(),
                    SETTINGS_ROW_LISTENBRAINZ => app.toggle_listenbrainz_enabled(),
                    SETTINGS_ROW_CONNECT => app.toggle_connect(),
                    _ => {}
                },
                KeyCode::Char('d') | KeyCode::Delete if *sel == SETTINGS_ROW_AUTOMIX_MODELS => {
                    app.delete_automix_models();
                }
                _ => {}
            }
            return;
        }
        ActiveModal::SpotifyImport(buf) => {
            match key.code {
                KeyCode::Esc => app.modal = ActiveModal::None,
                KeyCode::Backspace => {
                    buf.pop();
                }
                KeyCode::Enter => {
                    let url = buf.clone();
                    app.modal = ActiveModal::None;
                    app.import_spotify_playlist(&url);
                }
                KeyCode::Char(c) => buf.push(c),
                _ => {}
            }
            return;
        }
        ActiveModal::ImportPlaylist { buf } => {
            match key.code {
                KeyCode::Esc => app.modal = ActiveModal::None,
                KeyCode::Backspace => {
                    buf.pop();
                }
                KeyCode::Enter => {
                    let path = buf.clone();
                    app.modal = ActiveModal::None;
                    app.import_playlist_from_path(&path);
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
        ActiveModal::AddToPlaylist(sel) => {
            match key.code {
                KeyCode::Esc | KeyCode::Char('q') => app.modal = ActiveModal::None,
                KeyCode::Down | KeyCode::Char('j') if writable_pl_count > 0 => {
                    *sel = (*sel + 1) % writable_pl_count;
                }
                KeyCode::Up | KeyCode::Char('k') if writable_pl_count > 0 => {
                    *sel = (*sel + writable_pl_count - 1) % writable_pl_count;
                }
                KeyCode::Enter => {
                    let idx = *sel;
                    app.modal = ActiveModal::None;
                    app.confirm_add_to_playlist(idx);
                }
                _ => {}
            }
            return;
        }
        ActiveModal::CreatePlaylist { buf, personal } => {
            match key.code {
                KeyCode::Esc => app.modal = ActiveModal::None,
                KeyCode::Tab => {
                    if !app.config.personal_only_mode && app.ytm.is_authenticated() {
                        *personal = !*personal;
                    }
                }
                KeyCode::Backspace => {
                    buf.pop();
                }
                KeyCode::Enter => {
                    let title = buf.clone();
                    let is_personal = *personal;
                    app.modal = ActiveModal::None;
                    if is_personal {
                        app.create_personal_playlist(&title);
                    } else {
                        app.create_ytm_playlist(&title);
                    }
                }
                KeyCode::Char(c) => buf.push(c),
                _ => {}
            }
            return;
        }
        ActiveModal::RenamePersonalPlaylist { playlist_id, buf } => {
            match key.code {
                KeyCode::Esc => app.modal = ActiveModal::None,
                KeyCode::Backspace => {
                    buf.pop();
                }
                KeyCode::Enter => {
                    let pid = playlist_id.clone();
                    let name = buf.clone();
                    app.modal = ActiveModal::None;
                    app.rename_personal_playlist(&pid, &name);
                }
                KeyCode::Char(c) => buf.push(c),
                _ => {}
            }
            return;
        }
        ActiveModal::TextInput { buf, target, .. } => {
            let target = *target;
            match key.code {
                KeyCode::Esc => {
                    app.modal = match target {
                        crate::app::TextInputTarget::DownloadsDir => {
                            ActiveModal::Settings(SETTINGS_ROW_DOWNLOADS_DIR)
                        }
                        crate::app::TextInputTarget::LocalMusicDir => {
                            ActiveModal::LocalMusicManager(0)
                        }
                        crate::app::TextInputTarget::ConnectDeviceName => {
                            ActiveModal::Settings(SETTINGS_ROW_CONNECT_NAME)
                        }
                    };
                }
                KeyCode::Backspace => {
                    buf.pop();
                }
                KeyCode::Enter => {
                    let val = buf.trim().to_string();
                    app.modal = match target {
                        crate::app::TextInputTarget::DownloadsDir => {
                            let dir = if val.is_empty() {
                                None
                            } else {
                                Some(std::path::PathBuf::from(val))
                            };
                            app.set_downloads_dir(dir);
                            ActiveModal::Settings(SETTINGS_ROW_DOWNLOADS_DIR)
                        }
                        crate::app::TextInputTarget::LocalMusicDir => {
                            if !val.is_empty() {
                                app.add_local_music_dir(std::path::PathBuf::from(val));
                            }
                            ActiveModal::LocalMusicManager(0)
                        }
                        crate::app::TextInputTarget::ConnectDeviceName => {
                            app.set_connect_device_name(&val);
                            ActiveModal::Settings(SETTINGS_ROW_CONNECT_NAME)
                        }
                    };
                }
                KeyCode::Char(c) => buf.push(c),
                _ => {}
            }
            return;
        }
        ActiveModal::LocalMusicManager(sel) => {
            let count = app.config.effective_local_music_dirs().len();
            match key.code {
                KeyCode::Esc | KeyCode::Char('q') => {
                    app.modal = ActiveModal::Settings(SETTINGS_ROW_LOCAL_MUSIC);
                }
                KeyCode::Down | KeyCode::Char('j') if count > 0 => *sel = (*sel + 1) % count,
                KeyCode::Up | KeyCode::Char('k') if count > 0 => *sel = (*sel + count - 1) % count,
                KeyCode::Enter | KeyCode::Char(' ') => app.toggle_local_music_enabled(),
                KeyCode::Char('s') => app.scan_local_music(),
                KeyCode::Char('a') => {
                    let s = sonata_runtime::i18n::strings(app.config.language);
                    app.modal = ActiveModal::TextInput {
                        title: s.folders.to_string(),
                        prompt: s.local_folder_prompt.to_string(),
                        buf: String::new(),
                        target: crate::app::TextInputTarget::LocalMusicDir,
                    };
                }
                KeyCode::Char('d') | KeyCode::Char('x') | KeyCode::Delete if count > 0 => {
                    let idx = (*sel).min(count - 1);
                    app.remove_local_music_dir(idx);
                    let next_len = app.config.effective_local_music_dirs().len();
                    app.modal = ActiveModal::LocalMusicManager(if next_len == 0 {
                        0
                    } else {
                        idx.min(next_len - 1)
                    });
                }
                _ => {}
            }
            return;
        }
        ActiveModal::ServerManager(sel) => {
            let count = app.server_profiles.len();
            match key.code {
                KeyCode::Esc | KeyCode::Char('q') => {
                    app.modal = ActiveModal::Settings(SETTINGS_ROW_SERVERS);
                }
                KeyCode::Down | KeyCode::Char('j') if count > 0 => *sel = (*sel + 1) % count,
                KeyCode::Up | KeyCode::Char('k') if count > 0 => *sel = (*sel + count - 1) % count,
                KeyCode::Char('a') => {
                    app.modal = ActiveModal::AddServer(crate::app::ServerFormState::default());
                }
                KeyCode::Char('e') if count > 0 => {
                    let idx = (*sel).min(count - 1);
                    let form = crate::app::ServerFormState::from_profile(&app.server_profiles[idx]);
                    app.modal = ActiveModal::AddServer(form);
                }
                KeyCode::Char('t') if count > 0 => {
                    let idx = (*sel).min(count - 1);
                    let id = app.server_profiles[idx].id.clone();
                    app.probe_server_health(&id);
                }
                KeyCode::Char('s') if count > 0 => {
                    let idx = (*sel).min(count - 1);
                    let id = app.server_profiles[idx].id.clone();
                    app.run_server_speed_test(&id);
                }
                KeyCode::Enter | KeyCode::Char(' ') if count > 0 => {
                    let idx = (*sel).min(count - 1);
                    let id = app.server_profiles[idx].id.clone();
                    app.toggle_server_enabled(&id);
                }
                KeyCode::Char('b') if count > 0 => {
                    let idx = (*sel).min(count - 1);
                    let profile = app.server_profiles[idx].clone();
                    app.open_server_browser(profile);
                }
                KeyCode::Char('d') | KeyCode::Char('x') | KeyCode::Delete if count > 0 => {
                    let idx = (*sel).min(count - 1);
                    let id = app.server_profiles[idx].id.clone();
                    app.remove_server_profile(&id);
                    let next_len = app.server_profiles.len();
                    app.modal = ActiveModal::ServerManager(if next_len == 0 {
                        0
                    } else {
                        idx.min(next_len - 1)
                    });
                }
                _ => {}
            }
            return;
        }
        ActiveModal::AddServer(form) => {
            use crate::app::ServerFormField;
            use sonata_core::providers::servers::ServerKind;
            if key.modifiers.contains(KeyModifiers::CONTROL) && key.code == KeyCode::Char('t') {
                let snapshot = form.clone();
                app.test_server_form(&snapshot);
                return;
            }
            let cycle_kind = |kind: ServerKind, forward: bool| -> ServerKind {
                match (kind, forward) {
                    (ServerKind::Jellyfin, true) => ServerKind::Subsonic,
                    (ServerKind::Subsonic, true) => ServerKind::Smb,
                    (ServerKind::Smb, true) => ServerKind::WebDav,
                    (ServerKind::WebDav, true) => ServerKind::Jellyfin,
                    (ServerKind::Jellyfin, false) => ServerKind::WebDav,
                    (ServerKind::Subsonic, false) => ServerKind::Jellyfin,
                    (ServerKind::Smb, false) => ServerKind::Subsonic,
                    (ServerKind::WebDav, false) => ServerKind::Smb,
                }
            };
            match key.code {
                KeyCode::Esc => app.modal = ActiveModal::ServerManager(0),
                KeyCode::Tab | KeyCode::Down => {
                    form.focused = form.focused.next_for_kind(form.kind)
                }
                KeyCode::BackTab | KeyCode::Up => {
                    form.focused = form.focused.prev_for_kind(form.kind)
                }
                KeyCode::Left | KeyCode::Right if form.focused == ServerFormField::Kind => {
                    form.kind = cycle_kind(form.kind, key.code == KeyCode::Right);
                }
                KeyCode::Left | KeyCode::Right | KeyCode::Char(' ')
                    if form.focused == ServerFormField::AllowLanHttp =>
                {
                    form.allow_insecure_lan_http = !form.allow_insecure_lan_http;
                }
                KeyCode::Enter => {
                    if form.focused == ServerFormField::Kind {
                        form.kind = cycle_kind(form.kind, true);
                    } else if form.focused == ServerFormField::AllowLanHttp {
                        form.allow_insecure_lan_http = !form.allow_insecure_lan_http;
                    } else {
                        let snapshot = form.clone();
                        app.modal = ActiveModal::ServerManager(0);
                        app.save_server_form(&snapshot);
                    }
                }
                KeyCode::Backspace => match form.focused {
                    ServerFormField::Kind | ServerFormField::AllowLanHttp => {}
                    ServerFormField::Name => {
                        form.name.pop();
                    }
                    ServerFormField::BaseUrl => {
                        form.base_url.pop();
                    }
                    ServerFormField::Share => {
                        form.share.pop();
                    }
                    ServerFormField::Domain => {
                        form.domain.pop();
                    }
                    ServerFormField::MountPath => {
                        form.mount_path.pop();
                    }
                    ServerFormField::Username => {
                        form.username.pop();
                    }
                    ServerFormField::Password => {
                        form.password.pop();
                    }
                    ServerFormField::Token => {
                        form.token.pop();
                    }
                },
                KeyCode::Char(c) => match form.focused {
                    ServerFormField::Kind | ServerFormField::AllowLanHttp => {}
                    ServerFormField::Name => form.name.push(c),
                    ServerFormField::BaseUrl => form.base_url.push(c),
                    ServerFormField::Share => form.share.push(c),
                    ServerFormField::Domain => form.domain.push(c),
                    ServerFormField::MountPath => form.mount_path.push(c),
                    ServerFormField::Username => form.username.push(c),
                    ServerFormField::Password => form.password.push(c),
                    ServerFormField::Token => form.token.push(c),
                },
                _ => {}
            }
            return;
        }
        ActiveModal::ServerBrowser(st) => {
            use crate::app::ServerBrowserTab;
            let len = match st.tab {
                ServerBrowserTab::Tracks => app.server_tracks.len(),
                ServerBrowserTab::Playlists => app.server_playlists.len(),
                ServerBrowserTab::Albums => app.server_albums.len(),
                ServerBrowserTab::Artists => app.server_artists.len(),
                ServerBrowserTab::Libraries => app.server_libraries.len(),
            };
            match key.code {
                KeyCode::Esc | KeyCode::Char('q') => app.modal = ActiveModal::None,
                KeyCode::Tab | KeyCode::Right | KeyCode::Char('l') => {
                    st.tab = st.tab.next();
                    st.selected = 0;
                }
                KeyCode::BackTab | KeyCode::Left | KeyCode::Char('h') => {
                    st.tab = st.tab.prev();
                    st.selected = 0;
                }
                KeyCode::Down | KeyCode::Char('j') if len > 0 => {
                    st.selected = (st.selected + 1) % len;
                }
                KeyCode::Up | KeyCode::Char('k') if len > 0 => {
                    st.selected = (st.selected + len - 1) % len;
                }
                KeyCode::Char('r') => {
                    let sid = st.server_id.clone();
                    let folder = st.folder_path.clone();
                    app.load_server_browse(sid, None, folder);
                }
                KeyCode::Backspace => {
                    let sid = st.server_id.clone();
                    let parent = st.folder_path.as_deref().and_then(|p| {
                        let trimmed = p.trim_end_matches('/');
                        trimmed.rsplit_once('/').map(|(a, _)| a.to_string())
                    });
                    app.load_server_browse(sid, None, parent);
                }
                KeyCode::Enter => {
                    app.activate_server_browser_item();
                }
                _ => {}
            }
            return;
        }
        ActiveModal::Help => {
            if matches!(
                key.code,
                KeyCode::Esc
                    | KeyCode::Char('q')
                    | KeyCode::Char('?')
                    | KeyCode::Char('k')
                    | KeyCode::Char('K')
                    | KeyCode::Enter
            ) {
                app.modal = ActiveModal::None;
            }
            return;
        }
        ActiveModal::ListeningStats(st) => {
            use sonata_core::stats::StatsWindow;
            let row_len = match st.tab {
                1 => app.stats_summary.top_artists.len(),
                2 => app.stats_summary.top_albums.len(),
                _ => app.stats_summary.top_tracks.len(),
            };
            match key.code {
                KeyCode::Esc | KeyCode::Char('q') => app.modal = ActiveModal::None,
                KeyCode::Char('1') => {
                    st.selected = 0;
                    app.refresh_listening_stats(StatsWindow::Week);
                }
                KeyCode::Char('2') => {
                    st.selected = 0;
                    app.refresh_listening_stats(StatsWindow::Month);
                }
                KeyCode::Char('3') => {
                    st.selected = 0;
                    app.refresh_listening_stats(StatsWindow::Year);
                }
                KeyCode::Char('4') => {
                    st.selected = 0;
                    app.refresh_listening_stats(StatsWindow::AllTime);
                }
                KeyCode::Tab | KeyCode::Right | KeyCode::Char('l') => {
                    st.tab = (st.tab + 1) % 3;
                    st.selected = 0;
                }
                KeyCode::BackTab | KeyCode::Left | KeyCode::Char('h') => {
                    st.tab = (st.tab + 2) % 3;
                    st.selected = 0;
                }
                KeyCode::Down | KeyCode::Char('j') if row_len > 0 => {
                    st.selected = (st.selected + 1) % row_len;
                }
                KeyCode::Up | KeyCode::Char('k') if row_len > 0 => {
                    st.selected = (st.selected + row_len - 1) % row_len;
                }
                KeyCode::Char('r') => app.refresh_listening_stats(app.stats_window),
                KeyCode::Enter if st.tab == 0 && row_len > 0 => {
                    let idx = st.selected.min(row_len - 1);
                    if let Some(stat) = app.stats_summary.top_tracks.get(idx) {
                        let source = if stat.source_tag.eq_ignore_ascii_case("SPF") {
                            sonata_core::providers::ProviderSource::Spotify
                        } else {
                            sonata_core::providers::ProviderSource::YouTubeMusic
                        };
                        let tr = sonata_core::providers::Track {
                            id: stat.track_id.clone(),
                            title: stat.title.clone(),
                            artist: stat.artist.clone(),
                            album: stat.album.clone(),
                            duration_secs: None,
                            thumbnail_url: None,
                            source,
                            audio_badge: (!stat.source_tag.is_empty())
                                .then(|| stat.source_tag.clone()),
                            set_video_id: None,
                            liked: false,
                            album_id: None,
                            is_explicit: false,
                        };
                        if crate::app::can_play_tui_track(
                            &tr,
                            app.config.personal_only_mode,
                            app.downloaded_track_ids.contains(&tr.id),
                        ) {
                            app.modal = ActiveModal::None;
                            app.enqueue_session_cmd(
                                sonata_runtime::player::SessionCommand::PlayQueue {
                                    tracks: vec![tr],
                                    start_index: 0,
                                    push_history: false,
                                },
                            );
                        } else {
                            let s = sonata_runtime::i18n::strings(app.config.language);
                            app.status_line = s.personal_only_streaming_disabled.to_string();
                        }
                    }
                }
                _ => {}
            }
            return;
        }
        ActiveModal::LastFmConfig(form) => {
            use crate::app::LastFmField;
            match key.code {
                KeyCode::Esc => app.modal = ActiveModal::Settings(SETTINGS_ROW_LASTFM),
                KeyCode::Tab | KeyCode::Down => form.focused = form.focused.next(),
                KeyCode::BackTab | KeyCode::Up => form.focused = form.focused.prev(),
                KeyCode::Left | KeyCode::Right | KeyCode::Char(' ')
                    if form.focused == LastFmField::Enabled =>
                {
                    form.enabled = !form.enabled;
                }
                KeyCode::Enter => {
                    let snapshot = form.clone();
                    app.modal = ActiveModal::Settings(SETTINGS_ROW_LASTFM);
                    app.save_lastfm_form(&snapshot);
                }
                KeyCode::Backspace => match form.focused {
                    LastFmField::Enabled => {}
                    LastFmField::Username => {
                        form.username.pop();
                    }
                    LastFmField::ApiKey => {
                        form.api_key.pop();
                    }
                    LastFmField::ApiSecret => {
                        form.api_secret.pop();
                    }
                    LastFmField::SessionKey => {
                        form.session_key.pop();
                    }
                },
                KeyCode::Char(c) => match form.focused {
                    LastFmField::Enabled => {}
                    LastFmField::Username => form.username.push(c),
                    LastFmField::ApiKey => form.api_key.push(c),
                    LastFmField::ApiSecret => form.api_secret.push(c),
                    LastFmField::SessionKey => form.session_key.push(c),
                },
                _ => {}
            }
            return;
        }
        ActiveModal::ListenBrainzConfig(form) => {
            use crate::app::ListenBrainzField;
            match key.code {
                KeyCode::Esc => app.modal = ActiveModal::Settings(SETTINGS_ROW_LISTENBRAINZ),
                KeyCode::Tab | KeyCode::Down => form.focused = form.focused.next(),
                KeyCode::BackTab | KeyCode::Up => form.focused = form.focused.prev(),
                KeyCode::Left | KeyCode::Right | KeyCode::Char(' ')
                    if form.focused == ListenBrainzField::Enabled =>
                {
                    form.enabled = !form.enabled;
                }
                KeyCode::Enter => {
                    let snapshot = form.clone();
                    app.modal = ActiveModal::Settings(SETTINGS_ROW_LISTENBRAINZ);
                    app.save_listenbrainz_form(&snapshot);
                }
                KeyCode::Backspace => match form.focused {
                    ListenBrainzField::Enabled => {}
                    ListenBrainzField::Username => {
                        form.username.pop();
                    }
                    ListenBrainzField::Token => {
                        form.token.pop();
                    }
                },
                KeyCode::Char(c) => match form.focused {
                    ListenBrainzField::Enabled => {}
                    ListenBrainzField::Username => form.username.push(c),
                    ListenBrainzField::Token => form.token.push(c),
                },
                _ => {}
            }
            return;
        }
        ActiveModal::ConnectManager(sel) => {
            if app.connect_pending_pair.is_some() {
                match key.code {
                    KeyCode::Char('y') | KeyCode::Char('Y') | KeyCode::Enter => {
                        app.approve_connect_pair();
                        return;
                    }
                    KeyCode::Char('n') | KeyCode::Char('N') | KeyCode::Esc => {
                        app.reject_connect_pair();
                        return;
                    }
                    _ => {}
                }
            }
            let count = app.connect_paired_devices.len();
            match key.code {
                KeyCode::Esc | KeyCode::Char('q') => {
                    app.modal = ActiveModal::Settings(SETTINGS_ROW_CONNECT);
                }
                KeyCode::Down | KeyCode::Char('j') if count > 0 => *sel = (*sel + 1) % count,
                KeyCode::Up | KeyCode::Char('k') if count > 0 => *sel = (*sel + count - 1) % count,
                KeyCode::Char('t') | KeyCode::Char(' ') => app.toggle_connect(),
                KeyCode::Char('r') => app.regenerate_connect_pin(),
                KeyCode::Char('n') => {
                    let s = sonata_runtime::i18n::strings(app.config.language);
                    let buf = app.config.effective_connect_device_name().to_string();
                    app.modal = ActiveModal::TextInput {
                        title: s.connect_device_name.to_string(),
                        prompt: s.connect_name_prompt.to_string(),
                        buf,
                        target: crate::app::TextInputTarget::ConnectDeviceName,
                    };
                }
                KeyCode::Char('d') | KeyCode::Char('x') | KeyCode::Delete if count > 0 => {
                    let idx = (*sel).min(count - 1);
                    let dev_id = app.connect_paired_devices[idx].device_id.clone();
                    app.unpair_connect_device(&dev_id);
                    let next_len = app.connect_paired_devices.len();
                    app.modal = ActiveModal::ConnectManager(if next_len == 0 {
                        0
                    } else {
                        idx.min(next_len - 1)
                    });
                }
                _ => {}
            }
            return;
        }
        ActiveModal::Equalizer { selected_band } => {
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
            return;
        }
        ActiveModal::AudioPipeline => {
            match key.code {
                KeyCode::Char('r') | KeyCode::Char('R') => {
                    app.refresh_audio_devices();
                }
                KeyCode::Char('o') | KeyCode::Char('O') => {
                    app.audio_pipeline_opened_from_settings = false;
                    app.modal = ActiveModal::Settings(SETTINGS_ROW_AUDIO_DEVICE);
                }
                KeyCode::Char('A') => {
                    app.audio_pipeline_opened_from_settings = false;
                    app.open_equalizer_modal();
                }
                KeyCode::Esc | KeyCode::Char('q') | KeyCode::Char('I') | KeyCode::Enter => {
                    app.modal = if app.audio_pipeline_opened_from_settings {
                        ActiveModal::Settings(SETTINGS_ROW_AUDIO_PIPELINE)
                    } else {
                        ActiveModal::None
                    };
                    app.audio_pipeline_opened_from_settings = false;
                }
                _ => {}
            }
            return;
        }
        ActiveModal::None => {
            if app.connect_pending_pair.is_some() && app.focus != FocusPane::SearchInput {
                match key.code {
                    KeyCode::Char('y') | KeyCode::Char('Y') | KeyCode::Enter => {
                        app.approve_connect_pair();
                        return;
                    }
                    KeyCode::Char('n') | KeyCode::Char('N') | KeyCode::Esc => {
                        app.reject_connect_pair();
                        return;
                    }
                    _ => {}
                }
            }
        }
    }

    if app.focus == FocusPane::SearchInput {
        match key.code {
            KeyCode::Esc => app.focus = FocusPane::Tracks,
            KeyCode::Tab => app.focus = FocusPane::Sidebar,
            KeyCode::Backspace => {
                app.search_query.pop();
            }
            KeyCode::Enter => {
                app.trigger_search();
                app.focus = FocusPane::Tracks;
            }
            KeyCode::Char(c) => app.search_query.push(c),
            _ => {}
        }
        return;
    }

    match key.code {
        KeyCode::Char('q') => app.should_quit = true,
        KeyCode::Char('k') | KeyCode::Char('K') | KeyCode::Char('?') => {
            app.modal = ActiveModal::Help;
        }
        KeyCode::Char('/') => app.focus = FocusPane::SearchInput,
        KeyCode::Tab => {
            app.focus = match app.focus {
                FocusPane::Sidebar => FocusPane::Tracks,
                FocusPane::Tracks | FocusPane::SearchInput => FocusPane::Sidebar,
            };
        }
        KeyCode::Left | KeyCode::Char('h') => app.focus = FocusPane::Tracks,
        KeyCode::Right | KeyCode::Char('l') => app.focus = FocusPane::Sidebar,
        KeyCode::Char('H') => app.adjust_focused_pane_width(-2),
        KeyCode::Char('L') => app.adjust_focused_pane_width(2),
        KeyCode::Down | KeyCode::Char('j') => move_cursor(app, 1),
        KeyCode::Up => move_cursor(app, -1),
        KeyCode::Char('g') => jump_cursor(app, true),
        KeyCode::Char('G') => jump_cursor(app, false),
        KeyCode::Enter => match app.focus {
            FocusPane::Sidebar => app.activate_sidebar_selection(),
            FocusPane::Tracks => app.play_selected_track(),
            FocusPane::SearchInput => {}
        },
        KeyCode::Char(' ') => app.toggle_pause(),
        KeyCode::Char('n') => app.play_next_track(),
        KeyCode::Char('p') => app.play_prev_track(),
        KeyCode::Char('>') | KeyCode::Char('.') => app.seek(5.0),
        KeyCode::Char('<') | KeyCode::Char(',') => app.seek(-5.0),
        KeyCode::Char(']') => app.step_playback_speed(true),
        KeyCode::Char('[') => app.step_playback_speed(false),
        KeyCode::Char('{') => {
            app.step_lyrics_offset(-sonata_core::cache::LYRIC_OFFSET_STEP_MS);
        }
        KeyCode::Char('}') => {
            app.step_lyrics_offset(sonata_core::cache::LYRIC_OFFSET_STEP_MS);
        }
        KeyCode::Char('\\') => app.reset_lyrics_offset(),
        KeyCode::Char('T') => app.toggle_lyrics_translate(),
        KeyCode::Char('O') => app.toggle_lyrics_romanize(),
        KeyCode::Char('+') | KeyCode::Char('=') => app.adjust_volume(5),
        KeyCode::Char('-') | KeyCode::Char('_') => app.adjust_volume(-5),
        KeyCode::Char('s') => app.toggle_shuffle(),
        KeyCode::Char('r') => app.cycle_repeat(),
        KeyCode::Char('E') => app.toggle_autoplay(),
        KeyCode::Char('t') => {
            let cur_idx = app
                .themes
                .iter()
                .position(|t| t.name == app.theme.name)
                .unwrap_or(0);
            app.modal = ActiveModal::ThemePicker(cur_idx, app.theme.name.clone());
        }
        KeyCode::Char('i') => app.modal = ActiveModal::SpotifyImport(String::new()),
        KeyCode::Char('u') => app.modal = ActiveModal::ImportPlaylist { buf: String::new() },
        KeyCode::Char('M') => app.export_active_playlist("m3u8"),
        KeyCode::Char('J') => app.export_active_playlist("json"),
        KeyCode::Char('U') => app.deduplicate_active_personal_playlist(),
        KeyCode::Char('d') => app.toggle_download_selected_track(),
        KeyCode::Char('D') => app.toggle_download_visible_collection(),
        KeyCode::Char('y') => app.toggle_like_selected(),
        KeyCode::Char('a') => app.open_add_to_playlist_modal(),
        KeyCode::Char('v') => app.cycle_library_source(true),
        KeyCode::Char('e') => {
            if let Some(crate::app::SidebarEntry::PersonalPlaylist(ppl)) =
                app.sidebar_items.get(app.sidebar_idx).cloned()
            {
                app.modal = ActiveModal::RenamePersonalPlaylist {
                    playlist_id: ppl.id,
                    buf: ppl.name,
                };
            }
        }
        KeyCode::Char('x') | KeyCode::Delete => {
            if app.focus == FocusPane::Sidebar {
                if let Some(crate::app::SidebarEntry::PersonalPlaylist(ppl)) =
                    app.sidebar_items.get(app.sidebar_idx).cloned()
                {
                    app.delete_personal_playlist(&ppl.id);
                    return;
                }
            }
            app.remove_selected_from_playlist();
        }
        KeyCode::Char('c') => {
            let personal = app.config.personal_only_mode
                || !app.ytm.is_authenticated()
                || app.active_source != crate::app::TuiLibrarySource::YouTube;
            app.modal = ActiveModal::CreatePlaylist {
                buf: String::new(),
                personal,
            };
        }
        KeyCode::Char('S') => app.modal = ActiveModal::Settings(0),
        KeyCode::Char('A') => app.open_equalizer_modal(),
        KeyCode::Char('I') => {
            app.audio_pipeline_opened_from_settings = false;
            app.modal = ActiveModal::AudioPipeline;
        }
        KeyCode::Char('W') => {
            app.refresh_listening_stats(app.stats_window);
            app.modal = ActiveModal::ListeningStats(crate::app::StatsModalState {
                tab: 0,
                selected: 0,
            });
        }
        KeyCode::Char('C') => app.modal = ActiveModal::ConnectManager(0),
        KeyCode::Char('m') => app.toggle_mini_mode(),
        KeyCode::Char('R') => app.refresh_account(),
        _ => {}
    }
}

pub fn handle_mouse(app: &mut App, mouse: MouseEvent) {
    if app.modal != ActiveModal::None {
        let delta: isize = match mouse.kind {
            MouseEventKind::ScrollUp => -1,
            MouseEventKind::ScrollDown => 1,
            _ => return,
        };
        let theme_count = app.themes.len();
        let writable_count = app.playlist_add_targets_for_selected().len();
        let mut eq_scroll_band: Option<usize> = None;
        match &mut app.modal {
            ActiveModal::ThemePicker(sel, _) if theme_count > 0 => {
                let next = ((*sel as isize + delta).rem_euclid(theme_count as isize)) as usize;
                *sel = next;
                app.apply_theme_by_index(next);
            }
            ActiveModal::Settings(sel) => {
                let n = SETTINGS_ROW_COUNT as isize;
                *sel = ((*sel as isize + delta).rem_euclid(n)) as usize;
            }
            ActiveModal::AddToPlaylist(sel) if writable_count > 0 => {
                *sel = ((*sel as isize + delta).rem_euclid(writable_count as isize)) as usize;
            }
            ActiveModal::Equalizer { selected_band } => {
                eq_scroll_band = Some(*selected_band);
            }
            _ => {}
        }
        if let Some(band) = eq_scroll_band {
            app.adjust_eq_band(band, if delta < 0 { EQ_STEP_DB } else { -EQ_STEP_DB });
        }
        return;
    }

    let x = mouse.column;
    let y = mouse.row;
    let rects = app.ui_rects;

    match mouse.kind {
        MouseEventKind::ScrollUp => {
            if contains(rects.tracks_rows, x, y) {
                app.focus = FocusPane::Tracks;
                move_cursor(app, -1);
            } else if contains(rects.sidebar_inner, x, y) {
                app.focus = FocusPane::Sidebar;
                move_cursor(app, -1);
            } else if contains(rects.player_bar, x, y) {
                app.adjust_volume(2);
            }
        }
        MouseEventKind::ScrollDown => {
            if contains(rects.tracks_rows, x, y) {
                app.focus = FocusPane::Tracks;
                move_cursor(app, 1);
            } else if contains(rects.sidebar_inner, x, y) {
                app.focus = FocusPane::Sidebar;
                move_cursor(app, 1);
            } else if contains(rects.player_bar, x, y) {
                app.adjust_volume(-2);
            }
        }
        MouseEventKind::Drag(MouseButton::Left) => {
            if let Some(target) = app.dragging_split {
                resize_split(app, target, x, y);
            } else if contains(rects.volume_bar, x, y) && rects.volume_bar.width > 0 {
                let denom = rects.volume_bar.width.saturating_sub(1).max(1) as f64;
                let rel = x.saturating_sub(rects.volume_bar.x) as f64 / denom;
                app.set_volume((rel.clamp(0.0, 1.0) * 100.0).round() as u8, false);
            } else if contains(rects.progress_bar, x, y)
                && app.playback.duration_secs > 1.0
                && rects.progress_bar.width > 0
            {
                let rel = (x.saturating_sub(rects.progress_bar.x)) as f64
                    / rects.progress_bar.width as f64;
                app.seek_to((rel.clamp(0.0, 1.0)) * app.playback.duration_secs);
            }
        }
        MouseEventKind::Up(MouseButton::Left) => {
            if app.dragging_split.take().is_some() {
                app.save_config_async();
            }
            app.flush_config();
        }
        MouseEventKind::Down(MouseButton::Left) => {
            if rects.main_area.width > 0
                && y >= rects.main_area.y
                && y < rects.main_area.y + rects.main_area.height
            {
                if rects.split_left_x > 0 && x.abs_diff(rects.split_left_x) <= 1 {
                    app.dragging_split = Some(SplitTarget::LeftCol);
                    return;
                }
                if rects.split_right_x > 0 && x.abs_diff(rects.split_right_x) <= 1 {
                    app.dragging_split = Some(SplitTarget::RightCol);
                    return;
                }
                if rects.split_art_y > 0
                    && x < rects.split_left_x
                    && y.abs_diff(rects.split_art_y) <= 1
                {
                    app.dragging_split = Some(SplitTarget::ArtLyrics);
                    return;
                }
            }
            if contains(rects.album_art_box, x, y) {
                let now = Instant::now();
                let is_double = app
                    .last_art_click
                    .is_some_and(|t| now.duration_since(t) <= Duration::from_millis(450));
                if is_double {
                    app.last_art_click = None;
                    app.toggle_mini_mode();
                } else {
                    app.last_art_click = Some(now);
                }
            } else if contains(rects.ctrl_prev, x, y) {
                app.play_prev_track();
            } else if contains(rects.ctrl_play, x, y) {
                app.toggle_pause();
            } else if contains(rects.ctrl_next, x, y) {
                app.play_next_track();
            } else if contains(rects.search_bar, x, y) {
                app.focus = FocusPane::SearchInput;
            } else if contains(rects.sidebar_inner, x, y) {
                app.focus = FocusPane::Sidebar;
                let idx = app.sidebar_state.offset() + (y - rects.sidebar_inner.y) as usize;
                if idx < app.sidebar_items.len() {
                    app.sidebar_idx = idx;
                    app.activate_sidebar_selection();
                }
            } else if contains(rects.tracks_rows, x, y) {
                app.focus = FocusPane::Tracks;
                let idx = app.track_table_state.offset() + (y - rects.tracks_rows.y) as usize;
                if idx < app.visible_tracks.len() {
                    let now = Instant::now();
                    let is_double = app.last_track_click.is_some_and(|(t, prev)| {
                        prev == idx && now.duration_since(t) <= Duration::from_millis(450)
                    });
                    app.track_table_state.select(Some(idx));
                    if is_double {
                        app.last_track_click = None;
                        app.play_selected_track();
                    } else {
                        app.last_track_click = Some((now, idx));
                    }
                }
            } else if contains(rects.volume_bar, x, y) && rects.volume_bar.width > 0 {
                let denom = rects.volume_bar.width.saturating_sub(1).max(1) as f64;
                let rel = x.saturating_sub(rects.volume_bar.x) as f64 / denom;
                app.set_volume((rel.clamp(0.0, 1.0) * 100.0).round() as u8, true);
            } else if contains(rects.progress_bar, x, y) {
                if app.playback.duration_secs > 1.0 && rects.progress_bar.width > 0 {
                    let rel = (x.saturating_sub(rects.progress_bar.x)) as f64
                        / rects.progress_bar.width as f64;
                    let target = (rel.clamp(0.0, 1.0)) * app.playback.duration_secs;
                    app.seek_to(target);
                }
            } else if contains(rects.player_top, x, y) {
                app.toggle_pause();
            }
        }
        MouseEventKind::Down(MouseButton::Right) if contains(rects.tracks_rows, x, y) => {
            app.focus = FocusPane::Tracks;
            let idx = app.track_table_state.offset() + (y - rects.tracks_rows.y) as usize;
            if idx < app.visible_tracks.len() {
                app.track_table_state.select(Some(idx));
                app.open_add_to_playlist_modal();
            }
        }
        _ => {}
    }
}

fn resize_split(app: &mut App, target: SplitTarget, x: u16, y: u16) {
    let main = app.ui_rects.main_area;
    match target {
        SplitTarget::LeftCol if main.width > 0 => {
            let pct = (((x.saturating_sub(main.x)) as u32 * 100) / main.width as u32).clamp(18, 52)
                as u16;
            if 100u16.saturating_sub(pct + app.config.right_pane_pct) >= 20 {
                app.config.left_pane_pct = pct;
            }
        }
        SplitTarget::RightCol if main.width > 0 => {
            let right_w = (main.x + main.width).saturating_sub(x);
            let pct = ((right_w as u32 * 100) / main.width as u32).clamp(14, 48) as u16;
            if 100u16.saturating_sub(app.config.left_pane_pct + pct) >= 20 {
                app.config.right_pane_pct = pct;
            }
        }
        SplitTarget::ArtLyrics if app.ui_rects.left_col_area.height > 0 => {
            let area = app.ui_rects.left_col_area;
            let (fw, fh) = app.picker.font_size();
            let inner_w = area.width.saturating_sub(2) as u32;
            let ideal_art_h = ((inner_w * fw.max(1) as u32) / fh.max(1) as u32) as i32 + 2;
            let desired_h = y.saturating_sub(area.y) as i32;
            let max_art_h = area.height.saturating_sub(6).max(8) as i32;
            let clamped_h = desired_h.clamp(8.min(max_art_h), max_art_h);
            app.config.art_height_offset = (clamped_h - ideal_art_h) as i16;
        }
        _ => {}
    }
}

fn contains(rect: Rect, x: u16, y: u16) -> bool {
    rect.width > 0
        && rect.height > 0
        && x >= rect.x
        && x < rect.x.saturating_add(rect.width)
        && y >= rect.y
        && y < rect.y.saturating_add(rect.height)
}

fn move_cursor(app: &mut App, delta: isize) {
    match app.focus {
        FocusPane::Sidebar => {
            if app.sidebar_items.is_empty() {
                return;
            }
            let len = app.sidebar_items.len() as isize;
            app.sidebar_idx = ((app.sidebar_idx as isize + delta).clamp(0, len - 1)) as usize;
        }
        FocusPane::Tracks => {
            if app.visible_tracks.is_empty() {
                return;
            }
            let len = app.visible_tracks.len() as isize;
            let cur = app.track_table_state.selected().unwrap_or(0) as isize;
            let next = (cur + delta).clamp(0, len - 1) as usize;
            app.track_table_state.select(Some(next));
        }
        FocusPane::SearchInput => {}
    }
}

fn jump_cursor(app: &mut App, top: bool) {
    match app.focus {
        FocusPane::Sidebar if !app.sidebar_items.is_empty() => {
            app.sidebar_idx = if top { 0 } else { app.sidebar_items.len() - 1 };
        }
        FocusPane::Tracks if !app.visible_tracks.is_empty() => {
            let idx = if top { 0 } else { app.visible_tracks.len() - 1 };
            app.track_table_state.select(Some(idx));
        }
        _ => {}
    }
}

#[cfg(test)]
mod tests {
    use super::handle_key;
    use crate::app::{ActiveModal, App};
    use crate::ui::modals::{
        SETTINGS_ROW_AUDIO_DEVICE, SETTINGS_ROW_AUDIO_EXCLUSIVE, SETTINGS_ROW_AUDIO_PIPELINE,
        SETTINGS_ROW_CONNECT, SETTINGS_ROW_CONNECT_NAME, SETTINGS_ROW_DOWNLOADS_DIR,
        SETTINGS_ROW_EQUALIZER, SETTINGS_ROW_LASTFM, SETTINGS_ROW_LISTENBRAINZ,
        SETTINGS_ROW_LOCAL_MUSIC, SETTINGS_ROW_NORMALIZATION, SETTINGS_ROW_SERVERS,
    };
    use crossterm::event::{KeyCode, KeyEvent, KeyModifiers};
    use sonata_runtime::config::{AppConfig, EqPreset, NormalizationMode, EQ_MAX_DB, EQ_MIN_DB};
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

        // Left wraps 0 -> 4, Right wraps 4 -> 0, Right advances 0 -> 1.
        handle_key(&mut app, key(KeyCode::Left));
        assert_eq!(app.modal, ActiveModal::Equalizer { selected_band: 4 });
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
        app.config.eq_bands_db = [0.0; 5];
        handle_key(&mut app, key(KeyCode::Char('p')));
        assert_eq!(
            app.config.eq_bands_db,
            EqPreset::BassBoost.bands_db().unwrap()
        );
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
        assert_ne!(app.config.eq_bands_db, [0.0; 5]);
        handle_key(&mut app, key(KeyCode::Char('r')));
        assert_eq!(app.config.eq_bands_db, [0.0; 5]);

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
        app.modal = ActiveModal::Settings(SETTINGS_ROW_NORMALIZATION);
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
        app.modal = ActiveModal::Settings(SETTINGS_ROW_EQUALIZER);
        assert!(!app.config.eq_enabled);
        handle_key(&mut app, key(KeyCode::Right));
        assert!(app.config.eq_enabled);
        handle_key(&mut app, key(KeyCode::Left));
        assert!(!app.config.eq_enabled);
        handle_key(&mut app, key(KeyCode::Enter));
        assert_eq!(app.modal, ActiveModal::Equalizer { selected_band: 0 });

        // Verify shifted sub-modal return indices stay aligned.
        for (row, expected_modal_check) in [
            (SETTINGS_ROW_LOCAL_MUSIC, true),
            (SETTINGS_ROW_SERVERS, true),
            (SETTINGS_ROW_AUDIO_PIPELINE, true),
            (SETTINGS_ROW_DOWNLOADS_DIR, true),
            (SETTINGS_ROW_LASTFM, true),
            (SETTINGS_ROW_LISTENBRAINZ, true),
            (SETTINGS_ROW_CONNECT, true),
            (SETTINGS_ROW_CONNECT_NAME, true),
        ] {
            assert!(expected_modal_check);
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
            AudioOutputDevice {
                name: "auto".to_string(),
                description: "Auto".to_string(),
            },
            AudioOutputDevice {
                name: "alsa/hw:CARD=DAC,DEV=0".to_string(),
                description: "USB DAC".to_string(),
            },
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
        assert_eq!(app.modal, ActiveModal::Settings(SETTINGS_ROW_AUDIO_DEVICE));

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
        app.modal = ActiveModal::Settings(SETTINGS_ROW_AUDIO_EXCLUSIVE);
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
            Some("Bass Boost")
        );
        handle_key(&mut app, key(KeyCode::Char('B')));
        handle_key(&mut app, key(KeyCode::Char('B')));
        assert_eq!(app.config.device_eq_profiles.get("auto"), None);

        assert!(app.config.device_auto_eq_enabled);
        handle_key(&mut app, key(KeyCode::Char('a')));
        assert!(!app.config.device_auto_eq_enabled);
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
            if let Ok(Some(ev)) = tokio::time::timeout(Duration::from_millis(50), arx.recv()).await
            {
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
            && (!app.status_line.contains(s.playlist_dedup_removed)
                || app.visible_tracks.len() != 2)
        {
            if let Ok(Some(ev)) = tokio::time::timeout(Duration::from_millis(50), arx.recv()).await
            {
                app.handle_app_event(ev);
            }
        }
        assert_eq!(app.visible_tracks.len(), 2);
        assert_eq!(app.personal_playlists[0].tracks.len(), 2);
        assert!(app.status_line.contains(s.playlist_dedup_removed));

        // Second 'U' reports no duplicates found.
        handle_key(&mut app, key(KeyCode::Char('U')));
        let deadline = tokio::time::Instant::now() + Duration::from_secs(3);
        while tokio::time::Instant::now() < deadline
            && !app.status_line.contains(s.playlist_dedup_none)
        {
            if let Ok(Some(ev)) = tokio::time::timeout(Duration::from_millis(50), arx.recv()).await
            {
                app.handle_app_event(ev);
            }
        }
        assert!(app.status_line.contains(s.playlist_dedup_none));

        // 'M' exports M3U8 and 'J' exports JSON into downloads_dir/playlists.
        let export_dir = app.config.effective_downloads_dir().join("playlists");
        handle_key(&mut app, key(KeyCode::Char('M')));
        let deadline = tokio::time::Instant::now() + Duration::from_secs(3);
        while tokio::time::Instant::now() < deadline
            && !app.status_line.contains(s.playlist_exported)
        {
            if let Ok(Some(ev)) = tokio::time::timeout(Duration::from_millis(50), arx.recv()).await
            {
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
        while tokio::time::Instant::now() < deadline
            && !app.status_line.contains(s.playlist_exported)
        {
            if let Ok(Some(ev)) = tokio::time::timeout(Duration::from_millis(50), arx.recv()).await
            {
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
        use crate::ui::modals::{SETTINGS_ROW_AUTOMIX, SETTINGS_ROW_AUTOMIX_MODELS};

        let (mut app, _srx, _arx) = App::new_for_test(AppConfig::default());
        app.pending_session_cmds.clear();
        assert!(!app.config.automix_enabled);

        app.modal = ActiveModal::Settings(SETTINGS_ROW_AUTOMIX);
        handle_key(&mut app, key(KeyCode::Enter));
        assert!(app.config.automix_enabled);
        assert!(matches!(
            app.pending_session_cmds.back(),
            Some(SessionCommand::SetAutomix(true))
        ));

        handle_key(&mut app, key(KeyCode::Left));
        assert!(!app.config.automix_enabled);
        assert!(matches!(
            app.pending_session_cmds.back(),
            Some(SessionCommand::SetAutomix(false))
        ));

        app.modal = ActiveModal::Settings(SETTINGS_ROW_AUTOMIX_MODELS);
        handle_key(&mut app, key(KeyCode::Delete));
        let s = sonata_runtime::i18n::strings(app.config.language);
        assert_eq!(app.status_line, s.automix_models_deleted_notice);
    }
}
