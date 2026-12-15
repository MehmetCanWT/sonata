//! Mouse scroll, click, double-click, and split-border drag handling for the TUI.
//!
//! 1. **Modal & Pairing Interactions (`handle_modal_mouse`)**: Routes clicks, wheel scrolling, EQ slider drags, tabs, buttons, and `[×]` / outside dismissal across all modals.
//! 2. **Workspace Interactions (`handle_workspace_mouse`)**: Handles toolbar actions, source tabs, synced lyrics click-to-seek and offset controls, playback transport, volume/seek scrubbing, and split-pane resizing.

use super::navigation::move_cursor;
use crate::app::{
    ActiveModal, App, FocusPane, LastFmField, ListenBrainzField, ModalButtonAction,
    ServerBrowserTab, ServerFormField, SplitTarget, StatsModalState, TextInputTarget,
};
use crate::ui::modals::{
    settings_row_at, settings_row_index, visible_settings_count, SettingsRow, SETTINGS_TAB_COUNT,
};
use crossterm::event::{MouseButton, MouseEvent, MouseEventKind};
use ratatui::layout::Rect;
use sonata_core::providers::servers::ServerKind;
use sonata_core::stats::StatsWindow;
use sonata_runtime::config::{sanitize_eq_bands, EQ_MAX_DB, EQ_MIN_DB, EQ_STEP_DB};
use std::time::{Duration, Instant};

const DOUBLE_CLICK_WINDOW: Duration = Duration::from_millis(450);

/// Dispatches a terminal mouse event to active Connect prompts, modals, or workspace hit regions.
pub(crate) fn handle_mouse(app: &mut App, mouse: MouseEvent) {
    let x = mouse.column;
    let y = mouse.row;
    let rects = app.ui_rects.clone();

    if app.connect_pending_pair.is_some() {
        handle_connect_pair_mouse(app, &rects.modal, mouse.kind, x, y);
        return;
    }

    if app.modal != ActiveModal::None {
        handle_modal_mouse(app, &rects.modal, mouse.kind, x, y);
        return;
    }

    handle_workspace_mouse(app, &rects, mouse.kind, x, y);
}

fn handle_connect_pair_mouse(
    app: &mut App,
    modal_rects: &crate::app::ModalMouseRects,
    kind: MouseEventKind,
    x: u16,
    y: u16,
) {
    if !matches!(kind, MouseEventKind::Down(MouseButton::Left)) {
        return;
    }
    if contains(modal_rects.close_btn, x, y) {
        app.reject_connect_pair();
        return;
    }
    if let Some((_, action)) = modal_rects
        .buttons
        .iter()
        .find(|(rect, _)| contains(*rect, x, y))
    {
        match action {
            ModalButtonAction::ConnectPairApprove => app.approve_connect_pair(),
            ModalButtonAction::ConnectPairReject => {
                app.reject_connect_pair();
            }
            _ => {}
        }
        return;
    }
    if modal_rects.popup.width > 0 && !contains(modal_rects.popup, x, y) {
        app.reject_connect_pair();
    }
}

