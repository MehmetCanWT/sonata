//! Native Deezer catalog, Flow/editorial feeds, library, and Blowfish-decrypted FLAC/MP3 client.
//!
//! Completely independent from `.sflx` extensions and YouTube Music. Every Deezer item uses the
//! canonical `deezer:*` namespace (`deezer:track:<id>`, `deezer:album:<id>`, `deezer:playlist:<id>`,
//! `deezer:artist:<id>`, `deezer:mix:<id>`, `deezer:genre:<id>`, `deezer:flow`, `deezer:liked`).

pub mod auth;
pub mod bf;
mod browse;
mod feeds;
mod library;
pub mod proxy;
pub mod stream;
#[cfg(test)]
mod tests;

pub use auth::DeezerSession;

use crate::error::CoreError;
use crate::paths::CorePaths;
use crate::providers::{
    read_response_bytes_limited, read_response_json_limited, ProviderSource, Track,
    DEEZER_ALBUM_PREFIX, DEEZER_ARTIST_PREFIX, DEEZER_ARTIST_RADIO_PREFIX, DEEZER_GENRE_PREFIX,
    DEEZER_MIX_PREFIX, DEEZER_PLAYLIST_PREFIX, DEEZER_TRACK_PREFIX,
};
use anyhow::{anyhow, Result};
use reqwest::Client;
use serde_json::{json, Value};
use std::sync::Arc;
use tokio::sync::RwLock;

pub(crate) const DEEZER_PUBLIC_API_BASE: &str = "https://api.deezer.com";
pub(crate) const DEEZER_GW_API_URL: &str = "https://www.deezer.com/ajax/gw-light.php";
pub(crate) const DEEZER_MEDIA_URL: &str = "https://media.deezer.com/v1/get_url";
pub(crate) const MAX_DEEZER_JSON_BYTES: usize = 8 * 1024 * 1024;

#[derive(Debug, Clone, Default)]
pub(crate) struct DeezerGwContext {
    pub api_token: String,
    pub sid: String,
    pub account_lang: Option<String>,
}

/// First-class native Deezer client with persisted `0o600` ARL session and native FLAC decryption.
#[derive(Clone)]
pub struct DeezerClient {
    pub(crate) http: Client,
    pub(crate) paths: CorePaths,
    pub(crate) session: Arc<RwLock<Option<DeezerSession>>>,
    pub(crate) gw_ctx: Arc<RwLock<DeezerGwContext>>,
    pub(crate) language: Arc<RwLock<String>>,
}

impl DeezerClient {
    /// Creates a new `DeezerClient`, loading any persisted `deezer_session.json` if present.
    pub fn new(http: Client, paths: CorePaths) -> Self {
        let loaded = DeezerSession::load(&paths);
        Self::with_session(http, paths, loaded)
    }

    pub fn with_session(http: Client, paths: CorePaths, session: Option<DeezerSession>) -> Self {
        Self {
            http,
            paths,
            session: Arc::new(RwLock::new(session)),
            gw_ctx: Arc::new(RwLock::new(DeezerGwContext::default())),
            language: Arc::new(RwLock::new("en".to_string())),
        }
    }

    pub fn with_language(self, lang: &str) -> Self {
        if let Ok(mut guard) = self.language.try_write() {
            *guard = normalize_deezer_lang(lang);
        }
        self
    }

    pub async fn set_language(&self, lang: &str) {
        let normalized = normalize_deezer_lang(lang);
        let changed = {
            let mut guard = self.language.write().await;
            if *guard != normalized {
                *guard = normalized;
                true
            } else {
                false
            }
        };
        if changed {
            *self.gw_ctx.write().await = DeezerGwContext::default();
        }
    }

    pub fn is_authenticated_sync(&self) -> bool {
        self.session
            .try_read()
            .map(|g| g.as_ref().is_some_and(|s| !s.arl.trim().is_empty()))
            .unwrap_or(false)
    }

    pub async fn is_authenticated(&self) -> bool {
        self.session
            .read()
            .await
            .as_ref()
            .is_some_and(|s| !s.arl.trim().is_empty())
    }

    pub fn cached_profile_sync(&self) -> Option<crate::providers::catalog::AccountProfile> {
        self.session
            .try_read()
            .ok()
            .and_then(|g| g.as_ref().map(DeezerSession::to_account_profile))
    }

