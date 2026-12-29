//! Discord Rich Presence client via official OAuth2 (`openid sdk.social_layer_presence`)
//! and Discord Gateway v10 WebSocket — matching Sonata Android's architecture.
//!
//! 1. **OAuth2 + PKCE (`oauth`)**: Runs a loopback browser sign-in flow on
//!    `http://127.0.0.1:47291/discord/callback` with Sonata's immutable public Application ID
//!    (`1520387624861438002`) and persists tokens in a private `0600` file shared between
//!    Desktop (GPUI) and TUI.
//! 2. **Gateway v10 (`gateway`)**: Connects to `wss://gateway.discord.gg/?v=10&encoding=json`,
//!    handles `IDENTIFY`, jittered `HEARTBEAT`, `RESUME`, automatic one-shot token refresh,
//!    external artwork proxying via `/external-assets`, and throttled `op: 3` presence updates.
//! 3. **Async Handle (`DiscordRpcHandle`)**: Shared controller for both `sonata-tui`
//!    (`try_update_playback`) and Desktop GPUI (`try_set_activity`).

pub mod gateway;
pub mod oauth;

pub use gateway::{
    build_gateway_presence_payload, build_heartbeat_payload, build_oauth_identify_payload,
    build_resume_payload, normalize_external_asset_image, parse_external_asset_path,
    GatewayEndpoints, DISCORD_API_BASE_URL, DISCORD_GATEWAY_URL,
};
pub use oauth::{
    bind_oauth_callback_listener, build_authorize_url, clear_discord_session_at,
    default_discord_session_path, exchange_code, generate_pkce_pair, generate_state,
    load_discord_session_at, open_url_in_browser, redact_discord_text, refresh_access_token,
    sanitize_token, save_discord_session_at, token_fingerprint, wait_for_oauth_callback,
    DiscordOAuthSession, DISCORD_OAUTH_AUTHORIZE_URL, DISCORD_OAUTH_REDIRECT_PATH,
    DISCORD_OAUTH_REDIRECT_PORT, DISCORD_OAUTH_REDIRECT_URI, DISCORD_OAUTH_SCOPES,
    DISCORD_OAUTH_TOKEN_URL,
};

use anyhow::Result;
use gateway::{run_gateway_actor, DesiredPresence, GatewayActorArgs};
use serde::{Deserialize, Serialize};
use sonata_core::media::upscale_artwork_url;
use sonata_core::providers::{ProviderSource, Track};
use std::path::PathBuf;
use std::sync::Arc;
use std::time::{Duration, SystemTime, UNIX_EPOCH};
use tokio::sync::{watch, Mutex};
use tokio::task::JoinHandle;
use tokio::time::timeout;

/// Default immutable Discord Application ID for Sonata Rich Presence.
pub const DEFAULT_SONATA_DISCORD_APP_ID: &str = "1520387624861438002";

/// Default interactive button label shown on Discord Rich Presence profiles.
pub const DEFAULT_SONATA_DISCORD_BUTTON_LABEL: &str = "Listen on Sonata";

/// Secondary button label linking back to Sonata.
pub const GET_SONATA_BUTTON_LABEL: &str = "Get Sonata";

/// Project URL used as target for the "Get Sonata" button and fallback listen link.
pub const SONATA_PROJECT_URL: &str = "https://github.com/MehmetCanWT/sonata";

/// Discord Rich Presence activity type for Listening (`type: 2`).
pub const DISCORD_ACTIVITY_TYPE_LISTENING: u8 = 2;

const SHUTDOWN_TIMEOUT: Duration = Duration::from_secs(2);
const MIN_PLAYBACK_SPEED: f64 = 0.25;
const MAX_PLAYBACK_SPEED: f64 = 4.0;
const MAX_DISCORD_TEXT_CHARS: usize = 128;
const MAX_DISCORD_ASSET_KEY_CHARS: usize = 256;
const MAX_DISCORD_BUTTON_LABEL_CHARS: usize = 32;
const MAX_DISCORD_BUTTON_URL_CHARS: usize = 512;
const MAX_DISCORD_BUTTONS: usize = 2;

/// Configuration for Discord Rich Presence integration.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(default)]
pub struct DiscordConfig {
    /// Whether Discord Rich Presence updates are enabled.
    pub enabled: bool,
    /// Legacy serialized field retained for backwards-compatible deserialization; ignored at runtime.
    pub app_id: Option<String>,
    /// When `true`, pausing playback sends a clean clear-activity update; when `false`,
    /// activity remains visible without progress timestamps.
    pub clear_on_pause: bool,
    /// Whether interactive action buttons ("Listen on <Platform>" / "Get Sonata") are included.
    pub show_buttons: bool,
    /// Whether non-1.0x playback speed badges (e.g. `[1.25x]`) are appended to `details`.
    pub show_playback_speed: bool,
    /// Optional Discord `status_display_type` (`0` = Name, `1` = State, `2` = Details).
    pub status_display_type: Option<u8>,
    /// UI language used for localized fallback Discord presence labels.
    #[serde(default)]
    pub language: crate::i18n::AppLanguage,
}

impl Default for DiscordConfig {
    fn default() -> Self {
        Self {
            enabled: true,
            app_id: None,
            clear_on_pause: true,
            show_buttons: true,
            show_playback_speed: true,
            status_display_type: None,
            language: crate::i18n::AppLanguage::En,
        }
    }
}

impl DiscordConfig {
    /// Always returns the immutable Sonata Discord Application ID ([`DEFAULT_SONATA_DISCORD_APP_ID`]).
    pub fn effective_app_id(&self) -> &str {
        DEFAULT_SONATA_DISCORD_APP_ID
    }

    /// Retains API compatibility while ignoring custom Application ID overrides.
    pub fn with_app_id(mut self, _app_id: Option<String>) -> Self {
        self.app_id = None;
        self
    }
}

/// Interactive button attached to a Discord Rich Presence activity (max 2 per activity).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct DiscordButton {
    pub label: String,
    pub url: String,
}

