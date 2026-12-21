//! Stateful listen, scrobble, Discord Rich Presence, and now-playing telemetry controller.
//!
//! 1. **Listen & Scrobble Lifecycle**: owns `ActiveListenSession` and `ScrobbleTracker`, accumulating
//!    active playback time, submitting scrobbles past threshold, and finalizing listens once.
//! 2. **Privacy-Safe Telemetry**: enforces strict local/personal/self-hosted isolation when reporting
//!    playback starts, watchtime, and Discord Rich Presence metadata.
//! 3. **Deduplicated File Exports**: owns `last_exported_state` and `last_lyrics_export_key` to avoid
//!    redundant writes to `$XDG_RUNTIME_DIR/sonata/{now_playing,lyrics}.json`.

use crate::catalog::CatalogSession;
use crate::config::AppConfig;
use crate::discord::{DiscordConfig, DiscordPlaybackState, DiscordRpcHandle, DiscordTrackInfo};
use crate::media::{
    self, build_lyrics_export_key, write_lyrics_export_bg, write_now_playing_bg, ExportFingerprint,
    LyricsExport, NowPlayingAudioTelemetry, NowPlayingExport, NowPlayingInput,
};
use crate::mpris::sanitize_external_art_fallback;
use crate::player::helpers::{now_unix_secs, track_source_tag};
use sonata_core::lyrics::LyricsState;
use sonata_core::playlists::is_personal_track_id;
use sonata_core::providers::Track;
use sonata_core::redaction::sensitive_text;
use sonata_core::scrobble::{
    should_scrobble, ScrobbleClient, ScrobbleConfig, ScrobbleTrack, ScrobbleTracker,
};
use sonata_core::stats::{PlayOutcome, StatsDb, StatsSummary, StatsWindow};
use std::path::Path;
use std::sync::Arc;
use std::time::Instant;

/// Per-track active listening session shared between TUI and Desktop for scrobbling and stats.
#[derive(Debug, Clone)]
pub(crate) struct ActiveListenSession {
    pub play_seq: u64,
    pub track: Track,
    pub started_at_unix: u64,
    pub accumulated_secs: f64,
    pub last_tick: Option<Instant>,
    pub stats_recorded: bool,
}

/// Finalized play record ready for remote history reporting and SQLite stats persistence.
#[derive(Debug, Clone)]
pub(crate) struct FinalizedListen {
    pub track: Track,
    pub duration_secs: u64,
    pub played_secs: u64,
    pub started_at_unix: u64,
}

impl ActiveListenSession {
    pub(crate) fn start(play_seq: u64, track: Track, started_at_unix: u64) -> Self {
        Self {
            play_seq,
            track,
            started_at_unix,
            accumulated_secs: 0.0,
            last_tick: Some(Instant::now()),
            stats_recorded: false,
        }
    }

    pub(crate) fn pause(&mut self) {
        if let Some(prev) = self.last_tick.take() {
            let delta = prev.elapsed().as_secs_f64().clamp(0.0, 2.0);
            self.accumulated_secs += delta;
        }
    }

    pub(crate) fn resume(&mut self) {
        if self.last_tick.is_none() {
            self.last_tick = Some(Instant::now());
        }
    }

