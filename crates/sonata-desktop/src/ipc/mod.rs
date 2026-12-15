//! Typed Tauri v2 IPC layer bridging `BackendHandle` / `DesktopSnapshot` to the React webview.
//!
//! 1. **DTO Projections**: Serializes initial `UiSnapshotDto` and revision-gated `UiSnapshotDeltaDto`
//!    events while stripping secret credentials and unproxied self-hosted artwork URLs.
//! 2. **Streaming State**: Deduplicates snapshots so 40ms playback ticks emit lightweight
//!    `ProgressTickDto` events and unchanged collections are omitted on `SnapshotDelta` ticks.
//! 3. **Command Dispatch**: Deserializes `BackendCmd` requests directly and re-exports Tauri IPC commands.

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
    format_playlist_export, UiDetailSliceDto, UiDownloadsSliceDto, UiExploreSliceDto,
    UiHistorySliceDto, UiHomeSliceDto, UiLikedSliceDto, UiLocalSliceDto, UiPlaylistsSliceDto,
    UiRadioSliceDto, UiSearchSliceDto,
};
#[cfg(test)]
pub(crate) use playback::UiLyricsDto;
pub(crate) use playback::{
    ProgressTickDto, UiAudioSliceDto, UiLyricsSliceDto, UiPlaybackSliceDto, UiQueueSliceDto,
};
pub(crate) use servers::UiServersSliceDto;
pub(crate) use settings::{
    get_desktop_settings, update_desktop_settings, UiAuthSliceDto, UiConfigDto, UiConnectSliceDto,
    UiStatsSliceDto, UiStatusSliceDto,
};
pub(crate) use system::{
    get_platform, should_show_window_controls, window_close, window_minimize, window_set_mini_mode,
    window_start_dragging, window_toggle_fullscreen, window_toggle_maximize, SavedWindowBounds,
};

use crate::backend::{BackendCmd, BackendHandle, DesktopSnapshot, SnapshotRevisions, UiWindowCmd};
use crate::settings::DesktopSettings;
use serde::Serialize;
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
    #[serde(flatten)]
    pub status: UiStatusSliceDto,
    #[serde(flatten)]
    pub auth: UiAuthSliceDto,
    #[serde(flatten)]
    pub playlists: UiPlaylistsSliceDto,
    #[serde(flatten)]
    pub home: UiHomeSliceDto,
    #[serde(flatten)]
    pub explore: UiExploreSliceDto,
    #[serde(flatten)]
    pub radio: UiRadioSliceDto,
    #[serde(flatten)]
    pub history: UiHistorySliceDto,
    #[serde(flatten)]
    pub search: UiSearchSliceDto,
    #[serde(flatten)]
    pub detail: UiDetailSliceDto,
    #[serde(flatten)]
    pub liked: UiLikedSliceDto,
    #[serde(flatten)]
    pub queue: UiQueueSliceDto,
    #[serde(flatten)]
    pub playback: UiPlaybackSliceDto,
    #[serde(flatten)]
    pub audio: UiAudioSliceDto,
    #[serde(flatten)]
    pub lyrics: UiLyricsSliceDto,
    #[serde(flatten)]
    pub downloads: UiDownloadsSliceDto,
    #[serde(flatten)]
    pub servers: UiServersSliceDto,
    #[serde(flatten)]
    pub local: UiLocalSliceDto,
    #[serde(flatten)]
    pub stats: UiStatsSliceDto,
    #[serde(flatten)]
    pub connect: UiConnectSliceDto,
}

impl From<&DesktopSnapshot> for UiSnapshotDto {
    fn from(s: &DesktopSnapshot) -> Self {
        Self {
            config: UiConfigDto::from(s.config.as_ref()),
            status: UiStatusSliceDto::from(s),
            auth: UiAuthSliceDto::from(s),
            playlists: UiPlaylistsSliceDto::from(s),
            home: UiHomeSliceDto::from(s),
            explore: UiExploreSliceDto::from(s),
            radio: UiRadioSliceDto::from(s),
            history: UiHistorySliceDto::from(s),
            search: UiSearchSliceDto::from(s),
            detail: UiDetailSliceDto::from(s),
            liked: UiLikedSliceDto::from(s),
            queue: UiQueueSliceDto::from(s),
            playback: UiPlaybackSliceDto::from_snapshot(
                s,
                s.position_secs,
                s.playback.duration_secs,
            ),
            audio: UiAudioSliceDto::from(s),
            lyrics: UiLyricsSliceDto::from(s),
            downloads: UiDownloadsSliceDto::from(s),
            servers: UiServersSliceDto::from(s),
            local: UiLocalSliceDto::from(s),
            stats: UiStatsSliceDto::from(s),
            connect: UiConnectSliceDto::from(s),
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
            config: (r.config != prev.config).then(|| UiConfigDto::from(next.config.as_ref())),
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
        let mut last_paused = initial.playback.paused;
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
                        last_paused = snap.playback.paused;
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
                    let paused_changed = snap.playback.paused != last_paused;
                    let jumped = (pos - last_pos).abs() > 0.30;
                    if paused_changed
                        || jumped
                        || last_progress_emit
                            .is_none_or(|prev| prev.elapsed() >= Duration::from_millis(45))
                    {
                        last_progress_emit = Some(Instant::now());
                        last_paused = snap.playback.paused;
                        last_pos = pos;
                        if on_event
                            .send(BackendStreamEvent::Progress(ProgressTickDto {
                                position_secs: pos,
                                duration_secs: dur,
                                paused: snap.playback.paused,
                                loading_track: snap.playback.loading_track,
                                playback_speed: snap.playback.playback_speed,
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
pub(crate) fn dispatch_cmd(state: State<'_, AppState>, cmd: BackendCmd) -> Result<(), String> {
    state.backend.send(cmd);
    Ok(())
}