    pub async fn clear_session(&self) {
        *self.session.write().await = None;
        *self.gw_ctx.write().await = DeezerGwContext::default();
        let _ = DeezerSession::clear(&self.paths);
    }

    pub(crate) async fn require_session(&self) -> Result<DeezerSession> {
        self.session
            .read()
            .await
            .clone()
            .filter(|s| !s.arl.trim().is_empty())
            .ok_or_else(|| CoreError::auth_required("Sign in to Deezer first").into())
    }

    pub(crate) async fn language_header(&self) -> String {
        let lang = self.language.read().await.clone();
        match lang.as_str() {
            "tr" => "tr-TR,tr;q=0.9,en;q=0.5".to_string(),
            "ru" => "ru-RU,ru;q=0.9,en;q=0.5".to_string(),
            _ => "en-US,en;q=0.9".to_string(),
        }
    }

    /// Performs a public Deezer REST API GET request (`https://api.deezer.com/<path>`).
    pub(crate) async fn public_get_json(
        &self,
        path: &str,
        query: &[(&str, String)],
    ) -> Result<Value> {
        if let Some(rem) = crate::http::check_host_cooldown("api.deezer.com") {
            return Err(
                CoreError::rate_limited(Some(rem), "Deezer rate-limit cooldown active").into(),
            );
        }
        let url = format!("{DEEZER_PUBLIC_API_BASE}/{}", path.trim_start_matches('/'));
        let accept_lang = self.language_header().await;
        let resp = self
            .http
            .get(&url)
            .header("Accept-Language", accept_lang)
            .query(query)
            .send()
            .await
            .map_err(|err| CoreError::from_reqwest("deezer", &err))?;
        let data = parse_deezer_json_response(resp, path).await?;
        if let Some(err_obj) = data.get("error").filter(|v| !v.is_null()) {
            let code = err_obj.get("code").and_then(Value::as_u64).unwrap_or(0);
            let msg = err_obj
                .get("message")
                .and_then(Value::as_str)
                .unwrap_or("Deezer API error");
            if code == 4 {
                let cooldown = std::time::Duration::from_secs(5);
                crate::http::record_host_cooldown("api.deezer.com", cooldown);
                return Err(CoreError::rate_limited(
                    Some(cooldown),
                    format!("Deezer quota: {msg}"),
                )
                .into());
            }
            return Err(anyhow!("Deezer {path} error ({code}): {msg}"));
        }
        Ok(data)
    }

    /// Calls Deezer's authenticated private gateway (`gw-light.php`), automatically refreshing
    /// CSRF `api_token` and `sid` cookie once when expired.
    pub(crate) async fn gw_call(&self, method: &str, body: Value) -> Result<Value> {
        let mut session = self.require_session().await?;
        let mut ctx = self.gw_ctx.read().await.clone();
        if ctx.api_token.is_empty() {
            let (refreshed, fresh_ctx) = self.fetch_user_data_with_arl(&session.arl).await?;
            session = refreshed;
            ctx = fresh_ctx;
        }

        let first = self
            .gw_call_once(&session.arl, &ctx, method, body.clone())
            .await?;
        if !gw_needs_token_refresh(&first) {
            return extract_gw_results(first, method);
        }

        let (refreshed, fresh_ctx) = self.fetch_user_data_with_arl(&session.arl).await?;
        let second = self
            .gw_call_once(&refreshed.arl, &fresh_ctx, method, body)
            .await?;
        extract_gw_results(second, method)
    }

    async fn gw_call_once(
        &self,
        arl: &str,
        ctx: &DeezerGwContext,
        method: &str,
        body: Value,
    ) -> Result<Value> {
        let lang = self.language.read().await.clone();
        let cookie = if ctx.sid.is_empty() {
            format!("arl={arl}; dz_lang={lang}")
        } else {
            format!("arl={arl}; sid={}; dz_lang={lang}", ctx.sid)
        };
        let accept_lang = self.language_header().await;
        let resp = self
            .http
            .post(DEEZER_GW_API_URL)
            .query(&[
                ("method", method),
                ("input", "3"),
                ("api_version", "1.0"),
                ("api_token", ctx.api_token.as_str()),
            ])
            .header("Cookie", cookie)
            .header("Accept-Language", accept_lang)
            .header("Origin", "https://www.deezer.com")
            .header("Referer", "https://www.deezer.com/")
            .json(&body)
            .send()
            .await
            .map_err(|err| CoreError::from_reqwest("deezer", &err))?;

        if let Some(new_sid) = extract_sid_cookie(&resp) {
            let mut guard = self.gw_ctx.write().await;
            guard.sid = new_sid;
        }
        parse_deezer_json_response(resp, method).await
    }

