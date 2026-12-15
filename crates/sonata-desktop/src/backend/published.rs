//! Arc-backed slice-owned published state for O(1) snapshot publication and automatic revision tracking.
//!
//! 1. **Versioned Slices (`VersionedSlice<T>`)**: Pairs an `Arc<T>` payload with a monotonic `u64`
//!    revision counter so mutations via copy-on-write automatically advance the slice revision.
//! 2. **Published State (`PublishedState`)**: Owns all 20 UI state slices and produces immutable
//!    [`super::types::DesktopSnapshot`] instances via O(1) `Arc::clone` without manual revision bumps.

use super::types::{DesktopSnapshot, NavTarget, ScrobbleUiStatus, SnapshotRevisions};
use sonata_core::lyrics::{LyricsProviderResult, LyricsState};
use sonata_core::player::RepeatMode;
use sonata_core::playlists::PersonalPlaylist;
use sonata_core::providers::catalog::{ActiveProviderState, ProviderCapabilities};
use sonata_core::providers::hifi::VideoQualityStream;
use sonata_core::providers::local::LocalScanResult;
use sonata_core::providers::servers::{
    ServerHealthReport, ServerLibrary, ServerProfile, ServerSpeedTestReport,
};
use sonata_core::providers::tidal::TidalDeviceAuthSession;
use sonata_core::providers::ytmusic::{
    AlbumDetail, ArtistPage, HomeCard, HomeShelf, MoodCategoryTile, MoodChip, RichSearchResult,
    YtAccountProfile,
};
use sonata_core::providers::{CatalogProvider, Playlist, Track};
use sonata_core::stats::{StatsSummary, StatsWindow};
use sonata_core::updater::UpdateCheckResult;
use sonata_runtime::auth::BrowserOption;
use sonata_runtime::config::AppConfig;
use sonata_runtime::connect::{PairedDeviceInfo, PendingPairRequest};
use sonata_runtime::discord::DiscordRpcStatus;
use sonata_runtime::downloads::{DownloadedCollection, DownloadedTrack};
use sonata_runtime::player::{AudioOutputDevice, AudioPipelineTelemetry, MixingState};
use std::collections::{HashMap, HashSet};
use std::ops::Deref;
use std::path::PathBuf;
use std::sync::Arc;

/// Immutable `Arc`-backed UI slice paired with a monotonic revision counter.
#[derive(Debug, Clone)]
pub(crate) struct VersionedSlice<T> {
    data: Arc<T>,
    revision: u64,
}

impl<T> VersionedSlice<T> {
    /// Creates a new slice at revision `0`.
    pub(crate) fn new(value: T) -> Self {
        Self {
            data: Arc::new(value),
            revision: 0,
        }
    }

    /// Returns the monotonic revision counter for this slice.
    pub(crate) fn revision(&self) -> u64 {
        self.revision
    }

    /// Returns an O(1) cloned handle to the underlying slice data.
    pub(crate) fn arc(&self) -> Arc<T> {
        Arc::clone(&self.data)
    }

    /// Mutates the slice via `Arc::make_mut` copy-on-write and increments its revision.
    pub(crate) fn mutate<R>(&mut self, f: impl FnOnce(&mut T) -> R) -> R
    where
        T: Clone,
    {
        let out = f(Arc::make_mut(&mut self.data));
        self.revision = self.revision.wrapping_add(1);
        out
    }

    /// Returns a reference to the current slice payload.
    #[cfg(test)]
    pub(crate) fn as_ref(&self) -> &T {
        &self.data
    }

    /// Replaces the slice payload and increments its revision.
    pub(crate) fn set(&mut self, value: T) {
        self.data = Arc::new(value);
        self.revision = self.revision.wrapping_add(1);
    }

    /// Bumps the revision counter without altering the payload (used when formatting depends on
    /// another slice, such as language changes affecting `discord_status`).
    pub(crate) fn touch(&mut self) {
        self.revision = self.revision.wrapping_add(1);
    }
}

impl<T: Default> Default for VersionedSlice<T> {
    fn default() -> Self {
        Self::new(T::default())
    }
}

impl<T> Deref for VersionedSlice<T> {
    type Target = T;

    fn deref(&self) -> &Self::Target {
        &self.data
    }
}

