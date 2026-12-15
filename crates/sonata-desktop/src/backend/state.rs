//! Core `BackendEngine` state struct, path/profile constructors, and stats persistence helpers.
//!
//! 1. **Engine State (`BackendEngine`)**: holds configuration, playback session, provider clients,
//!    Connect handle, and slice-owned [`super::published::PublishedState`].
//! 2. **Path & Policy Helpers**: `linux_core_paths`, `linux_resolver_profile`, `default_audio_devices_for`,
//!    and `initial_audio_pipeline`.
//! 3. **Async Persistence**: `save_config_async`, `put_library_async`, `spawn_open_stats_db`, and
//!    `refresh_listening_stats`.

use super::published::PublishedState;
use super::types::{InternalEvent, ScrobbleUiStatus, UiWindowCmd};
use crate::integrations::mpris::MprisUpdate;
use crate::integrations::tray::{TrayHandle, TrayState};
use reqwest::Client;
use sonata_core::auth::ExtractedCookies;
use sonata_core::paths::CorePaths;
use sonata_core::providers::hifi::{
    FastStartMode, ResolvedMusicVideo, ResolverProfile, StreamFallbackMode, UpgradeDelivery,
};
use sonata_core::providers::servers::{ServerClient, ServerProfile};
use sonata_core::providers::ytmusic::{MusicVideoCandidate, YtAccountProfile, YtMusicClient};
use sonata_core::providers::{Playlist, Track};
use sonata_core::scrobble::{ScrobbleClient, ScrobbleConfig};
use sonata_core::stats::{StatsDb, StatsWindow};
use sonata_runtime::automix::AutomixService;
use sonata_runtime::catalog::CatalogSession;
use sonata_runtime::config::{sanitize_audio_device, AppConfig, DEFAULT_AUDIO_DEVICE};
use sonata_runtime::connect::{ConnectHandle, PendingPairRequest};
use sonata_runtime::discord::DiscordRpcHandle;
use sonata_runtime::downloads::DownloadStore;
use sonata_runtime::player::mpv::audio_backend_supports_exclusive;
use sonata_runtime::player::{
    save_playback_session, AudioDspController, AudioOutputDevice, AudioPipelineTelemetry,
    ListenTelemetryController, PersistedPlaybackSession, PlaybackSessionHandle, TrackMediaLoader,
};
use sonata_runtime::process::LinuxStreamResolver;
use std::collections::HashMap;
use std::sync::atomic::AtomicU64;
use std::sync::Arc;
use std::time::{Duration, Instant};
use tokio::sync::{mpsc, watch};

pub(in crate::backend) fn linux_core_paths() -> CorePaths {
    AppConfig::default_core_paths()
}

pub(in crate::backend) fn linux_resolver_profile(config: &AppConfig) -> ResolverProfile {
    ResolverProfile {
        fast_start: FastStartMode::BoundedRange,
        upgrade_delivery: UpgradeDelivery::CacheBeforeReturn,
        fallback: StreamFallbackMode::ExternalTool,
        bootstrap_timeout: Duration::from_millis(2400),
        jiosaavn_enabled: config.effective_jiosaavn_enabled(),
        cache_limit_bytes: config.cache_limit_bytes(),
    }
}

pub(crate) fn upsert_server_profile(profiles: &mut Vec<ServerProfile>, profile: ServerProfile) {
    if let Some(existing) = profiles.iter_mut().find(|p| p.id == profile.id) {
        *existing = profile;
    } else {
        profiles.push(profile);
    }
}

pub(crate) fn default_audio_devices_for(
    lang: sonata_runtime::i18n::AppLanguage,
) -> Vec<AudioOutputDevice> {
    let s = sonata_runtime::i18n::strings(lang);
    vec![AudioOutputDevice::new(
        DEFAULT_AUDIO_DEVICE,
        s.output_device_auto,
    )]
}

pub(crate) fn initial_audio_pipeline(config: &AppConfig) -> AudioPipelineTelemetry {
    let configured_device = sanitize_audio_device(&config.audio_device);
    AudioPipelineTelemetry {
        source_label: String::new(),
        delivery: "stream".to_string(),
        configured_device: configured_device.clone(),
        active_device: configured_device.clone(),
        audio_exclusive: config.audio_exclusive,
        exclusive_supported: audio_backend_supports_exclusive(&configured_device, None),
        ..AudioPipelineTelemetry::default()
    }
}

