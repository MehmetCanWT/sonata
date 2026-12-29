//! General, theme, playlist, local-music, text-input, and help modal renderers.
//!
//! 1. **Appearance & Notices**: Renders the image-protocol warning and theme picker popups.
//! 2. **Library & Playlist Dialogs**: Renders Spotify/file playlist import, add-to-playlist, create/rename playlist, and local music folder manager.
//! 3. **Text Prompt & Help**: Renders generic single-line text input and localized keybindings help.

use super::sized_popup;
use crate::app::{App, ModalButtonAction, TuiPlaylistAddTarget};
use crate::theme_tui::to_ratatui_color;
use crate::ui::sanitize_tui_text;
use ratatui::layout::{Alignment, Constraint, Direction, Layout, Rect};
use ratatui::style::{Modifier, Style};
use ratatui::text::{Line, Span};
use ratatui::widgets::{
    Block, BorderType, Borders, Clear, List, ListItem, ListState, Paragraph, Wrap,
};
use ratatui::Frame;
use sonata_runtime::config::AppConfig;

pub(super) fn render_image_warning(
    frame: &mut Frame<'_>,
    area: Rect,
    app: &mut App,
    selected: usize,
) {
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
    super::begin_modal_mouse(frame, popup, app);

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
    let actions = [
        ModalButtonAction::ImageOkay,
        ModalButtonAction::ImageDontShow,
        ModalButtonAction::ImageExit,
    ];
    let mut span_items: Vec<(u16, Option<ModalButtonAction>)> = Vec::with_capacity(6);
    let spans: Vec<Span> = labels
        .iter()
        .enumerate()
        .flat_map(|(i, label)| {
            let style = if i == selected {
                Style::default()
                    .bg(app.theme.accent)
                    .fg(crate::theme_tui::contrast_fg_on(
                        app.theme.accent,
                        app.theme.bg,
                    ))
                    .add_modifier(Modifier::BOLD)
            } else {
                Style::default().bg(app.theme.highlight_bg).fg(app.theme.fg)
            };
            let btn_span = Span::styled(*label, style);
            let gap_span = Span::raw("  ");
            span_items.push((btn_span.width() as u16, Some(actions[i])));
            span_items.push((gap_span.width() as u16, None));
            vec![btn_span, gap_span]
        })
        .collect();
    super::record_span_rects(
        chunks[1],
        true,
        &span_items,
        &mut app.ui_rects.modal.buttons,
    );

    let btns = Paragraph::new(Line::from(spans))
        .alignment(Alignment::Center)
        .wrap(Wrap { trim: true });
    frame.render_widget(btns, chunks[1]);
}