/// Track metadata projected into Discord Rich Presence payloads.
#[derive(Debug, Clone, PartialEq)]
pub struct DiscordTrackInfo {
    pub title: String,
    pub artist: String,
    pub album: Option<String>,
    pub track_id: Option<String>,
    pub source: Option<ProviderSource>,
    pub artwork_url: Option<String>,
    pub listen_url: Option<String>,
    pub duration_secs: Option<f64>,
    pub buttons: Vec<DiscordButton>,
}

fn is_personal_or_self_hosted_track(track: &Track) -> bool {
    track.is_jiosaavn()
        || track.is_local()
        || track.is_self_hosted()
        || sonata_core::playlists::is_personal_track_id(&track.id)
        || track.id.trim().starts_with('/')
        || track.id.trim().starts_with("file://")
}

fn is_valid_ytm_track_id(id: &str) -> bool {
    !id.is_empty()
        && id.len() <= 32
        && id
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_')
}

fn derive_platform_label(source: Option<ProviderSource>) -> &'static str {
    match source {
        Some(ProviderSource::Deezer) => "Listen on Deezer",
        Some(ProviderSource::Tidal) => "Listen on Tidal",
        Some(ProviderSource::Qobuz) => "Listen on Qobuz",
        Some(ProviderSource::Spotify) => "Listen on Spotify",
        Some(ProviderSource::YouTubeMusic) => "Listen on YouTube Music",
        _ => DEFAULT_SONATA_DISCORD_BUTTON_LABEL,
    }
}

impl DiscordTrackInfo {
    /// Builds [`DiscordTrackInfo`] from a core provider [`Track`].
    pub fn from_track(track: &Track) -> Self {
        let personal = is_personal_or_self_hosted_track(track);
        let artwork_url = if personal {
            None
        } else {
            track
                .thumbnail_url
                .as_deref()
                .map(str::trim)
                .filter(|url| !url.is_empty())
                .map(upscale_artwork_url)
                .and_then(|url| sanitize_http_url(&url, MAX_DISCORD_ASSET_KEY_CHARS))
                .or_else(|| {
                    let id = track.id.trim();
                    if track.source == ProviderSource::YouTubeMusic && is_valid_ytm_track_id(id) {
                        Some(format!("https://i.ytimg.com/vi/{id}/hqdefault.jpg"))
                    } else {
                        None
                    }
                })
        };

        let listen_url = derive_listen_url(track);
        let button_label = derive_platform_label(if personal { None } else { Some(track.source) });
        let button_url = listen_url.as_deref().unwrap_or(SONATA_PROJECT_URL);
        let buttons = vec![
            DiscordButton {
                label: button_label.to_string(),
                url: button_url.to_string(),
            },
            DiscordButton {
                label: GET_SONATA_BUTTON_LABEL.to_string(),
                url: SONATA_PROJECT_URL.to_string(),
            },
        ];

        let album = if track.album.trim().is_empty() {
            None
        } else {
            Some(track.album.clone())
        };

        Self {
            title: track.title.clone(),
            artist: track.artist.clone(),
            album,
            track_id: Some(track.id.clone()),
            source: Some(track.source),
            artwork_url,
            listen_url,
            duration_secs: track.duration_secs.map(|s| s as f64),
            buttons,
        }
    }
}

fn derive_listen_url(track: &Track) -> Option<String> {
    if is_personal_or_self_hosted_track(track) {
        return None;
    }
    let id = track.id.trim();
    if id.is_empty() {
        return None;
    }
    match track.source {
        ProviderSource::YouTubeMusic => {
            is_valid_ytm_track_id(id).then(|| format!("https://music.youtube.com/watch?v={id}"))
        }
        ProviderSource::Tidal => sonata_core::providers::parse_tidal_track_id(id)
            .map(|clean| format!("https://tidal.com/browse/track/{clean}")),
        ProviderSource::Qobuz => sonata_core::providers::parse_qobuz_track_id(id)
            .map(|clean| format!("https://open.qobuz.com/track/{clean}")),
        ProviderSource::Deezer => sonata_core::providers::parse_deezer_track_id(id)
            .map(|clean| format!("https://www.deezer.com/track/{clean}")),
        ProviderSource::Spotify => {
            let clean = id.strip_prefix("spotify:track:").unwrap_or(id);
            if clean.chars().all(|c| c.is_ascii_alphanumeric()) {
                Some(format!("https://open.spotify.com/track/{clean}"))
            } else {
                None
            }
        }
        ProviderSource::Extension => None,
    }
}

/// Snapshot of current playback state sent to [`DiscordRpcHandle`].
#[derive(Debug, Clone, PartialEq)]
pub struct DiscordPlaybackState {
    pub track: Option<DiscordTrackInfo>,
    pub paused: bool,
    pub position_secs: f64,
    pub playback_speed: f64,
}

impl Default for DiscordPlaybackState {
    fn default() -> Self {
        Self {
            track: None,
            paused: true,
            position_secs: 0.0,
            playback_speed: 1.0,
        }
    }
}

impl DiscordPlaybackState {
    pub fn playing(track: DiscordTrackInfo, position_secs: f64, playback_speed: f64) -> Self {
        Self {
            track: Some(track),
            paused: false,
            position_secs,
            playback_speed,
        }
    }

    pub fn paused(
        track: Option<DiscordTrackInfo>,
        position_secs: f64,
        playback_speed: f64,
    ) -> Self {
        Self {
            track,
            paused: true,
            position_secs,
            playback_speed,
        }
    }

    pub fn cleared() -> Self {
        Self::default()
    }
}

/// Discord activity timestamps in Unix epoch milliseconds.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub struct DiscordTimestamps {
    pub start: i64,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub end: Option<i64>,
}

/// Discord activity image assets.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct DiscordAssets {
    #[serde(skip_serializing_if = "Option::is_none")]
    pub large_image: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub large_text: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub small_image: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub small_text: Option<String>,
}

