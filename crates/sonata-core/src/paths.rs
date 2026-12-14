//! Explicitly injected configuration and cache directory roots for `sonata-core`.
//!
//! 1. **Root Container**: `CorePaths` stores already-resolved configuration and cache directories
//!    without calling `dirs` or inspecting the target operating system.
//! 2. **Derived Locations**: Provides canonical methods for every persisted file and subdirectory
//!    used by authentication, SQLite metadata, lyrics, artwork, audio, cipher, and log storage.

use std::path::{Path, PathBuf};

/// Explicit, platform-neutral root directories injected into `sonata-core` components.
///
/// Linux clients construct this from XDG defaults, Android clients from app-private `filesDir`
/// and `cacheDir`, and tests from isolated temporary directories.
///
/// # Examples
///
/// ```
/// use sonata_core::paths::CorePaths;
/// use std::path::PathBuf;
///
/// let paths = CorePaths::for_app_roots(PathBuf::from("/tmp/cfg"), PathBuf::from("/tmp/cache"));
/// assert_eq!(paths.config_dir, PathBuf::from("/tmp/cfg/sonata"));
/// assert_eq!(paths.cache_dir, PathBuf::from("/tmp/cache/sonata"));
/// assert_eq!(paths.audio_cache_dir(), PathBuf::from("/tmp/cache/sonata/audio"));
/// ```
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CorePaths {
    pub config_dir: PathBuf,
    pub cache_dir: PathBuf,
}

impl CorePaths {
    /// Creates `CorePaths` from already-resolved Sonata configuration and cache directories.
    pub fn new(config_dir: impl Into<PathBuf>, cache_dir: impl Into<PathBuf>) -> Self {
        Self {
            config_dir: config_dir.into(),
            cache_dir: cache_dir.into(),
        }
    }

    /// Creates `CorePaths` by appending `"sonata"` to parent base directories
    /// (such as XDG roots on Linux or `filesDir`/`cacheDir` on Android).
    pub fn for_app_roots(config_root: impl AsRef<Path>, cache_root: impl AsRef<Path>) -> Self {
        Self {
            config_dir: config_root.as_ref().join("sonata"),
            cache_dir: cache_root.as_ref().join("sonata"),
        }
    }

    /// Directory containing custom terminal or desktop theme definitions.
    pub fn themes_dir(&self) -> PathBuf {
        self.config_dir.join("themes")
    }

    /// Path to the persistent TOML application configuration file.
    pub fn config_path(&self) -> PathBuf {
        self.config_dir.join("config.toml")
    }

    /// Path to the persistent self-hosted music server profiles configuration JSON (`0o600`).
    pub fn servers_config_path(&self) -> PathBuf {
        self.config_dir.join("servers.json")
    }

    /// Path to the persistent local personal playlists configuration JSON (`0o600`).
    pub fn personal_playlists_path(&self) -> PathBuf {
        self.config_dir.join("personal_playlists.json")
    }

    /// Path to the persistent playback queue and resume position snapshot JSON (`0o600`).
    pub fn playback_session_path(&self) -> PathBuf {
        self.config_dir.join("playback_session.json")
    }

    /// Path to the persistent Last.fm and ListenBrainz scrobbling configuration JSON (`0o600`).
    pub fn scrobble_config_path(&self) -> PathBuf {
        self.config_dir.join("scrobble.json")
    }

    /// Path to the persistent Sonata Connect paired device tokens JSON (`0o600`).
    pub fn connect_paired_path(&self) -> PathBuf {
        self.config_dir.join("connect_paired.json")
    }

    /// Path to the local on-device listening statistics SQLite database (`0o600`).
    pub fn stats_db_path(&self) -> PathBuf {
        self.config_dir.join("stats.db")
    }

    /// Path to the persisted YouTube Music WebView session cookie file.
    pub fn ytm_session_cookie_path(&self) -> PathBuf {
        self.config_dir.join("ytm_session.cookie")
    }

    /// Path to the persisted native Tidal OAuth2 session JSON (`0o600`).
    pub fn tidal_session_path(&self) -> PathBuf {
        self.config_dir.join("tidal_session.json")
    }

    /// Path to the persisted native Qobuz session JSON (`0o600`).
    pub fn qobuz_session_path(&self) -> PathBuf {
        self.config_dir.join("qobuz_session.json")
    }

    /// Path to the persisted native Deezer session JSON (`0o600`).
    pub fn deezer_session_path(&self) -> PathBuf {
        self.config_dir.join("deezer_session.json")
    }

    /// Path to the persisted active catalog provider state JSON (`0o600`).
    pub fn active_provider_path(&self) -> PathBuf {
        self.config_dir.join("active_provider.json")
    }

    /// Directory containing installed JS extension packages.
    pub fn extensions_dir(&self) -> PathBuf {
        self.config_dir.join("extensions")
    }

    /// Path to the persistent extension registries, role toggles, priorities, and non-secret settings JSON (`0o600`).
    pub fn extensions_state_path(&self) -> PathBuf {
        self.config_dir.join("extensions_state.json")
    }

    /// Path to the persistent extension secret settings (`secret: true`) JSON (`0o600`).
    pub fn extensions_secrets_path(&self) -> PathBuf {
        self.config_dir.join("extensions_secrets.json")
    }

