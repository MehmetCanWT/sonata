//! Native Tidal OAuth2 authentication: Authorization Code + PKCE (S256) and Device Authorization Grant.
//!
//! Persists tokens privately (`0o600` atomic write) to `CorePaths::tidal_session_path()` and
//! transparently refreshes expired access tokens under a single-flight `Mutex`.

use super::{
    json_id_string, parse_tidal_json_response, tidal_image_url, TidalClient, TIDAL_AUTH_BASE,
    TIDAL_LOGIN_AUTHORIZE_URL, TIDAL_PKCE_REDIRECT_URI,
};
use crate::auth::write_private_file_atomic;
use crate::error::CoreError;
use crate::paths::CorePaths;
use crate::providers::catalog::AccountProfile;
use crate::providers::read_response_bytes_limited;
use anyhow::{anyhow, Result};
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use base64::Engine as _;
use serde::{Deserialize, Serialize};
use serde_json::Value;
use sha2::{Digest, Sha256};
use std::fs;
use std::time::{SystemTime, UNIX_EPOCH};

const REFRESH_LEEWAY_SECS: u64 = 120;

/// Persisted Tidal OAuth2 session (`0o600` JSON at `CorePaths::tidal_session_path()`).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct TidalSession {
    pub access_token: String,
    pub refresh_token: Option<String>,
    pub expires_at_unix: u64,
    pub user_id: String,
    pub country_code: String,
    pub username: String,
    #[serde(default)]
    pub email: Option<String>,
    #[serde(default)]
    pub avatar_url: Option<String>,
    pub client_id: String,
    #[serde(default)]
    pub client_secret: Option<String>,
}

impl TidalSession {
    pub fn load(paths: &CorePaths) -> Option<Self> {
        let bytes = fs::read(paths.tidal_session_path()).ok()?;
        let parsed: Self = serde_json::from_slice(&bytes).ok()?;
        (!parsed.access_token.trim().is_empty()).then_some(parsed)
    }

    pub fn save(&self, paths: &CorePaths) -> std::io::Result<()> {
        let bytes = serde_json::to_vec(self).map_err(std::io::Error::other)?;
        write_private_file_atomic(&paths.tidal_session_path(), &bytes)
    }

    pub fn clear(paths: &CorePaths) -> std::io::Result<()> {
        match fs::remove_file(paths.tidal_session_path()) {
            Ok(()) => Ok(()),
            Err(err) if err.kind() == std::io::ErrorKind::NotFound => Ok(()),
            Err(err) => Err(err),
        }
    }

    pub fn is_expired(&self, now_unix: u64) -> bool {
        self.expires_at_unix > 0
            && now_unix.saturating_add(REFRESH_LEEWAY_SECS) >= self.expires_at_unix
    }

    pub fn country_code_or_default(&self) -> &str {
        let cc = self.country_code.trim();
        if cc.len() == 2 {
            cc
        } else {
            "US"
        }
    }

    pub fn to_account_profile(&self) -> AccountProfile {
        let name = if self.username.trim().is_empty() {
            format!("Tidal User {}", self.user_id)
        } else {
            self.username.clone()
        };
        AccountProfile {
            name,
            email: self.email.clone(),
            handle: (!self.user_id.trim().is_empty()).then(|| format!("@{}", self.user_id)),
            avatar_url: self.avatar_url.clone(),
        }
    }
}

/// Active Tidal OAuth2 Device Authorization Grant session awaiting user confirmation.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct TidalDeviceAuthSession {
    pub device_code: String,
    pub user_code: String,
    pub verification_uri: String,
    pub verification_uri_complete: String,
    pub expires_in_secs: u64,
    pub interval_secs: u64,
}

/// Result of one Device Authorization Grant token poll.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum TidalDeviceAuthPollOutcome {
    Pending,
    SlowDown,
    Expired,
    Authorized(AccountProfile),
}

/// Start payload for Tidal OAuth2 Authorization Code + PKCE (S256) WebView login.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct TidalPkceAuthStart {
    pub authorize_url: String,
    pub code_verifier: String,
    pub redirect_uri: String,
    pub client_unique_key: String,
}

fn now_unix_secs() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_or(0, |d| d.as_secs())
}