fn handle_modal_mouse(
    app: &mut App,
    modal_rects: &crate::app::ModalMouseRects,
    kind: MouseEventKind,
    x: u16,
    y: u16,
) {
    match kind {
        MouseEventKind::ScrollUp => handle_modal_scroll(app, modal_rects, -1, x, y),
        MouseEventKind::ScrollDown => handle_modal_scroll(app, modal_rects, 1, x, y),
        MouseEventKind::Drag(MouseButton::Left) => {
            if matches!(app.modal, ActiveModal::Equalizer { .. }) {
                if let Some((slider_rect, band)) = modal_rects
                    .eq_sliders
                    .iter()
                    .find(|(rect, _)| contains(*rect, x, y))
                    .copied()
                {
                    let db = eq_db_from_pointer(slider_rect, y);
                    apply_eq_slider_value(app, band, db, false);
                }
            }
        }
        MouseEventKind::Up(MouseButton::Left) => {
            if matches!(app.modal, ActiveModal::Equalizer { .. }) {
                app.flush_config();
            }
        }
        MouseEventKind::Down(MouseButton::Left) => {
            if contains(modal_rects.close_btn, x, y)
                || (modal_rects.popup.width > 0 && !contains(modal_rects.popup, x, y))
            {
                close_active_modal(app);
                return;
            }
            if matches!(app.modal, ActiveModal::Equalizer { .. }) {
                if let Some((slider_rect, band)) = modal_rects
                    .eq_sliders
                    .iter()
                    .find(|(rect, _)| contains(*rect, x, y))
                    .copied()
                {
                    let db = eq_db_from_pointer(slider_rect, y);
                    apply_eq_slider_value(app, band, db, true);
                    return;
                }
            }
            if let Some((_, action)) = modal_rects
                .buttons
                .iter()
                .find(|(rect, _)| contains(*rect, x, y))
                .copied()
            {
                handle_modal_button(app, action);
                return;
            }
            if let Some((_, tab_idx)) = modal_rects
                .tabs
                .iter()
                .find(|(rect, _)| contains(*rect, x, y))
                .copied()
            {
                handle_modal_tab(app, tab_idx);
                return;
            }
            if let Some((_, subtab_idx)) = modal_rects
                .subtabs
                .iter()
                .find(|(rect, _)| contains(*rect, x, y))
                .copied()
            {
                handle_modal_subtab(app, subtab_idx);
                return;
            }
            if let Some((_, row_idx)) = modal_rects
                .rows
                .iter()
                .find(|(rect, _)| contains(*rect, x, y))
                .copied()
            {
                handle_modal_row_click(app, row_idx, false);
            }
        }
        MouseEventKind::Down(MouseButton::Right) => {
            if let Some((_, row_idx)) = modal_rects
                .rows
                .iter()
                .find(|(rect, _)| contains(*rect, x, y))
                .copied()
            {
                handle_modal_row_click(app, row_idx, true);
            }
        }
        _ => {}
    }
}

fn handle_modal_scroll(
    app: &mut App,
    modal_rects: &crate::app::ModalMouseRects,
    delta: isize,
    x: u16,
    y: u16,
) {
    let theme_count = app.themes.len();
    let writable_count = if matches!(app.modal, ActiveModal::AddToPlaylist(_)) {
        app.playlist_add_target_count_for_selected()
    } else {
        0
    };
    let local_count = app.config.effective_local_music_dirs().len();
    let server_count = app.server_profiles.len();
    let connect_count = app.connect_paired_devices.len();
    let stats_count = stats_row_count(app);
    let browser_count = server_browser_row_count(app);
    let hovered_eq_band = modal_rects
        .eq_sliders
        .iter()
        .find(|(rect, _)| contains(*rect, x, y))
        .map(|(_, band)| *band);

    let mut eq_scroll_band: Option<usize> = None;
    let settings_count = visible_settings_count(app);
    match &mut app.modal {
        ActiveModal::ThemePicker(sel, _) if theme_count > 0 => {
            let next = ((*sel as isize + delta).rem_euclid(theme_count as isize)) as usize;
            *sel = next;
            app.apply_theme_by_index(next);
        }
        ActiveModal::Settings(sel) if settings_count > 0 => {
            let n = settings_count as isize;
            *sel = ((*sel as isize + delta).rem_euclid(n)) as usize;
        }
        ActiveModal::AddToPlaylist(sel) if writable_count > 0 => {
            *sel = ((*sel as isize + delta).rem_euclid(writable_count as isize)) as usize;
        }
        ActiveModal::LocalMusicManager(sel) if local_count > 0 => {
            *sel = ((*sel as isize + delta).rem_euclid(local_count as isize)) as usize;
        }
        ActiveModal::ServerManager(sel) if server_count > 0 => {
            *sel = ((*sel as isize + delta).rem_euclid(server_count as isize)) as usize;
        }
        ActiveModal::ConnectManager(sel) if connect_count > 0 => {
            *sel = ((*sel as isize + delta).rem_euclid(connect_count as isize)) as usize;
        }
        ActiveModal::ListeningStats(st) if stats_count > 0 => {
            st.selected =
                ((st.selected as isize + delta).rem_euclid(stats_count as isize)) as usize;
        }
        ActiveModal::ServerBrowser(st) if browser_count > 0 => {
            st.selected =
                ((st.selected as isize + delta).rem_euclid(browser_count as isize)) as usize;
        }
        ActiveModal::Equalizer { selected_band } => {
            if let Some(band) = hovered_eq_band {
                *selected_band = band;
            }
            eq_scroll_band = Some(*selected_band);
        }
        _ => {}
    }
    if let Some(band) = eq_scroll_band {
        app.adjust_eq_band(band, if delta < 0 { EQ_STEP_DB } else { -EQ_STEP_DB });
    }
}

