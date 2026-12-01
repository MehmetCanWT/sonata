//! Instrumental LoopMix outro detection and click-free loop-tail synthesis for Automix.
//!
//! 1. **Window Selection**: Scans downbeat-aligned 4-bar, 2-bar, and 1-bar windows near a
//!    track's outro (`vocal_activity_avg < VOCAL_CLASH_THRESHOLD`) when the natural vocal-free
//!    outro is shorter than the target transition overlap.
//! 2. **Seam Synthesis**: Repeats the selected instrumental PCM slice with micro equal-power
//!    crossfades (~15ms) across loop boundaries to eliminate clicks and energy dips.

use super::dsp::VOCAL_ACTIVITY_HOP_SECS;
use super::planner::VOCAL_CLASH_THRESHOLD;
use super::TrackAnalysis;
use crate::player::{equal_power_fade_in, equal_power_fade_out};
use serde::{Deserialize, Serialize};

/// Supported bar counts for downbeat-aligned instrumental LoopMix windows.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum LoopMixBarCount {
    One = 1,
    Two = 2,
    Four = 4,
}

/// Planned instrumental LoopMix repeat segment for an outgoing track with a short outro.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct LoopMixPlan {
    pub bar_count: u8,
    pub loop_start_secs: f64,
    pub loop_end_secs: f64,
    pub repeat_count: u8,
    pub target_duration_secs: f64,
    pub vocal_activity_avg: f32,
}

/// Computes the duration in seconds of the natural vocal-free tail ending at `duration_secs`.
pub(crate) fn natural_vocal_free_outro_secs(vocal_activity: &[f32], duration_secs: f64) -> f64 {
    if vocal_activity.is_empty() || !duration_secs.is_finite() || duration_secs <= 0.0 {
        return duration_secs.max(0.0);
    }
    let max_bin =
        ((duration_secs / VOCAL_ACTIVITY_HOP_SECS).ceil() as usize).min(vocal_activity.len());
    let last_vocal_bin = vocal_activity[..max_bin]
        .iter()
        .rposition(|&v| v.is_finite() && v >= VOCAL_CLASH_THRESHOLD);
    let last_vocal_end_secs = match last_vocal_bin {
        Some(idx) => (((idx + 1) as f64) * VOCAL_ACTIVITY_HOP_SECS).min(duration_secs),
        None => 0.0,
    };
    (duration_secs - last_vocal_end_secs).max(0.0)
}

/// Computes the mean finite vocal activity across `[start_secs, end_secs)`.
fn window_avg_vocal_activity(vocal_activity: &[f32], start_secs: f64, end_secs: f64) -> f32 {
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
            .filter(|v| v.is_finite())
            .unwrap_or(0.0);
    }
    let mut sum = 0.0f32;
    let mut count = 0usize;
    for &v in &vocal_activity[lo..hi] {
        if v.is_finite() {
            sum += v;
            count += 1;
        }
    }
    if count == 0 {
        0.0
    } else {
        sum / (count as f32)
    }
}

