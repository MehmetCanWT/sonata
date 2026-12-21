//! Application configuration and cross-distro path helpers for Sonata.
//!
//! 1. **Configuration Model**: `AppConfig` stores playback, provider, cache, theme, and glass settings in `config.toml`.
//! 2. **Defaults & Quotas**: Exposes cache limit helpers and default XDG path resolution for Linux clients.
//! 3. **Distro Binary Resolution**: `resolve_distro_binary` locates runtime dependencies (`mpv`, `ffmpeg`, `yt-dlp`, JS runtimes) across NixOS, Arch, Fedora, and Ubuntu paths.

use crate::downloads::default_downloads_dir;
use crate::i18n::AppLanguage;
use anyhow::Result;
use serde::{Deserialize, Serialize};
use sonata_core::auth::{ensure_private_dir, write_private_file_atomic};
pub use sonata_core::cache::{
    DEFAULT_CACHE_LIMIT_BYTES, DEFAULT_CACHE_LIMIT_GB, GIGABYTE, MAX_CACHE_LIMIT_GB,
};
use sonata_core::paths::CorePaths;
use sonata_core::player::RepeatMode;
use sonata_core::providers::StreamQualityTier;
use std::collections::{BTreeMap, HashMap};
use std::ffi::OsString;
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};
use std::sync::{Mutex, OnceLock};

pub const DEFAULT_DOWNLOADS_LIMIT_GB: u8 = 10;
pub const DEFAULT_SMART_SYNC_INTERVAL_HOURS: u8 = 6;
pub const SMART_SYNC_INTERVAL_OPTIONS: [u8; 5] = [1, 3, 6, 12, 24];
pub const DEFAULT_LYRICS_PROVIDER_ORDER: [&str; 13] = [
    "lrcred",
    "netease",
    "unison",
    "lrccx",
    "betterlyrics",
    "lyricsplus",
    "ttml",
    "lrclib",
    "kugou",
    "qqmusic",
    "megalobiz",
    "genius",
    "lyricsovh",
];
pub const MIN_PLAYBACK_SPEED: f64 = 0.5;
pub const MAX_PLAYBACK_SPEED: f64 = 2.0;
pub const DEFAULT_PLAYBACK_SPEED: f64 = 1.0;
pub const DEFAULT_VIDEO_QUALITY: &str = "Auto";
pub const MAX_CROSSFADE_SECS: u8 = 12;
pub const DEFAULT_CONNECT_DEVICE_NAME: &str = "Sonata Linux";
pub const DEFAULT_AUDIO_DEVICE: &str = "auto";
pub const EQ_BAND_COUNT: usize = 10;
pub const EQ_BAND_FREQUENCIES_HZ: [u32; EQ_BAND_COUNT] =
    [31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000];
pub const EQ_BAND_LABELS: [&str; EQ_BAND_COUNT] = [
    "31 Hz", "62 Hz", "125 Hz", "250 Hz", "500 Hz", "1 kHz", "2 kHz", "4 kHz", "8 kHz", "16 kHz",
];
pub const EQ_MIN_DB: f32 = -12.0;
pub const EQ_MAX_DB: f32 = 12.0;
pub const EQ_STEP_DB: f32 = 0.5;
pub const CUSTOM_EQ_PRESET_MAX_NAME_LEN: usize = 48;

const LEGACY_EQ_FREQS_HZ: [f64; 5] = [60.0, 230.0, 910.0, 3600.0, 14000.0];

/// Migrates a legacy 5-band EQ curve (`60, 230, 910, 3600, 14000 Hz`) onto the 10 ISO bands
/// via log-frequency linear interpolation, or passes through 10-band inputs with sanitization.
pub fn migrate_eq_bands_5_to_10(raw: &[f32]) -> [f32; EQ_BAND_COUNT] {
    if raw.len() == EQ_BAND_COUNT {
        let mut out = [0.0_f32; EQ_BAND_COUNT];
        out.copy_from_slice(raw);
        return sanitize_eq_bands(out);
    }
    if raw.len() == 5 {
        let legacy: [f32; 5] = std::array::from_fn(|i| {
            let v = raw[i];
            if v.is_finite() {
                v.clamp(EQ_MIN_DB, EQ_MAX_DB)
            } else {
                0.0
            }
        });
        let mut out = [0.0_f32; EQ_BAND_COUNT];
        for (idx, &freq) in EQ_BAND_FREQUENCIES_HZ.iter().enumerate() {
            let log_f = (freq as f64).ln();
            let val = if log_f <= LEGACY_EQ_FREQS_HZ[0].ln() {
                legacy[0] as f64
            } else if log_f >= LEGACY_EQ_FREQS_HZ[4].ln() {
                legacy[4] as f64
            } else {
                let mut seg = 0;
                for i in 0..4 {
                    if log_f >= LEGACY_EQ_FREQS_HZ[i].ln()
                        && log_f <= LEGACY_EQ_FREQS_HZ[i + 1].ln()
                    {
                        seg = i;
                        break;
                    }
                }
                let l0 = LEGACY_EQ_FREQS_HZ[seg].ln();
                let l1 = LEGACY_EQ_FREQS_HZ[seg + 1].ln();
                let t = ((log_f - l0) / (l1 - l0)).clamp(0.0, 1.0);
                (legacy[seg] as f64) + ((legacy[seg + 1] as f64) - (legacy[seg] as f64)) * t
            };
            out[idx] = ((val * 2.0).round() / 2.0) as f32;
        }
        return sanitize_eq_bands(out);
    }
    let mut out = [0.0_f32; EQ_BAND_COUNT];
    for (i, slot) in out.iter_mut().enumerate() {
        *slot = raw.get(i).copied().unwrap_or(0.0);
    }
    sanitize_eq_bands(out)
}

/// Clamps equalizer preamp gain in dB into `[-12.0, 12.0]` (defaulting non-finite to `0.0`).
pub fn sanitize_eq_preamp_db(preamp_db: f32) -> f32 {
    if !preamp_db.is_finite() {
        return 0.0;
    }
    let clamped = preamp_db.clamp(EQ_MIN_DB, EQ_MAX_DB);
    if clamped == 0.0 {
        0.0
    } else {
        clamped
    }
}

fn deserialize_eq_bands_compat<'de, D>(
    deserializer: D,
) -> std::result::Result<[f32; EQ_BAND_COUNT], D::Error>
where
    D: serde::Deserializer<'de>,
{
    let raw = Vec::<f32>::deserialize(deserializer)?;
    Ok(migrate_eq_bands_5_to_10(&raw))
}

/// User-defined named 10-band equalizer preset persisted in `config.toml`.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct CustomEqPreset {
    pub name: String,
    #[serde(deserialize_with = "deserialize_eq_bands_compat")]
    pub bands_db: [f32; EQ_BAND_COUNT],
}

/// Audio loudness normalization mode shared across Sonata desktop and TUI clients.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize)]
pub enum NormalizationMode {
    #[default]
    #[serde(rename = "off")]
    Off,
    #[serde(rename = "replaygain_track")]
    ReplayGainTrack,
    #[serde(rename = "replaygain_album")]
    ReplayGainAlbum,
    #[serde(rename = "dynamic")]
    Dynamic,
}

impl NormalizationMode {
    /// Cycles forward through the four normalization modes.
    pub fn next(self) -> Self {
        match self {
            Self::Off => Self::ReplayGainTrack,
            Self::ReplayGainTrack => Self::ReplayGainAlbum,
            Self::ReplayGainAlbum => Self::Dynamic,
            Self::Dynamic => Self::Off,
        }
    }

    /// Cycles backward through the four normalization modes.
    pub fn prev(self) -> Self {
        match self {
            Self::Off => Self::Dynamic,
            Self::ReplayGainTrack => Self::Off,
            Self::ReplayGainAlbum => Self::ReplayGainTrack,
            Self::Dynamic => Self::ReplayGainAlbum,
        }
    }

    /// Returns the English display label for this normalization mode.
    pub fn label(self) -> &'static str {
        self.label_for(AppLanguage::En)
    }

    /// Returns the localized display label for this normalization mode.
    pub fn label_for(self, lang: AppLanguage) -> &'static str {
        let s = crate::i18n::strings(lang);
        match self {
            Self::Off => s.norm_off,
            Self::ReplayGainTrack => s.norm_replaygain_track,
            Self::ReplayGainAlbum => s.norm_replaygain_album,
            Self::Dynamic => s.norm_dynamic,
        }
    }
}

/// Built-in 10-band equalizer curves shared across Sonata clients.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize)]
pub enum EqPreset {
    #[default]
    Flat,
    Harman,
    BassBoost,
    DeepSub,
    Vocal,
    Acoustic,
    Electronic,
    Rock,
    Classical,
    LateNight,
    TrebleSparkle,
    Podcast,
    Custom,
}

impl EqPreset {
    /// Ordered list of built-in selectable equalizer presets.
    pub const BUILTIN: [Self; 12] = [
        Self::Flat,
        Self::Harman,
        Self::BassBoost,
        Self::DeepSub,
        Self::Vocal,
        Self::Acoustic,
        Self::Electronic,
        Self::Rock,
        Self::Classical,
        Self::LateNight,
        Self::TrebleSparkle,
        Self::Podcast,
    ];

    /// Returns the 10-band dB curve for built-in presets, or `None` for [`Self::Custom`].
    pub fn bands_db(self) -> Option<[f32; EQ_BAND_COUNT]> {
        match self {
            Self::Flat => Some([0.0; EQ_BAND_COUNT]),
            Self::Harman => Some([3.5, 4.0, 2.0, 0.0, -0.5, 0.0, 1.5, 2.5, 1.5, 0.5]),
            Self::BassBoost => Some([5.0, 4.5, 3.0, 1.5, 0.0, 0.0, 0.5, 0.5, 1.0, 1.0]),
            Self::DeepSub => Some([7.5, 6.0, 2.5, 0.0, -0.5, 0.0, 0.5, 1.0, 0.5, 0.0]),
            Self::Vocal => Some([-2.0, -1.5, -0.5, 0.5, 2.0, 3.5, 4.0, 3.0, 1.0, 0.5]),
            Self::Acoustic => Some([2.0, 2.0, 1.5, 1.0, 1.0, 1.5, 2.0, 2.0, 2.5, 2.0]),
            Self::Electronic => Some([4.5, 4.0, 2.0, 0.5, -0.5, -0.5, 1.0, 2.5, 3.5, 3.5]),
            Self::Rock => Some([4.0, 3.5, 2.0, 0.5, -1.0, 0.0, 1.5, 3.0, 3.5, 3.0]),
            Self::Classical => Some([1.5, 1.5, 0.5, 0.0, 0.0, 0.5, 1.0, 2.0, 2.5, 3.0]),
            Self::LateNight => Some([3.0, 2.5, 1.5, 0.5, 0.0, 0.0, -0.5, -1.5, -2.5, -3.0]),
            Self::TrebleSparkle => Some([0.0, 0.0, 0.0, 0.0, 0.0, 0.5, 1.5, 3.0, 4.5, 5.0]),
            Self::Podcast => Some([-4.0, -3.0, -1.0, 0.5, 2.5, 4.0, 4.0, 2.5, 1.0, -1.0]),
            Self::Custom => None,
        }
    }

    /// Returns the English display label for this equalizer preset.
    pub fn label(self) -> &'static str {
        self.label_for(AppLanguage::En)
    }

    /// Returns the localized display label for this equalizer preset.
    pub fn label_for(self, lang: AppLanguage) -> &'static str {
        let s = crate::i18n::strings(lang);
        match self {
            Self::Flat => s.eq_preset_flat,
            Self::Harman => s.eq_preset_harman,
            Self::BassBoost => s.eq_preset_bass_boost,
            Self::DeepSub => s.eq_preset_deep_sub,
            Self::Vocal => s.eq_preset_vocal,
            Self::Acoustic => s.eq_preset_acoustic,
            Self::Electronic => s.eq_preset_electronic,
            Self::Rock => s.eq_preset_rock,
            Self::Classical => s.eq_preset_classical,
            Self::LateNight => s.eq_preset_late_night,
            Self::TrebleSparkle => s.eq_preset_treble_sparkle,
            Self::Podcast => s.eq_preset_podcast,
            Self::Custom => s.eq_preset_custom,
        }
    }
}