fn close_active_modal(app: &mut App) {
    app.last_modal_row_click = None;
    match app.modal.clone() {
        ActiveModal::ThemePicker(_, orig) => {
            if let Some(idx) = app.themes.iter().position(|t| t.name == orig) {
                app.apply_theme_by_index(idx);
            }
            app.modal = ActiveModal::None;
        }
        ActiveModal::Equalizer { .. } => app.close_equalizer_modal(),
        ActiveModal::AudioPipeline => {
            app.modal = if app.audio_pipeline_opened_from_settings {
                ActiveModal::Settings(settings_row_index(app, SettingsRow::AudioPipeline))
            } else {
                ActiveModal::None
            };
            app.audio_pipeline_opened_from_settings = false;
        }
        ActiveModal::LocalMusicManager(_) => {
            app.modal = ActiveModal::Settings(settings_row_index(app, SettingsRow::LocalMusic));
        }
        ActiveModal::ServerManager(_) => {
            app.modal = ActiveModal::Settings(settings_row_index(app, SettingsRow::Servers));
        }
        ActiveModal::ExtensionManager(_) => {
            app.modal = ActiveModal::Settings(settings_row_index(app, SettingsRow::Extensions));
        }
        ActiveModal::AddServer(_) => {
            app.modal = ActiveModal::ServerManager(0);
        }
        ActiveModal::LastFmConfig(_) => {
            app.modal = ActiveModal::Settings(settings_row_index(app, SettingsRow::LastFm));
        }
        ActiveModal::ListenBrainzConfig(_) => {
            app.modal = ActiveModal::Settings(settings_row_index(app, SettingsRow::ListenBrainz));
        }
        ActiveModal::ConnectManager(_) => {
            app.modal = ActiveModal::Settings(settings_row_index(app, SettingsRow::Connect));
        }
        ActiveModal::ProviderAccounts(_) => {
            app.modal =
                ActiveModal::Settings(settings_row_index(app, SettingsRow::ProviderAccounts));
        }
        ActiveModal::TextInput { target, .. } => {
            app.modal = match target {
                TextInputTarget::LocalMusicDir => ActiveModal::LocalMusicManager(0),
                TextInputTarget::DownloadsDir => {
                    ActiveModal::Settings(settings_row_index(app, SettingsRow::DownloadsDir))
                }
                TextInputTarget::ConnectDeviceName => {
                    ActiveModal::Settings(settings_row_index(app, SettingsRow::ConnectName))
                }
                TextInputTarget::DeezerArl | TextInputTarget::QobuzToken => {
                    ActiveModal::ProviderAccounts(0)
                }
            };
        }
        ActiveModal::None => {}
        _ => {
            app.modal = ActiveModal::None;
        }
    }
}

