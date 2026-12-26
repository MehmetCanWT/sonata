//! YouTube Music client for Sonata, built on the authenticated InnerTube web API.
//!
//! 1. **Client & Auth**: `YtMusicClient` signs requests with the extracted cookies (`SAPISIDHASH`),
//!    tracks brand-account channel scope, and keeps short-lived in-memory response caches.
//! 2. **Discovery & Library (`feeds`)**: account profile, library playlists, home/explore feeds,
//!    radio mixes, artist pages, and album details.
//! 3. **Mutations (`mutations`)**: likes, dislikes, artist subscriptions, playlist CRUD/covers,
//!    and listening history management.
//! 4. **Radio & Telemetry (`radio`)**: radio/endless queues, recommendation diversification,
//!    native lyrics lookup, and validated playback/watchtime pings.
//! 5. **Search & Matching (`matching`)**: hybrid song/rich search, explicit counterparts,
//!    music-video sync enrichment, and local-track attribution.
//! 6. **Response Parsing (`album`, `browse`, `parsers`, `search`)**: tolerant JSON-tree parsers
//!    covered by unit tests.

use crate::auth::ExtractedCookies;
use crate::error::CoreError;
use crate::providers::Track;
use anyhow::{anyhow, Result};
use regex::Regex;
use reqwest::Client;
use serde_json::{json, Value};
use std::collections::HashMap;
use std::sync::{Arc, OnceLock};
use std::time::{Duration, Instant};
use tokio::sync::{Mutex, RwLock};

pub mod album;
pub mod browse;
mod feeds;
mod matching;
mod mutations;
mod parsers;
mod radio;
pub mod search;
#[cfg(test)]
mod tests;

pub use album::{parse_album_detail_json, AlbumDetail, ParsedAlbumDetail};
pub use browse::{
    parse_artist_banner_url_json, parse_cards_tree_json, parse_mood_chips_json,
    parse_mood_tiles_json, ParsedCollection,
};
#[cfg(test)]
use feeds::{is_manual_user_playlist_id, is_mix_playlist_id, primary_artist_query};
pub use matching::{prefer_explicit_order, select_best_ytm_attribution_match};
#[cfg(test)]
use mutations::{dislike_endpoint, subscribe_endpoint};
pub use parsers::{
    build_sync_segments_from_offtopic, parse_account_profile_json, parse_artist_page_json,
    parse_home_shelves_json, parse_music_video_counterpart_json, MusicVideoCandidate,
    MusicVideoSyncSegment,
};
use parsers::{collect_not_interested_feedback_tokens, NotInterestedFeedbackToken};
#[cfg(test)]
use radio::{
    build_videostats_url, generate_cpn, is_valid_ytm_video_id, normalize_endless_playlist_id,
    normalize_playback_playlist_id, rank_and_diversify_recommendations, validate_videostats_url,
};
pub use search::{parse_rich_search_json, parse_search_suggestions_json, RichSearchResult};
const INNERTUBE_BASE: &str = "https://music.youtube.com/youtubei/v1";
const WEB_REMIX_VERSION: &str = "1.20250401.01.00";
const WEB_USER_AGENT: &str =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/141.0.0.0 Safari/537.36";

pub use crate::providers::catalog::{
    AccountProfile as YtAccountProfile, ArtistPage, ExploreFeed, HomeCard, HomeCardKind, HomeShelf,
    MoodCategoryTile, MoodChip,
};

pub fn upscale_thumbnail(url: &str) -> String {
    static RE_LH3: OnceLock<Regex> = OnceLock::new();
    let re = RE_LH3.get_or_init(|| Regex::new(r"=w\d+-h\d+[^&\s]*|=s\d+[^&\s]*").unwrap());
    if url.contains("googleusercontent.com") {
        if re.is_match(url) {
            return re.replace(url, "=w800-h800-l90-rj").into_owned();
        }
        return format!("{url}=w800-h800-l90-rj");
    }
    url.to_string()
}

