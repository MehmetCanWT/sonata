//! Lightweight, zero-SDK anonymous active-user counter shared by Sonata Desktop and TUI.
//!
//! 1. **Deduplication**: Computes a one-way salted SHA-256 `device_hash` from the host machine ID
//!    (`/etc/machine-id` on Linux, or a private persisted UUIDv4 fallback) so one machine is never
//!    counted twice across restarts or updates.
//! 2. **Rate-Limiting**: Persists `last_heartbeat_at_ms` in private (`0o600`) state storage and
//!    sends at most one HTTPS JSON heartbeat every 24 hours containing only
//!    `{ device_hash, platform, flavor, version }`.
//! 3. **Opt-Out**: Immediately stops when disabled in Settings (`active_user_counter_enabled = false`).

use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use sonata_core::auth::write_private_file_atomic;
use sonata_core::paths::CorePaths;
use std::fs;
use std::path::PathBuf;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

/// Default Cloudflare Worker endpoint for Sonata's deduplicated active-user counter.
pub const DEFAULT_SONATA_STATS_URL: &str =
    "https://sonata-stats.trwinner9.workers.dev/v1/heartbeat";
/// Minimum interval between anonymous heartbeats (24 hours in milliseconds).
pub const HEARTBEAT_INTERVAL_MS: u64 = 24 * 60 * 60 * 1_000;
const HASH_SALT: &str = "sonata-anon-device-v1:";
const STATE_FILE_NAME: &str = "active_user_counter.json";

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
struct ActiveUserCounterState {
    #[serde(default)]
    fallback_uuid: String,
    #[serde(default)]
    last_heartbeat_at_ms: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
struct HeartbeatPayload<'a> {
    device_hash: &'a str,
    platform: &'a str,
    flavor: &'a str,
    version: &'a str,
}

/// Returns the canonical platform identifier accepted by `active-users-worker.ts`.
pub fn current_platform_name() -> &'static str {
    if cfg!(target_os = "macos") {
        "macos"
    } else if cfg!(target_os = "windows") {
        "windows"
    } else {
        "linux"
    }
}

/// Computes the deterministic 64-char lowercase hex SHA-256 device fingerprint.
pub fn compute_device_hash(raw_machine_id: Option<&str>, fallback_uuid: &str) -> String {
    let candidate = raw_machine_id.unwrap_or("").trim();
    let seed = if candidate.len() >= 8 {
        candidate.to_ascii_lowercase()
    } else {
        fallback_uuid.trim().to_ascii_lowercase()
    };
    let mut hasher = Sha256::new();
    hasher.update(HASH_SALT.as_bytes());
    hasher.update(seed.as_bytes());
    let digest = hasher.finalize();
    let mut hex = String::with_capacity(digest.len() * 2);
    for byte in digest {
        use std::fmt::Write as _;
        let _ = write!(&mut hex, "{byte:02x}");
    }
    hex
}

/// Pure 24-hour rate-limit gate matching Android `ActiveUserCounter.shouldSendHeartbeat`.
pub fn should_send_heartbeat(enabled: bool, last_heartbeat_at_ms: u64, now_ms: u64) -> bool {
    if !enabled {
        return false;
    }
    if last_heartbeat_at_ms == 0 {
        return true;
    }
    now_ms < last_heartbeat_at_ms
        || now_ms.saturating_sub(last_heartbeat_at_ms) >= HEARTBEAT_INTERVAL_MS
}

fn now_unix_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_or(0, |d| d.as_millis().min(u128::from(u64::MAX)) as u64)
}

fn generate_uuid_v4() -> String {
    let mut bytes = [0u8; 16];
    let _ = getrandom::fill(&mut bytes);
    bytes[6] = (bytes[6] & 0x0f) | 0x40;
    bytes[8] = (bytes[8] & 0x3f) | 0x80;
    format!(
        "{:02x}{:02x}{:02x}{:02x}-{:02x}{:02x}-{:02x}{:02x}-{:02x}{:02x}-{:02x}{:02x}{:02x}{:02x}{:02x}{:02x}",
        bytes[0], bytes[1], bytes[2], bytes[3],
        bytes[4], bytes[5],
        bytes[6], bytes[7],
        bytes[8], bytes[9],
        bytes[10], bytes[11], bytes[12], bytes[13], bytes[14], bytes[15]
    )
}

fn read_host_machine_id() -> Option<String> {
    #[cfg(target_os = "linux")]
    {
        for path in ["/etc/machine-id", "/var/lib/dbus/machine-id"] {
            if let Ok(raw) = fs::read_to_string(path) {
                let clean = raw.trim();
                if clean.len() >= 8 {
                    return Some(clean.to_string());
                }
            }
        }
    }
    None
}

