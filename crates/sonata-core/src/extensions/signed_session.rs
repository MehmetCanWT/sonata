//! Signed-session gateway (`signedSession@3` / `sessionGrant@1`) for `.sflx` extensions.
//!
//! 1. **Bootstrap & Verification**: calls `GET <baseUrl><endpoints.bootstrap>` to obtain either an
//!    immediate session or a browser/webview verification challenge URL (`<endpoints.challenge>`).
//! 2. **Grant Exchange & Refresh**: exchanges a user-completed verification `grant` token via
//!    `POST <endpoints.exchange>` and refreshes expiring sessions via signed `POST <endpoints.refresh>`.
//! 3. **Rolling HMAC Signing**: signs `session.signedFetch()` requests with rolling window
//!    HMAC-SHA256 keys and stores credentials privately (`0o600`).

use crate::extensions::manifest::SignedSessionConfig;
use crate::extensions::store::write_atomic_private;
use crate::paths::CorePaths;
use crate::providers::read_response_bytes_limited;
use crate::redaction::sensitive_text;
use anyhow::{bail, Context, Result};
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use base64::Engine as _;
use hmac::{Hmac, Mac};
use reqwest::{Client, Url};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::collections::{BTreeMap, HashMap};
use std::fs;
use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

const MAX_GATEWAY_RESPONSE_BYTES: usize = 16 * 1024 * 1024;
const DEFAULT_CALLBACK_URL: &str = "sonata://session-grant";
const CHALLENGE_TTL_SECS: u64 = 180;
const REFRESH_WINDOW_SECS: i64 = 7200;

/// Pending interactive verification challenge waiting for user completion in an in-app webview.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PendingSessionVerification {
    pub extension_id: String,
    pub auth_url: String,
    pub callback_url: String,
    pub state: String,
    pub created_at_secs: u64,
    #[serde(default)]
    pub scope: String,
    #[serde(default)]
    pub revision: u64,
}

/// Persisted private signed-session record for a `(namespace, base_url, app_version, platform)` scope.
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
struct SessionRecord {
    #[serde(default)]
    install_id: String,
    #[serde(default)]
    revision: u64,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    session_id: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    session_secret: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    expires_at: String,
    #[serde(default)]
    refresh_after: String,
    #[serde(default)]
    refresh_retry_at: u64,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    namespace: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    base_url: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    app_version: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    platform: String,
}

impl SessionRecord {
    fn usable(&self, now_secs: i64) -> bool {
        !self.session_id.trim().is_empty()
            && !self.session_secret.trim().is_empty()
            && parse_rfc3339_unix_secs(&self.expires_at).is_some_and(|exp| now_secs < exp)
    }

    fn refresh_due(&self, cfg: &SignedSessionConfig, now_secs: i64) -> bool {
        !cfg.endpoints.refresh.trim().is_empty()
            && !self.session_id.is_empty()
            && !self.session_secret.is_empty()
            && now_secs >= self.refresh_retry_at as i64
            && parse_rfc3339_unix_secs(&self.expires_at).is_some_and(|exp| {
                exp <= now_secs
                    || parse_rfc3339_unix_secs(&self.refresh_after)
                        .map_or(exp - now_secs <= REFRESH_WINDOW_SECS, |due| now_secs >= due)
            })
    }

    fn generation(&self) -> String {
        if self.session_id.is_empty() || self.session_secret.is_empty() {
            return String::new();
        }
        let mut h = Sha256::new();
        h.update(self.session_id.as_bytes());
        h.update(b"\n");
        h.update(self.session_secret.as_bytes());
        hex_lower(&h.finalize())
    }

    fn clear_credentials(&mut self) {
        self.session_id.clear();
        self.session_secret.clear();
        self.expires_at.clear();
        self.refresh_after.clear();
        self.refresh_retry_at = 0;
    }

    fn normalize_scope(&mut self, cfg: &SignedSessionConfig) -> bool {
        let ns = normalize_namespace(&cfg.namespace);
        let base = cfg.base_url.trim();
        let ver = cfg.app_version.trim();
        let plat = cfg.platform.trim();
        if self.namespace == ns
            && self.base_url == base
            && self.app_version == ver
            && self.platform == plat
        {
            return false;
        }
        if !self.namespace.is_empty()
            || !self.base_url.is_empty()
            || !self.app_version.is_empty()
            || !self.platform.is_empty()
        {
            self.clear_credentials();
        }
        self.namespace = ns;
        self.base_url = base.to_string();
        self.app_version = ver.to_string();
        self.platform = plat.to_string();
        true
    }
}

#[derive(Debug, Default)]
struct ScopeRuntimeState {
    blocked_generations: std::collections::HashSet<String>,
    scope_locks: HashMap<PathBuf, Arc<tokio::sync::Mutex<()>>>,
    pending_by_ext: HashMap<String, PendingSessionVerification>,
}

/// Thread-safe coordinator for all extension signed-session scopes.
pub struct SignedSessionManager {
    paths: CorePaths,
    http: Client,
    state: Arc<Mutex<ScopeRuntimeState>>,
    disk_lock: Arc<Mutex<()>>,
}

impl SignedSessionManager {
    pub fn new(paths: CorePaths, http: Client) -> Self {
        let pending_by_ext = fs::read_dir(paths.extensions_dir().join("signed_sessions"))
            .ok()
            .into_iter()
            .flatten()
            .take(256)
            .filter_map(|entry| {
                let entry = entry.ok()?;
                if !entry.file_name().to_str()?.starts_with(".pending-") {
                    return None;
                }
                let bytes = fs::read(entry.path()).ok()?;
                let pending: PendingSessionVerification = serde_json::from_slice(&bytes).ok()?;
                if now_unix_secs().saturating_sub(pending.created_at_secs) >= CHALLENGE_TTL_SECS {
                    return None;
                }
                Some((pending.extension_id.clone(), pending))
            })
            .collect();
        Self {
            paths,
            http,
            state: Arc::new(Mutex::new(ScopeRuntimeState {
                pending_by_ext,
                ..Default::default()
            })),
            disk_lock: Arc::new(Mutex::new(())),
        }
    }

    fn scope_lock(&self, cfg: &SignedSessionConfig) -> Result<Arc<tokio::sync::Mutex<()>>> {
        let path = self.record_path(cfg)?;
        let mut state = self.state.lock().unwrap_or_else(|p| p.into_inner());
        Ok(state.scope_locks.entry(path).or_default().clone())
    }

    /// Returns any non-expired pending verification challenge for `ext_id` (or the latest pending one).
    pub fn pending_verification(&self, ext_id: Option<&str>) -> Option<PendingSessionVerification> {
        let now = now_unix_secs();
        let mut guard = self.state.lock().unwrap_or_else(|p| p.into_inner());
        guard
            .pending_by_ext
            .retain(|_, p| now.saturating_sub(p.created_at_secs) < CHALLENGE_TTL_SECS);
        if let Some(id) = ext_id {
            guard.pending_by_ext.get(id).cloned()
        } else {
            guard
                .pending_by_ext
                .values()
                .max_by_key(|p| p.created_at_secs)
                .cloned()
        }
    }

    pub fn clear_pending_for(&self, ext_id: &str) {
        let mut guard = self.state.lock().unwrap_or_else(|p| p.into_inner());
        guard.pending_by_ext.remove(ext_id);
        let _ = fs::remove_file(self.pending_path(ext_id));
    }

    fn pending_path(&self, ext_id: &str) -> PathBuf {
        let hash = hex_lower(&Sha256::digest(ext_id.as_bytes()));
        self.paths
            .extensions_dir()
            .join("signed_sessions")
            .join(format!(".pending-{}.json", &hash[..16]))
    }

    async fn remove_pending(&self, ext_id: &str) -> Result<()> {
        let path = self.pending_path(ext_id);
        tokio::task::spawn_blocking(move || match fs::remove_file(path) {
            Ok(()) => Ok(()),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(()),
            Err(e) => Err(e.into()),
        })
        .await?
    }

    /// Returns `true` if `config` currently has a usable, unblocked signed session on disk.
    pub fn is_authenticated(&self, config: &SignedSessionConfig) -> bool {
        let cfg = apply_defaults(config.clone());
        let Ok(record) = self.load_record(&cfg) else {
            return false;
        };
        let guard = self.state.lock().unwrap_or_else(|p| p.into_inner());
        let gen = record.generation();
        let blocked = !gen.is_empty() && guard.blocked_generations.contains(&gen);
        record.usable(now_unix_secs() as i64) && !blocked
    }

    /// Whether credentials exist, even if expired; never includes the signing secret.
    pub fn has_session_credentials(&self, config: &SignedSessionConfig) -> bool {
        self.load_record(&apply_defaults(config.clone()))
            .is_ok_and(|record| !record.session_id.is_empty() && !record.session_secret.is_empty())
    }

