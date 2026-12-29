//! Shared Linux playback session owning transport transitions, recovery, Hi-Fi upgrades, and precache.
//!
//! 1. **Abstractions**: `PlaybackAudioDriver` and `PlaybackStreamSource` decouple the session state
//!    machine from live `mpv` processes and network resolvers so every transition is deterministically testable.
//! 2. **Bounded Channels & Backpressure**:
//!    - Transport commands (`SessionCommand`) travel over a bounded `mpsc` channel and never drop.
//!    - Progress updates (`PlaybackProgress`) travel over a `watch` channel and coalesce to the latest position.
//!    - Terminal, state, and error events (`SessionEvent`) travel over a bounded `mpsc` channel with
//!      non-blocking drops for coalescable updates and bounded send timeouts so slow consumers never stall the actor.
//! 3. **Generation Isolation**: Every play transition advances `PlaybackGeneration` and restarts a single
//!    `PlaybackTaskSet` cancellation tree, rejecting any stale async stream, upgrade, or auto-advance result.
//! 4. **Resilience & Precache**: Owns natural vs. premature track-end detection, per-generation recovery
//!    budgets, Hi-Fi upgrade swaps with base-stream fallback, lookahead next-track precaching, and bounded shutdown.

mod command_events;
mod controls;
mod quality;
#[cfg(test)]
mod tests;

pub use controls::{
    clamp_crossfade_secs, compute_crossfade_entry_volume, compute_crossfade_exit_volume,
    MAX_CROSSFADE_SECS, SLEEP_TIMER_FADE_DURATION,
};

use crate::automix::AutomixService;
use crate::config::{
    sanitize_audio_device, sanitize_eq_bands, sanitize_eq_preamp_db, NormalizationMode,
    DEFAULT_AUDIO_DEVICE, EQ_BAND_COUNT,
};
use crate::player::mpv::{
    is_dac_busy_or_exclusive_error, AudioOutputDevice, MpvController, MpvEvent,
};
use crate::process::LinuxStreamResolver;
use controls::{CrossfadeEntryState, DualOverlapState, PreparedCrossfadeNext, SleepTimerState};
use quality::AudioQualityTracker;
use serde::{Deserialize, Serialize};
use sonata_core::automix::TransitionPlan;
use sonata_core::player::coordinator::{PlaybackCommand, PlaybackCoordinator, PlaybackTransition};
use sonata_core::player::crossfade::CrossfadeDecision;
use sonata_core::player::{
    AudioDeviceKind, BitPerfectState, NextTrackPrecache, PlaybackGeneration, PlaybackState,
    PlaybackTask, PlaybackTaskSet, PrecacheKey, RepeatMode,
};
use sonata_core::providers::hifi::ResolvedStream;
use sonata_core::providers::Track;
use std::future::Future;
use std::pin::Pin;
use std::sync::Arc;
use std::time::{Duration, Instant};
use tokio::sync::{mpsc, oneshot, watch};

/// Bounded command queue depth; callers await capacity so transport commands never drop.
pub const SESSION_COMMAND_CAPACITY: usize = 64;
/// Bounded event queue depth; coalescable updates drop on full queues and critical events time out
/// after [`SESSION_EVENT_SEND_TIMEOUT`] so a stalled receiver cannot deadlock the actor.
pub const SESSION_EVENT_CAPACITY: usize = 128;
/// Bounded internal task completion queue depth inside the session actor.
const INTERNAL_RESULT_CAPACITY: usize = 64;
/// Upper bound spent waiting for a congested event receiver before dropping an event.
const SESSION_EVENT_SEND_TIMEOUT: Duration = Duration::from_millis(100);

/// Error returned when sending a command to a stopped [`PlaybackSession`].
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct SessionClosed;

impl std::fmt::Display for SessionClosed {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("playback session has shut down")
    }
}

impl std::error::Error for SessionClosed {}

/// Result reported when a [`PlaybackSession`] completes shutdown.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ShutdownReport {
    /// `true` when all generation tasks exited cooperatively within the configured shutdown bound.
    pub tasks_joined_cleanly: bool,
}

/// Runtime policy toggles that govern Hi-Fi upgrades and lookahead precaching.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct SessionPolicy {
    pub hifi_substitution: bool,
    pub jiosaavn_enabled: bool,
    pub cache_enabled: bool,
}

impl SessionPolicy {
    pub const fn allows_precache(self) -> bool {
        self.cache_enabled && (self.hifi_substitution || self.jiosaavn_enabled)
    }
}

/// Live input/output audio pipeline telemetry ("Stats for Nerds") emitted by [`PlaybackSession`].
#[derive(Debug, Clone, PartialEq, Eq, Default, Serialize, Deserialize)]
pub struct AudioPipelineTelemetry {
    pub source_label: String,
    pub delivery: String,
    pub codec: Option<String>,
    pub bitrate_kbps: Option<u32>,
    pub input_sample_rate_hz: Option<u32>,
    pub input_bit_depth: Option<u8>,
    pub input_channels: Option<u32>,
    pub output_sample_rate_hz: Option<u32>,
    pub output_bit_depth: Option<u8>,
    pub output_channels: Option<u32>,
    pub resampled: bool,
    pub current_ao: Option<String>,
    pub configured_device: String,
    pub active_device: String,
    pub device_fallback_active: bool,
    pub audio_exclusive: bool,
    pub exclusive_supported: bool,
    #[serde(default)]
    pub bit_perfect_state: BitPerfectState,
    #[serde(default)]
    pub device_kind: AudioDeviceKind,
    #[serde(default)]
    pub dac_contention_notice: Option<String>,
}

/// Live Automix / dual-deck transition telemetry emitted while decks overlap.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct MixingState {
    pub active: bool,
    pub kind: String,
    pub outgoing_title: String,
    pub incoming_title: String,
    pub progress: f32,
    pub duration_secs: f64,
    pub out_bpm: Option<f64>,
    pub in_bpm: Option<f64>,
    pub current_tempo_ratio: f64,
    pub loop_bars: Option<u8>,
}

/// Configuration for spawning a [`PlaybackSession`].
#[derive(Debug, Clone)]
pub struct PlaybackSessionConfig {
    pub client_name: &'static str,
    pub initial_volume: u8,
    pub initial_muted: bool,
    pub initial_shuffle: bool,
    pub initial_repeat: RepeatMode,
    pub initial_gapless: bool,
    pub initial_crossfade_secs: u8,
    pub initial_automix_enabled: bool,
    pub initial_clap_enabled: bool,
    pub initial_discovery_enabled: bool,
    pub initial_hf_auto_update_models: bool,
    pub automix_service: Option<AutomixService>,
    pub initial_eq_enabled: bool,
    pub initial_eq_bands_db: [f32; EQ_BAND_COUNT],
    pub initial_eq_preamp_db: f32,
    pub initial_normalization_mode: NormalizationMode,
    pub initial_audio_device: String,
    pub initial_audio_exclusive: bool,
    pub policy: SessionPolicy,
    pub stale_error_grace: Duration,
    pub shutdown_timeout: Duration,
    pub tick_interval: Duration,
    pub position_steering: bool,
}

impl PlaybackSessionConfig {
    pub fn for_client(client_name: &'static str) -> Self {
        Self {
            client_name,
            initial_volume: 80,
            initial_muted: false,
            initial_shuffle: false,
            initial_repeat: RepeatMode::Off,
            initial_gapless: true,
            initial_crossfade_secs: 0,
            initial_automix_enabled: false,
            initial_clap_enabled: true,
            initial_discovery_enabled: true,
            initial_hf_auto_update_models: true,
            automix_service: None,
            initial_eq_enabled: false,
            initial_eq_bands_db: [0.0; EQ_BAND_COUNT],
            initial_eq_preamp_db: 0.0,
            initial_normalization_mode: NormalizationMode::Off,
            initial_audio_device: DEFAULT_AUDIO_DEVICE.to_string(),
            initial_audio_exclusive: false,
            policy: SessionPolicy {
                hifi_substitution: true,
                jiosaavn_enabled: false,
                cache_enabled: true,
            },
            stale_error_grace: Duration::from_millis(750),
            shutdown_timeout: Duration::from_secs(2),
            tick_interval: Duration::from_millis(250),
            position_steering: true,
        }
    }

    /// Attaches an [`AutomixService`] for beat-aligned dual-deck transition planning.
    pub fn with_automix_service(mut self, service: AutomixService) -> Self {
        self.automix_service = Some(service);
        self
    }

    /// Sets or clears the optional [`AutomixService`].
    pub fn set_automix_service(&mut self, service: Option<AutomixService>) {
        self.automix_service = service;
    }
}