// Stateful listen telemetry is owned by `sonata_runtime::player::ListenTelemetryController`.

pub(super) struct BackendEngine {
    pub(super) published: PublishedState,
    pub(super) paths: CorePaths,
    pub(super) cache_limit_bytes: Arc<AtomicU64>,
    pub(super) http: Client,
    pub(super) cookies: ExtractedCookies,
    pub(super) ytm: YtMusicClient,
    pub(super) catalog: Arc<CatalogSession>,
    pub(super) resolver: LinuxStreamResolver,
    pub(super) cache_db: Option<sonata_core::cache::CacheDb>,
    pub(super) session: PlaybackSessionHandle,
    pub(super) int_tx: mpsc::UnboundedSender<InternalEvent>,
    pub(super) snap_tx: watch::Sender<Arc<super::types::DesktopSnapshot>>,
    pub(super) progress_tx: watch::Sender<(f64, f64)>,
    pub(super) mpris_tx: mpsc::UnboundedSender<MprisUpdate>,
    pub(super) win_tx: mpsc::UnboundedSender<UiWindowCmd>,
    pub(super) tray_handle: Option<TrayHandle>,
    pub(super) last_tray_state: TrayState,
    pub(super) window_visible: bool,
    pub(super) ui_compact: bool,
    pub(super) hyprland_window: Option<String>,
    pub(super) ytm_profile: Option<YtAccountProfile>,
    pub(super) auth_req_id: u64,
    pub(super) active_queue_playlist_id: Option<String>,
    pub(super) prefetched_autoplay_seed: Option<String>,
    pub(super) prefetched_autoplay_tracks: Vec<Track>,
    pub(super) playback_history: Vec<usize>,
    pub(super) playback_position_secs: f64,
    pub(super) home_req_id: u64,
    pub(super) explore_req_id: u64,
    pub(super) mood_req_id: u64,
    pub(super) radio_req_id: u64,
    pub(super) search_req_id: u64,
    pub(super) suggest_req_id: u64,
    pub(super) playlist_req_id: u64,
    pub(super) album_req_id: u64,
    pub(super) artist_req_id: u64,
    pub(super) play_seq: u64,
    pub(super) config_dirty: bool,
    pub(super) listen_telemetry: ListenTelemetryController,
    pub(super) audio_dsp: AudioDspController,
    pub(super) media_loader: TrackMediaLoader,
    pub(super) sleep_timer_deadline: Option<Instant>,
    pub(super) last_published_sleep_mins: Option<u64>,
    pub(super) music_video_candidate: Option<MusicVideoCandidate>,
    pub(super) resolved_music_video: Option<ResolvedMusicVideo>,
    pub(super) audio_stream_badge_backup: Option<String>,
    pub(super) discord_rpc: DiscordRpcHandle,
    pub(super) download_store: Option<DownloadStore>,
    pub(super) last_smart_sync_at: Option<Instant>,
    pub(super) in_flight_collection_owners:
        HashMap<String, Vec<sonata_runtime::downloads::DownloadCollectionRef>>,
    pub(super) collection_download_tasks: HashMap<String, tokio::task::JoinHandle<()>>,
    pub(super) server_client: ServerClient,
    pub(super) server_req_id: u64,
    pub(super) local_scan_req_id: u64,
    pub(super) scrobble_config: ScrobbleConfig,
    pub(super) scrobble_client: ScrobbleClient,
    pub(super) scrobble_last_error: Option<String>,
    pub(super) stats_db: Option<StatsDb>,
    pub(super) connect_handle: Option<ConnectHandle>,
    pub(super) connect_cmd_rx: Option<mpsc::Receiver<sonata_core::connect::ConnectCommand>>,
    pub(super) connect_pair_rx: Option<watch::Receiver<Vec<PendingPairRequest>>>,
    pub(super) pending_connect_seek: Option<(String, f64)>,
    pub(super) automix_service: AutomixService,
    pub(super) automix_downloading: bool,
    pub(super) automix_error: Option<String>,
    pub(super) last_session_persist_at: Option<Instant>,
    #[cfg(test)]
    pub(super) suppress_config_save: bool,
}

impl BackendEngine {
    pub(super) fn current_track(&self) -> Option<&Track> {
        self.published
            .playback
            .current_index
            .and_then(|idx| self.published.queue.queue.get(idx))
    }

