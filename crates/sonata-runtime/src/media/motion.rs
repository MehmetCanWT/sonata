//! Linux `ffmpeg`-backed animated album cover caching and RGBA8 decoding.
//!
//! 1. **Download & Cache**: Uses portable `sonata_core::motion` discovery and HLS byte-range
//!    fetching, falling back to `ffmpeg` remuxing for segmented HLS playlists, and caches MP4
//!    loops under `paths.art_cache_dir()/motion_<sha1>.mp4`.
//! 2. **Zero-PNG RAM Decode**: Pipes the cached `.mp4` through `ffmpeg` (`-f rawvideo -pix_fmt rgba
//!    pipe:1`) with `kill_on_drop(true)` and strict timeouts into [`MotionCover`].

use crate::config::resolve_distro_binary;
use reqwest::Client;
use sonata_core::cache::CacheDb;
use sonata_core::media::motion_cache_key_hex;
use sonata_core::motion::{
    fetch_byte_range, is_safe_public_https_url, parse_variant_m3u8, resolve_motion_media,
    resolve_url_against, select_motion_hls_variant_url, DESKTOP_UA, MAX_DOWNLOAD_BYTES,
    MIN_VALID_MP4_BYTES, SAFARI_UA,
};
use sonata_core::paths::CorePaths;
use sonata_core::providers::Track;
use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::Duration;
use tokio::io::AsyncReadExt as _;

static MOTION_TMP_SEQ: AtomicU64 = AtomicU64::new(0);
const MAX_MOTION_M3U8_BYTES: usize = 2 * 1024 * 1024;
const MAX_CACHED_MOTION_MP4S: usize = 48;
const MOTION_POSITIVE_TTL_SECS: u64 = 6 * 60 * 60;
const MOTION_NEGATIVE_TTL_SECS: u64 = 30 * 60;

fn prune_motion_cache_dir(cache_dir: &Path) {
    let Ok(entries) = std::fs::read_dir(cache_dir) else {
        return;
    };
    let mut files: Vec<(std::time::SystemTime, PathBuf)> = Vec::new();
    for entry in entries.flatten() {
        let name = entry.file_name();
        let Some(name_str) = name.to_str() else {
            continue;
        };
        if !name_str.starts_with("motion_") {
            continue;
        }
        let Ok(meta) = entry.metadata() else {
            continue;
        };
        if !meta.is_file() {
            continue;
        }
        if name_str.ends_with(".tmp") {
            let stale = meta
                .modified()
                .ok()
                .and_then(|m| m.elapsed().ok())
                .is_none_or(|age| age > Duration::from_secs(60));
            if stale {
                let _ = std::fs::remove_file(entry.path());
            }
            continue;
        }
        if name_str.ends_with(".mp4") {
            let modified = meta.modified().unwrap_or(std::time::SystemTime::UNIX_EPOCH);
            files.push((modified, entry.path()));
        }
    }
    if files.len() <= MAX_CACHED_MOTION_MP4S {
        return;
    }
    files.sort_by_key(|(modified, _)| *modified);
    let excess = files.len() - MAX_CACHED_MOTION_MP4S;
    for (_, old_path) in files.into_iter().take(excess) {
        let _ = std::fs::remove_file(old_path);
    }
}

struct MotionTempFileGuard {
    path: PathBuf,
}

impl MotionTempFileGuard {
    fn new(path: PathBuf) -> Self {
        Self { path }
    }

    fn path(&self) -> &Path {
        &self.path
    }

    fn disarm(&mut self) {
        self.path.clear();
    }
}

impl Drop for MotionTempFileGuard {
    fn drop(&mut self) {
        if !self.path.as_os_str().is_empty() {
            let _ = std::fs::remove_file(&self.path);
        }
    }
}

fn unique_motion_tmp(base: &Path, suffix: &str) -> PathBuf {
    let seq = MOTION_TMP_SEQ.fetch_add(1, Ordering::Relaxed);
    let file_name = base
        .file_name()
        .and_then(|n| n.to_str())
        .unwrap_or("motion");
    base.with_file_name(format!(
        "{file_name}.{}.{seq}.{suffix}.tmp",
        std::process::id()
    ))
}

pub use sonata_core::motion::{ByteRange, HlsSegmentSpec};

#[derive(Debug, Clone)]
pub struct MotionCover {
    pub width: u32,
    pub height: u32,
    pub fps: f32,
    /// Tightly packed RGBA8 frames (`width * height * 4` bytes each).
    pub frames_rgba: Vec<Vec<u8>>,
}

