//! Linux ONNX Runtime inference backend, bounded `ffmpeg` PCM decoding, and Automix service.
//!
//! 1. **ONNX Runtime Backend**: `OrtAutomixBackend` dynamically probes `ORT_DYLIB_PATH`,
//!    executable-adjacent directories, standard OS library paths, browser-bundled fallbacks, and
//!    bare OS library names for `onnxruntime`, initializing a single process-wide `Environment`.
//! 2. **PCM Window Decode**: `decode_audio_window_ffmpeg`, `decode_audio_16k_mono_ffmpeg`, and
//!    `decode_audio_clap_ffmpeg` spawn bounded `ffmpeg` pipelines yielding mono 22.05 kHz
//!    (`BeatThis`), 16 kHz (`SileroVad`), or `CLAP_SAMPLE_RATE` (`ClapAudio`) `f32` PCM.
//! 3. **Service & Fallback**: `AutomixService` wraps `SonataModelsOwner` (`ClapAudio`, `BeatThis`,
//!    `SileroVad`) and `CacheDb`, cleaning up legacy `sonata_{motif,cadence,verse}_*.onnx` files
//!    on startup and falling back gracefully to `PlainCrossfadeFallback` when models are absent.

use crate::config::{configure_background_std_command, resolve_distro_binary};
use crate::models::SonataModelsOwner;
use ort::environment::Environment;
use sonata_core::automix::dsp::{
    compute_clap_mel_64, compute_rms_db, compute_sonata_mel_128, detect_intro_outro_bounds,
    CLAP_SAMPLE_RATE, SILERO_SAMPLE_RATE, SONATA_MEL_FPS, SONATA_MEL_SAMPLE_RATE,
    VOCAL_ACTIVITY_HOP_SECS,
};
use sonata_core::automix::{
    cached_covers_window, inspect_sonata_models_status, merge_track_analyses,
    rebase_window_analysis, AutomixInferenceBackend, AutomixInferenceError, BeatThisOutput,
    ClapAnalysis, SileroVadOutput, SonataModelKind, SonataModelsStatus, TrackAnalysis,
    TransitionPlan, TransitionPlanner, TransitionPlannerInput, AUTOMIX_ANALYSIS_VERSION,
    AUTOMIX_DECODE_WINDOW_SECS, BEAT_THIS_MODEL_VERSION, CLAP_AUDIO_MODEL_VERSION,
};
use sonata_core::cache::CacheDb;
use sonata_core::discovery::profile::{
    cosine_similarity, decode_embedding_fp16, encode_embedding_fp16,
};
use sonata_core::player::RepeatMode;
use sonata_core::providers::hifi::ResolvedStream;
use sonata_core::providers::Track;
use sonata_core::redaction::sensitive_text;
use sonata_core::stats::canonical_track_key;
use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, OnceLock};
use std::time::{Duration, SystemTime, UNIX_EPOCH};
use tokio::io::AsyncReadExt as _;

const FFMPEG_DECODE_TIMEOUT: Duration = Duration::from_secs(30);
// 45s * 22050 Hz * 1 channel * 4 bytes = ~3.97 MiB; cap at 12 MiB as a safety guard.
const MAX_FFMPEG_PCM_BYTES: usize = 12 * 1024 * 1024;
// 45s * 48000 Hz * 1 channel * 4 bytes = ~8.64 MiB; cap at 16 MiB for CLAP audio embedding.
const MAX_CLAP_PCM_BYTES: usize = 16 * 1024 * 1024;
// 180s * 16000 Hz * 1 channel * 4 bytes = ~11.5 MiB; cap at 16 MiB for Silero VAD.
const MAX_SILERO_PCM_BYTES: usize = 16 * 1024 * 1024;
const MAX_FFMPEG_STDERR_BYTES: usize = 64 * 1024;
const MAX_AUTOMIX_HTTP_FETCH_BYTES: usize = 64 * 1024 * 1024;
const SILERO_CHUNK_SAMPLES: usize = 512;
const BEAT_PEAK_THRESHOLD: f32 = 0.0;
const MIN_BEAT_SPACING_SECS: f64 = 0.25;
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
        sonata_core::http::http_client_builder()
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

/// Decoded bounded mono 22.05 kHz PCM window ready for `BeatThis` inference.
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