/// Replaces non-finite band gains with `0.0` and clamps each band into `[-12.0, 12.0]` dB.
pub fn sanitize_eq_bands(bands: [f32; EQ_BAND_COUNT]) -> [f32; EQ_BAND_COUNT] {
    bands.map(|gain| {
        if !gain.is_finite() {
            return 0.0;
        }
        let clamped = gain.clamp(EQ_MIN_DB, EQ_MAX_DB);
        if clamped == 0.0 {
            0.0
        } else {
            clamped
        }
    })
}

/// Returns `true` when every equalizer band is effectively flat (`|gain| < 0.05` dB).
pub fn eq_bands_are_flat(bands: &[f32; EQ_BAND_COUNT]) -> bool {
    bands.iter().all(|gain| gain.abs() < 0.05)
}

/// Returns the negative headroom trim (`-max(0.0, max_band_db)`) preventing positive EQ clipping.
pub fn eq_headroom_trim_db(bands: &[f32; EQ_BAND_COUNT]) -> f32 {
    let sanitized = sanitize_eq_bands(*bands);
    let max_boost = sanitized.into_iter().fold(0.0_f32, f32::max);
    if max_boost <= 0.0 {
        0.0
    } else {
        -max_boost
    }
}

/// Matches a 10-band gain curve against the built-in presets, returning [`EqPreset::Custom`] otherwise.
pub fn detect_eq_preset(bands: &[f32; EQ_BAND_COUNT]) -> EqPreset {
    let sanitized = sanitize_eq_bands(*bands);
    for preset in EqPreset::BUILTIN {
        if let Some(curve) = preset.bands_db() {
            if sanitized
                .iter()
                .zip(curve.iter())
                .all(|(a, b)| (a - b).abs() < 0.05)
            {
                return preset;
            }
        }
    }
    EqPreset::Custom
}

/// Validates and normalizes a custom EQ preset name.
///
/// Trims leading and trailing whitespace, rejects empty names, control characters, names longer
/// than 48 characters, and any case-insensitive match against built-in preset names or `"Custom"`.
pub fn sanitize_custom_eq_preset_name(name: &str) -> Option<String> {
    let trimmed = name.trim();
    if trimmed.is_empty()
        || trimmed.chars().count() > CUSTOM_EQ_PRESET_MAX_NAME_LEN
        || trimmed.chars().any(char::is_control)
    {
        return None;
    }
    if canonical_builtin_eq_preset_entry(trimmed).is_some()
        || trimmed.eq_ignore_ascii_case("Custom")
    {
        return None;
    }
    Some(trimmed.to_string())
}

fn canonical_builtin_eq_preset_entry(name: &str) -> Option<(&'static str, EqPreset)> {
    let trimmed = name.trim();
    if trimmed.eq_ignore_ascii_case("Flat") {
        Some(("Flat", EqPreset::Flat))
    } else if trimmed.eq_ignore_ascii_case("Harman Target")
        || trimmed.eq_ignore_ascii_case("Harman")
    {
        Some(("Harman", EqPreset::Harman))
    } else if trimmed.eq_ignore_ascii_case("Bass Boost") {
        Some(("Bass Boost", EqPreset::BassBoost))
    } else if trimmed.eq_ignore_ascii_case("Deep Sub") {
        Some(("Deep Sub", EqPreset::DeepSub))
    } else if trimmed.eq_ignore_ascii_case("Vocal") || trimmed.eq_ignore_ascii_case("Vocal Clarity")
    {
        Some(("Vocal", EqPreset::Vocal))
    } else if trimmed.eq_ignore_ascii_case("Acoustic") {
        Some(("Acoustic", EqPreset::Acoustic))
    } else if trimmed.eq_ignore_ascii_case("Electronic") {
        Some(("Electronic", EqPreset::Electronic))
    } else if trimmed.eq_ignore_ascii_case("Rock") || trimmed.eq_ignore_ascii_case("Rock / Metal") {
        Some(("Rock", EqPreset::Rock))
    } else if trimmed.eq_ignore_ascii_case("Classical") {
        Some(("Classical", EqPreset::Classical))
    } else if trimmed.eq_ignore_ascii_case("Late Night") {
        Some(("Late Night", EqPreset::LateNight))
    } else if trimmed.eq_ignore_ascii_case("Treble Sparkle") {
        Some(("Treble Sparkle", EqPreset::TrebleSparkle))
    } else if trimmed.eq_ignore_ascii_case("Podcast") {
        Some(("Podcast", EqPreset::Podcast))
    } else {
        None
    }
}

/// Resolves the 10-band dB curve for a built-in selectable EQ preset name (case-insensitive).
pub fn resolve_builtin_eq_preset_bands(name: &str) -> Option<[f32; EQ_BAND_COUNT]> {
    canonical_builtin_eq_preset_entry(name).and_then(|(_, preset)| preset.bands_db())
}

fn sanitize_custom_eq_presets(presets: Vec<CustomEqPreset>) -> Vec<CustomEqPreset> {
    let mut sanitized: Vec<CustomEqPreset> = Vec::with_capacity(presets.len());
    for preset in presets {
        let Some(clean_name) = sanitize_custom_eq_preset_name(&preset.name) else {
            continue;
        };
        let clean_bands = sanitize_eq_bands(preset.bands_db);
        let lower = clean_name.to_lowercase();
        if let Some(existing) = sanitized
            .iter_mut()
            .find(|entry| entry.name.to_lowercase() == lower)
        {
            existing.name = clean_name;
            existing.bands_db = clean_bands;
        } else {
            sanitized.push(CustomEqPreset {
                name: clean_name,
                bands_db: clean_bands,
            });
        }
    }
    sanitized
}

fn default_true() -> bool {
    true
}

fn default_downloads_limit_gb() -> u8 {
    DEFAULT_DOWNLOADS_LIMIT_GB
}

fn default_playback_speed() -> f64 {
    DEFAULT_PLAYBACK_SPEED
}

fn default_video_quality() -> String {
    DEFAULT_VIDEO_QUALITY.to_string()
}

fn default_connect_device_name() -> String {
    DEFAULT_CONNECT_DEVICE_NAME.to_string()
}

fn default_audio_device() -> String {
    DEFAULT_AUDIO_DEVICE.to_string()
}

fn default_smart_sync_interval_hours() -> u8 {
    DEFAULT_SMART_SYNC_INTERVAL_HOURS
}

/// Returns the default lyrics provider priority list (`lrc.red` `#1`, matching Android).
pub fn default_lyrics_provider_order() -> Vec<String> {
    DEFAULT_LYRICS_PROVIDER_ORDER
        .iter()
        .map(|id| (*id).to_string())
        .collect()
}

/// Normalizes a user-saved lyrics provider priority list (lowercase, deduplicated, appending any missing known providers).
pub fn sanitize_lyrics_provider_order(raw: Vec<String>) -> Vec<String> {
    let mut seen = std::collections::HashSet::new();
    let mut out = Vec::with_capacity(DEFAULT_LYRICS_PROVIDER_ORDER.len());
    for entry in raw {
        let id = entry.trim().to_ascii_lowercase();
        if !id.is_empty() && seen.insert(id.clone()) {
            out.push(id);
        }
    }
    for known in DEFAULT_LYRICS_PROVIDER_ORDER {
        if !seen.contains(known) {
            out.push(known.to_string());
        }
    }
    out
}

/// Snaps `hours` to the nearest supported smart-sync interval (`1, 3, 6, 12, 24`).
pub fn sanitize_smart_sync_interval_hours(hours: u8) -> u8 {
    SMART_SYNC_INTERVAL_OPTIONS
        .into_iter()
        .min_by_key(|&opt| opt.abs_diff(hours))
        .unwrap_or(DEFAULT_SMART_SYNC_INTERVAL_HOURS)
}

/// Trims an audio device identifier and falls back to [`DEFAULT_AUDIO_DEVICE`] (`"auto"`) when empty.
pub fn sanitize_audio_device(raw: &str) -> String {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        DEFAULT_AUDIO_DEVICE.to_string()
    } else {
        trimmed.to_string()
    }
}

/// Clamps crossfade duration into the supported `[0, 12]` seconds range.
pub fn sanitize_crossfade_secs(secs: u8) -> u8 {
    secs.min(MAX_CROSSFADE_SECS)
}

/// Clamps playback speed into the supported `[0.5, 2.0]` range, falling back to `1.0` for non-finite inputs.
pub fn sanitize_playback_speed(speed: f64) -> f64 {
    if !speed.is_finite() {
        return DEFAULT_PLAYBACK_SPEED;
    }
    speed.clamp(MIN_PLAYBACK_SPEED, MAX_PLAYBACK_SPEED)
}

const MAX_MANAGED_CHILD_PIDS: usize = 64;
#[allow(clippy::declare_interior_mutable_const)]
const ZERO_CHILD_PID: AtomicU32 = AtomicU32::new(0);
static MANAGED_CHILD_PIDS: [AtomicU32; MAX_MANAGED_CHILD_PIDS] =
    [ZERO_CHILD_PID; MAX_MANAGED_CHILD_PIDS];
static PROCESS_SHUTTING_DOWN: AtomicBool = AtomicBool::new(false);

/// Marks the process as shutting down so no playback retry or helper task can respawn `mpv`
/// or background child processes after a quit/signal request.
pub fn mark_process_shutting_down() {
    PROCESS_SHUTTING_DOWN.store(true, Ordering::Release);
}

/// Returns `true` once process shutdown or a termination signal has been initiated.
pub fn is_process_shutting_down() -> bool {
    PROCESS_SHUTTING_DOWN.load(Ordering::Acquire)
}

/// Registers a long-lived child process PID (such as `mpv` or `ffmpeg`) in a lock-free
/// process-wide registry so emergency shutdown/signal handlers can kill all children immediately.
pub fn register_managed_child_pid(pid: u32) {
    if pid == 0 {
        return;
    }
    for slot in &MANAGED_CHILD_PIDS {
        if slot.load(Ordering::Acquire) == pid {
            return;
        }
    }
    for slot in &MANAGED_CHILD_PIDS {
        if slot
            .compare_exchange(0, pid, Ordering::AcqRel, Ordering::Acquire)
            .is_ok()
        {
            return;
        }
    }
}

/// Removes a child process PID from the process-wide registry once reaped or terminated.
pub fn unregister_managed_child_pid(pid: u32) {
    if pid == 0 {
        return;
    }
    for slot in &MANAGED_CHILD_PIDS {
        let _ = slot.compare_exchange(pid, 0, Ordering::AcqRel, Ordering::Acquire);
    }
}

/// Sends `SIGKILL` (Unix) or `TerminateProcess` (Windows) to a specific child PID without acquiring any locks.
pub fn kill_pid_now(pid: u32) {
    if pid == 0 {
        return;
    }
    #[cfg(unix)]
    {
        extern "C" {
            fn kill(pid: std::ffi::c_int, sig: std::ffi::c_int) -> std::ffi::c_int;
        }
        const SIGKILL: std::ffi::c_int = 9;
        // SAFETY: `kill(pid, SIGKILL)` is async-signal-safe and `pid > 0` targets only the child PID.
        unsafe {
            let _ = kill(pid as std::ffi::c_int, SIGKILL);
        }
    }
    #[cfg(windows)]
    {
        #[link(name = "kernel32")]
        extern "system" {
            fn OpenProcess(
                desired_access: u32,
                inherit_handle: i32,
                process_id: u32,
            ) -> *mut std::ffi::c_void;
            fn TerminateProcess(process: *mut std::ffi::c_void, exit_code: u32) -> i32;
            fn CloseHandle(object: *mut std::ffi::c_void) -> i32;
        }
        const PROCESS_TERMINATE: u32 = 0x0001;
        // SAFETY: Win32 `OpenProcess` / `TerminateProcess` / `CloseHandle` operate on a validated
        // non-zero child PID and immediately close the opened handle.
        unsafe {
            let handle = OpenProcess(PROCESS_TERMINATE, 0, pid);
            if !handle.is_null() {
                let _ = TerminateProcess(handle, 1);
                let _ = CloseHandle(handle);
            }
        }
    }
    #[cfg(not(any(unix, windows)))]
    {
        let _ = pid;
    }
}