/// Resolves and caches (`motion_<hex>.mp4`) an animated motion cover without decoding raw frames,
/// backing lookups with SQLite `motion_cache` when available.
pub async fn resolve_motion_cover_path(
    http: &Client,
    track: &Track,
    paths: &CorePaths,
    enabled: bool,
) -> Option<PathBuf> {
    let cache_db = CacheDb::open_with_paths(paths, true);
    resolve_motion_cover_path_with_cache(http, track, paths, cache_db.as_ref(), enabled).await
}

/// Resolves and caches (`motion_<hex>.mp4`) an animated motion cover using a caller-supplied
/// `CacheDb` handle for persistent positive/negative `motion_cache` lookup.
pub async fn resolve_motion_cover_path_with_cache(
    http: &Client,
    track: &Track,
    paths: &CorePaths,
    cache_db: Option<&CacheDb>,
    enabled: bool,
) -> Option<PathBuf> {
    if !enabled || track.artist.trim().is_empty() || track.title.trim().is_empty() {
        return None;
    }

    let hex = motion_cache_key_hex(track);
    let cache_dir = paths.art_cache_dir();
    let cache_path = cache_dir.join(format!("motion_{hex}.mp4"));

    let has_valid_cache = tokio::fs::metadata(&cache_path)
        .await
        .map(|m| m.is_file() && m.len() >= MIN_VALID_MP4_BYTES)
        .unwrap_or(false);

    if has_valid_cache {
        if !is_normalized_motion_mp4_file(&cache_path).await
            && download_and_cache_motion_mp4(http, track, &cache_path, cache_db, &hex)
                .await
                .is_none()
        {
            let _ = normalize_motion_mp4(&cache_path, &cache_path).await;
        }
    } else {
        download_and_cache_motion_mp4(http, track, &cache_path, cache_db, &hex).await?;
        let prune_dir = cache_dir.clone();
        let _ = tokio::task::spawn_blocking(move || prune_motion_cache_dir(&prune_dir)).await;
    }

    Some(cache_path)
}

/// Resolves, caches (`motion_<hex>.mp4`), and decodes an animated motion cover into RGBA8 frames,
/// returning both the cached `.mp4` path and decoded [`MotionCover`].
pub async fn resolve_motion_cover_with_path(
    http: &Client,
    track: &Track,
    paths: &CorePaths,
    enabled: bool,
    max_dim: u32,
    target_fps: f32,
    max_frames: usize,
) -> Option<(PathBuf, MotionCover)> {
    if max_frames == 0 {
        return None;
    }

    let cache_path = resolve_motion_cover_path(http, track, paths, enabled).await?;
    let cover = decode_mp4_via_ffmpeg_pipe(&cache_path, max_dim, target_fps, max_frames).await?;
    Some((cache_path, cover))
}

async fn resolve_cached_or_remote_motion_url(
    http: &Client,
    track: &Track,
    cache_db: Option<&CacheDb>,
    cache_key: &str,
) -> Option<String> {
    if let Some(db) = cache_db {
        if let Some(cached) = db.get_motion_cache(cache_key) {
            return cached.map(|m| m.url);
        }
    }
    let resolved = resolve_motion_media(http, track, None, None).await;
    if let Some(db) = cache_db {
        let ttl = if resolved.is_some() {
            MOTION_POSITIVE_TTL_SECS
        } else {
            MOTION_NEGATIVE_TTL_SECS
        };
        db.set_motion_cache(cache_key, resolved.as_ref(), ttl);
    }
    resolved.map(|m| m.url)
}

