//! Shared ONNX Runtime owner for the 3-model Sonata family (`Motif v2`, `Cadence v1`, `Verse v1`).
//!
//! Holds one lazily loaded cached `Session` per model with strict input/output shape checks.
//! Inference runs cleanly on blocking threads without stalling playback or async executors.

use anyhow::{ensure, Context as _, Result};
use ort::session::builder::GraphOptimizationLevel;
use ort::session::Session;
use ort::value::Tensor;
use sonata_core::automix::{
    cleanup_legacy_models, inspect_sonata_models_status, CadenceOutput, MotifAnalysis,
    SonataModelKind, SonataModelsStatus, CADENCE_MODEL_VERSION, MOTIF_MODEL_VERSION, VERSE_VOCAB,
};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};

const ORT_INTRA_THREADS: usize = 2;
const VERSE_CHUNK_FRAMES: usize = 2_000;

/// Shared session owner for `Motif v2`, `Cadence v1`, and `Verse v1`.
/// Reuses the single process-wide ONNX Runtime environment owned by `crate::automix`.
#[derive(Clone)]
pub struct SonataModelsOwner {
    models_dir: PathBuf,
    motif: Arc<Mutex<Option<Session>>>,
    cadence: Arc<Mutex<Option<Session>>>,
    verse: Arc<Mutex<Option<Session>>>,
}

impl SonataModelsOwner {
    pub fn new(models_dir: impl Into<PathBuf>) -> Self {
        Self {
            models_dir: models_dir.into(),
            motif: Arc::new(Mutex::new(None)),
            cadence: Arc::new(Mutex::new(None)),
            verse: Arc::new(Mutex::new(None)),
        }
    }

