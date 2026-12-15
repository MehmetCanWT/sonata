//! Linux artwork decoding, ambient tint extraction, and runtime `now_playing.json` output.
//!
//! 1. **Now Playing Telemetry**: Writes atomic `$XDG_RUNTIME_DIR/sonata/now_playing.json` updates
//!    for Waybar and external status widgets.
//! 2. **Artwork Decoding & Trimming**: Fetches, letterbox-trims, scales, and caches PNG album
//!    artwork on disk while pruning against the configured cache byte budget.
//! 3. **Ambient Tint**: Extracts a vibrant midtone RGB accent color from decoded album covers.
//! 4. **Motion Covers** (`motion`): Downloads and pipes animated album artwork via `ffmpeg`.

pub mod motion;

use crate::config::AppConfig;
use image::DynamicImage;
use reqwest::Client;
use serde::{Deserialize, Serialize};
use sonata_core::auth::{ensure_private_dir, write_private_file_atomic};
use sonata_core::cache::prune_media_cache_in;
use sonata_core::paths::CorePaths;
use std::ops::{Deref, DerefMut};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};

pub use sonata_core::media::{
    art_cache_path_in, build_now_playing_json, extract_apple_motion_video_url, format_mm_ss,
    motion_cache_key_hex, resolve_track_cover, select_fast_hls_variant_url, upscale_artwork_url,
    ExportedLyricLine, ExportedLyricWord, LyricsExport, NowPlayingArtwork, NowPlayingInput,
    NowPlayingLyricLine, NowPlayingLyricPreview, NowPlayingLyricWord, NowPlayingLyrics,
    NowPlayingPlayback, NOW_PLAYING_SCHEMA_VERSION,
};

/// Optional audio output and DSP telemetry exported under the `"audio"` key of `now_playing.json` v2.
#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq, Eq)]
pub struct NowPlayingAudioTelemetry {
    pub audio_device: String,
    pub current_ao: Option<String>,
    pub audio_exclusive: bool,
    pub bit_transparent_dsp: bool,
    pub input_sample_rate_hz: Option<u32>,
    pub output_sample_rate_hz: Option<u32>,
    pub input_bit_depth: Option<u8>,
    pub output_bit_depth: Option<u8>,
    pub resampled: bool,
}

/// Extended `now_playing.json` v2 export combining portable core metadata with optional Linux audio pipeline telemetry.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct NowPlayingExport {
    #[serde(flatten)]
    pub core: sonata_core::media::NowPlayingExport,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub audio: Option<NowPlayingAudioTelemetry>,
}

impl Deref for NowPlayingExport {
    type Target = sonata_core::media::NowPlayingExport;

    fn deref(&self) -> &Self::Target {
        &self.core
    }
}

impl DerefMut for NowPlayingExport {
    fn deref_mut(&mut self) -> &mut Self::Target {
        &mut self.core
    }
}

impl NowPlayingExport {
    /// Builds a `now_playing.json` v2 payload from core playback metadata without audio telemetry.
    pub fn build(input: NowPlayingInput<'_>) -> Self {
        Self {
            core: sonata_core::media::NowPlayingExport::build(input),
            audio: None,
        }
    }

    /// Attaches optional audio device and signal-path telemetry to this `now_playing.json` v2 export.
    pub fn with_audio(mut self, audio: Option<NowPlayingAudioTelemetry>) -> Self {
        self.audio = audio;
        self
    }
}

const MAX_ARTWORK_BYTES: usize = 16 * 1024 * 1024;

fn resolve_runtime_export_dir(
    dirs_runtime_dir: Option<PathBuf>,
    xdg_runtime_dir: Option<&std::ffi::OsStr>,
    cache_dir: PathBuf,
) -> PathBuf {
    if let Some(dir) = dirs_runtime_dir {
        return dir.join("sonata");
    }
    if let Some(xdg) = xdg_runtime_dir.filter(|v| !v.is_empty()) {
        let path = PathBuf::from(xdg);
        if path.is_absolute() {
            return path.join("sonata");
        }
    }
    // `AppConfig::cache_dir()` already ends with `"sonata"`, so do not nest a second `"sonata"`.
    cache_dir
}