fn handle_modal_button(app: &mut App, action: ModalButtonAction) {
    match action {
        ModalButtonAction::ImageOkay => {
            app.modal = ActiveModal::None;
        }
        ModalButtonAction::ImageDontShow => {
            app.config.suppress_image_warning = true;
            app.save_config_async();
            app.modal = ActiveModal::None;
        }
        ModalButtonAction::ImageExit => {
            app.should_quit = true;
        }
        ModalButtonAction::LocalToggle => app.toggle_local_music_enabled(),
        ModalButtonAction::LocalAdd => {
            let s = sonata_runtime::i18n::strings(app.config.language);
            app.modal = ActiveModal::TextInput {
                title: s.folders.to_string(),
                prompt: s.local_folder_prompt.to_string(),
                buf: String::new(),
                target: TextInputTarget::LocalMusicDir,
            };
        }
        ModalButtonAction::LocalScan => app.scan_local_music(),
        ModalButtonAction::LocalRemove => {
            let count = app.config.effective_local_music_dirs().len();
            if count > 0 {
                let idx = match app.modal {
                    ActiveModal::LocalMusicManager(sel) => sel.min(count - 1),
                    _ => 0,
                };
                app.remove_local_music_dir(idx);
                let next_len = app.config.effective_local_music_dirs().len();
                app.modal = ActiveModal::LocalMusicManager(if next_len == 0 {
                    0
                } else {
                    idx.min(next_len - 1)
                });
            }
        }
        ModalButtonAction::ServerAdd => {
            app.modal = ActiveModal::AddServer(crate::app::ServerFormState::default());
        }
        ModalButtonAction::ServerEdit => {
            let count = app.server_profiles.len();
            if count > 0 {
                let idx = match app.modal {
                    ActiveModal::ServerManager(sel) => sel.min(count - 1),
                    _ => 0,
                };
                let form = crate::app::ServerFormState::from_profile(&app.server_profiles[idx]);
                app.modal = ActiveModal::AddServer(form);
            }
        }
        ModalButtonAction::ServerTest => {
            let count = app.server_profiles.len();
            if count > 0 {
                let idx = match app.modal {
                    ActiveModal::ServerManager(sel) => sel.min(count - 1),
                    _ => 0,
                };
                let id = app.server_profiles[idx].id.clone();
                app.probe_server_health(&id);
            }
        }
        ModalButtonAction::ServerSpeedTest => {
            let count = app.server_profiles.len();
            if count > 0 {
                let idx = match app.modal {
                    ActiveModal::ServerManager(sel) => sel.min(count - 1),
                    _ => 0,
                };
                let id = app.server_profiles[idx].id.clone();
                app.run_server_speed_test(&id);
            }
        }
        ModalButtonAction::ServerBrowse => {
            let count = app.server_profiles.len();
            if count > 0 {
                let idx = match app.modal {
                    ActiveModal::ServerManager(sel) => sel.min(count - 1),
                    _ => 0,
                };
                let profile = app.server_profiles[idx].clone();
                app.open_server_browser(profile);
            }
        }
        ModalButtonAction::ServerDelete => {
            let count = app.server_profiles.len();
            if count > 0 {
                let idx = match app.modal {
                    ActiveModal::ServerManager(sel) => sel.min(count - 1),
                    _ => 0,
                };
                let id = app.server_profiles[idx].id.clone();
                app.remove_server_profile(&id);
                let next_len = app.server_profiles.len();
                app.modal = ActiveModal::ServerManager(if next_len == 0 {
                    0
                } else {
                    idx.min(next_len - 1)
                });
            }
        }
        ModalButtonAction::FormSubmit => match app.modal.clone() {
            ActiveModal::AddServer(form) => {
                app.modal = ActiveModal::ServerManager(0);
                app.save_server_form(&form);
            }
            ActiveModal::LastFmConfig(form) => {
                app.modal = ActiveModal::Settings(settings_row_index(app, SettingsRow::LastFm));
                app.save_lastfm_form(&form);
            }
            ActiveModal::ListenBrainzConfig(form) => {
                app.modal =
                    ActiveModal::Settings(settings_row_index(app, SettingsRow::ListenBrainz));
                app.save_listenbrainz_form(&form);
            }
            _ => {}
        },
        ModalButtonAction::FormFocusField(idx) => match &mut app.modal {
            ActiveModal::AddServer(form) => {
                let fields: &[ServerFormField] = if form.kind == ServerKind::Smb {
                    &[
                        ServerFormField::Kind,
                        ServerFormField::Name,
                        ServerFormField::BaseUrl,
                        ServerFormField::Share,
                        ServerFormField::Domain,
                        ServerFormField::MountPath,
                        ServerFormField::Username,
                        ServerFormField::Password,
                    ]
                } else {
                    &[
                        ServerFormField::Kind,
                        ServerFormField::Name,
                        ServerFormField::BaseUrl,
                        ServerFormField::AllowLanHttp,
                        ServerFormField::Username,
                        ServerFormField::Password,
                        ServerFormField::Token,
                    ]
                };
                if let Some(&field) = fields.get(idx) {
                    form.focused = field;
                    match field {
                        ServerFormField::Kind => {
                            form.kind = next_server_kind(form.kind);
                        }
                        ServerFormField::AllowLanHttp => {
                            form.allow_insecure_lan_http = !form.allow_insecure_lan_http;
                        }
                        _ => {}
                    }
                }
            }
            ActiveModal::LastFmConfig(form) => {
                let fields = [
                    LastFmField::Enabled,
                    LastFmField::Username,
                    LastFmField::ApiKey,
                    LastFmField::ApiSecret,
                    LastFmField::SessionKey,
                ];
                if let Some(&field) = fields.get(idx) {
                    form.focused = field;
                    if field == LastFmField::Enabled {
                        form.enabled = !form.enabled;
                    }
                }
            }
            ActiveModal::ListenBrainzConfig(form) => {
                let fields = [
                    ListenBrainzField::Enabled,
                    ListenBrainzField::Username,
                    ListenBrainzField::Token,
                ];
                if let Some(&field) = fields.get(idx) {
                    form.focused = field;
                    if field == ListenBrainzField::Enabled {
                        form.enabled = !form.enabled;
                    }
                }
            }
            _ => {}
        },
        ModalButtonAction::EqToggle => app.toggle_equalizer(),
        ModalButtonAction::EqNextPreset => app.cycle_eq_preset(true),
        ModalButtonAction::EqReset => app.reset_eq_flat(),
        ModalButtonAction::EqSave => app.open_eq_save_prompt(),
        ModalButtonAction::EqDeletePreset => {
            app.delete_selected_custom_eq_preset();
        }
        ModalButtonAction::EqSelectCustomPreset(idx) => app.select_custom_eq_preset(idx),
        ModalButtonAction::EqAutoToggle => app.toggle_device_auto_eq(),
        ModalButtonAction::EqCycleBind => app.cycle_active_device_eq_binding(true),
        ModalButtonAction::EqNormCycle => app.step_normalization_mode(true),
        ModalButtonAction::PipelineBitPerfect => app.toggle_bit_perfect_mode(),
        ModalButtonAction::PipelineRefresh => app.refresh_audio_devices(),
        ModalButtonAction::PipelineDevice => {
            app.audio_pipeline_opened_from_settings = false;
            app.modal = ActiveModal::Settings(settings_row_index(app, SettingsRow::AudioDevice));
        }
        ModalButtonAction::PipelineEq => {
            app.audio_pipeline_opened_from_settings = false;
            app.open_equalizer_modal();
        }
        ModalButtonAction::StatsRefresh => app.refresh_listening_stats(app.stats_window),
        ModalButtonAction::ConnectToggle => app.toggle_connect(),
        ModalButtonAction::ConnectRegenPin => app.regenerate_connect_pin(),
        ModalButtonAction::ConnectRename => {
            let s = sonata_runtime::i18n::strings(app.config.language);
            let buf = app.config.effective_connect_device_name().to_string();
            app.modal = ActiveModal::TextInput {
                title: s.connect_device_name.to_string(),
                prompt: s.connect_name_prompt.to_string(),
                buf,
                target: TextInputTarget::ConnectDeviceName,
            };
        }
        ModalButtonAction::ConnectUnpair => {
            let count = app.connect_paired_devices.len();
            if count > 0 {
                let idx = match app.modal {
                    ActiveModal::ConnectManager(sel) => sel.min(count - 1),
                    _ => 0,
                };
                let dev_id = app.connect_paired_devices[idx].device_id.clone();
                app.unpair_connect_device(&dev_id);
                let next_len = app.connect_paired_devices.len();
                app.modal = ActiveModal::ConnectManager(if next_len == 0 {
                    0
                } else {
                    idx.min(next_len - 1)
                });
            }
        }
        ModalButtonAction::ConnectPairApprove => app.approve_connect_pair(),
        ModalButtonAction::ConnectPairReject => app.reject_connect_pair(),
    }
}