/// Immediately marks shutdown and terminates every registered managed child process (`mpv`, `ffmpeg`, etc.)
/// without acquiring any locks. Safe to call during signal handling or shutdown watchdogs.
pub fn kill_all_managed_children_now() {
    mark_process_shutting_down();
    for slot in &MANAGED_CHILD_PIDS {
        let pid = slot.swap(0, Ordering::AcqRel);
        if pid != 0 {
            kill_pid_now(pid);
        }
    }
}

/// Immediately kills all managed children and exits the process without running blocked destructors.
pub fn terminate_process_immediately(exit_code: i32) -> ! {
    kill_all_managed_children_now();
    #[cfg(unix)]
    {
        extern "C" {
            fn _exit(status: std::ffi::c_int) -> !;
        }
        // SAFETY: `_exit` terminates the current process immediately without touching user-space locks.
        unsafe { _exit(exit_code as std::ffi::c_int) }
    }
    #[cfg(not(unix))]
    {
        std::process::exit(exit_code)
    }
}

/// Spawns a detached watchdog thread that force-kills all managed children, runs `on_timeout`
/// with a strict 200ms cap (so blocked stdout/I/O can never stall exit), and hard-exits if
/// graceful shutdown stalls past `deadline`.
pub fn spawn_hard_exit_watchdog<F>(deadline: std::time::Duration, on_timeout: F)
where
    F: FnOnce() + Send + 'static,
{
    let _ = std::thread::Builder::new()
        .name("sonata-shutdown-watchdog".into())
        .spawn(move || {
            std::thread::sleep(deadline);
            kill_all_managed_children_now();
            let cleanup = std::thread::Builder::new()
                .name("sonata-watchdog-cleanup".into())
                .spawn(on_timeout);
            if let Ok(handle) = cleanup {
                let cap = std::time::Instant::now() + std::time::Duration::from_millis(200);
                while !handle.is_finished() && std::time::Instant::now() < cap {
                    std::thread::sleep(std::time::Duration::from_millis(10));
                }
            }
            terminate_process_immediately(0);
        });
}

#[cfg(target_os = "linux")]
fn attach_linux_parent_death_sigkill(cmd: &mut std::process::Command) {
    use std::os::unix::process::CommandExt as _;
    let parent_pid = std::process::id();
    // SAFETY: `prctl(PR_SET_PDEATHSIG, SIGKILL)` and `getppid()` are async-signal-safe Linux
    // syscalls ensuring child processes never survive as orphans after Sonata exits or crashes.
    unsafe {
        cmd.pre_exec(move || {
            extern "C" {
                fn prctl(option: std::ffi::c_int, ...) -> std::ffi::c_int;
                fn getppid() -> std::ffi::c_int;
            }
            const PR_SET_PDEATHSIG: std::ffi::c_int = 1;
            const SIGKILL: std::ffi::c_int = 9;
            prctl(PR_SET_PDEATHSIG, SIGKILL, 0usize, 0usize, 0usize);
            if getppid() as u32 != parent_pid {
                return Err(std::io::Error::new(
                    std::io::ErrorKind::BrokenPipe,
                    "parent exited before child exec",
                ));
            }
            Ok(())
        });
    }
}

#[cfg(windows)]
fn assign_child_to_windows_kill_on_close_job(child: &std::process::Child) {
    use std::ffi::c_void;
    use std::os::windows::io::AsRawHandle as _;

    #[repr(C)]
    struct JobObjectBasicLimitInformation {
        per_process_user_time_limit: i64,
        per_job_user_time_limit: i64,
        limit_flags: u32,
        minimum_working_set_size: usize,
        maximum_working_set_size: usize,
        active_process_limit: u32,
        affinity: usize,
        priority_class: u32,
        scheduling_class: u32,
    }

    #[repr(C)]
    struct IoCounters {
        read_operation_count: u64,
        write_operation_count: u64,
        other_operation_count: u64,
        read_transfer_count: u64,
        write_transfer_count: u64,
        other_transfer_count: u64,
    }

    #[repr(C)]
    struct JobObjectExtendedLimitInformation {
        basic_limit_information: JobObjectBasicLimitInformation,
        io_info: IoCounters,
        process_memory_limit: usize,
        job_memory_limit: usize,
        peak_process_memory_used: usize,
        peak_job_memory_used: usize,
    }

    #[link(name = "kernel32")]
    extern "system" {
        fn CreateJobObjectW(job_attributes: *mut c_void, name: *const u16) -> *mut c_void;
        fn SetInformationJobObject(
            job: *mut c_void,
            info_class: u32,
            info: *const c_void,
            info_len: u32,
        ) -> i32;
        fn AssignProcessToJobObject(job: *mut c_void, process: *mut c_void) -> i32;
        fn CloseHandle(object: *mut c_void) -> i32;
    }

    const JOB_OBJECT_EXTENDED_LIMIT_INFORMATION: u32 = 9;
    const JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE: u32 = 0x0000_2000;

    static WIN_JOB_HANDLE: OnceLock<usize> = OnceLock::new();
    let job_addr = *WIN_JOB_HANDLE.get_or_init(|| {
        // SAFETY: Creates an anonymous process-lifetime Win32 Job Object configured with
        // `JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE` so Windows kernel terminates all assigned children
        // (such as `mpv.exe`) if Sonata crashes or is killed via Task Manager.
        unsafe {
            let job = CreateJobObjectW(std::ptr::null_mut(), std::ptr::null());
            if job.is_null() {
                return 0;
            }
            let mut info: JobObjectExtendedLimitInformation = std::mem::zeroed();
            info.basic_limit_information.limit_flags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;
            let ok = SetInformationJobObject(
                job,
                JOB_OBJECT_EXTENDED_LIMIT_INFORMATION,
                std::ptr::from_ref(&info).cast::<c_void>(),
                std::mem::size_of::<JobObjectExtendedLimitInformation>() as u32,
            );
            if ok == 0 {
                let _ = CloseHandle(job);
                return 0;
            }
            job as usize
        }
    });

    if job_addr != 0 {
        // SAFETY: `job_addr` is a valid process-lifetime Job handle and `child.as_raw_handle()`
        // is the live OS process handle for the newly spawned child.
        unsafe {
            let _ = AssignProcessToJobObject(job_addr as *mut c_void, child.as_raw_handle());
        }
    }
}

/// Spawns a long-lived `std::process::Command` (`mpv`) bound to the parent process lifetime:
/// - **Linux**: spawned from an immortal `sonata-child-spawner` thread with `PR_SET_PDEATHSIG(SIGKILL)`.
/// - **Windows**: assigned to a `JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE` Job Object with `CREATE_NO_WINDOW`.
/// - **macOS / other Unix**: spawned directly and tracked in [`MANAGED_CHILD_PIDS`] for signal cleanup.
pub fn spawn_process_lifetime_std_command(
    #[cfg_attr(target_os = "linux", allow(unused_mut))] mut cmd: std::process::Command,
) -> std::io::Result<std::process::Child> {
    if is_process_shutting_down() {
        return Err(std::io::Error::new(
            std::io::ErrorKind::Interrupted,
            "refusing to spawn child process during shutdown",
        ));
    }
    #[cfg(target_os = "linux")]
    {
        use std::sync::mpsc;

        type SpawnReq = (
            std::process::Command,
            mpsc::SyncSender<std::io::Result<std::process::Child>>,
        );
        static SPAWNER_TX: OnceLock<Mutex<mpsc::Sender<SpawnReq>>> = OnceLock::new();

        let tx_lock = SPAWNER_TX.get_or_init(|| {
            let (tx, rx) = mpsc::channel::<SpawnReq>();
            let _ = std::thread::Builder::new()
                .name("sonata-child-spawner".into())
                .spawn(move || {
                    while let Ok((mut child_cmd, reply)) = rx.recv() {
                        attach_linux_parent_death_sigkill(&mut child_cmd);
                        let _ = reply.send(child_cmd.spawn());
                    }
                });
            Mutex::new(tx)
        });

        let (reply_tx, reply_rx) = mpsc::sync_channel(1);
        let send_ok = tx_lock
            .lock()
            .ok()
            .is_some_and(|tx| tx.send((cmd, reply_tx)).is_ok());
        if send_ok {
            if let Ok(res) = reply_rx.recv() {
                return res;
            }
        }
        Err(std::io::Error::other(
            "process-lifetime child spawner unavailable",
        ))
    }
    #[cfg(windows)]
    {
        configure_background_std_command(&mut cmd);
        let child = cmd.spawn()?;
        assign_child_to_windows_kill_on_close_job(&child);
        Ok(child)
    }
    #[cfg(not(any(target_os = "linux", windows)))]
    {
        configure_background_std_command(&mut cmd);
        cmd.spawn()
    }
}

/// Configures a blocking `std::process::Command` so background child processes do not pop up a
/// console window on Windows and terminate if the spawning thread/process dies on Linux.
pub fn configure_background_std_command(cmd: &mut std::process::Command) {
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt as _;
        const CREATE_NO_WINDOW: u32 = 0x0800_0000;
        cmd.creation_flags(CREATE_NO_WINDOW);
    }
    #[cfg(target_os = "linux")]
    {
        attach_linux_parent_death_sigkill(cmd);
    }
    #[cfg(not(any(windows, target_os = "linux")))]
    {
        let _ = cmd;
    }
}

/// Configures a `tokio::process::Command` so background child processes do not pop up a console
/// window on Windows and terminate if the parent dies on Linux.
pub fn configure_background_tokio_command(cmd: &mut tokio::process::Command) {
    #[cfg(windows)]
    {
        const CREATE_NO_WINDOW: u32 = 0x0800_0000;
        cmd.creation_flags(CREATE_NO_WINDOW);
    }
    #[cfg(target_os = "linux")]
    {
        attach_linux_parent_death_sigkill(cmd.as_std_mut());
    }
    #[cfg(not(any(windows, target_os = "linux")))]
    {
        let _ = cmd;
    }
}

fn is_executable_file(path: &Path) -> bool {
    let Ok(meta) = fs::metadata(path) else {
        return false;
    };
    if !meta.is_file() {
        return false;
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt as _;
        meta.permissions().mode() & 0o111 != 0
    }
    #[cfg(not(unix))]
    {
        true
    }
}

fn find_binary_in_dir(dir: &Path, bin_name: &str) -> Option<PathBuf> {
    let direct = dir.join(bin_name);
    if is_executable_file(&direct) {
        return Some(direct);
    }
    #[cfg(windows)]
    if !bin_name.to_ascii_lowercase().ends_with(".exe") {
        let with_exe = dir.join(format!("{bin_name}.exe"));
        if is_executable_file(&with_exe) {
            return Some(with_exe);
        }
    }
    None
}

type BinaryCache = Mutex<(Option<OsString>, HashMap<String, String>)>;
static RESOLVED_BINARIES_CACHE: OnceLock<BinaryCache> = OnceLock::new();

/// Resolves an external CLI dependency across bundled sidecars, `PATH`, and platform package directories.
pub fn resolve_distro_binary(bin_name: &str) -> String {
    if bin_name.is_empty() || bin_name.contains('/') || bin_name.contains('\\') {
        return bin_name.to_string();
    }

    let current_path = std::env::var_os("PATH");
    let cache = RESOLVED_BINARIES_CACHE.get_or_init(|| Mutex::new((None, HashMap::new())));
    if let Ok(mut guard) = cache.lock() {
        if guard.0 != current_path {
            guard.0 = current_path.clone();
            guard.1.clear();
        } else if let Some(cached) = guard.1.get(bin_name) {
            return cached.clone();
        }
    }

    let resolved = resolve_distro_binary_uncached(bin_name, current_path.as_deref());
    if let Ok(mut guard) = cache.lock() {
        if guard.0 == current_path {
            guard.1.insert(bin_name.to_string(), resolved.clone());
        }
    }
    resolved
}