    /// Calls Deezer's public gateway (`gw-light.php`) without an ARL cookie so public editorial
    /// pages (`channels/*`) honor Sonata's active `Accept-Language` / `dz_lang` even if the user's
    /// Deezer web account profile is set to a different language.
    pub(crate) async fn gw_call_public_localized(
        &self,
        method: &str,
        body: Value,
    ) -> Result<Value> {
        let lang = self.language.read().await.clone();
        let accept_lang = self.language_header().await;
        let ud_resp = self
            .http
            .post(DEEZER_GW_API_URL)
            .query(&[
                ("method", "deezer.getUserData"),
                ("input", "3"),
                ("api_version", "1.0"),
                ("api_token", ""),
            ])
            .header("Cookie", format!("dz_lang={lang}"))
            .header("Accept-Language", &accept_lang)
            .header("Origin", "https://www.deezer.com")
            .header("Referer", "https://www.deezer.com/")
            .json(&json!({}))
            .send()
            .await
            .map_err(|err| CoreError::from_reqwest("deezer", &err))?;

        let sid = extract_sid_cookie(&ud_resp).unwrap_or_default();
        let ud_raw = parse_deezer_json_response(ud_resp, "deezer.getUserData").await?;
        let ud_results = extract_gw_results(ud_raw, "deezer.getUserData")?;
        let api_token = ud_results
            .get("checkForm")
            .and_then(Value::as_str)
            .unwrap_or_default()
            .trim()
            .to_string();

        let cookie = if sid.is_empty() {
            format!("dz_lang={lang}")
        } else {
            format!("sid={sid}; dz_lang={lang}")
        };
        let resp = self
            .http
            .post(DEEZER_GW_API_URL)
            .query(&[
                ("method", method),
                ("input", "3"),
                ("api_version", "1.0"),
                ("api_token", api_token.as_str()),
            ])
            .header("Cookie", cookie)
            .header("Accept-Language", &accept_lang)
            .header("Origin", "https://www.deezer.com")
            .header("Referer", "https://www.deezer.com/")
            .json(&body)
            .send()
            .await
            .map_err(|err| CoreError::from_reqwest("deezer", &err))?;

        let raw = parse_deezer_json_response(resp, method).await?;
        extract_gw_results(raw, method)
    }

    pub(crate) async fn fetch_user_data_with_arl(
        &self,
        arl: &str,
    ) -> Result<(DeezerSession, DeezerGwContext)> {
        let clean_arl = arl.trim();
        let lang = self.language.read().await.clone();
        let accept_lang = self.language_header().await;
        let resp = self
            .http
            .post(DEEZER_GW_API_URL)
            .query(&[
                ("method", "deezer.getUserData"),
                ("input", "3"),
                ("api_version", "1.0"),
                ("api_token", ""),
            ])
            .header("Cookie", format!("arl={clean_arl}; dz_lang={lang}"))
            .header("Accept-Language", accept_lang)
            .header("Origin", "https://www.deezer.com")
            .header("Referer", "https://www.deezer.com/")
            .json(&json!({}))
            .send()
            .await
            .map_err(|err| CoreError::from_reqwest("deezer", &err))?;

        let sid = extract_sid_cookie(&resp).unwrap_or_default();
        let raw = parse_deezer_json_response(resp, "deezer.getUserData").await?;
        let results = extract_gw_results(raw, "deezer.getUserData")?;
        let session = auth::parse_session_from_user_data(clean_arl, &results)?;
        let api_token = results
            .get("checkForm")
            .and_then(Value::as_str)
            .unwrap_or_default()
            .trim()
            .to_string();
        let account_lang = results
            .get("SETTING_LANG")
            .or_else(|| results.pointer("/USER/OPTIONS/lang"))
            .and_then(Value::as_str)
            .map(normalize_deezer_lang);
        let ctx = DeezerGwContext {
            api_token,
            sid,
            account_lang,
        };

        *self.session.write().await = Some(session.clone());
        *self.gw_ctx.write().await = ctx.clone();
        let _ = session.save(&self.paths);
        Ok((session, ctx))
    }
}

