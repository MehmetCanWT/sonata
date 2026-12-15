//! Linux audio playback drivers and shared playback session state machine.
//!
//! 1. **Controllers (`mpv`, `dual_deck`)**: Spawns and controls headless single or dual-deck `mpv`
//!    instances with gapless playback, equal-power overlap routing, and redacted IPC logging.
//! 2. **Session (`session`)**: Shared Linux playback session owning generation tracking, transport
//!    transitions, recovery budgets, Hi-Fi upgrade swaps, lookahead precache, and bounded shutdown.
//! 3. **Client Controllers & Utilities (`listen_telemetry`, `audio_dsp`, `media_loader`, `helpers`)**:
//!    Stateful listen/scrobble/export telemetry, EQ/DSP/device management, per-generation track
//!    media loading, and pure shared audio-badge, source-tag, lyrics-ranking, and timer helpers.

pub mod audio_dsp;
pub mod dual_deck;
pub mod helpers;
pub mod listen_telemetry;
pub mod media_loader;
pub mod mpv;
pub mod persistence;
pub mod session;

pub use audio_dsp::{
    AudioDspController, CustomEqPresetOutcome, DeviceEqBindOutcome, DspUpdateOutcome,
    SelectedEqPreset,
};
pub use dual_deck::DualDeckMpvDriver;
pub use helpers::{
    lyrics_provider_result_to_state, merge_measured_audio_badge, now_unix_secs,
    order_lyrics_provider_results, remaining_sleep_secs, track_source_tag,
};
pub use listen_telemetry::{
    ExportNowPlayingOutcome, ListenTelemetryController, NowPlayingExportRequest,
};
pub use media_loader::{
    collect_endless_autoplay_excludes, rank_listener_preferred_artists,
    select_endless_autoplay_seeds, EnhancedCoverPayload, LyricsOffsetAction, LyricsOffsetUpdate,
    ResolvedLyrics, TrackMediaLoader, MAX_NEGATIVE_MOTION_CACHE, NEGATIVE_MOTION_CACHE_TTL,
};
pub use mpv::{
    classify_audio_device, evaluate_bit_perfect_state, is_dac_busy_or_exclusive_error,
    recommend_bit_perfect_device, AudioOutputDevice, MpvAudioParams, MpvController, MpvEvent,
};
pub use persistence::{
    load_playback_session, remove_playback_session, save_playback_session,
    PersistedPlaybackSession, MAX_PERSISTED_QUEUE_TRACKS,
};
pub use session::{
    AudioPipelineTelemetry, MixingState, NoopAudioDriver, PlaybackAudioDriver, PlaybackErrorBadge,
    PlaybackProgress, PlaybackSession, PlaybackSessionConfig, PlaybackSessionHandle,
    PlaybackStreamSource, PrecacheNotice, QueueStatusNotice, SessionClosed, SessionCommand,
    SessionEvent, SessionPolicy, ShutdownReport, SESSION_COMMAND_CAPACITY, SESSION_EVENT_CAPACITY,
};
pub use sonata_core::player::{AudioBackendKind, AudioDeviceKind, BitPerfectState};
