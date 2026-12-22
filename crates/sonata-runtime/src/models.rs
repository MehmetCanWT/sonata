//! Shared ONNX Runtime owner for the auto-updating 3-model Hugging Face Sonata stack
//! (`ClapAudio`, `BeatThis`, `SileroVad`).
//!
//! 1. **Lazy Sessions**: Holds one lazily loaded cached `Session` per model plus an optional
//!    [`ClapAnchorBank`] for zero-shot mood/genre/instrument anchor scoring.
//! 2. **Metadata-Driven I/O**: Inspects `session.inputs()` and `session.outputs()` with sensible
//!    fallbacks so auto-updated Hugging Face model revisions keep working across minor tensor
//!    naming or Silero v4/v5 differences.
//! 3. **Auto-Update Sync**: Calls `sonata_core::automix::hf_updater` and automatically unloads
//!    cached sessions whenever a newer model revision is installed.

use anyhow::{ensure, Context as _, Result};
use ort::session::builder::GraphOptimizationLevel;
use ort::session::{Session, SessionInputValue, SessionInputs};
use ort::value::Tensor;
use sonata_core::automix::dsp::{CLAP_N_MELS, SILERO_SAMPLE_RATE};
use sonata_core::automix::hf_updater::{download_or_update_model, sync_all_hf_models};
use sonata_core::automix::{
    inspect_sonata_models_status, BeatThisOutput, ClapAnalysis, ClapAnchorBank,
    HfUpdateCheckResult, HfUpdateStatus, SileroVadOutput, SonataModelKind, SonataModelsStatus,
    BEAT_THIS_MODEL_VERSION, CLAP_AUDIO_MODEL_VERSION, CLAP_EMBEDDING_DIM,
    SILERO_VAD_MODEL_VERSION,
};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};

const ORT_INTRA_THREADS: usize = 2;
const BEAT_THIS_N_MELS: usize = 128;
const BEAT_THIS_CHUNK_FRAMES: usize = 1_500;
const SILERO_CHUNK_SAMPLES: usize = 512;
const SILERO_V5_CONTEXT_SAMPLES: usize = 64;
const SILERO_V5_STATE_DIM: usize = 128;
const SILERO_V4_STATE_DIM: usize = 64;
const CLAP_TOP_ANCHORS: usize = 8;

/// Shared session owner for `ClapAudio`, `BeatThis`, and `SileroVad`.
/// Reuses the single process-wide ONNX Runtime environment owned by `crate::automix`.
#[derive(Clone)]
pub struct SonataModelsOwner {
    models_dir: PathBuf,
    clap_audio: Arc<Mutex<Option<Session>>>,
    beat_this: Arc<Mutex<Option<Session>>>,
    silero_vad: Arc<Mutex<Option<Session>>>,
    clap_anchor_bank: Arc<Mutex<Option<ClapAnchorBank>>>,
}

impl SonataModelsOwner {
    pub fn new(models_dir: impl Into<PathBuf>) -> Self {
        Self {
            models_dir: models_dir.into(),
            clap_audio: Arc::new(Mutex::new(None)),
            beat_this: Arc::new(Mutex::new(None)),
            silero_vad: Arc::new(Mutex::new(None)),
            clap_anchor_bank: Arc::new(Mutex::new(None)),
        }
    }

    pub fn models_dir(&self) -> &Path {
        &self.models_dir
    }

    /// Installs or clears the optional [`ClapAnchorBank`] used to populate `top_anchors`.
    pub fn set_clap_anchor_bank(&self, bank: Option<ClapAnchorBank>) {
        if let Ok(mut guard) = self.clap_anchor_bank.lock() {
            *guard = bank;
        }
    }

    /// Loads a [`ClapAnchorBank`] from raw embedding and label bytes and attaches it to this owner.
    pub fn load_clap_anchor_bank_from_bytes(
        &self,
        embeddings_bytes: &[u8],
        labels_bytes: &[u8],
    ) -> Result<()> {
        let labels_str = std::str::from_utf8(labels_bytes)
            .map_err(|err| anyhow::anyhow!("CLAP anchor labels must be valid UTF-8: {err}"))?;
        let bank = ClapAnchorBank::load_from_bytes(embeddings_bytes, labels_str)
            .map_err(|err| anyhow::anyhow!("cannot load CLAP anchor bank: {err}"))?;
        self.set_clap_anchor_bank(Some(bank));
        Ok(())
    }

