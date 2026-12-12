//! Shared command, event, handle, and immutable snapshot types for the desktop backend.
//!
//! 1. **Commands & Navigation**: `NavTarget`, `UiWindowCmd`, and `BackendCmd` define UI-to-backend and window-lifecycle messages.
//! 2. **Snapshot**: `DesktopSnapshot` holds immutable state published via `tokio::sync::watch` for Tauri IPC and OS media controls.
//! 3. **Handle**: `BackendHandle` sends commands and shuts down synchronously via a bounded `sync_channel` timeout.
//! 4. **Internal Events**: `InternalEvent` and `ExportFingerprint` carry async task completions and deduplicate now-playing exports.

use sonata_core::auth::ExtractedCookies;
use sonata_core::automix::AutomixModelsStatus;
use sonata_core::connect::{
    ConnectAudioDevice, ConnectAudioPipeline, ConnectAudioSettings, ConnectStateSnapshot,
};
use sonata_core::lyrics::LyricsState;
use sonata_core::player::{PlaybackState, RepeatMode};
use sonata_core::playlists::{is_personal_track_id, PersonalPlaylist};
use sonata_core::providers::hifi::{ResolvedMusicVideo, VideoQualityStream};
use sonata_core::providers::local::LocalScanResult;
use sonata_core::providers::servers::{
    ServerHealthReport, ServerKind, ServerLibrary, ServerProfile, ServerSpeedTestReport,
};
use sonata_core::providers::ytmusic::{
    AlbumDetail, ArtistPage, HomeCard, HomeShelf, MoodCategoryTile, MoodChip, MusicVideoCandidate,
    RichSearchResult, YtAccountProfile,
};
use sonata_core::providers::{Playlist, ProviderSource, Track};
use sonata_core::stats::{StatsSummary, StatsWindow};
use sonata_core::updater::UpdateCheckResult;
use sonata_runtime::auth::BrowserOption;
use sonata_runtime::config::{
    detect_eq_preset, eq_bands_are_flat, sanitize_audio_device, sanitize_crossfade_secs,
    sanitize_eq_bands, sanitize_eq_preamp_db, AppConfig, EqPreset, NormalizationMode,
    EQ_BAND_COUNT,
};
use sonata_runtime::connect::{PairedDeviceInfo, PendingPairRequest};
use sonata_runtime::discord::DiscordRpcStatus;
use sonata_runtime::downloads::{DownloadCollectionRef, DownloadedCollection, DownloadedTrack};
use sonata_runtime::i18n::AppLanguage;
use sonata_runtime::media::NowPlayingAudioTelemetry;
use sonata_runtime::player::mpv::is_bit_transparent_dsp;
use sonata_runtime::player::{AudioOutputDevice, AudioPipelineTelemetry, MixingState};
use std::collections::{HashMap, HashSet};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::Duration;
use tokio::sync::{mpsc, watch};

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum NavTarget {
    Home,
    Explore,
    Radio,
    Library,
    History,
    Stats,
    Search,
    Queue,
    Playlist(String),
    Album(String),
    Artist(String),
    MoodCategory {
        title: String,
        browse_id: String,
        params: String,
    },
    ShelfDetail {
        title: String,
    },
    Settings,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum UiWindowCmd {
    ShowWindow,
    HideWindow,
    ToggleWindow,
    QuitApp,
    AllowAssetDir(PathBuf),
    OpenExtensionVerification { ext_id: String, auth_url: String },
}

#[derive(Debug)]
pub enum BackendCmd {
    Navigate(NavTarget),
    OpenCollection {
        id: String,
        title: String,
        subtitle: String,
        thumbnail_url: Option<String>,
        editable: bool,
    },
    OpenArtist(String),
    OpenArtistByName(String),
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
    OpenMoodByTitle(String),
    OpenShelfDetail(HomeShelf),
    SelectHomeChip(Option<MoodChip>),
    RefreshActivePlaylist,
    RefreshHome,
    RefreshExplore,
    RefreshRadio,
    RefreshLibrary,
    RefreshHistory,
    RefreshAccount,
    StartTrackRadio(Track),
    StartQuickRadio,
    SignInWithBrowser(String),
    ClearSignInError,
    SignOut,
    FetchSearchSuggestions(String),
    Search(String),
    PlayTracks {
        tracks: Vec<Track>,
        start_index: usize,
        shuffle: bool,
    },
    PlayQueueIndex(usize),
    PlayTrackNext(Track),
    AddTrackToQueue(Track),
    RemoveFromQueue(usize),
    MoveQueueItem {
        from: usize,
        to: usize,
    },
    ClearQueue,
    ShuffleQueue,
    TogglePause,
    SetPaused(bool),
    Stop,
    NextTrack,
    PrevTrack,
    SeekAbsolute(f64),
    SeekRelative(f64),
    SetVolume(u8),
    ToggleMute,
    ToggleShuffle,
    SetShuffle(bool),
    CycleRepeat,
    SetRepeat(RepeatMode),
    ToggleAutoplay,
    ToggleHiFi,
    ToggleJioSaavn,
    TogglePersonalOnlyMode,
    SetAutoDownloadLiked(bool),
    ToggleLocalMusicEnabled,
    AddLocalMusicDir(PathBuf),
    RemoveLocalMusicDir(PathBuf),
    ScanLocalMusic,
    ToggleAttributePersonalToYtm,
    StepCacheLimit(bool),
    ToggleMotionCovers,
    ToggleReduceMotion,
    SetLanguage(AppLanguage),
    SetPlaybackSpeed(f64),
    ToggleSkipSilence,
    SetSleepTimer(Option<u64>),
    ToggleLyricsTranslate,
    ToggleLyricsRomanize,
    SetLyricsOffset {
        offset_ms: i32,
    },
    StepLyricsOffset {
        delta_ms: i32,
    },
    SetVideoMode(bool),
    SetVideoQuality(String),
    ToggleLike(Track),
    DislikeTrack(Track),
    ToggleSaveAlbum,
    ToggleSavePlaylist {
        id: String,
        title: String,
        thumbnail_url: Option<String>,
        save: bool,
    },
    CreateYtmPlaylist(String),
    CreatePersonalPlaylist(String),
    SaveQueueAsPersonalPlaylist(String),
    ImportPersonalPlaylist {
        content: String,
        fallback_name: String,
    },
    DeduplicatePersonalPlaylist(String),
    ExportPlaylist {
        name: String,
        tracks: Vec<Track>,
        format: String,
    },
    DeletePersonalPlaylist(String),
    EditPlaylist {
        playlist_id: String,
        title: Option<String>,
        description: Option<String>,
        privacy: Option<String>,
        cover_path: Option<PathBuf>,
        cover_base64: Option<String>,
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
    RemoveTrackFromPlaylist(usize),
    ClickLinkSpotify,
    CheckForUpdates,
    RefreshDownloads,
    DownloadTrack {
        track: Track,
        collection: Option<DownloadCollectionRef>,
    },
    RemoveDownloadedTrack(String),
    DownloadCollection {
        collection_id: String,
        title: String,
        source: ProviderSource,
        artwork_url: Option<String>,
        tracks: Vec<Track>,
    },
    RemoveDownloadedCollection(String),
    SetDownloadsDir(Option<PathBuf>),
    StepDownloadsLimit(bool),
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
        share: Option<String>,
        domain: Option<String>,
        local_mount_path: Option<PathBuf>,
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
        share: Option<String>,
        domain: Option<String>,
        local_mount_path: Option<PathBuf>,
        allow_insecure_lan_http: bool,
    },
    ProbeServerHealth(String),
    RunServerSpeedTest(String),
    ToggleServerEnabled(String),
    RemoveServerProfile(String),
    SelectServer {
        server_id: String,
        library_id: Option<String>,
        folder_path: Option<String>,
    },
    SetWindowAddress(Option<String>),
    SetWindowVisible(bool),
    SetUiCompact(bool),
    ToggleGapless,
    SetCrossfade(u8),
    ToggleAutomix,
    DownloadAutomixModels,
    DeleteAutomixModels,
    SetEqualizer {
        enabled: bool,
        bands_db: [f32; EQ_BAND_COUNT],
        persist: bool,
    },
    SetEqualizerPreamp {
        preamp_db: f32,
        persist: bool,
    },
    SaveCustomEqPreset {
        name: String,
        bands_db: [f32; EQ_BAND_COUNT],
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
    SetNormalizationMode(NormalizationMode),
    SetAudioDevice {
        device: String,
    },
    SetAudioExclusive {
        enabled: bool,
    },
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
    LoadListeningStats(StatsWindow),
    ToggleConnect,
    SetConnectDeviceName(String),
    RegenerateConnectPin,
    UnpairConnectDevice(String),
    ApproveConnectPair(String),
    RejectConnectPair(String),
    Shutdown(std::sync::mpsc::SyncSender<()>),
}

/// Redacted scrobbler status exposed to the UI without exposing API secrets or tokens.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct ScrobbleUiStatus {
    pub lastfm_enabled: bool,
    pub lastfm_configured: bool,
    pub lastfm_username: String,
    pub lastfm_api_key: String,
    pub listenbrainz_enabled: bool,
    pub listenbrainz_configured: bool,
    pub listenbrainz_username: String,
    pub last_error: Option<String>,
}

/// Per-slice monotonic revision counters embedded in [`DesktopSnapshot`] so IPC subscribers
/// only serialize and transmit slices that changed since the previous emission.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, serde::Serialize)]
pub struct SnapshotRevisions {
    pub config: u64,
    pub status: u64,
    pub auth: u64,
    pub playlists: u64,
    pub home: u64,
    pub explore: u64,
    pub radio: u64,
    pub history: u64,
    pub search: u64,
    pub detail: u64,
    pub liked: u64,
    pub queue: u64,
    pub playback: u64,
    pub audio: u64,
    pub lyrics: u64,
    pub downloads: u64,
    pub servers: u64,
    pub local: u64,
    pub stats: u64,
    pub connect: u64,
}

#[derive(Debug, Clone)]
pub struct DesktopSnapshot {
    pub snapshot_revision: u64,
    pub revisions: SnapshotRevisions,
    pub config: AppConfig,
    pub active_nav: NavTarget,
    pub status_line: String,
    pub available_browsers: Vec<BrowserOption>,
    pub signed_in_browser: Option<String>,
    pub user_profile: Option<YtAccountProfile>,
    pub user_avatar_path: Option<PathBuf>,
    pub signing_in: bool,
    pub sign_in_error: Option<String>,
    pub ytm_playlists: Vec<Playlist>,
    pub library_albums: Vec<HomeCard>,
    pub library_artists: Vec<HomeCard>,
    pub library_extras_loading: bool,
    pub home_chips: Vec<MoodChip>,
    pub active_home_chip: Option<MoodChip>,
    pub home_shelves: Vec<HomeShelf>,
    pub home_loading: bool,
    pub home_error: Option<String>,
    pub explore_shelves: Vec<HomeShelf>,
    pub mood_tiles: Vec<MoodCategoryTile>,
    pub explore_loading: bool,
    pub mood_page_title: String,
    pub mood_page_shelves: Vec<HomeShelf>,
    pub mood_page_loading: bool,
    pub shelf_detail: Option<HomeShelf>,
    pub radio_shelves: Vec<HomeShelf>,
    pub radio_loading: bool,
    pub history_tracks: Vec<Track>,
    pub history_loading: bool,
    pub last_played_tracks: Vec<Track>,
    pub recent_searches: Vec<String>,
    pub search_suggestions: Vec<String>,
    pub search_query: String,
    pub search_results: Vec<Track>,
    pub search_rich: RichSearchResult,
    pub search_loading: bool,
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
    pub liked_track_ids: std::collections::HashSet<String>,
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
    pub audio_devices: Vec<AudioOutputDevice>,
    pub audio_pipeline: AudioPipelineTelemetry,
    pub sleep_timer_remaining_secs: Option<u64>,
    pub video_mode: bool,
    pub video_loading: bool,
    pub music_video_candidate: Option<MusicVideoCandidate>,
    pub available_video_qualities: Vec<VideoQualityStream>,
    pub lyrics: LyricsState,
    pub lyrics_offset_ms: i32,
    pub translated_lyrics: Option<Vec<String>>,
    pub romanized_lyrics: Option<Vec<String>>,
    pub art_path: Option<PathBuf>,
    pub motion_cover_path: Option<PathBuf>,
    pub ambient_rgb: (u8, u8, u8),
    pub spotify_notice: Option<String>,
    pub update_info: Option<UpdateCheckResult>,
    pub checking_updates: bool,
    pub downloaded_tracks: Vec<DownloadedTrack>,
    pub downloaded_collections: Vec<DownloadedCollection>,
    pub synced_collection_ids: HashSet<String>,
    pub downloaded_track_ids: HashSet<String>,
    pub downloading_track_ids: HashSet<String>,
    pub downloads_total_bytes: u64,
    pub discord_status: DiscordRpcStatus,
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
    pub local_scan: LocalScanResult,
    pub local_scanning: bool,
    pub personal_playlists: Vec<PersonalPlaylist>,
    pub scrobble_status: ScrobbleUiStatus,
    pub stats_window: StatsWindow,
    pub stats_summary: StatsSummary,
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
    pub mixing_state: Option<MixingState>,
}

/// Active source tab shown in the Desktop Library view.
#[cfg(test)]
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum LibrarySource {
    YouTube,
    Local,
    Jellyfin,
    Subsonic,
    Smb,
    WebDav,
    Downloads,
}

#[cfg(test)]
impl LibrarySource {
    pub fn from_server_kind(kind: ServerKind) -> Self {
        match kind {
            ServerKind::Jellyfin => Self::Jellyfin,
            ServerKind::Subsonic => Self::Subsonic,
            ServerKind::Smb => Self::Smb,
            ServerKind::WebDav => Self::WebDav,
        }
    }
}

/// Computes the ordered list of active Library source tabs for the current config and servers.
#[cfg(test)]
pub fn compute_active_library_sources(
    streaming_enabled: bool,
    local_music_enabled: bool,
    server_profiles: &[ServerProfile],
) -> Vec<LibrarySource> {
    let mut tabs = Vec::new();
    if streaming_enabled {
        tabs.push(LibrarySource::YouTube);
    }
    if local_music_enabled {
        tabs.push(LibrarySource::Local);
    }
    for kind in [
        ServerKind::Jellyfin,
        ServerKind::Subsonic,
        ServerKind::Smb,
        ServerKind::WebDav,
    ] {
        if server_profiles.iter().any(|p| p.enabled && p.kind == kind) {
            tabs.push(LibrarySource::from_server_kind(kind));
        }
    }
    tabs.push(LibrarySource::Downloads);
    tabs
}

fn percent_decode_lossy(input: &str) -> String {
    let bytes = input.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%' && i + 2 < bytes.len() {
            if let (Some(hi), Some(lo)) = (
                (bytes[i + 1] as char).to_digit(16),
                (bytes[i + 2] as char).to_digit(16),
            ) {
                out.push(((hi << 4) | lo) as u8);
                i += 3;
                continue;
            }
        }
        out.push(bytes[i]);
        i += 1;
    }
    String::from_utf8_lossy(&out).into_owned()
}

