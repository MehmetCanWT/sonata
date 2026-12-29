//! Official Discord OAuth2 + PKCE (`S256`) loopback authentication and session persistence
//! for Social Layer Rich Presence (`openid sdk.social_layer_presence`).
//!
//! Uses Sonata's immutable public Application ID (`1520387624861438002`) with no client secret
//! and stores tokens in a private `0600` JSON file shared between Desktop (GPUI) and TUI.

use anyhow::{bail, Context, Result};
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use base64::Engine as _;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use sonata_core::auth::write_private_file_atomic;
use std::fmt;
use std::path::{Path, PathBuf};
use std::time::{Duration, SystemTime, UNIX_EPOCH};
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};
use tokio::net::TcpListener;
use tokio::time::timeout;

/// Discord OAuth2 authorization endpoint.
pub const DISCORD_OAUTH_AUTHORIZE_URL: &str = "https://discord.com/oauth2/authorize";
/// Discord OAuth2 token exchange and refresh endpoint.
pub const DISCORD_OAUTH_TOKEN_URL: &str = "https://discord.com/api/v10/oauth2/token";
/// Fixed loopback port registered in Discord Developer Portal for Desktop & TUI OAuth2 redirects.
pub const DISCORD_OAUTH_REDIRECT_PORT: u16 = 47291;
/// Callback path served by the temporary loopback HTTP listener.
pub const DISCORD_OAUTH_REDIRECT_PATH: &str = "/discord/callback";
/// Full loopback redirect URI registered in Discord Developer Portal.
pub const DISCORD_OAUTH_REDIRECT_URI: &str = "http://127.0.0.1:47291/discord/callback";
/// Official Discord Social Layer Rich Presence OAuth2 scopes.
pub const DISCORD_OAUTH_SCOPES: &str = "openid sdk.social_layer_presence";

const MIN_TOKEN_LEN: usize = 20;
const OAUTH_CALLBACK_TIMEOUT: Duration = Duration::from_secs(5 * 60);

/// Persisted Discord OAuth2 session shared between Sonata Desktop (GPUI) and Sonata TUI.
#[derive(Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct DiscordOAuthSession {
    pub access_token: String,
    #[serde(default)]
    pub refresh_token: String,
    #[serde(default)]
    pub expires_at_unix: u64,
    #[serde(default)]
    pub username: Option<String>,
}

impl fmt::Debug for DiscordOAuthSession {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("DiscordOAuthSession")
            .field("access_token_fp", &token_fingerprint(&self.access_token))
            .field(
                "has_refresh_token",
                &(!self.refresh_token.trim().is_empty()),
            )
            .field("expires_at_unix", &self.expires_at_unix)
            .field("username", &self.username)
            .finish()
    }
}

/// Default shared path for the private `0600` Discord OAuth2 session file.
pub fn default_discord_session_path() -> PathBuf {
    crate::config::AppConfig::config_dir().join("discord_oauth.json")
}

/// Loads and validates a saved [`DiscordOAuthSession`] from `path`.
pub fn load_discord_session_at(path: &Path) -> Option<DiscordOAuthSession> {
    let raw = std::fs::read_to_string(path).ok()?;
    let mut session: DiscordOAuthSession = serde_json::from_str(&raw).ok()?;
    session.access_token = sanitize_token(&session.access_token)?;
    session.refresh_token = session.refresh_token.trim().to_string();
    session.username = session
        .username
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string);
    Some(session)
}

/// Atomically persists `session` to `path` with owner-only (`0600`) file permissions.
pub fn save_discord_session_at(path: &Path, session: &DiscordOAuthSession) -> Result<()> {
    let clean_access = sanitize_token(&session.access_token)
        .ok_or_else(|| anyhow::anyhow!("refusing to save invalid Discord access token"))?;
    let normalized = DiscordOAuthSession {
        access_token: clean_access,
        refresh_token: session.refresh_token.trim().to_string(),
        expires_at_unix: session.expires_at_unix,
        username: session
            .username
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_string),
    };
    let encoded =
        serde_json::to_vec_pretty(&normalized).context("failed to serialize Discord session")?;
    write_private_file_atomic(path, &encoded).context("failed to write Discord OAuth session")
}

/// Removes the persisted Discord OAuth2 session file if present.
pub fn clear_discord_session_at(path: &Path) {
    let _ = std::fs::remove_file(path);
}

