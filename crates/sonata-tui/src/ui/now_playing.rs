//! Now Playing column combining HD terminal artwork, DSP status badge, and vertically centered synced lyrics.
//!
//! 1. **Artwork (`render_artwork`)**: Renders square-fitted album cover art via Kitty, Sixel, or Halfblock protocols and shows the live Signal Path / DSP badge on the bottom border.
//! 2. **Centered Lyrics (`render_lyrics`)**: Anchors the active synced lyric line at vertical center (`visible_rows / 2`) with distance-graded brightness.

use super::icons;
use crate::app::App;
use ratatui::layout::{Alignment, Constraint, Direction, Layout, Rect};
use ratatui::style::{Color, Modifier, Style};
use ratatui::text::{Line, Span};
use ratatui::widgets::{Block, BorderType, Borders, Padding, Paragraph, Wrap};
use ratatui::Frame;
use ratatui_image::picker::ProtocolType;
use ratatui_image::{FilterType, FontSize, Resize, StatefulImage};
use sonata_core::lyrics::{active_line_index, LyricLine, LyricVoice, LyricsState};

pub(crate) fn render(frame: &mut Frame<'_>, area: Rect, app: &mut App) {
    app.ui_rects.left_col_area = area;
    let font_size = app.picker.font_size();
    let fw = font_size.width;
    let fh = font_size.height;
    let inner_w = area.width.saturating_sub(4).max(4) as u32;
    let ideal_art_h = ((inner_w * fw.max(1) as u32) / fh.max(1) as u32) as i32 + 2;
    let max_art_h = area.height.saturating_sub(6).max(6) as i32;
    let min_art_h = 6.min(max_art_h);
    let art_h =
        (ideal_art_h + app.config.art_height_offset as i32).clamp(min_art_h, max_art_h) as u16;

    let chunks = Layout::default()
        .direction(Direction::Vertical)
        .constraints([Constraint::Length(art_h), Constraint::Min(6)])
        .split(area);

    app.ui_rects.split_art_y = chunks[1].y;
    render_artwork(frame, chunks[0], app);
    render_lyrics(frame, chunks[1], app);
}

/// Fits an image of pixel dimensions `img_dims` (defaulting to square `1:1`) inside `inner`
/// while preserving its aspect ratio under terminal cell metrics `font_size`, centered.
pub(crate) fn fit_artwork_area(
    inner: Rect,
    font_size: FontSize,
    img_dims: Option<(u32, u32)>,
) -> Rect {
    if inner.width == 0 || inner.height == 0 {
        return Rect::default();
    }
    let fw = font_size.width.max(1) as f64;
    let fh = font_size.height.max(1) as f64;
    let (iw, ih) = img_dims.filter(|&(w, h)| w > 0 && h > 0).unwrap_or((1, 1));
    let target_aspect = iw as f64 / ih as f64;
    let avail_w = inner.width as f64 * fw;
    let avail_h = inner.height as f64 * fh;
    let (fit_w, fit_h) = if avail_w / avail_h > target_aspect {
        (avail_h * target_aspect, avail_h)
    } else {
        (avail_w, avail_w / target_aspect)
    };
    let w_cells = (fit_w / fw).round().clamp(1.0, inner.width as f64) as u16;
    let h_cells = (fit_h / fh).round().clamp(1.0, inner.height as f64) as u16;
    Rect {
        x: inner.x + (inner.width.saturating_sub(w_cells)) / 2,
        y: inner.y + (inner.height.saturating_sub(h_cells)) / 2,
        width: w_cells,
        height: h_cells,
    }
}

/// Snapshot of active audio DSP settings used to format the Now Playing signal path badge.
#[derive(Debug, Clone, Copy)]
pub(crate) struct DspStatusInput<'a> {
    pub lang: sonata_runtime::i18n::AppLanguage,
    pub skip_silence: bool,
    pub video_mode: bool,
    pub eq_enabled: bool,
    pub eq_bands_db: &'a [f32; sonata_runtime::config::EQ_BAND_COUNT],
    pub eq_preamp_db: f32,
    pub normalization_mode: sonata_runtime::config::NormalizationMode,
    pub playback_speed: f64,
    pub crossfade_secs: u8,
    pub audio_exclusive: bool,
    pub automix_enabled: bool,
}

/// Formats a concise localized DSP / Signal Path status badge and whether playback is bit-transparent.
pub(crate) fn format_dsp_status_badge(input: DspStatusInput<'_>) -> (String, bool) {
    let effective_crossfade = if input.video_mode || input.audio_exclusive {
        0
    } else {
        input.crossfade_secs
    };
    let effective_automix = !input.video_mode && !input.audio_exclusive && input.automix_enabled;
    let bit_transparent = sonata_runtime::player::mpv::is_bit_transparent_dsp(
        input.skip_silence,
        input.video_mode,
        input.eq_enabled,
        input.eq_bands_db,
        input.eq_preamp_db,
        input.normalization_mode,
        input.playback_speed,
        effective_crossfade,
        effective_automix,
    );
    let s = sonata_runtime::i18n::strings(input.lang);
    if bit_transparent {
        return (s.bit_transparent.to_string(), true);
    }

    let mut stages: Vec<String> = Vec::new();
    if sonata_runtime::player::mpv::is_effective_eq_active(
        input.eq_enabled,
        input.eq_bands_db,
        input.eq_preamp_db,
    ) {
        stages.push("EQ".to_string());
    }
    match input.normalization_mode {
        sonata_runtime::config::NormalizationMode::Off => {}
        sonata_runtime::config::NormalizationMode::ReplayGainTrack
        | sonata_runtime::config::NormalizationMode::ReplayGainAlbum => {
            stages.push("RG".to_string());
        }
        sonata_runtime::config::NormalizationMode::Dynamic => {
            stages.push(s.dsp_stage_dynamic.to_string());
        }
    }
    if input.skip_silence && !input.video_mode {
        stages.push(s.dsp_stage_skip_silence.to_string());
    }
    if effective_automix {
        stages.push(s.automix.to_string());
    } else if effective_crossfade > 0 {
        stages.push(format!("{} {effective_crossfade}s", s.dsp_stage_crossfade));
    }
    if (input.playback_speed - 1.0).abs() >= 0.01 {
        stages.push(format!("{:.2}x", input.playback_speed));
    }
    if stages.is_empty() {
        (s.bit_transparent.to_string(), true)
    } else {
        (stages.join(" · "), false)
    }
}

/// Formats a localized active Automix / dual-deck Mixing badge showing mode, optional BPM glide,
/// LoopMix bar count, and overlap completion percentage.
pub(crate) fn format_mixing_status_badge(
    lang: sonata_runtime::i18n::AppLanguage,
    mixing: &sonata_runtime::player::MixingState,
) -> String {
    let s = sonata_runtime::i18n::strings(lang);
    let mut parts = vec![s.mixing_label.to_string()];
    let kind_label = match (mixing.kind.as_str(), mixing.loop_bars) {
        ("loop_mix", Some(bars)) => sonata_runtime::i18n::format_mixing_loop_bars(lang, bars),
        ("beat_sync", _) => s.mixing_beat_sync.to_string(),
        _ => s.mixing_crossfade.to_string(),
    };
    parts.push(kind_label);
    if let (Some(out_bpm), Some(in_bpm)) = (mixing.out_bpm, mixing.in_bpm) {
        if out_bpm.is_finite() && in_bpm.is_finite() && out_bpm > 0.0 && in_bpm > 0.0 {
            parts.push(format!(
                "{}→{} BPM",
                out_bpm.round() as u32,
                in_bpm.round() as u32
            ));
        }
    }
    let progress = if mixing.progress.is_finite() {
        mixing.progress.clamp(0.0, 1.0)
    } else {
        0.0
    };
    let pct = (progress * 100.0).round() as u8;
    parts.push(format!("{pct}%"));
    parts.join(" · ")
}

