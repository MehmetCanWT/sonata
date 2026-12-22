//! Serverless music discovery clients powered by open-license graph sources:
//! - **MusicBrainz WS/2**: MBID lookup & artist recording catalog with strict 1 req/s pacing and
//!   180-day SQLite caching.
//! - **ListenBrainz Labs**: CC0 `similar-artists` and `similar-recordings` APIs with zero API key
//!   and 30-day SQLite caching.
//! - **Optional User CF / Last.fm**: enabled strictly when the user supplies credentials.

pub mod profile;

use crate::cache::CacheDb;
use crate::error::CoreError;
use crate::stats::{
    canonical_track_key, normalize_artist_key, PlayOutcome, StatsDb, StoredDiscoveryCandidate,
};
use crate::SONATA_REPO_USER_AGENT;
use reqwest::header::{ACCEPT, AUTHORIZATION, USER_AGENT};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::collections::{HashMap, HashSet};
use std::sync::Arc;
use std::time::{Duration, Instant};
use tokio::sync::Mutex;

const MB_BASE_URL: &str = "https://musicbrainz.org/ws/2";
const LB_LABS_BASE_URL: &str = "https://labs.api.listenbrainz.org";
const LB_API_BASE_URL: &str = "https://api.listenbrainz.org/1";
const LASTFM_API_BASE_URL: &str = "https://ws.audioscrobbler.com/2.0";

const LB_SIMILAR_ALGORITHM: &str =
    "session_based_days_7500_session_300_contribution_5_threshold_10_limit_100_filter_true_skip_30";

pub const MB_CACHE_TTL_SECS: i64 = 180 * 86_400;
pub const LB_CACHE_TTL_SECS: i64 = 30 * 86_400;
pub const CANDIDATE_TTL_SECS: i64 = 30 * 86_400;
const MB_MIN_INTERVAL: Duration = Duration::from_secs(1);

/// Graph source that produced a discovery candidate.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum DiscoverySource {
    ListenBrainzSimilarArtists,
    ListenBrainzSimilarRecordings,
    ListenBrainzUserCf,
    LastFmSimilar,
}

impl DiscoverySource {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::ListenBrainzSimilarArtists => "listenbrainz_similar_artists",
            Self::ListenBrainzSimilarRecordings => "listenbrainz_similar_recordings",
            Self::ListenBrainzUserCf => "listenbrainz_user_cf",
            Self::LastFmSimilar => "lastfm_similar",
        }
    }

    pub fn parse(raw: &str) -> Self {
        match raw.trim().to_ascii_lowercase().as_str() {
            "listenbrainz_similar_artists" => Self::ListenBrainzSimilarArtists,
            "listenbrainz_user_cf" => Self::ListenBrainzUserCf,
            "lastfm_similar" => Self::LastFmSimilar,
            _ => Self::ListenBrainzSimilarRecordings,
        }
    }
}

/// Listening-history seed chosen for graph expansion.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct DiscoverySeed {
    pub canonical_key: String,
    pub title: String,
    pub artist: String,
    pub artist_key: String,
    pub reason: String,
    pub weight: f32,
    pub cluster_id: Option<u16>,
}

/// Candidate track discovered from an external similarity or CF graph before provider resolution.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct DiscoveryCandidateRecord {
    pub candidate_key: String,
    pub title: String,
    pub artist: String,
    pub artist_key: String,
    pub recording_mbid: Option<String>,
    pub artist_mbid: Option<String>,
    pub source: DiscoverySource,
    pub seed_key: Option<String>,
    pub seed_cluster_id: Option<u16>,
    pub collab_score: f32,
    pub global_popularity: f32,
    pub tags: Vec<String>,
}

/// Configuration controlling a single [`sync_discovery_candidates`] run.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DiscoverySyncConfig {
    pub max_seeds: usize,
    pub max_candidates_per_seed: usize,
    pub listenbrainz_username: Option<String>,
    pub listenbrainz_token: Option<String>,
    pub lastfm_api_key: Option<String>,
    pub offline_only: bool,
}

impl Default for DiscoverySyncConfig {
    fn default() -> Self {
        Self {
            max_seeds: 12,
            max_candidates_per_seed: 20,
            listenbrainz_username: None,
            listenbrainz_token: None,
            lastfm_api_key: None,
            offline_only: false,
        }
    }
}

/// Summary report returned by [`sync_discovery_candidates`].
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct DiscoverySyncReport {
    pub seeds_selected: usize,
    pub candidates_fetched: usize,
    pub candidates_filtered: usize,
    pub candidates_stored: usize,
    pub cache_hits: usize,
    pub warnings: Vec<String>,
}

/// Parsed row from ListenBrainz Labs `similar-artists/json`.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct SimilarArtistEntry {
    pub artist_mbid: String,
    pub name: String,
    pub score: f32,
}

/// Parsed row from ListenBrainz Labs `similar-recordings/json`.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct SimilarRecordingEntry {
    pub recording_mbid: String,
    pub recording_name: String,
    pub artist_name: String,
    pub artist_mbid: Option<String>,
    pub score: f32,
}

