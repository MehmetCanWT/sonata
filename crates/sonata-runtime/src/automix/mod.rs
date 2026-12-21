//! Linux ONNX Runtime inference backend, bounded `ffmpeg` PCM decoding, and Automix service.
//!
//! 1. **ONNX Runtime Backend**: `OrtAutomixBackend` dynamically probes `ORT_DYLIB_PATH`,
//!    executable-adjacent directories, standard OS library paths, browser-bundled fallbacks, and
//!    bare OS library names for `onnxruntime`, initializing a single process-wide `Environment`.
//! 2. **PCM Window Decode**: `decode_audio_window_ffmpeg` and `decode_audio_16k_mono_ffmpeg` spawn
//!    bounded `ffmpeg` pipelines using `resolve_distro_binary` and
//!    `configure_background_std_command` yielding mono 22.05 kHz (Cadence/Motif) or 16 kHz (Verse)
//!    `f32` PCM without wasteful stereo decoding overhead.
//! 3. **Service & Fallback**: `AutomixService` wraps `SonataModelsOwner` (`Motif v2`,
//!    `Cadence v1`, `Verse v1`) and `CacheDb`, saving both Cadence and Motif analyses keyed by
//!    `track_id` and `canonical_key`, and falling back seamlessly to `PlainCrossfadeFallback` when
//!    disabled, models are missing, or ONNX Runtime is unavailable.

use crate::config::{configure_background_std_command, resolve_distro_binary};
use crate::models::SonataModelsOwner;
use ort::environment::Environment;
use sonata_core::automix::dsp::{compute_rms_db, compute_sonata_mel_128, SONATA_MEL_SAMPLE_RATE};
use sonata_core::automix::{
    analyze_track_mel_with_cadence, cached_covers_window, cleanup_legacy_models,
    ensure_sonata_models_from_dir, inspect_sonata_models_status, merge_track_analyses,
    rebase_window_analysis, AutomixInferenceBackend, AutomixInferenceError, CadenceOutput,
    MotifAnalysis, SonataModelKind, SonataModelsStatus, TrackAnalysis, TransitionPlan,
    TransitionPlanner, TransitionPlannerInput, AUTOMIX_ANALYSIS_VERSION,
    AUTOMIX_DECODE_WINDOW_SECS, CADENCE_MODEL_FILENAME, MOTIF_MODEL_VERSION,
};
use sonata_core::cache::CacheDb;
use sonata_core::player::RepeatMode;
use sonata_core::providers::hifi::ResolvedStream;
use sonata_core::providers::Track;
use sonata_core::redaction::sensitive_text;
use sonata_core::stats::canonical_track_key;
use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, OnceLock};
use std::time::Duration;
use tokio::io::AsyncReadExt as _;

const FFMPEG_DECODE_TIMEOUT: Duration = Duration::from_secs(30);
// 45s * 22050 Hz * 1 channel * 4 bytes = ~3.97 MiB; cap at 12 MiB as a safety guard.
const MAX_FFMPEG_PCM_BYTES: usize = 12 * 1024 * 1024;
// 600s * 16000 Hz * 1 channel * 4 bytes = ~36.6 MiB; cap at 48 MiB for Verse alignment.
const MAX_VERSE_PCM_BYTES: usize = 48 * 1024 * 1024;
const MAX_FFMPEG_STDERR_BYTES: usize = 64 * 1024;
const MAX_AUTOMIX_HTTP_FETCH_BYTES: usize = 64 * 1024 * 1024;
static AUTOMIX_TMP_SEQ: AtomicU64 = AtomicU64::new(0);

struct AutomixTempFileGuard {
    path: PathBuf,
}

impl Drop for AutomixTempFileGuard {
    fn drop(&mut self) {
        let path = std::mem::take(&mut self.path);
        if path.as_os_str().is_empty() {
            return;
        }
        let _ = std::fs::remove_file(&path);
    }
}

fn shared_automix_stream_http_client() -> &'static reqwest::Client {
    static CLIENT: OnceLock<reqwest::Client> = OnceLock::new();
    CLIENT.get_or_init(|| {
        reqwest::Client::builder()
            .redirect(reqwest::redirect::Policy::none())
            .timeout(FFMPEG_DECODE_TIMEOUT)
            .connect_timeout(Duration::from_secs(6))
            .pool_max_idle_per_host(4)
            .pool_idle_timeout(Duration::from_secs(60))
            .build()
            .expect("failed building Automix HTTP client")
    })
}

