//! Kitty Graphics Protocol Unicode Placeholder (`U=1`) renderer for tmux-safe static & animated artwork.
//!
//! 1. **Zero-Drift Placement**: Uploads images as Kitty virtual placements (`a=T,U=1,i=<id>,c=<w>,r=<h>`)
//!    and renders `U+10EEEE` + row/column combining diacritics directly into `ratatui::buffer::Buffer`
//!    cells with `Color::Indexed(id)` (`\x1b[38;5;<id>m`). Because `tmux` owns every text cell,
//!    artwork never drifts during lyrics redraws, pane splits, status bar updates, or modal overlays.
//! 2. **Zero-Bandwidth Animation Loops**: Each motion-cover frame uploads once into its own
//!    ID (`60..204`); subsequent frames swap only cell foreground indices in `ratatui` with zero
//!    stdout PNG/passthrough traffic.
//! 3. **Scoped Cleanup**: Deletes only Sonata's own ID namespace (`50` and `60..204`), never issuing
//!    global `a=d,d=A` across other tmux panes.

use base64::Engine as _;
use ratatui::buffer::Buffer;
use ratatui::layout::Rect;
use ratatui::style::Color;
use std::io::{self, Write};

/// Dedicated Kitty image ID for the static album cover (outside 0..15 ANSI range so tmux never
/// optimizes `38;5;50` down to a basic SGR color).
pub(crate) const KITTY_STATIC_IMAGE_ID: u8 = 50;
/// Explicit virtual placement ID pinned to every uploaded/resized image so shrinking never leaves
/// a stale larger placement active behind `U+10EEEE` placeholder cells.
pub(crate) const KITTY_PLACEMENT_ID: u8 = 1;
/// Base Kitty image ID for animated motion cover frames (`60..204`).
pub(crate) const KITTY_MOTION_BASE_ID: u8 = 60;
/// Maximum number of pre-uploaded motion frames (`60..204` stays well within 256-color indices `16..=231`).
pub(crate) const MAX_KITTY_MOTION_FRAMES: usize = 144;

const UNICODE_PLACEHOLDER: char = '\u{10EEEE}';

