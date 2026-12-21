//! Unified Sonata ONNX model catalog (`Motif v2`, `Cadence v2`, `Verse v1`).
//!
//! Replaces the legacy two-model Automix catalog with the three published
//! Sonata models and provides strict SHA-256 verification plus legacy file cleanup.

use crate::auth::cookies::{create_private_file, ensure_private_dir};
use crate::automix::models::verify_file_sha256;
use crate::error::CoreError;
use serde::{Deserialize, Serialize};
use sha2::{Digest as _, Sha256};
use std::fs;
use std::io::Write as _;
use std::path::{Path, PathBuf};

pub const MOTIF_MODEL_VERSION: u32 = 2;
pub const CADENCE_MODEL_VERSION: u32 = 2;
pub const VERSE_MODEL_VERSION: u32 = 1;

pub const MOTIF_MODEL_FILENAME: &str = "sonata_motif_v2_fp16.onnx";
pub const MOTIF_MODEL_SHA256: &str =
    "75e6c34abd6b3d82914ec29bad01a2738593d0379d1e145b69e7d9c4347ad612";
pub const MOTIF_MODEL_SIZE_BYTES: u64 = 7_030_368;
pub const MOTIF_RELEASE_TAG: &str = "sonata-motif-v2";
pub const MOTIF_HF_URL: &str =
    "https://huggingface.co/mehmetcanwt/sonata-motif/resolve/main/v2/sonata_motif_v2_fp16.onnx";

pub const CADENCE_MODEL_FILENAME: &str = "sonata_cadence_v2_fp16.onnx";
pub const CADENCE_MODEL_SHA256: &str =
    "a476a856fc8ad9f32115fef3bf0debf9be94a99eea633df37c759a6d8e02f12a";
pub const CADENCE_MODEL_SIZE_BYTES: u64 = 4_796_209;
pub const CADENCE_RELEASE_TAG: &str = "sonata-cadence-v2";
pub const CADENCE_HF_URL: &str =
    "https://huggingface.co/mehmetcanwt/sonata-cadence/resolve/main/v2/sonata_cadence_v2_fp16.onnx";

pub const VERSE_MODEL_FILENAME: &str = "sonata_verse_v1_q8_matmul.onnx";
pub const VERSE_MODEL_SHA256: &str =
    "34fce6a0654c4e869ffc243803b3d46bfd6cd4aa332aa6b2f82bc2cdc6a6c981";
pub const VERSE_MODEL_SIZE_BYTES: u64 = 13_255_717;
pub const VERSE_RELEASE_TAG: &str = "sonata-verse-v1";
pub const VERSE_HF_URL: &str =
    "https://huggingface.co/mehmetcanwt/sonata-verse/resolve/main/v1/sonata_verse_v1_q8_matmul.onnx";

pub const MOTIF_MOOD_LABELS: [&str; 4] = ["energy", "valence", "chill", "acousticness"];

pub const MOTIF_GENRE_LABELS: [&str; 20] = [
    "rock",
    "metal",
    "punk",
    "indie_alt",
    "pop",
    "kpop_jpop",
    "hiphop_rap",
    "trap_phonk",
    "lofi_chill",
    "electronic_edm",
    "ambient",
    "jazz",
    "blues",
    "soul_rnb",
    "classical",
    "acoustic_folk",
    "country",
    "latin",
    "world_eastern",
    "soundtrack",
];

pub const CAMELOT_LABELS: [&str; 24] = [
    "1A", "2A", "3A", "4A", "5A", "6A", "7A", "8A", "9A", "10A", "11A", "12A", "1B", "2B", "3B",
    "4B", "5B", "6B", "7B", "8B", "9B", "10B", "11B", "12B",
];

/// 29-token Romanized CTC vocabulary used by Sonata Verse v1 (`blank_id = 0`).
pub const VERSE_VOCAB: [&str; 29] = [
    "-", "a", "i", "e", "n", "o", "u", "t", "s", "r", "m", "k", "l", "d", "g", "h", "y", "b", "p",
    "w", "c", "v", "j", "z", "f", "'", "q", "x", "*",
];
pub const VERSE_BLANK_ID: usize = 0;
pub const VERSE_OUTPUT_FPS: f64 = 50.0;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum SonataModelKind {
    Motif,
    Cadence,
    Verse,
}

impl SonataModelKind {
    pub const ALL: [Self; 3] = [Self::Motif, Self::Cadence, Self::Verse];