fn runtime_export_dir() -> PathBuf {
    let xdg = std::env::var_os("XDG_RUNTIME_DIR");
    resolve_runtime_export_dir(dirs::runtime_dir(), xdg.as_deref(), AppConfig::cache_dir())
}

pub fn now_playing_path() -> PathBuf {
    runtime_export_dir().join("now_playing.json")
}

pub fn lyrics_export_path() -> PathBuf {
    runtime_export_dir().join("lyrics.json")
}

pub fn path_to_file_url(path: &Path) -> Option<String> {
    let abs = if path.is_absolute() {
        path.to_path_buf()
    } else {
        std::env::current_dir().ok()?.join(path)
    };
    reqwest::Url::from_file_path(abs).ok().map(String::from)
}

static NOW_PLAYING_SEQ: AtomicU64 = AtomicU64::new(0);
static LYRICS_EXPORT_SEQ: AtomicU64 = AtomicU64::new(0);
static EPHEMERAL_FILE_SEQ: AtomicU64 = AtomicU64::new(0);
static EXPORT_WRITE_LOCK: std::sync::OnceLock<std::sync::Mutex<()>> = std::sync::OnceLock::new();

fn export_write_lock() -> std::sync::MutexGuard<'static, ()> {
    EXPORT_WRITE_LOCK
        .get_or_init(|| std::sync::Mutex::new(()))
        .lock()
        .unwrap_or_else(|p| p.into_inner())
}

/// Atomically writes ephemeral live telemetry (`now_playing.json`, `lyrics.json`) with private
/// `0600` permissions on Unix and without per-tick `fsync` overhead on Windows/macOS disks.
fn write_ephemeral_file_atomic(path: &Path, content: &[u8]) -> std::io::Result<()> {
    use std::fs::{self, OpenOptions};
    use std::io::Write as _;
    #[cfg(unix)]
    use std::os::unix::fs::{OpenOptionsExt as _, PermissionsExt as _};

    if let Some(parent) = path.parent().filter(|p| !p.as_os_str().is_empty()) {
        ensure_private_dir(parent)?;
    }
    let file_name = path
        .file_name()
        .and_then(|n| n.to_str())
        .unwrap_or("export");
    let seq = EPHEMERAL_FILE_SEQ.fetch_add(1, Ordering::Relaxed);
    let tmp_path = path.with_file_name(format!(".{file_name}.{}.{seq}.tmp", std::process::id()));

    let write_res = (|| -> std::io::Result<()> {
        let mut opts = OpenOptions::new();
        opts.write(true).create_new(true);
        #[cfg(unix)]
        opts.mode(0o600);
        let mut file = opts.open(&tmp_path)?;
        #[cfg(unix)]
        {
            fs::set_permissions(&tmp_path, fs::Permissions::from_mode(0o600))?;
        }
        file.write_all(content)?;
        drop(file);
        #[cfg(windows)]
        {
            // Retry briefly if an external bar/widget temporarily holds a read handle on Windows.
            let mut last_err = None;
            for attempt in 0..3 {
                match fs::rename(&tmp_path, path) {
                    Ok(()) => {
                        last_err = None;
                        break;
                    }
                    Err(err) if attempt < 2 => {
                        last_err = Some(err);
                        std::thread::sleep(std::time::Duration::from_millis(8));
                    }
                    Err(err) => {
                        last_err = Some(err);
                    }
                }
            }
            if let Some(err) = last_err {
                return Err(err);
            }
        }
        #[cfg(not(windows))]
        fs::rename(&tmp_path, path)?;
        Ok(())
    })();

    if write_res.is_err() {
        let _ = fs::remove_file(&tmp_path);
    }
    write_res
}

