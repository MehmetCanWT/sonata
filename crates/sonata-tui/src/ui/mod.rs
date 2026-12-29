//! Root terminal layout and player bar rendering for `sonata` (TUI).
//!
//! 1. **Workspace Layout (`render`)**: Splits the terminal into Now Playing (artwork + lyrics), Track List, Library Sidebar, and the bottom player bar (or compact mini-player tiers).
//! 2. **Balanced Player Bar (`render_player_bar`)**: Uses symmetric side columns so track metadata and Shuffle/Repeat controls stay dead-center horizontally, paired with a unified thin-track progress and volume bar.

pub(crate) mod fx;
pub(crate) mod icons;
pub(crate) mod kitty;
pub(crate) mod modals;
pub(crate) mod now_playing;
pub(crate) mod sidebar;
pub(crate) mod track_list;

use crate::app::App;
use ratatui::layout::{Alignment, Constraint, Direction, Layout, Rect};
use ratatui::style::{Color, Modifier, Style};
use ratatui::text::{Line, Span};
use ratatui::widgets::{Block, BorderType, Borders, Padding, Paragraph};
use ratatui::Frame;
use sonata_core::lyrics::LyricsState;
use sonata_core::player::RepeatMode;
use sonata_core::providers::format_duration;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum MiniLayoutTier {
    SideBySide,
    ArtworkOrLyric,
    UltraCompact,
}

pub(crate) fn is_auto_compact(area: Rect) -> bool {
    area.width < 90 || area.height < 20
}

/// Returns `true` when `input` contains no ANSI escapes, C0/C1 control characters, or bidi overrides.
#[inline]
fn is_clean_tui_text(input: &str) -> bool {
    if input.bytes().all(|b| (0x20..=0x7e).contains(&b)) {
        return true;
    }
    input.chars().all(|ch| {
        !matches!(
            ch,
            '\x00'..='\x1f'
                | '\x7f'..='\u{009f}'
                | '\u{202A}'..='\u{202E}'
                | '\u{2066}'..='\u{2069}'
        )
    })
}

/// Strips ANSI escape sequences (CSI/OSC/DCS/APC/ESC), C0/C1 control characters,
/// and Unicode bidirectional override/isolate codepoints, borrowing cleanly with zero allocation
/// when `input` requires no sanitization.
pub(crate) fn sanitize_tui_text_cow(input: &str) -> std::borrow::Cow<'_, str> {
    if is_clean_tui_text(input) {
        return std::borrow::Cow::Borrowed(input);
    }
    let mut out = String::with_capacity(input.len());
    let mut chars = input.chars().peekable();
    while let Some(ch) = chars.next() {
        match ch {
            '\x1b' => match chars.peek().copied() {
                Some('[') => {
                    chars.next();
                    for c in chars.by_ref() {
                        if ('\x40'..='\x7e').contains(&c) {
                            break;
                        }
                    }
                }
                Some(']' | 'P' | '_' | '^' | 'X') => {
                    chars.next();
                    while let Some(c) = chars.next() {
                        if c == '\x07' {
                            break;
                        }
                        if c == '\x1b' && chars.peek() == Some(&'\\') {
                            chars.next();
                            break;
                        }
                    }
                }
                Some(c) if ('\x20'..='\x7e').contains(&c) => {
                    chars.next();
                }
                _ => {}
            },
            '\u{009B}' => {
                for c in chars.by_ref() {
                    if ('\x40'..='\x7e').contains(&c) {
                        break;
                    }
                }
            }
            '\u{0090}' | '\u{009D}' | '\u{009E}' | '\u{009F}' => {
                while let Some(c) = chars.next() {
                    if c == '\x07' || c == '\u{009C}' {
                        break;
                    }
                    if c == '\x1b' && chars.peek() == Some(&'\\') {
                        chars.next();
                        break;
                    }
                }
            }
            '\x00'..='\x1f' | '\x7f'..='\u{009f}' => {}
            '\u{202A}'..='\u{202E}' | '\u{2066}'..='\u{2069}' => {}
            _ => out.push(ch),
        }
    }
    std::borrow::Cow::Owned(out)
}

/// Strips ANSI escape sequences (CSI/OSC/DCS/APC/ESC), C0/C1 control characters,
/// and Unicode bidirectional override/isolate codepoints from untrusted terminal text.
pub(crate) fn sanitize_tui_text(input: &str) -> String {
    sanitize_tui_text_cow(input).into_owned()
}

pub(crate) fn mini_layout_tier(area: Rect) -> MiniLayoutTier {
    if area.width >= 60 && area.height >= 13 {
        MiniLayoutTier::SideBySide
    } else if area.width >= 36 && area.height >= 10 {
        MiniLayoutTier::ArtworkOrLyric
    } else {
        MiniLayoutTier::UltraCompact
    }
}