/// Generates a cryptographically random PKCE `(code_verifier, code_challenge_s256)` pair.
pub fn generate_pkce_pair() -> Result<(String, String)> {
    let mut raw = [0u8; 32];
    getrandom::fill(&mut raw).map_err(|err| anyhow!("CSPRNG failed for PKCE verifier: {err}"))?;
    let verifier = URL_SAFE_NO_PAD.encode(raw);
    let challenge = compute_pkce_challenge(&verifier);
    Ok((verifier, challenge))
}

/// Computes RFC 7636 S256 `code_challenge = BASE64URL(SHA256(verifier))`.
pub fn compute_pkce_challenge(verifier: &str) -> String {
    let digest = Sha256::digest(verifier.as_bytes());
    URL_SAFE_NO_PAD.encode(digest)
}

fn generate_hex_key() -> Result<String> {
    let mut raw = [0u8; 8];
    getrandom::fill(&mut raw).map_err(|err| anyhow!("CSPRNG failed for client key: {err}"))?;
    Ok(raw.iter().map(|b| format!("{b:02x}")).collect())
}

/// Extracts the OAuth2 `code` parameter from either a full redirect URL or a raw authorization code.
pub fn extract_oauth_code(redirect_url_or_code: &str) -> Option<String> {
    let trimmed = redirect_url_or_code.trim();
    if trimmed.is_empty() {
        return None;
    }
    if let Some((_, query)) = trimmed.split_once('?') {
        let query_no_frag = query.split('#').next().unwrap_or(query);
        for pair in query_no_frag.split('&') {
            if let Some((k, v)) = pair.split_once('=') {
                if k == "code" {
                    let decoded = urlencoding::decode(v).ok()?;
                    let clean = decoded.trim();
                    return (!clean.is_empty()).then(|| clean.to_string());
                }
            }
        }
        return None;
    }
    (!trimmed.contains("://") && !trimmed.contains(char::is_whitespace))
        .then(|| trimmed.to_string())
}

impl TidalClient {
    /// Builds a Tidal OAuth2 Authorization Code + PKCE (S256) login URL for Android WebView.
    pub fn start_pkce_auth(&self) -> Result<TidalPkceAuthStart> {
        let (code_verifier, code_challenge) = generate_pkce_pair()?;
        let client_unique_key = generate_hex_key()?;
        let authorize_url = format!(
            "{TIDAL_LOGIN_AUTHORIZE_URL}?response_type=code&redirect_uri={}&lang=en&appMode=android&client_id={}&client_unique_key={}&code_challenge={}&code_challenge_method=S256&restrict_signup=true",
            urlencoding::encode(TIDAL_PKCE_REDIRECT_URI),
            urlencoding::encode(&self.config.pkce_client_id),
            urlencoding::encode(&client_unique_key),
            urlencoding::encode(&code_challenge),
        );
        Ok(TidalPkceAuthStart {
            authorize_url,
            code_verifier,
            redirect_uri: TIDAL_PKCE_REDIRECT_URI.to_string(),
            client_unique_key,
        })
    }

    /// Exchanges the PKCE authorization code from WebView redirect for an authenticated Tidal session.
    pub async fn complete_pkce_auth(
        &self,
        redirect_url_or_code: &str,
        code_verifier: &str,
        client_unique_key: &str,
    ) -> Result<AccountProfile> {
        let code = extract_oauth_code(redirect_url_or_code)
            .ok_or_else(|| anyhow!("Missing authorization code in Tidal redirect URL"))?;
        let verifier = code_verifier.trim();
        if verifier.is_empty() {
            return Err(anyhow!("Missing PKCE code_verifier"));
        }
        let form = [
            ("grant_type", "authorization_code".to_string()),
            ("client_id", self.config.pkce_client_id.clone()),
            ("code", code),
            ("redirect_uri", TIDAL_PKCE_REDIRECT_URI.to_string()),
            ("code_verifier", verifier.to_string()),
            ("scope", "r_usr+w_usr+w_sub".to_string()),
            ("client_unique_key", client_unique_key.trim().to_string()),
        ];
        let resp = self
            .http
            .post(format!("{TIDAL_AUTH_BASE}/token"))
            .form(&form)
            .send()
            .await
            .map_err(|err| CoreError::from_reqwest("tidal", &err))?;
        let data = parse_tidal_json_response(resp, "oauth2/token").await?;
        let session = self
            .finalize_token_response(&data, self.config.pkce_client_id.clone(), None)
            .await?;
        Ok(session.to_account_profile())
    }

