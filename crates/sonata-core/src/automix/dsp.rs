//! Pure-Rust DSP and feature extraction helpers for Sonata Automix.
//!
//! 1. **FFT & STFT**: Iterative radix-2 Cooley-Tukey FFT, periodic Hann windowing, and
//!    resampling/downmixing utilities without external native dependencies.
//! 2. **Model Spectrograms**: Computes 128-bin Slaney log-Mel spectrograms (`22050 Hz`,
//!    `n_fft=1024`, `hop=441`) for Sonata Motif/Cadence and 80-bin 16 kHz log-Mel spectrograms
//!    (`n_fft=400`, `hop=160`) for Sonata Verse v1 via exact Bluestein DFT.
//! 3. **Post-Processing**: Estimates beats/downbeats from Mel spectral flux + Cadence energy,
//!    downsamples Cadence vocal activity envelopes, detects intro/outro bounds, scores Camelot
//!    harmonic compatibility, and computes track RMS loudness in dBFS.

use std::f64::consts::PI;
use std::sync::OnceLock;

/// Sample rate expected by Sonata Motif v2 and Cadence v1.
pub const SONATA_MEL_SAMPLE_RATE: u32 = 22_050;
/// FFT window size used for Sonata 128-bin Mel spectrograms.
pub const SONATA_MEL_N_FFT: usize = 1_024;
/// STFT hop length in samples at 22,050 Hz (50 frames/sec).
pub const SONATA_MEL_HOP_LENGTH: usize = 441;
/// Number of Mel filterbank bins expected by Sonata Motif v2 and Cadence v1.
pub const SONATA_MEL_N_MELS: usize = 128;
/// Lower frequency bound for Sonata 128-bin Mel filterbank (Hz).
pub const SONATA_MEL_F_MIN_HZ: f64 = 30.0;
/// Upper frequency bound for Sonata 128-bin Mel filterbank (Hz).
pub const SONATA_MEL_F_MAX_HZ: f64 = 11_000.0;
/// Frame rate of Sonata 128-bin Mel activations (`22050 / 441 = 50.0` fps).
pub const SONATA_MEL_FPS: f64 = 50.0;

/// Resolution in seconds of the persisted vocal-activity envelope.
pub const VOCAL_ACTIVITY_HOP_SECS: f64 = 1.0;

/// Sample rate expected by Sonata Verse v1 (16 kHz mono).
pub const VERSE_SAMPLE_RATE: u32 = 16_000;
/// FFT window size used for Sonata Verse v1 Mel spectrograms (non-power-of-two; solved via Bluestein).
pub const VERSE_N_FFT: usize = 400;
/// STFT hop length in samples at 16,000 Hz (100 frames/sec).
pub const VERSE_HOP_LENGTH: usize = 160;
/// Number of Mel filterbank bins expected by Sonata Verse v1.
pub const VERSE_N_MELS: usize = 80;
/// Lower frequency bound for Sonata Verse v1 Mel filterbank (Hz).
pub const VERSE_F_MIN_HZ: f64 = 0.0;
/// Upper frequency bound for Sonata Verse v1 Mel filterbank (Hz).
pub const VERSE_F_MAX_HZ: f64 = 8_000.0;
/// Natural-log compression floor matching `scripts/colab/train_sonata_lyric_sync_v1.py`.
pub const VERSE_LOG_FLOOR: f32 = 1e-6;
/// Radix-2 Bluestein convolution length (`>= 2 * VERSE_N_FFT - 1 = 799`).
const VERSE_BLUESTEIN_M: usize = 1_024;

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

struct SonataMelTables {
    window: Vec<f32>,
    twiddles: Vec<Complex>,
    sparse_mel: Vec<(usize, Vec<f32>)>,
}

struct VerseTables {
    window: Vec<f32>,
    twiddles: Vec<Complex>,
    chirp: Vec<Complex>,
    chirp_fft: Vec<Complex>,
    sparse_mel: Vec<(usize, Vec<f32>)>,
}

