//! Pure shared playback utilities for Linux Sonata clients (TUI and Desktop).
//!
//! 1. **Audio Badge & Source Tagging (`merge_measured_audio_badge`, `track_source_tag`)**:
//!    Preserves source provenance tags on measured `mpv` telemetry and maps tracks to canonical
//!    short tags (`LOC`, `SMB`, `JFN`, `SUB`, `DAV`, `JIO`, `TDL`, `QBZ`, `DZR`, `EXT`, `SPF`, `YTM`).
//! 2. **Lyrics Candidate Ranking (`order_lyrics_provider_results`, `lyrics_provider_result_to_state`)**:
//!    Orders multi-provider lyrics results by user priority and sync granularity, and converts
//!    selected candidates into [`LyricsState`].
//! 3. **Time & Timer Utilities (`now_unix_secs`, `remaining_sleep_secs`)**: Shared UNIX timestamp
//!    and rounded-up sleep-timer countdown helpers.

use sonata_core::lyrics::{LyricsProviderResult, LyricsState, LyricsSyncKind};
use sonata_core::providers::{is_deezer_id, is_qobuz_id, is_tidal_id, ProviderSource, Track};
use std::time::{Instant, SystemTime, UNIX_EPOCH};

/// Preserves source context tags (e.g., `Cached`, `Offline`, `JioSaavn`, `Jellyfin`) when
/// replacing an initial stream badge with live measured `mpv` codec/bitrate/bit-depth telemetry.
pub fn merge_measured_audio_badge(existing_badge: &str, measured_badge: &str) -> String {
    const SOURCE_TAGS: &[&str] = &[
        "Cached", "Offline", "JioSaavn", "Jellyfin", "Subsonic", "WebDAV", "Video", "Tidal",
        "Qobuz", "Deezer",
    ];
    let measured_trimmed = measured_badge.trim();
    if measured_trimmed.is_empty() {
        return existing_badge.to_string();
    }
    let mut parts: Vec<String> = vec![measured_trimmed.to_string()];
    for token in existing_badge.split(" · ").map(str::trim) {
        if SOURCE_TAGS
            .iter()
            .any(|tag| tag.eq_ignore_ascii_case(token))
            && !parts
                .iter()
                .any(|p| p.to_ascii_lowercase().contains(&token.to_ascii_lowercase()))
        {
            parts.push(token.to_string());
        }
    }
    parts.join(" · ")
}

/// Maps a Sonata track to its canonical short source tag (`LOC`, `SMB`, `JFN`, `SUB`, `DAV`,
/// `JIO`, `TDL`, `QBZ`, `DZR`, `EXT`, `SPF`, `YTM`).
pub fn track_source_tag(track: &Track) -> &'static str {
    if track.id.starts_with("local:") {
        "LOC"
    } else if track.id.starts_with("smb:") {
        "SMB"
    } else if track.id.starts_with("jellyfin:") {
        "JFN"
    } else if track.id.starts_with("subsonic:") {
        "SUB"
    } else if track.id.starts_with("webdav:") {
        "DAV"
    } else if track
        .id
        .starts_with(sonata_core::providers::jiosaavn::ID_PREFIX)
    {
        "JIO"
    } else if is_tidal_id(&track.id) || track.source == ProviderSource::Tidal {
        "TDL"
    } else if is_qobuz_id(&track.id) || track.source == ProviderSource::Qobuz {
        "QBZ"
    } else if is_deezer_id(&track.id) || track.source == ProviderSource::Deezer {
        "DZR"
    } else if track.is_extension() {
        "EXT"
    } else if track.source == ProviderSource::Spotify {
        "SPF"
    } else {
        "YTM"
    }
}