fn has_parent_traversal(path_str: &str) -> bool {
    path_str
        .split(['/', '\\'])
        .any(|seg| seg == ".." || seg.contains('\0'))
}

fn is_malformed_local_or_smb_id(track_id: &str) -> bool {
    if track_id.contains('\0')
        || track_id.starts_with("file://")
        || track_id.starts_with('/')
        || track_id.starts_with('\\')
    {
        return true;
    }
    if let Some(rest) = track_id.strip_prefix("local:") {
        let decoded = percent_decode_lossy(rest);
        return rest.starts_with("file://")
            || decoded.starts_with("file://")
            || has_parent_traversal(rest)
            || has_parent_traversal(&decoded);
    }
    if let Some(rest) = track_id.strip_prefix("smb:") {
        if rest.starts_with("file://") || rest.starts_with('/') || rest.starts_with('\\') {
            return true;
        }
        let Some((server_id, rel_path)) = rest.split_once(':') else {
            return true;
        };
        if server_id.is_empty() || rel_path.is_empty() {
            return true;
        }
        let decoded = percent_decode_lossy(rel_path);
        return rel_path.starts_with("file://")
            || decoded.starts_with("file://")
            || rel_path.starts_with('/')
            || decoded.starts_with('/')
            || rel_path.starts_with('\\')
            || decoded.starts_with('\\')
            || has_parent_traversal(rel_path)
            || has_parent_traversal(&decoded);
    }
    false
}