/// Picks up to `max_seeds` (hard-capped at 12) balanced across `on_repeat`, `forgotten_favorites`,
/// and `liked_or_top`, enforcing a maximum of 2 seeds per `artist_key`.
pub fn select_discovery_seeds(
    stats: &StatsDb,
    max_seeds: usize,
) -> Result<Vec<DiscoverySeed>, CoreError> {
    if max_seeds == 0 {
        return Ok(Vec::new());
    }
    let cap = max_seeds.min(12);
    let events = stats.query_play_events_for_mixes(5_000)?;
    let liked_set: HashSet<String> = stats
        .list_liked_keys()
        .unwrap_or_default()
        .into_iter()
        .map(|s| s.trim().to_lowercase())
        .collect();
    let disliked_set: HashSet<String> = stats
        .list_disliked_keys()
        .unwrap_or_default()
        .into_iter()
        .map(|s| s.trim().to_lowercase())
        .collect();
    let exclusions = stats.list_mix_exclusions().unwrap_or_default();
    let mut excluded_tracks = HashSet::new();
    let mut excluded_artists = HashSet::new();
    for ex in exclusions {
        if ex.scope == "artist" {
            excluded_artists.insert(ex.key.trim().to_lowercase());
            excluded_artists.insert(normalize_artist_key(&ex.key));
        } else {
            excluded_tracks.insert(ex.key.trim().to_lowercase());
        }
    }

    let now_unix = events
        .iter()
        .map(|e| e.played_at_unix)
        .max()
        .unwrap_or_else(now_unix_secs);

    #[derive(Default)]
    struct SeedAgg {
        title: String,
        artist: String,
        artist_key: String,
        completed_count: u32,
        recent_7d_score: f32,
        long_term_score: f32,
        last_played_unix: u64,
        liked: bool,
    }

    let mut by_key: HashMap<String, SeedAgg> = HashMap::new();
    for ev in &events {
        let key = if ev.canonical_key.trim().is_empty() {
            canonical_track_key(&ev.title, &ev.artist)
        } else {
            ev.canonical_key.trim().to_string()
        };
        if key.is_empty() || ev.title.trim().is_empty() || ev.artist.trim().is_empty() {
            continue;
        }
        let artist_key = normalize_artist_key(&ev.artist);
        if disliked_set.contains(&key.to_lowercase())
            || disliked_set.contains(&ev.track_id.to_lowercase())
            || excluded_tracks.contains(&key.to_lowercase())
            || excluded_tracks.contains(&ev.track_id.to_lowercase())
            || (!artist_key.is_empty() && excluded_artists.contains(&artist_key))
        {
            continue;
        }
        let age_days = now_unix.saturating_sub(ev.played_at_unix) as f64 / 86_400.0;
        let decay_short = (-std::f64::consts::LN_2 * age_days / 7.0).exp() as f32;
        let decay_long = (-std::f64::consts::LN_2 * age_days / 45.0).exp() as f32;
        let w = match ev.outcome {
            PlayOutcome::Completed => 1.0,
            PlayOutcome::Partial => 0.35,
            PlayOutcome::EarlySkip => -0.85,
            PlayOutcome::Browsed => 0.0,
        } + if ev.manual_select { 0.35 } else { 0.0 };

        let agg = by_key.entry(key.clone()).or_default();
        if agg.title.is_empty() {
            agg.title = ev.title.trim().to_string();
        }
        if agg.artist.is_empty() {
            agg.artist = ev.artist.trim().to_string();
        }
        if agg.artist_key.is_empty() {
            agg.artist_key = artist_key;
        }
        agg.liked = agg.liked
            || liked_set.contains(&key.to_lowercase())
            || liked_set.contains(&ev.track_id.to_lowercase());
        if ev.outcome == PlayOutcome::Completed {
            agg.completed_count = agg.completed_count.saturating_add(1);
        }
        if matches!(ev.outcome, PlayOutcome::Completed | PlayOutcome::Partial) {
            agg.last_played_unix = agg.last_played_unix.max(ev.played_at_unix);
        }
        agg.recent_7d_score += w * decay_short;
        agg.long_term_score += w * decay_long;
    }

    let mut on_repeat = Vec::new();
    let mut forgotten = Vec::new();
    let mut liked_or_top = Vec::new();

    for (key, agg) in by_key {
        let days_since = if agg.last_played_unix > 0 {
            now_unix.saturating_sub(agg.last_played_unix) as f64 / 86_400.0
        } else {
            0.0
        };
        if agg.recent_7d_score > 0.2 {
            on_repeat.push(DiscoverySeed {
                canonical_key: key.clone(),
                title: agg.title.clone(),
                artist: agg.artist.clone(),
                artist_key: agg.artist_key.clone(),
                reason: "on_repeat".to_string(),
                weight: agg.recent_7d_score,
                cluster_id: None,
            });
        }
        if agg.completed_count >= 1 && days_since >= 14.0 {
            forgotten.push(DiscoverySeed {
                canonical_key: key.clone(),
                title: agg.title.clone(),
                artist: agg.artist.clone(),
                artist_key: agg.artist_key.clone(),
                reason: "forgotten_favorite".to_string(),
                weight: agg.completed_count as f32 + (days_since as f32 / 60.0),
                cluster_id: None,
            });
        }
        if agg.liked || agg.long_term_score > 0.5 {
            liked_or_top.push(DiscoverySeed {
                canonical_key: key,
                title: agg.title,
                artist: agg.artist,
                artist_key: agg.artist_key,
                reason: if agg.liked {
                    "liked".to_string()
                } else {
                    "top_affinity".to_string()
                },
                weight: agg.long_term_score + if agg.liked { 2.0 } else { 0.0 },
                cluster_id: None,
            });
        }
    }

    let cmp_desc = |a: &DiscoverySeed, b: &DiscoverySeed| {
        b.weight
            .total_cmp(&a.weight)
            .then_with(|| a.canonical_key.cmp(&b.canonical_key))
    };
    on_repeat.sort_by(cmp_desc);
    forgotten.sort_by(cmp_desc);
    liked_or_top.sort_by(cmp_desc);

    let mut chosen = Vec::with_capacity(cap);
    let mut seen_keys: HashSet<String> = HashSet::new();
    let mut artist_counts: HashMap<String, usize> = HashMap::new();
    let buckets = [on_repeat, forgotten, liked_or_top];
    let mut cursors = [0usize; 3];

    loop {
        if chosen.len() >= cap {
            break;
        }
        let mut progressed = false;
        for b in 0..3 {
            if chosen.len() >= cap {
                break;
            }
            while cursors[b] < buckets[b].len() {
                let candidate = &buckets[b][cursors[b]];
                cursors[b] += 1;
                if seen_keys.contains(&candidate.canonical_key) {
                    continue;
                }
                let a_count = if candidate.artist_key.is_empty() {
                    0
                } else {
                    artist_counts
                        .get(&candidate.artist_key)
                        .copied()
                        .unwrap_or(0)
                };
                if !candidate.artist_key.is_empty() && a_count >= 2 {
                    continue;
                }
                seen_keys.insert(candidate.canonical_key.clone());
                if !candidate.artist_key.is_empty() {
                    *artist_counts
                        .entry(candidate.artist_key.clone())
                        .or_insert(0) += 1;
                }
                chosen.push(candidate.clone());
                progressed = true;
                break;
            }
        }
        if !progressed {
            break;
        }
    }

    Ok(chosen)
}

/// Rate-limited MusicBrainz WS/2 client (`1 req/sec`) backed by a 180-day SQLite cache.
#[derive(Clone)]
pub struct MusicBrainzClient {
    client: reqwest::Client,
    cache: CacheDb,
    last_request: Arc<Mutex<Option<Instant>>>,
    base_url: String,
}

impl MusicBrainzClient {
    pub fn new(client: reqwest::Client, cache: CacheDb) -> Self {
        Self {
            client,
            cache,
            last_request: Arc::new(Mutex::new(None)),
            base_url: MB_BASE_URL.to_string(),
        }
    }

    async fn pace(&self) {
        let mut guard = self.last_request.lock().await;
        if let Some(prev) = *guard {
            let elapsed = prev.elapsed();
            if elapsed < MB_MIN_INTERVAL {
                tokio::time::sleep(MB_MIN_INTERVAL - elapsed).await;
            }
        }
        *guard = Some(Instant::now());
    }

    async fn get_cached_or_fetch(
        &self,
        cache_key: &str,
        url: &str,
        now_unix: i64,
        offline_only: bool,
    ) -> Result<(String, bool), CoreError> {
        if let Some(cached) = self.cache.get_external_graph_cache(cache_key, now_unix)? {
            return Ok((cached, true));
        }
        if offline_only {
            return Err(CoreError::offline(
                "offline_only enabled and MusicBrainz cache entry missing",
            ));
        }
        self.pace().await;
        let resp = self
            .client
            .get(url)
            .header(USER_AGENT, SONATA_REPO_USER_AGENT)
            .header(ACCEPT, "application/json")
            .send()
            .await
            .map_err(|err| CoreError::from_reqwest("musicbrainz", &err))?;
        let status = resp.status();
        if status.as_u16() == 429 || status.as_u16() == 503 {
            return Err(CoreError::rate_limited(
                Some(Duration::from_secs(2)),
                format!("MusicBrainz HTTP {status}"),
            ));
        }
        if !status.is_success() {
            return Err(CoreError::invalid_response(
                "musicbrainz",
                format!("MusicBrainz HTTP {status}"),
            ));
        }
        let body = resp
            .text()
            .await
            .map_err(|err| CoreError::from_reqwest("musicbrainz", &err))?;
        let _ = self.cache.put_external_graph_cache(
            cache_key,
            "musicbrainz",
            &body,
            now_unix,
            MB_CACHE_TTL_SECS,
        );
        Ok((body, false))
    }

