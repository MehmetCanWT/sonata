//! TUI main content pane rendering the localized search bar and track table.
//!
//! 1. **Search Bar**: Displays focus-aware cursor state and width-adaptive localized search/import hints.
//! 2. **Track Table**: Renders responsive columns, active track markers, and selection highlighting.

use super::icons;
use crate::app::{App, FocusPane};
use ratatui::layout::{Alignment, Constraint, Direction, Layout, Rect};
use ratatui::style::{Modifier, Style};
use ratatui::text::{Line, Span};
use ratatui::widgets::{Block, BorderType, Borders, Cell, Padding, Paragraph, Row, Table};
use ratatui::Frame;
use sonata_core::providers::format_duration;
use std::borrow::Cow;

pub(crate) fn render(frame: &mut Frame<'_>, area: Rect, app: &mut App) {
    let search_h = if area.height >= 16 { 3 } else { 2 };
    let chunks = Layout::default()
        .direction(Direction::Vertical)
        .constraints([Constraint::Length(search_h), Constraint::Min(3)])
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
    let bg = if is_search {
        app.theme.surface
    } else {
        app.theme.bg
    };
    let block = if area.height >= 3 {
        Block::default()
            .borders(Borders::ALL)
            .border_type(BorderType::Rounded)
            .border_style(Style::default().fg(border_color))
            .style(Style::default().bg(bg))
    } else {
        Block::default()
            .borders(Borders::BOTTOM)
            .border_type(BorderType::Plain)
            .border_style(Style::default().fg(border_color))
            .style(Style::default().bg(bg))
    };
    let inner = block.inner(area);
    let prefix = format!(" {} ", icons::SEARCH);
    let prefix_w = icons::display_width(&prefix);
    let avail_w = (inner.width as usize).saturating_sub(prefix_w + usize::from(is_search));

    let text: Cow<'_, str> = if app.search_query.is_empty() && !is_search {
        let hint = if inner.width >= 78 {
            s.tui_search_hint_wide
        } else if inner.width >= 42 {
            s.tui_search_hint_medium
        } else {
            s.tui_search_hint_short
        };
        icons::truncate_display_cow(hint, avail_w)
    } else if is_search {
        let clean = super::sanitize_tui_text_cow(&app.search_query);
        Cow::Owned(format!(
            "{}{}",
            icons::tail_display(&clean, avail_w),
            icons::CURSOR
        ))
    } else {
        let clean = super::sanitize_tui_text_cow(&app.search_query);
        Cow::Owned(icons::truncate_display_cow(&clean, avail_w).into_owned())
    };

    let style = if app.search_query.is_empty() && !is_search {
        Style::default().fg(app.theme.muted)
    } else {
        Style::default().fg(app.theme.fg)
    };

    let icon_style = Style::default()
        .fg(if is_search {
            app.theme.accent
        } else {
            app.theme.muted
        })
        .add_modifier(Modifier::BOLD);

    let search = Paragraph::new(Line::from(vec![
        Span::styled(prefix, icon_style),
        Span::styled(text, style),
    ]))
    .alignment(Alignment::Left)
    .block(block);
    frame.render_widget(search, area);
}

