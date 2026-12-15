//! User-installed JS extension manager for Sonata.
//!
//! 1. **Zero Bundled Extensions**: Users add their own `registry.json` URLs or local extension packages.
//! 2. **Per-Capability Roles**: Each installed extension can independently enable/disable Metadata,
//!    Stream, Lyrics, Enrichment, and URL Handler roles according to its `manifest.json`.
//! 3. **Hybrid Streaming**: Prefers direct stream URL resolution and falls back to sandboxed
//!    segment buffering when needed.

pub mod adapter;
pub mod cenc;
pub mod installer;
pub mod manifest;
pub mod runtime;
pub mod signed_session;
pub mod store;

use crate::extensions::adapter::{
    build_resolved_stream, parse_artist_detail, parse_collection_detail, parse_extension_track_id,
    parse_js_lyrics, parse_js_track, parse_search_results, parse_url_match, ExtensionArtistDetail,
    ExtensionCollectionDetail, ExtensionSearchResult, ExtensionUrlMatch,
};
use crate::extensions::installer::{
    fetch_registry_catalog, install_from_registry_entry, install_from_sflx_bytes,
    uninstall_package, validate_https_url,
};
use crate::extensions::manifest::{
    validate_extension_id, ExtensionManifest, RegistryDocument, RegistryExtensionEntry,
};
use crate::extensions::runtime::network_guard::NetworkGuard;
use crate::extensions::runtime::{
    invoke_extension_method, load_extension_script, ExtensionHostBridge, RuntimeEnv,
};
use crate::extensions::signed_session::{PendingSessionVerification, SignedSessionManager};
use crate::extensions::store::{
    ExtensionRegistrySource, ExtensionRoleConfig, ExtensionsSecrets, ExtensionsState,
    InstalledExtensionRecord,
};
use crate::lyrics::LyricsState;
use crate::paths::CorePaths;
use crate::providers::hifi::ResolvedStream;
use crate::providers::Track;
use anyhow::{bail, Context, Result};
use reqwest::Client;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, RwLock};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

/// Health check status returned for an extension's `manifest.serviceHealth` entries.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ServiceHealthStatus {
    pub id: String,
    pub label: String,
    pub ok: bool,
    pub status_code: Option<u16>,
    pub message: String,
}

/// UI-safe view of an installed extension (secret setting values omitted; populated secret keys listed).
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct InstalledExtensionView {
    pub id: String,
    pub manifest: ExtensionManifest,
    pub registry_url: Option<String>,
    pub registry_entry_id: Option<String>,
    pub sha256: String,
    pub installed_at: String,
    pub enabled: bool,
    pub roles: ExtensionRoleConfig,
    pub selected_quality: Option<String>,
    pub settings: HashMap<String, Value>,
    pub populated_secret_keys: Vec<String>,
    pub requires_signed_session: bool,
    pub session_authenticated: bool,
    pub session_present: bool,
    #[serde(default)]
    pub session_expires_at: Option<String>,
    pub pending_auth_url: Option<String>,
}

/// Summary of a foreground or background signed-session maintenance pass.
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ExtensionMaintenanceReport {
    pub has_signed_session_extension: bool,
    pub pending_verification: Option<PendingSessionVerification>,
    pub refreshed_ids: Vec<String>,
    pub failed_ids: Vec<String>,
}

/// Complete UI-safe snapshot of registries, installed extensions, priorities, and global flags.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ExtensionsSnapshot {
    pub registries: Vec<ExtensionRegistrySource>,
    pub installed: Vec<InstalledExtensionView>,
    pub stream_priority: Vec<String>,
    pub lyrics_priority: Vec<String>,
    pub metadata_priority: Vec<String>,
    pub allow_local_network: bool,
}

/// Role priority list selector for reordering.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum ExtensionRoleKind {
    Metadata,
    Stream,
    Lyrics,
}

/// Single secret-redacted diagnostic log entry recorded by an extension or the host runtime.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ExtensionLogEntry {
    pub timestamp_ms: u64,
    pub level: String,
    pub ext_id: String,
    pub message: String,
}

/// Bounded in-memory ring buffer shared between `ExtensionManager` and JS runtime invocations.
pub type ExtensionLogSink = Arc<Mutex<std::collections::VecDeque<ExtensionLogEntry>>>;

const MAX_EXTENSION_LOG_ENTRIES: usize = 300;

pub(crate) fn push_extension_log(
    sink: &ExtensionLogSink,
    level: &str,
    ext_id: &str,
    message: &str,
) {
    let ts = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0);
    let redacted = crate::redaction::sensitive_text(message);
    let mut guard = sink.lock().unwrap_or_else(|p| p.into_inner());
    if guard.len() >= MAX_EXTENSION_LOG_ENTRIES {
        guard.pop_front();
    }
    guard.push_back(ExtensionLogEntry {
        timestamp_ms: ts,
        level: level.to_string(),
        ext_id: ext_id.to_string(),
        message: redacted,
    });
}

/// Thread-safe manager owning extension state, secret settings, and sandboxed JS execution.
#[derive(Clone)]
pub struct ExtensionManager {
    paths: CorePaths,
    http: Client,
    state: Arc<RwLock<ExtensionsState>>,
    secrets: Arc<RwLock<ExtensionsSecrets>>,
    signed_sessions: Arc<SignedSessionManager>,
    host_bridge: Arc<RwLock<Option<Arc<dyn ExtensionHostBridge>>>>,
    logs: ExtensionLogSink,
}

async fn prepare_audio_cache(
    mut bytes: Vec<u8>,
    key: Option<[u8; 16]>,
    path: std::path::PathBuf,
    needs_flac: bool,
) -> Result<String> {
    tokio::task::spawn_blocking(move || {
        let count = if let Some(k) = key {
            cenc::decrypt_cenc_mp4(&mut bytes, &k)?
        } else {
            0
        };
        #[cfg(target_os = "android")]
        let path = {
            if key.is_some() {
                anyhow::ensure!(count > 0, "Missing audio samples");
            }
            if cenc::native_flac(&mut bytes)? {
                path.with_extension("flac")
            } else {
                anyhow::ensure!(
                    !needs_flac || bytes.starts_with(b"fLaC"),
                    "Expected a FLAC audio track"
                );
                if bytes.starts_with(b"fLaC") {
                    path.with_extension("flac")
                } else {
                    path
                }
            }
        };
        #[cfg(not(target_os = "android"))]
        let _ = (count, needs_flac);
        store::write_atomic_private(&path, &bytes)?;
        Ok(path.to_string_lossy().into_owned())
    })
    .await?
}

fn has_valid_cached_audio(path: &std::path::Path, expect_flac: bool) -> bool {
    let Ok(meta) = path.metadata() else {
        return false;
    };
    if !meta.is_file() || meta.len() <= 42 {
        return false;
    }
    if !expect_flac {
        return true;
    }
    let Ok(mut f) = std::fs::File::open(path) else {
        return false;
    };
    let mut magic = [0u8; 4];
    std::io::Read::read_exact(&mut f, &mut magic).is_ok() && &magic == b"fLaC"
}

