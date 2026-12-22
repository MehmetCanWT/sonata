//! Open-license Hugging Face ONNX model catalog (`CLAP Audio`, `Beat This!`, `Silero VAD`).
//!
//! Replaces the legacy custom-trained Motif/Cadence/Verse catalog with three MIT/Apache-2.0
//! models fetched directly from Hugging Face, tracked via `hf-models-state.json` for automatic
//! latest-revision updates, plus pure-Rust FP16 CLAP anchor scoring and legacy file cleanup.

use crate::auth::cookies::{create_private_file, ensure_private_dir};
use crate::automix::models::verify_file_sha256;
use crate::error::CoreError;
use serde::{Deserialize, Serialize};
use sha2::{Digest as _, Sha256};
use std::collections::BTreeMap;
use std::fs;
use std::io::Write as _;
use std::path::{Path, PathBuf};

pub const HF_MODELS_STATE_FILENAME: &str = "hf-models-state.json";
pub const HF_MODELS_STATE_SCHEMA_VERSION: u32 = 1;
pub const HF_UPDATE_CHECK_INTERVAL_SECS: i64 = 24 * 60 * 60;

pub const CLAP_EMBEDDING_DIM: usize = 512;
pub const CLAP_ANCHOR_FILENAME: &str = "clap_anchors_fp16.bin";
pub const CLAP_ANCHOR_LABELS_FILENAME: &str = "clap_anchors.json";

pub const CLAP_AUDIO_MODEL_VERSION: u32 = 101;
pub const CLAP_AUDIO_HF_REPO: &str = "Xenova/clap-htsat-unfused";
pub const CLAP_AUDIO_HF_FILE_PATH: &str = "onnx/audio_model_quantized.onnx";
pub const CLAP_AUDIO_MODEL_FILENAME: &str = "clap_htsat_unfused_audio_q8.onnx";
pub const CLAP_AUDIO_DEFAULT_REVISION: &str = "c28f2883575e590e04d3146ff0713c2448d691ba";
pub const CLAP_AUDIO_DEFAULT_SIZE_BYTES: u64 = 34_301_667;
pub const CLAP_AUDIO_DEFAULT_SHA256: &str =
    "3fcff2c8824e7bcb83a983f2a49edab3b60cbcf4872ac70efee517355173bd1f";
pub const CLAP_AUDIO_MAX_SIZE_BYTES: u64 = 80_000_000;
pub const CLAP_AUDIO_HF_URL: &str =
    "https://huggingface.co/Xenova/clap-htsat-unfused/resolve/c28f2883575e590e04d3146ff0713c2448d691ba/onnx/audio_model_quantized.onnx";

pub const BEAT_THIS_MODEL_VERSION: u32 = 201;
pub const BEAT_THIS_HF_REPO: &str = "jenila-ai/beat-this-small0-onnx";
pub const BEAT_THIS_HF_FILE_PATH: &str = "beat_this_small0.onnx";
pub const BEAT_THIS_MODEL_FILENAME: &str = "beat_this_small0.onnx";
pub const BEAT_THIS_DEFAULT_REVISION: &str = "a1e1e4a99a55e167f4a7dc2df254ae404c2729ec";
pub const BEAT_THIS_DEFAULT_SIZE_BYTES: u64 = 10_401_066;
pub const BEAT_THIS_DEFAULT_SHA256: &str =
    "1dbbac9e2410debf083d4002f2c2b12b61a42b3cde9b0f6fb27cc9e1b61e7517";
pub const BEAT_THIS_MAX_SIZE_BYTES: u64 = 50_000_000;
pub const BEAT_THIS_HF_URL: &str =
    "https://huggingface.co/jenila-ai/beat-this-small0-onnx/resolve/a1e1e4a99a55e167f4a7dc2df254ae404c2729ec/beat_this_small0.onnx";

pub const SILERO_VAD_MODEL_VERSION: u32 = 301;
pub const SILERO_VAD_HF_REPO: &str = "onnx-community/silero-vad";
pub const SILERO_VAD_HF_FILE_PATH: &str = "onnx/model_int8.onnx";
pub const SILERO_VAD_MODEL_FILENAME: &str = "silero_vad_int8.onnx";
pub const SILERO_VAD_DEFAULT_REVISION: &str = "e71cae966052b992a7eca6b17738916ce0eca4ec";
pub const SILERO_VAD_DEFAULT_SIZE_BYTES: u64 = 639_383;
pub const SILERO_VAD_DEFAULT_SHA256: &str =
    "90b026c95f054d59d7bf79387b0ed93c8950f35a4d8b741cd78d4bb23a7d2776";
pub const SILERO_VAD_MAX_SIZE_BYTES: u64 = 10_000_000;
pub const SILERO_VAD_HF_URL: &str =
    "https://huggingface.co/onnx-community/silero-vad/resolve/e71cae966052b992a7eca6b17738916ce0eca4ec/onnx/model_int8.onnx";

pub const CAMELOT_LABELS: [&str; 24] = [
    "1A", "2A", "3A", "4A", "5A", "6A", "7A", "8A", "9A", "10A", "11A", "12A", "1B", "2B", "3B",
    "4B", "5B", "6B", "7B", "8B", "9B", "10B", "11B", "12B",
];

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum SonataModelKind {
    ClapAudio,
    BeatThis,
    SileroVad,
}

impl SonataModelKind {
    pub const ALL: [Self; 3] = [Self::ClapAudio, Self::BeatThis, Self::SileroVad];

