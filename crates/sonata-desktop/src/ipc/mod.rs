//! Typed Tauri v2 IPC layer bridging `BackendHandle` / `DesktopSnapshot` to the React webview.
//!
//! 1. **DTO Projections**: Serializes initial `UiSnapshotDto` and revision-gated `UiSnapshotDeltaDto`
//!    events while stripping secret credentials and unproxied self-hosted artwork URLs.
//! 2. **Streaming State**: Deduplicates snapshots so 40ms playback ticks emit lightweight
//!    `ProgressTickDto` events and unchanged collections are omitted on `SnapshotDelta` ticks.
//! 3. **Command Dispatch**: Translates `BackendCmdDto` requests and re-exports Tauri IPC commands.

pub(crate) mod extensions;
pub(crate) mod library;
pub(crate) mod playback;
pub(crate) mod servers;
pub(crate) mod settings;
pub(crate) mod system;
#[cfg(test)]
mod tests;

pub(crate) use extensions::{
    extensions_add_registry, extensions_check_health, extensions_clear_session,
    extensions_complete_grant, extensions_fetch_registry, extensions_get_album,
    extensions_get_artist, extensions_get_playlist, extensions_get_snapshot, extensions_handle_url,
    extensions_install_from_file, extensions_install_from_registry,
    extensions_pending_verification, extensions_remove_registry, extensions_run_action,
    extensions_search, extensions_set_allow_local_network, extensions_set_priority,
    extensions_start_verification, extensions_uninstall, extensions_update_config,
};
pub(crate) use library::{
    format_playlist_export, NavTargetDto, UiAlbumDetailDto, UiArtistPageDto, UiDetailSliceDto,
    UiDownloadsSliceDto, UiExploreSliceDto, UiHistorySliceDto, UiHomeShelfDto, UiHomeSliceDto,
    UiLikedSliceDto, UiLocalSliceDto, UiMoodCategoryTileDto, UiMoodChipDto, UiPlaylistsSliceDto,
    UiRadioSliceDto, UiRichSearchResultDto, UiSearchSliceDto,
};
pub(crate) use playback::{
    AudioOutputDeviceDto, AudioPipelineDto, MixingStateDto, ProgressTickDto, UiAudioSliceDto,
    UiLyricsDto, UiLyricsProviderDto, UiLyricsSliceDto, UiPlaybackSliceDto, UiQueueSliceDto,
};
pub(crate) use servers::UiServersSliceDto;
pub(crate) use settings::{
    get_desktop_settings, update_desktop_settings, UiAuthSliceDto, UiBrowserOptionDto, UiConfigDto,
    UiConnectSliceDto, UiScrobbleStatusDto, UiStatsSliceDto, UiStatsSummaryDto, UiStatusSliceDto,
    UiUpdateCheckDto, UiYtAccountProfileDto,
};
pub(crate) use system::{
    get_platform, should_show_window_controls, window_close, window_minimize, window_set_mini_mode,
    window_start_dragging, window_toggle_fullscreen, window_toggle_maximize, SavedWindowBounds,
};

use self::library::{sanitize_ui_tracks, UiHomeCardDto as HomeCardDto};
use self::servers::sanitize_server_profile;
use self::settings::{default_true, format_discord_status, sanitize_eq_bands_slice};
use crate::backend::{BackendCmd, BackendHandle, DesktopSnapshot, SnapshotRevisions, UiWindowCmd};
use crate::settings::DesktopSettings;
use serde::{Deserialize, Serialize};
use sonata_core::player::RepeatMode;
use sonata_core::playlists::PersonalPlaylist;
use sonata_core::providers::catalog::ActiveProviderState;
use sonata_core::providers::hifi::VideoQualityStream;
use sonata_core::providers::servers::{
    ServerHealthReport, ServerKind, ServerLibrary, ServerProfile, ServerSpeedTestReport,
};
use sonata_core::providers::tidal::TidalDeviceAuthSession;
use sonata_core::providers::{CatalogProvider, Playlist, ProviderSource, StreamQualityTier, Track};
use sonata_core::stats::StatsWindow;
use sonata_runtime::config::NormalizationMode;
use sonata_runtime::connect::{PairedDeviceInfo, PendingPairRequest};
use sonata_runtime::downloads::{DownloadedCollection, DownloadedTrack};
use sonata_runtime::i18n::AppLanguage;
use std::collections::HashMap;
use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use tauri::ipc::Channel;
use tauri::State;

pub(crate) struct AppState {
    pub backend: BackendHandle,
    pub win_tx: tokio::sync::mpsc::UnboundedSender<UiWindowCmd>,
    pub settings: Mutex<DesktopSettings>,
    pub mini_restore_bounds: Mutex<Option<SavedWindowBounds>>,
    pub subscribe_task: Mutex<(u64, Option<tauri::async_runtime::JoinHandle<()>>)>,
}