#[derive(Debug, Clone)]
pub(crate) struct StatusSlice {
    pub active_nav: NavTarget,
    pub status_line: String,
    pub spotify_notice: Option<String>,
    pub update_info: Option<UpdateCheckResult>,
    pub checking_updates: bool,
    pub discord_status: DiscordRpcStatus,
}

impl Default for StatusSlice {
    fn default() -> Self {
        Self {
            active_nav: NavTarget::default(),
            status_line: String::new(),
            spotify_notice: None,
            update_info: None,
            checking_updates: false,
            discord_status: DiscordRpcStatus::Disabled,
        }
    }
}

#[derive(Debug, Clone)]
pub(crate) struct AuthSlice {
    pub available_browsers: Vec<BrowserOption>,
    pub signed_in_browser: Option<String>,
    pub user_profile: Option<YtAccountProfile>,
    pub user_avatar_path: Option<PathBuf>,
    pub signing_in: bool,
    pub sign_in_error: Option<String>,
    pub provider_state: ActiveProviderState,
    pub tidal_device_auth: Option<TidalDeviceAuthSession>,
}

impl Default for AuthSlice {
    fn default() -> Self {
        Self {
            available_browsers: Vec::new(),
            signed_in_browser: None,
            user_profile: None,
            user_avatar_path: None,
            signing_in: false,
            sign_in_error: None,
            provider_state: ActiveProviderState {
                active_provider: CatalogProvider::YouTubeMusic,
                capabilities: ProviderCapabilities::for_provider(CatalogProvider::YouTubeMusic),
                accounts: Vec::new(),
            },
            tidal_device_auth: None,
        }
    }
}

#[derive(Debug, Clone, Default)]
pub(crate) struct PlaylistsSlice {
    pub ytm_playlists: Vec<Playlist>,
    pub library_albums: Vec<HomeCard>,
    pub library_artists: Vec<HomeCard>,
    pub library_extras_loading: bool,
    pub personal_playlists: Vec<PersonalPlaylist>,
}

#[derive(Debug, Clone, Default)]
pub(crate) struct HomeSlice {
    pub home_chips: Vec<MoodChip>,
    pub active_home_chip: Option<MoodChip>,
    pub home_shelves: Vec<HomeShelf>,
    pub home_loading: bool,
    pub home_error: Option<String>,
}

#[derive(Debug, Clone, Default)]
pub(crate) struct ExploreSlice {
    pub explore_shelves: Vec<HomeShelf>,
    pub mood_tiles: Vec<MoodCategoryTile>,
    pub explore_loading: bool,
    pub mood_page_title: String,
    pub mood_page_shelves: Vec<HomeShelf>,
    pub mood_page_loading: bool,
    pub shelf_detail: Option<HomeShelf>,
}

#[derive(Debug, Clone, Default)]
pub(crate) struct RadioSlice {
    pub radio_shelves: Vec<HomeShelf>,
    pub radio_loading: bool,
}

#[derive(Debug, Clone, Default)]
pub(crate) struct HistorySlice {
    pub history_tracks: Vec<Track>,
    pub history_loading: bool,
    pub last_played_tracks: Vec<Track>,
    pub recent_searches: Vec<String>,
}

#[derive(Debug, Clone, Default)]
pub(crate) struct SearchSlice {
    pub search_suggestions: Vec<String>,
    pub search_query: String,
    pub search_results: Vec<Track>,
    pub search_rich: RichSearchResult,
    pub search_loading: bool,
}

#[derive(Debug, Clone, Default)]
pub(crate) struct DetailSlice {
    pub playlist_id: Option<String>,
    pub playlist_heading: String,
    pub playlist_subtitle: String,
    pub playlist_cover_url: Option<String>,
    pub playlist_editable: bool,
    pub playlist_tracks: Vec<Track>,
    pub playlist_loading: bool,
    pub album_detail: Option<AlbumDetail>,
    pub album_loading: bool,
    pub album_error: Option<String>,
    pub artist_page: Option<ArtistPage>,
    pub artist_banner_url: Option<String>,
    pub artist_loading: bool,
    pub artist_error: Option<String>,
}

#[derive(Debug, Clone, Default)]
pub(crate) struct LikedSlice {
    pub liked_track_ids: HashSet<String>,
}

#[derive(Debug, Clone, Default)]
pub(crate) struct QueueSlice {
    pub queue: Vec<Track>,
}

