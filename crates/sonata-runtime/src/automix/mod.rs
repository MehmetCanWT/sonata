//! Linux ONNX Runtime inference backend, bounded `ffmpeg` PCM decoding, and Automix service.
//!
//! 1. **ONNX Runtime Backend**: `OrtAutomixBackend` dynamically probes `ORT_DYLIB_PATH`,
//!    executable-adjacent directories, and standard OS library names for `onnxruntime`,
//!    initializes a single `Environment` via `ort::init_from`, and drops each `Session`
//!    immediately after inference to release model memory.
//! 2. **PCM Window Decode**: `decode_audio_window_ffmpeg` spawns bounded (`<= 45s`) `ffmpeg`
//!    pipelines using `resolve_distro_binary` and `configure_background_std_command` to yield
//!    stereo 44.1 kHz and resampled mono 22.05 kHz `f32` PCM windows.
//! 3. **Service & Fallback**: `AutomixService` orchestrates `CacheDb` `TrackAnalysis` caching,
//!    blocking inference offload, model download/deletion, and `TransitionPlanner` evaluation with
//!    seamless `PlainCrossfadeFallback` whenever Automix is disabled, models are missing, or the
//!    ONNX Runtime library is unavailable.

use crate::config::{configure_background_std_command, resolve_distro_binary};
use ort::environment::Environment;
use ort::session::builder::GraphOptimizationLevel;
use ort::session::{Session, SessionOutputs};
use ort::value::Tensor;
use sonata_core::automix::dsp::{downmix_and_resample_mono, VOCAL_ACTIVITY_HOP_SECS};
use sonata_core::automix::{
    analyze_track_pcm, delete_automix_models, download_automix_models, inspect_models_status,
    AutomixInferenceBackend, AutomixInferenceError, AutomixModelsStatus, BeatThisOutput,
    TrackAnalysis, TransitionPlan, TransitionPlanner, TransitionPlannerInput,
    AUTOMIX_ANALYSIS_VERSION, BEAT_THIS_MODEL_FILENAME, UMXHQ_VOCALS_MODEL_FILENAME,
};
use sonata_core::cache::CacheDb;
use sonata_core::player::RepeatMode;
use sonata_core::providers::hifi::ResolvedStream;
use sonata_core::providers::Track;
use sonata_core::redaction::sensitive_text;
use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::Duration;
use tokio::io::AsyncReadExt as _;

/// Maximum audio window duration decoded by `ffmpeg` for Automix analysis.
pub const AUTOMIX_DECODE_WINDOW_SECS: f64 = 45.0;
const FFMPEG_DECODE_TIMEOUT: Duration = Duration::from_secs(30);
const UMXHQ_SAMPLE_RATE: u32 = 44_100;
const BEAT_THIS_SAMPLE_RATE: u32 = 22_050;
// 45s * 44100 Hz * 2 channels * 4 bytes = ~15.9 MiB; cap at 24 MiB as a safety guard.
const MAX_FFMPEG_PCM_BYTES: usize = 24 * 1024 * 1024;
const MAX_FFMPEG_STDERR_BYTES: usize = 64 * 1024;
const MAX_AUTOMIX_HTTP_FETCH_BYTES: usize = 64 * 1024 * 1024;
const ORT_INTRA_THREADS: usize = 2;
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
        if let Ok(handle) = tokio::runtime::Handle::try_current() {
            handle.spawn_blocking(move || {
                let _ = std::fs::remove_file(&path);
            });
        } else {
            let _ = std::fs::remove_file(&path);
        }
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

struct OrtRuntimeHandle {
    env: Environment,
    dylib_path: PathBuf,
}

static ORT_RUNTIME: OnceLock<Result<OrtRuntimeHandle, String>> = OnceLock::new();

/// Decoded bounded PCM window ready for Beat This (22.05 kHz mono) and UMX-HQ (44.1 kHz stereo).
#[derive(Debug, Clone, PartialEq)]
pub struct DecodedAudioWindow {
    pub mono_22050: Vec<f32>,
    pub stereo_44100: Vec<f32>,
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

    candidates
}