/// Coalesced playback clock and transport progress published over a `watch` channel.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct PlaybackProgress {
    pub generation: PlaybackGeneration,
    pub position_secs: f64,
    pub duration_secs: f64,
    pub playback_speed: f64,
    pub paused: bool,
    pub loading: bool,
    pub anchor_at: Option<Instant>,
}

impl Default for PlaybackProgress {
    fn default() -> Self {
        Self {
            generation: PlaybackGeneration::default(),
            position_secs: 0.0,
            duration_secs: 0.0,
            playback_speed: 1.0,
            paused: true,
            loading: false,
            anchor_at: None,
        }
    }
}

impl PlaybackProgress {
    /// Computes smoothly interpolated playback position clamped to `[0.0, duration_secs]`.
    pub fn interpolated_position(&self) -> f64 {
        let speed = if self.playback_speed.is_finite() && self.playback_speed > 0.0 {
            self.playback_speed
        } else {
            1.0
        };
        let raw = match self.anchor_at {
            Some(at) if !self.paused && !self.loading => {
                self.position_secs + at.elapsed().as_secs_f64() * speed
            }
            _ => self.position_secs,
        };
        if self.duration_secs > 0.0 {
            raw.clamp(0.0, self.duration_secs)
        } else {
            raw.max(0.0)
        }
    }
}

/// Audio backend driver interface implemented by [`MpvController`] and test doubles.
pub trait PlaybackAudioDriver: Send + Sync + 'static {
    fn load_stream(&self, stream: &ResolvedStream);
    fn load_stream_at(&self, stream: &ResolvedStream, start_secs: f64);
    fn stop(&self);
    fn set_paused(&self, paused: bool);
    fn seek_absolute(&self, secs: f64);
    fn set_volume(&self, volume: u8);
    fn set_speed(&self, _speed: f64) {}
    fn set_active_speed(&self, speed: f64) {
        self.set_speed(speed);
    }
    fn set_skip_silence(&self, _enabled: bool) {}
    fn set_gapless(&self, _enabled: bool) {}
    fn set_equalizer(&self, _enabled: bool, _bands_db: [f32; EQ_BAND_COUNT], _preamp_db: f32) {}
    fn set_normalization_mode(&self, _mode: NormalizationMode) {}
    fn set_audio_device(&self, _device: &str) {}
    fn set_audio_exclusive(&self, _enabled: bool) {}
    fn refresh_audio_devices(&self) {}
    fn set_video_mode(
        &self,
        _enabled: bool,
        _url: Option<String>,
        _headers: Vec<(String, String)>,
        _seek_secs: Option<f64>,
    ) -> Pin<Box<dyn Future<Output = Result<(), String>> + Send + '_>> {
        Box::pin(async { Ok(()) })
    }
    fn supports_dual_deck(&self) -> bool {
        false
    }
    fn prepare_secondary_deck(
        &self,
    ) -> Pin<Box<dyn Future<Output = Result<(), String>> + Send + '_>> {
        Box::pin(async { Ok(()) })
    }
    fn teardown_secondary_deck(&self) -> Pin<Box<dyn Future<Output = ()> + Send + '_>> {
        Box::pin(async {})
    }
    fn start_overlap_next(
        &self,
        _stream: &ResolvedStream,
        _initial_volume: u8,
    ) -> Pin<Box<dyn Future<Output = Result<(), String>> + Send + '_>> {
        Box::pin(async { Err("dual-deck overlap unsupported".to_string()) })
    }
    fn start_overlap_next_at(
        &self,
        stream: &ResolvedStream,
        initial_volume: u8,
        _start_secs: f64,
    ) -> Pin<Box<dyn Future<Output = Result<(), String>> + Send + '_>> {
        self.start_overlap_next(stream, initial_volume)
    }
    fn set_outgoing_volume(&self, _volume: u8) {}
    fn set_outgoing_paused(&self, _paused: bool) {}
    fn set_outgoing_ab_loop(&self, _start_secs: Option<f64>, _end_secs: Option<f64>) {}
    fn stop_outgoing(&self) {}
    fn shutdown(&self) -> Pin<Box<dyn Future<Output = ()> + Send + '_>>;
}

impl PlaybackAudioDriver for MpvController {
    fn load_stream(&self, stream: &ResolvedStream) {
        MpvController::load_stream(self, stream);
    }

    fn load_stream_at(&self, stream: &ResolvedStream, start_secs: f64) {
        MpvController::load_stream_at(self, stream, start_secs);
    }

    fn stop(&self) {
        MpvController::stop(self);
    }

    fn set_paused(&self, paused: bool) {
        MpvController::set_paused(self, paused);
    }

    fn seek_absolute(&self, secs: f64) {
        MpvController::seek_absolute(self, secs);
    }

    fn set_volume(&self, volume: u8) {
        MpvController::set_volume(self, volume);
    }

    fn set_speed(&self, speed: f64) {
        MpvController::set_speed(self, speed);
    }

    fn set_skip_silence(&self, enabled: bool) {
        MpvController::set_skip_silence(self, enabled);
    }

    fn set_gapless(&self, enabled: bool) {
        MpvController::set_gapless(self, enabled);
    }

    fn set_equalizer(&self, enabled: bool, bands_db: [f32; EQ_BAND_COUNT], preamp_db: f32) {
        MpvController::set_equalizer(self, enabled, bands_db, preamp_db);
    }

    fn set_normalization_mode(&self, mode: NormalizationMode) {
        MpvController::set_normalization_mode(self, mode);
    }

    fn set_audio_device(&self, device: &str) {
        MpvController::set_audio_device(self, device);
    }

    fn set_audio_exclusive(&self, enabled: bool) {
        MpvController::set_audio_exclusive(self, enabled);
    }

    fn refresh_audio_devices(&self) {
        MpvController::refresh_audio_devices(self);
    }

    fn set_video_mode(
        &self,
        enabled: bool,
        url: Option<String>,
        headers: Vec<(String, String)>,
        seek_secs: Option<f64>,
    ) -> Pin<Box<dyn Future<Output = Result<(), String>> + Send + '_>> {
        Box::pin(async move {
            MpvController::set_video_mode(self, enabled, url, headers, seek_secs)
                .await
                .map_err(|err| err.to_string())
        })
    }

    fn shutdown(&self) -> Pin<Box<dyn Future<Output = ()> + Send + '_>> {
        Box::pin(MpvController::shutdown(self))
    }
}

/// No-op audio driver used when `mpv` is unavailable at startup.
#[derive(Debug, Default)]
pub struct NoopAudioDriver;

impl PlaybackAudioDriver for NoopAudioDriver {
    fn load_stream(&self, _stream: &ResolvedStream) {}
    fn load_stream_at(&self, _stream: &ResolvedStream, _start_secs: f64) {}
    fn stop(&self) {}
    fn set_paused(&self, _paused: bool) {}
    fn seek_absolute(&self, _secs: f64) {}
    fn set_volume(&self, _volume: u8) {}
    fn shutdown(&self) -> Pin<Box<dyn Future<Output = ()> + Send + '_>> {
        Box::pin(async {})
    }
}

/// Stream resolution interface implemented by [`LinuxStreamResolver`] and test doubles.
pub trait PlaybackStreamSource: Send + Sync + 'static {
    fn resolve_fast(
        &self,
        track: Track,
    ) -> Pin<Box<dyn Future<Output = Result<ResolvedStream, String>> + Send>>;

    fn resolve_recovery(
        &self,
        track: Track,
    ) -> Pin<Box<dyn Future<Output = Result<ResolvedStream, String>> + Send>>;

    fn resolve_hifi_upgrade(
        &self,
        track: Track,
        current: ResolvedStream,
        allow_hifi: bool,
    ) -> Pin<Box<dyn Future<Output = Option<ResolvedStream>> + Send>>;

    fn precache_hifi_audio(
        &self,
        track: Track,
        allow_hifi: bool,
    ) -> Pin<Box<dyn Future<Output = Option<ResolvedStream>> + Send>>;

    fn needs_hifi_upgrade(&self, badge: &str, url: &str) -> bool {
        LinuxStreamResolver::needs_hifi_upgrade(badge, url)
    }
}

impl PlaybackStreamSource for LinuxStreamResolver {
    fn resolve_fast(
        &self,
        track: Track,
    ) -> Pin<Box<dyn Future<Output = Result<ResolvedStream, String>> + Send>> {
        let resolver = self.clone();
        Box::pin(async move {
            resolver
                .resolve_fast(&track)
                .await
                .map_err(|err| err.to_string())
        })
    }

    fn resolve_recovery(
        &self,
        track: Track,
    ) -> Pin<Box<dyn Future<Output = Result<ResolvedStream, String>> + Send>> {
        let resolver = self.clone();
        Box::pin(async move {
            resolver
                .resolve_recovery(&track)
                .await
                .map_err(|err| err.to_string())
        })
    }

