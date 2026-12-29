//! Sandboxed synchronous JavaScript runtime (`boa_engine`) implementing the extension host API.
//!
//! 1. **Host API**: Binds network, file, storage, logging, and signed-session functions.
//! 2. **Execution**: Bridges synchronous JavaScript to cancellable host runtime operations.

pub mod network_guard;

use crate::extensions::manifest::{ExtensionManifest, SignedSessionConfig};
use crate::extensions::runtime::network_guard::NetworkGuard;
use crate::extensions::signed_session::SignedSessionManager;
use crate::providers::read_response_bytes_limited;
use crate::redaction::sensitive_text as redact_secrets;
use anyhow::{bail, Context as AnyhowContext, Result};
use base64::Engine as _;
use boa_engine::object::ObjectInitializer;
use boa_engine::property::Attribute;
use boa_engine::{
    js_string, Context, JsArgs, JsError, JsNativeError, JsObject, JsValue, NativeFunction, Source,
};
use hmac::{Hmac, Mac};
use reqwest::Client;
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::collections::HashMap;
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

const MAX_HTTP_RESPONSE_BYTES: usize = 16 * 1024 * 1024;
const MAX_DOWNLOAD_FILE_BYTES: usize = 250 * 1024 * 1024;
const MAX_JS_LOOP_ITERATIONS: u64 = 5_000_000;
const MAX_JS_RECURSION_DEPTH: usize = 512;

/// Platform-provided bridge for operations forbidden inside `sonata-core` (such as `ffmpeg` remuxing).
pub trait ExtensionHostBridge: Send + Sync {
    /// Remuxes or converts a local audio file (e.g. joined HLS segments -> `.m4a`/`.opus`) without remote URLs.
    fn ffmpeg_convert(&self, input: &Path, output: &Path, codec: Option<&str>) -> Result<()>;
}

/// Captured direct stream URL intercepted when an extension calls `file.download(url, ...)` in stream-probe mode.
#[derive(Debug, Clone)]
pub struct InterceptedStream {
    pub url: String,
    pub headers: Vec<(String, String)>,
}

/// Execution context shared with host callbacks inside a single JS invocation.
#[derive(Clone)]
pub struct RuntimeEnv {
    pub ext_id: String,
    pub http: Client,
    pub guard: NetworkGuard,
    pub storage: Arc<Mutex<HashMap<String, String>>>,
    pub storage_dirty: Arc<AtomicBool>,
    pub cache_dir: PathBuf,
    pub cancelled: Arc<AtomicBool>,
    pub stream_probe_mode: bool,
    pub intercepted_stream: Arc<Mutex<Option<InterceptedStream>>>,
    pub host_bridge: Option<Arc<dyn ExtensionHostBridge>>,
    pub signed_session: Option<(SignedSessionConfig, Arc<SignedSessionManager>)>,
    pub cookie_jar: Arc<Mutex<HashMap<String, String>>>,
    pub log_sink: crate::extensions::ExtensionLogSink,
    pub tokio_handle: tokio::runtime::Handle,
    pub timeout: Duration,
}

impl RuntimeEnv {
    /// Resolves a JS-supplied path strictly inside `self.cache_dir`, rejecting traversal.
    fn confine_cache_path(&self, raw: &str) -> Result<PathBuf> {
        fs::create_dir_all(&self.cache_dir)?;
        let raw_path = Path::new(raw);
        let file_name = raw_path
            .file_name()
            .and_then(|n| n.to_str())
            .filter(|n| {
                !n.is_empty() && *n != "." && *n != ".." && !n.contains('/') && !n.contains('\\')
            })
            .ok_or_else(|| anyhow::anyhow!("invalid sandbox file path: {raw}"))?;
        Ok(self.cache_dir.join(file_name))
    }
}

fn run_async_on_handle<F, T>(handle: &tokio::runtime::Handle, fut: F) -> Result<T>
where
    F: std::future::Future<Output = Result<T>> + Send + 'static,
    T: Send + 'static,
{
    let (tx, rx) = tokio::sync::oneshot::channel();
    handle.spawn(async move {
        let _ = tx.send(fut.await);
    });
    rx.blocking_recv()
        .map_err(|_| anyhow::anyhow!("async runtime task cancelled"))?
}

/// Per-invocation swappable `RuntimeEnv` cell paired with invocation start instant.
type ActiveEnvSlot = Arc<Mutex<Option<(RuntimeEnv, std::time::Instant)>>>;

struct ActiveEnvGuard(ActiveEnvSlot);

impl Drop for ActiveEnvGuard {
    fn drop(&mut self) {
        *self.0.lock().unwrap_or_else(|p| p.into_inner()) = None;
    }
}

fn current_env(slot: &ActiveEnvSlot) -> boa_engine::JsResult<(RuntimeEnv, std::time::Instant)> {
    slot.lock()
        .unwrap_or_else(|p| p.into_inner())
        .clone()
        .ok_or_else(|| {
            JsNativeError::error()
                .with_message("extension runtime env inactive")
                .into()
        })
}

const WARM_WORKER_IDLE_TIMEOUT: Duration = Duration::from_secs(60);

struct WorkerCommand {
    method: String,
    args: Vec<Value>,
    env: RuntimeEnv,
    reply: tokio::sync::oneshot::Sender<Result<Value>>,
}

struct WarmWorkerHandle {
    script_hash: [u8; 32],
    config_hash: [u8; 32],
    has_signed_session: bool,
    tx: std::sync::mpsc::SyncSender<WorkerCommand>,
}

/// Pool of warm per-extension `boa_engine` worker threads keyed by `ext_id`.
///
/// Reuses the initialized JS context across calls when script, config, and signed-session
/// fingerprints match. Each invocation swaps in a fresh `RuntimeEnv` via `ActiveEnvSlot`
/// (cleared immediately on return via drop guard), so storage/logs/cookie_jar/cancelled/timeout
/// remain strictly scoped per call. Idle workers exit automatically after 60s.
#[derive(Default)]
pub struct WarmExtensionPool {
    workers: Mutex<HashMap<String, WarmWorkerHandle>>,
}

fn fingerprint_bytes(bytes: &[u8]) -> [u8; 32] {
    Sha256::digest(bytes).into()
}

fn fingerprint_config(cfg: &HashMap<String, Value>) -> [u8; 32] {
    let mut pairs: Vec<(&String, &Value)> = cfg.iter().collect();
    pairs.sort_by_key(|(k, _)| *k);
    let mut h = Sha256::new();
    for (k, v) in pairs {
        h.update(k.as_bytes());
        h.update(b"=");
        h.update(v.to_string().as_bytes());
        h.update(b"\n");
    }
    h.finalize().into()
}

fn init_warm_context(
    script_source: &str,
    manifest: &ExtensionManifest,
    effective_config: &HashMap<String, Value>,
    has_signed_session: bool,
    env_slot: ActiveEnvSlot,
    init_env: RuntimeEnv,
) -> Result<(Context, JsObject)> {
    let mut ctx = boa_engine::Context::builder()
        .module_loader(std::rc::Rc::new(boa_engine::module::IdleModuleLoader))
        .build()
        .map_err(|e| anyhow::anyhow!("init JS context: {}", format_js_error(&e)))?;
    ctx.runtime_limits_mut()
        .set_loop_iteration_limit(MAX_JS_LOOP_ITERATIONS);
    ctx.runtime_limits_mut()
        .set_recursion_limit(MAX_JS_RECURSION_DEPTH);

    *env_slot.lock().unwrap_or_else(|p| p.into_inner()) =
        Some((init_env, std::time::Instant::now()));
    let _guard = ActiveEnvGuard(env_slot.clone());

    install_polyfills(&mut ctx)?;
    install_host_globals_slot(&mut ctx, env_slot, has_signed_session)?;

    ctx.eval(Source::from_bytes(script_source.as_bytes()))
        .map_err(|e| {
            anyhow::anyhow!(
                "extension '{}' load error: {}",
                manifest.name,
                format_js_error(&e)
            )
        })?;

    let ext_val = ctx
        .global_object()
        .get(js_string!("__sonata_ext"), &mut ctx)
        .map_err(|e| anyhow::anyhow!("read registered extension: {}", format_js_error(&e)))?;
    let ext_obj = ext_val.as_object().ok_or_else(|| {
        anyhow::anyhow!(
            "extension '{}' did not call registerExtension(...)",
            manifest.name
        )
    })?;

    let config_json = Value::Object(
        effective_config
            .iter()
            .map(|(k, v)| (k.clone(), v.clone()))
            .collect(),
    );
    if let Ok(init_val) = ext_obj.get(js_string!("initialize"), &mut ctx) {
        if let Some(init_fn) = init_val.as_callable() {
            let cfg_js = JsValue::from_json(&config_json, &mut ctx)
                .map_err(|e| anyhow::anyhow!("encode config JSON: {}", format_js_error(&e)))?;
            let _ = init_fn
                .call(&ext_obj.clone().into(), &[cfg_js], &mut ctx)
                .map_err(|e| {
                    anyhow::anyhow!(
                        "extension '{}' initialize() failed: {}",
                        manifest.name,
                        format_js_error(&e)
                    )
                })?;
        }
    }
    Ok((ctx, ext_obj))
}

fn call_on_initialized_context(
    ctx: &mut Context,
    ext_obj: &JsObject,
    manifest_name: &str,
    env_slot: &ActiveEnvSlot,
    method: &str,
    args: Vec<Value>,
    env: RuntimeEnv,
) -> Result<Value> {
    *env_slot.lock().unwrap_or_else(|p| p.into_inner()) = Some((env, std::time::Instant::now()));
    let _guard = ActiveEnvGuard(env_slot.clone());

    let target_fn = ext_obj
        .get(js_string!(method), ctx)
        .ok()
        .and_then(|v| v.as_callable())
        .or_else(|| {
            ctx.global_object()
                .get(js_string!(method), ctx)
                .ok()
                .and_then(|v| v.as_callable())
        })
        .ok_or_else(|| anyhow::anyhow!("extension '{manifest_name}' does not export '{method}'"))?;

    let mut js_args = Vec::with_capacity(args.len());
    for arg in &args {
        let js_arg = JsValue::from_json(arg, ctx)
            .map_err(|e| anyhow::anyhow!("encode arg JSON: {}", format_js_error(&e)))?;
        js_args.push(js_arg);
    }

    let result = target_fn
        .call(&ext_obj.clone().into(), &js_args, ctx)
        .map_err(|e| {
            anyhow::anyhow!(
                "extension '{manifest_name}' {method}() failed: {}",
                format_js_error(&e)
            )
        })?;

    if result.is_undefined() || result.is_null() {
        return Ok(Value::Null);
    }
    let json_val = result
        .to_json(ctx)
        .map_err(|e| anyhow::anyhow!("decode JS return value: {}", format_js_error(&e)))?
        .unwrap_or(Value::Null);
    Ok(json_val)
}

