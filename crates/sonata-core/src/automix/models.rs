//! Automix ONNX model manifest, strict SHA-256 verification, and atomic model management.
//!
//! 1. **Catalog & Manifest**: Defines `AUTOMIX_MODELS_RELEASE_TAG`, canonical filenames
//!    (`beat_this_final0_q8.onnx` and `vocals_umxhq_int8.onnx`), `AutomixModelKind`,
//!    `AutomixModelSpec`, and `AutomixModelsManifest`.
//! 2. **Status & Cleanup**: `inspect_models_status` and `delete_automix_models` report readiness
//!    and remove cached models without touching unrelated cache files.
//! 3. **Verified Download**: `download_automix_models` fetches the HTTPS manifest, streams model
//!    binaries into `0o600` temporary files inside a `0o700` directory, verifies streaming
//!    `sha2::Sha256` digests, and atomically renames on success (cleaning up on mismatch/error).

use crate::auth::cookies::{create_private_file, ensure_private_dir};
use crate::error::CoreError;
use crate::redaction::sensitive_text;
use serde::{Deserialize, Serialize};
use sha2::{Digest as _, Sha256};
use std::collections::HashSet;
use std::fs::{self, File};
use std::io::Read as _;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::Duration;
use tokio::io::AsyncWriteExt as _;

/// Static GitHub Release tag hosting verified Automix ONNX models and manifest JSON.
pub const AUTOMIX_MODELS_RELEASE_TAG: &str = "automix-models-v1";
/// Base HTTPS URL for the Automix ONNX GitHub Release assets.
pub const AUTOMIX_MODELS_RELEASE_BASE_URL: &str =
    "https://github.com/MehmetCanWT/sonata/releases/download/automix-models-v1";
/// Manifest filename published alongside the quantized ONNX assets.
pub const AUTOMIX_MODELS_MANIFEST_FILENAME: &str = "automix-models-manifest.json";
/// Default HTTPS URL for the Automix ONNX release manifest.
pub const AUTOMIX_MODELS_MANIFEST_URL: &str =
    "https://github.com/MehmetCanWT/sonata/releases/download/automix-models-v1/automix-models-manifest.json";
/// Primary HTTPS URL for the Automix ONNX manifest published on the latest unified GitHub Release.
pub const AUTOMIX_MODELS_LATEST_MANIFEST_URL: &str =
    "https://github.com/MehmetCanWT/sonata/releases/latest/download/automix-models-manifest.json";
/// Stable typed error code emitted when the Automix ONNX GitHub Release returns HTTP 404.
pub const AUTOMIX_MODELS_RELEASE_MISSING_CODE: &str = "automix_models_release_missing";

/// Builds the canonical GitHub Release download URL for an Automix ONNX asset filename.
pub fn automix_model_download_url(filename: &str) -> String {
    format!(
        "{AUTOMIX_MODELS_RELEASE_BASE_URL}/{}",
        filename.trim_start_matches('/')
    )
}

/// Canonical filename for the quantized `CPJKU/beat_this` model.
pub const BEAT_THIS_MODEL_FILENAME: &str = "beat_this_final0_q8.onnx";
/// Canonical filename for the quantized `sigsep/open-unmix-pytorch` `umxhq` vocals model.
pub const UMXHQ_VOCALS_MODEL_FILENAME: &str = "vocals_umxhq_int8.onnx";

const STREAM_BUF_BYTES: usize = 64 * 1024;
const MANIFEST_TIMEOUT_SECS: u64 = 15;
const MODEL_DOWNLOAD_TIMEOUT_SECS: u64 = 300;
const MAX_MANIFEST_BYTES: usize = 256 * 1024;
const MAX_MODEL_DOWNLOAD_BYTES: u64 = 256 * 1024 * 1024;
static STAGED_FILE_SEQUENCE: AtomicU64 = AtomicU64::new(0);

struct StagedPathGuard {
    path: PathBuf,
    armed: bool,
}

impl StagedPathGuard {
    fn new(path: PathBuf) -> Self {
        Self { path, armed: true }
    }

    fn disarm(&mut self) {
        self.armed = false;
    }
}

impl Drop for StagedPathGuard {
    fn drop(&mut self) {
        if self.armed {
            let path = std::mem::take(&mut self.path);
            if let Ok(handle) = tokio::runtime::Handle::try_current() {
                handle.spawn_blocking(move || {
                    let _ = fs::remove_file(&path);
                });
            } else {
                let _ = fs::remove_file(&path);
            }
        }
    }
}

fn staged_path(models_dir: &Path, filename: &str) -> PathBuf {
    let sequence = STAGED_FILE_SEQUENCE.fetch_add(1, Ordering::Relaxed);
    models_dir.join(format!("{filename}.part-{}-{sequence}", std::process::id()))
}

async fn create_private_async(path: &Path) -> Result<tokio::fs::File, CoreError> {
    let owned_path = path.to_path_buf();
    let display_path = owned_path.display().to_string();
    let file = tokio::task::spawn_blocking(move || create_private_file(&owned_path))
        .await
        .map_err(|err| CoreError::internal(format!("staged file task failed: {err}")))?
        .map_err(|err| {
            CoreError::io(format!(
                "failed creating staged model file {display_path}: {err}"
            ))
        })?;
    Ok(tokio::fs::File::from_std(file))
}

/// Supported Automix ONNX model identifiers.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum AutomixModelKind {
    BeatThis,
    UmxhqVocals,
}

impl AutomixModelKind {
    /// Returns the fixed array of all required Automix models.
    pub const fn all() -> [Self; 2] {
        [Self::BeatThis, Self::UmxhqVocals]
    }

    /// Returns the canonical filename for this model inside `CorePaths::automix_models_dir()`.
    pub const fn filename(self) -> &'static str {
        match self {
            Self::BeatThis => BEAT_THIS_MODEL_FILENAME,
            Self::UmxhqVocals => UMXHQ_VOCALS_MODEL_FILENAME,
        }
    }

    /// Returns the full static specification for this model.
    pub const fn spec(self) -> AutomixModelSpec {
        match self {
            Self::BeatThis => AutomixModelSpec {
                kind: Self::BeatThis,
                filename: BEAT_THIS_MODEL_FILENAME,
                display_name: "Beat This (final0 INT8)",
            },
            Self::UmxhqVocals => AutomixModelSpec {
                kind: Self::UmxhqVocals,
                filename: UMXHQ_VOCALS_MODEL_FILENAME,
                display_name: "Open-Unmix UMX-HQ Vocals (INT8)",
            },
        }
    }
}