async fn download_and_cache_motion_mp4(
    http: &Client,
    track: &Track,
    cache_path: &Path,
    cache_db: Option<&CacheDb>,
    cache_key: &str,
) -> Option<()> {
    let master_url = resolve_cached_or_remote_motion_url(http, track, cache_db, cache_key).await?;

    if !master_url.to_ascii_lowercase().contains(".m3u8") {
        let resp = http
            .get(&master_url)
            .header("User-Agent", DESKTOP_UA)
            .timeout(Duration::from_secs(10))
            .send()
            .await
            .ok()?;
        if !resp.status().is_success() {
            return None;
        }
        let max_bytes = usize::try_from(MAX_DOWNLOAD_BYTES).ok()?;
        let bytes = sonata_core::providers::read_response_bytes_limited(resp, max_bytes, "motion")
            .await
            .ok()?;
        if (bytes.len() as u64) >= MIN_VALID_MP4_BYTES {
            persist_motion_mp4(cache_path, &bytes).await;
            return Some(());
        }
        return None;
    }

    let master_resp = http
        .get(&master_url)
        .header("User-Agent", SAFARI_UA)
        .timeout(Duration::from_secs(4))
        .send()
        .await
        .ok()?;
    if !master_resp.status().is_success() {
        return None;
    }
    let master_text = sonata_core::providers::read_response_text_limited(
        master_resp,
        MAX_MOTION_M3U8_BYTES,
        "motion",
    )
    .await
    .ok()?;
    let variant_url = select_motion_hls_variant_url(&master_text)
        .map(|rel| resolve_url_against(&master_url, &rel))
        .unwrap_or_else(|| master_url.clone());

    let variant_resp = http
        .get(&variant_url)
        .header("User-Agent", SAFARI_UA)
        .timeout(Duration::from_secs(4))
        .send()
        .await
        .ok()?;
    if !variant_resp.status().is_success() {
        return None;
    }
    let variant_text = sonata_core::providers::read_response_text_limited(
        variant_resp,
        MAX_MOTION_M3U8_BYTES,
        "motion",
    )
    .await
    .ok()?;

    if let Some(spec) = parse_variant_m3u8(&variant_text) {
        let mut mp4_bytes = Vec::new();
        let init_url = resolve_url_against(&variant_url, &spec.map_uri);
        if let Some(init_bytes) = fetch_byte_range(&init_url, &spec.map_range).await {
            mp4_bytes.extend_from_slice(&init_bytes);

            let mut total_dur = 0.0f32;
            let mut segments_downloaded = 0usize;
            for (seg_uri, seg_range, dur) in &spec.segments {
                if mp4_bytes.len() as u64 + seg_range.length > MAX_DOWNLOAD_BYTES {
                    break;
                }
                let seg_url = resolve_url_against(&variant_url, seg_uri);
                if let Some(seg_bytes) = fetch_byte_range(&seg_url, seg_range).await {
                    if !seg_bytes.is_empty() {
                        mp4_bytes.extend_from_slice(&seg_bytes);
                        total_dur += *dur;
                        segments_downloaded += 1;
                    }
                } else if segments_downloaded == 0 {
                    break;
                }
                if total_dur >= 6.0 {
                    break;
                }
            }

            if segments_downloaded > 0 && (mp4_bytes.len() as u64) >= MIN_VALID_MP4_BYTES {
                persist_motion_mp4(cache_path, &mp4_bytes).await;
                return Some(());
            }
        }
    }

    // Fallback for segmented HLS playlists without `#EXT-X-BYTERANGE`: materialize a short loop via ffmpeg.
    transcode_hls_via_ffmpeg(&variant_url, cache_path).await
}

const FFMPEG_HLS_PROTOCOL_WHITELIST: &str = "https,tls,tcp,crypto";
const FFMPEG_LOCAL_MP4_PROTOCOL_WHITELIST: &str = "file,pipe";
const SONATA_LOOP_MARKER: &[u8] = b"sonata-loop-v3";