type PlaylistCache = Arc<Mutex<HashMap<String, (Instant, Vec<Track>)>>>;
type ArtistCache = Arc<Mutex<HashMap<String, (Instant, ArtistPage)>>>;
type ExplicitCache = Arc<Mutex<HashMap<String, (Instant, Option<Track>)>>>;
type RadioContinuationCache = Arc<Mutex<HashMap<String, (Instant, String)>>>;
type BrowseIdResolveCache = Arc<Mutex<HashMap<String, (Instant, String)>>>;
type HomeChipsCache = Arc<Mutex<Option<(Instant, Vec<MoodChip>, Vec<HomeShelf>)>>>;

const MAX_PLAYLIST_CACHE_ENTRIES: usize = 48;
const MAX_RESOLVE_ID_CACHE_ENTRIES: usize = 128;

fn insert_bounded_id_cache(
    cache: &mut HashMap<String, (Instant, String)>,
    key: String,
    browse_id: String,
) {
    if !cache.contains_key(&key) && cache.len() >= MAX_RESOLVE_ID_CACHE_ENTRIES {
        if let Some(oldest_key) = cache
            .iter()
            .min_by_key(|(_, (ts, _))| *ts)
            .map(|(k, _)| k.clone())
        {
            cache.remove(&oldest_key);
        }
    }
    cache.insert(key, (Instant::now(), browse_id));
}

fn insert_bounded_playlist_cache(
    cache: &mut HashMap<String, (Instant, Vec<Track>)>,
    browse_id: String,
    tracks: Vec<Track>,
) {
    if !cache.contains_key(&browse_id) && cache.len() >= MAX_PLAYLIST_CACHE_ENTRIES {
        if let Some(oldest_key) = cache
            .iter()
            .min_by_key(|(_, (ts, _))| *ts)
            .map(|(k, _)| k.clone())
        {
            cache.remove(&oldest_key);
        }
    }
    cache.insert(browse_id, (Instant::now(), tracks));
}

#[derive(Debug, Clone, Default)]
struct ChannelScope {
    page_id: Option<String>,
    data_sync_id: Option<String>,
}

fn normalize_ytm_language(lang: &str) -> &'static str {
    let trimmed = lang.trim().to_ascii_lowercase();
    if trimmed.starts_with("tr") {
        "tr"
    } else if trimmed.starts_with("ru") {
        "ru"
    } else {
        "en"
    }
}

fn normalize_ytm_region(raw: &str) -> Option<String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    let clean = trimmed.split('.').next().unwrap_or(trimmed);
    let clean = clean.split('@').next().unwrap_or(clean);
    if let Some((_, country)) = clean.split_once(['-', '_']) {
        let cc = country.trim().to_ascii_uppercase();
        if cc.len() == 2 && cc.chars().all(|c| c.is_ascii_alphabetic()) {
            return Some(cc);
        }
    }
    let lower = clean.to_ascii_lowercase();
    if lower == "tr" {
        return Some("TR".to_string());
    }
    if lower == "ru" {
        return Some("RU".to_string());
    }
    if lower == "en" {
        return Some("US".to_string());
    }
    if clean.len() == 2 && clean.chars().all(|c| c.is_ascii_uppercase()) {
        return Some(clean.to_string());
    }
    None
}

fn detect_system_ytm_region() -> String {
    for key in ["LC_ALL", "LC_MESSAGES", "LANG"] {
        if let Ok(val) = std::env::var(key) {
            if let Some(cc) = normalize_ytm_region(&val) {
                return cc;
            }
        }
    }
    "US".to_string()
}

fn accept_language_header(lang: &str) -> &'static str {
    match lang {
        "tr" => "tr-TR,tr;q=0.9",
        "ru" => "ru-RU,ru;q=0.9",
        _ => "en-US,en;q=0.9",
    }
}