impl ExtensionManager {
    pub fn new(paths: CorePaths, http: Client) -> Self {
        let state = ExtensionsState::load(&paths);
        let secrets = ExtensionsSecrets::load(&paths);
        let signed_sessions = Arc::new(SignedSessionManager::new(paths.clone(), http.clone()));
        Self {
            paths,
            http,
            state: Arc::new(RwLock::new(state)),
            secrets: Arc::new(RwLock::new(secrets)),
            signed_sessions,
            host_bridge: Arc::new(RwLock::new(None)),
            logs: Arc::new(Mutex::new(std::collections::VecDeque::with_capacity(
                MAX_EXTENSION_LOG_ENTRIES,
            ))),
        }
    }

    /// Returns recent secret-redacted extension runtime & host logs (oldest first).
    pub fn recent_logs(&self) -> Vec<ExtensionLogEntry> {
        self.logs
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .iter()
            .cloned()
            .collect()
    }

    /// Clears the in-memory extension diagnostic log buffer.
    pub fn clear_logs(&self) {
        self.logs.lock().unwrap_or_else(|p| p.into_inner()).clear();
    }

    pub fn set_host_bridge(&self, bridge: Arc<dyn ExtensionHostBridge>) {
        let mut guard = self.host_bridge.write().unwrap_or_else(|p| p.into_inner());
        *guard = Some(bridge);
    }

    fn host_bridge(&self) -> Option<Arc<dyn ExtensionHostBridge>> {
        self.host_bridge
            .read()
            .unwrap_or_else(|p| p.into_inner())
            .clone()
    }

    fn build_installed_view(
        &self,
        record: InstalledExtensionRecord,
        secrets: &ExtensionsSecrets,
    ) -> InstalledExtensionView {
        let session_authenticated = record
            .manifest
            .signed_session
            .as_ref()
            .is_some_and(|cfg| self.signed_sessions.is_authenticated(cfg));
        let session_present = record
            .manifest
            .signed_session
            .as_ref()
            .is_some_and(|cfg| self.signed_sessions.has_session_credentials(cfg));
        let session_expires_at = record
            .manifest
            .signed_session
            .as_ref()
            .and_then(|cfg| self.signed_sessions.session_expires_at(cfg));
        let pending_auth_url = self
            .signed_sessions
            .pending_verification(Some(&record.id))
            .map(|p| p.auth_url);
        let populated_secret_keys = secrets.populated_secret_keys(&record.id);
        let requires_signed_session = record.manifest.requires_signed_session();
        InstalledExtensionView {
            id: record.id,
            manifest: record.manifest,
            registry_url: record.registry_url,
            registry_entry_id: record.registry_entry_id,
            sha256: record.sha256,
            installed_at: record.installed_at,
            enabled: record.enabled,
            roles: record.roles,
            selected_quality: record.selected_quality,
            settings: record.settings,
            populated_secret_keys,
            requires_signed_session,
            session_present,
            session_authenticated,
            session_expires_at,
            pending_auth_url,
        }
    }

    /// Returns a UI-safe snapshot of all registries, installed extensions, and priority lists.
    pub fn snapshot(&self) -> ExtensionsSnapshot {
        let state = self.state.read().unwrap_or_else(|p| p.into_inner());
        let secrets = self.secrets.read().unwrap_or_else(|p| p.into_inner());

        let mut installed: Vec<InstalledExtensionView> = state
            .installed
            .values()
            .cloned()
            .map(|rec| self.build_installed_view(rec, &secrets))
            .collect();
        installed.sort_by(|a, b| a.manifest.label().cmp(b.manifest.label()));

        ExtensionsSnapshot {
            registries: state.registries.clone(),
            installed,
            stream_priority: state.stream_priority.clone(),
            lyrics_priority: state.lyrics_priority.clone(),
            metadata_priority: state.metadata_priority.clone(),
            allow_local_network: state.allow_local_network,
        }
    }

    /// Adds a user-supplied HTTPS `registry.json` URL (validating it is reachable & valid JSON).
    pub async fn add_registry(&self, url: &str, name: Option<String>) -> Result<RegistryDocument> {
        let parsed = validate_https_url(url)?;
        let normalized = parsed.to_string();
        let catalog = fetch_registry_catalog(&self.http, &normalized).await?;

        let mut state = self.state.write().unwrap_or_else(|p| p.into_inner());
        if !state.registries.iter().any(|r| r.url == normalized) {
            state.registries.push(ExtensionRegistrySource {
                url: normalized,
                name: name.filter(|n| !n.trim().is_empty()),
                added_at: now_unix_iso(),
            });
            state.save(&self.paths)?;
        }
        Ok(catalog)
    }

    pub fn remove_registry(&self, url: &str) -> Result<()> {
        let mut state = self.state.write().unwrap_or_else(|p| p.into_inner());
        state.registries.retain(|r| r.url != url.trim());
        state.save(&self.paths)
    }

    pub async fn fetch_registry(&self, url: &str) -> Result<RegistryDocument> {
        fetch_registry_catalog(&self.http, url).await
    }

    /// Installs or updates an extension from a registry URL + extension ID.
    pub async fn install_from_registry(
        &self,
        registry_url: &str,
        ext_id: &str,
    ) -> Result<InstalledExtensionView> {
        let catalog = fetch_registry_catalog(&self.http, registry_url).await?;
        let entry: &RegistryExtensionEntry = catalog
            .extensions
            .iter()
            .find(|e| e.id == ext_id)
            .ok_or_else(|| anyhow::anyhow!("extension '{ext_id}' not found in registry"))?;

        let (manifest, digest) =
            install_from_registry_entry(&self.http, &self.paths, entry).await?;
        self.register_installed(
            manifest,
            digest,
            Some(registry_url.to_string()),
            Some(entry.id.clone()),
        )
    }

    /// Installs or updates an extension from local `.sflx` bytes (e.g. file picker).
    pub fn install_from_sflx_bytes(&self, bytes: &[u8]) -> Result<InstalledExtensionView> {
        let (manifest, digest) = install_from_sflx_bytes(&self.paths, bytes, None)?;
        self.register_installed(manifest, digest, None, None)
    }

    fn register_installed(
        &self,
        manifest: ExtensionManifest,
        digest: String,
        registry_url: Option<String>,
        registry_entry_id: Option<String>,
    ) -> Result<InstalledExtensionView> {
        let ext_id = manifest.name.clone();
        let mut state = self.state.write().unwrap_or_else(|p| p.into_inner());

        let record = if let Some(existing) = state.installed.get(&ext_id).cloned() {
            let roles = existing.roles.clamped_to(&manifest);
            let selected_quality = existing
                .selected_quality
                .filter(|q| manifest.quality_options.iter().any(|opt| &opt.id == q))
                .or_else(|| manifest.default_quality_id());
            InstalledExtensionRecord {
                id: ext_id.clone(),
                manifest,
                registry_url: registry_url.or(existing.registry_url),
                registry_entry_id: registry_entry_id.or(existing.registry_entry_id),
                sha256: digest,
                installed_at: now_unix_iso(),
                enabled: existing.enabled,
                roles,
                selected_quality,
                settings: existing.settings,
                kv_storage: existing.kv_storage,
            }
        } else {
            let roles = ExtensionRoleConfig::defaults_for(&manifest);
            let selected_quality = manifest.default_quality_id();
            InstalledExtensionRecord {
                id: ext_id.clone(),
                manifest,
                registry_url,
                registry_entry_id,
                sha256: digest,
                installed_at: now_unix_iso(),
                enabled: true,
                roles,
                selected_quality,
                settings: HashMap::new(),
                kv_storage: HashMap::new(),
            }
        };

        state.installed.insert(ext_id.clone(), record.clone());
        state.normalize_priorities();
        state.save(&self.paths)?;

        let secrets = self.secrets.read().unwrap_or_else(|p| p.into_inner());
        Ok(self.build_installed_view(record, &secrets))
    }