/// Normalizes a Discord OAuth2 access token by unwrapping quotes and rejecting empty,
/// placeholder, prefixed (`Bot ` / `Bearer `), or whitespace-containing values.
pub fn sanitize_token(raw: &str) -> Option<String> {
    let mut candidate = raw.trim();
    while candidate.len() >= 2
        && ((candidate.starts_with('"') && candidate.ends_with('"'))
            || (candidate.starts_with('\'') && candidate.ends_with('\'')))
    {
        candidate = candidate[1..candidate.len() - 1].trim();
    }
    if candidate.is_empty()
        || candidate.eq_ignore_ascii_case("null")
        || candidate.eq_ignore_ascii_case("undefined")
        || candidate.len() < MIN_TOKEN_LEN
        || candidate
            .chars()
            .any(|c| c.is_whitespace() || c.is_control())
    {
        return None;
    }
    let lower = candidate.to_ascii_lowercase();
    if lower.starts_with("bot ") || lower.starts_with("bearer ") {
        return None;
    }
    Some(candidate.to_string())
}

/// Formats a raw OAuth2 access token as `Bearer <token>` for Gateway `IDENTIFY` and REST calls.
pub fn bearer_token(raw: &str) -> String {
    let trimmed = raw.trim();
    if trimmed.len() >= 7 && trimmed[..7].eq_ignore_ascii_case("bearer ") {
        trimmed.to_string()
    } else {
        format!("Bearer {trimmed}")
    }
}

/// Computes a non-reversible 8-hex-char SHA-256 fingerprint safe for logs.
pub fn token_fingerprint(token: &str) -> String {
    let cleaned = token.trim();
    if cleaned.is_empty() {
        return "empty".to_string();
    }
    let digest = Sha256::digest(cleaned.as_bytes());
    format!(
        "{:02x}{:02x}{:02x}{:02x}",
        digest[0], digest[1], digest[2], digest[3]
    )
}

/// Redacts sensitive token values and authorization headers from diagnostic messages.
pub fn redact_discord_text(message: &str, token: Option<&str>) -> String {
    let mut out = message.to_string();
    if let Some(tok) = token.map(str::trim).filter(|t| t.len() >= 8) {
        out = out.replace(tok, "[REDACTED]");
    }
    // Redact Bearer tokens appearing inside headers or error strings.
    let lower = out.to_ascii_lowercase();
    if let Some(pos) = lower.find("bearer ") {
        let start = pos + 7;
        let end = out[start..]
            .find(|c: char| c.is_whitespace() || matches!(c, '"' | '\'' | ',' | ';'))
            .map_or(out.len(), |offset| start + offset);
        if end > start {
            out.replace_range(start..end, "[REDACTED]");
        }
    }
    out
}

/// Generates a cryptographic PKCE `(code_verifier, S256 code_challenge)` pair.
pub fn generate_pkce_pair() -> Result<(String, String)> {
    let mut bytes = [0u8; 64];
    getrandom::fill(&mut bytes).map_err(|e| anyhow::anyhow!("random PKCE error: {e}"))?;
    let verifier = URL_SAFE_NO_PAD.encode(bytes);
    let challenge = URL_SAFE_NO_PAD.encode(Sha256::digest(verifier.as_bytes()));
    Ok((verifier, challenge))
}

/// Generates a cryptographic OAuth2 CSRF `state` parameter.
pub fn generate_state() -> Result<String> {
    let mut bytes = [0u8; 16];
    getrandom::fill(&mut bytes).map_err(|e| anyhow::anyhow!("random state error: {e}"))?;
    Ok(URL_SAFE_NO_PAD.encode(bytes))
}

/// Builds the Discord OAuth2 PKCE authorization URL.
pub fn build_authorize_url(
    app_id: &str,
    redirect_uri: &str,
    state: &str,
    code_challenge: &str,
) -> String {
    format!(
        "{DISCORD_OAUTH_AUTHORIZE_URL}?client_id={}&response_type=code&redirect_uri={}&scope={}&state={}&code_challenge_method=S256&code_challenge={}",
        urlencoding::encode(app_id.trim()),
        urlencoding::encode(redirect_uri.trim()),
        urlencoding::encode(DISCORD_OAUTH_SCOPES),
        urlencoding::encode(state.trim()),
        urlencoding::encode(code_challenge.trim()),
    )
}

/// Opens `url` in the system browser in the background without polluting terminal stdout/stderr.
pub fn open_url_in_browser(url: &str) {
    #[cfg(target_os = "linux")]
    let mut cmd = {
        let mut c = std::process::Command::new("xdg-open");
        c.arg(url);
        c
    };
    #[cfg(target_os = "macos")]
    let mut cmd = {
        let mut c = std::process::Command::new("open");
        c.arg(url);
        c
    };
    #[cfg(target_os = "windows")]
    let mut cmd = {
        let mut c = std::process::Command::new("cmd");
        c.args(["/C", "start", "", url]);
        c
    };
    #[cfg(not(any(target_os = "linux", target_os = "macos", target_os = "windows")))]
    let mut cmd = {
        let mut c = std::process::Command::new("xdg-open");
        c.arg(url);
        c
    };
    cmd.stdin(std::process::Stdio::null())
        .stdout(std::process::Stdio::null())
        .stderr(std::process::Stdio::null());
    crate::config::configure_background_std_command(&mut cmd);
    let _ = cmd.spawn();
}

