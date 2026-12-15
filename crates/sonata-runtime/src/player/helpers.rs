//! Shared playback helpers for Linux Sonata clients (TUI and Desktop).
//!
//! 1. **Audio Badge & Source Tagging (`merge_measured_audio_badge`, `track_source_tag`)**:
//!    Preserves source provenance tags on measured `mpv` telemetry and maps tracks to canonical
//!    short tags (`LOC`, `SMB`, `JFN`, `SUB`, `DAV`, `JIO`, `SPF`, `YTM`).
//! 2. **Listen & Scrobble Tracking (`ActiveListenSession`, `FinalizedListen`, `spawn_scrobble_*`,
//!    `spawn_record_finalized_listen`)**: Accumulates active playback duration, triggers scrobble
//!    submissions, reports YTM watchtime, and records listening statistics off-thread.
//! 3. **Discord & Lyrics Helpers (`discord_config_from`, `discord_track_info`,
//!    `spawn_lyrics_transforms`, `remaining_sleep_secs`, `now_unix_secs`)**: Shared metadata
//!    projections and background lyrics translation/romanization tasks.

use crate::config::AppConfig;
use crate::discord::{DiscordConfig, DiscordTrackInfo};
use sonata_core::lyrics::{
    romanize_lyrics_state, translate_lyrics_state, LyricsProviderResult, LyricsState,
    LyricsSyncKind,
};
use sonata_core::paths::CorePaths;
use sonata_core::player::PlaybackTaskSet;
use sonata_core::providers::ytmusic::YtMusicClient;
use sonata_core::providers::{is_deezer_id, is_qobuz_id, is_tidal_id, ProviderSource, Track};
use sonata_core::redaction::sensitive_text;
use sonata_core::scrobble::{should_scrobble, ScrobbleClient, ScrobbleConfig, ScrobbleTrack};
use sonata_core::stats::{StatsDb, StatsSummary, StatsWindow};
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