/// Discord Rich Presence activity model serialized onto Gateway `op: 3`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct DiscordActivity {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub name: Option<String>,
    #[serde(rename = "type")]
    pub activity_type: u8,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub details: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub state: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub timestamps: Option<DiscordTimestamps>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub assets: Option<DiscordAssets>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub buttons: Vec<DiscordButton>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub status_display_type: Option<u8>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub instance: Option<bool>,
}

/// Connection lifecycle state observed by TUI and Desktop GPUI clients.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum DiscordRpcStatus {
    Disabled,
    NotSignedIn,
    Authorizing,
    Connecting,
    Connected { username: Option<String> },
    Reconnecting,
    AuthFailed,
    Disconnected,
    Error(String),
}

fn sanitize_speed(speed: f64) -> f64 {
    if !speed.is_finite() || speed <= 0.0 {
        1.0
    } else {
        speed.clamp(MIN_PLAYBACK_SPEED, MAX_PLAYBACK_SPEED)
    }
}

fn sanitize_non_negative_secs(secs: f64) -> f64 {
    if !secs.is_finite() || secs < 0.0 {
        0.0
    } else {
        secs
    }
}

/// Formats a compact playback speed badge (e.g. `1.25x`, `1.5x`, `2x`) when speed differs from
/// `1.0x`, returning `None` at normal speed.
pub fn format_speed_badge(playback_speed: f64) -> Option<String> {
    let speed = sanitize_speed(playback_speed);
    if (speed - 1.0).abs() < 0.005 {
        return None;
    }
    let formatted = format!("{speed:.2}");
    let trimmed = formatted.trim_end_matches('0').trim_end_matches('.');
    Some(format!("{trimmed}x"))
}

fn truncate_chars(text: &str, max_chars: usize) -> String {
    let trimmed = text.trim();
    if trimmed.chars().count() <= max_chars {
        return trimmed.to_string();
    }
    if max_chars <= 1 {
        return trimmed.chars().take(max_chars).collect();
    }
    let mut out: String = trimmed.chars().take(max_chars - 1).collect();
    out.push('…');
    out
}

fn normalize_discord_text(text: &str) -> Option<String> {
    let trimmed = text.trim();
    if trimmed.is_empty() {
        return None;
    }
    let clamped = truncate_chars(trimmed, MAX_DISCORD_TEXT_CHARS);
    // Discord rejects single-character activity strings; pad with a space when needed.
    if clamped.chars().count() == 1 {
        Some(format!("{clamped} "))
    } else {
        Some(clamped)
    }
}

/// Formats `details` (track title) with an optional `[1.25x]` speed badge while respecting
/// Discord's 128-character limit.
pub fn format_details_with_speed(
    title: &str,
    playback_speed: f64,
    show_playback_speed: bool,
) -> Option<String> {
    let clean_title = title.trim();
    if clean_title.is_empty() {
        return None;
    }
    let Some(badge) = show_playback_speed
        .then(|| format_speed_badge(playback_speed))
        .flatten()
    else {
        return normalize_discord_text(clean_title);
    };

    let suffix = format!(" [{badge}]");
    let max_title_chars = MAX_DISCORD_TEXT_CHARS.saturating_sub(suffix.chars().count());
    let truncated_title = truncate_chars(clean_title, max_title_chars);
    normalize_discord_text(&format!("{truncated_title}{suffix}"))
}

/// Computes speed-adjusted Unix epoch millisecond `start` and `end` timestamps for active playback.
pub fn compute_speed_scaled_timestamps(
    position_secs: f64,
    duration_secs: Option<f64>,
    playback_speed: f64,
    now_ms: i64,
) -> DiscordTimestamps {
    let speed = sanitize_speed(playback_speed);
    let valid_duration = duration_secs.filter(|d| d.is_finite() && *d > 0.0);
    let pos = sanitize_non_negative_secs(position_secs);
    let clamped_pos = valid_duration.map_or(pos, |dur| pos.min(dur));

    let elapsed_wall_ms = ((clamped_pos / speed) * 1000.0).round() as i64;
    let start = now_ms.saturating_sub(elapsed_wall_ms);

    let end = valid_duration.map(|dur| {
        let remaining_media_secs = (dur - clamped_pos).max(0.0);
        let remaining_wall_ms = ((remaining_media_secs / speed) * 1000.0).round() as i64;
        now_ms.saturating_add(remaining_wall_ms)
    });

    DiscordTimestamps { start, end }
}

fn sanitize_http_url(url: &str, max_chars: usize) -> Option<String> {
    let trimmed = url.trim();
    if trimmed.chars().count() > max_chars {
        return None;
    }
    if !sonata_core::motion::is_safe_public_https_url(trimmed)
        || sonata_core::redaction::url_has_sensitive_auth(trimmed)
    {
        return None;
    }
    Some(trimmed.to_string())
}

fn sanitize_buttons(buttons: &[DiscordButton]) -> Vec<DiscordButton> {
    buttons
        .iter()
        .filter_map(|button| {
            let label = truncate_chars(&button.label, MAX_DISCORD_BUTTON_LABEL_CHARS);
            if label.is_empty() {
                return None;
            }
            let url = sanitize_http_url(&button.url, MAX_DISCORD_BUTTON_URL_CHARS)?;
            Some(DiscordButton { label, url })
        })
        .take(MAX_DISCORD_BUTTONS)
        .collect()
}