#[derive(Debug, Clone, Serialize)]
pub(crate) struct UiSnapshotDto {
    pub config: UiConfigDto,
    pub active_nav: NavTargetDto,
    pub status_line: String,
    pub available_browsers: Vec<UiBrowserOptionDto>,
    pub signed_in_browser: Option<String>,
    pub user_profile: Option<UiYtAccountProfileDto>,
    pub user_avatar_path: Option<String>,
    pub signing_in: bool,
    pub sign_in_error: Option<String>,
    pub provider_state: ActiveProviderState,
    pub tidal_device_auth: Option<TidalDeviceAuthSession>,
    pub ytm_playlists: Vec<Playlist>,
    pub library_albums: Vec<HomeCardDto>,
    pub library_artists: Vec<HomeCardDto>,
    pub library_extras_loading: bool,
    pub home_chips: Vec<UiMoodChipDto>,
    pub active_home_chip: Option<UiMoodChipDto>,
    pub home_shelves: Vec<UiHomeShelfDto>,
    pub home_loading: bool,
    pub home_error: Option<String>,
    pub explore_shelves: Vec<UiHomeShelfDto>,
    pub mood_tiles: Vec<UiMoodCategoryTileDto>,
    pub explore_loading: bool,
    pub mood_page_title: String,
    pub mood_page_shelves: Vec<UiHomeShelfDto>,
    pub mood_page_loading: bool,
    pub shelf_detail: Option<UiHomeShelfDto>,
    pub radio_shelves: Vec<UiHomeShelfDto>,
    pub radio_loading: bool,
    pub history_tracks: Vec<Track>,
    pub history_loading: bool,
    pub last_played_tracks: Vec<Track>,
    pub recent_searches: Vec<String>,
    pub search_suggestions: Vec<String>,
    pub search_query: String,
    pub search_results: Vec<Track>,
    pub search_rich: UiRichSearchResultDto,
    pub search_loading: bool,
    pub playlist_id: Option<String>,
    pub playlist_heading: String,
    pub playlist_subtitle: String,
    pub playlist_cover_url: Option<String>,
    pub playlist_editable: bool,
    pub playlist_tracks: Vec<Track>,
    pub playlist_loading: bool,
    pub album_detail: Option<UiAlbumDetailDto>,
    pub album_loading: bool,
    pub album_error: Option<String>,
    pub artist_page: Option<UiArtistPageDto>,
    pub artist_banner_url: Option<String>,
    pub artist_loading: bool,
    pub artist_error: Option<String>,
    pub liked_track_ids: Vec<String>,
    pub queue: Vec<Track>,
    pub current_index: Option<usize>,
    pub paused: bool,
    pub muted: bool,
    pub position_secs: f64,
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
    pub audio_devices: Vec<AudioOutputDeviceDto>,
    pub audio_pipeline: AudioPipelineDto,
    pub sleep_timer_remaining_secs: Option<u64>,
    pub video_mode: bool,
    pub video_loading: bool,
    pub has_music_video_candidate: bool,
    pub available_video_qualities: Vec<String>,
    pub lyrics: UiLyricsDto,
    pub lyrics_providers: Vec<UiLyricsProviderDto>,
    pub active_lyrics_provider_id: Option<String>,
    pub lyrics_offset_ms: i32,
    pub translated_lyrics: Option<Vec<String>>,
    pub romanized_lyrics: Option<Vec<String>>,
    pub art_path: Option<String>,
    pub ambient_rgb: (u8, u8, u8),
    pub has_motion_cover: bool,
    pub motion_cover_path: Option<String>,
    pub spotify_notice: Option<String>,
    pub update_info: Option<UiUpdateCheckDto>,
    pub checking_updates: bool,
    pub downloaded_tracks: Vec<DownloadedTrack>,
    pub downloaded_collections: Vec<DownloadedCollection>,
    pub synced_collection_ids: Vec<String>,
    pub downloaded_track_ids: Vec<String>,
    pub downloading_track_ids: Vec<String>,
    pub upgrading_downloads: bool,
    pub downloads_total_bytes: u64,
    pub discord_status: String,
    pub server_profiles: Vec<ServerProfile>,
    pub server_statuses: HashMap<String, String>,
    pub server_health: HashMap<String, ServerHealthReport>,
    pub server_speed_tests: HashMap<String, ServerSpeedTestReport>,
    pub server_speed_testing: Vec<String>,
    pub active_server_id: Option<String>,
    pub server_libraries: Vec<ServerLibrary>,
    pub server_artists: Vec<HomeCardDto>,
    pub server_albums: Vec<HomeCardDto>,
    pub server_playlists: Vec<Playlist>,
    pub server_tracks: Vec<Track>,
    pub server_current_folder: Option<String>,
    pub server_loading: bool,
    pub server_test_result: Option<Result<String, String>>,
    pub local_tracks: Vec<Track>,
    pub local_scanning: bool,
    pub personal_playlists: Vec<PersonalPlaylist>,
    pub scrobble_status: UiScrobbleStatusDto,
    pub stats_window: StatsWindow,
    pub stats_summary: UiStatsSummaryDto,
    pub stats_loading: bool,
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
    pub mixing_state: Option<MixingStateDto>,
}