pub(crate) fn render(frame: &mut Frame<'_>, app: &mut App) {
    app.ui_rects = crate::app::UiRects::default();
    let area = frame.area();
    frame.render_widget(
        Block::default().style(Style::default().bg(app.theme.bg).fg(app.theme.fg)),
        area,
    );

    if app.mini_mode || is_auto_compact(area) {
        render_mini_layout(frame, area, app);
    } else {
        let root = Layout::default()
            .direction(Direction::Vertical)
            .constraints([
                Constraint::Length(1),
                Constraint::Min(10),
                Constraint::Length(4),
            ])
            .split(area);

        render_top_masthead(frame, root[0], app);

        // Mirrored layout: Now Playing + Lyrics (left) | Tracks (center) | Library (right)
        let left_pct = app.config.left_pane_pct.clamp(18, 52);
        let right_pct = app.config.right_pane_pct.clamp(14, 48);
        let center_pct = 100u16.saturating_sub(left_pct + right_pct).max(20);
        let main_cols = Layout::default()
            .direction(Direction::Horizontal)
            .constraints([
                Constraint::Percentage(left_pct),
                Constraint::Percentage(center_pct),
                Constraint::Percentage(right_pct),
            ])
            .split(root[1]);

        app.ui_rects.main_area = root[1];
        app.ui_rects.split_left_x = main_cols[1].x;
        app.ui_rects.split_right_x = main_cols[2].x;

        now_playing::render(frame, main_cols[0], app);
        track_list::render(frame, main_cols[1], app);
        sidebar::render(frame, main_cols[2], app);
        render_player_bar(frame, root[2], app);
    }
    modals::render(frame, area, app);

    let active_lyric_idx = match &app.lyrics {
        LyricsState::Synced(lines) if !lines.is_empty() => {
            let pos = sonata_core::cache::apply_lyric_offset_secs(
                app.interpolated_position(),
                app.lyrics_offset_ms,
            );
            sonata_core::lyrics::active_line_index(lines, pos + 0.15)
                .or_else(|| sonata_core::lyrics::active_line_index(lines, pos))
        }
        _ => None,
    };
    let track_id = app.playback.current_track().map(|t| t.id.clone());
    let fx_ctx = fx::FxFrameContext {
        screen_area: area,
        tracks_area: app.ui_rects.tracks_rows,
        lyrics_area: app.ui_rects.lyrics_box,
        player_bar_area: app.ui_rects.player_bar,
        tracks_heading: &app.tracks_heading,
        track_id: track_id.as_deref(),
        active_lyric_idx,
        modal_open: fx::is_modal_open(&app.modal),
        reduce_motion: app.config.reduce_motion,
        theme: &app.theme,
    };
    // Preserve Kitty Unicode placeholder cells (whose fg color encodes image IDs) only when fx runs.
    if let Some(elapsed) = app.fx.prepare_frame(&fx_ctx) {
        let saved_kitty_cells: Vec<(u16, u16, ratatui::buffer::Cell)> =
            if let Some(art_rect) = app.last_art_rect {
                let mut saved = Vec::new();
                let buf = frame.buffer_mut();
                for y in art_rect.y..art_rect.y.saturating_add(art_rect.height) {
                    for x in art_rect.x..art_rect.x.saturating_add(art_rect.width) {
                        if let Some(cell) = buf.cell((x, y)) {
                            if cell.symbol().starts_with('\u{10EEEE}') {
                                saved.push((x, y, cell.clone()));
                            }
                        }
                    }
                }
                saved
            } else {
                Vec::new()
            };
        app.fx
            .render_prepared(elapsed, fx_ctx.screen_area, frame.buffer_mut());
        if !saved_kitty_cells.is_empty() {
            let buf = frame.buffer_mut();
            for (x, y, cell) in saved_kitty_cells {
                if let Some(dst) = buf.cell_mut((x, y)) {
                    *dst = cell;
                }
            }
        }
    }
}

fn render_mini_layout(frame: &mut Frame<'_>, area: Rect, app: &mut App) {
    app.ui_rects.search_bar = Rect::default();
    app.ui_rects.tracks_rows = Rect::default();
    app.ui_rects.sidebar_inner = Rect::default();
    app.ui_rects.main_area = Rect::default();
    app.ui_rects.left_col_area = Rect::default();
    app.ui_rects.split_left_x = 0;
    app.ui_rects.split_right_x = 0;
    app.ui_rects.split_art_y = 0;

    match mini_layout_tier(area) {
        MiniLayoutTier::UltraCompact => {
            app.ui_rects.album_art_box = Rect::default();
            if app.last_art_rect.is_some() {
                app.last_art_rect = None;
                app.clear_kitty_images();
            }
            render_mini_player_bar(frame, area, app, area.height >= 6, true);
        }
        MiniLayoutTier::ArtworkOrLyric => {
            let root = Layout::default()
                .direction(Direction::Vertical)
                .constraints([Constraint::Min(5), Constraint::Length(4)])
                .split(area);
            let has_lyrics = match &app.lyrics {
                LyricsState::Synced(lines) => !lines.is_empty(),
                LyricsState::Plain(lines) => !lines.is_empty(),
                _ => false,
            };
            if (root[0].height < 7 || area.height < 14) && has_lyrics {
                app.ui_rects.album_art_box = Rect::default();
                if app.last_art_rect.is_some() {
                    app.last_art_rect = None;
                    app.clear_kitty_images();
                }
                now_playing::render_lyrics(frame, root[0], app);
            } else {
                now_playing::render_artwork(frame, root[0], app);
            }
            render_mini_player_bar(frame, root[1], app, false, false);
        }
        MiniLayoutTier::SideBySide => {
            let root = Layout::default()
                .direction(Direction::Vertical)
                .constraints([Constraint::Min(5), Constraint::Length(4)])
                .split(area);
            let font_size = app.picker.font_size();
            let fw = font_size.width;
            let fh = font_size.height;
            let inner_h = root[0].height.saturating_sub(2) as u32;
            let ideal_art_w = ((inner_h * fh.max(1) as u32) / fw.max(1) as u32) as u16 + 4;
            let max_art_w = (root[0].width * 50 / 100).max(14);
            let art_w = ideal_art_w.clamp(14.min(max_art_w), max_art_w);
            let cols = Layout::default()
                .direction(Direction::Horizontal)
                .constraints([Constraint::Length(art_w), Constraint::Min(16)])
                .split(root[0]);
            now_playing::render_artwork(frame, cols[0], app);
            now_playing::render_lyrics(frame, cols[1], app);
            render_mini_player_bar(frame, root[1], app, false, false);
        }
    }
}

