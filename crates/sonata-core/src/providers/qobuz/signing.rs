//! Pure-Rust RFC 1321 MD5, Qobuz `request_sig` signing, and dynamic `play.qobuz.com` bundle discovery.
//!
//! Zero external crate dependencies: keeps `Cargo.lock` minimal while matching Qobuz API v0.2
//! password hashing, signed `track/getFileUrl` calls, and dynamic web-player `app_id`/`app_secret`
//! extraction.

use crate::error::CoreError;
use crate::providers::read_response_text_limited;
use anyhow::{anyhow, Result};
use base64::engine::general_purpose::STANDARD;
use base64::Engine as _;
use regex::Regex;
use reqwest::Client;
use std::collections::HashMap;
use std::sync::OnceLock;

const QOBUZ_PLAY_LOGIN_URL: &str = "https://play.qobuz.com/login";
const MAX_QOBUZ_BUNDLE_BYTES: usize = 12 * 1024 * 1024;

/// Computes lowercase hexadecimal MD5 (RFC 1321) for `input`.
pub fn md5_hex(input: &[u8]) -> String {
    const S: [u32; 64] = [
        7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22, 5, 9, 14, 20, 5, 9, 14, 20, 5,
        9, 14, 20, 5, 9, 14, 20, 4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23, 6, 10,
        15, 21, 6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21,
    ];
    const K: [u32; 64] = [
        0xd76aa478, 0xe8c7b756, 0x242070db, 0xc1bdceee, 0xf57c0faf, 0x4787c62a, 0xa8304613,
        0xfd469501, 0x698098d8, 0x8b44f7af, 0xffff5bb1, 0x895cd7be, 0x6b901122, 0xfd987193,
        0xa679438e, 0x49b40821, 0xf61e2562, 0xc040b340, 0x265e5a51, 0xe9b6c7aa, 0xd62f105d,
        0x02441453, 0xd8a1e681, 0xe7d3fbc8, 0x21e1cde6, 0xc33707d6, 0xf4d50d87, 0x455a14ed,
        0xa9e3e905, 0xfcefa3f8, 0x676f02d9, 0x8d2a4c8a, 0xfffa3942, 0x8771f681, 0x6d9d6122,
        0xfde5380c, 0xa4beea44, 0x4bdecfa9, 0xf6bb4b60, 0xbebfbc70, 0x289b7ec6, 0xeaa127fa,
        0xd4ef3085, 0x04881d05, 0xd9d4d039, 0xe6db99e5, 0x1fa27cf8, 0xc4ac5665, 0xf4292244,
        0x432aff97, 0xab9423a7, 0xfc93a039, 0x655b59c3, 0x8f0ccc92, 0xffeff47d, 0x85845dd1,
        0x6fa87e4f, 0xfe2ce6e0, 0xa3014314, 0x4e0811a1, 0xf7537e82, 0xbd3af235, 0x2ad7d2bb,
        0xeb86d391,
    ];

    let bit_len = (input.len() as u64).wrapping_mul(8);
    let mut msg = Vec::with_capacity(input.len() + 72);
    msg.extend_from_slice(input);
    msg.push(0x80);
    while msg.len() % 64 != 56 {
        msg.push(0);
    }
    msg.extend_from_slice(&bit_len.to_le_bytes());

    let mut a0: u32 = 0x6745_2301;
    let mut b0: u32 = 0xefcd_ab89;
    let mut c0: u32 = 0x98ba_dcfe;
    let mut d0: u32 = 0x1032_5476;

    for chunk in msg.as_chunks::<64>().0 {
        let mut m = [0u32; 16];
        for (i, word) in m.iter_mut().enumerate() {
            let off = i * 4;
            *word =
                u32::from_le_bytes([chunk[off], chunk[off + 1], chunk[off + 2], chunk[off + 3]]);
        }
        let (mut a, mut b, mut c, mut d) = (a0, b0, c0, d0);
        for i in 0..64 {
            let (f, g) = match i {
                0..=15 => ((b & c) | ((!b) & d), i),
                16..=31 => ((d & b) | ((!d) & c), (5 * i + 1) % 16),
                32..=47 => (b ^ c ^ d, (3 * i + 5) % 16),
                _ => (c ^ (b | (!d)), (7 * i) % 16),
            };
            let temp = d;
            d = c;
            c = b;
            let sum = a.wrapping_add(f).wrapping_add(K[i]).wrapping_add(m[g]);
            b = b.wrapping_add(sum.rotate_left(S[i]));
            a = temp;
        }
        a0 = a0.wrapping_add(a);
        b0 = b0.wrapping_add(b);
        c0 = c0.wrapping_add(c);
        d0 = d0.wrapping_add(d);
    }

    let mut out = String::with_capacity(32);
    for word in [a0, b0, c0, d0] {
        for byte in word.to_le_bytes() {
            out.push_str(&format!("{byte:02x}"));
        }
    }
    out
}