fn resolve_distro_binary_uncached(bin_name: &str, path_var: Option<&std::ffi::OsStr>) -> String {
    if let Ok(exe_path) = std::env::current_exe() {
        if let Some(exe_dir) = exe_path.parent() {
            if let Some(found) = find_binary_in_dir(exe_dir, bin_name) {
                return found.to_string_lossy().into_owned();
            }
            let binaries_dir = exe_dir.join("binaries");
            if let Some(found) = find_binary_in_dir(&binaries_dir, bin_name) {
                return found.to_string_lossy().into_owned();
            }
        }
    }

    if let Some(path_var) = path_var {
        for dir in std::env::split_paths(path_var) {
            if let Some(found) = find_binary_in_dir(&dir, bin_name) {
                return found.to_string_lossy().into_owned();
            }
        }
    }

    let mut fallback_dirs: Vec<PathBuf> = Vec::new();
    #[cfg(target_os = "linux")]
    {
        if let Some(home) = dirs::home_dir() {
            fallback_dirs.push(home.join(".local/bin"));
            fallback_dirs.push(home.join(".nix-profile/bin"));
            fallback_dirs.push(home.join(".local/state/nix/profiles/profile/bin"));
            fallback_dirs.push(home.join(".local/share/flatpak/exports/bin"));
        }
        if let Ok(user) = std::env::var("USER") {
            if !user.is_empty() && !user.contains('/') {
                fallback_dirs.push(PathBuf::from(format!("/etc/profiles/per-user/{user}/bin")));
            }
        }
        fallback_dirs.push(PathBuf::from("/run/current-system/sw/bin"));
        fallback_dirs.push(PathBuf::from("/nix/var/nix/profiles/default/bin"));
        fallback_dirs.push(PathBuf::from("/usr/local/bin"));
        fallback_dirs.push(PathBuf::from("/usr/bin"));
        fallback_dirs.push(PathBuf::from("/bin"));
        fallback_dirs.push(PathBuf::from("/var/lib/flatpak/exports/bin"));
        fallback_dirs.push(PathBuf::from("/snap/bin"));
    }
    #[cfg(target_os = "macos")]
    {
        if let Some(home) = dirs::home_dir() {
            fallback_dirs.push(home.join(".local/bin"));
        }
        fallback_dirs.push(PathBuf::from("/opt/homebrew/bin"));
        fallback_dirs.push(PathBuf::from("/usr/local/bin"));
        fallback_dirs.push(PathBuf::from("/opt/local/bin"));
        fallback_dirs.push(PathBuf::from("/usr/bin"));
        fallback_dirs.push(PathBuf::from("/bin"));
    }
    #[cfg(windows)]
    {
        if let Some(local_app_data) = std::env::var_os("LOCALAPPDATA") {
            let base = PathBuf::from(local_app_data);
            fallback_dirs.push(base.join("Programs").join("mpv"));
            fallback_dirs.push(base.join("Programs").join("yt-dlp"));
            fallback_dirs.push(base.join("Microsoft").join("WinGet").join("Links"));
        }
        if let Some(program_files) = std::env::var_os("ProgramFiles") {
            let base = PathBuf::from(program_files);
            fallback_dirs.push(base.join("mpv"));
            fallback_dirs.push(base.join("ffmpeg").join("bin"));
        }
        if let Some(home) = dirs::home_dir() {
            fallback_dirs.push(home.join("scoop").join("shims"));
        }
        fallback_dirs.push(PathBuf::from(r"C:\ProgramData\chocolatey\bin"));
    }

    for dir in fallback_dirs {
        if let Some(found) = find_binary_in_dir(&dir, bin_name) {
            return found.to_string_lossy().into_owned();
        }
    }

    bin_name.to_string()
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "snake_case")]
pub enum ProviderMode {
    #[default]
    Both,
    YouTubeMusic,
    Spotify,
}

impl ProviderMode {
    pub fn next(self) -> Self {
        match self {
            Self::Both => Self::YouTubeMusic,
            Self::YouTubeMusic => Self::Spotify,
            Self::Spotify => Self::Both,
        }
    }

    pub fn prev(self) -> Self {
        match self {
            Self::Both => Self::Spotify,
            Self::YouTubeMusic => Self::Both,
            Self::Spotify => Self::YouTubeMusic,
        }
    }

    pub fn label(self) -> &'static str {
        self.label_for(AppLanguage::En)
    }

    pub fn label_for(self, lang: AppLanguage) -> &'static str {
        let s = crate::i18n::strings(lang);
        match self {
            Self::Both => s.provider_both,
            Self::YouTubeMusic => s.provider_ytm_only,
            Self::Spotify => s.provider_spotify_only,
        }
    }

    pub fn uses_ytm(self) -> bool {
        matches!(self, Self::Both | Self::YouTubeMusic)
    }

    pub fn uses_spotify(self) -> bool {
        matches!(self, Self::Both | Self::Spotify)
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(default)]
pub struct AppConfig {
    pub theme: String,
    pub desktop_theme: String,
    #[serde(default)]
    pub language: AppLanguage,
    pub volume: u8,
    pub shuffle: bool,
    pub repeat_mode: RepeatMode,
    #[serde(default = "default_true")]
    pub autoplay: bool,
    pub provider_mode: ProviderMode,
    #[serde(default)]
    pub hifi_substitution: bool,
    #[serde(default)]
    pub jiosaavn_enabled: bool,
    /// Maximum retained media cache size in GiB. Zero disables persistent caching.
    pub cache_limit_gb: u8,
    pub transparent_bg: bool,
    #[serde(default)]
    pub liquid_glass: bool,
    #[serde(default = "default_true")]
    pub motion_covers: bool,
    pub reduce_motion: bool,
    pub hyprland_opacity: f32,
    pub left_pane_pct: u16,
    pub right_pane_pct: u16,
    pub art_height_offset: i16,
    pub suppress_image_warning: bool,
    pub preferred_browser: Option<String>,
    pub desktop_ytm_browser: Option<String>,
    pub spotify_playlists: Vec<String>,
    /// Optional custom directory for shared offline downloads (`None` uses XDG data dir).
    #[serde(default)]
    pub downloads_dir: Option<PathBuf>,
    /// Maximum offline downloads budget in GiB (`0` disables automatic limit pruning).
    #[serde(default = "default_downloads_limit_gb")]
    pub downloads_limit_gb: u8,
    /// Whether Discord Rich Presence IPC updates are enabled on Linux clients.
    #[serde(default = "default_true")]
    pub discord_rpc_enabled: bool,
    /// Legacy Discord application ID field retained for TOML compatibility; always ignored in favor
    /// of [`crate::discord::DEFAULT_SONATA_DISCORD_APP_ID`].
    #[serde(default)]
    pub discord_app_id: Option<String>,
    /// Playback speed multiplier (`0.5..=2.0`, default `1.0`).
    #[serde(default = "default_playback_speed")]
    pub playback_speed: f64,
    /// Whether silence skipping audio filter is enabled for audio-only playback.
    #[serde(default)]
    pub skip_silence: bool,
    /// Whether lyrics translation is enabled.
    #[serde(default)]
    pub lyrics_translate: bool,
    /// Whether lyrics romanization is enabled.
    #[serde(default)]
    pub lyrics_romanize: bool,
    /// Preferred video playback quality (`"Auto"`, `"1080p"`, `"720p"`, etc.).
    #[serde(default = "default_video_quality")]
    pub video_quality: String,
    /// Whether plays from local/self-hosted personal sources should be reported to YouTube Music history.
    #[serde(default, alias = "attribute_personal_to_ytm")]
    pub scrobble_servers_to_ytm: bool,
    /// Whether Personal Only Mode is active (hides streaming catalogs without altering saved streaming preferences).
    #[serde(default)]
    pub personal_only_mode: bool,
    /// Whether local music directory scanning is enabled.
    #[serde(default = "default_true")]
    pub local_music_enabled: bool,
    /// Custom local music directories to scan (empty falls back to the user's audio directory).
    #[serde(default)]
    pub local_music_dirs: Vec<PathBuf>,
    /// Whether gapless audio transition mode is enabled in `mpv`.
    #[serde(default = "default_true")]
    pub gapless_enabled: bool,
    /// Track transition crossfade duration in seconds (`0..=12`, `0` disables crossfade).
    #[serde(default)]
    pub crossfade_secs: u8,
    /// Whether beat-aligned ONNX Automix transitions (Sonata Cadence v1) are enabled.
    #[serde(default)]
    pub automix_enabled: bool,
    /// Whether on-device Sonata Motif v2 audio embeddings/mood/genre power Smart Mixes.
    #[serde(default = "default_true")]
    pub motif_enabled: bool,
    /// Whether on-device Sonata Verse v1 aligns plain lyrics without LRC timestamps.
    #[serde(default = "default_true")]
    pub verse_enabled: bool,
    /// Whether the Sonata Connect LAN discovery and remote control server is enabled.
    #[serde(default)]
    pub connect_enabled: bool,
    /// Display name advertised by this Linux instance over Sonata Connect.
    #[serde(default = "default_connect_device_name")]
    pub connect_device_name: String,
    /// Whether the 10-band parametric equalizer is enabled.
    #[serde(default)]
    pub eq_enabled: bool,
    /// Preamp gain in dB applied ahead of EQ (`-12.0..=12.0`).
    #[serde(default)]
    pub eq_preamp_db: f32,
    /// 10-band equalizer gains in dB (`31 Hz` .. `16 kHz`).
    #[serde(default, deserialize_with = "deserialize_eq_bands_compat")]
    pub eq_bands_db: [f32; EQ_BAND_COUNT],
    /// Saved user-defined 10-band equalizer presets.
    #[serde(default)]
    pub custom_eq_presets: Vec<CustomEqPreset>,
    /// Whether automatic per-device equalizer profile switching is enabled.
    #[serde(default = "default_true")]
    pub device_auto_eq_enabled: bool,
    /// Mapping from audio output device IDs to canonical EQ preset names.
    #[serde(default)]
    pub device_eq_profiles: BTreeMap<String, String>,
    /// Audio loudness normalization mode (`Off`, `ReplayGainTrack`, `ReplayGainAlbum`, `Dynamic`).
    #[serde(default)]
    pub normalization_mode: NormalizationMode,
    /// Selected `mpv` audio output device identifier (defaults to `"auto"`).
    #[serde(default = "default_audio_device")]
    pub audio_device: String,
    /// Whether exclusive hardware audio mode (`--audio-exclusive=yes`) is requested.
    #[serde(default)]
    pub audio_exclusive: bool,
    /// Automatically download tracks in Liked Music (`VLLM` / active provider likes) and prune unliked orphans.
    #[serde(default)]
    pub auto_download_liked: bool,
    /// Streaming audio quality ceiling (`Lossless`, `High`, `Medium`, `Low`).
    #[serde(default)]
    pub audio_quality: StreamQualityTier,
    /// Persistent priority order for parallel multi-provider lyrics lookup (default lrc.red `#1`).
    #[serde(default = "default_lyrics_provider_order")]
    pub lyrics_provider_order: Vec<String>,
    /// Automatically upgrade existing lossy offline downloads to lossless FLAC when available (default OFF).
    #[serde(default)]
    pub auto_upgrade_downloads_to_flac: bool,
    /// Smart offline sync polling interval in hours (`1, 3, 6, 12, 24`, default `6`).
    #[serde(default = "default_smart_sync_interval_hours")]
    pub smart_sync_interval_hours: u8,
    /// Whether the zero-SDK anonymous deduplicated active-user counter is enabled (default ON).
    #[serde(default = "default_true")]
    pub active_user_counter_enabled: bool,
}