impl From<&DesktopSnapshot> for UiSnapshotDto {
    fn from(s: &DesktopSnapshot) -> Self {
        Self {
            config: UiConfigDto::from(&s.config),
            active_nav: NavTargetDto::from(&s.active_nav),
            status_line: s.status_line.clone(),
            available_browsers: s
                .available_browsers
                .iter()
                .map(UiBrowserOptionDto::from)
                .collect(),
            signed_in_browser: s.signed_in_browser.clone(),
            user_profile: s.user_profile.as_ref().map(UiYtAccountProfileDto::from),
            user_avatar_path: s
                .user_avatar_path
                .as_ref()
                .map(|p| p.to_string_lossy().into_owned()),
            signing_in: s.signing_in,
            sign_in_error: s.sign_in_error.clone(),
            provider_state: s.provider_state.clone(),
            tidal_device_auth: s.tidal_device_auth.clone(),
            ytm_playlists: s.ytm_playlists.clone(),
            library_albums: s.library_albums.iter().map(HomeCardDto::from).collect(),
            library_artists: s.library_artists.iter().map(HomeCardDto::from).collect(),
            library_extras_loading: s.library_extras_loading,
            home_chips: s.home_chips.iter().map(UiMoodChipDto::from).collect(),
            active_home_chip: s.active_home_chip.as_ref().map(UiMoodChipDto::from),
            home_shelves: s.home_shelves.iter().map(UiHomeShelfDto::from).collect(),
            home_loading: s.home_loading,
            home_error: s.home_error.clone(),
            explore_shelves: s.explore_shelves.iter().map(UiHomeShelfDto::from).collect(),
            mood_tiles: s
                .mood_tiles
                .iter()
                .map(UiMoodCategoryTileDto::from)
                .collect(),
            explore_loading: s.explore_loading,
            mood_page_title: s.mood_page_title.clone(),
            mood_page_shelves: s
                .mood_page_shelves
                .iter()
                .map(UiHomeShelfDto::from)
                .collect(),
            mood_page_loading: s.mood_page_loading,
            shelf_detail: s.shelf_detail.as_ref().map(UiHomeShelfDto::from),
            radio_shelves: s.radio_shelves.iter().map(UiHomeShelfDto::from).collect(),
            radio_loading: s.radio_loading,
            history_tracks: sanitize_ui_tracks(&s.history_tracks),
            history_loading: s.history_loading,
            last_played_tracks: sanitize_ui_tracks(&s.last_played_tracks),
            recent_searches: s.recent_searches.clone(),
            search_suggestions: s.search_suggestions.clone(),
            search_query: s.search_query.clone(),
            search_results: sanitize_ui_tracks(&s.search_results),
            search_rich: UiRichSearchResultDto::from(&s.search_rich),
            search_loading: s.search_loading,
            playlist_id: s.playlist_id.clone(),
            playlist_heading: s.playlist_heading.clone(),
            playlist_subtitle: s.playlist_subtitle.clone(),
            playlist_cover_url: s.playlist_cover_url.clone(),
            playlist_editable: s.playlist_editable,
            playlist_tracks: sanitize_ui_tracks(&s.playlist_tracks),
            playlist_loading: s.playlist_loading,
            album_detail: s.album_detail.as_ref().map(UiAlbumDetailDto::from),
            album_loading: s.album_loading,
            album_error: s.album_error.clone(),
            artist_page: s.artist_page.as_ref().map(UiArtistPageDto::from),
            artist_banner_url: s.artist_banner_url.clone(),
            artist_loading: s.artist_loading,
            artist_error: s.artist_error.clone(),
            liked_track_ids: s.liked_track_ids.iter().cloned().collect(),
            queue: sanitize_ui_tracks(&s.queue),
            current_index: s.current_index,
            paused: s.paused,
            muted: s.muted,
            position_secs: s.position_secs,
            duration_secs: s.duration_secs,
            volume: s.volume,
            shuffle: s.shuffle,
            repeat: s.repeat,
            autoplay: s.autoplay,
            stream_badge: s.stream_badge.clone(),
            upgrading_quality: s.upgrading_quality,
            loading_track: s.loading_track,
            playback_speed: s.playback_speed,
            skip_silence: s.skip_silence,
            bit_transparent_dsp: s.bit_transparent_dsp,
            audio_devices: s
                .audio_devices
                .iter()
                .map(AudioOutputDeviceDto::from)
                .collect(),
            audio_pipeline: AudioPipelineDto::from(&s.audio_pipeline),
            sleep_timer_remaining_secs: s.sleep_timer_remaining_secs,
            video_mode: s.video_mode,
            video_loading: s.video_loading,
            has_music_video_candidate: s.music_video_candidate.is_some(),
            available_video_qualities: s
                .available_video_qualities
                .iter()
                .map(|q: &VideoQualityStream| q.quality_label.clone())
                .collect(),
            lyrics: UiLyricsDto::from(&s.lyrics),
            lyrics_providers: s
                .lyrics_providers
                .iter()
                .map(UiLyricsProviderDto::from)
                .collect(),
            active_lyrics_provider_id: s.active_lyrics_provider_id.clone(),
            lyrics_offset_ms: s.lyrics_offset_ms,
            translated_lyrics: s.translated_lyrics.clone(),
            romanized_lyrics: s.romanized_lyrics.clone(),
            art_path: s
                .art_path
                .as_ref()
                .map(|p| p.to_string_lossy().into_owned()),
            ambient_rgb: s.ambient_rgb,
            has_motion_cover: s.motion_cover_path.is_some(),
            motion_cover_path: s
                .motion_cover_path
                .as_ref()
                .map(|p| p.to_string_lossy().into_owned()),
            spotify_notice: s.spotify_notice.clone(),
            update_info: s.update_info.as_ref().map(UiUpdateCheckDto::from),
            checking_updates: s.checking_updates,
            downloaded_tracks: s.downloaded_tracks.clone(),
            downloaded_collections: s.downloaded_collections.clone(),
            synced_collection_ids: s.synced_collection_ids.iter().cloned().collect(),
            downloaded_track_ids: s.downloaded_track_ids.iter().cloned().collect(),
            downloading_track_ids: s.downloading_track_ids.iter().cloned().collect(),
            upgrading_downloads: s.upgrading_downloads,
            downloads_total_bytes: s.downloads_total_bytes,
            discord_status: format_discord_status(&s.discord_status, s.config.language),
            server_profiles: s
                .server_profiles
                .iter()
                .map(sanitize_server_profile)
                .collect(),
            server_statuses: s.server_statuses.clone(),
            server_health: s.server_health.clone(),
            server_speed_tests: s.server_speed_tests.clone(),
            server_speed_testing: s.server_speed_testing.iter().cloned().collect(),
            active_server_id: s.active_server_id.clone(),
            server_libraries: s.server_libraries.clone(),
            server_artists: s.server_artists.iter().map(HomeCardDto::from).collect(),
            server_albums: s.server_albums.iter().map(HomeCardDto::from).collect(),
            server_playlists: s.server_playlists.clone(),
            server_tracks: sanitize_ui_tracks(&s.server_tracks),
            server_current_folder: s.server_current_folder.clone(),
            server_loading: s.server_loading,
            server_test_result: s.server_test_result.clone(),
            local_tracks: s.local_scan.tracks.clone(),
            local_scanning: s.local_scanning,
            personal_playlists: s.personal_playlists.clone(),
            scrobble_status: UiScrobbleStatusDto {
                lastfm_enabled: s.scrobble_status.lastfm_enabled,
                lastfm_configured: s.scrobble_status.lastfm_configured,
                lastfm_username: s.scrobble_status.lastfm_username.clone(),
                lastfm_api_key: s.scrobble_status.lastfm_api_key.clone(),
                listenbrainz_enabled: s.scrobble_status.listenbrainz_enabled,
                listenbrainz_configured: s.scrobble_status.listenbrainz_configured,
                listenbrainz_username: s.scrobble_status.listenbrainz_username.clone(),
                last_error: s.scrobble_status.last_error.clone(),
            },
            stats_window: s.stats_window,
            stats_summary: UiStatsSummaryDto::from(&s.stats_summary),
            stats_loading: s.stats_loading,
            connect_running: s.connect_running,
            connect_http_port: s.connect_http_port,
            connect_pin: s.connect_pin.clone(),
            connect_paired_devices: s.connect_paired_devices.clone(),
            connect_pending_pair: s.connect_pending_pair.clone(),
            connect_error: s.connect_error.clone(),
            automix_models_ready: s.automix_models_ready,
            automix_models_downloading: s.automix_models_downloading,
            automix_models_total_bytes: s.automix_models_total_bytes,
            automix_models_error: s.automix_models_error.clone(),
            mixing_state: s.mixing_state.as_ref().map(MixingStateDto::from),
        }
    }
}

#[derive(Debug, Clone, Serialize, Default)]
pub(crate) struct UiSnapshotDeltaDto {
    pub snapshot_revision: u64,
    pub revisions: SnapshotRevisions,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub config: Option<UiConfigDto>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub status: Option<UiStatusSliceDto>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub auth: Option<UiAuthSliceDto>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub playlists: Option<UiPlaylistsSliceDto>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub home: Option<UiHomeSliceDto>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub explore: Option<UiExploreSliceDto>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub radio: Option<UiRadioSliceDto>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub history: Option<UiHistorySliceDto>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub search: Option<UiSearchSliceDto>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub detail: Option<UiDetailSliceDto>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub liked: Option<UiLikedSliceDto>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub queue: Option<UiQueueSliceDto>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub playback: Option<UiPlaybackSliceDto>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub audio: Option<UiAudioSliceDto>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub lyrics: Option<UiLyricsSliceDto>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub downloads: Option<UiDownloadsSliceDto>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub servers: Option<UiServersSliceDto>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub local: Option<UiLocalSliceDto>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub stats: Option<UiStatsSliceDto>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub connect: Option<UiConnectSliceDto>,
}

