//! Crossfade policy evaluation and equal-power gain curves for smooth track transitions.
//!
//! 1. **Policy**: Evaluates crossfade eligibility against playback flags (disabled, video mode,
//!    exclusive audio, repeat-one, missing next track, consecutive same-album gapless preservation,
//!    and minimum track duration) and computes clamped overlap durations.
//! 2. **Curves**: Computes quarter-sine / cosine equal-power fade-out and fade-in multipliers plus
//!    integer-rounded volume pairs for dual-deck or ramp-based playback engines.

use super::RepeatMode;
use crate::providers::Track;

/// Maximum configurable crossfade overlap duration in seconds.
pub const MAX_CROSSFADE_SECS: u8 = 12;

/// Minimum outgoing track duration in seconds required to enable crossfading.
pub const MIN_CROSSFADE_TRACK_SECS: f64 = 4.0;

/// Minimum applied crossfade overlap duration in seconds once policy permits fading.
pub const MIN_OVERLAP_SECS: f64 = 0.5;

/// Reason a crossfade transition was bypassed in favor of a gapless or hard cut.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CrossfadeBypassReason {
    Disabled,
    VideoMode,
    ExclusiveMode,
    RepeatOne,
    ConsecutiveSameAlbum,
    TrackTooShort,
    NoNextTrack,
}

/// Outcome of evaluating crossfade policy for an upcoming track boundary.
#[derive(Debug, Clone, Copy, PartialEq)]
pub enum CrossfadeDecision {
    Apply { duration_secs: f64 },
    Bypass(CrossfadeBypassReason),
}

/// Clamps the configured crossfade duration to `[0, MAX_CROSSFADE_SECS]`.
pub fn clamp_crossfade_secs(secs: u8) -> u8 {
    secs.min(MAX_CROSSFADE_SECS)
}

/// Returns `true` when `current` and `next` are consecutive tracks from the same non-empty album
/// in unshuffled playback, so album gapless continuity should be preserved.
pub fn is_consecutive_same_album(
    current: &Track,
    next: &Track,
    current_index: usize,
    next_index: usize,
    shuffle: bool,
) -> bool {
    if shuffle || next_index != current_index.saturating_add(1) || current.id == next.id {
        return false;
    }

    let cur_album = current.album.trim();
    let nxt_album = next.album.trim();
    !cur_album.is_empty() && !nxt_album.is_empty() && cur_album.eq_ignore_ascii_case(nxt_album)
}

/// Evaluates whether crossfade should be applied at the end of the current track and returns
/// either the effective overlap duration or the highest-priority bypass reason.
#[allow(clippy::too_many_arguments)]
pub fn evaluate_crossfade_policy(
    configured_secs: u8,
    video_mode: bool,
    audio_exclusive: bool,
    repeat: RepeatMode,
    shuffle: bool,
    current_index: Option<usize>,
    next_index: Option<usize>,
    current_track: Option<&Track>,
    next_track: Option<&Track>,
    duration_secs: f64,
) -> CrossfadeDecision {
    let clamped = clamp_crossfade_secs(configured_secs);
    if clamped == 0 {
        return CrossfadeDecision::Bypass(CrossfadeBypassReason::Disabled);
    }
    if video_mode {
        return CrossfadeDecision::Bypass(CrossfadeBypassReason::VideoMode);
    }
    if audio_exclusive {
        return CrossfadeDecision::Bypass(CrossfadeBypassReason::ExclusiveMode);
    }
    if repeat == RepeatMode::One {
        return CrossfadeDecision::Bypass(CrossfadeBypassReason::RepeatOne);
    }

    let (Some(cur_idx), Some(nxt_idx), Some(cur), Some(nxt)) =
        (current_index, next_index, current_track, next_track)
    else {
        return CrossfadeDecision::Bypass(CrossfadeBypassReason::NoNextTrack);
    };

    if is_consecutive_same_album(cur, nxt, cur_idx, nxt_idx, shuffle) {
        return CrossfadeDecision::Bypass(CrossfadeBypassReason::ConsecutiveSameAlbum);
    }

    if !duration_secs.is_finite() || duration_secs < MIN_CROSSFADE_TRACK_SECS {
        return CrossfadeDecision::Bypass(CrossfadeBypassReason::TrackTooShort);
    }

    CrossfadeDecision::Apply {
        duration_secs: (clamped as f64)
            .min(duration_secs * 0.4)
            .max(MIN_OVERLAP_SECS),
    }
}

/// Equal-power fade-out gain multiplier in `[0.0, 1.0]` for normalized `progress` in `[0.0, 1.0]`.
pub fn equal_power_fade_out(progress: f64) -> f64 {
    if !progress.is_finite() {
        1.0
    } else {
        (progress.clamp(0.0, 1.0) * std::f64::consts::FRAC_PI_2)
            .cos()
            .clamp(0.0, 1.0)
    }
}

