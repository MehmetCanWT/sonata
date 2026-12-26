//! Shared music provider models, HTTP client builder, and submodule exports.
//!
//! 1. **Provider Modules**: `hifi` (stream resolution), `jiosaavn` (optional 320kbps AAC module),
//!    `local` (local audio scanner/tag parser), `servers` (self-hosted Jellyfin, Subsonic, WebDAV,
//!    SMB), `spotify`, and `ytmusic`.
//! 2. **Core Models**: `Track`, `Playlist`, and `ProviderSource` represent cross-provider items uniformly.

pub mod catalog;
pub mod deezer;
pub mod hifi;
pub mod jiosaavn;
pub mod local;
pub mod local_tags;
pub mod profile;
pub mod qobuz;
pub mod servers;
pub mod spotify;
pub mod tidal;
pub mod ytmusic;

use serde::{Deserialize, Serialize};
use std::time::Duration;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
pub enum ProviderSource {
    YouTubeMusic,
    Tidal,
    Qobuz,
    Deezer,
    Spotify,
    Extension,
}

impl ProviderSource {
    pub fn short_tag(self) -> &'static str {
        match self {
            Self::YouTubeMusic => "YTM",
            Self::Tidal => "TDL",
            Self::Qobuz => "QBZ",
            Self::Deezer => "DZR",
            Self::Spotify => "SPF",
            Self::Extension => "EXT",
        }
    }

    pub fn from_short_tag(tag: &str) -> Option<Self> {
        match tag.trim().to_ascii_uppercase().as_str() {
            "YTM" => Some(Self::YouTubeMusic),
            "TDL" => Some(Self::Tidal),
            "QBZ" => Some(Self::Qobuz),
            "DZR" => Some(Self::Deezer),
            "SPF" => Some(Self::Spotify),
            "EXT" => Some(Self::Extension),
            _ => None,
        }
    }

    pub fn display_name(self) -> &'static str {
        match self {
            Self::YouTubeMusic => "YouTube Music",
            Self::Tidal => "Tidal",
            Self::Qobuz => "Qobuz",
            Self::Deezer => "Deezer",
            Self::Spotify => "Spotify",
            Self::Extension => "Extension",
        }
    }

    /// Returns `true` for native streaming providers that deliver lossless streams directly
    /// without YouTube-to-HiFi substitution.
    pub fn is_native_lossless(self) -> bool {
        matches!(self, Self::Tidal | Self::Qobuz | Self::Deezer)
    }
}

/// Primary streaming catalog provider selected by the user.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Default, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum CatalogProvider {
    #[default]
    YouTubeMusic,
    Tidal,
    Qobuz,
    Deezer,
}

impl CatalogProvider {
    pub fn as_key(self) -> &'static str {
        match self {
            Self::YouTubeMusic => "ytm",
            Self::Tidal => "tidal",
            Self::Qobuz => "qobuz",
            Self::Deezer => "deezer",
        }
    }

    pub fn from_key(raw: &str) -> Option<Self> {
        match raw.trim().to_ascii_lowercase().as_str() {
            "ytm" | "youtube_music" | "youtubemusic" => Some(Self::YouTubeMusic),
            "tidal" => Some(Self::Tidal),
            "qobuz" => Some(Self::Qobuz),
            "deezer" => Some(Self::Deezer),
            _ => None,
        }
    }

    pub fn display_name(self) -> &'static str {
        match self {
            Self::YouTubeMusic => "YouTube Music",
            Self::Tidal => "Tidal",
            Self::Qobuz => "Qobuz",
            Self::Deezer => "Deezer",
        }
    }

    pub fn provider_source(self) -> ProviderSource {
        match self {
            Self::YouTubeMusic => ProviderSource::YouTubeMusic,
            Self::Tidal => ProviderSource::Tidal,
            Self::Qobuz => ProviderSource::Qobuz,
            Self::Deezer => ProviderSource::Deezer,
        }
    }

    /// Returns the canonical Liked Songs collection ID for this catalog provider.
    pub fn liked_playlist_id(self) -> &'static str {
        match self {
            Self::YouTubeMusic => "VLLM",
            Self::Tidal => TIDAL_LIKED_ID,
            Self::Qobuz => QOBUZ_LIKED_ID,
            Self::Deezer => DEEZER_LIKED_ID,
        }
    }

    /// Returns the `CacheDb` playlist key (`<TAG>:<liked_id>`) for this provider's Liked Songs.
    pub fn liked_cache_key(self) -> &'static str {
        match self {
            Self::YouTubeMusic => "YTM:VLLM",
            Self::Tidal => "TDL:tidal:liked",
            Self::Qobuz => "QBZ:qobuz:liked",
            Self::Deezer => "DZR:deezer:liked",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Default, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum StreamQualityTier {
    #[default]
    Lossless,
    High,
    Medium,
    Low,
}

impl StreamQualityTier {
    pub fn as_key(self) -> &'static str {
        match self {
            Self::Lossless => "lossless",
            Self::High => "high",
            Self::Medium => "medium",
            Self::Low => "low",
        }
    }

    pub fn from_key(raw: &str) -> Option<Self> {
        match raw.trim().to_ascii_lowercase().as_str() {
            "lossless" | "flac" | "hires" | "hi_res" => Some(Self::Lossless),
            "high" => Some(Self::High),
            "medium" | "med" | "normal" => Some(Self::Medium),
            "low" => Some(Self::Low),
            _ => None,
        }
    }

    pub fn next(self) -> Self {
        match self {
            Self::Lossless => Self::High,
            Self::High => Self::Medium,
            Self::Medium => Self::Low,
            Self::Low => Self::Lossless,
        }
    }

    pub fn prev(self) -> Self {
        match self {
            Self::Lossless => Self::Low,
            Self::High => Self::Lossless,
            Self::Medium => Self::High,
            Self::Low => Self::Medium,
        }
    }

    pub fn display_label(self) -> &'static str {
        match self {
            Self::Lossless => "Lossless (FLAC)",
            Self::High => "High",
            Self::Medium => "Medium",
            Self::Low => "Low",
        }
    }
}

