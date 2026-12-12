//! Registry fetching, SHA-256 verification, and safe `.sflx` ZIP extraction.

use crate::extensions::manifest::{
    validate_extension_id, ExtensionManifest, RegistryDocument, RegistryExtensionEntry,
};
use crate::paths::CorePaths;
use crate::providers::{read_response_bytes_limited, read_response_json_limited};
use anyhow::{bail, Context, Result};
use reqwest::Client;
use sha2::{Digest, Sha256};
use std::fs;
use std::io::{Cursor, Read};
use std::path::Path;
use zip::ZipArchive;

const MAX_REGISTRY_BYTES: usize = 2 * 1024 * 1024;
const MAX_SFLX_ARCHIVE_BYTES: usize = 20 * 1024 * 1024;
const MAX_SFLX_UNCOMPRESSED_BYTES: u64 = 32 * 1024 * 1024;
const MAX_SFLX_ENTRY_COUNT: usize = 128;

/// Validates that a registry or download URL uses HTTPS (no embedded credentials).
pub fn validate_https_url(raw: &str) -> Result<reqwest::Url> {
    let trimmed = raw.trim();
    let parsed = reqwest::Url::parse(trimmed).with_context(|| format!("invalid URL: {trimmed}"))?;
    if parsed.scheme() != "https" {
        bail!("extension registry and package URLs must use https://");
    }
    if !parsed.username().is_empty() || parsed.password().is_some() {
        bail!("URL must not contain embedded credentials");
    }
    if parsed.host_str().is_none() {
        bail!("URL missing host");
    }
    Ok(parsed)
}

/// Fetches and parses a remote `registry.json`, filtering out non-JS runtimes (e.g. Python).
pub async fn fetch_registry_catalog(http: &Client, registry_url: &str) -> Result<RegistryDocument> {
    let url = validate_https_url(registry_url)?;
    let resp = http
        .get(url)
        .header(reqwest::header::ACCEPT, "application/json")
        .send()
        .await
        .context("fetch extension registry")?;
    if !resp.status().is_success() {
        bail!("registry returned HTTP {}", resp.status().as_u16());
    }
    let mut doc: RegistryDocument =
        read_response_json_limited(resp, MAX_REGISTRY_BYTES, "ext-registry").await?;
    doc.extensions.retain(RegistryExtensionEntry::is_js_runtime);
    Ok(doc)
}

/// Downloads an `.sflx` package from a registry entry, verifies SHA-256, and installs it.
pub async fn install_from_registry_entry(
    http: &Client,
    paths: &CorePaths,
    entry: &RegistryExtensionEntry,
) -> Result<(ExtensionManifest, String)> {
    if !entry.is_js_runtime() {
        bail!(
            "extension '{}' requires unsupported runtime '{:?}'",
            entry.id,
            entry.runtime
        );
    }
    let url = validate_https_url(&entry.download_url)?;
    let resp = http
        .get(url)
        .send()
        .await
        .with_context(|| format!("download extension '{}'", entry.id))?;
    if !resp.status().is_success() {
        bail!(
            "extension '{}' download returned HTTP {}",
            entry.id,
            resp.status().as_u16()
        );
    }
    let bytes = read_response_bytes_limited(resp, MAX_SFLX_ARCHIVE_BYTES, "ext-package").await?;
    let expected = entry.sha256.trim();
    let expected_opt = (!expected.is_empty()).then_some(expected);
    install_from_sflx_bytes(paths, &bytes, expected_opt)
}