/// Orders parallel multi-provider lyrics candidates by user-configured provider priority
/// (default NetEase `#1`), keeping self-hosted `"server"` synced results highest and breaking
/// ties by sync granularity (`WordSynced` > `LineSynced` > `Plain`) and quality score.
pub fn order_lyrics_provider_results(
    mut results: Vec<LyricsProviderResult>,
    provider_order: &[String],
) -> Vec<LyricsProviderResult> {
    results.sort_by(|a, b| {
        let rank_of = |res: &LyricsProviderResult| -> (u8, usize) {
            let id = res.provider_id.to_ascii_lowercase();
            if id == "server" && res.sync_kind != LyricsSyncKind::Plain {
                return (0, 0);
            }
            if let Some(pos) = provider_order
                .iter()
                .position(|p| p.eq_ignore_ascii_case(&id))
            {
                return (1, pos);
            }
            (2, usize::MAX)
        };
        rank_of(a)
            .cmp(&rank_of(b))
            .then_with(|| b.sync_kind.cmp(&a.sync_kind))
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

/// Builds a [`DiscordConfig`] from [`AppConfig`], preserving the immutable official Sonata App ID.
pub fn discord_config_from(config: &AppConfig) -> DiscordConfig {
    DiscordConfig {
        enabled: config.discord_rpc_enabled,
        ..DiscordConfig::default()
    }
}

/// Builds sanitized [`DiscordTrackInfo`] for Rich Presence, stripping YouTube Music links and
/// private/local artwork for personal, local, or self-hosted tracks.
pub fn discord_track_info(track: &Track, duration_secs: Option<f64>) -> DiscordTrackInfo {
    let mut info = DiscordTrackInfo::from_track(track);
    if let Some(dur) = duration_secs.filter(|d| *d > 0.0) {
        info.duration_secs = Some(dur);
    }
    if sonata_core::playlists::is_personal_track_id(&track.id)
        || track.is_local()
        || track.is_self_hosted()
    {
        info.listen_url = None;
        info.buttons.clear();
        if track.thumbnail_url.is_none() || track.is_local() || track.is_self_hosted() {
            info.artwork_url = None;
        }
    }
    info
}

/// Per-track active listening session shared between TUI and Desktop for scrobbling and stats.
#[derive(Debug, Clone)]
pub struct ActiveListenSession {
    pub play_seq: u64,
    pub track: Track,
    pub started_at_unix: u64,
    pub accumulated_secs: f64,
    pub last_tick: Option<Instant>,
    pub stats_recorded: bool,
}

/// Finalized play record ready for YTM watchtime reporting and SQLite stats persistence.
#[derive(Debug, Clone)]
pub struct FinalizedListen {
    pub track: Track,
    pub duration_secs: u64,
    pub played_secs: u64,
    pub started_at_unix: u64,
}

impl ActiveListenSession {
    /// Starts tracking a newly loaded track generation.
    pub fn start(play_seq: u64, track: Track, started_at_unix: u64) -> Self {
        Self {
            play_seq,
            track,
            started_at_unix,
            accumulated_secs: 0.0,
            last_tick: Some(Instant::now()),
            stats_recorded: false,
        }
    }

    /// Freezes elapsed listening accumulation while paused.
    pub fn pause(&mut self) {
        if let Some(prev) = self.last_tick.take() {
            let delta = prev.elapsed().as_secs_f64().clamp(0.0, 2.0);
            self.accumulated_secs += delta;
        }
    }

    /// Resumes elapsed listening accumulation after unpausing.
    pub fn resume(&mut self) {
        if self.last_tick.is_none() {
            self.last_tick = Some(Instant::now());
        }
    }

    /// Advances listening time if `self.play_seq == play_seq`, returning the bounded tick delta.
    pub fn advance(&mut self, play_seq: u64) -> Option<f64> {
        if self.play_seq != play_seq {
            return None;
        }
        let now = Instant::now();
        let delta = self
            .last_tick
            .map(|prev| {
                now.saturating_duration_since(prev)
                    .as_secs_f64()
                    .clamp(0.0, 2.0)
            })
            .unwrap_or(0.0);
        self.last_tick = Some(now);
        self.accumulated_secs += delta;
        Some(delta)
    }

    /// Pauses the session and returns a [`FinalizedListen`] once if it meets scrobble/stats
    /// duration thresholds.
    pub fn finalize_if_eligible(&mut self) -> Option<FinalizedListen> {
        self.pause();
        if self.stats_recorded {
            return None;
        }
        let played_secs = self.accumulated_secs.round() as u64;
        let duration_secs = self.track.duration_secs.unwrap_or(0);
        if !should_scrobble(self.track.duration_secs, played_secs) {
            return None;
        }
        self.stats_recorded = true;
        Some(FinalizedListen {
            track: self.track.clone(),
            duration_secs,
            played_secs,
            started_at_unix: self.started_at_unix,
        })
    }
}

/// Spawns a background scrobble `update_now_playing` call when configured and metadata is non-empty.
pub fn spawn_scrobble_now_playing<F>(
    client: ScrobbleClient,
    cfg: ScrobbleConfig,
    track: ScrobbleTrack,
    client_name: &'static str,
    on_error: F,
) where
    F: FnOnce(Option<String>) + Send + 'static,
{
    if !cfg.any_configured() || track.title.trim().is_empty() || track.artist.trim().is_empty() {
        return;
    }
    tokio::spawn(async move {
        match client.update_now_playing(&cfg, &track).await {
            Ok(()) => on_error(None),
            Err(err) => {
                let safe = sensitive_text(&err.to_string());
                tracing::debug!(client = client_name, error = %safe, "scrobble now-playing failed");
                on_error(Some(safe));
            }
        }
    });
}

/// Spawns a background scrobble submission call when any scrobble provider is configured.
pub fn spawn_scrobble_submit<F>(
    client: ScrobbleClient,
    cfg: ScrobbleConfig,
    track: ScrobbleTrack,
    started_at: u64,
    client_name: &'static str,
    on_error: F,
) where
    F: FnOnce(Option<String>) + Send + 'static,
{
    if !cfg.any_configured() {
        return;
    }
    tokio::spawn(async move {
        match client.scrobble(&cfg, &track, Some(started_at)).await {
            Ok(()) => on_error(None),
            Err(err) => {
                let safe = sensitive_text(&err.to_string());
                tracing::debug!(client = client_name, error = %safe, "scrobble submit failed");
                on_error(Some(safe));
            }
        }
    });
}

/// Persists a [`FinalizedListen`] to YTM watchtime (when eligible) and SQLite `stats_db`,
/// invoking `on_summary` if `refresh_window` is active.
pub fn spawn_record_finalized_listen<F>(
    finalized: FinalizedListen,
    personal_only_mode: bool,
    ytm: &YtMusicClient,
    stats_db: Option<StatsDb>,
    refresh_window: Option<StatsWindow>,
    client_name: &'static str,
    on_summary: F,
) where
    F: FnOnce(StatsWindow, StatsSummary) + Send + 'static,
{
    let ytm_watchtime_track = (!personal_only_mode
        && ytm.is_authenticated()
        && !finalized.track.id.is_empty()
        && !finalized.track.is_local()
        && !finalized.track.is_jiosaavn()
        && !finalized.track.is_self_hosted())
    .then(|| {
        (
            ytm.clone(),
            finalized.track.id.clone(),
            finalized.track.duration_secs,
        )
    });
    if let Some((ytm_client, vid, dur)) = ytm_watchtime_track {
        let played = finalized.played_secs;
        tokio::spawn(async move {
            let _ = ytm_client.report_watchtime(&vid, played, dur).await;
        });
    }
    record_finalized_listen_stats(finalized, stats_db, refresh_window, client_name, on_summary);
}

/// Persists a [`FinalizedListen`] with multi-provider remote history sync (`YouTubeMusic`
/// watchtime and `Deezer` `log.listen`, strictly isolated to the active signed-in provider)
/// and SQLite `stats_db`. Local/self-hosted tracks are never attributed to remote services.
pub fn spawn_record_finalized_listen_for_catalog<F>(
    finalized: FinalizedListen,
    personal_only_mode: bool,
    catalog: &crate::catalog::CatalogSession,
    stats_db: Option<StatsDb>,
    refresh_window: Option<StatsWindow>,
    client_name: &'static str,
    on_summary: F,
) where
    F: FnOnce(StatsWindow, StatsSummary) + Send + 'static,
{
    if !personal_only_mode
        && !finalized.track.id.is_empty()
        && !finalized.track.is_local()
        && !finalized.track.is_jiosaavn()
        && !finalized.track.is_self_hosted()
        && !finalized.track.is_extension()
    {
        let catalog_clone = catalog.clone();
        let tid = finalized.track.id.clone();
        let played = finalized.played_secs;
        let dur = finalized.track.duration_secs;
        tokio::spawn(async move {
            match catalog_clone.active_provider() {
                sonata_core::providers::CatalogProvider::YouTubeMusic
                    if catalog_clone.is_provider_enabled(
                        sonata_core::providers::CatalogProvider::YouTubeMusic,
                    ) && sonata_core::providers::is_valid_ytm_video_id(&tid) =>
                {
                    let _ = catalog_clone
                        .ytm()
                        .report_watchtime(&tid, played, dur)
                        .await;
                }
                sonata_core::providers::CatalogProvider::Deezer
                    if catalog_clone
                        .is_provider_enabled(sonata_core::providers::CatalogProvider::Deezer)
                        && is_deezer_id(&tid) =>
                {
                    let _ = catalog_clone.report_playback(&tid, None, dur).await;
                }
                _ => {}
            }
        });
    }
    record_finalized_listen_stats(finalized, stats_db, refresh_window, client_name, on_summary);
}

fn record_finalized_listen_stats<F>(
    finalized: FinalizedListen,
    stats_db: Option<StatsDb>,
    refresh_window: Option<StatsWindow>,
    client_name: &'static str,
    on_summary: F,
) where
    F: FnOnce(StatsWindow, StatsSummary) + Send + 'static,
{
    let Some(db) = stats_db else {
        return;
    };
    let track = finalized.track;
    let duration_secs = finalized.duration_secs;
    let played_secs = finalized.played_secs;
    let started_at = finalized.started_at_unix;
    let source_tag = track_source_tag(&track).to_string();
    tokio::task::spawn_blocking(move || {
        if let Err(err) = db.record_play(
            &track.id,
            &track.title,
            &track.artist,
            &track.album,
            &source_tag,
            duration_secs,
            played_secs,
            started_at,
        ) {
            tracing::debug!(client = client_name, error = %err, "failed to record listening stat");
            return;
        }
        if let Some(window) = refresh_window {
            if let Ok(summary) = db.query_summary(window) {
                on_summary(window, summary);
            }
        }
    });
}

/// Spawns optional background lyrics translation and/or romanization tasks on `media_tasks`
/// whenever `lyrics` contains non-empty synced or plain lines.
#[allow(clippy::too_many_arguments)]
pub fn spawn_lyrics_transforms<FT, FR>(
    media_tasks: &mut PlaybackTaskSet,
    play_seq: u64,
    track_id: String,
    lyrics: &LyricsState,
    http: &reqwest::Client,
    paths: &CorePaths,
    translate_lang: Option<String>,
    run_romanize: bool,
    on_translated: FT,
    on_romanized: FR,
) where
    FT: FnOnce(u64, String, String, Option<Vec<String>>) + Send + 'static,
    FR: FnOnce(u64, String, Option<Vec<String>>) + Send + 'static,
{
    if translate_lang.is_none() && !run_romanize {
        return;
    }
    let has_lines = matches!(lyrics, LyricsState::Synced(lines) if !lines.is_empty())
        || matches!(lyrics, LyricsState::Plain(lines) if !lines.is_empty());
    if !has_lines {
        return;
    }

    if let Some(target_lang) = translate_lang {
        let tid = track_id.clone();
        let http_t = http.clone();
        let paths_t = paths.clone();
        let state_t = lyrics.clone();
        media_tasks.spawn(async move {
            let lines = translate_lyrics_state(&http_t, &paths_t, &tid, &state_t, &target_lang)
                .await
                .unwrap_or(None);
            on_translated(play_seq, tid, target_lang, lines);
        });
    }
    if run_romanize {
        let http_r = http.clone();
        let paths_r = paths.clone();
        let state_r = lyrics.clone();
        media_tasks.spawn(async move {
            let lines = romanize_lyrics_state(&http_r, &paths_r, &track_id, &state_r)
                .await
                .unwrap_or(None);
            on_romanized(play_seq, track_id, lines);
        });
    }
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

    #[test]
    fn discord_helpers_sanitize_self_hosted_and_lock_app_id() {
        let track = sample_track("jellyfin:srv1:item42", ProviderSource::YouTubeMusic);
        let info = discord_track_info(&track, Some(215.0));
        assert!(info.listen_url.is_none());
        assert!(info.buttons.is_empty());
        assert!(info.artwork_url.is_none());

        let cfg = AppConfig {
            discord_rpc_enabled: false,
            discord_app_id: Some("999999999999999999".to_string()),
            ..Default::default()
        };
        let dc = discord_config_from(&cfg);
        assert!(!dc.enabled);
        assert_eq!(
            dc.effective_app_id(),
            crate::discord::DEFAULT_SONATA_DISCORD_APP_ID
        );
    }

    #[test]
    fn active_listen_session_finalizes_once_past_threshold() {
        let track = sample_track("dQw4w9WgXcQ", ProviderSource::YouTubeMusic);
        let mut sess = ActiveListenSession::start(7, track, 1_700_000_000);
        assert!(sess.advance(8).is_none());
        assert!(sess.advance(7).is_some());
        sess.accumulated_secs = 120.0;
        let first = sess.finalize_if_eligible();
        assert!(first.is_some());
        assert!(sess.finalize_if_eligible().is_none());
    }
}
