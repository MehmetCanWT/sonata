//! Pure-Rust DSP and feature extraction helpers for Sonata Automix.
//!
//! 1. **FFT & STFT**: Iterative radix-2 Cooley-Tukey FFT, periodic Hann windowing, and
//!    resampling/downmixing utilities without external native dependencies.
//! 2. **Model Spectrograms**: Computes 128-bin Slaney log-Mel spectrograms (`22050 Hz`,
//!    `n_fft=1024`, `hop=441`) for Beat This and stereo STFT magnitudes (`44100 Hz`,
//!    `n_fft=4096`, `hop=1024`) for Open-Unmix `umxhq`.
//! 3. **Post-Processing**: Decodes beat/downbeat activations (sigmoid, peak picking, median IBI
//!    with 60–180 BPM octave folding, downbeat snapping), 150–4500 Hz vocal-activity envelopes,
//!    intro/outro bounds, and track RMS loudness in dBFS.

use std::f64::consts::PI;
use std::sync::OnceLock;

/// Sample rate expected by `CPJKU/beat_this`.
pub const BEAT_THIS_SAMPLE_RATE: u32 = 22_050;
/// FFT window size used for `CPJKU/beat_this` Mel spectrograms.
pub const BEAT_THIS_N_FFT: usize = 1_024;
/// STFT hop length in samples at 22,050 Hz (50 frames/sec).
pub const BEAT_THIS_HOP_LENGTH: usize = 441;
/// Number of Mel filterbank bins expected by `CPJKU/beat_this`.
pub const BEAT_THIS_N_MELS: usize = 128;
/// Lower frequency bound for `CPJKU/beat_this` Mel filterbank (Hz).
pub const BEAT_THIS_F_MIN_HZ: f64 = 30.0;
/// Upper frequency bound for `CPJKU/beat_this` Mel filterbank (Hz).
pub const BEAT_THIS_F_MAX_HZ: f64 = 11_000.0;
/// Frame rate of `CPJKU/beat_this` activations (`22050 / 441 = 50.0` fps).
pub const BEAT_THIS_FPS: f64 = 50.0;

/// Sample rate expected by `sigsep/open-unmix-pytorch` (`umxhq`).
pub const UMXHQ_SAMPLE_RATE: u32 = 44_100;
/// FFT window size used for `umxhq` stereo STFT magnitudes.
pub const UMXHQ_N_FFT: usize = 4_096;
/// STFT hop length in samples for `umxhq`.
pub const UMXHQ_HOP_LENGTH: usize = 1_024;
/// One-sided STFT frequency bin count for `umxhq` (`4096 / 2 + 1`).
pub const UMXHQ_FREQ_BINS: usize = UMXHQ_N_FFT / 2 + 1;

/// Resolution in seconds of the persisted vocal-activity envelope.
pub const VOCAL_ACTIVITY_HOP_SECS: f64 = 1.0;
/// Lower vocal formant/presence band limit in Hz.
pub const VOCAL_BAND_MIN_HZ: f64 = 150.0;
/// Upper vocal formant/presence band limit in Hz.
pub const VOCAL_BAND_MAX_HZ: f64 = 4_500.0;

const MIN_NORM_BPM: f64 = 60.0;
const MAX_NORM_BPM: f64 = 180.0;
const VOCAL_ACTIVE_THRESHOLD: f32 = 0.25;

/// Decoded beat timestamps, downbeat timestamps, and octave-normalized BPM.
#[derive(Debug, Clone, PartialEq)]
pub struct DecodedBeats {
    pub beats: Vec<f64>,
    pub downbeats: Vec<f64>,
    pub bpm: Option<f64>,
}

#[derive(Debug, Clone, Copy, Default)]
struct Complex {
    re: f64,
    im: f64,
}

impl Complex {
    #[inline]
    fn new(re: f64, im: f64) -> Self {
        Self { re, im }
    }

    #[inline]
    fn mag(self) -> f64 {
        self.re.hypot(self.im)
    }
}

/// Computes a periodic Hann window of length `n` (`0.5 * (1 - cos(2*pi*i/n))`).
pub fn hann_window(n: usize) -> Vec<f32> {
    if n == 0 {
        return Vec::new();
    }
    let denom = n as f64;
    (0..n)
        .map(|i| {
            let phase = (2.0 * PI * (i as f64)) / denom;
            (0.5 * (1.0 - phase.cos())) as f32
        })
        .collect()
}

/// Performs an in-place iterative radix-2 Cooley-Tukey forward FFT on `buf`.
///
/// # Panics
///
/// Panics if `buf.len()` is not a power of two.
fn fft_radix2_in_place(buf: &mut [Complex], twiddles: &[Complex]) {
    let n = buf.len();
    assert!(n.is_power_of_two(), "FFT length must be a power of two");
    if n <= 1 {
        return;
    }

    // Bit-reversal permutation.
    let mut j = 0usize;
    for i in 1..n {
        let mut bit = n >> 1;
        while j & bit != 0 {
            j ^= bit;
            bit >>= 1;
        }
        j ^= bit;
        if i < j {
            buf.swap(i, j);
        }
    }

    // Cooley-Tukey butterfly stages.
    let mut len = 2usize;
    while len <= n {
        let half = len >> 1;
        let step = n / len;
        for start in (0..n).step_by(len) {
            for k in 0..half {
                let w = twiddles[k * step];
                let a = buf[start + k];
                let b = buf[start + k + half];
                let t = Complex::new(b.re * w.re - b.im * w.im, b.re * w.im + b.im * w.re);
                buf[start + k] = Complex::new(a.re + t.re, a.im + t.im);
                buf[start + k + half] = Complex::new(a.re - t.re, a.im - t.im);
            }
        }
        len <<= 1;
    }
}