fn truncate_badge_label(text: &str, max_chars: usize) -> String {
    if max_chars == 0 {
        return String::new();
    }
    if text.chars().count() <= max_chars {
        return text.to_string();
    }
    if max_chars == 1 {
        return "…".to_string();
    }
    let mut out: String = text.chars().take(max_chars - 1).collect();
    out.push('…');
    out
}

pub(crate) fn render_artwork(frame: &mut Frame<'_>, area: Rect, app: &mut App) {
    let s = sonata_runtime::i18n::strings(app.config.language);
    app.ui_rects.album_art_box = area;
    let has_motion = app.has_active_animated_artwork();
    let raw_art_title = if has_motion {
        s.tui_motion_cover
    } else {
        match app.picker.protocol_type() {
            ratatui_image::picker::ProtocolType::Halfblocks => s.tui_album_art_fallback,
            _ => s.tui_album_art,
        }
    };
    let clean_art_title = icons::truncate_display(
        &icons::strip_decorative_prefix(raw_art_title),
        area.width.saturating_sub(4) as usize,
    );
    let art_title = if clean_art_title.is_empty() {
        String::new()
    } else {
        format!(" {clean_art_title} ")
    };
    let mut block = Block::default()
        .title(art_title)
        .title_style(
            Style::default()
                .fg(app.theme.muted)
                .add_modifier(Modifier::BOLD),
        )
        .title_alignment(Alignment::Left)
        .borders(Borders::ALL)
        .border_type(BorderType::Rounded)
        .border_style(Style::default().fg(app.theme.border))
        .style(Style::default().bg(app.theme.surface).fg(app.theme.fg));

    if area.width >= 16 && area.height >= 4 {
        let max_badge_chars = area.width.saturating_sub(4) as usize;
        let (badge_text, badge_style) =
            if let Some(mixing) = app.mixing_state.as_ref().filter(|m| m.active) {
                let raw = format_mixing_status_badge(app.config.language, mixing);
                (
                    truncate_badge_label(&raw, max_badge_chars),
                    Style::default()
                        .fg(app.theme.accent)
                        .add_modifier(Modifier::BOLD),
                )
            } else {
                let (dsp_badge, bit_transparent) = format_dsp_status_badge(DspStatusInput {
                    lang: app.config.language,
                    skip_silence: app.config.skip_silence,
                    video_mode: app.video_mode,
                    eq_enabled: app.config.eq_enabled,
                    eq_bands_db: &app.config.eq_bands_db,
                    eq_preamp_db: app.config.eq_preamp_db,
                    normalization_mode: app.config.normalization_mode,
                    playback_speed: app.playback_speed,
                    crossfade_secs: sonata_runtime::config::sanitize_crossfade_secs(
                        app.config.crossfade_secs,
                    ),
                    audio_exclusive: app.config.audio_exclusive,
                    automix_enabled: app.config.automix_enabled,
                });
                let style = if bit_transparent {
                    Style::default().fg(app.theme.success)
                } else {
                    Style::default()
                        .fg(app.theme.accent)
                        .add_modifier(Modifier::BOLD)
                };
                (truncate_badge_label(&dsp_badge, max_badge_chars), style)
            };
        if !badge_text.is_empty() {
            block = block.title_bottom(
                Line::from(Span::styled(format!(" {badge_text} "), badge_style))
                    .alignment(Alignment::Center),
            );
        }
    }

    let inner = block.inner(area);
    frame.render_widget(block, area);

    let art_inner = if inner.width >= 14 {
        Rect {
            x: inner.x + 1,
            y: inner.y,
            width: inner.width - 2,
            height: inner.height,
        }
    } else {
        inner
    };

    if art_inner.width < 8 || art_inner.height < 4 {
        if app.last_art_rect.is_some() {
            app.last_art_rect = None;
            app.clear_kitty_images();
        }
        if inner.width > 0 && inner.height > 0 {
            let max_w = inner.width as usize;
            let lines = match app.playback.current_track() {
                Some(t) if inner.height >= 2 => {
                    let clean_title = super::sanitize_tui_text_cow(&t.title);
                    let clean_artist = super::sanitize_tui_text_cow(&t.artist);
                    vec![
                        Line::from(Span::styled(
                            icons::truncate_display_cow(&clean_title, max_w).into_owned(),
                            Style::default()
                                .fg(app.theme.accent)
                                .add_modifier(Modifier::BOLD),
                        )),
                        Line::from(Span::styled(
                            icons::truncate_display_cow(&clean_artist, max_w).into_owned(),
                            Style::default().fg(app.theme.muted),
                        )),
                    ]
                }
                Some(t) => {
                    let clean_title = super::sanitize_tui_text_cow(&t.title);
                    vec![Line::from(Span::styled(
                        icons::truncate_display_cow(&clean_title, max_w).into_owned(),
                        Style::default()
                            .fg(app.theme.accent)
                            .add_modifier(Modifier::BOLD),
                    ))]
                }
                None => vec![Line::from(Span::styled(
                    icons::truncate_display_cow(s.no_track_playing, max_w).into_owned(),
                    Style::default().fg(app.theme.muted),
                ))],
            };
            let pad_top = inner.height.saturating_sub(lines.len() as u16) / 2;
            let mut padded = vec![Line::raw(""); pad_top as usize];
            padded.extend(lines);
            frame.render_widget(Paragraph::new(padded).alignment(Alignment::Center), inner);
        }
        return;
    }

    let img_dims = if has_motion { None } else { app.album_art_dims };
    if app.picker.protocol_type() == ProtocolType::Kitty {
        if app.kitty_art_png.is_some() || has_motion {
            let art_rect = fit_artwork_area(art_inner, app.picker.font_size(), img_dims);
            app.last_art_rect = Some(art_rect);
            if let Some(image_id) = app.prepare_kitty_artwork_id(art_rect) {
                super::kitty::render_unicode_placeholders(
                    frame.buffer_mut(),
                    art_rect,
                    image_id,
                    app.theme.surface,
                );
            }
        } else {
            if app.last_art_rect.is_some() {
                app.last_art_rect = None;
                app.clear_kitty_images();
            }
            let placeholder = if app.playback.current_track().is_some() {
                s.loading_cover
            } else {
                s.no_track_playing
            };
            render_centered_message(frame, art_inner, placeholder, app);
        }
    } else {
        let font_size = app.picker.font_size();
        let art_state = if has_motion {
            let idx = app.anim_art_idx % app.anim_art_frames.len();
            app.anim_art_frames
                .get_mut(idx)
                .and_then(|(proto, _)| proto.as_mut())
        } else {
            app.album_art.as_mut()
        };
        if let Some(art_state) = art_state {
            let art_rect = fit_artwork_area(art_inner, font_size, img_dims);
            app.last_art_rect = Some(art_rect);
            let filter = if has_motion {
                FilterType::Triangle
            } else {
                FilterType::Lanczos3
            };
            let widget = StatefulImage::default().resize(Resize::Fit(Some(filter)));
            frame.render_stateful_widget(widget, art_rect, art_state);
        } else {
            app.last_art_rect = None;
            let placeholder = if app.playback.current_track().is_some() {
                s.loading_cover
            } else {
                s.no_track_playing
            };
            render_centered_message(frame, art_inner, placeholder, app);
        }
    }
}