    /// Returns the stored RFC3339 expiry timestamp for `config`, if any.
    pub fn session_expires_at(&self, config: &SignedSessionConfig) -> Option<String> {
        let cfg = apply_defaults(config.clone());
        let record = self.load_record(&cfg).ok()?;
        let exp = record.expires_at.trim();
        (!exp.is_empty()).then(|| exp.to_string())
    }

    fn is_generation_blocked(&self, gen: &str) -> bool {
        !gen.is_empty()
            && self
                .state
                .lock()
                .unwrap_or_else(|p| p.into_inner())
                .blocked_generations
                .contains(gen)
    }

    fn should_refresh_record(
        &self,
        cfg: &SignedSessionConfig,
        record: &SessionRecord,
        now_secs: i64,
    ) -> bool {
        let blocked_before = self.is_generation_blocked(&record.generation());
        record.refresh_due(cfg, now_secs)
            || (blocked_before
                && !cfg.endpoints.refresh.trim().is_empty()
                && !record.session_id.is_empty()
                && !record.session_secret.is_empty()
                && now_secs >= record.refresh_retry_at as i64)
    }

    /// Silently refreshes an authenticated session when due without ever initiating bootstrap.
    /// Returns `Ok(true)` if a refresh succeeded, or `Ok(false)` if no refresh was due.
    pub async fn refresh_if_due(&self, config: &SignedSessionConfig) -> Result<bool> {
        let cfg = apply_defaults(config.clone());
        let lock = self.scope_lock(&cfg)?;
        let _guard = lock.lock().await;
        let record = self.read_record(&cfg).await?;
        let now_secs = now_unix_secs() as i64;
        if !self.should_refresh_record(&cfg, &record, now_secs) {
            return Ok(false);
        }
        self.try_refresh(&cfg, &record, Duration::from_secs(10))
            .await?;
        Ok(true)
    }

    /// Returns JSON status matching the extension `session.status()` contract.
    pub fn status(&self, config: &SignedSessionConfig) -> Result<Value> {
        let cfg = apply_defaults(config.clone());
        let record = self.load_record(&cfg)?;
        let guard = self.state.lock().unwrap_or_else(|p| p.into_inner());
        let gen = record.generation();
        let blocked = !gen.is_empty() && guard.blocked_generations.contains(&gen);
        let authenticated = record.usable(now_unix_secs() as i64) && !blocked;
        Ok(json!({
            "authenticated": authenticated,
            "verification_required": blocked || !authenticated,
            "expires_at": record.expires_at,
            "install_id": record.install_id,
            "session_id": record.session_id,
            "app_version": cfg.app_version,
            "platform": cfg.platform
        }))
    }

    /// Clears stored session credentials and any pending verification challenge.
    pub fn clear(&self, ext_id: &str, config: &SignedSessionConfig) -> Result<()> {
        let cfg = apply_defaults(config.clone());
        let mut guard = self.state.lock().unwrap_or_else(|p| p.into_inner());
        let _disk = self.disk_lock.lock().unwrap_or_else(|p| p.into_inner());
        let path = self.record_path(&cfg)?;
        let mut record = Self::load_record_at(&cfg, &path)?;
        record.revision = record.revision.saturating_add(1);
        let old_generation = record.generation();
        record.clear_credentials();
        Self::save_record_at(&path, &record)?;
        guard.blocked_generations.remove(&old_generation);
        guard.pending_by_ext.remove(ext_id);
        let _ = fs::remove_file(self.pending_path(ext_id));
        Ok(())
    }

    /// Ensures a session exists or initiates bootstrap, returning a pending challenge if user verification is needed.
    pub async fn start_verification(
        &self,
        ext_id: &str,
        config: &SignedSessionConfig,
    ) -> Result<Option<PendingSessionVerification>> {
        let cfg = apply_defaults(config.clone());
        let lock = self.scope_lock(&cfg)?;
        let _guard = lock.lock().await;
        let record = self.read_record(&cfg).await?;
        let now_secs = now_unix_secs() as i64;
        if self.should_refresh_record(&cfg, &record, now_secs) {
            // A failed refresh must retain the live credentials and must not delay every track.
            let _ = self
                .try_refresh(&cfg, &record, Duration::from_secs(10))
                .await;
        }
        let latest = self.read_record(&cfg).await?;
        if latest.revision != record.revision {
            bail!("SESSION_CHANGED");
        }
        let blocked = self
            .state
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .blocked_generations
            .contains(&latest.generation());
        if latest.usable(now_unix_secs() as i64) && !blocked {
            return Ok(None);
        }
        if let Some(existing) = self.pending_verification(Some(ext_id)) {
            let scope = self
                .record_path(&cfg)?
                .file_name()
                .unwrap_or_default()
                .to_string_lossy()
                .into_owned();
            if existing.scope == scope {
                return Ok(Some(existing));
            }
            self.remove_pending(ext_id).await?;
            self.state
                .lock()
                .unwrap_or_else(|p| p.into_inner())
                .pending_by_ext
                .remove(ext_id);
        }
        self.bootstrap(ext_id, &cfg, record.revision).await
    }

    /// Exchanges a verification grant (raw `gr_...` token or callback URL) for a signed session.
    pub async fn complete_grant(
        &self,
        ext_id: &str,
        config: &SignedSessionConfig,
        grant_or_callback: &str,
    ) -> Result<()> {
        let cfg = apply_defaults(config.clone());
        let lock = self.scope_lock(&cfg)?;
        let _guard = lock.lock().await;
        let (grant, callback_state) = parse_grant_from_input(grant_or_callback)
            .ok_or_else(|| anyhow::anyhow!("missing verification grant token"))?;

        // Validate state if a pending challenge exists and callback carried a state parameter.
        let mut callback_revision = None;
        if let Some(cb_state) = callback_state {
            let pending = self
                .pending_verification(Some(ext_id))
                .ok_or_else(|| anyhow::anyhow!("verification challenge expired"))?;
            if pending.state.is_empty() || pending.state != cb_state {
                bail!("verification state mismatch");
            }
            callback_revision = Some(pending.revision);
        }

        self.check_auth_backoff_async(&cfg).await?;
        let mut record = self.read_record(&cfg).await?;
        if callback_revision.is_some_and(|revision| revision != record.revision) {
            bail!("SESSION_CHANGED");
        }
        let exchange_url = resolve_endpoint(&cfg, &cfg.endpoints.exchange)?;
        let payload = json!({
            "grant": grant,
            "install_id": record.install_id,
            "app_version": cfg.app_version,
            "platform": cfg.platform
        });

        let mut last_err = None;
        let mut exchanged_body: Option<Value> = None;
        for attempt in 0..3 {
            let resp = self
                .http
                .post(exchange_url.clone())
                .header("Accept", "application/json")
                .header("Content-Type", "application/json")
                .header("User-Agent", format!("Sonata/{}", cfg.app_version))
                .timeout(Duration::from_secs(20))
                .json(&payload)
                .send()
                .await;
            match resp {
                Ok(r) => {
                    let status = r.status().as_u16();
                    let retry_secs = parse_retry_after_header(r.headers());
                    let bytes =
                        read_response_bytes_limited(r, MAX_GATEWAY_RESPONSE_BYTES, "ext-exchange")
                            .await?;
                    if status == 429 {
                        let retry = retry_secs
                            .max(GatewayErrorContract::parse(&bytes).retry_after_seconds)
                            .max(60);
                        self.record_auth_backoff_async(&cfg, retry as u64).await?;
                        bail!("SESSION_AUTH_PAUSED");
                    }
                    if !(200..300).contains(&status) {
                        bail!("session exchange failed: HTTP {status}");
                    }
                    let val: Value = serde_json::from_slice(&bytes)
                        .context("decode session exchange response")?;
                    exchanged_body = Some(val);
                    break;
                }
                Err(err) => {
                    last_err = Some(err);
                    if attempt < 2 {
                        tokio::time::sleep(Duration::from_millis(500)).await;
                    }
                }
            }
        }

        let body = match exchanged_body {
            Some(v) => v,
            None => {
                let reason = last_err
                    .map(|e| sensitive_text(&e.to_string()))
                    .unwrap_or_else(|| "session exchange did not complete".to_string());
                bail!("{reason}");
            }
        };

        let session_id = json_str_ci(&body, "session_id").unwrap_or_default();
        let session_secret = json_str_ci(&body, "session_secret").unwrap_or_default();
        let expires_at = json_str_ci(&body, "expires_at").unwrap_or_default();
        if session_id.is_empty() || session_secret.is_empty() || expires_at.is_empty() {
            bail!("session exchange response missing session fields");
        }

        record.session_id = session_id;
        record.session_secret = session_secret;
        record.expires_at = expires_at;
        record.refresh_after = json_str_ci(&body, "refresh_after").unwrap_or_default();
        record.refresh_retry_at = 0;
        if !record.usable(now_unix_secs() as i64) {
            bail!("session exchange returned an invalid expiry");
        }
        self.persist_record(&cfg, &record).await?;
        self.record_auth_backoff_async(&cfg, 0).await?;
        self.remove_pending(ext_id).await?;

        let mut guard = self.state.lock().unwrap_or_else(|p| p.into_inner());
        guard.blocked_generations.remove(&record.generation());
        guard.pending_by_ext.remove(ext_id);
        Ok(())
    }