fn handle_modal_tab(app: &mut App, tab_idx: usize) {
    if matches!(app.modal, ActiveModal::Settings(_)) {
        if tab_idx < SETTINGS_TAB_COUNT {
            app.settings_tab = tab_idx;
            app.modal = ActiveModal::Settings(0);
        }
        return;
    }
    match &mut app.modal {
        ActiveModal::ListeningStats(st) => {
            let win = match tab_idx {
                0 => StatsWindow::Week,
                1 => StatsWindow::Month,
                2 => StatsWindow::Year,
                3 => StatsWindow::AllTime,
                _ => return,
            };
            st.selected = 0;
            app.refresh_listening_stats(win);
        }
        ActiveModal::ServerBrowser(st) => {
            let tab = match tab_idx {
                0 => ServerBrowserTab::Tracks,
                1 => ServerBrowserTab::Playlists,
                2 => ServerBrowserTab::Albums,
                3 => ServerBrowserTab::Artists,
                4 => ServerBrowserTab::Libraries,
                _ => return,
            };
            st.tab = tab;
            st.selected = 0;
        }
        _ => {}
    }
}

fn handle_modal_subtab(app: &mut App, subtab_idx: usize) {
    if let ActiveModal::ListeningStats(ref mut st) = app.modal {
        st.tab = subtab_idx.min(2);
        st.selected = 0;
    }
}

