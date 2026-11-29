//! Pitch-preserving audio time-stretching and raised-cosine tempo-ramping for Automix.
//!
//! 1. **Tempo Ramp Curve**: Computes smooth raised-cosine S-curve tempo ratios clamped to
//!    `MIN_TEMPO_RATIO..=MAX_TEMPO_RATIO` for gradual beat-matched convergence back to 1.0x.
//! 2. **Signalsmith Stretcher**: Wraps `signalsmith_stretch::Stretch` (`preset_default`) with
//!    pitch preservation (`set_transpose_factor(1.0, None)`), block streaming, and latency-compensated
//!    full-buffer tempo-ramped PCM rendering.

use super::planner::{MAX_TEMPO_RATIO, MIN_TEMPO_RATIO};
use signalsmith_stretch::Stretch;
use std::f64::consts::PI;

const RAMP_CHUNK_FRAMES: usize = 512;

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

/// Pitch-preserving time-stretcher backed by Signalsmith Stretch C++ DSP.
pub struct SignalsmithTempoStretcher {
    stretch: Stretch,
    channels: usize,
    sample_rate: u32,
}

impl SignalsmithTempoStretcher {
    /// Creates a new pitch-preserving stretcher configured with `preset_default`.
    pub fn new(channels: u32, sample_rate: u32) -> Self {
        let safe_channels = channels.max(1);
        let safe_rate = sample_rate.max(1);
        let mut stretch = Stretch::preset_default(safe_channels, safe_rate);
        stretch.set_transpose_factor(1.0, None);
        Self {
            stretch,
            channels: safe_channels as usize,
            sample_rate: safe_rate,
        }
    }

    /// Configured channel count.
    pub fn channels(&self) -> usize {
        self.channels
    }

    /// Configured sample rate in Hz.
    pub fn sample_rate(&self) -> u32 {
        self.sample_rate
    }

    /// Resets internal STFT/phase-vocoder state while preserving pitch-neutral (`1.0`) transpose.
    pub fn reset(&mut self) {
        self.stretch.reset();
        self.stretch.set_transpose_factor(1.0, None);
    }

    /// Streams one interleaved `f32` block through Signalsmith Stretch, producing `output_frames`
    /// interleaved frames (`output_frames * channels` samples).
    pub fn process_block(&mut self, interleaved_in: &[f32], output_frames: usize) -> Vec<f32> {
        if output_frames == 0 {
            return Vec::new();
        }
        let aligned_len = (interleaved_in.len() / self.channels) * self.channels;
        let mut output = vec![0.0f32; output_frames * self.channels];
        self.stretch
            .process(&interleaved_in[..aligned_len], &mut output);
        output
    }