impl UiSnapshotDeltaDto {
    pub(crate) fn from_diff(
        prev: &SnapshotRevisions,
        next: &DesktopSnapshot,
        live_pos: f64,
        live_dur: f64,
    ) -> Self {
        let r = &next.revisions;
        Self {
            snapshot_revision: next.snapshot_revision,
            revisions: *r,
            config: (r.config != prev.config).then(|| UiConfigDto::from(&next.config)),
            status: (r.status != prev.status).then(|| UiStatusSliceDto::from(next)),
            auth: (r.auth != prev.auth).then(|| UiAuthSliceDto::from(next)),
            playlists: (r.playlists != prev.playlists).then(|| UiPlaylistsSliceDto::from(next)),
            home: (r.home != prev.home).then(|| UiHomeSliceDto::from(next)),
            explore: (r.explore != prev.explore).then(|| UiExploreSliceDto::from(next)),
            radio: (r.radio != prev.radio).then(|| UiRadioSliceDto::from(next)),
            history: (r.history != prev.history).then(|| UiHistorySliceDto::from(next)),
            search: (r.search != prev.search).then(|| UiSearchSliceDto::from(next)),
            detail: (r.detail != prev.detail).then(|| UiDetailSliceDto::from(next)),
            liked: (r.liked != prev.liked).then(|| UiLikedSliceDto::from(next)),
            queue: (r.queue != prev.queue).then(|| UiQueueSliceDto::from(next)),
            playback: (r.playback != prev.playback)
                .then(|| UiPlaybackSliceDto::from_snapshot(next, live_pos, live_dur)),
            audio: (r.audio != prev.audio).then(|| UiAudioSliceDto::from(next)),
            lyrics: (r.lyrics != prev.lyrics).then(|| UiLyricsSliceDto::from(next)),
            downloads: (r.downloads != prev.downloads).then(|| UiDownloadsSliceDto::from(next)),
            servers: (r.servers != prev.servers).then(|| UiServersSliceDto::from(next)),
            local: (r.local != prev.local).then(|| UiLocalSliceDto::from(next)),
            stats: (r.stats != prev.stats).then(|| UiStatsSliceDto::from(next)),
            connect: (r.connect != prev.connect).then(|| UiConnectSliceDto::from(next)),
        }
    }
}

#[derive(Debug, Clone, Serialize)]
#[serde(tag = "type", content = "data")]
pub(crate) enum BackendStreamEvent {
    Snapshot(Box<UiSnapshotDto>),
    SnapshotDelta(Box<UiSnapshotDeltaDto>),
    Progress(ProgressTickDto),
}