const MAX_WATCHTIME_TOKEN_ENTRIES: usize = 128;
const WATCHTIME_TOKEN_TTL: Duration = Duration::from_secs(2 * 60 * 60);

#[derive(Clone)]
struct CachedWatchtimeToken {
    base_url: String,
    cached_at: Instant,
}

#[derive(Clone)]
pub struct YtMusicClient {
    http: Client,
    cookies: ExtractedCookies,
    playlist_cache: PlaylistCache,
    artist_cache: ArtistCache,
    explicit_cache: ExplicitCache,
    radio_continuations: RadioContinuationCache,
    home_chips_cache: HomeChipsCache,
    artist_name_id_cache: BrowseIdResolveCache,
    album_browse_id_cache: BrowseIdResolveCache,
    history_feedback_tokens: Arc<RwLock<HashMap<String, Vec<String>>>>,
    not_interested_feedback_tokens: Arc<RwLock<HashMap<String, NotInterestedFeedbackToken>>>,
    not_interested_undo_tokens: Arc<RwLock<HashMap<String, String>>>,
    watchtime_tokens: Arc<Mutex<HashMap<String, CachedWatchtimeToken>>>,
    visitor_data: Arc<RwLock<Option<String>>>,
    channel_scope: Arc<RwLock<Option<ChannelScope>>>,
    scope_lock: Arc<Mutex<()>>,
    language: Arc<RwLock<String>>,
    region: Arc<RwLock<String>>,
}

impl YtMusicClient {
    pub fn new(http: Client, cookies: ExtractedCookies) -> Self {
        Self {
            http,
            cookies,
            playlist_cache: Arc::new(Mutex::new(HashMap::new())),
            artist_cache: Arc::new(Mutex::new(HashMap::new())),
            explicit_cache: Arc::new(Mutex::new(HashMap::new())),
            radio_continuations: Arc::new(Mutex::new(HashMap::new())),
            home_chips_cache: Arc::new(Mutex::new(None)),
            artist_name_id_cache: Arc::new(Mutex::new(HashMap::new())),
            album_browse_id_cache: Arc::new(Mutex::new(HashMap::new())),
            history_feedback_tokens: Arc::new(RwLock::new(HashMap::new())),
            not_interested_feedback_tokens: Arc::new(RwLock::new(HashMap::new())),
            not_interested_undo_tokens: Arc::new(RwLock::new(HashMap::new())),
            watchtime_tokens: Arc::new(Mutex::new(HashMap::new())),
            visitor_data: Arc::new(RwLock::new(None)),
            channel_scope: Arc::new(RwLock::new(None)),
            scope_lock: Arc::new(Mutex::new(())),
            language: Arc::new(RwLock::new("en".to_string())),
            region: Arc::new(RwLock::new(detect_system_ytm_region())),
        }
    }

    /// Returns this client configured with the normalized initial YouTube Music `hl` language
    /// (and inferred `gl` region when present).
    pub fn with_language(self, lang: &str) -> Self {
        if let Ok(mut guard) = self.language.try_write() {
            *guard = normalize_ytm_language(lang).to_string();
        }
        if let Some(cc) = normalize_ytm_region(lang) {
            if let Ok(mut guard) = self.region.try_write() {
                *guard = cc;
            }
        }
        self
    }

