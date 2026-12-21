//! External lyrics provider adapters for Sonata (lrc.red, Unison, LrcAPI, BetterLyrics, LyricsPlus, TTML, Megalobiz, KuGou KRC/LRC, NetEase YRC/LRC, QQ Music, Genius, and Lyrics.ovh).
//!
//! 1. **Apple TTML & Community Catalogues**: `fetch_lrcred_synced` (`lrc.red` `/match.json` +
//!    `/search.json` by ISRC with strict version/duration matching), `fetch_unison_synced`
//!    (`unison.betterlyrics.org` community-curated TTML/Enhanced LRC), `fetch_lrccx_synced`
//!    (`api.lrc.cx` JSON API serving Apple TTML and synced LRC), `fetch_betterlyrics_synced`
//!    (`lyrics-api.boidu.dev`), `fetch_lyricsplus_synced` (LyricsPlus v2 syllable-timed mirrors),
//!    `fetch_ttml_synced` (`lyrics-api.binimum.org`), and `fetch_megalobiz_synced`
//!    (`api.megalobiz.com/api/public/v1` community synced LRC).
//! 2. **KuGou KRC & LRC**: `fetch_kugou_synced` tries XOR+zlib encrypted `fmt=krc` word-timed lyrics
//!    first and falls back to plain `fmt=lrc`.
//! 3. **NetEase & QQ Music**: `fetch_netease_synced` queries `api/song/lyric/v1` for word-timed
//!    YRC (or LRC fallback), and `fetch_qqmusic_synced` queries QQ Music base64 LRC sheets.
//! 4. **Plain Fallbacks**: `fetch_genius_lyrics` extracts plain lyrics from Genius HTML containers,
//!    and `fetch_lyricsovh_plain` queries `api.lyrics.ovh/v1`.

use crate::lyrics::{
    artist_names_set, lyrics_candidate_matches, parse_lrc, title_core, title_version_words, ttml,
    LyricLine, LyricVoice, LyricWord,
};
use base64::Engine as _;
use flate2::read::ZlibDecoder;
use regex::Regex;
use reqwest::Client;
use serde::Deserialize;
use serde_json::Value;
use std::collections::HashMap;
use std::io::Read as _;
use std::sync::OnceLock;
use std::time::Duration;

const KRC_CIPHER: [u8; 16] = *b"@Gaw^2tGQ61-\xce\xd2ni";
const MAX_KRC_BYTES: u64 = 2 * 1024 * 1024;
const SONATA_LYRICS_UA: &str = concat!("Sonata/", env!("CARGO_PKG_VERSION"), " (lyrics lookup)");
const LRCRED_DURATION_TOLERANCE_SECS: f64 = 7.0;
const MAX_TTML_RESPONSE_BYTES: usize = 2 * 1024 * 1024;
const MAX_LYRICS_JSON_BYTES: usize = 2 * 1024 * 1024;
const MAX_GENIUS_SEARCH_BYTES: usize = 1024 * 1024;
const MAX_GENIUS_HTML_BYTES: usize = 2 * 1024 * 1024;

/// Validates that a URL is a safe public HTTPS target (no embedded credentials, no private/local hosts)
/// and rejects literal IP addresses for third-party TTML lyrics fetches.
fn is_safe_ttml_url(raw: &str) -> bool {
    if !crate::motion::is_safe_public_https_url(raw) {
        return false;
    }
    let Ok(parsed) = reqwest::Url::parse(raw.trim()) else {
        return false;
    };
    let Some(host) = parsed.host_str() else {
        return false;
    };
    let bare = host.trim_start_matches('[').trim_end_matches(']');
    bare.parse::<std::net::IpAddr>().is_err()
}

fn safe_ttml_client() -> &'static Client {
    static CLIENT: OnceLock<Client> = OnceLock::new();
    CLIENT.get_or_init(|| {
        crate::providers::http_client_builder()
            .redirect(reqwest::redirect::Policy::custom(|attempt| {
                if attempt.previous().len() >= 3 {
                    attempt.stop()
                } else if is_safe_ttml_url(attempt.url().as_str()) {
                    attempt.follow()
                } else {
                    attempt.stop()
                }
            }))
            .timeout(Duration::from_secs(4))
            .connect_timeout(Duration::from_secs(3))
            .build()
            .unwrap_or_else(|_| {
                crate::providers::http_client_builder()
                    .build()
                    .expect("ttml http client")
            })
    })
}

#[derive(Deserialize)]
struct LrcRedSearchResponse {
    #[serde(default)]
    hits: Vec<LrcRedHit>,
}

#[derive(Deserialize)]
struct LrcRedHit {
    #[serde(default)]
    isrc: Option<String>,
    #[serde(default)]
    title: Option<String>,
    #[serde(default)]
    artist: Option<String>,
    #[serde(default)]
    duration: Option<f64>,
}

fn valid_lrcred_url(isrc: &str) -> Option<String> {
    static RE_ISRC: OnceLock<Regex> = OnceLock::new();
    let re = RE_ISRC.get_or_init(|| Regex::new(r"^[A-Z]{2}[A-Z0-9]{3}\d{7}$").unwrap());
    let norm = isrc.trim().to_ascii_uppercase();
    re.is_match(&norm)
        .then(|| format!("https://lrc.red/s/{norm}.ttml"))
}

fn pick_lrcred_url_from_hits(
    hits: Vec<LrcRedHit>,
    clean_title: &str,
    artist: &str,
    duration_secs: Option<u64>,
) -> Option<String> {
    let wanted_core = title_core(clean_title);
    let wanted_version = title_version_words(clean_title);
    let wanted_artists = artist_names_set(artist);
    let target_dur = duration_secs.filter(|&d| d > 0).map(|d| d as f64);

    hits.into_iter()
        .filter_map(|hit| {
            let url = valid_lrcred_url(hit.isrc.as_deref()?)?;
            let cand_title = hit.title.as_deref()?;
            if title_core(cand_title) != wanted_core {
                return None;
            }
            if title_version_words(cand_title) != wanted_version {
                return None;
            }
            if !wanted_artists.is_empty() && !wanted_artists.iter().all(|a| a == "unknown artist") {
                let cand_artists = artist_names_set(hit.artist.as_deref().unwrap_or_default());
                if !cand_artists.iter().any(|a| wanted_artists.contains(a)) {
                    return None;
                }
            }
            let dist = match (target_dur, hit.duration.filter(|&d| d > 0.0)) {
                (Some(t), Some(c)) => {
                    let d = (c - t).abs();
                    if d > LRCRED_DURATION_TOLERANCE_SECS {
                        return None;
                    }
                    d
                }
                _ => 0.0,
            };
            Some((dist, url))
        })
        .min_by(|(a, _), (b, _)| a.total_cmp(b))
        .map(|(_, url)| url)
}

fn parse_lrcred_match_payload(val: Value) -> Vec<LrcRedHit> {
    if val.get("hits").is_some() {
        if let Ok(resp) = serde_json::from_value::<LrcRedSearchResponse>(val) {
            return resp.hits;
        }
        return Vec::new();
    }
    if val.is_array() {
        return serde_json::from_value::<Vec<LrcRedHit>>(val).unwrap_or_default();
    }
    serde_json::from_value::<LrcRedHit>(val)
        .ok()
        .filter(|h| h.isrc.is_some())
        .into_iter()
        .collect()
}

/// Fetches per-word / dual-voice Apple Music TTML lyrics directly from `lrc.red` by ISRC,
/// trying `/match.json` first and falling back to `/search.json`, while enforcing exact core title,
/// identical recording-version words, shared credited artist, and tight duration tolerance (`<= 3.5s`).
pub async fn fetch_lrcred_synced(
    http: &Client,
    title: &str,
    artist: &str,
    album: &str,
    duration_secs: Option<u64>,
) -> Option<Vec<LyricLine>> {
    let clean_title = title.trim();
    if clean_title.is_empty() {
        return None;
    }

    let mut matched_url: Option<String> = None;
    let clean_artist = artist.trim();
    if !clean_artist.is_empty() && !clean_artist.eq_ignore_ascii_case("unknown artist") {
        let dur_str = duration_secs.filter(|&d| d > 0).map(|d| d.to_string());
        let mut params = vec![("track", clean_title), ("artist", clean_artist)];
        if !album.trim().is_empty() {
            params.push(("album", album.trim()));
        }
        if let Some(d) = dur_str.as_deref() {
            params.push(("duration", d));
        }
        if let Ok(resp) = http
            .get("https://lrc.red/match.json")
            .query(&params)
            .header("User-Agent", SONATA_LYRICS_UA)
            .timeout(Duration::from_millis(3200))
            .send()
            .await
        {
            if resp.status().is_success() {
                if let Ok(val) = crate::providers::read_response_json_limited::<Value>(
                    resp,
                    MAX_LYRICS_JSON_BYTES,
                    "lrc.red",
                )
                .await
                {
                    let hits = parse_lrcred_match_payload(val);
                    matched_url =
                        pick_lrcred_url_from_hits(hits, clean_title, artist, duration_secs);
                }
            }
        }
    }

    if matched_url.is_none() {
        let query =
            if clean_artist.is_empty() || clean_artist.eq_ignore_ascii_case("unknown artist") {
                clean_title.to_string()
            } else {
                format!("{clean_title} {clean_artist}")
            };
        let resp = http
            .get("https://lrc.red/search.json")
            .query(&[("q", query.as_str())])
            .header("User-Agent", SONATA_LYRICS_UA)
            .timeout(Duration::from_millis(3800))
            .send()
            .await
            .ok()?;
        if !resp.status().is_success() {
            return None;
        }
        let payload: LrcRedSearchResponse =
            crate::providers::read_response_json_limited(resp, MAX_LYRICS_JSON_BYTES, "lrc.red")
                .await
                .ok()?;
        matched_url = pick_lrcred_url_from_hits(payload.hits, clean_title, artist, duration_secs);
    }

    if matched_url.is_none() {
        let mut params = vec![("track", clean_title)];
        if !clean_artist.is_empty() && !clean_artist.eq_ignore_ascii_case("unknown artist") {
            params.push(("artist", clean_artist));
        }
        let dur_str = duration_secs.filter(|&d| d > 0).map(|d| d.to_string());
        if let Some(d) = dur_str.as_deref() {
            params.push(("duration", d));
        }
        if let Ok(resp) = http
            .get("https://lrc.red/api/v1")
            .query(&params)
            .header("User-Agent", SONATA_LYRICS_UA)
            .timeout(Duration::from_millis(2800))
            .send()
            .await
        {
            if resp.status().is_success() {
                if let Ok(val) = crate::providers::read_response_json_limited::<Value>(
                    resp,
                    MAX_LYRICS_JSON_BYTES,
                    "lrc.red",
                )
                .await
                {
                    if let Some(results) = val.get("results").and_then(Value::as_array) {
                        let target_dur = duration_secs.filter(|&d| d > 0).map(|d| d as f64);
                        matched_url = results.iter().find_map(|item| {
                            let url = item.get("lyricsUrl").and_then(Value::as_str)?;
                            if !is_safe_ttml_url(url) {
                                return None;
                            }
                            let t = item.get("track_name").and_then(Value::as_str)?;
                            let a = item
                                .get("artist_name")
                                .and_then(Value::as_str)
                                .unwrap_or("");
                            let d = item
                                .get("duration")
                                .and_then(Value::as_f64)
                                .filter(|&d| d > 0.0)
                                .map(|d| d.round() as u64);
                            let dur_ok = match (target_dur, d) {
                                (Some(td), Some(cd)) => {
                                    (td - cd as f64).abs() <= LRCRED_DURATION_TOLERANCE_SECS
                                }
                                _ => true,
                            };
                            (dur_ok
                                && lyrics_candidate_matches(
                                    clean_title,
                                    clean_artist,
                                    duration_secs,
                                    t,
                                    a,
                                    d,
                                ))
                            .then(|| url.to_owned())
                        });
                    }
                }
            }
        }
    }

    let best_url = matched_url?;
    if !is_safe_ttml_url(&best_url) {
        return None;
    }
    let ttml_resp = safe_ttml_client()
        .get(&best_url)
        .header("User-Agent", SONATA_LYRICS_UA)
        .timeout(Duration::from_millis(3800))
        .send()
        .await
        .ok()?;
    if !ttml_resp.status().is_success() {
        return None;
    }
    let xml =
        crate::providers::read_response_text_limited(ttml_resp, MAX_TTML_RESPONSE_BYTES, "lyrics")
            .await
            .ok()?;
    ttml::parse_ttml(&xml).filter(|lines| !lines.is_empty())
}

