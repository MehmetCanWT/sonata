//! Beat-aligned, vocal-clash-aware Automix transition planning.
//!
//! 1. **Policy Delegation**: Honors every `CrossfadeBypassReason` from `crate::player::crossfade`
//!    (`Disabled`, `VideoMode`, `ExclusiveMode`, `RepeatOne`, `ConsecutiveSameAlbum`,
//!    `TrackTooShort`, `NoNextTrack`) before planning any transition.
//! 2. **Graceful Fallback**: Falls back to `PlainCrossfadeFallback` when Automix is disabled or
//!    either track lacks valid beat/BPM analysis.
//! 3. **Cue & Tempo Selection**: Selects vocal-clear outgoing/incoming downbeat cues, bar-aligned
//!    overlap durations clamped to `2.0..=12.0s`, and octave-folded tempo ratios clamped to
//!    `0.92..=1.08`.

use super::dsp::VOCAL_ACTIVITY_HOP_SECS;
use super::loopmix::{plan_instrumental_loopmix, LoopMixPlan};
use super::TrackAnalysis;
use crate::player::{
    evaluate_crossfade_policy, CrossfadeBypassReason, CrossfadeDecision, RepeatMode,
};
use crate::providers::Track;
use serde::{Deserialize, Serialize};

/// Default target overlap duration (in seconds) when Automix is enabled standalone.
pub const DEFAULT_AUTOMIX_OVERLAP_SECS: u8 = 8;
/// Minimum bar-aligned Automix overlap duration in seconds.
pub const MIN_AUTOMIX_OVERLAP_SECS: f64 = 2.0;
/// Maximum bar-aligned Automix overlap duration in seconds.
pub const MAX_AUTOMIX_OVERLAP_SECS: f64 = 12.0;
/// Minimum allowed incoming playback tempo ratio for beat matching.
pub const MIN_TEMPO_RATIO: f64 = 0.92;
/// Maximum allowed incoming playback tempo ratio for beat matching.
pub const MAX_TEMPO_RATIO: f64 = 1.08;
/// Vocal activity ratio above which a segment is considered vocally active.
pub const VOCAL_CLASH_THRESHOLD: f32 = 0.35;

mod bypass_reason_serde {
    use crate::player::CrossfadeBypassReason;
    use serde::{Deserialize, Deserializer, Serializer};

    pub(super) fn serialize<S>(
        reason: &CrossfadeBypassReason,
        serializer: S,
    ) -> Result<S::Ok, S::Error>
    where
        S: Serializer,
    {
        let tag = match reason {
            CrossfadeBypassReason::Disabled => "disabled",
            CrossfadeBypassReason::VideoMode => "video_mode",
            CrossfadeBypassReason::ExclusiveMode => "exclusive_mode",
            CrossfadeBypassReason::RepeatOne => "repeat_one",
            CrossfadeBypassReason::ConsecutiveSameAlbum => "consecutive_same_album",
            CrossfadeBypassReason::TrackTooShort => "track_too_short",
            CrossfadeBypassReason::NoNextTrack => "no_next_track",
        };
        serializer.serialize_str(tag)
    }

    pub(super) fn deserialize<'de, D>(deserializer: D) -> Result<CrossfadeBypassReason, D::Error>
    where
        D: Deserializer<'de>,
    {
        let raw = String::deserialize(deserializer)?;
        match raw.as_str() {
            "disabled" => Ok(CrossfadeBypassReason::Disabled),
            "video_mode" => Ok(CrossfadeBypassReason::VideoMode),
            "exclusive_mode" => Ok(CrossfadeBypassReason::ExclusiveMode),
            "repeat_one" => Ok(CrossfadeBypassReason::RepeatOne),
            "consecutive_same_album" => Ok(CrossfadeBypassReason::ConsecutiveSameAlbum),
            "track_too_short" => Ok(CrossfadeBypassReason::TrackTooShort),
            "no_next_track" => Ok(CrossfadeBypassReason::NoNextTrack),
            other => Err(serde::de::Error::custom(format!(
                "unknown CrossfadeBypassReason: {other}"
            ))),
        }
    }
}

/// Strategy chosen by `TransitionPlanner` for an upcoming track transition.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum TransitionKind {
    BeatAlignedCrossfade,
    LoopMix,
    PlainCrossfadeFallback,
    Bypass(#[serde(with = "bypass_reason_serde")] CrossfadeBypassReason),
}

