//! Snapshot publication, self-hosted art hydration, update checks, and graceful backend shutdown.
//!
//! 1. **Snapshot Publishing (`publish`)**: syncs runtime-derived slice fields, publishes an O(1)
//!    `Arc`-backed `DesktopSnapshot`, and updates MPRIS2, tray, and Connect.
//! 2. **Artwork Hydration & Updates**: `hydrate_self_hosted_track_art` and `spawn_update_check`.
//! 3. **Shutdown (`shutdown`)**: flushes stats, shuts down Connect, audio session, media tasks, Discord RPC, and tray.

use super::types::InternalEvent;
use super::BackendEngine;
use crate::integrations::mpris::{MprisSnapshot, MprisUpdate};
use crate::integrations::tray::TrayState;
use sonata_core::providers::Track;
use sonata_runtime::hyprland;
use sonata_runtime::media;
use std::sync::Arc;
use std::time::Duration;

impl BackendEngine {
    pub(super) fn spawn_update_check(&mut self) {
        if self.published.status.checking_updates {
            return;
        }
        self.published.status.mutate(|s| s.checking_updates = true);
        let http = self.http.clone();
        let int_tx = self.int_tx.clone();
        tokio::spawn(async move {
            match sonata_core::updater::check_for_updates_for(
                &http,
                sonata_core::updater::UpdateTarget::Desktop,
                sonata_core::updater::CURRENT_VERSION,
            )
            .await
            {
                Ok(info) => {
                    let _ = int_tx.send(InternalEvent::UpdateChecked(info));
                }
                Err(err) => {
                    let _ = int_tx.send(InternalEvent::UpdateCheckFailed(err.to_string()));
                }
            }
        });
    }

    fn sync_runtime_derived_slices(&mut self) {
        let discord_status = self.discord_rpc.status();
        if self.published.status.discord_status != discord_status {
            self.published
                .status
                .mutate(|s| s.discord_status = discord_status);
        }

        let autoplay = self.published.config.autoplay;
        let sleep_remaining = self.remaining_sleep_secs();
        if self.published.playback.autoplay != autoplay
            || self.published.playback.sleep_timer_remaining_secs != sleep_remaining
        {
            self.published.playback.mutate(|pb| {
                pb.autoplay = autoplay;
                pb.sleep_timer_remaining_secs = sleep_remaining;
            });
        }

        let automix_status = self.automix_service.models_status();
        let automix_models_downloading = self.automix_downloading || automix_status.downloading;
        let automix_models_ready = !automix_models_downloading && automix_status.ready;
        let automix_models_error = self
            .automix_error
            .clone()
            .or(automix_status.last_error)
            .map(|err| {
                sonata_runtime::i18n::localize_automix_error(self.published.config.language, &err)
            });
        if self.published.connect.automix_models_ready != automix_models_ready
            || self.published.connect.automix_models_downloading != automix_models_downloading
            || self.published.connect.automix_models_total_bytes != automix_status.total_bytes
            || self.published.connect.automix_models_error != automix_models_error
        {
            self.published.connect.mutate(|c| {
                c.automix_models_ready = automix_models_ready;
                c.automix_models_downloading = automix_models_downloading;
                c.automix_models_total_bytes = automix_status.total_bytes;
                c.automix_models_error = automix_models_error;
            });
        }
    }