    /// Reports verification status of all three Sonata ONNX models inside `models_dir`.
    pub fn status(&self, verify_hashes: bool) -> SonataModelsStatus {
        inspect_sonata_models_status(&self.models_dir, verify_hashes)
    }

    /// Returns `true` when `kind` is verified on disk and ONNX Runtime can initialize.
    pub fn is_model_available(&self, kind: SonataModelKind) -> bool {
        self.status(false).is_verified(kind) && crate::automix::ensure_ort_runtime().is_ok()
    }

    /// Returns the verified on-disk path for `kind`, if installed and verified.
    pub fn model_path(&self, kind: SonataModelKind) -> Option<PathBuf> {
        self.status(false)
            .verified_path(kind)
            .map(Path::to_path_buf)
    }

    /// Synchronizes all three models against Hugging Face, unloading cached sessions for any
    /// model whose installed revision was updated.
    pub async fn sync_hf_models(
        &self,
        client: &reqwest::Client,
        force: bool,
    ) -> Vec<HfUpdateCheckResult> {
        let results = sync_all_hf_models(client, &self.models_dir, force).await;
        for res in &results {
            if res.status == HfUpdateStatus::Updated {
                self.unload(res.kind);
            }
        }
        results
    }

    /// Ensures a single model is installed/checked on Hugging Face, unloading its cached session
    /// if a newer revision replaced the on-disk file.
    pub async fn ensure_model(
        &self,
        client: &reqwest::Client,
        kind: SonataModelKind,
    ) -> Result<HfUpdateCheckResult> {
        let res = download_or_update_model(client, &self.models_dir, kind, false)
            .await
            .map_err(|err| anyhow::anyhow!("model sync failed for {}: {err}", kind.as_key()))?;
        if res.status == HfUpdateStatus::Updated {
            self.unload(kind);
        }
        Ok(res)
    }

    fn slot(&self, kind: SonataModelKind) -> &Arc<Mutex<Option<Session>>> {
        match kind {
            SonataModelKind::ClapAudio => &self.clap_audio,
            SonataModelKind::BeatThis => &self.beat_this,
            SonataModelKind::SileroVad => &self.silero_vad,
        }
    }

    /// Releases the cached ONNX session for `kind` if currently loaded.
    pub fn unload(&self, kind: SonataModelKind) {
        if let Ok(mut guard) = self.slot(kind).lock() {
            *guard = None;
        }
    }

    /// Releases all cached ONNX sessions.
    pub fn unload_all(&self) {
        for kind in SonataModelKind::ALL {
            self.unload(kind);
        }
    }

    fn load_session(&self, kind: SonataModelKind) -> Result<()> {
        let spec = kind.spec();
        let path = self.models_dir.join(spec.filename);
        let meta = std::fs::symlink_metadata(&path).map_err(|err| {
            anyhow::anyhow!(
                "model file missing for {}: {} ({err})",
                spec.display_name,
                path.display()
            )
        })?;
        ensure!(
            meta.file_type().is_file() && !meta.file_type().is_symlink() && meta.len() > 0,
            "model file invalid for {}: {} (expected non-empty regular file, got {} bytes)",
            spec.display_name,
            path.display(),
            meta.len()
        );
        let runtime =
            crate::automix::ensure_ort_runtime().map_err(|msg| anyhow::anyhow!("{msg}"))?;
        let session = Session::builder(&runtime.env)
            .map_err(|err| anyhow::anyhow!("cannot create ONNX Runtime session builder: {err}"))?
            .with_optimization_level(GraphOptimizationLevel::Level3)
            .map_err(|err| anyhow::anyhow!("cannot configure ORT optimization level: {err}"))?
            .with_intra_threads(ORT_INTRA_THREADS)
            .map_err(|err| anyhow::anyhow!("cannot configure ORT thread count: {err}"))?
            .commit_from_file(&path)
            .map_err(|err| anyhow::anyhow!("cannot load ONNX model {}: {err}", path.display()))?;
        let mut guard = self
            .slot(kind)
            .lock()
            .map_err(|_| anyhow::anyhow!("model session lock poisoned"))?;
        *guard = Some(session);
        Ok(())
    }