/// Equal-power fade-in gain multiplier in `[0.0, 1.0]` for normalized `progress` in `[0.0, 1.0]`.
pub fn equal_power_fade_in(progress: f64) -> f64 {
    if !progress.is_finite() {
        0.0
    } else {
        (progress.clamp(0.0, 1.0) * std::f64::consts::FRAC_PI_2)
            .sin()
            .clamp(0.0, 1.0)
    }
}

/// Computes `(outgoing_vol, incoming_vol)` scaled by equal-power gains, rounded and clamped to `0..=base_volume`.
pub fn compute_equal_power_volumes(base_volume: u8, progress: f64) -> (u8, u8) {
    let base = f64::from(base_volume);
    let outgoing_vol = (base * equal_power_fade_out(progress))
        .round()
        .clamp(0.0, base) as u8;
    let incoming_vol = (base * equal_power_fade_in(progress))
        .round()
        .clamp(0.0, base) as u8;
    (outgoing_vol, incoming_vol)
}

#[cfg(test)]
mod tests {
    use super::*;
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

    #[test]
    fn clamp_crossfade_caps_at_max() {
        assert_eq!(clamp_crossfade_secs(0), 0);
        assert_eq!(clamp_crossfade_secs(5), 5);
        assert_eq!(clamp_crossfade_secs(MAX_CROSSFADE_SECS), MAX_CROSSFADE_SECS);
        assert_eq!(clamp_crossfade_secs(30), MAX_CROSSFADE_SECS);
    }

    #[test]
    fn policy_bypasses_all_reasons_in_strict_order() {
        let t1 = test_track("test-track-1", "Album A");
        let t2 = test_track("test-track-2", "Album B");
        let same_album = test_track("test-track-3", "  album a ");

        // 1. Disabled takes precedence over everything else
        assert_eq!(
            evaluate_crossfade_policy(
                0,
                true,
                true,
                RepeatMode::One,
                false,
                None,
                None,
                None,
                None,
                1.0,
            ),
            CrossfadeDecision::Bypass(CrossfadeBypassReason::Disabled)
        );

        // 2. VideoMode takes precedence over ExclusiveMode, RepeatOne, NoNextTrack
        assert_eq!(
            evaluate_crossfade_policy(
                6,
                true,
                true,
                RepeatMode::One,
                false,
                None,
                None,
                None,
                None,
                1.0,
            ),
            CrossfadeDecision::Bypass(CrossfadeBypassReason::VideoMode)
        );

        // 3. ExclusiveMode takes precedence over RepeatOne, NoNextTrack
        assert_eq!(
            evaluate_crossfade_policy(
                6,
                false,
                true,
                RepeatMode::One,
                false,
                None,
                None,
                None,
                None,
                1.0,
            ),
            CrossfadeDecision::Bypass(CrossfadeBypassReason::ExclusiveMode)
        );

        // 4. RepeatOne takes precedence over NoNextTrack
        assert_eq!(
            evaluate_crossfade_policy(
                6,
                false,
                false,
                RepeatMode::One,
                false,
                None,
                None,
                None,
                None,
                1.0,
            ),
            CrossfadeDecision::Bypass(CrossfadeBypassReason::RepeatOne)
        );

        // 5. NoNextTrack when any index or track is missing
        for (ci, ni, ct, nt) in [
            (None, Some(1), Some(&t1), Some(&t2)),
            (Some(0), None, Some(&t1), Some(&t2)),
            (Some(0), Some(1), None, Some(&t2)),
            (Some(0), Some(1), Some(&t1), None),
        ] {
            assert_eq!(
                evaluate_crossfade_policy(
                    6,
                    false,
                    false,
                    RepeatMode::Off,
                    false,
                    ci,
                    ni,
                    ct,
                    nt,
                    180.0,
                ),
                CrossfadeDecision::Bypass(CrossfadeBypassReason::NoNextTrack)
            );
        }

        // 6. ConsecutiveSameAlbum takes precedence over TrackTooShort
        assert_eq!(
            evaluate_crossfade_policy(
                6,
                false,
                false,
                RepeatMode::All,
                false,
                Some(0),
                Some(1),
                Some(&t1),
                Some(&same_album),
                2.0,
            ),
            CrossfadeDecision::Bypass(CrossfadeBypassReason::ConsecutiveSameAlbum)
        );

        // 7. TrackTooShort for sub-threshold, zero, negative, NaN, and infinite durations
        for bad_dur in [0.0, -5.0, 3.99, f64::NAN, f64::INFINITY, f64::NEG_INFINITY] {
            assert_eq!(
                evaluate_crossfade_policy(
                    6,
                    false,
                    false,
                    RepeatMode::Off,
                    false,
                    Some(0),
                    Some(1),
                    Some(&t1),
                    Some(&t2),
                    bad_dur,
                ),
                CrossfadeDecision::Bypass(CrossfadeBypassReason::TrackTooShort)
            );
        }
    }

