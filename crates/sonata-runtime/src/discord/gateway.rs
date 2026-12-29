//! Discord Gateway v10 WebSocket Rich Presence client mirroring Android's `DiscordRpcClient.kt`.
//!
//! 1. **Session Lifecycle**: Connects to `wss://gateway.discord.gg/?v=10&encoding=json`,
//!    authenticates via OAuth2 `IDENTIFY` (`op: 2`, `token: "Bearer <access_token>"`), maintains
//!    jittered `HEARTBEAT` (`op: 1` / `op: 11`), supports `RESUME` (`op: 6`), and performs one-shot
//!    OAuth `refresh_token` recovery on `4004` / HTTP `401`.
//! 2. **External Artwork Proxying**: Resolves public `https://` cover URLs through
//!    `/api/v10/applications/{id}/external-assets` into `mp:...` asset references with LRU caching
//!    and `429` / failure cooldowns.
//! 3. **Throttled Presence Updates**: Sends `op: 3` (`PRESENCE_UPDATE`) frames with a `4s` minimum
//!    interval, Unix millisecond timestamps, and Android/Desktop-parity `buttons` + `metadata.button_urls`.

use super::oauth::{
    bearer_token, clear_discord_session_at, redact_discord_text, refresh_access_token_detailed,
    save_discord_session_at, token_fingerprint, DiscordOAuthSession, RefreshTokenError,
};
use super::{DiscordActivity, DiscordRpcStatus, DEFAULT_SONATA_DISCORD_APP_ID};
use futures_util::{SinkExt, StreamExt};
use serde_json::{json, Value};
use std::collections::{HashMap, HashSet};
use std::path::Path;
use std::time::Duration;
use tokio::sync::{mpsc, watch};
use tokio::time::{sleep_until, Instant};
use tokio_tungstenite::tungstenite::protocol::frame::coding::CloseCode;
use tokio_tungstenite::tungstenite::protocol::CloseFrame;
use tokio_tungstenite::tungstenite::{Error as WsError, Message};

pub const DISCORD_GATEWAY_URL: &str = "wss://gateway.discord.gg/?v=10&encoding=json";
pub const DISCORD_API_BASE_URL: &str = "https://discord.com/api/v10";

pub(crate) const OP_DISPATCH: u64 = 0;
pub(crate) const OP_HEARTBEAT: u64 = 1;
pub(crate) const OP_IDENTIFY: u64 = 2;
pub(crate) const OP_PRESENCE_UPDATE: u64 = 3;
pub(crate) const OP_RESUME: u64 = 6;
pub(crate) const OP_RECONNECT: u64 = 7;
pub(crate) const OP_INVALID_SESSION: u64 = 9;
pub(crate) const OP_HELLO: u64 = 10;
pub(crate) const OP_HEARTBEAT_ACK: u64 = 11;

pub(crate) const FATAL_AUTH_CLOSE_CODE: u16 = 4004;
pub(crate) const CLOSE_RATE_LIMITED: u16 = 4008;
const CLOSE_RECONNECT: u16 = 4000;

const DEFAULT_HEARTBEAT_INTERVAL_MS: u64 = 41_250;
const MIN_HEARTBEAT_INTERVAL_MS: u64 = 5_000;
const BASE_RECONNECT_DELAY_MS: u64 = 1_500;
const MAX_RECONNECT_DELAY_MS: u64 = 30_000;
const RATE_LIMITED_MIN_DELAY_MS: u64 = 15_000;
const SESSION_MAX_AGE: Duration = Duration::from_secs(5 * 60);
pub(crate) const PRESENCE_MIN_INTERVAL: Duration = Duration::from_secs(4);
const ASSET_FAILURE_COOLDOWN: Duration = Duration::from_secs(60);
const MAX_CACHED_ASSETS: usize = 200;
const DEFAULT_PRESENCE_STATUS: &str = "online";

/// Runtime endpoints injected into the Gateway actor (overridable in integration tests).
#[derive(Debug, Clone)]
pub struct GatewayEndpoints {
    pub gateway_url: String,
    pub api_base_url: String,
    pub token_url: String,
}

impl Default for GatewayEndpoints {
    fn default() -> Self {
        Self {
            gateway_url: DISCORD_GATEWAY_URL.to_string(),
            api_base_url: DISCORD_API_BASE_URL.to_string(),
            token_url: super::oauth::DISCORD_OAUTH_TOKEN_URL.to_string(),
        }
    }
}

/// Desired Gateway state produced either from `DiscordPlaybackState` (TUI) or a pre-built
/// `DiscordActivity` (Desktop GPUI).
#[derive(Debug, Clone, Default, PartialEq)]
pub(crate) struct DesiredPresence {
    pub enabled: bool,
    pub activity: Option<DiscordActivity>,
}

/// Normalizes an `external_asset_path` or `media.discordapp.net` URL to Discord's `mp:` form.
pub fn normalize_external_asset_image(raw: &str) -> String {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return String::new();
    }
    if trimmed.starts_with("mp:") {
        trimmed.to_string()
    } else if let Some(rest) = trimmed.strip_prefix("https://media.discordapp.net/") {
        format!("mp:{rest}")
    } else if let Some(rest) = trimmed.strip_prefix("http://media.discordapp.net/") {
        format!("mp:{rest}")
    } else {
        format!("mp:{trimmed}")
    }
}