    /// Resolves an artist name to a MusicBrainz artist MBID. Returns `(mbid, cache_hit)`.
    pub async fn lookup_artist_mbid(
        &self,
        artist: &str,
        now_unix: i64,
        offline_only: bool,
    ) -> Result<(Option<String>, bool), CoreError> {
        let norm = normalize_artist_key(artist);
        if norm.is_empty() {
            return Ok((None, false));
        }
        let cache_key = format!("mb:artist:{norm}");
        let query = format!("artist:\"{}\"", artist.trim());
        let encoded = urlencoding::encode(&query);
        let url = format!("{}/artist/?query={encoded}&limit=3&fmt=json", self.base_url);
        let (body, cache_hit) = self
            .get_cached_or_fetch(&cache_key, &url, now_unix, offline_only)
            .await?;
        Ok((parse_mb_artist_search_json(&body), cache_hit))
    }

    /// Resolves `(title, artist)` to `(recording_mbid, optional artist_mbid)`.
    pub async fn lookup_recording_mbid(
        &self,
        title: &str,
        artist: &str,
        now_unix: i64,
        offline_only: bool,
    ) -> Result<(Option<(String, Option<String>)>, bool), CoreError> {
        let key = canonical_track_key(title, artist);
        if key.is_empty() {
            return Ok((None, false));
        }
        let cache_key = format!("mb:recording:{key}");
        let query = format!(
            "recording:\"{}\" AND artist:\"{}\"",
            title.trim(),
            artist.trim()
        );
        let url = format!(
            "{}/recording/?query={}&limit=3&fmt=json",
            self.base_url,
            urlencoding::encode(&query)
        );
        let (body, cache_hit) = self
            .get_cached_or_fetch(&cache_key, &url, now_unix, offline_only)
            .await?;
        Ok((parse_mb_recording_search_json(&body), cache_hit))
    }

    /// Fetches representative recordings `(recording_mbid, title)` for an artist MBID.
    pub async fn fetch_artist_top_recordings(
        &self,
        artist_mbid: &str,
        limit: usize,
        now_unix: i64,
        offline_only: bool,
    ) -> Result<(Vec<(String, String)>, bool), CoreError> {
        let mbid = artist_mbid.trim();
        if mbid.is_empty() {
            return Ok((Vec::new(), false));
        }
        let capped = limit.clamp(1, 25);
        let cache_key = format!("mb:artist_recs:{mbid}:{capped}");
        let url = format!(
            "{}/recording?artist={}&limit={capped}&fmt=json",
            self.base_url,
            urlencoding::encode(mbid)
        );
        let (body, cache_hit) = self
            .get_cached_or_fetch(&cache_key, &url, now_unix, offline_only)
            .await?;
        Ok((parse_mb_artist_recordings_json(&body, capped), cache_hit))
    }
}

/// Keyless CC0 ListenBrainz Labs similarity client backed by a 30-day SQLite cache.
#[derive(Clone)]
pub struct ListenBrainzLabsClient {
    client: reqwest::Client,
    cache: CacheDb,
    base_url: String,
}

impl ListenBrainzLabsClient {
    pub fn new(client: reqwest::Client, cache: CacheDb) -> Self {
        Self {
            client,
            cache,
            base_url: LB_LABS_BASE_URL.to_string(),
        }
    }

    async fn get_cached_or_fetch(
        &self,
        cache_key: &str,
        url: &str,
        now_unix: i64,
        offline_only: bool,
    ) -> Result<(String, bool), CoreError> {
        if let Some(cached) = self.cache.get_external_graph_cache(cache_key, now_unix)? {
            return Ok((cached, true));
        }
        if offline_only {
            return Err(CoreError::offline(
                "offline_only enabled and ListenBrainz cache entry missing",
            ));
        }
        let resp = self
            .client
            .get(url)
            .header(USER_AGENT, SONATA_REPO_USER_AGENT)
            .header(ACCEPT, "application/json")
            .send()
            .await
            .map_err(|err| CoreError::from_reqwest("listenbrainz", &err))?;
        let status = resp.status();
        if status.as_u16() == 429 {
            return Err(CoreError::rate_limited(
                Some(Duration::from_secs(5)),
                format!("ListenBrainz Labs HTTP {status}"),
            ));
        }
        if !status.is_success() {
            return Err(CoreError::invalid_response(
                "listenbrainz",
                format!("ListenBrainz Labs HTTP {status}"),
            ));
        }
        let body = resp
            .text()
            .await
            .map_err(|err| CoreError::from_reqwest("listenbrainz", &err))?;
        let _ = self.cache.put_external_graph_cache(
            cache_key,
            "listenbrainz_labs",
            &body,
            now_unix,
            LB_CACHE_TTL_SECS,
        );
        Ok((body, false))
    }

    /// Calls `similar-artists/json` for a MusicBrainz artist MBID. Returns `(entries, cache_hit)`.
    pub async fn similar_artists(
        &self,
        artist_mbid: &str,
        limit: usize,
        now_unix: i64,
        offline_only: bool,
    ) -> Result<(Vec<SimilarArtistEntry>, bool), CoreError> {
        let mbid = artist_mbid.trim();
        if mbid.is_empty() {
            return Ok((Vec::new(), false));
        }
        let cache_key = format!("lb:sim_artists:{mbid}");
        let url = format!(
            "{}/similar-artists/json?artist_mbids={}&algorithm={LB_SIMILAR_ALGORITHM}",
            self.base_url,
            urlencoding::encode(mbid)
        );
        let (body, cache_hit) = self
            .get_cached_or_fetch(&cache_key, &url, now_unix, offline_only)
            .await?;
        let mut parsed = parse_similar_artists_json(&body);
        parsed.truncate(limit.clamp(1, 50));
        Ok((parsed, cache_hit))
    }

    /// Calls `similar-recordings/json` for a MusicBrainz recording MBID. Returns `(entries, cache_hit)`.
    pub async fn similar_recordings(
        &self,
        recording_mbid: &str,
        limit: usize,
        now_unix: i64,
        offline_only: bool,
    ) -> Result<(Vec<SimilarRecordingEntry>, bool), CoreError> {
        let mbid = recording_mbid.trim();
        if mbid.is_empty() {
            return Ok((Vec::new(), false));
        }
        let cache_key = format!("lb:sim_recordings:{mbid}");
        let url = format!(
            "{}/similar-recordings/json?recording_mbids={}&algorithm={LB_SIMILAR_ALGORITHM}",
            self.base_url,
            urlencoding::encode(mbid)
        );
        let (body, cache_hit) = self
            .get_cached_or_fetch(&cache_key, &url, now_unix, offline_only)
            .await?;
        let mut parsed = parse_similar_recordings_json(&body);
        parsed.truncate(limit.clamp(1, 50));
        Ok((parsed, cache_hit))
    }
}

