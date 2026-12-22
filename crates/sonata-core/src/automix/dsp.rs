//! Pure-Rust DSP and feature extraction helpers for Sonata Automix.
//!
//! 1. **FFT & STFT**: Iterative radix-2 Cooley-Tukey FFT, periodic Hann windowing, and
//!    resampling/downmixing utilities without external native dependencies.
//! 2. **Model Spectrograms**: Computes 128-bin Slaney log-Mel spectrograms (`22050 Hz`,
//!    `n_fft=1024`, `hop=441`) for Beat This! and 64-bin Slaney log-Mel dB spectrograms
//!    (`48000 Hz`, `n_fft=1024`, `hop=480`, 10 s repeat-padded) for CLAP audio embeddings.
//! 3. **Post-Processing**: Decodes Beat This! logits into beats/downbeats/BPM, estimates beats
//!    from Mel spectral flux, downsamples Silero VAD probabilities, estimates Camelot keys via
//!    Krumhansl-Schmuckler chroma correlation, detects intro/outro bounds, scores Camelot
//!    harmonic compatibility, and computes track RMS loudness in dBFS.

use std::f64::consts::PI;
use std::sync::OnceLock;

/// Sample rate expected by Beat This! 128-bin Mel spectrograms.
pub const SONATA_MEL_SAMPLE_RATE: u32 = 22_050;
/// FFT window size used for Beat This! 128-bin Mel spectrograms.
pub const SONATA_MEL_N_FFT: usize = 1_024;
/// STFT hop length in samples at 22,050 Hz (50 frames/sec).
pub const SONATA_MEL_HOP_LENGTH: usize = 441;
/// Number of Mel filterbank bins expected by Beat This! (`128`).
pub const SONATA_MEL_N_MELS: usize = 128;
/// Lower frequency bound for 128-bin Mel filterbank (Hz).
pub const SONATA_MEL_F_MIN_HZ: f64 = 30.0;
/// Upper frequency bound for 128-bin Mel filterbank (Hz).
pub const SONATA_MEL_F_MAX_HZ: f64 = 11_000.0;
/// Frame rate of 128-bin Mel activations (`22050 / 441 = 50.0` fps).
pub const SONATA_MEL_FPS: f64 = 50.0;

/// Resolution in seconds of the persisted vocal-activity envelope.
pub const VOCAL_ACTIVITY_HOP_SECS: f64 = 1.0;

/// Sample rate expected by `Xenova/clap-htsat-unfused` audio encoder (`48000 Hz` mono).
pub const CLAP_SAMPLE_RATE: u32 = 48_000;
/// Number of Slaney Mel bins expected by CLAP (`64`).
pub const CLAP_N_MELS: usize = 64;
/// Fixed frame count for a 10-second CLAP spectrogram (`480000 / 480 + 1 = 1001`).
pub const CLAP_MAX_FRAMES: usize = 1001;
/// FFT window size used by CLAP preprocessor (`1024`).
pub const CLAP_N_FFT: usize = 1024;
/// STFT hop length in samples for CLAP at 48 kHz (`480`).
pub const CLAP_HOP_LENGTH: usize = 480;
/// Lower frequency bound for CLAP Mel filterbank (Hz).
pub const CLAP_F_MIN: f64 = 50.0;
/// Upper frequency bound for CLAP Mel filterbank (Hz).
pub const CLAP_F_MAX: f64 = 14_000.0;
/// Sample rate expected by Silero VAD (`16000 Hz` mono).
pub const SILERO_SAMPLE_RATE: u32 = 16_000;

const CLAP_MAX_SAMPLES: usize = 480_000;
const CLAP_LOG_POWER_FLOOR: f64 = 1e-10;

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

struct ClapMelTables {
    window: Vec<f32>,
    twiddles: Vec<Complex>,
    sparse_mel: Vec<(usize, Vec<f32>)>,
}

fn clap_mel_tables() -> &'static ClapMelTables {
    static TABLES: OnceLock<ClapMelTables> = OnceLock::new();
    TABLES.get_or_init(|| {
        let n_freqs = CLAP_N_FFT / 2 + 1;
        let dense = build_mel_filterbank(
            CLAP_SAMPLE_RATE,
            CLAP_N_FFT,
            CLAP_N_MELS,
            CLAP_F_MIN,
            CLAP_F_MAX,
        );
        let mut sparse_mel = Vec::with_capacity(CLAP_N_MELS);
        for m in 0..CLAP_N_MELS {
            let row = &dense[m * n_freqs..(m + 1) * n_freqs];
            let first = row.iter().position(|&w| w != 0.0);
            let last = row.iter().rposition(|&w| w != 0.0);
            match (first, last) {
                (Some(s), Some(e)) => sparse_mel.push((s, row[s..=e].to_vec())),
                _ => sparse_mel.push((0, Vec::new())),
            }
        }
        ClapMelTables {
            window: hann_window(CLAP_N_FFT),
            twiddles: build_twiddles(CLAP_N_FFT),
            sparse_mel,
        }
    })
}

