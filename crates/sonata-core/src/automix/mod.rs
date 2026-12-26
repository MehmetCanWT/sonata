//! Portable Automix audio analysis, model verification, and transition planning engine.
//!
//! 1. **Analysis Contract** (`mod.rs`): Defines `AUTOMIX_ANALYSIS_VERSION`, `TrackAnalysis`,
//!    `AutomixInferenceError`, the platform-neutral `AutomixInferenceBackend` trait (`run_beat_this`,
//!    `run_silero_vad`), and the `analyze_track_pcm` orchestrator.
//! 2. **Pure-Rust DSP** (`dsp`): Computes 128-bin (`22050 Hz`) Mel spectrograms for Beat This!,
//!    64-bin (`48000 Hz`) log-Mel dB spectrograms for CLAP, beat/downbeat decoding, VAD bucketing,
//!    Krumhansl-Schmuckler Camelot key estimation, intro/outro bounds, and RMS dB.
//! 3. **Model Verification & Updates** (`models`, `sonata_models`, `hf_updater`): Hosts the
//!    3-model open-license Hugging Face catalog (`CLAP Audio`, `Beat This!`, `Silero VAD`),
//!    SHA-256 verification, atomic staging, automatic latest-revision updates, and legacy cleanup.
//! 4. **Transition Planning** (`planner`): Evaluates `CrossfadePolicy` bypasses, plain fallback,
//!    vocal-clash-aware downbeat cue selection, bar-aligned overlap, LoopMix fallback, and clamped tempo ratios.
//! 5. **LoopMix & Tempo Ramps** (`loopmix`, `stretch`): Plans click-free instrumental
//!    outro loops and computes clamped raised-cosine tempo ramp curves.

pub mod dsp;
pub mod hf_updater;
pub mod loopmix;
pub mod models;
pub mod planner;
pub mod sonata_models;
pub mod stretch;

use crate::redaction::sensitive_text;
use serde::{Deserialize, Serialize};
use std::time::{SystemTime, UNIX_EPOCH};
use thiserror::Error;

pub use hf_updater::{download_or_update_model, fetch_remote_model_info, sync_all_hf_models};
pub use loopmix::{plan_instrumental_loopmix, LoopMixBarCount, LoopMixPlan};
pub use models::{
    compute_file_sha256_hex, ensure_regular_non_symlink, is_safe_single_filename,
    verify_and_commit_staged_model, verify_file_sha256,
};
pub use planner::{
    compute_octave_folded_tempo_ratio, TransitionKind, TransitionPlan, TransitionPlanner,
    TransitionPlannerInput, DEFAULT_AUTOMIX_OVERLAP_SECS, MAX_AUTOMIX_OVERLAP_SECS,
    MAX_TEMPO_RATIO, MIN_AUTOMIX_OVERLAP_SECS, MIN_TEMPO_RATIO, VOCAL_CLASH_THRESHOLD,
};
pub use sonata_models::{
    f16_bits_to_f32, f32_to_f16_bits, inspect_sonata_models_status, install_hf_model_bytes,
    load_hf_models_state, needs_update_check, parse_hf_model_revision, parse_hf_tree_entry,
    save_hf_models_state, validate_hf_repo_id, validate_hf_revision, BeatThisOutput, ClapAnalysis,
    ClapAnchorBank, HfInstalledModelState, HfModelsState, HfRemoteFileInfo, HfUpdateCheckResult,
    HfUpdateStatus, SileroVadOutput, SonataModelEntryStatus, SonataModelKind, SonataModelSpec,
    SonataModelsStatus, BEAT_THIS_DEFAULT_REVISION, BEAT_THIS_DEFAULT_SHA256,
    BEAT_THIS_DEFAULT_SIZE_BYTES, BEAT_THIS_HF_FILE_PATH, BEAT_THIS_HF_REPO, BEAT_THIS_HF_URL,
    BEAT_THIS_MAX_SIZE_BYTES, BEAT_THIS_MODEL_FILENAME, BEAT_THIS_MODEL_VERSION, CAMELOT_LABELS,
    CLAP_ANCHOR_FILENAME, CLAP_ANCHOR_LABELS_FILENAME, CLAP_AUDIO_DEFAULT_REVISION,
    CLAP_AUDIO_DEFAULT_SHA256, CLAP_AUDIO_DEFAULT_SIZE_BYTES, CLAP_AUDIO_HF_FILE_PATH,
    CLAP_AUDIO_HF_REPO, CLAP_AUDIO_HF_URL, CLAP_AUDIO_MAX_SIZE_BYTES, CLAP_AUDIO_MODEL_FILENAME,
    CLAP_AUDIO_MODEL_VERSION, CLAP_EMBEDDING_DIM, HF_MODELS_STATE_FILENAME,
    HF_MODELS_STATE_SCHEMA_VERSION, HF_UPDATE_CHECK_INTERVAL_SECS, SILERO_VAD_DEFAULT_REVISION,
    SILERO_VAD_DEFAULT_SHA256, SILERO_VAD_DEFAULT_SIZE_BYTES, SILERO_VAD_HF_FILE_PATH,
    SILERO_VAD_HF_REPO, SILERO_VAD_HF_URL, SILERO_VAD_MAX_SIZE_BYTES, SILERO_VAD_MODEL_FILENAME,
    SILERO_VAD_MODEL_VERSION, SONATA_MODEL_SPECS,
};
pub use stretch::compute_tempo_ramp_ratio;

