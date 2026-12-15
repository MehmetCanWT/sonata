//! mpv process management and IPC control for Sonata bit-perfect playback.
//!
//! 1. **Process Spawn**: starts a headless `mpv` (`--no-config`, `--idle`, direct PipeWire/PulseAudio/ALSA/CoreAudio/WASAPI output, gapless, `--ytdl=no`) with a
//!    per-process JSON IPC socket in the runtime directory and configurable audio device, exclusive mode, and video options.
//! 2. **Event Stream**: a reader task parses IPC messages into `MpvEvent`s (including live `audio-bitrate`,
//!    `audio-codec-name`, `audio-params`, `audio-out-params`, `audio-device-list`, and `current-ao` telemetry) sent to the front-end; mpv's stderr is forwarded to tracing after redaction.
//! 3. **Output Devices & Exclusive Mode**: filters virtual ALSA plugins, deduplicates `audio-device-list`, resolves unplugged-device fallback to `"auto"`, and gates exclusive mode by backend.
//! 4. **Quality Formatting**: `format_measured_audio_badge` and `compute_local_file_bitrate_kbps` turn live
//!    codec, bitrate, bit-depth, and sample-rate telemetry into crisp quality badges.
//! 5. **Unified DSP & Commands**: `MpvController` manages load, stop, pause, seek, volume, playback speed (`0.5..=2.0`),
//!    labeled `af` filter pipelines (10-band peaking EQ with `-12.0..=+12.0 dB` preamp/headroom trim and live `af-command` updates,
//!    EBU R128 dynamic loudnorm, and skip-silence), ReplayGain flags, bit-transparent DSP detection, audio device/exclusive switching, and video-mode reload.
//! 6. **Lifecycle**: `shutdown` and `Drop` terminate the child process and clean up the socket.

use crate::config::{
    eq_bands_are_flat, eq_headroom_trim_db, sanitize_audio_device, sanitize_eq_bands,
    sanitize_eq_preamp_db, NormalizationMode, DEFAULT_AUDIO_DEVICE, EQ_BAND_COUNT,
    EQ_BAND_FREQUENCIES_HZ,
};
use anyhow::{anyhow, Result};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use sonata_core::player::{AudioBackendKind, AudioDeviceKind, BitPerfectState};
use sonata_core::providers::hifi::{extract_badge_kbps, ResolvedStream};
use sonata_core::redaction::{
    json_payload as sanitize_payload, sensitive_text, stream_url as redact_mpv_url,
};
use std::collections::HashSet;
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};
use std::sync::Arc;
use std::time::Duration;
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};
#[cfg(windows)]
use tokio::net::windows::named_pipe::{ClientOptions, NamedPipeClient};
#[cfg(unix)]
use tokio::net::UnixStream;
use tokio::sync::{mpsc, Mutex};

pub const MIN_MPV_PLAYBACK_SPEED: f64 = 0.5;
pub const MAX_MPV_PLAYBACK_SPEED: f64 = 2.0;
pub const SKIP_SILENCE_AF_FILTER: &str =
    "@sonata_silence:lavfi=[silenceremove=start_periods=1:start_silence=0.15:start_threshold=-45dB:stop_periods=-1:stop_silence=0.35:stop_threshold=-45dB]";
pub const DYNAMIC_LOUDNORM_AF_FILTER: &str =
    "@sonata_loudnorm:lavfi=[loudnorm=I=-14:TP=-1.5:LRA=11]";

/// Builds `mpv` IPC `set_property` commands for `ab-loop-a` and `ab-loop-b` (`"no"` when cleared or invalid).
pub(crate) fn build_ab_loop_commands(start_secs: Option<f64>, end_secs: Option<f64>) -> [Value; 2] {
    let valid_pair = match (start_secs, end_secs) {
        (Some(a), Some(b)) => a.is_finite() && b.is_finite() && a >= 0.0 && b > a,
        _ => true,
    };
    let (a_val, b_val) = if valid_pair {
        (
            match start_secs {
                Some(s) if s.is_finite() && s >= 0.0 => json!(s),
                _ => json!("no"),
            },
            match end_secs {
                Some(e) if e.is_finite() && e >= 0.0 => json!(e),
                _ => json!("no"),
            },
        )
    } else {
        (json!("no"), json!("no"))
    };
    [
        json!(["set_property", "ab-loop-a", a_val]),
        json!(["set_property", "ab-loop-b", b_val]),
    ]
}

/// Clamps playback speed to `[0.5, 2.0]`, defaulting non-finite inputs to `1.0`.
pub fn clamp_playback_speed(speed: f64) -> f64 {
    if !speed.is_finite() {
        return 1.0;
    }
    speed.clamp(MIN_MPV_PLAYBACK_SPEED, MAX_MPV_PLAYBACK_SPEED)
}

/// Returns the active `mpv` audio-filter node string for skip-silence (automatically disabled during video playback).
pub fn skip_silence_af_filter(enabled: bool, video_mode: bool) -> &'static str {
    if enabled && !video_mode {
        SKIP_SILENCE_AF_FILTER
    } else {
        ""
    }
}

/// Returns `true` when the 10-band equalizer or non-zero preamp (`-12.0..=+12.0 dB`) is active.
pub fn is_effective_eq_active(
    eq_enabled: bool,
    eq_bands_db: &[f32; EQ_BAND_COUNT],
    eq_preamp_db: f32,
) -> bool {
    if !eq_enabled {
        return false;
    }
    let sanitized = sanitize_eq_bands(*eq_bands_db);
    let preamp = sanitize_eq_preamp_db(eq_preamp_db);
    !eq_bands_are_flat(&sanitized) || preamp.abs() >= 0.05
}

/// Returns `true` when no DSP stage (skip-silence, effective EQ/preamp, normalization, non-1x speed, crossfade, or automix) alters the audio stream.
#[allow(clippy::too_many_arguments)]
pub fn is_bit_transparent_dsp(
    skip_silence: bool,
    video_mode: bool,
    eq_enabled: bool,
    eq_bands_db: &[f32; EQ_BAND_COUNT],
    eq_preamp_db: f32,
    normalization_mode: NormalizationMode,
    speed: f64,
    crossfade_secs: u8,
    automix_enabled: bool,
) -> bool {
    let effective_skip_silence = skip_silence && !video_mode;
    let effective_eq_active = is_effective_eq_active(eq_enabled, eq_bands_db, eq_preamp_db);
    let effective_crossfade_active = !video_mode && (crossfade_secs > 0 || automix_enabled);
    !effective_skip_silence
        && !effective_eq_active
        && normalization_mode == NormalizationMode::Off
        && (speed - 1.0).abs() < 0.01
        && !effective_crossfade_active
}

/// Maps [`NormalizationMode`] to `mpv`'s `replaygain` property value (`"no"`, `"track"`, or `"album"`).
pub fn mpv_replaygain_property_value(mode: NormalizationMode) -> &'static str {
    match mode {
        NormalizationMode::Off | NormalizationMode::Dynamic => "no",
        NormalizationMode::ReplayGainTrack => "track",
        NormalizationMode::ReplayGainAlbum => "album",
    }
}

/// Computes the net `volume@trim` dB offset (`clean_preamp + eq_headroom_trim_db`),
/// trimming positive band boosts without cancelling the user's preamp gain.
pub fn compute_effective_eq_trim_db(bands: &[f32; EQ_BAND_COUNT], preamp_db: f32) -> f32 {
    let sanitized = sanitize_eq_bands(*bands);
    let clean_preamp = sanitize_eq_preamp_db(preamp_db);
    clean_preamp + eq_headroom_trim_db(&sanitized)
}

/// Builds the comma-separated labeled `mpv` `af` filter chain combining 10-band ISO EQ (`w=1.41`) + preamp trim, dynamic loudnorm, and skip-silence.
pub fn build_mpv_af_filter(
    skip_silence: bool,
    video_mode: bool,
    eq_enabled: bool,
    eq_bands_db: &[f32; EQ_BAND_COUNT],
    eq_preamp_db: f32,
    normalization_mode: NormalizationMode,
) -> String {
    let mut nodes: Vec<String> = Vec::new();
    let sanitized = sanitize_eq_bands(*eq_bands_db);
    let clean_preamp = sanitize_eq_preamp_db(eq_preamp_db);
    if is_effective_eq_active(eq_enabled, &sanitized, clean_preamp) {
        let trim = compute_effective_eq_trim_db(&sanitized, clean_preamp);
        let mut eq_chain = Vec::with_capacity(1 + EQ_BAND_COUNT);
        eq_chain.push(format!("volume@trim={trim:.1}dB"));
        for (i, (&freq, &db)) in EQ_BAND_FREQUENCIES_HZ
            .iter()
            .zip(sanitized.iter())
            .enumerate()
        {
            eq_chain.push(format!("equalizer@eq{i}=f={freq}:t=q:w=1.41:g={db:.1}"));
        }
        nodes.push(format!("@sonata_eq:lavfi=[{}]", eq_chain.join(",")));
    }
    if normalization_mode == NormalizationMode::Dynamic {
        nodes.push(DYNAMIC_LOUDNORM_AF_FILTER.to_string());
    }
    let silence = skip_silence_af_filter(skip_silence, video_mode);
    if !silence.is_empty() {
        nodes.push(silence.to_string());
    }
    nodes.join(",")
}

/// Tracks which labeled audio filter nodes and ReplayGain mode are currently mounted in `mpv`.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct MpvFilterMountState {
    pub eq_mounted: bool,
    pub dynamic_mounted: bool,
    pub silence_mounted: bool,
    pub replaygain_mode: NormalizationMode,
}

impl MpvFilterMountState {
    /// Computes the mount state matching an `mpv` instance configured with these flags and preamp gain.
    pub fn from_flags(
        skip_silence: bool,
        video_mode: bool,
        eq_enabled: bool,
        eq_bands_db: &[f32; EQ_BAND_COUNT],
        eq_preamp_db: f32,
        normalization_mode: NormalizationMode,
    ) -> Self {
        Self {
            eq_mounted: is_effective_eq_active(eq_enabled, eq_bands_db, eq_preamp_db),
            dynamic_mounted: normalization_mode == NormalizationMode::Dynamic,
            silence_mounted: skip_silence && !video_mode,
            replaygain_mode: normalization_mode,
        }
    }
}

/// Result of planning an incremental `mpv` DSP update from a prior [`MpvFilterMountState`].
#[derive(Debug, Clone, PartialEq)]
pub struct MpvFilterUpdatePlan {
    pub ipc_commands: Vec<Value>,
    pub next_mount_state: MpvFilterMountState,
}

/// Computes minimal `mpv` IPC commands for DSP updates:
/// uses glitch-free 4-arg `af-command` updates targeting named FFmpeg instances inside `@sonata_eq`
/// when EQ nodes are already mounted and filter topology is unchanged,
/// otherwise rebuilds `af` via `set_property("af", ...)` and updates `replaygain` on mode changes.
pub fn plan_mpv_filter_update(
    prev: MpvFilterMountState,
    skip_silence: bool,
    video_mode: bool,
    eq_enabled: bool,
    eq_bands_db: &[f32; EQ_BAND_COUNT],
    eq_preamp_db: f32,
    normalization_mode: NormalizationMode,
) -> MpvFilterUpdatePlan {
    let sanitized = sanitize_eq_bands(*eq_bands_db);
    let clean_preamp = sanitize_eq_preamp_db(eq_preamp_db);
    let next_mount_state = MpvFilterMountState::from_flags(
        skip_silence,
        video_mode,
        eq_enabled,
        &sanitized,
        clean_preamp,
        normalization_mode,
    );
    let mut ipc_commands = Vec::new();

    if mpv_replaygain_property_value(prev.replaygain_mode)
        != mpv_replaygain_property_value(normalization_mode)
    {
        ipc_commands.push(json!([
            "set_property",
            "replaygain",
            mpv_replaygain_property_value(normalization_mode)
        ]));
    }

    let other_nodes_unchanged = prev.dynamic_mounted == next_mount_state.dynamic_mounted
        && prev.silence_mounted == next_mount_state.silence_mounted;

    if prev.eq_mounted && next_mount_state.eq_mounted && other_nodes_unchanged {
        let trim = compute_effective_eq_trim_db(&sanitized, clean_preamp);
        ipc_commands.push(json!([
            "af-command",
            "sonata_eq",
            "volume",
            format!("{trim:.1}dB"),
            "volume@trim"
        ]));
        for (i, &db) in sanitized.iter().enumerate() {
            ipc_commands.push(json!([
                "af-command",
                "sonata_eq",
                "g",
                format!("{db:.1}"),
                format!("equalizer@eq{i}")
            ]));
        }
    } else if prev.eq_mounted != next_mount_state.eq_mounted || !other_nodes_unchanged {
        let spec = build_mpv_af_filter(
            skip_silence,
            video_mode,
            eq_enabled,
            &sanitized,
            clean_preamp,
            normalization_mode,
        );
        ipc_commands.push(json!(["set_property", "af", spec]));
    }

    MpvFilterUpdatePlan {
        ipc_commands,
        next_mount_state,
    }
}

/// Selectable audio output device reported by `mpv`'s `audio-device-list` property.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct AudioOutputDevice {
    pub name: String,
    pub description: String,
    #[serde(default)]
    pub kind: AudioDeviceKind,
    #[serde(default)]
    pub backend: AudioBackendKind,
    #[serde(default)]
    pub supports_exclusive: bool,
}

impl AudioOutputDevice {
    /// Builds an [`AudioOutputDevice`] with automatic OS-agnostic hardware and backend classification.
    pub fn new(name: impl Into<String>, description: impl Into<String>) -> Self {
        let name = name.into();
        let description = description.into();
        let (kind, backend, supports_exclusive) = classify_audio_device(&name, &description);
        Self {
            name,
            description,
            kind,
            backend,
            supports_exclusive,
        }
    }
}

/// Classifies an `mpv` audio output device into its hardware category, audio backend,
/// and whether exclusive/direct bit-perfect output is supported on this endpoint.
pub fn classify_audio_device(
    name: &str,
    description: &str,
) -> (AudioDeviceKind, AudioBackendKind, bool) {
    let lower_name = name.trim().to_ascii_lowercase();
    let lower_desc = description.trim().to_ascii_lowercase();
    let combined = format!("{lower_name} {lower_desc}");

    let backend = if lower_name.is_empty() || lower_name == DEFAULT_AUDIO_DEVICE {
        AudioBackendKind::Auto
    } else if lower_name == "pipewire"
        || lower_name.starts_with("pipewire/")
        || lower_name.starts_with("pipewire:")
        || lower_name == "alsa/pipewire"
    {
        AudioBackendKind::PipeWire
    } else if lower_name == "pulse"
        || lower_name.starts_with("pulse/")
        || lower_name.starts_with("pulse:")
        || lower_name == "alsa/pulse"
    {
        AudioBackendKind::PulseAudio
    } else if lower_name == "wasapi"
        || lower_name.starts_with("wasapi/")
        || lower_name.starts_with("wasapi:")
    {
        AudioBackendKind::Wasapi
    } else if lower_name == "coreaudio_exclusive"
        || lower_name.starts_with("coreaudio_exclusive/")
        || lower_name.starts_with("coreaudio_exclusive:")
    {
        AudioBackendKind::CoreAudioExclusive
    } else if lower_name == "coreaudio"
        || lower_name.starts_with("coreaudio/")
        || lower_name.starts_with("coreaudio:")
    {
        AudioBackendKind::CoreAudio
    } else if lower_name == "alsa" || lower_name.starts_with("alsa/") {
        AudioBackendKind::AlsaDirect
    } else {
        AudioBackendKind::Auto
    };

    let kind = if lower_name.is_empty() || lower_name == DEFAULT_AUDIO_DEVICE {
        AudioDeviceKind::SystemDefault
    } else if [
        "bluez",
        "bluetooth",
        "a2dp",
        "airpods",
        "bthhf",
        "bt_",
        "hands-free",
    ]
    .iter()
    .any(|kw| combined.contains(kw))
    {
        AudioDeviceKind::Bluetooth
    } else if [
        "iec958",
        "spdif",
        "s/pdif",
        "hdmi",
        "displayport",
        "optical",
        "toslink",
        "coax",
        "aes/ebu",
    ]
    .iter()
    .any(|kw| combined.contains(kw))
    {
        AudioDeviceKind::DigitalOut
    } else if [
        "usb",
        "dac",
        "fiio",
        "chord",
        "topping",
        "smsl",
        "ifi",
        "schiit",
        "focusrite",
        "motu",
        "rme",
        "dragonfly",
        "qudelix",
        "hidizs",
        "moondrop",
        "shanling",
        "hiby",
        "dongle",
        "khadas",
        "xmos",
        "sabre",
        "akm",
        "es90",
        "cs431",
        "cayin",
        "questyle",
        "earmen",
        "apple usb-c",
    ]
    .iter()
    .any(|kw| combined.contains(kw))
    {
        AudioDeviceKind::UsbDac
    } else if [
        "headphone",
        "headset",
        "earphone",
        "line out",
        "line-out",
        "lineout",
        "analog",
        "front:",
        "hw:",
        "plughw:",
    ]
    .iter()
    .any(|kw| combined.contains(kw))
    {
        AudioDeviceKind::Wired
    } else if [
        "speaker", "built-in", "builtin", "internal", "laptop", "macbook",
    ]
    .iter()
    .any(|kw| combined.contains(kw))
    {
        AudioDeviceKind::Speaker
    } else if backend == AudioBackendKind::AlsaDirect {
        AudioDeviceKind::Wired
    } else {
        AudioDeviceKind::Speaker
    };

    let supports_exclusive = match backend {
        AudioBackendKind::PipeWire | AudioBackendKind::PulseAudio => false,
        AudioBackendKind::AlsaDirect => {
            kind != AudioDeviceKind::Bluetooth
                && !lower_name.starts_with("alsa/default")
                && !lower_name.starts_with("alsa/sysdefault")
        }
        AudioBackendKind::Wasapi
        | AudioBackendKind::CoreAudio
        | AudioBackendKind::CoreAudioExclusive => kind != AudioDeviceKind::Bluetooth,
        AudioBackendKind::Auto => cfg!(any(target_os = "windows", target_os = "macos")),
    };

    (kind, backend, supports_exclusive)
}