fn write_atomic_pretty_json_ordered<T: serde::Serialize>(
    path: PathBuf,
    payload: &T,
    seq_counter: Option<(&AtomicU64, u64)>,
) {
    let _guard = export_write_lock();
    if crate::config::is_process_shutting_down() {
        return;
    }
    if let Some((counter, seq)) = seq_counter {
        if seq < counter.load(Ordering::Acquire) {
            return;
        }
    }
    let Ok(bytes) = serde_json::to_vec_pretty(payload) else {
        return;
    };
    let _ = write_ephemeral_file_atomic(&path, &bytes);
}

pub fn write_now_playing(payload: &NowPlayingExport) {
    if crate::config::is_process_shutting_down() {
        return;
    }
    let seq = NOW_PLAYING_SEQ
        .fetch_add(1, Ordering::AcqRel)
        .saturating_add(1);
    write_atomic_pretty_json_ordered(now_playing_path(), payload, Some((&NOW_PLAYING_SEQ, seq)));
}

pub fn write_now_playing_bg(payload: NowPlayingExport) {
    if crate::config::is_process_shutting_down() {
        return;
    }
    let seq = NOW_PLAYING_SEQ
        .fetch_add(1, Ordering::AcqRel)
        .saturating_add(1);
    if let Ok(handle) = tokio::runtime::Handle::try_current() {
        handle.spawn_blocking(move || {
            write_atomic_pretty_json_ordered(
                now_playing_path(),
                &payload,
                Some((&NOW_PLAYING_SEQ, seq)),
            )
        });
    } else {
        write_atomic_pretty_json_ordered(
            now_playing_path(),
            &payload,
            Some((&NOW_PLAYING_SEQ, seq)),
        );
    }
}

pub fn write_lyrics_export(payload: &LyricsExport) {
    if crate::config::is_process_shutting_down() {
        return;
    }
    let seq = LYRICS_EXPORT_SEQ
        .fetch_add(1, Ordering::AcqRel)
        .saturating_add(1);
    write_atomic_pretty_json_ordered(
        lyrics_export_path(),
        payload,
        Some((&LYRICS_EXPORT_SEQ, seq)),
    );
}

pub fn write_lyrics_export_bg(payload: LyricsExport) {
    if crate::config::is_process_shutting_down() {
        return;
    }
    let seq = LYRICS_EXPORT_SEQ
        .fetch_add(1, Ordering::AcqRel)
        .saturating_add(1);
    if let Ok(handle) = tokio::runtime::Handle::try_current() {
        handle.spawn_blocking(move || {
            write_atomic_pretty_json_ordered(
                lyrics_export_path(),
                &payload,
                Some((&LYRICS_EXPORT_SEQ, seq)),
            )
        });
    } else {
        write_atomic_pretty_json_ordered(
            lyrics_export_path(),
            &payload,
            Some((&LYRICS_EXPORT_SEQ, seq)),
        );
    }
}

pub fn clear_now_playing() {
    let _guard = export_write_lock();
    let _ = NOW_PLAYING_SEQ.fetch_add(1, Ordering::AcqRel);
    let _ = LYRICS_EXPORT_SEQ.fetch_add(1, Ordering::AcqRel);
    let _ = std::fs::remove_file(now_playing_path());
    let _ = std::fs::remove_file(lyrics_export_path());
}

/// Decodes PNG bytes into network-byte-order ARGB32 pixels suitable for Linux StatusNotifierItem (`ksni::Icon`).
pub fn decode_png_to_argb32(png_bytes: &[u8]) -> Option<(i32, i32, Vec<u8>)> {
    let img = image::load_from_memory(png_bytes).ok()?.to_rgba8();
    let width = i32::try_from(img.width()).ok()?;
    let height = i32::try_from(img.height()).ok()?;
    let mut argb = Vec::with_capacity(img.as_raw().len());
    for px in img.as_raw().as_chunks::<4>().0 {
        argb.extend_from_slice(&[px[3], px[0], px[1], px[2]]);
    }
    Some((width, height, argb))
}

