//! Translation layer between JS extension JSON outputs and Sonata domain models.

use crate::lyrics::{parse_lrc, ttml, LyricsState};
use crate::providers::hifi::ResolvedStream;
use crate::providers::{ProviderSource, Track};
use serde::{Deserialize, Serialize};
use serde_json::Value;

/// Prefix for track IDs originating from a user-installed extension (`ext:<ext_id>:<native_id>`).
pub const EXT_ID_PREFIX: &str = "ext:";

/// Parses an extension track ID (`ext:<ext_id>:<native_id>`) into `(&str, &str)`.
pub fn parse_extension_track_id(id: &str) -> Option<(&str, &str)> {
    let rest = id.strip_prefix(EXT_ID_PREFIX)?;
    let (ext_id, native_id) = rest.split_once(':')?;
    if ext_id.is_empty() || native_id.is_empty() {
        return None;
    }
    Some((ext_id, native_id))
}

/// Builds a canonical Sonata track ID for an extension item.
pub fn format_extension_track_id(ext_id: &str, native_id: &str) -> String {
    format!("{EXT_ID_PREFIX}{ext_id}:{native_id}")
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ExtensionSearchResult {
    pub extension_id: String,
    pub tracks: Vec<Track>,
    pub albums: Vec<ExtensionCollectionSummary>,
    pub artists: Vec<ExtensionArtistSummary>,
    pub playlists: Vec<ExtensionCollectionSummary>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ExtensionCollectionSummary {
    pub id: String,
    pub extension_id: String,
    pub name: String,
    pub artist: String,
    pub thumbnail_url: Option<String>,
    pub total_tracks: Option<usize>,
    pub release_date: Option<String>,
    pub kind: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ExtensionArtistSummary {
    pub id: String,
    pub extension_id: String,
    pub name: String,
    pub thumbnail_url: Option<String>,
    pub listeners: Option<u64>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ExtensionCollectionDetail {
    pub id: String,
    pub extension_id: String,
    pub name: String,
    pub artist: String,
    pub thumbnail_url: Option<String>,
    pub tracks: Vec<Track>,
    pub kind: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ExtensionArtistDetail {
    pub id: String,
    pub extension_id: String,
    pub name: String,
    pub thumbnail_url: Option<String>,
    pub top_tracks: Vec<Track>,
    pub albums: Vec<ExtensionCollectionSummary>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum ExtensionUrlMatch {
    Track(Track),
    Album(ExtensionCollectionDetail),
    Playlist(ExtensionCollectionDetail),
    Artist(ExtensionArtistDetail),
}

fn str_field(obj: &serde_json::Map<String, Value>, keys: &[&str]) -> Option<String> {
    for &k in keys {
        if let Some(v) = obj.get(k) {
            if let Some(s) = v.as_str() {
                let t = s.trim();
                if !t.is_empty() {
                    return Some(t.to_string());
                }
            } else if let Some(arr) = v.as_array() {
                let joined: Vec<String> = arr
                    .iter()
                    .filter_map(|item| {
                        item.as_str().map(str::to_string).or_else(|| {
                            item.get("name").and_then(Value::as_str).map(str::to_string)
                        })
                    })
                    .filter(|s| !s.trim().is_empty())
                    .collect();
                if !joined.is_empty() {
                    return Some(joined.join(", "));
                }
            } else if let Some(n) = v.as_i64() {
                return Some(n.to_string());
            } else if let Some(n) = v.as_u64() {
                return Some(n.to_string());
            }
        }
    }
    None
}

fn cover_field(obj: &serde_json::Map<String, Value>) -> Option<String> {
    for &k in &[
        "cover_url",
        "coverUrl",
        "cover",
        "image_url",
        "imageUrl",
        "thumbnail",
        "images",
    ] {
        if let Some(v) = obj.get(k) {
            if let Some(s) = v.as_str() {
                let t = s.trim();
                if t.starts_with("http://") || t.starts_with("https://") {
                    return Some(t.to_string());
                }
            } else if let Some(arr) = v.as_array() {
                for item in arr {
                    if let Some(s) = item.as_str() {
                        if s.starts_with("http://") || s.starts_with("https://") {
                            return Some(s.to_string());
                        }
                    } else if let Some(u) = item.get("url").and_then(Value::as_str) {
                        if u.starts_with("http://") || u.starts_with("https://") {
                            return Some(u.to_string());
                        }
                    }
                }
            }
        }
    }
    None
}

/// Converts a single JS extension track object into a Sonata `Track`.
pub fn parse_js_track(ext_id: &str, val: &Value) -> Option<Track> {
    let obj = val.as_object()?;
    let native_id = str_field(obj, &["id", "track_id", "trackId"])?;
    let title = str_field(obj, &["name", "title"])?;
    let artist = str_field(obj, &["artists", "artist", "album_artist"]).unwrap_or_default();
    let album = str_field(obj, &["album_name", "albumName", "album"]).unwrap_or_default();
    let duration_secs = obj
        .get("duration_ms")
        .or_else(|| obj.get("durationMs"))
        .and_then(Value::as_u64)
        .map(|ms| ms / 1000)
        .or_else(|| {
            obj.get("duration")
                .and_then(Value::as_u64)
                .map(|d| if d > 36_000 { d / 1000 } else { d })
        })
        .filter(|&s| s > 0);
    let thumbnail_url = cover_field(obj);
    let is_explicit = obj
        .get("explicit")
        .or_else(|| obj.get("is_explicit"))
        .and_then(Value::as_bool)
        .unwrap_or(false);
    let album_id = str_field(obj, &["album_id", "albumId"]);

    Some(Track {
        id: format_extension_track_id(ext_id, &native_id),
        title,
        artist,
        album,
        duration_secs,
        thumbnail_url,
        source: ProviderSource::YouTubeMusic,
        audio_badge: None,
        set_video_id: None,
        liked: false,
        album_id,
        is_explicit,
    })
}

/// Parses the array returned by `customSearch` / `searchTracks` into categorized results.
pub fn parse_search_results(ext_id: &str, val: &Value) -> ExtensionSearchResult {
    let mut out = ExtensionSearchResult {
        extension_id: ext_id.to_string(),
        ..Default::default()
    };

    let items = if let Some(arr) = val.as_array() {
        arr.as_slice()
    } else if let Some(arr) = val
        .get("tracks")
        .or_else(|| val.get("items"))
        .and_then(Value::as_array)
    {
        arr.as_slice()
    } else {
        return out;
    };

    for item in items {
        let Some(obj) = item.as_object() else {
            continue;
        };
        let kind = str_field(obj, &["item_type", "type"]).unwrap_or_else(|| "track".to_string());
        match kind.to_ascii_lowercase().as_str() {
            "album" => {
                if let (Some(id), Some(name)) =
                    (str_field(obj, &["id"]), str_field(obj, &["name", "title"]))
                {
                    out.albums.push(ExtensionCollectionSummary {
                        id,
                        extension_id: ext_id.to_string(),
                        name,
                        artist: str_field(obj, &["artists", "artist"]).unwrap_or_default(),
                        thumbnail_url: cover_field(obj),
                        total_tracks: obj
                            .get("total_tracks")
                            .and_then(Value::as_u64)
                            .map(|n| n as usize),
                        release_date: str_field(obj, &["release_date", "releaseDate"]),
                        kind: "album".to_string(),
                    });
                }
            }
            "playlist" => {
                if let (Some(id), Some(name)) =
                    (str_field(obj, &["id"]), str_field(obj, &["name", "title"]))
                {
                    out.playlists.push(ExtensionCollectionSummary {
                        id,
                        extension_id: ext_id.to_string(),
                        name,
                        artist: str_field(obj, &["owner", "artists", "artist"]).unwrap_or_default(),
                        thumbnail_url: cover_field(obj),
                        total_tracks: obj
                            .get("total_tracks")
                            .and_then(Value::as_u64)
                            .map(|n| n as usize),
                        release_date: str_field(obj, &["release_date"]),
                        kind: "playlist".to_string(),
                    });
                }
            }
            "artist" => {
                if let (Some(id), Some(name)) =
                    (str_field(obj, &["id"]), str_field(obj, &["name", "title"]))
                {
                    out.artists.push(ExtensionArtistSummary {
                        id,
                        extension_id: ext_id.to_string(),
                        name,
                        thumbnail_url: cover_field(obj),
                        listeners: obj.get("listeners").and_then(Value::as_u64),
                    });
                }
            }
            _ => {
                if let Some(track) = parse_js_track(ext_id, item) {
                    out.tracks.push(track);
                }
            }
        }
    }

    out
}

pub fn parse_collection_detail(
    ext_id: &str,
    kind: &str,
    val: &Value,
) -> Option<ExtensionCollectionDetail> {
    let obj = val.as_object()?;
    let id = str_field(obj, &["id"]).unwrap_or_default();
    let name = str_field(obj, &["name", "title"]).unwrap_or_else(|| kind.to_string());
    let artist = str_field(obj, &["artists", "artist", "owner"]).unwrap_or_default();
    let thumbnail_url = cover_field(obj);
    let tracks = obj
        .get("tracks")
        .and_then(Value::as_array)
        .map(|arr| {
            arr.iter()
                .filter_map(|v| parse_js_track(ext_id, v))
                .collect()
        })
        .unwrap_or_default();
    Some(ExtensionCollectionDetail {
        id,
        extension_id: ext_id.to_string(),
        name,
        artist,
        thumbnail_url,
        tracks,
        kind: kind.to_string(),
    })
}

pub fn parse_artist_detail(ext_id: &str, val: &Value) -> Option<ExtensionArtistDetail> {
    let root = val.get("artist").unwrap_or(val);
    let obj = root.as_object()?;
    let id = str_field(obj, &["id"]).unwrap_or_default();
    let name = str_field(obj, &["name", "title"])?;
    let thumbnail_url = cover_field(obj);
    let top_tracks = obj
        .get("top_tracks")
        .or_else(|| obj.get("tracks"))
        .and_then(Value::as_array)
        .map(|arr| {
            arr.iter()
                .filter_map(|v| parse_js_track(ext_id, v))
                .collect()
        })
        .unwrap_or_default();
    let albums = obj
        .get("albums")
        .and_then(Value::as_array)
        .map(|arr| {
            arr.iter()
                .filter_map(|a| {
                    let ao = a.as_object()?;
                    Some(ExtensionCollectionSummary {
                        id: str_field(ao, &["id"])?,
                        extension_id: ext_id.to_string(),
                        name: str_field(ao, &["name", "title"])?,
                        artist: str_field(ao, &["artists", "artist"])
                            .unwrap_or_else(|| name.clone()),
                        thumbnail_url: cover_field(ao),
                        total_tracks: ao
                            .get("total_tracks")
                            .and_then(Value::as_u64)
                            .map(|n| n as usize),
                        release_date: str_field(ao, &["release_date"]),
                        kind: "album".to_string(),
                    })
                })
                .collect()
        })
        .unwrap_or_default();
    Some(ExtensionArtistDetail {
        id,
        extension_id: ext_id.to_string(),
        name,
        thumbnail_url,
        top_tracks,
        albums,
    })
}

pub fn parse_url_match(ext_id: &str, val: &Value) -> Option<ExtensionUrlMatch> {
    let obj = val.as_object()?;
    if obj.get("success").and_then(Value::as_bool) == Some(false) {
        return None;
    }
    let kind = str_field(obj, &["type"])?.to_ascii_lowercase();
    match kind.as_str() {
        "track" => obj
            .get("track")
            .and_then(|t| parse_js_track(ext_id, t))
            .map(ExtensionUrlMatch::Track),
        "album" => {
            let target = obj.get("album").unwrap_or(val);
            parse_collection_detail(ext_id, "album", target).map(ExtensionUrlMatch::Album)
        }
        "playlist" => {
            let target = obj.get("playlist").unwrap_or(val);
            parse_collection_detail(ext_id, "playlist", target).map(ExtensionUrlMatch::Playlist)
        }
        "artist" => parse_artist_detail(ext_id, val).map(ExtensionArtistDetail::into_url_match),
        _ => None,
    }
}

impl ExtensionArtistDetail {
    fn into_url_match(self) -> ExtensionUrlMatch {
        ExtensionUrlMatch::Artist(self)
    }
}

/// Parses lyrics returned by an extension's `getLyrics` function into Sonata's `LyricsState`.
pub fn parse_js_lyrics(val: &Value) -> Option<LyricsState> {
    if val.is_null() {
        return None;
    }
    if let Some(raw) = val.as_str() {
        return parse_raw_lyrics_text(raw);
    }
    let obj = val.as_object()?;
    for key in ["syncedLyrics", "synced", "lrc", "ttml", "lyrics"] {
        if let Some(s) = obj.get(key).and_then(Value::as_str) {
            if let Some(state) = parse_raw_lyrics_text(s) {
                return Some(state);
            }
        }
    }
    if let Some(plain) = obj
        .get("plainLyrics")
        .or_else(|| obj.get("plain"))
        .and_then(Value::as_str)
    {
        let lines: Vec<String> = plain
            .lines()
            .map(str::trim)
            .filter(|l| !l.is_empty())
            .map(str::to_string)
            .collect();
        if !lines.is_empty() {
            return Some(LyricsState::Plain(lines));
        }
    }
    None
}

fn parse_raw_lyrics_text(raw: &str) -> Option<LyricsState> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    if trimmed.starts_with('<') && trimmed.contains("<tt") {
        if let Some(lines) = ttml::parse_ttml(trimmed) {
            if !lines.is_empty() {
                return Some(LyricsState::Synced(lines));
            }
        }
    }
    let synced = parse_lrc(trimmed);
    if !synced.is_empty() {
        return Some(LyricsState::Synced(synced));
    }
    let plain: Vec<String> = trimmed
        .lines()
        .map(str::trim)
        .filter(|l| !l.is_empty())
        .map(str::to_string)
        .collect();
    if !plain.is_empty() {
        return Some(LyricsState::Plain(plain));
    }
    None
}

/// Builds a `ResolvedStream` from a direct URL or local cached file produced by an extension.
pub fn build_resolved_stream(
    ext_label: &str,
    quality_label: Option<&str>,
    url: String,
    headers: Vec<(String, String)>,
) -> ResolvedStream {
    let short_provider = ext_label
        .trim()
        .strip_suffix(" Music")
        .or_else(|| ext_label.trim().strip_suffix(" Web"))
        .unwrap_or(ext_label.trim());
    let q_lower = quality_label.unwrap_or("").trim().to_ascii_lowercase();
    let tier = if q_lower.is_empty()
        || q_lower.contains("flac")
        || q_lower.contains("lossless")
        || q_lower.contains("hi-res")
        || q_lower.contains("hires")
        || q_lower.contains("24-bit")
        || q_lower.contains("best")
    {
        "FLAC"
    } else if q_lower.contains("atmos") {
        "Atmos"
    } else {
        "HQ"
    };
    let badge = if short_provider.is_empty() {
        tier.to_string()
    } else {
        format!("{tier} · {short_provider}")
    };
    ResolvedStream {
        url,
        badge,
        headers,
    }
}