pub const TIDAL_ID_PREFIX: &str = "tidal:";
pub const TIDAL_TRACK_PREFIX: &str = "tidal:track:";
pub const TIDAL_ALBUM_PREFIX: &str = "tidal:album:";
pub const TIDAL_PLAYLIST_PREFIX: &str = "tidal:playlist:";
pub const TIDAL_ARTIST_PREFIX: &str = "tidal:artist:";
pub const TIDAL_MIX_PREFIX: &str = "tidal:mix:";
pub const TIDAL_GENRE_PREFIX: &str = "tidal:genre:";
pub const TIDAL_ARTIST_RADIO_PREFIX: &str = "tidal:artist_radio:";
pub const TIDAL_LIKED_ID: &str = "tidal:liked";

pub const QOBUZ_ID_PREFIX: &str = "qobuz:";
pub const QOBUZ_TRACK_PREFIX: &str = "qobuz:track:";
pub const QOBUZ_ALBUM_PREFIX: &str = "qobuz:album:";
pub const QOBUZ_PLAYLIST_PREFIX: &str = "qobuz:playlist:";
pub const QOBUZ_ARTIST_PREFIX: &str = "qobuz:artist:";
pub const QOBUZ_GENRE_PREFIX: &str = "qobuz:genre:";
pub const QOBUZ_ARTIST_RADIO_PREFIX: &str = "qobuz:artist_radio:";
pub const QOBUZ_LIKED_ID: &str = "qobuz:liked";

pub const DEEZER_ID_PREFIX: &str = "deezer:";
pub const DEEZER_TRACK_PREFIX: &str = "deezer:track:";
pub const DEEZER_ALBUM_PREFIX: &str = "deezer:album:";
pub const DEEZER_PLAYLIST_PREFIX: &str = "deezer:playlist:";
pub const DEEZER_ARTIST_PREFIX: &str = "deezer:artist:";
pub const DEEZER_MIX_PREFIX: &str = "deezer:mix:";
pub const DEEZER_GENRE_PREFIX: &str = "deezer:genre:";
pub const DEEZER_ARTIST_RADIO_PREFIX: &str = "deezer:artist_radio:";
pub const DEEZER_LIKED_ID: &str = "deezer:liked";
pub const DEEZER_FLOW_ID: &str = "deezer:flow";

/// Returns true when `id` identifies a provider's system Liked Songs collection
/// (YouTube Music `VLLM`/`LM` or native Tidal/Qobuz/Deezer liked IDs, case-insensitively).
pub fn is_liked_songs_playlist_id(id: &str) -> bool {
    let trimmed = id.trim();
    let stripped = trimmed.strip_prefix("VL").unwrap_or(trimmed);
    stripped.eq_ignore_ascii_case("LM")
        || trimmed.eq_ignore_ascii_case(TIDAL_LIKED_ID)
        || trimmed.eq_ignore_ascii_case(QOBUZ_LIKED_ID)
        || trimmed.eq_ignore_ascii_case(DEEZER_LIKED_ID)
}