fn render_tracks_table(frame: &mut Frame<'_>, area: Rect, app: &mut App) {
    let s = sonata_runtime::i18n::strings(app.config.language);
    let (h_title, h_artist, h_time) = (s.col_title, s.col_artist, s.col_time);
    let is_focused = app.focus == FocusPane::Tracks;

    let current_id = app.playback.current_track().map(|t| t.id.as_str());

    let count_suffix = format!("{}{}", icons::DOT_SEP, app.visible_tracks.len());
    let heading_budget =
        area.width
            .saturating_sub(4 + icons::display_width(&count_suffix) as u16) as usize;
    let heading_sanitized = super::sanitize_tui_text_cow(&app.tracks_heading);
    let heading_clean = icons::truncate_display_cow(&heading_sanitized, heading_budget);
    let title = format!(" {heading_clean}{count_suffix} ");
    let title_style = Style::default()
        .fg(if is_focused {
            app.theme.accent
        } else {
            app.theme.muted
        })
        .add_modifier(Modifier::BOLD);
    let table_block = Block::default()
        .title(title)
        .title_style(title_style)
        .title_alignment(Alignment::Left)
        .borders(Borders::ALL)
        .border_type(BorderType::Rounded)
        .border_style(Style::default().fg(if is_focused {
            app.theme.accent
        } else {
            app.theme.border
        }))
        .padding(Padding::new(1, 1, 0, 0))
        .style(Style::default().bg(app.theme.bg).fg(app.theme.fg));
    let inner = table_block.inner(area);
    let show_source = inner.width >= 54;

    // Exact column budgets so every title and artist ellipsizes cleanly with `…`.
    let fixed_w: usize = if show_source {
        3 + 6 + 5 + 4
    } else {
        3 + 6 + 3
    };
    let flex_w = (inner.width as usize).saturating_sub(fixed_w);
    let title_col_w = (flex_w * 3 / 5).max(1);
    let artist_col_w = flex_w.saturating_sub(title_col_w).max(1);

    let header_cells: Vec<Cell<'_>> = if show_source {
        vec![
            Cell::from(Line::from("#").centered()),
            Cell::from(h_title),
            Cell::from(h_artist),
            Cell::from(Line::from(h_time).centered()),
            Cell::from(Line::from(s.col_source).centered()),
        ]
    } else {
        vec![
            Cell::from(Line::from("#").centered()),
            Cell::from(h_title),
            Cell::from(h_artist),
            Cell::from(Line::from(h_time).centered()),
        ]
    };
    let header = Row::new(header_cells)
        .style(
            Style::default()
                .fg(if is_focused {
                    app.theme.accent
                } else {
                    app.theme.muted
                })
                .add_modifier(Modifier::BOLD),
        )
        .bottom_margin(1);

    let (vis_start, vis_end) = visible_track_window(
        app.visible_tracks.len(),
        app.track_table_state.offset(),
        app.track_table_state.selected(),
        inner.height as usize,
    );
    let rows: Vec<Row<'_>> = app.visible_tracks[vis_start..vis_end]
        .iter()
        .enumerate()
        .map(|(rel_idx, track)| {
            let idx = vis_start + rel_idx;
            let is_playing = current_id == Some(track.id.as_str());
            let num: Cow<'static, str> = if is_playing {
                Cow::Borrowed(icons::PLAYING_ROW)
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

            let dl_glyph = if app.downloading_track_ids.contains(&track.id) {
                Some(icons::DOWNLOADING)
            } else if app.downloaded_track_ids.contains(&track.id) {
                Some(icons::DOWNLOADED)
            } else {
                None
            };
            let like_glyph = track.liked.then_some(icons::LIKED);
            let prefix_w = dl_glyph.map_or(0, |g| icons::display_width(g) + 1)
                + like_glyph.map_or(0, |g| icons::display_width(g) + 1);
            let safe_title = super::sanitize_tui_text_cow(&track.title);
            let title_clipped =
                icons::truncate_display_cow(&safe_title, title_col_w.saturating_sub(prefix_w));
            let title_cell = if prefix_w == 0 {
                title_clipped.into_owned()
            } else {
                let mut combined = String::with_capacity(prefix_w + title_clipped.len());
                if let Some(g) = dl_glyph {
                    combined.push_str(g);
                    combined.push(' ');
                }
                if let Some(g) = like_glyph {
                    combined.push_str(g);
                    combined.push(' ');
                }
                combined.push_str(&title_clipped);
                combined
            };

            let safe_artist = super::sanitize_tui_text_cow(&track.artist);
            let artist_text = icons::truncate_display_cow(&safe_artist, artist_col_w).into_owned();

            let mut cells = Vec::with_capacity(if show_source { 5 } else { 4 });
            cells.push(Cell::from(Line::from(num).centered()));
            cells.push(Cell::from(title_cell));
            cells.push(Cell::from(artist_text).style(Style::default().fg(app.theme.muted)));
            cells.push(Cell::from(
                Line::from(format_duration(track.duration_secs)).centered(),
            ));
            if show_source {
                cells.push(Cell::from(Line::from(track.source_tag()).centered()));
            }
            Row::new(cells).style(row_style)
        })
        .collect();

    // Header takes 1 row + 1 bottom margin row
    app.ui_rects.tracks_rows = Rect {
        x: inner.x,
        y: inner.y.saturating_add(2),
        width: inner.width,
        height: inner.height.saturating_sub(2),
    };

    let widths: Vec<Constraint> = if show_source {
        vec![
            Constraint::Length(3),
            Constraint::Fill(3),
            Constraint::Fill(2),
            Constraint::Length(6),
            Constraint::Length(5),
        ]
    } else {
        vec![
            Constraint::Length(3),
            Constraint::Fill(3),
            Constraint::Fill(2),
            Constraint::Length(6),
        ]
    };

    let table = Table::new(rows, widths)
        .column_spacing(1)
        .header(header)
        .block(table_block)
        .row_highlight_style(
            Style::default()
                .bg(app.theme.highlight_bg)
                .fg(app.theme.highlight_fg)
                .add_modifier(Modifier::BOLD),
        );

    let mut slice_state = project_slice_table_state(
        app.track_table_state.offset(),
        app.track_table_state.selected(),
        vis_start,
        vis_end,
    );
    frame.render_stateful_widget(table, area, &mut slice_state);
    *app.track_table_state.offset_mut() = vis_start.saturating_add(slice_state.offset());
}

fn project_slice_table_state(
    offset: usize,
    selected: Option<usize>,
    vis_start: usize,
    vis_end: usize,
) -> ratatui::widgets::TableState {
    let slice_len = vis_end.saturating_sub(vis_start);
    let mut state = ratatui::widgets::TableState::default();
    if slice_len > 0 {
        *state.offset_mut() = offset
            .saturating_sub(vis_start)
            .min(slice_len.saturating_sub(1));
        if let Some(sel) = selected {
            if sel >= vis_start && sel < vis_end {
                state.select(Some(sel - vis_start));
            }
        }
    }
    state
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
    use super::{project_slice_table_state, visible_track_window};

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

    #[test]
    fn slice_table_state_maps_absolute_selection_and_offset() {
        let (start, end) = visible_track_window(1000, 0, Some(999), 24);
        let state = project_slice_table_state(0, Some(999), start, end);
        assert_eq!(state.selected(), Some(999 - start));
        assert_eq!(start + state.offset(), start);

        let state_mid = project_slice_table_state(105, Some(110), 100, 132);
        assert_eq!(state_mid.offset(), 5);
        assert_eq!(state_mid.selected(), Some(10));
        assert_eq!(100 + state_mid.offset(), 105);
    }
}