    /// Runs `ClapAudio` inference on a blocking worker thread.
    pub async fn infer_clap_audio_blocking(
        &self,
        mel: Vec<f32>,
        frames: usize,
    ) -> Result<ClapAnalysis> {
        let owner = self.clone();
        tokio::task::spawn_blocking(move || owner.infer_clap_audio(&mel, frames))
            .await
            .context("CLAP audio inference task panicked")?
    }

    /// Runs `BeatThis` inference on a blocking worker thread.
    pub async fn infer_beat_this_blocking(
        &self,
        mel: Vec<f32>,
        frames: usize,
    ) -> Result<BeatThisOutput> {
        let owner = self.clone();
        tokio::task::spawn_blocking(move || owner.infer_beat_this(&mel, frames))
            .await
            .context("BeatThis inference task panicked")?
    }

    /// Runs `SileroVad` inference on a blocking worker thread.
    pub async fn infer_silero_vad_blocking(&self, pcm_16k: Vec<f32>) -> Result<SileroVadOutput> {
        let owner = self.clone();
        tokio::task::spawn_blocking(move || owner.infer_silero_vad(&pcm_16k))
            .await
            .context("Silero VAD inference task panicked")?
    }

    /// Runs `ClapAudio` on a row-major `[frames, 64]` Mel spectrogram and returns an L2-normalized
    /// 512-D embedding plus optional anchor scores.
    pub fn infer_clap_audio(&self, mel: &[f32], frames: usize) -> Result<ClapAnalysis> {
        ensure!(frames > 0, "CLAP mel requires frames > 0");
        ensure!(
            mel.len() == frames * CLAP_N_MELS,
            "CLAP mel shape mismatch: expected {}, got {}",
            frames * CLAP_N_MELS,
            mel.len()
        );
        if self
            .clap_audio
            .lock()
            .map_err(|_| anyhow::anyhow!("CLAP session lock poisoned"))?
            .is_none()
        {
            self.load_session(SonataModelKind::ClapAudio)?;
        }
        let mut guard = self
            .clap_audio
            .lock()
            .map_err(|_| anyhow::anyhow!("CLAP session lock poisoned"))?;
        let session = guard.as_mut().context("CLAP session missing")?;

        let input_name = find_input_name(session, &["input_features", "mel", "audio_features"], 0)?;
        let output_name = find_output_name(
            session,
            &["audio_embeds", "pooler_output", "embedding", "embeddings"],
            0,
        )?;
        let input_shape = session
            .inputs()
            .iter()
            .find(|i| i.name() == input_name)
            .and_then(|i| i.dtype().tensor_shape())
            .map(|s| s.to_vec())
            .unwrap_or_else(|| vec![1, 1, -1, CLAP_N_MELS as i64]);

        let (tensor_shape, tensor_data) = build_clap_input_tensor(&input_shape, mel, frames);
        let input_tensor = Tensor::from_array((tensor_shape, tensor_data))
            .context("cannot construct CLAP input tensor")?;
        let inputs = SessionInputs::from(vec![(input_name, SessionInputValue::from(input_tensor))]);
        let outputs = session.run(inputs).context("CLAP inference failed")?;

        let out_val = outputs
            .get(&output_name)
            .or_else(|| (outputs.len() > 0).then(|| &outputs[0]))
            .context("CLAP output tensor missing")?;
        let (_, emb_slice) = out_val
            .try_extract_tensor::<f32>()
            .context("invalid CLAP audio_embeds tensor")?;
        ensure!(
            emb_slice.len() >= CLAP_EMBEDDING_DIM,
            "CLAP embedding must have at least {} elements, got {}",
            CLAP_EMBEDDING_DIM,
            emb_slice.len()
        );
        let mut embedding = emb_slice[..CLAP_EMBEDDING_DIM].to_vec();
        l2_normalize_in_place(&mut embedding);

        let top_anchors = self
            .clap_anchor_bank
            .lock()
            .ok()
            .and_then(|g| {
                g.as_ref()
                    .map(|bank| bank.score(&embedding, CLAP_TOP_ANCHORS))
            })
            .unwrap_or_default();

        Ok(ClapAnalysis {
            model_version: CLAP_AUDIO_MODEL_VERSION,
            embedding,
            top_anchors,
        })
    }