/// Returns `Some(asset)` when `raw` is already directly usable as a Gateway image key (`mp:` or
/// `media.discordapp.net` or non-URL application asset key).
pub(crate) fn resolve_direct_discord_asset(raw: &str) -> Option<String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    if trimmed.starts_with("mp:")
        || trimmed.starts_with("https://media.discordapp.net/")
        || trimmed.starts_with("http://media.discordapp.net/")
    {
        return Some(normalize_external_asset_image(trimmed));
    }
    if !trimmed.starts_with("http://") && !trimmed.starts_with("https://") {
        // Short application asset key (e.g. "sonata", "deezer", "youtube").
        return Some(trimmed.to_string());
    }
    None
}

/// Parses `external_asset_path` from Discord `/external-assets` JSON response.
pub fn parse_external_asset_path(raw_body: &str) -> Option<String> {
    let value: Value = serde_json::from_str(raw_body).ok()?;
    let path = if let Some(arr) = value.as_array() {
        arr.first()?.get("external_asset_path")?.as_str()?
    } else {
        value.get("external_asset_path")?.as_str()?
    };
    let trimmed = path.trim();
    (!trimmed.is_empty()).then(|| trimmed.to_string())
}

/// Builds the Gateway `op: 1` (`HEARTBEAT`) JSON frame.
pub fn build_heartbeat_payload(sequence: Option<u64>) -> Value {
    json!({
        "op": OP_HEARTBEAT,
        "d": sequence,
    })
}

/// Builds the Gateway `op: 2` (`IDENTIFY`) JSON frame for Social Layer OAuth2 sessions.
pub fn build_oauth_identify_payload(access_token: &str) -> Value {
    let os_name = if cfg!(target_os = "macos") {
        "macOS"
    } else if cfg!(target_os = "windows") {
        "Windows"
    } else {
        "Linux"
    };
    json!({
        "op": OP_IDENTIFY,
        "d": {
            "token": bearer_token(access_token),
            "intents": 0,
            "properties": {
                "os": os_name,
                "browser": "Discord Client",
                "device": DEFAULT_SONATA_DISCORD_APP_ID,
            },
            "compress": false,
        }
    })
}

/// Builds the Gateway `op: 6` (`RESUME`) JSON frame.
pub fn build_resume_payload(access_token: &str, session_id: &str, sequence: u64) -> Value {
    json!({
        "op": OP_RESUME,
        "d": {
            "token": bearer_token(access_token),
            "session_id": session_id,
            "seq": sequence,
        }
    })
}

/// Builds the Gateway `op: 3` (`PRESENCE_UPDATE`) JSON frame.
///
/// Formats `buttons` as label strings paired with `metadata.button_urls` and ensures raw
/// `https://` artwork URLs are never placed directly into `assets.large_image`.
pub fn build_gateway_presence_payload(
    activity: Option<&DiscordActivity>,
    resolved_large_image: Option<&str>,
    presence_status: &str,
) -> Value {
    let mut activities: Vec<Value> = Vec::new();
    if let Some(act) = activity {
        let mut obj = serde_json::Map::new();
        let name = act
            .name
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .unwrap_or("Sonata");
        obj.insert("name".to_string(), json!(name));
        obj.insert("type".to_string(), json!(act.activity_type));
        obj.insert(
            "application_id".to_string(),
            json!(DEFAULT_SONATA_DISCORD_APP_ID),
        );
        if let Some(details) = act.details.as_deref().filter(|s| !s.trim().is_empty()) {
            obj.insert("details".to_string(), json!(details));
        }
        if let Some(state) = act.state.as_deref().filter(|s| !s.trim().is_empty()) {
            obj.insert("state".to_string(), json!(state));
        }
        if let Some(display_type) = act.status_display_type {
            obj.insert("status_display_type".to_string(), json!(display_type));
        }
        if let Some(ts) = act.timestamps {
            let mut ts_obj = serde_json::Map::new();
            ts_obj.insert("start".to_string(), json!(ts.start));
            if let Some(end) = ts.end {
                ts_obj.insert("end".to_string(), json!(end));
            }
            obj.insert("timestamps".to_string(), Value::Object(ts_obj));
        }

        let mut assets_obj = serde_json::Map::new();
        let large_img = resolved_large_image
            .and_then(resolve_direct_discord_asset)
            .or_else(|| {
                act.assets
                    .as_ref()
                    .and_then(|a| a.large_image.as_deref())
                    .and_then(resolve_direct_discord_asset)
            });
        if let Some(img) = large_img {
            assets_obj.insert("large_image".to_string(), json!(img));
        }
        if let Some(act_assets) = act.assets.as_ref() {
            if let Some(large_text) = act_assets
                .large_text
                .as_deref()
                .filter(|s| !s.trim().is_empty())
            {
                assets_obj.insert("large_text".to_string(), json!(large_text));
            }
            if let Some(small_img) = act_assets
                .small_image
                .as_deref()
                .and_then(resolve_direct_discord_asset)
            {
                assets_obj.insert("small_image".to_string(), json!(small_img));
            }
            if let Some(small_text) = act_assets
                .small_text
                .as_deref()
                .filter(|s| !s.trim().is_empty())
            {
                assets_obj.insert("small_text".to_string(), json!(small_text));
            }
        }
        if !assets_obj.is_empty() {
            obj.insert("assets".to_string(), Value::Object(assets_obj));
        }

        if !act.buttons.is_empty() {
            let labels: Vec<&str> = act.buttons.iter().map(|b| b.label.as_str()).collect();
            let urls: Vec<&str> = act.buttons.iter().map(|b| b.url.as_str()).collect();
            obj.insert("buttons".to_string(), json!(labels));
            obj.insert("metadata".to_string(), json!({ "button_urls": urls }));
        }

        activities.push(Value::Object(obj));
    }

    let status = match presence_status {
        "online" | "idle" | "dnd" | "invisible" => presence_status,
        _ => DEFAULT_PRESENCE_STATUS,
    };
    json!({
        "op": OP_PRESENCE_UPDATE,
        "d": {
            "since": 0,
            "activities": activities,
            "status": status,
            "afk": false,
        }
    })
}

