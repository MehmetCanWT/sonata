//! Modal dialogs and popups for the Sonata terminal UI.
//!
//! 1. **Settings Modal (`render_settings`)**: Displays aligned, non-truncated preference rows with keyboard/mouse selectors and a compact footer hint.
//! 2. **Audio Equalizer & Pipeline (`render_equalizer`, `render_audio_pipeline`)**: Renders the 5-band parametric equalizer and the 4-stage "Stats for Nerds" audio signal-path inspector.
//! 3. **Library & Theme Modals**: Renders theme picker, Spotify playlist import, playlist creation/addition, image protocol warning, and keybindings help.

use crate::app::{
    format_tui_health_badge_for, format_tui_speed_badge_for, ActiveModal, App, LastFmField,
    LastFmFormState, ListenBrainzField, ListenBrainzFormState, SelectedEqPreset,
    ServerBrowserState, ServerBrowserTab, ServerFormField, ServerFormState, StatsModalState,
    TuiPlaylistAddTarget,
};
use crate::theme_tui::to_ratatui_color;
use ratatui::layout::{Alignment, Constraint, Direction, Layout, Rect};
use ratatui::style::{Color, Modifier, Style};
use ratatui::text::{Line, Span};
use ratatui::widgets::{
    Block, BorderType, Borders, Clear, List, ListItem, ListState, Paragraph, Wrap,
};
use ratatui::Frame;
use sonata_core::providers::servers::ServerKind;
use sonata_core::stats::StatsWindow;
use sonata_core::updater::CURRENT_VERSION;
use sonata_runtime::config::{
    eq_bands_are_flat, eq_headroom_trim_db, sanitize_audio_device, sanitize_crossfade_secs,
    sanitize_eq_bands, AppConfig, NormalizationMode, EQ_BAND_COUNT, EQ_BAND_LABELS, EQ_MAX_DB,
};
use sonata_runtime::hyprland;
use sonata_runtime::player::mpv::is_effective_eq_active;

pub fn render(frame: &mut Frame<'_>, area: Rect, app: &App) {
    match &app.modal {
        ActiveModal::None => {}
        ActiveModal::ImageWarning(selected) => render_image_warning(frame, area, app, *selected),
        ActiveModal::ThemePicker(selected, _) => render_theme_picker(frame, area, app, *selected),
        ActiveModal::SpotifyImport(input) => render_spotify_import(frame, area, app, input),
        ActiveModal::ImportPlaylist { buf } => render_import_playlist(frame, area, app, buf),
        ActiveModal::AddToPlaylist(selected) => render_add_to_playlist(frame, area, app, *selected),
        ActiveModal::CreatePlaylist { buf, personal } => {
            render_create_playlist(frame, area, app, buf, *personal)
        }
        ActiveModal::RenamePersonalPlaylist { buf, .. } => {
            render_rename_personal_playlist(frame, area, app, buf)
        }
        ActiveModal::Settings(selected) => render_settings(frame, area, app, *selected),
        ActiveModal::TextInput {
            title, prompt, buf, ..
        } => render_text_input(frame, area, app, title, prompt, buf),
        ActiveModal::LocalMusicManager(selected) => {
            render_local_music_manager(frame, area, app, *selected)
        }
        ActiveModal::ServerManager(selected) => render_server_manager(frame, area, app, *selected),
        ActiveModal::AddServer(form) => render_add_server(frame, area, app, form),
        ActiveModal::ServerBrowser(st) => render_server_browser(frame, area, app, st),
        ActiveModal::ListeningStats(st) => render_listening_stats(frame, area, app, st),
        ActiveModal::LastFmConfig(form) => render_lastfm_form(frame, area, app, form),
        ActiveModal::ListenBrainzConfig(form) => render_listenbrainz_form(frame, area, app, form),
        ActiveModal::ConnectManager(selected) => {
            render_connect_manager(frame, area, app, *selected)
        }
        ActiveModal::Equalizer { selected_band } => {
            render_equalizer(frame, area, app, *selected_band)
        }
        ActiveModal::AudioPipeline => render_audio_pipeline(frame, area, app),
        ActiveModal::Help => render_help(frame, area, app),
    }

    if let Some(ref pending) = app.connect_pending_pair {
        if matches!(
            app.modal,
            ActiveModal::None | ActiveModal::ConnectManager(_)
        ) {
            render_connect_pair_prompt(frame, area, app, pending);
        }
    }
}

pub fn sized_popup(min_w: u16, max_w: u16, target_h: u16, area: Rect) -> Rect {
    let avail_w = area.width.saturating_sub(2).max(1);
    let clamped_max = max_w.min(avail_w).max(1);
    let clamped_min = min_w.min(clamped_max);
    let width = area.width.saturating_sub(4).clamp(clamped_min, clamped_max);
    let height = target_h.min(area.height).max(1.min(area.height));
    Rect {
        x: area.x + area.width.saturating_sub(width) / 2,
        y: area.y + area.height.saturating_sub(height) / 2,
        width,
        height,
    }
}

pub const SETTINGS_ROW_LOCAL_MUSIC: usize = 3;
pub const SETTINGS_ROW_SERVERS: usize = 4;
pub const SETTINGS_ROW_AUTOMIX: usize = 12;
pub const SETTINGS_ROW_AUTOMIX_MODELS: usize = 13;
pub const SETTINGS_ROW_NORMALIZATION: usize = 15;
pub const SETTINGS_ROW_EQUALIZER: usize = 16;
pub const SETTINGS_ROW_AUDIO_DEVICE: usize = 17;
pub const SETTINGS_ROW_AUDIO_EXCLUSIVE: usize = 18;
pub const SETTINGS_ROW_AUDIO_PIPELINE: usize = 19;
pub const SETTINGS_ROW_DOWNLOADS_DIR: usize = 29;
pub const SETTINGS_ROW_LASTFM: usize = 32;
pub const SETTINGS_ROW_LISTENBRAINZ: usize = 33;
pub const SETTINGS_ROW_CONNECT: usize = 35;
pub const SETTINGS_ROW_CONNECT_NAME: usize = 36;
pub const SETTINGS_ROW_COUNT: usize = 39;

#[cfg_attr(not(test), allow(dead_code))]
pub fn settings_popup_rect(area: Rect, row_count: usize) -> Rect {
    let target_h = (row_count as u16 + 5).min(area.height);
    sized_popup(40, 84, target_h, area)
}

pub fn settings_label_width(row_width: u16) -> u16 {
    32.min(row_width.saturating_sub(16))
}

fn render_image_warning(frame: &mut Frame<'_>, area: Rect, app: &App, selected: usize) {
    let s = sonata_runtime::i18n::strings(app.config.language);
    let popup = sized_popup(42, 74, 13, area);
    frame.render_widget(Clear, popup);

    let block = Block::default()
        .title(s.tui_image_notice_title)
        .title_alignment(Alignment::Center)
        .borders(Borders::ALL)
        .border_type(BorderType::Rounded)
        .border_style(Style::default().fg(app.theme.warning))
        .style(Style::default().bg(app.theme.surface).fg(app.theme.fg));
    let inner = block.inner(popup);
    frame.render_widget(block, popup);

    if inner.height < 3 || inner.width < 10 {
        return;
    }

    let chunks = Layout::default()
        .direction(Direction::Vertical)
        .constraints([Constraint::Min(2), Constraint::Length(2)])
        .split(inner);

    let body = Paragraph::new(s.tui_image_notice_body)
        .wrap(Wrap { trim: true })
        .alignment(Alignment::Center)
        .style(Style::default().fg(app.theme.fg));
    frame.render_widget(body, chunks[0]);

    let labels = if inner.width >= 56 {
        [s.tui_btn_okay, s.tui_btn_dont_show, s.tui_btn_exit]
    } else {
        [s.tui_btn_okay, s.tui_btn_hide, s.tui_btn_quit]
    };
    let spans: Vec<Span> = labels
        .iter()
        .enumerate()
        .flat_map(|(i, label)| {
            let style = if i == selected {
                Style::default()
                    .bg(app.theme.accent)
                    .fg(match app.theme.bg {
                        Color::Reset => Color::Black,
                        c => c,
                    })
                    .add_modifier(Modifier::BOLD)
            } else {
                Style::default().bg(app.theme.highlight_bg).fg(app.theme.fg)
            };
            vec![Span::styled(*label, style), Span::raw("  ")]
        })
        .collect();

    let btns = Paragraph::new(Line::from(spans))
        .alignment(Alignment::Center)
        .wrap(Wrap { trim: true });
    frame.render_widget(btns, chunks[1]);
}

fn render_theme_picker(frame: &mut Frame<'_>, area: Rect, app: &App, selected: usize) {
    let s = sonata_runtime::i18n::strings(app.config.language);
    let target_h = (app.themes.len() as u16 + 4).clamp(8, 18);
    let popup = sized_popup(36, 72, target_h, area);
    frame.render_widget(Clear, popup);

    let items: Vec<ListItem> = app
        .themes
        .iter()
        .map(|t| {
            let display =
                sonata_runtime::i18n::display_theme_name(app.config.language, &t.name).into_owned();
            ListItem::new(Line::from(vec![
                Span::styled(" ■ ", Style::default().fg(to_ratatui_color(t.accent))),
                Span::styled(display, Style::default().fg(app.theme.fg)),
            ]))
        })
        .collect();

    let title = if popup.width >= 52 {
        format!(
            " {} ({}: {}) ",
            s.themes_label,
            s.custom_label.to_lowercase(),
            AppConfig::themes_dir().display()
        )
    } else {
        s.tui_themes_title.to_string()
    };
    let list = List::new(items)
        .block(
            Block::default()
                .title(title)
                .title_alignment(Alignment::Center)
                .borders(Borders::ALL)
                .border_type(BorderType::Rounded)
                .border_style(Style::default().fg(app.theme.accent))
                .style(Style::default().bg(app.theme.surface).fg(app.theme.fg)),
        )
        .highlight_style(
            Style::default()
                .bg(app.theme.highlight_bg)
                .fg(app.theme.highlight_fg)
                .add_modifier(Modifier::BOLD),
        );

    let mut state = ListState::default();
    state.select(Some(selected));
    frame.render_stateful_widget(list, popup, &mut state);
}

fn render_spotify_import(frame: &mut Frame<'_>, area: Rect, app: &App, input: &str) {
    let s = sonata_runtime::i18n::strings(app.config.language);
    let popup = sized_popup(40, 68, 8, area);
    frame.render_widget(Clear, popup);

    let text = format!(
        "{}\n\n> {input}▏\n\nEnter: {}   Esc: {}",
        s.tui_spotify_import_prompt, s.create, s.cancel
    );
    let p = Paragraph::new(text).wrap(Wrap { trim: false }).block(
        Block::default()
            .title(s.tui_import_spotify_title)
            .title_alignment(Alignment::Center)
            .borders(Borders::ALL)
            .border_type(BorderType::Rounded)
            .border_style(Style::default().fg(app.theme.success))
            .style(Style::default().bg(app.theme.surface).fg(app.theme.fg)),
    );
    frame.render_widget(p, popup);
}

fn render_import_playlist(frame: &mut Frame<'_>, area: Rect, app: &App, input: &str) {
    let s = sonata_runtime::i18n::strings(app.config.language);
    let popup = sized_popup(44, 76, 8, area);
    frame.render_widget(Clear, popup);

    let text = format!(
        "{}\n\n> {input}▏\n\n{}",
        s.tui_import_playlist_prompt, s.tui_import_playlist_hint
    );
    let p = Paragraph::new(text).wrap(Wrap { trim: false }).block(
        Block::default()
            .title(format!(" {} ", s.personal_playlists))
            .title_alignment(Alignment::Center)
            .borders(Borders::ALL)
            .border_type(BorderType::Rounded)
            .border_style(Style::default().fg(app.theme.accent))
            .style(Style::default().bg(app.theme.surface).fg(app.theme.fg)),
    );
    frame.render_widget(p, popup);
}

fn render_add_to_playlist(frame: &mut Frame<'_>, area: Rect, app: &App, selected: usize) {
    let s = sonata_runtime::i18n::strings(app.config.language);
    let targets = app.playlist_add_targets_for_selected();
    let target_h = (targets.len() as u16 + 4).clamp(8, 16);
    let popup = sized_popup(42, 68, target_h, area);
    frame.render_widget(Clear, popup);

    let items: Vec<ListItem> = targets
        .iter()
        .map(|target| match target {
            TuiPlaylistAddTarget::Personal(ppl) => ListItem::new(Line::from(vec![
                Span::styled(
                    format!(" ★ [{}] ", s.personal_tag),
                    Style::default().fg(app.theme.accent),
                ),
                Span::styled(ppl.name.clone(), Style::default().fg(app.theme.fg)),
            ])),
            TuiPlaylistAddTarget::Ytm(p) => ListItem::new(Line::from(vec![
                Span::styled(" + [YTM]      ", Style::default().fg(app.theme.muted)),
                Span::styled(p.name.clone(), Style::default().fg(app.theme.fg)),
            ])),
        })
        .collect();

    let list = List::new(items)
        .block(
            Block::default()
                .title(s.tui_add_to_playlist_title)
                .title_alignment(Alignment::Center)
                .borders(Borders::ALL)
                .border_type(BorderType::Rounded)
                .border_style(Style::default().fg(app.theme.accent))
                .style(Style::default().bg(app.theme.surface).fg(app.theme.fg)),
        )
        .highlight_style(
            Style::default()
                .bg(app.theme.highlight_bg)
                .fg(app.theme.highlight_fg)
                .add_modifier(Modifier::BOLD),
        );

    let mut state = ListState::default();
    if !targets.is_empty() {
        state.select(Some(selected.min(targets.len() - 1)));
    }
    frame.render_stateful_widget(list, popup, &mut state);
}