/// Optional ListenBrainz User Collaborative Filtering fetch. Only runs when both `username` and
/// `token` are non-empty.
pub async fn fetch_listenbrainz_user_cf(
    client: &reqwest::Client,
    cache: &CacheDb,
    username: &str,
    token: &str,
    limit: usize,
    now_unix: i64,
    offline_only: bool,
) -> Result<(Vec<DiscoveryCandidateRecord>, bool), CoreError> {
    let user = username.trim();
    let tok = token.trim();
    if user.is_empty() || tok.is_empty() {
        return Ok((Vec::new(), false));
    }
    let capped = limit.clamp(1, 100);
    let cache_key = format!("lb:user_cf:{}", user.to_ascii_lowercase());
    let body = if let Some(cached) = cache.get_external_graph_cache(&cache_key, now_unix)? {
        return Ok((parse_lb_user_cf_json(&cached, capped), true));
    } else if offline_only {
        return Err(CoreError::offline(
            "offline_only enabled and ListenBrainz user CF cache missing",
        ));
    } else {
        let url = format!(
            "{LB_API_BASE_URL}/cf/recommendation/user/{}/recording?count={capped}",
            urlencoding::encode(user)
        );
        let resp = client
            .get(&url)
            .header(USER_AGENT, SONATA_REPO_USER_AGENT)
            .header(AUTHORIZATION, format!("Token {tok}"))
            .header(ACCEPT, "application/json")
            .send()
            .await
            .map_err(|err| CoreError::from_reqwest("listenbrainz", &err))?;
        let status = resp.status();
        if status.as_u16() == 401 || status.as_u16() == 403 {
            return Err(CoreError::auth_required(format!(
                "ListenBrainz CF HTTP {status}"
            )));
        }
        if !status.is_success() {
            return Err(CoreError::invalid_response(
                "listenbrainz",
                format!("ListenBrainz CF HTTP {status}"),
            ));
        }
        resp.text()
            .await
            .map_err(|err| CoreError::from_reqwest("listenbrainz", &err))?
    };
    let _ = cache.put_external_graph_cache(
        &cache_key,
        "listenbrainz_user_cf",
        &body,
        now_unix,
        LB_CACHE_TTL_SECS,
    );
    Ok((parse_lb_user_cf_json(&body, capped), false))
}

/// Optional Last.fm `track.getsimilar` fetch. Only runs when the user provides a non-empty API key.
#[allow(clippy::too_many_arguments)]
pub async fn fetch_lastfm_similar(
    client: &reqwest::Client,
    cache: &CacheDb,
    api_key: &str,
    title: &str,
    artist: &str,
    limit: usize,
    now_unix: i64,
    offline_only: bool,
) -> Result<(Vec<DiscoveryCandidateRecord>, bool), CoreError> {
    let key = api_key.trim();
    let seed_key = canonical_track_key(title, artist);
    if key.is_empty() || seed_key.is_empty() {
        return Ok((Vec::new(), false));
    }
    let capped = limit.clamp(1, 50);
    let cache_key = format!("lastfm:similar:{seed_key}");
    if let Some(cached) = cache.get_external_graph_cache(&cache_key, now_unix)? {
        return Ok((parse_lastfm_similar_json(&cached, &seed_key, capped), true));
    }
    if offline_only {
        return Err(CoreError::offline(
            "offline_only enabled and Last.fm similar cache missing",
        ));
    }
    let url = format!(
        "{LASTFM_API_BASE_URL}/?method=track.getsimilar&artist={}&track={}&api_key={}&limit={capped}&format=json",
        urlencoding::encode(artist.trim()),
        urlencoding::encode(title.trim()),
        urlencoding::encode(key),
    );
    let resp = client
        .get(&url)
        .header(USER_AGENT, SONATA_REPO_USER_AGENT)
        .send()
        .await
        .map_err(|err| CoreError::from_reqwest("lastfm", &err))?;
    let status = resp.status();
    if !status.is_success() {
        return Err(CoreError::invalid_response(
            "lastfm",
            format!("Last.fm HTTP {status}"),
        ));
    }
    let body = resp
        .text()
        .await
        .map_err(|err| CoreError::from_reqwest("lastfm", &err))?;
    let _ =
        cache.put_external_graph_cache(&cache_key, "lastfm", &body, now_unix, LB_CACHE_TTL_SECS);
    Ok((parse_lastfm_similar_json(&body, &seed_key, capped), false))
}