pub(crate) fn extract_sid_cookie(resp: &reqwest::Response) -> Option<String> {
    for val in resp.headers().get_all(reqwest::header::SET_COOKIE) {
        let Ok(raw) = val.to_str() else {
            continue;
        };
        for part in raw.split(';') {
            let trimmed = part.trim();
            if let Some(sid) = trimmed.strip_prefix("sid=") {
                let clean = sid.trim();
                if !clean.is_empty() {
                    return Some(clean.to_string());
                }
            }
        }
    }
    None
}

pub(crate) fn gw_needs_token_refresh(val: &Value) -> bool {
    let Some(err) = val.get("error") else {
        return false;
    };
    if let Some(obj) = err.as_object() {
        return obj.contains_key("VALID_TOKEN_REQUIRED") || obj.contains_key("GATEWAY_ERROR");
    }
    false
}

pub(crate) fn extract_gw_results(val: Value, method: &str) -> Result<Value> {
    if let Some(err) = val.get("error") {
        let has_error = match err {
            Value::Array(arr) => !arr.is_empty(),
            Value::Object(obj) => !obj.is_empty(),
            Value::String(s) => !s.trim().is_empty(),
            Value::Null | Value::Bool(false) => false,
            _ => true,
        };
        if has_error {
            if let Some(obj) = err.as_object() {
                if obj.contains_key("NEED_API_AUTH_REQUIRED")
                    || obj.contains_key("USER_NOT_LOGGED_IN")
                {
                    return Err(
                        CoreError::auth_required("Deezer session expired; sign in again").into(),
                    );
                }
            }
            return Err(anyhow!("Deezer {method} failed: {err}"));
        }
    }
    Ok(val.get("results").cloned().unwrap_or(Value::Null))
}

pub(crate) async fn parse_deezer_json_response(
    resp: reqwest::Response,
    path: &str,
) -> Result<Value> {
    let status = resp.status();
    if !status.is_success() {
        let retry_after = crate::http::parse_retry_after(resp.headers());
        let body = read_response_bytes_limited(resp, 8192, "deezer")
            .await
            .unwrap_or_default();
        let text = String::from_utf8_lossy(&body);
        if status == reqwest::StatusCode::UNAUTHORIZED {
            return Err(CoreError::auth_required("Deezer session expired; sign in again").into());
        }
        if status == reqwest::StatusCode::TOO_MANY_REQUESTS {
            let cooldown = retry_after.unwrap_or(std::time::Duration::from_secs(5));
            crate::http::record_host_cooldown("api.deezer.com", cooldown);
            return Err(CoreError::rate_limited(
                retry_after.or(Some(cooldown)),
                "HTTP 429 from Deezer",
            )
            .into());
        }
        return Err(anyhow!("Deezer {path} failed ({status}): {text}"));
    }
    Ok(read_response_json_limited(resp, MAX_DEEZER_JSON_BYTES, "deezer").await?)
}

fn normalize_deezer_lang(lang: &str) -> String {
    let lower = lang.trim().to_ascii_lowercase();
    if lower.starts_with("tr") {
        "tr".to_string()
    } else if lower.starts_with("ru") {
        "ru".to_string()
    } else {
        "en".to_string()
    }
}

pub(crate) fn deezer_id_str(val: &Value) -> Option<String> {
    if let Some(s) = val.as_str() {
        let t = s.trim();
        (!t.is_empty() && t != "0").then(|| t.to_string())
    } else if let Some(n) = val.as_u64() {
        (n > 0).then(|| n.to_string())
    } else {
        val.as_i64().filter(|&n| n > 0).map(|n| n.to_string())
    }
}

pub(crate) fn format_deezer_track_id(raw_id: &str) -> String {
    format!("{DEEZER_TRACK_PREFIX}{}", raw_id.trim())
}