/// Picks the best available direct-hardware output device for one-click bit-perfect playback.
///
/// Keeps `current_device` when it is already a direct exclusive endpoint; otherwise prefers
/// direct USB DACs (`alsa/hw:*`, `coreaudio_exclusive/*`, `wasapi/*`), then digital outputs,
/// then wired direct hardware devices.
pub fn recommend_bit_perfect_device(
    devices: &[AudioOutputDevice],
    current_device: &str,
) -> Option<String> {
    let current = sanitize_audio_device(current_device);
    if current != DEFAULT_AUDIO_DEVICE
        && devices
            .iter()
            .any(|d| d.name == current && d.supports_exclusive)
    {
        return Some(current);
    }

    let score = |dev: &AudioOutputDevice| -> u8 {
        if !dev.supports_exclusive || dev.name == DEFAULT_AUDIO_DEVICE {
            return 0;
        }
        let lower = dev.name.to_ascii_lowercase();
        let lower_desc = dev.description.to_ascii_lowercase();
        // Never auto-route to unverified HDMI/DisplayPort connectors (ALSA opens unplugged
        // HDMI ports silently, muting laptop speakers/headphones); users can still pick them manually.
        if lower.contains("hdmi")
            || lower.contains("displayport")
            || lower_desc.contains("hdmi")
            || lower_desc.contains("displayport")
        {
            return 0;
        }
        // On Linux ALSA, only auto-route to an explicit USB DAC or dedicated S/PDIF/Optical
        // output; hijacking built-in analog `alsa/front:*` away from PipeWire causes EBUSY or silence.
        if dev.backend == AudioBackendKind::AlsaDirect
            && dev.kind != AudioDeviceKind::UsbDac
            && !lower.starts_with("alsa/iec958:")
            && !lower_desc.contains("s/pdif")
            && !lower_desc.contains("spdif")
            && !lower_desc.contains("optical")
            && !lower_desc.contains("toslink")
        {
            return 0;
        }
        let kind_bonus = match dev.kind {
            AudioDeviceKind::UsbDac => 80,
            AudioDeviceKind::DigitalOut => 60,
            AudioDeviceKind::Wired => 40,
            AudioDeviceKind::Speaker => 20,
            AudioDeviceKind::Bluetooth | AudioDeviceKind::SystemDefault => 0,
        };
        let backend_bonus = if lower.starts_with("alsa/hw:")
            || lower.starts_with("coreaudio_exclusive")
            || dev.backend == AudioBackendKind::Wasapi
        {
            15
        } else if lower.starts_with("alsa/iec958:") || dev.backend == AudioBackendKind::CoreAudio {
            10
        } else if lower.starts_with("alsa/plughw:") {
            5
        } else {
            2
        };
        kind_bonus + backend_bonus
    };

    devices
        .iter()
        .filter(|d| score(d) > 0)
        .max_by_key(|d| score(d))
        .map(|d| d.name.clone())
}

/// Evaluates the truthful measured [`BitPerfectState`] from live stream parameters,
/// DSP transparency, and backend exclusive support.
#[allow(clippy::too_many_arguments)]
pub fn evaluate_bit_perfect_state(
    audio_exclusive: bool,
    exclusive_supported: bool,
    bit_transparent_dsp: bool,
    input_sample_rate_hz: Option<u32>,
    output_sample_rate_hz: Option<u32>,
    input_bit_depth: Option<u8>,
    output_bit_depth: Option<u8>,
    resampled: bool,
) -> BitPerfectState {
    let bit_depth_truncated = matches!(
        (input_bit_depth, output_bit_depth),
        (Some(in_bits), Some(out_bits)) if in_bits > 0 && out_bits > 0 && out_bits < in_bits
    );
    let sample_rate_matched = matches!(
        (input_sample_rate_hz, output_sample_rate_hz),
        (Some(in_hz), Some(out_hz)) if in_hz > 0 && out_hz > 0 && in_hz == out_hz
    );

    if audio_exclusive {
        if !exclusive_supported {
            return BitPerfectState::UnsupportedByDeviceOrOs;
        }
        if !bit_transparent_dsp {
            return BitPerfectState::BypassedByDsp;
        }
        if resampled || bit_depth_truncated {
            return BitPerfectState::Resampled;
        }
        return BitPerfectState::Active;
    }

    if resampled || bit_depth_truncated {
        return BitPerfectState::Resampled;
    }
    if !bit_transparent_dsp {
        return BitPerfectState::BypassedByDsp;
    }
    if sample_rate_matched {
        return BitPerfectState::RateMatchedShared;
    }
    BitPerfectState::Disabled
}

/// Returns `true` when an `mpv` audio initialization error indicates exclusive DAC contention
/// (e.g. PipeWire/PulseAudio holding an ALSA hardware device `EBUSY`, WASAPI `AUDCLNT_E_DEVICE_IN_USE`,
/// or CoreAudio hog-mode lock).
pub fn is_dac_busy_or_exclusive_error(error: &str) -> bool {
    let lower = error.to_ascii_lowercase();
    [
        "device or resource busy",
        "ebusy",
        "audclnt_e_device_in_use",
        "exclusive mode",
        "could not open/initialize audio device",
        "failed to initialize audio",
        "hog mode",
    ]
    .iter()
    .any(|kw| lower.contains(kw))
}

/// Returns `true` when an `mpv` `audio-device-list` entry represents `"auto"`, a supported
/// sound-server backend (`pipewire*`, `pulse*`, `coreaudio*`, `wasapi*`), or a real ALSA hardware device,
/// filtering virtual ALSA plugins/aliases and unsupported legacy backends.
pub fn is_supported_audio_device_entry(name: &str) -> bool {
    let trimmed = name.trim();
    if trimmed.is_empty() {
        return false;
    }
    let lower = trimmed.to_ascii_lowercase();
    if lower == DEFAULT_AUDIO_DEVICE {
        return true;
    }
    for prefix in [
        "pipewire",
        "pulse",
        "coreaudio",
        "coreaudio_exclusive",
        "wasapi",
    ] {
        if lower == prefix
            || lower
                .strip_prefix(prefix)
                .is_some_and(|rest| rest.starts_with('/') || rest.starts_with(':'))
        {
            return true;
        }
    }
    if lower == "alsa" {
        return true;
    }
    if let Some(sub) = lower.strip_prefix("alsa/") {
        let plugin = sub.split(':').next().unwrap_or(sub).trim();
        const BLOCKED_ALSA_PLUGINS: &[&str] = &[
            "lavrate",
            "samplerate",
            "speexrate",
            "speex",
            "upmix",
            "vdownmix",
            "jack",
            "oss",
            "usbstream",
            "null",
            "dmix",
            "dsnoop",
            "asym",
        ];
        if plugin.is_empty()
            || BLOCKED_ALSA_PLUGINS.contains(&plugin)
            || plugin.starts_with("surround")
        {
            return false;
        }
        return true;
    }
    false
}

/// Parses `mpv`'s `audio-device-list` JSON array, filtering virtual plugins, deduplicating by
/// device name in first-seen order, and ensuring `"auto"` appears first.
pub fn parse_audio_device_list(val: &Value) -> Vec<AudioOutputDevice> {
    let Some(entries) = val.as_array() else {
        return Vec::new();
    };
    let mut seen = HashSet::new();
    let mut auto_entry: Option<AudioOutputDevice> = None;
    let mut others = Vec::new();

    for entry in entries {
        let Some(obj) = entry.as_object() else {
            continue;
        };
        let Some(name) = obj
            .get("name")
            .and_then(|v| v.as_str())
            .map(str::trim)
            .filter(|s| !s.is_empty())
        else {
            continue;
        };
        if !is_supported_audio_device_entry(name) || !seen.insert(name.to_string()) {
            continue;
        }
        let description = obj
            .get("description")
            .and_then(|v| v.as_str())
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .unwrap_or(name)
            .to_string();
        let item = AudioOutputDevice::new(name, description);
        if name == DEFAULT_AUDIO_DEVICE {
            auto_entry = Some(item);
        } else {
            others.push(item);
        }
    }

    let mut out = Vec::with_capacity(1 + others.len());
    out.push(auto_entry.unwrap_or_else(|| AudioOutputDevice::new(DEFAULT_AUDIO_DEVICE, "Auto")));
    out.extend(others);
    out
}

/// Resolves the effective `mpv` audio device from the saved config and current device list,
/// returning `(effective_device, fallback_active)` without modifying the saved configuration.
pub fn resolve_effective_audio_device(
    configured: &str,
    available: &[AudioOutputDevice],
) -> (String, bool) {
    let sanitized = sanitize_audio_device(configured);
    if sanitized != DEFAULT_AUDIO_DEVICE
        && !available.is_empty()
        && !available.iter().any(|d| d.name == sanitized)
    {
        (DEFAULT_AUDIO_DEVICE.to_string(), true)
    } else {
        (sanitized, false)
    }
}

fn is_shared_server_audio_backend(name: &str) -> bool {
    let lower = name.trim().to_ascii_lowercase();
    lower == "pipewire"
        || lower.starts_with("pipewire/")
        || lower.starts_with("pipewire:")
        || lower == "pulse"
        || lower.starts_with("pulse/")
        || lower.starts_with("pulse:")
        || lower == "alsa/pipewire"
        || lower == "alsa/pulse"
}

fn is_direct_hardware_audio_backend(name: &str) -> bool {
    let lower = name.trim().to_ascii_lowercase();
    lower == "alsa"
        || (lower.starts_with("alsa/") && !is_shared_server_audio_backend(&lower))
        || lower == "wasapi"
        || lower.starts_with("wasapi/")
        || lower.starts_with("wasapi:")
        || lower == "coreaudio"
        || lower.starts_with("coreaudio/")
        || lower.starts_with("coreaudio:")
        || lower == "coreaudio_exclusive"
        || lower.starts_with("coreaudio_exclusive/")
        || lower.starts_with("coreaudio_exclusive:")
}

/// Returns `false` when the selected or active backend is a shared sound server (`pipewire` or `pulse`),
/// and `true` for direct hardware backends (`alsa`, `wasapi`, `coreaudio`) or `auto` when not backed by PipeWire/Pulse.
pub fn audio_backend_supports_exclusive(selected_device: &str, current_ao: Option<&str>) -> bool {
    if is_shared_server_audio_backend(selected_device) {
        return false;
    }
    if is_direct_hardware_audio_backend(selected_device) {
        return true;
    }
    !current_ao.is_some_and(is_shared_server_audio_backend)
}

/// Decoded `mpv` `audio-params` / `audio-out-params` property values.
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct MpvAudioParams {
    pub sample_rate_hz: Option<u32>,
    pub bit_depth: Option<u8>,
    pub format: Option<String>,
    pub channels: Option<u32>,
}

/// Maps an `mpv` `audio-params/format` string (such as `"s16"`, `"s24"`, `"s32"`, `"float"`) to bit depth.
pub fn bit_depth_from_mpv_format(format: &str) -> Option<u8> {
    let lower = format.trim().to_ascii_lowercase();
    if lower.is_empty() {
        return None;
    }
    if lower.starts_with("s16") || lower.starts_with("u16") {
        Some(16)
    } else if lower.starts_with("s24") || lower.starts_with("u24") {
        Some(24)
    } else if lower.starts_with("s32") || lower.starts_with("u32") || lower.starts_with("float") {
        Some(32)
    } else if lower.starts_with("double") {
        Some(64)
    } else if lower.starts_with("u8") || lower.starts_with("s8") {
        Some(8)
    } else {
        None
    }
}

/// Parses an `mpv` `audio-params` JSON value into [`MpvAudioParams`].
pub fn parse_mpv_audio_params(data: Option<&Value>) -> Option<MpvAudioParams> {
    let obj = data?.as_object()?;
    let sample_rate_hz = obj
        .get("samplerate")
        .and_then(|v| {
            v.as_u64().or_else(|| {
                v.as_f64()
                    .filter(|f| f.is_finite() && *f > 0.0)
                    .map(|f| f.round() as u64)
            })
        })
        .and_then(|r| u32::try_from(r).ok())
        .filter(|&r| r > 0);
    let format = obj
        .get("format")
        .and_then(|v| v.as_str())
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string);
    let bit_depth = format.as_deref().and_then(bit_depth_from_mpv_format);
    let channels = obj
        .get("channel-count")
        .and_then(|v| {
            v.as_u64().or_else(|| {
                v.as_f64()
                    .filter(|f| f.is_finite() && *f > 0.0)
                    .map(|f| f.round() as u64)
            })
        })
        .and_then(|c| u32::try_from(c).ok())
        .filter(|&c| c > 0);
    if sample_rate_hz.is_none() && bit_depth.is_none() && format.is_none() && channels.is_none() {
        return None;
    }
    Some(MpvAudioParams {
        sample_rate_hz,
        bit_depth,
        format,
        channels,
    })
}

/// Computes measured bitrate in kbps from raw file size in bytes and duration in seconds.
pub fn compute_bitrate_kbps_from_bytes(file_bytes: u64, duration_secs: f64) -> Option<u32> {
    if file_bytes == 0 || !duration_secs.is_finite() || duration_secs <= 0.5 {
        return None;
    }
    let kbps = ((file_bytes as f64) * 8.0 / duration_secs / 1000.0).round();
    if !kbps.is_finite() || kbps < 1.0 {
        return None;
    }
    Some(kbps.min(u32::MAX as f64) as u32)
}

/// Computes measured bitrate in kbps from a local audio file on disk and its duration in seconds.
pub fn compute_local_file_bitrate_kbps(local_path: &Path, duration_secs: f64) -> Option<u32> {
    let bytes = std::fs::metadata(local_path).ok()?.len();
    compute_bitrate_kbps_from_bytes(bytes, duration_secs)
}

/// Normalizes an `mpv` codec identifier into a crisp display label.
pub fn normalize_audio_codec_label(codec: &str) -> String {
    let trimmed = codec.trim();
    let lower = trimmed.to_ascii_lowercase();
    match lower.as_str() {
        "flac" => "FLAC".to_string(),
        "opus" => "OPUS".to_string(),
        "aac" => "AAC".to_string(),
        "alac" => "ALAC".to_string(),
        "mp3" | "mp3float" => "MP3".to_string(),
        "vorbis" => "VORBIS".to_string(),
        "wavpack" => "WV".to_string(),
        "ape" => "APE".to_string(),
        s if s.starts_with("pcm_") => "PCM".to_string(),
        s if s.starts_with("dsd_") => "DSD".to_string(),
        _ => trimmed.to_ascii_uppercase(),
    }
}

/// Returns whether a normalized or raw codec name represents a lossless audio format.
pub fn is_lossless_audio_codec(codec: &str) -> bool {
    let lower = codec.trim().to_ascii_lowercase();
    matches!(
        lower.as_str(),
        "flac" | "alac" | "wav" | "aiff" | "pcm" | "dsd" | "wv" | "wavpack" | "ape"
    ) || lower.starts_with("pcm_")
        || lower.starts_with("dsd_")
}

/// Formats a sample rate in Hz as a compact kHz label (`44100` -> `"44.1kHz"`, `96000` -> `"96kHz"`).
pub fn format_sample_rate_khz(sample_rate_hz: u32) -> String {
    if sample_rate_hz.is_multiple_of(1000) {
        format!("{}kHz", sample_rate_hz / 1000)
    } else {
        let khz = sample_rate_hz as f64 / 1000.0;
        let formatted = format!("{khz:.1}");
        format!(
            "{}kHz",
            formatted.trim_end_matches('0').trim_end_matches('.')
        )
    }
}

fn infer_codec_from_badge(badge: &str) -> Option<String> {
    let token = badge
        .split(|c: char| !c.is_ascii_alphanumeric())
        .find(|t| !t.is_empty())?;
    let upper = token.to_ascii_uppercase();
    match upper.as_str() {
        "FLAC" | "OPUS" | "AAC" | "ALAC" | "MP3" | "VORBIS" | "PCM" | "WAV" | "AIFF" | "DSD"
        | "APE" | "WV" => Some(upper),
        _ => None,
    }
}