/// Orders parallel multi-provider lyrics candidates by sync granularity (`WordSynced` >
/// `LineSynced` > `Plain`) first, keeping self-hosted `"server"` synced results highest, then
/// applies the user-configured provider priority and quality score as tie-breakers.
pub fn order_lyrics_provider_results(
    mut results: Vec<LyricsProviderResult>,
    provider_order: &[String],
) -> Vec<LyricsProviderResult> {
    results.sort_by(|a, b| {
        let server_synced = |res: &LyricsProviderResult| -> u8 {
            u8::from(
                !(res.provider_id.eq_ignore_ascii_case("server")
                    && res.sync_kind != LyricsSyncKind::Plain),
            )
        };
        let rank_of = |res: &LyricsProviderResult| -> (u8, usize) {
            if let Some(pos) = provider_order
                .iter()
                .position(|p| p.eq_ignore_ascii_case(&res.provider_id))
            {
                return (0, pos);
            }
            (1, usize::MAX)
        };
        server_synced(a)
            .cmp(&server_synced(b))
            .then_with(|| b.sync_kind.cmp(&a.sync_kind))
            .then_with(|| rank_of(a).cmp(&rank_of(b)))
            .then_with(|| b.score.cmp(&a.score))
    });
    results
}

/// Converts a selected [`LyricsProviderResult`] into a [`LyricsState`] for rendering.
pub fn lyrics_provider_result_to_state(result: &LyricsProviderResult) -> LyricsState {
    if !result.lines.is_empty() && result.sync_kind != LyricsSyncKind::Plain {
        LyricsState::Synced(result.lines.clone())
    } else if !result.plain_lyrics.is_empty() {
        LyricsState::Plain(result.plain_lyrics.clone())
    } else {
        LyricsState::NotFound
    }
}

/// Returns current UNIX epoch seconds (or `0` if the system clock precedes the UNIX epoch).
pub fn now_unix_secs() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

/// Returns rounded-up remaining sleep-timer seconds, or `None` if expired/unset.
pub fn remaining_sleep_secs(deadline: Option<Instant>) -> Option<u64> {
    let deadline = deadline?;
    let rem = deadline.saturating_duration_since(Instant::now());
    let secs = rem.as_secs() + u64::from(rem.subsec_nanos() > 0);
    (secs > 0).then_some(secs)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample_track(id: &str, source: ProviderSource) -> Track {
        Track {
            id: id.to_string(),
            title: "Test Song".to_string(),
            artist: "Test Artist".to_string(),
            album: "Test Album".to_string(),
            album_id: None,
            duration_secs: Some(215),
            thumbnail_url: None,
            source,
            liked: false,
            is_explicit: false,
            set_video_id: None,
            audio_badge: None,
        }
    }

    #[test]
    fn merge_measured_audio_badge_preserves_source_context() {
        assert_eq!(
            merge_measured_audio_badge("FLAC · Cached", "FLAC · 880 kbps · 16-bit/44.1kHz"),
            "FLAC · 880 kbps · 16-bit/44.1kHz · Cached"
        );
        assert_eq!(
            merge_measured_audio_badge("AAC 320kbps · JioSaavn", "AAC · 320 kbps"),
            "AAC · 320 kbps · JioSaavn"
        );
        assert_eq!(
            merge_measured_audio_badge("OPUS 160kbps · HQ", "OPUS · 158 kbps"),
            "OPUS · 158 kbps"
        );
        assert_eq!(
            merge_measured_audio_badge("FLAC · Offline", ""),
            "FLAC · Offline"
        );
    }

    #[test]
    fn track_source_tag_covers_all_providers() {
        assert_eq!(
            track_source_tag(&sample_track("local:/a.flac", ProviderSource::YouTubeMusic)),
            "LOC"
        );
        assert_eq!(
            track_source_tag(&sample_track("smb:s1:a.flac", ProviderSource::YouTubeMusic)),
            "SMB"
        );
        assert_eq!(
            track_source_tag(&sample_track("jellyfin:s1:1", ProviderSource::YouTubeMusic)),
            "JFN"
        );
        assert_eq!(
            track_source_tag(&sample_track("subsonic:s1:1", ProviderSource::YouTubeMusic)),
            "SUB"
        );
        assert_eq!(
            track_source_tag(&sample_track("webdav:s1:1", ProviderSource::YouTubeMusic)),
            "DAV"
        );
        assert_eq!(
            track_source_tag(&sample_track("jiosaavn:123", ProviderSource::YouTubeMusic)),
            "JIO"
        );
        assert_eq!(
            track_source_tag(&sample_track("spf1", ProviderSource::Spotify)),
            "SPF"
        );
        assert_eq!(
            track_source_tag(&sample_track("dQw4w9WgXcQ", ProviderSource::YouTubeMusic)),
            "YTM"
        );
    }
}
