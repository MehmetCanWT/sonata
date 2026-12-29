//! Centralized Nerd Font v3 Material Design icon glyphs and display-width text helpers for `sonata` (TUI).
//!
//! All icons use verified 1-cell Nerd Font v3 Material Design (`nf-md-*`) codepoints or clean
//! narrow structural box elements so symbols stay crisp, uniform, and centered.

use ratatui::text::Span;
use std::borrow::Cow;

// Brand & structural markers
pub(crate) const BRAND_BAR: &str = "\u{F0386}"; // 󰎆 nf-md-music
pub(crate) const ACTIVE_BAR: &str = "▎ ";
pub(crate) const CURSOR: &str = "▏";
pub(crate) const DOT_SEP: &str = " · ";
pub(crate) const BULLET: &str = "•";
pub(crate) const BULLET_HOLLOW: &str = "◦";
pub(crate) const CHEVRON_L: &str = "\u{F0141}"; // 󰅁 nf-md-chevron_left
pub(crate) const CHEVRON_R: &str = "\u{F0142}"; // 󰅂 nf-md-chevron_right
pub(crate) const CLOSE: &str = "\u{F0156}"; // 󰅖 nf-md-close
pub(crate) const MINI_EXPAND: &str = "\u{F0293}"; // 󰊓 nf-md-fullscreen

// Playback transport
pub(crate) const PREV: &str = "\u{F04AE}"; // 󰒮 nf-md-skip_previous
pub(crate) const PREV_SHORT: &str = "\u{F04AE}"; // 󰒮 nf-md-skip_previous
pub(crate) const PLAY: &str = "\u{F040A}"; // 󰐊 nf-md-play
pub(crate) const PAUSE: &str = "\u{F03E4}"; // 󰏤 nf-md-pause
pub(crate) const LOADING: &str = "\u{F0772}"; // 󰝲 nf-md-loading
pub(crate) const NEXT: &str = "\u{F04AD}"; // 󰒭 nf-md-skip_next
pub(crate) const NEXT_SHORT: &str = "\u{F04AD}"; // 󰒭 nf-md-skip_next
pub(crate) const PLAYING_ROW: &str = "\u{F040A}"; // 󰐊 nf-md-play

// Sidebar 1-cell uniform prefixes
pub(crate) const SEARCH: &str = "\u{F0349}"; // 󰍉 nf-md-magnify
pub(crate) const QUEUE: &str = "\u{F0CB8}"; // 󰲸 nf-md-playlist_music
pub(crate) const DOWNLOADS: &str = "\u{F01DA}"; // 󰇚 nf-md-download
pub(crate) const STATS: &str = "\u{F012A}"; // 󰄪 nf-md-chart_bar
pub(crate) const LOCAL_SONGS: &str = "\u{F0388}"; // 󰎈 nf-md-music_note
pub(crate) const LOCAL_ALBUM: &str = "\u{F0025}"; // 󰀥 nf-md-album
pub(crate) const LOCAL_FOLDER: &str = "\u{F024B}"; // 󰉋 nf-md-folder
pub(crate) const PERSONAL_PL: &str = "\u{F0411}"; // 󰐑 nf-md-playlist_plus
pub(crate) const SERVER_ALIVE: &str = "\u{F048B}"; // 󰒋 nf-md-server
pub(crate) const SERVER_DEAD: &str = "\u{F048F}"; // 󰒏 nf-md-server_off
pub(crate) const SERVER_UNKNOWN: &str = "\u{F048D}"; // 󰒍 nf-md-server_network
pub(crate) const PLAYLIST: &str = "\u{F0410}"; // 󰐐 nf-md-playlist_play

