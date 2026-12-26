//! Native Tidal OAuth2, catalog discovery, radio, library, and Hi-Res/FLAC stream client.
//!
//! Completely separate from the user-installed `.sflx` extension runtime. All item IDs live in the
//! canonical `tidal:*` namespace (`tidal:track:<id>`, `tidal:album:<id>`, `tidal:playlist:<uuid>`,
//! `tidal:artist:<id>`, `tidal:mix:<id>`, `tidal:genre:<path>`, `tidal:liked`) and never touch
//! YouTube Music endpoints.

pub mod auth;
mod browse;
mod feeds;
mod library;
pub mod stream;
#[cfg(test)]
mod tests;

pub use auth::{
    TidalDeviceAuthPollOutcome, TidalDeviceAuthSession, TidalPkceAuthStart, TidalSession,
};
pub use stream::TidalAudioQuality;

use crate::error::CoreError;
use crate::paths::CorePaths;
use crate::providers::{
    read_response_bytes_limited, read_response_json_limited, ProviderSource, Track,
    TIDAL_ALBUM_PREFIX, TIDAL_ARTIST_PREFIX, TIDAL_ARTIST_RADIO_PREFIX, TIDAL_GENRE_PREFIX,
    TIDAL_MIX_PREFIX, TIDAL_PLAYLIST_PREFIX, TIDAL_TRACK_PREFIX,
};
use anyhow::{anyhow, Result};
use reqwest::Client;
use serde_json::Value;
use std::sync::Arc;
use tokio::sync::{Mutex, RwLock};

pub(crate) const TIDAL_API_BASE: &str = "https://api.tidal.com/v1";
pub(crate) const TIDAL_AUTH_BASE: &str = "https://auth.tidal.com/v1/oauth2";
pub(crate) const TIDAL_LOGIN_AUTHORIZE_URL: &str = "https://login.tidal.com/authorize";
pub(crate) const TIDAL_PKCE_REDIRECT_URI: &str = "https://tidal.com/android/login/auth";
pub(crate) const MAX_TIDAL_JSON_BYTES: usize = 8 * 1024 * 1024;

/// Default Tidal Android PKCE public client ID (no client secret required for PKCE).
const DEFAULT_PKCE_CLIENT_ID: &str = "6BDSRdpK9hqEBTgU";
/// Default Tidal TV / device-code OAuth2 client descriptor (overridable via `TidalClientConfig`).
const DEFAULT_DEVICE_CLIENT_ID: &str = "zU4XHVVkc2tDPo4t";
const DEFAULT_DEVICE_CLIENT_SECRET: &str = "VJKhDFqJPqvsPVNBV6ukXTJmwlvbttP7wlMlrc72se4=";

/// Client descriptor configuration for Tidal OAuth2 flows.
#[derive(Debug, Clone)]
pub struct TidalClientConfig {
    pub pkce_client_id: String,
    pub device_client_id: String,
    pub device_client_secret: String,
}

impl Default for TidalClientConfig {
    fn default() -> Self {
        Self {
            pkce_client_id: DEFAULT_PKCE_CLIENT_ID.to_string(),
            device_client_id: DEFAULT_DEVICE_CLIENT_ID.to_string(),
            device_client_secret: DEFAULT_DEVICE_CLIENT_SECRET.to_string(),
        }
    }
}

/// First-class native Tidal client with persisted `0o600` OAuth2 session and single-flight refresh.
#[derive(Clone)]
pub struct TidalClient {
    pub(crate) http: Client,
    pub(crate) paths: CorePaths,
    pub(crate) session: Arc<RwLock<Option<TidalSession>>>,
    pub(crate) refresh_lock: Arc<Mutex<()>>,
    pub(crate) language: Arc<RwLock<String>>,
    pub(crate) config: TidalClientConfig,
}

impl TidalClient {
    /// Creates a new `TidalClient`, loading any persisted `tidal_session.json` if present.
    pub fn new(http: Client, paths: CorePaths) -> Self {
        let loaded = TidalSession::load(&paths);
        Self::with_session(http, paths, loaded, TidalClientConfig::default())
    }

    /// Creates a `TidalClient` with explicit initial session and OAuth client config (useful in tests).
    pub fn with_session(
        http: Client,
        paths: CorePaths,
        session: Option<TidalSession>,
        config: TidalClientConfig,
    ) -> Self {
        Self {
            http,
            paths,
            session: Arc::new(RwLock::new(session)),
            refresh_lock: Arc::new(Mutex::new(())),
            language: Arc::new(RwLock::new("en_US".to_string())),
            config,
        }
    }

    pub fn with_language(self, lang: &str) -> Self {
        if let Ok(mut guard) = self.language.try_write() {
            *guard = normalize_tidal_locale(lang);
        }
        self
    }

