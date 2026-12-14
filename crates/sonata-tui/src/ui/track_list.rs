//! TUI main content pane rendering the localized search bar and track table.
//!
//! 1. **Search Bar**: Displays focus-aware cursor state and width-adaptive localized search/import hints.
//! 2. **Track Table**: Renders responsive columns, active track markers, and selection highlighting.

use crate::app::{App, FocusPane};
use ratatui::layout::{Alignment, Constraint, Direction, Layout, Rect};
use ratatui::style::{Modifier, Style};
use ratatui::text::Line;
use ratatui::widgets::{Block, BorderType, Borders, Cell, Padding, Paragraph, Row, Table};
use ratatui::Frame;
use sonata_core::providers::format_duration;
use std::borrow::Cow;

pub(crate) fn render(frame: &mut Frame<'_>, area: Rect, app: &mut App) {
    let chunks = Layout::default()
        .direction(Direction::Vertical)
        .constraints([Constraint::Length(3), Constraint::Min(3)])
        .split(area);

    app.ui_rects.search_bar = chunks[0];
    render_search_bar(frame, chunks[0], app);
    render_tracks_table(frame, chunks[1], app);
}

fn render_search_bar(frame: &mut Frame<'_>, area: Rect, app: &App) {
    let s = sonata_runtime::i18n::strings(app.config.language);
    let is_search = app.focus == FocusPane::SearchInput;
    let border_color = if is_search {
        app.theme.accent
    } else {
        app.theme.border
    };

    let inner_width = area.width.saturating_sub(4);
    let text = if app.search_query.is_empty() && !is_search {
        if inner_width >= 78 {
            s.tui_search_hint_wide
        } else if inner_width >= 42 {
            s.tui_search_hint_medium
        } else {
            s.tui_search_hint_short
        }
        .to_string()
    } else if is_search {
        format!("{}▏", super::sanitize_tui_text(&app.search_query))
    } else {
        super::sanitize_tui_text(&app.search_query)
    };

    let style = if app.search_query.is_empty() && !is_search {
        Style::default().fg(app.theme.muted)
    } else {
        Style::default().fg(app.theme.fg)
    };

    let title_style = Style::default()
        .fg(if is_search {
            app.theme.accent
        } else {
            app.theme.fg
        })
        .add_modifier(Modifier::BOLD);

    let search = Paragraph::new(text)
        .alignment(Alignment::Center)
        .style(style)
        .block(
            Block::default()
                .title(format!(" {} ", s.search))
                .title_style(title_style)
                .title_alignment(Alignment::Center)
                .borders(Borders::ALL)
                .border_type(BorderType::Rounded)
                .padding(Padding::horizontal(1))
                .border_style(Style::default().fg(border_color))
                .style(Style::default().bg(app.theme.surface)),
        );
    frame.render_widget(search, area);
}

