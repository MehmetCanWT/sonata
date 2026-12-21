//! Generic ONNX model integrity verification and atomic staging helpers.
//!
//! 1. **SHA-256 Verification**: Provides streaming 64 KiB `compute_file_sha256_hex`,
//!    constant-time `verify_file_sha256`, and strict `parse_sha256sums` parsing.
//! 2. **Atomic Staging**: `verify_and_commit_staged_model` validates regular non-symlink
//!    files, exact byte sizes, and SHA-256 digests before atomic rename, deleting failed
//!    staged files so corrupt artifacts never persist.

use crate::error::CoreError;
use sha2::{Digest as _, Sha256};
use std::collections::HashSet;
use std::fs::{self, File};
use std::io::Read as _;
use std::path::Path;

const STREAM_BUF_BYTES: usize = 64 * 1024;

/// Ensures `path` exists and is a regular non-symlink file, returning its metadata.
pub fn ensure_regular_non_symlink(path: &Path, label: &str) -> Result<fs::Metadata, CoreError> {
    let meta = fs::symlink_metadata(path).map_err(|err| {
        CoreError::io(format!(
            "failed to inspect {label} ({}): {err}",
            path.display()
        ))
    })?;
    if meta.file_type().is_symlink() || !meta.file_type().is_file() {
        return Err(CoreError::invalid_response(
            "sonata-models",
            format!(
                "{label} must be a regular non-symlink file: {}",
                path.display()
            ),
        ));
    }
    Ok(meta)
}

/// Returns `true` when `name` is a safe single filename component with no path separators.
pub fn is_safe_single_filename(name: &str) -> bool {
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
            "sonata-models",
            "invalid SHA-256 hex digest",
        ));
    }
    let bytes = trimmed.as_bytes();
    let mut out = [0u8; 32];
    for i in 0..32 {
        let hi = decode_hex_nibble(bytes[i * 2]).ok_or_else(|| {
            CoreError::invalid_response("sonata-models", "invalid SHA-256 hex digest")
        })?;
        let lo = decode_hex_nibble(bytes[i * 2 + 1]).ok_or_else(|| {
            CoreError::invalid_response("sonata-models", "invalid SHA-256 hex digest")
        })?;
        out[i] = (hi << 4) | lo;
    }
    Ok(out)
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

fn normalize_sha256_hex(raw: &str) -> Result<String, CoreError> {
    let bytes = decode_sha256_bytes(raw)?;
    Ok(encode_hex_lower(&bytes))
}

/// Verifies `path` against `expected_sha256_hex` using constant-time digest comparison.
pub fn verify_file_sha256(path: &Path, expected_sha256_hex: &str) -> Result<String, CoreError> {
    let expected_bytes = decode_sha256_bytes(expected_sha256_hex)?;
    let expected = encode_hex_lower(&expected_bytes);
    let actual = compute_file_sha256_hex(path)?;
    let actual_bytes = decode_sha256_bytes(&actual)?;
    if !constant_time_eq_32(&actual_bytes, &expected_bytes) {
        return Err(CoreError::invalid_response(
            "sonata-models",
            format!(
                "SHA-256 mismatch for {}: expected {expected}, got {actual}",
                path.file_name().and_then(|n| n.to_str()).unwrap_or("model")
            ),
        ));
    }
    Ok(actual)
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
                "sonata-models",
                "malformed line in SHA256SUMS.txt",
            ));
        };
        let digest = normalize_sha256_hex(digest_raw)?;
        let filename = rest.trim();
        if !is_safe_single_filename(filename) {
            return Err(CoreError::invalid_response(
                "sonata-models",
                format!("unsafe filename in SHA256SUMS.txt: '{filename}'"),
            ));
        }
        if !seen.insert(filename.to_string()) {
            return Err(CoreError::invalid_response(
                "sonata-models",
                format!("duplicate filename in SHA256SUMS.txt: '{filename}'"),
            ));
        }
        entries.push((filename.to_string(), digest));
    }
    Ok(entries)
}

/// Validates a staged model file's size and SHA-256 digest and renames it to `final_path`.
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
                    "sonata-models",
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

#[cfg(test)]
mod tests {
    use super::*;
    use crate::auth::cookies::{create_private_file, ensure_private_dir};
    use std::io::Write as _;
    use std::path::PathBuf;
    use std::sync::atomic::{AtomicU64, Ordering};

    static TEST_DIR_SEQ: AtomicU64 = AtomicU64::new(0);

    fn temp_models_dir(prefix: &str) -> PathBuf {
        let seq = TEST_DIR_SEQ.fetch_add(1, Ordering::Relaxed);
        let dir = std::env::temp_dir().join(format!(
            "sonata_models_helper_{prefix}_{}_{}",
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

        let staged_ok = dir.join("sonata_cadence_v1_fp16.onnx.part-test");
        let final_ok = dir.join("sonata_cadence_v1_fp16.onnx");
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

        let staged_bad = dir.join("sonata_motif_v2_fp16.onnx.part-test");
        let final_bad = dir.join("sonata_motif_v2_fp16.onnx");
        {
            let mut f = create_private_file(&staged_bad).expect("create staged bad");
            f.write_all(b"tampered-bytes").expect("write tampered");
            f.sync_all().expect("sync");
        }
        let err = verify_and_commit_staged_model(&staged_bad, &final_bad, &wrong_sha, None)
            .expect_err("sha mismatch must fail");
        assert!(matches!(err, CoreError::InvalidResponse { .. }));
        assert!(!staged_bad.exists());
        assert!(!final_bad.exists());

        #[cfg(unix)]
        {
            let symlink_path = dir.join("symlink.onnx");
            std::os::unix::fs::symlink(&final_ok, &symlink_path).unwrap();
            assert!(ensure_regular_non_symlink(&symlink_path, "test symlink").is_err());
        }

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn parse_sha256sums_validates_format_paths_and_duplicates() {
        let ha = "a".repeat(64);
        let hb = "B".repeat(64);
        let text =
            format!("{ha}  sonata_motif_v2_fp16.onnx\n\n{hb}  sonata_cadence_v1_fp16.onnx\n");
        let parsed = parse_sha256sums(&text).expect("valid SHA256SUMS");
        assert_eq!(
            parsed,
            vec![
                ("sonata_motif_v2_fp16.onnx".to_string(), ha.clone()),
                ("sonata_cadence_v1_fp16.onnx".to_string(), "b".repeat(64)),
            ]
        );
        assert!(parse_sha256sums("short  file.onnx\n").is_err());
        assert!(parse_sha256sums(&format!("{ha}  ../evil.onnx\n")).is_err());
        assert!(parse_sha256sums(&format!("{ha}  dir/file.onnx\n")).is_err());
        assert!(parse_sha256sums(&format!("{ha}  dup.onnx\n{ha}  dup.onnx\n")).is_err());
    }
}