#[derive(Deserialize)]
struct UnisonEnvelope {
    #[serde(default)]
    success: bool,
    #[serde(default)]
    data: Option<UnisonPayload>,
}

#[derive(Deserialize)]
struct UnisonPayload {
    #[serde(rename = "videoId", default)]
    video_id: Option<String>,
    #[serde(default)]
    song: Option<String>,
    #[serde(default)]
    artist: Option<String>,
    #[serde(default)]
    lyrics: Option<String>,
    #[serde(default)]
    format: Option<String>,
    #[serde(rename = "syncType", default)]
    sync_type: Option<String>,
}

fn parse_unison_payload(
    env: UnisonEnvelope,
    wanted_video_id: Option<&str>,
    title: &str,
    artist: &str,
    duration_secs: Option<u64>,
) -> Option<Vec<LyricLine>> {
    if !env.success {
        return None;
    }
    let data = env.data?;
    let raw = data.lyrics?.trim().to_string();
    if raw.is_empty() {
        return None;
    }
    let format = data
        .format
        .as_deref()
        .unwrap_or("lrc")
        .trim()
        .to_ascii_lowercase();
    let sync_type = data
        .sync_type
        .as_deref()
        .unwrap_or("")
        .trim()
        .to_ascii_lowercase();
    if matches!(format.as_str(), "plain" | "static" | "unsynced")
        || matches!(sync_type.as_str(), "plain" | "static" | "unsynced")
    {
        return None;
    }

    let exact_vid_match = wanted_video_id
        .filter(|v| !v.trim().is_empty())
        .is_some_and(|vid| data.video_id.as_deref() == Some(vid));
    if !exact_vid_match {
        let cand_song = data.song.as_deref().unwrap_or_default().trim();
        let cand_artist = data.artist.as_deref().unwrap_or_default().trim();
        if (!cand_song.is_empty() || !cand_artist.is_empty())
            && !lyrics_candidate_matches(
                title,
                artist,
                duration_secs,
                if cand_song.is_empty() {
                    title
                } else {
                    cand_song
                },
                if cand_artist.is_empty() {
                    artist
                } else {
                    cand_artist
                },
                None,
            )
        {
            return None;
        }
    }

    let lines = match format.as_str() {
        "ttml" => ttml::parse_ttml(&raw)?,
        "lrc" | "" => parse_lrc(&raw),
        _ => return None,
    };
    crate::lyrics::has_advancing_timestamps(&lines).then_some(lines)
}

/// Fetches community-curated word/line-synced lyrics from Better Lyrics' public Unison endpoint.
pub async fn fetch_unison_synced(
    http: &Client,
    video_id: Option<&str>,
    title: &str,
    artist: &str,
    album: &str,
    duration_secs: Option<u64>,
) -> Option<Vec<LyricLine>> {
    let vid = video_id.map(str::trim).filter(|v| !v.is_empty());
    let clean_title = title.trim();
    let clean_artist = artist.trim();
    if vid.is_none() && (clean_title.is_empty() || clean_artist.is_empty()) {
        return None;
    }

    let dur_str = duration_secs.filter(|&d| d > 0).map(|d| d.to_string());
    let mut params: Vec<(&str, &str)> = Vec::new();
    if let Some(v) = vid {
        params.push(("v", v));
    }
    if !clean_title.is_empty() {
        params.push(("song", clean_title));
    }
    if !clean_artist.is_empty() && !clean_artist.eq_ignore_ascii_case("unknown artist") {
        params.push(("artist", clean_artist));
    }
    if !album.trim().is_empty() {
        params.push(("album", album.trim()));
    }
    if let Some(d) = dur_str.as_deref() {
        params.push(("duration", d));
    }

    let resp = http
        .get("https://unison.betterlyrics.org/lyrics")
        .query(&params)
        .header("User-Agent", SONATA_LYRICS_UA)
        .timeout(Duration::from_millis(3500))
        .send()
        .await
        .ok()?;
    if !resp.status().is_success() {
        return None;
    }
    let body =
        crate::providers::read_response_text_limited(resp, MAX_TTML_RESPONSE_BYTES, "lyrics")
            .await
            .ok()?;
    let env: UnisonEnvelope = serde_json::from_str(&body).ok()?;
    parse_unison_payload(env, vid, clean_title, clean_artist, duration_secs)
}

#[derive(Deserialize)]
struct BetterLyricsResponse {
    #[serde(default)]
    ttml: Option<String>,
}

/// Fetches cached Apple Music TTML lyrics from BetterLyrics (`lyrics-api.boidu.dev`).
pub async fn fetch_betterlyrics_synced(
    http: &Client,
    title: &str,
    artist: &str,
    album: &str,
    duration_secs: Option<u64>,
) -> Option<Vec<LyricLine>> {
    if title.trim().is_empty() || artist.trim().is_empty() {
        return None;
    }
    let dur_str = duration_secs.filter(|&d| d > 0).map(|d| d.to_string());
    let mut params = vec![("s", title.trim()), ("a", artist.trim())];
    if let Some(d) = dur_str.as_deref() {
        params.push(("d", d));
    }
    if !album.trim().is_empty() {
        params.push(("al", album.trim()));
    }
    let resp = http
        .get("https://lyrics-api.boidu.dev/getLyrics")
        .query(&params)
        .header("User-Agent", SONATA_LYRICS_UA)
        .timeout(Duration::from_millis(1800))
        .send()
        .await
        .ok()?;
    if !resp.status().is_success() {
        return None;
    }
    let payload: BetterLyricsResponse =
        crate::providers::read_response_json_limited(resp, MAX_LYRICS_JSON_BYTES, "betterlyrics")
            .await
            .ok()?;
    let xml = payload.ttml.as_deref()?.trim();
    if xml.is_empty() {
        return None;
    }
    ttml::parse_ttml(xml).filter(|lines| !lines.is_empty())
}

#[derive(Deserialize)]
struct LyricsPlusResponse {
    #[serde(rename = "type", default)]
    kind: Option<String>,
    #[serde(default)]
    lyrics: Vec<LyricsPlusLine>,
    #[serde(default)]
    metadata: Option<LyricsPlusMetadata>,
}

#[derive(Deserialize)]
struct LyricsPlusMetadata {
    #[serde(default)]
    title: Option<String>,
    #[serde(default)]
    artist: Option<String>,
    #[serde(default)]
    duration: Option<Value>,
    #[serde(default)]
    agents: HashMap<String, LyricsPlusAgent>,
}

#[derive(Deserialize)]
struct LyricsPlusAgent {
    #[serde(rename = "type", default)]
    kind: Option<String>,
    #[serde(default)]
    alias: Option<String>,
}

#[derive(Deserialize)]
struct LyricsPlusLine {
    #[serde(default)]
    time: Option<u64>,
    #[serde(default)]
    text: Option<String>,
    #[serde(default)]
    syllabus: Vec<LyricsPlusSyllable>,
    #[serde(default)]
    element: Option<Value>,
}

#[derive(Deserialize)]
struct LyricsPlusSyllable {
    #[serde(default)]
    time: Option<u64>,
    #[serde(default)]
    duration: Option<u64>,
    #[serde(default)]
    text: Option<String>,
}

/// Fetches syllable-timed lyrics from LyricsPlus v2 public mirrors concurrently.
pub async fn fetch_lyricsplus_synced(
    http: &Client,
    title: &str,
    artist: &str,
    album: &str,
    duration_secs: Option<u64>,
) -> Option<Vec<LyricLine>> {
    if title.trim().is_empty() || artist.trim().is_empty() {
        return None;
    }
    const MIRRORS: [&str; 4] = [
        "https://lyricsplus.binimum.org",
        "https://lyricsplus.prjktla.workers.dev",
        "https://lyricsplus-seven.vercel.app",
        "https://lyricsplus.prjktla.my.id",
    ];
    let (r0, r1, r2, r3) = tokio::join!(
        query_lyricsplus_mirror(http, MIRRORS[0], title, artist, album, duration_secs),
        query_lyricsplus_mirror(http, MIRRORS[1], title, artist, album, duration_secs),
        query_lyricsplus_mirror(http, MIRRORS[2], title, artist, album, duration_secs),
        query_lyricsplus_mirror(http, MIRRORS[3], title, artist, album, duration_secs),
    );
    r0.or(r1).or(r2).or(r3)
}

async fn query_lyricsplus_mirror(
    http: &Client,
    host: &str,
    title: &str,
    artist: &str,
    album: &str,
    duration_secs: Option<u64>,
) -> Option<Vec<LyricLine>> {
    let dur_str = duration_secs.filter(|&d| d > 0).map(|d| d.to_string());
    let mut params = vec![("title", title.trim()), ("artist", artist.trim())];
    if let Some(d) = dur_str.as_deref() {
        params.push(("duration", d));
    }
    if !album.trim().is_empty() {
        params.push(("album", album.trim()));
    }
    let resp = http
        .get(format!("{host}/v2/lyrics/get"))
        .query(&params)
        .header("User-Agent", SONATA_LYRICS_UA)
        .timeout(Duration::from_millis(1800))
        .send()
        .await
        .ok()?;
    if !resp.status().is_success() {
        return None;
    }
    let payload: LyricsPlusResponse =
        crate::providers::read_response_json_limited(resp, MAX_LYRICS_JSON_BYTES, "lyricsplus")
            .await
            .ok()?;
    parse_lyricsplus_response(payload, title, artist, duration_secs)
}

fn parse_lyricsplus_duration_secs(raw: Option<&Value>) -> Option<u64> {
    let val = raw?;
    let num = val
        .as_f64()
        .or_else(|| val.as_str().and_then(|s| s.trim().parse::<f64>().ok()))?;
    if !num.is_finite() || num <= 0.0 {
        return None;
    }
    let secs = if num > 3600.0 { num / 1000.0 } else { num };
    Some(secs.round() as u64)
}