fn ensure_ort_runtime() -> Result<&'static OrtRuntimeHandle, String> {
    let result = ORT_RUNTIME.get_or_init(|| {
        let mut errors = Vec::new();
        for candidate in candidate_ort_dylib_paths() {
            // Skip explicit filesystem paths that do not exist so we only dlopen plausible hits
            // or bare OS library names that the dynamic linker can resolve via LD_LIBRARY_PATH.
            if candidate.components().count() > 1 && !candidate.is_file() {
                continue;
            }
            match ort::init_from(&candidate) {
                Ok(builder) => {
                    match builder
                        .with_name("sonata-automix")
                        .with_telemetry(false)
                        .build()
                    {
                        Ok(env) => {
                            return Ok(OrtRuntimeHandle {
                                env,
                                dylib_path: candidate,
                            });
                        }
                        Err(err) => {
                            errors.push(format!("{}: {err}", candidate.display()));
                        }
                    }
                }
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

/// ONNX Runtime dynamic-loading inference backend for Sonata Automix.
#[derive(Debug, Clone)]
pub struct OrtAutomixBackend {
    models_dir: PathBuf,
}

impl OrtAutomixBackend {
    /// Creates a backend bound to `models_dir` (`CorePaths::automix_models_dir()`).
    pub fn new(models_dir: PathBuf) -> Self {
        Self { models_dir }
    }

    /// Returns the configured model directory.
    pub fn models_dir(&self) -> &Path {
        &self.models_dir
    }

    /// Returns `true` when both ONNX models exist locally.
    pub fn models_ready(&self) -> bool {
        inspect_models_status(&self.models_dir, false, None).ready
    }

    /// Returns the loaded ONNX Runtime dylib path if initialization succeeded.
    pub fn loaded_dylib_path(&self) -> Option<PathBuf> {
        ensure_ort_runtime().ok().map(|rt| rt.dylib_path.clone())
    }
}

fn build_session(
    env: &Environment,
    model_path: &Path,
    model_label: &'static str,
) -> Result<Session, AutomixInferenceError> {
    if !model_path.is_file() {
        return Err(AutomixInferenceError::unavailable(format!(
            "missing Automix ONNX model {}",
            model_path
                .file_name()
                .and_then(|n| n.to_str())
                .unwrap_or(model_label)
        )));
    }
    let builder = Session::builder(env)
        .map_err(|err| AutomixInferenceError::inference_failed(model_label, err.to_string()))?;
    let builder = builder
        .with_optimization_level(GraphOptimizationLevel::Level3)
        .map_err(|err| AutomixInferenceError::inference_failed(model_label, err.to_string()))?;
    let mut builder = builder
        .with_intra_threads(ORT_INTRA_THREADS)
        .map_err(|err| AutomixInferenceError::inference_failed(model_label, err.to_string()))?;
    builder
        .commit_from_file(model_path)
        .map_err(|err| AutomixInferenceError::inference_failed(model_label, err.to_string()))
}

fn extract_output_f32_vec(
    outputs: &SessionOutputs<'_>,
    name: &str,
    fallback_idx: usize,
    model_label: &'static str,
) -> Result<Vec<f32>, AutomixInferenceError> {
    if let Some(val) = outputs.get(name) {
        let (_, slice) = val
            .try_extract_tensor::<f32>()
            .map_err(|err| AutomixInferenceError::invalid_output(model_label, err.to_string()))?;
        return Ok(slice.to_vec());
    }
    if fallback_idx < outputs.len() {
        let (_, slice) = outputs[fallback_idx]
            .try_extract_tensor::<f32>()
            .map_err(|err| AutomixInferenceError::invalid_output(model_label, err.to_string()))?;
        return Ok(slice.to_vec());
    }
    Err(AutomixInferenceError::invalid_output(
        model_label,
        format!("missing output tensor '{name}' (index {fallback_idx})"),
    ))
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
        if frames == 0 || n_mels == 0 || mel.len() != expected_len {
            return Err(AutomixInferenceError::invalid_input(format!(
                "mel tensor length {} does not match [1, {frames}, {n_mels}]",
                mel.len()
            )));
        }

        let runtime = ensure_ort_runtime().map_err(AutomixInferenceError::unavailable)?;
        let model_path = self.models_dir.join(BEAT_THIS_MODEL_FILENAME);

        let (beat_logits, downbeat_logits) = {
            let mut session = build_session(&runtime.env, &model_path, "beat_this")?;
            let input = Tensor::from_array((vec![1usize, frames, n_mels], mel.to_vec()))
                .map_err(|err| AutomixInferenceError::invalid_input(err.to_string()))?;
            let outputs = session.run(ort::inputs![input]).map_err(|err| {
                AutomixInferenceError::inference_failed("beat_this", err.to_string())
            })?;
            let beat = extract_output_f32_vec(&outputs, "beat", 0, "beat_this")?;
            let downbeat = extract_output_f32_vec(&outputs, "downbeat", 1, "beat_this")?;
            drop(outputs);
            drop(session);
            (beat, downbeat)
        };

        Ok(BeatThisOutput {
            beat_logits,
            downbeat_logits,
        })
    }

    fn run_umxhq_vocals(
        &self,
        mag: &[f32],
        frames: usize,
        channels: usize,
        freq_bins: usize,
    ) -> Result<Vec<f32>, AutomixInferenceError> {
        let expected_len = frames.saturating_mul(channels).saturating_mul(freq_bins);
        if frames == 0 || channels == 0 || freq_bins == 0 || mag.len() != expected_len {
            return Err(AutomixInferenceError::invalid_input(format!(
                "mag tensor length {} does not match [1, {frames}, {channels}, {freq_bins}]",
                mag.len()
            )));
        }

        let runtime = ensure_ort_runtime().map_err(AutomixInferenceError::unavailable)?;
        let model_path = self.models_dir.join(UMXHQ_VOCALS_MODEL_FILENAME);

        let vocals = {
            let mut session = build_session(&runtime.env, &model_path, "umxhq_vocals")?;
            let input =
                Tensor::from_array((vec![1usize, frames, channels, freq_bins], mag.to_vec()))
                    .map_err(|err| AutomixInferenceError::invalid_input(err.to_string()))?;
            let outputs = session.run(ort::inputs![input]).map_err(|err| {
                AutomixInferenceError::inference_failed("umxhq_vocals", err.to_string())
            })?;
            let vocals = extract_output_f32_vec(&outputs, "vocals_mag", 0, "umxhq_vocals")?;
            drop(outputs);
            drop(session);
            vocals
        };

        Ok(vocals)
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

/// Decodes a bounded (`<= 45s`) audio window from a local path or stream URL via `ffmpeg`,
/// returning stereo 44.1 kHz and resampled mono 22.05 kHz `f32` PCM buffers.
pub async fn decode_audio_window_ffmpeg(
    url: &str,
    headers: &[(String, String)],
    is_outro: bool,
    duration_secs: f64,
) -> Result<DecodedAudioWindow, String> {
    let trimmed = url.trim();
    if trimmed.is_empty() {
        return Err("empty stream URL for Automix decode".to_string());
    }

    let (window_start_secs, window_duration_secs) =
        compute_analysis_window(duration_secs, is_outro);

    let is_http = trimmed.starts_with("http://") || trimmed.starts_with("https://");
    let validated_headers = format_ffmpeg_headers(headers)?;
    let mut _temp_guard: Option<AutomixTempFileGuard> = None;
    let (effective_input, protocol_whitelist) = if is_http && validated_headers.is_some() {
        // Download credentialed HTTP(S) streams into a 0o600 temp file so secrets never enter argv.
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

    if window_start_secs >= 0.05 {
        std_cmd.arg("-ss").arg(format!("{window_start_secs:.3}"));
    }

    let input_arg = if !effective_input.contains("://") && effective_input.starts_with('-') {
        format!("./{effective_input}")
    } else {
        effective_input
    };
    std_cmd
        .arg("-i")
        .arg(input_arg)
        .arg("-t")
        .arg(format!("{window_duration_secs:.3}"))
        .args([
            "-vn", "-sn", "-dn", "-ac", "2", "-ar", "44100", "-f", "f32le", "pipe:1",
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
            let mut reader = stdout.take(MAX_FFMPEG_PCM_BYTES as u64);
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
        let (out_res, err_res, status_res) = tokio::join!(out_fut, err_fut, child.wait());
        let _ = out_res.map_err(|err| sensitive_text(&format!("ffmpeg stdout error: {err}")))?;
        let _ = err_res;
        let status =
            status_res.map_err(|err| sensitive_text(&format!("ffmpeg wait error: {err}")))?;
        if !status.success() {
            let stderr_text = String::from_utf8_lossy(&stderr_buf);
            return Err(sensitive_text(&format!(
                "ffmpeg Automix PCM decode failed ({status}): {}",
                stderr_text.trim()
            )));
        }
        Ok(stdout_buf)
    };

    let stdout_bytes = tokio::time::timeout(FFMPEG_DECODE_TIMEOUT, decode_fut)
        .await
        .map_err(|_| "ffmpeg Automix PCM decode timed out".to_string())??;

    let capped_len = stdout_bytes.len().min(MAX_FFMPEG_PCM_BYTES);
    let aligned_len = (capped_len / 8) * 8;
    if aligned_len == 0 {
        return Err("ffmpeg returned zero audio frames for Automix decode".to_string());
    }

    let mut stereo_44100 = Vec::with_capacity(aligned_len / 4);
    let (chunks, _) = stdout_bytes[..aligned_len].as_chunks::<4>();
    for &chunk in chunks {
        let sample = f32::from_le_bytes(chunk);
        stereo_44100.push(if sample.is_finite() { sample } else { 0.0 });
    }

    let actual_duration_secs = (stereo_44100.len() / 2) as f64 / f64::from(UMXHQ_SAMPLE_RATE);
    let mono_22050 =
        downmix_and_resample_mono(&stereo_44100, UMXHQ_SAMPLE_RATE, 2, BEAT_THIS_SAMPLE_RATE);

    Ok(DecodedAudioWindow {
        mono_22050,
        stereo_44100,
        window_start_secs,
        window_duration_secs: actual_duration_secs,
    })
}

/// Shifts window-relative `TrackAnalysis` timestamps into full-track coordinates.
fn rebase_window_analysis(
    mut analysis: TrackAnalysis,
    window_start_secs: f64,
    full_duration_secs: f64,
) -> TrackAnalysis {
    if window_start_secs > 0.0 {
        for b in &mut analysis.beats {
            *b += window_start_secs;
        }
        for db in &mut analysis.downbeats {
            *db += window_start_secs;
        }
        if let Some(intro) = analysis.intro_end_secs.as_mut() {
            *intro += window_start_secs;
        }
        if let Some(outro) = analysis.outro_start_secs.as_mut() {
            *outro += window_start_secs;
        }
        let prefix_bins = (window_start_secs / VOCAL_ACTIVITY_HOP_SECS).round() as usize;
        if prefix_bins > 0 {
            let mut full_vocals = vec![0.0f32; prefix_bins];
            full_vocals.extend(analysis.vocal_activity);
            analysis.vocal_activity = full_vocals;
        }
    }
    if full_duration_secs.is_finite() && full_duration_secs > 0.0 {
        analysis.duration_secs = full_duration_secs;
    }
    analysis
}

/// Merges an intro/outro partial window analysis into an existing cached `TrackAnalysis`.
fn merge_track_analyses(
    existing: TrackAnalysis,
    incoming: TrackAnalysis,
    is_outro: bool,
) -> TrackAnalysis {
    let mut merged = existing;
    merged.analysis_version = AUTOMIX_ANALYSIS_VERSION;
    merged.duration_secs = merged.duration_secs.max(incoming.duration_secs);
    merged.analyzed_at = incoming.analyzed_at;
    if merged.bpm.is_none() {
        merged.bpm = incoming.bpm;
    }

    if is_outro {
        let cutoff = incoming.beats.first().copied().unwrap_or(f64::MAX);
        merged.beats.retain(|&t| t < cutoff - 0.05);
        merged.beats.extend(incoming.beats);
        let db_cutoff = incoming.downbeats.first().copied().unwrap_or(f64::MAX);
        merged.downbeats.retain(|&t| t < db_cutoff - 0.05);
        merged.downbeats.extend(incoming.downbeats);
        if incoming.outro_start_secs.is_some() {
            merged.outro_start_secs = incoming.outro_start_secs;
        }
        if incoming.vocal_activity.len() > merged.vocal_activity.len() {
            let old_len = merged.vocal_activity.len();
            merged
                .vocal_activity
                .extend_from_slice(&incoming.vocal_activity[old_len..]);
        }
    } else {
        let cutoff = incoming.beats.last().copied().unwrap_or(0.0);
        merged.beats.retain(|&t| t > cutoff + 0.05);
        let mut combined_beats = incoming.beats;
        combined_beats.extend(merged.beats);
        merged.beats = combined_beats;

        let db_cutoff = incoming.downbeats.last().copied().unwrap_or(0.0);
        merged.downbeats.retain(|&t| t > db_cutoff + 0.05);
        let mut combined_dbs = incoming.downbeats;
        combined_dbs.extend(merged.downbeats);
        merged.downbeats = combined_dbs;

        if incoming.intro_end_secs.is_some() {
            merged.intro_end_secs = incoming.intro_end_secs;
        }
        let overlap_bins = incoming
            .vocal_activity
            .len()
            .min(merged.vocal_activity.len());
        merged.vocal_activity[..overlap_bins]
            .copy_from_slice(&incoming.vocal_activity[..overlap_bins]);
        if incoming.vocal_activity.len() > merged.vocal_activity.len() {
            let old_len = merged.vocal_activity.len();
            merged
                .vocal_activity
                .extend_from_slice(&incoming.vocal_activity[old_len..]);
        }
    }
    merged
}

fn cached_covers_window(analysis: &TrackAnalysis, is_outro: bool, duration_secs: f64) -> bool {
    if analysis.analysis_version != AUTOMIX_ANALYSIS_VERSION || analysis.beats.len() < 2 {
        return false;
    }
    if !duration_secs.is_finite() || duration_secs <= AUTOMIX_DECODE_WINDOW_SECS {
        return true;
    }
    if is_outro {
        analysis
            .beats
            .last()
            .is_some_and(|&last| last >= (duration_secs - 25.0).max(0.0))
    } else {
        analysis.beats.first().is_some_and(|&first| first <= 20.0)
    }
}

/// High-level Linux Automix coordinator wrapping `CacheDb`, `OrtAutomixBackend`, model management,
/// and `TransitionPlanner`.
#[derive(Clone)]
pub struct AutomixService {
    models_dir: PathBuf,
    cache_db: Option<CacheDb>,
    backend: Arc<dyn AutomixInferenceBackend>,
    downloading: Arc<AtomicBool>,
    last_error: Arc<Mutex<Option<String>>>,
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
    /// Creates an Automix service backed by [`OrtAutomixBackend`] and `CacheDb`.
    pub fn new(models_dir: PathBuf, cache_db: Option<CacheDb>) -> Self {
        let backend = Arc::new(OrtAutomixBackend::new(models_dir.clone()));
        Self::with_backend(models_dir, cache_db, backend)
    }

    /// Creates an Automix service with an injected [`AutomixInferenceBackend`] (useful for tests).
    pub fn with_backend(
        models_dir: PathBuf,
        cache_db: Option<CacheDb>,
        backend: Arc<dyn AutomixInferenceBackend>,
    ) -> Self {
        Self {
            models_dir,
            cache_db,
            backend,
            downloading: Arc::new(AtomicBool::new(false)),
            last_error: Arc::new(Mutex::new(None)),
        }
    }

    /// Returns the directory storing Automix ONNX models.
    pub fn models_dir(&self) -> &Path {
        &self.models_dir
    }

    /// Returns `true` when the inference backend reports both models and runtime are ready.
    pub fn is_available(&self) -> bool {
        self.backend.is_available()
    }

    /// Returns current ONNX model availability, download status, and byte size.
    pub fn models_status(&self) -> AutomixModelsStatus {
        let downloading = self.downloading.load(Ordering::Acquire);
        let last_error = self.last_error.lock().ok().and_then(|g| g.clone());
        inspect_models_status(&self.models_dir, downloading, last_error)
    }

    /// Downloads and SHA-256-verifies the Automix ONNX models into `models_dir`.
    pub async fn download_models(&self) -> Result<AutomixModelsStatus, String> {
        struct DownloadingGuard<'a>(&'a AtomicBool);
        impl Drop for DownloadingGuard<'_> {
            fn drop(&mut self) {
                self.0.store(false, Ordering::Release);
            }
        }

        if self.downloading.swap(true, Ordering::AcqRel) {
            return Ok(self.models_status());
        }
        let _guard = DownloadingGuard(&self.downloading);
        if let Ok(mut err) = self.last_error.lock() {
            *err = None;
        }
        let res = download_automix_models(&self.models_dir, None).await;
        match res {
            Ok(status) => Ok(status),
            Err(err) => {
                let msg = sensitive_text(&err.to_string());
                if let Ok(mut guard) = self.last_error.lock() {
                    *guard = Some(msg.clone());
                }
                Err(msg)
            }
        }
    }

    /// Deletes downloaded Automix ONNX models from `models_dir`.
    pub fn delete_models(&self) -> Result<AutomixModelsStatus, String> {
        if self.downloading.load(Ordering::Acquire) {
            return Err("cannot delete Automix models while download is in progress".to_string());
        }
        delete_automix_models(&self.models_dir).map_err(|e| sensitive_text(&e.to_string()))?;
        if let Ok(mut guard) = self.last_error.lock() {
            *guard = None;
        }
        Ok(self.models_status())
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
        let Some(db) = self.cache_db.clone() else {
            return;
        };
        let _ = tokio::task::spawn_blocking(move || {
            db.set_track_analysis(&analysis);
        })
        .await;
    }

    /// Retrieves cached analysis or decodes a bounded `<= 45s` window and runs ONNX inference.
    ///
    /// Returns `None` cleanly whenever models or ONNX Runtime dylib are missing or decoding fails,
    /// allowing callers to fall back seamlessly to plain crossfade.
    pub async fn analyze_or_load_track(
        &self,
        track_id: &str,
        stream: &ResolvedStream,
        is_outro: bool,
        duration_secs: f64,
    ) -> Option<TrackAnalysis> {
        let cached = self.get_cached_analysis(track_id).await;
        if let Some(ref existing) = cached {
            if cached_covers_window(existing, is_outro, duration_secs) {
                return Some(existing.clone());
            }
        }

        if !self.backend.is_available() {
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
        let id = track_id.to_string();
        let window_start = window.window_start_secs;
        let full_duration = if duration_secs.is_finite() && duration_secs > 0.0 {
            duration_secs
        } else {
            window.window_duration_secs
        };
        let stereo = window.stereo_44100;

        let inferred = tokio::task::spawn_blocking(move || {
            analyze_track_pcm(&id, &stereo, UMXHQ_SAMPLE_RATE, 2, backend.as_ref())
        })
        .await
        .ok()?;

        let analysis = match inferred {
            Ok(raw) => rebase_window_analysis(raw, window_start, full_duration),
            Err(err) => {
                tracing::debug!(
                    event = "automix_inference_skipped",
                    track_id = %track_id,
                    error = %err,
                    "automix ONNX inference unavailable or failed; falling back"
                );
                return cached;
            }
        };

        let final_analysis = match cached {
            Some(existing) if existing.analysis_version == AUTOMIX_ANALYSIS_VERSION => {
                merge_track_analyses(existing, analysis, is_outro)
            }
            _ => analysis,
        };
        self.save_analysis(final_analysis.clone()).await;
        Some(final_analysis)
    }

    /// Computes a [`TransitionPlan`] using cached or newly inferred track analyses, falling back
    /// seamlessly to `PlainCrossfadeFallback` when disabled, missing models, or missing `ort` dylib.
    #[allow(clippy::too_many_arguments)]
    pub async fn plan_transition(
        &self,
        automix_enabled: bool,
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
                outgoing_analysis = if let Some(stream) = outgoing_stream {
                    self.analyze_or_load_track(&cur.id, stream, true, outgoing_duration_secs)
                        .await
                } else {
                    self.get_cached_analysis(&cur.id).await
                };
            }
            if let Some(nxt) = next_track {
                let in_dur = nxt.duration_secs.map(|d| d as f64).unwrap_or(0.0);
                incoming_analysis = if let Some(stream) = incoming_stream {
                    self.analyze_or_load_track(&nxt.id, stream, false, in_dur)
                        .await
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
            analyzed_at: 1_700_000_000,
        }
    }

    #[test]
    fn ort_backend_returns_unavailable_without_panic_when_models_or_dylib_missing() {
        let dir = temp_automix_dir("missing_models");
        let backend = OrtAutomixBackend::new(dir.clone());
        assert!(!backend.models_ready());
        assert!(!backend.is_available());

        let mel = vec![0.0f32; 10 * 128];
        let err = backend
            .run_beat_this(&mel, 10, 128)
            .expect_err("missing dylib/model must return error without panicking");
        assert!(matches!(err, AutomixInferenceError::Unavailable { .. }));

        let mag = vec![0.0f32; 4 * 2 * 2049];
        let err2 = backend
            .run_umxhq_vocals(&mag, 4, 2, 2049)
            .expect_err("missing dylib/model must return error without panicking");
        assert!(matches!(err2, AutomixInferenceError::Unavailable { .. }));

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

        // Without models or cached analysis, Automix falls back cleanly to PlainCrossfadeFallback.
        let missing_plan = service
            .plan_transition(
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

        // With cached analyses in SQLite, TransitionPlanner produces BeatAlignedCrossfade even
        // when ONNX dylib is absent.
        service
            .save_analysis(synthetic_analysis(&t1.id, 120.0))
            .await;
        service
            .save_analysis(synthetic_analysis(&t2.id, 124.0))
            .await;

        let beat_plan = service
            .plan_transition(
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

        // When Automix is disabled, falls back to PlainCrossfadeFallback even with cached analyses.
        let disabled_plan = service
            .plan_transition(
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
}
