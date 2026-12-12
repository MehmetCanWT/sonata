//! Desktop playback session adapter, client-local lyrics/artwork/motion loading, and status export.
//!
//! 1. **Session Bridge**: maps `SessionEvent`s and coalesced `PlaybackProgress` into desktop view state
//!    and forwards seek updates to MPRIS2.
//! 2. **Client Media Tasks**: owns desktop-local lyrics, artwork, cover enrichment, and desktop motion
//!    covers under a per-generation `PlaybackTaskSet`.
//! 3. **Now Playing Export**: writes deduplicated `$XDG_RUNTIME_DIR/sonata/now_playing.json` state.

use super::types::{track_source_tag, ExportFingerprint, InternalEvent, UiWindowCmd};
use super::BackendEngine;
use crate::integrations::mpris::MprisUpdate;
use sonata_core::cache::{apply_lyric_offset_secs, lyric_offset_storage_key};
use sonata_core::lyrics::{lrclib, romanize_lyrics_state, translate_lyrics_state, LyricsState};
use sonata_core::player::RepeatMode;
use sonata_core::providers::hifi::{ResolvedMusicVideo, VideoQualityStream};
use sonata_core::providers::ytmusic::MusicVideoSyncSegment;
use sonata_core::providers::Track;
use sonata_core::redaction::sensitive_text;
use sonata_core::scrobble::{should_scrobble, ScrobbleTrack, ScrobbleTracker};
use sonata_runtime::config::AppConfig;
use sonata_runtime::discord::{DiscordConfig, DiscordPlaybackState, DiscordTrackInfo};
use sonata_runtime::media;
use sonata_runtime::motion;
use sonata_runtime::player::{SessionCommand, SessionEvent};
use std::path::PathBuf;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

pub const VIDEO_QUALITY_OPTIONS: &[&str] = &["Auto", "1080p", "720p", "480p", "360p"];

/// Preserves source context tags (e.g., `Cached`, `Offline`, `JioSaavn`, `Jellyfin`) when
/// replacing an initial stream badge with live measured `mpv` codec/bitrate/bit-depth telemetry.
pub fn merge_measured_audio_badge(existing_badge: &str, measured_badge: &str) -> String {
    const SOURCE_TAGS: &[&str] = &[
        "Cached", "Offline", "JioSaavn", "Jellyfin", "Subsonic", "WebDAV", "Video",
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

/// Parses a video quality preference (`"Auto"`, `"1080p"`, `"720p"`, `"480p"`, `"360p"`) into a height cap.
pub fn video_quality_max_height(preference: &str) -> Option<u32> {
    let trimmed = preference.trim().to_ascii_lowercase();
    if trimmed.is_empty() || trimmed == "auto" {
        return None;
    }
    trimmed
        .trim_end_matches('p')
        .parse::<u32>()
        .ok()
        .filter(|&h| h > 0)
}

/// Selects the best matching [`VideoQualityStream`] for `preference`, honoring height cap with
/// fps and bitrate tie-breakers and falling back to the lowest available stream if all exceed the cap.
pub fn select_video_quality_stream<'a>(
    qualities: &'a [VideoQualityStream],
    preference: &str,
) -> Option<&'a VideoQualityStream> {
    if qualities.is_empty() {
        return None;
    }
    let mut sorted: Vec<&VideoQualityStream> = qualities.iter().collect();
    sorted.sort_by(|a, b| {
        b.height
            .cmp(&a.height)
            .then_with(|| b.fps.cmp(&a.fps))
            .then_with(|| b.bitrate_bps.cmp(&a.bitrate_bps))
    });
    let Some(cap) = video_quality_max_height(preference) else {
        return sorted.into_iter().next();
    };
    sorted
        .iter()
        .copied()
        .find(|q| q.height == cap)
        .or_else(|| sorted.iter().copied().find(|q| q.height <= cap))
        .or_else(|| sorted.last().copied())
}

/// Maps an album-audio playback position (seconds) onto the companion Music Video timeline.
pub fn map_music_to_video_secs(music_secs: f64, segments: &[MusicVideoSyncSegment]) -> f64 {
    let clamped_secs = if music_secs.is_finite() {
        music_secs.max(0.0)
    } else {
        0.0
    };
    let music_ms = (clamped_secs * 1000.0).round() as u64;
    if segments.is_empty() {
        return clamped_secs;
    }
    let mut ordered: Vec<&MusicVideoSyncSegment> =
        segments.iter().filter(|s| s.duration_ms > 0).collect();
    if ordered.is_empty() {
        return clamped_secs;
    }
    ordered.sort_by_key(|s| s.music_start_ms);

    let first = ordered[0];
    if music_ms < first.music_start_ms {
        return first.video_start_ms as f64 / 1000.0;
    }
    for seg in &ordered {
        let m_end = seg.music_start_ms.saturating_add(seg.duration_ms);
        if music_ms < seg.music_start_ms {
            return seg.video_start_ms as f64 / 1000.0;
        }
        if music_ms <= m_end {
            let mapped_ms = seg
                .video_start_ms
                .saturating_add(music_ms - seg.music_start_ms);
            return mapped_ms as f64 / 1000.0;
        }
    }
    let last = ordered[ordered.len() - 1];
    let last_m_end = last.music_start_ms.saturating_add(last.duration_ms);
    let last_v_end = last.video_start_ms.saturating_add(last.duration_ms);
    last_v_end.saturating_add(music_ms.saturating_sub(last_m_end)) as f64 / 1000.0
}

/// Maps a Music Video playback position (seconds) onto the canonical album-audio timeline
/// used by synced lyrics and Music mode resume.
pub fn map_video_to_music_secs(video_secs: f64, segments: &[MusicVideoSyncSegment]) -> f64 {
    if !video_secs.is_finite() || video_secs <= 0.0 {
        return 0.0;
    }
    let video_ms = (video_secs * 1000.0).round() as u64;
    if segments.is_empty() {
        return video_secs;
    }
    let mut ordered: Vec<&MusicVideoSyncSegment> =
        segments.iter().filter(|s| s.duration_ms > 0).collect();
    if ordered.is_empty() {
        return video_secs;
    }
    ordered.sort_by_key(|s| s.video_start_ms);

    let first = ordered[0];
    if video_ms < first.video_start_ms {
        return first.music_start_ms as f64 / 1000.0;
    }
    for seg in &ordered {
        let v_end = seg.video_start_ms.saturating_add(seg.duration_ms);
        if video_ms < seg.video_start_ms {
            return seg.music_start_ms as f64 / 1000.0;
        }
        if video_ms <= v_end {
            let mapped_ms = seg
                .music_start_ms
                .saturating_add(video_ms - seg.video_start_ms);
            return mapped_ms as f64 / 1000.0;
        }
    }
    let last = ordered[ordered.len() - 1];
    last.music_start_ms.saturating_add(last.duration_ms) as f64 / 1000.0
}

pub(super) fn discord_config_from(config: &AppConfig) -> DiscordConfig {
    DiscordConfig {
        enabled: config.discord_rpc_enabled,
        ..DiscordConfig::default()
    }
}

fn discord_track_info(track: &Track, duration_secs: f64) -> DiscordTrackInfo {
    let mut info = DiscordTrackInfo::from_track(track);
    if duration_secs > 0.0 {
        info.duration_secs = Some(duration_secs);
    }
    if sonata_core::playlists::is_personal_track_id(&track.id) {
        info.listen_url = None;
        info.buttons.clear();
        if track.thumbnail_url.is_none() {
            info.artwork_url = None;
        }
    }
    info
}

impl BackendEngine {
    pub(super) fn remaining_sleep_secs(&self) -> Option<u64> {
        let deadline = self.sleep_timer_deadline?;
        let rem = deadline.saturating_duration_since(Instant::now());
        let secs = rem.as_secs() + u64::from(rem.subsec_nanos() > 0);
        (secs > 0).then_some(secs)
    }