    /// Executes an authenticated `session.signedFetch(method, path, body, headers)` call.
    #[allow(clippy::too_many_arguments)] // Mirrors the extension signedFetch host contract.
    pub async fn signed_fetch(
        &self,
        ext_id: &str,
        config: &SignedSessionConfig,
        method: &str,
        path: &str,
        body: &str,
        extra_headers: &BTreeMap<String, String>,
        timeout: Duration,
    ) -> Result<Value> {
        let cfg = apply_defaults(config.clone());
        let method_upper = method.trim().to_ascii_uppercase();
        if method_upper.is_empty() {
            bail!("HTTP method is required");
        }

        // Refresh/bootstrap share one authority with manual verification and Android maintenance.
        // Transient network errors propagate as network errors, never as VERIFY_REQUIRED.
        if let Some(pending) = self.start_verification(ext_id, &cfg).await? {
            return Ok(verification_required_value(&pending.auth_url));
        }
        let mut record = self.read_record(&cfg).await?;
        if !record.usable(now_unix_secs() as i64) {
            bail!("SESSION_CHANGED");
        }

        let mut session_retries = 0u8;
        let mut provider_retries = 0u8;
        let mut request_auth_retried = false;

        loop {
            let resp = self
                .send_signed_request(
                    &cfg,
                    &record,
                    &method_upper,
                    path,
                    body,
                    extra_headers,
                    timeout,
                )
                .await?;
            let contract = GatewayErrorContract::parse(&resp.body_bytes);

            if resp.status == 403
                && contract.origin == "gateway"
                && contract.code == "REQUEST_AUTH_INVALID"
            {
                let latest = self.read_record(&cfg).await?;
                if latest.revision != record.revision {
                    bail!("SESSION_CHANGED");
                }
                if !request_auth_retried
                    && latest.usable(now_unix_secs() as i64)
                    && latest.generation() != record.generation()
                {
                    request_auth_retried = true;
                    record = latest;
                    continue;
                }
            }

            if contract.is_provider_retry(resp.status) && provider_retries < 2 {
                provider_retries += 1;
                let delay_secs = resp
                    .retry_after_secs
                    .max(contract.retry_after_seconds.max(1));
                if delay_secs > 120 {
                    return Ok(build_response_value(resp, contract));
                }
                tokio::time::sleep(Duration::from_secs(delay_secs as u64)).await;
                continue;
            }

            if contract.gateway_action(resp.status).is_some() {
                if session_retries >= 1 {
                    return Ok(build_response_value(resp, contract));
                }
                let lock = self.scope_lock(&cfg)?;
                let guard = lock.lock().await;
                let latest = self.read_record(&cfg).await?;
                if latest.revision != record.revision {
                    bail!("SESSION_CHANGED");
                }
                // A concurrent refresh may already have replaced the rejected credentials.
                if latest.generation() == record.generation() {
                    let mut state = self.state.lock().unwrap_or_else(|p| p.into_inner());
                    state.blocked_generations.insert(record.generation());
                }
                drop(guard);
                if let Some(pending) = self.start_verification(ext_id, &cfg).await? {
                    return Ok(verification_required_value(&pending.auth_url));
                }
                let latest = self.read_record(&cfg).await?;
                if latest.usable(now_unix_secs() as i64)
                    && latest.generation() != record.generation()
                {
                    session_retries += 1;
                    record = latest;
                    continue;
                }
                return Ok(build_response_value(resp, contract));
            }

            return Ok(build_response_value(resp, contract));
        }
    }

    async fn bootstrap(
        &self,
        ext_id: &str,
        cfg: &SignedSessionConfig,
        expected_revision: u64,
    ) -> Result<Option<PendingSessionVerification>> {
        let gateway_lock = {
            let mut state = self.state.lock().unwrap_or_else(|p| p.into_inner());
            state
                .scope_locks
                .entry(self.auth_backoff_path(cfg))
                .or_default()
                .clone()
        };
        let _gateway = gateway_lock.lock().await;
        let mut record = self.read_record(cfg).await?;
        if record.revision != expected_revision {
            bail!("SESSION_CHANGED");
        }
        self.check_auth_backoff_async(cfg).await?;
        let mut url = resolve_endpoint(cfg, &cfg.endpoints.bootstrap)?;
        {
            let mut qp = url.query_pairs_mut();
            qp.append_pair("app_version", &cfg.app_version);
            qp.append_pair("install_id", &record.install_id);
        }

        let resp = self
            .http
            .get(url)
            .header("Accept", "application/json")
            .header("User-Agent", format!("Sonata/{}", cfg.app_version))
            .timeout(Duration::from_secs(20))
            .send()
            .await
            .context("signed-session bootstrap request failed")?;

        let status = resp.status().as_u16();
        let retry_after = parse_retry_after_header(resp.headers());
        let bytes =
            read_response_bytes_limited(resp, MAX_GATEWAY_RESPONSE_BYTES, "ext-bootstrap").await?;
        if !(200..300).contains(&status) {
            let contract = GatewayErrorContract::parse(&bytes);
            self.record_auth_backoff_async(
                cfg,
                retry_after.max(contract.retry_after_seconds).max(60) as u64,
            )
            .await?;
            bail!("signed-session bootstrap returned HTTP {status}");
        }
        let body: Value =
            serde_json::from_slice(&bytes).context("decode signed-session bootstrap response")?;

        // Direct session granted without interactive challenge.
        let sid = json_str_ci(&body, "session_id").unwrap_or_default();
        let ssec = json_str_ci(&body, "session_secret").unwrap_or_default();
        let exp = json_str_ci(&body, "expires_at").unwrap_or_default();
        if !sid.is_empty() && !ssec.is_empty() && !exp.is_empty() {
            record.session_id = sid;
            record.session_secret = ssec;
            record.expires_at = exp;
            record.refresh_after = json_str_ci(&body, "refresh_after").unwrap_or_default();
            record.refresh_retry_at = 0;
            if !record.usable(now_unix_secs() as i64) {
                bail!("session bootstrap returned an invalid expiry");
            }
            self.persist_record(cfg, &record).await?;
            self.record_auth_backoff_async(cfg, 0).await?;
            self.remove_pending(ext_id).await?;
            let mut guard = self.state.lock().unwrap_or_else(|p| p.into_inner());
            guard.blocked_generations.remove(&record.generation());
            guard.pending_by_ext.remove(ext_id);
            return Ok(None);
        }

        // Otherwise build interactive challenge URL.
        let mut state = random_hex(16)?;
        let mut auth_url = json_str_ci(&body, "auth_url")
            .or_else(|| json_str_ci(&body, "challenge_url"))
            .unwrap_or_default();

        if !auth_url.is_empty() {
            if let Ok(mut parsed) = Url::parse(&auth_url) {
                let server_state = parsed
                    .query_pairs()
                    .find(|(k, _)| k == "state")
                    .map(|(_, v)| v.trim().to_string())
                    .filter(|s| !s.is_empty());
                if let Some(s) = server_state {
                    state = s;
                } else {
                    parsed.query_pairs_mut().append_pair("state", &state);
                    auth_url = parsed.to_string();
                }
            }
        }

        let callback_url = append_query_params(
            &cfg.callback_url,
            &[("cb_version", "v2grant"), ("state", &state)],
        )?;
        if auth_url.is_empty() {
            if let Some(challenge_id) = json_str_ci(&body, "challenge_id").filter(|s| !s.is_empty())
            {
                let mut challenge_url = resolve_endpoint(cfg, &cfg.endpoints.challenge)?;
                {
                    let mut qp = challenge_url.query_pairs_mut();
                    qp.append_pair("id", &challenge_id);
                    qp.append_pair("cb", &callback_url);
                }
                auth_url = challenge_url.to_string();
            }
        }

        if auth_url.is_empty() {
            bail!("signed-session bootstrap did not return a session or verification challenge");
        }
        // A bootstrap-provided URL must return to this host, including the current state.
        let mut challenge = Url::parse(&auth_url).context("invalid verification challenge URL")?;
        if challenge.scheme() != "https" && challenge.scheme() != "http" {
            bail!("invalid verification challenge scheme");
        }
        let pairs: Vec<(String, String)> = challenge
            .query_pairs()
            .filter(|(key, _)| key != "cb")
            .map(|(k, v)| (k.into_owned(), v.into_owned()))
            .collect();
        challenge
            .query_pairs_mut()
            .clear()
            .extend_pairs(pairs)
            .append_pair("cb", &callback_url);
        auth_url = challenge.to_string();
        if self.read_record(cfg).await?.revision != record.revision {
            bail!("SESSION_CHANGED");
        }

        self.record_auth_backoff_async(cfg, 0).await?;
        let pending = PendingSessionVerification {
            extension_id: ext_id.to_string(),
            auth_url,
            callback_url,
            state,
            created_at_secs: now_unix_secs(),
            revision: record.revision,
            scope: self
                .record_path(cfg)?
                .file_name()
                .unwrap_or_default()
                .to_string_lossy()
                .into_owned(),
        };
        let path = self.pending_path(ext_id);
        let bytes = serde_json::to_vec(&pending)?;
        let disk = self.disk_lock.clone();
        let record_path = self.record_path(cfg)?;
        let revision = record.revision;
        let cfg_for_write = cfg.clone();
        let state = self.state.clone();
        let pending_to_store = pending.clone();
        let ext_id_owned = ext_id.to_string();
        tokio::task::spawn_blocking(move || -> Result<()> {
            let mut state = state.lock().unwrap_or_else(|p| p.into_inner());
            let _guard = disk.lock().unwrap_or_else(|p| p.into_inner());
            if Self::load_record_at(&cfg_for_write, &record_path)?.revision != revision {
                bail!("SESSION_CHANGED");
            }
            write_atomic_private(&path, &bytes)?;
            state.pending_by_ext.insert(ext_id_owned, pending_to_store);
            Ok(())
        })
        .await??;
        Ok(Some(pending))
    }