/// Trims symmetric near-black pillarbox (left/right) or letterbox (top/bottom) bars commonly baked
/// into YouTube 16:9 (`480x270`) and 4:3 (`480x360`) video thumbnails while preserving full-bleed
/// square and naturally dark covers.
pub fn trim_black_bars(img: DynamicImage) -> DynamicImage {
    let (w, h) = (img.width(), img.height());
    if w < 80 || h < 80 {
        return img;
    }
    let rgb = img.to_rgb8();

    let is_black_col = |x: u32| -> bool {
        let y_start = h / 10;
        let y_end = h.saturating_sub(h / 10).max(y_start + 1);
        let samples = 24u32.min(y_end - y_start).max(1);
        let mut dark = 0u32;
        for i in 0..samples {
            let y = y_start + (i * (y_end - y_start)) / samples;
            let [r, g, b] = rgb.get_pixel(x, y).0;
            if r <= 14 && g <= 14 && b <= 14 {
                dark += 1;
            }
        }
        dark * 100 >= samples * 92
    };

    let is_black_row = |y: u32| -> bool {
        let x_start = w / 10;
        let x_end = w.saturating_sub(w / 10).max(x_start + 1);
        let samples = 24u32.min(x_end - x_start).max(1);
        let mut dark = 0u32;
        for i in 0..samples {
            let x = x_start + (i * (x_end - x_start)) / samples;
            let [r, g, b] = rgb.get_pixel(x, y).0;
            if r <= 14 && g <= 14 && b <= 14 {
                dark += 1;
            }
        }
        dark * 100 >= samples * 92
    };

    let mut x0 = 0u32;
    let mut x1 = w;
    if w > h + 8 {
        let max_side = w / 3;
        let mut left = 0u32;
        while left < max_side && is_black_col(left) {
            left += 1;
        }
        let mut right = 0u32;
        while right < max_side && is_black_col(w - 1 - right) {
            right += 1;
        }
        let min_bar = (w / 16).max(8);
        if left >= min_bar && right >= min_bar {
            let remaining = w.saturating_sub(left + right);
            if remaining >= (h * 3) / 4 {
                x0 = left;
                x1 = w - right;
            }
        }
    }

    let mut y0 = 0u32;
    let mut y1 = h;
    let max_vert = h / 4;
    let mut top = 0u32;
    while top < max_vert && is_black_row(top) {
        top += 1;
    }
    let mut bottom = 0u32;
    while bottom < max_vert && is_black_row(h - 1 - bottom) {
        bottom += 1;
    }
    let min_vbar = (h / 14).max(8);
    if top >= min_vbar && bottom >= min_vbar {
        let remaining = h.saturating_sub(top + bottom);
        let cw = x1 - x0;
        if remaining >= (cw * 2) / 5 {
            y0 = top;
            y1 = h - bottom;
        }
    }

    let cw = x1.saturating_sub(x0);
    let ch = y1.saturating_sub(y0);
    if (x0 == 0 && y0 == 0 && cw == w && ch == h) || cw < 40 || ch < 40 {
        return img;
    }

    // Verify the interior has visible content so pure-black artworks are left untouched.
    let mut lit = 0u32;
    let total = 16u32;
    for row in 0..4u32 {
        for col in 0..4u32 {
            let sx = x0 + ((col + 1) * cw) / 5;
            let sy = y0 + ((row + 1) * ch) / 5;
            let [r, g, b] = rgb.get_pixel(sx.min(w - 1), sy.min(h - 1)).0;
            if r.max(g).max(b) > 28 {
                lit += 1;
            }
        }
    }
    if lit * 4 < total {
        return img;
    }

    img.crop_imm(x0, y0, cw, ch)
}

/// Reads an already-cached artwork file on disk and returns its ambient RGB tint, if readable.
pub async fn cached_art_ambient_rgb(path: PathBuf) -> Option<(u8, u8, u8)> {
    tokio::task::spawn_blocking(move || {
        image::open(&path).ok().map(|img| extract_ambient_rgb(&img))
    })
    .await
    .ok()
    .flatten()
}

