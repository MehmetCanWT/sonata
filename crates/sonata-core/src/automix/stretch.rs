//! Raised-cosine tempo-ramping curve calculation for Automix beat-matched convergence.
//!
//! 1. **Tempo Ramp Curve**: Computes smooth raised-cosine S-curve tempo ratios clamped to
//!    `MIN_TEMPO_RATIO..=MAX_TEMPO_RATIO` for gradual beat-matched convergence back to 1.0x.

use super::planner::{MAX_TEMPO_RATIO, MIN_TEMPO_RATIO};
use std::f64::consts::PI;

/// Clamps a tempo ratio into `[MIN_TEMPO_RATIO, MAX_TEMPO_RATIO]`, defaulting non-finite inputs to `1.0`.
fn sanitize_tempo_ratio(ratio: f64) -> f64 {
    if ratio.is_finite() {
        ratio.clamp(MIN_TEMPO_RATIO, MAX_TEMPO_RATIO)
    } else {
        1.0
    }
}

/// Computes a smooth raised-cosine S-curve tempo ratio at normalized `progress` (`0.0..=1.0`)
/// between clamped `start_ratio` and `end_ratio`.
pub fn compute_tempo_ramp_ratio(start_ratio: f64, end_ratio: f64, progress: f64) -> f64 {
    let start = sanitize_tempo_ratio(start_ratio);
    let end = sanitize_tempo_ratio(end_ratio);
    let p = if progress.is_nan() {
        0.0
    } else {
        progress.clamp(0.0, 1.0)
    };
    let s_curve = 0.5 - 0.5 * (PI * p).cos();
    start + (end - start) * s_curve
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn tempo_ramp_curve_clamps_bounds_and_interpolates_smoothly() {
        // Clamps out-of-range ratios to [MIN_TEMPO_RATIO, MAX_TEMPO_RATIO].
        assert!((compute_tempo_ramp_ratio(0.5, 1.0, 0.0) - MIN_TEMPO_RATIO).abs() < 1e-12);
        assert!((compute_tempo_ramp_ratio(1.5, 1.0, 0.0) - MAX_TEMPO_RATIO).abs() < 1e-12);
        assert!((compute_tempo_ramp_ratio(0.95, 1.0, 1.0) - 1.0).abs() < 1e-12);
        assert!((compute_tempo_ramp_ratio(0.95, 2.0, 1.0) - MAX_TEMPO_RATIO).abs() < 1e-12);
        assert!((compute_tempo_ramp_ratio(f64::NAN, 1.0, 0.0) - 1.0).abs() < 1e-12);

        // Progress clamps cleanly and midpoint of raised-cosine S-curve equals arithmetic mean.
        assert!((compute_tempo_ramp_ratio(0.94, 1.0, -0.5) - 0.94).abs() < 1e-12);
        assert!((compute_tempo_ramp_ratio(0.94, 1.0, 1.5) - 1.0).abs() < 1e-12);
        assert!((compute_tempo_ramp_ratio(0.94, 1.0, f64::NAN) - 0.94).abs() < 1e-12);
        assert!((compute_tempo_ramp_ratio(0.94, 1.0, 0.5) - 0.97).abs() < 1e-12);

        // S-curve has gentle slope near endpoints and steepest slope in the middle.
        let r0 = compute_tempo_ramp_ratio(0.92, 1.0, 0.0);
        let r1 = compute_tempo_ramp_ratio(0.92, 1.0, 0.1);
        let r4 = compute_tempo_ramp_ratio(0.92, 1.0, 0.4);
        let r5 = compute_tempo_ramp_ratio(0.92, 1.0, 0.5);
        assert!((r1 - r0) < (r5 - r4));
        assert!(r0 < r1 && r1 < r4 && r4 < r5);
    }
}