/// Validates a track ID received from a remote Sonata Connect `TransferQueue` request
/// against pre-canonicalized local roots.
pub fn is_safe_transfer_track_id_with_canon_roots(
    track_id: &str,
    personal_only_mode: bool,
    canon_local_roots: &[PathBuf],
    server_profiles: &[ServerProfile],
) -> bool {
    if track_id.is_empty() || is_malformed_local_or_smb_id(track_id) {
        return false;
    }
    if let Some(rest) = track_id.strip_prefix("local:") {
        if personal_only_mode || canon_local_roots.is_empty() {
            return false;
        }
        let decoded = percent_decode_lossy(rest);
        let Ok(canon_target) = std::fs::canonicalize(&decoded) else {
            return false;
        };
        return canon_local_roots
            .iter()
            .any(|canon_root| canon_target.starts_with(canon_root));
    }
    if let Some(rest) = track_id.strip_prefix("smb:") {
        if personal_only_mode {
            return false;
        }
        let Some((server_id, _rel_path)) = rest.split_once(':') else {
            return false;
        };
        return server_profiles
            .iter()
            .any(|p| p.enabled && p.kind == ServerKind::Smb && p.id == server_id);
    }
    true
}

/// Returns `true` when `track` is permitted for playback under the active Personal Only setting.
pub fn can_play_track_in_mode(
    track: &Track,
    personal_only_mode: bool,
    is_downloaded: bool,
) -> bool {
    if is_malformed_local_or_smb_id(&track.id) {
        return false;
    }
    !personal_only_mode || is_personal_track_id(&track.id) || is_downloaded
}

/// Separated playlist destinations for the Add-to-Playlist modal.
#[cfg(test)]
#[derive(Debug, Clone, Default)]
pub struct PlaylistAddTargets {
    pub personal: Vec<PersonalPlaylist>,
    pub ytm: Vec<Playlist>,
}

/// Routes personal/local/server tracks strictly to Personal Playlists while allowing YTM tracks
/// into both Personal Playlists and YouTube Music playlists (when streaming and signed in).
#[cfg(test)]
pub fn resolve_playlist_add_targets(
    track: &Track,
    personal_playlists: &[PersonalPlaylist],
    ytm_playlists: &[Playlist],
    personal_only_mode: bool,
    signed_in: bool,
) -> PlaylistAddTargets {
    let personal = personal_playlists.to_vec();
    let ytm = if is_personal_track_id(&track.id) || personal_only_mode || !signed_in {
        Vec::new()
    } else {
        ytm_playlists
            .iter()
            .filter(|p| p.source == ProviderSource::YouTubeMusic && p.is_owned && p.id != "VLLM")
            .cloned()
            .collect()
    };
    PlaylistAddTargets { personal, ytm }
}

/// Formats a localized compact health indicator string from a [`ServerHealthReport`].
pub fn format_server_health_badge_for(
    report: &ServerHealthReport,
    lang: sonata_runtime::i18n::AppLanguage,
) -> String {
    sonata_runtime::i18n::format_health_badge(lang, report.alive, report.latency_ms, true)
}

/// Formats a compact English health indicator string from a [`ServerHealthReport`].
#[cfg(test)]
pub fn format_server_health_badge(report: &ServerHealthReport) -> String {
    format_server_health_badge_for(report, sonata_runtime::i18n::AppLanguage::En)
}

/// Formats a localized compact download speed string from a [`ServerSpeedTestReport`].
pub fn format_server_speed_badge_for(
    report: &ServerSpeedTestReport,
    lang: sonata_runtime::i18n::AppLanguage,
) -> String {
    sonata_runtime::i18n::format_speed_badge(
        lang,
        report.alive,
        report.latency_ms,
        report.download_mbps,
        true,
    )
}

/// Formats a compact English download speed string from a [`ServerSpeedTestReport`].
#[cfg(test)]
pub fn format_server_speed_badge(report: &ServerSpeedTestReport) -> String {
    format_server_speed_badge_for(report, sonata_runtime::i18n::AppLanguage::En)
}

/// Returns a safe HTTPS artwork URL for external metadata sinks (MPRIS, SMTC, `now_playing.json`).
/// Self-hosted tracks, cleartext `http://` URLs, private hosts, and URLs with auth params are suppressed.
pub fn sanitize_external_art_fallback(track: &sonata_core::providers::Track) -> Option<String> {
    if track.is_self_hosted() {
        return None;
    }
    let raw = track.thumbnail_url.as_deref()?.trim();
    if raw.is_empty()
        || !sonata_core::motion::is_safe_public_https_url(raw)
        || sonata_core::redaction::url_has_sensitive_auth(raw)
    {
        return None;
    }
    Some(raw.to_string())
}

#[derive(Clone)]
pub struct BackendHandle {
    pub(super) cmd_tx: mpsc::UnboundedSender<BackendCmd>,
    pub(super) snap_rx: watch::Receiver<Arc<DesktopSnapshot>>,
    pub(super) progress_rx: watch::Receiver<(f64, f64)>,
    pub(super) shutdown_completed: Arc<AtomicBool>,
    pub(super) extensions: Arc<sonata_core::extensions::ExtensionManager>,
}

impl BackendHandle {
    pub fn extensions(&self) -> Arc<sonata_core::extensions::ExtensionManager> {
        self.extensions.clone()
    }

    pub fn send(&self, cmd: BackendCmd) {
        let _ = self.cmd_tx.send(cmd);
    }

    pub fn snapshot(&self) -> Arc<DesktopSnapshot> {
        self.snap_rx.borrow().clone()
    }

    pub fn subscribe(&self) -> watch::Receiver<Arc<DesktopSnapshot>> {
        self.snap_rx.clone()
    }

    pub fn subscribe_progress(&self) -> watch::Receiver<(f64, f64)> {
        self.progress_rx.clone()
    }

    pub fn shutdown_sync(&self) {
        if self.shutdown_completed.load(Ordering::Acquire) {
            return;
        }
        let (tx, rx) = std::sync::mpsc::sync_channel(1);
        if self.cmd_tx.send(BackendCmd::Shutdown(tx)).is_ok() {
            match rx.recv_timeout(Duration::from_secs(4)) {
                Ok(()) | Err(std::sync::mpsc::RecvTimeoutError::Disconnected) => {
                    self.shutdown_completed.store(true, Ordering::Release);
                }
                Err(std::sync::mpsc::RecvTimeoutError::Timeout) => {
                    tracing::warn!("backend shutdown timed out");
                }
            }
        } else {
            self.shutdown_completed.store(true, Ordering::Release);
        }
    }
}