    pub async fn set_language(&self, lang: &str) {
        let mut guard = self.language.write().await;
        *guard = normalize_tidal_locale(lang);
    }

    /// Returns true when a Tidal OAuth2 session is currently loaded in memory.
    pub fn is_authenticated_sync(&self) -> bool {
        self.session
            .try_read()
            .map(|g| {
                g.as_ref()
                    .is_some_and(|s| !s.access_token.trim().is_empty())
            })
            .unwrap_or(false)
    }

    pub async fn is_authenticated(&self) -> bool {
        self.session
            .read()
            .await
            .as_ref()
            .is_some_and(|s| !s.access_token.trim().is_empty())
    }

    pub fn cached_profile_sync(&self) -> Option<crate::providers::catalog::AccountProfile> {
        self.session
            .try_read()
            .ok()
            .and_then(|g| g.as_ref().map(TidalSession::to_account_profile))
    }

    pub async fn clear_session(&self) {
        *self.session.write().await = None;
        let _ = TidalSession::clear(&self.paths);
    }

    pub(crate) async fn locale(&self) -> String {
        self.language.read().await.clone()
    }

    pub(crate) async fn get_json(&self, path: &str, query: &[(&str, String)]) -> Result<Value> {
        let session = self.ensure_valid_session(false).await?;
        let resp = self.send_authed_get(&session, path, query).await?;
        if resp.status() == reqwest::StatusCode::UNAUTHORIZED {
            let refreshed = self.ensure_valid_session(true).await?;
            let retry = self.send_authed_get(&refreshed, path, query).await?;
            return parse_tidal_json_response(retry, path).await;
        }
        parse_tidal_json_response(resp, path).await
    }

    pub(crate) async fn get_json_with_etag(
        &self,
        path: &str,
        query: &[(&str, String)],
    ) -> Result<(Value, Option<String>)> {
        let session = self.ensure_valid_session(false).await?;
        let resp = self.send_authed_get(&session, path, query).await?;
        let resp = if resp.status() == reqwest::StatusCode::UNAUTHORIZED {
            let refreshed = self.ensure_valid_session(true).await?;
            self.send_authed_get(&refreshed, path, query).await?
        } else {
            resp
        };
        let etag = resp
            .headers()
            .get(reqwest::header::ETAG)
            .and_then(|v| v.to_str().ok())
            .map(str::to_string);
        let json = parse_tidal_json_response(resp, path).await?;
        Ok((json, etag))
    }

    async fn send_authed_get(
        &self,
        session: &TidalSession,
        path: &str,
        query: &[(&str, String)],
    ) -> Result<reqwest::Response> {
        let url = format!("{TIDAL_API_BASE}/{path}");
        let locale = self.locale().await;
        let mut params: Vec<(&str, String)> = Vec::with_capacity(query.len() + 2);
        let mut has_country = false;
        let mut has_locale = false;
        for (k, v) in query {
            if *k == "countryCode" {
                has_country = true;
            } else if *k == "locale" {
                has_locale = true;
            }
            params.push((*k, v.clone()));
        }
        if !has_country {
            params.push(("countryCode", session.country_code_or_default().to_string()));
        }
        let accept_lang = match locale.as_str() {
            "tr_TR" => "tr-TR,tr;q=0.9,en;q=0.5",
            "ru_RU" => "ru-RU,ru;q=0.9,en;q=0.5",
            _ => "en-US,en;q=0.9",
        };
        if !has_locale {
            params.push(("locale", locale));
        }
        self.http
            .get(&url)
            .bearer_auth(&session.access_token)
            .header("Accept", "application/json")
            .header("Accept-Language", accept_lang)
            .query(&params)
            .send()
            .await
            .map_err(|err| CoreError::from_reqwest("tidal", &err).into())
    }

    pub(crate) async fn post_form(
        &self,
        path: &str,
        form: &[(&str, String)],
        if_none_match: Option<&str>,
    ) -> Result<Value> {
        let session = self.ensure_valid_session(false).await?;
        let resp = self
            .send_authed_post_form(&session, path, form, if_none_match)
            .await?;
        if resp.status() == reqwest::StatusCode::UNAUTHORIZED {
            let refreshed = self.ensure_valid_session(true).await?;
            let retry = self
                .send_authed_post_form(&refreshed, path, form, if_none_match)
                .await?;
            return parse_tidal_optional_json_response(retry, path).await;
        }
        parse_tidal_optional_json_response(resp, path).await
    }