/// Builds a [`DiscordActivity`] for the given playback state and configuration, returning `None`
/// when playback is stopped or paused with `clear_on_pause = true`.
pub fn build_activity(
    state: &DiscordPlaybackState,
    config: &DiscordConfig,
    now_ms: i64,
) -> Option<DiscordActivity> {
    if !config.enabled {
        return None;
    }
    let track = state.track.as_ref()?;
    if state.paused && config.clear_on_pause {
        return None;
    }

    let s = crate::i18n::strings(config.language);
    let details = format_details_with_speed(
        &track.title,
        state.playback_speed,
        config.show_playback_speed,
    )
    .or_else(|| Some(s.discord_listening_on_sonata.to_string()));
    let artist_state = normalize_discord_text(&track.artist);

    let timestamps = if state.paused {
        None
    } else {
        Some(compute_speed_scaled_timestamps(
            state.position_secs,
            track.duration_secs,
            state.playback_speed,
            now_ms,
        ))
    };

    let large_image = track
        .artwork_url
        .as_deref()
        .and_then(|url| sanitize_http_url(url, MAX_DISCORD_ASSET_KEY_CHARS));
    let large_text = track
        .album
        .as_deref()
        .and_then(normalize_discord_text)
        .or_else(|| Some("Sonata".to_string()));
    let small_text = if state.paused {
        Some(s.discord_paused.to_string())
    } else {
        None
    };

    let assets = if large_image.is_some() || large_text.is_some() || small_text.is_some() {
        Some(DiscordAssets {
            large_image,
            large_text,
            small_image: None,
            small_text,
        })
    } else {
        None
    };

    let buttons = if config.show_buttons {
        let custom_buttons = if track.buttons.is_empty() {
            Vec::new()
        } else {
            sanitize_buttons(&track.buttons)
        };
        if !custom_buttons.is_empty() {
            custom_buttons
        } else {
            sanitize_buttons(&[
                DiscordButton {
                    label: DEFAULT_SONATA_DISCORD_BUTTON_LABEL.to_string(),
                    url: SONATA_PROJECT_URL.to_string(),
                },
                DiscordButton {
                    label: GET_SONATA_BUTTON_LABEL.to_string(),
                    url: SONATA_PROJECT_URL.to_string(),
                },
            ])
        }
    } else {
        Vec::new()
    };

    Some(DiscordActivity {
        name: Some("Sonata".to_string()),
        activity_type: DISCORD_ACTIVITY_TYPE_LISTENING,
        details,
        state: artist_state,
        timestamps,
        assets,
        buttons,
        status_display_type: config.status_display_type,
        instance: Some(false),
    })
}

fn now_unix_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

fn build_discord_http_client() -> reqwest::Client {
    sonata_core::http::https_client_builder()
        .connect_timeout(Duration::from_secs(8))
        .timeout(Duration::from_secs(15))
        .pool_max_idle_per_host(4)
        .pool_idle_timeout(Duration::from_secs(90))
        .build()
        .unwrap_or_else(|_| {
            sonata_core::http::https_client_builder()
                .build()
                .expect("discord http client")
        })
}

/// Async handle controlling Sonata's Discord OAuth2 + Gateway v10 Rich Presence actor.
#[derive(Clone)]
pub struct DiscordRpcHandle {
    config: Arc<std::sync::Mutex<DiscordConfig>>,
    desired_tx: watch::Sender<DesiredPresence>,
    auth_tx: watch::Sender<Option<DiscordOAuthSession>>,
    authorizing_tx: watch::Sender<bool>,
    reconnect_tx: watch::Sender<u64>,
    shutdown_tx: watch::Sender<bool>,
    status_rx: watch::Receiver<DiscordRpcStatus>,
    session_path: PathBuf,
    endpoints: GatewayEndpoints,
    http: reqwest::Client,
    oauth_task: Arc<std::sync::Mutex<Option<JoinHandle<()>>>>,
    task: Arc<Mutex<Option<JoinHandle<()>>>>,
}

impl DiscordRpcHandle {
    /// Spawns the Gateway actor using the default shared `~/.config/sonata/discord_oauth.json`
    /// session file and official Discord endpoints.
    pub fn spawn(config: DiscordConfig) -> Self {
        Self::spawn_custom(
            config,
            default_discord_session_path(),
            GatewayEndpoints::default(),
            build_discord_http_client(),
        )
    }

    /// Spawns the Gateway actor using an explicit session file path (useful for isolated tests).
    pub fn spawn_with_session_path(config: DiscordConfig, session_path: PathBuf) -> Self {
        Self::spawn_custom(
            config,
            session_path,
            GatewayEndpoints::default(),
            build_discord_http_client(),
        )
    }

    /// Spawns the Gateway actor with injectable endpoints and HTTP client (primarily for tests).
    pub fn spawn_custom(
        config: DiscordConfig,
        session_path: PathBuf,
        endpoints: GatewayEndpoints,
        http: reqwest::Client,
    ) -> Self {
        let loaded_session = load_discord_session_at(&session_path);
        let initial_status = if !config.enabled {
            DiscordRpcStatus::Disabled
        } else if loaded_session.is_none() {
            DiscordRpcStatus::NotSignedIn
        } else {
            DiscordRpcStatus::Connecting
        };
        let initial_desired = DesiredPresence {
            enabled: config.enabled,
            activity: None,
        };

        let (desired_tx, desired_rx) = watch::channel(initial_desired);
        let (auth_tx, auth_rx) = watch::channel(loaded_session);
        let (authorizing_tx, authorizing_rx) = watch::channel(false);
        let (reconnect_tx, reconnect_rx) = watch::channel(0u64);
        let (shutdown_tx, shutdown_rx) = watch::channel(false);
        let (status_tx, status_rx) = watch::channel(initial_status);

        let args = GatewayActorArgs {
            desired_rx,
            auth_rx,
            auth_tx: auth_tx.clone(),
            reconnect_rx,
            shutdown_rx,
            status_tx,
            authorizing_rx,
            session_path: session_path.clone(),
            endpoints: endpoints.clone(),
            http: http.clone(),
        };
        let handle = tokio::spawn(run_gateway_actor(args));

        Self {
            config: Arc::new(std::sync::Mutex::new(config)),
            desired_tx,
            auth_tx,
            authorizing_tx,
            reconnect_tx,
            shutdown_tx,
            status_rx,
            session_path,
            endpoints,
            http,
            oauth_task: Arc::new(std::sync::Mutex::new(None)),
            task: Arc::new(Mutex::new(Some(handle))),
        }
    }

    /// Updates playback state (TUI mode), building a [`DiscordActivity`] from the active config.
    pub async fn update_playback(&self, state: DiscordPlaybackState) {
        self.try_update_playback(state);
    }