fn parse_lyricsplus_response(
    payload: LyricsPlusResponse,
    wanted_title: &str,
    wanted_artist: &str,
    wanted_duration: Option<u64>,
) -> Option<Vec<LyricLine>> {
    if let Some(kind) = payload.kind.as_deref() {
        let lower = kind.trim().to_ascii_lowercase();
        if matches!(lower.as_str(), "static" | "unsynced" | "plain" | "none") {
            return None;
        }
    }
    let mut person_aliases: HashMap<String, bool> = HashMap::new();
    if let Some(meta) = payload.metadata {
        let cand_title = meta.title.as_deref().unwrap_or_default().trim();
        let cand_artist = meta.artist.as_deref().unwrap_or_default().trim();
        let cand_dur = parse_lyricsplus_duration_secs(meta.duration.as_ref());
        if (!cand_title.is_empty() || !cand_artist.is_empty() || cand_dur.is_some())
            && !lyrics_candidate_matches(
                wanted_title,
                wanted_artist,
                wanted_duration,
                if cand_title.is_empty() {
                    wanted_title
                } else {
                    cand_title
                },
                if cand_artist.is_empty() {
                    wanted_artist
                } else {
                    cand_artist
                },
                cand_dur,
            )
        {
            return None;
        }
        for (id, agent) in meta.agents {
            let is_person = agent.kind.as_deref() == Some("person");
            let key = agent.alias.unwrap_or(id);
            person_aliases.insert(key, is_person);
        }
    }
    let mut lead_singer: Option<String> = None;
    let mut out = Vec::new();
    for line in payload.lyrics {
        let Some(time_ms) = line.time else {
            continue;
        };
        let line_start_secs = time_ms as f64 / 1000.0;
        let singer = line
            .element
            .as_ref()
            .and_then(|el| el.get("singer"))
            .and_then(|v| v.as_str())
            .map(str::to_string);
        let says_opposite = line
            .element
            .as_ref()
            .and_then(|el| el.as_array())
            .is_some_and(|arr| {
                arr.iter()
                    .filter_map(|v| v.as_str())
                    .any(|tag| tag == "opposite" || tag == "right")
            });
        let voice = if says_opposite {
            LyricVoice::Counter
        } else if let Some(ref s) = singer {
            let is_person = person_aliases.get(s).copied().unwrap_or(true);
            if is_person {
                if lead_singer.is_none() {
                    lead_singer = Some(s.clone());
                }
                if lead_singer.as_deref() != Some(s.as_str()) {
                    LyricVoice::Counter
                } else {
                    LyricVoice::Lead
                }
            } else {
                LyricVoice::Lead
            }
        } else {
            LyricVoice::Lead
        };

        let mut words = merge_lyricsplus_syllables(&line.syllabus);
        if time_ms > 0 {
            for w in &mut words {
                if w.start_secs <= 0.0 || w.start_secs + 1.0 < line_start_secs {
                    w.start_secs = line_start_secs;
                    if let Some(end) = w.end_secs {
                        w.end_secs = Some(end.max(line_start_secs));
                    }
                }
            }
        }
        let text = if !words.is_empty() {
            words
                .iter()
                .map(|w| w.text.as_str())
                .collect::<Vec<_>>()
                .join(" ")
        } else {
            line.text.as_deref().unwrap_or_default().trim().to_string()
        };
        if text.is_empty() {
            continue;
        }
        let start_secs = words
            .first()
            .filter(|w| w.start_secs > 0.0 || time_ms == 0)
            .map(|w| w.start_secs.min(line_start_secs))
            .unwrap_or(line_start_secs);
        out.push(LyricLine {
            time_secs: start_secs,
            text,
            words,
            voice,
        });
    }
    out.sort_by(|a, b| a.time_secs.total_cmp(&b.time_secs));
    crate::lyrics::has_advancing_timestamps(&out).then_some(out)
}

fn merge_lyricsplus_syllables(syllables: &[LyricsPlusSyllable]) -> Vec<LyricWord> {
    let mut words: Vec<LyricWord> = Vec::new();
    let mut current_text = String::new();
    let mut current_start = 0.0f64;
    let mut current_end = 0.0f64;
    let mut has_active = false;

    let flush = |words: &mut Vec<LyricWord>,
                 text: &mut String,
                 start: f64,
                 end: &mut f64,
                 active: &mut bool| {
        let trimmed = text.trim();
        if *active && !trimmed.is_empty() {
            words.push(LyricWord {
                start_secs: start,
                end_secs: Some((*end).max(start + 0.04)),
                text: trimmed.to_string(),
            });
        }
        text.clear();
        *end = 0.0;
        *active = false;
    };

    for syl in syllables {
        let Some(raw) = syl.text.as_deref() else {
            continue;
        };
        let Some(t_ms) = syl.time else {
            continue;
        };
        let s_secs = t_ms as f64 / 1000.0;
        let e_secs = t_ms.saturating_add(syl.duration.unwrap_or(0)) as f64 / 1000.0;
        if raw.trim().is_empty() {
            flush(
                &mut words,
                &mut current_text,
                current_start,
                &mut current_end,
                &mut has_active,
            );
            continue;
        }
        if raw.starts_with(char::is_whitespace) {
            flush(
                &mut words,
                &mut current_text,
                current_start,
                &mut current_end,
                &mut has_active,
            );
        }
        if !has_active {
            current_start = s_secs;
            current_end = e_secs;
            has_active = true;
        } else {
            current_end = current_end.max(e_secs);
        }
        current_text.push_str(raw.trim());
        if raw.ends_with(char::is_whitespace) {
            flush(
                &mut words,
                &mut current_text,
                current_start,
                &mut current_end,
                &mut has_active,
            );
        }
    }
    flush(
        &mut words,
        &mut current_text,
        current_start,
        &mut current_end,
        &mut has_active,
    );
    words
}

#[derive(Deserialize)]
struct TtmlSearchResponse {
    #[serde(default)]
    results: Vec<TtmlSearchCandidate>,
}

#[derive(Deserialize)]
struct TtmlSearchCandidate {
    #[serde(default)]
    track_name: String,
    #[serde(default)]
    artist_name: String,
    #[serde(default)]
    duration: u64,
    #[serde(default)]
    timing_type: String,
    #[serde(rename = "lyricsUrl")]
    lyrics_url: Option<String>,
}

/// Fetches word-synced and dual-voice TTML lyrics from the public TTML lyrics catalogue.
pub async fn fetch_ttml_synced(
    http: &Client,
    title: &str,
    artist: &str,
    album: &str,
    duration_secs: Option<u64>,
) -> Option<Vec<LyricLine>> {
    if title.trim().is_empty() || artist.trim().is_empty() {
        return None;
    }
    let album_opt = (!album.trim().is_empty()).then_some(album.trim());
    let mut results = query_ttml_catalogue(http, title, artist, album_opt, duration_secs).await;
    if results.is_empty() && album_opt.is_some() {
        results = query_ttml_catalogue(http, title, artist, None, duration_secs).await;
    }
    if results.is_empty() {
        return None;
    }

    results.sort_by_key(|cand| {
        let timing_rank = u8::from(cand.timing_type != "word" && cand.timing_type != "syllable");
        let dur_diff = match (duration_secs, (cand.duration > 0).then_some(cand.duration)) {
            (Some(target), Some(cd)) => target.abs_diff(cd),
            (Some(_), None) => 50,
            _ => 0,
        };
        (timing_rank, dur_diff)
    });

    for cand in results {
        let cand_dur = (cand.duration > 0).then_some(cand.duration);
        if !lyrics_candidate_matches(
            title,
            artist,
            duration_secs,
            &cand.track_name,
            &cand.artist_name,
            cand_dur,
        ) {
            continue;
        }
        let Some(url) = cand.lyrics_url.as_deref() else {
            continue;
        };
        if !is_safe_ttml_url(url) {
            continue;
        }
        let Ok(resp) = safe_ttml_client()
            .get(url)
            .header("User-Agent", SONATA_LYRICS_UA)
            .timeout(Duration::from_millis(3500))
            .send()
            .await
        else {
            continue;
        };
        if !resp.status().is_success() {
            continue;
        }
        let Ok(xml) =
            crate::providers::read_response_text_limited(resp, MAX_TTML_RESPONSE_BYTES, "lyrics")
                .await
        else {
            continue;
        };
        if let Some(lines) = ttml::parse_ttml(&xml) {
            if !lines.is_empty() {
                return Some(lines);
            }
        }
    }
    None
}

async fn query_ttml_catalogue(
    http: &Client,
    title: &str,
    artist: &str,
    album: Option<&str>,
    duration_secs: Option<u64>,
) -> Vec<TtmlSearchCandidate> {
    let dur_str = duration_secs.map(|d| d.to_string());
    let mut params = vec![("track", title), ("artist", artist)];
    if let Some(album) = album {
        params.push(("album", album));
    }
    if let Some(dur) = dur_str.as_deref() {
        params.push(("duration", dur));
    }
    let Ok(resp) = http
        .get("https://lyrics-api.binimum.org/")
        .query(&params)
        .header("User-Agent", SONATA_LYRICS_UA)
        .timeout(Duration::from_millis(3500))
        .send()
        .await
    else {
        return Vec::new();
    };
    if !resp.status().is_success() {
        return Vec::new();
    }
    crate::providers::read_response_json_limited::<TtmlSearchResponse>(
        resp,
        MAX_LYRICS_JSON_BYTES,
        "ttml-search",
    )
    .await
    .map(|payload| payload.results)
    .unwrap_or_default()
}

/// Fetches time-synced KRC (word-level) or LRC lyrics from KuGou's public lyrics API.
pub async fn fetch_kugou_synced(
    http: &Client,
    title: &str,
    artist: &str,
    duration_secs: Option<u64>,
) -> Option<Vec<LyricLine>> {
    let keyword = if artist.is_empty() || artist == "Unknown Artist" {
        title.to_string()
    } else {
        format!("{title} - {artist}")
    };

    let song_resp_raw = http
        .get("https://mobileservice.kugou.com/api/v3/search/song")
        .query(&[
            ("version", "9108"),
            ("plat", "0"),
            ("pagesize", "6"),
            ("showtype", "0"),
            ("keyword", keyword.as_str()),
        ])
        .timeout(Duration::from_secs(4))
        .send()
        .await
        .ok()?;
    let song_resp: Value =
        crate::providers::read_response_json_limited(song_resp_raw, MAX_LYRICS_JSON_BYTES, "kugou")
            .await
            .ok()?;

    let mut hashes: Vec<(u64, String)> = song_resp
        .pointer("/data/info")
        .and_then(|v| v.as_array())
        .map(|arr| {
            arr.iter()
                .filter_map(|item| {
                    let hash = item.get("hash").and_then(|v| v.as_str())?.to_string();
                    let dur = item.get("duration").and_then(|v| v.as_u64()).unwrap_or(0);
                    if let Some(target) = duration_secs {
                        if target.abs_diff(dur) > 4 {
                            return None;
                        }
                    }
                    Some((duration_secs.map_or(0, |t| t.abs_diff(dur)), hash))
                })
                .collect()
        })
        .unwrap_or_default();
    hashes.sort_by_key(|(diff, _)| *diff);

    let mut cand_opt: Option<(String, String)> = None;
    for (_, hash) in hashes.into_iter().take(3) {
        if let Some(c) =
            search_kugou_candidate(http, Some(&hash), None, title, artist, duration_secs).await
        {
            cand_opt = Some(c);
            break;
        }
    }
    if cand_opt.is_none() {
        cand_opt =
            search_kugou_candidate(http, None, Some(&keyword), title, artist, duration_secs).await;
    }

    let (id, accesskey) = cand_opt?;
    if let Some(krc_lines) = download_kugou_krc(http, &id, &accesskey).await {
        return Some(krc_lines);
    }

    let dl_resp = http
        .get("https://lyrics.kugou.com/download")
        .query(&[
            ("fmt", "lrc"),
            ("charset", "utf8"),
            ("client", "pc"),
            ("ver", "1"),
            ("id", id.as_str()),
            ("accesskey", accesskey.as_str()),
        ])
        .timeout(Duration::from_secs(4))
        .send()
        .await
        .ok()?;
    let dl: Value =
        crate::providers::read_response_json_limited(dl_resp, MAX_LYRICS_JSON_BYTES, "kugou")
            .await
            .ok()?;

    let b64 = dl.get("content").and_then(|v| v.as_str())?;
    let bytes = base64::engine::general_purpose::STANDARD
        .decode(b64.trim())
        .ok()?;
    let lrc_text = String::from_utf8(bytes).ok()?;
    let parsed = parse_lrc(&lrc_text);
    if parsed.is_empty() {
        None
    } else {
        Some(parsed)
    }
}