    pub fn models_dir(&self) -> &Path {
        &self.models_dir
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

    /// Removes legacy Automix model files if present.
    pub fn cleanup_legacy(dir: &Path) -> Result<Vec<String>> {
        cleanup_legacy_models(dir).map_err(|err| anyhow::anyhow!("{err}"))
    }

    fn slot(&self, kind: SonataModelKind) -> &Arc<Mutex<Option<Session>>> {
        match kind {
            SonataModelKind::Motif => &self.motif,
            SonataModelKind::Cadence => &self.cadence,
            SonataModelKind::Verse => &self.verse,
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
            meta.file_type().is_file()
                && !meta.file_type().is_symlink()
                && meta.len() == spec.size_bytes,
            "model file invalid for {}: {} (expected {} bytes, got {})",
            spec.display_name,
            path.display(),
            spec.size_bytes,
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

    /// Runs Motif v2 on a blocking worker thread.
    pub async fn infer_motif_blocking(
        &self,
        mel: Vec<f32>,
        frames: usize,
    ) -> Result<MotifAnalysis> {
        let owner = self.clone();
        tokio::task::spawn_blocking(move || owner.infer_motif(&mel, frames))
            .await
            .context("motif inference task panicked")?
    }

    /// Runs Cadence v1 on a blocking worker thread.
    pub async fn infer_cadence_blocking(
        &self,
        mel: Vec<f32>,
        frames: usize,
    ) -> Result<CadenceOutput> {
        let owner = self.clone();
        tokio::task::spawn_blocking(move || owner.infer_cadence(&mel, frames))
            .await
            .context("cadence inference task panicked")?
    }

    /// Runs Verse v1 on a blocking worker thread.
    pub async fn infer_verse_blocking(
        &self,
        mel_16k: Vec<f32>,
        frames: usize,
    ) -> Result<(Vec<f32>, usize)> {
        let owner = self.clone();
        tokio::task::spawn_blocking(move || owner.infer_verse(&mel_16k, frames))
            .await
            .context("verse inference task panicked")?
    }

    /// Runs Sonata Verse v1 in 2000-frame (20s at 100 fps) windows and concatenates `[out_frames, 29]`
    /// `log_probs` cleanly across long tracks.
    pub fn infer_verse_chunked(
        &self,
        mel_16k: &[f32],
        total_frames: usize,
    ) -> Result<(Vec<f32>, usize)> {
        ensure!(total_frames > 0, "verse mel_16k requires frames > 0");
        ensure!(
            mel_16k.len() == total_frames * 80,
            "verse mel_16k shape mismatch: expected {}, got {}",
            total_frames * 80,
            mel_16k.len()
        );
        if total_frames <= VERSE_CHUNK_FRAMES {
            return self.infer_verse(mel_16k, total_frames);
        }
        let mut combined_probs = Vec::new();
        let mut combined_frames = 0usize;
        let mut start = 0usize;
        while start < total_frames {
            let chunk_frames = (total_frames - start).min(VERSE_CHUNK_FRAMES);
            let slice = &mel_16k[start * 80..(start + chunk_frames) * 80];
            // Avoid 1-frame Conv1d subsampling collapse by skipping an orphan trailing frame.
            if chunk_frames < 2 && combined_frames > 0 {
                break;
            }
            let (probs, out_frames) = self.infer_verse(slice, chunk_frames)?;
            combined_probs.extend_from_slice(&probs);
            combined_frames += out_frames;
            start += chunk_frames;
        }
        Ok((combined_probs, combined_frames))
    }

    /// Runs chunked Verse v1 inference on a blocking worker thread.
    pub async fn infer_verse_chunked_blocking(
        &self,
        mel_16k: Vec<f32>,
        total_frames: usize,
    ) -> Result<(Vec<f32>, usize)> {
        let owner = self.clone();
        tokio::task::spawn_blocking(move || owner.infer_verse_chunked(&mel_16k, total_frames))
            .await
            .context("chunked verse inference task panicked")?
    }

    /// Runs Sonata Motif v2 on a `[1, frames, 128]` row-major Slaney Mel spectrogram.
    pub fn infer_motif(&self, mel: &[f32], frames: usize) -> Result<MotifAnalysis> {
        ensure!(frames > 0, "motif mel requires frames > 0");
        ensure!(
            mel.len() == frames * 128,
            "motif mel shape mismatch: expected {}, got {}",
            frames * 128,
            mel.len()
        );
        if self
            .motif
            .lock()
            .map_err(|_| anyhow::anyhow!("lock poisoned"))?
            .is_none()
        {
            self.load_session(SonataModelKind::Motif)?;
        }
        let mut guard = self
            .motif
            .lock()
            .map_err(|_| anyhow::anyhow!("motif session lock poisoned"))?;
        let session = guard.as_mut().context("motif session missing")?;
        let input = Tensor::from_array(([1usize, frames, 128usize], mel.to_vec()))
            .context("cannot construct motif input tensor")?;
        let outputs = session
            .run(ort::inputs!["mel" => input])
            .context("motif inference failed")?;

        let (_, emb_slice) = outputs[0]
            .try_extract_tensor::<f32>()
            .context("invalid motif embedding tensor")?;
        let (_, mood_slice) = outputs[1]
            .try_extract_tensor::<f32>()
            .context("invalid motif mood tensor")?;
        let (_, genre_slice) = outputs[2]
            .try_extract_tensor::<f32>()
            .context("invalid motif genre tensor")?;
        ensure!(
            emb_slice.len() == 64,
            "motif embedding must have 64 elements"
        );
        ensure!(
            mood_slice.len() == 4,
            "motif mood_scores must have 4 elements"
        );
        ensure!(
            genre_slice.len() == 20,
            "motif genre_scores must have 20 elements"
        );
        let mut mood_scores = [0.0_f32; 4];
        mood_scores.copy_from_slice(mood_slice);
        Ok(MotifAnalysis {
            model_version: MOTIF_MODEL_VERSION,
            embedding: emb_slice.to_vec(),
            mood_scores,
            genre_scores: genre_slice.to_vec(),
        })
    }

    /// Runs Sonata Cadence v2 on a `[1, frames, 128]` row-major Slaney Mel spectrogram.
    pub fn infer_cadence(&self, mel: &[f32], frames: usize) -> Result<CadenceOutput> {
        ensure!(frames > 0, "cadence mel requires frames > 0");
        ensure!(
            mel.len() == frames * 128,
            "cadence mel shape mismatch: expected {}, got {}",
            frames * 128,
            mel.len()
        );
        if self
            .cadence
            .lock()
            .map_err(|_| anyhow::anyhow!("lock poisoned"))?
            .is_none()
        {
            self.load_session(SonataModelKind::Cadence)?;
        }
        let mut guard = self
            .cadence
            .lock()
            .map_err(|_| anyhow::anyhow!("cadence session lock poisoned"))?;
        let session = guard.as_mut().context("cadence session missing")?;
        let input = Tensor::from_array(([1usize, frames, 128usize], mel.to_vec()))
            .context("cannot construct cadence input tensor")?;
        let outputs = session
            .run(ort::inputs!["mel" => input])
            .context("cadence inference failed")?;

        let (_, vocal_slice) = outputs[0]
            .try_extract_tensor::<f32>()
            .context("invalid cadence vocal_activity tensor")?;
        let (_, energy_slice) = outputs[1]
            .try_extract_tensor::<f32>()
            .context("invalid cadence section_energy tensor")?;
        let (_, camelot_slice) = outputs[2]
            .try_extract_tensor::<f32>()
            .context("invalid cadence camelot_probs tensor")?;
        ensure!(
            camelot_slice.len() == 24,
            "cadence camelot_probs must have 24 elements"
        );
        let mut camelot_probs = [0.0_f32; 24];
        camelot_probs.copy_from_slice(camelot_slice);
        let (beat_logits, downbeat_logits, tempo_probs, loudness_lufs) = if outputs.len() >= 7 {
            let (_, beat_slice) = outputs[3]
                .try_extract_tensor::<f32>()
                .context("invalid cadence beat_logits tensor")?;
            let (_, downbeat_slice) = outputs[4]
                .try_extract_tensor::<f32>()
                .context("invalid cadence downbeat_logits tensor")?;
            let (_, tempo_slice) = outputs[5]
                .try_extract_tensor::<f32>()
                .context("invalid cadence tempo_probs tensor")?;
            let (_, lufs_slice) = outputs[6]
                .try_extract_tensor::<f32>()
                .context("invalid cadence loudness_lufs tensor")?;
            ensure!(
                tempo_slice.len() == 181,
                "cadence tempo_probs must have 181 elements"
            );
            (
                beat_slice.to_vec(),
                downbeat_slice.to_vec(),
                tempo_slice.to_vec(),
                lufs_slice.to_vec(),
            )
        } else {
            (Vec::new(), Vec::new(), Vec::new(), Vec::new())
        };
        Ok(CadenceOutput {
            model_version: CADENCE_MODEL_VERSION,
            vocal_activity: vocal_slice.to_vec(),
            section_energy: energy_slice.to_vec(),
            camelot_probs,
            beat_logits,
            downbeat_logits,
            tempo_probs,
            loudness_lufs,
        })
    }

    /// Runs Sonata Verse v1 on a `[1, frames, 80]` 16 kHz Slaney Mel spectrogram.
    /// Returns `(log_probs, out_frames)` over the 29-token Romanized CTC vocabulary.
    pub fn infer_verse(&self, mel_16k: &[f32], frames: usize) -> Result<(Vec<f32>, usize)> {
        ensure!(frames > 0, "verse mel_16k requires frames > 0");
        ensure!(
            mel_16k.len() == frames * 80,
            "verse mel_16k shape mismatch: expected {}, got {}",
            frames * 80,
            mel_16k.len()
        );
        if self
            .verse
            .lock()
            .map_err(|_| anyhow::anyhow!("lock poisoned"))?
            .is_none()
        {
            self.load_session(SonataModelKind::Verse)?;
        }
        let mut guard = self
            .verse
            .lock()
            .map_err(|_| anyhow::anyhow!("verse session lock poisoned"))?;
        let session = guard.as_mut().context("verse session missing")?;
        let input = Tensor::from_array(([1usize, frames, 80usize], mel_16k.to_vec()))
            .context("cannot construct verse input tensor")?;
        let outputs = session
            .run(ort::inputs!["mel_16k" => input])
            .context("verse inference failed")?;

        let (shape, probs) = outputs[0]
            .try_extract_tensor::<f32>()
            .context("invalid verse log_probs tensor")?;
        let vocab = VERSE_VOCAB.len();
        ensure!(
            shape.len() == 3 && shape[2] as usize == vocab,
            "unexpected verse output shape: {shape:?}"
        );
        let out_frames = shape[1].max(0) as usize;
        ensure!(
            probs.len() == out_frames * vocab,
            "verse output length mismatch"
        );
        Ok((probs.to_vec(), out_frames))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rejects_invalid_tensor_shapes_and_missing_models() {
        let missing = std::env::temp_dir().join("sonata_models_nonexistent_dir_xyz");
        let owner = SonataModelsOwner::new(&missing);
        assert!(!owner.status(false).all_verified);

        assert!(owner.infer_motif(&[0.0; 10], 1).is_err());
        assert!(owner.infer_motif(&[0.0; 128], 0).is_err());
        assert!(owner.infer_motif(&[0.0; 128], 1).is_err());

        assert!(owner.infer_cadence(&[0.0; 10], 1).is_err());
        assert!(owner.infer_cadence(&[0.0; 128], 1).is_err());

        assert!(owner.infer_verse(&[0.0; 10], 1).is_err());
        assert!(owner.infer_verse(&[0.0; 80], 1).is_err());
        owner.unload_all();
    }

    #[test]
    fn per_model_status_and_paths_are_isolated() {
        let cases = [
            (
                SonataModelKind::Motif,
                SonataModelKind::Cadence,
                SonataModelKind::Verse,
            ),
            (
                SonataModelKind::Cadence,
                SonataModelKind::Motif,
                SonataModelKind::Verse,
            ),
            (
                SonataModelKind::Verse,
                SonataModelKind::Motif,
                SonataModelKind::Cadence,
            ),
        ];
        for (idx, (missing, present_a, present_b)) in cases.into_iter().enumerate() {
            let dir = std::env::temp_dir().join(format!(
                "sonata_models_isolation_{}_{}_{}",
                std::process::id(),
                idx,
                missing.as_key()
            ));
            let _ = std::fs::remove_dir_all(&dir);
            std::fs::create_dir_all(&dir).unwrap();
            for kind in [present_a, present_b] {
                let spec = kind.spec();
                let f = std::fs::File::create(dir.join(spec.filename)).unwrap();
                f.set_len(spec.size_bytes).unwrap();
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
    fn verifies_all_three_bundled_sonata_onnx_models_if_present() {
        let Some(bundled) = crate::automix::resolve_bundled_models_dir() else {
            return;
        };
        let owner = SonataModelsOwner::new(bundled);
        let status = owner.status(true);
        assert!(
            status.all_verified,
            "bundled models failed sha256: {status:?}"
        );
        assert_eq!(status.models.len(), 3);
    }

    #[test]
    fn real_onnx_parity_motif_cadence_verse_and_alignment() {
        use sonata_core::automix::dsp::{compute_sonata_mel_128, compute_verse_mel_16k};
        use sonata_core::lyrics::align::align_plain_lyrics_with_verse;
        use std::f64::consts::PI;

        let Some(bundled) = crate::automix::resolve_bundled_models_dir() else {
            eprintln!("[SKIP] bundled Sonata ONNX models dir not found");
            return;
        };
        if let Err(err) = crate::automix::ensure_ort_runtime() {
            eprintln!("[SKIP] compatible ONNX Runtime dylib unavailable on host: {err}");
            return;
        }

        let owner = SonataModelsOwner::new(bundled);
        let repo_root = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../..");
        let artifacts = repo_root.join("scripts/colab/artifacts");

        // Helper for cosine similarity and MAE.
        let mae = |a: &[f32], b: &[f32]| -> f32 {
            assert_eq!(a.len(), b.len());
            a.iter()
                .zip(b.iter())
                .map(|(x, y)| (x - y).abs())
                .sum::<f32>()
                / (a.len().max(1) as f32)
        };
        let cosine = |a: &[f32], b: &[f32]| -> f32 {
            assert_eq!(a.len(), b.len());
            let mut dot = 0.0f64;
            let mut na = 0.0f64;
            let mut nb = 0.0f64;
            for (&x, &y) in a.iter().zip(b.iter()) {
                dot += f64::from(x) * f64::from(y);
                na += f64::from(x) * f64::from(x);
                nb += f64::from(y) * f64::from(y);
            }
            (dot / (na * nb).sqrt().max(1e-12)) as f32
        };

        // 1. Motif v2 & Cadence v1: 440 Hz sine, 30s, amp=0.25 at 22050 Hz.
        let pcm_22k: Vec<f32> = (0..(22_050 * 30))
            .map(|i| (0.25 * (2.0 * PI * 440.0 * (i as f64) / 22_050.0).sin()) as f32)
            .collect();
        let (mel_128, frames_128) = compute_sonata_mel_128(&pcm_22k);
        assert_eq!(frames_128, 1501);

        let motif_parity: serde_json::Value = serde_json::from_str(
            &std::fs::read_to_string(artifacts.join("motif_v2/sonata_motif_v2_parity.json"))
                .expect("read motif parity json"),
        )
        .expect("parse motif parity json");
        let parse_f32_arr = |v: &serde_json::Value| -> Vec<f32> {
            v.as_array()
                .expect("json array")
                .iter()
                .map(|x| x.as_f64().expect("json number") as f32)
                .collect()
        };
        let mel_ref_128 = parse_f32_arr(&motif_parity["mel_first_frame_16"]);
        let mel_128_mae = mae(&mel_128[..16], &mel_ref_128);
        eprintln!("[PARITY] motif_v2 mel_first_frame_16 MAE={mel_128_mae:.6}");
        assert!(mel_128_mae < 1e-3, "motif mel MAE too high: {mel_128_mae}");

        // Match Colab parity script: slice to exact CLIP_FRAMES = 1500 frames.
        let clip_frames_128 = 1500usize;
        let motif = owner
            .infer_motif(&mel_128[..clip_frames_128 * 128], clip_frames_128)
            .expect("motif_v2 inference succeeds");
        let ref_emb = parse_f32_arr(&motif_parity["sine_embedding"]);
        let ref_mood = parse_f32_arr(&motif_parity["sine_mood_scores"]);
        let ref_genre = parse_f32_arr(&motif_parity["sine_genre_scores"]);
        let motif_cos = cosine(&motif.embedding, &ref_emb);
        let motif_mood_mae = mae(&motif.mood_scores, &ref_mood);
        let motif_genre_mae = mae(&motif.genre_scores, &ref_genre);
        let motif_norm: f32 = motif.embedding.iter().map(|v| v * v).sum::<f32>().sqrt();
        eprintln!(
            "[PARITY] motif_v2 norm={motif_norm:.6} emb_cos={motif_cos:.6} mood_MAE={motif_mood_mae:.6} genre_MAE={motif_genre_mae:.6}"
        );
        eprintln!(
            "[PARITY] motif_v2 got_emb[..4]={:?} ref_emb[..4]={:?}",
            &motif.embedding[..4],
            &ref_emb[..4]
        );
        eprintln!(
            "[PARITY] motif_v2 got_mood={:?} ref_mood={:?}",
            motif.mood_scores, ref_mood
        );

        let cadence_parity: serde_json::Value = serde_json::from_str(
            &std::fs::read_to_string(artifacts.join("cadence_v2/sonata_cadence_v2_parity.json"))
                .expect("read cadence v2 parity json"),
        )
        .expect("parse cadence v2 parity json");
        let cadence = owner
            .infer_cadence(&mel_128[..clip_frames_128 * 128], clip_frames_128)
            .expect("cadence_v2 inference succeeds");
        let ref_vocal = parse_f32_arr(&cadence_parity["sine_vocal_activity_first_32"]);
        let ref_energy = parse_f32_arr(&cadence_parity["sine_section_energy_first_32"]);
        let ref_camelot = parse_f32_arr(&cadence_parity["sine_camelot_probs"]);
        let ref_beats = parse_f32_arr(&cadence_parity["sine_beat_logits_first_32"]);
        let ref_downbeats = parse_f32_arr(&cadence_parity["sine_downbeat_logits_first_32"]);
        let ref_lufs = parse_f32_arr(&cadence_parity["sine_loudness_lufs_first_32"]);
        let ref_top_bpm = cadence_parity["sine_tempo_probs_top5"][0]["bpm"]
            .as_u64()
            .unwrap() as usize;
        let cad_vocal_mae = mae(&cadence.vocal_activity[..32], &ref_vocal);
        let cad_energy_mae = mae(&cadence.section_energy[..32], &ref_energy);
        let cad_camelot_mae = mae(&cadence.camelot_probs, &ref_camelot);
        let cad_beat_mae = mae(&cadence.beat_logits[..32], &ref_beats);
        let cad_db_mae = mae(&cadence.downbeat_logits[..32], &ref_downbeats);
        let cad_lufs_mae = mae(&cadence.loudness_lufs[..32], &ref_lufs);
        let got_top_bpm = 40
            + cadence
                .tempo_probs
                .iter()
                .enumerate()
                .max_by(|a, b| a.1.total_cmp(b.1))
                .map(|(i, _)| i)
                .unwrap();
        let ref_top = ref_camelot
            .iter()
            .enumerate()
            .max_by(|a, b| a.1.total_cmp(b.1))
            .map(|(i, _)| i)
            .unwrap();
        eprintln!(
            "[PARITY] cadence_v2 vocal_MAE={cad_vocal_mae:.6} energy_MAE={cad_energy_mae:.6} camelot_MAE={cad_camelot_mae:.6} beat_MAE={cad_beat_mae:.6} db_MAE={cad_db_mae:.6} lufs_MAE={cad_lufs_mae:.6} top_key={} (ref_top={}) top_bpm={got_top_bpm} (ref_bpm={ref_top_bpm})",
            cadence.top_camelot_key(),
            sonata_core::automix::CAMELOT_LABELS[ref_top]
        );

        // 2. Verse v1: 440 Hz sine, 20s, amp=0.25 at 16000 Hz (also tests chunked >2000 frames).
        let pcm_16k: Vec<f32> = (0..(16_000 * 20))
            .map(|i| (0.25 * (2.0 * PI * 440.0 * (i as f64) / 16_000.0).sin()) as f32)
            .collect();
        let (mel_80, frames_80) = compute_verse_mel_16k(&pcm_16k);
        assert_eq!(frames_80, 2001);

        let verse_parity: serde_json::Value = serde_json::from_str(
            &std::fs::read_to_string(artifacts.join("verse_v1/sonata_verse_v1_parity.json"))
                .expect("read verse parity json"),
        )
        .expect("parse verse parity json");
        let mel_ref_80 = parse_f32_arr(&verse_parity["mel_first_frame_16"]);
        let mel_80_mae = mae(&mel_80[..16], &mel_ref_80);
        eprintln!("[PARITY] verse_v1 mel_first_frame_16 MAE={mel_80_mae:.6}");

        let (verse_probs, out_frames) = owner
            .infer_verse_chunked(&mel_80, frames_80)
            .expect("verse_v1 chunked inference succeeds");
        let ref_out_frames = verse_parity["output_shape"][0].as_u64().unwrap() as usize;
        let ref_lp = parse_f32_arr(&verse_parity["first_frame_log_probs"]);
        let verse_lp_mae = mae(&verse_probs[..29], &ref_lp);
        eprintln!("[PARITY] verse_v1 out_frames={out_frames} (ref={ref_out_frames}) first_frame_log_probs MAE={verse_lp_mae:.6}");
        eprintln!(
            "[PARITY] verse_v1 got_lp[..6]={:?} ref_lp[..6]={:?}",
            &verse_probs[..6],
            &ref_lp[..6]
        );

        // End-to-end align_plain_lyrics_with_verse on real Verse output.
        let aligned = align_plain_lyrics_with_verse(
            &["hello world".to_string(), "sonata verse".to_string()],
            &verse_probs,
            out_frames,
            sonata_core::automix::VERSE_OUTPUT_FPS,
            0.0,
        )
        .expect("align_plain_lyrics_with_verse succeeds on real Verse output");
        assert_eq!(aligned.len(), 2);
        assert_eq!(aligned[0].words.len(), 2);
        assert!(aligned[0].time_secs <= aligned[1].time_secs);
        eprintln!(
            "[PARITY] verse_v1 align_plain_lyrics_with_verse lines={} t0={:.2}s t1={:.2}s",
            aligned.len(),
            aligned[0].time_secs,
            aligned[1].time_secs
        );

        // Cross-runtime FP16/Q8 CPU tolerances (Level3 Conv/BN/Transformer fusion differs slightly
        // across ONNX Runtime CPU builds).
        assert!(motif_cos > 0.99, "motif embedding cosine={motif_cos}");
        assert!(motif_mood_mae < 0.01, "motif mood MAE={motif_mood_mae}");
        assert!(motif_genre_mae < 0.02, "motif genre MAE={motif_genre_mae}");
        assert!(cad_vocal_mae < 0.05, "cadence vocal MAE={cad_vocal_mae}");
        assert!(cad_energy_mae < 0.02, "cadence energy MAE={cad_energy_mae}");
        assert!(
            cad_camelot_mae < 0.01,
            "cadence camelot MAE={cad_camelot_mae}"
        );
        assert!(cad_beat_mae < 0.2, "cadence beat logits MAE={cad_beat_mae}");
        assert!(cad_db_mae < 0.2, "cadence downbeat logits MAE={cad_db_mae}");
        assert!(cad_lufs_mae < 0.25, "cadence lufs MAE={cad_lufs_mae}");
        assert_eq!(got_top_bpm, ref_top_bpm);
        assert_eq!(cadence.top_camelot_index(), ref_top);
        assert!(mel_80_mae < 1e-3, "verse mel MAE too high: {mel_80_mae}");
        assert_eq!(out_frames, ref_out_frames);
        assert!(
            verse_lp_mae < 0.02,
            "verse first frame log_probs MAE={verse_lp_mae}"
        );

        owner.unload_all();
    }
}
