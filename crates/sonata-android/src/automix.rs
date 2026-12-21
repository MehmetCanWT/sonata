//! UniFFI Sonata ONNX model lifecycle, track/motif/verse analysis caching, DSP kernels, and transition planner.
//!
//! 1. **Model & Analysis Storage**: inspect/install embedded Sonata ONNX models (`Motif v2`,
//!    `Cadence v1`, `Verse v1`), clean legacy model files, and read/write SQLite-cached analyses.
//! 2. **Audio DSP & Planning**: Sonata 128-bin Mel, Cadence decoding, Verse 16 kHz 80-bin Mel +
//!    CTC/Viterbi alignment, intro/outro/RMS analysis, and smart transition planning.

use crate::domain_types::{
    f32_slice_to_le_bytes, le_bytes_to_f32_vec, AndroidCadenceDecoded, AndroidIntroOutroAndRms,
    AndroidLabeledScore, AndroidModelAnalysisCounts, AndroidMotifAnalysis, AndroidSonataMel,
    AndroidSonataModelKind, AndroidSonataModelsStatus, AndroidTrackAnalysis, AndroidTransitionPlan,
    AndroidUserTasteProfile, AndroidVerseMel,
};
use crate::error::SonataAndroidError;
use crate::media_types::{lyric_lines_to_android, AndroidLyricLine, AndroidTrack};
use crate::SonataAndroidEngine;
use sonata_core::automix::{
    self, dsp as automix_dsp, CadenceOutput, MotifAnalysis, SonataModelKind, TrackAnalysis,
    TransitionPlanner, TransitionPlannerInput, CAMELOT_LABELS, VERSE_MODEL_VERSION,
    VERSE_OUTPUT_FPS,
};
use sonata_core::lyrics::align::{align_plain_lyrics_with_verse, hash_plain_lyrics};
use sonata_core::player::RepeatMode;
use sonata_core::providers::Track;
use std::sync::Arc;

#[uniffi::export(async_runtime = "tokio")]
impl SonataAndroidEngine {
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

    /// Persists an Automix `TrackAnalysis` record along with its normalized `canonical_key`.
    pub async fn save_track_analysis_with_key(
        &self,
        analysis: AndroidTrackAnalysis,
        canonical_key: String,
    ) -> Result<(), SonataAndroidError> {
        let Some(db) = self.cache_db.clone() else {
            return Ok(());
        };
        let core_analysis: TrackAnalysis = analysis.into();
        tokio::task::spawn_blocking(move || {
            db.set_track_analysis_with_key(&core_analysis, &canonical_key);
        })
        .await
        .map_err(|err| SonataAndroidError::Internal {
            reason: format!("Automix analysis save task failed: {err}"),
        })?;
        Ok(())
    }