    async fn try_refresh(
        &self,
        cfg: &SignedSessionConfig,
        record: &SessionRecord,
        timeout: Duration,
    ) -> Result<()> {
        let mut throttled = self.read_record(cfg).await?;
        if throttled.generation() != record.generation() {
            return Ok(());
        }
        throttled.refresh_retry_at = now_unix_secs().saturating_add(60);
        self.persist_record(cfg, &throttled).await?;
        let body = json!({ "install_id": record.install_id }).to_string();
        let resp = self
            .send_signed_request(
                cfg,
                record,
                "POST",
                &cfg.endpoints.refresh,
                &body,
                &BTreeMap::new(),
                timeout,
            )
            .await?;
        if !(200..300).contains(&resp.status) {
            let retry = resp
                .retry_after_secs
                .max(GatewayErrorContract::parse(&resp.body_bytes).retry_after_seconds)
                .max(300);
            throttled.refresh_retry_at = now_unix_secs().saturating_add(retry as u64);
            self.persist_record(cfg, &throttled).await?;
            bail!("session refresh failed: HTTP {}", resp.status);
        }
        let val: Value = serde_json::from_slice(&resp.body_bytes)?;
        let mut latest = self.read_record(cfg).await?;
        if latest.generation() != record.generation() {
            return Ok(());
        }
        let expiry = json_str_ci(&val, "expires_at")
            .filter(|s| parse_rfc3339_unix_secs(s).is_some_and(|exp| exp > now_unix_secs() as i64))
            .ok_or_else(|| anyhow::anyhow!("session refresh returned an invalid expiry"))?;
        let mut changed = false;
        if let Some(sid) = json_str_ci(&val, "session_id").filter(|s| !s.is_empty()) {
            latest.session_id = sid;
            changed = true;
        }
        if let Some(ssec) = json_str_ci(&val, "session_secret").filter(|s| !s.is_empty()) {
            latest.session_secret = ssec;
            changed = true;
        }
        if let Some(exp) = json_str_ci(&val, "expires_at").filter(|s| !s.is_empty()) {
            latest.expires_at = exp;
            changed = true;
        }
        if changed {
            latest.expires_at = expiry;
            latest.refresh_after = json_str_ci(&val, "refresh_after").unwrap_or_default();
            let now = now_unix_secs();
            let next = parse_rfc3339_unix_secs(&latest.refresh_after)
                .filter(|due| *due > now as i64)
                .unwrap_or(now.saturating_add(300) as i64);
            latest.refresh_retry_at =
                next.min(parse_rfc3339_unix_secs(&latest.expires_at).unwrap_or(next)) as u64;
            self.persist_record(cfg, &latest).await?;
            let mut guard = self.state.lock().unwrap_or_else(|p| p.into_inner());
            guard.blocked_generations.remove(&record.generation());
            guard.blocked_generations.remove(&latest.generation());
        }
        Ok(())
    }

    #[allow(clippy::too_many_arguments)] // One signed wire operation; body bytes must remain identical.
    async fn send_signed_request(
        &self,
        cfg: &SignedSessionConfig,
        record: &SessionRecord,
        method: &str,
        path: &str,
        body: &str,
        extra_headers: &BTreeMap<String, String>,
        timeout: Duration,
    ) -> Result<RawGatewayResponse> {
        let url = resolve_endpoint(cfg, path)?;
        let nonce = random_hex(12)?;
        let now_ms = now_unix_millis();
        let signed_hdrs = build_signed_headers(
            cfg,
            &record.session_id,
            &record.session_secret,
            method,
            &url,
            body.as_bytes(),
            now_ms,
            &nonce,
        )?;

        let mut headers: BTreeMap<String, String> = BTreeMap::new();
        headers.insert("accept".to_string(), "application/json".to_string());
        if !body.is_empty() {
            headers.insert("content-type".to_string(), "application/json".to_string());
        }
        for (k, v) in extra_headers {
            headers.insert(k.to_ascii_lowercase(), v.clone());
        }
        // Signed fields take precedence over extension-supplied values.
        for (k, v) in signed_hdrs {
            headers.insert(k.to_ascii_lowercase(), v);
        }

        let req_method =
            reqwest::Method::from_bytes(method.as_bytes()).unwrap_or(reqwest::Method::GET);
        let mut req = self
            .http
            .request(req_method, url.clone())
            .header("User-Agent", format!("Sonata/{}", cfg.app_version))
            .timeout(timeout);
        for (k, v) in &headers {
            req = req.header(k.as_str(), v.as_str());
        }
        if !body.is_empty() {
            req = req.body(body.to_string());
        }

        let resp = req.send().await.context("signed-session request failed")?;
        let status = resp.status().as_u16();
        let final_url = resp.url().to_string();
        let retry_after_secs = parse_retry_after_header(resp.headers());
        let mut resp_headers = serde_json::Map::new();
        for (k, v) in resp.headers() {
            if let Ok(s) = v.to_str() {
                resp_headers.insert(k.as_str().to_string(), Value::String(s.to_string()));
            }
        }
        let body_bytes =
            read_response_bytes_limited(resp, MAX_GATEWAY_RESPONSE_BYTES, "ext-signed-fetch")
                .await?;

        Ok(RawGatewayResponse {
            status,
            url: final_url,
            headers: resp_headers,
            body_bytes,
            retry_after_secs,
        })
    }

    fn auth_backoff_path(&self, cfg: &SignedSessionConfig) -> PathBuf {
        let key = format!(
            "{}\n{}",
            normalize_namespace(&cfg.namespace),
            cfg.base_url.trim()
        );
        let hash = hex_lower(&Sha256::digest(key.as_bytes()));
        self.paths
            .extensions_dir()
            .join("signed_sessions")
            .join(format!(".backoff-{}.json", &hash[..16]))
    }

    #[cfg(test)]
    fn check_auth_backoff(&self, cfg: &SignedSessionConfig) -> Result<()> {
        check_auth_backoff_at(&self.auth_backoff_path(cfg))
    }

    #[cfg(test)]
    fn record_auth_backoff(&self, cfg: &SignedSessionConfig, seconds: u64) -> Result<()> {
        write_auth_backoff_at(&self.auth_backoff_path(cfg), seconds)
    }

    fn record_path(&self, cfg: &SignedSessionConfig) -> Result<PathBuf> {
        let ns = normalize_namespace(&cfg.namespace);
        if ns.is_empty() {
            bail!("signed session namespace is empty");
        }
        let scope = format!(
            "{}\n{}\n{}\n{}",
            ns,
            cfg.base_url.trim().to_ascii_lowercase(),
            cfg.app_version.trim().to_ascii_lowercase(),
            cfg.platform.trim().to_ascii_lowercase()
        );
        let hash = hex_lower(&Sha256::digest(scope.as_bytes()));
        Ok(self
            .paths
            .extensions_dir()
            .join("signed_sessions")
            .join(format!("{ns}-{}.json", &hash[..16])))
    }