    /// Runs `BeatThis` on a row-major `[frames, 128]` Mel spectrogram, chunking tracks longer than
    /// 1500 frames cleanly into sequential windows.
    pub fn infer_beat_this(&self, mel: &[f32], frames: usize) -> Result<BeatThisOutput> {
        ensure!(frames > 0, "BeatThis mel requires frames > 0");
        ensure!(
            mel.len() == frames * BEAT_THIS_N_MELS,
            "BeatThis mel shape mismatch: expected {}, got {}",
            frames * BEAT_THIS_N_MELS,
            mel.len()
        );
        if self
            .beat_this
            .lock()
            .map_err(|_| anyhow::anyhow!("BeatThis session lock poisoned"))?
            .is_none()
        {
            self.load_session(SonataModelKind::BeatThis)?;
        }
        let mut guard = self
            .beat_this
            .lock()
            .map_err(|_| anyhow::anyhow!("BeatThis session lock poisoned"))?;
        let session = guard.as_mut().context("BeatThis session missing")?;

        let input_name = find_input_name(
            session,
            &["input_spectrogram", "spect", "mel", "spectrogram"],
            0,
        )?;
        let beat_out_name = find_output_name(session, &["beat", "beat_logits", "beats"], 0)?;
        let downbeat_out_name =
            find_output_name(session, &["downbeat", "downbeat_logits", "downbeats"], 1).ok();

        let mut beat_logits = Vec::with_capacity(frames);
        let mut downbeat_logits = Vec::with_capacity(frames);
        let mut start = 0usize;
        while start < frames {
            let win_frames = (frames - start).min(BEAT_THIS_CHUNK_FRAMES);
            let slice = &mel[start * BEAT_THIS_N_MELS..(start + win_frames) * BEAT_THIS_N_MELS];
            let input_tensor =
                Tensor::from_array(([1usize, win_frames, BEAT_THIS_N_MELS], slice.to_vec()))
                    .context("cannot construct BeatThis input tensor")?;
            let inputs = SessionInputs::from(vec![(
                input_name.clone(),
                SessionInputValue::from(input_tensor),
            )]);
            let outputs = session.run(inputs).context("BeatThis inference failed")?;

            let beat_val = outputs
                .get(&beat_out_name)
                .or_else(|| (outputs.len() > 0).then(|| &outputs[0]))
                .context("BeatThis beat output tensor missing")?;
            let (beat_shape, beat_slice) = beat_val
                .try_extract_tensor::<f32>()
                .context("invalid BeatThis beat tensor")?;

            if let Some(ref db_name) = downbeat_out_name {
                let db_val = outputs
                    .get(db_name)
                    .or_else(|| (outputs.len() >= 2).then(|| &outputs[1]))
                    .context("BeatThis downbeat output tensor missing")?;
                let (_, db_slice) = db_val
                    .try_extract_tensor::<f32>()
                    .context("invalid BeatThis downbeat tensor")?;
                beat_logits.extend_from_slice(beat_slice);
                downbeat_logits.extend_from_slice(db_slice);
            } else if beat_shape.len() == 3 && beat_shape[2] == 2 {
                // Combined [1, T, 2] revision fallback: channel 0 = beat, channel 1 = downbeat.
                for pair in beat_slice.as_chunks::<2>().0 {
                    beat_logits.push(pair[0]);
                    downbeat_logits.push(pair[1]);
                }
            } else {
                anyhow::bail!("BeatThis model missing downbeat output tensor");
            }

            start += win_frames;
        }

        ensure!(
            !beat_logits.is_empty() && beat_logits.len() == downbeat_logits.len(),
            "BeatThis output length mismatch: beat={}, downbeat={}",
            beat_logits.len(),
            downbeat_logits.len()
        );

        Ok(BeatThisOutput {
            model_version: BEAT_THIS_MODEL_VERSION,
            beat_logits,
            downbeat_logits,
        })
    }

