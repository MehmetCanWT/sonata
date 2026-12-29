//! Audio Equalizer and Audio Pipeline ("Stats for Nerds") modal renderers.
//!
//! 1. **Equalizer (`render_equalizer`)**: Renders the 5-band parametric equalizer, custom presets, device Auto-EQ bindings, and inline preset save prompt.
//! 2. **Audio Pipeline (`render_audio_pipeline`)**: Renders the 4-stage signal path inspector (Source, Decoder, Processing, Output) and device notices.

use super::sized_popup;
use crate::app::{App, ModalButtonAction, SelectedEqPreset};
use crate::ui::sanitize_tui_text;
use ratatui::layout::{Alignment, Constraint, Direction, Layout, Rect};
use ratatui::style::{Modifier, Style};
use ratatui::text::{Line, Span};
use ratatui::widgets::{Block, BorderType, Borders, Clear, Paragraph, Wrap};
use ratatui::Frame;
use sonata_runtime::config::{
    eq_bands_are_flat, eq_headroom_trim_db, sanitize_audio_device, sanitize_crossfade_secs,
    sanitize_eq_bands, NormalizationMode, EQ_BAND_COUNT, EQ_BAND_LABELS, EQ_MAX_DB,
};
use sonata_runtime::player::mpv::is_effective_eq_active;

pub(super) fn audio_device_display_name(app: &App, _s: &sonata_runtime::i18n::UiStrings) -> String {
    app.audio_device_label(&sanitize_audio_device(&app.config.audio_device))
}