fn default_tempo_ratio() -> f64 {
    1.0
}

/// Concrete playback cue, overlap, and tempo-matching plan for a track transition.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct TransitionPlan {
    pub kind: TransitionKind,
    pub out_cue_secs: f64,
    pub in_cue_secs: f64,
    pub overlap_secs: f64,
    pub tempo_ratio: f64,
    pub vocal_clash_avoided: bool,
    pub out_bpm: Option<f64>,
    pub in_bpm: Option<f64>,
    #[serde(default)]
    pub loop_mix: Option<LoopMixPlan>,
    #[serde(default = "default_tempo_ratio")]
    pub tempo_ramp_start_ratio: f64,
    #[serde(default)]
    pub out_camelot_key: Option<String>,
    #[serde(default)]
    pub in_camelot_key: Option<String>,
    #[serde(default)]
    pub harmonic_compatible: Option<bool>,
    pub reason: String,
}

/// Inputs required by `TransitionPlanner::plan`.
#[derive(Debug, Clone)]
pub struct TransitionPlannerInput<'a> {
    pub automix_enabled: bool,
    pub configured_crossfade_secs: u8,
    pub video_mode: bool,
    pub audio_exclusive: bool,
    pub repeat: RepeatMode,
    pub shuffle: bool,
    pub current_index: Option<usize>,
    pub next_index: Option<usize>,
    pub current_track: Option<&'a Track>,
    pub next_track: Option<&'a Track>,
    pub outgoing_duration_secs: f64,
    pub incoming_duration_secs: Option<f64>,
    pub outgoing_analysis: Option<&'a TrackAnalysis>,
    pub incoming_analysis: Option<&'a TrackAnalysis>,
}

/// Stateless Automix transition planner.
pub struct TransitionPlanner;

