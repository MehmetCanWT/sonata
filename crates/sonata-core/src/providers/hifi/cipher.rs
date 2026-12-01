//! Zero-AST YouTube `base.js` cipher hook and stream URL deciphering for Sonata.
//!
//! 1. **Player Script Discovery**: Fetches the active YouTube HTML5 player script (`base.js`) and extracts
//!    its `player_hash` and `signatureTimestamp` (`sts`).
//! 2. **Zero-AST Hook Injection**: Locate the internal URL-signing builder via a compact regex and expose
//!    `globalThis._yt_solve(sig, n)` without fragile AST parsing.
//! 3. **Cross-Platform Cipher Evaluation**: Evaluates `_yt_solve(sig, n)` through an injected
//!    platform [`JsCipherBridge`] (Android WebView bridge or desktop CLI JS runtime).

use super::StreamResolver;
use crate::paths::CorePaths;
use regex::Regex;
use serde::{Deserialize, Serialize};
use std::borrow::Cow;
use std::fs;
use std::path::PathBuf;
use std::sync::{Arc, OnceLock};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

const PLAYER_CACHE_TTL_SECS: u64 = 86_400;
const DEFAULT_SIGNATURE_TIMESTAMP: u64 = 20_774;
const PLAYER_PROBE_FALLBACK_URLS: [&str; 2] =
    ["https://music.youtube.com/", "https://www.youtube.com/"];
const DESKTOP_BROWSER_UA: &str =
    "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36";