fn handle_modal_row_click(app: &mut App, row_idx: usize, right_click: bool) {
    let now = Instant::now();
    let is_double = !right_click
        && app.last_modal_row_click.is_some_and(|(t, prev)| {
            prev == row_idx && now.duration_since(t) <= DOUBLE_CLICK_WINDOW
        });

    if matches!(app.modal, ActiveModal::Settings(_)) {
        if let Some(row) = settings_row_at(app, row_idx) {
            if let ActiveModal::Settings(ref mut sel) = app.modal {
                *sel = row_idx;
            }
            app.last_modal_row_click = Some((now, row_idx));
            if right_click {
                super::settings::step_settings_row_left(app, row);
            } else {
                super::settings::activate_settings_row(app, row);
            }
        }
        return;
    }

    if matches!(app.modal, ActiveModal::ThemePicker(_, _)) && !right_click {
        if row_idx < app.themes.len() {
            if let ActiveModal::ThemePicker(ref mut sel, _) = app.modal {
                *sel = row_idx;
            }
            app.apply_theme_by_index(row_idx);
            if is_double {
                app.last_modal_row_click = None;
                app.config.theme = app.theme.name.clone();
                app.save_config_async();
                app.modal = ActiveModal::None;
            } else {
                app.last_modal_row_click = Some((now, row_idx));
            }
        }
        return;
    }

    if matches!(app.modal, ActiveModal::AddToPlaylist(_)) && !right_click {
        if row_idx < app.playlist_add_target_count_for_selected() {
            if let ActiveModal::AddToPlaylist(ref mut sel) = app.modal {
                *sel = row_idx;
            }
            app.last_modal_row_click = None;
            app.modal = ActiveModal::None;
            app.confirm_add_to_playlist(row_idx);
        }
        return;
    }

    if matches!(app.modal, ActiveModal::LocalMusicManager(_)) && !right_click {
        if row_idx < app.config.effective_local_music_dirs().len() {
            if let ActiveModal::LocalMusicManager(ref mut sel) = app.modal {
                *sel = row_idx;
            }
            if is_double {
                app.last_modal_row_click = None;
                app.toggle_local_music_enabled();
            } else {
                app.last_modal_row_click = Some((now, row_idx));
            }
        }
        return;
    }

    if matches!(app.modal, ActiveModal::ServerManager(_)) && !right_click {
        if row_idx < app.server_profiles.len() {
            if let ActiveModal::ServerManager(ref mut sel) = app.modal {
                *sel = row_idx;
            }
            if is_double {
                app.last_modal_row_click = None;
                let id = app.server_profiles[row_idx].id.clone();
                app.toggle_server_enabled(&id);
            } else {
                app.last_modal_row_click = Some((now, row_idx));
            }
        }
        return;
    }

    if matches!(app.modal, ActiveModal::ConnectManager(_)) && !right_click {
        if row_idx < app.connect_paired_devices.len() {
            if let ActiveModal::ConnectManager(ref mut sel) = app.modal {
                *sel = row_idx;
            }
            app.last_modal_row_click = Some((now, row_idx));
        }
        return;
    }

    if matches!(app.modal, ActiveModal::ServerBrowser(_)) && !right_click {
        let count = server_browser_row_count(app);
        if row_idx < count {
            if let ActiveModal::ServerBrowser(ref mut st_mut) = app.modal {
                st_mut.selected = row_idx;
            }
            if is_double {
                app.last_modal_row_click = None;
                app.activate_server_browser_item();
            } else {
                app.last_modal_row_click = Some((now, row_idx));
            }
        }
        return;
    }

    if matches!(app.modal, ActiveModal::ListeningStats(_)) && !right_click {
        let count = stats_row_count(app);
        if row_idx < count {
            let tab = if let ActiveModal::ListeningStats(ref mut st) = app.modal {
                st.selected = row_idx;
                st.tab
            } else {
                return;
            };
            if is_double && tab == 0 {
                app.last_modal_row_click = None;
                play_listening_stat_row(app, row_idx);
            } else {
                app.last_modal_row_click = Some((now, row_idx));
            }
        }
    }
}