// Track & status glyphs
pub(crate) const LIKED: &str = "\u{F02D1}"; // 󰋑 nf-md-heart
pub(crate) const UNLIKED: &str = "\u{F02D5}"; // 󰋕 nf-md-heart_outline
pub(crate) const DOWNLOADING: &str = "\u{F01DA}"; // 󰇚 nf-md-download
pub(crate) const DOWNLOADED: &str = "\u{F012C}"; // 󰄬 nf-md-check
pub(crate) const WARN: &str = "\u{F0026}"; // 󰀦 nf-md-alert
pub(crate) const INFO: &str = "\u{F02FC}"; // 󰋼 nf-md-information
pub(crate) const SLEEP: &str = "\u{F04B2}"; // 󰒲 nf-md-sleep
pub(crate) const NOTE: &str = "\u{F0388}"; // 󰎈 nf-md-music_note

// Transport & utility icons
pub(crate) const SHUFFLE: &str = "\u{F049F}"; // 󰒟 nf-md-shuffle
pub(crate) const REPEAT: &str = "\u{F0456}"; // 󰑖 nf-md-repeat
pub(crate) const REPEAT_ONE: &str = "\u{F0458}"; // 󰑘 nf-md-repeat_once
pub(crate) const VOLUME: &str = "\u{F057E}"; // 󰕾 nf-md-volume_high
pub(crate) const VOLUME_MUTE: &str = "\u{F0581}"; // 󰖁 nf-md-volume_off
pub(crate) const EQ: &str = "\u{F062E}"; // 󰘮 nf-md-tune
pub(crate) const SETTINGS: &str = "\u{F0493}"; // 󰒓 nf-md-cog
pub(crate) const HELP: &str = "\u{F02D7}"; // 󰋗 nf-md-help_circle_outline

/// Pads `glyph` symmetrically with spaces so it sits centered inside a `width`-cell slot.
pub(crate) fn center_in_cells(glyph: &str, width: usize) -> String {
    let w = display_width(glyph);
    let left = width.saturating_sub(w) / 2;
    let right = width.saturating_sub(w + left);
    let mut out = String::with_capacity(left + glyph.len() + right);
    for _ in 0..left {
        out.push(' ');
    }
    out.push_str(glyph);
    for _ in 0..right {
        out.push(' ');
    }
    out
}

/// Returns the terminal cell display width of `text` using Ratatui's unicode-width engine,
/// with a zero-overhead fast path for printable ASCII.
#[inline]
pub(crate) fn display_width(text: &str) -> usize {
    if text.bytes().all(|b| (0x20..=0x7e).contains(&b)) {
        return text.len();
    }
    Span::raw(text).width()
}

/// Truncates `text` to fit within `max_width` terminal cells, borrowing when no clipping is needed.
pub(crate) fn truncate_display_cow<'a>(text: &'a str, max_width: usize) -> Cow<'a, str> {
    if max_width == 0 {
        return Cow::Borrowed("");
    }
    if display_width(text) <= max_width {
        return Cow::Borrowed(text);
    }
    if max_width == 1 {
        return Cow::Borrowed("…");
    }
    let budget = max_width - 1;
    let mut out = String::with_capacity(budget.saturating_add(4));
    let mut used = 0usize;
    let mut buf = [0u8; 4];
    for ch in text.chars() {
        let s = ch.encode_utf8(&mut buf);
        let cw = display_width(s);
        if used + cw > budget {
            break;
        }
        out.push(ch);
        used += cw;
    }
    out.push('…');
    Cow::Owned(out)
}

/// Truncates `text` to fit within `max_width` terminal cells, appending `"…"` when clipped.
pub(crate) fn truncate_display(text: &str, max_width: usize) -> String {
    truncate_display_cow(text, max_width).into_owned()
}

/// Keeps the rightmost characters of `text` fitting within `max_width` terminal cells,
/// prepending `"‹"` when truncated on the left so text-input cursors remain visible.
pub(crate) fn tail_display(text: &str, max_width: usize) -> String {
    if max_width == 0 {
        return String::new();
    }
    if display_width(text) <= max_width {
        return text.to_string();
    }
    if max_width == 1 {
        return CHEVRON_L.to_string();
    }
    let budget = max_width - 1;
    let mut picked: Vec<char> = Vec::new();
    let mut used = 0usize;
    let mut buf = [0u8; 4];
    for ch in text.chars().rev() {
        let s = ch.encode_utf8(&mut buf);
        let cw = display_width(s);
        if used + cw > budget {
            break;
        }
        picked.push(ch);
        used += cw;
    }
    let mut out = String::with_capacity(picked.len() * 4 + 4);
    out.push_str(CHEVRON_L);
    for ch in picked.into_iter().rev() {
        out.push(ch);
    }
    out
}