fn state_path(paths: &CorePaths) -> PathBuf {
    paths.config_dir.join(STATE_FILE_NAME)
}

fn load_state(paths: &CorePaths) -> ActiveUserCounterState {
    let path = state_path(paths);
    fs::read(&path)
        .ok()
        .and_then(|bytes| serde_json::from_slice(&bytes).ok())
        .unwrap_or_default()
}

fn save_state(paths: &CorePaths, state: &ActiveUserCounterState) {
    if let Ok(bytes) = serde_json::to_vec(state) {
        let _ = write_private_file_atomic(&state_path(paths), &bytes);
    }
}

/// Sends at most one anonymous deduplicated heartbeat per 24 hours when `enabled` is true.
///
/// Failures are silent and never impact client startup or playback.
pub async fn ping_if_eligible(
    http: &reqwest::Client,
    paths: &CorePaths,
    enabled: bool,
    flavor: &'static str,
    version: &str,
) -> bool {
    ping_endpoint_if_eligible(
        http,
        paths,
        enabled,
        flavor,
        version,
        DEFAULT_SONATA_STATS_URL,
    )
    .await
}

/// Sends a heartbeat to an explicit HTTPS `endpoint_url` when enabled and outside the 24h cooldown.
pub async fn ping_endpoint_if_eligible(
    http: &reqwest::Client,
    paths: &CorePaths,
    enabled: bool,
    flavor: &'static str,
    version: &str,
    endpoint_url: &str,
) -> bool {
    let clean_url = endpoint_url.trim();
    if !enabled || !clean_url.starts_with("https://") {
        return false;
    }

    let paths_clone = paths.clone();
    let now_ms = now_unix_ms();
    let Ok((mut state, machine_id)) = tokio::task::spawn_blocking(move || {
        let mut st = load_state(&paths_clone);
        if st.fallback_uuid.trim().is_empty() {
            st.fallback_uuid = generate_uuid_v4();
            save_state(&paths_clone, &st);
        }
        (st, read_host_machine_id())
    })
    .await
    else {
        return false;
    };

    if !should_send_heartbeat(true, state.last_heartbeat_at_ms, now_ms) {
        return false;
    }

    let device_hash = compute_device_hash(machine_id.as_deref(), &state.fallback_uuid);
    let payload = HeartbeatPayload {
        device_hash: &device_hash,
        platform: current_platform_name(),
        flavor,
        version,
    };

    let Ok(resp) = http
        .post(clean_url)
        .timeout(Duration::from_secs(6))
        .json(&payload)
        .send()
        .await
    else {
        return false;
    };

    if !resp.status().is_success() {
        return false;
    }

    state.last_heartbeat_at_ms = now_ms;
    let paths_save = paths.clone();
    let _ = tokio::task::spawn_blocking(move || save_state(&paths_save, &state)).await;
    true
}

/// Spawns a fire-and-forget background heartbeat task for Desktop (`"desktop"`) or TUI (`"tui"`).
pub fn spawn_heartbeat(
    http: reqwest::Client,
    paths: CorePaths,
    enabled: bool,
    flavor: &'static str,
    version: &'static str,
) {
    if !enabled {
        return;
    }
    tokio::spawn(async move {
        let _ = ping_if_eligible(&http, &paths, true, flavor, version).await;
    });
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn device_hash_is_deterministic_64_char_lowercase_hex() {
        let h1 = compute_device_hash(Some("ABCDEF1234567890"), "fallback-uuid");
        let h2 = compute_device_hash(Some("abcdef1234567890"), "other-fallback");
        assert_eq!(h1, h2);
        assert_eq!(h1.len(), 64);
        assert!(h1.chars().all(|c| matches!(c, '0'..='9' | 'a'..='f')));
    }

    #[test]
    fn device_hash_falls_back_to_uuid_when_machine_id_missing_or_short() {
        let h1 = compute_device_hash(None, "11111111-2222-4333-8444-555555555555");
        let h2 = compute_device_hash(Some("short"), "11111111-2222-4333-8444-555555555555");
        assert_eq!(h1, h2);
    }

    #[test]
    fn heartbeat_gate_enforces_enabled_and_24h_cooldown() {
        assert!(!should_send_heartbeat(false, 0, 10_000));
        assert!(should_send_heartbeat(true, 0, 10_000));
        assert!(!should_send_heartbeat(
            true,
            10_000,
            10_000 + HEARTBEAT_INTERVAL_MS - 1
        ));
        assert!(should_send_heartbeat(
            true,
            10_000,
            10_000 + HEARTBEAT_INTERVAL_MS
        ));
        // Clock rollback still permits refresh.
        assert!(should_send_heartbeat(true, 50_000, 10_000));
    }
}