fn render_tracks_table(frame: &mut Frame<'_>, area: Rect, app: &mut App) {
    let s = sonata_runtime::i18n::strings(app.config.language);
    let (h_title, h_artist, h_time) = (s.col_title, s.col_artist, s.col_time);
    let is_focused = app.focus == FocusPane::Tracks;
    let border_color = if is_focused {
        app.theme.accent
    } else {
        app.theme.border
    };

    let current_id = app.playback.current_track().map(|t| t.id.as_str());

    let header = Row::new([
        Cell::from(Line::from("#").centered()),
        Cell::from(h_title),
        Cell::from(h_artist),
        Cell::from(Line::from(h_time).centered()),
        Cell::from(Line::from(s.col_source).centered()),
    ])
    .style(
        Style::default()
            .fg(app.theme.accent)
            .add_modifier(Modifier::BOLD),
    )
    .bottom_margin(1);

    let (vis_start, vis_end) = visible_track_window(
        app.visible_tracks.len(),
        app.track_table_state.offset(),
        app.track_table_state.selected(),
        area.height as usize,
    );
    let rows: Vec<Row> = app
        .visible_tracks
        .iter()
        .enumerate()
        .map(|(idx, track)| {
            if idx < vis_start || idx >= vis_end {
                return Row::default();
            }
            let is_playing = current_id == Some(track.id.as_str());
            let num: Cow<'static, str> = if is_playing {
                Cow::Borrowed("▶")
            } else {
                Cow::Owned(format!("{}", idx + 1))
            };
            let row_style = if is_playing {
                Style::default()
                    .fg(app.theme.accent)
                    .add_modifier(Modifier::BOLD)
            } else {
                Style::default().fg(app.theme.fg)
            };

            let dl_prefix = if app.downloading_track_ids.contains(&track.id) {
                "↓ "
            } else if app.downloaded_track_ids.contains(&track.id) {
                "✓ "
            } else {
                ""
            };
            let safe_title = super::sanitize_tui_text(&track.title);
            let title_cell: Cow<'_, str> = if track.liked || !dl_prefix.is_empty() {
                let heart = if track.liked { "♥ " } else { "" };
                Cow::Owned(format!("{dl_prefix}{heart}{safe_title}"))
            } else {
                Cow::Owned(safe_title)
            };

            Row::new([
                Cell::from(Line::from(num).centered()),
                Cell::from(title_cell),
                Cell::from(super::sanitize_tui_text(&track.artist))
                    .style(Style::default().fg(app.theme.muted)),
                Cell::from(Line::from(format_duration(track.duration_secs)).centered()),
                Cell::from(Line::from(track.source_tag()).centered()),
            ])
            .style(row_style)
        })
        .collect();

    let title = format!(
        " {} ({}) ",
        super::sanitize_tui_text(&app.tracks_heading),
        app.visible_tracks.len()
    );
    let title_style = Style::default()
        .fg(if is_focused {
            app.theme.accent
        } else {
            app.theme.fg
        })
        .add_modifier(Modifier::BOLD);
    let table_block = Block::default()
        .title(title)
        .title_style(title_style)
        .title_alignment(Alignment::Center)
        .borders(Borders::ALL)
        .border_type(BorderType::Rounded)
        .padding(Padding::horizontal(1))
        .border_style(Style::default().fg(border_color))
        .style(Style::default().bg(app.theme.bg).fg(app.theme.fg));
    let inner = table_block.inner(area);
    // Header takes 1 row + 1 bottom margin row
    app.ui_rects.tracks_rows = Rect {
        x: inner.x,
        y: inner.y.saturating_add(2),
        width: inner.width,
        height: inner.height.saturating_sub(2),
    };

    let table = Table::new(
        rows,
        [
            Constraint::Length(4),
            Constraint::Fill(3),
            Constraint::Fill(2),
            Constraint::Length(7),
            Constraint::Length(5),
        ],
    )
    .header(header)
    .block(table_block)
    .row_highlight_style(
        Style::default()
            .bg(app.theme.highlight_bg)
            .fg(app.theme.highlight_fg)
            .add_modifier(Modifier::BOLD),
    );

    frame.render_stateful_widget(table, area, &mut app.track_table_state);
}

fn visible_track_window(
    total: usize,
    offset: usize,
    selected: Option<usize>,
    viewport_height: usize,
) -> (usize, usize) {
    if total == 0 {
        return (0, 0);
    }
    let window = viewport_height.saturating_add(8).max(1);
    let mut start = offset.min(total.saturating_sub(1));
    if let Some(sel) = selected.map(|s| s.min(total.saturating_sub(1))) {
        let visible_rows = viewport_height.saturating_sub(4).max(1);
        if sel < start {
            start = sel;
        } else if sel >= start.saturating_add(visible_rows) {
            start = sel.saturating_add(1).saturating_sub(visible_rows);
        }
    }
    let end = start.saturating_add(window).min(total);
    (start, end)
}

#[cfg(test)]
mod tests {
    use super::visible_track_window;

    #[test]
    fn visible_track_window_projects_selected_jumps_without_blank_rows() {
        assert_eq!(visible_track_window(0, 0, None, 30), (0, 0));

        // Jump to bottom (`G`) when Ratatui offset is still at 0.
        let (start, end) = visible_track_window(1000, 0, Some(999), 24);
        assert!(start <= 999 && 999 < end);

        // Jump to top (`g`) when Ratatui offset is still at 500.
        let (start_top, end_top) = visible_track_window(1000, 500, Some(0), 24);
        assert_eq!(start_top, 0);
        assert!(end_top >= 24);

        // Normal scroll keeps offset window.
        assert_eq!(visible_track_window(100, 10, Some(15), 24), (10, 42));
    }
}