/// Returns true when `id` belongs to the native Tidal provider namespace.
pub fn is_tidal_id(id: &str) -> bool {
    id.trim().starts_with(TIDAL_ID_PREFIX)
}

/// Returns true when `id` belongs to the native Qobuz provider namespace.
pub fn is_qobuz_id(id: &str) -> bool {
    id.trim().starts_with(QOBUZ_ID_PREFIX)
}

/// Returns true when `id` belongs to the native Deezer provider namespace.
pub fn is_deezer_id(id: &str) -> bool {
    id.trim().starts_with(DEEZER_ID_PREFIX)
}

/// Extracts the raw Tidal numeric track ID from `tidal:track:<id>`.
pub fn parse_tidal_track_id(id: &str) -> Option<&str> {
    let raw = id.trim().strip_prefix(TIDAL_TRACK_PREFIX)?;
    let clean = raw.trim();
    (!clean.is_empty() && clean.bytes().all(|b| b.is_ascii_digit())).then_some(clean)
}

/// Extracts the raw Qobuz numeric track ID from `qobuz:track:<id>`.
pub fn parse_qobuz_track_id(id: &str) -> Option<&str> {
    let raw = id.trim().strip_prefix(QOBUZ_TRACK_PREFIX)?;
    let clean = raw.trim();
    (!clean.is_empty() && clean.bytes().all(|b| b.is_ascii_digit())).then_some(clean)
}

/// Extracts the raw Deezer numeric track ID from `deezer:track:<id>`.
pub fn parse_deezer_track_id(id: &str) -> Option<&str> {
    let raw = id.trim().strip_prefix(DEEZER_TRACK_PREFIX)?;
    let clean = raw.trim();
    (!clean.is_empty() && clean.bytes().all(|b| b.is_ascii_digit())).then_some(clean)
}

/// Strict allowlist for canonical 11-character YouTube Music video IDs (`[A-Za-z0-9_-]{11}`).
/// Rejects all namespaced IDs (`tidal:`, `qobuz:`, `ext:`, `local:`, `jiosaavn:`, self-hosted, etc.).
pub fn is_valid_ytm_video_id(raw: &str) -> bool {
    let clean = raw.trim();
    clean.len() == 11
        && clean
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
}

/// Infers `ProviderSource` from a canonical track ID prefix, defaulting to `YouTubeMusic`.
pub fn provider_source_from_track_id(id: &str) -> ProviderSource {
    let clean = id.trim();
    if clean.starts_with(TIDAL_ID_PREFIX) {
        ProviderSource::Tidal
    } else if clean.starts_with(QOBUZ_ID_PREFIX) {
        ProviderSource::Qobuz
    } else if clean.starts_with(DEEZER_ID_PREFIX) {
        ProviderSource::Deezer
    } else if crate::extensions::adapter::parse_extension_track_id(clean).is_some()
        || clean.starts_with("ext:")
    {
        ProviderSource::Extension
    } else if clean.starts_with("spotify:") {
        ProviderSource::Spotify
    } else {
        ProviderSource::YouTubeMusic
    }
}

/// Exact origin classification for a `Track`, used by telemetry/history/radio isolation firewalls.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum TrackOrigin {
    YouTubeMusic,
    Tidal,
    Qobuz,
    Deezer,
    Spotify,
    Extension,
    JioSaavn,
    Local,
    SelfHosted,
    Unknown,
}

