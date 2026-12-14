//! Native Qobuz authentication: email/username + MD5 password login and WebView/SSO token login.
//!
//! Passwords are NEVER persisted or logged; only the resulting `user_auth_token` and discovered
//! `(app_id, app_secret)` are written atomically (`0o600`) to `CorePaths::qobuz_session_path()`.

use super::signing::{compute_request_sig, discover_web_bundle_credentials, md5_hex};
use super::{now_unix_secs, parse_qobuz_json_response, qobuz_id_str, QobuzClient, QOBUZ_API_BASE};
use crate::auth::write_private_file_atomic;
use crate::error::CoreError;
use crate::paths::CorePaths;
use crate::providers::catalog::AccountProfile;
use anyhow::{anyhow, Result};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::fs;

const PROBE_TRACK_ID: &str = "19512574";

/// Persisted Qobuz session (`0o600` JSON at `CorePaths::qobuz_session_path()`).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct QobuzSession {
    pub user_auth_token: String,
    pub user_id: String,
    pub display_name: String,
    #[serde(default)]
    pub email: Option<String>,
    #[serde(default)]
    pub avatar_url: Option<String>,
    #[serde(default)]
    pub subscription_label: Option<String>,
    pub app_id: String,
    #[serde(default)]
    pub app_secret: Option<String>,
}

impl QobuzSession {
    pub fn load(paths: &CorePaths) -> Option<Self> {
        let bytes = fs::read(paths.qobuz_session_path()).ok()?;
        let parsed: Self = serde_json::from_slice(&bytes).ok()?;
        (!parsed.user_auth_token.trim().is_empty() && !parsed.app_id.trim().is_empty())
            .then_some(parsed)
    }

    pub fn save(&self, paths: &CorePaths) -> std::io::Result<()> {
        let bytes = serde_json::to_vec(self).map_err(std::io::Error::other)?;
        write_private_file_atomic(&paths.qobuz_session_path(), &bytes)
    }

    pub fn clear(paths: &CorePaths) -> std::io::Result<()> {
        match fs::remove_file(paths.qobuz_session_path()) {
            Ok(()) => Ok(()),
            Err(err) if err.kind() == std::io::ErrorKind::NotFound => Ok(()),
            Err(err) => Err(err),
        }
    }