async fn download_kugou_krc(http: &Client, id: &str, accesskey: &str) -> Option<Vec<LyricLine>> {
    let dl_resp = http
        .get("https://lyrics.kugou.com/download")
        .query(&[
            ("fmt", "krc"),
            ("charset", "utf8"),
            ("client", "pc"),
            ("ver", "1"),
            ("id", id),
            ("accesskey", accesskey),
        ])
        .timeout(Duration::from_secs(4))
        .send()
        .await
        .ok()?;
    let dl: Value =
        crate::providers::read_response_json_limited(dl_resp, MAX_LYRICS_JSON_BYTES, "kugou")
            .await
            .ok()?;

    let b64 = dl.get("content").and_then(|v| v.as_str())?;
    let decoded = decode_krc(b64.trim())?;
    let parsed = parse_krc(&decoded);
    (!parsed.is_empty()).then_some(parsed)
}

/// Decodes base64-encoded KuGou KRC (`krc1` header + 16-byte XOR cipher + zlib stream),
/// rejecting decompressed payloads larger than [`MAX_KRC_BYTES`].
pub fn decode_krc(content_b64: &str) -> Option<String> {
    let packed = base64::engine::general_purpose::STANDARD
        .decode(content_b64.trim())
        .ok()?;
    let body = packed.strip_prefix(b"krc1").or_else(|| packed.get(4..))?;
    let unmasked: Vec<u8> = body
        .iter()
        .enumerate()
        .map(|(i, b)| b ^ KRC_CIPHER[i % KRC_CIPHER.len()])
        .collect();
    let mut raw = Vec::new();
    ZlibDecoder::new(unmasked.as_slice())
        .take(MAX_KRC_BYTES + 1)
        .read_to_end(&mut raw)
        .ok()?;
    if raw.len() as u64 > MAX_KRC_BYTES {
        return None;
    }
    String::from_utf8(raw).ok()
}

fn is_wide_token(s: &str) -> bool {
    s.chars().any(|c| {
        matches!(
            c,
            '\u{3040}'..='\u{30ff}'
                | '\u{3400}'..='\u{4dbf}'
                | '\u{4e00}'..='\u{9fff}'
                | '\u{ac00}'..='\u{d7af}'
        )
    })
}

fn push_timed_token(
    words: &mut Vec<LyricWord>,
    start_secs: f64,
    end_secs: Option<f64>,
    raw_token: &str,
    separated_from_prev: &mut bool,
) {
    let starts_ws = raw_token.starts_with(char::is_whitespace);
    let ends_ws = raw_token.ends_with(char::is_whitespace);
    let trimmed = raw_token.trim();
    if trimmed.is_empty() {
        if !raw_token.is_empty() {
            *separated_from_prev = true;
        }
        return;
    }
    let join_prev = !*separated_from_prev && !starts_ws && !is_wide_token(trimmed);
    if join_prev {
        if let Some(prev) = words.last_mut() {
            prev.text.push_str(trimmed);
            if let Some(end) = end_secs {
                prev.end_secs = Some(prev.end_secs.map_or(end, |e| e.max(end)));
            }
            *separated_from_prev = ends_ws;
            return;
        }
    }
    words.push(LyricWord {
        start_secs,
        end_secs,
        text: trimmed.to_string(),
    });
    *separated_from_prev = ends_ws;
}

/// Parses decrypted KuGou KRC (`[line_start_ms,line_dur_ms]<word_offset_ms,word_dur_ms,0>word`) text.
pub fn parse_krc(krc: &str) -> Vec<LyricLine> {
    let mut offset_ms = 0.0_f64;
    let mut lines = Vec::new();
    for raw in krc.lines() {
        let trimmed = raw.trim();
        let Some(rest) = trimmed.strip_prefix('[') else {
            continue;
        };
        let Some((header, body)) = rest.split_once(']') else {
            continue;
        };
        if let Some((tag, val)) = header.split_once(':') {
            if tag.trim().eq_ignore_ascii_case("offset") {
                if let Ok(parsed) = val.trim().parse::<f64>() {
                    offset_ms = parsed;
                }
                continue;
            }
        }
        let Some((start_str, _dur_str)) = header.split_once(',') else {
            continue;
        };
        let Ok(line_start_ms) = start_str.trim().parse::<u64>() else {
            continue;
        };
        let shift_secs = offset_ms / 1000.0;
        let line_start_secs = (line_start_ms as f64 / 1000.0 - shift_secs).max(0.0);

        let mut words: Vec<LyricWord> = Vec::new();
        let mut plain = String::new();
        let mut cursor = body;
        let mut separated = true;

        while let Some(open) = cursor.find('<') {
            let prefix = &cursor[..open];
            if !prefix.is_empty() {
                plain.push_str(prefix);
                if prefix.ends_with(char::is_whitespace) {
                    separated = true;
                }
            }
            let tail = &cursor[open + 1..];
            let Some(shut) = tail.find('>') else {
                break;
            };
            let stamp_str = &tail[..shut];
            cursor = &tail[shut + 1..];
            let token_end = cursor.find('<').unwrap_or(cursor.len());
            let token = &cursor[..token_end];
            cursor = &cursor[token_end..];
            plain.push_str(token);

            let mut parts = stamp_str.split(',');
            if let (Some(off), Some(dur)) = (
                parts.next().and_then(|s| s.trim().parse::<u64>().ok()),
                parts.next().and_then(|s| s.trim().parse::<u64>().ok()),
            ) {
                let start_ms = line_start_ms.saturating_add(off);
                let w_start = (start_ms as f64 / 1000.0 - shift_secs).max(0.0);
                let w_end =
                    (start_ms.saturating_add(dur) as f64 / 1000.0 - shift_secs).max(w_start);
                push_timed_token(&mut words, w_start, Some(w_end), token, &mut separated);
            }
        }
        if !cursor.is_empty() {
            plain.push_str(cursor);
        }

        let clean_text = if words.is_empty() {
            plain.split_whitespace().collect::<Vec<_>>().join(" ")
        } else {
            words
                .iter()
                .map(|w| w.text.as_str())
                .collect::<Vec<_>>()
                .join(" ")
        };
        if clean_text.is_empty() {
            continue;
        }
        lines.push(LyricLine {
            time_secs: line_start_secs,
            text: clean_text,
            words,
            voice: LyricVoice::Lead,
        });
    }
    lines.sort_by(|a, b| a.time_secs.total_cmp(&b.time_secs));
    lines
}

/// Fetches word-synced YRC (or LRC fallback) lyrics from NetEase Cloud Music.
pub async fn fetch_netease_synced(
    http: &Client,
    title: &str,
    artist: &str,
    duration_secs: Option<u64>,
) -> Option<Vec<LyricLine>> {
    let query = if artist.trim().is_empty() || artist == "Unknown Artist" {
        title.trim().to_string()
    } else {
        format!("{} {}", title.trim(), artist.trim())
    };
    if query.is_empty() {
        return None;
    }

    let search_resp = http
        .get("https://music.163.com/api/search/get")
        .query(&[("s", query.as_str()), ("type", "1"), ("limit", "5")])
        .header("User-Agent", SONATA_LYRICS_UA)
        .header("Referer", "https://music.163.com")
        .timeout(Duration::from_secs(4))
        .send()
        .await
        .ok()?;
    let search: Value =
        crate::providers::read_response_json_limited(search_resp, MAX_LYRICS_JSON_BYTES, "netease")
            .await
            .ok()?;

    let songs = search.pointer("/result/songs")?.as_array()?;
    let mut matched_ids: Vec<(u64, u64)> = songs
        .iter()
        .filter_map(|song| {
            let id = song.get("id")?.as_u64()?;
            let name = song.get("name")?.as_str()?;
            let cand_artist = song
                .get("artists")
                .and_then(|v| v.as_array())
                .map(|arr| {
                    arr.iter()
                        .filter_map(|a| a.get("name").and_then(|n| n.as_str()))
                        .collect::<Vec<_>>()
                        .join(", ")
                })
                .unwrap_or_default();
            let dur_s = song
                .get("duration")
                .and_then(|v| v.as_u64())
                .map(|ms| ms / 1000)
                .filter(|&s| s > 0);
            if !lyrics_candidate_matches(title, artist, duration_secs, name, &cand_artist, dur_s) {
                return None;
            }
            let diff = match (duration_secs, dur_s) {
                (Some(a), Some(b)) => a.abs_diff(b),
                _ => 0,
            };
            Some((diff, id))
        })
        .collect();
    matched_ids.sort_by_key(|(diff, _)| *diff);

    for (_, id) in matched_ids.into_iter().take(3) {
        let id_str = id.to_string();
        let Ok(resp) = http
            .get("https://music.163.com/api/song/lyric/v1")
            .query(&[
                ("id", id_str.as_str()),
                ("cp", "false"),
                ("lv", "0"),
                ("tv", "0"),
                ("rv", "0"),
                ("kv", "0"),
                ("yv", "0"),
                ("ytv", "0"),
                ("yrv", "0"),
            ])
            .header("User-Agent", SONATA_LYRICS_UA)
            .header("Referer", "https://music.163.com")
            .timeout(Duration::from_secs(4))
            .send()
            .await
        else {
            continue;
        };
        if !resp.status().is_success() {
            continue;
        }
        let Ok(sheet) = crate::providers::read_response_json_limited::<Value>(
            resp,
            MAX_LYRICS_JSON_BYTES,
            "netease",
        )
        .await
        else {
            continue;
        };
        if let Some(yrc) = sheet.pointer("/yrc/lyric").and_then(|v| v.as_str()) {
            let parsed = parse_netease_yrc(yrc);
            if !parsed.is_empty() {
                return Some(parsed);
            }
        }
        if let Some(lrc_raw) = sheet.pointer("/lrc/lyric").and_then(|v| v.as_str()) {
            let parsed = parse_lrc(lrc_raw);
            if !parsed.is_empty() {
                return Some(parsed);
            }
        }
    }
    None
}

