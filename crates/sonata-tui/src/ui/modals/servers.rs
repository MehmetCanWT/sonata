//! Self-hosted media server manager, form, and browser modal renderers.
//!
//! 1. **Server Manager (`render_server_manager`)**: Lists configured Jellyfin/Subsonic/SMB/WebDAV profiles with health and speed badges.
//! 2. **Add/Edit Server (`render_add_server`)**: Renders protocol-specific form fields and LAN HTTP warnings.
//! 3. **Server Browser (`render_server_browser`)**: Displays tabbed remote tracks, playlists, albums, artists, and folders.

use super::sized_popup;
use crate::app::{
    format_tui_health_badge_for, format_tui_speed_badge_for, App, ModalButtonAction,
    ServerBrowserState, ServerBrowserTab, ServerFormField, ServerFormState,
};
use crate::ui::sanitize_tui_text;
use ratatui::layout::{Alignment, Constraint, Direction, Layout, Rect};
use ratatui::style::{Color, Modifier, Style};
use ratatui::text::{Line, Span};
use ratatui::widgets::{
    Block, BorderType, Borders, Clear, List, ListItem, ListState, Paragraph, Wrap,
};
use ratatui::Frame;
use sonata_core::providers::servers::ServerKind;

pub(super) fn render_server_manager(
    frame: &mut Frame<'_>,
    area: Rect,
    app: &mut App,
    selected: usize,
) {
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
    super::begin_modal_mouse(frame, popup, app);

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
                    sanitize_tui_text(&srv.name),
                    state_tag,
                    sanitize_tui_text(&loc),
                    sanitize_tui_text(&health),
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
        super::record_list_rows(
            chunks[0],
            state.offset(),
            app.server_profiles.len(),
            &mut app.ui_rects.modal.rows,
        );
    }

    for (prefix, action) in [
        ("a:", ModalButtonAction::ServerAdd),
        ("e:", ModalButtonAction::ServerEdit),
        ("t:", ModalButtonAction::ServerTest),
        ("s:", ModalButtonAction::ServerSpeedTest),
        ("b:", ModalButtonAction::ServerBrowse),
        ("d/Del:", ModalButtonAction::ServerDelete),
    ] {
        super::record_left_text_action(
            chunks[1],
            s.tui_server_manager_hints,
            prefix,
            action,
            &mut app.ui_rects.modal.buttons,
        );
    }
    let hint = Paragraph::new(s.tui_server_manager_hints)
        .style(Style::default().fg(app.theme.muted))
        .wrap(Wrap { trim: false });
    frame.render_widget(hint, chunks[1]);
}

pub(super) fn render_add_server(
    frame: &mut Frame<'_>,
    area: Rect,
    app: &mut App,
    form: &ServerFormState,
) {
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

    let row_count = rows.len();
    let mut lines: Vec<Line<'static>> = Vec::with_capacity(row_count + 4);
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
            Span::styled(
                format!("{}{cursor}", sanitize_tui_text(val)),
                Style::default().fg(app.theme.fg),
            ),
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
            sanitize_tui_text(status),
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
    let block = Block::default()
        .title(modal_title)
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
    for idx in 0..row_count.min(inner.height as usize) {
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
    if inner.height > row_count as u16 {
        let hint_y = inner.y + inner.height.saturating_sub(1);
        super::record_left_text_action(
            Rect {
                x: inner.x,
                y: hint_y,
                width: inner.width,
                height: 1,
            },
            s.tui_add_server_hints,
            "Enter:",
            ModalButtonAction::FormSubmit,
            &mut app.ui_rects.modal.buttons,
        );
    }
}

pub(super) fn render_server_browser(
    frame: &mut Frame<'_>,
    area: Rect,
    app: &mut App,
    st: &ServerBrowserState,
) {
    let s = sonata_runtime::i18n::strings(app.config.language);
    let popup = sized_popup(52, 88, 20, area);
    frame.render_widget(Clear, popup);

    let title = format!(
        " {} [{}] ",
        sanitize_tui_text(&st.server_name),
        st.server_kind.short_tag()
    );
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
    let mut tab_items: Vec<(u16, Option<usize>)> = Vec::with_capacity(tabs.len());
    let tab_spans: Vec<Span<'static>> = tabs
        .iter()
        .enumerate()
        .map(|(idx, (tab, label))| {
            let sp = if *tab == st.tab {
                Span::styled(
                    format!(" [{label}] "),
                    Style::default()
                        .fg(app.theme.accent)
                        .add_modifier(Modifier::BOLD),
                )
            } else {
                Span::styled(format!("  {label}  "), Style::default().fg(app.theme.muted))
            };
            tab_items.push((sp.width() as u16, Some(idx)));
            sp
        })
        .collect();
    super::record_span_rects(chunks[0], false, &tab_items, &mut app.ui_rects.modal.tabs);
    frame.render_widget(Paragraph::new(Line::from(tab_spans)), chunks[0]);

    if app.server_loading {
        frame.render_widget(
            Paragraph::new(s.loading_server_library).style(Style::default().fg(app.theme.muted)),
            chunks[1],
        );
    } else if let Some(ref err) = app.server_error {
        let safe_err = sanitize_tui_text(err);
        frame.render_widget(
            Paragraph::new(format!("{}: {safe_err}", s.error_label))
                .style(Style::default().fg(app.theme.error))
                .wrap(Wrap { trim: false }),
            chunks[1],
        );
    } else {
        let labels: Vec<String> = match st.tab {
            ServerBrowserTab::Tracks => app
                .server_tracks
                .iter()
                .map(|t| {
                    format!(
                        "{} — {}",
                        sanitize_tui_text(&t.title),
                        sanitize_tui_text(&t.artist)
                    )
                })
                .collect(),
            ServerBrowserTab::Playlists => app
                .server_playlists
                .iter()
                .map(|p| sanitize_tui_text(&p.name))
                .collect(),
            ServerBrowserTab::Albums => app
                .server_albums
                .iter()
                .map(|a| {
                    format!(
                        "{} — {}",
                        sanitize_tui_text(&a.title),
                        sanitize_tui_text(&a.subtitle)
                    )
                })
                .collect(),
            ServerBrowserTab::Artists => app
                .server_artists
                .iter()
                .map(|a| sanitize_tui_text(&a.title))
                .collect(),
            ServerBrowserTab::Libraries => app
                .server_libraries
                .iter()
                .map(|l| {
                    format!(
                        "{} ({})",
                        sanitize_tui_text(&l.name),
                        sanitize_tui_text(&l.kind)
                    )
                })
                .collect(),
        };
        if labels.is_empty() {
            frame.render_widget(
                Paragraph::new(s.no_items_in_section).style(Style::default().fg(app.theme.muted)),
                chunks[1],
            );
        } else {
            let sel = st.selected.min(labels.len().saturating_sub(1));
            let label_count = labels.len();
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
            super::record_list_rows(
                chunks[1],
                state.offset(),
                label_count,
                &mut app.ui_rects.modal.rows,
            );
        }
    }

    frame.render_widget(
        Paragraph::new(s.tui_server_browser_hints).style(Style::default().fg(app.theme.muted)),
        chunks[2],
    );
}
