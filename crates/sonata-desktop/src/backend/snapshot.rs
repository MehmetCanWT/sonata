//! Snapshot publication, self-hosted art hydration, update checks, and graceful backend shutdown.
//!
//! 1. **Snapshot Publishing (`publish`)**: updates MPRIS2, tray, Connect, and computes per-slice `SnapshotRevisions`
//!    so IPC clients only serialize changed collections.
//! 2. **Artwork Hydration & Updates**: `hydrate_self_hosted_track_art` and `spawn_update_check`.
//! 3. **Shutdown (`shutdown`)**: flushes stats, shuts down Connect, audio session, media tasks, Discord RPC, and tray.

use super::types::{DesktopSnapshot, InternalEvent, ScrobbleUiStatus, SnapshotRevisions};
use super::BackendEngine;
use crate::integrations::mpris::{MprisSnapshot, MprisUpdate};
use crate::integrations::tray::TrayState;
use sonata_core::providers::Track;
use sonata_runtime::hyprland;
use sonata_runtime::media;
use std::sync::Arc;
use std::time::Duration;

fn bump_if<T: PartialEq>(rev: &mut u64, changed: bool, _marker: &T) {
    if changed {
        *rev = rev.wrapping_add(1);
    }
}

fn track_eq(a: &Track, b: &Track) -> bool {
    a.id == b.id
        && a.title == b.title
        && a.artist == b.artist
        && a.album == b.album
        && a.album_id == b.album_id
        && a.duration_secs == b.duration_secs
        && a.thumbnail_url == b.thumbnail_url
        && a.liked == b.liked
        && a.set_video_id == b.set_video_id
        && a.audio_badge == b.audio_badge
        && a.is_explicit == b.is_explicit
        && a.source == b.source
}

fn tracks_slice_eq(a: &[Track], b: &[Track]) -> bool {
    a.len() == b.len() && a.iter().zip(b).all(|(x, y)| track_eq(x, y))
}

impl BackendEngine {
    pub(super) fn spawn_update_check(&mut self) {
        if self.checking_updates {
            return;
        }
        self.checking_updates = true;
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
            track: self.playback.current_track().cloned(),
            art_path: self.art_path.clone(),
            motion_cover_path: self.motion_cover_path.clone(),
            position_secs: live_pos,
            duration_secs: self.playback.duration_secs,
            paused: self.playback.paused,
            muted: self.muted,
            volume: self.playback.volume,
            shuffle: self.playback.shuffle,
            repeat: self.playback.repeat,
            queue_len: self.playback.queue.len(),
            current_index: self.playback.current_index,
        };
        let _ = self.mpris_tx.send(MprisUpdate::Sync(Box::new(mpris_snap)));
        self.last_published_sleep_mins = self.remaining_sleep_secs().map(|s| s.div_ceil(60));