#[derive(Debug, Clone)]
pub(crate) struct PlaybackSlice {
    pub current_index: Option<usize>,
    pub paused: bool,
    pub muted: bool,
    pub duration_secs: f64,
    pub volume: u8,
    pub shuffle: bool,
    pub repeat: RepeatMode,
    pub autoplay: bool,
    pub stream_badge: String,
    pub upgrading_quality: bool,
    pub loading_track: bool,
    pub playback_speed: f64,
    pub skip_silence: bool,
    pub bit_transparent_dsp: bool,
    pub sleep_timer_remaining_secs: Option<u64>,
    pub video_mode: bool,
    pub video_loading: bool,
    pub has_music_video_candidate: bool,
    pub available_video_qualities: Vec<VideoQualityStream>,
    pub art_path: Option<PathBuf>,
    pub motion_cover_path: Option<PathBuf>,
    pub ambient_rgb: (u8, u8, u8),
    pub mixing_state: Option<MixingState>,
}

impl Default for PlaybackSlice {
    fn default() -> Self {
        Self {
            current_index: None,
            paused: true,
            muted: false,
            duration_secs: 0.0,
            volume: 80,
            shuffle: false,
            repeat: RepeatMode::Off,
            autoplay: true,
            stream_badge: String::new(),
            upgrading_quality: false,
            loading_track: false,
            playback_speed: 1.0,
            skip_silence: false,
            bit_transparent_dsp: true,
            sleep_timer_remaining_secs: None,
            video_mode: false,
            video_loading: false,
            has_music_video_candidate: false,
            available_video_qualities: Vec::new(),
            art_path: None,
            motion_cover_path: None,
            ambient_rgb: (0, 0, 0),
            mixing_state: None,
        }
    }
}

#[derive(Debug, Clone, Default)]
pub(crate) struct AudioSlice {
    pub audio_devices: Vec<AudioOutputDevice>,
    pub audio_pipeline: AudioPipelineTelemetry,
}

#[derive(Debug, Clone)]
pub(crate) struct LyricsSlice {
    pub lyrics: LyricsState,
    pub lyrics_providers: Vec<LyricsProviderResult>,
    pub active_lyrics_provider_id: Option<String>,
    pub lyrics_offset_ms: i32,
    pub translated_lyrics: Option<Vec<String>>,
    pub romanized_lyrics: Option<Vec<String>>,
}

impl Default for LyricsSlice {
    fn default() -> Self {
        Self {
            lyrics: LyricsState::Idle,
            lyrics_providers: Vec::new(),
            active_lyrics_provider_id: None,
            lyrics_offset_ms: 0,
            translated_lyrics: None,
            romanized_lyrics: None,
        }
    }
}

#[derive(Debug, Clone, Default)]
pub(crate) struct DownloadsSlice {
    pub downloaded_tracks: Vec<DownloadedTrack>,
    pub downloaded_collections: Vec<DownloadedCollection>,
    pub synced_collection_ids: HashSet<String>,
    pub downloaded_track_ids: HashSet<String>,
    pub downloading_track_ids: HashSet<String>,
    pub upgrading_downloads: bool,
    pub downloads_total_bytes: u64,
}

#[derive(Debug, Clone, Default)]
pub(crate) struct ServersSlice {
    pub server_profiles: Vec<ServerProfile>,
    pub server_statuses: HashMap<String, String>,
    pub server_health: HashMap<String, ServerHealthReport>,
    pub server_speed_tests: HashMap<String, ServerSpeedTestReport>,
    pub server_speed_testing: HashSet<String>,
    pub active_server_id: Option<String>,
    pub server_libraries: Vec<ServerLibrary>,
    pub server_artists: Vec<HomeCard>,
    pub server_albums: Vec<HomeCard>,
    pub server_playlists: Vec<Playlist>,
    pub server_tracks: Vec<Track>,
    pub server_current_folder: Option<String>,
    pub server_loading: bool,
    pub server_test_result: Option<Result<String, String>>,
}

#[derive(Debug, Clone, Default)]
pub(crate) struct LocalSlice {
    pub local_scan: LocalScanResult,
    pub local_scanning: bool,
}

#[derive(Debug, Clone)]
pub(crate) struct StatsSlice {
    pub scrobble_status: ScrobbleUiStatus,
    pub stats_window: StatsWindow,
    pub stats_summary: StatsSummary,
    pub stats_loading: bool,
}

