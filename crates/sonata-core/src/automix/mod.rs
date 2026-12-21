//! Portable Automix audio analysis, model verification, and transition planning engine.
//!
//! 1. **Analysis Contract** (`mod.rs`): Defines `AUTOMIX_ANALYSIS_VERSION`, `TrackAnalysis`,
//!    `AutomixInferenceError`, the platform-neutral `AutomixInferenceBackend` trait (`run_cadence`),
//!    and the `analyze_track_pcm` orchestrator.
//! 2. **Pure-Rust DSP** (`dsp`): Computes Sonata 128-bin (`22050 Hz`) and Verse 80-bin (`16000 Hz`)
//!    Slaney log-Mel spectrograms, spectral-flux beats/downbeats, vocal envelopes, intro/outro
//!    bounds, Camelot harmony scoring, and RMS dB.
//! 3. **Model Verification** (`models`, `sonata_models`): Hosts the 3-model Sonata catalog
//!    (`Motif v2`, `Cadence v1`, `Verse v1`), SHA-256 verification, atomic staging, and legacy cleanup.
//! 4. **Transition Planning** (`planner`): Evaluates `CrossfadePolicy` bypasses, plain fallback,
//!    vocal-clash-aware downbeat cue selection, bar-aligned overlap, LoopMix fallback, and clamped tempo ratios.
//! 5. **LoopMix & Tempo Ramps** (`loopmix`, `stretch`): Plans click-free instrumental
//!    outro loops and computes clamped raised-cosine tempo ramp curves.

pub mod dsp;
pub mod loopmix;
pub mod models;
pub mod planner;
pub mod sonata_models;
pub mod stretch;

use crate::redaction::sensitive_text;
use serde::{Deserialize, Serialize};
use std::time::{SystemTime, UNIX_EPOCH};
use thiserror::Error;

pub use loopmix::{plan_instrumental_loopmix, LoopMixBarCount, LoopMixPlan};
pub use models::{
    compute_file_sha256_hex, ensure_regular_non_symlink, is_safe_single_filename, parse_sha256sums,
    verify_and_commit_staged_model, verify_file_sha256,
};
pub use planner::{
    compute_octave_folded_tempo_ratio, TransitionKind, TransitionPlan, TransitionPlanner,
    TransitionPlannerInput, DEFAULT_AUTOMIX_OVERLAP_SECS, MAX_AUTOMIX_OVERLAP_SECS,
    MAX_TEMPO_RATIO, MIN_AUTOMIX_OVERLAP_SECS, MIN_TEMPO_RATIO, VOCAL_CLASH_THRESHOLD,
};
pub use sonata_models::{
    cleanup_legacy_models, ensure_sonata_models_from_dir, inspect_sonata_models_status,
    verify_or_install_sonata_model_bytes, CadenceOutput, MotifAnalysis, SonataModelEntryStatus,
    SonataModelKind, SonataModelSpec, SonataModelsStatus, CADENCE_HF_URL, CADENCE_MODEL_FILENAME,
    CADENCE_MODEL_SHA256, CADENCE_MODEL_SIZE_BYTES, CADENCE_MODEL_VERSION, CADENCE_RELEASE_TAG,
    CAMELOT_LABELS, MOTIF_GENRE_LABELS, MOTIF_HF_URL, MOTIF_MODEL_FILENAME, MOTIF_MODEL_SHA256,
    MOTIF_MODEL_SIZE_BYTES, MOTIF_MODEL_VERSION, MOTIF_MOOD_LABELS, MOTIF_RELEASE_TAG,
    SONATA_MODEL_SPECS, VERSE_BLANK_ID, VERSE_HF_URL, VERSE_MODEL_FILENAME, VERSE_MODEL_SHA256,
    VERSE_MODEL_SIZE_BYTES, VERSE_MODEL_VERSION, VERSE_OUTPUT_FPS, VERSE_RELEASE_TAG, VERSE_VOCAB,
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
    #[serde(default)]
    pub camelot_key: Option<String>,
    #[serde(default)]
    pub model_version: Option<u32>,
    pub analyzed_at: i64,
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
    /// Returns `true` when Sonata Cadence v1 is loaded and ready for inference.
    fn is_available(&self) -> bool;

    /// Runs Sonata Cadence v1 (`sonata_cadence_v1_fp16.onnx`) on a `[1, frames, 128]` Mel tensor.
    fn run_cadence(
        &self,
        mel: &[f32],
        frames: usize,
        n_mels: usize,
    ) -> Result<CadenceOutput, AutomixInferenceError>;
}