pub(super) fn render_equalizer(
    frame: &mut Frame<'_>,
    area: Rect,
    app: &mut App,
    selected_band: usize,
) {
    let s = sonata_runtime::i18n::strings(app.config.language);
    let selected = selected_band.min(EQ_BAND_COUNT - 1);
    let bands = sanitize_eq_bands(app.config.eq_bands_db);
    let selected_preset = app.resolve_selected_eq_preset();
    let preset_label = app.current_eq_preset_label();
    let headroom = eq_headroom_trim_db(&bands);
    let bit_transparent = app.is_bit_transparent_dsp();
    let is_flat = eq_bands_are_flat(&bands);
    let saving = app.eq_save_input.clone();

    let custom_chars: usize = s.eq_custom_presets.chars().count()
        + 2
        + if app.config.custom_eq_presets.is_empty() {
            1
        } else {
            app.config
                .custom_eq_presets
                .iter()
                .map(|p| p.name.chars().count() + 4)
                .sum()
        };
    let approx_inner_w = area.width.saturating_sub(6).clamp(20, 84) as usize;
    let custom_rows = if custom_chars > approx_inner_w { 2 } else { 1 };
    let save_rows: u16 = if saving.is_some() { 2 } else { 0 };
    let info_rows = custom_rows + 2 + save_rows;

    let hint_rows = if saving.is_some() {
        if area.width >= s.tui_equalizer_save_hints.chars().count() as u16 + 6 {
            1
        } else {
            2
        }
    } else {
        let row1 = if area.width >= s.tui_equalizer_hints.chars().count() as u16 + 6 {
            1
        } else {
            2
        };
        let row2 = if area.width >= s.tui_equalizer_custom_hints.chars().count() as u16 + 6 {
            1
        } else {
            2
        };
        row1 + row2
    };
    let popup = sized_popup(58, 86, 20 + info_rows + hint_rows, area);
    frame.render_widget(Clear, popup);

    let block = Block::default()
        .title(s.tui_equalizer_title)
        .title_alignment(Alignment::Center)
        .borders(Borders::ALL)
        .border_type(BorderType::Rounded)
        .border_style(Style::default().fg(app.theme.accent))
        .style(Style::default().bg(app.theme.surface).fg(app.theme.fg));
    let inner = block.inner(popup);
    frame.render_widget(block, popup);
    super::begin_modal_mouse(frame, popup, app);

    if inner.height < 6 || inner.width < 20 {
        return;
    }

    let chunks = Layout::default()
        .direction(Direction::Vertical)
        .constraints([
            Constraint::Length(2),
            Constraint::Length(1),
            Constraint::Min(5),
            Constraint::Length(1),
            Constraint::Length(info_rows),
            Constraint::Length(1),
            Constraint::Length(hint_rows),
        ])
        .split(inner);

    let state_badge = if app.config.eq_enabled {
        format!("{} {}", crate::ui::icons::BULLET, s.on_upper)
    } else {
        format!("{} {}", crate::ui::icons::BULLET_HOLLOW, s.off_upper)
    };
    let state_style = if app.config.eq_enabled {
        Style::default()
            .fg(app.theme.success)
            .add_modifier(Modifier::BOLD)
    } else {
        Style::default().fg(app.theme.muted)
    };
    let preset_text = if !app.config.eq_enabled
        && is_flat
        && !matches!(selected_preset, Some(SelectedEqPreset::Custom(_)))
    {
        s.tui_equalizer_bypassed_flat.to_string()
    } else {
        preset_label
    };
    let mut header_row_1 = vec![
        Span::styled(state_badge, state_style),
        Span::styled("  ·  ", Style::default().fg(app.theme.border)),
        Span::styled(
            format!("{}: ", s.eq_preset),
            Style::default().fg(app.theme.muted),
        ),
        Span::styled(
            preset_text,
            Style::default()
                .fg(app.theme.accent)
                .add_modifier(Modifier::BOLD),
        ),
    ];
    if headroom < -0.05 {
        header_row_1.push(Span::styled("  ·  ", Style::default().fg(app.theme.border)));
        header_row_1.push(Span::styled(
            format!("{}: ", s.eq_headroom_trim),
            Style::default().fg(app.theme.muted),
        ));
        header_row_1.push(Span::styled(
            format!("{headroom:.1} dB"),
            Style::default()
                .fg(app.theme.warning)
                .add_modifier(Modifier::BOLD),
        ));
    }

    let path_label = if bit_transparent {
        s.bit_transparent
    } else {
        s.active_dsp
    };
    let path_style = if bit_transparent {
        Style::default()
            .fg(app.theme.success)
            .add_modifier(Modifier::BOLD)
    } else {
        Style::default()
            .fg(app.theme.accent)
            .add_modifier(Modifier::BOLD)
    };
    let header_row_2 = vec![
        Span::styled(
            format!("{}: ", s.normalization),
            Style::default().fg(app.theme.muted),
        ),
        Span::styled(
            app.config.normalization_mode.label_for(app.config.language),
            Style::default()
                .fg(app.theme.fg)
                .add_modifier(Modifier::BOLD),
        ),
        Span::styled("  ·  ", Style::default().fg(app.theme.border)),
        Span::styled(
            format!("{}: ", s.signal_path),
            Style::default().fg(app.theme.muted),
        ),
        Span::styled(path_label, path_style),
    ];

    let h1_items = [
        (
            header_row_1[0].width() as u16,
            Some(ModalButtonAction::EqToggle),
        ),
        (header_row_1[1].width() as u16, None),
        (
            (header_row_1[2].width() + header_row_1[3].width()) as u16,
            Some(ModalButtonAction::EqNextPreset),
        ),
    ];
    let h1_rect = Rect {
        x: chunks[0].x,
        y: chunks[0].y,
        width: chunks[0].width,
        height: 1,
    };
    super::record_span_rects(h1_rect, true, &h1_items, &mut app.ui_rects.modal.buttons);

    let h2_items = [(
        (header_row_2[0].width() + header_row_2[1].width()) as u16,
        Some(ModalButtonAction::EqNormCycle),
    )];
    let h2_rect = Rect {
        x: chunks[0].x,
        y: chunks[0].y.saturating_add(1),
        width: chunks[0].width,
        height: 1,
    };
    super::record_span_rects(h2_rect, true, &h2_items, &mut app.ui_rects.modal.buttons);

    frame.render_widget(
        Paragraph::new(vec![Line::from(header_row_1), Line::from(header_row_2)])
            .alignment(Alignment::Center),
        chunks[0],
    );

    let rule = "─".repeat(inner.width.saturating_sub(2) as usize);
    frame.render_widget(
        Paragraph::new(Span::styled(
            rule.clone(),
            Style::default().fg(app.theme.border),
        ))
        .alignment(Alignment::Center),
        chunks[1],
    );

    let show_scale = chunks[2].width >= 60;
    let meter_area = if show_scale {
        let cols = Layout::default()
            .direction(Direction::Horizontal)
            .constraints([Constraint::Length(6), Constraint::Min(30)])
            .split(chunks[2]);
        let scale_h = cols[0].height.saturating_sub(2) as usize;
        let mid_row = scale_h / 2;
        let mut scale_lines = Vec::with_capacity(cols[0].height as usize);
        scale_lines.push(Line::raw(""));
        for r in 0..scale_h {
            let txt = if r == 0 {
                "+12dB"
            } else if r == mid_row {
                "  0dB"
            } else if r + 1 == scale_h {
                "-12dB"
            } else {
                ""
            };
            scale_lines.push(Line::from(Span::styled(
                txt,
                Style::default().fg(app.theme.muted),
            )));
        }
        scale_lines.push(Line::raw(""));
        frame.render_widget(Paragraph::new(scale_lines), cols[0]);
        cols[1]
    } else {
        chunks[2]
    };

    let band_cols = Layout::default()
        .direction(Direction::Horizontal)
        .constraints([Constraint::Fill(1); EQ_BAND_COUNT])
        .split(meter_area);

    for (i, &col_rect) in band_cols.iter().enumerate() {
        let gain = bands[i];
        let is_selected = i == selected;
        let col_bg = if is_selected {
            app.theme.highlight_bg
        } else {
            app.theme.surface
        };
        frame.render_widget(
            Block::default().style(Style::default().bg(col_bg)),
            col_rect,
        );

        let meter_h = col_rect.height.saturating_sub(2) as usize;
        let mid_row = meter_h / 2;
        let above_rows = mid_row;
        let below_rows = meter_h.saturating_sub(mid_row + 1);

        let filled_above = if gain > 0.05 && above_rows > 0 {
            (((gain / EQ_MAX_DB) * above_rows as f32).round() as usize).clamp(1, above_rows)
        } else {
            0
        };
        let filled_below = if gain < -0.05 && below_rows > 0 {
            ((((-gain) / EQ_MAX_DB) * below_rows as f32).round() as usize).clamp(1, below_rows)
        } else {
            0
        };

        let active_bar_color = if !app.config.eq_enabled {
            app.theme.muted
        } else if is_selected {
            app.theme.accent
        } else if gain >= 0.0 {
            app.theme.success
        } else {
            app.theme.warning
        };

        let db_text = if col_rect.width >= 9 {
            format!("{gain:+.1} dB")
        } else {
            format!("{gain:+.1}")
        };
        let db_style = Style::default()
            .bg(col_bg)
            .fg(if is_selected {
                app.theme.accent
            } else if gain.abs() >= 0.05 && app.config.eq_enabled {
                app.theme.fg
            } else {
                app.theme.muted
            })
            .add_modifier(if is_selected {
                Modifier::BOLD
            } else {
                Modifier::empty()
            });

        let mut band_lines = Vec::with_capacity(col_rect.height as usize);
        band_lines.push(Line::from(Span::styled(db_text, db_style)));

        for r in 0..meter_h {
            if r == mid_row {
                let zero_color = if gain.abs() < 0.05 {
                    if is_selected {
                        app.theme.accent
                    } else {
                        app.theme.muted
                    }
                } else {
                    active_bar_color
                };
                band_lines.push(Line::from(Span::styled(
                    "━━━",
                    Style::default().bg(col_bg).fg(zero_color),
                )));
            } else if r < mid_row {
                let is_filled = filled_above > 0 && r >= mid_row - filled_above;
                if is_filled {
                    band_lines.push(Line::from(Span::styled(
                        "███",
                        Style::default().bg(col_bg).fg(active_bar_color),
                    )));
                } else {
                    band_lines.push(Line::from(Span::styled(
                        "│",
                        Style::default().bg(col_bg).fg(app.theme.border),
                    )));
                }
            } else {
                let dist = r - mid_row;
                let is_filled = filled_below > 0 && dist <= filled_below;
                if is_filled {
                    band_lines.push(Line::from(Span::styled(
                        "███",
                        Style::default().bg(col_bg).fg(active_bar_color),
                    )));
                } else {
                    band_lines.push(Line::from(Span::styled(
                        "│",
                        Style::default().bg(col_bg).fg(app.theme.border),
                    )));
                }
            }
        }

        let freq_label = if is_selected && col_rect.width >= EQ_BAND_LABELS[i].len() as u16 + 2 {
            format!("▸ {}", EQ_BAND_LABELS[i])
        } else {
            EQ_BAND_LABELS[i].to_string()
        };
        let freq_style = Style::default()
            .bg(col_bg)
            .fg(if is_selected {
                app.theme.highlight_fg
            } else {
                app.theme.muted
            })
            .add_modifier(if is_selected {
                Modifier::BOLD
            } else {
                Modifier::empty()
            });
        band_lines.push(Line::from(Span::styled(freq_label, freq_style)));

        frame.render_widget(
            Paragraph::new(band_lines).alignment(Alignment::Center),
            col_rect,
        );
        app.ui_rects.modal.eq_sliders.push((
            Rect {
                x: col_rect.x,
                y: col_rect.y.saturating_add(1),
                width: col_rect.width,
                height: col_rect.height.saturating_sub(2).max(1),
            },
            i,
        ));
    }

    frame.render_widget(
        Paragraph::new(Span::styled(
            rule.clone(),
            Style::default().fg(app.theme.border),
        ))
        .alignment(Alignment::Center),
        chunks[3],
    );

    let mut custom_spans = vec![Span::styled(
        format!("{}: ", s.eq_custom_presets),
        Style::default().fg(app.theme.muted),
    )];
    if app.config.custom_eq_presets.is_empty() {
        custom_spans.push(Span::styled("—", Style::default().fg(app.theme.muted)));
    } else {
        for (idx, preset) in app.config.custom_eq_presets.iter().enumerate() {
            if idx > 0 {
                custom_spans.push(Span::raw(" "));
            }
            let is_active_custom = matches!(
                &selected_preset,
                Some(SelectedEqPreset::Custom(name)) if name.eq_ignore_ascii_case(&preset.name)
            );
            let pill_style = if is_active_custom {
                Style::default()
                    .fg(app.theme.accent)
                    .bg(app.theme.highlight_bg)
                    .add_modifier(Modifier::BOLD)
            } else {
                Style::default().fg(app.theme.fg)
            };
            custom_spans.push(Span::styled(
                format!("[{}]", sanitize_tui_text(&preset.name)),
                pill_style,
            ));
        }
    }

    let active_device_id = app.effective_active_audio_device();
    let active_device_label = app.audio_device_label(&active_device_id);
    let auto_badge = if app.config.device_auto_eq_enabled {
        format!("● {}", s.on_upper)
    } else {
        format!("○ {}", s.off_upper)
    };
    let auto_style = if app.config.device_auto_eq_enabled {
        Style::default()
            .fg(app.theme.success)
            .add_modifier(Modifier::BOLD)
    } else {
        Style::default().fg(app.theme.muted)
    };
    let device_row = vec![
        Span::styled(
            format!("{}: ", s.device_auto_eq),
            Style::default().fg(app.theme.muted),
        ),
        Span::styled(auto_badge, auto_style),
        Span::styled("  ·  ", Style::default().fg(app.theme.border)),
        Span::styled(
            format!("{}: ", s.device_eq_current_device),
            Style::default().fg(app.theme.muted),
        ),
        Span::styled(
            active_device_label,
            Style::default()
                .fg(app.theme.fg)
                .add_modifier(Modifier::BOLD),
        ),
    ];

    let bound_canonical = app
        .config
        .device_eq_profiles
        .get(&active_device_id)
        .and_then(|name| app.config.canonical_eq_preset_name(name));
    let (bound_text, bound_style) = match bound_canonical {
        Some(ref canonical) => (
            app.display_eq_preset_name(canonical),
            Style::default()
                .fg(app.theme.accent)
                .add_modifier(Modifier::BOLD),
        ),
        None => (
            s.device_eq_unbound.to_string(),
            Style::default().fg(app.theme.muted),
        ),
    };
    let binding_row = vec![
        Span::styled(
            format!("{}: ", s.device_eq_binding),
            Style::default().fg(app.theme.muted),
        ),
        Span::styled(bound_text, bound_style),
    ];

    let custom_hit_items: Vec<(u16, Option<ModalButtonAction>)> =
        if custom_rows == 1 && !app.config.custom_eq_presets.is_empty() {
            let mut items = Vec::with_capacity(custom_spans.len());
            let mut custom_idx = 0usize;
            for (i, sp) in custom_spans.iter().enumerate() {
                if i >= 1 && sp.content.starts_with('[') {
                    items.push((
                        sp.width() as u16,
                        Some(ModalButtonAction::EqSelectCustomPreset(custom_idx)),
                    ));
                    custom_idx += 1;
                } else {
                    items.push((sp.width() as u16, None));
                }
            }
            items
        } else {
            Vec::new()
        };

    let mut info_lines = vec![
        Line::from(custom_spans),
        Line::from(device_row),
        Line::from(binding_row),
    ];
    if let Some(ref buf) = saving {
        info_lines.push(Line::from(Span::styled(
            s.eq_save_preset_prompt,
            Style::default()
                .fg(app.theme.accent)
                .add_modifier(Modifier::BOLD),
        )));
        let mut input_spans = vec![Span::styled(
            format!("> {}▏", sanitize_tui_text(buf)),
            Style::default()
                .fg(app.theme.fg)
                .bg(app.theme.highlight_bg)
                .add_modifier(Modifier::BOLD),
        )];
        if buf.is_empty() {
            input_spans.push(Span::styled(
                format!(" {}", s.eq_preset_name_placeholder),
                Style::default().fg(app.theme.muted),
            ));
        }
        info_lines.push(Line::from(input_spans));
    }

    if !custom_hit_items.is_empty() {
        super::record_span_rects(
            Rect {
                x: chunks[4].x,
                y: chunks[4].y,
                width: chunks[4].width,
                height: 1,
            },
            true,
            &custom_hit_items,
            &mut app.ui_rects.modal.buttons,
        );
    }
    if chunks[4].height > custom_rows {
        app.ui_rects.modal.buttons.push((
            Rect {
                x: chunks[4].x,
                y: chunks[4].y + custom_rows,
                width: chunks[4].width,
                height: 1,
            },
            ModalButtonAction::EqAutoToggle,
        ));
    }
    if chunks[4].height > custom_rows + 1 {
        app.ui_rects.modal.buttons.push((
            Rect {
                x: chunks[4].x,
                y: chunks[4].y + custom_rows + 1,
                width: chunks[4].width,
                height: 1,
            },
            ModalButtonAction::EqCycleBind,
        ));
    }

    frame.render_widget(
        Paragraph::new(info_lines)
            .alignment(Alignment::Center)
            .wrap(Wrap { trim: true }),
        chunks[4],
    );

    frame.render_widget(
        Paragraph::new(Span::styled(rule, Style::default().fg(app.theme.border)))
            .alignment(Alignment::Center),
        chunks[5],
    );
    let hint_lines = if saving.is_some() {
        vec![Line::from(Span::styled(
            s.tui_equalizer_save_hints,
            Style::default().fg(app.theme.muted),
        ))]
    } else {
        let h_row0 = Rect {
            x: chunks[6].x,
            y: chunks[6].y,
            width: chunks[6].width,
            height: 1,
        };
        super::record_centered_text_action(
            h_row0,
            s.tui_equalizer_hints,
            "Space:",
            ModalButtonAction::EqToggle,
            &mut app.ui_rects.modal.buttons,
        );
        super::record_centered_text_action(
            h_row0,
            s.tui_equalizer_hints,
            "p/P:",
            ModalButtonAction::EqNextPreset,
            &mut app.ui_rects.modal.buttons,
        );
        super::record_centered_text_action(
            h_row0,
            s.tui_equalizer_hints,
            "r:",
            ModalButtonAction::EqReset,
            &mut app.ui_rects.modal.buttons,
        );
        if chunks[6].height >= 2 {
            let h_row1 = Rect {
                x: chunks[6].x,
                y: chunks[6].y + 1,
                width: chunks[6].width,
                height: 1,
            };
            super::record_centered_text_action(
                h_row1,
                s.tui_equalizer_custom_hints,
                "s:",
                ModalButtonAction::EqSave,
                &mut app.ui_rects.modal.buttons,
            );
            super::record_centered_text_action(
                h_row1,
                s.tui_equalizer_custom_hints,
                "d/Del:",
                ModalButtonAction::EqDeletePreset,
                &mut app.ui_rects.modal.buttons,
            );
            super::record_centered_text_action(
                h_row1,
                s.tui_equalizer_custom_hints,
                "a:",
                ModalButtonAction::EqAutoToggle,
                &mut app.ui_rects.modal.buttons,
            );
            super::record_centered_text_action(
                h_row1,
                s.tui_equalizer_custom_hints,
                "b:",
                ModalButtonAction::EqCycleBind,
                &mut app.ui_rects.modal.buttons,
            );
        }
        vec![
            Line::from(Span::styled(
                s.tui_equalizer_hints,
                Style::default().fg(app.theme.muted),
            )),
            Line::from(Span::styled(
                s.tui_equalizer_custom_hints,
                Style::default().fg(app.theme.muted),
            )),
        ]
    };
    frame.render_widget(
        Paragraph::new(hint_lines)
            .alignment(Alignment::Center)
            .wrap(Wrap { trim: true }),
        chunks[6],
    );
}