/// Synchronizes serverless discovery candidates into `stats.db`.
///
/// Filters out `mix_exclusions`, disliked tracks, dismissed tracks, and already-listened tracks
/// (`completed_count >= 2`). Degrades gracefully offline by recording warnings in the report.
pub async fn sync_discovery_candidates(
    client: &reqwest::Client,
    stats: &StatsDb,
    cache: &CacheDb,
    cfg: &DiscoverySyncConfig,
    now_unix: i64,
) -> Result<DiscoverySyncReport, CoreError> {
    let mut report = DiscoverySyncReport::default();
    let _ = stats.prune_expired_discovery_candidates(now_unix);
    let _ = cache.prune_external_graph_cache(now_unix);

    let seeds = select_discovery_seeds(stats, cfg.max_seeds)?;
    report.seeds_selected = seeds.len();
    if seeds.is_empty() && cfg.listenbrainz_username.is_none() {
        return Ok(report);
    }

    let filter_ctx = EarlyFilterContext::from_stats(stats)?;
    let mb = MusicBrainzClient::new(client.clone(), cache.clone());
    let lb = ListenBrainzLabsClient::new(client.clone(), cache.clone());
    let per_seed_limit = cfg.max_candidates_per_seed.clamp(1, 50);

    let mut collected: Vec<DiscoveryCandidateRecord> = Vec::new();

    for seed in &seeds {
        let mut seed_artist_mbid: Option<String> = None;

        match mb
            .lookup_recording_mbid(&seed.title, &seed.artist, now_unix, cfg.offline_only)
            .await
        {
            Ok((Some((rec_mbid, art_mbid)), hit)) => {
                if hit {
                    report.cache_hits += 1;
                }
                seed_artist_mbid = art_mbid;
                match lb
                    .similar_recordings(&rec_mbid, per_seed_limit, now_unix, cfg.offline_only)
                    .await
                {
                    Ok((entries, lb_hit)) => {
                        if lb_hit {
                            report.cache_hits += 1;
                        }
                        for entry in entries {
                            let ckey =
                                canonical_track_key(&entry.recording_name, &entry.artist_name);
                            if ckey.is_empty() {
                                continue;
                            }
                            collected.push(DiscoveryCandidateRecord {
                                candidate_key: ckey,
                                title: entry.recording_name,
                                artist_key: normalize_artist_key(&entry.artist_name),
                                artist: entry.artist_name,
                                recording_mbid: Some(entry.recording_mbid),
                                artist_mbid: entry.artist_mbid,
                                source: DiscoverySource::ListenBrainzSimilarRecordings,
                                seed_key: Some(seed.canonical_key.clone()),
                                seed_cluster_id: seed.cluster_id,
                                collab_score: entry.score.clamp(0.0, 1.0),
                                global_popularity: 0.0,
                                tags: Vec::new(),
                            });
                        }
                    }
                    Err(err) => {
                        report.warnings.push(format!(
                            "similar-recordings failed for '{}': {err}",
                            seed.title
                        ));
                    }
                }
            }
            Ok((None, hit)) => {
                if hit {
                    report.cache_hits += 1;
                }
            }
            Err(err) => {
                report.warnings.push(format!(
                    "musicbrainz recording lookup failed for '{}': {err}",
                    seed.title
                ));
            }
        }

        if seed_artist_mbid.is_none() {
            match mb
                .lookup_artist_mbid(&seed.artist, now_unix, cfg.offline_only)
                .await
            {
                Ok((mbid, hit)) => {
                    if hit {
                        report.cache_hits += 1;
                    }
                    seed_artist_mbid = mbid;
                }
                Err(err) => {
                    report.warnings.push(format!(
                        "musicbrainz artist lookup failed for '{}': {err}",
                        seed.artist
                    ));
                }
            }
        }

        if let Some(artist_mbid) = seed_artist_mbid {
            match lb
                .similar_artists(&artist_mbid, 5, now_unix, cfg.offline_only)
                .await
            {
                Ok((similar_artists, hit)) => {
                    if hit {
                        report.cache_hits += 1;
                    }
                    for sim_art in similar_artists.into_iter().take(3) {
                        match mb
                            .fetch_artist_top_recordings(
                                &sim_art.artist_mbid,
                                3,
                                now_unix,
                                cfg.offline_only,
                            )
                            .await
                        {
                            Ok((recs, rec_hit)) => {
                                if rec_hit {
                                    report.cache_hits += 1;
                                }
                                for (rec_mbid, rec_title) in recs {
                                    let ckey = canonical_track_key(&rec_title, &sim_art.name);
                                    if ckey.is_empty() {
                                        continue;
                                    }
                                    collected.push(DiscoveryCandidateRecord {
                                        candidate_key: ckey,
                                        title: rec_title,
                                        artist_key: normalize_artist_key(&sim_art.name),
                                        artist: sim_art.name.clone(),
                                        recording_mbid: Some(rec_mbid),
                                        artist_mbid: Some(sim_art.artist_mbid.clone()),
                                        source: DiscoverySource::ListenBrainzSimilarArtists,
                                        seed_key: Some(seed.canonical_key.clone()),
                                        seed_cluster_id: seed.cluster_id,
                                        collab_score: sim_art.score.clamp(0.0, 1.0),
                                        global_popularity: 0.0,
                                        tags: Vec::new(),
                                    });
                                }
                            }
                            Err(err) => {
                                report.warnings.push(format!(
                                    "musicbrainz artist recordings failed for '{}': {err}",
                                    sim_art.name
                                ));
                            }
                        }
                    }
                }
                Err(err) => {
                    report.warnings.push(format!(
                        "similar-artists failed for '{}': {err}",
                        seed.artist
                    ));
                }
            }
        }

        if let Some(api_key) = cfg
            .lastfm_api_key
            .as_deref()
            .filter(|s| !s.trim().is_empty())
        {
            match fetch_lastfm_similar(
                client,
                cache,
                api_key,
                &seed.title,
                &seed.artist,
                per_seed_limit,
                now_unix,
                cfg.offline_only,
            )
            .await
            {
                Ok((entries, hit)) => {
                    if hit {
                        report.cache_hits += 1;
                    }
                    collected.extend(entries);
                }
                Err(err) => {
                    report
                        .warnings
                        .push(format!("lastfm similar failed for '{}': {err}", seed.title));
                }
            }
        }
    }

    if let (Some(user), Some(token)) = (
        cfg.listenbrainz_username
            .as_deref()
            .filter(|s| !s.trim().is_empty()),
        cfg.listenbrainz_token
            .as_deref()
            .filter(|s| !s.trim().is_empty()),
    ) {
        match fetch_listenbrainz_user_cf(
            client,
            cache,
            user,
            token,
            per_seed_limit,
            now_unix,
            cfg.offline_only,
        )
        .await
        {
            Ok((entries, hit)) => {
                if hit {
                    report.cache_hits += 1;
                }
                collected.extend(entries);
            }
            Err(err) => {
                report
                    .warnings
                    .push(format!("listenbrainz user CF failed: {err}"));
            }
        }
    }

    report.candidates_fetched = collected.len();

    let filtered = filter_and_dedup_candidates(collected, &filter_ctx);
    report.candidates_filtered = report.candidates_fetched.saturating_sub(filtered.len());

    let to_store: Vec<StoredDiscoveryCandidate> = filtered
        .into_iter()
        .map(|c| StoredDiscoveryCandidate {
            candidate_key: c.candidate_key,
            title: c.title,
            artist: c.artist,
            artist_key: c.artist_key,
            recording_mbid: c.recording_mbid,
            artist_mbid: c.artist_mbid,
            source: c.source.as_str().to_string(),
            seed_key: c.seed_key,
            seed_cluster_id: c.seed_cluster_id,
            collab_score: c.collab_score,
            global_popularity: c.global_popularity,
            tags: c.tags,
            resolved_track_id: None,
            resolve_state: "pending".to_string(),
            fetched_at_unix: now_unix,
            expires_at_unix: now_unix.saturating_add(CANDIDATE_TTL_SECS),
        })
        .collect();

    if !to_store.is_empty() {
        report.candidates_stored = stats.upsert_discovery_candidates(&to_store)?;
    }

    Ok(report)
}

#[derive(Debug, Default)]
struct EarlyFilterContext {
    excluded_tracks: HashSet<String>,
    excluded_artists: HashSet<String>,
    disliked_keys: HashSet<String>,
    dismissed_keys: HashSet<String>,
    completed_twice_keys: HashSet<String>,
}

impl EarlyFilterContext {
    fn from_stats(stats: &StatsDb) -> Result<Self, CoreError> {
        let mut ctx = Self::default();
        for ex in stats.list_mix_exclusions()? {
            if ex.scope == "artist" {
                ctx.excluded_artists.insert(ex.key.trim().to_lowercase());
                ctx.excluded_artists.insert(normalize_artist_key(&ex.key));
            } else {
                ctx.excluded_tracks.insert(ex.key.trim().to_lowercase());
            }
        }
        for key in stats.list_disliked_keys()? {
            ctx.disliked_keys.insert(key.trim().to_lowercase());
        }
        for exp in stats.list_recent_mix_exposures(0)? {
            if exp.outcome == "dismissed" {
                ctx.dismissed_keys.insert(exp.canonical_key.to_lowercase());
            }
        }
        let mut completed_counts: HashMap<String, u32> = HashMap::new();
        for ev in stats.query_play_events_for_mixes(5_000)? {
            if ev.outcome == PlayOutcome::Completed {
                let ck = if ev.canonical_key.is_empty() {
                    canonical_track_key(&ev.title, &ev.artist)
                } else {
                    ev.canonical_key
                };
                if !ck.is_empty() {
                    *completed_counts.entry(ck.to_lowercase()).or_insert(0) += 1;
                }
            }
        }
        for (ck, count) in completed_counts {
            if count >= 2 {
                ctx.completed_twice_keys.insert(ck);
            }
        }
        Ok(ctx)
    }

