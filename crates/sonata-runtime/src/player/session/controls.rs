//! Playback transport controls, crossfade ramps, sleep timer fades, and video-mode switching.
//!
//! 1. **Transport & Options**: handles pause, seek, volume/mute, speed, and silence skipping.
//! 2. **Crossfade & Sleep Timer**: implements dual-deck overlapping equal-power crossfade ramps
//!    with single-deck fallback (`0..=12` s, auto-bypassed in Video mode, Exclusive mode,
//!    Repeat-One, and consecutive same-album tracks) and sleep-timer fade-out with restoration.
//! 3. **Video Mode**: switches audio-only and video playback while preserving position and headers.

use super::quality::AudioQualityTracker;
use super::{InternalResult, MixingState, PrecacheNotice, SessionActor, SessionEvent};
use crate::player::mpv::clamp_playback_speed;
use sonata_core::automix::{
    compute_tempo_ramp_ratio, TransitionKind, TransitionPlan, DEFAULT_AUTOMIX_OVERLAP_SECS,
    MAX_AUTOMIX_OVERLAP_SECS,
};
use sonata_core::player::coordinator::{PlaybackCommand, PlaybackCoordinator, PlaybackTransition};
use sonata_core::player::crossfade::{
    compute_equal_power_volumes, equal_power_fade_in, equal_power_fade_out,
    evaluate_crossfade_policy, CrossfadeDecision, MIN_OVERLAP_SECS,
};
use sonata_core::player::PlaybackGeneration;
use sonata_core::providers::hifi::ResolvedStream;
use std::sync::Arc;
use std::time::{Duration, Instant};

/// Smooth volume ramp-down duration before a sleep timer pauses playback.
pub const SLEEP_TIMER_FADE_DURATION: Duration = Duration::from_secs(5);
/// Maximum supported track transition crossfade duration in seconds.
pub const MAX_CROSSFADE_SECS: u8 = sonata_core::player::crossfade::MAX_CROSSFADE_SECS;
const DUAL_OVERLAP_START_WAIT_TIMEOUT: Duration = Duration::from_millis(1500);
const DUAL_CROSSFADE_LOOKAHEAD_SECS: f64 = 20.0;
const DUAL_AUTOMIX_LOOKAHEAD_SECS: f64 = 48.0;

/// Clamps crossfade duration into the supported `[0, 12]` seconds range.
pub fn clamp_crossfade_secs(secs: u8) -> u8 {
    sonata_core::player::crossfade::clamp_crossfade_secs(secs)
}

/// Computes the exit fade-out volume (`0..=base_volume`) as `remaining_secs` approaches `0`.
pub fn compute_crossfade_exit_volume(base_volume: u8, remaining_secs: f64, fade_secs: f64) -> u8 {
    if !remaining_secs.is_finite() || !fade_secs.is_finite() || fade_secs <= 0.0 {
        return base_volume;
    }
    let ratio = (remaining_secs / fade_secs).clamp(0.0, 1.0);
    ((base_volume as f64) * ratio)
        .round()
        .clamp(0.0, base_volume as f64) as u8
}

/// Computes the entry fade-in volume (`0..=base_volume`) as `elapsed_secs` progresses toward `fade_secs`.
pub fn compute_crossfade_entry_volume(base_volume: u8, elapsed_secs: f64, fade_secs: f64) -> u8 {
    if !elapsed_secs.is_finite() || !fade_secs.is_finite() || fade_secs <= 0.0 {
        return base_volume;
    }
    let ratio = (elapsed_secs / fade_secs).clamp(0.0, 1.0);
    ((base_volume as f64) * ratio)
        .round()
        .clamp(0.0, base_volume as f64) as u8
}

#[derive(Debug, Clone)]
pub(super) struct SleepTimerState {
    pub deadline: Instant,
    pub fade_duration: Duration,
    pub pre_fade_volume: Option<u8>,
    pub last_applied_volume: Option<u8>,
}

#[derive(Debug, Clone)]
pub(super) struct CrossfadeEntryState {
    pub started_at: Instant,
    pub duration_secs: f64,
    pub last_applied_volume: Option<u8>,
}

#[derive(Debug, Clone)]
pub(super) struct PreparedCrossfadeNext {
    pub generation: PlaybackGeneration,
    pub next_index: usize,
    pub track_id: String,
    pub stream: Option<ResolvedStream>,
    pub inflight_prepare: bool,
    pub transition_plan: Option<TransitionPlan>,
    pub inflight_automix: bool,
}

#[derive(Debug, Clone)]
pub(super) struct DualOverlapState {
    pub started_at: Instant,
    pub duration_secs: f64,
    pub waiting_for_playback_start: bool,
    pub wait_started_at: Instant,
    pub paused_elapsed_secs: f64,
    pub outgoing_last_vol: Option<u8>,
    pub incoming_last_vol: Option<u8>,
    pub tempo_ramp_start_ratio: f64,
    pub loop_mix_bars: Option<u8>,
    pub out_bpm: Option<f64>,
    pub in_bpm: Option<f64>,
    pub outgoing_title: String,
    pub incoming_title: String,
    pub kind_label: String,
    pub last_emitted_progress: f32,
}