const POLYFILL_MARKER: &str = r#"if(typeof globalThis.document==="undefined"){"#;
const GLOBAL_POLYFILL_PRELUDE: &str = concat!(
    "if(typeof globalThis.document===\"undefined\"){",
    "if(typeof globalThis.window===\"undefined\")globalThis.window=globalThis;",
    "if(typeof globalThis.self===\"undefined\")globalThis.self=globalThis;",
    "if(typeof globalThis.location===\"undefined\")globalThis.location=new URL(\"https://www.youtube.com/\");",
    "globalThis.document={createElement:function(){return{style:{}}},body:{},head:{},addEventListener:function(){},",
    "location:{href:\"https://www.youtube.com/\",hostname:\"www.youtube.com\",protocol:\"https:\"}};",
    "if(typeof globalThis.navigator===\"undefined\")globalThis.navigator={userAgent:\"Mozilla/5.0\"};",
    "if(typeof globalThis.XMLHttpRequest===\"undefined\"){globalThis.XMLHttpRequest=function(){};globalThis.XMLHttpRequest.prototype={open:function(){},send:function(){}};}",
    "}\n"
);

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct PreparedPlayerJs {
    pub player_hash: String,
    pub signature_timestamp: u64,
    pub hooked_script: String,
    pub cached_at_epoch_secs: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct SolvedCipherPair {
    pub sig: Option<String>,
    pub n: Option<String>,
}

pub trait JsCipherBridge: Send + Sync {
    fn ensure_loaded(&self, player_hash: &str, hooked_script: &str) -> bool;
    fn solve(&self, player_hash: &str, sig: &str, n: &str) -> Option<SolvedCipherPair>;
}

fn now_epoch_secs() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

fn player_cache_json_path(paths: &CorePaths) -> PathBuf {
    paths.cipher_player_cache_path()
}

fn player_cache_js_path(paths: &CorePaths, player_hash: &str) -> PathBuf {
    let safe_hash: String = player_hash
        .chars()
        .filter(|c| c.is_ascii_alphanumeric() || *c == '_' || *c == '-')
        .collect();
    paths.cipher_script_cache_path(&safe_hash)
}

fn load_disk_cached_player_js(paths: &CorePaths) -> Option<PreparedPlayerJs> {
    let raw = fs::read_to_string(player_cache_json_path(paths)).ok()?;
    let parsed: PreparedPlayerJs = serde_json::from_str(&raw).ok()?;
    let age = now_epoch_secs().saturating_sub(parsed.cached_at_epoch_secs);
    (age < PLAYER_CACHE_TTL_SECS
        && !parsed.player_hash.is_empty()
        && parsed.hooked_script.contains(POLYFILL_MARKER)
        && parsed.hooked_script.contains("globalThis._yt_solve="))
    .then_some(parsed)
}

fn save_disk_cached_player_js(paths: &CorePaths, prepared: &PreparedPlayerJs) {
    if let Ok(json) = serde_json::to_vec(prepared) {
        let _ = crate::auth::write_private_file_atomic(&player_cache_json_path(paths), &json);
    }
    let js_path = player_cache_js_path(paths, &prepared.player_hash);
    let _ = crate::auth::write_private_file_atomic(&js_path, prepared.hooked_script.as_bytes());
}

pub(super) fn probe_urls_for_video_id(video_id: Option<&str>) -> Vec<String> {
    let mut urls = Vec::with_capacity(3);
    if let Some(vid) = video_id.map(str::trim).filter(|v| {
        !v.is_empty()
            && v.len() <= 32
            && v.bytes()
                .all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-')
    }) {
        urls.push(format!("https://www.youtube.com/embed/{vid}"));
    }
    for fallback in PLAYER_PROBE_FALLBACK_URLS {
        urls.push(fallback.to_string());
    }
    urls
}

pub(super) fn extract_player_js_url(embed_html: &str) -> Option<(String, String)> {
    static FULL_PATH_RE: OnceLock<Regex> = OnceLock::new();
    static HASH_ONLY_RE: OnceLock<Regex> = OnceLock::new();

    let normalized: Cow<'_, str> = if embed_html.contains(r"\/s\/player\/") {
        Cow::Owned(embed_html.replace(r"\/", "/"))
    } else {
        Cow::Borrowed(embed_html)
    };

    let full_re = FULL_PATH_RE.get_or_init(|| {
        Regex::new(r#"(/s/player/([a-zA-Z0-9_-]+)/[^"'\s\\]+/base\.js)"#).expect("valid regex")
    });
    if let Some(caps) = full_re.captures(&normalized) {
        let path = caps.get(1)?.as_str();
        let hash = caps.get(2)?.as_str().to_string();
        return Some((hash, format!("https://www.youtube.com{path}")));
    }

    let hash_re = HASH_ONLY_RE
        .get_or_init(|| Regex::new(r#"/s/player/([a-zA-Z0-9_-]+)/"#).expect("valid regex"));
    let caps = hash_re.captures(&normalized)?;
    let hash = caps.get(1)?.as_str().to_string();
    let url = format!("https://www.youtube.com/s/player/{hash}/player_es6.vflset/en_US/base.js");
    Some((hash, url))
}

pub(super) fn inject_zero_ast_cipher_hook(
    player_hash: &str,
    raw_base_js: &str,
) -> Option<PreparedPlayerJs> {
    static STS_RE: OnceLock<Regex> = OnceLock::new();
    static BUILDER_RE: OnceLock<Regex> = OnceLock::new();

    let sts_re =
        STS_RE.get_or_init(|| Regex::new(r#"signatureTimestamp\s*:\s*(\d+)"#).expect("valid sts"));
    let signature_timestamp = sts_re
        .captures(raw_base_js)
        .and_then(|c| c.get(1))
        .and_then(|m| m.as_str().parse::<u64>().ok())
        .unwrap_or(DEFAULT_SIGNATURE_TIMESTAMP);

    let builder_re = BUILDER_RE.get_or_init(|| {
        Regex::new(
            r#"([a-zA-Z0-9_$]+)\s*=\s*function\([^)]*\)\s*\{\s*[a-zA-Z0-9_$]+\s*=\s*new\s+[a-zA-Z0-9_.$]+\([^)]*\);\s*[a-zA-Z0-9_$]+\.set\("alr",\s*"yes"\)"#,
        )
        .expect("valid builder regex")
    });
    let fn_name = builder_re.captures(raw_base_js)?.get(1)?.as_str();
    let tail_idx = raw_base_js.rfind("})(_yt_player)")?;

    let hook = format!(
        ";globalThis._yt_solve=function(sig,n){{var u={fn_name}(\"https://www.youtube.com/\",\"s\",sig?encodeURIComponent(sig):undefined);if(n)u.set(\"n\",n);var p=Object.getPrototypeOf(u),k=Object.keys(p).concat(Object.getOwnPropertyNames(p));for(var i=0;i<k.length;i++){{var x=k[i];if(x!==\"constructor\"&&x!==\"set\"&&x!==\"get\"&&x!==\"clone\"){{try{{u[x]();break}}catch(e){{}}}}}}var s=u.get(\"s\");return JSON.stringify({{sig:s?decodeURIComponent(s):null,n:u.get(\"n\")||null}})}};"
    );

    let mut hooked_script =
        String::with_capacity(GLOBAL_POLYFILL_PRELUDE.len() + raw_base_js.len() + hook.len() + 4);
    hooked_script.push_str(GLOBAL_POLYFILL_PRELUDE);
    hooked_script.push_str(&raw_base_js[..tail_idx]);
    hooked_script.push_str(&hook);
    hooked_script.push_str(&raw_base_js[tail_idx..]);

    Some(PreparedPlayerJs {
        player_hash: player_hash.to_string(),
        signature_timestamp,
        hooked_script,
        cached_at_epoch_secs: now_epoch_secs(),
    })
}

struct ParsedCipherInput {
    stream_url: String,
    base_path: String,
    query_parts: Vec<(String, String)>,
    sp_param: String,
    raw_sig: Option<String>,
    raw_n: Option<String>,
}

fn parse_cipher_input(
    raw_url: Option<&str>,
    signature_cipher: Option<&str>,
) -> Option<ParsedCipherInput> {
    let mut base_stream_url: Option<String> = raw_url
        .map(str::trim)
        .filter(|u| u.starts_with("https://"))
        .map(str::to_string);
    let mut raw_sig: Option<String> = None;
    let mut sp_param = "sig".to_string();

    if let Some(sc) = signature_cipher {
        for pair in sc.split('&') {
            let Some((k, v)) = pair.split_once('=') else {
                continue;
            };
            let decoded = urlencoding::decode(v)
                .map(|c| c.into_owned())
                .unwrap_or_else(|_| v.to_string());
            match k {
                "s" if !decoded.is_empty() => raw_sig = Some(decoded),
                "sp" if !decoded.is_empty() => sp_param = decoded,
                "url" if decoded.starts_with("https://") => base_stream_url = Some(decoded),
                _ => {}
            }
        }
    }

    let stream_url = base_stream_url?;
    let (base_path, query_str) = stream_url.split_once('?')?;
    let base_path = base_path.to_string();
    let mut query_parts: Vec<(String, String)> = Vec::new();
    let mut raw_n: Option<String> = None;

    for part in query_str.split('&') {
        if part.is_empty() {
            continue;
        }
        if let Some((k, v)) = part.split_once('=') {
            if k == "n" && raw_n.is_none() {
                let decoded_n = urlencoding::decode(v)
                    .map(|c| c.into_owned())
                    .unwrap_or_else(|_| v.to_string());
                if !decoded_n.is_empty() {
                    raw_n = Some(decoded_n);
                }
            }
            query_parts.push((k.to_string(), v.to_string()));
        } else {
            query_parts.push((part.to_string(), String::new()));
        }
    }

    Some(ParsedCipherInput {
        stream_url,
        base_path,
        query_parts,
        sp_param,
        raw_sig,
        raw_n,
    })
}

fn rebuild_ciphered_url(
    mut parsed: ParsedCipherInput,
    solved: &SolvedCipherPair,
) -> Option<String> {
    if parsed.raw_sig.is_some() && solved.sig.as_deref().unwrap_or("").is_empty() {
        return None;
    }
    if parsed.raw_n.is_some() && solved.n.as_deref().unwrap_or("").is_empty() {
        return None;
    }

    if let Some(new_n) = solved.n.as_deref().filter(|s| !s.is_empty()) {
        let encoded_n = urlencoding::encode(new_n).into_owned();
        for (k, v) in &mut parsed.query_parts {
            if k == "n" {
                *v = encoded_n.clone();
            }
        }
    }

    if let Some(new_sig) = solved.sig.as_deref().filter(|s| !s.is_empty()) {
        let encoded_sig = urlencoding::encode(new_sig).into_owned();
        parsed.query_parts.retain(|(k, _)| k != &parsed.sp_param);
        parsed.query_parts.push((parsed.sp_param, encoded_sig));
    }

    let rebuilt_query = parsed
        .query_parts
        .into_iter()
        .map(|(k, v)| if v.is_empty() { k } else { format!("{k}={v}") })
        .collect::<Vec<_>>()
        .join("&");

    Some(format!("{}?{rebuilt_query}", parsed.base_path))
}

pub fn apply_cipher_solution_to_url(
    raw_url: Option<&str>,
    signature_cipher: Option<&str>,
    mut solve_fn: impl FnMut(Option<&str>, Option<&str>) -> Option<SolvedCipherPair>,
) -> Option<String> {
    let parsed = parse_cipher_input(raw_url, signature_cipher)?;
    if parsed.raw_sig.is_none() && parsed.raw_n.is_none() {
        return Some(parsed.stream_url);
    }
    let solved = solve_fn(parsed.raw_sig.as_deref(), parsed.raw_n.as_deref())?;
    rebuild_ciphered_url(parsed, &solved)
}

impl StreamResolver {
    pub fn set_js_cipher_bridge(&self, bridge: Arc<dyn JsCipherBridge>) {
        if let Ok(mut guard) = self.js_cipher_bridge.write() {
            *guard = Some(bridge);
        }
    }

    pub async fn ensure_prepared_player_js(&self) -> Option<PreparedPlayerJs> {
        self.ensure_prepared_player_js_for(None).await
    }

    pub async fn ensure_prepared_player_js_for(
        &self,
        video_id: Option<&str>,
    ) -> Option<PreparedPlayerJs> {
        if let Some(cached) = self.player_cipher.read().await.clone() {
            let age = now_epoch_secs().saturating_sub(cached.cached_at_epoch_secs);
            if age < PLAYER_CACHE_TTL_SECS {
                return Some(cached);
            }
        }

        // Single-flight initialization prevents concurrent base.js downloads, cache races,
        // and duplicate WebView script evaluations.
        let _init_guard = self.player_cipher_init.lock().await;
        if let Some(cached) = self.player_cipher.read().await.clone() {
            let age = now_epoch_secs().saturating_sub(cached.cached_at_epoch_secs);
            if age < PLAYER_CACHE_TTL_SECS {
                return Some(cached);
            }
        }

        let paths_for_load = self.paths.clone();
        if let Some(disk) =
            tokio::task::spawn_blocking(move || load_disk_cached_player_js(&paths_for_load))
                .await
                .ok()
                .flatten()
        {
            *self.player_cipher.write().await = Some(disk.clone());
            self.warm_bridge_with_player(&disk).await;
            return Some(disk);
        }

        let fetched = self.fetch_and_hook_player_js(video_id).await?;
        let to_save = fetched.clone();
        let paths_for_save = self.paths.clone();
        let _ = tokio::task::spawn_blocking(move || {
            save_disk_cached_player_js(&paths_for_save, &to_save)
        })
        .await;
        *self.player_cipher.write().await = Some(fetched.clone());
        self.warm_bridge_with_player(&fetched).await;
        Some(fetched)
    }

    async fn warm_bridge_with_player(&self, prepared: &PreparedPlayerJs) {
        let bridge = self.js_cipher_bridge.read().ok().and_then(|g| g.clone());
        if let Some(bridge) = bridge {
            let hash = prepared.player_hash.clone();
            let script = prepared.hooked_script.clone();
            let _ = tokio::task::spawn_blocking(move || bridge.ensure_loaded(&hash, &script)).await;
        }
    }

    async fn fetch_and_hook_player_js(&self, video_id: Option<&str>) -> Option<PreparedPlayerJs> {
        let mut discovered: Option<(String, String)> = None;
        for probe_url in probe_urls_for_video_id(video_id) {
            let Ok(probe_resp) = self
                .http
                .get(&probe_url)
                .header("User-Agent", DESKTOP_BROWSER_UA)
                .timeout(Duration::from_millis(4500))
                .send()
                .await
            else {
                continue;
            };
            if !probe_resp.status().is_success() {
                continue;
            }
            let Ok(html) =
                crate::providers::read_response_text_limited(probe_resp, 4 * 1024 * 1024, "cipher")
                    .await
            else {
                continue;
            };
            if let Some(found) = extract_player_js_url(&html) {
                discovered = Some(found);
                break;
            }
        }
        let (player_hash, base_js_url) = discovered?;

        let js_resp = self
            .http
            .get(&base_js_url)
            .header("User-Agent", DESKTOP_BROWSER_UA)
            .timeout(Duration::from_millis(6500))
            .send()
            .await
            .ok()?;
        if !js_resp.status().is_success() {
            return None;
        }
        let raw_base_js =
            crate::providers::read_response_text_limited(js_resp, 16 * 1024 * 1024, "cipher")
                .await
                .ok()?;
        let prepared = tokio::task::spawn_blocking(move || {
            inject_zero_ast_cipher_hook(&player_hash, &raw_base_js)
        })
        .await
        .ok()??;

        tracing::info!(
            player_hash = %prepared.player_hash,
            signature_timestamp = prepared.signature_timestamp,
            "prepared zero-AST YouTube player cipher script"
        );
        Some(prepared)
    }

    pub(super) async fn solve_player_cipher(
        &self,
        prepared: &PreparedPlayerJs,
        sig: Option<&str>,
        n: Option<&str>,
    ) -> Option<SolvedCipherPair> {
        let bridge = self.js_cipher_bridge.read().ok().and_then(|g| g.clone())?;
        let hash = prepared.player_hash.clone();
        let script = prepared.hooked_script.clone();
        let sig_owned = sig.unwrap_or("").to_string();
        let n_owned = n.unwrap_or("").to_string();
        tokio::task::spawn_blocking(move || {
            if !bridge.ensure_loaded(&hash, &script) {
                return None;
            }
            bridge.solve(&hash, &sig_owned, &n_owned)
        })
        .await
        .ok()
        .flatten()
    }

    pub(super) async fn decipher_format_url(
        &self,
        prepared: &PreparedPlayerJs,
        raw_url: Option<&str>,
        signature_cipher: Option<&str>,
    ) -> Option<String> {
        let parsed = parse_cipher_input(raw_url, signature_cipher)?;
        if parsed.raw_sig.is_none() && parsed.raw_n.is_none() {
            return Some(parsed.stream_url);
        }

        let solved = self
            .solve_player_cipher(prepared, parsed.raw_sig.as_deref(), parsed.raw_n.as_deref())
            .await?;
        rebuild_ciphered_url(parsed, &solved)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn extracts_player_hash_and_hooks_synthetic_base_js() {
        let html = r#"<script src="/s/player/6b3d0364/player_es6.vflset/en_US/base.js"></script>"#;
        let (hash, url) = extract_player_js_url(html).expect("extract player url");
        assert_eq!(hash, "6b3d0364");
        assert_eq!(
            url,
            "https://www.youtube.com/s/player/6b3d0364/player_es6.vflset/en_US/base.js"
        );

        let synthetic_js = r#"var _yt_player={};(function(g){var sts={signatureTimestamp:20774};hw=function(a,b,c){d=new g.Url(a);d.set("alr","yes");if(b&&c)d.set(b,c);return d};})(_yt_player);"#;
        let prepared =
            inject_zero_ast_cipher_hook(&hash, synthetic_js).expect("inject zero-ast hook");
        assert_eq!(prepared.player_hash, "6b3d0364");
        assert_eq!(prepared.signature_timestamp, 20774);
        assert!(prepared
            .hooked_script
            .contains("globalThis._yt_solve=function(sig,n){var u=hw("));
    }

    #[test]
    fn rebuilds_deciphered_url_with_sig_and_transformed_n() {
        let sc = "s=raw_sig_challenge&sp=sig&url=https%3A%2F%2Frr3.googlevideo.com%2Fvideoplayback%3Fitag%3D774%26n%3Draw_n_challenge%26sparams%3Did%252Citag";
        let resolved = apply_cipher_solution_to_url(None, Some(sc), |sig, n| {
            assert_eq!(sig, Some("raw_sig_challenge"));
            assert_eq!(n, Some("raw_n_challenge"));
            Some(SolvedCipherPair {
                sig: Some("SOLVED_SIG_774".to_string()),
                n: Some("SOLVED_N_774".to_string()),
            })
        })
        .expect("deciphered url");

        assert_eq!(
            resolved,
            "https://rr3.googlevideo.com/videoplayback?itag=774&n=SOLVED_N_774&sparams=id%2Citag&sig=SOLVED_SIG_774"
        );
    }

    #[test]
    fn builds_dynamic_probe_urls_and_parses_escaped_js_url() {
        let with_id = probe_urls_for_video_id(Some("test_vid-1"));
        assert_eq!(with_id[0], "https://www.youtube.com/embed/test_vid-1");
        assert_eq!(with_id[1], "https://music.youtube.com/");
        assert_eq!(with_id[2], "https://www.youtube.com/");

        let without_id = probe_urls_for_video_id(None);
        assert_eq!(
            without_id,
            vec![
                "https://music.youtube.com/".to_string(),
                "https://www.youtube.com/".to_string()
            ]
        );
        assert!(!GLOBAL_POLYFILL_PRELUDE.contains("yt-dlp-wins"));

        let escaped_html =
            r#"{"jsUrl":"\/s\/player\/ab12cd34\/player_ias.vflset\/en_US\/base.js"}"#;
        let (hash, url) = extract_player_js_url(escaped_html).expect("extract escaped player url");
        assert_eq!(hash, "ab12cd34");
        assert_eq!(
            url,
            "https://www.youtube.com/s/player/ab12cd34/player_ias.vflset/en_US/base.js"
        );

        let synthetic_js = r#"var _yt_player={};(function(g){var sts={signatureTimestamp:20774};hw=function(a,b,c){d=new g.Url(a);d.set("alr","yes");if(b&&c)d.set(b,c);return d};})(_yt_player);"#;
        let prepared =
            inject_zero_ast_cipher_hook(&hash, synthetic_js).expect("inject zero-ast hook");
        assert!(!prepared.hooked_script.contains("yt-dlp-wins"));
        assert!(prepared.hooked_script.contains(POLYFILL_MARKER));

        let temp_root = std::env::temp_dir().join(format!(
            "sonata_cipher_cache_test_{}_{}",
            std::process::id(),
            now_epoch_secs()
        ));
        let paths = CorePaths::for_app_roots(temp_root.join("cfg"), temp_root.join("cache"));
        let stale_prepared = PreparedPlayerJs {
            player_hash: hash.clone(),
            signature_timestamp: prepared.signature_timestamp,
            hooked_script: "var location=new URL(\"https://www.youtube.com/\");globalThis._yt_solve=function(){};".to_string(),
            cached_at_epoch_secs: now_epoch_secs(),
        };
        save_disk_cached_player_js(&paths, &stale_prepared);
        assert!(
            load_disk_cached_player_js(&paths).is_none(),
            "legacy cache missing POLYFILL_MARKER must be invalidated"
        );
        save_disk_cached_player_js(&paths, &prepared);
        assert_eq!(load_disk_cached_player_js(&paths), Some(prepared));
        let _ = fs::remove_dir_all(&temp_root);
    }
}
