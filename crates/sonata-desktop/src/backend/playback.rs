//! Desktop playback session adapter, client-local lyrics/artwork/motion loading, and status export.
//!
//! 1. **Session Bridge**: maps `SessionEvent`s and coalesced `PlaybackProgress` into desktop view state
//!    and forwards seek updates to MPRIS2.
//! 2. **Client Media Tasks**: owns desktop-local lyrics, artwork, cover enrichment, and desktop motion
//!    covers under a per-generation `PlaybackTaskSet`.
//! 3. **Now Playing Export**: writes deduplicated `$XDG_RUNTIME_DIR/sonata/now_playing.json` state.

use super::types::{InternalEvent, UiWindowCmd};
use super::BackendEngine;
use crate::integrations::mpris::MprisUpdate;
use sonata_core::cache::apply_lyric_offset_secs;
use sonata_core::lyrics::LyricsState;
use sonata_core::player::RepeatMode;
use sonata_core::providers::hifi::{ResolvedMusicVideo, VideoQualityStream};
use sonata_core::providers::ytmusic::MusicVideoSyncSegment;
use sonata_core::providers::Track;
use sonata_runtime::media;
pub(crate) use sonata_runtime::player::merge_measured_audio_badge;
use sonata_runtime::player::{
    collect_endless_autoplay_excludes, rank_listener_preferred_artists,
    select_endless_autoplay_seeds, NowPlayingExportRequest, TrackMediaLoader,
};
pub(super) use sonata_runtime::player::{remaining_sleep_secs, SessionCommand, SessionEvent};
use std::sync::Arc;
use std::time::{Duration, Instant};

pub(crate) const VIDEO_QUALITY_OPTIONS: &[&str] = &["Auto", "1080p", "720p", "480p", "360p"];

