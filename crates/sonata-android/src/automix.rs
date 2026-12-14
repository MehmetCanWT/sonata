//! UniFFI Automix ONNX model lifecycle, track analysis caching, DSP kernels, and transition planner.
//!
//! 1. **Model & Analysis Storage**: check/download/delete Automix ONNX bundles and read/write
//!    SQLite-cached `TrackAnalysis` entries.
//! 2. **Audio DSP & Planning**: Beat This mel/decoding, UMXHQ STFT magnitude, vocal activity
//!    envelopes, intro/outro/RMS analysis, and smart transition planning.

use crate::domain_types::{
    f32_slice_to_le_bytes, le_bytes_to_f32_vec, AndroidAutomixModelsStatus, AndroidBeatThisMel,
    AndroidDecodedBeats, AndroidIntroOutroAndRms, AndroidTrackAnalysis, AndroidTransitionPlan,
    AndroidUmxhqStft,
};
use crate::error::SonataAndroidError;
use crate::media_types::AndroidTrack;
use crate::SonataAndroidEngine;
use sonata_core::automix::{
    self, dsp as automix_dsp, AutomixModelsStatus, TrackAnalysis, TransitionPlanner,
    TransitionPlannerInput,
};
use sonata_core::error::CoreError;
use sonata_core::player::RepeatMode;
use sonata_core::providers::Track;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;

#[uniffi::export(async_runtime = "tokio")]
impl SonataAndroidEngine {
    /// Inspects the private Automix ONNX models directory off the calling thread.
    pub async fn automix_models_status(&self) -> AndroidAutomixModelsStatus {
        let models_dir = self.paths.automix_models_dir();
        let downloading = self.automix_downloading.load(Ordering::Relaxed);
        let last_error = self
            .automix_last_error
            .read()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .clone();
        tokio::task::spawn_blocking(move || {
            AndroidAutomixModelsStatus::from(automix::inspect_models_status(
                &models_dir,
                downloading,
                last_error,
            ))
        })
        .await
        .unwrap_or_else(|_| AndroidAutomixModelsStatus {
            ready: false,
            downloading,
            models_dir: self
                .paths
                .automix_models_dir()
                .to_string_lossy()
                .into_owned(),
            total_bytes: 0,
            present_files: Vec::new(),
            last_error: Some("Failed to inspect Automix models directory".to_string()),
        })
    }

    /// Downloads and SHA-256 verifies Automix ONNX models into `CorePaths::automix_models_dir()`.
    pub async fn download_automix_models(
        &self,
    ) -> Result<AndroidAutomixModelsStatus, SonataAndroidError> {
        struct DownloadingResetGuard {
            flag: Arc<AtomicBool>,
        }
        impl Drop for DownloadingResetGuard {
            fn drop(&mut self) {
                self.flag.store(false, Ordering::Release);
            }
        }

        let _guard = self.automix_download_lock.lock().await;
        self.automix_downloading.store(true, Ordering::Release);
        let _reset = DownloadingResetGuard {
            flag: Arc::clone(&self.automix_downloading),
        };
        {
            let mut err_guard = self
                .automix_last_error
                .write()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            *err_guard = None;
        }

        let models_dir = self.paths.automix_models_dir();
        match automix::download_automix_models(&models_dir, None).await {
            Ok(status) => {
                self.automix_downloading.store(false, Ordering::Release);
                let mut err_guard = self
                    .automix_last_error
                    .write()
                    .unwrap_or_else(|poisoned| poisoned.into_inner());
                *err_guard = None;
                Ok(AndroidAutomixModelsStatus::from(status))
            }
            Err(err) => {
                let message = err.to_string();
                {
                    let mut err_guard = self
                        .automix_last_error
                        .write()
                        .unwrap_or_else(|poisoned| poisoned.into_inner());
                    *err_guard = Some(message);
                }
                Err(SonataAndroidError::from(err))
            }
        }
    }

    /// Deletes cached Automix ONNX models and partial files from disk.
    pub async fn delete_automix_models(
        &self,
    ) -> Result<AndroidAutomixModelsStatus, SonataAndroidError> {
        let _guard = self.automix_download_lock.lock().await;
        let models_dir = self.paths.automix_models_dir();
        let status =
            tokio::task::spawn_blocking(move || -> Result<AutomixModelsStatus, CoreError> {
                automix::delete_automix_models(&models_dir)?;
                Ok(automix::inspect_models_status(&models_dir, false, None))
            })
            .await
            .map_err(|err| SonataAndroidError::Internal {
                reason: format!("Automix models delete task failed: {err}"),
            })??;
        {
            let mut err_guard = self
                .automix_last_error
                .write()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            *err_guard = None;
        }
        Ok(AndroidAutomixModelsStatus::from(status))
    }