fn verse_tables() -> &'static VerseTables {
    static TABLES: OnceLock<VerseTables> = OnceLock::new();
    TABLES.get_or_init(|| {
        let n = VERSE_N_FFT;
        let m = VERSE_BLUESTEIN_M;
        let twiddles = build_twiddles(m);
        let chirp: Vec<Complex> = (0..n)
            .map(|k| {
                // Use mod 2*n to keep phase exact and bounded.
                let sq = ((k * k) % (2 * n)) as f64;
                let angle = -PI * sq / (n as f64);
                Complex::new(angle.cos(), angle.sin())
            })
            .collect();
        let mut kernel = vec![Complex::default(); m];
        kernel[0] = Complex::new(chirp[0].re, -chirp[0].im);
        for k in 1..n {
            let conj = Complex::new(chirp[k].re, -chirp[k].im);
            kernel[k] = conj;
            kernel[m - k] = conj;
        }
        fft_radix2_in_place(&mut kernel, &twiddles);

        let n_freqs = n / 2 + 1;
        let dense = build_mel_filterbank(
            VERSE_SAMPLE_RATE,
            VERSE_N_FFT,
            VERSE_N_MELS,
            VERSE_F_MIN_HZ,
            VERSE_F_MAX_HZ,
        );
        let mut sparse_mel = Vec::with_capacity(VERSE_N_MELS);
        for bin in 0..VERSE_N_MELS {
            let row = &dense[bin * n_freqs..(bin + 1) * n_freqs];
            let first = row.iter().position(|&w| w != 0.0);
            let last = row.iter().rposition(|&w| w != 0.0);
            match (first, last) {
                (Some(s), Some(e)) => sparse_mel.push((s, row[s..=e].to_vec())),
                _ => sparse_mel.push((0, Vec::new())),
            }
        }
        VerseTables {
            window: hann_window(n),
            twiddles,
            chirp,
            chirp_fft: kernel,
            sparse_mel,
        }
    })
}

/// Computes Sonata Verse v1 log-Mel spectrogram (`16000 Hz` mono, `n_fft=400`, `hop=160`,
/// `80` Slaney Mel bins `0..8000 Hz`, `ln(max(mel, 1e-6))`) using exact Bluestein 400-pt DFT.
pub fn compute_verse_mel_16k(mono_16000: &[f32]) -> (Vec<f32>, usize) {
    if mono_16000.is_empty() {
        return (Vec::new(), 0);
    }
    let tables = verse_tables();
    let n = VERSE_N_FFT;
    let m = VERSE_BLUESTEIN_M;
    let pad = n / 2;
    let mut padded = vec![0.0f32; mono_16000.len() + 2 * pad];
    padded[pad..pad + mono_16000.len()].copy_from_slice(mono_16000);
    let num_frames = (padded.len() - n) / VERSE_HOP_LENGTH + 1;
    let n_freqs = n / 2 + 1;

    let mut out = vec![0.0f32; num_frames * VERSE_N_MELS];
    let mut buf = vec![Complex::default(); m];
    let mut mags = vec![0.0f32; n_freqs];
    let inv_m = 1.0 / (m as f64);

    for frame_idx in 0..num_frames {
        let start = frame_idx * VERSE_HOP_LENGTH;
        for slot in &mut buf {
            *slot = Complex::default();
        }
        for k in 0..n {
            let x = f64::from(padded[start + k] * tables.window[k]);
            let c = tables.chirp[k];
            buf[k] = Complex::new(x * c.re, x * c.im);
        }
        fft_radix2_in_place(&mut buf, &tables.twiddles);
        for (b, &h) in buf.iter_mut().zip(tables.chirp_fft.iter()) {
            *b = Complex::new(b.re * h.re - b.im * h.im, b.re * h.im + b.im * h.re);
        }
        // Inverse FFT via conjugate -> forward FFT -> conjugate / M.
        for b in &mut buf {
            b.im = -b.im;
        }
        fft_radix2_in_place(&mut buf, &tables.twiddles);
        for (k, mag) in mags.iter_mut().enumerate() {
            let z_re = buf[k].re * inv_m;
            let z_im = -buf[k].im * inv_m;
            let c = tables.chirp[k];
            let dft_re = z_re * c.re - z_im * c.im;
            let dft_im = z_re * c.im + z_im * c.re;
            *mag = dft_re.hypot(dft_im) as f32;
        }

        let row_out = &mut out[frame_idx * VERSE_N_MELS..(frame_idx + 1) * VERSE_N_MELS];
        for (mel_idx, (offset, weights)) in tables.sparse_mel.iter().enumerate() {
            let mut acc = 0.0f64;
            for (j, &w) in weights.iter().enumerate() {
                acc += f64::from(mags[offset + j]) * f64::from(w);
            }
            let clamped = (acc as f32).max(VERSE_LOG_FLOOR);
            row_out[mel_idx] = clamped.ln();
        }
    }

    (out, num_frames)
}

