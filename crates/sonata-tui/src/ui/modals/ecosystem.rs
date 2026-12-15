//! Listening statistics, scrobbling forms, and Sonata Connect modal renderers.
//!
//! 1. **Listening Stats (`render_listening_stats`)**: Displays windowed play KPIs, source breakdowns, and top tracks/artists/albums.
//! 2. **Scrobbling Forms (`render_lastfm_form`, `render_listenbrainz_form`)**: Shared form renderer for Last.fm and ListenBrainz credentials.
//! 3. **Sonata Connect (`render_connect_manager`, `render_connect_pair_prompt`)**: Renders paired devices, PIN/port status, and incoming pairing prompts.

use super::sized_popup;
use crate::app::{
    App, LastFmField, LastFmFormState, ListenBrainzField, ListenBrainzFormState, ModalButtonAction,
    StatsModalState,
};
use crate::ui::sanitize_tui_text;
use ratatui::layout::{Alignment, Constraint, Direction, Layout, Rect};
use ratatui::style::{Modifier, Style};
use ratatui::text::{Line, Span};
use ratatui::widgets::{
    Block, BorderType, Borders, Clear, List, ListItem, ListState, Paragraph, Wrap,
};
use ratatui::Frame;
use sonata_core::stats::StatsWindow;

pub(super) fn render_listening_stats(
    frame: &mut Frame<'_>,
    area: Rect,
    app: &mut App,
    st: &StatsModalState,
) {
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
    super::begin_modal_mouse(frame, popup, app);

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
    let mut win_items: Vec<(u16, Option<usize>)> = Vec::with_capacity(windows.len());
    let win_spans: Vec<Span<'static>> = windows
        .iter()
        .enumerate()
        .map(|(idx, (w, lbl))| {
            let num = idx + 1;
            let sp = if *w == app.stats_window {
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
            };
            win_items.push((sp.width() as u16, Some(idx)));
            sp
        })
        .collect();
    super::record_span_rects(chunks[0], false, &win_items, &mut app.ui_rects.modal.tabs);
    frame.render_widget(Paragraph::new(Line::from(win_spans)), chunks[0]);

    let summary = &app.stats_summary;
    let format_source_tag = |tag: &str| -> String {
        match tag.trim().to_ascii_uppercase().as_str() {
            "DZR" => "Deezer".to_string(),
            "TDL" => "Tidal".to_string(),
            "QBZ" => "Qobuz".to_string(),
            "YTM" => "YouTube Music".to_string(),
            "SPF" => "Spotify".to_string(),
            "LOC" => s.local.to_string(),
            "JFN" => "Jellyfin".to_string(),
            "SUB" => "Subsonic".to_string(),
            "SMB" => "SMB".to_string(),
            "DAV" => "WebDAV".to_string(),
            other => sanitize_tui_text(other),
        }
    };
    let src_text = if summary.source_breakdown.is_empty() {
        "-".to_string()
    } else {
        summary
            .source_breakdown
            .iter()
            .take(5)
            .map(|b| format!("{}:{}", format_source_tag(&b.source_tag), b.plays))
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
    let mut subtab_items: Vec<(u16, Option<usize>)> = Vec::with_capacity(tabs.len());
    let tab_spans: Vec<Span<'static>> = tabs
        .iter()
        .map(|(idx, lbl)| {
            let sp = if st.tab == *idx {
                Span::styled(
                    format!(" [{lbl}] "),
                    Style::default()
                        .fg(app.theme.highlight_fg)
                        .bg(app.theme.accent)
                        .add_modifier(Modifier::BOLD),
                )
            } else {
                Span::styled(format!("  {lbl}  "), Style::default().fg(app.theme.muted))
            };
            subtab_items.push((sp.width() as u16, Some(*idx)));
            sp
        })
        .collect();
    super::record_span_rects(
        chunks[2],
        false,
        &subtab_items,
        &mut app.ui_rects.modal.subtabs,
    );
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
                    sanitize_tui_text(&a.artist),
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
                    sanitize_tui_text(&a.album),
                    sanitize_tui_text(&a.artist),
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
                    sanitize_tui_text(&t.title),
                    sanitize_tui_text(&t.artist),
                    format_source_tag(&t.source_tag),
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
        let row_count = rows.len();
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
        super::record_list_rows(
            chunks[3],
            state.offset(),
            row_count,
            &mut app.ui_rects.modal.rows,
        );
    }

    super::record_left_text_action(
        chunks[4],
        s.tui_stats_hints,
        "r:",
        ModalButtonAction::StatsRefresh,
        &mut app.ui_rects.modal.buttons,
    );
    frame.render_widget(
        Paragraph::new(s.tui_stats_hints).style(Style::default().fg(app.theme.muted)),
        chunks[4],
    );
}