    /// Loads cached Automix `TrackAnalysis` from SQLite off the calling thread.
    pub async fn get_cached_track_analysis(
        &self,
        track_id: String,
    ) -> Option<AndroidTrackAnalysis> {
        let db = self.cache_db.clone()?;
        tokio::task::spawn_blocking(move || {
            db.get_track_analysis(&track_id)
                .map(AndroidTrackAnalysis::from)
        })
        .await
        .ok()
        .flatten()
    }

    /// Persists an Automix `TrackAnalysis` record into SQLite off the calling thread.
    pub async fn save_track_analysis(
        &self,
        analysis: AndroidTrackAnalysis,
    ) -> Result<(), SonataAndroidError> {
        let Some(db) = self.cache_db.clone() else {
            return Ok(());
        };
        let core_analysis: TrackAnalysis = analysis.into();
        tokio::task::spawn_blocking(move || {
            db.set_track_analysis(&core_analysis);
        })
        .await
        .map_err(|err| SonataAndroidError::Internal {
            reason: format!("Automix analysis save task failed: {err}"),
        })?;
        Ok(())
    }

    /// Computes Beat This log-Mel spectrogram (`[1, frames, 128]`) from little-endian 22,050 Hz mono PCM bytes.
    pub async fn compute_beat_this_mel(&self, mono_pcm_22050_le: Vec<u8>) -> AndroidBeatThisMel {
        tokio::task::spawn_blocking(move || {
            let pcm = le_bytes_to_f32_vec(&mono_pcm_22050_le);
            let (data, frames) = automix_dsp::compute_beat_this_mel(&pcm);
            AndroidBeatThisMel {
                frames: u32::try_from(frames).unwrap_or(u32::MAX),
                n_mels: u32::try_from(automix_dsp::BEAT_THIS_N_MELS).unwrap_or(128),
                data: f32_slice_to_le_bytes(&data),
            }
        })
        .await
        .unwrap_or(AndroidBeatThisMel {
            frames: 0,
            n_mels: 128,
            data: Vec::new(),
        })
    }

    /// Decodes Beat This frame-level logits into beat/downbeat cues and octave-normalized BPM.
    pub async fn decode_beat_this_activations(
        &self,
        beat_logits: Vec<f32>,
        downbeat_logits: Vec<f32>,
    ) -> AndroidDecodedBeats {
        tokio::task::spawn_blocking(move || {
            let decoded = automix_dsp::decode_beat_this_activations(
                &beat_logits,
                &downbeat_logits,
                automix_dsp::BEAT_THIS_FPS,
            );
            AndroidDecodedBeats {
                bpm: decoded.bpm,
                beats_secs: decoded.beats,
                downbeats_secs: decoded.downbeats,
            }
        })
        .await
        .unwrap_or(AndroidDecodedBeats {
            bpm: None,
            beats_secs: Vec::new(),
            downbeats_secs: Vec::new(),
        })
    }

    /// Computes UMX-HQ stereo STFT magnitude (`[1, frames, 2, 2049]`) from little-endian 44,100 Hz stereo PCM bytes.
    pub async fn compute_umxhq_stft_mag(&self, stereo_pcm_44100_le: Vec<u8>) -> AndroidUmxhqStft {
        tokio::task::spawn_blocking(move || {
            let pcm = le_bytes_to_f32_vec(&stereo_pcm_44100_le);
            let (data, frames) = automix_dsp::compute_umxhq_stft_mag(&pcm);
            AndroidUmxhqStft {
                frames: u32::try_from(frames).unwrap_or(u32::MAX),
                channels: 2,
                freq_bins: u32::try_from(automix_dsp::UMXHQ_FREQ_BINS).unwrap_or(2049),
                data: f32_slice_to_le_bytes(&data),
            }
        })
        .await
        .unwrap_or(AndroidUmxhqStft {
            frames: 0,
            channels: 2,
            freq_bins: 2049,
            data: Vec::new(),
        })
    }