    fn should_skip(&self, candidate: &DiscoveryCandidateRecord) -> bool {
        if candidate.title.trim().is_empty() || candidate.artist.trim().is_empty() {
            return true;
        }
        let ckey = candidate.candidate_key.trim().to_lowercase();
        if ckey.is_empty() {
            return true;
        }
        let akey = candidate.artist_key.trim().to_lowercase();
        self.excluded_tracks.contains(&ckey)
            || self.disliked_keys.contains(&ckey)
            || self.dismissed_keys.contains(&ckey)
            || self.completed_twice_keys.contains(&ckey)
            || (!akey.is_empty() && self.excluded_artists.contains(&akey))
    }
}

fn filter_and_dedup_candidates(
    raw: Vec<DiscoveryCandidateRecord>,
    filter: &EarlyFilterContext,
) -> Vec<DiscoveryCandidateRecord> {
    let mut best_by_key: HashMap<String, DiscoveryCandidateRecord> = HashMap::new();
    for item in raw {
        if filter.should_skip(&item) {
            continue;
        }
        let key = item.candidate_key.clone();
        match best_by_key.get(&key) {
            Some(existing) if existing.collab_score >= item.collab_score => {}
            _ => {
                best_by_key.insert(key, item);
            }
        }
    }
    let mut out: Vec<DiscoveryCandidateRecord> = best_by_key.into_values().collect();
    out.sort_by(|a, b| {
        b.collab_score
            .total_cmp(&a.collab_score)
            .then_with(|| a.candidate_key.cmp(&b.candidate_key))
    });
    out
}

/// Parses MusicBrainz `/ws/2/artist/` search JSON into the top artist MBID.
pub fn parse_mb_artist_search_json(raw: &str) -> Option<String> {
    let val: Value = serde_json::from_str(raw).ok()?;
    val.get("artists")?
        .as_array()?
        .first()?
        .get("id")?
        .as_str()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string)
}

/// Parses MusicBrainz `/ws/2/recording/` search JSON into `(recording_mbid, optional artist_mbid)`.
pub fn parse_mb_recording_search_json(raw: &str) -> Option<(String, Option<String>)> {
    let val: Value = serde_json::from_str(raw).ok()?;
    let first = val.get("recordings")?.as_array()?.first()?;
    let rec_id = first
        .get("id")?
        .as_str()
        .map(str::trim)
        .filter(|s| !s.is_empty())?
        .to_string();
    let artist_id = first
        .get("artist-credit")
        .and_then(Value::as_array)
        .and_then(|arr| arr.first())
        .and_then(|ac| ac.get("artist"))
        .and_then(|a| a.get("id"))
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string);
    Some((rec_id, artist_id))
}

/// Parses MusicBrainz `/ws/2/recording?artist=...` JSON into `(recording_mbid, title)` tuples.
pub fn parse_mb_artist_recordings_json(raw: &str, limit: usize) -> Vec<(String, String)> {
    let Ok(val) = serde_json::from_str::<Value>(raw) else {
        return Vec::new();
    };
    let Some(arr) = val.get("recordings").and_then(Value::as_array) else {
        return Vec::new();
    };
    let mut out = Vec::new();
    let mut seen_titles = HashSet::new();
    for item in arr {
        let Some(id) = item
            .get("id")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty())
        else {
            continue;
        };
        let Some(title) = item
            .get("title")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty())
        else {
            continue;
        };
        let norm_title = title.to_ascii_lowercase();
        if !seen_titles.insert(norm_title) {
            continue;
        }
        out.push((id.to_string(), title.to_string()));
        if out.len() >= limit {
            break;
        }
    }
    out
}

/// Parses ListenBrainz Labs `similar-artists/json` responses.
pub fn parse_similar_artists_json(raw: &str) -> Vec<SimilarArtistEntry> {
    let Ok(val) = serde_json::from_str::<Value>(raw) else {
        return Vec::new();
    };
    let items = if let Some(arr) = val.as_array() {
        arr
    } else if let Some(arr) = val.get("data").and_then(Value::as_array) {
        arr
    } else {
        return Vec::new();
    };

    let mut out = Vec::new();
    let mut max_score = 0.0f32;
    for item in items {
        let mbid = item
            .get("artist_mbid")
            .or_else(|| item.get("mbid"))
            .and_then(Value::as_str)
            .map(str::trim)
            .unwrap_or("");
        let name = item
            .get("name")
            .or_else(|| item.get("artist_name"))
            .and_then(Value::as_str)
            .map(str::trim)
            .unwrap_or("");
        if mbid.is_empty() || name.is_empty() {
            continue;
        }
        let score = item
            .get("score")
            .and_then(Value::as_f64)
            .unwrap_or(1.0)
            .max(0.0) as f32;
        max_score = max_score.max(score);
        out.push(SimilarArtistEntry {
            artist_mbid: mbid.to_string(),
            name: name.to_string(),
            score,
        });
    }
    if max_score > 1.0 {
        for entry in &mut out {
            entry.score = (entry.score / max_score).clamp(0.0, 1.0);
        }
    }
    out.sort_by(|a, b| b.score.total_cmp(&a.score));
    out
}

/// Parses ListenBrainz Labs `similar-recordings/json` responses.
pub fn parse_similar_recordings_json(raw: &str) -> Vec<SimilarRecordingEntry> {
    let Ok(val) = serde_json::from_str::<Value>(raw) else {
        return Vec::new();
    };
    let items = if let Some(arr) = val.as_array() {
        arr
    } else if let Some(arr) = val.get("data").and_then(Value::as_array) {
        arr
    } else {
        return Vec::new();
    };

    let mut out = Vec::new();
    let mut max_score = 0.0f32;
    for item in items {
        let rec_mbid = item
            .get("recording_mbid")
            .or_else(|| item.get("mbid"))
            .and_then(Value::as_str)
            .map(str::trim)
            .unwrap_or("");
        let rec_name = item
            .get("recording_name")
            .or_else(|| item.get("title"))
            .or_else(|| item.get("name"))
            .and_then(Value::as_str)
            .map(str::trim)
            .unwrap_or("");
        let artist_name = item
            .get("artist_name")
            .or_else(|| item.get("artist_credit_name"))
            .or_else(|| item.get("artist"))
            .and_then(Value::as_str)
            .map(str::trim)
            .unwrap_or("");
        if rec_mbid.is_empty() || rec_name.is_empty() || artist_name.is_empty() {
            continue;
        }
        let artist_mbid = item
            .get("artist_mbids")
            .and_then(Value::as_array)
            .and_then(|arr| arr.first())
            .and_then(Value::as_str)
            .or_else(|| item.get("artist_mbid").and_then(Value::as_str))
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_string);
        let score = item
            .get("score")
            .and_then(Value::as_f64)
            .unwrap_or(1.0)
            .max(0.0) as f32;
        max_score = max_score.max(score);
        out.push(SimilarRecordingEntry {
            recording_mbid: rec_mbid.to_string(),
            recording_name: rec_name.to_string(),
            artist_name: artist_name.to_string(),
            artist_mbid,
            score,
        });
    }
    if max_score > 1.0 {
        for entry in &mut out {
            entry.score = (entry.score / max_score).clamp(0.0, 1.0);
        }
    }
    out.sort_by(|a, b| b.score.total_cmp(&a.score));
    out
}