pub(crate) fn render_lyrics(frame: &mut Frame<'_>, area: Rect, app: &mut App) {
    let s = sonata_runtime::i18n::strings(app.config.language);
    let show_offset_btns = area.width >= 26 && area.height >= 2;
    let offset_tag = if app.lyrics_offset_ms != 0 {
        Some(format!(
            "[{}]",
            App::format_lyrics_offset_value(app.lyrics_offset_ms)
        ))
    } else {
        None
    };
    let mut title_tags: Vec<String> = Vec::new();
    if let Some(ref tag) = offset_tag {
        title_tags.push(tag.clone());
    }
    if let Some(active_id) = app.active_lyrics_provider_id.as_deref() {
        if let Some(prov) = app
            .lyrics_providers
            .iter()
            .find(|p| p.provider_id.eq_ignore_ascii_case(active_id))
        {
            title_tags.push(prov.provider_name.clone());
        }
    }
    if app.config.lyrics_romanize {
        title_tags.push(s.tui_badge_romanize.to_string());
    }
    if app.config.lyrics_translate {
        title_tags.push(s.tui_badge_translate.to_string());
    }
    let title_budget = area
        .width
        .saturating_sub(if show_offset_btns { 12 } else { 4 }) as usize;
    let base_title = s.tui_lyrics_title.trim();
    let raw_lyrics_title = if title_tags.is_empty() {
        base_title.to_string()
    } else {
        format!(
            "{base_title}{}{}",
            icons::DOT_SEP,
            title_tags.join(icons::DOT_SEP)
        )
    };
    let truncated_title = if icons::display_width(&raw_lyrics_title) <= title_budget {
        raw_lyrics_title
    } else if let Some(ref tag) = offset_tag {
        // Keep the offset badge visible even when provider/mode tags must be dropped on narrow panes.
        let with_offset = format!("{base_title} {tag}");
        if icons::display_width(&with_offset) <= title_budget {
            with_offset
        } else if icons::display_width(tag) <= title_budget {
            tag.clone()
        } else {
            icons::truncate_display(tag, title_budget)
        }
    } else {
        icons::truncate_display(&raw_lyrics_title, title_budget)
    };
    let lyrics_title = if truncated_title.is_empty() {
        String::new()
    } else {
        format!(" {truncated_title} ")
    };
    let block = Block::default()
        .title(lyrics_title)
        .title_style(
            Style::default()
                .fg(app.theme.muted)
                .add_modifier(Modifier::BOLD),
        )
        .title_alignment(Alignment::Left)
        .borders(Borders::ALL)
        .border_type(BorderType::Rounded)
        .padding(Padding::new(1, 1, 0, 0))
        .border_style(Style::default().fg(app.theme.border))
        .style(Style::default().bg(app.theme.surface).fg(app.theme.fg));

    let inner = block.inner(area);
    app.ui_rects.lyrics_box = inner;
    frame.render_widget(block, area);

    if show_offset_btns {
        let minus_rect = Rect {
            x: area.x + area.width.saturating_sub(9),
            y: area.y,
            width: 3,
            height: 1,
        };
        let plus_rect = Rect {
            x: area.x + area.width.saturating_sub(5),
            y: area.y,
            width: 3,
            height: 1,
        };
        let btn_style = Style::default().fg(app.theme.muted).bg(app.theme.surface);
        frame.render_widget(Paragraph::new("[-]").style(btn_style), minus_rect);
        frame.render_widget(Paragraph::new("[+]").style(btn_style), plus_rect);
        app.ui_rects.ctrl_lyrics_offset_minus = minus_rect;
        app.ui_rects.ctrl_lyrics_offset_plus = plus_rect;
    }

    if inner.height == 0 || inner.width == 0 {
        return;
    }

    let visible_rows = inner.height as usize;

    match &app.lyrics {
        LyricsState::Idle => {
            render_centered_message(frame, inner, s.select_song_lyrics, app);
        }
        LyricsState::Loading => {
            render_centered_message(frame, inner, s.fetching_lyrics, app);
        }
        LyricsState::NotFound => {
            render_centered_message(frame, inner, s.no_lyrics_found, app);
        }
        LyricsState::Plain(lines) => {
            let pos = app.interpolated_position();
            let progress = if app.playback.duration_secs > 1.0 {
                (pos / app.playback.duration_secs).clamp(0.0, 1.0)
            } else {
                0.0
            };
            let max_scroll = lines.len().saturating_sub(visible_rows.saturating_sub(1));
            let start = ((max_scroll as f64) * progress).round() as usize;
            let end = (start + visible_rows.saturating_sub(1)).min(lines.len());
            let mut rendered: Vec<Line> = vec![Line::raw("")];
            for (rel_i, line) in lines[start..end].iter().enumerate() {
                let idx = start + rel_i;
                let safe_line = super::sanitize_tui_text(line);
                let is_header = safe_line.starts_with('[') && safe_line.ends_with(']');
                let style = if is_header {
                    Style::default()
                        .fg(app.theme.accent)
                        .add_modifier(Modifier::BOLD)
                } else {
                    Style::default().fg(app.theme.fg)
                };
                rendered.push(Line::from(Span::styled(safe_line, style)));
                if !is_header {
                    let (rom, tr) = secondary_lyric_slices(
                        idx,
                        line,
                        app.romanized_lyrics.as_deref(),
                        app.translated_lyrics.as_deref(),
                    );
                    if let Some(rom_text) = rom {
                        rendered.push(Line::from(Span::styled(
                            super::sanitize_tui_text(rom_text),
                            Style::default()
                                .fg(app.theme.muted)
                                .add_modifier(Modifier::ITALIC),
                        )));
                    }
                    if let Some(tr_text) = tr {
                        rendered.push(Line::from(Span::styled(
                            super::sanitize_tui_text(tr_text),
                            Style::default().fg(app.theme.lyrics_inactive),
                        )));
                    }
                }
            }
            let p = Paragraph::new(rendered)
                .alignment(Alignment::Center)
                .wrap(Wrap { trim: true });
            frame.render_widget(p, inner);
        }
        LyricsState::Synced(lines) => {
            const SCROLL_LEAD_SECS: f64 = 0.15;
            let pos = sonata_core::cache::apply_lyric_offset_secs(
                app.interpolated_position(),
                app.lyrics_offset_ms,
            );
            let active = active_line_index(lines, pos);
            let scroll_active = active_line_index(lines, pos + SCROLL_LEAD_SECS).or(active);
            let focus_idx = scroll_active.unwrap_or(0);
            let active_bg_indices = resolve_tui_active_bg(lines, active, pos);

            // Track departing vs arriving active verse for smooth color cross-fade.
            if app.lyrics_cur_active != active {
                app.lyrics_prev_active = app.lyrics_cur_active;
                app.lyrics_cur_active = active;
                app.lyrics_changed_at = std::time::Instant::now();
            }

            let use_gaps = visible_rows >= 9;
            let lines_ptr = lines.as_ptr() as usize;
            let lines_len = lines.len();
            let cache_hit = app.lyrics_layout_cache.as_ref().is_some_and(|c| {
                c.play_seq == app.play_seq
                    && c.lyrics_rev == app.lyrics_cache_rev
                    && c.inner_width == inner.width
                    && c.use_gaps == use_gaps
                    && c.lines_ptr == lines_ptr
                    && c.lines_len == lines_len
            });
            if !cache_hit {
                let clean_texts: Vec<String> = lines
                    .iter()
                    .map(|item| {
                        let clean = super::sanitize_tui_text(item.text.trim());
                        if clean.is_empty() {
                            icons::NOTE.to_string()
                        } else {
                            clean
                        }
                    })
                    .collect();
                let mut visual_rows: Vec<crate::app::TuiVisualRow> =
                    Vec::with_capacity(lines.len() * 3);
                let mut focus_bounds: Vec<(usize, usize)> = Vec::with_capacity(lines.len());
                let wrap_w = inner.width.saturating_sub(2).max(1);

                for (i, item) in lines.iter().enumerate() {
                    let text = clean_texts[i].as_str();
                    let ranges = wrap_char_ranges(text, wrap_w);
                    let line_row_start = visual_rows.len();
                    for (cs, ce) in ranges {
                        visual_rows.push(crate::app::TuiVisualRow::Primary {
                            line_idx: i,
                            start: cs,
                            end: ce,
                        });
                    }
                    if !item.text.trim().is_empty() {
                        let (rom, tr) = secondary_lyric_slices(
                            i,
                            text,
                            app.romanized_lyrics.as_deref(),
                            app.translated_lyrics.as_deref(),
                        );
                        for sec in [rom, tr].into_iter().flatten() {
                            let clean_sec = super::sanitize_tui_text(sec);
                            for (cs, ce) in wrap_char_ranges(&clean_sec, wrap_w) {
                                let slice = char_slice_bounds(&clean_sec, cs, ce).to_string();
                                if !slice.is_empty() {
                                    visual_rows.push(crate::app::TuiVisualRow::Secondary {
                                        line_idx: i,
                                        text: slice,
                                    });
                                }
                            }
                        }
                    }
                    let count = visual_rows.len().saturating_sub(line_row_start).max(1);
                    focus_bounds.push((line_row_start, count));
                    if use_gaps && i + 1 < lines.len() {
                        visual_rows.push(crate::app::TuiVisualRow::Gap);
                    }
                }
                app.lyrics_layout_cache = Some(crate::app::TuiLyricsLayoutCache {
                    play_seq: app.play_seq,
                    lyrics_rev: app.lyrics_cache_rev,
                    inner_width: inner.width,
                    use_gaps,
                    lines_ptr,
                    lines_len,
                    clean_texts,
                    visual_rows,
                    focus_bounds,
                });
            }
            let cached_layout = app
                .lyrics_layout_cache
                .as_ref()
                .expect("lyrics layout cache populated");
            let clean_texts = &cached_layout.clean_texts;
            let visual_rows = &cached_layout.visual_rows;
            let (focus_start_row, focus_row_count) = cached_layout
                .focus_bounds
                .get(focus_idx)
                .copied()
                .unwrap_or((0, 1));

            // Critically damped spring glides the viewport smoothly into center ahead of the beat.
            let focus_center = focus_start_row as f32 + (focus_row_count as f32 - 1.0) * 0.5;
            let target_scroll = focus_center - (visible_rows.saturating_sub(1) as f32) * 0.5;
            let manual_scroll_active = app
                .lyrics_manual_scroll_until
                .is_some_and(|until| std::time::Instant::now() < until);
            if !manual_scroll_active {
                app.lyrics_manual_scroll_until = None;
                app.lyrics_scroll_target = target_scroll;
                let dt = app
                    .lyrics_last_step
                    .elapsed()
                    .as_secs_f32()
                    .clamp(0.001, 0.05);
                app.lyrics_last_step = std::time::Instant::now();

                if !app.lyrics_scroll_init
                    || app.config.reduce_motion
                    || (target_scroll - app.lyrics_scroll_row).abs() > (visible_rows as f32 * 1.5)
                {
                    app.lyrics_scroll_row = target_scroll;
                    app.lyrics_scroll_vel = 0.0;
                    app.lyrics_scroll_init = true;
                } else {
                    let (next_pos, next_vel) = step_tui_scroll_spring(
                        app.lyrics_scroll_row,
                        app.lyrics_scroll_vel,
                        target_scroll,
                        dt,
                    );
                    app.lyrics_scroll_row = next_pos;
                    app.lyrics_scroll_vel = next_vel;
                }
            } else {
                app.lyrics_last_step = std::time::Instant::now();
            }

            let scroll_f = app.lyrics_scroll_row;
            let scroll_top = scroll_f.round() as isize;
            let sub_row = scroll_f - scroll_top as f32;
            let center_y_f = (visible_rows.saturating_sub(1) as f32) * 0.5;
            let sigma = (visible_rows as f32 * 0.25).max(2.2);
            let hop_prox = (sub_row.abs() * 2.0).clamp(0.0, 1.0);
            let motion_veil =
                (app.lyrics_scroll_vel.abs() / 30.0).clamp(0.0, 0.24) * hop_prox * hop_prox;

            let elapsed_since_change = app.lyrics_changed_at.elapsed().as_secs_f32();
            let arrive_eased = ease_out_cubic((elapsed_since_change / 0.22).clamp(0.0, 1.0));
            let depart_eased = ease_out_cubic((elapsed_since_change / 0.30).clamp(0.0, 1.0));

            let mut rendered: Vec<Line> = Vec::with_capacity(visible_rows);
            for sy in 0..visible_rows {
                let doc_idx = scroll_top + sy as isize;
                if doc_idx < 0 || (doc_idx as usize) >= visual_rows.len() {
                    rendered.push(Line::raw(""));
                    continue;
                }
                let row_item = &visual_rows[doc_idx as usize];
                let line_idx = match row_item {
                    crate::app::TuiVisualRow::Gap => {
                        rendered.push(Line::raw(""));
                        continue;
                    }
                    crate::app::TuiVisualRow::Primary { line_idx, .. }
                    | crate::app::TuiVisualRow::Secondary { line_idx, .. } => *line_idx,
                };

                let item = &lines[line_idx];
                if inner.width > 0 {
                    app.ui_rects.lyrics_rows.push((
                        Rect {
                            x: inner.x,
                            y: inner.y + sy as u16,
                            width: inner.width,
                            height: 1,
                        },
                        item.time_secs,
                    ));
                }
                let text = clean_texts[line_idx].as_str();

                // Continuous floating-point screen coordinate drives liquid 60 FPS luminance flow.
                let sy_f = sy as f32 - sub_row;
                let dy = sy_f - center_y_f;
                let center_glow = (-(dy * dy) / (2.0 * sigma * sigma)).exp();
                let edge_fade = if visible_rows >= 7 {
                    let edge_dist = sy_f
                        .max(0.0)
                        .min(((visible_rows.saturating_sub(1) as f32) - sy_f).max(0.0));
                    1.0 - ease_out_cubic((edge_dist / 2.4).clamp(0.0, 1.0))
                } else {
                    0.0
                };

                let is_active = active == Some(line_idx);
                let is_active_bg = active_bg_indices.contains(&line_idx);
                match row_item {
                    crate::app::TuiVisualRow::Gap => rendered.push(Line::raw("")),
                    crate::app::TuiVisualRow::Secondary { text: sec_text, .. } => {
                        let base_fg = if is_active || is_active_bg {
                            blend_color(app.theme.lyrics_inactive, app.theme.lyrics_active, 0.45)
                        } else {
                            blend_color(
                                app.theme.muted,
                                app.theme.lyrics_inactive,
                                center_glow * 0.7,
                            )
                        };
                        let fade = if is_active || is_active_bg {
                            0.0
                        } else {
                            (edge_fade + (1.0 - edge_fade) * motion_veil).clamp(0.0, 0.88)
                        };
                        let fg = if fade > 0.005 {
                            blend_color(base_fg, app.theme.bg, fade)
                        } else {
                            base_fg
                        };
                        let mut style = Style::default().fg(fg).add_modifier(Modifier::ITALIC);
                        if !is_active && !is_active_bg {
                            style = style.add_modifier(Modifier::DIM);
                        }
                        rendered.push(Line::from(Span::styled(sec_text.clone(), style)));
                    }
                    crate::app::TuiVisualRow::Primary {
                        start: row_c_start,
                        end: row_c_end,
                        ..
                    } => {
                        if is_active || is_active_bg {
                            let active_fg = if is_active && arrive_eased < 1.0 {
                                blend_color(
                                    app.theme.lyrics_inactive,
                                    app.theme.lyrics_active,
                                    0.45 + 0.55 * arrive_eased,
                                )
                            } else {
                                app.theme.lyrics_active
                            };
                            let mut lyric_line = render_active_tui_lyric_slice(
                                item,
                                *row_c_start,
                                *row_c_end,
                                active_fg,
                                is_active_bg && !is_active,
                            );
                            if is_active && *row_c_start == 0 {
                                lyric_line.spans.insert(
                                    0,
                                    Span::styled(
                                        icons::ACTIVE_BAR,
                                        Style::default()
                                            .fg(app.theme.accent)
                                            .add_modifier(Modifier::BOLD),
                                    ),
                                );
                            }
                            rendered.push(lyric_line);
                        } else {
                            let is_bg = is_tui_bg_line(text);
                            let is_departing =
                                app.lyrics_prev_active == Some(line_idx) && depart_eased < 1.0;
                            let spotlight_fg = blend_color(
                                app.theme.muted,
                                app.theme.lyrics_inactive,
                                center_glow,
                            );
                            let base_fg = if is_departing {
                                blend_color(app.theme.lyrics_active, spotlight_fg, depart_eased)
                            } else {
                                spotlight_fg
                            };
                            let fade =
                                (edge_fade + (1.0 - edge_fade) * motion_veil).clamp(0.0, 0.88);
                            let fg = if fade > 0.005 {
                                blend_color(base_fg, app.theme.bg, fade)
                            } else {
                                base_fg
                            };
                            let mut style = Style::default().fg(fg);
                            if center_glow < 0.20 && !is_departing {
                                style = style.add_modifier(Modifier::DIM);
                            }
                            if is_bg || item.voice == LyricVoice::Counter {
                                style = style.add_modifier(Modifier::ITALIC);
                            }
                            let slice = char_slice_bounds(text, *row_c_start, *row_c_end);
                            rendered.push(Line::from(Span::styled(slice.to_string(), style)));
                        }
                    }
                }
            }

            let p = Paragraph::new(rendered).alignment(Alignment::Center);
            frame.render_widget(p, inner);
        }
    }
}