    fn load_record(&self, cfg: &SignedSessionConfig) -> Result<SessionRecord> {
        let _guard = self.disk_lock.lock().unwrap_or_else(|p| p.into_inner());
        Self::load_record_at(cfg, &self.record_path(cfg)?)
    }

    fn load_record_at(cfg: &SignedSessionConfig, path: &std::path::Path) -> Result<SessionRecord> {
        let mut record: SessionRecord = match fs::read_to_string(path) {
            Ok(raw) => serde_json::from_str(&raw).context("decode signed session record")?,
            Err(err) if err.kind() == std::io::ErrorKind::NotFound => SessionRecord::default(),
            Err(err) => return Err(err.into()),
        };
        let mut dirty = false;
        if record.install_id.trim().is_empty() {
            record.install_id = random_hex(16)?;
            dirty = true;
        }
        if record.normalize_scope(cfg) {
            dirty = true;
        }
        if dirty {
            Self::save_record_at(path, &record)?;
        }
        Ok(record)
    }

    #[cfg(test)]
    fn save_record(&self, cfg: &SignedSessionConfig, record: &SessionRecord) -> Result<()> {
        let _guard = self.disk_lock.lock().unwrap_or_else(|p| p.into_inner());
        Self::save_record_at(&self.record_path(cfg)?, record)
    }

    fn save_record_at(path: &std::path::Path, record: &SessionRecord) -> Result<()> {
        let bytes = serde_json::to_vec_pretty(record).context("serialize signed session record")?;
        write_atomic_private(path, &bytes)
    }

    async fn read_record(&self, cfg: &SignedSessionConfig) -> Result<SessionRecord> {
        let path = self.record_path(cfg)?;
        let cfg = cfg.clone();
        let disk = self.disk_lock.clone();
        tokio::task::spawn_blocking(move || {
            let _guard = disk.lock().unwrap_or_else(|p| p.into_inner());
            Self::load_record_at(&cfg, &path)
        })
        .await?
    }

    async fn persist_record(
        &self,
        cfg: &SignedSessionConfig,
        record: &SessionRecord,
    ) -> Result<()> {
        let path = self.record_path(cfg)?;
        let record = record.clone();
        let cfg = cfg.clone();
        let disk = self.disk_lock.clone();
        tokio::task::spawn_blocking(move || {
            let _guard = disk.lock().unwrap_or_else(|p| p.into_inner());
            let current = Self::load_record_at(&cfg, &path)?;
            if current.revision != record.revision {
                bail!("SESSION_CHANGED");
            }
            Self::save_record_at(&path, &record)
        })
        .await?
    }

    async fn check_auth_backoff_async(&self, cfg: &SignedSessionConfig) -> Result<()> {
        let path = self.auth_backoff_path(cfg);
        tokio::task::spawn_blocking(move || check_auth_backoff_at(&path)).await?
    }

    async fn record_auth_backoff_async(
        &self,
        cfg: &SignedSessionConfig,
        seconds: u64,
    ) -> Result<()> {
        let path = self.auth_backoff_path(cfg);
        tokio::task::spawn_blocking(move || write_auth_backoff_at(&path, seconds)).await?
    }
}

#[derive(Default, Serialize, Deserialize)]
struct AuthBackoff {
    failures: u32,
    not_before: u64,
}

fn read_auth_backoff(path: &std::path::Path) -> AuthBackoff {
    fs::read(path)
        .ok()
        .and_then(|bytes| serde_json::from_slice(&bytes).ok())
        .unwrap_or_default()
}

fn check_auth_backoff_at(path: &std::path::Path) -> Result<()> {
    if now_unix_secs() < read_auth_backoff(path).not_before {
        bail!("SESSION_AUTH_PAUSED");
    }
    // A cancelled bootstrap/exchange must not immediately restart on another track.
    write_auth_backoff_at(path, 30)
}

fn write_auth_backoff_at(path: &std::path::Path, seconds: u64) -> Result<()> {
    let mut pause = read_auth_backoff(path);
    if seconds == 0 {
        pause = AuthBackoff::default();
    } else {
        let delay = if seconds >= 60 {
            pause.failures = pause.failures.saturating_add(1);
            seconds.max(
                60u64
                    .saturating_mul(1u64 << pause.failures.saturating_sub(1).min(5))
                    .min(1800),
            )
        } else {
            seconds
        };
        pause.not_before = pause.not_before.max(now_unix_secs().saturating_add(delay));
    }
    write_atomic_private(path, &serde_json::to_vec(&pause)?)
}

struct RawGatewayResponse {
    status: u16,
    url: String,
    headers: serde_json::Map<String, Value>,
    body_bytes: Vec<u8>,
    retry_after_secs: i64,
}

#[derive(Default)]
struct GatewayErrorContract {
    error: String,
    code: String,
    origin: String,
    action: String,
    retryable: bool,
    retry_mode: String,
    retry_after_seconds: i64,
}

impl GatewayErrorContract {
    fn parse(bytes: &[u8]) -> Self {
        let Ok(val) = serde_json::from_slice::<Value>(bytes) else {
            return Self::default();
        };
        Self {
            error: json_str_ci(&val, "error").unwrap_or_default(),
            code: json_str_ci(&val, "code")
                .unwrap_or_default()
                .to_ascii_uppercase(),
            origin: json_str_ci(&val, "origin")
                .unwrap_or_default()
                .to_ascii_lowercase(),
            action: json_str_ci(&val, "action")
                .unwrap_or_default()
                .to_ascii_lowercase(),
            retryable: val
                .get("retryable")
                .and_then(Value::as_bool)
                .unwrap_or(false),
            retry_mode: json_str_ci(&val, "retry_mode")
                .unwrap_or_default()
                .to_ascii_lowercase(),
            retry_after_seconds: val
                .get("retry_after_seconds")
                .and_then(Value::as_i64)
                .unwrap_or(0)
                .max(0),
        }
    }

    fn gateway_action(&self, status: u16) -> Option<&'static str> {
        match (
            status,
            self.origin.as_str(),
            self.code.as_str(),
            self.action.as_str(),
        ) {
            (401, "gateway", "SESSION_INVALID", "bootstrap_session") => Some("bootstrap_session"),
            (428, "gateway", "VERIFY_REQUIRED", "verify") => Some("verify"),
            _ => None,
        }
    }

    fn is_provider_retry(&self, status: u16) -> bool {
        status == 503
            && self.origin == "provider"
            && self.code == "PROVIDER_UNAVAILABLE"
            && self.retryable
            && self.retry_mode == "same_operation"
    }
}

fn verification_required_value(auth_url: &str) -> Value {
    json!({
        "ok": false,
        "needsVerification": true,
        "error": "VERIFY_REQUIRED",
        "open_auth_url": auth_url,
        "auth_url": auth_url
    })
}

fn build_response_value(resp: RawGatewayResponse, contract: GatewayErrorContract) -> Value {
    let body_text = String::from_utf8_lossy(&resp.body_bytes).into_owned();
    let retry = if resp.retry_after_secs > 0 {
        resp.retry_after_secs
    } else {
        contract.retry_after_seconds
    };
    let mut out = json!({
        "statusCode": resp.status,
        "status": resp.status,
        "ok": (200..300).contains(&resp.status),
        "url": resp.url,
        "body": body_text,
        "headers": resp.headers,
        "retryAfterSeconds": retry,
        "retry_after_seconds": retry
    });
    if !contract.code.is_empty() || !contract.origin.is_empty() || !contract.action.is_empty() {
        out["error"] = json!(contract.error);
        out["code"] = json!(contract.code);
        out["error_code"] = json!(contract.code);
        out["origin"] = json!(contract.origin);
        out["error_origin"] = json!(contract.origin);
        out["action"] = json!(contract.action);
        out["error_action"] = json!(contract.action);
        out["retryable"] = json!(contract.retryable);
        out["retryMode"] = json!(contract.retry_mode);
        out["retry_mode"] = json!(contract.retry_mode);
    }
    out
}

