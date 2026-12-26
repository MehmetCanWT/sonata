//! Portable artwork resolution, URL upscaling, and now-playing metadata formatting for Sonata.
//!
//! 1. **Now Playing Payload**: Serializes playback metadata, active lyric line, and artwork links
//!    via [`build_now_playing_json`].
//! 2. **Cover Resolution**: [`resolve_track_cover`] prefers matched Apple catalog artwork over upscaled provider
//!    thumbnails ([`upscale_artwork_url`]) across music services, including YouTube Music and Spotify.
//! 3. **Cache Keys & Motion Discovery Helpers**: Computes deterministic artwork/motion cache keys
//!    and extracts Apple Music animated artwork URLs from HTML and HLS playlists.

use crate::cache::CacheDb;
use crate::lyrics::{active_line_index, LyricLine, LyricVoice, LyricsState};
use crate::paths::CorePaths;
use crate::providers::{ProviderSource, Track};
use regex::Regex;
use reqwest::Client;
use serde::{Deserialize, Serialize};
use sha1::{Digest, Sha1};
use std::path::PathBuf;

pub const NOW_PLAYING_SCHEMA_VERSION: u32 = 2;

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct NowPlayingPlayback {
    pub status: String,
    pub position_ms: u64,
    pub duration_ms: u64,
    pub remaining_ms: u64,
    pub progress_ratio: f64,
    pub progress_percent: u64,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct NowPlayingArtwork {
    pub static_path: Option<String>,
    pub static_url: Option<String>,
    pub motion_path: Option<String>,
    pub motion_url: Option<String>,
    pub ambient_rgb: Option<[u8; 3]>,
    pub ambient_hex: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct NowPlayingLyricWord {
    pub index: usize,
    pub text: String,
    pub start_ms: u64,
    pub end_ms: Option<u64>,
    pub progress: f64,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct NowPlayingLyricPreview {
    pub index: usize,
    pub text: String,
    pub start_ms: u64,
    pub end_ms: u64,
    pub is_counter_voice: bool,
    pub is_background: bool,
    pub translation: Option<String>,
    pub romanization: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct NowPlayingLyricLine {
    pub index: usize,
    pub text: String,
    pub start_ms: u64,
    pub end_ms: u64,
    pub progress: f64,
    pub is_counter_voice: bool,
    pub is_background: bool,
    pub translation: Option<String>,
    pub romanization: Option<String>,
    pub active_word: Option<NowPlayingLyricWord>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct NowPlayingLyrics {
    pub state: String,
    pub is_synced: bool,
    pub line_count: usize,
    pub active_index: Option<usize>,
    pub current: Option<NowPlayingLyricLine>,
    pub previous: Option<NowPlayingLyricPreview>,
    pub next: Option<NowPlayingLyricPreview>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct NowPlayingExport {
    pub schema_version: u32,
    pub client: String,
    pub status: String,
    pub track_id: Option<String>,
    pub title: Option<String>,
    pub artist: Option<String>,
    pub album: Option<String>,
    pub source: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub source_name: Option<String>,
    pub quality: Option<String>,
    pub is_playing: bool,
    pub is_paused: bool,
    pub liked: bool,
    pub position_secs: u64,
    pub duration_secs: u64,
    pub remaining_secs: u64,
    pub position: String,
    pub duration: String,
    pub remaining: String,
    pub progress_ratio: f64,
    pub progress_percent: u64,
    pub lyric: Option<String>,
    pub art_path: Option<String>,
    pub art_url: Option<String>,
    pub motion_art_path: Option<String>,
    pub motion_art_url: Option<String>,
    pub text: String,
    pub alt: String,
    pub class: String,
    pub tooltip: String,
    pub updated_at: u64,
    #[serde(default)]
    pub updated_at_ms: u64,
    pub playback: NowPlayingPlayback,
    pub artwork: NowPlayingArtwork,
    pub lyrics: NowPlayingLyrics,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ExportedLyricWord {
    pub index: usize,
    pub text: String,
    pub start_ms: u64,
    pub end_ms: Option<u64>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ExportedLyricLine {
    pub index: usize,
    pub text: String,
    pub start_ms: u64,
    pub end_ms: Option<u64>,
    pub is_counter_voice: bool,
    pub is_background: bool,
    pub translation: Option<String>,
    pub romanization: Option<String>,
    pub words: Vec<ExportedLyricWord>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct LyricsExport {
    pub schema_version: u32,
    pub client: String,
    pub track_id: Option<String>,
    pub title: Option<String>,
    pub artist: Option<String>,
    pub state: String,
    pub is_synced: bool,
    pub active_index: Option<usize>,
    pub lines: Vec<ExportedLyricLine>,
    pub updated_at: u64,
    #[serde(default)]
    pub updated_at_ms: u64,
}

pub struct NowPlayingInput<'a> {
    pub client: &'a str,
    pub status: &'a str,
    pub track: Option<&'a Track>,
    pub quality: &'a str,
    pub position_secs: f64,
    pub duration_secs: f64,
    pub lyrics: &'a LyricsState,
    pub lyric_position_secs: f64,
    pub translated_lyrics: Option<&'a [String]>,
    pub romanized_lyrics: Option<&'a [String]>,
    pub art_path: Option<&'a str>,
    pub art_url: Option<&'a str>,
    pub motion_art_path: Option<&'a str>,
    pub motion_art_url: Option<&'a str>,
    pub ambient_rgb: Option<(u8, u8, u8)>,
}

pub fn format_mm_ss(secs: u64) -> String {
    format!("{}:{:02}", secs / 60, secs % 60)
}

fn secs_to_ms_clamped(secs: f64) -> u64 {
    if secs.is_finite() && secs > 0.0 {
        (secs * 1000.0).round() as u64
    } else {
        0
    }
}

fn is_background_vocal_text(text: &str) -> bool {
    let trimmed = text.trim();
    trimmed.len() > 2 && trimmed.starts_with('(') && trimmed.ends_with(')')
}

fn cleaned_transform_line(
    lines: Option<&[String]>,
    index: usize,
    original: &str,
) -> Option<String> {
    lines
        .and_then(|arr| arr.get(index))
        .map(|s| s.trim())
        .filter(|s| !s.is_empty() && !s.eq_ignore_ascii_case(original.trim()))
        .map(str::to_string)
}

fn lyrics_state_name(lyrics: &LyricsState) -> &'static str {
    match lyrics {
        LyricsState::Idle => "Idle",
        LyricsState::Loading => "Loading",
        LyricsState::Synced(_) => "Synced",
        LyricsState::Plain(_) => "Plain",
        LyricsState::NotFound => "NotFound",
    }
}

fn synced_line_end_ms(lines: &[LyricLine], idx: usize) -> u64 {
    let line = &lines[idx];
    let start_ms = secs_to_ms_clamped(line.time_secs);
    let word_end_ms = line.words.iter().fold(None::<u64>, |acc, word| {
        let end = secs_to_ms_clamped(word.end_secs.unwrap_or(word.start_secs + 0.45));
        Some(acc.map_or(end, |prev| prev.max(end)))
    });
    if let Some(end_ms) = word_end_ms.filter(|&e| e > start_ms) {
        return end_ms.max(start_ms + 400);
    }
    let next_start = lines[(idx + 1)..]
        .iter()
        .find(|cand| is_background_vocal_text(&line.text) || !is_background_vocal_text(&cand.text))
        .map(|next| secs_to_ms_clamped(next.time_secs))
        .filter(|&ms| ms > start_ms);
    next_start.unwrap_or_else(|| start_ms.saturating_add(3_000))
}

fn build_preview(
    lines: &[LyricLine],
    idx: usize,
    translated: Option<&[String]>,
    romanized: Option<&[String]>,
) -> NowPlayingLyricPreview {
    let line = &lines[idx];
    let start_ms = secs_to_ms_clamped(line.time_secs);
    let end_ms = synced_line_end_ms(lines, idx);
    NowPlayingLyricPreview {
        index: idx,
        text: line.text.clone(),
        start_ms,
        end_ms,
        is_counter_voice: line.voice == LyricVoice::Counter,
        is_background: is_background_vocal_text(&line.text),
        translation: cleaned_transform_line(translated, idx, &line.text),
        romanization: cleaned_transform_line(romanized, idx, &line.text),
    }
}

fn readable_source_name(tag: &str) -> &'static str {
    match tag {
        "YTM" => "YouTube Music",
        "SPF" => "Spotify",
        "DZR" => "Deezer",
        "TDL" => "Tidal",
        "QBZ" => "Qobuz",
        "JIO" => "JioSaavn",
        "LOC" => "Local",
        "JLF" => "Jellyfin",
        "NAV" => "Navidrome",
        "SUB" => "Subsonic",
        "SMB" => "SMB",
        "EXT" => "Extension",
        _ => "Sonata",
    }
}

impl NowPlayingExport {
    pub fn build(input: NowPlayingInput<'_>) -> Self {
        Self::build_internal(input, None)
    }

    fn build_internal(input: NowPlayingInput<'_>, legacy_lyric: Option<&str>) -> Self {
        let now_dur = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default();
        let updated_at = now_dur.as_secs();
        let updated_at_ms = u64::try_from(now_dur.as_millis()).unwrap_or(u64::MAX);
        let pos_ms = secs_to_ms_clamped(input.position_secs);
        let dur_ms = secs_to_ms_clamped(input.duration_secs);
        let remaining_ms = dur_ms.saturating_sub(pos_ms);
        let position_secs = input.position_secs.max(0.0).floor() as u64;
        let duration_secs = input.duration_secs.max(0.0).floor() as u64;
        let remaining_secs = duration_secs.saturating_sub(position_secs);
        let progress_ratio = if dur_ms > 0 {
            (pos_ms as f64 / dur_ms as f64).clamp(0.0, 1.0)
        } else {
            0.0
        };
        let progress_percent = pos_ms
            .saturating_mul(100)
            .checked_div(dur_ms)
            .unwrap_or(0)
            .min(100);
        let status_lower = input.status.to_ascii_lowercase();
        let lyric_pos_ms = secs_to_ms_clamped(input.lyric_position_secs);

        let structured_lyrics = match input.lyrics {
            LyricsState::Synced(lines) => {
                let active_idx = active_line_index(lines, input.lyric_position_secs);
                let current = active_idx.map(|idx| {
                    let line = &lines[idx];
                    let start_ms = secs_to_ms_clamped(line.time_secs);
                    let end_ms = synced_line_end_ms(lines, idx);
                    let progress = if end_ms > start_ms {
                        ((lyric_pos_ms.saturating_sub(start_ms)) as f64
                            / (end_ms - start_ms) as f64)
                            .clamp(0.0, 1.0)
                    } else {
                        1.0
                    };
                    let active_word = if line.words.is_empty() {
                        None
                    } else {
                        let lookahead_ms = lyric_pos_ms.saturating_add(35);
                        let word_idx = line
                            .words
                            .iter()
                            .rposition(|w| secs_to_ms_clamped(w.start_secs) <= lookahead_ms);
                        word_idx.map(|wi| {
                            let w = &line.words[wi];
                            let w_start = secs_to_ms_clamped(w.start_secs);
                            let w_end = w
                                .end_secs
                                .map(secs_to_ms_clamped)
                                .filter(|&e| e > w_start)
                                .or_else(|| {
                                    line.words
                                        .get(wi + 1)
                                        .map(|n| secs_to_ms_clamped(n.start_secs))
                                        .filter(|&e| e > w_start)
                                })
                                .unwrap_or(end_ms.max(w_start + 350));
                            let w_prog = if w_end > w_start {
                                ((lyric_pos_ms.saturating_sub(w_start)) as f64
                                    / (w_end - w_start) as f64)
                                    .clamp(0.0, 1.0)
                            } else {
                                1.0
                            };
                            NowPlayingLyricWord {
                                index: wi,
                                text: w.text.clone(),
                                start_ms: w_start,
                                end_ms: w.end_secs.map(secs_to_ms_clamped),
                                progress: w_prog,
                            }
                        })
                    };

                    NowPlayingLyricLine {
                        index: idx,
                        text: line.text.clone(),
                        start_ms,
                        end_ms,
                        progress,
                        is_counter_voice: line.voice == LyricVoice::Counter,
                        is_background: is_background_vocal_text(&line.text),
                        translation: cleaned_transform_line(
                            input.translated_lyrics,
                            idx,
                            &line.text,
                        ),
                        romanization: cleaned_transform_line(
                            input.romanized_lyrics,
                            idx,
                            &line.text,
                        ),
                        active_word,
                    }
                });
                let previous = active_idx.and_then(|idx| {
                    idx.checked_sub(1).map(|pi| {
                        build_preview(lines, pi, input.translated_lyrics, input.romanized_lyrics)
                    })
                });
                let next = active_idx.and_then(|idx| {
                    let ni = idx + 1;
                    (ni < lines.len()).then(|| {
                        build_preview(lines, ni, input.translated_lyrics, input.romanized_lyrics)
                    })
                });
                NowPlayingLyrics {
                    state: "Synced".to_string(),
                    is_synced: true,
                    line_count: lines.len(),
                    active_index: active_idx,
                    current,
                    previous,
                    next,
                }
            }
            LyricsState::Plain(lines) => NowPlayingLyrics {
                state: "Plain".to_string(),
                is_synced: false,
                line_count: lines.len(),
                active_index: None,
                current: None,
                previous: None,
                next: None,
            },
            other => NowPlayingLyrics {
                state: lyrics_state_name(other).to_string(),
                is_synced: false,
                line_count: 0,
                active_index: None,
                current: None,
                previous: None,
                next: None,
            },
        };

        let active_lyric_text = legacy_lyric
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_string)
            .or_else(|| {
                structured_lyrics
                    .current
                    .as_ref()
                    .map(|c| c.text.trim().to_string())
                    .filter(|s| !s.is_empty())
            });

        let text = match input.track {
            Some(t) if !t.artist.trim().is_empty() => {
                format!("{} — {}", t.artist.trim(), t.title.trim())
            }
            Some(t) => t.title.trim().to_string(),
            None => "Sonata".to_string(),
        };

        let mut tooltip_lines = Vec::new();
        if let Some(t) = input.track {
            tooltip_lines.push(t.title.clone());
            if !t.artist.trim().is_empty() {
                tooltip_lines.push(format!("Artist: {}", t.artist.trim()));
            }
            if !t.album.trim().is_empty() {
                tooltip_lines.push(format!("Album: {}", t.album.trim()));
            }
            if !input.quality.is_empty() {
                tooltip_lines.push(format!("Quality: {}", input.quality));
            }
            tooltip_lines.push(format!(
                "Time: {} / {}",
                format_mm_ss(position_secs),
                format_mm_ss(duration_secs)
            ));
            if let Some(ref l) = active_lyric_text {
                tooltip_lines.push(format!("♪ {l}"));
            }
        } else {
            tooltip_lines.push(format!("Sonata ({})", input.status));
        }

        let ambient_rgb = input.ambient_rgb.map(|(r, g, b)| [r, g, b]);
        let ambient_hex = input
            .ambient_rgb
            .map(|(r, g, b)| format!("#{r:02x}{g:02x}{b:02x}"));

        Self {
            schema_version: NOW_PLAYING_SCHEMA_VERSION,
            client: input.client.to_string(),
            status: input.status.to_string(),
            track_id: input.track.map(|t| t.id.clone()),
            title: input.track.map(|t| t.title.clone()),
            artist: input.track.map(|t| t.artist.clone()),
            album: input
                .track
                .map(|t| t.album.as_str())
                .filter(|s| !s.is_empty())
                .map(str::to_string),
            source: input.track.map(|t| t.source_tag().to_string()),
            source_name: input
                .track
                .map(|t| readable_source_name(t.source_tag()).to_string()),
            quality: (input.track.is_some() && !input.quality.is_empty())
                .then(|| input.quality.to_string()),
            is_playing: input.status == "Playing",
            is_paused: input.status == "Paused",
            liked: input.track.map(|t| t.liked).unwrap_or(false),
            position_secs,
            duration_secs,
            remaining_secs,
            position: format_mm_ss(position_secs),
            duration: format_mm_ss(duration_secs),
            remaining: format!("-{}", format_mm_ss(remaining_secs)),
            progress_ratio,
            progress_percent,
            lyric: active_lyric_text,
            art_path: input.art_path.map(str::to_string),
            art_url: input.art_url.map(str::to_string),
            motion_art_path: input.motion_art_path.map(str::to_string),
            motion_art_url: input.motion_art_url.map(str::to_string),
            text,
            alt: status_lower.clone(),
            class: status_lower,
            tooltip: tooltip_lines.join("\n"),
            updated_at,
            updated_at_ms,
            playback: NowPlayingPlayback {
                status: input.status.to_string(),
                position_ms: pos_ms,
                duration_ms: dur_ms,
                remaining_ms,
                progress_ratio,
                progress_percent,
            },
            artwork: NowPlayingArtwork {
                static_path: input.art_path.map(str::to_string),
                static_url: input.art_url.map(str::to_string),
                motion_path: input.motion_art_path.map(str::to_string),
                motion_url: input.motion_art_url.map(str::to_string),
                ambient_rgb,
                ambient_hex,
            },
            lyrics: structured_lyrics,
        }
    }
}

impl LyricsExport {
    pub fn build(
        client: &str,
        track: Option<&Track>,
        lyrics: &LyricsState,
        lyric_position_secs: f64,
        translated_lyrics: Option<&[String]>,
        romanized_lyrics: Option<&[String]>,
    ) -> Self {
        let now_dur = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default();
        let updated_at = now_dur.as_secs();
        let updated_at_ms = u64::try_from(now_dur.as_millis()).unwrap_or(u64::MAX);
        let (is_synced, active_index, lines) = match lyrics {
            LyricsState::Synced(raw_lines) => {
                let active_idx = active_line_index(raw_lines, lyric_position_secs);
                let exported = raw_lines
                    .iter()
                    .enumerate()
                    .map(|(idx, line)| ExportedLyricLine {
                        index: idx,
                        text: line.text.clone(),
                        start_ms: secs_to_ms_clamped(line.time_secs),
                        end_ms: Some(synced_line_end_ms(raw_lines, idx)),
                        is_counter_voice: line.voice == LyricVoice::Counter,
                        is_background: is_background_vocal_text(&line.text),
                        translation: cleaned_transform_line(translated_lyrics, idx, &line.text),
                        romanization: cleaned_transform_line(romanized_lyrics, idx, &line.text),
                        words: line
                            .words
                            .iter()
                            .enumerate()
                            .map(|(wi, w)| ExportedLyricWord {
                                index: wi,
                                text: w.text.clone(),
                                start_ms: secs_to_ms_clamped(w.start_secs),
                                end_ms: w.end_secs.map(secs_to_ms_clamped),
                            })
                            .collect(),
                    })
                    .collect();
                (true, active_idx, exported)
            }
            LyricsState::Plain(raw_lines) => {
                let exported = raw_lines
                    .iter()
                    .enumerate()
                    .map(|(idx, text)| ExportedLyricLine {
                        index: idx,
                        text: text.clone(),
                        start_ms: 0,
                        end_ms: None,
                        is_counter_voice: false,
                        is_background: is_background_vocal_text(text),
                        translation: cleaned_transform_line(translated_lyrics, idx, text),
                        romanization: cleaned_transform_line(romanized_lyrics, idx, text),
                        words: Vec::new(),
                    })
                    .collect();
                (false, None, exported)
            }
            _ => (false, None, Vec::new()),
        };

        Self {
            schema_version: NOW_PLAYING_SCHEMA_VERSION,
            client: client.to_string(),
            track_id: track.map(|t| t.id.clone()),
            title: track.map(|t| t.title.clone()),
            artist: track.map(|t| t.artist.clone()),
            state: lyrics_state_name(lyrics).to_string(),
            is_synced,
            active_index,
            lines,
            updated_at,
            updated_at_ms,
        }
    }
}

#[allow(clippy::too_many_arguments)]
pub fn build_now_playing_json(
    status: &str,
    track: Option<&Track>,
    quality: &str,
    position_secs: u64,
    duration_secs: u64,
    lyric: Option<&str>,
    art_path: Option<&str>,
    art_url: Option<&str>,
) -> serde_json::Value {
    let idle = LyricsState::Idle;
    let export = NowPlayingExport::build_internal(
        NowPlayingInput {
            client: "sonata",
            status,
            track,
            quality,
            position_secs: position_secs as f64,
            duration_secs: duration_secs as f64,
            lyrics: &idle,
            lyric_position_secs: position_secs as f64,
            translated_lyrics: None,
            romanized_lyrics: None,
            art_path,
            art_url,
            motion_art_path: None,
            motion_art_url: None,
            ambient_rgb: None,
        },
        lyric,
    );
    serde_json::to_value(export).unwrap_or_else(|_| serde_json::json!({}))
}

pub fn art_cache_path_in(paths: &CorePaths, url: &str) -> PathBuf {
    let mut hasher = Sha1::new();
    hasher.update(url.as_bytes());
    let hex: String = hasher
        .finalize()
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect();
    paths.art_cache_dir().join(format!("{hex}.png"))
}

/// Returns a deterministic 16-hex-character SHA-256 digest prefix for collision-safe filenames.
pub fn short_sha256_hex(input: &str) -> String {
    use sha2::{Digest as _, Sha256};
    let mut hasher = Sha256::new();
    hasher.update(input.as_bytes());
    let digest = hasher.finalize();
    digest[..8].iter().map(|b| format!("{b:02x}")).collect()
}

const DEEZER_EMPTY_MD5: &str = "d41d8cd98f00b204e9800998ecf8427e";

fn is_deezer_placeholder(url: &str) -> bool {
    contains_ignore_ascii_case(url, DEEZER_EMPTY_MD5.as_bytes()) || url.contains("/images/cover//")
}

/// Resolve one high-resolution cover preferring the active platform's own URL first for instant
/// loading, falling back to public catalog APIs (Deezer -> iTunes -> MusicBrainz/CAA) only when
/// the platform cover is missing, empty, or a placeholder.
pub async fn resolve_track_cover(
    http: &Client,
    cache_db: Option<&CacheDb>,
    track: &Track,
) -> Option<(String, String)> {
    let is_jio = track.is_jiosaavn();
    let fallback_source = if is_jio {
        "jiosaavn"
    } else {
        match track.source {
            ProviderSource::YouTubeMusic => "ytm",
            ProviderSource::Tidal => "tidal",
            ProviderSource::Qobuz => "qobuz",
            ProviderSource::Deezer => "deezer",
            ProviderSource::Spotify => "spotify",
            ProviderSource::Extension => "ext",
        }
    };
    if let Some(url) = track.thumbnail_url.as_deref().map(str::trim).filter(|url| {
        !url.is_empty() && !is_deezer_placeholder(url) && (is_jio || !is_legacy_cover(url))
    }) {
        return Some((upscale_artwork_url(url), fallback_source.to_owned()));
    }

    resolve_fallback_artwork_url(http, cache_db, track).await
}

/// Searches public zero-auth artwork catalogs in priority order (SQLite cache -> Deezer ->
/// iTunes -> MusicBrainz/Cover Art Archive) to recover missing or broken covers.
pub async fn resolve_fallback_artwork_url(
    http: &Client,
    cache_db: Option<&CacheDb>,
    track: &Track,
) -> Option<(String, String)> {
    let is_jio = track.is_jiosaavn();
    let cached_meta = if let Some(db) = cache_db {
        let db = db.clone();
        let track_id = track.id.clone();
        tokio::task::spawn_blocking(move || db.get_track_enrichment(&track_id))
            .await
            .ok()
            .flatten()
    } else {
        None
    };
    if let Some(metadata) = cached_meta {
        if let Some(url) = metadata.cover_url.filter(|u| {
            !u.trim().is_empty() && !is_deezer_placeholder(u) && (is_jio || !is_legacy_cover(u))
        }) {
            return Some((upscale_artwork_url(&url), metadata.cover_source));
        }
    }

    if track.artist.trim().is_empty() || track.title.trim().is_empty() {
        return crate::providers::is_valid_ytm_video_id(&track.id).then(|| {
            (
                format!("https://i.ytimg.com/vi/{}/hqdefault.jpg", track.id.trim()),
                "ytm".to_owned(),
            )
        });
    }

    let found = if let Some(url) = fetch_deezer_cover(http, track).await {
        Some((url, "deezer"))
    } else if let Some(url) = fetch_itunes_cover(http, track).await {
        Some((url, "apple"))
    } else {
        fetch_musicbrainz_cover(http, track)
            .await
            .map(|url| (url, "musicbrainz"))
    };

    if let Some((ref url, source)) = found {
        if let Some(cache_db) = cache_db {
            let db = cache_db.clone();
            let track_id = track.id.clone();
            let cover_url = url.clone();
            let source_owned = source.to_owned();
            let _ = tokio::task::spawn_blocking(move || {
                db.set_track_cover(&track_id, &cover_url, &source_owned);
            })
            .await;
        }
        return Some((url.clone(), source.to_owned()));
    }

    if crate::providers::is_valid_ytm_video_id(&track.id) {
        return Some((
            format!("https://i.ytimg.com/vi/{}/hqdefault.jpg", track.id.trim()),
            "ytm".to_owned(),
        ));
    }

    None
}

pub fn motion_cache_key_hex(track: &Track) -> String {
    let clean_title = clean_cover_title(&track.title);
    let mut hasher = Sha1::new();
    hasher.update(
        format!("{}::{}", track.artist.trim(), clean_title)
            .to_lowercase()
            .as_bytes(),
    );
    hasher
        .finalize()
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect()
}

/// Extracts an Apple Music animated album artwork (`editorialVideo` / `mvod`) HLS or MP4 URL
/// from an Apple Music album page HTML payload.
pub fn extract_apple_motion_video_url(html: &str) -> Option<String> {
    static RE_MVOD: std::sync::OnceLock<Regex> = std::sync::OnceLock::new();
    static RE_MEDIA: std::sync::OnceLock<Regex> = std::sync::OnceLock::new();
    let re_mvod = RE_MVOD.get_or_init(|| {
        Regex::new(r#"https://[^"'\s<>\\]+mvod\.itunes\.apple\.com[^"'\s<>\\]+\.(?:m3u8|mp4)(?:\?[^"'\s<>\\]*)?"#)
            .expect("mvod regex")
    });
    let re_media = RE_MEDIA.get_or_init(|| {
        Regex::new(r#"https://[^"'\s<>\\]+\.(?:m3u8|mp4)(?:\?[^"'\s<>\\]*)?"#).expect("media regex")
    });

    let normalized = html.replace("\\/", "/");
    if let Some(m) = re_mvod.find(&normalized) {
        return Some(m.as_str().to_string());
    }

    for marker in ["editorialVideo", "motionArtwork", "motion"] {
        let mut cursor = 0usize;
        while let Some(rel) = normalized[cursor..].find(marker) {
            let start = cursor + rel;
            let end = normalized.floor_char_boundary(normalized.len().min(start + 1500));
            let window = &normalized[start..end];
            if let Some(m) = re_media.find(window) {
                return Some(m.as_str().to_string());
            }
            cursor = start + marker.len();
        }
    }
    None
}

/// Selects a compact H.264 (`avc1`, ~360x360..540x540) variant stream URL from an Apple Music
/// master HLS `.m3u8` playlist so `ffmpeg` does not probe 20+ 4K/HEVC variants.
pub fn select_fast_hls_variant_url(master_m3u8: &str) -> Option<String> {
    let mut pending_inf: Option<&str> = None;
    let mut preferred_avc: Option<(u32, String)> = None;
    let mut any_avc: Option<String> = None;
    let mut any_stream: Option<String> = None;

    for raw_line in master_m3u8.lines() {
        let line = raw_line.trim();
        if line.is_empty() {
            continue;
        }
        if let Some(rest) = line.strip_prefix("#EXT-X-STREAM-INF:") {
            pending_inf = Some(rest);
            continue;
        }
        if line.starts_with('#') {
            pending_inf = None;
            continue;
        }
        let Some(inf) = pending_inf.take() else {
            continue;
        };
        if !line.starts_with("https://") || line.ends_with("_iframes.m3u8") {
            continue;
        }

        let is_avc = inf.contains("avc1");
        let res_dim = parse_m3u8_resolution(inf);

        if is_avc {
            if let Some((w, h)) = res_dim {
                if (360..=540).contains(&w) && (360..=540).contains(&h) {
                    let dist = w.abs_diff(480);
                    if preferred_avc
                        .as_ref()
                        .is_none_or(|(best_d, _)| dist < *best_d)
                    {
                        preferred_avc = Some((dist, line.to_string()));
                    }
                }
            }
            if any_avc.is_none() {
                any_avc = Some(line.to_string());
            }
        }
        if any_stream.is_none() {
            any_stream = Some(line.to_string());
        }
    }

    preferred_avc.map(|(_, url)| url).or(any_avc).or(any_stream)
}

pub(crate) fn parse_m3u8_resolution(inf: &str) -> Option<(u32, u32)> {
    let idx = inf.find("RESOLUTION=")?;
    let after = &inf[idx + "RESOLUTION=".len()..];
    let token = after.split([',', ' ']).next()?;
    let (w_str, h_str) = token.split_once('x')?;
    Some((w_str.parse().ok()?, h_str.parse().ok()?))
}

const MAX_MEDIA_JSON_BYTES: usize = 2 * 1024 * 1024;

pub(crate) async fn fetch_apple_album_urls(http: &Client, track: &Track) -> Vec<String> {
    let clean_title = clean_cover_title(&track.title);
    let query = format!("{} {clean_title}", track.artist.trim());
    let Ok(response) = http
        .get("https://itunes.apple.com/search")
        .query(&[("term", query.as_str()), ("entity", "song"), ("limit", "8")])
        .timeout(std::time::Duration::from_secs(3))
        .send()
        .await
    else {
        return Vec::new();
    };
    if !response.status().is_success() {
        return Vec::new();
    }
    let Ok(payload) = crate::providers::read_response_json_limited::<serde_json::Value>(
        response,
        MAX_MEDIA_JSON_BYTES,
        "itunes",
    )
    .await
    else {
        return Vec::new();
    };
    let Some(results) = payload.get("results").and_then(serde_json::Value::as_array) else {
        return Vec::new();
    };

    // Match by artist + title similarity without strict duration cutoff so YTM video duration differences don't drop the album.
    let mut matched: Vec<(bool, String)> = results
        .iter()
        .filter(|candidate| itunes_candidate_matches(candidate, track, None))
        .filter_map(|candidate| {
            let raw_url = candidate
                .get("collectionViewUrl")
                .and_then(serde_json::Value::as_str)?;
            let clean_url = raw_url
                .split('?')
                .next()
                .unwrap_or(raw_url)
                .replace("itunes.apple.com", "music.apple.com");
            let collection_name = candidate
                .get("collectionName")
                .and_then(serde_json::Value::as_str)
                .unwrap_or("");
            let is_single =
                collection_name.ends_with(" - Single") || collection_name.ends_with(" - EP");
            Some((is_single, clean_url))
        })
        .collect();

    // Prefer full albums over singles.
    matched.sort_by_key(|(is_single, _)| *is_single);
    let mut urls = Vec::new();
    for (_, url) in matched {
        if !urls.contains(&url) {
            urls.push(url);
            if urls.len() >= 3 {
                break;
            }
        }
    }
    urls
}

fn is_apple_artwork(raw: &str) -> bool {
    reqwest::Url::parse(raw).is_ok_and(|url| {
        url.scheme() == "https"
            && url.username().is_empty()
            && url.password().is_none()
            && url
                .host_str()
                .is_some_and(|host| host.ends_with(".mzstatic.com"))
    })
}

fn primary_artist_token(artist: &str) -> &str {
    artist
        .split([',', '&', ';', '/'])
        .next()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| artist.trim())
}

fn artist_matches_relaxed(expected: &str, candidate: &str) -> bool {
    let e = normalize_for_match(expected);
    let c = normalize_for_match(candidate);
    if e.is_empty() || c.is_empty() {
        return false;
    }
    if similarity(&e, &c) >= 0.72 || c.contains(&e) || e.contains(&c) {
        return true;
    }
    let ep = normalize_for_match(primary_artist_token(expected));
    let cp = normalize_for_match(primary_artist_token(candidate));
    !ep.is_empty() && !cp.is_empty() && (ep == cp || similarity(&ep, &cp) >= 0.80)
}

async fn fetch_deezer_cover(http: &Client, track: &Track) -> Option<String> {
    if let Some(raw_id) = crate::providers::parse_deezer_track_id(&track.id) {
        let endpoint = format!("https://api.deezer.com/track/{raw_id}");
        if let Ok(response) = http
            .get(&endpoint)
            .timeout(std::time::Duration::from_secs(5))
            .send()
            .await
        {
            if response.status().is_success() {
                if let Ok(payload) =
                    crate::providers::read_response_json_limited::<serde_json::Value>(
                        response,
                        MAX_MEDIA_JSON_BYTES,
                        "deezer",
                    )
                    .await
                {
                    if payload.get("error").is_none() {
                        if let Some(url) = payload
                            .pointer("/album/cover_xl")
                            .or_else(|| payload.pointer("/album/cover_big"))
                            .and_then(serde_json::Value::as_str)
                            .map(str::trim)
                            .filter(|u| u.starts_with("https://") && !is_deezer_placeholder(u))
                        {
                            return Some(
                                url.replace("e-cdns-images.dzcdn.net", "cdn-images.dzcdn.net"),
                            );
                        }
                    }
                }
            }
        }
    }
    let clean_title = clean_cover_title(&track.title);
    let primary_artist = primary_artist_token(&track.artist);
    let queries = [
        (!track.album.trim().is_empty()).then(|| {
            (
                "https://api.deezer.com/search/album",
                format!("{primary_artist} {}", clean_cover_title(&track.album)),
                true,
            )
        }),
        Some((
            "https://api.deezer.com/search/track",
            format!("{primary_artist} {clean_title}"),
            false,
        )),
    ];
    for (endpoint, query, is_album) in queries.into_iter().flatten() {
        let Ok(response) = http
            .get(endpoint)
            .query(&[("q", query.as_str()), ("limit", "8")])
            .timeout(std::time::Duration::from_secs(5))
            .send()
            .await
        else {
            continue;
        };
        if !response.status().is_success() {
            continue;
        }
        let Ok(payload) = crate::providers::read_response_json_limited::<serde_json::Value>(
            response,
            MAX_MEDIA_JSON_BYTES,
            "deezer",
        )
        .await
        else {
            continue;
        };
        if payload.get("error").is_some() {
            continue;
        }
        let Some(results) = payload.get("data").and_then(serde_json::Value::as_array) else {
            continue;
        };
        let wanted_title = if is_album {
            clean_cover_title(&track.album)
        } else {
            clean_title.clone()
        };
        let eval_candidate =
            |candidate: &serde_json::Value, strict_modifiers: bool| -> Option<String> {
                let artist = candidate
                    .pointer("/artist/name")
                    .and_then(serde_json::Value::as_str)
                    .unwrap_or("");
                let title = candidate
                    .get("title")
                    .and_then(serde_json::Value::as_str)
                    .unwrap_or("");
                if !artist_matches_relaxed(&track.artist, artist) {
                    return None;
                }
                let mod_ok = if strict_modifiers {
                    modifier_versions_match(&wanted_title, title)
                } else {
                    is_base_candidate_compatible(&wanted_title, title)
                };
                if !mod_ok {
                    return None;
                }
                let norm_w = normalize_for_match(&wanted_title);
                let norm_t = normalize_for_match(&clean_cover_title(title));
                if norm_w.is_empty()
                    || norm_t.is_empty()
                    || (similarity(&norm_w, &norm_t) < 0.78
                        && !norm_t.contains(&norm_w)
                        && !norm_w.contains(&norm_t))
                {
                    return None;
                }
                if !is_album {
                    if let (Some(req_dur), Some(cand_dur)) = (
                        track.duration_secs,
                        candidate
                            .get("duration")
                            .and_then(serde_json::Value::as_u64),
                    ) {
                        if req_dur > 0 && cand_dur > 0 && req_dur.abs_diff(cand_dur) > 10 {
                            return None;
                        }
                    }
                }
                let art_obj = if is_album {
                    Some(candidate)
                } else {
                    candidate.get("album")
                }?;
                let url = art_obj
                    .get("cover_xl")
                    .or_else(|| art_obj.get("cover_big"))
                    .and_then(serde_json::Value::as_str)
                    .map(str::trim)
                    .filter(|u| u.starts_with("https://") && !is_deezer_placeholder(u))?;
                Some(url.replace("e-cdns-images.dzcdn.net", "cdn-images.dzcdn.net"))
            };
        let matched = results
            .iter()
            .find_map(|candidate| eval_candidate(candidate, true))
            .or_else(|| {
                results
                    .iter()
                    .find_map(|candidate| eval_candidate(candidate, false))
            });
        if matched.is_some() {
            return matched;
        }
    }
    None
}

async fn fetch_musicbrainz_cover(http: &Client, track: &Track) -> Option<String> {
    let album = clean_cover_title(&track.album);
    if album.is_empty() {
        return None;
    }
    if crate::http::check_host_cooldown("musicbrainz.org").is_some() {
        return None;
    }
    crate::http::pace_musicbrainz_request().await;
    let artist = primary_artist_token(&track.artist);
    let safe_album = album.replace('\\', "\\\\").replace('"', "\\\"");
    let safe_artist = artist.replace('\\', "\\\\").replace('"', "\\\"");
    let query = format!("releasegroup:\"{safe_album}\" AND artist:\"{safe_artist}\"");
    let response = http
        .get("https://musicbrainz.org/ws/2/release-group")
        .header(reqwest::header::USER_AGENT, crate::SONATA_REPO_USER_AGENT)
        .query(&[("query", query.as_str()), ("fmt", "json"), ("limit", "5")])
        .timeout(std::time::Duration::from_secs(5))
        .send()
        .await
        .ok()?;
    if matches!(response.status().as_u16(), 429 | 503) {
        let cooldown = crate::http::parse_retry_after(response.headers())
            .unwrap_or(std::time::Duration::from_secs(15));
        crate::http::record_host_cooldown("musicbrainz.org", cooldown);
        return None;
    }
    if !response.status().is_success() {
        return None;
    }
    let payload: serde_json::Value =
        crate::providers::read_response_json_limited(response, MAX_MEDIA_JSON_BYTES, "musicbrainz")
            .await
            .ok()?;
    let groups = payload.get("release-groups")?.as_array()?;
    let target_album = normalize_for_match(&album);
    let rg_id = groups.iter().find_map(|group| {
        let score = group.get("score")?.as_u64().unwrap_or(0);
        if score < 88 {
            return None;
        }
        let title = group.get("title")?.as_str().unwrap_or("");
        let credit = group
            .get("artist-credit")
            .and_then(serde_json::Value::as_array)
            .and_then(|arr| arr.first())
            .and_then(|c| c.get("name"))
            .and_then(serde_json::Value::as_str)
            .unwrap_or("");
        if !artist_matches_relaxed(&track.artist, credit)
            || similarity(
                &target_album,
                &normalize_for_match(&clean_cover_title(title)),
            ) < 0.78
        {
            return None;
        }
        group.get("id")?.as_str().map(str::to_owned)
    })?;
    let cover_url = format!("https://coverartarchive.org/release-group/{rg_id}/front-500");
    let head = http
        .head(&cover_url)
        .header(reqwest::header::USER_AGENT, crate::SONATA_REPO_USER_AGENT)
        .timeout(std::time::Duration::from_secs(5))
        .send()
        .await
        .ok()?;
    if !head.status().is_success() {
        return None;
    }
    let final_url = head.url().as_str();
    final_url
        .starts_with("https://")
        .then(|| final_url.to_owned())
}

async fn fetch_itunes_cover(http: &Client, track: &Track) -> Option<String> {
    let clean_title = clean_cover_title(&track.title);
    let query = format!("{} {clean_title}", track.artist.trim());
    let response = http
        .get("https://itunes.apple.com/search")
        .query(&[("term", query.as_str()), ("entity", "song"), ("limit", "5")])
        .timeout(std::time::Duration::from_secs(5))
        .send()
        .await
        .ok()?;
    if !response.status().is_success() {
        return None;
    }
    let payload: serde_json::Value =
        crate::providers::read_response_json_limited(response, MAX_MEDIA_JSON_BYTES, "itunes")
            .await
            .ok()?;
    let results = payload.get("results")?.as_array()?;
    let duration_ms = track.duration_secs.map(|s| s.saturating_mul(1000));
    let extract_art = |candidate: &serde_json::Value| -> Option<String> {
        candidate
            .get("artworkUrl100")
            .and_then(serde_json::Value::as_str)
            .filter(|url| is_apple_artwork(url))
            .map(upscale_artwork_url)
    };
    results
        .iter()
        .filter(|candidate| itunes_candidate_matches(candidate, track, duration_ms))
        .find_map(extract_art)
        .or_else(|| {
            results
                .iter()
                .filter(|candidate| {
                    itunes_candidate_matches_with_modifiers(candidate, track, duration_ms, false)
                })
                .find_map(extract_art)
        })
}

fn itunes_candidate_matches(
    candidate: &serde_json::Value,
    track: &Track,
    duration_ms: Option<u64>,
) -> bool {
    itunes_candidate_matches_with_modifiers(candidate, track, duration_ms, true)
}

fn itunes_candidate_matches_with_modifiers(
    candidate: &serde_json::Value,
    track: &Track,
    duration_ms: Option<u64>,
    strict_modifiers: bool,
) -> bool {
    if let Some(expected_ms) = duration_ms {
        if let Some(candidate_duration) = candidate
            .get("trackTimeMillis")
            .and_then(serde_json::Value::as_u64)
        {
            if candidate_duration > 0 && candidate_duration.abs_diff(expected_ms) > 8000 {
                return false;
            }
        }
    }
    let artist = candidate
        .get("artistName")
        .and_then(serde_json::Value::as_str)
        .unwrap_or("");
    let title = candidate
        .get("trackName")
        .and_then(serde_json::Value::as_str)
        .unwrap_or("");
    if [artist, title].iter().any(|text| {
        let lower = text.to_ascii_lowercase();
        ["karaoke", "tribute", "ringtone", "made famous"]
            .iter()
            .any(|blocked| lower.contains(blocked))
    }) {
        return false;
    }
    let modifiers_ok = if strict_modifiers {
        modifier_versions_match(&track.title, title)
    } else {
        is_base_candidate_compatible(&track.title, title)
    };
    if !modifiers_ok {
        return false;
    }
    artist_matches_relaxed(&track.artist, artist)
        && similarity(&clean_cover_title(&track.title), &clean_cover_title(title)) >= 0.78
}

fn clean_cover_title(title: &str) -> String {
    static RE_PAREN: std::sync::OnceLock<Regex> = std::sync::OnceLock::new();
    static RE_DASH: std::sync::OnceLock<Regex> = std::sync::OnceLock::new();
    let without_paren = RE_PAREN
        .get_or_init(|| {
            Regex::new(
                r"(?i)\s*[\[(]\s*(?:official\s+(?:audio|video)|lyrics?|visualizer|(?:ultra\s+|super\s+)?slowed(?:\s*(?:\+|&|and)\s*reverb|\s+down)?|sped\s+up(?:\s*(?:\+|&|and)\s*reverb)?|nightcore|reverb|(?:\d{4}\s+)?remaster(?:ed)?(?:\s+version)?|\d+(?:st|nd|rd|th)\s+anniversary[^)\]]*|(?:deluxe|special|expanded|collector'?s?|bonus\s+track)\s*(?:edition|version)?[^)\]]*|explicit|clean)\s*[\])]",
            )
            .expect("cover title pattern is valid")
        })
        .replace_all(title, " ");
    let without_dash = RE_DASH
        .get_or_init(|| {
            Regex::new(
                r"(?i)\s+-\s+(?:(?:ultra\s+|super\s+)?slowed|sped\s+up|nightcore|remix|edit|radio\s+edit|live|acoustic|instrumental|explicit|clean|deluxe|remaster(?:ed)?).*$",
            )
            .expect("cover title dash pattern is valid")
        })
        .replace(&without_paren, " ");
    without_dash
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ")
}

const VERSION_MODIFIERS: [&str; 6] = [
    "remix",
    "live",
    "acoustic",
    "instrumental",
    "sped up",
    "slowed",
];

fn modifier_versions_match(source: &str, candidate: &str) -> bool {
    VERSION_MODIFIERS
        .iter()
        .all(|keyword| contains_phrase(source, keyword) == contains_phrase(candidate, keyword))
}

fn is_base_candidate_compatible(source: &str, candidate: &str) -> bool {
    let source_has_modifier = VERSION_MODIFIERS
        .iter()
        .any(|keyword| contains_phrase(source, keyword));
    let candidate_has_modifier = VERSION_MODIFIERS
        .iter()
        .any(|keyword| contains_phrase(candidate, keyword));
    source_has_modifier && !candidate_has_modifier
}

fn contains_phrase(text: &str, phrase: &str) -> bool {
    normalize_for_match(text).contains(&normalize_for_match(phrase))
}

fn similarity(left: &str, right: &str) -> f64 {
    let left = normalize_for_match(left).chars().collect::<Vec<_>>();
    let right = normalize_for_match(right).chars().collect::<Vec<_>>();
    let width = left.len().max(right.len());
    if width == 0 {
        return 0.0;
    }
    let mut previous: Vec<usize> = (0..=right.len()).collect();
    let mut current = vec![0; right.len() + 1];
    for (left_index, left_char) in left.iter().enumerate() {
        current[0] = left_index + 1;
        for (right_index, right_char) in right.iter().enumerate() {
            let substitution = previous[right_index] + usize::from(left_char != right_char);
            current[right_index + 1] = substitution
                .min(previous[right_index + 1] + 1)
                .min(current[right_index] + 1);
        }
        std::mem::swap(&mut previous, &mut current);
    }
    1.0 - previous[right.len()] as f64 / width as f64
}

fn normalize_for_match(text: &str) -> String {
    crate::lyrics::norm_words(text)
}

/// Upgrades provider thumbnail URLs (YouTube/Google, Spotify, iTunes, JioSaavn) to high resolution.
pub fn upscale_artwork_url(url: &str) -> String {
    let lower = url.to_ascii_lowercase();
    if lower.contains("googleusercontent.com") || lower.contains("ggpht.com") {
        let base = if let Some(idx) = url.rfind("=w") {
            &url[..idx]
        } else if let Some(idx) = url.rfind("=s") {
            &url[..idx]
        } else {
            url
        };
        return format!("{base}=w1200-h1200-l90-rj");
    }
    if lower.contains("i.scdn.co/image/") {
        return url
            .replace("ab67616d00001e02", "ab67616d0000b273")
            .replace("ab67616d00004851", "ab67616d0000b273");
    }
    if lower.contains("saavncdn.com") {
        let https = if url.starts_with("http://") {
            url.replacen("http://", "https://", 1)
        } else {
            url.to_string()
        };
        return https
            .replace("150x150", "500x500")
            .replace("50x50", "500x500");
    }
    if url.contains("100x100bb") {
        let upgraded = url.replace("100x100bb", "1200x1200bb");
        return if upgraded.starts_with("http://") {
            upgraded.replacen("http://", "https://", 1)
        } else {
            upgraded
        };
    }
    url.to_string()
}

fn contains_ignore_ascii_case(haystack: &str, needle: &[u8]) -> bool {
    haystack
        .as_bytes()
        .windows(needle.len())
        .any(|window| window.eq_ignore_ascii_case(needle))
}

fn is_legacy_cover(url: &str) -> bool {
    contains_ignore_ascii_case(url, b"saavncdn") || contains_ignore_ascii_case(url, b"jiosaavn")
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::providers::ProviderSource;

    #[test]
    fn apple_artwork_requires_a_secure_apple_cdn_url() {
        assert!(is_apple_artwork(
            "https://is1-ssl.mzstatic.com/image/cover.jpg"
        ));
        assert!(!is_apple_artwork(
            "https://mzstatic.com.example.org/cover.jpg"
        ));
        assert!(!is_apple_artwork("https://user@is1.mzstatic.com/cover.jpg"));
        assert!(!is_apple_artwork("http://is1.mzstatic.com/cover.jpg"));
    }

    #[test]
    fn builds_external_now_playing_json() {
        let track = Track {
            id: "abc".into(),
            title: "Midnight".into(),
            artist: "M83".into(),
            album: "HUWD".into(),
            duration_secs: Some(243),
            source: ProviderSource::YouTubeMusic,
            thumbnail_url: Some("https://img.example/1.jpg".into()),
            audio_badge: None,
            liked: false,
            set_video_id: None,
            album_id: None,
            is_explicit: false,
        };
        let v = build_now_playing_json(
            "Playing",
            Some(&track),
            "OPUS 137kbps · HQ",
            65,
            243,
            Some("Waiting in a car"),
            Some("/tmp/art.png"),
            track.thumbnail_url.as_deref(),
        );
        assert_eq!(v["status"], "Playing");
        assert_eq!(v["title"], "Midnight");
        assert_eq!(v["artist"], "M83");
        assert_eq!(v["position"], "1:05");
        assert_eq!(v["duration"], "4:03");
        assert_eq!(v["lyric"], "Waiting in a car");
        assert_eq!(v["art_path"], "/tmp/art.png");
    }

    #[test]
    fn upscales_google_spotify_and_itunes_artwork_urls() {
        assert_eq!(
            upscale_artwork_url("https://lh3.googleusercontent.com/abc=w120-h120-l90-rj"),
            "https://lh3.googleusercontent.com/abc=w1200-h1200-l90-rj"
        );
        assert_eq!(
            upscale_artwork_url("https://yt3.ggpht.com/xyz=s60-c-k-c0x00ffffff-no-rj"),
            "https://yt3.ggpht.com/xyz=w1200-h1200-l90-rj"
        );
        assert_eq!(
            upscale_artwork_url("https://i.scdn.co/image/ab67616d00001e02deadbeef12345678"),
            "https://i.scdn.co/image/ab67616d0000b273deadbeef12345678"
        );
        assert_eq!(
            upscale_artwork_url("https://i.scdn.co/image/ab67616d00004851deadbeef12345678"),
            "https://i.scdn.co/image/ab67616d0000b273deadbeef12345678"
        );
        assert_eq!(
            upscale_artwork_url("http://is1-ssl.mzstatic.com/image/thumb/Music/100x100bb.jpg"),
            "https://is1-ssl.mzstatic.com/image/thumb/Music/1200x1200bb.jpg"
        );
        assert_eq!(
            upscale_artwork_url("https://cdn-images.dzcdn.net/images/cover/abc/1000x1000.jpg"),
            "https://cdn-images.dzcdn.net/images/cover/abc/1000x1000.jpg"
        );
    }

    #[test]
    fn builds_enriched_now_playing_waybar_fields() {
        let track = Track {
            id: "yt_123".into(),
            title: "Resonance".into(),
            artist: "HOME".into(),
            album: "Odyssey".into(),
            duration_secs: Some(212),
            source: ProviderSource::YouTubeMusic,
            thumbnail_url: None,
            audio_badge: None,
            liked: true,
            set_video_id: None,
            album_id: None,
            is_explicit: false,
        };
        let v = build_now_playing_json(
            "Playing",
            Some(&track),
            "AAC 320kbps",
            106,
            212,
            Some("Into the night"),
            None,
            None,
        );
        assert_eq!(v["track_id"], "yt_123");
        assert_eq!(v["is_playing"], true);
        assert_eq!(v["is_paused"], false);
        assert_eq!(v["liked"], true);
        assert_eq!(v["progress_percent"], 50);
        assert_eq!(v["remaining_secs"], 106);
        assert_eq!(v["remaining"], "-1:46");
        assert_eq!(v["text"], "HOME — Resonance");
        assert_eq!(v["alt"], "playing");
        assert_eq!(v["class"], "playing");
        assert!(v["tooltip"].as_str().unwrap().contains("Odyssey"));
        assert!(v["tooltip"].as_str().unwrap().contains("Into the night"));
    }

    #[test]
    fn builds_structured_now_playing_and_lyrics_exports() {
        use crate::lyrics::{LyricLine, LyricVoice, LyricWord, LyricsState};

        let track = Track {
            id: "test-track-1".into(),
            title: "Test Track".into(),
            artist: "Test Artist".into(),
            album: "Test Album".into(),
            duration_secs: Some(120),
            source: ProviderSource::YouTubeMusic,
            thumbnail_url: Some("https://img.example/cover.png".into()),
            audio_badge: Some("AAC · 256 kbps".into()),
            liked: true,
            set_video_id: None,
            album_id: None,
            is_explicit: false,
        };
        let lyrics = LyricsState::Synced(vec![
            LyricLine {
                time_secs: 1.0,
                text: "hello world".into(),
                words: vec![
                    LyricWord {
                        start_secs: 1.0,
                        end_secs: Some(1.6),
                        text: "hello".into(),
                    },
                    LyricWord {
                        start_secs: 1.6,
                        end_secs: Some(2.4),
                        text: "world".into(),
                    },
                ],
                voice: LyricVoice::Lead,
            },
            LyricLine {
                time_secs: 2.5,
                text: "(echo)".into(),
                words: Vec::new(),
                voice: LyricVoice::Counter,
            },
        ]);
        let translations = vec!["merhaba dünya".to_string(), "(yankı)".to_string()];
        let romanizations = vec!["he-lo".to_string(), "(eko)".to_string()];

        let np = NowPlayingExport::build(NowPlayingInput {
            client: "desktop",
            status: "Playing",
            track: Some(&track),
            quality: "AAC · 256 kbps",
            position_secs: 1.8,
            duration_secs: 120.0,
            lyrics: &lyrics,
            lyric_position_secs: 1.8,
            translated_lyrics: Some(&translations),
            romanized_lyrics: Some(&romanizations),
            art_path: Some("/tmp/cover.png"),
            art_url: track.thumbnail_url.as_deref(),
            motion_art_path: Some("/tmp/motion.mp4"),
            motion_art_url: Some("file:///tmp/motion.mp4"),
            ambient_rgb: Some((16, 185, 129)),
        });

        assert_eq!(np.schema_version, NOW_PLAYING_SCHEMA_VERSION);
        assert_eq!(np.client, "desktop");
        assert_eq!(np.source.as_deref(), Some("YTM"));

        let local_track = Track {
            id: "local:%2Fmusic%2Fsong.flac".to_string(),
            title: "Local Song".to_string(),
            artist: "Test Artist".to_string(),
            album: String::new(),
            album_id: None,
            duration_secs: Some(120),
            thumbnail_url: None,
            source: ProviderSource::YouTubeMusic,
            audio_badge: None,
            set_video_id: None,
            liked: false,
            is_explicit: false,
        };
        let np_local = NowPlayingExport::build(NowPlayingInput {
            client: "desktop",
            status: "Playing",
            track: Some(&local_track),
            quality: "FLAC",
            position_secs: 0.0,
            duration_secs: 120.0,
            lyrics: &LyricsState::Idle,
            lyric_position_secs: 0.0,
            translated_lyrics: None,
            romanized_lyrics: None,
            art_path: None,
            art_url: None,
            motion_art_path: None,
            motion_art_url: None,
            ambient_rgb: None,
        });
        assert_eq!(np_local.source.as_deref(), Some("LOC"));
        assert_eq!(
            np.artwork.motion_url.as_deref(),
            Some("file:///tmp/motion.mp4")
        );
        assert_eq!(np.artwork.ambient_hex.as_deref(), Some("#10b981"));
        assert_eq!(np.lyrics.active_index, Some(0));
        let cur = np.lyrics.current.as_ref().expect("active line");
        assert_eq!(cur.text, "hello world");
        assert_eq!(cur.translation.as_deref(), Some("merhaba dünya"));
        assert_eq!(cur.romanization.as_deref(), Some("he-lo"));
        assert_eq!(
            cur.active_word.as_ref().map(|w| w.text.as_str()),
            Some("world")
        );
        let next = np.lyrics.next.as_ref().expect("next preview");
        assert!(next.is_counter_voice);
        assert!(next.is_background);

        let le = LyricsExport::build(
            "desktop",
            Some(&track),
            &lyrics,
            1.8,
            Some(&translations),
            Some(&romanizations),
        );
        assert_eq!(le.schema_version, NOW_PLAYING_SCHEMA_VERSION);
        assert!(le.is_synced);
        assert_eq!(le.active_index, Some(0));
        assert_eq!(le.lines.len(), 2);
        assert_eq!(le.lines[0].words.len(), 2);
        assert!(le.lines[1].is_counter_voice);
        assert!(le.lines[1].is_background);
    }

    #[test]
    fn extracts_apple_motion_video_url_from_album_html() {
        let mvod_html = r#"<script type="application/json">{"editorialVideo":{"motionDetailSquare":{"video":"https:\/\/mvod.itunes.apple.com\/itunes-assets\/HLSVideo211\/v4\/ab\/cd\/ef\/playlist.m3u8"}}}</script>"#;
        assert_eq!(
            extract_apple_motion_video_url(mvod_html).as_deref(),
            Some(
                "https://mvod.itunes.apple.com/itunes-assets/HLSVideo211/v4/ab/cd/ef/playlist.m3u8"
            )
        );

        let fallback_html = r#"{"editorialVideo":{"motionSquareVideo1x1":{"hls":"https://cdn.apple.com/video/album_motion.m3u8?token=abc"}}}"#;
        assert_eq!(
            extract_apple_motion_video_url(fallback_html).as_deref(),
            Some("https://cdn.apple.com/video/album_motion.m3u8?token=abc")
        );

        assert_eq!(
            extract_apple_motion_video_url("<html><body>no video</body></html>"),
            None
        );
    }

    #[test]
    fn selects_fast_avc1_hls_variant_over_4k_hevc_and_iframes() {
        let master = "#EXTM3U\n\
            #EXT-X-VERSION:6\n\
            #EXT-X-I-FRAME-STREAM-INF:AVERAGE-BANDWIDTH=89715,CODECS=\"avc1.64001f\",RESOLUTION=486x486,URI=\"https://mvod.itunes.apple.com/itunes-assets/486x486_iframes.m3u8\"\n\
            #EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=12400000,CODECS=\"hvc1.2.4.L150.B0\",RESOLUTION=2160x2160,FRAME-RATE=24.000\n\
            https://mvod.itunes.apple.com/itunes-assets/2160x2160_hevc.m3u8\n\
            #EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=780000,CODECS=\"avc1.64001f\",RESOLUTION=486x486,FRAME-RATE=24.000\n\
            https://mvod.itunes.apple.com/itunes-assets/486x486_avc.m3u8\n\
            #EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=2900000,CODECS=\"avc1.640028\",RESOLUTION=1080x1080,FRAME-RATE=24.000\n\
            https://mvod.itunes.apple.com/itunes-assets/1080x1080_avc.m3u8\n";
        assert_eq!(
            select_fast_hls_variant_url(master).as_deref(),
            Some("https://mvod.itunes.apple.com/itunes-assets/486x486_avc.m3u8")
        );
    }

    #[test]
    fn extract_apple_motion_video_url_handles_multibyte_chars_at_window_boundary() {
        // Place multi-byte Turkish, Russian, and emoji characters straddling byte offset `start + 1500`.
        let prefix = "editorialVideo".to_string();
        let filler_len = 1500 - prefix.len() - 1;
        let padding = "a".repeat(filler_len);
        let multibyte_tail = "ğüşöçıЖЯ🎵";

        let no_url_payload = format!("{prefix}{padding}{multibyte_tail}");
        assert_eq!(extract_apple_motion_video_url(&no_url_payload), None);

        let with_url_payload = format!(
            "{prefix} türkçe русский 🎶 https://cdn.apple.com/video/motion.m3u8 {padding}{multibyte_tail}"
        );
        assert_eq!(
            extract_apple_motion_video_url(&with_url_payload).as_deref(),
            Some("https://cdn.apple.com/video/motion.m3u8")
        );
    }

    #[test]
    fn clean_cover_title_strips_year_remasters_and_editions() {
        assert_eq!(
            clean_cover_title("Hotel California (2013 Remaster)"),
            "Hotel California"
        );
        assert_eq!(
            clean_cover_title("Album (40th Anniversary Expanded Edition)"),
            "Album"
        );
        assert_eq!(clean_cover_title("Song [Deluxe Edition]"), "Song");
        assert_eq!(clean_cover_title("Terranova (Slowed Down)"), "Terranova");
        assert_eq!(
            clean_cover_title("Night Drive (Slowed + Reverb)"),
            "Night Drive"
        );
        assert_eq!(clean_cover_title("Terranova - Slowed Down"), "Terranova");
        assert_eq!(clean_cover_title("Pulse - Sped Up"), "Pulse");
    }

    #[test]
    fn itunes_candidate_matches_allows_base_cover_fallback_for_modified_titles() {
        let slowed_track = Track {
            id: "testVidId01".to_owned(),
            title: "Terranova (Slowed Down)".to_owned(),
            artist: "Test Artist".to_owned(),
            album: String::new(),
            duration_secs: None,
            thumbnail_url: None,
            source: ProviderSource::YouTubeMusic,
            audio_badge: None,
            set_video_id: None,
            liked: false,
            album_id: None,
            is_explicit: false,
        };
        let base_cand = serde_json::json!({
            "artistName": "Test Artist",
            "trackName": "Terranova",
            "trackTimeMillis": 180_000u64,
        });
        let slowed_cand = serde_json::json!({
            "artistName": "Test Artist",
            "trackName": "Terranova (Slowed Down)",
            "trackTimeMillis": 210_000u64,
        });
        let karaoke_cand = serde_json::json!({
            "artistName": "Test Artist Karaoke",
            "trackName": "Terranova",
            "trackTimeMillis": 180_000u64,
        });
        assert!(itunes_candidate_matches(&slowed_cand, &slowed_track, None));
        assert!(!itunes_candidate_matches(&base_cand, &slowed_track, None));
        assert!(itunes_candidate_matches_with_modifiers(
            &base_cand,
            &slowed_track,
            None,
            false
        ));
        assert!(!itunes_candidate_matches_with_modifiers(
            &karaoke_cand,
            &slowed_track,
            None,
            false
        ));
    }

    #[tokio::test]
    async fn resolve_fallback_artwork_url_uses_ytimg_for_valid_ytm_id() {
        let track = Track {
            id: "testVidId01".to_owned(),
            title: "".to_owned(),
            artist: "".to_owned(),
            album: String::new(),
            duration_secs: None,
            thumbnail_url: None,
            source: ProviderSource::YouTubeMusic,
            audio_badge: None,
            set_video_id: None,
            liked: false,
            album_id: None,
            is_explicit: false,
        };
        let http = Client::new();
        let resolved = resolve_fallback_artwork_url(&http, None, &track).await;
        assert_eq!(
            resolved,
            Some((
                "https://i.ytimg.com/vi/testVidId01/hqdefault.jpg".to_owned(),
                "ytm".to_owned()
            ))
        );
    }
}