    /// Runs `SileroVad` on mono 16 kHz PCM samples in 512-sample chunks, automatically adapting to
    /// Silero v5 (`576`-sample context window + single `state` `[2, 1, 128]`) or v4 (`512`-sample
    /// chunk + split `h`/`c` `[2, 1, 64]`) based on session input metadata.
    pub fn infer_silero_vad(&self, pcm_16k: &[f32]) -> Result<SileroVadOutput> {
        ensure!(!pcm_16k.is_empty(), "Silero VAD requires non-empty PCM");
        if self
            .silero_vad
            .lock()
            .map_err(|_| anyhow::anyhow!("Silero VAD session lock poisoned"))?
            .is_none()
        {
            self.load_session(SonataModelKind::SileroVad)?;
        }
        let mut guard = self
            .silero_vad
            .lock()
            .map_err(|_| anyhow::anyhow!("Silero VAD session lock poisoned"))?;
        let session = guard.as_mut().context("Silero VAD session missing")?;

        let meta = inspect_silero_io(session)?;
        let num_chunks = pcm_16k.len().div_ceil(SILERO_CHUNK_SAMPLES);
        let mut vocal_activity = Vec::with_capacity(num_chunks);

        let mut prev_context = vec![0.0_f32; SILERO_V5_CONTEXT_SAMPLES];
        let mut state_v5 = vec![0.0_f32; 2 * meta.state_dim];
        let mut state_h = vec![0.0_f32; 2 * meta.state_dim];
        let mut state_c = vec![0.0_f32; 2 * meta.state_dim];

        for chunk_idx in 0..num_chunks {
            let start = chunk_idx * SILERO_CHUNK_SAMPLES;
            let end = (start + SILERO_CHUNK_SAMPLES).min(pcm_16k.len());
            let mut chunk = vec![0.0_f32; SILERO_CHUNK_SAMPLES];
            for (dst, &src) in chunk.iter_mut().zip(&pcm_16k[start..end]) {
                *dst = if src.is_finite() { src } else { 0.0 };
            }

            let audio_buf = if meta.uses_context_window {
                let mut windowed =
                    Vec::with_capacity(SILERO_V5_CONTEXT_SAMPLES + SILERO_CHUNK_SAMPLES);
                windowed.extend_from_slice(&prev_context);
                windowed.extend_from_slice(&chunk);
                prev_context
                    .copy_from_slice(&chunk[SILERO_CHUNK_SAMPLES - SILERO_V5_CONTEXT_SAMPLES..]);
                windowed
            } else {
                chunk
            };
            let audio_len = audio_buf.len();
            let audio_tensor = Tensor::from_array(([1usize, audio_len], audio_buf))
                .context("cannot construct Silero input tensor")?;

            let mut input_pairs: Vec<(String, SessionInputValue<'_>)> = vec![(
                meta.audio_input.clone(),
                SessionInputValue::from(audio_tensor),
            )];

            if meta.is_v5_unified_state {
                let state_tensor =
                    Tensor::from_array(([2usize, 1usize, meta.state_dim], state_v5.clone()))
                        .context("cannot construct Silero state tensor")?;
                input_pairs.push((
                    meta.state_input.clone(),
                    SessionInputValue::from(state_tensor),
                ));
            } else {
                let h_tensor =
                    Tensor::from_array(([2usize, 1usize, meta.state_dim], state_h.clone()))
                        .context("cannot construct Silero h tensor")?;
                let c_tensor =
                    Tensor::from_array(([2usize, 1usize, meta.state_dim], state_c.clone()))
                        .context("cannot construct Silero c tensor")?;
                input_pairs.push((meta.state_input.clone(), SessionInputValue::from(h_tensor)));
                if let Some(ref c_name) = meta.c_input {
                    input_pairs.push((c_name.clone(), SessionInputValue::from(c_tensor)));
                }
            }

            if let Some(ref sr_name) = meta.sr_input {
                let sr_shape = if meta.sr_is_scalar {
                    Vec::<usize>::new()
                } else {
                    vec![1usize]
                };
                let sr_tensor = Tensor::from_array((sr_shape, vec![i64::from(SILERO_SAMPLE_RATE)]))
                    .context("cannot construct Silero sr tensor")?;
                input_pairs.push((sr_name.clone(), SessionInputValue::from(sr_tensor)));
            }

            let outputs = session
                .run(SessionInputs::from(input_pairs))
                .context("Silero VAD inference failed")?;

            let out_val = outputs
                .get(&meta.prob_output)
                .or_else(|| (outputs.len() > 0).then(|| &outputs[0]))
                .context("Silero output tensor missing")?;
            let (_, prob_slice) = out_val
                .try_extract_tensor::<f32>()
                .context("invalid Silero output tensor")?;
            let prob = prob_slice.first().copied().unwrap_or(0.0);
            vocal_activity.push(if prob.is_finite() {
                prob.clamp(0.0, 1.0)
            } else {
                0.0
            });

            if meta.is_v5_unified_state {
                let state_out_val = outputs
                    .get(&meta.state_output)
                    .or_else(|| (outputs.len() >= 2).then(|| &outputs[1]))
                    .context("Silero stateN output tensor missing")?;
                let (_, next_state) = state_out_val
                    .try_extract_tensor::<f32>()
                    .context("invalid Silero stateN tensor")?;
                if next_state.len() == state_v5.len() {
                    state_v5.copy_from_slice(next_state);
                }
            } else {
                let hn_val = outputs
                    .get(&meta.state_output)
                    .or_else(|| (outputs.len() >= 2).then(|| &outputs[1]))
                    .context("Silero hn output tensor missing")?;
                let (_, next_h) = hn_val
                    .try_extract_tensor::<f32>()
                    .context("invalid Silero hn tensor")?;
                if next_h.len() == state_h.len() {
                    state_h.copy_from_slice(next_h);
                }
                if let Some(ref cn_name) = meta.cn_output {
                    let cn_val = outputs
                        .get(cn_name)
                        .or_else(|| (outputs.len() >= 3).then(|| &outputs[2]))
                        .context("Silero cn output tensor missing")?;
                    let (_, next_c) = cn_val
                        .try_extract_tensor::<f32>()
                        .context("invalid Silero cn tensor")?;
                    if next_c.len() == state_c.len() {
                        state_c.copy_from_slice(next_c);
                    }
                }
            }
        }

