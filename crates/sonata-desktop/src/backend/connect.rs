//! Sonata Connect LAN pairing, snapshot publishing, and remote command dispatch.
//!
//! 1. **Server Lifecycle**: `sync_connect_server` starts or shuts down the Connect HTTP/WS service.
//! 2. **Pairing & State**: `refresh_connect_pair_state` and `publish_connect_snapshot` mirror live playback and audio settings.
//! 3. **Command Handling**: `handle_connect_command` validates transferred queues off-thread and forwards remote controls.

use super::audio_dsp::resolve_connect_eq_bands;
use super::types::{
    build_connect_snapshot, filter_transfer_tracks, parse_connect_normalization_mode,
};
use super::BackendEngine;
use sonata_core::connect::ConnectCommand;
use sonata_core::redaction::sensitive_text;
use sonata_runtime::connect::{ConnectHandle, ConnectServerConfig, PendingPairRequest};
use sonata_runtime::player::SessionCommand;
use tokio::sync::{mpsc, watch};

pub(super) async fn recv_connect_cmd(
    rx: &mut Option<mpsc::Receiver<ConnectCommand>>,
) -> Option<ConnectCommand> {
    match rx {
        Some(receiver) => receiver.recv().await,
        None => std::future::pending().await,
    }
}

pub(super) async fn recv_connect_pair_change(
    rx: &mut Option<watch::Receiver<Vec<PendingPairRequest>>>,
) -> Result<(), watch::error::RecvError> {
    match rx {
        Some(receiver) => receiver.changed().await,
        None => std::future::pending().await,
    }
}

impl BackendEngine {
    pub(super) async fn sync_connect_server(&mut self) {
        if self.config.connect_enabled {
            if let Some(ref handle) = self.connect_handle {
                handle.set_device_name(self.config.effective_connect_device_name().to_string());
                self.publish_connect_snapshot();
                return;
            }
        } else {
            if let Some(prev) = self.connect_handle.take() {
                prev.shutdown();
            }
            self.connect_cmd_rx = None;
            self.connect_pair_rx = None;
            self.connect_pin = None;
            self.connect_http_port = None;
            self.connect_paired_devices.clear();
            self.connect_pending_pair = None;
            self.connect_error = None;
            self.revisions.connect = self.revisions.connect.wrapping_add(1);
            return;
        }
        self.connect_error = None;
        let cfg = ConnectServerConfig {
            device_name: self.config.effective_connect_device_name().to_string(),
            paired_store_path: self.paths.connect_paired_path(),
            ..ConnectServerConfig::default()
        };
        match ConnectHandle::start(cfg).await {
            Ok((handle, cmd_rx)) => {
                self.connect_pin = Some(handle.current_pin());
                self.connect_http_port = Some(handle.http_port());
                self.connect_paired_devices = handle.paired_devices();
                self.connect_pair_rx = Some(handle.subscribe_pair_requests());
                self.connect_pending_pair = handle.pending_pair_requests().into_iter().next();
                self.connect_handle = Some(handle);
                self.connect_cmd_rx = Some(cmd_rx);
                self.revisions.connect = self.revisions.connect.wrapping_add(1);
                self.publish_connect_snapshot();
            }
            Err(err) => {
                let s = sonata_runtime::i18n::strings(self.config.language);
                let safe = sensitive_text(&err.to_string());
                tracing::warn!(client = "desktop", error = %safe, "failed to start Sonata Connect");
                self.connect_error = Some(format!("{}: {safe}", s.connect_start_failed));
                self.revisions.connect = self.revisions.connect.wrapping_add(1);
            }
        }
    }

    pub(super) fn refresh_connect_pair_state(&mut self) {
        if let Some(ref mut rx) = self.connect_pair_rx {
            let pending = rx.borrow_and_update().clone();
            self.connect_pending_pair = pending.into_iter().next();
        }
        if let Some(ref handle) = self.connect_handle {
            self.connect_paired_devices = handle.paired_devices();
        }
        self.revisions.connect = self.revisions.connect.wrapping_add(1);
    }