fn build_twiddles(n: usize) -> Vec<Complex> {
    let half = n / 2;
    (0..half)
        .map(|k| {
            let angle = -2.0 * PI * (k as f64) / (n as f64);
            Complex::new(angle.cos(), angle.sin())
        })
        .collect()
}

/// Computes one-sided FFT magnitudes (`n_fft / 2 + 1` bins) for a real windowed frame.
pub fn rfft_magnitudes(frame: &[f32], window: &[f32], n_fft: usize) -> Vec<f32> {
    assert!(n_fft.is_power_of_two() && n_fft >= 2);
    let twiddles = build_twiddles(n_fft);
    let mut scratch = vec![Complex::default(); n_fft];
    let mut out = vec![0.0f32; n_fft / 2 + 1];
    rfft_magnitudes_into(frame, window, &twiddles, &mut scratch, &mut out);
    out
}

fn rfft_magnitudes_into(
    frame: &[f32],
    window: &[f32],
    twiddles: &[Complex],
    scratch: &mut [Complex],
    out: &mut [f32],
) {
    let n_fft = scratch.len();
    for (i, slot) in scratch.iter_mut().enumerate() {
        let sample = frame.get(i).copied().unwrap_or(0.0);
        let win = window.get(i).copied().unwrap_or(1.0);
        *slot = Complex::new(f64::from(sample * win), 0.0);
    }
    fft_radix2_in_place(scratch, twiddles);
    let bins = n_fft / 2 + 1;
    for (k, dest) in out.iter_mut().take(bins).enumerate() {
        *dest = scratch[k].mag() as f32;
    }
}

#[inline]
fn hz_to_mel_slaney(freq_hz: f64) -> f64 {
    const F_SP: f64 = 200.0 / 3.0;
    const MIN_LOG_HZ: f64 = 1000.0;
    const MIN_LOG_MEL: f64 = MIN_LOG_HZ / F_SP;
    let logstep = 6.4_f64.ln() / 27.0;
    if freq_hz >= MIN_LOG_HZ {
        MIN_LOG_MEL + (freq_hz / MIN_LOG_HZ).ln() / logstep
    } else {
        freq_hz / F_SP
    }
}

#[inline]
fn mel_to_hz_slaney(mel: f64) -> f64 {
    const F_SP: f64 = 200.0 / 3.0;
    const MIN_LOG_HZ: f64 = 1000.0;
    const MIN_LOG_MEL: f64 = MIN_LOG_HZ / F_SP;
    let logstep = 6.4_f64.ln() / 27.0;
    if mel >= MIN_LOG_MEL {
        MIN_LOG_HZ * (logstep * (mel - MIN_LOG_MEL)).exp()
    } else {
        F_SP * mel
    }
}

/// Builds a Slaney-normalized triangular Mel filterbank matrix `[n_mels, n_fft / 2 + 1]`.
pub fn build_mel_filterbank(
    sample_rate: u32,
    n_fft: usize,
    n_mels: usize,
    f_min_hz: f64,
    f_max_hz: f64,
) -> Vec<f32> {
    let n_freqs = n_fft / 2 + 1;
    if n_mels == 0 || sample_rate == 0 || n_fft == 0 {
        return Vec::new();
    }
    let nyquist = f64::from(sample_rate) * 0.5;
    let f_lo = f_min_hz.max(0.0);
    let f_hi = f_max_hz.min(nyquist).max(f_lo + 1.0);

    let mel_lo = hz_to_mel_slaney(f_lo);
    let mel_hi = hz_to_mel_slaney(f_hi);
    let mel_points: Vec<f64> = (0..=(n_mels + 1))
        .map(|i| mel_lo + (mel_hi - mel_lo) * (i as f64) / ((n_mels + 1) as f64))
        .map(mel_to_hz_slaney)
        .collect();

    let fft_freqs: Vec<f64> = (0..n_freqs)
        .map(|k| (k as f64) * f64::from(sample_rate) / (n_fft as f64))
        .collect();

    let mut bank = vec![0.0f32; n_mels * n_freqs];
    for m in 0..n_mels {
        let f_left = mel_points[m];
        let f_center = mel_points[m + 1];
        let f_right = mel_points[m + 2];
        let width_l = (f_center - f_left).max(1e-12);
        let width_r = (f_right - f_center).max(1e-12);
        let enorm = 2.0 / (f_right - f_left).max(1e-12);
        let row = &mut bank[m * n_freqs..(m + 1) * n_freqs];
        for (k, &freq) in fft_freqs.iter().enumerate() {
            let lower = (freq - f_left) / width_l;
            let upper = (f_right - freq) / width_r;
            let weight = lower.min(upper).max(0.0) * enorm;
            row[k] = weight as f32;
        }
    }
    bank
}

struct BeatThisTables {
    window: Vec<f32>,
    twiddles: Vec<Complex>,
    sparse_mel: Vec<(usize, Vec<f32>)>,
}