impl DualOverlapState {
    pub(super) fn to_mixing_state(&self, progress: f32, current_tempo_ratio: f64) -> MixingState {
        MixingState {
            active: true,
            kind: self.kind_label.clone(),
            outgoing_title: self.outgoing_title.clone(),
            incoming_title: self.incoming_title.clone(),
            progress: progress.clamp(0.0, 1.0),
            duration_secs: self.duration_secs,
            out_bpm: self.out_bpm,
            in_bpm: self.in_bpm,
            current_tempo_ratio,
            loop_bars: self.loop_mix_bars,
        }
    }
}

impl SessionActor {
    pub(super) fn effective_skip_silence(&self) -> bool {
        self.skip_silence_pref && !self.video_mode && !self.audio_exclusive
    }

    /// Synchronizes software DSP state with the audio driver, non-destructively bypassing
    /// EQ, normalization, skip-silence, and playback speed whenever Exclusive Mode is active.
    pub(super) fn sync_effective_dsp_to_driver(&self) {
        if self.audio_exclusive {
            self.driver
                .set_equalizer(false, [0.0; crate::config::EQ_BAND_COUNT], 0.0);
            self.driver
                .set_normalization_mode(crate::config::NormalizationMode::Off);
            self.driver.set_skip_silence(false);
            self.driver.set_speed(1.0);
        } else {
            self.driver
                .set_equalizer(self.eq_enabled, self.eq_bands_db, self.eq_preamp_db);
            self.driver.set_normalization_mode(self.normalization_mode);
            self.driver.set_skip_silence(self.effective_skip_silence());
            self.driver.set_speed(self.playback_speed);
        }
    }

    pub(super) fn effective_crossfade_secs(&self) -> u8 {
        if self.video_mode || self.audio_exclusive {
            0
        } else if self.crossfade_secs > 0 {
            self.crossfade_secs
        } else if self.automix_enabled {
            DEFAULT_AUTOMIX_OVERLAP_SECS
        } else {
            0
        }
    }

    pub(super) fn evaluate_current_crossfade_policy(&mut self) -> CrossfadeDecision {
        let next_idx = self.playback.peek_next_index();
        let cur_track = self.playback.current_track();
        let next_track = next_idx.and_then(|idx| self.playback.queue.get(idx));
        let configured_secs = if self.crossfade_secs > 0 {
            self.crossfade_secs
        } else if self.automix_enabled {
            DEFAULT_AUTOMIX_OVERLAP_SECS
        } else {
            0
        };
        evaluate_crossfade_policy(
            configured_secs,
            self.video_mode,
            self.audio_exclusive,
            self.playback.repeat,
            self.playback.shuffle,
            self.playback.current_index,
            next_idx,
            cur_track,
            next_track,
            self.playback.duration_secs,
        )
    }

    pub(super) fn sleep_timer_fading(&self) -> bool {
        self.sleep_timer
            .as_ref()
            .is_some_and(|t| t.pre_fade_volume.is_some())
    }

    pub(super) async fn cancel_crossfade(&mut self, restore_volume: bool) {
        let removed_overlap = self.dual_overlap.take();
        let had_dual_overlap = removed_overlap.is_some();
        if let Some(overlap) = removed_overlap {
            if overlap.loop_mix_bars.is_some() {
                self.driver.set_outgoing_ab_loop(None, None);
            }
            self.driver.stop_outgoing();
            self.driver.set_speed(self.playback_speed);
            self.emit(SessionEvent::MixingStateChanged(None)).await;
        }
        let was_fading =
            self.crossfade_exit_active || self.crossfade_entry.is_some() || had_dual_overlap;
        self.crossfade_exit_active = false;
        self.crossfade_pending_entry = false;
        self.crossfade_last_exit_vol = None;
        self.crossfade_entry = None;
        if restore_volume && was_fading && !self.muted && !self.sleep_timer_fading() {
            self.driver.set_volume(self.playback.volume);
        }
    }

    pub(super) fn begin_crossfade_entry_if_pending(&mut self) {
        if !self.crossfade_pending_entry {
            return;
        }
        self.crossfade_pending_entry = false;
        let fade_secs = self.effective_crossfade_secs();
        if fade_secs > 0 && !self.muted && !self.sleep_timer_fading() {
            let entry_duration = (fade_secs as f64).clamp(0.5, 4.0);
            self.crossfade_entry = Some(CrossfadeEntryState {
                started_at: Instant::now(),
                duration_secs: entry_duration,
                last_applied_volume: Some(0),
            });
            self.driver.set_volume(0);
        }
    }

