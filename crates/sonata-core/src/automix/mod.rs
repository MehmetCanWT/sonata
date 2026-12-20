//! Portable Automix audio analysis, model management, and transition planning engine.
//!
//! 1. **Analysis Contract** (`mod.rs`): Defines `AUTOMIX_ANALYSIS_VERSION`, `TrackAnalysis`,
//!    `BeatThisOutput`, `AutomixInferenceError`, the platform-neutral `AutomixInferenceBackend`
//!    trait, and the `analyze_track_pcm` orchestrator.
//! 2. **Pure-Rust DSP** (`dsp`): Computes Beat This log-Mel spectrograms, UMX-HQ stereo STFT
//!    magnitudes, beat/downbeat decoding, vocal-activity envelopes, intro/outro bounds, and RMS dB.
//! 3. **Model Lifecycle** (`models`): Manages `automix-models-v1` manifest fetching, `0o600`
//!    staged downloads with streaming `sha2::Sha256` verification, inspection, and deletion.
//! 4. **Transition Planning** (`planner`): Evaluates `CrossfadePolicy` bypasses, plain fallback,
//!    vocal-clash-aware downbeat cue selection, bar-aligned overlap, LoopMix fallback, and clamped tempo ratios.
//! 5. **LoopMix & Tempo Ramps** (`loopmix`, `stretch`): Plans click-free instrumental
//!    outro loops and computes clamped raised-cosine tempo ramp curves.

pub mod dsp;
pub mod loopmix;
pub mod models;
pub mod planner;
pub mod stretch;

use crate::redaction::sensitive_text;
use serde::{Deserialize, Serialize};
use std::time::{SystemTime, UNIX_EPOCH};
use thiserror::Error;

pub use loopmix::{plan_instrumental_loopmix, LoopMixBarCount, LoopMixPlan};
pub use models::{
    automix_model_download_url, delete_automix_models, download_automix_models,
    inspect_models_status, parse_sha256sums, verify_file_sha256, verify_installed_models,
    AutomixModelKind, AutomixModelManifestEntry, AutomixModelSpec, AutomixModelsManifest,
    AutomixModelsStatus, AUTOMIX_MODELS_MANIFEST_FILENAME, AUTOMIX_MODELS_MANIFEST_URL,
    AUTOMIX_MODELS_RELEASE_BASE_URL, AUTOMIX_MODELS_RELEASE_MISSING_CODE,
    AUTOMIX_MODELS_RELEASE_TAG, AUTOMIX_MODEL_SPECS, BEAT_THIS_MODEL_FILENAME,
    UMXHQ_VOCALS_MODEL_FILENAME,
};
pub use planner::{
    compute_octave_folded_tempo_ratio, TransitionKind, TransitionPlan, TransitionPlanner,
    TransitionPlannerInput, DEFAULT_AUTOMIX_OVERLAP_SECS, MAX_AUTOMIX_OVERLAP_SECS,
    MAX_TEMPO_RATIO, MIN_AUTOMIX_OVERLAP_SECS, MIN_TEMPO_RATIO, VOCAL_CLASH_THRESHOLD,
};
pub use stretch::compute_tempo_ramp_ratio;

/// Current persisted schema version for `TrackAnalysis` records in SQLite `track_analysis`.
pub const AUTOMIX_ANALYSIS_VERSION: u32 = 1;
/// Maximum audio window duration (seconds) decoded for partial intro/outro Automix analysis.
pub const AUTOMIX_DECODE_WINDOW_SECS: f64 = 45.0;

/// Persisted beat, downbeat, vocal-activity, structural cue, and loudness analysis for a track.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct TrackAnalysis {
    pub track_id: String,
    pub analysis_version: u32,
    pub duration_secs: f64,
    pub bpm: Option<f64>,
    pub beats: Vec<f64>,
    pub downbeats: Vec<f64>,
    pub vocal_activity: Vec<f32>,
    pub intro_end_secs: Option<f64>,
    pub outro_start_secs: Option<f64>,
    pub loudness_rms_db: f64,
    pub analyzed_at: i64,
}

/// Raw frame-level logits returned by `AutomixInferenceBackend::run_beat_this`.
#[derive(Debug, Clone, PartialEq)]
pub struct BeatThisOutput {
    pub beat_logits: Vec<f32>,
    pub downbeat_logits: Vec<f32>,
}