/// Static metadata describing a required Automix ONNX model file.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub struct AutomixModelSpec {
    pub kind: AutomixModelKind,
    pub filename: &'static str,
    pub display_name: &'static str,
}

/// Canonical model specifications expected by Sonata Automix.
pub const AUTOMIX_MODEL_SPECS: [AutomixModelSpec; 2] = [
    AutomixModelKind::BeatThis.spec(),
    AutomixModelKind::UmxhqVocals.spec(),
];

/// Single model entry inside `automix-models-manifest.json`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct AutomixModelManifestEntry {
    pub kind: AutomixModelKind,
    pub filename: String,
    pub url: String,
    pub sha256: String,
    pub size_bytes: u64,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub mirrors: Vec<String>,
}

/// Release manifest describing downloadable Automix ONNX models and their SHA-256 digests.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct AutomixModelsManifest {
    pub version: u32,
    pub tag: String,
    pub models: Vec<AutomixModelManifestEntry>,
}

/// Current local availability and download state for Automix ONNX models.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct AutomixModelsStatus {
    pub ready: bool,
    pub downloading: bool,
    pub models_dir: PathBuf,
    pub total_bytes: u64,
    pub present_files: Vec<String>,
    pub last_error: Option<String>,
}

fn ensure_regular_non_symlink(path: &Path, label: &str) -> Result<fs::Metadata, CoreError> {
    let meta = fs::symlink_metadata(path).map_err(|err| {
        CoreError::io(format!(
            "failed to inspect {label} ({}): {err}",
            path.display()
        ))
    })?;
    if meta.file_type().is_symlink() || !meta.file_type().is_file() {
        return Err(CoreError::invalid_response(
            "automix-models",
            format!(
                "{label} must be a regular non-symlink file: {}",
                path.display()
            ),
        ));
    }
    Ok(meta)
}

fn is_safe_single_filename(name: &str) -> bool {
    !name.is_empty()
        && name != "."
        && name != ".."
        && !name.contains('/')
        && !name.contains('\\')
        && !name.contains("..")
        && !name.chars().any(char::is_control)
}

/// Computes the lowercase hex SHA-256 digest of a regular non-symlink file using streaming 64 KiB reads.
pub fn compute_file_sha256_hex(path: &Path) -> Result<String, CoreError> {
    ensure_regular_non_symlink(path, "file for SHA-256 verification")?;
    let mut file = File::open(path).map_err(|err| {
        CoreError::io(format!(
            "failed to open file for SHA-256 verification ({}): {err}",
            path.display()
        ))
    })?;
    let mut hasher = Sha256::new();
    let mut buf = vec![0u8; STREAM_BUF_BYTES];
    loop {
        let n = file.read(&mut buf).map_err(|err| {
            CoreError::io(format!(
                "failed to read file for SHA-256 verification ({}): {err}",
                path.display()
            ))
        })?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
    }
    let digest = hasher.finalize();
    Ok(encode_hex_lower(&digest))
}

fn constant_time_eq_32(a: &[u8; 32], b: &[u8; 32]) -> bool {
    let mut diff = 0u8;
    for i in 0..32 {
        diff |= a[i] ^ b[i];
    }
    diff == 0
}

fn decode_hex_nibble(b: u8) -> Option<u8> {
    match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        b'A'..=b'F' => Some(b - b'A' + 10),
        _ => None,
    }
}

fn decode_sha256_bytes(raw: &str) -> Result<[u8; 32], CoreError> {
    let trimmed = raw.trim();
    if trimmed.len() != 64 {
        return Err(CoreError::invalid_response(
            "automix-models",
            "invalid SHA-256 hex digest in automix manifest",
        ));
    }
    let bytes = trimmed.as_bytes();
    let mut out = [0u8; 32];
    for i in 0..32 {
        let hi = decode_hex_nibble(bytes[i * 2]).ok_or_else(|| {
            CoreError::invalid_response(
                "automix-models",
                "invalid SHA-256 hex digest in automix manifest",
            )
        })?;
        let lo = decode_hex_nibble(bytes[i * 2 + 1]).ok_or_else(|| {
            CoreError::invalid_response(
                "automix-models",
                "invalid SHA-256 hex digest in automix manifest",
            )
        })?;
        out[i] = (hi << 4) | lo;
    }
    Ok(out)
}

/// Verifies `path` against `expected_sha256_hex` using constant-time digest comparison.
pub fn verify_file_sha256(path: &Path, expected_sha256_hex: &str) -> Result<String, CoreError> {
    let expected_bytes = decode_sha256_bytes(expected_sha256_hex)?;
    let expected = encode_hex_lower(&expected_bytes);
    let actual = compute_file_sha256_hex(path)?;
    let actual_bytes = decode_sha256_bytes(&actual)?;
    if !constant_time_eq_32(&actual_bytes, &expected_bytes) {
        return Err(CoreError::invalid_response(
            "automix-models",
            format!(
                "SHA-256 mismatch for {}: expected {expected}, got {actual}",
                path.file_name().and_then(|n| n.to_str()).unwrap_or("model")
            ),
        ));
    }
    Ok(actual)
}

fn normalize_sha256_hex(raw: &str) -> Result<String, CoreError> {
    let bytes = decode_sha256_bytes(raw)?;
    Ok(encode_hex_lower(&bytes))
}

/// Parses a standard `SHA256SUMS.txt` file (`<64-hex>  <filename>`) with strict validation.
pub fn parse_sha256sums(text: &str) -> Result<Vec<(String, String)>, CoreError> {
    let mut entries = Vec::new();
    let mut seen = HashSet::new();
    for raw_line in text.lines() {
        let line = raw_line.trim();
        if line.is_empty() {
            continue;
        }
        let Some((digest_raw, rest)) = line.split_once(char::is_whitespace) else {
            return Err(CoreError::invalid_response(
                "automix-models",
                "malformed line in SHA256SUMS.txt",
            ));
        };
        let digest = normalize_sha256_hex(digest_raw)?;
        let filename = rest.trim();
        if !is_safe_single_filename(filename) {
            return Err(CoreError::invalid_response(
                "automix-models",
                format!("unsafe filename in SHA256SUMS.txt: '{filename}'"),
            ));
        }
        if !seen.insert(filename.to_string()) {
            return Err(CoreError::invalid_response(
                "automix-models",
                format!("duplicate filename in SHA256SUMS.txt: '{filename}'"),
            ));
        }
        entries.push((filename.to_string(), digest));
    }
    Ok(entries)
}

