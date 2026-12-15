//! Settings, auth, status, scrobbling, stats, and Connect DTO projections + IPC commands.
//!
//! 1. **Configuration & Preferences**: Projects `AppConfig` into `UiConfigDto` and handles
//!    `get_desktop_settings` / `update_desktop_settings` Tauri commands.
//! 2. **Auth, Stats & Status**: Projects browser sign-in profiles, scrobble status, listening
//!    statistics, update check info, Discord RPC status, and Connect state.
//! 3. **Delta Slices**: Defines `UiStatusSliceDto`, `UiAuthSliceDto`, `UiStatsSliceDto`, and
//!    `UiConnectSliceDto` for revisioned `SnapshotDelta` IPC updates.

use crate::backend::DesktopSnapshot;
use crate::ipc::library::NavTargetDto;
use crate::ipc::AppState;
use crate::settings::DesktopSettings;
use serde::{Deserialize, Serialize};
use sonata_core::player::RepeatMode;
use sonata_core::providers::catalog::ActiveProviderState;
use sonata_core::providers::tidal::TidalDeviceAuthSession;
use sonata_core::providers::ytmusic::YtAccountProfile;
use sonata_core::providers::StreamQualityTier;
use sonata_core::stats::{StatsSummary, StatsWindow};
use sonata_core::updater::UpdateCheckResult;
use sonata_runtime::auth::BrowserOption;
use sonata_runtime::config::{
    migrate_eq_bands_5_to_10, sanitize_audio_device, sanitize_eq_bands, sanitize_eq_preamp_db,
    AppConfig, CustomEqPreset, NormalizationMode, ProviderMode, EQ_BAND_COUNT,
};
use sonata_runtime::connect::{PairedDeviceInfo, PendingPairRequest};
use sonata_runtime::discord::DiscordRpcStatus;
use sonata_runtime::i18n::AppLanguage;
use std::collections::BTreeMap;
use tauri::State;

#[derive(Debug, Clone, Serialize)]
pub(crate) struct UiBrowserOptionDto {
    pub id: String,
    pub label: String,
    pub detected: bool,
}