/// Parameters for a single invocation executed on [`WarmExtensionPool`].
pub struct WarmInvokeRequest<'a> {
    pub ext_id: &'a str,
    pub script: String,
    pub manifest: ExtensionManifest,
    pub effective_config: HashMap<String, Value>,
    pub method: String,
    pub args: Vec<Value>,
    pub env: RuntimeEnv,
}

impl WarmExtensionPool {
    pub fn new() -> Self {
        Self::default()
    }

    /// Drops any warm worker cached for `ext_id` (called on uninstall or config change).
    pub fn evict(&self, ext_id: &str) {
        self.workers
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .remove(ext_id);
    }

    /// Invokes `method` on a warm per-extension JS context when available and fingerprints match,
    /// spawning and caching a new worker thread otherwise. Falls back cleanly on panic/disconnect.
    pub async fn invoke(&self, req: WarmInvokeRequest<'_>) -> Result<Value> {
        let WarmInvokeRequest {
            ext_id,
            script,
            manifest,
            effective_config,
            method,
            args,
            env,
        } = req;
        let script_hash = fingerprint_bytes(script.as_bytes());
        let config_hash = fingerprint_config(&effective_config);
        let has_signed_session = env.signed_session.is_some();

        let existing = {
            let mut map = self.workers.lock().unwrap_or_else(|p| p.into_inner());
            match map.remove(ext_id) {
                Some(handle)
                    if handle.script_hash == script_hash
                        && handle.config_hash == config_hash
                        && handle.has_signed_session == has_signed_session =>
                {
                    Some(handle)
                }
                _ => None,
            }
        };

        let (handle, rx, reused) = if let Some(handle) = existing {
            let (reply, rx) = tokio::sync::oneshot::channel();
            let cmd = WorkerCommand {
                method: method.clone(),
                args: args.clone(),
                env: env.clone(),
                reply,
            };
            if handle.tx.try_send(cmd).is_ok() {
                (handle, rx, true)
            } else {
                self.spawn_worker(
                    script,
                    script_hash,
                    manifest,
                    effective_config,
                    config_hash,
                    has_signed_session,
                    method,
                    args,
                    env,
                )?
            }
        } else {
            self.spawn_worker(
                script,
                script_hash,
                manifest,
                effective_config,
                config_hash,
                has_signed_session,
                method,
                args,
                env,
            )?
        };

        let res = rx.await;
        match res {
            Ok(Ok(val)) => {
                let mut map = self.workers.lock().unwrap_or_else(|p| p.into_inner());
                map.entry(ext_id.to_string()).or_insert(handle);
                Ok(val)
            }
            Ok(Err(err)) => {
                // Keep warm worker alive for normal JS errors only if it came back cleanly;
                // drop if initialization failed on a fresh worker.
                if reused {
                    let mut map = self.workers.lock().unwrap_or_else(|p| p.into_inner());
                    map.entry(ext_id.to_string()).or_insert(handle);
                }
                Err(err)
            }
            Err(_) => {
                // Worker exited/panicked; do not return handle to pool.
                bail!("extension worker thread channel closed")
            }
        }
    }

    #[allow(clippy::too_many_arguments)]
    fn spawn_worker(
        &self,
        script: String,
        script_hash: [u8; 32],
        manifest: ExtensionManifest,
        effective_config: HashMap<String, Value>,
        config_hash: [u8; 32],
        has_signed_session: bool,
        first_method: String,
        first_args: Vec<Value>,
        first_env: RuntimeEnv,
    ) -> Result<(
        WarmWorkerHandle,
        tokio::sync::oneshot::Receiver<Result<Value>>,
        bool,
    )> {
        let (cmd_tx, cmd_rx) = std::sync::mpsc::sync_channel::<WorkerCommand>(1);
        let (first_reply, first_rx) = tokio::sync::oneshot::channel();
        let manifest_name = manifest.name.clone();

        std::thread::Builder::new()
            .name("sonata-ext".to_string())
            .stack_size(8 * 1024 * 1024)
            .spawn(move || {
                let env_slot: ActiveEnvSlot = Arc::new(Mutex::new(None));
                let init = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                    init_warm_context(
                        &script,
                        &manifest,
                        &effective_config,
                        has_signed_session,
                        env_slot.clone(),
                        first_env.clone(),
                    )
                }));
                let (mut ctx, ext_obj) = match init {
                    Ok(Ok(pair)) => pair,
                    Ok(Err(err)) => {
                        let _ = first_reply.send(Err(err));
                        return;
                    }
                    Err(payload) => {
                        let _ = first_reply.send(Err(panic_payload_error(payload)));
                        return;
                    }
                };

                let first_res = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                    call_on_initialized_context(
                        &mut ctx,
                        &ext_obj,
                        &manifest_name,
                        &env_slot,
                        &first_method,
                        first_args,
                        first_env,
                    )
                }));
                match first_res {
                    Ok(out) => {
                        let _ = first_reply.send(out);
                    }
                    Err(payload) => {
                        let _ = first_reply.send(Err(panic_payload_error(payload)));
                        return;
                    }
                }

                while let Ok(cmd) = cmd_rx.recv_timeout(WARM_WORKER_IDLE_TIMEOUT) {
                    let res = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                        call_on_initialized_context(
                            &mut ctx,
                            &ext_obj,
                            &manifest_name,
                            &env_slot,
                            &cmd.method,
                            cmd.args,
                            cmd.env,
                        )
                    }));
                    match res {
                        Ok(out) => {
                            let _ = cmd.reply.send(out);
                        }
                        Err(payload) => {
                            let _ = cmd.reply.send(Err(panic_payload_error(payload)));
                            return;
                        }
                    }
                }
            })
            .map_err(|err| anyhow::anyhow!("spawn extension JS worker thread: {err}"))?;

        Ok((
            WarmWorkerHandle {
                script_hash,
                config_hash,
                has_signed_session,
                tx: cmd_tx,
            },
            first_rx,
            false,
        ))
    }
}

fn panic_payload_error(payload: Box<dyn std::any::Any + Send>) -> anyhow::Error {
    let msg = if let Some(s) = payload.downcast_ref::<&str>() {
        (*s).to_string()
    } else if let Some(s) = payload.downcast_ref::<String>() {
        s.clone()
    } else {
        "unknown panic payload".to_string()
    };
    anyhow::anyhow!("extension worker thread panicked: {msg}")
}

/// Runs a single exported extension method in a fresh sandboxed `boa_engine::Context`.
///
/// Must be called from a blocking thread with `env.tokio_handle` pointing at the active Tokio runtime.
pub fn invoke_extension_method(
    script_source: &str,
    manifest: &ExtensionManifest,
    effective_config: &HashMap<String, Value>,
    method: &str,
    args: Vec<Value>,
    env: RuntimeEnv,
) -> Result<Value> {
    let env_slot: ActiveEnvSlot = Arc::new(Mutex::new(None));
    let (mut ctx, ext_obj) = init_warm_context(
        script_source,
        manifest,
        effective_config,
        env.signed_session.is_some(),
        env_slot.clone(),
        env.clone(),
    )?;
    call_on_initialized_context(
        &mut ctx,
        &ext_obj,
        &manifest.name,
        &env_slot,
        method,
        args,
        env,
    )
}

fn format_js_error(err: &JsError) -> String {
    redact_secrets(&err.to_string())
}