/// Scans downbeat-aligned 4-bar, 2-bar, and 1-bar windows near the outro
/// (`vocal_activity_avg < VOCAL_CLASH_THRESHOLD`) when the track's natural vocal-free outro is
/// shorter than `target_overlap_secs`.
pub fn plan_instrumental_loopmix(
    analysis: &TrackAnalysis,
    target_overlap_secs: f64,
    duration_secs: f64,
) -> Option<LoopMixPlan> {
    if !target_overlap_secs.is_finite() || target_overlap_secs <= 0.0 {
        return None;
    }
    let dur = if duration_secs.is_finite() && duration_secs > 0.0 {
        duration_secs
    } else {
        analysis.duration_secs
    };
    if !dur.is_finite() || dur <= 0.0 || analysis.vocal_activity.is_empty() {
        return None;
    }
    let bpm = analysis.bpm.filter(|b| b.is_finite() && *b > 0.0)?;
    let bar_secs = 240.0 / bpm;

    if natural_vocal_free_outro_secs(&analysis.vocal_activity, dur) >= target_overlap_secs - 1e-6 {
        return None;
    }

    let downbeats: Vec<f64> = analysis
        .downbeats
        .iter()
        .copied()
        .filter(|&t| t.is_finite() && t >= 0.0 && t < dur)
        .collect();
    if downbeats.is_empty() {
        return None;
    }

    let outro_scan_start = (dur * 0.55).max(0.0);

    for bar_choice in [
        LoopMixBarCount::Four,
        LoopMixBarCount::Two,
        LoopMixBarCount::One,
    ] {
        let bars = bar_choice as usize;
        let expected_len = (bars as f64) * bar_secs;
        let mut best: Option<(f64, LoopMixPlan)> = None;

        for i in 0..downbeats.len() {
            let start = downbeats[i];
            if start < outro_scan_start {
                continue;
            }
            let end = if i + bars < downbeats.len() {
                downbeats[i + bars]
            } else if i + bars == downbeats.len() {
                let est_end = start + expected_len;
                if est_end <= dur + 0.05 {
                    est_end.min(dur)
                } else {
                    continue;
                }
            } else {
                continue;
            };

            let loop_len = end - start;
            if !loop_len.is_finite() || loop_len < expected_len * 0.85 || loop_len <= 0.05 {
                continue;
            }

            let vocal_avg = window_avg_vocal_activity(&analysis.vocal_activity, start, end);
            if vocal_avg >= VOCAL_CLASH_THRESHOLD {
                continue;
            }

            let repeat_count = ((target_overlap_secs / loop_len).ceil() as usize)
                .clamp(1, usize::from(u8::MAX)) as u8;
            let target_duration_secs = f64::from(repeat_count) * loop_len;
            // Prefer lower vocal activity and windows closer to the outro end.
            let score = f64::from(vocal_avg) + (dur - end).max(0.0) * 0.002;

            let replace = match &best {
                None => true,
                Some((best_score, _)) => score < *best_score,
            };
            if replace {
                best = Some((
                    score,
                    LoopMixPlan {
                        bar_count: bars as u8,
                        loop_start_secs: start,
                        loop_end_secs: end,
                        repeat_count,
                        target_duration_secs,
                        vocal_activity_avg: vocal_avg,
                    },
                ));
            }
        }

        if let Some((_, plan)) = best {
            return Some(plan);
        }
    }

    None
}