    pub(super) fn scrobble_ui_status(&self) -> ScrobbleUiStatus {
        ScrobbleUiStatus {
            lastfm_enabled: self.scrobble_config.lastfm.enabled,
            lastfm_configured: self.scrobble_config.lastfm.is_configured(),
            lastfm_username: self.scrobble_config.lastfm.username.clone(),
            lastfm_api_key: self.scrobble_config.lastfm.api_key.clone(),
            listenbrainz_enabled: self.scrobble_config.listenbrainz.enabled,
            listenbrainz_configured: self.scrobble_config.listenbrainz.is_configured(),
            listenbrainz_username: self.scrobble_config.listenbrainz.username.clone(),
            last_error: self.scrobble_last_error.clone(),
        }
    }

    pub(super) fn sync_music_video_slice(&mut self) {
        let has_cand = self.music_video_candidate.is_some();
        let avail_qualities = self
            .resolved_music_video
            .as_ref()
            .map(|mv| mv.qualities.clone())
            .unwrap_or_default();
        if self.published.playback.has_music_video_candidate != has_cand
            || self.published.playback.available_video_qualities != avail_qualities
        {
            self.published.playback.mutate(|pb| {
                pb.has_music_video_candidate = has_cand;
                pb.available_video_qualities = avail_qualities;
            });
        }
    }

    pub(super) fn save_config_async(&self) {
        #[cfg(test)]
        if self.suppress_config_save {
            return;
        }
        let cfg = (*self.published.config).clone();
        tokio::task::spawn_blocking(move || {
            if let Err(err) = cfg.save() {
                tracing::warn!(?err, "failed to save desktop config");
            }
        });
    }

    pub(super) fn persist_playback_session_async(&mut self) {
        #[cfg(test)]
        if self.suppress_config_save {
            return;
        }
        let pos = self.interpolated_position();
        let snapshot = PersistedPlaybackSession::from_playback(
            &self.published.queue.queue,
            self.published.playback.current_index,
            &self.playback_history,
            pos,
            self.active_queue_playlist_id.clone(),
            self.published.playback.stream_badge.clone(),
        );
        let path = self.paths.playback_session_path();
        self.last_session_persist_at = Some(Instant::now());
        tokio::task::spawn_blocking(move || {
            if let Err(err) = save_playback_session(&path, snapshot.as_ref()) {
                tracing::warn!(
                    client = "desktop",
                    ?err,
                    "failed to persist playback session"
                );
            }
        });
    }

    pub(super) fn maybe_persist_playback_session_tick(&mut self) {
        if self
            .last_session_persist_at
            .is_none_or(|at| at.elapsed() >= Duration::from_secs(5))
        {
            self.persist_playback_session_async();
        }
    }

    pub(super) fn put_library_async(&self, source: &'static str, playlists: Vec<Playlist>) {
        if let Some(db) = self.cache_db.clone() {
            tokio::task::spawn_blocking(move || {
                db.put_library(source, &playlists);
            });
        }
    }

    pub(super) fn session_policy(&self) -> sonata_runtime::player::SessionPolicy {
        sonata_runtime::player::SessionPolicy {
            hifi_substitution: self.published.config.hifi_substitution,
            jiosaavn_enabled: self.published.config.effective_jiosaavn_enabled(),
            cache_enabled: self.published.config.cache_limit_gb > 0,
        }
    }

    pub(super) fn spawn_open_stats_db(&mut self) {
        let paths = self.paths.clone();
        let int_tx = self.int_tx.clone();
        tokio::task::spawn_blocking(move || {
            let db = match StatsDb::open_with_paths(&paths) {
                Ok(db) => Some(db),
                Err(err) => {
                    tracing::warn!(client = "desktop", error = %err, "failed to open stats.db");
                    None
                }
            };
            let _ = int_tx.send(InternalEvent::StatsDbOpened(db));
        });
    }

    pub(super) fn refresh_listening_stats(&mut self, window: StatsWindow) {
        let Some(db) = self.stats_db.clone() else {
            self.published.stats.mutate(|st| {
                st.stats_window = window;
                st.stats_loading = false;
            });
            return;
        };
        self.published.stats.mutate(|st| {
            st.stats_window = window;
            st.stats_loading = true;
        });
        let int_tx = self.int_tx.clone();
        tokio::task::spawn_blocking(move || {
            let summary = db.query_summary(window).unwrap_or_default();
            let _ = int_tx.send(InternalEvent::StatsLoaded { window, summary });
        });
    }
}