/// Computes Qobuz API v0.2 `request_sig = md5(method_no_slash + sorted(k+v) + request_ts + app_secret)`.
pub fn compute_request_sig(
    method_path: &str,
    params: &[(&str, &str)],
    request_ts: u64,
    app_secret: &str,
) -> String {
    let mut sorted: Vec<(&str, &str)> = params.to_vec();
    sorted.sort_by(|a, b| a.0.cmp(b.0));

    let mut payload = String::with_capacity(128);
    for ch in method_path.trim().chars() {
        if ch != '/' {
            payload.push(ch);
        }
    }
    for (k, v) in sorted {
        payload.push_str(k);
        payload.push_str(v);
    }
    payload.push_str(&request_ts.to_string());
    payload.push_str(app_secret);
    md5_hex(payload.as_bytes())
}

/// Extracted `app_id` and candidate `app_secret`s discovered from Qobuz's web player JS bundle.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DiscoveredQobuzBundle {
    pub app_id: String,
    pub candidate_secrets: Vec<String>,
}

/// Parses Qobuz `play.qobuz.com` bundle JavaScript source into `(app_id, candidate_secrets)`.
pub fn extract_credentials_from_bundle_js(bundle_js: &str) -> Option<DiscoveredQobuzBundle> {
    static RE_APP_ID: OnceLock<Regex> = OnceLock::new();
    static RE_SEED: OnceLock<Regex> = OnceLock::new();
    static RE_INFO_EXTRAS: OnceLock<Regex> = OnceLock::new();

    let re_app_id = RE_APP_ID.get_or_init(|| {
        Regex::new(r#"production:\{api:\{appId:"(\d{6,12})",appSecret:""\}"#).unwrap()
    });
    let app_id = re_app_id
        .captures(bundle_js)
        .and_then(|c| c.get(1))
        .map(|m| m.as_str().to_string())?;

    let re_seed = RE_SEED.get_or_init(|| {
        Regex::new(r#"[a-z]\.initialSeed\("([^"]+)",window\.utimezone\.([a-z]+)\)"#).unwrap()
    });
    let re_info_extras = RE_INFO_EXTRAS.get_or_init(|| {
        Regex::new(r#"name:"[A-Za-z]+/([A-Za-z_]+)",info:"([^"]+)",extras:"([^"]+)""#).unwrap()
    });

    let mut tz_seeds: HashMap<String, String> = HashMap::new();
    for cap in re_seed.captures_iter(bundle_js) {
        if let (Some(seed), Some(tz)) = (cap.get(1), cap.get(2)) {
            tz_seeds.insert(tz.as_str().to_ascii_lowercase(), seed.as_str().to_string());
        }
    }

    let mut secrets = Vec::new();
    for cap in re_info_extras.captures_iter(bundle_js) {
        let (Some(tz_city), Some(info), Some(extras)) = (cap.get(1), cap.get(2), cap.get(3)) else {
            continue;
        };
        let tz_key = tz_city.as_str().to_ascii_lowercase();
        if let Some(seed) = tz_seeds.get(&tz_key) {
            let combined = format!("{seed}{}{}", info.as_str(), extras.as_str());
            if combined.len() > 44 {
                let trimmed = &combined[..combined.len() - 44];
                if let Ok(decoded_bytes) = STANDARD.decode(trimmed) {
                    if let Ok(secret) = String::from_utf8(decoded_bytes) {
                        let clean = secret.trim().to_string();
                        if clean.len() >= 16 && !secrets.contains(&clean) {
                            secrets.push(clean);
                        }
                    }
                }
            }
        }
    }

    Some(DiscoveredQobuzBundle {
        app_id,
        candidate_secrets: secrets,
    })
}

/// Fetches `play.qobuz.com/login` and its active JS bundle to dynamically discover `app_id` & candidate secrets.
pub async fn discover_web_bundle_credentials(http: &Client) -> Result<DiscoveredQobuzBundle> {
    static RE_BUNDLE_SRC: OnceLock<Regex> = OnceLock::new();
    let re_bundle = RE_BUNDLE_SRC
        .get_or_init(|| Regex::new(r#"<script\s+src="(/resources/[^"]+/bundle\.js)""#).unwrap());

    let login_resp = http
        .get(QOBUZ_PLAY_LOGIN_URL)
        .send()
        .await
        .map_err(|err| CoreError::from_reqwest("qobuz", &err))?;
    let login_html = read_response_text_limited(login_resp, 2 * 1024 * 1024, "qobuz").await?;
    let bundle_path = re_bundle
        .captures(&login_html)
        .and_then(|c| c.get(1))
        .map(|m| m.as_str())
        .ok_or_else(|| anyhow!("Could not locate play.qobuz.com bundle.js URL"))?;

    let bundle_url = format!("https://play.qobuz.com{bundle_path}");
    let bundle_resp = http
        .get(&bundle_url)
        .send()
        .await
        .map_err(|err| CoreError::from_reqwest("qobuz", &err))?;
    let bundle_js =
        read_response_text_limited(bundle_resp, MAX_QOBUZ_BUNDLE_BYTES, "qobuz").await?;
    extract_credentials_from_bundle_js(&bundle_js)
        .ok_or_else(|| anyhow!("Failed to extract Qobuz app_id/secrets from play.qobuz.com bundle"))
}