fn render_create_playlist(
    frame: &mut Frame<'_>,
    area: Rect,
    app: &App,
    input: &str,
    personal: bool,
) {
    let s = sonata_runtime::i18n::strings(app.config.language);
    let popup = sized_popup(42, 64, 9, area);
    frame.render_widget(Clear, popup);

    let mode_label = if personal {
        s.personal_playlists
    } else {
        s.youtube
    };
    let switch_hint = if !app.config.personal_only_mode && app.ytm.is_authenticated() {
        format!("   Tab: {}", s.switch_label)
    } else {
        String::new()
    };
    let text = format!(
        "[{}] {}:\n\n> {input}▏\n\nEnter: {}   Esc: {}{}",
        mode_label, s.new_playlist, s.create, s.cancel, switch_hint
    );
    let p = Paragraph::new(text).wrap(Wrap { trim: false }).block(
        Block::default()
            .title(s.tui_create_playlist_title)
            .title_alignment(Alignment::Center)
            .borders(Borders::ALL)
            .border_type(BorderType::Rounded)
            .border_style(Style::default().fg(app.theme.accent))
            .style(Style::default().bg(app.theme.surface).fg(app.theme.fg)),
    );
    frame.render_widget(p, popup);
}

fn render_rename_personal_playlist(frame: &mut Frame<'_>, area: Rect, app: &App, input: &str) {
    let s = sonata_runtime::i18n::strings(app.config.language);
    let popup = sized_popup(42, 64, 8, area);
    frame.render_widget(Clear, popup);

    let text = format!(
        "{}:\n\n> {input}▏\n\nEnter: {}   Esc: {}",
        s.rename, s.save, s.cancel
    );
    let p = Paragraph::new(text).wrap(Wrap { trim: false }).block(
        Block::default()
            .title(format!(" {} ", s.rename))
            .title_alignment(Alignment::Center)
            .borders(Borders::ALL)
            .border_type(BorderType::Rounded)
            .border_style(Style::default().fg(app.theme.accent))
            .style(Style::default().bg(app.theme.surface).fg(app.theme.fg)),
    );
    frame.render_widget(p, popup);
}

fn render_local_music_manager(frame: &mut Frame<'_>, area: Rect, app: &App, selected: usize) {
    let s = sonata_runtime::i18n::strings(app.config.language);
    let dirs = app.config.effective_local_music_dirs();
    let target_h = (dirs.len() as u16 + 7).clamp(10, 18).min(area.height);
    let popup = sized_popup(48, 84, target_h, area);
    frame.render_widget(Clear, popup);

    let status_tag = if !app.config.local_music_enabled {
        s.disabled.to_string()
    } else if app.local_scanning {
        s.scanning.to_string()
    } else {
        format!(
            "{} {} · {} {}",
            app.local_scan.tracks.len(),
            s.tracks_word,
            app.local_scan.albums.len(),
            s.albums_word
        )
    };
    let block = Block::default()
        .title(format!(" {} ({}) ", s.local_music, status_tag))
        .title_alignment(Alignment::Center)
        .borders(Borders::ALL)
        .border_type(BorderType::Rounded)
        .border_style(Style::default().fg(app.theme.accent))
        .style(Style::default().bg(app.theme.surface).fg(app.theme.fg));
    let inner = block.inner(popup);
    frame.render_widget(block, popup);

    if inner.height < 4 {
        return;
    }

    let chunks = Layout::default()
        .direction(Direction::Vertical)
        .constraints([Constraint::Min(2), Constraint::Length(2)])
        .split(inner);

    if dirs.is_empty() {
        let p = Paragraph::new(s.tui_local_no_folders)
            .wrap(Wrap { trim: false })
            .style(Style::default().fg(app.theme.muted));
        frame.render_widget(p, chunks[0]);
    } else {
        let sel = selected.min(dirs.len().saturating_sub(1));
        let items: Vec<ListItem> = dirs
            .iter()
            .map(|dir| ListItem::new(format!("▤ {}", dir.to_string_lossy())))
            .collect();
        let mut state = ListState::default();
        state.select(Some(sel));
        let list = List::new(items)
            .highlight_style(
                Style::default()
                    .bg(app.theme.highlight_bg)
                    .fg(app.theme.accent)
                    .add_modifier(Modifier::BOLD),
            )
            .highlight_symbol("▸ ");
        frame.render_stateful_widget(list, chunks[0], &mut state);
    }

    let hint = Paragraph::new(s.tui_local_hints)
        .style(Style::default().fg(app.theme.muted))
        .wrap(Wrap { trim: false });
    frame.render_widget(hint, chunks[1]);
}

pub(crate) enum SettingValueKind {
    Toggle(bool, &'static str, &'static str),
    Text(String),
    OpacityBar(f32, bool),
    ThemeSwatch(String),
    UpdateBadge(String, bool),
}

pub(crate) struct SettingEntry {
    pub(crate) section: Option<&'static str>,
    pub(crate) label: &'static str,
    pub(crate) description: &'static str,
    pub(crate) value: SettingValueKind,
    pub(crate) adjustable: bool,
}

pub(crate) fn build_settings_entries(app: &App) -> Vec<SettingEntry> {
    let s = sonata_runtime::i18n::strings(app.config.language);
    let transparent = app.effective_transparent_bg();
    let on_hyprland = hyprland::is_hyprland();
    let opacity = app.effective_hyprland_opacity();

    let (update_label, has_update) = match &app.update_info {
        Some(info) if info.update_available => (
            format!("v{CURRENT_VERSION} → v{}", info.latest_version),
            true,
        ),
        Some(_) => (format!("v{CURRENT_VERSION} · {}", s.up_to_date), false),
        None => (
            format!("v{CURRENT_VERSION} · {}", s.check_update_hint),
            false,
        ),
    };

    let dl_limit_text =
        AppConfig::downloads_limit_label_for(app.config.language, app.config.downloads_limit_gb);
    let dl_dir_text = app
        .config
        .effective_downloads_dir()
        .to_string_lossy()
        .into_owned();
    let dl_usage_text = format!(
        "{:.1} MB · {} {}",
        app.downloads_total_bytes as f64 / (1024.0 * 1024.0),
        app.downloaded_tracks.len(),
        s.tracks
    );
    let servers_text = if app.server_profiles.is_empty() {
        s.none_enter_to_add.to_string()
    } else {
        format!("{} {}", app.server_profiles.len(), s.configured_enter)
    };
    let local_text = if !app.config.local_music_enabled {
        s.disabled.to_string()
    } else if app.local_scanning {
        s.scanning.to_string()
    } else {
        format!(
            "{} {} · {} {}",
            app.config.effective_local_music_dirs().len(),
            s.folders,
            app.local_scan.tracks.len(),
            s.tracks
        )
    };
    let jio_status = if app.config.personal_only_mode && app.config.jiosaavn_enabled {
        s.off
    } else {
        s.enabled_320k
    };
    let eq_preset_label = app.current_eq_preset_label();
    let eq_summary = format!(
        "{} · {}",
        if app.config.eq_enabled {
            s.on_label
        } else {
            s.off
        },
        eq_preset_label
    );
    let device_display = audio_device_display_name(app, s);
    let device_value = if app.audio_pipeline.device_fallback_active {
        format!("⚠ {device_display} → {}", s.output_device_auto)
    } else {
        device_display
    };
    let device_desc = if app.audio_pipeline.device_fallback_active {
        s.output_device_fallback_notice
    } else {
        s.output_device_desc
    };
    let exclusive_unsupported =
        app.config.audio_exclusive && !app.audio_pipeline.exclusive_supported;
    let exclusive_value = if exclusive_unsupported {
        SettingValueKind::Text(format!("● {} · {}", s.enabled, s.output_shared))
    } else {
        SettingValueKind::Toggle(app.config.audio_exclusive, s.enabled, s.disabled)
    };
    let exclusive_desc = if exclusive_unsupported {
        s.exclusive_unsupported_notice
    } else {
        s.exclusive_mode_desc
    };
    let pipeline_summary = format!(
        "{} · {}",
        if app.is_bit_transparent_dsp() {
            s.bit_transparent
        } else {
            s.active_dsp
        },
        if app.config.audio_exclusive && app.audio_pipeline.exclusive_supported {
            s.output_exclusive
        } else {
            s.output_shared
        }
    );

    vec![
        SettingEntry {
            section: Some(s.sources),
            label: s.personal_only_mode,
            description: s.personal_only_mode_desc,
            value: SettingValueKind::Toggle(app.config.personal_only_mode, s.enabled, s.disabled),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.jiosaavn_module,
            description: s.jiosaavn_module_desc,
            value: SettingValueKind::Toggle(app.config.jiosaavn_enabled, jio_status, s.disabled),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.attribute_personal_to_ytm,
            description: s.attribute_personal_to_ytm_desc,
            value: SettingValueKind::Toggle(
                app.config.scrobble_servers_to_ytm,
                s.enabled,
                s.disabled,
            ),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.local_music,
            description: s.local_music_desc,
            value: SettingValueKind::Text(local_text),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.servers,
            description: s.servers_desc,
            value: SettingValueKind::Text(servers_text),
            adjustable: true,
        },
        SettingEntry {
            section: Some(s.tui_sec_audio),
            label: s.tui_providers,
            description: s.tui_providers_desc,
            value: SettingValueKind::Text(
                app.config
                    .provider_mode
                    .label_for(app.config.language)
                    .to_string(),
            ),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.hifi_upgrade,
            description: s.hifi_upgrade_desc,
            value: SettingValueKind::Toggle(app.config.hifi_substitution, s.enabled, s.disabled),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.autoplay,
            description: s.autoplay_desc,
            value: SettingValueKind::Toggle(app.config.autoplay, s.enabled, s.disabled),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.playback_speed,
            description: s.playback_speed_desc,
            value: SettingValueKind::Text(format!("{:.2}x", app.playback_speed)),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.skip_silence,
            description: s.skip_silence_desc,
            value: SettingValueKind::Toggle(app.config.skip_silence, s.enabled, s.disabled),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.gapless_playback,
            description: s.gapless_playback_desc,
            value: SettingValueKind::Toggle(app.config.gapless_enabled, s.enabled, s.disabled),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.crossfade,
            description: s.crossfade_desc,
            value: SettingValueKind::Text({
                let secs = sanitize_crossfade_secs(app.config.crossfade_secs);
                if app.video_mode && secs > 0 {
                    format!("{secs}s ({})", s.video)
                } else if secs == 0 {
                    s.off.to_string()
                } else {
                    format!("{secs}s")
                }
            }),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.automix,
            description: s.automix_desc,
            value: SettingValueKind::Toggle(app.config.automix_enabled, s.enabled, s.disabled),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.automix_models_label,
            description: {
                let status = app.automix_service.models_status();
                if app.automix_downloading || status.downloading {
                    s.automix_models_downloading_notice
                } else if status.ready {
                    s.automix_delete_models
                } else {
                    s.automix_download_models
                }
            },
            value: SettingValueKind::Text({
                let status = app.automix_service.models_status();
                if app.automix_downloading || status.downloading {
                    s.automix_models_downloading.to_string()
                } else if status.ready {
                    if status.total_bytes > 0 {
                        format!(
                            "{} ({:.1} MB)",
                            s.automix_models_ready,
                            (status.total_bytes as f64) / (1024.0 * 1024.0)
                        )
                    } else {
                        s.automix_models_ready.to_string()
                    }
                } else {
                    s.automix_models_missing.to_string()
                }
            }),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.sleep_timer,
            description: s.sleep_timer_desc,
            value: SettingValueKind::Text(match app.sleep_timer_remaining_secs() {
                Some(secs) => crate::app::playback::format_sleep_countdown(secs),
                None => s.off.to_string(),
            }),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.normalization,
            description: s.normalization_desc,
            value: SettingValueKind::Text(
                app.config
                    .normalization_mode
                    .label_for(app.config.language)
                    .to_string(),
            ),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.equalizer_title,
            description: s.equalizer_desc,
            value: SettingValueKind::Text(eq_summary),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.output_device,
            description: device_desc,
            value: SettingValueKind::Text(device_value),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.exclusive_mode,
            description: exclusive_desc,
            value: exclusive_value,
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.audio_pipeline_title,
            description: s.tui_audio_pipeline_hints,
            value: SettingValueKind::Text(pipeline_summary),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.translate_lyrics,
            description: s.translate_lyrics_desc,
            value: SettingValueKind::Toggle(app.config.lyrics_translate, s.enabled, s.disabled),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.romanize_lyrics,
            description: s.romanize_lyrics_desc,
            value: SettingValueKind::Toggle(app.config.lyrics_romanize, s.enabled, s.disabled),
            adjustable: true,
        },
        SettingEntry {
            section: Some(s.tui_sec_appearance),
            label: s.language,
            description: s.language_desc,
            value: SettingValueKind::Text(app.config.language.label().to_string()),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.color_theme,
            description: s.color_theme_desc,
            value: SettingValueKind::ThemeSwatch(
                sonata_runtime::i18n::display_theme_name(app.config.language, &app.base_theme.name)
                    .into_owned(),
            ),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.motion_covers,
            description: s.motion_covers_desc,
            value: SettingValueKind::Toggle(
                app.config.motion_covers && !app.config.reduce_motion,
                s.enabled,
                s.static_label,
            ),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.tui_transparent_bg,
            description: s.tui_transparent_bg_desc,
            value: SettingValueKind::Toggle(transparent, s.enabled_glass, s.solid_label),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.tui_hypr_opacity,
            description: s.tui_hypr_opacity_desc,
            value: SettingValueKind::OpacityBar(opacity, on_hyprland),
            adjustable: on_hyprland,
        },
        SettingEntry {
            section: Some(s.tui_sec_storage),
            label: s.cache_limit,
            description: s.cache_limit_desc,
            value: SettingValueKind::Text(AppConfig::cache_limit_label_for(
                app.config.language,
                app.config.cache_limit_gb,
            )),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.downloads_limit,
            description: s.downloads_limit_desc,
            value: SettingValueKind::Text(dl_limit_text),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.downloads_dir,
            description: s.downloads_dir_desc,
            value: SettingValueKind::Text(dl_dir_text),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.clear_downloads,
            description: s.downloads_usage,
            value: SettingValueKind::Text(dl_usage_text),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.discord_rpc,
            description: s.discord_rpc_desc,
            value: SettingValueKind::Toggle(app.config.discord_rpc_enabled, s.enabled, s.disabled),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.lastfm_scrobbling,
            description: s.lastfm_scrobbling_desc,
            value: SettingValueKind::Toggle(
                app.scrobble_config.lastfm.enabled,
                if app.scrobble_config.lastfm.is_configured() {
                    s.enabled
                } else {
                    s.incomplete
                },
                s.disabled,
            ),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.listenbrainz_scrobbling,
            description: s.listenbrainz_scrobbling_desc,
            value: SettingValueKind::Toggle(
                app.scrobble_config.listenbrainz.enabled,
                if app.scrobble_config.listenbrainz.is_configured() {
                    s.enabled
                } else {
                    s.incomplete
                },
                s.disabled,
            ),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.listening_stats,
            description: s.listening_stats_desc,
            value: SettingValueKind::Text(format!(
                "{} {} · {}{}",
                app.stats_summary.total_plays,
                s.total_plays,
                app.stats_summary.total_minutes,
                s.min_short
            )),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.sonata_connect,
            description: s.sonata_connect_desc,
            value: SettingValueKind::Text(if !app.config.connect_enabled {
                s.disabled.to_string()
            } else {
                let pin = app.connect_pin.as_deref().unwrap_or("------");
                let port = app.connect_http_port.unwrap_or(0);
                format!("PIN {pin} (:{port})")
            }),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.connect_device_name,
            description: s.sonata_connect_desc,
            value: SettingValueKind::Text(app.config.effective_connect_device_name().to_string()),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.tui_browser_session,
            description: s.tui_browser_session_desc,
            value: SettingValueKind::Text(app.browser_label.clone()),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.tui_version_updates,
            description: s.tui_version_updates_desc,
            value: SettingValueKind::UpdateBadge(update_label, has_update),
            adjustable: true,
        },
    ]
}