    pub const fn as_key(self) -> &'static str {
        match self {
            Self::Motif => "motif",
            Self::Cadence => "cadence",
            Self::Verse => "verse",
        }
    }

    pub const fn spec(self) -> SonataModelSpec {
        match self {
            Self::Motif => SonataModelSpec {
                kind: Self::Motif,
                display_name: "Sonata Motif v2 (FP16)",
                filename: MOTIF_MODEL_FILENAME,
                release_tag: MOTIF_RELEASE_TAG,
                model_version: MOTIF_MODEL_VERSION,
                sha256: MOTIF_MODEL_SHA256,
                size_bytes: MOTIF_MODEL_SIZE_BYTES,
                hf_url: MOTIF_HF_URL,
                input_name: "mel",
                input_bins: 128,
            },
            Self::Cadence => SonataModelSpec {
                kind: Self::Cadence,
                display_name: "Sonata Cadence v2 (FP16)",
                filename: CADENCE_MODEL_FILENAME,
                release_tag: CADENCE_RELEASE_TAG,
                model_version: CADENCE_MODEL_VERSION,
                sha256: CADENCE_MODEL_SHA256,
                size_bytes: CADENCE_MODEL_SIZE_BYTES,
                hf_url: CADENCE_HF_URL,
                input_name: "mel",
                input_bins: 128,
            },
            Self::Verse => SonataModelSpec {
                kind: Self::Verse,
                display_name: "Sonata Verse v1 (Q8 MatMul)",
                filename: VERSE_MODEL_FILENAME,
                release_tag: VERSE_RELEASE_TAG,
                model_version: VERSE_MODEL_VERSION,
                sha256: VERSE_MODEL_SHA256,
                size_bytes: VERSE_MODEL_SIZE_BYTES,
                hf_url: VERSE_HF_URL,
                input_name: "mel_16k",
                input_bins: 80,
            },
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub struct SonataModelSpec {
    pub kind: SonataModelKind,
    pub display_name: &'static str,
    pub filename: &'static str,
    pub release_tag: &'static str,
    pub model_version: u32,
    pub sha256: &'static str,
    pub size_bytes: u64,
    pub hf_url: &'static str,
    pub input_name: &'static str,
    pub input_bins: usize,
}

pub const SONATA_MODEL_SPECS: [SonataModelSpec; 3] = [
    SonataModelKind::Motif.spec(),
    SonataModelKind::Cadence.spec(),
    SonataModelKind::Verse.spec(),
];

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct MotifAnalysis {
    pub model_version: u32,
    pub embedding: Vec<f32>,
    pub mood_scores: [f32; 4],
    pub genre_scores: Vec<f32>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct CadenceOutput {
    pub model_version: u32,
    pub vocal_activity: Vec<f32>,
    pub section_energy: Vec<f32>,
    pub camelot_probs: [f32; 24],
    #[serde(default)]
    pub beat_logits: Vec<f32>,
    #[serde(default)]
    pub downbeat_logits: Vec<f32>,
    #[serde(default)]
    pub tempo_probs: Vec<f32>,
    #[serde(default)]
    pub loudness_lufs: Vec<f32>,
}

impl CadenceOutput {
    pub fn top_camelot_index(&self) -> usize {
        self.camelot_probs
            .iter()
            .enumerate()
            .max_by(|a, b| a.1.total_cmp(b.1))
            .map_or(0, |(idx, _)| idx)
    }

    pub fn top_camelot_key(&self) -> &'static str {
        CAMELOT_LABELS[self.top_camelot_index()]
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SonataModelEntryStatus {
    pub kind: SonataModelKind,
    pub filename: String,
    pub path: PathBuf,
    pub verified: bool,
    pub size_bytes: u64,
    pub error: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SonataModelsStatus {
    pub models_dir: PathBuf,
    pub all_verified: bool,
    pub total_bytes: u64,
    pub models: Vec<SonataModelEntryStatus>,
}

impl SonataModelsStatus {
    /// Returns the status entry for `kind`, if present.
    pub fn entry(&self, kind: SonataModelKind) -> Option<&SonataModelEntryStatus> {
        self.models.iter().find(|entry| entry.kind == kind)
    }

    /// Returns `true` when `kind` is verified and its file exists on disk.
    pub fn is_verified(&self, kind: SonataModelKind) -> bool {
        self.entry(kind)
            .is_some_and(|entry| entry.verified && entry.path.is_file())
    }

    /// Returns the verified path for `kind`, if verified and present on disk.
    pub fn verified_path(&self, kind: SonataModelKind) -> Option<&Path> {
        self.entry(kind)
            .filter(|entry| entry.verified && entry.path.is_file())
            .map(|entry| entry.path.as_path())
    }
}

/// Inspects `models_dir` and verifies size + SHA-256 for Motif v2, Cadence v1, and Verse v1.
pub fn inspect_sonata_models_status(models_dir: &Path, verify_hashes: bool) -> SonataModelsStatus {
    let mut models = Vec::with_capacity(SONATA_MODEL_SPECS.len());
    let mut total_bytes = 0u64;
    let mut all_verified = true;

    for spec in SONATA_MODEL_SPECS {
        let path = models_dir.join(spec.filename);
        let (verified, size_bytes, error) = match fs::symlink_metadata(&path) {
            Ok(meta) if meta.file_type().is_file() && !meta.file_type().is_symlink() => {
                let len = meta.len();
                total_bytes = total_bytes.saturating_add(len);
                if len != spec.size_bytes {
                    (
                        false,
                        len,
                        Some(format!(
                            "size mismatch: expected {} bytes, got {len}",
                            spec.size_bytes
                        )),
                    )
                } else if verify_hashes {
                    match verify_file_sha256(&path, spec.sha256) {
                        Ok(_) => (true, len, None),
                        Err(err) => (false, len, Some(err.to_string())),
                    }
                } else {
                    (true, len, None)
                }
            }
            Ok(_) => (
                false,
                0,
                Some("model path is not a regular file".to_owned()),
            ),
            Err(_) => (false, 0, Some("model file not installed".to_owned())),
        };
        if !verified {
            all_verified = false;
        }
        models.push(SonataModelEntryStatus {
            kind: spec.kind,
            filename: spec.filename.to_owned(),
            path,
            verified,
            size_bytes,
            error,
        });
    }

    SonataModelsStatus {
        models_dir: models_dir.to_path_buf(),
        all_verified,
        total_bytes,
        models,
    }
}

/// Verifies `bytes` against the fixed size and SHA-256 of `kind` and atomically writes them
/// into `models_dir` with `0o600` permissions. Returns immediately if already verified on disk.
pub fn verify_or_install_sonata_model_bytes(
    models_dir: &Path,
    kind: SonataModelKind,
    bytes: &[u8],
) -> Result<PathBuf, CoreError> {
    let spec = kind.spec();
    ensure_private_dir(models_dir).map_err(|err| {
        CoreError::io(format!(
            "failed ensuring models directory {}: {err}",
            models_dir.display()
        ))
    })?;
    let dest = models_dir.join(spec.filename);
    if let Ok(meta) = fs::symlink_metadata(&dest) {
        if meta.file_type().is_file()
            && !meta.file_type().is_symlink()
            && meta.len() == spec.size_bytes
            && verify_file_sha256(&dest, spec.sha256).is_ok()
        {
            return Ok(dest);
        }
    }

    if bytes.len() as u64 != spec.size_bytes {
        return Err(CoreError::invalid_response(
            "sonata-models",
            format!(
                "{} size mismatch: expected {} bytes, got {}",
                spec.filename,
                spec.size_bytes,
                bytes.len()
            ),
        ));
    }
    let mut hasher = Sha256::new();
    hasher.update(bytes);
    let actual_hex: String = hasher
        .finalize()
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect();
    if actual_hex != spec.sha256 {
        return Err(CoreError::invalid_response(
            "sonata-models",
            format!(
                "{} SHA-256 mismatch: expected {}, got {actual_hex}",
                spec.filename, spec.sha256
            ),
        ));
    }

    let tmp_path = models_dir.join(format!("{}.part-{}", spec.filename, std::process::id()));
    let write_res = (|| -> Result<(), CoreError> {
        let mut file = create_private_file(&tmp_path).map_err(|err| {
            CoreError::io(format!(
                "failed creating temp model file {}: {err}",
                tmp_path.display()
            ))
        })?;
        file.write_all(bytes).map_err(|err| {
            CoreError::io(format!(
                "failed writing temp model file {}: {err}",
                tmp_path.display()
            ))
        })?;
        file.sync_all().map_err(|err| {
            CoreError::io(format!(
                "failed syncing temp model file {}: {err}",
                tmp_path.display()
            ))
        })?;
        drop(file);
        fs::rename(&tmp_path, &dest).map_err(|err| {
            CoreError::io(format!(
                "failed committing model file {} -> {}: {err}",
                tmp_path.display(),
                dest.display()
            ))
        })?;
        Ok(())
    })();
    if write_res.is_err() {
        let _ = fs::remove_file(&tmp_path);
        write_res?;
    }
    Ok(dest)
}

/// Cleans legacy two-model Automix files in `target_dir`, copies any missing or unverified
/// Sonata models from `source_dir` with full SHA-256 verification, and returns updated status.
pub fn ensure_sonata_models_from_dir(
    source_dir: &Path,
    target_dir: &Path,
) -> Result<SonataModelsStatus, CoreError> {
    let _ = cleanup_legacy_models(target_dir);
    ensure_private_dir(target_dir).map_err(|err| {
        CoreError::io(format!(
            "failed ensuring target models directory {}: {err}",
            target_dir.display()
        ))
    })?;
    for spec in SONATA_MODEL_SPECS {
        let dest = target_dir.join(spec.filename);
        let already_ok = fs::symlink_metadata(&dest).is_ok_and(|meta| {
            meta.file_type().is_file()
                && !meta.file_type().is_symlink()
                && meta.len() == spec.size_bytes
                && verify_file_sha256(&dest, spec.sha256).is_ok()
        });
        if already_ok {
            continue;
        }
        let src = source_dir.join(spec.filename);
        if let Ok(meta) = fs::symlink_metadata(&src) {
            if meta.file_type().is_file() && !meta.file_type().is_symlink() {
                if let Ok(bytes) = fs::read(&src) {
                    // Best-effort per model: a corrupt source file for one model must not
                    // prevent syncing the other valid Sonata models.
                    let _ = verify_or_install_sonata_model_bytes(target_dir, spec.kind, &bytes);
                }
            }
        }
    }
    Ok(inspect_sonata_models_status(target_dir, true))
}

/// Removes legacy model files and old manifests from `models_dir`.
pub fn cleanup_legacy_models(models_dir: &Path) -> Result<Vec<String>, CoreError> {
    const LEGACY_CLEANUP_FILENAMES: &[&str] = &[
        "beat_this_final0_q8.onnx",
        "vocals_umxhq_int8.onnx",
        "automix-models-manifest.json",
        "sonata_mix_v1_fp16.onnx",
        "sonata_mix_v1_fp32.onnx",
        "sonata_mix_v1_q8.onnx",
        "sonata_mix_v2_fp16.onnx",
        "sonata_mix_v2_fp32.onnx",
        "sonata_mix_v2_q8.onnx",
        "sonata_mix_v2_q8_matmul.onnx",
        "sonata_motif_v1_fp16.onnx",
        "sonata_motif_v1_fp32.onnx",
        "sonata_motif_v1_q8.onnx",
        "sonata_cadence_v1_fp16.onnx",
        "sonata_cadence_v1_fp32.onnx",
        "sonata_cadence_v1_q8.onnx",
    ];
    if !models_dir.exists() {
        return Ok(Vec::new());
    }
    let mut removed = Vec::new();
    for name in LEGACY_CLEANUP_FILENAMES {
        let path = models_dir.join(name);
        if path.is_file() {
            fs::remove_file(&path).map_err(|err| {
                CoreError::io(format!(
                    "failed removing legacy model {}: {err}",
                    path.display()
                ))
            })?;
            removed.push((*name).to_owned());
        }
    }
    Ok(removed)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicU64, Ordering};

    static SEQ: AtomicU64 = AtomicU64::new(0);

    fn temp_dir(label: &str) -> PathBuf {
        let id = SEQ.fetch_add(1, Ordering::Relaxed);
        let dir = std::env::temp_dir().join(format!(
            "sonata_models_{label}_{}_{}",
            std::process::id(),
            id
        ));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn catalog_contains_three_unique_published_sonata_models() {
        assert_eq!(SONATA_MODEL_SPECS.len(), 3);
        assert_eq!(MOTIF_MODEL_FILENAME, "sonata_motif_v2_fp16.onnx");
        assert_eq!(CADENCE_MODEL_FILENAME, "sonata_cadence_v2_fp16.onnx");
        assert_eq!(VERSE_MODEL_FILENAME, "sonata_verse_v1_q8_matmul.onnx");
        assert_eq!(VERSE_VOCAB.len(), 29);
        assert_eq!(VERSE_VOCAB[VERSE_BLANK_ID], "-");
        assert_eq!(CAMELOT_LABELS.len(), 24);
        assert_eq!(MOTIF_GENRE_LABELS.len(), 20);
    }

    #[test]
    fn cleanup_legacy_models_removes_only_old_files() {
        let dir = temp_dir("cleanup");
        fs::write(dir.join("beat_this_final0_q8.onnx"), b"old-beat").unwrap();
        fs::write(dir.join("vocals_umxhq_int8.onnx"), b"old-umx").unwrap();
        fs::write(dir.join("automix-models-manifest.json"), b"{}").unwrap();
        fs::write(dir.join("sonata_mix_v2_fp16.onnx"), b"old-mix").unwrap();
        fs::write(dir.join("sonata_motif_v1_fp16.onnx"), b"old-motif").unwrap();
        fs::write(dir.join(MOTIF_MODEL_FILENAME), b"keep-motif").unwrap();

        let removed = cleanup_legacy_models(&dir).unwrap();
        assert_eq!(removed.len(), 5);
        assert!(!dir.join("beat_this_final0_q8.onnx").exists());
        assert!(!dir.join("vocals_umxhq_int8.onnx").exists());
        assert!(!dir.join("automix-models-manifest.json").exists());
        assert!(!dir.join("sonata_mix_v2_fp16.onnx").exists());
        assert!(!dir.join("sonata_motif_v1_fp16.onnx").exists());
        assert!(dir.join(MOTIF_MODEL_FILENAME).is_file());

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn cadence_top_camelot_key_returns_highest_probability_label() {
        let mut probs = [0.0_f32; 24];
        probs[19] = 0.91;
        let out = CadenceOutput {
            model_version: 2,
            vocal_activity: vec![],
            section_energy: vec![],
            camelot_probs: probs,
            beat_logits: vec![],
            downbeat_logits: vec![],
            tempo_probs: vec![],
            loudness_lufs: vec![],
        };
        assert_eq!(out.top_camelot_key(), "8B");
    }

    #[test]
    fn verify_or_install_rejects_bad_size_or_hash_without_leaving_partial_files() {
        let dir = temp_dir("install_reject");
        let err = verify_or_install_sonata_model_bytes(&dir, SonataModelKind::Cadence, b"bad")
            .expect_err("must reject wrong size");
        assert!(err.to_string().contains("size mismatch"));
        assert_eq!(fs::read_dir(&dir).unwrap().count(), 0);

        let wrong_bytes = vec![0u8; CADENCE_MODEL_SIZE_BYTES as usize];
        let err_hash =
            verify_or_install_sonata_model_bytes(&dir, SonataModelKind::Cadence, &wrong_bytes)
                .expect_err("must reject bad sha256");
        assert!(err_hash.to_string().contains("SHA-256 mismatch"));
        assert_eq!(fs::read_dir(&dir).unwrap().count(), 0);

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn ensure_sonata_models_from_dir_cleans_legacy_and_handles_missing_source() {
        let src = temp_dir("ensure_src");
        let dst = temp_dir("ensure_dst");
        fs::write(dst.join("beat_this_final0_q8.onnx"), b"old").unwrap();
        let status = ensure_sonata_models_from_dir(&src, &dst).unwrap();
        assert!(!status.all_verified);
        assert!(!dst.join("beat_this_final0_q8.onnx").exists());
        assert!(!status.is_verified(SonataModelKind::Motif));
        assert_eq!(status.verified_path(SonataModelKind::Cadence), None);
        assert!(status.entry(SonataModelKind::Verse).is_some());
        let _ = fs::remove_dir_all(&src);
        let _ = fs::remove_dir_all(&dst);
    }

    #[test]
    fn ensure_sonata_models_from_dir_tolerates_corrupt_source_model() {
        let src = temp_dir("ensure_corrupt_src");
        let dst = temp_dir("ensure_corrupt_dst");
        fs::write(src.join(MOTIF_MODEL_FILENAME), b"corrupt").unwrap();
        let status = ensure_sonata_models_from_dir(&src, &dst).unwrap();
        assert!(!status.all_verified);
        assert!(!status.is_verified(SonataModelKind::Motif));
        let _ = fs::remove_dir_all(&src);
        let _ = fs::remove_dir_all(&dst);
    }
}
