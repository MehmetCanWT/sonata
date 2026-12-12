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
        cmd.arg(output);

        let out = cmd.output().context("spawn ffmpeg for extension remux")?;
        if !out.status.success() {
            let stderr = String::from_utf8_lossy(&out.stderr);
            bail!(
                "ffmpeg remux failed ({}): {}",
                out.status,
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