/// Downsamples Cadence 50 fps `vocal_activity` frames into coarse `hop_secs` buckets in `[0, 1]`.
pub fn downsample_cadence_vocal_activity(vocal_50fps: &[f32], fps: f64, hop_secs: f64) -> Vec<f32> {
    if vocal_50fps.is_empty()
        || !fps.is_finite()
        || fps <= 0.0
        || !hop_secs.is_finite()
        || hop_secs <= 0.0
    {
        return Vec::new();
    }
    let duration = (vocal_50fps.len() as f64) / fps;
    let bins = (duration / hop_secs).ceil().max(1.0) as usize;
    if bins > 100_000 {
        return Vec::new();
    }
    let mut sums = vec![0.0f64; bins];
    let mut counts = vec![0usize; bins];
    for (idx, &v) in vocal_50fps.iter().enumerate() {
        if !v.is_finite() {
            continue;
        }
        let t = (idx as f64) / fps;
        let b = ((t / hop_secs).floor() as usize).min(bins - 1);
        sums[b] += f64::from(v.clamp(0.0, 1.0));
        counts[b] += 1;
    }
    sums.into_iter()
        .zip(counts)
        .map(|(s, c)| {
            if c == 0 {
                0.0
            } else {
                (s / (c as f64)).clamp(0.0, 1.0) as f32
            }
        })
        .collect()
}

fn pick_logit_peaks(
    logits: &[f32],
    threshold: f32,
    radius: usize,
    min_spacing_secs: f64,
    fps: f64,
) -> Vec<usize> {
    if logits.is_empty() || !fps.is_finite() || fps <= 0.0 {
        return Vec::new();
    }
    let probs: Vec<f32> = logits
        .iter()
        .map(|&x| {
            let c = x.clamp(-30.0, 30.0);
            1.0 / (1.0 + (-c).exp())
        })
        .collect();
    let n = probs.len();
    let mut cands: Vec<(usize, f32)> = Vec::new();
    for (i, &p) in probs.iter().enumerate() {
        if !p.is_finite() || p < threshold {
            continue;
        }
        let lo = i.saturating_sub(radius);
        let hi = (i + radius).min(n - 1);
        let is_peak = (lo..=hi).all(|j| {
            if j == i {
                true
            } else if j < i {
                p > probs[j]
            } else {
                p >= probs[j]
            }
        });
        if is_peak {
            cands.push((i, p));
        }
    }
    cands.sort_by(|a, b| b.1.total_cmp(&a.1).then_with(|| a.0.cmp(&b.0)));
    let min_sep = min_spacing_secs * fps;
    let mut chosen: Vec<usize> = Vec::new();
    for (idx, _) in cands {
        if chosen
            .iter()
            .all(|&prev| (idx as f64 - prev as f64).abs() >= min_sep)
        {
            chosen.push(idx);
        }
    }
    chosen.sort_unstable();
    chosen
}