        Ok(SileroVadOutput {
            model_version: SILERO_VAD_MODEL_VERSION,
            vocal_activity,
        })
    }
}

struct SileroIoMeta {
    audio_input: String,
    state_input: String,
    c_input: Option<String>,
    sr_input: Option<String>,
    sr_is_scalar: bool,
    prob_output: String,
    state_output: String,
    cn_output: Option<String>,
    is_v5_unified_state: bool,
    uses_context_window: bool,
    state_dim: usize,
}

fn inspect_silero_io(session: &Session) -> Result<SileroIoMeta> {
    let audio_input = find_input_name(session, &["input", "audio", "waveform"], 0)?;
    let audio_last_dim = session
        .inputs()
        .iter()
        .find(|i| i.name() == audio_input)
        .and_then(|i| i.dtype().tensor_shape())
        .and_then(|s| s.last().copied());

    let sr_input = session
        .inputs()
        .iter()
        .find(|i| {
            let name = i.name().to_ascii_lowercase();
            name == "sr" || name == "sample_rate"
        })
        .map(|i| i.name().to_string());
    let sr_is_scalar = sr_input.as_deref().is_some_and(|name| {
        session
            .inputs()
            .iter()
            .find(|i| i.name() == name)
            .and_then(|i| i.dtype().tensor_shape())
            .is_some_and(|s| s.is_empty())
    });

    let c_input = session
        .inputs()
        .iter()
        .find(|i| i.name().eq_ignore_ascii_case("c"))
        .map(|i| i.name().to_string());
    let is_v5_unified_state = c_input.is_none();

    let state_input = if is_v5_unified_state {
        find_input_name(session, &["state", "h"], 1)?
    } else {
        find_input_name(session, &["h", "state"], 1)?
    };
    let state_dim_from_meta = session
        .inputs()
        .iter()
        .find(|i| i.name() == state_input)
        .and_then(|i| i.dtype().tensor_shape())
        .and_then(|s| s.last().copied())
        .filter(|&d| d > 0)
        .map(|d| d as usize);
    let state_dim = state_dim_from_meta.unwrap_or(if is_v5_unified_state {
        SILERO_V5_STATE_DIM
    } else {
        SILERO_V4_STATE_DIM
    });
    let uses_context_window = match audio_last_dim {
        Some(576) => true,
        Some(512) => false,
        _ => is_v5_unified_state && state_dim >= SILERO_V5_STATE_DIM,
    };

    let prob_output = find_output_name(session, &["output", "prob", "speech_probs"], 0)?;
    let cn_output = if is_v5_unified_state {
        None
    } else {
        session
            .outputs()
            .iter()
            .find(|o| o.name().eq_ignore_ascii_case("cn"))
            .map(|o| o.name().to_string())
    };
    let state_output = if is_v5_unified_state {
        find_output_name(session, &["stateN", "state_n", "new_state", "state"], 1)?
    } else {
        find_output_name(session, &["hn", "h_n"], 1)?
    };

    Ok(SileroIoMeta {
        audio_input,
        state_input,
        c_input,
        sr_input,
        sr_is_scalar,
        prob_output,
        state_output,
        cn_output,
        is_v5_unified_state,
        uses_context_window,
        state_dim,
    })
}