impl Default for AppConfig {
    fn default() -> Self {
        Self {
            theme: "Catppuccin Mocha".to_string(),
            desktop_theme: "Imperial Violet Dark".to_string(),
            language: AppLanguage::En,
            volume: 85,
            shuffle: false,
            repeat_mode: RepeatMode::Off,
            autoplay: true,
            provider_mode: ProviderMode::Both,
            hifi_substitution: false,
            jiosaavn_enabled: false,
            cache_limit_gb: DEFAULT_CACHE_LIMIT_GB,
            transparent_bg: true,
            liquid_glass: false,
            motion_covers: true,
            reduce_motion: false,
            hyprland_opacity: 0.90,
            left_pane_pct: 32,
            right_pane_pct: 22,
            art_height_offset: 0,
            suppress_image_warning: false,
            preferred_browser: None,
            desktop_ytm_browser: None,
            spotify_playlists: Vec::new(),
            downloads_dir: None,
            downloads_limit_gb: DEFAULT_DOWNLOADS_LIMIT_GB,
            discord_rpc_enabled: true,
            discord_app_id: None,
            playback_speed: DEFAULT_PLAYBACK_SPEED,
            skip_silence: false,
            lyrics_translate: false,
            lyrics_romanize: false,
            video_quality: DEFAULT_VIDEO_QUALITY.to_string(),
            scrobble_servers_to_ytm: false,
            personal_only_mode: false,
            local_music_enabled: true,
            local_music_dirs: Vec::new(),
            gapless_enabled: true,
            crossfade_secs: 0,
            automix_enabled: false,
            motif_enabled: true,
            verse_enabled: true,
            connect_enabled: false,
            connect_device_name: DEFAULT_CONNECT_DEVICE_NAME.to_string(),
            eq_enabled: false,
            eq_preamp_db: 0.0,
            eq_bands_db: [0.0; EQ_BAND_COUNT],
            custom_eq_presets: Vec::new(),
            device_auto_eq_enabled: true,
            device_eq_profiles: BTreeMap::new(),
            normalization_mode: NormalizationMode::Off,
            audio_device: default_audio_device(),
            audio_exclusive: false,
            auto_download_liked: false,
            audio_quality: StreamQualityTier::Lossless,
            lyrics_provider_order: default_lyrics_provider_order(),
            auto_upgrade_downloads_to_flac: false,
            smart_sync_interval_hours: DEFAULT_SMART_SYNC_INTERVAL_HOURS,
            active_user_counter_enabled: true,
        }
    }
}

impl AppConfig {
    /// Returns whether streaming providers are active (`false` in Personal Only Mode).
    pub fn streaming_enabled(&self) -> bool {
        !self.personal_only_mode
    }

    /// Returns whether the optional JioSaavn module is effectively active.
    pub fn effective_jiosaavn_enabled(&self) -> bool {
        !self.personal_only_mode && self.jiosaavn_enabled
    }

    /// Returns whether local/server playback should be attributed to YouTube Music history.
    ///
    /// Always `false` per the Sonata v1.1.8 local-stays-local invariant: local and self-hosted
    /// playback stays strictly local while remote services report only to their own active service.
    pub fn effective_attribute_personal_to_ytm(&self) -> bool {
        false
    }

    /// Returns the configured Sonata Connect device name or `"Sonata Linux"` when blank.
    pub fn effective_connect_device_name(&self) -> &str {
        let trimmed = self.connect_device_name.trim();
        if trimmed.is_empty() {
            DEFAULT_CONNECT_DEVICE_NAME
        } else {
            trimmed
        }
    }

    /// Returns active local music directories, falling back to `dirs::audio_dir()` when enabled and empty.
    pub fn effective_local_music_dirs(&self) -> Vec<PathBuf> {
        if !self.local_music_enabled {
            return Vec::new();
        }
        let configured: Vec<PathBuf> = self
            .local_music_dirs
            .iter()
            .filter(|path| !path.as_os_str().is_empty())
            .cloned()
            .collect();
        if configured.is_empty() {
            dirs::audio_dir().into_iter().collect()
        } else {
            configured
        }
    }
    /// Returns the configured disk cache budget in bytes for this config instance.
    pub fn cache_limit_bytes(&self) -> u64 {
        u64::from(self.cache_limit_gb.min(MAX_CACHE_LIMIT_GB)) * GIGABYTE
    }

    /// Returns the configured offline downloads byte budget, or `None` when unlimited (`0`).
    pub fn downloads_limit_bytes(&self) -> Option<u64> {
        (self.downloads_limit_gb > 0).then(|| u64::from(self.downloads_limit_gb) * GIGABYTE)
    }

    /// Returns a human-readable label for a downloads quota in GiB.
    pub fn downloads_limit_label(gigabytes: u8) -> String {
        Self::downloads_limit_label_for(AppLanguage::En, gigabytes)
    }

    /// Returns a localized label for a downloads quota in GiB.
    pub fn downloads_limit_label_for(lang: AppLanguage, gigabytes: u8) -> String {
        match gigabytes {
            0 => crate::i18n::strings(lang).unlimited.to_string(),
            value => format!("{value} GB"),
        }
    }

    /// Returns the default shared XDG offline downloads directory (`$XDG_DATA_HOME/sonata/downloads`).
    pub fn default_downloads_dir() -> PathBuf {
        default_downloads_dir()
    }

    /// Returns the active offline downloads directory (`downloads_dir` override or XDG default).
    pub fn effective_downloads_dir(&self) -> PathBuf {
        self.downloads_dir
            .as_ref()
            .filter(|path| !path.as_os_str().is_empty())
            .cloned()
            .unwrap_or_else(Self::default_downloads_dir)
    }

    /// Reads the configured offline downloads directory from `config.toml` if present, otherwise
    /// returns [`Self::default_downloads_dir`] without creating or writing configuration files.
    pub fn configured_downloads_dir() -> PathBuf {
        let path = Self::config_path();
        if let Ok(raw) = fs::read_to_string(&path) {
            if let Ok(cfg) = toml::from_str::<Self>(&raw) {
                return cfg.effective_downloads_dir();
            }
        }
        Self::default_downloads_dir()
    }

    /// Always returns Sonata's immutable Discord Application ID
    /// ([`crate::discord::DEFAULT_SONATA_DISCORD_APP_ID`]).
    pub fn effective_discord_app_id<'a>(&'a self, _default_app_id: &'a str) -> &'a str {
        crate::discord::DEFAULT_SONATA_DISCORD_APP_ID
    }

    /// Returns the default XDG-derived [`CorePaths`] for Linux desktop/TUI clients.
    pub fn default_core_paths() -> CorePaths {
        CorePaths::new(Self::config_dir(), Self::cache_dir())
    }

    pub fn cache_limit_label_for(lang: AppLanguage, gigabytes: u8) -> String {
        match gigabytes.min(MAX_CACHE_LIMIT_GB) {
            0 => crate::i18n::strings(lang)
                .cache_off_not_recommended
                .to_string(),
            value => format!("{value} GB"),
        }
    }

    /// Step within Off and the supported 1 GB to 10 GB cache limits.
    pub fn step_cache_limit_gb(gigabytes: u8, forward: bool) -> u8 {
        let current = gigabytes.min(MAX_CACHE_LIMIT_GB);
        if forward {
            current.saturating_add(1).min(MAX_CACHE_LIMIT_GB)
        } else {
            current.saturating_sub(1)
        }
    }

    pub fn config_dir() -> PathBuf {
        dirs::config_dir()
            .unwrap_or_else(|| PathBuf::from("."))
            .join("sonata")
    }

    pub fn themes_dir() -> PathBuf {
        Self::config_dir().join("themes")
    }

    pub fn cache_dir() -> PathBuf {
        dirs::cache_dir()
            .unwrap_or_else(|| PathBuf::from("/tmp"))
            .join("sonata")
    }

    pub fn lyrics_cache_dir() -> PathBuf {
        Self::cache_dir().join("lyrics")
    }

    pub fn art_cache_dir() -> PathBuf {
        Self::cache_dir().join("art")
    }

    pub fn audio_cache_dir() -> PathBuf {
        Self::cache_dir().join("audio")
    }

    pub fn config_path() -> PathBuf {
        Self::config_dir().join("config.toml")
    }

    pub fn ensure_dirs() -> Result<()> {
        ensure_private_dir(&Self::config_dir())?;
        ensure_private_dir(&Self::themes_dir())?;
        ensure_private_dir(&Self::cache_dir())?;
        ensure_private_dir(&Self::lyrics_cache_dir())?;
        ensure_private_dir(&Self::art_cache_dir())?;

        let example_theme = Self::themes_dir().join("example-custom.toml");
        if !example_theme.exists() {
            let template = r##"# Color-only custom theme for Sonata.
# Copy and rename this file (e.g. my-theme.toml) to add your own theme.
# Only hex (#RRGGBB), "reset"/"transparent", or terminal color names are used.
transparent_bg = true
hyprland_opacity = 0.88

[colors]
bg = "#11111b"
surface = "#181825"
fg = "#cdd6f4"
muted = "#6c7086"
accent = "#cba6f7"
border = "#45475a"
highlight_bg = "#313244"
highlight_fg = "#f5e0dc"
lyrics_active = "#f5c2e7"
lyrics_inactive = "#6c7086"
success = "#a6e3a1"
warning = "#f9e2af"
error = "#f38ba8"
"##;
            let _ = fs::write(example_theme, template);
        }
        Ok(())
    }

    pub fn load() -> Self {
        let _ = Self::ensure_dirs();
        Self::load_from(&Self::config_path())
    }

    fn sanitize(&mut self) {
        self.cache_limit_gb = self.cache_limit_gb.min(MAX_CACHE_LIMIT_GB);
        self.playback_speed = sanitize_playback_speed(self.playback_speed);
        self.crossfade_secs = sanitize_crossfade_secs(self.crossfade_secs);
        self.eq_preamp_db = sanitize_eq_preamp_db(self.eq_preamp_db);
        self.eq_bands_db = sanitize_eq_bands(self.eq_bands_db);
        let custom = std::mem::take(&mut self.custom_eq_presets);
        self.custom_eq_presets = sanitize_custom_eq_presets(custom);
        self.audio_device = sanitize_audio_device(&self.audio_device);
        if self.video_quality.trim().is_empty() {
            self.video_quality = default_video_quality();
        }
        if self.connect_device_name.trim().is_empty() {
            self.connect_device_name = default_connect_device_name();
        }
        let lyrics_order = std::mem::take(&mut self.lyrics_provider_order);
        self.lyrics_provider_order = sanitize_lyrics_provider_order(lyrics_order);
        self.smart_sync_interval_hours =
            sanitize_smart_sync_interval_hours(self.smart_sync_interval_hours);
    }

    pub fn load_from(path: &Path) -> Self {
        if let Ok(raw) = fs::read_to_string(path) {
            if let Ok(mut cfg) = toml::from_str::<Self>(&raw) {
                cfg.sanitize();
                return cfg;
            }
        }
        let cfg = Self::default();
        let _ = cfg.save_to(path);
        cfg
    }

    pub fn save(&self) -> Result<()> {
        Self::ensure_dirs()?;
        self.save_to(&Self::config_path())
    }

    pub fn save_to(&self, path: &Path) -> Result<()> {
        let mut persisted = self.clone();
        persisted.sanitize();
        let body = toml::to_string_pretty(&persisted)?;
        write_private_file_atomic(path, body.as_bytes())?;
        Ok(())
    }

    /// Resolves the canonical preset name for a selectable built-in or saved custom preset (case-insensitive).
    pub fn canonical_eq_preset_name(&self, preset_name: &str) -> Option<String> {
        if let Some((canonical, _)) = canonical_builtin_eq_preset_entry(preset_name) {
            return Some(canonical.to_string());
        }
        let trimmed = preset_name.trim();
        if trimmed.is_empty() {
            return None;
        }
        let lower = trimmed.to_lowercase();
        self.custom_eq_presets
            .iter()
            .find(|preset| preset.name.to_lowercase() == lower)
            .map(|preset| preset.name.clone())
    }

    /// Inserts or updates a named custom 10-band EQ preset (case-insensitive on name).
    ///
    /// Rejects empty, >48 character, control-character, or reserved built-in/`Custom` names and sanitizes band gains.
    pub fn upsert_custom_eq_preset(
        &mut self,
        name: &str,
        bands_db: [f32; EQ_BAND_COUNT],
    ) -> Option<CustomEqPreset> {
        let clean_name = sanitize_custom_eq_preset_name(name)?;
        let clean_bands = sanitize_eq_bands(bands_db);
        let lower = clean_name.to_lowercase();

        if let Some(existing) = self
            .custom_eq_presets
            .iter_mut()
            .find(|preset| preset.name.to_lowercase() == lower)
        {
            existing.name = clean_name.clone();
            existing.bands_db = clean_bands;
        } else {
            self.custom_eq_presets.push(CustomEqPreset {
                name: clean_name.clone(),
                bands_db: clean_bands,
            });
        }

        // Keep any device EQ bindings referencing this preset normalized to its canonical casing.
        for bound_preset in self.device_eq_profiles.values_mut() {
            if bound_preset.trim().to_lowercase() == lower {
                *bound_preset = clean_name.clone();
            }
        }

        Some(CustomEqPreset {
            name: clean_name,
            bands_db: clean_bands,
        })
    }