    fn resolve_hifi_upgrade(
        &self,
        track: Track,
        current: ResolvedStream,
        allow_hifi: bool,
    ) -> Pin<Box<dyn Future<Output = Option<ResolvedStream>> + Send>> {
        let resolver = self.clone();
        Box::pin(async move {
            resolver
                .resolve_hifi_upgrade(&track, &current, allow_hifi)
                .await
        })
    }

    fn precache_hifi_audio(
        &self,
        track: Track,
        allow_hifi: bool,
    ) -> Pin<Box<dyn Future<Output = Option<ResolvedStream>> + Send>> {
        let resolver = self.clone();
        Box::pin(async move { resolver.precache_hifi_audio(&track, allow_hifi).await })
    }
}

/// Typed commands accepted by [`PlaybackSessionHandle`] over a bounded channel.
pub enum SessionCommand {
    /// Restores a previously persisted queue and paused resume position on cold start.
    RestoreQueue {
        tracks: Vec<Track>,
        current_index: Option<usize>,
        history: Vec<usize>,
        position_secs: f64,
        stream_badge: String,
    },
    /// Exports a bounded, credential-free persistence snapshot of live session state.
    SnapshotPersistence(
        oneshot::Sender<Option<crate::player::persistence::PersistedPlaybackSession>>,
    ),
    /// Replaces the active queue and starts playback at `start_index`.
    PlayQueue {
        tracks: Vec<Track>,
        start_index: usize,
        push_history: bool,
    },
    /// Plays an existing queue entry by index.
    PlayIndex { index: usize, push_history: bool },
    /// Inserts a track directly after the current entry (or starts playing it if the queue is empty).
    PlayTrackNext(Track),
    /// Appends a track to the end of the queue.
    AddTrackToQueue(Track),
    /// Removes a non-playing entry from the queue.
    RemoveFromQueue(usize),
    /// Reorders an entry inside the queue while keeping `current_index` aligned.
    MoveQueueItem { from: usize, to: usize },
    /// Clears all upcoming/non-current entries from the queue.
    ClearQueue,
    /// Shuffles all non-current entries in the queue, moving the current track to index 0.
    ShuffleQueue,
    /// Updates a track's artwork URL inside the session queue after cover enrichment.
    UpdateTrackThumbnail { track_id: String, url: String },
    /// Updates a track's liked flag inside the session-owned queue.
    UpdateTrackLiked { track_id: String, liked: bool },
    /// Clears all track liked flags inside the session-owned queue (e.g. on sign-out).
    ClearTrackLikes,
    /// Sets explicit pause state.
    SetPaused(bool),
    /// Toggles pause state.
    TogglePause,
    /// Stops playback and cancels in-flight generation and precache tasks.
    Stop,
    /// Advances to the next track according to shuffle/repeat policy.
    Next,
    /// Returns to the previous track from history or index; optionally restarts current track first.
    Previous { restart_if_after_secs: Option<f64> },
    /// Seeks to an absolute timestamp clamped to `[0.0, duration]`.
    SeekAbsolute(f64),
    /// Seeks relative to the current interpolated position, clamped to `[0.0, duration]`.
    SeekRelative(f64),
    /// Sets volume (`0..=100`) and unmutes.
    SetVolume(u8),
    /// Sets explicit mute state without losing configured volume.
    SetMuted(bool),
    /// Toggles mute state.
    ToggleMute,
    /// Sets explicit shuffle mode.
    SetShuffle(bool),
    /// Toggles shuffle mode.
    ToggleShuffle,
    /// Sets explicit repeat mode.
    SetRepeat(RepeatMode),
    /// Cycles repeat mode (`Off -> All -> One -> Off`).
    CycleRepeat,
    /// Sets playback speed multiplier clamped to `0.5..=2.0`.
    SetPlaybackSpeed(f64),
    /// Enables or disables silence skipping (`af` filter; auto-disabled while video mode is active).
    SetSkipSilence(bool),
    /// Enables or disables gapless audio transitions (`gapless-audio=yes/no`).
    SetGapless(bool),
    /// Sets smooth audio crossfade ramp duration (`0..=12` seconds; automatically bypassed in Video mode).
    SetCrossfade(u8),
    /// Enables or disables beat-aligned ONNX Automix transitions.
    SetAutomix(bool),
    /// Enables or disables CLAP audio embeddings and taste clustering.
    SetClap(bool),
    /// Enables or disables Discovery Mix candidate sync and lazy resolution.
    SetDiscovery(bool),
    /// Enables or disables automatic Hugging Face ONNX model updates.
    SetHfAutoUpdate(bool),
    /// Configures the 10-band parametric equalizer (`31 Hz` .. `16 kHz`).
    SetEqualizer {
        enabled: bool,
        bands_db: [f32; EQ_BAND_COUNT],
    },
    /// Configures only the equalizer preamp trim (`-12.0..=+12.0 dB`).
    SetEqualizerPreamp(f32),
    /// Configures audio loudness normalization (`Off`, `ReplayGainTrack`, `ReplayGainAlbum`, or `Dynamic`).
    SetNormalizationMode(NormalizationMode),
    /// Selects the active `mpv` audio output device (or `"auto"`).
    SetAudioDevice(String),
    /// Enables or disables `mpv` exclusive hardware audio mode.
    SetAudioExclusive(bool),
    /// Requests a live refresh of the `mpv` audio output device list.
    RefreshAudioDevices,
    /// Arms or cancels a sleep timer (`Some(secs)` fades volume smoothly over 5 seconds before pausing and restoring volume).
    SetSleepTimer(Option<u64>),
    /// Switches between audio-only (`--no-video`) and video (`--vid=auto`) playback, preserving position and headers.
    SetVideoMode {
        enabled: bool,
        url: Option<String>,
        headers: Vec<(String, String)>,
        seek_secs: Option<f64>,
    },
    /// Updates Hi-Fi/JioSaavn/cache policy and optionally triggers an immediate upgrade check.
    UpdatePolicy {
        policy: SessionPolicy,
        trigger_upgrade: bool,
    },
    /// Swaps the underlying stream resolver (for example after browser sign-in refreshes cookies).
    UpdateStreamSource(Arc<dyn PlaybackStreamSource>),
    /// Cancels all tasks, waits up to `shutdown_timeout`, shuts down the audio driver, and replies.
    Shutdown(oneshot::Sender<ShutdownReport>),
}

/// Precache lifecycle notifications emitted as part of [`SessionEvent::PrecacheUpdated`].
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PrecacheNotice {
    Scheduled,
    Cancelled,
    Ready,
    Adopted,
    Failed,
}

/// Localized queue status notices emitted as part of [`SessionEvent::QueueChanged`].
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum QueueStatusNotice {
    PlayingNext(String),
    AddedToQueue(String),
    ClearedUpcoming,
    ShuffledQueue,
}

/// Typed badge classification emitted as part of [`SessionEvent::PlaybackError`].
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PlaybackErrorBadge {
    StreamError,
    Error,
}