struct UmxhqTables {
    window: Vec<f32>,
    twiddles: Vec<Complex>,
}

fn beat_this_tables() -> &'static BeatThisTables {
    static TABLES: OnceLock<BeatThisTables> = OnceLock::new();
    TABLES.get_or_init(|| {
        let n_freqs = BEAT_THIS_N_FFT / 2 + 1;
        let dense = build_mel_filterbank(
            BEAT_THIS_SAMPLE_RATE,
            BEAT_THIS_N_FFT,
            BEAT_THIS_N_MELS,
            BEAT_THIS_F_MIN_HZ,
            BEAT_THIS_F_MAX_HZ,
        );
        let mut sparse_mel = Vec::with_capacity(BEAT_THIS_N_MELS);
        for m in 0..BEAT_THIS_N_MELS {
            let row = &dense[m * n_freqs..(m + 1) * n_freqs];
            let first = row.iter().position(|&w| w != 0.0);
            let last = row.iter().rposition(|&w| w != 0.0);
            match (first, last) {
                (Some(s), Some(e)) => sparse_mel.push((s, row[s..=e].to_vec())),
                _ => sparse_mel.push((0, Vec::new())),
            }
        }
        BeatThisTables {
            window: hann_window(BEAT_THIS_N_FFT),
            twiddles: build_twiddles(BEAT_THIS_N_FFT),
            sparse_mel,
        }
    })
}

fn umxhq_tables() -> &'static UmxhqTables {
    static TABLES: OnceLock<UmxhqTables> = OnceLock::new();
    TABLES.get_or_init(|| UmxhqTables {
        window: hann_window(UMXHQ_N_FFT),
        twiddles: build_twiddles(UMXHQ_N_FFT),
    })
}

/// Computes Beat This log-Mel spectrogram (`22050 Hz`, `n_fft=1024`, `hop=441`, `128` Mel bins,
/// `ln(1 + 1000 * mel)`), returning `(row_major_mel, num_frames)`.
pub fn compute_beat_this_mel(mono_22050: &[f32]) -> (Vec<f32>, usize) {
    if mono_22050.is_empty() {
        return (Vec::new(), 0);
    }

    let pad = BEAT_THIS_N_FFT / 2;
    let padded_len = mono_22050.len() + 2 * pad;
    let mut padded = vec![0.0f32; padded_len];
    padded[pad..pad + mono_22050.len()].copy_from_slice(mono_22050);

    let num_frames = (padded_len - BEAT_THIS_N_FFT) / BEAT_THIS_HOP_LENGTH + 1;
    let n_freqs = BEAT_THIS_N_FFT / 2 + 1;
    let tables = beat_this_tables();

    let mut scratch = vec![Complex::default(); BEAT_THIS_N_FFT];
    let mut mag_frame = vec![0.0f32; n_freqs];
    let mut mel_out = Vec::with_capacity(num_frames * BEAT_THIS_N_MELS);

    for frame_idx in 0..num_frames {
        let start = frame_idx * BEAT_THIS_HOP_LENGTH;
        let frame = &padded[start..start + BEAT_THIS_N_FFT];
        rfft_magnitudes_into(
            frame,
            &tables.window,
            &tables.twiddles,
            &mut scratch,
            &mut mag_frame,
        );

        for (start_bin, weights) in &tables.sparse_mel {
            let mut acc = 0.0f64;
            for (&mag, &w) in mag_frame[*start_bin..*start_bin + weights.len()]
                .iter()
                .zip(weights.iter())
            {
                acc += f64::from(mag) * f64::from(w);
            }
            let log_mel = (1.0 + 1_000.0 * acc.max(0.0)).ln() as f32;
            mel_out.push(log_mel);
        }
    }

    (mel_out, num_frames)
}

/// Computes interleaved-input stereo STFT magnitudes (`44100 Hz`, `n_fft=4096`, `hop=1024`,
/// `2049` bins) laid out as `[1, frames, 2, 2049]`, returning `(mag_data, frames)`.
pub fn compute_umxhq_stft_mag(stereo_44100: &[f32]) -> (Vec<f32>, usize) {
    let total_samples = stereo_44100.len() / 2;
    if total_samples == 0 {
        return (Vec::new(), 0);
    }

    let pad = UMXHQ_N_FFT / 2;
    let padded_len = total_samples + 2 * pad;
    let mut left = vec![0.0f32; padded_len];
    let mut right = vec![0.0f32; padded_len];
    for i in 0..total_samples {
        left[pad + i] = stereo_44100[i * 2];
        right[pad + i] = stereo_44100[i * 2 + 1];
    }

    let num_frames = (padded_len - UMXHQ_N_FFT) / UMXHQ_HOP_LENGTH + 1;
    let tables = umxhq_tables();
    let mut scratch = vec![Complex::default(); UMXHQ_N_FFT];
    let mut mag_out = vec![0.0f32; num_frames * 2 * UMXHQ_FREQ_BINS];

    for frame_idx in 0..num_frames {
        let start = frame_idx * UMXHQ_HOP_LENGTH;
        let base_out = frame_idx * 2 * UMXHQ_FREQ_BINS;
        rfft_magnitudes_into(
            &left[start..start + UMXHQ_N_FFT],
            &tables.window,
            &tables.twiddles,
            &mut scratch,
            &mut mag_out[base_out..base_out + UMXHQ_FREQ_BINS],
        );
        rfft_magnitudes_into(
            &right[start..start + UMXHQ_N_FFT],
            &tables.window,
            &tables.twiddles,
            &mut scratch,
            &mut mag_out[base_out + UMXHQ_FREQ_BINS..base_out + 2 * UMXHQ_FREQ_BINS],
        );
    }

    (mag_out, num_frames)
}