/// Decodes neural Cadence v2 `beat_logits`, `downbeat_logits`, and `tempo_probs` (`40..=220` BPM).
pub fn decode_cadence_v2_beats(
    beat_logits: &[f32],
    downbeat_logits: &[f32],
    tempo_probs: &[f32],
    fps: f64,
) -> DecodedBeats {
    if !fps.is_finite() || fps <= 0.0 {
        return DecodedBeats {
            beats: Vec::new(),
            downbeats: Vec::new(),
            bpm: None,
        };
    }
    let b_idx = pick_logit_peaks(beat_logits, 0.5, 3, 0.25, fps);
    let d_idx = pick_logit_peaks(downbeat_logits, 0.5, 4, 0.45, fps);
    let beats: Vec<f64> = b_idx.iter().map(|&i| (i as f64) / fps).collect();
    let downbeats: Vec<f64> = d_idx.iter().map(|&i| (i as f64) / fps).collect();

    let head_bpm = (tempo_probs.len() == 181)
        .then(|| {
            tempo_probs
                .iter()
                .enumerate()
                .filter(|(_, p)| p.is_finite())
                .max_by(|a, b| a.1.total_cmp(b.1))
                .filter(|(_, &p)| p >= 0.25)
                .map(|(idx, _)| (40 + idx) as f64)
        })
        .flatten();

    let bpm = head_bpm.or_else(|| {
        if beats.len() < 4 {
            return None;
        }
        let mut ibis: Vec<f64> = beats
            .windows(2)
            .map(|w| w[1] - w[0])
            .filter(|&d| (60.0 / 220.0..=60.0 / 40.0).contains(&d))
            .collect();
        if ibis.len() < 3 {
            return None;
        }
        ibis.sort_by(f64::total_cmp);
        let med = ibis[ibis.len() / 2];
        Some((60.0 / med).clamp(40.0, 220.0))
    });

    DecodedBeats {
        beats,
        downbeats,
        bpm,
    }
}

/// Computes the mean finite LUFS across Cadence v2 `loudness_lufs` frames in `[-70, 0]`.
pub fn mean_finite_lufs(lufs: &[f32]) -> Option<f64> {
    let mut sum = 0.0f64;
    let mut count = 0usize;
    for &v in lufs {
        if v.is_finite() && (-70.0..=0.0).contains(&v) {
            sum += f64::from(v);
            count += 1;
        }
    }
    (count > 0).then(|| sum / (count as f64))
}