    pub const fn as_key(self) -> &'static str {
        match self {
            Self::ClapAudio => "clap_audio",
            Self::BeatThis => "beat_this",
            Self::SileroVad => "silero_vad",
        }
    }

    pub fn parse_key(key: &str) -> Option<Self> {
        match key.trim() {
            "clap_audio" => Some(Self::ClapAudio),
            "beat_this" => Some(Self::BeatThis),
            "silero_vad" => Some(Self::SileroVad),
            _ => None,
        }
    }

    pub const fn spec(self) -> SonataModelSpec {
        match self {
            Self::ClapAudio => SonataModelSpec {
                kind: Self::ClapAudio,
                display_name: "CLAP HTSAT Unfused Audio (INT8)",
                license: "Apache-2.0",
                hf_repo: CLAP_AUDIO_HF_REPO,
                hf_file_path: CLAP_AUDIO_HF_FILE_PATH,
                default_revision: CLAP_AUDIO_DEFAULT_REVISION,
                filename: CLAP_AUDIO_MODEL_FILENAME,
                model_version: CLAP_AUDIO_MODEL_VERSION,
                default_sha256: CLAP_AUDIO_DEFAULT_SHA256,
                default_size_bytes: CLAP_AUDIO_DEFAULT_SIZE_BYTES,
                max_size_bytes: CLAP_AUDIO_MAX_SIZE_BYTES,
                hf_url: CLAP_AUDIO_HF_URL,
            },
            Self::BeatThis => SonataModelSpec {
                kind: Self::BeatThis,
                display_name: "Beat This! small0",
                license: "MIT",
                hf_repo: BEAT_THIS_HF_REPO,
                hf_file_path: BEAT_THIS_HF_FILE_PATH,
                default_revision: BEAT_THIS_DEFAULT_REVISION,
                filename: BEAT_THIS_MODEL_FILENAME,
                model_version: BEAT_THIS_MODEL_VERSION,
                default_sha256: BEAT_THIS_DEFAULT_SHA256,
                default_size_bytes: BEAT_THIS_DEFAULT_SIZE_BYTES,
                max_size_bytes: BEAT_THIS_MAX_SIZE_BYTES,
                hf_url: BEAT_THIS_HF_URL,
            },
            Self::SileroVad => SonataModelSpec {
                kind: Self::SileroVad,
                display_name: "Silero VAD (INT8)",
                license: "MIT",
                hf_repo: SILERO_VAD_HF_REPO,
                hf_file_path: SILERO_VAD_HF_FILE_PATH,
                default_revision: SILERO_VAD_DEFAULT_REVISION,
                filename: SILERO_VAD_MODEL_FILENAME,
                model_version: SILERO_VAD_MODEL_VERSION,
                default_sha256: SILERO_VAD_DEFAULT_SHA256,
                default_size_bytes: SILERO_VAD_DEFAULT_SIZE_BYTES,
                max_size_bytes: SILERO_VAD_MAX_SIZE_BYTES,
                hf_url: SILERO_VAD_HF_URL,
            },
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub struct SonataModelSpec {
    pub kind: SonataModelKind,
    pub display_name: &'static str,
    pub license: &'static str,
    pub hf_repo: &'static str,
    pub hf_file_path: &'static str,
    pub default_revision: &'static str,
    pub filename: &'static str,
    pub model_version: u32,
    pub default_sha256: &'static str,
    pub default_size_bytes: u64,
    pub max_size_bytes: u64,
    pub hf_url: &'static str,
}

impl SonataModelSpec {
    /// Returns the Hugging Face model metadata API URL (`https://huggingface.co/api/models/<repo>`).
    pub fn hf_api_model_url(&self) -> String {
        format!("https://huggingface.co/api/models/{}", self.hf_repo)
    }

    /// Returns the Hugging Face tree API URL containing `hf_file_path`.
    pub fn hf_api_tree_url(&self) -> String {
        match self.hf_file_path.rsplit_once('/') {
            Some((parent, _)) if !parent.is_empty() => format!(
                "https://huggingface.co/api/models/{}/tree/main/{parent}",
                self.hf_repo
            ),
            _ => format!(
                "https://huggingface.co/api/models/{}/tree/main",
                self.hf_repo
            ),
        }
    }

    /// Returns the immutable Hugging Face resolve URL for a specific commit SHA.
    pub fn hf_resolve_url(&self, revision: &str) -> String {
        format!(
            "https://huggingface.co/{}/resolve/{revision}/{}",
            self.hf_repo, self.hf_file_path
        )
    }
}

pub const SONATA_MODEL_SPECS: [SonataModelSpec; 3] = [
    SonataModelKind::ClapAudio.spec(),
    SonataModelKind::BeatThis.spec(),
    SonataModelKind::SileroVad.spec(),
];

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct ClapAnalysis {
    pub model_version: u32,
    pub embedding: Vec<f32>,
    #[serde(default)]
    pub top_anchors: Vec<(String, f32)>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct BeatThisOutput {
    pub model_version: u32,
    pub beat_logits: Vec<f32>,
    pub downbeat_logits: Vec<f32>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct SileroVadOutput {
    pub model_version: u32,
    pub vocal_activity: Vec<f32>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct HfInstalledModelState {
    pub repo_id: String,
    pub file_path: String,
    pub filename: String,
    pub revision_sha: String,
    pub sha256: String,
    pub size_bytes: u64,
    pub installed_at_unix: i64,
    pub last_checked_unix: i64,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct HfModelsState {
    pub schema_version: u32,
    #[serde(default)]
    pub models: BTreeMap<String, HfInstalledModelState>,
}

impl Default for HfModelsState {
    fn default() -> Self {
        Self {
            schema_version: HF_MODELS_STATE_SCHEMA_VERSION,
            models: BTreeMap::new(),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct HfRemoteFileInfo {
    pub repo_id: String,
    pub file_path: String,
    pub revision_sha: String,
    pub sha256: String,
    pub size_bytes: u64,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum HfUpdateStatus {
    UpToDate,
    Updated,
    Installed,
    SkippedCooldown,
    Failed,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct HfUpdateCheckResult {
    pub kind: SonataModelKind,
    pub status: HfUpdateStatus,
    pub installed_revision: Option<String>,
    pub remote_revision: Option<String>,
    pub size_bytes: u64,
    pub message: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SonataModelEntryStatus {
    pub kind: SonataModelKind,
    pub filename: String,
    pub path: PathBuf,
    pub verified: bool,
    pub size_bytes: u64,
    #[serde(default)]
    pub revision_sha: Option<String>,
    #[serde(default)]
    pub sha256: Option<String>,
    #[serde(default)]
    pub last_checked_unix: Option<i64>,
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

/// Converts an IEEE-754 `f32` value into binary16 (`u16`) bits using round-to-nearest-even.
pub fn f32_to_f16_bits(value: f32) -> u16 {
    let bits = value.to_bits();
    let sign = ((bits >> 16) & 0x8000) as u16;
    let exp = ((bits >> 23) & 0xff) as i32;
    let mantissa = bits & 0x007f_ffff;

    if exp == 0xff {
        // Infinity or NaN.
        if mantissa == 0 {
            return sign | 0x7c00;
        }
        let payload = ((mantissa >> 13) as u16).max(1);
        return sign | 0x7c00 | payload;
    }

    let unbiased = exp - 127;
    if unbiased > 15 {
        return sign | 0x7c00;
    }
    if unbiased >= -14 {
        let h_exp = ((unbiased + 15) as u16) << 10;
        let round_bit = 0x1000;
        let half_mant = mantissa >> 13;
        let rem = mantissa & 0x1fff;
        let rounded = if rem > round_bit || (rem == round_bit && (half_mant & 1) == 1) {
            half_mant + 1
        } else {
            half_mant
        };
        if rounded == 0x0400 {
            let next_exp = (unbiased + 16) as u16;
            if next_exp >= 31 {
                return sign | 0x7c00;
            }
            return sign | (next_exp << 10);
        }
        return sign | h_exp | (rounded as u16);
    }
    if unbiased < -24 {
        return sign;
    }

    // Subnormal binary16.
    let shift = (-14 - unbiased) as u32;
    let full_mant = mantissa | 0x0080_0000;
    let total_shift = shift + 13;
    let half_mant = full_mant >> total_shift;
    let rem_mask = (1u32 << total_shift) - 1;
    let rem = full_mant & rem_mask;
    let round_bit = 1u32 << (total_shift - 1);
    let rounded = if rem > round_bit || (rem == round_bit && (half_mant & 1) == 1) {
        half_mant + 1
    } else {
        half_mant
    };
    sign | (rounded as u16)
}

/// Converts IEEE-754 binary16 (`u16`) bits into an `f32` value.
pub fn f16_bits_to_f32(bits: u16) -> f32 {
    let sign = ((bits & 0x8000) as u32) << 16;
    let exp = (bits >> 10) & 0x1f;
    let mantissa = (bits & 0x03ff) as u32;

    let out_bits = match exp {
        0 => {
            if mantissa == 0 {
                sign
            } else {
                let mut m = mantissa;
                let mut e: i32 = -14;
                while (m & 0x0400) == 0 {
                    m <<= 1;
                    e -= 1;
                }
                m &= 0x03ff;
                let f_exp = ((e + 127) as u32) << 23;
                sign | f_exp | (m << 13)
            }
        }
        31 => sign | 0x7f80_0000 | (mantissa << 13),
        _ => {
            let f_exp = ((exp as i32 - 15 + 127) as u32) << 23;
            sign | f_exp | (mantissa << 13)
        }
    };
    f32::from_bits(out_bits)
}

/// Precomputed bank of L2-normalized CLAP text anchor embeddings loaded from FP16 binary format.
#[derive(Debug, Clone)]
pub struct ClapAnchorBank {
    dim: usize,
    labels: Vec<String>,
    embeddings: Vec<f32>,
}

impl ClapAnchorBank {
    /// Parses `clap_anchors_fp16.bin` (`[u32 LE count][u32 LE dim][count*dim*u16 LE fp16]`)
    /// paired with `clap_anchors.json` (array of `count` label strings).
    pub fn load_from_bytes(bin_bytes: &[u8], labels_json: &str) -> Result<Self, CoreError> {
        if bin_bytes.len() < 8 {
            return Err(CoreError::invalid_response(
                "clap-anchors",
                "anchor binary truncated before header",
            ));
        }
        let count =
            u32::from_le_bytes([bin_bytes[0], bin_bytes[1], bin_bytes[2], bin_bytes[3]]) as usize;
        let dim =
            u32::from_le_bytes([bin_bytes[4], bin_bytes[5], bin_bytes[6], bin_bytes[7]]) as usize;
        if count == 0 || dim != CLAP_EMBEDDING_DIM {
            return Err(CoreError::invalid_response(
                "clap-anchors",
                format!("invalid anchor header: count={count}, dim={dim}"),
            ));
        }
        let total_elems = count
            .checked_mul(dim)
            .ok_or_else(|| CoreError::invalid_response("clap-anchors", "anchor size overflow"))?;
        let data_bytes = total_elems
            .checked_mul(2)
            .ok_or_else(|| CoreError::invalid_response("clap-anchors", "anchor size overflow"))?;
        let expected_len = 8usize
            .checked_add(data_bytes)
            .ok_or_else(|| CoreError::invalid_response("clap-anchors", "anchor size overflow"))?;
        if bin_bytes.len() != expected_len {
            return Err(CoreError::invalid_response(
                "clap-anchors",
                format!(
                    "anchor binary length mismatch: expected {expected_len}, got {}",
                    bin_bytes.len()
                ),
            ));
        }

        let labels: Vec<String> = serde_json::from_str(labels_json).map_err(|err| {
            CoreError::invalid_response(
                "clap-anchors",
                format!("failed parsing anchor labels JSON: {err}"),
            )
        })?;
        if labels.len() != count {
            return Err(CoreError::invalid_response(
                "clap-anchors",
                format!(
                    "anchor label count mismatch: header has {count}, JSON has {}",
                    labels.len()
                ),
            ));
        }

        let mut embeddings = Vec::with_capacity(total_elems);
        for row_idx in 0..count {
            let base = 8 + row_idx * dim * 2;
            let mut row = Vec::with_capacity(dim);
            let mut norm_sq = 0.0f64;
            for j in 0..dim {
                let off = base + j * 2;
                let bits = u16::from_le_bytes([bin_bytes[off], bin_bytes[off + 1]]);
                let v = f16_bits_to_f32(bits);
                if v.is_finite() {
                    norm_sq += f64::from(v) * f64::from(v);
                    row.push(v);
                } else {
                    row.push(0.0);
                }
            }
            let norm = norm_sq.sqrt();
            if norm > 1e-12 {
                let inv = (1.0 / norm) as f32;
                for v in &mut row {
                    *v *= inv;
                }
            }
            embeddings.extend(row);
        }

        Ok(Self {
            dim,
            labels,
            embeddings,
        })
    }

    pub fn len(&self) -> usize {
        self.labels.len()
    }

    pub fn is_empty(&self) -> bool {
        self.labels.is_empty()
    }

    pub fn dim(&self) -> usize {
        self.dim
    }

    pub fn labels(&self) -> &[String] {
        &self.labels
    }

    /// Returns the `top_k` anchor labels sorted by descending cosine similarity to `embedding`.
    pub fn score(&self, embedding: &[f32], top_k: usize) -> Vec<(String, f32)> {
        if top_k == 0 || embedding.len() != self.dim || self.labels.is_empty() {
            return Vec::new();
        }
        let mut norm_sq = 0.0f64;
        for &v in embedding {
            if !v.is_finite() {
                return Vec::new();
            }
            norm_sq += f64::from(v) * f64::from(v);
        }
        let norm = norm_sq.sqrt();
        if norm <= 1e-12 {
            return Vec::new();
        }
        let inv_norm = 1.0 / norm;

        let mut scored: Vec<(usize, f32)> = Vec::with_capacity(self.labels.len());
        for row_idx in 0..self.labels.len() {
            let row = &self.embeddings[row_idx * self.dim..(row_idx + 1) * self.dim];
            let mut dot = 0.0f64;
            for (&a, &b) in embedding.iter().zip(row.iter()) {
                dot += f64::from(a) * f64::from(b);
            }
            scored.push((row_idx, (dot * inv_norm) as f32));
        }

        scored.sort_by(|a, b| b.1.total_cmp(&a.1).then_with(|| a.0.cmp(&b.0)));
        scored.truncate(top_k.min(scored.len()));
        scored
            .into_iter()
            .map(|(idx, sim)| (self.labels[idx].clone(), sim))
            .collect()
    }
}

/// Validates a Hugging Face repository ID (`<owner>/<repo>`).
pub fn validate_hf_repo_id(repo_id: &str) -> Result<(), CoreError> {
    let Some((owner, name)) = repo_id.split_once('/') else {
        return Err(CoreError::invalid_response(
            "hf-models",
            format!("invalid Hugging Face repo ID: '{repo_id}'"),
        ));
    };
    if owner.is_empty() || name.is_empty() || name.contains('/') {
        return Err(CoreError::invalid_response(
            "hf-models",
            format!("invalid Hugging Face repo ID: '{repo_id}'"),
        ));
    }
    let valid_part = |part: &str| {
        part != "."
            && part != ".."
            && !part.contains("..")
            && part
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.'))
    };
    if !valid_part(owner) || !valid_part(name) {
        return Err(CoreError::invalid_response(
            "hf-models",
            format!("invalid Hugging Face repo ID characters: '{repo_id}'"),
        ));
    }
    Ok(())
}

/// Validates an immutable 40-character hexadecimal Hugging Face commit revision SHA.
pub fn validate_hf_revision(revision: &str) -> Result<(), CoreError> {
    if revision.len() != 40 || !revision.bytes().all(|b| b.is_ascii_hexdigit()) {
        return Err(CoreError::invalid_response(
            "hf-models",
            format!("invalid Hugging Face commit revision SHA: '{revision}'"),
        ));
    }
    Ok(())
}

fn is_valid_sha256_hex(hex: &str) -> bool {
    hex.len() == 64 && hex.bytes().all(|b| b.is_ascii_hexdigit())
}

fn sha256_hex_bytes(bytes: &[u8]) -> String {
    let mut hasher = Sha256::new();
    hasher.update(bytes);
    hasher
        .finalize()
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect()
}

/// Extracts and validates the immutable commit `sha` from a Hugging Face `/api/models/<repo>` payload.
pub fn parse_hf_model_revision(json_bytes: &[u8]) -> Result<String, CoreError> {
    let value: serde_json::Value = serde_json::from_slice(json_bytes).map_err(|err| {
        CoreError::invalid_response(
            "hf-models",
            format!("failed parsing HF model metadata JSON: {err}"),
        )
    })?;
    let sha = value
        .get("sha")
        .and_then(|v| v.as_str())
        .map(str::trim)
        .ok_or_else(|| {
            CoreError::invalid_response("hf-models", "HF model metadata missing 'sha' field")
        })?;
    validate_hf_revision(sha)?;
    Ok(sha.to_ascii_lowercase())
}

/// Extracts `(sha256_hex, size_bytes)` for `expected_file_path` from a Hugging Face tree API response.
pub fn parse_hf_tree_entry(
    json_bytes: &[u8],
    expected_file_path: &str,
) -> Result<(String, u64), CoreError> {
    let entries: Vec<serde_json::Value> = serde_json::from_slice(json_bytes).map_err(|err| {
        CoreError::invalid_response("hf-models", format!("failed parsing HF tree JSON: {err}"))
    })?;
    let entry = entries
        .iter()
        .find(|item| {
            item.get("path").and_then(|v| v.as_str()) == Some(expected_file_path)
                && item
                    .get("type")
                    .and_then(|v| v.as_str())
                    .is_none_or(|t| t == "file")
        })
        .ok_or_else(|| {
            CoreError::invalid_response(
                "hf-models",
                format!("file '{expected_file_path}' not found in HF tree response"),
            )
        })?;

    let lfs = entry.get("lfs").ok_or_else(|| {
        CoreError::invalid_response(
            "hf-models",
            format!("file '{expected_file_path}' missing LFS metadata in HF tree response"),
        )
    })?;
    let raw_oid = lfs
        .get("oid")
        .and_then(|v| v.as_str())
        .map(str::trim)
        .ok_or_else(|| {
            CoreError::invalid_response(
                "hf-models",
                format!("file '{expected_file_path}' missing LFS oid"),
            )
        })?;
    let oid = raw_oid.strip_prefix("sha256:").unwrap_or(raw_oid);
    if !is_valid_sha256_hex(oid) {
        return Err(CoreError::invalid_response(
            "hf-models",
            format!("invalid LFS SHA-256 oid for '{expected_file_path}'"),
        ));
    }
    let size_bytes = lfs
        .get("size")
        .and_then(|v| v.as_u64())
        .or_else(|| entry.get("size").and_then(|v| v.as_u64()))
        .unwrap_or(0);
    if size_bytes == 0 {
        return Err(CoreError::invalid_response(
            "hf-models",
            format!("file '{expected_file_path}' missing valid positive size"),
        ));
    }
    Ok((oid.to_ascii_lowercase(), size_bytes))
}

/// Loads `hf-models-state.json` from `models_dir`, returning an empty default if missing or corrupt.
pub fn load_hf_models_state(models_dir: &Path) -> HfModelsState {
    let path = models_dir.join(HF_MODELS_STATE_FILENAME);
    let Ok(meta) = fs::symlink_metadata(&path) else {
        return HfModelsState::default();
    };
    if !meta.file_type().is_file() || meta.file_type().is_symlink() || meta.len() > 256 * 1024 {
        return HfModelsState::default();
    }
    let Ok(bytes) = fs::read(&path) else {
        return HfModelsState::default();
    };
    serde_json::from_slice(&bytes).unwrap_or_default()
}

/// Atomically writes `state` to `models_dir/hf-models-state.json` with `0o600` permissions.
pub fn save_hf_models_state(models_dir: &Path, state: &HfModelsState) -> Result<(), CoreError> {
    ensure_private_dir(models_dir).map_err(|err| {
        CoreError::io(format!(
            "failed ensuring models directory {}: {err}",
            models_dir.display()
        ))
    })?;
    let payload = serde_json::to_vec_pretty(state).map_err(|err| {
        CoreError::internal(format!("failed serializing HF models state JSON: {err}"))
    })?;
    let dest = models_dir.join(HF_MODELS_STATE_FILENAME);
    let tmp = models_dir.join(format!(
        "{HF_MODELS_STATE_FILENAME}.part-{}",
        std::process::id()
    ));
    let write_res = (|| -> Result<(), CoreError> {
        let mut file = create_private_file(&tmp).map_err(|err| {
            CoreError::io(format!(
                "failed creating temp HF state file {}: {err}",
                tmp.display()
            ))
        })?;
        file.write_all(&payload).map_err(|err| {
            CoreError::io(format!(
                "failed writing temp HF state file {}: {err}",
                tmp.display()
            ))
        })?;
        file.sync_all().map_err(|err| {
            CoreError::io(format!(
                "failed syncing temp HF state file {}: {err}",
                tmp.display()
            ))
        })?;
        drop(file);
        fs::rename(&tmp, &dest).map_err(|err| {
            CoreError::io(format!(
                "failed committing HF state file {} -> {}: {err}",
                tmp.display(),
                dest.display()
            ))
        })?;
        Ok(())
    })();
    if write_res.is_err() {
        let _ = fs::remove_file(&tmp);
        write_res?;
    }
    Ok(())
}

/// Returns `true` when an update check should run for a model given `now_unix` and `interval_secs`.
pub fn needs_update_check(
    state: Option<&HfInstalledModelState>,
    now_unix: i64,
    interval_secs: i64,
) -> bool {
    let Some(installed) = state else {
        return true;
    };
    if interval_secs <= 0 || now_unix < installed.last_checked_unix {
        return true;
    }
    now_unix.saturating_sub(installed.last_checked_unix) >= interval_secs
}

/// Verifies `bytes` against `remote` and `spec.max_size_bytes`, atomically writes the model file
/// with `0o600` permissions, and updates `hf-models-state.json`.
pub fn install_hf_model_bytes(
    models_dir: &Path,
    kind: SonataModelKind,
    remote: &HfRemoteFileInfo,
    bytes: &[u8],
    now_unix: i64,
) -> Result<PathBuf, CoreError> {
    let spec = kind.spec();
    validate_hf_repo_id(&remote.repo_id)?;
    if remote.repo_id != spec.hf_repo || remote.file_path != spec.hf_file_path {
        return Err(CoreError::invalid_response(
            "hf-models",
            format!(
                "remote metadata does not match catalog spec for {}",
                spec.kind.as_key()
            ),
        ));
    }
    validate_hf_revision(&remote.revision_sha)?;
    let expected_sha = remote.sha256.trim().to_ascii_lowercase();
    if !is_valid_sha256_hex(&expected_sha) {
        return Err(CoreError::invalid_response(
            "hf-models",
            format!("invalid remote SHA-256 for {}", spec.filename),
        ));
    }

    let len = bytes.len() as u64;
    if len > spec.max_size_bytes {
        return Err(CoreError::invalid_response(
            "hf-models",
            format!(
                "{} exceeds max allowed size ({} > {} bytes)",
                spec.filename, len, spec.max_size_bytes
            ),
        ));
    }
    if remote.size_bytes > 0 && len != remote.size_bytes {
        return Err(CoreError::invalid_response(
            "hf-models",
            format!(
                "{} size mismatch: expected {} bytes, got {len}",
                spec.filename, remote.size_bytes
            ),
        ));
    }

    let actual_sha = sha256_hex_bytes(bytes);
    if actual_sha != expected_sha {
        return Err(CoreError::invalid_response(
            "hf-models",
            format!(
                "{} SHA-256 mismatch: expected {expected_sha}, got {actual_sha}",
                spec.filename
            ),
        ));
    }

    ensure_private_dir(models_dir).map_err(|err| {
        CoreError::io(format!(
            "failed ensuring models directory {}: {err}",
            models_dir.display()
        ))
    })?;
    let dest = models_dir.join(spec.filename);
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

    let mut state = load_hf_models_state(models_dir);
    state.schema_version = HF_MODELS_STATE_SCHEMA_VERSION;
    state.models.insert(
        spec.kind.as_key().to_owned(),
        HfInstalledModelState {
            repo_id: spec.hf_repo.to_owned(),
            file_path: spec.hf_file_path.to_owned(),
            filename: spec.filename.to_owned(),
            revision_sha: remote.revision_sha.to_ascii_lowercase(),
            sha256: expected_sha,
            size_bytes: len,
            installed_at_unix: now_unix,
            last_checked_unix: now_unix,
        },
    );
    save_hf_models_state(models_dir, &state)?;
    Ok(dest)
}

fn matching_sidecar_state<'a>(
    state: &'a HfModelsState,
    spec: &SonataModelSpec,
) -> Option<&'a HfInstalledModelState> {
    state.models.get(spec.kind.as_key()).filter(|entry| {
        entry.repo_id == spec.hf_repo
            && entry.file_path == spec.hf_file_path
            && entry.filename == spec.filename
            && is_valid_sha256_hex(&entry.sha256)
    })
}

/// Inspects `models_dir` and verifies size + SHA-256 for the 3 open-license HF models.
/// Uses `hf-models-state.json` when present to support auto-updated revisions, falling back
/// to pinned catalog defaults when no sidecar entry exists.
pub fn inspect_sonata_models_status(models_dir: &Path, verify_hashes: bool) -> SonataModelsStatus {
    let state = load_hf_models_state(models_dir);
    let mut models = Vec::with_capacity(SONATA_MODEL_SPECS.len());
    let mut total_bytes = 0u64;
    let mut all_verified = true;

    for spec in SONATA_MODEL_SPECS {
        let sidecar = matching_sidecar_state(&state, &spec);
        let expected_size = sidecar.map_or(spec.default_size_bytes, |s| s.size_bytes);
        let expected_sha = sidecar.map_or(spec.default_sha256, |s| s.sha256.as_str());
        let revision_sha = sidecar.map(|s| s.revision_sha.clone());
        let last_checked_unix = sidecar.map(|s| s.last_checked_unix);

        let path = models_dir.join(spec.filename);
        let (verified, size_bytes, error) = match fs::symlink_metadata(&path) {
            Ok(meta) if meta.file_type().is_file() && !meta.file_type().is_symlink() => {
                let len = meta.len();
                total_bytes = total_bytes.saturating_add(len);
                if len > spec.max_size_bytes {
                    (
                        false,
                        len,
                        Some(format!(
                            "size exceeds max allowed ({len} > {} bytes)",
                            spec.max_size_bytes
                        )),
                    )
                } else if expected_size > 0 && len != expected_size {
                    (
                        false,
                        len,
                        Some(format!(
                            "size mismatch: expected {expected_size} bytes, got {len}"
                        )),
                    )
                } else if verify_hashes {
                    match verify_file_sha256(&path, expected_sha) {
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
            revision_sha,
            sha256: Some(expected_sha.to_ascii_lowercase()),
            last_checked_unix,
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

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicU64, Ordering};

    static SEQ: AtomicU64 = AtomicU64::new(0);

    fn temp_dir(label: &str) -> PathBuf {
        let id = SEQ.fetch_add(1, Ordering::Relaxed);
        let dir = std::env::temp_dir().join(format!(
            "sonata_hf_models_{label}_{}_{}",
            std::process::id(),
            id
        ));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn catalog_contains_three_open_license_hf_models() {
        assert_eq!(SONATA_MODEL_SPECS.len(), 3);
        assert_eq!(SonataModelKind::ClapAudio.as_key(), "clap_audio");
        assert_eq!(SonataModelKind::BeatThis.as_key(), "beat_this");
        assert_eq!(SonataModelKind::SileroVad.as_key(), "silero_vad");
        assert_eq!(
            SonataModelKind::parse_key("clap_audio"),
            Some(SonataModelKind::ClapAudio)
        );
        assert_eq!(
            SonataModelKind::parse_key("beat_this"),
            Some(SonataModelKind::BeatThis)
        );
        assert_eq!(
            SonataModelKind::parse_key("silero_vad"),
            Some(SonataModelKind::SileroVad)
        );
        assert_eq!(SonataModelKind::parse_key("motif"), None);
        assert_eq!(CAMELOT_LABELS.len(), 24);

        let clap = SonataModelKind::ClapAudio.spec();
        assert_eq!(clap.license, "Apache-2.0");
        assert_eq!(
            clap.hf_api_model_url(),
            "https://huggingface.co/api/models/Xenova/clap-htsat-unfused"
        );
        assert_eq!(
            clap.hf_api_tree_url(),
            "https://huggingface.co/api/models/Xenova/clap-htsat-unfused/tree/main/onnx"
        );
        assert_eq!(clap.hf_resolve_url(clap.default_revision), clap.hf_url);

        let beat = SonataModelKind::BeatThis.spec();
        assert_eq!(beat.license, "MIT");
        assert_eq!(
            beat.hf_api_tree_url(),
            "https://huggingface.co/api/models/jenila-ai/beat-this-small0-onnx/tree/main"
        );
        assert_eq!(beat.hf_resolve_url(beat.default_revision), beat.hf_url);

        let vad = SonataModelKind::SileroVad.spec();
        assert_eq!(vad.license, "MIT");
        assert_eq!(vad.hf_resolve_url(vad.default_revision), vad.hf_url);
    }

    #[test]
    fn fp16_roundtrip_handles_normals_zero_subnormals_inf_and_nan() {
        for &val in &[0.0_f32, 1.0, -1.0, 0.5, 3.140625, -42.5, 65504.0, 1e-5] {
            let bits = f32_to_f16_bits(val);
            let back = f16_bits_to_f32(bits);
            assert!(
                (val - back).abs() <= val.abs() * 1e-3 + 1e-6,
                "val={val} bits={bits:#06x} back={back}"
            );
        }
        assert_eq!(
            f16_bits_to_f32(f32_to_f16_bits(f32::INFINITY)),
            f32::INFINITY
        );
        assert_eq!(
            f16_bits_to_f32(f32_to_f16_bits(f32::NEG_INFINITY)),
            f32::NEG_INFINITY
        );
        assert!(f16_bits_to_f32(f32_to_f16_bits(f32::NAN)).is_nan());
    }

    #[test]
    fn clap_anchor_bank_loads_and_ranks_top_k_by_cosine() {
        let count = 3usize;
        let dim = CLAP_EMBEDDING_DIM;
        let mut bin = Vec::with_capacity(8 + count * dim * 2);
        bin.extend_from_slice(&(count as u32).to_le_bytes());
        bin.extend_from_slice(&(dim as u32).to_le_bytes());
        for row in 0..count {
            for col in 0..dim {
                let v = if col == row { 1.0_f32 } else { 0.0_f32 };
                bin.extend_from_slice(&f32_to_f16_bits(v).to_le_bytes());
            }
        }
        let labels = r#"["happy","dark","chill"]"#;
        let bank = ClapAnchorBank::load_from_bytes(&bin, labels).unwrap();
        assert_eq!(bank.len(), 3);
        assert_eq!(bank.dim(), CLAP_EMBEDDING_DIM);

        let mut query = vec![0.0_f32; dim];
        query[1] = 0.9;
        query[2] = 0.2;
        let top = bank.score(&query, 2);
        assert_eq!(top.len(), 2);
        assert_eq!(top[0].0, "dark");
        assert_eq!(top[1].0, "chill");
        assert!(top[0].1 > top[1].1);

        assert!(bank.score(&[0.0; CLAP_EMBEDDING_DIM], 2).is_empty());
        assert!(ClapAnchorBank::load_from_bytes(&bin[..4], labels).is_err());
        assert!(ClapAnchorBank::load_from_bytes(&bin, r#"["only_one"]"#).is_err());
    }

    #[test]
    fn validation_and_hf_json_parsers_enforce_strict_contracts() {
        assert!(validate_hf_repo_id("Xenova/clap-htsat-unfused").is_ok());
        assert!(validate_hf_repo_id("../evil").is_err());
        assert!(validate_hf_repo_id("owner/a/b").is_err());
        assert!(validate_hf_repo_id("no-slash").is_err());

        let valid_rev = "c28f2883575e590e04d3146ff0713c2448d691ba";
        assert!(validate_hf_revision(valid_rev).is_ok());
        assert!(validate_hf_revision("main").is_err());
        assert!(validate_hf_revision("1234").is_err());

        let model_json = format!(r#"{{"id":"Xenova/clap-htsat-unfused","sha":"{valid_rev}"}}"#);
        assert_eq!(
            parse_hf_model_revision(model_json.as_bytes()).unwrap(),
            valid_rev
        );
        assert!(parse_hf_model_revision(br#"{"sha":"main"}"#).is_err());

        let valid_sha = "3fcff2c8824e7bcb83a983f2a49edab3b60cbcf4872ac70efee517355173bd1f";
        let tree_json = format!(
            r#"[
                {{"type":"file","path":"onnx/other.onnx","size":10}},
                {{"type":"file","path":"onnx/audio_model_quantized.onnx","size":34301667,"lfs":{{"oid":"{valid_sha}","size":34301667}}}}
            ]"#
        );
        let (oid, size) =
            parse_hf_tree_entry(tree_json.as_bytes(), "onnx/audio_model_quantized.onnx").unwrap();
        assert_eq!(oid, valid_sha);
        assert_eq!(size, 34_301_667);
        assert!(parse_hf_tree_entry(tree_json.as_bytes(), "onnx/other.onnx").is_err());
    }

    #[test]
    fn install_hf_model_bytes_updates_sidecar_and_status() {
        let dir = temp_dir("install_hf");
        let payload = b"synthetic-silero-vad-onnx-payload";
        let sha = sha256_hex_bytes(payload);
        let rev = "1111111111111111111111111111111111111111".to_owned();
        let remote = HfRemoteFileInfo {
            repo_id: SILERO_VAD_HF_REPO.to_owned(),
            file_path: SILERO_VAD_HF_FILE_PATH.to_owned(),
            revision_sha: rev.clone(),
            sha256: sha.clone(),
            size_bytes: payload.len() as u64,
        };

        let path =
            install_hf_model_bytes(&dir, SonataModelKind::SileroVad, &remote, payload, 1_000)
                .unwrap();
        assert_eq!(path, dir.join(SILERO_VAD_MODEL_FILENAME));

        let state = load_hf_models_state(&dir);
        let entry = state.models.get("silero_vad").unwrap();
        assert_eq!(entry.revision_sha, rev);
        assert_eq!(entry.sha256, sha);
        assert_eq!(entry.installed_at_unix, 1_000);
        assert_eq!(entry.last_checked_unix, 1_000);

        let status = inspect_sonata_models_status(&dir, true);
        assert!(status.is_verified(SonataModelKind::SileroVad));
        assert!(!status.all_verified);
        let vad_status = status.entry(SonataModelKind::SileroVad).unwrap();
        assert_eq!(vad_status.revision_sha.as_deref(), Some(rev.as_str()));
        assert_eq!(vad_status.last_checked_unix, Some(1_000));

        // Corrupt hash rejected without touching installed file.
        let bad_remote = HfRemoteFileInfo {
            sha256: "0".repeat(64),
            ..remote
        };
        assert!(install_hf_model_bytes(
            &dir,
            SonataModelKind::SileroVad,
            &bad_remote,
            b"tampered",
            2_000
        )
        .is_err());
        assert!(inspect_sonata_models_status(&dir, true).is_verified(SonataModelKind::SileroVad));

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn needs_update_check_respects_cooldown_and_clock_rollback() {
        let state = HfInstalledModelState {
            repo_id: SILERO_VAD_HF_REPO.to_owned(),
            file_path: SILERO_VAD_HF_FILE_PATH.to_owned(),
            filename: SILERO_VAD_MODEL_FILENAME.to_owned(),
            revision_sha: SILERO_VAD_DEFAULT_REVISION.to_owned(),
            sha256: SILERO_VAD_DEFAULT_SHA256.to_owned(),
            size_bytes: SILERO_VAD_DEFAULT_SIZE_BYTES,
            installed_at_unix: 1000,
            last_checked_unix: 1000,
        };
        assert!(needs_update_check(
            None,
            1000,
            HF_UPDATE_CHECK_INTERVAL_SECS
        ));
        assert!(!needs_update_check(
            Some(&state),
            1000 + HF_UPDATE_CHECK_INTERVAL_SECS - 1,
            HF_UPDATE_CHECK_INTERVAL_SECS
        ));
        assert!(needs_update_check(
            Some(&state),
            1000 + HF_UPDATE_CHECK_INTERVAL_SECS,
            HF_UPDATE_CHECK_INTERVAL_SECS
        ));
        assert!(needs_update_check(
            Some(&state),
            999,
            HF_UPDATE_CHECK_INTERVAL_SECS
        ));
    }
}