    pub(crate) fn advance(&mut self, play_seq: u64) -> Option<f64> {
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

    pub(crate) fn finalize_if_eligible(&mut self) -> Option<FinalizedListen> {
        self.pause();
        if self.stats_recorded {
            return None;
        }
        let played_secs = self.accumulated_secs.round() as u64;
        let duration_secs = self.track.duration_secs.unwrap_or(0);
        let outcome = PlayOutcome::classify(duration_secs, played_secs);
        if outcome == PlayOutcome::Browsed {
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

fn spawn_scrobble_now_playing<F>(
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

fn spawn_scrobble_submit<F>(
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

fn spawn_record_finalized_listen_for_catalog<F>(
    finalized: FinalizedListen,
    personal_only_mode: bool,
    catalog: &CatalogSession,
    stats_db: Option<StatsDb>,
    refresh_window: Option<StatsWindow>,
    client_name: &'static str,
    on_summary: F,
) where
    F: FnOnce(StatsWindow, StatsSummary) + Send + 'static,
{
    if !personal_only_mode
        && should_scrobble(finalized.track.duration_secs, finalized.played_secs)
        && !finalized.track.id.is_empty()
        && !is_personal_track_id(&finalized.track.id)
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
                sonata_core::providers::CatalogProvider::YouTubeMusic => {
                    let _ = catalog_clone.report_watchtime(&tid, played, dur).await;
                }
                sonata_core::providers::CatalogProvider::Deezer => {
                    let _ = catalog_clone.report_playback(&tid, None, dur).await;
                }
                _ => {}
            }
        });
    }
    record_finalized_listen_stats(finalized, stats_db, refresh_window, client_name, on_summary);
}

fn local_tz_offset_secs() -> i64 {
    static OFFSET: std::sync::OnceLock<i64> = std::sync::OnceLock::new();
    *OFFSET.get_or_init(|| {
        #[cfg(unix)]
        {
            if let Ok(out) = std::process::Command::new("date").arg("+%z").output() {
                if out.status.success() {
                    let s = String::from_utf8_lossy(&out.stdout);
                    let t = s.trim();
                    if t.len() == 5 && (t.starts_with('+') || t.starts_with('-')) {
                        let sign = if t.starts_with('-') { -1i64 } else { 1i64 };
                        if let (Ok(hh), Ok(mm)) = (t[1..3].parse::<i64>(), t[3..5].parse::<i64>()) {
                            return sign * (hh * 3600 + mm * 60);
                        }
                    }
                }
            }
        }
        0
    })
}

fn local_hour_from_unix(unix_secs: u64) -> Option<u8> {
    let shifted = (unix_secs as i64).saturating_add(local_tz_offset_secs());
    let secs_in_day = shifted.rem_euclid(86_400);
    Some((secs_in_day / 3600) as u8)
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
    let outcome = PlayOutcome::classify(duration_secs, played_secs);
    let local_hour = local_hour_from_unix(started_at);
    let thumb = track.thumbnail_url.clone();
    tokio::task::spawn_blocking(move || {
        if let Err(err) = db.record_play_with_outcome_and_thumb(
            &track.id,
            &track.title,
            &track.artist,
            &track.album,
            &source_tag,
            duration_secs,
            played_secs,
            started_at,
            outcome,
            local_hour,
            true,
            thumb.as_deref(),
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

/// Inputs for building and deduplicating `now_playing.json` and `lyrics.json` exports.
pub struct NowPlayingExportRequest<'a> {
    pub track: Option<&'a Track>,
    pub loading_track: bool,
    pub paused: bool,
    pub quality: &'a str,
    pub position_secs: f64,
    pub duration_secs: f64,
    pub lyrics: &'a LyricsState,
    pub lyric_position_secs: f64,
    pub translated_lyrics: Option<&'a [String]>,
    pub romanized_lyrics: Option<&'a [String]>,
    pub lyrics_offset_ms: i32,
    pub art_path: Option<&'a Path>,
    pub motion_cover_path: Option<&'a Path>,
    pub ambient_rgb: Option<(u8, u8, u8)>,
    pub audio_telemetry: Option<NowPlayingAudioTelemetry>,
}

/// Outcome of an `export_now_playing` pass indicating which runtime files changed.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct ExportNowPlayingOutcome {
    pub now_playing_written: bool,
    pub lyrics_written: bool,
}

/// Owns per-track listen accumulation, scrobble tracking, and runtime export deduplication.
#[derive(Debug, Clone)]
pub struct ListenTelemetryController {
    client_name: &'static str,
    active_listen_session: Option<ActiveListenSession>,
    scrobble_tracker: Option<ScrobbleTracker>,
    last_exported_state: Option<ExportFingerprint>,
    last_lyrics_export_key: Option<String>,
}

impl ListenTelemetryController {
    /// Creates a new telemetry controller tagged with `client_name` (e.g. `"desktop"` or `"tui"`).
    pub fn new(client_name: &'static str) -> Self {
        Self {
            client_name,
            active_listen_session: None,
            scrobble_tracker: None,
            last_exported_state: None,
            last_lyrics_export_key: None,
        }
    }

    pub fn client_name(&self) -> &'static str {
        self.client_name
    }

    #[cfg(test)]
    pub(crate) fn active_session(&self) -> Option<&ActiveListenSession> {
        self.active_listen_session.as_ref()
    }

    #[cfg(test)]
    pub(crate) fn active_session_mut(&mut self) -> Option<&mut ActiveListenSession> {
        self.active_listen_session.as_mut()
    }

    pub fn last_exported_state(&self) -> Option<&ExportFingerprint> {
        self.last_exported_state.as_ref()
    }

    pub fn last_lyrics_export_key(&self) -> Option<&str> {
        self.last_lyrics_export_key.as_deref()
    }

    /// Invalidates the cached `lyrics.json` deduplication key so the next export rewrites it.
    pub fn invalidate_lyrics_export(&mut self) {
        self.last_lyrics_export_key = None;
    }

    /// Starts listen and scrobble tracking for `track` at `play_seq` and emits Now Playing.
    pub fn start<F>(
        &mut self,
        play_seq: u64,
        track: &Track,
        scrobble_client: &ScrobbleClient,
        scrobble_config: &ScrobbleConfig,
        on_scrobble_error: F,
    ) where
        F: FnOnce(Option<String>) + Send + 'static,
    {
        let now_unix = now_unix_secs();
        let scrobble_track = ScrobbleTrack::from_track(track);
        self.scrobble_tracker = Some(ScrobbleTracker::start(
            track.id.clone(),
            scrobble_track.clone(),
            now_unix,
        ));
        self.active_listen_session = Some(ActiveListenSession::start(
            play_seq,
            track.clone(),
            now_unix,
        ));
        spawn_scrobble_now_playing(
            scrobble_client.clone(),
            scrobble_config.clone(),
            scrobble_track,
            self.client_name,
            on_scrobble_error,
        );
    }

    /// Freezes accumulated listen duration while playback is paused.
    pub fn pause(&mut self) {
        if let Some(ref mut sess) = self.active_listen_session {
            sess.pause();
        }
    }

    /// Resumes accumulated listen duration after unpausing.
    pub fn resume(&mut self) {
        if let Some(ref mut sess) = self.active_listen_session {
            sess.resume();
        }
    }

    /// Clears active listen and scrobble state (e.g. on track transition or stop).
    pub fn clear(&mut self) {
        self.scrobble_tracker = None;
        self.active_listen_session = None;
    }

    /// Advances active listen duration for `play_seq` when playing and submits scrobbles once eligible.
    pub fn advance<F>(
        &mut self,
        play_seq: u64,
        is_playing: bool,
        scrobble_client: &ScrobbleClient,
        scrobble_config: &ScrobbleConfig,
        on_scrobble_error: F,
    ) where
        F: FnOnce(Option<String>) + Send + 'static,
    {
        if !is_playing {
            return;
        }
        let Some(delta) = self
            .active_listen_session
            .as_mut()
            .and_then(|sess| sess.advance(play_seq))
        else {
            return;
        };

        if let Some(tracker) = self.scrobble_tracker.as_mut() {
            if let Some((strack, started_at)) = tracker.advance(delta) {
                spawn_scrobble_submit(
                    scrobble_client.clone(),
                    scrobble_config.clone(),
                    strack.clone(),
                    started_at,
                    self.client_name,
                    on_scrobble_error,
                );
            }
        }
    }

    /// Finalizes the active listen once past threshold, syncing remote history (when eligible)
    /// and recording local SQLite stats off-thread. Returns `true` if a listen was finalized.
    pub fn finalize<F>(
        &mut self,
        personal_only_mode: bool,
        catalog: &CatalogSession,
        stats_db: Option<StatsDb>,
        refresh_window: Option<StatsWindow>,
        on_summary: F,
    ) -> bool
    where
        F: FnOnce(StatsWindow, StatsSummary) + Send + 'static,
    {
        let Some(finalized) = self
            .active_listen_session
            .as_mut()
            .and_then(ActiveListenSession::finalize_if_eligible)
        else {
            return false;
        };
        // Enforce personal/local/self-hosted privacy: personal track IDs must never be attributed
        // to remote watchtime or playback history even if personal_only_mode is off.
        let suppress_remote = personal_only_mode || is_personal_track_id(&finalized.track.id);
        spawn_record_finalized_listen_for_catalog(
            finalized,
            suppress_remote,
            catalog,
            stats_db,
            refresh_window,
            self.client_name,
            on_summary,
        );
        true
    }

    /// Reports playback start to the active catalog provider when permitted by privacy policy.
    ///
    /// Local, personal, self-hosted, JioSaavn, and extension tracks are never reported remotely.
    pub fn report_playback_start(
        &self,
        track: &Track,
        personal_only_mode: bool,
        catalog: &Arc<CatalogSession>,
    ) {
        if !Self::is_remote_telemetry_eligible(track, personal_only_mode) {
            return;
        }
        let catalog = Arc::clone(catalog);
        let tid = track.id.clone();
        let duration = track.duration_secs;
        let client_name = self.client_name;
        tokio::spawn(async move {
            if let Err(err) = catalog.report_playback(&tid, None, duration).await {
                tracing::debug!(
                    client = client_name,
                    track_id = %tid,
                    error = %err,
                    "remote playback reporting failed"
                );
            }
        });
    }

    /// Returns whether `track` may emit remote playback/watchtime telemetry under `personal_only_mode`.
    pub fn is_remote_telemetry_eligible(track: &Track, personal_only_mode: bool) -> bool {
        !personal_only_mode
            && !track.id.is_empty()
            && !is_personal_track_id(&track.id)
            && !track.is_local()
            && !track.is_self_hosted()
            && !track.is_jiosaavn()
            && !track.is_extension()
    }

    /// Builds a [`DiscordConfig`] from [`AppConfig`], preserving the immutable official Sonata App ID.
    pub fn discord_config_from(config: &AppConfig) -> DiscordConfig {
        DiscordConfig {
            enabled: config.discord_rpc_enabled,
            language: config.language,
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
        if is_personal_track_id(&track.id) || track.is_local() || track.is_self_hosted() {
            info.listen_url = None;
            info.buttons.clear();
            if track.thumbnail_url.is_none() || track.is_local() || track.is_self_hosted() {
                info.artwork_url = None;
            }
        }
        info
    }

    /// Updates Discord Rich Presence with sanitized track metadata, or clears/disables as needed.
    #[allow(clippy::too_many_arguments)]
    pub fn sync_discord_rpc(
        &self,
        discord_rpc: &DiscordRpcHandle,
        config: &AppConfig,
        track: Option<&Track>,
        paused: bool,
        loading_track: bool,
        position_secs: f64,
        duration_secs: Option<f64>,
        playback_speed: f64,
    ) {
        let cfg = Self::discord_config_from(config);
        if !cfg.enabled {
            discord_rpc.try_update_config(cfg);
            return;
        }
        let Some(track) = track else {
            discord_rpc.try_clear_activity();
            return;
        };
        let dur = duration_secs
            .filter(|d| *d > 0.0)
            .or_else(|| Some(track.duration_secs.unwrap_or(0) as f64));
        let info = Self::discord_track_info(track, dur);
        let state = if paused || loading_track {
            DiscordPlaybackState::paused(Some(info), position_secs, playback_speed)
        } else {
            DiscordPlaybackState::playing(info, position_secs, playback_speed)
        };
        discord_rpc.try_update_playback(state);
    }

    /// Builds and deduplicates `now_playing.json` and `lyrics.json` payloads without performing I/O.
    pub fn prepare_now_playing_exports(
        &mut self,
        req: NowPlayingExportRequest<'_>,
    ) -> (
        Option<NowPlayingExport>,
        Option<LyricsExport>,
        ExportNowPlayingOutcome,
    ) {
        let status = match req.track {
            None => "Stopped",
            Some(_) if req.loading_track => "Loading",
            Some(_) if req.paused => "Paused",
            Some(_) => "Playing",
        };
        let track_id = req.track.map(|t| t.id.as_str()).unwrap_or("");
        let cur_pos = req.position_secs.max(0.0);
        let dur_secs_f = req.duration_secs.max(0.0);
        let pos_secs = cur_pos.floor() as u64;
        let dur_secs = dur_secs_f.floor() as u64;

        let art_path_str = req
            .art_path
            .map(|p| p.to_string_lossy().into_owned())
            .or_else(|| {
                if track_id.is_empty() {
                    return None;
                }
                self.last_exported_state.as_ref().and_then(|prev| {
                    if prev.track_id == track_id {
                        prev.art_path.clone()
                    } else {
                        None
                    }
                })
            });
        let art_url = req.track.and_then(sanitize_external_art_fallback);
        let motion_art_path_str = req
            .motion_cover_path
            .map(|p| p.to_string_lossy().into_owned());
        let motion_art_url = req.motion_cover_path.and_then(media::path_to_file_url);

        let export = NowPlayingExport::build(NowPlayingInput {
            client: self.client_name,
            status,
            track: req.track,
            quality: req.quality,
            position_secs: cur_pos,
            duration_secs: dur_secs_f,
            lyrics: req.lyrics,
            lyric_position_secs: req.lyric_position_secs,
            translated_lyrics: req.translated_lyrics,
            romanized_lyrics: req.romanized_lyrics,
            art_path: art_path_str.as_deref(),
            art_url: art_url.as_deref(),
            motion_art_path: motion_art_path_str.as_deref(),
            motion_art_url: motion_art_url.as_deref(),
            ambient_rgb: req.ambient_rgb,
        })
        .with_audio(req.audio_telemetry.clone());

        let lyrics_key = build_lyrics_export_key(
            track_id,
            &export,
            req.translated_lyrics.is_some(),
            req.romanized_lyrics.is_some(),
            i64::from(req.lyrics_offset_ms),
        );
        let should_write_lyrics = self.last_lyrics_export_key.as_ref() != Some(&lyrics_key);
        let lyrics_payload = should_write_lyrics.then(|| {
            LyricsExport::build(
                self.client_name,
                req.track,
                req.lyrics,
                req.lyric_position_secs,
                req.translated_lyrics,
                req.romanized_lyrics,
            )
        });
        if should_write_lyrics {
            self.last_lyrics_export_key = Some(lyrics_key);
        }

        let fingerprint = ExportFingerprint::from_export(
            track_id.to_string(),
            status,
            &export,
            req.translated_lyrics.is_some(),
            req.romanized_lyrics.is_some(),
            i64::from(req.lyrics_offset_ms),
            art_path_str,
            motion_art_path_str,
            pos_secs,
            dur_secs,
            req.audio_telemetry,
        );
        let should_write_now_playing = self.last_exported_state.as_ref() != Some(&fingerprint);
        let now_playing_payload = if should_write_now_playing {
            self.last_exported_state = Some(fingerprint);
            Some(export)
        } else {
            None
        };

        (
            now_playing_payload,
            lyrics_payload,
            ExportNowPlayingOutcome {
                now_playing_written: should_write_now_playing,
                lyrics_written: should_write_lyrics,
            },
        )
    }

    /// Writes deduplicated `$XDG_RUNTIME_DIR/sonata/{now_playing,lyrics}.json` updates off-thread.
    pub fn export_now_playing(
        &mut self,
        req: NowPlayingExportRequest<'_>,
    ) -> ExportNowPlayingOutcome {
        let (now_playing_payload, lyrics_payload, outcome) = self.prepare_now_playing_exports(req);
        if let Some(full_lyrics) = lyrics_payload {
            write_lyrics_export_bg(full_lyrics);
        }
        if let Some(export) = now_playing_payload {
            write_now_playing_bg(export);
        }
        outcome
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::downloads::test_support::TempTestDir;
    use sonata_core::lyrics::{LyricLine, LyricVoice};
    use sonata_core::paths::CorePaths;
    use sonata_core::providers::ytmusic::YtMusicClient;
    use sonata_core::providers::ProviderSource;

    fn sample_track(id: &str, source: ProviderSource) -> Track {
        Track {
            id: id.to_string(),
            title: "Signal Path".to_string(),
            artist: "Sonata Artist".to_string(),
            album: "Reference Album".to_string(),
            album_id: None,
            duration_secs: Some(200),
            thumbnail_url: Some("https://example.com/art.jpg".to_string()),
            source,
            liked: false,
            is_explicit: false,
            set_video_id: None,
            audio_badge: Some("FLAC".to_string()),
        }
    }

    #[tokio::test]
    async fn listen_lifecycle_advances_finalizes_once_and_records_local_stats() {
        let dir = TempTestDir::new("listen_telemetry_lifecycle");
        let paths = CorePaths::for_app_roots(dir.path(), dir.path());
        let stats_db = StatsDb::open_with_paths(&paths).expect("open stats db");
        let http = sonata_core::providers::build_http_client();
        let ytm = YtMusicClient::new(http.clone(), Default::default());
        let catalog = CatalogSession::new(
            http,
            paths,
            ytm,
            None,
            "en",
            sonata_core::providers::StreamQualityTier::Lossless,
        );

        let mut ctrl = ListenTelemetryController::new("test-client");
        assert_eq!(ctrl.client_name(), "test-client");

        let local_track = sample_track("local:/music/track.flac", ProviderSource::YouTubeMusic);
        let scrobble_client = ScrobbleClient::new();
        let scrobble_cfg = ScrobbleConfig::default();

        ctrl.start(3, &local_track, &scrobble_client, &scrobble_cfg, |_| {});
        assert_eq!(ctrl.active_session().map(|s| s.play_seq), Some(3));

        // Paused / non-playing advances are ignored.
        ctrl.pause();
        ctrl.advance(3, false, &scrobble_client, &scrobble_cfg, |_| {});
        ctrl.resume();
        ctrl.advance(99, true, &scrobble_client, &scrobble_cfg, |_| {});
        ctrl.advance(3, true, &scrobble_client, &scrobble_cfg, |_| {});

        // Below threshold -> not finalized yet.
        assert!(!ctrl.finalize(false, &catalog, Some(stats_db.clone()), None, |_, _| {}));

        // Past threshold -> finalizes exactly once and persists local stats.
        ctrl.active_session_mut().expect("active").accumulated_secs = 120.0;
        let (tx, rx) = tokio::sync::oneshot::channel();
        assert!(ctrl.finalize(
            false,
            &catalog,
            Some(stats_db.clone()),
            Some(StatsWindow::AllTime),
            move |win, summary| {
                let _ = tx.send((win, summary));
            },
        ));
        assert!(!ctrl.finalize(false, &catalog, Some(stats_db.clone()), None, |_, _| {}));

        let (win, summary) = rx.await.expect("stats summary callback");
        assert_eq!(win, StatsWindow::AllTime);
        assert_eq!(summary.total_plays, 1);

        ctrl.clear();
        assert!(ctrl.active_session().is_none());
    }

    #[test]
    fn remote_telemetry_eligibility_respects_privacy_boundaries() {
        let ytm = sample_track("dQw4w9WgXcQ", ProviderSource::YouTubeMusic);
        let local = sample_track("local:/a.flac", ProviderSource::YouTubeMusic);
        let personal = sample_track("smb:nas:a.flac", ProviderSource::YouTubeMusic);
        let jellyfin = sample_track("jellyfin:s1:1", ProviderSource::YouTubeMusic);
        let jiosaavn = sample_track("jiosaavn:123", ProviderSource::YouTubeMusic);
        let empty = sample_track("", ProviderSource::YouTubeMusic);

        assert!(ListenTelemetryController::is_remote_telemetry_eligible(
            &ytm, false
        ));
        assert!(!ListenTelemetryController::is_remote_telemetry_eligible(
            &ytm, true
        ));
        assert!(!ListenTelemetryController::is_remote_telemetry_eligible(
            &local, false
        ));
        assert!(!ListenTelemetryController::is_remote_telemetry_eligible(
            &personal, false
        ));
        assert!(!ListenTelemetryController::is_remote_telemetry_eligible(
            &jellyfin, false
        ));
        assert!(!ListenTelemetryController::is_remote_telemetry_eligible(
            &jiosaavn, false
        ));
        assert!(!ListenTelemetryController::is_remote_telemetry_eligible(
            &empty, false
        ));
    }

    #[test]
    fn export_fingerprint_and_lyrics_key_deduplicate_and_invalidate() {
        let mut ctrl = ListenTelemetryController::new("desktop");
        let track = sample_track("dQw4w9WgXcQ", ProviderSource::YouTubeMusic);
        let lyrics = LyricsState::Synced(vec![
            LyricLine {
                time_secs: 1.0,
                text: "Line 1".to_string(),
                voice: LyricVoice::Lead,
                words: Vec::new(),
            },
            LyricLine {
                time_secs: 5.0,
                text: "Line 2".to_string(),
                voice: LyricVoice::Lead,
                words: Vec::new(),
            },
        ]);

        let (np1, lyr1, out1) = ctrl.prepare_now_playing_exports(NowPlayingExportRequest {
            track: Some(&track),
            loading_track: false,
            paused: false,
            quality: "FLAC",
            position_secs: 2.1,
            duration_secs: 200.0,
            lyrics: &lyrics,
            lyric_position_secs: 2.1,
            translated_lyrics: None,
            romanized_lyrics: None,
            lyrics_offset_ms: 0,
            art_path: None,
            motion_cover_path: None,
            ambient_rgb: Some((10, 20, 30)),
            audio_telemetry: None,
        });
        assert!(np1.is_some());
        assert!(lyr1.is_some());
        assert_eq!(
            out1,
            ExportNowPlayingOutcome {
                now_playing_written: true,
                lyrics_written: true,
            }
        );

        // Same integer second & lyric line -> complete no-op.
        let (np2, lyr2, out2) = ctrl.prepare_now_playing_exports(NowPlayingExportRequest {
            track: Some(&track),
            loading_track: false,
            paused: false,
            quality: "FLAC",
            position_secs: 2.4,
            duration_secs: 200.0,
            lyrics: &lyrics,
            lyric_position_secs: 2.4,
            translated_lyrics: None,
            romanized_lyrics: None,
            lyrics_offset_ms: 0,
            art_path: None,
            motion_cover_path: None,
            ambient_rgb: Some((10, 20, 30)),
            audio_telemetry: None,
        });
        assert!(np2.is_none());
        assert!(lyr2.is_none());
        assert_eq!(out2, ExportNowPlayingOutcome::default());

        // Same fingerprint except forced lyrics invalidation -> rewrites lyrics.json only.
        ctrl.invalidate_lyrics_export();
        let (np3, lyr3, out3) = ctrl.prepare_now_playing_exports(NowPlayingExportRequest {
            track: Some(&track),
            loading_track: false,
            paused: false,
            quality: "FLAC",
            position_secs: 2.4,
            duration_secs: 200.0,
            lyrics: &lyrics,
            lyric_position_secs: 2.4,
            translated_lyrics: None,
            romanized_lyrics: None,
            lyrics_offset_ms: 0,
            art_path: None,
            motion_cover_path: None,
            ambient_rgb: Some((10, 20, 30)),
            audio_telemetry: None,
        });
        assert!(np3.is_none());
        assert!(lyr3.is_some());
        assert_eq!(
            out3,
            ExportNowPlayingOutcome {
                now_playing_written: false,
                lyrics_written: true,
            }
        );

        // Changing lyrics offset updates both now_playing.json and lyrics.json.
        let (np4, lyr4, out4) = ctrl.prepare_now_playing_exports(NowPlayingExportRequest {
            track: Some(&track),
            loading_track: false,
            paused: false,
            quality: "FLAC",
            position_secs: 2.4,
            duration_secs: 200.0,
            lyrics: &lyrics,
            lyric_position_secs: 2.0,
            translated_lyrics: None,
            romanized_lyrics: None,
            lyrics_offset_ms: 400,
            art_path: None,
            motion_cover_path: None,
            ambient_rgb: Some((10, 20, 30)),
            audio_telemetry: None,
        });
        assert!(np4.is_some());
        assert!(lyr4.is_some());
        assert!(out4.now_playing_written && out4.lyrics_written);
    }

    #[test]
    fn discord_helpers_sanitize_self_hosted_and_lock_app_id() {
        let track = sample_track("jellyfin:srv1:item42", ProviderSource::YouTubeMusic);
        let info = ListenTelemetryController::discord_track_info(&track, Some(215.0));
        assert!(info.listen_url.is_none());
        assert!(info.buttons.is_empty());
        assert!(info.artwork_url.is_none());

        let cfg = AppConfig {
            discord_rpc_enabled: false,
            discord_app_id: Some("999999999999999999".to_string()),
            ..Default::default()
        };
        let dc = ListenTelemetryController::discord_config_from(&cfg);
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