/// Decodes, trims, resizes, and optionally caches raw artwork bytes to `paths.art_cache_dir()`.
pub async fn decode_and_cache_art_bytes(
    raw_bytes: Vec<u8>,
    url: &str,
    paths: &CorePaths,
    cache_limit_bytes: u64,
) -> Option<(DynamicImage, Vec<u8>, PathBuf)> {
    let cache_path = art_cache_path_in(paths, url);
    let cache_enabled = cache_limit_bytes > 0;
    let paths_for_prune = paths.clone();

    tokio::task::spawn_blocking(move || {
        let decoded = trim_black_bars(image::load_from_memory(&raw_bytes).ok()?);
        let is_wide_banner = (decoded.width() as f32) > (decoded.height() as f32 * 1.45);
        let scaled = if is_wide_banner {
            if decoded.width() > 1600 || decoded.height() > 900 {
                decoded.resize(1600, 900, image::imageops::FilterType::Lanczos3)
            } else {
                decoded
            }
        } else if decoded.width() > 480 || decoded.height() > 480 {
            decoded.resize(480, 480, image::imageops::FilterType::Lanczos3)
        } else {
            decoded
        };
        let mut png_bytes = Vec::new();
        scaled
            .write_to(
                &mut std::io::Cursor::new(&mut png_bytes),
                image::ImageFormat::Png,
            )
            .ok()?;
        if cache_enabled && write_private_file_atomic(&cache_path, &png_bytes).is_ok() {
            prune_media_cache_in(&paths_for_prune, cache_limit_bytes);
        }
        Some((scaled, png_bytes, cache_path))
    })
    .await
    .ok()
    .flatten()
}

pub async fn fetch_and_decode_art(
    http: &Client,
    url: &str,
    paths: &CorePaths,
    cache_limit_bytes: u64,
) -> Option<(DynamicImage, Vec<u8>)> {
    let cache_path = art_cache_path_in(paths, url);
    let cache_enabled = cache_limit_bytes > 0;

    let expects_hd_banner = url.contains("=w1600") || url.contains("=w1440");
    if cache_enabled {
        if let Ok(disk_bytes) = tokio::fs::read(&cache_path).await {
            if let Ok(Some((img, disk_bytes))) = tokio::task::spawn_blocking(move || {
                image::load_from_memory(&disk_bytes)
                    .ok()
                    .map(|img| (img, disk_bytes))
            })
            .await
            {
                // Self-heal previously downscaled 480px wide artist banners automatically.
                if !expects_hd_banner || img.width() > 640 {
                    return Some((img, disk_bytes));
                }
            }
        }
    }

    let mut resp = http.get(url).send().await.ok()?;
    if !resp.status().is_success() {
        return None;
    }
    if resp
        .content_length()
        .is_some_and(|len| len > MAX_ARTWORK_BYTES as u64)
    {
        return None;
    }
    let mut raw_bytes = Vec::new();
    while let Some(chunk) = resp.chunk().await.ok()? {
        if raw_bytes.len().saturating_add(chunk.len()) > MAX_ARTWORK_BYTES {
            return None;
        }
        raw_bytes.extend_from_slice(&chunk);
    }
    if raw_bytes.is_empty() {
        return None;
    }

    decode_and_cache_art_bytes(raw_bytes, url, paths, cache_limit_bytes)
        .await
        .map(|(img, bytes, _)| (img, bytes))
}