#[derive(Debug, Deserialize)]
#[serde(tag = "type")]
pub(crate) enum BackendCmdDto {
    Navigate {
        target: NavTargetDto,
    },
    OpenCollection {
        id: String,
        title: String,
        subtitle: String,
        thumbnail_url: Option<String>,
        editable: bool,
    },
    OpenArtist {
        id: String,
    },
    OpenArtistByName {
        name: String,
    },
    OpenAlbum {
        album_id: Option<String>,
        title: String,
        artist: String,
        thumbnail_url: Option<String>,
    },
    OpenMoodCategory {
        title: String,
        browse_id: String,
        params: String,
    },
    OpenMoodByTitle {
        title: String,
    },
    OpenShelfDetail {
        shelf: UiHomeShelfDto,
    },
    SelectHomeChip {
        chip: Option<UiMoodChipDto>,
    },
    RefreshActivePlaylist,
    RefreshHome,
    RefreshExplore,
    RefreshRadio,
    RefreshLibrary,
    RefreshHistory,
    RefreshAccount,
    StartTrackRadio {
        track: Track,
    },
    StartQuickRadio,
    SignInWithBrowser {
        browser_id: String,
    },
    ClearSignInError,
    SignOut,
    FetchSearchSuggestions {
        query: String,
    },
    Search {
        query: String,
    },
    PlayTracks {
        tracks: Vec<Track>,
        start_index: usize,
        shuffle: bool,
    },
    PlayQueueIndex {
        index: usize,
    },
    PlayTrackNext {
        track: Track,
    },
    AddTrackToQueue {
        track: Track,
    },
    RemoveFromQueue {
        index: usize,
    },
    MoveQueueItem {
        from: usize,
        to: usize,
    },
    ClearQueue,
    ShuffleQueue,
    TogglePause,
    SetPaused {
        paused: bool,
    },
    Stop,
    NextTrack,
    PrevTrack,
    SeekAbsolute {
        secs: f64,
    },
    SeekRelative {
        secs: f64,
    },
    SetVolume {
        volume: u8,
    },
    ToggleMute,
    ToggleShuffle,
    SetShuffle {
        shuffle: bool,
    },
    CycleRepeat,
    SetRepeat {
        mode: RepeatMode,
    },
    ToggleAutoplay,
    ToggleHiFi,
    ToggleJioSaavn,
    TogglePersonalOnlyMode,
    SetAutoDownloadLiked {
        enabled: bool,
    },
    ToggleLocalMusicEnabled,
    AddLocalMusicDir {
        path: String,
    },
    RemoveLocalMusicDir {
        path: String,
    },
    ScanLocalMusic,
    ToggleAttributePersonalToYtm,
    StepCacheLimit {
        up: bool,
    },
    ToggleMotionCovers,
    ToggleReduceMotion,
    SetLanguage {
        language: AppLanguage,
    },
    SetPlaybackSpeed {
        speed: f64,
    },
    ToggleSkipSilence,
    SetSleepTimer {
        minutes: Option<u64>,
    },
    ToggleLyricsTranslate,
    ToggleLyricsRomanize,
    SetLyricsOffset {
        offset_ms: i32,
    },
    StepLyricsOffset {
        delta_ms: i32,
    },
    SetVideoMode {
        enabled: bool,
    },
    SetVideoQuality {
        quality: String,
    },
    ToggleLike {
        track: Track,
    },
    ToggleSaveAlbum,
    ToggleSavePlaylist {
        id: String,
        title: String,
        thumbnail_url: Option<String>,
        save: bool,
    },
    CreateYtmPlaylist {
        name: String,
    },
    CreatePersonalPlaylist {
        name: String,
    },
    SaveQueueAsPersonalPlaylist {
        name: String,
    },
    ImportPersonalPlaylist {
        content: String,
        fallback_name: String,
    },
    DeduplicatePersonalPlaylist {
        id: String,
    },
    ExportPlaylist {
        name: String,
        tracks: Vec<Track>,
        format: String,
    },
    DeletePersonalPlaylist {
        id: String,
    },
    EditPlaylist {
        playlist_id: String,
        title: Option<String>,
        #[serde(default)]
        description: Option<String>,
        #[serde(default)]
        privacy: Option<String>,
        #[serde(default)]
        cover_path: Option<String>,
        #[serde(default)]
        cover_base64: Option<String>,
        #[serde(default)]
        cover_mime: Option<String>,
    },
    ReorderPlaylistTrack {
        playlist_id: String,
        from_index: usize,
        to_index: usize,
    },
    ReorderPersonalPlaylistTrack {
        playlist_id: String,
        from_index: usize,
        to_index: usize,
    },
    AddTrackToPlaylist {
        track: Track,
        playlist_id: String,
        playlist_name: String,
    },
    AddTrackToPersonalPlaylist {
        track: Track,
        playlist_id: String,
    },
    RemoveTrackFromPlaylist {
        index: usize,
    },
    ClickLinkSpotify,
    CheckForUpdates,
    RefreshDownloads,
    DownloadTrack {
        track: Track,
        collection_id: Option<String>,
        collection_title: Option<String>,
    },
    RemoveDownloadedTrack {
        track_id: String,
    },
    DownloadCollection {
        collection_id: String,
        title: String,
        source: ProviderSource,
        artwork_url: Option<String>,
        tracks: Vec<Track>,
    },
    RemoveDownloadedCollection {
        collection_id: String,
    },
    SetDownloadsDir {
        path: Option<String>,
    },
    StepDownloadsLimit {
        up: bool,
    },
    ClearAllDownloads,
    ToggleDiscordRpc,
    RefreshServers,
    SaveServerProfile {
        id: Option<String>,
        name: String,
        kind: ServerKind,
        base_url: String,
        username: Option<String>,
        password: Option<String>,
        api_key: Option<String>,
        bearer_token: Option<String>,
        #[serde(default)]
        share: Option<String>,
        #[serde(default)]
        allow_insecure_lan_http: bool,
    },
    TestServerDraft {
        name: String,
        kind: ServerKind,
        base_url: String,
        username: Option<String>,
        password: Option<String>,
        api_key: Option<String>,
        bearer_token: Option<String>,
        #[serde(default)]
        share: Option<String>,
        #[serde(default)]
        allow_insecure_lan_http: bool,
    },
    ProbeServerHealth {
        id: String,
    },
    RunServerSpeedTest {
        id: String,
    },
    ToggleServerEnabled {
        id: String,
    },
    RemoveServerProfile {
        id: String,
    },
    SelectServer {
        server_id: String,
    },
    SetWindowAddress {
        addr: Option<String>,
    },
    SetUiCompact {
        compact: bool,
    },
    ToggleGapless,
    SetCrossfade {
        secs: u8,
    },
    ToggleAutomix,
    DownloadAutomixModels,
    DeleteAutomixModels,
    SetEqualizer {
        enabled: bool,
        bands_db: Vec<f32>,
        #[serde(default = "default_true")]
        persist: bool,
    },
    SetEqualizerPreamp {
        preamp_db: f32,
        #[serde(default = "default_true")]
        persist: bool,
    },
    SaveCustomEqPreset {
        name: String,
        bands_db: Vec<f32>,
    },
    DeleteCustomEqPreset {
        name: String,
    },
    SetDeviceAutoEqEnabled {
        enabled: bool,
    },
    SetDeviceEqProfile {
        device: String,
        preset: Option<String>,
    },
    SetNormalizationMode {
        mode: NormalizationMode,
    },
    SetAudioDevice {
        device: String,
    },
    SetAudioExclusive {
        enabled: bool,
    },
    ToggleBitPerfectMode,
    RefreshAudioDevices,
    SaveScrobbleConfig {
        lastfm_enabled: bool,
        lastfm_api_key: String,
        lastfm_api_secret: Option<String>,
        lastfm_session_key: Option<String>,
        lastfm_username: String,
        listenbrainz_enabled: bool,
        listenbrainz_token: Option<String>,
        listenbrainz_username: String,
    },
    ClearScrobbleBackend {
        lastfm: bool,
        listenbrainz: bool,
    },
    LoadListeningStats {
        window: StatsWindow,
    },
    ToggleConnect,
    SetConnectDeviceName {
        name: String,
    },
    RegenerateConnectPin,
    UnpairConnectDevice {
        device_id: String,
    },
    ApproveConnectPair {
        request_id: String,
    },
    RejectConnectPair {
        request_id: String,
    },
    SetActiveProvider {
        provider: CatalogProvider,
    },
    SignOutProvider {
        provider: CatalogProvider,
    },
    SignInDeezerArl {
        arl: String,
    },
    SignInQobuzCredentials {
        email_or_username: String,
        password: String,
    },
    SignInQobuzToken {
        token: String,
    },
    StartTidalDeviceAuth,
    PollTidalDeviceAuth {
        device_code: String,
    },
    CancelTidalDeviceAuth,
    SetAudioQuality {
        tier: StreamQualityTier,
    },
    SelectLyricsProvider {
        provider_id: String,
    },
    SetLyricsProviderOrder {
        order: Vec<String>,
    },
    SetAutoUpgradeDownloadsToFlac {
        enabled: bool,
    },
    UpgradeLossyDownloads,
    SetSmartSyncIntervalHours {
        hours: u8,
    },
    SetActiveUserCounterEnabled {
        enabled: bool,
    },
    DeleteRemotePlaylist {
        playlist_id: String,
    },
    ToggleFollowArtist {
        channel_id: String,
        subscribe: bool,
    },
}