/// Official frozen 297-entry Kitty Graphics Protocol row/column diacritics table
/// (`rowcolumn-diacritics.txt`, combining class 230).
const DIACRITICS: [char; 297] = [
    '\u{0305}',
    '\u{030D}',
    '\u{030E}',
    '\u{0310}',
    '\u{0312}',
    '\u{033D}',
    '\u{033E}',
    '\u{033F}',
    '\u{0346}',
    '\u{034A}',
    '\u{034B}',
    '\u{034C}',
    '\u{0350}',
    '\u{0351}',
    '\u{0352}',
    '\u{0357}',
    '\u{035B}',
    '\u{0363}',
    '\u{0364}',
    '\u{0365}',
    '\u{0366}',
    '\u{0367}',
    '\u{0368}',
    '\u{0369}',
    '\u{036A}',
    '\u{036B}',
    '\u{036C}',
    '\u{036D}',
    '\u{036E}',
    '\u{036F}',
    '\u{0483}',
    '\u{0484}',
    '\u{0485}',
    '\u{0486}',
    '\u{0487}',
    '\u{0592}',
    '\u{0593}',
    '\u{0594}',
    '\u{0595}',
    '\u{0597}',
    '\u{0598}',
    '\u{0599}',
    '\u{059C}',
    '\u{059D}',
    '\u{059E}',
    '\u{059F}',
    '\u{05A0}',
    '\u{05A1}',
    '\u{05A8}',
    '\u{05A9}',
    '\u{05AB}',
    '\u{05AC}',
    '\u{05AF}',
    '\u{05C4}',
    '\u{0610}',
    '\u{0611}',
    '\u{0612}',
    '\u{0613}',
    '\u{0614}',
    '\u{0615}',
    '\u{0616}',
    '\u{0617}',
    '\u{0657}',
    '\u{0658}',
    '\u{0659}',
    '\u{065A}',
    '\u{065B}',
    '\u{065D}',
    '\u{065E}',
    '\u{06D6}',
    '\u{06D7}',
    '\u{06D8}',
    '\u{06D9}',
    '\u{06DA}',
    '\u{06DB}',
    '\u{06DC}',
    '\u{06DF}',
    '\u{06E0}',
    '\u{06E1}',
    '\u{06E2}',
    '\u{06E4}',
    '\u{06E7}',
    '\u{06E8}',
    '\u{06EB}',
    '\u{06EC}',
    '\u{0730}',
    '\u{0732}',
    '\u{0733}',
    '\u{0735}',
    '\u{0736}',
    '\u{073A}',
    '\u{073D}',
    '\u{073F}',
    '\u{0740}',
    '\u{0741}',
    '\u{0743}',
    '\u{0745}',
    '\u{0747}',
    '\u{0749}',
    '\u{074A}',
    '\u{07EB}',
    '\u{07EC}',
    '\u{07ED}',
    '\u{07EE}',
    '\u{07EF}',
    '\u{07F0}',
    '\u{07F1}',
    '\u{07F3}',
    '\u{0816}',
    '\u{0817}',
    '\u{0818}',
    '\u{0819}',
    '\u{081B}',
    '\u{081C}',
    '\u{081D}',
    '\u{081E}',
    '\u{081F}',
    '\u{0820}',
    '\u{0821}',
    '\u{0822}',
    '\u{0823}',
    '\u{0825}',
    '\u{0826}',
    '\u{0827}',
    '\u{0829}',
    '\u{082A}',
    '\u{082B}',
    '\u{082C}',
    '\u{082D}',
    '\u{0951}',
    '\u{0953}',
    '\u{0954}',
    '\u{0F82}',
    '\u{0F83}',
    '\u{0F86}',
    '\u{0F87}',
    '\u{135D}',
    '\u{135E}',
    '\u{135F}',
    '\u{17DD}',
    '\u{193A}',
    '\u{1A17}',
    '\u{1A75}',
    '\u{1A76}',
    '\u{1A77}',
    '\u{1A78}',
    '\u{1A79}',
    '\u{1A7A}',
    '\u{1A7B}',
    '\u{1A7C}',
    '\u{1B6B}',
    '\u{1B6D}',
    '\u{1B6E}',
    '\u{1B6F}',
    '\u{1B70}',
    '\u{1B71}',
    '\u{1B72}',
    '\u{1B73}',
    '\u{1CD0}',
    '\u{1CD1}',
    '\u{1CD2}',
    '\u{1CDA}',
    '\u{1CDB}',
    '\u{1CE0}',
    '\u{1DC0}',
    '\u{1DC1}',
    '\u{1DC3}',
    '\u{1DC4}',
    '\u{1DC5}',
    '\u{1DC6}',
    '\u{1DC7}',
    '\u{1DC8}',
    '\u{1DC9}',
    '\u{1DCB}',
    '\u{1DCC}',
    '\u{1DD1}',
    '\u{1DD2}',
    '\u{1DD3}',
    '\u{1DD4}',
    '\u{1DD5}',
    '\u{1DD6}',
    '\u{1DD7}',
    '\u{1DD8}',
    '\u{1DD9}',
    '\u{1DDA}',
    '\u{1DDB}',
    '\u{1DDC}',
    '\u{1DDD}',
    '\u{1DDE}',
    '\u{1DDF}',
    '\u{1DE0}',
    '\u{1DE1}',
    '\u{1DE2}',
    '\u{1DE3}',
    '\u{1DE4}',
    '\u{1DE5}',
    '\u{1DE6}',
    '\u{1DFE}',
    '\u{20D0}',
    '\u{20D1}',
    '\u{20D4}',
    '\u{20D5}',
    '\u{20D6}',
    '\u{20D7}',
    '\u{20DB}',
    '\u{20DC}',
    '\u{20E1}',
    '\u{20E7}',
    '\u{20E9}',
    '\u{20F0}',
    '\u{2CEF}',
    '\u{2CF0}',
    '\u{2CF1}',
    '\u{2DE0}',
    '\u{2DE1}',
    '\u{2DE2}',
    '\u{2DE3}',
    '\u{2DE4}',
    '\u{2DE5}',
    '\u{2DE6}',
    '\u{2DE7}',
    '\u{2DE8}',
    '\u{2DE9}',
    '\u{2DEA}',
    '\u{2DEB}',
    '\u{2DEC}',
    '\u{2DED}',
    '\u{2DEE}',
    '\u{2DEF}',
    '\u{2DF0}',
    '\u{2DF1}',
    '\u{2DF2}',
    '\u{2DF3}',
    '\u{2DF4}',
    '\u{2DF5}',
    '\u{2DF6}',
    '\u{2DF7}',
    '\u{2DF8}',
    '\u{2DF9}',
    '\u{2DFA}',
    '\u{2DFB}',
    '\u{2DFC}',
    '\u{2DFD}',
    '\u{2DFE}',
    '\u{2DFF}',
    '\u{A66F}',
    '\u{A67C}',
    '\u{A67D}',
    '\u{A6F0}',
    '\u{A6F1}',
    '\u{A8E0}',
    '\u{A8E1}',
    '\u{A8E2}',
    '\u{A8E3}',
    '\u{A8E4}',
    '\u{A8E5}',
    '\u{A8E6}',
    '\u{A8E7}',
    '\u{A8E8}',
    '\u{A8E9}',
    '\u{A8EA}',
    '\u{A8EB}',
    '\u{A8EC}',
    '\u{A8ED}',
    '\u{A8EE}',
    '\u{A8EF}',
    '\u{A8F0}',
    '\u{A8F1}',
    '\u{AAB0}',
    '\u{AAB2}',
    '\u{AAB3}',
    '\u{AAB7}',
    '\u{AAB8}',
    '\u{AABE}',
    '\u{AABF}',
    '\u{AAC1}',
    '\u{FE20}',
    '\u{FE21}',
    '\u{FE22}',
    '\u{FE23}',
    '\u{FE24}',
    '\u{FE25}',
    '\u{FE26}',
    '\u{10A0F}',
    '\u{10A38}',
    '\u{1D185}',
    '\u{1D186}',
    '\u{1D187}',
    '\u{1D188}',
    '\u{1D189}',
    '\u{1D1AA}',
    '\u{1D1AB}',
    '\u{1D1AC}',
    '\u{1D1AD}',
    '\u{1D242}',
    '\u{1D243}',
    '\u{1D244}',
];