fn render_mini_player_bar(
    frame: &mut Frame<'_>,
    area: Rect,
    app: &mut App,
    allow_lyric_row: bool,
    standalone_box: bool,
) {
    app.ui_rects.player_bar = area;
    let block = if standalone_box {
        Block::default()
            .borders(Borders::ALL)
            .border_type(BorderType::Rounded)
            .border_style(Style::default().fg(app.theme.border))
            .style(Style::default().bg(app.theme.surface).fg(app.theme.fg))
    } else {
        Block::default()
            .borders(Borders::TOP)
            .border_type(BorderType::Plain)
            .padding(Padding::new(1, 1, 0, 0))
            .border_style(Style::default().fg(app.theme.border))
            .style(Style::default().bg(app.theme.surface).fg(app.theme.fg))
    };
    let inner = block.inner(area);
    frame.render_widget(block, area);

    if inner.height == 0 || inner.width == 0 {
        app.ui_rects.player_top = Rect::default();
        app.ui_rects.progress_bar = Rect::default();
        app.ui_rects.volume_bar = Rect::default();
        app.ui_rects.ctrl_prev = Rect::default();
        app.ui_rects.ctrl_play = Rect::default();
        app.ui_rects.ctrl_next = Rect::default();
        app.ui_rects.btn_mini = Rect::default();
        return;
    }

    let show_lyric = allow_lyric_row && inner.height >= 4;
    let row_constraints = if show_lyric {
        vec![
            Constraint::Length(1),
            Constraint::Length(1),
            Constraint::Length(1),
            Constraint::Length(1),
        ]
    } else if inner.height >= 3 {
        vec![
            Constraint::Length(1),
            Constraint::Length(1),
            Constraint::Length(1),
        ]
    } else if inner.height == 2 {
        vec![Constraint::Length(1), Constraint::Length(1)]
    } else {
        vec![Constraint::Length(1)]
    };

    let rows = Layout::default()
        .direction(Direction::Vertical)
        .constraints(row_constraints)
        .split(inner);

    app.ui_rects.volume_bar = Rect::default();

    let s = sonata_runtime::i18n::strings(app.config.language);
    let raw_title = match app.playback.current_track() {
        Some(t) => format!(
            "{}{}{}",
            sanitize_tui_text(&t.title),
            icons::DOT_SEP,
            sanitize_tui_text(&t.artist)
        ),
        None => s.no_track_playing.to_string(),
    };
    if rows[0].width >= 12 {
        let top_cols = Layout::default()
            .direction(Direction::Horizontal)
            .constraints([Constraint::Min(6), Constraint::Length(4)])
            .split(rows[0]);
        app.ui_rects.player_top = top_cols[0];
        app.ui_rects.btn_mini = Rect {
            x: top_cols[1].x + 1,
            y: top_cols[1].y,
            width: 3,
            height: 1,
        };
        let top_line = Line::from(Span::styled(
            icons::truncate_display(&raw_title, top_cols[0].width as usize),
            Style::default()
                .fg(app.theme.accent)
                .add_modifier(Modifier::BOLD),
        ));
        frame.render_widget(
            Paragraph::new(top_line).alignment(Alignment::Center),
            top_cols[0],
        );
        frame.render_widget(
            Paragraph::new(icons::center_in_cells(icons::MINI_EXPAND, 3))
                .alignment(Alignment::Center)
                .style(Style::default().fg(app.theme.muted)),
            app.ui_rects.btn_mini,
        );
    } else {
        app.ui_rects.player_top = rows[0];
        app.ui_rects.btn_mini = Rect::default();
        let top_line = Line::from(Span::styled(
            icons::truncate_display(&raw_title, rows[0].width as usize),
            Style::default()
                .fg(app.theme.accent)
                .add_modifier(Modifier::BOLD),
        ));
        frame.render_widget(
            Paragraph::new(top_line).alignment(Alignment::Center),
            rows[0],
        );
    }

    let (progress_row, ctrl_row) = if show_lyric {
        let lyric_line = now_playing::active_karaoke_line(app).unwrap_or_else(|| {
            Line::from(Span::styled(
                icons::NOTE,
                Style::default().fg(app.theme.muted),
            ))
        });
        frame.render_widget(
            Paragraph::new(lyric_line).alignment(Alignment::Center),
            rows[1],
        );
        (Some(rows[2]), Some(rows[3]))
    } else if rows.len() >= 3 {
        (Some(rows[1]), Some(rows[2]))
    } else if rows.len() == 2 {
        (Some(rows[1]), None)
    } else {
        (None, None)
    };

    if let Some(p_row) = progress_row {
        render_progress_row(frame, p_row, app);
    } else {
        app.ui_rects.progress_bar = Rect::default();
    }

    let Some(c_row) = ctrl_row else {
        app.ui_rects.ctrl_prev = Rect::default();
        app.ui_rects.ctrl_play = Rect::default();
        app.ui_rects.ctrl_next = Rect::default();
        return;
    };

    let play_glyph = if app.playback.loading_track {
        icons::LOADING
    } else if app.playback.paused {
        icons::PLAY
    } else {
        icons::PAUSE
    };
    let full_prev = format!(" {} {} ", icons::PREV_SHORT, s.prev_short);
    let full_play = if app.playback.paused {
        format!(" {play_glyph} {} ", s.play)
    } else {
        format!(" {play_glyph} {} ", s.pause)
    };
    let full_next = format!(" {} {} ", s.next_short, icons::NEXT_SHORT);
    let full_prev_w = (icons::display_width(&full_prev) as u16).max(8);
    let full_play_w = (icons::display_width(&full_play) as u16 + 2).max(11);
    let full_next_w = (icons::display_width(&full_next) as u16).max(8);
    let (prev_lbl, play_lbl, next_lbl, prev_w, play_w, next_w) =
        if inner.width >= full_prev_w + full_play_w + full_next_w + 2 {
            (
                full_prev,
                full_play,
                full_next,
                full_prev_w,
                full_play_w,
                full_next_w,
            )
        } else {
            (
                icons::center_in_cells(icons::PREV_SHORT, 3),
                icons::center_in_cells(play_glyph, 3),
                icons::center_in_cells(icons::NEXT_SHORT, 3),
                3u16,
                3u16,
                3u16,
            )
        };

    let ctrl_cols = Layout::default()
        .direction(Direction::Horizontal)
        .constraints([
            Constraint::Fill(1),
            Constraint::Length(prev_w),
            Constraint::Length(play_w),
            Constraint::Length(next_w),
            Constraint::Fill(1),
        ])
        .split(c_row);

    app.ui_rects.ctrl_prev = ctrl_cols[1];
    app.ui_rects.ctrl_play = ctrl_cols[2];
    app.ui_rects.ctrl_next = ctrl_cols[3];

    frame.render_widget(
        Paragraph::new(prev_lbl)
            .alignment(Alignment::Center)
            .style(Style::default().fg(app.theme.fg)),
        ctrl_cols[1],
    );
    frame.render_widget(
        Paragraph::new(play_lbl).alignment(Alignment::Center).style(
            Style::default()
                .fg(app.theme.accent)
                .add_modifier(Modifier::BOLD),
        ),
        ctrl_cols[2],
    );
    frame.render_widget(
        Paragraph::new(next_lbl)
            .alignment(Alignment::Center)
            .style(Style::default().fg(app.theme.fg)),
        ctrl_cols[3],
    );
}

