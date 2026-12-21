//! YouTube Music radio/up-next queues, native lyrics, and playback/watchtime telemetry.
//!
//! 1. **Radio & Endless Queues**: `next` panel pagination, automix expansion, and diversified ranking.
//! 2. **Telemetry Reporting**: playback and watchtime pings over validated no-redirect HTTPS URLs.
//! 3. **Native Lyrics**: `next` -> `MPLYt` browse lookup used by Sonata's lyrics fallback chain.

use super::feeds::primary_artist_query;
use super::matching::canonical_song_key;
#[cfg(test)]
use super::normalize_ytm_region;
use super::parsers::{
    collect_tracks, find_automix_endpoint, find_description_text, find_mplyt_browse_id,
    find_radio_continuation,
};
use super::{
    accept_language_header, normalize_ytm_language, CachedWatchtimeToken, YtMusicClient,
    MAX_WATCHTIME_TOKEN_ENTRIES, WATCHTIME_TOKEN_TTL, WEB_REMIX_VERSION, WEB_USER_AGENT,
};
use crate::providers::Track;
use anyhow::{anyhow, Result};
use reqwest::Client;
use serde_json::{json, Value};
use std::collections::HashMap;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::OnceLock;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

impl YtMusicClient {
    /// Fetches personalized up-next / radio queue tracks (`RDAMVM<video_id>`) via InnerTube `next`,
    /// following an `automixPreviewVideoRenderer` endpoint once if the initial panel has few tracks.
    pub async fn fetch_radio_queue(&self, video_id: &str) -> Result<Vec<Track>> {
        let video_id = video_id.trim();
        if !is_valid_ytm_video_id(video_id) {
            return Ok(Vec::new());
        }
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
        if valid_seeds.is_empty() && automix_playlist.is_none() {
            return Ok(Vec::new());
        }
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

    pub(super) async fn cache_watchtime_token(&self, video_id: &str, base_url: String) {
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

    pub(super) async fn take_cached_watchtime_token(&self, video_id: &str) -> Option<String> {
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
}

#[cfg(test)]
pub(super) fn normalize_playback_playlist_id(raw: &str) -> Option<String> {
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

pub(super) fn generate_cpn() -> String {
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
pub(super) fn build_videostats_url(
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

pub(super) fn is_valid_ytm_video_id(raw: &str) -> bool {
    crate::providers::is_valid_ytm_video_id(raw)
}

pub(super) fn normalize_endless_playlist_id(raw: &str) -> Option<String> {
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

pub(super) fn validate_videostats_url(raw: &str) -> Result<reqwest::Url> {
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

pub(super) fn no_redirect_http_client() -> Result<&'static Client> {
    static NO_REDIRECT_HTTP: OnceLock<Client> = OnceLock::new();
    if let Some(client) = NO_REDIRECT_HTTP.get() {
        return Ok(client);
    }
    let built = crate::providers::http_client_builder()
        .redirect(reqwest::redirect::Policy::none())
        .connect_timeout(Duration::from_secs(6))
        .build()
        .map_err(|err| anyhow!("Failed to build no-redirect HTTP client: {err}"))?;
    Ok(NO_REDIRECT_HTTP.get_or_init(|| built))
}