/// Estimates BPM, beat timestamps, and 4/4 downbeats directly from the 128-bin Mel spectrogram
/// and optional Cadence `section_energy` curve (replacing the legacy beat model).
pub fn estimate_beats_from_mel_and_energy(
    mel: &[f32],
    frames: usize,
    n_mels: usize,
    section_energy: &[f32],
    fps: f64,
) -> DecodedBeats {
    if frames < 4 || n_mels == 0 || mel.len() != frames * n_mels || !fps.is_finite() || fps <= 0.0 {
        return DecodedBeats {
            beats: Vec::new(),
            downbeats: Vec::new(),
            bpm: None,
        };
    }

    // 1. Positive spectral flux onset envelope weighted toward low-mid percussion bins.
    let mut flux = vec![0.0f64; frames];
    for t in 1..frames {
        let prev = &mel[(t - 1) * n_mels..t * n_mels];
        let curr = &mel[t * n_mels..(t + 1) * n_mels];
        let mut s = 0.0f64;
        for m in 0..n_mels {
            let diff = f64::from(curr[m] - prev[m]);
            if diff > 0.0 {
                let w = if m < n_mels / 2 { 1.2 } else { 0.8 };
                s += diff * w;
            }
        }
        if let Some(&e_curr) = section_energy.get(t) {
            if let Some(&e_prev) = section_energy.get(t - 1) {
                let de = f64::from(e_curr - e_prev);
                if de > 0.0 {
                    s += de * 2.0;
                }
            }
        }
        flux[t] = s;
    }

    // Normalize onset envelope zero-mean.
    let mean_flux = flux.iter().sum::<f64>() / (frames as f64);
    for v in &mut flux {
        *v = (*v - mean_flux).max(0.0);
    }
    let max_flux = flux.iter().copied().fold(0.0f64, f64::max);
    if max_flux <= 1e-6 {
        return DecodedBeats {
            beats: Vec::new(),
            downbeats: Vec::new(),
            bpm: None,
        };
    }
    for v in &mut flux {
        *v /= max_flux;
    }

    // 2. Autocorrelation across lags corresponding to 60..=180 BPM.
    let min_lag = ((fps * 60.0) / MAX_NORM_BPM).round().max(1.0) as usize;
    let max_lag = ((fps * 60.0) / MIN_NORM_BPM)
        .round()
        .min((frames / 2) as f64) as usize;
    if max_lag <= min_lag {
        return DecodedBeats {
            beats: Vec::new(),
            downbeats: Vec::new(),
            bpm: None,
        };
    }

    let mut best_lag = min_lag;
    let mut best_corr = f64::NEG_INFINITY;
    for lag in min_lag..=max_lag {
        let mut sum = 0.0f64;
        let count = frames - lag;
        for t in 0..count {
            sum += flux[t] * flux[t + lag];
        }
        let norm_corr = sum / (count as f64);
        // Gentle perceptual prior centered around 120 BPM.
        let bpm_cand = (fps * 60.0) / (lag as f64);
        let prior = (-(bpm_cand.log2() - 120.0_f64.log2()).powi(2) / 0.5).exp();
        let score = norm_corr * (0.85 + 0.15 * prior);
        if score > best_corr {
            best_corr = score;
            best_lag = lag;
        }
    }
    let bpm = ((fps * 60.0) / (best_lag as f64)).clamp(MIN_NORM_BPM, MAX_NORM_BPM);

    // 3. Find optimal beat phase alignment maximizing total onset energy.
    let period = (fps * 60.0) / bpm;
    let max_phase = period.round().max(1.0) as usize;
    let mut best_phase = 0.0f64;
    let mut best_phase_score = f64::NEG_INFINITY;
    for p in 0..max_phase {
        let phase = p as f64;
        let mut score = 0.0f64;
        let mut k = 0usize;
        loop {
            let pos = phase + (k as f64) * period;
            let idx = pos.round() as usize;
            if idx >= frames {
                break;
            }
            let lo = idx.saturating_sub(1);
            let hi = (idx + 1).min(frames - 1);
            let local_max = flux[lo..=hi].iter().copied().fold(0.0f64, f64::max);
            score += local_max;
            k += 1;
        }
        if score > best_phase_score {
            best_phase_score = score;
            best_phase = phase;
        }
    }

    // 4. Local-snap beats around the constant-tempo grid.
    let search_rad = ((period * 0.15).round() as isize).clamp(1, 3);
    let mut beat_frames: Vec<usize> = Vec::new();
    let mut k = 0usize;
    loop {
        let center = (best_phase + (k as f64) * period).round() as isize;
        if center >= frames as isize {
            break;
        }
        let lo = (center - search_rad).max(0) as usize;
        let hi = (center + search_rad).min(frames as isize - 1) as usize;
        let mut best_idx = center.clamp(0, frames as isize - 1) as usize;
        let mut best_v = flux[best_idx];
        for (i, &val) in flux.iter().enumerate().take(hi + 1).skip(lo) {
            if val > best_v {
                best_v = val;
                best_idx = i;
            }
        }
        if beat_frames.last().copied() != Some(best_idx) {
            beat_frames.push(best_idx);
        }
        k += 1;
    }

    // 5. Select best 4/4 downbeat offset using onset + section_energy strength.
    let mut best_bar_off = 0usize;
    let mut best_bar_score = f64::NEG_INFINITY;
    for off in 0..4usize {
        let mut s = 0.0f64;
        for &bf in beat_frames.iter().skip(off).step_by(4) {
            let e = section_energy.get(bf).copied().unwrap_or(0.0) as f64;
            s += flux[bf] + 0.5 * e;
        }
        if s > best_bar_score {
            best_bar_score = s;
            best_bar_off = off;
        }
    }

    let beats: Vec<f64> = beat_frames.iter().map(|&f| (f as f64) / fps).collect();
    let downbeats: Vec<f64> = beat_frames
        .iter()
        .skip(best_bar_off)
        .step_by(4)
        .map(|&f| (f as f64) / fps)
        .collect();
    let bpm_opt = (beats.len() >= 2).then_some(bpm);

    DecodedBeats {
        beats,
        downbeats,
        bpm: bpm_opt,
    }
}