async fn fetch_authenticated_stream_to_private_temp(
    url: &str,
    headers: &[(String, String)],
) -> Result<(PathBuf, AutomixTempFileGuard), String> {
    let trimmed = url.trim();
    if trimmed.starts_with("http://") {
        sonata_core::providers::servers::validate_url_transport(trimmed, true, !headers.is_empty())
            .await
            .map_err(|e| sensitive_text(&e.to_string()))?;
    }
    let client = shared_automix_stream_http_client();
    let mut req = client.get(trimmed);
    for (k, v) in headers {
        let key = k.trim();
        if key.is_empty() || key.contains(['\r', '\n', '\0']) || v.contains(['\r', '\n', '\0']) {
            return Err("invalid control character in HTTP header".to_string());
        }
        req = req.header(key, v.as_str());
    }
    let mut resp = req
        .send()
        .await
        .map_err(|err| sensitive_text(&format!("Automix stream HTTP request failed: {err}")))?;
    if !resp.status().is_success() {
        return Err(format!("Automix stream HTTP {}", resp.status()));
    }
    if resp
        .content_length()
        .is_some_and(|len| len > MAX_AUTOMIX_HTTP_FETCH_BYTES as u64)
    {
        return Err("Automix stream exceeded size limit".to_string());
    }

    let tmp_dir = crate::config::AppConfig::cache_dir().join("automix_tmp");
    let dir_clone = tmp_dir.clone();
    tokio::task::spawn_blocking(move || sonata_core::auth::ensure_private_dir(&dir_clone))
        .await
        .map_err(|err| format!("Automix temp dir task failed: {err}"))?
        .map_err(|err| format!("Automix temp dir creation failed: {err}"))?;
    let seq = AUTOMIX_TMP_SEQ.fetch_add(1, Ordering::Relaxed);
    let tmp_path = tmp_dir.join(format!("stream-{}-{seq}.bin", std::process::id()));
    let guard = AutomixTempFileGuard {
        path: tmp_path.clone(),
    };
    let open_path = tmp_path.clone();
    let std_file =
        tokio::task::spawn_blocking(move || sonata_core::auth::create_private_file(&open_path))
            .await
            .map_err(|err| format!("Automix temp file task failed: {err}"))?
            .map_err(|err| format!("Automix temp file creation failed: {err}"))?;
    let mut file = tokio::fs::File::from_std(std_file);
    let mut written = 0usize;
    while let Some(chunk) = resp
        .chunk()
        .await
        .map_err(|err| sensitive_text(&format!("Automix stream read failed: {err}")))?
    {
        written = written.saturating_add(chunk.len());
        if written > MAX_AUTOMIX_HTTP_FETCH_BYTES {
            return Err("Automix stream exceeded size limit".to_string());
        }
        tokio::io::AsyncWriteExt::write_all(&mut file, &chunk)
            .await
            .map_err(|err| format!("Automix temp write failed: {err}"))?;
    }
    tokio::io::AsyncWriteExt::flush(&mut file)
        .await
        .map_err(|err| format!("Automix temp flush failed: {err}"))?;
    Ok((tmp_path, guard))
}

pub(crate) struct OrtRuntimeHandle {
    pub(crate) env: Environment,
}

static ORT_RUNTIME: OnceLock<Result<OrtRuntimeHandle, String>> = OnceLock::new();

/// Decoded bounded mono 22.05 kHz PCM window ready for Sonata Cadence v1 & Motif v2 inference.
#[derive(Debug, Clone, PartialEq)]
pub struct DecodedAudioWindow {
    pub mono_22050: Vec<f32>,
    pub window_start_secs: f64,
    pub window_duration_secs: f64,
}

/// Platform-specific candidate library names for dynamic ONNX Runtime loading.
pub fn platform_ort_dylib_names() -> &'static [&'static str] {
    #[cfg(target_os = "linux")]
    {
        &["libonnxruntime.so", "libonnxruntime.so.1"]
    }
    #[cfg(target_os = "macos")]
    {
        &["libonnxruntime.dylib"]
    }
    #[cfg(target_os = "windows")]
    {
        &["onnxruntime.dll"]
    }
    #[cfg(not(any(target_os = "linux", target_os = "macos", target_os = "windows")))]
    {
        &["libonnxruntime.so"]
    }
}

/// Collects candidate ONNX Runtime dynamic library paths in priority order without panicking.
pub fn candidate_ort_dylib_paths() -> Vec<PathBuf> {
    let mut candidates = Vec::new();

    if let Some(raw) = std::env::var_os("ORT_DYLIB_PATH") {
        if !raw.is_empty() {
            candidates.push(PathBuf::from(raw));
        }
    }

    let names = platform_ort_dylib_names();
    if let Ok(exe) = std::env::current_exe() {
        if let Some(exe_dir) = exe.parent() {
            for name in names {
                let sibling = exe_dir.join(name);
                if sibling.is_file() {
                    candidates.push(sibling);
                }
                let in_lib = exe_dir.join("lib").join(name);
                if in_lib.is_file() {
                    candidates.push(in_lib);
                }
                let in_bin = exe_dir.join("binaries").join(name);
                if in_bin.is_file() {
                    candidates.push(in_bin);
                }
            }
        }
    }

    #[cfg(target_os = "linux")]
    {
        for dir in [
            "/usr/local/lib",
            "/usr/lib",
            "/usr/lib64",
            "/usr/lib/x86_64-linux-gnu",
            "/usr/lib/aarch64-linux-gnu",
        ] {
            for name in names {
                let p = Path::new(dir).join(name);
                if p.is_file() {
                    candidates.push(p);
                }
            }
        }
    }

    #[cfg(target_os = "macos")]
    {
        for dir in ["/opt/homebrew/lib", "/usr/local/lib"] {
            for name in names {
                let p = Path::new(dir).join(name);
                if p.is_file() {
                    candidates.push(p);
                }
            }
        }
    }

    for name in names {
        candidates.push(PathBuf::from(name));
    }

    // Lowest-priority browser-bundled fallbacks on Linux desktops without system onnxruntime.
    #[cfg(target_os = "linux")]
    {
        for path in [
            "/opt/zen-browser-bin/libonnxruntime.so",
            "/usr/lib/firefox/libonnxruntime.so",
        ] {
            let p = PathBuf::from(path);
            if p.is_file() {
                candidates.push(p);
            }
        }
    }

    candidates
}

pub(crate) fn ensure_ort_runtime() -> Result<&'static OrtRuntimeHandle, String> {
    let result = ORT_RUNTIME.get_or_init(|| {
        let mut errors = Vec::new();
        for candidate in candidate_ort_dylib_paths() {
            if candidate.components().count() > 1 && !candidate.is_file() {
                continue;
            }
            match ort::init_from(&candidate) {
                Ok(builder) => match builder
                    .with_name("sonata-models")
                    .with_telemetry(false)
                    .build()
                {
                    Ok(env) => {
                        return Ok(OrtRuntimeHandle { env });
                    }
                    Err(err) => {
                        errors.push(format!("{}: {err}", candidate.display()));
                    }
                },
                Err(err) => {
                    errors.push(format!("{}: {err}", candidate.display()));
                }
            }
        }
        let summary = if errors.is_empty() {
            "no ONNX Runtime dynamic library candidates found".to_string()
        } else {
            errors.into_iter().take(4).collect::<Vec<_>>().join("; ")
        };
        Err(sensitive_text(&format!(
            "ONNX Runtime dynamic library unavailable ({summary})"
        )))
    });

    result.as_ref().map_err(Clone::clone)
}