    #[test]
    fn consecutive_same_album_edge_cases_and_shuffle_non_bypass() {
        let t1 = test_track("test-track-1", "Midnight Echo");
        let t2 = test_track("test-track-2", "  midnight echo  ");
        let t1_dup = test_track("test-track-1", "Midnight Echo");
        let empty1 = test_track("test-track-3", "   ");
        let empty2 = test_track("test-track-4", "");

        assert!(is_consecutive_same_album(&t1, &t2, 0, 1, false));
        // Shuffled playback does NOT bypass same-album tracks
        assert!(!is_consecutive_same_album(&t1, &t2, 0, 1, true));
        assert_eq!(
            evaluate_crossfade_policy(
                6,
                false,
                false,
                RepeatMode::Off,
                true,
                Some(0),
                Some(1),
                Some(&t1),
                Some(&t2),
                120.0,
            ),
            CrossfadeDecision::Apply { duration_secs: 6.0 }
        );

        // Non-consecutive index, identical track ID, or blank album names do not bypass
        assert!(!is_consecutive_same_album(&t1, &t2, 0, 2, false));
        assert!(!is_consecutive_same_album(&t1, &t1_dup, 0, 1, false));
        assert!(!is_consecutive_same_album(&empty1, &empty2, 0, 1, false));
    }

    #[test]
    fn apply_clamps_configured_and_short_track_durations() {
        let t1 = test_track("test-track-1", "Album A");
        let t2 = test_track("test-track-2", "Album B");

        // Long track caps configured seconds at MAX_CROSSFADE_SECS (12s)
        assert_eq!(
            evaluate_crossfade_policy(
                20,
                false,
                false,
                RepeatMode::Off,
                false,
                Some(0),
                Some(1),
                Some(&t1),
                Some(&t2),
                200.0,
            ),
            CrossfadeDecision::Apply {
                duration_secs: 12.0,
            }
        );

        // Short track (5s) limits overlap to 40% (2.0s) even if configured is 10s
        assert_eq!(
            evaluate_crossfade_policy(
                10,
                false,
                false,
                RepeatMode::Off,
                false,
                Some(0),
                Some(1),
                Some(&t1),
                Some(&t2),
                5.0,
            ),
            CrossfadeDecision::Apply { duration_secs: 2.0 }
        );

        // Minimum valid track duration (4.0s) clamps overlap to 1.6s
        assert_eq!(
            evaluate_crossfade_policy(
                8,
                false,
                false,
                RepeatMode::Off,
                false,
                Some(0),
                Some(1),
                Some(&t1),
                Some(&t2),
                MIN_CROSSFADE_TRACK_SECS,
            ),
            CrossfadeDecision::Apply { duration_secs: 1.6 }
        );
    }

    #[test]
    fn equal_power_curves_satisfy_unity_power_identity() {
        for p in [0.0, 0.1, 0.25, 0.5, 0.75, 0.9, 1.0] {
            let out_g = equal_power_fade_out(p);
            let in_g = equal_power_fade_in(p);
            let power_sum = out_g * out_g + in_g * in_g;
            assert!(
                (power_sum - 1.0).abs() < 1e-9,
                "equal-power identity failed at progress={p}: out={out_g}, in={in_g}, sum={power_sum}"
            );
        }

        assert!((equal_power_fade_out(0.0) - 1.0).abs() < 1e-12);
        assert!(equal_power_fade_in(0.0).abs() < 1e-12);
        assert!(equal_power_fade_out(1.0).abs() < 1e-12);
        assert!((equal_power_fade_in(1.0) - 1.0).abs() < 1e-12);

        // Out-of-range and non-finite inputs clamp cleanly
        assert_eq!(equal_power_fade_out(-1.0), 1.0);
        assert_eq!(equal_power_fade_in(-1.0), 0.0);
        assert!((equal_power_fade_out(2.0) - 0.0).abs() < 1e-12);
        assert!((equal_power_fade_in(2.0) - 1.0).abs() < 1e-12);
        assert_eq!(equal_power_fade_out(f64::NAN), 1.0);
        assert_eq!(equal_power_fade_in(f64::NAN), 0.0);
        assert_eq!(equal_power_fade_out(f64::INFINITY), 1.0);
        assert_eq!(equal_power_fade_in(f64::NEG_INFINITY), 0.0);
    }

    #[test]
    fn equal_power_volumes_round_and_clamp_to_base() {
        assert_eq!(compute_equal_power_volumes(0, 0.5), (0, 0));
        assert_eq!(compute_equal_power_volumes(80, 0.0), (80, 0));
        assert_eq!(compute_equal_power_volumes(80, 1.0), (0, 80));

        let (mid_out, mid_in) = compute_equal_power_volumes(100, 0.5);
        assert_eq!(mid_out, 71);
        assert_eq!(mid_in, 71);
        assert!(mid_out <= 100 && mid_in <= 100);
    }
}