fn build_ffmpeg_hls_remux_attempts(hls_url: &str, out_path: &Path) -> Vec<Vec<String>> {
    let out = out_path.to_string_lossy().into_owned();
    let vf = "fps=24,scale=540:540:force_original_aspect_ratio=increase:flags=lanczos,crop=540:540";
    vec![
        vec![
            "-y".to_string(),
            "-v".to_string(),
            "error".to_string(),
            "-protocol_whitelist".to_string(),
            FFMPEG_HLS_PROTOCOL_WHITELIST.to_string(),
            "-i".to_string(),
            hls_url.to_string(),
            "-t".to_string(),
            "6.0".to_string(),
            "-an".to_string(),
            "-c:v".to_string(),
            "libx264".to_string(),
            "-preset".to_string(),
            "fast".to_string(),
            "-profile:v".to_string(),
            "baseline".to_string(),
            "-bf".to_string(),
            "0".to_string(),
            "-g".to_string(),
            "1".to_string(),
            "-keyint_min".to_string(),
            "1".to_string(),
            "-sc_threshold".to_string(),
            "0".to_string(),
            "-x264-params".to_string(),
            "repeat-headers=1:open-gop=0".to_string(),
            "-crf".to_string(),
            "18".to_string(),
            "-pix_fmt".to_string(),
            "yuv420p".to_string(),
            "-vf".to_string(),
            vf.to_string(),
            "-metadata".to_string(),
            "comment=sonata-loop-v3".to_string(),
            "-movflags".to_string(),
            "+faststart".to_string(),
            "-f".to_string(),
            "mp4".to_string(),
            out.clone(),
        ],
        vec![
            "-y".to_string(),
            "-v".to_string(),
            "error".to_string(),
            "-protocol_whitelist".to_string(),
            FFMPEG_HLS_PROTOCOL_WHITELIST.to_string(),
            "-i".to_string(),
            hls_url.to_string(),
            "-t".to_string(),
            "6.0".to_string(),
            "-an".to_string(),
            "-c:v".to_string(),
            "libopenh264".to_string(),
            "-bf".to_string(),
            "0".to_string(),
            "-g".to_string(),
            "1".to_string(),
            "-pix_fmt".to_string(),
            "yuv420p".to_string(),
            "-vf".to_string(),
            vf.to_string(),
            "-metadata".to_string(),
            "comment=sonata-loop-v3".to_string(),
            "-movflags".to_string(),
            "+faststart".to_string(),
            "-f".to_string(),
            "mp4".to_string(),
            out.clone(),
        ],
        vec![
            "-y".to_string(),
            "-v".to_string(),
            "error".to_string(),
            "-protocol_whitelist".to_string(),
            FFMPEG_HLS_PROTOCOL_WHITELIST.to_string(),
            "-i".to_string(),
            hls_url.to_string(),
            "-t".to_string(),
            "6.0".to_string(),
            "-an".to_string(),
            "-c:v".to_string(),
            "mpeg4".to_string(),
            "-bf".to_string(),
            "0".to_string(),
            "-g".to_string(),
            "1".to_string(),
            "-q:v".to_string(),
            "3".to_string(),
            "-vf".to_string(),
            vf.to_string(),
            "-metadata".to_string(),
            "comment=sonata-loop-v3".to_string(),
            "-movflags".to_string(),
            "+faststart".to_string(),
            "-f".to_string(),
            "mp4".to_string(),
            out.clone(),
        ],
        vec![
            "-y".to_string(),
            "-v".to_string(),
            "error".to_string(),
            "-protocol_whitelist".to_string(),
            FFMPEG_HLS_PROTOCOL_WHITELIST.to_string(),
            "-i".to_string(),
            hls_url.to_string(),
            "-t".to_string(),
            "6.0".to_string(),
            "-an".to_string(),
            "-c:v".to_string(),
            "copy".to_string(),
            "-metadata".to_string(),
            "comment=sonata-loop-v3".to_string(),
            "-movflags".to_string(),
            "+faststart".to_string(),
            "-f".to_string(),
            "mp4".to_string(),
            out,
        ],
    ]
}

fn is_ffmpeg_encoder_failure(stderr: &str) -> bool {
    let lower = stderr.to_ascii_lowercase();
    lower.contains("unknown encoder")
        || lower.contains("encoder")
        || lower.contains("codec")
        || lower.contains("libx264")
        || lower.contains("libopenh264")
}

async fn replace_motion_file(src: &Path, dst: &Path) -> bool {
    if tokio::fs::rename(src, dst).await.is_ok() {
        return true;
    }
    #[cfg(windows)]
    {
        // Windows `rename` fails when `dst` already exists; remove and retry atomically.
        let _ = tokio::fs::remove_file(dst).await;
        return tokio::fs::rename(src, dst).await.is_ok();
    }
    #[cfg(not(windows))]
    {
        false
    }
}

async fn transcode_hls_via_ffmpeg(hls_url: &str, cache_path: &Path) -> Option<()> {
    if !is_safe_public_https_url(hls_url) {
        return None;
    }
    if let Some(parent) = cache_path.parent().map(Path::to_path_buf) {
        let _ = tokio::task::spawn_blocking(move || sonata_core::auth::ensure_private_dir(&parent))
            .await;
    }
    let mut tmp_guard = MotionTempFileGuard::new(unique_motion_tmp(cache_path, "hls.mp4"));
    let ffmpeg_bin = resolve_distro_binary("ffmpeg");
    let attempts = build_ffmpeg_hls_remux_attempts(hls_url, tmp_guard.path());

    let mut succeeded = false;
    for args in attempts {
        let _ = tokio::fs::remove_file(tmp_guard.path()).await;
        let mut cmd = tokio::process::Command::new(&ffmpeg_bin);
        crate::config::configure_background_tokio_command(&mut cmd);
        cmd.args(&args)
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::piped())
            .kill_on_drop(true);

        let Ok(Ok(output)) = tokio::time::timeout(Duration::from_secs(12), cmd.output()).await
        else {
            break;
        };
        if output.status.success() {
            succeeded = true;
            break;
        }
        let stderr = String::from_utf8_lossy(&output.stderr);
        if !is_ffmpeg_encoder_failure(&stderr) {
            break;
        }
    }

    if !succeeded {
        return None;
    }
    let valid = tokio::fs::metadata(tmp_guard.path())
        .await
        .map(|m| m.is_file() && m.len() >= MIN_VALID_MP4_BYTES)
        .unwrap_or(false);
    if !valid || !replace_motion_file(tmp_guard.path(), cache_path).await {
        return None;
    }
    tmp_guard.disarm();
    Some(())
}

