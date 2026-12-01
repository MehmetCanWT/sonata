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
use ratatui::style::{Color, Modifier, Style};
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
                    .fg(match app.theme.bg {
                        Color::Reset => Color::Black,
                        c => c,
                    })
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
                    format!(" ★ [{}] ", s.personal_tag),
                    Style::default().fg(app.theme.accent),
                ),
                Span::styled(
                    sanitize_tui_text(&ppl.name),
                    Style::default().fg(app.theme.fg),
                ),
            ])),
            TuiPlaylistAddTarget::Ytm(p) => ListItem::new(Line::from(vec![
                Span::styled(" + [YTM]      ", Style::default().fg(app.theme.muted)),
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
    let switch_hint = if !app.config.personal_only_mode && app.ytm.is_authenticated() {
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
            ("↻", ModalButtonAction::LocalScan, false),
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