#[allow(clippy::large_enum_variant)]
pub(super) enum InternalEvent {
    SignInFinished {
        req_id: u64,
        browser_id: String,
        cookies: ExtractedCookies,
        profile: Option<YtAccountProfile>,
        avatar_path: Option<PathBuf>,
        ytm_playlists: Vec<Playlist>,
        error: Option<String>,
    },
    AccountRefreshed {
        req_id: u64,
        profile: Option<YtAccountProfile>,
        avatar_path: Option<PathBuf>,
        ytm_playlists: Vec<Playlist>,
    },
    LikeMutationFinished {
        track: Track,
        track_id: String,
        title: String,
        target_liked: bool,
        vllm_restore: Option<(usize, Track)>,
        error: Option<String>,
    },
    LikedPlaylistFetched {
        tracks: Vec<Track>,
    },
    HomeLoaded {
        req_id: u64,
        chips: Vec<MoodChip>,
        chip_selected: Option<MoodChip>,
        shelves: Vec<HomeShelf>,
        error: Option<String>,
    },
    ExploreLoaded {
        req_id: u64,
        shelves: Vec<HomeShelf>,
        mood_tiles: Vec<MoodCategoryTile>,
    },
    MoodCategoryLoaded {
        req_id: u64,
        title: String,
        shelves: Vec<HomeShelf>,
    },
    LibraryExtrasLoaded {
        req_id: u64,
        albums: Vec<HomeCard>,
        artists: Vec<HomeCard>,
    },
    RadioLoaded {
        req_id: u64,
        shelves: Vec<HomeShelf>,
    },
    HistoryLoaded {
        req_id: u64,
        tracks: Vec<Track>,
    },
    RadioQueueReady {
        tracks: Vec<Track>,
        label: String,
    },
    AutoplayTracksReady {
        play_seq: u64,
        tracks: Vec<Track>,
    },
    AutoplayPrefetched {
        seed_key: String,
        tracks: Vec<Track>,
    },
    ArtistResolveFallback {
        req_id: u64,
        query: String,
    },
    AlbumDetailLoaded {
        req_id: u64,
        album: Option<AlbumDetail>,
        error: Option<String>,
    },
    SearchSuggestionsLoaded {
        req_id: u64,
        suggestions: Vec<String>,
    },
    SearchLoaded {
        req_id: u64,
        tracks: Vec<Track>,
        rich: RichSearchResult,
        error: Option<String>,
    },
    CollectionLoaded {
        req_id: u64,
        id: String,
        heading: String,
        tracks: Vec<Track>,
        silent_replace: bool,
    },
    CollectionAppended {
        req_id: u64,
        tracks: Vec<Track>,
    },
    ArtistLoaded {
        req_id: u64,
        artist: Option<ArtistPage>,
        banner_url: Option<String>,
        error: Option<String>,
    },
    LyricsReady {
        play_seq: u64,
        track_id: String,
        lyrics: LyricsState,
    },
    LyricsTranslated {
        play_seq: u64,
        track_id: String,
        target_lang: String,
        lines: Option<Vec<String>>,
    },
    LyricsRomanized {
        play_seq: u64,
        track_id: String,
        lines: Option<Vec<String>>,
    },
    MusicVideoCandidateReady {
        play_seq: u64,
        track_id: String,
        candidate: Option<MusicVideoCandidate>,
    },
    MusicVideoStreamsReady {
        play_seq: u64,
        track_id: String,
        video_id: String,
        result: Result<ResolvedMusicVideo, String>,
    },
    ArtworkReady {
        play_seq: u64,
        track_id: String,
        url: String,
        art_path: Option<PathBuf>,
        ambient_rgb: (u8, u8, u8),
    },
    ArtworkEnhanced {
        play_seq: u64,
        track_id: String,
        url: String,
        art_path: Option<PathBuf>,
        ambient_rgb: (u8, u8, u8),
    },
    AnimatedArtworkReady {
        play_seq: u64,
        track_id: String,
        path: PathBuf,
    },
    AnimatedArtworkMissing {
        play_seq: u64,
        track_id: String,
    },
    PlaylistCreated(Playlist),
    PlaylistUpdated {
        playlist_id: String,
        title: Option<String>,
        cover_updated: bool,
    },
    PlaylistTrackRemoveFailed {
        playlist_id: String,
        index: usize,
        track: Track,
        error: String,
    },
    PlaylistTrackReorderFailed {
        playlist_id: String,
        previous_tracks: Vec<Track>,
        error: String,
    },
    AlbumSaveFailed {
        album_id: String,
        revert_saved: bool,
        error: String,
    },
    PlaylistSaveFailed {
        playlist_id: String,
        revert_save: bool,
        previous_entry: Option<Playlist>,
        error: String,
    },
    UpdateChecked(UpdateCheckResult),
    UpdateCheckFailed(String),
    DownloadsLoaded {
        tracks: Vec<DownloadedTrack>,
        collections: Vec<DownloadedCollection>,
        synced_collection_ids: HashSet<String>,
        total_bytes: u64,
    },
    PlaylistTrackAddedToSynced {
        playlist_id: String,
        track: Track,
    },
    PlaylistTrackRemovedFromSynced {
        playlist_id: String,
        track_id: String,
    },
    TrackDownloadFinished {
        track_id: String,
        title: String,
        result: Result<(), String>,
        refresh_after: bool,
    },
    CollectionDownloadFinished {
        collection_id: Option<String>,
        title: String,
        saved: usize,
        errors: usize,
    },
    ServerTested {
        server_id: Option<String>,
        result: Result<String, String>,
    },
    ServerSaved {
        profile: ServerProfile,
        message: String,
    },
    ServerBrowseLoaded {
        req_id: u64,
        server_id: String,
        folder_path: Option<String>,
        libraries: Vec<ServerLibrary>,
        artists: Vec<HomeCard>,
        albums: Vec<HomeCard>,
        playlists: Vec<Playlist>,
        tracks: Vec<Track>,
        error: Option<String>,
    },
    ServerHealthProbed {
        server_id: String,
        report: ServerHealthReport,
    },
    ServerSpeedTestFinished {
        server_id: String,
        report: ServerSpeedTestReport,
    },
    LocalMusicScanned {
        req_id: u64,
        scan: LocalScanResult,
    },
    PersonalPlaylistsLoaded(Vec<PersonalPlaylist>),
    StatsDbOpened(Option<sonata_core::stats::StatsDb>),
    StatsLoaded {
        window: StatsWindow,
        summary: StatsSummary,
    },
    ScrobbleError(Option<String>),
    AutomixModelsDownloadFinished(Result<AutomixModelsStatus, String>),
    StatusMessage(String),
}

/// Maps a Sonata track to its canonical short source tag (`LOC`, `SMB`, `JFN`, `SUB`, `DAV`, `JIO`, `SPF`, `YTM`).
pub fn track_source_tag(track: &Track) -> &'static str {
    if track.id.starts_with("local:") {
        "LOC"
    } else if track.id.starts_with("smb:") {
        "SMB"
    } else if track.id.starts_with("jellyfin:") {
        "JFN"
    } else if track.id.starts_with("subsonic:") {
        "SUB"
    } else if track.id.starts_with("webdav:") {
        "DAV"
    } else if track.is_jiosaavn() {
        "JIO"
    } else if track.source == ProviderSource::Spotify {
        "SPF"
    } else {
        "YTM"
    }
}

/// Returns the canonical Sonata Connect wire name for a [`NormalizationMode`].
pub fn normalization_mode_wire_name(mode: NormalizationMode) -> &'static str {
    match mode {
        NormalizationMode::Off => "off",
        NormalizationMode::ReplayGainTrack => "replaygain_track",
        NormalizationMode::ReplayGainAlbum => "replaygain_album",
        NormalizationMode::Dynamic => "dynamic",
    }
}

/// Parses a Sonata Connect `SetNormalization` wire string into [`NormalizationMode`].
pub fn parse_connect_normalization_mode(raw: &str) -> Option<NormalizationMode> {
    match raw.trim().to_ascii_lowercase().as_str() {
        "off" => Some(NormalizationMode::Off),
        "replaygain_track" | "track" => Some(NormalizationMode::ReplayGainTrack),
        "replaygain_album" | "album" => Some(NormalizationMode::ReplayGainAlbum),
        "dynamic" => Some(NormalizationMode::Dynamic),
        _ => None,
    }
}

/// Resolves the active equalizer preset label reported in [`ConnectAudioSettings`].
pub fn resolve_connect_eq_preset_name(config: &AppConfig) -> String {
    let sanitized = sanitize_eq_bands(config.eq_bands_db);
    let detected = detect_eq_preset(&sanitized);
    if detected != EqPreset::Custom {
        return detected.label().to_string();
    }
    if let Some(custom) = config.custom_eq_presets.iter().find(|preset| {
        let preset_bands = sanitize_eq_bands(preset.bands_db);
        sanitized
            .iter()
            .zip(preset_bands.iter())
            .all(|(a, b)| (a - b).abs() < 0.05)
    }) {
        return custom.name.clone();
    }
    EqPreset::Custom.label().to_string()
}

