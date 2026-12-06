//! YouTube Music client for Sonata, built on the authenticated InnerTube web API.
//!
//! 1. **Client & Auth**: `YtMusicClient` signs requests with the extracted cookies (`SAPISIDHASH`) and
//!    keeps short-lived in-memory response caches.
//! 2. **Library & Playlists**: library playlists and progressively paginated playlist tracks.
//! 3. **Discovery**: account profile, home-feed shelves and cards, artist pages, and song search.
//! 4. **Mutations**: like/unlike, add or remove playlist items, and playlist creation.
//! 5. **Lyrics**: native YouTube Music lyrics lookup used by the lyrics chain.
//! 6. **Response Parsing**: tolerant JSON-tree parsers (`parse_home_shelves_json`,
//!    `parse_account_profile_json`, `parse_artist_page_json`) covered by unit tests.

use crate::auth::ExtractedCookies;
use crate::providers::{Playlist, ProviderSource, Track};
use anyhow::{anyhow, Result};
use regex::Regex;
use reqwest::Client;
use serde_json::{json, Value};
use std::collections::HashMap;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, OnceLock};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
use tokio::sync::{Mutex, RwLock};

pub mod album;
pub mod browse;
mod parsers;
pub mod search;

pub use album::{parse_album_detail_json, AlbumDetail, ParsedAlbumDetail};
pub use browse::{
    parse_artist_banner_url_json, parse_cards_tree_json, parse_mood_chips_json,
    parse_mood_tiles_json, MoodCategoryTile, MoodChip, ParsedCollection,
};
use parsers::{
    apply_collection_backfill, collect_history_feedback_tokens,
    collect_not_interested_feedback_tokens, collect_playlists, collect_tracks,
    extract_search_album_browse_id, extract_search_artist_browse_id, extract_undo_feedback_token,
    find_artist_songs_endpoint, find_automix_endpoint, find_collection_header,
    find_description_text, find_home_continuation, find_mplyt_browse_id, find_radio_continuation,
    find_shelf_continuation, is_excluded_shelf_title, merge_home_shelves, CollectionHeader,
    NotInterestedFeedbackToken,
};
pub use parsers::{
    build_sync_segments_from_offtopic, parse_account_profile_json, parse_artist_page_json,
    parse_home_shelves_json, parse_music_video_counterpart_json, MusicVideoCandidate,
    MusicVideoSyncSegment,
};
pub use search::{parse_rich_search_json, parse_search_suggestions_json, RichSearchResult};
const INNERTUBE_BASE: &str = "https://music.youtube.com/youtubei/v1";
const WEB_REMIX_VERSION: &str = "1.20250401.01.00";
const WEB_USER_AGENT: &str =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/141.0.0.0 Safari/537.36";

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct YtAccountProfile {
    pub name: String,
    pub email: Option<String>,
    pub handle: Option<String>,
    pub avatar_url: Option<String>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum HomeCardKind {
    Playlist,
    Album,
    Artist,
    Song,
    Video,
    Mood,
}

#[derive(Debug, Clone)]
pub struct HomeCard {
    pub kind: HomeCardKind,
    pub id: String,
    pub title: String,
    pub subtitle: String,
    pub thumbnail_url: Option<String>,
    pub track: Option<Track>,
}

#[derive(Debug, Clone)]
pub struct HomeShelf {
    pub title: String,
    pub tracks: Vec<Track>,
    pub cards: Vec<HomeCard>,
}

#[derive(Debug, Clone, Default)]
pub struct ArtistPage {
    pub id: String,
    pub channel_id: Option<String>,
    pub is_subscribed: bool,
    pub name: String,
    pub subtitle: String,
    pub description: Option<String>,
    pub subscribers: Option<String>,
    pub monthly_listeners: Option<String>,
    pub thumbnail_url: Option<String>,
    pub shuffle_playlist_id: Option<String>,
    pub radio_playlist_id: Option<String>,
    pub latest_release: Option<HomeCard>,
    pub popular_tracks: Vec<Track>,
    pub releases: Vec<HomeCard>,
    pub related_artists: Vec<HomeCard>,
}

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

    /// Returns this client configured with an explicit ISO-3166 alpha-2 `gl` region code.
    pub fn with_region(self, gl: &str) -> Self {
        if let Some(cc) = normalize_ytm_region(gl) {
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

    /// Updates the active ISO-3166 alpha-2 `gl` region code.
    pub async fn set_region(&self, gl: &str) {
        if let Some(cc) = normalize_ytm_region(gl) {
            let mut guard = self.region.write().await;
            if *guard != cc {
                *guard = cc;
                drop(guard);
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

        let resp = req.send().await?;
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

    pub async fn fetch_library_playlists(&self) -> Result<Vec<Playlist>> {
        if !self.is_authenticated() {
            return Ok(Vec::new());
        }

        let mut playlists = vec![Playlist {
            id: "VLLM".to_string(),
            name: "Liked Music".to_string(),
            source: ProviderSource::YouTubeMusic,
            track_count: None,
            thumbnail_url: None,
            is_owned: false,
        }];

        let mut body = self.base_context().await;
        body["browseId"] = json!("FEmusic_liked_playlists");
        let data = self.post("browse", body).await?;
        collect_playlists(&data, &mut playlists);

        let mut cont = find_shelf_continuation(&data).or_else(|| find_home_continuation(&data));
        for _ in 0..8 {
            let Some(token) = cont.take() else { break };
            let mut next_body = self.base_context().await;
            next_body["continuation"] = json!(token);
            let Ok(page) = self.post("browse", next_body).await else {
                break;
            };
            let before = playlists.len();
            collect_playlists(&page, &mut playlists);
            let next_cont =
                find_shelf_continuation(&page).or_else(|| find_home_continuation(&page));
            if next_cont.as_deref() == Some(token.as_str()) || playlists.len() == before {
                break;
            }
            cont = next_cont;
        }

        if playlists.len() <= 1 {
            let mut landing_body = self.base_context().await;
            landing_body["browseId"] = json!("FEmusic_library_landing");
            if let Ok(landing) = self.post("browse", landing_body).await {
                collect_playlists(&landing, &mut playlists);
            }
        }

        // Deduplicate preserving order
        let mut seen = std::collections::HashSet::new();
        playlists.retain(|p| seen.insert(p.id.clone()));
        Ok(playlists)
    }

    pub async fn fetch_playlist_tracks_progressive<F>(
        &self,
        browse_or_id: &str,
        mut on_batch: F,
    ) -> Result<()>
    where
        F: FnMut(Vec<Track>, bool) + Send,
    {
        let browse_id = if browse_or_id.starts_with("VL")
            || browse_or_id.starts_with("FE")
            || browse_or_id.starts_with("MPRE")
        {
            browse_or_id.to_string()
        } else {
            format!("VL{browse_or_id}")
        };

        {
            let guard = self.playlist_cache.lock().await;
            if let Some((at, cached)) = guard.get(&browse_id) {
                if at.elapsed() < Duration::from_secs(10 * 60) {
                    on_batch(cached.clone(), true);
                    return Ok(());
                }
            }
        }

        let mut body = self.base_context().await;
        body["browseId"] = json!(browse_id);
        let browse_res = self.post("browse", body).await;
        let browse_succeeded = Self::is_valid_browse_response(&browse_res);

        let mut header = CollectionHeader::default();
        let mut page1 = Vec::new();
        let mut cont = None;

        if let Ok(data) = browse_res {
            header = find_collection_header(&data);
            collect_tracks(&data, &mut page1);
            cont = find_shelf_continuation(&data);
        }

        // Personal mixes / radio playlists (e.g. RDTMAK*, RDAMVM*, RDCLAK*, OLAK*) often
        // resolve via the `next` watch-playlist endpoint rather than `browse`.
        let mut used_next_endpoint = false;
        if page1.is_empty() {
            let raw_playlist_id = browse_id.strip_prefix("VL").unwrap_or(&browse_id);
            let mut next_body = self.base_context().await;
            next_body["playlistId"] = json!(raw_playlist_id);
            next_body["isAudioOnly"] = json!(true);
            next_body["enablePersistentPlaylistPanel"] = json!(true);
            next_body["tunerSettingValue"] = json!("AUTOMIX_SETTING_NORMAL");
            if let Ok(next_data) = self.post("next", next_body).await {
                collect_tracks(&next_data, &mut page1);
                cont = find_radio_continuation(&next_data)
                    .or_else(|| find_shelf_continuation(&next_data));
                used_next_endpoint = !page1.is_empty();
            }
        }

        if page1.is_empty() && cont.is_none() && !browse_succeeded {
            return Err(anyhow!(
                "YouTube Music returned no tracks for collection {browse_id}"
            ));
        }

        apply_collection_backfill(&mut page1, &browse_id, &header);
        on_batch(page1.clone(), true);

        let mut all_tracks = page1;
        let cont_endpoint = if used_next_endpoint { "next" } else { "browse" };
        let mut pagination_complete = true;
        for _ in 0..3 {
            let Some(token) = cont.take() else { break };
            let mut next_body = self.base_context().await;
            next_body["continuation"] = json!(token);
            let Ok(Ok(page)) =
                tokio::time::timeout(Duration::from_secs(3), self.post(cont_endpoint, next_body))
                    .await
            else {
                pagination_complete = false;
                break;
            };
            let mut batch = Vec::new();
            collect_tracks(&page, &mut batch);
            if batch.is_empty() {
                pagination_complete = false;
                break;
            }
            apply_collection_backfill(&mut batch, &browse_id, &header);
            on_batch(batch.clone(), false);
            all_tracks.extend(batch);
            let next_cont = if used_next_endpoint {
                find_radio_continuation(&page).or_else(|| find_shelf_continuation(&page))
            } else {
                find_shelf_continuation(&page)
            };
            if next_cont.as_deref() == Some(token.as_str()) {
                pagination_complete = false;
                break;
            }
            cont = next_cont;
        }

        if Self::should_cache_playlist_tracks(pagination_complete, cont.as_deref()) {
            let mut guard = self.playlist_cache.lock().await;
            insert_bounded_playlist_cache(&mut guard, browse_id, all_tracks);
        }

        Ok(())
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

    pub async fn fetch_home_feed(&self) -> Result<Vec<HomeShelf>> {
        let mut home_body = self.base_context().await;
        home_body["browseId"] = json!("FEmusic_home");

        let home_data = self.post("browse", home_body).await?;
        self.harvest_not_interested_tokens(&home_data).await;
        let chips = parse_mood_chips_json(&home_data);
        let mut shelves = Vec::new();
        merge_home_shelves(&mut shelves, parse_home_shelves_json(&home_data));
        let mut cont = find_home_continuation(&home_data);

        // Follow at most one continuation page when initial Home response has fewer than 6 shelves
        // so cold opens finish in 1–2 round-trips instead of stalling on 4 sequential continuations.
        if shelves.len() < 6 {
            if let Some(token) = cont.take() {
                let mut next_body = self.base_context().await;
                next_body["continuation"] = json!(token);
                let page_res = if shelves.is_empty() {
                    self.post("browse", next_body).await.ok()
                } else {
                    tokio::time::timeout(Duration::from_secs(3), self.post("browse", next_body))
                        .await
                        .ok()
                        .and_then(Result::ok)
                };
                if let Some(page) = page_res {
                    self.harvest_not_interested_tokens(&page).await;
                    merge_home_shelves(&mut shelves, parse_home_shelves_json(&page));
                }
            }
        }

        shelves.retain(|s| !is_excluded_shelf_title(&s.title));
        if shelves.is_empty() {
            return Err(anyhow!("YouTube Music home feed returned no shelves"));
        }
        if !chips.items.is_empty() {
            *self.home_chips_cache.lock().await =
                Some((Instant::now(), chips.items, shelves.clone()));
        }
        Ok(shelves)
    }

    /// Fetch an artist only when YouTube Music supplied a concrete browse ID.
    pub async fn fetch_artist_page(&self, browse_id: &str) -> Result<ArtistPage> {
        {
            let guard = self.artist_cache.lock().await;
            if let Some((cached_at, cached)) = guard.get(browse_id) {
                if cached_at.elapsed() < Duration::from_secs(900) {
                    return Ok(cached.clone());
                }
            }
        }

        let mut body = self.base_context().await;
        body["browseId"] = json!(browse_id);
        let data = self.post("browse", body).await?;
        let mut page = parse_artist_page_json(browse_id, &data)
            .ok_or_else(|| anyhow!("YouTube Music artist page contained no usable content"))?;

        // Expand Top Songs past the preview rows only when the initial response has fewer than 10 tracks.
        if page.popular_tracks.len() < 10 {
            if let Some((songs_browse_id, songs_params)) = find_artist_songs_endpoint(&data) {
                let mut songs_body = self.base_context().await;
                songs_body["browseId"] = json!(songs_browse_id);
                if let Some(params) = songs_params {
                    songs_body["params"] = json!(params);
                }
                if let Ok(Ok(songs_data)) = tokio::time::timeout(
                    Duration::from_millis(2500),
                    self.post("browse", songs_body),
                )
                .await
                {
                    let mut full_tracks = Vec::new();
                    collect_tracks(&songs_data, &mut full_tracks);
                    if !full_tracks.is_empty() {
                        let mut seen = std::collections::HashSet::new();
                        let mut merged = Vec::new();
                        for t in page.popular_tracks.drain(..).chain(full_tracks) {
                            if !t.id.is_empty() && seen.insert(t.id.clone()) {
                                merged.push(t);
                                if merged.len() >= 24 {
                                    break;
                                }
                            }
                        }
                        page.popular_tracks = merged;
                    }
                }
            }
        }

        {
            let mut guard = self.artist_cache.lock().await;
            if guard.len() >= 32 {
                if let Some(oldest_key) = guard
                    .iter()
                    .min_by_key(|(_, (ts, _))| *ts)
                    .map(|(k, _)| k.clone())
                {
                    guard.remove(&oldest_key);
                }
            }
            guard.insert(browse_id.to_string(), (Instant::now(), page.clone()));
        }

        Ok(page)
    }

    /// Resolves a primary artist's `UC...` browse ID by querying YTM search with the Artists filter.
    pub async fn resolve_artist_browse_id(&self, name: &str) -> Result<Option<String>> {
        let primary = primary_artist_query(name);
        if primary.is_empty() {
            return Ok(None);
        }
        let cache_key = primary.to_ascii_lowercase();
        {
            let guard = self.artist_name_id_cache.lock().await;
            if let Some((ts, id)) = guard.get(&cache_key) {
                if ts.elapsed() < Duration::from_secs(30 * 60) {
                    return Ok(Some(id.clone()));
                }
            }
        }

        // Primary query with YouTube Music's Artists search filter.
        let mut body = self.base_context().await;
        body["query"] = json!(primary);
        body["params"] = json!("EgWKAQIgAWoKEAkQBRAKEAMQBA%3D%3D");
        let data = self.post("search", body).await?;
        if let Some(id) = extract_search_artist_browse_id(&data, &primary) {
            let mut guard = self.artist_name_id_cache.lock().await;
            insert_bounded_id_cache(&mut guard, cache_key, id.clone());
            return Ok(Some(id));
        }

        // Fallback to unfiltered search (Top Result card / linked artist run).
        let mut fallback = self.base_context().await;
        fallback["query"] = json!(primary);
        let fb_data = self.post("search", fallback).await?;
        let resolved = extract_search_artist_browse_id(&fb_data, &primary);
        if let Some(ref id) = resolved {
            let mut guard = self.artist_name_id_cache.lock().await;
            insert_bounded_id_cache(&mut guard, cache_key, id.clone());
        }
        Ok(resolved)
    }

    /// Resolves `name` to a `UC...` channel ID and fetches the full `ArtistPage`.
    pub async fn fetch_artist_by_name(&self, name: &str) -> Result<ArtistPage> {
        let browse_id = self
            .resolve_artist_browse_id(name)
            .await?
            .ok_or_else(|| anyhow!("No YouTube Music artist channel found for '{name}'"))?;
        self.fetch_artist_page(&browse_id).await
    }

    /// Fetches personalized up-next / radio queue tracks (`RDAMVM<video_id>`) via InnerTube `next`,
    /// following an `automixPreviewVideoRenderer` endpoint once if the initial panel has few tracks.
    pub async fn fetch_radio_queue(&self, video_id: &str) -> Result<Vec<Track>> {
        let mut body = self.base_context().await;
        body["videoId"] = json!(video_id);
        body["playlistId"] = json!(format!("RDAMVM{video_id}"));
        body["isAudioOnly"] = json!(true);
        body["enablePersistentPlaylistPanel"] = json!(true);
        body["tunerSettingValue"] = json!("AUTOMIX_SETTING_NORMAL");
        body["params"] = json!("wAEB");
        let data = self.post("next", body).await?;
        let mut tracks = Vec::new();
        collect_tracks(&data, &mut tracks);

        if tracks.len() < 10 {
            if let Some((automix_pid, automix_params)) = find_automix_endpoint(&data) {
                let mut follow = self.base_context().await;
                follow["videoId"] = json!(video_id);
                follow["playlistId"] = json!(automix_pid);
                follow["isAudioOnly"] = json!(true);
                follow["enablePersistentPlaylistPanel"] = json!(true);
                follow["tunerSettingValue"] = json!("AUTOMIX_SETTING_NORMAL");
                follow["params"] = json!(automix_params.as_deref().unwrap_or("wAEB"));
                if let Ok(Ok(more)) =
                    tokio::time::timeout(Duration::from_secs(5), self.post("next", follow)).await
                {
                    collect_tracks(&more, &mut tracks);
                }
            }
        }

        let mut seen = std::collections::HashSet::new();
        tracks.retain(|t| !t.id.is_empty() && seen.insert(t.id.clone()));
        Ok(tracks)
    }

    async fn fetch_next_panel_tracks(
        &self,
        video_id: Option<&str>,
        playlist_id: &str,
    ) -> Vec<Track> {
        let cache_key = format!("{}::{}", video_id.unwrap_or(""), playlist_id);
        let saved_cont = {
            let mut guard = self.radio_continuations.lock().await;
            guard.retain(|_, (ts, _)| ts.elapsed() < Duration::from_secs(1800));
            guard.get(&cache_key).map(|(_, tok)| tok.clone())
        };

        let mut body = self.base_context().await;
        let used_continuation = if let Some(ref cont_tok) = saved_cont {
            body["continuation"] = json!(cont_tok);
            true
        } else {
            if let Some(vid) = video_id.filter(|s| !s.is_empty()) {
                body["videoId"] = json!(vid);
            }
            body["playlistId"] = json!(playlist_id);
            body["isAudioOnly"] = json!(true);
            body["enablePersistentPlaylistPanel"] = json!(true);
            body["tunerSettingValue"] = json!("AUTOMIX_SETTING_NORMAL");
            if playlist_id.starts_with("RDAMVM") {
                body["params"] = json!("wAEB");
            }
            false
        };

        let mut data =
            match tokio::time::timeout(Duration::from_secs(6), self.post("next", body)).await {
                Ok(Ok(v)) => v,
                _ => {
                    if used_continuation {
                        self.radio_continuations.lock().await.remove(&cache_key);
                    }
                    return Vec::new();
                }
            };

        let mut tracks = Vec::new();
        collect_tracks(&data, &mut tracks);

        // If a stored continuation expired/returned empty, fall back to a fresh panel call once.
        if used_continuation && tracks.is_empty() {
            self.radio_continuations.lock().await.remove(&cache_key);
            let mut fresh = self.base_context().await;
            if let Some(vid) = video_id.filter(|s| !s.is_empty()) {
                fresh["videoId"] = json!(vid);
            }
            fresh["playlistId"] = json!(playlist_id);
            fresh["isAudioOnly"] = json!(true);
            fresh["enablePersistentPlaylistPanel"] = json!(true);
            fresh["tunerSettingValue"] = json!("AUTOMIX_SETTING_NORMAL");
            if playlist_id.starts_with("RDAMVM") {
                fresh["params"] = json!("wAEB");
            }
            if let Ok(Ok(v)) =
                tokio::time::timeout(Duration::from_secs(6), self.post("next", fresh)).await
            {
                data = v;
                collect_tracks(&data, &mut tracks);
            }
        }

        let mut next_cont = find_radio_continuation(&data);

        if tracks.len() < 10 {
            if let Some((automix_pid, automix_params)) = find_automix_endpoint(&data) {
                let mut follow = self.base_context().await;
                if let Some(vid) = video_id.filter(|s| !s.is_empty()) {
                    follow["videoId"] = json!(vid);
                }
                follow["playlistId"] = json!(automix_pid);
                follow["isAudioOnly"] = json!(true);
                follow["enablePersistentPlaylistPanel"] = json!(true);
                follow["tunerSettingValue"] = json!("AUTOMIX_SETTING_NORMAL");
                if let Some(p) = automix_params.as_deref().filter(|s| !s.is_empty()) {
                    follow["params"] = json!(p);
                } else if automix_pid.starts_with("RDAMVM") {
                    follow["params"] = json!("wAEB");
                }
                if let Ok(Ok(more)) =
                    tokio::time::timeout(Duration::from_secs(5), self.post("next", follow)).await
                {
                    collect_tracks(&more, &mut tracks);
                    if let Some(tok) = find_radio_continuation(&more) {
                        next_cont = Some(tok);
                    }
                }
            }
        }

        {
            let mut guard = self.radio_continuations.lock().await;
            if let Some(tok) = next_cont {
                if guard.len() >= 64 {
                    if let Some(oldest) = guard
                        .iter()
                        .min_by_key(|(_, (ts, _))| *ts)
                        .map(|(k, _)| k.clone())
                    {
                        guard.remove(&oldest);
                    }
                }
                guard.insert(cache_key, (Instant::now(), tok));
            } else if used_continuation {
                guard.remove(&cache_key);
            }
        }

        let mut seen = std::collections::HashSet::new();
        tracks.retain(|t| !t.id.is_empty() && seen.insert(t.id.clone()));
        tracks
    }

    /// Fetches personalized endless continuation tracks from multiple bounded signals:
    /// optional playlist automix (`RDAMPL<id>` / `RD*`), primary seed radio (`RDAMVM<seed1>`),
    /// and optional complementary seed radio (`RDAMVM<seed2>`), ranked and artist-diversified.
    pub async fn fetch_endless_radio_queue(
        &self,
        seed_video_ids: &[String],
        playlist_id: Option<&str>,
        exclude_video_ids: &[String],
        preferred_artists: &[String],
    ) -> Result<Vec<Track>> {
        let mut valid_seeds: Vec<String> = Vec::new();
        for raw in seed_video_ids {
            let clean = raw.trim();
            if is_valid_ytm_video_id(clean) && !valid_seeds.iter().any(|s| s == clean) {
                valid_seeds.push(clean.to_string());
                if valid_seeds.len() >= 2 {
                    break;
                }
            }
        }

        let automix_playlist = playlist_id.and_then(normalize_endless_playlist_id);
        let primary_seed = valid_seeds.first().cloned();
        let secondary_seed = valid_seeds.get(1).cloned();

        let (playlist_batch, primary_batch, secondary_batch) = tokio::join!(
            async {
                if let Some(ref pid) = automix_playlist {
                    self.fetch_next_panel_tracks(primary_seed.as_deref(), pid)
                        .await
                } else {
                    Vec::new()
                }
            },
            async {
                if let Some(ref seed) = primary_seed {
                    self.fetch_next_panel_tracks(Some(seed), &format!("RDAMVM{seed}"))
                        .await
                } else {
                    Vec::new()
                }
            },
            async {
                if let Some(ref seed) = secondary_seed {
                    self.fetch_next_panel_tracks(Some(seed), &format!("RDAMVM{seed}"))
                        .await
                } else {
                    Vec::new()
                }
            }
        );

        let batches = [
            (true, playlist_batch),
            (false, primary_batch),
            (false, secondary_batch),
        ];

        Ok(rank_and_diversify_recommendations(
            &batches,
            &valid_seeds,
            exclude_video_ids,
            preferred_artists,
            15,
        ))
    }

    /// Reports track playback start (`cmt=0`) to YouTube Music (`playbackTracking`).
    /// Does NOT fabricate a completed 35s watchtime on start so quickly-skipped tracks never
    /// poison the user's YouTube Music taste profile; call [`Self::report_watchtime`] after real listening.
    pub async fn report_playback(
        &self,
        video_id: &str,
        _playlist_id: Option<&str>,
        duration_secs: Option<u64>,
    ) -> Result<()> {
        if !self.is_authenticated() {
            return Ok(());
        }
        let clean_vid = video_id.trim();
        if !is_valid_ytm_video_id(clean_vid) {
            return Ok(());
        }

        // Report only the individual played song to YouTube Music history (never attach playlistId).
        let mut body = self.base_context().await;
        body["videoId"] = json!(clean_vid);
        body["contentCheckOk"] = json!(true);
        body["racyCheckOk"] = json!(true);

        let data = self.post("player", body).await?;

        if let Some(wt_base) = data
            .pointer("/playbackTracking/videostatsWatchtimeUrl/baseUrl")
            .and_then(Value::as_str)
            .filter(|s| !s.is_empty())
        {
            self.cache_watchtime_token(clean_vid, wt_base.to_string())
                .await;
        }

        let Some(pb_base) = data
            .pointer("/playbackTracking/videostatsPlaybackUrl/baseUrl")
            .and_then(Value::as_str)
            .filter(|s| !s.is_empty())
        else {
            tracing::debug!(
                video_id = %clean_vid,
                "YTM player response omitted videostatsPlaybackUrl"
            );
            return Ok(());
        };

        let cpn = generate_cpn();
        let lang = self.language.read().await.clone();
        let region = self.region.read().await.clone();
        let playback_url = build_videostats_url_with_region(
            pb_base,
            &cpn,
            None,
            duration_secs,
            None,
            &lang,
            &region,
        );
        self.send_videostats_get(&playback_url).await?;
        Ok(())
    }

    async fn cache_watchtime_token(&self, video_id: &str, base_url: String) {
        let mut cache = self.watchtime_tokens.lock().await;
        cache.retain(|_, entry| entry.cached_at.elapsed() < WATCHTIME_TOKEN_TTL);
        if cache.len() >= MAX_WATCHTIME_TOKEN_ENTRIES && !cache.contains_key(video_id) {
            if let Some(oldest_key) = cache
                .iter()
                .min_by_key(|(_, entry)| entry.cached_at)
                .map(|(key, _)| key.clone())
            {
                cache.remove(&oldest_key);
            }
        }
        cache.insert(
            video_id.to_string(),
            CachedWatchtimeToken {
                base_url,
                cached_at: Instant::now(),
            },
        );
    }

    async fn take_cached_watchtime_token(&self, video_id: &str) -> Option<String> {
        let mut cache = self.watchtime_tokens.lock().await;
        cache.retain(|_, entry| entry.cached_at.elapsed() < WATCHTIME_TOKEN_TTL);
        cache.remove(video_id).map(|entry| entry.base_url)
    }

    /// Reports real accumulated listening duration (`watchtime` with `final=1`) to YouTube Music
    /// once the listener crosses a real engagement threshold (e.g. >= 30s or >= 50%).
    pub async fn report_watchtime(
        &self,
        video_id: &str,
        listened_secs: u64,
        duration_secs: Option<u64>,
    ) -> Result<()> {
        if !self.is_authenticated() || listened_secs < 10 {
            return Ok(());
        }
        let clean_vid = video_id.trim();
        if !is_valid_ytm_video_id(clean_vid) {
            return Ok(());
        }
        let wt_base = if let Some(cached) = self.take_cached_watchtime_token(clean_vid).await {
            cached
        } else {
            let mut body = self.base_context().await;
            body["videoId"] = json!(clean_vid);
            body["contentCheckOk"] = json!(true);
            body["racyCheckOk"] = json!(true);
            let data = self.post("player", body).await?;
            let Some(wt_base) = data
                .pointer("/playbackTracking/videostatsWatchtimeUrl/baseUrl")
                .and_then(Value::as_str)
                .filter(|s| !s.is_empty())
                .map(str::to_string)
            else {
                return Ok(());
            };
            wt_base
        };
        let cpn = generate_cpn();
        let lang = self.language.read().await.clone();
        let region = self.region.read().await.clone();
        let effective_secs = duration_secs
            .filter(|&d| d > 0)
            .map_or(listened_secs, |d| listened_secs.min(d))
            .max(5);
        let watchtime_url = build_videostats_url_with_region(
            &wt_base,
            &cpn,
            None,
            duration_secs,
            Some(effective_secs),
            &lang,
            &region,
        );
        self.send_videostats_get(&watchtime_url).await
    }

    async fn send_videostats_get(&self, url: &str) -> Result<()> {
        let parsed_url = validate_videostats_url(url)?;
        let lang = self.language.read().await.clone();
        let visitor = self.visitor_data.read().await.clone();
        let scope = self.channel_scope.read().await.clone().unwrap_or_default();

        let mut req = no_redirect_http_client()?
            .get(parsed_url)
            .header("User-Agent", WEB_USER_AGENT)
            .header("Accept-Language", accept_language_header(&lang))
            .header("Origin", "https://music.youtube.com")
            .header("X-Origin", "https://music.youtube.com")
            .header("Referer", "https://music.youtube.com/")
            .header("X-YouTube-Client-Name", "67")
            .header("X-YouTube-Client-Version", WEB_REMIX_VERSION)
            .timeout(Duration::from_secs(6));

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

        let resp = req.send().await?;
        if !resp.status().is_success() {
            return Err(anyhow!("YouTube Music telemetry HTTP {}", resp.status()));
        }
        Ok(())
    }

    pub async fn fetch_native_lyrics(&self, video_id: &str) -> Option<String> {
        let mut body = self.base_context().await;
        body["videoId"] = json!(video_id);
        let next = self.post("next", body).await.ok()?;
        let lyrics_browse_id = find_mplyt_browse_id(&next)?;
        let mut b_body = self.base_context().await;
        b_body["browseId"] = json!(lyrics_browse_id);
        let page = self.post("browse", b_body).await.ok()?;
        find_description_text(&page)
    }

    pub async fn set_like_status(&self, video_id: &str, like: bool) -> Result<()> {
        if !self.is_authenticated() {
            return Err(anyhow!("Sign in to YouTube Music in your browser first"));
        }
        let video_id = video_id.trim();
        if video_id.is_empty() {
            return Err(anyhow!("Missing target video ID"));
        }
        let endpoint = if like { "like/like" } else { "like/removelike" };
        let mut body = self.base_context().await;
        body["target"] = json!({ "videoId": video_id });
        let resp = self.post(endpoint, body).await?;
        Self::ensure_mutation_response_ok(&resp, "track like update")?;
        self.invalidate_cache(Some("VLLM")).await;
        Ok(())
    }

    pub async fn add_to_playlist(&self, playlist_browse_id: &str, video_id: &str) -> Result<()> {
        self.add_tracks_to_playlist(playlist_browse_id, &[video_id.to_string()])
            .await
    }

    /// Appends one or more tracks to a YouTube Music playlist (`browse/edit_playlist`),
    /// routing `"VLLM"` / `"LM"` to `like/like`.
    pub async fn add_tracks_to_playlist(
        &self,
        playlist_browse_id: &str,
        video_ids: &[String],
    ) -> Result<()> {
        if !self.is_authenticated() {
            return Err(anyhow!("Sign in to YouTube Music in your browser first"));
        }
        let mut unique_ids = Vec::new();
        let mut seen = std::collections::HashSet::new();
        for id in video_ids {
            let clean = id.trim();
            if !clean.is_empty() && seen.insert(clean.to_string()) {
                unique_ids.push(clean.to_string());
            }
        }
        if unique_ids.is_empty() {
            return Ok(());
        }

        let raw_id = playlist_browse_id
            .trim()
            .strip_prefix("VL")
            .unwrap_or(playlist_browse_id.trim());
        if raw_id.is_empty() {
            return Err(anyhow!("Missing target playlist ID"));
        }
        if raw_id == "LM" {
            for vid in &unique_ids {
                self.set_like_status(vid, true).await?;
            }
            return Ok(());
        }

        let actions: Vec<Value> = unique_ids
            .iter()
            .map(|vid| {
                json!({
                    "action": "ACTION_ADD_VIDEO",
                    "addedVideoId": vid
                })
            })
            .collect();
        let mut body = self.base_context().await;
        body["playlistId"] = json!(raw_id);
        body["actions"] = json!(actions);
        let resp = self.post("browse/edit_playlist", body).await?;
        Self::ensure_playlist_mutation_succeeded(&resp, "playlist update")?;
        self.invalidate_cache(Some(raw_id)).await;
        Ok(())
    }

    pub async fn remove_from_playlist(
        &self,
        playlist_browse_id: &str,
        video_id: &str,
        set_video_id: &str,
    ) -> Result<()> {
        if !self.is_authenticated() {
            return Err(anyhow!("Sign in to YouTube Music in your browser first"));
        }
        let raw_id = playlist_browse_id
            .trim()
            .strip_prefix("VL")
            .unwrap_or(playlist_browse_id.trim());
        let clean_video_id = video_id.trim();
        let clean_set_video_id = set_video_id.trim();
        if raw_id.is_empty() || clean_video_id.is_empty() {
            return Err(anyhow!("Missing playlist or video ID"));
        }
        if raw_id == "LM" {
            self.set_like_status(clean_video_id, false).await?;
            return Ok(());
        }
        if clean_set_video_id.is_empty() {
            return Err(anyhow!("Missing playlist item ID"));
        }
        let mut body = self.base_context().await;
        body["playlistId"] = json!(raw_id);
        body["actions"] = json!([{
            "action": "ACTION_REMOVE_VIDEO",
            "removedVideoId": clean_video_id,
            "setVideoId": clean_set_video_id
        }]);
        let resp = self.post("browse/edit_playlist", body).await?;
        Self::ensure_playlist_mutation_succeeded(&resp, "playlist item removal")?;
        self.invalidate_cache(Some(raw_id)).await;
        Ok(())
    }

    fn build_move_playlist_track_action(
        set_video_id: &str,
        successor_set_video_id: Option<&str>,
    ) -> Value {
        let mut action = json!({
            "action": "ACTION_MOVE_VIDEO_BEFORE",
            "setVideoId": set_video_id.trim(),
        });
        if let Some(succ) = successor_set_video_id
            .map(str::trim)
            .filter(|s| !s.is_empty())
        {
            action["movedSetVideoIdSuccessor"] = json!(succ);
        }
        action
    }

    /// Reorders a track within a YouTube Music playlist (`ACTION_MOVE_VIDEO_BEFORE`).
    /// When `successor_set_video_id` is `None`, the track is moved to the end of the playlist.
    pub async fn move_playlist_track(
        &self,
        playlist_browse_id: &str,
        set_video_id: &str,
        successor_set_video_id: Option<&str>,
    ) -> Result<()> {
        if !self.is_authenticated() {
            return Err(anyhow!("Sign in to YouTube Music in your browser first"));
        }
        let raw_id = playlist_browse_id
            .trim()
            .strip_prefix("VL")
            .unwrap_or(playlist_browse_id.trim());
        if raw_id.is_empty() || raw_id == "LM" {
            return Err(anyhow!("This playlist cannot be reordered"));
        }
        let clean_set_video_id = set_video_id.trim();
        if clean_set_video_id.is_empty() {
            return Err(anyhow!("Missing playlist item ID"));
        }
        let mut body = self.base_context().await;
        body["playlistId"] = json!(raw_id);
        body["actions"] = json!([Self::build_move_playlist_track_action(
            clean_set_video_id,
            successor_set_video_id
        )]);
        let resp = self.post("browse/edit_playlist", body).await?;
        Self::ensure_playlist_mutation_succeeded(&resp, "playlist item reorder")?;
        self.invalidate_cache(Some(raw_id)).await;
        Ok(())
    }

    pub async fn create_playlist(&self, title: &str) -> Result<String> {
        let created = self.create_playlist_with_tracks(title, "", &[]).await?;
        Ok(created.strip_prefix("VL").unwrap_or(&created).to_string())
    }

    /// Creates a private YouTube Music playlist and optionally seeds it with `video_ids`,
    /// returning the normalized `VL...` browse ID.
    pub async fn create_playlist_with_tracks(
        &self,
        title: &str,
        description: &str,
        video_ids: &[String],
    ) -> Result<String> {
        if !self.is_authenticated() {
            return Err(anyhow!("Sign in to YouTube Music in your browser first"));
        }
        let clean_title = title.trim();
        if clean_title.is_empty() {
            return Err(anyhow!("Playlist title cannot be empty"));
        }
        let mut clean_ids = Vec::new();
        let mut seen = std::collections::HashSet::new();
        for id in video_ids {
            let trimmed = id.trim();
            if !trimmed.is_empty() && seen.insert(trimmed.to_string()) {
                clean_ids.push(trimmed.to_string());
            }
        }
        let mut body = self.base_context().await;
        body["title"] = json!(clean_title);
        if !description.trim().is_empty() {
            body["description"] = json!(description.trim());
        }
        body["privacyStatus"] = json!("PRIVATE");
        if !clean_ids.is_empty() {
            body["videoIds"] = json!(clean_ids);
        }
        let resp = self.post("playlist/create", body).await?;
        Self::ensure_mutation_response_ok(&resp, "playlist creation")?;
        let pid = resp
            .get("playlistId")
            .and_then(|v| v.as_str())
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .ok_or_else(|| anyhow!("Missing playlistId in response"))?;
        Ok(if pid.starts_with("VL") {
            pid.to_string()
        } else {
            format!("VL{pid}")
        })
    }

    /// Updates a user-owned YouTube Music playlist's title, description, and/or privacy status
    /// via `browse/edit_playlist` and invalidates local caches.
    pub async fn edit_playlist_metadata(
        &self,
        playlist_browse_id: &str,
        title: Option<&str>,
        description: Option<&str>,
        privacy: Option<&str>,
    ) -> Result<()> {
        if !self.is_authenticated() {
            return Err(anyhow!("Sign in to YouTube Music first"));
        }
        let raw_id = playlist_browse_id
            .trim()
            .strip_prefix("VL")
            .unwrap_or(playlist_browse_id.trim());
        if raw_id.is_empty() || raw_id == "LM" {
            return Err(anyhow!("This playlist cannot be edited"));
        }

        let mut actions: Vec<Value> = Vec::new();
        if let Some(name) = title.map(str::trim).filter(|s| !s.is_empty()) {
            actions.push(json!({
                "action": "ACTION_SET_PLAYLIST_NAME",
                "playlistName": name
            }));
        }
        if let Some(desc) = description {
            actions.push(json!({
                "action": "ACTION_SET_PLAYLIST_DESCRIPTION",
                "playlistDescription": desc.trim()
            }));
        }
        if let Some(priv_raw) = privacy.map(str::trim).filter(|s| !s.is_empty()) {
            let normalized = match priv_raw.to_ascii_uppercase().as_str() {
                "PUBLIC" => "PUBLIC",
                "UNLISTED" => "UNLISTED",
                _ => "PRIVATE",
            };
            actions.push(json!({
                "action": "ACTION_SET_PLAYLIST_PRIVACY",
                "playlistPrivacy": normalized
            }));
        }
        if actions.is_empty() {
            return Ok(());
        }

        let mut body = self.base_context().await;
        body["playlistId"] = json!(raw_id);
        body["actions"] = json!(actions);
        let resp = self.post("browse/edit_playlist", body).await?;
        Self::ensure_playlist_mutation_succeeded(&resp, "playlist metadata update")?;
        self.invalidate_cache(Some(raw_id)).await;
        Ok(())
    }

    /// Uploads a custom cover image to YouTube Music (`playlist_image_upload/playlist_custom_thumbnail`)
    /// and binds the resulting Scotty blob ID to the playlist via `ACTION_SET_CUSTOM_THUMBNAIL`.
    pub async fn upload_playlist_cover(
        &self,
        playlist_browse_id: &str,
        image_bytes: &[u8],
        mime_type: &str,
    ) -> Result<()> {
        if !self.is_authenticated() {
            return Err(anyhow!("Sign in to YouTube Music first"));
        }
        let raw_id = playlist_browse_id
            .trim()
            .strip_prefix("VL")
            .unwrap_or(playlist_browse_id.trim());
        if raw_id.is_empty() || raw_id == "LM" {
            return Err(anyhow!("This playlist cover cannot be edited"));
        }
        if image_bytes.is_empty() || image_bytes.len() > 10 * 1024 * 1024 {
            return Err(anyhow!("Cover image must be between 1 byte and 10 MB"));
        }

        self.ensure_channel_scope().await;
        let scope = self.channel_scope.read().await.clone().unwrap_or_default();
        let (cookie_hdr, auth_hdr) = match (
            self.cookies.ytm_cookie_header(),
            self.cookies.ytm_sapisidhash(),
        ) {
            (Some(c), Some(a)) => (c, a),
            _ => return Err(anyhow!("Missing YouTube Music auth cookies")),
        };

        let mime = match mime_type.trim().to_ascii_lowercase().as_str() {
            "image/png" => "image/png",
            "image/webp" => "image/webp",
            _ => "image/jpeg",
        };
        const UPLOAD_ENDPOINT: &str =
            "https://music.youtube.com/playlist_image_upload/playlist_custom_thumbnail";

        // Step 1: Reserve resumable Scotty upload slot.
        let mut start_req = self
            .http
            .post(UPLOAD_ENDPOINT)
            .header("User-Agent", WEB_USER_AGENT)
            .header("Origin", "https://music.youtube.com")
            .header("X-Origin", "https://music.youtube.com")
            .header("Referer", "https://music.youtube.com/")
            .header("Cookie", &cookie_hdr)
            .header("Authorization", &auth_hdr)
            .header("X-Goog-AuthUser", "0")
            .header("X-Goog-Upload-Command", "start")
            .header("X-Goog-Upload-Protocol", "resumable")
            .header(
                "X-Goog-Upload-Header-Content-Length",
                image_bytes.len().to_string(),
            )
            .header("X-Goog-Upload-Header-Content-Type", mime)
            .header("Content-Length", "0");
        if let Some(ref page_id) = scope.page_id {
            start_req = start_req.header("X-Goog-PageId", page_id);
        }
        let start_resp = start_req.send().await?;
        if !start_resp.status().is_success() {
            return Err(anyhow!(
                "YouTube Music cover upload handshake failed (HTTP {})",
                start_resp.status()
            ));
        }

        let upload_url = start_resp
            .headers()
            .get("x-goog-upload-url")
            .and_then(|v| v.to_str().ok())
            .map(str::to_string)
            .or_else(|| {
                start_resp
                    .headers()
                    .get("x-guploader-uploadid")
                    .and_then(|v| v.to_str().ok())
                    .map(|uid| {
                        format!("{UPLOAD_ENDPOINT}?upload_id={uid}&upload_protocol=resumable")
                    })
            })
            .ok_or_else(|| anyhow!("Missing upload URL / upload ID from YouTube Music"))?;

        let parsed_upload = reqwest::Url::parse(upload_url.trim())
            .map_err(|err| anyhow!("Invalid YouTube Music upload URL: {err}"))?;
        let upload_host = parsed_upload
            .host_str()
            .map(|h| h.trim_end_matches('.').to_ascii_lowercase())
            .unwrap_or_default();
        let allowed_google_upload_host = upload_host == "music.youtube.com"
            || upload_host.ends_with(".youtube.com")
            || upload_host.ends_with(".googleapis.com")
            || upload_host.ends_with(".googleusercontent.com");
        if parsed_upload.scheme() != "https"
            || !parsed_upload.username().is_empty()
            || parsed_upload.password().is_some()
            || !allowed_google_upload_host
        {
            return Err(anyhow!("Rejected untrusted YouTube Music upload URL"));
        }

        // Step 2: Upload raw image bytes and finalize to receive the encrypted blob ID.
        let mut put_req = no_redirect_http_client()?
            .post(parsed_upload)
            .timeout(Duration::from_secs(30))
            .header("User-Agent", WEB_USER_AGENT)
            .header("Origin", "https://music.youtube.com")
            .header("X-Origin", "https://music.youtube.com")
            .header("Referer", "https://music.youtube.com/")
            .header("Cookie", &cookie_hdr)
            .header("Authorization", &auth_hdr)
            .header("X-Goog-AuthUser", "0")
            .header("X-Goog-Upload-Command", "upload, finalize")
            .header("X-Goog-Upload-Offset", "0")
            .header("Content-Type", mime)
            .body(image_bytes.to_vec());
        if let Some(ref page_id) = scope.page_id {
            put_req = put_req.header("X-Goog-PageId", page_id);
        }
        let put_resp = put_req.send().await?;
        if !put_resp.status().is_success() {
            return Err(anyhow!(
                "YouTube Music cover image upload failed (HTTP {})",
                put_resp.status()
            ));
        }
        let raw_text =
            crate::providers::read_response_text_limited(put_resp, 1024 * 1024, "ytmusic").await?;
        let trimmed = raw_text
            .strip_prefix(")]}'\n")
            .or_else(|| raw_text.strip_prefix(")]}'"))
            .unwrap_or(&raw_text)
            .trim();
        let blob_id = serde_json::from_str::<Value>(trimmed)
            .ok()
            .and_then(|v| {
                v.get("encryptedBlobId")
                    .or_else(|| v.get("playlistScottyEncryptedBlobId"))
                    .and_then(Value::as_str)
                    .map(str::to_string)
            })
            .filter(|s| !s.is_empty())
            .or_else(|| {
                if !trimmed.is_empty() && !trimmed.starts_with('{') && !trimmed.starts_with('<') {
                    Some(trimmed.to_string())
                } else {
                    None
                }
            })
            .ok_or_else(|| anyhow!("Missing encryptedBlobId from YouTube Music upload response"))?;

        // Step 3: Bind custom thumbnail blob to the playlist via browse/edit_playlist.
        let mut body = self.base_context().await;
        body["playlistId"] = json!(raw_id);
        body["actions"] = json!([{
            "action": "ACTION_SET_CUSTOM_THUMBNAIL",
            "addedCustomThumbnail": {
                "imageKey": {
                    "type": "PLAYLIST_IMAGE_TYPE_CUSTOM_THUMBNAIL",
                    "name": "studio_square_thumbnail"
                },
                "playlistScottyEncryptedBlobId": blob_id
            }
        }]);
        let primary = self.post("browse/edit_playlist", body).await;
        let ok = primary.as_ref().is_ok_and(|resp| {
            Self::ensure_playlist_mutation_succeeded(resp, "custom playlist cover").is_ok()
        });
        if !ok {
            let mut fallback = self.base_context().await;
            fallback["playlistId"] = json!(raw_id);
            fallback["actions"] = json!([{
                "action": "ACTION_SET_CUSTOM_THUMBNAIL",
                "addedCustomThumbnail": {
                    "playlistScottyEncryptedBlobId": blob_id
                }
            }]);
            let resp = self.post("browse/edit_playlist", fallback).await?;
            Self::ensure_playlist_mutation_succeeded(&resp, "custom playlist cover")?;
        }
        self.invalidate_cache(Some(raw_id)).await;
        Ok(())
    }

    pub async fn search_songs(&self, query: &str) -> Result<Vec<Track>> {
        let q = query.trim();
        if q.is_empty() {
            return Ok(Vec::new());
        }
        let mut filtered_body = self.base_context().await;
        filtered_body["query"] = json!(q);
        // Live YouTube Music Songs filter param.
        filtered_body["params"] = json!("EgWKAQIIAWoSEAQQBRADEAkQChAVEBAQDhAR");

        let (rich_res, filtered_res) =
            tokio::join!(self.search_rich(q), self.post("search", filtered_body));

        let mut filtered_tracks = Vec::new();
        if let Ok(ref data) = filtered_res {
            collect_tracks(data, &mut filtered_tracks);
        }

        let rich = match rich_res {
            Ok(r) => r,
            Err(err) => {
                if !filtered_tracks.is_empty() {
                    prefer_explicit_order(&mut filtered_tracks);
                    return Ok(filtered_tracks);
                }
                return Err(err);
            }
        };

        let mut merged = merge_hybrid_search_tracks(q, &rich, filtered_tracks);
        if merged.is_empty() {
            return Err(filtered_res
                .err()
                .unwrap_or_else(|| anyhow!("No YouTube Music results found")));
        }
        prefer_explicit_order(&mut merged);
        Ok(merged)
    }

    /// Resolves an explicit counterpart track when `track` is unbadged or clean/edited.
    pub async fn resolve_explicit_counterpart(&self, track: &Track) -> Option<Track> {
        if track.is_explicit && !is_marked_clean(&track.title) {
            return None;
        }
        {
            let guard = self.explicit_cache.lock().await;
            if let Some((ts, cached)) = guard.get(&track.id) {
                if ts.elapsed() < Duration::from_secs(900) {
                    return cached.clone();
                }
            }
        }

        let target_key = canonical_song_key(&track.title, &track.artist);
        let mut found: Option<Track> = None;

        if !target_key.0.is_empty() {
            if let Some(album_id) = track.album_id.as_deref() {
                let mut body = self.base_context().await;
                body["browseId"] = json!(album_id);
                if let Ok(album_data) = self.post("browse", body).await {
                    let mut album_tracks = Vec::new();
                    collect_tracks(&album_data, &mut album_tracks);
                    found = album_tracks.into_iter().find(|cand| {
                        cand.id != track.id
                            && cand.is_explicit
                            && !is_marked_clean(&cand.title)
                            && canonical_song_title(&cand.title) == target_key.0
                    });
                }
            }

            if found.is_none() {
                let primary_artist = primary_artist_query(&track.artist);
                let query = if primary_artist.is_empty() {
                    track.title.clone()
                } else {
                    format!("{} {primary_artist}", canonical_song_title(&track.title))
                };
                if let Ok(candidates) = self.search_songs(&query).await {
                    found = candidates.into_iter().find(|cand| {
                        if cand.id == track.id || !cand.is_explicit || is_marked_clean(&cand.title)
                        {
                            return false;
                        }
                        let cand_key = canonical_song_key(&cand.title, &cand.artist);
                        if cand_key.0 != target_key.0 {
                            return false;
                        }
                        if !target_key.1.is_empty()
                            && !cand_key.1.is_empty()
                            && cand_key.1 != target_key.1
                            && !cand_key.1.contains(&target_key.1)
                            && !target_key.1.contains(&cand_key.1)
                        {
                            return false;
                        }
                        match (track.duration_secs, cand.duration_secs) {
                            (Some(a), Some(b)) if a > 0 && b > 0 => a.abs_diff(b) <= 6,
                            _ => true,
                        }
                    });
                }
            }
        }

        let mut guard = self.explicit_cache.lock().await;
        if guard.len() >= 128 {
            if let Some(oldest_key) = guard
                .iter()
                .min_by_key(|(_, (ts, _))| *ts)
                .map(|(k, _)| k.clone())
            {
                guard.remove(&oldest_key);
            }
        }
        guard.insert(track.id.clone(), (Instant::now(), found.clone()));
        found
    }

    async fn fetch_sponsorblock_music_offtopic_segments(
        &self,
        video_id: &str,
        total_video_ms: u64,
    ) -> Vec<MusicVideoSyncSegment> {
        let Ok(resp) = self
            .http
            .get("https://sponsor.ajay.app/api/skipSegments")
            .query(&[("videoID", video_id), ("category", "music_offtopic")])
            .timeout(Duration::from_secs(2))
            .send()
            .await
        else {
            return Vec::new();
        };
        if !resp.status().is_success() {
            return Vec::new();
        }
        let Ok(items) = crate::providers::read_response_json_limited::<Vec<Value>>(
            resp,
            1024 * 1024,
            "sponsorblock",
        )
        .await
        else {
            return Vec::new();
        };
        let offtopic_ms: Vec<(u64, u64)> = items
            .into_iter()
            .filter_map(|item| {
                let seg = item.get("segment")?.as_array()?;
                let start_s = seg.first()?.as_f64()?;
                let end_s = seg.get(1)?.as_f64()?;
                if !start_s.is_finite() || !end_s.is_finite() || end_s <= start_s || start_s < 0.0 {
                    return None;
                }
                let start_ms = (start_s * 1000.0).round() as u64;
                let end_ms = (end_s * 1000.0).round() as u64;
                (end_ms > start_ms).then_some((start_ms, end_ms))
            })
            .collect();
        build_sync_segments_from_offtopic(&offtopic_ms, total_video_ms)
    }

    async fn enrich_music_video_sync_segments(
        &self,
        mut cand: MusicVideoCandidate,
        track_duration_secs: Option<u64>,
    ) -> MusicVideoCandidate {
        if cand.sync_segments.is_empty() {
            let total_ms = cand
                .duration_secs
                .or(track_duration_secs)
                .unwrap_or(0)
                .saturating_mul(1000);
            cand.sync_segments = self
                .fetch_sponsorblock_music_offtopic_segments(&cand.video_id, total_ms)
                .await;
        }
        cand
    }

    /// Resolves whether a playable official/counterpart Music Video exists on YouTube Music
    /// for `track`, checking the InnerTube `next` counterpart wrapper first and falling back to
    /// a strict YTM Videos search match.
    pub async fn resolve_music_video_candidate(
        &self,
        track: &Track,
    ) -> Option<MusicVideoCandidate> {
        let base_id = if track.source == ProviderSource::YouTubeMusic
            && !track.is_jiosaavn()
            && !track.is_local()
            && !track.is_self_hosted()
            && is_valid_ytm_video_id(&track.id)
            && !track.id.contains(' ')
        {
            track.id.trim().to_string()
        } else {
            let primary_artist = primary_artist_query(&track.artist);
            let query = format!("{} {}", primary_artist, canonical_song_title(&track.title))
                .trim()
                .to_string();
            if query.is_empty() {
                return None;
            }
            let target_key = canonical_song_key(&track.title, &track.artist);
            self.search_songs(&query)
                .await
                .ok()?
                .into_iter()
                .find(|cand| {
                    let key = canonical_song_key(&cand.title, &cand.artist);
                    !key.0.is_empty() && key.0 == target_key.0
                })?
                .id
        };

        let mut next_body = self.base_context().await;
        next_body["videoId"] = json!(&base_id);
        next_body["enablePersistentPlaylistPanel"] = json!(true);
        next_body["isAudioOnly"] = json!(true);
        if let Ok(next_data) = self.post("next", next_body).await {
            if let Some(cand) = parse_music_video_counterpart_json(&next_data, &base_id) {
                return Some(
                    self.enrich_music_video_sync_segments(cand, track.duration_secs)
                        .await,
                );
            }
        }

        // Strict Video-filtered fallback search only when no counterpart metadata existed.
        let target_key = canonical_song_key(&track.title, &track.artist);
        if target_key.0.is_empty() {
            return None;
        }
        let primary_artist = primary_artist_query(&track.artist);
        let search_query = if primary_artist.is_empty() {
            format!("{} official music video", target_key.0)
        } else {
            format!("{primary_artist} {} official music video", target_key.0)
        };
        let mut search_body = self.base_context().await;
        search_body["query"] = json!(search_query);
        search_body["params"] = json!("EgWKAQIQAWoKEAkQChADEAUQBA%3D%3D");
        let data = self.post("search", search_body).await.ok()?;
        let mut candidates = Vec::new();
        collect_tracks(&data, &mut candidates);
        let fallback = candidates.into_iter().find_map(|cand| {
            let lower_title = cand.title.to_ascii_lowercase();
            const REJECTED_MARKERS: &[&str] = &[
                "lyric",
                "lyrics",
                "audio",
                "karaoke",
                "cover",
                "slowed",
                "reverb",
                "nightcore",
                "8d",
                "instrumental",
                "reaction",
            ];
            if REJECTED_MARKERS.iter().any(|m| lower_title.contains(m)) {
                return None;
            }
            let cand_key = canonical_song_key(&cand.title, &cand.artist);
            if cand_key.0 != target_key.0 {
                return None;
            }
            if !target_key.1.is_empty()
                && !cand_key.1.is_empty()
                && cand_key.1 != target_key.1
                && !cand_key.1.contains(&target_key.1)
                && !target_key.1.contains(&cand_key.1)
            {
                return None;
            }
            if let (Some(a), Some(b)) = (track.duration_secs, cand.duration_secs) {
                if a > 0 && b > 0 && a.abs_diff(b) > 90 {
                    return None;
                }
            }
            Some(MusicVideoCandidate {
                video_id: cand.id,
                title: cand.title,
                thumbnail_url: cand.thumbnail_url,
                duration_secs: cand.duration_secs,
                sync_segments: Vec::new(),
            })
        })?;
        Some(
            self.enrich_music_video_sync_segments(fallback, track.duration_secs)
                .await,
        )
    }

    /// Fetches the signed-in listener's reverse-chronological YTM listening history (`FEmusic_history`).
    pub async fn fetch_listening_history(&self) -> Result<Vec<Track>> {
        if !self.is_authenticated() {
            return Ok(Vec::new());
        }
        let mut body = self.base_context().await;
        body["browseId"] = json!("FEmusic_history");
        let data = self.post("browse", body).await?;
        let mut tokens = HashMap::new();
        collect_history_feedback_tokens(&data, &mut tokens);
        *self.history_feedback_tokens.write().await = tokens;
        let mut tracks = Vec::new();
        collect_tracks(&data, &mut tracks);
        let mut seen = std::collections::HashSet::new();
        tracks.retain(|t| !t.id.is_empty() && seen.insert(t.id.clone()));
        tracks.truncate(50);
        Ok(tracks)
    }

    /// Removes `video_id` from the signed-in listener's YTM listening history (`FEmusic_history`)
    /// using cached or freshly fetched InnerTube feedback tokens.
    pub async fn remove_from_listening_history(&self, video_id: &str) -> Result<bool> {
        let vid = video_id.trim();
        if !self.is_authenticated() || vid.is_empty() {
            return Ok(false);
        }
        let mut tokens = self
            .history_feedback_tokens
            .read()
            .await
            .get(vid)
            .cloned()
            .unwrap_or_default();
        if tokens.is_empty() {
            let _ = self.fetch_listening_history().await?;
            tokens = self
                .history_feedback_tokens
                .read()
                .await
                .get(vid)
                .cloned()
                .unwrap_or_default();
        }
        if tokens.is_empty() {
            return Ok(false);
        }
        let mut body = self.base_context().await;
        body["feedbackTokens"] = json!(tokens);
        body["isFeedbackTokenUnencrypted"] = json!(false);
        body["shouldMerge"] = json!(false);
        let response = self.post("feedback", body).await?;
        Self::ensure_feedback_succeeded(&response, "listening history removal")?;
        self.history_feedback_tokens.write().await.remove(vid);
        Ok(true)
    }

    /// Resolves an album title + artist name to its `MPRE...` / `OLAK...` album browse ID.
    pub async fn resolve_album_browse_id(
        &self,
        album_name: &str,
        artist_name: &str,
    ) -> Result<Option<String>> {
        let clean_album = album_name.trim();
        if clean_album.is_empty() {
            return Ok(None);
        }
        let primary_artist = primary_artist_query(artist_name);
        let cache_key = format!(
            "{}::{}",
            clean_album.to_ascii_lowercase(),
            primary_artist.to_ascii_lowercase()
        );
        {
            let guard = self.album_browse_id_cache.lock().await;
            if let Some((ts, id)) = guard.get(&cache_key) {
                if ts.elapsed() < Duration::from_secs(30 * 60) {
                    return Ok(Some(id.clone()));
                }
            }
        }
        let query = if primary_artist.is_empty() {
            clean_album.to_string()
        } else {
            format!("{clean_album} {primary_artist}")
        };

        let mut body = self.base_context().await;
        body["query"] = json!(query);
        // Filter to Albums.
        body["params"] = json!("EgWKAQIYAWoKEAkQBRAKEAMQBA%3D%3D");
        let data = self.post("search", body).await?;
        if let Some(id) = extract_search_album_browse_id(&data, clean_album) {
            let mut guard = self.album_browse_id_cache.lock().await;
            insert_bounded_id_cache(&mut guard, cache_key, id.clone());
            return Ok(Some(id));
        }

        if !primary_artist.is_empty() {
            let mut fallback = self.base_context().await;
            fallback["query"] = json!(clean_album);
            fallback["params"] = json!("EgWKAQIYAWoKEAkQBRAKEAMQBA%3D%3D");
            if let Ok(fb_data) = self.post("search", fallback).await {
                if let Some(id) = extract_search_album_browse_id(&fb_data, clean_album) {
                    let mut guard = self.album_browse_id_cache.lock().await;
                    insert_bounded_id_cache(&mut guard, cache_key, id.clone());
                    return Ok(Some(id));
                }
            }
        }
        Ok(None)
    }

    /// Fetches personalized YouTube Music radio & mix shelves (`FEmusic_mixed_for_you` + Home/Explore mixes),
    /// strictly excluding manual `VLPL...` user playlists.
    pub async fn fetch_radio_mixes(&self) -> Result<Vec<HomeShelf>> {
        let mut mixed_body = self.base_context().await;
        mixed_body["browseId"] = json!("FEmusic_mixed_for_you");
        let mut home_body = self.base_context().await;
        home_body["browseId"] = json!("FEmusic_home");
        let mut exp_body = self.base_context().await;
        exp_body["browseId"] = json!("FEmusic_explore");

        let (mixed_res, home_res, exp_res) = tokio::join!(
            tokio::time::timeout(Duration::from_secs(6), self.post("browse", mixed_body)),
            tokio::time::timeout(Duration::from_secs(6), self.post("browse", home_body)),
            tokio::time::timeout(Duration::from_secs(5), self.post("browse", exp_body)),
        );

        let mut mixed_cards: Vec<HomeCard> = Vec::new();
        let mut seen_ids = std::collections::HashSet::new();

        if let Ok(Ok(mixed_data)) = mixed_res {
            self.harvest_not_interested_tokens(&mixed_data).await;
            for shelf in parse_home_shelves_json(&mixed_data) {
                for card in shelf.cards {
                    if !is_manual_user_playlist_id(&card.id) && seen_ids.insert(card.id.clone()) {
                        mixed_cards.push(card);
                    }
                }
            }
            let mut cont = find_home_continuation(&mixed_data);
            for _ in 0..2 {
                let Some(token) = cont.take() else { break };
                let mut next_body = self.base_context().await;
                next_body["continuation"] = json!(token);
                let Ok(Ok(page)) =
                    tokio::time::timeout(Duration::from_secs(4), self.post("browse", next_body))
                        .await
                else {
                    break;
                };
                for shelf in parse_home_shelves_json(&page) {
                    for card in shelf.cards {
                        if !is_manual_user_playlist_id(&card.id) && seen_ids.insert(card.id.clone())
                        {
                            mixed_cards.push(card);
                        }
                    }
                }
                let next_cont = find_home_continuation(&page);
                if next_cont.as_deref() == Some(token.as_str()) {
                    break;
                }
                cont = next_cont;
            }
        }

        let mut signature_cards = Vec::new();
        let mut personal_mix_cards = Vec::new();
        let mut mood_mix_cards = Vec::new();
        for card in mixed_cards {
            match classify_mix_card(&card.title) {
                MixBucket::Signature => signature_cards.push(card),
                MixBucket::Mood => mood_mix_cards.push(card),
                MixBucket::Personal => personal_mix_cards.push(card),
            }
        }

        let mut out = Vec::new();
        if !signature_cards.is_empty() {
            out.push(HomeShelf {
                title: "shelf_signature_mixes".to_string(),
                tracks: Vec::new(),
                cards: signature_cards,
            });
        }
        if !personal_mix_cards.is_empty() {
            out.push(HomeShelf {
                title: "shelf_your_mixes".to_string(),
                tracks: Vec::new(),
                cards: personal_mix_cards,
            });
        }
        if !mood_mix_cards.is_empty() {
            out.push(HomeShelf {
                title: "shelf_mood_mixes".to_string(),
                tracks: Vec::new(),
                cards: mood_mix_cards,
            });
        }

        // Supplement with mix/radio shelves from Home (+1 continuation) and Explore.
        let mut extra_shelves = Vec::new();
        if let Ok(Ok(home_data)) = home_res {
            extra_shelves.extend(parse_home_shelves_json(&home_data));
            if let Some(token) = find_home_continuation(&home_data) {
                let mut next_body = self.base_context().await;
                next_body["continuation"] = json!(token);
                if let Ok(Ok(page)) =
                    tokio::time::timeout(Duration::from_secs(4), self.post("browse", next_body))
                        .await
                {
                    extra_shelves.extend(parse_home_shelves_json(&page));
                }
            }
        }
        if let Ok(Ok(exp_data)) = exp_res {
            extra_shelves.extend(parse_home_shelves_json(&exp_data));
        }

        for shelf in extra_shelves {
            if is_excluded_shelf_title(&shelf.title) {
                continue;
            }
            let lower_title = shelf.title.to_ascii_lowercase();
            let shelf_is_mix_or_radio = lower_title.contains("mix")
                || lower_title.contains("radio")
                || lower_title.contains("mood")
                || lower_title.contains("energy")
                || lower_title.contains("discover")
                || lower_title.contains("station");
            let filtered_cards: Vec<HomeCard> = shelf
                .cards
                .into_iter()
                .filter(|card| {
                    !is_manual_user_playlist_id(&card.id)
                        && (is_mix_playlist_id(&card.id) || shelf_is_mix_or_radio)
                        && seen_ids.insert(card.id.clone())
                })
                .collect();
            if !filtered_cards.is_empty() {
                out.push(HomeShelf {
                    title: shelf.title,
                    tracks: Vec::new(),
                    cards: filtered_cards,
                });
            }
        }

        Ok(out)
    }

    /// Fetches the home feed along with top-level mood filter pills (`chipCloudChipRenderer`),
    /// following up to 2 continuation pages so filtered Home feeds stay rich.
    pub async fn fetch_home_with_chips(
        &self,
        params: Option<&str>,
    ) -> Result<(Vec<MoodChip>, Vec<HomeShelf>)> {
        let param_str = params.filter(|s| !s.is_empty());
        if param_str.is_none() {
            let guard = self.home_chips_cache.lock().await;
            if let Some((ts, chips, shelves)) = guard.as_ref() {
                if ts.elapsed() < Duration::from_secs(90) && !chips.is_empty() {
                    return Ok((chips.clone(), shelves.clone()));
                }
            }
        }
        let mut body = self.base_context().await;
        body["browseId"] = json!("FEmusic_home");
        if let Some(p) = param_str {
            body["params"] = json!(p);
        }
        let data = self.post("browse", body).await?;
        self.harvest_not_interested_tokens(&data).await;
        let chips = parse_mood_chips_json(&data);
        if chips.dropped_rows > 0 {
            tracing::debug!(
                provider = "ytmusic",
                endpoint = "home_chips",
                dropped_rows = chips.dropped_rows,
                "dropped malformed mood chip rows"
            );
        }
        let mut shelves = Vec::new();
        merge_home_shelves(&mut shelves, parse_home_shelves_json(&data));
        let mut cont = find_home_continuation(&data);
        if shelves.len() < 6 {
            if let Some(token) = cont.take() {
                let mut next_body = self.base_context().await;
                next_body["continuation"] = json!(token);
                if let Ok(Ok(page)) =
                    tokio::time::timeout(Duration::from_secs(3), self.post("browse", next_body))
                        .await
                {
                    self.harvest_not_interested_tokens(&page).await;
                    merge_home_shelves(&mut shelves, parse_home_shelves_json(&page));
                }
            }
        }
        if param_str.is_none() && !chips.items.is_empty() && !shelves.is_empty() {
            *self.home_chips_cache.lock().await =
                Some((Instant::now(), chips.items.clone(), shelves.clone()));
        }
        Ok((chips.items, shelves))
    }

    /// Fetches `FEmusic_explore` (with continuations), regional `FEmusic_charts`,
    /// `FEmusic_new_releases`, and `FEmusic_moods_and_genres` category tiles.
    pub async fn fetch_explore(&self) -> Result<(Vec<HomeShelf>, Vec<MoodCategoryTile>)> {
        let mut exp_body = self.base_context().await;
        exp_body["browseId"] = json!("FEmusic_explore");
        let mut charts_body = self.base_context().await;
        charts_body["browseId"] = json!("FEmusic_charts");
        let mut releases_body = self.base_context().await;
        releases_body["browseId"] = json!("FEmusic_new_releases");
        let mut moods_body = self.base_context().await;
        moods_body["browseId"] = json!("FEmusic_moods_and_genres");

        let (exp_res, charts_res, releases_res, moods_res) = tokio::join!(
            self.post("browse", exp_body),
            tokio::time::timeout(
                Duration::from_millis(3500),
                self.post("browse", charts_body)
            ),
            tokio::time::timeout(
                Duration::from_millis(3500),
                self.post("browse", releases_body)
            ),
            tokio::time::timeout(Duration::from_millis(4000), self.post("browse", moods_body)),
        );

        let mut shelves = Vec::new();
        let mut cont = None;
        if let Ok(ref exp_data) = exp_res {
            self.harvest_not_interested_tokens(exp_data).await;
            merge_home_shelves(&mut shelves, parse_home_shelves_json(exp_data));
            cont = find_home_continuation(exp_data);
        }
        if let Some(token) = cont.take() {
            let mut next_body = self.base_context().await;
            next_body["continuation"] = json!(token);
            if let Ok(Ok(page)) =
                tokio::time::timeout(Duration::from_secs(3), self.post("browse", next_body)).await
            {
                self.harvest_not_interested_tokens(&page).await;
                merge_home_shelves(&mut shelves, parse_home_shelves_json(&page));
            }
        }
        if let Ok(Ok(ref charts_data)) = charts_res {
            merge_home_shelves(&mut shelves, parse_home_shelves_json(charts_data));
        }
        if let Ok(Ok(ref releases_data)) = releases_res {
            merge_home_shelves(&mut shelves, parse_home_shelves_json(releases_data));
        }

        let mut parsed_tiles = moods_res
            .ok()
            .and_then(Result::ok)
            .map(|v| parse_mood_tiles_json(&v))
            .unwrap_or_default();
        if parsed_tiles.items.is_empty() {
            if let Ok(ref v) = exp_res {
                parsed_tiles = parse_mood_tiles_json(v);
            }
        }
        if parsed_tiles.dropped_rows > 0 {
            tracing::debug!(
                provider = "ytmusic",
                endpoint = "explore_moods",
                dropped_rows = parsed_tiles.dropped_rows,
                "dropped malformed mood tile rows"
            );
        }
        Ok((shelves, parsed_tiles.items))
    }

    /// Fetches shelves for a mood or genre category browse endpoint.
    pub async fn fetch_mood_category(
        &self,
        browse_id: &str,
        params: &str,
    ) -> Result<Vec<HomeShelf>> {
        let mut body = self.base_context().await;
        body["browseId"] = json!(browse_id);
        if !params.is_empty() {
            body["params"] = json!(params);
        }
        let data = self.post("browse", body).await?;
        Ok(parse_home_shelves_json(&data))
    }

    /// Fetches saved library albums and track artists.
    pub async fn fetch_library_albums_and_artists(&self) -> (Vec<HomeCard>, Vec<HomeCard>) {
        let mut albums_body = self.base_context().await;
        albums_body["browseId"] = json!("FEmusic_liked_albums");
        let mut artists_body = self.base_context().await;
        artists_body["browseId"] = json!("FEmusic_library_corpus_track_artists");

        let (alb_res, art_res) = tokio::join!(
            self.post("browse", albums_body),
            self.post("browse", artists_body),
        );

        let albums = alb_res
            .map(|v| parse_cards_tree_json(&v, HomeCardKind::Album))
            .unwrap_or_default();
        let artists = art_res
            .map(|v| parse_cards_tree_json(&v, HomeCardKind::Artist))
            .unwrap_or_default();
        if albums.dropped_rows > 0 || artists.dropped_rows > 0 {
            tracing::debug!(
                provider = "ytmusic",
                endpoint = "library_extras",
                dropped_albums = albums.dropped_rows,
                dropped_artists = artists.dropped_rows,
                "dropped malformed library card rows"
            );
        }
        (albums.items, artists.items)
    }

    /// Fetches full album details including tracks, clickable artists, and alternate versions.
    pub async fn fetch_album_detail(&self, browse_id: &str) -> Result<AlbumDetail> {
        let mut body = self.base_context().await;
        body["browseId"] = json!(browse_id);
        let data = self.post("browse", body).await?;
        let parsed = parse_album_detail_json(browse_id, &data).map_err(anyhow::Error::new)?;
        if parsed.dropped_rows > 0 {
            tracing::debug!(
                provider = "ytmusic",
                endpoint = "album_detail",
                browse_id = browse_id,
                dropped_rows = parsed.dropped_rows,
                "dropped malformed album track rows"
            );
        }
        Ok(parsed.detail)
    }

    /// Strips the Library Artists `"MPLA"` prefix when the remainder is a `UC...` channel ID.
    pub fn canonical_artist_channel_id(browse_id: &str) -> &str {
        browse_id
            .strip_prefix("MPLA")
            .filter(|rest| rest.starts_with("UC"))
            .unwrap_or(browse_id)
    }

    /// Fetches a wide artist channel banner URL (`>= 1.5` aspect ratio) if available.
    pub async fn fetch_artist_banner(&self, browse_id: &str) -> Option<String> {
        let canonical = Self::canonical_artist_channel_id(browse_id);
        let mut body = self.base_context().await;
        body["browseId"] = json!(canonical);
        let data = self.post("browse", body).await.ok()?;
        parse_artist_banner_url_json(&data)
    }

    /// Marks a YouTube Music video as disliked.
    pub async fn set_dislike_status(&self, video_id: &str) -> Result<()> {
        self.set_dislike_flag(video_id, true).await
    }

    /// Sets (`disliked == true` → `like/dislike` + optional `feedback` "Not interested" dismiss)
    /// or clears (`disliked == false` → `like/removelike` + optional `feedback` undo) the
    /// dislike / recommendation-dismissal signal for a YouTube Music track.
    pub async fn set_dislike_flag(&self, video_id: &str, disliked: bool) -> Result<()> {
        if !self.is_authenticated() {
            return Err(anyhow!("Sign in to YouTube Music in your browser first"));
        }
        let video_id = video_id.trim();
        if video_id.is_empty() {
            return Err(anyhow!("Missing target video ID"));
        }
        let mut body = self.base_context().await;
        body["target"] = json!({ "videoId": video_id });
        let resp = self.post(dislike_endpoint(disliked), body).await?;
        Self::ensure_mutation_response_ok(&resp, "track dislike update")?;

        if disliked {
            let mut token_entry = self
                .not_interested_feedback_tokens
                .read()
                .await
                .get(video_id)
                .cloned();
            if token_entry.is_none() {
                let mut next_body = self.base_context().await;
                next_body["videoId"] = json!(video_id);
                next_body["isAudioOnly"] = json!(true);
                if let Ok(Ok(next_data)) =
                    tokio::time::timeout(Duration::from_secs(3), self.post("next", next_body)).await
                {
                    self.harvest_not_interested_tokens(&next_data).await;
                    token_entry = self
                        .not_interested_feedback_tokens
                        .read()
                        .await
                        .get(video_id)
                        .cloned();
                }
            }
            if let Some(entry) = token_entry {
                let mut fb_body = self.base_context().await;
                fb_body["feedbackTokens"] = json!([entry.dismiss_token]);
                fb_body["isFeedbackTokenUnencrypted"] = json!(false);
                fb_body["shouldMerge"] = json!(false);
                match tokio::time::timeout(Duration::from_secs(4), self.post("feedback", fb_body))
                    .await
                {
                    Ok(Ok(resp)) => {
                        if let Some(undo) = extract_undo_feedback_token(&resp).or(entry.undo_token)
                        {
                            let mut guard = self.not_interested_undo_tokens.write().await;
                            if guard.len() >= 256 && !guard.contains_key(video_id) {
                                if let Some(evict_key) = guard.keys().next().cloned() {
                                    guard.remove(&evict_key);
                                }
                            }
                            guard.insert(video_id.to_string(), undo);
                        }
                    }
                    Ok(Err(err)) => {
                        tracing::debug!(
                            provider = "ytmusic",
                            video_id = %video_id,
                            error = %err,
                            "not-interested feedback call failed after dislike"
                        );
                    }
                    Err(_) => {
                        tracing::debug!(
                            provider = "ytmusic",
                            video_id = %video_id,
                            "not-interested feedback call timed out after dislike"
                        );
                    }
                }
            }
        } else if let Some(undo_token) = self
            .not_interested_undo_tokens
            .write()
            .await
            .remove(video_id)
        {
            let mut fb_body = self.base_context().await;
            fb_body["feedbackTokens"] = json!([undo_token]);
            fb_body["isFeedbackTokenUnencrypted"] = json!(false);
            fb_body["shouldMerge"] = json!(false);
            if let Ok(Err(err)) =
                tokio::time::timeout(Duration::from_secs(4), self.post("feedback", fb_body)).await
            {
                tracing::debug!(
                    provider = "ytmusic",
                    video_id = %video_id,
                    error = %err,
                    "undo not-interested feedback call failed after removelike"
                );
            }
        }

        self.invalidate_cache(Some("VLLM")).await;
        Ok(())
    }

    /// Subscribes (`subscribed == true` → `subscription/subscribe`) or unsubscribes
    /// (`subscribed == false` → `subscription/unsubscribe`) to a YouTube Music artist channel.
    pub async fn set_artist_subscription(&self, channel_id: &str, subscribed: bool) -> Result<()> {
        if !self.is_authenticated() {
            return Err(anyhow!("Sign in to YouTube Music in your browser first"));
        }
        let raw = channel_id.trim();
        let canonical = Self::canonical_artist_channel_id(raw);
        if canonical.is_empty() {
            return Err(anyhow!("Missing target artist channel ID"));
        }
        let mut body = self.base_context().await;
        body["channelIds"] = json!([canonical]);
        let resp = self.post(subscribe_endpoint(subscribed), body).await?;
        Self::ensure_mutation_response_ok(&resp, "artist subscription update")?;
        let mut cache = self.artist_cache.lock().await;
        cache.remove(raw);
        cache.remove(canonical);
        cache.remove(&format!("MPLA{canonical}"));
        Ok(())
    }

    /// Saves or removes a YouTube Music playlist/album from the user's library.
    pub async fn set_playlist_saved(&self, playlist_id: &str, save: bool) -> Result<()> {
        if !self.is_authenticated() {
            return Err(anyhow!("Sign in to YouTube Music in your browser first"));
        }
        let raw_id = playlist_id.trim();
        let bare_id = raw_id.strip_prefix("VL").unwrap_or(raw_id);
        if bare_id.is_empty() {
            return Err(anyhow!("Missing target playlist ID"));
        }
        let mut body = self.base_context().await;
        body["target"] = json!({ "playlistId": bare_id });
        let endpoint = if save { "like/like" } else { "like/removelike" };
        let resp = self.post(endpoint, body).await?;
        Self::ensure_mutation_response_ok(&resp, "playlist save update")?;
        self.invalidate_cache(None).await;
        Ok(())
    }

    /// Fetches live search autocomplete suggestions (`music/get_search_suggestions`).
    pub async fn fetch_search_suggestions(&self, input: &str) -> Vec<String> {
        if input.trim().is_empty() {
            return Vec::new();
        }
        let mut body = self.base_context().await;
        body["input"] = json!(input.trim());
        let Ok(data) = self.post("music/get_search_suggestions", body).await else {
            return Vec::new();
        };
        let parsed = parse_search_suggestions_json(&data);
        if parsed.dropped_rows > 0 {
            tracing::debug!(
                provider = "ytmusic",
                endpoint = "search_suggestions",
                dropped_rows = parsed.dropped_rows,
                "dropped malformed search suggestion rows"
            );
        }
        parsed.items
    }

    /// Searches YouTube Music and parses categorized songs, videos, albums, artists, and playlists.
    pub async fn search_rich(&self, query: &str) -> Result<RichSearchResult> {
        let mut body = self.base_context().await;
        body["query"] = json!(query.trim());
        let data = self.post("search", body).await?;
        let parsed = parse_rich_search_json(&data).map_err(anyhow::Error::new)?;
        if parsed.dropped_rows > 0 {
            tracing::debug!(
                provider = "ytmusic",
                endpoint = "search_rich",
                dropped_rows = parsed.dropped_rows,
                "dropped malformed rich search rows"
            );
        }
        Ok(parsed)
    }

    /// Attributes a local or self-hosted track play to YouTube Music listening history when
    /// signed in and a high-confidence matching song is found (`<= 15s` duration difference).
    pub async fn attribute_personal_track_to_ytm(&self, track: &Track) -> Result<Option<String>> {
        if !self.is_authenticated() || track.title.trim().is_empty() {
            return Ok(None);
        }
        let cleaned_title = crate::providers::hifi::clean_search_title(&track.title);
        let title_part = if cleaned_title.trim().is_empty() {
            track.title.trim()
        } else {
            cleaned_title.trim()
        };
        let artist_part = track.artist.trim();
        let query = if artist_part.is_empty()
            || artist_part.eq_ignore_ascii_case("Unknown Artist")
            || artist_part.eq_ignore_ascii_case("Unknown")
        {
            title_part.to_string()
        } else {
            format!("{title_part} {artist_part}")
        };

        let candidates = self.search_songs(&query).await?;
        let Some(matched) = select_best_ytm_attribution_match(track, &candidates) else {
            return Ok(None);
        };
        self.report_playback(
            &matched.id,
            None,
            track.duration_secs.or(matched.duration_secs),
        )
        .await?;
        Ok(Some(matched.id.clone()))
    }
}

/// Selects the strongest YouTube Music match for attributing a local/self-hosted track play.
///
/// Requires strong normalized title and artist agreement plus a duration difference of at most
/// 15 seconds (or an unknown duration on either side).
pub fn select_best_ytm_attribution_match<'a>(
    target: &Track,
    candidates: &'a [Track],
) -> Option<&'a Track> {
    let target_title =
        normalize_attribution_text(&crate::providers::hifi::clean_search_title(&target.title));
    let target_title_raw = normalize_attribution_text(&target.title);
    let target_title_norm = if target_title.is_empty() {
        target_title_raw
    } else {
        target_title
    };
    if target_title_norm.is_empty() {
        return None;
    }

    let target_artist_norm = normalize_attribution_text(&target.artist);
    let has_known_artist = !target_artist_norm.is_empty()
        && target_artist_norm != "unknown artist"
        && target_artist_norm != "unknown";

    let mut best: Option<(i64, &'a Track)> = None;
    for candidate in candidates {
        if candidate.id.trim().is_empty()
            || candidate.id.starts_with("local:")
            || candidate.id.starts_with("jiosaavn:")
        {
            continue;
        }
        if let (Some(t_dur), Some(c_dur)) = (target.duration_secs, candidate.duration_secs) {
            if t_dur.abs_diff(c_dur) > 15 {
                continue;
            }
        }

        let cand_title_cleaned = normalize_attribution_text(
            &crate::providers::hifi::clean_search_title(&candidate.title),
        );
        let cand_title_raw = normalize_attribution_text(&candidate.title);
        let cand_title_norm = if cand_title_cleaned.is_empty() {
            cand_title_raw
        } else {
            cand_title_cleaned
        };
        let title_score = attribution_text_score(&target_title_norm, &cand_title_norm);
        if title_score < 70 {
            continue;
        }

        let artist_score = if has_known_artist {
            let cand_artist_norm = normalize_attribution_text(&candidate.artist);
            let score = attribution_artist_score(&target_artist_norm, &cand_artist_norm);
            if score < 50 {
                continue;
            }
            score
        } else {
            25
        };

        let duration_bonus = match (target.duration_secs, candidate.duration_secs) {
            (Some(t_dur), Some(c_dur)) => 20i64.saturating_sub(t_dur.abs_diff(c_dur) as i64),
            _ => 5,
        };
        let total = title_score + artist_score + duration_bonus;
        if best.is_none_or(|(best_score, _)| total > best_score) {
            best = Some((total, candidate));
        }
    }
    best.map(|(_, track)| track)
}

fn normalize_attribution_text(input: &str) -> String {
    input
        .chars()
        .map(|c| {
            if c.is_alphanumeric() {
                c.to_ascii_lowercase()
            } else {
                ' '
            }
        })
        .collect::<String>()
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ")
}

fn attribution_text_score(a: &str, b: &str) -> i64 {
    if a.is_empty() || b.is_empty() {
        return 0;
    }
    if a == b {
        return 100;
    }
    if (a.len() >= 4 && b.contains(a)) || (b.len() >= 4 && a.contains(b)) {
        return 85;
    }
    let a_tokens: std::collections::HashSet<&str> = a.split_whitespace().collect();
    let b_tokens: std::collections::HashSet<&str> = b.split_whitespace().collect();
    let common = a_tokens.intersection(&b_tokens).count();
    let union = a_tokens.union(&b_tokens).count().max(1);
    let jaccard = (common * 100) / union;
    if jaccard >= 70 {
        return jaccard as i64;
    }
    0
}

fn attribution_artist_score(target: &str, candidate: &str) -> i64 {
    if target.is_empty() || candidate.is_empty() {
        return 0;
    }
    if target == candidate {
        return 80;
    }
    if (target.len() >= 3 && candidate.contains(target))
        || (candidate.len() >= 3 && target.contains(candidate))
    {
        return 65;
    }
    let t_tokens: std::collections::HashSet<&str> = target.split_whitespace().collect();
    let c_tokens: std::collections::HashSet<&str> = candidate.split_whitespace().collect();
    let common = t_tokens.intersection(&c_tokens).count();
    if common > 0 && common * 2 >= t_tokens.len().min(c_tokens.len()) {
        return 55;
    }
    0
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

fn primary_artist_query(raw: &str) -> String {
    static PAREN_FEAT_RE: OnceLock<Regex> = OnceLock::new();
    let paren_re = PAREN_FEAT_RE.get_or_init(|| {
        Regex::new(r"(?i)\s*[\(\[]\s*(?:feat\.?|ft\.?|featuring|with)\b[^\)\]]*[\)\]]").unwrap()
    });
    let cleaned = paren_re.replace_all(raw.trim(), "");

    static INLINE_FEAT_RE: OnceLock<Regex> = OnceLock::new();
    let inline_re = INLINE_FEAT_RE
        .get_or_init(|| Regex::new(r"(?i)\s+(?:feat\.?|ft\.?|featuring|x|×)\s+.*$").unwrap());
    let no_feat = inline_re.replace(cleaned.trim(), "").trim().to_string();

    let lower = no_feat.to_ascii_lowercase();
    if !lower.starts_with("tyler, the creator") && !lower.starts_with("earth, wind") {
        if let Some((first, _)) = no_feat.split_once(',') {
            let trimmed = first.trim();
            if !trimmed.is_empty() {
                return trimmed.to_string();
            }
        }
    }
    no_feat
}

fn is_marked_clean(title: &str) -> bool {
    static CLEAN_TAG_RE: OnceLock<Regex> = OnceLock::new();
    let re = CLEAN_TAG_RE.get_or_init(|| {
        Regex::new(r"(?i)[\(\[]\s*(?:clean|edited|radio\s+edit)\s*[\)\]]").unwrap()
    });
    re.is_match(title)
}

fn canonical_song_title(title: &str) -> String {
    static VERSION_TAG_RE: OnceLock<Regex> = OnceLock::new();
    let re = VERSION_TAG_RE.get_or_init(|| {
        Regex::new(
            r"(?i)\s*[\(\[]\s*(?:clean|edited|explicit|radio\s+edit|album\s+version)\s*[\)\]]",
        )
        .unwrap()
    });
    re.replace_all(title.trim(), "")
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ")
        .to_ascii_lowercase()
}

fn canonical_song_key(title: &str, artist: &str) -> (String, String) {
    (
        canonical_song_title(title),
        primary_artist_query(artist).to_ascii_lowercase(),
    )
}

/// Promotes explicit tracks ahead of clean/unbadged duplicates sharing the same `(title, artist)`
/// while preserving overall search relevance order.
pub fn prefer_explicit_order(tracks: &mut Vec<Track>) {
    if tracks.len() <= 1 {
        return;
    }
    let mut group_first_pos: HashMap<(String, String), usize> = HashMap::new();
    for (idx, t) in tracks.iter().enumerate() {
        let key = canonical_song_key(&t.title, &t.artist);
        if !key.0.is_empty() && !key.1.is_empty() {
            group_first_pos.entry(key).or_insert(idx);
        }
    }

    let mut indexed: Vec<(usize, bool, usize, Track)> = tracks
        .drain(..)
        .enumerate()
        .map(|(orig_idx, t)| {
            let key = canonical_song_key(&t.title, &t.artist);
            let group_pos = group_first_pos.get(&key).copied().unwrap_or(orig_idx);
            let explicit_rank = t.is_explicit && !is_marked_clean(&t.title);
            (group_pos, !explicit_rank, orig_idx, t)
        })
        .collect();

    indexed.sort_by_key(|(group_pos, non_explicit, orig_idx, _)| {
        (*group_pos, *non_explicit, *orig_idx)
    });
    *tracks = indexed.into_iter().map(|(_, _, _, t)| t).collect();
}

fn is_manual_user_playlist_id(id: &str) -> bool {
    let trimmed = id.trim();
    trimmed.starts_with("VLPL")
        || trimmed.starts_with("PL")
        || trimmed == "VLLM"
        || trimmed == "VLSE"
        || trimmed == "LM"
        || trimmed == "SE"
}

fn is_mix_playlist_id(id: &str) -> bool {
    let stripped = id.trim().strip_prefix("VL").unwrap_or(id.trim());
    stripped.starts_with("RDCLAK")
        || stripped.starts_with("RDTMAK")
        || stripped.starts_with("RDEM")
        || stripped.starts_with("RDAMPL")
        || stripped.starts_with("RDAT")
        || stripped.starts_with("RDAMVM")
        || stripped.starts_with("RD")
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum MixBucket {
    Signature,
    Mood,
    Personal,
}

fn classify_mix_card(title: &str) -> MixBucket {
    let lower = title.trim().to_ascii_lowercase();
    if matches!(
        lower.as_str(),
        "my supermix"
            | "supermix"
            | "discover mix"
            | "new release mix"
            | "replay mix"
            | "archive mix"
    ) || lower.contains("supermix")
        && !lower.contains("chill")
        && !lower.contains("feel good")
        && !lower.contains("focus")
        && !lower.contains("energy")
        && !lower.contains("workout")
        && !lower.contains("party")
        && !lower.contains("romance")
    {
        return MixBucket::Signature;
    }
    if lower.contains("chill")
        || lower.contains("feel good")
        || lower.contains("focus")
        || lower.contains("energy")
        || lower.contains("workout")
        || lower.contains("party")
        || lower.contains("romance")
        || lower.contains("sleep")
        || lower.contains("commute")
        || lower.contains("sad")
        || lower.contains("mood")
    {
        return MixBucket::Mood;
    }
    MixBucket::Personal
}

#[cfg(test)]
fn normalize_playback_playlist_id(raw: &str) -> Option<String> {
    let trimmed = raw.trim();
    let stripped = trimmed.strip_prefix("VL").unwrap_or(trimmed).trim();
    if stripped.is_empty() {
        return None;
    }
    if stripped == "LM"
        || stripped.starts_with("PL")
        || stripped.starts_with("RD")
        || stripped.starts_with("OLAK")
        || stripped.starts_with("UU")
        || stripped.starts_with("LL")
        || stripped.starts_with("FL")
    {
        Some(stripped.to_string())
    } else {
        None
    }
}

fn generate_cpn() -> String {
    const ALPHABET: &[u8] = b"abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_-";
    static CPN_SEQ: AtomicU64 = AtomicU64::new(1);
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_or(0, |d| d.as_nanos() as u64);
    let seq = CPN_SEQ.fetch_add(1, Ordering::Relaxed);
    let mut state = nanos ^ seq.wrapping_mul(0x9E37_79B9_7F4A_7C15) ^ 0xA076_1D64_78BD_642F;
    let mut out = String::with_capacity(16);
    for _ in 0..16 {
        // SplitMix64 step ensures uniform 6-bit indexing across the CPN alphabet.
        state = state.wrapping_add(0x9E37_79B9_7F4A_7C15);
        let mut z = state;
        z = (z ^ (z >> 30)).wrapping_mul(0xBF58_476D_1CE4_E5B9);
        z = (z ^ (z >> 27)).wrapping_mul(0x94D0_49BB_1331_11EB);
        z ^= z >> 31;
        out.push(ALPHABET[(z as usize) & 63] as char);
    }
    out
}

fn has_query_param(url: &str, key: &str) -> bool {
    let Some((_, query)) = url.split_once('?') else {
        return false;
    };
    query.split('&').any(|pair| {
        let name = pair.split('=').next().unwrap_or("");
        name == key
    })
}

fn append_query_param(url: &mut String, key: &str, encoded_value: &str) {
    if has_query_param(url, key) {
        return;
    }
    let sep = if url.contains('?') { '&' } else { '?' };
    url.push(sep);
    url.push_str(key);
    url.push('=');
    url.push_str(encoded_value);
}

#[cfg(test)]
fn build_videostats_url(
    base_url: &str,
    cpn: &str,
    _playlist_id: Option<&str>,
    duration_secs: Option<u64>,
    is_watchtime: bool,
    hl: &str,
) -> String {
    let gl = normalize_ytm_region(hl).unwrap_or_else(|| "US".to_string());
    let watch_secs = if is_watchtime {
        Some(
            duration_secs
                .filter(|&d| d > 0)
                .map_or(30, |d| d.clamp(5, 35)),
        )
    } else {
        None
    };
    build_videostats_url_with_region(
        base_url,
        cpn,
        _playlist_id,
        duration_secs,
        watch_secs,
        hl,
        &gl,
    )
}

fn build_videostats_url_with_region(
    base_url: &str,
    cpn: &str,
    _playlist_id: Option<&str>,
    duration_secs: Option<u64>,
    watched_secs: Option<u64>,
    hl: &str,
    gl: &str,
) -> String {
    let mut url = if let Some(rest) = base_url.strip_prefix("https://s.youtube.com/") {
        format!("https://music.youtube.com/{rest}")
    } else if let Some(rest) = base_url.strip_prefix("http://s.youtube.com/") {
        format!("https://music.youtube.com/{rest}")
    } else {
        base_url.to_string()
    };

    append_query_param(&mut url, "cpn", cpn);
    append_query_param(&mut url, "ver", "2");
    append_query_param(&mut url, "c", "WEB_REMIX");
    append_query_param(&mut url, "cver", WEB_REMIX_VERSION);
    append_query_param(&mut url, "hl", normalize_ytm_language(hl));
    append_query_param(&mut url, "gl", gl);
    if let Some(dur) = duration_secs.filter(|&d| d > 0) {
        append_query_param(&mut url, "len", &format!("{dur}.000"));
    }

    if let Some(watch_secs) = watched_secs {
        let formatted = format!("{watch_secs}.000");
        append_query_param(&mut url, "st", "0.000");
        append_query_param(&mut url, "et", &formatted);
        append_query_param(&mut url, "cmt", &formatted);
        append_query_param(&mut url, "rt", &formatted);
        append_query_param(&mut url, "state", "playing");
        append_query_param(&mut url, "final", "1");
    } else {
        append_query_param(&mut url, "cmt", "0");
    }

    url
}

fn query_tokens(text: &str) -> Vec<String> {
    text.to_lowercase()
        .split(|c: char| !c.is_alphanumeric())
        .filter(|tok| !tok.is_empty())
        .map(str::to_string)
        .collect()
}

fn has_video_or_remix_intent(query: &str) -> bool {
    let lower = query.to_lowercase();
    [
        "slowed",
        "reverb",
        "sped up",
        "speed up",
        "nightcore",
        "remix",
        "cover",
        "live",
        "acoustic",
        "ost",
        "soundtrack",
        "theme",
        "unreleased",
        "leak",
        "mashup",
        "8d",
        "sega",
        "edit",
        "version",
        "versiyon",
        "konser",
        "canlı",
        "canli",
        "akustik",
        "video",
        "klip",
    ]
    .iter()
    .any(|kw| lower.contains(kw))
}

fn track_query_match_score(track: &Track, q_tokens: &[String]) -> usize {
    if q_tokens.is_empty() {
        return 0;
    }
    let hay = format!("{} {}", track.title, track.artist).to_lowercase();
    q_tokens
        .iter()
        .filter(|tok| hay.contains(tok.as_str()))
        .count()
}

/// Merges unfiltered Top Result + songs/videos from `search_rich` with strict Songs-tab tracks,
/// surfacing the exact searched track first whether it is an official Art Track or a video/remix/OST.
pub(crate) fn merge_hybrid_search_tracks(
    query: &str,
    rich: &RichSearchResult,
    filtered_songs: Vec<Track>,
) -> Vec<Track> {
    let q_tokens = query_tokens(query);
    let video_intent = has_video_or_remix_intent(query);

    let mut out: Vec<Track> = Vec::new();
    let mut seen: std::collections::HashSet<String> = std::collections::HashSet::new();
    let mut push = |t: Track| {
        if !t.id.is_empty() && seen.insert(t.id.clone()) {
            out.push(t);
        }
    };

    let top_song_score = rich
        .songs
        .first()
        .map_or(0, |t| track_query_match_score(t, &q_tokens));
    let top_video_score = rich
        .videos
        .first()
        .map_or(0, |t| track_query_match_score(t, &q_tokens));
    let prefer_video_first = !rich.videos.is_empty()
        && (rich.songs.is_empty()
            || top_video_score > top_song_score
            || (video_intent && top_video_score >= top_song_score));

    if prefer_video_first {
        for v in rich.videos.iter().take(3) {
            push(v.clone());
        }
        for s in rich.songs.iter().take(4) {
            push(s.clone());
        }
    } else {
        for s in rich.songs.iter().take(5) {
            push(s.clone());
        }
        if video_intent || top_video_score >= q_tokens.len().max(1) {
            for v in rich.videos.iter().take(2) {
                push(v.clone());
            }
        }
    }

    for s in filtered_songs {
        push(s);
    }
    for s in rich.songs.iter().skip(5) {
        push(s.clone());
    }
    for v in &rich.videos {
        push(v.clone());
    }
    out
}

fn is_valid_ytm_video_id(raw: &str) -> bool {
    let clean = raw.trim();
    !clean.is_empty()
        && !clean.starts_with("local:")
        && !clean.starts_with("jiosaavn:")
        && crate::providers::servers::parse_server_item_id(clean).is_none()
}

fn normalize_endless_playlist_id(raw: &str) -> Option<String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() || trimmed.starts_with("local:") {
        return None;
    }
    let bare = trimmed.strip_prefix("VL").unwrap_or(trimmed).trim();
    if bare.is_empty() || bare == "LM" || bare == "SE" || bare.starts_with("UC") {
        return None;
    }
    if bare.starts_with("RD") {
        Some(bare.to_string())
    } else if bare.starts_with("PL") || bare.starts_with("OLAK") {
        Some(format!("RDAMPL{bare}"))
    } else {
        None
    }
}

fn is_non_music_clutter(title: &str) -> bool {
    let lower = title.to_ascii_lowercase();
    lower.contains("interview")
        || lower.contains("behind the scenes")
        || lower.contains("making of")
        || lower.contains("reaction")
        || lower.contains("teaser")
        || lower.contains("trailer")
}

/// Scores, deduplicates, filters, and artist-diversifies candidate radio tracks from one or more
/// InnerTube `next` batches `(is_playlist_automix, tracks)`.
pub(crate) fn rank_and_diversify_recommendations(
    batches: &[(bool, Vec<Track>)],
    seed_video_ids: &[String],
    exclude_video_ids: &[String],
    preferred_artists: &[String],
    limit: usize,
) -> Vec<Track> {
    if limit == 0 {
        return Vec::new();
    }

    let mut excluded_ids: std::collections::HashSet<&str> = std::collections::HashSet::new();
    for id in seed_video_ids.iter().chain(exclude_video_ids.iter()) {
        let trimmed = id.trim();
        if !trimmed.is_empty() {
            excluded_ids.insert(trimmed);
        }
    }

    let preferred_artist_keys: std::collections::HashSet<String> = preferred_artists
        .iter()
        .map(|a| primary_artist_query(a).to_ascii_lowercase())
        .filter(|a| !a.is_empty())
        .collect();

    struct Candidate {
        track: Track,
        primary_artist_key: String,
        score: i32,
        batch_hits: usize,
        from_playlist_automix: bool,
        first_seen_order: usize,
    }

    let mut by_id: HashMap<String, usize> = HashMap::new();
    let mut by_song_key: HashMap<(String, String), usize> = HashMap::new();
    let mut candidates: Vec<Candidate> = Vec::new();
    let mut seen_order: usize = 0;

    for (batch_idx, (is_playlist_automix, tracks)) in batches.iter().enumerate() {
        let mut seen_in_batch: std::collections::HashSet<String> = std::collections::HashSet::new();
        for (pos, track) in tracks.iter().enumerate() {
            let id = track.id.trim();
            if id.is_empty()
                || excluded_ids.contains(id)
                || is_non_music_clutter(&track.title)
                || !seen_in_batch.insert(id.to_string())
            {
                continue;
            }
            let song_key = canonical_song_key(&track.title, &track.artist);
            let artist_key = primary_artist_query(&track.artist).to_ascii_lowercase();
            let pos_score = 25i32.saturating_sub(pos.min(25) as i32);

            let existing_idx = by_id.get(id).copied().or_else(|| {
                if !song_key.0.is_empty() && !song_key.1.is_empty() {
                    by_song_key.get(&song_key).copied()
                } else {
                    None
                }
            });

            if let Some(idx) = existing_idx {
                let entry = &mut candidates[idx];
                entry.batch_hits += 1;
                entry.score += 40 + (pos_score / 2);
                if *is_playlist_automix && !entry.from_playlist_automix {
                    entry.from_playlist_automix = true;
                    entry.score += 15;
                }
                if track.is_explicit && !entry.track.is_explicit {
                    entry.track = track.clone();
                }
            } else {
                let mut score = pos_score;
                if *is_playlist_automix {
                    score += 12;
                }
                // Subtle tie-breaker for listener affinity without hijacking YTM's song-similarity order.
                if !artist_key.is_empty() && preferred_artist_keys.contains(&artist_key) {
                    score += 4;
                }
                // Slight tie-breaker preference for earlier batches (automix / primary seed).
                score -= (batch_idx as i32) * 2;

                let idx = candidates.len();
                by_id.insert(id.to_string(), idx);
                if !song_key.0.is_empty() && !song_key.1.is_empty() {
                    by_song_key.insert(song_key, idx);
                }
                candidates.push(Candidate {
                    track: track.clone(),
                    primary_artist_key: artist_key,
                    score,
                    batch_hits: 1,
                    from_playlist_automix: *is_playlist_automix,
                    first_seen_order: seen_order,
                });
                seen_order += 1;
            }
        }
    }

    candidates.sort_by(|a, b| {
        b.score
            .cmp(&a.score)
            .then_with(|| b.batch_hits.cmp(&a.batch_hits))
            .then_with(|| a.first_seen_order.cmp(&b.first_seen_order))
    });

    // Interleave with artist diversity: avoid back-to-back same primary artist and cap any
    // artist to at most 2 tracks per 10-track sliding window when other artists remain.
    let mut pool: Vec<Candidate> = candidates;
    let mut result: Vec<Track> = Vec::with_capacity(limit.min(pool.len()));
    let mut recent_artists: Vec<String> = Vec::new();

    while !pool.is_empty() && result.len() < limit {
        let last_artist = recent_artists.last().map(String::as_str);
        let window_start = recent_artists.len().saturating_sub(9);
        let window = &recent_artists[window_start..];

        let pick_idx = pool
            .iter()
            .position(|c| {
                let same_as_last = !c.primary_artist_key.is_empty()
                    && last_artist == Some(c.primary_artist_key.as_str());
                let window_count = if c.primary_artist_key.is_empty() {
                    0
                } else {
                    window
                        .iter()
                        .filter(|a| a.as_str() == c.primary_artist_key.as_str())
                        .count()
                };
                !same_as_last && window_count < 2
            })
            .or_else(|| {
                pool.iter().position(|c| {
                    c.primary_artist_key.is_empty()
                        || last_artist != Some(c.primary_artist_key.as_str())
                })
            })
            .unwrap_or(0);

        let chosen = pool.remove(pick_idx);
        recent_artists.push(chosen.primary_artist_key);
        result.push(chosen.track);
    }

    result
}

/// Maps the dislike flag to the InnerTube rating endpoint.
fn dislike_endpoint(disliked: bool) -> &'static str {
    if disliked {
        "like/dislike"
    } else {
        "like/removelike"
    }
}

/// Maps the artist subscription flag to the InnerTube subscription endpoint.
fn subscribe_endpoint(subscribed: bool) -> &'static str {
    if subscribed {
        "subscription/subscribe"
    } else {
        "subscription/unsubscribe"
    }
}

fn validate_videostats_url(raw: &str) -> Result<reqwest::Url> {
    let parsed = reqwest::Url::parse(raw.trim())
        .map_err(|err| anyhow!("Invalid YouTube Music telemetry URL: {err}"))?;
    let host = parsed
        .host_str()
        .map(|h| h.trim_end_matches('.').to_ascii_lowercase())
        .unwrap_or_default();
    let allowed_host = host == "youtube.com"
        || host.ends_with(".youtube.com")
        || host == "google.com"
        || host.ends_with(".google.com");
    if parsed.scheme() != "https"
        || !parsed.username().is_empty()
        || parsed.password().is_some()
        || !allowed_host
    {
        return Err(anyhow!("Rejected untrusted YouTube Music telemetry URL"));
    }
    Ok(parsed)
}

fn no_redirect_http_client() -> Result<&'static Client> {
    static NO_REDIRECT_HTTP: OnceLock<Client> = OnceLock::new();
    if let Some(client) = NO_REDIRECT_HTTP.get() {
        return Ok(client);
    }
    let built = Client::builder()
        .redirect(reqwest::redirect::Policy::none())
        .connect_timeout(Duration::from_secs(6))
        .build()
        .map_err(|err| anyhow!("Failed to build no-redirect HTTP client: {err}"))?;
    Ok(NO_REDIRECT_HTTP.get_or_init(|| built))
}

#[cfg(test)]
mod tests {
    use super::{
        accept_language_header, build_videostats_url, dislike_endpoint, generate_cpn,
        insert_bounded_playlist_cache, is_manual_user_playlist_id, is_mix_playlist_id,
        is_valid_ytm_video_id, normalize_endless_playlist_id, normalize_playback_playlist_id,
        prefer_explicit_order, primary_artist_query, rank_and_diversify_recommendations,
        select_best_ytm_attribution_match, subscribe_endpoint, validate_videostats_url, ArtistPage,
        Client, ExtractedCookies, HashMap, Instant, YtMusicClient, MAX_PLAYLIST_CACHE_ENTRIES,
    };
    use crate::providers::{ProviderSource, Track};

    #[test]
    fn dislike_endpoint_maps_flag() {
        assert_eq!(dislike_endpoint(true), "like/dislike");
        assert_eq!(dislike_endpoint(false), "like/removelike");
    }

    #[test]
    fn subscribe_endpoint_maps_flag() {
        assert_eq!(subscribe_endpoint(true), "subscription/subscribe");
        assert_eq!(subscribe_endpoint(false), "subscription/unsubscribe");
    }

    fn dummy(id: &str, title: &str, artist: &str, is_explicit: bool) -> Track {
        Track {
            id: id.into(),
            title: title.into(),
            artist: artist.into(),
            album: String::new(),
            duration_secs: Some(200),
            thumbnail_url: None,
            source: ProviderSource::YouTubeMusic,
            audio_badge: None,
            set_video_id: None,
            liked: false,
            album_id: None,
            is_explicit,
        }
    }

    #[test]
    fn extracts_primary_artist_name_without_features() {
        assert_eq!(primary_artist_query("The Weeknd, Daft Punk"), "The Weeknd");
        assert_eq!(
            primary_artist_query("The Weeknd feat. Daft Punk"),
            "The Weeknd"
        );
        assert_eq!(
            primary_artist_query("The Weeknd (ft. Ariana Grande)"),
            "The Weeknd"
        );
        assert_eq!(
            primary_artist_query("Tyler, The Creator"),
            "Tyler, The Creator"
        );
    }

    #[test]
    fn promotes_explicit_tracks_above_clean_duplicates() {
        let mut tracks = vec![
            dummy("other", "Blinding Lights", "The Weeknd", false),
            dummy("clean", "Starboy (Clean)", "The Weeknd", false),
            dummy("explicit", "Starboy", "The Weeknd", true),
        ];
        prefer_explicit_order(&mut tracks);
        let ids: Vec<&str> = tracks.iter().map(|t| t.id.as_str()).collect();
        assert_eq!(ids, vec!["other", "explicit", "clean"]);
    }

    #[test]
    fn filters_manual_playlists_and_recognizes_ytm_mixes() {
        assert!(is_manual_user_playlist_id("VLPLabc123"));
        assert!(is_manual_user_playlist_id("PLabc123"));
        assert!(!is_manual_user_playlist_id("RDCLAK5uy_abc"));
        assert!(is_mix_playlist_id("RDCLAK5uy_abc"));
        assert!(is_mix_playlist_id("RDTMAK5uy_xyz"));
        assert!(!is_mix_playlist_id("VLPLabc123"));
    }

    #[test]
    fn normalizes_playback_playlist_ids_and_builds_videostats_urls() {
        assert_eq!(
            normalize_playback_playlist_id("VLPLabc123").as_deref(),
            Some("PLabc123")
        );
        assert_eq!(
            normalize_playback_playlist_id("OLAK5uy_xyz").as_deref(),
            Some("OLAK5uy_xyz")
        );
        assert_eq!(normalize_playback_playlist_id("LM").as_deref(), Some("LM"));
        assert_eq!(normalize_playback_playlist_id("MPREb_album"), None);

        let cpn1 = generate_cpn();
        let cpn2 = generate_cpn();
        assert_eq!(cpn1.len(), 16);
        assert_ne!(cpn1, cpn2);

        let pb = build_videostats_url(
            "https://s.youtube.com/api/stats/playback?docid=abc&ei=123",
            "CPN1234567890123",
            Some("VLPLtest99"),
            Some(210),
            false,
            "en",
        );
        assert!(pb.starts_with("https://music.youtube.com/api/stats/playback?"));
        assert!(pb.contains("cpn=CPN1234567890123"));
        assert!(pb.contains("c=WEB_REMIX"));
        assert!(pb.contains("hl=en"));
        assert!(!pb.contains("list="));
        assert!(pb.contains("cmt=0"));
        assert!(!pb.contains("final=1"));

        let wt = build_videostats_url(
            "https://s.youtube.com/api/stats/watchtime?docid=abc&ver=2",
            "CPN1234567890123",
            Some("MPREb_album"),
            Some(210),
            true,
            "tr-TR",
        );
        assert!(wt.starts_with("https://music.youtube.com/api/stats/watchtime?"));
        assert!(wt.contains("st=0.000"));
        assert!(wt.contains("et=35.000"));
        assert!(wt.contains("final=1"));
        assert!(wt.contains("hl=tr"));
        assert!(!wt.contains("list="));
        assert_eq!(wt.matches("ver=2").count(), 1);
    }

    #[tokio::test]
    async fn set_language_normalizes_codes_and_clears_caches_on_change() {
        let client = YtMusicClient::new(Client::new(), ExtractedCookies::default());
        assert_eq!(client.language.read().await.as_str(), "en");
        assert_eq!(accept_language_header("en"), "en-US,en;q=0.9");
        assert_eq!(accept_language_header("tr"), "tr-TR,tr;q=0.9");
        assert_eq!(accept_language_header("ru"), "ru-RU,ru;q=0.9");

        client
            .playlist_cache
            .lock()
            .await
            .insert("VL1".to_string(), (Instant::now(), Vec::new()));
        client
            .artist_cache
            .lock()
            .await
            .insert("UC1".to_string(), (Instant::now(), ArtistPage::default()));

        // Same normalized language and region ("en-US" -> hl="en", gl="US") keeps caches intact.
        client.set_language("en-US").await;
        assert_eq!(client.language.read().await.as_str(), "en");
        assert_eq!(client.region.read().await.as_str(), "US");
        assert_eq!(client.playlist_cache.lock().await.len(), 1);
        assert_eq!(client.artist_cache.lock().await.len(), 1);

        // Region-only change ("en-GB" -> hl="en", gl="GB") clears both caches.
        client.set_language("en-GB").await;
        assert_eq!(client.language.read().await.as_str(), "en");
        assert_eq!(client.region.read().await.as_str(), "GB");
        assert!(client.playlist_cache.lock().await.is_empty());
        assert!(client.artist_cache.lock().await.is_empty());

        client
            .playlist_cache
            .lock()
            .await
            .insert("VL1".to_string(), (Instant::now(), Vec::new()));
        client
            .artist_cache
            .lock()
            .await
            .insert("UC1".to_string(), (Instant::now(), ArtistPage::default()));

        // Switching to Turkish normalizes "tr-TR" -> "tr" and clears both caches.
        client.set_language("tr-TR").await;
        assert_eq!(client.language.read().await.as_str(), "tr");
        assert!(client.playlist_cache.lock().await.is_empty());
        assert!(client.artist_cache.lock().await.is_empty());
        assert_eq!(client.base_context().await["context"]["client"]["hl"], "tr");

        // Switching to Russian normalizes "ru_RU" -> "ru".
        client.set_language("ru_RU").await;
        assert_eq!(client.language.read().await.as_str(), "ru");
        assert_eq!(client.base_context().await["context"]["client"]["hl"], "ru");

        // Unsupported language falls back to "en".
        client.set_language("fr").await;
        assert_eq!(client.language.read().await.as_str(), "en");
    }

    #[tokio::test]
    async fn playlist_cache_is_bounded_by_max_entries() {
        let mut cache = HashMap::new();
        for idx in 0..(MAX_PLAYLIST_CACHE_ENTRIES + 8) {
            insert_bounded_playlist_cache(&mut cache, format!("VL{idx}"), Vec::new());
            assert!(cache.len() <= MAX_PLAYLIST_CACHE_ENTRIES);
        }
        assert_eq!(cache.len(), MAX_PLAYLIST_CACHE_ENTRIES);
    }

    #[test]
    fn ranks_and_diversifies_endless_recommendations() {
        assert_eq!(
            normalize_endless_playlist_id("VLPLabc123").as_deref(),
            Some("RDAMPLPLabc123")
        );
        assert_eq!(
            normalize_endless_playlist_id("RDCLAK5uy_abc").as_deref(),
            Some("RDCLAK5uy_abc")
        );
        assert_eq!(normalize_endless_playlist_id("VLLM"), None);

        let playlist_batch = vec![
            dummy("seed1", "Seed Song", "Seed Artist", false),
            dummy("t1", "Midnight Run", "Artist A", false),
            dummy("t2", "City Lights", "Artist A", false),
            dummy("t3", "Neon Echo", "Artist A", false),
            dummy("clutter", "Track Behind the Scenes", "Artist B", false),
        ];
        let seed_batch = vec![
            dummy("excluded1", "Already Played", "Artist C", false),
            dummy("t1_dup", "Midnight Run (Clean)", "Artist A", false),
            dummy("consensus", "Consensus Hit", "Artist D", false),
            dummy("t4", "Velvet Sky", "Artist E", false),
        ];
        let secondary_batch = vec![
            dummy("consensus", "Consensus Hit", "Artist D", true),
            dummy("t5", "Aurora", "Artist F", false),
        ];

        let ranked = rank_and_diversify_recommendations(
            &[
                (true, playlist_batch),
                (false, seed_batch),
                (false, secondary_batch),
            ],
            &["seed1".to_string()],
            &["excluded1".to_string()],
            &["Artist D".to_string()],
            10,
        );
        let ids: Vec<&str> = ranked.iter().map(|t| t.id.as_str()).collect();
        assert!(!ids.contains(&"seed1"));
        assert!(!ids.contains(&"excluded1"));
        // "t1_dup" should dedupe with "t1" by canonical (title, artist)
        assert_eq!(
            ranked
                .iter()
                .filter(|t| t.title.starts_with("Midnight Run"))
                .count(),
            1
        );
        // Multi-batch consensus hit ranks in the top 2 and promotes explicit without
        // letting preferred_artists override a stronger automix consensus track.
        assert!(ids.iter().take(2).any(|id| *id == "consensus"));
        let consensus = ranked
            .iter()
            .find(|t| t.id == "consensus")
            .expect("consensus track present");
        assert!(consensus.is_explicit);
        // Non-music clutter tracks are hard-filtered out of recommendations.
        assert!(!ids.contains(&"clutter"));
        assert!(ids.contains(&"t4"));
        // Same primary artist should not appear consecutively when alternatives exist
        for pair in ranked.windows(2) {
            assert_ne!(
                primary_artist_query(&pair[0].artist),
                primary_artist_query(&pair[1].artist)
            );
        }
    }

    #[test]
    fn selects_ytm_attribution_match_with_strict_title_artist_and_duration() {
        let mut local_track = dummy(
            "local:%2Fmusic%2Fmidnight.flac",
            "Midnight City (Remastered)",
            "M83",
            false,
        );
        local_track.duration_secs = Some(243);

        let mut wrong_artist = dummy("vid_wrong_art", "Midnight City", "Cover Band", false);
        wrong_artist.duration_secs = Some(243);

        let mut wrong_duration = dummy("vid_wrong_dur", "Midnight City", "M83", false);
        wrong_duration.duration_secs = Some(320); // > 15s off

        let mut near_duration_match = dummy("vid_good", "Midnight City", "M83", false);
        near_duration_match.duration_secs = Some(250); // 7s off (<= 15s)

        let candidates = [wrong_artist, wrong_duration, near_duration_match];
        let matched = select_best_ytm_attribution_match(&local_track, &candidates)
            .expect("should select close match");
        assert_eq!(matched.id, "vid_good");

        // Unknown candidate duration is allowed when title/artist match strongly.
        let mut unknown_dur = dummy("vid_unknown", "Midnight City", "M83", false);
        unknown_dur.duration_secs = None;
        let unknown_candidates = [unknown_dur];
        let matched_unknown = select_best_ytm_attribution_match(&local_track, &unknown_candidates)
            .expect("unknown dur");
        assert_eq!(matched_unknown.id, "vid_unknown");
    }

    #[tokio::test]
    async fn attribute_personal_track_to_ytm_returns_none_when_unauthenticated() {
        let client = YtMusicClient::new(
            crate::providers::build_http_client(),
            ExtractedCookies::default(),
        );
        let track = dummy("local:%2Fmusic%2Fsong.flac", "Song", "Artist", false);
        let res = client
            .attribute_personal_track_to_ytm(&track)
            .await
            .expect("unauthenticated attribution returns Ok(None)");
        assert!(res.is_none());
    }

    #[tokio::test]
    async fn excludes_local_and_self_hosted_ids_from_ytm_video_helpers() {
        assert!(is_valid_ytm_video_id("dQw4w9WgXcQ"));
        assert!(!is_valid_ytm_video_id(""));
        assert!(!is_valid_ytm_video_id("local:%2Fmusic%2Fsong.flac"));
        assert!(!is_valid_ytm_video_id("jiosaavn:abc"));
        assert!(!is_valid_ytm_video_id("webdav:dav-1:/Music/song.flac"));
        assert!(!is_valid_ytm_video_id("smb:nas-1:Artist/song.flac"));
        assert!(!is_valid_ytm_video_id("jellyfin:jf-1:item-42"));
        assert!(!is_valid_ytm_video_id("subsonic:sub-1:tr-9"));

        let cookies = ExtractedCookies::from_ytm_cookie_header("SAPISID=fake_secret");
        let client = YtMusicClient::new(crate::providers::build_http_client(), cookies);
        client
            .report_playback("webdav:dav-1:/Music/song.flac", None, Some(180))
            .await
            .expect("self-hosted id short-circuits report_playback");
        client
            .report_playback("local:%2Fmusic%2Fsong.flac", None, Some(180))
            .await
            .expect("local id short-circuits report_playback");
    }

    #[test]
    fn canonical_artist_channel_id_strips_library_mpla_prefix() {
        assert_eq!(
            YtMusicClient::canonical_artist_channel_id("MPLAUCedvG7p3d"),
            "UCedvG7p3d"
        );
        assert_eq!(
            YtMusicClient::canonical_artist_channel_id("UCedvG7p3d"),
            "UCedvG7p3d"
        );
        assert_eq!(
            YtMusicClient::canonical_artist_channel_id("MPLAcustom"),
            "MPLAcustom"
        );
    }

    #[tokio::test]
    async fn ensure_channel_scope_does_not_cache_transient_error_and_caches_confirmed_results() {
        use super::ChannelScope;
        use std::time::Duration;

        let offline_http = reqwest::Client::builder()
            .proxy(reqwest::Proxy::all("http://127.0.0.1:1").expect("build offline proxy"))
            .timeout(Duration::from_millis(250))
            .build()
            .expect("build offline client");
        let cookies = ExtractedCookies::from_ytm_cookie_header("SAPISID=test-token-1");
        let client = YtMusicClient::new(offline_http, cookies);

        // Transient network failure must not poison channel_scope with default empty scope.
        client.ensure_channel_scope().await;
        assert!(
            client.channel_scope.read().await.is_none(),
            "transient failure must leave channel_scope uncached for retry"
        );

        // Explicit Err(()) leaves channel_scope None.
        client.apply_brand_scope_result(Err(())).await;
        assert!(client.channel_scope.read().await.is_none());

        // Confirmed brand account caches the scope.
        let brand = ChannelScope {
            data_sync_id: Some("1234567890||".to_string()),
            page_id: Some("1000000000".to_string()),
        };
        client
            .apply_brand_scope_result(Ok(Some(brand.clone())))
            .await;
        assert_eq!(
            client
                .channel_scope
                .read()
                .await
                .as_ref()
                .and_then(|s| s.page_id.as_deref()),
            brand.page_id.as_deref()
        );

        // Confirmed non-brand account (Ok(None)) caches default scope so we do not re-query.
        *client.channel_scope.write().await = None;
        client.apply_brand_scope_result(Ok(None)).await;
        assert!(client.channel_scope.read().await.is_some());
        assert!(client
            .channel_scope
            .read()
            .await
            .as_ref()
            .unwrap()
            .page_id
            .is_none());
    }

    #[test]
    fn ensure_playlist_mutation_and_feedback_validators_enforce_success() {
        use serde_json::json;

        // browse/edit_playlist validator
        assert!(YtMusicClient::ensure_playlist_mutation_succeeded(
            &json!({"status": "STATUS_SUCCEEDED"}),
            "playlist update"
        )
        .is_ok());
        assert!(YtMusicClient::ensure_playlist_mutation_succeeded(
            &json!({"status": "STATUS_FAILED"}),
            "playlist update"
        )
        .is_err());
        assert!(YtMusicClient::ensure_playlist_mutation_succeeded(
            &json!({"status": "STATUS_UNKNOWN"}),
            "playlist update"
        )
        .is_err());
        assert!(
            YtMusicClient::ensure_playlist_mutation_succeeded(&json!({}), "playlist update")
                .is_err()
        );
        assert!(YtMusicClient::ensure_playlist_mutation_succeeded(
            &json!({"status": "STATUS_SUCCEEDED", "error": {"code": 403}}),
            "playlist update"
        )
        .is_err());

        // feedback validator
        assert!(YtMusicClient::ensure_feedback_succeeded(
            &json!({"feedbackResponses": [{"isProcessed": true}]}),
            "listening history removal"
        )
        .is_ok());
        assert!(YtMusicClient::ensure_feedback_succeeded(
            &json!({"feedbackResponses": [{"isProcessed": false}]}),
            "listening history removal"
        )
        .is_err());
        assert!(YtMusicClient::ensure_feedback_succeeded(
            &json!({"feedbackResponses": [{"isProcessed": true}, {"isProcessed": false}]}),
            "listening history removal"
        )
        .is_err());
        assert!(YtMusicClient::ensure_feedback_succeeded(
            &json!({"feedbackResponses": []}),
            "listening history removal"
        )
        .is_err());
        assert!(YtMusicClient::ensure_feedback_succeeded(
            &json!({"feedbackResponses": [{"isProcessed": true}], "error": {"code": 400}}),
            "listening history removal"
        )
        .is_err());

        // general like/subscription mutation validator
        assert!(YtMusicClient::ensure_mutation_response_ok(
            &json!({"actions": []}),
            "track like update"
        )
        .is_ok());
        assert!(YtMusicClient::ensure_mutation_response_ok(
            &json!({"error": {"code": 403}}),
            "track like update"
        )
        .is_err());
        assert!(YtMusicClient::ensure_mutation_response_ok(
            &json!({"status": "STATUS_FAILED"}),
            "artist subscription update"
        )
        .is_err());
    }

    #[tokio::test]
    async fn remove_from_playlist_validates_ids_and_routes_liked_music_without_set_video_id() {
        use std::time::Duration;

        let offline_http = reqwest::Client::builder()
            .proxy(reqwest::Proxy::all("http://127.0.0.1:1").expect("build offline proxy"))
            .timeout(Duration::from_millis(250))
            .build()
            .expect("build offline client");
        let cookies = ExtractedCookies::from_ytm_cookie_header("SAPISID=test-token-1");
        let client = YtMusicClient::new(offline_http, cookies);

        let empty_like = client
            .set_like_status("   ", true)
            .await
            .expect_err("blank video id rejected");
        assert!(empty_like.to_string().contains("Missing target video ID"));

        let empty_pl = client
            .remove_from_playlist("   ", "test-track-1", "set-1")
            .await
            .expect_err("blank playlist id rejected");
        assert!(empty_pl
            .to_string()
            .contains("Missing playlist or video ID"));

        let empty_vid = client
            .remove_from_playlist("VLPL123", "   ", "set-1")
            .await
            .expect_err("blank video id rejected");
        assert!(empty_vid
            .to_string()
            .contains("Missing playlist or video ID"));

        let empty_set = client
            .remove_from_playlist("VLPL123", "test-track-1", "   ")
            .await
            .expect_err("regular playlist requires set_video_id");
        assert!(empty_set.to_string().contains("Missing playlist item ID"));

        // VLLM and LM must bypass set_video_id validation and route directly to like/removelike
        // (which fails here due to the offline proxy rather than "Missing playlist item ID").
        for liked_id in ["VLLM", "LM", " VLLM "] {
            let err = client
                .remove_from_playlist(liked_id, "test-track-1", "")
                .await
                .expect_err("offline proxy rejects network call");
            assert!(
                !err.to_string().contains("Missing playlist item ID"),
                "liked playlist {liked_id} should route to set_like_status without set_video_id, got: {err}"
            );
        }
    }

    #[test]
    fn build_move_playlist_track_action_handles_successor_and_end_of_list() {
        let before = YtMusicClient::build_move_playlist_track_action("set-a", Some("set-b"));
        assert_eq!(before["action"], "ACTION_MOVE_VIDEO_BEFORE");
        assert_eq!(before["setVideoId"], "set-a");
        assert_eq!(before["movedSetVideoIdSuccessor"], "set-b");

        let end = YtMusicClient::build_move_playlist_track_action("set-a", None);
        assert_eq!(end["action"], "ACTION_MOVE_VIDEO_BEFORE");
        assert_eq!(end["setVideoId"], "set-a");
        assert!(end.get("movedSetVideoIdSuccessor").is_none());

        let blank_succ = YtMusicClient::build_move_playlist_track_action("set-a", Some("   "));
        assert!(blank_succ.get("movedSetVideoIdSuccessor").is_none());
    }

    #[tokio::test]
    async fn move_playlist_track_validates_auth_and_ids() {
        let unauth_client = YtMusicClient::new(
            crate::providers::build_http_client(),
            ExtractedCookies::default(),
        );
        let unauth_err = unauth_client
            .move_playlist_track("VLPL123", "set-1", Some("set-2"))
            .await
            .expect_err("unauthenticated reorder rejected");
        assert!(unauth_err.to_string().contains("Sign in"));

        let cookies = ExtractedCookies::from_ytm_cookie_header("SAPISID=test-token-1");
        let client = YtMusicClient::new(crate::providers::build_http_client(), cookies);
        let lm_err = client
            .move_playlist_track("VLLM", "set-1", None)
            .await
            .expect_err("LM playlist reorder rejected");
        assert!(lm_err.to_string().contains("cannot be reordered"));

        let empty_set = client
            .move_playlist_track("VLPL123", "   ", Some("set-2"))
            .await
            .expect_err("blank set_video_id rejected");
        assert!(empty_set.to_string().contains("Missing playlist item ID"));
    }

    #[tokio::test]
    async fn set_language_clears_caches_on_region_only_change() {
        let client = YtMusicClient::new(
            crate::providers::build_http_client(),
            ExtractedCookies::default(),
        );
        client.set_language("en-US").await;
        client.playlist_cache.lock().await.insert(
            "VLPL1".to_string(),
            (
                Instant::now(),
                vec![dummy("test-track-1", "Song", "Test Artist", false)],
            ),
        );
        client.artist_cache.lock().await.insert(
            "UCtest".to_string(),
            (Instant::now(), ArtistPage::default()),
        );

        // Switching region only (en-US -> en-GB) must clear locale-dependent caches.
        client.set_language("en-GB").await;
        assert!(client.playlist_cache.lock().await.is_empty());
        assert!(client.artist_cache.lock().await.is_empty());

        // Re-populating and calling set_language with the same en-GB locale preserves caches.
        client.playlist_cache.lock().await.insert(
            "VLPL1".to_string(),
            (
                Instant::now(),
                vec![dummy("test-track-1", "Song", "Test Artist", false)],
            ),
        );
        client.set_language("en-GB").await;
        assert_eq!(client.playlist_cache.lock().await.len(), 1);
    }

    #[test]
    fn empty_playlist_browse_validity_and_truncation_cache_guards() {
        use anyhow::anyhow;
        use serde_json::json;

        assert!(YtMusicClient::is_valid_browse_response(&Ok(json!({
            "contents": {}
        }))));
        assert!(!YtMusicClient::is_valid_browse_response(&Ok(json!({
            "error": {"code": 404}
        }))));
        assert!(!YtMusicClient::is_valid_browse_response(&Err(anyhow!(
            "network failure"
        ))));

        assert!(YtMusicClient::should_cache_playlist_tracks(true, None));
        assert!(!YtMusicClient::should_cache_playlist_tracks(false, None));
        assert!(!YtMusicClient::should_cache_playlist_tracks(
            true,
            Some("next-page-token")
        ));
    }

    #[test]
    fn validate_videostats_url_accepts_google_https_and_rejects_untrusted() {
        assert!(validate_videostats_url("https://s.youtube.com/api/stats/playback").is_ok());
        assert!(validate_videostats_url("https://music.youtube.com/api/stats/watchtime").is_ok());
        assert!(validate_videostats_url("https://video.google.com/stats").is_ok());
        assert!(validate_videostats_url("http://s.youtube.com/api/stats/playback").is_err());
        assert!(validate_videostats_url("https://evil.example/stats").is_err());
        assert!(validate_videostats_url("https://youtube.com.evil.example/stats").is_err());
        assert!(validate_videostats_url("https://user@s.youtube.com/stats").is_err());
    }

    #[tokio::test]
    async fn watchtime_token_cache_evicts_when_full_and_consumes_once() {
        use crate::providers::ytmusic::MAX_WATCHTIME_TOKEN_ENTRIES;
        let client = YtMusicClient::new(
            crate::providers::build_http_client(),
            ExtractedCookies::default(),
        );
        for i in 0..(MAX_WATCHTIME_TOKEN_ENTRIES + 8) {
            client
                .cache_watchtime_token(&format!("vid-{i}"), format!("https://s.youtube.com/wt/{i}"))
                .await;
        }
        assert!(client.watchtime_tokens.lock().await.len() <= MAX_WATCHTIME_TOKEN_ENTRIES);

        let latest = format!("vid-{}", MAX_WATCHTIME_TOKEN_ENTRIES + 7);
        assert_eq!(
            client.take_cached_watchtime_token(&latest).await.as_deref(),
            Some(
                format!(
                    "https://s.youtube.com/wt/{}",
                    MAX_WATCHTIME_TOKEN_ENTRIES + 7
                )
                .as_str()
            )
        );
        assert!(client.take_cached_watchtime_token(&latest).await.is_none());
    }
}
