//! Native Qobuz API v0.2 authentication, catalog discovery, similar-artist radio, library, and Hi-Res FLAC client.
//!
//! Completely independent from `.sflx` extensions and YouTube Music. Every Qobuz item uses the
//! canonical `qobuz:*` namespace (`qobuz:track:<id>`, `qobuz:album:<id>`, `qobuz:playlist:<id>`,
//! `qobuz:artist:<id>`, `qobuz:genre:<id>`, `qobuz:liked`).

pub mod auth;
mod browse;
mod feeds;
mod library;
pub mod signing;
pub mod stream;
#[cfg(test)]
mod tests;

pub use auth::QobuzSession;
pub use stream::QobuzFormatId;

use crate::error::CoreError;
use crate::paths::CorePaths;
use crate::providers::{
    read_response_bytes_limited, read_response_json_limited, ProviderSource, Track,
    QOBUZ_ALBUM_PREFIX, QOBUZ_ARTIST_PREFIX, QOBUZ_ARTIST_RADIO_PREFIX, QOBUZ_GENRE_PREFIX,
    QOBUZ_PLAYLIST_PREFIX, QOBUZ_TRACK_PREFIX,
};
use anyhow::{anyhow, Result};
use reqwest::Client;
use serde_json::Value;
use std::sync::Arc;
use std::time::{SystemTime, UNIX_EPOCH};
use tokio::sync::RwLock;

pub(crate) const QOBUZ_API_BASE: &str = "https://www.qobuz.com/api.json/0.2";
pub(crate) const MAX_QOBUZ_JSON_BYTES: usize = 8 * 1024 * 1024;

/// First-class native Qobuz client with persisted `0o600` session and dynamic request signing.
#[derive(Clone)]
pub struct QobuzClient {
    pub(crate) http: Client,
    pub(crate) paths: CorePaths,
    pub(crate) session: Arc<RwLock<Option<QobuzSession>>>,
    pub(crate) language: Arc<RwLock<String>>,
}

impl QobuzClient {
    /// Creates a new `QobuzClient`, loading any persisted `qobuz_session.json` if present.
    pub fn new(http: Client, paths: CorePaths) -> Self {
        let loaded = QobuzSession::load(&paths);
        Self::with_session(http, paths, loaded)
    }

    pub fn with_session(http: Client, paths: CorePaths, session: Option<QobuzSession>) -> Self {
        Self {
            http,
            paths,
            session: Arc::new(RwLock::new(session)),
            language: Arc::new(RwLock::new("en".to_string())),
        }
    }

    pub fn with_language(self, lang: &str) -> Self {
        if let Ok(mut guard) = self.language.try_write() {
            *guard = normalize_qobuz_lang(lang);
        }
        self
    }

    pub async fn set_language(&self, lang: &str) {
        let mut guard = self.language.write().await;
        *guard = normalize_qobuz_lang(lang);
    }

    pub fn is_authenticated_sync(&self) -> bool {
        self.session
            .try_read()
            .map(|g| {
                g.as_ref()
                    .is_some_and(|s| !s.user_auth_token.trim().is_empty())
            })
            .unwrap_or(false)
    }

    pub async fn is_authenticated(&self) -> bool {
        self.session
            .read()
            .await
            .as_ref()
            .is_some_and(|s| !s.user_auth_token.trim().is_empty())
    }

    pub fn cached_profile_sync(&self) -> Option<crate::providers::catalog::AccountProfile> {
        self.session
            .try_read()
            .ok()
            .and_then(|g| g.as_ref().map(QobuzSession::to_account_profile))
    }

    pub async fn clear_session(&self) {
        *self.session.write().await = None;
        let _ = QobuzSession::clear(&self.paths);
    }

    pub(crate) async fn require_session(&self) -> Result<QobuzSession> {
        self.session
            .read()
            .await
            .clone()
            .filter(|s| !s.user_auth_token.trim().is_empty())
            .ok_or_else(|| CoreError::auth_required("Sign in to Qobuz first").into())
    }

    pub(crate) async fn language_header(&self) -> String {
        let lang = self.language.read().await.clone();
        match lang.as_str() {
            "tr" => "tr-TR,tr;q=0.9,en;q=0.5".to_string(),
            "ru" => "ru-RU,ru;q=0.9,en;q=0.5".to_string(),
            _ => "en-US,en;q=0.9".to_string(),
        }
    }