    /// Computes Sonata 128-bin log-Mel spectrogram (`[1, frames, 128]`) from little-endian 22,050 Hz mono PCM bytes.
    pub async fn compute_sonata_mel(&self, mono_pcm_22050_le: Vec<u8>) -> AndroidSonataMel {
        tokio::task::spawn_blocking(move || {
            let pcm = le_bytes_to_f32_vec(&mono_pcm_22050_le);
            let (data, frames) = automix_dsp::compute_sonata_mel_128(&pcm);
            AndroidSonataMel {
                frames: u32::try_from(frames).unwrap_or(u32::MAX),
                n_mels: u32::try_from(automix_dsp::SONATA_MEL_N_MELS).unwrap_or(128),
                data: f32_slice_to_le_bytes(&data),
            }
        })
        .await
        .unwrap_or(AndroidSonataMel {
            frames: 0,
            n_mels: 128,
            data: Vec::new(),
        })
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
                automix_dsp::SONATA_MEL_SAMPLE_RATE,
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

    /// Inspects the three embedded Sonata ONNX models (`Motif v2`, `Cadence v1`, `Verse v1`).
    pub async fn sonata_models_status(&self, verify_hashes: bool) -> AndroidSonataModelsStatus {
        let models_dir = self.paths.automix_models_dir();
        tokio::task::spawn_blocking(move || {
            AndroidSonataModelsStatus::from(automix::inspect_sonata_models_status(
                &models_dir,
                verify_hashes,
            ))
        })
        .await
        .unwrap_or_else(|_| AndroidSonataModelsStatus {
            models_dir: self
                .paths
                .automix_models_dir()
                .to_string_lossy()
                .into_owned(),
            all_verified: false,
            total_bytes: 0,
            models: Vec::new(),
        })
    }

    /// Returns cached ONNX model analysis counts (`motif`, `cadence`, `verse`).
    pub async fn get_model_analysis_counts(&self) -> AndroidModelAnalysisCounts {
        let Some(db) = self.cache_db.clone() else {
            return AndroidModelAnalysisCounts {
                motif_count: 0,
                cadence_count: 0,
                verse_count: 0,
            };
        };
        tokio::task::spawn_blocking(move || {
            let (motif_count, cadence_count, verse_count) = db.count_model_analyses();
            AndroidModelAnalysisCounts {
                motif_count,
                cadence_count,
                verse_count,
            }
        })
        .await
        .unwrap_or(AndroidModelAnalysisCounts {
            motif_count: 0,
            cadence_count: 0,
            verse_count: 0,
        })
    }

    /// Computes the canonical normalized `<title>|<artist>` key used across caches and stats.
    pub fn canonical_track_key(&self, title: String, artist: String) -> String {
        sonata_core::stats::canonical_track_key(&title, &artist)
    }

    /// Batch-syncs liked tracks into `stats.db` inside a single transaction, never overwriting
    /// explicitly disliked rows and skipping already-liked rows.
    pub async fn sync_liked_tracks_batch(
        &self,
        tracks: Vec<AndroidTrack>,
    ) -> Result<u32, SonataAndroidError> {
        let stats_db = Arc::clone(&self.stats_db);
        let paths = self.paths.clone();
        let items: Vec<(String, String, String)> = tracks
            .into_iter()
            .map(|t| (t.id, t.title, t.artist))
            .collect();
        let changed = crate::run_blocking("Liked tracks batch sync", move || {
            let db = Self::open_or_get_stats_db_blocking(&stats_db, &paths)?;
            db.sync_liked_tracks_batch(&items)
                .map_err(SonataAndroidError::from)
        })
        .await?;
        Ok(u32::try_from(changed).unwrap_or(u32::MAX))
    }

    /// Loads the persisted Motif `UserTasteProfile` for `scope` along with labeled top moods and genres.
    pub async fn get_user_taste_profile(&self, scope: String) -> Option<AndroidUserTasteProfile> {
        let stats_db = Arc::clone(&self.stats_db);
        let paths = self.paths.clone();
        tokio::task::spawn_blocking(move || {
            let db = Self::open_or_get_stats_db_blocking(&stats_db, &paths).ok()?;
            let profile = db.load_user_taste_profile(&scope).ok().flatten()?;
            let summary = sonata_core::stats::summarize_taste_profile(&profile);
            Some(AndroidUserTasteProfile {
                scope: profile.scope,
                model_version: profile.model_version,
                mood_scores: profile.mood_pref.to_vec(),
                top_moods: summary
                    .top_moods
                    .into_iter()
                    .map(|(label, score)| AndroidLabeledScore { label, score })
                    .collect(),
                top_genres: summary
                    .top_genres
                    .into_iter()
                    .map(|(label, score)| AndroidLabeledScore { label, score })
                    .collect(),
                sample_count: profile.sample_count,
                updated_at_unix: profile.updated_at_unix,
            })
        })
        .await
        .ok()
        .flatten()
    }

    /// Syncs explicit track like/dislike feedback into `stats.db`.
    pub async fn sync_track_feedback(
        &self,
        track_id: String,
        title: String,
        artist: String,
        liked: bool,
        disliked: bool,
    ) -> Result<(), SonataAndroidError> {
        let stats_db = Arc::clone(&self.stats_db);
        let paths = self.paths.clone();
        crate::run_blocking("Track feedback sync", move || {
            let db = Self::open_or_get_stats_db_blocking(&stats_db, &paths)?;
            db.set_track_feedback(&track_id, &title, &artist, liked, disliked)
                .map_err(SonataAndroidError::from)
        })
        .await
    }

    /// Checkpoints WAL changes in `stats.db` if already opened.
    pub async fn checkpoint_stats_db(&self) -> Result<(), SonataAndroidError> {
        let stats_db = Arc::clone(&self.stats_db);
        crate::run_blocking("Stats DB checkpoint", move || {
            let existing = stats_db
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner())
                .clone();
            if let Some(db) = existing {
                db.checkpoint().map_err(SonataAndroidError::from)?;
            }
            Ok::<(), SonataAndroidError>(())
        })
        .await
    }

    /// Verifies SHA-256 and atomically installs bundled ONNX model bytes into `automix_models_dir()`.
    pub async fn install_bundled_sonata_model(
        &self,
        kind: AndroidSonataModelKind,
        bytes: Vec<u8>,
    ) -> Result<String, SonataAndroidError> {
        let models_dir = self.paths.automix_models_dir();
        let core_kind: SonataModelKind = kind.into();
        let path = tokio::task::spawn_blocking(move || {
            automix::verify_or_install_sonata_model_bytes(&models_dir, core_kind, &bytes)
        })
        .await
        .map_err(|err| SonataAndroidError::Internal {
            reason: format!("model install task failed: {err}"),
        })??;
        Ok(path.to_string_lossy().into_owned())
    }