    /// Initiates Tidal OAuth2 Device Authorization Grant (one-tap browser link + short user code).
    pub async fn start_device_auth(&self) -> Result<TidalDeviceAuthSession> {
        let form = [
            ("client_id", self.config.device_client_id.clone()),
            ("scope", "r_usr+w_usr+w_sub".to_string()),
        ];
        let resp = self
            .http
            .post(format!("{TIDAL_AUTH_BASE}/device_authorization"))
            .form(&form)
            .send()
            .await
            .map_err(|err| CoreError::from_reqwest("tidal", &err))?;
        let data = parse_tidal_json_response(resp, "oauth2/device_authorization").await?;
        let device_code = data
            .get("deviceCode")
            .and_then(Value::as_str)
            .ok_or_else(|| anyhow!("Tidal device_authorization missing deviceCode"))?
            .to_string();
        let user_code = data
            .get("userCode")
            .and_then(Value::as_str)
            .ok_or_else(|| anyhow!("Tidal device_authorization missing userCode"))?
            .to_string();
        let verification_uri = data
            .get("verificationUri")
            .and_then(Value::as_str)
            .unwrap_or("https://link.tidal.com")
            .to_string();
        let verification_uri_complete = data
            .get("verificationUriComplete")
            .and_then(Value::as_str)
            .map(|u| {
                if u.starts_with("http://") || u.starts_with("https://") {
                    u.to_string()
                } else {
                    format!("https://{u}")
                }
            })
            .unwrap_or_else(|| format!("https://link.tidal.com/{user_code}"));
        let expires_in_secs = data.get("expiresIn").and_then(Value::as_u64).unwrap_or(300);
        let interval_secs = data.get("interval").and_then(Value::as_u64).unwrap_or(2);
        Ok(TidalDeviceAuthSession {
            device_code,
            user_code,
            verification_uri,
            verification_uri_complete,
            expires_in_secs,
            interval_secs,
        })
    }

    /// Polls Tidal's OAuth2 token endpoint once for a pending Device Authorization Grant.
    pub async fn poll_device_auth(&self, device_code: &str) -> Result<TidalDeviceAuthPollOutcome> {
        let form = [
            ("client_id", self.config.device_client_id.clone()),
            (
                "grant_type",
                "urn:ietf:params:oauth:grant-type:device_code".to_string(),
            ),
            ("device_code", device_code.trim().to_string()),
            ("scope", "r_usr+w_usr+w_sub".to_string()),
        ];
        let resp = self
            .http
            .post(format!("{TIDAL_AUTH_BASE}/token"))
            .basic_auth(
                &self.config.device_client_id,
                Some(&self.config.device_client_secret),
            )
            .form(&form)
            .send()
            .await
            .map_err(|err| CoreError::from_reqwest("tidal", &err))?;
        let status = resp.status();
        let bytes = read_response_bytes_limited(resp, 64 * 1024, "tidal").await?;
        let data: Value = serde_json::from_slice(&bytes).unwrap_or(Value::Null);
        if !status.is_success() {
            let sub_status = data.get("sub_status").and_then(Value::as_u64);
            let error_code = data
                .get("error")
                .and_then(Value::as_str)
                .unwrap_or_default();
            return match (error_code, sub_status) {
                ("authorization_pending", _) | (_, Some(1002)) => {
                    Ok(TidalDeviceAuthPollOutcome::Pending)
                }
                ("slow_down", _) => Ok(TidalDeviceAuthPollOutcome::SlowDown),
                ("expired_token", _) | (_, Some(1003)) => Ok(TidalDeviceAuthPollOutcome::Expired),
                _ => Err(anyhow!(
                    "Tidal device auth poll failed ({status}): {}",
                    data.get("error_description")
                        .and_then(Value::as_str)
                        .unwrap_or(error_code)
                )),
            };
        }
        let session = self
            .finalize_token_response(
                &data,
                self.config.device_client_id.clone(),
                Some(self.config.device_client_secret.clone()),
            )
            .await?;
        Ok(TidalDeviceAuthPollOutcome::Authorized(
            session.to_account_profile(),
        ))
    }