/// Locates bundled Sonata ONNX model directory (`SONATA_MODELS_DIR`, executable-adjacent paths,
/// or development workspace `assets/models` fallback).
pub fn resolve_bundled_models_dir() -> Option<PathBuf> {
    if let Some(raw) = std::env::var_os("SONATA_MODELS_DIR") {
        let p = PathBuf::from(raw);
        if p.is_dir() && p.join(CADENCE_MODEL_FILENAME).is_file() {
            return Some(p);
        }
    }
    if let Ok(exe) = std::env::current_exe() {
        if let Some(exe_dir) = exe.parent() {
            for rel in ["models", "resources/models", "../share/sonata/models"] {
                let candidate = exe_dir.join(rel);
                if candidate.is_dir() && candidate.join(CADENCE_MODEL_FILENAME).is_file() {
                    return Some(candidate);
                }
            }
        }
    }
    let manifest_dir = PathBuf::from(env!("CARGO_MANIFEST_DIR"));
    let candidate = manifest_dir.join("../sonata-gpui/assets/models");
    if candidate.is_dir() && candidate.join(CADENCE_MODEL_FILENAME).is_file() {
        return Some(candidate);
    }
    None
}

/// ONNX Runtime inference backend strictly backed by [`SonataModelsOwner`] (`Cadence v1`).
#[derive(Clone)]
pub struct OrtAutomixBackend {
    models_dir: PathBuf,
    owner: SonataModelsOwner,
}

impl std::fmt::Debug for OrtAutomixBackend {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("OrtAutomixBackend")
            .field("models_dir", &self.models_dir)
            .finish()
    }
}

impl OrtAutomixBackend {
    /// Creates a backend bound to `models_dir` (`CorePaths::automix_models_dir()`).
    pub fn new(models_dir: PathBuf) -> Self {
        let owner = SonataModelsOwner::new(&models_dir);
        Self { models_dir, owner }
    }

    /// Returns the shared [`SonataModelsOwner`] for Motif/Cadence/Verse inference.
    pub fn owner(&self) -> &SonataModelsOwner {
        &self.owner
    }

    /// Returns the configured model directory.
    pub fn models_dir(&self) -> &Path {
        &self.models_dir
    }

    /// Returns `true` when Sonata Cadence v1 is installed locally.
    pub fn models_ready(&self) -> bool {
        self.models_dir.join(CADENCE_MODEL_FILENAME).is_file()
    }
}

impl AutomixInferenceBackend for OrtAutomixBackend {
    fn is_available(&self) -> bool {
        self.models_ready() && ensure_ort_runtime().is_ok()
    }

    fn run_cadence(
        &self,
        mel: &[f32],
        frames: usize,
        n_mels: usize,
    ) -> Result<CadenceOutput, AutomixInferenceError> {
        let expected_len = frames.saturating_mul(n_mels);
        if frames == 0 || n_mels != 128 || mel.len() != expected_len {
            return Err(AutomixInferenceError::invalid_input(format!(
                "cadence mel length {} does not match [1, {frames}, {n_mels}]",
                mel.len()
            )));
        }
        if !self.models_ready() {
            return Err(AutomixInferenceError::unavailable(
                "sonata_cadence_v2_fp16.onnx is not installed",
            ));
        }
        self.owner
            .infer_cadence(mel, frames)
            .map_err(|err| AutomixInferenceError::inference_failed("cadence", err.to_string()))
    }
}