fn render_top_masthead(frame: &mut Frame<'_>, area: Rect, app: &App) {
    let right_w = (area.width / 4).clamp(10, 26);
    let cols = Layout::default()
        .direction(Direction::Horizontal)
        .constraints([
            Constraint::Length(12),
            Constraint::Min(10),
            Constraint::Length(right_w),
        ])
        .split(area);

    let bg = Style::default().bg(app.theme.surface);
    frame.render_widget(Block::default().style(bg), area);

    frame.render_widget(
        Paragraph::new(Line::from(vec![
            Span::styled(
                format!(" {} ", icons::BRAND_BAR),
                Style::default()
                    .fg(app.theme.accent)
                    .add_modifier(Modifier::BOLD),
            ),
            Span::styled(
                "SONATA",
                Style::default()
                    .fg(app.theme.fg)
                    .add_modifier(Modifier::BOLD),
            ),
        ]))
        .style(bg),
        cols[0],
    );

    let center_raw = if app.playback.current_track().is_some() {
        let badge = app
            .playback
            .stream_badge
            .strip_suffix(" · Cached")
            .unwrap_or(&app.playback.stream_badge);
        let clean = sanitize_tui_text(badge);
        if clean.trim().is_empty() {
            app.library_source_label(app.active_source).to_string()
        } else {
            clean
        }
    } else {
        app.library_source_label(app.active_source).to_string()
    };
    let center_text = icons::truncate_display(&center_raw, cols[1].width as usize);
    frame.render_widget(
        Paragraph::new(Line::from(Span::styled(
            center_text,
            Style::default().fg(app.theme.muted),
        )))
        .alignment(Alignment::Center)
        .style(bg),
        cols[1],
    );

    let raw_right = app
        .active_profile
        .as_ref()
        .map(|p| p.name.trim())
        .filter(|n| !n.is_empty())
        .map(sanitize_tui_text)
        .unwrap_or_else(|| app.library_source_label(app.active_source).to_string());
    let right_label = icons::truncate_display(&raw_right, right_w.saturating_sub(4) as usize);
    frame.render_widget(
        Paragraph::new(Line::from(vec![
            Span::styled(right_label, Style::default().fg(app.theme.muted)),
            Span::styled(
                format!("  {} ", icons::HELP),
                Style::default().fg(app.theme.fg),
            ),
        ]))
        .alignment(Alignment::Right)
        .style(bg),
        cols[2],
    );
}