/// Formats a measured audio quality badge such as `FLAC · 880 kbps · 16-bit/44.1kHz`,
/// `FLAC · 2450 kbps · 24-bit/96kHz`, `OPUS · 256 kbps`, or `AAC · 320 kbps`.
pub fn format_measured_audio_badge(
    codec: Option<&str>,
    bitrate_kbps: Option<u32>,
    bit_depth: Option<u8>,
    sample_rate_hz: Option<u32>,
    fallback_badge: Option<&str>,
) -> Option<String> {
    let codec_label = codec
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(normalize_audio_codec_label)
        .or_else(|| fallback_badge.and_then(infer_codec_from_badge))?;

    let resolved_kbps = bitrate_kbps
        .filter(|&k| k > 0)
        .or_else(|| fallback_badge.and_then(extract_badge_kbps));

    let mut parts = vec![codec_label.clone()];
    if let Some(kbps) = resolved_kbps {
        parts.push(format!("{kbps} kbps"));
    }

    if is_lossless_audio_codec(&codec_label) {
        let pcm_detail = match (
            bit_depth.filter(|&d| d > 0),
            sample_rate_hz.filter(|&r| r > 0),
        ) {
            (Some(depth), Some(rate)) => {
                Some(format!("{depth}-bit/{}", format_sample_rate_khz(rate)))
            }
            (Some(depth), None) => Some(format!("{depth}-bit")),
            (None, Some(rate)) => Some(format_sample_rate_khz(rate)),
            (None, None) => None,
        };
        if let Some(detail) = pcm_detail {
            parts.push(detail);
        }
    }

    if parts.len() == 1 && resolved_kbps.is_none() {
        return None;
    }

    Some(parts.join(" · "))
}

/// Options used to construct `mpv` spawn CLI arguments.
#[derive(Debug, Clone)]
pub struct MpvSpawnConfig<'a> {
    pub volume: u8,
    pub speed: f64,
    pub skip_silence: bool,
    pub video_mode: bool,
    pub gapless_enabled: bool,
    pub eq_enabled: bool,
    pub eq_bands_db: [f32; EQ_BAND_COUNT],
    pub eq_preamp_db: f32,
    pub normalization_mode: NormalizationMode,
    pub audio_device: &'a str,
    pub audio_exclusive: bool,
}

impl Default for MpvSpawnConfig<'_> {
    fn default() -> Self {
        Self {
            volume: 100,
            speed: 1.0,
            skip_silence: false,
            video_mode: false,
            gapless_enabled: true,
            eq_enabled: false,
            eq_bands_db: [0.0; EQ_BAND_COUNT],
            eq_preamp_db: 0.0,
            normalization_mode: NormalizationMode::Off,
            audio_device: DEFAULT_AUDIO_DEVICE,
            audio_exclusive: false,
        }
    }
}

/// Builds the `mpv` CLI argument list for spawning an IPC-controlled player instance.
///
/// When `cfg.audio_exclusive` is enabled, software DSP stages (`--af`, ReplayGain, non-1.0x speed)
/// are automatically bypassed so PCM reaches the hardware DAC bit-transparently.
pub fn build_mpv_spawn_args(cfg: &MpvSpawnConfig<'_>, sock_path: &Path) -> Vec<String> {
    let clamped_speed = if cfg.audio_exclusive {
        1.0
    } else {
        clamp_playback_speed(cfg.speed)
    };
    let gapless_flag = if cfg.gapless_enabled { "yes" } else { "no" };
    let effective_normalization = if cfg.audio_exclusive {
        NormalizationMode::Off
    } else {
        cfg.normalization_mode
    };
    let replaygain_flag = mpv_replaygain_property_value(effective_normalization);
    let effective_device = sanitize_audio_device(cfg.audio_device);
    let exclusive_flag = if cfg.audio_exclusive { "yes" } else { "no" };
    #[cfg(target_os = "macos")]
    let ao_flag = "--ao=coreaudio";
    #[cfg(target_os = "windows")]
    let ao_flag = "--ao=wasapi";
    #[cfg(not(any(target_os = "macos", target_os = "windows")))]
    let ao_flag = if effective_device.starts_with("alsa/") || effective_device == "alsa" {
        "--ao=alsa,pipewire,pulse"
    } else {
        "--ao=pipewire,pulse,alsa"
    };
    let mut args = vec![
        "--no-config".to_string(),
        "--idle=yes".to_string(),
        "--no-terminal".to_string(),
        "--msg-level=all=error".to_string(),
        format!("--gapless-audio={gapless_flag}"),
        format!("--replaygain={replaygain_flag}"),
        "--replaygain-clip=no".to_string(),
        ao_flag.to_string(),
        format!("--audio-device={effective_device}"),
        format!("--audio-exclusive={exclusive_flag}"),
        "--audio-client-name=Sonata".to_string(),
        "--aid=auto".to_string(),
        "--mute=no".to_string(),
        "--cache=yes".to_string(),
        "--cache-secs=20".to_string(),
        if cfg.video_mode {
            "--demuxer-max-bytes=32M"
        } else {
            "--demuxer-max-bytes=16M"
        }
        .to_string(),
        "--demuxer-max-back-bytes=8M".to_string(),
        "--network-timeout=8".to_string(),
        "--force-seekable=yes".to_string(),
        "--stream-lavf-o=reconnect=1,reconnect_streamed=1,reconnect_on_network_error=1,reconnect_delay_max=2".to_string(),
        format!("--volume={}", cfg.volume),
        format!("--speed={clamped_speed:.2}"),
        format!("--input-ipc-server={}", sock_path.display()),
        // The resolver supplies a direct media URL; mpv must not re-resolve it as a page.
        "--ytdl=no".to_string(),
    ];
    if cfg.video_mode {
        args.push("--vid=auto".to_string());
    } else {
        args.push("--no-video".to_string());
        args.push("--audio-display=no".to_string());
    }
    if !cfg.audio_exclusive {
        let af = build_mpv_af_filter(
            cfg.skip_silence,
            cfg.video_mode,
            cfg.eq_enabled,
            &cfg.eq_bands_db,
            cfg.eq_preamp_db,
            cfg.normalization_mode,
        );
        if !af.is_empty() {
            args.push(format!("--af={af}"));
        }
    }
    args
}

#[derive(Debug, Clone)]
pub enum MpvEvent {
    Position(f64),
    Duration(f64),
    Paused(bool),
    PlaybackStarted,
    TrackEnded,
    PlaybackError { error: String, file: Option<String> },
    AudioBitrate(Option<u64>),
    AudioCodec(Option<String>),
    AudioParams(Option<MpvAudioParams>),
    AudioOutParams(Option<MpvAudioParams>),
    AudioDevices(Vec<AudioOutputDevice>),
    CurrentAo(Option<String>),
    FileSize(Option<u64>),
    AudioOutputBusy(String),
}

/// Parses `mpv --version` output into `(major, minor)`.
pub fn parse_mpv_version(output: &str) -> Option<(u32, u32)> {
    let line = output.lines().next()?.trim();
    let rest = line.strip_prefix("mpv")?.trim_start();
    let version_token = rest.split_whitespace().next()?.trim_start_matches('v');
    let mut parts = version_token.split('.');
    let major: u32 = parts.next()?.parse().ok()?;
    let minor_digits: String = parts
        .next()?
        .chars()
        .take_while(|c| c.is_ascii_digit())
        .collect();
    if minor_digits.is_empty() {
        return None;
    }
    let minor: u32 = minor_digits.parse().ok()?;
    Some((major, minor))
}

/// Returns `true` when `mpv` supports the 5-argument `loadfile <url> replace <index> <options>` form (`>= 0.38`).
pub fn mpv_supports_loadfile_insert_index_for_version(version: (u32, u32)) -> bool {
    version >= (0, 38)
}

fn mpv_supports_loadfile_insert_index() -> bool {
    static SUPPORTS_INDEX: std::sync::OnceLock<bool> = std::sync::OnceLock::new();
    *SUPPORTS_INDEX.get_or_init(|| {
        let mpv_bin = crate::config::resolve_distro_binary("mpv");
        let mut cmd = Command::new(&mpv_bin);
        crate::config::configure_background_std_command(&mut cmd);
        cmd.arg("--version")
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::null());
        let Ok(mut child) = cmd.spawn() else {
            return false;
        };
        let deadline = std::time::Instant::now() + Duration::from_secs(3);
        let exited_ok = loop {
            match child.try_wait() {
                Ok(Some(status)) => break status.success(),
                Ok(None) if std::time::Instant::now() < deadline => {
                    std::thread::sleep(Duration::from_millis(15));
                }
                _ => {
                    let _ = child.kill();
                    let _ = child.wait();
                    break false;
                }
            }
        };
        if !exited_ok {
            return false;
        }
        let mut stdout_buf = Vec::new();
        if let Some(mut stdout) = child.stdout.take() {
            let _ = std::io::Read::read_to_end(&mut stdout, &mut stdout_buf);
        }
        let stdout = String::from_utf8_lossy(&stdout_buf);
        parse_mpv_version(&stdout).is_some_and(mpv_supports_loadfile_insert_index_for_version)
    })
}

/// Formats HTTP headers for `mpv`'s `http-header-fields` option (`Name: Value` comma-separated
/// with `\r`/`\n` stripped and `\` and `,` escaped).
pub fn format_mpv_http_header_fields(headers: &[(String, String)]) -> String {
    let escape = |text: &str| {
        text.replace(['\r', '\n'], "")
            .replace('\\', "\\\\")
            .replace(',', "\\,")
    };
    headers
        .iter()
        .map(|(name, value)| format!("{}: {}", escape(name), escape(value)))
        .collect::<Vec<_>>()
        .join(",")
}

/// Builds an `mpv` JSON IPC `loadfile` command compatible with both `< 0.38` (4-arg) and `>= 0.38` (5-arg with `-1`).
pub fn build_mpv_loadfile_command(
    url: &str,
    headers: &[(String, String)],
    start_secs: f64,
    use_insert_index: bool,
) -> Value {
    let mut options = serde_json::Map::new();
    if start_secs >= 0.05 {
        options.insert("start".to_string(), json!(format!("{start_secs:.2}")));
    }
    if !headers.is_empty() {
        options.insert(
            "http-header-fields".to_string(),
            json!(format_mpv_http_header_fields(headers)),
        );
    }
    if options.is_empty() {
        json!(["loadfile", url, "replace"])
    } else if use_insert_index {
        json!(["loadfile", url, "replace", -1, Value::Object(options)])
    } else {
        json!(["loadfile", url, "replace", Value::Object(options)])
    }
}

#[derive(Debug, Clone)]
struct MpvRuntimeState {
    volume: u8,
    speed: f64,
    skip_silence: bool,
    gapless_enabled: bool,
    video_mode: bool,
    eq_enabled: bool,
    eq_bands_db: [f32; EQ_BAND_COUNT],
    eq_preamp_db: f32,
    normalization_mode: NormalizationMode,
    audio_device: String,
    audio_exclusive: bool,
    filter_mount: MpvFilterMountState,
    alive: bool,
    last_url: Option<String>,
    last_headers: Vec<(String, String)>,
    ipc_generation: u64,
}

pub struct MpvController {
    child: Arc<Mutex<Option<Child>>>,
    child_pid: Arc<AtomicU32>,
    cmd_tx: std::sync::Mutex<mpsc::UnboundedSender<Value>>,
    sock_path: PathBuf,
    tmp_sock_dir: Option<PathBuf>,
    event_tx: mpsc::Sender<MpvEvent>,
    runtime: Arc<std::sync::Mutex<MpvRuntimeState>>,
    ipc_tasks: Arc<std::sync::Mutex<Vec<tokio::task::JoinHandle<()>>>>,
    shutdown: Arc<AtomicBool>,
}

struct ChildKillGuard(Option<Child>);

impl ChildKillGuard {
    fn disarm(&mut self) -> Option<Child> {
        self.0.take()
    }
}

impl Drop for ChildKillGuard {
    fn drop(&mut self) {
        if let Some(mut c) = self.0.take() {
            let pid = c.id();
            let _ = c.kill();
            let _ = c.wait();
            crate::config::unregister_managed_child_pid(pid);
        }
    }
}

#[cfg(unix)]
type MpvIpcStream = UnixStream;
#[cfg(windows)]
type MpvIpcStream = NamedPipeClient;

async fn connect_mpv_ipc(path: &Path) -> std::io::Result<MpvIpcStream> {
    #[cfg(unix)]
    {
        UnixStream::connect(path).await
    }
    #[cfg(windows)]
    {
        ClientOptions::new().open(path)
    }
}

fn remove_ipc_endpoint(path: &Path) {
    #[cfg(unix)]
    let _ = std::fs::remove_file(path);
    #[cfg(not(unix))]
    let _ = path;
}

#[cfg(any(unix, test))]
const MAX_UNIX_IPC_SOCKET_BYTES: usize = 100;

#[cfg(test)]
fn resolve_unix_ipc_socket_path_from(
    dirs_runtime_dir: Option<PathBuf>,
    xdg_runtime_dir: Option<&std::ffi::OsStr>,
    cache_dir: PathBuf,
    pid: u32,
) -> (PathBuf, PathBuf, bool) {
    resolve_unix_ipc_socket_path_with_suffix(dirs_runtime_dir, xdg_runtime_dir, cache_dir, pid, "")
}

#[cfg(any(unix, test))]
fn resolve_unix_ipc_socket_path_with_suffix(
    dirs_runtime_dir: Option<PathBuf>,
    xdg_runtime_dir: Option<&std::ffi::OsStr>,
    cache_dir: PathBuf,
    pid: u32,
    suffix: &str,
) -> (PathBuf, PathBuf, bool) {
    let (mut sock_dir, mut is_fallback) = match dirs_runtime_dir {
        Some(dir) => (dir, false),
        None => match xdg_runtime_dir
            .filter(|v| !v.is_empty())
            .map(PathBuf::from)
            .filter(|p| p.is_absolute())
        {
            Some(dir) => (dir, false),
            None => (cache_dir, true),
        },
    };
    let file_name = format!("sonata-mpv-{pid}{suffix}.sock");
    let mut sock_path = sock_dir.join(&file_name);
    // Keep socket paths under macOS's 104-byte sockaddr_un.sun_path limit.
    if sock_path.as_os_str().len() > MAX_UNIX_IPC_SOCKET_BYTES {
        let short_dir = PathBuf::from(format!("/tmp/snt-{pid}"));
        if short_dir.join(&file_name).as_os_str().len() <= MAX_UNIX_IPC_SOCKET_BYTES {
            sock_dir = short_dir;
            sock_path = sock_dir.join(&file_name);
            is_fallback = true;
        }
    }
    (sock_dir, sock_path, is_fallback)
}

impl MpvController {
    #[cfg(test)]
    pub(super) fn new_test_stub() -> (Self, mpsc::UnboundedReceiver<Value>) {
        let (cmd_tx, cmd_rx) = mpsc::unbounded_channel();
        let (event_tx, _event_rx) = mpsc::channel(4);
        let ctrl = Self {
            child: Arc::new(Mutex::new(None)),
            child_pid: Arc::new(AtomicU32::new(0)),
            cmd_tx: std::sync::Mutex::new(cmd_tx),
            sock_path: PathBuf::new(),
            tmp_sock_dir: None,
            event_tx,
            runtime: Arc::new(std::sync::Mutex::new(MpvRuntimeState {
                volume: 80,
                speed: 1.0,
                skip_silence: false,
                gapless_enabled: true,
                video_mode: false,
                eq_enabled: false,
                eq_bands_db: [0.0; EQ_BAND_COUNT],
                eq_preamp_db: 0.0,
                normalization_mode: NormalizationMode::Off,
                audio_device: DEFAULT_AUDIO_DEVICE.to_string(),
                audio_exclusive: false,
                filter_mount: MpvFilterMountState::default(),
                alive: true,
                last_url: None,
                last_headers: Vec::new(),
                ipc_generation: 1,
            })),
            ipc_tasks: Arc::new(std::sync::Mutex::new(Vec::new())),
            shutdown: Arc::new(AtomicBool::new(false)),
        };
        (ctrl, cmd_rx)
    }

    #[cfg(test)]
    pub(super) fn test_eq_preamp_db(&self) -> f32 {
        self.runtime.lock().expect("mpv runtime lock").eq_preamp_db
    }

    pub async fn spawn(volume: u8, event_tx: mpsc::Sender<MpvEvent>) -> Result<Self> {
        Self::spawn_with_suffix(volume, event_tx, "").await
    }

    pub async fn spawn_desktop(volume: u8, event_tx: mpsc::Sender<MpvEvent>) -> Result<Self> {
        Self::spawn_with_suffix(volume, event_tx, "").await
    }

    pub async fn spawn_with_suffix(
        volume: u8,
        event_tx: mpsc::Sender<MpvEvent>,
        suffix: &str,
    ) -> Result<Self> {
        Self::spawn_inner(volume, event_tx, suffix).await
    }