    /// Renders an entire interleaved `f32` PCM buffer with a raised-cosine tempo ramp from
    /// `start_ratio` to `end_ratio`, compensating for Signalsmith input/output pre-roll latency.
    pub fn render_tempo_ramped_pcm(
        &mut self,
        interleaved_pcm: &[f32],
        start_ratio: f64,
        end_ratio: f64,
    ) -> Vec<f32> {
        let ch = self.channels;
        let total_frames = interleaved_pcm.len() / ch;
        if total_frames == 0 {
            return Vec::new();
        }
        let aligned_pcm = &interleaved_pcm[..total_frames * ch];

        self.reset();

        let in_lat = self.stretch.input_latency();
        let out_lat = self.stretch.output_latency();

        // Pre-compute chunk plan so fractional frame lengths accumulate with zero drift.
        let mut chunks: Vec<(usize, usize, usize)> = Vec::new();
        let mut total_out_frames = 0usize;
        let mut out_acc = 0.0f64;
        let mut cursor = 0usize;

        while cursor < total_frames {
            let remaining = total_frames - cursor;
            let in_chunk = if remaining <= RAMP_CHUNK_FRAMES + (RAMP_CHUNK_FRAMES / 2) {
                remaining
            } else {
                RAMP_CHUNK_FRAMES
            };
            let mid_progress = ((cursor as f64) + 0.5 * (in_chunk as f64)) / (total_frames as f64);
            let ratio = compute_tempo_ramp_ratio(start_ratio, end_ratio, mid_progress);
            let exact_out = (in_chunk as f64) / ratio + out_acc;
            let out_chunk = (exact_out.round() as usize).max(1);
            out_acc = exact_out - (out_chunk as f64);

            chunks.push((cursor, in_chunk, out_chunk));
            total_out_frames += out_chunk;
            cursor += in_chunk;
        }

        if total_frames > in_lat && total_out_frames >= out_lat.saturating_mul(2) && out_lat > 0 {
            let initial_ratio = compute_tempo_ramp_ratio(start_ratio, end_ratio, 0.0);
            self.stretch
                .seek(&aligned_pcm[..in_lat * ch], initial_ratio);

            let mut rendered = Vec::with_capacity(total_out_frames * ch);
            let mut in_buf = Vec::new();

            for &(chunk_start, in_chunk, out_chunk) in &chunks {
                in_buf.resize(in_chunk * ch, 0.0);
                let src_start_frame = chunk_start + in_lat;
                let available_frames = total_frames.saturating_sub(src_start_frame).min(in_chunk);
                if available_frames > 0 {
                    let src_offset = src_start_frame * ch;
                    let copy_len = available_frames * ch;
                    in_buf[..copy_len]
                        .copy_from_slice(&aligned_pcm[src_offset..src_offset + copy_len]);
                }
                if available_frames < in_chunk {
                    in_buf[available_frames * ch..].fill(0.0);
                }

                let start_len = rendered.len();
                rendered.resize(start_len + out_chunk * ch, 0.0);
                self.stretch.process(&in_buf, &mut rendered[start_len..]);
            }

            // Mirror SignalsmithStretch::exact() pre-roll folding and latency shift.
            let fold_frames = out_lat.min(total_out_frames.saturating_sub(out_lat));
            for i in 0..fold_frames {
                let dst_base = (i + out_lat) * ch;
                let src_base = (out_lat - 1 - i) * ch;
                for c in 0..ch {
                    rendered[dst_base + c] -= rendered[src_base + c];
                }
            }
            rendered.copy_within(out_lat * ch.., 0);

            let tail_offset = (total_out_frames - out_lat) * ch;
            self.stretch.flush(&mut rendered[tail_offset..]);
            return rendered;
        }

        // Short-buffer fallback: process padded input + flush, then trim pre-roll latency.
        let mut rendered = Vec::with_capacity((total_out_frames + out_lat) * ch);
        let mut in_buf = Vec::new();
        for &(chunk_start, in_chunk, out_chunk) in &chunks {
            in_buf.clear();
            in_buf.extend_from_slice(&aligned_pcm[chunk_start * ch..(chunk_start + in_chunk) * ch]);
            let start_len = rendered.len();
            rendered.resize(start_len + out_chunk * ch, 0.0);
            self.stretch.process(&in_buf, &mut rendered[start_len..]);
        }
        if in_lat > 0 {
            let zeros = vec![0.0f32; in_lat * ch];
            let pad_out = ((in_lat as f64) / compute_tempo_ramp_ratio(start_ratio, end_ratio, 1.0))
                .round()
                .max(1.0) as usize;
            let start_len = rendered.len();
            rendered.resize(start_len + pad_out * ch, 0.0);
            self.stretch.process(&zeros, &mut rendered[start_len..]);
        }
        if out_lat > 0 {
            let start_len = rendered.len();
            rendered.resize(start_len + out_lat * ch, 0.0);
            self.stretch.flush(&mut rendered[start_len..]);
        }

        let skip = out_lat.min(rendered.len() / ch) * ch;
        let available = (rendered.len() - skip) / ch;
        let keep = available.min(total_out_frames);
        let mut out = vec![0.0f32; total_out_frames * ch];
        out[..keep * ch].copy_from_slice(&rendered[skip..skip + keep * ch]);
        out
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn rms(samples: &[f32]) -> f64 {
        if samples.is_empty() {
            return 0.0;
        }
        let sum_sq: f64 = samples
            .iter()
            .map(|&s| {
                let v = f64::from(s);
                v * v
            })
            .sum();
        (sum_sq / (samples.len() as f64)).sqrt()
    }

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

    #[test]
    fn stretcher_process_block_and_tempo_ramped_pcm_produce_finite_nonzero_audio() {
        let sample_rate = 44_100u32;
        let channels = 2u32;
        let frames = 44_100usize; // 1.0s stereo 440 Hz tone
        let mut input = Vec::with_capacity(frames * channels as usize);
        for i in 0..frames {
            let s = 0.4 * ((2.0 * PI * 440.0 * (i as f64) / f64::from(sample_rate)).sin() as f32);
            input.push(s);
            input.push(s);
        }

        let mut stretcher = SignalsmithTempoStretcher::new(channels, sample_rate);
        assert_eq!(stretcher.channels(), 2);
        assert_eq!(stretcher.sample_rate(), 44_100);

        // Slower start_ratio (0.94 -> 1.0) produces more output frames than input frames.
        let slower = stretcher.render_tempo_ramped_pcm(&input, 0.94, 1.0);
        assert_eq!(slower.len() % 2, 0);
        let slower_frames = slower.len() / 2;
        assert!(
            slower_frames > frames,
            "expected slower ramp output frames ({slower_frames}) > input ({frames})"
        );
        assert!(slower.iter().all(|s| s.is_finite()));
        assert!(
            rms(&slower) > 0.1,
            "expected non-zero RMS energy, got {}",
            rms(&slower)
        );

        // Faster start_ratio (1.06 -> 1.0) produces fewer output frames than input frames.
        let faster = stretcher.render_tempo_ramped_pcm(&input, 1.06, 1.0);
        assert_eq!(faster.len() % 2, 0);
        let faster_frames = faster.len() / 2;
        assert!(
            faster_frames < frames,
            "expected faster ramp output frames ({faster_frames}) < input ({frames})"
        );
        assert!(faster.iter().all(|s| s.is_finite()));
        assert!(rms(&faster) > 0.1);

        // Direct block streaming works and resets cleanly.
        stretcher.reset();
        let mut block_out = Vec::new();
        for chunk in input.chunks(1024 * 2) {
            let in_frames = chunk.len() / 2;
            let out_frames = ((in_frames as f64) / 0.96).round() as usize;
            block_out.extend(stretcher.process_block(chunk, out_frames));
        }
        assert!(block_out.iter().all(|s| s.is_finite()));
        assert!(rms(&block_out) > 0.05);
    }
}