/// Strips leading/trailing decorative `✦` glyphs and surrounding spaces from localized titles.
pub(crate) fn strip_decorative_prefix(title: &str) -> String {
    title.trim().trim_matches('✦').trim().to_string()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn single_glyph_icons_are_one_cell_and_not_emoji() {
        let banned = "◈⊞◫◌►║♥♡⇄↻∞⏲≡◔♪◉▤★▶◀◆◎❖⌕⚠ℹ";
        let single_cell = [
            BRAND_BAR,
            CHEVRON_L,
            CHEVRON_R,
            CLOSE,
            MINI_EXPAND,
            PREV,
            PREV_SHORT,
            PLAY,
            PAUSE,
            LOADING,
            NEXT,
            NEXT_SHORT,
            PLAYING_ROW,
            SEARCH,
            QUEUE,
            DOWNLOADS,
            STATS,
            LOCAL_SONGS,
            LOCAL_ALBUM,
            LOCAL_FOLDER,
            PERSONAL_PL,
            SERVER_ALIVE,
            SERVER_DEAD,
            SERVER_UNKNOWN,
            PLAYLIST,
            LIKED,
            UNLIKED,
            DOWNLOADING,
            DOWNLOADED,
            WARN,
            INFO,
            SLEEP,
            NOTE,
            SHUFFLE,
            REPEAT,
            REPEAT_ONE,
            VOLUME,
            VOLUME_MUTE,
            EQ,
            SETTINGS,
            HELP,
        ];
        for icon in single_cell {
            assert_eq!(
                display_width(icon),
                1,
                "icon {icon:?} should occupy exactly 1 terminal cell"
            );
            for ch in icon.chars() {
                assert!(
                    !banned.contains(ch),
                    "icon {icon:?} contains banned glyph U+{:04X}",
                    ch as u32
                );
            }
        }

        assert_eq!(center_in_cells(PLAY, 3), format!(" {PLAY} "));
        assert_eq!(display_width(&center_in_cells(PLAY, 3)), 3);
        assert_eq!(center_in_cells(PAUSE, 5), format!("  {PAUSE}  "));
        assert_eq!(display_width(&center_in_cells(PAUSE, 5)), 5);
    }

    #[test]
    fn truncate_and_tail_display_respect_ascii_multibyte_and_cjk_widths() {
        assert_eq!(truncate_display("hello", 0), "");
        assert_eq!(truncate_display("hello", 1), "…");
        assert_eq!(truncate_display("hello", 5), "hello");
        assert_eq!(truncate_display("hello world", 8), "hello w…");

        let tr = "İstanbul şarkı listesi";
        let tr_cut = truncate_display(tr, 10);
        assert!(display_width(&tr_cut) <= 10);
        assert!(tr_cut.ends_with('…'));

        let cjk = "こんにちは世界";
        let cjk_cut = truncate_display(cjk, 7);
        assert!(display_width(&cjk_cut) <= 7);
        assert_eq!(cjk_cut, "こんに…");

        assert_eq!(tail_display("abc", 5), "abc");
        let tail_ascii = tail_display("abcdefghij", 5);
        assert_eq!(tail_ascii, format!("{CHEVRON_L}ghij"));
        assert!(display_width(&tail_ascii) <= 5);

        let tail_cjk = tail_display("こんにちは世界", 6);
        assert!(display_width(&tail_cjk) <= 6);
        assert!(tail_cjk.starts_with(CHEVRON_L));

        assert_eq!(
            strip_decorative_prefix(" ✦ Sonata Settings "),
            "Sonata Settings"
        );
        assert_eq!(
            strip_decorative_prefix(" ✦ Hareketli Kapak "),
            "Hareketli Kapak"
        );
    }
}