    pub(super) fn publish_connect_snapshot(&mut self) {
        let Some(ref handle) = self.connect_handle else {
            return;
        };
        self.connect_paired_devices = handle.paired_devices();
        self.connect_pin = Some(handle.current_pin());
        self.connect_pending_pair = handle.pending_pair_requests().into_iter().next();
        let snapshot = build_connect_snapshot(
            "",
            self.config.effective_connect_device_name(),
            &self.playback,
            self.muted,
            self.playback.loading_track,
            &self.config,
            &self.audio_devices,
            &self.audio_pipeline,
            self.video_mode,
            self.playback_speed,
            self.skip_silence,
        );
        handle.update_state(snapshot);
    }

    pub(super) async fn handle_connect_command(&mut self, cmd: ConnectCommand) {
        match cmd {
            ConnectCommand::Play => {
                let _ = self.session.send(SessionCommand::SetPaused(false)).await;
            }
            ConnectCommand::Pause => {
                let _ = self.session.send(SessionCommand::SetPaused(true)).await;
            }
            ConnectCommand::Next => {
                let _ = self.session.send(SessionCommand::Next).await;
            }
            ConnectCommand::Prev => {
                let _ = self
                    .session
                    .send(SessionCommand::Previous {
                        restart_if_after_secs: Some(4.0),
                    })
                    .await;
            }
            ConnectCommand::SeekAbsolute { position_secs } => {
                if position_secs.is_finite() {
                    let _ = self
                        .session
                        .send(SessionCommand::SeekAbsolute(position_secs.max(0.0)))
                        .await;
                }
            }
            ConnectCommand::SetVolume { volume } => {
                let clamped = volume.min(100);
                self.muted = false;
                self.playback.volume = clamped;
                self.config.volume = clamped;
                self.config_dirty = true;
                self.revisions.config = self.revisions.config.wrapping_add(1);
                let _ = self.session.send(SessionCommand::SetVolume(clamped)).await;
            }
            ConnectCommand::TransferQueue {
                tracks,
                start_index,
                position_secs,
            } => {
                let local_roots = if self.config.local_music_enabled {
                    self.config.effective_local_music_dirs()
                } else {
                    Vec::new()
                };
                let personal_only = self.config.personal_only_mode;
                let downloaded_ids = self.downloaded_track_ids.clone();
                let server_profiles = self.server_profiles.clone();
                let filtered_res = tokio::task::spawn_blocking(move || {
                    filter_transfer_tracks(
                        tracks,
                        start_index,
                        personal_only,
                        &downloaded_ids,
                        &local_roots,
                        &server_profiles,
                    )
                })
                .await
                .unwrap_or(None);
                let Some((filtered, idx)) = filtered_res else {
                    let s = sonata_runtime::i18n::strings(self.config.language);
                    self.status_line = s.connect_handoff_ignored.to_string();
                    return;
                };
                self.pending_connect_seek = filtered
                    .get(idx)
                    .filter(|_| position_secs.is_finite() && position_secs > 0.5)
                    .map(|t| (t.id.clone(), position_secs.max(0.0)));
                let s = sonata_runtime::i18n::strings(self.config.language);
                self.status_line = s.connect_queue_adopted.to_string();
                let _ = self
                    .session
                    .send(SessionCommand::PlayQueue {
                        tracks: filtered,
                        start_index: idx,
                        push_history: true,
                    })
                    .await;
            }
            ConnectCommand::SetEqualizer {
                enabled,
                preset,
                bands_db,
            } => {
                let resolved_bands =
                    resolve_connect_eq_bands(&self.config, preset.as_deref(), bands_db.as_deref());
                self.apply_equalizer_command(enabled, resolved_bands, true)
                    .await;
            }
            ConnectCommand::SetNormalization { mode } => {
                if let Some(parsed) = parse_connect_normalization_mode(&mode) {
                    self.apply_normalization_command(parsed).await;
                } else {
                    tracing::debug!(mode = %mode, "ignoring unknown Connect normalization mode");
                }
            }
            ConnectCommand::SetAudioDevice { device } => {
                self.apply_audio_device_command(&device).await;
            }
            ConnectCommand::SetAudioExclusive { enabled } => {
                self.apply_audio_exclusive_command(enabled).await;
            }
        }
    }
}