fn parse_camelot_key(raw: &str) -> Option<(u8, char)> {
    let trimmed = raw.trim().to_ascii_uppercase();
    if trimmed.len() < 2 || trimmed.len() > 3 {
        return None;
    }
    let (num_str, mode_str) = trimmed.split_at(trimmed.len() - 1);
    let num: u8 = num_str.parse().ok()?;
    let mode = mode_str.chars().next()?;
    if (1..=12).contains(&num) && (mode == 'A' || mode == 'B') {
        Some((num, mode))
    } else {
        None
    }
}

/// Returns harmonic compatibility in `[0.2, 1.0]` between two Camelot wheel keys (`1A..12B`).
/// Returns `0.5` when either key is missing or malformed.
pub fn camelot_compatibility_score(key_a: &str, key_b: &str) -> f64 {
    let (Some((na, ma)), Some((nb, mb))) = (parse_camelot_key(key_a), parse_camelot_key(key_b))
    else {
        return 0.5;
    };
    let diff = {
        let d = (na as i8 - nb as i8).abs();
        d.min(12 - d)
    };
    if ma == mb {
        match diff {
            0 => 1.0,
            1 => 0.9,
            2 => 0.6,
            _ => 0.2,
        }
    } else if diff == 0 {
        0.9
    } else {
        0.2
    }
}

fn sonata_mel_tables() -> &'static SonataMelTables {
    static TABLES: OnceLock<SonataMelTables> = OnceLock::new();
    TABLES.get_or_init(|| {
        let n_freqs = SONATA_MEL_N_FFT / 2 + 1;
        let dense = build_mel_filterbank(
            SONATA_MEL_SAMPLE_RATE,
            SONATA_MEL_N_FFT,
            SONATA_MEL_N_MELS,
            SONATA_MEL_F_MIN_HZ,
            SONATA_MEL_F_MAX_HZ,
        );
        let mut sparse_mel = Vec::with_capacity(SONATA_MEL_N_MELS);
        for m in 0..SONATA_MEL_N_MELS {
            let row = &dense[m * n_freqs..(m + 1) * n_freqs];
            let first = row.iter().position(|&w| w != 0.0);
            let last = row.iter().rposition(|&w| w != 0.0);
            match (first, last) {
                (Some(s), Some(e)) => sparse_mel.push((s, row[s..=e].to_vec())),
                _ => sparse_mel.push((0, Vec::new())),
            }
        }
        SonataMelTables {
            window: hann_window(SONATA_MEL_N_FFT),
            twiddles: build_twiddles(SONATA_MEL_N_FFT),
            sparse_mel,
        }
    })
}