/// Parses a video quality preference (`"Auto"`, `"1080p"`, `"720p"`, `"480p"`, `"360p"`) into a height cap.
pub(crate) fn video_quality_max_height(preference: &str) -> Option<u32> {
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
pub(crate) fn select_video_quality_stream<'a>(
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
pub(crate) fn map_music_to_video_secs(music_secs: f64, segments: &[MusicVideoSyncSegment]) -> f64 {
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
pub(crate) fn map_video_to_music_secs(video_secs: f64, segments: &[MusicVideoSyncSegment]) -> f64 {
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

impl BackendEngine {
    pub(super) fn remaining_sleep_secs(&self) -> Option<u64> {
        remaining_sleep_secs(self.sleep_timer_deadline)
    }

    pub(super) fn start_listen_tracking(&mut self, play_seq: u64, track: &Track) {
        let int_tx = self.int_tx.clone();
        self.listen_telemetry.start(
            play_seq,
            track,
            &self.scrobble_client,
            &self.scrobble_config,
            move |err| {
                let _ = int_tx.send(InternalEvent::ScrobbleError(err));
            },
        );
    }

    pub(super) fn pause_listen_tracking(&mut self) {
        self.listen_telemetry.pause();
    }

    pub(super) fn resume_listen_tracking(&mut self) {
        self.listen_telemetry.resume();
    }

    pub(super) fn advance_listen_tracking(&mut self) {
        let is_playing = !self.published.playback.paused && !self.published.playback.loading_track;
        let int_tx = self.int_tx.clone();
        self.listen_telemetry.advance(
            self.play_seq,
            is_playing,
            &self.scrobble_client,
            &self.scrobble_config,
            move |err| {
                let _ = int_tx.send(InternalEvent::ScrobbleError(err));
            },
        );
    }

    pub(super) fn finalize_listen_stats(&mut self) {
        let refresh_window = (self.published.status.active_nav == super::types::NavTarget::Stats)
            .then_some(self.published.stats.stats_window);
        let int_tx = self.int_tx.clone();
        self.listen_telemetry.finalize(
            self.published.config.personal_only_mode,
            &self.catalog,
            self.stats_db.clone(),
            refresh_window,
            move |window, summary| {
                let _ = int_tx.send(InternalEvent::StatsLoaded { window, summary });
            },
        );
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
                    track.liked = self.published.liked.liked_track_ids.contains(&track.id);
                }
                let duration_secs = current_index
                    .and_then(|idx| queue.get(idx))
                    .and_then(|track| track.duration_secs)
                    .unwrap_or(0) as f64;
                self.published.queue.mutate(|q| q.queue = queue);
                self.playback_history = history;
                self.playback_position_secs = position_secs;
                self.published.playback.mutate(|p| {
                    p.current_index = current_index;
                    p.paused = true;
                    p.loading_track = false;
                    p.duration_secs = duration_secs;
                    p.stream_badge = stream_badge;
                });
                self.last_session_persist_at = Some(Instant::now());
                self.sync_lyrics_offset_for_active_track().await;
                if let Some(track) = self.current_track().cloned() {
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
                let prev_track_id = self.current_track().map(|t| t.id.clone());
                for track in &mut queue {
                    track.liked = self.published.liked.liked_track_ids.contains(&track.id);
                }
                let queue_len = queue.len();
                self.published.queue.mutate(|q| q.queue = queue);
                if self.published.playback.current_index != current_index {
                    self.published
                        .playback
                        .mutate(|p| p.current_index = current_index);
                }
                self.playback_history.retain(|&idx| idx < queue_len);
                let next_track_id = self.current_track().map(|t| t.id.clone());
                if next_track_id != prev_track_id {
                    self.sync_lyrics_offset_for_active_track().await;
                }
                if let Some(notice) = status {
                    let lang = self.published.config.language;
                    self.published.status.mutate(|st| {
                        st.status_line = sonata_runtime::i18n::format_queue_status(lang, &notice);
                    });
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
                self.listen_telemetry.clear();
                self.play_seq = generation.value();
                let queue_len = self.published.queue.queue.len();
                if let Some(prev) = self.published.playback.current_index {
                    if prev != index && prev < queue_len {
                        self.playback_history.push(prev);
                        if self.playback_history.len() > 100 {
                            let excess = self.playback_history.len() - 100;
                            self.playback_history.drain(..excess);
                        }
                    }
                }
                self.playback_position_secs = 0.0;
                let s = sonata_runtime::i18n::strings(self.published.config.language);
                let cfg_skip_silence = self.published.config.skip_silence;
                let was_video = self.published.playback.video_mode;
                self.published.playback.mutate(|p| {
                    p.current_index = Some(index);
                    p.duration_secs = track.duration_secs.unwrap_or(0) as f64;
                    p.loading_track = true;
                    p.paused = true;
                    p.stream_badge = s.badge_resolving.to_string();
                    p.upgrading_quality = false;
                    p.video_loading = false;
                    if p.video_mode {
                        p.video_mode = false;
                        p.skip_silence = cfg_skip_silence;
                    }
                });
                self.music_video_candidate = None;
                self.resolved_music_video = None;
                self.sync_music_video_slice();
                self.audio_stream_badge_backup = None;
                self.published.lyrics.mutate(|l| {
                    l.translated_lyrics = None;
                    l.romanized_lyrics = None;
                });
                if was_video {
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
                self.published.status.mutate(|st| {
                    st.status_line =
                        format!("{}: {} — {}", s.loading_prefix, track.title, track.artist);
                });
                self.record_played_track(track.clone());
                self.start_client_media_for_track(generation.value(), track)
                    .await;
                self.maybe_prefetch_endless_autoplay();
                self.sync_discord_rpc();
                self.persist_playback_session_async();
            }
            SessionEvent::PreparingNextTrack { track, .. } => {
                let s = sonata_runtime::i18n::strings(self.published.config.language);
                self.published.playback.mutate(|p| {
                    p.loading_track = true;
                    p.paused = true;
                    p.stream_badge = s.badge_preparing_next.to_string();
                });
                self.published.status.mutate(|st| {
                    st.status_line = format!("{}: {}", s.caching_next_track, track.title);
                });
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
                self.playback_position_secs = resume_at;
                let video_mode = self.published.playback.video_mode;
                if !video_mode {
                    self.audio_stream_badge_backup = Some(stream.badge.clone());
                }
                let badge = stream.badge;
                self.published.playback.mutate(|p| {
                    p.loading_track = false;
                    p.upgrading_quality = false;
                    p.paused = true;
                    if !video_mode {
                        p.stream_badge = badge;
                    }
                });
                if let Some(track) = self.current_track().filter(|t| t.id == track_id) {
                    let s = sonata_runtime::i18n::strings(self.published.config.language);
                    let status =
                        format!("{}: {} — {}", s.starting_prefix, track.title, track.artist);
                    self.published.status.mutate(|st| st.status_line = status);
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
                let video_mode = self.published.playback.video_mode;
                if !video_mode {
                    self.audio_stream_badge_backup = Some(badge.clone());
                }
                self.published.playback.mutate(|p| {
                    p.loading_track = false;
                    p.paused = false;
                    if !video_mode {
                        p.stream_badge = badge;
                    }
                });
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
                    let s = sonata_runtime::i18n::strings(self.published.config.language);
                    self.published.status.mutate(|st| {
                        st.status_line =
                            format!("{}: {} — {}", s.playing_prefix, track.title, track.artist);
                    });
                    self.listen_telemetry.report_playback_start(
                        &track,
                        self.published.config.personal_only_mode,
                        &self.catalog,
                    );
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
                if self.current_track().is_some_and(|t| t.id != track_id) {
                    return;
                }
                let merged =
                    merge_measured_audio_badge(&self.published.playback.stream_badge, &badge);
                if !self.published.playback.video_mode {
                    self.audio_stream_badge_backup = Some(merged.clone());
                }
                self.published.playback.mutate(|p| p.stream_badge = merged);
            }
            SessionEvent::PausedChanged {
                paused,
                position_secs,
                ..
            } => {
                self.playback_position_secs = position_secs;
                self.published.playback.mutate(|p| p.paused = paused);
                if paused {
                    self.pause_listen_tracking();
                    self.persist_playback_session_async();
                } else {
                    self.resume_listen_tracking();
                }
                self.sync_discord_rpc();
            }
            SessionEvent::Seeked { position_secs, .. } => {
                self.playback_position_secs = position_secs;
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
                self.published
                    .playback
                    .mutate(|p| p.duration_secs = duration_secs);
                let dur_u64 = duration_secs.round() as u64;
                if let Some(cur_idx) = self.published.playback.current_index {
                    let needs_dur_update = self
                        .published
                        .queue
                        .queue
                        .get(cur_idx)
                        .and_then(|t| t.duration_secs)
                        != Some(dur_u64)
                        && self.published.queue.queue.get(cur_idx).is_some_and(|t| {
                            t.duration_secs
                                .is_none_or(|prev| prev.abs_diff(dur_u64) > 3)
                        });
                    if needs_dur_update {
                        self.published.queue.mutate(|q| {
                            if let Some(track) = q.queue.get_mut(cur_idx) {
                                track.duration_secs = Some(dur_u64);
                            }
                        });
                    }
                }
                self.sync_discord_rpc();
                if let Some(lyrics_track) = updated_track {
                    let lyrics_valid = matches!(
                        &self.published.lyrics.lyrics,
                        LyricsState::Synced(lines)
                            if sonata_core::lyrics::synced_lyrics_match_duration(
                                lines,
                                Some(dur_u64),
                            )
                    );
                    if !lyrics_valid {
                        let lyrics_tx = self.int_tx.clone();
                        self.media_loader.spawn_lyrics_fetch(
                            self.play_seq,
                            lyrics_track,
                            self.http.clone(),
                            &self.catalog,
                            self.cache_db.clone(),
                            self.paths.clone(),
                            self.published.config.cache_limit_bytes(),
                            self.resolver.extension_manager(),
                            self.published.config.lyrics_provider_order.clone(),
                            move |play_seq, track_id, lyrics, providers| {
                                let _ = lyrics_tx.send(InternalEvent::LyricsReady {
                                    play_seq,
                                    track_id,
                                    lyrics,
                                    providers,
                                });
                            },
                        );
                    }
                }
            }
            SessionEvent::UpgradeStarted { generation, .. } => {
                if generation.value() == self.play_seq {
                    self.published
                        .playback
                        .mutate(|p| p.upgrading_quality = true);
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
                self.playback_position_secs = resume_at;
                self.audio_stream_badge_backup = Some(stream.badge.clone());
                let badge = stream.badge;
                self.published.playback.mutate(|p| {
                    p.upgrading_quality = false;
                    if !p.video_mode {
                        p.stream_badge = badge.clone();
                    }
                });
                let s = sonata_runtime::i18n::strings(self.published.config.language);
                self.published.status.mutate(|st| {
                    st.status_line = format!("{}: {badge}", s.upgraded_audio_quality);
                });
            }
            SessionEvent::UpgradeUnavailable { generation, .. } => {
                if generation.value() == self.play_seq {
                    self.published
                        .playback
                        .mutate(|p| p.upgrading_quality = false);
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
                self.playback_position_secs = resume_at;
                let badge = stream.badge;
                self.published.playback.mutate(|p| {
                    p.upgrading_quality = false;
                    p.paused = true;
                    p.stream_badge = badge;
                });
                let s = sonata_runtime::i18n::strings(self.published.config.language);
                self.published
                    .status
                    .mutate(|st| st.status_line = s.upgrade_failed_continuing.to_string());
            }
            SessionEvent::RecoveryStarted {
                generation, track, ..
            } => {
                if generation.value() != self.play_seq {
                    return;
                }
                let lang = self.published.config.language;
                let s = sonata_runtime::i18n::strings(lang);
                self.published.playback.mutate(|p| {
                    p.upgrading_quality = false;
                    p.loading_track = true;
                    p.paused = true;
                    p.stream_badge = s.badge_retrying.to_string();
                });
                self.published.status.mutate(|st| {
                    st.status_line =
                        sonata_runtime::i18n::fmt_stream_expired_refreshing(lang, &track.title);
                });
            }
            SessionEvent::TrackEnded { .. } => {
                self.finalize_listen_stats();
            }
            SessionEvent::QueueFinished { .. } => {
                self.finalize_listen_stats();
                if self.published.config.autoplay
                    && !self.published.config.personal_only_mode
                    && self.published.playback.repeat == RepeatMode::Off
                    && !self.published.queue.queue.is_empty()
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
                    let catalog = Arc::clone(&self.catalog);
                    let int_tx = self.int_tx.clone();
                    let s = sonata_runtime::i18n::strings(self.published.config.language);
                    self.published.playback.mutate(|p| {
                        p.loading_track = true;
                        p.paused = true;
                        p.stream_badge = s.badge_radio.to_string();
                    });
                    self.published
                        .status
                        .mutate(|st| st.status_line = s.finding_similar_tracks.to_string());
                    self.media_loader.spawn(async move {
                        let tracks = catalog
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
                    let s = sonata_runtime::i18n::strings(self.published.config.language);
                    self.playback_position_secs = 0.0;
                    self.published.playback.mutate(|p| {
                        p.paused = true;
                        p.loading_track = false;
                        p.stream_badge = s.badge_finished.to_string();
                        p.mixing_state = None;
                    });
                    self.published
                        .status
                        .mutate(|st| st.status_line = s.queue_finished.to_string());
                    self.discord_rpc.try_clear_activity();
                }
            }
            SessionEvent::Stopped { generation } => {
                self.finalize_listen_stats();
                self.listen_telemetry.clear();
                self.play_seq = generation.value();
                self.media_loader.restart_tasks();
                let s = sonata_runtime::i18n::strings(self.published.config.language);
                let cfg_skip_silence = self.published.config.skip_silence;
                self.playback_position_secs = 0.0;
                self.published.playback.mutate(|p| {
                    p.paused = true;
                    p.loading_track = false;
                    p.upgrading_quality = false;
                    p.video_mode = false;
                    p.skip_silence = cfg_skip_silence;
                    p.video_loading = false;
                    p.stream_badge = s.badge_stopped.to_string();
                    p.mixing_state = None;
                });
                self.refresh_bit_transparent_dsp();
                self.music_video_candidate = None;
                self.resolved_music_video = None;
                self.sync_music_video_slice();
                self.audio_stream_badge_backup = None;
                self.published.lyrics.mutate(|l| {
                    l.translated_lyrics = None;
                    l.romanized_lyrics = None;
                    l.lyrics_offset_ms = 0;
                });
                self.listen_telemetry.invalidate_lyrics_export();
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
                let lang = self.published.config.language;
                let s = sonata_runtime::i18n::strings(lang);
                let err_badge = sonata_runtime::i18n::format_error_badge(lang, badge).to_string();
                self.published.playback.mutate(|p| {
                    p.loading_track = false;
                    p.upgrading_quality = false;
                    p.paused = true;
                    p.stream_badge = err_badge;
                });
                let localized = sonata_runtime::i18n::localize_playback_error(lang, &error);
                self.published.status.mutate(|st| {
                    st.status_line = format!("{}: {localized}", s.playback_failed);
                });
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
                self.published.playback.mutate(|p| {
                    p.shuffle = shuffle;
                    p.repeat = repeat;
                    p.volume = volume;
                    p.muted = muted;
                });
            }
            SessionEvent::PlaybackOptionsChanged {
                playback_speed,
                skip_silence,
                video_mode,
                sleep_timer_remaining_secs,
            } => {
                let video_changed = self.published.playback.video_mode != video_mode;
                self.published.playback.mutate(|p| {
                    p.playback_speed = playback_speed;
                    p.skip_silence = skip_silence;
                    p.video_mode = video_mode;
                });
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
                let prev_fallback = self.published.audio.audio_pipeline.device_fallback_active;
                self.published.audio.mutate(|a| {
                    a.audio_devices = devices;
                    a.audio_pipeline.active_device = active_device;
                    a.audio_pipeline.device_fallback_active = fallback_active;
                });
                self.notify_audio_fallback_if_new(prev_fallback);
            }
            SessionEvent::AudioPipelineUpdated(telemetry) => {
                let prev_fallback = self.published.audio.audio_pipeline.device_fallback_active;
                let active_device = telemetry.active_device.clone();
                self.published
                    .audio
                    .mutate(|a| a.audio_pipeline = telemetry);
                self.notify_audio_fallback_if_new(prev_fallback);
                self.maybe_apply_auto_eq_for_device(&active_device).await;
            }
            SessionEvent::MixingStateChanged(state) => {
                self.published.playback.mutate(|p| p.mixing_state = state);
            }
        }
    }

    fn notify_audio_fallback_if_new(&mut self, prev_fallback: bool) {
        if self.published.audio.audio_pipeline.device_fallback_active && !prev_fallback {
            let s = sonata_runtime::i18n::strings(self.published.config.language);
            self.published
                .status
                .mutate(|st| st.status_line = s.output_device_fallback_notice.to_string());
        }
    }

    pub(super) async fn sync_lyrics_offset_for_active_track(&mut self) {
        let track_id = self.current_track().map(|t| t.id.clone());
        let offset = self
            .media_loader
            .load_lyrics_offset_now(
                self.cache_db.as_ref(),
                track_id.as_deref(),
                self.published.playback.video_mode,
            )
            .await;
        if self.published.lyrics.lyrics_offset_ms != offset {
            self.published
                .lyrics
                .mutate(|l| l.lyrics_offset_ms = offset);
        }
        self.listen_telemetry.invalidate_lyrics_export();
    }

    pub(super) fn refresh_lyrics_transforms(&mut self) {
        let Some(track_id) = self.current_track().map(|t| t.id.clone()) else {
            return;
        };
        let translate_lang = (self.published.config.lyrics_translate
            && self.published.lyrics.translated_lyrics.is_none())
        .then(|| self.published.config.language.code().to_string());
        let run_romanize = self.published.config.lyrics_romanize
            && self.published.lyrics.romanized_lyrics.is_none();
        let tx_t = self.int_tx.clone();
        let tx_r = self.int_tx.clone();
        self.media_loader.spawn_lyrics_transforms(
            self.play_seq,
            track_id,
            &self.published.lyrics.lyrics,
            &self.http,
            &self.paths,
            translate_lang,
            run_romanize,
            move |play_seq, track_id, target_lang, lines| {
                let _ = tx_t.send(InternalEvent::LyricsTranslated {
                    play_seq,
                    track_id,
                    target_lang,
                    lines,
                });
            },
            move |play_seq, track_id, lines| {
                let _ = tx_r.send(InternalEvent::LyricsRomanized {
                    play_seq,
                    track_id,
                    lines,
                });
            },
        );
    }

    pub(super) async fn set_video_mode_enabled(&mut self, enabled: bool) {
        if enabled == self.published.playback.video_mode && !self.published.playback.video_loading {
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
            let cfg_skip_silence = self.published.config.skip_silence;
            let backup_badge = self.audio_stream_badge_backup.clone();
            self.playback_position_secs = music_pos;
            self.published.playback.mutate(|p| {
                p.video_mode = false;
                p.video_loading = false;
                p.skip_silence = cfg_skip_silence;
                if let Some(backup) = backup_badge {
                    p.stream_badge = backup;
                }
            });
            self.refresh_bit_transparent_dsp();
            self.sync_lyrics_offset_for_active_track().await;
            let _ = self
                .session
                .send(SessionCommand::SetVideoMode {
                    enabled: false,
                    url: None,
                    headers: Vec::new(),
                    seek_secs: Some(music_pos),
                })
                .await;
            let s = sonata_runtime::i18n::strings(self.published.config.language);
            self.published
                .status
                .mutate(|st| st.status_line = s.switched_to_music_mode.to_string());
            return;
        }

        let Some(track) = self.current_track().cloned() else {
            return;
        };
        let Some(cand) = self.music_video_candidate.clone() else {
            let s = sonata_runtime::i18n::strings(self.published.config.language);
            self.published
                .status
                .mutate(|st| st.status_line = s.video_unavailable.to_string());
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

        self.published.playback.mutate(|p| p.video_loading = true);
        let loading_msg = sonata_runtime::i18n::strings(self.published.config.language)
            .loading_video
            .to_string();
        self.published
            .status
            .mutate(|st| st.status_line = loading_msg);
        let play_seq = self.play_seq;
        let track_id = track.id;
        let video_id = cand.video_id;
        let core_resolver = self.resolver.inner().clone();
        let int_tx = self.int_tx.clone();
        self.media_loader.spawn(async move {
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
                self.sync_music_video_slice();
                self.activate_resolved_music_video(&segments, &resolved)
                    .await;
            }
            Ok(_) => {
                let was_video = self.published.playback.video_mode;
                if was_video {
                    self.published.playback.mutate(|p| p.video_mode = false);
                    self.sync_lyrics_offset_for_active_track().await;
                }
                let s = sonata_runtime::i18n::strings(self.published.config.language);
                self.published
                    .status
                    .mutate(|st| st.status_line = s.video_unavailable.to_string());
            }
            Err(err) => {
                let was_video = self.published.playback.video_mode;
                if was_video {
                    self.published.playback.mutate(|p| p.video_mode = false);
                    self.sync_lyrics_offset_for_active_track().await;
                }
                let unavail =
                    sonata_runtime::i18n::strings(self.published.config.language).video_unavailable;
                self.published
                    .status
                    .mutate(|st| st.status_line = format!("{unavail}: {err}"));
            }
        }
    }

    async fn activate_resolved_music_video(
        &mut self,
        segments: &[MusicVideoSyncSegment],
        resolved: &ResolvedMusicVideo,
    ) {
        let Some(stream) =
            select_video_quality_stream(&resolved.qualities, &self.published.config.video_quality)
        else {
            let was_video = self.published.playback.video_mode;
            if was_video {
                self.published.playback.mutate(|p| p.video_mode = false);
                self.sync_lyrics_offset_for_active_track().await;
            }
            let unavail = sonata_runtime::i18n::strings(self.published.config.language)
                .video_unavailable
                .to_string();
            self.published.status.mutate(|st| st.status_line = unavail);
            return;
        };

        let raw_pos = self.interpolated_position();
        let was_video = self.published.playback.video_mode;
        let seek_secs = if was_video {
            raw_pos
        } else {
            if self.audio_stream_badge_backup.is_none() {
                self.audio_stream_badge_backup = Some(self.published.playback.stream_badge.clone());
            }
            map_music_to_video_secs(raw_pos, segments)
        };
        let q_label = if stream.quality_label.trim().is_empty() {
            format!("{}p", stream.height)
        } else {
            stream.quality_label.clone()
        };
        let s = sonata_runtime::i18n::strings(self.published.config.language);
        let badge = format!("{q_label} · {}", s.badge_video);
        self.playback_position_secs = seek_secs;
        self.published.playback.mutate(|p| {
            p.video_mode = true;
            p.video_loading = false;
            p.skip_silence = false;
            p.stream_badge = badge;
        });
        self.refresh_bit_transparent_dsp();
        if !was_video {
            self.sync_lyrics_offset_for_active_track().await;
        }
        let _ = self
            .session
            .send(SessionCommand::SetVideoMode {
                enabled: true,
                url: Some(stream.video_url.clone()),
                headers: resolved.headers.clone(),
                seek_secs: Some(seek_secs),
            })
            .await;
        self.published.status.mutate(|st| {
            st.status_line = format!("{} ({q_label})", s.video_mode_label);
        });
    }

    pub(super) async fn apply_video_quality(&mut self, quality: String) {
        let normalized = VIDEO_QUALITY_OPTIONS
            .iter()
            .find(|opt| opt.eq_ignore_ascii_case(quality.trim()))
            .copied()
            .unwrap_or("Auto")
            .to_string();
        self.published
            .config
            .mutate(|c| c.video_quality = normalized.clone());
        self.save_config_async();
        if self.published.playback.video_mode {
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
        let label = sonata_runtime::i18n::strings(self.published.config.language).video_quality;
        self.published
            .status
            .mutate(|st| st.status_line = format!("{label}: {normalized}"));
    }

    pub(super) fn listener_preferred_artists(&self) -> Vec<String> {
        rank_listener_preferred_artists(
            &self.published.queue.queue,
            &self.published.history.last_played_tracks,
            &self.published.history.history_tracks,
        )
    }

    pub(super) fn endless_autoplay_seeds(&self) -> Vec<String> {
        select_endless_autoplay_seeds(
            self.catalog.active_provider(),
            &self.published.queue.queue,
            self.published.playback.current_index,
        )
    }

    pub(super) fn endless_autoplay_excludes(&self) -> Vec<String> {
        collect_endless_autoplay_excludes(
            &self.published.queue.queue,
            &self.published.history.last_played_tracks,
            40,
        )
    }

    pub(super) fn maybe_prefetch_endless_autoplay(&mut self) {
        if !self.published.config.autoplay
            || self.published.config.personal_only_mode
            || self.published.playback.repeat != RepeatMode::Off
            || self.published.queue.queue.is_empty()
        {
            return;
        }
        let Some(cur_idx) = self.published.playback.current_index else {
            return;
        };
        if cur_idx + 2 < self.published.queue.queue.len() {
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
        let catalog = Arc::clone(&self.catalog);
        let int_tx = self.int_tx.clone();
        tokio::spawn(async move {
            let tracks = catalog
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
        if self.published.config.personal_only_mode {
            if self.published.playback.motion_cover_path.is_some() {
                self.published
                    .playback
                    .mutate(|p| p.motion_cover_path = None);
            }
            return;
        }
        let Some(track) = self.current_track().cloned() else {
            return;
        };
        let play_seq = self.play_seq;
        let int_tx = self.int_tx.clone();
        self.media_loader.spawn_cover_enrichment(
            play_seq,
            &track,
            false,
            &self.http,
            self.cache_db.clone(),
            &self.paths,
            self.published.config.cache_limit_bytes(),
            move |payload| {
                let _ = int_tx.send(InternalEvent::ArtworkEnhanced {
                    play_seq: payload.play_seq,
                    track_id: payload.track_id,
                    url: payload.url,
                    art_path: payload.art_path,
                    ambient_rgb: payload.ambient_rgb,
                });
            },
        );
        self.start_motion_cover_for_track(play_seq, &track);
    }

    fn start_motion_cover_for_track(&mut self, play_seq: u64, track: &Track) {
        let ready_tx = self.int_tx.clone();
        let missing_tx = self.int_tx.clone();
        self.media_loader.spawn_motion_cover_path(
            play_seq,
            track,
            self.published.config.personal_only_mode,
            self.published.config.motion_covers,
            self.published.config.reduce_motion,
            self.window_visible,
            self.published.playback.motion_cover_path.is_some(),
            &self.http,
            &self.paths,
            move |play_seq, track_id, path| {
                let _ = ready_tx.send(InternalEvent::AnimatedArtworkReady {
                    play_seq,
                    track_id,
                    path,
                });
            },
            move |play_seq, track_id| {
                let _ =
                    missing_tx.send(InternalEvent::AnimatedArtworkMissing { play_seq, track_id });
            },
        );
    }

    /// Catches up UI-deferred music video candidates when the window wakes from tray/taskbar.
    pub(super) fn resume_deferred_media(&mut self) {
        if !self.window_visible {
            return;
        }
        let Some(track) = self.current_track().cloned() else {
            return;
        };
        let play_seq = self.play_seq;
        if self.media_loader.take_deferred_media_if_matching(play_seq) {
            self.spawn_foreground_media_for_track(play_seq, &track);
        }
        if !self.published.playback.loading_track {
            let needs_cover = self.media_loader.cover_started_play_seq() != Some(play_seq);
            let needs_motion = self.media_loader.should_attempt_motion_cover(
                play_seq,
                &track.id,
                self.published.config.personal_only_mode,
                self.published.config.motion_covers,
                self.published.config.reduce_motion,
                self.window_visible,
                self.published.playback.motion_cover_path.is_some(),
            );
            if needs_cover || needs_motion {
                self.start_cover_enrichment();
            }
        }
    }

    fn spawn_foreground_media_for_track(&mut self, play_seq: u64, track: &Track) {
        if !self.window_visible {
            self.media_loader.defer_foreground_media(play_seq);
            return;
        }

        if !self.published.config.personal_only_mode
            && track.is_ytm_native()
            && self
                .catalog
                .is_provider_active(sonata_core::providers::CatalogProvider::YouTubeMusic)
        {
            let mv_ytm = self.ytm.clone();
            let mv_track = track.clone();
            let mv_tx = self.int_tx.clone();
            self.media_loader.spawn(async move {
                let candidate = mv_ytm.resolve_music_video_candidate(&mv_track).await;
                let _ = mv_tx.send(InternalEvent::MusicVideoCandidateReady {
                    play_seq,
                    track_id: mv_track.id,
                    candidate,
                });
            });
        }
    }

    async fn start_client_media_for_track(&mut self, play_seq: u64, track: Track) {
        self.media_loader.restart_for_track();

        let (local_cover, next_art_path) = TrackMediaLoader::resolve_initial_art_paths(
            track.thumbnail_url.as_deref(),
            &self.paths,
        )
        .await;
        self.published.playback.mutate(|p| {
            p.motion_cover_path = None;
            p.art_path = next_art_path;
        });

        // Always resolve lyrics even while hidden/compact so now_playing.json and lyrics.json stay live.
        self.published.lyrics.mutate(|l| {
            l.lyrics = LyricsState::Loading;
            l.lyrics_providers.clear();
            l.active_lyrics_provider_id = None;
        });
        let lyrics_tx = self.int_tx.clone();
        self.media_loader.spawn_lyrics_fetch(
            play_seq,
            track.clone(),
            self.http.clone(),
            &self.catalog,
            self.cache_db.clone(),
            self.paths.clone(),
            self.published.config.cache_limit_bytes(),
            self.resolver.extension_manager(),
            self.published.config.lyrics_provider_order.clone(),
            move |play_seq, track_id, lyrics, providers| {
                let _ = lyrics_tx.send(InternalEvent::LyricsReady {
                    play_seq,
                    track_id,
                    lyrics,
                    providers,
                });
            },
        );

        if let Some(local_path) = local_cover {
            if let Some(raw_url) = track.thumbnail_url.clone() {
                let art_tx = self.int_tx.clone();
                let track_id = track.id.clone();
                self.media_loader.spawn(async move {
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
            let art_limit = self.published.config.cache_limit_bytes();
            let track_id = track.id.clone();
            let server_art_ctx = if track.is_self_hosted() {
                sonata_core::providers::servers::parse_server_item_id(&track.id).and_then(|r| {
                    self.published
                        .servers
                        .server_profiles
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
            self.media_loader.spawn(async move {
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
            self.playback_position_secs
        }
    }

    pub(super) fn tick_playback(&mut self) -> bool {
        if self.published.playback.paused
            || self.published.playback.loading_track
            || self.current_track().is_none()
        {
            return false;
        }
        let next = self.interpolated_position();
        if (next - self.playback_position_secs).abs() >= 0.015 {
            self.playback_position_secs = next;
            true
        } else {
            false
        }
    }

    pub(super) fn sync_discord_rpc(&self) {
        let pos = self.interpolated_position();
        self.listen_telemetry.sync_discord_rpc(
            &self.discord_rpc,
            &self.published.config,
            self.current_track(),
            self.published.playback.paused,
            self.published.playback.loading_track,
            pos,
            Some(self.published.playback.duration_secs),
            self.published.playback.playback_speed,
        );
    }

    pub(super) fn export_now_playing(&mut self) {
        let cur_pos = self.interpolated_position().max(0.0);
        let base_lyric_pos = if self.published.playback.video_mode {
            self.music_video_candidate.as_ref().map_or(cur_pos, |cand| {
                map_video_to_music_secs(cur_pos, &cand.sync_segments)
            })
        } else {
            cur_pos
        };
        let lyric_pos =
            apply_lyric_offset_secs(base_lyric_pos, self.published.lyrics.lyrics_offset_ms);

        let pipeline = &self.published.audio.audio_pipeline;
        let audio_device = if pipeline.active_device.is_empty() {
            sonata_runtime::config::sanitize_audio_device(&self.published.config.audio_device)
        } else {
            pipeline.active_device.clone()
        };
        let audio_telemetry = media::NowPlayingAudioTelemetry {
            audio_device,
            current_ao: pipeline.current_ao.clone(),
            audio_exclusive: pipeline.audio_exclusive,
            bit_transparent_dsp: self.published.playback.bit_transparent_dsp,
            input_sample_rate_hz: pipeline.input_sample_rate_hz,
            output_sample_rate_hz: pipeline.output_sample_rate_hz,
            input_bit_depth: pipeline.input_bit_depth,
            output_bit_depth: pipeline.output_bit_depth,
            resampled: pipeline.resampled,
        };

        let track = self
            .published
            .playback
            .current_index
            .and_then(|idx| self.published.queue.queue.get(idx));
        self.listen_telemetry
            .export_now_playing(NowPlayingExportRequest {
                track,
                loading_track: self.published.playback.loading_track,
                paused: self.published.playback.paused,
                quality: &self.published.playback.stream_badge,
                position_secs: cur_pos,
                duration_secs: self.published.playback.duration_secs,
                lyrics: &self.published.lyrics.lyrics,
                lyric_position_secs: lyric_pos,
                translated_lyrics: self.published.lyrics.translated_lyrics.as_deref(),
                romanized_lyrics: self.published.lyrics.romanized_lyrics.as_deref(),
                lyrics_offset_ms: self.published.lyrics.lyrics_offset_ms,
                art_path: self.published.playback.art_path.as_deref(),
                motion_cover_path: self.published.playback.motion_cover_path.as_deref(),
                ambient_rgb: Some(self.published.playback.ambient_rgb),
                audio_telemetry: Some(audio_telemetry),
            });
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use sonata_core::providers::ProviderSource;
    use sonata_runtime::config::AppConfig;
    use sonata_runtime::media::ExportFingerprint;
    use sonata_runtime::player::ListenTelemetryController;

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
        let info = ListenTelemetryController::discord_track_info(&track, Some(215.0));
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
        let dc = ListenTelemetryController::discord_config_from(&cfg);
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
            liked: false,
            quality: Some("FLAC".to_string()),
            lyric: None,
            lyric_index: None,
            lyric_word_index: None,
            lyrics_state: "Idle".to_string(),
            has_translation: false,
            has_romanization: false,
            lyrics_offset_ms: 0,
            art_path: None,
            motion_art_path: None,
            ambient_rgb: Some([10, 20, 30]),
            pos_secs: 10,
            dur_secs: 180,
            audio: Some(audio_a.clone()),
        };
        let fp_b = ExportFingerprint {
            audio: Some(audio_b),
            ..fp_a.clone()
        };
        assert_ne!(fp_a, fp_b);
        assert_ne!(
            fp_a,
            ExportFingerprint {
                liked: true,
                ..fp_a.clone()
            }
        );
        assert_ne!(
            fp_a,
            ExportFingerprint {
                lyrics_offset_ms: 250,
                ..fp_a.clone()
            }
        );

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
            TrackMediaLoader::resolve_local_cover_path_sync(&file_url),
            Some(file.clone())
        );
        assert_eq!(
            TrackMediaLoader::resolve_local_cover_path_sync(file.to_string_lossy().as_ref()),
            Some(file.clone())
        );
        assert!(
            TrackMediaLoader::resolve_local_cover_path_sync("https://example.com/cover.jpg")
                .is_none()
        );
        assert!(
            TrackMediaLoader::resolve_local_cover_path_sync("file:///nonexistent/path.png")
                .is_none()
        );

        let _ = std::fs::remove_dir_all(&dir);
    }
}
