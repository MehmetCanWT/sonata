//! Shared HTTP client builder configuring compiled Mozilla root CAs on Android
//! (bypassing `rustls-platform-verifier`'s mandatory JNI initialization while preserving
//! full WebPKI TLS verification) and default platform verification on desktop targets.

#[cfg(target_os = "android")]
fn android_root_certs() -> &'static [reqwest::Certificate] {
    static CERTS: std::sync::OnceLock<Vec<reqwest::Certificate>> = std::sync::OnceLock::new();
    CERTS
        .get_or_init(|| {
            webpki_root_certs::TLS_SERVER_ROOT_CERTS
                .iter()
                .filter_map(|cert| reqwest::Certificate::from_der(cert.as_ref()).ok())
                .collect()
        })
        .as_slice()
}

/// Modern desktop browser `User-Agent` shared by HTTP clients and extension runtime shims.
pub const SONATA_BROWSER_USER_AGENT: &str =
    "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36";

/// Returns a `reqwest::ClientBuilder` enforcing TLS 1.2+/1.3, TCP_NODELAY, HTTP/2 keep-alive,
/// and compiled Mozilla root CAs on Android (or the OS trust store on non-Android targets).
pub fn http_client_builder() -> reqwest::ClientBuilder {
    let builder = reqwest::Client::builder()
        .min_tls_version(reqwest::tls::Version::TLS_1_2)
        .tcp_nodelay(true)
        .http2_keep_alive_interval(Some(Duration::from_secs(30)))
        .http2_keep_alive_timeout(Duration::from_secs(10))
        .http2_keep_alive_while_idle(true);
    #[cfg(target_os = "android")]
    let builder = builder.tls_certs_only(android_root_certs().iter().cloned());
    builder
}

/// Returns an HTTPS-only `reqwest::ClientBuilder` hardened for public API endpoints.
pub fn https_client_builder() -> reqwest::ClientBuilder {
    http_client_builder().https_only(true)
}

use std::collections::HashMap;
use std::sync::{Mutex, OnceLock};
use std::time::{Duration, Instant};

const MAX_TRACKED_COOLDOWN_HOSTS: usize = 128;
const MIN_COOLDOWN_SECS: u64 = 1;
const MAX_COOLDOWN_SECS: u64 = 300;
const MUSICBRAINZ_MIN_INTERVAL: Duration = Duration::from_secs(1);

fn host_cooldowns() -> &'static Mutex<HashMap<String, Instant>> {
    static MAP: OnceLock<Mutex<HashMap<String, Instant>>> = OnceLock::new();
    MAP.get_or_init(|| Mutex::new(HashMap::new()))
}

fn musicbrainz_pacer() -> &'static tokio::sync::Mutex<Option<Instant>> {
    static PACER: OnceLock<tokio::sync::Mutex<Option<Instant>>> = OnceLock::new();
    PACER.get_or_init(|| tokio::sync::Mutex::new(None))
}

/// Parses a numeric `Retry-After` HTTP header value (seconds), clamped to `1..=300` seconds.
pub fn parse_retry_after(headers: &reqwest::header::HeaderMap) -> Option<Duration> {
    let raw = headers
        .get(reqwest::header::RETRY_AFTER)?
        .to_str()
        .ok()?
        .trim();
    let secs = raw.parse::<u64>().ok()?;
    Some(Duration::from_secs(
        secs.clamp(MIN_COOLDOWN_SECS, MAX_COOLDOWN_SECS),
    ))
}

/// Returns the remaining cooldown duration for `host`, if currently rate-limited.
pub fn check_host_cooldown(host: &str) -> Option<Duration> {
    let key = host.trim().to_ascii_lowercase();
    if key.is_empty() {
        return None;
    }
    let mut map = host_cooldowns().lock().unwrap_or_else(|e| e.into_inner());
    let until = map.get(&key).copied()?;
    let now = Instant::now();
    if now < until {
        Some(until.duration_since(now))
    } else {
        map.remove(&key);
        None
    }
}

/// Records a bounded (`1..=300s`) rate-limit cooldown for `host`.
pub fn record_host_cooldown(host: &str, duration: Duration) {
    let key = host.trim().to_ascii_lowercase();
    if key.is_empty() {
        return;
    }
    let clamped = duration.clamp(
        Duration::from_secs(MIN_COOLDOWN_SECS),
        Duration::from_secs(MAX_COOLDOWN_SECS),
    );
    let now = Instant::now();
    let until = now + clamped;
    let mut map = host_cooldowns().lock().unwrap_or_else(|e| e.into_inner());
    if map.len() >= MAX_TRACKED_COOLDOWN_HOSTS && !map.contains_key(&key) {
        map.retain(|_, exp| *exp > now);
        if map.len() >= MAX_TRACKED_COOLDOWN_HOSTS {
            if let Some(oldest) = map
                .iter()
                .min_by_key(|(_, exp)| **exp)
                .map(|(k, _)| k.clone())
            {
                map.remove(&oldest);
            }
        }
    }
    map.insert(key, until);
}

/// Enforces MusicBrainz's 1 request/second pacing across all callers (discovery & cover lookup).
pub async fn pace_musicbrainz_request() {
    let mut last = musicbrainz_pacer().lock().await;
    if let Some(prev) = *last {
        let elapsed = prev.elapsed();
        if elapsed < MUSICBRAINZ_MIN_INTERVAL {
            tokio::time::sleep(MUSICBRAINZ_MIN_INTERVAL - elapsed).await;
        }
    }
    *last = Some(Instant::now());
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn http_client_builder_constructs_cleanly() {
        assert!(http_client_builder().build().is_ok());
        assert!(https_client_builder().build().is_ok());
        #[cfg(target_os = "android")]
        assert!(android_root_certs().len() > 100);
    }

    #[test]
    fn parse_retry_after_clamps_and_rejects_invalid() {
        let mut headers = reqwest::header::HeaderMap::new();
        assert_eq!(parse_retry_after(&headers), None);
        headers.insert(reqwest::header::RETRY_AFTER, "0".parse().unwrap());
        assert_eq!(parse_retry_after(&headers), Some(Duration::from_secs(1)));
        headers.insert(reqwest::header::RETRY_AFTER, "42".parse().unwrap());
        assert_eq!(parse_retry_after(&headers), Some(Duration::from_secs(42)));
        headers.insert(reqwest::header::RETRY_AFTER, "9999".parse().unwrap());
        assert_eq!(parse_retry_after(&headers), Some(Duration::from_secs(300)));
        headers.insert(
            reqwest::header::RETRY_AFTER,
            "Wed, 21 Oct 2015 07:28:00 GMT".parse().unwrap(),
        );
        assert_eq!(parse_retry_after(&headers), None);
    }

    #[test]
    fn host_cooldown_records_checks_and_normalizes_case() {
        let host = "Cooldown-Unit-Test.example";
        record_host_cooldown(host, Duration::from_secs(2));
        let rem = check_host_cooldown("cooldown-unit-test.example");
        assert!(rem.is_some());
        assert!(rem.unwrap() <= Duration::from_secs(2));
    }
}
