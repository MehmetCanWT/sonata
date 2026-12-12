//! Shared music provider models, HTTP client builder, and submodule exports.
//!
//! 1. **Provider Modules**: `hifi` (stream resolution), `jiosaavn` (optional 320kbps AAC module),
//!    `local` (local audio scanner/tag parser), `servers` (self-hosted Jellyfin, Subsonic, WebDAV,
//!    SMB), `spotify`, and `ytmusic`.
//! 2. **Core Models**: `Track`, `Playlist`, and `ProviderSource` represent cross-provider items uniformly.

pub mod hifi;
pub mod jiosaavn;
pub mod local;
pub mod profile;
pub mod servers;
pub mod spotify;
pub mod ytmusic;

use serde::{Deserialize, Serialize};
use std::time::Duration;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum ProviderSource {
    YouTubeMusic,
    Spotify,
}

impl ProviderSource {
    pub fn short_tag(self) -> &'static str {
        match self {
            Self::YouTubeMusic => "YTM",
            Self::Spotify => "SPF",
        }
    }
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
        crate::extensions::adapter::parse_extension_track_id(&self.id).is_some()
    }

    /// Returns `(extension_id, native_track_id)` when this track originates from an extension.
    pub fn extension_parts(&self) -> Option<(&str, &str)> {
        crate::extensions::adapter::parse_extension_track_id(&self.id)
    }

    /// Returns the short 3-letter source badge displayed in track lists (`YTM`, `SPF`, `JIO`, `LOC`, `EXT`, `JFN`, `SUB`, `DAV`, `SMB`).
    pub fn source_tag(&self) -> &'static str {
        if self.is_jiosaavn() {
            "JIO"
        } else if self.is_local() {
            "LOC"
        } else if self.is_extension() {
            "EXT"
        } else if let Some(item) = servers::parse_server_item_id(&self.id) {
            item.kind.short_tag()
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

pub fn build_http_client() -> reqwest::Client {
    reqwest::Client::builder()
        .timeout(Duration::from_secs(12))
        .connect_timeout(Duration::from_secs(6))
        .pool_max_idle_per_host(12)
        .pool_idle_timeout(Duration::from_secs(90))
        .tcp_keepalive(Duration::from_secs(30))
        .user_agent("Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36")
        .build()
        .unwrap_or_else(|_| reqwest::Client::new())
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