fn is_fragmented_mp4_header(bytes: &[u8]) -> bool {
    bytes.windows(4).any(|w| w == b"moof" || w == b"hlsf")
}

fn is_normalized_motion_mp4_header(bytes: &[u8]) -> bool {
    !is_fragmented_mp4_header(bytes)
        && bytes
            .windows(SONATA_LOOP_MARKER.len())
            .any(|w| w == SONATA_LOOP_MARKER)
}

async fn is_normalized_motion_mp4_file(path: &Path) -> bool {
    use tokio::io::{AsyncReadExt, AsyncSeekExt};

    let Ok(mut file) = tokio::fs::File::open(path).await else {
        return false;
    };
    let file_len = file.metadata().await.map(|m| m.len()).unwrap_or(0);
    let head_len = (file_len as usize).min(65_536);
    let mut head = vec![0u8; head_len];
    if file.read_exact(&mut head).await.is_err() {
        return false;
    }
    if is_fragmented_mp4_header(&head) {
        return false;
    }
    if head
        .windows(SONATA_LOOP_MARKER.len())
        .any(|w| w == SONATA_LOOP_MARKER)
    {
        return true;
    }
    if file_len <= head_len as u64 {
        return false;
    }
    let tail_start = file_len.saturating_sub(32_768);
    if file
        .seek(std::io::SeekFrom::Start(tail_start))
        .await
        .is_err()
    {
        return false;
    }
    let mut tail = Vec::new();
    if file.read_to_end(&mut tail).await.is_err() {
        return false;
    }
    is_normalized_motion_mp4_header(&tail)
}

fn build_ffmpeg_mp4_normalize_attempts(src: &Path, tmp: &Path) -> Vec<Vec<String>> {
    let src_str = src.to_string_lossy().into_owned();
    let tmp_str = tmp.to_string_lossy().into_owned();
    // All-intra Baseline H.264 (`-g 1` + `repeat-headers=1`) makes every frame an independent
    // IDR keyframe, eliminating WebKitGTK/GStreamer gray inter-frame glitches on seamless loop wraps.
    let vf = "fps=24,scale='min(640,iw)':'min(640,ih)':force_original_aspect_ratio=decrease:flags=lanczos,pad=ceil(iw/2)*2:ceil(ih/2)*2";
    vec![
        vec![
            "-y".to_string(),
            "-v".to_string(),
            "error".to_string(),
            "-protocol_whitelist".to_string(),
            FFMPEG_LOCAL_MP4_PROTOCOL_WHITELIST.to_string(),
            "-enable_drefs".to_string(),
            "0".to_string(),
            "-fflags".to_string(),
            "+genpts".to_string(),
            "-i".to_string(),
            src_str.clone(),
            "-t".to_string(),
            "6.0".to_string(),
            "-an".to_string(),
            "-c:v".to_string(),
            "libx264".to_string(),
            "-preset".to_string(),
            "fast".to_string(),
            "-profile:v".to_string(),
            "baseline".to_string(),
            "-bf".to_string(),
            "0".to_string(),
            "-g".to_string(),
            "1".to_string(),
            "-keyint_min".to_string(),
            "1".to_string(),
            "-sc_threshold".to_string(),
            "0".to_string(),
            "-x264-params".to_string(),
            "repeat-headers=1:open-gop=0".to_string(),
            "-crf".to_string(),
            "18".to_string(),
            "-pix_fmt".to_string(),
            "yuv420p".to_string(),
            "-vf".to_string(),
            vf.to_string(),
            "-metadata".to_string(),
            "comment=sonata-loop-v3".to_string(),
            "-movflags".to_string(),
            "+faststart".to_string(),
            "-avoid_negative_ts".to_string(),
            "make_zero".to_string(),
            "-f".to_string(),
            "mp4".to_string(),
            tmp_str.clone(),
        ],
        vec![
            "-y".to_string(),
            "-v".to_string(),
            "error".to_string(),
            "-protocol_whitelist".to_string(),
            FFMPEG_LOCAL_MP4_PROTOCOL_WHITELIST.to_string(),
            "-enable_drefs".to_string(),
            "0".to_string(),
            "-fflags".to_string(),
            "+genpts".to_string(),
            "-i".to_string(),
            src_str.clone(),
            "-t".to_string(),
            "6.0".to_string(),
            "-an".to_string(),
            "-c:v".to_string(),
            "libopenh264".to_string(),
            "-bf".to_string(),
            "0".to_string(),
            "-g".to_string(),
            "1".to_string(),
            "-pix_fmt".to_string(),
            "yuv420p".to_string(),
            "-vf".to_string(),
            vf.to_string(),
            "-metadata".to_string(),
            "comment=sonata-loop-v3".to_string(),
            "-movflags".to_string(),
            "+faststart".to_string(),
            "-avoid_negative_ts".to_string(),
            "make_zero".to_string(),
            "-f".to_string(),
            "mp4".to_string(),
            tmp_str.clone(),
        ],
        vec![
            "-y".to_string(),
            "-v".to_string(),
            "error".to_string(),
            "-protocol_whitelist".to_string(),
            FFMPEG_LOCAL_MP4_PROTOCOL_WHITELIST.to_string(),
            "-enable_drefs".to_string(),
            "0".to_string(),
            "-fflags".to_string(),
            "+genpts".to_string(),
            "-i".to_string(),
            src_str,
            "-t".to_string(),
            "6.0".to_string(),
            "-an".to_string(),
            "-c:v".to_string(),
            "copy".to_string(),
            "-metadata".to_string(),
            "comment=sonata-loop-v3".to_string(),
            "-movflags".to_string(),
            "+faststart".to_string(),
            "-avoid_negative_ts".to_string(),
            "make_zero".to_string(),
            "-f".to_string(),
            "mp4".to_string(),
            tmp_str,
        ],
    ]
}