#[inline]
fn sigmoid(x: f32) -> f32 {
    if !x.is_finite() {
        return 0.0;
    }
    1.0 / (1.0 + (-x).exp())
}

fn pick_activation_peaks(
    probs: &[f32],
    fps: f64,
    threshold: f32,
    local_radius_secs: f64,
    min_spacing_secs: f64,
) -> Vec<f64> {
    if probs.is_empty() || !fps.is_finite() || fps <= 0.0 {
        return Vec::new();
    }
    let radius = (local_radius_secs * fps).round().max(1.0) as usize;
    let mut candidates: Vec<(usize, f32)> = Vec::new();

    for (idx, &p) in probs.iter().enumerate() {
        if !p.is_finite() || p < threshold {
            continue;
        }
        let lo = idx.saturating_sub(radius);
        let hi = (idx + radius).min(probs.len() - 1);
        let is_local_max = probs[lo..=hi].iter().enumerate().all(|(offset, &other)| {
            let neighbor_idx = lo + offset;
            if neighbor_idx == idx {
                true
            } else if neighbor_idx < idx {
                p > other
            } else {
                p >= other
            }
        });
        if is_local_max {
            candidates.push((idx, p));
        }
    }

    // Greedy non-maximum suppression prioritizing strongest activations.
    candidates.sort_by(|a, b| b.1.total_cmp(&a.1).then_with(|| a.0.cmp(&b.0)));

    let mut chosen_times: Vec<f64> = Vec::with_capacity(candidates.len());
    for (idx, _) in candidates {
        let time = (idx as f64) / fps;
        if chosen_times
            .iter()
            .all(|&existing| (existing - time).abs() >= min_spacing_secs)
        {
            chosen_times.push(time);
        }
    }
    chosen_times.sort_by(f64::total_cmp);
    chosen_times
}

fn normalize_bpm_octave(raw_bpm: f64) -> Option<f64> {
    if !raw_bpm.is_finite() || raw_bpm <= 0.0 {
        return None;
    }
    let mut bpm = raw_bpm;
    while bpm < MIN_NORM_BPM {
        bpm *= 2.0;
    }
    while bpm > MAX_NORM_BPM {
        bpm *= 0.5;
    }
    Some(bpm)
}

/// Decodes Beat This frame-level logits into beat/downbeat timestamps and an octave-normalized
/// BPM (`60.0..=180.0`) via sigmoid, peak picking, median IBI, and downbeat snapping.
pub fn decode_beat_this_activations(
    beat_logits: &[f32],
    downbeat_logits: &[f32],
    fps: f64,
) -> DecodedBeats {
    if beat_logits.is_empty() || !fps.is_finite() || fps <= 0.0 {
        return DecodedBeats {
            beats: Vec::new(),
            downbeats: Vec::new(),
            bpm: None,
        };
    }

    let beat_probs: Vec<f32> = beat_logits.iter().copied().map(sigmoid).collect();
    let downbeat_probs: Vec<f32> = downbeat_logits.iter().copied().map(sigmoid).collect();

    let beats = pick_activation_peaks(&beat_probs, fps, 0.5, 0.06, 0.25);
    let raw_downbeats = pick_activation_peaks(&downbeat_probs, fps, 0.5, 0.08, 0.45);

    // Snap each downbeat peak to the nearest beat within 120 ms when aligned.
    let mut downbeats: Vec<f64> = Vec::with_capacity(raw_downbeats.len());
    for db in raw_downbeats {
        let snapped = beats
            .iter()
            .copied()
            .min_by(|a, b| (a - db).abs().total_cmp(&(b - db).abs()))
            .filter(|&nearest| (nearest - db).abs() <= 0.12)
            .unwrap_or(db);
        if downbeats
            .last()
            .is_none_or(|&prev| (snapped - prev).abs() >= 0.25)
        {
            downbeats.push(snapped);
        }
    }

    let mut ibis: Vec<f64> = beats
        .windows(2)
        .filter_map(|pair| {
            let dt = pair[1] - pair[0];
            (dt > 0.15 && dt < 2.5).then_some(dt)
        })
        .collect();

    let bpm = if ibis.is_empty() {
        None
    } else {
        ibis.sort_by(f64::total_cmp);
        let mid = ibis.len() / 2;
        let median_ibi = if ibis.len().is_multiple_of(2) {
            0.5 * (ibis[mid - 1] + ibis[mid])
        } else {
            ibis[mid]
        };
        normalize_bpm_octave(60.0 / median_ibi)
    };

    DecodedBeats {
        beats,
        downbeats,
        bpm,
    }
}