/// Verifies (optional) SHA-256 digest and safely extracts an `.sflx` ZIP archive into `CorePaths::extensions_dir()`.
pub fn install_from_sflx_bytes(
    paths: &CorePaths,
    bytes: &[u8],
    expected_sha256: Option<&str>,
) -> Result<(ExtensionManifest, String)> {
    if bytes.len() > MAX_SFLX_ARCHIVE_BYTES {
        bail!("extension package exceeds {MAX_SFLX_ARCHIVE_BYTES}-byte limit");
    }
    let digest = hex_sha256(bytes);
    if let Some(expected) = expected_sha256 {
        if !digest.eq_ignore_ascii_case(expected.trim()) {
            bail!(
                "SHA-256 checksum mismatch: expected {}, got {}",
                expected.trim(),
                digest
            );
        }
    }

    let cursor = Cursor::new(bytes);
    let mut archive = ZipArchive::new(cursor).context("open .sflx ZIP archive")?;
    if archive.len() > MAX_SFLX_ENTRY_COUNT {
        bail!("extension archive has too many files ({})", archive.len());
    }

    // First pass: validate entries and read manifest.json + verify index.js exists.
    let mut manifest_raw = None;
    let mut has_index_js = false;
    let mut total_uncompressed: u64 = 0;

    for i in 0..archive.len() {
        let mut entry = archive.by_index(i).context("read .sflx zip entry")?;
        if entry.is_dir() {
            continue;
        }
        let enclosed = entry
            .enclosed_name()
            .ok_or_else(|| anyhow::anyhow!("unsafe path in .sflx archive: {:?}", entry.name()))?;
        if entry.is_symlink() {
            bail!(
                "symlinks are forbidden in .sflx archives: {:?}",
                entry.name()
            );
        }
        total_uncompressed = total_uncompressed
            .checked_add(entry.size())
            .ok_or_else(|| anyhow::anyhow!("archive size overflow"))?;
        if total_uncompressed > MAX_SFLX_UNCOMPRESSED_BYTES {
            bail!("uncompressed .sflx archive exceeds size limit");
        }
        if enclosed == Path::new("manifest.json") {
            let mut buf = String::new();
            entry
                .read_to_string(&mut buf)
                .context("read manifest.json")?;
            manifest_raw = Some(buf);
        } else if enclosed == Path::new("index.js") {
            has_index_js = true;
        }
    }

    let manifest_str =
        manifest_raw.ok_or_else(|| anyhow::anyhow!(".sflx missing manifest.json"))?;
    if !has_index_js {
        bail!(".sflx missing index.js");
    }
    let manifest: ExtensionManifest =
        serde_json::from_str(&manifest_str).context("parse manifest.json")?;
    manifest.validate()?;

    let ext_root = paths.extensions_dir();
    fs::create_dir_all(&ext_root).context("create extensions dir")?;
    let target_dir = ext_root.join(&manifest.name);
    let staging_dir = ext_root.join(format!(".{}.staging", manifest.name));
    if staging_dir.exists() {
        let _ = fs::remove_dir_all(&staging_dir);
    }
    fs::create_dir_all(&staging_dir).context("create extension staging dir")?;

    // Second pass: extract files into staging dir with strict byte counting.
    let mut extracted_bytes: u64 = 0;
    for i in 0..archive.len() {
        let mut entry = archive.by_index(i).context("extract .sflx zip entry")?;
        if entry.is_dir() {
            continue;
        }
        let enclosed = entry
            .enclosed_name()
            .ok_or_else(|| anyhow::anyhow!("unsafe path in .sflx archive"))?
            .to_path_buf();
        let dest = staging_dir.join(&enclosed);
        if let Some(parent) = dest.parent() {
            fs::create_dir_all(parent)?;
        }
        let mut content = Vec::with_capacity(entry.size().min(1024 * 1024) as usize);
        entry
            .by_ref()
            .take(MAX_SFLX_UNCOMPRESSED_BYTES.saturating_sub(extracted_bytes) + 1)
            .read_to_end(&mut content)?;
        extracted_bytes = extracted_bytes.saturating_add(content.len() as u64);
        if extracted_bytes > MAX_SFLX_UNCOMPRESSED_BYTES {
            let _ = fs::remove_dir_all(&staging_dir);
            bail!("uncompressed .sflx archive exceeded byte limit during extraction");
        }
        fs::write(&dest, &content)?;
    }

    if target_dir.exists() {
        fs::remove_dir_all(&target_dir).context("replace existing extension dir")?;
    }
    fs::rename(&staging_dir, &target_dir).context("commit installed extension dir")?;

    Ok((manifest, digest))
}

/// Removes an installed extension's package directory and sandboxed cache directory.
pub fn uninstall_package(paths: &CorePaths, ext_id: &str) -> Result<()> {
    validate_extension_id(ext_id)?;
    let pkg_dir = paths.extensions_dir().join(ext_id);
    if pkg_dir.exists() {
        fs::remove_dir_all(&pkg_dir).context("remove extension directory")?;
    }
    let cache_dir = paths.extensions_cache_dir().join(ext_id);
    if cache_dir.exists() {
        fs::remove_dir_all(&cache_dir).context("remove extension cache directory")?;
    }
    Ok(())
}

pub fn hex_sha256(bytes: &[u8]) -> String {
    let mut hasher = Sha256::new();
    hasher.update(bytes);
    let digest = hasher.finalize();
    let mut out = String::with_capacity(64);
    for byte in digest {
        use std::fmt::Write as _;
        let _ = write!(&mut out, "{byte:02x}");
    }
    out
}
