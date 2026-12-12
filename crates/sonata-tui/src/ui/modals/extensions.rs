//! Interactive Extensions manager modal for Sonata TUI.

use super::sized_popup;
use crate::app::App;
use ratatui::layout::{Alignment, Constraint, Direction, Layout, Rect};
use ratatui::style::{Modifier, Style};
use ratatui::text::{Line, Span};
use ratatui::widgets::{Block, BorderType, Borders, Clear, Paragraph};
use ratatui::Frame;

pub(super) fn render_extension_manager(
    frame: &mut Frame<'_>,
    area: Rect,
    app: &mut App,
    selected: usize,
) {
    let snap = app.resolver.extension_manager().map(|m| m.snapshot());

    let ext_count = snap.as_ref().map_or(0, |s| s.installed.len());
    let target_h = ((ext_count as u16).max(3) + 10).min(area.height.saturating_sub(2));
    let popup = sized_popup(54, 88, target_h, area);
    frame.render_widget(Clear, popup);

    let block = Block::default()
        .title(Span::styled(
            " Extensions ",
            Style::default()
                .fg(app.theme.accent)
                .add_modifier(Modifier::BOLD),
        ))
        .borders(Borders::ALL)
        .border_type(BorderType::Rounded)
        .border_style(Style::default().fg(app.theme.border))
        .style(Style::default().bg(app.theme.surface));
    let inner = block.inner(popup);
    frame.render_widget(block, popup);

    let chunks = Layout::default()
        .direction(Direction::Vertical)
        .constraints([
            Constraint::Length(2),
            Constraint::Min(3),
            Constraint::Length(3),
        ])
        .split(inner);

    let local_net = snap.as_ref().is_some_and(|s| s.allow_local_network);
    let reg_count = snap.as_ref().map_or(0, |s| s.registries.len());
    let header = Paragraph::new(Line::from(vec![
        Span::styled(
            format!(" Registries: {reg_count}  ·  Installed: {ext_count}  ·  Local Network: "),
            Style::default().fg(app.theme.muted),
        ),
        Span::styled(
            if local_net { "ON" } else { "OFF" },
            Style::default().fg(if local_net {
                app.theme.accent
            } else {
                app.theme.muted
            }),
        ),
    ]));
    frame.render_widget(header, chunks[0]);

    if let Some(snap) = snap {
        if snap.installed.is_empty() {
            let empty = Paragraph::new(vec![
                Line::from(Span::styled(
                    "No extensions installed.",
                    Style::default().fg(app.theme.muted),
                )),
                Line::from(Span::styled(
                    "Install via: sonata ext add-registry <url>  or  sonata ext install-file <path>",
                    Style::default().fg(app.theme.muted),
                )),
            ])
            .alignment(Alignment::Center);
            frame.render_widget(empty, chunks[1]);
        } else {
            let sel = selected.min(snap.installed.len().saturating_sub(1));
            let mut lines = Vec::with_capacity(snap.installed.len());
            for (idx, ext) in snap.installed.iter().enumerate() {
                let is_sel = idx == sel;
                let status = if ext.enabled { "ON " } else { "OFF" };
                let roles = format!(
                    "[M:{} S:{} L:{}]",
                    if ext.roles.metadata { "✓" } else { "·" },
                    if ext.roles.download { "✓" } else { "·" },
                    if ext.roles.lyrics { "✓" } else { "·" },
                );
                let quality = ext.selected_quality.as_deref().unwrap_or("-");
                let row_style = if is_sel {
                    Style::default()
                        .bg(app.theme.highlight_bg)
                        .fg(app.theme.fg)
                        .add_modifier(Modifier::BOLD)
                } else {
                    Style::default().fg(app.theme.fg)
                };
                lines.push(Line::from(Span::styled(
                    format!(
                        " {} {:<20} v{:<8} {}  q:{}",
                        status,
                        ext.manifest.label(),
                        ext.manifest.version,
                        roles,
                        quality,
                    ),
                    row_style,
                )));
            }
            frame.render_widget(Paragraph::new(lines), chunks[1]);
        }
    }

    let footer = Paragraph::new(vec![
        Line::from(Span::styled(
            "Enter/Space: Toggle  m: Metadata  s: Stream  l: Lyrics  q: Quality",
            Style::default().fg(app.theme.muted),
        )),
        Line::from(Span::styled(
            "n: Local Network  x: Uninstall  Esc: Back  |  Search: ext:<id> <query>",
            Style::default().fg(app.theme.muted),
        )),
    ])
    .alignment(Alignment::Center);
    frame.render_widget(footer, chunks[2]);
}