    pub(super) fn now_unix_secs() -> u64 {
        SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_secs())
            .unwrap_or(0)
    }

    pub(super) fn start_listen_tracking(&mut self, play_seq: u64, track: &Track) {
        let now_unix = Self::now_unix_secs();
        let scrobble_track = ScrobbleTrack::from_track(track);
        self.scrobble_tracker = Some(ScrobbleTracker::start(
            track.id.clone(),
            scrobble_track.clone(),
            now_unix,
        ));
        self.active_listen_session = Some(super::state::ActiveListenSession {
            play_seq,
            track: track.clone(),
            started_at_unix: now_unix,
            accumulated_secs: 0.0,
            last_tick: Some(Instant::now()),
            stats_recorded: false,
        });
        if self.scrobble_config.any_configured()
            && !scrobble_track.title.trim().is_empty()
            && !scrobble_track.artist.trim().is_empty()
        {
            let client = self.scrobble_client.clone();
            let cfg = self.scrobble_config.clone();
            let int_tx = self.int_tx.clone();
            tokio::spawn(async move {
                match client.update_now_playing(&cfg, &scrobble_track).await {
                    Ok(()) => {
                        let _ = int_tx.send(InternalEvent::ScrobbleError(None));
                    }
                    Err(err) => {
                        let safe = sensitive_text(&err.to_string());
                        tracing::debug!(client = "desktop", error = %safe, "scrobble now-playing failed");
                        let _ = int_tx.send(InternalEvent::ScrobbleError(Some(safe)));
                    }
                }
            });
        }
    }

    pub(super) fn pause_listen_tracking(&mut self) {
        if let Some(ref mut sess) = self.active_listen_session {
            if let Some(prev) = sess.last_tick.take() {
                let delta = prev.elapsed().as_secs_f64().clamp(0.0, 2.0);
                sess.accumulated_secs += delta;
            }
        }
    }

    pub(super) fn resume_listen_tracking(&mut self) {
        if let Some(ref mut sess) = self.active_listen_session {
            if sess.last_tick.is_none() {
                sess.last_tick = Some(Instant::now());
            }
        }
    }

    pub(super) fn advance_listen_tracking(&mut self) {
        if self.playback.paused || self.playback.loading_track {
            return;
        }
        let delta = match self.active_listen_session.as_mut() {
            Some(sess) if sess.play_seq == self.play_seq => {
                let now = Instant::now();
                let delta = sess
                    .last_tick
                    .map(|prev| {
                        now.saturating_duration_since(prev)
                            .as_secs_f64()
                            .clamp(0.0, 2.0)
                    })
                    .unwrap_or(0.0);
                sess.last_tick = Some(now);
                sess.accumulated_secs += delta;
                delta
            }
            _ => return,
        };

        if let Some(tracker) = self.scrobble_tracker.as_mut() {
            if let Some((strack, started_at)) = tracker.advance(delta) {
                if self.scrobble_config.any_configured() {
                    let client = self.scrobble_client.clone();
                    let cfg = self.scrobble_config.clone();
                    let track_owned = strack.clone();
                    let int_tx = self.int_tx.clone();
                    tokio::spawn(async move {
                        match client.scrobble(&cfg, &track_owned, Some(started_at)).await {
                            Ok(()) => {
                                let _ = int_tx.send(InternalEvent::ScrobbleError(None));
                            }
                            Err(err) => {
                                let safe = sensitive_text(&err.to_string());
                                tracing::debug!(client = "desktop", error = %safe, "scrobble submit failed");
                                let _ = int_tx.send(InternalEvent::ScrobbleError(Some(safe)));
                            }
                        }
                    });
                }
            }
        }
    }

    pub(super) fn finalize_listen_stats(&mut self) {
        self.pause_listen_tracking();
        let Some(ref mut sess) = self.active_listen_session else {
            return;
        };
        if sess.stats_recorded {
            return;
        }
        let played_secs = sess.accumulated_secs.round() as u64;
        let duration_secs = sess.track.duration_secs.unwrap_or(0);
        if !should_scrobble(sess.track.duration_secs, played_secs) {
            return;
        }
        sess.stats_recorded = true;
        let ytm_watchtime_track = (!self.config.personal_only_mode
            && self.ytm.is_authenticated()
            && !sess.track.id.is_empty()
            && !sess.track.id.starts_with("local:")
            && !sess.track.is_jiosaavn()
            && !sess.track.is_self_hosted())
        .then(|| {
            (
                self.ytm.clone(),
                sess.track.id.clone(),
                sess.track.duration_secs,
            )
        });
        if let Some((ytm, vid, dur)) = ytm_watchtime_track {
            tokio::spawn(async move {
                let _ = ytm.report_watchtime(&vid, played_secs, dur).await;
            });
        }
        let Some(db) = self.stats_db.clone() else {
            return;
        };
        let track = sess.track.clone();
        let started_at = sess.started_at_unix;
        let source_tag = track_source_tag(&track).to_string();
        let refresh_window =
            (self.active_nav == super::types::NavTarget::Stats).then_some(self.stats_window);
        let int_tx = self.int_tx.clone();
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
                tracing::debug!(client = "desktop", error = %err, "failed to record listening stat");
                return;
            }
            if let Some(window) = refresh_window {
                if let Ok(summary) = db.query_summary(window) {
                    let _ = int_tx.send(InternalEvent::StatsLoaded { window, summary });
                }
            }
        });
    }

    pub(super) async fn handle_session_event(&mut self, event: SessionEvent) {
        match event {
            SessionEvent::SessionRestored {
                mut queue,
                current_index,
                history,
                position_secs,
                stream_badge,
            } => {
                for track in &mut queue {
                    track.liked = self.liked_track_ids.contains(&track.id);
                }
                let duration_secs = current_index
                    .and_then(|idx| queue.get(idx))
                    .and_then(|track| track.duration_secs)
                    .unwrap_or(0) as f64;
                self.playback.queue = queue;
                self.playback.current_index = current_index;
                self.playback.history = history;
                self.playback.clear_upcoming();
                self.playback.active_stream = None;
                self.playback.base_stream = None;
                self.playback.paused = true;
                self.playback.loading_track = false;
                self.playback.position_secs = position_secs;
                self.playback.duration_secs = duration_secs;
                self.playback.stream_badge = stream_badge;
                self.revisions.queue = self.revisions.queue.wrapping_add(1);
                self.last_session_persist_at = Some(Instant::now());
                self.sync_lyrics_offset_for_active_track().await;
                if let Some(track) = self.playback.current_track().cloned() {
                    self.start_client_media_for_track(self.play_seq, track)
                        .await;
                }
                self.maybe_prefetch_endless_autoplay();
            }
            SessionEvent::QueueChanged {
                mut queue,
                current_index,
                status,
            } => {
                let prev_track_id = self.playback.current_track().map(|t| t.id.clone());
                for track in &mut queue {
                    track.liked = self.liked_track_ids.contains(&track.id);
                }
                self.playback.queue = queue;
                self.playback.current_index = current_index;
                self.playback
                    .history
                    .retain(|&idx| idx < self.playback.queue.len());
                self.revisions.queue = self.revisions.queue.wrapping_add(1);
                let next_track_id = self.playback.current_track().map(|t| t.id.clone());
                if next_track_id != prev_track_id {
                    self.sync_lyrics_offset_for_active_track().await;
                }
                if let Some(notice) = status {
                    self.status_line =
                        sonata_runtime::i18n::format_queue_status(self.config.language, &notice);
                }
                self.maybe_prefetch_endless_autoplay();
                self.persist_playback_session_async();
            }
            SessionEvent::TrackTransition {
                generation,
                index,
                track,
                ..
            } => {
                self.finalize_listen_stats();
                self.scrobble_tracker = None;
                self.active_listen_session = None;
                self.play_seq = generation.value();
                if let Some(prev) = self.playback.current_index {
                    if prev != index && prev < self.playback.queue.len() {
                        self.playback.history.push(prev);
                        if self.playback.history.len() > 100 {
                            let excess = self.playback.history.len() - 100;
                            self.playback.history.drain(..excess);
                        }
                    }
                }
                self.playback.current_index = Some(index);
                self.playback.position_secs = 0.0;
                self.playback.duration_secs = track.duration_secs.unwrap_or(0) as f64;
                let s = sonata_runtime::i18n::strings(self.config.language);
                self.playback.loading_track = true;
                self.playback.paused = true;
                self.playback.stream_badge = s.badge_resolving.to_string();
                self.upgrading_quality = false;
                self.music_video_candidate = None;
                self.resolved_music_video = None;
                self.video_loading = false;
                self.audio_stream_badge_backup = None;
                self.translated_lyrics = None;
                self.romanized_lyrics = None;
                self.revisions.lyrics = self.revisions.lyrics.wrapping_add(1);
                if self.video_mode {
                    self.video_mode = false;
                    self.skip_silence = self.config.skip_silence;
                    self.refresh_bit_transparent_dsp();
                    let _ = self
                        .session
                        .send(SessionCommand::SetVideoMode {
                            enabled: false,
                            url: None,
                            headers: Vec::new(),
                            seek_secs: None,
                        })
                        .await;
                }
                self.sync_lyrics_offset_for_active_track().await;
                self.status_line =
                    format!("{}: {} — {}", s.loading_prefix, track.title, track.artist);
                self.record_played_track(track.clone());
                self.start_client_media_for_track(generation.value(), track)
                    .await;
                self.maybe_prefetch_endless_autoplay();
                self.sync_discord_rpc();
                self.persist_playback_session_async();
            }
            SessionEvent::PreparingNextTrack { track, .. } => {
                let s = sonata_runtime::i18n::strings(self.config.language);
                self.playback.loading_track = true;
                self.playback.paused = true;
                self.playback.stream_badge = s.badge_preparing_next.to_string();
                self.status_line = format!("{}: {}", s.caching_next_track, track.title);
            }
            SessionEvent::StreamLoaded {
                generation,
                track_id,
                stream,
                resume_at,
                ..
            } => {
                if generation.value() != self.play_seq {
                    return;
                }
                self.playback.set_active_stream(stream.clone());
                self.playback.loading_track = false;
                self.upgrading_quality = false;
                self.playback.paused = true;
                self.playback.position_secs = resume_at;
                if !self.video_mode {
                    self.audio_stream_badge_backup = Some(stream.badge.clone());
                    self.playback.stream_badge = stream.badge;
                }
                if let Some(track) = self.playback.current_track().filter(|t| t.id == track_id) {
                    let s = sonata_runtime::i18n::strings(self.config.language);
                    self.status_line =
                        format!("{}: {} — {}", s.starting_prefix, track.title, track.artist);
                }
                self.sync_discord_rpc();
                self.persist_playback_session_async();
            }
            SessionEvent::PlaybackStarted {
                generation,
                track,
                badge,
                was_initial_start,
                ..
            } => {
                if generation.value() != self.play_seq {
                    return;
                }
                self.playback.loading_track = false;
                self.playback.paused = false;
                if !self.video_mode {
                    self.audio_stream_badge_backup = Some(badge.clone());
                    self.playback.stream_badge = badge;
                }
                if was_initial_start {
                    self.start_listen_tracking(generation.value(), &track);
                    if let Some((seek_id, seek_secs)) = self.pending_connect_seek.take() {
                        if seek_id == track.id && seek_secs.is_finite() && seek_secs > 0.5 {
                            let _ = self
                                .session
                                .send(SessionCommand::SeekAbsolute(seek_secs))
                                .await;
                        }
                    }
                    let s = sonata_runtime::i18n::strings(self.config.language);
                    self.status_line =
                        format!("{}: {} — {}", s.playing_prefix, track.title, track.artist);
                    if sonata_core::playlists::is_personal_track_id(&track.id) {
                        if self.config.effective_attribute_personal_to_ytm()
                            && !self.config.personal_only_mode
                            && self.ytm.is_authenticated()
                        {
                            let ytm = self.ytm.clone();
                            let attr_track = track.clone();
                            tokio::spawn(async move {
                                match ytm.attribute_personal_track_to_ytm(&attr_track).await {
                                    Ok(Some(matched_id)) => {
                                        tracing::debug!(
                                            client = "desktop",
                                            track_id = %attr_track.id,
                                            matched_id = %matched_id,
                                            "attributed personal track play to ytm"
                                        );
                                    }
                                    Ok(None) => {}
                                    Err(err) => {
                                        tracing::debug!(
                                            client = "desktop",
                                            track_id = %attr_track.id,
                                            error = %err,
                                            "personal track ytm attribution failed"
                                        );
                                    }
                                }
                            });
                        }
                    } else if !track.is_jiosaavn()
                        && !self.config.personal_only_mode
                        && self.ytm.is_authenticated()
                    {
                        let ytm = self.ytm.clone();
                        let vid = track.id.clone();
                        let duration = track.duration_secs;
                        tokio::spawn(async move {
                            if let Err(err) = ytm.report_playback(&vid, None, duration).await {
                                tracing::debug!(
                                    client = "desktop",
                                    track_id = %vid,
                                    error = %err,
                                    "ytm playback reporting failed"
                                );
                            }
                        });
                    }
                } else {
                    self.resume_listen_tracking();
                }
                self.start_cover_enrichment();
                self.sync_discord_rpc();
            }
            SessionEvent::AudioQualityUpdated {
                generation,
                track_id,
                badge,
                ..
            } => {
                if generation.value() != self.play_seq {
                    return;
                }
                if self
                    .playback
                    .current_track()
                    .is_some_and(|t| t.id != track_id)
                {
                    return;
                }
                let merged = merge_measured_audio_badge(&self.playback.stream_badge, &badge);
                if !self.video_mode {
                    self.audio_stream_badge_backup = Some(merged.clone());
                }
                self.playback.stream_badge = merged;
            }
            SessionEvent::PausedChanged {
                paused,
                position_secs,
                ..
            } => {
                self.playback.paused = paused;
                self.playback.position_secs = position_secs;
                if paused {
                    self.pause_listen_tracking();
                    self.persist_playback_session_async();
                } else {
                    self.resume_listen_tracking();
                }
                self.sync_discord_rpc();
            }
            SessionEvent::Seeked { position_secs, .. } => {
                self.playback.position_secs = position_secs;
                let _ = self.mpris_tx.send(MprisUpdate::Seeked(position_secs));
                self.sync_discord_rpc();
                self.persist_playback_session_async();
            }
            SessionEvent::DurationChanged {
                generation,
                duration_secs,
                updated_track,
                ..
            } => {
                if generation.value() != self.play_seq {
                    return;
                }
                self.playback.duration_secs = duration_secs;
                let dur_u64 = duration_secs.round() as u64;
                if let Some(track) = self
                    .playback
                    .current_index
                    .and_then(|idx| self.playback.queue.get_mut(idx))
                {
                    if track
                        .duration_secs
                        .is_none_or(|prev| prev.abs_diff(dur_u64) > 3)
                    {
                        track.duration_secs = Some(dur_u64);
                        self.revisions.queue = self.revisions.queue.wrapping_add(1);
                    }
                }
                self.sync_discord_rpc();
                if let Some(lyrics_track) = updated_track {
                    let lyrics_valid = matches!(
                        &self.lyrics,
                        LyricsState::Synced(lines)
                            if sonata_core::lyrics::synced_lyrics_match_duration(
                                lines,
                                Some(dur_u64),
                            )
                    );
                    if !lyrics_valid {
                        let play_seq = self.play_seq;
                        let lyrics_tx = self.int_tx.clone();
                        let lyrics_http = self.http.clone();
                        let lyrics_ytm = self.ytm.clone();
                        let lyrics_cache = self.cache_db.clone();
                        let lyrics_paths = self.paths.clone();
                        let lyrics_limit = self.config.cache_limit_bytes();
                        let lyrics_ext = self.resolver.extension_manager();
                        self.media_tasks.spawn(async move {
                            let lyrics = lrclib::fetch_lyrics_with_extensions(
                                &lyrics_http,
                                &lyrics_ytm,
                                &lyrics_track,
                                lyrics_cache.as_ref(),
                                &lyrics_paths,
                                lyrics_limit,
                                lyrics_ext.as_deref(),
                            )
                            .await;
                            let _ = lyrics_tx.send(InternalEvent::LyricsReady {
                                play_seq,
                                track_id: lyrics_track.id,
                                lyrics,
                            });
                        });
                    }
                }
            }
            SessionEvent::UpgradeStarted { generation, .. } => {
                if generation.value() == self.play_seq {
                    self.upgrading_quality = true;
                }
            }
            SessionEvent::StreamUpgraded {
                generation,
                stream,
                resume_at,
                ..
            } => {
                if generation.value() != self.play_seq {
                    return;
                }
                self.upgrading_quality = false;
                self.playback.set_upgraded_stream(stream.clone());
                self.playback.position_secs = resume_at;
                self.audio_stream_badge_backup = Some(stream.badge.clone());
                if !self.video_mode {
                    self.playback.stream_badge = stream.badge.clone();
                }
                let s = sonata_runtime::i18n::strings(self.config.language);
                self.status_line = format!("{}: {}", s.upgraded_audio_quality, stream.badge);
            }
            SessionEvent::UpgradeUnavailable { generation, .. } => {
                if generation.value() == self.play_seq {
                    self.upgrading_quality = false;
                }
            }
            SessionEvent::UpgradeFallback {
                generation,
                stream,
                resume_at,
                ..
            } => {
                if generation.value() != self.play_seq {
                    return;
                }
                self.upgrading_quality = false;
                self.playback.position_secs = resume_at;
                self.playback.paused = true;
                self.playback.set_active_stream(stream.clone());
                self.playback.stream_badge = stream.badge;
                let s = sonata_runtime::i18n::strings(self.config.language);
                self.status_line = s.upgrade_failed_continuing.to_string();
            }
            SessionEvent::RecoveryStarted {
                generation, track, ..
            } => {
                if generation.value() != self.play_seq {
                    return;
                }
                let s = sonata_runtime::i18n::strings(self.config.language);
                self.upgrading_quality = false;
                self.playback.loading_track = true;
                self.playback.paused = true;
                self.playback.stream_badge = s.badge_retrying.to_string();
                self.status_line = sonata_runtime::i18n::fmt_stream_expired_refreshing(
                    self.config.language,
                    &track.title,
                );
            }
            SessionEvent::TrackEnded { .. } => {
                self.finalize_listen_stats();
            }
            SessionEvent::QueueFinished { .. } => {
                self.finalize_listen_stats();
                if self.config.autoplay
                    && !self.config.personal_only_mode
                    && self.playback.repeat == RepeatMode::Off
                    && !self.playback.queue.is_empty()
                {
                    let play_seq = self.play_seq;
                    if !self.prefetched_autoplay_tracks.is_empty() {
                        let ready = std::mem::take(&mut self.prefetched_autoplay_tracks);
                        self.prefetched_autoplay_seed = None;
                        let _ = self.int_tx.send(InternalEvent::AutoplayTracksReady {
                            play_seq,
                            tracks: ready,
                        });
                        return;
                    }
                    let seeds = self.endless_autoplay_seeds();
                    let excludes = self.endless_autoplay_excludes();
                    let preferred_artists = self.listener_preferred_artists();
                    let playlist_id = self.active_queue_playlist_id.clone();
                    let ytm = self.ytm.clone();
                    let int_tx = self.int_tx.clone();
                    let s = sonata_runtime::i18n::strings(self.config.language);
                    self.playback.loading_track = true;
                    self.playback.paused = true;
                    self.playback.stream_badge = s.badge_radio.to_string();
                    self.status_line = s.finding_similar_tracks.to_string();
                    self.media_tasks.spawn(async move {
                        let tracks = ytm
                            .fetch_endless_radio_queue(
                                &seeds,
                                playlist_id.as_deref(),
                                &excludes,
                                &preferred_artists,
                            )
                            .await
                            .unwrap_or_default();
                        let _ =
                            int_tx.send(InternalEvent::AutoplayTracksReady { play_seq, tracks });
                    });
                } else {
                    let s = sonata_runtime::i18n::strings(self.config.language);
                    self.playback.paused = true;
                    self.playback.loading_track = false;
                    self.playback.position_secs = 0.0;
                    self.playback.stream_badge = s.badge_finished.to_string();
                    self.status_line = s.queue_finished.to_string();
                    self.mixing_state = None;
                    self.discord_rpc.try_clear_activity();
                }
            }
            SessionEvent::Stopped { generation } => {
                self.finalize_listen_stats();
                self.scrobble_tracker = None;
                self.active_listen_session = None;
                self.play_seq = generation.value();
                self.media_tasks.restart();
                let s = sonata_runtime::i18n::strings(self.config.language);
                self.playback.paused = true;
                self.playback.loading_track = false;
                self.upgrading_quality = false;
                self.video_mode = false;
                self.skip_silence = self.config.skip_silence;
                self.refresh_bit_transparent_dsp();
                self.video_loading = false;
                self.music_video_candidate = None;
                self.resolved_music_video = None;
                self.audio_stream_badge_backup = None;
                self.translated_lyrics = None;
                self.romanized_lyrics = None;
                self.revisions.lyrics = self.revisions.lyrics.wrapping_add(1);
                self.lyrics_offset_ms = 0;
                self.last_lyrics_export_key = None;
                self.playback.position_secs = 0.0;
                self.playback.stream_badge = s.badge_stopped.to_string();
                self.mixing_state = None;
                self.discord_rpc.try_clear_activity();
                self.persist_playback_session_async();
            }
            SessionEvent::PlaybackError {
                generation,
                error,
                badge,
                ..
            } => {
                if generation.value() != self.play_seq {
                    return;
                }
                let s = sonata_runtime::i18n::strings(self.config.language);
                self.playback.loading_track = false;
                self.upgrading_quality = false;
                self.playback.paused = true;
                self.playback.stream_badge =
                    sonata_runtime::i18n::format_error_badge(self.config.language, badge)
                        .to_string();
                let localized =
                    sonata_runtime::i18n::localize_playback_error(self.config.language, &error);
                self.status_line = format!("{}: {localized}", s.playback_failed);
                if sonata_core::extensions::is_verification_required_error(&error) {
                    if let Some(pending) = self
                        .resolver
                        .extension_manager()
                        .and_then(|m| m.pending_verification(None))
                    {
                        let _ = self.win_tx.send(UiWindowCmd::OpenExtensionVerification {
                            ext_id: pending.extension_id,
                            auth_url: pending.auth_url,
                        });
                    }
                }
                self.sync_discord_rpc();
            }
            SessionEvent::ModeChanged {
                shuffle,
                repeat,
                volume,
                muted,
            } => {
                self.playback.shuffle = shuffle;
                self.playback.repeat = repeat;
                self.playback.volume = volume;
                self.muted = muted;
            }
            SessionEvent::PlaybackOptionsChanged {
                playback_speed,
                skip_silence,
                video_mode,
                sleep_timer_remaining_secs,
            } => {
                let video_changed = self.video_mode != video_mode;
                self.playback_speed = playback_speed;
                self.skip_silence = skip_silence;
                self.video_mode = video_mode;
                self.refresh_bit_transparent_dsp();
                if video_changed {
                    self.sync_lyrics_offset_for_active_track().await;
                }
                self.sleep_timer_deadline =
                    sleep_timer_remaining_secs
                        .filter(|&s| s > 0)
                        .and_then(|secs| {
                            Instant::now().checked_add(Duration::from_secs(secs.min(86_400)))
                        });
                self.sync_discord_rpc();
            }
            SessionEvent::PrecacheUpdated { .. } => {}
            SessionEvent::AudioDevicesUpdated {
                devices,
                active_device,
                fallback_active,
            } => {
                let prev_fallback = self.audio_pipeline.device_fallback_active;
                self.audio_devices = devices;
                self.audio_pipeline.active_device = active_device;
                self.audio_pipeline.device_fallback_active = fallback_active;
                self.revisions.audio = self.revisions.audio.wrapping_add(1);
                self.notify_audio_fallback_if_new(prev_fallback);
            }
            SessionEvent::AudioPipelineUpdated(telemetry) => {
                let prev_fallback = self.audio_pipeline.device_fallback_active;
                let active_device = telemetry.active_device.clone();
                self.audio_pipeline = telemetry;
                self.revisions.audio = self.revisions.audio.wrapping_add(1);
                self.notify_audio_fallback_if_new(prev_fallback);
                self.maybe_apply_auto_eq_for_device(&active_device).await;
            }
            SessionEvent::MixingStateChanged(state) => {
                self.mixing_state = state;
            }
        }
    }

    fn notify_audio_fallback_if_new(&mut self, prev_fallback: bool) {
        if self.audio_pipeline.device_fallback_active && !prev_fallback {
            let s = sonata_runtime::i18n::strings(self.config.language);
            self.status_line = s.output_device_fallback_notice.to_string();
        }
    }

    pub(super) async fn sync_lyrics_offset_for_active_track(&mut self) {
        let Some(track_id) = self
            .playback
            .current_track()
            .map(|t| t.id.clone())
            .filter(|id| !id.trim().is_empty())
        else {
            if self.lyrics_offset_ms != 0 {
                self.lyrics_offset_ms = 0;
                self.revisions.lyrics = self.revisions.lyrics.wrapping_add(1);
            }
            self.last_lyrics_export_key = None;
            return;
        };
        let key = lyric_offset_storage_key(&track_id, self.video_mode);
        let offset = if let Some(db) = self.cache_db.clone() {
            tokio::task::spawn_blocking(move || db.get_lyric_offset_ms(&key))
                .await
                .unwrap_or(0)
        } else {
            0
        };
        if self.lyrics_offset_ms != offset {
            self.lyrics_offset_ms = offset;
            self.revisions.lyrics = self.revisions.lyrics.wrapping_add(1);
        }
        self.last_lyrics_export_key = None;
    }

    pub(super) fn refresh_lyrics_transforms(&mut self) {
        if !self.config.lyrics_translate && !self.config.lyrics_romanize {
            return;
        }
        let Some(track) = self.playback.current_track().cloned() else {
            return;
        };
        if !matches!(
            self.lyrics,
            LyricsState::Synced(ref lines) if !lines.is_empty()
        ) && !matches!(
            self.lyrics,
            LyricsState::Plain(ref lines) if !lines.is_empty()
        ) {
            return;
        }
        let play_seq = self.play_seq;
        let lyrics_state = self.lyrics.clone();
        let http = self.http.clone();
        let paths = self.paths.clone();
        let int_tx = self.int_tx.clone();

        if self.config.lyrics_translate && self.translated_lyrics.is_none() {
            let target_lang = self.config.language.code().to_string();
            let track_id = track.id.clone();
            let http_t = http.clone();
            let paths_t = paths.clone();
            let state_t = lyrics_state.clone();
            let tx_t = int_tx.clone();
            self.media_tasks.spawn(async move {
                let res =
                    translate_lyrics_state(&http_t, &paths_t, &track_id, &state_t, &target_lang)
                        .await;
                let lines = res.unwrap_or(None);
                let _ = tx_t.send(InternalEvent::LyricsTranslated {
                    play_seq,
                    track_id,
                    target_lang,
                    lines,
                });
            });
        }
        if self.config.lyrics_romanize && self.romanized_lyrics.is_none() {
            let track_id = track.id;
            self.media_tasks.spawn(async move {
                let res = romanize_lyrics_state(&http, &paths, &track_id, &lyrics_state).await;
                let lines = res.unwrap_or(None);
                let _ = int_tx.send(InternalEvent::LyricsRomanized {
                    play_seq,
                    track_id,
                    lines,
                });
            });
        }
    }

    pub(super) async fn set_video_mode_enabled(&mut self, enabled: bool) {
        if enabled == self.video_mode && !self.video_loading {
            return;
        }
        if !enabled {
            let video_pos = self.interpolated_position();
            let music_pos = self
                .music_video_candidate
                .as_ref()
                .map_or(video_pos, |cand| {
                    map_video_to_music_secs(video_pos, &cand.sync_segments)
                });
            self.video_mode = false;
            self.video_loading = false;
            self.skip_silence = self.config.skip_silence;
            self.refresh_bit_transparent_dsp();
            self.sync_lyrics_offset_for_active_track().await;
            self.playback.position_secs = music_pos;
            if let Some(ref backup) = self.audio_stream_badge_backup {
                self.playback.stream_badge = backup.clone();
            }
            let _ = self
                .session
                .send(SessionCommand::SetVideoMode {
                    enabled: false,
                    url: None,
                    headers: Vec::new(),
                    seek_secs: Some(music_pos),
                })
                .await;
            let s = sonata_runtime::i18n::strings(self.config.language);
            self.status_line = s.switched_to_music_mode.to_string();
            return;
        }

        let Some(track) = self.playback.current_track().cloned() else {
            return;
        };
        let Some(cand) = self.music_video_candidate.clone() else {
            self.status_line = sonata_runtime::i18n::strings(self.config.language)
                .video_unavailable
                .to_string();
            return;
        };

        if let Some(resolved) = self
            .resolved_music_video
            .as_ref()
            .filter(|mv| mv.video_id == cand.video_id && !mv.qualities.is_empty())
            .cloned()
        {
            self.activate_resolved_music_video(&cand.sync_segments, &resolved)
                .await;
            return;
        }

        self.video_loading = true;
        self.status_line = sonata_runtime::i18n::strings(self.config.language)
            .loading_video
            .to_string();
        let play_seq = self.play_seq;
        let track_id = track.id;
        let video_id = cand.video_id;
        let core_resolver = self.resolver.inner().clone();
        let int_tx = self.int_tx.clone();
        self.media_tasks.spawn(async move {
            let result = core_resolver
                .resolve_music_video_streams(&video_id)
                .await
                .map_err(|err| err.to_string());
            let _ = int_tx.send(InternalEvent::MusicVideoStreamsReady {
                play_seq,
                track_id,
                video_id,
                result,
            });
        });
    }

    pub(super) async fn handle_music_video_streams_ready(
        &mut self,
        video_id: String,
        result: Result<ResolvedMusicVideo, String>,
    ) {
        match result {
            Ok(resolved) if !resolved.qualities.is_empty() => {
                let segments = self
                    .music_video_candidate
                    .as_ref()
                    .filter(|c| c.video_id == video_id)
                    .map(|c| c.sync_segments.clone())
                    .unwrap_or_default();
                self.resolved_music_video = Some(resolved.clone());
                self.activate_resolved_music_video(&segments, &resolved)
                    .await;
            }
            Ok(_) => {
                let was_video = self.video_mode;
                self.video_mode = false;
                if was_video {
                    self.sync_lyrics_offset_for_active_track().await;
                }
                self.status_line = sonata_runtime::i18n::strings(self.config.language)
                    .video_unavailable
                    .to_string();
            }
            Err(err) => {
                let was_video = self.video_mode;
                self.video_mode = false;
                if was_video {
                    self.sync_lyrics_offset_for_active_track().await;
                }
                self.status_line = format!(
                    "{}: {err}",
                    sonata_runtime::i18n::strings(self.config.language).video_unavailable
                );
            }
        }
    }

    async fn activate_resolved_music_video(
        &mut self,
        segments: &[MusicVideoSyncSegment],
        resolved: &ResolvedMusicVideo,
    ) {
        let Some(stream) =
            select_video_quality_stream(&resolved.qualities, &self.config.video_quality)
        else {
            let was_video = self.video_mode;
            self.video_mode = false;
            if was_video {
                self.sync_lyrics_offset_for_active_track().await;
            }
            self.status_line = sonata_runtime::i18n::strings(self.config.language)
                .video_unavailable
                .to_string();
            return;
        };

        let raw_pos = self.interpolated_position();
        let seek_secs = if self.video_mode {
            raw_pos
        } else {
            if self.audio_stream_badge_backup.is_none() {
                self.audio_stream_badge_backup = Some(self.playback.stream_badge.clone());
            }
            map_music_to_video_secs(raw_pos, segments)
        };
        let became_video = !self.video_mode;
        self.video_mode = true;
        self.video_loading = false;
        self.skip_silence = false;
        self.refresh_bit_transparent_dsp();
        if became_video {
            self.sync_lyrics_offset_for_active_track().await;
        }
        self.playback.position_secs = seek_secs;
        let q_label = if stream.quality_label.trim().is_empty() {
            format!("{}p", stream.height)
        } else {
            stream.quality_label.clone()
        };
        let s = sonata_runtime::i18n::strings(self.config.language);
        self.playback.stream_badge = format!("{q_label} · {}", s.badge_video);
        let _ = self
            .session
            .send(SessionCommand::SetVideoMode {
                enabled: true,
                url: Some(stream.video_url.clone()),
                headers: resolved.headers.clone(),
                seek_secs: Some(seek_secs),
            })
            .await;
        self.status_line = format!("{} ({q_label})", s.video_mode_label);
    }

    pub(super) async fn apply_video_quality(&mut self, quality: String) {
        let normalized = VIDEO_QUALITY_OPTIONS
            .iter()
            .find(|opt| opt.eq_ignore_ascii_case(quality.trim()))
            .copied()
            .unwrap_or("Auto")
            .to_string();
        self.config.video_quality = normalized.clone();
        self.revisions.config = self.revisions.config.wrapping_add(1);
        self.save_config_async();
        if self.video_mode {
            if let Some(resolved) = self.resolved_music_video.clone() {
                let segments = self
                    .music_video_candidate
                    .as_ref()
                    .map(|c| c.sync_segments.clone())
                    .unwrap_or_default();
                self.activate_resolved_music_video(&segments, &resolved)
                    .await;
                return;
            }
        }
        self.status_line = format!(
            "{}: {}",
            sonata_runtime::i18n::strings(self.config.language).video_quality,
            normalized
        );
    }

    pub(super) fn listener_preferred_artists(&self) -> Vec<String> {
        let mut weights: std::collections::HashMap<String, (String, u32)> =
            std::collections::HashMap::new();
        let mut bump = |raw: &str, pts: u32| {
            let trimmed = raw.split(['•', ',', ';']).next().unwrap_or(raw).trim();
            if trimmed.is_empty() || trimmed.eq_ignore_ascii_case("unknown artist") {
                return;
            }
            let key = trimmed.to_ascii_lowercase();
            let entry = weights
                .entry(key)
                .or_insert_with(|| (trimmed.to_string(), 0));
            entry.1 = entry.1.saturating_add(pts);
        };
        for (i, t) in self.playback.queue.iter().rev().take(8).enumerate() {
            bump(&t.artist, 12u32.saturating_sub(i as u32));
        }
        for (i, t) in self.last_played_tracks.iter().take(20).enumerate() {
            bump(&t.artist, 10u32.saturating_sub((i / 2) as u32).max(2));
        }
        for (i, t) in self.history_tracks.iter().take(30).enumerate() {
            bump(&t.artist, 6u32.saturating_sub((i / 6) as u32).max(1));
        }
        let mut ranked: Vec<(String, u32)> = weights.into_values().collect();
        ranked.sort_by_key(|a| std::cmp::Reverse(a.1));
        ranked.into_iter().take(12).map(|(name, _)| name).collect()
    }

    pub(super) fn endless_autoplay_seeds(&self) -> Vec<String> {
        let is_ytm_seed = |t: &Track| {
            !t.id.is_empty()
                && !t.id.starts_with("local:")
                && !t.is_jiosaavn()
                && !t.is_self_hosted()
        };
        let mut seeds: Vec<String> = Vec::new();
        // Anchor endless radio to the user's original session seed (queue head) plus the
        // currently playing track rather than the lowest-scored tail of previous autoplay batches.
        if let Some(first) = self.playback.queue.iter().find(|t| is_ytm_seed(t)) {
            seeds.push(first.id.clone());
        }
        if let Some(cur) = self.playback.current_track().filter(|t| is_ytm_seed(t)) {
            if !seeds.iter().any(|id| id == &cur.id) {
                seeds.push(cur.id.clone());
            }
        }
        if seeds.len() < 2 {
            for t in self.playback.queue.iter().filter(|t| is_ytm_seed(t)) {
                if !seeds.iter().any(|id| id == &t.id) {
                    seeds.push(t.id.clone());
                    if seeds.len() >= 2 {
                        break;
                    }
                }
            }
        }
        seeds
    }

    pub(super) fn endless_autoplay_excludes(&self) -> Vec<String> {
        self.playback
            .queue
            .iter()
            .map(|t| t.id.clone())
            .chain(
                self.last_played_tracks
                    .iter()
                    .take(40)
                    .map(|t| t.id.clone()),
            )
            .collect()
    }

    pub(super) fn maybe_prefetch_endless_autoplay(&mut self) {
        if !self.config.autoplay
            || self.config.personal_only_mode
            || self.playback.repeat != RepeatMode::Off
            || self.playback.queue.is_empty()
        {
            return;
        }
        let Some(cur_idx) = self.playback.current_index else {
            return;
        };
        if cur_idx + 2 < self.playback.queue.len() {
            return;
        }
        let seeds = self.endless_autoplay_seeds();
        if seeds.is_empty() {
            return;
        }
        let seed_key = format!(
            "{}|{}",
            seeds.join(","),
            self.active_queue_playlist_id.as_deref().unwrap_or("")
        );
        if self.prefetched_autoplay_seed.as_deref() == Some(seed_key.as_str()) {
            return;
        }
        self.prefetched_autoplay_seed = Some(seed_key.clone());
        self.prefetched_autoplay_tracks.clear();
        let excludes = self.endless_autoplay_excludes();
        let preferred_artists = self.listener_preferred_artists();
        let playlist_id = self.active_queue_playlist_id.clone();
        let ytm = self.ytm.clone();
        let int_tx = self.int_tx.clone();
        tokio::spawn(async move {
            let tracks = ytm
                .fetch_endless_radio_queue(
                    &seeds,
                    playlist_id.as_deref(),
                    &excludes,
                    &preferred_artists,
                )
                .await
                .unwrap_or_default();
            let _ = int_tx.send(InternalEvent::AutoplayPrefetched { seed_key, tracks });
        });
    }

    pub(super) fn start_cover_enrichment(&mut self) {
        if self.config.personal_only_mode {
            self.motion_cover_path = None;
            return;
        }
        let Some(track) = self.playback.current_track().cloned() else {
            return;
        };
        let play_seq = self.play_seq;

        if self.cover_started_play_seq != Some(play_seq) {
            self.cover_started_play_seq = Some(play_seq);
            let http = self.http.clone();
            let cache_db = self.cache_db.clone();
            let paths = self.paths.clone();
            let cache_limit = self.config.cache_limit_bytes();
            let int_tx = self.int_tx.clone();
            let track_clone = track.clone();
            self.media_tasks.spawn(async move {
                let Some((url, _source)) =
                    media::resolve_track_cover(&http, cache_db.as_ref(), &track_clone).await
                else {
                    return;
                };
                let Some((image, _)) =
                    media::fetch_and_decode_art(&http, &url, &paths, cache_limit).await
                else {
                    return;
                };
                let ambient_rgb = media::extract_ambient_rgb(&image);
                let path = media::art_cache_path_in(&paths, &url);
                let art_path = tokio::fs::try_exists(&path)
                    .await
                    .unwrap_or(false)
                    .then_some(path);
                let _ = int_tx.send(InternalEvent::ArtworkEnhanced {
                    play_seq,
                    track_id: track_clone.id,
                    url,
                    art_path,
                    ambient_rgb,
                });
            });
        }

        self.start_motion_cover_for_track(play_seq, &track);
    }

    fn start_motion_cover_for_track(&mut self, play_seq: u64, track: &Track) {
        if self.config.personal_only_mode
            || !self.config.motion_covers
            || self.motion_cover_path.is_some()
            || self.motion_cover_attempted_play_seq == Some(play_seq)
            || self.missing_motion_covers.contains(&track.id)
        {
            return;
        }
        self.motion_cover_attempted_play_seq = Some(play_seq);
        let anim_http = self.http.clone();
        let anim_paths = self.paths.clone();
        let anim_tx = self.int_tx.clone();
        let anim_track = track.clone();
        self.media_tasks.spawn(async move {
            if let Some(path) =
                motion::resolve_motion_cover_path(&anim_http, &anim_track, &anim_paths, true).await
            {
                let _ = anim_tx.send(InternalEvent::AnimatedArtworkReady {
                    play_seq,
                    track_id: anim_track.id,
                    path,
                });
            } else {
                let _ = anim_tx.send(InternalEvent::AnimatedArtworkMissing {
                    play_seq,
                    track_id: anim_track.id,
                });
            }
        });
    }

    /// Catches up UI-deferred music video candidates when the window wakes from tray/taskbar.
    pub(super) fn resume_deferred_media(&mut self) {
        if !self.window_visible {
            return;
        }
        let Some(track) = self.playback.current_track().cloned() else {
            return;
        };
        let play_seq = self.play_seq;
        if self.deferred_media_play_seq == Some(play_seq) {
            self.deferred_media_play_seq = None;
            self.spawn_foreground_media_for_track(play_seq, &track);
        }
        if !self.playback.loading_track {
            let needs_cover = self.cover_started_play_seq != Some(play_seq);
            let needs_motion = !self.config.personal_only_mode
                && self.config.motion_covers
                && self.motion_cover_path.is_none()
                && self.motion_cover_attempted_play_seq != Some(play_seq)
                && !self.missing_motion_covers.contains(&track.id);
            if needs_cover || needs_motion {
                self.start_cover_enrichment();
            }
        }
    }

    fn spawn_foreground_media_for_track(&mut self, play_seq: u64, track: &Track) {
        if !self.window_visible {
            self.deferred_media_play_seq = Some(play_seq);
            return;
        }

        if !self.config.personal_only_mode
            && !track.id.trim().is_empty()
            && !sonata_core::playlists::is_personal_track_id(&track.id)
        {
            let mv_ytm = self.ytm.clone();
            let mv_track = track.clone();
            let mv_tx = self.int_tx.clone();
            self.media_tasks.spawn(async move {
                let candidate = mv_ytm.resolve_music_video_candidate(&mv_track).await;
                let _ = mv_tx.send(InternalEvent::MusicVideoCandidateReady {
                    play_seq,
                    track_id: mv_track.id,
                    candidate,
                });
            });
        }
    }

    fn parse_local_cover_candidate(raw: &str) -> Option<PathBuf> {
        let trimmed = raw.trim();
        if trimmed.is_empty() {
            return None;
        }
        if trimmed
            .get(..7)
            .is_some_and(|p| p.eq_ignore_ascii_case("file://"))
        {
            return reqwest::Url::parse(trimmed)
                .ok()
                .and_then(|u| u.to_file_path().ok());
        }
        if trimmed.starts_with("http://")
            || trimmed.starts_with("https://")
            || trimmed.starts_with("data:")
        {
            return None;
        }
        Some(PathBuf::from(trimmed))
    }

    async fn resolve_local_cover_path_async(raw: &str) -> Option<PathBuf> {
        let candidate = Self::parse_local_cover_candidate(raw)?;
        tokio::fs::metadata(&candidate)
            .await
            .is_ok_and(|m| m.is_file())
            .then_some(candidate)
    }

    #[cfg(test)]
    fn resolve_local_cover_path(raw: &str) -> Option<PathBuf> {
        let candidate = Self::parse_local_cover_candidate(raw)?;
        candidate.is_file().then_some(candidate)
    }

    async fn start_client_media_for_track(&mut self, play_seq: u64, track: Track) {
        self.media_tasks.restart();
        self.cover_started_play_seq = None;
        self.motion_cover_attempted_play_seq = None;
        self.motion_cover_path = None;

        let local_cover = match track.thumbnail_url.as_deref() {
            Some(raw) => Self::resolve_local_cover_path_async(raw).await,
            None => None,
        };
        if let Some(ref path) = local_cover {
            self.art_path = Some(path.clone());
        } else if let Some(url) = track.thumbnail_url.as_deref() {
            let upscaled = media::upscale_artwork_url(url);
            let cached = media::art_cache_path_in(&self.paths, &upscaled);
            self.art_path = tokio::fs::try_exists(&cached)
                .await
                .unwrap_or(false)
                .then_some(cached);
        } else {
            self.art_path = None;
        }

        // Always resolve lyrics even while hidden/compact so now_playing.json and lyrics.json stay live.
        self.lyrics = LyricsState::Loading;
        self.revisions.lyrics = self.revisions.lyrics.wrapping_add(1);
        let lyrics_track = track.clone();
        let lyrics_http = self.http.clone();
        let lyrics_ytm = self.ytm.clone();
        let lyrics_cache = self.cache_db.clone();
        let lyrics_paths = self.paths.clone();
        let lyrics_limit = self.config.cache_limit_bytes();
        let lyrics_tx = self.int_tx.clone();
        let lyrics_ext = self.resolver.extension_manager();
        self.media_tasks.spawn(async move {
            let lyrics = lrclib::fetch_lyrics_with_extensions(
                &lyrics_http,
                &lyrics_ytm,
                &lyrics_track,
                lyrics_cache.as_ref(),
                &lyrics_paths,
                lyrics_limit,
                lyrics_ext.as_deref(),
            )
            .await;
            let _ = lyrics_tx.send(InternalEvent::LyricsReady {
                play_seq,
                track_id: lyrics_track.id,
                lyrics,
            });
        });

        if let Some(local_path) = local_cover {
            if let Some(raw_url) = track.thumbnail_url.clone() {
                let art_tx = self.int_tx.clone();
                let track_id = track.id.clone();
                self.media_tasks.spawn(async move {
                    if let Some(ambient) = media::cached_art_ambient_rgb(local_path.clone()).await {
                        let _ = art_tx.send(InternalEvent::ArtworkReady {
                            play_seq,
                            track_id,
                            url: raw_url,
                            art_path: Some(local_path),
                            ambient_rgb: ambient,
                        });
                    }
                });
            }
        } else if let Some(url) = track
            .thumbnail_url
            .as_deref()
            .map(media::upscale_artwork_url)
        {
            let art_http = self.http.clone();
            let art_tx = self.int_tx.clone();
            let art_paths = self.paths.clone();
            let art_limit = self.config.cache_limit_bytes();
            let track_id = track.id.clone();
            let server_art_ctx = if track.is_self_hosted() {
                sonata_core::providers::servers::parse_server_item_id(&track.id).and_then(|r| {
                    self.server_profiles
                        .iter()
                        .find(|p| {
                            p.id == r.server_id
                                && super::library::profile_needs_backend_art_proxy(p, &url)
                        })
                        .cloned()
                        .map(|p| (self.server_client.clone(), p))
                })
            } else {
                None
            };
            self.media_tasks.spawn(async move {
                if let Some((client, profile)) = server_art_ctx {
                    if let Some((ambient, path)) = super::library::cache_self_hosted_art_url(
                        &client, &profile, &url, &art_paths, art_limit,
                    )
                    .await
                    {
                        let art_path = tokio::fs::try_exists(&path)
                            .await
                            .unwrap_or(false)
                            .then_some(path);
                        let _ = art_tx.send(InternalEvent::ArtworkReady {
                            play_seq,
                            track_id,
                            url,
                            art_path,
                            ambient_rgb: ambient,
                        });
                    }
                    return;
                }
                if super::library::needs_backend_art_proxy(&url) {
                    return;
                }
                if let Some((img, _)) =
                    media::fetch_and_decode_art(&art_http, &url, &art_paths, art_limit).await
                {
                    let ambient = media::extract_ambient_rgb(&img);
                    let path = media::art_cache_path_in(&art_paths, &url);
                    let art_path = tokio::fs::try_exists(&path)
                        .await
                        .unwrap_or(false)
                        .then_some(path);
                    let _ = art_tx.send(InternalEvent::ArtworkReady {
                        play_seq,
                        track_id,
                        url: url.clone(),
                        art_path,
                        ambient_rgb: ambient,
                    });
                }
            });
        }

        self.start_cover_enrichment();
        self.spawn_foreground_media_for_track(play_seq, &track);
    }

    pub(super) fn interpolated_position(&self) -> f64 {
        let progress = self.session.progress();
        if progress.generation.value() == self.play_seq && progress.generation.value() > 0 {
            progress.interpolated_position()
        } else {
            self.playback.position_secs
        }
    }

    pub(super) fn tick_playback(&mut self) -> bool {
        if self.playback.paused
            || self.playback.loading_track
            || self.playback.current_track().is_none()
        {
            return false;
        }
        let next = self.interpolated_position();
        if (next - self.playback.position_secs).abs() >= 0.015 {
            self.playback.position_secs = next;
            true
        } else {
            false
        }
    }

    pub(super) fn sync_discord_rpc(&self) {
        let Some(track) = self.playback.current_track() else {
            self.discord_rpc.try_clear_activity();
            return;
        };
        let pos = self.interpolated_position();
        let dur = if self.playback.duration_secs > 0.0 {
            self.playback.duration_secs
        } else {
            track.duration_secs.unwrap_or(0) as f64
        };
        let info = discord_track_info(track, dur);
        let state = if self.playback.paused || self.playback.loading_track {
            DiscordPlaybackState::paused(Some(info), pos, self.playback_speed)
        } else {
            DiscordPlaybackState::playing(info, pos, self.playback_speed)
        };
        self.discord_rpc.try_update_playback(state);
    }

    pub(super) fn export_now_playing(&mut self) {
        let track = self.playback.current_track();
        let status = match track {
            None => "Stopped",
            Some(_) if self.playback.loading_track => "Loading",
            Some(_) if self.playback.paused => "Paused",
            Some(_) => "Playing",
        };
        let track_id = track.map(|t| t.id.clone()).unwrap_or_default();
        let cur_pos = self.interpolated_position().max(0.0);
        let dur_secs_f = self.playback.duration_secs.max(0.0);
        let pos_secs = cur_pos.floor() as u64;
        let dur_secs = dur_secs_f.floor() as u64;
        let base_lyric_pos = if self.video_mode {
            self.music_video_candidate.as_ref().map_or(cur_pos, |cand| {
                map_video_to_music_secs(cur_pos, &cand.sync_segments)
            })
        } else {
            cur_pos
        };
        let lyric_pos = apply_lyric_offset_secs(base_lyric_pos, self.lyrics_offset_ms);

        let art_url = track.and_then(super::types::sanitize_external_art_fallback);
        let art_path_str = self
            .art_path
            .as_ref()
            .map(|p| p.to_string_lossy().into_owned());
        let motion_art_path = self.motion_cover_path.as_ref();
        let motion_art_path_str = motion_art_path.map(|p| p.to_string_lossy().into_owned());
        let motion_art_url = motion_art_path.and_then(|p| media::path_to_file_url(p));

        let audio_device = if self.audio_pipeline.active_device.is_empty() {
            sonata_runtime::config::sanitize_audio_device(&self.config.audio_device)
        } else {
            self.audio_pipeline.active_device.clone()
        };
        let audio_telemetry = media::NowPlayingAudioTelemetry {
            audio_device,
            current_ao: self.audio_pipeline.current_ao.clone(),
            audio_exclusive: self.audio_pipeline.audio_exclusive,
            bit_transparent_dsp: self.bit_transparent_dsp,
            input_sample_rate_hz: self.audio_pipeline.input_sample_rate_hz,
            output_sample_rate_hz: self.audio_pipeline.output_sample_rate_hz,
            input_bit_depth: self.audio_pipeline.input_bit_depth,
            output_bit_depth: self.audio_pipeline.output_bit_depth,
            resampled: self.audio_pipeline.resampled,
        };

        let export = media::NowPlayingExport::build(media::NowPlayingInput {
            client: "desktop",
            status,
            track,
            quality: &self.playback.stream_badge,
            position_secs: cur_pos,
            duration_secs: dur_secs_f,
            lyrics: &self.lyrics,
            lyric_position_secs: lyric_pos,
            translated_lyrics: self.translated_lyrics.as_deref(),
            romanized_lyrics: self.romanized_lyrics.as_deref(),
            art_path: art_path_str.as_deref(),
            art_url: art_url.as_deref(),
            motion_art_path: motion_art_path_str.as_deref(),
            motion_art_url: motion_art_url.as_deref(),
            ambient_rgb: Some(self.ambient_rgb),
        })
        .with_audio(Some(audio_telemetry.clone()));

        let lyrics_key = format!(
            "{track_id}|{}|{}|{:?}|{}|{}|{}",
            export.lyrics.state,
            export.lyrics.line_count,
            export.lyrics.active_index,
            self.translated_lyrics.is_some(),
            self.romanized_lyrics.is_some(),
            self.lyrics_offset_ms,
        );
        if self.last_lyrics_export_key.as_ref() != Some(&lyrics_key) {
            self.last_lyrics_export_key = Some(lyrics_key);
            let full_lyrics = media::LyricsExport::build(
                "desktop",
                track,
                &self.lyrics,
                lyric_pos,
                self.translated_lyrics.as_deref(),
                self.romanized_lyrics.as_deref(),
            );
            media::write_lyrics_export(&full_lyrics);
        }

        let fingerprint = ExportFingerprint {
            track_id,
            status: status.to_string(),
            lyric: export.lyric.clone(),
            lyric_index: export.lyrics.active_index,
            lyric_word_index: export
                .lyrics
                .current
                .as_ref()
                .and_then(|c| c.active_word.as_ref().map(|w| w.index)),
            lyrics_state: export.lyrics.state.clone(),
            has_translation: self.translated_lyrics.is_some(),
            has_romanization: self.romanized_lyrics.is_some(),
            art_path: art_path_str,
            motion_art_path: motion_art_path_str,
            pos_secs,
            dur_secs,
            audio: Some(audio_telemetry),
        };
        if self.last_exported_state.as_ref() == Some(&fingerprint) {
            return;
        }
        self.last_exported_state = Some(fingerprint);
        media::write_now_playing(&export);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use sonata_core::providers::ProviderSource;

    #[test]
    fn discord_track_info_clears_ytm_links_for_self_hosted_tracks() {
        let track = Track {
            id: "jellyfin:srv1:item42".to_string(),
            title: "Midnight Signal".to_string(),
            artist: "Echoes".to_string(),
            album: "Home NAS".to_string(),
            album_id: None,
            duration_secs: Some(215),
            thumbnail_url: None,
            source: ProviderSource::YouTubeMusic,
            liked: false,
            is_explicit: false,
            set_video_id: None,
            audio_badge: Some("FLAC".to_string()),
        };
        let info = discord_track_info(&track, 215.0);
        assert!(info.listen_url.is_none());
        assert!(info.buttons.is_empty());
        assert!(info.artwork_url.is_none());
    }

    #[test]
    fn discord_config_locks_app_id_and_respects_enabled() {
        let cfg = AppConfig {
            discord_rpc_enabled: false,
            discord_app_id: Some("999999999999999999".to_string()),
            ..Default::default()
        };
        let dc = discord_config_from(&cfg);
        assert!(!dc.enabled);
        assert_eq!(
            dc.effective_app_id(),
            sonata_runtime::discord::DEFAULT_SONATA_DISCORD_APP_ID
        );
    }

    #[test]
    fn desktop_measured_badge_preserves_source_context() {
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
    }

    #[test]
    fn video_quality_selector_picks_exact_or_best_under_cap() {
        let streams = vec![
            VideoQualityStream {
                quality_label: "360p".to_string(),
                height: 360,
                fps: 30,
                video_url: "https://v/360".to_string(),
                mime_type: "video/mp4".to_string(),
                bitrate_bps: 500_000,
                is_muxed: true,
            },
            VideoQualityStream {
                quality_label: "720p60".to_string(),
                height: 720,
                fps: 60,
                video_url: "https://v/720".to_string(),
                mime_type: "video/mp4".to_string(),
                bitrate_bps: 1_800_000,
                is_muxed: false,
            },
            VideoQualityStream {
                quality_label: "1080p".to_string(),
                height: 1080,
                fps: 30,
                video_url: "https://v/1080".to_string(),
                mime_type: "video/mp4".to_string(),
                bitrate_bps: 2_500_000,
                is_muxed: false,
            },
        ];
        assert_eq!(
            select_video_quality_stream(&streams, "Auto").map(|s| s.height),
            Some(1080)
        );
        assert_eq!(
            select_video_quality_stream(&streams, "720p").map(|s| s.height),
            Some(720)
        );
        assert_eq!(
            select_video_quality_stream(&streams, "480p").map(|s| s.height),
            Some(360)
        );
        assert!(select_video_quality_stream(&[], "Auto").is_none());
    }

    #[test]
    fn segment_sync_maps_music_and_video_timelines_bidirectionally() {
        let segments = vec![
            MusicVideoSyncSegment {
                music_start_ms: 0,
                video_start_ms: 12_000,
                duration_ms: 30_000,
            },
            MusicVideoSyncSegment {
                music_start_ms: 30_000,
                video_start_ms: 50_000,
                duration_ms: 60_000,
            },
        ];
        // Intro skip: music 0s -> video 12s; video 5s -> holds music 0s
        assert!((map_music_to_video_secs(0.0, &segments) - 12.0).abs() < 1e-3);
        assert!((map_video_to_music_secs(5.0, &segments) - 0.0).abs() < 1e-3);
        // Inside first segment: music 10s -> video 22s; video 22s -> music 10s
        assert!((map_music_to_video_secs(10.0, &segments) - 22.0).abs() < 1e-3);
        assert!((map_video_to_music_secs(22.0, &segments) - 10.0).abs() < 1e-3);
        // Mid-video skit (42s..50s): holds music at 30s
        assert!((map_video_to_music_secs(45.0, &segments) - 30.0).abs() < 1e-3);
        // Second segment: music 40s -> video 60s
        assert!((map_music_to_video_secs(40.0, &segments) - 60.0).abs() < 1e-3);
        assert!((map_video_to_music_secs(60.0, &segments) - 40.0).abs() < 1e-3);
    }

    #[test]
    fn now_playing_audio_telemetry_serializes_and_changes_export_fingerprint() {
        let audio_a = media::NowPlayingAudioTelemetry {
            audio_device: "alsa/hw:CARD=DAC,DEV=0".to_string(),
            current_ao: Some("alsa".to_string()),
            audio_exclusive: true,
            bit_transparent_dsp: true,
            input_sample_rate_hz: Some(96_000),
            output_sample_rate_hz: Some(96_000),
            input_bit_depth: Some(24),
            output_bit_depth: Some(24),
            resampled: false,
        };
        let mut audio_b = audio_a.clone();
        audio_b.resampled = true;
        audio_b.output_sample_rate_hz = Some(48_000);

        let fp_a = ExportFingerprint {
            track_id: "test-track-1".to_string(),
            status: "Playing".to_string(),
            lyric: None,
            lyric_index: None,
            lyric_word_index: None,
            lyrics_state: "Idle".to_string(),
            has_translation: false,
            has_romanization: false,
            art_path: None,
            motion_art_path: None,
            pos_secs: 10,
            dur_secs: 180,
            audio: Some(audio_a.clone()),
        };
        let fp_b = ExportFingerprint {
            audio: Some(audio_b),
            ..fp_a.clone()
        };
        assert_ne!(fp_a, fp_b);

        let export = media::NowPlayingExport::build(media::NowPlayingInput {
            client: "desktop",
            status: "Playing",
            track: None,
            quality: "FLAC",
            position_secs: 10.0,
            duration_secs: 180.0,
            lyrics: &LyricsState::Idle,
            lyric_position_secs: 10.0,
            translated_lyrics: None,
            romanized_lyrics: None,
            art_path: None,
            art_url: None,
            motion_art_path: None,
            motion_art_url: None,
            ambient_rgb: None,
        })
        .with_audio(Some(audio_a));
        let json = serde_json::to_value(&export).expect("serialize NowPlayingExport");
        assert_eq!(
            json["audio"]["audio_device"],
            serde_json::json!("alsa/hw:CARD=DAC,DEV=0")
        );
        assert_eq!(json["audio"]["current_ao"], serde_json::json!("alsa"));
        assert_eq!(json["audio"]["audio_exclusive"], serde_json::json!(true));
        assert_eq!(
            json["audio"]["bit_transparent_dsp"],
            serde_json::json!(true)
        );
        assert_eq!(
            json["audio"]["input_sample_rate_hz"],
            serde_json::json!(96_000)
        );
        assert_eq!(json["audio"]["resampled"], serde_json::json!(false));
    }

    #[test]
    fn lyrics_export_uses_apply_lyric_offset_secs() {
        use sonata_core::lyrics::{LyricLine, LyricVoice};

        let lyrics = LyricsState::Synced(vec![
            LyricLine {
                time_secs: 1.0,
                text: "Line 1".to_string(),
                voice: LyricVoice::Lead,
                words: Vec::new(),
            },
            LyricLine {
                time_secs: 2.0,
                text: "Line 2".to_string(),
                voice: LyricVoice::Lead,
                words: Vec::new(),
            },
        ]);

        // At playback position 2.1s with 0ms offset -> Line 2 (index 1).
        let unshifted = media::LyricsExport::build(
            "desktop",
            None,
            &lyrics,
            apply_lyric_offset_secs(2.1, 0),
            None,
            None,
        );
        assert_eq!(unshifted.active_index, Some(1));

        // Positive +500ms offset delays lyrics (effective clock 1.6s) -> still Line 1 (index 0).
        let delayed = media::LyricsExport::build(
            "desktop",
            None,
            &lyrics,
            apply_lyric_offset_secs(2.1, 500),
            None,
            None,
        );
        assert_eq!(delayed.active_index, Some(0));
    }

    #[test]
    fn resolve_local_cover_path_decodes_file_urls_and_rejects_remote_urls() {
        let dir = std::env::temp_dir().join(format!("sonata_cover_test_{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).expect("mkdir");
        let file = dir.join("cover art.png");
        std::fs::write(&file, b"png").expect("write");

        let file_url = reqwest::Url::from_file_path(&file)
            .expect("file url")
            .to_string();
        assert_eq!(
            BackendEngine::resolve_local_cover_path(&file_url),
            Some(file.clone())
        );
        assert_eq!(
            BackendEngine::resolve_local_cover_path(file.to_string_lossy().as_ref()),
            Some(file.clone())
        );
        assert!(BackendEngine::resolve_local_cover_path("https://example.com/cover.jpg").is_none());
        assert!(BackendEngine::resolve_local_cover_path("file:///nonexistent/path.png").is_none());

        let _ = std::fs::remove_dir_all(&dir);
    }
}
