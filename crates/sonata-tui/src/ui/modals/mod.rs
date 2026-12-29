//! Modal dialogs and popup overlays for the Sonata terminal UI.
//!
//! 1. **Dispatcher (`render`)**: Routes `ActiveModal` variants to domain submodules.
//! 2. **Shared Geometry (`sized_popup`)**: Computes terminal-clamped centered modal rectangles.
//! 3. **Submodules**: Separates general/library dialogs, settings, audio DSP/pipeline, remote servers, and stats/scrobbling.

mod audio;
mod ecosystem;
mod extensions;
mod general;
mod servers;
mod settings;
#[cfg(test)]
mod tests;

use crate::app::{ActiveModal, App, ModalButtonAction, ModalMouseRects};
use ratatui::layout::{Alignment, Rect};
use ratatui::style::Style;
use ratatui::text::{Line, Span};
use ratatui::widgets::Paragraph;
use ratatui::Frame;

#[cfg(test)]
pub(crate) use settings::{settings_label_width, settings_popup_rect};
pub(crate) use settings::{
    settings_row_at, settings_row_index, visible_settings_count, SettingsRow, SETTINGS_TAB_COUNT,
};

/// Records the active modal popup bounds and renders a clickable top-right `[x]` close badge.
pub(super) fn begin_modal_mouse(frame: &mut Frame<'_>, popup: Rect, app: &mut App) {
    app.ui_rects.modal = ModalMouseRects {
        popup,
        ..Default::default()
    };
    if popup.width >= 10 && popup.height >= 3 {
        let close_rect = Rect {
            x: popup.x + popup.width.saturating_sub(4),
            y: popup.y,
            width: 3,
            height: 1,
        };
        frame.render_widget(
            Paragraph::new(crate::ui::icons::center_in_cells(
                crate::ui::icons::CLOSE,
                3,
            ))
            .alignment(Alignment::Center)
            .style(Style::default().fg(app.theme.muted).bg(app.theme.surface)),
            close_rect,
        );
        app.ui_rects.modal.close_btn = close_rect;
    }
}

/// Renders centered clickable `[Label]` buttons onto `area` and records their modal button rects.
pub(super) fn render_modal_button_bar(
    frame: &mut Frame<'_>,
    area: Rect,
    app: &mut App,
    items: &[(&str, ModalButtonAction, bool)],
) {
    if area.height == 0 || area.width < 4 || items.is_empty() {
        return;
    }
    let mut spans: Vec<Span<'static>> = Vec::with_capacity(items.len() * 2);
    let mut widths: Vec<(u16, ModalButtonAction)> = Vec::with_capacity(items.len());
    for (idx, &(label, action, highlighted)) in items.iter().enumerate() {
        if idx > 0 {
            spans.push(Span::raw(" "));
        }
        let text = format!("[{}]", super::sanitize_tui_text(label));
        let style = if highlighted {
            Style::default()
                .bg(app.theme.accent)
                .fg(crate::theme_tui::contrast_fg_on(
                    app.theme.accent,
                    app.theme.bg,
                ))
                .add_modifier(ratatui::style::Modifier::BOLD)
        } else {
            Style::default().bg(app.theme.highlight_bg).fg(app.theme.fg)
        };
        let span = Span::styled(text, style);
        widths.push((span.width() as u16, action));
        spans.push(span);
    }
    let line = Line::from(spans);
    let line_w = (line.width() as u16).min(area.width);
    let start_x = area.x + area.width.saturating_sub(line_w) / 2;
    let mut cur_x = start_x;
    for (idx, (w, action)) in widths.into_iter().enumerate() {
        if idx > 0 {
            cur_x = cur_x.saturating_add(1);
        }
        if cur_x < area.x + area.width {
            let clipped_w = w.min((area.x + area.width).saturating_sub(cur_x));
            if clipped_w > 0 {
                app.ui_rects.modal.buttons.push((
                    Rect {
                        x: cur_x,
                        y: area.y,
                        width: clipped_w,
                        height: 1,
                    },
                    action,
                ));
            }
        }
        cur_x = cur_x.saturating_add(w);
    }
    frame.render_widget(Paragraph::new(line).alignment(Alignment::Center), area);
}

/// Records clickable row rectangles for a stateful `List` widget given its `ListState` offset.
pub(super) fn record_list_rows(
    list_area: Rect,
    offset: usize,
    total_items: usize,
    out: &mut Vec<(Rect, usize)>,
) {
    if list_area.width == 0 || list_area.height == 0 || offset >= total_items {
        return;
    }
    let visible = (list_area.height as usize).min(total_items.saturating_sub(offset));
    for vis in 0..visible {
        out.push((
            Rect {
                x: list_area.x,
                y: list_area.y + vis as u16,
                width: list_area.width,
                height: 1,
            },
            offset + vis,
        ));
    }
}

/// Records horizontal hit rectangles for spans rendered in a single-row area.
pub(super) fn record_span_rects<T: Copy>(
    area: Rect,
    centered: bool,
    items: &[(u16, Option<T>)],
    out: &mut Vec<(Rect, T)>,
) {
    if area.width == 0 || area.height == 0 {
        return;
    }
    let total_w: u16 = items.iter().map(|(w, _)| *w).sum();
    let clamped_w = total_w.min(area.width);
    let mut cur_x = if centered {
        area.x + area.width.saturating_sub(clamped_w) / 2
    } else {
        area.x
    };
    let end_x = area.x + area.width;
    for &(w, tag) in items {
        if let Some(val) = tag {
            if cur_x < end_x && w > 0 {
                out.push((
                    Rect {
                        x: cur_x,
                        y: area.y,
                        width: w.min(end_x.saturating_sub(cur_x)),
                        height: 1,
                    },
                    val,
                ));
            }
        }
        cur_x = cur_x.saturating_add(w);
    }
}