/// Computes the 64-bin Slaney log-Mel dB spectrogram expected by `Xenova/clap-htsat-unfused`
/// (`48000 Hz` mono, repeat-padded/truncated to `480000` samples / 10 s, Hann window,
/// `n_fft=1024`, `hop_length=480`, `50..14000 Hz`, `10 * log10(max(power_mel, 1e-10))`).
pub fn compute_clap_mel_64(mono_48k: &[f32]) -> (Vec<f32>, usize) {
    if mono_48k.is_empty() {
        return (Vec::new(), 0);
    }

    let mut clip = vec![0.0f32; CLAP_MAX_SAMPLES];
    if mono_48k.len() >= CLAP_MAX_SAMPLES {
        clip.copy_from_slice(&mono_48k[..CLAP_MAX_SAMPLES]);
    } else {
        for (i, slot) in clip.iter_mut().enumerate() {
            *slot = mono_48k[i % mono_48k.len()];
        }
    }

    let pad = CLAP_N_FFT / 2;
    let mut padded = vec![0.0f32; CLAP_MAX_SAMPLES + 2 * pad];
    padded[pad..pad + CLAP_MAX_SAMPLES].copy_from_slice(&clip);

    let num_frames = (padded.len() - CLAP_N_FFT) / CLAP_HOP_LENGTH + 1;
    let n_freqs = CLAP_N_FFT / 2 + 1;
    let tables = clap_mel_tables();

    let mut scratch = vec![Complex::default(); CLAP_N_FFT];
    let mut mag_frame = vec![0.0f32; n_freqs];
    let mut power_frame = vec![0.0f64; n_freqs];
    let mut mel_out = Vec::with_capacity(num_frames * CLAP_N_MELS);

    for frame_idx in 0..num_frames {
        let start = frame_idx * CLAP_HOP_LENGTH;
        let frame = &padded[start..start + CLAP_N_FFT];
        rfft_magnitudes_into(
            frame,
            &tables.window,
            &tables.twiddles,
            &mut scratch,
            &mut mag_frame,
        );
        for (p, &m) in power_frame.iter_mut().zip(mag_frame.iter()) {
            let v = f64::from(m);
            *p = v * v;
        }
        for (start_bin, weights) in &tables.sparse_mel {
            let mut acc = 0.0f64;
            for (&pow, &w) in power_frame[*start_bin..*start_bin + weights.len()]
                .iter()
                .zip(weights.iter())
            {
                acc += pow * f64::from(w);
            }
            let db = 10.0 * acc.max(CLAP_LOG_POWER_FLOOR).log10();
            mel_out.push(db as f32);
        }
    }

    (mel_out, num_frames)
}