    async fn spawn_inner(
        volume: u8,
        event_tx: mpsc::Sender<MpvEvent>,
        suffix: &str,
    ) -> Result<Self> {
        let pid = std::process::id();
        #[cfg(unix)]
        let (sock_path, tmp_sock_dir) = {
            use std::os::unix::fs::DirBuilderExt as _;
            let xdg = std::env::var_os("XDG_RUNTIME_DIR");
            let (sock_dir, sock_path, is_fallback) = resolve_unix_ipc_socket_path_with_suffix(
                dirs::runtime_dir(),
                xdg.as_deref(),
                crate::config::AppConfig::cache_dir(),
                pid,
                suffix,
            );
            if is_fallback && sock_dir.starts_with("/tmp") {
                let file_name = sock_path
                    .file_name()
                    .and_then(|n| n.to_str())
                    .map(str::to_string)
                    .unwrap_or_else(|| format!("sonata-mpv-{pid}{suffix}.sock"));
                let mut created_dir: Option<PathBuf> = None;
                for _ in 0..8 {
                    let req = sonata_core::connect::generate_request_id();
                    let short: String = req
                        .chars()
                        .filter(|c| c.is_ascii_alphanumeric())
                        .take(8)
                        .collect();
                    let candidate = PathBuf::from(format!("/tmp/snt-{short}"));
                    if candidate.join(&file_name).as_os_str().len() > MAX_UNIX_IPC_SOCKET_BYTES {
                        continue;
                    }
                    let mut builder = std::fs::DirBuilder::new();
                    builder.mode(0o700);
                    match builder.create(&candidate) {
                        Ok(()) => {
                            let meta = std::fs::symlink_metadata(&candidate)?;
                            if meta.file_type().is_symlink() || !meta.is_dir() {
                                anyhow::bail!("refusing symlinked mpv IPC directory");
                            }
                            created_dir = Some(candidate);
                            break;
                        }
                        Err(e) if e.kind() == std::io::ErrorKind::AlreadyExists => continue,
                        Err(e) => return Err(e.into()),
                    }
                }
                let dir = created_dir
                    .ok_or_else(|| anyhow!("failed to create private /tmp mpv IPC directory"))?;
                let path = dir.join(&file_name);
                (path, Some(dir))
            } else {
                sonata_core::auth::ensure_private_dir(&sock_dir)?;
                let meta = std::fs::symlink_metadata(&sock_dir)?;
                if meta.file_type().is_symlink() || !meta.is_dir() {
                    anyhow::bail!("mpv IPC directory is a symlink or not a directory");
                }
                (sock_path, None)
            }
        };
        #[cfg(windows)]
        let (sock_path, tmp_sock_dir): (PathBuf, Option<PathBuf>) = (
            PathBuf::from(format!(r"\\.\pipe\sonata-mpv-{pid}{suffix}")),
            None,
        );
        let runtime = Arc::new(std::sync::Mutex::new(MpvRuntimeState {
            volume: volume.min(100),
            speed: 1.0,
            skip_silence: false,
            gapless_enabled: true,
            video_mode: false,
            eq_enabled: false,
            eq_bands_db: [0.0; EQ_BAND_COUNT],
            eq_preamp_db: 0.0,
            normalization_mode: NormalizationMode::Off,
            audio_device: DEFAULT_AUDIO_DEVICE.to_string(),
            audio_exclusive: false,
            filter_mount: MpvFilterMountState::default(),
            alive: true,
            last_url: None,
            last_headers: Vec::new(),
            ipc_generation: 1,
        }));
        let child_slot = Arc::new(Mutex::new(None));
        let child_pid = Arc::new(AtomicU32::new(0));
        let ipc_tasks = Arc::new(std::sync::Mutex::new(Vec::new()));
        let shutdown = Arc::new(AtomicBool::new(false));
        let (cmd_tx, cmd_rx) = mpsc::unbounded_channel::<Value>();

        let spawned_child = match Self::spawn_process_with_channel(
            &sock_path,
            &runtime,
            &child_slot,
            &child_pid,
            &ipc_tasks,
            event_tx.clone(),
            1,
            cmd_rx,
        )
        .await
        {
            Ok(child) => child,
            Err(err) => {
                remove_ipc_endpoint(&sock_path);
                if let Some(ref dir) = tmp_sock_dir {
                    let _ = std::fs::remove_dir(dir);
                }
                return Err(err);
            }
        };
        *child_slot.lock().await = Some(spawned_child);

        Ok(Self {
            child: child_slot,
            child_pid,
            cmd_tx: std::sync::Mutex::new(cmd_tx),
            sock_path,
            tmp_sock_dir,
            event_tx,
            runtime,
            ipc_tasks,
            shutdown,
        })
    }

    #[allow(clippy::too_many_arguments)]
    async fn spawn_process_with_channel(
        sock_path: &Path,
        runtime: &Arc<std::sync::Mutex<MpvRuntimeState>>,
        child_slot: &Arc<Mutex<Option<Child>>>,
        child_pid_slot: &Arc<AtomicU32>,
        ipc_tasks: &Arc<std::sync::Mutex<Vec<tokio::task::JoinHandle<()>>>>,
        event_tx: mpsc::Sender<MpvEvent>,
        ipc_generation: u64,
        mut cmd_rx: mpsc::UnboundedReceiver<Value>,
    ) -> Result<Child> {
        let _ = tokio::task::spawn_blocking(mpv_supports_loadfile_insert_index).await;
        remove_ipc_endpoint(sock_path);
        let (args, video_mode) = {
            let mut guard = runtime.lock().expect("mpv runtime lock");
            guard.filter_mount = MpvFilterMountState::from_flags(
                guard.skip_silence,
                guard.video_mode,
                guard.eq_enabled,
                &guard.eq_bands_db,
                guard.eq_preamp_db,
                guard.normalization_mode,
            );
            let spawn_cfg = MpvSpawnConfig {
                volume: guard.volume,
                speed: guard.speed,
                skip_silence: guard.skip_silence,
                video_mode: guard.video_mode,
                gapless_enabled: guard.gapless_enabled,
                eq_enabled: guard.eq_enabled,
                eq_bands_db: guard.eq_bands_db,
                eq_preamp_db: guard.eq_preamp_db,
                normalization_mode: guard.normalization_mode,
                audio_device: &guard.audio_device,
                audio_exclusive: guard.audio_exclusive,
            };
            (
                build_mpv_spawn_args(&spawn_cfg, sock_path),
                guard.video_mode,
            )
        };

        let mpv_bin = crate::config::resolve_distro_binary("mpv");
        let mut cmd = Command::new(&mpv_bin);
        cmd.args(&args);
        cmd.stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::piped());

        let mut child_guard = ChildKillGuard(Some(
            crate::config::spawn_process_lifetime_std_command(cmd)
                .map_err(|e| anyhow!("Failed to start mpv (is mpv installed?): {e}"))?,
        ));
        let mpv_pid = child_guard.0.as_ref().map_or(0, |c| c.id());
        crate::config::register_managed_child_pid(mpv_pid);
        child_pid_slot.store(mpv_pid, Ordering::Release);
        tracing::info!(
            event = "mpv_started",
            pid = mpv_pid,
            video_mode,
            ipc_path = %sock_path.display(),
            "mpv process started"
        );
        if let Some(stderr) = child_guard.0.as_mut().and_then(|c| c.stderr.take()) {
            let stderr_event_tx = event_tx.clone();
            std::thread::spawn(move || {
                use std::io::{BufRead, BufReader};
                for line in BufReader::new(stderr).lines().map_while(Result::ok) {
                    let clean = sensitive_text(&line);
                    let trimmed = clean.trim();
                    if !trimmed.is_empty() {
                        tracing::warn!(
                            event = "mpv_stderr",
                            pid = mpv_pid,
                            message = trimmed,
                            "mpv reported a diagnostic"
                        );
                        let lower = trimmed.to_ascii_lowercase();
                        if is_dac_busy_or_exclusive_error(trimmed)
                            || lower.contains("could not open/initialize audio device")
                            || lower.contains("audio: no audio")
                        {
                            let _ = stderr_event_tx
                                .try_send(MpvEvent::AudioOutputBusy(trimmed.to_string()));
                        }
                    }
                }
                tracing::debug!(
                    event = "mpv_stderr_closed",
                    pid = mpv_pid,
                    "mpv stderr closed"
                );
            });
        }

        let mut stream_opt = None;
        for _ in 0..40 {
            if let Ok(s) = connect_mpv_ipc(sock_path).await {
                stream_opt = Some(s);
                break;
            }
            tokio::time::sleep(Duration::from_millis(50)).await;
        }
        let Some(stream) = stream_opt else {
            child_pid_slot.store(0, Ordering::Release);
            if let Some(child) = child_guard.disarm() {
                let _ = tokio::task::spawn_blocking(move || reap_child_process(child)).await;
            }
            remove_ipc_endpoint(sock_path);
            return Err(anyhow!("Timed out waiting for mpv IPC socket"));
        };
        let (read_half, mut write_half) = tokio::io::split(stream);

        // Observe playback and audio quality/output properties before draining queued commands.
        let mut req_id: u64 = 1;
        for (id, prop) in [
            (1, "time-pos"),
            (2, "duration"),
            (3, "pause"),
            (4, "audio-bitrate"),
            (5, "audio-codec-name"),
            (6, "audio-params"),
            (7, "file-size"),
            (8, "audio-device-list"),
            (9, "audio-out-params"),
            (10, "current-ao"),
        ] {
            let cmd = json!(["observe_property", id, prop]);
            let payload = format!("{}\n", json!({ "command": cmd, "request_id": req_id }));
            req_id = req_id.wrapping_add(1);
            if write_half.write_all(payload.as_bytes()).await.is_err() {
                break;
            }
        }
        let _ = write_half.flush().await;

        let pending_device_list_reqs: Arc<std::sync::Mutex<HashSet<u64>>> =
            Arc::new(std::sync::Mutex::new(HashSet::new()));
        let writer_device_reqs = Arc::clone(&pending_device_list_reqs);
        let writer_handle = tokio::spawn(async move {
            while let Some(command) = cmd_rx.recv().await {
                let id = req_id;
                req_id = req_id.wrapping_add(1);
                let is_device_list_get = command.as_array().is_some_and(|arr| {
                    arr.len() == 2
                        && arr[0].as_str() == Some("get_property")
                        && arr[1].as_str() == Some("audio-device-list")
                });
                if is_device_list_get {
                    if let Ok(mut pending) = writer_device_reqs.lock() {
                        pending.insert(id);
                    }
                }
                let payload = format!("{}\n", json!({ "command": command, "request_id": id }));
                if tracing::enabled!(tracing::Level::DEBUG) {
                    let safe_command = sanitize_payload(&json!({ "command": command }));
                    tracing::debug!(
                        event = "mpv_ipc_send",
                        request_id = id,
                        command = %safe_command
                            .get("command")
                            .map(|v| serde_json::to_string(v)
                                .unwrap_or_else(|_| "[invalid]".to_string()))
                            .unwrap_or_else(|| "[invalid]".to_string())
                            .replace("null", "[null]"),
                        "sending mpv command"
                    );
                }
                if write_half.write_all(payload.as_bytes()).await.is_err() {
                    break;
                }
                if write_half.flush().await.is_err() {
                    break;
                }
            }
        });

        let runtime_reader = Arc::clone(runtime);
        let child_reader = Arc::clone(child_slot);
        let reader_device_reqs = Arc::clone(&pending_device_list_reqs);
        let reader_handle = tokio::spawn(async move {
            run_ipc_reader(
                read_half,
                runtime_reader,
                child_reader,
                reader_device_reqs,
                event_tx,
                ipc_generation,
            )
            .await;
        });

        if let Ok(mut guard) = ipc_tasks.lock() {
            for handle in guard.drain(..) {
                handle.abort();
            }
            guard.push(writer_handle);
            guard.push(reader_handle);
        }