/// Parses NetEase YRC (`[start_ms,dur_ms](word_start_ms,word_dur_ms,0)word`) text.
pub fn parse_netease_yrc(yrc: &str) -> Vec<LyricLine> {
    let mut lines = Vec::new();
    for raw in yrc.lines() {
        let trimmed = raw.trim();
        if trimmed.is_empty() || trimmed.starts_with('{') {
            continue;
        }
        let Some(rest) = trimmed.strip_prefix('[') else {
            continue;
        };
        let Some((header, body)) = rest.split_once(']') else {
            continue;
        };
        let Some((start_str, _dur_str)) = header.split_once(',') else {
            continue;
        };
        let Ok(line_start_ms) = start_str.trim().parse::<u64>() else {
            continue;
        };
        let line_start_secs = line_start_ms as f64 / 1000.0;

        let mut words: Vec<LyricWord> = Vec::new();
        let mut plain = String::new();
        let mut cursor = body;
        let mut separated = true;

        while let Some(open) = cursor.find('(') {
            let prefix = &cursor[..open];
            if !prefix.is_empty() {
                plain.push_str(prefix);
                if !words.is_empty() && !prefix.trim().is_empty() {
                    let fallback_start = words
                        .last()
                        .and_then(|w| w.end_secs)
                        .unwrap_or(line_start_secs);
                    push_timed_token(&mut words, fallback_start, None, prefix, &mut separated);
                } else if prefix.ends_with(char::is_whitespace) {
                    separated = true;
                }
            }
            let tail = &cursor[open + 1..];
            let Some(shut) = tail.find(')') else {
                break;
            };
            let stamp_str = &tail[..shut];
            let after_paren = &tail[shut + 1..];

            let mut parts = stamp_str.split(',');
            let parsed_stamp = match (
                parts.next().and_then(|s| s.trim().parse::<u64>().ok()),
                parts.next().and_then(|s| s.trim().parse::<u64>().ok()),
                parts.next(),
            ) {
                (Some(ws), Some(wd), Some(_)) => Some((ws, wd)),
                _ => None,
            };

            if let Some((w_start_ms, w_dur_ms)) = parsed_stamp {
                let token_end = after_paren.find('(').unwrap_or(after_paren.len());
                let token = &after_paren[..token_end];
                cursor = &after_paren[token_end..];
                plain.push_str(token);
                let w_start = w_start_ms as f64 / 1000.0;
                let w_end = w_start_ms.saturating_add(w_dur_ms) as f64 / 1000.0;
                push_timed_token(&mut words, w_start, Some(w_end), token, &mut separated);
            } else {
                // Non-timestamp parenthetical text stays part of the lyrics.
                let paren_text = &cursor[open..open + shut + 2];
                plain.push_str(paren_text);
                if !words.is_empty() {
                    let fallback_start = words
                        .last()
                        .and_then(|w| w.end_secs)
                        .unwrap_or(line_start_secs);
                    push_timed_token(&mut words, fallback_start, None, paren_text, &mut separated);
                }
                cursor = after_paren;
            }
        }
        if !cursor.is_empty() {
            plain.push_str(cursor);
            if !words.is_empty() && !cursor.trim().is_empty() {
                let fallback_start = words
                    .last()
                    .and_then(|w| w.end_secs)
                    .unwrap_or(line_start_secs);
                push_timed_token(&mut words, fallback_start, None, cursor, &mut separated);
            }
        }

        let clean_text = plain.split_whitespace().collect::<Vec<_>>().join(" ");
        if clean_text.is_empty() {
            continue;
        }
        lines.push(LyricLine {
            time_secs: line_start_secs,
            text: clean_text,
            words,
            voice: LyricVoice::Lead,
        });
    }
    lines.sort_by(|a, b| a.time_secs.total_cmp(&b.time_secs));
    lines
}

/// Fetches synced LRC lyrics from QQ Music's public search and lyric endpoints.
pub async fn fetch_qqmusic_synced(
    http: &Client,
    title: &str,
    artist: &str,
    duration_secs: Option<u64>,
) -> Option<Vec<LyricLine>> {
    let query = if artist.trim().is_empty() || artist == "Unknown Artist" {
        title.trim().to_string()
    } else {
        format!("{} {}", title.trim(), artist.trim())
    };
    if query.is_empty() {
        return None;
    }

    let search_resp = http
        .get("https://c.y.qq.com/soso/fcgi-bin/client_search_cp")
        .query(&[("w", query.as_str()), ("format", "json"), ("n", "5")])
        .header("User-Agent", SONATA_LYRICS_UA)
        .header("Referer", "https://y.qq.com/")
        .timeout(Duration::from_secs(4))
        .send()
        .await
        .ok()?;
    let search: Value =
        crate::providers::read_response_json_limited(search_resp, MAX_LYRICS_JSON_BYTES, "qqmusic")
            .await
            .ok()?;

    let list = search.pointer("/data/song/list")?.as_array()?;
    let mut mids: Vec<(u64, String)> = list
        .iter()
        .filter_map(|song| {
            let songmid = song.get("songmid")?.as_str()?.trim();
            if songmid.is_empty() {
                return None;
            }
            let cand_title = song.get("songname").and_then(|v| v.as_str()).unwrap_or("");
            let cand_artist = song
                .get("singer")
                .and_then(|v| v.as_array())
                .map(|arr| {
                    arr.iter()
                        .filter_map(|s| s.get("name").and_then(|n| n.as_str()))
                        .collect::<Vec<_>>()
                        .join(", ")
                })
                .unwrap_or_default();
            let cand_dur = song
                .get("interval")
                .and_then(|v| v.as_u64())
                .filter(|&d| d > 0);
            if !lyrics_candidate_matches(
                title,
                artist,
                duration_secs,
                cand_title,
                &cand_artist,
                cand_dur,
            ) {
                return None;
            }
            let diff = match (duration_secs, cand_dur) {
                (Some(a), Some(b)) => a.abs_diff(b),
                _ => 0,
            };
            Some((diff, songmid.to_string()))
        })
        .collect();
    mids.sort_by_key(|(diff, _)| *diff);

    for (_, songmid) in mids.into_iter().take(3) {
        let Ok(resp) = http
            .get("https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg")
            .query(&[
                ("songmid", songmid.as_str()),
                ("format", "json"),
                ("nobase64", "0"),
            ])
            .header("User-Agent", SONATA_LYRICS_UA)
            .header("Referer", "https://y.qq.com/")
            .timeout(Duration::from_secs(4))
            .send()
            .await
        else {
            continue;
        };
        if !resp.status().is_success() {
            continue;
        }
        let Ok(payload) = crate::providers::read_response_json_limited::<Value>(
            resp,
            MAX_LYRICS_JSON_BYTES,
            "qqmusic",
        )
        .await
        else {
            continue;
        };
        if let Some(b64) = payload.get("lyric").and_then(|v| v.as_str()) {
            let parsed = decode_qqmusic_lyric(b64);
            if !parsed.is_empty() {
                return Some(parsed);
            }
        }
    }
    None
}

/// Decodes a base64-encoded QQ Music LRC payload into `LyricLine`s.
pub fn decode_qqmusic_lyric(b64: &str) -> Vec<LyricLine> {
    let Ok(bytes) = base64::engine::general_purpose::STANDARD.decode(b64.trim()) else {
        return Vec::new();
    };
    let Ok(text) = String::from_utf8(bytes) else {
        return Vec::new();
    };
    parse_lrc(&text)
}

async fn search_kugou_candidate(
    http: &Client,
    hash: Option<&str>,
    keyword: Option<&str>,
    req_title: &str,
    req_artist: &str,
    duration_secs: Option<u64>,
) -> Option<(String, String)> {
    let mut req = http.get("https://lyrics.kugou.com/search").query(&[
        ("ver", "1"),
        ("man", "yes"),
        ("client", "pc"),
    ]);
    if let Some(h) = hash {
        req = req.query(&[("hash", h)]);
    } else if let Some(kw) = keyword {
        req = req.query(&[("keyword", kw)]);
        if let Some(dur) = duration_secs {
            req = req.query(&[("duration", (dur * 1000).to_string().as_str())]);
        }
    }
    let search_resp = req.timeout(Duration::from_secs(4)).send().await.ok()?;
    let val: Value =
        crate::providers::read_response_json_limited(search_resp, MAX_LYRICS_JSON_BYTES, "kugou")
            .await
            .ok()?;
    let candidates = val.get("candidates")?.as_array()?;
    pick_matching_kugou_candidate(candidates, req_title, req_artist, duration_secs)
}

fn pick_matching_kugou_candidate(
    candidates: &[Value],
    req_title: &str,
    req_artist: &str,
    duration_secs: Option<u64>,
) -> Option<(String, String)> {
    let mut best: Option<(u64, String, String)> = None;
    for item in candidates {
        let song = item.get("song").and_then(|v| v.as_str()).unwrap_or("");
        let singer = item.get("singer").and_then(|v| v.as_str()).unwrap_or("");
        let cand_dur_secs = item
            .get("duration")
            .and_then(|v| v.as_u64())
            .map(|ms| ms / 1000)
            .filter(|&s| s > 0);
        if !lyrics_candidate_matches(
            req_title,
            req_artist,
            duration_secs,
            song,
            singer,
            cand_dur_secs,
        ) {
            continue;
        }
        let Some(id) = item.get("id").and_then(|v| v.as_str()) else {
            continue;
        };
        let Some(key) = item.get("accesskey").and_then(|v| v.as_str()) else {
            continue;
        };
        let diff = match (duration_secs, cand_dur_secs) {
            (Some(t), Some(c)) => t.abs_diff(c),
            (Some(_), None) => 50,
            _ => 0,
        };
        if best
            .as_ref()
            .is_none_or(|(best_diff, _, _)| diff < *best_diff)
        {
            best = Some((diff, id.to_string(), key.to_string()));
        }
    }
    best.map(|(_, id, key)| (id, key))
}

fn is_allowed_genius_url(raw: &str) -> bool {
    let Ok(url) = reqwest::Url::parse(raw.trim()) else {
        return false;
    };
    if url.scheme() != "https" || !url.username().is_empty() || url.password().is_some() {
        return false;
    }
    let Some(host) = url.host_str() else {
        return false;
    };
    let host_lower = host.trim_end_matches('.').to_ascii_lowercase();
    host_lower == "genius.com" || host_lower.ends_with(".genius.com")
}

fn genius_http_client() -> &'static Client {
    static CLIENT: OnceLock<Client> = OnceLock::new();
    CLIENT.get_or_init(|| {
        crate::providers::http_client_builder()
            .redirect(reqwest::redirect::Policy::custom(|attempt| {
                if attempt.previous().len() >= 5 || !is_allowed_genius_url(attempt.url().as_str()) {
                    attempt.stop()
                } else {
                    attempt.follow()
                }
            }))
            .timeout(Duration::from_secs(8))
            .connect_timeout(Duration::from_secs(5))
            .build()
            .unwrap_or_else(|_| {
                crate::providers::http_client_builder()
                    .build()
                    .expect("genius http client")
            })
    })
}

/// Scrape plain lyrics from Genius after validating title and artist matches.
pub async fn fetch_genius_lyrics(_http: &Client, title: &str, artist: &str) -> Option<Vec<String>> {
    let client = genius_http_client();
    let query = if artist.is_empty() || artist == "Unknown Artist" {
        title.to_string()
    } else {
        format!("{artist} {title}")
    };

    let search_resp = client
        .get("https://genius.com/api/search/multi")
        .query(&[("q", query.as_str())])
        .header("User-Agent", SONATA_LYRICS_UA)
        .timeout(Duration::from_secs(5))
        .send()
        .await
        .ok()?;
    if !search_resp.status().is_success() || !is_allowed_genius_url(search_resp.url().as_str()) {
        return None;
    }
    let search_raw = crate::providers::read_response_text_limited(
        search_resp,
        MAX_GENIUS_SEARCH_BYTES,
        "genius",
    )
    .await
    .ok()?;
    let search: Value = serde_json::from_str(&search_raw).ok()?;

    let sections = search.pointer("/response/sections")?.as_array()?;
    let mut song_url: Option<String> = None;
    for sec in sections {
        let is_song = sec.get("type").and_then(|v| v.as_str()) == Some("song");
        if !is_song {
            continue;
        }
        if let Some(hits) = sec.get("hits").and_then(|v| v.as_array()) {
            for hit in hits {
                let Some(res) = hit.get("result") else {
                    continue;
                };
                let hit_title = res.get("title").and_then(|v| v.as_str()).unwrap_or("");
                let hit_artist = res
                    .get("artist_names")
                    .and_then(|v| v.as_str())
                    .unwrap_or("");
                if lyrics_candidate_matches(title, artist, None, hit_title, hit_artist, None) {
                    song_url = res
                        .get("url")
                        .and_then(|v| v.as_str())
                        .filter(|u| is_allowed_genius_url(u))
                        .map(str::to_string);
                    if song_url.is_some() {
                        break;
                    }
                }
            }
        }
    }

    let url = song_url.filter(|u| is_allowed_genius_url(u))?;
    let resp = client
        .get(&url)
        .header("User-Agent", SONATA_LYRICS_UA)
        .timeout(Duration::from_secs(6))
        .send()
        .await
        .ok()?;
    if !resp.status().is_success() || !is_allowed_genius_url(resp.url().as_str()) {
        return None;
    }
    let html = crate::providers::read_response_text_limited(resp, MAX_GENIUS_HTML_BYTES, "genius")
        .await
        .ok()?;

    extract_genius_lyrics_from_html(&html)
}

