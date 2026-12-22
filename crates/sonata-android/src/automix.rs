//! UniFFI Hugging Face auto-updating 3-model lifecycle (`ClapAudio`, `BeatThis`, `SileroVad`),
//! track/CLAP analysis caching, DSP kernels, and transition planner.
//!
//! 1. **HF Model Lifecycle & Storage**: inspect status, sync/download updates from Hugging Face,
//!    clean legacy model files, and read/write SQLite-cached track analyses and CLAP embeddings.
//! 2. **Audio DSP & Planning**: CLAP 48 kHz 64-bin Mel, Sonata 128-bin Mel, BeatThis + SileroVAD
//!    analysis finalization, intro/outro/RMS analysis, and smart transition planning.

use crate::domain_types::{
    f32_slice_to_le_bytes, le_bytes_to_f32_vec, AndroidClapAnalysis, AndroidHfModelStatus,
    AndroidHfUpdateResult, AndroidIntroOutroAndRms, AndroidMelFeatures, AndroidModelAnalysisCounts,
    AndroidSonataMel, AndroidTasteClusterSummary, AndroidTrackAnalysis, AndroidTransitionPlan,
};
use crate::error::SonataAndroidError;
use crate::media_types::AndroidTrack;
use crate::SonataAndroidEngine;
use sonata_core::automix::{
    self, dsp as automix_dsp, hf_updater, load_hf_models_state, ClapAnalysis, SonataModelKind,
    TrackAnalysis, TransitionPlanner, TransitionPlannerInput, AUTOMIX_ANALYSIS_VERSION,
    BEAT_THIS_MODEL_VERSION,
};
use sonata_core::discovery::profile::{decode_embedding_fp16, encode_embedding_fp16};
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

    /// Computes 64-bin LAION CLAP log-Mel features at 48 kHz from mono `f32` PCM at `sample_rate`.
    pub async fn compute_clap_mel_features(
        &self,
        pcm_mono: Vec<f32>,
        sample_rate: u32,
    ) -> Result<AndroidMelFeatures, SonataAndroidError> {
        if sample_rate == 0 {
            return Err(SonataAndroidError::InvalidResponse {
                provider: "clap-audio".to_string(),
                reason: "sample_rate must be positive".to_string(),
            });
        }
        if pcm_mono.is_empty() {
            return Err(SonataAndroidError::InvalidResponse {
                provider: "clap-audio".to_string(),
                reason: "pcm_mono must not be empty".to_string(),
            });
        }
        tokio::task::spawn_blocking(move || {
            let mono_48k = if sample_rate == automix_dsp::CLAP_SAMPLE_RATE {
                pcm_mono
            } else {
                automix_dsp::downmix_and_resample_mono(
                    &pcm_mono,
                    sample_rate,
                    1,
                    automix_dsp::CLAP_SAMPLE_RATE,
                )
            };
            let (data, frames) = automix_dsp::compute_clap_mel_64(&mono_48k);
            Ok(AndroidMelFeatures {
                frames: u32::try_from(frames).unwrap_or(u32::MAX),
                n_mels: u32::try_from(automix_dsp::CLAP_N_MELS).unwrap_or(64),
                sample_rate: automix_dsp::CLAP_SAMPLE_RATE,
                data,
            })
        })
        .await
        .map_err(|err| SonataAndroidError::Internal {
            reason: format!("CLAP mel feature task failed: {err}"),
        })?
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

    /// Returns detailed per-model Hugging Face status records for `ClapAudio`, `BeatThis`, and `SileroVad`.
    pub async fn get_hf_models_status(
        &self,
        verify_hashes: bool,
    ) -> Result<Vec<AndroidHfModelStatus>, SonataAndroidError> {
        let models_dir = self.paths.automix_models_dir();
        crate::run_blocking("HF models status inspect", move || {
            let status = automix::inspect_sonata_models_status(&models_dir, verify_hashes);
            let state = load_hf_models_state(&models_dir);
            let items = SonataModelKind::ALL
                .into_iter()
                .map(|kind| {
                    let spec = kind.spec();
                    let entry = status.entry(kind);
                    let installed_state = state.models.get(kind.as_key());
                    let installed = entry.is_some_and(|e| e.path.is_file());
                    let verified = entry.is_some_and(|e| e.verified);
                    AndroidHfModelStatus {
                        kind: kind.as_key().to_string(),
                        display_name: spec.display_name.to_string(),
                        license: spec.license.to_string(),
                        hf_repo: spec.hf_repo.to_string(),
                        hf_file_path: spec.hf_file_path.to_string(),
                        filename: spec.filename.to_string(),
                        installed,
                        verified,
                        revision_sha: installed_state.map(|s| s.revision_sha.clone()),
                        size_bytes: entry.map_or(0, |e| e.size_bytes),
                        last_checked_unix: installed_state.map(|s| s.last_checked_unix),
                        error: entry.and_then(|e| e.error.clone()),
                    }
                })
                .collect();
            Ok::<_, SonataAndroidError>(items)
        })
        .await
    }

    /// Checks and downloads/updates all three Hugging Face ONNX models (`ClapAudio`, `BeatThis`, `SileroVad`).
    pub async fn sync_hf_models(
        &self,
        force: bool,
    ) -> Result<Vec<AndroidHfUpdateResult>, SonataAndroidError> {
        let _guard = self.automix_download_lock.lock().await;
        let models_dir = self.paths.automix_models_dir();
        let results = hf_updater::sync_all_hf_models(&self.http, &models_dir, force).await;
        Ok(results
            .into_iter()
            .map(AndroidHfUpdateResult::from)
            .collect())
    }

    /// Checks and downloads/updates a single Hugging Face ONNX model identified by `kind` key.
    pub async fn download_or_update_hf_model(
        &self,
        kind: String,
        force: bool,
    ) -> Result<AndroidHfUpdateResult, SonataAndroidError> {
        let Some(model_kind) = SonataModelKind::parse_key(kind.trim()) else {
            return Err(SonataAndroidError::InvalidResponse {
                provider: "hf-models".to_string(),
                reason: format!("unknown model kind `{kind}`"),
            });
        };
        let _guard = self.automix_download_lock.lock().await;
        let models_dir = self.paths.automix_models_dir();
        let result =
            hf_updater::download_or_update_model(&self.http, &models_dir, model_kind, force)
                .await
                .map_err(SonataAndroidError::from)?;
        Ok(AndroidHfUpdateResult::from(result))
    }

    /// Returns cached analysis counts (`analyzed_track_count`, `clap_count`, `discovery_candidate_count`).
    pub async fn get_model_analysis_counts(&self) -> AndroidModelAnalysisCounts {
        let cache_db = self.cache_db.clone();
        let stats_db = Arc::clone(&self.stats_db);
        let paths = self.paths.clone();
        tokio::task::spawn_blocking(move || {
            let (analyzed_track_count, clap_count) = cache_db
                .as_ref()
                .map(|db| {
                    let (_, cadence_count, _) = db.count_model_analyses();
                    (cadence_count, db.count_clap_embeddings().unwrap_or(0))
                })
                .unwrap_or((0, 0));
            let discovery_candidate_count = Self::open_or_get_stats_db_blocking(&stats_db, &paths)
                .ok()
                .and_then(|db| db.count_discovery_candidates(None).ok())
                .unwrap_or(0);
            AndroidModelAnalysisCounts {
                analyzed_track_count,
                clap_count,
                discovery_candidate_count,
            }
        })
        .await
        .unwrap_or(AndroidModelAnalysisCounts {
            analyzed_track_count: 0,
            clap_count: 0,
            discovery_candidate_count: 0,
        })
    }

    /// Persists a CLAP audio embedding and top anchor scores into SQLite with `canonical_key`.
    pub async fn save_clap_embedding(
        &self,
        track_id: String,
        canonical_key: String,
        analysis: AndroidClapAnalysis,
    ) -> Result<(), SonataAndroidError> {
        let Some(db) = self.cache_db.clone() else {
            return Ok(());
        };
        let core_clap: ClapAnalysis = analysis.into();
        tokio::task::spawn_blocking(move || {
            let fp16 = encode_embedding_fp16(&core_clap.embedding);
            let anchors_json =
                serde_json::to_string(&core_clap.top_anchors).unwrap_or_else(|_| "[]".to_string());
            db.upsert_clap_embedding(
                &track_id,
                &canonical_key,
                core_clap.model_version,
                &fp16,
                &anchors_json,
            )
        })
        .await
        .map_err(|err| SonataAndroidError::Internal {
            reason: format!("CLAP embedding save task failed: {err}"),
        })?
        .map_err(SonataAndroidError::from)?;
        Ok(())
    }

    /// Loads a cached CLAP audio embedding from SQLite by `track_id`.
    pub async fn get_clap_embedding(
        &self,
        track_id: String,
    ) -> Result<Option<AndroidClapAnalysis>, SonataAndroidError> {
        let Some(db) = self.cache_db.clone() else {
            return Ok(None);
        };
        let found = tokio::task::spawn_blocking(move || db.get_clap_embedding(&track_id))
            .await
            .map_err(|err| SonataAndroidError::Internal {
                reason: format!("CLAP embedding read task failed: {err}"),
            })?
            .map_err(SonataAndroidError::from)?;
        Ok(found.map(|cached| {
            AndroidClapAnalysis::from(ClapAnalysis {
                model_version: cached.model_version,
                embedding: decode_embedding_fp16(&cached.embedding_fp16),
                top_anchors: cached.anchor_scores,
            })
        }))
    }

    /// Decodes BeatThis logits and SileroVAD frame probabilities into a persisted `AndroidTrackAnalysis`.
    #[allow(clippy::too_many_arguments)]
    pub async fn finish_beat_this_and_vad_analysis(
        &self,
        track_id: String,
        duration_secs: f64,
        loudness_rms_db: f64,
        camelot_key: Option<String>,
        beat_logits: Vec<f32>,
        downbeat_logits: Vec<f32>,
        vad_probs: Vec<f32>,
        vad_frame_secs: f64,
    ) -> Result<AndroidTrackAnalysis, SonataAndroidError> {
        if track_id.trim().is_empty() {
            return Err(SonataAndroidError::InvalidResponse {
                provider: "beat-this-vad".to_string(),
                reason: "track_id must not be empty".to_string(),
            });
        }
        if !duration_secs.is_finite() || duration_secs < 0.0 {
            return Err(SonataAndroidError::InvalidResponse {
                provider: "beat-this-vad".to_string(),
                reason: "duration_secs must be finite and non-negative".to_string(),
            });
        }
        if !vad_probs.is_empty() && (!vad_frame_secs.is_finite() || vad_frame_secs <= 0.0) {
            return Err(SonataAndroidError::InvalidResponse {
                provider: "beat-this-vad".to_string(),
                reason: "vad_frame_secs must be finite and positive".to_string(),
            });
        }
        let cache_db = self.cache_db.clone();
        tokio::task::spawn_blocking(move || {
            let decoded = if !beat_logits.is_empty() && !downbeat_logits.is_empty() {
                automix_dsp::decode_beat_this_logits(
                    &beat_logits,
                    &downbeat_logits,
                    automix_dsp::SONATA_MEL_FPS,
                )
            } else {
                automix_dsp::DecodedBeats {
                    beats: Vec::new(),
                    downbeats: Vec::new(),
                    bpm: None,
                }
            };

            let hop_secs = automix_dsp::VOCAL_ACTIVITY_HOP_SECS;
            let vocal_activity = if vad_probs.is_empty() {
                Vec::new()
            } else {
                let total_secs = if duration_secs > 0.0 {
                    duration_secs
                } else {
                    (vad_probs.len() as f64) * vad_frame_secs
                };
                let num_bins = (total_secs / hop_secs).ceil().max(1.0) as usize;
                let mut sums = vec![0.0f64; num_bins];
                let mut counts = vec![0u32; num_bins];
                for (i, &p) in vad_probs.iter().enumerate() {
                    if !p.is_finite() {
                        continue;
                    }
                    let t = (i as f64) * vad_frame_secs;
                    let bin = ((t / hop_secs).floor() as usize).min(num_bins - 1);
                    sums[bin] += f64::from(p.clamp(0.0, 1.0));
                    counts[bin] += 1;
                }
                sums.into_iter()
                    .zip(counts)
                    .map(|(s, c)| {
                        if c == 0 {
                            0.0
                        } else {
                            (s / f64::from(c)) as f32
                        }
                    })
                    .collect()
            };

            let vocal_threshold = 0.25f32;
            let intro_end_secs = vocal_activity
                .iter()
                .position(|&v| v >= vocal_threshold)
                .map(|bin| ((bin as f64) * hop_secs).min(duration_secs));
            let outro_start_secs = vocal_activity
                .iter()
                .rposition(|&v| v >= vocal_threshold)
                .map(|bin| (((bin + 1) as f64) * hop_secs).min(duration_secs));
            let outro_start_secs = match (intro_end_secs, outro_start_secs) {
                (Some(intro), Some(outro)) if outro < intro => Some(intro),
                (_, outro) => outro,
            };

            let analyzed_at = Self::current_unix_secs() as i64;
            let analysis = TrackAnalysis {
                track_id,
                analysis_version: AUTOMIX_ANALYSIS_VERSION,
                duration_secs,
                bpm: decoded.bpm,
                beats: decoded.beats,
                downbeats: decoded.downbeats,
                vocal_activity,
                intro_end_secs,
                outro_start_secs,
                loudness_rms_db: if loudness_rms_db.is_finite() {
                    loudness_rms_db.clamp(-100.0, 0.0)
                } else {
                    -100.0
                },
                camelot_key: camelot_key.and_then(|k| {
                    let trimmed = k.trim().to_string();
                    (!trimmed.is_empty()).then_some(trimmed)
                }),
                model_version: Some(BEAT_THIS_MODEL_VERSION),
                analyzed_at,
            };

            if let Some(db) = cache_db {
                db.set_track_analysis(&analysis);
            }
            Ok(AndroidTrackAnalysis::from(analysis))
        })
        .await
        .map_err(|err| SonataAndroidError::Internal {
            reason: format!("BeatThis/VAD analysis task failed: {err}"),
        })?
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

    /// Summarizes persisted CLAP taste clusters for `scope` (falling back to `"global"` in core).
    pub async fn get_taste_cluster_summary(
        &self,
        scope: String,
    ) -> Option<AndroidTasteClusterSummary> {
        let stats_db = Arc::clone(&self.stats_db);
        let paths = self.paths.clone();
        tokio::task::spawn_blocking(move || {
            let db = Self::open_or_get_stats_db_blocking(&stats_db, &paths).ok()?;
            let summary = db.summarize_taste_clusters(&scope).ok()?;
            Some(AndroidTasteClusterSummary::from(summary))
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