/// Parses ListenBrainz User CF recommendation responses (`payload.mbids`).
pub fn parse_lb_user_cf_json(raw: &str, limit: usize) -> Vec<DiscoveryCandidateRecord> {
    let Ok(val) = serde_json::from_str::<Value>(raw) else {
        return Vec::new();
    };
    let Some(mbids) = val
        .get("payload")
        .and_then(|p| p.get("mbids"))
        .and_then(Value::as_array)
    else {
        return Vec::new();
    };
    let mut out = Vec::new();
    let mut max_score = 0.0f32;
    for item in mbids {
        let rec_mbid = item
            .get("recording_mbid")
            .and_then(Value::as_str)
            .map(str::trim)
            .unwrap_or("");
        let title = item
            .get("recording_name")
            .or_else(|| item.get("title"))
            .and_then(Value::as_str)
            .map(str::trim)
            .unwrap_or("");
        let artist = item
            .get("artist_name")
            .or_else(|| item.get("artist"))
            .and_then(Value::as_str)
            .map(str::trim)
            .unwrap_or("");
        if rec_mbid.is_empty() || title.is_empty() || artist.is_empty() {
            continue;
        }
        let score = item
            .get("score")
            .and_then(Value::as_f64)
            .unwrap_or(1.0)
            .max(0.0) as f32;
        max_score = max_score.max(score);
        let ckey = canonical_track_key(title, artist);
        if ckey.is_empty() {
            continue;
        }
        out.push(DiscoveryCandidateRecord {
            candidate_key: ckey,
            title: title.to_string(),
            artist_key: normalize_artist_key(artist),
            artist: artist.to_string(),
            recording_mbid: Some(rec_mbid.to_string()),
            artist_mbid: None,
            source: DiscoverySource::ListenBrainzUserCf,
            seed_key: None,
            seed_cluster_id: None,
            collab_score: score,
            global_popularity: 0.0,
            tags: Vec::new(),
        });
    }
    if max_score > 1.0 {
        for entry in &mut out {
            entry.collab_score = (entry.collab_score / max_score).clamp(0.0, 1.0);
        }
    }
    out.sort_by(|a, b| b.collab_score.total_cmp(&a.collab_score));
    out.truncate(limit);
    out
}

/// Parses Last.fm `track.getsimilar` JSON into normalized [`DiscoveryCandidateRecord`]s.
pub fn parse_lastfm_similar_json(
    raw: &str,
    seed_key: &str,
    limit: usize,
) -> Vec<DiscoveryCandidateRecord> {
    let Ok(val) = serde_json::from_str::<Value>(raw) else {
        return Vec::new();
    };
    let Some(tracks) = val
        .get("similartracks")
        .and_then(|s| s.get("track"))
        .and_then(Value::as_array)
    else {
        return Vec::new();
    };
    let mut out = Vec::new();
    for item in tracks {
        let title = item
            .get("name")
            .and_then(Value::as_str)
            .map(str::trim)
            .unwrap_or("");
        let artist = item
            .get("artist")
            .and_then(|a| a.get("name"))
            .and_then(Value::as_str)
            .map(str::trim)
            .unwrap_or("");
        if title.is_empty() || artist.is_empty() {
            continue;
        }
        let rec_mbid = item
            .get("mbid")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_string);
        let artist_mbid = item
            .get("artist")
            .and_then(|a| a.get("mbid"))
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_string);
        let score = item
            .get("match")
            .and_then(|v| {
                v.as_f64()
                    .or_else(|| v.as_str().and_then(|s| s.parse::<f64>().ok()))
            })
            .unwrap_or(0.5)
            .clamp(0.0, 1.0) as f32;
        let ckey = canonical_track_key(title, artist);
        if ckey.is_empty() {
            continue;
        }
        out.push(DiscoveryCandidateRecord {
            candidate_key: ckey,
            title: title.to_string(),
            artist_key: normalize_artist_key(artist),
            artist: artist.to_string(),
            recording_mbid: rec_mbid,
            artist_mbid,
            source: DiscoverySource::LastFmSimilar,
            seed_key: Some(seed_key.to_string()),
            seed_cluster_id: None,
            collab_score: score,
            global_popularity: 0.0,
            tags: Vec::new(),
        });
        if out.len() >= limit {
            break;
        }
    }
    out
}