impl TransitionPlanner {
    /// Plans the optimal transition between the outgoing and incoming tracks while honoring
    /// all `CrossfadePolicy` bypass rules and falling back cleanly to plain crossfade.
    pub fn plan(input: &TransitionPlannerInput<'_>) -> TransitionPlan {
        let out_bpm = input.outgoing_analysis.and_then(|a| a.bpm);
        let in_bpm = input.incoming_analysis.and_then(|a| a.bpm);
        let safe_out_dur = if input.outgoing_duration_secs.is_finite() {
            input.outgoing_duration_secs.max(0.0)
        } else {
            0.0
        };

        let effective_crossfade_secs =
            if input.automix_enabled && input.configured_crossfade_secs == 0 {
                DEFAULT_AUTOMIX_OVERLAP_SECS
            } else {
                input.configured_crossfade_secs
            };

        let policy_decision = evaluate_crossfade_policy(
            effective_crossfade_secs,
            input.video_mode,
            input.audio_exclusive,
            input.repeat,
            input.shuffle,
            input.current_index,
            input.next_index,
            input.current_track,
            input.next_track,
            input.outgoing_duration_secs,
        );

        let plain_overlap = match policy_decision {
            CrossfadeDecision::Bypass(reason) => {
                return TransitionPlan {
                    kind: TransitionKind::Bypass(reason),
                    out_cue_secs: safe_out_dur,
                    in_cue_secs: 0.0,
                    overlap_secs: 0.0,
                    tempo_ratio: 1.0,
                    vocal_clash_avoided: false,
                    out_bpm,
                    in_bpm,
                    loop_mix: None,
                    tempo_ramp_start_ratio: 1.0,
                    out_camelot_key: input.outgoing_analysis.and_then(|a| a.camelot_key.clone()),
                    in_camelot_key: input.incoming_analysis.and_then(|a| a.camelot_key.clone()),
                    harmonic_compatible: None,
                    reason: bypass_reason_key(reason).to_string(),
                };
            }
            CrossfadeDecision::Apply { duration_secs } => duration_secs,
        };

        if !input.automix_enabled {
            return plain_fallback(
                safe_out_dur,
                plain_overlap,
                out_bpm,
                in_bpm,
                "automix_disabled",
            );
        }

        let (Some(out_ana), Some(in_ana)) = (input.outgoing_analysis, input.incoming_analysis)
        else {
            return plain_fallback(
                safe_out_dur,
                plain_overlap,
                out_bpm,
                in_bpm,
                "missing_track_analysis",
            );
        };

        let (Some(obpm), Some(ibpm)) = (
            out_ana.bpm.filter(|b| b.is_finite() && *b > 0.0),
            in_ana.bpm.filter(|b| b.is_finite() && *b > 0.0),
        ) else {
            return plain_fallback(
                safe_out_dur,
                plain_overlap,
                out_bpm,
                in_bpm,
                "missing_track_bpm",
            );
        };

        if out_ana.beats.len() < 2 || in_ana.beats.len() < 2 {
            return plain_fallback(
                safe_out_dur,
                plain_overlap,
                Some(obpm),
                Some(ibpm),
                "insufficient_beats",
            );
        }

        let out_dur = if safe_out_dur > 0.0 {
            safe_out_dur
        } else {
            out_ana.duration_secs.max(0.0)
        };
        let in_dur = input
            .incoming_duration_secs
            .filter(|d| d.is_finite() && *d > 0.0)
            .unwrap_or(in_ana.duration_secs.max(0.0));

        let Some(overlap_secs) = compute_bar_aligned_overlap(obpm, plain_overlap, out_dur, in_dur)
        else {
            return plain_fallback(
                out_dur,
                plain_overlap,
                Some(obpm),
                Some(ibpm),
                "track_too_short_for_bar_alignment",
            );
        };

        let tempo_ratio = compute_octave_folded_tempo_ratio(obpm, ibpm);
        let tempo_ramp_start_ratio = tempo_ratio;

        let out_candidates = collect_outgoing_cues(out_ana, out_dur, overlap_secs);
        let in_candidates = collect_incoming_cues(in_ana, in_dur, overlap_secs);

        let mut best_in_score: Option<(u8, f64, usize, f64)> = None;
        for &(in_cue, in_is_downbeat) in &in_candidates {
            let in_vocal =
                window_peak_vocal_activity(&in_ana.vocal_activity, in_cue, in_cue + overlap_secs);
            let in_active = u8::from(in_vocal >= VOCAL_CLASH_THRESHOLD);
            let in_cost = f64::from(in_vocal) + (in_cue * 0.02);
            let in_ndb = usize::from(!in_is_downbeat);
            let replace = match best_in_score {
                None => true,
                Some((b_act, b_cost, b_ndb, _)) => {
                    (in_active, in_cost, in_ndb) < (b_act, b_cost, b_ndb)
                }
            };
            if replace {
                best_in_score = Some((in_active, in_cost, in_ndb, in_cue));
            }
        }
        let best_loop_in_cue = best_in_score.map(|(_, _, _, cue)| cue).unwrap_or(0.0);

        let mut best_score: Option<(u8, f64, usize, f64, f64, bool, bool)> = None;
        for &(out_cue, out_is_downbeat) in &out_candidates {
            let out_vocal = window_peak_vocal_activity(
                &out_ana.vocal_activity,
                out_cue,
                out_cue + overlap_secs,
            );
            let out_active = out_vocal >= VOCAL_CLASH_THRESHOLD;

            for &(in_cue, in_is_downbeat) in &in_candidates {
                let in_vocal = window_peak_vocal_activity(
                    &in_ana.vocal_activity,
                    in_cue,
                    in_cue + overlap_secs,
                );
                let in_active = in_vocal >= VOCAL_CLASH_THRESHOLD;

                let has_clash = out_active && in_active;
                let clash_rank = u8::from(has_clash);
                let non_downbeat_penalty =
                    usize::from(!out_is_downbeat) + usize::from(!in_is_downbeat);

                // Prefer vocal-free overlaps, then minimal combined vocal activity, then downbeats,
                // then outgoing cues near `outro_start` (or track tail) and incoming cues near 0.0.
                let out_target = out_ana
                    .outro_start_secs
                    .unwrap_or((out_dur - overlap_secs).max(0.0))
                    .min((out_dur - overlap_secs).max(0.0));
                let distance_penalty = ((out_cue - out_target).abs() * 0.01) + (in_cue * 0.02);
                let vocal_cost = f64::from(out_vocal + in_vocal) + distance_penalty;

                let replace = match best_score {
                    None => true,
                    Some((b_clash, b_cost, b_ndb, _, _, _, _)) => {
                        (clash_rank, vocal_cost, non_downbeat_penalty) < (b_clash, b_cost, b_ndb)
                    }
                };
                if replace {
                    best_score = Some((
                        clash_rank,
                        vocal_cost,
                        non_downbeat_penalty,
                        out_cue,
                        in_cue,
                        !has_clash,
                        out_active,
                    ));
                }
            }
        }

        let (_, _, _, out_cue_secs, in_cue_secs, vocal_clash_avoided, out_cue_has_vocals) =
            best_score.unwrap_or((
                0,
                0.0,
                0,
                (out_dur - overlap_secs).max(0.0),
                0.0,
                true,
                false,
            ));

        let out_camelot_key = out_ana.camelot_key.clone();
        let in_camelot_key = in_ana.camelot_key.clone();
        let harmonic_score = match (out_camelot_key.as_deref(), in_camelot_key.as_deref()) {
            (Some(a), Some(b)) => Some(super::dsp::camelot_compatibility_score(a, b)),
            _ => None,
        };
        let harmonic_compatible = harmonic_score.map(|s| s >= 0.9);

        if out_cue_has_vocals {
            if let Some(lm) = plan_instrumental_loopmix(out_ana, overlap_secs, out_dur) {
                return TransitionPlan {
                    kind: TransitionKind::LoopMix,
                    out_cue_secs: lm.loop_start_secs,
                    in_cue_secs: best_loop_in_cue,
                    overlap_secs,
                    tempo_ratio,
                    vocal_clash_avoided: true,
                    out_bpm: Some(obpm),
                    in_bpm: Some(ibpm),
                    loop_mix: Some(lm),
                    tempo_ramp_start_ratio,
                    out_camelot_key,
                    in_camelot_key,
                    harmonic_compatible,
                    reason: "loop_mix_instrumental_outro".to_string(),
                };
            }
        }

        let reason = if vocal_clash_avoided && harmonic_compatible == Some(true) {
            "beat_aligned_harmonic_vocal_clear"
        } else if vocal_clash_avoided {
            "beat_aligned_vocal_clear"
        } else {
            "beat_aligned_best_effort"
        };

        TransitionPlan {
            kind: TransitionKind::BeatAlignedCrossfade,
            out_cue_secs,
            in_cue_secs,
            overlap_secs,
            tempo_ratio,
            vocal_clash_avoided,
            out_bpm: Some(obpm),
            in_bpm: Some(ibpm),
            loop_mix: None,
            tempo_ramp_start_ratio,
            out_camelot_key,
            in_camelot_key,
            harmonic_compatible,
            reason: reason.to_string(),
        }
    }
}