async fn decode_mono_pcm_ffmpeg(
    url: &str,
    headers: &[(String, String)],
    sample_rate: u32,
    start_secs: f64,
    duration_secs: f64,
    max_pcm_bytes: usize,
    label: &str,
) -> Result<Vec<f32>, String> {
    let trimmed = url.trim();
    if trimmed.is_empty() {
        return Err(format!("empty stream URL for {label} decode"));
    }
    let is_http = trimmed.starts_with("http://") || trimmed.starts_with("https://");
    let validated_headers = format_ffmpeg_headers(headers)?;
    let mut _temp_guard: Option<AutomixTempFileGuard> = None;
    let (effective_input, protocol_whitelist) = if is_http && validated_headers.is_some() {
        let (tmp_path, guard) =
            fetch_authenticated_stream_to_private_temp(trimmed, headers).await?;
        _temp_guard = Some(guard);
        (tmp_path.to_string_lossy().into_owned(), "file,pipe")
    } else if is_http {
        let wl = if trimmed.starts_with("http://") {
            sonata_core::providers::servers::validate_url_transport(trimmed, true, false)
                .await
                .map_err(|e| sensitive_text(&e.to_string()))?;
            "http,https,tls,tcp"
        } else {
            "https,tls,tcp"
        };
        (trimmed.to_string(), wl)
    } else {
        (trimmed.to_string(), "file,pipe")
    };

    let ffmpeg_bin = resolve_distro_binary("ffmpeg");
    let mut std_cmd = std::process::Command::new(&ffmpeg_bin);
    configure_background_std_command(&mut std_cmd);
    std_cmd.args([
        "-hide_banner",
        "-loglevel",
        "error",
        "-nostdin",
        "-enable_drefs",
        "0",
        "-protocol_whitelist",
        protocol_whitelist,
    ]);
    if start_secs >= 0.05 {
        std_cmd.arg("-ss").arg(format!("{start_secs:.3}"));
    }
    let input_arg = if !effective_input.contains("://") && effective_input.starts_with('-') {
        format!("./{effective_input}")
    } else {
        effective_input
    };
    let rate_str = sample_rate.to_string();
    std_cmd
        .arg("-i")
        .arg(input_arg)
        .arg("-t")
        .arg(format!("{duration_secs:.3}"))
        .args([
            "-vn", "-sn", "-dn", "-ac", "1", "-ar", &rate_str, "-f", "f32le", "pipe:1",
        ])
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());

    let mut cmd = tokio::process::Command::from(std_cmd);
    cmd.kill_on_drop(true);
    let mut child = cmd
        .spawn()
        .map_err(|err| sensitive_text(&format!("failed to spawn ffmpeg ({ffmpeg_bin}): {err}")))?;
    let stdout = child
        .stdout
        .take()
        .ok_or_else(|| "ffmpeg stdout unavailable".to_string())?;
    let stderr = child
        .stderr
        .take()
        .ok_or_else(|| "ffmpeg stderr unavailable".to_string())?;

    let decode_fut = async {
        let mut stdout_buf = Vec::new();
        let mut stderr_buf = Vec::new();
        let out_fut = async {
            let mut reader = stdout.take(max_pcm_bytes as u64);
            let res = reader.read_to_end(&mut stdout_buf).await;
            drop(reader);
            res
        };
        let err_fut = async {
            let mut reader = stderr.take(MAX_FFMPEG_STDERR_BYTES as u64);
            let res = reader.read_to_end(&mut stderr_buf).await;
            drop(reader);
            res
        };
        let (out_res, _err_res, status_res) = tokio::join!(out_fut, err_fut, child.wait());
        out_res.map_err(|err| sensitive_text(&format!("ffmpeg stdout error: {err}")))?;
        let status =
            status_res.map_err(|err| sensitive_text(&format!("ffmpeg wait error: {err}")))?;
        if !status.success() {
            return Err(sensitive_text(&format!(
                "ffmpeg {label} PCM decode failed ({status}): {}",
                String::from_utf8_lossy(&stderr_buf).trim()
            )));
        }
        Ok(stdout_buf)
    };
    let stdout_bytes = tokio::time::timeout(FFMPEG_DECODE_TIMEOUT, decode_fut)
        .await
        .map_err(|_| format!("ffmpeg {label} PCM decode timed out"))??;
    let aligned_len = (stdout_bytes.len().min(max_pcm_bytes) / 4) * 4;
    if aligned_len == 0 {
        return Err(format!(
            "ffmpeg returned zero audio frames for {label} decode"
        ));
    }
    let mut mono = Vec::with_capacity(aligned_len / 4);
    let (chunks, _) = stdout_bytes[..aligned_len].as_chunks::<4>();
    for &chunk in chunks {
        let s = f32::from_le_bytes(chunk);
        mono.push(if s.is_finite() { s } else { 0.0 });
    }
    Ok(mono)
}

/// Decodes a bounded mono 16 kHz `f32` PCM clip via `ffmpeg` for Sonata Verse v1 lyric alignment.
pub async fn decode_audio_16k_mono_ffmpeg(
    url: &str,
    headers: &[(String, String)],
    max_secs: f64,
) -> Result<Vec<f32>, String> {
    let window_secs = if max_secs.is_finite() && max_secs > 0.0 {
        max_secs.clamp(1.0, 600.0)
    } else {
        60.0
    };
    decode_mono_pcm_ffmpeg(
        url,
        headers,
        16_000,
        0.0,
        window_secs,
        MAX_VERSE_PCM_BYTES,
        "Verse",
    )
    .await
}

#[allow(clippy::too_many_arguments)]
fn run_window_models_once<F>(
    track_id: &str,
    canonical_key: &str,
    mono: &[f32],
    window_duration_secs: f64,
    need_motif: bool,
    need_cadence: bool,
    cache_db: Option<&CacheDb>,
    backend: &dyn AutomixInferenceBackend,
    infer_motif: F,
) -> Option<TrackAnalysis>
where
    F: FnOnce(&[f32], usize) -> Result<MotifAnalysis, String>,
{
    let (mel, frames) = compute_sonata_mel_128(mono);
    if frames == 0 {
        return None;
    }
    if need_motif {
        match infer_motif(&mel, frames) {
            Ok(motif) => {
                if let Some(db) = cache_db {
                    db.set_motif_analysis_with_key(track_id, canonical_key, &motif);
                }
            }
            Err(err) => {
                tracing::debug!(
                    event = "motif_inference_skipped",
                    track_id = %track_id,
                    error = %err,
                    "motif ONNX inference failed; continuing without aborting cadence"
                );
            }
        }
    }
    if !need_cadence {
        return None;
    }
    let loudness_rms_db = compute_rms_db(mono);
    match analyze_track_mel_with_cadence(
        track_id,
        mono,
        &mel,
        frames,
        window_duration_secs,
        loudness_rms_db,
        backend,
    ) {
        Ok(raw) => Some(raw),
        Err(err) => {
            tracing::debug!(
                event = "automix_inference_skipped",
                track_id = %track_id,
                error = %err,
                "automix ONNX inference unavailable or failed; falling back"
            );
            None
        }
    }
}

/// Computes the bounded (`<= 45s`) `(window_start_secs, window_duration_secs)` for intro or outro
/// track analysis.
pub fn compute_analysis_window(duration_secs: f64, is_outro: bool) -> (f64, f64) {
    if !duration_secs.is_finite() || duration_secs <= 0.0 {
        return (0.0, AUTOMIX_DECODE_WINDOW_SECS);
    }
    let window_secs = duration_secs.clamp(1.0, AUTOMIX_DECODE_WINDOW_SECS);
    if is_outro {
        ((duration_secs - window_secs).max(0.0), window_secs)
    } else {
        (0.0, window_secs)
    }
}