    /// Updates the active YouTube Music `hl` language (`"tr"`, `"ru"`, or `"en"`) and inferred
    /// `gl` region, clearing cached playlists and artist pages when the normalized language or
    /// region changes.
    pub async fn set_language(&self, lang: &str) {
        let normalized = normalize_ytm_language(lang);
        let language_changed = {
            let mut guard = self.language.write().await;
            if *guard == normalized {
                false
            } else {
                *guard = normalized.to_string();
                true
            }
        };
        let region_changed = if let Some(cc) = normalize_ytm_region(lang) {
            let mut guard = self.region.write().await;
            if *guard == cc {
                false
            } else {
                *guard = cc;
                true
            }
        } else {
            false
        };
        if language_changed || region_changed {
            self.playlist_cache.lock().await.clear();
            self.artist_cache.lock().await.clear();
            self.radio_continuations.lock().await.clear();
            *self.home_chips_cache.lock().await = None;
            self.artist_name_id_cache.lock().await.clear();
            self.album_browse_id_cache.lock().await.clear();
            self.history_feedback_tokens.write().await.clear();
            self.not_interested_feedback_tokens.write().await.clear();
            self.not_interested_undo_tokens.write().await.clear();
        }
    }

    async fn harvest_not_interested_tokens(&self, data: &Value) {
        let mut discovered = HashMap::new();
        collect_not_interested_feedback_tokens(data, &mut discovered);
        if discovered.is_empty() {
            return;
        }
        let mut guard = self.not_interested_feedback_tokens.write().await;
        for (video_id, tok) in discovered {
            if guard.len() >= 512 && !guard.contains_key(&video_id) {
                if let Some(evict_key) = guard.keys().next().cloned() {
                    guard.remove(&evict_key);
                }
            }
            guard.insert(video_id, tok);
        }
    }

    pub async fn invalidate_cache(&self, browse_id: Option<&str>) {
        let mut guard = self.playlist_cache.lock().await;
        match browse_id {
            Some(id) => {
                guard.remove(id);
                guard.remove(&format!("VL{id}"));
                if let Some(stripped) = id.strip_prefix("VL") {
                    guard.remove(stripped);
                }
            }
            None => {
                guard.clear();
                drop(guard);
                *self.home_chips_cache.lock().await = None;
            }
        }
    }

    pub fn is_authenticated(&self) -> bool {
        self.cookies.has_ytm_auth()
    }

    async fn ensure_channel_scope(&self) {
        if !self.is_authenticated() {
            return;
        }
        if self.channel_scope.read().await.is_some() {
            return;
        }
        let _guard = self.scope_lock.lock().await;
        if self.channel_scope.read().await.is_some() {
            return;
        }
        let detected = self.fetch_active_brand_scope().await;
        self.apply_brand_scope_result(detected).await;
    }

    async fn apply_brand_scope_result(&self, detected: Result<Option<ChannelScope>, ()>) {
        if let Ok(scope) = detected {
            *self.channel_scope.write().await = Some(scope.unwrap_or_default());
        }
    }

    async fn fetch_active_brand_scope(&self) -> Result<Option<ChannelScope>, ()> {
        let cookie_hdr = self.cookies.ytm_cookie_header().ok_or(())?;
        let auth_hdr = self
            .cookies
            .ytm_sapisidhash_for_origin("https://www.youtube.com")
            .ok_or(())?;
        let lang = self.language.read().await.clone();
        let resp = self
            .http
            .get("https://www.youtube.com/getAccountSwitcherEndpoint")
            .header("User-Agent", WEB_USER_AGENT)
            .header("Accept-Language", accept_language_header(&lang))
            .header("X-Origin", "https://www.youtube.com")
            .header("Referer", "https://www.youtube.com/")
            .header("X-Goog-AuthUser", "0")
            .header("Cookie", cookie_hdr)
            .header("Authorization", auth_hdr)
            .timeout(Duration::from_secs(4))
            .send()
            .await
            .map_err(|_| ())?;
        if !resp.status().is_success() {
            return Err(());
        }
        let raw = crate::providers::read_response_text_limited(resp, 2 * 1024 * 1024, "ytmusic")
            .await
            .map_err(|_| ())?;
        let body = raw
            .strip_prefix(")]}'\n")
            .or_else(|| raw.strip_prefix(")]}'"))
            .unwrap_or(&raw)
            .trim();
        let val: Value = serde_json::from_str(body).map_err(|_| ())?;
        Ok(find_selected_brand_scope(&val))
    }