    pub fn uninstall(&self, ext_id: &str) -> Result<()> {
        validate_extension_id(ext_id)?;
        uninstall_package(&self.paths, ext_id)?;
        {
            let mut state = self.state.write().unwrap_or_else(|p| p.into_inner());
            state.installed.remove(ext_id);
            state.normalize_priorities();
            state.save(&self.paths)?;
        }
        {
            let mut secrets = self.secrets.write().unwrap_or_else(|p| p.into_inner());
            if secrets.secrets.remove(ext_id).is_some() {
                secrets.save(&self.paths)?;
            }
        }
        self.signed_sessions.clear_pending_for(ext_id);
        Ok(())
    }

    /// Updates enablement, per-capability roles, quality selection, and non-secret/secret settings.
    pub fn update_config(
        &self,
        ext_id: &str,
        enabled: bool,
        roles: ExtensionRoleConfig,
        selected_quality: Option<String>,
        settings_patch: HashMap<String, Value>,
    ) -> Result<InstalledExtensionView> {
        validate_extension_id(ext_id)?;
        let mut state = self.state.write().unwrap_or_else(|p| p.into_inner());
        let mut secrets = self.secrets.write().unwrap_or_else(|p| p.into_inner());

        let record = state
            .installed
            .get_mut(ext_id)
            .ok_or_else(|| anyhow::anyhow!("extension '{ext_id}' is not installed"))?;

        record.enabled = enabled;
        record.roles = roles.clamped_to(&record.manifest);
        record.selected_quality = selected_quality
            .filter(|q| {
                record
                    .manifest
                    .quality_options
                    .iter()
                    .any(|opt| &opt.id == q)
            })
            .or_else(|| record.manifest.default_quality_id());

        let secret_keys: std::collections::HashSet<&str> = record
            .manifest
            .settings
            .iter()
            .filter(|f| f.secret)
            .map(|f| f.key.as_str())
            .collect();

        let mut secrets_changed = false;
        for (k, v) in settings_patch {
            if secret_keys.contains(k.as_str()) {
                let entry = secrets.secrets.entry(ext_id.to_string()).or_default();
                if let Some(s) = v.as_str() {
                    if s.is_empty() {
                        entry.remove(&k);
                    } else {
                        entry.insert(k, s.to_string());
                    }
                    secrets_changed = true;
                }
            } else {
                record.settings.insert(k, v);
            }
        }

        let updated = record.clone();
        state.save(&self.paths)?;
        if secrets_changed {
            secrets.save(&self.paths)?;
        }

        Ok(self.build_installed_view(updated, &secrets))
    }

    pub fn set_priority(&self, kind: ExtensionRoleKind, ordered_ids: Vec<String>) -> Result<()> {
        let mut state = self.state.write().unwrap_or_else(|p| p.into_inner());
        match kind {
            ExtensionRoleKind::Metadata => state.metadata_priority = ordered_ids,
            ExtensionRoleKind::Stream => state.stream_priority = ordered_ids,
            ExtensionRoleKind::Lyrics => state.lyrics_priority = ordered_ids,
        }
        state.normalize_priorities();
        state.save(&self.paths)
    }

    pub fn set_allow_local_network(&self, allow: bool) -> Result<()> {
        let mut state = self.state.write().unwrap_or_else(|p| p.into_inner());
        state.allow_local_network = allow;
        state.save(&self.paths)
    }

    /// Returns any active pending verification challenge (for a specific extension or the latest one).
    pub fn pending_verification(&self, ext_id: Option<&str>) -> Option<PendingSessionVerification> {
        self.signed_sessions.pending_verification(ext_id)
    }

    fn signed_session_config(&self, ext_id: &str) -> Result<manifest::SignedSessionConfig> {
        let state = self.state.read().unwrap_or_else(|p| p.into_inner());
        let rec = state
            .installed
            .get(ext_id)
            .ok_or_else(|| anyhow::anyhow!("extension '{ext_id}' is not installed"))?;
        rec.manifest
            .signed_session
            .clone()
            .ok_or_else(|| anyhow::anyhow!("extension '{ext_id}' does not use a signed session"))
    }

    /// Starts or resumes signed-session bootstrap, returning a pending challenge if user verification is needed.
    pub async fn start_session_verification(
        &self,
        ext_id: &str,
    ) -> Result<Option<PendingSessionVerification>> {
        let cfg = self.signed_session_config(ext_id)?;
        self.signed_sessions.start_verification(ext_id, &cfg).await
    }

    /// Completes interactive verification by exchanging the grant token (or full callback URL) for a session.
    pub async fn complete_session_grant(
        &self,
        ext_id: &str,
        grant_or_callback: &str,
    ) -> Result<()> {
        let cfg = self.signed_session_config(ext_id)?;
        self.signed_sessions
            .complete_grant(ext_id, &cfg, grant_or_callback)
            .await
    }

    /// Clears stored signed-session credentials for `ext_id`.
    pub fn clear_session(&self, ext_id: &str) -> Result<()> {
        let cfg = self.signed_session_config(ext_id)?;
        self.signed_sessions.clear(ext_id, &cfg)
    }

    /// Runs one foreground (`allow_interactive = true`) or background (`allow_interactive = false`)
    /// signed-session maintenance pass across all enabled signed-session extensions.
    pub async fn maintain_sessions(
        &self,
        allow_interactive: bool,
        can_offer_interactive: bool,
    ) -> ExtensionMaintenanceReport {
        let snap = self.snapshot();
        let mut report = ExtensionMaintenanceReport::default();

        for ext in snap.installed {
            if !ext.enabled || !ext.requires_signed_session {
                continue;
            }
            report.has_signed_session_extension = true;

            // Installation and explicit Reset Session require a user-initiated first verification.
            if !ext.session_present && !ext.session_authenticated && ext.pending_auth_url.is_none()
            {
                continue;
            }

            if ext.session_authenticated {
                let Ok(cfg) = self.signed_session_config(&ext.id) else {
                    report.failed_ids.push(ext.id);
                    continue;
                };
                match self.signed_sessions.refresh_if_due(&cfg).await {
                    Ok(true) => {
                        report.refreshed_ids.push(ext.id);
                        continue;
                    }
                    Ok(false) => continue,
                    Err(_) => {
                        if self.signed_sessions.is_authenticated(&cfg)
                            || !allow_interactive
                            || !can_offer_interactive
                            || report.pending_verification.is_some()
                        {
                            report.failed_ids.push(ext.id);
                            continue;
                        }
                    }
                }
            } else if !allow_interactive
                || !can_offer_interactive
                || report.pending_verification.is_some()
            {
                continue;
            }

            match self.start_session_verification(&ext.id).await {
                Ok(Some(pending)) => {
                    report.pending_verification = Some(pending);
                }
                Ok(None) => {
                    report.refreshed_ids.push(ext.id);
                }
                Err(_) => {
                    report.failed_ids.push(ext.id);
                }
            }
        }

        report
    }