pub(crate) fn format_deezer_album_id(raw_id: &str) -> String {
    format!("{DEEZER_ALBUM_PREFIX}{}", raw_id.trim())
}

pub(crate) fn format_deezer_playlist_id(raw_id: &str) -> String {
    format!("{DEEZER_PLAYLIST_PREFIX}{}", raw_id.trim())
}

pub(crate) fn format_deezer_artist_id(raw_id: &str) -> String {
    format!("{DEEZER_ARTIST_PREFIX}{}", raw_id.trim())
}

pub(crate) fn format_deezer_mix_id(raw_id: &str) -> String {
    format!("{DEEZER_MIX_PREFIX}{}", raw_id.trim())
}

pub(crate) fn format_deezer_genre_id(raw_id: &str) -> String {
    format!("{DEEZER_GENRE_PREFIX}{}", raw_id.trim())
}

pub(crate) fn format_deezer_artist_radio_id(raw_id: &str) -> String {
    format!("{DEEZER_ARTIST_RADIO_PREFIX}{}", raw_id.trim())
}

const DEEZER_EMPTY_MD5: &str = "d41d8cd98f00b204e9800998ecf8427e";

pub(crate) fn deezer_cover_url(md5: &str, size: u32) -> Option<String> {
    let clean = md5.split(',').next().unwrap_or(md5).trim();
    if clean.is_empty() || clean == "0" || clean.eq_ignore_ascii_case(DEEZER_EMPTY_MD5) {
        return None;
    }
    Some(format!(
        "https://cdn-images.dzcdn.net/images/cover/{clean}/{size}x{size}-000000-80-0-0.jpg"
    ))
}

pub(crate) fn deezer_artist_image_url(md5: &str, size: u32) -> Option<String> {
    let clean = md5.split(',').next().unwrap_or(md5).trim();
    if clean.is_empty() || clean == "0" || clean.eq_ignore_ascii_case(DEEZER_EMPTY_MD5) {
        return None;
    }
    Some(format!(
        "https://cdn-images.dzcdn.net/images/artist/{clean}/{size}x{size}-000000-80-0-0.jpg"
    ))
}

pub(crate) fn deezer_playlist_pic_url(
    md5: &str,
    pic_type: Option<&str>,
    size: u32,
) -> Option<String> {
    let trimmed = md5.trim();
    if trimmed.is_empty() || trimmed == "0" || trimmed.eq_ignore_ascii_case(DEEZER_EMPTY_MD5) {
        return None;
    }
    if trimmed.starts_with("https://") || trimmed.starts_with("http://") {
        return (!trimmed.contains(DEEZER_EMPTY_MD5)).then(|| trimmed.to_string());
    }
    // Deezer auto-collage playlists sometimes store comma-separated cover hashes; pick the first valid hash.
    let first_hash = trimmed
        .split(',')
        .map(str::trim)
        .find(|s| !s.is_empty() && *s != "0" && !s.eq_ignore_ascii_case(DEEZER_EMPTY_MD5))?;
    let kind = match pic_type.map(str::trim).unwrap_or("playlist") {
        "cover" => "cover",
        "artist" => "artist",
        "user" => "user",
        "misc" => "misc",
        _ => "playlist",
    };
    Some(format!(
        "https://cdn-images.dzcdn.net/images/{kind}/{first_hash}/{size}x{size}-000000-80-0-0.jpg"
    ))
}

pub(crate) fn extract_deezer_public_image(val: &Value) -> Option<String> {
    for key in [
        "cover_xl",
        "picture_xl",
        "cover_big",
        "picture_big",
        "cover_medium",
        "picture_medium",
        "cover",
        "picture",
    ] {
        if let Some(url) = val.get(key).and_then(Value::as_str).map(str::trim) {
            if (url.starts_with("https://") || url.starts_with("http://"))
                && !url.contains(DEEZER_EMPTY_MD5)
            {
                return Some(url.to_string());
            }
        }
    }
    if let Some(md5) = val.get("md5_image").and_then(Value::as_str) {
        return deezer_cover_url(md5, 500);
    }
    None
}