pub(crate) fn active_karaoke_line(app: &App) -> Option<Line<'static>> {
    let raw_pos = app.interpolated_position();
    match &app.lyrics {
        LyricsState::Synced(lines) if !lines.is_empty() => {
            let pos = sonata_core::cache::apply_lyric_offset_secs(raw_pos, app.lyrics_offset_ms);
            let idx = active_line_index(lines, pos)?;
            let item = &lines[idx];
            Some(render_active_tui_lyric_line(item, app.theme.lyrics_active))
        }
        LyricsState::Plain(lines) if !lines.is_empty() => {
            let dur = app.playback.duration_secs.max(1.0);
            let progress = (raw_pos / dur).clamp(0.0, 1.0);
            let idx = (((lines.len().saturating_sub(1)) as f64) * progress).round() as usize;
            let text = super::sanitize_tui_text(lines.get(idx)?.trim());
            if text.is_empty() {
                return None;
            }
            Some(Line::from(Span::styled(
                text,
                Style::default().fg(app.theme.muted),
            )))
        }
        _ => None,
    }
}

fn color_to_rgb(c: Color) -> (u8, u8, u8) {
    match c {
        Color::Rgb(r, g, b) => (r, g, b),
        Color::White => (245, 245, 250),
        Color::Gray => (168, 168, 178),
        Color::DarkGray => (110, 110, 122),
        Color::Cyan => (110, 225, 250),
        Color::LightCyan => (170, 240, 255),
        Color::Magenta => (220, 130, 255),
        Color::Yellow => (250, 225, 110),
        Color::Green => (130, 235, 145),
        Color::Blue => (120, 175, 255),
        Color::Red => (245, 115, 125),
        _ => (210, 210, 220),
    }
}

