//! TUI navigation sidebar rendering source tabs, collections, and server health indicators.
//!
//! 1. **Navigation Entries**: Draws search, queue, downloads, listening stats, local albums/folders, and personal/remote playlists.
//! 2. **Source & Health Badges**: Shows zero-swell provider prefixes and live reachability status for configured self-hosted servers.

use super::icons;
use crate::app::{App, FocusPane, SidebarEntry, TuiLibrarySource};
use ratatui::layout::{Alignment, Constraint, Direction, Layout, Rect};
use ratatui::style::{Modifier, Style};
use ratatui::text::{Line, Span};
use ratatui::widgets::{Block, BorderType, Borders, List, ListItem, Padding, Paragraph};
use ratatui::Frame;
use sonata_core::providers::ProviderSource;

fn short_source_label(src: TuiLibrarySource) -> &'static str {
    match src {
        TuiLibrarySource::YouTube => "YTM",
        TuiLibrarySource::Local => "LOC",
        TuiLibrarySource::Jellyfin => "JFN",
        TuiLibrarySource::Subsonic => "SUB",
        TuiLibrarySource::Smb => "SMB",
        TuiLibrarySource::WebDav => "WDV",
    }
}

pub(crate) fn render(frame: &mut Frame<'_>, area: Rect, app: &mut App) {
    let is_focused = app.focus == FocusPane::Sidebar;
    let border_color = if is_focused {
        app.theme.accent
    } else {
        app.theme.border
    };

    let s = sonata_runtime::i18n::strings(app.config.language);
    let title_style = Style::default()
        .fg(if is_focused {
            app.theme.accent
        } else {
            app.theme.muted
        })
        .add_modifier(Modifier::BOLD);
    let raw_sidebar_title = app
        .active_profile
        .as_ref()
        .map(|p| p.name.trim())
        .filter(|n| !n.is_empty())
        .map(|name| {
            format!(
                "{}{}{}",
                s.library,
                icons::DOT_SEP,
                super::sanitize_tui_text(name)
            )
        })
        .unwrap_or_else(|| s.library.to_string());
    let sidebar_title = format!(
        " {} ",
        icons::truncate_display(&raw_sidebar_title, area.width.saturating_sub(4) as usize)
    );
    let block = Block::default()
        .title(sidebar_title)
        .title_style(title_style)
        .title_alignment(Alignment::Left)
        .borders(Borders::ALL)
        .border_type(BorderType::Rounded)
        .padding(Padding::new(1, 1, 0, 0))
        .border_style(Style::default().fg(border_color))
        .style(Style::default().bg(app.theme.surface).fg(app.theme.fg));

    let inner = block.inner(area);
    frame.render_widget(block, area);

    let sources = app.active_library_sources();
    let chunks = Layout::default()
        .direction(Direction::Vertical)
        .constraints([
            Constraint::Length(1),
            Constraint::Length(1),
            Constraint::Min(1),
        ])
        .split(inner);

    render_source_tabs(frame, chunks[0], app, &sources, s.sources);

    frame.render_widget(
        Paragraph::new("─".repeat(chunks[1].width as usize))
            .style(Style::default().fg(app.theme.border).bg(app.theme.surface)),
        chunks[1],
    );

    app.ui_rects.sidebar_inner = chunks[2];
    let row_w = (chunks[2].width as usize).saturating_sub(2); // reserve highlight_symbol "▎ "

    let items: Vec<ListItem> = app
        .sidebar_items
        .iter()
        .map(|entry| {
            let (glyph, color) = match entry {
                SidebarEntry::Search => (icons::SEARCH, app.theme.accent),
                SidebarEntry::Queue => (icons::QUEUE, app.theme.fg),
                SidebarEntry::Downloads => (icons::DOWNLOADS, app.theme.accent),
                SidebarEntry::ListeningStats => (icons::STATS, app.theme.accent),
                SidebarEntry::LocalSongs => (icons::LOCAL_SONGS, app.theme.success),
                SidebarEntry::LocalAlbum(_) => (icons::LOCAL_ALBUM, app.theme.accent),
                SidebarEntry::LocalFolder(_) => (icons::LOCAL_FOLDER, app.theme.muted),
                SidebarEntry::PersonalPlaylist(_) => (icons::PERSONAL_PL, app.theme.accent),
                SidebarEntry::Server(srv) => match app.server_health.get(&srv.id) {
                    Some(h) if h.alive => (icons::SERVER_ALIVE, app.theme.success),
                    Some(_) => (icons::SERVER_DEAD, app.theme.error),
                    None => (icons::SERVER_UNKNOWN, app.theme.accent),
                },
                SidebarEntry::Playlist(p) => match p.source {
                    ProviderSource::YouTubeMusic => (icons::PLAYLIST, app.theme.error),
                    ProviderSource::Tidal | ProviderSource::Qobuz | ProviderSource::Deezer => {
                        (icons::PLAYLIST, app.theme.accent)
                    }
                    ProviderSource::Spotify => (icons::PLAYLIST, app.theme.success),
                    ProviderSource::Extension => (icons::PLAYLIST, app.theme.muted),
                },
            };
            let (name, suffix): (String, Option<String>) = match entry {
                SidebarEntry::Search => (s.search.to_string(), None),
                SidebarEntry::Queue => (
                    s.queue.to_string(),
                    Some(app.playback.queue.len().to_string()),
                ),
                SidebarEntry::Downloads => (
                    s.downloads.to_string(),
                    Some(app.downloaded_tracks.len().to_string()),
                ),
                SidebarEntry::ListeningStats => (s.listening_stats.to_string(), None),
                SidebarEntry::LocalSongs => (
                    s.songs.to_string(),
                    Some(app.local_scan.tracks.len().to_string()),
                ),
                SidebarEntry::LocalAlbum(idx) => (
                    app.local_scan
                        .albums
                        .get(*idx)
                        .map(|a| super::sanitize_tui_text(&a.name))
                        .unwrap_or_else(|| s.album.to_string()),
                    None,
                ),
                SidebarEntry::LocalFolder(idx) => app
                    .local_scan
                    .folders
                    .get(*idx)
                    .map(|f| {
                        (
                            super::sanitize_tui_text(&f.name),
                            Some(f.tracks.len().to_string()),
                        )
                    })
                    .unwrap_or_else(|| (s.folder_label.to_string(), None)),
                SidebarEntry::PersonalPlaylist(ppl) => (
                    super::sanitize_tui_text(&ppl.name),
                    Some(ppl.tracks.len().to_string()),
                ),
                SidebarEntry::Server(srv) => (
                    super::sanitize_tui_text(&srv.name),
                    Some(srv.kind.short_tag().to_string()),
                ),
                SidebarEntry::Playlist(p) => (super::sanitize_tui_text(&p.name), None),
            };

            let prefix = format!("{glyph} ");
            let prefix_w = icons::display_width(&prefix);
            let mut spans = vec![Span::styled(prefix, Style::default().fg(color))];
            if let Some(suf) = suffix {
                let suf_w = icons::display_width(&suf);
                let name_budget = row_w.saturating_sub(prefix_w + suf_w + 1);
                let trunc_name = icons::truncate_display(&name, name_budget);
                let used = prefix_w + icons::display_width(&trunc_name) + suf_w;
                let pad = row_w.saturating_sub(used).max(1);
                spans.push(Span::styled(trunc_name, Style::default().fg(app.theme.fg)));
                spans.push(Span::raw(" ".repeat(pad)));
                spans.push(Span::styled(suf, Style::default().fg(app.theme.muted)));
            } else {
                let name_budget = row_w.saturating_sub(prefix_w);
                spans.push(Span::styled(
                    icons::truncate_display(&name, name_budget),
                    Style::default().fg(app.theme.fg),
                ));
            }
            ListItem::new(Line::from(spans))
        })
        .collect();

    let list = List::new(items)
        .style(Style::default().bg(app.theme.surface).fg(app.theme.fg))
        .highlight_symbol(icons::ACTIVE_BAR)
        .highlight_style(
            Style::default()
                .bg(app.theme.highlight_bg)
                .fg(app.theme.highlight_fg)
                .add_modifier(Modifier::BOLD),
        );

    app.sidebar_state.select(Some(app.sidebar_idx));
    frame.render_stateful_widget(list, chunks[2], &mut app.sidebar_state);
}