/// Computes a `[0.0, 1.0]` vocal-to-mix RMS ratio envelope in the `150..=4500 Hz` band
/// binned at `hop_secs` (typically `1.0` second per bin).
pub fn compute_vocal_activity_envelope(
    mix_mag: &[f32],
    vocals_mag: &[f32],
    frames: usize,
    sample_rate: u32,
    hop_length: usize,
    hop_secs: f64,
) -> Vec<f32> {
    if frames == 0
        || sample_rate == 0
        || hop_length == 0
        || !hop_secs.is_finite()
        || hop_secs < 0.005
    {
        return Vec::new();
    }
    let Some(expected_len) = frames
        .checked_mul(2)
        .and_then(|n| n.checked_mul(UMXHQ_FREQ_BINS))
    else {
        return Vec::new();
    };
    if mix_mag.len() < expected_len || vocals_mag.len() < expected_len {
        return Vec::new();
    }

    let n_fft = (UMXHQ_FREQ_BINS - 1) * 2;
    let bin_lo = ((VOCAL_BAND_MIN_HZ * (n_fft as f64)) / f64::from(sample_rate)).ceil() as usize;
    let bin_hi = (((VOCAL_BAND_MAX_HZ * (n_fft as f64)) / f64::from(sample_rate)).floor() as usize)
        .min(UMXHQ_FREQ_BINS - 1);
    if bin_lo > bin_hi {
        return Vec::new();
    }

    let frame_secs = (hop_length as f64) / f64::from(sample_rate);
    let total_secs = (frames as f64) * frame_secs;
    let raw_bins = (total_secs / hop_secs).ceil();
    if !raw_bins.is_finite() || raw_bins < 0.0 || raw_bins > 65_536.0 {
        return Vec::new();
    }
    let num_bins = (raw_bins as usize).clamp(1, 65_536);

    let mut mix_sq = vec![0.0f64; num_bins];
    let mut vocal_sq = vec![0.0f64; num_bins];

    for frame_idx in 0..frames {
        let bin = (((frame_idx as f64) * frame_secs) / hop_secs).floor() as usize;
        let out_bin = bin.min(num_bins - 1);
        let frame_base = frame_idx * 2 * UMXHQ_FREQ_BINS;
        for ch in 0..2 {
            let ch_base = frame_base + ch * UMXHQ_FREQ_BINS;
            for k in bin_lo..=bin_hi {
                let m = f64::from(mix_mag[ch_base + k]);
                let v = f64::from(vocals_mag[ch_base + k]);
                if m.is_finite() {
                    mix_sq[out_bin] += m * m;
                }
                if v.is_finite() {
                    vocal_sq[out_bin] += v * v;
                }
            }
        }
    }

    mix_sq
        .iter()
        .zip(vocal_sq.iter())
        .map(|(&m, &v)| {
            if m <= 1e-12 {
                0.0
            } else {
                ((v / m).sqrt()).clamp(0.0, 1.0) as f32
            }
        })
        .collect()
}

/// Estimates `(intro_end_secs, outro_start_secs)` from mono PCM energy and vocal activity.
pub fn detect_intro_outro_bounds(
    mono_pcm: &[f32],
    sample_rate: u32,
    vocal_activity: &[f32],
    vocal_hop_secs: f64,
    duration_secs: f64,
) -> (Option<f64>, Option<f64>) {
    if mono_pcm.is_empty()
        || sample_rate == 0
        || !duration_secs.is_finite()
        || duration_secs < 4.0
        || !vocal_hop_secs.is_finite()
        || vocal_hop_secs <= 0.0
    {
        return (None, None);
    }

    let hop_samples = ((f64::from(sample_rate) * vocal_hop_secs).round() as usize).max(1);
    let rms_bins: Vec<f64> = mono_pcm
        .chunks(hop_samples)
        .map(|chunk| {
            let mean_sq = chunk
                .iter()
                .map(|&s| {
                    let v = f64::from(s);
                    v * v
                })
                .sum::<f64>()
                / (chunk.len() as f64);
            mean_sq.sqrt()
        })
        .collect();

    if rms_bins.is_empty() {
        return (None, None);
    }

    let mut non_silent: Vec<f64> = rms_bins.iter().copied().filter(|&v| v > 1e-5).collect();
    let active_rms = if non_silent.is_empty() {
        0.0
    } else {
        non_silent.sort_by(f64::total_cmp);
        let idx = ((non_silent.len() as f64) * 0.70) as usize;
        non_silent[idx.min(non_silent.len() - 1)]
    };

    let intro_limit_secs = (duration_secs * 0.45).min(60.0);
    let intro_limit_bin = ((intro_limit_secs / vocal_hop_secs).ceil() as usize).min(rms_bins.len());

    let first_vocal_bin = vocal_activity
        .iter()
        .take(intro_limit_bin)
        .position(|&v| v >= VOCAL_ACTIVE_THRESHOLD);

    let intro_end_secs = if let Some(bin) = first_vocal_bin {
        Some(((bin as f64) * vocal_hop_secs).min(intro_limit_secs))
    } else if active_rms > 0.0 {
        let energy_bin = rms_bins
            .iter()
            .take(intro_limit_bin)
            .position(|&r| r >= active_rms * 0.35);
        energy_bin.map(|bin| ((bin as f64) * vocal_hop_secs).min(intro_limit_secs))
    } else {
        None
    };

    let outro_min_secs = (duration_secs * 0.55).max(duration_secs - 60.0);
    let outro_min_bin = ((outro_min_secs / vocal_hop_secs).floor() as usize).min(rms_bins.len());

    let last_vocal_bin = vocal_activity
        .iter()
        .enumerate()
        .skip(outro_min_bin.min(vocal_activity.len()))
        .rfind(|(_, &v)| v >= VOCAL_ACTIVE_THRESHOLD)
        .map(|(idx, _)| idx);

    let mut outro_start_secs = if let Some(bin) = last_vocal_bin {
        Some((((bin + 1) as f64) * vocal_hop_secs).min(duration_secs))
    } else if active_rms > 0.0 {
        let last_active_bin = rms_bins
            .iter()
            .enumerate()
            .skip(outro_min_bin)
            .rfind(|(_, &r)| r >= active_rms * 0.35)
            .map(|(idx, _)| idx);
        last_active_bin.map(|bin| (((bin + 1) as f64) * vocal_hop_secs).min(duration_secs))
    } else {
        None
    };

    if let (Some(intro), Some(outro)) = (intro_end_secs, outro_start_secs) {
        if outro < intro {
            outro_start_secs = Some(intro);
        }
    }

    (intro_end_secs, outro_start_secs)
}