fn blend_color(a: Color, b: Color, t: f32) -> Color {
    let t = t.clamp(0.0, 1.0);
    let (ar, ag, ab) = color_to_rgb(a);
    let (br, bg, bb) = color_to_rgb(b);
    let mix = |x: u8, y: u8| ((x as f32) + ((y as f32) - (x as f32)) * t).round() as u8;
    Color::Rgb(mix(ar, br), mix(ag, bg), mix(ab, bb))
}

fn ease_out_cubic(t: f32) -> f32 {
    let u = 1.0 - t.clamp(0.0, 1.0);
    1.0 - u * u * u
}

fn char_slice_bounds(s: &str, start_char: usize, end_char: usize) -> &str {
    let mut start_byte = s.len();
    let mut end_byte = s.len();
    for (ci, (bi, _)) in s.char_indices().enumerate() {
        if ci == start_char {
            start_byte = bi;
        }
        if ci == end_char {
            end_byte = bi;
            break;
        }
    }
    if start_char >= end_char || start_byte >= end_byte {
        ""
    } else {
        &s[start_byte..end_byte]
    }
}

fn is_tui_bg_line(text: &str) -> bool {
    let t = text.trim();
    t.len() >= 3 && t.starts_with('(') && t.ends_with(')')
}

fn tui_line_end_secs(lines: &[LyricLine], idx: usize) -> f64 {
    let line = &lines[idx];
    let word_end = line
        .words
        .iter()
        .map(|w| w.end_secs.unwrap_or(w.start_secs + 0.45))
        .reduce(f64::max);
    if is_tui_bg_line(&line.text) {
        let natural =
            line.time_secs + (line.text.trim().chars().count() as f64 * 0.085).clamp(1.4, 3.6);
        return word_end.map_or(natural, |w| w.max(line.time_secs + 1.1));
    }
    let next_lead = lines
        .iter()
        .skip(idx + 1)
        .find(|n| !is_tui_bg_line(&n.text))
        .map(|n| n.time_secs);
    match (word_end, next_lead) {
        (Some(w), Some(next)) => w
            .max(next.min(line.time_secs + 6.5))
            .max(line.time_secs + 0.6),
        (Some(w), None) => w.max(line.time_secs + 0.8),
        (None, Some(next)) => next.max(line.time_secs + 0.6),
        (None, None) => line.time_secs + 3.2,
    }
}

fn resolve_tui_active_bg(lines: &[LyricLine], active: Option<usize>, pos: f64) -> Vec<usize> {
    let Some(lead_idx) = active else {
        return Vec::new();
    };
    let start = lead_idx.saturating_sub(2);
    let end = lines.len().min(lead_idx + 3);
    let mut out = Vec::new();
    for cand in start..end {
        if cand == lead_idx || !is_tui_bg_line(&lines[cand].text) {
            continue;
        }
        if lines[cand].time_secs <= pos + 0.06 && pos <= tui_line_end_secs(lines, cand) + 0.42 {
            out.push(cand);
        }
    }
    out
}

/// Critically damped spring step for crisp, silky TUI lyric row scrolling (no overshoot, no stall).
fn step_tui_scroll_spring(mut pos: f32, mut vel: f32, target: f32, dt_secs: f32) -> (f32, f32) {
    const STIFFNESS: f32 = 340.0;
    const DAMPING: f32 = 37.0;
    let mut rem = dt_secs.clamp(0.0, 0.05);
    while rem > 1e-6 {
        let h = rem.min(0.004);
        let acc = -STIFFNESS * (pos - target) - DAMPING * vel;
        vel += acc * h;
        pos += vel * h;
        rem -= h;
    }
    if (pos - target).abs() < 0.015 && vel.abs() < 0.08 {
        (target, 0.0)
    } else {
        (pos, vel)
    }
}

