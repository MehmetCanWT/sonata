//! Automatic Hugging Face model updater for Sonata's open-license ONNX models.
//!
//! Fetches immutable commit SHAs and LFS SHA-256 digests from the Hugging Face Hub API,
//! enforces per-model byte caps while streaming downloads, atomically replaces files via
//! `install_hf_model_bytes`, and never deletes an existing working model on network failure.

use crate::automix::models::verify_file_sha256;
use crate::automix::sonata_models::{
    install_hf_model_bytes, load_hf_models_state, needs_update_check, parse_hf_model_revision,
    parse_hf_tree_entry, save_hf_models_state, validate_hf_repo_id, validate_hf_revision,
    HfRemoteFileInfo, HfUpdateCheckResult, HfUpdateStatus, SonataModelKind,
    HF_MODELS_STATE_SCHEMA_VERSION, HF_UPDATE_CHECK_INTERVAL_SECS,
};
use crate::error::CoreError;
use std::fs;
use std::path::Path;
use std::time::{SystemTime, UNIX_EPOCH};

const MAX_HF_API_RESPONSE_BYTES: usize = 4 * 1024 * 1024;
const HF_HTTPS_PREFIX: &str = "https://huggingface.co/";

fn current_unix_secs() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0)
}

fn validate_hf_https_url(url: &str) -> Result<(), CoreError> {
    if !url.starts_with(HF_HTTPS_PREFIX) {
        return Err(CoreError::invalid_response(
            "hf-updater",
            format!("refusing non-Hugging Face HTTPS URL: {url}"),
        ));
    }
    Ok(())
}

async fn read_response_capped(
    mut response: reqwest::Response,
    max_bytes: usize,
    label: &str,
) -> Result<Vec<u8>, CoreError> {
    let mut buf = Vec::new();
    while let Some(chunk) = response
        .chunk()
        .await
        .map_err(|err| CoreError::from_reqwest("hf-updater", &err))?
    {
        let next_len = buf.len().checked_add(chunk.len()).ok_or_else(|| {
            CoreError::invalid_response("hf-updater", format!("{label} size overflow"))
        })?;
        if next_len > max_bytes {
            return Err(CoreError::invalid_response(
                "hf-updater",
                format!("{label} exceeded maximum allowed size ({max_bytes} bytes)"),
            ));
        }
        buf.extend_from_slice(&chunk);
    }
    Ok(buf)
}

/// Queries the Hugging Face Hub API for the latest commit SHA and LFS SHA-256/size of `kind`.
pub async fn fetch_remote_model_info(
    client: &reqwest::Client,
    kind: SonataModelKind,
) -> Result<HfRemoteFileInfo, CoreError> {
    let spec = kind.spec();
    validate_hf_repo_id(spec.hf_repo)?;

    let model_url = spec.hf_api_model_url();
    let tree_url = spec.hf_api_tree_url();
    validate_hf_https_url(&model_url)?;
    validate_hf_https_url(&tree_url)?;

    let model_resp = client
        .get(&model_url)
        .header(reqwest::header::USER_AGENT, crate::SONATA_REPO_USER_AGENT)
        .send()
        .await
        .map_err(|err| CoreError::from_reqwest("hf-updater", &err))?
        .error_for_status()
        .map_err(|err| CoreError::from_reqwest("hf-updater", &err))?;
    let model_bytes = read_response_capped(
        model_resp,
        MAX_HF_API_RESPONSE_BYTES,
        "HF model metadata response",
    )
    .await?;
    let revision_sha = parse_hf_model_revision(&model_bytes)?;
    validate_hf_revision(&revision_sha)?;

    let tree_resp = client
        .get(&tree_url)
        .header(reqwest::header::USER_AGENT, crate::SONATA_REPO_USER_AGENT)
        .send()
        .await
        .map_err(|err| CoreError::from_reqwest("hf-updater", &err))?
        .error_for_status()
        .map_err(|err| CoreError::from_reqwest("hf-updater", &err))?;
    let tree_bytes =
        read_response_capped(tree_resp, MAX_HF_API_RESPONSE_BYTES, "HF tree response").await?;
    let (sha256, size_bytes) = parse_hf_tree_entry(&tree_bytes, spec.hf_file_path)?;

    Ok(HfRemoteFileInfo {
        repo_id: spec.hf_repo.to_owned(),
        file_path: spec.hf_file_path.to_owned(),
        revision_sha,
        sha256,
        size_bytes,
    })
}