/// Current persisted schema version for `TrackAnalysis` records in SQLite `track_analysis`.
pub const AUTOMIX_ANALYSIS_VERSION: u32 = 1;
/// Maximum audio window duration (seconds) decoded for partial intro/outro Automix analysis.
pub const AUTOMIX_DECODE_WINDOW_SECS: f64 = 45.0;
/// Default streaming loudness target (dBFS / LUFS equivalent) used for RMS fallback normalization.
pub const DEFAULT_TARGET_LUFS: f64 = -14.0;

/// Computes a clamped fallback gain adjustment (dB) from a track's analyzed `loudness_rms_db`
/// when embedded ReplayGain / R128 tags are absent.
///
/// Returns `None` for non-finite values or silence/clipping outliers outside `[-45.0, -1.0]`.
pub fn lufs_fallback_gain_db(loudness_rms_db: f64, target_lufs: f64) -> Option<f64> {
    if !loudness_rms_db.is_finite()
        || !target_lufs.is_finite()
        || !(-45.0..=-1.0).contains(&loudness_rms_db)
    {
        return None;
    }
    Some((target_lufs - loudness_rms_db).clamp(-12.0, 9.0))
}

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
    /// Returns `true` when Beat This! is loaded and ready for inference.
    fn is_available(&self) -> bool;

    /// Runs Beat This! small0 (`beat_this_small0.onnx`) on a `[1, frames, 128]` Mel tensor.
    fn run_beat_this(
        &self,
        mel: &[f32],
        frames: usize,
        n_mels: usize,
    ) -> Result<BeatThisOutput, AutomixInferenceError>;

    /// Runs Silero VAD (`silero_vad_int8.onnx`) on 16 kHz mono PCM samples.
    fn run_silero_vad(&self, mono_16k: &[f32]) -> Result<SileroVadOutput, AutomixInferenceError>;
}

/// Runs Beat This! + Silero VAD + pure-Rust Camelot key estimation from a precomputed
/// `[mel_frames, 128]` Slaney log-Mel spectrogram and its corresponding mono PCM slices.
#[allow(clippy::too_many_arguments)]
pub fn analyze_track_mel_with_beat_this(
    track_id: &str,
    mono_22k: &[f32],
    mono_16k: &[f32],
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

    let beat_out = backend.run_beat_this(mel, mel_frames, dsp::SONATA_MEL_N_MELS)?;
    let decoded = if !beat_out.beat_logits.is_empty() {
        let neural = dsp::decode_beat_this_logits(
            &beat_out.beat_logits,
            &beat_out.downbeat_logits,
            dsp::SONATA_MEL_FPS,
        );
        if neural.beats.len() >= 2 {
            neural
        } else {
            dsp::estimate_beats_from_mel_and_energy(
                mel,
                mel_frames,
                dsp::SONATA_MEL_N_MELS,
                &[],
                dsp::SONATA_MEL_FPS,
            )
        }
    } else {
        dsp::estimate_beats_from_mel_and_energy(
            mel,
            mel_frames,
            dsp::SONATA_MEL_N_MELS,
            &[],
            dsp::SONATA_MEL_FPS,
        )
    };

    let vocal_activity = if !mono_16k.is_empty() {
        match backend.run_silero_vad(mono_16k) {
            Ok(vad) if !vad.vocal_activity.is_empty() => {
                let frame_secs = duration_secs / (vad.vocal_activity.len() as f64);
                dsp::downsample_vad_probs(
                    &vad.vocal_activity,
                    frame_secs,
                    dsp::VOCAL_ACTIVITY_HOP_SECS,
                )
            }
            Ok(_) | Err(_) => Vec::new(),
        }
    } else {
        Vec::new()
    };

    let camelot_key = dsp::estimate_camelot_key_from_pcm(mono_22k, dsp::SONATA_MEL_SAMPLE_RATE);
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
        loudness_rms_db,
        camelot_key,
        model_version: Some(beat_out.model_version),
        analyzed_at,
    })
}