/// Computes overall RMS loudness in dBFS clamped to `[-100.0, 0.0]`.
pub fn compute_rms_db(pcm: &[f32]) -> f64 {
    if pcm.is_empty() {
        return -100.0;
    }
    let sum_sq: f64 = pcm
        .iter()
        .filter(|s| s.is_finite())
        .map(|&s| {
            let v = f64::from(s);
            v * v
        })
        .sum();
    let rms = (sum_sq / (pcm.len() as f64)).sqrt();
    if rms <= 1e-10 {
        -100.0
    } else {
        (20.0 * rms.log10()).clamp(-100.0, 0.0)
    }
}

/// Downmixes interleaved multi-channel PCM to mono and linearly resamples to `dst_rate`.
pub fn downmix_and_resample_mono(
    pcm: &[f32],
    src_rate: u32,
    src_channels: u16,
    dst_rate: u32,
) -> Vec<f32> {
    let ch = usize::from(src_channels.max(1));
    let frames = pcm.len() / ch;
    if frames == 0 || src_rate == 0 || dst_rate == 0 {
        return Vec::new();
    }

    let mono: Vec<f32> = if ch == 1 {
        pcm.to_vec()
    } else {
        let inv_ch = 1.0 / (ch as f32);
        (0..frames)
            .map(|i| {
                let base = i * ch;
                pcm[base..base + ch].iter().copied().sum::<f32>() * inv_ch
            })
            .collect()
    };

    if src_rate == dst_rate {
        return mono;
    }

    resample_mono_linear(&mono, src_rate, dst_rate)
}

/// Converts interleaved PCM to stereo (2 channels) and linearly resamples to `dst_rate`.
pub fn convert_and_resample_stereo(
    pcm: &[f32],
    src_rate: u32,
    src_channels: u16,
    dst_rate: u32,
) -> Vec<f32> {
    let ch = usize::from(src_channels.max(1));
    let frames = pcm.len() / ch;
    if frames == 0 || src_rate == 0 || dst_rate == 0 {
        return Vec::new();
    }

    if ch == 2 && src_rate == dst_rate {
        return pcm[..frames * 2].to_vec();
    }

    let mut left = Vec::with_capacity(frames);
    let mut right = Vec::with_capacity(frames);
    for i in 0..frames {
        let base = i * ch;
        if ch == 1 {
            let s = pcm[base];
            left.push(s);
            right.push(s);
        } else {
            left.push(pcm[base]);
            right.push(pcm[base + 1]);
        }
    }

    let (l_res, r_res) = if src_rate == dst_rate {
        (left, right)
    } else {
        (
            resample_mono_linear(&left, src_rate, dst_rate),
            resample_mono_linear(&right, src_rate, dst_rate),
        )
    };

    let out_frames = l_res.len().min(r_res.len());
    let mut interleaved = Vec::with_capacity(out_frames * 2);
    for i in 0..out_frames {
        interleaved.push(l_res[i]);
        interleaved.push(r_res[i]);
    }
    interleaved
}