/// Breaks `text` into word-wrapped character index ranges `(start_char, end_char)` whose
/// terminal display width fits within `width`.
fn wrap_char_ranges(text: &str, width: u16) -> Vec<(usize, usize)> {
    let w = width.max(1) as usize;
    let chars: Vec<char> = text.chars().collect();
    if chars.is_empty() {
        return vec![(0, 0)];
    }
    let mut enc = [0u8; 4];
    let widths: Vec<usize> = chars
        .iter()
        .map(|ch| icons::display_width(ch.encode_utf8(&mut enc)))
        .collect();

    let mut rows = Vec::new();
    let mut i = 0usize;
    let len = chars.len();
    while i < len {
        while i < len && chars[i].is_whitespace() {
            i += 1;
        }
        if i >= len {
            break;
        }
        let line_start = i;
        let mut line_end = i;
        let mut line_w = 0usize;
        let mut cur = i;
        while cur < len {
            let ws_start = cur;
            let mut ws_w = 0usize;
            while cur < len && chars[cur].is_whitespace() {
                ws_w += widths[cur];
                cur += 1;
            }
            let word_start = cur;
            let mut word_w = 0usize;
            while cur < len && !chars[cur].is_whitespace() {
                word_w += widths[cur];
                cur += 1;
            }
            let word_end = cur;
            if word_start == word_end {
                break;
            }
            let gap = if line_end == line_start { 0 } else { ws_w };
            if line_w + gap + word_w <= w {
                line_w += gap + word_w;
                line_end = word_end;
            } else if line_end == line_start {
                // Single word wider than viewport: split at exact display-width boundary.
                let mut split_idx = line_start;
                let mut used = 0usize;
                while split_idx < word_end {
                    let cw = widths[split_idx];
                    if used > 0 && used + cw > w {
                        break;
                    }
                    used += cw;
                    split_idx += 1;
                    if used >= w {
                        break;
                    }
                }
                line_end = split_idx.max(line_start + 1).min(word_end);
                cur = line_end;
                break;
            } else {
                cur = ws_start;
                break;
            }
        }
        rows.push((line_start, line_end));
        i = cur;
    }
    if rows.is_empty() {
        rows.push((0, len));
    }
    rows
}

fn render_active_tui_lyric_line(item: &LyricLine, active_color: Color) -> Line<'static> {
    let text = super::sanitize_tui_text(item.text.trim());
    render_active_tui_lyric_slice(item, 0, text.chars().count(), active_color, false)
}

/// Illuminates the entire active lyric sentence uniformly so the whole line glows cleanly.
fn render_active_tui_lyric_slice(
    item: &LyricLine,
    row_start: usize,
    row_end: usize,
    active_color: Color,
    is_bg_only: bool,
) -> Line<'static> {
    let mut glow_style = Style::default()
        .fg(active_color)
        .add_modifier(Modifier::BOLD);
    if is_bg_only || item.voice == LyricVoice::Counter {
        glow_style = glow_style.add_modifier(Modifier::ITALIC);
    }

    let clean = super::sanitize_tui_text(item.text.trim());
    let text = clean.as_str();
    if text.is_empty() {
        return Line::from(Span::styled(icons::NOTE, glow_style));
    }

    let total_chars = text.chars().count();
    let rs = row_start.min(total_chars);
    let re = row_end.min(total_chars);
    if rs >= re {
        return Line::raw("");
    }

    Line::from(Span::styled(
        char_slice_bounds(text, rs, re).to_string(),
        glow_style,
    ))
}

/// Counts exact word-wrapped visual rows matching `wrap_char_ranges`.
fn wrapped_rows(text: &str, width: u16) -> usize {
    wrap_char_ranges(text.trim(), width).len().max(1)
}

fn render_centered_message(frame: &mut Frame<'_>, inner: Rect, msg: &str, app: &App) {
    let rows = wrapped_rows(msg, inner.width) as u16;
    let pad_top = inner.height.saturating_sub(rows) / 2;
    let p = Paragraph::new(format!("{}{msg}", "\n".repeat(pad_top as usize)))
        .alignment(Alignment::Center)
        .wrap(Wrap { trim: true })
        .style(Style::default().fg(app.theme.muted));
    frame.render_widget(p, inner);
}

/// Resolves non-duplicate `(romanized, translated)` secondary lines for lyric index `idx`.
pub(crate) fn secondary_lyric_slices<'a>(
    idx: usize,
    original: &str,
    romanized: Option<&'a [String]>,
    translated: Option<&'a [String]>,
) -> (Option<&'a str>, Option<&'a str>) {
    let orig_trim = original.trim();
    let rom = romanized
        .and_then(|lines| lines.get(idx))
        .map(String::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty() && !s.eq_ignore_ascii_case(orig_trim));
    let tr = translated
        .and_then(|lines| lines.get(idx))
        .map(String::as_str)
        .map(str::trim)
        .filter(|s| {
            !s.is_empty()
                && !s.eq_ignore_ascii_case(orig_trim)
                && rom.is_none_or(|r| !s.eq_ignore_ascii_case(r))
        });
    (rom, tr)
}

#[cfg(test)]
mod tests {
    use super::{render_active_tui_lyric_line, secondary_lyric_slices, wrapped_rows};
    use ratatui::style::{Color, Modifier};
    use sonata_core::lyrics::{LyricLine, LyricVoice, LyricWord};

    #[test]
    fn active_lyric_glows_full_sentence_without_word_split() {
        let line = LyricLine {
            time_secs: 10.0,
            text: "around like no one knows".to_string(),
            words: vec![
                LyricWord {
                    start_secs: 10.0,
                    end_secs: Some(11.0),
                    text: "around".to_string(),
                },
                LyricWord {
                    start_secs: 11.0,
                    end_secs: Some(12.0),
                    text: "like".to_string(),
                },
            ],
            voice: LyricVoice::Lead,
        };
        let rendered = render_active_tui_lyric_line(&line, Color::Cyan);
        assert_eq!(rendered.spans.len(), 1);
        assert_eq!(
            rendered.spans[0].content.as_ref(),
            "around like no one knows"
        );
        assert_eq!(rendered.spans[0].style.fg, Some(Color::Cyan));
        assert!(rendered.spans[0]
            .style
            .add_modifier
            .contains(Modifier::BOLD));
        assert!(!rendered.spans[0]
            .style
            .add_modifier
            .contains(Modifier::UNDERLINED));
        assert_eq!(wrapped_rows("hello world again", 12), 2);
    }

    #[test]
    fn secondary_lyric_slices_suppress_blank_and_duplicate_lines() {
        let rom = vec!["konnichiwa".to_string(), "Hello".to_string()];
        let tr = vec!["hello".to_string(), "Hello".to_string()];
        assert_eq!(
            secondary_lyric_slices(0, "こんにちは", Some(&rom), Some(&tr)),
            (Some("konnichiwa"), Some("hello"))
        );
        assert_eq!(
            secondary_lyric_slices(1, "hello", Some(&rom), Some(&tr)),
            (None, None)
        );
    }

    #[test]
    fn active_lyric_handles_multibyte_lines_cleanly() {
        for text in ["İstanbul şarkısı güneş", "こんにちは世界", "🎵🔥✨🎶"] {
            let line = LyricLine {
                time_secs: 10.0,
                text: text.to_string(),
                words: Vec::new(),
                voice: LyricVoice::Lead,
            };
            let rendered = render_active_tui_lyric_line(&line, Color::Cyan);
            let joined: String = rendered.spans.iter().map(|s| s.content.as_ref()).collect();
            assert_eq!(joined, text);
            assert!(rendered.spans[0]
                .style
                .add_modifier
                .contains(Modifier::BOLD));
        }
    }