    fn ensure_mutation_response_ok(response: &Value, action: &str) -> Result<()> {
        let has_error = response.get("error").is_some_and(|value| !value.is_null());
        let failed_status = response
            .get("status")
            .and_then(Value::as_str)
            .is_some_and(|status| status.eq_ignore_ascii_case("STATUS_FAILED"));
        if has_error || failed_status {
            return Err(anyhow!("YouTube Music rejected {action}"));
        }
        Ok(())
    }

    fn ensure_playlist_mutation_succeeded(response: &Value, action: &str) -> Result<()> {
        Self::ensure_mutation_response_ok(response, action)?;
        let succeeded = response.get("status").and_then(Value::as_str) == Some("STATUS_SUCCEEDED");
        if !succeeded {
            return Err(anyhow!("YouTube Music rejected {action}"));
        }
        Ok(())
    }

    fn ensure_feedback_succeeded(response: &Value, action: &str) -> Result<()> {
        Self::ensure_mutation_response_ok(response, action)?;
        let processed = response
            .get("feedbackResponses")
            .and_then(Value::as_array)
            .filter(|responses| !responses.is_empty())
            .is_some_and(|responses| {
                responses
                    .iter()
                    .all(|entry| entry.get("isProcessed").and_then(Value::as_bool) == Some(true))
            });
        if !processed {
            return Err(anyhow!("YouTube Music rejected {action}"));
        }
        Ok(())
    }

    fn is_valid_browse_response(response: &Result<Value>) -> bool {
        response
            .as_ref()
            .is_ok_and(|data| data.get("error").is_none_or(Value::is_null))
    }

    fn should_cache_playlist_tracks(
        pagination_complete: bool,
        remaining_continuation: Option<&str>,
    ) -> bool {
        pagination_complete && remaining_continuation.is_none()
    }

    async fn post(&self, endpoint: &str, mut body: Value) -> Result<Value> {
        if self.is_authenticated() {
            self.ensure_channel_scope().await;
        }
        let lang = self.language.read().await.clone();
        let region = self.region.read().await.clone();
        let visitor = self.visitor_data.read().await.clone();
        let scope = self.channel_scope.read().await.clone().unwrap_or_default();

        if let Some(client) = body
            .pointer_mut("/context/client")
            .and_then(Value::as_object_mut)
        {
            client.insert("hl".to_string(), json!(lang));
            client.insert("gl".to_string(), json!(region));
            if let Some(ref v) = visitor {
                client.insert("visitorData".to_string(), json!(v));
            }
        }
        if let Some(ref dsid) = scope.data_sync_id {
            if let Some(ctx) = body.get_mut("context").and_then(Value::as_object_mut) {
                ctx.insert(
                    "user".to_string(),
                    json!({ "lockedSafetyMode": false, "onBehalfOfUser": dsid }),
                );
            }
        }

        let url = format!("{INNERTUBE_BASE}/{endpoint}?prettyPrint=false");
        let mut req = self
            .http
            .post(&url)
            .header("Content-Type", "application/json")
            .header("User-Agent", WEB_USER_AGENT)
            .header("Accept-Language", accept_language_header(&lang))
            .header("Origin", "https://music.youtube.com")
            .header("X-Origin", "https://music.youtube.com")
            .header("Referer", "https://music.youtube.com/")
            .header("X-YouTube-Client-Name", "67")
            .header("X-YouTube-Client-Version", WEB_REMIX_VERSION)
            .json(&body);

        if let Some(ref v) = visitor {
            req = req.header("X-Goog-Visitor-Id", v);
        }

        if let (Some(cookie_hdr), Some(auth_hdr)) = (
            self.cookies.ytm_cookie_header(),
            self.cookies.ytm_sapisidhash(),
        ) {
            req = req
                .header("Cookie", cookie_hdr)
                .header("Authorization", auth_hdr)
                .header("X-Goog-AuthUser", "0");
            if let Some(ref page_id) = scope.page_id {
                req = req.header("X-Goog-PageId", page_id);
            }
        }

        if let Some(rem) = crate::http::check_host_cooldown("music.youtube.com") {
            return Err(CoreError::rate_limited(
                Some(rem),
                "YouTube Music rate-limit cooldown active",
            )
            .into());
        }

        let resp = req.send().await?;
        if resp.status() == reqwest::StatusCode::TOO_MANY_REQUESTS {
            let retry_after = crate::http::parse_retry_after(resp.headers());
            let cooldown = retry_after.unwrap_or(std::time::Duration::from_secs(15));
            crate::http::record_host_cooldown("music.youtube.com", cooldown);
            return Err(CoreError::rate_limited(
                retry_after.or(Some(cooldown)),
                "HTTP 429 from YouTube Music",
            )
            .into());
        }
        if !resp.status().is_success() {
            return Err(anyhow!("YouTube Music API HTTP {}", resp.status()));
        }
        let data: Value =
            crate::providers::read_response_json_limited(resp, 16 * 1024 * 1024, "ytmusic").await?;
        if self.visitor_data.read().await.is_none() {
            if let Some(v) = data
                .pointer("/responseContext/visitorData")
                .and_then(Value::as_str)
                .filter(|s| !s.is_empty())
            {
                *self.visitor_data.write().await = Some(v.to_string());
            }
        }
        Ok(data)
    }