    /// Deletes a saved custom EQ preset (case-insensitive) and prunes any device bindings pointing to it.
    pub fn delete_custom_eq_preset(&mut self, name: &str) -> bool {
        let trimmed = name.trim();
        if trimmed.is_empty() {
            return false;
        }
        let lower = trimmed.to_lowercase();
        let before_len = self.custom_eq_presets.len();
        self.custom_eq_presets
            .retain(|preset| preset.name.to_lowercase() != lower);
        if self.custom_eq_presets.len() == before_len {
            return false;
        }
        self.device_eq_profiles
            .retain(|_, preset_name| preset_name.trim().to_lowercase() != lower);
        true
    }

    /// Resolves the 10-band dB curve for a built-in or saved custom EQ preset (case-insensitive).
    pub fn resolve_eq_preset_bands(&self, preset_name: &str) -> Option<[f32; EQ_BAND_COUNT]> {
        if let Some(bands) = resolve_builtin_eq_preset_bands(preset_name) {
            return Some(bands);
        }
        let trimmed = preset_name.trim();
        if trimmed.is_empty() {
            return None;
        }
        let lower = trimmed.to_lowercase();
        self.custom_eq_presets
            .iter()
            .find(|preset| preset.name.to_lowercase() == lower)
            .map(|preset| sanitize_eq_bands(preset.bands_db))
    }

    /// Binds or unbinds an output device to a valid built-in or custom EQ preset.
    ///
    /// Trims `device_id` (returning `false` when blank). Passing `None` or blank `preset_name`
    /// removes the binding and returns `true`. Passing `Some(name)` binds the normalized
    /// canonical preset name if it resolves to a selectable built-in or custom preset.
    pub fn set_device_eq_profile(&mut self, device_id: &str, preset_name: Option<&str>) -> bool {
        let trimmed_device = device_id.trim();
        if trimmed_device.is_empty() {
            return false;
        }
        match preset_name.map(str::trim).filter(|name| !name.is_empty()) {
            None => {
                self.device_eq_profiles.remove(trimmed_device);
                true
            }
            Some(candidate) => {
                let Some(canonical) = self.canonical_eq_preset_name(candidate) else {
                    return false;
                };
                self.device_eq_profiles
                    .insert(trimmed_device.to_string(), canonical);
                true
            }
        }
    }

    /// Resolves the Auto-EQ target `(canonical_preset_name, bands_db, should_enable_eq)` for `device_id`.
    ///
    /// Returns `None` when `device_auto_eq_enabled` is `false`, `device_id` is unbound, or the
    /// referenced preset no longer exists. `"Flat"` sets `should_enable_eq = false`.
    pub fn resolve_auto_eq_for_device(
        &self,
        device_id: &str,
    ) -> Option<(String, [f32; EQ_BAND_COUNT], bool)> {
        if !self.device_auto_eq_enabled {
            return None;
        }
        let trimmed_device = device_id.trim();
        if trimmed_device.is_empty() {
            return None;
        }
        let bound_name = self.device_eq_profiles.get(trimmed_device)?;
        let canonical = self.canonical_eq_preset_name(bound_name)?;
        let bands = self.resolve_eq_preset_bands(&canonical)?;
        let should_enable_eq = !canonical.eq_ignore_ascii_case("Flat");
        Some((canonical, bands, should_enable_eq))
    }
}

#[cfg(test)]
mod tests {
    use super::{AppConfig, DEFAULT_DOWNLOADS_LIMIT_GB, GIGABYTE};
    use crate::downloads::test_support::TempTestDir;
    use std::path::PathBuf;

    #[test]
    fn liquid_glass_defaults_false_and_imperial_violet_dark_is_default_theme() {
        let default_cfg = AppConfig::default();
        assert!(!default_cfg.liquid_glass);
        assert_eq!(default_cfg.desktop_theme, "Imperial Violet Dark");

        let legacy: AppConfig = toml::from_str("").expect("empty legacy config should parse");
        assert!(!legacy.liquid_glass);
        assert_eq!(legacy.desktop_theme, "Imperial Violet Dark");

        let enabled: AppConfig =
            toml::from_str("liquid_glass = true\n").expect("enabled liquid_glass should parse");
        assert!(enabled.liquid_glass);
        assert!(default_cfg.autoplay);
        assert!(legacy.autoplay);
        let autoplay_off: AppConfig =
            toml::from_str("autoplay = false\nshuffle = true\nrepeat_mode = \"all\"\n")
                .expect("autoplay/shuffle/repeat should parse");
        assert!(!autoplay_off.autoplay);
        assert!(autoplay_off.shuffle);
        assert_eq!(
            autoplay_off.repeat_mode,
            sonata_core::player::RepeatMode::All
        );
    }

    #[test]
    fn downloads_and_discord_defaults_and_load_save_preserve_values() {
        let default_cfg = AppConfig::default();
        assert!(default_cfg.downloads_dir.is_none());
        assert_eq!(default_cfg.downloads_limit_gb, DEFAULT_DOWNLOADS_LIMIT_GB);
        assert_eq!(
            default_cfg.downloads_limit_bytes(),
            Some(u64::from(DEFAULT_DOWNLOADS_LIMIT_GB) * GIGABYTE)
        );
        assert!(default_cfg.discord_rpc_enabled);
        assert!(default_cfg.discord_app_id.is_none());
        assert_eq!(
            default_cfg.effective_discord_app_id("1346240000000000000"),
            crate::discord::DEFAULT_SONATA_DISCORD_APP_ID
        );

        let legacy: AppConfig = toml::from_str("").expect("legacy empty config should parse");
        assert!(legacy.downloads_dir.is_none());
        assert_eq!(legacy.downloads_limit_gb, DEFAULT_DOWNLOADS_LIMIT_GB);
        assert!(legacy.discord_rpc_enabled);
        assert!(legacy.discord_app_id.is_none());

        let dir = TempTestDir::new("cfg_test");
        let cfg_path = dir.path().join("config.toml");
        let custom_downloads = dir.path().join("offline-library");

        let custom = AppConfig {
            downloads_dir: Some(custom_downloads.clone()),
            downloads_limit_gb: 25,
            discord_rpc_enabled: false,
            discord_app_id: Some("987654321098765432".to_string()),
            ..AppConfig::default()
        };
        custom.save_to(&cfg_path).expect("save config");

        let reloaded = AppConfig::load_from(&cfg_path);
        assert_eq!(reloaded.downloads_dir, Some(custom_downloads.clone()));
        assert_eq!(reloaded.effective_downloads_dir(), custom_downloads);
        assert_eq!(reloaded.downloads_limit_gb, 25);
        assert_eq!(reloaded.downloads_limit_bytes(), Some(25 * GIGABYTE));
        assert!(!reloaded.discord_rpc_enabled);
        assert_eq!(
            reloaded.discord_app_id.as_deref(),
            Some("987654321098765432")
        );
        assert_eq!(
            reloaded.effective_discord_app_id("1346240000000000000"),
            crate::discord::DEFAULT_SONATA_DISCORD_APP_ID
        );

        let unlimited: AppConfig = toml::from_str(
            "downloads_limit_gb = 0\ndownloads_dir = \"\"\ndiscord_app_id = \"  \"\n",
        )
        .expect("zero limit and blank overrides should parse");
        assert_eq!(unlimited.downloads_limit_bytes(), None);
        assert_eq!(AppConfig::downloads_limit_label(0), "Unlimited");
        assert_eq!(unlimited.downloads_dir, Some(PathBuf::from("")));
        assert_eq!(
            unlimited.effective_downloads_dir(),
            AppConfig::default_downloads_dir()
        );
        assert_eq!(
            unlimited.effective_discord_app_id("1346240000000000000"),
            crate::discord::DEFAULT_SONATA_DISCORD_APP_ID
        );
    }

    #[test]
    fn playback_controls_and_lyrics_defaults_and_roundtrip_preserve_values() {
        let default_cfg = AppConfig::default();
        assert!((default_cfg.playback_speed - 1.0).abs() < 1e-6);
        assert!(!default_cfg.skip_silence);
        assert!(!default_cfg.lyrics_translate);
        assert!(!default_cfg.lyrics_romanize);
        assert_eq!(default_cfg.video_quality, "Auto");
        assert!(!default_cfg.scrobble_servers_to_ytm);

        let legacy: AppConfig = toml::from_str("").expect("legacy empty config should parse");
        assert!((legacy.playback_speed - 1.0).abs() < 1e-6);
        assert!(!legacy.skip_silence);
        assert!(!legacy.lyrics_translate);
        assert!(!legacy.lyrics_romanize);
        assert_eq!(legacy.video_quality, "Auto");
        assert!(!legacy.scrobble_servers_to_ytm);

        let dir = TempTestDir::new("cfg_playback_roundtrip");
        let cfg_path = dir.path().join("config.toml");

        let custom = AppConfig {
            playback_speed: 1.5,
            skip_silence: true,
            lyrics_translate: true,
            lyrics_romanize: true,
            video_quality: "720p".to_string(),
            scrobble_servers_to_ytm: true,
            downloads_limit_gb: 15,
            discord_rpc_enabled: false,
            ..AppConfig::default()
        };
        custom.save_to(&cfg_path).expect("save config");

        let reloaded = AppConfig::load_from(&cfg_path);
        assert!((reloaded.playback_speed - 1.5).abs() < 1e-6);
        assert!(reloaded.skip_silence);
        assert!(reloaded.lyrics_translate);
        assert!(reloaded.lyrics_romanize);
        assert_eq!(reloaded.video_quality, "720p");
        assert!(reloaded.scrobble_servers_to_ytm);
        assert_eq!(reloaded.downloads_limit_gb, 15);
        assert!(!reloaded.discord_rpc_enabled);

        let clamped_path = dir.path().join("clamped.toml");
        std::fs::write(
            &clamped_path,
            "playback_speed = 4.0\nvideo_quality = \"  \"\n",
        )
        .expect("write out of range config");
        let clamped = AppConfig::load_from(&clamped_path);
        assert!((clamped.playback_speed - 2.0).abs() < 1e-6);
        assert_eq!(clamped.video_quality, "Auto");
    }