fn extract_visible_presence_status(ready_data: Option<&Value>) -> String {
    let allowed = ["online", "idle", "dnd", "invisible"];
    if let Some(st) = ready_data
        .and_then(|d| d.get("user_settings"))
        .and_then(|u| u.get("status"))
        .and_then(Value::as_str)
        .map(|s| s.trim().to_ascii_lowercase())
        .filter(|s| allowed.contains(&s.as_str()))
    {
        return st;
    }
    if let Some(sessions) = ready_data
        .and_then(|d| d.get("sessions"))
        .and_then(Value::as_array)
    {
        for sess in sessions {
            if let Some(st) = sess
                .get("status")
                .and_then(Value::as_str)
                .map(|s| s.trim().to_ascii_lowercase())
                .filter(|s| allowed.contains(&s.as_str()))
            {
                return st;
            }
        }
    }
    DEFAULT_PRESENCE_STATUS.to_string()
}

fn extract_ready_username(ready_data: Option<&Value>) -> Option<String> {
    let user = ready_data?.get("user")?;
    for key in ["global_name", "username"] {
        if let Some(name) = user
            .get(key)
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty())
        {
            return Some(name.to_string());
        }
    }
    None
}

fn normalize_resume_gateway_url(raw: &str) -> Option<String> {
    let trimmed = raw.trim();
    if !(trimmed.starts_with("wss://") || trimmed.starts_with("ws://")) {
        return None;
    }
    if trimmed.contains("v=") {
        Some(trimmed.to_string())
    } else {
        Some(format!(
            "{}/?v=10&encoding=json",
            trimmed.trim_end_matches('/')
        ))
    }
}

struct ExternalAssetCache {
    entries: HashMap<String, String>,
    cooldowns: HashMap<String, Instant>,
    in_flight: HashSet<String>,
}

impl ExternalAssetCache {
    fn new() -> Self {
        Self {
            entries: HashMap::new(),
            cooldowns: HashMap::new(),
            in_flight: HashSet::new(),
        }
    }

    fn get(&self, url: &str) -> Option<&str> {
        self.entries.get(url).map(String::as_str)
    }

    fn should_fetch(&self, url: &str, now: Instant) -> bool {
        if self.entries.contains_key(url) || self.in_flight.contains(url) {
            return false;
        }
        self.cooldowns.get(url).is_none_or(|until| now >= *until)
    }

    fn mark_in_flight(&mut self, url: String) {
        self.in_flight.insert(url);
    }

    fn record_found(&mut self, url: String, asset_path: String) {
        self.in_flight.remove(&url);
        self.cooldowns.remove(&url);
        if self.entries.len() >= MAX_CACHED_ASSETS && !self.entries.contains_key(&url) {
            if let Some(evict) = self.entries.keys().next().cloned() {
                self.entries.remove(&evict);
            }
        }
        self.entries.insert(url, asset_path);
    }

    fn record_failed(&mut self, url: String, cooldown: Duration) {
        self.in_flight.remove(&url);
        self.cooldowns.insert(url, Instant::now() + cooldown);
    }
}

enum AssetFetchResult {
    Found(String),
    Failed(Duration),
}

