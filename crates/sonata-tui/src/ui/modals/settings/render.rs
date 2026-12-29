use super::*;

pub(crate) fn render_settings(frame: &mut Frame<'_>, area: Rect, app: &mut App, selected: usize) {
    let s = sonata_runtime::i18n::strings(app.config.language);
    let entries = build_settings_entries(app);
    let count = entries.len();
    let selected = if count == 0 {
        0
    } else {
        selected.min(count - 1)
    };

    let target_h = (count as u16 + 13).clamp(14, 34).min(area.height);
    let popup = sized_popup(48, 88, target_h, area);
    frame.render_widget(Clear, popup);

    let clean_title = crate::ui::icons::strip_decorative_prefix(s.tui_settings_title);
    let title = if count > 0 {
        format!(" {clean_title} ({}/{}) ", selected + 1, count)
    } else {
        format!(" {clean_title} ")
    };
    let block = Block::default()
        .title(title)
        .title_alignment(Alignment::Center)
        .borders(Borders::ALL)
        .border_type(BorderType::Rounded)
        .border_style(Style::default().fg(app.theme.accent))
        .style(Style::default().bg(app.theme.surface).fg(app.theme.fg));
    let inner = block.inner(popup);
    frame.render_widget(block, popup);
    crate::ui::modals::begin_modal_mouse(frame, popup, app);

    if inner.height < 6 || inner.width < 16 {
        return;
    }

    let tab_labels = [
        s.tui_settings_tab_all,
        s.tui_settings_tab_platform,
        s.tui_settings_tab_audio,
        s.tui_settings_tab_appearance,
        s.tui_settings_tab_storage,
        s.tui_settings_tab_system,
    ];
    let active_tab = app.settings_tab.min(SETTINGS_TAB_COUNT - 1);
    let tab_bar_rect = Rect {
        x: inner.x,
        y: inner.y,
        width: inner.width,
        height: 1,
    };
    let mut tab_spans: Vec<Span<'_>> = Vec::new();
    let mut cur_x = tab_bar_rect.x.saturating_add(1);
    let max_x = tab_bar_rect.x + tab_bar_rect.width;
    tab_spans.push(Span::raw(" "));
    for (idx, lbl) in tab_labels.iter().enumerate() {
        let is_active = idx == active_tab;
        let text = format!(" {lbl} ");
        let w = crate::ui::icons::display_width(&text) as u16;
        if cur_x + 1 >= max_x {
            break;
        }
        let clipped_text = if cur_x + w > max_x {
            crate::ui::icons::truncate_display(&text, max_x.saturating_sub(cur_x) as usize)
        } else {
            text
        };
        let style = if is_active {
            Style::default()
                .bg(app.theme.accent)
                .fg(crate::theme_tui::contrast_fg_on(
                    app.theme.accent,
                    app.theme.bg,
                ))
                .add_modifier(Modifier::BOLD)
        } else {
            Style::default().bg(app.theme.surface).fg(app.theme.muted)
        };
        let span = Span::styled(clipped_text, style);
        let sw = span.width() as u16;
        app.ui_rects.modal.tabs.push((
            Rect {
                x: cur_x,
                y: tab_bar_rect.y,
                width: sw.min(max_x.saturating_sub(cur_x)),
                height: 1,
            },
            idx,
        ));
        cur_x = cur_x.saturating_add(sw + 1);
        tab_spans.push(span);
        if idx + 1 < tab_labels.len() && cur_x < max_x {
            tab_spans.push(Span::raw(" "));
        }
    }
    frame.render_widget(Paragraph::new(Line::from(tab_spans)), tab_bar_rect);

    let top_rule_rect = Rect {
        x: inner.x,
        y: inner.y + 1,
        width: inner.width,
        height: 1,
    };
    if top_rule_rect.width > 2 {
        let rule = "─".repeat(top_rule_rect.width.saturating_sub(2) as usize);
        frame.render_widget(
            Paragraph::new(Span::styled(rule, Style::default().fg(app.theme.border)))
                .alignment(Alignment::Center),
            top_rule_rect,
        );
    }

    let list_start_y = inner.y + 2;
    let show_desc = inner.height >= 18;
    let show_sections = active_tab == 0 && inner.height >= 16;
    let bottom_reserved: u16 = if show_desc { 4 } else { 2 };
    let list_avail_h = inner.height.saturating_sub(2 + bottom_reserved);

    enum VisualRow<'a> {
        Section(&'static str),
        Setting(usize, &'a SettingEntry),
    }

    let mut visual_rows: Vec<VisualRow<'_>> = Vec::with_capacity(entries.len() + 6);
    let mut selected_visual_idx = 0usize;
    for (idx, entry) in entries.iter().enumerate() {
        if show_sections {
            if let Some(sec) = entry.section {
                visual_rows.push(VisualRow::Section(sec));
            }
        }
        if idx == selected {
            selected_visual_idx = visual_rows.len();
        }
        visual_rows.push(VisualRow::Setting(idx, entry));
    }

    let max_rows = list_avail_h as usize;
    let scroll_start = if visual_rows.len() <= max_rows || selected_visual_idx < max_rows / 2 {
        0
    } else {
        (selected_visual_idx - max_rows / 2).min(visual_rows.len() - max_rows)
    };
    let scrollable = visual_rows.len() > max_rows && max_rows > 0;
    let thumb_y = if scrollable {
        let max_scroll = visual_rows.len().saturating_sub(max_rows).max(1);
        let frac = (scroll_start as f32 / max_scroll as f32).clamp(0.0, 1.0);
        Some((frac * max_rows.saturating_sub(1) as f32).round() as usize)
    } else {
        None
    };

    for (v_offset, v_row) in visual_rows
        .iter()
        .skip(scroll_start)
        .take(max_rows)
        .enumerate()
    {
        let row_rect = Rect {
            x: inner.x,
            y: list_start_y + v_offset as u16,
            width: inner.width,
            height: 1,
        };
        match v_row {
            VisualRow::Section(title) => {
                let title_len = title.chars().count();
                let rule_w = row_rect.width.saturating_sub(title_len as u16 + 6) as usize;
                let line = Line::from(vec![
                    Span::styled(" ── ", Style::default().fg(app.theme.border)),
                    Span::styled(
                        *title,
                        Style::default()
                            .fg(app.theme.accent)
                            .add_modifier(Modifier::BOLD),
                    ),
                    Span::styled(
                        format!(" {}", "─".repeat(rule_w)),
                        Style::default().fg(app.theme.border),
                    ),
                ]);
                frame.render_widget(Paragraph::new(line), row_rect);
            }
            VisualRow::Setting(index, entry) => {
                app.ui_rects.modal.rows.push((row_rect, *index));
                let is_selected = *index == selected;
                let row_style = if is_selected {
                    Style::default().bg(app.theme.highlight_bg)
                } else {
                    Style::default().bg(app.theme.surface)
                };
                frame.render_widget(Block::default().style(row_style), row_rect);

                let label_w = settings_label_width(row_rect.width);
                let cols = Layout::default()
                    .direction(Direction::Horizontal)
                    .constraints([
                        Constraint::Length(1),
                        Constraint::Length(2),
                        Constraint::Length(label_w),
                        Constraint::Min(10),
                        Constraint::Length(1),
                    ])
                    .split(row_rect);

                let marker = if is_selected { "▎" } else { " " };
                frame.render_widget(
                    Paragraph::new(Span::styled(
                        marker,
                        row_style.fg(app.theme.accent).add_modifier(Modifier::BOLD),
                    )),
                    cols[0],
                );
                frame.render_widget(
                    Paragraph::new(Span::styled(" ", row_style.fg(app.theme.accent))),
                    cols[1],
                );

                let label_style = if is_selected {
                    row_style
                        .fg(app.theme.highlight_fg)
                        .add_modifier(Modifier::BOLD)
                } else {
                    row_style.fg(app.theme.fg)
                };
                frame.render_widget(
                    Paragraph::new(Span::styled(entry.label, label_style)),
                    cols[2],
                );

                let arrow_style = if is_selected {
                    row_style.fg(app.theme.accent).add_modifier(Modifier::BOLD)
                } else {
                    row_style.fg(app.theme.muted)
                };

                let mut val_spans: Vec<Span<'_>> = Vec::new();
                if entry.adjustable && is_selected {
                    val_spans.push(Span::styled(
                        format!("{} ", crate::ui::icons::CHEVRON_L),
                        arrow_style,
                    ));
                }
                match &entry.value {
                    SettingValueKind::Toggle(enabled, on_lbl, off_lbl) => {
                        let (dot, lbl, color) = if *enabled {
                            (
                                format!("{} ", crate::ui::icons::BULLET),
                                *on_lbl,
                                app.theme.success,
                            )
                        } else {
                            (
                                format!("{} ", crate::ui::icons::BULLET_HOLLOW),
                                *off_lbl,
                                app.theme.muted,
                            )
                        };
                        val_spans.push(Span::styled(
                            dot,
                            row_style.fg(color).add_modifier(Modifier::BOLD),
                        ));
                        val_spans.push(Span::styled(
                            lbl,
                            row_style
                                .fg(if *enabled { color } else { app.theme.muted })
                                .add_modifier(if is_selected {
                                    Modifier::BOLD
                                } else {
                                    Modifier::empty()
                                }),
                        ));
                    }
                    SettingValueKind::Text(text) => {
                        let color = if entry.adjustable {
                            app.theme.accent
                        } else {
                            app.theme.muted
                        };
                        val_spans.push(Span::styled(
                            text.clone(),
                            row_style.fg(color).add_modifier(if is_selected {
                                Modifier::BOLD
                            } else {
                                Modifier::empty()
                            }),
                        ));
                    }
                    SettingValueKind::ThemeSwatch(name) => {
                        val_spans.push(Span::styled("█", row_style.fg(app.theme.accent)));
                        val_spans.push(Span::styled("█", row_style.fg(app.theme.success)));
                        val_spans.push(Span::styled("█ ", row_style.fg(app.theme.highlight_fg)));
                        val_spans.push(Span::styled(
                            name.clone(),
                            row_style.fg(app.theme.accent).add_modifier(Modifier::BOLD),
                        ));
                    }
                    SettingValueKind::OpacityBar(val) => {
                        let pct = (val * 100.0).round() as u32;
                        let steps = ((val - 0.5).clamp(0.0, 0.5) / 0.5 * 8.0).round() as usize;
                        let fill = "━".repeat(steps.min(8));
                        let rest = "─".repeat(8usize.saturating_sub(steps.min(8)));
                        val_spans.push(Span::styled(fill, row_style.fg(app.theme.accent)));
                        val_spans.push(Span::styled("●", row_style.fg(app.theme.highlight_fg)));
                        val_spans.push(Span::styled(rest, row_style.fg(app.theme.border)));
                        val_spans.push(Span::styled(
                            format!(" {pct}%"),
                            row_style.fg(app.theme.fg).add_modifier(Modifier::BOLD),
                        ));
                    }
                    SettingValueKind::UpdateBadge(text, is_new) => {
                        let color = if *is_new {
                            app.theme.warning
                        } else {
                            app.theme.success
                        };
                        val_spans.push(Span::styled(
                            text.clone(),
                            row_style.fg(color).add_modifier(Modifier::BOLD),
                        ));
                    }
                }
                if entry.adjustable && is_selected {
                    val_spans.push(Span::styled(
                        format!(" {}", crate::ui::icons::CHEVRON_R),
                        arrow_style,
                    ));
                }

                frame.render_widget(
                    Paragraph::new(Line::from(val_spans)).alignment(Alignment::Right),
                    cols[3],
                );

                if let Some(ty) = thumb_y {
                    let ch = if v_offset == ty { "┃" } else { "│" };
                    let color = if v_offset == ty {
                        app.theme.accent
                    } else {
                        app.theme.border
                    };
                    frame.render_widget(
                        Paragraph::new(Span::styled(ch, row_style.fg(color))),
                        cols[4],
                    );
                }
            }
        }
    }

    let footer_start_y = inner.y + inner.height.saturating_sub(bottom_reserved);
    let divider_rect = Rect {
        x: inner.x,
        y: footer_start_y,
        width: inner.width,
        height: 1,
    };
    if divider_rect.width > 2 {
        let rule = "─".repeat(divider_rect.width.saturating_sub(2) as usize);
        frame.render_widget(
            Paragraph::new(Span::styled(rule, Style::default().fg(app.theme.border)))
                .alignment(Alignment::Center),
            divider_rect,
        );
    }

    if show_desc {
        let desc_rect = Rect {
            x: inner.x + 1,
            y: footer_start_y + 1,
            width: inner.width.saturating_sub(2),
            height: 2,
        };
        let desc_text = entries.get(selected).map(|e| e.description).unwrap_or("");
        frame.render_widget(
            Paragraph::new(Span::styled(
                desc_text,
                Style::default().fg(app.theme.muted),
            ))
            .wrap(Wrap { trim: true })
            .alignment(Alignment::Center),
            desc_rect,
        );
    }

    let hint_rect = Rect {
        x: inner.x,
        y: inner.y + inner.height.saturating_sub(1),
        width: inner.width,
        height: 1,
    };
    let hint = if hint_rect.width >= 66 {
        s.tui_settings_hints_tab
    } else {
        s.tui_settings_hints_narrow
    };
    frame.render_widget(
        Paragraph::new(Span::styled(hint, Style::default().fg(app.theme.muted)))
            .alignment(Alignment::Center),
        hint_rect,
    );
}