fn render_source_tabs(
    frame: &mut Frame<'_>,
    area: Rect,
    app: &mut App,
    sources: &[TuiLibrarySource],
    sources_fallback: &str,
) {
    if area.width == 0 || area.height == 0 {
        return;
    }
    if sources.is_empty() {
        frame.render_widget(
            Paragraph::new(icons::truncate_display(
                &format!("[v: {sources_fallback}]"),
                area.width as usize,
            ))
            .style(Style::default().fg(app.theme.muted).bg(app.theme.surface)),
            area,
        );
        return;
    }

    let avail = area.width as usize;
    let total_w = |labels: &[String]| -> usize {
        labels
            .iter()
            .enumerate()
            .map(|(i, lbl)| icons::display_width(lbl) + 2 + usize::from(i > 0))
            .sum()
    };

    let full_labels: Vec<String> = sources
        .iter()
        .map(|src| app.library_source_label(*src).to_string())
        .collect();
    let labels: Vec<String> = if total_w(&full_labels) <= avail {
        full_labels
    } else {
        sources
            .iter()
            .map(|src| short_source_label(*src).to_string())
            .collect()
    };

    // Compute a sliding window anchored around the active tab when labels still exceed `avail`.
    let (win_start, win_end) = if total_w(&labels) <= avail {
        (0, sources.len())
    } else {
        let active_idx = sources
            .iter()
            .position(|src| *src == app.active_source)
            .unwrap_or(0);
        let mut start = active_idx;
        let mut end = active_idx + 1;
        let tab_w = |idx: usize| icons::display_width(&labels[idx]) + 2;
        let fits = |s: usize, e: usize| -> bool {
            let left_ind = usize::from(s > 0) * 2;
            let right_ind = usize::from(e < sources.len()) * 2;
            let sum: usize = (s..e).map(tab_w).sum::<usize>() + e.saturating_sub(s + 1);
            left_ind + sum + right_ind <= avail
        };
        loop {
            let mut grew = false;
            if end < sources.len() && fits(start, end + 1) {
                end += 1;
                grew = true;
            }
            if start > 0 && fits(start - 1, end) {
                start -= 1;
                grew = true;
            }
            if !grew {
                break;
            }
        }
        (start, end)
    };

    let mut tab_spans = Vec::new();
    let mut tab_x = area.x;
    let tab_end = area.x + area.width;
    if win_start > 0 {
        let ind = format!("{} ", icons::CHEVRON_L);
        let w = icons::display_width(&ind) as u16;
        tab_spans.push(Span::styled(ind, Style::default().fg(app.theme.muted)));
        tab_x = tab_x.saturating_add(w);
    }
    for (idx, src) in sources.iter().enumerate().take(win_end).skip(win_start) {
        if idx > win_start {
            tab_spans.push(Span::styled(" ", Style::default().fg(app.theme.muted)));
            tab_x = tab_x.saturating_add(1);
        }
        let active = *src == app.active_source;
        let text = format!(" {} ", labels[idx]);
        let w = icons::display_width(&text) as u16;
        let span = Span::styled(
            text,
            if active {
                Style::default()
                    .fg(crate::theme_tui::contrast_fg_on(
                        app.theme.accent,
                        app.theme.bg,
                    ))
                    .bg(app.theme.accent)
                    .add_modifier(Modifier::BOLD)
            } else {
                Style::default().fg(app.theme.muted)
            },
        );
        if tab_x < tab_end {
            app.ui_rects.sidebar_source_tabs.push((
                Rect {
                    x: tab_x,
                    y: area.y,
                    width: w.min(tab_end.saturating_sub(tab_x)),
                    height: 1,
                },
                *src,
            ));
        }
        tab_x = tab_x.saturating_add(w);
        tab_spans.push(span);
    }
    if win_end < sources.len() {
        tab_spans.push(Span::styled(
            format!(" {}", icons::CHEVRON_R),
            Style::default().fg(app.theme.muted),
        ));
    }
    frame.render_widget(
        Paragraph::new(Line::from(tab_spans)).style(Style::default().bg(app.theme.surface)),
        area,
    );
}