/// Extracts a pleasant ambient tint color from album artwork, ignoring pure black/white pixels.
pub fn extract_ambient_rgb(img: &DynamicImage) -> (u8, u8, u8) {
    let small = img.resize_exact(16, 16, image::imageops::FilterType::Triangle);
    let rgb = small.to_rgb8();

    let mut weighted_r = 0.0_f64;
    let mut weighted_g = 0.0_f64;
    let mut weighted_b = 0.0_f64;
    let mut total_weight = 0.0_f64;

    for pixel in rgb.pixels() {
        let [r, g, b] = pixel.0;
        let rf = r as f64 / 255.0;
        let gf = g as f64 / 255.0;
        let bf = b as f64 / 255.0;

        let max = rf.max(gf).max(bf);
        let min = rf.min(gf).min(bf);
        let luma = 0.2126 * rf + 0.7152 * gf + 0.0722 * bf;

        if !(0.12..=0.86).contains(&luma) {
            continue;
        }
        let sat = if max > 0.0 { (max - min) / max } else { 0.0 };
        if sat < 0.12 {
            continue;
        }

        // Strongly favor vibrant saturated midtones for pleasing Apple Music-style ambient glow
        let mid_bias = 1.0 - (luma - 0.48).abs();
        let weight = sat * sat * mid_bias.max(0.2);
        weighted_r += r as f64 * weight;
        weighted_g += g as f64 * weight;
        weighted_b += b as f64 * weight;
        total_weight += weight;
    }

    if total_weight > 0.05 {
        (
            (weighted_r / total_weight).clamp(0.0, 255.0).round() as u8,
            (weighted_g / total_weight).clamp(0.0, 255.0).round() as u8,
            (weighted_b / total_weight).clamp(0.0, 255.0).round() as u8,
        )
    } else {
        (110, 90, 170)
    }
}

/// Deduplication fingerprint for `$XDG_RUNTIME_DIR/sonata/now_playing.json` exports.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ExportFingerprint {
    pub track_id: String,
    pub status: String,
    pub liked: bool,
    pub quality: Option<String>,
    pub lyric: Option<String>,
    pub lyric_index: Option<usize>,
    pub lyric_word_index: Option<usize>,
    pub lyrics_state: String,
    pub has_translation: bool,
    pub has_romanization: bool,
    pub lyrics_offset_ms: i64,
    pub art_path: Option<String>,
    pub motion_art_path: Option<String>,
    pub ambient_rgb: Option<[u8; 3]>,
    pub pos_secs: u64,
    pub dur_secs: u64,
    pub audio: Option<NowPlayingAudioTelemetry>,
}

impl ExportFingerprint {
    /// Builds a deduplication fingerprint from a rendered [`NowPlayingExport`] and auxiliary state.
    #[allow(clippy::too_many_arguments)]
    pub fn from_export(
        track_id: String,
        status: &str,
        export: &NowPlayingExport,
        has_translation: bool,
        has_romanization: bool,
        lyrics_offset_ms: i64,
        art_path: Option<String>,
        motion_art_path: Option<String>,
        pos_secs: u64,
        dur_secs: u64,
        audio: Option<NowPlayingAudioTelemetry>,
    ) -> Self {
        Self {
            track_id,
            status: status.to_string(),
            liked: export.liked,
            quality: export.quality.clone(),
            lyric: export.lyric.clone(),
            lyric_index: export.lyrics.active_index,
            lyric_word_index: export
                .lyrics
                .current
                .as_ref()
                .and_then(|c| c.active_word.as_ref().map(|w| w.index)),
            lyrics_state: export.lyrics.state.clone(),
            has_translation,
            has_romanization,
            lyrics_offset_ms,
            art_path,
            motion_art_path,
            ambient_rgb: export.artwork.ambient_rgb,
            pos_secs,
            dur_secs,
            audio,
        }
    }
}

/// Builds the deduplication key controlling `$XDG_RUNTIME_DIR/sonata/lyrics.json` rewrites.
pub fn build_lyrics_export_key(
    track_id: &str,
    export: &NowPlayingExport,
    has_translation: bool,
    has_romanization: bool,
    lyrics_offset_ms: i64,
) -> String {
    format!(
        "{track_id}|{}|{}|{:?}|{}|{}|{}",
        export.lyrics.state,
        export.lyrics.line_count,
        export.lyrics.active_index,
        has_translation,
        has_romanization,
        lyrics_offset_ms,
    )
}

#[cfg(test)]
mod tests {
    use super::*;
    use image::{ImageBuffer, Rgb};