fn format_ffmpeg_headers(headers: &[(String, String)]) -> Result<Option<String>, String> {
    if headers.is_empty() {
        return Ok(None);
    }
    let mut formatted = String::new();
    for (k, v) in headers {
        let key = k.trim();
        if key.is_empty() {
            continue;
        }
        if key.contains(['\r', '\n', '\0']) || v.contains(['\r', '\n', '\0']) {
            return Err("invalid control character in HTTP header".to_string());
        }
        formatted.push_str(key);
        formatted.push_str(": ");
        formatted.push_str(v);
        formatted.push_str("\r\n");
    }
    if formatted.is_empty() {
        Ok(None)
    } else {
        Ok(Some(formatted))
    }
}

/// Decodes a bounded (`<= 45s`) mono 22.05 kHz audio window from a local path or stream URL via
/// `ffmpeg` for Sonata Cadence v1 and Motif v2 inference.
pub async fn decode_audio_window_ffmpeg(
    url: &str,
    headers: &[(String, String)],
    is_outro: bool,
    duration_secs: f64,
) -> Result<DecodedAudioWindow, String> {
    let (window_start_secs, window_duration_secs) =
        compute_analysis_window(duration_secs, is_outro);
    let mono_22050 = decode_mono_pcm_ffmpeg(
        url,
        headers,
        SONATA_MEL_SAMPLE_RATE,
        window_start_secs,
        window_duration_secs,
        MAX_FFMPEG_PCM_BYTES,
        "Automix",
    )
    .await?;
    let actual_duration_secs = mono_22050.len() as f64 / f64::from(SONATA_MEL_SAMPLE_RATE);
    Ok(DecodedAudioWindow {
        mono_22050,
        window_start_secs,
        window_duration_secs: actual_duration_secs,
    })
}

/// High-level Linux Sonata Models coordinator wrapping `CacheDb`, `SonataModelsOwner`, and
/// `TransitionPlanner`.
#[derive(Clone)]
pub struct AutomixService {
    models_dir: PathBuf,
    owner: SonataModelsOwner,
    cache_db: Option<CacheDb>,
    backend: Arc<dyn AutomixInferenceBackend>,
}

impl std::fmt::Debug for AutomixService {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("AutomixService")
            .field("models_dir", &self.models_dir)
            .field("has_cache", &self.cache_db.is_some())
            .field("available", &self.is_available())
            .finish()
    }
}

impl AutomixService {
    /// Creates an Automix service backed strictly by [`SonataModelsOwner`] and `CacheDb`.
    /// Cleans up legacy model files and syncs bundled Sonata models when found.
    pub fn new(models_dir: PathBuf, cache_db: Option<CacheDb>) -> Self {
        let _ = cleanup_legacy_models(&models_dir);
        let effective_dir = if let Some(bundled) = resolve_bundled_models_dir() {
            match ensure_sonata_models_from_dir(&bundled, &models_dir) {
                Ok(status) if status.models.iter().any(|m| m.verified) => models_dir.clone(),
                Ok(_) => {
                    if inspect_sonata_models_status(&bundled, false)
                        .models
                        .iter()
                        .any(|m| m.verified)
                    {
                        bundled
                    } else {
                        models_dir.clone()
                    }
                }
                Err(_) => bundled,
            }
        } else {
            models_dir.clone()
        };
        let backend_impl = OrtAutomixBackend::new(effective_dir.clone());
        let owner = backend_impl.owner().clone();
        let backend = Arc::new(backend_impl);
        Self {
            models_dir: effective_dir,
            owner,
            cache_db,
            backend,
        }
    }

    /// Creates an Automix service with an injected [`AutomixInferenceBackend`] (useful for tests).
    pub fn with_backend(
        models_dir: PathBuf,
        cache_db: Option<CacheDb>,
        backend: Arc<dyn AutomixInferenceBackend>,
    ) -> Self {
        let owner = SonataModelsOwner::new(&models_dir);
        Self {
            models_dir,
            owner,
            cache_db,
            backend,
        }
    }

    /// Returns the directory storing Sonata ONNX models.
    pub fn models_dir(&self) -> &Path {
        &self.models_dir
    }

    /// Returns the shared [`SonataModelsOwner`] (`Motif v2`, `Cadence v1`, `Verse v1`).
    pub fn owner(&self) -> &SonataModelsOwner {
        &self.owner
    }

    /// Returns `true` when Cadence v1 and ONNX Runtime are ready.
    pub fn is_available(&self) -> bool {
        self.backend.is_available()
    }

    /// Returns verification status for all three Sonata ONNX models (`Motif v2`, `Cadence v1`, `Verse v1`).
    pub fn models_status(&self) -> SonataModelsStatus {
        inspect_sonata_models_status(&self.models_dir, false)
    }

    /// Returns cached analysis counts as `(motif_count, cadence_count, verse_count)`.
    pub fn cached_analysis_counts(&self) -> (u64, u64, u64) {
        self.cache_db
            .as_ref()
            .map(CacheDb::count_model_analyses)
            .unwrap_or((0, 0, 0))
    }

    /// Reads a cached `TrackAnalysis` from SQLite on a blocking worker thread.
    pub async fn get_cached_analysis(&self, track_id: &str) -> Option<TrackAnalysis> {
        let db = self.cache_db.clone()?;
        let id = track_id.to_string();
        tokio::task::spawn_blocking(move || db.get_track_analysis(&id))
            .await
            .ok()
            .flatten()
    }