fn render_player_bar(frame: &mut Frame<'_>, area: Rect, app: &mut App) {
    app.ui_rects.player_bar = area;
    app.ui_rects.ctrl_prev = Rect::default();
    app.ui_rects.ctrl_play = Rect::default();
    app.ui_rects.ctrl_next = Rect::default();
    app.ui_rects.ctrl_like = Rect::default();
    app.ui_rects.btn_eq = Rect::default();
    app.ui_rects.btn_stats = Rect::default();
    app.ui_rects.btn_settings = Rect::default();
    app.ui_rects.btn_help = Rect::default();
    app.ui_rects.btn_mini = Rect::default();
    app.ui_rects.ctrl_shuffle = Rect::default();
    app.ui_rects.ctrl_repeat = Rect::default();

    let block = Block::default()
        .borders(Borders::TOP)
        .border_type(BorderType::Plain)
        .padding(Padding::new(1, 1, 0, 0))
        .border_style(Style::default().fg(app.theme.border))
        .style(Style::default().bg(app.theme.surface).fg(app.theme.fg));
    let inner = block.inner(area);
    frame.render_widget(block, area);

    let rows = Layout::default()
        .direction(Direction::Vertical)
        .constraints([
            Constraint::Length(1),
            Constraint::Length(1),
            Constraint::Length(1),
        ])
        .split(inner);

    app.ui_rects.progress_bar = rows[1];

    let quality_badge = sanitize_tui_text(
        app.playback
            .stream_badge
            .strip_suffix(" · Cached")
            .unwrap_or(&app.playback.stream_badge),
    );
    let max_badge_w = 22usize;
    let badge_text = icons::truncate_display(&quality_badge, max_badge_w);
    let badge_w = if badge_text.is_empty() {
        0u16
    } else {
        (icons::display_width(&badge_text) as u16 + 1).min(max_badge_w as u16 + 1)
    };

    let s = sonata_runtime::i18n::strings(app.config.language);
    let cur_liked = app
        .playback
        .current_track()
        .is_some_and(|t| app.liked_track_ids.contains(&t.id));
    let like_style = if cur_liked {
        Style::default()
            .fg(app.theme.accent)
            .add_modifier(Modifier::BOLD)
    } else {
        Style::default().fg(app.theme.muted)
    };
    let eq_style = if app.config.eq_enabled {
        Style::default()
            .fg(app.theme.accent)
            .add_modifier(Modifier::BOLD)
    } else {
        Style::default().fg(app.theme.muted)
    };
    let muted = Style::default().fg(app.theme.muted);

    let like_icon = if cur_liked {
        icons::LIKED
    } else {
        icons::UNLIKED
    };
    let wide_like = format!("{like_icon} Like");
    let wide_eq = format!("{} EQ", icons::EQ);
    let wide_stats = format!("{} Stats", icons::STATS);
    let wide_cfg = format!("{} Cfg", icons::SETTINGS);
    let (chip_gap, chips): (&str, [(&str, Style, u8); 6]) = if inner.width >= 108 {
        (
            " ",
            [
                (wide_like.as_str(), like_style, 0u8),
                (wide_eq.as_str(), eq_style, 1u8),
                (wide_stats.as_str(), muted, 2u8),
                (wide_cfg.as_str(), muted, 3u8),
                (icons::HELP, muted, 4u8),
                (icons::MINI_EXPAND, muted, 5u8),
            ],
        )
    } else {
        (
            " ",
            [
                (like_icon, like_style, 0u8),
                (icons::EQ, eq_style, 1u8),
                (icons::STATS, muted, 2u8),
                (icons::SETTINGS, muted, 3u8),
                (icons::HELP, muted, 4u8),
                (icons::MINI_EXPAND, muted, 5u8),
            ],
        )
    };
    let chips_w: u16 = chips
        .iter()
        .enumerate()
        .map(|(i, (txt, _, _))| {
            icons::display_width(txt) as u16 + if i > 0 { chip_gap.len() as u16 } else { 0 }
        })
        .sum();
    let transport_w = 9u16; // " prev " (3) + " play " (3) + " next " (3)
    let show_chips = inner.width >= transport_w + 1 + chips_w + badge_w + 18;
    let left_w = if show_chips {
        transport_w + 1 + chips_w
    } else {
        transport_w
    };

    let top_cols = Layout::default()
        .direction(Direction::Horizontal)
        .constraints([
            Constraint::Length(left_w),
            Constraint::Min(12),
            Constraint::Length(badge_w),
        ])
        .split(rows[0]);

    app.ui_rects.player_top = top_cols[1];

    let play_icon = if app.playback.loading_track {
        icons::LOADING
    } else if app.playback.paused {
        icons::PLAY
    } else {
        icons::PAUSE
    };

    let ctrl_cols = Layout::default()
        .direction(Direction::Horizontal)
        .constraints([
            Constraint::Length(3),
            Constraint::Length(3),
            Constraint::Length(3),
            Constraint::Fill(1),
        ])
        .split(top_cols[0]);
    app.ui_rects.ctrl_prev = ctrl_cols[0];
    app.ui_rects.ctrl_play = ctrl_cols[1];
    app.ui_rects.ctrl_next = ctrl_cols[2];

    frame.render_widget(
        Paragraph::new(icons::center_in_cells(icons::PREV, 3))
            .alignment(Alignment::Center)
            .style(Style::default().fg(app.theme.fg)),
        ctrl_cols[0],
    );
    frame.render_widget(
        Paragraph::new(icons::center_in_cells(play_icon, 3))
            .alignment(Alignment::Center)
            .style(
                Style::default()
                    .fg(app.theme.accent)
                    .add_modifier(Modifier::BOLD),
            ),
        ctrl_cols[1],
    );
    frame.render_widget(
        Paragraph::new(icons::center_in_cells(icons::NEXT, 3))
            .alignment(Alignment::Center)
            .style(Style::default().fg(app.theme.fg)),
        ctrl_cols[2],
    );

    if show_chips && ctrl_cols[3].width > chips_w {
        let mut spans: Vec<Span<'_>> = Vec::with_capacity(chips.len() * 2 + 1);
        spans.push(Span::raw(" "));
        let mut x_off = ctrl_cols[3].x.saturating_add(1);
        let max_x = ctrl_cols[3].x + ctrl_cols[3].width;
        for (i, (txt, style, id)) in chips.into_iter().enumerate() {
            if i > 0 {
                spans.push(Span::styled(chip_gap, muted));
                x_off = x_off.saturating_add(chip_gap.len() as u16);
            }
            let w = icons::display_width(txt) as u16;
            if x_off < max_x {
                let r = Rect {
                    x: x_off,
                    y: ctrl_cols[3].y,
                    width: w.min(max_x.saturating_sub(x_off)),
                    height: 1,
                };
                match id {
                    0 => app.ui_rects.ctrl_like = r,
                    1 => app.ui_rects.btn_eq = r,
                    2 => app.ui_rects.btn_stats = r,
                    3 => app.ui_rects.btn_settings = r,
                    4 => app.ui_rects.btn_help = r,
                    5 => app.ui_rects.btn_mini = r,
                    _ => {}
                }
            }
            x_off = x_off.saturating_add(w);
            spans.push(Span::styled(txt, style));
        }
        frame.render_widget(Paragraph::new(Line::from(spans)), ctrl_cols[3]);
    }

    let (title, artist) = match app.playback.current_track() {
        Some(t) => (t.title.as_str(), t.artist.as_str()),
        None => (s.no_track_playing, s.pick_track_hint),
    };
    let title_budget = top_cols[1].width.saturating_sub(2) as usize;
    let clean_title = sanitize_tui_text(title);
    let clean_artist = sanitize_tui_text(artist);
    let combined = format!("{clean_title}{}{clean_artist}", icons::DOT_SEP);
    let title_line = if icons::display_width(&combined) <= title_budget {
        Line::from(vec![
            Span::styled(
                clean_title,
                Style::default()
                    .fg(app.theme.fg)
                    .add_modifier(Modifier::BOLD),
            ),
            Span::styled(
                format!("{}{clean_artist}", icons::DOT_SEP),
                Style::default().fg(app.theme.muted),
            ),
        ])
    } else {
        let half = (title_budget.saturating_sub(3) * 3) / 5;
        let t_cut = icons::truncate_display(&clean_title, half.max(4));
        let rem = title_budget.saturating_sub(icons::display_width(&t_cut) + 3);
        if rem >= 4 {
            let a_cut = icons::truncate_display(&clean_artist, rem);
            Line::from(vec![
                Span::styled(
                    t_cut,
                    Style::default()
                        .fg(app.theme.fg)
                        .add_modifier(Modifier::BOLD),
                ),
                Span::styled(
                    format!("{}{a_cut}", icons::DOT_SEP),
                    Style::default().fg(app.theme.muted),
                ),
            ])
        } else {
            Line::from(Span::styled(
                icons::truncate_display(&clean_title, title_budget),
                Style::default()
                    .fg(app.theme.fg)
                    .add_modifier(Modifier::BOLD),
            ))
        }
    };
    frame.render_widget(
        Paragraph::new(title_line).alignment(Alignment::Center),
        top_cols[1],
    );

    if badge_w > 0 {
        let badges = Line::from(Span::styled(
            format!(" {badge_text}"),
            Style::default()
                .fg(app.theme.success)
                .add_modifier(Modifier::BOLD),
        ));
        frame.render_widget(
            Paragraph::new(badges).alignment(Alignment::Right),
            top_cols[2],
        );
    }

    render_progress_row(frame, rows[1], app);

    let slider_w: u16 = if inner.width >= 100 { 10 } else { 7 };
    let vol_icon = if app.playback.volume == 0 {
        icons::VOLUME_MUTE
    } else {
        icons::VOLUME
    };
    let vol_lbl = format!("{vol_icon} ");
    let vol_lbl_w = (icons::display_width(&vol_lbl) as u16).max(2);
    let vol_pct_w: u16 = 5; // " 100%"
    let vol_total_w = vol_lbl_w + slider_w + vol_pct_w;

    let has_update = app
        .update_info
        .as_ref()
        .is_some_and(|info| info.update_available);
    let right_footer = if !app.status_line.trim().is_empty() {
        let max_chars = (inner.width / 3).clamp(12, 38) as usize;
        let clean_status = sanitize_tui_text(app.status_line.trim());
        let status = icons::truncate_display(&clean_status, max_chars);
        Line::from(Span::styled(status, Style::default().fg(app.theme.fg)))
    } else if inner.width >= 112 {
        let mut spans = Vec::new();
        if has_update {
            spans.push(Span::styled(
                format!("{} {}{}", icons::BULLET, s.update_label, icons::DOT_SEP),
                Style::default()
                    .fg(app.theme.warning)
                    .add_modifier(Modifier::BOLD),
            ));
        }
        spans.extend([
            Span::styled(
                format!("{} ", s.theme_label),
                Style::default().fg(app.theme.muted),
            ),
            Span::styled("(t)", Style::default().fg(app.theme.fg)),
            Span::styled(
                format!("{}{} ", icons::DOT_SEP, s.settings),
                Style::default().fg(app.theme.muted),
            ),
            Span::styled("(S)", Style::default().fg(app.theme.fg)),
            Span::styled(
                format!("{}{} ", icons::DOT_SEP, s.keys_label),
                Style::default().fg(app.theme.muted),
            ),
            Span::styled("(k)", Style::default().fg(app.theme.fg)),
        ]);
        Line::from(spans)
    } else {
        let mut spans = Vec::new();
        if has_update {
            spans.push(Span::styled(
                format!("{} ", icons::BULLET),
                Style::default()
                    .fg(app.theme.warning)
                    .add_modifier(Modifier::BOLD),
            ));
        }
        spans.extend([
            Span::styled("(t)", Style::default().fg(app.theme.fg)),
            Span::styled(icons::DOT_SEP, Style::default().fg(app.theme.muted)),
            Span::styled("(S)", Style::default().fg(app.theme.fg)),
            Span::styled(icons::DOT_SEP, Style::default().fg(app.theme.muted)),
            Span::styled("(k)", Style::default().fg(app.theme.fg)),
        ]);
        Line::from(spans)
    };
    let right_w = (right_footer.width() as u16).min(inner.width / 3).max(11);

    let bot_cols = Layout::default()
        .direction(Direction::Horizontal)
        .constraints([
            Constraint::Length(vol_total_w),
            Constraint::Min(12),
            Constraint::Length(right_w),
        ])
        .split(rows[2]);

    let vol_cols = Layout::default()
        .direction(Direction::Horizontal)
        .constraints([
            Constraint::Length(vol_lbl_w),
            Constraint::Length(slider_w),
            Constraint::Length(vol_pct_w),
        ])
        .split(bot_cols[0]);
    app.ui_rects.volume_bar = vol_cols[1];
    app.ui_rects.ctrl_mute = vol_cols[0];

    frame.render_widget(
        Paragraph::new(Span::styled(vol_lbl, Style::default().fg(app.theme.muted))),
        vol_cols[0],
    );
    let vol_ratio = (app.playback.volume as f64 / 100.0).clamp(0.0, 1.0);
    frame.render_widget(
        Paragraph::new(slider_line(
            vol_ratio,
            vol_cols[1].width as usize,
            app.theme.accent,
            app.theme.highlight_fg,
            app.theme.border,
        )),
        vol_cols[1],
    );
    frame.render_widget(
        Paragraph::new(Span::styled(
            format!(" {:>3}%", app.playback.volume),
            Style::default()
                .fg(app.theme.fg)
                .add_modifier(Modifier::BOLD),
        )),
        vol_cols[2],
    );

    let shuffle_style = if app.playback.shuffle {
        Style::default()
            .fg(app.theme.accent)
            .add_modifier(Modifier::BOLD)
    } else {
        Style::default().fg(app.theme.muted)
    };
    let repeat_style = if app.playback.repeat != RepeatMode::Off {
        Style::default()
            .fg(app.theme.accent)
            .add_modifier(Modifier::BOLD)
    } else {
        Style::default().fg(app.theme.muted)
    };
    let repeat_icon = match app.playback.repeat {
        RepeatMode::One => icons::REPEAT_ONE,
        _ => icons::REPEAT,
    };

    let mut mode_spans = if bot_cols[1].width >= 36 {
        vec![
            Span::styled(
                format!(
                    "{} {}",
                    icons::SHUFFLE,
                    if app.playback.shuffle {
                        s.shuffle_on
                    } else {
                        s.shuffle_off
                    }
                ),
                shuffle_style,
            ),
            Span::styled(icons::DOT_SEP, Style::default().fg(app.theme.border)),
            Span::styled(
                format!(
                    "{repeat_icon} {}",
                    match app.playback.repeat {
                        RepeatMode::Off => s.repeat_off,
                        RepeatMode::All => s.repeat_all,
                        RepeatMode::One => s.repeat_one,
                    }
                ),
                repeat_style,
            ),
            Span::styled(icons::DOT_SEP, Style::default().fg(app.theme.border)),
            Span::styled(
                if app.config.autoplay {
                    format!("{} AUTO", icons::BULLET)
                } else {
                    "AUTO".to_string()
                },
                if app.config.autoplay {
                    Style::default()
                        .fg(app.theme.accent)
                        .add_modifier(Modifier::BOLD)
                } else {
                    Style::default().fg(app.theme.muted)
                },
            ),
        ]
    } else {
        vec![
            Span::styled(
                format!(
                    "{} {}",
                    icons::SHUFFLE,
                    if app.playback.shuffle {
                        s.on_label
                    } else {
                        s.off
                    }
                ),
                shuffle_style,
            ),
            Span::styled(icons::DOT_SEP, Style::default().fg(app.theme.border)),
            Span::styled(
                format!(
                    "{repeat_icon} {}",
                    sonata_runtime::i18n::repeat_mode_label(
                        app.config.language,
                        app.playback.repeat
                    )
                ),
                repeat_style,
            ),
        ]
    };
    if (app.playback_speed - 1.0).abs() > 0.01 {
        mode_spans.push(Span::styled(
            icons::DOT_SEP,
            Style::default().fg(app.theme.border),
        ));
        mode_spans.push(Span::styled(
            format!("{:.2}x", app.playback_speed),
            Style::default()
                .fg(app.theme.accent)
                .add_modifier(Modifier::BOLD),
        ));
    }
    if app.skip_silence {
        mode_spans.push(Span::styled(
            icons::DOT_SEP,
            Style::default().fg(app.theme.border),
        ));
        mode_spans.push(Span::styled(
            s.skip_label,
            Style::default()
                .fg(app.theme.accent)
                .add_modifier(Modifier::BOLD),
        ));
    }
    if let Some(rem) = app.sleep_timer_remaining_secs() {
        mode_spans.push(Span::styled(
            icons::DOT_SEP,
            Style::default().fg(app.theme.border),
        ));
        mode_spans.push(Span::styled(
            format!(
                "{} {}",
                icons::SLEEP,
                crate::app::playback::format_sleep_countdown(rem)
            ),
            Style::default()
                .fg(app.theme.warning)
                .add_modifier(Modifier::BOLD),
        ));
    }
    let modes_line = Line::from(mode_spans);
    let total_mode_w = (modes_line.width() as u16).min(bot_cols[1].width);
    let mut mode_x = bot_cols[1].x + bot_cols[1].width.saturating_sub(total_mode_w) / 2;
    let mode_end = bot_cols[1].x + bot_cols[1].width;
    for (idx, span) in modes_line.spans.iter().enumerate() {
        let w = span.width() as u16;
        if mode_x < mode_end {
            let clipped = w.min(mode_end.saturating_sub(mode_x));
            let r = Rect {
                x: mode_x,
                y: bot_cols[1].y,
                width: clipped,
                height: 1,
            };
            if idx == 0 {
                app.ui_rects.ctrl_shuffle = r;
            } else if idx == 2 {
                app.ui_rects.ctrl_repeat = r;
            }
        }
        mode_x = mode_x.saturating_add(w);
    }
    frame.render_widget(
        Paragraph::new(modes_line).alignment(Alignment::Center),
        bot_cols[1],
    );

    if app.status_line.trim().is_empty() && bot_cols[2].width >= 10 {
        let rx = bot_cols[2].x + bot_cols[2].width.saturating_sub(right_w);
        if app.ui_rects.btn_help.width == 0 {
            app.ui_rects.btn_help = Rect {
                x: bot_cols[2].x + bot_cols[2].width.saturating_sub(3),
                y: bot_cols[2].y,
                width: 3,
                height: 1,
            };
        }
        if app.ui_rects.btn_settings.width == 0 {
            app.ui_rects.btn_settings = Rect {
                x: rx.saturating_add(right_w / 3),
                y: bot_cols[2].y,
                width: (right_w / 3).max(3),
                height: 1,
            };
        }
    }
    frame.render_widget(
        Paragraph::new(right_footer).alignment(Alignment::Right),
        bot_cols[2],
    );
}