    async fn finalize_token_response(
        &self,
        data: &Value,
        client_id: String,
        client_secret: Option<String>,
    ) -> Result<TidalSession> {
        let access_token = data
            .get("access_token")
            .and_then(Value::as_str)
            .filter(|s| !s.trim().is_empty())
            .ok_or_else(|| anyhow!("Tidal token response missing access_token"))?
            .to_string();
        let refresh_token = data
            .get("refresh_token")
            .and_then(Value::as_str)
            .filter(|s| !s.trim().is_empty())
            .map(str::to_string);
        let expires_in = data
            .get("expires_in")
            .and_then(Value::as_u64)
            .unwrap_or(86_400);
        let expires_at_unix = now_unix_secs().saturating_add(expires_in);

        let user_obj = data.get("user");
        let mut user_id = user_obj
            .and_then(|u| u.get("userId"))
            .and_then(json_id_string)
            .or_else(|| data.get("user_id").and_then(json_id_string))
            .unwrap_or_default();
        let mut country_code = user_obj
            .and_then(|u| u.get("countryCode"))
            .and_then(Value::as_str)
            .unwrap_or("US")
            .to_string();
        let mut username = user_obj
            .and_then(|u| {
                u.get("username")
                    .or_else(|| u.get("firstName"))
                    .and_then(Value::as_str)
            })
            .unwrap_or_default()
            .trim()
            .to_string();
        let mut email = user_obj
            .and_then(|u| u.get("email").and_then(Value::as_str))
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_string);
        let mut avatar_url = tidal_image_url(
            user_obj.and_then(|u| u.get("picture").and_then(Value::as_str)),
            "320x320",
        );

        // Verify token and enrich user metadata via /v1/sessions.
        if let Ok(resp) = self
            .http
            .get(format!("{}/sessions", super::TIDAL_API_BASE))
            .bearer_auth(&access_token)
            .send()
            .await
        {
            if let Ok(sess_json) = parse_tidal_json_response(resp, "sessions").await {
                if let Some(uid) = sess_json.get("userId").and_then(json_id_string) {
                    user_id = uid;
                }
                if let Some(cc) = sess_json
                    .get("countryCode")
                    .and_then(Value::as_str)
                    .filter(|c| c.len() == 2)
                {
                    country_code = cc.to_string();
                }
            }
        }

        if !user_id.is_empty() {
            if let Ok(resp) = self
                .http
                .get(format!("{}/users/{user_id}", super::TIDAL_API_BASE))
                .bearer_auth(&access_token)
                .query(&[("countryCode", country_code.as_str())])
                .send()
                .await
            {
                if let Ok(ujson) = parse_tidal_json_response(resp, "users").await {
                    let full_name = [
                        ujson.get("firstName").and_then(Value::as_str).unwrap_or(""),
                        ujson.get("lastName").and_then(Value::as_str).unwrap_or(""),
                    ]
                    .join(" ")
                    .trim()
                    .to_string();
                    if !full_name.is_empty() {
                        username = full_name;
                    } else if let Some(u) = ujson
                        .get("username")
                        .and_then(Value::as_str)
                        .filter(|s| !s.trim().is_empty())
                    {
                        username = u.trim().to_string();
                    }
                    if email.is_none() {
                        email = ujson
                            .get("email")
                            .and_then(Value::as_str)
                            .filter(|s| !s.trim().is_empty())
                            .map(str::to_string);
                    }
                    if avatar_url.is_none() {
                        avatar_url = tidal_image_url(
                            ujson.get("picture").and_then(Value::as_str),
                            "320x320",
                        );
                    }
                }
            }
        }