/// Computes 128-bin Slaney log-Mel spectrogram for Sonata Motif v2 and Cadence v1 (`22050 Hz`,
/// `n_fft=1024`, `hop=441`, `128` Mel bins, `ln(1 + 1000 * mel)`), returning
/// `(row_major_mel, num_frames)`.
pub fn compute_sonata_mel_128(mono_22050: &[f32]) -> (Vec<f32>, usize) {
    if mono_22050.is_empty() {
        return (Vec::new(), 0);
    }

    let pad = SONATA_MEL_N_FFT / 2;
    let padded_len = mono_22050.len() + 2 * pad;
    let mut padded = vec![0.0f32; padded_len];
    padded[pad..pad + mono_22050.len()].copy_from_slice(mono_22050);

    let num_frames = (padded_len - SONATA_MEL_N_FFT) / SONATA_MEL_HOP_LENGTH + 1;
    let n_freqs = SONATA_MEL_N_FFT / 2 + 1;
    let tables = sonata_mel_tables();

    let mut scratch = vec![Complex::default(); SONATA_MEL_N_FFT];
    let mut mag_frame = vec![0.0f32; n_freqs];
    let mut mel_out = Vec::with_capacity(num_frames * SONATA_MEL_N_MELS);

    for frame_idx in 0..num_frames {
        let start = frame_idx * SONATA_MEL_HOP_LENGTH;
        let frame = &padded[start..start + SONATA_MEL_N_FFT];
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
    fn sonata_mel_128_produces_expected_shape_and_finite_values() {
        // 1.0 second of 22050 Hz sine wave -> 51 frames (center padded: 22050 + 1024 - 1024) / 441 + 1
        let samples: Vec<f32> = (0..SONATA_MEL_SAMPLE_RATE as usize)
            .map(|i| {
                (2.0 * PI * 440.0 * (i as f64) / f64::from(SONATA_MEL_SAMPLE_RATE)).sin() as f32
            })
            .collect();
        let (mel, frames) = compute_sonata_mel_128(&samples);
        assert_eq!(frames, 51);
        assert_eq!(mel.len(), frames * SONATA_MEL_N_MELS);
        assert!(mel.iter().all(|v| v.is_finite() && *v >= 0.0));
        assert!(mel.iter().any(|&v| v > 1.0));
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
    fn sparse_sonata_mel_128_matches_dense_filterbank() {
        let pcm: Vec<f32> = (0..SONATA_MEL_SAMPLE_RATE)
            .map(|i| {
                (2.0 * PI * 440.0 * (i as f64) / f64::from(SONATA_MEL_SAMPLE_RATE)).sin() as f32
            })
            .collect();
        let (sparse_mel, num_frames) = compute_sonata_mel_128(&pcm);
        assert_eq!(sparse_mel.len(), num_frames * SONATA_MEL_N_MELS);

        let dense_bank = build_mel_filterbank(
            SONATA_MEL_SAMPLE_RATE,
            SONATA_MEL_N_FFT,
            SONATA_MEL_N_MELS,
            SONATA_MEL_F_MIN_HZ,
            SONATA_MEL_F_MAX_HZ,
        );
        let pad = SONATA_MEL_N_FFT / 2;
        let mut padded = vec![0.0f32; pcm.len() + 2 * pad];
        padded[pad..pad + pcm.len()].copy_from_slice(&pcm);
        let n_freqs = SONATA_MEL_N_FFT / 2 + 1;
        let window = hann_window(SONATA_MEL_N_FFT);
        let twiddles = build_twiddles(SONATA_MEL_N_FFT);
        let mut scratch = vec![Complex::default(); SONATA_MEL_N_FFT];
        let mut mag = vec![0.0f32; n_freqs];

        for frame_idx in 0..num_frames {
            let start = frame_idx * SONATA_MEL_HOP_LENGTH;
            rfft_magnitudes_into(
                &padded[start..start + SONATA_MEL_N_FFT],
                &window,
                &twiddles,
                &mut scratch,
                &mut mag,
            );
            for m in 0..SONATA_MEL_N_MELS {
                let row = &dense_bank[m * n_freqs..(m + 1) * n_freqs];
                let mut acc = 0.0f64;
                for (&v, &w) in mag.iter().zip(row.iter()) {
                    acc += f64::from(v) * f64::from(w);
                }
                let expected = (1.0 + 1_000.0 * acc.max(0.0)).ln() as f32;
                let got = sparse_mel[frame_idx * SONATA_MEL_N_MELS + m];
                assert!((got - expected).abs() < 1e-5);
            }
        }
    }

    #[test]
    fn verse_mel_16k_matches_naive_dft_and_shape() {
        let pcm: Vec<f32> = (0..(VERSE_SAMPLE_RATE as usize / 2))
            .map(|i| {
                (2.0 * PI * 520.0 * (i as f64) / f64::from(VERSE_SAMPLE_RATE)).sin() as f32 * 0.6
            })
            .collect();
        let (mel, num_frames) = compute_verse_mel_16k(&pcm);
        let expected_frames = (pcm.len() + VERSE_N_FFT - VERSE_N_FFT) / VERSE_HOP_LENGTH + 1;
        assert_eq!(num_frames, expected_frames);
        assert_eq!(mel.len(), num_frames * VERSE_N_MELS);
        assert!(mel.iter().all(|v| v.is_finite()));

        // Verify frame 10 against naive O(N^2) 400-pt DFT.
        let pad = VERSE_N_FFT / 2;
        let mut padded = vec![0.0f32; pcm.len() + 2 * pad];
        padded[pad..pad + pcm.len()].copy_from_slice(&pcm);
        let win = hann_window(VERSE_N_FFT);
        let dense = build_mel_filterbank(
            VERSE_SAMPLE_RATE,
            VERSE_N_FFT,
            VERSE_N_MELS,
            VERSE_F_MIN_HZ,
            VERSE_F_MAX_HZ,
        );
        let n_freqs = VERSE_N_FFT / 2 + 1;
        let check_frame = 10usize;
        let start = check_frame * VERSE_HOP_LENGTH;
        let mut mags = vec![0.0f64; n_freqs];
        for (k, mag) in mags.iter_mut().enumerate() {
            let mut re = 0.0f64;
            let mut im = 0.0f64;
            for n in 0..VERSE_N_FFT {
                let x = f64::from(padded[start + n] * win[n]);
                let angle = -2.0 * PI * (k as f64) * (n as f64) / (VERSE_N_FFT as f64);
                re += x * angle.cos();
                im += x * angle.sin();
            }
            *mag = re.hypot(im);
        }
        for m in 0..VERSE_N_MELS {
            let row = &dense[m * n_freqs..(m + 1) * n_freqs];
            let acc: f64 = mags
                .iter()
                .zip(row.iter())
                .map(|(&v, &w)| v * f64::from(w))
                .sum();
            let expected = (acc as f32).max(VERSE_LOG_FLOOR).ln();
            let got = mel[check_frame * VERSE_N_MELS + m];
            assert!(
                (got - expected).abs() < 1e-4,
                "bin {m}: got {got}, expected {expected}"
            );
        }
    }

    #[test]
    fn estimate_beats_from_mel_and_energy_detects_synthetic_120_bpm() {
        let frames = 400usize;
        let n_mels = 128usize;
        let mut mel = vec![0.1f32; frames * n_mels];
        let mut energy = vec![0.2f32; frames];
        // 120 BPM at 50 fps -> kick pulse every 25 frames.
        for t in (0..frames).step_by(25) {
            for m in 0..32 {
                mel[t * n_mels + m] = 4.0;
            }
            energy[t] = if t % 100 == 0 { 1.0 } else { 0.7 };
        }
        let decoded = estimate_beats_from_mel_and_energy(&mel, frames, n_mels, &energy, 50.0);
        let bpm = decoded.bpm.expect("estimated bpm");
        assert!((bpm - 120.0).abs() < 3.0, "expected ~120 BPM, got {bpm}");
        assert!(decoded.beats.len() >= 10);
        assert!(!decoded.downbeats.is_empty());
    }

    #[test]
    fn camelot_compatibility_score_matches_wheel_rules() {
        assert!((camelot_compatibility_score("8A", "8A") - 1.0).abs() < 1e-9);
        assert!((camelot_compatibility_score("12A", "1A") - 0.9).abs() < 1e-9);
        assert!((camelot_compatibility_score("8A", "8B") - 0.9).abs() < 1e-9);
        assert!((camelot_compatibility_score("8A", "10A") - 0.6).abs() < 1e-9);
        assert!((camelot_compatibility_score("8A", "2B") - 0.2).abs() < 1e-9);
        assert!((camelot_compatibility_score("invalid", "8A") - 0.5).abs() < 1e-9);
    }
}