/// Runs the Sonata Cadence v1 analysis pipeline from a precomputed `[mel_frames, 128]`
/// Slaney log-Mel spectrogram and its corresponding 22.05 kHz mono PCM samples.
pub fn analyze_track_mel_with_cadence(
    track_id: &str,
    mono_22k: &[f32],
    mel: &[f32],
    mel_frames: usize,
    duration_secs: f64,
    loudness_rms_db: f64,
    backend: &dyn AutomixInferenceBackend,
) -> Result<TrackAnalysis, AutomixInferenceError> {
    if track_id.trim().is_empty() {
        return Err(AutomixInferenceError::invalid_input(
            "track_id must not be empty",
        ));
    }
    if mono_22k.is_empty() {
        return Err(AutomixInferenceError::invalid_input(
            "mono_22k PCM slice must not be empty",
        ));
    }
    let expected_mel_len = mel_frames.saturating_mul(dsp::SONATA_MEL_N_MELS);
    if mel_frames == 0 || mel.len() != expected_mel_len {
        return Err(AutomixInferenceError::invalid_input(
            "mel slice does not match [mel_frames, 128]",
        ));
    }
    if !backend.is_available() {
        return Err(AutomixInferenceError::unavailable(
            "ONNX models are not loaded",
        ));
    }

    let cadence = backend.run_cadence(mel, mel_frames, dsp::SONATA_MEL_N_MELS)?;
    if cadence.vocal_activity.is_empty() || cadence.section_energy.is_empty() {
        return Err(AutomixInferenceError::invalid_output(
            "cadence",
            "vocal_activity and section_energy must not be empty",
        ));
    }
    let decoded = if !cadence.beat_logits.is_empty() && !cadence.downbeat_logits.is_empty() {
        let neural = dsp::decode_cadence_v2_beats(
            &cadence.beat_logits,
            &cadence.downbeat_logits,
            &cadence.tempo_probs,
            dsp::SONATA_MEL_FPS,
        );
        if neural.beats.len() >= 2 {
            neural
        } else {
            dsp::estimate_beats_from_mel_and_energy(
                mel,
                mel_frames,
                dsp::SONATA_MEL_N_MELS,
                &cadence.section_energy,
                dsp::SONATA_MEL_FPS,
            )
        }
    } else {
        dsp::estimate_beats_from_mel_and_energy(
            mel,
            mel_frames,
            dsp::SONATA_MEL_N_MELS,
            &cadence.section_energy,
            dsp::SONATA_MEL_FPS,
        )
    };
    let effective_loudness_db =
        dsp::mean_finite_lufs(&cadence.loudness_lufs).unwrap_or(loudness_rms_db);
    let vocal_activity = dsp::downsample_cadence_vocal_activity(
        &cadence.vocal_activity,
        dsp::SONATA_MEL_FPS,
        dsp::VOCAL_ACTIVITY_HOP_SECS,
    );
    let (intro_end_secs, outro_start_secs) = dsp::detect_intro_outro_bounds(
        mono_22k,
        dsp::SONATA_MEL_SAMPLE_RATE,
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
        loudness_rms_db: effective_loudness_db,
        camelot_key: Some(cadence.top_camelot_key().to_owned()),
        model_version: Some(cadence.model_version),
        analyzed_at,
    })
}

/// Runs the Sonata Cadence v1 Automix analysis pipeline on interleaved `f32` PCM samples.
pub fn analyze_track_pcm_with_cadence(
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
        dsp::SONATA_MEL_SAMPLE_RATE,
    );
    let (mel, mel_frames) = dsp::compute_sonata_mel_128(&mono_22k);
    if mel_frames == 0 {
        return Err(AutomixInferenceError::invalid_input(
            "audio too short to produce Cadence spectrogram frames",
        ));
    }

    analyze_track_mel_with_cadence(
        track_id,
        &mono_22k,
        &mel,
        mel_frames,
        duration_secs,
        loudness_rms_db,
        backend,
    )
}