    /// Removes legacy Automix model files from `automix_models_dir()`.
    pub async fn cleanup_legacy_automix_models(&self) -> Result<Vec<String>, SonataAndroidError> {
        let models_dir = self.paths.automix_models_dir();
        tokio::task::spawn_blocking(move || automix::cleanup_legacy_models(&models_dir))
            .await
            .map_err(|err| SonataAndroidError::Internal {
                reason: format!("legacy model cleanup task failed: {err}"),
            })?
            .map_err(SonataAndroidError::from)
    }

    /// Decodes Sonata Cadence v2 outputs + 128-bin Mel into beats, vocals, intro/outro, loudness, and Camelot key.
    #[allow(clippy::too_many_arguments)]
    pub async fn decode_cadence_outputs(
        &self,
        mono_pcm_22050_le: Vec<u8>,
        mel_data_le: Vec<u8>,
        mel_frames: u32,
        vocal_activity_50fps: Vec<f32>,
        section_energy_50fps: Vec<f32>,
        camelot_probs: Vec<f32>,
        beat_logits_50fps: Vec<f32>,
        downbeat_logits_50fps: Vec<f32>,
        tempo_probs: Vec<f32>,
        loudness_lufs_50fps: Vec<f32>,
        duration_secs: f64,
    ) -> Result<AndroidCadenceDecoded, SonataAndroidError> {
        if camelot_probs.len() != CAMELOT_LABELS.len() {
            return Err(SonataAndroidError::InvalidResponse {
                provider: "sonata-cadence".to_string(),
                reason: format!(
                    "expected {} camelot probs, got {}",
                    CAMELOT_LABELS.len(),
                    camelot_probs.len()
                ),
            });
        }
        tokio::task::spawn_blocking(move || {
            let pcm = le_bytes_to_f32_vec(&mono_pcm_22050_le);
            let mel = le_bytes_to_f32_vec(&mel_data_le);
            let decoded = if !beat_logits_50fps.is_empty() && !downbeat_logits_50fps.is_empty() {
                let neural = automix_dsp::decode_cadence_v2_beats(
                    &beat_logits_50fps,
                    &downbeat_logits_50fps,
                    &tempo_probs,
                    automix_dsp::SONATA_MEL_FPS,
                );
                if neural.beats.len() >= 2 {
                    neural
                } else {
                    automix_dsp::estimate_beats_from_mel_and_energy(
                        &mel,
                        mel_frames as usize,
                        automix_dsp::SONATA_MEL_N_MELS,
                        &section_energy_50fps,
                        automix_dsp::SONATA_MEL_FPS,
                    )
                }
            } else {
                automix_dsp::estimate_beats_from_mel_and_energy(
                    &mel,
                    mel_frames as usize,
                    automix_dsp::SONATA_MEL_N_MELS,
                    &section_energy_50fps,
                    automix_dsp::SONATA_MEL_FPS,
                )
            };
            let vocal_activity = automix_dsp::downsample_cadence_vocal_activity(
                &vocal_activity_50fps,
                automix_dsp::SONATA_MEL_FPS,
                automix_dsp::VOCAL_ACTIVITY_HOP_SECS,
            );
            let (intro_end_secs, outro_start_secs) = automix_dsp::detect_intro_outro_bounds(
                &pcm,
                automix_dsp::SONATA_MEL_SAMPLE_RATE,
                &vocal_activity,
                automix_dsp::VOCAL_ACTIVITY_HOP_SECS,
                duration_secs,
            );
            let loudness_rms_db = automix_dsp::mean_finite_lufs(&loudness_lufs_50fps)
                .unwrap_or_else(|| automix_dsp::compute_rms_db(&pcm));
            let mut probs_arr = [0.0f32; 24];
            probs_arr.copy_from_slice(&camelot_probs);
            let cadence_out = CadenceOutput {
                model_version: automix::CADENCE_MODEL_VERSION,
                vocal_activity: Vec::new(),
                section_energy: Vec::new(),
                camelot_probs: probs_arr,
                beat_logits: Vec::new(),
                downbeat_logits: Vec::new(),
                tempo_probs: Vec::new(),
                loudness_lufs: Vec::new(),
            };
            Ok(AndroidCadenceDecoded {
                bpm: decoded.bpm,
                beats_secs: decoded.beats,
                downbeats_secs: decoded.downbeats,
                vocal_activity,
                intro_end_secs,
                outro_start_secs,
                loudness_rms_db,
                camelot_key: cadence_out.top_camelot_key().to_string(),
            })
        })
        .await
        .map_err(|err| SonataAndroidError::Internal {
            reason: format!("cadence decode task failed: {err}"),
        })?
    }