async fn fetch_external_asset(
    http: reqwest::Client,
    api_base_url: String,
    access_token: String,
    artwork_url: String,
) -> (String, AssetFetchResult) {
    let endpoint = format!(
        "{}/applications/{DEFAULT_SONATA_DISCORD_APP_ID}/external-assets",
        api_base_url.trim_end_matches('/')
    );
    let body = json!({ "urls": [artwork_url] });
    let resp = match http
        .post(&endpoint)
        .header(reqwest::header::AUTHORIZATION, bearer_token(&access_token))
        .header(reqwest::header::CONTENT_TYPE, "application/json")
        .json(&body)
        .send()
        .await
    {
        Ok(r) => r,
        Err(err) => {
            let safe = redact_discord_text(&err.to_string(), Some(&access_token));
            tracing::debug!(error = %safe, "Discord external-assets request failed");
            return (
                artwork_url,
                AssetFetchResult::Failed(ASSET_FAILURE_COOLDOWN),
            );
        }
    };

    if resp.status().as_u16() == 429 {
        let retry_secs = resp
            .headers()
            .get(reqwest::header::RETRY_AFTER)
            .and_then(|v| v.to_str().ok())
            .and_then(|s| s.trim().parse::<f64>().ok())
            .filter(|v| v.is_finite() && *v >= 1.0)
            .unwrap_or(ASSET_FAILURE_COOLDOWN.as_secs() as f64);
        return (
            artwork_url,
            AssetFetchResult::Failed(Duration::from_secs_f64(retry_secs)),
        );
    }
    if !resp.status().is_success() {
        let code = resp.status().as_u16();
        let text = resp.text().await.unwrap_or_default();
        let safe = redact_discord_text(&text.replace('\n', " "), Some(&access_token));
        let preview: String = safe.chars().take(160).collect();
        tracing::debug!(http = code, detail = %preview, "Discord external-assets rejected");
        return (
            artwork_url,
            AssetFetchResult::Failed(ASSET_FAILURE_COOLDOWN),
        );
    }
    let raw = resp.text().await.unwrap_or_default();
    if let Some(ext_path) = parse_external_asset_path(&raw) {
        let normalized = normalize_external_asset_image(&ext_path);
        if !normalized.is_empty() {
            return (artwork_url, AssetFetchResult::Found(normalized));
        }
    }
    (
        artwork_url,
        AssetFetchResult::Failed(ASSET_FAILURE_COOLDOWN),
    )
}

fn jitter_delay(interval_ms: u64) -> Duration {
    let mut byte = [0u8; 1];
    let frac = if getrandom::fill(&mut byte).is_ok() {
        0.1 + 0.8 * (f64::from(byte[0]) / 255.0)
    } else {
        0.5
    };
    Duration::from_millis((interval_ms as f64 * frac).round() as u64)
}

fn set_status(status_tx: &watch::Sender<DiscordRpcStatus>, next: DiscordRpcStatus) {
    status_tx.send_if_modified(|cur| {
        if *cur == next {
            false
        } else {
            *cur = next;
            true
        }
    });
}

fn is_http_401(err: &WsError) -> bool {
    matches!(err, WsError::Http(resp) if resp.status().as_u16() == 401)
}

struct SessionState {
    session_id: Option<String>,
    resume_gateway_url: Option<String>,
    last_sequence: Option<u64>,
    last_disconnected_at: Option<Instant>,
    presence_status: String,
    reconnect_attempts: u32,
    refresh_attempted_for_token: bool,
    auth_rejected: bool,
}

impl SessionState {
    fn new() -> Self {
        Self {
            session_id: None,
            resume_gateway_url: None,
            last_sequence: None,
            last_disconnected_at: None,
            presence_status: DEFAULT_PRESENCE_STATUS.to_string(),
            reconnect_attempts: 0,
            refresh_attempted_for_token: false,
            auth_rejected: false,
        }
    }

    fn reset_resume(&mut self) {
        self.session_id = None;
        self.resume_gateway_url = None;
        self.last_sequence = None;
        self.last_disconnected_at = None;
    }

    fn can_resume(&self) -> bool {
        let valid_age = self
            .last_disconnected_at
            .is_none_or(|t| t.elapsed() <= SESSION_MAX_AGE);
        valid_age && self.session_id.is_some() && self.last_sequence.is_some()
    }
}

enum ConnOutcome {
    Shutdown,
    Disabled,
    AuthChanged,
    AuthFailed {
        code: Option<u16>,
        reason: String,
    },
    Reconnect {
        delay: Duration,
        clear_resume: bool,
        error: Option<String>,
    },
}

pub(crate) struct GatewayActorArgs {
    pub desired_rx: watch::Receiver<DesiredPresence>,
    pub auth_rx: watch::Receiver<Option<DiscordOAuthSession>>,
    pub auth_tx: watch::Sender<Option<DiscordOAuthSession>>,
    pub reconnect_rx: watch::Receiver<u64>,
    pub shutdown_rx: watch::Receiver<bool>,
    pub status_tx: watch::Sender<DiscordRpcStatus>,
    pub authorizing_rx: watch::Receiver<bool>,
    pub session_path: std::path::PathBuf,
    pub endpoints: GatewayEndpoints,
    pub http: reqwest::Client,
}

