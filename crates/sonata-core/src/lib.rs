//! Portable shared core engine for Sonata, consumed by Linux desktop/TUI clients and Android.
//! It owns protocol and domain logic without OS-specific subprocesses, XDG directory probing,
//! image decoding, or UI dependencies.
//!
//! 1. **Auth & Providers** (`auth`, `providers`): portable cookie/SAPISIDHASH handling plus
//!    YouTube Music, Spotify, JioSaavn, and InnerTube stream resolution behind shared models.
//! 2. **Playback & Automix** (`player`, `automix`): queue/shuffle/repeat state, command
//!    coordinator, monotonically increasing playback generation tokens, pure-Rust DSP feature
//!    extraction, ONNX model lifecycle, and beat-aligned transition planning.
//! 3. **Persistence & Paths** (`cache`, `paths`, `playlists`, `stats`): SQLite metadata cache,
//!    bounded LRU media cache, explicit caller-injected directory roots, personal playlists, and
//!    local-only listening statistics.
//! 4. **Content & Media Discovery** (`lyrics`, `media`, `motion`): multi-source synced lyrics,
//!    artwork URL resolution/upscaling, and animated cover manifest discovery.
//! 5. **Ecosystem & Redaction** (`connect`, `scrobble`, `error`, `updater`, `redaction`): Sonata
//!    Connect LAN protocol types, Last.fm/ListenBrainz scrobbling, typed core errors, release
//!    update checks, and scrubbing of secrets from logs and diagnostics.

pub mod auth;
pub mod automix;
pub mod cache;
pub mod connect;
pub mod error;
pub mod extensions;
pub mod http;
pub mod lyrics;
pub mod media;
pub mod mixes;
pub mod motion;
pub mod paths;
pub mod player;
pub mod playlists;
pub mod providers;
pub mod redaction;
pub mod scrobble;
pub mod stats;
pub mod updater;

/// Canonical Sonata HTTP `User-Agent` string derived from Cargo package version.
pub const SONATA_USER_AGENT: &str = concat!("Sonata/", env!("CARGO_PKG_VERSION"));

/// Sonata HTTP `User-Agent` string including the repository URL for external metadata APIs.
pub const SONATA_REPO_USER_AGENT: &str = concat!(
    "Sonata/",
    env!("CARGO_PKG_VERSION"),
    " (https://github.com/MehmetCanWT/sonata)"
);