    async fn send_authed_post_form(
        &self,
        session: &TidalSession,
        path: &str,
        form: &[(&str, String)],
        if_none_match: Option<&str>,
    ) -> Result<reqwest::Response> {
        let url = format!("{TIDAL_API_BASE}/{path}");
        let mut req = self
            .http
            .post(&url)
            .bearer_auth(&session.access_token)
            .query(&[("countryCode", session.country_code_or_default())])
            .form(form);
        if let Some(etag) = if_none_match.filter(|s| !s.trim().is_empty()) {
            req = req.header("If-None-Match", etag);
        }
        req.send()
            .await
            .map_err(|err| CoreError::from_reqwest("tidal", &err).into())
    }

    pub(crate) async fn delete_req(&self, path: &str, if_none_match: Option<&str>) -> Result<()> {
        let session = self.ensure_valid_session(false).await?;
        let resp = self
            .send_authed_delete(&session, path, if_none_match)
            .await?;
        let resp = if resp.status() == reqwest::StatusCode::UNAUTHORIZED {
            let refreshed = self.ensure_valid_session(true).await?;
            self.send_authed_delete(&refreshed, path, if_none_match)
                .await?
        } else {
            resp
        };
        if !resp.status().is_success() {
            let status = resp.status();
            let body = read_response_bytes_limited(resp, 4096, "tidal")
                .await
                .unwrap_or_default();
            let msg = String::from_utf8_lossy(&body);
            return Err(anyhow!("Tidal DELETE {path} failed ({status}): {msg}"));
        }
        Ok(())
    }

    async fn send_authed_delete(
        &self,
        session: &TidalSession,
        path: &str,
        if_none_match: Option<&str>,
    ) -> Result<reqwest::Response> {
        let url = format!("{TIDAL_API_BASE}/{path}");
        let mut req = self
            .http
            .delete(&url)
            .bearer_auth(&session.access_token)
            .query(&[("countryCode", session.country_code_or_default())]);
        if let Some(etag) = if_none_match.filter(|s| !s.trim().is_empty()) {
            req = req.header("If-None-Match", etag);
        }
        req.send()
            .await
            .map_err(|err| CoreError::from_reqwest("tidal", &err).into())
    }
}

pub(crate) async fn parse_tidal_json_response(
    resp: reqwest::Response,
    path: &str,
) -> Result<Value> {
    let status = resp.status();
    if !status.is_success() {
        let retry_after = crate::http::parse_retry_after(resp.headers());
        let body = read_response_bytes_limited(resp, 8192, "tidal")
            .await
            .unwrap_or_default();
        let text = String::from_utf8_lossy(&body);
        if status == reqwest::StatusCode::UNAUTHORIZED {
            return Err(CoreError::auth_required("Tidal session expired; sign in again").into());
        }
        if status == reqwest::StatusCode::TOO_MANY_REQUESTS {
            let cooldown = retry_after.unwrap_or(std::time::Duration::from_secs(10));
            crate::http::record_host_cooldown("api.tidal.com", cooldown);
            return Err(CoreError::rate_limited(
                retry_after.or(Some(cooldown)),
                "HTTP 429 from Tidal",
            )
            .into());
        }
        return Err(anyhow!("Tidal GET {path} failed ({status}): {text}"));
    }
    Ok(read_response_json_limited(resp, MAX_TIDAL_JSON_BYTES, "tidal").await?)
}

pub(crate) async fn parse_tidal_optional_json_response(
    resp: reqwest::Response,
    path: &str,
) -> Result<Value> {
    let status = resp.status();
    let bytes = read_response_bytes_limited(resp, MAX_TIDAL_JSON_BYTES, "tidal").await?;
    if !status.is_success() {
        let text = String::from_utf8_lossy(&bytes);
        if status == reqwest::StatusCode::UNAUTHORIZED {
            return Err(CoreError::auth_required("Tidal session expired; sign in again").into());
        }
        return Err(anyhow!("Tidal POST {path} failed ({status}): {text}"));
    }
    if bytes.is_empty() {
        return Ok(Value::Null);
    }
    Ok(serde_json::from_slice(&bytes).unwrap_or(Value::Null))
}

pub(crate) fn normalize_tidal_locale(lang: &str) -> String {
    let lower = lang.trim().to_ascii_lowercase();
    if lower.starts_with("tr") {
        "tr_TR".to_string()
    } else if lower.starts_with("ru") {
        "ru_RU".to_string()
    } else {
        "en_US".to_string()
    }
}

/// Converts a Tidal image UUID (`xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx`) into a square CDN URL.
pub(crate) fn tidal_image_url(uuid: Option<&str>, size: &str) -> Option<String> {
    let raw = uuid?.trim();
    if raw.is_empty() {
        return None;
    }
    if raw.starts_with("https://") || raw.starts_with("http://") {
        return Some(raw.to_string());
    }
    let path = raw.replace('-', "/");
    Some(format!(
        "https://resources.tidal.com/images/{path}/{size}.jpg"
    ))
}