/// Downloads or updates a single open-license Hugging Face ONNX model in `models_dir`.
///
/// Honors `HF_UPDATE_CHECK_INTERVAL_SECS` unless `force` is `true` or the model file is missing.
/// Streams bytes with a strict `spec.max_size_bytes` cap and never deletes a working model on error.
pub async fn download_or_update_model(
    client: &reqwest::Client,
    models_dir: &Path,
    kind: SonataModelKind,
    force: bool,
) -> Result<HfUpdateCheckResult, CoreError> {
    let spec = kind.spec();
    let now_unix = current_unix_secs();
    let mut state = load_hf_models_state(models_dir);
    let installed_state = state
        .models
        .get(spec.kind.as_key())
        .filter(|s| {
            s.repo_id == spec.hf_repo
                && s.file_path == spec.hf_file_path
                && s.filename == spec.filename
        })
        .cloned();
    let dest = models_dir.join(spec.filename);
    let file_present = fs::symlink_metadata(&dest)
        .is_ok_and(|meta| meta.file_type().is_file() && !meta.file_type().is_symlink());

    if !force
        && file_present
        && !needs_update_check(
            installed_state.as_ref(),
            now_unix,
            HF_UPDATE_CHECK_INTERVAL_SECS,
        )
    {
        return Ok(HfUpdateCheckResult {
            kind,
            status: HfUpdateStatus::SkippedCooldown,
            installed_revision: installed_state.as_ref().map(|s| s.revision_sha.clone()),
            remote_revision: None,
            size_bytes: installed_state.as_ref().map_or(0, |s| s.size_bytes),
            message: "skipped update check (within cooldown interval)".to_owned(),
        });
    }

    let remote = fetch_remote_model_info(client, kind).await?;
    if remote.size_bytes > spec.max_size_bytes {
        return Err(CoreError::invalid_response(
            "hf-updater",
            format!(
                "{} remote size {} exceeds cap {}",
                spec.filename, remote.size_bytes, spec.max_size_bytes
            ),
        ));
    }

    let already_matches = file_present
        && installed_state.as_ref().is_some_and(|s| {
            s.sha256.eq_ignore_ascii_case(&remote.sha256)
                && (s.size_bytes == 0 || s.size_bytes == remote.size_bytes)
        })
        && verify_file_sha256(&dest, &remote.sha256).is_ok();

    if already_matches {
        if let Some(entry) = state.models.get_mut(spec.kind.as_key()) {
            entry.last_checked_unix = now_unix;
            entry.revision_sha = remote.revision_sha.clone();
            state.schema_version = HF_MODELS_STATE_SCHEMA_VERSION;
            let _ = save_hf_models_state(models_dir, &state);
        }
        return Ok(HfUpdateCheckResult {
            kind,
            status: HfUpdateStatus::UpToDate,
            installed_revision: Some(remote.revision_sha.clone()),
            remote_revision: Some(remote.revision_sha),
            size_bytes: remote.size_bytes,
            message: "model is up to date".to_owned(),
        });
    }

    let resolve_url = spec.hf_resolve_url(&remote.revision_sha);
    validate_hf_https_url(&resolve_url)?;
    let resp = client
        .get(&resolve_url)
        .header(reqwest::header::USER_AGENT, crate::SONATA_REPO_USER_AGENT)
        .send()
        .await
        .map_err(|err| CoreError::from_reqwest("hf-updater", &err))?
        .error_for_status()
        .map_err(|err| CoreError::from_reqwest("hf-updater", &err))?;

    let download_cap = spec.max_size_bytes.min(if remote.size_bytes > 0 {
        remote.size_bytes
    } else {
        spec.max_size_bytes
    }) as usize;
    let bytes = read_response_capped(resp, download_cap, spec.filename).await?;

    install_hf_model_bytes(models_dir, kind, &remote, &bytes, now_unix)?;
    let status = if file_present {
        HfUpdateStatus::Updated
    } else {
        HfUpdateStatus::Installed
    };
    let message = match status {
        HfUpdateStatus::Updated => format!("updated {} to {}", spec.filename, remote.revision_sha),
        HfUpdateStatus::Installed => {
            format!("installed {} at {}", spec.filename, remote.revision_sha)
        }
        _ => String::new(),
    };
    Ok(HfUpdateCheckResult {
        kind,
        status,
        installed_revision: Some(remote.revision_sha.clone()),
        remote_revision: Some(remote.revision_sha),
        size_bytes: bytes.len() as u64,
        message,
    })
}