fn slider_line(
    ratio: f64,
    width: usize,
    fill_fg: Color,
    thumb_fg: Color,
    empty_fg: Color,
) -> Line<'static> {
    if width == 0 {
        return Line::default();
    }
    let thumb_idx = ((ratio.clamp(0.0, 1.0) * (width.saturating_sub(1)) as f64).round() as usize)
        .min(width - 1);
    let mut spans = Vec::with_capacity(3);
    if thumb_idx > 0 {
        spans.push(Span::styled(
            "━".repeat(thumb_idx),
            Style::default().fg(fill_fg),
        ));
    }
    spans.push(Span::styled("●", Style::default().fg(thumb_fg)));
    let rest = width.saturating_sub(thumb_idx + 1);
    if rest > 0 {
        spans.push(Span::styled(
            "─".repeat(rest),
            Style::default().fg(empty_fg),
        ));
    }
    Line::from(spans)
}

fn render_progress_row(frame: &mut Frame<'_>, area: Rect, app: &mut App) {
    let pos = app.interpolated_position();
    let dur = app.playback.duration_secs.max(1.0);
    let ratio = (pos / dur).clamp(0.0, 1.0);
    let left_label = format!(" {:<5} ", format_duration(Some(pos as u64)));
    let right_label = format!(
        " {:>5} ",
        format_duration(Some(app.playback.duration_secs as u64))
    );

    let cols = Layout::default()
        .direction(Direction::Horizontal)
        .constraints([
            Constraint::Length(left_label.chars().count() as u16),
            Constraint::Min(8),
            Constraint::Length(right_label.chars().count() as u16),
        ])
        .split(area);

    app.ui_rects.progress_bar = cols[1];

    frame.render_widget(
        Paragraph::new(Span::styled(left_label, Style::default().fg(app.theme.fg))),
        cols[0],
    );
    frame.render_widget(
        Paragraph::new(slider_line(
            ratio,
            cols[1].width as usize,
            app.theme.accent,
            app.theme.highlight_fg,
            app.theme.border,
        )),
        cols[1],
    );
    frame.render_widget(
        Paragraph::new(Span::styled(
            right_label,
            Style::default().fg(app.theme.muted),
        )),
        cols[2],
    );
}