/// Collects human-readable active DSP stage names for [`ConnectAudioPipeline`].
pub fn collect_connect_dsp_stages(
    config: &AppConfig,
    video_mode: bool,
    playback_speed: f64,
    skip_silence: bool,
) -> Vec<String> {
    let s = sonata_runtime::i18n::strings(config.language);
    let sanitized_bands = sanitize_eq_bands(config.eq_bands_db);
    let mut stages = Vec::new();
    if config.eq_enabled
        && (!eq_bands_are_flat(&sanitized_bands)
            || sanitize_eq_preamp_db(config.eq_preamp_db).abs() >= 0.05)
    {
        stages.push(s.dsp_stage_eq.to_string());
    }
    match config.normalization_mode {
        NormalizationMode::Off => {}
        NormalizationMode::ReplayGainTrack | NormalizationMode::ReplayGainAlbum => {
            stages.push(s.dsp_stage_replaygain.to_string());
        }
        NormalizationMode::Dynamic => {
            stages.push(s.dsp_stage_dynamic.to_string());
        }
    }
    if skip_silence && !video_mode {
        stages.push(s.dsp_stage_skip_silence.to_string());
    }
    if !video_mode && !config.audio_exclusive {
        if config.automix_enabled {
            stages.push(s.automix.to_string());
        } else if sanitize_crossfade_secs(config.crossfade_secs) > 0 {
            stages.push(s.dsp_stage_crossfade.to_string());
        }
    }
    if (playback_speed - 1.0).abs() >= 0.01 {
        stages.push(s.dsp_stage_speed.to_string());
    }
    stages
}

/// Builds [`ConnectAudioSettings`] from current desktop configuration and output devices.
pub fn build_connect_audio_settings(
    config: &AppConfig,
    audio_devices: &[AudioOutputDevice],
) -> ConnectAudioSettings {
    ConnectAudioSettings {
        eq_enabled: config.eq_enabled,
        eq_preset: resolve_connect_eq_preset_name(config),
        eq_bands_db: sanitize_eq_bands(config.eq_bands_db).to_vec(),
        custom_eq_presets: config
            .custom_eq_presets
            .iter()
            .map(|p| p.name.clone())
            .collect(),
        normalization_mode: normalization_mode_wire_name(config.normalization_mode).to_string(),
        audio_device: sanitize_audio_device(&config.audio_device),
        audio_exclusive: config.audio_exclusive,
        audio_devices: audio_devices
            .iter()
            .map(|d| ConnectAudioDevice {
                name: d.name.clone(),
                description: d.description.clone(),
            })
            .collect(),
    }
}

/// Builds [`ConnectAudioPipeline`] from live desktop telemetry and DSP configuration.
pub fn build_connect_audio_pipeline(
    config: &AppConfig,
    audio_pipeline: &AudioPipelineTelemetry,
    video_mode: bool,
    playback_speed: f64,
    skip_silence: bool,
) -> ConnectAudioPipeline {
    let delivery = match audio_pipeline.delivery.as_str() {
        "offline" => "offline",
        "cached" => "cached",
        _ => "stream",
    }
    .to_string();
    let active_device = if audio_pipeline.active_device.trim().is_empty() {
        sanitize_audio_device(&config.audio_device)
    } else {
        audio_pipeline.active_device.clone()
    };
    let effective_crossfade = if video_mode || config.audio_exclusive {
        0
    } else {
        sanitize_crossfade_secs(config.crossfade_secs)
    };
    let effective_automix = !video_mode && !config.audio_exclusive && config.automix_enabled;
    let bit_transparent_dsp = is_bit_transparent_dsp(
        skip_silence,
        video_mode,
        config.eq_enabled,
        &config.eq_bands_db,
        config.eq_preamp_db,
        config.normalization_mode,
        playback_speed,
        effective_crossfade,
        effective_automix,
    );
    ConnectAudioPipeline {
        source_label: audio_pipeline.source_label.clone(),
        delivery,
        codec: audio_pipeline.codec.clone().unwrap_or_default(),
        bitrate_kbps: audio_pipeline.bitrate_kbps,
        input_sample_rate_hz: audio_pipeline.input_sample_rate_hz,
        input_bit_depth: audio_pipeline.input_bit_depth,
        input_channels: audio_pipeline
            .input_channels
            .and_then(|c| u8::try_from(c).ok()),
        output_sample_rate_hz: audio_pipeline.output_sample_rate_hz,
        output_bit_depth: audio_pipeline.output_bit_depth,
        output_channels: audio_pipeline
            .output_channels
            .and_then(|c| u8::try_from(c).ok()),
        resampled: audio_pipeline.resampled,
        active_ao: audio_pipeline.current_ao.clone().unwrap_or_default(),
        active_device,
        audio_exclusive: audio_pipeline.audio_exclusive,
        exclusive_supported: audio_pipeline.exclusive_supported,
        bit_transparent_dsp,
        dsp_stages: collect_connect_dsp_stages(config, video_mode, playback_speed, skip_silence),
    }
}

#[allow(clippy::too_many_arguments)]
fn assemble_connect_snapshot(
    device_id: &str,
    device_name: &str,
    queue: &[Track],
    current_index: Option<usize>,
    paused: bool,
    muted: bool,
    loading_track: bool,
    position_secs: f64,
    duration_secs: f64,
    volume: u8,
    shuffle: bool,
    repeat_mode: RepeatMode,
    config: &AppConfig,
    audio_devices: &[AudioOutputDevice],
    audio_pipeline: &AudioPipelineTelemetry,
    video_mode: bool,
    playback_speed: f64,
    skip_silence: bool,
) -> ConnectStateSnapshot {
    let current = current_index.and_then(|idx| queue.get(idx));
    let playing = current.is_some() && !paused && !loading_track;
    ConnectStateSnapshot {
        device_id: device_id.to_string(),
        device_name: device_name.to_string(),
        playing,
        paused,
        track_id: current.map(|t| t.id.clone()),
        title: current.map(|t| t.title.clone()),
        artist: current.map(|t| t.artist.clone()),
        album: current.map(|t| t.album.clone()),
        thumbnail_url: current.and_then(|t| t.thumbnail_url.clone()),
        position_secs: position_secs.max(0.0),
        duration_secs: duration_secs.max(0.0),
        volume: if muted { 0 } else { volume.min(100) },
        shuffle,
        repeat_mode,
        queue: queue.to_vec(),
        current_index,
        updated_at_unix: 0,
        audio_settings: Some(build_connect_audio_settings(config, audio_devices)),
        audio_pipeline: Some(build_connect_audio_pipeline(
            config,
            audio_pipeline,
            video_mode,
            playback_speed,
            skip_silence,
        )),
    }
}

/// Builds a live [`ConnectStateSnapshot`] from an immutable [`DesktopSnapshot`].
#[cfg(test)]
pub fn build_connect_state_snapshot(
    device_id: &str,
    snap: &DesktopSnapshot,
) -> ConnectStateSnapshot {
    assemble_connect_snapshot(
        device_id,
        snap.config.effective_connect_device_name(),
        &snap.queue,
        snap.current_index,
        snap.paused,
        snap.muted,
        snap.loading_track,
        snap.position_secs,
        snap.duration_secs,
        snap.volume,
        snap.shuffle,
        snap.repeat,
        &snap.config,
        &snap.audio_devices,
        &snap.audio_pipeline,
        snap.video_mode,
        snap.playback_speed,
        snap.skip_silence,
    )
}

/// Builds a live [`ConnectStateSnapshot`] from current desktop playback and audio state.
#[allow(clippy::too_many_arguments)]
pub fn build_connect_snapshot(
    device_id: &str,
    device_name: &str,
    playback: &PlaybackState,
    muted: bool,
    loading_track: bool,
    config: &AppConfig,
    audio_devices: &[AudioOutputDevice],
    audio_pipeline: &AudioPipelineTelemetry,
    video_mode: bool,
    playback_speed: f64,
    skip_silence: bool,
) -> ConnectStateSnapshot {
    assemble_connect_snapshot(
        device_id,
        device_name,
        &playback.queue,
        playback.current_index,
        playback.paused,
        muted,
        loading_track,
        playback.position_secs,
        playback.duration_secs,
        playback.volume,
        playback.shuffle,
        playback.repeat,
        config,
        audio_devices,
        audio_pipeline,
        video_mode,
        playback_speed,
        skip_silence,
    )
}