    /// Loads cached `MotifAnalysis` from SQLite off the calling thread.
    pub async fn get_cached_motif_analysis(
        &self,
        track_id: String,
    ) -> Option<AndroidMotifAnalysis> {
        let db = self.cache_db.clone()?;
        tokio::task::spawn_blocking(move || {
            db.get_motif_analysis(&track_id)
                .map(AndroidMotifAnalysis::from)
        })
        .await
        .ok()
        .flatten()
    }

    /// Persists `MotifAnalysis` into SQLite off the calling thread.
    pub async fn save_motif_analysis(
        &self,
        track_id: String,
        analysis: AndroidMotifAnalysis,
    ) -> Result<(), SonataAndroidError> {
        let Some(db) = self.cache_db.clone() else {
            return Ok(());
        };
        let core_motif = MotifAnalysis::try_from(analysis)?;
        tokio::task::spawn_blocking(move || {
            db.set_motif_analysis(&track_id, &core_motif);
        })
        .await
        .map_err(|err| SonataAndroidError::Internal {
            reason: format!("motif save task failed: {err}"),
        })?;
        Ok(())
    }

    /// Persists `MotifAnalysis` into SQLite along with its normalized `canonical_key`.
    pub async fn save_motif_analysis_with_key(
        &self,
        track_id: String,
        canonical_key: String,
        analysis: AndroidMotifAnalysis,
    ) -> Result<(), SonataAndroidError> {
        let Some(db) = self.cache_db.clone() else {
            return Ok(());
        };
        let core_motif = MotifAnalysis::try_from(analysis)?;
        tokio::task::spawn_blocking(move || {
            db.set_motif_analysis_with_key(&track_id, &canonical_key, &core_motif);
        })
        .await
        .map_err(|err| SonataAndroidError::Internal {
            reason: format!("motif save task failed: {err}"),
        })?;
        Ok(())
    }

    /// Computes Sonata Verse v1 16 kHz 80-bin Slaney log-Mel (`[1, frames, 80]`).
    pub async fn compute_verse_mel_16k(&self, mono_pcm_16000_le: Vec<u8>) -> AndroidVerseMel {
        tokio::task::spawn_blocking(move || {
            let pcm = le_bytes_to_f32_vec(&mono_pcm_16000_le);
            let (data, frames) = automix_dsp::compute_verse_mel_16k(&pcm);
            AndroidVerseMel {
                frames: u32::try_from(frames).unwrap_or(u32::MAX),
                n_mels: u32::try_from(automix_dsp::VERSE_N_MELS).unwrap_or(80),
                data: f32_slice_to_le_bytes(&data),
            }
        })
        .await
        .unwrap_or(AndroidVerseMel {
            frames: 0,
            n_mels: 80,
            data: Vec::new(),
        })
    }

    /// Looks up cached Sonata Verse v1 lyric alignment for `(track_id, hash(plain_lines), v1)`.
    pub async fn get_cached_verse_alignment(
        &self,
        track_id: String,
        plain_lines: Vec<String>,
    ) -> Option<Vec<AndroidLyricLine>> {
        let db = self.cache_db.clone()?;
        tokio::task::spawn_blocking(move || {
            let hash = hash_plain_lyrics(&plain_lines);
            db.get_verse_alignment(&track_id, &hash, VERSE_MODEL_VERSION)
                .map(lyric_lines_to_android)
        })
        .await
        .ok()
        .flatten()
    }

    /// Runs pure-Rust CTC/Viterbi alignment on plain lyrics with Verse `log_probs` and caches results.
    pub async fn align_and_cache_verse_lyrics(
        &self,
        track_id: String,
        plain_lines: Vec<String>,
        log_probs: Vec<f32>,
        frames: u32,
        offset_secs: f64,
    ) -> Result<Vec<AndroidLyricLine>, SonataAndroidError> {
        let db = self.cache_db.clone();
        let aligned = tokio::task::spawn_blocking(move || {
            let lines = align_plain_lyrics_with_verse(
                &plain_lines,
                &log_probs,
                frames as usize,
                VERSE_OUTPUT_FPS,
                offset_secs,
            )
            .map_err(|err| SonataAndroidError::InvalidResponse {
                provider: "sonata-verse".to_string(),
                reason: err.to_string(),
            })?;
            if let Some(cache) = db {
                let hash = hash_plain_lyrics(&plain_lines);
                cache.set_verse_alignment(&track_id, &hash, VERSE_MODEL_VERSION, &lines);
            }
            Ok::<_, SonataAndroidError>(lyric_lines_to_android(lines))
        })
        .await
        .map_err(|err| SonataAndroidError::Internal {
            reason: format!("verse align task failed: {err}"),
        })??;
        Ok(aligned)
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
            out_camelot_key: None,
            in_camelot_key: None,
            harmonic_compatible: None,
            reason: "planner_task_failed".to_string(),
        })
    }
}