    pub(super) async fn maybe_prepare_crossfade_next(&mut self) {
        if !self.driver.supports_dual_deck()
            || self.dual_overlap.is_some()
            || self.playback.paused
            || self.playback.loading_track
        {
            return;
        }
        let CrossfadeDecision::Apply {
            duration_secs: fade_secs,
        } = self.evaluate_current_crossfade_policy()
        else {
            self.prepared_crossfade_next = None;
            return;
        };
        let remaining = (self.playback.duration_secs - self.interpolated_position()).max(0.0);
        let base_lookahead = if self.automix_enabled {
            DUAL_AUTOMIX_LOOKAHEAD_SECS
        } else {
            DUAL_CROSSFADE_LOOKAHEAD_SECS
        };
        let lookahead_secs = base_lookahead.max(fade_secs + 4.0);
        if remaining > lookahead_secs {
            return;
        }
        let Some(next_index) = self.playback.peek_next_index() else {
            self.prepared_crossfade_next = None;
            return;
        };
        let Some(next_track) = self.playback.queue.get(next_index).cloned() else {
            self.prepared_crossfade_next = None;
            return;
        };

        let already_matching = self.prepared_crossfade_next.as_ref().is_some_and(|p| {
            p.generation == self.generation
                && p.next_index == next_index
                && p.track_id == next_track.id
        });
        if already_matching {
            self.maybe_spawn_automix_plan();
            return;
        }

        if let Err(err) = self.driver.prepare_secondary_deck().await {
            tracing::warn!(
                event = "crossfade_secondary_deck_prepare_failed",
                client = self.config.client_name,
                error = %err,
                "could not prepare secondary deck; falling back to single-deck crossfade"
            );
            return;
        }

        let precached_stream = match self.next_prefetch_task.take() {
            Some((key, mut task)) if key.next_track_id == next_track.id => match task.try_take() {
                Some(Some(stream)) => {
                    self.next_precache.mark_ready(&key);
                    self.emit(SessionEvent::PrecacheUpdated {
                        generation: self.generation,
                        next_track_id: next_track.id.clone(),
                        notice: PrecacheNotice::Ready,
                    })
                    .await;
                    Some(stream)
                }
                Some(None) => {
                    self.next_precache.mark_failed(&key);
                    self.emit(SessionEvent::PrecacheUpdated {
                        generation: self.generation,
                        next_track_id: next_track.id.clone(),
                        notice: PrecacheNotice::Failed,
                    })
                    .await;
                    None
                }
                None => {
                    self.next_prefetch_task = Some((key, task));
                    None
                }
            },
            other => {
                self.next_prefetch_task = other;
                None
            }
        };

        if let Some(stream) = precached_stream {
            self.prepared_crossfade_next = Some(PreparedCrossfadeNext {
                generation: self.generation,
                next_index,
                track_id: next_track.id,
                stream: Some(stream),
                inflight_prepare: false,
                transition_plan: None,
                inflight_automix: false,
            });
            self.maybe_spawn_automix_plan();
            return;
        }

        let generation = self.generation;
        let track_id = next_track.id.clone();
        self.prepared_crossfade_next = Some(PreparedCrossfadeNext {
            generation,
            next_index,
            track_id: track_id.clone(),
            stream: None,
            inflight_prepare: true,
            transition_plan: None,
            inflight_automix: false,
        });

        let source = Arc::clone(&self.source);
        let tx = self.internal_tx.clone();
        self.playback_tasks.spawn(async move {
            let result = source.resolve_fast(next_track).await;
            let _ = tx
                .send(InternalResult::CrossfadeNextPrepared {
                    generation,
                    next_index,
                    track_id,
                    result,
                })
                .await;
        });
    }

    pub(super) fn maybe_spawn_automix_plan(&mut self) {
        if !self.automix_enabled {
            return;
        }
        let Some(service) = self.automix_service.clone() else {
            return;
        };
        let Some(prep) = self.prepared_crossfade_next.as_mut() else {
            return;
        };
        if prep.generation != self.generation
            || prep.inflight_automix
            || prep.transition_plan.is_some()
        {
            return;
        }
        let Some(in_stream) = prep.stream.clone() else {
            return;
        };
        let next_idx = prep.next_index;
        let track_id = prep.track_id.clone();
        let generation = prep.generation;
        let Some(next_track) = self.playback.queue.get(next_idx).cloned() else {
            return;
        };
        if next_track.id != track_id {
            return;
        }
        prep.inflight_automix = true;

        let cur_idx = self.playback.current_index;
        let cur_track = self.playback.current_track().cloned();
        let out_stream = self.playback.active_stream.clone();
        let out_dur = self.playback.duration_secs;
        let crossfade_secs = if self.crossfade_secs > 0 {
            self.crossfade_secs
        } else {
            DEFAULT_AUTOMIX_OVERLAP_SECS
        };
        let video_mode = self.video_mode;
        let audio_exclusive = self.audio_exclusive;
        let repeat = self.playback.repeat;
        let shuffle = self.playback.shuffle;
        let motif_enabled = self.motif_enabled;
        let tx = self.internal_tx.clone();

        self.playback_tasks.spawn(async move {
            let plan = service
                .plan_transition(
                    true,
                    motif_enabled,
                    crossfade_secs,
                    video_mode,
                    audio_exclusive,
                    repeat,
                    shuffle,
                    cur_idx,
                    Some(next_idx),
                    cur_track.as_ref(),
                    Some(&next_track),
                    out_dur,
                    out_stream.as_ref(),
                    Some(&in_stream),
                )
                .await;
            let _ = tx
                .send(InternalResult::AutomixPlanReady {
                    generation,
                    next_index: next_idx,
                    track_id,
                    plan,
                })
                .await;
        });
    }