fn plain_fallback(
    out_dur: f64,
    plain_overlap: f64,
    out_bpm: Option<f64>,
    in_bpm: Option<f64>,
    reason: &str,
) -> TransitionPlan {
    let overlap_secs = plain_overlap.min(out_dur).max(0.0);
    TransitionPlan {
        kind: TransitionKind::PlainCrossfadeFallback,
        out_cue_secs: (out_dur - overlap_secs).max(0.0),
        in_cue_secs: 0.0,
        overlap_secs,
        tempo_ratio: 1.0,
        vocal_clash_avoided: false,
        out_bpm,
        in_bpm,
        loop_mix: None,
        tempo_ramp_start_ratio: 1.0,
        out_camelot_key: None,
        in_camelot_key: None,
        harmonic_compatible: None,
        reason: reason.to_string(),
    }
}

fn bypass_reason_key(reason: CrossfadeBypassReason) -> &'static str {
    match reason {
        CrossfadeBypassReason::Disabled => "bypass_disabled",
        CrossfadeBypassReason::VideoMode => "bypass_video_mode",
        CrossfadeBypassReason::ExclusiveMode => "bypass_exclusive_mode",
        CrossfadeBypassReason::RepeatOne => "bypass_repeat_one",
        CrossfadeBypassReason::ConsecutiveSameAlbum => "bypass_consecutive_same_album",
        CrossfadeBypassReason::TrackTooShort => "bypass_track_too_short",
        CrossfadeBypassReason::NoNextTrack => "bypass_no_next_track",
    }
}

/// Computes an octave-folded tempo ratio (`out_bpm / folded_in_bpm`) clamped to `0.92..=1.08`.
pub fn compute_octave_folded_tempo_ratio(out_bpm: f64, in_bpm: f64) -> f64 {
    if !out_bpm.is_finite() || !in_bpm.is_finite() || out_bpm <= 0.0 || in_bpm <= 0.0 {
        return 1.0;
    }
    let mut best_folded = in_bpm;
    let mut best_diff = (out_bpm - in_bpm).abs();
    for factor in [0.25, 0.5, 2.0, 4.0] {
        let candidate = in_bpm * factor;
        let diff = (out_bpm - candidate).abs();
        if diff < best_diff {
            best_diff = diff;
            best_folded = candidate;
        }
    }
    (out_bpm / best_folded).clamp(MIN_TEMPO_RATIO, MAX_TEMPO_RATIO)
}