fn find_input_name(session: &Session, preferred: &[&str], fallback_idx: usize) -> Result<String> {
    let inputs = session.inputs();
    for cand in preferred {
        if let Some(outlet) = inputs.iter().find(|i| i.name() == *cand) {
            return Ok(outlet.name().to_string());
        }
    }
    for cand in preferred {
        if let Some(outlet) = inputs.iter().find(|i| i.name().eq_ignore_ascii_case(cand)) {
            return Ok(outlet.name().to_string());
        }
    }
    inputs
        .get(fallback_idx)
        .map(|i| i.name().to_string())
        .with_context(|| {
            format!("missing ONNX input (preferred: {preferred:?}, idx {fallback_idx})")
        })
}

fn find_output_name(session: &Session, preferred: &[&str], fallback_idx: usize) -> Result<String> {
    let outputs = session.outputs();
    for cand in preferred {
        if let Some(outlet) = outputs.iter().find(|o| o.name() == *cand) {
            return Ok(outlet.name().to_string());
        }
    }
    for cand in preferred {
        if let Some(outlet) = outputs.iter().find(|o| o.name().eq_ignore_ascii_case(cand)) {
            return Ok(outlet.name().to_string());
        }
    }
    outputs
        .get(fallback_idx)
        .map(|o| o.name().to_string())
        .with_context(|| {
            format!("missing ONNX output (preferred: {preferred:?}, idx {fallback_idx})")
        })
}

fn build_clap_input_tensor(shape: &[i64], mel: &[f32], frames: usize) -> (Vec<usize>, Vec<f32>) {
    let rank = shape.len();
    let freq_second_to_last =
        rank >= 2 && shape[rank - 2] == CLAP_N_MELS as i64 && shape[rank - 1] != CLAP_N_MELS as i64;
    let fixed_frames = if freq_second_to_last {
        let d = shape[rank - 1];
        (d > 0).then_some(d as usize)
    } else if rank >= 2 {
        let d = shape[rank - 2];
        (d > 0).then_some(d as usize)
    } else {
        None
    };
    let target_frames = fixed_frames.unwrap_or(frames);

    let data = if freq_second_to_last {
        let mut out = vec![0.0_f32; CLAP_N_MELS * target_frames];
        let copy_frames = frames.min(target_frames);
        for t in 0..copy_frames {
            for f in 0..CLAP_N_MELS {
                out[f * target_frames + t] = mel[t * CLAP_N_MELS + f];
            }
        }
        out
    } else if target_frames == frames {
        mel.to_vec()
    } else {
        let mut out = vec![0.0_f32; target_frames * CLAP_N_MELS];
        let copy_elems = frames.min(target_frames) * CLAP_N_MELS;
        out[..copy_elems].copy_from_slice(&mel[..copy_elems]);
        out
    };

    let tensor_shape = if rank == 3 {
        if freq_second_to_last {
            vec![1usize, CLAP_N_MELS, target_frames]
        } else {
            vec![1usize, target_frames, CLAP_N_MELS]
        }
    } else if freq_second_to_last {
        vec![1usize, 1usize, CLAP_N_MELS, target_frames]
    } else {
        vec![1usize, 1usize, target_frames, CLAP_N_MELS]
    };
    (tensor_shape, data)
}