    pub(crate) async fn get_json(&self, path: &str, query: &[(&str, String)]) -> Result<Value> {
        let session = self.require_session().await?;
        let url = format!("{QOBUZ_API_BASE}/{path}");
        let accept_lang = self.language_header().await;
        let resp = self
            .http
            .get(&url)
            .header("X-App-Id", &session.app_id)
            .header("X-User-Auth-Token", &session.user_auth_token)
            .header("Accept-Language", accept_lang)
            .query(query)
            .send()
            .await
            .map_err(|err| CoreError::from_reqwest("qobuz", &err))?;
        parse_qobuz_json_response(resp, path).await
    }

    pub(crate) async fn get_signed_json(
        &self,
        path: &str,
        params: &[(&str, String)],
    ) -> Result<Value> {
        let session = self.require_session().await?;
        let secret = session
            .app_secret
            .as_deref()
            .filter(|s| !s.trim().is_empty())
            .ok_or_else(|| anyhow!("Qobuz signing secret is unavailable; sign in again"))?;
        let ts = now_unix_secs();
        let borrowed: Vec<(&str, &str)> = params.iter().map(|(k, v)| (*k, v.as_str())).collect();
        let sig = signing::compute_request_sig(path, &borrowed, ts, secret);

        let mut full_query: Vec<(&str, String)> = params.to_vec();
        full_query.push(("request_ts", ts.to_string()));
        full_query.push(("request_sig", sig));

        let url = format!("{QOBUZ_API_BASE}/{path}");
        let accept_lang = self.language_header().await;
        let resp = self
            .http
            .get(&url)
            .header("X-App-Id", &session.app_id)
            .header("X-User-Auth-Token", &session.user_auth_token)
            .header("Accept-Language", accept_lang)
            .query(&full_query)
            .send()
            .await
            .map_err(|err| CoreError::from_reqwest("qobuz", &err))?;
        parse_qobuz_json_response(resp, path).await
    }

    pub(crate) async fn post_form(&self, path: &str, form: &[(&str, String)]) -> Result<Value> {
        let session = self.require_session().await?;
        let url = format!("{QOBUZ_API_BASE}/{path}");
        let accept_lang = self.language_header().await;
        let resp = self
            .http
            .post(&url)
            .header("X-App-Id", &session.app_id)
            .header("X-User-Auth-Token", &session.user_auth_token)
            .header("Accept-Language", accept_lang)
            .form(form)
            .send()
            .await
            .map_err(|err| CoreError::from_reqwest("qobuz", &err))?;
        parse_qobuz_json_response(resp, path).await
    }
}

pub(crate) fn now_unix_secs() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_or(0, |d| d.as_secs())
}

pub(crate) async fn parse_qobuz_json_response(
    resp: reqwest::Response,
    path: &str,
) -> Result<Value> {
    let status = resp.status();
    if !status.is_success() {
        let retry_after = crate::http::parse_retry_after(resp.headers());
        let body = read_response_bytes_limited(resp, 8192, "qobuz")
            .await
            .unwrap_or_default();
        let text = String::from_utf8_lossy(&body);
        if status == reqwest::StatusCode::UNAUTHORIZED {
            return Err(CoreError::auth_required("Qobuz session expired; sign in again").into());
        }
        if status == reqwest::StatusCode::TOO_MANY_REQUESTS {
            let cooldown = retry_after.unwrap_or(std::time::Duration::from_secs(10));
            crate::http::record_host_cooldown("www.qobuz.com", cooldown);
            return Err(CoreError::rate_limited(
                retry_after.or(Some(cooldown)),
                "HTTP 429 from Qobuz",
            )
            .into());
        }
        return Err(anyhow!("Qobuz {path} failed ({status}): {text}"));
    }
    Ok(read_response_json_limited(resp, MAX_QOBUZ_JSON_BYTES, "qobuz").await?)
}

fn normalize_qobuz_lang(lang: &str) -> String {
    let lower = lang.trim().to_ascii_lowercase();
    if lower.starts_with("tr") {
        "tr".to_string()
    } else if lower.starts_with("ru") {
        "ru".to_string()
    } else {
        "en".to_string()
    }
}