/// Binds the fixed loopback callback listener on `127.0.0.1:47291`.
pub async fn bind_oauth_callback_listener() -> Result<TcpListener> {
    TcpListener::bind(("127.0.0.1", DISCORD_OAUTH_REDIRECT_PORT))
        .await
        .with_context(|| {
            format!(
                "cannot bind Discord OAuth2 callback on 127.0.0.1:{DISCORD_OAUTH_REDIRECT_PORT}"
            )
        })
}

/// Waits for the browser to redirect to `/discord/callback?code=...&state=...` on `listener`.
///
/// Unrelated requests (e.g. `/favicon.ico`) receive a `404` and are skipped. State mismatches
/// respond with `400` and return an error so CSRF attempts are rejected.
pub async fn wait_for_oauth_callback(
    listener: TcpListener,
    expected_state: &str,
    wait_timeout: Duration,
) -> Result<String> {
    let deadline = tokio::time::Instant::now() + wait_timeout;
    loop {
        let remaining = deadline.saturating_duration_since(tokio::time::Instant::now());
        if remaining.is_zero() {
            bail!("Discord OAuth2 sign-in timed out");
        }
        let (mut stream, _) = timeout(remaining, listener.accept())
            .await
            .context("Discord OAuth2 sign-in timed out")?
            .context("failed to accept Discord OAuth2 callback")?;

        let mut reader = BufReader::new(&mut stream);
        let mut request_line = String::new();
        if reader.read_line(&mut request_line).await.is_err() {
            continue;
        }
        let target = request_line.split_whitespace().nth(1).unwrap_or("");
        let (path, query) = target.split_once('?').unwrap_or((target, ""));
        if path != DISCORD_OAUTH_REDIRECT_PATH {
            let _ = write_http_html(
                &mut stream,
                "404 Not Found",
                "Not Found",
                "This endpoint only handles Sonata Discord OAuth2 callbacks.",
            )
            .await;
            continue;
        }

        let mut code: Option<String> = None;
        let mut state: Option<String> = None;
        let mut error: Option<String> = None;
        for pair in query.split('&').filter(|s| !s.is_empty()) {
            let (k, v) = pair.split_once('=').unwrap_or((pair, ""));
            let decoded = urlencoding::decode(v)
                .map(|c| c.into_owned())
                .unwrap_or_else(|_| v.to_string());
            match k {
                "code" => code = Some(decoded),
                "state" => state = Some(decoded),
                "error" => error = Some(decoded),
                _ => {}
            }
        }

        if state.as_deref() != Some(expected_state) {
            let _ = write_http_html(
                &mut stream,
                "400 Bad Request",
                "Sign-in rejected",
                "OAuth2 state mismatch. Please retry signing in from Sonata.",
            )
            .await;
            bail!("Discord OAuth2 callback rejected: state mismatch");
        }
        if let Some(err) = error.filter(|s| !s.trim().is_empty()) {
            let _ = write_http_html(
                &mut stream,
                "200 OK",
                "Discord sign-in cancelled",
                "Authorization was denied. You can close this tab and return to Sonata.",
            )
            .await;
            bail!("Discord OAuth2 authorization denied: {err}");
        }
        let Some(code) = code.filter(|s| !s.trim().is_empty()) else {
            let _ = write_http_html(
                &mut stream,
                "400 Bad Request",
                "Missing authorization code",
                "Discord did not return an authorization code. Please retry from Sonata.",
            )
            .await;
            bail!("Discord OAuth2 callback missing authorization code");
        };

        let _ = write_http_html(
            &mut stream,
            "200 OK",
            "Connected to Sonata",
            "Discord Rich Presence is now authorized. You can close this tab and return to Sonata.",
        )
        .await;
        return Ok(code);
    }
}

