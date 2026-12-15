//! Sonata Connect LAN pairing, snapshot publishing, and remote command dispatch.
//!
//! 1. **Server Lifecycle**: `sync_connect_server` starts or shuts down the Connect HTTP/WS service.
//! 2. **Pairing & State**: `refresh_connect_pair_state` and `publish_connect_snapshot` mirror live playback and audio settings.
//! 3. **Command Handling**: `handle_connect_command` validates transferred queues off-thread and forwards remote controls.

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
        if self.published.config.connect_enabled {
            if let Some(ref handle) = self.connect_handle {
                handle.set_device_name(
                    self.published
                        .config
                        .effective_connect_device_name()
                        .to_string(),
                );
                self.publish_connect_snapshot();
                return;
            }
        } else {
            if let Some(prev) = self.connect_handle.take() {
                prev.shutdown();
            }
            self.connect_cmd_rx = None;
            self.connect_pair_rx = None;
            self.published.connect.mutate(|c| {
                c.connect_running = false;
                c.connect_pin = None;
                c.connect_http_port = None;
                c.connect_paired_devices.clear();
                c.connect_pending_pair = None;
                c.connect_error = None;
            });
            return;
        }
        let device_name = self
            .published
            .config
            .effective_connect_device_name()
            .to_string();
        let lang = self.published.config.language;
        let cfg = ConnectServerConfig {
            device_name,
            paired_store_path: self.paths.connect_paired_path(),
            ..ConnectServerConfig::default()
        };
        match ConnectHandle::start(cfg).await {
            Ok((handle, cmd_rx)) => {
                let pin = Some(handle.current_pin());
                let port = Some(handle.http_port());
                let paired = handle.paired_devices();
                self.connect_pair_rx = Some(handle.subscribe_pair_requests());
                let pending = handle.pending_pair_requests().into_iter().next();
                self.connect_handle = Some(handle);
                self.connect_cmd_rx = Some(cmd_rx);
                self.published.connect.mutate(|c| {
                    c.connect_running = true;
                    c.connect_pin = pin;
                    c.connect_http_port = port;
                    c.connect_paired_devices = paired;
                    c.connect_pending_pair = pending;
                    c.connect_error = None;
                });
                self.publish_connect_snapshot();
            }
            Err(err) => {
                let s = sonata_runtime::i18n::strings(lang);
                let safe = sensitive_text(&err.to_string());
                tracing::warn!(client = "desktop", error = %safe, "failed to start Sonata Connect");
                self.published.connect.mutate(|c| {
                    c.connect_error = Some(format!("{}: {safe}", s.connect_start_failed));
                });
            }
        }
    }

    pub(super) fn refresh_connect_pair_state(&mut self) {
        let pending = self
            .connect_pair_rx
            .as_mut()
            .and_then(|rx| rx.borrow_and_update().clone().into_iter().next());
        let paired = self.connect_handle.as_ref().map(|h| h.paired_devices());
        self.published.connect.mutate(|c| {
            c.connect_pending_pair = pending;
            if let Some(p) = paired {
                c.connect_paired_devices = p;
            }
        });
    }

    pub(super) fn publish_connect_snapshot(&mut self) {
        let Some(ref handle) = self.connect_handle else {
            return;
        };
        let paired = handle.paired_devices();
        let pin = Some(handle.current_pin());
        let pending = handle.pending_pair_requests().into_iter().next();
        if self.published.connect.connect_paired_devices != paired
            || self.published.connect.connect_pin != pin
            || self.published.connect.connect_pending_pair != pending
        {
            self.published.connect.mutate(|c| {
                c.connect_paired_devices = paired;
                c.connect_pin = pin;
                c.connect_pending_pair = pending;
            });
        }
        let snapshot = build_connect_snapshot(
            "",
            self.published.config.effective_connect_device_name(),
            &self.published.queue.queue,
            &self.published.playback,
            self.playback_position_secs,
            &self.published.config,
            &self.published.audio.audio_devices,
            &self.published.audio.audio_pipeline,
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
                self.published.playback.mutate(|pb| {
                    pb.muted = false;
                    pb.volume = clamped;
                });
                self.published.config.mutate(|cfg| cfg.volume = clamped);
                self.config_dirty = true;
                let _ = self.session.send(SessionCommand::SetVolume(clamped)).await;
            }
            ConnectCommand::TransferQueue {
                tracks,
                start_index,
                position_secs,
            } => {
                let local_roots = if self.published.config.local_music_enabled {
                    self.published.config.effective_local_music_dirs()
                } else {
                    Vec::new()
                };
                let personal_only = self.published.config.personal_only_mode;
                let downloaded_ids = self.published.downloads.downloaded_track_ids.clone();
                let server_profiles = self.published.servers.server_profiles.clone();
                let lang = self.published.config.language;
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
                    let s = sonata_runtime::i18n::strings(lang);
                    self.published
                        .status
                        .mutate(|st| st.status_line = s.connect_handoff_ignored.to_string());
                    return;
                };
                self.pending_connect_seek = filtered
                    .get(idx)
                    .filter(|_| position_secs.is_finite() && position_secs > 0.5)
                    .map(|t| (t.id.clone(), position_secs.max(0.0)));
                let s = sonata_runtime::i18n::strings(lang);
                self.published
                    .status
                    .mutate(|st| st.status_line = s.connect_queue_adopted.to_string());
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
                let resolved_bands = self.audio_dsp.resolve_connect_eq_bands(
                    &self.published.config,
                    preset.as_deref(),
                    bands_db.as_deref(),
                );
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
