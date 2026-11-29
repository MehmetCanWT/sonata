//! Typed Tauri v2 IPC layer bridging `BackendHandle` / `DesktopSnapshot` to the React webview.
//!
//! 1. **DTO Projections**: Serializes core/runtime snapshot structures (`UiSnapshotDto`, `ProgressTickDto`,
//!    `BackendStreamEvent`) while stripping raw in-memory frame buffers and secret scrobbler fields.
//! 2. **Streaming State**: Deduplicates snapshots so 40ms `position_secs` playback ticks only emit lightweight
//!    ~10Hz `ProgressTickDto` events over `tauri::ipc::Channel`.
//! 3. **Commands**: Exposes `dispatch_cmd`, settings persistence, platform identification, and frameless
//!    window controls to the frontend.

use crate::backend::{BackendCmd, BackendHandle, DesktopSnapshot, NavTarget, UiWindowCmd};
use crate::settings::DesktopSettings;
use serde::{Deserialize, Serialize};
use sonata_core::lyrics::{LyricLine, LyricVoice, LyricsState};
use sonata_core::player::RepeatMode;
use sonata_core::playlists::PersonalPlaylist;
use sonata_core::providers::hifi::VideoQualityStream;
use sonata_core::providers::servers::{
    ServerHealthReport, ServerKind, ServerLibrary, ServerProfile, ServerSpeedTestReport,
};
use sonata_core::providers::ytmusic::{
    AlbumDetail, ArtistPage, HomeCard, HomeCardKind, HomeShelf, MoodCategoryTile, MoodChip,
    RichSearchResult, YtAccountProfile,
};
use sonata_core::providers::{Playlist, ProviderSource, Track};
use sonata_core::stats::{StatsSummary, StatsWindow};
use sonata_core::updater::UpdateCheckResult;
use sonata_runtime::auth::BrowserOption;
use sonata_runtime::config::{
    sanitize_audio_device, sanitize_eq_bands, AppConfig, CustomEqPreset, NormalizationMode,
    ProviderMode, EQ_BAND_COUNT,
};
use sonata_runtime::connect::{PairedDeviceInfo, PendingPairRequest};
use sonata_runtime::discord::DiscordRpcStatus;
use sonata_runtime::downloads::{DownloadedCollection, DownloadedTrack};
use sonata_runtime::i18n::AppLanguage;
use sonata_runtime::player::{AudioOutputDevice, AudioPipelineTelemetry, MixingState};
use std::collections::{BTreeMap, HashMap};
use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use tauri::ipc::Channel;
use tauri::{AppHandle, Manager, State};

pub const MINI_WINDOW_WIDTH: f64 = 392.0;
pub const MINI_WINDOW_HEIGHT: f64 = 132.0;
pub const MINI_WINDOW_MIN_WIDTH: f64 = 340.0;
pub const MINI_WINDOW_MIN_HEIGHT: f64 = 118.0;
pub const FULL_WINDOW_MIN_WIDTH: f64 = 780.0;
pub const FULL_WINDOW_MIN_HEIGHT: f64 = 540.0;
pub const FULL_WINDOW_DEFAULT_WIDTH: f64 = 1280.0;
pub const FULL_WINDOW_DEFAULT_HEIGHT: f64 = 820.0;

#[derive(Debug, Clone, Copy, PartialEq)]
pub struct SavedWindowBounds {
    pub width: f64,
    pub height: f64,
    pub x: Option<i32>,
    pub y: Option<i32>,
    pub maximized: bool,
}

pub struct AppState {
    pub backend: BackendHandle,
    pub win_tx: tokio::sync::mpsc::UnboundedSender<UiWindowCmd>,
    pub settings: Mutex<DesktopSettings>,
    pub mini_restore_bounds: Mutex<Option<SavedWindowBounds>>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(tag = "kind")]
pub enum NavTargetDto {
    Home,
    Explore,
    Radio,
    Library,
    History,
    Stats,
    Search,
    Queue,
    Playlist {
        id: String,
    },
    Album {
        id: String,
    },
    Artist {
        id: String,
    },
    MoodCategory {
        title: String,
        browse_id: String,
        params: String,
    },
    ShelfDetail {
        title: String,
    },
    Settings,
}

impl From<&NavTarget> for NavTargetDto {
    fn from(nav: &NavTarget) -> Self {
        match nav {
            NavTarget::Home => Self::Home,
            NavTarget::Explore => Self::Explore,
            NavTarget::Radio => Self::Radio,
            NavTarget::Library => Self::Library,
            NavTarget::History => Self::History,
            NavTarget::Stats => Self::Stats,
            NavTarget::Search => Self::Search,
            NavTarget::Queue => Self::Queue,
            NavTarget::Playlist(id) => Self::Playlist { id: id.clone() },
            NavTarget::Album(id) => Self::Album { id: id.clone() },
            NavTarget::Artist(id) => Self::Artist { id: id.clone() },
            NavTarget::MoodCategory {
                title,
                browse_id,
                params,
            } => Self::MoodCategory {
                title: title.clone(),
                browse_id: browse_id.clone(),
                params: params.clone(),
            },
            NavTarget::ShelfDetail { title } => Self::ShelfDetail {
                title: title.clone(),
            },
            NavTarget::Settings => Self::Settings,
        }
    }
}