/// Terminal, state-transition, and error events emitted by [`PlaybackSession`].
#[allow(clippy::large_enum_variant)]
#[derive(Debug, Clone)]
pub enum SessionEvent {
    SessionRestored {
        queue: Vec<Track>,
        current_index: Option<usize>,
        history: Vec<usize>,
        position_secs: f64,
        stream_badge: String,
    },
    QueueChanged {
        queue: Vec<Track>,
        current_index: Option<usize>,
        status: Option<QueueStatusNotice>,
    },
    TrackTransition {
        generation: PlaybackGeneration,
        index: usize,
        track: Track,
        prepared: bool,
    },
    PreparingNextTrack {
        generation: PlaybackGeneration,
        track: Track,
    },
    StreamLoaded {
        generation: PlaybackGeneration,
        track_id: String,
        stream: ResolvedStream,
        is_retry: bool,
        resume_at: f64,
    },
    PlaybackStarted {
        generation: PlaybackGeneration,
        track: Track,
        badge: String,
        first_audio_ms: Option<u128>,
        was_initial_start: bool,
    },
    AudioQualityUpdated {
        generation: PlaybackGeneration,
        track_id: String,
        badge: String,
        codec: Option<String>,
        bitrate_kbps: Option<u32>,
        sample_rate_hz: Option<u32>,
        bit_depth: Option<u8>,
    },
    PausedChanged {
        generation: PlaybackGeneration,
        paused: bool,
        position_secs: f64,
    },
    Seeked {
        generation: PlaybackGeneration,
        position_secs: f64,
    },
    DurationChanged {
        generation: PlaybackGeneration,
        track_id: String,
        duration_secs: f64,
        updated_track: Option<Track>,
    },
    UpgradeStarted {
        generation: PlaybackGeneration,
        track_id: String,
    },
    StreamUpgraded {
        generation: PlaybackGeneration,
        track_id: String,
        stream: ResolvedStream,
        resume_at: f64,
    },
    UpgradeUnavailable {
        generation: PlaybackGeneration,
        track_id: String,
    },
    UpgradeFallback {
        generation: PlaybackGeneration,
        track_id: String,
        stream: ResolvedStream,
        resume_at: f64,
        error: String,
    },
    RecoveryStarted {
        generation: PlaybackGeneration,
        track: Track,
        error: String,
    },
    TrackEnded {
        generation: PlaybackGeneration,
        track_id: String,
        advancing: bool,
    },
    QueueFinished {
        generation: PlaybackGeneration,
    },
    Stopped {
        generation: PlaybackGeneration,
    },
    PlaybackError {
        generation: PlaybackGeneration,
        track_id: Option<String>,
        error: String,
        badge: PlaybackErrorBadge,
    },
    ModeChanged {
        shuffle: bool,
        repeat: RepeatMode,
        volume: u8,
        muted: bool,
    },
    PlaybackOptionsChanged {
        playback_speed: f64,
        skip_silence: bool,
        video_mode: bool,
        sleep_timer_remaining_secs: Option<u64>,
    },
    PrecacheUpdated {
        generation: PlaybackGeneration,
        next_track_id: String,
        notice: PrecacheNotice,
    },
    AudioDevicesUpdated {
        devices: Vec<AudioOutputDevice>,
        active_device: String,
        fallback_active: bool,
    },
    AudioPipelineUpdated(AudioPipelineTelemetry),
    MixingStateChanged(Option<MixingState>),
}

/// Cloneable client handle for commanding a running [`PlaybackSession`] and reading coalesced progress.
#[derive(Clone)]
pub struct PlaybackSessionHandle {
    cmd_tx: mpsc::Sender<SessionCommand>,
    progress_rx: watch::Receiver<PlaybackProgress>,
}

impl PlaybackSessionHandle {
    /// Sends a command without dropping, awaiting bounded channel capacity when congested.
    pub async fn send(&self, cmd: SessionCommand) -> Result<(), SessionClosed> {
        self.cmd_tx.send(cmd).await.map_err(|_| SessionClosed)
    }

    /// Returns a watch receiver for coalesced playback position/progress updates.
    pub fn progress_rx(&self) -> watch::Receiver<PlaybackProgress> {
        self.progress_rx.clone()
    }

    /// Returns the latest coalesced playback progress snapshot.
    pub fn progress(&self) -> PlaybackProgress {
        *self.progress_rx.borrow()
    }

    /// Snapshots the live playback queue, history, and interpolated position for persistence.
    pub async fn snapshot_persistence(
        &self,
    ) -> Option<crate::player::persistence::PersistedPlaybackSession> {
        let (tx, rx) = oneshot::channel();
        if self
            .cmd_tx
            .send(SessionCommand::SnapshotPersistence(tx))
            .await
            .is_err()
        {
            return None;
        }
        tokio::time::timeout(Duration::from_millis(500), rx)
            .await
            .ok()?
            .ok()
            .flatten()
    }

    /// Requests bounded graceful shutdown and awaits completion of the session actor.
    pub async fn shutdown(&self) -> ShutdownReport {
        let (ack_tx, ack_rx) = oneshot::channel();
        if self
            .cmd_tx
            .send(SessionCommand::Shutdown(ack_tx))
            .await
            .is_err()
        {
            return ShutdownReport {
                tasks_joined_cleanly: true,
            };
        }
        tokio::time::timeout(Duration::from_millis(1500), ack_rx)
            .await
            .ok()
            .and_then(|res| res.ok())
            .unwrap_or(ShutdownReport {
                tasks_joined_cleanly: false,
            })
    }
}

/// Spawned session bundle containing the command handle and bounded event stream.
pub struct PlaybackSession {
    pub handle: PlaybackSessionHandle,
    pub events: mpsc::Receiver<SessionEvent>,
}

impl PlaybackSession {
    /// Spawns a Linux playback session actor on the current Tokio runtime.
    pub fn spawn(
        config: PlaybackSessionConfig,
        driver: Arc<dyn PlaybackAudioDriver>,
        source: Arc<dyn PlaybackStreamSource>,
        mpv_rx: mpsc::Receiver<MpvEvent>,
    ) -> Self {
        let (cmd_tx, cmd_rx) = mpsc::channel(SESSION_COMMAND_CAPACITY);
        let (event_tx, event_rx) = mpsc::channel(SESSION_EVENT_CAPACITY);
        let (progress_tx, progress_rx) = watch::channel(PlaybackProgress::default());

        let actor = SessionActor::new(config, driver, source, event_tx, progress_tx);
        tokio::spawn(actor.run(cmd_rx, mpv_rx));

        Self {
            handle: PlaybackSessionHandle {
                cmd_tx,
                progress_rx,
            },
            events: event_rx,
        }
    }

    /// Returns whether a reported track end occurred near the end of the track duration.
    pub fn is_natural_track_end(position_secs: f64, duration_secs: f64) -> bool {
        if duration_secs <= 0.0 {
            return false;
        }
        position_secs >= (duration_secs - 2.5).max(0.0)
    }

    /// Returns whether a track-end signal is stale relative to a recent stream load.
    pub fn should_ignore_stale_track_end(
        loading_track: bool,
        stream_loaded_at: Option<Instant>,
        grace_elapsed: Duration,
    ) -> bool {
        loading_track || stream_loaded_at.is_none_or(|loaded| loaded.elapsed() < grace_elapsed)
    }

    /// Returns whether recovery budget remains for the active playback generation.
    pub fn should_attempt_recovery(
        retried_generation: Option<PlaybackGeneration>,
        generation: PlaybackGeneration,
    ) -> bool {
        retried_generation != Some(generation)
    }
}

enum InternalResult {
    StreamReady {
        generation: PlaybackGeneration,
        track_id: String,
        stream: ResolvedStream,
    },
    StreamError {
        generation: PlaybackGeneration,
        track_id: String,
        error: String,
    },
    StreamUpgrade {
        generation: PlaybackGeneration,
        track_id: String,
        stream: ResolvedStream,
    },
    UpgradeFinished {
        generation: PlaybackGeneration,
        track_id: String,
    },
    NextTrackPrepared {
        generation: PlaybackGeneration,
        index: usize,
        track_id: String,
        result: Result<ResolvedStream, String>,
    },
    CrossfadeNextPrepared {
        generation: PlaybackGeneration,
        next_index: usize,
        track_id: String,
        result: Result<ResolvedStream, String>,
    },
    AutomixPlanReady {
        generation: PlaybackGeneration,
        next_index: usize,
        track_id: String,
        plan: TransitionPlan,
    },
    LocalFileSize {
        generation: PlaybackGeneration,
        track_id: String,
        bytes: u64,
    },
}

struct SessionActor {
    config: PlaybackSessionConfig,
    driver: Arc<dyn PlaybackAudioDriver>,
    source: Arc<dyn PlaybackStreamSource>,
    event_tx: mpsc::Sender<SessionEvent>,
    progress_tx: watch::Sender<PlaybackProgress>,
    internal_tx: mpsc::Sender<InternalResult>,
    internal_rx: mpsc::Receiver<InternalResult>,

    playback: PlaybackState,
    muted: bool,
    playback_speed: f64,
    skip_silence_pref: bool,
    gapless_enabled: bool,
    crossfade_secs: u8,
    automix_enabled: bool,
    clap_enabled: bool,
    discovery_enabled: bool,
    hf_auto_update_models: bool,
    automix_service: Option<AutomixService>,
    eq_enabled: bool,
    eq_bands_db: [f32; EQ_BAND_COUNT],
    eq_preamp_db: f32,
    normalization_mode: NormalizationMode,
    configured_audio_device: String,
    active_audio_device: String,
    device_fallback_active: bool,
    audio_exclusive: bool,
    dac_contention_notice: Option<String>,
    available_audio_devices: Vec<AudioOutputDevice>,
    current_ao: Option<String>,
    output_sample_rate_hz: Option<u32>,
    output_bit_depth: Option<u8>,
    output_channels: Option<u32>,
    last_emitted_devices: Option<(Vec<AudioOutputDevice>, String, bool)>,
    last_emitted_pipeline: Option<AudioPipelineTelemetry>,
    crossfade_exit_active: bool,
    crossfade_pending_entry: bool,
    crossfade_last_exit_vol: Option<u8>,
    crossfade_entry: Option<CrossfadeEntryState>,
    prepared_crossfade_next: Option<PreparedCrossfadeNext>,
    dual_overlap: Option<DualOverlapState>,
    video_mode: bool,
    preserve_paused_on_restart: bool,
    pre_video_audio_stream: Option<ResolvedStream>,
    sleep_timer: Option<SleepTimerState>,
    audio_quality: AudioQualityTracker,
    generation: PlaybackGeneration,
    retried_generation: Option<PlaybackGeneration>,
    upgrade_started_generation: Option<PlaybackGeneration>,
    upgrading_quality: bool,
    awaiting_playback_start: bool,
    stream_loaded_at: Option<Instant>,
    play_requested_at: Option<Instant>,
    pos_anchor: Option<(f64, Instant)>,

