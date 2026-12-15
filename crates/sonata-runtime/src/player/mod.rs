//! Linux audio playback drivers and shared playback session state machine.
//!
//! 1. **Controllers (`mpv`, `dual_deck`)**: Spawns and controls headless single or dual-deck `mpv`
//!    instances with gapless playback, equal-power overlap routing, and redacted IPC logging.
//! 2. **Session (`session`)**: Shared Linux playback session owning generation tracking, transport
//!    transitions, recovery budgets, Hi-Fi upgrade swaps, lookahead precache, and bounded shutdown.
//! 3. **Client Helpers (`helpers`)**: Shared audio badge merging, source tags, listen/scrobble
//!    session tracking, Discord RPC projection, and lyrics transform spawning.

pub mod dual_deck;
pub mod helpers;
pub mod mpv;
pub mod persistence;
pub mod session;

pub use dual_deck::DualDeckMpvDriver;
pub use helpers::{
    discord_config_from, discord_track_info, lyrics_provider_result_to_state,
    merge_measured_audio_badge, now_unix_secs, order_lyrics_provider_results, remaining_sleep_secs,
    spawn_lyrics_transforms, spawn_record_finalized_listen,
    spawn_record_finalized_listen_for_catalog, spawn_scrobble_now_playing, spawn_scrobble_submit,
    track_source_tag, ActiveListenSession, FinalizedListen,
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