pub fn apply_defaults(mut cfg: SignedSessionConfig) -> SignedSessionConfig {
    if cfg.app_version.trim().is_empty() {
        cfg.app_version = "ext-1.0".to_string();
    }
    if cfg.platform.trim().is_empty() {
        cfg.platform = "extension".to_string();
    }
    if cfg!(target_os = "android") || cfg.callback_url.trim().is_empty() {
        cfg.callback_url = DEFAULT_CALLBACK_URL.to_string();
    }
    if cfg.scheme_label.trim().is_empty() {
        cfg.scheme_label = "HMAC-V1".to_string();
    }
    if cfg.header_prefix.trim().is_empty() {
        cfg.header_prefix = "X-Sig-".to_string();
    }
    if cfg.time_window_seconds == 0 {
        cfg.time_window_seconds = 300;
    }
    if cfg.endpoints.bootstrap.trim().is_empty() {
        cfg.endpoints.bootstrap = "/bootstrap".to_string();
    }
    if cfg.endpoints.challenge.trim().is_empty() {
        cfg.endpoints.challenge = "/challenge".to_string();
    }
    if cfg.endpoints.exchange.trim().is_empty() {
        cfg.endpoints.exchange = "/session/exchange".to_string();
    }
    cfg
}

fn normalize_namespace(raw: &str) -> String {
    raw.trim()
        .to_ascii_lowercase()
        .chars()
        .filter(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || matches!(c, '.' | '-' | '_'))
        .collect::<String>()
        .trim_matches(['.', '-', '_'])
        .to_string()
}

fn resolve_endpoint(cfg: &SignedSessionConfig, endpoint: &str) -> Result<Url> {
    let base_raw = format!("{}/", cfg.base_url.trim().trim_end_matches('/'));
    let base = Url::parse(&base_raw).context("invalid signed session baseUrl")?;
    if !matches!(base.scheme(), "https" | "http") || base.host_str().is_none() {
        bail!("invalid signed session baseUrl");
    }
    let ep = endpoint.trim();
    if ep.is_empty() {
        bail!("signed session endpoint is empty");
    }
    if ep.starts_with("https://") || ep.starts_with("http://") {
        return Url::parse(ep).context("invalid signed session endpoint URL");
    }
    base.join(ep.trim_start_matches('/'))
        .context("resolve signed session endpoint")
}

fn append_query_params(raw: &str, pairs: &[(&str, &str)]) -> Result<String> {
    let mut url = Url::parse(raw).context("invalid callback URL")?;
    {
        let mut qp = url.query_pairs_mut();
        for (k, v) in pairs {
            qp.append_pair(k, v);
        }
    }
    Ok(url.to_string())
}

/// Extracts `(grant, optional_state)` from a raw grant token (`gr_...`), a callback URI
/// (`sonata://session-grant?state=...&grant=gr_...`), or pasted challenge page text.
pub fn parse_grant_from_input(input: &str) -> Option<(String, Option<String>)> {
    let trimmed = input.trim();
    if trimmed.is_empty() {
        return None;
    }

    if let Ok(url) = Url::parse(trimmed) {
        let mut grant = None;
        let mut state = None;
        let mut nested_cb = None;
        for (k, v) in url.query_pairs() {
            let val = v.trim();
            if val.is_empty() {
                continue;
            }
            match k.as_ref() {
                "grant" => grant = Some(val.to_string()),
                "code" if grant.is_none() => grant = Some(val.to_string()),
                "state" => state = Some(val.to_string()),
                "cb" => nested_cb = Some(val.to_string()),
                _ => {}
            }
        }
        if let Some(g) = grant {
            return Some((g, state));
        }
        if let Some(cb) = nested_cb {
            if let Some(res) = parse_grant_from_input(&cb) {
                return Some(res);
            }
        }
    }

    // Fallback regex-free extraction for pasted "grant=gr_..." or "state=..." snippets.
    let extract_kv = |key: &str| -> Option<String> {
        let needle = format!("{key}=");
        let idx = trimmed.find(&needle)?;
        let rest = &trimmed[idx + needle.len()..];
        let end = rest
            .find(['&', '#', '"', '\'', ' ', '\n', '\r', '\t'])
            .unwrap_or(rest.len());
        let raw_val = rest[..end].trim();
        if raw_val.is_empty() {
            None
        } else {
            Some(
                urlencoding::decode(raw_val)
                    .map(|c| c.into_owned())
                    .unwrap_or_else(|_| raw_val.to_string()),
            )
        }
    };

    if let Some(g) = extract_kv("grant").or_else(|| extract_kv("code")) {
        return Some((g, extract_kv("state")));
    }

    // Plain token (no whitespace or scheme).
    if !trimmed.contains(char::is_whitespace) && !trimmed.contains("://") && trimmed.len() >= 8 {
        return Some((trimmed.to_string(), None));
    }

    None
}

/// Computes rolling HMAC-SHA256 headers for a signed gateway request.
#[allow(clippy::too_many_arguments)] // Explicit signing inputs support deterministic protocol vectors.
pub fn build_signed_headers(
    cfg: &SignedSessionConfig,
    session_id: &str,
    session_secret: &str,
    method: &str,
    url: &Url,
    body: &[u8],
    now_ms: u64,
    nonce: &str,
) -> Result<BTreeMap<String, String>> {
    if cfg.time_window_seconds == 0 {
        bail!("invalid signed session time window");
    }
    let timestamp = format_utc_millis_iso(now_ms);
    let body_hash = hex_lower(&Sha256::digest(body));
    let window = (now_ms / 1000) / cfg.time_window_seconds;
    let rolling_key = hmac_sha256_b64url(
        session_secret.as_bytes(),
        format!("{window}:{session_id}").as_bytes(),
    );
    let signing_string = [
        cfg.scheme_label.as_str(),
        method,
        url.path(),
        "",
        body_hash.as_str(),
        timestamp.as_str(),
        nonce,
        session_id,
        cfg.app_version.as_str(),
        cfg.platform.as_str(),
    ]
    .join("\n");
    let signature = hmac_sha256_b64url(rolling_key.as_bytes(), signing_string.as_bytes());

    let prefix = &cfg.header_prefix;
    let mut map = BTreeMap::new();
    map.insert(format!("{prefix}Session"), session_id.to_string());
    map.insert(format!("{prefix}Timestamp"), timestamp);
    map.insert(format!("{prefix}Nonce"), nonce.to_string());
    map.insert(format!("{prefix}Body-SHA256"), body_hash);
    map.insert(format!("{prefix}Signature"), signature);
    map.insert(format!("{prefix}App-Version"), cfg.app_version.clone());
    map.insert(format!("{prefix}Platform"), cfg.platform.clone());
    Ok(map)
}

fn hmac_sha256_b64url(key: &[u8], msg: &[u8]) -> String {
    type HmacSha256 = Hmac<Sha256>;
    let mut mac = HmacSha256::new_from_slice(key).expect("HMAC accepts any key length");
    mac.update(msg);
    URL_SAFE_NO_PAD.encode(mac.finalize().into_bytes())
}

fn hex_lower(bytes: &[u8]) -> String {
    let mut out = String::with_capacity(bytes.len() * 2);
    for b in bytes {
        use std::fmt::Write as _;
        let _ = write!(&mut out, "{b:02x}");
    }
    out
}

fn random_hex(num_bytes: usize) -> Result<String> {
    let mut buf = vec![0u8; num_bytes];
    getrandom::fill(&mut buf).map_err(|e| anyhow::anyhow!("random bytes failed: {e}"))?;
    Ok(hex_lower(&buf))
}

fn json_str_ci(val: &Value, target_key: &str) -> Option<String> {
    let obj = val.as_object()?;
    for (k, v) in obj {
        if k.eq_ignore_ascii_case(target_key) {
            if let Some(s) = v.as_str() {
                return Some(s.trim().to_string());
            }
        }
    }
    None
}

fn parse_retry_after_header(headers: &reqwest::header::HeaderMap) -> i64 {
    headers
        .get("retry-after")
        .and_then(|v| v.to_str().ok())
        .and_then(|s| s.trim().parse::<i64>().ok())
        .unwrap_or(0)
        .max(0)
}

fn now_unix_secs() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

fn now_unix_millis() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

/// Formats a Unix millisecond timestamp as `YYYY-MM-DDTHH:MM:SS.mmmZ` (Howard Hinnant civil calendar).
pub fn format_utc_millis_iso(unix_ms: u64) -> String {
    let secs = (unix_ms / 1000) as i64;
    let ms = unix_ms % 1000;
    let days = secs.div_euclid(86_400);
    let sod = secs.rem_euclid(86_400);
    let hour = sod / 3600;
    let minute = (sod % 3600) / 60;
    let second = sod % 60;

    let z = days + 719_468;
    let era = if z >= 0 { z } else { z - 146_096 } / 146_097;
    let doe = (z - era * 146_097) as u64;
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let y = yoe as i64 + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    let year = y + i64::from(m <= 2);

    format!("{year:04}-{m:02}-{d:02}T{hour:02}:{minute:02}:{second:02}.{ms:03}Z")
}