    /// Non-blocking playback state update (TUI mode).
    pub fn try_update_playback(&self, state: DiscordPlaybackState) {
        let cfg = self.config.lock().map(|g| g.clone()).unwrap_or_default();
        let activity = build_activity(&state, &cfg, now_unix_ms());
        let desired = DesiredPresence {
            enabled: cfg.enabled,
            activity,
        };
        let _ = self.desired_tx.send(desired);
    }

    /// Directly sets or clears the Gateway activity (Desktop GPUI mode).
    pub fn try_set_activity(&self, activity: Option<DiscordActivity>) {
        let enabled = self.config.lock().map(|g| g.enabled).unwrap_or(true);
        let _ = self.desired_tx.send(DesiredPresence { enabled, activity });
    }

    /// Clears the active Discord presence immediately.
    pub async fn clear_activity(&self) {
        self.try_clear_activity();
    }

    /// Non-blocking clear-activity helper.
    pub fn try_clear_activity(&self) {
        let enabled = self.config.lock().map(|g| g.enabled).unwrap_or(false);
        let _ = self.desired_tx.send(DesiredPresence {
            enabled,
            activity: None,
        });
    }

    /// Non-blocking configuration update helper.
    pub fn try_update_config(&self, config: DiscordConfig) {
        let enabled = config.enabled;
        if let Ok(mut guard) = self.config.lock() {
            *guard = config;
        }
        self.desired_tx.send_modify(|d| {
            d.enabled = enabled;
            if !enabled {
                d.activity = None;
            }
        });
    }

    /// Starts the browser OAuth2 PKCE (`S256`) sign-in flow on `http://127.0.0.1:47291/discord/callback`.
    /// Returns the authorization URL opened in the default browser.
    pub fn start_oauth_login(&self) -> Result<String> {
        self.cancel_oauth_login();
        let (verifier, challenge) = generate_pkce_pair()?;
        let state = generate_state()?;
        let authorize_url = build_authorize_url(
            DEFAULT_SONATA_DISCORD_APP_ID,
            DISCORD_OAUTH_REDIRECT_URI,
            &state,
            &challenge,
        );

        let _ = self.authorizing_tx.send(true);
        let auth_tx = self.auth_tx.clone();
        let authorizing_tx = self.authorizing_tx.clone();
        let session_path = self.session_path.clone();
        let token_url = self.endpoints.token_url.clone();
        let http = self.http.clone();
        let open_url = authorize_url.clone();
        let desired_tx = self.desired_tx.clone();
        let config_arc = Arc::clone(&self.config);

        let join = tokio::spawn(async move {
            let listener = match oauth::bind_oauth_callback_listener().await {
                Ok(l) => l,
                Err(err) => {
                    tracing::warn!(error = %err, "cannot start Discord OAuth2 callback listener");
                    let _ = authorizing_tx.send(false);
                    return;
                }
            };
            open_url_in_browser(&open_url);
            match oauth::complete_loopback_oauth_flow(
                http,
                listener,
                token_url,
                DEFAULT_SONATA_DISCORD_APP_ID.to_string(),
                verifier,
                state,
                DISCORD_OAUTH_REDIRECT_URI.to_string(),
            )
            .await
            {
                Ok(session) => {
                    if let Err(err) = save_discord_session_at(&session_path, &session) {
                        tracing::warn!(error = %err, "failed to persist Discord OAuth2 session");
                    }
                    if let Ok(mut cfg) = config_arc.lock() {
                        cfg.enabled = true;
                    }
                    desired_tx.send_modify(|d| d.enabled = true);
                    let _ = auth_tx.send(Some(session));
                }
                Err(err) => {
                    tracing::warn!(error = %err, "Discord OAuth2 sign-in failed");
                }
            }
            let _ = authorizing_tx.send(false);
        });
        if let Ok(mut guard) = self.oauth_task.lock() {
            *guard = Some(join);
        }
        Ok(authorize_url)
    }

    /// Cancels an in-flight browser OAuth2 sign-in flow and frees the loopback callback port.
    pub fn cancel_oauth_login(&self) {
        if let Ok(mut guard) = self.oauth_task.lock() {
            if let Some(handle) = guard.take() {
                handle.abort();
            }
        }
        let _ = self.authorizing_tx.send(false);
    }

    /// Clears presence, removes the persisted OAuth2 session file, and disconnects from Gateway.
    pub fn sign_out(&self) {
        self.cancel_oauth_login();
        clear_discord_session_at(&self.session_path);
        self.desired_tx.send_modify(|d| d.activity = None);
        let _ = self.auth_tx.send(None);
    }

    /// Forces an immediate Gateway reconnect, clearing any prior `AuthFailed` latch.
    pub fn reconnect(&self) {
        self.reconnect_tx.send_modify(|n| *n = n.wrapping_add(1));
    }

    /// Returns whether an OAuth2 session is currently loaded in memory.
    pub fn is_signed_in(&self) -> bool {
        self.auth_tx.borrow().is_some()
    }

    /// Returns the current connection status snapshot.
    pub fn status(&self) -> DiscordRpcStatus {
        self.status_rx.borrow().clone()
    }

    /// Subscribes to status updates for UI indicators.
    pub fn subscribe_status(&self) -> watch::Receiver<DiscordRpcStatus> {
        self.status_rx.clone()
    }

    /// Gracefully clears Discord activity (if connected) and stops the background actor.
    pub async fn shutdown(&self) {
        self.cancel_oauth_login();
        let _ = self.shutdown_tx.send(true);
        let handle = self.task.lock().await.take();
        if let Some(mut join_handle) = handle {
            if timeout(SHUTDOWN_TIMEOUT, &mut join_handle).await.is_err() {
                join_handle.abort();
                tracing::debug!("Discord Gateway actor shutdown timed out; aborted");
            }
        }
    }
}