/// Verifies the installed manifest and all required Automix ONNX models on disk.
pub fn verify_installed_models(models_dir: &Path) -> Result<AutomixModelsManifest, CoreError> {
    let manifest_path = models_dir.join(AUTOMIX_MODELS_MANIFEST_FILENAME);
    let meta = ensure_regular_non_symlink(&manifest_path, "automix manifest")?;
    if meta.len() == 0 || meta.len() > MAX_MANIFEST_BYTES as u64 {
        return Err(CoreError::invalid_response(
            "automix-models",
            "installed automix manifest size is out of bounds",
        ));
    }
    let manifest_bytes = fs::read(&manifest_path).map_err(|err| {
        CoreError::io(format!(
            "failed to read automix manifest {}: {err}",
            manifest_path.display()
        ))
    })?;
    let manifest: AutomixModelsManifest =
        serde_json::from_slice(&manifest_bytes).map_err(|err| {
            CoreError::invalid_response("automix-models", format!("invalid manifest JSON: {err}"))
        })?;
    validate_manifest(&manifest)?;
    for entry in &manifest.models {
        let model_path = models_dir.join(&entry.filename);
        let model_meta = ensure_regular_non_symlink(&model_path, "installed model")?;
        if model_meta.len() != entry.size_bytes {
            return Err(CoreError::invalid_response(
                "automix-models",
                format!(
                    "size mismatch for {}: expected {} bytes, got {}",
                    entry.filename,
                    entry.size_bytes,
                    model_meta.len()
                ),
            ));
        }
        verify_file_sha256(&model_path, &entry.sha256)?;
    }
    Ok(manifest)
}

fn encode_hex_lower(bytes: &[u8]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(bytes.len() * 2);
    for &b in bytes {
        out.push(HEX[(b >> 4) as usize] as char);
        out.push(HEX[(b & 0x0f) as usize] as char);
    }
    out
}

/// Inspects `models_dir` and returns the current `AutomixModelsStatus`.
pub fn inspect_models_status(
    models_dir: &Path,
    downloading: bool,
    last_error: Option<String>,
) -> AutomixModelsStatus {
    let mut present_files = Vec::with_capacity(AUTOMIX_MODEL_SPECS.len());
    let mut total_bytes = 0u64;

    for spec in AUTOMIX_MODEL_SPECS {
        let path = models_dir.join(spec.filename);
        if let Ok(meta) = fs::metadata(&path) {
            if meta.is_file() && meta.len() > 0 {
                present_files.push(spec.filename.to_string());
                total_bytes = total_bytes.saturating_add(meta.len());
            }
        }
    }

    let ready = !downloading && present_files.len() == AUTOMIX_MODEL_SPECS.len();
    AutomixModelsStatus {
        ready,
        downloading,
        models_dir: models_dir.to_path_buf(),
        total_bytes,
        present_files,
        last_error: last_error.map(|e| sensitive_text(&e)),
    }
}

/// Removes downloaded Automix ONNX models, manifest JSON, and any leftover partial downloads.
pub fn delete_automix_models(models_dir: &Path) -> Result<(), CoreError> {
    if !models_dir.exists() {
        return Ok(());
    }
    let entries = fs::read_dir(models_dir).map_err(|err| {
        CoreError::io(format!(
            "failed to read automix models dir {}: {err}",
            models_dir.display()
        ))
    })?;
    for entry in entries.flatten() {
        let path = entry.path();
        if let Some(name) = path.file_name().and_then(|n| n.to_str()) {
            let is_managed = name == BEAT_THIS_MODEL_FILENAME
                || name == UMXHQ_VOCALS_MODEL_FILENAME
                || name == AUTOMIX_MODELS_MANIFEST_FILENAME
                || name.contains(".part");
            if is_managed && path.is_file() {
                fs::remove_file(&path).map_err(|err| {
                    CoreError::io(format!("failed to delete {}: {err}", path.display()))
                })?;
            }
        }
    }
    if fs::read_dir(models_dir)
        .map(|mut it| it.next().is_none())
        .unwrap_or(false)
    {
        let _ = fs::remove_dir(models_dir);
    }
    Ok(())
}

/// Validates a staged `0o600` model file's size and SHA-256 digest and renames it to `final_path`.
///
/// On verification or rename failure, removes `staged_path` so corrupted data never remains.
pub fn verify_and_commit_staged_model(
    staged_path: &Path,
    final_path: &Path,
    expected_sha256: &str,
    expected_size_bytes: Option<u64>,
) -> Result<(), CoreError> {
    let result = (|| -> Result<(), CoreError> {
        let meta = ensure_regular_non_symlink(staged_path, "staged model")?;
        if let Some(expected_size) = expected_size_bytes.filter(|&s| s > 0) {
            let actual_size = meta.len();
            if actual_size != expected_size {
                return Err(CoreError::invalid_response(
                    "automix-models",
                    format!(
                        "size mismatch for {}: expected {expected_size} bytes, got {actual_size}",
                        final_path
                            .file_name()
                            .and_then(|n| n.to_str())
                            .unwrap_or("model")
                    ),
                ));
            }
        }
        verify_file_sha256(staged_path, expected_sha256)?;
        fs::rename(staged_path, final_path).map_err(|err| {
            CoreError::io(format!(
                "failed to install verified model {}: {err}",
                final_path.display()
            ))
        })?;
        Ok(())
    })();

    if result.is_err() {
        let _ = fs::remove_file(staged_path);
    }
    result
}

fn is_allowed_initial_automix_url(parsed: &reqwest::Url) -> bool {
    if parsed.scheme() != "https" || !parsed.username().is_empty() || parsed.password().is_some() {
        return false;
    }
    let Some(host) = parsed
        .host_str()
        .map(|h| h.trim_end_matches('.').to_ascii_lowercase())
    else {
        return false;
    };
    let path_lower = parsed.path().to_ascii_lowercase();
    match host.as_str() {
        "github.com" => path_lower.starts_with("/mehmetcanwt/sonata/"),
        "huggingface.co" => path_lower.starts_with("/mehmetcanwt/"),
        _ => false,
    }
}