    #[test]
    fn extracts_vibrant_ambient_rgb_and_handles_monochrome() {
        let vibrant = DynamicImage::ImageRgb8(ImageBuffer::from_pixel(16, 16, Rgb([210, 75, 130])));
        let rgb = extract_ambient_rgb(&vibrant);
        assert!(rgb.0 > 180 && rgb.2 > 100 && rgb.1 < 100, "got {rgb:?}");

        let black = DynamicImage::ImageRgb8(ImageBuffer::from_pixel(16, 16, Rgb([0, 0, 0])));
        assert_eq!(extract_ambient_rgb(&black), (110, 90, 170));
    }

    #[test]
    fn trims_symmetric_black_pillarboxes_without_touching_full_bleed_covers() {
        // 480x270 thumbnail with a bright 270x270 center square and black pillarboxes.
        let mut pillarboxed = image::RgbImage::from_pixel(480, 270, image::Rgb([0, 0, 0]));
        for y in 0..270 {
            for x in 105..375 {
                pillarboxed.put_pixel(x, y, image::Rgb([180, 120, 220]));
            }
        }
        let cropped = trim_black_bars(DynamicImage::ImageRgb8(pillarboxed));
        assert_eq!(cropped.width(), 270);
        assert_eq!(cropped.height(), 270);

        // Full-bleed dark-border square cover should remain untouched.
        let square = image::RgbImage::from_pixel(480, 480, image::Rgb([40, 30, 50]));
        let kept = trim_black_bars(DynamicImage::ImageRgb8(square));
        assert_eq!(kept.width(), 480);
        assert_eq!(kept.height(), 480);
    }

    #[tokio::test]
    async fn fetch_and_decode_art_rejects_oversized_streaming_response() {
        use crate::downloads::test_support::TempTestDir;
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        use tokio::net::TcpListener;

        let listener = TcpListener::bind("127.0.0.1:0").await.expect("bind");
        let addr = listener.local_addr().expect("addr");
        let server = tokio::spawn(async move {
            if let Ok((mut sock, _)) = listener.accept().await {
                let mut req_buf = [0u8; 1024];
                let _ = sock.read(&mut req_buf).await;
                let _ = sock
                    .write_all(
                        b"HTTP/1.1 200 OK\r\nContent-Type: image/png\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n",
                    )
                    .await;
                let chunk = vec![0u8; 256 * 1024];
                let header = format!("{:x}\r\n", chunk.len());
                for _ in 0..66 {
                    if sock.write_all(header.as_bytes()).await.is_err()
                        || sock.write_all(&chunk).await.is_err()
                        || sock.write_all(b"\r\n").await.is_err()
                    {
                        break;
                    }
                }
                let _ = sock.write_all(b"0\r\n\r\n").await;
            }
        });

        let dir = TempTestDir::new("art_size_cap");
        let paths = CorePaths::for_app_roots(dir.path(), dir.path());
        let http = sonata_core::providers::build_http_client();
        let res = fetch_and_decode_art(&http, &format!("http://{addr}/huge.png"), &paths, 0).await;
        assert!(res.is_none());
        server.abort();
    }