#[inline]
pub(crate) fn diacritic(idx: u16) -> char {
    DIACRITICS
        .get(usize::from(idx))
        .copied()
        .unwrap_or(DIACRITICS[0])
}

/// Returns a self-contained Unicode placeholder grapheme for `(row, col)` so partial cell diffs
/// inside `ratatui` or `tmux` always preserve exact tile coordinates.
#[cfg(test)]
pub(crate) fn placeholder_symbol(row: u16, col: u16) -> String {
    let mut s = String::with_capacity(12);
    s.push(UNICODE_PLACEHOLDER);
    s.push(diacritic(row));
    s.push(diacritic(col));
    s
}

/// Renders Kitty Unicode placeholder cells for `image_id` into `buf` over `rect`.
pub(crate) fn render_unicode_placeholders(buf: &mut Buffer, rect: Rect, image_id: u8, bg: Color) {
    let max_rows = rect.height.min(DIACRITICS.len() as u16);
    let max_cols = rect.width.min(DIACRITICS.len() as u16);
    let fg = Color::Indexed(image_id);
    let mut sym = String::with_capacity(12);
    for row in 0..max_rows {
        let row_d = diacritic(row);
        let y = rect.y + row;
        for col in 0..max_cols {
            if let Some(cell) = buf.cell_mut((rect.x + col, y)) {
                sym.clear();
                sym.push(UNICODE_PLACEHOLDER);
                sym.push(row_d);
                sym.push(diacritic(col));
                cell.set_symbol(&sym);
                cell.set_fg(fg);
                cell.set_bg(bg);
            }
        }
    }
}

/// Uploads `png_bytes` as a Kitty virtual placement (`U=1`) under `image_id` without moving the cursor.
pub(crate) fn write_upload_virtual_png(
    out: &mut impl Write,
    image_id: u8,
    png_bytes: &[u8],
    rect: Rect,
) -> io::Result<()> {
    let b64 = base64::engine::general_purpose::STANDARD.encode(png_bytes);
    write_upload_virtual_b64(out, image_id, b64.as_bytes(), rect)
}

