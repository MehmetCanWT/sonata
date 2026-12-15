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
    let s = sonata_runtime::i18n::strings(app.config.language);
    let snap = app.resolver.extension_manager().map(|m| m.snapshot());

    let ext_count = snap.as_ref().map_or(0, |s| s.installed.len());
    let target_h = ((ext_count as u16).max(3) + 10).min(area.height.saturating_sub(2));
    let popup = sized_popup(54, 88, target_h, area);
    frame.render_widget(Clear, popup);

    let block = Block::default()
        .title(Span::styled(
            format!(" {} ", s.extensions_title),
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
            format!(
                " {}: {reg_count}  ·  {}: {ext_count}  ·  {}: ",
                s.extensions_registries_label,
                s.extensions_installed_label,
                s.extensions_local_network_label
            ),
            Style::default().fg(app.theme.muted),
        ),
        Span::styled(
            if local_net { s.on_label } else { s.off },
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
                    s.extensions_none_installed,
                    Style::default().fg(app.theme.muted),
                )),
                Line::from(Span::styled(
                    s.extensions_install_hint,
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
                let status = if ext.enabled { s.on_label } else { s.off };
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
                        " {:<6} {:<20} v{:<8} {}  q:{}",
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
            s.extensions_hints_line1,
            Style::default().fg(app.theme.muted),
        )),
        Line::from(Span::styled(
            s.extensions_hints_line2,
            Style::default().fg(app.theme.muted),
        )),
    ])
    .alignment(Alignment::Center);
    frame.render_widget(footer, chunks[2]);
}