async fn write_http_html(
    stream: &mut tokio::net::TcpStream,
    status: &str,
    heading: &str,
    body_text: &str,
) -> std::io::Result<()> {
    let body = format!(
        "<!doctype html><html><head><meta charset=\"utf-8\"><title>{heading}</title>\
         <style>body{{background:#0a0e17;color:#f0f4fc;font-family:system-ui,sans-serif;\
         display:flex;align-items:center;justify-content:center;min-height:100vh;margin:0}}\
         main{{max-width:420px;padding:32px;border-radius:16px;background:#131b2b;\
         border:1px solid #2a3750;text-align:center}}h1{{margin:0 0 12px;color:#6ce5ff;\
         font-size:20px}}p{{margin:0;color:#9aa8c2;line-height:1.5}}</style></head>\
         <body><main><h1>{heading}</h1><p>{body_text}</p></main></body></html>"
    );
    let resp = format!(
        "HTTP/1.1 {status}\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
        body.len()
    );
    stream.write_all(resp.as_bytes()).await?;
    stream.flush().await
}

#[derive(Deserialize)]
struct TokenResponse {
    access_token: String,
    #[serde(default)]
    refresh_token: String,
    #[serde(default)]
    expires_in: u64,
}

fn now_unix_secs() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

/// Exchanges an OAuth2 authorization code and PKCE verifier for access/refresh tokens.
pub async fn exchange_code(
    http: &reqwest::Client,
    token_url: &str,
    code: &str,
    code_verifier: &str,
    redirect_uri: &str,
    app_id: &str,
) -> Result<DiscordOAuthSession> {
    let form = [
        ("client_id", app_id),
        ("grant_type", "authorization_code"),
        ("code", code),
        ("redirect_uri", redirect_uri),
        ("code_verifier", code_verifier),
    ];
    perform_token_request(http, token_url, &form, "authorization_code", None).await
}

/// Error returned by [`refresh_access_token_detailed`], distinguishing permanent OAuth2
/// rejection (session should be cleared) from transient failures (keep session).
#[derive(Debug)]
pub enum RefreshTokenError {
    Permanent {
        status: u16,
        error_code: Option<String>,
        message: String,
    },
    Transient(anyhow::Error),
}

impl fmt::Display for RefreshTokenError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Permanent {
                status,
                error_code: Some(code),
                ..
            } => write!(f, "Discord OAuth2 refresh_token HTTP {status} ({code})"),
            Self::Permanent { status, .. } => {
                write!(f, "Discord OAuth2 refresh_token HTTP {status}")
            }
            Self::Transient(err) => write!(f, "{err}"),
        }
    }
}

impl std::error::Error for RefreshTokenError {}

/// Classifies whether a Discord OAuth2 token error response represents a permanent rejection.
pub fn is_permanent_oauth_rejection(status: u16, body: &str) -> (bool, Option<String>) {
    let error_code = serde_json::from_str::<serde_json::Value>(body)
        .ok()
        .and_then(|v| {
            v.get("error")
                .and_then(serde_json::Value::as_str)
                .map(|s| s.trim().to_ascii_lowercase())
        })
        .filter(|s| !s.is_empty());
    let permanent = status == 401
        || matches!(
            error_code.as_deref(),
            Some("invalid_grant" | "invalid_client" | "unauthorized_client" | "invalid_scope")
        );
    (permanent, error_code)
}

/// Refreshes an expired Discord OAuth2 access token using `refresh_token`, distinguishing
/// permanent rejections from transient failures.
pub async fn refresh_access_token_detailed(
    http: &reqwest::Client,
    token_url: &str,
    refresh_token: &str,
    app_id: &str,
) -> std::result::Result<DiscordOAuthSession, RefreshTokenError> {
    let clean_refresh = refresh_token.trim();
    if clean_refresh.is_empty() {
        return Err(RefreshTokenError::Transient(anyhow::anyhow!(
            "missing Discord OAuth2 refresh token"
        )));
    }
    let form = [
        ("client_id", app_id),
        ("grant_type", "refresh_token"),
        ("refresh_token", clean_refresh),
    ];
    let resp = http
        .post(token_url)
        .header(reqwest::header::ACCEPT, "application/json")
        .form(&form)
        .send()
        .await
        .with_context(|| "Discord OAuth2 refresh_token request failed")
        .map_err(RefreshTokenError::Transient)?;
    let status = resp.status();
    let raw = resp.text().await.unwrap_or_default();
    if !status.is_success() {
        let preview = redact_discord_text(&raw.replace('\n', " "), Some(clean_refresh));
        let short: String = preview.chars().take(180).collect();
        let (permanent, error_code) = is_permanent_oauth_rejection(status.as_u16(), &raw);
        let hint = if error_code.as_deref() == Some("invalid_client") {
            " (verify Discord Developer Portal Public Client is enabled or re-authenticate)"
        } else {
            ""
        };
        tracing::warn!(
            http = status.as_u16(),
            grant_type = "refresh_token",
            detail = %format!("{short}{hint}"),
            "Discord OAuth2 failed"
        );
        return if permanent {
            Err(RefreshTokenError::Permanent {
                status: status.as_u16(),
                error_code,
                message: short,
            })
        } else {
            Err(RefreshTokenError::Transient(anyhow::anyhow!(
                "Discord OAuth2 refresh_token HTTP {}",
                status.as_u16()
            )))
        };
    }
    parse_token_response(&raw, "refresh_token", Some(clean_refresh.to_string()))
        .map_err(RefreshTokenError::Transient)
}

