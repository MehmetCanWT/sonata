//! Ratatui color adapter translating `crate::theme::Theme` palettes into TUI styles.
//!
//! 1. **Color Conversion**: Maps `RgbColor` variants (`Rgb`, `Reset`, `Ansi`) to `ratatui::style::Color`.
//! 2. **Palette Fields**: Exposes background, foreground, accent, highlight, semantic, and lyrics colors.

use crate::theme::{AnsiColor, RgbColor, Theme};
use ratatui::style::Color;

pub(crate) const fn to_ratatui_color(color: RgbColor) -> Color {
    match color {
        RgbColor::Rgb(r, g, b) => Color::Rgb(r, g, b),
        RgbColor::Reset => Color::Reset,
        RgbColor::Ansi(ansi) => match ansi {
            AnsiColor::Black => Color::Black,
            AnsiColor::Red => Color::Red,
            AnsiColor::Green => Color::Green,
            AnsiColor::Yellow => Color::Yellow,
            AnsiColor::Blue => Color::Blue,
            AnsiColor::Magenta => Color::Magenta,
            AnsiColor::Cyan => Color::Cyan,
            AnsiColor::Gray => Color::Gray,
            AnsiColor::DarkGray => Color::DarkGray,
            AnsiColor::White => Color::White,
        },
    }
}

fn color_luminance(color: Color) -> f32 {
    let (r, g, b) = match color {
        Color::Rgb(r, g, b) => (r, g, b),
        Color::Black => (0x10, 0x10, 0x10),
        Color::Red | Color::LightRed => (0xe0, 0x55, 0x61),
        Color::Green | Color::LightGreen => (0x4a, 0xc9, 0x7c),
        Color::Yellow | Color::LightYellow => (0xf2, 0xc9, 0x4c),
        Color::Blue | Color::LightBlue => (0x5c, 0x9c, 0xf5),
        Color::Magenta | Color::LightMagenta => (0xc6, 0x78, 0xdd),
        Color::Cyan | Color::LightCyan => (0x56, 0xb6, 0xc2),
        Color::Gray => (0xa8, 0xb2, 0xc1),
        Color::DarkGray => (0x4b, 0x55, 0x63),
        Color::White => (0xf0, 0xf4, 0xfc),
        _ => (0x80, 0x80, 0x80),
    };
    let lin = |c: u8| {
        let v = c as f32 / 255.0;
        if v <= 0.04045 {
            v / 12.92
        } else {
            ((v + 0.055) / 1.055).powf(2.4)
        }
    };
    0.2126 * lin(r) + 0.7152 * lin(g) + 0.0722 * lin(b)
}

fn color_contrast(a: Color, b: Color) -> f32 {
    let la = color_luminance(a);
    let lb = color_luminance(b);
    (la.max(lb) + 0.05) / (la.min(lb) + 0.05)
}

/// Picks a crisp, readable foreground color for text rendered on top of `bg` (safe even when
/// `preferred_bg` is `Color::Reset` in transparent terminal mode).
pub(crate) fn contrast_fg_on(bg: Color, preferred_bg: Color) -> Color {
    if matches!(bg, Color::Reset) {
        return Color::Reset;
    }
    if !matches!(preferred_bg, Color::Reset) && color_contrast(preferred_bg, bg) >= 4.5 {
        return preferred_bg;
    }
    let dark = Color::Rgb(0x0b, 0x0e, 0x14);
    let light = Color::Rgb(0xf6, 0xf8, 0xfc);
    if color_contrast(dark, bg) >= color_contrast(light, bg) {
        dark
    } else {
        light
    }
}

#[derive(Debug, Clone)]
pub(crate) struct TuiTheme {
    pub name: String,
    pub bg: Color,
    pub surface: Color,
    pub fg: Color,
    pub muted: Color,
    pub accent: Color,
    pub border: Color,
    pub highlight_bg: Color,
    pub highlight_fg: Color,
    pub lyrics_active: Color,
    pub lyrics_inactive: Color,
    pub success: Color,
    pub warning: Color,
    pub error: Color,
}

impl TuiTheme {
    pub(crate) fn from_core(theme: &Theme) -> Self {
        Self {
            name: theme.name.clone(),
            bg: to_ratatui_color(theme.bg),
            surface: to_ratatui_color(theme.surface),
            fg: to_ratatui_color(theme.fg),
            muted: to_ratatui_color(theme.muted),
            accent: to_ratatui_color(theme.accent),
            border: to_ratatui_color(theme.border),
            highlight_bg: to_ratatui_color(theme.highlight_bg),
            highlight_fg: to_ratatui_color(theme.highlight_fg),
            lyrics_active: to_ratatui_color(theme.lyrics_active),
            lyrics_inactive: to_ratatui_color(theme.lyrics_inactive),
            success: to_ratatui_color(theme.success),
            warning: to_ratatui_color(theme.warning),
            error: to_ratatui_color(theme.error),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::contrast_fg_on;
    use ratatui::style::Color;

    #[test]
    fn contrast_fg_on_handles_transparent_reset_and_light_or_dark_accents() {
        // Bright cyan with transparent Color::Reset bg must use crisp dark ink, never Reset.
        assert_eq!(
            contrast_fg_on(Color::Rgb(0x6c, 0xe5, 0xff), Color::Reset),
            Color::Rgb(0x0b, 0x0e, 0x14)
        );
        // Dark theme bg with high contrast is preserved.
        let obsidian_bg = Color::Rgb(0x07, 0x0a, 0x11);
        assert_eq!(
            contrast_fg_on(Color::Rgb(0x6c, 0xe5, 0xff), obsidian_bg),
            obsidian_bg
        );
        // Deep dark accent gets crisp light ink.
        assert_eq!(
            contrast_fg_on(Color::Rgb(0x00, 0x68, 0x8c), Color::Reset),
            Color::Rgb(0xf6, 0xf8, 0xfc)
        );
    }
}