impl From<BackendCmdDto> for BackendCmd {
    fn from(cmd: BackendCmdDto) -> Self {
        match cmd {
            BackendCmdDto::Navigate { target } => Self::Navigate(target.into()),
            BackendCmdDto::OpenCollection {
                id,
                title,
                subtitle,
                thumbnail_url,
                editable,
            } => Self::OpenCollection {
                id,
                title,
                subtitle,
                thumbnail_url,
                editable,
            },
            BackendCmdDto::OpenArtist { id } => Self::OpenArtist(id),
            BackendCmdDto::OpenArtistByName { name } => Self::OpenArtistByName(name),
            BackendCmdDto::OpenAlbum {
                album_id,
                title,
                artist,
                thumbnail_url,
            } => Self::OpenAlbum {
                album_id,
                title,
                artist,
                thumbnail_url,
            },
            BackendCmdDto::OpenMoodCategory {
                title,
                browse_id,
                params,
            } => Self::OpenMoodCategory {
                title,
                browse_id,
                params,
            },
            BackendCmdDto::OpenMoodByTitle { title } => Self::OpenMoodByTitle(title),
            BackendCmdDto::OpenShelfDetail { shelf } => Self::OpenShelfDetail(shelf.into()),
            BackendCmdDto::SelectHomeChip { chip } => Self::SelectHomeChip(chip.map(Into::into)),
            BackendCmdDto::RefreshActivePlaylist => Self::RefreshActivePlaylist,
            BackendCmdDto::RefreshHome => Self::RefreshHome,
            BackendCmdDto::RefreshExplore => Self::RefreshExplore,
            BackendCmdDto::RefreshRadio => Self::RefreshRadio,
            BackendCmdDto::RefreshLibrary => Self::RefreshLibrary,
            BackendCmdDto::RefreshHistory => Self::RefreshHistory,
            BackendCmdDto::RefreshAccount => Self::RefreshAccount,
            BackendCmdDto::StartTrackRadio { track } => Self::StartTrackRadio(track),
            BackendCmdDto::StartQuickRadio => Self::StartQuickRadio,
            BackendCmdDto::SignInWithBrowser { browser_id } => Self::SignInWithBrowser(browser_id),
            BackendCmdDto::ClearSignInError => Self::ClearSignInError,
            BackendCmdDto::SignOut => Self::SignOut,
            BackendCmdDto::FetchSearchSuggestions { query } => Self::FetchSearchSuggestions(query),
            BackendCmdDto::Search { query } => Self::Search(query),
            BackendCmdDto::PlayTracks {
                tracks,
                start_index,
                shuffle,
            } => Self::PlayTracks {
                tracks,
                start_index,
                shuffle,
            },
            BackendCmdDto::PlayQueueIndex { index } => Self::PlayQueueIndex(index),
            BackendCmdDto::PlayTrackNext { track } => Self::PlayTrackNext(track),
            BackendCmdDto::AddTrackToQueue { track } => Self::AddTrackToQueue(track),
            BackendCmdDto::RemoveFromQueue { index } => Self::RemoveFromQueue(index),
            BackendCmdDto::MoveQueueItem { from, to } => Self::MoveQueueItem { from, to },
            BackendCmdDto::ClearQueue => Self::ClearQueue,
            BackendCmdDto::ShuffleQueue => Self::ShuffleQueue,
            BackendCmdDto::TogglePause => Self::TogglePause,
            BackendCmdDto::SetPaused { paused } => Self::SetPaused(paused),
            BackendCmdDto::Stop => Self::Stop,
            BackendCmdDto::NextTrack => Self::NextTrack,
            BackendCmdDto::PrevTrack => Self::PrevTrack,
            BackendCmdDto::SeekAbsolute { secs } => Self::SeekAbsolute(secs),
            BackendCmdDto::SeekRelative { secs } => Self::SeekRelative(secs),
            BackendCmdDto::SetVolume { volume } => Self::SetVolume(volume),
            BackendCmdDto::ToggleMute => Self::ToggleMute,
            BackendCmdDto::ToggleShuffle => Self::ToggleShuffle,
            BackendCmdDto::SetShuffle { shuffle } => Self::SetShuffle(shuffle),
            BackendCmdDto::CycleRepeat => Self::CycleRepeat,
            BackendCmdDto::SetRepeat { mode } => Self::SetRepeat(mode),
            BackendCmdDto::ToggleAutoplay => Self::ToggleAutoplay,
            BackendCmdDto::ToggleHiFi => Self::ToggleHiFi,
            BackendCmdDto::ToggleJioSaavn => Self::ToggleJioSaavn,
            BackendCmdDto::TogglePersonalOnlyMode => Self::TogglePersonalOnlyMode,
            BackendCmdDto::SetAutoDownloadLiked { enabled } => Self::SetAutoDownloadLiked(enabled),
            BackendCmdDto::ToggleLocalMusicEnabled => Self::ToggleLocalMusicEnabled,
            BackendCmdDto::AddLocalMusicDir { path } => Self::AddLocalMusicDir(PathBuf::from(path)),
            BackendCmdDto::RemoveLocalMusicDir { path } => {
                Self::RemoveLocalMusicDir(PathBuf::from(path))
            }
            BackendCmdDto::ScanLocalMusic => Self::ScanLocalMusic,
            BackendCmdDto::ToggleAttributePersonalToYtm => Self::ToggleAttributePersonalToYtm,
            BackendCmdDto::StepCacheLimit { up } => Self::StepCacheLimit(up),
            BackendCmdDto::ToggleMotionCovers => Self::ToggleMotionCovers,
            BackendCmdDto::ToggleReduceMotion => Self::ToggleReduceMotion,
            BackendCmdDto::SetLanguage { language } => Self::SetLanguage(language),
            BackendCmdDto::SetPlaybackSpeed { speed } => Self::SetPlaybackSpeed(speed),
            BackendCmdDto::ToggleSkipSilence => Self::ToggleSkipSilence,
            BackendCmdDto::SetSleepTimer { minutes } => {
                Self::SetSleepTimer(minutes.map(|value| value.saturating_mul(60)))
            }
            BackendCmdDto::ToggleLyricsTranslate => Self::ToggleLyricsTranslate,
            BackendCmdDto::ToggleLyricsRomanize => Self::ToggleLyricsRomanize,
            BackendCmdDto::SetLyricsOffset { offset_ms } => Self::SetLyricsOffset { offset_ms },
            BackendCmdDto::StepLyricsOffset { delta_ms } => Self::StepLyricsOffset { delta_ms },
            BackendCmdDto::SetVideoMode { enabled } => Self::SetVideoMode(enabled),
            BackendCmdDto::SetVideoQuality { quality } => Self::SetVideoQuality(quality),
            BackendCmdDto::ToggleLike { track } => Self::ToggleLike(track),
            BackendCmdDto::ToggleSaveAlbum => Self::ToggleSaveAlbum,
            BackendCmdDto::ToggleSavePlaylist {
                id,
                title,
                thumbnail_url,
                save,
            } => Self::ToggleSavePlaylist {
                id,
                title,
                thumbnail_url,
                save,
            },
            BackendCmdDto::CreateYtmPlaylist { name } => Self::CreateYtmPlaylist(name),
            BackendCmdDto::CreatePersonalPlaylist { name } => Self::CreatePersonalPlaylist(name),
            BackendCmdDto::SaveQueueAsPersonalPlaylist { name } => {
                Self::SaveQueueAsPersonalPlaylist(name)
            }
            BackendCmdDto::ImportPersonalPlaylist {
                content,
                fallback_name,
            } => Self::ImportPersonalPlaylist {
                content,
                fallback_name,
            },
            BackendCmdDto::DeduplicatePersonalPlaylist { id } => {
                Self::DeduplicatePersonalPlaylist(id)
            }
            BackendCmdDto::ExportPlaylist {
                name,
                tracks,
                format,
            } => Self::ExportPlaylist {
                name,
                tracks,
                format,
            },
            BackendCmdDto::DeletePersonalPlaylist { id } => Self::DeletePersonalPlaylist(id),
            BackendCmdDto::EditPlaylist {
                playlist_id,
                title,
                description,
                privacy,
                cover_path,
                cover_base64,
                cover_mime,
            } => Self::EditPlaylist {
                playlist_id,
                title,
                description,
                privacy,
                cover_path: cover_path
                    .map(|p| p.trim().to_string())
                    .filter(|p| !p.is_empty())
                    .map(PathBuf::from),
                cover_base64: cover_base64
                    .map(|b| b.trim().to_string())
                    .filter(|b| !b.is_empty()),
                cover_mime: cover_mime
                    .map(|m| m.trim().to_string())
                    .filter(|m| !m.is_empty()),
            },
            BackendCmdDto::ReorderPlaylistTrack {
                playlist_id,
                from_index,
                to_index,
            } => Self::ReorderPlaylistTrack {
                playlist_id,
                from_index,
                to_index,
            },
            BackendCmdDto::ReorderPersonalPlaylistTrack {
                playlist_id,
                from_index,
                to_index,
            } => Self::ReorderPersonalPlaylistTrack {
                playlist_id,
                from_index,
                to_index,
            },
            BackendCmdDto::AddTrackToPlaylist {
                track,
                playlist_id,
                playlist_name,
            } => Self::AddTrackToPlaylist {
                track,
                playlist_id,
                playlist_name,
            },
            BackendCmdDto::AddTrackToPersonalPlaylist { track, playlist_id } => {
                Self::AddTrackToPersonalPlaylist { track, playlist_id }
            }
            BackendCmdDto::RemoveTrackFromPlaylist { index } => {
                Self::RemoveTrackFromPlaylist(index)
            }
            BackendCmdDto::ClickLinkSpotify => Self::ClickLinkSpotify,
            BackendCmdDto::CheckForUpdates => Self::CheckForUpdates,
            BackendCmdDto::RefreshDownloads => Self::RefreshDownloads,
            BackendCmdDto::DownloadTrack {
                track,
                collection_id,
                collection_title,
            } => {
                let collection =
                    collection_id.map(|id| sonata_runtime::downloads::DownloadCollectionRef {
                        collection_id: id,
                        title: collection_title.unwrap_or_default(),
                        source: track.source,
                        artwork_url: track.thumbnail_url.clone(),
                        position: 0,
                    });
                Self::DownloadTrack { track, collection }
            }
            BackendCmdDto::RemoveDownloadedTrack { track_id } => {
                Self::RemoveDownloadedTrack(track_id)
            }
            BackendCmdDto::DownloadCollection {
                collection_id,
                title,
                source,
                artwork_url,
                tracks,
            } => Self::DownloadCollection {
                collection_id,
                title,
                source,
                artwork_url,
                tracks,
            },
            BackendCmdDto::RemoveDownloadedCollection { collection_id } => {
                Self::RemoveDownloadedCollection(collection_id)
            }
            BackendCmdDto::SetDownloadsDir { path } => {
                Self::SetDownloadsDir(path.map(PathBuf::from))
            }
            BackendCmdDto::StepDownloadsLimit { up } => Self::StepDownloadsLimit(up),
            BackendCmdDto::ClearAllDownloads => Self::ClearAllDownloads,
            BackendCmdDto::ToggleDiscordRpc => Self::ToggleDiscordRpc,
            BackendCmdDto::RefreshServers => Self::RefreshServers,
            BackendCmdDto::SaveServerProfile {
                id,
                name,
                kind,
                base_url,
                username,
                password,
                api_key,
                bearer_token,
                share,
                allow_insecure_lan_http,
            } => Self::SaveServerProfile {
                id,
                name,
                kind,
                base_url,
                username,
                password,
                api_key,
                bearer_token,
                share,
                domain: None,
                local_mount_path: None,
                allow_insecure_lan_http,
            },
            BackendCmdDto::TestServerDraft {
                name,
                kind,
                base_url,
                username,
                password,
                api_key,
                bearer_token,
                share,
                allow_insecure_lan_http,
            } => Self::TestServerDraft {
                name,
                kind,
                base_url,
                username,
                password,
                api_key,
                bearer_token,
                share,
                domain: None,
                local_mount_path: None,
                allow_insecure_lan_http,
            },
            BackendCmdDto::ProbeServerHealth { id } => Self::ProbeServerHealth(id),
            BackendCmdDto::RunServerSpeedTest { id } => Self::RunServerSpeedTest(id),
            BackendCmdDto::ToggleServerEnabled { id } => Self::ToggleServerEnabled(id),
            BackendCmdDto::RemoveServerProfile { id } => Self::RemoveServerProfile(id),
            BackendCmdDto::SelectServer { server_id } => Self::SelectServer {
                server_id,
                library_id: None,
                folder_path: None,
            },
            BackendCmdDto::SetWindowAddress { addr } => Self::SetWindowAddress(addr),
            BackendCmdDto::SetUiCompact { compact } => Self::SetUiCompact(compact),
            BackendCmdDto::ToggleGapless => Self::ToggleGapless,
            BackendCmdDto::SetCrossfade { secs } => Self::SetCrossfade(secs),
            BackendCmdDto::ToggleAutomix => Self::ToggleAutomix,
            BackendCmdDto::DownloadAutomixModels => Self::DownloadAutomixModels,
            BackendCmdDto::DeleteAutomixModels => Self::DeleteAutomixModels,
            BackendCmdDto::SetEqualizer {
                enabled,
                bands_db,
                persist,
            } => Self::SetEqualizer {
                enabled,
                bands_db: sanitize_eq_bands_slice(&bands_db),
                persist,
            },
            BackendCmdDto::SetEqualizerPreamp { preamp_db, persist } => {
                Self::SetEqualizerPreamp { preamp_db, persist }
            }
            BackendCmdDto::SaveCustomEqPreset { name, bands_db } => Self::SaveCustomEqPreset {
                name,
                bands_db: sanitize_eq_bands_slice(&bands_db),
            },
            BackendCmdDto::DeleteCustomEqPreset { name } => Self::DeleteCustomEqPreset { name },
            BackendCmdDto::SetDeviceAutoEqEnabled { enabled } => {
                Self::SetDeviceAutoEqEnabled { enabled }
            }
            BackendCmdDto::SetDeviceEqProfile { device, preset } => {
                Self::SetDeviceEqProfile { device, preset }
            }
            BackendCmdDto::SetNormalizationMode { mode } => Self::SetNormalizationMode(mode),
            BackendCmdDto::SetAudioDevice { device } => Self::SetAudioDevice { device },
            BackendCmdDto::SetAudioExclusive { enabled } => Self::SetAudioExclusive { enabled },
            BackendCmdDto::ToggleBitPerfectMode => Self::ToggleBitPerfectMode,
            BackendCmdDto::RefreshAudioDevices => Self::RefreshAudioDevices,
            BackendCmdDto::SaveScrobbleConfig {
                lastfm_enabled,
                lastfm_api_key,
                lastfm_api_secret,
                lastfm_session_key,
                lastfm_username,
                listenbrainz_enabled,
                listenbrainz_token,
                listenbrainz_username,
            } => Self::SaveScrobbleConfig {
                lastfm_enabled,
                lastfm_api_key,
                lastfm_api_secret,
                lastfm_session_key,
                lastfm_username,
                listenbrainz_enabled,
                listenbrainz_token,
                listenbrainz_username,
            },
            BackendCmdDto::ClearScrobbleBackend {
                lastfm,
                listenbrainz,
            } => Self::ClearScrobbleBackend {
                lastfm,
                listenbrainz,
            },
            BackendCmdDto::LoadListeningStats { window } => Self::LoadListeningStats(window),
            BackendCmdDto::ToggleConnect => Self::ToggleConnect,
            BackendCmdDto::SetConnectDeviceName { name } => Self::SetConnectDeviceName(name),
            BackendCmdDto::RegenerateConnectPin => Self::RegenerateConnectPin,
            BackendCmdDto::UnpairConnectDevice { device_id } => {
                Self::UnpairConnectDevice(device_id)
            }
            BackendCmdDto::ApproveConnectPair { request_id } => {
                Self::ApproveConnectPair(request_id)
            }
            BackendCmdDto::RejectConnectPair { request_id } => Self::RejectConnectPair(request_id),
            BackendCmdDto::SetActiveProvider { provider } => Self::SetActiveProvider(provider),
            BackendCmdDto::SignOutProvider { provider } => Self::SignOutProvider(provider),
            BackendCmdDto::SignInDeezerArl { arl } => Self::SignInDeezerArl(arl),
            BackendCmdDto::SignInQobuzCredentials {
                email_or_username,
                password,
            } => Self::SignInQobuzCredentials {
                email_or_username,
                password,
            },
            BackendCmdDto::SignInQobuzToken { token } => Self::SignInQobuzToken(token),
            BackendCmdDto::StartTidalDeviceAuth => Self::StartTidalDeviceAuth,
            BackendCmdDto::PollTidalDeviceAuth { device_code } => {
                Self::PollTidalDeviceAuth(device_code)
            }
            BackendCmdDto::CancelTidalDeviceAuth => Self::CancelTidalDeviceAuth,
            BackendCmdDto::SetAudioQuality { tier } => Self::SetAudioQuality(tier),
            BackendCmdDto::SelectLyricsProvider { provider_id } => {
                Self::SelectLyricsProvider(provider_id)
            }
            BackendCmdDto::SetLyricsProviderOrder { order } => Self::SetLyricsProviderOrder(order),
            BackendCmdDto::SetAutoUpgradeDownloadsToFlac { enabled } => {
                Self::SetAutoUpgradeDownloadsToFlac(enabled)
            }
            BackendCmdDto::UpgradeLossyDownloads => Self::UpgradeLossyDownloads,
            BackendCmdDto::SetSmartSyncIntervalHours { hours } => {
                Self::SetSmartSyncIntervalHours(hours)
            }
            BackendCmdDto::SetActiveUserCounterEnabled { enabled } => {
                Self::SetActiveUserCounterEnabled(enabled)
            }
            BackendCmdDto::DeleteRemotePlaylist { playlist_id } => {
                Self::DeleteRemotePlaylist(playlist_id)
            }
            BackendCmdDto::ToggleFollowArtist {
                channel_id,
                subscribe,
            } => Self::ToggleFollowArtist {
                channel_id,
                subscribe,
            },
        }
    }
}