    /// Directory containing sandboxed temporary/segment cache files for extensions.
    pub fn extensions_cache_dir(&self) -> PathBuf {
        self.cache_dir.join("extensions")
    }

    /// Directory containing cached synced and plain lyrics files.
    pub fn lyrics_cache_dir(&self) -> PathBuf {
        self.cache_dir.join("lyrics")
    }

    /// Directory containing cached artwork and motion-cover assets.
    pub fn art_cache_dir(&self) -> PathBuf {
        self.cache_dir.join("art")
    }

    /// Directory containing cached audio stream files and quality sidecars.
    pub fn audio_cache_dir(&self) -> PathBuf {
        self.cache_dir.join("audio")
    }

    /// Directory containing downloaded Automix ONNX models and manifest metadata.
    pub fn automix_models_dir(&self) -> PathBuf {
        self.cache_dir.join("automix_models")
    }

    /// Path to the shared SQLite metadata cache database.
    pub fn cache_db_path(&self) -> PathBuf {
        self.cache_dir.join("sonata_cache.db")
    }

    /// Path to the extracted Netscape-format YouTube cookie jar.
    pub fn yt_cookies_path(&self) -> PathBuf {
        self.cache_dir.join("yt_cookies.txt")
    }

    /// Path to the cached YouTube `base.js` player metadata JSON.
    pub fn cipher_player_cache_path(&self) -> PathBuf {
        self.cache_dir.join("yt_cipher_player.json")
    }

    /// Path to a hooked YouTube `base.js` script cached by sanitized player hash.
    pub fn cipher_script_cache_path(&self, safe_hash: &str) -> PathBuf {
        self.cache_dir.join(format!("yt_cipher_{safe_hash}.js"))
    }

    /// Path to the cached Spotify web-player bootstrap metadata JSON.
    pub fn spotify_webplayer_cache_path(&self) -> PathBuf {
        self.cache_dir.join("spotify_webplayer.json")
    }

    /// Path to the persistent client diagnostic log file.
    pub fn log_path(&self) -> PathBuf {
        self.cache_dir.join("sonata.log")
    }
}

#[cfg(test)]
mod tests {
    use super::CorePaths;
    use std::path::PathBuf;

    #[test]
    fn derives_expected_sonata_subpaths_from_injected_roots() {
        let paths = CorePaths::for_app_roots("/srv/files", "/srv/cache");
        assert_eq!(paths.config_dir, PathBuf::from("/srv/files/sonata"));
        assert_eq!(paths.cache_dir, PathBuf::from("/srv/cache/sonata"));
        assert_eq!(
            paths.themes_dir(),
            PathBuf::from("/srv/files/sonata/themes")
        );
        assert_eq!(
            paths.config_path(),
            PathBuf::from("/srv/files/sonata/config.toml")
        );
        assert_eq!(
            paths.servers_config_path(),
            PathBuf::from("/srv/files/sonata/servers.json")
        );
        assert_eq!(
            paths.personal_playlists_path(),
            PathBuf::from("/srv/files/sonata/personal_playlists.json")
        );
        assert_eq!(
            paths.scrobble_config_path(),
            PathBuf::from("/srv/files/sonata/scrobble.json")
        );
        assert_eq!(
            paths.connect_paired_path(),
            PathBuf::from("/srv/files/sonata/connect_paired.json")
        );
        assert_eq!(
            paths.stats_db_path(),
            PathBuf::from("/srv/files/sonata/stats.db")
        );
        assert_eq!(
            paths.ytm_session_cookie_path(),
            PathBuf::from("/srv/files/sonata/ytm_session.cookie")
        );
        assert_eq!(
            paths.tidal_session_path(),
            PathBuf::from("/srv/files/sonata/tidal_session.json")
        );
        assert_eq!(
            paths.qobuz_session_path(),
            PathBuf::from("/srv/files/sonata/qobuz_session.json")
        );
        assert_eq!(
            paths.active_provider_path(),
            PathBuf::from("/srv/files/sonata/active_provider.json")
        );
        assert_eq!(
            paths.lyrics_cache_dir(),
            PathBuf::from("/srv/cache/sonata/lyrics")
        );
        assert_eq!(
            paths.art_cache_dir(),
            PathBuf::from("/srv/cache/sonata/art")
        );
        assert_eq!(
            paths.audio_cache_dir(),
            PathBuf::from("/srv/cache/sonata/audio")
        );
        assert_eq!(
            paths.automix_models_dir(),
            PathBuf::from("/srv/cache/sonata/automix_models")
        );
        assert_eq!(
            paths.cache_db_path(),
            PathBuf::from("/srv/cache/sonata/sonata_cache.db")
        );
        assert_eq!(
            paths.yt_cookies_path(),
            PathBuf::from("/srv/cache/sonata/yt_cookies.txt")
        );
        assert_eq!(
            paths.cipher_player_cache_path(),
            PathBuf::from("/srv/cache/sonata/yt_cipher_player.json")
        );
        assert_eq!(
            paths.cipher_script_cache_path("abc123"),
            PathBuf::from("/srv/cache/sonata/yt_cipher_abc123.js")
        );
        assert_eq!(
            paths.spotify_webplayer_cache_path(),
            PathBuf::from("/srv/cache/sonata/spotify_webplayer.json")
        );
        assert_eq!(
            paths.log_path(),
            PathBuf::from("/srv/cache/sonata/sonata.log")
        );
    }
}