fn build_ffmpeg_mp4_decode_args(
    cache_path: &Path,
    dur_secs: f32,
    max_frames: usize,
    vf: &str,
) -> Vec<String> {
    vec![
        "-v".to_string(),
        "error".to_string(),
        "-protocol_whitelist".to_string(),
        FFMPEG_LOCAL_MP4_PROTOCOL_WHITELIST.to_string(),
        "-enable_drefs".to_string(),
        "0".to_string(),
        "-i".to_string(),
        cache_path.to_string_lossy().into_owned(),
        "-t".to_string(),
        format!("{dur_secs:.2}"),
        "-vf".to_string(),
        vf.to_string(),
        "-frames:v".to_string(),
        max_frames.to_string(),
        "-f".to_string(),
        "rawvideo".to_string(),
        "-pix_fmt".to_string(),
        "rgba".to_string(),
        "pipe:1".to_string(),
    ]
}

async fn normalize_motion_mp4(src: &Path, dst: &Path) -> bool {
    let mut tmp_guard = MotionTempFileGuard::new(unique_motion_tmp(dst, "remux.mp4"));
    let ffmpeg_bin = resolve_distro_binary("ffmpeg");
    let attempts = build_ffmpeg_mp4_normalize_attempts(src, tmp_guard.path());

    for args in attempts {
        let _ = tokio::fs::remove_file(tmp_guard.path()).await;
        let mut cmd = tokio::process::Command::new(&ffmpeg_bin);
        crate::config::configure_background_tokio_command(&mut cmd);
        cmd.args(&args)
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .kill_on_drop(true);
        let Ok(Ok(status)) = tokio::time::timeout(Duration::from_secs(12), cmd.status()).await
        else {
            continue;
        };
        let valid = status.success()
            && tokio::fs::metadata(tmp_guard.path())
                .await
                .map(|m| m.is_file() && m.len() >= MIN_VALID_MP4_BYTES)
                .unwrap_or(false);
        if valid && replace_motion_file(tmp_guard.path(), dst).await {
            tmp_guard.disarm();
            return true;
        }
    }

    false
}

async fn persist_motion_mp4(cache_path: &Path, bytes: &[u8]) {
    let mut raw_guard = MotionTempFileGuard::new(unique_motion_tmp(cache_path, "raw"));
    let raw_tmp_write = raw_guard.path().to_path_buf();
    let owned_bytes = bytes.to_vec();
    let wrote = tokio::task::spawn_blocking(move || {
        sonata_core::auth::write_private_file(&raw_tmp_write, &owned_bytes)
    })
    .await
    .is_ok_and(|res| res.is_ok());
    if !wrote {
        return;
    }
    if normalize_motion_mp4(raw_guard.path(), cache_path).await {
        return;
    }
    if !is_fragmented_mp4_header(&bytes[..bytes.len().min(65_536)])
        && replace_motion_file(raw_guard.path(), cache_path).await
    {
        raw_guard.disarm();
    }
}