fn is_allowed_redirect_automix_url(parsed: &reqwest::Url) -> bool {
    if is_allowed_initial_automix_url(parsed) {
        return true;
    }
    if parsed.scheme() != "https" || !parsed.username().is_empty() || parsed.password().is_some() {
        return false;
    }
    let Some(host) = parsed
        .host_str()
        .map(|h| h.trim_end_matches('.').to_ascii_lowercase())
    else {
        return false;
    };
    matches!(
        host.as_str(),
        "objects.githubusercontent.com"
            | "release-assets.githubusercontent.com"
            | "github-releases.githubusercontent.com"
            | "raw.githubusercontent.com"
            | "cdn-lfs.hf.co"
            | "cdn-lfs-us-1.hf.co"
            | "cdn-lfs-eu-1.hf.co"
            | "cas-bridge.xethub.hf.co"
            | "xethub.hf.co"
    ) || host.ends_with(".hf.co")
}

fn validate_https_url(raw: &str) -> Result<reqwest::Url, CoreError> {
    let parsed = reqwest::Url::parse(raw.trim()).map_err(|err| {
        CoreError::invalid_response("automix-models", format!("invalid download URL: {err}"))
    })?;
    if !is_allowed_initial_automix_url(&parsed) {
        return Err(CoreError::invalid_response(
            "automix-models",
            "automix model and manifest URLs must use official Sonata GitHub or Hugging Face HTTPS hosts without embedded credentials",
        ));
    }
    Ok(parsed)
}

fn automix_download_client() -> &'static reqwest::Client {
    static CLIENT: std::sync::OnceLock<reqwest::Client> = std::sync::OnceLock::new();
    CLIENT.get_or_init(|| {
        reqwest::Client::builder()
            .redirect(reqwest::redirect::Policy::custom(|attempt| {
                if attempt.previous().len() >= 5 || !is_allowed_redirect_automix_url(attempt.url())
                {
                    attempt.stop()
                } else {
                    attempt.follow()
                }
            }))
            .timeout(Duration::from_secs(MODEL_DOWNLOAD_TIMEOUT_SECS))
            .connect_timeout(Duration::from_secs(10))
            .build()
            .unwrap_or_else(|_| reqwest::Client::new())
    })
}

fn is_valid_automix_release_tag(tag: &str) -> bool {
    let trimmed = tag.trim();
    if trimmed == AUTOMIX_MODELS_RELEASE_TAG {
        return true;
    }
    let Some(rest) = trimmed.strip_prefix('v') else {
        return false;
    };
    let (core, pre) = match rest.split_once('-') {
        Some((core, pre)) => (core, Some(pre)),
        None => (rest, None),
    };
    let mut parts = core.split('.');
    let valid_core = matches!(
        (parts.next(), parts.next(), parts.next(), parts.next()),
        (Some(maj), Some(min), Some(pat), None)
            if !maj.is_empty()
                && !min.is_empty()
                && !pat.is_empty()
                && maj.bytes().all(|b| b.is_ascii_digit())
                && min.bytes().all(|b| b.is_ascii_digit())
                && pat.bytes().all(|b| b.is_ascii_digit())
    );
    if !valid_core {
        return false;
    }
    match pre {
        Some(suffix) => {
            !suffix.is_empty()
                && suffix
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b == b'.' || b == b'-')
        }
        None => true,
    }
}

fn validate_manifest(manifest: &AutomixModelsManifest) -> Result<(), CoreError> {
    if manifest.version != 1 {
        return Err(CoreError::invalid_response(
            "automix-models",
            format!(
                "unsupported automix manifest version {}, expected 1",
                manifest.version
            ),
        ));
    }
    if !is_valid_automix_release_tag(&manifest.tag) {
        return Err(CoreError::invalid_response(
            "automix-models",
            format!(
                "unexpected automix manifest tag '{}', expected '{AUTOMIX_MODELS_RELEASE_TAG}' or 'vX.Y.Z'",
                manifest.tag
            ),
        ));
    }
    let expected_count = AutomixModelKind::all().len();
    if manifest.models.len() != expected_count {
        return Err(CoreError::invalid_response(
            "automix-models",
            format!(
                "manifest must contain exactly {expected_count} models, got {}",
                manifest.models.len()
            ),
        ));
    }
    let mut seen_kinds = HashSet::with_capacity(expected_count);
    for entry in &manifest.models {
        if !seen_kinds.insert(entry.kind) {
            return Err(CoreError::invalid_response(
                "automix-models",
                format!(
                    "manifest contains duplicate model entry for {}",
                    entry.kind.filename()
                ),
            ));
        }
        if !is_safe_single_filename(&entry.filename) || entry.filename != entry.kind.filename() {
            return Err(CoreError::invalid_response(
                "automix-models",
                format!(
                    "manifest filename '{}' does not match canonical '{}'",
                    entry.filename,
                    entry.kind.filename()
                ),
            ));
        }
        if entry.size_bytes == 0 || entry.size_bytes > MAX_MODEL_DOWNLOAD_BYTES {
            return Err(CoreError::invalid_response(
                "automix-models",
                format!(
                    "manifest size_bytes ({}) for {} is out of bounds",
                    entry.size_bytes, entry.filename
                ),
            ));
        }
        validate_https_url(&entry.url)?;
        for mirror in &entry.mirrors {
            validate_https_url(mirror)?;
        }
        normalize_sha256_hex(&entry.sha256)?;
    }
    for kind in AutomixModelKind::all() {
        if !seen_kinds.contains(&kind) {
            return Err(CoreError::invalid_response(
                "automix-models",
                format!("manifest missing required model {}", kind.filename()),
            ));
        }
    }
    Ok(())
}