/// Long-running background actor maintaining the Discord Gateway v10 WebSocket session.
pub(crate) async fn run_gateway_actor(mut args: GatewayActorArgs) {
    let mut sess = SessionState::new();
    let mut assets = ExternalAssetCache::new();
    let mut last_presence_sent_at: Option<Instant> = None;
    let mut active_token_fp: Option<String> = None;

    loop {
        if *args.shutdown_rx.borrow() {
            break;
        }

        let desired = args.desired_rx.borrow_and_update().clone();
        let auth = args.auth_rx.borrow_and_update().clone();
        let authorizing = *args.authorizing_rx.borrow_and_update();

        let current_fp = auth.as_ref().map(|a| token_fingerprint(&a.access_token));
        if current_fp != active_token_fp {
            active_token_fp = current_fp;
            sess.reset_resume();
            sess.reconnect_attempts = 0;
            sess.refresh_attempted_for_token = false;
            sess.auth_rejected = false;
            last_presence_sent_at = None;
        }

        if authorizing {
            set_status(&args.status_tx, DiscordRpcStatus::Authorizing);
            tokio::select! {
                _ = args.shutdown_rx.changed() => break,
                res = args.authorizing_rx.changed() => { if res.is_err() { break; } }
                res = args.auth_rx.changed() => { if res.is_err() { break; } }
                res = args.desired_rx.changed() => { if res.is_err() { break; } }
            }
            continue;
        }

        if !desired.enabled {
            set_status(&args.status_tx, DiscordRpcStatus::Disabled);
            tokio::select! {
                _ = args.shutdown_rx.changed() => break,
                res = args.desired_rx.changed() => { if res.is_err() { break; } }
                res = args.auth_rx.changed() => { if res.is_err() { break; } }
                res = args.authorizing_rx.changed() => { if res.is_err() { break; } }
                res = args.reconnect_rx.changed() => { if res.is_err() { break; } }
            }
            continue;
        }

        let Some(auth_session) = auth else {
            set_status(&args.status_tx, DiscordRpcStatus::NotSignedIn);
            tokio::select! {
                _ = args.shutdown_rx.changed() => break,
                res = args.auth_rx.changed() => { if res.is_err() { break; } }
                res = args.authorizing_rx.changed() => { if res.is_err() { break; } }
                res = args.desired_rx.changed() => { if res.is_err() { break; } }
                res = args.reconnect_rx.changed() => { if res.is_err() { break; } }
            }
            continue;
        };

        if sess.auth_rejected {
            set_status(&args.status_tx, DiscordRpcStatus::AuthFailed);
            tokio::select! {
                _ = args.shutdown_rx.changed() => break,
                res = args.auth_rx.changed() => { if res.is_err() { break; } }
                res = args.authorizing_rx.changed() => { if res.is_err() { break; } }
                res = args.reconnect_rx.changed() => {
                    if res.is_err() { break; }
                    let _ = args.reconnect_rx.borrow_and_update();
                    sess.auth_rejected = false;
                    sess.refresh_attempted_for_token = false;
                    sess.reconnect_attempts = 0;
                }
            }
            continue;
        }

        let connect_url = if sess.can_resume() {
            sess.resume_gateway_url
                .as_deref()
                .and_then(normalize_resume_gateway_url)
                .unwrap_or_else(|| args.endpoints.gateway_url.clone())
        } else {
            sess.reset_resume();
            args.endpoints.gateway_url.clone()
        };

        set_status(
            &args.status_tx,
            if sess.session_id.is_some() {
                DiscordRpcStatus::Reconnecting
            } else {
                DiscordRpcStatus::Connecting
            },
        );

        let outcome = run_single_connection(
            &connect_url,
            &auth_session,
            &mut sess,
            &mut assets,
            &mut last_presence_sent_at,
            &mut args,
        )
        .await;

        match outcome {
            ConnOutcome::Shutdown => break,
            ConnOutcome::Disabled | ConnOutcome::AuthChanged => continue,
            ConnOutcome::AuthFailed { code, reason } => {
                tracing::warn!(
                    code,
                    fp = %token_fingerprint(&auth_session.access_token),
                    reason = %redact_discord_text(&reason, Some(&auth_session.access_token)),
                    "Discord Gateway auth rejected"
                );
                sess.reset_resume();
                if !sess.refresh_attempted_for_token
                    && !auth_session.refresh_token.trim().is_empty()
                {
                    sess.refresh_attempted_for_token = true;
                    set_status(&args.status_tx, DiscordRpcStatus::Reconnecting);
                    match refresh_access_token_detailed(
                        &args.http,
                        &args.endpoints.token_url,
                        &auth_session.refresh_token,
                        DEFAULT_SONATA_DISCORD_APP_ID,
                    )
                    .await
                    {
                        Ok(mut refreshed) => {
                            if refreshed.username.is_none() {
                                refreshed.username = auth_session.username.clone();
                            }
                            let _ = save_discord_session_at(&args.session_path, &refreshed);
                            active_token_fp = Some(token_fingerprint(&refreshed.access_token));
                            sess.auth_rejected = false;
                            sess.refresh_attempted_for_token = false;
                            sess.reconnect_attempts = 0;
                            let _ = args.auth_tx.send(Some(refreshed));
                            continue;
                        }
                        Err(RefreshTokenError::Permanent {
                            status,
                            error_code,
                            message,
                        }) => {
                            tracing::warn!(
                                http = status,
                                error_code = %error_code.unwrap_or_default(),
                                detail = %redact_discord_text(&message, Some(&auth_session.refresh_token)),
                                "Clearing permanently rejected Discord OAuth2 session"
                            );
                            clear_discord_session_at(&args.session_path);
                        }
                        Err(RefreshTokenError::Transient(err)) => {
                            tracing::warn!(
                                error = %redact_discord_text(&err.to_string(), Some(&auth_session.refresh_token)),
                                "Discord OAuth2 token refresh failed"
                            );
                        }
                    }
                }
                sess.auth_rejected = true;
                set_status(&args.status_tx, DiscordRpcStatus::AuthFailed);
            }
            ConnOutcome::Reconnect {
                delay,
                clear_resume,
                error,
            } => {
                if clear_resume {
                    sess.reset_resume();
                } else {
                    sess.last_disconnected_at = Some(Instant::now());
                }
                set_status(
                    &args.status_tx,
                    match error {
                        Some(msg) => DiscordRpcStatus::Error(msg),
                        None => DiscordRpcStatus::Reconnecting,
                    },
                );
                let deadline = Instant::now() + delay;
                tokio::select! {
                    _ = args.shutdown_rx.changed() => break,
                    res = args.auth_rx.changed() => { if res.is_err() { break; } }
                    res = args.authorizing_rx.changed() => { if res.is_err() { break; } }
                    res = args.reconnect_rx.changed() => {
                        if res.is_err() { break; }
                        let _ = args.reconnect_rx.borrow_and_update();
                        sess.reconnect_attempts = 0;
                    }
                    () = sleep_until(deadline) => {}
                }
            }
        }
    }

    if *args.shutdown_rx.borrow() {
        // Best-effort clear happens inside run_single_connection when closing an active socket.
        set_status(&args.status_tx, DiscordRpcStatus::Disconnected);
    }
    let _ = Path::new("");
}