    /// Executes a raw JS method on an installed extension in a sandboxed blocking task.
    async fn call_extension(
        &self,
        ext_id: &str,
        method: &str,
        args: Vec<Value>,
        stream_probe_mode: bool,
    ) -> Result<(Value, Option<runtime::InterceptedStream>)> {
        let (record, allow_local_network, effective_config) = {
            let state = self.state.read().unwrap_or_else(|p| p.into_inner());
            let secrets = self.secrets.read().unwrap_or_else(|p| p.into_inner());
            let rec = state
                .installed
                .get(ext_id)
                .cloned()
                .ok_or_else(|| anyhow::anyhow!("extension '{ext_id}' is not installed"))?;
            if !rec.enabled {
                bail!("extension '{ext_id}' is disabled");
            }
            let mut cfg = secrets.build_effective_config(&rec);
            if rec.manifest.settings.iter().any(|s| s.key == "homeCountry") {
                let empty_country = cfg
                    .get("homeCountry")
                    .and_then(Value::as_str)
                    .map(|s| s.trim().is_empty())
                    .unwrap_or(true);
                if empty_country {
                    cfg.insert("homeCountry".to_string(), Value::String("US".to_string()));
                }
            }
            (rec, state.allow_local_network, cfg)
        };

        let ext_dir = self.paths.extensions_dir().join(ext_id);
        let script = load_extension_script(&ext_dir)?;
        let guard = NetworkGuard::new(&record.manifest, &effective_config, allow_local_network);
        let storage = Arc::new(Mutex::new(record.kv_storage.clone()));
        let storage_dirty = Arc::new(AtomicBool::new(false));
        let intercepted = Arc::new(Mutex::new(None));
        let base_timeout_secs = record
            .manifest
            .capabilities
            .network_timeout_seconds
            .unwrap_or(120)
            .clamp(30, 600);
        let timeout_secs = if method == "download" {
            base_timeout_secs.max(600)
        } else {
            base_timeout_secs
        };

        let signed_session = record
            .manifest
            .signed_session
            .clone()
            .map(|cfg| (cfg, self.signed_sessions.clone()));
        let env = RuntimeEnv {
            ext_id: ext_id.to_string(),
            http: self.http.clone(),
            guard,
            storage: storage.clone(),
            storage_dirty: storage_dirty.clone(),
            cache_dir: self.paths.extensions_cache_dir().join(ext_id),
            cancelled: Arc::new(AtomicBool::new(false)),
            stream_probe_mode,
            intercepted_stream: intercepted.clone(),
            host_bridge: self.host_bridge(),
            signed_session,
            cookie_jar: Arc::new(Mutex::new(HashMap::new())),
            log_sink: self.logs.clone(),
            tokio_handle: tokio::runtime::Handle::current(),
            timeout: Duration::from_secs(timeout_secs),
        };

        let manifest = record.manifest.clone();
        let method_owned = method.to_string();
        let (tx, rx) = tokio::sync::oneshot::channel();
        let worker = move || {
            let res = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                invoke_extension_method(
                    &script,
                    &manifest,
                    &effective_config,
                    &method_owned,
                    args,
                    env,
                )
            }));
            let out = match res {
                Ok(r) => r,
                Err(payload) => {
                    let msg = if let Some(s) = payload.downcast_ref::<&str>() {
                        (*s).to_string()
                    } else if let Some(s) = payload.downcast_ref::<String>() {
                        s.clone()
                    } else {
                        "unknown panic payload".to_string()
                    };
                    Err(anyhow::anyhow!("extension worker thread panicked: {msg}"))
                }
            };
            let _ = tx.send(out);
        };
        if let Err(err) = std::thread::Builder::new()
            .name("sonata-ext".to_string())
            .stack_size(8 * 1024 * 1024)
            .spawn(worker)
        {
            bail!("spawn extension JS worker thread: {err}");
        }
        let val = rx
            .await
            .context("extension worker thread channel closed")??;

        // Persist KV storage changes back to ExtensionsState if modified.
        if storage_dirty.load(Ordering::Relaxed) {
            let updated_kv = storage.lock().unwrap_or_else(|p| p.into_inner()).clone();
            let mut state = self.state.write().unwrap_or_else(|p| p.into_inner());
            if let Some(rec) = state.installed.get_mut(ext_id) {
                rec.kv_storage = updated_kv;
                let _ = state.save(&self.paths);
            }
        }

        let captured = intercepted
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .clone();
        Ok((val, captured))
    }

    /// Searches a specific enabled metadata extension.
    pub async fn search(
        &self,
        ext_id: &str,
        query: &str,
        filter: Option<&str>,
        limit: usize,
    ) -> Result<ExtensionSearchResult> {
        push_extension_log(
            &self.logs,
            "INFO",
            ext_id,
            &format!("search start query=\"{query}\" limit={limit}"),
        );
        let resolved_filter: Value = {
            let requested = filter
                .map(str::trim)
                .filter(|f| !f.is_empty() && !f.eq_ignore_ascii_case("all"));
            match requested {
                None => Value::Null,
                Some(req) => {
                    let state = self.state.read().unwrap_or_else(|p| p.into_inner());
                    let filters = state
                        .installed
                        .get(ext_id)
                        .and_then(|r| r.manifest.search_behavior.as_ref())
                        .map(|sb| sb.filters.as_slice())
                        .unwrap_or(&[]);
                    if filters.is_empty() {
                        Value::Null
                    } else if let Some(exact) =
                        filters.iter().find(|f| f.id.eq_ignore_ascii_case(req))
                    {
                        Value::String(exact.id.clone())
                    } else if matches!(
                        req.to_ascii_lowercase().as_str(),
                        "track" | "tracks" | "song" | "songs"
                    ) {
                        filters
                            .iter()
                            .find(|f| {
                                matches!(
                                    f.id.to_ascii_lowercase().as_str(),
                                    "track" | "tracks" | "song" | "songs"
                                )
                            })
                            .map(|f| Value::String(f.id.clone()))
                            .unwrap_or(Value::Null)
                    } else {
                        Value::String(req.to_string())
                    }
                }
            }
        };
        let opts = json!({
            "limit": limit.clamp(1, 50),
            "offset": 0,
            "filter": resolved_filter
        });
        let res = match self
            .call_extension(ext_id, "customSearch", vec![json!(query), opts], false)
            .await
        {
            Ok((val, _)) => val,
            Err(custom_err) => {
                match self
                    .call_extension(
                        ext_id,
                        "searchTracks",
                        vec![json!(query), json!(limit)],
                        false,
                    )
                    .await
                {
                    Ok((val, _)) => val,
                    Err(err) => {
                        push_extension_log(
                            &self.logs,
                            "ERROR",
                            ext_id,
                            &format!("search failed: {err} (customSearch: {custom_err})"),
                        );
                        return Err(err);
                    }
                }
            }
        };
        let parsed = parse_search_results(ext_id, &res);
        push_extension_log(
            &self.logs,
            "INFO",
            ext_id,
            &format!(
                "search done: {} tracks, {} albums, {} artists",
                parsed.tracks.len(),
                parsed.albums.len(),
                parsed.artists.len()
            ),
        );
        Ok(parsed)
    }

    pub async fn get_track(&self, ext_id: &str, native_id: &str) -> Result<Option<Track>> {
        let (val, _) = self
            .call_extension(ext_id, "getTrack", vec![json!(native_id)], false)
            .await?;
        Ok(parse_js_track(ext_id, &val))
    }

    pub async fn get_album(
        &self,
        ext_id: &str,
        album_id: &str,
    ) -> Result<Option<ExtensionCollectionDetail>> {
        let (val, _) = self
            .call_extension(ext_id, "getAlbum", vec![json!(album_id)], false)
            .await?;
        Ok(parse_collection_detail(ext_id, "album", &val))
    }

    pub async fn get_playlist(
        &self,
        ext_id: &str,
        playlist_id: &str,
    ) -> Result<Option<ExtensionCollectionDetail>> {
        let (val, _) = self
            .call_extension(ext_id, "getPlaylist", vec![json!(playlist_id)], false)
            .await?;
        Ok(parse_collection_detail(ext_id, "playlist", &val))
    }

    pub async fn get_artist(
        &self,
        ext_id: &str,
        artist_id: &str,
    ) -> Result<Option<ExtensionArtistDetail>> {
        let (val, _) = self
            .call_extension(ext_id, "getArtist", vec![json!(artist_id)], false)
            .await?;
        Ok(parse_artist_detail(ext_id, &val))
    }

    /// Tries enabled extensions whose `manifest.urlHandler.patterns` match `url`.
    pub async fn handle_url(&self, url: &str) -> Result<Option<ExtensionUrlMatch>> {
        let candidates: Vec<String> = {
            let state = self.state.read().unwrap_or_else(|p| p.into_inner());
            state
                .metadata_priority
                .iter()
                .filter_map(|id| {
                    let rec = state.installed.get(id)?;
                    if !rec.enabled || !rec.roles.url_handler {
                        return None;
                    }
                    let uh = rec.manifest.url_handler.as_ref()?;
                    if uh.enabled && uh.patterns.iter().any(|p| !p.is_empty() && url.contains(p)) {
                        Some(id.clone())
                    } else {
                        None
                    }
                })
                .collect()
        };

        for ext_id in candidates {
            if let Ok((val, _)) = self
                .call_extension(&ext_id, "handleUrl", vec![json!(url)], false)
                .await
            {
                if let Some(matched) = parse_url_match(&ext_id, &val) {
                    return Ok(Some(matched));
                }
            }
        }
        Ok(None)
    }

    /// Runs a button action defined in `manifest.settings` (e.g. `testConnection`, `clearSession`).
    pub async fn run_action(&self, ext_id: &str, action_name: &str) -> Result<Value> {
        let (val, _) = self
            .call_extension(ext_id, action_name, Vec::new(), false)
            .await?;
        Ok(val)
    }

    /// Runs `manifest.serviceHealth` HTTP probes for an installed extension.
    pub async fn check_health(&self, ext_id: &str) -> Result<Vec<ServiceHealthStatus>> {
        let checks = {
            let state = self.state.read().unwrap_or_else(|p| p.into_inner());
            let rec = state
                .installed
                .get(ext_id)
                .ok_or_else(|| anyhow::anyhow!("extension '{ext_id}' is not installed"))?;
            rec.manifest.service_health.clone()
        };

        let mut results = Vec::with_capacity(checks.len());
        for chk in checks {
            let method =
                reqwest::Method::from_bytes(chk.method.as_bytes()).unwrap_or(reqwest::Method::GET);
            let res = self
                .http
                .request(method, &chk.url)
                .timeout(Duration::from_millis(chk.timeout_ms.clamp(500, 15_000)))
                .send()
                .await;
            match res {
                Ok(resp) => {
                    let code = resp.status().as_u16();
                    let ok = resp.status().is_success();
                    results.push(ServiceHealthStatus {
                        id: chk.id,
                        label: chk.label,
                        ok,
                        status_code: Some(code),
                        message: if ok {
                            format!("HTTP {code}")
                        } else {
                            format!("Unhealthy (HTTP {code})")
                        },
                    });
                }
                Err(err) => {
                    results.push(ServiceHealthStatus {
                        id: chk.id,
                        label: chk.label,
                        ok: false,
                        status_code: None,
                        message: crate::redaction::sensitive_text(&err.to_string()),
                    });
                }
            }
        }
        Ok(results)
    }

    /// Resolves a playable stream for `track` via extensions:
    /// - If `track.id` is `ext:<ext_id>:<native_id>`, resolves directly via `<ext_id>`.
    /// - Otherwise, iterates enabled `download` extensions in `stream_priority` order.
    pub async fn resolve_stream_for_track(&self, track: &Track) -> Result<Option<ResolvedStream>> {
        self.resolve_stream_with_quality(track, false).await
    }

    /// Tries every enabled provider at a declared lossless tier, regardless of playback quality.
    pub async fn resolve_lossless_stream_for_track(
        &self,
        track: &Track,
    ) -> Result<Option<ResolvedStream>> {
        self.resolve_stream_with_quality(track, true).await
    }

    async fn resolve_stream_with_quality(
        &self,
        track: &Track,
        lossless: bool,
    ) -> Result<Option<ResolvedStream>> {
        let direct = parse_extension_track_id(&track.id);
        if !lossless {
            if let Some((ext_id, native_id)) = direct {
                push_extension_log(
                    &self.logs,
                    "INFO",
                    ext_id,
                    &format!(
                        "resolve stream start native_id={native_id} title=\"{}\"",
                        track.title
                    ),
                );
                match self
                    .resolve_via_extension(ext_id, Some(native_id), track, lossless)
                    .await
                {
                    Ok(stream) => {
                        push_extension_log(
                            &self.logs,
                            "INFO",
                            ext_id,
                            &format!("resolve stream ok badge=\"{}\"", stream.badge),
                        );
                        return Ok(Some(stream));
                    }
                    Err(err) => {
                        push_extension_log(
                            &self.logs,
                            "ERROR",
                            ext_id,
                            &format!("resolve stream failed: {err}"),
                        );
                        return Err(err);
                    }
                }
            }
        }
        let mut ordered: Vec<String> = {
            let state = self.state.read().unwrap_or_else(|p| p.into_inner());
            state
                .stream_priority
                .iter()
                .filter(|id| {
                    state
                        .installed
                        .get(*id)
                        .is_some_and(|r| r.enabled && r.roles.download)
                })
                .cloned()
                .collect()
        };

        if let Some((id, _)) = direct {
            ordered.retain(|other| other != id);
            ordered.insert(0, id.to_owned());
        }
        let mut verification_required = false;
        let mut failure = None;
        for ext_id in ordered {
            push_extension_log(
                &self.logs,
                "INFO",
                &ext_id,
                &format!(
                    "priority stream match start: \"{}\" — \"{}\"",
                    track.title, track.artist
                ),
            );
            match self
                .resolve_via_extension(
                    &ext_id,
                    direct
                        .filter(|(id, _)| *id == ext_id)
                        .map(|(_, native)| native),
                    track,
                    lossless,
                )
                .await
            {
                Ok(stream) => {
                    push_extension_log(
                        &self.logs,
                        "INFO",
                        &ext_id,
                        &format!("priority stream match ok: badge=\"{}\"", stream.badge),
                    );
                    if lossless
                        && !matches!(
                            stream.badge.split_whitespace().next(),
                            Some("FLAC" | "ALAC" | "Lossless")
                        )
                    {
                        failure = Some(anyhow::anyhow!("Unexpected lossless stream format"));
                        continue;
                    }
                    return Ok(Some(stream));
                }
                Err(err) => {
                    push_extension_log(
                        &self.logs,
                        "WARN",
                        &ext_id,
                        &format!("priority stream match missed: {err}"),
                    );
                    if is_verification_required_error(&err.to_string())
                        || self
                            .signed_sessions
                            .pending_verification(Some(&ext_id))
                            .is_some()
                    {
                        verification_required = true;
                    }
                    tracing::debug!(extension = %ext_id, error = %err, "extension stream attempt missed");
                    if lossless && !err.is::<NoLosslessMatch>() {
                        failure = Some(err);
                    }
                }
            }
        }
        if verification_required {
            bail!("VERIFY_REQUIRED");
        }
        if let Some(err) = failure {
            return Err(err);
        }
        Ok(None)
    }

    async fn resolve_via_extension(
        &self,
        ext_id: &str,
        direct_native_id: Option<&str>,
        track: &Track,
        lossless: bool,
    ) -> Result<ResolvedStream> {
        let (ext_label, quality_id, quality_label) = {
            let state = self.state.read().unwrap_or_else(|p| p.into_inner());
            let rec = state
                .installed
                .get(ext_id)
                .ok_or_else(|| anyhow::anyhow!("extension '{ext_id}' is not installed"))?;
            if !rec.enabled || !rec.roles.download {
                bail!("extension '{ext_id}' download/stream role is disabled");
            }
            let qid = if lossless && !rec.manifest.quality_options.is_empty() {
                let default = rec.manifest.default_quality_id();
                rec.manifest
                    .quality_options
                    .iter()
                    .filter(|q| {
                        q.kind.as_deref() == Some("lossless")
                            || q.id.to_ascii_uppercase().contains("LOSSLESS")
                            || matches!(q.id.to_ascii_uppercase().as_str(), "FLAC" | "ALAC")
                    })
                    .min_by_key(|q| {
                        if default.as_deref() == Some(q.id.as_str()) {
                            0
                        } else {
                            1
                        }
                    })
                    .map(|q| q.id.clone())
                    .ok_or_else(|| anyhow::Error::new(NoLosslessMatch))?
            } else {
                rec.selected_quality
                    .clone()
                    .or_else(|| rec.manifest.default_quality_id())
                    .unwrap_or_default()
            };
            let qlabel = rec
                .manifest
                .quality_options
                .iter()
                .find(|q| q.id == qid)
                .map(|q| q.label.clone());
            (rec.manifest.label().to_string(), qid, qlabel)
        };

        // Step 1: Resolve native_id + prepared_context via checkAvailability when needed.
        let mut resolved_native_id = direct_native_id.map(str::to_string);
        let mut prepared_context = Value::Null;

        if resolved_native_id.is_none() {
            let options = json!({
                "duration_ms": track.duration_secs.unwrap_or(0) * 1000,
                "track": {
                    "name": track.title,
                    "artists": track.artist,
                    "album_name": track.album,
                    "provider_id": track.source_tag()
                }
            });
            let (avail, _) = self
                .call_extension(
                    ext_id,
                    "checkAvailability",
                    vec![json!(""), json!(track.title), json!(track.artist), options],
                    false,
                )
                .await?;
            let is_avail = avail
                .get("available")
                .and_then(Value::as_bool)
                .unwrap_or(false);
            if !is_avail {
                if lossless && confirmed_absence(&avail) {
                    return Err(NoLosslessMatch.into());
                }
                let reason = avail
                    .get("reason")
                    .and_then(Value::as_str)
                    .unwrap_or("not available");
                bail!("extension '{ext_id}': {reason}");
            }
            resolved_native_id = avail
                .get("track_id")
                .or_else(|| avail.get("trackId"))
                .and_then(Value::as_str)
                .map(str::to_string);
            if let Some(pc) = avail.get("prepared_context") {
                prepared_context = pc.clone();
            }
        }

        let raw_native_id = resolved_native_id
            .ok_or_else(|| anyhow::anyhow!("extension '{ext_id}' returned no track_id"))?;
        let native_id = strip_provider_prefix(ext_id, &raw_native_id);

        // Step 2: Fast path — try getDownloadUrl() first.
        if let Ok((url_val, _)) = self
            .call_extension(
                ext_id,
                "getDownloadUrl",
                vec![json!(native_id), json!(quality_id)],
                false,
            )
            .await
        {
            if let Some(direct_url) = url_val.as_str().filter(|s| s.starts_with("http")) {
                return Ok(build_resolved_stream(
                    &ext_label,
                    quality_label.as_deref(),
                    direct_url.to_string(),
                    Vec::new(),
                ));
            }
            if let Some(obj) = url_val.as_object() {
                if let Some(u) = obj
                    .get("url")
                    .and_then(Value::as_str)
                    .filter(|s| s.starts_with("http"))
                {
                    let headers = obj
                        .get("headers")
                        .and_then(Value::as_object)
                        .map(|m| {
                            m.iter()
                                .filter_map(|(k, v)| v.as_str().map(|s| (k.clone(), s.to_string())))
                                .collect()
                        })
                        .unwrap_or_default();
                    return Ok(build_resolved_stream(
                        &ext_label,
                        quality_label.as_deref(),
                        u.to_string(),
                        headers,
                    ));
                }
            }
        }

        // Step 3: Stream-probe path — invoke download() with file.download() URL interception.
        let safe_name: String = format!("{ext_id}_{native_id}_{quality_id}")
            .chars()
            .map(|c| {
                if c.is_ascii_alphanumeric() || c == '_' || c == '-' {
                    c
                } else {
                    '_'
                }
            })
            .collect();
        let ext_cache_dir = self.paths.extensions_cache_dir().join(ext_id);
        let media_path = ext_cache_dir.join(format!("{safe_name}.decrypted.m4a"));
        let mut cached = media_path.clone();
        if cfg!(target_os = "android") {
            cached = media_path.with_extension("flac");
        }
        if has_valid_cached_audio(&cached, cfg!(target_os = "android")) {
            return Ok(build_resolved_stream(
                &ext_label,
                if cfg!(target_os = "android") {
                    Some("FLAC")
                } else {
                    quality_label.as_deref()
                },
                cached.to_string_lossy().into_owned(),
                Vec::new(),
            ));
        }
        let output_hint = ext_cache_dir.join(format!("{safe_name}.audio"));
        let dl_opts = json!({
            "preparedContext": prepared_context,
            "quality": quality_id
        });
        let (dl_val, intercepted) = self
            .call_extension(
                ext_id,
                "download",
                vec![
                    json!(native_id),
                    json!(quality_id),
                    json!(output_hint.to_string_lossy()),
                    Value::Null,
                    dl_opts,
                ],
                true,
            )
            .await?;

        #[cfg(target_os = "android")]
        let quality_label = match dl_val.get("audio_codec").and_then(Value::as_str) {
            Some(codec) if !codec.is_empty() => Some(codec.to_owned()),
            _ => quality_label,
        };
        let needs_flac = lossless
            || quality_label.as_deref().is_some_and(|q| {
                let q = q.to_ascii_lowercase();
                q.contains("flac") || q.contains("lossless") || q == "best"
            });
        let decryption_key_hex = dl_val
            .get("decryption_key")
            .and_then(Value::as_str)
            .filter(|s| !s.trim().is_empty())
            .or_else(|| {
                dl_val
                    .get("decryption")
                    .and_then(|d| d.get("key"))
                    .and_then(Value::as_str)
                    .filter(|s| !s.trim().is_empty())
            })
            .map(str::to_string);

        if let Some(stream) = intercepted {
            if let Some(key_hex) = decryption_key_hex {
                let key = cenc::parse_hex_key_16(&key_hex)?;
                push_extension_log(
                    &self.logs,
                    "INFO",
                    ext_id,
                    &format!("downloading encrypted stream for CENC decryption: {safe_name}"),
                );
                let mut req = self.http.get(&stream.url).timeout(Duration::from_secs(600));
                for (k, v) in &stream.headers {
                    req = req.header(k.as_str(), v.as_str());
                }
                let resp = req
                    .send()
                    .await
                    .context("download encrypted extension stream")?;
                if !resp.status().is_success() {
                    bail!(
                        "encrypted stream download returned HTTP {}",
                        resp.status().as_u16()
                    );
                }
                let bytes = crate::providers::read_response_bytes_limited(
                    resp,
                    250 * 1024 * 1024,
                    "ext-cenc",
                )
                .await?;
                let path = prepare_audio_cache(bytes, Some(key), media_path, needs_flac).await?;
                return Ok(build_resolved_stream(
                    &ext_label,
                    quality_label.as_deref(),
                    path,
                    Vec::new(),
                ));
            }
            return Ok(build_resolved_stream(
                &ext_label,
                quality_label.as_deref(),
                stream.url,
                stream.headers,
            ));
        }

        // Step 4: Local cached/remuxed file path (e.g. HLS segments joined by file.downloadSegments).
        if dl_val.get("success").and_then(Value::as_bool) == Some(true) {
            if let Some(file_path) = dl_val.get("file_path").and_then(Value::as_str) {
                if std::path::Path::new(file_path).exists() {
                    if let Some(key_hex) = decryption_key_hex {
                        let key = cenc::parse_hex_key_16(&key_hex)?;
                        let bytes = tokio::fs::read(file_path).await?;
                        let path =
                            prepare_audio_cache(bytes, Some(key), media_path, needs_flac).await?;
                        return Ok(build_resolved_stream(
                            &ext_label,
                            quality_label.as_deref(),
                            path,
                            Vec::new(),
                        ));
                    }
                    #[cfg(target_os = "android")]
                    if needs_flac {
                        let bytes = tokio::fs::read(file_path).await?;
                        if !bytes.starts_with(b"fLaC") {
                            let path = prepare_audio_cache(bytes, None, media_path, true).await?;
                            return Ok(build_resolved_stream(
                                &ext_label,
                                quality_label.as_deref(),
                                path,
                                Vec::new(),
                            ));
                        }
                    }
                    return Ok(build_resolved_stream(
                        &ext_label,
                        quality_label.as_deref(),
                        file_path.to_string(),
                        Vec::new(),
                    ));
                }
            }
        }

        if dl_val.get("error_type").and_then(Value::as_str) == Some("verification_required")
            || self
                .signed_sessions
                .pending_verification(Some(ext_id))
                .is_some()
        {
            bail!("VERIFY_REQUIRED: extension '{ext_id}' requires verification");
        }
        let err_msg = dl_val
            .get("error_message")
            .or_else(|| dl_val.get("error"))
            .and_then(Value::as_str)
            .unwrap_or("extension could not resolve stream");
        bail!("extension '{ext_id}': {err_msg}")
    }

    /// Queries enabled `lyrics` extensions in `lyrics_priority` order.
    pub async fn fetch_lyrics(
        &self,
        title: &str,
        artist: &str,
        album: &str,
        duration_secs: Option<u64>,
        track_id: Option<&str>,
    ) -> Option<LyricsState> {
        let ordered: Vec<String> = {
            let state = self.state.read().unwrap_or_else(|p| p.into_inner());
            state
                .lyrics_priority
                .iter()
                .filter(|id| {
                    state
                        .installed
                        .get(*id)
                        .is_some_and(|r| r.enabled && r.roles.lyrics)
                })
                .cloned()
                .collect()
        };

        let track_arg = json!({
            "id": track_id.unwrap_or_default(),
            "name": title,
            "title": title,
            "artists": artist,
            "album_name": album,
            "duration_ms": duration_secs.unwrap_or(0) * 1000
        });

        for ext_id in ordered {
            if let Ok((val, _)) = self
                .call_extension(&ext_id, "getLyrics", vec![track_arg.clone()], false)
                .await
            {
                if let Some(state) = parse_js_lyrics(&val) {
                    return Some(state);
                }
            }
        }
        None
    }
}