    #[test]
    fn dsp_status_badge_formats_bit_transparent_and_active_stages() {
        use super::DspStatusInput;
        use sonata_runtime::config::NormalizationMode;
        use sonata_runtime::i18n::AppLanguage;

        let flat = [0.0; sonata_runtime::config::EQ_BAND_COUNT];
        let boosted = [5.0, 4.5, 3.0, 1.5, 0.0, 0.0, 0.5, 0.5, 1.0, 1.0];

        assert_eq!(
            super::format_dsp_status_badge(DspStatusInput {
                lang: AppLanguage::En,
                skip_silence: false,
                video_mode: false,
                eq_enabled: false,
                eq_bands_db: &flat,
                eq_preamp_db: 0.0,
                normalization_mode: NormalizationMode::Off,
                playback_speed: 1.0,
                crossfade_secs: 0,
                audio_exclusive: false,
                automix_enabled: false,
            }),
            ("Bit-Transparent".to_string(), true)
        );
        // Enabled EQ with flat bands remains bit-transparent.
        assert_eq!(
            super::format_dsp_status_badge(DspStatusInput {
                lang: AppLanguage::Tr,
                skip_silence: false,
                video_mode: false,
                eq_enabled: true,
                eq_bands_db: &flat,
                eq_preamp_db: 0.0,
                normalization_mode: NormalizationMode::Off,
                playback_speed: 1.0,
                crossfade_secs: 0,
                audio_exclusive: false,
                automix_enabled: false,
            }),
            ("Bit Şeffaf".to_string(), true)
        );
        // Exclusive Mode bypasses crossfade cleanly so signal path remains bit-transparent.
        assert_eq!(
            super::format_dsp_status_badge(DspStatusInput {
                lang: AppLanguage::En,
                skip_silence: false,
                video_mode: false,
                eq_enabled: false,
                eq_bands_db: &flat,
                eq_preamp_db: 0.0,
                normalization_mode: NormalizationMode::Off,
                playback_speed: 1.0,
                crossfade_secs: 5,
                audio_exclusive: true,
                automix_enabled: false,
            }),
            ("Bit-Transparent".to_string(), true)
        );
        // Active EQ + ReplayGain.
        assert_eq!(
            super::format_dsp_status_badge(DspStatusInput {
                lang: AppLanguage::En,
                skip_silence: false,
                video_mode: false,
                eq_enabled: true,
                eq_bands_db: &boosted,
                eq_preamp_db: 0.0,
                normalization_mode: NormalizationMode::ReplayGainTrack,
                playback_speed: 1.0,
                crossfade_secs: 0,
                audio_exclusive: false,
                automix_enabled: false,
            }),
            ("EQ · RG".to_string(), false)
        );
        // Dynamic normalization + speed.
        assert_eq!(
            super::format_dsp_status_badge(DspStatusInput {
                lang: AppLanguage::En,
                skip_silence: false,
                video_mode: false,
                eq_enabled: false,
                eq_bands_db: &flat,
                eq_preamp_db: 0.0,
                normalization_mode: NormalizationMode::Dynamic,
                playback_speed: 1.25,
                crossfade_secs: 0,
                audio_exclusive: false,
                automix_enabled: false,
            }),
            ("Dynamic Loudnorm · 1.25x".to_string(), false)
        );
        // Truncation never exceeds max_chars.
        assert_eq!(
            super::truncate_badge_label("EQ · Dynamic Loudnorm", 10),
            "EQ · Dyna…"
        );
    }

    #[tokio::test]
    async fn render_artwork_shows_dsp_badge_without_clipping() {
        use ratatui::backend::TestBackend;
        use ratatui::layout::Rect;
        use ratatui::Terminal;
        use sonata_runtime::config::{AppConfig, NormalizationMode};

        let mut cfg = AppConfig {
            eq_enabled: true,
            eq_bands_db: [5.0, 4.5, 3.0, 1.5, 0.0, 0.0, 0.5, 0.5, 1.0, 1.0],
            normalization_mode: NormalizationMode::ReplayGainAlbum,
            ..Default::default()
        };
        let (mut app, _srx, _arx) = crate::app::App::new_for_test(cfg.clone());
        let backend = TestBackend::new(38, 14);
        let mut terminal = Terminal::new(backend).expect("test terminal");
        terminal
            .draw(|frame| {
                super::render_artwork(frame, Rect::new(0, 0, 38, 14), &mut app);
            })
            .expect("draw artwork");
        let buf = terminal.backend().buffer();
        let bottom_row: String = (0..38).map(|x| buf[(x, 13)].symbol()).collect();
        assert!(
            bottom_row.contains("EQ · RG"),
            "expected EQ · RG badge in bottom border, got: {bottom_row}"
        );

        // Narrow width clamps cleanly without panic or overflow.
        cfg.eq_enabled = false;
        cfg.normalization_mode = NormalizationMode::Off;
        let (mut bt_app, _srx2, _arx2) = crate::app::App::new_for_test(cfg);
        let narrow_backend = TestBackend::new(18, 8);
        let mut narrow_term = Terminal::new(narrow_backend).expect("narrow terminal");
        narrow_term
            .draw(|frame| {
                super::render_artwork(frame, Rect::new(0, 0, 18, 8), &mut bt_app);
            })
            .expect("draw narrow artwork");
        let narrow_bottom: String = (0..18)
            .map(|x| narrow_term.backend().buffer()[(x, 7)].symbol())
            .collect();
        assert!(narrow_bottom.contains("Bit-"));
    }

    #[tokio::test]
    async fn render_lyrics_applies_offset_and_shows_non_zero_header_badge() {
        use crate::app::App;
        use ratatui::backend::TestBackend;
        use ratatui::layout::Rect;
        use ratatui::Terminal;
        use sonata_core::lyrics::LyricsState;
        use sonata_runtime::config::AppConfig;

        let (mut app, _srx, _arx) = App::new_for_test(AppConfig::default());
        app.playback.position_secs = 10.1;
        app.lyrics = LyricsState::Synced(vec![
            LyricLine {
                time_secs: 5.0,
                text: "First verse".to_string(),
                words: vec![LyricWord {
                    start_secs: 5.0,
                    end_secs: Some(8.0),
                    text: "First".to_string(),
                }],
                voice: LyricVoice::Lead,
            },
            LyricLine {
                time_secs: 10.0,
                text: "Second verse".to_string(),
                words: vec![LyricWord {
                    start_secs: 10.0,
                    end_secs: Some(12.0),
                    text: "Second".to_string(),
                }],
                voice: LyricVoice::Lead,
            },
        ]);

        let draw_lyrics = |app: &mut App| -> (String, Vec<String>, bool, bool) {
            let mut term = Terminal::new(TestBackend::new(40, 11)).expect("lyrics terminal");
            term.draw(|frame| {
                super::render_lyrics(frame, Rect::new(0, 0, 40, 11), app);
            })
            .expect("draw lyrics");
            let buf = term.backend().buffer();
            let header: String = (0..40).map(|x| buf[(x, 0)].symbol()).collect();
            let mut rows = Vec::new();
            let mut first_bold = false;
            let mut second_bold = false;
            for y in 1..10u16 {
                let row: String = (1..39).map(|x| buf[(x, y)].symbol()).collect();
                if row.contains("First verse") {
                    first_bold = (1..39).any(|x| buf[(x, y)].modifier.contains(Modifier::BOLD));
                }
                if row.contains("Second verse") {
                    second_bold = (1..39).any(|x| buf[(x, y)].modifier.contains(Modifier::BOLD));
                }
                rows.push(row);
            }
            (header, rows, first_bold, second_bold)
        };

        // At 0ms offset, position 10.1s activates "Second verse" and hides the badge.
        let (header0, _rows0, first_bold0, second_bold0) = draw_lyrics(&mut app);
        assert!(!header0.contains("0ms]"));
        assert!(!first_bold0);
        assert!(second_bold0);

        // At +300ms offset, effective lyrics time is 10.1 - 0.3 = 9.8s -> "First verse" active.
        app.lyrics_offset_ms = 300;
        let (header_pos, _rows_pos, first_bold_pos, second_bold_pos) = draw_lyrics(&mut app);
        assert!(
            header_pos.contains("[+300ms]"),
            "expected [+300ms] badge in header: {header_pos}"
        );
        assert!(first_bold_pos);
        assert!(!second_bold_pos);

        // Mini-player karaoke line also reflects the offset.
        let karaoke_pos: String = super::active_karaoke_line(&app)
            .expect("karaoke line")
            .spans
            .iter()
            .map(|s| s.content.as_ref())
            .collect();
        assert_eq!(karaoke_pos, "First verse");

        // Negative offset badge renders with minus sign and activates "Second verse".
        app.lyrics_offset_ms = -200;
        let (header_neg, _rows_neg, first_bold_neg, second_bold_neg) = draw_lyrics(&mut app);
        assert!(
            header_neg.contains("[-200ms]"),
            "expected [-200ms] badge in header: {header_neg}"
        );
        assert!(!first_bold_neg);
        assert!(second_bold_neg);
    }