/// Checks and syncs all three open-license Hugging Face ONNX models, collecting per-model results.
pub async fn sync_all_hf_models(
    client: &reqwest::Client,
    models_dir: &Path,
    force: bool,
) -> Vec<HfUpdateCheckResult> {
    let mut results = Vec::with_capacity(SonataModelKind::ALL.len());
    for kind in SonataModelKind::ALL {
        match download_or_update_model(client, models_dir, kind, force).await {
            Ok(result) => results.push(result),
            Err(err) => {
                let installed_revision = load_hf_models_state(models_dir)
                    .models
                    .get(kind.as_key())
                    .map(|s| s.revision_sha.clone());
                results.push(HfUpdateCheckResult {
                    kind,
                    status: HfUpdateStatus::Failed,
                    installed_revision,
                    remote_revision: None,
                    size_bytes: 0,
                    message: err.to_string(),
                });
            }
        }
    }
    results
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::automix::sonata_models::{
        HfInstalledModelState, SILERO_VAD_DEFAULT_REVISION, SILERO_VAD_DEFAULT_SHA256,
        SILERO_VAD_DEFAULT_SIZE_BYTES, SILERO_VAD_HF_FILE_PATH, SILERO_VAD_HF_REPO,
        SILERO_VAD_MODEL_FILENAME,
    };
    use std::sync::atomic::{AtomicU64, Ordering};

    static SEQ: AtomicU64 = AtomicU64::new(0);

    fn temp_dir(label: &str) -> std::path::PathBuf {
        let id = SEQ.fetch_add(1, Ordering::Relaxed);
        let dir = std::env::temp_dir().join(format!(
            "sonata_hf_updater_{label}_{}_{}",
            std::process::id(),
            id
        ));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn validates_https_huggingface_urls_only() {
        assert!(validate_hf_https_url("https://huggingface.co/api/models/a/b").is_ok());
        assert!(validate_hf_https_url("http://huggingface.co/api/models/a/b").is_err());
        assert!(validate_hf_https_url("https://evil.example/model.onnx").is_err());
    }

    #[test]
    fn parses_remote_file_info_payloads_end_to_end() {
        let rev = "a1e1e4a99a55e167f4a7dc2df254ae404c2729ec";
        let sha = "1dbbac9e2410debf083d4002f2c2b12b61a42b3cde9b0f6fb27cc9e1b61e7517";
        let model_json = format!(r#"{{"sha":"{rev}"}}"#);
        let tree_json = format!(
            r#"[{{"type":"file","path":"beat_this_small0.onnx","lfs":{{"oid":"{sha}","size":10401066}}}}]"#
        );
        let parsed_rev = parse_hf_model_revision(model_json.as_bytes()).unwrap();
        let (parsed_sha, parsed_size) =
            parse_hf_tree_entry(tree_json.as_bytes(), "beat_this_small0.onnx").unwrap();
        let info = HfRemoteFileInfo {
            repo_id: "jenila-ai/beat-this-small0-onnx".to_owned(),
            file_path: "beat_this_small0.onnx".to_owned(),
            revision_sha: parsed_rev,
            sha256: parsed_sha,
            size_bytes: parsed_size,
        };
        assert_eq!(info.revision_sha, rev);
        assert_eq!(info.sha256, sha);
        assert_eq!(info.size_bytes, 10_401_066);
    }

    #[test]
    fn cooldown_skips_network_call_when_file_and_recent_state_exist() {
        let dir = temp_dir("cooldown");
        let now = current_unix_secs();
        fs::write(dir.join(SILERO_VAD_MODEL_FILENAME), b"present").unwrap();
        let mut state = crate::automix::sonata_models::HfModelsState::default();
        state.models.insert(
            "silero_vad".to_owned(),
            HfInstalledModelState {
                repo_id: SILERO_VAD_HF_REPO.to_owned(),
                file_path: SILERO_VAD_HF_FILE_PATH.to_owned(),
                filename: SILERO_VAD_MODEL_FILENAME.to_owned(),
                revision_sha: SILERO_VAD_DEFAULT_REVISION.to_owned(),
                sha256: SILERO_VAD_DEFAULT_SHA256.to_owned(),
                size_bytes: SILERO_VAD_DEFAULT_SIZE_BYTES,
                installed_at_unix: now - 60,
                last_checked_unix: now - 60,
            },
        );
        save_hf_models_state(&dir, &state).unwrap();

        let client = reqwest::Client::new();
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        let res = rt
            .block_on(download_or_update_model(
                &client,
                &dir,
                SonataModelKind::SileroVad,
                false,
            ))
            .unwrap();
        assert_eq!(res.status, HfUpdateStatus::SkippedCooldown);
        assert_eq!(
            res.installed_revision.as_deref(),
            Some(SILERO_VAD_DEFAULT_REVISION)
        );
        assert_eq!(res.remote_revision, None);

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn needs_update_check_triggers_after_interval() {
        let state = HfInstalledModelState {
            repo_id: SILERO_VAD_HF_REPO.to_owned(),
            file_path: SILERO_VAD_HF_FILE_PATH.to_owned(),
            filename: SILERO_VAD_MODEL_FILENAME.to_owned(),
            revision_sha: SILERO_VAD_DEFAULT_REVISION.to_owned(),
            sha256: SILERO_VAD_DEFAULT_SHA256.to_owned(),
            size_bytes: SILERO_VAD_DEFAULT_SIZE_BYTES,
            installed_at_unix: 100,
            last_checked_unix: 100,
        };
        assert!(!needs_update_check(
            Some(&state),
            100 + HF_UPDATE_CHECK_INTERVAL_SECS - 1,
            HF_UPDATE_CHECK_INTERVAL_SECS
        ));
        assert!(needs_update_check(
            Some(&state),
            100 + HF_UPDATE_CHECK_INTERVAL_SECS,
            HF_UPDATE_CHECK_INTERVAL_SECS
        ));
    }
}