fn format_sample_rate_khz(hz: Option<u32>, unknown: &str) -> String {
    match hz {
        Some(rate) if rate > 0 => {
            if rate % 1000 == 0 {
                format!("{} kHz", rate / 1000)
            } else {
                format!("{:.1} kHz", rate as f64 / 1000.0)
            }
        }
        _ => unknown.to_string(),
    }
}

fn format_bit_depth(depth: Option<u8>, unknown: &str) -> String {
    match depth {
        Some(bits) if bits > 0 => format!("{bits}-bit"),
        _ => unknown.to_string(),
    }
}

fn format_channels(channels: Option<u32>, s: &sonata_runtime::i18n::UiStrings) -> String {
    match channels {
        Some(1) => s.channels_mono.to_string(),
        Some(2) => s.channels_stereo.to_string(),
        Some(6) => s.channels_5_1.to_string(),
        Some(8) => s.channels_7_1.to_string(),
        Some(n) if n > 0 => format!("{n} {}", s.channels_suffix),
        _ => s.unknown_label.to_string(),
    }
}

fn active_dsp_stages(app: &App, s: &sonata_runtime::i18n::UiStrings) -> Vec<String> {
    let mut stages = Vec::new();
    let bands = sanitize_eq_bands(app.config.eq_bands_db);
    if is_effective_eq_active(app.config.eq_enabled, &bands, app.config.eq_preamp_db) {
        stages.push(format!(
            "{} ({})",
            s.dsp_stage_eq,
            app.current_eq_preset_label()
        ));
    }
    match app.config.normalization_mode {
        NormalizationMode::Off => {}
        NormalizationMode::ReplayGainTrack | NormalizationMode::ReplayGainAlbum => {
            stages.push(format!(
                "{} ({})",
                s.dsp_stage_replaygain,
                app.config.normalization_mode.label_for(app.config.language)
            ));
        }
        NormalizationMode::Dynamic => {
            stages.push(s.dsp_stage_dynamic.to_string());
        }
    }
    if app.config.skip_silence && !app.video_mode {
        stages.push(s.dsp_stage_skip_silence.to_string());
    }
    let crossfade = if app.video_mode || app.config.audio_exclusive {
        0
    } else {
        sanitize_crossfade_secs(app.config.crossfade_secs)
    };
    if !app.video_mode && !app.config.audio_exclusive && app.config.automix_enabled {
        stages.push(s.automix.to_string());
    } else if crossfade > 0 {
        stages.push(format!("{} ({crossfade}s)", s.dsp_stage_crossfade));
    }
    if (app.playback_speed - 1.0).abs() >= 0.01 {
        stages.push(format!(
            "{} ({:.2}x)",
            s.dsp_stage_speed, app.playback_speed
        ));
    }
    stages
}