/// Uploads pre-encoded base64 PNG bytes as a Kitty virtual placement (`U=1`) under `image_id`.
///
/// Replaces `image_id` atomically (`a=T,i=<id>`) without a preceding `a=d` delete so terminals and
/// `tmux` never flash a blank/gray frame between frames.
pub(crate) fn write_upload_virtual_b64(
    out: &mut impl Write,
    image_id: u8,
    b64_bytes: &[u8],
    rect: Rect,
) -> io::Result<()> {
    if b64_bytes.is_empty() || rect.width == 0 || rect.height == 0 {
        return Ok(());
    }

    let total_chunks = b64_bytes.len().div_ceil(4096);
    let mut apc_buf = Vec::with_capacity(4224);
    for (c_idx, chunk) in b64_bytes.chunks(4096).enumerate() {
        let more = usize::from(c_idx + 1 < total_chunks);
        apc_buf.clear();
        if c_idx == 0 {
            let _ = write!(
                apc_buf,
                "\x1b_Ga=T,f=100,U=1,i={image_id},p={KITTY_PLACEMENT_ID},c={},r={},q=2,m={more};",
                rect.width, rect.height
            );
        } else {
            let _ = write!(apc_buf, "\x1b_Gm={more};");
        }
        apc_buf.extend_from_slice(chunk);
        apc_buf.extend_from_slice(b"\x1b\\");
        crate::write_kitty_apc(out, &apc_buf)?;
    }
    Ok(())
}

/// Updates the `(c, r)` dimensions of an already-uploaded Kitty virtual placement without re-uploading PNG data.
pub(crate) fn write_update_virtual_placement(
    out: &mut impl Write,
    image_id: u8,
    rect: Rect,
) -> io::Result<()> {
    if rect.width == 0 || rect.height == 0 {
        return Ok(());
    }
    let del = format!("\x1b_Ga=d,d=i,i={image_id},p={KITTY_PLACEMENT_ID},q=2\x1b\\");
    crate::write_kitty_apc(out, del.as_bytes())?;
    let place = format!(
        "\x1b_Ga=p,U=1,i={image_id},p={KITTY_PLACEMENT_ID},c={},r={},q=2\x1b\\",
        rect.width, rect.height
    );
    crate::write_kitty_apc(out, place.as_bytes())
}

/// Deletes only Sonata's own Kitty image IDs (`50` and `60..60+motion_count`), freeing terminal
/// image data (`d=I`) while preserving images rendered in other tmux panes.
pub(crate) fn write_delete_sonata_images(
    out: &mut impl Write,
    motion_count: usize,
) -> io::Result<()> {
    let static_del = format!("\x1b_Ga=d,d=I,i={KITTY_STATIC_IMAGE_ID},q=2\x1b\\");
    crate::write_kitty_apc(out, static_del.as_bytes())?;
    let count = motion_count.min(MAX_KITTY_MOTION_FRAMES);
    for idx in 0..count {
        let id = KITTY_MOTION_BASE_ID + (idx as u8);
        let seq = format!("\x1b_Ga=d,d=I,i={id},q=2\x1b\\");
        crate::write_kitty_apc(out, seq.as_bytes())?;
    }
    Ok(())
}

/// Queries accurate cell pixel dimensions `(font_width, font_height)` from `TIOCGWINSZ` on Unix
/// so artwork aspect ratio stays square inside tmux even when stdio capability probing falls back.
#[cfg(unix)]
pub(crate) fn query_tty_font_size() -> Option<(u16, u16)> {
    let mut ws = libc::winsize {
        ws_row: 0,
        ws_col: 0,
        ws_xpixel: 0,
        ws_ypixel: 0,
    };
    // SAFETY: `ws` is a valid stack `winsize` struct passed to `TIOCGWINSZ` on STDOUT.
    let rc = unsafe { libc::ioctl(libc::STDOUT_FILENO, libc::TIOCGWINSZ, &mut ws) };
    if rc == 0 && ws.ws_col > 0 && ws.ws_row > 0 && ws.ws_xpixel > 0 && ws.ws_ypixel > 0 {
        let fw = (ws.ws_xpixel / ws.ws_col).clamp(4, 64);
        let fh = (ws.ws_ypixel / ws.ws_row).clamp(6, 128);
        return Some((fw, fh));
    }
    None
}