#[cfg(test)]
mod tests {
    use super::{
        is_auto_compact, mini_layout_tier, sanitize_tui_text, slider_line, MiniLayoutTier,
    };
    use ratatui::layout::Rect;
    use ratatui::style::Color;

    #[test]
    fn slider_line_renders_thumb_at_exact_endpoints_and_midpoint() {
        let start = slider_line(0.0, 10, Color::Red, Color::White, Color::Gray);
        assert_eq!(start.to_string(), "●─────────");

        let mid = slider_line(0.5, 11, Color::Red, Color::White, Color::Gray);
        assert_eq!(mid.to_string(), "━━━━━●─────");

        let end = slider_line(1.0, 10, Color::Red, Color::White, Color::Gray);
        assert_eq!(end.to_string(), "━━━━━━━━━●");
    }

    #[test]
    fn auto_compact_and_mini_tiers_follow_responsive_thresholds() {
        assert!(!is_auto_compact(Rect::new(0, 0, 90, 20)));
        assert!(is_auto_compact(Rect::new(0, 0, 89, 20)));
        assert!(is_auto_compact(Rect::new(0, 0, 90, 19)));

        assert_eq!(
            mini_layout_tier(Rect::new(0, 0, 60, 13)),
            MiniLayoutTier::SideBySide
        );
        assert_eq!(
            mini_layout_tier(Rect::new(0, 0, 59, 13)),
            MiniLayoutTier::ArtworkOrLyric
        );
        assert_eq!(
            mini_layout_tier(Rect::new(0, 0, 60, 12)),
            MiniLayoutTier::ArtworkOrLyric
        );
        assert_eq!(
            mini_layout_tier(Rect::new(0, 0, 36, 10)),
            MiniLayoutTier::ArtworkOrLyric
        );
        assert_eq!(
            mini_layout_tier(Rect::new(0, 0, 35, 10)),
            MiniLayoutTier::UltraCompact
        );
        assert_eq!(
            mini_layout_tier(Rect::new(0, 0, 36, 9)),
            MiniLayoutTier::UltraCompact
        );
    }

