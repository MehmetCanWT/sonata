//! YouTube Music search, explicit-version resolution, music-video sync, and play attribution.
//!
//! 1. **Hybrid Song & Rich Search**: filtered song search merged with unfiltered recall and rich shelves.
//! 2. **Explicit Counterpart & Music Video**: clean-to-explicit upgrades and SponsorBlock-enriched video sync.
//! 3. **Personal Track Attribution**: normalized title/artist/duration scoring for local/self-hosted history sync.

use super::feeds::primary_artist_query;
use super::parsers::{
    build_sync_segments_from_offtopic, collect_tracks, parse_music_video_counterpart_json,
    MusicVideoCandidate, MusicVideoSyncSegment,
};
use super::radio::is_valid_ytm_video_id;
use super::search::{parse_rich_search_json, parse_search_suggestions_json, RichSearchResult};
use super::YtMusicClient;
use crate::providers::catalog::HomeShelf;
use crate::providers::{ProviderSource, Track};
use anyhow::{anyhow, Result};
use regex::Regex;
use serde_json::{json, Value};
use std::collections::HashMap;
use std::sync::OnceLock;
use std::time::{Duration, Instant};

impl YtMusicClient {
    pub async fn search_songs(&self, query: &str) -> Result<Vec<Track>> {
        let shelf = self.search_catalog(query).await?;
        if shelf.tracks.is_empty() && !query.trim().is_empty() {
            return Err(anyhow!("No YouTube Music results found"));
        }
        Ok(shelf.tracks)
    }

    pub(crate) async fn search_catalog(&self, query: &str) -> Result<HomeShelf> {
        let q = query.trim();
        let mut shelf = HomeShelf {
            title: q.into(),
            tracks: vec![],
            cards: vec![],
        };
        if q.is_empty() {
            return Ok(shelf);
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
                    shelf.tracks = filtered_tracks;
                    return Ok(shelf);
                }
                return Err(err);
            }
        };

        let mut merged = merge_hybrid_search_tracks(q, &rich, filtered_tracks);
        shelf.cards = rich
            .artists
            .into_iter()
            .chain(rich.albums)
            .chain(rich.playlists)
            .collect();
        if merged.is_empty() && shelf.cards.is_empty() {
            return Err(filtered_res
                .err()
                .unwrap_or_else(|| anyhow!("No YouTube Music results found")));
        }
        prefer_explicit_order(&mut merged);
        shelf.tracks = merged;
        Ok(shelf)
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

pub(super) fn canonical_song_key(title: &str, artist: &str) -> (String, String) {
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