/// Runs the Beat This! + Silero VAD + pure-Rust Camelot/RMS Automix pipeline on interleaved `f32` PCM.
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
        dsp::SONATA_MEL_SAMPLE_RATE,
    );
    let mono_16k = dsp::downmix_and_resample_mono(
        interleaved_pcm,
        sample_rate,
        channels,
        dsp::SILERO_SAMPLE_RATE,
    );
    let (mel, mel_frames) = dsp::compute_sonata_mel_128(&mono_22k);
    if mel_frames == 0 {
        return Err(AutomixInferenceError::invalid_input(
            "audio too short to produce Beat This! spectrogram frames",
        ));
    }

    analyze_track_mel_with_beat_this(
        track_id,
        &mono_22k,
        &mono_16k,
        &mel,
        mel_frames,
        duration_secs,
        loudness_rms_db,
        backend,
    )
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
    if existing.model_version != Some(BEAT_THIS_MODEL_VERSION)
        && incoming.model_version == Some(BEAT_THIS_MODEL_VERSION)
    {
        return incoming;
    }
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
    if incoming.loudness_rms_db.is_finite() {
        merged.loudness_rms_db = if merged.loudness_rms_db.is_finite() {
            0.5 * (merged.loudness_rms_db + incoming.loudness_rms_db)
        } else {
            incoming.loudness_rms_db
        };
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
    if analysis.analysis_version != AUTOMIX_ANALYSIS_VERSION
        || analysis.model_version != Some(BEAT_THIS_MODEL_VERSION)
        || analysis.beats.len() < 2
    {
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
            _mel: &[f32],
            frames: usize,
            n_mels: usize,
        ) -> Result<BeatThisOutput, AutomixInferenceError> {
            assert_eq!(n_mels, dsp::SONATA_MEL_N_MELS);
            let mut beat_logits = vec![-5.0f32; frames];
            let mut downbeat_logits = vec![-5.0f32; frames];
            for k in (0..frames).step_by(25) {
                beat_logits[k] = 4.0;
                if k % 100 == 0 {
                    downbeat_logits[k] = 4.0;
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
            mono_16k: &[f32],
        ) -> Result<SileroVadOutput, AutomixInferenceError> {
            let chunks = (mono_16k.len() / 512).max(1);
            let mut vocal_activity = vec![0.05f32; chunks];
            // Mark roughly seconds 3..7 out of 10 s as active vocals.
            let start = (chunks * 3) / 10;
            let end = (chunks * 7) / 10;
            for slot in vocal_activity.iter_mut().take(end).skip(start) {
                *slot = 0.85;
            }
            Ok(SileroVadOutput {
                model_version: SILERO_VAD_MODEL_VERSION,
                vocal_activity,
            })
        }
    }

    #[test]
    fn analyze_track_pcm_orchestrates_beat_this_vad_and_camelot() {
        let sr = 22_050u32;
        let len = sr as usize * 10;
        let mut mono = vec![0.0f32; len];
        for (i, sample) in mono.iter_mut().enumerate() {
            let t = (i as f64) / f64::from(sr);
            let chord = (2.0 * PI * 261.63 * t).sin()
                + (2.0 * PI * 329.63 * t).sin()
                + (2.0 * PI * 392.00 * t).sin();
            *sample = 0.25 * (chord as f32);
        }
        let analysis = analyze_track_pcm(
            "bt-1",
            &mono,
            sr,
            1,
            &MockAutomixBackend { available: true },
        )
        .expect("analyze_track_pcm succeeds");

        assert_eq!(analysis.track_id, "bt-1");
        assert_eq!(analysis.analysis_version, AUTOMIX_ANALYSIS_VERSION);
        assert!((analysis.duration_secs - 10.0).abs() < 1e-6);
        assert_eq!(analysis.camelot_key.as_deref(), Some("8B"));
        assert_eq!(analysis.model_version, Some(BEAT_THIS_MODEL_VERSION));
        assert_eq!(analysis.bpm, Some(120.0));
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
            camelot_key: Some("8A".to_string()),
            model_version: Some(BEAT_THIS_MODEL_VERSION),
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
            model_version: Some(BEAT_THIS_MODEL_VERSION),
            analyzed_at: 200,
        };

        let merged = merge_track_analyses(existing, incoming, true);
        assert_eq!(merged.vocal_activity.len(), 180);
        assert!((merged.vocal_activity[5] - 0.85).abs() < 1e-6);
        assert!((merged.vocal_activity[145] - 0.92).abs() < 1e-6);
        assert_eq!(merged.outro_start_secs, Some(170.0));
        assert_eq!(merged.intro_end_secs, Some(15.0));
        assert_eq!(merged.camelot_key.as_deref(), Some("8A"));
        assert_eq!(merged.model_version, Some(BEAT_THIS_MODEL_VERSION));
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
            model_version: Some(BEAT_THIS_MODEL_VERSION),
            analyzed_at: 100,
        };
        let rebased = rebase_window_analysis(raw, 135.0, 180.0);
        assert_eq!(rebased.duration_secs, 180.0);
        assert_eq!(rebased.intro_end_secs, None);
        assert_eq!(rebased.outro_start_secs, Some(173.0));
        assert_eq!(rebased.beats, vec![136.0, 136.5]);
        assert_eq!(rebased.downbeats, vec![136.0]);
    }

    #[test]
    fn cached_covers_window_rejects_stale_model_version() {
        let base = TrackAnalysis {
            track_id: "cache-v".to_string(),
            analysis_version: AUTOMIX_ANALYSIS_VERSION,
            duration_secs: 40.0,
            bpm: Some(120.0),
            beats: vec![1.0, 1.5, 2.0],
            downbeats: vec![1.0],
            vocal_activity: vec![0.1; 40],
            intro_end_secs: Some(3.0),
            outro_start_secs: Some(35.0),
            loudness_rms_db: -12.0,
            camelot_key: Some("8A".to_string()),
            model_version: Some(2),
            analyzed_at: 100,
        };
        assert!(!cached_covers_window(&base, false, 40.0));
        let mut missing_version = base.clone();
        missing_version.model_version = None;
        assert!(!cached_covers_window(&missing_version, false, 40.0));
        let mut current = base;
        current.model_version = Some(BEAT_THIS_MODEL_VERSION);
        assert!(cached_covers_window(&current, false, 40.0));
    }

    #[test]
    fn merge_track_analyses_replaces_stale_model_version_instead_of_bleeding_fields() {
        let existing = TrackAnalysis {
            track_id: "merge-v".to_string(),
            analysis_version: AUTOMIX_ANALYSIS_VERSION,
            duration_secs: 180.0,
            bpm: Some(90.0),
            beats: vec![1.0, 1.66],
            downbeats: vec![1.0],
            vocal_activity: vec![0.2; 180],
            intro_end_secs: Some(5.0),
            outro_start_secs: None,
            loudness_rms_db: -20.0,
            camelot_key: Some("1A".to_string()),
            model_version: Some(2),
            analyzed_at: 100,
        };
        let incoming = TrackAnalysis {
            track_id: "merge-v".to_string(),
            analysis_version: AUTOMIX_ANALYSIS_VERSION,
            duration_secs: 180.0,
            bpm: Some(124.0),
            beats: vec![135.0, 135.48],
            downbeats: vec![135.0],
            vocal_activity: vec![0.5; 180],
            intro_end_secs: None,
            outro_start_secs: Some(165.0),
            loudness_rms_db: -9.5,
            camelot_key: Some("8A".to_string()),
            model_version: Some(BEAT_THIS_MODEL_VERSION),
            analyzed_at: 200,
        };
        let merged = merge_track_analyses(existing, incoming.clone(), true);
        assert_eq!(merged, incoming);
    }

    #[test]
    fn lufs_fallback_gain_clamps_and_rejects_outliers() {
        assert_eq!(lufs_fallback_gain_db(f64::NAN, DEFAULT_TARGET_LUFS), None);
        assert_eq!(
            lufs_fallback_gain_db(f64::INFINITY, DEFAULT_TARGET_LUFS),
            None
        );
        assert_eq!(lufs_fallback_gain_db(-60.0, DEFAULT_TARGET_LUFS), None);
        assert_eq!(lufs_fallback_gain_db(-0.5, DEFAULT_TARGET_LUFS), None);
        assert_eq!(lufs_fallback_gain_db(-8.0, DEFAULT_TARGET_LUFS), Some(-6.0));
        assert_eq!(lufs_fallback_gain_db(-30.0, DEFAULT_TARGET_LUFS), Some(9.0));
        assert_eq!(
            lufs_fallback_gain_db(-1.5, DEFAULT_TARGET_LUFS),
            Some(-12.0)
        );
    }
}