    #[tokio::test]
    async fn render_artwork_shows_localized_mixing_badge_when_active() {
        use ratatui::backend::TestBackend;
        use ratatui::layout::Rect;
        use ratatui::Terminal;
        use sonata_runtime::config::AppConfig;
        use sonata_runtime::i18n::AppLanguage;
        use sonata_runtime::player::MixingState;

        let mixing = MixingState {
            active: true,
            kind: "loop_mix".to_string(),
            outgoing_title: "Test A".to_string(),
            incoming_title: "Test B".to_string(),
            progress: 0.45,
            duration_secs: 8.0,
            out_bpm: Some(124.0),
            in_bpm: Some(126.0),
            current_tempo_ratio: 0.99,
            loop_bars: Some(4),
        };
        assert_eq!(
            super::format_mixing_status_badge(AppLanguage::En, &mixing),
            "Mixing · 4-bar LoopMix · 124→126 BPM · 45%"
        );
        assert!(
            super::format_mixing_status_badge(AppLanguage::Tr, &mixing).contains("Karıştırılıyor")
        );
        assert!(super::format_mixing_status_badge(AppLanguage::Ru, &mixing).contains("Сведение"));

        let (mut app, _srx, _arx) = crate::app::App::new_for_test(AppConfig::default());
        app.mixing_state = Some(mixing);

        let mut term = Terminal::new(TestBackend::new(56, 14)).expect("test terminal");
        term.draw(|frame| {
            super::render_artwork(frame, Rect::new(0, 0, 56, 14), &mut app);
        })
        .expect("draw mixing artwork");
        let buf = term.backend().buffer();
        let bottom_row: String = (0..56).map(|x| buf[(x, 13)].symbol()).collect();
        assert!(
            bottom_row.contains("Mixing · 4-bar LoopMix · 124→126 BPM · 45%"),
            "expected active mixing badge in bottom border, got: {bottom_row}"
        );

        app.mixing_state = None;
        term.draw(|frame| {
            super::render_artwork(frame, Rect::new(0, 0, 56, 14), &mut app);
        })
        .expect("draw idle artwork");
        let idle_bottom: String = (0..56)
            .map(|x| term.backend().buffer()[(x, 13)].symbol())
            .collect();
        assert!(!idle_bottom.contains("Mixing"));

        let nan_mixing = MixingState {
            active: true,
            kind: "beat_sync".to_string(),
            outgoing_title: "Test A".to_string(),
            incoming_title: "Test B".to_string(),
            progress: f32::NAN,
            duration_secs: 6.0,
            out_bpm: Some(f64::NAN),
            in_bpm: Some(128.0),
            current_tempo_ratio: 1.0,
            loop_bars: None,
        };
        let badge = super::format_mixing_status_badge(AppLanguage::En, &nan_mixing);
        assert!(!badge.contains("BPM"));
        assert!(badge.ends_with("0%"));
    }

    #[test]
    fn fit_artwork_area_preserves_aspect_ratio_and_centers() {
        use super::fit_artwork_area;
        use ratatui::layout::Rect;
        use ratatui_image::FontSize;

        let font = FontSize::from((10, 20)); // 1:2 cell aspect
        let inner = Rect::new(2, 2, 40, 20); // 400x400 px box

        // 1:1 square image fills full square box.
        let sq = fit_artwork_area(inner, font, Some((600, 600)));
        assert_eq!(sq, Rect::new(2, 2, 40, 20));

        // 16:9 wide image fits full width and centers vertically.
        let wide = fit_artwork_area(inner, font, Some((1600, 900)));
        assert_eq!(wide.width, 40);
        assert!(wide.height < 20);
        assert_eq!(wide.x, 2);
        assert!(wide.y > 2);

        // Zero inner container returns empty rect safely.
        assert_eq!(
            fit_artwork_area(Rect::new(0, 0, 0, 5), font, Some((500, 500))),
            Rect::default()
        );
    }

    #[tokio::test]
    async fn render_artwork_tiny_pane_clears_last_art_rect_and_shows_fallback_text() {
        use ratatui::backend::TestBackend;
        use ratatui::layout::Rect;
        use ratatui::Terminal;
        use sonata_core::providers::{ProviderSource, Track};
        use sonata_runtime::config::AppConfig;

        let (mut app, _srx, _arx) = crate::app::App::new_for_test(AppConfig::default());
        app.playback.queue.push(Track {
            id: "test-track-tiny".to_string(),
            title: "Synthetic Long Title".to_string(),
            artist: "Test Artist".to_string(),
            album: String::new(),
            duration_secs: Some(180),
            thumbnail_url: None,
            source: ProviderSource::YouTubeMusic,
            audio_badge: None,
            set_video_id: None,
            liked: false,
            album_id: None,
            is_explicit: false,
        });
        app.playback.current_index = Some(0);
        app.last_art_rect = Some(Rect::new(1, 1, 10, 5));

        let mut term = Terminal::new(TestBackend::new(12, 4)).expect("tiny terminal");
        term.draw(|f| super::render_artwork(f, Rect::new(0, 0, 12, 4), &mut app))
            .expect("draw tiny artwork");
        assert!(app.last_art_rect.is_none());
        let buf = term.backend().buffer();
        let row1: String = (1..11).map(|x| buf[(x, 1)].symbol()).collect();
        assert!(
            row1.contains("Synthet"),
            "expected fallback title, got: {row1}"
        );
    }

    #[tokio::test]
    async fn render_lyrics_narrow_header_preserves_controls_and_wraps_active_line_within_bounds() {
        use ratatui::backend::TestBackend;
        use ratatui::layout::Rect;
        use ratatui::Terminal;
        use sonata_core::lyrics::{LyricsProviderResult, LyricsState, LyricsSyncKind};
        use sonata_runtime::config::AppConfig;

        let (mut app, _srx, _arx) = crate::app::App::new_for_test(AppConfig::default());
        app.lyrics_offset_ms = 250;
        app.active_lyrics_provider_id = Some("prov-1".to_string());
        app.lyrics_providers.push(LyricsProviderResult {
            provider_id: "prov-1".to_string(),
            provider_name: "VeryLongProviderName".to_string(),
            sync_kind: LyricsSyncKind::LineSynced,
            lines: Vec::new(),
            plain_lyrics: Vec::new(),
            score: 100,
        });
        app.playback.position_secs = 2.0;
        app.lyrics = LyricsState::Synced(vec![LyricLine::new(
            1.0,
            "Supercalifragilisticexpialidocious active lyric line",
        )]);

        let mut term = Terminal::new(TestBackend::new(28, 10)).expect("narrow lyrics");
        term.draw(|f| super::render_lyrics(f, Rect::new(0, 0, 28, 10), &mut app))
            .expect("draw narrow lyrics");
        let buf = term.backend().buffer();
        let header: String = (0..28).map(|x| buf[(x, 0)].symbol()).collect();
        assert!(
            header.contains("[-]") && header.contains("[+]"),
            "header: {header}"
        );
        assert!(
            header.contains("[+250ms]"),
            "expected offset badge: {header}"
        );
        assert!(
            header.ends_with('╮'),
            "right border corner overwritten: {header}"
        );

        // Right border stays intact on every content row (no active bar overflow).
        for y in 1..9u16 {
            assert_eq!(buf[(27, y)].symbol(), "│", "row {y} right border broken");
        }
    }
}