/// Synthesizes a click-free repeated instrumental loop tail with micro equal-power seam crossfades.
pub fn synthesize_loopmix_tail(
    interleaved_pcm: &[f32],
    channels: usize,
    sample_rate: u32,
    loop_start_frame: usize,
    loop_end_frame: usize,
    repeat_count: u8,
    seam_crossfade_ms: f64,
) -> Vec<f32> {
    if channels == 0 || sample_rate == 0 || repeat_count == 0 || interleaved_pcm.is_empty() {
        return Vec::new();
    }

    let total_frames = interleaved_pcm.len() / channels;
    let start = loop_start_frame.min(total_frames);
    let end = loop_end_frame.min(total_frames);
    if end <= start {
        return Vec::new();
    }

    let loop_frames = end - start;
    let loop_slice = &interleaved_pcm[start * channels..end * channels];
    let reps = usize::from(repeat_count);
    if reps == 1 {
        return loop_slice.to_vec();
    }

    let raw_xfade = if seam_crossfade_ms.is_finite() && seam_crossfade_ms > 0.0 {
        ((seam_crossfade_ms * 0.001) * f64::from(sample_rate)).round() as usize
    } else {
        0
    };
    let xfade_frames = raw_xfade.min(loop_frames / 2);
    let stride = loop_frames - xfade_frames;
    const MAX_LOOPMIX_SAMPLES: usize = 44_100 * 60 * 2;
    let Some(rep_stride) = reps.checked_mul(stride) else {
        return Vec::new();
    };
    let Some(total_out_frames) = xfade_frames.checked_add(rep_stride) else {
        return Vec::new();
    };
    let Some(total_samples) = total_out_frames.checked_mul(channels) else {
        return Vec::new();
    };
    if total_samples > MAX_LOOPMIX_SAMPLES {
        return Vec::new();
    }
    let mut out = vec![0.0f32; total_samples];

    for rep in 0..reps {
        let dst_frame_start = rep * stride;
        let has_prev = rep > 0 && xfade_frames > 0;
        let has_next = rep + 1 < reps && xfade_frames > 0;

        for f in 0..loop_frames {
            let src_base = f * channels;
            let dst_base = (dst_frame_start + f) * channels;
            if has_prev && f < xfade_frames {
                let p = (f as f64 + 0.5) / (xfade_frames as f64);
                let gain = equal_power_fade_in(p) as f32;
                for c in 0..channels {
                    out[dst_base + c] += loop_slice[src_base + c] * gain;
                }
            } else if has_next && f >= loop_frames - xfade_frames {
                let xf_idx = f - (loop_frames - xfade_frames);
                let p = (xf_idx as f64 + 0.5) / (xfade_frames as f64);
                let gain = equal_power_fade_out(p) as f32;
                for c in 0..channels {
                    out[dst_base + c] = loop_slice[src_base + c] * gain;
                }
            } else {
                out[dst_base..dst_base + channels]
                    .copy_from_slice(&loop_slice[src_base..src_base + channels]);
            }
        }
    }

    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::automix::AUTOMIX_ANALYSIS_VERSION;
    use std::f64::consts::PI;

    fn synthetic_track(duration_secs: f64, bpm: f64, vocal_activity: Vec<f32>) -> TrackAnalysis {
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
            track_id: "test-track-loopmix".into(),
            analysis_version: AUTOMIX_ANALYSIS_VERSION,
            duration_secs,
            bpm: Some(bpm),
            beats,
            downbeats,
            vocal_activity,
            intro_end_secs: Some(4.0),
            outro_start_secs: None,
            loudness_rms_db: -11.0,
            analyzed_at: 1_700_000_000,
        }
    }

    #[test]
    fn returns_none_when_natural_outro_is_already_long_enough() {
        let mut vocals = vec![0.85f32; 180];
        for v in &mut vocals[168..180] {
            *v = 0.05;
        }
        let ana = synthetic_track(180.0, 120.0, vocals);
        assert!(plan_instrumental_loopmix(&ana, 8.0, 180.0).is_none());
    }

    #[test]
    fn selects_4bar_2bar_and_1bar_instrumental_windows_and_rejects_all_vocal() {
        // 4-bar clean window at 164..172s while 172..180s has vocals -> prefers 4-bar.
        let mut vocals_4bar = vec![0.85f32; 180];
        for v in &mut vocals_4bar[164..172] {
            *v = 0.04;
        }
        let ana_4bar = synthetic_track(180.0, 120.0, vocals_4bar);
        let plan_4 = plan_instrumental_loopmix(&ana_4bar, 8.0, 180.0)
            .expect("4-bar instrumental window should be planned");
        assert_eq!(plan_4.bar_count, 4);
        assert!((plan_4.loop_start_secs - 164.0).abs() < 1e-6);
        assert!((plan_4.loop_end_secs - 172.0).abs() < 1e-6);
        assert_eq!(plan_4.repeat_count, 1);
        assert!(plan_4.vocal_activity_avg < VOCAL_CLASH_THRESHOLD);

        // 2-bar clean outro at 176..180s (4s < 8s target) -> selects 2-bar repeated twice.
        let mut vocals_2bar = vec![0.85f32; 180];
        for v in &mut vocals_2bar[176..180] {
            *v = 0.05;
        }
        let ana_2bar = synthetic_track(180.0, 120.0, vocals_2bar);
        let plan_2 = plan_instrumental_loopmix(&ana_2bar, 8.0, 180.0)
            .expect("2-bar instrumental window should be planned");
        assert_eq!(plan_2.bar_count, 2);
        assert!((plan_2.loop_start_secs - 176.0).abs() < 1e-6);
        assert!((plan_2.loop_end_secs - 180.0).abs() < 1e-6);
        assert_eq!(plan_2.repeat_count, 2);
        assert!((plan_2.target_duration_secs - 8.0).abs() < 1e-6);
        assert!(plan_2.vocal_activity_avg < VOCAL_CLASH_THRESHOLD);

        // 1-bar clean outro at 178..180s (2s < 8s target) -> selects 1-bar repeated 4x.
        let mut vocals_1bar = vec![0.85f32; 180];
        for v in &mut vocals_1bar[178..180] {
            *v = 0.05;
        }
        let ana_1bar = synthetic_track(180.0, 120.0, vocals_1bar);
        let plan_1 = plan_instrumental_loopmix(&ana_1bar, 8.0, 180.0)
            .expect("1-bar instrumental window should be planned");
        assert_eq!(plan_1.bar_count, 1);
        assert!((plan_1.loop_start_secs - 178.0).abs() < 1e-6);
        assert!((plan_1.loop_end_secs - 180.0).abs() < 1e-6);
        assert_eq!(plan_1.repeat_count, 4);
        assert!((plan_1.target_duration_secs - 8.0).abs() < 1e-6);

        // Pure vocal track has no instrumental window -> returns None.
        let all_vocal = synthetic_track(180.0, 120.0, vec![0.85f32; 180]);
        assert!(plan_instrumental_loopmix(&all_vocal, 8.0, 180.0).is_none());
    }

    #[test]
    fn synthesize_loopmix_tail_eliminates_boundary_clicks_with_equal_power_seam() {
        let sample_rate = 44_100u32;
        let channels = 2usize;
        let loop_frames = 22_050usize; // 0.5s loop

        // Construct a step-discontinuity wave that starts at -0.8 and ends at +0.8 so a raw repeat
        // would jump by 1.6 at the seam.
        let mut pcm = Vec::with_capacity(loop_frames * channels);
        for f in 0..loop_frames {
            let ramp = -0.8f32 + 1.6f32 * (f as f32) / ((loop_frames - 1) as f32);
            let carrier =
                0.1 * ((2.0 * PI * 220.0 * (f as f64) / f64::from(sample_rate)).sin() as f32);
            let s = ramp + carrier;
            pcm.push(s);
            pcm.push(s);
        }

        let tail = synthesize_loopmix_tail(&pcm, channels, sample_rate, 0, loop_frames, 3, 15.0);
        let xfade_frames = ((15.0 * 0.001) * f64::from(sample_rate)).round() as usize;
        let expected_frames = 3 * loop_frames - 2 * xfade_frames;
        assert_eq!(tail.len(), expected_frames * channels);
        assert!(tail.iter().all(|s| s.is_finite()));

        // Verify no large sample-to-sample jump (click) anywhere across seams.
        let mut max_delta = 0.0f32;
        for f in 1..expected_frames {
            let delta = (tail[f * channels] - tail[(f - 1) * channels]).abs();
            if delta > max_delta {
                max_delta = delta;
            }
        }
        assert!(
            max_delta < 0.02,
            "expected click-free seam transitions, max sample delta was {max_delta}"
        );
    }

    #[test]
    fn synthesize_loopmix_tail_guards_excessive_repeat_allocations() {
        let pcm = vec![0.1f32; 44_100 * 10 * 2];
        let out = synthesize_loopmix_tail(&pcm, 2, 44_100, 0, 44_100 * 10, 200, 15.0);
        assert!(out.is_empty());
    }
}