pub(crate) fn format_tidal_track_id(raw_id: &str) -> String {
    format!("{TIDAL_TRACK_PREFIX}{}", raw_id.trim())
}

pub(crate) fn format_tidal_album_id(raw_id: &str) -> String {
    format!("{TIDAL_ALBUM_PREFIX}{}", raw_id.trim())
}

pub(crate) fn format_tidal_playlist_id(raw_id: &str) -> String {
    format!("{TIDAL_PLAYLIST_PREFIX}{}", raw_id.trim())
}

pub(crate) fn format_tidal_artist_id(raw_id: &str) -> String {
    format!("{TIDAL_ARTIST_PREFIX}{}", raw_id.trim())
}

pub(crate) fn format_tidal_mix_id(raw_id: &str) -> String {
    format!("{TIDAL_MIX_PREFIX}{}", raw_id.trim())
}

pub(crate) fn format_tidal_genre_id(api_path: &str) -> String {
    format!(
        "{TIDAL_GENRE_PREFIX}{}",
        api_path.trim().trim_start_matches('/')
    )
}

pub(crate) fn format_tidal_artist_radio_id(raw_id: &str) -> String {
    format!("{TIDAL_ARTIST_RADIO_PREFIX}{}", raw_id.trim())
}

pub(crate) fn json_id_string(val: &Value) -> Option<String> {
    if let Some(s) = val.as_str() {
        let trimmed = s.trim();
        (!trimmed.is_empty()).then(|| trimmed.to_string())
    } else if let Some(n) = val.as_u64() {
        Some(n.to_string())
    } else {
        val.as_i64().filter(|&n| n > 0).map(|n| n.to_string())
    }
}

pub(crate) fn extract_artists_joined(val: &Value) -> String {
    if let Some(arr) = val.get("artists").and_then(Value::as_array) {
        let names: Vec<&str> = arr
            .iter()
            .filter_map(|a| a.get("name").and_then(Value::as_str))
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .collect();
        if !names.is_empty() {
            return names.join(", ");
        }
    }
    val.pointer("/artist/name")
        .and_then(Value::as_str)
        .map(str::trim)
        .unwrap_or_default()
        .to_string()
}

/// Parses a Tidal track object (or playlist item wrapper `{ "item": { ... } }`) into a canonical `Track`.
pub(crate) fn parse_tidal_track(val: &Value) -> Option<Track> {
    let item = val.get("item").unwrap_or(val);
    let raw_id = item.get("id").and_then(json_id_string)?;
    let base_title = item.get("title").and_then(Value::as_str)?.trim();
    if base_title.is_empty() {
        return None;
    }
    let version = item
        .get("version")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty());
    let title = match version {
        Some(v)
            if !base_title
                .to_ascii_lowercase()
                .contains(&v.to_ascii_lowercase()) =>
        {
            format!("{base_title} ({v})")
        }
        _ => base_title.to_string(),
    };
    let artist = extract_artists_joined(item);
    let album = item
        .pointer("/album/title")
        .and_then(Value::as_str)
        .map(str::trim)
        .unwrap_or_default()
        .to_string();
    let album_id = item
        .pointer("/album/id")
        .and_then(json_id_string)
        .map(|id| format_tidal_album_id(&id));
    let thumbnail_url = tidal_image_url(
        item.pointer("/album/cover").and_then(Value::as_str),
        "640x640",
    );
    let duration_secs = item
        .get("duration")
        .and_then(Value::as_u64)
        .filter(|&d| d > 0);
    let is_explicit = item
        .get("explicit")
        .and_then(Value::as_bool)
        .unwrap_or(false);
    let audio_badge = item
        .pointer("/mediaMetadata/tags")
        .and_then(Value::as_array)
        .and_then(|tags| {
            let has_hires = tags
                .iter()
                .filter_map(Value::as_str)
                .any(|t| t.eq_ignore_ascii_case("HIRES_LOSSLESS"));
            let has_lossless = tags
                .iter()
                .filter_map(Value::as_str)
                .any(|t| t.eq_ignore_ascii_case("LOSSLESS"));
            if has_hires {
                Some("FLAC Hi-Res".to_string())
            } else if has_lossless {
                Some("FLAC 16-bit".to_string())
            } else {
                None
            }
        });

    Some(Track {
        id: format_tidal_track_id(&raw_id),
        title,
        artist,
        album,
        duration_secs,
        thumbnail_url,
        source: ProviderSource::Tidal,
        audio_badge,
        set_video_id: None,
        liked: false,
        album_id,
        is_explicit,
    })
}