    pub(super) async fn publish(&mut self, notify_integrations: bool) {
        self.refresh_bit_transparent_dsp();
        self.export_now_playing();
        self.publish_connect_snapshot();
        if self.config_dirty {
            self.config_dirty = false;
            self.save_config_async();
        }

        let live_pos = self.session.progress().interpolated_position();
        let mpris_snap = MprisSnapshot {
            track: self.current_track().cloned(),
            art_path: self.published.playback.art_path.clone(),
            motion_cover_path: self.published.playback.motion_cover_path.clone(),
            position_secs: live_pos,
            duration_secs: self.published.playback.duration_secs,
            paused: self.published.playback.paused,
            muted: self.published.playback.muted,
            volume: self.published.playback.volume,
            shuffle: self.published.playback.shuffle,
            repeat: self.published.playback.repeat,
            queue_len: self.published.queue.queue.len(),
            current_index: self.published.playback.current_index,
        };
        let _ = self.mpris_tx.send(MprisUpdate::Sync(Box::new(mpris_snap)));
        self.last_published_sleep_mins = self.remaining_sleep_secs().map(|s| s.div_ceil(60));

        if self.window_visible {
            self.sync_runtime_derived_slices();
            let duration_secs = self.published.playback.duration_secs;
            let snap = Arc::new(self.published.publish_snapshot(live_pos));
            let _ = self.progress_tx.send((live_pos, duration_secs));
            let _ = self.snap_tx.send(snap);
        }

        if notify_integrations {
            let cur = self.current_track();
            let tray_state = TrayState {
                title: cur.map(|t| t.title.clone()),
                artist: cur.map(|t| t.artist.clone()),
                paused: self.published.playback.paused,
                has_track: cur.is_some(),
                window_visible: self.window_visible,
                language: self.published.config.language,
            };
            if tray_state != self.last_tray_state {
                self.last_tray_state = tray_state.clone();
                if let Some(tray) = &self.tray_handle {
                    tray.update(tray_state).await;
                }
            }
        }
    }

    pub(super) fn hydrate_self_hosted_track_art(&self, track: &mut Track) {
        if !track.is_self_hosted() || track.thumbnail_url.is_some() {
            return;
        }
        let album_tracks = self
            .published
            .detail
            .album_detail
            .as_ref()
            .map(|a| a.tracks.as_slice())
            .unwrap_or(&[]);
        for pool in [
            self.published.servers.server_tracks.as_slice(),
            self.published.detail.playlist_tracks.as_slice(),
            self.published.search.search_results.as_slice(),
            self.published.queue.queue.as_slice(),
            album_tracks,
        ] {
            if let Some(found) = pool
                .iter()
                .find(|candidate| candidate.id == track.id && candidate.thumbnail_url.is_some())
            {
                track.thumbnail_url = found.thumbnail_url.clone();
                return;
            }
        }
    }

    pub(super) async fn shutdown(&mut self) {
        self.finalize_listen_stats();
        for (_, handle) in self.collection_download_tasks.drain() {
            handle.abort();
        }
        if let Some(handle) = self.connect_handle.take() {
            handle.shutdown();
        }
        media::clear_now_playing();
        let hyprland_addr = self.hyprland_window.clone();
        #[cfg(test)]
        let persist_session_on_shutdown = !self.suppress_config_save;
        #[cfg(not(test))]
        let persist_session_on_shutdown = true;
        let final_session = if persist_session_on_shutdown {
            self.session.snapshot_persistence().await.map(|mut s| {
                s.active_queue_playlist_id = self
                    .active_queue_playlist_id
                    .clone()
                    .filter(|id| !id.trim().is_empty());
                s
            })
        } else {
            None
        };
        let session_path = self.paths.playback_session_path();
        let final_cfg = (*self.published.config).clone();
        let tray = self.tray_handle.take();
        let (report, media_joined, _, _, save_res, _) = tokio::join!(
            self.session.shutdown(),
            self.media_loader.shutdown(Duration::from_millis(800)),
            self.discord_rpc.shutdown(),
            async {
                if let Some(addr) = hyprland_addr {
                    let _ = tokio::time::timeout(
                        Duration::from_millis(400),
                        hyprland::set_window_opacity(&addr, 1.0),
                    )
                    .await;
                }
            },
            tokio::task::spawn_blocking(move || -> anyhow::Result<()> {
                #[cfg(not(test))]
                final_cfg.save()?;
                #[cfg(test)]
                let _ = final_cfg;
                if persist_session_on_shutdown {
                    sonata_runtime::player::save_playback_session(
                        &session_path,
                        final_session.as_ref(),
                    )?;
                }
                Ok(())
            }),
            async {
                if let Some(tray) = tray {
                    tray.shutdown().await;
                }
            },
        );
        sonata_runtime::config::kill_all_managed_children_now();
        if !media_joined {
            tracing::warn!(client = "desktop", "media task shutdown timed out");
        }
        if !report.tasks_joined_cleanly {
            tracing::warn!(
                client = "desktop",
                tasks_joined_cleanly = report.tasks_joined_cleanly,
                "playback session shutdown incomplete"
            );
        }
        if let Ok(Err(err)) = save_res {
            tracing::warn!(
                client = "desktop",
                ?err,
                "failed to save config on shutdown"
            );
        }
    }
}