    pub(super) async fn maybe_trigger_dual_crossfade(&mut self) {
        if !self.driver.supports_dual_deck()
            || self.dual_overlap.is_some()
            || self.playback.paused
            || self.playback.loading_track
            || self.muted
            || self.sleep_timer_fading()
        {
            return;
        }
        let CrossfadeDecision::Apply {
            duration_secs: fade_secs,
        } = self.evaluate_current_crossfade_policy()
        else {
            return;
        };
        let cur_pos = self.interpolated_position();
        let remaining = (self.playback.duration_secs - cur_pos).max(0.0);
        let Some(next_idx) = self.playback.peek_next_index() else {
            return;
        };
        let Some(next_track) = self.playback.queue.get(next_idx).cloned() else {
            return;
        };
        let (stream, transition_plan) = match self.prepared_crossfade_next.as_ref() {
            Some(prep)
                if prep.generation == self.generation
                    && prep.next_index == next_idx
                    && prep.track_id == next_track.id =>
            {
                (prep.stream.clone(), prep.transition_plan.clone())
            }
            _ => return,
        };
        let Some(stream) = stream else {
            return;
        };

        let (
            in_cue_secs,
            overlap_secs,
            kind_label,
            tempo_ramp_start_ratio,
            loop_mix_plan,
            out_bpm,
            in_bpm,
        ) = match transition_plan {
            Some(ref plan) if self.automix_enabled => match plan.kind {
                TransitionKind::Bypass(_) => return,
                TransitionKind::BeatAlignedCrossfade => {
                    if cur_pos < plan.out_cue_secs || remaining <= 0.2 {
                        return;
                    }
                    let overlap = plan
                        .overlap_secs
                        .min(remaining)
                        .clamp(MIN_OVERLAP_SECS.min(remaining), MAX_AUTOMIX_OVERLAP_SECS);
                    (
                        plan.in_cue_secs.max(0.0),
                        overlap,
                        "beat_sync".to_string(),
                        plan.tempo_ramp_start_ratio,
                        None,
                        plan.out_bpm,
                        plan.in_bpm,
                    )
                }
                TransitionKind::LoopMix => {
                    if cur_pos < plan.out_cue_secs || remaining <= 0.2 {
                        return;
                    }
                    let overlap = if plan.loop_mix.is_some() {
                        plan.overlap_secs
                            .clamp(MIN_OVERLAP_SECS, MAX_AUTOMIX_OVERLAP_SECS)
                    } else {
                        plan.overlap_secs
                            .min(remaining)
                            .clamp(MIN_OVERLAP_SECS.min(remaining), MAX_AUTOMIX_OVERLAP_SECS)
                    };
                    (
                        plan.in_cue_secs.max(0.0),
                        overlap,
                        "loop_mix".to_string(),
                        plan.tempo_ramp_start_ratio,
                        plan.loop_mix.clone(),
                        plan.out_bpm,
                        plan.in_bpm,
                    )
                }
                TransitionKind::PlainCrossfadeFallback => {
                    if remaining > fade_secs {
                        return;
                    }
                    (
                        0.0,
                        remaining.clamp(MIN_OVERLAP_SECS, fade_secs),
                        "crossfade".to_string(),
                        1.0,
                        None,
                        None,
                        None,
                    )
                }
            },
            _ => {
                if remaining > fade_secs {
                    return;
                }
                (
                    0.0,
                    remaining.clamp(MIN_OVERLAP_SECS, fade_secs),
                    "crossfade".to_string(),
                    1.0,
                    None,
                    None,
                    None,
                )
            }
        };

        let outgoing_title = self
            .playback
            .current_track()
            .map(|t| t.title.clone())
            .unwrap_or_default();
        let incoming_title = next_track.title.clone();

        if let Err(err) = self
            .driver
            .start_overlap_next_at(&stream, 0, in_cue_secs)
            .await
        {
            tracing::warn!(
                event = "crossfade_dual_overlap_start_failed",
                client = self.config.client_name,
                error = %err,
                "dual-deck overlap start failed; falling back to single-deck crossfade"
            );
            if let Some(prep) = self.prepared_crossfade_next.as_mut() {
                prep.stream = None;
                prep.inflight_prepare = false;
                prep.transition_plan = None;
                prep.inflight_automix = false;
            }
            return;
        }

        if let Some(ref lm) = loop_mix_plan {
            self.driver
                .set_outgoing_ab_loop(Some(lm.loop_start_secs), Some(lm.loop_end_secs));
        }

        let initial_tempo_ratio = if (tempo_ramp_start_ratio - 1.0).abs() >= 1e-4 {
            let ratio = compute_tempo_ramp_ratio(tempo_ramp_start_ratio, 1.0, 0.0);
            self.driver
                .set_active_speed(clamp_playback_speed(self.playback_speed * ratio));
            ratio
        } else {
            1.0
        };

        self.prepared_crossfade_next = None;
        self.crossfade_exit_active = false;
        self.crossfade_pending_entry = false;
        self.crossfade_last_exit_vol = None;
        self.crossfade_entry = None;

        self.playback_tasks.restart();
        if let Some((key, task)) = self.next_prefetch_task.take() {
            task.abort();
            self.emit(SessionEvent::PrecacheUpdated {
                generation: self.generation,
                next_track_id: key.next_track_id,
                notice: PrecacheNotice::Cancelled,
            })
            .await;
        }
        if let Some((_, task)) = self.adopted_prefetch_task.take() {
            task.abort();
        }
        self.next_precache.take();

        self.playback.commit_play(next_idx, true);
        self.playback.set_active_stream(stream.clone());
        self.playback.loading_track = false;
        self.playback.paused = false;
        self.playback.position_secs = in_cue_secs;
        self.playback.duration_secs = next_track.duration_secs.unwrap_or(0) as f64;
        self.playback.stream_badge = stream.badge.clone();
        self.pos_anchor = None;
        self.retried_generation = None;
        self.upgrade_started_generation = None;
        self.upgrading_quality = false;
        self.awaiting_playback_start = true;
        self.preserve_paused_on_restart = false;
        self.pre_video_audio_stream = None;
        self.pending_auto_advance = None;
        self.stream_loaded_at = Some(Instant::now());
        self.play_requested_at = Some(Instant::now());

        let generation = self.generation.advance();
        self.audio_quality = AudioQualityTracker::default();
        self.begin_audio_quality_tracking(generation, &next_track.id, Some(&next_track), &stream);

        let now = Instant::now();
        let overlap_state = DualOverlapState {
            started_at: now,
            duration_secs: overlap_secs,
            waiting_for_playback_start: true,
            wait_started_at: now,
            paused_elapsed_secs: 0.0,
            outgoing_last_vol: Some(self.playback.volume),
            incoming_last_vol: Some(0),
            tempo_ramp_start_ratio,
            loop_mix_bars: loop_mix_plan.as_ref().map(|lm| lm.bar_count),
            out_bpm,
            in_bpm,
            outgoing_title,
            incoming_title,
            kind_label,
            last_emitted_progress: 0.0,
        };
        let initial_mixing = overlap_state.to_mixing_state(0.0, initial_tempo_ratio);
        self.dual_overlap = Some(overlap_state);

        self.publish_progress();
        self.maybe_emit_audio_pipeline().await;
        self.emit(SessionEvent::TrackTransition {
            generation,
            index: next_idx,
            track: next_track.clone(),
            prepared: true,
        })
        .await;
        self.emit(SessionEvent::StreamLoaded {
            generation,
            track_id: next_track.id,
            stream,
            is_retry: false,
            resume_at: in_cue_secs,
        })
        .await;
        self.emit(SessionEvent::MixingStateChanged(Some(initial_mixing)))
            .await;
    }