fn l2_normalize_in_place(vec: &mut [f32]) {
    let norm_sq: f64 = vec.iter().map(|&v| f64::from(v) * f64::from(v)).sum();
    let norm = norm_sq.sqrt();
    if norm > 1e-12 && norm.is_finite() {
        let inv = (1.0 / norm) as f32;
        for v in vec.iter_mut() {
            *v *= inv;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rejects_invalid_tensor_shapes_and_missing_models() {
        let missing = std::env::temp_dir().join("sonata_models_nonexistent_dir_hf_xyz");
        let owner = SonataModelsOwner::new(&missing);
        assert!(!owner.status(false).all_verified);

        assert!(owner.infer_clap_audio(&[0.0; 10], 1).is_err());
        assert!(owner.infer_clap_audio(&[0.0; CLAP_N_MELS], 0).is_err());
        assert!(owner.infer_clap_audio(&[0.0; CLAP_N_MELS], 1).is_err());

        assert!(owner.infer_beat_this(&[0.0; 10], 1).is_err());
        assert!(owner.infer_beat_this(&[0.0; BEAT_THIS_N_MELS], 0).is_err());
        assert!(owner.infer_beat_this(&[0.0; BEAT_THIS_N_MELS], 1).is_err());

        assert!(owner.infer_silero_vad(&[]).is_err());
        assert!(owner
            .infer_silero_vad(&[0.0; SILERO_CHUNK_SAMPLES])
            .is_err());
        owner.unload_all();
    }

    #[test]
    fn per_model_status_and_paths_are_isolated() {
        let cases = [
            (
                SonataModelKind::ClapAudio,
                SonataModelKind::BeatThis,
                SonataModelKind::SileroVad,
            ),
            (
                SonataModelKind::BeatThis,
                SonataModelKind::ClapAudio,
                SonataModelKind::SileroVad,
            ),
            (
                SonataModelKind::SileroVad,
                SonataModelKind::ClapAudio,
                SonataModelKind::BeatThis,
            ),
        ];
        for (idx, (missing, present_a, present_b)) in cases.into_iter().enumerate() {
            let dir = std::env::temp_dir().join(format!(
                "sonata_models_hf_isolation_{}_{}_{}",
                std::process::id(),
                idx,
                missing.as_key()
            ));
            let _ = std::fs::remove_dir_all(&dir);
            std::fs::create_dir_all(&dir).unwrap();
            for kind in [present_a, present_b] {
                let spec = kind.spec();
                let f = std::fs::File::create(dir.join(spec.filename)).unwrap();
                let target_len = if spec.default_size_bytes > 0 {
                    spec.default_size_bytes
                } else {
                    1_024
                };
                f.set_len(target_len).unwrap();
            }

            let owner = SonataModelsOwner::new(&dir);
            let status = owner.status(false);
            assert!(!status.all_verified);
            assert!(!status.is_verified(missing));
            assert!(status.is_verified(present_a));
            assert!(status.is_verified(present_b));
            assert_eq!(owner.model_path(missing), None);
            assert_eq!(
                owner.model_path(present_a),
                Some(dir.join(present_a.spec().filename))
            );
            assert_eq!(
                owner.model_path(present_b),
                Some(dir.join(present_b.spec().filename))
            );
            assert!(owner.load_session(missing).is_err());

            let _ = std::fs::remove_dir_all(&dir);
        }
    }

    #[test]
    fn clap_input_tensor_builder_adapts_layout_and_fixed_frames() {
        let mel: Vec<f32> = (0..(2 * CLAP_N_MELS)).map(|i| i as f32).collect();

        // Standard [1, 1, 1001, 64] pads cleanly.
        let (shape, data) = build_clap_input_tensor(&[1, 1, 4, CLAP_N_MELS as i64], &mel, 2);
        assert_eq!(shape, vec![1, 1, 4, CLAP_N_MELS]);
        assert_eq!(data.len(), 4 * CLAP_N_MELS);
        assert_eq!(&data[..mel.len()], mel.as_slice());
        assert!(data[mel.len()..].iter().all(|&v| v == 0.0));

        // Transposed [1, 1, 64, T] layout.
        let (t_shape, t_data) = build_clap_input_tensor(&[1, 1, CLAP_N_MELS as i64, -1], &mel, 2);
        assert_eq!(t_shape, vec![1, 1, CLAP_N_MELS, 2]);
        assert_eq!(t_data[0], 0.0);
        assert_eq!(t_data[1], CLAP_N_MELS as f32);
        assert_eq!(t_data[2], 1.0);
    }

    #[test]
    fn l2_normalize_unit_length_and_zero_safe() {
        let mut v = vec![3.0_f32, 4.0_f32];
        l2_normalize_in_place(&mut v);
        let norm: f32 = v.iter().map(|x| x * x).sum::<f32>().sqrt();
        assert!((norm - 1.0).abs() < 1e-5);

        let mut zero = vec![0.0_f32; 4];
        l2_normalize_in_place(&mut zero);
        assert!(zero.iter().all(|&x| x == 0.0));
    }
}