/// Parses an RFC3339 UTC/offset timestamp (e.g. `2026-12-31T23:59:59Z`) to Unix seconds.
pub fn parse_rfc3339_unix_secs(raw: &str) -> Option<i64> {
    let s = raw.trim();
    let (date, rest) = s.split_once('T')?;
    let mut dp = date.split('-');
    let year: i64 = dp.next()?.parse().ok()?;
    let month: i64 = dp.next()?.parse().ok()?;
    let day: i64 = dp.next()?.parse().ok()?;
    if !(1..=12).contains(&month) || !(1..=31).contains(&day) {
        return None;
    }

    let tz_idx = rest.find(['Z', 'z', '+', '-'])?;
    let (clock, tz) = rest.split_at(tz_idx);
    let mut cp = clock.split(':');
    let hour: i64 = cp.next()?.parse().ok()?;
    let min: i64 = cp.next()?.parse().ok()?;
    let sec_part = cp.next()?;
    let sec_str = sec_part.split(['.', ',']).next()?;
    let sec: i64 = sec_str.parse().ok()?;
    if !(0..=23).contains(&hour) || !(0..=59).contains(&min) || !(0..=60).contains(&sec) {
        return None;
    }

    let tz_offset_secs = if tz.eq_ignore_ascii_case("Z") {
        0i64
    } else {
        let sign = if tz.starts_with('-') { -1i64 } else { 1i64 };
        let (th, tm) = tz[1..].split_once(':')?;
        let h: i64 = th.parse().ok()?;
        let m: i64 = tm.parse().ok()?;
        sign * (h * 3600 + m * 60)
    };

    // Days from civil date (Howard Hinnant inverse)
    let y = year - i64::from(month <= 2);
    let era = if y >= 0 { y } else { y - 399 } / 400;
    let yoe = (y - era * 400) as u64;
    let m_adj = if month > 2 {
        (month - 3) as u64
    } else {
        (month + 9) as u64
    };
    let doy = (153 * m_adj + 2) / 5 + (day as u64) - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    let days = era * 146_097 + doe as i64 - 719_468;

    Some(days * 86_400 + hour * 3600 + min * 60 + sec - tz_offset_secs)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::extensions::manifest::SignedSessionEndpoints;

    fn test_config(base: &str) -> SignedSessionConfig {
        apply_defaults(SignedSessionConfig {
            namespace: "refresh-test".into(),
            base_url: base.into(),
            app_version: "test@1".into(),
            platform: "extension".into(),
            callback_url: String::new(),
            scheme_label: "TEST-HMAC-V1".into(),
            header_prefix: "X-Test-".into(),
            time_window_seconds: 300,
            endpoints: SignedSessionEndpoints {
                refresh: "/session/refresh".into(),
                ..Default::default()
            },
        })
    }

    fn seeded_manager(cfg: &SignedSessionConfig) -> (SignedSessionManager, PathBuf) {
        let base = std::env::temp_dir().join(format!("sonata-refresh-{}", random_hex(8).unwrap()));
        let paths = CorePaths::for_app_roots(base.join("cfg"), base.join("cache"));
        let mgr = SignedSessionManager::new(paths, crate::providers::build_http_client());
        let mut record = mgr.load_record(cfg).unwrap();
        record.session_id = "original-session".into();
        record.session_secret = "test-secret".into();
        record.expires_at = format_utc_millis_iso((now_unix_secs() + 1800) * 1000);
        mgr.save_record(cfg, &record).unwrap();
        (mgr, base)
    }

    #[test]
    fn expiry_refresh_schedule_and_gateway_backoff_survive_restart() {
        let cfg = test_config("https://gateway.example/v2");
        let (mgr, base) = seeded_manager(&cfg);
        let mut record = mgr.load_record(&cfg).unwrap();
        let now = now_unix_secs() as i64;
        assert!(record.refresh_due(&cfg, now));
        record.refresh_after = format_utc_millis_iso((now as u64 + 600) * 1000);
        assert!(!record.refresh_due(&cfg, now));
        record.expires_at = "malformed".into();
        assert!(!record.usable(now));
        mgr.record_auth_backoff(&cfg, 17 * 3600).unwrap();
        let mut other = cfg.clone();
        other.app_version = "another-extension@2".into();
        assert!(mgr.check_auth_backoff(&other).is_err());
        let restarted = SignedSessionManager::new(mgr.paths.clone(), mgr.http.clone());
        assert!(restarted.check_auth_backoff(&cfg).is_err());
        fs::remove_dir_all(base).unwrap();
    }

    #[tokio::test]
    async fn concurrent_refreshes_rotate_once_and_failed_refresh_is_throttled() {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let cfg = test_config(&format!("http://{}/v2", listener.local_addr().unwrap()));
        let (mgr, base) = seeded_manager(&cfg);
        let new_expiry = format_utc_millis_iso((now_unix_secs() + 14400) * 1000);
        let server = tokio::spawn(async move {
            let (mut socket, _) = listener.accept().await.unwrap();
            let mut buf = vec![0; 8192];
            let n = socket.read(&mut buf).await.unwrap();
            let req = String::from_utf8_lossy(&buf[..n]);
            assert!(req.starts_with("POST /v2/session/refresh"));
            let body = json!({"session_id":"rotated-session", "session_secret":"rotated-secret", "expires_at":new_expiry}).to_string();
            let reply = format!(
                "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                body.len(),
                body
            );
            socket.write_all(reply.as_bytes()).await.unwrap();
            // Any second refresh is a regression. The listener stays alive to catch it.
            assert!(
                tokio::time::timeout(Duration::from_millis(100), listener.accept())
                    .await
                    .is_err()
            );
        });
        let (a, b) = tokio::join!(
            mgr.start_verification("ext", &cfg),
            mgr.start_verification("ext", &cfg)
        );
        assert!(a.unwrap().is_none());
        assert!(b.unwrap().is_none());
        assert_eq!(mgr.load_record(&cfg).unwrap().session_id, "rotated-session");
        server.await.unwrap();
        // The now-closed port simulates loss of connectivity during an overdue refresh.
        let mut record = mgr.load_record(&cfg).unwrap();
        record.refresh_after = format_utc_millis_iso((now_unix_secs() - 1) * 1000);
        record.refresh_retry_at = 0;
        mgr.save_record(&cfg, &record).unwrap();
        assert!(mgr.start_verification("ext", &cfg).await.unwrap().is_none());
        assert!(mgr.is_authenticated(&cfg));
        assert!(!mgr
            .load_record(&cfg)
            .unwrap()
            .refresh_due(&cfg, now_unix_secs() as i64));
        fs::remove_dir_all(base).unwrap();
    }

    #[tokio::test]
    async fn clearing_during_refresh_never_restores_credentials() {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let cfg = test_config(&format!("http://{}/v2", listener.local_addr().unwrap()));
        let (mgr, base) = seeded_manager(&cfg);
        let mgr = Arc::new(mgr);
        let (started_tx, started_rx) = tokio::sync::oneshot::channel();
        let (finish_tx, finish_rx) = tokio::sync::oneshot::channel();
        let server = tokio::spawn(async move {
            let (mut socket, _) = listener.accept().await.unwrap();
            let mut buf = [0; 8192];
            let received = socket.read(&mut buf).await.unwrap();
            assert!(received > 0);
            started_tx.send(()).unwrap();
            finish_rx.await.unwrap();
            let body = r#"{"session_id":"stale-refresh","session_secret":"stale-secret","expires_at":"2099-01-01T00:00:00Z"}"#;
            let reply = format!(
                "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                body.len(),
                body
            );
            socket.write_all(reply.as_bytes()).await.unwrap();
        });
        let task_mgr = mgr.clone();
        let task_cfg = cfg.clone();
        let renewal =
            tokio::spawn(async move { task_mgr.start_verification("ext", &task_cfg).await });
        started_rx.await.unwrap();
        mgr.clear("ext", &cfg).unwrap();
        finish_tx.send(()).unwrap();
        assert!(renewal.await.unwrap().is_err());
        assert!(!mgr.is_authenticated(&cfg));
        assert!(mgr.load_record(&cfg).unwrap().session_secret.is_empty());
        server.await.unwrap();
        fs::remove_dir_all(base).unwrap();
    }

    #[tokio::test]
    async fn clearing_during_bootstrap_never_restores_a_challenge() {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let cfg = test_config(&format!("http://{}/v2", listener.local_addr().unwrap()));
        let (mgr, base) = seeded_manager(&cfg);
        mgr.clear("ext", &cfg).unwrap();
        let mgr = Arc::new(mgr);
        let (started_tx, started_rx) = tokio::sync::oneshot::channel();
        let (finish_tx, finish_rx) = tokio::sync::oneshot::channel();
        let server = tokio::spawn(async move {
            let (mut socket, _) = listener.accept().await.unwrap();
            let mut buf = [0; 8192];
            let received = socket.read(&mut buf).await.unwrap();
            assert!(received > 0);
            started_tx.send(()).unwrap();
            finish_rx.await.unwrap();
            let body = r#"{"challenge_id":"superseded-challenge"}"#;
            let reply = format!(
                "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                body.len(),
                body
            );
            socket.write_all(reply.as_bytes()).await.unwrap();
        });
        let task_mgr = mgr.clone();
        let task_cfg = cfg.clone();
        let bootstrap =
            tokio::spawn(async move { task_mgr.start_verification("ext", &task_cfg).await });
        started_rx.await.unwrap();
        mgr.clear("ext", &cfg).unwrap();
        finish_tx.send(()).unwrap();
        assert!(bootstrap.await.unwrap().is_err());
        assert!(mgr.pending_verification(Some("ext")).is_none());
        assert!(!mgr.pending_path("ext").exists());
        server.await.unwrap();
        fs::remove_dir_all(base).unwrap();
    }

    #[test]
    fn utc_iso_roundtrip_and_grant_parser() {
        let iso = format_utc_millis_iso(1_700_000_000_123);
        assert_eq!(iso, "2023-11-14T22:13:20.123Z");
        assert_eq!(parse_rfc3339_unix_secs(&iso), Some(1_700_000_000));
        assert_eq!(
            parse_rfc3339_unix_secs("2026-12-31T23:59:59+02:00"),
            Some(parse_rfc3339_unix_secs("2026-12-31T21:59:59Z").unwrap())
        );

        let (g, st) = parse_grant_from_input(
            "sonata://session-grant?cb_version=v2grant&state=abc123&grant=gr_test_token_1",
        )
        .unwrap();
        assert_eq!(g, "gr_test_token_1");
        assert_eq!(st.as_deref(), Some("abc123"));

        let (g2, st2) = parse_grant_from_input("Verification complete: grant=gr_pasted_2").unwrap();
        assert_eq!(g2, "gr_pasted_2");
        assert!(st2.is_none());

        let (g3, _) = parse_grant_from_input("gr_raw_token_3").unwrap();
        assert_eq!(g3, "gr_raw_token_3");
    }

    #[test]
    fn signed_headers_include_expected_prefix_and_signature() {
        let cfg = apply_defaults(SignedSessionConfig {
            namespace: "test-v2".to_string(),
            base_url: "https://gateway.example.com/v2".to_string(),
            app_version: "test-ext@1.0.0".to_string(),
            platform: "extension".to_string(),
            callback_url: String::new(),
            scheme_label: "TEST-HMAC-V1".to_string(),
            header_prefix: "X-Test-".to_string(),
            time_window_seconds: 300,
            endpoints: SignedSessionEndpoints::default(),
        });
        let url = Url::parse("https://gateway.example.com/v2/btp/catalog").unwrap();
        let hdrs = build_signed_headers(
            &cfg,
            "test-session-1",
            "test-secret-key-1",
            "POST",
            &url,
            br#"{"action":"search"}"#,
            1_700_000_000_000,
            "00112233445566778899aabb",
        )
        .unwrap();

        assert_eq!(
            hdrs.get("X-Test-Session").map(String::as_str),
            Some("test-session-1")
        );
        assert_eq!(
            hdrs.get("X-Test-Timestamp").map(String::as_str),
            Some("2023-11-14T22:13:20.000Z")
        );
        assert_eq!(
            hdrs.get("X-Test-Nonce").map(String::as_str),
            Some("00112233445566778899aabb")
        );
        assert_eq!(
            hdrs.get("X-Test-App-Version").map(String::as_str),
            Some("test-ext@1.0.0")
        );
        assert_eq!(
            hdrs.get("X-Test-Platform").map(String::as_str),
            Some("extension")
        );
        assert!(hdrs.get("X-Test-Signature").is_some_and(|s| s.len() == 43));
        assert!(hdrs
            .get("X-Test-Body-SHA256")
            .is_some_and(|s| s.len() == 64));
    }

    #[tokio::test]
    async fn bootstrap_challenge_exchange_and_signed_fetch_flow() {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        use tokio::net::TcpListener;

        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();

        let server = tokio::spawn(async move {
            for _ in 0..3 {
                let (mut sock, _) = listener.accept().await.unwrap();
                let mut buf = vec![0u8; 8192];
                let n = sock.read(&mut buf).await.unwrap();
                let req = String::from_utf8_lossy(&buf[..n]);
                let first_line = req.lines().next().unwrap_or("");
                let (status, body) = if first_line.starts_with("GET /v2/bootstrap") {
                    ("200 OK", r#"{"challenge_id":"chal_test_1"}"#)
                } else if first_line.starts_with("POST /v2/session/exchange") {
                    (
                        "200 OK",
                        r#"{"session_id":"sess_test_1","session_secret":"test-session-token-1","expires_at":"2099-01-01T00:00:00Z"}"#,
                    )
                } else if first_line.starts_with("POST /v2/catalog") {
                    assert!(
                        req.to_ascii_lowercase().contains("x-test-signature:"),
                        "missing signature header: {req}"
                    );
                    ("200 OK", r#"{"tracks":[{"id":"1"}]}"#)
                } else {
                    ("404 Not Found", r#"{"error":"not found"}"#)
                };
                let resp = format!(
                    "HTTP/1.1 {status}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                    body.len()
                );
                sock.write_all(resp.as_bytes()).await.unwrap();
            }
        });

        let base = std::env::temp_dir().join(format!("sonata_ss_test_{}", std::process::id()));
        let _ = fs::remove_dir_all(&base);
        let paths = CorePaths::for_app_roots(base.join("cfg"), base.join("cache"));
        let mgr = SignedSessionManager::new(paths, crate::providers::build_http_client());
        let cfg = SignedSessionConfig {
            namespace: "mock-v2".to_string(),
            base_url: format!("http://{addr}/v2"),
            app_version: "mock@1.0.0".to_string(),
            platform: "extension".to_string(),
            callback_url: String::new(),
            scheme_label: "TEST-HMAC-V1".to_string(),
            header_prefix: "X-Test-".to_string(),
            time_window_seconds: 300,
            endpoints: SignedSessionEndpoints::default(),
        };

        // Step 1: signed_fetch without session triggers bootstrap -> needsVerification + challenge URL
        let res1 = mgr
            .signed_fetch(
                "mock-ext",
                &cfg,
                "POST",
                "/catalog",
                "{}",
                &BTreeMap::new(),
                Duration::from_secs(5),
            )
            .await
            .unwrap();
        assert_eq!(res1["needsVerification"], true);
        let auth_url = res1["auth_url"].as_str().unwrap();
        assert!(auth_url.contains("/v2/challenge?id=chal_test_1"));
        assert!(auth_url.contains("cb=sonata%3A%2F%2Fsession-grant"));

        let repeated = mgr
            .signed_fetch(
                "mock-ext",
                &cfg,
                "POST",
                "/catalog",
                "{}",
                &BTreeMap::new(),
                Duration::from_secs(5),
            )
            .await
            .unwrap();
        assert_eq!(repeated["auth_url"], res1["auth_url"]);
        let pending = mgr.pending_verification(Some("mock-ext")).unwrap();
        assert_eq!(pending.auth_url, auth_url);
        let restarted = SignedSessionManager::new(mgr.paths.clone(), mgr.http.clone());
        assert_eq!(
            restarted
                .pending_verification(Some("mock-ext"))
                .unwrap()
                .state,
            pending.state
        );
        drop(mgr);
        let mgr = restarted;

        // Step 2: complete grant using callback URL
        let cb = format!(
            "sonata://session-grant?cb_version=v2grant&state={}&grant=gr_mock_grant_1",
            pending.state
        );
        mgr.complete_grant("mock-ext", &cfg, &cb).await.unwrap();
        assert!(mgr.is_authenticated(&cfg));
        assert!(mgr.pending_verification(Some("mock-ext")).is_none());
        assert!(!mgr.pending_path("mock-ext").exists());

        // Step 3: signed_fetch now sends signed request and gets 200 OK
        let res2 = mgr
            .signed_fetch(
                "mock-ext",
                &cfg,
                "POST",
                "/catalog",
                "{}",
                &BTreeMap::new(),
                Duration::from_secs(5),
            )
            .await
            .unwrap();
        assert_eq!(res2["statusCode"], 200);
        assert_eq!(res2["ok"], true);
        assert!(res2["body"].as_str().unwrap().contains("\"tracks\""));

        server.await.unwrap();
        let _ = fs::remove_dir_all(&base);
    }
}