    /// Persists a `TrackAnalysis` to SQLite on a blocking worker thread.
    pub async fn save_analysis(&self, analysis: TrackAnalysis) {
        self.save_analysis_with_key(analysis, String::new()).await;
    }

    /// Persists a `TrackAnalysis` with normalized `canonical_key` to SQLite.
    pub async fn save_analysis_with_key(&self, analysis: TrackAnalysis, canonical_key: String) {
        let Some(db) = self.cache_db.clone() else {
            return;
        };
        let _ = tokio::task::spawn_blocking(move || {
            db.set_track_analysis_with_key(&analysis, &canonical_key);
        })
        .await;
    }

    /// Retrieves cached analysis or decodes a bounded `<= 45s` mono 22.05 kHz window and runs
    /// Sonata Cadence v1 (plus Motif v2 when `motif_enabled` is true).
    pub async fn analyze_or_load_track(
        &self,
        track_id: &str,
        stream: &ResolvedStream,
        is_outro: bool,
        duration_secs: f64,
    ) -> Option<TrackAnalysis> {
        self.analyze_or_load_track_with_motif(track_id, "", stream, is_outro, duration_secs, false)
            .await
    }

    /// Retrieves cached analysis or decodes a bounded mono 22.05 kHz window, runs Cadence v1,
    /// and optionally runs Motif v2 (persisting both with `canonical_key`).
    pub async fn analyze_or_load_track_with_motif(
        &self,
        track_id: &str,
        canonical_key: &str,
        stream: &ResolvedStream,
        is_outro: bool,
        duration_secs: f64,
        motif_enabled: bool,
    ) -> Option<TrackAnalysis> {
        let cached = self.get_cached_analysis(track_id).await;
        let cadence_cached = cached
            .as_ref()
            .is_some_and(|existing| cached_covers_window(existing, is_outro, duration_secs));
        let need_motif = if motif_enabled && self.owner.is_model_available(SonataModelKind::Motif) {
            if let Some(db) = self.cache_db.clone() {
                let id = track_id.to_string();
                tokio::task::spawn_blocking(move || {
                    db.get_motif_analysis(&id)
                        .is_none_or(|m| m.model_version != MOTIF_MODEL_VERSION)
                })
                .await
                .unwrap_or(false)
            } else {
                false
            }
        } else {
            false
        };
        let need_cadence = !cadence_cached && self.backend.is_available();

        if !need_motif && !need_cadence {
            return cached;
        }

        let window =
            match decode_audio_window_ffmpeg(&stream.url, &stream.headers, is_outro, duration_secs)
                .await
            {
                Ok(w) => w,
                Err(err) => {
                    tracing::debug!(
                        event = "automix_decode_skipped",
                        track_id = %track_id,
                        error = %err,
                        "automix PCM window decode failed; falling back"
                    );
                    return cached;
                }
            };

        let backend = Arc::clone(&self.backend);
        let owner = self.owner.clone();
        let cache_db = self.cache_db.clone();
        let id = track_id.to_string();
        let canon = canonical_key.to_string();
        let window_start = window.window_start_secs;
        let window_duration = window.window_duration_secs;
        let full_duration = if duration_secs.is_finite() && duration_secs > 0.0 {
            duration_secs
        } else {
            window_duration
        };
        let mono = window.mono_22050;

        let cadence_result = tokio::task::spawn_blocking(move || {
            run_window_models_once(
                &id,
                &canon,
                &mono,
                window_duration,
                need_motif,
                need_cadence,
                cache_db.as_ref(),
                backend.as_ref(),
                |mel, frames| {
                    owner
                        .infer_motif(mel, frames)
                        .map_err(|err| err.to_string())
                },
            )
        })
        .await
        .ok()
        .flatten();

        let Some(raw) = cadence_result else {
            return cached;
        };
        let analysis = rebase_window_analysis(raw, window_start, full_duration);

        let final_analysis = match cached {
            Some(existing) if existing.analysis_version == AUTOMIX_ANALYSIS_VERSION => {
                merge_track_analyses(existing, analysis, is_outro)
            }
            _ => analysis,
        };
        self.save_analysis_with_key(final_analysis.clone(), canonical_key.to_string())
            .await;
        Some(final_analysis)
    }