    #[test]
    fn now_playing_export_serializes_optional_audio_telemetry_block() {
        use sonata_core::lyrics::LyricsState;

        let base = NowPlayingExport::build(NowPlayingInput {
            client: "desktop",
            status: "Playing",
            track: None,
            quality: "FLAC · 880 kbps · 16-bit/44.1kHz",
            position_secs: 10.0,
            duration_secs: 100.0,
            lyrics: &LyricsState::Idle,
            lyric_position_secs: 10.0,
            translated_lyrics: None,
            romanized_lyrics: None,
            art_path: None,
            art_url: None,
            motion_art_path: None,
            motion_art_url: None,
            ambient_rgb: None,
        });
        assert_eq!(base.schema_version, NOW_PLAYING_SCHEMA_VERSION);
        let without_audio = serde_json::to_value(&base).expect("serialize without audio");
        assert!(without_audio.get("audio").is_none());

        let with_audio = base.with_audio(Some(NowPlayingAudioTelemetry {
            audio_device: "alsa/hw:CARD=DAC,DEV=0".to_string(),
            current_ao: Some("alsa".to_string()),
            audio_exclusive: true,
            bit_transparent_dsp: true,
            input_sample_rate_hz: Some(44100),
            output_sample_rate_hz: Some(44100),
            input_bit_depth: Some(16),
            output_bit_depth: Some(16),
            resampled: false,
        }));
        let json = serde_json::to_value(&with_audio).expect("serialize with audio");
        assert_eq!(json["schema_version"], NOW_PLAYING_SCHEMA_VERSION);
        assert_eq!(json["audio"]["audio_device"], "alsa/hw:CARD=DAC,DEV=0");
        assert_eq!(json["audio"]["current_ao"], "alsa");
        assert_eq!(json["audio"]["audio_exclusive"], true);
        assert_eq!(json["audio"]["bit_transparent_dsp"], true);
        assert_eq!(json["audio"]["input_sample_rate_hz"], 44100);
        assert_eq!(json["audio"]["output_sample_rate_hz"], 44100);
        assert_eq!(json["audio"]["input_bit_depth"], 16);
        assert_eq!(json["audio"]["output_bit_depth"], 16);
        assert_eq!(json["audio"]["resampled"], false);

        let roundtrip: NowPlayingExport =
            serde_json::from_value(json).expect("deserialize with audio");
        assert_eq!(roundtrip, with_audio);
    }

    #[test]
    fn runtime_export_dir_prefers_runtime_dir_or_xdg_and_avoids_double_sonata_in_cache_fallback() {
        let cache = PathBuf::from("/Users/test/Library/Caches/sonata");

        assert_eq!(
            resolve_runtime_export_dir(Some(PathBuf::from("/run/user/1000")), None, cache.clone(),),
            PathBuf::from("/run/user/1000/sonata")
        );
        assert_eq!(
            resolve_runtime_export_dir(
                None,
                Some(std::ffi::OsStr::new("/tmp/xdg-rt")),
                cache.clone(),
            ),
            PathBuf::from("/tmp/xdg-rt/sonata")
        );
        assert_eq!(
            resolve_runtime_export_dir(
                None,
                Some(std::ffi::OsStr::new("relative/path")),
                cache.clone()
            ),
            cache
        );
        assert_eq!(resolve_runtime_export_dir(None, None, cache.clone()), cache);
    }

    #[test]
    fn path_to_file_url_encodes_absolute_paths_cleanly() {
        #[cfg(unix)]
        {
            let url = path_to_file_url(Path::new("/tmp/My Cover #1?.jpg"))
                .expect("unix absolute path converts to file URL");
            assert_eq!(url, "file:///tmp/My%20Cover%20%231%3F.jpg");
        }
        #[cfg(windows)]
        {
            let url = path_to_file_url(Path::new(r"C:\Users\Test User\cover #1.jpg"))
                .expect("windows absolute path converts to file URL");
            assert_eq!(url, "file:///C:/Users/Test%20User/cover%20%231.jpg");
        }
    }

    #[test]
    fn ordered_atomic_json_write_skips_stale_sequence() {
        let unique = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0);
        let root = std::env::temp_dir().join(format!(
            "sonata-export-order-{}-{}",
            std::process::id(),
            unique
        ));
        let path = root.join("now_playing.json");
        let counter = AtomicU64::new(0);
        let seq1 = counter.fetch_add(1, Ordering::AcqRel).saturating_add(1);
        let seq2 = counter.fetch_add(1, Ordering::AcqRel).saturating_add(1);

        write_atomic_pretty_json_ordered(
            path.clone(),
            &serde_json::json!({ "seq": 2 }),
            Some((&counter, seq2)),
        );
        write_atomic_pretty_json_ordered(
            path.clone(),
            &serde_json::json!({ "seq": 1 }),
            Some((&counter, seq1)),
        );

        let raw = std::fs::read_to_string(&path).expect("exported json");
        let parsed: serde_json::Value = serde_json::from_str(&raw).expect("valid json");
        assert_eq!(parsed["seq"], 2);
        let _ = std::fs::remove_dir_all(&root);
    }
}