#[cfg(not(unix))]
pub(crate) fn query_tty_font_size() -> Option<(u16, u16)> {
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn placeholder_diacritics_match_kitty_spec_prefix_and_render_indexed_cells() {
        assert_eq!(diacritic(0), '\u{0305}');
        assert_eq!(diacritic(1), '\u{030D}');
        assert_eq!(diacritic(2), '\u{030E}');
        assert_eq!(placeholder_symbol(0, 1), "\u{10EEEE}\u{0305}\u{030D}");

        let area = Rect::new(2, 3, 4, 2);
        let mut buf = Buffer::empty(Rect::new(0, 0, 10, 8));
        render_unicode_placeholders(&mut buf, area, KITTY_STATIC_IMAGE_ID, Color::Black);

        let c00 = buf.cell((2, 3)).expect("cell 0,0");
        assert_eq!(c00.symbol(), "\u{10EEEE}\u{0305}\u{0305}");
        assert_eq!(c00.fg, Color::Indexed(KITTY_STATIC_IMAGE_ID));

        let c31 = buf.cell((5, 4)).expect("cell 3,1");
        assert_eq!(c31.symbol(), "\u{10EEEE}\u{030D}\u{0310}");
        assert_eq!(c31.fg, Color::Indexed(KITTY_STATIC_IMAGE_ID));
    }

    #[test]
    fn delete_sonata_images_never_emits_global_delete_all() {
        let mut out = Vec::new();
        write_delete_sonata_images(&mut out, 3).expect("delete");
        let text = String::from_utf8_lossy(&out);
        assert!(
            !text.contains("d=A"),
            "must not wipe images in other tmux panes"
        );
        assert!(text.contains("i=50"));
        assert!(text.contains("d=I"));
        assert!(text.contains("i=60"));
        assert!(text.contains("i=62"));
    }

    #[test]
    fn upload_virtual_b64_sets_u1_and_omits_cursor_or_negative_z() {
        let mut out = Vec::new();
        write_upload_virtual_b64(&mut out, 60, b"AAAA", Rect::new(1, 1, 12, 6)).expect("upload");
        let text = String::from_utf8_lossy(&out);
        assert!(text.contains("a=T,f=100,U=1,i=60,p=1,c=12,r=6,q=2,m=0;AAAA"));
        assert!(!text.contains("z=-1"));
        assert!(!text.contains("\x1b[s"));
        assert!(!text.contains("\x1b[u"));
    }

    #[test]
    fn update_virtual_placement_replaces_pinned_placement_without_freeing_image() {
        let mut out = Vec::new();
        write_update_virtual_placement(&mut out, KITTY_STATIC_IMAGE_ID, Rect::new(2, 2, 14, 7))
            .expect("update placement");
        let text = String::from_utf8_lossy(&out);
        let del_idx = text
            .find("a=d,d=i,i=50,p=1,q=2")
            .expect("delete old placement p=1 without freeing image data");
        let place_idx = text
            .find("a=p,U=1,i=50,p=1,c=14,r=7,q=2")
            .expect("re-place pinned placement p=1 at new dimensions");
        assert!(del_idx < place_idx);
        assert!(!text.contains("d=I"));
    }

    #[test]
    fn kitty_motion_frame_ids_fit_in_safe_256_color_palette() {
        assert!(
            usize::from(KITTY_MOTION_BASE_ID) + MAX_KITTY_MOTION_FRAMES <= 232,
            "motion image IDs must remain inside 256-color cube indices 16..=231"
        );
        let mut out = Vec::new();
        write_delete_sonata_images(&mut out, MAX_KITTY_MOTION_FRAMES).expect("delete");
        let text = String::from_utf8_lossy(&out);
        assert!(text.contains(&format!("i={KITTY_STATIC_IMAGE_ID}")));
        assert!(text.contains(&format!("i={KITTY_MOTION_BASE_ID}")));
        let last_id = usize::from(KITTY_MOTION_BASE_ID) + MAX_KITTY_MOTION_FRAMES - 1;
        assert!(text.contains(&format!("i={last_id}")));
    }
}
