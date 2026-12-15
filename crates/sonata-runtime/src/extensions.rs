//! Desktop/TUI runtime adapter for JS extensions (local-only `ffmpeg` remux bridge).

use crate::config::{configure_background_std_command, resolve_distro_binary};
use anyhow::{bail, Context, Result};
use reqwest::Client;
use sonata_core::extensions::runtime::ExtensionHostBridge;
use sonata_core::extensions::ExtensionManager;
use sonata_core::paths::CorePaths;
use std::path::Path;
use std::process::Command;
use std::sync::Arc;

/// Local-only `ffmpeg` remux bridge for `.sflx` extensions that join HLS/DASH segments.
/// Never passes remote URLs or credentials to `ffmpeg`.
pub struct RuntimeExtensionBridge;

impl ExtensionHostBridge for RuntimeExtensionBridge {
    fn ffmpeg_convert(&self, input: &Path, output: &Path, codec: Option<&str>) -> Result<()> {
        let ffmpeg = resolve_distro_binary("ffmpeg");
        let mut cmd = Command::new(ffmpeg);
        configure_background_std_command(&mut cmd);
        cmd.arg("-y")
            .arg("-nostdin")
            .arg("-loglevel")
            .arg("error")
            .arg("-protocol_whitelist")
            .arg("file,pipe")
            .arg("-enable_drefs")
            .arg("0")
            .arg("-i")
            .arg(input);
        match codec.unwrap_or("copy") {
            "copy" | "" => {
                cmd.arg("-c").arg("copy");
            }
            other
                if other
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'-')) =>
            {
                cmd.arg("-c:a").arg(other);
            }
            _ => {
                cmd.arg("-c").arg("copy");
            }
        }
        cmd.arg(output)
            .stdin(std::process::Stdio::null())
            .stdout(std::process::Stdio::null())
            .stderr(std::process::Stdio::piped());

        let mut child = cmd.spawn().context("spawn ffmpeg for extension remux")?;
        let pid = child.id();
        crate::config::register_managed_child_pid(pid);
        let stderr_reader = child.stderr.take().map(|stderr| {
            std::thread::spawn(move || {
                use std::io::Read as _;
                let mut buf = Vec::new();
                let _ = stderr.take(64 * 1024).read_to_end(&mut buf);
                buf
            })
        });
        let deadline = std::time::Instant::now() + std::time::Duration::from_secs(60);
        let status = loop {
            match child.try_wait() {
                Ok(Some(status)) => break Ok(status),
                Ok(None) if std::time::Instant::now() < deadline => {
                    std::thread::sleep(std::time::Duration::from_millis(25));
                }
                Ok(None) => {
                    let _ = child.kill();
                    let _ = child.wait();
                    break Err(anyhow::anyhow!("ffmpeg remux timed out after 60s"));
                }
                Err(err) => {
                    let _ = child.kill();
                    let _ = child.wait();
                    break Err(err.into());
                }
            }
        };
        crate::config::unregister_managed_child_pid(pid);
        let status = status?;
        let stderr_bytes = stderr_reader
            .and_then(|handle| handle.join().ok())
            .unwrap_or_default();
        if !status.success() {
            let stderr = String::from_utf8_lossy(&stderr_bytes);
            bail!(
                "ffmpeg remux failed ({}): {}",
                status,
                sonata_core::redaction::sensitive_text(stderr.trim())
            );
        }
        Ok(())
    }
}

/// Constructs an [`ExtensionManager`] wired with [`RuntimeExtensionBridge`].
pub fn create_runtime_extension_manager(paths: CorePaths, http: Client) -> Arc<ExtensionManager> {
    let mgr = Arc::new(ExtensionManager::new(paths, http));
    mgr.set_host_bridge(Arc::new(RuntimeExtensionBridge));
    mgr
}