pub(crate) fn should_emit_snapshot(last_revision: u64, next_revision: u64) -> bool {
    next_revision != last_revision
}

pub(crate) fn should_replace_subscription(
    current_gen: u64,
    incoming_gen: Option<u64>,
) -> Option<u64> {
    match incoming_gen {
        Some(gen) if gen < current_gen => None,
        Some(gen) => Some(gen),
        None => Some(current_gen),
    }
}

#[tauri::command]
pub(crate) async fn subscribe_state(
    state: State<'_, AppState>,
    on_event: Channel<BackendStreamEvent>,
    generation: Option<u64>,
) -> Result<(), String> {
    if let Ok(slot) = state.subscribe_task.lock() {
        if should_replace_subscription(slot.0, generation).is_none() {
            return Ok(());
        }
    }
    let initial = state.backend.snapshot();
    let mut last_revision = initial.snapshot_revision;
    let mut last_revisions = initial.revisions;
    on_event
        .send(BackendStreamEvent::Snapshot(Box::new(UiSnapshotDto::from(
            initial.as_ref(),
        ))))
        .map_err(|e| e.to_string())?;

    let mut snap_rx = state.backend.subscribe();
    let mut progress_rx = state.backend.subscribe_progress();

    let handle = tauri::async_runtime::spawn(async move {
        let mut last_progress_emit: Option<Instant> = None;
        let mut last_paused = initial.paused;
        let mut last_pos = initial.position_secs;

        loop {
            tokio::select! {
                changed = snap_rx.changed() => {
                    if changed.is_err() {
                        break;
                    }
                    let snap: Arc<DesktopSnapshot> = snap_rx.borrow_and_update().clone();
                    if should_emit_snapshot(last_revision, snap.snapshot_revision) {
                        last_revision = snap.snapshot_revision;
                        last_paused = snap.paused;
                        let (live_pos, live_dur) = *progress_rx.borrow();
                        let delta = UiSnapshotDeltaDto::from_diff(
                            &last_revisions,
                            snap.as_ref(),
                            live_pos,
                            live_dur,
                        );
                        last_revisions = snap.revisions;
                        if let Some(ref pb) = delta.playback {
                            last_pos = pb.position_secs;
                        }
                        if on_event
                            .send(BackendStreamEvent::SnapshotDelta(Box::new(delta)))
                            .is_err()
                        {
                            break;
                        }
                    }
                }
                changed = progress_rx.changed() => {
                    if changed.is_err() {
                        break;
                    }
                    let (pos, dur) = *progress_rx.borrow_and_update();
                    let snap = snap_rx.borrow().clone();
                    let paused_changed = snap.paused != last_paused;
                    let jumped = (pos - last_pos).abs() > 0.30;
                    if paused_changed
                        || jumped
                        || last_progress_emit
                            .is_none_or(|prev| prev.elapsed() >= Duration::from_millis(45))
                    {
                        last_progress_emit = Some(Instant::now());
                        last_paused = snap.paused;
                        last_pos = pos;
                        if on_event
                            .send(BackendStreamEvent::Progress(ProgressTickDto {
                                position_secs: pos,
                                duration_secs: dur,
                                paused: snap.paused,
                                loading_track: snap.loading_track,
                                playback_speed: snap.playback_speed,
                            }))
                            .is_err()
                        {
                            break;
                        }
                    }
                }
            }
        }
    });

    if let Ok(mut slot) = state.subscribe_task.lock() {
        if let Some(next_gen) = should_replace_subscription(slot.0, generation) {
            slot.0 = next_gen;
            if let Some(prev) = slot.1.replace(handle) {
                prev.abort();
            }
        } else {
            handle.abort();
        }
    }
    Ok(())
}

#[tauri::command]
pub(crate) fn dispatch_cmd(state: State<'_, AppState>, cmd: BackendCmdDto) -> Result<(), String> {
    state.backend.send(cmd.into());
    Ok(())
}