        if self.window_visible {
            let scrobble_status = ScrobbleUiStatus {
                lastfm_enabled: self.scrobble_config.lastfm.enabled,
                lastfm_configured: self.scrobble_config.lastfm.is_configured(),
                lastfm_username: self.scrobble_config.lastfm.username.clone(),
                lastfm_api_key: self.scrobble_config.lastfm.api_key.clone(),
                listenbrainz_enabled: self.scrobble_config.listenbrainz.enabled,
                listenbrainz_configured: self.scrobble_config.listenbrainz.is_configured(),
                listenbrainz_username: self.scrobble_config.listenbrainz.username.clone(),
                last_error: self.scrobble_last_error.clone(),
            };

            let automix_status = self.automix_service.models_status();
            let automix_models_downloading = self.automix_downloading || automix_status.downloading;
            let automix_models_ready = !automix_models_downloading && automix_status.ready;
            let automix_models_error = self
                .automix_error
                .clone()
                .or(automix_status.last_error)
                .map(|err| {
                    sonata_runtime::i18n::localize_automix_error(self.config.language, &err)
                });

            let sleep_remaining = self.remaining_sleep_secs();
            let discord_status = self.discord_rpc.status();
            let avail_video_qualities = self
                .resolved_music_video
                .as_ref()
                .map(|mv| mv.qualities.clone())
                .unwrap_or_default();

            let prev = self.snap_tx.borrow().clone();
            let mut revs: SnapshotRevisions = self.revisions;

            // Diff `PartialEq` slices automatically against the previously published snapshot
            // so no scalar/collection mutation can ever go unobserved by delta IPC subscribers.
            if prev.active_nav != self.active_nav
                || prev.status_line != self.status_line
                || prev.spotify_notice != self.spotify_notice
                || prev.update_info != self.update_info
                || prev.checking_updates != self.checking_updates
                || prev.discord_status != discord_status
            {
                revs.status = revs.status.wrapping_add(1);
            }
            if prev.available_browsers != self.available_browsers
                || prev.signed_in_browser != self.signed_in_browser
                || prev.user_profile != self.user_profile
                || prev.user_avatar_path != self.user_avatar_path
                || prev.signing_in != self.signing_in
                || prev.sign_in_error != self.sign_in_error
                || prev.provider_state != self.provider_state
                || prev.tidal_device_auth != self.tidal_device_auth
            {
                revs.auth = revs.auth.wrapping_add(1);
            }
            if prev.ytm_playlists != self.ytm_playlists
                || prev.personal_playlists != self.personal_playlists
                || prev.library_extras_loading != self.library_extras_loading
            {
                revs.playlists = revs.playlists.wrapping_add(1);
            }
            if prev.liked_track_ids != self.liked_track_ids {
                revs.liked = revs.liked.wrapping_add(1);
            }
            if !tracks_slice_eq(&prev.queue, &self.playback.queue) {
                revs.queue = revs.queue.wrapping_add(1);
            }
            if prev.current_index != self.playback.current_index
                || prev.paused != self.playback.paused
                || prev.muted != self.muted
                || (prev.duration_secs - self.playback.duration_secs).abs() > f64::EPSILON
                || prev.volume != self.playback.volume
                || prev.shuffle != self.playback.shuffle
                || prev.repeat != self.playback.repeat
                || prev.autoplay != self.config.autoplay
                || prev.stream_badge != self.playback.stream_badge
                || prev.upgrading_quality != self.upgrading_quality
                || prev.loading_track != self.playback.loading_track
                || (prev.playback_speed - self.playback_speed).abs() > f64::EPSILON
                || prev.skip_silence != self.skip_silence
                || prev.bit_transparent_dsp != self.bit_transparent_dsp
                || prev.sleep_timer_remaining_secs != sleep_remaining
                || prev.video_mode != self.video_mode
                || prev.video_loading != self.video_loading
                || prev.music_video_candidate.is_some() != self.music_video_candidate.is_some()
                || prev.available_video_qualities != avail_video_qualities
                || prev.art_path != self.art_path
                || prev.ambient_rgb != self.ambient_rgb
                || prev.motion_cover_path != self.motion_cover_path
                || prev.mixing_state != self.mixing_state
            {
                revs.playback = revs.playback.wrapping_add(1);
            }
            if prev.audio_devices != self.audio_devices
                || prev.audio_pipeline != self.audio_pipeline
            {
                revs.audio = revs.audio.wrapping_add(1);
            }
            if prev.lyrics != self.lyrics
                || prev.lyrics_providers != self.lyrics_providers
                || prev.active_lyrics_provider_id != self.active_lyrics_provider_id
                || prev.lyrics_offset_ms != self.lyrics_offset_ms
                || prev.translated_lyrics != self.translated_lyrics
                || prev.romanized_lyrics != self.romanized_lyrics
            {
                revs.lyrics = revs.lyrics.wrapping_add(1);
            }
            if prev.downloaded_tracks != self.downloaded_tracks
                || prev.downloaded_collections != self.downloaded_collections
                || prev.synced_collection_ids != self.synced_collection_ids
                || prev.downloaded_track_ids != self.downloaded_track_ids
                || prev.downloading_track_ids != self.downloading_track_ids
                || prev.upgrading_downloads != self.upgrading_downloads
                || prev.downloads_total_bytes != self.downloads_total_bytes
            {
                revs.downloads = revs.downloads.wrapping_add(1);
            }
            if prev.scrobble_status != scrobble_status
                || prev.stats_window != self.stats_window
                || prev.stats_summary != self.stats_summary
                || prev.stats_loading != self.stats_loading
            {
                revs.stats = revs.stats.wrapping_add(1);
            }
            if prev.connect_running != self.connect_handle.is_some()
                || prev.connect_http_port != self.connect_http_port
                || prev.connect_pin != self.connect_pin
                || prev.connect_paired_devices != self.connect_paired_devices
                || prev.connect_pending_pair != self.connect_pending_pair
                || prev.connect_error != self.connect_error
                || prev.automix_models_ready != automix_models_ready
                || prev.automix_models_downloading != automix_models_downloading
                || prev.automix_models_total_bytes != automix_status.total_bytes
                || prev.automix_models_error != automix_models_error
            {
                revs.connect = revs.connect.wrapping_add(1);
            }
            bump_if(
                &mut revs.local,
                prev.local_scanning != self.local_scanning,
                &self.local_scanning,
            );
            self.revisions = revs;
            self.snapshot_revision = self.snapshot_revision.wrapping_add(1);

            let snap = Arc::new(DesktopSnapshot {
                snapshot_revision: self.snapshot_revision,
                revisions: revs,
                config: self.config.clone(),
                active_nav: self.active_nav.clone(),
                status_line: self.status_line.clone(),
                available_browsers: self.available_browsers.clone(),
                signed_in_browser: self.signed_in_browser.clone(),
                user_profile: self.user_profile.clone(),
                user_avatar_path: self.user_avatar_path.clone(),
                signing_in: self.signing_in,
                sign_in_error: self.sign_in_error.clone(),
                provider_state: self.provider_state.clone(),
                tidal_device_auth: self.tidal_device_auth.clone(),
                ytm_playlists: self.ytm_playlists.clone(),
                library_albums: self.library_albums.clone(),
                library_artists: self.library_artists.clone(),
                library_extras_loading: self.library_extras_loading,
                home_chips: self.home_chips.clone(),
                active_home_chip: self.active_home_chip.clone(),
                home_shelves: self.home_shelves.clone(),
                home_loading: self.home_loading,
                home_error: self.home_error.clone(),
                explore_shelves: self.explore_shelves.clone(),
                mood_tiles: self.mood_tiles.clone(),
                explore_loading: self.explore_loading,
                mood_page_title: self.mood_page_title.clone(),
                mood_page_shelves: self.mood_page_shelves.clone(),
                mood_page_loading: self.mood_page_loading,
                shelf_detail: self.shelf_detail.clone(),
                radio_shelves: self.radio_shelves.clone(),
                radio_loading: self.radio_loading,
                history_tracks: self.history_tracks.clone(),
                history_loading: self.history_loading,
                last_played_tracks: self.last_played_tracks.clone(),
                recent_searches: self.recent_searches.clone(),
                search_suggestions: self.search_suggestions.clone(),
                search_query: self.search_query.clone(),
                search_results: self.search_results.clone(),
                search_rich: self.search_rich.clone(),
                search_loading: self.search_loading,
                playlist_id: self.playlist_id.clone(),
                playlist_heading: self.playlist_heading.clone(),
                playlist_subtitle: self.playlist_subtitle.clone(),
                playlist_cover_url: self.playlist_cover_url.clone(),
                playlist_editable: self.playlist_editable,
                playlist_tracks: self.playlist_tracks.clone(),
                playlist_loading: self.playlist_loading,
                album_detail: self.album_detail.clone(),
                album_loading: self.album_loading,
                album_error: self.album_error.clone(),
                artist_page: self.artist_page.clone(),
                artist_banner_url: self.artist_banner_url.clone(),
                artist_loading: self.artist_loading,
                artist_error: self.artist_error.clone(),
                liked_track_ids: self.liked_track_ids.clone(),
                queue: self.playback.queue.clone(),
                current_index: self.playback.current_index,
                paused: self.playback.paused,
                muted: self.muted,
                position_secs: live_pos,
                duration_secs: self.playback.duration_secs,
                volume: self.playback.volume,
                shuffle: self.playback.shuffle,
                repeat: self.playback.repeat,
                autoplay: self.config.autoplay,
                stream_badge: self.playback.stream_badge.clone(),
                upgrading_quality: self.upgrading_quality,
                loading_track: self.playback.loading_track,
                playback_speed: self.playback_speed,
                skip_silence: self.skip_silence,
                bit_transparent_dsp: self.bit_transparent_dsp,
                audio_devices: self.audio_devices.clone(),
                audio_pipeline: self.audio_pipeline.clone(),
                sleep_timer_remaining_secs: sleep_remaining,
                video_mode: self.video_mode,
                video_loading: self.video_loading,
                music_video_candidate: self.music_video_candidate.clone(),
                available_video_qualities: avail_video_qualities,
                lyrics: self.lyrics.clone(),
                lyrics_providers: self.lyrics_providers.clone(),
                active_lyrics_provider_id: self.active_lyrics_provider_id.clone(),
                lyrics_offset_ms: self.lyrics_offset_ms,
                translated_lyrics: self.translated_lyrics.clone(),
                romanized_lyrics: self.romanized_lyrics.clone(),
                art_path: self.art_path.clone(),
                motion_cover_path: self.motion_cover_path.clone(),
                ambient_rgb: self.ambient_rgb,
                spotify_notice: self.spotify_notice.clone(),
                update_info: self.update_info.clone(),
                checking_updates: self.checking_updates,
                downloaded_tracks: self.downloaded_tracks.clone(),
                downloaded_collections: self.downloaded_collections.clone(),
                synced_collection_ids: self.synced_collection_ids.clone(),
                downloaded_track_ids: self.downloaded_track_ids.clone(),
                downloading_track_ids: self.downloading_track_ids.clone(),
                upgrading_downloads: self.upgrading_downloads,
                downloads_total_bytes: self.downloads_total_bytes,
                discord_status,
                server_profiles: self.server_profiles.clone(),
                server_statuses: self.server_statuses.clone(),
                server_health: self.server_health.clone(),
                server_speed_tests: self.server_speed_tests.clone(),
                server_speed_testing: self.server_speed_testing.clone(),
                active_server_id: self.active_server_id.clone(),
                server_libraries: self.server_libraries.clone(),
                server_artists: self.server_artists.clone(),
                server_albums: self.server_albums.clone(),
                server_playlists: self.server_playlists.clone(),
                server_tracks: self.server_tracks.clone(),
                server_current_folder: self.server_current_folder.clone(),
                server_loading: self.server_loading,
                server_test_result: self.server_test_result.clone(),
                local_scan: self.local_scan.clone(),
                local_scanning: self.local_scanning,
                personal_playlists: self.personal_playlists.clone(),
                scrobble_status,
                stats_window: self.stats_window,
                stats_summary: self.stats_summary.clone(),
                stats_loading: self.stats_loading,
                connect_running: self.connect_handle.is_some(),
                connect_http_port: self.connect_http_port,
                connect_pin: self.connect_pin.clone(),
                connect_paired_devices: self.connect_paired_devices.clone(),
                connect_pending_pair: self.connect_pending_pair.clone(),
                connect_error: self.connect_error.clone(),
                automix_models_ready,
                automix_models_downloading,
                automix_models_total_bytes: automix_status.total_bytes,
                automix_models_error,
                mixing_state: self.mixing_state.clone(),
            });

            let _ = self
                .progress_tx
                .send((live_pos, self.playback.duration_secs));
            let _ = self.snap_tx.send(snap);
        }

        if notify_integrations {
            let cur = self.playback.current_track();
            let tray_state = TrayState {
                title: cur.map(|t| t.title.clone()),
                artist: cur.map(|t| t.artist.clone()),
                paused: self.playback.paused,
                has_track: cur.is_some(),
                window_visible: self.window_visible,
                language: self.config.language,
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
            .album_detail
            .as_ref()
            .map(|a| a.tracks.as_slice())
            .unwrap_or(&[]);
        for pool in [
            self.server_tracks.as_slice(),
            self.playlist_tracks.as_slice(),
            self.search_results.as_slice(),
            self.playback.queue.as_slice(),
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
        let final_cfg = self.config.clone();
        let tray = self.tray_handle.take();
        let (report, media_joined, _, _, save_res, _) = tokio::join!(
            self.session.shutdown(),
            self.media_tasks.shutdown(Duration::from_millis(800)),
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