fn default_provider_source() -> ProviderSource {
    ProviderSource::YouTubeMusic
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Track {
    pub id: String,
    pub title: String,
    pub artist: String,
    #[serde(default)]
    pub album: String,
    #[serde(default)]
    pub duration_secs: Option<u64>,
    #[serde(default)]
    pub thumbnail_url: Option<String>,
    #[serde(default = "default_provider_source")]
    pub source: ProviderSource,
    /// Optional resolved audio quality label (for example, "OPUS 137kbps · HQ").
    #[serde(default)]
    pub audio_badge: Option<String>,
    /// Playlist item identifier required by YouTube Music to remove a song from a playlist.
    #[serde(default)]
    pub set_video_id: Option<String>,
    #[serde(default)]
    pub liked: bool,
    /// YouTube Music album browse ID (e.g. `MPREb_...`) when supplied by the source item.
    #[serde(default)]
    pub album_id: Option<String>,
    /// Whether YouTube Music marks this track with `MUSIC_EXPLICIT_BADGE`.
    #[serde(default)]
    pub is_explicit: bool,
}

impl Track {
    /// Returns true when this track originates from the optional JioSaavn module.
    pub fn is_jiosaavn(&self) -> bool {
        self.id.starts_with(jiosaavn::ID_PREFIX)
    }

    /// Returns true when this track originates from the local filesystem scanner.
    pub fn is_local(&self) -> bool {
        self.id.starts_with(local::LOCAL_ID_PREFIX)
    }

    /// Returns true when this track originates from a configured self-hosted server.
    pub fn is_self_hosted(&self) -> bool {
        servers::parse_server_item_id(&self.id).is_some()
    }

    /// Returns true when this track originates from a user-installed `.sflx` extension.
    pub fn is_extension(&self) -> bool {
        self.source == ProviderSource::Extension
            || crate::extensions::adapter::parse_extension_track_id(&self.id).is_some()
    }

    /// Returns true when this track originates from the native Tidal catalog.
    pub fn is_tidal(&self) -> bool {
        self.source == ProviderSource::Tidal || is_tidal_id(&self.id)
    }

    /// Returns true when this track originates from the native Qobuz catalog.
    pub fn is_qobuz(&self) -> bool {
        self.source == ProviderSource::Qobuz || is_qobuz_id(&self.id)
    }

    /// Returns true when this track originates from the native Deezer catalog.
    pub fn is_deezer(&self) -> bool {
        self.source == ProviderSource::Deezer || is_deezer_id(&self.id)
    }

    /// Classifies the authoritative origin of this track.
    pub fn origin(&self) -> TrackOrigin {
        if self.is_local() {
            TrackOrigin::Local
        } else if self.is_self_hosted() {
            TrackOrigin::SelfHosted
        } else if self.is_extension() {
            TrackOrigin::Extension
        } else if self.is_jiosaavn() {
            TrackOrigin::JioSaavn
        } else if self.is_tidal() {
            TrackOrigin::Tidal
        } else if self.is_qobuz() {
            TrackOrigin::Qobuz
        } else if self.is_deezer() {
            TrackOrigin::Deezer
        } else if self.source == ProviderSource::Spotify || self.id.starts_with("spotify:") {
            TrackOrigin::Spotify
        } else if self.source == ProviderSource::YouTubeMusic && is_valid_ytm_video_id(&self.id) {
            TrackOrigin::YouTubeMusic
        } else {
            TrackOrigin::Unknown
        }
    }

    /// Returns true strictly for native YouTube Music catalog tracks with valid 11-char video IDs.
    pub fn is_ytm_native(&self) -> bool {
        self.origin() == TrackOrigin::YouTubeMusic
    }

    /// Returns `(extension_id, native_track_id)` when this track originates from an extension.
    pub fn extension_parts(&self) -> Option<(&str, &str)> {
        crate::extensions::adapter::parse_extension_track_id(&self.id)
    }

    /// Returns the short 3-letter source badge displayed in track lists (`YTM`, `TDL`, `QBZ`, `SPF`, `JIO`, `LOC`, `EXT`, `JFN`, `SUB`, `DAV`, `SMB`).
    pub fn source_tag(&self) -> &'static str {
        if self.is_jiosaavn() {
            "JIO"
        } else if self.is_local() {
            "LOC"
        } else if self.is_extension() {
            "EXT"
        } else if let Some(item) = servers::parse_server_item_id(&self.id) {
            item.kind.short_tag()
        } else if self.is_tidal() {
            "TDL"
        } else if self.is_qobuz() {
            "QBZ"
        } else if self.is_deezer() {
            "DZR"
        } else {
            self.source.short_tag()
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct Playlist {
    pub id: String,
    pub name: String,
    pub source: ProviderSource,
    pub track_count: Option<usize>,
    pub thumbnail_url: Option<String>,
    /// True when this playlist is owned by the signed-in user rather than a saved community/auto playlist.
    #[serde(default)]
    pub is_owned: bool,
}

pub use crate::http::http_client_builder;

pub fn build_http_client() -> reqwest::Client {
    http_client_builder()
        .timeout(Duration::from_secs(12))
        .connect_timeout(Duration::from_secs(6))
        .pool_max_idle_per_host(12)
        .pool_idle_timeout(Duration::from_secs(90))
        .tcp_keepalive(Duration::from_secs(30))
        .user_agent(crate::http::SONATA_BROWSER_USER_AGENT)
        .build()
        .unwrap_or_else(|_| http_client_builder().build().expect("http client"))
}

/// Long-lived HTTP client for media streaming proxies: enforces connect and per-chunk read
/// timeouts without a total-request deadline that would kill paused or buffered audio streams.
pub fn build_streaming_http_client() -> reqwest::Client {
    http_client_builder()
        .connect_timeout(Duration::from_secs(10))
        .read_timeout(Duration::from_secs(25))
        .pool_max_idle_per_host(8)
        .pool_idle_timeout(Duration::from_secs(90))
        .tcp_keepalive(Duration::from_secs(30))
        .user_agent(crate::http::SONATA_BROWSER_USER_AGENT)
        .build()
        .unwrap_or_else(|_| {
            http_client_builder()
                .build()
                .expect("streaming http client")
        })
}

/// Streams a `reqwest::Response` body up to `max_bytes`, failing if the server declares or sends more.
pub async fn read_response_bytes_limited(
    mut resp: reqwest::Response,
    max_bytes: usize,
    provider_tag: &str,
) -> Result<Vec<u8>, crate::error::CoreError> {
    if resp
        .content_length()
        .is_some_and(|len| len > max_bytes as u64)
    {
        return Err(crate::error::CoreError::invalid_response(
            provider_tag,
            format!("response exceeded {max_bytes}-byte limit"),
        ));
    }
    let initial = resp
        .content_length()
        .and_then(|len| usize::try_from(len).ok())
        .map_or(0, |len| len.min(max_bytes));
    let mut buf = Vec::with_capacity(initial);
    while let Some(chunk) = resp
        .chunk()
        .await
        .map_err(|err| crate::error::CoreError::from_reqwest(provider_tag, &err))?
    {
        if buf.len().saturating_add(chunk.len()) > max_bytes {
            return Err(crate::error::CoreError::invalid_response(
                provider_tag,
                format!("response exceeded {max_bytes}-byte limit"),
            ));
        }
        buf.extend_from_slice(&chunk);
    }
    Ok(buf)
}

/// Streams a UTF-8 text response body up to `max_bytes`.
pub async fn read_response_text_limited(
    resp: reqwest::Response,
    max_bytes: usize,
    provider_tag: &str,
) -> Result<String, crate::error::CoreError> {
    let bytes = read_response_bytes_limited(resp, max_bytes, provider_tag).await?;
    Ok(String::from_utf8_lossy(&bytes).into_owned())
}

/// Streams a JSON response body up to `max_bytes` and deserializes it as `T`.
pub async fn read_response_json_limited<T: serde::de::DeserializeOwned>(
    resp: reqwest::Response,
    max_bytes: usize,
    provider_tag: &str,
) -> Result<T, crate::error::CoreError> {
    let bytes = read_response_bytes_limited(resp, max_bytes, provider_tag).await?;
    serde_json::from_slice(&bytes).map_err(|err| {
        crate::error::CoreError::invalid_response(provider_tag, format!("malformed JSON: {err}"))
    })
}

pub fn format_duration(secs: Option<u64>) -> String {
    match secs {
        Some(s) => format!("{}:{:02}", s / 60, s % 60),
        None => "--:--".to_string(),
    }
}

pub fn parse_duration_text(text: &str) -> Option<u64> {
    let parts: Vec<u64> = text
        .trim()
        .split(':')
        .filter_map(|p| p.parse::<u64>().ok())
        .collect();
    match parts.as_slice() {
        [m, s] => Some(m * 60 + s),
        [h, m, s] => Some(h * 3600 + m * 60 + s),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn track_with(id: &str, source: ProviderSource) -> Track {
        Track {
            id: id.to_string(),
            title: "Song".to_string(),
            artist: "Artist".to_string(),
            album: String::new(),
            duration_secs: Some(180),
            thumbnail_url: None,
            source,
            audio_badge: None,
            set_video_id: None,
            liked: false,
            album_id: None,
            is_explicit: false,
        }
    }

    #[test]
    fn strict_ytm_video_id_rejects_namespaced_and_malformed_ids() {
        assert!(is_valid_ytm_video_id("dQw4w9WgXcQ"));
        assert!(is_valid_ytm_video_id("Ab_12-cdE34"));
        assert!(!is_valid_ytm_video_id(""));
        assert!(!is_valid_ytm_video_id("short"));
        assert!(!is_valid_ytm_video_id("toolongvideoid123"));
        assert!(!is_valid_ytm_video_id("tidal:track:123456"));
        assert!(!is_valid_ytm_video_id("qobuz:track:987654"));
        assert!(!is_valid_ytm_video_id("ext:tidal-ext:123"));
        assert!(!is_valid_ytm_video_id("local:%2Fmusic%2Fs.flac"));
        assert!(!is_valid_ytm_video_id("jiosaavn:xyz123"));
        assert!(!is_valid_ytm_video_id("jellyfin:jf-1:item"));
        assert!(!is_valid_ytm_video_id("dQw4w9WgXc!"));
    }

    #[test]
    fn track_origin_and_source_tags_isolate_every_provider() {
        let ytm = track_with("dQw4w9WgXcQ", ProviderSource::YouTubeMusic);
        assert_eq!(ytm.origin(), TrackOrigin::YouTubeMusic);
        assert!(ytm.is_ytm_native());
        assert_eq!(ytm.source_tag(), "YTM");

        let tidal = track_with("tidal:track:12345678", ProviderSource::Tidal);
        assert_eq!(tidal.origin(), TrackOrigin::Tidal);
        assert!(!tidal.is_ytm_native());
        assert_eq!(tidal.source_tag(), "TDL");
        assert_eq!(parse_tidal_track_id(&tidal.id), Some("12345678"));

        let qobuz = track_with("qobuz:track:87654321", ProviderSource::Qobuz);
        assert_eq!(qobuz.origin(), TrackOrigin::Qobuz);
        assert!(!qobuz.is_ytm_native());
        assert_eq!(qobuz.source_tag(), "QBZ");
        assert_eq!(parse_qobuz_track_id(&qobuz.id), Some("87654321"));

        let ext = track_with("ext:my-ext:99", ProviderSource::Extension);
        assert_eq!(ext.origin(), TrackOrigin::Extension);
        assert!(!ext.is_ytm_native());
        assert_eq!(ext.source_tag(), "EXT");

        // Even if a caller accidentally tags a Tidal/Qobuz ID as YouTubeMusic, origin catches it.
        let mislabeled = track_with("tidal:track:42", ProviderSource::YouTubeMusic);
        assert_eq!(mislabeled.origin(), TrackOrigin::Tidal);
        assert!(!mislabeled.is_ytm_native());
        assert_eq!(mislabeled.source_tag(), "TDL");
    }

    #[test]
    fn catalog_provider_roundtrips_keys() {
        for p in [
            CatalogProvider::YouTubeMusic,
            CatalogProvider::Tidal,
            CatalogProvider::Qobuz,
            CatalogProvider::Deezer,
        ] {
            assert_eq!(CatalogProvider::from_key(p.as_key()), Some(p));
            assert_eq!(
                p.liked_cache_key(),
                format!(
                    "{}:{}",
                    p.provider_source().short_tag(),
                    p.liked_playlist_id()
                )
            );
            assert!(is_liked_songs_playlist_id(p.liked_playlist_id()));
        }
    }

    #[test]
    fn provider_source_tag_roundtrip_and_liked_id_matching() {
        for src in [
            ProviderSource::YouTubeMusic,
            ProviderSource::Tidal,
            ProviderSource::Qobuz,
            ProviderSource::Deezer,
            ProviderSource::Spotify,
            ProviderSource::Extension,
        ] {
            assert_eq!(ProviderSource::from_short_tag(src.short_tag()), Some(src));
            assert_eq!(
                ProviderSource::from_short_tag(&src.short_tag().to_ascii_lowercase()),
                Some(src)
            );
        }
        assert_eq!(ProviderSource::from_short_tag("LOC"), None);
        assert!(ProviderSource::Tidal.is_native_lossless());
        assert!(ProviderSource::Qobuz.is_native_lossless());
        assert!(ProviderSource::Deezer.is_native_lossless());
        assert!(!ProviderSource::YouTubeMusic.is_native_lossless());

        assert!(is_liked_songs_playlist_id("VLLM"));
        assert!(is_liked_songs_playlist_id("LM"));
        assert!(is_liked_songs_playlist_id("tidal:liked"));
        assert!(is_liked_songs_playlist_id("TIDAL:LIKED"));
        assert!(is_liked_songs_playlist_id("qobuz:liked"));
        assert!(is_liked_songs_playlist_id("deezer:liked"));
        assert!(!is_liked_songs_playlist_id("deezer:playlist:42"));
    }
}