    pub(super) async fn tick_dual_overlap(&mut self) {
        if self.playback.paused || self.muted || self.sleep_timer_fading() {
            return;
        }
        let Some(overlap) = self.dual_overlap.as_mut() else {
            return;
        };

        if overlap.waiting_for_playback_start {
            if overlap.wait_started_at.elapsed() < DUAL_OVERLAP_START_WAIT_TIMEOUT {
                return;
            }
            overlap.waiting_for_playback_start = false;
            overlap.started_at = Instant::now();
            overlap.paused_elapsed_secs = 0.0;
            self.awaiting_playback_start = false;
            self.pos_anchor = Some((self.playback.position_secs, Instant::now()));
        }

        let elapsed = overlap.paused_elapsed_secs + overlap.started_at.elapsed().as_secs_f64();
        let progress = if overlap.duration_secs > 0.0 {
            (elapsed / overlap.duration_secs).clamp(0.0, 1.0)
        } else {
            1.0
        };

        if progress >= 1.0 {
            let overlap = self
                .dual_overlap
                .take()
                .expect("dual overlap checked above");
            if overlap.loop_mix_bars.is_some() {
                self.driver.set_outgoing_ab_loop(None, None);
            }
            self.driver.stop_outgoing();
            self.driver.set_volume(self.playback.volume);
            self.driver.set_speed(self.playback_speed);
            self.emit(SessionEvent::MixingStateChanged(None)).await;
            return;
        }

        let (out_v, in_v) = compute_equal_power_volumes(self.playback.volume, progress);
        if overlap.outgoing_last_vol != Some(out_v) {
            overlap.outgoing_last_vol = Some(out_v);
            self.driver.set_outgoing_volume(out_v);
        }
        if overlap.incoming_last_vol != Some(in_v) {
            overlap.incoming_last_vol = Some(in_v);
            self.driver.set_volume(in_v);
        }

        let current_tempo_ratio = if (overlap.tempo_ramp_start_ratio - 1.0).abs() >= 1e-4 {
            let ratio = compute_tempo_ramp_ratio(overlap.tempo_ramp_start_ratio, 1.0, progress);
            self.driver
                .set_active_speed(clamp_playback_speed(self.playback_speed * ratio));
            ratio
        } else {
            1.0
        };

        let progress_f32 = progress as f32;
        let mixing_update = if (progress_f32 - overlap.last_emitted_progress).abs() >= 0.05 {
            overlap.last_emitted_progress = progress_f32;
            Some(overlap.to_mixing_state(progress_f32, current_tempo_ratio))
        } else {
            None
        };
        if let Some(state) = mixing_update {
            self.emit(SessionEvent::MixingStateChanged(Some(state)))
                .await;
        }
    }