    pub fn to_account_profile(&self) -> AccountProfile {
        let name = if self.display_name.trim().is_empty() {
            format!("Qobuz User {}", self.user_id)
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

impl QobuzClient {
    /// Signs in directly with Qobuz email/username and plaintext password (hashed to MD5 in transit; never persisted).
    pub async fn sign_in_with_credentials(
        &self,
        email_or_username: &str,
        password: &str,
    ) -> Result<AccountProfile> {
        let identifier = email_or_username.trim();
        if identifier.is_empty() || password.is_empty() {
            return Err(anyhow!("Email/username and password are required"));
        }

        let bundle = discover_web_bundle_credentials(&self.http).await?;
        let password_md5 = md5_hex(password.as_bytes());
        let id_field = if identifier.contains('@') {
            "email"
        } else {
            "username"
        };
        let form = [
            (id_field, identifier.to_string()),
            ("password", password_md5),
            ("app_id", bundle.app_id.clone()),
        ];

        let resp = self
            .http
            .post(format!("{QOBUZ_API_BASE}/user/login"))
            .header("X-App-Id", &bundle.app_id)
            .form(&form)
            .send()
            .await
            .map_err(|err| CoreError::from_reqwest("qobuz", &err))?;
        let data = parse_qobuz_json_response(resp, "user/login").await?;

        let user_auth_token = data
            .get("user_auth_token")
            .and_then(Value::as_str)
            .filter(|s| !s.trim().is_empty())
            .ok_or_else(|| anyhow!("Qobuz login did not return a user_auth_token"))?
            .to_string();

        let working_secret = self
            .resolve_working_secret(&bundle.app_id, &user_auth_token, &bundle.candidate_secrets)
            .await;

        let session =
            build_session_from_login_json(&data, user_auth_token, bundle.app_id, working_secret);
        self.persist_and_activate_session(session).await
    }

    /// Signs in using an existing `user_auth_token` (e.g., captured from `play.qobuz.com` Google/Apple SSO login).
    pub async fn sign_in_with_token(&self, user_auth_token: &str) -> Result<AccountProfile> {
        let token = user_auth_token.trim();
        if token.is_empty() {
            return Err(anyhow!("Qobuz user_auth_token is required"));
        }
        let bundle = discover_web_bundle_credentials(&self.http).await?;
        let resp = self
            .http
            .get(format!("{QOBUZ_API_BASE}/user/get"))
            .header("X-App-Id", &bundle.app_id)
            .header("X-User-Auth-Token", token)
            .send()
            .await
            .map_err(|err| CoreError::from_reqwest("qobuz", &err))?;
        let user_json = parse_qobuz_json_response(resp, "user/get").await?;

        let working_secret = self
            .resolve_working_secret(&bundle.app_id, token, &bundle.candidate_secrets)
            .await;

        let wrapped = serde_json::json!({ "user": user_json });
        let session = build_session_from_login_json(
            &wrapped,
            token.to_string(),
            bundle.app_id,
            working_secret,
        );
        self.persist_and_activate_session(session).await
    }

    async fn resolve_working_secret(
        &self,
        app_id: &str,
        token: &str,
        candidates: &[String],
    ) -> Option<String> {
        for secret in candidates {
            let ts = now_unix_secs();
            let params = [
                ("format_id", "5"),
                ("intent", "stream"),
                ("track_id", PROBE_TRACK_ID),
            ];
            let sig = compute_request_sig("track/getFileUrl", &params, ts, secret);
            let resp = self
                .http
                .get(format!("{QOBUZ_API_BASE}/track/getFileUrl"))
                .header("X-App-Id", app_id)
                .header("X-User-Auth-Token", token)
                .query(&[
                    ("track_id", PROBE_TRACK_ID),
                    ("format_id", "5"),
                    ("intent", "stream"),
                    ("request_ts", &ts.to_string()),
                    ("request_sig", &sig),
                ])
                .send()
                .await;
            if let Ok(r) = resp {
                if r.status().is_success() {
                    return Some(secret.clone());
                }
            }
        }
        candidates.first().cloned()
    }

    async fn persist_and_activate_session(&self, session: QobuzSession) -> Result<AccountProfile> {
        let paths = self.paths.clone();
        let to_save = session.clone();
        tokio::task::spawn_blocking(move || to_save.save(&paths))
            .await
            .map_err(|err| anyhow!("Qobuz session save task failed: {err}"))??;
        let profile = session.to_account_profile();
        *self.session.write().await = Some(session);
        Ok(profile)
    }

    /// Fetches the signed-in Qobuz user's profile and refreshes local session display metadata.
    pub async fn fetch_account_profile(&self) -> Result<AccountProfile> {
        let session = self.require_session().await?;
        let Ok(user_json) = self.get_json("user/get", &[]).await else {
            return Ok(session.to_account_profile());
        };
        let wrapped = serde_json::json!({ "user": user_json });
        let updated = build_session_from_login_json(
            &wrapped,
            session.user_auth_token.clone(),
            session.app_id.clone(),
            session.app_secret.clone(),
        );
        self.persist_and_activate_session(updated).await
    }
}

pub(crate) fn build_session_from_login_json(
    data: &Value,
    user_auth_token: String,
    app_id: String,
    app_secret: Option<String>,
) -> QobuzSession {
    let user = data.get("user").unwrap_or(data);
    let user_id = user.get("id").and_then(qobuz_id_str).unwrap_or_default();
    let display_name = user
        .get("display_name")
        .or_else(|| user.get("login"))
        .or_else(|| user.get("firstname"))
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .unwrap_or("Qobuz Listener")
        .to_string();
    let email = user
        .get("email")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string);
    let avatar_url = user
        .get("avatar")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string);
    let subscription_label = user
        .pointer("/credential/label")
        .or_else(|| user.pointer("/subscription/offer"))
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string);
    QobuzSession {
        user_auth_token,
        user_id,
        display_name,
        email,
        avatar_url,
        subscription_label,
        app_id,
        app_secret,
    }
}