/// Records the rendered bounds of `needle` inside a centered footer/hint line.
pub(super) fn record_centered_text_action(
    area: Rect,
    full_line: &str,
    needle: &str,
    action: ModalButtonAction,
    out: &mut Vec<(Rect, ModalButtonAction)>,
) {
    record_text_action(area, true, full_line, needle, action, out);
}

/// Records the rendered bounds of `needle` inside a left-aligned footer/hint line.
pub(super) fn record_left_text_action(
    area: Rect,
    full_line: &str,
    needle: &str,
    action: ModalButtonAction,
    out: &mut Vec<(Rect, ModalButtonAction)>,
) {
    record_text_action(area, false, full_line, needle, action, out);
}

fn record_text_action(
    area: Rect,
    centered: bool,
    full_line: &str,
    needle: &str,
    action: ModalButtonAction,
    out: &mut Vec<(Rect, ModalButtonAction)>,
) {
    if area.width == 0 || area.height == 0 {
        return;
    }
    let Some(byte_idx) = full_line.find(needle) else {
        return;
    };
    let line_w = (Span::raw(full_line).width() as u16).min(area.width);
    let start_x = if centered {
        area.x + area.width.saturating_sub(line_w) / 2
    } else {
        area.x
    };
    let prefix_w = Span::raw(&full_line[..byte_idx]).width() as u16;
    let tail = &full_line[byte_idx..];
    let seg_len = tail.find("  ").unwrap_or(tail.len());
    let needle_w = Span::raw(&tail[..seg_len]).width() as u16;
    let x = start_x.saturating_add(prefix_w);
    let end_x = area.x + area.width;
    if x < end_x && needle_w > 0 {
        out.push((
            Rect {
                x,
                y: area.y,
                width: needle_w.min(end_x.saturating_sub(x)),
                height: 1,
            },
            action,
        ));
    }
}

/// Renders the currently active modal dialog (if any).
pub(crate) fn render(frame: &mut Frame<'_>, area: Rect, app: &mut App) {
    let modal = app.modal.clone();
    match &modal {
        ActiveModal::None => {}
        ActiveModal::ImageWarning(selected) => {
            general::render_image_warning(frame, area, app, *selected)
        }
        ActiveModal::ThemePicker(selected, _) => {
            general::render_theme_picker(frame, area, app, *selected)
        }
        ActiveModal::SpotifyImport(input) => {
            general::render_spotify_import(frame, area, app, input)
        }
        ActiveModal::ImportPlaylist { buf } => {
            general::render_import_playlist(frame, area, app, buf)
        }
        ActiveModal::AddToPlaylist(selected) => {
            general::render_add_to_playlist(frame, area, app, *selected)
        }
        ActiveModal::CreatePlaylist { buf, personal } => {
            general::render_create_playlist(frame, area, app, buf, *personal)
        }
        ActiveModal::RenamePersonalPlaylist { buf, .. } => {
            general::render_rename_personal_playlist(frame, area, app, buf)
        }
        ActiveModal::Settings(selected) => settings::render_settings(frame, area, app, *selected),
        ActiveModal::ProviderAccounts(selected) => {
            general::render_provider_accounts(frame, area, app, *selected)
        }
        ActiveModal::LyricsProviders(selected) => {
            general::render_lyrics_providers(frame, area, app, *selected)
        }
        ActiveModal::TextInput {
            title, prompt, buf, ..
        } => general::render_text_input(frame, area, app, title, prompt, buf),
        ActiveModal::LocalMusicManager(selected) => {
            general::render_local_music_manager(frame, area, app, *selected)
        }
        ActiveModal::ServerManager(selected) => {
            servers::render_server_manager(frame, area, app, *selected)
        }
        ActiveModal::ExtensionManager(selected) => {
            extensions::render_extension_manager(frame, area, app, *selected)
        }
        ActiveModal::AddServer(form) => servers::render_add_server(frame, area, app, form),
        ActiveModal::ServerBrowser(st) => servers::render_server_browser(frame, area, app, st),
        ActiveModal::ListeningStats(st) => ecosystem::render_listening_stats(frame, area, app, st),
        ActiveModal::LastFmConfig(form) => ecosystem::render_lastfm_form(frame, area, app, form),
        ActiveModal::ListenBrainzConfig(form) => {
            ecosystem::render_listenbrainz_form(frame, area, app, form)
        }
        ActiveModal::Equalizer { selected_band } => {
            audio::render_equalizer(frame, area, app, *selected_band)
        }
        ActiveModal::PersonalMixes {
            selected,
            open_mix_idx,
            track_cursor,
        } => general::render_personal_mixes(
            frame,
            area,
            app,
            *selected,
            *open_mix_idx,
            *track_cursor,
        ),
        ActiveModal::AudioPipeline => audio::render_audio_pipeline(frame, area, app),
        ActiveModal::Help => general::render_help(frame, area, app),
    }
}

/// Computes a centered popup rectangle clamped safely within `area`.
pub(crate) fn sized_popup(min_w: u16, max_w: u16, target_h: u16, area: Rect) -> Rect {
    let avail_w = area.width.saturating_sub(2).max(1);
    let clamped_max = max_w.min(avail_w).max(1);
    let clamped_min = min_w.min(clamped_max);
    let width = area.width.saturating_sub(4).clamp(clamped_min, clamped_max);
    let height = target_h.min(area.height).max(1.min(area.height));
    Rect {
        x: area.x + area.width.saturating_sub(width) / 2,
        y: area.y + area.height.saturating_sub(height) / 2,
        width,
        height,
    }
}
