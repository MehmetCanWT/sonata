//! Native Deezer authentication via ARL cookie (`deezer.getUserData`).
//!
//! Persists the validated `DeezerSession` atomically (`0o600`) to `CorePaths::deezer_session_path()`.

use super::{deezer_id_str, DeezerClient};
use crate::auth::write_private_file_atomic;
use crate::error::CoreError;
use crate::paths::CorePaths;
use crate::providers::catalog::AccountProfile;
use anyhow::{anyhow, Result};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::fs;

/// Persisted Deezer session (`0o600` JSON at `CorePaths::deezer_session_path()`).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct DeezerSession {
    pub arl: String,
    pub user_id: String,
    pub display_name: String,
    #[serde(default)]
    pub email: Option<String>,
    #[serde(default)]
    pub avatar_url: Option<String>,
    #[serde(default)]
    pub subscription_label: Option<String>,
    #[serde(default)]
    pub license_token: String,
    #[serde(default)]
    pub can_stream_lossless: bool,
    #[serde(default)]
    pub can_stream_hq: bool,
    #[serde(default)]
    pub country: String,
    #[serde(default)]
    pub favorites_playlist_id: Option<String>,
}

impl DeezerSession {
    pub fn load(paths: &CorePaths) -> Option<Self> {
        let bytes = fs::read(paths.deezer_session_path()).ok()?;
        let parsed: Self = serde_json::from_slice(&bytes).ok()?;
        (!parsed.arl.trim().is_empty() && !parsed.user_id.trim().is_empty()).then_some(parsed)
    }

    pub fn save(&self, paths: &CorePaths) -> std::io::Result<()> {
        let bytes = serde_json::to_vec(self).map_err(std::io::Error::other)?;
        write_private_file_atomic(&paths.deezer_session_path(), &bytes)
    }

    pub fn clear(paths: &CorePaths) -> std::io::Result<()> {
        match fs::remove_file(paths.deezer_session_path()) {
            Ok(()) => Ok(()),
            Err(err) if err.kind() == std::io::ErrorKind::NotFound => Ok(()),
            Err(err) => Err(err),
        }
    }

    pub fn to_account_profile(&self) -> AccountProfile {
        let name = if self.display_name.trim().is_empty() {
            format!("Deezer User {}", self.user_id)
        } else {
            self.display_name.clone()
        };
        AccountProfile {
            name,
            email: self.email.clone(),
            handle: self.subscription_label.clone().or_else(|| {
                (!self.user_id.trim().is_empty()).then(|| format!("@{}", self.user_id))
            }),
            avatar_url: self.avatar_url.clone(),
        }
    }
}

impl DeezerClient {
    /// Validates a Deezer `arl` cookie against `deezer.getUserData` and persists the session.
    pub async fn sign_in_with_arl(&self, raw_arl: &str) -> Result<AccountProfile> {
        let arl =
            extract_arl_value(raw_arl).ok_or_else(|| anyhow!("Deezer ARL token is required"))?;
        let (session, _) = self.fetch_user_data_with_arl(&arl).await?;
        Ok(session.to_account_profile())
    }

    /// Fetches the signed-in Deezer account profile, refreshing session metadata from `deezer.getUserData`.
    pub async fn fetch_account_profile(&self) -> Result<AccountProfile> {
        let session = self.require_session().await?;
        match self.fetch_user_data_with_arl(&session.arl).await {
            Ok((refreshed, _)) => Ok(refreshed.to_account_profile()),
            Err(_) => Ok(session.to_account_profile()),
        }
    }
}

/// Normalizes either a bare ARL token or a full cookie string containing `arl=...`.
pub fn extract_arl_value(raw: &str) -> Option<String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    if trimmed.contains('=') {
        for part in trimmed.split(';') {
            let p = part.trim();
            if let Some(val) = p.strip_prefix("arl=") {
                let clean = val.trim().trim_matches('"');
                if !clean.is_empty() {
                    return Some(clean.to_string());
                }
            }
        }
    }
    let clean = trimmed.trim_matches('"').trim();
    (!clean.is_empty()).then(|| clean.to_string())
}

pub(crate) fn parse_session_from_user_data(arl: &str, results: &Value) -> Result<DeezerSession> {
    let user = results.get("USER").unwrap_or(&Value::Null);
    let user_id = user
        .get("USER_ID")
        .and_then(deezer_id_str)
        .ok_or_else(|| CoreError::auth_required("Invalid or expired Deezer ARL session"))?;

    let display_name = user
        .get("BLOG_NAME")
        .or_else(|| user.get("FIRSTNAME"))
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .unwrap_or("Deezer")
        .to_string();

    let email = user
        .get("EMAIL")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string);

    let avatar_url = user
        .get("USER_PICTURE")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty() && *s != "0")
        .map(|pic| {
            format!("https://e-cdns-images.dzcdn.net/images/user/{pic}/250x250-000000-80-0-0.jpg")
        });

    let options = user.get("OPTIONS").unwrap_or(&Value::Null);
    let license_token = options
        .get("license_token")
        .and_then(Value::as_str)
        .unwrap_or_default()
        .trim()
        .to_string();
    let can_stream_lossless = options
        .get("web_lossless")
        .and_then(Value::as_bool)
        .unwrap_or(false)
        || options
            .get("mobile_lossless")
            .and_then(Value::as_bool)
            .unwrap_or(false)
        || options
            .pointer("/web_sound_quality/lossless")
            .and_then(Value::as_bool)
            .unwrap_or(false)
        || options
            .pointer("/mobile_sound_quality/lossless")
            .and_then(Value::as_bool)
            .unwrap_or(false);
    let can_stream_hq = options
        .get("web_hq")
        .and_then(Value::as_bool)
        .unwrap_or(false)
        || options
            .get("mobile_hq")
            .and_then(Value::as_bool)
            .unwrap_or(false)
        || options
            .pointer("/web_sound_quality/high")
            .and_then(Value::as_bool)
            .unwrap_or(false)
        || options
            .pointer("/mobile_sound_quality/high")
            .and_then(Value::as_bool)
            .unwrap_or(false);

    let subscription_label = results
        .get("OFFER_NAME")
        .or_else(|| results.pointer("/OFFER/NAME"))
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string)
        .or_else(|| {
            if can_stream_lossless {
                Some("Deezer HiFi".to_string())
            } else if can_stream_hq {
                Some("Deezer Premium".to_string())
            } else {
                Some("Deezer Free".to_string())
            }
        });

    let country = results
        .get("COUNTRY")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .unwrap_or("US")
        .to_string();

    let favorites_playlist_id = user.get("LOVEDTRACKS_ID").and_then(deezer_id_str);

    Ok(DeezerSession {
        arl: arl.to_string(),
        user_id,
        display_name,
        email,
        avatar_url,
        subscription_label,
        license_token,
        can_stream_lossless,
        can_stream_hq,
        country,
        favorites_playlist_id,
    })
}