    pub(super) async fn tick_crossfade(&mut self) {
        if self.dual_overlap.is_some() || self.muted || self.sleep_timer_fading() {
            return;
        }
        if self.playback.paused || self.playback.loading_track {
            return;
        }

        let fade_secs = self.effective_crossfade_secs();
        let base_volume = self.playback.volume;
        if self.crossfade_entry.is_some() && fade_secs == 0 {
            self.cancel_crossfade(true).await;
            return;
        }
        if let Some(entry) = self.crossfade_entry.as_mut() {
            let elapsed = entry.started_at.elapsed().as_secs_f64();
            if elapsed >= entry.duration_secs {
                self.crossfade_entry = None;
                self.driver.set_volume(base_volume);
            } else {
                let progress = (elapsed / entry.duration_secs).clamp(0.0, 1.0);
                let vol = (f64::from(base_volume) * equal_power_fade_in(progress))
                    .round()
                    .clamp(0.0, f64::from(base_volume)) as u8;
                if entry.last_applied_volume != Some(vol) {
                    entry.last_applied_volume = Some(vol);
                    self.driver.set_volume(vol);
                }
            }
            return;
        }

        let CrossfadeDecision::Apply {
            duration_secs: active_fade,
        } = self.evaluate_current_crossfade_policy()
        else {
            if self.crossfade_exit_active {
                self.cancel_crossfade(true).await;
            }
            return;
        };

        let remaining = (self.playback.duration_secs - self.interpolated_position()).max(0.0);
        if self.driver.supports_dual_deck()
            && self
                .prepared_crossfade_next
                .as_ref()
                .is_some_and(|p| p.inflight_prepare || p.stream.is_some())
            && remaining > 1.0
        {
            return;
        }

        if remaining <= active_fade {
            self.crossfade_exit_active = true;
            self.crossfade_pending_entry = true;
            let progress = (1.0 - (remaining / active_fade)).clamp(0.0, 1.0);
            let vol = (f64::from(self.playback.volume) * equal_power_fade_out(progress))
                .round()
                .clamp(0.0, f64::from(self.playback.volume)) as u8;
            if self.crossfade_last_exit_vol != Some(vol) {
                self.crossfade_last_exit_vol = Some(vol);
                self.driver.set_volume(vol);
            }
        } else if self.crossfade_exit_active {
            self.cancel_crossfade(true).await;
        }
    }

    pub(super) fn sleep_timer_remaining_secs(&self) -> Option<u64> {
        self.sleep_timer.as_ref().map(|timer| {
            let rem = timer.deadline.saturating_duration_since(Instant::now());
            rem.as_secs() + u64::from(rem.subsec_nanos() > 0)
        })
    }

    pub(super) async fn emit_mode_changed(&self) {
        self.emit(SessionEvent::ModeChanged {
            shuffle: self.playback.shuffle,
            repeat: self.playback.repeat,
            volume: self.playback.volume,
            muted: self.muted,
        })
        .await;
    }

    pub(super) async fn emit_playback_options_changed(&self) {
        self.emit(SessionEvent::PlaybackOptionsChanged {
            playback_speed: self.playback_speed,
            skip_silence: self.effective_skip_silence(),
            video_mode: self.video_mode,
            sleep_timer_remaining_secs: self.sleep_timer_remaining_secs(),
        })
        .await;
    }

    pub(super) async fn set_volume(&mut self, vol: u8) {
        let clamped = vol.min(100);
        self.muted = false;
        self.playback.volume = clamped;
        self.cancel_crossfade(false).await;
        if let Some(timer) = self.sleep_timer.as_mut() {
            if timer.pre_fade_volume.is_some() {
                timer.pre_fade_volume = Some(clamped);
                timer.last_applied_volume = Some(clamped);
            }
        }
        self.driver.set_volume(clamped);
        self.emit_mode_changed().await;
    }

    pub(super) async fn set_muted(&mut self, muted: bool) {
        self.muted = muted;
        if muted {
            self.cancel_crossfade(false).await;
        }
        let effective = if self.muted { 0 } else { self.playback.volume };
        self.driver.set_volume(effective);
        self.emit_mode_changed().await;
    }

    pub(super) async fn set_playback_speed(&mut self, speed: f64) {
        let clamped = clamp_playback_speed(speed);
        if !self.playback.paused && !self.playback.loading_track {
            let cur = self.interpolated_position();
            self.playback.position_secs = cur;
            self.pos_anchor = Some((cur, Instant::now()));
        }
        self.playback_speed = clamped;
        let effective_speed = if self.audio_exclusive { 1.0 } else { clamped };
        if self.dual_overlap.is_some() {
            self.driver.set_active_speed(effective_speed);
        } else {
            self.driver.set_speed(effective_speed);
        }
        self.emit_playback_options_changed().await;
        self.maybe_emit_audio_pipeline().await;
    }