impl Drop for DiscordRpcHandle {
    fn drop(&mut self) {
        if Arc::strong_count(&self.task) <= 1 {
            self.cancel_oauth_login();
            let _ = self.shutdown_tx.send(true);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use base64::engine::general_purpose::URL_SAFE_NO_PAD;
    use base64::Engine as _;
    use futures_util::{SinkExt, StreamExt};
    use sha2::{Digest, Sha256};
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    use tokio::net::TcpListener;
    use tokio_tungstenite::tungstenite::protocol::frame::coding::CloseCode;
    use tokio_tungstenite::tungstenite::protocol::CloseFrame;
    use tokio_tungstenite::tungstenite::Message;

    fn sample_track() -> DiscordTrackInfo {
        DiscordTrackInfo {
            title: "Test Track Title".to_string(),
            artist: "Test Artist".to_string(),
            album: Some("Test Album".to_string()),
            track_id: Some("dX3k_QDnzHE".to_string()),
            source: Some(ProviderSource::YouTubeMusic),
            artwork_url: Some("https://lh3.googleusercontent.com/test-cover=w544-h544".to_string()),
            listen_url: Some("https://music.youtube.com/watch?v=dX3k_QDnzHE".to_string()),
            duration_secs: Some(240.0),
            buttons: vec![
                DiscordButton {
                    label: "Listen on YouTube Music".to_string(),
                    url: "https://music.youtube.com/watch?v=dX3k_QDnzHE".to_string(),
                },
                DiscordButton {
                    label: GET_SONATA_BUTTON_LABEL.to_string(),
                    url: SONATA_PROJECT_URL.to_string(),
                },
            ],
        }
    }

    fn temp_path(label: &str) -> PathBuf {
        let nonce = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        std::env::temp_dir().join(format!("sonata-discord-{label}-{nonce}.json"))
    }

    #[test]
    fn pkce_pair_and_authorize_url_match_android_oauth_spec() {
        let (verifier, challenge) = generate_pkce_pair().expect("pkce");
        assert!(verifier.len() >= 43);
        let expected_challenge = URL_SAFE_NO_PAD.encode(Sha256::digest(verifier.as_bytes()));
        assert_eq!(challenge, expected_challenge);

        let state = generate_state().expect("state");
        assert!(!state.is_empty());

        let url = build_authorize_url(
            DEFAULT_SONATA_DISCORD_APP_ID,
            DISCORD_OAUTH_REDIRECT_URI,
            &state,
            &challenge,
        );
        assert!(url.starts_with(DISCORD_OAUTH_AUTHORIZE_URL));
        assert!(url.contains("client_id=1520387624861438002"));
        assert!(url.contains("response_type=code"));
        assert!(url.contains("code_challenge_method=S256"));
        assert!(url.contains("scope=openid%20sdk.social_layer_presence"));
        assert!(url.contains("redirect_uri=http%3A%2F%2F127.0.0.1%3A47291%2Fdiscord%2Fcallback"));
    }

    #[test]
    fn oauth_session_persistence_sanitizes_and_redacts_tokens() {
        let path = temp_path("persist");
        let tok = "test-oauth-access-token-1234567890";
        let ref_tok = "test-oauth-refresh-token-1234567890";
        let sess = DiscordOAuthSession {
            access_token: tok.to_string(),
            refresh_token: ref_tok.to_string(),
            expires_at_unix: 1_900_000_000,
            username: Some("TestUser".to_string()),
        };
        let dbg = format!("{sess:?}");
        assert!(!dbg.contains(tok));
        assert!(!dbg.contains(ref_tok));

        save_discord_session_at(&path, &sess).expect("save session");
        let loaded = load_discord_session_at(&path).expect("load session");
        assert_eq!(loaded, sess);
        clear_discord_session_at(&path);
        assert!(load_discord_session_at(&path).is_none());

        assert!(sanitize_token("Bearer test-token-123456789012345").is_none());
        assert!(sanitize_token("Bot test-token-123456789012345").is_none());
        assert!(sanitize_token("short").is_none());
        assert_eq!(
            sanitize_token("  \"test-token-123456789012345\"  ").as_deref(),
            Some("test-token-123456789012345")
        );
        let redacted =
            redact_discord_text("Authorization: Bearer my-sensitive-token-abc, err", None);
        assert!(!redacted.contains("my-sensitive-token-abc"));
    }

    #[tokio::test]
    async fn loopback_callback_ignores_favicon_and_validates_state() {
        let listener = TcpListener::bind("127.0.0.1:0").await.expect("bind");
        let addr = listener.local_addr().expect("addr");
        let server = tokio::spawn(async move {
            wait_for_oauth_callback(listener, "expected-state-1", Duration::from_secs(5)).await
        });

        let mut fav = tokio::net::TcpStream::connect(addr)
            .await
            .expect("fav conn");
        fav.write_all(b"GET /favicon.ico HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n")
            .await
            .expect("write fav");
        let mut buf = [0u8; 256];
        let n = fav.read(&mut buf).await.expect("read fav");
        assert!(String::from_utf8_lossy(&buf[..n]).contains("404 Not Found"));

        let mut cb = tokio::net::TcpStream::connect(addr).await.expect("cb conn");
        cb.write_all(
            b"GET /discord/callback?code=auth-code-xyz&state=expected-state-1 HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n",
        )
        .await
        .expect("write cb");
        let n2 = cb.read(&mut buf).await.expect("read cb");
        assert!(String::from_utf8_lossy(&buf[..n2]).contains("200 OK"));

        let code = server.await.expect("join").expect("callback code");
        assert_eq!(code, "auth-code-xyz");
    }

    #[tokio::test]
    async fn loopback_callback_rejects_mismatched_state() {
        let listener = TcpListener::bind("127.0.0.1:0").await.expect("bind");
        let addr = listener.local_addr().expect("addr");
        let server = tokio::spawn(async move {
            wait_for_oauth_callback(listener, "good-state", Duration::from_secs(5)).await
        });

        let mut cb = tokio::net::TcpStream::connect(addr).await.expect("cb conn");
        cb.write_all(
            b"GET /discord/callback?code=auth-code&state=wrong-state HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n",
        )
        .await
        .expect("write cb");
        let res = server.await.expect("join");
        assert!(res.is_err());
    }

    #[test]
    fn gateway_payload_builders_and_timestamps_match_discord_spec() {
        let identify = build_oauth_identify_payload("test-oauth-tok-1234567890");
        assert_eq!(identify["op"], 2);
        assert_eq!(identify["d"]["token"], "Bearer test-oauth-tok-1234567890");
        assert_eq!(identify["d"]["intents"], 0);
        assert_eq!(
            identify["d"]["properties"]["device"],
            DEFAULT_SONATA_DISCORD_APP_ID
        );

        let resume = build_resume_payload("test-oauth-tok-1234567890", "sess-1", 42);
        assert_eq!(resume["op"], 6);
        assert_eq!(resume["d"]["session_id"], "sess-1");
        assert_eq!(resume["d"]["seq"], 42);

        let state = DiscordPlaybackState::playing(sample_track(), 60.0, 2.0);
        let cfg = DiscordConfig::default();
        let now_ms = 1_700_000_000_000i64;
        let act = build_activity(&state, &cfg, now_ms).expect("activity");
        assert_eq!(act.details.as_deref(), Some("Test Track Title [2x]"));
        let ts = act.timestamps.expect("timestamps");
        assert_eq!(ts.start, now_ms - 30_000);
        assert_eq!(ts.end, Some(now_ms + 90_000));

        // Raw https artwork must not leak into Gateway assets.large_image unless proxied to mp:...
        let unproxied = build_gateway_presence_payload(Some(&act), None, "online");
        assert_eq!(unproxied["op"], 3);
        assert!(unproxied["d"]["activities"][0]["assets"]
            .get("large_image")
            .is_none());

        let proxied =
            build_gateway_presence_payload(Some(&act), Some("mp:external/abc123/test.jpg"), "dnd");
        assert_eq!(proxied["d"]["status"], "dnd");
        assert_eq!(
            proxied["d"]["activities"][0]["assets"]["large_image"],
            "mp:external/abc123/test.jpg"
        );
        assert_eq!(
            proxied["d"]["activities"][0]["buttons"][0],
            "Listen on YouTube Music"
        );
        assert_eq!(proxied["d"]["activities"][0]["buttons"][1], "Get Sonata");
        assert_eq!(
            proxied["d"]["activities"][0]["metadata"]["button_urls"][1],
            SONATA_PROJECT_URL
        );

        assert_eq!(
            normalize_external_asset_image("https://media.discordapp.net/external/xyz.png"),
            "mp:external/xyz.png"
        );
        assert_eq!(
            parse_external_asset_path(r#"[{"external_asset_path":"external/xyz.png"}]"#).as_deref(),
            Some("external/xyz.png")
        );
    }

    #[tokio::test]
    async fn gateway_actor_identifies_sets_presence_and_clears_on_shutdown() {
        let ws_listener = TcpListener::bind("127.0.0.1:0").await.expect("ws bind");
        let ws_addr = ws_listener.local_addr().expect("ws addr");
        let session_path = temp_path("ws-basic");
        save_discord_session_at(
            &session_path,
            &DiscordOAuthSession {
                access_token: "test-gateway-token-1234567890".to_string(),
                refresh_token: "test-refresh-token-1234567890".to_string(),
                expires_at_unix: 1_900_000_000,
                username: None,
            },
        )
        .expect("seed session");

        let server = tokio::spawn(async move {
            let (tcp, _) = ws_listener.accept().await.expect("accept ws");
            let mut ws = tokio_tungstenite::accept_async(tcp)
                .await
                .expect("ws handshake");
            ws.send(Message::Text(
                serde_json::json!({ "op": 10, "d": { "heartbeat_interval": 30000 } })
                    .to_string()
                    .into(),
            ))
            .await
            .expect("send hello");

            let ident_txt = ws
                .next()
                .await
                .expect("ident frame")
                .expect("ok")
                .into_text()
                .expect("txt");
            let ident: serde_json::Value = serde_json::from_str(&ident_txt).expect("json");
            assert_eq!(ident["op"], 2);
            assert_eq!(ident["d"]["token"], "Bearer test-gateway-token-1234567890");

            ws.send(Message::Text(
                serde_json::json!({
                    "op": 0,
                    "s": 1,
                    "t": "READY",
                    "d": {
                        "session_id": "sess-test-1",
                        "user": { "global_name": "TestOperator" },
                        "user_settings": { "status": "online" }
                    }
                })
                .to_string()
                .into(),
            ))
            .await
            .expect("send ready");

            let mut saw_track_presence = false;
            while let Some(Ok(Message::Text(txt))) = ws.next().await {
                let val: serde_json::Value = serde_json::from_str(&txt).expect("json");
                if val["op"] == 3 {
                    let acts = val["d"]["activities"].as_array().expect("activities");
                    if let Some(first) = acts.first() {
                        if first["details"] == "Test Track Title" {
                            saw_track_presence = true;
                            break;
                        }
                    }
                }
            }
            assert!(saw_track_presence, "expected track PRESENCE_UPDATE frame");
            // Wait for clear frame sent during shutdown.
            let mut saw_clear = false;
            while let Some(Ok(msg)) = ws.next().await {
                match msg {
                    Message::Text(txt) => {
                        let val: serde_json::Value = serde_json::from_str(&txt).expect("json");
                        if val["op"] == 3
                            && val["d"]["activities"].as_array().is_some_and(Vec::is_empty)
                        {
                            saw_clear = true;
                        }
                    }
                    Message::Close(_) => break,
                    _ => {}
                }
            }
            saw_clear
        });

        let handle = DiscordRpcHandle::spawn_custom(
            DiscordConfig::default(),
            session_path.clone(),
            GatewayEndpoints {
                gateway_url: format!("ws://{ws_addr}"),
                api_base_url: "http://127.0.0.1:1".to_string(),
                token_url: "http://127.0.0.1:1/token".to_string(),
            },
            sonata_core::http::http_client_builder()
                .timeout(Duration::from_secs(5))
                .build()
                .expect("test http client"),
        );
        handle.try_update_playback(DiscordPlaybackState::playing(sample_track(), 12.0, 1.0));

        let mut status_rx = handle.subscribe_status();
        let connected = tokio::time::timeout(Duration::from_secs(5), async {
            loop {
                if let DiscordRpcStatus::Connected { username } = status_rx.borrow().clone() {
                    return username;
                }
                if status_rx.changed().await.is_err() {
                    return None;
                }
            }
        })
        .await
        .expect("connected timeout");
        assert_eq!(connected.as_deref(), Some("TestOperator"));

        tokio::time::sleep(Duration::from_millis(120)).await;
        handle.shutdown().await;
        let saw_clear = server.await.expect("server join");
        assert!(saw_clear, "expected clear presence frame on shutdown");
        clear_discord_session_at(&session_path);
    }

    #[tokio::test]
    async fn gateway_actor_refreshes_oauth_token_once_on_close_4004() {
        let http_listener = TcpListener::bind("127.0.0.1:0").await.expect("http bind");
        let http_addr = http_listener.local_addr().expect("http addr");
        let http_server = tokio::spawn(async move {
            let (mut sock, _) = http_listener.accept().await.expect("accept http");
            let mut req = [0u8; 1024];
            let _ = sock.read(&mut req).await;
            let body = r#"{"access_token":"test-refreshed-token-9876543210","refresh_token":"test-refresh-new-9876543210","expires_in":3600}"#;
            let resp = format!(
                "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                body.len()
            );
            sock.write_all(resp.as_bytes()).await.expect("write resp");
        });

        let ws_listener = TcpListener::bind("127.0.0.1:0").await.expect("ws bind");
        let ws_addr = ws_listener.local_addr().expect("ws addr");
        let ws_server = tokio::spawn(async move {
            // Connection 1: reject stale token with 4004.
            let (tcp1, _) = ws_listener.accept().await.expect("ws1");
            let mut ws1 = tokio_tungstenite::accept_async(tcp1).await.expect("hs1");
            ws1.send(Message::Text(
                serde_json::json!({ "op": 10, "d": { "heartbeat_interval": 30000 } })
                    .to_string()
                    .into(),
            ))
            .await
            .expect("hello1");
            let _ = ws1.next().await;
            ws1.send(Message::Close(Some(CloseFrame {
                code: CloseCode::Library(gateway::FATAL_AUTH_CLOSE_CODE),
                reason: "Auth failed".into(),
            })))
            .await
            .expect("close 4004");

            // Connection 2: must carry refreshed token.
            let (tcp2, _) = ws_listener.accept().await.expect("ws2");
            let mut ws2 = tokio_tungstenite::accept_async(tcp2).await.expect("hs2");
            ws2.send(Message::Text(
                serde_json::json!({ "op": 10, "d": { "heartbeat_interval": 30000 } })
                    .to_string()
                    .into(),
            ))
            .await
            .expect("hello2");
            let ident2_txt = ws2
                .next()
                .await
                .expect("ident2")
                .expect("ok")
                .into_text()
                .expect("txt");
            let ident2: serde_json::Value = serde_json::from_str(&ident2_txt).expect("json");
            assert_eq!(
                ident2["d"]["token"],
                "Bearer test-refreshed-token-9876543210"
            );
            ws2.send(Message::Text(
                serde_json::json!({
                    "op": 0,
                    "s": 1,
                    "t": "READY",
                    "d": { "session_id": "sess-refreshed", "user": { "username": "RefreshedUser" } }
                })
                .to_string()
                .into(),
            ))
            .await
            .expect("ready2");
            tokio::time::sleep(Duration::from_millis(100)).await;
        });

        let session_path = temp_path("ws-refresh");
        save_discord_session_at(
            &session_path,
            &DiscordOAuthSession {
                access_token: "test-stale-token-0000000000".to_string(),
                refresh_token: "test-refresh-old-0000000000".to_string(),
                expires_at_unix: 1,
                username: Some("OldUser".to_string()),
            },
        )
        .expect("seed stale session");

        let handle = DiscordRpcHandle::spawn_custom(
            DiscordConfig::default(),
            session_path.clone(),
            GatewayEndpoints {
                gateway_url: format!("ws://{ws_addr}"),
                api_base_url: format!("http://{http_addr}"),
                token_url: format!("http://{http_addr}/oauth2/token"),
            },
            sonata_core::http::http_client_builder()
                .timeout(Duration::from_secs(5))
                .build()
                .expect("test http client"),
        );

        let mut status_rx = handle.subscribe_status();
        let connected = tokio::time::timeout(Duration::from_secs(5), async {
            loop {
                if let DiscordRpcStatus::Connected { username } = status_rx.borrow().clone() {
                    return username;
                }
                if status_rx.changed().await.is_err() {
                    return None;
                }
            }
        })
        .await
        .expect("refresh reconnect timeout");
        assert_eq!(connected.as_deref(), Some("RefreshedUser"));

        handle.shutdown().await;
        let _ = http_server.await;
        let _ = ws_server.await;
        let persisted = load_discord_session_at(&session_path).expect("persisted refreshed");
        assert_eq!(persisted.access_token, "test-refreshed-token-9876543210");
        clear_discord_session_at(&session_path);
    }

    #[test]
    fn from_track_suppresses_subsonic_signed_urls_and_local_paths() {
        let local = Track {
            id: "local:/home/user/test-file.flac".to_string(),
            title: "Test Local".to_string(),
            artist: "Test Artist".to_string(),
            album: "Test Album".to_string(),
            duration_secs: Some(120),
            thumbnail_url: Some("file:///home/user/cover.jpg".to_string()),
            source: ProviderSource::Extension,
            audio_badge: None,
            set_video_id: None,
            liked: false,
            album_id: None,
            is_explicit: false,
        };
        let info = DiscordTrackInfo::from_track(&local);
        assert!(info.artwork_url.is_none());
        assert!(info.listen_url.is_none());
        assert_eq!(info.buttons.len(), 2);
        assert_eq!(info.buttons[1].label, GET_SONATA_BUTTON_LABEL);
    }
}