fn play_listening_stat_row(app: &mut App, row_idx: usize) {
    let Some(stat) = app.stats_summary.top_tracks.get(row_idx) else {
        return;
    };
    let source = match stat.source_tag.trim().to_ascii_uppercase().as_str() {
        "SPF" => sonata_core::providers::ProviderSource::Spotify,
        "DZR" => sonata_core::providers::ProviderSource::Deezer,
        "TDL" => sonata_core::providers::ProviderSource::Tidal,
        "QBZ" => sonata_core::providers::ProviderSource::Qobuz,
        "EXT" => sonata_core::providers::ProviderSource::Extension,
        _ => sonata_core::providers::ProviderSource::YouTubeMusic,
    };
    let tr = sonata_core::providers::Track {
        id: stat.track_id.clone(),
        title: stat.title.clone(),
        artist: stat.artist.clone(),
        album: stat.album.clone(),
        duration_secs: None,
        thumbnail_url: None,
        source,
        audio_badge: (!stat.source_tag.is_empty()).then(|| stat.source_tag.clone()),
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
        app.enqueue_session_cmd(sonata_runtime::player::SessionCommand::PlayQueue {
            tracks: vec![tr],
            start_index: 0,
            push_history: false,
        });
    } else {
        let s = sonata_runtime::i18n::strings(app.config.language);
        app.status_line = s.personal_only_streaming_disabled.to_string();
    }
}

fn eq_db_from_pointer(slider_rect: Rect, y: u16) -> f32 {
    let meter_h = slider_rect.height.max(1) as usize;
    let mid_row = meter_h / 2;
    let rel_row = y.saturating_sub(slider_rect.y) as usize;
    let raw_db = if rel_row == mid_row {
        0.0
    } else if rel_row < mid_row {
        let above_rows = mid_row.max(1) as f32;
        ((mid_row - rel_row) as f32 / above_rows) * EQ_MAX_DB
    } else {
        let below_rows = meter_h.saturating_sub(mid_row + 1).max(1) as f32;
        -((rel_row - mid_row) as f32 / below_rows) * (-EQ_MIN_DB)
    };
    let quantized = (raw_db / EQ_STEP_DB).round() * EQ_STEP_DB;
    quantized.clamp(EQ_MIN_DB, EQ_MAX_DB)
}

fn apply_eq_slider_value(app: &mut App, band: usize, db: f32, save_now: bool) {
    if band >= sonata_runtime::config::EQ_BAND_COUNT {
        return;
    }
    if let ActiveModal::Equalizer {
        ref mut selected_band,
    } = app.modal
    {
        *selected_band = band;
    }
    let mut bands = sanitize_eq_bands(app.config.eq_bands_db);
    bands[band] = db.clamp(EQ_MIN_DB, EQ_MAX_DB);
    app.active_eq_preset = None;
    app.set_equalizer(app.config.eq_enabled, bands, save_now);
}