    pub(super) async fn set_skip_silence(&mut self, enabled: bool) {
        self.skip_silence_pref = enabled;
        let effective = self.effective_skip_silence();
        self.driver.set_skip_silence(effective);
        self.emit_playback_options_changed().await;
        self.maybe_emit_audio_pipeline().await;
    }

    pub(super) async fn set_crossfade(&mut self, secs: u8) {
        self.crossfade_secs = clamp_crossfade_secs(secs);
        if let Some(prep) = self.prepared_crossfade_next.as_mut() {
            prep.transition_plan = None;
            prep.inflight_automix = false;
        }
        if self.effective_crossfade_secs() == 0 {
            self.cancel_crossfade(true).await;
            self.prepared_crossfade_next = None;
            self.driver.teardown_secondary_deck().await;
        } else {
            self.maybe_prepare_crossfade_next().await;
        }
    }

    pub(super) async fn set_automix(&mut self, enabled: bool) {
        self.automix_enabled = enabled;
        if let Some(prep) = self.prepared_crossfade_next.as_mut() {
            prep.transition_plan = None;
            prep.inflight_automix = false;
        }
        if self.effective_crossfade_secs() == 0 {
            self.cancel_crossfade(true).await;
            self.prepared_crossfade_next = None;
            self.driver.teardown_secondary_deck().await;
        } else {
            self.maybe_prepare_crossfade_next().await;
        }
    }

    pub(super) async fn set_sleep_timer(&mut self, seconds: Option<u64>) {
        if let Some(prev) = self.sleep_timer.take() {
            if let Some(orig) = prev.pre_fade_volume {
                self.playback.volume = orig;
                if !self.muted {
                    self.driver.set_volume(orig);
                }
            }
        }
        if let Some(secs) = seconds {
            if secs == 0 {
                if self.crossfade_exit_active || self.dual_overlap.is_some() {
                    self.cancel_crossfade(true).await;
                }
                self.set_paused(true).await;
            } else {
                let total = Duration::from_secs(secs);
                let fade_duration = total.min(SLEEP_TIMER_FADE_DURATION);
                self.sleep_timer = Some(SleepTimerState {
                    deadline: Instant::now() + total,
                    fade_duration,
                    pre_fade_volume: None,
                    last_applied_volume: None,
                });
            }
        }
        self.emit_playback_options_changed().await;
    }

    pub(super) async fn tick_sleep_timer(&mut self) {
        let now = Instant::now();
        let Some((deadline, fade_duration)) = self
            .sleep_timer
            .as_ref()
            .map(|timer| (timer.deadline, timer.fade_duration))
        else {
            return;
        };
        if now >= deadline {
            let timer = self.sleep_timer.take().expect("sleep timer checked above");
            let restore_vol = timer.pre_fade_volume.unwrap_or(self.playback.volume);
            if self.dual_overlap.is_some()
                || self.crossfade_exit_active
                || self.crossfade_entry.is_some()
            {
                self.cancel_crossfade(false).await;
            }
            self.set_paused(true).await;
            self.playback.volume = restore_vol;
            if !self.muted {
                self.driver.set_volume(restore_vol);
            }
            self.emit_playback_options_changed().await;
            return;
        }
        let remaining = deadline.saturating_duration_since(now);
        if remaining <= fade_duration && !fade_duration.is_zero() {
            if self.dual_overlap.is_some()
                || self.crossfade_exit_active
                || self.crossfade_entry.is_some()
            {
                self.cancel_crossfade(false).await;
            }
            let Some(timer) = self.sleep_timer.as_mut() else {
                return;
            };
            if timer.pre_fade_volume.is_none() {
                timer.pre_fade_volume = Some(self.playback.volume);
            }
            let base_vol = timer.pre_fade_volume.unwrap_or(self.playback.volume);
            let ratio = (remaining.as_secs_f64() / fade_duration.as_secs_f64()).clamp(0.0, 1.0);
            let faded = ((base_vol as f64) * ratio)
                .round()
                .clamp(0.0, base_vol as f64) as u8;
            if !self.muted && timer.last_applied_volume != Some(faded) {
                timer.last_applied_volume = Some(faded);
                self.driver.set_volume(faded);
            }
        }
    }