pub fn extract_genius_lyrics_from_html(html: &str) -> Option<Vec<String>> {
    static RE_HEADER: OnceLock<Regex> = OnceLock::new();
    static RE_BR: OnceLock<Regex> = OnceLock::new();
    static RE_TAG: OnceLock<Regex> = OnceLock::new();
    static RE_EMBED: OnceLock<Regex> = OnceLock::new();
    static RE_LIKE: OnceLock<Regex> = OnceLock::new();

    let re_header = RE_HEADER.get_or_init(|| {
        Regex::new(
            r#"(?is)<div[^>]*class="[^"]*LyricsHeader__Container[^"]*"[^>]*>.*?</div>\s*</div>"#,
        )
        .unwrap()
    });
    let re_br = RE_BR.get_or_init(|| Regex::new(r"(?i)<br\s*/?>|</p>").unwrap());
    let re_tag = RE_TAG.get_or_init(|| Regex::new(r"(?s)<[^>]+>").unwrap());
    let re_embed = RE_EMBED.get_or_init(|| Regex::new(r"(?i)\d*Embed\s*$").unwrap());
    let re_like = RE_LIKE.get_or_init(|| Regex::new(r"(?i)\d*You might also like").unwrap());

    let marker = "data-lyrics-container=\"true\"";
    let mut chunks = Vec::new();
    let mut cursor = 0;

    while let Some(pos) = html[cursor..].find(marker) {
        let abs = cursor + pos;
        let Some(tag_end) = html[abs..].find('>') else {
            break;
        };
        let content_start = abs + tag_end + 1;
        let mut depth = 1usize;
        let mut i = content_start;
        let bytes = html.as_bytes();

        while i < bytes.len() && depth > 0 {
            if html[i..].starts_with("<div") {
                depth += 1;
                i += 4;
            } else if html[i..].starts_with("</div>") {
                depth -= 1;
                if depth == 0 {
                    chunks.push(&html[content_start..i]);
                    cursor = i + 6;
                    break;
                }
                i += 6;
            } else {
                i += html[i..].chars().next().map_or(1, char::len_utf8);
            }
        }
        if depth != 0 {
            break;
        }
    }

    if chunks.is_empty() {
        return None;
    }

    let combined = chunks.join("\n");
    let no_header = re_header.replace_all(&combined, "");
    let with_newlines = re_br.replace_all(&no_header, "\n");
    let stripped = re_tag.replace_all(&with_newlines, "");
    let decoded = decode_html_entities(&stripped);
    let no_like = re_like.replace_all(&decoded, "");

    let mut lines: Vec<String> = Vec::new();
    for raw in no_like.lines() {
        let line = re_embed.replace_all(raw.trim(), "").trim().to_string();
        if line.ends_with("Contributors")
            || line.contains("ContributorsTranslations")
            || line.starts_with("Translations")
        {
            continue;
        }
        if line.is_empty() {
            if lines.last().is_some_and(|l| !l.is_empty()) {
                lines.push(String::new());
            }
        } else {
            lines.push(line);
        }
    }
    while lines.last().is_some_and(|l| l.is_empty()) {
        lines.pop();
    }

    if lines.is_empty() {
        None
    } else {
        Some(lines)
    }
}

fn decode_html_entities(s: &str) -> String {
    s.replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&#x27;", "'")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&nbsp;", " ")
        .replace('\u{00a0}', " ")
        .replace(['\u{200b}', '\u{feff}'], "")
}

#[derive(Deserialize)]
struct LrcCxItem {
    #[serde(default)]
    title: Option<String>,
    #[serde(default)]
    artist: Option<String>,
    #[serde(default)]
    duration: Option<f64>,
    #[serde(default)]
    lrc_ttml: Option<String>,
    #[serde(default)]
    lrc: Option<String>,
    #[serde(default)]
    lyrics: Option<String>,
}

fn parse_lrccx_candidates(
    items: Vec<LrcCxItem>,
    wanted_title: &str,
    wanted_artist: &str,
    duration_secs: Option<u64>,
) -> Option<Vec<LyricLine>> {
    let mut best: Option<(u8, u64, Vec<LyricLine>)> = None;
    for item in items {
        let cand_title = item.title.as_deref().unwrap_or_default().trim();
        let cand_artist = item.artist.as_deref().unwrap_or_default().trim();
        let cand_dur = item
            .duration
            .filter(|&d| d.is_finite() && d > 0.0)
            .map(|d| d.round() as u64);
        if (!cand_title.is_empty() || !cand_artist.is_empty())
            && !lyrics_candidate_matches(
                wanted_title,
                wanted_artist,
                duration_secs,
                if cand_title.is_empty() {
                    wanted_title
                } else {
                    cand_title
                },
                if cand_artist.is_empty() {
                    wanted_artist
                } else {
                    cand_artist
                },
                cand_dur,
            )
        {
            continue;
        }
        let dur_diff = match (duration_secs, cand_dur) {
            (Some(target), Some(c)) => target.abs_diff(c),
            (Some(_), None) => 30,
            _ => 0,
        };
        let parsed = item
            .lrc_ttml
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .and_then(ttml::parse_ttml)
            .filter(|lines| crate::lyrics::has_advancing_timestamps(lines))
            .or_else(|| {
                let raw_lrc = item
                    .lrc
                    .as_deref()
                    .or(item.lyrics.as_deref())
                    .map(str::trim)
                    .filter(|s| !s.is_empty())?;
                let lines = parse_lrc(raw_lrc);
                crate::lyrics::has_advancing_timestamps(&lines).then_some(lines)
            });
        let Some(lines) = parsed else {
            continue;
        };
        let has_words = lines.iter().any(|l| !l.words.is_empty());
        let rank = u8::from(!has_words);
        let replace = best
            .as_ref()
            .is_none_or(|(best_rank, best_diff, _)| (rank, dur_diff) < (*best_rank, *best_diff));
        if replace {
            best = Some((rank, dur_diff, lines));
        }
    }
    best.map(|(_, _, lines)| lines)
}

/// Fetches word-synced Apple TTML or line-synced LRC lyrics from LrcAPI (`api.lrc.cx/jsonapi`).
pub async fn fetch_lrccx_synced(
    http: &Client,
    title: &str,
    artist: &str,
    album: &str,
    duration_secs: Option<u64>,
) -> Option<Vec<LyricLine>> {
    let clean_title = title.trim();
    if clean_title.is_empty() {
        return None;
    }
    let clean_artist = artist.trim();
    let mut params = vec![("title", clean_title)];
    if !clean_artist.is_empty() && !clean_artist.eq_ignore_ascii_case("unknown artist") {
        params.push(("artist", clean_artist));
    }
    if !album.trim().is_empty() {
        params.push(("album", album.trim()));
    }
    let resp = http
        .get("https://api.lrc.cx/jsonapi")
        .query(&params)
        .header("User-Agent", SONATA_LYRICS_UA)
        .timeout(Duration::from_millis(1800))
        .send()
        .await
        .ok()?;
    if !resp.status().is_success() {
        return None;
    }
    let items: Vec<LrcCxItem> =
        crate::providers::read_response_json_limited(resp, MAX_LYRICS_JSON_BYTES, "lrc.cx")
            .await
            .ok()?;
    parse_lrccx_candidates(items, clean_title, clean_artist, duration_secs)
}

#[derive(Deserialize)]
struct MegalobizSearchResponse {
    #[serde(default)]
    results: Vec<MegalobizSearchHit>,
}

#[derive(Deserialize)]
struct MegalobizSearchHit {
    #[serde(default)]
    id: Option<u64>,
    #[serde(default)]
    title: Option<String>,
    #[serde(default)]
    artist: Option<String>,
    #[serde(default)]
    duration: Option<f64>,
    #[serde(default)]
    duration_diff: Option<f64>,
    #[serde(default)]
    sync: Option<String>,
    #[serde(default)]
    score: Option<f64>,
    #[serde(default)]
    lrc_url: Option<String>,
}

fn is_allowed_megalobiz_url(raw: &str) -> bool {
    let Ok(url) = reqwest::Url::parse(raw.trim()) else {
        return false;
    };
    if url.scheme() != "https" || !url.username().is_empty() || url.password().is_some() {
        return false;
    }
    let Some(host) = url.host_str() else {
        return false;
    };
    host.trim_end_matches('.')
        .eq_ignore_ascii_case("api.megalobiz.com")
        && url.path().starts_with("/api/public/v1/lrc/")
}

fn pick_megalobiz_lrc_url(
    hits: Vec<MegalobizSearchHit>,
    wanted_title: &str,
    wanted_artist: &str,
    duration_secs: Option<u64>,
) -> Option<String> {
    let mut best: Option<(u8, u64, i64, String)> = None;
    for hit in hits {
        let cand_title = hit.title.as_deref().unwrap_or_default().trim();
        let cand_artist = hit.artist.as_deref().unwrap_or_default().trim();
        let cand_dur = hit
            .duration
            .filter(|&d| d.is_finite() && d > 0.0)
            .map(|d| d.round() as u64);
        if !lyrics_candidate_matches(
            wanted_title,
            wanted_artist,
            duration_secs,
            cand_title,
            cand_artist,
            cand_dur,
        ) {
            continue;
        }
        let url = hit
            .lrc_url
            .filter(|u| is_allowed_megalobiz_url(u))
            .or_else(|| {
                hit.id.map(|id| {
                    format!("https://api.megalobiz.com/api/public/v1/lrc/{id}?format=lrc")
                })
            })?;
        if !is_allowed_megalobiz_url(&url) {
            continue;
        }
        let sync_rank = u8::from(
            !hit.sync
                .as_deref()
                .is_some_and(|s| s.eq_ignore_ascii_case("manual")),
        );
        let dur_diff_cs = hit
            .duration_diff
            .filter(|&d| d.is_finite() && d >= 0.0)
            .map(|d| (d * 100.0).round() as u64)
            .unwrap_or_else(|| match (duration_secs, cand_dur) {
                (Some(t), Some(c)) => t.abs_diff(c) * 100,
                (Some(_), None) => 3000,
                _ => 0,
            });
        let neg_score = -(hit
            .score
            .filter(|&s| s.is_finite())
            .map(|s| (s * 1000.0).round() as i64)
            .unwrap_or(0));
        let key = (sync_rank, dur_diff_cs, neg_score);
        let replace = best
            .as_ref()
            .is_none_or(|(sr, dd, ns, _)| key < (*sr, *dd, *ns));
        if replace {
            best = Some((sync_rank, dur_diff_cs, neg_score, url));
        }
    }
    best.map(|(_, _, _, url)| url)
}