fn next_backoff_delay(sess: &mut SessionState) -> Duration {
    let shift = sess.reconnect_attempts.min(5);
    sess.reconnect_attempts = sess.reconnect_attempts.saturating_add(1);
    let ms = (BASE_RECONNECT_DELAY_MS << shift).min(MAX_RECONNECT_DELAY_MS);
    Duration::from_millis(ms)
}

async fn run_single_connection(
    connect_url: &str,
    auth_session: &DiscordOAuthSession,
    sess: &mut SessionState,
    assets: &mut ExternalAssetCache,
    last_presence_sent_at: &mut Option<Instant>,
    args: &mut GatewayActorArgs,
) -> ConnOutcome {
    let ws_stream = match tokio::select! {
        biased;
        _ = args.shutdown_rx.changed() => return ConnOutcome::Shutdown,
        res = tokio_tungstenite::connect_async(connect_url) => res,
    } {
        Ok((stream, _)) => stream,
        Err(err) => {
            if is_http_401(&err) {
                return ConnOutcome::AuthFailed {
                    code: Some(401),
                    reason: "HTTP 401".to_string(),
                };
            }
            let safe = redact_discord_text(&err.to_string(), Some(&auth_session.access_token));
            return ConnOutcome::Reconnect {
                delay: next_backoff_delay(sess),
                clear_resume: true,
                error: Some(safe),
            };
        }
    };

    let (mut ws_sink, mut ws_read) = ws_stream.split();
    let (asset_tx, mut asset_rx) = mpsc::unbounded_channel::<(String, AssetFetchResult)>();

    let mut is_ready = false;
    let mut heartbeat_interval: Option<Duration> = None;
    let mut next_heartbeat: Option<Instant> = None;
    let mut heartbeat_acked = true;
    let mut pending_presence_flush: Option<Instant> = None;
    let mut last_sent_activity: Option<(Option<DiscordActivity>, Option<String>)> = None;

    macro_rules! try_send_presence {
        () => {{
            if is_ready {
                let desired = args.desired_rx.borrow().clone();
                if !desired.enabled {
                    let clear_frame =
                        build_gateway_presence_payload(None, None, &sess.presence_status);
                    let _ = ws_sink
                        .send(Message::Text(clear_frame.to_string().into()))
                        .await;
                    let _ = ws_sink
                        .send(Message::Close(Some(CloseFrame {
                            code: CloseCode::Normal,
                            reason: "Disabled".into(),
                        })))
                        .await;
                    return ConnOutcome::Disabled;
                }

                let now = Instant::now();
                let desired_art = desired
                    .activity
                    .as_ref()
                    .and_then(|a| a.assets.as_ref())
                    .and_then(|a| a.large_image.as_deref())
                    .map(str::trim)
                    .filter(|s| s.starts_with("http://") || s.starts_with("https://"))
                    .map(str::to_string);

                let resolved_img = desired_art.as_deref().and_then(|url| {
                    resolve_direct_discord_asset(url)
                        .or_else(|| assets.get(url).map(str::to_string))
                });

                if let Some(url) = desired_art {
                    if resolved_img.is_none() && assets.should_fetch(&url, now) {
                        assets.mark_in_flight(url.clone());
                        let http = args.http.clone();
                        let api_base = args.endpoints.api_base_url.clone();
                        let tok = auth_session.access_token.clone();
                        let tx = asset_tx.clone();
                        tokio::spawn(async move {
                            let res = fetch_external_asset(http, api_base, tok, url).await;
                            let _ = tx.send(res);
                        });
                    }
                }

                let candidate = (desired.activity.clone(), resolved_img.clone());
                let changed = last_sent_activity.as_ref() != Some(&candidate);
                if changed {
                    let throttle_wait = last_presence_sent_at.and_then(|prev| {
                        let elapsed = now.saturating_duration_since(prev);
                        if elapsed < PRESENCE_MIN_INTERVAL {
                            Some(prev + PRESENCE_MIN_INTERVAL)
                        } else {
                            None
                        }
                    });
                    if let Some(flush_at) = throttle_wait {
                        pending_presence_flush = Some(flush_at);
                    } else {
                        pending_presence_flush = None;
                        *last_presence_sent_at = Some(now);
                        let payload = build_gateway_presence_payload(
                            desired.activity.as_ref(),
                            resolved_img.as_deref(),
                            &sess.presence_status,
                        );
                        if let Err(err) = ws_sink
                            .send(Message::Text(payload.to_string().into()))
                            .await
                        {
                            let safe = redact_discord_text(
                                &err.to_string(),
                                Some(&auth_session.access_token),
                            );
                            return ConnOutcome::Reconnect {
                                delay: next_backoff_delay(sess),
                                clear_resume: false,
                                error: Some(safe),
                            };
                        }
                        last_sent_activity = Some(candidate);
                    }
                }
            }
        }};
    }

    loop {
        let hb_sleep = async {
            match next_heartbeat {
                Some(deadline) => sleep_until(deadline).await,
                None => std::future::pending::<()>().await,
            }
        };
        let flush_sleep = async {
            match pending_presence_flush {
                Some(deadline) => sleep_until(deadline).await,
                None => std::future::pending::<()>().await,
            }
        };

        tokio::select! {
            biased;
            _ = args.shutdown_rx.changed() => {
                if *args.shutdown_rx.borrow() {
                    if is_ready {
                        let clear_frame =
                            build_gateway_presence_payload(None, None, &sess.presence_status);
                        let _ = ws_sink.send(Message::Text(clear_frame.to_string().into())).await;
                    }
                    let _ = ws_sink
                        .send(Message::Close(Some(CloseFrame {
                            code: CloseCode::Normal,
                            reason: "Shutdown".into(),
                        })))
                        .await;
                    return ConnOutcome::Shutdown;
                }
            }
            res = args.auth_rx.changed() => {
                if res.is_err() {
                    return ConnOutcome::Shutdown;
                }
                if is_ready {
                    let clear_frame =
                        build_gateway_presence_payload(None, None, &sess.presence_status);
                    let _ = ws_sink.send(Message::Text(clear_frame.to_string().into())).await;
                }
                let _ = ws_sink.send(Message::Close(Some(CloseFrame {
                    code: CloseCode::Normal,
                    reason: "Auth changed".into(),
                }))).await;
                return ConnOutcome::AuthChanged;
            }
            res = args.authorizing_rx.changed() => {
                if res.is_err() {
                    return ConnOutcome::Shutdown;
                }
                if *args.authorizing_rx.borrow() {
                    return ConnOutcome::AuthChanged;
                }
            }
            res = args.desired_rx.changed() => {
                if res.is_err() {
                    return ConnOutcome::Shutdown;
                }
                let _ = args.desired_rx.borrow_and_update();
                try_send_presence!();
            }
            res = args.reconnect_rx.changed() => {
                if res.is_err() {
                    return ConnOutcome::Shutdown;
                }
                let _ = args.reconnect_rx.borrow_and_update();
                sess.reconnect_attempts = 0;
                return ConnOutcome::Reconnect {
                    delay: Duration::from_millis(50),
                    clear_resume: false,
                    error: None,
                };
            }
            Some((url, result)) = asset_rx.recv() => {
                match result {
                    AssetFetchResult::Found(asset_path) => {
                        assets.record_found(url, asset_path);
                        try_send_presence!();
                    }
                    AssetFetchResult::Failed(cooldown) => {
                        assets.record_failed(url, cooldown);
                    }
                }
            }
            () = flush_sleep => {
                pending_presence_flush = None;
                try_send_presence!();
            }
            () = hb_sleep => {
                if !heartbeat_acked {
                    tracing::debug!("Discord Gateway heartbeat ACK missed; reconnecting");
                    return ConnOutcome::Reconnect {
                        delay: next_backoff_delay(sess),
                        clear_resume: false,
                        error: None,
                    };
                }
                heartbeat_acked = false;
                let frame = build_heartbeat_payload(sess.last_sequence);
                if ws_sink.send(Message::Text(frame.to_string().into())).await.is_err() {
                    return ConnOutcome::Reconnect {
                        delay: next_backoff_delay(sess),
                        clear_resume: false,
                        error: None,
                    };
                }
                if let Some(iv) = heartbeat_interval {
                    next_heartbeat = Some(Instant::now() + iv);
                }
            }
            msg = ws_read.next() => {
                match msg {
                    Some(Ok(Message::Text(text))) => {
                        let Ok(payload) = serde_json::from_str::<Value>(&text) else {
                            continue;
                        };
                        if let Some(seq) = payload.get("s").and_then(Value::as_u64) {
                            sess.last_sequence = Some(seq);
                        }
                        let Some(op) = payload.get("op").and_then(Value::as_u64) else {
                            continue;
                        };
                        match op {
                            OP_HELLO => {
                                let iv_ms = payload
                                    .get("d")
                                    .and_then(|d| d.get("heartbeat_interval"))
                                    .and_then(Value::as_u64)
                                    .unwrap_or(DEFAULT_HEARTBEAT_INTERVAL_MS)
                                    .max(MIN_HEARTBEAT_INTERVAL_MS);
                                let auth_frame = if sess.can_resume() {
                                    build_resume_payload(
                                        &auth_session.access_token,
                                        sess.session_id.as_deref().unwrap_or_default(),
                                        sess.last_sequence.unwrap_or(0),
                                    )
                                } else {
                                    build_oauth_identify_payload(&auth_session.access_token)
                                };
                                if let Err(err) = ws_sink
                                    .send(Message::Text(auth_frame.to_string().into()))
                                    .await
                                {
                                    let safe = redact_discord_text(
                                        &err.to_string(),
                                        Some(&auth_session.access_token),
                                    );
                                    return ConnOutcome::Reconnect {
                                        delay: next_backoff_delay(sess),
                                        clear_resume: false,
                                        error: Some(safe),
                                    };
                                }
                                let iv = Duration::from_millis(iv_ms);
                                heartbeat_interval = Some(iv);
                                heartbeat_acked = true;
                                next_heartbeat = Some(Instant::now() + jitter_delay(iv_ms));
                            }
                            OP_HEARTBEAT => {
                                let frame = build_heartbeat_payload(sess.last_sequence);
                                if ws_sink.send(Message::Text(frame.to_string().into())).await.is_err() {
                                    return ConnOutcome::Reconnect {
                                        delay: next_backoff_delay(sess),
                                        clear_resume: false,
                                        error: None,
                                    };
                                }
                            }
                            OP_HEARTBEAT_ACK => {
                                heartbeat_acked = true;
                            }
                            OP_DISPATCH => {
                                let event = payload.get("t").and_then(Value::as_str).unwrap_or("");
                                let data = payload.get("d");
                                match event {
                                    "READY" => {
                                        sess.session_id = data
                                            .and_then(|d| d.get("session_id"))
                                            .and_then(Value::as_str)
                                            .map(str::to_string);
                                        sess.resume_gateway_url = data
                                            .and_then(|d| d.get("resume_gateway_url"))
                                            .and_then(Value::as_str)
                                            .map(str::to_string);
                                        sess.presence_status = extract_visible_presence_status(data);
                                        sess.last_disconnected_at = None;
                                        sess.reconnect_attempts = 0;
                                        sess.refresh_attempted_for_token = false;
                                        let username = extract_ready_username(data)
                                            .or_else(|| auth_session.username.clone());
                                        if username != auth_session.username {
                                            let mut updated = auth_session.clone();
                                            updated.username = username.clone();
                                            let _ = save_discord_session_at(&args.session_path, &updated);
                                        }
                                        is_ready = true;
                                        set_status(
                                            &args.status_tx,
                                            DiscordRpcStatus::Connected { username },
                                        );
                                        try_send_presence!();
                                    }
                                    "RESUMED" => {
                                        sess.last_disconnected_at = None;
                                        sess.reconnect_attempts = 0;
                                        is_ready = true;
                                        set_status(
                                            &args.status_tx,
                                            DiscordRpcStatus::Connected {
                                                username: auth_session.username.clone(),
                                            },
                                        );
                                        try_send_presence!();
                                    }
                                    _ => {}
                                }
                            }
                            OP_RECONNECT => {
                                let _ = ws_sink
                                    .send(Message::Close(Some(CloseFrame {
                                        code: CloseCode::Library(CLOSE_RECONNECT),
                                        reason: "Gateway reconnect".into(),
                                    })))
                                    .await;
                                return ConnOutcome::Reconnect {
                                    delay: Duration::from_millis(500),
                                    clear_resume: false,
                                    error: None,
                                };
                            }
                            OP_INVALID_SESSION => {
                                let resumable = payload
                                    .get("d")
                                    .and_then(Value::as_bool)
                                    .unwrap_or(false);
                                return ConnOutcome::Reconnect {
                                    delay: next_backoff_delay(sess),
                                    clear_resume: !resumable,
                                    error: None,
                                };
                            }
                            _ => {}
                        }
                    }
                    Some(Ok(Message::Ping(data))) => {
                        let _ = ws_sink.send(Message::Pong(data)).await;
                    }
                    Some(Ok(Message::Close(frame))) => {
                        let (code, reason) = frame
                            .map(|f| (u16::from(f.code), f.reason.to_string()))
                            .unwrap_or((1000, String::new()));
                        if code == FATAL_AUTH_CLOSE_CODE {
                            return ConnOutcome::AuthFailed {
                                code: Some(code),
                                reason,
                            };
                        }
                        let clear_resume = matches!(code, 4003 | 4007 | 4009);
                        let delay = if code == CLOSE_RATE_LIMITED {
                            Duration::from_millis(RATE_LIMITED_MIN_DELAY_MS)
                        } else {
                            next_backoff_delay(sess)
                        };
                        let err_msg = if code >= 4000 && code != CLOSE_RECONNECT && code != 4001 {
                            Some(format!("WS {code}"))
                        } else {
                            None
                        };
                        return ConnOutcome::Reconnect {
                            delay,
                            clear_resume,
                            error: err_msg,
                        };
                    }
                    Some(Ok(_)) => {}
                    Some(Err(err)) => {
                        let safe =
                            redact_discord_text(&err.to_string(), Some(&auth_session.access_token));
                        return ConnOutcome::Reconnect {
                            delay: next_backoff_delay(sess),
                            clear_resume: true,
                            error: Some(safe),
                        };
                    }
                    None => {
                        return ConnOutcome::Reconnect {
                            delay: next_backoff_delay(sess),
                            clear_resume: false,
                            error: None,
                        };
                    }
                }
            }
        }
    }
}