    async fn base_context(&self) -> Value {
        let lang = self.language.read().await.clone();
        let region = self.region.read().await.clone();
        json!({
            "context": {
                "client": {
                    "clientName": "WEB_REMIX",
                    "clientVersion": WEB_REMIX_VERSION,
                    "hl": lang,
                    "gl": region
                }
            }
        })
    }

    pub async fn fetch_account_profile(&self) -> Result<YtAccountProfile> {
        if !self.is_authenticated() {
            return Err(anyhow!("Not signed in to YouTube Music"));
        }
        let data = self
            .post("account/account_menu", self.base_context().await)
            .await?;
        parse_account_profile_json(&data)
            .ok_or_else(|| anyhow!("Could not read YouTube Music profile from session cookies"))
    }
}

fn find_selected_brand_scope(val: &Value) -> Option<ChannelScope> {
    fn walk(node: &Value, out: &mut Vec<ChannelScope>) {
        match node {
            Value::Object(map) => {
                if let Some(item) = map.get("accountItem") {
                    if item.get("isSelected").and_then(Value::as_bool) == Some(true) {
                        let page_id = find_nested_string(item, "pageId");
                        let data_sync_id = find_nested_string(item, "datasyncIdToken")
                            .map(|s| normalize_datasync_id(&s));
                        if page_id.is_some() {
                            out.push(ChannelScope {
                                page_id,
                                data_sync_id,
                            });
                        }
                    }
                }
                for v in map.values() {
                    walk(v, out);
                }
            }
            Value::Array(arr) => {
                for v in arr {
                    walk(v, out);
                }
            }
            _ => {}
        }
    }

    let mut found = Vec::new();
    walk(val, &mut found);
    found.into_iter().next()
}

fn find_nested_string(val: &Value, key: &str) -> Option<String> {
    match val {
        Value::Object(map) => {
            if let Some(s) = map.get(key).and_then(Value::as_str) {
                if !s.trim().is_empty() {
                    return Some(s.trim().to_string());
                }
            }
            map.values().find_map(|v| find_nested_string(v, key))
        }
        Value::Array(arr) => arr.iter().find_map(|v| find_nested_string(v, key)),
        _ => None,
    }
}

fn normalize_datasync_id(raw: &str) -> String {
    let trimmed = raw.trim();
    match trimmed.split_once("||") {
        Some((left, "")) => left.to_string(),
        _ => trimmed.to_string(),
    }
}