async fn decode_mp4_via_ffmpeg_pipe(
    cache_path: &Path,
    max_dim: u32,
    target_fps: f32,
    max_frames: usize,
) -> Option<MotionCover> {
    let dim = max_dim.clamp(256, 768);
    let fps = target_fps.clamp(8.0, 24.0);
    let dur_secs = (max_frames as f32 / fps).clamp(2.0, 6.0);
    let vf = format!(
        "fps={fps:.2},scale={dim}:{dim}:force_original_aspect_ratio=increase:flags=lanczos,crop={dim}:{dim}"
    );
    let args = build_ffmpeg_mp4_decode_args(cache_path, dur_secs, max_frames, &vf);

    let ffmpeg_bin = resolve_distro_binary("ffmpeg");
    let mut cmd = tokio::process::Command::new(&ffmpeg_bin);
    crate::config::configure_background_tokio_command(&mut cmd);
    cmd.args(&args)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .kill_on_drop(true);

    let mut child = cmd.spawn().ok()?;
    let mut stdout = child.stdout.take()?;
    let frame_bytes = (dim as usize) * (dim as usize) * 4;
    let mut frames_rgba: Vec<Vec<u8>> = Vec::with_capacity(max_frames.min(144));

    let read_res = tokio::time::timeout(Duration::from_secs(12), async {
        while frames_rgba.len() < max_frames {
            let mut frame = vec![0u8; frame_bytes];
            match stdout.read_exact(&mut frame).await {
                Ok(_) => frames_rgba.push(frame),
                Err(_) => break,
            }
        }
        drop(stdout);
        child.wait().await
    })
    .await;

    let Ok(Ok(status)) = read_res else {
        let _ = child.kill().await;
        let _ = child.wait().await;
        return None;
    };
    if (!status.success() && frames_rgba.len() < max_frames) || frames_rgba.len() < 2 {
        return None;
    }

    Some(MotionCover {
        width: dim,
        height: dim,
        fps,
        frames_rgba,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ffmpeg_hls_attempts_pass_mp4_format_before_tmp_path_and_include_fallbacks() {
        let out = Path::new("/tmp/motion_abc.mp4.tmp");
        let attempts = build_ffmpeg_hls_remux_attempts("https://example.com/loop.m3u8", out);
        assert_eq!(attempts.len(), 4);

        for attempt in &attempts {
            let len = attempt.len();
            assert!(len >= 3);
            assert_eq!(attempt[len - 3], "-f");
            assert_eq!(attempt[len - 2], "mp4");
            assert_eq!(attempt[len - 1], out.to_string_lossy());
            let wl_pos = attempt
                .windows(2)
                .position(|w| w == ["-protocol_whitelist", FFMPEG_HLS_PROTOCOL_WHITELIST])
                .expect("protocol whitelist flag must be present");
            let input_pos = attempt
                .iter()
                .position(|arg| arg == "-i")
                .expect("-i flag must be present");
            assert!(wl_pos < input_pos);
        }

        assert!(attempts[0].windows(2).any(|w| w == ["-c:v", "libx264"]));
        assert!(attempts[0].windows(2).any(|w| w == ["-bf", "0"]));
        assert!(attempts[0].windows(2).any(|w| w == ["-g", "1"]));
        assert!(attempts[0].windows(2).any(|w| w == ["-pix_fmt", "yuv420p"]));
        assert!(attempts[0].windows(2).any(|w| w == ["-crf", "18"]));
        assert!(attempts[0].iter().any(|arg| arg.contains("scale=540:540:")));
        assert!(attempts[1].windows(2).any(|w| w == ["-c:v", "libopenh264"]));
        assert!(attempts[1].windows(2).any(|w| w == ["-pix_fmt", "yuv420p"]));
        assert!(attempts[2].windows(2).any(|w| w == ["-c:v", "mpeg4"]));
        assert!(attempts[3].windows(2).any(|w| w == ["-c:v", "copy"]));
        assert!(!attempts[3].iter().any(|arg| arg == "-vf"));
        for attempt in &attempts {
            assert!(attempt
                .windows(2)
                .any(|w| w == ["-metadata", "comment=sonata-loop-v3"]));
        }
    }

    #[test]
    fn fragmented_mp4_header_detection_distinguishes_fmp4_from_standard_mp4() {
        assert!(is_fragmented_mp4_header(
            b"\x00\x00\x00\x1cftypiso5\x00\x00\x00\x01isomiso5hlsf"
        ));
        assert!(is_fragmented_mp4_header(b"\x00\x00\x00\x18moof\x00\x00"));
        assert!(!is_fragmented_mp4_header(
            b"\x00\x00\x00\x20ftypisom\x00\x00\x02\x00isomiso2avc1moov"
        ));
        assert!(is_normalized_motion_mp4_header(
            b"\x00\x00\x00\x20ftypisom\x00\x00moov...sonata-loop-v3"
        ));
        assert!(!is_normalized_motion_mp4_header(
            b"\x00\x00\x00\x20ftypisom\x00\x00moov...sonata-loop-v2"
        ));
        assert!(!is_normalized_motion_mp4_header(
            b"\x00\x00\x00\x1cftypiso5hlsfsonata-loop-v3"
        ));
    }

    #[tokio::test]
    async fn transcode_hls_rejects_non_https_and_private_urls() {
        let dir = crate::downloads::test_support::TempTestDir::new("motion_ssrf");
        let out = dir.path().join("motion.mp4");
        for bad in [
            "http://example.com/loop.m3u8",
            "file:///etc/passwd",
            "https://127.0.0.1/loop.m3u8",
            "https://169.254.169.254/latest/meta-data",
            "https://192.168.1.50/loop.m3u8",
            "https://localhost/loop.m3u8",
        ] {
            assert!(
                transcode_hls_via_ffmpeg(bad, &out).await.is_none(),
                "expected `{bad}` to be rejected before ffmpeg"
            );
        }
    }

    #[test]
    fn ffmpeg_local_mp4_commands_restrict_protocol_whitelist_and_disable_drefs() {
        let src = Path::new("/tmp/raw.mp4");
        let tmp = Path::new("/tmp/norm.mp4.tmp");
        let normalize_attempts = build_ffmpeg_mp4_normalize_attempts(src, tmp);
        assert!(normalize_attempts[0]
            .windows(2)
            .any(|w| w == ["-crf", "18"]));
        assert!(normalize_attempts[0]
            .iter()
            .any(|arg| arg.contains("min(640,iw)")));
        for args in normalize_attempts {
            assert!(args
                .windows(2)
                .any(|w| w == ["-metadata", "comment=sonata-loop-v3"]));
            let wl_pos = args
                .windows(2)
                .position(|w| w == ["-protocol_whitelist", FFMPEG_LOCAL_MP4_PROTOCOL_WHITELIST])
                .expect("protocol whitelist present");
            let dref_pos = args
                .windows(2)
                .position(|w| w == ["-enable_drefs", "0"])
                .expect("-enable_drefs 0 present");
            let input_pos = args
                .iter()
                .position(|a| a == "-i")
                .expect("-i flag present");
            assert!(wl_pos < input_pos && dref_pos < input_pos);
        }

        let decode_args = build_ffmpeg_mp4_decode_args(src, 4.0, 48, "fps=12.00");
        assert!(
            decode_args.windows(2).any(|w| w == ["-frames:v", "48"]),
            "-frames:v limit must be passed to avoid SIGPIPE truncation"
        );
        let wl_pos = decode_args
            .windows(2)
            .position(|w| w == ["-protocol_whitelist", FFMPEG_LOCAL_MP4_PROTOCOL_WHITELIST])
            .expect("decode protocol whitelist present");
        let dref_pos = decode_args
            .windows(2)
            .position(|w| w == ["-enable_drefs", "0"])
            .expect("decode -enable_drefs 0 present");
        let input_pos = decode_args
            .iter()
            .position(|a| a == "-i")
            .expect("decode -i present");
        assert!(wl_pos < input_pos && dref_pos < input_pos);
    }

    #[tokio::test]
    async fn motion_cache_serves_positive_and_negative_hits_without_network() {
        let nanos = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map_or(0, |d| d.as_nanos());
        let dir = std::env::temp_dir().join(format!(
            "sonata_motion_cache_test_{}_{}",
            std::process::id(),
            nanos
        ));
        std::fs::create_dir_all(&dir).expect("create temp dir");
        let db = CacheDb::open_at(&dir.join("cache.db")).expect("temp cache db");
        let http = Client::builder().build().expect("http client");
        let track = Track {
            id: "test-motion-1".to_string(),
            title: "Test Motion Title".to_string(),
            artist: "Test Motion Artist".to_string(),
            album: "Test Motion Album".to_string(),
            duration_secs: Some(180),
            thumbnail_url: None,
            source: sonata_core::providers::ProviderSource::YouTubeMusic,
            audio_badge: None,
            set_video_id: None,
            liked: false,
            album_id: None,
            is_explicit: false,
        };
        let key = motion_cache_key_hex(&track);

        db.set_motion_cache(&key, None, 3600);
        assert_eq!(
            resolve_cached_or_remote_motion_url(&http, &track, Some(&db), &key).await,
            None
        );

        let media = sonata_core::motion::MotionMedia {
            url: "https://example.invalid/motion/loop.mp4".to_string(),
            fallback_url: None,
            portrait_url: None,
            kind: sonata_core::motion::MotionMediaKind::Mp4,
            source: sonata_core::motion::MotionMediaSource::Tidal,
        };
        db.set_motion_cache(&key, Some(&media), 3600);
        assert_eq!(
            resolve_cached_or_remote_motion_url(&http, &track, Some(&db), &key).await,
            Some("https://example.invalid/motion/loop.mp4".to_string())
        );

        let _ = std::fs::remove_dir_all(&dir);
    }
}