fn resample_mono_linear(input: &[f32], src_rate: u32, dst_rate: u32) -> Vec<f32> {
    if input.is_empty() || src_rate == 0 || dst_rate == 0 {
        return Vec::new();
    }
    if src_rate == dst_rate {
        return input.to_vec();
    }
    let ratio = f64::from(src_rate) / f64::from(dst_rate);
    let out_len =
        (((input.len() as f64) * f64::from(dst_rate)) / f64::from(src_rate)).round() as usize;
    let out_len = out_len.max(1);
    let last_idx = input.len() - 1;
    (0..out_len)
        .map(|i| {
            let pos = (i as f64) * ratio;
            let idx0 = (pos.floor() as usize).min(last_idx);
            let idx1 = (idx0 + 1).min(last_idx);
            let frac = (pos - (idx0 as f64)) as f32;
            input[idx0] * (1.0 - frac) + input[idx1] * frac
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rfft_detects_pure_sine_bin() {
        let n_fft = 1024;
        let bin = 32usize;
        let sample_rate = 22_050.0;
        let freq = (bin as f64) * sample_rate / (n_fft as f64);
        let signal: Vec<f32> = (0..n_fft)
            .map(|i| ((2.0 * PI * freq * (i as f64)) / sample_rate).sin() as f32)
            .collect();
        let window = hann_window(n_fft);
        let mags = rfft_magnitudes(&signal, &window, n_fft);
        assert_eq!(mags.len(), n_fft / 2 + 1);

        let peak_bin = mags
            .iter()
            .enumerate()
            .max_by(|a, b| a.1.total_cmp(b.1))
            .map(|(idx, _)| idx)
            .expect("peak bin");
        assert_eq!(peak_bin, bin);
    }

    #[test]
    fn beat_this_mel_produces_expected_shape_and_finite_values() {
        // 1.0 second of 22050 Hz sine wave -> 51 frames (center padded: 22050 + 1024 - 1024) / 441 + 1
        let samples: Vec<f32> = (0..BEAT_THIS_SAMPLE_RATE as usize)
            .map(|i| {
                (2.0 * PI * 440.0 * (i as f64) / f64::from(BEAT_THIS_SAMPLE_RATE)).sin() as f32
            })
            .collect();
        let (mel, frames) = compute_beat_this_mel(&samples);
        assert_eq!(frames, 51);
        assert_eq!(mel.len(), frames * BEAT_THIS_N_MELS);
        assert!(mel.iter().all(|v| v.is_finite() && *v >= 0.0));
        assert!(mel.iter().any(|&v| v > 1.0));
    }

    #[test]
    fn umxhq_stft_mag_produces_expected_stereo_shape() {
        // 1.0 second of 44100 Hz interleaved stereo -> 45 frames
        let mut stereo = Vec::with_capacity((UMXHQ_SAMPLE_RATE as usize) * 2);
        for i in 0..UMXHQ_SAMPLE_RATE as usize {
            let l = (2.0 * PI * 300.0 * (i as f64) / f64::from(UMXHQ_SAMPLE_RATE)).sin() as f32;
            let r = (2.0 * PI * 600.0 * (i as f64) / f64::from(UMXHQ_SAMPLE_RATE)).sin() as f32;
            stereo.push(l);
            stereo.push(r);
        }
        let (mag, frames) = compute_umxhq_stft_mag(&stereo);
        assert_eq!(frames, 44);
        assert_eq!(mag.len(), frames * 2 * UMXHQ_FREQ_BINS);
        assert!(mag.iter().all(|v| v.is_finite() && *v >= 0.0));
    }

    #[test]
    fn decodes_beats_octave_folds_bpm_and_snaps_downbeats() {
        // 120 BPM = 0.5s per beat = 25 frames at 50 fps.
        // Test 300 frames (6.0 seconds). Beats at frames 25, 50, 75, ..., 275.
        let frames = 300usize;
        let mut beat_logits = vec![-6.0f32; frames];
        let mut downbeat_logits = vec![-6.0f32; frames];

        for frame in (25..=275).step_by(25) {
            beat_logits[frame] = 6.0;
        }
        // Downbeat slightly offset by 1 frame (20ms) from beats at 25 and 125 -> should snap!
        downbeat_logits[26] = 6.0;
        downbeat_logits[124] = 6.0;

        let decoded = decode_beat_this_activations(&beat_logits, &downbeat_logits, BEAT_THIS_FPS);
        assert_eq!(decoded.beats.len(), 11);
        assert!((decoded.beats[0] - 0.5).abs() < 1e-6);
        assert!((decoded.beats[1] - 1.0).abs() < 1e-6);
        let bpm = decoded.bpm.expect("bpm");
        assert!((bpm - 120.0).abs() < 1e-3, "got bpm={bpm}");

        // Downbeats snapped cleanly to exact beat timestamps 0.5 and 2.5.
        assert_eq!(decoded.downbeats.len(), 2);
        assert!((decoded.downbeats[0] - 0.5).abs() < 1e-6);
        assert!((decoded.downbeats[1] - 2.5).abs() < 1e-6);

        // Octave folding: 40 BPM (1.5s IBI = 75 frames) folds up to 80 BPM;
        // 200 BPM (0.3s IBI = 15 frames) folds down to 100 BPM.
        let mut slow_beats = vec![-6.0f32; 400];
        for frame in (50..350).step_by(75) {
            slow_beats[frame] = 5.0;
        }
        let slow = decode_beat_this_activations(&slow_beats, &vec![-6.0; 400], BEAT_THIS_FPS);
        assert!((slow.bpm.unwrap() - 80.0).abs() < 1e-3);

        let mut fast_beats = vec![-6.0f32; 200];
        for frame in (15..180).step_by(15) {
            fast_beats[frame] = 5.0;
        }
        let fast = decode_beat_this_activations(&fast_beats, &vec![-6.0; 200], BEAT_THIS_FPS);
        assert!((fast.bpm.unwrap() - 100.0).abs() < 1e-3);
    }

    #[test]
    fn vocal_activity_envelope_distinguishes_vocal_from_instrumental_bins() {
        // 44100 Hz / 1024 hop ≈ 43.066 frames/sec -> 172 frames ≈ 4.0 seconds.
        let frames = 172usize;
        let stride = 2 * UMXHQ_FREQ_BINS;
        let mut mix_mag = vec![0.0f32; frames * stride];
        let mut vocals_mag = vec![0.0f32; frames * stride];

        // Vocal bin inside 150..4500 Hz (~1000 Hz -> bin ~93).
        let vocal_bin = 93usize;
        // Sub-bass bin below 150 Hz (~43 Hz -> bin 4) should be ignored.
        let sub_bin = 4usize;

        for f in 0..frames {
            for ch in 0..2 {
                let idx_v = f * stride + ch * UMXHQ_FREQ_BINS + vocal_bin;
                let idx_s = f * stride + ch * UMXHQ_FREQ_BINS + sub_bin;
                mix_mag[idx_v] = 1.0;
                mix_mag[idx_s] = 10.0;
                // Frames 44..130 (~1.02..3.02s) have strong vocals; bin 0 and bin 3 are instrumental.
                if (44..130).contains(&f) {
                    vocals_mag[idx_v] = 0.85;
                } else {
                    vocals_mag[idx_v] = 0.05;
                }
                vocals_mag[idx_s] = 10.0; // outside 150..4500 Hz, must not affect ratio
            }
        }

        let env = compute_vocal_activity_envelope(
            &mix_mag,
            &vocals_mag,
            frames,
            UMXHQ_SAMPLE_RATE,
            UMXHQ_HOP_LENGTH,
            VOCAL_ACTIVITY_HOP_SECS,
        );
        assert_eq!(env.len(), 4);
        assert!(
            env[0] < 0.1,
            "bin 0 expected low vocal activity: {}",
            env[0]
        );
        assert!(
            env[1] > 0.8,
            "bin 1 expected high vocal activity: {}",
            env[1]
        );
        assert!(
            env[2] > 0.8,
            "bin 2 expected high vocal activity: {}",
            env[2]
        );
        assert!(
            env[3] < 0.1,
            "bin 3 expected low vocal activity: {}",
            env[3]
        );
    }

    #[test]
    fn intro_outro_bounds_and_rms_db_behave_cleanly() {
        let sr = 100u32;
        let duration = 20.0;
        let pcm = vec![0.5f32; (sr as usize) * 20];
        let mut vocals = vec![0.05f32; 20];
        for v in &mut vocals[4..16] {
            *v = 0.8;
        }
        let (intro_end, outro_start) = detect_intro_outro_bounds(&pcm, sr, &vocals, 1.0, duration);
        assert_eq!(intro_end, Some(4.0));
        assert_eq!(outro_start, Some(16.0));

        assert_eq!(compute_rms_db(&[]), -100.0);
        assert_eq!(compute_rms_db(&[0.0; 64]), -100.0);
        assert!((compute_rms_db(&[1.0; 64]) - 0.0).abs() < 1e-6);
        assert!((compute_rms_db(&[0.5; 64]) - (-6.0205999)).abs() < 1e-3);
    }

    #[test]
    fn vocal_activity_envelope_rejects_excessive_bins_and_overflow() {
        let tiny_hop =
            compute_vocal_activity_envelope(&[0.0; 1024], &[0.0; 1024], 1, 44100, 512, 1e-12);
        assert!(tiny_hop.is_empty());

        let huge_frames = compute_vocal_activity_envelope(&[], &[], usize::MAX, 44100, 512, 0.5);
        assert!(huge_frames.is_empty());
    }

    #[test]
    fn sparse_beat_this_mel_matches_dense_filterbank() {
        let pcm: Vec<f32> = (0..BEAT_THIS_SAMPLE_RATE)
            .map(|i| {
                (2.0 * PI * 440.0 * (i as f64) / f64::from(BEAT_THIS_SAMPLE_RATE)).sin() as f32
            })
            .collect();
        let (sparse_mel, num_frames) = compute_beat_this_mel(&pcm);
        assert_eq!(sparse_mel.len(), num_frames * BEAT_THIS_N_MELS);

        let dense_bank = build_mel_filterbank(
            BEAT_THIS_SAMPLE_RATE,
            BEAT_THIS_N_FFT,
            BEAT_THIS_N_MELS,
            BEAT_THIS_F_MIN_HZ,
            BEAT_THIS_F_MAX_HZ,
        );
        let pad = BEAT_THIS_N_FFT / 2;
        let mut padded = vec![0.0f32; pcm.len() + 2 * pad];
        padded[pad..pad + pcm.len()].copy_from_slice(&pcm);
        let n_freqs = BEAT_THIS_N_FFT / 2 + 1;
        let window = hann_window(BEAT_THIS_N_FFT);
        let twiddles = build_twiddles(BEAT_THIS_N_FFT);
        let mut scratch = vec![Complex::default(); BEAT_THIS_N_FFT];
        let mut mag = vec![0.0f32; n_freqs];

        for frame_idx in 0..num_frames {
            let start = frame_idx * BEAT_THIS_HOP_LENGTH;
            rfft_magnitudes_into(
                &padded[start..start + BEAT_THIS_N_FFT],
                &window,
                &twiddles,
                &mut scratch,
                &mut mag,
            );
            for m in 0..BEAT_THIS_N_MELS {
                let row = &dense_bank[m * n_freqs..(m + 1) * n_freqs];
                let mut acc = 0.0f64;
                for (&v, &w) in mag.iter().zip(row.iter()) {
                    acc += f64::from(v) * f64::from(w);
                }
                let expected = (1.0 + 1_000.0 * acc.max(0.0)).ln() as f32;
                let got = sparse_mel[frame_idx * BEAT_THIS_N_MELS + m];
                assert!((got - expected).abs() < 1e-5);
            }
        }
    }
}