/// Filters a Connect `TransferQueue` track list for safety, configured roots, and Personal Only Mode.
pub fn filter_transfer_tracks(
    tracks: Vec<Track>,
    start_index: usize,
    personal_only_mode: bool,
    downloaded_track_ids: &HashSet<String>,
    local_roots: &[PathBuf],
    server_profiles: &[ServerProfile],
) -> Option<(Vec<Track>, usize)> {
    if tracks.is_empty() {
        return None;
    }
    let has_local = tracks.iter().any(|t| t.id.starts_with("local:"));
    let canon_roots: Vec<PathBuf> = if has_local && !personal_only_mode {
        local_roots
            .iter()
            .filter_map(|root| std::fs::canonicalize(root).ok())
            .collect()
    } else {
        Vec::new()
    };
    let target_id = tracks.get(start_index).map(|t| t.id.clone());
    let filtered: Vec<Track> = tracks
        .into_iter()
        .filter(|t| {
            is_safe_transfer_track_id_with_canon_roots(
                &t.id,
                personal_only_mode,
                &canon_roots,
                server_profiles,
            ) && can_play_track_in_mode(t, personal_only_mode, downloaded_track_ids.contains(&t.id))
        })
        .collect();
    if filtered.is_empty() {
        return None;
    }
    let mapped_idx = target_id
        .and_then(|id| filtered.iter().position(|t| t.id == id))
        .unwrap_or(0);
    Some((filtered, mapped_idx))
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub(super) struct ExportFingerprint {
    pub(super) track_id: String,
    pub(super) status: String,
    pub(super) lyric: Option<String>,
    pub(super) lyric_index: Option<usize>,
    pub(super) lyric_word_index: Option<usize>,
    pub(super) lyrics_state: String,
    pub(super) has_translation: bool,
    pub(super) has_romanization: bool,
    pub(super) art_path: Option<String>,
    pub(super) motion_art_path: Option<String>,
    pub(super) pos_secs: u64,
    pub(super) dur_secs: u64,
    pub(super) audio: Option<NowPlayingAudioTelemetry>,
}

#[cfg(test)]
mod tests {
    use super::*;
    use sonata_core::providers::servers::{
        ServerHealthReport, ServerKind, ServerProfile, ServerSpeedTestReport,
    };

    fn dummy_track(id: &str, source: ProviderSource) -> Track {
        Track {
            id: id.to_string(),
            title: format!("Track {id}"),
            artist: "Artist".to_string(),
            album: "Album".to_string(),
            album_id: None,
            duration_secs: Some(180),
            thumbnail_url: None,
            liked: false,
            set_video_id: None,
            audio_badge: None,
            is_explicit: false,
            source,
        }
    }

    fn dummy_server(id: &str, kind: ServerKind, enabled: bool) -> ServerProfile {
        ServerProfile {
            id: id.to_string(),
            name: id.to_string(),
            kind,
            base_url: "http://localhost:8096".to_string(),
            username: Some("user".to_string()),
            password: None,
            api_key: None,
            access_token: None,
            user_id: None,
            bearer_token: None,
            library_ids: Vec::new(),
            share: None,
            domain: None,
            local_mount_path: None,
            allow_insecure_lan_http: false,
            enabled,
        }
    }

    #[test]
    fn active_library_sources_filters_streaming_local_and_servers() {
        let profiles = vec![
            dummy_server("jf", ServerKind::Jellyfin, true),
            dummy_server("sub", ServerKind::Subsonic, false),
            dummy_server("smb", ServerKind::Smb, true),
            dummy_server("dav", ServerKind::WebDav, true),
        ];

        let all = compute_active_library_sources(true, true, &profiles);
        assert_eq!(
            all,
            vec![
                LibrarySource::YouTube,
                LibrarySource::Local,
                LibrarySource::Jellyfin,
                LibrarySource::Smb,
                LibrarySource::WebDav,
                LibrarySource::Downloads,
            ]
        );

        let personal_only = compute_active_library_sources(false, true, &profiles);
        assert_eq!(
            personal_only,
            vec![
                LibrarySource::Local,
                LibrarySource::Jellyfin,
                LibrarySource::Smb,
                LibrarySource::WebDav,
                LibrarySource::Downloads,
            ]
        );
    }

    #[test]
    fn personal_only_mode_allows_local_servers_and_downloads_only() {
        let local = dummy_track("local:/music/song.flac", ProviderSource::YouTubeMusic);
        let smb = dummy_track("smb:nas:song.flac", ProviderSource::YouTubeMusic);
        let jellyfin = dummy_track("jellyfin:jf:123", ProviderSource::YouTubeMusic);
        let ytm = dummy_track("dQw4w9WgXcQ", ProviderSource::YouTubeMusic);
        let jio = dummy_track("jiosaavn:xyz", ProviderSource::YouTubeMusic);

        assert!(can_play_track_in_mode(&local, true, false));
        assert!(can_play_track_in_mode(&smb, true, false));
        assert!(can_play_track_in_mode(&jellyfin, true, false));
        assert!(!can_play_track_in_mode(&ytm, true, false));
        assert!(can_play_track_in_mode(&ytm, true, true));
        assert!(!can_play_track_in_mode(&jio, true, false));
        assert!(can_play_track_in_mode(&ytm, false, false));
        assert!(can_play_track_in_mode(&jio, false, false));
    }

    #[test]
    fn personal_tracks_never_route_to_ytm_playlists() {
        let personal_pl = PersonalPlaylist {
            id: "personal:mix1".to_string(),
            name: "FLAC Mix".to_string(),
            tracks: vec![],
            created_at_epoch_secs: 1,
            updated_at_epoch_secs: 1,
        };
        let ytm_pl = Playlist {
            id: "PL123".to_string(),
            name: "My YTM Mix".to_string(),
            track_count: Some(5),
            thumbnail_url: None,
            is_owned: true,
            source: ProviderSource::YouTubeMusic,
        };
        let vllm = Playlist {
            id: "VLLM".to_string(),
            name: "Liked Music".to_string(),
            track_count: None,
            thumbnail_url: None,
            is_owned: true,
            source: ProviderSource::YouTubeMusic,
        };

        for id in [
            "local:/music/a.flac",
            "smb:nas:a.flac",
            "jellyfin:srv:1",
            "subsonic:srv:2",
            "webdav:srv:3",
        ] {
            let track = dummy_track(id, ProviderSource::YouTubeMusic);
            let targets = resolve_playlist_add_targets(
                &track,
                std::slice::from_ref(&personal_pl),
                &[ytm_pl.clone(), vllm.clone()],
                false,
                true,
            );
            assert_eq!(targets.personal.len(), 1);
            assert!(
                targets.ytm.is_empty(),
                "personal track {id} must not expose YTM playlists"
            );
        }

        let ytm_track = dummy_track("abc123def45", ProviderSource::YouTubeMusic);
        let targets_streaming = resolve_playlist_add_targets(
            &ytm_track,
            std::slice::from_ref(&personal_pl),
            &[ytm_pl.clone(), vllm.clone()],
            false,
            true,
        );
        assert_eq!(targets_streaming.personal.len(), 1);
        assert_eq!(targets_streaming.ytm.len(), 1);
        assert_eq!(targets_streaming.ytm[0].id, "PL123");

        let targets_personal_only =
            resolve_playlist_add_targets(&ytm_track, &[personal_pl], &[ytm_pl, vllm], true, true);
        assert_eq!(targets_personal_only.personal.len(), 1);
        assert!(targets_personal_only.ytm.is_empty());
    }

    #[test]
    fn health_and_speed_badges_format_latency_and_mbps() {
        let alive = ServerHealthReport {
            alive: true,
            latency_ms: Some(14),
            message: "ok".to_string(),
        };
        assert_eq!(format_server_health_badge(&alive), "Alive • 14 ms");

        let offline = ServerHealthReport {
            alive: false,
            latency_ms: None,
            message: "timeout".to_string(),
        };
        assert_eq!(format_server_health_badge(&offline), "Offline");

        let speed_fast = ServerSpeedTestReport {
            alive: true,
            latency_ms: 8,
            download_mbps: Some(245.7),
            bytes_tested: 1024,
            sample_note: "ok".to_string(),
        };
        assert_eq!(format_server_speed_badge(&speed_fast), "246 Mbps • 8 ms");

        let speed_slow = ServerSpeedTestReport {
            alive: true,
            latency_ms: 42,
            download_mbps: Some(18.34),
            bytes_tested: 512,
            sample_note: "ok".to_string(),
        };
        assert_eq!(format_server_speed_badge(&speed_slow), "18.3 Mbps • 42 ms");
    }

    #[test]
    fn connect_snapshot_and_transfer_queue_filtering_respect_mode() {
        let mut playback = PlaybackState::new(72);
        let t1 = dummy_track("local:/music/a.flac", ProviderSource::YouTubeMusic);
        let t2 = dummy_track("ytm123", ProviderSource::YouTubeMusic);
        let t3 = dummy_track("smb:nas:b.flac", ProviderSource::YouTubeMusic);
        playback.queue = vec![t1.clone(), t2.clone(), t3.clone()];
        playback.current_index = Some(2);
        playback.paused = false;
        playback.position_secs = 42.5;
        playback.duration_secs = 180.0;

        let cfg = AppConfig::default();
        let default_pipeline = AudioPipelineTelemetry::default();
        let snap = build_connect_snapshot(
            "dev-1",
            "Sonata Desk",
            &playback,
            false,
            false,
            &cfg,
            &[],
            &default_pipeline,
            false,
            1.0,
            false,
        );
        assert!(snap.playing);
        assert!(!snap.paused);
        assert_eq!(snap.device_name, "Sonata Desk");
        assert_eq!(snap.track_id.as_deref(), Some("smb:nas:b.flac"));
        assert_eq!(snap.volume, 72);
        assert_eq!(snap.queue.len(), 3);
        assert_eq!(snap.current_index, Some(2));
        assert!(snap.audio_settings.is_some());
        assert!(snap.audio_pipeline.is_some());

        let muted_snap = build_connect_snapshot(
            "dev-1",
            "Sonata Desk",
            &playback,
            true,
            false,
            &cfg,
            &[],
            &default_pipeline,
            false,
            1.0,
            false,
        );
        assert_eq!(muted_snap.volume, 0);

        let dl_ids = HashSet::new();
        let smb_profiles = vec![dummy_server("nas", ServerKind::Smb, true)];
        let jfn = dummy_track("jellyfin:s:1", ProviderSource::YouTubeMusic);
        // Remote TransferQueue rejects local:/smb: tracks in Personal Only Mode, keeping server tracks.
        let (filtered, idx) = filter_transfer_tracks(
            vec![t1.clone(), t2.clone(), t3.clone(), jfn.clone()],
            3,
            true,
            &dl_ids,
            &[],
            &smb_profiles,
        )
        .expect("filtered");
        assert_eq!(filtered.len(), 1);
        assert_eq!(idx, 0);
        assert_eq!(filtered[idx].id, "jellyfin:s:1");

        // In normal mode, configured SMB server relative paths are allowed while unconfigured/local are filtered.
        let (normal_filtered, normal_idx) = filter_transfer_tracks(
            vec![t1, t2.clone(), t3],
            2,
            false,
            &dl_ids,
            &[],
            &smb_profiles,
        )
        .expect("normal mode filtered");
        assert_eq!(normal_filtered.len(), 2);
        assert_eq!(normal_idx, 1);
        assert_eq!(normal_filtered[normal_idx].id, "smb:nas:b.flac");

        assert!(filter_transfer_tracks(vec![t2], 0, true, &dl_ids, &[], &smb_profiles).is_none());
        assert_eq!(track_source_tag(&jfn), "JFN");
        assert_eq!(
            track_source_tag(&dummy_track("spf1", ProviderSource::Spotify)),
            "SPF"
        );
    }

    #[test]
    fn transfer_queue_rejects_untrusted_local_and_smb_paths() {
        let dl_ids = HashSet::new();
        let smb_profiles = vec![dummy_server("nas", ServerKind::Smb, true)];
        let malicious = vec![
            dummy_track("file:///etc/passwd", ProviderSource::YouTubeMusic),
            dummy_track("/etc/passwd", ProviderSource::YouTubeMusic),
            dummy_track("local:file:///etc/passwd", ProviderSource::YouTubeMusic),
            dummy_track("local:/etc/passwd", ProviderSource::YouTubeMusic),
            dummy_track("local:../etc/passwd", ProviderSource::YouTubeMusic),
            dummy_track("smb:file:///etc/passwd", ProviderSource::YouTubeMusic),
            dummy_track("smb:/etc/passwd", ProviderSource::YouTubeMusic),
            dummy_track("smb:nas:/etc/passwd", ProviderSource::YouTubeMusic),
            dummy_track("smb:nas:../etc/passwd", ProviderSource::YouTubeMusic),
            dummy_track("smb:nas:%2e%2e/etc/passwd", ProviderSource::YouTubeMusic),
            dummy_track("smb:unknown:song.flac", ProviderSource::YouTubeMusic),
        ];
        assert!(
            filter_transfer_tracks(malicious.clone(), 0, false, &dl_ids, &[], &smb_profiles)
                .is_none()
        );
        assert!(filter_transfer_tracks(malicious, 0, true, &dl_ids, &[], &smb_profiles).is_none());
    }

    fn sample_desktop_snapshot() -> DesktopSnapshot {
        let cfg = AppConfig::default();
        DesktopSnapshot {
            snapshot_revision: 0,
            revisions: SnapshotRevisions::default(),
            config: cfg,
            active_nav: NavTarget::Home,
            status_line: String::new(),
            available_browsers: Vec::new(),
            signed_in_browser: None,
            user_profile: None,
            user_avatar_path: None,
            signing_in: false,
            sign_in_error: None,
            ytm_playlists: Vec::new(),
            library_albums: Vec::new(),
            library_artists: Vec::new(),
            library_extras_loading: false,
            home_chips: Vec::new(),
            active_home_chip: None,
            home_shelves: Vec::new(),
            home_loading: false,
            home_error: None,
            explore_shelves: Vec::new(),
            mood_tiles: Vec::new(),
            explore_loading: false,
            mood_page_title: String::new(),
            mood_page_shelves: Vec::new(),
            mood_page_loading: false,
            shelf_detail: None,
            radio_shelves: Vec::new(),
            radio_loading: false,
            history_tracks: Vec::new(),
            history_loading: false,
            last_played_tracks: Vec::new(),
            recent_searches: Vec::new(),
            search_suggestions: Vec::new(),
            search_query: String::new(),
            search_results: Vec::new(),
            search_rich: RichSearchResult::default(),
            search_loading: false,
            playlist_id: None,
            playlist_heading: String::new(),
            playlist_subtitle: String::new(),
            playlist_cover_url: None,
            playlist_editable: false,
            playlist_tracks: Vec::new(),
            playlist_loading: false,
            album_detail: None,
            album_loading: false,
            album_error: None,
            artist_page: None,
            artist_banner_url: None,
            artist_loading: false,
            artist_error: None,
            liked_track_ids: HashSet::new(),
            queue: Vec::new(),
            current_index: None,
            paused: true,
            muted: false,
            position_secs: 0.0,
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
            audio_devices: Vec::new(),
            audio_pipeline: AudioPipelineTelemetry::default(),
            sleep_timer_remaining_secs: None,
            video_mode: false,
            video_loading: false,
            music_video_candidate: None,
            available_video_qualities: Vec::new(),
            lyrics: LyricsState::Idle,
            lyrics_offset_ms: 0,
            translated_lyrics: None,
            romanized_lyrics: None,
            art_path: None,
            motion_cover_path: None,
            ambient_rgb: (0, 0, 0),
            spotify_notice: None,
            update_info: None,
            checking_updates: false,
            downloaded_tracks: Vec::new(),
            downloaded_collections: Vec::new(),
            synced_collection_ids: HashSet::new(),
            downloaded_track_ids: HashSet::new(),
            downloading_track_ids: HashSet::new(),
            downloads_total_bytes: 0,
            discord_status: DiscordRpcStatus::Disabled,
            server_profiles: Vec::new(),
            server_statuses: HashMap::new(),
            server_health: HashMap::new(),
            server_speed_tests: HashMap::new(),
            server_speed_testing: HashSet::new(),
            active_server_id: None,
            server_libraries: Vec::new(),
            server_artists: Vec::new(),
            server_albums: Vec::new(),
            server_playlists: Vec::new(),
            server_tracks: Vec::new(),
            server_current_folder: None,
            server_loading: false,
            server_test_result: None,
            local_scan: LocalScanResult::default(),
            local_scanning: false,
            personal_playlists: Vec::new(),
            scrobble_status: ScrobbleUiStatus::default(),
            stats_window: StatsWindow::Week,
            stats_summary: StatsSummary::default(),
            stats_loading: false,
            connect_running: true,
            connect_http_port: Some(45390),
            connect_pin: Some("123456".to_string()),
            connect_paired_devices: Vec::new(),
            connect_pending_pair: None,
            connect_error: None,
            automix_models_ready: false,
            automix_models_downloading: false,
            automix_models_total_bytes: 0,
            automix_models_error: None,
            mixing_state: None,
        }
    }

    #[test]
    fn build_connect_state_snapshot_populates_audio_settings_and_pipeline() {
        let mut desktop_snap = sample_desktop_snapshot();
        desktop_snap.config.connect_device_name = "Test Desk".to_string();
        desktop_snap.config.eq_enabled = true;
        desktop_snap.config.eq_bands_db = [3.0, 1.0, -1.0, 2.0, 0.5, 0.0, 0.0, 0.0, 0.0, 0.0];
        desktop_snap.config.upsert_custom_eq_preset(
            "Studio Test",
            [3.0, 1.0, -1.0, 2.0, 0.5, 0.0, 0.0, 0.0, 0.0, 0.0],
        );
        desktop_snap.config.normalization_mode = NormalizationMode::ReplayGainAlbum;
        desktop_snap.config.audio_device = "alsa/hw:1,0".to_string();
        desktop_snap.config.audio_exclusive = false;
        desktop_snap.config.crossfade_secs = 4;
        desktop_snap.playback_speed = 1.25;
        desktop_snap.skip_silence = true;
        desktop_snap.video_mode = false;
        desktop_snap.queue = vec![dummy_track("test-track-1", ProviderSource::YouTubeMusic)];
        desktop_snap.current_index = Some(0);
        desktop_snap.paused = false;
        desktop_snap.position_secs = 15.0;
        desktop_snap.duration_secs = 240.0;
        desktop_snap.volume = 68;
        desktop_snap.audio_devices = vec![
            AudioOutputDevice {
                name: "auto".to_string(),
                description: "System Default".to_string(),
            },
            AudioOutputDevice {
                name: "alsa/hw:1,0".to_string(),
                description: "Test USB DAC".to_string(),
            },
        ];
        desktop_snap.audio_pipeline = AudioPipelineTelemetry {
            source_label: "Test Source".to_string(),
            delivery: "cached".to_string(),
            codec: Some("flac".to_string()),
            bitrate_kbps: Some(980),
            input_sample_rate_hz: Some(96_000),
            input_bit_depth: Some(24),
            input_channels: Some(2),
            output_sample_rate_hz: Some(96_000),
            output_bit_depth: Some(24),
            output_channels: Some(2),
            resampled: false,
            current_ao: Some("alsa".to_string()),
            configured_device: "alsa/hw:1,0".to_string(),
            active_device: "alsa/hw:1,0".to_string(),
            device_fallback_active: false,
            audio_exclusive: true,
            exclusive_supported: true,
        };

        let connect_snap = build_connect_state_snapshot("test-dev-1", &desktop_snap);
        assert_eq!(connect_snap.device_name, "Test Desk");
        assert!(connect_snap.playing);

        let settings = connect_snap
            .audio_settings
            .expect("audio_settings should be populated");
        assert!(settings.eq_enabled);
        assert_eq!(settings.eq_preset, "Studio Test");
        assert_eq!(
            settings.eq_bands_db,
            vec![3.0, 1.0, -1.0, 2.0, 0.5, 0.0, 0.0, 0.0, 0.0, 0.0]
        );
        assert_eq!(settings.custom_eq_presets, vec!["Studio Test".to_string()]);
        assert_eq!(settings.normalization_mode, "replaygain_album");
        assert_eq!(settings.audio_device, "alsa/hw:1,0");
        assert!(!settings.audio_exclusive);
        assert_eq!(settings.audio_devices.len(), 2);
        assert_eq!(settings.audio_devices[1].name, "alsa/hw:1,0");
        assert_eq!(settings.audio_devices[1].description, "Test USB DAC");

        let pipeline = connect_snap
            .audio_pipeline
            .expect("audio_pipeline should be populated");
        assert_eq!(pipeline.source_label, "Test Source");
        assert_eq!(pipeline.delivery, "cached");
        assert_eq!(pipeline.codec, "flac");
        assert_eq!(pipeline.bitrate_kbps, Some(980));
        assert_eq!(pipeline.input_sample_rate_hz, Some(96_000));
        assert_eq!(pipeline.input_bit_depth, Some(24));
        assert_eq!(pipeline.input_channels, Some(2));
        assert_eq!(pipeline.output_sample_rate_hz, Some(96_000));
        assert_eq!(pipeline.output_bit_depth, Some(24));
        assert_eq!(pipeline.output_channels, Some(2));
        assert!(!pipeline.resampled);
        assert_eq!(pipeline.active_ao, "alsa");
        assert_eq!(pipeline.active_device, "alsa/hw:1,0");
        assert!(pipeline.audio_exclusive);
        assert!(pipeline.exclusive_supported);
        assert!(!pipeline.bit_transparent_dsp);
        let en = sonata_runtime::i18n::strings(AppLanguage::En);
        assert_eq!(
            pipeline.dsp_stages,
            vec![
                en.dsp_stage_eq,
                en.dsp_stage_replaygain,
                en.dsp_stage_skip_silence,
                en.dsp_stage_crossfade,
                en.dsp_stage_speed,
            ]
        );

        // Exclusive mode bypasses crossfade in Connect DSP stages.
        desktop_snap.config.audio_exclusive = true;
        let excl_stages = build_connect_state_snapshot("test-dev-1", &desktop_snap)
            .audio_pipeline
            .expect("pipeline")
            .dsp_stages;
        assert!(!excl_stages.iter().any(|st| st == en.dsp_stage_crossfade));

        // Video mode disables skip-silence while keeping bit-transparent detection accurate.
        desktop_snap.config.eq_enabled = false;
        desktop_snap.config.normalization_mode = NormalizationMode::Off;
        desktop_snap.config.crossfade_secs = 0;
        desktop_snap.playback_speed = 1.0;
        desktop_snap.video_mode = true;
        let bit_transparent = build_connect_state_snapshot("test-dev-1", &desktop_snap)
            .audio_pipeline
            .expect("pipeline")
            .bit_transparent_dsp;
        assert!(bit_transparent);
    }

    #[test]
    fn connect_normalization_and_preset_resolution_handle_variants() {
        assert_eq!(
            parse_connect_normalization_mode("off"),
            Some(NormalizationMode::Off)
        );
        assert_eq!(
            parse_connect_normalization_mode("replaygain_track"),
            Some(NormalizationMode::ReplayGainTrack)
        );
        assert_eq!(
            parse_connect_normalization_mode("track"),
            Some(NormalizationMode::ReplayGainTrack)
        );
        assert_eq!(
            parse_connect_normalization_mode("ReplayGain_Album"),
            Some(NormalizationMode::ReplayGainAlbum)
        );
        assert_eq!(
            parse_connect_normalization_mode("dynamic"),
            Some(NormalizationMode::Dynamic)
        );
        assert_eq!(parse_connect_normalization_mode("unknown"), None);

        let mut cfg = AppConfig::default();
        assert_eq!(resolve_connect_eq_preset_name(&cfg), "Flat");
        cfg.eq_bands_db = [5.0, 4.5, 3.0, 1.5, 0.0, 0.0, 0.5, 0.5, 1.0, 1.0];
        assert_eq!(resolve_connect_eq_preset_name(&cfg), "Bass Boost");
        cfg.eq_bands_db = [1.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0];
        assert_eq!(resolve_connect_eq_preset_name(&cfg), "Custom");
    }
}