/// Typed errors returned during Automix PCM analysis and ONNX inference.
#[derive(Debug, Clone, PartialEq, Eq, Error)]
pub enum AutomixInferenceError {
    #[error("automix inference backend unavailable: {detail}")]
    Unavailable { detail: String },
    #[error("invalid PCM input for automix analysis: {detail}")]
    InvalidInput { detail: String },
    #[error("automix inference failed ({model}): {detail}")]
    InferenceFailed { model: &'static str, detail: String },
    #[error("invalid automix model output ({model}): {detail}")]
    InvalidOutput { model: &'static str, detail: String },
}

impl AutomixInferenceError {
    pub fn unavailable(detail: impl AsRef<str>) -> Self {
        Self::Unavailable {
            detail: sensitive_text(detail.as_ref()),
        }
    }

    pub fn invalid_input(detail: impl AsRef<str>) -> Self {
        Self::InvalidInput {
            detail: sensitive_text(detail.as_ref()),
        }
    }

    pub fn inference_failed(model: &'static str, detail: impl AsRef<str>) -> Self {
        Self::InferenceFailed {
            model,
            detail: sensitive_text(detail.as_ref()),
        }
    }

    pub fn invalid_output(model: &'static str, detail: impl AsRef<str>) -> Self {
        Self::InvalidOutput {
            model,
            detail: sensitive_text(detail.as_ref()),
        }
    }
}

/// Platform-neutral inference trait implemented by Linux/desktop and Android runtime adapters.
pub trait AutomixInferenceBackend: Send + Sync {
    /// Returns `true` when both ONNX models are loaded and ready for inference.
    fn is_available(&self) -> bool;

    /// Runs `beat_this_final0_q8.onnx` on a `[1, frames, n_mels]` row-major log-Mel spectrogram.
    fn run_beat_this(
        &self,
        mel: &[f32],
        frames: usize,
        n_mels: usize,
    ) -> Result<BeatThisOutput, AutomixInferenceError>;

    /// Runs `vocals_umxhq_int8.onnx` on a `[1, frames, channels, freq_bins]` row-major STFT
    /// magnitude tensor and returns `[1, frames, channels, freq_bins]` vocal magnitudes.
    fn run_umxhq_vocals(
        &self,
        mag: &[f32],
        frames: usize,
        channels: usize,
        freq_bins: usize,
    ) -> Result<Vec<f32>, AutomixInferenceError>;
}

/// Runs the full Automix DSP + ONNX analysis pipeline on interleaved `f32` PCM samples.
pub fn analyze_track_pcm(
    track_id: &str,
    interleaved_pcm: &[f32],
    sample_rate: u32,
    channels: u16,
    backend: &dyn AutomixInferenceBackend,
) -> Result<TrackAnalysis, AutomixInferenceError> {
    if track_id.trim().is_empty() {
        return Err(AutomixInferenceError::invalid_input(
            "track_id must not be empty",
        ));
    }
    if sample_rate == 0 || channels == 0 {
        return Err(AutomixInferenceError::invalid_input(
            "sample_rate and channels must be positive",
        ));
    }
    let ch = usize::from(channels);
    if interleaved_pcm.is_empty() || !interleaved_pcm.len().is_multiple_of(ch) {
        return Err(AutomixInferenceError::invalid_input(
            "interleaved PCM slice is empty or unaligned to channel count",
        ));
    }
    if !backend.is_available() {
        return Err(AutomixInferenceError::unavailable(
            "ONNX models are not loaded",
        ));
    }

    let total_frames = interleaved_pcm.len() / ch;
    let duration_secs = (total_frames as f64) / f64::from(sample_rate);
    let loudness_rms_db = dsp::compute_rms_db(interleaved_pcm);

    let mono_22k = dsp::downmix_and_resample_mono(
        interleaved_pcm,
        sample_rate,
        channels,
        dsp::BEAT_THIS_SAMPLE_RATE,
    );
    let (mel, mel_frames) = dsp::compute_beat_this_mel(&mono_22k);
    if mel_frames == 0 {
        return Err(AutomixInferenceError::invalid_input(
            "audio too short to produce Beat This spectrogram frames",
        ));
    }

    let beat_output = backend.run_beat_this(&mel, mel_frames, dsp::BEAT_THIS_N_MELS)?;
    if beat_output.beat_logits.len() != mel_frames
        || beat_output.downbeat_logits.len() != mel_frames
    {
        return Err(AutomixInferenceError::invalid_output(
            "beat_this",
            format!(
                "expected {mel_frames} frames, got beat={} downbeat={}",
                beat_output.beat_logits.len(),
                beat_output.downbeat_logits.len()
            ),
        ));
    }
    let decoded = dsp::decode_beat_this_activations(
        &beat_output.beat_logits,
        &beat_output.downbeat_logits,
        dsp::BEAT_THIS_FPS,
    );

    let stereo_44k = dsp::convert_and_resample_stereo(
        interleaved_pcm,
        sample_rate,
        channels,
        dsp::UMXHQ_SAMPLE_RATE,
    );
    let (mix_mag, stft_frames) = dsp::compute_umxhq_stft_mag(&stereo_44k);
    if stft_frames == 0 {
        return Err(AutomixInferenceError::invalid_input(
            "audio too short to produce UMX-HQ STFT frames",
        ));
    }
    let expected_mag_len = stft_frames * 2 * dsp::UMXHQ_FREQ_BINS;
    let vocals_mag = backend.run_umxhq_vocals(&mix_mag, stft_frames, 2, dsp::UMXHQ_FREQ_BINS)?;
    if vocals_mag.len() != expected_mag_len {
        return Err(AutomixInferenceError::invalid_output(
            "umxhq_vocals",
            format!(
                "expected {expected_mag_len} elements, got {}",
                vocals_mag.len()
            ),
        ));
    }

    let vocal_activity = dsp::compute_vocal_activity_envelope(
        &mix_mag,
        &vocals_mag,
        stft_frames,
        dsp::UMXHQ_SAMPLE_RATE,
        dsp::UMXHQ_HOP_LENGTH,
        dsp::VOCAL_ACTIVITY_HOP_SECS,
    );

    let (intro_end_secs, outro_start_secs) = dsp::detect_intro_outro_bounds(
        &mono_22k,
        dsp::BEAT_THIS_SAMPLE_RATE,
        &vocal_activity,
        dsp::VOCAL_ACTIVITY_HOP_SECS,
        duration_secs,
    );

    let analyzed_at = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0);

    Ok(TrackAnalysis {
        track_id: track_id.to_string(),
        analysis_version: AUTOMIX_ANALYSIS_VERSION,
        duration_secs,
        bpm: decoded.bpm,
        beats: decoded.beats,
        downbeats: decoded.downbeats,
        vocal_activity,
        intro_end_secs,
        outro_start_secs,
        loudness_rms_db,
        analyzed_at,
    })
}

/// Shifts window-relative `TrackAnalysis` timestamps into full-track coordinates.
pub fn rebase_window_analysis(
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
        let prefix_bins = (window_start_secs / dsp::VOCAL_ACTIVITY_HOP_SECS).round() as usize;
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
pub fn merge_track_analyses(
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
        if cutoff.is_finite() {
            let start_bin = ((cutoff.max(0.0) / dsp::VOCAL_ACTIVITY_HOP_SECS).floor() as usize)
                .min(incoming.vocal_activity.len());
            if merged.vocal_activity.len() < incoming.vocal_activity.len() {
                merged
                    .vocal_activity
                    .resize(incoming.vocal_activity.len(), 0.0);
            }
            merged.vocal_activity[start_bin..incoming.vocal_activity.len()]
                .copy_from_slice(&incoming.vocal_activity[start_bin..]);
        } else if incoming.vocal_activity.len() > merged.vocal_activity.len() {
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

/// Returns `true` when `analysis` already covers the requested intro or outro window.
pub fn cached_covers_window(analysis: &TrackAnalysis, is_outro: bool, duration_secs: f64) -> bool {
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

#[cfg(test)]
mod tests {
    use super::*;
    use std::f64::consts::PI;

    struct MockAutomixBackend {
        available: bool,
    }

    impl AutomixInferenceBackend for MockAutomixBackend {
        fn is_available(&self) -> bool {
            self.available
        }

        fn run_beat_this(
            &self,
            mel: &[f32],
            frames: usize,
            n_mels: usize,
        ) -> Result<BeatThisOutput, AutomixInferenceError> {
            assert_eq!(n_mels, dsp::BEAT_THIS_N_MELS);
            assert_eq!(mel.len(), frames * n_mels);
            let mut beat_logits = vec![-6.0f32; frames];
            let mut downbeat_logits = vec![-6.0f32; frames];
            // 120 BPM at 50 fps -> beat every 25 frames, downbeat every 100 frames.
            for idx in (25..frames).step_by(25) {
                beat_logits[idx] = 6.0;
                if (idx - 25) % 100 == 0 {
                    downbeat_logits[idx] = 6.0;
                }
            }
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
            assert_eq!(channels, 2);
            assert_eq!(freq_bins, dsp::UMXHQ_FREQ_BINS);
            assert_eq!(mag.len(), frames * channels * freq_bins);

            // Simulate vocals active in seconds 3..7 (out of 10s), instrumental elsewhere.
            let mut out = vec![0.0f32; mag.len()];
            let frames_per_sec =
                (f64::from(dsp::UMXHQ_SAMPLE_RATE) / (dsp::UMXHQ_HOP_LENGTH as f64)) as usize;
            let active_start = 3 * frames_per_sec;
            let active_end = 7 * frames_per_sec;
            for f in 0..frames {
                let scale = if (active_start..active_end).contains(&f) {
                    0.85
                } else {
                    0.05
                };
                let start = f * channels * freq_bins;
                let end = start + channels * freq_bins;
                for (dst, &src) in out[start..end].iter_mut().zip(mag[start..end].iter()) {
                    *dst = src * scale;
                }
            }
            Ok(out)
        }
    }

    #[test]
    fn analyze_track_pcm_orchestrates_dsp_and_mock_backend() {
        let sample_rate = 44_100u32;
        let duration_secs = 10usize;
        let total_frames = (sample_rate as usize) * duration_secs;
        let mut stereo = Vec::with_capacity(total_frames * 2);
        // 1 kHz stereo tone inside 150..4500 Hz vocal band.
        for i in 0..total_frames {
            let s = 0.5 * ((2.0 * PI * 1_000.0 * (i as f64) / f64::from(sample_rate)).sin() as f32);
            stereo.push(s);
            stereo.push(s);
        }

        let backend = MockAutomixBackend { available: true };
        let analysis = analyze_track_pcm("test-track-1", &stereo, sample_rate, 2, &backend)
            .expect("analyze_track_pcm succeeds");

        assert_eq!(analysis.track_id, "test-track-1");
        assert_eq!(analysis.analysis_version, AUTOMIX_ANALYSIS_VERSION);
        assert!((analysis.duration_secs - 10.0).abs() < 1e-6);
        assert!((analysis.bpm.unwrap() - 120.0).abs() < 1e-3);
        assert!(!analysis.beats.is_empty());
        assert!(!analysis.downbeats.is_empty());
        assert!(analysis.vocal_activity.len() >= 10);
        assert!(analysis.vocal_activity[0] < 0.2);
        assert!(analysis.vocal_activity[4] > 0.7);
        assert!(analysis.vocal_activity[8] < 0.2);
        assert_eq!(analysis.intro_end_secs, Some(3.0));
        assert_eq!(analysis.outro_start_secs, Some(7.0));
        assert!(analysis.loudness_rms_db > -15.0 && analysis.loudness_rms_db < -5.0);
    }

    #[test]
    fn analyze_track_pcm_rejects_unavailable_backend_and_bad_pcm() {
        let offline = MockAutomixBackend { available: false };
        let pcm = vec![0.1f32; 4096];
        let err = analyze_track_pcm("test-track-1", &pcm, 44_100, 2, &offline)
            .expect_err("unavailable backend must fail");
        assert!(matches!(err, AutomixInferenceError::Unavailable { .. }));

        let online = MockAutomixBackend { available: true };
        let unaligned = vec![0.1f32; 3];
        let err_bad = analyze_track_pcm("test-track-1", &unaligned, 44_100, 2, &online)
            .expect_err("unaligned PCM must fail");
        assert!(matches!(
            err_bad,
            AutomixInferenceError::InvalidInput { .. }
        ));
    }

    #[test]
    fn merge_track_analyses_splices_outro_vocals_when_existing_is_at_least_as_long() {
        let existing = TrackAnalysis {
            track_id: "test-track-1".to_string(),
            analysis_version: AUTOMIX_ANALYSIS_VERSION,
            duration_secs: 180.0,
            bpm: Some(120.0),
            beats: vec![1.0, 2.0, 3.0],
            downbeats: vec![1.0],
            vocal_activity: {
                let mut v = vec![0.1; 180];
                v[5] = 0.85;
                v
            },
            intro_end_secs: Some(15.0),
            outro_start_secs: None,
            loudness_rms_db: -12.0,
            analyzed_at: 100,
        };
        let mut outro_vocals = vec![0.0; 180];
        for slot in &mut outro_vocals[140..170] {
            *slot = 0.92;
        }
        let incoming = TrackAnalysis {
            track_id: "test-track-1".to_string(),
            analysis_version: AUTOMIX_ANALYSIS_VERSION,
            duration_secs: 180.0,
            bpm: Some(120.0),
            beats: vec![135.2, 136.2, 179.0],
            downbeats: vec![135.2],
            vocal_activity: outro_vocals,
            intro_end_secs: None,
            outro_start_secs: Some(170.0),
            loudness_rms_db: -12.0,
            analyzed_at: 200,
        };

        let merged = merge_track_analyses(existing, incoming, true);
        assert_eq!(merged.vocal_activity.len(), 180);
        assert!((merged.vocal_activity[5] - 0.85).abs() < 1e-6);
        assert!((merged.vocal_activity[145] - 0.92).abs() < 1e-6);
        assert_eq!(merged.outro_start_secs, Some(170.0));
        assert_eq!(merged.intro_end_secs, Some(15.0));
    }
}