/// Returns the directory storing auto-updating Hugging Face ONNX models.
/// Honors `SONATA_MODELS_DIR` when set and otherwise points at
/// `~/.cache/sonata/automix_models/` on Linux.
pub fn default_models_dir() -> PathBuf {
    if let Some(raw) = std::env::var_os("SONATA_MODELS_DIR") {
        let p = PathBuf::from(raw);
        if !p.as_os_str().is_empty() {
            return p;
        }
    }
    crate::config::AppConfig::cache_dir().join("automix_models")
}

/// ONNX Runtime inference backend backed by [`SonataModelsOwner`] (`BeatThis` + `SileroVad`).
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
    /// Creates a backend bound to `models_dir` (`~/.cache/sonata/automix_models`).
    pub fn new(models_dir: PathBuf) -> Self {
        let owner = SonataModelsOwner::new(&models_dir);
        Self { models_dir, owner }
    }

    /// Returns the shared [`SonataModelsOwner`] for `ClapAudio`/`BeatThis`/`SileroVad` inference.
    pub fn owner(&self) -> &SonataModelsOwner {
        &self.owner
    }

    /// Returns the configured model directory.
    pub fn models_dir(&self) -> &Path {
        &self.models_dir
    }

    /// Returns `true` when the `BeatThis` model file is installed locally.
    pub fn models_ready(&self) -> bool {
        self.models_dir
            .join(SonataModelKind::BeatThis.spec().filename)
            .is_file()
    }

    /// Returns `true` when the `SileroVad` model file is installed locally.
    pub fn silero_ready(&self) -> bool {
        self.models_dir
            .join(SonataModelKind::SileroVad.spec().filename)
            .is_file()
    }
}

impl AutomixInferenceBackend for OrtAutomixBackend {
    fn is_available(&self) -> bool {
        self.models_ready() && ensure_ort_runtime().is_ok()
    }

    fn run_beat_this(
        &self,
        mel: &[f32],
        frames: usize,
        n_mels: usize,
    ) -> Result<BeatThisOutput, AutomixInferenceError> {
        let expected_len = frames.saturating_mul(n_mels);
        if frames == 0 || n_mels != 128 || mel.len() != expected_len {
            return Err(AutomixInferenceError::invalid_input(format!(
                "BeatThis mel length {} does not match [1, {frames}, {n_mels}]",
                mel.len()
            )));
        }
        if !self.models_ready() {
            return Err(AutomixInferenceError::unavailable(
                "BeatThis ONNX model is not installed",
            ));
        }
        self.owner
            .infer_beat_this(mel, frames)
            .map_err(|err| AutomixInferenceError::inference_failed("beat_this", err.to_string()))
    }