    playback_tasks: PlaybackTaskSet,
    next_precache: NextTrackPrecache,
    next_prefetch_task: Option<(PrecacheKey, PlaybackTask<Option<ResolvedStream>>)>,
    adopted_prefetch_task: Option<(String, PlaybackTask<Option<ResolvedStream>>)>,
    pending_auto_advance: Option<(PlaybackGeneration, String)>,
    pending_restore_position_secs: Option<(String, f64)>,
}

impl SessionActor {
    fn new(
        config: PlaybackSessionConfig,
        driver: Arc<dyn PlaybackAudioDriver>,
        source: Arc<dyn PlaybackStreamSource>,
        event_tx: mpsc::Sender<SessionEvent>,
        progress_tx: watch::Sender<PlaybackProgress>,
    ) -> Self {
        let mut playback = PlaybackState::new(config.initial_volume.min(100));
        playback.shuffle = config.initial_shuffle;
        playback.repeat = config.initial_repeat;
        let muted = config.initial_muted;
        let gapless_enabled = config.initial_gapless;
        let crossfade_secs = clamp_crossfade_secs(config.initial_crossfade_secs);
        let automix_enabled = config.initial_automix_enabled;
        let clap_enabled = config.initial_clap_enabled;
        let discovery_enabled = config.initial_discovery_enabled;
        let hf_auto_update_models = config.initial_hf_auto_update_models;
        let automix_service = config.automix_service.clone();
        let eq_enabled = config.initial_eq_enabled;
        let eq_bands_db = sanitize_eq_bands(config.initial_eq_bands_db);
        let eq_preamp_db = sanitize_eq_preamp_db(config.initial_eq_preamp_db);
        let normalization_mode = config.initial_normalization_mode;
        let configured_audio_device = sanitize_audio_device(&config.initial_audio_device);
        let audio_exclusive = config.initial_audio_exclusive;
        driver.set_gapless(gapless_enabled);
        if audio_exclusive {
            driver.set_equalizer(false, [0.0; EQ_BAND_COUNT], 0.0);
            driver.set_normalization_mode(NormalizationMode::Off);
            driver.set_skip_silence(false);
            driver.set_speed(1.0);
        } else {
            driver.set_equalizer(eq_enabled, eq_bands_db, eq_preamp_db);
            driver.set_normalization_mode(normalization_mode);
        }
        driver.set_audio_device(&configured_audio_device);
        driver.set_audio_exclusive(audio_exclusive);
        if muted {
            driver.set_volume(0);
        }
        let (internal_tx, internal_rx) = mpsc::channel(INTERNAL_RESULT_CAPACITY);

        Self {
            config,
            driver,
            source,
            event_tx,
            progress_tx,
            internal_tx,
            internal_rx,
            playback,
            muted,
            playback_speed: 1.0,
            skip_silence_pref: false,
            gapless_enabled,
            crossfade_secs,
            automix_enabled,
            clap_enabled,
            discovery_enabled,
            hf_auto_update_models,
            automix_service,
            eq_enabled,
            eq_bands_db,
            eq_preamp_db,
            normalization_mode,
            configured_audio_device: configured_audio_device.clone(),
            active_audio_device: configured_audio_device,
            device_fallback_active: false,
            audio_exclusive,
            dac_contention_notice: None,
            available_audio_devices: Vec::new(),
            current_ao: None,
            output_sample_rate_hz: None,
            output_bit_depth: None,
            output_channels: None,
            last_emitted_devices: None,
            last_emitted_pipeline: None,
            crossfade_exit_active: false,
            crossfade_pending_entry: false,
            crossfade_last_exit_vol: None,
            crossfade_entry: None,
            prepared_crossfade_next: None,
            dual_overlap: None,
            video_mode: false,
            preserve_paused_on_restart: false,
            pre_video_audio_stream: None,
            sleep_timer: None,
            audio_quality: AudioQualityTracker::default(),
            generation: PlaybackGeneration::default(),
            retried_generation: None,
            upgrade_started_generation: None,
            upgrading_quality: false,
            awaiting_playback_start: false,
            stream_loaded_at: None,
            play_requested_at: None,
            pos_anchor: None,
            playback_tasks: PlaybackTaskSet::default(),
            next_precache: NextTrackPrecache::default(),
            next_prefetch_task: None,
            adopted_prefetch_task: None,
            pending_auto_advance: None,
            pending_restore_position_secs: None,
        }
    }

    async fn run(
        mut self,
        mut cmd_rx: mpsc::Receiver<SessionCommand>,
        mut mpv_rx: mpsc::Receiver<MpvEvent>,
    ) {
        let mut tick = tokio::time::interval(self.config.tick_interval);
        tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
        let mut overlap_tick = tokio::time::interval(Duration::from_millis(50));
        overlap_tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);