pub(super) fn render_theme_picker(
    frame: &mut Frame<'_>,
    area: Rect,
    app: &mut App,
    selected: usize,
) {
    let s = sonata_runtime::i18n::strings(app.config.language);
    let target_h = (app.themes.len() as u16 + 4).clamp(8, 18);
    let popup = sized_popup(36, 72, target_h, area);
    frame.render_widget(Clear, popup);

    let item_count = app.themes.len();
    let items: Vec<ListItem> = app
        .themes
        .iter()
        .map(|t| {
            let display =
                sonata_runtime::i18n::display_theme_name(app.config.language, &t.name).into_owned();
            ListItem::new(Line::from(vec![
                Span::styled(
                    format!(" {} ", crate::ui::icons::BRAND_BAR),
                    Style::default().fg(to_ratatui_color(t.accent)),
                ),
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
    let block = Block::default()
        .title(title)
        .title_alignment(Alignment::Center)
        .borders(Borders::ALL)
        .border_type(BorderType::Rounded)
        .border_style(Style::default().fg(app.theme.accent))
        .style(Style::default().bg(app.theme.surface).fg(app.theme.fg));
    let inner = block.inner(popup);
    let list = List::new(items).block(block).highlight_style(
        Style::default()
            .bg(app.theme.highlight_bg)
            .fg(app.theme.highlight_fg)
            .add_modifier(Modifier::BOLD),
    );

    let mut state = ListState::default();
    state.select(Some(selected));
    frame.render_stateful_widget(list, popup, &mut state);
    super::begin_modal_mouse(frame, popup, app);
    super::record_list_rows(
        inner,
        state.offset(),
        item_count,
        &mut app.ui_rects.modal.rows,
    );
}

pub(super) fn render_spotify_import(frame: &mut Frame<'_>, area: Rect, app: &mut App, input: &str) {
    let s = sonata_runtime::i18n::strings(app.config.language);
    let popup = sized_popup(40, 68, 8, area);
    frame.render_widget(Clear, popup);

    let safe_input = sanitize_tui_text(input);
    let text = format!(
        "{}\n\n> {safe_input}▏\n\nEnter: {}   Esc: {}",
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
    super::begin_modal_mouse(frame, popup, app);
}

pub(super) fn render_import_playlist(
    frame: &mut Frame<'_>,
    area: Rect,
    app: &mut App,
    input: &str,
) {
    let s = sonata_runtime::i18n::strings(app.config.language);
    let popup = sized_popup(44, 76, 8, area);
    frame.render_widget(Clear, popup);

    let safe_input = sanitize_tui_text(input);
    let text = format!(
        "{}\n\n> {safe_input}▏\n\n{}",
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
    super::begin_modal_mouse(frame, popup, app);
}

pub(super) fn render_add_to_playlist(
    frame: &mut Frame<'_>,
    area: Rect,
    app: &mut App,
    selected: usize,
) {
    let s = sonata_runtime::i18n::strings(app.config.language);
    let targets = app.playlist_add_targets_for_selected();
    let target_h = (targets.len() as u16 + 4).clamp(8, 16);
    let popup = sized_popup(42, 68, target_h, area);
    frame.render_widget(Clear, popup);

    let item_count = targets.len();
    let items: Vec<ListItem> = targets
        .iter()
        .map(|target| match target {
            TuiPlaylistAddTarget::Personal(ppl) => ListItem::new(Line::from(vec![
                Span::styled(
                    format!(" {} [{}] ", crate::ui::icons::PERSONAL_PL, s.personal_tag),
                    Style::default().fg(app.theme.accent),
                ),
                Span::styled(
                    sanitize_tui_text(&ppl.name),
                    Style::default().fg(app.theme.fg),
                ),
            ])),
            TuiPlaylistAddTarget::Ytm(p) => ListItem::new(Line::from(vec![
                Span::styled(
                    format!(" + [{:<3}]      ", p.source.short_tag()),
                    Style::default().fg(app.theme.muted),
                ),
                Span::styled(
                    sanitize_tui_text(&p.name),
                    Style::default().fg(app.theme.fg),
                ),
            ])),
        })
        .collect();

    let block = Block::default()
        .title(s.tui_add_to_playlist_title)
        .title_alignment(Alignment::Center)
        .borders(Borders::ALL)
        .border_type(BorderType::Rounded)
        .border_style(Style::default().fg(app.theme.accent))
        .style(Style::default().bg(app.theme.surface).fg(app.theme.fg));
    let inner = block.inner(popup);
    let list = List::new(items).block(block).highlight_style(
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
    super::begin_modal_mouse(frame, popup, app);
    super::record_list_rows(
        inner,
        state.offset(),
        item_count,
        &mut app.ui_rects.modal.rows,
    );
}

pub(super) fn render_create_playlist(
    frame: &mut Frame<'_>,
    area: Rect,
    app: &mut App,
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
    let switch_hint = if !app.config.personal_only_mode && app.catalog.is_active_signed_in() {
        format!("   Tab: {}", s.switch_label)
    } else {
        String::new()
    };
    let safe_input = sanitize_tui_text(input);
    let text = format!(
        "[{}] {}:\n\n> {safe_input}▏\n\nEnter: {}   Esc: {}{}",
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
    super::begin_modal_mouse(frame, popup, app);
}

pub(super) fn render_rename_personal_playlist(
    frame: &mut Frame<'_>,
    area: Rect,
    app: &mut App,
    input: &str,
) {
    let s = sonata_runtime::i18n::strings(app.config.language);
    let popup = sized_popup(42, 64, 8, area);
    frame.render_widget(Clear, popup);

    let safe_input = sanitize_tui_text(input);
    let text = format!(
        "{}:\n\n> {safe_input}▏\n\nEnter: {}   Esc: {}",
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
    super::begin_modal_mouse(frame, popup, app);
}

pub(super) fn render_local_music_manager(
    frame: &mut Frame<'_>,
    area: Rect,
    app: &mut App,
    selected: usize,
) {
    let s = sonata_runtime::i18n::strings(app.config.language);
    let dirs = app.config.effective_local_music_dirs();
    let target_h = (dirs.len() as u16 + 8).clamp(11, 19).min(area.height);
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
    super::begin_modal_mouse(frame, popup, app);

    if inner.height < 5 {
        return;
    }

    let chunks = Layout::default()
        .direction(Direction::Vertical)
        .constraints([
            Constraint::Min(2),
            Constraint::Length(1),
            Constraint::Length(2),
        ])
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
            .map(|dir| {
                ListItem::new(format!(
                    "{} {}",
                    crate::ui::icons::LOCAL_FOLDER,
                    dir.to_string_lossy()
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
        super::record_list_rows(
            chunks[0],
            state.offset(),
            dirs.len(),
            &mut app.ui_rects.modal.rows,
        );
    }

    let toggle_lbl = if app.config.local_music_enabled {
        s.enabled
    } else {
        s.disabled
    };
    super::render_modal_button_bar(
        frame,
        chunks[1],
        app,
        &[
            (
                toggle_lbl,
                ModalButtonAction::LocalToggle,
                app.config.local_music_enabled,
            ),
            ("+", ModalButtonAction::LocalAdd, false),
            ("R", ModalButtonAction::LocalScan, false),
            (s.delete, ModalButtonAction::LocalRemove, false),
        ],
    );

    let hint = Paragraph::new(s.tui_local_hints)
        .style(Style::default().fg(app.theme.muted))
        .wrap(Wrap { trim: false });
    frame.render_widget(hint, chunks[2]);
}

pub(super) fn render_text_input(
    frame: &mut Frame<'_>,
    area: Rect,
    app: &mut App,
    title: &str,
    prompt: &str,
    buf: &str,
) {
    let s = sonata_runtime::i18n::strings(app.config.language);
    let popup = sized_popup(42, 72, 8, area);
    frame.render_widget(Clear, popup);

    let safe_title = sanitize_tui_text(title);
    let safe_prompt = sanitize_tui_text(prompt);
    let safe_buf = sanitize_tui_text(buf);
    let text = format!(
        "{safe_prompt}\n\n> {safe_buf}▏\n\nEnter: {}   Esc: {}",
        s.save, s.cancel
    );
    let p = Paragraph::new(text).wrap(Wrap { trim: false }).block(
        Block::default()
            .title(format!(" {safe_title} "))
            .title_alignment(Alignment::Center)
            .borders(Borders::ALL)
            .border_type(BorderType::Rounded)
            .border_style(Style::default().fg(app.theme.accent))
            .style(Style::default().bg(app.theme.surface).fg(app.theme.fg)),
    );
    frame.render_widget(p, popup);
    super::begin_modal_mouse(frame, popup, app);
}

pub(super) fn localized_help_lines(lang: sonata_runtime::i18n::AppLanguage) -> Vec<String> {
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

pub(super) fn render_help(frame: &mut Frame<'_>, area: Rect, app: &mut App) {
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
    super::begin_modal_mouse(frame, popup, app);
}

pub(super) fn render_provider_accounts(
    frame: &mut Frame<'_>,
    area: Rect,
    app: &mut App,
    selected: usize,
) {
    let s = sonata_runtime::i18n::strings(app.config.language);
    let state = app.catalog.active_provider_state(app.ytm_profile.clone());
    let providers = [
        (
            sonata_core::providers::CatalogProvider::YouTubeMusic,
            "▸",
            ratatui::style::Color::Rgb(255, 0, 51),
        ),
        (
            sonata_core::providers::CatalogProvider::Deezer,
            "◈",
            ratatui::style::Color::Rgb(162, 56, 255),
        ),
        (
            sonata_core::providers::CatalogProvider::Tidal,
            "◆",
            ratatui::style::Color::Rgb(6, 182, 212),
        ),
        (
            sonata_core::providers::CatalogProvider::Qobuz,
            "◎",
            ratatui::style::Color::Rgb(59, 130, 246),
        ),
    ];

    let has_tidal_code = app.tidal_device_auth.is_some();
    let target_h = if has_tidal_code { 14 } else { 11 };
    let popup = sized_popup(48, 82, target_h, area);
    frame.render_widget(Clear, popup);

    let block = Block::default()
        .title(format!(" {} ", s.provider_accounts))
        .title_alignment(Alignment::Center)
        .borders(Borders::ALL)
        .border_type(BorderType::Rounded)
        .border_style(Style::default().fg(app.theme.accent))
        .style(Style::default().bg(app.theme.surface).fg(app.theme.fg));
    let inner = block.inner(popup);
    frame.render_widget(block, popup);
    super::begin_modal_mouse(frame, popup, app);

    if inner.height < 4 || inner.width < 12 {
        return;
    }

    let sel = selected.min(providers.len() - 1);
    let mut lines: Vec<Line<'_>> = Vec::new();
    for (idx, (prov, icon, brand_color)) in providers.iter().enumerate() {
        let is_selected = idx == sel;
        let is_active = state.active_provider == *prov;
        let acct = state.accounts.iter().find(|a| a.provider == *prov);
        let signed_in = acct.is_some_and(|a| a.signed_in);
        let acct_text = if signed_in {
            acct.and_then(|a| a.profile.as_ref())
                .map(|p| p.name.clone())
                .unwrap_or_else(|| s.connected_label.to_string())
        } else {
            s.provider_not_signed_in.to_string()
        };
        let row_bg = if is_selected {
            app.theme.highlight_bg
        } else {
            app.theme.surface
        };
        let spans = vec![
            Span::styled(
                if is_selected { "▸ " } else { "  " },
                Style::default().bg(row_bg).fg(app.theme.accent),
            ),
            Span::styled(
                format!("{icon} "),
                Style::default()
                    .bg(row_bg)
                    .fg(*brand_color)
                    .add_modifier(Modifier::BOLD),
            ),
            Span::styled(
                format!("{:<15}", prov.display_name()),
                Style::default()
                    .bg(row_bg)
                    .fg(if is_selected {
                        app.theme.highlight_fg
                    } else {
                        app.theme.fg
                    })
                    .add_modifier(if is_selected {
                        Modifier::BOLD
                    } else {
                        Modifier::empty()
                    }),
            ),
            Span::styled(
                if is_active {
                    format!("{:<10}", s.provider_active_badge)
                } else {
                    "          ".to_string()
                },
                Style::default()
                    .bg(row_bg)
                    .fg(app.theme.success)
                    .add_modifier(Modifier::BOLD),
            ),
            Span::styled(
                acct_text,
                Style::default().bg(row_bg).fg(if signed_in {
                    app.theme.fg
                } else {
                    app.theme.muted
                }),
            ),
        ];
        if inner.y + (idx as u16) < inner.y + inner.height {
            app.ui_rects.modal.rows.push((
                Rect {
                    x: inner.x,
                    y: inner.y + idx as u16,
                    width: inner.width,
                    height: 1,
                },
                idx,
            ));
        }
        lines.push(Line::from(spans));
    }

    lines.push(Line::raw(""));
    if let Some(ref auth) = app.tidal_device_auth {
        lines.push(Line::from(vec![
            Span::styled(
                format!("{}: ", s.provider_tidal_code),
                Style::default()
                    .fg(app.theme.accent)
                    .add_modifier(Modifier::BOLD),
            ),
            Span::styled(
                auth.user_code.clone(),
                Style::default()
                    .fg(app.theme.fg)
                    .add_modifier(Modifier::BOLD),
            ),
            Span::styled(
                format!("  {}", auth.verification_uri_complete),
                Style::default().fg(app.theme.muted),
            ),
        ]));
        lines.push(Line::from(Span::styled(
            s.provider_tidal_poll_hint,
            Style::default().fg(app.theme.muted),
        )));
    }
    lines.push(Line::from(Span::styled(
        s.provider_accounts_hints,
        Style::default().fg(app.theme.muted),
    )));

    frame.render_widget(Paragraph::new(lines).wrap(Wrap { trim: false }), inner);
}

pub(super) fn render_lyrics_providers(
    frame: &mut Frame<'_>,
    area: Rect,
    app: &mut App,
    selected: usize,
) {
    let s = sonata_runtime::i18n::strings(app.config.language);
    let count = app.lyrics_providers.len();
    let target_h = (count as u16 + 6).clamp(7, 18);
    let popup = sized_popup(42, 66, target_h, area);
    frame.render_widget(Clear, popup);

    let block = Block::default()
        .title(format!(" {} ", s.lyrics_source))
        .title_alignment(Alignment::Center)
        .borders(Borders::ALL)
        .border_type(BorderType::Rounded)
        .border_style(Style::default().fg(app.theme.accent))
        .style(Style::default().bg(app.theme.surface).fg(app.theme.fg));
    let inner = block.inner(popup);
    frame.render_widget(block, popup);
    super::begin_modal_mouse(frame, popup, app);

    if inner.height < 3 || inner.width < 12 {
        return;
    }

    let mut lines: Vec<Line<'_>> = Vec::new();
    if count == 0 {
        lines.push(Line::from(Span::styled(
            s.no_lyrics_found,
            Style::default().fg(app.theme.muted),
        )));
    } else {
        let sel = selected.min(count - 1);
        for (idx, prov) in app.lyrics_providers.iter().enumerate() {
            let is_sel = idx == sel;
            let is_active = app
                .active_lyrics_provider_id
                .as_deref()
                .is_some_and(|id| id.eq_ignore_ascii_case(&prov.provider_id));
            let sync_badge = match prov.sync_kind {
                sonata_core::lyrics::LyricsSyncKind::WordSynced => s.lyrics_sync_word,
                sonata_core::lyrics::LyricsSyncKind::LineSynced => s.lyrics_sync_line,
                sonata_core::lyrics::LyricsSyncKind::Plain => s.lyrics_sync_plain,
            };
            let bg = if is_sel {
                app.theme.highlight_bg
            } else {
                app.theme.surface
            };
            lines.push(Line::from(vec![
                Span::styled(
                    if is_sel { "▸ " } else { "  " },
                    Style::default().bg(bg).fg(app.theme.accent),
                ),
                Span::styled(
                    format!("{}. ", idx + 1),
                    Style::default().bg(bg).fg(app.theme.muted),
                ),
                Span::styled(
                    format!("{:<16}", prov.provider_name),
                    Style::default()
                        .bg(bg)
                        .fg(if is_sel {
                            app.theme.highlight_fg
                        } else {
                            app.theme.fg
                        })
                        .add_modifier(if is_sel {
                            Modifier::BOLD
                        } else {
                            Modifier::empty()
                        }),
                ),
                Span::styled(
                    format!("{sync_badge:<8}"),
                    Style::default().bg(bg).fg(app.theme.accent),
                ),
                Span::styled(
                    if is_active { "●" } else { " " },
                    Style::default()
                        .bg(bg)
                        .fg(app.theme.success)
                        .add_modifier(Modifier::BOLD),
                ),
            ]));
            if inner.y + (idx as u16) < inner.y + inner.height {
                app.ui_rects.modal.rows.push((
                    Rect {
                        x: inner.x,
                        y: inner.y + idx as u16,
                        width: inner.width,
                        height: 1,
                    },
                    idx,
                ));
            }
        }
    }
    lines.push(Line::raw(""));
    lines.push(Line::from(Span::styled(
        s.lyrics_source_hint,
        Style::default().fg(app.theme.muted),
    )));
    frame.render_widget(Paragraph::new(lines).wrap(Wrap { trim: false }), inner);
}

pub(super) fn render_personal_mixes(
    frame: &mut Frame<'_>,
    area: Rect,
    app: &mut App,
    selected: usize,
    open_mix_idx: Option<usize>,
    track_cursor: usize,
) {
    let s = sonata_runtime::i18n::strings(app.config.language);
    let popup = sized_popup(48, 86, 20, area);
    frame.render_widget(Clear, popup);

    let title = match open_mix_idx.and_then(|idx| app.personal_mixes.get(idx)) {
        Some(mix) => format!(" {} ", sanitize_tui_text(&mix.title)),
        None => s.tui_mixes_modal_title.to_string(),
    };
    let block = Block::default()
        .title(title)
        .title_alignment(Alignment::Center)
        .borders(Borders::ALL)
        .border_type(BorderType::Rounded)
        .border_style(Style::default().fg(app.theme.accent))
        .style(Style::default().bg(app.theme.surface).fg(app.theme.fg));
    let inner = block.inner(popup);
    frame.render_widget(block, popup);
    super::begin_modal_mouse(frame, popup, app);

    if inner.height < 3 || inner.width < 12 {
        return;
    }

    let chunks = Layout::default()
        .direction(Direction::Vertical)
        .constraints([Constraint::Min(2), Constraint::Length(1)])
        .split(inner);

    if app.personal_mixes.is_empty() {
        frame.render_widget(
            Paragraph::new(s.tui_mixes_empty)
                .wrap(Wrap { trim: true })
                .alignment(Alignment::Center)
                .style(Style::default().fg(app.theme.muted)),
            chunks[0],
        );
        frame.render_widget(
            Paragraph::new(s.tui_mixes_hints)
                .alignment(Alignment::Center)
                .style(Style::default().fg(app.theme.muted)),
            chunks[1],
        );
        return;
    }

    if let Some(mix) = open_mix_idx.and_then(|idx| app.personal_mixes.get(idx)) {
        let items: Vec<ListItem<'_>> = mix
            .tracks
            .iter()
            .enumerate()
            .map(|(i, item)| {
                let prefix = if i == track_cursor { "▸ " } else { "  " };
                let text = format!(
                    "{prefix}{} — {}",
                    sanitize_tui_text(&item.track.title),
                    sanitize_tui_text(&item.track.artist)
                );
                let style = if i == track_cursor {
                    Style::default()
                        .bg(app.theme.highlight_bg)
                        .fg(app.theme.accent)
                        .add_modifier(Modifier::BOLD)
                } else {
                    Style::default().fg(app.theme.fg)
                };
                ListItem::new(text).style(style)
            })
            .collect();
        let mut state = ListState::default();
        if !items.is_empty() {
            state.select(Some(track_cursor.min(items.len() - 1)));
        }
        frame.render_stateful_widget(List::new(items), chunks[0], &mut state);
        frame.render_widget(
            Paragraph::new(s.tui_mixes_tracks_hints)
                .alignment(Alignment::Center)
                .style(Style::default().fg(app.theme.muted)),
            chunks[1],
        );
    } else {
        let items: Vec<ListItem<'_>> = app
            .personal_mixes
            .iter()
            .enumerate()
            .map(|(i, mix)| {
                let prefix = if i == selected { "▸ " } else { "  " };
                let clap_tag = if mix.used_clap_count > 0 {
                    " · CLAP"
                } else {
                    ""
                };
                let text = format!(
                    "{prefix}{} ({}{}){}",
                    sanitize_tui_text(&mix.title),
                    mix.tracks.len(),
                    clap_tag,
                    if mix.subtitle.trim().is_empty() {
                        String::new()
                    } else {
                        format!(" — {}", sanitize_tui_text(&mix.subtitle))
                    }
                );
                let style = if i == selected {
                    Style::default()
                        .bg(app.theme.highlight_bg)
                        .fg(app.theme.accent)
                        .add_modifier(Modifier::BOLD)
                } else {
                    Style::default().fg(app.theme.fg)
                };
                ListItem::new(text).style(style)
            })
            .collect();
        let mut state = ListState::default();
        state.select(Some(selected.min(items.len() - 1)));
        frame.render_stateful_widget(List::new(items), chunks[0], &mut state);
        frame.render_widget(
            Paragraph::new(s.tui_mixes_hints)
                .alignment(Alignment::Center)
                .style(Style::default().fg(app.theme.muted)),
            chunks[1],
        );
    }
}