/// Strips a redundant provider prefix such as `qobuz:13112397` -> `13112397` or `tidal:622469` -> `622469`
/// so download endpoints expecting a bare provider track ID do not fail with HTTP 400.
#[derive(Debug, thiserror::Error)]
#[error("No lossless match")]
struct NoLosslessMatch;

fn confirmed_absence(response: &Value) -> bool {
    if response.get("available") != Some(&Value::Bool(false))
        || response.get("error").is_some_and(|v| !v.is_null())
    {
        return false;
    }
    let reason = response.get("reason").unwrap_or(&Value::Null);
    reason.is_null()
        || reason.as_str().is_some_and(|s| {
            let norm = s.trim().to_ascii_lowercase();
            matches!(
                norm.as_str(),
                "" | "not found"
                    | "not_found"
                    | "track not found"
                    | "no match"
                    | "no_match"
                    | "no match found"
                    | "no matching track"
                    | "no results"
                    | "no results found"
                    | "not available"
                    | "unavailable"
                    | "lossless_unavailable"
                    | "lossless unavailable"
                    | "no lossless"
            ) || (norm.contains("not found") && !norm.contains("endpoint"))
                || norm.contains("no match")
                || norm.contains("lossless unavailable")
                || norm.contains("not available in lossless")
        })
}