        let session = TidalSession {
            access_token,
            refresh_token,
            expires_at_unix,
            user_id,
            country_code,
            username,
            email,
            avatar_url,
            client_id,
            client_secret,
        };
        let paths = self.paths.clone();
        let to_save = session.clone();
        tokio::task::spawn_blocking(move || to_save.save(&paths))
            .await
            .map_err(|err| anyhow!("Tidal session save task failed: {err}"))??;
        *self.session.write().await = Some(session.clone());
        Ok(session)
    }

    /// Returns a valid Tidal session, refreshing the access token under a single-flight mutex if needed.
    pub(crate) async fn ensure_valid_session(&self, force_refresh: bool) -> Result<TidalSession> {
        let now = now_unix_secs();
        let current = self
            .session
            .read()
            .await
            .clone()
            .ok_or_else(|| CoreError::auth_required("Sign in to Tidal first"))?;
        if !force_refresh && !current.is_expired(now) {
            return Ok(current);
        }

        let _guard = self.refresh_lock.lock().await;
        // Double-check after acquiring lock in case another caller just refreshed.
        let latest = self
            .session
            .read()
            .await
            .clone()
            .ok_or_else(|| CoreError::auth_required("Sign in to Tidal first"))?;
        if !force_refresh && !latest.is_expired(now_unix_secs()) {
            return Ok(latest);
        }
        let Some(ref refresh_token) = latest.refresh_token else {
            return Err(CoreError::auth_required(
                "Tidal session expired and no refresh token is available",
            )
            .into());
        };

        let form = [
            ("grant_type", "refresh_token".to_string()),
            ("refresh_token", refresh_token.clone()),
            ("client_id", latest.client_id.clone()),
            ("scope", "r_usr+w_usr+w_sub".to_string()),
        ];
        let mut req = self
            .http
            .post(format!("{TIDAL_AUTH_BASE}/token"))
            .form(&form);
        if let Some(ref secret) = latest.client_secret {
            req = req.basic_auth(&latest.client_id, Some(secret));
        }
        let resp = req
            .send()
            .await
            .map_err(|err| CoreError::from_reqwest("tidal", &err))?;
        let data = parse_tidal_json_response(resp, "oauth2/token#refresh").await?;
        let new_access = data
            .get("access_token")
            .and_then(Value::as_str)
            .filter(|s| !s.trim().is_empty())
            .ok_or_else(|| anyhow!("Tidal refresh response missing access_token"))?
            .to_string();
        let new_refresh = data
            .get("refresh_token")
            .and_then(Value::as_str)
            .filter(|s| !s.trim().is_empty())
            .map(str::to_string)
            .or_else(|| latest.refresh_token.clone());
        let expires_in = data
            .get("expires_in")
            .and_then(Value::as_u64)
            .unwrap_or(86_400);

        let updated = TidalSession {
            access_token: new_access,
            refresh_token: new_refresh,
            expires_at_unix: now_unix_secs().saturating_add(expires_in),
            ..latest
        };
        let paths = self.paths.clone();
        let to_save = updated.clone();
        let _ = tokio::task::spawn_blocking(move || to_save.save(&paths)).await;
        *self.session.write().await = Some(updated.clone());
        Ok(updated)
    }

    /// Fetches and updates the signed-in Tidal user's profile.
    pub async fn fetch_account_profile(&self) -> Result<AccountProfile> {
        let session = self.ensure_valid_session(false).await?;
        if session.user_id.trim().is_empty() {
            return Ok(session.to_account_profile());
        }
        let path = format!("users/{}", session.user_id);
        let ujson = self.get_json(&path, &[]).await?;
        let full_name = [
            ujson.get("firstName").and_then(Value::as_str).unwrap_or(""),
            ujson.get("lastName").and_then(Value::as_str).unwrap_or(""),
        ]
        .join(" ")
        .trim()
        .to_string();
        let name = if !full_name.is_empty() {
            full_name
        } else {
            ujson
                .get("username")
                .and_then(Value::as_str)
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_string)
                .unwrap_or_else(|| session.to_account_profile().name)
        };
        let email = ujson
            .get("email")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_string)
            .or(session.email.clone());
        let avatar_url = tidal_image_url(ujson.get("picture").and_then(Value::as_str), "320x320")
            .or(session.avatar_url.clone());

        let updated = TidalSession {
            username: name.clone(),
            email: email.clone(),
            avatar_url: avatar_url.clone(),
            ..session
        };
        let paths = self.paths.clone();
        let to_save = updated.clone();
        let _ = tokio::task::spawn_blocking(move || to_save.save(&paths)).await;
        *self.session.write().await = Some(updated.clone());
        Ok(updated.to_account_profile())
    }
}