/// Refreshes an expired Discord OAuth2 access token using `refresh_token`.
pub async fn refresh_access_token(
    http: &reqwest::Client,
    token_url: &str,
    refresh_token: &str,
    app_id: &str,
) -> Result<DiscordOAuthSession> {
    refresh_access_token_detailed(http, token_url, refresh_token, app_id)
        .await
        .map_err(|err| anyhow::anyhow!("{err}"))
}

fn parse_token_response(
    raw: &str,
    grant_type: &str,
    fallback_refresh: Option<String>,
) -> Result<DiscordOAuthSession> {
    let parsed: TokenResponse = serde_json::from_str(raw)
        .with_context(|| format!("invalid Discord OAuth2 {grant_type} JSON"))?;
    let access_token = sanitize_token(&parsed.access_token)
        .ok_or_else(|| anyhow::anyhow!("missing or invalid access_token in OAuth2 response"))?;
    let refresh_token = {
        let rt = parsed.refresh_token.trim();
        if !rt.is_empty() {
            rt.to_string()
        } else {
            fallback_refresh.unwrap_or_default()
        }
    };
    let expires_at_unix = if parsed.expires_in > 0 {
        now_unix_secs().saturating_add(parsed.expires_in)
    } else {
        0
    };
    tracing::info!(
        grant_type,
        fp = %token_fingerprint(&access_token),
        expires_in = parsed.expires_in,
        "Discord OAuth2 token exchange succeeded"
    );
    Ok(DiscordOAuthSession {
        access_token,
        refresh_token,
        expires_at_unix,
        username: None,
    })
}

async fn perform_token_request(
    http: &reqwest::Client,
    token_url: &str,
    form: &[(&str, &str)],
    grant_type: &str,
    fallback_refresh: Option<String>,
) -> Result<DiscordOAuthSession> {
    let resp = http
        .post(token_url)
        .header(reqwest::header::ACCEPT, "application/json")
        .form(form)
        .send()
        .await
        .with_context(|| format!("Discord OAuth2 {grant_type} request failed"))?;
    let status = resp.status();
    let raw = resp.text().await.unwrap_or_default();
    if !status.is_success() {
        let preview = redact_discord_text(&raw.replace('\n', " "), None);
        let short: String = preview.chars().take(180).collect();
        tracing::warn!(http = status.as_u16(), grant_type, detail = %short, "Discord OAuth2 failed");
        bail!("Discord OAuth2 {grant_type} HTTP {}", status.as_u16());
    }
    parse_token_response(&raw, grant_type, fallback_refresh)
}

/// Runs the complete browser OAuth2 PKCE loopback flow using an already-bound `listener`.
pub async fn complete_loopback_oauth_flow(
    http: reqwest::Client,
    listener: TcpListener,
    token_url: String,
    app_id: String,
    verifier: String,
    expected_state: String,
    redirect_uri: String,
) -> Result<DiscordOAuthSession> {
    let code = wait_for_oauth_callback(listener, &expected_state, OAUTH_CALLBACK_TIMEOUT).await?;
    exchange_code(&http, &token_url, &code, &verifier, &redirect_uri, &app_id).await
}

#[cfg(test)]
mod tests {
    use super::is_permanent_oauth_rejection;

    #[test]
    fn classifies_permanent_vs_transient_oauth_refresh_errors() {
        let (perm, code) = is_permanent_oauth_rejection(401, r#"{"error":"invalid_client"}"#);
        assert!(perm);
        assert_eq!(code.as_deref(), Some("invalid_client"));

        let (perm, code) = is_permanent_oauth_rejection(400, r#"{"error":"invalid_grant"}"#);
        assert!(perm);
        assert_eq!(code.as_deref(), Some("invalid_grant"));

        let (perm, code) = is_permanent_oauth_rejection(503, "service unavailable");
        assert!(!perm);
        assert_eq!(code, None);

        let (perm, code) = is_permanent_oauth_rejection(429, r#"{"error":"rate_limited"}"#);
        assert!(!perm);
        assert_eq!(code.as_deref(), Some("rate_limited"));
    }
}