fn render_settings(frame: &mut Frame<'_>, area: Rect, app: &App, selected: usize) {
    let s = sonata_runtime::i18n::strings(app.config.language);
    let selected = selected.min(SETTINGS_ROW_COUNT - 1);
    let entries = build_settings_entries(app);

    // Total inner rows: 3 section headers + 11 items + 2 spacers + divider + description + footer.
    let target_h = (entries.len() as u16 + 11).min(area.height);
    let popup = sized_popup(44, 86, target_h, area);
    frame.render_widget(Clear, popup);

    let block = Block::default()
        .title(s.tui_settings_title)
        .title_alignment(Alignment::Center)
        .borders(Borders::ALL)
        .border_type(BorderType::Rounded)
        .border_style(Style::default().fg(app.theme.accent))
        .style(Style::default().bg(app.theme.surface).fg(app.theme.fg));
    let inner = block.inner(popup);
    frame.render_widget(block, popup);

    if inner.height < 4 || inner.width < 12 {
        return;
    }

    let show_desc = inner.height >= 20;
    let show_sections = inner.height >= 17;
    let bottom_reserved: u16 = if show_desc { 4 } else { 2 };
    let list_avail_h = inner.height.saturating_sub(bottom_reserved);

    // Flatten visual lines (optional section headers + setting rows), tracking selected visual row.
    enum VisualRow<'a> {
        Section(&'static str),
        Setting(usize, &'a SettingEntry),
    }

    let mut visual_rows: Vec<VisualRow<'_>> = Vec::with_capacity(entries.len() + 3);
    let mut selected_visual_idx = 0usize;
    for (idx, entry) in entries.iter().enumerate() {
        if show_sections {
            if let Some(sec) = entry.section {
                visual_rows.push(VisualRow::Section(sec));
            }
        }
        if idx == selected {
            selected_visual_idx = visual_rows.len();
        }
        visual_rows.push(VisualRow::Setting(idx, entry));
    }

    let max_rows = list_avail_h as usize;
    let scroll_start = if visual_rows.len() <= max_rows || selected_visual_idx < max_rows / 2 {
        0
    } else {
        (selected_visual_idx - max_rows / 2).min(visual_rows.len() - max_rows)
    };

    for (v_offset, v_row) in visual_rows
        .iter()
        .skip(scroll_start)
        .take(max_rows)
        .enumerate()
    {
        let row_rect = Rect {
            x: inner.x,
            y: inner.y + v_offset as u16,
            width: inner.width,
            height: 1,
        };
        match v_row {
            VisualRow::Section(title) => {
                let title_len = title.chars().count();
                let rule_w = row_rect.width.saturating_sub(title_len as u16 + 6) as usize;
                let line = Line::from(vec![
                    Span::styled(" ── ", Style::default().fg(app.theme.border)),
                    Span::styled(
                        *title,
                        Style::default()
                            .fg(app.theme.accent)
                            .add_modifier(Modifier::BOLD),
                    ),
                    Span::styled(
                        format!(" {}", "─".repeat(rule_w)),
                        Style::default().fg(app.theme.border),
                    ),
                ]);
                frame.render_widget(Paragraph::new(line), row_rect);
            }
            VisualRow::Setting(index, entry) => {
                let is_selected = *index == selected;
                let row_style = if is_selected {
                    Style::default().bg(app.theme.highlight_bg)
                } else {
                    Style::default().bg(app.theme.surface)
                };
                frame.render_widget(Block::default().style(row_style), row_rect);

                let label_w = settings_label_width(row_rect.width);
                let cols = Layout::default()
                    .direction(Direction::Horizontal)
                    .constraints([
                        Constraint::Length(1),
                        Constraint::Length(2),
                        Constraint::Length(label_w),
                        Constraint::Min(10),
                        Constraint::Length(1),
                    ])
                    .split(row_rect);

                let marker = if is_selected { "▎" } else { " " };
                frame.render_widget(
                    Paragraph::new(Span::styled(
                        marker,
                        row_style.fg(app.theme.accent).add_modifier(Modifier::BOLD),
                    )),
                    cols[0],
                );
                frame.render_widget(
                    Paragraph::new(Span::styled(
                        if is_selected { "▶" } else { "·" },
                        row_style.fg(if is_selected {
                            app.theme.accent
                        } else {
                            app.theme.muted
                        }),
                    )),
                    cols[1],
                );

                let label_style = if is_selected {
                    row_style
                        .fg(app.theme.highlight_fg)
                        .add_modifier(Modifier::BOLD)
                } else {
                    row_style.fg(app.theme.fg)
                };
                frame.render_widget(
                    Paragraph::new(Span::styled(entry.label, label_style)),
                    cols[2],
                );

                let arrow_style = if is_selected {
                    row_style.fg(app.theme.accent).add_modifier(Modifier::BOLD)
                } else {
                    row_style.fg(app.theme.muted)
                };

                let mut val_spans: Vec<Span<'_>> = Vec::new();
                if entry.adjustable && is_selected {
                    val_spans.push(Span::styled("◀ ", arrow_style));
                }
                match &entry.value {
                    SettingValueKind::Toggle(enabled, on_lbl, off_lbl) => {
                        let (dot, lbl, color) = if *enabled {
                            ("● ", *on_lbl, app.theme.success)
                        } else {
                            ("○ ", *off_lbl, app.theme.muted)
                        };
                        val_spans.push(Span::styled(
                            dot,
                            row_style.fg(color).add_modifier(Modifier::BOLD),
                        ));
                        val_spans.push(Span::styled(
                            lbl,
                            row_style
                                .fg(if *enabled { color } else { app.theme.muted })
                                .add_modifier(if is_selected {
                                    Modifier::BOLD
                                } else {
                                    Modifier::empty()
                                }),
                        ));
                    }
                    SettingValueKind::Text(text) => {
                        let color = if entry.adjustable {
                            app.theme.accent
                        } else {
                            app.theme.muted
                        };
                        val_spans.push(Span::styled(
                            text.clone(),
                            row_style.fg(color).add_modifier(if is_selected {
                                Modifier::BOLD
                            } else {
                                Modifier::empty()
                            }),
                        ));
                    }
                    SettingValueKind::ThemeSwatch(name) => {
                        val_spans.push(Span::styled("█", row_style.fg(app.theme.accent)));
                        val_spans.push(Span::styled("█", row_style.fg(app.theme.success)));
                        val_spans.push(Span::styled("█ ", row_style.fg(app.theme.highlight_fg)));
                        val_spans.push(Span::styled(
                            name.clone(),
                            row_style.fg(app.theme.accent).add_modifier(Modifier::BOLD),
                        ));
                    }
                    SettingValueKind::OpacityBar(val, unlocked) => {
                        if *unlocked {
                            let pct = (val * 100.0).round() as u32;
                            let steps = ((val - 0.5).clamp(0.0, 0.5) / 0.5 * 8.0).round() as usize;
                            let fill = "━".repeat(steps.min(8));
                            let rest = "─".repeat(8usize.saturating_sub(steps.min(8)));
                            val_spans.push(Span::styled(fill, row_style.fg(app.theme.accent)));
                            val_spans.push(Span::styled("●", row_style.fg(app.theme.highlight_fg)));
                            val_spans.push(Span::styled(rest, row_style.fg(app.theme.border)));
                            val_spans.push(Span::styled(
                                format!(" {pct}%"),
                                row_style.fg(app.theme.fg).add_modifier(Modifier::BOLD),
                            ));
                        } else {
                            val_spans.push(Span::styled(
                                s.tui_opacity_locked,
                                row_style.fg(app.theme.muted),
                            ));
                        }
                    }
                    SettingValueKind::UpdateBadge(text, is_new) => {
                        let color = if *is_new {
                            app.theme.warning
                        } else {
                            app.theme.success
                        };
                        val_spans.push(Span::styled(
                            text.clone(),
                            row_style.fg(color).add_modifier(Modifier::BOLD),
                        ));
                    }
                }
                if entry.adjustable && is_selected {
                    val_spans.push(Span::styled(" ▶", arrow_style));
                }

                frame.render_widget(
                    Paragraph::new(Line::from(val_spans)).alignment(Alignment::Right),
                    cols[3],
                );
            }
        }
    }

    let footer_start_y = inner.y + inner.height.saturating_sub(bottom_reserved);
    let divider_rect = Rect {
        x: inner.x,
        y: footer_start_y,
        width: inner.width,
        height: 1,
    };
    if divider_rect.width > 2 {
        let rule = "─".repeat(divider_rect.width.saturating_sub(2) as usize);
        frame.render_widget(
            Paragraph::new(Span::styled(rule, Style::default().fg(app.theme.border)))
                .alignment(Alignment::Center),
            divider_rect,
        );
    }

    if show_desc {
        let desc_rect = Rect {
            x: inner.x + 1,
            y: footer_start_y + 1,
            width: inner.width.saturating_sub(2),
            height: 2,
        };
        let desc_text = entries.get(selected).map(|e| e.description).unwrap_or("");
        frame.render_widget(
            Paragraph::new(Span::styled(
                desc_text,
                Style::default().fg(app.theme.muted),
            ))
            .wrap(Wrap { trim: true })
            .alignment(Alignment::Center),
            desc_rect,
        );
    }

    let hint_rect = Rect {
        x: inner.x,
        y: inner.y + inner.height.saturating_sub(1),
        width: inner.width,
        height: 1,
    };
    let hint = if hint_rect.width >= 66 {
        s.tui_settings_hints_wide
    } else {
        s.tui_settings_hints_narrow
    };
    frame.render_widget(
        Paragraph::new(Span::styled(hint, Style::default().fg(app.theme.muted)))
            .alignment(Alignment::Center),
        hint_rect,
    );
}

fn localized_help_lines(lang: sonata_runtime::i18n::AppLanguage) -> Vec<String> {
    let s = sonata_runtime::i18n::strings(lang);
    let eq_label = format!("{}:", s.equalizer);
    let eq_pad = 13usize.saturating_sub(eq_label.chars().count()).max(1);
    let eq_line = format!(
        "{eq_label}{}A             {} / {}",
        " ".repeat(eq_pad),
        s.equalizer_title,
        s.normalization
    );
    let pipe_label = format!("{}:", s.signal_path);
    let pipe_pad = 13usize.saturating_sub(pipe_label.chars().count()).max(1);
    let pipe_line = format!(
        "{pipe_label}{}I             {}",
        " ".repeat(pipe_pad),
        s.audio_pipeline_title
    );
    let mut lines: Vec<String> = s.tui_help_lines.iter().map(|l| (*l).to_string()).collect();
    let insert_idx = lines.len().saturating_sub(1);
    lines.insert(insert_idx, s.tui_help_lyrics_offset.to_string());
    lines.insert(insert_idx + 1, s.tui_help_playlist_io.to_string());
    lines.insert(insert_idx + 2, eq_line);
    lines.insert(insert_idx + 3, pipe_line);
    lines
}

fn render_help(frame: &mut Frame<'_>, area: Rect, app: &App) {
    let s = sonata_runtime::i18n::strings(app.config.language);
    let lines = localized_help_lines(app.config.language);

    let max_line_w = lines
        .iter()
        .map(|l| l.chars().count() as u16)
        .max()
        .unwrap_or(60);
    let target_w = (max_line_w + 4).min(96);
    let popup = sized_popup(44, target_w, lines.len() as u16 + 2, area);
    frame.render_widget(Clear, popup);

    let p = Paragraph::new(lines.join("\n"))
        .wrap(Wrap { trim: false })
        .block(
            Block::default()
                .title(s.tui_help_modal_title)
                .title_alignment(Alignment::Center)
                .borders(Borders::ALL)
                .border_type(BorderType::Rounded)
                .border_style(Style::default().fg(app.theme.accent))
                .style(Style::default().bg(app.theme.surface).fg(app.theme.fg)),
        );
    frame.render_widget(p, popup);
}

fn render_equalizer(frame: &mut Frame<'_>, area: Rect, app: &App, selected_band: usize) {
    let s = sonata_runtime::i18n::strings(app.config.language);
    let selected = selected_band.min(EQ_BAND_COUNT - 1);
    let bands = sanitize_eq_bands(app.config.eq_bands_db);
    let selected_preset = app.resolve_selected_eq_preset();
    let preset_label = app.current_eq_preset_label();
    let headroom = eq_headroom_trim_db(&bands);
    let bit_transparent = app.is_bit_transparent_dsp();
    let is_flat = eq_bands_are_flat(&bands);
    let saving = app.eq_save_input.as_deref();

    let custom_chars: usize = s.eq_custom_presets.chars().count()
        + 2
        + if app.config.custom_eq_presets.is_empty() {
            1
        } else {
            app.config
                .custom_eq_presets
                .iter()
                .map(|p| p.name.chars().count() + 4)
                .sum()
        };
    let approx_inner_w = area.width.saturating_sub(6).clamp(20, 84) as usize;
    let custom_rows = if custom_chars > approx_inner_w { 2 } else { 1 };
    let save_rows: u16 = if saving.is_some() { 2 } else { 0 };
    let info_rows = custom_rows + 2 + save_rows;

    let hint_rows = if saving.is_some() {
        if area.width >= s.tui_equalizer_save_hints.chars().count() as u16 + 6 {
            1
        } else {
            2
        }
    } else {
        let row1 = if area.width >= s.tui_equalizer_hints.chars().count() as u16 + 6 {
            1
        } else {
            2
        };
        let row2 = if area.width >= s.tui_equalizer_custom_hints.chars().count() as u16 + 6 {
            1
        } else {
            2
        };
        row1 + row2
    };
    let popup = sized_popup(58, 86, 20 + info_rows + hint_rows, area);
    frame.render_widget(Clear, popup);

    let block = Block::default()
        .title(s.tui_equalizer_title)
        .title_alignment(Alignment::Center)
        .borders(Borders::ALL)
        .border_type(BorderType::Rounded)
        .border_style(Style::default().fg(app.theme.accent))
        .style(Style::default().bg(app.theme.surface).fg(app.theme.fg));
    let inner = block.inner(popup);
    frame.render_widget(block, popup);

    if inner.height < 6 || inner.width < 20 {
        return;
    }

    let chunks = Layout::default()
        .direction(Direction::Vertical)
        .constraints([
            Constraint::Length(2),
            Constraint::Length(1),
            Constraint::Min(5),
            Constraint::Length(1),
            Constraint::Length(info_rows),
            Constraint::Length(1),
            Constraint::Length(hint_rows),
        ])
        .split(inner);

    let state_badge = if app.config.eq_enabled {
        format!("● {}", s.on_upper)
    } else {
        format!("○ {}", s.off_upper)
    };
    let state_style = if app.config.eq_enabled {
        Style::default()
            .fg(app.theme.success)
            .add_modifier(Modifier::BOLD)
    } else {
        Style::default().fg(app.theme.muted)
    };
    let preset_text = if !app.config.eq_enabled
        && is_flat
        && !matches!(selected_preset, Some(SelectedEqPreset::Custom(_)))
    {
        s.tui_equalizer_bypassed_flat.to_string()
    } else {
        preset_label
    };
    let mut header_row_1 = vec![
        Span::styled(state_badge, state_style),
        Span::styled("  ·  ", Style::default().fg(app.theme.border)),
        Span::styled(
            format!("{}: ", s.eq_preset),
            Style::default().fg(app.theme.muted),
        ),
        Span::styled(
            preset_text,
            Style::default()
                .fg(app.theme.accent)
                .add_modifier(Modifier::BOLD),
        ),
    ];
    if headroom < -0.05 {
        header_row_1.push(Span::styled("  ·  ", Style::default().fg(app.theme.border)));
        header_row_1.push(Span::styled(
            format!("{}: ", s.eq_headroom_trim),
            Style::default().fg(app.theme.muted),
        ));
        header_row_1.push(Span::styled(
            format!("{headroom:.1} dB"),
            Style::default()
                .fg(app.theme.warning)
                .add_modifier(Modifier::BOLD),
        ));
    }

    let path_label = if bit_transparent {
        s.bit_transparent
    } else {
        s.active_dsp
    };
    let path_style = if bit_transparent {
        Style::default()
            .fg(app.theme.success)
            .add_modifier(Modifier::BOLD)
    } else {
        Style::default()
            .fg(app.theme.accent)
            .add_modifier(Modifier::BOLD)
    };
    let header_row_2 = vec![
        Span::styled(
            format!("{}: ", s.normalization),
            Style::default().fg(app.theme.muted),
        ),
        Span::styled(
            app.config.normalization_mode.label_for(app.config.language),
            Style::default()
                .fg(app.theme.fg)
                .add_modifier(Modifier::BOLD),
        ),
        Span::styled("  ·  ", Style::default().fg(app.theme.border)),
        Span::styled(
            format!("{}: ", s.signal_path),
            Style::default().fg(app.theme.muted),
        ),
        Span::styled(path_label, path_style),
    ];

    frame.render_widget(
        Paragraph::new(vec![Line::from(header_row_1), Line::from(header_row_2)])
            .alignment(Alignment::Center),
        chunks[0],
    );

    let rule = "─".repeat(inner.width.saturating_sub(2) as usize);
    frame.render_widget(
        Paragraph::new(Span::styled(
            rule.clone(),
            Style::default().fg(app.theme.border),
        ))
        .alignment(Alignment::Center),
        chunks[1],
    );

    let show_scale = chunks[2].width >= 60;
    let meter_area = if show_scale {
        let cols = Layout::default()
            .direction(Direction::Horizontal)
            .constraints([Constraint::Length(6), Constraint::Min(30)])
            .split(chunks[2]);
        let scale_h = cols[0].height.saturating_sub(2) as usize;
        let mid_row = scale_h / 2;
        let mut scale_lines = Vec::with_capacity(cols[0].height as usize);
        scale_lines.push(Line::raw(""));
        for r in 0..scale_h {
            let txt = if r == 0 {
                "+12dB"
            } else if r == mid_row {
                "  0dB"
            } else if r + 1 == scale_h {
                "-12dB"
            } else {
                ""
            };
            scale_lines.push(Line::from(Span::styled(
                txt,
                Style::default().fg(app.theme.muted),
            )));
        }
        scale_lines.push(Line::raw(""));
        frame.render_widget(Paragraph::new(scale_lines), cols[0]);
        cols[1]
    } else {
        chunks[2]
    };

    let band_cols = Layout::default()
        .direction(Direction::Horizontal)
        .constraints([Constraint::Fill(1); EQ_BAND_COUNT])
        .split(meter_area);

    for (i, &col_rect) in band_cols.iter().enumerate() {
        let gain = bands[i];
        let is_selected = i == selected;
        let col_bg = if is_selected {
            app.theme.highlight_bg
        } else {
            app.theme.surface
        };
        frame.render_widget(
            Block::default().style(Style::default().bg(col_bg)),
            col_rect,
        );

        let meter_h = col_rect.height.saturating_sub(2) as usize;
        let mid_row = meter_h / 2;
        let above_rows = mid_row;
        let below_rows = meter_h.saturating_sub(mid_row + 1);

        let filled_above = if gain > 0.05 && above_rows > 0 {
            (((gain / EQ_MAX_DB) * above_rows as f32).round() as usize).clamp(1, above_rows)
        } else {
            0
        };
        let filled_below = if gain < -0.05 && below_rows > 0 {
            ((((-gain) / EQ_MAX_DB) * below_rows as f32).round() as usize).clamp(1, below_rows)
        } else {
            0
        };

        let active_bar_color = if !app.config.eq_enabled {
            app.theme.muted
        } else if is_selected {
            app.theme.accent
        } else if gain >= 0.0 {
            app.theme.success
        } else {
            app.theme.warning
        };

        let db_text = if col_rect.width >= 9 {
            format!("{gain:+.1} dB")
        } else {
            format!("{gain:+.1}")
        };
        let db_style = Style::default()
            .bg(col_bg)
            .fg(if is_selected {
                app.theme.accent
            } else if gain.abs() >= 0.05 && app.config.eq_enabled {
                app.theme.fg
            } else {
                app.theme.muted
            })
            .add_modifier(if is_selected {
                Modifier::BOLD
            } else {
                Modifier::empty()
            });

        let mut band_lines = Vec::with_capacity(col_rect.height as usize);
        band_lines.push(Line::from(Span::styled(db_text, db_style)));

        for r in 0..meter_h {
            if r == mid_row {
                let zero_color = if gain.abs() < 0.05 {
                    if is_selected {
                        app.theme.accent
                    } else {
                        app.theme.muted
                    }
                } else {
                    active_bar_color
                };
                band_lines.push(Line::from(Span::styled(
                    "━━━",
                    Style::default().bg(col_bg).fg(zero_color),
                )));
            } else if r < mid_row {
                let is_filled = filled_above > 0 && r >= mid_row - filled_above;
                if is_filled {
                    band_lines.push(Line::from(Span::styled(
                        "███",
                        Style::default().bg(col_bg).fg(active_bar_color),
                    )));
                } else {
                    band_lines.push(Line::from(Span::styled(
                        "│",
                        Style::default().bg(col_bg).fg(app.theme.border),
                    )));
                }
            } else {
                let dist = r - mid_row;
                let is_filled = filled_below > 0 && dist <= filled_below;
                if is_filled {
                    band_lines.push(Line::from(Span::styled(
                        "███",
                        Style::default().bg(col_bg).fg(active_bar_color),
                    )));
                } else {
                    band_lines.push(Line::from(Span::styled(
                        "│",
                        Style::default().bg(col_bg).fg(app.theme.border),
                    )));
                }
            }
        }

        let freq_label = if is_selected && col_rect.width >= EQ_BAND_LABELS[i].len() as u16 + 2 {
            format!("▸ {}", EQ_BAND_LABELS[i])
        } else {
            EQ_BAND_LABELS[i].to_string()
        };
        let freq_style = Style::default()
            .bg(col_bg)
            .fg(if is_selected {
                app.theme.highlight_fg
            } else {
                app.theme.muted
            })
            .add_modifier(if is_selected {
                Modifier::BOLD
            } else {
                Modifier::empty()
            });
        band_lines.push(Line::from(Span::styled(freq_label, freq_style)));

        frame.render_widget(
            Paragraph::new(band_lines).alignment(Alignment::Center),
            col_rect,
        );
    }

    frame.render_widget(
        Paragraph::new(Span::styled(
            rule.clone(),
            Style::default().fg(app.theme.border),
        ))
        .alignment(Alignment::Center),
        chunks[3],
    );

    let mut custom_spans = vec![Span::styled(
        format!("{}: ", s.eq_custom_presets),
        Style::default().fg(app.theme.muted),
    )];
    if app.config.custom_eq_presets.is_empty() {
        custom_spans.push(Span::styled("—", Style::default().fg(app.theme.muted)));
    } else {
        for (idx, preset) in app.config.custom_eq_presets.iter().enumerate() {
            if idx > 0 {
                custom_spans.push(Span::raw(" "));
            }
            let is_active_custom = matches!(
                &selected_preset,
                Some(SelectedEqPreset::Custom(name)) if name.eq_ignore_ascii_case(&preset.name)
            );
            let pill_style = if is_active_custom {
                Style::default()
                    .fg(app.theme.accent)
                    .bg(app.theme.highlight_bg)
                    .add_modifier(Modifier::BOLD)
            } else {
                Style::default().fg(app.theme.fg)
            };
            custom_spans.push(Span::styled(
                format!("[{}]", crate::ui::sanitize_tui_text(&preset.name)),
                pill_style,
            ));
        }
    }

    let active_device_id = app.effective_active_audio_device();
    let active_device_label = app.audio_device_label(&active_device_id);
    let auto_badge = if app.config.device_auto_eq_enabled {
        format!("● {}", s.on_upper)
    } else {
        format!("○ {}", s.off_upper)
    };
    let auto_style = if app.config.device_auto_eq_enabled {
        Style::default()
            .fg(app.theme.success)
            .add_modifier(Modifier::BOLD)
    } else {
        Style::default().fg(app.theme.muted)
    };
    let device_row = vec![
        Span::styled(
            format!("{}: ", s.device_auto_eq),
            Style::default().fg(app.theme.muted),
        ),
        Span::styled(auto_badge, auto_style),
        Span::styled("  ·  ", Style::default().fg(app.theme.border)),
        Span::styled(
            format!("{}: ", s.device_eq_current_device),
            Style::default().fg(app.theme.muted),
        ),
        Span::styled(
            active_device_label,
            Style::default()
                .fg(app.theme.fg)
                .add_modifier(Modifier::BOLD),
        ),
    ];

    let bound_canonical = app
        .config
        .device_eq_profiles
        .get(&active_device_id)
        .and_then(|name| app.config.canonical_eq_preset_name(name));
    let (bound_text, bound_style) = match bound_canonical {
        Some(ref canonical) => (
            app.display_eq_preset_name(canonical),
            Style::default()
                .fg(app.theme.accent)
                .add_modifier(Modifier::BOLD),
        ),
        None => (
            s.device_eq_unbound.to_string(),
            Style::default().fg(app.theme.muted),
        ),
    };
    let binding_row = vec![
        Span::styled(
            format!("{}: ", s.device_eq_binding),
            Style::default().fg(app.theme.muted),
        ),
        Span::styled(bound_text, bound_style),
    ];

    let mut info_lines = vec![
        Line::from(custom_spans),
        Line::from(device_row),
        Line::from(binding_row),
    ];
    if let Some(buf) = saving {
        info_lines.push(Line::from(Span::styled(
            s.eq_save_preset_prompt,
            Style::default()
                .fg(app.theme.accent)
                .add_modifier(Modifier::BOLD),
        )));
        let mut input_spans = vec![Span::styled(
            format!("> {}▏", crate::ui::sanitize_tui_text(buf)),
            Style::default()
                .fg(app.theme.fg)
                .bg(app.theme.highlight_bg)
                .add_modifier(Modifier::BOLD),
        )];
        if buf.is_empty() {
            input_spans.push(Span::styled(
                format!(" {}", s.eq_preset_name_placeholder),
                Style::default().fg(app.theme.muted),
            ));
        }
        info_lines.push(Line::from(input_spans));
    }

    frame.render_widget(
        Paragraph::new(info_lines)
            .alignment(Alignment::Center)
            .wrap(Wrap { trim: true }),
        chunks[4],
    );

    frame.render_widget(
        Paragraph::new(Span::styled(rule, Style::default().fg(app.theme.border)))
            .alignment(Alignment::Center),
        chunks[5],
    );
    let hint_lines = if saving.is_some() {
        vec![Line::from(Span::styled(
            s.tui_equalizer_save_hints,
            Style::default().fg(app.theme.muted),
        ))]
    } else {
        vec![
            Line::from(Span::styled(
                s.tui_equalizer_hints,
                Style::default().fg(app.theme.muted),
            )),
            Line::from(Span::styled(
                s.tui_equalizer_custom_hints,
                Style::default().fg(app.theme.muted),
            )),
        ]
    };
    frame.render_widget(
        Paragraph::new(hint_lines)
            .alignment(Alignment::Center)
            .wrap(Wrap { trim: true }),
        chunks[6],
    );
}

fn audio_device_display_name(app: &App, _s: &sonata_runtime::i18n::UiStrings) -> String {
    app.audio_device_label(&sanitize_audio_device(&app.config.audio_device))
}

fn format_sample_rate_khz(hz: Option<u32>, unknown: &str) -> String {
    match hz {
        Some(rate) if rate > 0 => {
            if rate % 1000 == 0 {
                format!("{} kHz", rate / 1000)
            } else {
                format!("{:.1} kHz", rate as f64 / 1000.0)
            }
        }
        _ => unknown.to_string(),
    }
}

fn format_bit_depth(depth: Option<u8>, unknown: &str) -> String {
    match depth {
        Some(bits) if bits > 0 => format!("{bits}-bit"),
        _ => unknown.to_string(),
    }
}

fn format_channels(channels: Option<u32>, s: &sonata_runtime::i18n::UiStrings) -> String {
    match channels {
        Some(1) => s.channels_mono.to_string(),
        Some(2) => s.channels_stereo.to_string(),
        Some(6) => s.channels_5_1.to_string(),
        Some(8) => s.channels_7_1.to_string(),
        Some(n) if n > 0 => format!("{n} {}", s.channels_suffix),
        _ => s.unknown_label.to_string(),
    }
}

fn active_dsp_stages(app: &App, s: &sonata_runtime::i18n::UiStrings) -> Vec<String> {
    let mut stages = Vec::new();
    let bands = sanitize_eq_bands(app.config.eq_bands_db);
    if is_effective_eq_active(app.config.eq_enabled, &bands) {
        stages.push(format!(
            "{} ({})",
            s.dsp_stage_eq,
            app.current_eq_preset_label()
        ));
    }
    match app.config.normalization_mode {
        NormalizationMode::Off => {}
        NormalizationMode::ReplayGainTrack | NormalizationMode::ReplayGainAlbum => {
            stages.push(format!(
                "{} ({})",
                s.dsp_stage_replaygain,
                app.config.normalization_mode.label_for(app.config.language)
            ));
        }
        NormalizationMode::Dynamic => {
            stages.push(s.dsp_stage_dynamic.to_string());
        }
    }
    if app.config.skip_silence && !app.video_mode {
        stages.push(s.dsp_stage_skip_silence.to_string());
    }
    let crossfade = if app.video_mode || app.config.audio_exclusive {
        0
    } else {
        sanitize_crossfade_secs(app.config.crossfade_secs)
    };
    if crossfade > 0 {
        stages.push(format!("{} ({crossfade}s)", s.dsp_stage_crossfade));
    }
    if (app.playback_speed - 1.0).abs() >= 0.01 {
        stages.push(format!(
            "{} ({:.2}x)",
            s.dsp_stage_speed, app.playback_speed
        ));
    }
    stages
}

fn render_audio_pipeline(frame: &mut Frame<'_>, area: Rect, app: &App) {
    let s = sonata_runtime::i18n::strings(app.config.language);
    let telemetry = &app.audio_pipeline;
    let bit_transparent = app.is_bit_transparent_dsp();
    let exclusive_active = app.config.audio_exclusive && telemetry.exclusive_supported;
    let show_fallback = telemetry.device_fallback_active;
    let show_exclusive_note = app.config.audio_exclusive && !telemetry.exclusive_supported;

    let extra_notice_rows = u16::from(show_fallback) + u16::from(show_exclusive_note);
    let hint_rows = if area.width >= s.tui_audio_pipeline_hints.chars().count() as u16 + 6 {
        1
    } else {
        2
    };
    let target_h = (17 + extra_notice_rows + hint_rows).min(area.height);
    let popup = sized_popup(54, 86, target_h, area);
    frame.render_widget(Clear, popup);

    let block = Block::default()
        .title(s.tui_audio_pipeline_title)
        .title_alignment(Alignment::Center)
        .borders(Borders::ALL)
        .border_type(BorderType::Rounded)
        .border_style(Style::default().fg(app.theme.accent))
        .style(Style::default().bg(app.theme.surface).fg(app.theme.fg));
    let inner = block.inner(popup);
    frame.render_widget(block, popup);

    if inner.height < 6 || inner.width < 20 {
        return;
    }

    let chunks = Layout::default()
        .direction(Direction::Vertical)
        .constraints([
            Constraint::Length(1),
            Constraint::Length(1),
            Constraint::Min(4),
            Constraint::Length(1),
            Constraint::Length(hint_rows),
        ])
        .split(inner);

    let path_label = if bit_transparent {
        s.bit_transparent
    } else {
        s.active_dsp
    };
    let path_style = Style::default()
        .fg(if bit_transparent {
            app.theme.success
        } else {
            app.theme.accent
        })
        .add_modifier(Modifier::BOLD);
    let mode_label = if exclusive_active {
        s.output_exclusive
    } else {
        s.output_shared
    };
    let mode_style = Style::default()
        .fg(if exclusive_active {
            app.theme.success
        } else {
            app.theme.muted
        })
        .add_modifier(Modifier::BOLD);

    let header = Line::from(vec![
        Span::styled(
            format!("{}: ", s.signal_path),
            Style::default().fg(app.theme.muted),
        ),
        Span::styled(path_label, path_style),
        Span::styled("  ·  ", Style::default().fg(app.theme.border)),
        Span::styled(mode_label, mode_style),
    ]);
    frame.render_widget(
        Paragraph::new(header).alignment(Alignment::Center),
        chunks[0],
    );

    let rule = "─".repeat(inner.width.saturating_sub(2) as usize);
    frame.render_widget(
        Paragraph::new(Span::styled(
            rule.clone(),
            Style::default().fg(app.theme.border),
        ))
        .alignment(Alignment::Center),
        chunks[1],
    );

    let delivery_badge = match telemetry.delivery.as_str() {
        "offline" => s.delivery_offline,
        "cached" => s.delivery_cached,
        "stream" => s.delivery_stream,
        _ if app.playback.current_track().is_some() => s.delivery_stream,
        _ => s.idle,
    };
    let source_text = if !telemetry.source_label.trim().is_empty() {
        crate::ui::sanitize_tui_text(&telemetry.source_label)
    } else if let Some(track) = app.playback.current_track() {
        crate::app::tui_track_source_tag(track).to_string()
    } else {
        s.idle.to_string()
    };

    let codec_text = telemetry
        .codec
        .as_deref()
        .filter(|c| !c.trim().is_empty())
        .map(crate::ui::sanitize_tui_text)
        .unwrap_or_else(|| s.unknown_label.to_string());
    let bitrate_text = match telemetry.bitrate_kbps {
        Some(kbps) if kbps > 0 => format!("{kbps} kbps"),
        _ if telemetry.codec.is_some() || app.playback.current_track().is_some() => {
            "VBR".to_string()
        }
        _ => "-".to_string(),
    };
    let in_rate = format_sample_rate_khz(telemetry.input_sample_rate_hz, s.unknown_label);
    let in_depth = format_bit_depth(telemetry.input_bit_depth, s.unknown_label);
    let in_ch = format_channels(telemetry.input_channels, s);

    let dsp_stages = active_dsp_stages(app, s);
    let dsp_text = if bit_transparent || dsp_stages.is_empty() {
        s.bit_transparent.to_string()
    } else {
        dsp_stages.join(" · ")
    };

    let device_name = audio_device_display_name(app, s);
    let ao_name = telemetry
        .current_ao
        .as_deref()
        .filter(|ao| !ao.trim().is_empty())
        .map(crate::ui::sanitize_tui_text)
        .unwrap_or_else(|| s.unknown_label.to_string());
    let out_rate = format_sample_rate_khz(telemetry.output_sample_rate_hz, s.unknown_label);
    let out_depth = format_bit_depth(telemetry.output_bit_depth, s.unknown_label);
    let out_ch = format_channels(telemetry.output_channels, s);
    let (rate_badge, rate_color) = if telemetry.resampled {
        (
            format!("{} ({in_rate} → {out_rate})", s.rate_resampled),
            app.theme.warning,
        )
    } else {
        (s.rate_native.to_string(), app.theme.success)
    };

    let stage_hdr = |idx: &str, title: &str| {
        Line::from(vec![
            Span::styled(
                format!(" {idx}  "),
                Style::default()
                    .fg(app.theme.accent)
                    .add_modifier(Modifier::BOLD),
            ),
            Span::styled(
                title.to_string(),
                Style::default()
                    .fg(app.theme.fg)
                    .add_modifier(Modifier::BOLD),
            ),
        ])
    };

    let mut body_lines = vec![
        stage_hdr("1.", s.pipeline_stage_source),
        Line::from(vec![
            Span::raw("     "),
            Span::styled(
                source_text,
                Style::default()
                    .fg(app.theme.fg)
                    .add_modifier(Modifier::BOLD),
            ),
            Span::styled("  ·  ", Style::default().fg(app.theme.border)),
            Span::styled(delivery_badge, Style::default().fg(app.theme.accent)),
        ]),
        stage_hdr("2.", s.pipeline_stage_decoder),
        Line::from(vec![
            Span::raw("     "),
            Span::styled(
                format!("{codec_text} · {bitrate_text}"),
                Style::default().fg(app.theme.fg),
            ),
            Span::styled("  ·  ", Style::default().fg(app.theme.border)),
            Span::styled(
                format!("{in_rate} / {in_depth} / {in_ch}"),
                Style::default().fg(app.theme.muted),
            ),
        ]),
        stage_hdr("3.", s.pipeline_stage_processing),
        Line::from(vec![
            Span::raw("     "),
            Span::styled(
                dsp_text,
                Style::default()
                    .fg(if bit_transparent {
                        app.theme.success
                    } else {
                        app.theme.accent
                    })
                    .add_modifier(Modifier::BOLD),
            ),
        ]),
        stage_hdr("4.", s.pipeline_stage_output),
        Line::from(vec![
            Span::raw("     "),
            Span::styled(device_name, Style::default().fg(app.theme.fg)),
            Span::styled("  ·  ", Style::default().fg(app.theme.border)),
            Span::styled(ao_name, Style::default().fg(app.theme.muted)),
            Span::styled("  ·  ", Style::default().fg(app.theme.border)),
            Span::styled(mode_label, mode_style),
        ]),
        Line::from(vec![
            Span::raw("     "),
            Span::styled(
                format!("{out_rate} / {out_depth} / {out_ch}"),
                Style::default().fg(app.theme.muted),
            ),
            Span::styled("  ·  ", Style::default().fg(app.theme.border)),
            Span::styled(
                rate_badge,
                Style::default().fg(rate_color).add_modifier(Modifier::BOLD),
            ),
        ]),
    ];

    if show_fallback {
        body_lines.push(Line::from(vec![
            Span::raw("     "),
            Span::styled(
                format!("⚠ {}", s.output_device_fallback_notice),
                Style::default().fg(app.theme.warning),
            ),
        ]));
    }
    if show_exclusive_note {
        body_lines.push(Line::from(vec![
            Span::raw("     "),
            Span::styled(
                format!("ℹ {}", s.exclusive_unsupported_notice),
                Style::default().fg(app.theme.warning),
            ),
        ]));
    }

    frame.render_widget(
        Paragraph::new(body_lines).wrap(Wrap { trim: false }),
        chunks[2],
    );

    frame.render_widget(
        Paragraph::new(Span::styled(rule, Style::default().fg(app.theme.border)))
            .alignment(Alignment::Center),
        chunks[3],
    );
    frame.render_widget(
        Paragraph::new(Span::styled(
            s.tui_audio_pipeline_hints,
            Style::default().fg(app.theme.muted),
        ))
        .alignment(Alignment::Center)
        .wrap(Wrap { trim: true }),
        chunks[4],
    );
}

fn render_text_input(
    frame: &mut Frame<'_>,
    area: Rect,
    app: &App,
    title: &str,
    prompt: &str,
    buf: &str,
) {
    let s = sonata_runtime::i18n::strings(app.config.language);
    let popup = sized_popup(42, 72, 8, area);
    frame.render_widget(Clear, popup);

    let text = format!(
        "{prompt}\n\n> {buf}▏\n\nEnter: {}   Esc: {}",
        s.save, s.cancel
    );
    let p = Paragraph::new(text).wrap(Wrap { trim: false }).block(
        Block::default()
            .title(format!(" {title} "))
            .title_alignment(Alignment::Center)
            .borders(Borders::ALL)
            .border_type(BorderType::Rounded)
            .border_style(Style::default().fg(app.theme.accent))
            .style(Style::default().bg(app.theme.surface).fg(app.theme.fg)),
    );
    frame.render_widget(p, popup);
}

fn render_server_manager(frame: &mut Frame<'_>, area: Rect, app: &App, selected: usize) {
    let s = sonata_runtime::i18n::strings(app.config.language);
    let item_count = app.server_profiles.len().max(1);
    let target_h = (item_count as u16 + 6).clamp(9, 18).min(area.height);
    let popup = sized_popup(48, 84, target_h, area);
    frame.render_widget(Clear, popup);

    let block = Block::default()
        .title(format!(" {} ", s.servers))
        .title_alignment(Alignment::Center)
        .borders(Borders::ALL)
        .border_type(BorderType::Rounded)
        .border_style(Style::default().fg(app.theme.accent))
        .style(Style::default().bg(app.theme.surface).fg(app.theme.fg));
    let inner = block.inner(popup);
    frame.render_widget(block, popup);

    if inner.height < 4 {
        return;
    }

    let chunks = Layout::default()
        .direction(Direction::Vertical)
        .constraints([Constraint::Min(2), Constraint::Length(2)])
        .split(inner);

    if app.server_profiles.is_empty() {
        let p = Paragraph::new(s.no_servers)
            .wrap(Wrap { trim: false })
            .style(Style::default().fg(app.theme.muted));
        frame.render_widget(p, chunks[0]);
    } else {
        let sel = selected.min(app.server_profiles.len().saturating_sub(1));
        let items: Vec<ListItem> = app
            .server_profiles
            .iter()
            .map(|srv| {
                let state_tag = if srv.enabled { s.on_upper } else { s.off_upper };
                let health = app
                    .server_health
                    .get(&srv.id)
                    .map(|h| format_tui_health_badge_for(app.config.language, h))
                    .or_else(|| app.server_statuses.get(&srv.id).cloned())
                    .map(|st| format!(" · {st}"))
                    .unwrap_or_default();
                let speed = if app.server_speed_testing.contains(&srv.id) {
                    format!(" · {}", s.testing_speed)
                } else {
                    app.server_speed_tests
                        .get(&srv.id)
                        .map(|sp| {
                            format!(" · {}", format_tui_speed_badge_for(app.config.language, sp))
                        })
                        .unwrap_or_default()
                };
                let loc = if srv.base_url.trim().is_empty() {
                    srv.local_mount_path
                        .as_ref()
                        .map(|p| p.to_string_lossy().into_owned())
                        .unwrap_or_default()
                } else {
                    srv.base_url.clone()
                };
                ListItem::new(format!(
                    "[{}] {} ({}) {}{}{}",
                    srv.kind.short_tag(),
                    srv.name,
                    state_tag,
                    loc,
                    health,
                    speed
                ))
            })
            .collect();
        let mut state = ListState::default();
        state.select(Some(sel));
        let list = List::new(items)
            .highlight_style(
                Style::default()
                    .bg(app.theme.highlight_bg)
                    .fg(app.theme.accent)
                    .add_modifier(Modifier::BOLD),
            )
            .highlight_symbol("▸ ");
        frame.render_stateful_widget(list, chunks[0], &mut state);
    }

    let hint = Paragraph::new(s.tui_server_manager_hints)
        .style(Style::default().fg(app.theme.muted))
        .wrap(Wrap { trim: false });
    frame.render_widget(hint, chunks[1]);
}

fn render_add_server(frame: &mut Frame<'_>, area: Rect, app: &App, form: &ServerFormState) {
    let s = sonata_runtime::i18n::strings(app.config.language);
    let show_http_warning = form.kind != ServerKind::Smb
        && form
            .base_url
            .trim()
            .to_ascii_lowercase()
            .starts_with("http://");
    let target_h = if form.kind == ServerKind::Smb {
        18
    } else if show_http_warning {
        17
    } else {
        15
    };
    let popup = sized_popup(54, 82, target_h, area);
    frame.render_widget(Clear, popup);

    let kind_label = match form.kind {
        ServerKind::Jellyfin => "Jellyfin / Emby",
        ServerKind::Subsonic => "Subsonic / Navidrome",
        ServerKind::Smb => s.smb_cifs_share,
        ServerKind::WebDav => "WebDAV",
    };
    let mask = "*".repeat(form.password.chars().count());
    let lan_http_label = if form.allow_insecure_lan_http {
        s.enabled
    } else {
        s.disabled
    };
    let mut rows = vec![
        (ServerFormField::Kind, s.field_protocol, kind_label),
        (ServerFormField::Name, s.field_name, form.name.as_str()),
        (
            ServerFormField::BaseUrl,
            s.field_base_url,
            form.base_url.as_str(),
        ),
    ];
    if form.kind == ServerKind::Smb {
        rows.push((ServerFormField::Share, s.smb_share, form.share.as_str()));
        rows.push((ServerFormField::Domain, s.smb_domain, form.domain.as_str()));
        rows.push((
            ServerFormField::MountPath,
            s.smb_mount_path,
            form.mount_path.as_str(),
        ));
    } else {
        rows.push((
            ServerFormField::AllowLanHttp,
            s.field_allow_lan_http,
            lan_http_label,
        ));
    }
    rows.push((
        ServerFormField::Username,
        s.field_username,
        form.username.as_str(),
    ));
    rows.push((ServerFormField::Password, s.field_password, mask.as_str()));
    if form.kind != ServerKind::Smb {
        rows.push((
            ServerFormField::Token,
            s.field_api_key_token,
            form.token.as_str(),
        ));
    }

    let mut lines: Vec<Line<'static>> = Vec::with_capacity(rows.len() + 4);
    for (field, label, val) in rows {
        let active = form.focused == field;
        let cursor =
            if active && !matches!(field, ServerFormField::Kind | ServerFormField::AllowLanHttp) {
                "▏"
            } else {
                ""
            };
        let label_style = if active {
            Style::default()
                .fg(app.theme.accent)
                .add_modifier(Modifier::BOLD)
        } else {
            Style::default().fg(app.theme.muted)
        };
        lines.push(Line::from(vec![
            Span::styled(if active { "▸ " } else { "  " }, label_style),
            Span::styled(format!("{label:<16} "), label_style),
            Span::styled(format!("{val}{cursor}"), Style::default().fg(app.theme.fg)),
        ]));
    }
    if show_http_warning {
        lines.push(Line::from(Span::styled(
            s.insecure_lan_http_warning,
            Style::default().fg(Color::Yellow),
        )));
    }
    if let Some(ref status) = form.status {
        lines.push(Line::from(""));
        lines.push(Line::from(Span::styled(
            status.clone(),
            Style::default().fg(app.theme.accent),
        )));
    }
    lines.push(Line::from(""));
    lines.push(Line::from(Span::styled(
        s.tui_add_server_hints,
        Style::default().fg(app.theme.muted),
    )));

    let modal_title = if form.editing_id.is_some() {
        format!(" {} {} ", s.edit, s.servers)
    } else {
        format!(" {} ", s.add_server)
    };
    let p = Paragraph::new(lines).wrap(Wrap { trim: false }).block(
        Block::default()
            .title(modal_title)
            .title_alignment(Alignment::Center)
            .borders(Borders::ALL)
            .border_type(BorderType::Rounded)
            .border_style(Style::default().fg(app.theme.accent))
            .style(Style::default().bg(app.theme.surface).fg(app.theme.fg)),
    );
    frame.render_widget(p, popup);
}

fn render_server_browser(frame: &mut Frame<'_>, area: Rect, app: &App, st: &ServerBrowserState) {
    let s = sonata_runtime::i18n::strings(app.config.language);
    let popup = sized_popup(52, 88, 20, area);
    frame.render_widget(Clear, popup);

    let title = format!(" {} [{}] ", st.server_name, st.server_kind.short_tag());
    let block = Block::default()
        .title(title)
        .title_alignment(Alignment::Center)
        .borders(Borders::ALL)
        .border_type(BorderType::Rounded)
        .border_style(Style::default().fg(app.theme.accent))
        .style(Style::default().bg(app.theme.surface).fg(app.theme.fg));
    let inner = block.inner(popup);
    frame.render_widget(block, popup);

    if inner.height < 5 {
        return;
    }

    let chunks = Layout::default()
        .direction(Direction::Vertical)
        .constraints([
            Constraint::Length(1),
            Constraint::Min(2),
            Constraint::Length(1),
        ])
        .split(inner);

    let tabs = [
        (ServerBrowserTab::Tracks, s.tracks),
        (ServerBrowserTab::Playlists, s.playlists),
        (ServerBrowserTab::Albums, s.albums),
        (ServerBrowserTab::Artists, s.artists),
        (
            ServerBrowserTab::Libraries,
            if matches!(st.server_kind, ServerKind::WebDav | ServerKind::Smb) {
                s.folders
            } else {
                s.libraries_label
            },
        ),
    ];
    let tab_spans: Vec<Span<'static>> = tabs
        .iter()
        .map(|(tab, label)| {
            if *tab == st.tab {
                Span::styled(
                    format!(" [{label}] "),
                    Style::default()
                        .fg(app.theme.accent)
                        .add_modifier(Modifier::BOLD),
                )
            } else {
                Span::styled(format!("  {label}  "), Style::default().fg(app.theme.muted))
            }
        })
        .collect();
    frame.render_widget(Paragraph::new(Line::from(tab_spans)), chunks[0]);

    if app.server_loading {
        frame.render_widget(
            Paragraph::new(s.loading_server_library).style(Style::default().fg(app.theme.muted)),
            chunks[1],
        );
    } else if let Some(ref err) = app.server_error {
        frame.render_widget(
            Paragraph::new(format!("{}: {err}", s.error_label))
                .style(Style::default().fg(app.theme.error))
                .wrap(Wrap { trim: false }),
            chunks[1],
        );
    } else {
        let labels: Vec<String> = match st.tab {
            ServerBrowserTab::Tracks => app
                .server_tracks
                .iter()
                .map(|t| format!("{} — {}", t.title, t.artist))
                .collect(),
            ServerBrowserTab::Playlists => app
                .server_playlists
                .iter()
                .map(|p| p.name.clone())
                .collect(),
            ServerBrowserTab::Albums => app
                .server_albums
                .iter()
                .map(|a| format!("{} — {}", a.title, a.subtitle))
                .collect(),
            ServerBrowserTab::Artists => {
                app.server_artists.iter().map(|a| a.title.clone()).collect()
            }
            ServerBrowserTab::Libraries => app
                .server_libraries
                .iter()
                .map(|l| format!("{} ({})", l.name, l.kind))
                .collect(),
        };
        if labels.is_empty() {
            frame.render_widget(
                Paragraph::new(s.no_items_in_section).style(Style::default().fg(app.theme.muted)),
                chunks[1],
            );
        } else {
            let sel = st.selected.min(labels.len().saturating_sub(1));
            let items: Vec<ListItem> = labels.into_iter().map(ListItem::new).collect();
            let mut state = ListState::default();
            state.select(Some(sel));
            let list = List::new(items)
                .highlight_style(
                    Style::default()
                        .bg(app.theme.highlight_bg)
                        .fg(app.theme.accent)
                        .add_modifier(Modifier::BOLD),
                )
                .highlight_symbol("▸ ");
            frame.render_stateful_widget(list, chunks[1], &mut state);
        }
    }

    frame.render_widget(
        Paragraph::new(s.tui_server_browser_hints).style(Style::default().fg(app.theme.muted)),
        chunks[2],
    );
}

fn render_listening_stats(frame: &mut Frame<'_>, area: Rect, app: &App, st: &StatsModalState) {
    let s = sonata_runtime::i18n::strings(app.config.language);
    let popup = sized_popup(54, 92, 22, area);
    frame.render_widget(Clear, popup);

    let block = Block::default()
        .title(format!(" {} ", s.listening_stats))
        .title_alignment(Alignment::Center)
        .borders(Borders::ALL)
        .border_type(BorderType::Rounded)
        .border_style(Style::default().fg(app.theme.accent))
        .style(Style::default().bg(app.theme.surface).fg(app.theme.fg));
    let inner = block.inner(popup);
    frame.render_widget(block, popup);

    if inner.height < 6 {
        return;
    }

    let chunks = Layout::default()
        .direction(Direction::Vertical)
        .constraints([
            Constraint::Length(1),
            Constraint::Length(2),
            Constraint::Length(1),
            Constraint::Min(2),
            Constraint::Length(1),
        ])
        .split(inner);

    let windows = [
        (StatsWindow::Week, s.stats_week),
        (StatsWindow::Month, s.stats_month),
        (StatsWindow::Year, s.stats_year),
        (StatsWindow::AllTime, s.stats_all_time),
    ];
    let win_spans: Vec<Span<'static>> = windows
        .iter()
        .enumerate()
        .map(|(idx, (w, lbl))| {
            let num = idx + 1;
            if *w == app.stats_window {
                Span::styled(
                    format!(" [{num}:{lbl}] "),
                    Style::default()
                        .fg(app.theme.accent)
                        .add_modifier(Modifier::BOLD),
                )
            } else {
                Span::styled(
                    format!("  {num}:{lbl}  "),
                    Style::default().fg(app.theme.muted),
                )
            }
        })
        .collect();
    frame.render_widget(Paragraph::new(Line::from(win_spans)), chunks[0]);

    let summary = &app.stats_summary;
    let src_text = if summary.source_breakdown.is_empty() {
        "-".to_string()
    } else {
        summary
            .source_breakdown
            .iter()
            .take(5)
            .map(|b| format!("{}:{}", b.source_tag, b.plays))
            .collect::<Vec<_>>()
            .join("  ")
    };
    let kpi_lines = vec![
        Line::from(vec![
            Span::styled(
                format!("{}: ", s.total_plays),
                Style::default().fg(app.theme.muted),
            ),
            Span::styled(
                format!("{}  ", summary.total_plays),
                Style::default()
                    .fg(app.theme.accent)
                    .add_modifier(Modifier::BOLD),
            ),
            Span::styled(
                format!("{}: ", s.listening_time),
                Style::default().fg(app.theme.muted),
            ),
            Span::styled(
                format!("{}{}  ", summary.total_minutes, s.min_short),
                Style::default()
                    .fg(app.theme.fg)
                    .add_modifier(Modifier::BOLD),
            ),
            Span::styled(
                format!("{}: ", s.streak_days),
                Style::default().fg(app.theme.muted),
            ),
            Span::styled(
                format!("{}{}", summary.streak_days, s.day_short),
                Style::default()
                    .fg(app.theme.success)
                    .add_modifier(Modifier::BOLD),
            ),
        ]),
        Line::from(vec![
            Span::styled(
                format!("{}: ", s.sources),
                Style::default().fg(app.theme.muted),
            ),
            Span::styled(src_text, Style::default().fg(app.theme.fg)),
        ]),
    ];
    frame.render_widget(Paragraph::new(kpi_lines), chunks[1]);

    let tabs = [(0, s.top_tracks), (1, s.top_artists), (2, s.top_albums)];
    let tab_spans: Vec<Span<'static>> = tabs
        .iter()
        .map(|(idx, lbl)| {
            if st.tab == *idx {
                Span::styled(
                    format!(" [{lbl}] "),
                    Style::default()
                        .fg(app.theme.highlight_fg)
                        .bg(app.theme.accent)
                        .add_modifier(Modifier::BOLD),
                )
            } else {
                Span::styled(format!("  {lbl}  "), Style::default().fg(app.theme.muted))
            }
        })
        .collect();
    frame.render_widget(Paragraph::new(Line::from(tab_spans)), chunks[2]);

    let rows: Vec<String> = match st.tab {
        1 => summary
            .top_artists
            .iter()
            .enumerate()
            .map(|(i, a)| {
                format!(
                    "{}. {}  ({} {} · {}{})",
                    i + 1,
                    a.artist,
                    a.plays,
                    s.plays_word,
                    a.minutes,
                    s.min_short
                )
            })
            .collect(),
        2 => summary
            .top_albums
            .iter()
            .enumerate()
            .map(|(i, a)| {
                format!(
                    "{}. {} — {}  ({} {} · {}{})",
                    i + 1,
                    a.album,
                    a.artist,
                    a.plays,
                    s.plays_word,
                    a.minutes,
                    s.min_short
                )
            })
            .collect(),
        _ => summary
            .top_tracks
            .iter()
            .enumerate()
            .map(|(i, t)| {
                format!(
                    "{}. {} — {} [{}] ({} {} · {}{})",
                    i + 1,
                    t.title,
                    t.artist,
                    t.source_tag,
                    t.plays,
                    s.plays_word,
                    t.minutes,
                    s.min_short
                )
            })
            .collect(),
    };
    if app.stats_loading {
        frame.render_widget(
            Paragraph::new(s.loading_stats).style(Style::default().fg(app.theme.muted)),
            chunks[3],
        );
    } else if rows.is_empty() {
        frame.render_widget(
            Paragraph::new(s.no_stats_yet).style(Style::default().fg(app.theme.muted)),
            chunks[3],
        );
    } else {
        let sel = st.selected.min(rows.len().saturating_sub(1));
        let items: Vec<ListItem> = rows.into_iter().map(ListItem::new).collect();
        let mut state = ListState::default();
        state.select(Some(sel));
        let list = List::new(items)
            .highlight_style(
                Style::default()
                    .bg(app.theme.highlight_bg)
                    .fg(app.theme.accent)
                    .add_modifier(Modifier::BOLD),
            )
            .highlight_symbol("▸ ");
        frame.render_stateful_widget(list, chunks[3], &mut state);
    }

    frame.render_widget(
        Paragraph::new(s.tui_stats_hints).style(Style::default().fg(app.theme.muted)),
        chunks[4],
    );
}

fn render_lastfm_form(frame: &mut Frame<'_>, area: Rect, app: &App, form: &LastFmFormState) {
    let s = sonata_runtime::i18n::strings(app.config.language);
    let popup = sized_popup(50, 80, 14, area);
    frame.render_widget(Clear, popup);

    let secret_mask = "*".repeat(form.api_secret.chars().count());
    let session_mask = "*".repeat(form.session_key.chars().count());
    let enabled_lbl = if form.enabled { s.enabled } else { s.disabled };
    let rows = [
        (LastFmField::Enabled, s.status_label, enabled_lbl),
        (
            LastFmField::Username,
            s.field_username,
            form.username.as_str(),
        ),
        (LastFmField::ApiKey, s.field_api_key, form.api_key.as_str()),
        (
            LastFmField::ApiSecret,
            s.field_api_secret,
            secret_mask.as_str(),
        ),
        (
            LastFmField::SessionKey,
            s.field_session_key,
            session_mask.as_str(),
        ),
    ];

    let mut lines: Vec<Line<'static>> = Vec::with_capacity(rows.len() + 4);
    for (field, label, val) in rows {
        let active = form.focused == field;
        let cursor = if active && field != LastFmField::Enabled {
            "▏"
        } else {
            ""
        };
        let label_style = if active {
            Style::default()
                .fg(app.theme.accent)
                .add_modifier(Modifier::BOLD)
        } else {
            Style::default().fg(app.theme.muted)
        };
        lines.push(Line::from(vec![
            Span::styled(if active { "▸ " } else { "  " }, label_style),
            Span::styled(format!("{label:<14} "), label_style),
            Span::styled(format!("{val}{cursor}"), Style::default().fg(app.theme.fg)),
        ]));
    }
    if let Some(ref err) = app.scrobble_last_error {
        lines.push(Line::from(""));
        lines.push(Line::from(Span::styled(
            err.clone(),
            Style::default().fg(app.theme.error),
        )));
    }
    lines.push(Line::from(""));
    lines.push(Line::from(Span::styled(
        s.tui_scrobble_form_hints,
        Style::default().fg(app.theme.muted),
    )));

    let p = Paragraph::new(lines).wrap(Wrap { trim: false }).block(
        Block::default()
            .title(format!(" {} ", s.lastfm_scrobbling))
            .title_alignment(Alignment::Center)
            .borders(Borders::ALL)
            .border_type(BorderType::Rounded)
            .border_style(Style::default().fg(app.theme.accent))
            .style(Style::default().bg(app.theme.surface).fg(app.theme.fg)),
    );
    frame.render_widget(p, popup);
}

fn render_listenbrainz_form(
    frame: &mut Frame<'_>,
    area: Rect,
    app: &App,
    form: &ListenBrainzFormState,
) {
    let s = sonata_runtime::i18n::strings(app.config.language);
    let popup = sized_popup(50, 80, 12, area);
    frame.render_widget(Clear, popup);

    let token_mask = "*".repeat(form.token.chars().count());
    let enabled_lbl = if form.enabled { s.enabled } else { s.disabled };
    let rows = [
        (ListenBrainzField::Enabled, s.status_label, enabled_lbl),
        (
            ListenBrainzField::Username,
            s.field_username,
            form.username.as_str(),
        ),
        (
            ListenBrainzField::Token,
            s.field_user_token,
            token_mask.as_str(),
        ),
    ];

    let mut lines: Vec<Line<'static>> = Vec::with_capacity(rows.len() + 4);
    for (field, label, val) in rows {
        let active = form.focused == field;
        let cursor = if active && field != ListenBrainzField::Enabled {
            "▏"
        } else {
            ""
        };
        let label_style = if active {
            Style::default()
                .fg(app.theme.accent)
                .add_modifier(Modifier::BOLD)
        } else {
            Style::default().fg(app.theme.muted)
        };
        lines.push(Line::from(vec![
            Span::styled(if active { "▸ " } else { "  " }, label_style),
            Span::styled(format!("{label:<14} "), label_style),
            Span::styled(format!("{val}{cursor}"), Style::default().fg(app.theme.fg)),
        ]));
    }
    if let Some(ref err) = app.scrobble_last_error {
        lines.push(Line::from(""));
        lines.push(Line::from(Span::styled(
            err.clone(),
            Style::default().fg(app.theme.error),
        )));
    }
    lines.push(Line::from(""));
    lines.push(Line::from(Span::styled(
        s.tui_scrobble_form_hints,
        Style::default().fg(app.theme.muted),
    )));

    let p = Paragraph::new(lines).wrap(Wrap { trim: false }).block(
        Block::default()
            .title(format!(" {} ", s.listenbrainz_scrobbling))
            .title_alignment(Alignment::Center)
            .borders(Borders::ALL)
            .border_type(BorderType::Rounded)
            .border_style(Style::default().fg(app.theme.accent))
            .style(Style::default().bg(app.theme.surface).fg(app.theme.fg)),
    );
    frame.render_widget(p, popup);
}

fn render_connect_manager(frame: &mut Frame<'_>, area: Rect, app: &App, selected: usize) {
    let s = sonata_runtime::i18n::strings(app.config.language);
    let dev_count = app.connect_paired_devices.len().max(1);
    let target_h = (dev_count as u16 + 10).clamp(13, 20).min(area.height);
    let popup = sized_popup(50, 84, target_h, area);
    frame.render_widget(Clear, popup);

    let block = Block::default()
        .title(format!(" {} ", s.sonata_connect))
        .title_alignment(Alignment::Center)
        .borders(Borders::ALL)
        .border_type(BorderType::Rounded)
        .border_style(Style::default().fg(app.theme.accent))
        .style(Style::default().bg(app.theme.surface).fg(app.theme.fg));
    let inner = block.inner(popup);
    frame.render_widget(block, popup);

    if inner.height < 6 {
        return;
    }

    let chunks = Layout::default()
        .direction(Direction::Vertical)
        .constraints([
            Constraint::Length(4),
            Constraint::Min(2),
            Constraint::Length(1),
        ])
        .split(inner);

    let status_txt = if !app.config.connect_enabled {
        s.disabled.to_string()
    } else if let Some(ref err) = app.connect_error {
        format!("{}: {err}", s.error_label)
    } else if let Some(port) = app.connect_http_port {
        format!("{} (HTTP :{port})", s.enabled)
    } else {
        s.enabled.to_string()
    };
    let pin_txt = app.connect_pin.as_deref().unwrap_or("------");
    let info_lines = vec![
        Line::from(vec![
            Span::styled(
                format!("{}: ", s.status_label),
                Style::default().fg(app.theme.muted),
            ),
            Span::styled(
                status_txt,
                Style::default()
                    .fg(if app.connect_handle.is_some() {
                        app.theme.success
                    } else {
                        app.theme.muted
                    })
                    .add_modifier(Modifier::BOLD),
            ),
        ]),
        Line::from(vec![
            Span::styled(
                format!("{}: ", s.connect_device_name),
                Style::default().fg(app.theme.muted),
            ),
            Span::styled(
                app.config.effective_connect_device_name(),
                Style::default()
                    .fg(app.theme.fg)
                    .add_modifier(Modifier::BOLD),
            ),
        ]),
        Line::from(vec![
            Span::styled(
                format!("{}: ", s.pairing_pin),
                Style::default().fg(app.theme.muted),
            ),
            Span::styled(
                pin_txt,
                Style::default()
                    .fg(app.theme.accent)
                    .add_modifier(Modifier::BOLD),
            ),
        ]),
        Line::from(Span::styled(
            format!("── {} ──", s.paired_devices),
            Style::default().fg(app.theme.border),
        )),
    ];
    frame.render_widget(Paragraph::new(info_lines), chunks[0]);

    if app.connect_paired_devices.is_empty() {
        frame.render_widget(
            Paragraph::new(s.no_paired_devices).style(Style::default().fg(app.theme.muted)),
            chunks[1],
        );
    } else {
        let sel = selected.min(app.connect_paired_devices.len().saturating_sub(1));
        let items: Vec<ListItem> = app
            .connect_paired_devices
            .iter()
            .map(|d| ListItem::new(format!("{} ({})", d.device_name, d.device_id)))
            .collect();
        let mut state = ListState::default();
        state.select(Some(sel));
        let list = List::new(items)
            .highlight_style(
                Style::default()
                    .bg(app.theme.highlight_bg)
                    .fg(app.theme.accent)
                    .add_modifier(Modifier::BOLD),
            )
            .highlight_symbol("▸ ");
        frame.render_stateful_widget(list, chunks[1], &mut state);
    }

    frame.render_widget(
        Paragraph::new(s.connect_modal_hints).style(Style::default().fg(app.theme.muted)),
        chunks[2],
    );
}

fn render_connect_pair_prompt(
    frame: &mut Frame<'_>,
    area: Rect,
    app: &App,
    pending: &sonata_runtime::connect::PendingPairRequest,
) {
    let s = sonata_runtime::i18n::strings(app.config.language);
    let popup = sized_popup(46, 68, 9, area);
    frame.render_widget(Clear, popup);

    let block = Block::default()
        .title(format!(" {} ", s.connect_pair_request_title))
        .title_alignment(Alignment::Center)
        .borders(Borders::ALL)
        .border_type(BorderType::Rounded)
        .border_style(Style::default().fg(app.theme.accent))
        .style(Style::default().bg(app.theme.surface).fg(app.theme.fg));
    let inner = block.inner(popup);
    frame.render_widget(block, popup);

    let lines = vec![
        Line::from(Span::styled(
            crate::ui::sanitize_tui_text(&pending.device_name),
            Style::default()
                .fg(app.theme.accent)
                .add_modifier(Modifier::BOLD),
        )),
        Line::from(Span::styled(
            s.connect_pair_request_prompt,
            Style::default().fg(app.theme.fg),
        )),
        Line::from(Span::styled(
            crate::ui::sanitize_tui_text(&pending.device_id),
            Style::default().fg(app.theme.muted),
        )),
        Line::from(""),
        Line::from(Span::styled(
            s.connect_pair_hints,
            Style::default()
                .fg(app.theme.success)
                .add_modifier(Modifier::BOLD),
        )),
    ];
    frame.render_widget(
        Paragraph::new(lines)
            .alignment(Alignment::Center)
            .wrap(Wrap { trim: true }),
        inner,
    );
}

#[cfg(test)]
mod tests {
    use super::{settings_label_width, settings_popup_rect, sized_popup};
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
            settings_label_width(med_popup.width - 2)
                >= "YouTube Music Quality Upgrade".len() as u16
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
        use super::{
            build_settings_entries, SettingValueKind, SETTINGS_ROW_AUDIO_DEVICE,
            SETTINGS_ROW_AUDIO_EXCLUSIVE, SETTINGS_ROW_AUDIO_PIPELINE, SETTINGS_ROW_AUTOMIX,
            SETTINGS_ROW_AUTOMIX_MODELS, SETTINGS_ROW_COUNT, SETTINGS_ROW_EQUALIZER,
            SETTINGS_ROW_NORMALIZATION,
        };
        use sonata_runtime::config::{AppConfig, EqPreset, NormalizationMode};
        use sonata_runtime::i18n::AppLanguage;

        let cfg = AppConfig {
            eq_enabled: true,
            eq_bands_db: EqPreset::BassBoost.bands_db().unwrap(),
            normalization_mode: NormalizationMode::Dynamic,
            audio_device: "pipewire".to_string(),
            audio_exclusive: true,
            ..Default::default()
        };
        let (mut app, _srx, _arx) = crate::app::App::new_for_test(cfg);
        app.audio_pipeline.device_fallback_active = true;
        app.audio_pipeline.exclusive_supported = false;

        let entries = build_settings_entries(&app);
        assert_eq!(entries.len(), SETTINGS_ROW_COUNT);
        let s = sonata_runtime::i18n::strings(AppLanguage::En);
        assert_eq!(entries[SETTINGS_ROW_AUTOMIX].label, s.automix);
        assert_eq!(
            entries[SETTINGS_ROW_AUTOMIX_MODELS].label,
            s.automix_models_label
        );
        assert_eq!(entries[SETTINGS_ROW_NORMALIZATION].label, s.normalization);
        assert_eq!(entries[SETTINGS_ROW_EQUALIZER].label, s.equalizer_title);
        assert_eq!(entries[SETTINGS_ROW_AUDIO_DEVICE].label, s.output_device);
        assert_eq!(
            entries[SETTINGS_ROW_AUDIO_DEVICE].description,
            s.output_device_fallback_notice
        );
        assert_eq!(
            entries[SETTINGS_ROW_AUDIO_EXCLUSIVE].label,
            s.exclusive_mode
        );
        assert_eq!(
            entries[SETTINGS_ROW_AUDIO_EXCLUSIVE].description,
            s.exclusive_unsupported_notice
        );
        assert!(matches!(
            &entries[SETTINGS_ROW_AUDIO_EXCLUSIVE].value,
            SettingValueKind::Text(txt) if txt.contains(s.enabled) && txt.contains(s.output_shared)
        ));
        assert_eq!(
            entries[SETTINGS_ROW_AUDIO_PIPELINE].label,
            s.audio_pipeline_title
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
        term.draw(|f| super::render(f, f.area(), &app))
            .expect("draw eq");
        let screen: String = (0..30)
            .map(|y| {
                (0..90)
                    .map(|x| term.backend().buffer()[(x, y)].symbol())
                    .collect::<String>()
            })
            .collect::<Vec<_>>()
            .join("\n");
        assert!(screen.contains("5-Band Equalizer"));
        assert!(screen.contains("Bass Boost"));
        assert!(screen.contains("-4.5 dB"));
        for lbl in EQ_BAND_LABELS {
            assert!(screen.contains(lbl), "missing band label {lbl}");
        }

        // Tiny terminal does not panic.
        let mut tiny_term = Terminal::new(TestBackend::new(28, 8)).expect("tiny terminal");
        tiny_term
            .draw(|f| super::render(f, f.area(), &app))
            .expect("draw tiny eq");

        // Help modal documents 'A' for Equalizer and 'I' for Audio Pipeline.
        app.modal = crate::app::ActiveModal::Help;
        term.draw(|f| super::render(f, f.area(), &app))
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
        assert!(help_screen.contains("5-Band Equalizer"));
        assert!(help_screen.contains("Signal Path:"));
        assert!(help_screen.contains("Audio Pipeline (Stats for Nerds)"));
    }

    #[tokio::test]
    async fn audio_pipeline_modal_renders_four_stages_for_bit_transparent_and_dsp_modes() {
        use ratatui::backend::TestBackend;
        use ratatui::Terminal;
        use sonata_runtime::config::{AppConfig, EqPreset, NormalizationMode};
        use sonata_runtime::player::{AudioOutputDevice, AudioPipelineTelemetry};

        let render_screen = |app: &crate::app::App, w: u16, h: u16| -> String {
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
        app.audio_devices = vec![AudioOutputDevice {
            name: "alsa/hw:CARD=DAC,DEV=0".to_string(),
            description: "USB Hi-Fi DAC".to_string(),
        }];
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
        };
        app.modal = crate::app::ActiveModal::AudioPipeline;

        let bt_screen = render_screen(&app, 96, 32);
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

        // Case 2: Active DSP + Shared + Resampled + VBR + Fallback + Exclusive Unsupported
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
            audio_exclusive: true,
            exclusive_supported: false,
        };
        let dsp_screen = render_screen(&app, 96, 32);
        assert!(dsp_screen.contains("Active DSP"));
        assert!(dsp_screen.contains("Shared"));
        assert!(dsp_screen.contains("Live Stream"));
        assert!(dsp_screen.contains("OPUS · VBR"));
        assert!(dsp_screen.contains("5-Band EQ (Bass Boost)"));
        assert!(dsp_screen.contains("Dynamic Loudnorm"));
        assert!(dsp_screen.contains("Speed (1.25x)"));
        assert!(dsp_screen.contains("Resampled (44.1 kHz → 48 kHz)"));
        assert!(dsp_screen.contains("Selected output device is unavailable"));
        assert!(dsp_screen.contains("Exclusive mode requires a direct ALSA"));

        // Tiny terminal does not panic.
        let _ = render_screen(&app, 28, 8);
    }

    #[tokio::test]
    async fn equalizer_modal_renders_custom_presets_save_prompt_and_device_auto_eq() {
        use ratatui::backend::TestBackend;
        use ratatui::Terminal;
        use sonata_runtime::config::AppConfig;

        let render_eq = |app: &crate::app::App, w: u16, h: u16| -> String {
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
            eq_bands_db: [2.0, 0.5, 0.0, -0.5, 1.0],
            device_auto_eq_enabled: true,
            ..Default::default()
        };
        cfg.upsert_custom_eq_preset("Warm Studio", cfg.eq_bands_db)
            .expect("custom preset");
        assert!(cfg.set_device_eq_profile("auto", Some("Warm Studio")));

        let (mut app, _srx, _arx) = crate::app::App::new_for_test(cfg);
        app.active_eq_preset = Some("Warm Studio".to_string());
        app.modal = crate::app::ActiveModal::Equalizer { selected_band: 0 };

        let screen = render_eq(&app, 92, 32);
        assert!(screen.contains("Custom Presets"));
        assert!(screen.contains("[Warm Studio]"));
        assert!(screen.contains("Auto-EQ per Device"));
        assert!(screen.contains("Device Preset"));
        assert!(screen.contains("Warm Studio"));
        assert!(screen.contains("s: Save  d/Del: Delete  a: Auto-EQ  b: Bind Device"));

        app.eq_save_input = Some("Night Mix".to_string());
        let save_screen = render_eq(&app, 92, 32);
        assert!(save_screen.contains("Save custom preset name:"));
        assert!(save_screen.contains("> Night Mix"));
        assert!(save_screen.contains("Enter: Save Preset  Esc: Cancel"));

        let _ = render_eq(&app, 28, 8);
    }

    #[test]
    fn help_lines_include_localized_lyrics_offset_shortcut() {
        use sonata_runtime::i18n::{strings, AppLanguage};

        for lang in [AppLanguage::En, AppLanguage::Tr, AppLanguage::Ru] {
            let s = strings(lang);
            let lines = super::localized_help_lines(lang);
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

        let render_screen = |app: &crate::app::App, w: u16, h: u16| -> String {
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
        let screen = render_screen(&app, 84, 24);
        assert!(screen.contains(s.personal_playlists));
        assert!(screen.contains(s.tui_import_playlist_prompt));
        assert!(screen.contains("> /tmp/test-list.m3u8"));
        assert!(screen.contains(s.tui_import_playlist_hint));

        let _ = render_screen(&app, 28, 8);
    }
}