        let child = child_guard
            .disarm()
            .ok_or_else(|| anyhow!("mpv child missing after IPC handshake"))?;
        Ok(child)
    }

    fn send(&self, command: Value) {
        if let Ok(tx) = self.cmd_tx.lock() {
            let _ = tx.send(command);
        }
    }

    pub fn load_url(&self, url: &str) {
        self.load_url_at(url, 0.0);
    }

    pub fn load_url_at(&self, url: &str, start_secs: f64) {
        self.load_media_at(url, &[], start_secs);
    }

    pub fn load_stream(&self, stream: &ResolvedStream) {
        self.load_stream_at(stream, 0.0);
    }

    pub fn load_stream_at(&self, stream: &ResolvedStream, start_secs: f64) {
        self.load_media_at(&stream.url, &stream.headers, start_secs);
    }

    fn load_media_at(&self, url: &str, headers: &[(String, String)], start_secs: f64) {
        if self.shutdown.load(Ordering::Acquire) || crate::config::is_process_shutting_down() {
            return;
        }
        let respawn_setup = {
            let mut guard = self.runtime.lock().expect("mpv runtime lock");
            guard.last_url = Some(url.to_string());
            guard.last_headers = headers.to_vec();
            let tx_closed = self.cmd_tx.lock().is_ok_and(|tx| tx.is_closed());
            if !guard.alive || tx_closed {
                guard.ipc_generation = guard.ipc_generation.wrapping_add(1);
                guard.alive = true;
                let (new_tx, new_rx) = mpsc::unbounded_channel();
                if let Ok(mut tx_guard) = self.cmd_tx.lock() {
                    *tx_guard = new_tx;
                }
                Some((guard.ipc_generation, new_rx))
            } else {
                None
            }
        };

        if let Some((next_gen, new_rx)) = respawn_setup {
            if let Ok(handle) = tokio::runtime::Handle::try_current() {
                let sock_path = self.sock_path.clone();
                let runtime = Arc::clone(&self.runtime);
                let child_slot = Arc::clone(&self.child);
                let child_pid = Arc::clone(&self.child_pid);
                let ipc_tasks = Arc::clone(&self.ipc_tasks);
                let shutdown = Arc::clone(&self.shutdown);
                let event_tx = self.event_tx.clone();
                let respawn_handle = handle.spawn(async move {
                    let mut child_guard = child_slot.lock().await;
                    if shutdown.load(Ordering::Acquire)
                        || runtime.lock().is_ok_and(|g| g.ipc_generation != next_gen)
                    {
                        return;
                    }
                    if let Some(old_child) = child_guard.take() {
                        child_pid.store(0, Ordering::Release);
                        let _ = tokio::task::spawn_blocking(move || reap_child_process(old_child))
                            .await;
                    }
                    match Self::spawn_process_with_channel(
                        &sock_path,
                        &runtime,
                        &child_slot,
                        &child_pid,
                        &ipc_tasks,
                        event_tx.clone(),
                        next_gen,
                        new_rx,
                    )
                    .await
                    {
                        Ok(new_child) => {
                            if shutdown.load(Ordering::Acquire) {
                                child_pid.store(0, Ordering::Release);
                                let _ = tokio::task::spawn_blocking(move || {
                                    reap_child_process(new_child)
                                })
                                .await;
                                return;
                            }
                            *child_guard = Some(new_child);
                        }
                        Err(err) => {
                            let last_url = {
                                let mut g = runtime.lock().expect("mpv runtime lock");
                                if g.ipc_generation == next_gen {
                                    g.alive = false;
                                }
                                g.last_url.clone()
                            };
                            let _ = event_tx
                                .send(MpvEvent::PlaybackError {
                                    error: format!("mpv_respawn_failed:{err}"),
                                    file: last_url,
                                })
                                .await;
                        }
                    }
                });
                if let Ok(mut guard) = self.ipc_tasks.lock() {
                    guard.push(respawn_handle);
                }
            } else if let Ok(mut guard) = self.runtime.lock() {
                guard.alive = false;
            }
        }

        tracing::debug!(
            event = "mpv_load_media",
            start_secs,
            media = %redact_mpv_url(url),
            "loading media into mpv"
        );
        let cmd = build_mpv_loadfile_command(
            url,
            headers,
            start_secs,
            mpv_supports_loadfile_insert_index(),
        );
        self.send(cmd);
        self.send(json!(["set_property", "mute", false]));
        self.send(json!(["set_property", "pause", false]));
    }

    pub fn stop(&self) {
        if let Ok(mut guard) = self.runtime.lock() {
            guard.last_url = None;
            guard.last_headers.clear();
        }
        self.send(json!(["stop"]));
    }

    pub fn set_paused(&self, paused: bool) {
        self.send(json!(["set_property", "pause", paused]));
    }

    pub fn seek_relative(&self, secs: f64) {
        self.send(json!(["seek", secs, "relative"]));
    }

    pub fn seek_absolute(&self, secs: f64) {
        self.send(json!(["seek", secs, "absolute"]));
    }

    pub fn set_volume(&self, volume: u8) {
        let clamped = volume.min(100);
        if let Ok(mut guard) = self.runtime.lock() {
            guard.volume = clamped;
        }
        self.send(json!(["set_property", "volume", clamped as f64]));
    }

    pub fn set_speed(&self, speed: f64) {
        let clamped = clamp_playback_speed(speed);
        if let Ok(mut guard) = self.runtime.lock() {
            guard.speed = clamped;
        }
        self.send(json!(["set_property", "speed", clamped]));
    }

    /// Sets or clears `mpv`'s `ab-loop-a` and `ab-loop-b` loop points (`"no"` when `None`).
    pub fn set_ab_loop(&self, start_secs: Option<f64>, end_secs: Option<f64>) {
        for cmd in build_ab_loop_commands(start_secs, end_secs) {
            self.send(cmd);
        }
    }

    fn apply_filter_plan(&self, plan: MpvFilterUpdatePlan) {
        for cmd in plan.ipc_commands {
            self.send(cmd);
        }
    }

    pub fn set_skip_silence(&self, enabled: bool) {
        let plan = {
            let mut guard = self.runtime.lock().expect("mpv runtime lock");
            guard.skip_silence = enabled;
            let plan = plan_mpv_filter_update(
                guard.filter_mount,
                guard.skip_silence,
                guard.video_mode,
                guard.eq_enabled,
                &guard.eq_bands_db,
                guard.eq_preamp_db,
                guard.normalization_mode,
            );
            guard.filter_mount = plan.next_mount_state;
            plan
        };
        self.apply_filter_plan(plan);
    }

    /// Configures the 10-band parametric equalizer and preamp trim (`-12.0..=+12.0 dB`) via glitch-free `af-command` updates when mounted.
    pub fn set_equalizer(&self, enabled: bool, bands_db: [f32; EQ_BAND_COUNT], preamp_db: f32) {
        let sanitized = sanitize_eq_bands(bands_db);
        let sanitized_preamp = sanitize_eq_preamp_db(preamp_db);
        let plan = {
            let mut guard = self.runtime.lock().expect("mpv runtime lock");
            guard.eq_enabled = enabled;
            guard.eq_bands_db = sanitized;
            guard.eq_preamp_db = sanitized_preamp;
            let plan = plan_mpv_filter_update(
                guard.filter_mount,
                guard.skip_silence,
                guard.video_mode,
                guard.eq_enabled,
                &guard.eq_bands_db,
                guard.eq_preamp_db,
                guard.normalization_mode,
            );
            guard.filter_mount = plan.next_mount_state;
            plan
        };
        self.apply_filter_plan(plan);
    }

    /// Updates only the equalizer preamp gain (`-12.0..=+12.0 dB`).
    pub fn set_equalizer_preamp(&self, preamp_db: f32) {
        let sanitized_preamp = sanitize_eq_preamp_db(preamp_db);
        let plan = {
            let mut guard = self.runtime.lock().expect("mpv runtime lock");
            guard.eq_preamp_db = sanitized_preamp;
            let plan = plan_mpv_filter_update(
                guard.filter_mount,
                guard.skip_silence,
                guard.video_mode,
                guard.eq_enabled,
                &guard.eq_bands_db,
                guard.eq_preamp_db,
                guard.normalization_mode,
            );
            guard.filter_mount = plan.next_mount_state;
            plan
        };
        self.apply_filter_plan(plan);
    }

    /// Configures audio loudness normalization (`Off`, `ReplayGainTrack`, `ReplayGainAlbum`, or `Dynamic`).
    pub fn set_normalization_mode(&self, mode: NormalizationMode) {
        let plan = {
            let mut guard = self.runtime.lock().expect("mpv runtime lock");
            guard.normalization_mode = mode;
            let plan = plan_mpv_filter_update(
                guard.filter_mount,
                guard.skip_silence,
                guard.video_mode,
                guard.eq_enabled,
                &guard.eq_bands_db,
                guard.eq_preamp_db,
                guard.normalization_mode,
            );
            guard.filter_mount = plan.next_mount_state;
            plan
        };
        self.apply_filter_plan(plan);
    }

    /// Toggles `mpv`'s `gapless-audio` property (`"yes"` or `"no"`).
    pub fn set_gapless(&self, enabled: bool) {
        if let Ok(mut guard) = self.runtime.lock() {
            guard.gapless_enabled = enabled;
        }
        self.send(json!([
            "set_property",
            "gapless-audio",
            if enabled { "yes" } else { "no" }
        ]));
    }

    /// Selects the active `mpv` audio output device (or `"auto"`), persisting it in runtime state for respawns.
    pub fn set_audio_device(&self, device: &str) {
        let sanitized = sanitize_audio_device(device);
        if let Ok(mut guard) = self.runtime.lock() {
            guard.audio_device = sanitized.clone();
        }
        #[cfg(not(any(target_os = "macos", target_os = "windows")))]
        {
            let ao = if sanitized.starts_with("alsa/") || sanitized == "alsa" {
                "alsa,pipewire,pulse"
            } else {
                "pipewire,pulse,alsa"
            };
            self.send(json!(["set_property", "ao", ao]));
        }
        self.send(json!(["set_property", "audio-device", sanitized]));
        self.send(json!(["ao-reload"]));
    }

    /// Toggles `mpv`'s `audio-exclusive` property (`"yes"` or `"no"`) and reloads the audio output.
    pub fn set_audio_exclusive(&self, enabled: bool) {
        if let Ok(mut guard) = self.runtime.lock() {
            guard.audio_exclusive = enabled;
        }
        self.send(json!([
            "set_property",
            "audio-exclusive",
            if enabled { "yes" } else { "no" }
        ]));
        self.send(json!(["ao-reload"]));
    }

    /// Queries `mpv` for the current `audio-device-list` so newly plugged/unplugged devices appear.
    pub fn refresh_audio_devices(&self) {
        self.send(json!(["get_property", "audio-device-list"]));
    }

    /// Reloads the `mpv` child process with `--vid=auto` or `--no-video`, preserving playback position and headers.
    pub async fn set_video_mode(
        &self,
        enabled: bool,
        url: Option<String>,
        headers: Vec<(String, String)>,
        seek_secs: Option<f64>,
    ) -> Result<()> {
        let mut child_guard = self.child.lock().await;
        let (next_gen, target_media) = {
            let mut state = self.runtime.lock().expect("mpv runtime lock");
            state.ipc_generation = state.ipc_generation.wrapping_add(1);
            state.video_mode = enabled;
            state.alive = true;
            let resolved_media = match url {
                Some(u) if !u.is_empty() => {
                    state.last_url = Some(u.clone());
                    state.last_headers = headers.clone();
                    Some((u, headers))
                }
                _ => state.last_url.clone().map(|prev| {
                    let hdrs = if headers.is_empty() {
                        state.last_headers.clone()
                    } else {
                        state.last_headers = headers.clone();
                        headers
                    };
                    (prev, hdrs)
                }),
            };
            (state.ipc_generation, resolved_media)
        };

        self.send(json!(["quit"]));
        tokio::time::sleep(Duration::from_millis(40)).await;
        if let Ok(mut guard) = self.ipc_tasks.lock() {
            for handle in guard.drain(..) {
                handle.abort();
            }
        }
        if let Some(old_child) = child_guard.take() {
            let _ = tokio::task::spawn_blocking(move || reap_child_process(old_child)).await;
        }
        #[cfg(unix)]
        let _ = tokio::fs::remove_file(&self.sock_path).await;

        let (new_tx, new_rx) = mpsc::unbounded_channel();
        let spawned_child = match Self::spawn_process_with_channel(
            &self.sock_path,
            &self.runtime,
            &self.child,
            &self.child_pid,
            &self.ipc_tasks,
            self.event_tx.clone(),
            next_gen,
            new_rx,
        )
        .await
        {
            Ok(child) => child,
            Err(err) => {
                if let Ok(mut state) = self.runtime.lock() {
                    if state.ipc_generation == next_gen {
                        state.alive = false;
                    }
                }
                return Err(anyhow!("Failed to reload mpv for video mode: {err}"));
            }
        };

        *child_guard = Some(spawned_child);
        if let Ok(mut tx_guard) = self.cmd_tx.lock() {
            *tx_guard = new_tx;
        }
        drop(child_guard);

        if let Some((media_url, media_headers)) = target_media {
            self.load_media_at(&media_url, &media_headers, seek_secs.unwrap_or(0.0));
        }
        Ok(())
    }

    pub async fn shutdown(&self) {
        self.shutdown.store(true, Ordering::Release);
        if let Ok(mut guard) = self.runtime.lock() {
            guard.ipc_generation = guard.ipc_generation.wrapping_add(1);
            guard.alive = false;
        }
        self.send(json!(["quit"]));
        tokio::time::sleep(Duration::from_millis(25)).await;
        if let Ok(mut guard) = self.ipc_tasks.lock() {
            for handle in guard.drain(..) {
                handle.abort();
            }
        }
        let tracked_pid = self.child_pid.swap(0, Ordering::AcqRel);
        let child = match tokio::time::timeout(Duration::from_millis(200), self.child.lock()).await
        {
            Ok(mut guard) => guard.take(),
            Err(_) => {
                if tracked_pid != 0 {
                    crate::config::kill_pid_now(tracked_pid);
                    crate::config::unregister_managed_child_pid(tracked_pid);
                }
                None
            }
        };
        let sock_path = self.sock_path.clone();
        let tmp_sock_dir = self.tmp_sock_dir.clone();
        let _ = tokio::task::spawn_blocking(move || {
            if let Some(mut c) = child {
                let pid = c.id();
                if c.try_wait().ok().flatten().is_none() {
                    let _ = c.kill();
                    let _ = c.wait();
                }
                crate::config::unregister_managed_child_pid(pid);
            } else if tracked_pid != 0 {
                crate::config::kill_pid_now(tracked_pid);
                crate::config::unregister_managed_child_pid(tracked_pid);
            }
            remove_ipc_endpoint(&sock_path);
            if let Some(dir) = tmp_sock_dir {
                let _ = std::fs::remove_dir(dir);
            }
        })
        .await;
    }
}

fn reap_child_process(mut child: Child) {
    let pid = child.id();
    if let Ok(Some(_)) = child.try_wait() {
        crate::config::unregister_managed_child_pid(pid);
        return;
    }
    for _ in 0..10 {
        std::thread::sleep(Duration::from_millis(20));
        if let Ok(Some(_)) = child.try_wait() {
            crate::config::unregister_managed_child_pid(pid);
            return;
        }
    }
    let _ = child.kill();
    let _ = child.wait();
    crate::config::unregister_managed_child_pid(pid);
}

async fn run_ipc_reader<R: tokio::io::AsyncRead + Unpin>(
    read_half: R,
    runtime_reader: Arc<std::sync::Mutex<MpvRuntimeState>>,
    child_reader: Arc<Mutex<Option<Child>>>,
    pending_device_list_reqs: Arc<std::sync::Mutex<HashSet<u64>>>,
    event_tx: mpsc::Sender<MpvEvent>,
    ipc_generation: u64,
) {
    let mut lines = BufReader::new(read_half).lines();
    let mut last_bitrate_kbps: Option<Option<u32>> = None;
    let mut last_codec: Option<Option<String>> = None;
    let mut last_params: Option<Option<MpvAudioParams>> = None;
    let mut last_out_params: Option<Option<MpvAudioParams>> = None;
    let mut last_audio_devices: Option<Vec<AudioOutputDevice>> = None;
    let mut last_current_ao: Option<Option<String>> = None;
    let mut last_file_size: Option<Option<u64>> = None;
    while let Ok(Some(line)) = lines.next_line().await {
        if runtime_reader
            .lock()
            .is_ok_and(|g| g.ipc_generation != ipc_generation)
        {
            break;
        }
        let Ok(val) = serde_json::from_str::<Value>(&line) else {
            continue;
        };
        if val.get("event").is_none() {
            if let Some(req_id) = val.get("request_id").and_then(|v| v.as_u64()) {
                let is_device_list_reply = pending_device_list_reqs
                    .lock()
                    .is_ok_and(|mut pending| pending.remove(&req_id));
                if is_device_list_reply
                    && val.get("error").and_then(|e| e.as_str()) == Some("success")
                {
                    let devices = val
                        .get("data")
                        .map(parse_audio_device_list)
                        .unwrap_or_default();
                    last_audio_devices = Some(devices.clone());
                    let _ = event_tx.send(MpvEvent::AudioDevices(devices)).await;
                }
            }
        }
        match val.get("event").and_then(|e| e.as_str()) {
            Some("end-file") => {
                tracing::debug!(
                    event = "mpv_end_file",
                    payload = %sanitize_payload(&val),
                    "mpv ended media"
                );
            }
            Some("property-change") => {}
            Some(event) => {
                tracing::debug!(event = "mpv_event", mpv_event = event, "mpv event");
            }
            None => {}
        }
        match val.get("event").and_then(|e| e.as_str()) {
            Some("start-file") => {
                last_bitrate_kbps = None;
                last_codec = None;
                last_params = None;
                last_out_params = None;
                last_file_size = None;
            }
            Some("property-change") => {
                let name = val.get("name").and_then(|n| n.as_str()).unwrap_or("");
                let data = val.get("data");
                match name {
                    "time-pos" => {
                        if let Some(pos) = data.and_then(|d| d.as_f64()) {
                            let _ = event_tx.try_send(MpvEvent::Position(pos));
                        }
                    }
                    "duration" => {
                        if let Some(dur) = data.and_then(|d| d.as_f64()) {
                            let _ = event_tx.send(MpvEvent::Duration(dur)).await;
                        }
                    }
                    "pause" => {
                        if let Some(p) = data.and_then(|d| d.as_bool()) {
                            let _ = event_tx.send(MpvEvent::Paused(p)).await;
                        }
                    }
                    "audio-bitrate" => {
                        let bps = data
                            .and_then(|d| {
                                d.as_u64().or_else(|| {
                                    d.as_f64()
                                        .filter(|f| f.is_finite() && *f >= 0.0)
                                        .map(|f| f.round() as u64)
                                })
                            })
                            .filter(|&v| v > 0);
                        let kbps = bps
                            .map(|v| ((v as f64) / 1000.0).round() as u32)
                            .filter(|&k| k > 0);
                        if last_bitrate_kbps != Some(kbps) {
                            last_bitrate_kbps = Some(kbps);
                            let _ = event_tx.send(MpvEvent::AudioBitrate(bps)).await;
                        }
                    }
                    "audio-codec-name" => {
                        let codec = data
                            .and_then(|d| d.as_str())
                            .map(str::trim)
                            .filter(|s| !s.is_empty())
                            .map(str::to_string);
                        if last_codec.as_ref() != Some(&codec) {
                            last_codec = Some(codec.clone());
                            let _ = event_tx.send(MpvEvent::AudioCodec(codec)).await;
                        }
                    }
                    "audio-params" => {
                        let params = parse_mpv_audio_params(data);
                        if last_params.as_ref() != Some(&params) {
                            last_params = Some(params.clone());
                            let _ = event_tx.send(MpvEvent::AudioParams(params)).await;
                        }
                    }
                    "audio-out-params" => {
                        let params = parse_mpv_audio_params(data);
                        if last_out_params.as_ref() != Some(&params) {
                            last_out_params = Some(params.clone());
                            let _ = event_tx.send(MpvEvent::AudioOutParams(params)).await;
                        }
                    }
                    "audio-device-list" => {
                        let devices = data.map(parse_audio_device_list).unwrap_or_default();
                        if last_audio_devices.as_ref() != Some(&devices) {
                            last_audio_devices = Some(devices.clone());
                            let _ = event_tx.send(MpvEvent::AudioDevices(devices)).await;
                        }
                    }
                    "current-ao" => {
                        let ao = data
                            .and_then(|d| d.as_str())
                            .map(str::trim)
                            .filter(|s| !s.is_empty())
                            .map(str::to_string);
                        if last_current_ao.as_ref() != Some(&ao) {
                            last_current_ao = Some(ao.clone());
                            let _ = event_tx.send(MpvEvent::CurrentAo(ao)).await;
                        }
                    }
                    "file-size" => {
                        let bytes = data
                            .and_then(|d| {
                                d.as_u64().or_else(|| {
                                    d.as_f64()
                                        .filter(|f| f.is_finite() && *f > 0.0)
                                        .map(|f| f.round() as u64)
                                })
                            })
                            .filter(|&v| v > 0);
                        if last_file_size != Some(bytes) {
                            last_file_size = Some(bytes);
                            let _ = event_tx.send(MpvEvent::FileSize(bytes)).await;
                        }
                    }
                    _ => {}
                }
            }
            Some("end-file") => {
                last_bitrate_kbps = None;
                last_codec = None;
                last_params = None;
                last_out_params = None;
                last_file_size = None;
                match val.get("reason").and_then(|r| r.as_str()) {
                    Some("eof") => {
                        let _ = event_tx.send(MpvEvent::TrackEnded).await;
                    }
                    Some("error") => {
                        let msg = val
                            .get("file_error")
                            .and_then(|e| e.as_str())
                            .unwrap_or("mpv_playback_error")
                            .to_string();
                        let file = val
                            .pointer("/playlist_entry/filename")
                            .and_then(|v| v.as_str())
                            .or_else(|| val.get("file").and_then(|v| v.as_str()))
                            .map(str::to_string);
                        let _ = event_tx
                            .send(MpvEvent::PlaybackError { error: msg, file })
                            .await;
                    }
                    _ => {}
                }
            }
            Some("playback-restart") => {
                let _ = event_tx.send(MpvEvent::PlaybackStarted).await;
            }
            _ => {}
        }
    }

    let unexpected_exit = {
        let mut guard = runtime_reader.lock().expect("mpv runtime lock");
        if guard.ipc_generation == ipc_generation {
            guard.alive = false;
            Some(guard.last_url.clone())
        } else {
            None
        }
    };
    if let Some(last_url) = unexpected_exit {
        let mut child_guard = child_reader.lock().await;
        let still_current = runtime_reader
            .lock()
            .is_ok_and(|g| g.ipc_generation == ipc_generation);
        if still_current {
            if let Some(old_child) = child_guard.take() {
                let _ = tokio::task::spawn_blocking(move || reap_child_process(old_child)).await;
            }
        }
        drop(child_guard);
        if still_current {
            tracing::warn!(
                event = "mpv_ipc_eof",
                ipc_generation,
                "mpv IPC closed unexpectedly; marked controller dead and reaped child"
            );
            let _ = event_tx
                .send(MpvEvent::PlaybackError {
                    error: "mpv_exited_unexpectedly".to_string(),
                    file: last_url,
                })
                .await;
        }
    }
}