fn install_polyfills(ctx: &mut Context) -> Result<()> {
    const POLYFILLS: &str = r#"
(function(g) {
  g.__sonata_ext = null;
  g.gobackend = g.gobackend || {};
  g.registerExtension = function(ext) {
    g.__sonata_ext = ext;
  };
  g.console = {
    log: function() { if (g.log) g.log.info.apply(g.log, arguments); },
    info: function() { if (g.log) g.log.info.apply(g.log, arguments); },
    warn: function() { if (g.log) g.log.warn.apply(g.log, arguments); },
    error: function() { if (g.log) g.log.error.apply(g.log, arguments); },
    debug: function() { if (g.log) g.log.debug.apply(g.log, arguments); }
  };
  g.btoa = function(str) { return g.utils.base64Encode(String(str)); };
  g.atob = function(str) { return g.utils.base64Decode(String(str)); };

  function URLSearchParams(init) {
    this._pairs = [];
    if (typeof init === "string") {
      var q = init.charAt(0) === "?" ? init.slice(1) : init;
      if (q) {
        var parts = q.split("&");
        for (var i = 0; i < parts.length; i++) {
          if (!parts[i]) continue;
          var eq = parts[i].indexOf("=");
          var k = eq === -1 ? parts[i] : parts[i].slice(0, eq);
          var v = eq === -1 ? "" : parts[i].slice(eq + 1);
          this._pairs.push([decodeURIComponent(k.replace(/\+/g, " ")), decodeURIComponent(v.replace(/\+/g, " "))]);
        }
      }
    } else if (init && typeof init === "object") {
      var keys = Object.keys(init);
      for (var j = 0; j < keys.length; j++) {
        this._pairs.push([keys[j], String(init[keys[j]])]);
      }
    }
  }
  URLSearchParams.prototype.get = function(name) {
    for (var i = 0; i < this._pairs.length; i++) {
      if (this._pairs[i][0] === name) return this._pairs[i][1];
    }
    return null;
  };
  URLSearchParams.prototype.set = function(name, value) {
    var found = false;
    var next = [];
    for (var i = 0; i < this._pairs.length; i++) {
      if (this._pairs[i][0] === name) {
        if (!found) { next.push([name, String(value)]); found = true; }
      } else {
        next.push(this._pairs[i]);
      }
    }
    if (!found) next.push([name, String(value)]);
    this._pairs = next;
  };
  URLSearchParams.prototype.append = function(name, value) {
    this._pairs.push([String(name), String(value)]);
  };
  URLSearchParams.prototype.delete = function(name) {
    this._pairs = this._pairs.filter(function(p) { return p[0] !== name; });
  };
  URLSearchParams.prototype.has = function(name) {
    return this.get(name) !== null;
  };
  URLSearchParams.prototype.toString = function() {
    return this._pairs.map(function(p) {
      return encodeURIComponent(p[0]) + "=" + encodeURIComponent(p[1]);
    }).join("&");
  };
  g.URLSearchParams = URLSearchParams;

  function URL(input, base) {
    var raw = String(input || "").trim();
    if (base && !/^[a-zA-Z][a-zA-Z0-9+.-]*:/.test(raw)) {
      var b = new URL(String(base));
      if (raw.indexOf("//") === 0) {
        raw = b.protocol + raw;
      } else if (raw.charAt(0) === "/") {
        raw = b.origin + raw;
      } else {
        var dir = b.pathname.replace(/[^/]*$/, "");
        raw = b.origin + dir + raw;
      }
    }
    var m = /^([a-zA-Z][a-zA-Z0-9+.-]*:)\/\/([^/?#]*)([^?#]*)(\?[^#]*)?(#.*)?$/.exec(raw);
    if (!m) throw new TypeError("Invalid URL: " + raw);
    this.protocol = m[1].toLowerCase();
    this.host = m[2];
    var colon = this.host.lastIndexOf(":");
    if (colon !== -1 && this.host.indexOf("]") < colon) {
      this.hostname = this.host.slice(0, colon);
      this.port = this.host.slice(colon + 1);
    } else {
      this.hostname = this.host;
      this.port = "";
    }
    this.origin = this.protocol + "//" + this.host;
    this.pathname = m[3] || "/";
    this.search = m[4] || "";
    this.hash = m[5] || "";
    this.searchParams = new URLSearchParams(this.search);
    this.href = this.toString();
  }
  URL.prototype.toString = function() {
    var q = this.searchParams ? this.searchParams.toString() : "";
    var search = q ? "?" + q : (this.search || "");
    return this.origin + this.pathname + search + (this.hash || "");
  };
  g.URL = URL;
})(globalThis);
"#;
    ctx.eval(Source::from_bytes(POLYFILLS.as_bytes()))
        .map_err(|e| anyhow::anyhow!("install JS polyfills: {}", format_js_error(&e)))?;
    Ok(())
}

fn install_host_globals_slot(
    ctx: &mut Context,
    env_slot: ActiveEnvSlot,
    has_signed_session: bool,
) -> Result<()> {
    let global = ctx.global_object();

    let log_obj = build_log_object(ctx, env_slot.clone());
    global
        .set(js_string!("log"), log_obj, false, ctx)
        .map_err(|e| anyhow::anyhow!("bind log: {}", format_js_error(&e)))?;

    let storage_obj = build_storage_object(ctx, env_slot.clone());
    global
        .set(js_string!("storage"), storage_obj, false, ctx)
        .map_err(|e| anyhow::anyhow!("bind storage: {}", format_js_error(&e)))?;

    let http_obj = build_http_object(ctx, env_slot.clone());
    global
        .set(js_string!("http"), http_obj, false, ctx)
        .map_err(|e| anyhow::anyhow!("bind http: {}", format_js_error(&e)))?;

    let utils_obj = build_utils_object(ctx, env_slot.clone());
    global
        .set(js_string!("utils"), utils_obj, false, ctx)
        .map_err(|e| anyhow::anyhow!("bind utils: {}", format_js_error(&e)))?;

    let matching_obj = build_matching_object(ctx);
    global
        .set(js_string!("matching"), matching_obj, false, ctx)
        .map_err(|e| anyhow::anyhow!("bind matching: {}", format_js_error(&e)))?;

    let file_obj = build_file_object(ctx, env_slot.clone());
    global
        .set(js_string!("file"), file_obj, false, ctx)
        .map_err(|e| anyhow::anyhow!("bind file: {}", format_js_error(&e)))?;

    if has_signed_session {
        let session_obj = build_session_object(ctx, env_slot.clone());
        global
            .set(js_string!("session"), session_obj, false, ctx)
            .map_err(|e| anyhow::anyhow!("bind session: {}", format_js_error(&e)))?;
    }

    let ffmpeg_obj = build_ffmpeg_object(ctx, env_slot);
    global
        .set(js_string!("ffmpeg"), ffmpeg_obj, false, ctx)
        .map_err(|e| anyhow::anyhow!("bind ffmpeg: {}", format_js_error(&e)))?;

    // Polyfill fetch(), credentials, TextEncoder/TextDecoder using host globals.
    const HOST_SHIMS: &str = r#"
(function(g) {
  if (typeof g.fetch !== "function" && g.http && typeof g.http.request === "function") {
    g.fetch = function(url, opts) {
      opts = opts || {};
      var res = g.http.request({
        url: String(url || ""),
        method: String(opts.method || "GET").toUpperCase(),
        headers: opts.headers || {},
        body: opts.body !== undefined ? opts.body : null
      });
      var status = Number(res && (res.statusCode || res.status) || 0);
      var bodyStr = String((res && res.body) || "");
      return {
        ok: status >= 200 && status < 300,
        status: status,
        statusText: (res && res.error) ? String(res.error) : (status >= 200 && status < 300 ? "OK" : "Error"),
        url: String((res && res.url) || url || ""),
        headers: (res && res.headers) || {},
        error: res && res.error,
        text: function() { return bodyStr; },
        json: function() { try { return JSON.parse(bodyStr); } catch (_) { return undefined; } }
      };
    };
  }
  if (typeof g.credentials !== "object" && g.storage) {
    g.credentials = {
      get: function(k, fb) { return g.storage.get("__cred__:" + String(k), fb); },
      store: function(k, v) { return { success: !!g.storage.set("__cred__:" + String(k), v) }; },
      remove: function(k) { return !!g.storage.remove("__cred__:" + String(k)); },
      has: function(k) { var v = g.storage.get("__cred__:" + String(k), null); return v !== null && v !== undefined; }
    };
  }
  if (typeof g.TextEncoder !== "function") {
    g.TextEncoder = function() {
      this.encoding = "utf-8";
      this.encode = function(str) {
        var s = unescape(encodeURIComponent(String(str || "")));
        var arr = new Uint8Array(s.length);
        for (var i = 0; i < s.length; i++) arr[i] = s.charCodeAt(i);
        return arr;
      };
    };
  }
  if (typeof g.TextDecoder !== "function") {
    g.TextDecoder = function(enc) {
      this.encoding = enc || "utf-8";
      this.decode = function(bytes) {
        if (typeof bytes === "string") return bytes;
        if (!bytes || !bytes.length) return "";
        var s = "";
        for (var i = 0; i < bytes.length; i++) s += String.fromCharCode(bytes[i] & 255);
        try { return decodeURIComponent(escape(s)); } catch (_) { return s; }
      };
    };
  }
})(globalThis);
"#;
    ctx.eval(Source::from_bytes(HOST_SHIMS.as_bytes()))
        .map_err(|e| anyhow::anyhow!("install JS host shims: {}", format_js_error(&e)))?;

    Ok(())
}

fn format_js_args(args: &[JsValue], ctx: &mut Context) -> String {
    let mut parts = Vec::with_capacity(args.len());
    for a in args {
        let s = a
            .to_string(ctx)
            .map(|js| js.to_std_string_escaped())
            .unwrap_or_else(|_| "<unprintable>".to_string());
        parts.push(s);
    }
    redact_secrets(&parts.join(" "))
}

fn build_log_object(ctx: &mut Context, env_slot: ActiveEnvSlot) -> JsObject {
    let slot_info = env_slot.clone();
    let slot_warn = env_slot.clone();
    let slot_err = env_slot.clone();
    let slot_dbg = env_slot;

    // SAFETY: NativeFunction::from_closure captures only Arc/Mutex (no boa_gc Trace roots).
    let info_fn = unsafe {
        NativeFunction::from_closure(move |_this, args, ctx| {
            let (env, _) = current_env(&slot_info)?;
            let msg = format_js_args(args, ctx);
            tracing::info!(extension = %env.ext_id, "{msg}");
            crate::extensions::push_extension_log(&env.log_sink, "INFO", &env.ext_id, &msg);
            Ok(JsValue::undefined())
        })
    };
    // SAFETY: Captures only Arc/Mutex (no GC handles).
    let warn_fn = unsafe {
        NativeFunction::from_closure(move |_this, args, ctx| {
            let (env, _) = current_env(&slot_warn)?;
            let msg = format_js_args(args, ctx);
            tracing::warn!(extension = %env.ext_id, "{msg}");
            crate::extensions::push_extension_log(&env.log_sink, "WARN", &env.ext_id, &msg);
            Ok(JsValue::undefined())
        })
    };
    // SAFETY: Captures only Arc/Mutex (no GC handles).
    let error_fn = unsafe {
        NativeFunction::from_closure(move |_this, args, ctx| {
            let (env, _) = current_env(&slot_err)?;
            let msg = format_js_args(args, ctx);
            tracing::error!(extension = %env.ext_id, "{msg}");
            crate::extensions::push_extension_log(&env.log_sink, "ERROR", &env.ext_id, &msg);
            Ok(JsValue::undefined())
        })
    };
    // SAFETY: Captures only Arc/Mutex (no GC handles).
    let debug_fn = unsafe {
        NativeFunction::from_closure(move |_this, args, ctx| {
            let (env, _) = current_env(&slot_dbg)?;
            let msg = format_js_args(args, ctx);
            tracing::debug!(extension = %env.ext_id, "{msg}");
            crate::extensions::push_extension_log(&env.log_sink, "DEBUG", &env.ext_id, &msg);
            Ok(JsValue::undefined())
        })
    };

    ObjectInitializer::new(ctx)
        .function(info_fn, js_string!("info"), 1)
        .function(warn_fn, js_string!("warn"), 1)
        .function(error_fn, js_string!("error"), 1)
        .function(debug_fn, js_string!("debug"), 1)
        .build()
}

fn build_storage_object(ctx: &mut Context, env_slot: ActiveEnvSlot) -> JsObject {
    let slot_get = env_slot.clone();
    let slot_set = env_slot.clone();
    let slot_del = env_slot.clone();
    let slot_rem = env_slot.clone();
    let slot_clr = env_slot;

    // SAFETY: Captures only Arc-backed ActiveEnvSlot (no GC handles).
    let get_fn = unsafe {
        NativeFunction::from_closure(move |_this, args, ctx| {
            let (env_get, _) = current_env(&slot_get)?;
            let key = args
                .get_or_undefined(0)
                .to_string(ctx)?
                .to_std_string_escaped();
            let fallback = args.get(1).cloned();
            let guard = env_get.storage.lock().unwrap_or_else(|p| p.into_inner());
            match guard.get(&key) {
                Some(v) => {
                    if let Some(raw_json) = v.strip_prefix("__json__:") {
                        if let Ok(parsed) = serde_json::from_str::<Value>(raw_json) {
                            return JsValue::from_json(&parsed, ctx);
                        }
                    }
                    Ok(JsValue::from(js_string!(v.as_str())))
                }
                None => Ok(fallback.unwrap_or_else(JsValue::null)),
            }
        })
    };
    // SAFETY: Captures only Arc-backed ActiveEnvSlot (no GC handles).
    let set_fn = unsafe {
        NativeFunction::from_closure(move |_this, args, ctx| {
            let (env_set, _) = current_env(&slot_set)?;
            let key = args
                .get_or_undefined(0)
                .to_string(ctx)?
                .to_std_string_escaped();
            let val_js = args.get_or_undefined(1);
            let stored = if val_js.is_string() {
                val_js.to_string(ctx)?.to_std_string_escaped()
            } else if let Ok(Some(json_val)) = val_js.to_json(ctx) {
                format!("__json__:{}", json_val)
            } else {
                val_js.to_string(ctx)?.to_std_string_escaped()
            };
            let mut guard = env_set.storage.lock().unwrap_or_else(|p| p.into_inner());
            guard.insert(key, stored);
            env_set.storage_dirty.store(true, Ordering::Relaxed);
            Ok(JsValue::from(true))
        })
    };
    // SAFETY: Captures only Arc-backed ActiveEnvSlot (no GC handles).
    let del_fn = unsafe {
        NativeFunction::from_closure(move |_this, args, ctx| {
            let (env_del, _) = current_env(&slot_del)?;
            let key = args
                .get_or_undefined(0)
                .to_string(ctx)?
                .to_std_string_escaped();
            let mut guard = env_del.storage.lock().unwrap_or_else(|p| p.into_inner());
            guard.remove(&key);
            env_del.storage_dirty.store(true, Ordering::Relaxed);
            Ok(JsValue::from(true))
        })
    };
    // SAFETY: Captures only Arc-backed ActiveEnvSlot (no GC handles).
    let rem_fn = unsafe {
        NativeFunction::from_closure(move |_this, args, ctx| {
            let (env_rem, _) = current_env(&slot_rem)?;
            let key = args
                .get_or_undefined(0)
                .to_string(ctx)?
                .to_std_string_escaped();
            let mut guard = env_rem.storage.lock().unwrap_or_else(|p| p.into_inner());
            guard.remove(&key);
            env_rem.storage_dirty.store(true, Ordering::Relaxed);
            Ok(JsValue::from(true))
        })
    };
    // SAFETY: Captures only Arc-backed ActiveEnvSlot (no GC handles).
    let clear_fn = unsafe {
        NativeFunction::from_closure(move |_this, _args, _ctx| {
            let (env_clr, _) = current_env(&slot_clr)?;
            let mut guard = env_clr.storage.lock().unwrap_or_else(|p| p.into_inner());
            guard.clear();
            env_clr.storage_dirty.store(true, Ordering::Relaxed);
            Ok(JsValue::from(true))
        })
    };

    ObjectInitializer::new(ctx)
        .function(get_fn, js_string!("get"), 2)
        .function(set_fn, js_string!("set"), 2)
        .function(del_fn, js_string!("delete"), 1)
        .function(rem_fn, js_string!("remove"), 1)
        .function(clear_fn, js_string!("clear"), 0)
        .build()
}

fn extract_headers_map(val: &JsValue, ctx: &mut Context) -> Vec<(String, String)> {
    let Ok(Some(Value::Object(map))) = val.to_json(ctx) else {
        return Vec::new();
    };
    map.into_iter()
        .filter_map(|(k, v)| match v {
            Value::String(s) => Some((k, s)),
            Value::Number(n) => Some((k, n.to_string())),
            Value::Bool(b) => Some((k, b.to_string())),
            _ => None,
        })
        .collect()
}

fn execute_http_sync(
    env: &RuntimeEnv,
    method: reqwest::Method,
    raw_url: &str,
    headers: Vec<(String, String)>,
    body: Option<String>,
) -> Value {
    if env.cancelled.load(Ordering::Relaxed) {
        return json!({ "error": "request cancelled", "statusCode": 0, "body": "" });
    }
    let parsed_url = match env.guard.check_url(raw_url) {
        Ok(u) => u,
        Err(err) => {
            return json!({
                "error": redact_secrets(&err.to_string()),
                "statusCode": 0,
                "body": ""
            });
        }
    };

    let http = env.http.clone();
    let guard = env.guard.clone();
    let cookie_jar = env.cookie_jar.clone();
    let timeout = env.timeout;
    let res = run_async_on_handle(&env.tokio_handle, async move {
        let mut req = http.request(method, parsed_url).timeout(timeout);
        let mut has_ua = false;
        let mut has_cookie = false;
        let mut has_accept_lang = false;
        for (k, v) in headers {
            if k.eq_ignore_ascii_case("user-agent") {
                has_ua = true;
            }
            if k.eq_ignore_ascii_case("cookie") {
                has_cookie = true;
            }
            if k.eq_ignore_ascii_case("accept-language") {
                has_accept_lang = true;
            }
            req = req.header(&k, &v);
        }
        if !has_ua {
            req = req.header("User-Agent", "Sonata-Extension/1.0");
        }
        if !has_accept_lang {
            req = req.header("Accept-Language", "en-US,en;q=0.9");
        }
        if !has_cookie {
            let cookie_header = {
                let jar = cookie_jar.lock().unwrap_or_else(|p| p.into_inner());
                if jar.is_empty() {
                    None
                } else {
                    Some(
                        jar.iter()
                            .map(|(k, v)| format!("{k}={v}"))
                            .collect::<Vec<_>>()
                            .join("; "),
                    )
                }
            };
            if let Some(ch) = cookie_header {
                req = req.header("Cookie", ch);
            }
        }
        if let Some(b) = body {
            req = req.body(b);
        }
        let resp = req.send().await?;
        let final_url = resp.url().to_string();
        // Re-check final URL after redirects against the network guard.
        guard.check_url(&final_url)?;
        let status = resp.status().as_u16();
        let mut resp_headers = serde_json::Map::new();
        {
            let mut jar = cookie_jar.lock().unwrap_or_else(|p| p.into_inner());
            for (k, v) in resp.headers() {
                if let Ok(val_str) = v.to_str() {
                    if k.as_str().eq_ignore_ascii_case("set-cookie") {
                        if let Some((pair, _)) = val_str.split_once(';').or(Some((val_str, ""))) {
                            if let Some((ck, cv)) = pair.split_once('=') {
                                let ck = ck.trim();
                                if !ck.is_empty() {
                                    jar.insert(ck.to_string(), cv.trim().to_string());
                                }
                            }
                        }
                    }
                    resp_headers.insert(k.as_str().to_string(), Value::String(val_str.to_string()));
                }
            }
        }
        let bytes = read_response_bytes_limited(resp, MAX_HTTP_RESPONSE_BYTES, "ext-http").await?;
        let body_text = String::from_utf8_lossy(&bytes).into_owned();
        Ok::<Value, anyhow::Error>(json!({
            "ok": (200..300).contains(&status),
            "statusCode": status,
            "status": status,
            "headers": resp_headers,
            "body": body_text,
            "url": final_url
        }))
    });

    match res {
        Ok(v) => v,
        Err(err) => json!({
            "error": redact_secrets(&err.to_string()),
            "statusCode": 0,
            "body": ""
        }),
    }
}

fn extract_body_string(val: &JsValue, ctx: &mut Context) -> Option<String> {
    if val.is_undefined() || val.is_null() {
        return None;
    }
    if val.is_string() {
        return val.to_string(ctx).ok().map(|s| s.to_std_string_escaped());
    }
    if let Ok(Some(json_val)) = val.to_json(ctx) {
        return Some(match json_val {
            Value::String(s) => s,
            other => other.to_string(),
        });
    }
    val.to_string(ctx).ok().map(|s| s.to_std_string_escaped())
}

fn build_http_object(ctx: &mut Context, env_slot: ActiveEnvSlot) -> JsObject {
    let slot_get = env_slot.clone();
    let slot_post = env_slot.clone();
    let slot_put = env_slot.clone();
    let slot_patch = env_slot.clone();
    let slot_del = env_slot.clone();
    let slot_req = env_slot.clone();
    let slot_jar = env_slot;

    // SAFETY: Captures only Arc-backed ActiveEnvSlot (no GC handles).
    let get_fn = unsafe {
        NativeFunction::from_closure(move |_this, args, ctx| {
            let (env_get, _) = current_env(&slot_get)?;
            let url = args
                .get_or_undefined(0)
                .to_string(ctx)?
                .to_std_string_escaped();
            let headers = extract_headers_map(args.get_or_undefined(1), ctx);
            let out = execute_http_sync(&env_get, reqwest::Method::GET, &url, headers, None);
            JsValue::from_json(&out, ctx)
        })
    };
    // SAFETY: Captures only Arc-backed ActiveEnvSlot (no GC handles).
    let post_fn = unsafe {
        NativeFunction::from_closure(move |_this, args, ctx| {
            let (env_post, _) = current_env(&slot_post)?;
            let url = args
                .get_or_undefined(0)
                .to_string(ctx)?
                .to_std_string_escaped();
            let body = extract_body_string(args.get_or_undefined(1), ctx);
            let headers = extract_headers_map(args.get_or_undefined(2), ctx);
            let out = execute_http_sync(&env_post, reqwest::Method::POST, &url, headers, body);
            JsValue::from_json(&out, ctx)
        })
    };
    // SAFETY: Captures only Arc-backed ActiveEnvSlot (no GC handles).
    let put_fn = unsafe {
        NativeFunction::from_closure(move |_this, args, ctx| {
            let (env_put, _) = current_env(&slot_put)?;
            let url = args
                .get_or_undefined(0)
                .to_string(ctx)?
                .to_std_string_escaped();
            let body = extract_body_string(args.get_or_undefined(1), ctx);
            let headers = extract_headers_map(args.get_or_undefined(2), ctx);
            let out = execute_http_sync(&env_put, reqwest::Method::PUT, &url, headers, body);
            JsValue::from_json(&out, ctx)
        })
    };
    // SAFETY: Captures only Arc-backed ActiveEnvSlot (no GC handles).
    let patch_fn = unsafe {
        NativeFunction::from_closure(move |_this, args, ctx| {
            let (env_patch, _) = current_env(&slot_patch)?;
            let url = args
                .get_or_undefined(0)
                .to_string(ctx)?
                .to_std_string_escaped();
            let body = extract_body_string(args.get_or_undefined(1), ctx);
            let headers = extract_headers_map(args.get_or_undefined(2), ctx);
            let out = execute_http_sync(&env_patch, reqwest::Method::PATCH, &url, headers, body);
            JsValue::from_json(&out, ctx)
        })
    };
    // SAFETY: Captures only Arc-backed ActiveEnvSlot (no GC handles).
    let del_fn = unsafe {
        NativeFunction::from_closure(move |_this, args, ctx| {
            let (env_del, _) = current_env(&slot_del)?;
            let url = args
                .get_or_undefined(0)
                .to_string(ctx)?
                .to_std_string_escaped();
            let headers = extract_headers_map(args.get_or_undefined(1), ctx);
            let out = execute_http_sync(&env_del, reqwest::Method::DELETE, &url, headers, None);
            JsValue::from_json(&out, ctx)
        })
    };
    // SAFETY: Captures only Arc-backed ActiveEnvSlot (no GC handles).
    let request_fn = unsafe {
        NativeFunction::from_closure(move |_this, args, ctx| {
            let (env_req, _) = current_env(&slot_req)?;
            let opts = args
                .get_or_undefined(0)
                .to_json(ctx)?
                .unwrap_or(Value::Null);
            let url = opts
                .get("url")
                .and_then(Value::as_str)
                .unwrap_or_default()
                .to_string();
            let method_str = opts
                .get("method")
                .and_then(Value::as_str)
                .unwrap_or("GET")
                .to_ascii_uppercase();
            let method =
                reqwest::Method::from_bytes(method_str.as_bytes()).unwrap_or(reqwest::Method::GET);
            let body = opts.get("body").and_then(|v| {
                if v.is_null() {
                    None
                } else if let Some(s) = v.as_str() {
                    Some(s.to_string())
                } else {
                    Some(v.to_string())
                }
            });
            let headers = opts
                .get("headers")
                .and_then(Value::as_object)
                .map(|m| {
                    m.iter()
                        .filter_map(|(k, v)| v.as_str().map(|s| (k.clone(), s.to_string())))
                        .collect()
                })
                .unwrap_or_default();
            let out = execute_http_sync(&env_req, method, &url, headers, body);
            JsValue::from_json(&out, ctx)
        })
    };
    // SAFETY: Captures only Arc-backed ActiveEnvSlot (no GC handles).
    let clear_cookies_fn = unsafe {
        NativeFunction::from_closure(move |_this, _args, _ctx| {
            let (env, _) = current_env(&slot_jar)?;
            env.cookie_jar
                .lock()
                .unwrap_or_else(|p| p.into_inner())
                .clear();
            Ok(JsValue::from(true))
        })
    };

    ObjectInitializer::new(ctx)
        .function(get_fn, js_string!("get"), 2)
        .function(post_fn, js_string!("post"), 3)
        .function(put_fn, js_string!("put"), 3)
        .function(patch_fn, js_string!("patch"), 3)
        .function(del_fn, js_string!("delete"), 2)
        .function(request_fn, js_string!("request"), 1)
        .function(clear_cookies_fn, js_string!("clearCookies"), 0)
        .build()
}

fn build_utils_object(ctx: &mut Context, env_slot: ActiveEnvSlot) -> JsObject {
    let slot_sleep = env_slot.clone();
    let slot_check = env_slot.clone();
    let slot_req_check = env_slot.clone();
    let slot_rem = env_slot;

    let random_ua = NativeFunction::from_copy_closure(|_this, _args, _ctx| {
        Ok(JsValue::from(js_string!(
            crate::http::SONATA_BROWSER_USER_AGENT
        )))
    });
    // SAFETY: Captures only Arc-backed ActiveEnvSlot (no GC handles).
    let sleep_fn = unsafe {
        NativeFunction::from_closure(move |_this, args, ctx| {
            let (env, _) = current_env(&slot_sleep)?;
            let cancel_sleep = env.cancelled;
            let ms = args
                .get_or_undefined(0)
                .to_number(ctx)
                .unwrap_or(0.0)
                .clamp(0.0, 10_000.0) as u64;
            let mut remaining = ms;
            while remaining > 0 {
                if cancel_sleep.load(Ordering::Relaxed) {
                    return Ok(JsValue::from(false));
                }
                let step = remaining.min(50);
                std::thread::sleep(Duration::from_millis(step));
                remaining -= step;
            }
            Ok(JsValue::from(!cancel_sleep.load(Ordering::Relaxed)))
        })
    };
    // SAFETY: Captures only Arc-backed ActiveEnvSlot (no GC handles).
    let is_cancelled = unsafe {
        NativeFunction::from_closure(move |_this, _args, _ctx| {
            let (env, _) = current_env(&slot_check)?;
            Ok(JsValue::from(env.cancelled.load(Ordering::Relaxed)))
        })
    };
    let b64_enc = NativeFunction::from_copy_closure(|_this, args, ctx| {
        let input = args
            .get_or_undefined(0)
            .to_string(ctx)?
            .to_std_string_escaped();
        let encoded = base64::engine::general_purpose::STANDARD.encode(input.as_bytes());
        Ok(JsValue::from(js_string!(encoded.as_str())))
    });
    let b64_dec = NativeFunction::from_copy_closure(|_this, args, ctx| {
        let input = args
            .get_or_undefined(0)
            .to_string(ctx)?
            .to_std_string_escaped();
        let bytes = base64::engine::general_purpose::STANDARD
            .decode(input.trim().as_bytes())
            .map_err(|e| {
                JsNativeError::error().with_message(format!("base64 decode failed: {e}"))
            })?;
        let text = String::from_utf8_lossy(&bytes).into_owned();
        Ok(JsValue::from(js_string!(text.as_str())))
    });
    let sha256_fn = NativeFunction::from_copy_closure(|_this, args, ctx| {
        let input = args
            .get_or_undefined(0)
            .to_string(ctx)?
            .to_std_string_escaped();
        let mut h = Sha256::new();
        h.update(input.as_bytes());
        let digest = h.finalize();
        let mut hex = String::with_capacity(64);
        for b in digest {
            use std::fmt::Write as _;
            let _ = write!(&mut hex, "{b:02x}");
        }
        Ok(JsValue::from(js_string!(hex.as_str())))
    });
    let hmac_sha256_fn = NativeFunction::from_copy_closure(|_this, args, ctx| {
        let key = args
            .get_or_undefined(0)
            .to_string(ctx)?
            .to_std_string_escaped();
        let msg = args
            .get_or_undefined(1)
            .to_string(ctx)?
            .to_std_string_escaped();
        type HmacSha256 = Hmac<Sha256>;
        let mut mac = HmacSha256::new_from_slice(key.as_bytes())
            .map_err(|e| JsNativeError::error().with_message(format!("hmac key error: {e}")))?;
        mac.update(msg.as_bytes());
        let bytes = mac.finalize().into_bytes();
        let mut hex = String::with_capacity(64);
        for b in bytes {
            use std::fmt::Write as _;
            let _ = write!(&mut hex, "{b:02x}");
        }
        Ok(JsValue::from(js_string!(hex.as_str())))
    });
    let hmac_sha256_camel = NativeFunction::from_copy_closure(|_this, args, ctx| {
        let msg = args
            .get_or_undefined(0)
            .to_string(ctx)?
            .to_std_string_escaped();
        let key = args
            .get_or_undefined(1)
            .to_string(ctx)?
            .to_std_string_escaped();
        type HmacSha256 = Hmac<Sha256>;
        let mut mac = HmacSha256::new_from_slice(key.as_bytes())
            .map_err(|e| JsNativeError::error().with_message(format!("hmac key error: {e}")))?;
        mac.update(msg.as_bytes());
        let bytes = mac.finalize().into_bytes();
        let mut hex = String::with_capacity(64);
        for b in bytes {
            use std::fmt::Write as _;
            let _ = write!(&mut hex, "{b:02x}");
        }
        Ok(JsValue::from(js_string!(hex.as_str())))
    });
    let app_version_fn = NativeFunction::from_copy_closure(|_this, _args, _ctx| {
        Ok(JsValue::from(js_string!(env!("CARGO_PKG_VERSION"))))
    });
    let app_ua_fn = NativeFunction::from_copy_closure(|_this, _args, _ctx| {
        Ok(JsValue::from(js_string!(crate::SONATA_USER_AGENT)))
    });
    // SAFETY: Captures only Arc-backed ActiveEnvSlot (no GC handles).
    let is_req_cancelled = unsafe {
        NativeFunction::from_closure(move |_this, _args, _ctx| {
            let (env, _) = current_env(&slot_req_check)?;
            Ok(JsValue::from(env.cancelled.load(Ordering::Relaxed)))
        })
    };
    let url_enc = NativeFunction::from_copy_closure(|_this, args, ctx| {
        let input = args
            .get_or_undefined(0)
            .to_string(ctx)?
            .to_std_string_escaped();
        let out = urlencoding::encode(&input);
        Ok(JsValue::from(js_string!(out.as_ref())))
    });
    let url_dec = NativeFunction::from_copy_closure(|_this, args, ctx| {
        let input = args
            .get_or_undefined(0)
            .to_string(ctx)?
            .to_std_string_escaped();
        let out = urlencoding::decode(&input).unwrap_or(std::borrow::Cow::Borrowed(&input));
        Ok(JsValue::from(js_string!(out.as_ref())))
    });

    // SAFETY: Captures only Arc-backed ActiveEnvSlot (no GC handles).
    let remaining_ms_fn = unsafe {
        NativeFunction::from_closure(move |_this, _args, _ctx| {
            let (env, started_at) = current_env(&slot_rem)?;
            let timeout_ms = env.timeout.as_millis() as u64;
            let elapsed = started_at.elapsed().as_millis() as u64;
            let rem = timeout_ms.saturating_sub(elapsed);
            Ok(JsValue::from(rem as f64))
        })
    };
    let set_status_fn =
        NativeFunction::from_copy_closure(|_this, _args, _ctx| Ok(JsValue::undefined()));
    let parse_json_fn = NativeFunction::from_copy_closure(|_this, args, ctx| {
        let raw = args
            .get_or_undefined(0)
            .to_string(ctx)?
            .to_std_string_escaped();
        match serde_json::from_str::<Value>(&raw) {
            Ok(v) => JsValue::from_json(&v, ctx),
            Err(_) => Ok(JsValue::undefined()),
        }
    });
    let stringify_json_fn = NativeFunction::from_copy_closure(|_this, args, ctx| {
        match args.get_or_undefined(0).to_json(ctx) {
            Ok(Some(v)) => Ok(JsValue::from(js_string!(v.to_string().as_str()))),
            _ => Ok(JsValue::from(js_string!(""))),
        }
    });

    ObjectInitializer::new(ctx)
        .function(random_ua, js_string!("randomUserAgent"), 0)
        .function(app_version_fn, js_string!("appVersion"), 0)
        .function(app_ua_fn, js_string!("appUserAgent"), 0)
        .function(remaining_ms_fn, js_string!("getResolutionRemainingMs"), 0)
        .function(set_status_fn, js_string!("setDownloadStatus"), 1)
        .function(parse_json_fn, js_string!("parseJSON"), 1)
        .function(stringify_json_fn, js_string!("stringifyJSON"), 1)
        .function(sleep_fn, js_string!("sleep"), 1)
        .function(is_cancelled, js_string!("isDownloadCancelled"), 0)
        .function(is_req_cancelled, js_string!("isRequestCancelled"), 0)
        .function(b64_enc, js_string!("base64Encode"), 1)
        .function(b64_dec, js_string!("base64Decode"), 1)
        .function(sha256_fn, js_string!("sha256"), 1)
        .function(hmac_sha256_fn, js_string!("hmacSha256"), 2)
        .function(hmac_sha256_camel, js_string!("hmacSHA256"), 2)
        .function(url_enc, js_string!("urlEncode"), 1)
        .function(url_dec, js_string!("urlDecode"), 1)
        .build()
}

fn normalize_match_str(s: &str) -> String {
    s.to_lowercase()
        .chars()
        .map(|c| if c.is_alphanumeric() { c } else { ' ' })
        .collect::<String>()
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ")
}

fn string_similarity(a: &str, b: &str) -> f64 {
    let na = normalize_match_str(a);
    let nb = normalize_match_str(b);
    if na.is_empty() && nb.is_empty() {
        return 1.0;
    }
    if na.is_empty() || nb.is_empty() {
        return 0.0;
    }
    if na == nb {
        return 1.0;
    }
    if na.contains(&nb) || nb.contains(&na) {
        let shorter = na.len().min(nb.len()) as f64;
        let longer = na.len().max(nb.len()) as f64;
        return 0.7 + 0.3 * (shorter / longer);
    }
    let ta: std::collections::HashSet<&str> = na.split_whitespace().collect();
    let tb: std::collections::HashSet<&str> = nb.split_whitespace().collect();
    let inter = ta.intersection(&tb).count() as f64;
    let union = ta.union(&tb).count() as f64;
    if union == 0.0 {
        0.0
    } else {
        inter / union
    }
}

fn build_matching_object(ctx: &mut Context) -> JsObject {
    let compare_strings = NativeFunction::from_copy_closure(|_this, args, ctx| {
        let a = args
            .get_or_undefined(0)
            .to_string(ctx)?
            .to_std_string_escaped();
        let b = args
            .get_or_undefined(1)
            .to_string(ctx)?
            .to_std_string_escaped();
        Ok(JsValue::from(string_similarity(&a, &b)))
    });
    let compare_duration = NativeFunction::from_copy_closure(|_this, args, ctx| {
        let a = args.get_or_undefined(0).to_number(ctx).unwrap_or(0.0);
        let b = args.get_or_undefined(1).to_number(ctx).unwrap_or(0.0);
        if a <= 0.0 || b <= 0.0 {
            return Ok(JsValue::from(0.5));
        }
        let diff = (a - b).abs();
        let score = if diff <= 2000.0 {
            1.0
        } else if diff <= 10_000.0 {
            1.0 - ((diff - 2000.0) / 16_000.0)
        } else {
            (1.0 - (diff / 30_000.0)).max(0.0)
        };
        Ok(JsValue::from(score))
    });

    ObjectInitializer::new(ctx)
        .function(compare_strings, js_string!("compareStrings"), 2)
        .function(compare_duration, js_string!("compareDuration"), 2)
        .build()
}

fn build_file_object(ctx: &mut Context, env_slot: ActiveEnvSlot) -> JsObject {
    let slot_dl = env_slot.clone();
    let slot_segs = env_slot.clone();
    let slot_del = env_slot.clone();
    let slot_exists = env_slot.clone();
    let slot_size = env_slot;

    // SAFETY: Captures only Arc-backed ActiveEnvSlot (no GC handles).
    let download_fn = unsafe {
        NativeFunction::from_closure(move |_this, args, ctx| {
            let (env_dl, _) = current_env(&slot_dl)?;
            let url = args
                .get_or_undefined(0)
                .to_string(ctx)?
                .to_std_string_escaped();
            let raw_out = args
                .get_or_undefined(1)
                .to_string(ctx)?
                .to_std_string_escaped();
            let headers: Vec<(String, String)> = args
                .get_or_undefined(2)
                .as_object()
                .and_then(|obj| obj.get(js_string!("headers"), ctx).ok())
                .map(|h| extract_headers_map(&h, ctx))
                .unwrap_or_default();

            if let Err(err) = env_dl.guard.check_url(&url) {
                return JsValue::from_json(
                    &json!({ "success": false, "error": redact_secrets(&err.to_string()) }),
                    ctx,
                );
            }

            // Stream-probe fast path: intercept the direct stream URL instead of downloading the entire file.
            if env_dl.stream_probe_mode {
                let mut slot = env_dl
                    .intercepted_stream
                    .lock()
                    .unwrap_or_else(|p| p.into_inner());
                *slot = Some(InterceptedStream { url, headers });
                return JsValue::from_json(
                    &json!({ "success": true, "intercepted": true, "path": raw_out }),
                    ctx,
                );
            }

            let out_path = match env_dl.confine_cache_path(&raw_out) {
                Ok(p) => p,
                Err(err) => {
                    return JsValue::from_json(
                        &json!({ "success": false, "error": err.to_string() }),
                        ctx,
                    );
                }
            };

            let http = env_dl.http.clone();
            let guard = env_dl.guard.clone();
            let timeout = env_dl.timeout.max(Duration::from_secs(600));
            let dl_res = run_async_on_handle(&env_dl.tokio_handle, async move {
                let mut req = http.get(&url).timeout(timeout);
                for (k, v) in headers {
                    req = req.header(&k, &v);
                }
                let resp = req.send().await?;
                guard.check_url(resp.url().as_str())?;
                if !resp.status().is_success() {
                    bail!("download returned HTTP {}", resp.status().as_u16());
                }
                let bytes =
                    read_response_bytes_limited(resp, MAX_DOWNLOAD_FILE_BYTES, "ext-file").await?;
                tokio::fs::write(&out_path, &bytes).await?;
                Ok::<PathBuf, anyhow::Error>(out_path)
            });

            match dl_res {
                Ok(p) => JsValue::from_json(
                    &json!({ "success": true, "path": p.to_string_lossy() }),
                    ctx,
                ),
                Err(err) => JsValue::from_json(
                    &json!({ "success": false, "error": redact_secrets(&err.to_string()) }),
                    ctx,
                ),
            }
        })
    };

    // SAFETY: Captures only Arc-backed ActiveEnvSlot (no GC handles).
    let download_segments_fn = unsafe {
        NativeFunction::from_closure(move |_this, args, ctx| {
            let (env_segs, _) = current_env(&slot_segs)?;
            let segs_json = args
                .get_or_undefined(0)
                .to_json(ctx)?
                .unwrap_or(Value::Null);
            let raw_out = args
                .get_or_undefined(1)
                .to_string(ctx)?
                .to_std_string_escaped();
            let opts_obj = args.get_or_undefined(2).as_object();
            let base_headers: Vec<(String, String)> = opts_obj
                .as_ref()
                .and_then(|obj| obj.get(js_string!("headers"), ctx).ok())
                .map(|h| extract_headers_map(&h, ctx))
                .unwrap_or_default();
            let max_parallel = opts_obj
                .as_ref()
                .and_then(|obj| obj.get(js_string!("maxParallel"), ctx).ok())
                .and_then(|v| v.to_number(ctx).ok())
                .filter(|n| n.is_finite() && *n >= 1.0)
                .map(|n| (n as u64).clamp(1, 8) as usize)
                .unwrap_or(4);

            let Some(segments) = segs_json.as_array() else {
                return JsValue::from_json(
                    &json!({ "success": false, "error": "segments must be an array" }),
                    ctx,
                );
            };
            let out_path = match env_segs.confine_cache_path(&raw_out) {
                Ok(p) => p,
                Err(err) => {
                    return JsValue::from_json(
                        &json!({ "success": false, "error": err.to_string() }),
                        ctx,
                    );
                }
            };

            let mut parsed_segs: Vec<(String, Vec<(String, String)>)> =
                Vec::with_capacity(segments.len());
            for seg in segments {
                let (url, extra) = if let Some(s) = seg.as_str() {
                    (s.to_string(), Vec::new())
                } else if let Some(obj) = seg.as_object() {
                    let u = obj
                        .get("url")
                        .and_then(Value::as_str)
                        .unwrap_or_default()
                        .to_string();
                    let h = obj
                        .get("headers")
                        .and_then(Value::as_object)
                        .map(|m| {
                            m.iter()
                                .filter_map(|(k, v)| v.as_str().map(|s| (k.clone(), s.to_string())))
                                .collect()
                        })
                        .unwrap_or_default();
                    (u, h)
                } else {
                    continue;
                };
                if let Err(err) = env_segs.guard.check_url(&url) {
                    return JsValue::from_json(
                        &json!({ "success": false, "error": redact_secrets(&err.to_string()) }),
                        ctx,
                    );
                }
                parsed_segs.push((url, extra));
            }

            let http = env_segs.http.clone();
            let guard = env_segs.guard.clone();
            let cancelled = env_segs.cancelled.clone();
            let timeout = env_segs.timeout.max(Duration::from_secs(600));
            let base_headers = Arc::new(base_headers);

            let dl_res = run_async_on_handle(&env_segs.tokio_handle, async move {
                let seg_count = parsed_segs.len();
                let sem = Arc::new(tokio::sync::Semaphore::new(max_parallel));
                let mut join_set = tokio::task::JoinSet::new();
                for (idx, (url, extra_headers)) in parsed_segs.into_iter().enumerate() {
                    let sem_c = sem.clone();
                    let http_c = http.clone();
                    let guard_c = guard.clone();
                    let cancelled_c = cancelled.clone();
                    let base_c = base_headers.clone();
                    join_set.spawn(async move {
                        let _permit = sem_c
                            .acquire_owned()
                            .await
                            .map_err(|_| anyhow::anyhow!("segment semaphore closed"))?;
                        let mut last_err = None;
                        for attempt in 0..3u8 {
                            if cancelled_c.load(Ordering::Relaxed) {
                                bail!("cancelled");
                            }
                            let mut req = http_c.get(&url).timeout(timeout);
                            for (k, v) in base_c.iter() {
                                req = req.header(k.as_str(), v.as_str());
                            }
                            for (k, v) in &extra_headers {
                                req = req.header(k.as_str(), v.as_str());
                            }
                            match req.send().await {
                                Ok(resp) => {
                                    guard_c.check_url(resp.url().as_str())?;
                                    let status = resp.status();
                                    if status.is_success() {
                                        let chunk = read_response_bytes_limited(
                                            resp,
                                            32 * 1024 * 1024,
                                            "ext-seg",
                                        )
                                        .await?;
                                        return Ok::<(usize, Vec<u8>), anyhow::Error>((idx, chunk));
                                    }
                                    let code = status.as_u16();
                                    last_err =
                                        Some(anyhow::anyhow!("segment {idx} returned HTTP {code}"));
                                    if !matches!(code, 408 | 429 | 500 | 502 | 503 | 504)
                                        || attempt == 2
                                    {
                                        break;
                                    }
                                }
                                Err(err) => {
                                    last_err =
                                        Some(anyhow::anyhow!("segment {idx} request error: {err}"));
                                    if attempt == 2 {
                                        break;
                                    }
                                }
                            }
                            tokio::time::sleep(Duration::from_millis(500 * (1u64 << attempt)))
                                .await;
                        }
                        Err(last_err.unwrap_or_else(|| anyhow::anyhow!("segment {idx} failed")))
                    });
                }

                let mut chunks: Vec<Option<Vec<u8>>> = vec![None; seg_count];
                while let Some(joined) = join_set.join_next().await {
                    let (idx, data) = joined.context("segment download task failed")??;
                    chunks[idx] = Some(data);
                }
                let mut combined = Vec::new();
                for chunk in chunks.into_iter().flatten() {
                    if combined.len().saturating_add(chunk.len()) > MAX_DOWNLOAD_FILE_BYTES {
                        bail!("combined segments exceeded max file size");
                    }
                    combined.extend_from_slice(&chunk);
                }
                tokio::fs::write(&out_path, &combined).await?;
                Ok::<PathBuf, anyhow::Error>(out_path)
            });

            match dl_res {
                Ok(p) => JsValue::from_json(
                    &json!({ "success": true, "path": p.to_string_lossy() }),
                    ctx,
                ),
                Err(err) if err.to_string() == "cancelled" => JsValue::from_json(
                    &json!({ "success": false, "error_type": "cancelled", "error": "cancelled" }),
                    ctx,
                ),
                Err(err) => JsValue::from_json(
                    &json!({ "success": false, "error": redact_secrets(&err.to_string()) }),
                    ctx,
                ),
            }
        })
    };

    // SAFETY: Captures only Arc-backed ActiveEnvSlot (no GC handles).
    let delete_fn = unsafe {
        NativeFunction::from_closure(move |_this, args, ctx| {
            let (env_del, _) = current_env(&slot_del)?;
            let raw = args
                .get_or_undefined(0)
                .to_string(ctx)?
                .to_std_string_escaped();
            if let Ok(path) = env_del.confine_cache_path(&raw) {
                let _ = fs::remove_file(path);
            }
            Ok(JsValue::from(true))
        })
    };
    // SAFETY: Captures only Arc-backed ActiveEnvSlot (no GC handles).
    let exists_fn = unsafe {
        NativeFunction::from_closure(move |_this, args, ctx| {
            let (env_exists, _) = current_env(&slot_exists)?;
            let raw = args
                .get_or_undefined(0)
                .to_string(ctx)?
                .to_std_string_escaped();
            let exists = env_exists
                .confine_cache_path(&raw)
                .map(|p| p.exists())
                .unwrap_or(false);
            Ok(JsValue::from(exists))
        })
    };

    // SAFETY: Captures only Arc-backed ActiveEnvSlot (no GC handles).
    let get_size_fn = unsafe {
        NativeFunction::from_closure(move |_this, args, ctx| {
            let (env_size, _) = current_env(&slot_size)?;
            let raw = args
                .get_or_undefined(0)
                .to_string(ctx)?
                .to_std_string_escaped();
            match env_size
                .confine_cache_path(&raw)
                .and_then(|p| Ok(fs::metadata(p)?.len()))
            {
                Ok(size) => JsValue::from_json(&json!({ "success": true, "size": size }), ctx),
                Err(e) => {
                    JsValue::from_json(&json!({ "success": false, "error": e.to_string() }), ctx)
                }
            }
        })
    };

    ObjectInitializer::new(ctx)
        .function(download_fn, js_string!("download"), 3)
        .function(download_segments_fn, js_string!("downloadSegments"), 3)
        .function(delete_fn, js_string!("delete"), 1)
        .function(exists_fn, js_string!("exists"), 1)
        .function(get_size_fn, js_string!("getSize"), 1)
        .build()
}

fn build_session_object(ctx: &mut Context, env_slot: ActiveEnvSlot) -> JsObject {
    let slot_status = env_slot.clone();
    // SAFETY: Captures only Arc-backed ActiveEnvSlot (no GC handles).
    let status_fn = unsafe {
        NativeFunction::from_closure(move |_this, _args, ctx| {
            let (env, _) = current_env(&slot_status)?;
            let Some((cfg_status, mgr_status)) = env.signed_session else {
                return JsValue::from_json(
                    &json!({ "authenticated": false, "error": "signed session unavailable" }),
                    ctx,
                );
            };
            let out = match mgr_status.status(&cfg_status) {
                Ok(v) => v,
                Err(e) => {
                    json!({ "authenticated": false, "error": redact_secrets(&e.to_string()) })
                }
            };
            JsValue::from_json(&out, ctx)
        })
    };

    let slot_clear = env_slot.clone();
    // SAFETY: Captures only Arc-backed ActiveEnvSlot (no GC handles).
    let clear_fn = unsafe {
        NativeFunction::from_closure(move |_this, _args, ctx| {
            let (env, _) = current_env(&slot_clear)?;
            let Some((cfg_clear, mgr_clear)) = env.signed_session else {
                return JsValue::from_json(
                    &json!({ "success": false, "error": "signed session unavailable" }),
                    ctx,
                );
            };
            let out = match mgr_clear.clear(&env.ext_id, &cfg_clear) {
                Ok(()) => json!({ "success": true }),
                Err(e) => json!({ "success": false, "error": redact_secrets(&e.to_string()) }),
            };
            JsValue::from_json(&out, ctx)
        })
    };

    let slot_grant = env_slot.clone();
    // SAFETY: Captures only Arc-backed ActiveEnvSlot (no GC handles).
    let complete_grant_fn = unsafe {
        NativeFunction::from_closure(move |_this, args, ctx| {
            let (env_grant, _) = current_env(&slot_grant)?;
            let Some((cfg_grant, mgr_grant)) = env_grant.signed_session else {
                return JsValue::from_json(
                    &json!({ "success": false, "error": "signed session unavailable" }),
                    ctx,
                );
            };
            let grant = args
                .first()
                .filter(|v| !v.is_undefined() && !v.is_null())
                .and_then(|v| v.to_string(ctx).ok())
                .map(|s| s.to_std_string_escaped())
                .unwrap_or_default();
            let ext_c = env_grant.ext_id.clone();
            let res = run_async_on_handle(&env_grant.tokio_handle, async move {
                mgr_grant.complete_grant(&ext_c, &cfg_grant, &grant).await
            });
            let out = match res {
                Ok(()) => json!({ "success": true }),
                Err(e) => json!({ "success": false, "error": redact_secrets(&e.to_string()) }),
            };
            JsValue::from_json(&out, ctx)
        })
    };

    let slot_fetch = env_slot;
    // SAFETY: Captures only Arc-backed ActiveEnvSlot (no GC handles).
    let signed_fetch_fn = unsafe {
        NativeFunction::from_closure(move |_this, args, ctx| {
            let (env_fetch, _) = current_env(&slot_fetch)?;
            let Some((cfg_fetch, mgr_fetch)) = env_fetch.signed_session else {
                return JsValue::from_json(
                    &json!({ "ok": false, "error": "signed session unavailable" }),
                    ctx,
                );
            };
            if args.len() < 2 {
                return JsValue::from_json(
                    &json!({ "ok": false, "error": "method and path are required" }),
                    ctx,
                );
            }
            let method = args
                .get_or_undefined(0)
                .to_string(ctx)?
                .to_std_string_escaped();
            let path = args
                .get_or_undefined(1)
                .to_string(ctx)?
                .to_std_string_escaped();
            let body_arg = args.get_or_undefined(2);
            let body = if body_arg.is_undefined() || body_arg.is_null() {
                String::new()
            } else if body_arg.is_string() {
                body_arg.to_string(ctx)?.to_std_string_escaped()
            } else if let Ok(Some(v)) = body_arg.to_json(ctx) {
                v.to_string()
            } else {
                body_arg.to_string(ctx)?.to_std_string_escaped()
            };
            let hdr_vec = extract_headers_map(args.get_or_undefined(3), ctx);
            let hdr_map: std::collections::BTreeMap<String, String> = hdr_vec.into_iter().collect();

            let ext_c = env_fetch.ext_id.clone();
            let timeout = env_fetch.timeout;
            let res = run_async_on_handle(&env_fetch.tokio_handle, async move {
                mgr_fetch
                    .signed_fetch(&ext_c, &cfg_fetch, &method, &path, &body, &hdr_map, timeout)
                    .await
            });
            let out = match res {
                Ok(v) => v,
                Err(e) => json!({ "ok": false, "error": redact_secrets(&e.to_string()) }),
            };
            JsValue::from_json(&out, ctx)
        })
    };

    ObjectInitializer::new(ctx)
        .function(status_fn, js_string!("status"), 0)
        .function(clear_fn, js_string!("clear"), 0)
        .function(complete_grant_fn, js_string!("completeGrant"), 1)
        .function(signed_fetch_fn, js_string!("signedFetch"), 4)
        .build()
}

fn build_ffmpeg_object(ctx: &mut Context, env_slot: ActiveEnvSlot) -> JsObject {
    // SAFETY: Captures only Arc-backed ActiveEnvSlot (no GC handles).
    let convert_fn = unsafe {
        NativeFunction::from_closure(move |_this, args, ctx| {
            let (env, _) = current_env(&env_slot)?;
            let raw_in = args
                .get_or_undefined(0)
                .to_string(ctx)?
                .to_std_string_escaped();
            let raw_out = args
                .get_or_undefined(1)
                .to_string(ctx)?
                .to_std_string_escaped();
            let opts = args
                .get_or_undefined(2)
                .to_json(ctx)?
                .unwrap_or(Value::Null);
            let codec = opts.get("codec").and_then(Value::as_str);

            let in_path = match env.confine_cache_path(&raw_in) {
                Ok(p) => p,
                Err(e) => {
                    return JsValue::from_json(
                        &json!({ "success": false, "error": e.to_string() }),
                        ctx,
                    );
                }
            };
            let out_path = match env.confine_cache_path(&raw_out) {
                Ok(p) => p,
                Err(e) => {
                    return JsValue::from_json(
                        &json!({ "success": false, "error": e.to_string() }),
                        ctx,
                    );
                }
            };

            if let Some(bridge) = &env.host_bridge {
                match bridge.ffmpeg_convert(&in_path, &out_path, codec) {
                    Ok(()) => JsValue::from_json(
                        &json!({ "success": true, "path": out_path.to_string_lossy() }),
                        ctx,
                    ),
                    Err(e) => JsValue::from_json(
                        &json!({ "success": false, "error": redact_secrets(&e.to_string()) }),
                        ctx,
                    ),
                }
            } else {
                // Fallback when no ffmpeg bridge is attached (e.g. Android where ExoPlayer plays raw container):
                // copy input to output so playback can attempt native decoding.
                match fs::copy(&in_path, &out_path) {
                    Ok(_) => JsValue::from_json(
                        &json!({ "success": true, "path": out_path.to_string_lossy() }),
                        ctx,
                    ),
                    Err(e) => JsValue::from_json(
                        &json!({ "success": false, "error": e.to_string() }),
                        ctx,
                    ),
                }
            }
        })
    };

    ObjectInitializer::new(ctx)
        .function(convert_fn, js_string!("convert"), 3)
        .property(js_string!("available"), true, Attribute::READONLY)
        .build()
}

/// Helper to read `index.js` from an installed extension directory.
pub fn load_extension_script(ext_dir: &Path) -> Result<String> {
    let script_path = ext_dir.join("index.js");
    fs::read_to_string(&script_path)
        .with_context(|| format!("read extension script {}", script_path.display()))
}

#[cfg(test)]
mod warm_pool_tests {
    use super::*;

    fn test_manifest() -> ExtensionManifest {
        serde_json::from_value(json!({
            "name": "test-warm-ext",
            "displayName": "Test Warm Ext",
            "version": "1.0.0",
            "type": ["metadata_provider"]
        }))
        .expect("valid synthetic manifest")
    }

    fn test_env(
        ext_id: &str,
        storage: Arc<Mutex<HashMap<String, String>>>,
        logs: crate::extensions::ExtensionLogSink,
    ) -> RuntimeEnv {
        let manifest = test_manifest();
        RuntimeEnv {
            ext_id: ext_id.to_string(),
            http: Client::new(),
            guard: NetworkGuard::new(&manifest, &HashMap::new(), false),
            storage,
            storage_dirty: Arc::new(AtomicBool::new(false)),
            cache_dir: std::env::temp_dir().join("sonata-warm-pool-test"),
            cancelled: Arc::new(AtomicBool::new(false)),
            stream_probe_mode: false,
            intercepted_stream: Arc::new(Mutex::new(None)),
            host_bridge: None,
            signed_session: None,
            cookie_jar: Arc::new(Mutex::new(HashMap::new())),
            log_sink: logs,
            tokio_handle: tokio::runtime::Handle::current(),
            timeout: Duration::from_secs(5),
        }
    }

    #[tokio::test]
    async fn warm_pool_reuses_context_invalidates_on_change_and_isolates_env() {
        let pool = WarmExtensionPool::new();
        let script_v1 = r#"
            var initCount = 0;
            var tag = "";
            registerExtension({
                initialize: function(cfg) { initCount += 1; tag = cfg.tag || ""; },
                ping: function(v) {
                    storage.set("last", v);
                    log.info("tag=" + tag + " v=" + v);
                    return { initCount: initCount, tag: tag, prev: storage.get("seed", "") };
                }
            });
        "#;
        let script_v2 = script_v1.replace("initCount = 0", "initCount = 10");

        let mut cfg_a = HashMap::new();
        cfg_a.insert("tag".to_string(), json!("A"));
        let mut cfg_b = HashMap::new();
        cfg_b.insert("tag".to_string(), json!("B"));

        let s1 = Arc::new(Mutex::new(HashMap::from([(
            "seed".to_string(),
            "one".to_string(),
        )])));
        let l1 = Arc::new(Mutex::new(std::collections::VecDeque::new()));
        let r1 = pool
            .invoke(WarmInvokeRequest {
                ext_id: "test-warm-ext",
                script: script_v1.to_string(),
                manifest: test_manifest(),
                effective_config: cfg_a.clone(),
                method: "ping".to_string(),
                args: vec![json!("1")],
                env: test_env("test-warm-ext", s1.clone(), l1.clone()),
            })
            .await
            .expect("first warm call");
        assert_eq!(r1, json!({ "initCount": 1, "tag": "A", "prev": "one" }));

        // Second call with identical script/config must reuse initialized context (initCount stays 1)
        // and must NOT see s1/l1 from the first call.
        let s2 = Arc::new(Mutex::new(HashMap::from([(
            "seed".to_string(),
            "two".to_string(),
        )])));
        let l2 = Arc::new(Mutex::new(std::collections::VecDeque::new()));
        let r2 = pool
            .invoke(WarmInvokeRequest {
                ext_id: "test-warm-ext",
                script: script_v1.to_string(),
                manifest: test_manifest(),
                effective_config: cfg_a.clone(),
                method: "ping".to_string(),
                args: vec![json!("2")],
                env: test_env("test-warm-ext", s2.clone(), l2.clone()),
            })
            .await
            .expect("second warm call");
        assert_eq!(r2, json!({ "initCount": 1, "tag": "A", "prev": "two" }));
        assert_eq!(
            s1.lock().unwrap().get("last").map(String::as_str),
            Some("1")
        );
        assert_eq!(
            s2.lock().unwrap().get("last").map(String::as_str),
            Some("2")
        );
        assert_eq!(l1.lock().unwrap().len(), 1);
        assert_eq!(l2.lock().unwrap().len(), 1);

        // Changing config invalidates worker and re-runs initialize().
        let s3 = Arc::new(Mutex::new(HashMap::new()));
        let l3 = Arc::new(Mutex::new(std::collections::VecDeque::new()));
        let r3 = pool
            .invoke(WarmInvokeRequest {
                ext_id: "test-warm-ext",
                script: script_v1.to_string(),
                manifest: test_manifest(),
                effective_config: cfg_b.clone(),
                method: "ping".to_string(),
                args: vec![json!("3")],
                env: test_env("test-warm-ext", s3, l3),
            })
            .await
            .expect("config changed call");
        assert_eq!(r3, json!({ "initCount": 1, "tag": "B", "prev": "" }));

        // Changing script invalidates worker and loads new script.
        let s4 = Arc::new(Mutex::new(HashMap::new()));
        let l4 = Arc::new(Mutex::new(std::collections::VecDeque::new()));
        let r4 = pool
            .invoke(WarmInvokeRequest {
                ext_id: "test-warm-ext",
                script: script_v2,
                manifest: test_manifest(),
                effective_config: cfg_b,
                method: "ping".to_string(),
                args: vec![json!("4")],
                env: test_env("test-warm-ext", s4, l4),
            })
            .await
            .expect("script changed call");
        assert_eq!(r4, json!({ "initCount": 11, "tag": "B", "prev": "" }));
    }

    #[tokio::test]
    async fn warm_pool_recovers_after_js_error_and_eviction() {
        let pool = WarmExtensionPool::new();
        let script = r#"
            var calls = 0;
            registerExtension({
                initialize: function() {},
                maybeFail: function(shouldFail) {
                    calls += 1;
                    if (shouldFail) { throw new Error("boom"); }
                    return calls;
                }
            });
        "#;
        let s = Arc::new(Mutex::new(HashMap::new()));
        let l = Arc::new(Mutex::new(std::collections::VecDeque::new()));
        let err = pool
            .invoke(WarmInvokeRequest {
                ext_id: "test-warm-ext",
                script: script.to_string(),
                manifest: test_manifest(),
                effective_config: HashMap::new(),
                method: "maybeFail".to_string(),
                args: vec![json!(true)],
                env: test_env("test-warm-ext", s.clone(), l.clone()),
            })
            .await;
        assert!(err.is_err());

        let ok = pool
            .invoke(WarmInvokeRequest {
                ext_id: "test-warm-ext",
                script: script.to_string(),
                manifest: test_manifest(),
                effective_config: HashMap::new(),
                method: "maybeFail".to_string(),
                args: vec![json!(false)],
                env: test_env("test-warm-ext", s.clone(), l.clone()),
            })
            .await
            .expect("subsequent call succeeds");
        assert_eq!(ok, json!(1));

        pool.evict("test-warm-ext");
        let after_evict = pool
            .invoke(WarmInvokeRequest {
                ext_id: "test-warm-ext",
                script: script.to_string(),
                manifest: test_manifest(),
                effective_config: HashMap::new(),
                method: "maybeFail".to_string(),
                args: vec![json!(false)],
                env: test_env("test-warm-ext", s, l),
            })
            .await
            .expect("post-evict call succeeds");
        assert_eq!(after_evict, json!(1));
    }
}