    #[test]
    fn personal_only_mode_defaults_and_non_destructive_toggle_preserves_streaming_prefs() {
        use super::ProviderMode;

        let default_cfg = AppConfig::default();
        assert!(!default_cfg.personal_only_mode);
        assert!(default_cfg.local_music_enabled);
        assert!(default_cfg.local_music_dirs.is_empty());
        assert!(default_cfg.streaming_enabled());
        assert!(!default_cfg.effective_jiosaavn_enabled());
        assert!(!default_cfg.effective_attribute_personal_to_ytm());
        assert_eq!(
            default_cfg.effective_local_music_dirs(),
            dirs::audio_dir().into_iter().collect::<Vec<_>>()
        );

        let legacy: AppConfig = toml::from_str("").expect("legacy empty config should parse");
        assert!(!legacy.personal_only_mode);
        assert!(legacy.local_music_enabled);
        assert!(legacy.local_music_dirs.is_empty());
        assert!(legacy.streaming_enabled());

        let dir = TempTestDir::new("cfg_personal_only");
        let cfg_path = dir.path().join("config.toml");
        let custom_dir_a = dir.path().join("music-a");
        let custom_dir_b = dir.path().join("music-b");

        let mut cfg = AppConfig {
            provider_mode: ProviderMode::Spotify,
            hifi_substitution: true,
            jiosaavn_enabled: true,
            preferred_browser: Some("firefox".to_string()),
            desktop_ytm_browser: Some("chromium".to_string()),
            spotify_playlists: vec!["pl-123".to_string()],
            scrobble_servers_to_ytm: true,
            personal_only_mode: false,
            local_music_enabled: true,
            local_music_dirs: vec![custom_dir_a.clone(), custom_dir_b.clone()],
            ..AppConfig::default()
        };

        assert!(cfg.streaming_enabled());
        assert!(cfg.effective_jiosaavn_enabled());
        // Local-stays-local invariant (v1.1.8): personal/self-hosted playback is never attributed to YTM.
        assert!(!cfg.effective_attribute_personal_to_ytm());
        assert_eq!(
            cfg.effective_local_music_dirs(),
            vec![custom_dir_a.clone(), custom_dir_b.clone()]
        );

        // Enabling Personal Only Mode suppresses streaming helpers without mutating underlying prefs.
        cfg.personal_only_mode = true;
        cfg.save_to(&cfg_path).expect("save personal-only config");
        let reloaded = AppConfig::load_from(&cfg_path);
        assert!(reloaded.personal_only_mode);
        assert!(!reloaded.streaming_enabled());
        assert!(!reloaded.effective_jiosaavn_enabled());
        assert!(!reloaded.effective_attribute_personal_to_ytm());
        assert!(reloaded.jiosaavn_enabled);
        assert!(reloaded.hifi_substitution);
        assert!(reloaded.scrobble_servers_to_ytm);
        assert_eq!(reloaded.provider_mode, ProviderMode::Spotify);
        assert_eq!(reloaded.preferred_browser.as_deref(), Some("firefox"));
        assert_eq!(reloaded.desktop_ytm_browser.as_deref(), Some("chromium"));
        assert_eq!(reloaded.spotify_playlists, vec!["pl-123".to_string()]);
        assert_eq!(
            reloaded.effective_local_music_dirs(),
            vec![custom_dir_a.clone(), custom_dir_b.clone()]
        );
        assert_eq!(
            reloaded.audio_quality,
            sonata_core::providers::StreamQualityTier::Lossless
        );
        assert_eq!(
            reloaded.lyrics_provider_order.first().map(String::as_str),
            Some("lrcred")
        );
        assert!(!reloaded.auto_upgrade_downloads_to_flac);
        assert_eq!(reloaded.smart_sync_interval_hours, 6);
        assert!(reloaded.active_user_counter_enabled);

        // Toggling Personal Only Mode back off restores streaming preferences intact.
        let mut restored = reloaded;
        restored.personal_only_mode = false;
        restored.save_to(&cfg_path).expect("save restored config");
        let final_cfg = AppConfig::load_from(&cfg_path);
        assert!(!final_cfg.personal_only_mode);
        assert!(final_cfg.streaming_enabled());
        assert!(final_cfg.effective_jiosaavn_enabled());
        assert!(!final_cfg.effective_attribute_personal_to_ytm());
        assert!(final_cfg.jiosaavn_enabled);
        assert_eq!(final_cfg.preferred_browser.as_deref(), Some("firefox"));
        assert_eq!(final_cfg.spotify_playlists, vec!["pl-123".to_string()]);

        // Disabling local music returns an empty list, while blank entries fall back to audio_dir.
        let mut disabled_local = final_cfg.clone();
        disabled_local.local_music_enabled = false;
        assert!(disabled_local.effective_local_music_dirs().is_empty());

        let blank_dirs = AppConfig {
            local_music_enabled: true,
            local_music_dirs: vec![PathBuf::from("")],
            ..AppConfig::default()
        };
        assert_eq!(
            blank_dirs.effective_local_music_dirs(),
            dirs::audio_dir().into_iter().collect::<Vec<_>>()
        );

        // Verify attribute_personal_to_ytm TOML alias maps cleanly to scrobble_servers_to_ytm.
        let aliased: AppConfig = toml::from_str("attribute_personal_to_ytm = true\n")
            .expect("attribute_personal_to_ytm alias should parse");
        assert!(aliased.scrobble_servers_to_ytm);
        assert!(!aliased.effective_attribute_personal_to_ytm());
    }

    #[test]
    fn gapless_crossfade_and_connect_defaults_clamp_and_roundtrip() {
        let default_cfg = AppConfig::default();
        assert!(default_cfg.gapless_enabled);
        assert_eq!(default_cfg.crossfade_secs, 0);
        assert!(!default_cfg.connect_enabled);
        assert_eq!(default_cfg.connect_device_name, "Sonata Linux");

        let legacy: AppConfig = toml::from_str("").expect("legacy empty config should parse");
        assert!(legacy.gapless_enabled);
        assert_eq!(legacy.crossfade_secs, 0);
        assert!(!legacy.connect_enabled);
        assert_eq!(legacy.connect_device_name, "Sonata Linux");

        let dir = TempTestDir::new("cfg_ecosystem");
        let cfg_path = dir.path().join("config.toml");
        let custom = AppConfig {
            gapless_enabled: false,
            crossfade_secs: 25,
            connect_enabled: true,
            connect_device_name: "Studio Desk".to_string(),
            ..AppConfig::default()
        };
        custom.save_to(&cfg_path).expect("save ecosystem config");
        let reloaded = AppConfig::load_from(&cfg_path);
        assert!(!reloaded.gapless_enabled);
        assert_eq!(reloaded.crossfade_secs, 12);
        assert!(reloaded.connect_enabled);
        assert_eq!(reloaded.connect_device_name, "Studio Desk");

        let blank_name_path = dir.path().join("blank_connect.toml");
        std::fs::write(&blank_name_path, "connect_device_name = \"   \"\n")
            .expect("write blank connect_device_name");
        let fallback = AppConfig::load_from(&blank_name_path);
        assert_eq!(fallback.connect_device_name, "Sonata Linux");
    }

    #[cfg(unix)]
    #[test]
    fn save_to_enforces_private_0700_dir_and_0600_config_permissions() {
        use std::os::unix::fs::PermissionsExt as _;

        let dir = TempTestDir::new("cfg_private_perms");
        let cfg_dir = dir.path().join("nested_sonata");
        let cfg_path = cfg_dir.join("config.toml");

        AppConfig::default()
            .save_to(&cfg_path)
            .expect("save config privately");

        let dir_mode = std::fs::metadata(&cfg_dir)
            .expect("dir metadata")
            .permissions()
            .mode()
            & 0o777;
        let file_mode = std::fs::metadata(&cfg_path)
            .expect("file metadata")
            .permissions()
            .mode()
            & 0o777;
        assert_eq!(dir_mode, 0o700);
        assert_eq!(file_mode, 0o600);
    }

    #[test]
    fn eq_constants_presets_helpers_and_config_roundtrip() {
        use super::{
            detect_eq_preset, eq_bands_are_flat, eq_headroom_trim_db, migrate_eq_bands_5_to_10,
            sanitize_eq_bands, EqPreset, NormalizationMode, EQ_BAND_COUNT, EQ_BAND_FREQUENCIES_HZ,
            EQ_BAND_LABELS, EQ_MAX_DB, EQ_MIN_DB, EQ_STEP_DB,
        };

        assert_eq!(EQ_BAND_COUNT, 10);
        assert_eq!(
            EQ_BAND_FREQUENCIES_HZ,
            [31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000]
        );
        assert_eq!(
            EQ_BAND_LABELS,
            [
                "31 Hz", "62 Hz", "125 Hz", "250 Hz", "500 Hz", "1 kHz", "2 kHz", "4 kHz", "8 kHz",
                "16 kHz"
            ]
        );
        assert!((EQ_MIN_DB - (-12.0)).abs() < 1e-6);
        assert!((EQ_MAX_DB - 12.0).abs() < 1e-6);
        assert!((EQ_STEP_DB - 0.5).abs() < 1e-6);

        assert_eq!(
            sanitize_eq_bands([
                f32::NAN,
                f32::INFINITY,
                -25.0,
                25.0,
                -0.0,
                1.0,
                2.0,
                -3.0,
                0.5,
                -0.5
            ]),
            [0.0, 0.0, -12.0, 12.0, 0.0, 1.0, 2.0, -3.0, 0.5, -0.5]
        );
        assert!(eq_bands_are_flat(&[
            0.0, 0.04, -0.04, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0
        ]));
        assert!(!eq_bands_are_flat(&[
            0.0, 0.05, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0
        ]));
        assert!(!eq_bands_are_flat(&[
            f32::NAN,
            0.0,
            0.0,
            0.0,
            0.0,
            0.0,
            0.0,
            0.0,
            0.0,
            0.0
        ]));

        assert_eq!(eq_headroom_trim_db(&[0.0; 10]), 0.0);
        assert_eq!(
            eq_headroom_trim_db(&[-4.0, -1.5, -2.0, -3.0, -6.0, 0.0, 0.0, 0.0, 0.0, 0.0]),
            0.0
        );
        assert_eq!(
            eq_headroom_trim_db(&[5.0, 4.5, 3.0, 1.5, 0.0, 0.0, 0.5, 0.5, 1.0, 1.0]),
            -5.0
        );
        assert_eq!(
            eq_headroom_trim_db(&[20.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0]),
            -12.0
        );

        // Legacy 5-band -> 10-band interpolation check
        let migrated = migrate_eq_bands_5_to_10(&[4.5, 2.5, 0.0, 0.5, 1.0]);
        assert!((migrated[0] - 4.5).abs() <= 0.5);
        assert!((migrated[9] - 1.0).abs() <= 0.5);

        for preset in EqPreset::BUILTIN {
            let curve = preset.bands_db().expect("builtin preset has curve");
            assert_eq!(detect_eq_preset(&curve), preset);
        }
        assert_eq!(
            detect_eq_preset(&[1.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0]),
            EqPreset::Custom
        );
        assert_eq!(EqPreset::Custom.bands_db(), None);

        // AppConfig defaults and legacy TOML compatibility (including 5-band eq_bands_db)
        let default_cfg = AppConfig::default();
        assert!(!default_cfg.eq_enabled);
        assert_eq!(default_cfg.eq_bands_db, [0.0; 10]);
        assert_eq!(default_cfg.eq_preamp_db, 0.0);
        assert_eq!(default_cfg.normalization_mode, NormalizationMode::Off);

        let legacy: AppConfig = toml::from_str("eq_bands_db = [4.0, 2.0, 0.0, 0.0, 1.0]\n")
            .expect("legacy 5-band config should parse");
        assert!(!legacy.eq_enabled);
        assert_eq!(legacy.eq_bands_db[0], 4.0);
        assert_eq!(legacy.eq_bands_db[9], 1.0);

        // Serialization format + roundtrip + sanitization on save & load
        let dir = TempTestDir::new("cfg_eq_norm_roundtrip");
        let cfg_path = dir.path().join("config.toml");
        let custom = AppConfig {
            eq_enabled: true,
            eq_preamp_db: 2.0,
            eq_bands_db: [15.0, -18.0, f32::NAN, 2.5, 1.0, 0.0, -1.0, 0.5, 1.5, 2.0],
            normalization_mode: NormalizationMode::ReplayGainAlbum,
            ..AppConfig::default()
        };
        custom.save_to(&cfg_path).expect("save eq config");
        let saved_toml = std::fs::read_to_string(&cfg_path).expect("read saved config");
        assert!(saved_toml.contains("normalization_mode = \"replaygain_album\""));

        let reloaded = AppConfig::load_from(&cfg_path);
        assert!(reloaded.eq_enabled);
        assert_eq!(reloaded.eq_preamp_db, 2.0);
        assert_eq!(
            reloaded.eq_bands_db,
            [12.0, -12.0, 0.0, 2.5, 1.0, 0.0, -1.0, 0.5, 1.5, 2.0]
        );
        assert_eq!(
            reloaded.normalization_mode,
            NormalizationMode::ReplayGainAlbum
        );

        let dynamic_cfg: AppConfig =
            toml::from_str("normalization_mode = \"dynamic\"\n").expect("parse dynamic");
        assert_eq!(dynamic_cfg.normalization_mode, NormalizationMode::Dynamic);
        let track_cfg: AppConfig =
            toml::from_str("normalization_mode = \"replaygain_track\"\n").expect("parse track");
        assert_eq!(
            track_cfg.normalization_mode,
            NormalizationMode::ReplayGainTrack
        );
    }