fn strip_provider_prefix(ext_id: &str, raw_id: &str) -> String {
    let trimmed = raw_id.trim();
    let ext_base = ext_id
        .trim()
        .to_ascii_lowercase()
        .strip_suffix("-web")
        .unwrap_or(ext_id.trim())
        .to_ascii_lowercase();
    if let Some((prefix, rest)) = trimmed.split_once(':') {
        let p = prefix.trim().to_ascii_lowercase();
        let rest_trimmed = rest.trim();
        if !rest_trimmed.is_empty() && (p == ext_base || p == ext_id.to_ascii_lowercase()) {
            return rest_trimmed.to_string();
        }
    }
    trimmed.to_string()
}

/// Returns true if an error message indicates an extension requires interactive gateway verification.
pub fn is_verification_required_error(msg: &str) -> bool {
    let lower = msg.to_ascii_lowercase();
    lower.contains("verify_required")
        || lower.contains("verification_required")
        || lower.contains("verification required")
        || lower.contains("needsverification")
}

fn now_unix_iso() -> String {
    let secs = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0);
    format!("{secs}")
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Write;
    use zip::write::SimpleFileOptions;
    use zip::ZipWriter;

    fn build_synthetic_sflx(manifest_json: &str, index_js: &str) -> Vec<u8> {
        let mut buf = std::io::Cursor::new(Vec::new());
        {
            let mut zip = ZipWriter::new(&mut buf);
            let opts = SimpleFileOptions::default();
            zip.start_file("manifest.json", opts).unwrap();
            zip.write_all(manifest_json.as_bytes()).unwrap();
            zip.start_file("index.js", opts).unwrap();
            zip.write_all(index_js.as_bytes()).unwrap();
            zip.finish().unwrap();
        }
        buf.into_inner()
    }

    fn test_paths(label: &str) -> CorePaths {
        let base =
            std::env::temp_dir().join(format!("sonata_ext_test_{label}_{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&base);
        CorePaths::for_app_roots(base.join("cfg"), base.join("cache"))
    }

    #[tokio::test]
    async fn synthetic_sflx_search_stream_intercept_and_lyrics() {
        let manifest = r#"{
            "name": "test-provider",
            "displayName": "Test Provider",
            "version": "1.0.0",
            "description": "Synthetic test extension",
            "type": ["metadata_provider", "download_provider", "lyrics_provider"],
            "permissions": { "network": ["stream.example.com"], "storage": true, "file": true },
            "qualityOptions": [
                { "id": "FLAC", "label": "Lossless FLAC", "description": "Test FLAC" }
            ],
            "searchBehavior": { "enabled": true, "placeholder": "Search Test..." },
            "settings": [
                { "key": "api_key", "label": "API Key", "type": "string", "secret": true }
            ]
        }"#;

        let script = r#"
            function initialize(cfg) {
                storage.set("initialized", "yes");
                return true;
            }
            function customSearch(query, opts) {
                return [{
                    id: "test-track-1",
                    name: "Test Song " + query,
                    artists: "Test Artist",
                    album_name: "Test Album",
                    duration_ms: 185000,
                    item_type: "track"
                }];
            }
            function checkAvailability(isrc, name, artist, opts) {
                if (name === "missing") return { available: false, reason: "No match" };
                if (name === "timeout") return { available: false, reason: "Network timeout" };
                if (name === "broken") return {};
                return { available: true, track_id: "test-track-1" };
            }
            function download(trackId, quality, outPath, onProgress, opts) {
                var r = file.download("https://stream.example.com/audio/" + trackId + ".flac", outPath, {
                    headers: { "X-Test-Header": "ok" }
                });
                return { success: !!(r && r.success), file_path: outPath };
            }
            function getLyrics(track) {
                return { syncedLyrics: "[00:01.00]Hello test line\n[00:05.00]Second line" };
            }
            registerExtension({
                initialize: initialize,
                customSearch: customSearch,
                checkAvailability: checkAvailability,
                download: download,
                getLyrics: getLyrics
            });
        "#;

        let paths = test_paths("full_flow");
        let mgr = ExtensionManager::new(paths.clone(), crate::providers::build_http_client());
        let bytes = build_synthetic_sflx(manifest, script);
        let view = mgr.install_from_sflx_bytes(&bytes).expect("install sflx");
        assert_eq!(view.id, "test-provider");
        assert!(view.roles.metadata && view.roles.download && view.roles.lyrics);

        // Search
        let res = mgr
            .search("test-provider", "alpha", None, 10)
            .await
            .expect("search");
        assert_eq!(res.tracks.len(), 1);
        assert_eq!(res.tracks[0].id, "ext:test-provider:test-track-1");
        assert_eq!(res.tracks[0].title, "Test Song alpha");
        assert_eq!(res.tracks[0].duration_secs, Some(185));

        let mut lookup = res.tracks[0].clone();
        lookup.id = "yt-video-id".into();
        lookup.title = "missing".into();
        assert!(mgr
            .resolve_lossless_stream_for_track(&lookup)
            .await
            .unwrap()
            .is_none());
        for title in ["timeout", "broken"] {
            lookup.title = title.into();
            assert!(mgr
                .resolve_lossless_stream_for_track(&lookup)
                .await
                .is_err());
        }
        lookup.title = "found".into();
        assert!(mgr
            .resolve_lossless_stream_for_track(&lookup)
            .await
            .unwrap()
            .is_some());

        // Direct stream URL interception
        let stream = mgr
            .resolve_stream_for_track(&res.tracks[0])
            .await
            .expect("resolve")
            .expect("stream present");
        assert_eq!(
            stream.url,
            "https://stream.example.com/audio/test-track-1.flac"
        );
        assert!(stream.badge.contains("Test Provider"));
        assert!(stream
            .headers
            .iter()
            .any(|(k, v)| k == "X-Test-Header" && v == "ok"));

        // Lyrics
        let lyrics = mgr
            .fetch_lyrics(
                "Test Song alpha",
                "Test Artist",
                "Test Album",
                Some(185),
                None,
            )
            .await
            .expect("lyrics present");
        match lyrics {
            LyricsState::Synced(lines) => {
                assert_eq!(lines.len(), 2);
                assert_eq!(lines[0].text, "Hello test line");
            }
            other => panic!("expected synced lyrics, got {other:?}"),
        }

        // Role disablement blocks lyrics
        mgr.update_config(
            "test-provider",
            true,
            ExtensionRoleConfig {
                metadata: true,
                download: true,
                lyrics: false,
                enrichment: true,
                url_handler: false,
            },
            Some("FLAC".to_string()),
            HashMap::from([("api_key".to_string(), json!("test-token-1"))]),
        )
        .expect("update config");
        let snap = mgr.snapshot();
        assert_eq!(snap.installed[0].populated_secret_keys, vec!["api_key"]);
        assert!(!snap.installed[0].settings.contains_key("api_key"));
        assert!(mgr
            .fetch_lyrics(
                "Test Song alpha",
                "Test Artist",
                "Test Album",
                Some(185),
                None
            )
            .await
            .is_none());

        // Uninstall cleans up
        mgr.uninstall("test-provider").expect("uninstall");
        assert!(mgr.snapshot().installed.is_empty());
        let _ = std::fs::remove_dir_all(paths.config_dir.parent().unwrap());
    }

    #[tokio::test]
    async fn network_guard_blocks_undeclared_hosts_and_sha256_mismatch_fails() {
        let manifest = r#"{
            "name": "guarded-ext",
            "displayName": "Guarded",
            "version": "1.0.0",
            "type": ["download_provider"],
            "permissions": { "network": ["allowed.example.com"], "file": true }
        }"#;
        let script = r#"
            function download(id, q, out) {
                var r = file.download("https://blocked.example.net/track.flac", out, {});
                return { success: !!(r && r.success), error: r && r.error };
            }
            registerExtension({ download: download });
        "#;
        let paths = test_paths("guard");
        let bytes = build_synthetic_sflx(manifest, script);

        // Wrong SHA-256 rejected
        let bad_sha = install_from_sflx_bytes(&paths, &bytes, Some("0000000000000000"));
        assert!(bad_sha.is_err());

        let mgr = ExtensionManager::new(paths.clone(), crate::providers::build_http_client());
        mgr.install_from_sflx_bytes(&bytes).expect("install");

        let track = Track {
            id: "ext:guarded-ext:track-1".to_string(),
            title: "Test".to_string(),
            artist: "Test Artist".to_string(),
            album: String::new(),
            duration_secs: Some(120),
            thumbnail_url: None,
            source: crate::providers::ProviderSource::YouTubeMusic,
            audio_badge: None,
            set_video_id: None,
            liked: false,
            album_id: None,
            is_explicit: false,
        };
        let err = mgr.resolve_stream_for_track(&track).await.unwrap_err();
        assert!(
            err.to_string().contains("network access denied"),
            "unexpected error: {err}"
        );
        let _ = std::fs::remove_dir_all(paths.config_dir.parent().unwrap());
    }
}