    #[test]
    fn sanitize_tui_text_strips_ansi_control_and_bidi_overrides() {
        assert_eq!(
            sanitize_tui_text("\x1b[31mRed\x1b[0m \x1b[2J\x1b[HTitle"),
            "Red Title"
        );
        assert_eq!(
            sanitize_tui_text("\x1b]0;Pwned Title\x07Song \x1b]52;c;ZGF0YQ==\x1b\\Name"),
            "Song Name"
        );
        assert_eq!(
            sanitize_tui_text("\x1b_Ga=T,f=100;AAAA\x1b\\Clean"),
            "Clean"
        );
        assert_eq!(
            sanitize_tui_text("a\x00b\rc\nd\x1fe\x7ff\u{0085}g\u{009b}31mh"),
            "abcdefgh"
        );
        assert_eq!(
            sanitize_tui_text("safe\u{202E}evil\u{202C}\u{2066}iso\u{2069}ok"),
            "safeevilisook"
        );
        assert_eq!(
            sanitize_tui_text("İstanbul şarkı · こんにちは 🎵"),
            "İstanbul şarkı · こんにちは 🎵"
        );
    }

    #[tokio::test]
    async fn full_frame_renders_cleanly_across_five_terminal_sizes() {
        use crate::app::{App, TuiLibrarySource};
        use ratatui::backend::TestBackend;
        use ratatui::Terminal;
        use sonata_core::lyrics::{LyricLine, LyricsState};
        use sonata_core::providers::servers::{ServerKind, ServerProfile};
        use sonata_core::providers::{ProviderSource, Track};
        use sonata_runtime::config::AppConfig;

        let (mut app, _srx, _arx) = App::new_for_test(AppConfig {
            local_music_enabled: true,
            suppress_image_warning: true,
            ..Default::default()
        });
        app.server_profiles.push(ServerProfile {
            id: "srv-test-1".to_string(),
            name: "Home Jellyfin".to_string(),
            kind: ServerKind::Jellyfin,
            base_url: "http://127.0.0.1:8096".to_string(),
            enabled: true,
            username: Some("test-user".to_string()),
            password: None,
            api_key: None,
            access_token: None,
            user_id: None,
            bearer_token: None,
            library_ids: Vec::new(),
            share: None,
            domain: None,
            local_mount_path: None,
            allow_insecure_lan_http: false,
        });
        app.server_profiles.push(ServerProfile {
            id: "srv-test-2".to_string(),
            name: "Lab Subsonic".to_string(),
            kind: ServerKind::Subsonic,
            base_url: "http://127.0.0.1:4533".to_string(),
            enabled: true,
            username: Some("test-user".to_string()),
            password: None,
            api_key: None,
            access_token: None,
            user_id: None,
            bearer_token: None,
            library_ids: Vec::new(),
            share: None,
            domain: None,
            local_mount_path: None,
            allow_insecure_lan_http: false,
        });
        let track = Track {
            id: "test-track-1".to_string(),
            title: "Extremely Long Synthetic Test Track Title For Width Stress".to_string(),
            artist: "Synthetic Test Artist Featuring Another Test Performer".to_string(),
            album: "Test Album".to_string(),
            duration_secs: Some(245),
            thumbnail_url: None,
            source: ProviderSource::YouTubeMusic,
            audio_badge: Some("FLAC".to_string()),
            set_video_id: None,
            liked: true,
            album_id: None,
            is_explicit: false,
        };
        app.visible_tracks.push(track.clone());
        app.playback.queue.push(track);
        app.playback.current_index = Some(0);
        app.playback.stream_badge = "FLAC · 1411 kbps".to_string();
        app.playback.volume = 100;
        app.liked_track_ids.insert("test-track-1".to_string());
        app.lyrics = LyricsState::Synced(vec![LyricLine::new(
            0.0,
            "Synthetic lyric line checking clean wrapping",
        )]);
        app.active_source = TuiLibrarySource::Subsonic;

        for (w, h) in [(140, 42), (90, 20), (60, 13), (40, 11), (30, 8)] {
            let mut term = Terminal::new(TestBackend::new(w, h)).expect("test terminal");
            term.draw(|f| super::render(f, &mut app))
                .unwrap_or_else(|e| panic!("render failed at {w}x{h}: {e}"));

            if w >= 90 && h >= 20 {
                assert!(
                    app.ui_rects
                        .sidebar_source_tabs
                        .iter()
                        .any(|(_, s)| *s == TuiLibrarySource::Subsonic),
                    "active source tab missing at {w}x{h}"
                );
                assert!(app.ui_rects.ctrl_play.width > 0);
                assert!(app.ui_rects.volume_bar.width > 0);
                assert!(app.ui_rects.progress_bar.width > 0);
            } else {
                // Mini layout title rect and [+] expand button must never overlap.
                let pt = app.ui_rects.player_top;
                let bm = app.ui_rects.btn_mini;
                if bm.width > 0 {
                    assert!(
                        pt.x + pt.width <= bm.x,
                        "mini title overlaps [+] button at {w}x{h}: title={pt:?} btn={bm:?}"
                    );
                }
            }
        }
    }
}