    #[test]
    fn audio_device_and_exclusive_defaults_sanitize_and_roundtrip() {
        use super::{sanitize_audio_device, DEFAULT_AUDIO_DEVICE};

        assert_eq!(DEFAULT_AUDIO_DEVICE, "auto");
        assert_eq!(sanitize_audio_device(""), "auto");
        assert_eq!(sanitize_audio_device("   \t\n "), "auto");
        assert_eq!(
            sanitize_audio_device("  alsa/front:CARD=PCH,DEV=0  "),
            "alsa/front:CARD=PCH,DEV=0"
        );

        let default_cfg = AppConfig::default();
        assert_eq!(default_cfg.audio_device, "auto");
        assert!(!default_cfg.audio_exclusive);

        let legacy: AppConfig = toml::from_str("").expect("legacy empty config should parse");
        assert_eq!(legacy.audio_device, "auto");
        assert!(!legacy.audio_exclusive);

        let dir = TempTestDir::new("cfg_audio_output_roundtrip");
        let cfg_path = dir.path().join("config.toml");

        let custom = AppConfig {
            audio_device: "  alsa/hdmi:CARD=PCH,DEV=0  ".to_string(),
            audio_exclusive: true,
            ..AppConfig::default()
        };
        custom.save_to(&cfg_path).expect("save audio output config");
        let saved_toml = std::fs::read_to_string(&cfg_path).expect("read saved config");
        assert!(saved_toml.contains("audio_device = \"alsa/hdmi:CARD=PCH,DEV=0\""));
        assert!(saved_toml.contains("audio_exclusive = true"));

        let reloaded = AppConfig::load_from(&cfg_path);
        assert_eq!(reloaded.audio_device, "alsa/hdmi:CARD=PCH,DEV=0");
        assert!(reloaded.audio_exclusive);

        let blank_device_path = dir.path().join("blank_audio_device.toml");
        std::fs::write(&blank_device_path, "audio_device = \"   \"\n")
            .expect("write blank audio_device");
        let sanitized = AppConfig::load_from(&blank_device_path);
        assert_eq!(sanitized.audio_device, "auto");
    }

    #[test]
    fn custom_eq_preset_name_validation_and_reserved_rejection() {
        use super::{resolve_builtin_eq_preset_bands, sanitize_custom_eq_preset_name, EqPreset};

        assert_eq!(sanitize_custom_eq_preset_name(""), None);
        assert_eq!(sanitize_custom_eq_preset_name("   \t\n "), None);
        assert_eq!(sanitize_custom_eq_preset_name("Bad\nName"), None);
        assert_eq!(sanitize_custom_eq_preset_name(&"a".repeat(49)), None);
        assert_eq!(
            sanitize_custom_eq_preset_name(&format!("  {}  ", "a".repeat(48))),
            Some("a".repeat(48))
        );
        assert_eq!(
            sanitize_custom_eq_preset_name("  Studio Monitors  "),
            Some("Studio Monitors".to_string())
        );

        let reserved_names = [
            "Flat",
            "Harman",
            "Harman Target",
            "Bass Boost",
            "Deep Sub",
            "Vocal",
            "Vocal Clarity",
            "Acoustic",
            "Electronic",
            "Rock",
            "Rock / Metal",
            "Classical",
            "Late Night",
            "Treble Sparkle",
            "Podcast",
            "Custom",
        ];
        for reserved in reserved_names {
            assert_eq!(sanitize_custom_eq_preset_name(reserved), None);
            assert_eq!(
                sanitize_custom_eq_preset_name(&reserved.to_ascii_lowercase()),
                None
            );
            assert_eq!(
                sanitize_custom_eq_preset_name(&format!("  {}  ", reserved.to_ascii_uppercase())),
                None
            );
        }

        let cfg = AppConfig::default();
        assert_eq!(
            cfg.canonical_eq_preset_name("Harman Target"),
            Some("Harman".to_string())
        );
        assert_eq!(
            cfg.canonical_eq_preset_name("harman"),
            Some("Harman".to_string())
        );
        assert_eq!(
            resolve_builtin_eq_preset_bands("harman"),
            EqPreset::Harman.bands_db()
        );
        assert_eq!(
            resolve_builtin_eq_preset_bands("Harman Target"),
            EqPreset::Harman.bands_db()
        );

        assert_eq!(
            resolve_builtin_eq_preset_bands("flat"),
            EqPreset::Flat.bands_db()
        );
        assert_eq!(
            resolve_builtin_eq_preset_bands("  BASS BOOST "),
            EqPreset::BassBoost.bands_db()
        );
        assert_eq!(
            resolve_builtin_eq_preset_bands("Vocal"),
            EqPreset::Vocal.bands_db()
        );
        assert_eq!(
            resolve_builtin_eq_preset_bands("acoustic"),
            EqPreset::Acoustic.bands_db()
        );
        assert_eq!(
            resolve_builtin_eq_preset_bands("ELECTRONIC"),
            EqPreset::Electronic.bands_db()
        );
        assert_eq!(
            resolve_builtin_eq_preset_bands("late night"),
            EqPreset::LateNight.bands_db()
        );
        assert_eq!(resolve_builtin_eq_preset_bands("Custom"), None);
        assert_eq!(resolve_builtin_eq_preset_bands("Unknown"), None);
    }

    #[test]
    fn custom_eq_presets_and_device_auto_eq_lifecycle_and_toml_roundtrip() {
        use super::{CustomEqPreset, EqPreset};

        let default_cfg = AppConfig::default();
        assert!(default_cfg.custom_eq_presets.is_empty());
        assert!(default_cfg.device_auto_eq_enabled);
        assert!(default_cfg.device_eq_profiles.is_empty());

        let legacy: AppConfig = toml::from_str("").expect("legacy empty config should parse");
        assert!(legacy.custom_eq_presets.is_empty());
        assert!(legacy.device_auto_eq_enabled);
        assert!(legacy.device_eq_profiles.is_empty());

        let mut cfg = AppConfig::default();
        assert_eq!(
            cfg.upsert_custom_eq_preset("Flat", [1.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0]),
            None
        );
        assert_eq!(
            cfg.upsert_custom_eq_preset(
                "Custom",
                [1.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0]
            ),
            None
        );

        let inserted = cfg
            .upsert_custom_eq_preset(
                "  Warm Headphones ",
                [25.0, -20.0, f32::NAN, 1.5, -0.0, 0.0, 0.0, 0.0, 0.0, 0.0],
            )
            .expect("valid custom preset");
        assert_eq!(
            inserted,
            CustomEqPreset {
                name: "Warm Headphones".to_string(),
                bands_db: [12.0, -12.0, 0.0, 1.5, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0],
            }
        );
        assert_eq!(cfg.custom_eq_presets.len(), 1);
        assert_eq!(
            cfg.resolve_eq_preset_bands("warm headphones"),
            Some([12.0, -12.0, 0.0, 1.5, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0])
        );

        // Case-insensitive upsert replaces in place and updates casing.
        let updated = cfg
            .upsert_custom_eq_preset(
                "warm headphones",
                [2.0, 1.0, 0.0, -1.0, 0.5, 0.0, 0.0, 0.0, 0.0, 0.0],
            )
            .expect("replace custom preset");
        assert_eq!(updated.name, "warm headphones");
        assert_eq!(cfg.custom_eq_presets.len(), 1);
        assert_eq!(
            cfg.resolve_eq_preset_bands("Warm Headphones"),
            Some([2.0, 1.0, 0.0, -1.0, 0.5, 0.0, 0.0, 0.0, 0.0, 0.0])
        );

        // Device profile binding validation & canonical normalization.
        assert!(!cfg.set_device_eq_profile("   ", Some("Flat")));
        assert!(!cfg.set_device_eq_profile("alsa/dac", Some("Custom")));
        assert!(!cfg.set_device_eq_profile("alsa/dac", Some("Missing")));
        assert!(cfg.set_device_eq_profile("  alsa/dac ", Some("WARM HEADPHONES")));
        assert_eq!(
            cfg.device_eq_profiles.get("alsa/dac").map(String::as_str),
            Some("warm headphones")
        );
        assert_eq!(
            cfg.resolve_auto_eq_for_device("alsa/dac"),
            Some((
                "warm headphones".to_string(),
                [2.0, 1.0, 0.0, -1.0, 0.5, 0.0, 0.0, 0.0, 0.0, 0.0],
                true
            ))
        );

        // Flat binding resolves with should_enable_eq = false.
        assert!(cfg.set_device_eq_profile("alsa/speakers", Some("flat")));
        assert_eq!(
            cfg.device_eq_profiles
                .get("alsa/speakers")
                .map(String::as_str),
            Some("Flat")
        );
        assert_eq!(
            cfg.resolve_auto_eq_for_device("alsa/speakers"),
            Some((
                "Flat".to_string(),
                EqPreset::Flat.bands_db().expect("flat curve"),
                false
            ))
        );

        // Disabling device_auto_eq_enabled suppresses resolution while preserving bindings.
        cfg.device_auto_eq_enabled = false;
        assert_eq!(cfg.resolve_auto_eq_for_device("alsa/dac"), None);
        assert_eq!(cfg.resolve_auto_eq_for_device("alsa/speakers"), None);
        cfg.device_auto_eq_enabled = true;
        assert!(cfg.resolve_auto_eq_for_device("alsa/dac").is_some());

        // TOML save & reload round-trip.
        let dir = TempTestDir::new("cfg_custom_eq_auto_eq");
        let cfg_path = dir.path().join("config.toml");
        cfg.save_to(&cfg_path).expect("save custom eq config");
        let reloaded = AppConfig::load_from(&cfg_path);
        assert_eq!(reloaded.custom_eq_presets, cfg.custom_eq_presets);
        assert_eq!(reloaded.device_auto_eq_enabled, cfg.device_auto_eq_enabled);
        assert_eq!(reloaded.device_eq_profiles, cfg.device_eq_profiles);

        // Deleting a custom preset removes it case-insensitively and prunes stale bindings.
        let mut pruned = reloaded;
        assert!(!pruned.delete_custom_eq_preset("Flat"));
        assert!(!pruned.delete_custom_eq_preset("nonexistent"));
        assert!(pruned.delete_custom_eq_preset("WARM HEADPHONES"));
        assert!(pruned.custom_eq_presets.is_empty());
        assert!(!pruned.device_eq_profiles.contains_key("alsa/dac"));
        assert_eq!(
            pruned
                .device_eq_profiles
                .get("alsa/speakers")
                .map(String::as_str),
            Some("Flat")
        );

        // Blank or None unbinds device.
        assert!(pruned.set_device_eq_profile("alsa/speakers", Some("   ")));
        assert!(!pruned.device_eq_profiles.contains_key("alsa/speakers"));
        assert!(pruned.set_device_eq_profile("alsa/speakers", Some("Vocal")));
        assert!(pruned.set_device_eq_profile("alsa/speakers", None));
        assert!(!pruned.device_eq_profiles.contains_key("alsa/speakers"));
    }

    #[test]
    fn automix_enabled_defaults_false_and_roundtrips() {
        let default_cfg = AppConfig::default();
        assert!(!default_cfg.automix_enabled);

        let legacy: AppConfig = toml::from_str("").expect("legacy empty config should parse");
        assert!(!legacy.automix_enabled);

        let dir = TempTestDir::new("cfg_automix_roundtrip");
        let cfg_path = dir.path().join("config.toml");
        let enabled_cfg = AppConfig {
            automix_enabled: true,
            ..AppConfig::default()
        };
        enabled_cfg.save_to(&cfg_path).expect("save automix config");
        let saved_toml = std::fs::read_to_string(&cfg_path).expect("read saved config");
        assert!(saved_toml.contains("automix_enabled = true"));

        let reloaded = AppConfig::load_from(&cfg_path);
        assert!(reloaded.automix_enabled);
    }

    #[cfg(unix)]
    #[test]
    fn find_binary_in_dir_requires_executable_permissions() {
        use std::os::unix::fs::PermissionsExt as _;

        let dir = TempTestDir::new("bin_exec_perm");
        let bin = dir.path().join("fake-mpv");
        std::fs::write(&bin, b"#!/bin/sh\n").expect("write dummy binary");
        std::fs::set_permissions(&bin, std::fs::Permissions::from_mode(0o644)).expect("chmod 0644");
        assert!(super::find_binary_in_dir(dir.path(), "fake-mpv").is_none());

        std::fs::set_permissions(&bin, std::fs::Permissions::from_mode(0o755)).expect("chmod 0755");
        assert_eq!(super::find_binary_in_dir(dir.path(), "fake-mpv"), Some(bin));
    }
}