fn next_server_kind(kind: ServerKind) -> ServerKind {
    match kind {
        ServerKind::Jellyfin => ServerKind::Subsonic,
        ServerKind::Subsonic => ServerKind::Smb,
        ServerKind::Smb => ServerKind::WebDav,
        ServerKind::WebDav => ServerKind::Jellyfin,
    }
}

fn stats_row_count(app: &App) -> usize {
    match app.modal {
        ActiveModal::ListeningStats(st) => match st.tab {
            1 => app.stats_summary.top_artists.len(),
            2 => app.stats_summary.top_albums.len(),
            _ => app.stats_summary.top_tracks.len(),
        },
        _ => 0,
    }
}

fn server_browser_row_count(app: &App) -> usize {
    match &app.modal {
        ActiveModal::ServerBrowser(st) => match st.tab {
            ServerBrowserTab::Tracks => app.server_tracks.len(),
            ServerBrowserTab::Playlists => app.server_playlists.len(),
            ServerBrowserTab::Albums => app.server_albums.len(),
            ServerBrowserTab::Artists => app.server_artists.len(),
            ServerBrowserTab::Libraries => app.server_libraries.len(),
        },
        _ => 0,
    }
}

fn handle_workspace_mouse(
    app: &mut App,
    rects: &crate::app::UiRects,
    kind: MouseEventKind,
    x: u16,
    y: u16,
) {
    match kind {
        MouseEventKind::ScrollUp => {
            if contains(rects.tracks_rows, x, y) {
                app.focus = FocusPane::Tracks;
                move_cursor(app, -1);
            } else if contains(rects.sidebar_inner, x, y) {
                app.focus = FocusPane::Sidebar;
                move_cursor(app, -1);
            } else if contains(rects.lyrics_box, x, y) {
                app.manual_scroll_lyrics(-2.0);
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
            } else if contains(rects.lyrics_box, x, y) {
                app.manual_scroll_lyrics(2.0);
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
            if contains(rects.ctrl_lyrics_offset_minus, x, y) {
                app.step_lyrics_offset(-sonata_core::cache::LYRIC_OFFSET_STEP_MS);
                return;
            }
            if contains(rects.ctrl_lyrics_offset_plus, x, y) {
                app.step_lyrics_offset(sonata_core::cache::LYRIC_OFFSET_STEP_MS);
                return;
            }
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
            if let Some((_, source)) = rects
                .sidebar_source_tabs
                .iter()
                .find(|(rect, _)| contains(*rect, x, y))
                .copied()
            {
                app.focus = FocusPane::Sidebar;
                app.select_library_source(source);
            } else if let Some((_, ts)) = rects
                .lyrics_rows
                .iter()
                .find(|(rect, _)| contains(*rect, x, y))
                .copied()
            {
                app.seek_to(ts);
            } else if contains(rects.album_art_box, x, y) {
                let now = Instant::now();
                let is_double = app
                    .last_art_click
                    .is_some_and(|t| now.duration_since(t) <= DOUBLE_CLICK_WINDOW);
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
            } else if contains(rects.ctrl_shuffle, x, y) {
                app.toggle_shuffle();
            } else if contains(rects.ctrl_repeat, x, y) {
                app.cycle_repeat();
            } else if contains(rects.ctrl_like, x, y) {
                app.toggle_like_selected();
            } else if contains(rects.ctrl_mute, x, y) {
                app.toggle_mute();
            } else if contains(rects.btn_settings, x, y) {
                app.modal = ActiveModal::Settings(0);
            } else if contains(rects.btn_help, x, y) {
                app.modal = ActiveModal::Help;
            } else if contains(rects.btn_eq, x, y) {
                app.open_equalizer_modal();
            } else if contains(rects.btn_stats, x, y) {
                app.refresh_listening_stats(app.stats_window);
                app.modal = ActiveModal::ListeningStats(StatsModalState {
                    tab: 0,
                    selected: 0,
                });
            } else if contains(rects.btn_mini, x, y) {
                app.toggle_mini_mode();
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
                        prev == idx && now.duration_since(t) <= DOUBLE_CLICK_WINDOW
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