        loop {
            let active_play = !self.playback.paused
                && !self.playback.loading_track
                && self.playback.current_track().is_some();
            let has_sleep_timer = self.sleep_timer.is_some();
            let overlap_active = self.dual_overlap.is_some() && !self.playback.paused;

            tokio::select! {
                biased;

                cmd = cmd_rx.recv() => {
                    let Some(cmd) = cmd else {
                        let _ = self.shutdown().await;
                        break;
                    };
                    if let SessionCommand::Shutdown(ack) = cmd {
                        let report = self.shutdown().await;
                        let _ = ack.send(report);
                        break;
                    }
                    self.handle_command(cmd).await;
                }
                Some(res) = self.internal_rx.recv() => {
                    self.handle_internal_result(res).await;
                }
                Some(mev) = mpv_rx.recv() => {
                    self.handle_mpv_event(mev).await;
                }
                _ = overlap_tick.tick(), if overlap_active => {
                    self.tick_dual_overlap().await;
                }
                _ = tick.tick(), if active_play || has_sleep_timer => {
                    if active_play {
                        self.tick_playback().await;
                    }
                    if self.sleep_timer.is_some() {
                        self.tick_sleep_timer().await;
                    }
                }
            }
        }
    }

    async fn emit(&self, event: SessionEvent) {
        match self.event_tx.try_send(event) {
            Ok(()) | Err(mpsc::error::TrySendError::Closed(_)) => {}
            Err(mpsc::error::TrySendError::Full(event)) => {
                if matches!(
                    event,
                    SessionEvent::AudioQualityUpdated { .. }
                        | SessionEvent::AudioDevicesUpdated { .. }
                        | SessionEvent::AudioPipelineUpdated(_)
                        | SessionEvent::PrecacheUpdated { .. }
                        | SessionEvent::DurationChanged { .. }
                        | SessionEvent::Seeked { .. }
                        | SessionEvent::MixingStateChanged(Some(_))
                ) {
                    tracing::debug!(
                        event = "session_event_coalesced_drop",
                        client = self.config.client_name,
                        "dropped coalescable session event because receiver queue is full"
                    );
                    return;
                }
                match tokio::time::timeout(SESSION_EVENT_SEND_TIMEOUT, self.event_tx.send(event))
                    .await
                {
                    Ok(Ok(())) | Ok(Err(_)) => {}
                    Err(_) => {
                        tracing::warn!(
                            event = "session_event_dropped",
                            client = self.config.client_name,
                            "playback session event receiver stalled; dropped event after timeout"
                        );
                    }
                }
            }
        }
    }

    fn publish_progress(&self) {
        let (position_secs, anchor_at) = match self.pos_anchor {
            Some((base, at)) if !self.playback.paused && !self.playback.loading_track => {
                (base, Some(at))
            }
            _ => (self.playback.position_secs, None),
        };
        self.progress_tx.send_replace(PlaybackProgress {
            generation: self.generation,
            position_secs,
            duration_secs: self.playback.duration_secs,
            playback_speed: self.playback_speed,
            paused: self.playback.paused,
            loading: self.playback.loading_track,
            anchor_at,
        });
    }

    fn interpolated_position(&self) -> f64 {
        let raw = match self.pos_anchor {
            Some((base, at)) if !self.playback.paused && !self.playback.loading_track => {
                base + at.elapsed().as_secs_f64() * self.playback_speed
            }
            _ => self.playback.position_secs,
        };
        if self.playback.duration_secs > 0.0 {
            raw.clamp(0.0, self.playback.duration_secs)
        } else {
            raw.max(0.0)
        }
    }

    async fn stop_playback(&mut self) {
        self.generation.advance();
        self.playback_tasks.restart();
        self.prepared_crossfade_next = None;
        self.cancel_crossfade(true).await;
        if let Some((key, task)) = self.next_prefetch_task.take() {
            task.abort();
            self.emit(SessionEvent::PrecacheUpdated {
                generation: self.generation,
                next_track_id: key.next_track_id,
                notice: PrecacheNotice::Cancelled,
            })
            .await;
        }
        if let Some((_, task)) = self.adopted_prefetch_task.take() {
            task.abort();
        }
        self.next_precache.take();
        self.pending_auto_advance = None;
        self.pending_restore_position_secs = None;
        self.awaiting_playback_start = false;
        self.preserve_paused_on_restart = false;
        self.pre_video_audio_stream = None;
        self.stream_loaded_at = None;
        self.upgrade_started_generation = None;
        self.upgrading_quality = false;
        self.audio_quality = AudioQualityTracker::default();
        self.playback.paused = true;
        self.playback.loading_track = false;
        self.playback.position_secs = 0.0;
        self.playback.stream_badge.clear();
        self.pos_anchor = None;
        self.driver.stop();
        self.publish_progress();
        self.maybe_emit_audio_pipeline().await;
        self.emit(SessionEvent::Stopped {
            generation: self.generation,
        })
        .await;
    }

    async fn play_index_with_stream(
        &mut self,
        index: usize,
        push_history: bool,
        prepared_stream: Option<ResolvedStream>,
    ) {
        let resume_pos = self.playback.queue.get(index).and_then(|track| {
            self.pending_restore_position_secs
                .as_ref()
                .and_then(|(id, secs)| (id == &track.id && *secs >= 0.05).then_some(*secs))
        });
        let Some(transition) = PlaybackCoordinator::apply(
            &mut self.playback,
            PlaybackCommand::Play {
                index,
                push_history,
            },
        ) else {
            return;
        };
        if let Some(secs) = resume_pos {
            self.playback.position_secs = secs;
        }
        if prepared_stream.is_none() {
            self.crossfade_pending_entry = false;
        }
        self.start_play_transition(transition, prepared_stream)
            .await;
    }

    async fn start_play_transition(
        &mut self,
        transition: PlaybackTransition,
        prepared_stream: Option<ResolvedStream>,
    ) {
        let PlaybackTransition::Play { index, track, .. } = transition else {
            return;
        };
        self.playback_tasks.restart();
        self.prepared_crossfade_next = None;
        if let Some((key, task)) = self.next_prefetch_task.take() {
            task.abort();
            self.emit(SessionEvent::PrecacheUpdated {
                generation: self.generation,
                next_track_id: key.next_track_id,
                notice: PrecacheNotice::Cancelled,
            })
            .await;
        }
        let adopted_for_track = self
            .adopted_prefetch_task
            .as_ref()
            .is_some_and(|(track_id, _)| track_id == &track.id);
        if !adopted_for_track {
            if let Some((_, task)) = self.adopted_prefetch_task.take() {
                task.abort();
            }
        }
        self.next_precache.take();
        self.pos_anchor = None;
        self.stream_loaded_at = None;
        self.retried_generation = None;
        self.upgrade_started_generation = None;
        self.upgrading_quality = false;
        self.awaiting_playback_start = false;
        self.preserve_paused_on_restart = false;
        self.pre_video_audio_stream = None;
        self.pending_auto_advance = None;
        self.audio_quality = AudioQualityTracker::default();
        if !self.crossfade_pending_entry || self.dual_overlap.is_some() {
            self.cancel_crossfade(true).await;
        }
        self.crossfade_exit_active = false;
        self.crossfade_last_exit_vol = None;
        self.driver.stop();

        let generation = self.generation.advance();
        if adopted_for_track {
            self.upgrade_started_generation = Some(generation);
        }
        self.play_requested_at = Some(Instant::now());

        tracing::info!(
            event = "resolving",
            client = self.config.client_name,
            track_id = %track.id,
            title = %track.title,
            artist = %track.artist,
            provider = ?track.source,
            play_seq = generation.value(),
            prepared = prepared_stream.is_some(),
            "resolving playback stream"
        );

        self.publish_progress();
        self.emit(SessionEvent::TrackTransition {
            generation,
            index,
            track: track.clone(),
            prepared: prepared_stream.is_some(),
        })
        .await;

        let tx = self.internal_tx.clone();
        if let Some(stream) = prepared_stream {
            self.apply_stream_ready(generation, track.id, stream).await;
        } else {
            let source = Arc::clone(&self.source);
            let track_id = track.id.clone();
            self.playback_tasks.spawn(async move {
                match source.resolve_fast(track).await {
                    Ok(stream) => {
                        let _ = tx
                            .send(InternalResult::StreamReady {
                                generation,
                                track_id,
                                stream,
                            })
                            .await;
                    }
                    Err(error) => {
                        let _ = tx
                            .send(InternalResult::StreamError {
                                generation,
                                track_id,
                                error,
                            })
                            .await;
                    }
                }
            });
        }
    }

    async fn apply_stream_ready(
        &mut self,
        generation: PlaybackGeneration,
        track_id: String,
        stream: ResolvedStream,
    ) {
        if generation != self.generation {
            return;
        }
        let Some(track) = self
            .playback
            .current_track()
            .filter(|t| t.id == track_id)
            .cloned()
        else {
            return;
        };
        let is_retry = self.retried_generation == Some(generation);
        tracing::info!(
            event = "stream_ready",
            client = self.config.client_name,
            track_id = %track.id,
            title = %track.title,
            artist = %track.artist,
            provider = ?track.source,
            play_seq = generation.value(),
            attempt = if is_retry { "retry" } else { "initial" },
            transport = if stream.url.starts_with("http") { "remote" } else { "local" },
            quality = %stream.badge,
            resolve_ms = self.play_requested_at.map_or(0, |at| at.elapsed().as_millis()),
            "stream resolved"
        );
        self.playback.set_active_stream(stream.clone());
        self.playback.loading_track = false;
        self.upgrading_quality = false;
        self.playback.paused = true;
        self.awaiting_playback_start = true;
        self.preserve_paused_on_restart = false;
        let restore_pos = self
            .pending_restore_position_secs
            .take()
            .and_then(|(id, secs)| (id == track_id && secs >= 0.05).then_some(secs));
        let resume_at = if is_retry {
            self.playback.position_secs
        } else {
            restore_pos.unwrap_or(0.0)
        };
        self.playback.position_secs = resume_at;
        self.playback.stream_badge = stream.badge.clone();
        self.pos_anchor = None;
        self.stream_loaded_at = Some(Instant::now());
        self.begin_audio_quality_tracking(generation, &track_id, Some(&track), &stream);
        if resume_at >= 0.05 {
            self.driver.load_stream_at(&stream, resume_at);
        } else {
            self.driver.load_stream(&stream);
        }
        self.driver.set_paused(false);
        self.publish_progress();
        self.maybe_emit_audio_pipeline().await;
        self.emit(SessionEvent::StreamLoaded {
            generation,
            track_id,
            stream,
            is_retry,
            resume_at,
        })
        .await;
    }

    async fn handle_internal_result(&mut self, res: InternalResult) {
        match res {
            InternalResult::StreamReady {
                generation,
                track_id,
                stream,
            } => {
                self.apply_stream_ready(generation, track_id, stream).await;
            }
            InternalResult::StreamError {
                generation,
                track_id,
                error,
            } => {
                if generation != self.generation {
                    return;
                }
                let Some(track) = self
                    .playback
                    .current_track()
                    .filter(|t| t.id == track_id)
                    .cloned()
                else {
                    return;
                };
                tracing::error!(
                    event = "resolve_failed",
                    client = self.config.client_name,
                    track_id = %track.id,
                    title = %track.title,
                    artist = %track.artist,
                    provider = ?track.source,
                    play_seq = generation.value(),
                    error = %error,
                    "stream resolution failed"
                );
                self.playback.loading_track = false;
                self.upgrading_quality = false;
                self.playback.paused = true;
                self.awaiting_playback_start = false;
                self.pos_anchor = None;
                self.playback.stream_badge.clear();
                self.driver.set_paused(true);
                self.publish_progress();
                self.emit(SessionEvent::PlaybackError {
                    generation,
                    track_id: Some(track_id),
                    error,
                    badge: PlaybackErrorBadge::StreamError,
                })
                .await;
            }
            InternalResult::StreamUpgrade {
                generation,
                track_id,
                stream,
            } => {
                if generation != self.generation {
                    return;
                }
                self.upgrading_quality = false;
                if self.video_mode {
                    return;
                }
                if !self
                    .playback
                    .current_track()
                    .is_some_and(|t| t.id == track_id)
                {
                    return;
                }
                if !self.playback.set_upgraded_stream(stream.clone()) {
                    return;
                }
                let resume_at = self.interpolated_position();
                let was_paused = self.playback.paused;
                self.playback.position_secs = resume_at;
                self.stream_loaded_at = Some(Instant::now());
                if was_paused {
                    self.awaiting_playback_start = false;
                }
                self.preserve_paused_on_restart = was_paused;
                // Hold the interpolated clock at `resume_at` while mpv re-buffers the upgraded stream;
                // the next mpv Position or PlaybackStarted event re-anchors smoothly without drifting ahead.
                self.pos_anchor = None;
                let current_track = self.playback.current_track().cloned();
                self.playback.stream_badge = stream.badge.clone();
                self.begin_audio_quality_tracking(
                    generation,
                    &track_id,
                    current_track.as_ref(),
                    &stream,
                );
                tracing::info!(
                    event = "quality_upgraded",
                    client = self.config.client_name,
                    track_id = %track_id,
                    play_seq = generation.value(),
                    quality = %stream.badge,
                    resume_secs = resume_at,
                    "audio quality upgraded"
                );
                self.driver.load_stream_at(&stream, resume_at);
                self.driver.set_paused(was_paused);
                self.publish_progress();
                self.maybe_emit_audio_pipeline().await;
                self.emit(SessionEvent::StreamUpgraded {
                    generation,
                    track_id,
                    stream,
                    resume_at,
                })
                .await;
            }
            InternalResult::UpgradeFinished {
                generation,
                track_id,
            } => {
                if generation == self.generation {
                    self.upgrading_quality = false;
                    self.emit(SessionEvent::UpgradeUnavailable {
                        generation,
                        track_id,
                    })
                    .await;
                }
            }
            InternalResult::NextTrackPrepared {
                generation,
                index,
                track_id,
                result,
            } => {
                if generation != self.generation
                    || self
                        .pending_auto_advance
                        .as_ref()
                        .is_none_or(|(gen, id)| *gen != generation || id != &track_id)
                {
                    return;
                }
                self.pending_auto_advance = None;
                if !self
                    .playback
                    .queue
                    .get(index)
                    .is_some_and(|track| track.id == track_id)
                {
                    self.playback.loading_track = false;
                    self.publish_progress();
                    return;
                }
                match result {
                    Ok(stream) => {
                        self.play_index_with_stream(index, true, Some(stream)).await;
                    }
                    Err(error) => {
                        self.playback.loading_track = false;
                        self.playback.paused = true;
                        self.playback.stream_badge.clear();
                        self.publish_progress();
                        self.emit(SessionEvent::PlaybackError {
                            generation,
                            track_id: Some(track_id),
                            error: format!("prepare_next_failed:{error}"),
                            badge: PlaybackErrorBadge::Error,
                        })
                        .await;
                    }
                }
            }
            InternalResult::CrossfadeNextPrepared {
                generation,
                next_index,
                track_id,
                result,
            } => {
                if generation != self.generation {
                    return;
                }
                let Some(prep) = self.prepared_crossfade_next.as_mut() else {
                    return;
                };
                if prep.generation != generation
                    || prep.next_index != next_index
                    || prep.track_id != track_id
                {
                    return;
                }
                prep.inflight_prepare = false;
                match result {
                    Ok(stream) => {
                        prep.stream = Some(stream);
                        self.maybe_spawn_automix_plan();
                        self.maybe_trigger_dual_crossfade().await;
                    }
                    Err(err) => {
                        prep.stream = None;
                        tracing::debug!(
                            event = "crossfade_next_prepare_failed",
                            client = self.config.client_name,
                            track_id = %track_id,
                            error = %err,
                            "could not pre-resolve next track for dual-deck crossfade"
                        );
                    }
                }
            }
            InternalResult::AutomixPlanReady {
                generation,
                next_index,
                track_id,
                plan,
            } => {
                if generation != self.generation {
                    return;
                }
                let Some(prep) = self.prepared_crossfade_next.as_mut() else {
                    return;
                };
                if prep.generation != generation
                    || prep.next_index != next_index
                    || prep.track_id != track_id
                {
                    return;
                }
                prep.inflight_automix = false;
                prep.transition_plan = Some(plan);
                self.maybe_trigger_dual_crossfade().await;
            }
            InternalResult::LocalFileSize {
                generation,
                track_id,
                bytes,
            } => {
                if generation == self.generation && self.audio_quality.track_id == track_id {
                    self.audio_quality.local_file_bytes = Some(bytes);
                    self.refresh_measured_audio_quality().await;
                }
            }
        }
    }

    async fn handle_playback_error(&mut self, err: String, file: Option<String>) {
        if crate::config::is_process_shutting_down()
            || (err == "mpv_exited_unexpectedly" && self.event_tx.is_closed())
        {
            return;
        }
        tracing::warn!(
            event = "playback_error",
            client = self.config.client_name,
            track_id = self
                .playback
                .current_track()
                .map(|track| track.id.as_str())
                .unwrap_or("-"),
            play_seq = self.generation.value(),
            error = %err,
            "mpv could not continue playback"
        );
        if self.audio_exclusive && is_dac_busy_or_exclusive_error(&err) {
            self.dac_contention_notice = Some(err.clone());
            self.maybe_emit_audio_pipeline().await;
        }
        if let (Some(file), Some(active)) = (file.as_deref(), self.playback.active_stream.as_ref())
        {
            if active.url != file {
                tracing::debug!(
                    event = "stale_playback_error",
                    client = self.config.client_name,
                    play_seq = self.generation.value(),
                    "ignored playback error for stale stream"
                );
                return;
            }
        }
        if self.playback.loading_track {
            tracing::debug!(
                event = "stale_playback_error",
                client = self.config.client_name,
                play_seq = self.generation.value(),
                loading = self.playback.loading_track,
                stream_loaded = self.stream_loaded_at.is_some(),
                "ignored playback error while loading another stream"
            );
            return;
        }
        if self.dual_overlap.is_some() {
            self.cancel_crossfade(true).await;
        }
        if !self.video_mode {
            if let Some(stream) = self.playback.restore_base_stream() {
                let resume_at = self.interpolated_position();
                let track_id = self
                    .playback
                    .current_track()
                    .map(|track| track.id.clone())
                    .unwrap_or_default();
                tracing::warn!(
                    event = "upgrade_fallback",
                    client = self.config.client_name,
                    track_id = %track_id,
                    play_seq = self.generation.value(),
                    error = %err,
                    fallback_quality = %stream.badge,
                    resume_secs = resume_at,
                    "quality upgrade failed; restoring original stream"
                );
                self.playback.position_secs = resume_at;
                self.playback.paused = true;
                self.awaiting_playback_start = true;
                self.pos_anchor = None;
                self.playback.stream_badge = stream.badge.clone();
                self.stream_loaded_at = Some(Instant::now());
                let current_track = self.playback.current_track().cloned();
                self.begin_audio_quality_tracking(
                    self.generation,
                    &track_id,
                    current_track.as_ref(),
                    &stream,
                );
                self.driver.load_stream_at(&stream, resume_at);
                self.publish_progress();
                self.maybe_emit_audio_pipeline().await;
                self.emit(SessionEvent::UpgradeFallback {
                    generation: self.generation,
                    track_id,
                    stream,
                    resume_at,
                    error: err,
                })
                .await;
                return;
            }
        }
        if let Some(track) = self.playback.current_track().cloned() {
            if PlaybackSession::should_attempt_recovery(self.retried_generation, self.generation) {
                let generation = self.generation;
                self.retried_generation = Some(generation);
                self.upgrade_started_generation = None;
                self.upgrading_quality = false;
                self.playback_tasks.restart();
                if let Some((key, task)) = self.next_prefetch_task.take() {
                    task.abort();
                    self.emit(SessionEvent::PrecacheUpdated {
                        generation,
                        next_track_id: key.next_track_id,
                        notice: PrecacheNotice::Cancelled,
                    })
                    .await;
                }
                if let Some((_, task)) = self.adopted_prefetch_task.take() {
                    task.abort();
                }
                self.next_precache.take();
                self.playback.loading_track = true;
                self.playback.paused = true;
                self.awaiting_playback_start = false;
                self.pos_anchor = None;
                self.playback.stream_badge.clear();
                self.publish_progress();

                tracing::warn!(
                    event = "retrying",
                    client = self.config.client_name,
                    track_id = %track.id,
                    title = %track.title,
                    artist = %track.artist,
                    provider = ?track.source,
                    play_seq = generation.value(),
                    error = %err,
                    "playback stream failed; resolving a fresh stream"
                );
                self.emit(SessionEvent::RecoveryStarted {
                    generation,
                    track: track.clone(),
                    error: err,
                })
                .await;

                let source = Arc::clone(&self.source);
                let tx = self.internal_tx.clone();
                let track_id = track.id.clone();
                self.playback_tasks.spawn(async move {
                    match source.resolve_recovery(track).await {
                        Ok(stream) => {
                            let _ = tx
                                .send(InternalResult::StreamReady {
                                    generation,
                                    track_id,
                                    stream,
                                })
                                .await;
                        }
                        Err(error) => {
                            let _ = tx
                                .send(InternalResult::StreamError {
                                    generation,
                                    track_id,
                                    error,
                                })
                                .await;
                        }
                    }
                });
                return;
            }
        }
        self.playback.loading_track = false;
        self.upgrading_quality = false;
        self.playback.paused = true;
        self.awaiting_playback_start = false;
        self.pos_anchor = None;
        self.playback.stream_badge.clear();
        self.driver.set_paused(true);
        self.publish_progress();
        self.emit(SessionEvent::PlaybackError {
            generation: self.generation,
            track_id: self.playback.current_track().map(|t| t.id.clone()),
            error: err,
            badge: PlaybackErrorBadge::Error,
        })
        .await;
    }

    async fn tick_playback(&mut self) {
        if self.playback.paused
            || self.playback.loading_track
            || self.playback.current_track().is_none()
        {
            return;
        }
        let next = self.interpolated_position();
        if (next - self.playback.position_secs).abs() >= 0.015 {
            self.playback.position_secs = next;
            self.pos_anchor = Some((next, Instant::now()));
            self.publish_progress();
        }
        self.maybe_prepare_crossfade_next().await;
        self.maybe_trigger_dual_crossfade().await;
        self.tick_crossfade().await;
        self.poll_adopted_precache().await;
        self.maybe_precache_next().await;
    }

    async fn maybe_precache_next(&mut self) {
        let current = self.playback.current_track().cloned();
        let next_track = self
            .playback
            .peek_next_index()
            .and_then(|index| self.playback.queue.get(index).cloned());
        let Some(current) = current else { return };
        let next_id = next_track.as_ref().map(|track| track.id.as_str());

        if let Some(cancelled) = self.next_precache.cancel_if_changed(
            self.generation.value(),
            Some(&current.id),
            next_id,
        ) {
            if let Some((key, task)) = self.next_prefetch_task.take() {
                if key == cancelled {
                    task.abort();
                    tracing::info!(
                        event = "next_precache_cancelled",
                        client = self.config.client_name,
                        track_id = %cancelled.next_track_id,
                        reason = "next-track-changed",
                        "next-track precache cancelled"
                    );
                    self.emit(SessionEvent::PrecacheUpdated {
                        generation: self.generation,
                        next_track_id: cancelled.next_track_id,
                        notice: PrecacheNotice::Cancelled,
                    })
                    .await;
                } else {
                    self.next_prefetch_task = Some((key, task));
                }
            }
        }

        let Some(key) = self.next_precache.schedule(
            self.generation.value(),
            &current.id,
            next_id,
            self.interpolated_position(),
            self.playback.duration_secs,
            self.config.policy.allows_precache(),
        ) else {
            return;
        };
        let Some(next_track) = next_track else { return };
        tracing::info!(
            event = "next_precache_scheduled",
            client = self.config.client_name,
            track_id = %next_track.id,
            title = %next_track.title,
            remaining_secs = (self.playback.duration_secs - self.playback.position_secs).max(0.0),
            "next-track quality precache scheduled"
        );
        self.emit(SessionEvent::PrecacheUpdated {
            generation: self.generation,
            next_track_id: next_track.id.clone(),
            notice: PrecacheNotice::Scheduled,
        })
        .await;

        let source = Arc::clone(&self.source);
        let allow_hifi = self.config.policy.hifi_substitution;
        let task = PlaybackTask::spawn_detached(async move {
            source.precache_hifi_audio(next_track, allow_hifi).await
        });
        self.next_prefetch_task = Some((key, task));
    }

    async fn poll_adopted_precache(&mut self) {
        let finished = self
            .adopted_prefetch_task
            .as_mut()
            .and_then(|(_, task)| task.try_take());
        let Some(result) = finished else { return };
        let Some((track_id, _)) = self.adopted_prefetch_task.take() else {
            return;
        };
        let Some(stream) = result else {
            tracing::info!(
                event = "next_precache_failed",
                client = self.config.client_name,
                track_id = %track_id,
                reason = "quality-unavailable",
                "adopted next-track precache did not produce an upgrade"
            );
            self.emit(SessionEvent::PrecacheUpdated {
                generation: self.generation,
                next_track_id: track_id,
                notice: PrecacheNotice::Failed,
            })
            .await;
            return;
        };
        tracing::info!(
            event = "next_precache_adopted",
            client = self.config.client_name,
            track_id = %track_id,
            quality = %stream.badge,
            "applying completed precache to current track"
        );
        self.emit(SessionEvent::PrecacheUpdated {
            generation: self.generation,
            next_track_id: track_id.clone(),
            notice: PrecacheNotice::Adopted,
        })
        .await;
        self.handle_internal_result(InternalResult::StreamUpgrade {
            generation: self.generation,
            track_id,
            stream,
        })
        .await;
    }

    async fn prepare_next_before_advance(&mut self, index: usize) {
        let Some(track) = self.playback.queue.get(index).cloned() else {
            return;
        };
        if self
            .pending_auto_advance
            .as_ref()
            .is_some_and(|(gen, id)| *gen == self.generation && id == &track.id)
        {
            return;
        }
        let generation = self.generation;
        self.pending_auto_advance = Some((generation, track.id.clone()));
        self.playback.loading_track = true;
        self.playback.paused = true;
        self.playback.stream_badge.clear();
        self.pos_anchor = None;
        self.publish_progress();
        self.emit(SessionEvent::PreparingNextTrack {
            generation,
            track: track.clone(),
        })
        .await;

        let prepared = match self.next_prefetch_task.take() {
            Some((key, mut task)) if key.next_track_id == track.id => match task.try_take() {
                Some(result) => {
                    if result.is_some() {
                        self.next_precache.mark_ready(&key);
                        self.emit(SessionEvent::PrecacheUpdated {
                            generation,
                            next_track_id: track.id.clone(),
                            notice: PrecacheNotice::Ready,
                        })
                        .await;
                    } else {
                        self.next_precache.mark_failed(&key);
                        self.emit(SessionEvent::PrecacheUpdated {
                            generation,
                            next_track_id: track.id.clone(),
                            notice: PrecacheNotice::Failed,
                        })
                        .await;
                    }
                    result
                }
                None => {
                    self.adopted_prefetch_task = Some((track.id.clone(), task));
                    None
                }
            },
            Some((key, task)) => {
                task.abort();
                self.emit(SessionEvent::PrecacheUpdated {
                    generation,
                    next_track_id: key.next_track_id,
                    notice: PrecacheNotice::Cancelled,
                })
                .await;
                None
            }
            None => None,
        };

        let source = Arc::clone(&self.source);
        let tx = self.internal_tx.clone();
        let track_id = track.id.clone();
        self.playback_tasks.spawn(async move {
            let result = match prepared {
                Some(stream) => Ok(stream),
                None => source.resolve_fast(track).await,
            };
            let _ = tx
                .send(InternalResult::NextTrackPrepared {
                    generation,
                    index,
                    track_id,
                    result,
                })
                .await;
        });
    }

    async fn shutdown(&mut self) -> ShutdownReport {
        if let Some((_, task)) = self.next_prefetch_task.take() {
            task.abort();
        }
        if let Some((_, task)) = self.adopted_prefetch_task.take() {
            task.abort();
        }
        self.next_precache.take();
        // Shut down mpv immediately in parallel with draining background tasks so audio never
        // keeps playing while resolver/prefetch tasks wind down.
        let (_, tasks_joined_cleanly) = tokio::join!(
            self.driver.shutdown(),
            self.playback_tasks.shutdown(self.config.shutdown_timeout),
        );
        if !tasks_joined_cleanly {
            tracing::warn!("playback tasks exceeded shutdown timeout and were aborted");
        }
        ShutdownReport {
            tasks_joined_cleanly,
        }
    }
}