fn compute_bar_aligned_overlap(
    out_bpm: f64,
    target_overlap: f64,
    out_dur: f64,
    in_dur: f64,
) -> Option<f64> {
    let max_feasible = (out_dur * 0.4)
        .min(in_dur * 0.4)
        .min(MAX_AUTOMIX_OVERLAP_SECS);
    if max_feasible < MIN_AUTOMIX_OVERLAP_SECS {
        return None;
    }
    let target = target_overlap.clamp(MIN_AUTOMIX_OVERLAP_SECS, max_feasible);
    let beat_secs = 60.0 / out_bpm;
    let bar_secs = 4.0 * beat_secs;

    let mut candidates: Vec<f64> = Vec::new();
    for bars in 1..=16 {
        let dur = (bars as f64) * bar_secs;
        if (MIN_AUTOMIX_OVERLAP_SECS..=max_feasible).contains(&dur) {
            candidates.push(dur);
        }
    }
    if candidates.is_empty() {
        for half_bars in 1..=32 {
            let dur = (half_bars as f64) * 2.0 * beat_secs;
            if (MIN_AUTOMIX_OVERLAP_SECS..=max_feasible).contains(&dur) {
                candidates.push(dur);
            }
        }
    }

    candidates
        .into_iter()
        .min_by(|a, b| (a - target).abs().total_cmp(&(b - target).abs()))
        .or(Some(target))
}

fn collect_outgoing_cues(ana: &TrackAnalysis, out_dur: f64, overlap_secs: f64) -> Vec<(f64, bool)> {
    let max_cue = (out_dur - overlap_secs).max(0.0);
    let min_cue = (out_dur * 0.55).min(max_cue);
    let mut cues: Vec<(f64, bool)> = ana
        .downbeats
        .iter()
        .copied()
        .filter(|&t| t.is_finite() && t >= min_cue && t <= max_cue)
        .map(|t| (t, true))
        .collect();
    if cues.is_empty() {
        cues = ana
            .beats
            .iter()
            .copied()
            .filter(|&t| t.is_finite() && t >= min_cue && t <= max_cue)
            .map(|t| (t, false))
            .collect();
    }
    if cues.is_empty() {
        cues.push((max_cue, false));
    }
    cues
}

fn collect_incoming_cues(ana: &TrackAnalysis, in_dur: f64, overlap_secs: f64) -> Vec<(f64, bool)> {
    let max_possible = (in_dur - overlap_secs).max(0.0);
    let intro_cap = ana
        .intro_end_secs
        .filter(|v| v.is_finite())
        .unwrap_or(in_dur * 0.25)
        .clamp(4.0, 30.0)
        .min(max_possible);

    let mut cues: Vec<(f64, bool)> = ana
        .downbeats
        .iter()
        .copied()
        .filter(|&t| t.is_finite() && t >= 0.0 && t <= intro_cap)
        .map(|t| (t, true))
        .collect();
    if cues.is_empty() {
        cues = ana
            .beats
            .iter()
            .copied()
            .filter(|&t| t.is_finite() && t >= 0.0 && t <= intro_cap)
            .map(|t| (t, false))
            .collect();
    }
    if cues.is_empty() || cues[0].0 > 0.25 {
        cues.push((0.0, false));
    }
    cues
}