/// Fetches community-synced LRC lyrics from Megalobiz's free public v1 API.
pub async fn fetch_megalobiz_synced(
    http: &Client,
    title: &str,
    artist: &str,
    duration_secs: Option<u64>,
) -> Option<Vec<LyricLine>> {
    let clean_title = title.trim();
    let clean_artist = artist.trim();
    if clean_title.is_empty()
        || clean_artist.is_empty()
        || clean_artist.eq_ignore_ascii_case("unknown artist")
    {
        return None;
    }
    let dur_str = duration_secs.filter(|&d| d > 0).map(|d| d.to_string());
    let mut params = vec![("title", clean_title), ("artist", clean_artist)];
    if let Some(d) = dur_str.as_deref() {
        params.push(("duration", d));
    }
    let resp = http
        .get("https://api.megalobiz.com/api/public/v1/search")
        .query(&params)
        .header("User-Agent", SONATA_LYRICS_UA)
        .timeout(Duration::from_millis(3500))
        .send()
        .await
        .ok()?;
    if !resp.status().is_success() {
        return None;
    }
    let payload: MegalobizSearchResponse =
        crate::providers::read_response_json_limited(resp, MAX_LYRICS_JSON_BYTES, "megalobiz")
            .await
            .ok()?;
    let lrc_url =
        pick_megalobiz_lrc_url(payload.results, clean_title, clean_artist, duration_secs)?;
    let lrc_resp = safe_ttml_client()
        .get(&lrc_url)
        .header("User-Agent", SONATA_LYRICS_UA)
        .timeout(Duration::from_millis(3500))
        .send()
        .await
        .ok()?;
    if !lrc_resp.status().is_success() {
        return None;
    }
    let lrc_text = crate::providers::read_response_text_limited(
        lrc_resp,
        MAX_TTML_RESPONSE_BYTES,
        "megalobiz",
    )
    .await
    .ok()?;
    let lines = parse_lrc(&lrc_text);
    crate::lyrics::has_advancing_timestamps(&lines).then_some(lines)
}

#[derive(Deserialize)]
struct LyricsOvhResponse {
    #[serde(default)]
    lyrics: Option<String>,
}

fn parse_lyricsovh_payload(payload: LyricsOvhResponse) -> Option<Vec<String>> {
    let raw = payload.lyrics?;
    let mut lines: Vec<String> = Vec::new();
    for (idx, line) in raw.replace("\r\n", "\n").lines().enumerate() {
        let trimmed = line.trim();
        if idx == 0
            && trimmed
                .to_ascii_lowercase()
                .starts_with("paroles de la chanson ")
        {
            continue;
        }
        if !trimmed.is_empty() {
            lines.push(trimmed.to_string());
        }
    }
    (!lines.is_empty()).then_some(lines)
}