impl From<&BrowserOption> for UiBrowserOptionDto {
    fn from(b: &BrowserOption) -> Self {
        Self {
            id: b.id.to_string(),
            label: b.label.to_string(),
            detected: b.detected,
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub(crate) struct UiYtAccountProfileDto {
    pub name: Option<String>,
    pub handle: Option<String>,
    pub avatar_url: Option<String>,
}

impl From<&YtAccountProfile> for UiYtAccountProfileDto {
    fn from(p: &YtAccountProfile) -> Self {
        Self {
            name: (!p.name.is_empty()).then(|| p.name.clone()),
            handle: p.handle.clone(),
            avatar_url: p.avatar_url.clone(),
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub(crate) struct UiScrobbleStatusDto {
    pub lastfm_enabled: bool,
    pub lastfm_configured: bool,
    pub lastfm_username: String,
    pub lastfm_api_key: String,
    pub listenbrainz_enabled: bool,
    pub listenbrainz_configured: bool,
    pub listenbrainz_username: String,
    pub last_error: Option<String>,
}

#[derive(Debug, Clone, Serialize)]
pub(crate) struct UiStatsTopTrackDto {
    pub title: String,
    pub artist: String,
    pub play_count: u64,
    pub total_secs: u64,
}

#[derive(Debug, Clone, Serialize)]
pub(crate) struct UiStatsTopArtistDto {
    pub artist: String,
    pub play_count: u64,
    pub total_secs: u64,
}

#[derive(Debug, Clone, Serialize)]
pub(crate) struct UiStatsSummaryDto {
    pub total_plays: u64,
    pub total_listening_secs: u64,
    pub unique_tracks: u64,
    pub unique_artists: u64,
    pub top_tracks: Vec<UiStatsTopTrackDto>,
    pub top_artists: Vec<UiStatsTopArtistDto>,
}

impl From<&StatsSummary> for UiStatsSummaryDto {
    fn from(s: &StatsSummary) -> Self {
        Self {
            total_plays: s.total_plays,
            total_listening_secs: s.total_minutes.saturating_mul(60),
            unique_tracks: s.unique_tracks,
            unique_artists: s.unique_artists,
            top_tracks: s
                .top_tracks
                .iter()
                .map(|t| UiStatsTopTrackDto {
                    title: t.title.clone(),
                    artist: t.artist.clone(),
                    play_count: t.plays,
                    total_secs: t.minutes.saturating_mul(60),
                })
                .collect(),
            top_artists: s
                .top_artists
                .iter()
                .map(|a| UiStatsTopArtistDto {
                    artist: a.artist.clone(),
                    play_count: a.plays,
                    total_secs: a.minutes.saturating_mul(60),
                })
                .collect(),
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub(crate) struct UiUpdateCheckDto {
    pub current_version: String,
    pub latest_version: String,
    pub update_available: bool,
    pub release_url: String,
    pub notes: Option<String>,
}

impl From<&UpdateCheckResult> for UiUpdateCheckDto {
    fn from(u: &UpdateCheckResult) -> Self {
        Self {
            current_version: u.current_version.clone(),
            latest_version: u.latest_version.clone(),
            update_available: u.update_available,
            release_url: u.release_url.clone(),
            notes: (!u.release_notes.is_empty()).then(|| u.release_notes.clone()),
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub(crate) struct CustomEqPresetDto {
    pub name: String,
    pub bands_db: [f32; EQ_BAND_COUNT],
}

impl From<&CustomEqPreset> for CustomEqPresetDto {
    fn from(p: &CustomEqPreset) -> Self {
        Self {
            name: p.name.clone(),
            bands_db: sanitize_eq_bands(p.bands_db),
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub(crate) struct UiConfigDto {
    pub language: AppLanguage,
    pub volume: u8,
    pub shuffle: bool,
    pub repeat_mode: RepeatMode,
    pub autoplay: bool,
    pub provider_mode: ProviderMode,
    pub hifi_substitution: bool,
    pub jiosaavn_enabled: bool,
    pub cache_limit_gb: u8,
    pub motion_covers: bool,
    pub reduce_motion: bool,
    pub preferred_browser: Option<String>,
    pub desktop_ytm_browser: Option<String>,
    pub downloads_dir: Option<String>,
    pub downloads_limit_gb: u8,
    pub discord_rpc_enabled: bool,
    pub playback_speed: f64,
    pub skip_silence: bool,
    pub lyrics_translate: bool,
    pub lyrics_romanize: bool,
    pub video_quality: String,
    pub scrobble_servers_to_ytm: bool,
    pub personal_only_mode: bool,
    pub auto_download_liked: bool,
    pub local_music_enabled: bool,
    pub local_music_dirs: Vec<String>,
    pub gapless_enabled: bool,
    pub crossfade_secs: u8,
    pub automix_enabled: bool,
    pub eq_enabled: bool,
    pub eq_bands_db: [f32; EQ_BAND_COUNT],
    pub eq_preamp_db: f32,
    pub custom_eq_presets: Vec<CustomEqPresetDto>,
    pub device_auto_eq_enabled: bool,
    pub device_eq_profiles: BTreeMap<String, String>,
    pub normalization_mode: NormalizationMode,
    pub audio_device: String,
    pub audio_exclusive: bool,
    pub connect_enabled: bool,
    pub connect_device_name: String,
    pub audio_quality: StreamQualityTier,
    pub lyrics_provider_order: Vec<String>,
    pub auto_upgrade_downloads_to_flac: bool,
    pub smart_sync_interval_hours: u8,
    pub active_user_counter_enabled: bool,
}

pub(crate) fn default_true() -> bool {
    true
}

pub(crate) fn sanitize_eq_bands_slice(bands: &[f32]) -> [f32; EQ_BAND_COUNT] {
    migrate_eq_bands_5_to_10(bands)
}

impl From<&AppConfig> for UiConfigDto {
    fn from(c: &AppConfig) -> Self {
        Self {
            language: c.language,
            volume: c.volume,
            shuffle: c.shuffle,
            repeat_mode: c.repeat_mode,
            autoplay: c.autoplay,
            provider_mode: c.provider_mode,
            hifi_substitution: c.hifi_substitution,
            jiosaavn_enabled: c.jiosaavn_enabled,
            cache_limit_gb: c.cache_limit_gb,
            motion_covers: c.motion_covers,
            reduce_motion: c.reduce_motion,
            preferred_browser: c.preferred_browser.clone(),
            desktop_ytm_browser: c.desktop_ytm_browser.clone(),
            downloads_dir: c
                .downloads_dir
                .as_ref()
                .map(|p| p.to_string_lossy().into_owned()),
            downloads_limit_gb: c.downloads_limit_gb,
            discord_rpc_enabled: c.discord_rpc_enabled,
            playback_speed: c.playback_speed,
            skip_silence: c.skip_silence,
            lyrics_translate: c.lyrics_translate,
            lyrics_romanize: c.lyrics_romanize,
            video_quality: c.video_quality.clone(),
            scrobble_servers_to_ytm: c.scrobble_servers_to_ytm,
            personal_only_mode: c.personal_only_mode,
            auto_download_liked: c.auto_download_liked,
            local_music_enabled: c.local_music_enabled,
            local_music_dirs: c
                .local_music_dirs
                .iter()
                .map(|p| p.to_string_lossy().into_owned())
                .collect(),
            gapless_enabled: c.gapless_enabled,
            crossfade_secs: c.crossfade_secs,
            automix_enabled: c.automix_enabled,
            eq_enabled: c.eq_enabled,
            eq_bands_db: sanitize_eq_bands(c.eq_bands_db),
            eq_preamp_db: sanitize_eq_preamp_db(c.eq_preamp_db),
            custom_eq_presets: c
                .custom_eq_presets
                .iter()
                .map(CustomEqPresetDto::from)
                .collect(),
            device_auto_eq_enabled: c.device_auto_eq_enabled,
            device_eq_profiles: c.device_eq_profiles.clone(),
            normalization_mode: c.normalization_mode,
            audio_device: sanitize_audio_device(&c.audio_device),
            audio_exclusive: c.audio_exclusive,
            connect_enabled: c.connect_enabled,
            connect_device_name: c.connect_device_name.clone(),
            audio_quality: c.audio_quality,
            lyrics_provider_order: c.lyrics_provider_order.clone(),
            auto_upgrade_downloads_to_flac: c.auto_upgrade_downloads_to_flac,
            smart_sync_interval_hours: c.smart_sync_interval_hours,
            active_user_counter_enabled: c.active_user_counter_enabled,
        }
    }
}

pub(crate) fn format_discord_status(status: &DiscordRpcStatus, lang: AppLanguage) -> String {
    let s = sonata_runtime::i18n::strings(lang);
    match status {
        DiscordRpcStatus::Disabled => s.disabled.to_string(),
        DiscordRpcStatus::Disconnected => s.discord_waiting.to_string(),
        DiscordRpcStatus::Connecting => s.discord_connecting.to_string(),
        DiscordRpcStatus::Connected { .. } => s.discord_connected.to_string(),
        DiscordRpcStatus::Error(err) => err.clone(),
    }
}

#[derive(Debug, Clone, Serialize)]
pub(crate) struct UiStatusSliceDto {
    pub active_nav: NavTargetDto,
    pub status_line: String,
    pub spotify_notice: Option<String>,
    pub update_info: Option<UiUpdateCheckDto>,
    pub checking_updates: bool,
    pub discord_status: String,
}

impl From<&DesktopSnapshot> for UiStatusSliceDto {
    fn from(s: &DesktopSnapshot) -> Self {
        Self {
            active_nav: NavTargetDto::from(&s.active_nav),
            status_line: s.status_line.clone(),
            spotify_notice: s.spotify_notice.clone(),
            update_info: s.update_info.as_ref().map(UiUpdateCheckDto::from),
            checking_updates: s.checking_updates,
            discord_status: format_discord_status(&s.discord_status, s.config.language),
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub(crate) struct UiAuthSliceDto {
    pub available_browsers: Vec<UiBrowserOptionDto>,
    pub signed_in_browser: Option<String>,
    pub user_profile: Option<UiYtAccountProfileDto>,
    pub user_avatar_path: Option<String>,
    pub signing_in: bool,
    pub sign_in_error: Option<String>,
    pub provider_state: ActiveProviderState,
    pub tidal_device_auth: Option<TidalDeviceAuthSession>,
}

impl From<&DesktopSnapshot> for UiAuthSliceDto {
    fn from(s: &DesktopSnapshot) -> Self {
        Self {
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
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub(crate) struct UiStatsSliceDto {
    pub scrobble_status: UiScrobbleStatusDto,
    pub stats_window: StatsWindow,
    pub stats_summary: UiStatsSummaryDto,
    pub stats_loading: bool,
}

impl From<&DesktopSnapshot> for UiStatsSliceDto {
    fn from(s: &DesktopSnapshot) -> Self {
        Self {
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
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub(crate) struct UiConnectSliceDto {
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

impl From<&DesktopSnapshot> for UiConnectSliceDto {
    fn from(s: &DesktopSnapshot) -> Self {
        Self {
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
        }
    }
}

#[tauri::command]
pub(crate) fn get_desktop_settings(state: State<'_, AppState>) -> DesktopSettings {
    state.settings.lock().map(|s| s.clone()).unwrap_or_default()
}

#[tauri::command]
pub(crate) fn update_desktop_settings(
    state: State<'_, AppState>,
    mut settings: DesktopSettings,
) -> Result<(), String> {
    settings.sanitize();
    if let Ok(mut guard) = state.settings.lock() {
        *guard = settings.clone();
    }
    settings.save();
    Ok(())
}