impl From<NavTargetDto> for NavTarget {
    fn from(nav: NavTargetDto) -> Self {
        match nav {
            NavTargetDto::Home => Self::Home,
            NavTargetDto::Explore => Self::Explore,
            NavTargetDto::Radio => Self::Radio,
            NavTargetDto::Library => Self::Library,
            NavTargetDto::History => Self::History,
            NavTargetDto::Stats => Self::Stats,
            NavTargetDto::Search => Self::Search,
            NavTargetDto::Queue => Self::Queue,
            NavTargetDto::Playlist { id } => Self::Playlist(id),
            NavTargetDto::Album { id } => Self::Album(id),
            NavTargetDto::Artist { id } => Self::Artist(id),
            NavTargetDto::MoodCategory {
                title,
                browse_id,
                params,
            } => Self::MoodCategory {
                title,
                browse_id,
                params,
            },
            NavTargetDto::ShelfDetail { title } => Self::ShelfDetail { title },
            NavTargetDto::Settings => Self::Settings,
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub struct UiBrowserOptionDto {
    pub id: String,
    pub label: String,
    pub detected: bool,
}

impl From<&BrowserOption> for UiBrowserOptionDto {
    fn from(b: &BrowserOption) -> Self {
        Self {
            id: b.id.to_string(),
            label: b.label.to_string(),
            detected: b.detected,
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub struct UiYtAccountProfileDto {
    pub name: Option<String>,
    pub handle: Option<String>,
    pub avatar_url: Option<String>,
}

impl From<&YtAccountProfile> for UiYtAccountProfileDto {
    fn from(p: &YtAccountProfile) -> Self {
        Self {
            name: (!p.name.is_empty()).then(|| p.name.clone()),
            handle: p.handle.clone(),
            avatar_url: p.avatar_url.clone(),
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct UiHomeCardDto {
    pub id: String,
    pub title: String,
    pub subtitle: String,
    pub thumbnail_url: Option<String>,
    pub kind: String,
    pub is_playlist: bool,
    pub is_album: bool,
    pub is_artist: bool,
    pub source: ProviderSource,
    pub browse_params: Option<String>,
    pub track: Option<Track>,
}

impl From<&HomeCard> for UiHomeCardDto {
    fn from(c: &HomeCard) -> Self {
        let source = c
            .track
            .as_ref()
            .map(|t| t.source)
            .unwrap_or(ProviderSource::YouTubeMusic);
        let kind = match c.kind {
            HomeCardKind::Playlist => "Playlist",
            HomeCardKind::Album => "Album",
            HomeCardKind::Artist => "Artist",
            HomeCardKind::Song => "Song",
            HomeCardKind::Video => "Video",
            HomeCardKind::Mood => "Mood",
        };
        Self {
            id: c.id.clone(),
            title: c.title.clone(),
            subtitle: c.subtitle.clone(),
            thumbnail_url: c.thumbnail_url.clone(),
            kind: kind.to_string(),
            is_playlist: c.kind == HomeCardKind::Playlist,
            is_album: c.kind == HomeCardKind::Album,
            is_artist: c.kind == HomeCardKind::Artist,
            source,
            browse_params: None,
            track: c.track.clone(),
        }
    }
}

impl From<UiHomeCardDto> for HomeCard {
    fn from(c: UiHomeCardDto) -> Self {
        let kind = match c.kind.as_str() {
            "Artist" => HomeCardKind::Artist,
            "Album" => HomeCardKind::Album,
            "Song" => HomeCardKind::Song,
            "Video" => HomeCardKind::Video,
            "Mood" => HomeCardKind::Mood,
            "Playlist" => HomeCardKind::Playlist,
            _ if c.is_artist => HomeCardKind::Artist,
            _ if c.is_album => HomeCardKind::Album,
            _ => HomeCardKind::Playlist,
        };
        Self {
            kind,
            id: c.id,
            title: c.title,
            subtitle: c.subtitle,
            thumbnail_url: c.thumbnail_url,
            track: c.track,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct UiHomeShelfDto {
    pub title: String,
    pub cards: Vec<UiHomeCardDto>,
    pub tracks: Vec<Track>,
}

impl From<&HomeShelf> for UiHomeShelfDto {
    fn from(s: &HomeShelf) -> Self {
        Self {
            title: s.title.clone(),
            cards: s.cards.iter().map(UiHomeCardDto::from).collect(),
            tracks: s.tracks.clone(),
        }
    }
}

impl From<UiHomeShelfDto> for HomeShelf {
    fn from(s: UiHomeShelfDto) -> Self {
        Self {
            title: s.title,
            cards: s.cards.into_iter().map(HomeCard::from).collect(),
            tracks: s.tracks,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct UiMoodChipDto {
    pub title: String,
    pub params: String,
}

impl From<&MoodChip> for UiMoodChipDto {
    fn from(c: &MoodChip) -> Self {
        Self {
            title: c.label.clone(),
            params: c.params.clone(),
        }
    }
}

impl From<UiMoodChipDto> for MoodChip {
    fn from(c: UiMoodChipDto) -> Self {
        Self {
            label: c.title,
            params: c.params,
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub struct UiMoodCategoryTileDto {
    pub title: String,
    pub browse_id: String,
    pub params: String,
    pub color: Option<String>,
}

impl From<&MoodCategoryTile> for UiMoodCategoryTileDto {
    fn from(t: &MoodCategoryTile) -> Self {
        let (r, g, b) = t.accent_rgb;
        Self {
            title: t.title.clone(),
            browse_id: t.browse_id.clone(),
            params: t.params.clone(),
            color: Some(format!("#{r:02x}{g:02x}{b:02x}")),
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub struct UiAlbumDetailDto {
    pub id: String,
    pub title: String,
    pub artist: String,
    pub artist_id: Option<String>,
    pub year: Option<String>,
    pub thumbnail_url: Option<String>,
    pub tracks: Vec<Track>,
    pub description: Option<String>,
    pub audio_playlist_id: Option<String>,
    pub is_saved: bool,
}

impl From<&AlbumDetail> for UiAlbumDetailDto {
    fn from(a: &AlbumDetail) -> Self {
        let (artist, artist_id) = a
            .artists
            .first()
            .cloned()
            .unwrap_or_else(|| (a.subtitle.clone(), None));
        Self {
            id: a.id.clone(),
            title: a.title.clone(),
            artist,
            artist_id,
            year: a.year.clone(),
            thumbnail_url: a.cover_url.clone(),
            tracks: a.tracks.clone(),
            description: a.duration_text.clone(),
            audio_playlist_id: a.playlist_id.clone(),
            is_saved: a.saved,
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub struct UiArtistPageDto {
    pub id: String,
    pub name: String,
    pub description: Option<String>,
    pub thumbnail_url: Option<String>,
    pub banner_url: Option<String>,
    pub subscribers: Option<String>,
    pub top_tracks: Vec<Track>,
    pub albums: Vec<UiHomeCardDto>,
    pub singles: Vec<UiHomeCardDto>,
    pub playlists: Vec<UiHomeCardDto>,
    pub related_artists: Vec<UiHomeCardDto>,
}

impl From<&ArtistPage> for UiArtistPageDto {
    fn from(a: &ArtistPage) -> Self {
        let mut albums = Vec::new();
        let mut singles = Vec::new();
        let mut playlists = Vec::new();
        for card in &a.releases {
            let dto = UiHomeCardDto::from(card);
            let sub_low = card.subtitle.to_ascii_lowercase();
            if card.kind == HomeCardKind::Playlist {
                playlists.push(dto);
            } else if sub_low.contains("single") || sub_low.contains("ep") {
                singles.push(dto);
            } else {
                albums.push(dto);
            }
        }
        Self {
            id: a.id.clone(),
            name: a.name.clone(),
            description: a.description.clone(),
            thumbnail_url: a.thumbnail_url.clone(),
            banner_url: a.thumbnail_url.clone(),
            subscribers: a
                .subscribers
                .clone()
                .or_else(|| a.monthly_listeners.clone()),
            top_tracks: a.popular_tracks.clone(),
            albums,
            singles,
            playlists,
            related_artists: a.related_artists.iter().map(UiHomeCardDto::from).collect(),
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub struct UiRichSearchResultDto {
    pub top_result: Option<UiHomeCardDto>,
    pub top_track: Option<Track>,
    pub songs: Vec<Track>,
    pub albums: Vec<UiHomeCardDto>,
    pub artists: Vec<UiHomeCardDto>,
    pub playlists: Vec<UiHomeCardDto>,
}

impl From<&RichSearchResult> for UiRichSearchResultDto {
    fn from(r: &RichSearchResult) -> Self {
        Self {
            top_result: r
                .artists
                .first()
                .or_else(|| r.albums.first())
                .map(UiHomeCardDto::from),
            top_track: r.songs.first().cloned(),
            songs: r.songs.clone(),
            albums: r.albums.iter().map(UiHomeCardDto::from).collect(),
            artists: r.artists.iter().map(UiHomeCardDto::from).collect(),
            playlists: r.playlists.iter().map(UiHomeCardDto::from).collect(),
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub struct UiTimedWordDto {
    pub text: String,
    pub start_ms: u64,
    pub end_ms: u64,
}

#[derive(Debug, Clone, Serialize)]
pub struct UiTimedLineDto {
    pub text: String,
    pub start_ms: u64,
    pub end_ms: u64,
    pub words: Vec<UiTimedWordDto>,
    pub speaker: Option<String>,
    pub background: bool,
}

fn is_parenthesized_bg(text: &str) -> bool {
    let trimmed = text.trim();
    trimmed.starts_with('(') && trimmed.ends_with(')') && trimmed.len() > 2
}

fn timed_line_from(line: &LyricLine, next_line_start_ms: Option<u64>) -> UiTimedLineDto {
    let start_ms = (line.time_secs.max(0.0) * 1000.0).round() as u64;
    let is_bg = is_parenthesized_bg(&line.text);
    let mut words = Vec::with_capacity(line.words.len());
    for (idx, w) in line.words.iter().enumerate() {
        let ws = (w.start_secs.max(0.0) * 1000.0).round() as u64;
        let next_word_start = line
            .words
            .get(idx + 1)
            .map(|nw| (nw.start_secs.max(0.0) * 1000.0).round() as u64);
        let explicit_end = w
            .end_secs
            .map(|e| (e.max(0.0) * 1000.0).round() as u64)
            .filter(|&e| e > ws);
        let we = explicit_end.unwrap_or_else(|| {
            if let Some(nw_start) = next_word_start {
                if nw_start > ws {
                    nw_start.clamp(ws + 100, ws + 2400)
                } else {
                    ws + 260
                }
            } else if let Some(nl_start) = next_line_start_ms {
                if nl_start > ws {
                    nl_start.clamp(ws + 180, ws + 2600)
                } else {
                    ws + 450
                }
            } else {
                ws + 450
            }
        });
        words.push(UiTimedWordDto {
            text: w.text.clone(),
            start_ms: ws,
            end_ms: we,
        });
    }

    let end_ms = if let Some(last) = words.last() {
        last.end_ms.max(start_ms + 200)
    } else if is_bg {
        let natural_end =
            start_ms + ((line.text.trim().chars().count() as u64) * 85).clamp(1400, 3600);
        if let Some(nl_start) = next_line_start_ms {
            if nl_start > start_ms + 250 {
                natural_end.min(nl_start)
            } else {
                natural_end
            }
        } else {
            natural_end
        }
    } else if let Some(nl_start) = next_line_start_ms {
        if nl_start > start_ms {
            nl_start.clamp(start_ms + 300, start_ms + 8000)
        } else {
            start_ms + 3200
        }
    } else {
        start_ms + 3200
    };

    UiTimedLineDto {
        text: line.text.clone(),
        start_ms,
        end_ms,
        words,
        speaker: match line.voice {
            LyricVoice::Lead => Some("Lead".to_string()),
            LyricVoice::Counter => Some("Counter".to_string()),
        },
        background: is_bg,
    }
}

impl From<&LyricLine> for UiTimedLineDto {
    fn from(line: &LyricLine) -> Self {
        timed_line_from(line, None)
    }
}

#[derive(Debug, Clone, Serialize)]
#[serde(tag = "kind")]
pub enum UiLyricsDto {
    Empty,
    Loading,
    Synced { lines: Vec<UiTimedLineDto> },
    Plain { text: String },
    Unavailable,
}

impl From<&LyricsState> for UiLyricsDto {
    fn from(l: &LyricsState) -> Self {
        match l {
            LyricsState::Idle => Self::Empty,
            LyricsState::Loading => Self::Loading,
            LyricsState::Synced(lines) => {
                let converted = lines
                    .iter()
                    .enumerate()
                    .map(|(idx, line)| {
                        let is_bg = is_parenthesized_bg(&line.text);
                        let next_start_ms = if is_bg {
                            lines.get(idx + 1)
                        } else {
                            lines[idx + 1..]
                                .iter()
                                .find(|nl| !is_parenthesized_bg(&nl.text))
                        }
                        .map(|nl| (nl.time_secs.max(0.0) * 1000.0).round() as u64);
                        timed_line_from(line, next_start_ms)
                    })
                    .collect();
                Self::Synced { lines: converted }
            }
            LyricsState::Plain(lines) => Self::Plain {
                text: lines.join("\n"),
            },
            LyricsState::NotFound => Self::Unavailable,
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub struct UiScrobbleStatusDto {
    pub lastfm_enabled: bool,
    pub lastfm_configured: bool,
    pub lastfm_username: String,
    pub lastfm_api_key: String,
    pub listenbrainz_enabled: bool,
    pub listenbrainz_configured: bool,
    pub listenbrainz_username: String,
    pub last_error: Option<String>,
}

#[derive(Debug, Clone, Serialize)]
pub struct UiStatsTopTrackDto {
    pub title: String,
    pub artist: String,
    pub play_count: u64,
    pub total_secs: u64,
}

#[derive(Debug, Clone, Serialize)]
pub struct UiStatsTopArtistDto {
    pub artist: String,
    pub play_count: u64,
    pub total_secs: u64,
}

#[derive(Debug, Clone, Serialize)]
pub struct UiStatsSummaryDto {
    pub total_plays: u64,
    pub total_listening_secs: u64,
    pub unique_tracks: u64,
    pub unique_artists: u64,
    pub top_tracks: Vec<UiStatsTopTrackDto>,
    pub top_artists: Vec<UiStatsTopArtistDto>,
}

impl From<&StatsSummary> for UiStatsSummaryDto {
    fn from(s: &StatsSummary) -> Self {
        Self {
            total_plays: s.total_plays,
            total_listening_secs: s.total_minutes.saturating_mul(60),
            unique_tracks: s.unique_tracks,
            unique_artists: s.unique_artists,
            top_tracks: s
                .top_tracks
                .iter()
                .map(|t| UiStatsTopTrackDto {
                    title: t.title.clone(),
                    artist: t.artist.clone(),
                    play_count: t.plays,
                    total_secs: t.minutes.saturating_mul(60),
                })
                .collect(),
            top_artists: s
                .top_artists
                .iter()
                .map(|a| UiStatsTopArtistDto {
                    artist: a.artist.clone(),
                    play_count: a.plays,
                    total_secs: a.minutes.saturating_mul(60),
                })
                .collect(),
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub struct UiUpdateCheckDto {
    pub current_version: String,
    pub latest_version: String,
    pub update_available: bool,
    pub release_url: String,
    pub notes: Option<String>,
}

impl From<&UpdateCheckResult> for UiUpdateCheckDto {
    fn from(u: &UpdateCheckResult) -> Self {
        Self {
            current_version: u.current_version.clone(),
            latest_version: u.latest_version.clone(),
            update_available: u.update_available,
            release_url: u.release_url.clone(),
            notes: (!u.release_notes.is_empty()).then(|| u.release_notes.clone()),
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub struct AudioOutputDeviceDto {
    pub name: String,
    pub description: String,
}

impl From<&AudioOutputDevice> for AudioOutputDeviceDto {
    fn from(d: &AudioOutputDevice) -> Self {
        Self {
            name: d.name.clone(),
            description: d.description.clone(),
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub struct AudioPipelineDto {
    pub source_label: String,
    pub delivery: String,
    pub codec: Option<String>,
    pub bitrate_kbps: Option<u32>,
    pub input_sample_rate_hz: Option<u32>,
    pub input_bit_depth: Option<u8>,
    pub input_channels: Option<u32>,
    pub output_sample_rate_hz: Option<u32>,
    pub output_bit_depth: Option<u8>,
    pub output_channels: Option<u32>,
    pub resampled: bool,
    pub current_ao: Option<String>,
    pub configured_device: String,
    pub active_device: String,
    pub device_fallback_active: bool,
    pub audio_exclusive: bool,
    pub exclusive_supported: bool,
}

impl From<&AudioPipelineTelemetry> for AudioPipelineDto {
    fn from(p: &AudioPipelineTelemetry) -> Self {
        let delivery = match p.delivery.as_str() {
            "offline" => "offline",
            "cached" => "cached",
            _ => "stream",
        }
        .to_string();
        Self {
            source_label: p.source_label.clone(),
            delivery,
            codec: p.codec.clone(),
            bitrate_kbps: p.bitrate_kbps,
            input_sample_rate_hz: p.input_sample_rate_hz,
            input_bit_depth: p.input_bit_depth,
            input_channels: p.input_channels,
            output_sample_rate_hz: p.output_sample_rate_hz,
            output_bit_depth: p.output_bit_depth,
            output_channels: p.output_channels,
            resampled: p.resampled,
            current_ao: p.current_ao.clone(),
            configured_device: p.configured_device.clone(),
            active_device: p.active_device.clone(),
            device_fallback_active: p.device_fallback_active,
            audio_exclusive: p.audio_exclusive,
            exclusive_supported: p.exclusive_supported,
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub struct MixingStateDto {
    pub active: bool,
    pub kind: String,
    pub outgoing_title: String,
    pub incoming_title: String,
    pub progress: f32,
    pub duration_secs: f64,
    pub out_bpm: Option<f64>,
    pub in_bpm: Option<f64>,
    pub current_tempo_ratio: f64,
    pub loop_bars: Option<u8>,
}

impl From<&MixingState> for MixingStateDto {
    fn from(m: &MixingState) -> Self {
        Self {
            active: m.active,
            kind: m.kind.clone(),
            outgoing_title: m.outgoing_title.clone(),
            incoming_title: m.incoming_title.clone(),
            progress: m.progress,
            duration_secs: m.duration_secs,
            out_bpm: m.out_bpm,
            in_bpm: m.in_bpm,
            current_tempo_ratio: m.current_tempo_ratio,
            loop_bars: m.loop_bars,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct CustomEqPresetDto {
    pub name: String,
    pub bands_db: [f32; EQ_BAND_COUNT],
}

impl From<&CustomEqPreset> for CustomEqPresetDto {
    fn from(p: &CustomEqPreset) -> Self {
        Self {
            name: p.name.clone(),
            bands_db: sanitize_eq_bands(p.bands_db),
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub struct UiConfigDto {
    pub language: AppLanguage,
    pub volume: u8,
    pub shuffle: bool,
    pub repeat_mode: RepeatMode,
    pub autoplay: bool,
    pub provider_mode: ProviderMode,
    pub hifi_substitution: bool,
    pub jiosaavn_enabled: bool,
    pub cache_limit_gb: u8,
    pub motion_covers: bool,
    pub reduce_motion: bool,
    pub preferred_browser: Option<String>,
    pub desktop_ytm_browser: Option<String>,
    pub downloads_dir: Option<String>,
    pub downloads_limit_gb: u8,
    pub discord_rpc_enabled: bool,
    pub playback_speed: f64,
    pub skip_silence: bool,
    pub lyrics_translate: bool,
    pub lyrics_romanize: bool,
    pub video_quality: String,
    pub scrobble_servers_to_ytm: bool,
    pub personal_only_mode: bool,
    pub local_music_enabled: bool,
    pub local_music_dirs: Vec<String>,
    pub gapless_enabled: bool,
    pub crossfade_secs: u8,
    pub automix_enabled: bool,
    pub eq_enabled: bool,
    pub eq_bands_db: [f32; EQ_BAND_COUNT],
    pub custom_eq_presets: Vec<CustomEqPresetDto>,
    pub device_auto_eq_enabled: bool,
    pub device_eq_profiles: BTreeMap<String, String>,
    pub normalization_mode: NormalizationMode,
    pub audio_device: String,
    pub audio_exclusive: bool,
    pub connect_enabled: bool,
    pub connect_device_name: String,
}

fn default_true() -> bool {
    true
}

fn sanitize_eq_bands_slice(bands: &[f32]) -> [f32; EQ_BAND_COUNT] {
    let mut fixed = [0.0_f32; EQ_BAND_COUNT];
    for (dst, src) in fixed.iter_mut().zip(bands.iter().copied()) {
        *dst = src;
    }
    sanitize_eq_bands(fixed)
}

impl From<&AppConfig> for UiConfigDto {
    fn from(c: &AppConfig) -> Self {
        Self {
            language: c.language,
            volume: c.volume,
            shuffle: c.shuffle,
            repeat_mode: c.repeat_mode,
            autoplay: c.autoplay,
            provider_mode: c.provider_mode,
            hifi_substitution: c.hifi_substitution,
            jiosaavn_enabled: c.jiosaavn_enabled,
            cache_limit_gb: c.cache_limit_gb,
            motion_covers: c.motion_covers,
            reduce_motion: c.reduce_motion,
            preferred_browser: c.preferred_browser.clone(),
            desktop_ytm_browser: c.desktop_ytm_browser.clone(),
            downloads_dir: c
                .downloads_dir
                .as_ref()
                .map(|p| p.to_string_lossy().into_owned()),
            downloads_limit_gb: c.downloads_limit_gb,
            discord_rpc_enabled: c.discord_rpc_enabled,
            playback_speed: c.playback_speed,
            skip_silence: c.skip_silence,
            lyrics_translate: c.lyrics_translate,
            lyrics_romanize: c.lyrics_romanize,
            video_quality: c.video_quality.clone(),
            scrobble_servers_to_ytm: c.scrobble_servers_to_ytm,
            personal_only_mode: c.personal_only_mode,
            local_music_enabled: c.local_music_enabled,
            local_music_dirs: c
                .local_music_dirs
                .iter()
                .map(|p| p.to_string_lossy().into_owned())
                .collect(),
            gapless_enabled: c.gapless_enabled,
            crossfade_secs: c.crossfade_secs,
            automix_enabled: c.automix_enabled,
            eq_enabled: c.eq_enabled,
            eq_bands_db: sanitize_eq_bands(c.eq_bands_db),
            custom_eq_presets: c
                .custom_eq_presets
                .iter()
                .map(CustomEqPresetDto::from)
                .collect(),
            device_auto_eq_enabled: c.device_auto_eq_enabled,
            device_eq_profiles: c.device_eq_profiles.clone(),
            normalization_mode: c.normalization_mode,
            audio_device: sanitize_audio_device(&c.audio_device),
            audio_exclusive: c.audio_exclusive,
            connect_enabled: c.connect_enabled,
            connect_device_name: c.connect_device_name.clone(),
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub struct UiSnapshotDto {
    pub config: UiConfigDto,
    pub active_nav: NavTargetDto,
    pub status_line: String,
    pub available_browsers: Vec<UiBrowserOptionDto>,
    pub signed_in_browser: Option<String>,
    pub user_profile: Option<UiYtAccountProfileDto>,
    pub user_avatar_path: Option<String>,
    pub signing_in: bool,
    pub sign_in_error: Option<String>,
    pub ytm_playlists: Vec<Playlist>,
    pub library_albums: Vec<UiHomeCardDto>,
    pub library_artists: Vec<UiHomeCardDto>,
    pub library_extras_loading: bool,
    pub home_chips: Vec<UiMoodChipDto>,
    pub active_home_chip: Option<UiMoodChipDto>,
    pub home_shelves: Vec<UiHomeShelfDto>,
    pub home_loading: bool,
    pub home_error: Option<String>,
    pub explore_shelves: Vec<UiHomeShelfDto>,
    pub mood_tiles: Vec<UiMoodCategoryTileDto>,
    pub explore_loading: bool,
    pub mood_page_title: String,
    pub mood_page_shelves: Vec<UiHomeShelfDto>,
    pub mood_page_loading: bool,
    pub shelf_detail: Option<UiHomeShelfDto>,
    pub radio_shelves: Vec<UiHomeShelfDto>,
    pub radio_loading: bool,
    pub history_tracks: Vec<Track>,
    pub history_loading: bool,
    pub last_played_tracks: Vec<Track>,
    pub recent_searches: Vec<String>,
    pub search_suggestions: Vec<String>,
    pub search_query: String,
    pub search_results: Vec<Track>,
    pub search_rich: UiRichSearchResultDto,
    pub search_loading: bool,
    pub playlist_id: Option<String>,
    pub playlist_heading: String,
    pub playlist_subtitle: String,
    pub playlist_cover_url: Option<String>,
    pub playlist_editable: bool,
    pub playlist_tracks: Vec<Track>,
    pub playlist_loading: bool,
    pub album_detail: Option<UiAlbumDetailDto>,
    pub album_loading: bool,
    pub album_error: Option<String>,
    pub artist_page: Option<UiArtistPageDto>,
    pub artist_banner_url: Option<String>,
    pub artist_loading: bool,
    pub artist_error: Option<String>,
    pub liked_track_ids: Vec<String>,
    pub queue: Vec<Track>,
    pub current_index: Option<usize>,
    pub paused: bool,
    pub muted: bool,
    pub position_secs: f64,
    pub duration_secs: f64,
    pub volume: u8,
    pub shuffle: bool,
    pub repeat: RepeatMode,
    pub autoplay: bool,
    pub stream_badge: String,
    pub upgrading_quality: bool,
    pub loading_track: bool,
    pub playback_speed: f64,
    pub skip_silence: bool,
    pub bit_transparent_dsp: bool,
    pub audio_devices: Vec<AudioOutputDeviceDto>,
    pub audio_pipeline: AudioPipelineDto,
    pub sleep_timer_remaining_secs: Option<u64>,
    pub video_mode: bool,
    pub video_loading: bool,
    pub has_music_video_candidate: bool,
    pub available_video_qualities: Vec<String>,
    pub lyrics: UiLyricsDto,
    pub lyrics_offset_ms: i32,
    pub translated_lyrics: Option<Vec<String>>,
    pub romanized_lyrics: Option<Vec<String>>,
    pub art_path: Option<String>,
    pub ambient_rgb: (u8, u8, u8),
    pub has_motion_cover: bool,
    pub motion_cover_path: Option<String>,
    pub spotify_notice: Option<String>,
    pub update_info: Option<UiUpdateCheckDto>,
    pub checking_updates: bool,
    pub downloaded_tracks: Vec<DownloadedTrack>,
    pub downloaded_collections: Vec<DownloadedCollection>,
    pub downloaded_track_ids: Vec<String>,
    pub downloading_track_ids: Vec<String>,
    pub downloads_total_bytes: u64,
    pub discord_status: String,
    pub server_profiles: Vec<ServerProfile>,
    pub server_statuses: HashMap<String, String>,
    pub server_health: HashMap<String, ServerHealthReport>,
    pub server_speed_tests: HashMap<String, ServerSpeedTestReport>,
    pub server_speed_testing: Vec<String>,
    pub active_server_id: Option<String>,
    pub server_libraries: Vec<ServerLibrary>,
    pub server_artists: Vec<UiHomeCardDto>,
    pub server_albums: Vec<UiHomeCardDto>,
    pub server_playlists: Vec<Playlist>,
    pub server_tracks: Vec<Track>,
    pub server_current_folder: Option<String>,
    pub server_loading: bool,
    pub server_test_result: Option<Result<String, String>>,
    pub local_tracks: Vec<Track>,
    pub local_scanning: bool,
    pub personal_playlists: Vec<PersonalPlaylist>,
    pub scrobble_status: UiScrobbleStatusDto,
    pub stats_window: StatsWindow,
    pub stats_summary: UiStatsSummaryDto,
    pub stats_loading: bool,
    pub connect_running: bool,
    pub connect_http_port: Option<u16>,
    pub connect_pin: Option<String>,
    pub connect_paired_devices: Vec<PairedDeviceInfo>,
    pub connect_pending_pair: Option<PendingPairRequest>,
    pub connect_error: Option<String>,
    pub automix_models_ready: bool,
    pub automix_models_downloading: bool,
    pub automix_models_total_bytes: u64,
    pub automix_models_error: Option<String>,
    pub mixing_state: Option<MixingStateDto>,
}

fn sanitize_server_profile(profile: &ServerProfile) -> ServerProfile {
    let mut clean = profile.clone();
    clean.password = None;
    clean.api_key = None;
    clean.access_token = None;
    clean.bearer_token = None;
    clean
}

fn format_discord_status(status: &DiscordRpcStatus, lang: AppLanguage) -> String {
    let s = sonata_runtime::i18n::strings(lang);
    match status {
        DiscordRpcStatus::Disabled => s.disabled.to_string(),
        DiscordRpcStatus::Disconnected => s.discord_waiting.to_string(),
        DiscordRpcStatus::Connecting => s.discord_connecting.to_string(),
        DiscordRpcStatus::Connected { .. } => s.discord_connected.to_string(),
        DiscordRpcStatus::Error(err) => err.clone(),
    }
}

impl From<&DesktopSnapshot> for UiSnapshotDto {
    fn from(s: &DesktopSnapshot) -> Self {
        Self {
            config: UiConfigDto::from(&s.config),
            active_nav: NavTargetDto::from(&s.active_nav),
            status_line: s.status_line.clone(),
            available_browsers: s
                .available_browsers
                .iter()
                .map(UiBrowserOptionDto::from)
                .collect(),
            signed_in_browser: s.signed_in_browser.clone(),
            user_profile: s.user_profile.as_ref().map(UiYtAccountProfileDto::from),
            user_avatar_path: s
                .user_avatar_path
                .as_ref()
                .map(|p| p.to_string_lossy().into_owned()),
            signing_in: s.signing_in,
            sign_in_error: s.sign_in_error.clone(),
            ytm_playlists: s.ytm_playlists.clone(),
            library_albums: s.library_albums.iter().map(UiHomeCardDto::from).collect(),
            library_artists: s.library_artists.iter().map(UiHomeCardDto::from).collect(),
            library_extras_loading: s.library_extras_loading,
            home_chips: s.home_chips.iter().map(UiMoodChipDto::from).collect(),
            active_home_chip: s.active_home_chip.as_ref().map(UiMoodChipDto::from),
            home_shelves: s.home_shelves.iter().map(UiHomeShelfDto::from).collect(),
            home_loading: s.home_loading,
            home_error: s.home_error.clone(),
            explore_shelves: s.explore_shelves.iter().map(UiHomeShelfDto::from).collect(),
            mood_tiles: s
                .mood_tiles
                .iter()
                .map(UiMoodCategoryTileDto::from)
                .collect(),
            explore_loading: s.explore_loading,
            mood_page_title: s.mood_page_title.clone(),
            mood_page_shelves: s
                .mood_page_shelves
                .iter()
                .map(UiHomeShelfDto::from)
                .collect(),
            mood_page_loading: s.mood_page_loading,
            shelf_detail: s.shelf_detail.as_ref().map(UiHomeShelfDto::from),
            radio_shelves: s.radio_shelves.iter().map(UiHomeShelfDto::from).collect(),
            radio_loading: s.radio_loading,
            history_tracks: s.history_tracks.clone(),
            history_loading: s.history_loading,
            last_played_tracks: s.last_played_tracks.clone(),
            recent_searches: s.recent_searches.clone(),
            search_suggestions: s.search_suggestions.clone(),
            search_query: s.search_query.clone(),
            search_results: s.search_results.clone(),
            search_rich: UiRichSearchResultDto::from(&s.search_rich),
            search_loading: s.search_loading,
            playlist_id: s.playlist_id.clone(),
            playlist_heading: s.playlist_heading.clone(),
            playlist_subtitle: s.playlist_subtitle.clone(),
            playlist_cover_url: s.playlist_cover_url.clone(),
            playlist_editable: s.playlist_editable,
            playlist_tracks: s.playlist_tracks.clone(),
            playlist_loading: s.playlist_loading,
            album_detail: s.album_detail.as_ref().map(UiAlbumDetailDto::from),
            album_loading: s.album_loading,
            album_error: s.album_error.clone(),
            artist_page: s.artist_page.as_ref().map(UiArtistPageDto::from),
            artist_banner_url: s.artist_banner_url.clone(),
            artist_loading: s.artist_loading,
            artist_error: s.artist_error.clone(),
            liked_track_ids: s.liked_track_ids.iter().cloned().collect(),
            queue: s.queue.clone(),
            current_index: s.current_index,
            paused: s.paused,
            muted: s.muted,
            position_secs: s.position_secs,
            duration_secs: s.duration_secs,
            volume: s.volume,
            shuffle: s.shuffle,
            repeat: s.repeat,
            autoplay: s.autoplay,
            stream_badge: s.stream_badge.clone(),
            upgrading_quality: s.upgrading_quality,
            loading_track: s.loading_track,
            playback_speed: s.playback_speed,
            skip_silence: s.skip_silence,
            bit_transparent_dsp: s.bit_transparent_dsp,
            audio_devices: s
                .audio_devices
                .iter()
                .map(AudioOutputDeviceDto::from)
                .collect(),
            audio_pipeline: AudioPipelineDto::from(&s.audio_pipeline),
            sleep_timer_remaining_secs: s.sleep_timer_remaining_secs,
            video_mode: s.video_mode,
            video_loading: s.video_loading,
            has_music_video_candidate: s.music_video_candidate.is_some(),
            available_video_qualities: s
                .available_video_qualities
                .iter()
                .map(|q: &VideoQualityStream| q.quality_label.clone())
                .collect(),
            lyrics: UiLyricsDto::from(&s.lyrics),
            lyrics_offset_ms: s.lyrics_offset_ms,
            translated_lyrics: s.translated_lyrics.clone(),
            romanized_lyrics: s.romanized_lyrics.clone(),
            art_path: s
                .art_path
                .as_ref()
                .map(|p| p.to_string_lossy().into_owned()),
            ambient_rgb: s.ambient_rgb,
            has_motion_cover: s.motion_cover_path.is_some(),
            motion_cover_path: s
                .motion_cover_path
                .as_ref()
                .map(|p| p.to_string_lossy().into_owned()),
            spotify_notice: s.spotify_notice.clone(),
            update_info: s.update_info.as_ref().map(UiUpdateCheckDto::from),
            checking_updates: s.checking_updates,
            downloaded_tracks: s.downloaded_tracks.clone(),
            downloaded_collections: s.downloaded_collections.clone(),
            downloaded_track_ids: s.downloaded_track_ids.iter().cloned().collect(),
            downloading_track_ids: s.downloading_track_ids.iter().cloned().collect(),
            downloads_total_bytes: s.downloads_total_bytes,
            discord_status: format_discord_status(&s.discord_status, s.config.language),
            server_profiles: s
                .server_profiles
                .iter()
                .map(sanitize_server_profile)
                .collect(),
            server_statuses: s.server_statuses.clone(),
            server_health: s.server_health.clone(),
            server_speed_tests: s.server_speed_tests.clone(),
            server_speed_testing: s.server_speed_testing.iter().cloned().collect(),
            active_server_id: s.active_server_id.clone(),
            server_libraries: s.server_libraries.clone(),
            server_artists: s.server_artists.iter().map(UiHomeCardDto::from).collect(),
            server_albums: s.server_albums.iter().map(UiHomeCardDto::from).collect(),
            server_playlists: s.server_playlists.clone(),
            server_tracks: s.server_tracks.clone(),
            server_current_folder: s.server_current_folder.clone(),
            server_loading: s.server_loading,
            server_test_result: s.server_test_result.clone(),
            local_tracks: s.local_scan.tracks.clone(),
            local_scanning: s.local_scanning,
            personal_playlists: s.personal_playlists.clone(),
            scrobble_status: UiScrobbleStatusDto {
                lastfm_enabled: s.scrobble_status.lastfm_enabled,
                lastfm_configured: s.scrobble_status.lastfm_configured,
                lastfm_username: s.scrobble_status.lastfm_username.clone(),
                lastfm_api_key: s.scrobble_status.lastfm_api_key.clone(),
                listenbrainz_enabled: s.scrobble_status.listenbrainz_enabled,
                listenbrainz_configured: s.scrobble_status.listenbrainz_configured,
                listenbrainz_username: s.scrobble_status.listenbrainz_username.clone(),
                last_error: s.scrobble_status.last_error.clone(),
            },
            stats_window: s.stats_window,
            stats_summary: UiStatsSummaryDto::from(&s.stats_summary),
            stats_loading: s.stats_loading,
            connect_running: s.connect_running,
            connect_http_port: s.connect_http_port,
            connect_pin: s.connect_pin.clone(),
            connect_paired_devices: s.connect_paired_devices.clone(),
            connect_pending_pair: s.connect_pending_pair.clone(),
            connect_error: s.connect_error.clone(),
            automix_models_ready: s.automix_models_ready,
            automix_models_downloading: s.automix_models_downloading,
            automix_models_total_bytes: s.automix_models_total_bytes,
            automix_models_error: s.automix_models_error.clone(),
            mixing_state: s.mixing_state.as_ref().map(MixingStateDto::from),
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub struct ProgressTickDto {
    pub position_secs: f64,
    pub duration_secs: f64,
    pub paused: bool,
    pub loading_track: bool,
    pub playback_speed: f64,
}

#[derive(Debug, Clone, Serialize)]
#[serde(tag = "type", content = "data")]
pub enum BackendStreamEvent {
    Snapshot(Box<UiSnapshotDto>),
    Progress(ProgressTickDto),
}

#[derive(Debug, Deserialize)]
#[serde(tag = "type")]
pub enum BackendCmdDto {
    Navigate {
        target: NavTargetDto,
    },
    OpenCollection {
        id: String,
        title: String,
        subtitle: String,
        thumbnail_url: Option<String>,
        editable: bool,
    },
    OpenArtist {
        id: String,
    },
    OpenArtistByName {
        name: String,
    },
    OpenAlbum {
        album_id: Option<String>,
        title: String,
        artist: String,
        thumbnail_url: Option<String>,
    },
    OpenMoodCategory {
        title: String,
        browse_id: String,
        params: String,
    },
    OpenMoodByTitle {
        title: String,
    },
    OpenShelfDetail {
        shelf: UiHomeShelfDto,
    },
    SelectHomeChip {
        chip: Option<UiMoodChipDto>,
    },
    RefreshActivePlaylist,
    RefreshHome,
    RefreshExplore,
    RefreshRadio,
    RefreshLibrary,
    RefreshHistory,
    RefreshAccount,
    StartTrackRadio {
        track: Track,
    },
    StartQuickRadio,
    SignInWithBrowser {
        browser_id: String,
    },
    ClearSignInError,
    SignOut,
    FetchSearchSuggestions {
        query: String,
    },
    Search {
        query: String,
    },
    PlayTracks {
        tracks: Vec<Track>,
        start_index: usize,
        shuffle: bool,
    },
    PlayQueueIndex {
        index: usize,
    },
    PlayTrackNext {
        track: Track,
    },
    AddTrackToQueue {
        track: Track,
    },
    RemoveFromQueue {
        index: usize,
    },
    MoveQueueItem {
        from: usize,
        to: usize,
    },
    ClearQueue,
    ShuffleQueue,
    TogglePause,
    SetPaused {
        paused: bool,
    },
    Stop,
    NextTrack,
    PrevTrack,
    SeekAbsolute {
        secs: f64,
    },
    SeekRelative {
        secs: f64,
    },
    SetVolume {
        volume: u8,
    },
    ToggleMute,
    ToggleShuffle,
    SetShuffle {
        shuffle: bool,
    },
    CycleRepeat,
    SetRepeat {
        mode: RepeatMode,
    },
    ToggleAutoplay,
    ToggleHiFi,
    ToggleJioSaavn,
    TogglePersonalOnlyMode,
    ToggleLocalMusicEnabled,
    AddLocalMusicDir {
        path: String,
    },
    RemoveLocalMusicDir {
        path: String,
    },
    ScanLocalMusic,
    ToggleAttributePersonalToYtm,
    StepCacheLimit {
        up: bool,
    },
    ToggleMotionCovers,
    ToggleReduceMotion,
    SetLanguage {
        language: AppLanguage,
    },
    SetPlaybackSpeed {
        speed: f64,
    },
    ToggleSkipSilence,
    SetSleepTimer {
        minutes: Option<u64>,
    },
    ToggleLyricsTranslate,
    ToggleLyricsRomanize,
    SetLyricsOffset {
        offset_ms: i32,
    },
    StepLyricsOffset {
        delta_ms: i32,
    },
    SetVideoMode {
        enabled: bool,
    },
    SetVideoQuality {
        quality: String,
    },
    ToggleLike {
        track: Track,
    },
    DislikeTrack {
        track: Track,
    },
    ToggleSaveAlbum,
    ToggleSavePlaylist {
        id: String,
        title: String,
        thumbnail_url: Option<String>,
        save: bool,
    },
    CreateYtmPlaylist {
        name: String,
    },
    CreatePersonalPlaylist {
        name: String,
    },
    SaveQueueAsPersonalPlaylist {
        name: String,
    },
    ImportPersonalPlaylist {
        content: String,
        fallback_name: String,
    },
    DeduplicatePersonalPlaylist {
        id: String,
    },
    ExportPlaylist {
        name: String,
        tracks: Vec<Track>,
        format: String,
    },
    DeletePersonalPlaylist {
        id: String,
    },
    EditPlaylist {
        playlist_id: String,
        title: Option<String>,
    },
    AddTrackToPlaylist {
        track: Track,
        playlist_id: String,
        playlist_name: String,
    },
    AddTrackToPersonalPlaylist {
        track: Track,
        playlist_id: String,
    },
    RemoveTrackFromPlaylist {
        index: usize,
    },
    ClickLinkSpotify,
    CheckForUpdates,
    RefreshDownloads,
    DownloadTrack {
        track: Track,
        collection_id: Option<String>,
        collection_title: Option<String>,
    },
    RemoveDownloadedTrack {
        track_id: String,
    },
    DownloadCollection {
        collection_id: String,
        title: String,
        source: ProviderSource,
        artwork_url: Option<String>,
        tracks: Vec<Track>,
    },
    RemoveDownloadedCollection {
        collection_id: String,
    },
    SetDownloadsDir {
        path: Option<String>,
    },
    StepDownloadsLimit {
        up: bool,
    },
    ClearAllDownloads,
    ToggleDiscordRpc,
    RefreshServers,
    SaveServerProfile {
        id: Option<String>,
        name: String,
        kind: ServerKind,
        base_url: String,
        username: Option<String>,
        password: Option<String>,
        api_key: Option<String>,
        bearer_token: Option<String>,
        #[serde(default)]
        allow_insecure_lan_http: bool,
    },
    TestServerDraft {
        name: String,
        kind: ServerKind,
        base_url: String,
        username: Option<String>,
        password: Option<String>,
        api_key: Option<String>,
        bearer_token: Option<String>,
        #[serde(default)]
        allow_insecure_lan_http: bool,
    },
    ProbeServerHealth {
        id: String,
    },
    RunServerSpeedTest {
        id: String,
    },
    ToggleServerEnabled {
        id: String,
    },
    RemoveServerProfile {
        id: String,
    },
    SelectServer {
        server_id: String,
    },
    SetWindowAddress {
        addr: Option<String>,
    },
    SetUiCompact {
        compact: bool,
    },
    ToggleGapless,
    SetCrossfade {
        secs: u8,
    },
    ToggleAutomix,
    DownloadAutomixModels,
    DeleteAutomixModels,
    SetEqualizer {
        enabled: bool,
        bands_db: Vec<f32>,
        #[serde(default = "default_true")]
        persist: bool,
    },
    SaveCustomEqPreset {
        name: String,
        bands_db: Vec<f32>,
    },
    DeleteCustomEqPreset {
        name: String,
    },
    SetDeviceAutoEqEnabled {
        enabled: bool,
    },
    SetDeviceEqProfile {
        device: String,
        preset: Option<String>,
    },
    SetNormalizationMode {
        mode: NormalizationMode,
    },
    SetAudioDevice {
        device: String,
    },
    SetAudioExclusive {
        enabled: bool,
    },
    RefreshAudioDevices,
    SaveScrobbleConfig {
        lastfm_enabled: bool,
        lastfm_api_key: String,
        lastfm_api_secret: Option<String>,
        lastfm_session_key: Option<String>,
        lastfm_username: String,
        listenbrainz_enabled: bool,
        listenbrainz_token: Option<String>,
        listenbrainz_username: String,
    },
    ClearScrobbleBackend {
        lastfm: bool,
        listenbrainz: bool,
    },
    LoadListeningStats {
        window: StatsWindow,
    },
    ToggleConnect,
    SetConnectDeviceName {
        name: String,
    },
    RegenerateConnectPin,
    UnpairConnectDevice {
        device_id: String,
    },
    ApproveConnectPair {
        request_id: String,
    },
    RejectConnectPair {
        request_id: String,
    },
}

impl From<BackendCmdDto> for BackendCmd {
    fn from(cmd: BackendCmdDto) -> Self {
        match cmd {
            BackendCmdDto::Navigate { target } => Self::Navigate(target.into()),
            BackendCmdDto::OpenCollection {
                id,
                title,
                subtitle,
                thumbnail_url,
                editable,
            } => Self::OpenCollection {
                id,
                title,
                subtitle,
                thumbnail_url,
                editable,
            },
            BackendCmdDto::OpenArtist { id } => Self::OpenArtist(id),
            BackendCmdDto::OpenArtistByName { name } => Self::OpenArtistByName(name),
            BackendCmdDto::OpenAlbum {
                album_id,
                title,
                artist,
                thumbnail_url,
            } => Self::OpenAlbum {
                album_id,
                title,
                artist,
                thumbnail_url,
            },
            BackendCmdDto::OpenMoodCategory {
                title,
                browse_id,
                params,
            } => Self::OpenMoodCategory {
                title,
                browse_id,
                params,
            },
            BackendCmdDto::OpenMoodByTitle { title } => Self::OpenMoodByTitle(title),
            BackendCmdDto::OpenShelfDetail { shelf } => Self::OpenShelfDetail(shelf.into()),
            BackendCmdDto::SelectHomeChip { chip } => Self::SelectHomeChip(chip.map(Into::into)),
            BackendCmdDto::RefreshActivePlaylist => Self::RefreshActivePlaylist,
            BackendCmdDto::RefreshHome => Self::RefreshHome,
            BackendCmdDto::RefreshExplore => Self::RefreshExplore,
            BackendCmdDto::RefreshRadio => Self::RefreshRadio,
            BackendCmdDto::RefreshLibrary => Self::RefreshLibrary,
            BackendCmdDto::RefreshHistory => Self::RefreshHistory,
            BackendCmdDto::RefreshAccount => Self::RefreshAccount,
            BackendCmdDto::StartTrackRadio { track } => Self::StartTrackRadio(track),
            BackendCmdDto::StartQuickRadio => Self::StartQuickRadio,
            BackendCmdDto::SignInWithBrowser { browser_id } => Self::SignInWithBrowser(browser_id),
            BackendCmdDto::ClearSignInError => Self::ClearSignInError,
            BackendCmdDto::SignOut => Self::SignOut,
            BackendCmdDto::FetchSearchSuggestions { query } => Self::FetchSearchSuggestions(query),
            BackendCmdDto::Search { query } => Self::Search(query),
            BackendCmdDto::PlayTracks {
                tracks,
                start_index,
                shuffle,
            } => Self::PlayTracks {
                tracks,
                start_index,
                shuffle,
            },
            BackendCmdDto::PlayQueueIndex { index } => Self::PlayQueueIndex(index),
            BackendCmdDto::PlayTrackNext { track } => Self::PlayTrackNext(track),
            BackendCmdDto::AddTrackToQueue { track } => Self::AddTrackToQueue(track),
            BackendCmdDto::RemoveFromQueue { index } => Self::RemoveFromQueue(index),
            BackendCmdDto::MoveQueueItem { from, to } => Self::MoveQueueItem { from, to },
            BackendCmdDto::ClearQueue => Self::ClearQueue,
            BackendCmdDto::ShuffleQueue => Self::ShuffleQueue,
            BackendCmdDto::TogglePause => Self::TogglePause,
            BackendCmdDto::SetPaused { paused } => Self::SetPaused(paused),
            BackendCmdDto::Stop => Self::Stop,
            BackendCmdDto::NextTrack => Self::NextTrack,
            BackendCmdDto::PrevTrack => Self::PrevTrack,
            BackendCmdDto::SeekAbsolute { secs } => Self::SeekAbsolute(secs),
            BackendCmdDto::SeekRelative { secs } => Self::SeekRelative(secs),
            BackendCmdDto::SetVolume { volume } => Self::SetVolume(volume),
            BackendCmdDto::ToggleMute => Self::ToggleMute,
            BackendCmdDto::ToggleShuffle => Self::ToggleShuffle,
            BackendCmdDto::SetShuffle { shuffle } => Self::SetShuffle(shuffle),
            BackendCmdDto::CycleRepeat => Self::CycleRepeat,
            BackendCmdDto::SetRepeat { mode } => Self::SetRepeat(mode),
            BackendCmdDto::ToggleAutoplay => Self::ToggleAutoplay,
            BackendCmdDto::ToggleHiFi => Self::ToggleHiFi,
            BackendCmdDto::ToggleJioSaavn => Self::ToggleJioSaavn,
            BackendCmdDto::TogglePersonalOnlyMode => Self::TogglePersonalOnlyMode,
            BackendCmdDto::ToggleLocalMusicEnabled => Self::ToggleLocalMusicEnabled,
            BackendCmdDto::AddLocalMusicDir { path } => Self::AddLocalMusicDir(PathBuf::from(path)),
            BackendCmdDto::RemoveLocalMusicDir { path } => {
                Self::RemoveLocalMusicDir(PathBuf::from(path))
            }
            BackendCmdDto::ScanLocalMusic => Self::ScanLocalMusic,
            BackendCmdDto::ToggleAttributePersonalToYtm => Self::ToggleAttributePersonalToYtm,
            BackendCmdDto::StepCacheLimit { up } => Self::StepCacheLimit(up),
            BackendCmdDto::ToggleMotionCovers => Self::ToggleMotionCovers,
            BackendCmdDto::ToggleReduceMotion => Self::ToggleReduceMotion,
            BackendCmdDto::SetLanguage { language } => Self::SetLanguage(language),
            BackendCmdDto::SetPlaybackSpeed { speed } => Self::SetPlaybackSpeed(speed),
            BackendCmdDto::ToggleSkipSilence => Self::ToggleSkipSilence,
            BackendCmdDto::SetSleepTimer { minutes } => Self::SetSleepTimer(minutes),
            BackendCmdDto::ToggleLyricsTranslate => Self::ToggleLyricsTranslate,
            BackendCmdDto::ToggleLyricsRomanize => Self::ToggleLyricsRomanize,
            BackendCmdDto::SetLyricsOffset { offset_ms } => Self::SetLyricsOffset { offset_ms },
            BackendCmdDto::StepLyricsOffset { delta_ms } => Self::StepLyricsOffset { delta_ms },
            BackendCmdDto::SetVideoMode { enabled } => Self::SetVideoMode(enabled),
            BackendCmdDto::SetVideoQuality { quality } => Self::SetVideoQuality(quality),
            BackendCmdDto::ToggleLike { track } => Self::ToggleLike(track),
            BackendCmdDto::DislikeTrack { track } => Self::DislikeTrack(track),
            BackendCmdDto::ToggleSaveAlbum => Self::ToggleSaveAlbum,
            BackendCmdDto::ToggleSavePlaylist {
                id,
                title,
                thumbnail_url,
                save,
            } => Self::ToggleSavePlaylist {
                id,
                title,
                thumbnail_url,
                save,
            },
            BackendCmdDto::CreateYtmPlaylist { name } => Self::CreateYtmPlaylist(name),
            BackendCmdDto::CreatePersonalPlaylist { name } => Self::CreatePersonalPlaylist(name),
            BackendCmdDto::SaveQueueAsPersonalPlaylist { name } => {
                Self::SaveQueueAsPersonalPlaylist(name)
            }
            BackendCmdDto::ImportPersonalPlaylist {
                content,
                fallback_name,
            } => Self::ImportPersonalPlaylist {
                content,
                fallback_name,
            },
            BackendCmdDto::DeduplicatePersonalPlaylist { id } => {
                Self::DeduplicatePersonalPlaylist(id)
            }
            BackendCmdDto::ExportPlaylist {
                name,
                tracks,
                format,
            } => Self::ExportPlaylist {
                name,
                tracks,
                format,
            },
            BackendCmdDto::DeletePersonalPlaylist { id } => Self::DeletePersonalPlaylist(id),
            BackendCmdDto::EditPlaylist { playlist_id, title } => Self::EditPlaylist {
                playlist_id,
                title,
                cover_path: None,
            },
            BackendCmdDto::AddTrackToPlaylist {
                track,
                playlist_id,
                playlist_name,
            } => Self::AddTrackToPlaylist {
                track,
                playlist_id,
                playlist_name,
            },
            BackendCmdDto::AddTrackToPersonalPlaylist { track, playlist_id } => {
                Self::AddTrackToPersonalPlaylist { track, playlist_id }
            }
            BackendCmdDto::RemoveTrackFromPlaylist { index } => {
                Self::RemoveTrackFromPlaylist(index)
            }
            BackendCmdDto::ClickLinkSpotify => Self::ClickLinkSpotify,
            BackendCmdDto::CheckForUpdates => Self::CheckForUpdates,
            BackendCmdDto::RefreshDownloads => Self::RefreshDownloads,
            BackendCmdDto::DownloadTrack {
                track,
                collection_id,
                collection_title,
            } => {
                let collection =
                    collection_id.map(|id| sonata_runtime::downloads::DownloadCollectionRef {
                        collection_id: id,
                        title: collection_title.unwrap_or_default(),
                        source: track.source,
                        artwork_url: track.thumbnail_url.clone(),
                        position: 0,
                    });
                Self::DownloadTrack { track, collection }
            }
            BackendCmdDto::RemoveDownloadedTrack { track_id } => {
                Self::RemoveDownloadedTrack(track_id)
            }
            BackendCmdDto::DownloadCollection {
                collection_id,
                title,
                source,
                artwork_url,
                tracks,
            } => Self::DownloadCollection {
                collection_id,
                title,
                source,
                artwork_url,
                tracks,
            },
            BackendCmdDto::RemoveDownloadedCollection { collection_id } => {
                Self::RemoveDownloadedCollection(collection_id)
            }
            BackendCmdDto::SetDownloadsDir { path } => {
                Self::SetDownloadsDir(path.map(PathBuf::from))
            }
            BackendCmdDto::StepDownloadsLimit { up } => Self::StepDownloadsLimit(up),
            BackendCmdDto::ClearAllDownloads => Self::ClearAllDownloads,
            BackendCmdDto::ToggleDiscordRpc => Self::ToggleDiscordRpc,
            BackendCmdDto::RefreshServers => Self::RefreshServers,
            BackendCmdDto::SaveServerProfile {
                id,
                name,
                kind,
                base_url,
                username,
                password,
                api_key,
                bearer_token,
                allow_insecure_lan_http,
            } => Self::SaveServerProfile {
                id,
                name,
                kind,
                base_url,
                username,
                password,
                api_key,
                bearer_token,
                share: None,
                domain: None,
                local_mount_path: None,
                allow_insecure_lan_http,
            },
            BackendCmdDto::TestServerDraft {
                name,
                kind,
                base_url,
                username,
                password,
                api_key,
                bearer_token,
                allow_insecure_lan_http,
            } => Self::TestServerDraft {
                name,
                kind,
                base_url,
                username,
                password,
                api_key,
                bearer_token,
                share: None,
                domain: None,
                local_mount_path: None,
                allow_insecure_lan_http,
            },
            BackendCmdDto::ProbeServerHealth { id } => Self::ProbeServerHealth(id),
            BackendCmdDto::RunServerSpeedTest { id } => Self::RunServerSpeedTest(id),
            BackendCmdDto::ToggleServerEnabled { id } => Self::ToggleServerEnabled(id),
            BackendCmdDto::RemoveServerProfile { id } => Self::RemoveServerProfile(id),
            BackendCmdDto::SelectServer { server_id } => Self::SelectServer {
                server_id,
                library_id: None,
                folder_path: None,
            },
            BackendCmdDto::SetWindowAddress { addr } => Self::SetWindowAddress(addr),
            BackendCmdDto::SetUiCompact { compact } => Self::SetUiCompact(compact),
            BackendCmdDto::ToggleGapless => Self::ToggleGapless,
            BackendCmdDto::SetCrossfade { secs } => Self::SetCrossfade(secs),
            BackendCmdDto::ToggleAutomix => Self::ToggleAutomix,
            BackendCmdDto::DownloadAutomixModels => Self::DownloadAutomixModels,
            BackendCmdDto::DeleteAutomixModels => Self::DeleteAutomixModels,
            BackendCmdDto::SetEqualizer {
                enabled,
                bands_db,
                persist,
            } => Self::SetEqualizer {
                enabled,
                bands_db: sanitize_eq_bands_slice(&bands_db),
                persist,
            },
            BackendCmdDto::SaveCustomEqPreset { name, bands_db } => Self::SaveCustomEqPreset {
                name,
                bands_db: sanitize_eq_bands_slice(&bands_db),
            },
            BackendCmdDto::DeleteCustomEqPreset { name } => Self::DeleteCustomEqPreset { name },
            BackendCmdDto::SetDeviceAutoEqEnabled { enabled } => {
                Self::SetDeviceAutoEqEnabled { enabled }
            }
            BackendCmdDto::SetDeviceEqProfile { device, preset } => {
                Self::SetDeviceEqProfile { device, preset }
            }
            BackendCmdDto::SetNormalizationMode { mode } => Self::SetNormalizationMode(mode),
            BackendCmdDto::SetAudioDevice { device } => Self::SetAudioDevice { device },
            BackendCmdDto::SetAudioExclusive { enabled } => Self::SetAudioExclusive { enabled },
            BackendCmdDto::RefreshAudioDevices => Self::RefreshAudioDevices,
            BackendCmdDto::SaveScrobbleConfig {
                lastfm_enabled,
                lastfm_api_key,
                lastfm_api_secret,
                lastfm_session_key,
                lastfm_username,
                listenbrainz_enabled,
                listenbrainz_token,
                listenbrainz_username,
            } => Self::SaveScrobbleConfig {
                lastfm_enabled,
                lastfm_api_key,
                lastfm_api_secret,
                lastfm_session_key,
                lastfm_username,
                listenbrainz_enabled,
                listenbrainz_token,
                listenbrainz_username,
            },
            BackendCmdDto::ClearScrobbleBackend {
                lastfm,
                listenbrainz,
            } => Self::ClearScrobbleBackend {
                lastfm,
                listenbrainz,
            },
            BackendCmdDto::LoadListeningStats { window } => Self::LoadListeningStats(window),
            BackendCmdDto::ToggleConnect => Self::ToggleConnect,
            BackendCmdDto::SetConnectDeviceName { name } => Self::SetConnectDeviceName(name),
            BackendCmdDto::RegenerateConnectPin => Self::RegenerateConnectPin,
            BackendCmdDto::UnpairConnectDevice { device_id } => {
                Self::UnpairConnectDevice(device_id)
            }
            BackendCmdDto::ApproveConnectPair { request_id } => {
                Self::ApproveConnectPair(request_id)
            }
            BackendCmdDto::RejectConnectPair { request_id } => Self::RejectConnectPair(request_id),
        }
    }
}

fn snapshot_structure_fingerprint(snap: &DesktopSnapshot) -> u64 {
    use std::hash::{Hash, Hasher};
    let mut h = std::collections::hash_map::DefaultHasher::new();
    format!("{:?}", snap.active_nav).hash(&mut h);
    snap.status_line.hash(&mut h);
    snap.signed_in_browser.hash(&mut h);
    snap.signing_in.hash(&mut h);
    snap.sign_in_error.hash(&mut h);
    snap.ytm_playlists.len().hash(&mut h);
    snap.home_loading.hash(&mut h);
    snap.home_shelves.len().hash(&mut h);
    snap.explore_loading.hash(&mut h);
    snap.explore_shelves.len().hash(&mut h);
    snap.radio_loading.hash(&mut h);
    snap.radio_shelves.len().hash(&mut h);
    snap.history_loading.hash(&mut h);
    snap.history_tracks.len().hash(&mut h);
    snap.search_loading.hash(&mut h);
    snap.search_query.hash(&mut h);
    snap.search_results.len().hash(&mut h);
    snap.search_suggestions.hash(&mut h);
    snap.playlist_id.hash(&mut h);
    snap.playlist_loading.hash(&mut h);
    snap.playlist_tracks.len().hash(&mut h);
    snap.album_loading.hash(&mut h);
    snap.album_detail
        .as_ref()
        .map(|a| (&a.id, a.saved, a.tracks.len()))
        .hash(&mut h);
    snap.artist_loading.hash(&mut h);
    snap.artist_page
        .as_ref()
        .map(|a| (&a.id, a.popular_tracks.len()))
        .hash(&mut h);
    snap.queue.len().hash(&mut h);
    for t in &snap.queue {
        t.id.hash(&mut h);
    }
    snap.current_index.hash(&mut h);
    snap.paused.hash(&mut h);
    snap.muted.hash(&mut h);
    snap.volume.hash(&mut h);
    snap.shuffle.hash(&mut h);
    format!("{:?}", snap.repeat).hash(&mut h);
    snap.autoplay.hash(&mut h);
    snap.stream_badge.hash(&mut h);
    snap.loading_track.hash(&mut h);
    snap.upgrading_quality.hash(&mut h);
    snap.playback_speed.to_bits().hash(&mut h);
    snap.skip_silence.hash(&mut h);
    snap.bit_transparent_dsp.hash(&mut h);
    snap.sleep_timer_remaining_secs.hash(&mut h);
    snap.art_path.hash(&mut h);
    snap.motion_cover_path.hash(&mut h);
    snap.ambient_rgb.hash(&mut h);
    snap.liked_track_ids.len().hash(&mut h);
    format!("{:?}", snap.config.language).hash(&mut h);
    snap.config.hifi_substitution.hash(&mut h);
    snap.config.jiosaavn_enabled.hash(&mut h);
    snap.config.gapless_enabled.hash(&mut h);
    snap.config.crossfade_secs.hash(&mut h);
    snap.config.automix_enabled.hash(&mut h);
    snap.automix_models_ready.hash(&mut h);
    snap.automix_models_downloading.hash(&mut h);
    snap.automix_models_total_bytes.hash(&mut h);
    snap.automix_models_error.hash(&mut h);
    if let Some(ref ms) = snap.mixing_state {
        true.hash(&mut h);
        ms.active.hash(&mut h);
        ms.kind.hash(&mut h);
        ms.outgoing_title.hash(&mut h);
        ms.incoming_title.hash(&mut h);
        ms.progress.to_bits().hash(&mut h);
        ms.duration_secs.to_bits().hash(&mut h);
        ms.out_bpm.map(f64::to_bits).hash(&mut h);
        ms.in_bpm.map(f64::to_bits).hash(&mut h);
        ms.current_tempo_ratio.to_bits().hash(&mut h);
        ms.loop_bars.hash(&mut h);
    } else {
        false.hash(&mut h);
    }
    snap.config.eq_enabled.hash(&mut h);
    for band in sanitize_eq_bands(snap.config.eq_bands_db) {
        band.to_bits().hash(&mut h);
    }
    snap.config.custom_eq_presets.len().hash(&mut h);
    for preset in &snap.config.custom_eq_presets {
        preset.name.hash(&mut h);
        for band in sanitize_eq_bands(preset.bands_db) {
            band.to_bits().hash(&mut h);
        }
    }
    snap.config.device_auto_eq_enabled.hash(&mut h);
    snap.config.device_eq_profiles.len().hash(&mut h);
    for (dev, preset) in &snap.config.device_eq_profiles {
        dev.hash(&mut h);
        preset.hash(&mut h);
    }
    format!("{:?}", snap.config.normalization_mode).hash(&mut h);
    sanitize_audio_device(&snap.config.audio_device).hash(&mut h);
    snap.config.audio_exclusive.hash(&mut h);
    snap.audio_devices.len().hash(&mut h);
    for dev in &snap.audio_devices {
        dev.name.hash(&mut h);
        dev.description.hash(&mut h);
    }
    snap.audio_pipeline.source_label.hash(&mut h);
    snap.audio_pipeline.delivery.hash(&mut h);
    snap.audio_pipeline.codec.hash(&mut h);
    snap.audio_pipeline.bitrate_kbps.hash(&mut h);
    snap.audio_pipeline.input_sample_rate_hz.hash(&mut h);
    snap.audio_pipeline.input_bit_depth.hash(&mut h);
    snap.audio_pipeline.input_channels.hash(&mut h);
    snap.audio_pipeline.output_sample_rate_hz.hash(&mut h);
    snap.audio_pipeline.output_bit_depth.hash(&mut h);
    snap.audio_pipeline.output_channels.hash(&mut h);
    snap.audio_pipeline.resampled.hash(&mut h);
    snap.audio_pipeline.current_ao.hash(&mut h);
    snap.audio_pipeline.configured_device.hash(&mut h);
    snap.audio_pipeline.active_device.hash(&mut h);
    snap.audio_pipeline.device_fallback_active.hash(&mut h);
    snap.audio_pipeline.audio_exclusive.hash(&mut h);
    snap.audio_pipeline.exclusive_supported.hash(&mut h);
    snap.config.personal_only_mode.hash(&mut h);
    snap.config.motion_covers.hash(&mut h);
    snap.config.reduce_motion.hash(&mut h);
    snap.config.lyrics_translate.hash(&mut h);
    snap.config.lyrics_romanize.hash(&mut h);
    snap.connect_running.hash(&mut h);
    snap.connect_http_port.hash(&mut h);
    snap.connect_pin.hash(&mut h);
    snap.config.connect_device_name.hash(&mut h);
    snap.connect_paired_devices.len().hash(&mut h);
    for dev in &snap.connect_paired_devices {
        dev.device_id.hash(&mut h);
        dev.device_name.hash(&mut h);
    }
    snap.connect_pending_pair.hash(&mut h);
    snap.connect_error.hash(&mut h);
    snap.config.discord_rpc_enabled.hash(&mut h);
    format!("{:?}", snap.discord_status).hash(&mut h);
    format!("{:?}", snap.lyrics).hash(&mut h);
    snap.lyrics_offset_ms.hash(&mut h);
    snap.translated_lyrics
        .as_ref()
        .map(|v| v.len())
        .hash(&mut h);
    snap.romanized_lyrics.as_ref().map(|v| v.len()).hash(&mut h);
    snap.downloaded_track_ids.len().hash(&mut h);
    snap.server_profiles.len().hash(&mut h);
    snap.server_tracks.len().hash(&mut h);
    snap.local_scan.tracks.len().hash(&mut h);
    snap.personal_playlists.len().hash(&mut h);
    for pl in &snap.personal_playlists {
        pl.id.hash(&mut h);
        pl.name.hash(&mut h);
        pl.tracks.len().hash(&mut h);
    }
    snap.stats_summary.total_plays.hash(&mut h);
    snap.stats_window.hash(&mut h);
    h.finish()
}

#[tauri::command]
pub async fn subscribe_state(
    state: State<'_, AppState>,
    on_event: Channel<BackendStreamEvent>,
) -> Result<(), String> {
    let initial = state.backend.snapshot();
    let mut last_struct_hash = snapshot_structure_fingerprint(&initial);
    on_event
        .send(BackendStreamEvent::Snapshot(Box::new(UiSnapshotDto::from(
            initial.as_ref(),
        ))))
        .map_err(|e| e.to_string())?;

    let mut snap_rx = state.backend.subscribe();
    let mut progress_rx = state.backend.subscribe_progress();

    tauri::async_runtime::spawn(async move {
        let mut last_progress_emit = Instant::now() - Duration::from_millis(200);
        let mut last_paused = initial.paused;
        let mut last_pos = initial.position_secs;

        loop {
            tokio::select! {
                changed = snap_rx.changed() => {
                    if changed.is_err() {
                        break;
                    }
                    let snap: Arc<DesktopSnapshot> = snap_rx.borrow_and_update().clone();
                    let next_hash = snapshot_structure_fingerprint(&snap);
                    if next_hash != last_struct_hash {
                        last_struct_hash = next_hash;
                        last_paused = snap.paused;
                        let (live_pos, live_dur) = *progress_rx.borrow();
                        let mut dto = UiSnapshotDto::from(snap.as_ref());
                        dto.position_secs = live_pos;
                        if live_dur > 0.0 {
                            dto.duration_secs = live_dur;
                        }
                        last_pos = dto.position_secs;
                        if on_event
                            .send(BackendStreamEvent::Snapshot(Box::new(dto)))
                            .is_err()
                        {
                            break;
                        }
                    }
                }
                changed = progress_rx.changed() => {
                    if changed.is_err() {
                        break;
                    }
                    let (pos, dur) = *progress_rx.borrow_and_update();
                    let snap = snap_rx.borrow().clone();
                    let paused_changed = snap.paused != last_paused;
                    let jumped = (pos - last_pos).abs() > 0.30;
                    if paused_changed || jumped || last_progress_emit.elapsed() >= Duration::from_millis(45) {
                        last_progress_emit = Instant::now();
                        last_paused = snap.paused;
                        last_pos = pos;
                        if on_event
                            .send(BackendStreamEvent::Progress(ProgressTickDto {
                                position_secs: pos,
                                duration_secs: dur,
                                paused: snap.paused,
                                loading_track: snap.loading_track,
                                playback_speed: snap.playback_speed,
                            }))
                            .is_err()
                        {
                            break;
                        }
                    }
                }
            }
        }
    });

    Ok(())
}

#[tauri::command]
pub fn dispatch_cmd(state: State<'_, AppState>, cmd: BackendCmdDto) -> Result<(), String> {
    state.backend.send(cmd.into());
    Ok(())
}

#[tauri::command]
pub fn get_desktop_settings(state: State<'_, AppState>) -> DesktopSettings {
    state.settings.lock().map(|s| s.clone()).unwrap_or_default()
}

#[tauri::command]
pub fn update_desktop_settings(
    state: State<'_, AppState>,
    settings: DesktopSettings,
) -> Result<(), String> {
    if let Ok(mut guard) = state.settings.lock() {
        *guard = settings.clone();
    }
    settings.save();
    Ok(())
}

#[tauri::command]
pub fn get_platform() -> &'static str {
    std::env::consts::OS
}

#[tauri::command]
pub fn format_playlist_export(
    name: String,
    tracks: Vec<Track>,
    format: String,
) -> Result<String, String> {
    match format.trim().to_ascii_lowercase().as_str() {
        "m3u8" | "m3u" => Ok(sonata_core::playlists::export_playlist_m3u8(&name, &tracks)),
        "json" => {
            sonata_core::playlists::export_playlist_json(&name, &tracks).map_err(|e| e.to_string())
        }
        other => Err(format!("unsupported playlist export format `{other}`")),
    }
}

#[cfg(any(target_os = "linux", test))]
fn is_tiling_wm_env(
    hyprland_sig: Option<&str>,
    sway_sock: Option<&str>,
    i3_sock: Option<&str>,
    niri_sock: Option<&str>,
    xdg_current_desktop: Option<&str>,
    xdg_session_desktop: Option<&str>,
    desktop_session: Option<&str>,
) -> bool {
    const TILING_WMS: [&str; 12] = [
        "hyprland",
        "sway",
        "i3",
        "niri",
        "river",
        "bspwm",
        "dwm",
        "awesome",
        "qtile",
        "xmonad",
        "herbstluftwm",
        "leftwm",
    ];
    if [hyprland_sig, sway_sock, i3_sock, niri_sock]
        .into_iter()
        .flatten()
        .any(|v| !v.trim().is_empty())
    {
        return true;
    }
    [xdg_current_desktop, xdg_session_desktop, desktop_session]
        .into_iter()
        .flatten()
        .flat_map(|v| v.split(':'))
        .map(|token| token.trim().to_ascii_lowercase())
        .any(|token| TILING_WMS.contains(&token.as_str()))
}

#[cfg(target_os = "linux")]
fn is_tiling_wm() -> bool {
    let var = |key: &str| std::env::var(key).ok();
    is_tiling_wm_env(
        var("HYPRLAND_INSTANCE_SIGNATURE").as_deref(),
        var("SWAYSOCK").as_deref(),
        var("I3SOCK").as_deref(),
        var("NIRI_SOCKET").as_deref(),
        var("XDG_CURRENT_DESKTOP").as_deref(),
        var("XDG_SESSION_DESKTOP").as_deref(),
        var("DESKTOP_SESSION").as_deref(),
    )
}

#[tauri::command]
pub fn should_show_window_controls() -> bool {
    #[cfg(target_os = "macos")]
    {
        false
    }
    #[cfg(target_os = "linux")]
    {
        !is_tiling_wm()
    }
    #[cfg(not(any(target_os = "macos", target_os = "linux")))]
    {
        true
    }
}

#[tauri::command]
pub fn window_minimize(app: AppHandle) -> Result<(), String> {
    if let Some(win) = app.get_webview_window("main") {
        win.minimize().map_err(|e| e.to_string())?;
    }
    Ok(())
}

#[tauri::command]
pub fn window_toggle_maximize(app: AppHandle) -> Result<(), String> {
    if let Some(win) = app.get_webview_window("main") {
        if win.is_maximized().unwrap_or(false) {
            win.unmaximize().map_err(|e| e.to_string())?;
        } else {
            win.maximize().map_err(|e| e.to_string())?;
        }
    }
    Ok(())
}

#[tauri::command]
pub fn window_close(state: State<'_, AppState>) -> Result<(), String> {
    let cmd = if crate::integrations::tray::is_tray_active() {
        UiWindowCmd::HideWindow
    } else {
        UiWindowCmd::QuitApp
    };
    let _ = state.win_tx.send(cmd);
    Ok(())
}

#[tauri::command]
pub fn window_start_dragging(app: AppHandle) -> Result<(), String> {
    if let Some(win) = app.get_webview_window("main") {
        win.start_dragging().map_err(|e| e.to_string())?;
    }
    Ok(())
}

#[tauri::command]
pub fn window_toggle_fullscreen(app: AppHandle) -> Result<bool, String> {
    if let Some(win) = app.get_webview_window("main") {
        let next = !win.is_fullscreen().unwrap_or(false);
        win.set_fullscreen(next).map_err(|e| e.to_string())?;
        return Ok(next);
    }
    Ok(false)
}

fn compute_saved_window_bounds(
    physical_size: Option<(u32, u32)>,
    scale_factor: Option<f64>,
    outer_position: Option<(i32, i32)>,
    maximized: bool,
) -> SavedWindowBounds {
    let scale = scale_factor
        .filter(|s| s.is_finite() && *s > 0.0)
        .unwrap_or(1.0);
    let (width, height) = physical_size
        .map(|(w, h)| {
            (
                (f64::from(w) / scale).max(FULL_WINDOW_MIN_WIDTH),
                (f64::from(h) / scale).max(FULL_WINDOW_MIN_HEIGHT),
            )
        })
        .unwrap_or((FULL_WINDOW_DEFAULT_WIDTH, FULL_WINDOW_DEFAULT_HEIGHT));
    SavedWindowBounds {
        width,
        height,
        x: outer_position.map(|(x, _)| x),
        y: outer_position.map(|(_, y)| y),
        maximized,
    }
}

fn resolve_restore_window_bounds(
    saved: Option<SavedWindowBounds>,
) -> (f64, f64, Option<(i32, i32)>, bool) {
    match saved {
        Some(bounds) => (
            bounds.width.max(FULL_WINDOW_MIN_WIDTH),
            bounds.height.max(FULL_WINDOW_MIN_HEIGHT),
            bounds.x.zip(bounds.y),
            bounds.maximized,
        ),
        None => (
            FULL_WINDOW_DEFAULT_WIDTH,
            FULL_WINDOW_DEFAULT_HEIGHT,
            None,
            false,
        ),
    }
}

#[tauri::command]
pub fn window_set_mini_mode(
    app: AppHandle,
    state: State<'_, AppState>,
    enabled: bool,
) -> Result<bool, String> {
    let Some(win) = app.get_webview_window("main") else {
        return Ok(false);
    };

    if enabled {
        if win.is_fullscreen().unwrap_or(false) {
            win.set_fullscreen(false).map_err(|e| e.to_string())?;
        }
        let was_maximized = win.is_maximized().unwrap_or(false);
        let captured_size = win.inner_size().ok().map(|s| (s.width, s.height));
        let captured_scale = win.scale_factor().ok();
        let captured_pos = win.outer_position().ok().map(|p| (p.x, p.y));
        if was_maximized {
            win.unmaximize().map_err(|e| e.to_string())?;
        }
        {
            let mut guard = state
                .mini_restore_bounds
                .lock()
                .map_err(|_| "window bounds lock poisoned".to_string())?;
            if guard.is_none() {
                *guard = Some(compute_saved_window_bounds(
                    captured_size,
                    captured_scale,
                    captured_pos,
                    was_maximized,
                ));
            }
        }
        win.set_min_size(Some(tauri::Size::Logical(tauri::LogicalSize::new(
            MINI_WINDOW_MIN_WIDTH,
            MINI_WINDOW_MIN_HEIGHT,
        ))))
        .map_err(|e| e.to_string())?;
        win.set_size(tauri::Size::Logical(tauri::LogicalSize::new(
            MINI_WINDOW_WIDTH,
            MINI_WINDOW_HEIGHT,
        )))
        .map_err(|e| e.to_string())?;
        win.set_always_on_top(true).map_err(|e| e.to_string())?;
        Ok(true)
    } else {
        let saved = {
            let mut guard = state
                .mini_restore_bounds
                .lock()
                .map_err(|_| "window bounds lock poisoned".to_string())?;
            guard.take()
        };
        win.set_always_on_top(false).map_err(|e| e.to_string())?;
        win.set_min_size(Some(tauri::Size::Logical(tauri::LogicalSize::new(
            FULL_WINDOW_MIN_WIDTH,
            FULL_WINDOW_MIN_HEIGHT,
        ))))
        .map_err(|e| e.to_string())?;
        let (width, height, pos, maximized) = resolve_restore_window_bounds(saved);
        win.set_size(tauri::Size::Logical(tauri::LogicalSize::new(width, height)))
            .map_err(|e| e.to_string())?;
        if let Some((x, y)) = pos {
            let _ = win.set_position(tauri::Position::Physical(tauri::PhysicalPosition::new(
                x, y,
            )));
        }
        if maximized {
            win.maximize().map_err(|e| e.to_string())?;
        }
        Ok(false)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sanitize_server_profile_strips_all_credentials() {
        let profile = ServerProfile {
            id: "srv-1".to_string(),
            name: "Home Jellyfin".to_string(),
            kind: ServerKind::Jellyfin,
            base_url: "https://music.example.com".to_string(),
            username: Some("alice".to_string()),
            password: Some("super-secret".to_string()),
            api_key: Some("api-key-secret".to_string()),
            access_token: Some("access-secret".to_string()),
            user_id: Some("user-1".to_string()),
            bearer_token: Some("bearer-secret".to_string()),
            library_ids: vec!["lib-1".to_string()],
            share: None,
            domain: None,
            local_mount_path: None,
            allow_insecure_lan_http: false,
            enabled: true,
        };
        let sanitized = sanitize_server_profile(&profile);
        assert!(sanitized.password.is_none());
        assert!(sanitized.api_key.is_none());
        assert!(sanitized.access_token.is_none());
        assert!(sanitized.bearer_token.is_none());
        assert_eq!(sanitized.username.as_deref(), Some("alice"));
    }

    #[test]
    fn nav_target_and_cmd_dto_roundtrip_preserve_variants() {
        let dto = NavTargetDto::MoodCategory {
            title: "Focus".to_string(),
            browse_id: "FEmood".to_string(),
            params: "ggMPO".to_string(),
        };
        let target: NavTarget = dto.into();
        let back = NavTargetDto::from(&target);
        assert!(matches!(back, NavTargetDto::MoodCategory { title, .. } if title == "Focus"));

        let cmd: BackendCmd = BackendCmdDto::SetPlaybackSpeed { speed: 1.25 }.into();
        assert!(matches!(cmd, BackendCmd::SetPlaybackSpeed(s) if (s - 1.25).abs() < f64::EPSILON));
    }

    #[test]
    fn tiling_wm_detection_hides_controls_on_hyprland_and_keeps_on_floating_des() {
        assert!(is_tiling_wm_env(
            Some("abc123"),
            None,
            None,
            None,
            None,
            None,
            None,
        ));
        assert!(is_tiling_wm_env(
            None,
            None,
            None,
            None,
            Some("Hyprland"),
            None,
            None,
        ));
        assert!(is_tiling_wm_env(
            None,
            Some("/run/user/1000/sway-ipc.sock"),
            None,
            None,
            Some("sway"),
            None,
            None,
        ));
        assert!(!is_tiling_wm_env(
            None,
            None,
            None,
            None,
            Some("GNOME"),
            Some("gnome"),
            None,
        ));
        assert!(!is_tiling_wm_env(
            None,
            None,
            None,
            None,
            Some("KDE"),
            Some("plasma"),
            None,
        ));
        assert!(!is_tiling_wm_env(None, None, None, None, None, None, None));
    }

    #[test]
    fn timed_line_from_derives_word_and_line_end_times_from_subsequent_onsets() {
        let lines = vec![
            LyricLine {
                time_secs: 1.0,
                text: "hello world".to_string(),
                voice: LyricVoice::Lead,
                words: vec![
                    sonata_core::lyrics::LyricWord {
                        text: "hello".to_string(),
                        start_secs: 1.0,
                        end_secs: None,
                    },
                    sonata_core::lyrics::LyricWord {
                        text: "world".to_string(),
                        start_secs: 1.85,
                        end_secs: None,
                    },
                ],
            },
            LyricLine {
                time_secs: 4.5,
                text: "plain second line".to_string(),
                voice: LyricVoice::Counter,
                words: Vec::new(),
            },
            LyricLine {
                time_secs: 9.0,
                text: "next line".to_string(),
                voice: LyricVoice::Lead,
                words: Vec::new(),
            },
        ];

        let dto = UiLyricsDto::from(&LyricsState::Synced(lines));
        let UiLyricsDto::Synced { lines: dtos } = dto else {
            panic!("expected synced lyrics");
        };
        assert_eq!(dtos.len(), 3);
        // Word 0 end_ms derives from word 1's onset (1850ms) rather than falling back to +400ms.
        assert_eq!(dtos[0].words[0].end_ms, 1850);
        // Last word end_ms derives from line 1's onset (4500ms, clamped to ws + 2600 = 4450ms).
        assert_eq!(dtos[0].words[1].end_ms, 4450);
        // Plain line end_ms derives from line 2's onset (9000ms) rather than hardcoded +3000ms.
        assert_eq!(dtos[1].end_ms, 9000);
        assert_eq!(dtos[1].speaker.as_deref(), Some("Counter"));
        assert!(!dtos[1].background);

        let overlap_lines = vec![
            LyricLine {
                time_secs: 1.0,
                text: "Lead main verse".to_string(),
                voice: LyricVoice::Lead,
                words: Vec::new(),
            },
            LyricLine {
                time_secs: 2.0,
                text: "(who?)".to_string(),
                voice: LyricVoice::Counter,
                words: Vec::new(),
            },
            LyricLine {
                time_secs: 5.5,
                text: "Next lead verse".to_string(),
                voice: LyricVoice::Lead,
                words: Vec::new(),
            },
        ];
        let UiLyricsDto::Synced {
            lines: overlap_dtos,
        } = UiLyricsDto::from(&LyricsState::Synced(overlap_lines))
        else {
            panic!("expected synced lyrics");
        };
        assert_eq!(overlap_dtos[0].end_ms, 5500);
        assert!(!overlap_dtos[0].background);
        assert!(overlap_dtos[1].background);
        assert_eq!(overlap_dtos[1].speaker.as_deref(), Some("Counter"));
    }

    fn sample_desktop_snapshot() -> DesktopSnapshot {
        use sonata_core::providers::local::LocalScanResult;
        use sonata_core::providers::ytmusic::RichSearchResult;
        use sonata_core::stats::{StatsSummary, StatsWindow};
        use sonata_runtime::discord::DiscordRpcStatus;
        use std::collections::HashSet;

        DesktopSnapshot {
            config: AppConfig::default(),
            active_nav: NavTarget::Home,
            status_line: String::new(),
            available_browsers: Vec::new(),
            signed_in_browser: None,
            user_profile: None,
            user_avatar_path: None,
            signing_in: false,
            sign_in_error: None,
            ytm_playlists: Vec::new(),
            library_albums: Vec::new(),
            library_artists: Vec::new(),
            library_extras_loading: false,
            home_chips: Vec::new(),
            active_home_chip: None,
            home_shelves: Vec::new(),
            home_loading: false,
            home_error: None,
            explore_shelves: Vec::new(),
            mood_tiles: Vec::new(),
            explore_loading: false,
            mood_page_title: String::new(),
            mood_page_shelves: Vec::new(),
            mood_page_loading: false,
            shelf_detail: None,
            radio_shelves: Vec::new(),
            radio_loading: false,
            history_tracks: Vec::new(),
            history_loading: false,
            last_played_tracks: Vec::new(),
            recent_searches: Vec::new(),
            search_suggestions: Vec::new(),
            search_query: String::new(),
            search_results: Vec::new(),
            search_rich: RichSearchResult::default(),
            search_loading: false,
            playlist_id: None,
            playlist_heading: String::new(),
            playlist_subtitle: String::new(),
            playlist_cover_url: None,
            playlist_editable: false,
            playlist_tracks: Vec::new(),
            playlist_loading: false,
            album_detail: None,
            album_loading: false,
            album_error: None,
            artist_page: None,
            artist_banner_url: None,
            artist_loading: false,
            artist_error: None,
            liked_track_ids: HashSet::new(),
            queue: Vec::new(),
            current_index: None,
            paused: true,
            muted: false,
            position_secs: 0.0,
            duration_secs: 0.0,
            volume: 80,
            shuffle: false,
            repeat: RepeatMode::Off,
            autoplay: true,
            stream_badge: String::new(),
            upgrading_quality: false,
            loading_track: false,
            playback_speed: 1.0,
            skip_silence: false,
            bit_transparent_dsp: true,
            audio_devices: vec![AudioOutputDevice {
                name: "auto".to_string(),
                description: "Auto".to_string(),
            }],
            audio_pipeline: AudioPipelineTelemetry {
                delivery: "stream".to_string(),
                configured_device: "auto".to_string(),
                active_device: "auto".to_string(),
                exclusive_supported: true,
                ..AudioPipelineTelemetry::default()
            },
            sleep_timer_remaining_secs: None,
            video_mode: false,
            video_loading: false,
            music_video_candidate: None,
            available_video_qualities: Vec::new(),
            lyrics: LyricsState::Idle,
            lyrics_offset_ms: 0,
            translated_lyrics: None,
            romanized_lyrics: None,
            art_path: None,
            motion_cover_path: None,
            ambient_rgb: (0, 0, 0),
            spotify_notice: None,
            update_info: None,
            checking_updates: false,
            downloaded_tracks: Vec::new(),
            downloaded_collections: Vec::new(),
            downloaded_track_ids: HashSet::new(),
            downloading_track_ids: HashSet::new(),
            downloads_total_bytes: 0,
            discord_status: DiscordRpcStatus::Disconnected,
            server_profiles: Vec::new(),
            server_statuses: HashMap::new(),
            server_health: HashMap::new(),
            server_speed_tests: HashMap::new(),
            server_speed_testing: HashSet::new(),
            active_server_id: None,
            server_libraries: Vec::new(),
            server_artists: Vec::new(),
            server_albums: Vec::new(),
            server_playlists: Vec::new(),
            server_tracks: Vec::new(),
            server_current_folder: None,
            server_loading: false,
            server_test_result: None,
            local_scan: LocalScanResult::default(),
            local_scanning: false,
            personal_playlists: Vec::new(),
            scrobble_status: Default::default(),
            stats_window: StatsWindow::Week,
            stats_summary: StatsSummary::default(),
            stats_loading: false,
            connect_running: false,
            connect_http_port: None,
            connect_pin: None,
            connect_paired_devices: Vec::new(),
            connect_pending_pair: None,
            connect_error: None,
            automix_models_ready: false,
            automix_models_downloading: false,
            automix_models_total_bytes: 0,
            automix_models_error: None,
            mixing_state: None,
        }
    }

    #[test]
    fn set_equalizer_dto_deserializes_persist_default_and_explicit_false() {
        let default_persist_json =
            r#"{"type":"SetEqualizer","enabled":true,"bands_db":[15.0,-20.0,0.5,1.5]}"#;
        let dto: BackendCmdDto =
            serde_json::from_str(default_persist_json).expect("deserialize SetEqualizer");
        match BackendCmd::from(dto) {
            BackendCmd::SetEqualizer {
                enabled,
                bands_db,
                persist,
            } => {
                assert!(enabled);
                assert!(persist);
                assert_eq!(bands_db, [12.0, -12.0, 0.5, 1.5, 0.0]);
            }
            other => panic!("unexpected cmd: {other:?}"),
        }

        let live_drag_json = r#"{"type":"SetEqualizer","enabled":true,"bands_db":[1.0,2.0,3.0,4.0,5.0,99.0],"persist":false}"#;
        let dto: BackendCmdDto =
            serde_json::from_str(live_drag_json).expect("deserialize live drag SetEqualizer");
        match BackendCmd::from(dto) {
            BackendCmd::SetEqualizer {
                enabled,
                bands_db,
                persist,
            } => {
                assert!(enabled);
                assert!(!persist);
                assert_eq!(bands_db, [1.0, 2.0, 3.0, 4.0, 5.0]);
            }
            other => panic!("unexpected cmd: {other:?}"),
        }
    }

    #[test]
    fn set_normalization_mode_dto_deserializes_all_modes() {
        let cases = [
            (
                r#"{"type":"SetNormalizationMode","mode":"off"}"#,
                NormalizationMode::Off,
            ),
            (
                r#"{"type":"SetNormalizationMode","mode":"replaygain_track"}"#,
                NormalizationMode::ReplayGainTrack,
            ),
            (
                r#"{"type":"SetNormalizationMode","mode":"replaygain_album"}"#,
                NormalizationMode::ReplayGainAlbum,
            ),
            (
                r#"{"type":"SetNormalizationMode","mode":"dynamic"}"#,
                NormalizationMode::Dynamic,
            ),
        ];
        for (raw, expected) in cases {
            let dto: BackendCmdDto = serde_json::from_str(raw).expect("deserialize norm mode");
            assert!(
                matches!(BackendCmd::from(dto), BackendCmd::SetNormalizationMode(m) if m == expected)
            );
        }
    }

    #[test]
    fn ui_config_and_snapshot_dto_serialize_dsp_fields() {
        let mut snap = sample_desktop_snapshot();
        snap.config.eq_enabled = true;
        snap.config.eq_bands_db = [4.5, 2.5, 0.0, 0.5, 1.0];
        snap.config.normalization_mode = NormalizationMode::ReplayGainAlbum;
        snap.bit_transparent_dsp = false;

        let config_json =
            serde_json::to_value(UiConfigDto::from(&snap.config)).expect("serialize UiConfigDto");
        assert_eq!(config_json["eq_enabled"], serde_json::json!(true));
        assert_eq!(
            config_json["eq_bands_db"],
            serde_json::json!([4.5, 2.5, 0.0, 0.5, 1.0])
        );
        assert_eq!(
            config_json["normalization_mode"],
            serde_json::json!("replaygain_album")
        );

        let snap_json =
            serde_json::to_value(UiSnapshotDto::from(&snap)).expect("serialize UiSnapshotDto");
        assert_eq!(snap_json["bit_transparent_dsp"], serde_json::json!(false));
        assert_eq!(snap_json["config"]["eq_enabled"], serde_json::json!(true));
        assert_eq!(
            snap_json["config"]["normalization_mode"],
            serde_json::json!("replaygain_album")
        );
    }

    #[test]
    fn snapshot_structure_fingerprint_tracks_dsp_fields() {
        let base = sample_desktop_snapshot();
        let base_hash = snapshot_structure_fingerprint(&base);

        let mut bit_changed = base.clone();
        bit_changed.bit_transparent_dsp = false;
        assert_ne!(base_hash, snapshot_structure_fingerprint(&bit_changed));

        let mut eq_enabled_changed = base.clone();
        eq_enabled_changed.config.eq_enabled = true;
        assert_ne!(
            base_hash,
            snapshot_structure_fingerprint(&eq_enabled_changed)
        );

        let mut eq_bands_changed = base.clone();
        eq_bands_changed.config.eq_bands_db = [1.5, 0.0, 0.0, 0.0, 0.0];
        assert_ne!(base_hash, snapshot_structure_fingerprint(&eq_bands_changed));

        let mut norm_changed = base.clone();
        norm_changed.config.normalization_mode = NormalizationMode::Dynamic;
        assert_ne!(base_hash, snapshot_structure_fingerprint(&norm_changed));

        let mut device_changed = base.clone();
        device_changed.config.audio_device = "alsa/hw:CARD=DAC,DEV=0".to_string();
        assert_ne!(base_hash, snapshot_structure_fingerprint(&device_changed));

        let mut exclusive_changed = base.clone();
        exclusive_changed.config.audio_exclusive = true;
        assert_ne!(
            base_hash,
            snapshot_structure_fingerprint(&exclusive_changed)
        );

        let mut devices_list_changed = base.clone();
        devices_list_changed.audio_devices.push(AudioOutputDevice {
            name: "pipewire/alsa_output.pci".to_string(),
            description: "Built-in Audio".to_string(),
        });
        assert_ne!(
            base_hash,
            snapshot_structure_fingerprint(&devices_list_changed)
        );

        let mut pipeline_rate_changed = base.clone();
        pipeline_rate_changed.audio_pipeline.output_sample_rate_hz = Some(96_000);
        assert_ne!(
            base_hash,
            snapshot_structure_fingerprint(&pipeline_rate_changed)
        );

        let mut pipeline_fallback_changed = base;
        pipeline_fallback_changed
            .audio_pipeline
            .device_fallback_active = true;
        assert_ne!(
            base_hash,
            snapshot_structure_fingerprint(&pipeline_fallback_changed)
        );
    }

    #[test]
    fn audio_device_and_exclusive_cmd_dtos_deserialize_and_map() {
        let dev_dto: BackendCmdDto =
            serde_json::from_str(r#"{"type":"SetAudioDevice","device":"pipewire/sink-1"}"#)
                .expect("deserialize SetAudioDevice");
        assert!(matches!(
            BackendCmd::from(dev_dto),
            BackendCmd::SetAudioDevice { device } if device == "pipewire/sink-1"
        ));

        let excl_dto: BackendCmdDto =
            serde_json::from_str(r#"{"type":"SetAudioExclusive","enabled":true}"#)
                .expect("deserialize SetAudioExclusive");
        assert!(matches!(
            BackendCmd::from(excl_dto),
            BackendCmd::SetAudioExclusive { enabled: true }
        ));

        let refresh_dto: BackendCmdDto = serde_json::from_str(r#"{"type":"RefreshAudioDevices"}"#)
            .expect("deserialize RefreshAudioDevices");
        assert!(matches!(
            BackendCmd::from(refresh_dto),
            BackendCmd::RefreshAudioDevices
        ));
    }

    #[test]
    fn audio_pipeline_and_device_dtos_serialize_expected_contract() {
        let mut snap = sample_desktop_snapshot();
        snap.config.audio_device = "alsa/hw:CARD=DAC,DEV=0".to_string();
        snap.config.audio_exclusive = true;
        snap.audio_devices = vec![
            AudioOutputDevice {
                name: "auto".to_string(),
                description: "Auto".to_string(),
            },
            AudioOutputDevice {
                name: "alsa/hw:CARD=DAC,DEV=0".to_string(),
                description: "USB DAC".to_string(),
            },
        ];
        snap.audio_pipeline = AudioPipelineTelemetry {
            source_label: "Jellyfin".to_string(),
            delivery: "cached".to_string(),
            codec: Some("FLAC".to_string()),
            bitrate_kbps: Some(1411),
            input_sample_rate_hz: Some(44_100),
            input_bit_depth: Some(16),
            input_channels: Some(2),
            output_sample_rate_hz: Some(48_000),
            output_bit_depth: Some(24),
            output_channels: Some(2),
            resampled: true,
            current_ao: Some("alsa".to_string()),
            configured_device: "alsa/hw:CARD=DAC,DEV=0".to_string(),
            active_device: "auto".to_string(),
            device_fallback_active: true,
            audio_exclusive: true,
            exclusive_supported: true,
        };

        let dto_json =
            serde_json::to_value(UiSnapshotDto::from(&snap)).expect("serialize UiSnapshotDto");
        assert_eq!(
            dto_json["config"]["audio_device"],
            serde_json::json!("alsa/hw:CARD=DAC,DEV=0")
        );
        assert_eq!(
            dto_json["config"]["audio_exclusive"],
            serde_json::json!(true)
        );
        assert_eq!(dto_json["audio_devices"].as_array().map(Vec::len), Some(2));
        assert_eq!(
            dto_json["audio_devices"][1]["description"],
            serde_json::json!("USB DAC")
        );

        let pipe = &dto_json["audio_pipeline"];
        assert_eq!(pipe["source_label"], serde_json::json!("Jellyfin"));
        assert_eq!(pipe["delivery"], serde_json::json!("cached"));
        assert_eq!(pipe["codec"], serde_json::json!("FLAC"));
        assert_eq!(pipe["bitrate_kbps"], serde_json::json!(1411));
        assert_eq!(pipe["input_sample_rate_hz"], serde_json::json!(44_100));
        assert_eq!(pipe["input_bit_depth"], serde_json::json!(16));
        assert_eq!(pipe["input_channels"], serde_json::json!(2));
        assert_eq!(pipe["output_sample_rate_hz"], serde_json::json!(48_000));
        assert_eq!(pipe["output_bit_depth"], serde_json::json!(24));
        assert_eq!(pipe["output_channels"], serde_json::json!(2));
        assert_eq!(pipe["resampled"], serde_json::json!(true));
        assert_eq!(pipe["current_ao"], serde_json::json!("alsa"));
        assert_eq!(
            pipe["configured_device"],
            serde_json::json!("alsa/hw:CARD=DAC,DEV=0")
        );
        assert_eq!(pipe["active_device"], serde_json::json!("auto"));
        assert_eq!(pipe["device_fallback_active"], serde_json::json!(true));
        assert_eq!(pipe["audio_exclusive"], serde_json::json!(true));
        assert_eq!(pipe["exclusive_supported"], serde_json::json!(true));
    }

    #[test]
    fn custom_eq_preset_and_device_auto_eq_dtos_deserialize_serialize_and_fingerprint() {
        let save_dto: BackendCmdDto = serde_json::from_str(
            r#"{"type":"SaveCustomEqPreset","name":"Studio","bands_db":[15.0,-20.0,1.5]}"#,
        )
        .expect("deserialize SaveCustomEqPreset");
        match BackendCmd::from(save_dto) {
            BackendCmd::SaveCustomEqPreset { name, bands_db } => {
                assert_eq!(name, "Studio");
                assert_eq!(bands_db, [12.0, -12.0, 1.5, 0.0, 0.0]);
            }
            other => panic!("unexpected cmd: {other:?}"),
        }

        let delete_dto: BackendCmdDto =
            serde_json::from_str(r#"{"type":"DeleteCustomEqPreset","name":"Studio"}"#)
                .expect("deserialize DeleteCustomEqPreset");
        assert!(matches!(
            BackendCmd::from(delete_dto),
            BackendCmd::DeleteCustomEqPreset { name } if name == "Studio"
        ));

        let auto_dto: BackendCmdDto =
            serde_json::from_str(r#"{"type":"SetDeviceAutoEqEnabled","enabled":false}"#)
                .expect("deserialize SetDeviceAutoEqEnabled");
        assert!(matches!(
            BackendCmd::from(auto_dto),
            BackendCmd::SetDeviceAutoEqEnabled { enabled: false }
        ));

        let bind_dto: BackendCmdDto = serde_json::from_str(
            r#"{"type":"SetDeviceEqProfile","device":"pipewire/dac","preset":"Studio"}"#,
        )
        .expect("deserialize SetDeviceEqProfile bind");
        assert!(matches!(
            BackendCmd::from(bind_dto),
            BackendCmd::SetDeviceEqProfile { device, preset }
                if device == "pipewire/dac" && preset.as_deref() == Some("Studio")
        ));

        let unbind_dto: BackendCmdDto = serde_json::from_str(
            r#"{"type":"SetDeviceEqProfile","device":"pipewire/dac","preset":null}"#,
        )
        .expect("deserialize SetDeviceEqProfile unbind");
        assert!(matches!(
            BackendCmd::from(unbind_dto),
            BackendCmd::SetDeviceEqProfile { device, preset: None } if device == "pipewire/dac"
        ));

        let base = sample_desktop_snapshot();
        let base_hash = snapshot_structure_fingerprint(&base);

        let mut with_preset = base.clone();
        with_preset.config.custom_eq_presets.push(CustomEqPreset {
            name: "Studio".to_string(),
            bands_db: [1.5, 0.0, -1.0, 2.0, 3.0],
        });
        assert_ne!(base_hash, snapshot_structure_fingerprint(&with_preset));

        let mut auto_off = with_preset.clone();
        auto_off.config.device_auto_eq_enabled = false;
        assert_ne!(
            snapshot_structure_fingerprint(&with_preset),
            snapshot_structure_fingerprint(&auto_off)
        );

        let mut with_binding = with_preset.clone();
        with_binding
            .config
            .device_eq_profiles
            .insert("pipewire/dac".to_string(), "Studio".to_string());
        assert_ne!(
            snapshot_structure_fingerprint(&with_preset),
            snapshot_structure_fingerprint(&with_binding)
        );

        let cfg_json = serde_json::to_value(UiConfigDto::from(&with_binding.config))
            .expect("serialize UiConfigDto");
        assert_eq!(cfg_json["device_auto_eq_enabled"], serde_json::json!(true));
        assert_eq!(
            cfg_json["custom_eq_presets"],
            serde_json::json!([{"name":"Studio","bands_db":[1.5,0.0,-1.0,2.0,3.0]}])
        );
        assert_eq!(
            cfg_json["device_eq_profiles"],
            serde_json::json!({"pipewire/dac":"Studio"})
        );
    }

    #[test]
    fn lyrics_offset_dtos_deserialize_serialize_and_change_fingerprint() {
        let set_dto: BackendCmdDto =
            serde_json::from_str(r#"{"type":"SetLyricsOffset","offset_ms":-400}"#)
                .expect("deserialize SetLyricsOffset");
        assert!(matches!(
            BackendCmd::from(set_dto),
            BackendCmd::SetLyricsOffset { offset_ms: -400 }
        ));

        let step_dto: BackendCmdDto =
            serde_json::from_str(r#"{"type":"StepLyricsOffset","delta_ms":100}"#)
                .expect("deserialize StepLyricsOffset");
        assert!(matches!(
            BackendCmd::from(step_dto),
            BackendCmd::StepLyricsOffset { delta_ms: 100 }
        ));

        let base = sample_desktop_snapshot();
        let base_hash = snapshot_structure_fingerprint(&base);

        let mut shifted = base.clone();
        shifted.lyrics_offset_ms = 300;
        assert_ne!(base_hash, snapshot_structure_fingerprint(&shifted));

        let dto_json =
            serde_json::to_value(UiSnapshotDto::from(&shifted)).expect("serialize UiSnapshotDto");
        assert_eq!(dto_json["lyrics_offset_ms"], serde_json::json!(300));
    }

    #[test]
    fn save_queue_as_personal_playlist_dto_deserializes_and_maps() {
        let dto: BackendCmdDto =
            serde_json::from_str(r#"{"type":"SaveQueueAsPersonalPlaylist","name":"Night Queue"}"#)
                .expect("deserialize SaveQueueAsPersonalPlaylist");
        assert!(matches!(
            BackendCmd::from(dto),
            BackendCmd::SaveQueueAsPersonalPlaylist(name) if name == "Night Queue"
        ));
    }

    #[test]
    fn mini_mode_saved_window_bounds_converts_hidpi_and_restores_fallbacks() {
        let saved =
            compute_saved_window_bounds(Some((2560, 1640)), Some(2.0), Some((120, 80)), true);
        assert_eq!(
            saved,
            SavedWindowBounds {
                width: 1280.0,
                height: 820.0,
                x: Some(120),
                y: Some(80),
                maximized: true,
            }
        );

        assert_eq!(
            resolve_restore_window_bounds(Some(saved)),
            (1280.0, 820.0, Some((120, 80)), true)
        );
        assert_eq!(
            resolve_restore_window_bounds(None),
            (
                FULL_WINDOW_DEFAULT_WIDTH,
                FULL_WINDOW_DEFAULT_HEIGHT,
                None,
                false
            )
        );

        let clamped = compute_saved_window_bounds(Some((400, 300)), Some(0.0), None, false);
        assert_eq!(clamped.width, FULL_WINDOW_MIN_WIDTH);
        assert_eq!(clamped.height, FULL_WINDOW_MIN_HEIGHT);
        assert_eq!(clamped.x, None);
        assert_eq!(clamped.y, None);
        assert!(!clamped.maximized);
    }

    #[test]
    fn playlist_import_dedup_export_dtos_deserialize_and_format_command_works() {
        let import_dto: BackendCmdDto = serde_json::from_str(
            r##"{"type":"ImportPersonalPlaylist","content":"#EXTM3U\nhttps://music.youtube.com/watch?v=test-track-1\n","fallback_name":"Imported"}"##,
        )
        .expect("deserialize ImportPersonalPlaylist");
        assert!(matches!(
            BackendCmd::from(import_dto),
            BackendCmd::ImportPersonalPlaylist { content, fallback_name }
                if content.contains("test-track-1") && fallback_name == "Imported"
        ));

        let dedup_dto: BackendCmdDto =
            serde_json::from_str(r#"{"type":"DeduplicatePersonalPlaylist","id":"personal:pl-1"}"#)
                .expect("deserialize DeduplicatePersonalPlaylist");
        assert!(matches!(
            BackendCmd::from(dedup_dto),
            BackendCmd::DeduplicatePersonalPlaylist(id) if id == "personal:pl-1"
        ));

        let export_dto: BackendCmdDto = serde_json::from_str(
            r#"{"type":"ExportPlaylist","name":"Road Mix","tracks":[],"format":"m3u8"}"#,
        )
        .expect("deserialize ExportPlaylist");
        assert!(matches!(
            BackendCmd::from(export_dto),
            BackendCmd::ExportPlaylist { name, tracks, format }
                if name == "Road Mix" && tracks.is_empty() && format == "m3u8"
        ));

        let track = Track {
            id: "test-track-1".to_string(),
            title: "Test Song".to_string(),
            artist: "Test Artist".to_string(),
            album: "Test Album".to_string(),
            album_id: None,
            duration_secs: Some(210),
            thumbnail_url: None,
            liked: false,
            set_video_id: None,
            audio_badge: None,
            is_explicit: false,
            source: ProviderSource::YouTubeMusic,
        };

        let m3u8 = format_playlist_export(
            "Road Mix".to_string(),
            vec![track.clone()],
            "m3u8".to_string(),
        )
        .expect("format m3u8");
        assert!(m3u8.starts_with("#EXTM3U\n#PLAYLIST:Road Mix\n"));
        assert!(m3u8.contains("#EXT-SONATA-ID:test-track-1"));
        assert!(m3u8.contains("https://music.youtube.com/watch?v=test-track-1"));

        let json = format_playlist_export("Road Mix".to_string(), vec![track], "json".to_string())
            .expect("format json");
        let parsed: serde_json::Value = serde_json::from_str(&json).expect("valid json export");
        assert_eq!(parsed["version"], 1);
        assert_eq!(parsed["name"], "Road Mix");
        assert_eq!(parsed["tracks"][0]["id"], "test-track-1");

        let err = format_playlist_export("Road Mix".to_string(), vec![], "csv".to_string())
            .expect_err("unsupported format must error");
        assert!(err.contains("csv"));
    }

    #[test]
    fn automix_dtos_serialize_defaults_and_track_fingerprint() {
        let mut snap = sample_desktop_snapshot();
        assert!(!snap.config.automix_enabled);
        assert!(!snap.automix_models_ready);
        assert!(!snap.automix_models_downloading);

        let dto = UiSnapshotDto::from(&snap);
        let json = serde_json::to_value(&dto).expect("serialize UiSnapshotDto");
        assert_eq!(json["config"]["automix_enabled"], false);
        assert_eq!(json["automix_models_ready"], false);
        assert_eq!(json["automix_models_downloading"], false);
        assert_eq!(json["automix_models_total_bytes"], 0);

        let fp_before = snapshot_structure_fingerprint(&snap);
        snap.config.automix_enabled = true;
        snap.automix_models_ready = true;
        assert_ne!(snapshot_structure_fingerprint(&snap), fp_before);

        let toggle: BackendCmdDto =
            serde_json::from_str(r#"{"type":"ToggleAutomix"}"#).expect("ToggleAutomix");
        assert!(matches!(
            BackendCmd::from(toggle),
            BackendCmd::ToggleAutomix
        ));

        let dl: BackendCmdDto = serde_json::from_str(r#"{"type":"DownloadAutomixModels"}"#)
            .expect("DownloadAutomixModels");
        assert!(matches!(
            BackendCmd::from(dl),
            BackendCmd::DownloadAutomixModels
        ));

        let del: BackendCmdDto =
            serde_json::from_str(r#"{"type":"DeleteAutomixModels"}"#).expect("DeleteAutomixModels");
        assert!(matches!(
            BackendCmd::from(del),
            BackendCmd::DeleteAutomixModels
        ));
    }
}