    /// Computes the `[0.0, 1.0]` vocal-activity envelope from little-endian mix and vocal STFT magnitude bytes.
    pub async fn compute_vocal_activity_envelope(
        &self,
        mix_mag_le: Vec<u8>,
        vocals_mag_le: Vec<u8>,
        frames: u32,
        channels: u32,
        freq_bins: u32,
        hop_secs: f64,
    ) -> Vec<f32> {
        if channels != 2 || freq_bins as usize != automix_dsp::UMXHQ_FREQ_BINS {
            return Vec::new();
        }
        tokio::task::spawn_blocking(move || {
            let mix_mag = le_bytes_to_f32_vec(&mix_mag_le);
            let vocals_mag = le_bytes_to_f32_vec(&vocals_mag_le);
            automix_dsp::compute_vocal_activity_envelope(
                &mix_mag,
                &vocals_mag,
                frames as usize,
                automix_dsp::UMXHQ_SAMPLE_RATE,
                automix_dsp::UMXHQ_HOP_LENGTH,
                hop_secs,
            )
        })
        .await
        .unwrap_or_default()
    }

    /// Computes intro/outro boundaries and RMS loudness in dBFS from little-endian 22,050 Hz mono PCM bytes.
    pub async fn compute_intro_outro_and_rms(
        &self,
        mono_pcm_22050_le: Vec<u8>,
        vocal_activity: Vec<f32>,
        duration_secs: f64,
    ) -> AndroidIntroOutroAndRms {
        tokio::task::spawn_blocking(move || {
            let pcm = le_bytes_to_f32_vec(&mono_pcm_22050_le);
            let (intro_end_secs, outro_start_secs) = automix_dsp::detect_intro_outro_bounds(
                &pcm,
                automix_dsp::BEAT_THIS_SAMPLE_RATE,
                &vocal_activity,
                automix_dsp::VOCAL_ACTIVITY_HOP_SECS,
                duration_secs,
            );
            let loudness_rms_db = automix_dsp::compute_rms_db(&pcm);
            AndroidIntroOutroAndRms {
                intro_end_secs,
                outro_start_secs,
                loudness_rms_db,
            }
        })
        .await
        .unwrap_or(AndroidIntroOutroAndRms {
            intro_end_secs: None,
            outro_start_secs: None,
            loudness_rms_db: -100.0,
        })
    }

    /// Plans a beat-aligned, vocal-clash-aware Automix transition or plain/bypass fallback.
    #[allow(clippy::too_many_arguments)]
    pub async fn plan_automix_transition(
        &self,
        automix_enabled: bool,
        configured_crossfade_secs: u8,
        video_mode: bool,
        audio_exclusive: bool,
        repeat_mode: u8,
        shuffle: bool,
        current_index: Option<u32>,
        next_index: Option<u32>,
        current_track: Option<AndroidTrack>,
        next_track: Option<AndroidTrack>,
        outgoing_duration_secs: f64,
        incoming_duration_secs: Option<f64>,
        outgoing_analysis: Option<AndroidTrackAnalysis>,
        incoming_analysis: Option<AndroidTrackAnalysis>,
    ) -> AndroidTransitionPlan {
        tokio::task::spawn_blocking(move || {
            let core_repeat = match repeat_mode {
                1 => RepeatMode::One,
                2 => RepeatMode::All,
                _ => RepeatMode::Off,
            };
            let core_current = current_track.map(Track::from);
            let core_next = next_track.map(Track::from);
            let core_out_ana = outgoing_analysis.map(TrackAnalysis::from);
            let core_in_ana = incoming_analysis.map(TrackAnalysis::from);

            let plan = TransitionPlanner::plan(&TransitionPlannerInput {
                automix_enabled,
                configured_crossfade_secs,
                video_mode,
                audio_exclusive,
                repeat: core_repeat,
                shuffle,
                current_index: current_index.map(|i| i as usize),
                next_index: next_index.map(|i| i as usize),
                current_track: core_current.as_ref(),
                next_track: core_next.as_ref(),
                outgoing_duration_secs,
                incoming_duration_secs,
                outgoing_analysis: core_out_ana.as_ref(),
                incoming_analysis: core_in_ana.as_ref(),
            });
            AndroidTransitionPlan::from(plan)
        })
        .await
        .unwrap_or_else(|_| AndroidTransitionPlan {
            kind: "plain_crossfade_fallback".to_string(),
            out_cue_secs: (outgoing_duration_secs - f64::from(configured_crossfade_secs)).max(0.0),
            in_cue_secs: 0.0,
            overlap_secs: f64::from(configured_crossfade_secs),
            tempo_ratio: 1.0,
            tempo_ramp_start_ratio: 1.0,
            vocal_clash_avoided: false,
            out_bpm: None,
            in_bpm: None,
            loop_mix_bars: None,
            loop_start_secs: None,
            loop_end_secs: None,
            reason: "planner_task_failed".to_string(),
        })
    }
}