impl Default for StatsSlice {
    fn default() -> Self {
        Self {
            scrobble_status: ScrobbleUiStatus::default(),
            stats_window: StatsWindow::Week,
            stats_summary: StatsSummary::default(),
            stats_loading: false,
        }
    }
}

#[derive(Debug, Clone, Default)]
pub(crate) struct ConnectSlice {
    pub connect_running: bool,
    pub connect_http_port: Option<u16>,
    pub connect_pin: Option<String>,
    pub connect_paired_devices: Vec<PairedDeviceInfo>,
    pub connect_pending_pair: Option<PendingPairRequest>,
    pub connect_error: Option<String>,
    pub automix_models_ready: bool,
    pub automix_models_downloading: bool,
    pub automix_models_total_bytes: u64,
    pub automix_models_error: Option<String>,
}

/// Slice-owned state container for all 20 published UI slices.
#[derive(Debug, Clone, Default)]
pub(crate) struct PublishedState {
    pub snapshot_revision: u64,
    pub config: VersionedSlice<AppConfig>,
    pub status: VersionedSlice<StatusSlice>,
    pub auth: VersionedSlice<AuthSlice>,
    pub playlists: VersionedSlice<PlaylistsSlice>,
    pub home: VersionedSlice<HomeSlice>,
    pub explore: VersionedSlice<ExploreSlice>,
    pub radio: VersionedSlice<RadioSlice>,
    pub history: VersionedSlice<HistorySlice>,
    pub search: VersionedSlice<SearchSlice>,
    pub detail: VersionedSlice<DetailSlice>,
    pub liked: VersionedSlice<LikedSlice>,
    pub queue: VersionedSlice<QueueSlice>,
    pub playback: VersionedSlice<PlaybackSlice>,
    pub audio: VersionedSlice<AudioSlice>,
    pub lyrics: VersionedSlice<LyricsSlice>,
    pub downloads: VersionedSlice<DownloadsSlice>,
    pub servers: VersionedSlice<ServersSlice>,
    pub local: VersionedSlice<LocalSlice>,
    pub stats: VersionedSlice<StatsSlice>,
    pub connect: VersionedSlice<ConnectSlice>,
}

impl PublishedState {
    /// Collects the monotonic revision counters for all 20 slices.
    pub(crate) fn revisions(&self) -> SnapshotRevisions {
        SnapshotRevisions {
            config: self.config.revision(),
            status: self.status.revision(),
            auth: self.auth.revision(),
            playlists: self.playlists.revision(),
            home: self.home.revision(),
            explore: self.explore.revision(),
            radio: self.radio.revision(),
            history: self.history.revision(),
            search: self.search.revision(),
            detail: self.detail.revision(),
            liked: self.liked.revision(),
            queue: self.queue.revision(),
            playback: self.playback.revision(),
            audio: self.audio.revision(),
            lyrics: self.lyrics.revision(),
            downloads: self.downloads.revision(),
            servers: self.servers.revision(),
            local: self.local.revision(),
            stats: self.stats.revision(),
            connect: self.connect.revision(),
        }
    }

    /// Snapshots all 20 slices in O(1) via `Arc::clone`, without bumping `snapshot_revision`.
    pub(crate) fn snapshot_at_current_revision(&self, position_secs: f64) -> DesktopSnapshot {
        DesktopSnapshot {
            snapshot_revision: self.snapshot_revision,
            revisions: self.revisions(),
            position_secs,
            config: self.config.arc(),
            status: self.status.arc(),
            auth: self.auth.arc(),
            playlists: self.playlists.arc(),
            home: self.home.arc(),
            explore: self.explore.arc(),
            radio: self.radio.arc(),
            history: self.history.arc(),
            search: self.search.arc(),
            detail: self.detail.arc(),
            liked: self.liked.arc(),
            queue: self.queue.arc(),
            playback: self.playback.arc(),
            audio: self.audio.arc(),
            lyrics: self.lyrics.arc(),
            downloads: self.downloads.arc(),
            servers: self.servers.arc(),
            local: self.local.arc(),
            stats: self.stats.arc(),
            connect: self.connect.arc(),
        }
    }

    /// Advances `snapshot_revision` and produces a new [`DesktopSnapshot`] in O(1).
    pub(crate) fn publish_snapshot(&mut self, position_secs: f64) -> DesktopSnapshot {
        self.snapshot_revision = self.snapshot_revision.wrapping_add(1);
        self.snapshot_at_current_revision(position_secs)
    }
}