impl Drop for MpvController {
    fn drop(&mut self) {
        self.shutdown.store(true, Ordering::Release);
        if let Ok(mut guard) = self.ipc_tasks.lock() {
            for handle in guard.drain(..) {
                handle.abort();
            }
        }
        let tracked_pid = self.child_pid.swap(0, Ordering::AcqRel);
        let mut reaped_via_handle = false;
        if let Ok(mut guard) = self.child.try_lock() {
            if let Some(mut c) = guard.take() {
                reaped_via_handle = true;
                let pid = c.id();
                let _ = c.kill();
                crate::config::unregister_managed_child_pid(pid);
                if c.try_wait().ok().flatten().is_none()
                    && std::thread::Builder::new()
                        .name("mpv-reap".into())
                        .spawn(move || {
                            let _ = c.wait();
                        })
                        .is_err()
                {
                    // Spawn failed; best-effort reap skipped to avoid blocking caller.
                }
            }
        }
        if !reaped_via_handle && tracked_pid != 0 {
            crate::config::kill_pid_now(tracked_pid);
            crate::config::unregister_managed_child_pid(tracked_pid);
        }
        remove_ipc_endpoint(&self.sock_path);
        if let Some(ref dir) = self.tmp_sock_dir {
            let _ = std::fs::remove_dir(dir);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::{
        bit_depth_from_mpv_format, build_mpv_spawn_args, clamp_playback_speed,
        compute_bitrate_kbps_from_bytes, compute_effective_eq_trim_db,
        compute_local_file_bitrate_kbps, format_measured_audio_badge, format_sample_rate_khz,
        parse_mpv_audio_params, skip_silence_af_filter, MpvAudioParams, MpvSpawnConfig,
        SKIP_SILENCE_AF_FILTER,
    };
    use crate::downloads::test_support::TempTestDir;
    use serde_json::json;
    use std::path::Path;

    #[test]
    fn formats_measured_flac_opus_and_aac_badges() {
        assert_eq!(
            format_measured_audio_badge(Some("flac"), Some(880), Some(16), Some(44100), None),
            Some("FLAC · 880 kbps · 16-bit/44.1kHz".to_string())
        );
        assert_eq!(
            format_measured_audio_badge(Some("flac"), Some(720), Some(16), Some(44100), None),
            Some("FLAC · 720 kbps · 16-bit/44.1kHz".to_string())
        );
        assert_eq!(
            format_measured_audio_badge(Some("flac"), Some(2450), Some(24), Some(96000), None),
            Some("FLAC · 2450 kbps · 24-bit/96kHz".to_string())
        );
        assert_eq!(
            format_measured_audio_badge(Some("opus"), Some(256), Some(32), Some(48000), None),
            Some("OPUS · 256 kbps".to_string())
        );
        assert_eq!(
            format_measured_audio_badge(Some("aac"), Some(320), Some(16), Some(44100), None),
            Some("AAC · 320 kbps".to_string())
        );
        assert_eq!(
            format_measured_audio_badge(
                Some("opus"),
                None,
                None,
                None,
                Some("OPUS 256kbps · Extreme")
            ),
            Some("OPUS · 256 kbps".to_string())
        );
        assert_eq!(
            format_measured_audio_badge(None, None, None, None, Some("Stopped")),
            None
        );
    }

    #[test]
    fn computes_measured_bitrate_from_local_file_size() {
        // 19,800,000 bytes over 180 seconds = 880 kbps exact
        assert_eq!(
            compute_bitrate_kbps_from_bytes(19_800_000, 180.0),
            Some(880)
        );
        // 16,200,000 bytes over 180 seconds = 720 kbps exact
        assert_eq!(
            compute_bitrate_kbps_from_bytes(16_200_000, 180.0),
            Some(720)
        );
        // 22,345,757 bytes over 201.28 seconds = 888 kbps lossless FLAC
        assert_eq!(
            compute_bitrate_kbps_from_bytes(22_345_757, 201.28),
            Some(888)
        );
        assert_eq!(
            format_measured_audio_badge(
                Some("flac"),
                compute_bitrate_kbps_from_bytes(22_345_757, 201.28),
                Some(16),
                Some(44100),
                None,
            ),
            Some("FLAC · 888 kbps · 16-bit/44.1kHz".to_string())
        );
        assert_eq!(compute_bitrate_kbps_from_bytes(0, 180.0), None);
        assert_eq!(compute_bitrate_kbps_from_bytes(1024, 0.0), None);

        let dir = TempTestDir::new("mpv_bitrate");
        let file_path = dir.path().join("track.flac");
        // 220_000 bytes over 2.0 seconds = 880 kbps
        std::fs::write(&file_path, vec![0u8; 220_000]).expect("write test audio file");
        assert_eq!(compute_local_file_bitrate_kbps(&file_path, 2.0), Some(880));
    }

    #[test]
    fn parses_mpv_audio_params_and_bit_depth() {
        assert_eq!(bit_depth_from_mpv_format("s16"), Some(16));
        assert_eq!(bit_depth_from_mpv_format("s16p"), Some(16));
        assert_eq!(bit_depth_from_mpv_format("s24"), Some(24));
        assert_eq!(bit_depth_from_mpv_format("s32p"), Some(32));
        assert_eq!(bit_depth_from_mpv_format("float"), Some(32));
        assert_eq!(format_sample_rate_khz(44100), "44.1kHz");
        assert_eq!(format_sample_rate_khz(48000), "48kHz");
        assert_eq!(format_sample_rate_khz(96000), "96kHz");

        let parsed = parse_mpv_audio_params(Some(&json!({
            "format": "s24",
            "samplerate": 96000,
            "channels": "stereo",
            "channel-count": 2
        })));
        assert_eq!(
            parsed,
            Some(MpvAudioParams {
                sample_rate_hz: Some(96000),
                bit_depth: Some(24),
                format: Some("s24".to_string()),
                channels: Some(2),
            })
        );
        let parsed_51 = parse_mpv_audio_params(Some(&json!({
            "format": "floatp",
            "samplerate": 48000,
            "channel-count": 6
        })));
        assert_eq!(
            parsed_51,
            Some(MpvAudioParams {
                sample_rate_hz: Some(48000),
                bit_depth: Some(32),
                format: Some("floatp".to_string()),
                channels: Some(6),
            })
        );
        assert_eq!(parse_mpv_audio_params(Some(&json!(null))), None);
    }

    #[test]
    fn clamps_speed_and_formats_skip_silence_and_video_args() {
        assert_eq!(clamp_playback_speed(0.1), 0.5);
        assert_eq!(clamp_playback_speed(1.25), 1.25);
        assert_eq!(clamp_playback_speed(3.5), 2.0);
        assert_eq!(clamp_playback_speed(f64::NAN), 1.0);

        let ab_set = super::build_ab_loop_commands(Some(120.5), Some(128.5));
        assert_eq!(ab_set[0], json!(["set_property", "ab-loop-a", 120.5]));
        assert_eq!(ab_set[1], json!(["set_property", "ab-loop-b", 128.5]));

        let ab_clear = super::build_ab_loop_commands(None, None);
        assert_eq!(ab_clear[0], json!(["set_property", "ab-loop-a", "no"]));
        assert_eq!(ab_clear[1], json!(["set_property", "ab-loop-b", "no"]));

        let ab_invalid = super::build_ab_loop_commands(Some(10.0), Some(5.0));
        assert_eq!(ab_invalid[0], json!(["set_property", "ab-loop-a", "no"]));
        assert_eq!(ab_invalid[1], json!(["set_property", "ab-loop-b", "no"]));

        assert_eq!(skip_silence_af_filter(false, false), "");
        assert_eq!(skip_silence_af_filter(true, false), SKIP_SILENCE_AF_FILTER);
        assert_eq!(skip_silence_af_filter(true, true), "");

        let audio_args = build_mpv_spawn_args(
            &MpvSpawnConfig {
                volume: 85,
                speed: 1.5,
                skip_silence: true,
                ..Default::default()
            },
            Path::new("/tmp/test.sock"),
        );
        assert!(!audio_args.contains(&"--really-quiet".to_string()));
        assert!(audio_args.contains(&"--no-terminal".to_string()));
        assert!(audio_args.contains(&"--msg-level=all=error".to_string()));
        assert!(audio_args.contains(&"--no-video".to_string()));
        assert!(audio_args.contains(&"--audio-display=no".to_string()));
        assert!(audio_args.contains(&"--cache-secs=20".to_string()));
        assert!(audio_args.contains(&"--demuxer-max-bytes=16M".to_string()));
        assert!(audio_args.contains(&"--demuxer-max-back-bytes=8M".to_string()));
        assert!(audio_args.contains(&"--speed=1.50".to_string()));
        assert!(audio_args.contains(&format!("--af={SKIP_SILENCE_AF_FILTER}")));

        let video_args = build_mpv_spawn_args(
            &MpvSpawnConfig {
                volume: 85,
                speed: 1.25,
                skip_silence: true,
                video_mode: true,
                ..Default::default()
            },
            Path::new("/tmp/test.sock"),
        );
        assert!(video_args.contains(&"--vid=auto".to_string()));
        assert!(!video_args.contains(&"--no-video".to_string()));
        assert!(video_args.contains(&"--demuxer-max-bytes=32M".to_string()));
        assert!(video_args.contains(&"--demuxer-max-back-bytes=8M".to_string()));
        assert!(!video_args.iter().any(|arg| arg.starts_with("--af=")));
        assert!(video_args.contains(&"--gapless-audio=yes".to_string()));

        let no_gapless_args = build_mpv_spawn_args(
            &MpvSpawnConfig {
                volume: 85,
                gapless_enabled: false,
                ..Default::default()
            },
            Path::new("/tmp/test.sock"),
        );
        assert!(no_gapless_args.contains(&"--gapless-audio=no".to_string()));
        assert!(no_gapless_args.contains(&"--replaygain=no".to_string()));
        assert!(no_gapless_args.contains(&"--replaygain-clip=no".to_string()));
    }

    #[test]
    fn builds_unified_dsp_spawn_args_and_detects_bit_transparent_path() {
        use super::{build_mpv_af_filter, is_bit_transparent_dsp};
        use crate::config::NormalizationMode;

        assert!(is_bit_transparent_dsp(
            false,
            false,
            false,
            &[0.0; 10],
            0.0,
            NormalizationMode::Off,
            1.0,
            0,
            false,
        ));
        // Flat EQ stays bit-transparent even when eq_enabled=true
        assert!(is_bit_transparent_dsp(
            false,
            false,
            true,
            &[0.0, 0.04, -0.04, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0],
            0.0,
            NormalizationMode::Off,
            1.0,
            0,
            false,
        ));
        // Non-zero preamp when EQ is disabled stays bit-transparent; when enabled breaks bit-transparency
        assert!(is_bit_transparent_dsp(
            false,
            false,
            false,
            &[0.0; 10],
            4.0,
            NormalizationMode::Off,
            1.0,
            0,
            false,
        ));
        assert!(!is_bit_transparent_dsp(
            false,
            false,
            true,
            &[0.0; 10],
            3.5,
            NormalizationMode::Off,
            1.0,
            0,
            false,
        ));
        // Video mode bypasses skip_silence & automix so it remains bit-transparent when nothing else is active
        assert!(is_bit_transparent_dsp(
            true,
            true,
            false,
            &[0.0; 10],
            0.0,
            NormalizationMode::Off,
            1.0,
            0,
            true,
        ));
        // Any active DSP disables bit-transparent status
        assert!(!is_bit_transparent_dsp(
            true,
            false,
            false,
            &[0.0; 10],
            0.0,
            NormalizationMode::Off,
            1.0,
            0,
            false,
        ));
        assert!(!is_bit_transparent_dsp(
            false,
            true,
            true,
            &[4.5, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0],
            0.0,
            NormalizationMode::Off,
            1.0,
            0,
            false,
        ));
        assert!(!is_bit_transparent_dsp(
            false,
            false,
            false,
            &[0.0; 10],
            0.0,
            NormalizationMode::ReplayGainTrack,
            1.0,
            0,
            false,
        ));
        assert!(!is_bit_transparent_dsp(
            false,
            false,
            false,
            &[0.0; 10],
            0.0,
            NormalizationMode::Off,
            1.25,
            0,
            false,
        ));
        assert!(!is_bit_transparent_dsp(
            false,
            false,
            false,
            &[0.0; 10],
            0.0,
            NormalizationMode::Off,
            1.0,
            3,
            false,
        ));
        // Standalone automix (even with crossfade_secs == 0) is not bit-transparent
        assert!(!is_bit_transparent_dsp(
            false,
            false,
            false,
            &[0.0; 10],
            0.0,
            NormalizationMode::Off,
            1.0,
            0,
            true,
        ));

        // Positive preamp applies cleanly without cancelling against headroom
        assert!((compute_effective_eq_trim_db(&[0.0; 10], 4.5) - 4.5).abs() < 1e-6);
        assert!(
            (compute_effective_eq_trim_db(
                &[4.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0],
                3.0
            ) - (-1.0))
                .abs()
                < 1e-6
        );
        assert!(
            (compute_effective_eq_trim_db(
                &[-2.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0],
                5.0
            ) - 5.0)
                .abs()
                < 1e-6
        );

        // Flat EQ bypass omits af filter completely
        assert_eq!(
            build_mpv_af_filter(false, false, true, &[0.0; 10], 0.0, NormalizationMode::Off),
            ""
        );
        let preamp_only_af =
            build_mpv_af_filter(false, false, true, &[0.0; 10], 3.5, NormalizationMode::Off);
        assert!(preamp_only_af.starts_with("@sonata_eq:lavfi=[volume@trim=3.5dB,"));

        // Video mode bypasses ONLY skip_silence; EQ and Dynamic loudnorm stay active
        let video_dsp_af = build_mpv_af_filter(
            true,
            true,
            true,
            &[4.5, 3.0, 2.0, 0.0, 0.0, 0.0, 0.5, 0.5, 1.0, 1.0],
            0.0,
            NormalizationMode::Dynamic,
        );
        assert!(video_dsp_af.starts_with(
            "@sonata_eq:lavfi=[volume@trim=-4.5dB,equalizer@eq0=f=31:t=q:w=1.41:g=4.5,"
        ));
        assert!(video_dsp_af.contains("equalizer@eq9=f=16000:t=q:w=1.41:g=1.0]"));
        assert!(video_dsp_af.contains("@sonata_loudnorm:lavfi=[loudnorm=I=-14:TP=-1.5:LRA=11]"));
        assert!(!video_dsp_af.contains("@sonata_silence"));

        // Negative-only EQ curve trims 0.0 dB (not positive)
        let cut_only_af = build_mpv_af_filter(
            false,
            false,
            true,
            &[-3.0, -1.0, 0.0, 0.0, -2.0, 0.0, 0.0, 0.0, 0.0, 0.0],
            0.0,
            NormalizationMode::Off,
        );
        assert!(cut_only_af.starts_with("@sonata_eq:lavfi=[volume@trim=0.0dB,"));

        // ReplayGain spawn args
        let track_args = build_mpv_spawn_args(
            &MpvSpawnConfig {
                volume: 80,
                normalization_mode: NormalizationMode::ReplayGainTrack,
                ..Default::default()
            },
            Path::new("/tmp/test.sock"),
        );
        assert!(track_args.contains(&"--replaygain=track".to_string()));
        assert!(track_args.contains(&"--replaygain-clip=no".to_string()));
        assert!(!track_args.iter().any(|a| a.starts_with("--af=")));

        let album_args = build_mpv_spawn_args(
            &MpvSpawnConfig {
                volume: 80,
                video_mode: true,
                eq_enabled: true,
                eq_bands_db: [4.5, 3.0, 2.0, 0.0, 0.0, 0.0, 0.5, 0.5, 1.0, 1.0],
                normalization_mode: NormalizationMode::ReplayGainAlbum,
                ..Default::default()
            },
            Path::new("/tmp/test.sock"),
        );
        assert!(album_args.contains(&"--replaygain=album".to_string()));
        assert!(album_args.contains(&"--replaygain-clip=no".to_string()));
        assert!(album_args
            .iter()
            .any(|a| a.starts_with("--af=@sonata_eq:lavfi=[volume@trim=-4.5dB,")));

        let dynamic_args = build_mpv_spawn_args(
            &MpvSpawnConfig {
                volume: 80,
                skip_silence: true,
                normalization_mode: NormalizationMode::Dynamic,
                ..Default::default()
            },
            Path::new("/tmp/test.sock"),
        );
        assert!(dynamic_args.contains(&"--replaygain=no".to_string()));
        assert!(dynamic_args.contains(&"--replaygain-clip=no".to_string()));
        assert!(dynamic_args.contains(&format!(
            "--af=@sonata_loudnorm:lavfi=[loudnorm=I=-14:TP=-1.5:LRA=11],{SKIP_SILENCE_AF_FILTER}"
        )));
    }

    #[test]
    fn plans_live_af_commands_vs_topology_rebuilds() {
        use super::{plan_mpv_filter_update, MpvFilterMountState};
        use crate::config::NormalizationMode;

        // 1. Mounting EQ from off -> rebuilds unified `af` via set_property
        let initial = MpvFilterMountState::default();
        let mount_plan = plan_mpv_filter_update(
            initial,
            false,
            false,
            true,
            &[4.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0],
            0.0,
            NormalizationMode::Off,
        );
        assert!(mount_plan.next_mount_state.eq_mounted);
        assert_eq!(mount_plan.ipc_commands.len(), 1);
        assert_eq!(mount_plan.ipc_commands[0][0], "set_property");
        assert_eq!(mount_plan.ipc_commands[0][1], "af");

        // 2. Dragging slider while EQ already mounted -> 11 glitch-free 4-arg `af-command` updates
        let drag_plan = plan_mpv_filter_update(
            mount_plan.next_mount_state,
            false,
            false,
            true,
            &[6.5, 1.5, 0.0, -1.0, 2.0, 0.0, 0.5, -0.5, 1.0, 1.5],
            0.0,
            NormalizationMode::Off,
        );
        assert!(drag_plan.next_mount_state.eq_mounted);
        assert_eq!(drag_plan.ipc_commands.len(), 11);
        assert_eq!(
            drag_plan.ipc_commands[0],
            json!(["af-command", "sonata_eq", "volume", "-6.5dB", "volume@trim"])
        );
        assert_eq!(
            drag_plan.ipc_commands[1],
            json!(["af-command", "sonata_eq", "g", "6.5", "equalizer@eq0"])
        );
        assert_eq!(
            drag_plan.ipc_commands[4],
            json!(["af-command", "sonata_eq", "g", "-1.0", "equalizer@eq3"])
        );
        assert_eq!(
            drag_plan.ipc_commands[10],
            json!(["af-command", "sonata_eq", "g", "1.5", "equalizer@eq9"])
        );

        // 3. Resetting to flat while enabled -> unmounts EQ via set_property("af", "")
        let flat_plan = plan_mpv_filter_update(
            drag_plan.next_mount_state,
            false,
            false,
            true,
            &[0.0; 10],
            0.0,
            NormalizationMode::Off,
        );
        assert!(!flat_plan.next_mount_state.eq_mounted);
        assert_eq!(
            flat_plan.ipc_commands,
            vec![json!(["set_property", "af", ""])]
        );

        // 4. Dragging sliders while EQ disabled -> zero IPC commands
        let disabled_drag = plan_mpv_filter_update(
            flat_plan.next_mount_state,
            false,
            false,
            false,
            &[5.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0],
            0.0,
            NormalizationMode::Off,
        );
        assert!(disabled_drag.ipc_commands.is_empty());

        // 5. Switching normalization Off -> ReplayGainTrack -> Dynamic -> Off
        let rg_track = plan_mpv_filter_update(
            mount_plan.next_mount_state,
            false,
            false,
            true,
            &[4.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0],
            0.0,
            NormalizationMode::ReplayGainTrack,
        );
        // ReplayGain property changes AND EQ stays mounted -> set_property("replaygain", "track") + 11 af-commands
        assert_eq!(
            rg_track.ipc_commands[0],
            json!(["set_property", "replaygain", "track"])
        );
        assert_eq!(rg_track.ipc_commands.len(), 12);

        let dyn_plan = plan_mpv_filter_update(
            rg_track.next_mount_state,
            false,
            false,
            true,
            &[4.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0],
            0.0,
            NormalizationMode::Dynamic,
        );
        assert_eq!(
            dyn_plan.ipc_commands[0],
            json!(["set_property", "replaygain", "no"])
        );
        assert_eq!(dyn_plan.ipc_commands[1][0], "set_property");
        assert_eq!(dyn_plan.ipc_commands[1][1], "af");
        assert!(dyn_plan.ipc_commands[1][2]
            .as_str()
            .unwrap()
            .contains("@sonata_loudnorm:lavfi=[loudnorm=I=-14:TP=-1.5:LRA=11]"));
    }

    #[test]
    fn formats_http_header_fields_and_loadfile_version_compatibility() {
        use super::{
            build_mpv_loadfile_command, format_mpv_http_header_fields,
            mpv_supports_loadfile_insert_index_for_version, parse_mpv_version,
        };

        let headers = vec![
            ("User-Agent".to_string(), "Sonata/1.0, Linux".to_string()),
            ("X-Custom".to_string(), r"a\b".to_string()),
        ];
        assert_eq!(
            format_mpv_http_header_fields(&headers),
            r"User-Agent: Sonata/1.0\, Linux,X-Custom: a\\b"
        );

        let crlf_headers = vec![
            (
                "X-Emby-Token\r\nEvil".to_string(),
                "abc\r\nX-Injected: 1".to_string(),
            ),
            ("Referer".to_string(), "https://example.com/\n".to_string()),
        ];
        let formatted_crlf = format_mpv_http_header_fields(&crlf_headers);
        assert!(!formatted_crlf.contains('\r'));
        assert!(!formatted_crlf.contains('\n'));
        assert_eq!(
            formatted_crlf,
            "X-Emby-TokenEvil: abcX-Injected: 1,Referer: https://example.com/"
        );

        assert_eq!(
            parse_mpv_version("mpv 0.38.0 Copyright © 2000-2024"),
            Some((0, 38))
        );
        assert_eq!(parse_mpv_version("mpv v0.37.0-git"), Some((0, 37)));
        assert_eq!(parse_mpv_version("mpv 0.34.1"), Some((0, 34)));
        assert_eq!(parse_mpv_version("mpv 1.0.0"), Some((1, 0)));
        assert!(!mpv_supports_loadfile_insert_index_for_version((0, 37)));
        assert!(mpv_supports_loadfile_insert_index_for_version((0, 38)));

        let cmd_old = build_mpv_loadfile_command(
            "https://example.com/a.m4a",
            &[(
                "Referer".to_string(),
                "https://music.youtube.com/".to_string(),
            )],
            12.5,
            false,
        );
        assert_eq!(
            cmd_old,
            json!([
                "loadfile",
                "https://example.com/a.m4a",
                "replace",
                {
                    "start": "12.50",
                    "http-header-fields": "Referer: https://music.youtube.com/"
                }
            ])
        );

        let cmd_new = build_mpv_loadfile_command(
            "https://example.com/a.m4a",
            &[(
                "Referer".to_string(),
                "https://music.youtube.com/".to_string(),
            )],
            12.5,
            true,
        );
        assert_eq!(
            cmd_new,
            json!([
                "loadfile",
                "https://example.com/a.m4a",
                "replace",
                -1,
                {
                    "start": "12.50",
                    "http-header-fields": "Referer: https://music.youtube.com/"
                }
            ])
        );
    }

    #[cfg(unix)]
    #[tokio::test]
    async fn unexpected_ipc_eof_marks_dead_reaps_child_and_emits_playback_error() {
        use super::{run_ipc_reader, MpvEvent, MpvRuntimeState};
        use std::process::{Command, Stdio};
        use std::sync::{Arc, Mutex as StdMutex};
        use tokio::net::UnixStream;
        use tokio::sync::{mpsc, Mutex};

        let (read_half, write_half) = UnixStream::pair().expect("unix stream pair");
        let child = Command::new("true")
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .spawn()
            .expect("spawn dummy child");
        let child_slot = Arc::new(Mutex::new(Some(child)));
        let runtime = Arc::new(StdMutex::new(MpvRuntimeState {
            volume: 80,
            speed: 1.0,
            skip_silence: false,
            gapless_enabled: true,
            video_mode: false,
            eq_enabled: false,
            eq_bands_db: [0.0; super::EQ_BAND_COUNT],
            eq_preamp_db: 0.0,
            normalization_mode: crate::config::NormalizationMode::Off,
            audio_device: crate::config::DEFAULT_AUDIO_DEVICE.to_string(),
            audio_exclusive: false,
            filter_mount: super::MpvFilterMountState::default(),
            alive: true,
            last_url: Some("https://example.com/video.mp4".to_string()),
            last_headers: Vec::new(),
            ipc_generation: 7,
        }));
        let (event_tx, mut event_rx) = mpsc::channel(8);

        let reader_handle = tokio::spawn(run_ipc_reader(
            read_half,
            Arc::clone(&runtime),
            Arc::clone(&child_slot),
            Arc::new(std::sync::Mutex::new(std::collections::HashSet::new())),
            event_tx,
            7,
        ));

        drop(write_half);
        reader_handle.await.expect("reader task");

        assert!(!runtime.lock().expect("runtime lock").alive);
        assert!(child_slot.lock().await.is_none());
        let ev = event_rx.recv().await.expect("playback error event");
        assert!(matches!(
            ev,
            MpvEvent::PlaybackError { file: Some(f), .. } if f == "https://example.com/video.mp4"
        ));
    }

    #[test]
    fn filters_dedups_and_orders_audio_device_list() {
        use super::{is_supported_audio_device_entry, parse_audio_device_list, AudioOutputDevice};

        // Supported backends & hardware ALSA devices
        assert!(is_supported_audio_device_entry("auto"));
        assert!(is_supported_audio_device_entry("pipewire"));
        assert!(is_supported_audio_device_entry(
            "pipewire/alsa_output.pci-0000_00_1f.3.analog-stereo"
        ));
        assert!(is_supported_audio_device_entry("pulse"));
        assert!(is_supported_audio_device_entry("pulse/default"));
        assert!(is_supported_audio_device_entry("coreaudio"));
        assert!(is_supported_audio_device_entry("coreaudio/AppleHDA"));
        assert!(is_supported_audio_device_entry(
            "coreaudio_exclusive/BuiltIn"
        ));
        assert!(is_supported_audio_device_entry("wasapi/{guid-1234}"));
        assert!(is_supported_audio_device_entry("alsa"));
        assert!(is_supported_audio_device_entry("alsa/sysdefault:CARD=PCH"));
        assert!(is_supported_audio_device_entry("alsa/front:CARD=PCH,DEV=0"));
        assert!(is_supported_audio_device_entry(
            "alsa/hdmi:CARD=NVidia,DEV=0"
        ));
        assert!(is_supported_audio_device_entry("alsa/hw:CARD=DAC,DEV=0"));
        assert!(is_supported_audio_device_entry(
            "alsa/plughw:CARD=DAC,DEV=0"
        ));

        // Filtered virtual ALSA plugins and unsupported legacy outputs
        for blocked in [
            "",
            "alsa/lavrate",
            "alsa/samplerate",
            "alsa/speexrate",
            "alsa/speex",
            "alsa/upmix",
            "alsa/vdownmix",
            "alsa/surround",
            "alsa/surround51:CARD=PCH,DEV=0",
            "alsa/surround71:CARD=PCH,DEV=0",
            "alsa/jack",
            "alsa/oss",
            "alsa/usbstream:CARD=PCH",
            "alsa/null",
            "alsa/dmix:CARD=PCH,DEV=0",
            "alsa/dsnoop:CARD=PCH,DEV=0",
            "alsa/asym",
            "jack",
            "openal",
            "sdl",
            "sndio",
        ] {
            assert!(
                !is_supported_audio_device_entry(blocked),
                "expected {blocked:?} to be filtered"
            );
        }

        let raw = json!([
            { "name": "alsa/lavrate", "description": "Rate Converter" },
            { "name": "pipewire/usb-dac", "description": "USB DAC" },
            { "name": "alsa/front:CARD=PCH,DEV=0", "description": "ALC295 Analog" },
            { "name": "pipewire/usb-dac", "description": "Duplicate USB DAC" },
            { "name": "alsa/surround51:CARD=PCH,DEV=0", "description": "5.1 Surround" },
            { "name": "auto", "description": "Autoselect device" },
            { "name": "jack", "description": "Default (jack)" },
            { "name": "alsa/hdmi:CARD=NVidia,DEV=0", "description": "HDMI 0" }
        ]);
        let parsed = parse_audio_device_list(&raw);
        assert_eq!(
            parsed,
            vec![
                AudioOutputDevice::new("auto", "Autoselect device"),
                AudioOutputDevice::new("pipewire/usb-dac", "USB DAC"),
                AudioOutputDevice::new("alsa/front:CARD=PCH,DEV=0", "ALC295 Analog"),
                AudioOutputDevice::new("alsa/hdmi:CARD=NVidia,DEV=0", "HDMI 0"),
            ]
        );

        // Ensures "auto" is synthesized first when omitted from array
        let without_auto = parse_audio_device_list(&json!([
            { "name": "wasapi/speaker", "description": "Speakers" }
        ]));
        assert_eq!(without_auto[0].name, "auto");
        assert_eq!(without_auto[1].name, "wasapi/speaker");
    }

    #[test]
    fn resolves_unplugged_device_fallback_exclusive_support_and_spawn_args() {
        use super::{
            audio_backend_supports_exclusive, build_mpv_spawn_args, resolve_effective_audio_device,
            AudioOutputDevice, MpvSpawnConfig,
        };

        let devices = vec![
            AudioOutputDevice::new("auto", "Auto"),
            AudioOutputDevice::new("alsa/front:CARD=PCH,DEV=0", "Built-in Analog"),
        ];

        assert_eq!(
            resolve_effective_audio_device("auto", &devices),
            ("auto".to_string(), false)
        );
        assert_eq!(
            resolve_effective_audio_device("  ", &devices),
            ("auto".to_string(), false)
        );
        assert_eq!(
            resolve_effective_audio_device("alsa/front:CARD=PCH,DEV=0", &devices),
            ("alsa/front:CARD=PCH,DEV=0".to_string(), false)
        );
        // Unplugged device falls back to "auto" with fallback_active=true without mutating config
        assert_eq!(
            resolve_effective_audio_device("alsa/hw:CARD=USB_DAC,DEV=0", &devices),
            ("auto".to_string(), true)
        );
        // When device list is not yet populated, keep configured device without false fallback
        assert_eq!(
            resolve_effective_audio_device("alsa/hw:CARD=USB_DAC,DEV=0", &[]),
            ("alsa/hw:CARD=USB_DAC,DEV=0".to_string(), false)
        );

        // Exclusive backend support
        assert!(!audio_backend_supports_exclusive("pipewire", None));
        assert!(!audio_backend_supports_exclusive(
            "pipewire/alsa_output",
            Some("pipewire")
        ));
        assert!(!audio_backend_supports_exclusive("pulse/default", None));
        assert!(!audio_backend_supports_exclusive("auto", Some("pipewire")));
        assert!(!audio_backend_supports_exclusive("auto", Some("pulse")));
        assert!(audio_backend_supports_exclusive("auto", None));
        assert!(audio_backend_supports_exclusive("auto", Some("alsa")));
        assert!(audio_backend_supports_exclusive(
            "alsa/hw:CARD=DAC,DEV=0",
            None
        ));
        assert!(audio_backend_supports_exclusive("wasapi/{id}", None));
        assert!(audio_backend_supports_exclusive("coreaudio", None));
        assert!(audio_backend_supports_exclusive("coreaudio/BuiltIn", None));
        assert!(audio_backend_supports_exclusive(
            "coreaudio_exclusive/BuiltIn",
            None
        ));
        assert!(audio_backend_supports_exclusive("auto", Some("coreaudio")));

        // Spawn args include device and exclusive flag
        let args = build_mpv_spawn_args(
            &MpvSpawnConfig {
                volume: 90,
                audio_device: "alsa/hw:CARD=DAC,DEV=0",
                audio_exclusive: true,
                ..Default::default()
            },
            Path::new("/tmp/test.sock"),
        );
        assert!(args.contains(&"--audio-device=alsa/hw:CARD=DAC,DEV=0".to_string()));
        assert!(args.contains(&"--audio-exclusive=yes".to_string()));

        let default_args = build_mpv_spawn_args(
            &MpvSpawnConfig {
                volume: 85,
                ..Default::default()
            },
            Path::new("/tmp/test.sock"),
        );
        assert!(default_args.contains(&"--audio-device=auto".to_string()));
        assert!(default_args.contains(&"--audio-exclusive=no".to_string()));
    }

    #[cfg(unix)]
    #[tokio::test]
    async fn ipc_reader_emits_audio_devices_out_params_and_current_ao() {
        use super::{run_ipc_reader, AudioOutputDevice, MpvAudioParams, MpvEvent, MpvRuntimeState};
        use std::collections::HashSet;
        use std::sync::{Arc, Mutex as StdMutex};
        use tokio::io::AsyncWriteExt;
        use tokio::net::UnixStream;
        use tokio::sync::{mpsc, Mutex};

        let (read_half, mut write_half) = UnixStream::pair().expect("unix stream pair");
        let child_slot = Arc::new(Mutex::new(None));
        let runtime = Arc::new(StdMutex::new(MpvRuntimeState {
            volume: 80,
            speed: 1.0,
            skip_silence: false,
            gapless_enabled: true,
            video_mode: false,
            eq_enabled: false,
            eq_bands_db: [0.0; super::EQ_BAND_COUNT],
            eq_preamp_db: 0.0,
            normalization_mode: crate::config::NormalizationMode::Off,
            audio_device: crate::config::DEFAULT_AUDIO_DEVICE.to_string(),
            audio_exclusive: false,
            filter_mount: super::MpvFilterMountState::default(),
            alive: true,
            last_url: None,
            last_headers: Vec::new(),
            ipc_generation: 3,
        }));
        let pending_reqs = Arc::new(StdMutex::new(HashSet::from([42_u64])));
        let (event_tx, mut event_rx) = mpsc::channel(16);

        let reader_handle = tokio::spawn(run_ipc_reader(
            read_half,
            Arc::clone(&runtime),
            Arc::clone(&child_slot),
            Arc::clone(&pending_reqs),
            event_tx,
            3,
        ));

        let payload = concat!(
            "{\"event\":\"property-change\",\"name\":\"current-ao\",\"data\":\"pipewire\"}\n",
            "{\"event\":\"property-change\",\"name\":\"audio-out-params\",\"data\":{\"samplerate\":48000,\"format\":\"floatp\",\"channel-count\":2}}\n",
            "{\"request_id\":42,\"error\":\"success\",\"data\":[{\"name\":\"auto\",\"description\":\"Auto\"},{\"name\":\"alsa/lavrate\",\"description\":\"Skip\"},{\"name\":\"alsa/hw:CARD=DAC,DEV=0\",\"description\":\"USB DAC\"}]}\n"
        );
        write_half.write_all(payload.as_bytes()).await.unwrap();
        drop(write_half);
        reader_handle.await.unwrap();

        let mut events = Vec::new();
        while let Some(ev) = event_rx.recv().await {
            events.push(ev);
        }
        assert!(events
            .iter()
            .any(|e| matches!(e, MpvEvent::CurrentAo(Some(ao)) if ao == "pipewire")));
        assert!(events.iter().any(|e| matches!(
            e,
            MpvEvent::AudioOutParams(Some(MpvAudioParams {
                sample_rate_hz: Some(48000),
                bit_depth: Some(32),
                channels: Some(2),
                ..
            }))
        )));
        assert!(events.iter().any(|e| matches!(
            e,
            MpvEvent::AudioDevices(devs) if devs == &vec![
                AudioOutputDevice::new("auto", "Auto"),
                AudioOutputDevice::new("alsa/hw:CARD=DAC,DEV=0", "USB DAC"),
            ]
        )));
        assert!(pending_reqs.lock().unwrap().is_empty());
    }

    #[test]
    fn classifies_universal_dacs_recommends_best_and_evaluates_bit_perfect_state() {
        use super::{
            build_mpv_spawn_args, classify_audio_device, evaluate_bit_perfect_state,
            is_dac_busy_or_exclusive_error, recommend_bit_perfect_device, AudioBackendKind,
            AudioDeviceKind, AudioOutputDevice, BitPerfectState, MpvSpawnConfig,
        };
        use crate::config::NormalizationMode;

        assert_eq!(
            classify_audio_device("alsa/hw:CARD=K7,DEV=0", "FiiO K7 USB Audio"),
            (AudioDeviceKind::UsbDac, AudioBackendKind::AlsaDirect, true)
        );
        assert_eq!(
            classify_audio_device("pipewire/alsa_output.usb-FiiO_K7", "FiiO K7"),
            (AudioDeviceKind::UsbDac, AudioBackendKind::PipeWire, false)
        );
        assert_eq!(
            classify_audio_device("pipewire/bluez_output.AA_BB", "Sony WH-1000XM5"),
            (
                AudioDeviceKind::Bluetooth,
                AudioBackendKind::PipeWire,
                false
            )
        );
        assert_eq!(
            classify_audio_device("alsa/iec958:CARD=PCH,DEV=0", "Optical S/PDIF"),
            (
                AudioDeviceKind::DigitalOut,
                AudioBackendKind::AlsaDirect,
                true
            )
        );
        assert_eq!(
            classify_audio_device("wasapi/{usb-dac}", "Topping E30 II USB DAC"),
            (AudioDeviceKind::UsbDac, AudioBackendKind::Wasapi, true)
        );
        assert_eq!(
            classify_audio_device("wasapi/{bt-headset}", "AirPods Pro Bluetooth"),
            (AudioDeviceKind::Bluetooth, AudioBackendKind::Wasapi, false)
        );
        assert_eq!(
            classify_audio_device("coreaudio_exclusive/ChordMojo2", "Chord Mojo 2"),
            (
                AudioDeviceKind::UsbDac,
                AudioBackendKind::CoreAudioExclusive,
                true
            )
        );

        let linux_devs = vec![
            AudioOutputDevice::new("auto", "Auto"),
            AudioOutputDevice::new("pipewire/alsa_output.usb-FiiO_K7", "FiiO K7 (PipeWire)"),
            AudioOutputDevice::new("alsa/iec958:CARD=PCH,DEV=0", "Optical S/PDIF"),
            AudioOutputDevice::new("alsa/plughw:CARD=K7,DEV=0", "FiiO K7 Plug"),
            AudioOutputDevice::new("alsa/hw:CARD=K7,DEV=0", "FiiO K7 Direct Hardware"),
        ];
        // Prefers direct alsa/hw USB DAC over plughw, optical, and PipeWire
        assert_eq!(
            recommend_bit_perfect_device(&linux_devs, "pipewire/alsa_output.usb-FiiO_K7")
                .as_deref(),
            Some("alsa/hw:CARD=K7,DEV=0")
        );
        // Preserves already-selected direct optical output
        assert_eq!(
            recommend_bit_perfect_device(&linux_devs, "alsa/iec958:CARD=PCH,DEV=0").as_deref(),
            Some("alsa/iec958:CARD=PCH,DEV=0")
        );
        // Never auto-routes a laptop with no USB DAC onto unplugged ALSA HDMI or built-in front/sysdefault
        let laptop_no_dac = vec![
            AudioOutputDevice::new("auto", "Autoselect device"),
            AudioOutputDevice::new(
                "pipewire/alsa_output.pci-0000_00_1f.3.analog-stereo",
                "Built-in Audio Analog Stereo",
            ),
            AudioOutputDevice::new("alsa/sysdefault:CARD=PCH", "HDA Intel PCH Analog"),
            AudioOutputDevice::new("alsa/front:CARD=PCH,DEV=0", "HDA Intel PCH Front"),
            AudioOutputDevice::new("alsa/hdmi:CARD=NVidia,DEV=0", "HDA NVidia, HDMI 0"),
            AudioOutputDevice::new("alsa/hdmi:CARD=PCH,DEV=3", "HDA Intel PCH, HDMI 3"),
        ];
        assert_eq!(recommend_bit_perfect_device(&laptop_no_dac, "auto"), None);

        // Truthful BitPerfectState transitions
        assert_eq!(
            evaluate_bit_perfect_state(
                true,
                true,
                true,
                Some(96000),
                Some(96000),
                Some(24),
                Some(32),
                false
            ),
            BitPerfectState::Active
        );
        assert_eq!(
            evaluate_bit_perfect_state(
                true,
                true,
                true,
                Some(96000),
                Some(48000),
                Some(24),
                Some(24),
                true
            ),
            BitPerfectState::Resampled
        );
        assert_eq!(
            evaluate_bit_perfect_state(
                true,
                true,
                true,
                Some(48000),
                Some(48000),
                Some(24),
                Some(16),
                false
            ),
            BitPerfectState::Resampled
        );
        assert_eq!(
            evaluate_bit_perfect_state(
                true,
                false,
                true,
                Some(48000),
                Some(48000),
                Some(24),
                Some(24),
                false
            ),
            BitPerfectState::UnsupportedByDeviceOrOs
        );
        assert_eq!(
            evaluate_bit_perfect_state(
                true,
                true,
                false,
                Some(48000),
                Some(48000),
                Some(24),
                Some(24),
                false
            ),
            BitPerfectState::BypassedByDsp
        );
        assert_eq!(
            evaluate_bit_perfect_state(
                false,
                false,
                true,
                Some(44100),
                Some(44100),
                Some(16),
                Some(32),
                false
            ),
            BitPerfectState::RateMatchedShared
        );
        assert_eq!(
            evaluate_bit_perfect_state(false, false, true, None, None, None, None, false),
            BitPerfectState::Disabled
        );

        // Exclusive spawn args automatically bypass DSP stages
        let args = build_mpv_spawn_args(
            &MpvSpawnConfig {
                volume: 100,
                speed: 1.5,
                skip_silence: true,
                eq_enabled: true,
                eq_bands_db: [4.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0],
                normalization_mode: NormalizationMode::Dynamic,
                audio_device: "alsa/hw:CARD=K7,DEV=0",
                audio_exclusive: true,
                ..Default::default()
            },
            Path::new("/tmp/bitperfect.sock"),
        );
        assert!(args.contains(&"--audio-exclusive=yes".to_string()));
        assert!(args.contains(&"--replaygain=no".to_string()));
        assert!(args.contains(&"--speed=1.00".to_string()));
        assert!(!args.iter().any(|a| a.starts_with("--af=")));

        assert!(is_dac_busy_or_exclusive_error(
            "[ao/alsa] Playback open error: Device or resource busy"
        ));
        assert!(is_dac_busy_or_exclusive_error("AUDCLNT_E_DEVICE_IN_USE"));
        assert!(!is_dac_busy_or_exclusive_error("network timeout"));
    }

    #[test]
    fn resolves_unix_ipc_socket_path_with_macos_xdg_fallback_and_length_cap() {
        use super::{resolve_unix_ipc_socket_path_from, MAX_UNIX_IPC_SOCKET_BYTES};
        use std::ffi::OsStr;
        use std::path::PathBuf;

        let cache = PathBuf::from("/Users/alex/Library/Caches/sonata");

        let (dir1, path1, fb1) = resolve_unix_ipc_socket_path_from(
            Some(PathBuf::from("/run/user/1000")),
            None,
            cache.clone(),
            42,
        );
        assert_eq!(dir1, PathBuf::from("/run/user/1000"));
        assert_eq!(path1, PathBuf::from("/run/user/1000/sonata-mpv-42.sock"));
        assert!(!fb1);

        let (dir2, path2, fb2) = resolve_unix_ipc_socket_path_from(
            None,
            Some(OsStr::new("/tmp/xdg-mac")),
            cache.clone(),
            42,
        );
        assert_eq!(dir2, PathBuf::from("/tmp/xdg-mac"));
        assert_eq!(path2, PathBuf::from("/tmp/xdg-mac/sonata-mpv-42.sock"));
        assert!(!fb2);

        let (dir3, path3, fb3) = resolve_unix_ipc_socket_path_from(None, None, cache, 42);
        assert_eq!(dir3, PathBuf::from("/Users/alex/Library/Caches/sonata"));
        assert_eq!(
            path3,
            PathBuf::from("/Users/alex/Library/Caches/sonata/sonata-mpv-42.sock")
        );
        assert!(fb3);

        let very_long_cache =
            PathBuf::from(format!("/Users/{}/Library/Caches/sonata", "a".repeat(90)));
        let (dir4, path4, fb4) = resolve_unix_ipc_socket_path_from(None, None, very_long_cache, 42);
        assert!(fb4);
        assert!(path4.as_os_str().len() <= MAX_UNIX_IPC_SOCKET_BYTES);
        assert_eq!(dir4, PathBuf::from("/tmp/snt-42"));
    }

    #[test]
    fn resolves_suffixed_unix_ipc_socket_path_within_length_cap() {
        use super::{resolve_unix_ipc_socket_path_with_suffix, MAX_UNIX_IPC_SOCKET_BYTES};
        use std::path::PathBuf;

        let (dir1, path1, fb1) = resolve_unix_ipc_socket_path_with_suffix(
            Some(PathBuf::from("/run/user/1000")),
            None,
            PathBuf::from("/tmp/cache"),
            42,
            "-b",
        );
        assert_eq!(dir1, PathBuf::from("/run/user/1000"));
        assert_eq!(path1, PathBuf::from("/run/user/1000/sonata-mpv-42-b.sock"));
        assert!(!fb1);
        assert!(path1.as_os_str().len() <= MAX_UNIX_IPC_SOCKET_BYTES);

        let very_long_cache =
            PathBuf::from(format!("/Users/{}/Library/Caches/sonata", "a".repeat(90)));
        let (dir2, path2, fb2) =
            resolve_unix_ipc_socket_path_with_suffix(None, None, very_long_cache, 42, "-b");
        assert!(fb2);
        assert_eq!(dir2, PathBuf::from("/tmp/snt-42"));
        assert_eq!(path2, PathBuf::from("/tmp/snt-42/sonata-mpv-42-b.sock"));
        assert!(path2.as_os_str().len() <= MAX_UNIX_IPC_SOCKET_BYTES);
    }

    #[cfg(unix)]
    #[tokio::test]
    async fn ipc_reader_resets_cached_telemetry_on_track_boundaries_and_emits_track_ended() {
        use super::{run_ipc_reader, MpvAudioParams, MpvEvent, MpvRuntimeState};
        use std::collections::HashSet;
        use std::sync::{Arc, Mutex as StdMutex};
        use tokio::io::AsyncWriteExt;
        use tokio::net::UnixStream;
        use tokio::sync::{mpsc, Mutex};

        let (read_half, mut write_half) = UnixStream::pair().expect("unix stream pair");
        let child_slot = Arc::new(Mutex::new(None));
        let runtime = Arc::new(StdMutex::new(MpvRuntimeState {
            volume: 80,
            speed: 1.0,
            skip_silence: false,
            gapless_enabled: true,
            video_mode: false,
            eq_enabled: false,
            eq_bands_db: [0.0; super::EQ_BAND_COUNT],
            eq_preamp_db: 0.0,
            normalization_mode: crate::config::NormalizationMode::Off,
            audio_device: crate::config::DEFAULT_AUDIO_DEVICE.to_string(),
            audio_exclusive: false,
            filter_mount: super::MpvFilterMountState::default(),
            alive: true,
            last_url: None,
            last_headers: Vec::new(),
            ipc_generation: 7,
        }));
        let pending_reqs = Arc::new(StdMutex::new(HashSet::new()));
        let (event_tx, mut event_rx) = mpsc::channel(32);

        let reader_handle = tokio::spawn(run_ipc_reader(
            read_half,
            Arc::clone(&runtime),
            Arc::clone(&child_slot),
            Arc::clone(&pending_reqs),
            event_tx,
            7,
        ));

        let payload = concat!(
            "{\"event\":\"start-file\"}\n",
            "{\"event\":\"property-change\",\"name\":\"audio-codec-name\",\"data\":\"flac\"}\n",
            "{\"event\":\"property-change\",\"name\":\"audio-bitrate\",\"data\":900000}\n",
            "{\"event\":\"property-change\",\"name\":\"audio-params\",\"data\":{\"samplerate\":44100,\"format\":\"s16\",\"channel-count\":2}}\n",
            "{\"event\":\"property-change\",\"name\":\"file-size\",\"data\":123456}\n",
            "{\"event\":\"end-file\",\"reason\":\"eof\"}\n",
            "{\"event\":\"start-file\"}\n",
            "{\"event\":\"property-change\",\"name\":\"audio-codec-name\",\"data\":\"flac\"}\n",
            "{\"event\":\"property-change\",\"name\":\"audio-bitrate\",\"data\":900000}\n",
            "{\"event\":\"property-change\",\"name\":\"audio-params\",\"data\":{\"samplerate\":44100,\"format\":\"s16\",\"channel-count\":2}}\n",
            "{\"event\":\"property-change\",\"name\":\"file-size\",\"data\":123456}\n"
        );
        write_half.write_all(payload.as_bytes()).await.unwrap();
        drop(write_half);
        reader_handle.await.unwrap();

        let mut events = Vec::new();
        while let Some(ev) = event_rx.recv().await {
            events.push(ev);
        }

        assert_eq!(
            events
                .iter()
                .filter(|e| matches!(e, MpvEvent::AudioCodec(Some(c)) if c == "flac"))
                .count(),
            2
        );
        assert_eq!(
            events
                .iter()
                .filter(|e| matches!(e, MpvEvent::AudioBitrate(Some(900_000))))
                .count(),
            2
        );
        assert_eq!(
            events
                .iter()
                .filter(|e| matches!(
                    e,
                    MpvEvent::AudioParams(Some(MpvAudioParams {
                        sample_rate_hz: Some(44100),
                        bit_depth: Some(16),
                        channels: Some(2),
                        ..
                    }))
                ))
                .count(),
            2
        );
        assert_eq!(
            events
                .iter()
                .filter(|e| matches!(e, MpvEvent::FileSize(Some(123_456))))
                .count(),
            2
        );
        assert_eq!(
            events
                .iter()
                .filter(|e| matches!(e, MpvEvent::TrackEnded))
                .count(),
            1
        );
    }
}