pub(crate) fn qobuz_id_str(val: &Value) -> Option<String> {
    if let Some(s) = val.as_str() {
        let t = s.trim();
        (!t.is_empty()).then(|| t.to_string())
    } else if let Some(n) = val.as_u64() {
        Some(n.to_string())
    } else {
        val.as_i64().filter(|&n| n > 0).map(|n| n.to_string())
    }
}

pub(crate) fn format_qobuz_track_id(raw_id: &str) -> String {
    format!("{QOBUZ_TRACK_PREFIX}{}", raw_id.trim())
}

pub(crate) fn format_qobuz_album_id(raw_id: &str) -> String {
    format!("{QOBUZ_ALBUM_PREFIX}{}", raw_id.trim())
}

pub(crate) fn format_qobuz_playlist_id(raw_id: &str) -> String {
    format!("{QOBUZ_PLAYLIST_PREFIX}{}", raw_id.trim())
}

pub(crate) fn format_qobuz_artist_id(raw_id: &str) -> String {
    format!("{QOBUZ_ARTIST_PREFIX}{}", raw_id.trim())
}

pub(crate) fn format_qobuz_genre_id(raw_id: &str) -> String {
    format!("{QOBUZ_GENRE_PREFIX}{}", raw_id.trim())
}

pub(crate) fn format_qobuz_artist_radio_id(raw_id: &str) -> String {
    format!("{QOBUZ_ARTIST_RADIO_PREFIX}{}", raw_id.trim())
}

pub(crate) fn extract_qobuz_image(val: &Value) -> Option<String> {
    if let Some(s) = val.as_str().map(str::trim).filter(|s| !s.is_empty()) {
        return Some(s.to_string());
    }
    for key in [
        "mega",
        "extralarge",
        "large",
        "medium",
        "small",
        "thumbnail",
    ] {
        if let Some(url) = val.get(key).and_then(Value::as_str).map(str::trim) {
            if !url.is_empty() {
                return Some(url.to_string());
            }
        }
    }
    None
}

/// Parses a Qobuz track JSON object into a canonical `Track` (`qobuz:track:<id>`).
pub(crate) fn parse_qobuz_track(val: &Value, fallback_album: Option<&Value>) -> Option<Track> {
    let raw_id = val.get("id").and_then(qobuz_id_str)?;
    let base_title = val.get("title").and_then(Value::as_str)?.trim();
    if base_title.is_empty() {
        return None;
    }
    let version = val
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
    let album_obj = val.get("album").or(fallback_album);
    let artist = val
        .pointer("/performer/name")
        .or_else(|| album_obj.and_then(|a| a.pointer("/artist/name")))
        .and_then(Value::as_str)
        .map(str::trim)
        .unwrap_or_default()
        .to_string();
    let album = album_obj
        .and_then(|a| a.get("title"))
        .and_then(Value::as_str)
        .map(str::trim)
        .unwrap_or_default()
        .to_string();
    let album_id = album_obj
        .and_then(|a| a.get("id"))
        .and_then(qobuz_id_str)
        .map(|id| format_qobuz_album_id(&id));
    let thumbnail_url = album_obj
        .and_then(|a| a.get("image"))
        .and_then(extract_qobuz_image);
    let duration_secs = val
        .get("duration")
        .and_then(Value::as_u64)
        .filter(|&d| d > 0);
    let is_explicit = val
        .get("parental_warning")
        .and_then(Value::as_bool)
        .unwrap_or(false);

    let max_bits = val.get("maximum_bit_depth").and_then(Value::as_u64);
    let max_sr = val.get("maximum_sampling_rate").and_then(Value::as_f64);
    let audio_badge = match (max_bits, max_sr) {
        (Some(bits), Some(sr)) if bits >= 16 && sr > 0.0 => {
            if (sr.fract()).abs() < 0.05 {
                Some(format!("FLAC {bits}-bit/{}kHz", sr.round() as u64))
            } else {
                Some(format!("FLAC {bits}-bit/{sr:.1}kHz"))
            }
        }
        _ if val
            .get("hires_streamable")
            .and_then(Value::as_bool)
            .unwrap_or(false) =>
        {
            Some("FLAC Hi-Res".to_string())
        }
        _ => None,
    };

    Some(Track {
        id: format_qobuz_track_id(&raw_id),
        title,
        artist,
        album,
        duration_secs,
        thumbnail_url,
        source: ProviderSource::Qobuz,
        audio_badge,
        set_video_id: None,
        liked: false,
        album_id,
        is_explicit,
    })
}