    fn run_silero_vad(&self, pcm_16k: &[f32]) -> Result<SileroVadOutput, AutomixInferenceError> {
        if pcm_16k.is_empty() {
            return Err(AutomixInferenceError::invalid_input(
                "Silero VAD requires non-empty 16 kHz mono PCM",
            ));
        }
        if !self.silero_ready() {
            return Err(AutomixInferenceError::unavailable(
                "Silero VAD ONNX model is not installed",
            ));
        }
        self.owner
            .infer_silero_vad(pcm_16k)
            .map_err(|err| AutomixInferenceError::inference_failed("silero_vad", err.to_string()))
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

/// Decodes a bounded mono 16 kHz `f32` PCM clip via `ffmpeg` for `SileroVad` vocal detection.
pub async fn decode_audio_16k_mono_ffmpeg(
    url: &str,
    headers: &[(String, String)],
    start_secs: f64,
    max_secs: f64,
) -> Result<Vec<f32>, String> {
    let window_secs = if max_secs.is_finite() && max_secs > 0.0 {
        max_secs.clamp(1.0, 180.0)
    } else {
        AUTOMIX_DECODE_WINDOW_SECS
    };
    decode_mono_pcm_ffmpeg(
        url,
        headers,
        SILERO_SAMPLE_RATE,
        start_secs.max(0.0),
        window_secs,
        MAX_SILERO_PCM_BYTES,
        "SileroVAD",
    )
    .await
}

/// Decodes a bounded mono `CLAP_SAMPLE_RATE` `f32` PCM clip via `ffmpeg` for `ClapAudio`.
pub async fn decode_audio_clap_ffmpeg(
    url: &str,
    headers: &[(String, String)],
    start_secs: f64,
    max_secs: f64,
) -> Result<Vec<f32>, String> {
    let window_secs = if max_secs.is_finite() && max_secs > 0.0 {
        max_secs.clamp(1.0, AUTOMIX_DECODE_WINDOW_SECS)
    } else {
        AUTOMIX_DECODE_WINDOW_SECS
    };
    decode_mono_pcm_ffmpeg(
        url,
        headers,
        CLAP_SAMPLE_RATE,
        start_secs.max(0.0),
        window_secs,
        MAX_CLAP_PCM_BYTES,
        "CLAP",
    )
    .await
}

fn peak_pick_logits(logits: &[f32], fps: f64) -> Vec<f64> {
    if logits.is_empty() || !fps.is_finite() || fps <= 0.0 {
        return Vec::new();
    }
    let min_gap_frames = (MIN_BEAT_SPACING_SECS * fps).round().max(1.0) as usize;
    let mut peaks = Vec::new();
    let mut last_idx: Option<usize> = None;
    for i in 0..logits.len() {
        let val = logits[i];
        if !val.is_finite() || val <= BEAT_PEAK_THRESHOLD {
            continue;
        }
        let prev = i
            .checked_sub(1)
            .map(|p| logits[p])
            .unwrap_or(f32::NEG_INFINITY);
        let next = logits.get(i + 1).copied().unwrap_or(f32::NEG_INFINITY);
        if val >= prev && val >= next {
            if let Some(prev_idx) = last_idx {
                if i - prev_idx < min_gap_frames {
                    if val > logits[prev_idx] {
                        if let Some(slot) = peaks.last_mut() {
                            *slot = (i as f64) / fps;
                        }
                        last_idx = Some(i);
                    }
                    continue;
                }
            }
            peaks.push((i as f64) / fps);
            last_idx = Some(i);
        }
    }
    peaks
}

fn estimate_bpm_from_beats(beats: &[f64]) -> Option<f64> {
    if beats.len() < 2 {
        return None;
    }
    let mut intervals: Vec<f64> = beats
        .windows(2)
        .map(|w| w[1] - w[0])
        .filter(|&dt| dt.is_finite() && dt > 0.15 && dt < 2.5)
        .collect();
    if intervals.is_empty() {
        return None;
    }
    intervals.sort_by(f64::total_cmp);
    let median_dt = intervals[intervals.len() / 2];
    let mut bpm = 60.0 / median_dt;
    while bpm < 60.0 {
        bpm *= 2.0;
    }
    while bpm > 180.0 {
        bpm /= 2.0;
    }
    Some(bpm)
}

fn downsample_silero_to_hop_secs(chunk_probs: &[f32], hop_secs: f64) -> Vec<f32> {
    if chunk_probs.is_empty() || !hop_secs.is_finite() || hop_secs <= 0.0 {
        return Vec::new();
    }
    let chunk_dur = (SILERO_CHUNK_SAMPLES as f64) / f64::from(SILERO_SAMPLE_RATE);
    let total_dur = (chunk_probs.len() as f64) * chunk_dur;
    let bins = (total_dur / hop_secs).ceil().max(1.0) as usize;
    let mut sums = vec![0.0_f32; bins];
    let mut counts = vec![0usize; bins];
    for (idx, &p) in chunk_probs.iter().enumerate() {
        let t = (idx as f64) * chunk_dur;
        let bin = ((t / hop_secs).floor() as usize).min(bins - 1);
        sums[bin] += if p.is_finite() {
            p.clamp(0.0, 1.0)
        } else {
            0.0
        };
        counts[bin] += 1;
    }
    sums.into_iter()
        .zip(counts)
        .map(|(s, c)| if c > 0 { s / (c as f32) } else { 0.0 })
        .collect()
}

#[allow(clippy::too_many_arguments)]
fn run_window_models_once<F>(
    track_id: &str,
    canonical_key: &str,
    mono_22k: &[f32],
    mono_16k: Option<&[f32]>,
    window_duration_secs: f64,
    need_clap: bool,
    need_automix: bool,
    cache_db: Option<&CacheDb>,
    backend: &dyn AutomixInferenceBackend,
    infer_clap: F,
) -> Option<TrackAnalysis>
where
    F: FnOnce() -> Result<ClapAnalysis, String>,
{
    if need_clap {
        match infer_clap() {
            Ok(clap) => {
                if let Some(db) = cache_db {
                    let fp16 = encode_embedding_fp16(&clap.embedding);
                    let anchors_json =
                        serde_json::to_string(&clap.top_anchors).unwrap_or_else(|_| "[]".into());
                    let _ = db.upsert_clap_embedding(
                        track_id,
                        canonical_key,
                        clap.model_version,
                        &fp16,
                        &anchors_json,
                    );
                }
            }
            Err(err) => {
                tracing::debug!(
                    event = "clap_inference_skipped",
                    track_id = %track_id,
                    error = %err,
                    "CLAP ONNX inference unavailable or failed; continuing without aborting Automix"
                );
            }
        }
    }
    if !need_automix {
        return None;
    }

    let (mel, frames) = compute_sonata_mel_128(mono_22k);
    if frames == 0 {
        return None;
    }
    let beat_out = match backend.run_beat_this(&mel, frames, 128) {
        Ok(out) => out,
        Err(err) => {
            tracing::debug!(
                event = "automix_beat_this_skipped",
                track_id = %track_id,
                error = %err,
                "BeatThis ONNX inference unavailable or failed; falling back"
            );
            return None;
        }
    };

    let beats = peak_pick_logits(&beat_out.beat_logits, SONATA_MEL_FPS);
    let mut downbeats = peak_pick_logits(&beat_out.downbeat_logits, SONATA_MEL_FPS);
    if downbeats.is_empty() && !beats.is_empty() {
        downbeats = beats.iter().step_by(4).copied().collect();
    }
    let bpm = estimate_bpm_from_beats(&beats);

    let vocal_activity = if let Some(pcm_16k) = mono_16k {
        match backend.run_silero_vad(pcm_16k) {
            Ok(vad) => downsample_silero_to_hop_secs(&vad.vocal_activity, VOCAL_ACTIVITY_HOP_SECS),
            Err(err) => {
                tracing::debug!(
                    event = "automix_silero_vad_skipped",
                    track_id = %track_id,
                    error = %err,
                    "Silero VAD unavailable; continuing with BeatThis timestamps only"
                );
                Vec::new()
            }
        }
    } else {
        Vec::new()
    };

    let (intro_end_secs, outro_start_secs) = if vocal_activity.is_empty() {
        (None, None)
    } else {
        detect_intro_outro_bounds(
            mono_22k,
            SONATA_MEL_SAMPLE_RATE,
            &vocal_activity,
            VOCAL_ACTIVITY_HOP_SECS,
            window_duration_secs,
        )
    };
    let loudness_rms_db = compute_rms_db(mono_22k);
    let analyzed_at = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0);

    Some(TrackAnalysis {
        track_id: track_id.to_string(),
        analysis_version: AUTOMIX_ANALYSIS_VERSION,
        duration_secs: window_duration_secs,
        bpm,
        beats,
        downbeats,
        vocal_activity,
        intro_end_secs,
        outro_start_secs,
        loudness_rms_db,
        camelot_key: None,
        model_version: Some(beat_out.model_version),
        analyzed_at,
    })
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
/// `ffmpeg` for `BeatThis` inference.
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
    /// Creates an Automix service backed by [`SonataModelsOwner`] and `CacheDb`.
    pub fn new(models_dir: PathBuf, cache_db: Option<CacheDb>) -> Self {
        let backend_impl = OrtAutomixBackend::new(models_dir.clone());
        let owner = backend_impl.owner().clone();
        let backend = Arc::new(backend_impl);
        Self {
            models_dir,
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

    /// Returns the directory storing auto-updating Hugging Face ONNX models.
    pub fn models_dir(&self) -> &Path {
        &self.models_dir
    }

    /// Returns the shared [`SonataModelsOwner`] (`ClapAudio`, `BeatThis`, `SileroVad`).
    pub fn owner(&self) -> &SonataModelsOwner {
        &self.owner
    }

    /// Returns `true` when `BeatThis` and ONNX Runtime are ready.
    pub fn is_available(&self) -> bool {
        self.backend.is_available()
    }

    /// Returns verification status for all three Hugging Face ONNX models.
    pub fn models_status(&self) -> SonataModelsStatus {
        inspect_sonata_models_status(&self.models_dir, false)
    }

    /// Returns the number of cached 512-D CLAP embeddings in SQLite.
    pub fn cached_clap_count(&self) -> u64 {
        self.cache_db
            .as_ref()
            .and_then(|db| db.count_clap_embeddings().ok())
            .unwrap_or(0)
    }

    /// Computes 512-D CLAP cosine similarity between two cached tracks, gracefully returning
    /// `None` if CLAP embeddings are not yet cached for either track.
    pub fn clap_similarity(&self, track_a: &str, track_b: &str) -> Option<f32> {
        let db = self.cache_db.as_ref()?;
        let emb_a = db.get_clap_embedding(track_a).ok()??;
        let emb_b = db.get_clap_embedding(track_b).ok()??;
        let vec_a = decode_embedding_fp16(&emb_a.embedding_fp16);
        let vec_b = decode_embedding_fp16(&emb_b.embedding_fp16);
        Some(cosine_similarity(&vec_a, &vec_b))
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

    /// Retrieves cached analysis or decodes a bounded `<= 45s` window and runs `BeatThis` +
    /// optional `SileroVad`.
    pub async fn analyze_or_load_track(
        &self,
        track_id: &str,
        stream: &ResolvedStream,
        is_outro: bool,
        duration_secs: f64,
    ) -> Option<TrackAnalysis> {
        self.analyze_or_load_track_with_clap(track_id, "", stream, is_outro, duration_secs, false)
            .await
    }

    /// Retrieves cached analysis or runs `BeatThis` + `SileroVad`, plus `ClapAudio` (512-D
    /// embedding) when `clap_enabled` is true and the CLAP model is installed.
    pub async fn analyze_or_load_track_with_clap(
        &self,
        track_id: &str,
        canonical_key: &str,
        stream: &ResolvedStream,
        is_outro: bool,
        duration_secs: f64,
        clap_enabled: bool,
    ) -> Option<TrackAnalysis> {
        let cached = self.get_cached_analysis(track_id).await;
        let automix_cached = cached
            .as_ref()
            .is_some_and(|existing| cached_covers_window(existing, is_outro, duration_secs));
        let need_clap = if clap_enabled && self.owner.is_model_available(SonataModelKind::ClapAudio)
        {
            if let Some(db) = self.cache_db.clone() {
                let id = track_id.to_string();
                tokio::task::spawn_blocking(move || {
                    db.get_clap_embedding(&id)
                        .ok()
                        .flatten()
                        .is_none_or(|c| c.model_version != CLAP_AUDIO_MODEL_VERSION)
                })
                .await
                .unwrap_or(false)
            } else {
                false
            }
        } else {
            false
        };
        let need_automix = !automix_cached && self.backend.is_available();

        if !need_clap && !need_automix {
            return cached;
        }

        let (window_start, window_dur_req) = compute_analysis_window(duration_secs, is_outro);

        let window = if need_automix {
            match decode_audio_window_ffmpeg(&stream.url, &stream.headers, is_outro, duration_secs)
                .await
            {
                Ok(w) => Some(w),
                Err(err) => {
                    tracing::debug!(
                        event = "automix_decode_skipped",
                        track_id = %track_id,
                        error = %err,
                        "automix PCM window decode failed; falling back"
                    );
                    None
                }
            }
        } else {
            None
        };

        let mono_16k = if need_automix && self.owner.is_model_available(SonataModelKind::SileroVad)
        {
            decode_audio_16k_mono_ffmpeg(&stream.url, &stream.headers, window_start, window_dur_req)
                .await
                .ok()
        } else {
            None
        };

        let clap_pcm = if need_clap {
            decode_audio_clap_ffmpeg(&stream.url, &stream.headers, window_start, window_dur_req)
                .await
                .ok()
        } else {
            None
        };

        if window.is_none() && clap_pcm.is_none() {
            return cached;
        }

        let backend = Arc::clone(&self.backend);
        let owner = self.owner.clone();
        let cache_db = self.cache_db.clone();
        let id = track_id.to_string();
        let canon = canonical_key.to_string();
        let window_duration = window
            .as_ref()
            .map(|w| w.window_duration_secs)
            .unwrap_or(window_dur_req);
        let full_duration = if duration_secs.is_finite() && duration_secs > 0.0 {
            duration_secs
        } else {
            window_duration
        };
        let mono_22k = window.map(|w| w.mono_22050).unwrap_or_default();
        let run_automix = !mono_22k.is_empty();
        let run_clap = clap_pcm.is_some();

        let analysis_result = tokio::task::spawn_blocking(move || {
            run_window_models_once(
                &id,
                &canon,
                &mono_22k,
                mono_16k.as_deref(),
                window_duration,
                run_clap,
                run_automix,
                cache_db.as_ref(),
                backend.as_ref(),
                || {
                    let pcm = clap_pcm.ok_or_else(|| "CLAP PCM missing".to_string())?;
                    let (mel, frames) = compute_clap_mel_64(&pcm);
                    if frames == 0 {
                        return Err("CLAP spectrogram has zero frames".to_string());
                    }
                    owner
                        .infer_clap_audio(&mel, frames)
                        .map_err(|err| err.to_string())
                },
            )
        })
        .await
        .ok()
        .flatten();

        let Some(raw) = analysis_result else {
            return cached;
        };
        let analysis = rebase_window_analysis(raw, window_start, full_duration);

        let final_analysis = match cached {
            Some(existing)
                if existing.analysis_version == AUTOMIX_ANALYSIS_VERSION
                    && existing.model_version == Some(BEAT_THIS_MODEL_VERSION) =>
            {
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
        clap_enabled: bool,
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
                        if clap_enabled && self.owner.is_model_available(SonataModelKind::ClapAudio)
                        {
                            let svc = self.clone();
                            let tid = cur.id.clone();
                            let s = stream.clone();
                            tokio::spawn(async move {
                                let _ = svc
                                    .analyze_or_load_track_with_clap(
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
                        self.analyze_or_load_track_with_clap(
                            &cur.id,
                            &canon,
                            stream,
                            true,
                            outgoing_duration_secs,
                            clap_enabled,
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
                        if clap_enabled && self.owner.is_model_available(SonataModelKind::ClapAudio)
                        {
                            let svc = self.clone();
                            let tid = nxt.id.clone();
                            let s = stream.clone();
                            tokio::spawn(async move {
                                let _ = svc
                                    .analyze_or_load_track_with_clap(
                                        &tid, &canon, &s, false, in_dur, true,
                                    )
                                    .await;
                            });
                        }
                        cached
                    } else {
                        self.analyze_or_load_track_with_clap(
                            &nxt.id,
                            &canon,
                            stream,
                            false,
                            in_dur,
                            clap_enabled,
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
    use sonata_core::automix::{TransitionKind, CLAP_EMBEDDING_DIM, SILERO_VAD_MODEL_VERSION};
    use sonata_core::providers::ProviderSource;
    use std::sync::atomic::{AtomicU64, AtomicUsize};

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
            camelot_key: None,
            model_version: Some(BEAT_THIS_MODEL_VERSION),
            analyzed_at: 1_700_000_000,
        }
    }

    #[test]
    fn ort_backend_returns_unavailable_without_panic_when_models_missing() {
        let dir = temp_automix_dir("missing_models");
        let backend = OrtAutomixBackend::new(dir.clone());
        assert!(!backend.models_ready());
        assert!(!backend.silero_ready());
        assert!(!backend.is_available());

        let mel = vec![0.0f32; 10 * 128];
        let err = backend
            .run_beat_this(&mel, 10, 128)
            .expect_err("missing BeatThis must return error without panicking");
        assert!(matches!(err, AutomixInferenceError::Unavailable { .. }));

        let err_vad = backend
            .run_silero_vad(&vec![0.0f32; SILERO_CHUNK_SAMPLES])
            .expect_err("missing SileroVad must return error without panicking");
        assert!(matches!(err_vad, AutomixInferenceError::Unavailable { .. }));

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
        let service = AutomixService::new(dir.join("models"), Some(db));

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
    fn run_window_models_once_isolates_clap_beat_this_and_silero() {
        struct StubBackend {
            fail_beat_this: bool,
            fail_silero: bool,
            beat_calls: AtomicUsize,
            silero_calls: AtomicUsize,
        }

        impl AutomixInferenceBackend for StubBackend {
            fn is_available(&self) -> bool {
                true
            }

            fn run_beat_this(
                &self,
                _mel: &[f32],
                frames: usize,
                _n_mels: usize,
            ) -> Result<BeatThisOutput, AutomixInferenceError> {
                self.beat_calls.fetch_add(1, Ordering::Relaxed);
                if self.fail_beat_this {
                    return Err(AutomixInferenceError::inference_failed("beat_this", "boom"));
                }
                let mut beat_logits = vec![-2.0_f32; frames];
                let mut downbeat_logits = vec![-2.0_f32; frames];
                for i in (0..frames).step_by(25) {
                    beat_logits[i] = 2.0;
                    if (i / 25) % 4 == 0 {
                        downbeat_logits[i] = 2.5;
                    }
                }
                Ok(BeatThisOutput {
                    model_version: BEAT_THIS_MODEL_VERSION,
                    beat_logits,
                    downbeat_logits,
                })
            }

            fn run_silero_vad(
                &self,
                pcm_16k: &[f32],
            ) -> Result<SileroVadOutput, AutomixInferenceError> {
                self.silero_calls.fetch_add(1, Ordering::Relaxed);
                if self.fail_silero {
                    return Err(AutomixInferenceError::inference_failed(
                        "silero_vad",
                        "boom",
                    ));
                }
                let chunks = pcm_16k.len().div_ceil(SILERO_CHUNK_SAMPLES);
                Ok(SileroVadOutput {
                    model_version: SILERO_VAD_MODEL_VERSION,
                    vocal_activity: vec![0.4; chunks],
                })
            }
        }

        let dir = temp_automix_dir("window_isolation");
        let db = CacheDb::open_at(&dir.join("cache.db")).expect("open cache db");
        let mono_22k = vec![0.1f32; 22_050 * 4];
        let mono_16k = vec![0.1f32; 16_000 * 4];
        let dummy_clap = ClapAnalysis {
            model_version: CLAP_AUDIO_MODEL_VERSION,
            embedding: vec![1.0 / (CLAP_EMBEDDING_DIM as f32).sqrt(); CLAP_EMBEDDING_DIM],
            top_anchors: Vec::new(),
        };

        // 1. CLAP disabled -> 0 CLAP calls, BeatThis + Silero run.
        let b1 = StubBackend {
            fail_beat_this: false,
            fail_silero: false,
            beat_calls: AtomicUsize::new(0),
            silero_calls: AtomicUsize::new(0),
        };
        let mut clap_calls = 0usize;
        let out = run_window_models_once(
            "t1",
            "t1|a",
            &mono_22k,
            Some(&mono_16k),
            4.0,
            false,
            true,
            Some(&db),
            &b1,
            || {
                clap_calls += 1;
                Ok(dummy_clap.clone())
            },
        );
        assert_eq!(clap_calls, 0);
        assert_eq!(b1.beat_calls.load(Ordering::Relaxed), 1);
        assert_eq!(b1.silero_calls.load(Ordering::Relaxed), 1);
        let analysis = out.expect("BeatThis analysis should succeed");
        assert!(analysis.beats.len() >= 2);
        assert!(!analysis.vocal_activity.is_empty());
        assert!(db.get_clap_embedding("t1").unwrap().is_none());

        // 2. Silero fails -> BeatThis still succeeds with empty vocal_activity.
        let b2 = StubBackend {
            fail_beat_this: false,
            fail_silero: true,
            beat_calls: AtomicUsize::new(0),
            silero_calls: AtomicUsize::new(0),
        };
        let out2 = run_window_models_once(
            "t2",
            "t2|a",
            &mono_22k,
            Some(&mono_16k),
            4.0,
            true,
            true,
            Some(&db),
            &b2,
            || Ok(dummy_clap.clone()),
        );
        assert!(out2
            .expect("BeatThis succeeds without Silero")
            .vocal_activity
            .is_empty());
        assert!(db.get_clap_embedding("t2").unwrap().is_some());

        // 3. BeatThis fails -> CLAP embedding is still persisted.
        let b3 = StubBackend {
            fail_beat_this: true,
            fail_silero: false,
            beat_calls: AtomicUsize::new(0),
            silero_calls: AtomicUsize::new(0),
        };
        let out3 = run_window_models_once(
            "t3",
            "t3|a",
            &mono_22k,
            Some(&mono_16k),
            4.0,
            true,
            true,
            Some(&db),
            &b3,
            || Ok(dummy_clap.clone()),
        );
        assert!(out3.is_none());
        assert!(db.get_clap_embedding("t3").unwrap().is_some());

        let _ = std::fs::remove_dir_all(&dir);
    }
}