fn now_unix_secs() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::paths::CorePaths;
    use std::path::PathBuf;
    use std::sync::atomic::{AtomicU64, Ordering};

    static TEST_COUNTER: AtomicU64 = AtomicU64::new(0);

    fn temp_dir(name: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!(
            "sonata_discovery_{name}_{}_{}",
            std::process::id(),
            TEST_COUNTER.fetch_add(1, Ordering::Relaxed)
        ));
        let _ = std::fs::remove_dir_all(&dir);
        dir
    }

    #[test]
    fn parses_listenbrainz_musicbrainz_and_lastfm_payloads() {
        let mb_artist = r#"{"artists":[{"id":"a111","name":"Boards of Canada"}]}"#;
        assert_eq!(parse_mb_artist_search_json(mb_artist), Some("a111".into()));

        let mb_rec = r#"{"recordings":[{"id":"r222","title":"Roygbiv","artist-credit":[{"artist":{"id":"a111","name":"Boards of Canada"}}]}]}"#;
        assert_eq!(
            parse_mb_recording_search_json(mb_rec),
            Some(("r222".into(), Some("a111".into())))
        );

        let mb_artist_recs = r#"{"recordings":[{"id":"r1","title":"Song One"},{"id":"r2","title":"song one"},{"id":"r3","title":"Song Two"}]}"#;
        assert_eq!(
            parse_mb_artist_recordings_json(mb_artist_recs, 10),
            vec![
                ("r1".into(), "Song One".into()),
                ("r3".into(), "Song Two".into())
            ]
        );

        let lb_artists = r#"[
            {"artist_mbid":"a1","name":"Tycho","score":200},
            {"artist_mbid":"a2","name":"Aphex Twin","score":100}
        ]"#;
        let parsed_a = parse_similar_artists_json(lb_artists);
        assert_eq!(parsed_a.len(), 2);
        assert_eq!(parsed_a[0].name, "Tycho");
        assert!((parsed_a[0].score - 1.0).abs() < 1e-4);
        assert!((parsed_a[1].score - 0.5).abs() < 1e-4);

        let lb_recs = r#"[
            {"recording_mbid":"r9","recording_name":"Awake","artist_name":"Tycho","artist_mbids":["a1"],"score":80},
            {"recording_mbid":"r8","recording_name":"Dive","artist_name":"Tycho","artist_mbids":["a1"],"score":40}
        ]"#;
        let parsed_r = parse_similar_recordings_json(lb_recs);
        assert_eq!(parsed_r.len(), 2);
        assert_eq!(parsed_r[0].recording_name, "Awake");
        assert_eq!(parsed_r[0].artist_mbid.as_deref(), Some("a1"));
        assert!((parsed_r[1].score - 0.5).abs() < 1e-4);

        let lfm = r#"{"similartracks":{"track":[{"name":"Montana","match":"0.82","artist":{"name":"Tycho","mbid":"a1"}}]}}"#;
        let parsed_lfm = parse_lastfm_similar_json(lfm, "awake|tycho", 10);
        assert_eq!(parsed_lfm.len(), 1);
        assert_eq!(parsed_lfm[0].source, DiscoverySource::LastFmSimilar);
        assert!((parsed_lfm[0].collab_score - 0.82).abs() < 1e-4);
    }

    #[test]
    fn select_discovery_seeds_enforces_artist_diversity_cap_and_exclusions() {
        let root = temp_dir("seed_cap");
        let paths = CorePaths::for_app_roots(&root, &root);
        let stats = StatsDb::open_with_paths(&paths).unwrap();
        let now = 1_750_000_000u64;

        // Record 5 tracks from the same dominant artist.
        for i in 0..5 {
            stats
                .record_play_with_outcome(
                    &format!("t_dom_{i}"),
                    &format!("Dominant {i}"),
                    "Same Artist",
                    "Alb",
                    "DZR",
                    200,
                    195,
                    now - i * 600,
                    PlayOutcome::Completed,
                    Some(14),
                    true,
                )
                .unwrap();
        }
        // Record a forgotten favorite (30 days ago) and an excluded artist.
        stats
            .record_play_with_outcome(
                "t_old",
                "Forgotten Hit",
                "Old Artist",
                "Old Alb",
                "DZR",
                200,
                195,
                now - 30 * 86_400,
                PlayOutcome::Completed,
                Some(20),
                true,
            )
            .unwrap();
        stats
            .record_play_with_outcome(
                "t_ex",
                "Blocked Song",
                "Blocked Artist",
                "Alb",
                "DZR",
                200,
                195,
                now - 100,
                PlayOutcome::Completed,
                Some(12),
                true,
            )
            .unwrap();
        stats
            .add_mix_exclusion("artist", "blocked artist", "Blocked Artist")
            .unwrap();

        let seeds = select_discovery_seeds(&stats, 12).unwrap();
        let same_artist_count = seeds
            .iter()
            .filter(|s| s.artist_key == normalize_artist_key("Same Artist"))
            .count();
        assert_eq!(same_artist_count, 2);
        assert!(seeds.iter().any(|s| s.title == "Forgotten Hit"));
        assert!(!seeds.iter().any(|s| s.title == "Blocked Song"));

        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn early_filter_skips_excluded_disliked_dismissed_and_twice_completed() {
        let root = temp_dir("early_filter");
        let paths = CorePaths::for_app_roots(&root, &root);
        let stats = StatsDb::open_with_paths(&paths).unwrap();
        let now = 1_750_000_000u64;

        stats
            .add_mix_exclusion("artist", "banned", "Banned")
            .unwrap();
        stats
            .set_track_feedback("t1", "Disliked", "Artist X", false, true)
            .unwrap();
        stats
            .record_mix_exposure(
                &canonical_track_key("Dismissed", "Artist Y"),
                "discovery",
                now as i64,
                "dismissed",
            )
            .unwrap();
        for i in 0..2 {
            stats
                .record_play_with_outcome(
                    "t_heard",
                    "Heard Twice",
                    "Artist Z",
                    "Alb",
                    "DZR",
                    200,
                    195,
                    now - i * 3600,
                    PlayOutcome::Completed,
                    Some(15),
                    false,
                )
                .unwrap();
        }

        let ctx = EarlyFilterContext::from_stats(&stats).unwrap();
        let mk = |title: &str, artist: &str| DiscoveryCandidateRecord {
            candidate_key: canonical_track_key(title, artist),
            title: title.into(),
            artist: artist.into(),
            artist_key: normalize_artist_key(artist),
            recording_mbid: None,
            artist_mbid: None,
            source: DiscoverySource::ListenBrainzSimilarRecordings,
            seed_key: None,
            seed_cluster_id: None,
            collab_score: 0.8,
            global_popularity: 0.0,
            tags: Vec::new(),
        };

        let out = filter_and_dedup_candidates(
            vec![
                mk("Track", "Banned"),
                mk("Disliked", "Artist X"),
                mk("Dismissed", "Artist Y"),
                mk("Heard Twice", "Artist Z"),
                mk("Fresh Gem", "New Artist"),
            ],
            &ctx,
        );
        assert_eq!(out.len(), 1);
        assert_eq!(out[0].title, "Fresh Gem");

        let _ = std::fs::remove_dir_all(&root);
    }

    #[tokio::test]
    async fn offline_sync_uses_cached_graph_and_stores_pending_candidates() {
        let root = temp_dir("offline_cache");
        let paths = CorePaths::for_app_roots(&root, &root);
        let stats = StatsDb::open_with_paths(&paths).unwrap();
        let cache = CacheDb::open_with_paths(&paths, true).expect("open cache");
        let now = 1_750_000_000i64;

        stats
            .record_play_with_outcome(
                "seed_1",
                "Seed Track",
                "Seed Artist",
                "Alb",
                "DZR",
                200,
                195,
                now as u64 - 300,
                PlayOutcome::Completed,
                Some(14),
                true,
            )
            .unwrap();

        let seed_key = canonical_track_key("Seed Track", "Seed Artist");
        cache
            .put_external_graph_cache(
                &format!("mb:recording:{seed_key}"),
                "musicbrainz",
                r#"{"recordings":[{"id":"mbid-rec-1","title":"Seed Track","artist-credit":[{"artist":{"id":"mbid-art-1"}}]}]}"#,
                now,
                MB_CACHE_TTL_SECS,
            )
            .unwrap();
        cache
            .put_external_graph_cache(
                "lb:sim_recordings:mbid-rec-1",
                "listenbrainz_labs",
                r#"[{"recording_mbid":"mbid-cand-1","recording_name":"Fresh Cut","artist_name":"Cool Band","artist_mbids":["mbid-art-2"],"score":0.91}]"#,
                now,
                LB_CACHE_TTL_SECS,
            )
            .unwrap();
        cache
            .put_external_graph_cache(
                "lb:sim_artists:mbid-art-1",
                "listenbrainz_labs",
                "[]",
                now,
                LB_CACHE_TTL_SECS,
            )
            .unwrap();

        let client = reqwest::Client::new();
        let cfg = DiscoverySyncConfig {
            offline_only: true,
            ..Default::default()
        };
        let report = sync_discovery_candidates(&client, &stats, &cache, &cfg, now)
            .await
            .unwrap();
        assert_eq!(report.seeds_selected, 1);
        assert_eq!(report.candidates_stored, 1);
        assert!(report.cache_hits >= 3);

        let pending = stats
            .list_discovery_candidates(Some("pending"), now, 20)
            .unwrap();
        assert_eq!(pending.len(), 1);
        assert_eq!(pending[0].title, "Fresh Cut");
        assert_eq!(pending[0].artist, "Cool Band");
        assert_eq!(pending[0].resolve_state, "pending");

        let _ = std::fs::remove_dir_all(&root);
    }
}