fn window_peak_vocal_activity(vocal_activity: &[f32], start_secs: f64, end_secs: f64) -> f32 {
    if vocal_activity.is_empty() || end_secs <= start_secs {
        return 0.0;
    }
    let lo = (start_secs.max(0.0) / VOCAL_ACTIVITY_HOP_SECS).floor() as usize;
    let hi =
        ((end_secs.max(0.0) / VOCAL_ACTIVITY_HOP_SECS).ceil() as usize).min(vocal_activity.len());
    if lo >= hi {
        return vocal_activity
            .get(lo.min(vocal_activity.len() - 1))
            .copied()
            .unwrap_or(0.0);
    }
    vocal_activity[lo..hi]
        .iter()
        .copied()
        .filter(|v| v.is_finite())
        .fold(0.0f32, f32::max)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::automix::AUTOMIX_ANALYSIS_VERSION;
    use crate::providers::ProviderSource;

    fn test_track(id: &str, album: &str) -> Track {
        Track {
            id: id.into(),
            title: format!("Track {id}"),
            artist: "Test Artist".into(),
            album: album.into(),
            duration_secs: Some(180),
            thumbnail_url: None,
            source: ProviderSource::YouTubeMusic,
            audio_badge: None,
            set_video_id: None,
            liked: false,
            album_id: None,
            is_explicit: false,
        }
    }

    fn synthetic_analysis(
        track_id: &str,
        duration_secs: f64,
        bpm: f64,
        vocal_activity: Vec<f32>,
        intro_end_secs: Option<f64>,
        outro_start_secs: Option<f64>,
    ) -> TrackAnalysis {
        let beat_step = 60.0 / bpm;
        let mut beats = Vec::new();
        let mut downbeats = Vec::new();
        let mut t = 0.0;
        let mut idx = 0usize;
        while t < duration_secs {
            beats.push(t);
            if idx.is_multiple_of(4) {
                downbeats.push(t);
            }
            t += beat_step;
            idx += 1;
        }
        TrackAnalysis {
            track_id: track_id.into(),
            analysis_version: AUTOMIX_ANALYSIS_VERSION,
            duration_secs,
            bpm: Some(bpm),
            beats,
            downbeats,
            vocal_activity,
            intro_end_secs,
            outro_start_secs,
            loudness_rms_db: -12.0,
            camelot_key: None,
            model_version: None,
            analyzed_at: 1_700_000_000,
        }
    }

    #[test]
    fn honors_all_crossfade_policy_bypasses() {
        let t1 = test_track("test-track-1", "Album One");
        let t2 = test_track("test-track-2", "Album Two");
        let same_album = test_track("test-track-3", "Album One");
        let a1 = synthetic_analysis("test-track-1", 180.0, 120.0, vec![0.1; 180], None, None);
        let a2 = synthetic_analysis("test-track-2", 180.0, 120.0, vec![0.1; 180], None, None);

        let base = TransitionPlannerInput {
            automix_enabled: true,
            configured_crossfade_secs: 8,
            video_mode: false,
            audio_exclusive: false,
            repeat: RepeatMode::Off,
            shuffle: false,
            current_index: Some(0),
            next_index: Some(1),
            current_track: Some(&t1),
            next_track: Some(&t2),
            outgoing_duration_secs: 180.0,
            incoming_duration_secs: Some(180.0),
            outgoing_analysis: Some(&a1),
            incoming_analysis: Some(&a2),
        };

        let mut cases = Vec::new();
        let mut disabled = base.clone();
        disabled.automix_enabled = false;
        disabled.configured_crossfade_secs = 0;
        cases.push((disabled, CrossfadeBypassReason::Disabled));

        let mut video = base.clone();
        video.video_mode = true;
        cases.push((video, CrossfadeBypassReason::VideoMode));

        let mut excl = base.clone();
        excl.audio_exclusive = true;
        cases.push((excl, CrossfadeBypassReason::ExclusiveMode));

        let mut rep = base.clone();
        rep.repeat = RepeatMode::One;
        cases.push((rep, CrossfadeBypassReason::RepeatOne));

        let mut same = base.clone();
        same.next_track = Some(&same_album);
        cases.push((same, CrossfadeBypassReason::ConsecutiveSameAlbum));

        let mut short = base.clone();
        short.outgoing_duration_secs = 3.0;
        cases.push((short, CrossfadeBypassReason::TrackTooShort));

        let mut no_next = base;
        no_next.next_track = None;
        no_next.next_index = None;
        cases.push((no_next, CrossfadeBypassReason::NoNextTrack));

        for (inp, expected) in cases {
            let plan = TransitionPlanner::plan(&inp);
            assert_eq!(plan.kind, TransitionKind::Bypass(expected));
            assert_eq!(plan.overlap_secs, 0.0);
        }
    }

    #[test]
    fn automix_enabled_without_crossfade_uses_default_overlap() {
        let t1 = test_track("test-track-1", "Album One");
        let t2 = test_track("test-track-2", "Album Two");
        let a1 = synthetic_analysis("test-track-1", 180.0, 120.0, vec![0.1; 180], None, None);
        let a2 = synthetic_analysis("test-track-2", 180.0, 120.0, vec![0.1; 180], None, None);

        let plan = TransitionPlanner::plan(&TransitionPlannerInput {
            automix_enabled: true,
            configured_crossfade_secs: 0,
            video_mode: false,
            audio_exclusive: false,
            repeat: RepeatMode::Off,
            shuffle: false,
            current_index: Some(0),
            next_index: Some(1),
            current_track: Some(&t1),
            next_track: Some(&t2),
            outgoing_duration_secs: 180.0,
            incoming_duration_secs: Some(180.0),
            outgoing_analysis: Some(&a1),
            incoming_analysis: Some(&a2),
        });
        assert_eq!(plan.kind, TransitionKind::BeatAlignedCrossfade);
        assert!(plan.overlap_secs >= MIN_AUTOMIX_OVERLAP_SECS);
        assert!(plan.out_cue_secs < 178.0);
    }

    #[test]
    fn falls_back_to_plain_crossfade_when_disabled_or_un_analyzed() {
        let t1 = test_track("test-track-1", "Album One");
        let t2 = test_track("test-track-2", "Album Two");
        let a1 = synthetic_analysis("test-track-1", 180.0, 120.0, vec![0.1; 180], None, None);

        let disabled_plan = TransitionPlanner::plan(&TransitionPlannerInput {
            automix_enabled: false,
            configured_crossfade_secs: 6,
            video_mode: false,
            audio_exclusive: false,
            repeat: RepeatMode::Off,
            shuffle: false,
            current_index: Some(0),
            next_index: Some(1),
            current_track: Some(&t1),
            next_track: Some(&t2),
            outgoing_duration_secs: 180.0,
            incoming_duration_secs: Some(180.0),
            outgoing_analysis: Some(&a1),
            incoming_analysis: Some(&a1),
        });
        assert_eq!(disabled_plan.kind, TransitionKind::PlainCrossfadeFallback);
        assert!((disabled_plan.overlap_secs - 6.0).abs() < 1e-6);
        assert!((disabled_plan.out_cue_secs - 174.0).abs() < 1e-6);

        let missing_plan = TransitionPlanner::plan(&TransitionPlannerInput {
            automix_enabled: true,
            configured_crossfade_secs: 6,
            video_mode: false,
            audio_exclusive: false,
            repeat: RepeatMode::Off,
            shuffle: false,
            current_index: Some(0),
            next_index: Some(1),
            current_track: Some(&t1),
            next_track: Some(&t2),
            outgoing_duration_secs: 180.0,
            incoming_duration_secs: Some(180.0),
            outgoing_analysis: Some(&a1),
            incoming_analysis: None,
        });
        assert_eq!(missing_plan.kind, TransitionKind::PlainCrossfadeFallback);
        assert_eq!(missing_plan.reason, "missing_track_analysis");
    }

    #[test]
    fn avoids_vocal_clash_selects_bar_aligned_overlap_and_clamps_tempo_ratio() {
        let t1 = test_track("test-track-1", "Album One");
        let t2 = test_track("test-track-2", "Album Two");

        // Outgoing: 120 BPM (bar = 2.0s), heavy vocals 10..158s, clean outro 158..180s.
        let mut out_vocals = vec![0.05f32; 180];
        for v in &mut out_vocals[10..158] {
            *v = 0.85;
        }
        let a_out = synthetic_analysis(
            "test-track-1",
            180.0,
            120.0,
            out_vocals,
            Some(10.0),
            Some(158.0),
        );

        // Incoming: 63 BPM (octave-folds to 126 BPM -> ratio 120/126 = 0.9524, within 0.92..=1.08),
        // clean intro 0..16s, heavy vocals 16..170s.
        let mut in_vocals = vec![0.85f32; 180];
        for v in &mut in_vocals[0..16] {
            *v = 0.05;
        }
        let a_in = synthetic_analysis(
            "test-track-2",
            180.0,
            63.0,
            in_vocals,
            Some(16.0),
            Some(170.0),
        );

        let plan = TransitionPlanner::plan(&TransitionPlannerInput {
            automix_enabled: true,
            configured_crossfade_secs: 8,
            video_mode: false,
            audio_exclusive: false,
            repeat: RepeatMode::Off,
            shuffle: false,
            current_index: Some(0),
            next_index: Some(1),
            current_track: Some(&t1),
            next_track: Some(&t2),
            outgoing_duration_secs: 180.0,
            incoming_duration_secs: Some(180.0),
            outgoing_analysis: Some(&a_out),
            incoming_analysis: Some(&a_in),
        });

        assert_eq!(plan.kind, TransitionKind::BeatAlignedCrossfade);
        assert!(plan.vocal_clash_avoided);
        assert!(
            plan.out_cue_secs >= 158.0,
            "expected vocal-free outro cue >= 158s, got {}",
            plan.out_cue_secs
        );
        assert!(
            plan.in_cue_secs + plan.overlap_secs <= 16.0,
            "expected incoming window inside clean intro <= 16s, got {} + {}",
            plan.in_cue_secs,
            plan.overlap_secs
        );
        assert!((MIN_AUTOMIX_OVERLAP_SECS..=MAX_AUTOMIX_OVERLAP_SECS).contains(&plan.overlap_secs));
        assert!((plan.overlap_secs - 8.0).abs() < 1e-6);
        assert!((plan.tempo_ratio - (120.0 / 126.0)).abs() < 1e-6);

        // Extreme BPM gap clamps tempo_ratio strictly into [0.92, 1.08].
        assert_eq!(
            compute_octave_folded_tempo_ratio(90.0, 120.0),
            MIN_TEMPO_RATIO
        );
        assert_eq!(
            compute_octave_folded_tempo_ratio(140.0, 110.0),
            MAX_TEMPO_RATIO
        );
    }

    #[test]
    fn plans_loopmix_when_outro_shorter_than_overlap_and_preserves_serde_compat() {
        let t1 = test_track("test-track-1", "Album One");
        let t2 = test_track("test-track-2", "Album Two");

        // Outgoing: 120 BPM, vocals 10..176s, clean outro 176..180s (4s < 8s target overlap).
        let mut out_vocals = vec![0.05f32; 180];
        for v in &mut out_vocals[10..176] {
            *v = 0.85;
        }
        let a_out = synthetic_analysis(
            "test-track-1",
            180.0,
            120.0,
            out_vocals,
            Some(10.0),
            Some(176.0),
        );

        let mut in_vocals = vec![0.85f32; 180];
        for v in &mut in_vocals[0..16] {
            *v = 0.05;
        }
        let a_in = synthetic_analysis(
            "test-track-2",
            180.0,
            126.0,
            in_vocals,
            Some(16.0),
            Some(170.0),
        );

        let plan = TransitionPlanner::plan(&TransitionPlannerInput {
            automix_enabled: true,
            configured_crossfade_secs: 8,
            video_mode: false,
            audio_exclusive: false,
            repeat: RepeatMode::Off,
            shuffle: false,
            current_index: Some(0),
            next_index: Some(1),
            current_track: Some(&t1),
            next_track: Some(&t2),
            outgoing_duration_secs: 180.0,
            incoming_duration_secs: Some(180.0),
            outgoing_analysis: Some(&a_out),
            incoming_analysis: Some(&a_in),
        });

        assert_eq!(plan.kind, TransitionKind::LoopMix);
        assert!(plan.vocal_clash_avoided);
        assert!((plan.tempo_ramp_start_ratio - plan.tempo_ratio).abs() < 1e-12);
        let lm = plan.loop_mix.as_ref().expect("LoopMixPlan must be present");
        assert_eq!(lm.bar_count, 2);
        assert_eq!(lm.repeat_count, 2);
        assert!((lm.loop_start_secs - 176.0).abs() < 1e-6);
        assert!((plan.out_cue_secs - lm.loop_start_secs).abs() < 1e-6);

        // Serde backward compatibility for legacy TransitionPlan payloads missing new fields.
        let legacy_json = r#"{
            "kind": "beat_aligned_crossfade",
            "out_cue_secs": 160.0,
            "in_cue_secs": 0.0,
            "overlap_secs": 8.0,
            "tempo_ratio": 0.96,
            "vocal_clash_avoided": true,
            "out_bpm": 120.0,
            "in_bpm": 125.0,
            "reason": "beat_aligned_vocal_clear"
        }"#;
        let decoded: TransitionPlan =
            serde_json::from_str(legacy_json).expect("legacy TransitionPlan JSON must deserialize");
        assert_eq!(decoded.kind, TransitionKind::BeatAlignedCrossfade);
        assert_eq!(decoded.loop_mix, None);
        assert!((decoded.tempo_ramp_start_ratio - 1.0).abs() < 1e-12);
    }
}