pub(super) fn render_audio_pipeline(frame: &mut Frame<'_>, area: Rect, app: &mut App) {
    let s = sonata_runtime::i18n::strings(app.config.language);
    let telemetry = app.audio_pipeline.clone();
    let bit_transparent = app.is_bit_transparent_dsp();
    let exclusive_active = app.config.audio_exclusive && telemetry.exclusive_supported;
    let show_fallback = telemetry.device_fallback_active;
    let show_exclusive_note = app.config.audio_exclusive && !telemetry.exclusive_supported;
    let show_dac_busy = telemetry.dac_contention_notice.is_some();

    let extra_notice_rows =
        u16::from(show_fallback) + u16::from(show_exclusive_note) + u16::from(show_dac_busy);
    let hint_rows = if area.width >= s.tui_audio_pipeline_hints.chars().count() as u16 + 6 {
        1
    } else {
        2
    };
    let target_h = (17 + extra_notice_rows + hint_rows).min(area.height);
    let popup = sized_popup(54, 86, target_h, area);
    frame.render_widget(Clear, popup);

    let block = Block::default()
        .title(s.tui_audio_pipeline_title)
        .title_alignment(Alignment::Center)
        .borders(Borders::ALL)
        .border_type(BorderType::Rounded)
        .border_style(Style::default().fg(app.theme.accent))
        .style(Style::default().bg(app.theme.surface).fg(app.theme.fg));
    let inner = block.inner(popup);
    frame.render_widget(block, popup);
    super::begin_modal_mouse(frame, popup, app);

    if inner.height < 6 || inner.width < 20 {
        return;
    }

    let chunks = Layout::default()
        .direction(Direction::Vertical)
        .constraints([
            Constraint::Length(1),
            Constraint::Length(1),
            Constraint::Min(4),
            Constraint::Length(1),
            Constraint::Length(hint_rows),
        ])
        .split(inner);

    let path_label = if bit_transparent {
        s.bit_transparent
    } else {
        s.active_dsp
    };
    let path_style = Style::default()
        .fg(if bit_transparent {
            app.theme.success
        } else {
            app.theme.accent
        })
        .add_modifier(Modifier::BOLD);
    let mode_label = if exclusive_active {
        s.output_exclusive
    } else {
        s.output_shared
    };
    let mode_style = Style::default()
        .fg(if exclusive_active {
            app.theme.success
        } else {
            app.theme.muted
        })
        .add_modifier(Modifier::BOLD);

    let header = Line::from(vec![
        Span::styled(
            format!("{}: ", s.signal_path),
            Style::default().fg(app.theme.muted),
        ),
        Span::styled(path_label, path_style),
        Span::styled("  ·  ", Style::default().fg(app.theme.border)),
        Span::styled(mode_label, mode_style),
    ]);
    frame.render_widget(
        Paragraph::new(header).alignment(Alignment::Center),
        chunks[0],
    );

    let rule = "─".repeat(inner.width.saturating_sub(2) as usize);
    frame.render_widget(
        Paragraph::new(Span::styled(
            rule.clone(),
            Style::default().fg(app.theme.border),
        ))
        .alignment(Alignment::Center),
        chunks[1],
    );

    let delivery_badge = match telemetry.delivery.as_str() {
        "offline" => s.delivery_offline,
        "cached" => s.delivery_cached,
        "stream" => s.delivery_stream,
        _ if app.playback.current_track().is_some() => s.delivery_stream,
        _ => s.idle,
    };
    let source_text = if !telemetry.source_label.trim().is_empty() {
        sanitize_tui_text(&telemetry.source_label)
    } else if let Some(track) = app.playback.current_track() {
        crate::app::tui_track_source_tag(track).to_string()
    } else {
        s.idle.to_string()
    };

    let codec_text = telemetry
        .codec
        .as_deref()
        .filter(|c| !c.trim().is_empty())
        .map(sanitize_tui_text)
        .unwrap_or_else(|| s.unknown_label.to_string());
    let bitrate_text = match telemetry.bitrate_kbps {
        Some(kbps) if kbps > 0 => format!("{kbps} kbps"),
        _ if telemetry.codec.is_some() || app.playback.current_track().is_some() => {
            "VBR".to_string()
        }
        _ => "-".to_string(),
    };
    let in_rate = format_sample_rate_khz(telemetry.input_sample_rate_hz, s.unknown_label);
    let in_depth = format_bit_depth(telemetry.input_bit_depth, s.unknown_label);
    let in_ch = format_channels(telemetry.input_channels, s);

    let dsp_stages = active_dsp_stages(app, s);
    let dsp_text = if bit_transparent || dsp_stages.is_empty() {
        s.bit_transparent.to_string()
    } else {
        dsp_stages.join(" · ")
    };

    let device_name = audio_device_display_name(app, s);
    let ao_name = telemetry
        .current_ao
        .as_deref()
        .filter(|ao| !ao.trim().is_empty())
        .map(sanitize_tui_text)
        .unwrap_or_else(|| s.unknown_label.to_string());
    let out_rate = format_sample_rate_khz(telemetry.output_sample_rate_hz, s.unknown_label);
    let out_depth = format_bit_depth(telemetry.output_bit_depth, s.unknown_label);
    let out_ch = format_channels(telemetry.output_channels, s);
    let (rate_badge, rate_color) = if telemetry.resampled {
        (
            format!("{} ({in_rate} → {out_rate})", s.rate_resampled),
            app.theme.warning,
        )
    } else {
        (s.rate_native.to_string(), app.theme.success)
    };

    let stage_hdr = |idx: &str, title: &str| {
        Line::from(vec![
            Span::styled(
                format!(" {idx}  "),
                Style::default()
                    .fg(app.theme.accent)
                    .add_modifier(Modifier::BOLD),
            ),
            Span::styled(
                title.to_string(),
                Style::default()
                    .fg(app.theme.fg)
                    .add_modifier(Modifier::BOLD),
            ),
        ])
    };

    let mut body_lines = vec![
        stage_hdr("1.", s.pipeline_stage_source),
        Line::from(vec![
            Span::raw("     "),
            Span::styled(
                source_text,
                Style::default()
                    .fg(app.theme.fg)
                    .add_modifier(Modifier::BOLD),
            ),
            Span::styled("  ·  ", Style::default().fg(app.theme.border)),
            Span::styled(delivery_badge, Style::default().fg(app.theme.accent)),
        ]),
        stage_hdr("2.", s.pipeline_stage_decoder),
        Line::from(vec![
            Span::raw("     "),
            Span::styled(
                format!("{codec_text} · {bitrate_text}"),
                Style::default().fg(app.theme.fg),
            ),
            Span::styled("  ·  ", Style::default().fg(app.theme.border)),
            Span::styled(
                format!("{in_rate} / {in_depth} / {in_ch}"),
                Style::default().fg(app.theme.muted),
            ),
        ]),
        stage_hdr("3.", s.pipeline_stage_processing),
        Line::from(vec![
            Span::raw("     "),
            Span::styled(
                dsp_text,
                Style::default()
                    .fg(if bit_transparent {
                        app.theme.success
                    } else {
                        app.theme.accent
                    })
                    .add_modifier(Modifier::BOLD),
            ),
        ]),
        stage_hdr("4.", s.pipeline_stage_output),
        Line::from(vec![
            Span::raw("     "),
            Span::styled(device_name, Style::default().fg(app.theme.fg)),
            Span::styled("  ·  ", Style::default().fg(app.theme.border)),
            Span::styled(ao_name, Style::default().fg(app.theme.muted)),
            Span::styled("  ·  ", Style::default().fg(app.theme.border)),
            Span::styled(mode_label, mode_style),
        ]),
        Line::from(vec![
            Span::raw("     "),
            Span::styled(
                format!("{out_rate} / {out_depth} / {out_ch}"),
                Style::default().fg(app.theme.muted),
            ),
            Span::styled("  ·  ", Style::default().fg(app.theme.border)),
            Span::styled(
                rate_badge,
                Style::default().fg(rate_color).add_modifier(Modifier::BOLD),
            ),
        ]),
    ];

    if show_fallback {
        body_lines.push(Line::from(vec![
            Span::raw("     "),
            Span::styled(
                format!(
                    "{} {}",
                    crate::ui::icons::WARN,
                    s.output_device_fallback_notice
                ),
                Style::default().fg(app.theme.warning),
            ),
        ]));
    }
    if show_exclusive_note {
        body_lines.push(Line::from(vec![
            Span::raw("     "),
            Span::styled(
                format!(
                    "{} {}",
                    crate::ui::icons::INFO,
                    s.exclusive_unsupported_notice
                ),
                Style::default().fg(app.theme.warning),
            ),
        ]));
    }
    if show_dac_busy {
        body_lines.push(Line::from(vec![
            Span::raw("     "),
            Span::styled(
                format!("{} {}", crate::ui::icons::WARN, s.dac_busy_notice),
                Style::default().fg(app.theme.warning),
            ),
        ]));
    }

    frame.render_widget(
        Paragraph::new(body_lines).wrap(Wrap { trim: false }),
        chunks[2],
    );

    frame.render_widget(
        Paragraph::new(Span::styled(rule, Style::default().fg(app.theme.border)))
            .alignment(Alignment::Center),
        chunks[3],
    );
    super::record_centered_text_action(
        chunks[4],
        s.tui_audio_pipeline_hints,
        "b:",
        ModalButtonAction::PipelineBitPerfect,
        &mut app.ui_rects.modal.buttons,
    );
    super::record_centered_text_action(
        chunks[4],
        s.tui_audio_pipeline_hints,
        "o:",
        ModalButtonAction::PipelineDevice,
        &mut app.ui_rects.modal.buttons,
    );
    super::record_centered_text_action(
        chunks[4],
        s.tui_audio_pipeline_hints,
        "A:",
        ModalButtonAction::PipelineEq,
        &mut app.ui_rects.modal.buttons,
    );
    super::record_centered_text_action(
        chunks[4],
        s.tui_audio_pipeline_hints,
        "r:",
        ModalButtonAction::PipelineRefresh,
        &mut app.ui_rects.modal.buttons,
    );
    frame.render_widget(
        Paragraph::new(Span::styled(
            s.tui_audio_pipeline_hints,
            Style::default().fg(app.theme.muted),
        ))
        .alignment(Alignment::Center)
        .wrap(Wrap { trim: true }),
        chunks[4],
    );
}