    /// Computes a [`TransitionPlan`] using cached or newly inferred track analyses, falling back
    /// seamlessly to `PlainCrossfadeFallback` when disabled, missing models, or missing `ort` dylib.
    #[allow(clippy::too_many_arguments)]
    pub async fn plan_transition(
        &self,
        automix_enabled: bool,
        motif_enabled: bool,
        configured_crossfade_secs: u8,
        video_mode: bool,
        audio_exclusive: bool,
        repeat: RepeatMode,
        shuffle: bool,
        current_index: Option<usize>,
        next_index: Option<usize>,
        current_track: Option<&Track>,
        next_track: Option<&Track>,
        outgoing_duration_secs: f64,
        outgoing_stream: Option<&ResolvedStream>,
        incoming_stream: Option<&ResolvedStream>,
    ) -> TransitionPlan {
        let mut outgoing_analysis = None;
        let mut incoming_analysis = None;

        if automix_enabled {
            if let Some(cur) = current_track {
                let canon = canonical_track_key(&cur.title, &cur.artist);
                outgoing_analysis = if let Some(stream) = outgoing_stream {
                    let cached = self.get_cached_analysis(&cur.id).await;
                    if cached
                        .as_ref()
                        .is_some_and(|c| cached_covers_window(c, true, outgoing_duration_secs))
                    {
                        if motif_enabled && self.owner.is_model_available(SonataModelKind::Motif) {
                            let svc = self.clone();
                            let tid = cur.id.clone();
                            let s = stream.clone();
                            tokio::spawn(async move {
                                let _ = svc
                                    .analyze_or_load_track_with_motif(
                                        &tid,
                                        &canon,
                                        &s,
                                        true,
                                        outgoing_duration_secs,
                                        true,
                                    )
                                    .await;
                            });
                        }
                        cached
                    } else {
                        self.analyze_or_load_track_with_motif(
                            &cur.id,
                            &canon,
                            stream,
                            true,
                            outgoing_duration_secs,
                            motif_enabled,
                        )
                        .await
                    }
                } else {
                    self.get_cached_analysis(&cur.id).await
                };
            }
            if let Some(nxt) = next_track {
                let canon = canonical_track_key(&nxt.title, &nxt.artist);
                let in_dur = nxt.duration_secs.map(|d| d as f64).unwrap_or(0.0);
                incoming_analysis = if let Some(stream) = incoming_stream {
                    let cached = self.get_cached_analysis(&nxt.id).await;
                    if cached
                        .as_ref()
                        .is_some_and(|c| cached_covers_window(c, false, in_dur))
                    {
                        if motif_enabled && self.owner.is_model_available(SonataModelKind::Motif) {
                            let svc = self.clone();
                            let tid = nxt.id.clone();
                            let s = stream.clone();
                            tokio::spawn(async move {
                                let _ = svc
                                    .analyze_or_load_track_with_motif(
                                        &tid, &canon, &s, false, in_dur, true,
                                    )
                                    .await;
                            });
                        }
                        cached
                    } else {
                        self.analyze_or_load_track_with_motif(
                            &nxt.id,
                            &canon,
                            stream,
                            false,
                            in_dur,
                            motif_enabled,
                        )
                        .await
                    }
                } else {
                    self.get_cached_analysis(&nxt.id).await
                };
            }
        }

        let incoming_duration_secs = next_track
            .and_then(|t| t.duration_secs.map(|d| d as f64))
            .or_else(|| incoming_analysis.as_ref().map(|a| a.duration_secs));

        TransitionPlanner::plan(&TransitionPlannerInput {
            automix_enabled,
            configured_crossfade_secs,
            video_mode,
            audio_exclusive,
            repeat,
            shuffle,
            current_index,
            next_index,
            current_track,
            next_track,
            outgoing_duration_secs,
            incoming_duration_secs,
            outgoing_analysis: outgoing_analysis.as_ref(),
            incoming_analysis: incoming_analysis.as_ref(),
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use sonata_core::automix::TransitionKind;
    use sonata_core::providers::ProviderSource;
    use std::sync::atomic::AtomicU64;

    static TEST_SEQ: AtomicU64 = AtomicU64::new(0);

    fn temp_automix_dir(tag: &str) -> PathBuf {
        let seq = TEST_SEQ.fetch_add(1, Ordering::Relaxed);
        let dir = std::env::temp_dir().join(format!(
            "sonata_rt_automix_{tag}_{}_{}",
            std::process::id(),
            seq
        ));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).expect("create temp dir");
        dir
    }

    fn test_track(id: &str, album: &str) -> Track {
        Track {
            id: id.to_string(),
            title: format!("Title {id}"),
            artist: "Test Artist".to_string(),
            album: album.to_string(),
            duration_secs: Some(180),
            thumbnail_url: None,
            source: ProviderSource::YouTubeMusic,
            audio_badge: None,
            set_video_id: None,
            liked: false,
            album_id: None,
            is_explicit: false,
        }
    }

    fn synthetic_analysis(id: &str, bpm: f64) -> TrackAnalysis {
        let step = 60.0 / bpm;
        let mut beats = Vec::new();
        let mut downbeats = Vec::new();
        let mut t = 0.0;
        let mut i = 0usize;
        while t < 180.0 {
            beats.push(t);
            if i.is_multiple_of(4) {
                downbeats.push(t);
            }
            t += step;
            i += 1;
        }
        TrackAnalysis {
            track_id: id.to_string(),
            analysis_version: AUTOMIX_ANALYSIS_VERSION,
            duration_secs: 180.0,
            bpm: Some(bpm),
            beats,
            downbeats,
            vocal_activity: vec![0.1; 180],
            intro_end_secs: Some(12.0),
            outro_start_secs: Some(160.0),
            loudness_rms_db: -11.0,
            camelot_key: Some("8A".to_string()),
            model_version: Some(1),
            analyzed_at: 1_700_000_000,
        }
    }

    #[test]
    fn ort_backend_returns_unavailable_without_panic_when_models_missing() {
        let dir = temp_automix_dir("missing_models");
        let backend = OrtAutomixBackend::new(dir.clone());
        assert!(!backend.models_ready());
        assert!(!backend.is_available());

        let mel = vec![0.0f32; 10 * 128];
        let err = backend
            .run_cadence(&mel, 10, 128)
            .expect_err("missing model must return error without panicking");
        assert!(matches!(err, AutomixInferenceError::Unavailable { .. }));

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn compute_analysis_window_bounds_intro_and_outro_to_45s() {
        assert_eq!(compute_analysis_window(180.0, false), (0.0, 45.0));
        assert_eq!(compute_analysis_window(180.0, true), (135.0, 45.0));
        assert_eq!(compute_analysis_window(30.0, false), (0.0, 30.0));
        assert_eq!(compute_analysis_window(30.0, true), (0.0, 30.0));
        assert_eq!(compute_analysis_window(0.0, true), (0.0, 45.0));
    }

    #[tokio::test]
    async fn automix_service_plans_beat_aligned_from_cache_and_falls_back_gracefully() {
        let dir = temp_automix_dir("service_plan");
        let db = CacheDb::open_at(&dir.join("cache.db")).expect("open cache db");
        let service = AutomixService::new(dir.join("models"), Some(db.clone()));

        let t1 = test_track("test-track-1", "Album One");
        let t2 = test_track("test-track-2", "Album Two");

        let missing_plan = service
            .plan_transition(
                true,
                true,
                8,
                false,
                false,
                RepeatMode::Off,
                false,
                Some(0),
                Some(1),
                Some(&t1),
                Some(&t2),
                180.0,
                None,
                None,
            )
            .await;
        assert_eq!(missing_plan.kind, TransitionKind::PlainCrossfadeFallback);
        assert_eq!(missing_plan.reason, "missing_track_analysis");

        service
            .save_analysis(synthetic_analysis(&t1.id, 120.0))
            .await;
        service
            .save_analysis(synthetic_analysis(&t2.id, 124.0))
            .await;

        let beat_plan = service
            .plan_transition(
                true,
                true,
                8,
                false,
                false,
                RepeatMode::Off,
                false,
                Some(0),
                Some(1),
                Some(&t1),
                Some(&t2),
                180.0,
                None,
                None,
            )
            .await;
        assert_eq!(beat_plan.kind, TransitionKind::BeatAlignedCrossfade);
        assert!(beat_plan.out_cue_secs >= 140.0 && beat_plan.out_cue_secs < 180.0);
        assert!((beat_plan.overlap_secs - 8.0).abs() < 1e-6);

        let disabled_plan = service
            .plan_transition(
                false,
                false,
                8,
                false,
                false,
                RepeatMode::Off,
                false,
                Some(0),
                Some(1),
                Some(&t1),
                Some(&t2),
                180.0,
                None,
                None,
            )
            .await;
        assert_eq!(disabled_plan.kind, TransitionKind::PlainCrossfadeFallback);
        assert_eq!(disabled_plan.reason, "automix_disabled");

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn run_window_models_once_isolates_motif_and_cadence_and_gates_motif() {
        use std::sync::atomic::AtomicUsize;

        struct StubCadence {
            fail: bool,
            calls: AtomicUsize,
        }

        impl AutomixInferenceBackend for StubCadence {
            fn is_available(&self) -> bool {
                true
            }

            fn run_cadence(
                &self,
                _mel: &[f32],
                frames: usize,
                _n_mels: usize,
            ) -> Result<CadenceOutput, AutomixInferenceError> {
                self.calls.fetch_add(1, Ordering::Relaxed);
                if self.fail {
                    return Err(AutomixInferenceError::inference_failed("cadence", "boom"));
                }
                let mut camelot_probs = [0.0f32; 24];
                camelot_probs[7] = 0.9;
                Ok(CadenceOutput {
                    model_version: 2,
                    vocal_activity: vec![0.1; frames],
                    section_energy: vec![0.5; frames],
                    camelot_probs,
                    beat_logits: Vec::new(),
                    downbeat_logits: Vec::new(),
                    tempo_probs: Vec::new(),
                    loudness_lufs: Vec::new(),
                })
            }
        }

        let dir = temp_automix_dir("window_isolation");
        let db = CacheDb::open_at(&dir.join("cache.db")).expect("open cache db");
        let mono = vec![0.1f32; 22_050 * 4];
        let dummy_motif = MotifAnalysis {
            model_version: MOTIF_MODEL_VERSION,
            embedding: vec![1.0; 64],
            mood_scores: [0.5; 4],
            genre_scores: vec![0.1; 20],
        };

        // 1. motif disabled -> 0 Motif calls, Cadence runs.
        let cad = StubCadence {
            fail: false,
            calls: AtomicUsize::new(0),
        };
        let mut motif_calls = 0usize;
        let out = run_window_models_once(
            "t1",
            "t1|a",
            &mono,
            4.0,
            false,
            true,
            Some(&db),
            &cad,
            |_, _| {
                motif_calls += 1;
                Ok(dummy_motif.clone())
            },
        );
        assert_eq!(motif_calls, 0);
        assert_eq!(cad.calls.load(Ordering::Relaxed), 1);
        assert!(out.is_some());
        assert!(db.get_motif_analysis("t1").is_none());

        // 2. Cadence cached (need_cadence = false), Motif enabled -> Motif runs, Cadence skipped.
        let cad2 = StubCadence {
            fail: false,
            calls: AtomicUsize::new(0),
        };
        let out2 = run_window_models_once(
            "t1",
            "t1|a",
            &mono,
            4.0,
            true,
            false,
            Some(&db),
            &cad2,
            |_, _| {
                motif_calls += 1;
                Ok(dummy_motif.clone())
            },
        );
        assert_eq!(motif_calls, 1);
        assert_eq!(cad2.calls.load(Ordering::Relaxed), 0);
        assert!(out2.is_none());
        assert!(db.get_motif_analysis("t1").is_some());

        // 3. Motif fails -> Cadence still succeeds.
        let cad3 = StubCadence {
            fail: false,
            calls: AtomicUsize::new(0),
        };
        let out3 = run_window_models_once(
            "t2",
            "t2|a",
            &mono,
            4.0,
            true,
            true,
            Some(&db),
            &cad3,
            |_, _| Err("motif boom".to_string()),
        );
        assert_eq!(cad3.calls.load(Ordering::Relaxed), 1);
        assert!(out3.is_some());
        assert!(db.get_motif_analysis("t2").is_none());

        // 4. Cadence fails -> Motif is still persisted.
        let cad4 = StubCadence {
            fail: true,
            calls: AtomicUsize::new(0),
        };
        let out4 = run_window_models_once(
            "t3",
            "t3|a",
            &mono,
            4.0,
            true,
            true,
            Some(&db),
            &cad4,
            |_, _| Ok(dummy_motif.clone()),
        );
        assert_eq!(cad4.calls.load(Ordering::Relaxed), 1);
        assert!(out4.is_none());
        assert!(db.get_motif_analysis("t3").is_some());

        let _ = std::fs::remove_dir_all(&dir);
    }
}