/// Fetches plain lyrics from the keyless public `lyrics.ovh` REST API.
pub async fn fetch_lyricsovh_plain(
    http: &Client,
    title: &str,
    artist: &str,
) -> Option<Vec<String>> {
    let clean_title = title.trim();
    let clean_artist = artist.trim();
    if clean_title.is_empty()
        || clean_artist.is_empty()
        || clean_artist.eq_ignore_ascii_case("unknown artist")
    {
        return None;
    }
    let mut url = reqwest::Url::parse("https://api.lyrics.ovh/v1").ok()?;
    url.path_segments_mut()
        .ok()?
        .push(clean_artist)
        .push(clean_title);
    let resp = http
        .get(url)
        .header("User-Agent", SONATA_LYRICS_UA)
        .timeout(Duration::from_millis(3500))
        .send()
        .await
        .ok()?;
    if !resp.status().is_success() {
        return None;
    }
    let payload: LyricsOvhResponse =
        crate::providers::read_response_json_limited(resp, MAX_LYRICS_JSON_BYTES, "lyrics.ovh")
            .await
            .ok()?;
    parse_lyricsovh_payload(payload)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn extracts_nested_genius_lyrics_html() {
        let html = r#"
            <html><body>
            <div data-lyrics-container="true">
                <div class="LyricsHeader__Container"><div><span>3 Contributors</span></div></div>
                [Verse 1]<br/>Line one &amp; two<br/>Line three&#x27;s test
            </div>
            <div data-lyrics-container="true">
                [Chorus]<br/>Chorus line12Embed
            </div>
            </body></html>
        "#;
        let lines = extract_genius_lyrics_from_html(html).expect("valid genius html");
        assert_eq!(
            lines,
            vec![
                "[Verse 1]",
                "Line one & two",
                "Line three's test",
                "",
                "[Chorus]",
                "Chorus line",
            ]
        );
    }

    #[test]
    fn rejects_missing_and_unclosed_genius_lyrics_containers() {
        assert_eq!(extract_genius_lyrics_from_html("<html></html>"), None);
        assert_eq!(
            extract_genius_lyrics_from_html(r#"<div data-lyrics-container="true"><div>unfinished"#),
            None
        );
    }

    #[test]
    fn rejects_mismatched_kugou_candidates() {
        use serde_json::json;
        let candidates = vec![
            json!({
                "id": "1",
                "accesskey": "k1",
                "song": "Totally Different Song",
                "singer": "Someone Else",
                "duration": 166000
            }),
            json!({
                "id": "2",
                "accesskey": "k2",
                "song": "Black",
                "singer": "GAZIROVKA",
                "duration": 166000
            }),
        ];
        assert_eq!(
            pick_matching_kugou_candidate(&candidates, "Black", "GAZIROVKA", Some(166)),
            Some(("2".to_string(), "k2".to_string()))
        );
        assert_eq!(
            pick_matching_kugou_candidate(&candidates[..1], "Black", "GAZIROVKA", Some(166)),
            None
        );
    }

    #[test]
    fn decodes_and_parses_kugou_krc_word_timings() {
        use flate2::write::ZlibEncoder;
        use flate2::Compression;
        use std::io::Write;

        let raw_krc = "[ti:Demo]\n[1000,2000]<0,400,0>Hel<400,400,0>lo <800,600,0>world\n";
        let mut encoder = ZlibEncoder::new(Vec::new(), Compression::default());
        encoder.write_all(raw_krc.as_bytes()).unwrap();
        let compressed = encoder.finish().unwrap();

        let mut payload = b"krc1".to_vec();
        payload.extend(
            compressed
                .iter()
                .enumerate()
                .map(|(i, b)| b ^ KRC_CIPHER[i % KRC_CIPHER.len()]),
        );
        let encoded = base64::engine::general_purpose::STANDARD.encode(payload);

        let decoded = decode_krc(&encoded).expect("valid krc payload");
        let lines = parse_krc(&decoded);
        assert_eq!(lines.len(), 1);
        assert!((lines[0].time_secs - 1.0).abs() < 0.001);
        assert_eq!(lines[0].text, "Hello world");
        assert_eq!(lines[0].words.len(), 2);
        assert_eq!(lines[0].words[0].text, "Hello");
        assert!((lines[0].words[0].start_secs - 1.0).abs() < 0.001);
        assert!((lines[0].words[0].end_secs.unwrap() - 1.8).abs() < 0.001);
        assert_eq!(lines[0].words[1].text, "world");
        assert!((lines[0].words[1].start_secs - 1.8).abs() < 0.001);
        assert!((lines[0].words[1].end_secs.unwrap() - 2.4).abs() < 0.001);
    }

    #[test]
    fn parses_netease_yrc_word_timings() {
        let sample = "{\"c\":[{\"tx\":\"作词: Test\"}]}\n\
                      [12000,3200](12000,500,0)Never (12500,700,0)gonna (13200,900,0)stop\n";
        let lines = parse_netease_yrc(sample);
        assert_eq!(lines.len(), 1);
        assert!((lines[0].time_secs - 12.0).abs() < 0.001);
        assert_eq!(lines[0].text, "Never gonna stop");
        assert_eq!(lines[0].words.len(), 3);
        assert_eq!(lines[0].words[0].text, "Never");
        assert!((lines[0].words[0].start_secs - 12.0).abs() < 0.001);
        assert!((lines[0].words[0].end_secs.unwrap() - 12.5).abs() < 0.001);
        assert_eq!(lines[0].words[2].text, "stop");
        assert!((lines[0].words[2].start_secs - 13.2).abs() < 0.001);
        assert!((lines[0].words[2].end_secs.unwrap() - 14.1).abs() < 0.001);
    }

    #[test]
    fn decodes_base64_qqmusic_lrc_payload() {
        let lrc = "[00:05.00]First QQ line\n[00:10.50]Second QQ line\n";
        let encoded = base64::engine::general_purpose::STANDARD.encode(lrc.as_bytes());
        let parsed = decode_qqmusic_lyric(&encoded);
        assert_eq!(parsed.len(), 2);
        assert_eq!(parsed[0].text, "First QQ line");
        assert!((parsed[1].time_secs - 10.5).abs() < 0.001);
    }

    #[test]
    fn preserves_non_timestamp_parentheticals_and_saturates_yrc_and_krc_timestamps() {
        let yrc = "[1000,3000](1000,500,0)Hello (yeah) (1500,500,0)world\n\
                   [4000,2000](Ad-lib) (4000,500,0)Start\n\
                   [5000,1000](18446744073709551610,100,0)Max\n";
        let yrc_lines = parse_netease_yrc(yrc);
        assert_eq!(yrc_lines.len(), 3);
        assert_eq!(yrc_lines[0].text, "Hello (yeah) world");
        assert_eq!(
            yrc_lines[0]
                .words
                .iter()
                .map(|w| w.text.as_str())
                .collect::<Vec<_>>(),
            vec!["Hello", "(yeah)", "world"]
        );
        assert_eq!(yrc_lines[1].text, "(Ad-lib) Start");
        assert_eq!(yrc_lines[2].text, "Max");

        let krc = "[18446744073709551610,100]<10,20,0>Safe\n";
        let krc_lines = parse_krc(krc);
        assert_eq!(krc_lines.len(), 1);
        assert_eq!(krc_lines[0].text, "Safe");
    }

    #[test]
    fn resets_current_end_in_merge_lyricsplus_syllables_and_saturates_duration() {
        let syllables = vec![
            LyricsPlusSyllable {
                time: Some(4000),
                duration: Some(1000),
                text: Some("First ".to_string()),
            },
            LyricsPlusSyllable {
                time: Some(2000),
                duration: Some(500),
                text: Some("Second ".to_string()),
            },
            LyricsPlusSyllable {
                time: Some(u64::MAX - 10),
                duration: Some(500),
                text: Some("Max".to_string()),
            },
        ];
        let words = merge_lyricsplus_syllables(&syllables);
        assert_eq!(words.len(), 3);
        assert!((words[0].end_secs.unwrap() - 5.0).abs() < 0.001);
        assert!((words[1].end_secs.unwrap() - 2.5).abs() < 0.001);
        assert_eq!(words[2].text, "Max");
    }

    #[test]
    fn rejects_oversized_krc_decompression_payload() {
        use flate2::write::ZlibEncoder;
        use flate2::Compression;
        use std::io::Write;

        let oversized = vec![b'A'; (MAX_KRC_BYTES as usize) + 64];
        let mut encoder = ZlibEncoder::new(Vec::new(), Compression::best());
        encoder.write_all(&oversized).unwrap();
        let compressed = encoder.finish().unwrap();

        let mut payload = b"krc1".to_vec();
        payload.extend(
            compressed
                .iter()
                .enumerate()
                .map(|(i, b)| b ^ KRC_CIPHER[i % KRC_CIPHER.len()]),
        );
        let encoded = base64::engine::general_purpose::STANDARD.encode(payload);
        assert!(decode_krc(&encoded).is_none());
    }

    #[test]
    fn validates_genius_lyrics_urls_strictly() {
        assert!(is_allowed_genius_url(
            "https://genius.com/Daft-punk-one-more-time-lyrics"
        ));
        assert!(is_allowed_genius_url(
            "https://www.genius.com/Some-song-lyrics"
        ));
        assert!(!is_allowed_genius_url(
            "http://genius.com/Daft-punk-one-more-time-lyrics"
        ));
        assert!(!is_allowed_genius_url("https://evilgenius.com/song-lyrics"));
        assert!(!is_allowed_genius_url(
            "https://genius.com.evil.example/song-lyrics"
        ));
        assert!(!is_allowed_genius_url("https://127.0.0.1/secret"));
        assert!(!is_allowed_genius_url("file:///etc/passwd"));
    }

    #[test]
    fn parse_krc_applies_offset_header_to_lines_and_words() {
        let krc = "[offset:1500]\n[10000,3000]<0,1000,0>Hel<1000,2000,0>lo\n";
        let lines = parse_krc(krc);
        assert_eq!(lines.len(), 1);
        assert!((lines[0].time_secs - 8.5).abs() < 0.01);
        assert!((lines[0].words[0].start_secs - 8.5).abs() < 0.01);
        assert!((lines[0].words[0].end_secs.unwrap() - 11.5).abs() < 0.01);
    }

    #[test]
    fn lyricsplus_rejects_static_type_and_guards_zero_syllable_start() {
        let static_resp = LyricsPlusResponse {
            kind: Some("Static".to_string()),
            metadata: None,
            lyrics: vec![
                LyricsPlusLine {
                    time: Some(0),
                    text: Some("Unsynced line 1".to_string()),
                    syllabus: Vec::new(),
                    element: None,
                },
                LyricsPlusLine {
                    time: Some(0),
                    text: Some("Unsynced line 2".to_string()),
                    syllabus: Vec::new(),
                    element: None,
                },
            ],
        };
        assert!(parse_lyricsplus_response(static_resp, "Song", "Artist", Some(180)).is_none());

        let zero_syllable_resp = LyricsPlusResponse {
            kind: Some("Word".to_string()),
            metadata: Some(LyricsPlusMetadata {
                title: Some("Song".to_string()),
                artist: Some("Artist".to_string()),
                duration: Some(serde_json::json!(180_000)),
                agents: HashMap::new(),
            }),
            lyrics: vec![
                LyricsPlusLine {
                    time: Some(10_000),
                    text: Some("First line".to_string()),
                    syllabus: Vec::new(),
                    element: None,
                },
                LyricsPlusLine {
                    time: Some(45_000),
                    text: None,
                    syllabus: vec![
                        LyricsPlusSyllable {
                            time: Some(0),
                            duration: Some(0),
                            text: Some("Broken ".to_string()),
                        },
                        LyricsPlusSyllable {
                            time: Some(45_500),
                            duration: Some(500),
                            text: Some("word".to_string()),
                        },
                    ],
                    element: None,
                },
            ],
        };
        let parsed = parse_lyricsplus_response(zero_syllable_resp, "Song", "Artist", Some(180))
            .expect("should keep valid synced response");
        assert_eq!(parsed.len(), 2);
        assert!(
            parsed[1].time_secs >= 45.0,
            "zero-timestamp syllable must not pull line to 0.0, got {}",
            parsed[1].time_secs
        );
    }

    #[test]
    fn parse_unison_payload_handles_ttml_enhanced_lrc_plain_and_matching() {
        let ttml_env: UnisonEnvelope = serde_json::from_value(serde_json::json!({
            "success": true,
            "data": {
                "videoId": "vid-1",
                "song": "Test Song",
                "artist": "Test Artist",
                "format": "ttml",
                "syncType": "richsync",
                "lyrics": "<tt xmlns=\"http://www.w3.org/ns/ttml\"><body><div><p begin=\"1.00\" end=\"3.00\"><span begin=\"1.00\" end=\"1.50\">Hello</span> <span begin=\"1.60\" end=\"2.50\">world</span></p><p begin=\"4.00\" end=\"6.00\"><span begin=\"4.00\" end=\"5.00\">Again</span></p></div></body></tt>"
            }
        }))
        .unwrap();
        let ttml_lines = parse_unison_payload(
            ttml_env,
            Some("vid-1"),
            "Test Song",
            "Test Artist",
            Some(180),
        )
        .expect("TTML unison should parse");
        assert_eq!(ttml_lines.len(), 2);
        assert_eq!(ttml_lines[0].words.len(), 2);

        let lrc_env: UnisonEnvelope = serde_json::from_value(serde_json::json!({
            "success": true,
            "data": {
                "song": "Test Song",
                "artist": "Test Artist",
                "format": "lrc",
                "syncType": "richsync",
                "lyrics": "[00:01.00] <00:01.00>Hello <00:01.50>world\n[00:04.00] <00:04.00>Again\n"
            }
        }))
        .unwrap();
        let lrc_lines = parse_unison_payload(lrc_env, None, "Test Song", "Test Artist", Some(180))
            .expect("Enhanced LRC unison should parse");
        assert_eq!(lrc_lines.len(), 2);
        assert_eq!(lrc_lines[0].words.len(), 2);

        let plain_env: UnisonEnvelope = serde_json::from_value(serde_json::json!({
            "success": true,
            "data": {
                "videoId": "vid-1",
                "format": "lrc",
                "syncType": "plain",
                "lyrics": "Just plain text\nSecond line"
            }
        }))
        .unwrap();
        assert!(
            parse_unison_payload(plain_env, Some("vid-1"), "Test Song", "Test Artist", None)
                .is_none()
        );

        let mismatch_env: UnisonEnvelope = serde_json::from_value(serde_json::json!({
            "success": true,
            "data": {
                "song": "Different Song",
                "artist": "Other Artist",
                "format": "lrc",
                "syncType": "linesync",
                "lyrics": "[00:01.00] Line one\n[00:05.00] Line two\n"
            }
        }))
        .unwrap();
        assert!(
            parse_unison_payload(mismatch_env, None, "Test Song", "Test Artist", None).is_none()
        );

        let vid_match_env: UnisonEnvelope = serde_json::from_value(serde_json::json!({
            "success": true,
            "data": {
                "videoId": "vid-exact-1",
                "song": "Different Title Override",
                "artist": "Other Artist",
                "format": "lrc",
                "syncType": "linesync",
                "lyrics": "[00:01.00] Line one\n[00:05.00] Line two\n"
            }
        }))
        .unwrap();
        assert!(parse_unison_payload(
            vid_match_env,
            Some("vid-exact-1"),
            "Test Song",
            "Test Artist",
            None
        )
        .is_some());
    }

    #[test]
    fn parse_lrcred_match_payload_supports_single_hit_and_hits_array() {
        let single = serde_json::json!({
            "isrc": "USRC17607839",
            "title": "Test Song",
            "artist": "Test Artist",
            "duration": 180.0
        });
        assert_eq!(parse_lrcred_match_payload(single).len(), 1);

        let wrapped = serde_json::json!({
            "hits": [
                {
                    "isrc": "USRC17607839",
                    "title": "Test Song",
                    "artist": "Test Artist",
                    "duration": 180.0
                }
            ]
        });
        assert_eq!(parse_lrcred_match_payload(wrapped).len(), 1);
    }

    #[test]
    fn allowed_genius_url_enforces_https_domain_and_no_userinfo() {
        assert!(is_allowed_genius_url(
            "https://genius.com/Test-artist-lyrics"
        ));
        assert!(is_allowed_genius_url("https://api.genius.com/songs/123"));
        assert!(!is_allowed_genius_url(
            "http://genius.com/Test-artist-lyrics"
        ));
        assert!(!is_allowed_genius_url(
            "https://genius.com.evil.com/Test-artist-lyrics"
        ));
        assert!(!is_allowed_genius_url(
            "https://user@genius.com/Test-artist-lyrics"
        ));
    }

    #[test]
    fn lrccx_prefers_word_synced_ttml_and_validates_metadata() {
        let items: Vec<LrcCxItem> = serde_json::from_value(serde_json::json!([
            {
                "title": "Wrong Song",
                "artist": "Other Artist",
                "duration": 200.0,
                "lrc": "[00:01.00] Wrong\n[00:05.00] Lyrics"
            },
            {
                "title": "Blinding Lights",
                "artist": "The Weeknd",
                "duration": 200.0,
                "lrc": "[00:27.39] I been tryna call\n[00:30.18] I've been on my own",
                "lrc_ttml": "<tt xmlns=\"http://www.w3.org/ns/ttml\"><body><div><p begin=\"27.39\" end=\"29.50\"><span begin=\"27.39\" end=\"27.80\">I</span> <span begin=\"27.80\" end=\"28.50\">been</span></p><p begin=\"30.18\" end=\"33.00\"><span begin=\"30.18\" end=\"31.00\">Alone</span></p></div></body></tt>"
            }
        ]))
        .unwrap();
        let parsed = parse_lrccx_candidates(items, "Blinding Lights", "The Weeknd", Some(200))
            .expect("matching LrcAPI TTML candidate");
        assert_eq!(parsed.len(), 2);
        assert_eq!(parsed[0].words.len(), 2);
        assert_eq!(parsed[0].text, "I been");
    }

    #[test]
    fn megalobiz_picks_manual_closest_duration_and_enforces_url_allowlist() {
        assert!(is_allowed_megalobiz_url(
            "https://api.megalobiz.com/api/public/v1/lrc/43850?format=lrc"
        ));
        assert!(!is_allowed_megalobiz_url(
            "https://evil.example/api/public/v1/lrc/43850?format=lrc"
        ));
        assert!(!is_allowed_megalobiz_url(
            "http://api.megalobiz.com/api/public/v1/lrc/43850?format=lrc"
        ));

        let resp: MegalobizSearchResponse = serde_json::from_value(serde_json::json!({
            "results": [
                {
                    "id": 100,
                    "title": "Bohemian Rhapsody",
                    "artist": "Queen",
                    "duration": 356.0,
                    "duration_diff": 1.0,
                    "sync": "auto",
                    "score": 1.0,
                    "lrc_url": "https://api.megalobiz.com/api/public/v1/lrc/100?format=lrc"
                },
                {
                    "id": 200,
                    "title": "Bohemian Rhapsody",
                    "artist": "Queen",
                    "duration": 354.9,
                    "duration_diff": 0.1,
                    "sync": "manual",
                    "score": 1.0,
                    "lrc_url": "https://api.megalobiz.com/api/public/v1/lrc/200?format=lrc"
                }
            ]
        }))
        .unwrap();
        let picked = pick_megalobiz_lrc_url(resp.results, "Bohemian Rhapsody", "Queen", Some(355));
        assert_eq!(
            picked.as_deref(),
            Some("https://api.megalobiz.com/api/public/v1/lrc/200?format=lrc")
        );
    }

    #[test]
    fn lyricsovh_strips_paroles_header_and_blank_lines() {
        let payload = LyricsOvhResponse {
            lyrics: Some(
                "Paroles de la chanson Bohemian Rhapsody par Queen\r\nIs this the real life?\r\n\r\nIs this just fantasy?"
                    .to_string(),
            ),
        };
        let lines = parse_lyricsovh_payload(payload).expect("valid plain lines");
        assert_eq!(
            lines,
            vec!["Is this the real life?", "Is this just fantasy?"]
        );
    }
}