fn render_scrobble_form(
    frame: &mut Frame<'_>,
    area: Rect,
    app: &mut App,
    title: &str,
    height: u16,
    rows: &[(bool, bool, &str, &str)],
) {
    let s = sonata_runtime::i18n::strings(app.config.language);
    let popup = sized_popup(50, 80, height, area);
    frame.render_widget(Clear, popup);

    let mut lines: Vec<Line<'static>> = Vec::with_capacity(rows.len() + 4);
    for &(active, show_cursor, label, val) in rows {
        let cursor = if active && show_cursor { "▏" } else { "" };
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
            Span::styled(
                format!("{}{cursor}", sanitize_tui_text(val)),
                Style::default().fg(app.theme.fg),
            ),
        ]));
    }
    if let Some(ref err) = app.scrobble_last_error {
        lines.push(Line::from(""));
        lines.push(Line::from(Span::styled(
            sanitize_tui_text(err),
            Style::default().fg(app.theme.error),
        )));
    }
    lines.push(Line::from(""));
    lines.push(Line::from(Span::styled(
        s.tui_scrobble_form_hints,
        Style::default().fg(app.theme.muted),
    )));

    let block = Block::default()
        .title(format!(" {title} "))
        .title_alignment(Alignment::Center)
        .borders(Borders::ALL)
        .border_type(BorderType::Rounded)
        .border_style(Style::default().fg(app.theme.accent))
        .style(Style::default().bg(app.theme.surface).fg(app.theme.fg));
    let inner = block.inner(popup);
    let p = Paragraph::new(lines)
        .wrap(Wrap { trim: false })
        .block(block);
    frame.render_widget(p, popup);
    super::begin_modal_mouse(frame, popup, app);
    for idx in 0..rows.len().min(inner.height as usize) {
        app.ui_rects.modal.buttons.push((
            Rect {
                x: inner.x,
                y: inner.y + idx as u16,
                width: inner.width,
                height: 1,
            },
            ModalButtonAction::FormFocusField(idx),
        ));
    }
    if inner.height > rows.len() as u16 {
        let hint_y = inner.y + inner.height.saturating_sub(1);
        super::record_left_text_action(
            Rect {
                x: inner.x,
                y: hint_y,
                width: inner.width,
                height: 1,
            },
            s.tui_scrobble_form_hints,
            "Enter:",
            ModalButtonAction::FormSubmit,
            &mut app.ui_rects.modal.buttons,
        );
    }
}

pub(super) fn render_lastfm_form(
    frame: &mut Frame<'_>,
    area: Rect,
    app: &mut App,
    form: &LastFmFormState,
) {
    let s = sonata_runtime::i18n::strings(app.config.language);
    let secret_mask = "*".repeat(form.api_secret.chars().count());
    let session_mask = "*".repeat(form.session_key.chars().count());
    let enabled_lbl = if form.enabled { s.enabled } else { s.disabled };
    let rows = [
        (
            form.focused == LastFmField::Enabled,
            false,
            s.status_label,
            enabled_lbl,
        ),
        (
            form.focused == LastFmField::Username,
            true,
            s.field_username,
            form.username.as_str(),
        ),
        (
            form.focused == LastFmField::ApiKey,
            true,
            s.field_api_key,
            form.api_key.as_str(),
        ),
        (
            form.focused == LastFmField::ApiSecret,
            true,
            s.field_api_secret,
            secret_mask.as_str(),
        ),
        (
            form.focused == LastFmField::SessionKey,
            true,
            s.field_session_key,
            session_mask.as_str(),
        ),
    ];
    render_scrobble_form(frame, area, app, s.lastfm_scrobbling, 14, &rows);
}