/// Runs the Sonata Cadence v1 Automix DSP + ONNX analysis pipeline on interleaved `f32` PCM.
pub fn analyze_track_pcm(
    track_id: &str,
    interleaved_pcm: &[f32],
    sample_rate: u32,
    channels: u16,
    backend: &dyn AutomixInferenceBackend,
) -> Result<TrackAnalysis, AutomixInferenceError> {
    analyze_track_pcm_with_cadence(track_id, interleaved_pcm, sample_rate, channels, backend)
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
        analysis.intro_end_secs = None;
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
    if merged.camelot_key.is_none() {
        merged.camelot_key = incoming.camelot_key;
    }
    if incoming.model_version.is_some() {
        merged.model_version = incoming.model_version;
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

    struct MockCadenceBackend {
        available: bool,
    }

    impl AutomixInferenceBackend for MockCadenceBackend {
        fn is_available(&self) -> bool {
            self.available
        }

        fn run_cadence(
            &self,
            _mel: &[f32],
            frames: usize,
            n_mels: usize,
        ) -> Result<CadenceOutput, AutomixInferenceError> {
            assert_eq!(n_mels, dsp::SONATA_MEL_N_MELS);
            let mut vocal_activity = vec![0.05f32; frames];
            // Seconds 3..7 active vocals at 50 fps.
            for slot in vocal_activity
                .iter_mut()
                .take(frames.min(350))
                .skip(150.min(frames))
            {
                *slot = 0.85;
            }
            let mut camelot_probs = [0.0f32; 24];
            camelot_probs[7] = 0.88; // 8A
            Ok(CadenceOutput {
                model_version: CADENCE_MODEL_VERSION,
                vocal_activity,
                section_energy: vec![0.6; frames],
                camelot_probs,
                beat_logits: Vec::new(),
                downbeat_logits: Vec::new(),
                tempo_probs: Vec::new(),
                loudness_lufs: Vec::new(),
            })
        }
    }

    #[test]
    fn analyze_track_pcm_orchestrates_cadence_and_populates_camelot_key() {
        let sr = 22_050u32;
        let len = sr as usize * 10;
        let mut mono = vec![0.0f32; len];
        for (i, sample) in mono.iter_mut().enumerate() {
            let beat_pos = i % (sr as usize / 2);
            if beat_pos < 400 {
                *sample = 0.8 * ((2.0 * PI * 100.0 * (i as f64) / f64::from(sr)).sin() as f32);
            }
        }
        let analysis = analyze_track_pcm(
            "cad-1",
            &mono,
            sr,
            1,
            &MockCadenceBackend { available: true },
        )
        .expect("analyze_track_pcm succeeds");

        assert_eq!(analysis.track_id, "cad-1");
        assert_eq!(analysis.analysis_version, AUTOMIX_ANALYSIS_VERSION);
        assert!((analysis.duration_secs - 10.0).abs() < 1e-6);
        assert_eq!(analysis.camelot_key.as_deref(), Some("8A"));
        assert_eq!(analysis.model_version, Some(CADENCE_MODEL_VERSION));
        assert!(analysis.bpm.is_some());
        assert!(!analysis.beats.is_empty());
        assert!(!analysis.downbeats.is_empty());
        assert!(analysis.vocal_activity.len() >= 10);
        assert!(analysis.vocal_activity[0] < 0.2);
        assert!(analysis.vocal_activity[4] > 0.7);
        assert!(analysis.vocal_activity[8] < 0.2);
        assert_eq!(analysis.intro_end_secs, Some(3.0));
        assert_eq!(analysis.outro_start_secs, Some(7.0));
    }

    #[test]
    fn analyze_track_pcm_rejects_unavailable_backend_and_bad_pcm() {
        let offline = MockCadenceBackend { available: false };
        let pcm = vec![0.1f32; 4096];
        let err = analyze_track_pcm("test-track-1", &pcm, 44_100, 2, &offline)
            .expect_err("unavailable backend must fail");
        assert!(matches!(err, AutomixInferenceError::Unavailable { .. }));

        let online = MockCadenceBackend { available: true };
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
            camelot_key: Some("8A".to_string()),
            model_version: Some(CADENCE_MODEL_VERSION),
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
            camelot_key: Some("8A".to_string()),
            model_version: Some(CADENCE_MODEL_VERSION),
            analyzed_at: 200,
        };

        let merged = merge_track_analyses(existing, incoming, true);
        assert_eq!(merged.vocal_activity.len(), 180);
        assert!((merged.vocal_activity[5] - 0.85).abs() < 1e-6);
        assert!((merged.vocal_activity[145] - 0.92).abs() < 1e-6);
        assert_eq!(merged.outro_start_secs, Some(170.0));
        assert_eq!(merged.intro_end_secs, Some(15.0));
        assert_eq!(merged.camelot_key.as_deref(), Some("8A"));
        assert_eq!(merged.model_version, Some(CADENCE_MODEL_VERSION));
    }

    #[test]
    fn rebase_window_analysis_clears_intro_end_for_outro_window() {
        let raw = TrackAnalysis {
            track_id: "outro-1".to_string(),
            analysis_version: AUTOMIX_ANALYSIS_VERSION,
            duration_secs: 45.0,
            bpm: Some(120.0),
            beats: vec![1.0, 1.5],
            downbeats: vec![1.0],
            vocal_activity: vec![0.4, 0.5],
            intro_end_secs: Some(4.0),
            outro_start_secs: Some(38.0),
            loudness_rms_db: -12.0,
            camelot_key: Some("8A".to_string()),
            model_version: Some(CADENCE_MODEL_VERSION),
            analyzed_at: 100,
        };
        let rebased = rebase_window_analysis(raw, 135.0, 180.0);
        assert_eq!(rebased.duration_secs, 180.0);
        assert_eq!(rebased.intro_end_secs, None);
        assert_eq!(rebased.outro_start_secs, Some(173.0));
        assert_eq!(rebased.beats, vec![136.0, 136.5]);
        assert_eq!(rebased.downbeats, vec![136.0]);
    }
}