/// Parses a Deezer public API track JSON object (`api.deezer.com`) into a canonical `Track`.
pub(crate) fn parse_deezer_public_track(
    val: &Value,
    fallback_album: Option<&Value>,
) -> Option<Track> {
    let raw_id = val.get("id").and_then(deezer_id_str)?;
    let title = val
        .get("title")
        .or_else(|| val.get("title_short"))
        .and_then(Value::as_str)?
        .trim()
        .to_string();
    if title.is_empty() {
        return None;
    }
    let album_obj = val.get("album").or(fallback_album);
    let artist = val
        .pointer("/artist/name")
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
        .and_then(deezer_id_str)
        .map(|id| format_deezer_album_id(&id));
    let thumbnail_url = album_obj
        .and_then(extract_deezer_public_image)
        .or_else(|| extract_deezer_public_image(val));
    let duration_secs = val
        .get("duration")
        .and_then(Value::as_u64)
        .filter(|&d| d > 0);
    let is_explicit = val
        .get("explicit_lyrics")
        .and_then(Value::as_bool)
        .unwrap_or(false);

    Some(Track {
        id: format_deezer_track_id(&raw_id),
        title,
        artist,
        album,
        duration_secs,
        thumbnail_url,
        source: ProviderSource::Deezer,
        audio_badge: None,
        set_video_id: None,
        liked: false,
        album_id,
        is_explicit,
    })
}

/// Parses a Deezer private gateway (`gw-light.php`) song object (`SNG_ID`, `SNG_TITLE`, ...) into `Track`.
pub(crate) fn parse_deezer_gw_track(val: &Value) -> Option<Track> {
    let raw_id = val.get("SNG_ID").and_then(deezer_id_str)?;
    let base_title = val.get("SNG_TITLE").and_then(Value::as_str)?.trim();
    if base_title.is_empty() {
        return None;
    }
    let version = val
        .get("VERSION")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty());
    let title = match version {
        Some(v)
            if !base_title
                .to_ascii_lowercase()
                .contains(&v.to_ascii_lowercase()) =>
        {
            format!("{base_title} {v}")
        }
        _ => base_title.to_string(),
    };
    let artist = val
        .get("ART_NAME")
        .and_then(Value::as_str)
        .map(str::trim)
        .unwrap_or_default()
        .to_string();
    let album = val
        .get("ALB_TITLE")
        .and_then(Value::as_str)
        .map(str::trim)
        .unwrap_or_default()
        .to_string();
    let album_id = val
        .get("ALB_ID")
        .and_then(deezer_id_str)
        .map(|id| format_deezer_album_id(&id));
    let thumbnail_url = val
        .get("ALB_PICTURE")
        .and_then(Value::as_str)
        .and_then(|md5| deezer_cover_url(md5, 500));
    let duration_secs = val
        .get("DURATION")
        .and_then(|v| {
            v.as_u64()
                .or_else(|| v.as_str().and_then(|s| s.trim().parse::<u64>().ok()))
        })
        .filter(|&d| d > 0);
    let is_explicit = val
        .get("EXPLICIT_LYRICS")
        .and_then(|v| {
            v.as_str()
                .map(|s| s == "1" || s == "4")
                .or_else(|| v.as_u64().map(|n| n == 1 || n == 4))
                .or_else(|| v.as_bool())
        })
        .unwrap_or(false);
    let has_hires_flac = val
        .get("FILESIZE_FLAC_24")
        .and_then(|v| {
            v.as_u64()
                .or_else(|| v.as_str().and_then(|s| s.trim().parse::<u64>().ok()))
        })
        .is_some_and(|n| n > 0);
    let has_flac = val
        .get("FILESIZE_FLAC")
        .and_then(|v| {
            v.as_u64()
                .or_else(|| v.as_str().and_then(|s| s.trim().parse::<u64>().ok()))
        })
        .is_some_and(|n| n > 0);
    let audio_badge = if has_hires_flac {
        Some("FLAC Hi-Res".to_string())
    } else if has_flac {
        Some("FLAC".to_string())
    } else {
        None
    };

    Some(Track {
        id: format_deezer_track_id(&raw_id),
        title,
        artist,
        album,
        duration_secs,
        thumbnail_url,
        source: ProviderSource::Deezer,
        audio_badge,
        set_video_id: None,
        liked: false,
        album_id,
        is_explicit,
    })
}