/// Downsamples per-frame VAD probabilities (`frame_secs` apart) into `target_hop_secs` buckets in `[0, 1]`.
pub fn downsample_vad_probs(vad_probs: &[f32], frame_secs: f64, target_hop_secs: f64) -> Vec<f32> {
    if vad_probs.is_empty()
        || !frame_secs.is_finite()
        || frame_secs <= 0.0
        || !target_hop_secs.is_finite()
        || target_hop_secs <= 0.0
    {
        return Vec::new();
    }
    let duration = (vad_probs.len() as f64) * frame_secs;
    let bins = (duration / target_hop_secs).ceil().max(1.0) as usize;
    if bins > 100_000 {
        return Vec::new();
    }
    let mut sums = vec![0.0f64; bins];
    let mut counts = vec![0usize; bins];
    for (idx, &v) in vad_probs.iter().enumerate() {
        if !v.is_finite() {
            continue;
        }
        let t = (idx as f64) * frame_secs;
        let b = ((t / target_hop_secs).floor() as usize).min(bins - 1);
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

/// Decodes Beat This! `beat_logits` and `downbeat_logits` into beat/downbeat timestamps and
/// median inter-beat-interval BPM (`40..=220`).
pub fn decode_beat_this_logits(
    beat_logits: &[f32],
    downbeat_logits: &[f32],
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
    let mut downbeats: Vec<f64> = d_idx.iter().map(|&i| (i as f64) / fps).collect();
    if downbeats.is_empty() && beats.len() >= 4 {
        downbeats = beats.iter().step_by(4).copied().collect();
    }

    let bpm = if beats.len() >= 3 {
        let mut ibis: Vec<f64> = beats
            .windows(2)
            .map(|w| w[1] - w[0])
            .filter(|&d| (60.0 / 220.0..=60.0 / 40.0).contains(&d))
            .collect();
        if ibis.len() >= 2 {
            ibis.sort_by(f64::total_cmp);
            let med = ibis[ibis.len() / 2];
            Some((60.0 / med).clamp(40.0, 220.0))
        } else {
            None
        }
    } else {
        None
    };

    DecodedBeats {
        beats,
        downbeats,
        bpm,
    }
}

fn pearson_corr_12(a: &[f64; 12], b: &[f64; 12]) -> f64 {
    let mean_a = a.iter().sum::<f64>() / 12.0;
    let mean_b = b.iter().sum::<f64>() / 12.0;
    let mut num = 0.0f64;
    let mut da2 = 0.0f64;
    let mut db2 = 0.0f64;
    for i in 0..12 {
        let da = a[i] - mean_a;
        let db = b[i] - mean_b;
        num += da * db;
        da2 += da * da;
        db2 += db * db;
    }
    let denom = (da2 * db2).sqrt();
    if denom <= 1e-12 {
        0.0
    } else {
        num / denom
    }
}

/// Estimates the musical key in Camelot notation (`"1A".."12B"`) from mono PCM using a pure-Rust
/// 12-bin chroma profile correlated with Krumhansl-Schmuckler major/minor templates.
pub fn estimate_camelot_key_from_pcm(mono: &[f32], sample_rate: u32) -> Option<String> {
    const N_FFT: usize = 4_096;
    const HOP: usize = 2_048;
    const MIN_HZ: f64 = 55.0;
    const MAX_HZ: f64 = 4_000.0;
    const KS_MAJOR: [f64; 12] = [
        6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88,
    ];
    const KS_MINOR: [f64; 12] = [
        6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17,
    ];
    // Indexed by pitch class: 0=C, 1=C#, 2=D, 3=D#, 4=E, 5=F, 6=F#, 7=G, 8=G#, 9=A, 10=A#, 11=B.
    const CAMELOT_MAJOR: [&str; 12] = [
        "8B", "3B", "10B", "5B", "12B", "7B", "2B", "9B", "4B", "11B", "6B", "1B",
    ];
    const CAMELOT_MINOR: [&str; 12] = [
        "5A", "12A", "7A", "2A", "9A", "4A", "11A", "6A", "1A", "8A", "3A", "10A",
    ];

    if sample_rate == 0 || mono.len() < 1_024 {
        return None;
    }

    let window = hann_window(N_FFT);
    let twiddles = build_twiddles(N_FFT);
    let mut scratch = vec![Complex::default(); N_FFT];
    let n_freqs = N_FFT / 2 + 1;
    let mut mags = vec![0.0f32; n_freqs];

    let bin_to_pc: Vec<Option<usize>> = (0..n_freqs)
        .map(|k| {
            let freq = (k as f64) * f64::from(sample_rate) / (N_FFT as f64);
            if (MIN_HZ..=MAX_HZ).contains(&freq) {
                let midi = 69.0 + 12.0 * (freq / 440.0).log2();
                Some((midi.round() as i32).rem_euclid(12) as usize)
            } else {
                None
            }
        })
        .collect();

    let mut chroma = [0.0f64; 12];
    let mut start = 0usize;
    loop {
        let end = (start + N_FFT).min(mono.len());
        rfft_magnitudes_into(
            &mono[start..end],
            &window,
            &twiddles,
            &mut scratch,
            &mut mags,
        );
        for (k, &mag) in mags.iter().enumerate() {
            if let Some(pc) = bin_to_pc[k] {
                if mag.is_finite() {
                    chroma[pc] += f64::from(mag);
                }
            }
        }
        if end == mono.len() {
            break;
        }
        start += HOP;
    }

    let total_energy: f64 = chroma.iter().sum();
    if total_energy <= 1e-6 {
        return None;
    }
    for v in &mut chroma {
        *v /= total_energy;
    }

    let mut best_corr = f64::NEG_INFINITY;
    let mut best_label = CAMELOT_MAJOR[0];
    for root in 0..12 {
        let mut maj_rot = [0.0f64; 12];
        let mut min_rot = [0.0f64; 12];
        for pc in 0..12 {
            let deg = (pc + 12 - root) % 12;
            maj_rot[pc] = KS_MAJOR[deg];
            min_rot[pc] = KS_MINOR[deg];
        }
        let corr_maj = pearson_corr_12(&chroma, &maj_rot);
        if corr_maj > best_corr {
            best_corr = corr_maj;
            best_label = CAMELOT_MAJOR[root];
        }
        let corr_min = pearson_corr_12(&chroma, &min_rot);
        if corr_min > best_corr {
            best_corr = corr_min;
            best_label = CAMELOT_MINOR[root];
        }
    }

    Some(best_label.to_owned())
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
    fn clap_mel_64_produces_expected_shape_and_handles_padding_and_truncation() {
        assert_eq!(compute_clap_mel_64(&[]), (Vec::new(), 0));

        // 0.5 s at 48 kHz -> repeat-padded to 10 s -> 1001 x 64
        let short_pcm: Vec<f32> = (0..(CLAP_SAMPLE_RATE as usize / 2))
            .map(|i| (2.0 * PI * 440.0 * (i as f64) / f64::from(CLAP_SAMPLE_RATE)).sin() as f32)
            .collect();
        let (mel_short, frames_short) = compute_clap_mel_64(&short_pcm);
        assert_eq!(frames_short, CLAP_MAX_FRAMES);
        assert_eq!(mel_short.len(), CLAP_MAX_FRAMES * CLAP_N_MELS);
        assert!(mel_short.iter().all(|v| v.is_finite() && *v >= -100.1));

        // > 10 s -> truncated cleanly to 1001 frames
        let long_pcm = vec![0.25f32; CLAP_MAX_SAMPLES + 10_000];
        let (mel_long, frames_long) = compute_clap_mel_64(&long_pcm);
        assert_eq!(frames_long, CLAP_MAX_FRAMES);
        assert_eq!(mel_long.len(), CLAP_MAX_FRAMES * CLAP_N_MELS);
    }

    #[test]
    fn downsample_vad_probs_buckets_and_clamps_values() {
        assert!(downsample_vad_probs(&[], 0.032, 1.0).is_empty());
        assert!(downsample_vad_probs(&[0.5], 0.0, 1.0).is_empty());
        // 10 frames at 0.25 s each = 2.5 s -> 3 one-second buckets
        let probs = [0.0, 0.2, 0.4, 0.6, 1.5, -0.5, 0.8, 0.8, 0.5, f32::NAN];
        let out = downsample_vad_probs(&probs, 0.25, 1.0);
        assert_eq!(out.len(), 3);
        assert!((out[0] - 0.3).abs() < 1e-5);
        assert!((out[1] - 0.65).abs() < 1e-5);
        assert!((out[2] - 0.5).abs() < 1e-5);
    }

    #[test]
    fn estimate_camelot_key_detects_c_major_and_a_minor_triads() {
        let sr = 22_050u32;
        let len = sr as usize * 2;
        let synth = |freqs: &[f64]| -> Vec<f32> {
            (0..len)
                .map(|i| {
                    let t = (i as f64) / f64::from(sr);
                    let s: f64 = freqs.iter().map(|&f| (2.0 * PI * f * t).sin()).sum();
                    (s / freqs.len() as f64) as f32
                })
                .collect()
        };
        let c_major = synth(&[261.63, 329.63, 392.00]);
        assert_eq!(
            estimate_camelot_key_from_pcm(&c_major, sr).as_deref(),
            Some("8B")
        );

        let a_minor = synth(&[220.00, 261.63, 329.63]);
        assert_eq!(
            estimate_camelot_key_from_pcm(&a_minor, sr).as_deref(),
            Some("8A")
        );

        assert_eq!(estimate_camelot_key_from_pcm(&vec![0.0; len], sr), None);
        assert_eq!(estimate_camelot_key_from_pcm(&[0.5; 100], sr), None);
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

    #[test]
    fn decode_beat_this_logits_estimates_bpm_and_downbeat_fallback() {
        let frames = 250usize;
        let mut beat_logits = vec![-5.0f32; frames];
        for k in 0..8 {
            beat_logits[10 + k * 25] = 4.0;
        }
        let downbeat_logits = vec![-5.0f32; frames];

        let decoded = decode_beat_this_logits(&beat_logits, &downbeat_logits, 50.0);
        assert_eq!(decoded.bpm, Some(120.0));
        assert_eq!(decoded.beats.len(), 8);
        assert_eq!(decoded.downbeats, vec![decoded.beats[0], decoded.beats[4]]);
    }
}