/// Fetches the Automix model manifest over HTTPS, streams each model into a `0o600` temp file,
/// verifies its SHA-256 digest and byte size, and atomically installs both ONNX models.
pub async fn download_automix_models(
    models_dir: &Path,
    manifest_url: Option<&str>,
) -> Result<AutomixModelsStatus, CoreError> {
    let candidate_urls: Vec<reqwest::Url> = match manifest_url {
        Some(explicit) => vec![validate_https_url(explicit)?],
        None => vec![
            validate_https_url(AUTOMIX_MODELS_LATEST_MANIFEST_URL)?,
            validate_https_url(AUTOMIX_MODELS_MANIFEST_URL)?,
        ],
    };
    let private_dir = models_dir.to_path_buf();
    let private_dir_display = private_dir.display().to_string();
    tokio::task::spawn_blocking(move || ensure_private_dir(&private_dir))
        .await
        .map_err(|err| CoreError::internal(format!("automix directory task failed: {err}")))?
        .map_err(|err| {
            CoreError::io(format!(
                "failed to create private automix models directory {private_dir_display}: {err}"
            ))
        })?;

    let client = automix_download_client();
    let user_agent = crate::SONATA_USER_AGENT;
    let mut manifest_resp = None;
    for url in candidate_urls {
        let resp = client
            .get(url)
            .header("User-Agent", user_agent)
            .timeout(Duration::from_secs(MANIFEST_TIMEOUT_SECS))
            .send()
            .await
            .map_err(|err| {
                CoreError::io(format!(
                    "automix manifest fetch failed: {}",
                    err.without_url()
                ))
            })?;
        let status = resp.status();
        if status == reqwest::StatusCode::NOT_FOUND {
            continue;
        }
        if !status.is_success() {
            return Err(CoreError::invalid_response(
                "automix-models",
                format!(
                    "manifest HTTP {} ({})",
                    status.as_u16(),
                    status.canonical_reason().unwrap_or("error")
                ),
            ));
        }
        manifest_resp = Some(resp);
        break;
    }
    let manifest_resp =
        manifest_resp.ok_or_else(|| CoreError::not_found(AUTOMIX_MODELS_RELEASE_MISSING_CODE))?;

    let manifest_bytes = crate::providers::read_response_bytes_limited(
        manifest_resp,
        MAX_MANIFEST_BYTES,
        "automix-models",
    )
    .await?;
    let manifest: AutomixModelsManifest =
        serde_json::from_slice(&manifest_bytes).map_err(|err| {
            CoreError::invalid_response("automix-models", format!("invalid manifest JSON: {err}"))
        })?;
    validate_manifest(&manifest)?;

    for kind in AutomixModelKind::all() {
        let entry = manifest
            .models
            .iter()
            .find(|m| m.kind == kind)
            .expect("validated manifest contains all models");
        let final_path = models_dir.join(kind.filename());

        // Skip re-downloading if the exact verified regular file (size + SHA-256) is already installed.
        let verify_path = final_path.clone();
        let expected_sha = entry.sha256.clone();
        let expected_size = entry.size_bytes;
        let existing_verified = tokio::task::spawn_blocking(move || {
            ensure_regular_non_symlink(&verify_path, "installed model")
                .is_ok_and(|meta| meta.len() == expected_size)
                && verify_file_sha256(&verify_path, &expected_sha).is_ok()
        })
        .await
        .map_err(|err| CoreError::internal(format!("model verification task failed: {err}")))?;
        if existing_verified {
            continue;
        }

        let expected_digest = decode_sha256_bytes(&entry.sha256)?;
        let expected_hex = encode_hex_lower(&expected_digest);
        let mut download_urls = Vec::with_capacity(1 + entry.mirrors.len());
        download_urls.push(validate_https_url(&entry.url)?);
        for mirror in &entry.mirrors {
            download_urls.push(validate_https_url(mirror)?);
        }

        let mut last_err: Option<CoreError> = None;
        let mut installed = false;
        let mut saw_not_found = false;

        for download_url in download_urls {
            let staged_path = staged_path(models_dir, kind.filename());
            let mut staged_guard = StagedPathGuard::new(staged_path.clone());

            let mut response = match client
                .get(download_url)
                .header("User-Agent", user_agent)
                .timeout(Duration::from_secs(MODEL_DOWNLOAD_TIMEOUT_SECS))
                .send()
                .await
            {
                Ok(resp) => resp,
                Err(err) => {
                    last_err = Some(CoreError::io(format!(
                        "failed downloading {}: {}",
                        kind.filename(),
                        err.without_url()
                    )));
                    continue;
                }
            };
            let download_status = response.status();
            if download_status == reqwest::StatusCode::NOT_FOUND {
                saw_not_found = true;
                last_err = Some(CoreError::not_found(AUTOMIX_MODELS_RELEASE_MISSING_CODE));
                continue;
            }
            if !download_status.is_success() {
                last_err = Some(CoreError::invalid_response(
                    "automix-models",
                    format!(
                        "{} HTTP {} ({})",
                        kind.filename(),
                        download_status.as_u16(),
                        download_status.canonical_reason().unwrap_or("error")
                    ),
                ));
                continue;
            }
            if response
                .content_length()
                .is_some_and(|len| len > expected_size)
            {
                return Err(CoreError::invalid_response(
                    "automix-models",
                    format!("{} exceeds maximum allowed size", kind.filename()),
                ));
            }

            let mut file = create_private_async(&staged_path).await?;
            let mut hasher = Sha256::new();
            let mut written_bytes: u64 = 0;
            let chunk_loop_err = loop {
                let chunk = match response.chunk().await {
                    Ok(Some(chunk)) => chunk,
                    Ok(None) => break None,
                    Err(err) => {
                        break Some(CoreError::io(format!("stream read error: {err}")));
                    }
                };
                written_bytes = written_bytes.saturating_add(chunk.len() as u64);
                if written_bytes > expected_size {
                    return Err(CoreError::invalid_response(
                        "automix-models",
                        format!("{} download exceeded byte limit", kind.filename()),
                    ));
                }
                hasher.update(&chunk);
                file.write_all(&chunk)
                    .await
                    .map_err(|err| CoreError::io(format!("staged write error: {err}")))?;
            };
            if let Some(err) = chunk_loop_err {
                last_err = Some(err);
                continue;
            }
            if written_bytes != expected_size {
                return Err(CoreError::invalid_response(
                    "automix-models",
                    format!(
                        "size mismatch for {}: expected {expected_size} bytes, got {written_bytes}",
                        kind.filename()
                    ),
                ));
            }
            let stream_digest: [u8; 32] = hasher.finalize().into();
            if !constant_time_eq_32(&stream_digest, &expected_digest) {
                let actual_hex = encode_hex_lower(&stream_digest);
                return Err(CoreError::invalid_response(
                    "automix-models",
                    format!(
                        "SHA-256 mismatch for {}: expected {expected_hex}, got {actual_hex}",
                        kind.filename()
                    ),
                ));
            }
            file.sync_all()
                .await
                .map_err(|err| CoreError::io(format!("staged sync error: {err}")))?;
            drop(file);

            let verify_staged = staged_path.clone();
            let verify_final = final_path.clone();
            let expected_sha = entry.sha256.clone();
            tokio::task::spawn_blocking(move || {
                verify_and_commit_staged_model(
                    &verify_staged,
                    &verify_final,
                    &expected_sha,
                    Some(expected_size),
                )
            })
            .await
            .map_err(|err| CoreError::internal(format!("model commit task failed: {err}")))??;
            staged_guard.disarm();
            installed = true;
            break;
        }

        if !installed {
            return Err(last_err.unwrap_or_else(|| {
                if saw_not_found {
                    CoreError::not_found(AUTOMIX_MODELS_RELEASE_MISSING_CODE)
                } else {
                    CoreError::io(format!("failed downloading {}", kind.filename()))
                }
            }));
        }
    }

    // Persist manifest JSON alongside models with 0o600 permissions.
    let manifest_bytes = serde_json::to_vec_pretty(&manifest).map_err(|err| {
        CoreError::internal(format!("failed serializing automix manifest: {err}"))
    })?;
    let manifest_staged = staged_path(models_dir, AUTOMIX_MODELS_MANIFEST_FILENAME);
    let mut manifest_guard = StagedPathGuard::new(manifest_staged.clone());
    let manifest_final = models_dir.join(AUTOMIX_MODELS_MANIFEST_FILENAME);
    let mut mf = create_private_async(&manifest_staged).await?;
    mf.write_all(&manifest_bytes)
        .await
        .map_err(|err| CoreError::io(format!("failed writing manifest file: {err}")))?;
    mf.sync_all()
        .await
        .map_err(|err| CoreError::io(format!("failed syncing manifest file: {err}")))?;
    drop(mf);
    let rename_staged = manifest_staged.clone();
    tokio::task::spawn_blocking(move || fs::rename(&rename_staged, &manifest_final))
        .await
        .map_err(|err| CoreError::internal(format!("manifest commit task failed: {err}")))?
        .map_err(|err| CoreError::io(format!("failed installing manifest file: {err}")))?;
    manifest_guard.disarm();

    let status_dir = models_dir.to_path_buf();
    tokio::task::spawn_blocking(move || inspect_models_status(&status_dir, false, None))
        .await
        .map_err(|err| CoreError::internal(format!("model status task failed: {err}")))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Write as _;
    static TEST_DIR_SEQ: AtomicU64 = AtomicU64::new(0);

    fn temp_models_dir(prefix: &str) -> PathBuf {
        let seq = TEST_DIR_SEQ.fetch_add(1, Ordering::Relaxed);
        let dir = std::env::temp_dir().join(format!(
            "sonata_automix_{prefix}_{}_{}",
            std::process::id(),
            seq
        ));
        let _ = fs::remove_dir_all(&dir);
        ensure_private_dir(&dir).expect("create temp models dir");
        dir
    }

    fn sha256_hex_bytes(data: &[u8]) -> String {
        let mut hasher = Sha256::new();
        hasher.update(data);
        encode_hex_lower(&hasher.finalize())
    }

    #[test]
    fn verifies_matching_sha256_and_cleans_up_on_mismatch() {
        let dir = temp_models_dir("sha_verify");
        let payload = b"synthetic-onnx-model-bytes-v1";
        let valid_sha = sha256_hex_bytes(payload);
        let wrong_sha = "0".repeat(64);

        let staged_ok = dir.join("beat_this_final0_q8.onnx.part-test");
        let final_ok = dir.join(BEAT_THIS_MODEL_FILENAME);
        {
            let mut f = create_private_file(&staged_ok).expect("create staged");
            f.write_all(payload).expect("write payload");
            f.sync_all().expect("sync");
        }
        verify_and_commit_staged_model(
            &staged_ok,
            &final_ok,
            &valid_sha,
            Some(payload.len() as u64),
        )
        .expect("valid staged model should commit");
        assert!(!staged_ok.exists());
        assert!(final_ok.is_file());
        assert_eq!(
            verify_file_sha256(&final_ok, &valid_sha).unwrap(),
            valid_sha
        );

        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt as _;
            let mode = fs::metadata(&final_ok).unwrap().permissions().mode() & 0o777;
            assert_eq!(mode, 0o600);
        }

        // Mismatched SHA-256 must fail and remove the staged file without creating final_bad.
        let staged_bad = dir.join("vocals_umxhq_int8.onnx.part-test");
        let final_bad = dir.join(UMXHQ_VOCALS_MODEL_FILENAME);
        {
            let mut f = create_private_file(&staged_bad).expect("create staged bad");
            f.write_all(b"tampered-bytes").expect("write tampered");
            f.sync_all().expect("sync");
        }
        let err = verify_and_commit_staged_model(&staged_bad, &final_bad, &wrong_sha, None)
            .expect_err("sha mismatch must fail");
        assert!(matches!(err, CoreError::InvalidResponse { .. }));
        assert!(
            !staged_bad.exists(),
            "staged file must be deleted on mismatch"
        );
        assert!(!final_bad.exists(), "final file must not exist on mismatch");

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn inspects_and_deletes_models_cleanly() {
        let dir = temp_models_dir("inspect_delete");
        let empty_status = inspect_models_status(&dir, false, None);
        assert!(!empty_status.ready);
        assert_eq!(empty_status.total_bytes, 0);
        assert!(empty_status.present_files.is_empty());

        fs::write(dir.join(BEAT_THIS_MODEL_FILENAME), b"12345").unwrap();
        let partial = inspect_models_status(&dir, false, None);
        assert!(!partial.ready);
        assert_eq!(partial.present_files, vec![BEAT_THIS_MODEL_FILENAME]);
        assert_eq!(partial.total_bytes, 5);

        fs::write(dir.join(UMXHQ_VOCALS_MODEL_FILENAME), b"1234567890").unwrap();
        let ready = inspect_models_status(&dir, false, None);
        assert!(ready.ready);
        assert_eq!(ready.total_bytes, 15);
        assert_eq!(ready.present_files.len(), 2);

        let downloading = inspect_models_status(&dir, true, None);
        assert!(!downloading.ready);
        assert!(downloading.downloading);

        delete_automix_models(&dir).expect("delete automix models");
        assert!(!dir.exists());
    }

    #[tokio::test]
    async fn rejects_non_https_manifest_urls_and_validates_manifest_schema() {
        let dir = temp_models_dir("manifest_schema");
        let err = download_automix_models(
            &dir,
            Some("http://example.com/automix-models-manifest.json"),
        )
        .await
        .expect_err("plain http manifest URL must be rejected");
        assert!(matches!(err, CoreError::InvalidResponse { .. }));

        let valid_json = serde_json::json!({
            "version": 1,
            "tag": AUTOMIX_MODELS_RELEASE_TAG,
            "models": [
                {
                    "kind": "beat_this",
                    "filename": BEAT_THIS_MODEL_FILENAME,
                    "url": format!("https://github.com/MehmetCanWT/sonata/releases/download/{AUTOMIX_MODELS_RELEASE_TAG}/{BEAT_THIS_MODEL_FILENAME}"),
                    "sha256": "a".repeat(64),
                    "size_bytes": 100
                },
                {
                    "kind": "umxhq_vocals",
                    "filename": UMXHQ_VOCALS_MODEL_FILENAME,
                    "url": format!("https://github.com/MehmetCanWT/sonata/releases/download/{AUTOMIX_MODELS_RELEASE_TAG}/{UMXHQ_VOCALS_MODEL_FILENAME}"),
                    "sha256": "b".repeat(64),
                    "size_bytes": 200
                }
            ]
        });
        let parsed: AutomixModelsManifest =
            serde_json::from_value(valid_json).expect("parse manifest json");
        validate_manifest(&parsed).expect("valid manifest passes");

        let unified_tag = "v1.1.3";
        let unified_json = serde_json::json!({
            "version": 1,
            "tag": unified_tag,
            "models": [
                {
                    "kind": "beat_this",
                    "filename": BEAT_THIS_MODEL_FILENAME,
                    "url": format!("https://github.com/MehmetCanWT/sonata/releases/download/{unified_tag}/{BEAT_THIS_MODEL_FILENAME}"),
                    "sha256": "a".repeat(64),
                    "size_bytes": 100
                },
                {
                    "kind": "umxhq_vocals",
                    "filename": UMXHQ_VOCALS_MODEL_FILENAME,
                    "url": format!("https://github.com/MehmetCanWT/sonata/releases/download/{unified_tag}/{UMXHQ_VOCALS_MODEL_FILENAME}"),
                    "sha256": "b".repeat(64),
                    "size_bytes": 200
                }
            ]
        });
        let parsed_unified: AutomixModelsManifest =
            serde_json::from_value(unified_json).expect("parse unified manifest json");
        validate_manifest(&parsed_unified).expect("unified vX.Y.Z manifest passes");

        assert!(is_valid_automix_release_tag("automix-models-v1"));
        assert!(is_valid_automix_release_tag("v1.1.3"));
        assert!(is_valid_automix_release_tag("v1.2.0-rc1"));
        assert!(!is_valid_automix_release_tag(""));
        assert!(!is_valid_automix_release_tag("v1.2"));
        assert!(!is_valid_automix_release_tag("invalid"));
        assert!(!is_valid_automix_release_tag("v1.2.3/evil"));

        let _ = fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn staged_path_guard_cleans_up_part_file_on_drop_and_preserves_when_disarmed() {
        let dir = temp_models_dir("staged_guard");

        let dropped_part = staged_path(&dir, BEAT_THIS_MODEL_FILENAME);
        {
            let mut guard = StagedPathGuard::new(dropped_part.clone());
            let mut file = create_private_async(&dropped_part)
                .await
                .expect("create staged part file");
            file.write_all(b"partial-model-bytes")
                .await
                .expect("write partial bytes");
            file.sync_all().await.expect("sync partial file");
            #[cfg(unix)]
            {
                use std::os::unix::fs::PermissionsExt as _;
                let mode = fs::metadata(&dropped_part).unwrap().permissions().mode() & 0o777;
                assert_eq!(mode, 0o600);
            }
            assert!(dropped_part.is_file());
            let _ = &mut guard;
        }
        let deadline = std::time::Instant::now() + Duration::from_millis(500);
        while dropped_part.exists() && std::time::Instant::now() < deadline {
            tokio::time::sleep(Duration::from_millis(5)).await;
        }
        assert!(
            !dropped_part.exists(),
            "armed StagedPathGuard must remove staged .part file on drop/cancellation"
        );

        let kept_part = staged_path(&dir, UMXHQ_VOCALS_MODEL_FILENAME);
        {
            let mut guard = StagedPathGuard::new(kept_part.clone());
            let mut file = create_private_async(&kept_part)
                .await
                .expect("create kept staged file");
            file.write_all(b"verified-bytes")
                .await
                .expect("write bytes");
            guard.disarm();
        }
        assert!(
            kept_part.is_file(),
            "disarmed StagedPathGuard must not delete committed/kept file"
        );

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn canonical_automix_urls_match_release_tag_and_missing_code_is_stable() {
        assert_eq!(
            automix_model_download_url(AUTOMIX_MODELS_MANIFEST_FILENAME),
            AUTOMIX_MODELS_MANIFEST_URL
        );
        assert_eq!(
            automix_model_download_url(BEAT_THIS_MODEL_FILENAME),
            format!(
                "https://github.com/MehmetCanWT/sonata/releases/download/{AUTOMIX_MODELS_RELEASE_TAG}/{BEAT_THIS_MODEL_FILENAME}"
            )
        );
        assert_eq!(
            AUTOMIX_MODELS_LATEST_MANIFEST_URL,
            "https://github.com/MehmetCanWT/sonata/releases/latest/download/automix-models-manifest.json"
        );
        assert_eq!(
            AUTOMIX_MODELS_RELEASE_MISSING_CODE,
            "automix_models_release_missing"
        );
    }

    #[test]
    fn verify_installed_models_checks_manifest_sizes_hashes_and_rejects_symlinks() {
        let dir = temp_models_dir("verify_installed");
        let b_bytes = b"beat-this-bytes";
        let u_bytes = b"umxhq-vocals-bytes";
        let b_sha = sha256_hex_bytes(b_bytes);
        let u_sha = sha256_hex_bytes(u_bytes);

        let manifest = AutomixModelsManifest {
            version: 1,
            tag: AUTOMIX_MODELS_RELEASE_TAG.to_string(),
            models: vec![
                AutomixModelManifestEntry {
                    kind: AutomixModelKind::BeatThis,
                    filename: BEAT_THIS_MODEL_FILENAME.to_string(),
                    url: automix_model_download_url(BEAT_THIS_MODEL_FILENAME),
                    sha256: b_sha,
                    size_bytes: b_bytes.len() as u64,
                    mirrors: vec![format!(
                        "https://huggingface.co/mehmetcanwt/sonata-mix-models/resolve/main/{BEAT_THIS_MODEL_FILENAME}"
                    )],
                },
                AutomixModelManifestEntry {
                    kind: AutomixModelKind::UmxhqVocals,
                    filename: UMXHQ_VOCALS_MODEL_FILENAME.to_string(),
                    url: automix_model_download_url(UMXHQ_VOCALS_MODEL_FILENAME),
                    sha256: u_sha,
                    size_bytes: u_bytes.len() as u64,
                    mirrors: Vec::new(),
                },
            ],
        };

        // Missing manifest must fail.
        assert!(verify_installed_models(&dir).is_err());

        fs::write(
            dir.join(AUTOMIX_MODELS_MANIFEST_FILENAME),
            serde_json::to_vec_pretty(&manifest).unwrap(),
        )
        .unwrap();
        fs::write(dir.join(BEAT_THIS_MODEL_FILENAME), b_bytes).unwrap();
        fs::write(dir.join(UMXHQ_VOCALS_MODEL_FILENAME), u_bytes).unwrap();
        verify_installed_models(&dir).expect("valid installed models should pass");

        // Tampered bytes (same size) must fail.
        fs::write(dir.join(BEAT_THIS_MODEL_FILENAME), b"beat-this-byteX").unwrap();
        assert!(verify_installed_models(&dir).is_err());

        // Wrong size must fail.
        fs::write(dir.join(BEAT_THIS_MODEL_FILENAME), b"short").unwrap();
        assert!(verify_installed_models(&dir).is_err());

        // Symlink must be rejected on Unix.
        #[cfg(unix)]
        {
            let target = dir.join("real_beat.bin");
            fs::write(&target, b_bytes).unwrap();
            let beat_path = dir.join(BEAT_THIS_MODEL_FILENAME);
            fs::remove_file(&beat_path).unwrap();
            std::os::unix::fs::symlink(&target, &beat_path).unwrap();
            assert!(verify_installed_models(&dir).is_err());
        }

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn validate_manifest_enforces_version_size_uniqueness_and_mirror_hosts() {
        let base_models = || {
            vec![
                AutomixModelManifestEntry {
                    kind: AutomixModelKind::BeatThis,
                    filename: BEAT_THIS_MODEL_FILENAME.to_string(),
                    url: automix_model_download_url(BEAT_THIS_MODEL_FILENAME),
                    sha256: "a".repeat(64),
                    size_bytes: 100,
                    mirrors: vec![format!(
                        "https://huggingface.co/mehmetcanwt/sonata-mix-models/resolve/main/{BEAT_THIS_MODEL_FILENAME}"
                    )],
                },
                AutomixModelManifestEntry {
                    kind: AutomixModelKind::UmxhqVocals,
                    filename: UMXHQ_VOCALS_MODEL_FILENAME.to_string(),
                    url: automix_model_download_url(UMXHQ_VOCALS_MODEL_FILENAME),
                    sha256: "b".repeat(64),
                    size_bytes: 200,
                    mirrors: Vec::new(),
                },
            ]
        };

        let ok = AutomixModelsManifest {
            version: 1,
            tag: AUTOMIX_MODELS_RELEASE_TAG.to_string(),
            models: base_models(),
        };
        validate_manifest(&ok).expect("valid HF mirror manifest should pass");

        let mut bad_ver = ok.clone();
        bad_ver.version = 2;
        assert!(validate_manifest(&bad_ver).is_err());

        let mut zero_size = ok.clone();
        zero_size.models[0].size_bytes = 0;
        assert!(validate_manifest(&zero_size).is_err());

        let mut dup = ok.clone();
        dup.models[1] = dup.models[0].clone();
        assert!(validate_manifest(&dup).is_err());

        let mut bad_mirror = ok.clone();
        bad_mirror.models[0].mirrors = vec![
            "https://huggingface.co/otheruser/evil-repo/resolve/main/beat_this_final0_q8.onnx"
                .to_string(),
        ];
        assert!(validate_manifest(&bad_mirror).is_err());

        let mut raw_cdn = ok.clone();
        raw_cdn.models[0].url =
            "https://objects.githubusercontent.com/some/path/model.onnx".to_string();
        assert!(validate_manifest(&raw_cdn).is_err());

        assert!(is_allowed_redirect_automix_url(
            &reqwest::Url::parse("https://us.aws.cdn.hf.co/xet-bridge-us/abc/file").unwrap()
        ));
    }

    #[test]
    fn parse_sha256sums_validates_format_paths_and_duplicates() {
        let ha = "a".repeat(64);
        let hb = "B".repeat(64);
        let text = format!("{ha}  sonata_mix_v1_fp16.onnx\n\n{hb}  sonata_mix_v1_q8.onnx\n");
        let parsed = parse_sha256sums(&text).expect("valid SHA256SUMS");
        assert_eq!(
            parsed,
            vec![
                ("sonata_mix_v1_fp16.onnx".to_string(), ha.clone()),
                ("sonata_mix_v1_q8.onnx".to_string(), "b".repeat(64)),
            ]
        );
        assert!(parse_sha256sums("short  file.onnx\n").is_err());
        assert!(parse_sha256sums(&format!("{ha}  ../evil.onnx\n")).is_err());
        assert!(parse_sha256sums(&format!("{ha}  dir/file.onnx\n")).is_err());
        assert!(parse_sha256sums(&format!("{ha}  dup.onnx\n{ha}  dup.onnx\n")).is_err());
    }
}