    pub(super) async fn set_video_mode(
        &mut self,
        enabled: bool,
        url: Option<String>,
        headers: Vec<(String, String)>,
        seek_secs: Option<f64>,
    ) {
        self.video_mode = enabled;
        self.playback_tasks.restart();
        self.upgrading_quality = false;
        if enabled {
            self.cancel_crossfade(true).await;
            self.prepared_crossfade_next = None;
            self.driver.teardown_secondary_deck().await;
            if self.pre_video_audio_stream.is_none() {
                self.pre_video_audio_stream = self.playback.active_stream.clone();
            }
        }
        self.driver.set_skip_silence(self.effective_skip_silence());

        let (target_url, target_headers) = match url {
            Some(u) if !u.is_empty() => {
                let hdrs = if headers.is_empty() {
                    self.playback
                        .active_stream
                        .as_ref()
                        .map(|s| s.headers.clone())
                        .unwrap_or_default()
                } else {
                    headers
                };
                if !enabled {
                    self.pre_video_audio_stream = None;
                }
                self.playback.active_stream = Some(sonata_core::providers::hifi::ResolvedStream {
                    url: u.clone(),
                    badge: self.playback.stream_badge.clone(),
                    headers: hdrs.clone(),
                });
                (Some(u), hdrs)
            }
            _ => {
                let restored = if !enabled {
                    self.pre_video_audio_stream.take().inspect(|audio| {
                        self.playback.active_stream = Some(audio.clone());
                    })
                } else {
                    None
                };
                let active = restored.as_ref().or(self.playback.active_stream.as_ref());
                match active {
                    Some(active) => {
                        let hdrs = if headers.is_empty() {
                            active.headers.clone()
                        } else {
                            headers
                        };
                        (Some(active.url.clone()), hdrs)
                    }
                    None => (None, headers),
                }
            }
        };
        let effective_seek = seek_secs.or_else(|| {
            self.playback
                .current_track()
                .map(|_| self.interpolated_position())
        });

        let was_paused = self.playback.paused;
        if target_url.is_some() {
            if let Some(pos) = effective_seek {
                self.playback.position_secs = pos.max(0.0);
            }
            self.pos_anchor = None;
            self.awaiting_playback_start = !was_paused;
            self.preserve_paused_on_restart = was_paused;
            self.stream_loaded_at = Some(Instant::now());
        }

        if let Err(err) = self
            .driver
            .set_video_mode(enabled, target_url.clone(), target_headers, effective_seek)
            .await
        {
            self.awaiting_playback_start = false;
            self.preserve_paused_on_restart = false;
            tracing::warn!(
                event = "video_mode_switch_failed",
                client = self.config.client_name,
                enabled,
                error = %err,
                "failed to switch video mode"
            );
            self.emit(SessionEvent::PlaybackError {
                generation: self.generation,
                track_id: self.playback.current_track().map(|t| t.id.clone()),
                error: err,
                badge: super::PlaybackErrorBadge::Error,
            })
            .await;
        } else if target_url.is_some() && was_paused {
            self.driver.set_paused(true);
        }
        self.publish_progress();
        self.emit_playback_options_changed().await;
    }

    pub(super) async fn set_paused(&mut self, paused: bool) {
        if paused == self.playback.paused {
            return;
        }
        self.preserve_paused_on_restart = false;
        if !paused && self.playback.active_stream.is_none() && !self.playback.loading_track {
            if let Some(idx) = self.playback.current_index {
                if idx < self.playback.queue.len() {
                    self.play_index_with_stream(idx, false, None).await;
                    return;
                }
            }
        }
        if paused {
            self.playback.position_secs = self.interpolated_position();
            self.pos_anchor = None;
            if let Some(overlap) = self.dual_overlap.as_mut() {
                if !overlap.waiting_for_playback_start {
                    overlap.paused_elapsed_secs += overlap.started_at.elapsed().as_secs_f64();
                }
                self.driver.set_outgoing_paused(true);
            }
        } else {
            if !self.playback.loading_track && self.playback.current_track().is_some() {
                self.pos_anchor = Some((self.playback.position_secs, Instant::now()));
            }
            if let Some(overlap) = self.dual_overlap.as_mut() {
                overlap.started_at = Instant::now();
                overlap.wait_started_at = Instant::now();
                self.driver.set_outgoing_paused(false);
            }
        }
        PlaybackCoordinator::apply(&mut self.playback, PlaybackCommand::Pause(paused));
        self.driver.set_paused(paused);
        self.publish_progress();
        self.emit(SessionEvent::PausedChanged {
            generation: self.generation,
            paused,
            position_secs: self.playback.position_secs,
        })
        .await;
    }

    pub(super) async fn seek_absolute(&mut self, secs: f64) {
        if !secs.is_finite() {
            return;
        }
        let Some(PlaybackTransition::Seeked(clamped)) =
            PlaybackCoordinator::apply(&mut self.playback, PlaybackCommand::Seek(secs))
        else {
            return;
        };
        if self.playback.active_stream.is_none() && !self.playback.loading_track {
            self.pending_restore_position_secs = self
                .playback
                .current_track()
                .and_then(|track| (clamped >= 0.05).then(|| (track.id.clone(), clamped)));
        }
        if !self.playback.paused && !self.playback.loading_track {
            self.pos_anchor = Some((clamped, Instant::now()));
        } else {
            self.pos_anchor = None;
        }
        if self.dual_overlap.is_some() {
            self.cancel_crossfade(true).await;
        } else if self.crossfade_exit_active {
            let remaining = (self.playback.duration_secs - clamped).max(0.0);
            match self.evaluate_current_crossfade_policy() {
                CrossfadeDecision::Apply { duration_secs } if remaining <= duration_secs => {}
                _ => self.cancel_crossfade(true).await,
            }
        }
        self.driver.seek_absolute(clamped);
        self.publish_progress();
        self.emit(SessionEvent::Seeked {
            generation: self.generation,
            position_secs: clamped,
        })
        .await;
        self.maybe_precache_next().await;
        self.maybe_prepare_crossfade_next().await;
    }
}