pub(super) fn render_listenbrainz_form(
    frame: &mut Frame<'_>,
    area: Rect,
    app: &mut App,
    form: &ListenBrainzFormState,
) {
    let s = sonata_runtime::i18n::strings(app.config.language);
    let token_mask = "*".repeat(form.token.chars().count());
    let enabled_lbl = if form.enabled { s.enabled } else { s.disabled };
    let rows = [
        (
            form.focused == ListenBrainzField::Enabled,
            false,
            s.status_label,
            enabled_lbl,
        ),
        (
            form.focused == ListenBrainzField::Username,
            true,
            s.field_username,
            form.username.as_str(),
        ),
        (
            form.focused == ListenBrainzField::Token,
            true,
            s.field_user_token,
            token_mask.as_str(),
        ),
    ];
    render_scrobble_form(frame, area, app, s.listenbrainz_scrobbling, 12, &rows);
}

pub(super) fn render_connect_manager(
    frame: &mut Frame<'_>,
    area: Rect,
    app: &mut App,
    selected: usize,
) {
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
    super::begin_modal_mouse(frame, popup, app);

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
        format!("{}: {}", s.error_label, sanitize_tui_text(err))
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
                sanitize_tui_text(app.config.effective_connect_device_name()),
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
            .map(|d| {
                ListItem::new(format!(
                    "{} ({})",
                    sanitize_tui_text(&d.device_name),
                    sanitize_tui_text(&d.device_id)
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
        frame.render_stateful_widget(list, chunks[1], &mut state);
        super::record_list_rows(
            chunks[1],
            state.offset(),
            app.connect_paired_devices.len(),
            &mut app.ui_rects.modal.rows,
        );
    }

    for (prefix, action) in [
        ("t:", ModalButtonAction::ConnectToggle),
        ("r:", ModalButtonAction::ConnectRegenPin),
        ("n:", ModalButtonAction::ConnectRename),
        ("d/Del:", ModalButtonAction::ConnectUnpair),
    ] {
        super::record_left_text_action(
            chunks[2],
            s.connect_modal_hints,
            prefix,
            action,
            &mut app.ui_rects.modal.buttons,
        );
    }
    frame.render_widget(
        Paragraph::new(s.connect_modal_hints).style(Style::default().fg(app.theme.muted)),
        chunks[2],
    );
}

pub(super) fn render_connect_pair_prompt(
    frame: &mut Frame<'_>,
    area: Rect,
    app: &mut App,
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
    super::begin_modal_mouse(frame, popup, app);

    let lines = vec![
        Line::from(Span::styled(
            sanitize_tui_text(&pending.device_name),
            Style::default()
                .fg(app.theme.accent)
                .add_modifier(Modifier::BOLD),
        )),
        Line::from(Span::styled(
            s.connect_pair_request_prompt,
            Style::default().fg(app.theme.fg),
        )),
        Line::from(Span::styled(
            sanitize_tui_text(&pending.device_id),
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
    if inner.height >= 5 {
        let hint_row = Rect {
            x: inner.x,
            y: inner.y + 4,
            width: inner.width,
            height: 1,
        };
        super::record_centered_text_action(
            hint_row,
            s.connect_pair_hints,
            "y/Enter:",
            ModalButtonAction::ConnectPairApprove,
            &mut app.ui_rects.modal.buttons,
        );
        super::record_centered_text_action(
            hint_row,
            s.connect_pair_hints,
            "n/Esc:",
            ModalButtonAction::ConnectPairReject,
            &mut app.ui_rects.modal.buttons,
        );
    }
    frame.render_widget(
        Paragraph::new(lines)
            .alignment(Alignment::Center)
            .wrap(Wrap { trim: true }),
        inner,
    );
}
