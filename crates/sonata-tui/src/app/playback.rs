//! TUI playback session adapter, client-local lyrics/artwork loading, Kitty graphics, and status export.
//!
//! 1. **Session Bridge**: translates TUI transport controls into `SessionCommand`s and mirrors
//!    `SessionEvent`s and coalesced `PlaybackProgress` into local UI state.
//! 2. **Client Media Tasks**: owns TUI-local lyrics, cover art, cover enrichment, and motion cover
//!    frame decoding under a per-generation `PlaybackTaskSet`.
//! 3. **Terminal Graphics & Export**: renders Kitty inline images and writes deduplicated
//!    `$XDG_RUNTIME_DIR/sonata/now_playing.json` state.

use super::{ActiveModal, App, AppEvent, SelectedEqPreset};
use ratatui_image::picker::ProtocolType;
use sonata_core::lyrics::LyricsState;
use sonata_core::player::RepeatMode;
use sonata_core::providers::{CatalogProvider, Track};
use sonata_runtime::config::{sanitize_crossfade_secs, sanitize_eq_bands, MAX_CROSSFADE_SECS};
use sonata_runtime::media;
pub(crate) use sonata_runtime::player::merge_measured_audio_badge;
use sonata_runtime::player::{
    collect_endless_autoplay_excludes, lyrics_provider_result_to_state,
    order_lyrics_provider_results, rank_listener_preferred_artists, remaining_sleep_secs,
    select_endless_autoplay_seeds, AudioDspController, DspUpdateOutcome, LyricsOffsetAction,
    NowPlayingExportRequest, SessionCommand, SessionEvent, TrackMediaLoader,
};
use std::io::Write;
use std::sync::Arc;
use std::time::{Duration, Instant};

pub(crate) const PLAYBACK_SPEED_PRESETS: &[f64] = &[0.75, 1.0, 1.25, 1.5, 1.75, 2.0];
pub(crate) const SLEEP_TIMER_PRESET_SECS: &[Option<u64>] = &[
    None,
    Some(15 * 60),
    Some(30 * 60),
    Some(45 * 60),
    Some(60 * 60),
];

/// Steps through the discrete playback speed presets (`0.75x..=2.0x`).
pub(crate) fn step_speed_preset(current: f64, forward: bool) -> f64 {
    let idx = PLAYBACK_SPEED_PRESETS
        .iter()
        .enumerate()
        .min_by(|(_, a), (_, b)| {
            ((*a - current).abs())
                .partial_cmp(&((*b - current).abs()))
                .unwrap_or(std::cmp::Ordering::Equal)
        })
        .map(|(i, _)| i)
        .unwrap_or(1);
    let next = if forward {
        (idx + 1) % PLAYBACK_SPEED_PRESETS.len()
    } else {
        (idx + PLAYBACK_SPEED_PRESETS.len() - 1) % PLAYBACK_SPEED_PRESETS.len()
    };
    PLAYBACK_SPEED_PRESETS[next]
}

/// Cycles through `Off`, `15m`, `30m`, `45m`, and `60m` sleep timer presets.
pub(crate) fn next_sleep_preset(current_remaining_secs: Option<u64>, forward: bool) -> Option<u64> {
    let idx = match current_remaining_secs {
        None | Some(0) => 0,
        Some(rem) => SLEEP_TIMER_PRESET_SECS
            .iter()
            .enumerate()
            .skip(1)
            .min_by_key(|(_, preset)| preset.unwrap_or(0).abs_diff(rem))
            .map(|(i, _)| i)
            .unwrap_or(1),
    };
    let next = if forward {
        (idx + 1) % SLEEP_TIMER_PRESET_SECS.len()
    } else {
        (idx + SLEEP_TIMER_PRESET_SECS.len() - 1) % SLEEP_TIMER_PRESET_SECS.len()
    };
    SLEEP_TIMER_PRESET_SECS[next]
}

/// Formats remaining sleep-timer seconds as `MM:SS` (or `H:MM:SS` if >= 1 hour).
pub(crate) fn format_sleep_countdown(secs: u64) -> String {
    let hours = secs / 3600;
    let mins = (secs % 3600) / 60;
    let rem_secs = secs % 60;
    if hours > 0 {
        format!("{hours}:{mins:02}:{rem_secs:02}")
    } else {
        format!("{mins:02}:{rem_secs:02}")
    }
}

impl App {
    pub(crate) fn start_listen_tracking(&mut self, play_seq: u64, track: &Track) {
        let tx = self.tx.clone();
        self.listen_telemetry.start(
            play_seq,
            track,
            &self.scrobble_client,
            &self.scrobble_config,
            move |err| {
                let _ = tx.send(AppEvent::ScrobbleError(err));
            },
        );
    }

    pub(crate) fn pause_listen_tracking(&mut self) {
        self.listen_telemetry.pause();
    }

    pub(crate) fn resume_listen_tracking(&mut self) {
        self.listen_telemetry.resume();
    }

    pub(crate) fn advance_listen_tracking(&mut self) {
        let is_playing = !self.playback.paused && !self.playback.loading_track;
        let tx = self.tx.clone();
        self.listen_telemetry.advance(
            self.play_seq,
            is_playing,
            &self.scrobble_client,
            &self.scrobble_config,
            move |err| {
                let _ = tx.send(AppEvent::ScrobbleError(err));
            },
        );
    }

    pub(crate) fn finalize_listen_stats(&mut self) {
        let refresh_win =
            matches!(self.modal, ActiveModal::ListeningStats(_)).then_some(self.stats_window);
        let tx = self.tx.clone();
        let finalized = self.listen_telemetry.finalize(
            self.config.personal_only_mode,
            &self.catalog,
            self.stats_db.clone(),
            refresh_win,
            move |window, summary| {
                let _ = tx.send(AppEvent::StatsLoaded { window, summary });
            },
        );
        if finalized && self.config.clap_enabled {
            if let (Some(track), Some(db)) = (
                self.playback.current_track().cloned(),
                self.stats_db.clone(),
            ) {
                let ratio = if self.playback.duration_secs.is_finite()
                    && self.playback.duration_secs > 0.0
                {
                    (self.playback.position_secs / self.playback.duration_secs).clamp(0.0, 1.0)
                } else {
                    0.5
                };
                let outcome = if ratio >= 0.75 {
                    "completed"
                } else if ratio < 0.25 {
                    "early_skip"
                } else {
                    "partial"
                };
                let mix_origin = self.personal_mixes.iter().find_map(|m| {
                    m.tracks
                        .iter()
                        .any(|mt| mt.track.id == track.id)
                        .then(|| m.id.clone())
                });
                if let Some(mix_id) = mix_origin {
                    self.record_mix_track_exposure(&track, &mix_id, outcome);
                }
                let cache_db = self.cache_db.clone();
                let scope = self.catalog.active_provider().as_key().to_string();
                let tx_taste = self.tx.clone();
                tokio::spawn(async move {
                    sonata_runtime::personal_mixes::update_desktop_taste_from_event(
                        db.clone(),
                        cache_db,
                        track.id,
                        outcome,
                        None,
                        scope.clone(),
                    )
                    .await;
                    let summary = tokio::task::spawn_blocking(move || {
                        super::load_taste_cluster_summary(&db, &scope)
                    })
                    .await
                    .ok()
                    .flatten();
                    let _ = tx_taste.send(AppEvent::TasteClusterSummaryReady { summary });
                });
            }
        }
    }

    pub(crate) fn toggle_gapless(&mut self) {
        self.config.gapless_enabled = !self.config.gapless_enabled;
        self.save_config_async();
        self.enqueue_session_cmd(SessionCommand::SetGapless(self.config.gapless_enabled));
        let s = sonata_runtime::i18n::strings(self.config.language);
        self.status_line = format!(
            "{}: {}",
            s.gapless_playback,
            if self.config.gapless_enabled {
                s.enabled
            } else {
                s.disabled
            }
        );
    }

    pub(crate) fn step_crossfade(&mut self, forward: bool) {
        let cur = sanitize_crossfade_secs(self.config.crossfade_secs);
        let next = if forward {
            if cur >= MAX_CROSSFADE_SECS {
                0
            } else {
                cur + 1
            }
        } else if cur == 0 {
            MAX_CROSSFADE_SECS
        } else {
            cur - 1
        };
        self.config.crossfade_secs = next;
        self.save_config_async();
        self.enqueue_session_cmd(SessionCommand::SetCrossfade(next));
        let s = sonata_runtime::i18n::strings(self.config.language);
        self.status_line = if next == 0 {
            format!("{}: {}", s.crossfade, s.off)
        } else {
            format!("{}: {next}s", s.crossfade)
        };
    }

    pub(crate) fn toggle_automix(&mut self) {
        self.config.automix_enabled = !self.config.automix_enabled;
        self.save_config_async();
        self.enqueue_session_cmd(SessionCommand::SetAutomix(self.config.automix_enabled));
        let s = sonata_runtime::i18n::strings(self.config.language);
        self.status_line = if self.config.automix_enabled {
            s.automix_enabled_notice.to_string()
        } else {
            s.automix_disabled_notice.to_string()
        };
    }

    pub(crate) fn toggle_clap(&mut self) {
        self.config.clap_enabled = !self.config.clap_enabled;
        self.save_config_async();
        self.enqueue_session_cmd(SessionCommand::SetClap(self.config.clap_enabled));
        self.status_line = if self.config.clap_enabled {
            "CLAP Audio analysis enabled".to_string()
        } else {
            "CLAP Audio analysis disabled".to_string()
        };
        if self.config.clap_enabled {
            self.maybe_analyze_current_track_with_clap();
        }
    }

    pub(crate) fn toggle_discovery(&mut self) {
        self.config.discovery_enabled = !self.config.discovery_enabled;
        self.save_config_async();
        self.enqueue_session_cmd(SessionCommand::SetDiscovery(self.config.discovery_enabled));
        self.status_line = if self.config.discovery_enabled {
            "Discovery mixes enabled".to_string()
        } else {
            "Discovery mixes disabled".to_string()
        };
        if self.config.discovery_enabled {
            self.trigger_discovery_sync(false);
        }
    }

    pub(crate) fn build_discovery_sync_config(
        &self,
    ) -> sonata_core::discovery::DiscoverySyncConfig {
        let non_empty = |raw: &str| {
            let trimmed = raw.trim();
            (!trimmed.is_empty()).then(|| trimmed.to_string())
        };
        let lb_user = non_empty(&self.scrobble_config.listenbrainz.username);
        let lb_tok = non_empty(&self.scrobble_config.listenbrainz.token);
        let lfm_key = non_empty(&self.scrobble_config.lastfm.api_key);
        sonata_core::discovery::DiscoverySyncConfig {
            listenbrainz_username: lb_user,
            listenbrainz_token: lb_tok,
            lastfm_api_key: lfm_key,
            offline_only: self.config.personal_only_mode,
            ..Default::default()
        }
    }

    pub(crate) fn trigger_discovery_sync(&mut self, force: bool) {
        if self.discovery_sync_inflight {
            self.status_line = "Discovery sync already running...".to_string();
            return;
        }
        let (Some(stats_db), Some(cache_db)) = (self.stats_db.clone(), self.cache_db.clone())
        else {
            return;
        };
        self.discovery_sync_inflight = true;
        self.status_line = "Syncing discovery pool...".to_string();
        let sync_cfg = self.build_discovery_sync_config();
        let worker_cfg = sonata_runtime::discovery_sync::DiscoverySyncWorkerConfig::default();
        let last_sync = self.discovery_last_sync_epoch_secs;
        let http = self.http.clone();
        let tx = self.tx.clone();
        tokio::spawn(async move {
            let now_secs = std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .map(|d| d.as_secs() as i64)
                .unwrap_or(0);
            let res = sonata_runtime::discovery_sync::maybe_run_discovery_sync(
                &http,
                &cache_db,
                &stats_db,
                &worker_cfg,
                &sync_cfg,
                last_sync,
                now_secs,
                force,
            )
            .await;
            let count_db = stats_db.clone();
            let candidate_count = tokio::task::spawn_blocking(move || {
                count_db.count_discovery_candidates(None).unwrap_or(0)
            })
            .await
            .unwrap_or(0);
            let summary = match res {
                Ok(Some(report)) => format!(
                    "Discovery: {} seeds, +{} stored ({} pool)",
                    report.seeds_selected, report.candidates_stored, candidate_count
                ),
                Ok(None) => format!("Discovery: pool ready ({candidate_count})"),
                Err(err) => format!("Discovery sync error: {err}"),
            };
            let _ = tx.send(AppEvent::DiscoverySynced {
                summary,
                candidate_count,
            });
        });
    }

    pub(crate) fn build_desktop_mix_request(
        &self,
        force: bool,
    ) -> sonata_runtime::personal_mixes::DesktopMixRequest {
        let mut seen = std::collections::HashSet::new();
        let mut candidates = Vec::new();
        let mut push_track = |t: &Track| {
            if !t.id.is_empty() && seen.insert(t.id.clone()) {
                candidates.push(t.clone());
            }
        };
        for t in &self.local_scan.tracks {
            push_track(t);
        }
        for dt in &self.downloaded_tracks {
            let t = dt.to_track();
            push_track(&t);
        }
        for pl in &self.personal_playlists {
            for t in &pl.tracks {
                push_track(t);
            }
        }
        for t in &self.playback.queue {
            push_track(t);
        }
        for t in &self.visible_tracks {
            push_track(t);
        }
        sonata_runtime::personal_mixes::DesktopMixRequest {
            candidates,
            liked_track_ids: self.liked_track_ids.clone(),
            disliked_track_ids: std::collections::HashSet::new(),
            local_hour: None,
            scope_key: self.catalog.active_provider().as_key().to_string(),
            clap_enabled: self.config.clap_enabled,
            discovery_enabled: self.config.discovery_enabled,
            force_refresh: force,
        }
    }

    pub(crate) fn refresh_desktop_mixes(&mut self, force: bool) {
        let Some(stats_db) = self.stats_db.clone() else {
            return;
        };
        let cache_db = self.cache_db.clone();
        let req = self.build_desktop_mix_request(force);
        let tx = self.tx.clone();
        tokio::spawn(async move {
            match sonata_runtime::personal_mixes::build_desktop_mixes(stats_db, cache_db, req).await
            {
                Ok(mixes) => {
                    let _ = tx.send(AppEvent::PersonalMixesReady { mixes });
                }
                Err(err) => {
                    tracing::debug!(client = "tui", error = %err, "desktop mixes build failed");
                }
            }
        });
    }

    pub(crate) fn rotate_desktop_mix(&mut self, mix_id: &str) {
        let Some(stats_db) = self.stats_db.clone() else {
            return;
        };
        let cache_db = self.cache_db.clone();
        let req = self.build_desktop_mix_request(true);
        let mut current = self.personal_mixes.clone();
        let mix_id_owned = mix_id.to_string();
        let tx = self.tx.clone();
        tokio::spawn(async move {
            match sonata_runtime::personal_mixes::refresh_desktop_mix(
                stats_db,
                cache_db,
                mix_id_owned.clone(),
                req,
            )
            .await
            {
                Ok(Some(updated)) => {
                    if let Some(slot) = current.iter_mut().find(|m| m.id == mix_id_owned) {
                        *slot = updated;
                    } else {
                        current.push(updated);
                    }
                    let _ = tx.send(AppEvent::PersonalMixesReady { mixes: current });
                }
                Ok(None) => {}
                Err(err) => {
                    tracing::debug!(
                        client = "tui",
                        mix_id = %mix_id_owned,
                        error = %err,
                        "desktop mix rotation failed"
                    );
                }
            }
        });
    }

    pub(crate) fn record_mix_track_exposure(&self, track: &Track, mix_id: &str, outcome: &str) {
        let Some(stats_db) = self.stats_db.clone() else {
            return;
        };
        let canonical_key = sonata_core::stats::canonical_track_key(&track.title, &track.artist);
        let mix_id_owned = mix_id.to_string();
        let outcome_owned = outcome.to_string();
        let reward = match outcome {
            "completed" | "liked" => Some(1.0_f32),
            "early_skip" | "disliked" => Some(-0.6_f32),
            _ => None,
        };
        tokio::spawn(async move {
            sonata_runtime::personal_mixes::record_desktop_mix_exposure(
                stats_db.clone(),
                canonical_key,
                mix_id_owned.clone(),
                &outcome_owned,
            )
            .await;
            if let Some(r) = reward {
                sonata_runtime::personal_mixes::update_desktop_bandit_reward(
                    stats_db,
                    mix_id_owned,
                    r,
                )
                .await;
            }
        });
    }

    pub(crate) fn toggle_hf_auto_update(&mut self) {
        self.config.hf_auto_update_models = !self.config.hf_auto_update_models;
        self.save_config_async();
        self.status_line = if self.config.hf_auto_update_models {
            "Hugging Face model auto-update enabled".to_string()
        } else {
            "Hugging Face model auto-update disabled".to_string()
        };
    }

    pub(crate) fn trigger_hf_models_sync(&mut self, force: bool) {
        if self.hf_sync_inflight {
            self.status_line = "Model sync already running...".to_string();
            return;
        }
        self.hf_sync_inflight = true;
        self.status_line = "Syncing Hugging Face models...".to_string();
        let owner = self.automix_service.owner().clone();
        let tx = self.tx.clone();
        tokio::spawn(async move {
            use sonata_core::automix::HfUpdateStatus;
            let client = sonata_core::http::https_client_builder()
                .user_agent(sonata_core::SONATA_REPO_USER_AGENT)
                .connect_timeout(std::time::Duration::from_secs(8))
                .timeout(std::time::Duration::from_secs(120))
                .build()
                .unwrap_or_else(|_| sonata_core::providers::build_http_client());
            let results = owner.sync_hf_models(&client, force).await;
            let mut updated = 0usize;
            let mut installed = 0usize;
            let mut up_to_date = 0usize;
            let mut skipped = 0usize;
            let mut failed = 0usize;
            for r in &results {
                match r.status {
                    HfUpdateStatus::Updated => updated += 1,
                    HfUpdateStatus::Installed => installed += 1,
                    HfUpdateStatus::UpToDate => up_to_date += 1,
                    HfUpdateStatus::SkippedCooldown => skipped += 1,
                    HfUpdateStatus::Failed => failed += 1,
                }
            }
            let summary = if failed > 0 {
                format!(
                    "HF sync: {installed} new, {updated} updated, {up_to_date} ok, {skipped} skipped, {failed} failed"
                )
            } else {
                format!(
                    "HF sync: {installed} new, {updated} updated, {up_to_date} ok, {skipped} skipped"
                )
            };
            let _ = tx.send(AppEvent::HfModelsSynced { summary });
        });
    }

    pub(super) fn apply_dsp_outcome(&mut self, outcome: DspUpdateOutcome) {
        if let Some(status) = outcome.status_line {
            self.status_line = crate::ui::sanitize_tui_text(&status);
        }
        if outcome.persist_now {
            self.config_dirty = false;
            self.save_config_async();
        } else if outcome.config_dirty {
            self.config_dirty = true;
        }
        for cmd in outcome.commands {
            self.enqueue_session_cmd(cmd);
        }
    }

    pub(crate) fn set_eq_band(&mut self, band: usize, db: f32, persist: bool) {
        if let Some(outcome) = self
            .audio_dsp
            .set_eq_band(&mut self.config, band, db, persist)
        {
            self.apply_dsp_outcome(outcome);
        }
    }

    pub(crate) fn toggle_equalizer(&mut self) {
        let outcome = self.audio_dsp.toggle_equalizer(&mut self.config);
        self.apply_dsp_outcome(outcome);
    }

    pub(crate) fn adjust_eq_band(&mut self, band: usize, delta_db: f32) {
        if let Some(outcome) = self
            .audio_dsp
            .adjust_eq_band(&mut self.config, band, delta_db)
        {
            self.apply_dsp_outcome(outcome);
        }
    }

    pub(crate) fn resolve_selected_eq_preset(&self) -> Option<SelectedEqPreset> {
        self.audio_dsp.resolve_selected_eq_preset(&self.config)
    }

    pub(crate) fn display_eq_preset_name(&self, canonical: &str) -> String {
        crate::ui::sanitize_tui_text(&AudioDspController::display_eq_preset_name(
            canonical,
            self.config.language,
        ))
    }

    pub(crate) fn current_eq_preset_label(&self) -> String {
        crate::ui::sanitize_tui_text(&self.audio_dsp.current_eq_preset_label(&self.config))
    }

    pub(crate) fn cycle_eq_preset(&mut self, forward: bool) {
        let outcome = self.audio_dsp.cycle_eq_preset(&mut self.config, forward);
        self.apply_dsp_outcome(outcome);
    }

    pub(crate) fn reset_eq_flat(&mut self) {
        let outcome = self.audio_dsp.reset_eq_flat(&mut self.config);
        self.apply_dsp_outcome(outcome);
    }

    pub(crate) fn select_custom_eq_preset(&mut self, idx: usize) {
        if let Some(outcome) = self
            .audio_dsp
            .select_custom_eq_preset(&mut self.config, idx)
        {
            self.apply_dsp_outcome(outcome);
        }
    }

    pub(crate) fn open_equalizer_modal(&mut self) {
        self.eq_save_input = None;
        self.modal = ActiveModal::Equalizer { selected_band: 0 };
    }

    pub(crate) fn close_equalizer_modal(&mut self) {
        self.eq_save_input = None;
        self.flush_config();
        self.modal = ActiveModal::None;
    }

    pub(crate) fn open_eq_save_prompt(&mut self) {
        self.eq_save_input = Some(String::new());
    }

    pub(crate) fn save_custom_eq_preset(&mut self, name: &str) -> bool {
        let bands = sanitize_eq_bands(self.config.eq_bands_db);
        let res = self
            .audio_dsp
            .save_custom_eq_preset(&mut self.config, name, bands);
        if res.ok {
            self.config_dirty = false;
            self.save_config_async();
        }
        self.status_line = crate::ui::sanitize_tui_text(&res.status_line);
        res.ok
    }

    pub(crate) fn delete_selected_custom_eq_preset(&mut self) -> bool {
        let res = self
            .audio_dsp
            .delete_selected_custom_eq_preset(&mut self.config);
        if res.ok {
            self.save_config_async();
        }
        self.status_line = crate::ui::sanitize_tui_text(&res.status_line);
        res.ok
    }

    pub(crate) fn effective_active_audio_device(&self) -> String {
        AudioDspController::effective_active_audio_device(&self.config, &self.audio_pipeline)
    }

    pub(crate) fn audio_device_label(&self, device_id: &str) -> String {
        crate::ui::sanitize_tui_text(&AudioDspController::audio_device_label(
            &self.audio_devices,
            device_id,
            self.config.language,
        ))
    }

    pub(crate) fn toggle_device_auto_eq(&mut self) {
        let next = !self.config.device_auto_eq_enabled;
        let outcome = self
            .audio_dsp
            .set_device_auto_eq_enabled(&mut self.config, next);
        self.apply_dsp_outcome(outcome);
        if next {
            self.apply_auto_eq_for_active_device();
        }
    }

    pub(crate) fn cycle_active_device_eq_binding(&mut self, forward: bool) {
        let device_id = self.effective_active_audio_device();
        let res = self.audio_dsp.cycle_device_eq_binding(
            &mut self.config,
            &self.audio_devices,
            &device_id,
            forward,
        );
        self.status_line = crate::ui::sanitize_tui_text(&res.status_line);
        if res.changed {
            self.save_config_async();
            if res.should_apply_auto_eq {
                self.audio_dsp.clear_last_auto_eq_device();
                self.apply_auto_eq_for_active_device();
            }
        }
    }

    pub(crate) fn apply_auto_eq_for_active_device(&mut self) -> bool {
        let device_id = self.effective_active_audio_device();
        let Some(outcome) = self.audio_dsp.resolve_and_apply_device_auto_eq(
            &mut self.config,
            &self.audio_devices,
            &device_id,
        ) else {
            return false;
        };
        self.apply_dsp_outcome(outcome);
        true
    }

    pub(crate) fn step_normalization_mode(&mut self, forward: bool) {
        let outcome = self.audio_dsp.step_normalization(&mut self.config, forward);
        self.apply_dsp_outcome(outcome);
    }

    pub(crate) fn is_bit_transparent_dsp(&self) -> bool {
        AudioDspController::compute_bit_transparent_dsp(
            &self.config,
            self.video_mode,
            self.playback_speed,
        )
    }

    pub(crate) fn handle_session_event(&mut self, event: SessionEvent) {
        match event {
            SessionEvent::SessionRestored {
                mut queue,
                current_index,
                history,
                position_secs,
                stream_badge,
            } => {
                for track in &mut queue {
                    track.liked = self.liked_track_ids.contains(&track.id);
                }
                let duration_secs = current_index
                    .and_then(|idx| queue.get(idx))
                    .and_then(|track| track.duration_secs)
                    .unwrap_or(0) as f64;
                self.playback.queue = queue;
                self.playback.current_index = current_index;
                self.playback.history = history;
                self.playback.clear_upcoming();
                self.playback.active_stream = None;
                self.playback.base_stream = None;
                self.playback.paused = true;
                self.playback.loading_track = false;
                self.playback.position_secs = position_secs;
                self.playback.duration_secs = duration_secs;
                self.playback.stream_badge = stream_badge;
                self.clap_inflight_key = None;
                self.last_session_persist_at = Some(Instant::now());
                self.reload_lyrics_offset();
                if let Some(track) = self.playback.current_track().cloned() {
                    self.start_client_media_for_track(self.play_seq, track);
                }
            }
            SessionEvent::QueueChanged {
                mut queue,
                current_index,
                status,
            } => {
                let prev_track_id = self.playback.current_track().map(|t| t.id.clone());
                for track in &mut queue {
                    track.liked = self.liked_track_ids.contains(&track.id);
                }
                self.playback.queue = queue;
                self.playback.current_index = current_index;
                self.playback
                    .history
                    .retain(|&idx| idx < self.playback.queue.len());
                let next_track_id = self.playback.current_track().map(|t| t.id.clone());
                if prev_track_id != next_track_id {
                    self.reload_lyrics_offset();
                }
                if let Some(notice) = status {
                    let msg =
                        sonata_runtime::i18n::format_queue_status(self.config.language, &notice);
                    self.status_line = crate::ui::sanitize_tui_text(&msg);
                }
                self.persist_playback_session_async();
            }
            SessionEvent::TrackTransition {
                generation,
                index,
                track,
                ..
            } => {
                self.finalize_listen_stats();
                self.listen_telemetry.clear();
                self.clap_inflight_key = None;
                self.play_seq = generation.value();
                if let Some(prev) = self.playback.current_index {
                    if prev != index && prev < self.playback.queue.len() {
                        self.playback.history.push(prev);
                        if self.playback.history.len() > 100 {
                            let excess = self.playback.history.len() - 100;
                            self.playback.history.drain(..excess);
                        }
                    }
                }
                self.playback.current_index = Some(index);
                self.playback.position_secs = 0.0;
                self.playback.duration_secs = track.duration_secs.unwrap_or(0) as f64;
                self.playback.loading_track = true;
                self.playback.paused = true;
                let s = sonata_runtime::i18n::strings(self.config.language);
                self.playback.stream_badge = s.badge_resolving.to_string();
                self.status_line = format!(
                    "{}: {} — {}",
                    s.loading_prefix,
                    crate::ui::sanitize_tui_text(&track.title),
                    crate::ui::sanitize_tui_text(&track.artist)
                );
                self.start_client_media_for_track(generation.value(), track);
                self.sync_discord_rpc();
                self.persist_playback_session_async();
            }
            SessionEvent::PreparingNextTrack { track, .. } => {
                let s = sonata_runtime::i18n::strings(self.config.language);
                self.playback.loading_track = true;
                self.playback.paused = true;
                self.playback.stream_badge = s.badge_preparing_next.to_string();
                self.status_line = format!(
                    "{}: {}",
                    s.caching_next_track,
                    crate::ui::sanitize_tui_text(&track.title)
                );
            }
            SessionEvent::StreamLoaded {
                generation,
                track_id,
                stream,
                resume_at,
                ..
            } => {
                if generation.value() != self.play_seq {
                    return;
                }
                self.playback.loading_track = false;
                self.playback.paused = true;
                self.playback.position_secs = resume_at;
                self.playback.set_active_stream(stream.clone());
                self.playback.stream_badge = stream.badge;
                if let Some(track) = self.playback.current_track().filter(|t| t.id == track_id) {
                    let s = sonata_runtime::i18n::strings(self.config.language);
                    self.status_line = format!(
                        "{}: {} — {}",
                        s.starting_prefix,
                        crate::ui::sanitize_tui_text(&track.title),
                        crate::ui::sanitize_tui_text(&track.artist)
                    );
                }
                self.sync_discord_rpc();
                self.persist_playback_session_async();
            }
            SessionEvent::PlaybackStarted {
                generation,
                track,
                badge,
                was_initial_start,
                ..
            } => {
                if generation.value() != self.play_seq {
                    return;
                }
                self.playback.loading_track = false;
                self.playback.paused = false;
                self.playback.stream_badge = badge;
                self.sync_discord_rpc();
                if was_initial_start {
                    self.start_listen_tracking(generation.value(), &track);
                    self.status_line.clear();
                    if !self.config.personal_only_mode {
                        if sonata_core::playlists::is_personal_track_id(&track.id) {
                            if self.config.effective_attribute_personal_to_ytm()
                                && self
                                    .catalog
                                    .is_provider_enabled(CatalogProvider::YouTubeMusic)
                            {
                                let ytm = self.catalog.ytm();
                                let attr_track = track.clone();
                                tokio::spawn(async move {
                                    match ytm.attribute_personal_track_to_ytm(&attr_track).await {
                                        Ok(Some(vid)) => {
                                            tracing::debug!(
                                                client = "tui",
                                                track_id = %attr_track.id,
                                                ytm_video_id = %vid,
                                                "personal track attributed to ytm"
                                            );
                                        }
                                        Ok(None) => {}
                                        Err(err) => {
                                            tracing::debug!(
                                                client = "tui",
                                                track_id = %attr_track.id,
                                                error = %err,
                                                "ytm personal attribution failed"
                                            );
                                        }
                                    }
                                });
                            }
                        } else {
                            self.listen_telemetry.report_playback_start(
                                &track,
                                self.config.personal_only_mode,
                                &self.catalog,
                            );
                        }
                    }
                } else {
                    self.resume_listen_tracking();
                }
                if was_initial_start {
                    self.maybe_analyze_current_track_with_clap();
                }
                self.start_cover_enrichment();
                self.start_motion_cover_for_current_track();
            }
            SessionEvent::AudioQualityUpdated {
                generation,
                track_id,
                badge,
                ..
            } => {
                if generation.value() != self.play_seq {
                    return;
                }
                if self
                    .playback
                    .current_track()
                    .is_some_and(|t| t.id != track_id)
                {
                    return;
                }
                self.playback.stream_badge =
                    merge_measured_audio_badge(&self.playback.stream_badge, &badge);
            }
            SessionEvent::PausedChanged {
                paused,
                position_secs,
                ..
            } => {
                self.playback.paused = paused;
                self.playback.position_secs = position_secs;
                if paused {
                    self.pause_listen_tracking();
                    self.persist_playback_session_async();
                } else {
                    self.resume_listen_tracking();
                }
                self.sync_discord_rpc();
            }
            SessionEvent::Seeked { position_secs, .. } => {
                if !position_secs.is_finite() {
                    return;
                }
                let pos = position_secs.max(0.0);
                self.playback.position_secs = pos;
                let _ = self.mpris_tx.send(crate::mpris::MprisUpdate::Seeked(pos));
                self.sync_discord_rpc();
                self.persist_playback_session_async();
            }
            SessionEvent::DurationChanged {
                generation,
                duration_secs,
                updated_track,
                ..
            } => {
                if generation.value() != self.play_seq
                    || !duration_secs.is_finite()
                    || duration_secs <= 0.0
                {
                    return;
                }
                self.playback.duration_secs = duration_secs;
                let dur_u64 = duration_secs.round() as u64;
                if let Some(track) = self
                    .playback
                    .current_index
                    .and_then(|idx| self.playback.queue.get_mut(idx))
                {
                    if track
                        .duration_secs
                        .is_none_or(|prev| prev.abs_diff(dur_u64) > 3)
                    {
                        track.duration_secs = Some(dur_u64);
                    }
                }
                if let Some(lyrics_track) = updated_track {
                    let lyrics_valid = matches!(
                        &self.lyrics,
                        LyricsState::Synced(lines)
                            if sonata_core::lyrics::synced_lyrics_match_duration(
                                lines,
                                Some(dur_u64),
                            )
                    );
                    if !lyrics_valid {
                        let lyrics_tx = self.tx.clone();
                        self.media_loader.spawn_lyrics_fetch(
                            self.play_seq,
                            lyrics_track,
                            self.http.clone(),
                            &self.catalog,
                            self.cache_db.clone(),
                            self.paths.clone(),
                            self.config.cache_limit_bytes(),
                            self.resolver.extension_manager(),
                            self.config.lyrics_provider_order.clone(),
                            move |play_seq, track_id, lyrics, providers| {
                                let _ = lyrics_tx.send(AppEvent::LyricsReady {
                                    play_seq,
                                    track_id,
                                    lyrics,
                                    providers,
                                });
                            },
                        );
                    }
                }
            }
            SessionEvent::UpgradeStarted { .. } | SessionEvent::UpgradeUnavailable { .. } => {}
            SessionEvent::StreamUpgraded {
                generation,
                stream,
                resume_at,
                ..
            } => {
                if generation.value() != self.play_seq {
                    return;
                }
                self.playback.set_upgraded_stream(stream.clone());
                self.playback.position_secs = resume_at;
                self.playback.stream_badge = stream.badge;
            }
            SessionEvent::UpgradeFallback {
                generation,
                stream,
                resume_at,
                ..
            } => {
                if generation.value() != self.play_seq {
                    return;
                }
                self.playback.position_secs = resume_at;
                self.playback.paused = true;
                self.playback.set_active_stream(stream.clone());
                self.playback.stream_badge = stream.badge;
                let s = sonata_runtime::i18n::strings(self.config.language);
                self.status_line = s.upgrade_failed_continuing.to_string();
            }
            SessionEvent::RecoveryStarted { generation, .. } => {
                if generation.value() != self.play_seq {
                    return;
                }
                let s = sonata_runtime::i18n::strings(self.config.language);
                self.playback.loading_track = true;
                self.playback.paused = true;
                self.playback.stream_badge = s.badge_retrying.to_string();
                self.status_line = s.stream_expired_retrying.to_string();
            }
            SessionEvent::TrackEnded { .. } => {
                self.finalize_listen_stats();
            }
            SessionEvent::QueueFinished { .. } => {
                self.finalize_listen_stats();
                let active = self.catalog.active_provider();
                let autoplay_eligible = !self.config.personal_only_mode
                    && self.config.autoplay
                    && self.playback.repeat == RepeatMode::Off
                    && !self.playback.queue.is_empty()
                    && (active == CatalogProvider::YouTubeMusic
                        || self.catalog.is_provider_enabled(active));
                let seeds = if autoplay_eligible {
                    select_endless_autoplay_seeds(
                        active,
                        &self.playback.queue,
                        self.playback.current_index,
                    )
                } else {
                    Vec::new()
                };
                if !seeds.is_empty() {
                    let play_seq = self.play_seq;
                    let recent_tracks: Vec<Track> = self
                        .playback
                        .history
                        .iter()
                        .rev()
                        .filter_map(|&idx| self.playback.queue.get(idx).cloned())
                        .collect();
                    let excludes =
                        collect_endless_autoplay_excludes(&self.playback.queue, &recent_tracks, 40);
                    let preferred_artists =
                        rank_listener_preferred_artists(&self.playback.queue, &recent_tracks, &[]);
                    // Do not attach `self.current_playlist_id` (sidebar view state) to endless radio.
                    let playlist_id: Option<String> = None;
                    let catalog = Arc::clone(&self.catalog);
                    let tx = self.tx.clone();
                    self.playback.loading_track = true;
                    self.playback.paused = true;
                    let s = sonata_runtime::i18n::strings(self.config.language);
                    self.playback.stream_badge = s.badge_radio.to_string();
                    self.media_loader.spawn(async move {
                        let tracks = catalog
                            .fetch_endless_radio_queue(
                                &seeds,
                                playlist_id.as_deref(),
                                &excludes,
                                &preferred_artists,
                            )
                            .await
                            .unwrap_or_default();
                        let _ = tx.send(AppEvent::AutoplayTracksReady { play_seq, tracks });
                    });
                } else {
                    let s = sonata_runtime::i18n::strings(self.config.language);
                    self.playback.paused = true;
                    self.playback.loading_track = false;
                    self.playback.position_secs = 0.0;
                    self.playback.stream_badge = s.badge_finished.to_string();
                    self.mixing_state = None;
                    self.discord_rpc.try_clear_activity();
                }
            }
            SessionEvent::Stopped { generation } => {
                self.finalize_listen_stats();
                self.listen_telemetry.clear();
                self.clap_inflight_key = None;
                self.play_seq = generation.value();
                self.media_loader.restart_tasks();
                self.reload_lyrics_offset();
                self.listen_telemetry.invalidate_lyrics_export();
                let s = sonata_runtime::i18n::strings(self.config.language);
                self.playback.paused = true;
                self.playback.loading_track = false;
                self.playback.position_secs = 0.0;
                self.playback.stream_badge = s.badge_stopped.to_string();
                self.mixing_state = None;
                self.discord_rpc.try_clear_activity();
                self.persist_playback_session_async();
            }
            SessionEvent::PlaybackError {
                generation,
                error,
                badge,
                ..
            } => {
                if generation.value() != self.play_seq {
                    return;
                }
                self.playback.loading_track = false;
                self.playback.paused = true;
                self.playback.stream_badge =
                    sonata_runtime::i18n::format_error_badge(self.config.language, badge)
                        .to_string();
                let s = sonata_runtime::i18n::strings(self.config.language);
                let localized =
                    sonata_runtime::i18n::localize_playback_error(self.config.language, &error);
                self.status_line = format!(
                    "{}: {}",
                    s.playback_error,
                    crate::ui::sanitize_tui_text(&localized)
                );
                self.sync_discord_rpc();
            }
            SessionEvent::ModeChanged {
                shuffle,
                repeat,
                volume,
                muted,
            } => {
                let changed = self.playback.shuffle != shuffle
                    || self.playback.repeat != repeat
                    || self.playback.volume != volume
                    || self.muted != muted;
                self.playback.shuffle = shuffle;
                self.playback.repeat = repeat;
                self.playback.volume = volume;
                self.muted = muted;
                if changed {
                    self.sync_mpris(None);
                }
            }
            SessionEvent::PlaybackOptionsChanged {
                playback_speed,
                skip_silence,
                video_mode,
                sleep_timer_remaining_secs,
            } => {
                let video_changed = self.video_mode != video_mode;
                self.playback_speed = playback_speed;
                self.skip_silence = skip_silence;
                self.video_mode = video_mode;
                self.sleep_timer_deadline = sleep_timer_remaining_secs
                    .filter(|&s| s > 0)
                    .map(|secs| Instant::now() + Duration::from_secs(secs));
                if video_changed {
                    self.reload_lyrics_offset();
                    self.listen_telemetry.invalidate_lyrics_export();
                }
                self.sync_discord_rpc();
            }
            SessionEvent::PrecacheUpdated { .. } => {}
            SessionEvent::AudioDevicesUpdated {
                devices,
                active_device,
                fallback_active,
            } => {
                let was_fallback = self.audio_pipeline.device_fallback_active;
                self.audio_devices = devices;
                self.audio_pipeline.active_device = active_device;
                self.audio_pipeline.device_fallback_active = fallback_active;
                if fallback_active
                    && !was_fallback
                    && self.config.audio_device != sonata_runtime::config::DEFAULT_AUDIO_DEVICE
                {
                    let s = sonata_runtime::i18n::strings(self.config.language);
                    self.status_line = s.output_device_fallback_notice.to_string();
                }
                self.apply_auto_eq_for_active_device();
            }
            SessionEvent::AudioPipelineUpdated(telemetry) => {
                let was_fallback = self.audio_pipeline.device_fallback_active;
                let became_fallback = telemetry.device_fallback_active && !was_fallback;
                self.audio_pipeline = telemetry;
                if became_fallback
                    && self.config.audio_device != sonata_runtime::config::DEFAULT_AUDIO_DEVICE
                {
                    let s = sonata_runtime::i18n::strings(self.config.language);
                    self.status_line = s.output_device_fallback_notice.to_string();
                }
                self.apply_auto_eq_for_active_device();
            }
            SessionEvent::MixingStateChanged(state) => {
                self.mixing_state = state;
            }
        }
    }

    pub(crate) fn step_audio_device(&mut self, forward: bool) {
        let outcome = self.audio_dsp.step_audio_device(
            &mut self.config,
            &mut self.audio_pipeline,
            &self.audio_devices,
            forward,
        );
        self.apply_dsp_outcome(outcome);
    }

    pub(crate) fn refresh_audio_devices(&mut self) {
        self.enqueue_session_cmd(SessionCommand::RefreshAudioDevices);
        let s = sonata_runtime::i18n::strings(self.config.language);
        self.status_line = format!("{}: {}", s.output_device, s.refresh);
    }

    /// One-key Bit-Perfect Mode toggle: enabling automatically picks the best direct hardware DAC
    /// (e.g. `alsa/hw:*`, `wasapi/*`, `coreaudio*`) when available, then engages Exclusive Mode.
    pub(crate) fn toggle_bit_perfect_mode(&mut self) {
        let outcome = self.audio_dsp.toggle_bit_perfect_mode(
            &mut self.config,
            &mut self.audio_pipeline,
            &self.audio_devices,
        );
        self.apply_dsp_outcome(outcome);
    }

    pub(crate) fn toggle_audio_exclusive(&mut self) {
        let next = !self.config.audio_exclusive;
        let outcome =
            self.audio_dsp
                .apply_audio_exclusive(&mut self.config, &mut self.audio_pipeline, next);
        self.apply_dsp_outcome(outcome);
    }

    pub(crate) fn now_playing_audio_telemetry(&self) -> media::NowPlayingAudioTelemetry {
        media::NowPlayingAudioTelemetry {
            audio_device: self.effective_active_audio_device(),
            current_ao: self.audio_pipeline.current_ao.clone(),
            audio_exclusive: self.config.audio_exclusive,
            bit_transparent_dsp: self.is_bit_transparent_dsp(),
            input_sample_rate_hz: self.audio_pipeline.input_sample_rate_hz,
            output_sample_rate_hz: self.audio_pipeline.output_sample_rate_hz,
            input_bit_depth: self.audio_pipeline.input_bit_depth,
            output_bit_depth: self.audio_pipeline.output_bit_depth,
            resampled: self.audio_pipeline.resampled,
        }
    }

    pub(crate) fn sleep_timer_remaining_secs(&self) -> Option<u64> {
        remaining_sleep_secs(self.sleep_timer_deadline)
    }

    pub(crate) fn set_playback_speed(&mut self, speed: f64) {
        let sanitized = sonata_runtime::config::sanitize_playback_speed(speed);
        self.playback_speed = sanitized;
        self.config.playback_speed = sanitized;
        self.save_config_async();
        self.enqueue_session_cmd(SessionCommand::SetPlaybackSpeed(sanitized));
        self.sync_discord_rpc();
        let s = sonata_runtime::i18n::strings(self.config.language);
        self.status_line = format!("{}: {:.2}x", s.playback_speed, sanitized);
    }

    pub(crate) fn step_playback_speed(&mut self, forward: bool) {
        let next = step_speed_preset(self.playback_speed, forward);
        self.set_playback_speed(next);
    }

    pub(crate) fn toggle_skip_silence(&mut self) {
        self.config.skip_silence = !self.config.skip_silence;
        self.skip_silence = self.config.skip_silence && !self.video_mode;
        self.save_config_async();
        self.enqueue_session_cmd(SessionCommand::SetSkipSilence(self.config.skip_silence));
        let s = sonata_runtime::i18n::strings(self.config.language);
        self.status_line = format!(
            "{}: {}",
            s.skip_silence,
            if self.config.skip_silence {
                s.enabled
            } else {
                s.disabled
            }
        );
    }

    pub(crate) fn cycle_sleep_timer(&mut self, forward: bool) {
        let next = next_sleep_preset(self.sleep_timer_remaining_secs(), forward);
        self.sleep_timer_deadline = next.map(|secs| Instant::now() + Duration::from_secs(secs));
        self.enqueue_session_cmd(SessionCommand::SetSleepTimer(next));
        let s = sonata_runtime::i18n::strings(self.config.language);
        self.status_line = match next {
            Some(secs) => format!("{}: {}m", s.sleep_timer, secs / 60),
            None => format!("{}: {}", s.sleep_timer, s.off),
        };
    }

    pub(crate) fn toggle_lyrics_translate(&mut self) {
        self.config.lyrics_translate = !self.config.lyrics_translate;
        self.save_config_async();
        if !self.config.lyrics_translate {
            self.translated_lyrics = None;
            self.lyrics_cache_rev = self.lyrics_cache_rev.wrapping_add(1);
        } else {
            self.refresh_lyrics_transforms();
        }
        let s = sonata_runtime::i18n::strings(self.config.language);
        self.status_line = format!(
            "{}: {}",
            s.translate_lyrics,
            if self.config.lyrics_translate {
                s.enabled
            } else {
                s.disabled
            }
        );
    }

    pub(crate) fn toggle_lyrics_romanize(&mut self) {
        self.config.lyrics_romanize = !self.config.lyrics_romanize;
        self.save_config_async();
        if !self.config.lyrics_romanize {
            self.romanized_lyrics = None;
            self.lyrics_cache_rev = self.lyrics_cache_rev.wrapping_add(1);
        } else {
            self.refresh_lyrics_transforms();
        }
        let s = sonata_runtime::i18n::strings(self.config.language);
        self.status_line = format!(
            "{}: {}",
            s.romanize_lyrics,
            if self.config.lyrics_romanize {
                s.enabled
            } else {
                s.disabled
            }
        );
    }

    /// Formats a signed lyrics offset millisecond value (`+200ms`, `-100ms`, `0ms`).
    pub(crate) fn format_lyrics_offset_value(offset_ms: i32) -> String {
        TrackMediaLoader::format_lyrics_offset_value(offset_ms)
    }

    /// Loads `lyrics_offset_ms` from `CacheDb` for the currently active track and `video_mode`.
    pub(crate) fn reload_lyrics_offset(&mut self) {
        let track_id = self.playback.current_track().map(|t| t.id.clone());
        self.reload_lyrics_offset_for_track_id(track_id.as_deref());
    }

    fn reload_lyrics_offset_for_track_id(&mut self, track_id: Option<&str>) {
        let video_mode = self.video_mode;
        let tx = self.tx.clone();
        self.lyrics_offset_ms = self
            .media_loader
            .resolve_or_spawn_lyrics_offset(
                self.cache_db.clone(),
                track_id,
                video_mode,
                move |track_id, video_mode, offset_ms| {
                    let _ = tx.send(AppEvent::LyricsOffsetLoaded {
                        track_id,
                        video_mode,
                        offset_ms,
                    });
                },
            )
            .unwrap_or(0);
    }

    fn apply_lyrics_offset_action(&mut self, action: LyricsOffsetAction) {
        let track_id = self.playback.current_track().map(|t| t.id.clone());
        let Some(update) = self.media_loader.update_lyrics_offset(
            self.cache_db.clone(),
            track_id.as_deref(),
            self.video_mode,
            action,
            self.config.language,
        ) else {
            return;
        };
        self.lyrics_offset_ms = update.offset_ms;
        self.listen_telemetry.invalidate_lyrics_export();
        self.export_now_playing();
        self.status_line = crate::ui::sanitize_tui_text(&update.status_line);
    }

    /// Steps the active track's persistent lyrics sync offset by `delta_ms` (`[-5000, +5000]`).
    pub(crate) fn step_lyrics_offset(&mut self, delta_ms: i32) {
        self.apply_lyrics_offset_action(LyricsOffsetAction::Step {
            current_ms: self.lyrics_offset_ms,
            delta_ms,
        });
    }

    /// Resets the active track's persistent lyrics sync offset to `0ms`.
    pub(crate) fn reset_lyrics_offset(&mut self) {
        self.apply_lyrics_offset_action(LyricsOffsetAction::Set(0));
    }

    pub(crate) fn reset_lyrics_display_and_refresh_transforms(&mut self) {
        self.translated_lyrics = None;
        self.romanized_lyrics = None;
        self.lyrics_cache_rev = self.lyrics_cache_rev.wrapping_add(1);
        self.lyrics_layout_cache = None;
        self.lyrics_scroll_init = false;
        self.lyrics_scroll_target = 0.0;
        self.lyrics_scroll_vel = 0.0;
        self.lyrics_prev_active = None;
        self.lyrics_cur_active = None;
        self.lyrics_manual_scroll_until = None;
        self.refresh_lyrics_transforms();
    }

    pub(crate) fn maybe_analyze_current_track_with_clap(&mut self) {
        if !self.config.clap_enabled {
            return;
        }
        let Some(track) = self.playback.current_track().cloned() else {
            return;
        };
        let Some(cache_db) = self.cache_db.clone() else {
            return;
        };
        let owner = self.automix_service.owner().clone();
        if !owner.is_model_available(sonata_core::automix::SonataModelKind::ClapAudio) {
            return;
        }
        let (url, headers) = if let Some(stream) = self.playback.active_stream.as_ref() {
            (stream.url.clone(), stream.headers.clone())
        } else if let Some(local_path) = track.id.strip_prefix("local:") {
            (local_path.to_string(), Vec::new())
        } else {
            return;
        };
        let play_seq = self.play_seq;
        if self
            .clap_inflight_key
            .as_ref()
            .is_some_and(|(seq, tid)| *seq == play_seq && tid == &track.id)
        {
            return;
        }
        self.clap_inflight_key = Some((play_seq, track.id.clone()));
        let duration_secs =
            if self.playback.duration_secs.is_finite() && self.playback.duration_secs > 0.0 {
                self.playback.duration_secs
            } else {
                track.duration_secs.unwrap_or(0) as f64
            };
        let tx = self.tx.clone();
        let track_id = track.id;
        let canonical_key = sonata_core::stats::canonical_track_key(&track.title, &track.artist);

        self.media_loader.spawn(async move {
            let db_check = cache_db.clone();
            let tid_check = track_id.clone();
            let already_cached = tokio::task::spawn_blocking(move || {
                db_check
                    .get_clap_embedding(&tid_check)
                    .ok()
                    .flatten()
                    .is_some_and(|c| {
                        c.model_version == sonata_core::automix::CLAP_AUDIO_MODEL_VERSION
                    })
            })
            .await
            .unwrap_or(false);
            if already_cached {
                let _ = tx.send(AppEvent::ClapAnalysisFinished { play_seq, track_id });
                return;
            }

            let window = match sonata_runtime::automix::decode_audio_window_ffmpeg(
                &url,
                &headers,
                false,
                duration_secs,
            )
            .await
            {
                Ok(w) => w,
                Err(err) => {
                    tracing::debug!(
                        client = "tui",
                        track_id = %track_id,
                        error = %err,
                        "standalone CLAP PCM decode skipped"
                    );
                    let _ = tx.send(AppEvent::ClapAnalysisFinished { play_seq, track_id });
                    return;
                }
            };

            let (mel, frames) = tokio::task::spawn_blocking(move || {
                let mono_48k = sonata_core::automix::dsp::downmix_and_resample_mono(
                    &window.mono_22050,
                    sonata_core::automix::dsp::SONATA_MEL_SAMPLE_RATE,
                    1,
                    sonata_core::automix::dsp::CLAP_SAMPLE_RATE,
                );
                sonata_core::automix::dsp::compute_clap_mel_64(&mono_48k)
            })
            .await
            .unwrap_or_default();
            if frames == 0 || mel.is_empty() {
                let _ = tx.send(AppEvent::ClapAnalysisFinished { play_seq, track_id });
                return;
            }

            match owner.infer_clap_audio_blocking(mel, frames).await {
                Ok(clap) => {
                    let db_save = cache_db;
                    let tid_save = track_id.clone();
                    let _ = tokio::task::spawn_blocking(move || {
                        let fp16 =
                            sonata_core::discovery::profile::encode_embedding_fp16(&clap.embedding);
                        let anchors_json = serde_json::to_string(&clap.top_anchors)
                            .unwrap_or_else(|_| "[]".to_string());
                        let _ = db_save.upsert_clap_embedding(
                            &tid_save,
                            &canonical_key,
                            clap.model_version,
                            &fp16,
                            &anchors_json,
                        );
                    })
                    .await;
                }
                Err(err) => {
                    tracing::debug!(
                        client = "tui",
                        track_id = %track_id,
                        error = %err,
                        "standalone CLAP inference skipped"
                    );
                }
            }
            let _ = tx.send(AppEvent::ClapAnalysisFinished { play_seq, track_id });
        });
    }

    pub(crate) fn refresh_lyrics_transforms(&mut self) {
        let Some(track_id) = self.playback.current_track().map(|t| t.id.clone()) else {
            return;
        };
        let translate_lang = (self.config.lyrics_translate && self.translated_lyrics.is_none())
            .then(|| self.config.language.code().to_string());
        let run_romanize = self.config.lyrics_romanize && self.romanized_lyrics.is_none();
        let tx_t = self.tx.clone();
        let tx_r = self.tx.clone();
        self.media_loader.spawn_lyrics_transforms(
            self.play_seq,
            track_id,
            &self.lyrics,
            &self.http,
            &self.paths,
            translate_lang,
            run_romanize,
            move |play_seq, track_id, target_lang, lines| {
                let _ = tx_t.send(AppEvent::LyricsTranslated {
                    play_seq,
                    track_id,
                    target_lang,
                    lines,
                });
            },
            move |play_seq, track_id, lines| {
                let _ = tx_r.send(AppEvent::LyricsRomanized {
                    play_seq,
                    track_id,
                    lines,
                });
            },
        );
    }

    pub(crate) fn toggle_hifi_substitution(&mut self) {
        self.config.hifi_substitution = !self.config.hifi_substitution;
        self.save_config_async();
        self.enqueue_session_cmd(SessionCommand::UpdatePolicy {
            policy: self.session_policy(),
            trigger_upgrade: self.config.hifi_substitution,
        });
        let i18n = sonata_runtime::i18n::strings(self.config.language);
        self.status_line = format!(
            "{}: {}",
            i18n.hifi_upgrade,
            if self.config.hifi_substitution {
                i18n.enabled
            } else {
                i18n.disabled
            }
        );
    }

    fn start_cover_enrichment(&mut self) {
        let Some(track) = self.playback.current_track().cloned() else {
            return;
        };
        let tx = self.tx.clone();
        self.media_loader.spawn_cover_enrichment(
            self.play_seq,
            &track,
            self.config.personal_only_mode,
            &self.http,
            self.cache_db.clone(),
            &self.paths,
            self.config.cache_limit_bytes(),
            move |payload| {
                let _ = tx.send(AppEvent::ArtworkEnhanced {
                    play_seq: payload.play_seq,
                    track_id: payload.track_id,
                    url: payload.url,
                    image: payload.image,
                    png_bytes: payload.png_bytes,
                    art_path: payload.art_path,
                });
            },
        );
    }

    fn start_client_media_for_track(&mut self, play_seq: u64, track: Track) {
        self.media_loader.restart_for_track();
        self.clear_kitty_images();
        self.reload_lyrics_offset_for_track_id(Some(&track.id));
        self.lyrics = LyricsState::Loading;
        self.lyrics_providers.clear();
        self.active_lyrics_provider_id = None;
        self.lyrics_manual_scroll_until = None;
        self.translated_lyrics = None;
        self.romanized_lyrics = None;
        self.lyrics_scroll_init = false;
        self.lyrics_scroll_target = 0.0;
        self.lyrics_scroll_vel = 0.0;
        self.lyrics_prev_active = None;
        self.lyrics_cur_active = None;
        self.album_art = None;
        self.album_art_image = None;
        self.album_art_dims = None;
        self.resolved_art_path = None;
        self.kitty_art_png = None;
        self.anim_art_frames.clear();
        self.kitty_motion_uploaded_frames.clear();
        self.motion_cover_path = None;
        self.anim_art_idx = 0;
        self.last_anim_step = Instant::now();
        self.album_art_track_id = Some(track.id.clone());

        let lyrics_tx = self.tx.clone();
        self.media_loader.spawn_lyrics_fetch(
            play_seq,
            track.clone(),
            self.http.clone(),
            &self.catalog,
            self.cache_db.clone(),
            self.paths.clone(),
            self.config.cache_limit_bytes(),
            self.resolver.extension_manager(),
            self.config.lyrics_provider_order.clone(),
            move |play_seq, track_id, lyrics, providers| {
                let _ = lyrics_tx.send(AppEvent::LyricsReady {
                    play_seq,
                    track_id,
                    lyrics,
                    providers,
                });
            },
        );

        if let Some(url) = track.thumbnail_url.clone() {
            let url = media::upscale_artwork_url(&url);
            let art_tx = self.tx.clone();
            let art_http = self.http.clone();
            let art_paths = self.paths.clone();
            let art_limit = self.config.cache_limit_bytes();
            let track_id = track.id.clone();
            self.media_loader.spawn(async move {
                if let Some((img, png_bytes)) =
                    media::fetch_and_decode_art(&art_http, &url, &art_paths, art_limit).await
                {
                    let art_path =
                        TrackMediaLoader::resolve_cached_art_path_async(&url, &art_paths).await;
                    let _ = art_tx.send(AppEvent::ArtworkReady {
                        play_seq,
                        track_id,
                        url,
                        image: img,
                        png_bytes,
                        art_path,
                    });
                } else if let Some(art_path) =
                    TrackMediaLoader::resolve_cached_art_path_async(&url, &art_paths).await
                {
                    let _ = art_tx.send(AppEvent::ArtPathReady {
                        play_seq,
                        track_id,
                        art_path,
                    });
                }
            });
        }
        self.start_cover_enrichment();
        self.spawn_motion_cover_for_track(play_seq, track);
    }

    pub(crate) fn start_motion_cover_for_current_track(&mut self) {
        if let Some(track) = self.playback.current_track().cloned() {
            let play_seq = self.play_seq;
            self.spawn_motion_cover_for_track(play_seq, track);
        }
    }

    fn spawn_motion_cover_for_track(&mut self, play_seq: u64, track: Track) {
        let anim_tx = self.tx.clone();
        let missing_tx = self.tx.clone();
        let picker = self.picker.clone();
        let protocol = picker.protocol_type();
        let need_kitty_png = protocol == ProtocolType::Kitty;
        let target_rect = self.last_art_rect;
        let font_size = picker.font_size();
        let computed_px = target_rect.map(|rect| {
            let fw = u32::from(font_size.width.max(1));
            let fh = u32::from(font_size.height.max(1));
            (u32::from(rect.width) * fw).max(u32::from(rect.height) * fh)
        });
        let (max_dim, target_fps, max_frames) = match protocol {
            ProtocolType::Kitty => (
                computed_px.map_or(512, |px| px.clamp(480, 640)),
                24.0,
                144.min(crate::ui::kitty::MAX_KITTY_MOTION_FRAMES),
            ),
            ProtocolType::Sixel | ProtocolType::Iterm2 => {
                (computed_px.map_or(512, |px| px.clamp(480, 640)), 15.0, 60)
            }
            ProtocolType::Halfblocks => {
                (computed_px.map_or(256, |px| px.clamp(256, 384)), 12.0, 48)
            }
        };
        let http = self.http.clone();
        let paths = self.paths.clone();
        self.media_loader.spawn_motion_cover_decoded(
            play_seq,
            &track,
            self.config.personal_only_mode,
            true,
            false,
            true,
            !self.anim_art_frames.is_empty(),
            &http,
            &paths,
            max_dim,
            target_fps,
            max_frames,
            move |play_seq, track_id, motion_path, motion| {
                tokio::spawn(async move {
                    let fps = motion.fps;
                    let frames = tokio::task::spawn_blocking(move || {
                        use base64::Engine as _;
                        use image::codecs::png::{
                            CompressionType, FilterType as PngFilterType, PngEncoder,
                        };
                        use image::ImageEncoder as _;

                        if need_kitty_png {
                            let frame_count = motion.frames_rgba.len();
                            if frame_count == 0 {
                                return Vec::new();
                            }
                            let worker_count = std::thread::available_parallelism()
                                .map(|n| n.get())
                                .unwrap_or(4)
                                .clamp(1, 8)
                                .min(frame_count);
                            let w = motion.width;
                            let h = motion.height;
                            let rgb_len = (w as usize) * (h as usize) * 3;
                            let mut slots: Vec<
                                Option<(
                                    Option<ratatui_image::protocol::StatefulProtocol>,
                                    Vec<u8>,
                                )>,
                            > = (0..frame_count).map(|_| None).collect();
                            let chunk_size = frame_count.div_ceil(worker_count);
                            let frames_ref = &motion.frames_rgba;
                            std::thread::scope(|scope| {
                                for (chunk_idx, slot_chunk) in
                                    slots.chunks_mut(chunk_size).enumerate()
                                {
                                    let start = chunk_idx * chunk_size;
                                    let frame_slice = &frames_ref[start..start + slot_chunk.len()];
                                    scope.spawn(move || {
                                        let mut rgb_buf = vec![0u8; rgb_len];
                                        let mut png_buf = Vec::new();
                                        for (rgba, slot) in
                                            frame_slice.iter().zip(slot_chunk.iter_mut())
                                        {
                                            for (src, dst) in rgba
                                                .as_chunks::<4>()
                                                .0
                                                .iter()
                                                .zip(rgb_buf.as_chunks_mut::<3>().0.iter_mut())
                                            {
                                                dst.copy_from_slice(&src[..3]);
                                            }
                                            png_buf.clear();
                                            let encoder = PngEncoder::new_with_quality(
                                                &mut png_buf,
                                                CompressionType::Fast,
                                                PngFilterType::Sub,
                                            );
                                            if encoder
                                                .write_image(
                                                    &rgb_buf,
                                                    w,
                                                    h,
                                                    image::ExtendedColorType::Rgb8,
                                                )
                                                .is_ok()
                                            {
                                                let b64 = base64::engine::general_purpose::STANDARD
                                                    .encode(&png_buf)
                                                    .into_bytes();
                                                *slot = Some((None, b64));
                                            }
                                        }
                                    });
                                }
                            });
                            slots.into_iter().flatten().collect()
                        } else {
                            use ratatui_image::{FilterType, Resize, ResizeEncodeRender as _};

                            let resize = Resize::Fit(Some(FilterType::Lanczos3));
                            let mut decoded = Vec::with_capacity(motion.frames_rgba.len());
                            for rgba in motion.frames_rgba {
                                let Some(img_buf) =
                                    image::RgbaImage::from_raw(motion.width, motion.height, rgba)
                                else {
                                    continue;
                                };
                                let dyn_img = image::DynamicImage::ImageRgba8(img_buf);
                                let mut proto = picker.new_resize_protocol(dyn_img);
                                if let Some(rect) = target_rect {
                                    if rect.width > 0 && rect.height > 0 {
                                        proto.resize_encode(&resize, rect.into());
                                    }
                                }
                                decoded.push((Some(proto), Vec::new()));
                            }
                            decoded
                        }
                    })
                    .await
                    .unwrap_or_default();
                    if !frames.is_empty() {
                        let _ = anim_tx.send(AppEvent::AnimatedArtworkReady {
                            play_seq,
                            track_id,
                            fps,
                            motion_path,
                            frames,
                        });
                    }
                });
            },
            move |play_seq, track_id| {
                let _ = missing_tx.send(AppEvent::AnimatedArtworkMissing { play_seq, track_id });
            },
        );
    }

    pub(crate) fn play_selected_track(&mut self) {
        let Some(selected) = self.track_table_state.selected() else {
            return;
        };
        if self.visible_tracks.is_empty() || selected >= self.visible_tracks.len() {
            return;
        }
        if self.config.personal_only_mode {
            let track = &self.visible_tracks[selected];
            let is_downloaded = self.downloaded_track_ids.contains(&track.id);
            if !super::can_play_tui_track(track, true, is_downloaded) {
                let s = sonata_runtime::i18n::strings(self.config.language);
                self.status_line = s.personal_only_streaming_disabled.to_string();
                return;
            }
            let filtered: Vec<Track> = self
                .visible_tracks
                .iter()
                .filter(|t| {
                    super::can_play_tui_track(t, true, self.downloaded_track_ids.contains(&t.id))
                })
                .cloned()
                .collect();
            let start_index = filtered.iter().position(|t| t.id == track.id).unwrap_or(0);
            self.enqueue_session_cmd(SessionCommand::PlayQueue {
                tracks: filtered,
                start_index,
                push_history: false,
            });
            return;
        }
        self.enqueue_session_cmd(SessionCommand::PlayQueue {
            tracks: self.visible_tracks.clone(),
            start_index: selected,
            push_history: false,
        });
    }

    /// Refreshes terminal font metrics and invalidates cached Kitty placement dimensions and
    /// lyric wrapping after a terminal resize without re-uploading PNG artwork data.
    pub(crate) fn handle_terminal_resize(&mut self) {
        if let Some((fw, fh)) = crate::ui::kitty::query_tty_font_size() {
            let cur = self.picker.font_size();
            if cur.width != fw || cur.height != fh {
                let proto = self.picker.protocol_type();
                self.picker = crate::picker_from_font_size((fw, fh));
                self.picker.set_protocol_type(proto);
                if let Some(img) = self.album_art_image.clone() {
                    self.album_art = Some(self.picker.new_resize_protocol(img));
                }
            }
        }
        if let Some((_, rect)) = self.kitty_drawn_track.as_mut() {
            *rect = ratatui::layout::Rect::default();
        }
        for slot in &mut self.kitty_motion_uploaded_frames {
            if slot.is_some() {
                *slot = Some(ratatui::layout::Rect::default());
            }
        }
        self.lyrics_layout_cache = None;
    }

    pub(crate) fn clear_kitty_images(&mut self) {
        if self.picker.protocol_type() == ProtocolType::Kitty {
            let stdout = std::io::stdout();
            let mut out = std::io::BufWriter::with_capacity(256 * 1024, stdout.lock());
            let count = self
                .kitty_motion_count
                .max(self.kitty_motion_uploaded_frames.len());
            let _ = crate::ui::kitty::write_delete_sonata_images(&mut out, count);
            let _ = out.flush();
            self.kitty_drawn_track = None;
            self.kitty_motion_uploaded_track = None;
            self.kitty_motion_uploaded_frames.clear();
            self.kitty_motion_count = 0;
        }
    }

    /// Pre-uploads up to `max_frames` pending Kitty motion cover frames outside `draw_frame()`
    /// in a single buffered stdout lock so playback never stalls on PNG uploads.
    pub(crate) fn pump_kitty_motion_uploads(&mut self, max_frames: usize) {
        if max_frames == 0
            || self.picker.protocol_type() != ProtocolType::Kitty
            || !self.has_active_animated_artwork()
        {
            return;
        }
        let Some(rect) = self.last_art_rect else {
            return;
        };
        if rect.width == 0 || rect.height == 0 {
            return;
        }
        let Some(track_id) = self.album_art_track_id.clone() else {
            return;
        };
        let count = self
            .anim_art_frames
            .len()
            .min(crate::ui::kitty::MAX_KITTY_MOTION_FRAMES);
        if self.kitty_motion_uploaded_track.as_deref() != Some(track_id.as_str())
            || self.kitty_motion_uploaded_frames.len() != count
        {
            self.kitty_motion_uploaded_frames = vec![None; count];
            self.kitty_motion_uploaded_track = Some(track_id);
            self.kitty_motion_count = count;
        }
        let start = self.anim_art_idx % count;
        let mut to_upload = Vec::with_capacity(max_frames.min(count));
        for offset in 0..count {
            let idx = (start + offset) % count;
            if self.kitty_motion_uploaded_frames[idx].is_none()
                && !self.anim_art_frames[idx].1.is_empty()
            {
                to_upload.push(idx);
                if to_upload.len() >= max_frames {
                    break;
                }
            }
        }
        if to_upload.is_empty() {
            return;
        }
        let stdout = std::io::stdout();
        let mut out = std::io::BufWriter::with_capacity(256 * 1024, stdout.lock());
        for idx in to_upload {
            let image_id = crate::ui::kitty::KITTY_MOTION_BASE_ID + (idx as u8);
            let b64 = &self.anim_art_frames[idx].1;
            let _ = crate::ui::kitty::write_upload_virtual_b64(&mut out, image_id, b64, rect);
            self.kitty_motion_uploaded_frames[idx] = Some(rect);
        }
        let _ = out.flush();
    }

    /// Ensures the active static or motion cover frame is uploaded as a Kitty virtual placement
    /// (`U=1`) matching `rect` and returns its 256-color image ID for `ratatui` placeholder cells.
    pub(crate) fn prepare_kitty_artwork_id(&mut self, rect: ratatui::layout::Rect) -> Option<u8> {
        if self.picker.protocol_type() != ProtocolType::Kitty || rect.width == 0 || rect.height == 0
        {
            return None;
        }
        let track_id = self.album_art_track_id.clone()?;

        if self.has_active_animated_artwork() {
            let count = self
                .anim_art_frames
                .len()
                .min(crate::ui::kitty::MAX_KITTY_MOTION_FRAMES);
            let idx = self.anim_art_idx % count;
            let image_id = crate::ui::kitty::KITTY_MOTION_BASE_ID + (idx as u8);
            if self.kitty_motion_uploaded_track.as_deref() != Some(track_id.as_str())
                || self.kitty_motion_uploaded_frames.len() != count
            {
                self.kitty_motion_uploaded_frames = vec![None; count];
                self.kitty_motion_uploaded_track = Some(track_id);
                self.kitty_motion_count = count;
            }
            match self.kitty_motion_uploaded_frames[idx] {
                Some(uploaded_rect)
                    if uploaded_rect.width == rect.width && uploaded_rect.height == rect.height =>
                {
                    return Some(image_id);
                }
                Some(_) => {
                    let stdout = std::io::stdout();
                    let mut out = std::io::BufWriter::with_capacity(256 * 1024, stdout.lock());
                    let _ =
                        crate::ui::kitty::write_update_virtual_placement(&mut out, image_id, rect);
                    let _ = out.flush();
                    self.kitty_motion_uploaded_frames[idx] = Some(rect);
                    return Some(image_id);
                }
                None => {
                    let b64 = &self.anim_art_frames[idx].1;
                    if b64.is_empty() {
                        return None;
                    }
                    let stdout = std::io::stdout();
                    let mut out = std::io::BufWriter::with_capacity(256 * 1024, stdout.lock());
                    let _ =
                        crate::ui::kitty::write_upload_virtual_b64(&mut out, image_id, b64, rect);
                    let _ = out.flush();
                    self.kitty_motion_uploaded_frames[idx] = Some(rect);
                    return Some(image_id);
                }
            }
        }

        let png = self.kitty_art_png.as_ref()?;
        let static_id = crate::ui::kitty::KITTY_STATIC_IMAGE_ID;
        match &self.kitty_drawn_track {
            Some((drawn_track, drawn_rect))
                if drawn_track == &track_id
                    && drawn_rect.width == rect.width
                    && drawn_rect.height == rect.height =>
            {
                return Some(static_id);
            }
            Some((drawn_track, _)) if drawn_track == &track_id => {
                let stdout = std::io::stdout();
                let mut out = std::io::BufWriter::with_capacity(256 * 1024, stdout.lock());
                let _ = crate::ui::kitty::write_update_virtual_placement(&mut out, static_id, rect);
                let _ = out.flush();
                self.kitty_drawn_track = Some((track_id, rect));
                return Some(static_id);
            }
            _ => {}
        }

        let stdout = std::io::stdout();
        let mut out = std::io::BufWriter::with_capacity(256 * 1024, stdout.lock());
        let _ = crate::ui::kitty::write_upload_virtual_png(&mut out, static_id, png, rect);
        let _ = out.flush();
        self.kitty_drawn_track = Some((track_id, rect));
        Some(static_id)
    }

    pub(crate) fn select_lyrics_provider(&mut self, provider_id: &str) {
        let Some(found) = self
            .lyrics_providers
            .iter()
            .find(|p| p.provider_id.eq_ignore_ascii_case(provider_id))
            .cloned()
        else {
            return;
        };
        self.active_lyrics_provider_id = Some(found.provider_id.clone());
        self.lyrics = lyrics_provider_result_to_state(&found);
        self.reset_lyrics_display_and_refresh_transforms();
        let s = sonata_runtime::i18n::strings(self.config.language);
        self.status_line = format!("{}: {}", s.lyrics_source, found.provider_name);
    }

    pub(crate) fn move_lyrics_provider_priority(&mut self, idx: usize, delta: isize) -> usize {
        if self.lyrics_providers.is_empty() || idx >= self.lyrics_providers.len() {
            return 0;
        }
        let target = idx as isize + delta;
        if target < 0 || (target as usize) >= self.lyrics_providers.len() {
            return idx;
        }
        let target = target as usize;
        let moved_id = self.lyrics_providers[idx].provider_id.clone();
        let mut order = self.config.lyrics_provider_order.clone();
        for p in &self.lyrics_providers {
            if !order
                .iter()
                .any(|id| id.eq_ignore_ascii_case(&p.provider_id))
            {
                order.push(p.provider_id.clone());
            }
        }
        if let Some(pos) = order
            .iter()
            .position(|id| id.eq_ignore_ascii_case(&moved_id))
        {
            let new_pos =
                (pos as isize + delta).clamp(0, order.len().saturating_sub(1) as isize) as usize;
            order.swap(pos, new_pos);
        }
        self.config.lyrics_provider_order =
            sonata_runtime::config::sanitize_lyrics_provider_order(order);
        self.save_config_async();
        let existing = std::mem::take(&mut self.lyrics_providers);
        self.lyrics_providers =
            order_lyrics_provider_results(existing, &self.config.lyrics_provider_order);
        target
    }

    pub(crate) fn manual_scroll_lyrics(&mut self, delta_rows: f32) {
        if !matches!(self.lyrics, LyricsState::Synced(_)) {
            return;
        }
        self.lyrics_scroll_init = true;
        self.lyrics_scroll_row = (self.lyrics_scroll_row + delta_rows).max(-8.0);
        self.lyrics_scroll_target = self.lyrics_scroll_row;
        self.lyrics_scroll_vel = 0.0;
        self.lyrics_manual_scroll_until = Some(Instant::now() + Duration::from_secs(5));
    }

    pub(crate) fn check_lyrics_auto_realign(&mut self) -> bool {
        if let Some(until) = self.lyrics_manual_scroll_until {
            if Instant::now() >= until {
                self.lyrics_manual_scroll_until = None;
                self.lyrics_scroll_vel = 0.0;
                return true;
            }
        }
        false
    }

    pub(crate) fn play_next_track(&mut self) {
        self.enqueue_session_cmd(SessionCommand::Next);
    }

    pub(crate) fn play_prev_track(&mut self) {
        self.enqueue_session_cmd(SessionCommand::Previous {
            restart_if_after_secs: None,
        });
    }

    pub(crate) fn toggle_pause(&mut self) {
        self.enqueue_session_cmd(SessionCommand::TogglePause);
    }

    pub(crate) fn toggle_mute(&mut self) {
        self.muted = !self.muted;
        self.enqueue_session_cmd(SessionCommand::ToggleMute);
    }

    pub(crate) fn set_volume(&mut self, vol: u8, save_now: bool) {
        let next = vol.min(100);
        if self.playback.volume == next {
            return;
        }
        self.playback.volume = next;
        self.config.volume = next;
        if save_now {
            self.config_dirty = false;
            self.save_config_async();
        } else {
            self.config_dirty = true;
        }
        self.enqueue_session_cmd(SessionCommand::SetVolume(next));
    }

    pub(crate) fn adjust_volume(&mut self, delta: i8) {
        let next = (self.playback.volume as i16 + delta as i16).clamp(0, 100) as u8;
        self.set_volume(next, true);
    }

    pub(crate) fn interpolated_position(&self) -> f64 {
        let progress = self.session.progress();
        if progress.generation.value() == self.play_seq && progress.generation.value() > 0 {
            progress.interpolated_position()
        } else {
            self.playback.position_secs
        }
    }

    pub(crate) fn toggle_shuffle(&mut self) {
        self.playback.shuffle = !self.playback.shuffle;
        self.config.shuffle = self.playback.shuffle;
        self.save_config_async();
        self.enqueue_session_cmd(SessionCommand::SetShuffle(self.playback.shuffle));
        let s = sonata_runtime::i18n::strings(self.config.language);
        self.status_line = format!(
            "{}: {}",
            s.shuffle,
            if self.playback.shuffle {
                s.on_label
            } else {
                s.off
            }
        );
    }

    pub(crate) fn cycle_repeat(&mut self) {
        self.playback.repeat = self.playback.repeat.next();
        self.config.repeat_mode = self.playback.repeat;
        self.save_config_async();
        self.enqueue_session_cmd(SessionCommand::SetRepeat(self.playback.repeat));
        let s = sonata_runtime::i18n::strings(self.config.language);
        self.status_line = format!(
            "{}: {}",
            s.repeat,
            sonata_runtime::i18n::repeat_mode_label(self.config.language, self.playback.repeat)
        );
    }

    pub(crate) fn toggle_autoplay(&mut self) {
        self.config.autoplay = !self.config.autoplay;
        self.save_config_async();
        let s = sonata_runtime::i18n::strings(self.config.language);
        self.status_line = if self.config.autoplay {
            s.autoplay_on
        } else {
            s.autoplay_off
        }
        .to_string();
    }

    pub(crate) fn seek(&mut self, secs: f64) {
        self.enqueue_session_cmd(SessionCommand::SeekRelative(secs));
    }

    pub(crate) fn seek_to(&mut self, secs: f64) {
        self.enqueue_session_cmd(SessionCommand::SeekAbsolute(secs));
    }

    pub(crate) fn export_now_playing(&mut self) {
        let cur_pos = self.interpolated_position().max(0.0);
        let lyric_pos = sonata_core::cache::apply_lyric_offset_secs(cur_pos, self.lyrics_offset_ms);
        let ambient_rgb = match self.base_theme.accent {
            crate::theme::RgbColor::Rgb(r, g, b) => Some((r, g, b)),
            _ => None,
        };
        let audio_telemetry = self.now_playing_audio_telemetry();
        let outcome = self
            .listen_telemetry
            .export_now_playing(NowPlayingExportRequest {
                track: self.playback.current_track(),
                loading_track: self.playback.loading_track,
                paused: self.playback.paused,
                quality: &self.playback.stream_badge,
                position_secs: cur_pos,
                duration_secs: self.playback.duration_secs,
                lyrics: &self.lyrics,
                lyric_position_secs: lyric_pos,
                translated_lyrics: self.translated_lyrics.as_deref(),
                romanized_lyrics: self.romanized_lyrics.as_deref(),
                lyrics_offset_ms: self.lyrics_offset_ms,
                art_path: self.resolved_art_path.as_deref(),
                motion_cover_path: self.motion_cover_path.as_deref(),
                ambient_rgb,
                audio_telemetry: Some(audio_telemetry),
            });
        if outcome.now_playing_written {
            let cached_art = self
                .listen_telemetry
                .last_exported_state()
                .and_then(|fp| fp.art_path.as_deref())
                .map(std::path::PathBuf::from);
            self.sync_mpris(cached_art);
        }
    }

    pub(crate) fn sync_mpris(&self, art_path_override: Option<std::path::PathBuf>) {
        let track = self.playback.current_track().cloned();
        let art_path = art_path_override.or_else(|| self.resolved_art_path.clone());
        let snap = crate::mpris::TuiMprisSnapshot {
            track,
            art_path,
            motion_cover_path: self.motion_cover_path.clone(),
            position_secs: self.interpolated_position(),
            duration_secs: self.playback.duration_secs,
            paused: self.playback.paused,
            muted: self.muted || self.playback.volume == 0,
            volume: self.playback.volume,
            shuffle: self.playback.shuffle,
            repeat: self.playback.repeat,
            queue_len: self.playback.queue.len(),
            current_index: self.playback.current_index,
        };
        let _ = self
            .mpris_tx
            .send(crate::mpris::MprisUpdate::Sync(Box::new(snap)));
    }

    pub(crate) fn clear_now_playing(&self) {
        media::clear_now_playing();
    }

    pub(crate) fn sync_discord_rpc(&self) {
        self.listen_telemetry.sync_discord_rpc(
            &self.discord_rpc,
            &self.config,
            self.playback.current_track(),
            self.playback.paused,
            self.playback.loading_track,
            self.interpolated_position(),
            Some(self.playback.duration_secs),
            self.playback_speed,
        );
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use sonata_core::providers::ProviderSource;
    use sonata_runtime::config::{AppConfig, EqPreset, EQ_BAND_COUNT};

    #[test]
    fn measured_audio_badge_preserves_source_context_tags() {
        assert_eq!(
            merge_measured_audio_badge("FLAC · Cached", "FLAC · 880 kbps · 16-bit/44.1kHz"),
            "FLAC · 880 kbps · 16-bit/44.1kHz · Cached"
        );
        assert_eq!(
            merge_measured_audio_badge("AAC 320kbps · JioSaavn", "AAC · 320 kbps"),
            "AAC · 320 kbps · JioSaavn"
        );
        assert_eq!(
            merge_measured_audio_badge("OPUS 160kbps · HQ", "OPUS · 158 kbps"),
            "OPUS · 158 kbps"
        );
        assert_eq!(
            merge_measured_audio_badge(
                "FLAC · Jellyfin · Cached",
                "FLAC · 2450 kbps · 24-bit/96kHz"
            ),
            "FLAC · 2450 kbps · 24-bit/96kHz · Jellyfin · Cached"
        );
    }

    #[test]
    fn playback_speed_and_sleep_presets_cycle_cleanly() {
        assert_eq!(step_speed_preset(1.0, true), 1.25);
        assert_eq!(step_speed_preset(2.0, true), 0.75);
        assert_eq!(step_speed_preset(0.75, false), 2.0);
        assert_eq!(next_sleep_preset(None, true), Some(900));
        assert_eq!(next_sleep_preset(Some(900), true), Some(1800));
        assert_eq!(next_sleep_preset(Some(3600), true), None);
        assert_eq!(next_sleep_preset(None, false), Some(3600));
        assert_eq!(format_sleep_countdown(905), "15:05");
        assert_eq!(format_sleep_countdown(3661), "1:01:01");
    }

    #[tokio::test]
    async fn equalizer_and_normalization_helpers_update_state_and_enqueue_commands() {
        let (mut app, _srx, _arx) = App::new_for_test(AppConfig::default());
        app.pending_session_cmds.clear();

        assert!(app.is_bit_transparent_dsp());
        app.toggle_equalizer();
        assert!(app.config.eq_enabled);
        // Enabled flat EQ is still bit-transparent.
        assert!(app.is_bit_transparent_dsp());

        app.adjust_eq_band(0, 2.5);
        assert!(!app.is_bit_transparent_dsp());
        assert!(app.config_dirty);
        assert!(matches!(
            app.pending_session_cmds.back(),
            Some(SessionCommand::SetEqualizer {
                enabled: true,
                bands_db,
            }) if (bands_db[0] - 2.5).abs() < 1e-4
        ));

        app.reset_eq_flat();
        assert_eq!(app.config.eq_bands_db, [0.0; EQ_BAND_COUNT]);
        assert!(!app.config_dirty);
        assert!(app.is_bit_transparent_dsp());

        app.step_normalization_mode(true);
        assert_eq!(
            app.config.normalization_mode,
            sonata_runtime::config::NormalizationMode::ReplayGainTrack
        );
        assert!(!app.is_bit_transparent_dsp());
        assert!(matches!(
            app.pending_session_cmds.back(),
            Some(SessionCommand::SetNormalizationMode(
                sonata_runtime::config::NormalizationMode::ReplayGainTrack
            ))
        ));
    }

    #[tokio::test]
    async fn audio_device_exclusive_fallback_and_now_playing_telemetry() {
        use sonata_core::lyrics::LyricsState;
        use sonata_runtime::player::{AudioOutputDevice, AudioPipelineTelemetry};

        let (mut app, _srx, _arx) = App::new_for_test(AppConfig::default());
        app.pending_session_cmds.clear();
        app.audio_devices = vec![
            AudioOutputDevice::new("auto", "Autoselect device"),
            AudioOutputDevice::new("pipewire/alsa_output.pci", "PipeWire Built-in Audio"),
            AudioOutputDevice::new("alsa/hw:CARD=DAC,DEV=0", "USB Audio DAC"),
        ];

        // Forward cycling: auto -> pipewire -> alsa -> auto
        app.step_audio_device(true);
        assert_eq!(app.config.audio_device, "pipewire/alsa_output.pci");
        assert!(!app.audio_pipeline.exclusive_supported);
        assert!(matches!(
            app.pending_session_cmds.back(),
            Some(SessionCommand::SetAudioDevice(dev)) if dev == "pipewire/alsa_output.pci"
        ));

        app.step_audio_device(true);
        assert_eq!(app.config.audio_device, "alsa/hw:CARD=DAC,DEV=0");
        assert!(app.audio_pipeline.exclusive_supported);

        // Backward cycling: alsa -> pipewire
        app.step_audio_device(false);
        assert_eq!(app.config.audio_device, "pipewire/alsa_output.pci");

        // Exclusive toggle on PipeWire surfaces unsupported notice in status_line.
        app.toggle_audio_exclusive();
        assert!(app.config.audio_exclusive);
        assert!(matches!(
            app.pending_session_cmds.back(),
            Some(SessionCommand::SetAudioExclusive(true))
        ));
        let s = sonata_runtime::i18n::strings(app.config.language);
        assert!(app.status_line.contains(s.exclusive_unsupported_notice));

        // Refresh enqueues RefreshAudioDevices.
        app.refresh_audio_devices();
        assert!(matches!(
            app.pending_session_cmds.back(),
            Some(SessionCommand::RefreshAudioDevices)
        ));

        // Unplugged device fallback surfaces localized fallback notice without mutating config.
        app.config.audio_device = "alsa/hw:CARD=DAC,DEV=0".to_string();
        app.handle_session_event(SessionEvent::AudioDevicesUpdated {
            devices: app.audio_devices[..2].to_vec(),
            active_device: "auto".to_string(),
            fallback_active: true,
        });
        assert_eq!(app.config.audio_device, "alsa/hw:CARD=DAC,DEV=0");
        assert!(app.audio_pipeline.device_fallback_active);
        assert_eq!(app.status_line, s.output_device_fallback_notice);

        // NowPlayingAudioTelemetry reflects active pipeline + DSP state.
        app.handle_session_event(SessionEvent::AudioPipelineUpdated(AudioPipelineTelemetry {
            source_label: "Jellyfin".to_string(),
            delivery: "stream".to_string(),
            codec: Some("FLAC".to_string()),
            bitrate_kbps: Some(920),
            input_sample_rate_hz: Some(44100),
            input_bit_depth: Some(16),
            input_channels: Some(2),
            output_sample_rate_hz: Some(48000),
            output_bit_depth: Some(24),
            output_channels: Some(2),
            resampled: true,
            current_ao: Some("pipewire".to_string()),
            configured_device: "alsa/hw:CARD=DAC,DEV=0".to_string(),
            active_device: "auto".to_string(),
            device_fallback_active: true,
            audio_exclusive: true,
            exclusive_supported: false,
            ..Default::default()
        }));
        let audio = app.now_playing_audio_telemetry();
        assert_eq!(audio.audio_device, "auto");
        assert_eq!(audio.current_ao.as_deref(), Some("pipewire"));
        assert!(audio.audio_exclusive);
        assert!(audio.bit_transparent_dsp);
        assert_eq!(audio.input_sample_rate_hz, Some(44100));
        assert_eq!(audio.output_sample_rate_hz, Some(48000));
        assert!(audio.resampled);

        let exported = media::NowPlayingExport::build(media::NowPlayingInput {
            client: "tui",
            status: "Playing",
            track: None,
            quality: "FLAC",
            position_secs: 1.0,
            duration_secs: 100.0,
            lyrics: &LyricsState::Idle,
            lyric_position_secs: 1.0,
            translated_lyrics: None,
            romanized_lyrics: None,
            art_path: None,
            art_url: None,
            motion_art_path: None,
            motion_art_url: None,
            ambient_rgb: None,
        })
        .with_audio(Some(audio));
        let json = serde_json::to_value(&exported).expect("serialize export");
        assert_eq!(json["audio"]["audio_device"], "auto");
        assert_eq!(json["audio"]["resampled"], true);
    }

    #[tokio::test]
    async fn custom_eq_presets_save_cycle_and_delete_behavior() {
        let (mut app, _srx, _arx) = App::new_for_test(AppConfig::default());
        app.pending_session_cmds.clear();
        let s = sonata_runtime::i18n::strings(app.config.language);

        // Adjust curve and reject invalid/reserved names.
        app.adjust_eq_band(0, 3.0);
        app.adjust_eq_band(4, -1.5);
        assert!(!app.save_custom_eq_preset("   "));
        assert_eq!(app.status_line, s.eq_preset_invalid_name);
        assert!(!app.save_custom_eq_preset("Flat"));
        assert_eq!(app.status_line, s.eq_preset_invalid_name);
        assert!(!app.save_custom_eq_preset("custom"));
        assert_eq!(app.status_line, s.eq_preset_invalid_name);
        assert!(app.config.custom_eq_presets.is_empty());

        // Save valid custom preset.
        assert!(app.save_custom_eq_preset("  Warm Studio  "));
        assert_eq!(app.config.custom_eq_presets.len(), 1);
        assert_eq!(app.config.custom_eq_presets[0].name, "Warm Studio");
        assert_eq!(
            app.config.custom_eq_presets[0].bands_db,
            [3.0, 0.0, 0.0, 0.0, -1.5, 0.0, 0.0, 0.0, 0.0, 0.0]
        );
        assert!(app.status_line.contains(s.eq_preset_saved));
        assert_eq!(app.current_eq_preset_label(), "Warm Studio");

        // Cycle forward from custom wraps to Flat, backward wraps back to Warm Studio.
        app.cycle_eq_preset(true);
        assert_eq!(app.config.eq_bands_db, EqPreset::Flat.bands_db().unwrap());
        app.cycle_eq_preset(false);
        assert_eq!(
            app.config.eq_bands_db,
            [3.0, 0.0, 0.0, 0.0, -1.5, 0.0, 0.0, 0.0, 0.0, 0.0]
        );
        assert_eq!(app.current_eq_preset_label(), "Warm Studio");

        // Built-in presets cannot be deleted.
        app.cycle_eq_preset(true);
        assert!(!app.delete_selected_custom_eq_preset());
        assert_eq!(app.status_line, s.eq_preset_delete_builtin_err);
        assert_eq!(app.config.custom_eq_presets.len(), 1);

        // Selected custom preset deletes cleanly.
        app.cycle_eq_preset(false);
        assert!(app.delete_selected_custom_eq_preset());
        assert!(app.config.custom_eq_presets.is_empty());
        assert!(app.status_line.contains(s.eq_preset_deleted));
    }

    #[tokio::test]
    async fn per_device_auto_eq_applies_on_switch_and_deduplicates_same_device() {
        use sonata_runtime::player::{AudioOutputDevice, AudioPipelineTelemetry};

        let mut cfg = AppConfig::default();
        cfg.upsert_custom_eq_preset(
            "Warm Studio",
            [2.5, 1.0, 0.0, -0.5, 1.5, 0.0, 0.0, 0.0, 0.0, 0.0],
        )
        .expect("custom preset");
        assert!(cfg.set_device_eq_profile("alsa/hw:CARD=DAC,DEV=0", Some("Bass Boost")));
        assert!(cfg.set_device_eq_profile("auto", Some("Flat")));
        assert!(cfg.set_device_eq_profile("pipewire/hdmi", Some("Warm Studio")));

        let (mut app, _srx, _arx) = App::new_for_test(cfg);
        app.audio_devices = vec![
            AudioOutputDevice::new("auto", "Autoselect device"),
            AudioOutputDevice::new("alsa/hw:CARD=DAC,DEV=0", "USB DAC"),
            AudioOutputDevice::new("pipewire/hdmi", "HDMI Audio"),
        ];
        app.pending_session_cmds.clear();

        let s = sonata_runtime::i18n::strings(app.config.language);

        // Pipeline update for USB DAC applies Bass Boost and enables EQ.
        app.handle_session_event(SessionEvent::AudioPipelineUpdated(AudioPipelineTelemetry {
            active_device: "alsa/hw:CARD=DAC,DEV=0".to_string(),
            configured_device: "alsa/hw:CARD=DAC,DEV=0".to_string(),
            ..Default::default()
        }));
        assert_eq!(
            app.audio_dsp.last_auto_eq_device(),
            Some("alsa/hw:CARD=DAC,DEV=0")
        );
        assert!(app.config.eq_enabled);
        assert_eq!(
            app.config.eq_bands_db,
            EqPreset::BassBoost.bands_db().unwrap()
        );
        assert!(app.status_line.contains(s.device_auto_eq_applied));
        assert!(matches!(
            app.pending_session_cmds.back(),
            Some(SessionCommand::SetEqualizer { enabled: true, .. })
        ));

        // Same-device AudioPipelineUpdated is a no-op and preserves manual band adjustments.
        app.adjust_eq_band(2, 1.5);
        app.pending_session_cmds.clear();
        app.handle_session_event(SessionEvent::AudioPipelineUpdated(AudioPipelineTelemetry {
            active_device: "alsa/hw:CARD=DAC,DEV=0".to_string(),
            configured_device: "alsa/hw:CARD=DAC,DEV=0".to_string(),
            ..Default::default()
        }));
        assert!(app.pending_session_cmds.is_empty());
        assert!(
            (app.config.eq_bands_db[2] - (EqPreset::BassBoost.bands_db().unwrap()[2] + 1.5)).abs()
                < 1e-4
        );

        // Stepping to HDMI applies custom preset and enables EQ.
        app.config.audio_device = "alsa/hw:CARD=DAC,DEV=0".to_string();
        app.step_audio_device(true);
        assert_eq!(app.config.audio_device, "pipewire/hdmi");
        assert_eq!(app.audio_dsp.last_auto_eq_device(), Some("pipewire/hdmi"));
        assert!(app.config.eq_enabled);
        assert_eq!(
            app.config.eq_bands_db,
            [2.5, 1.0, 0.0, -0.5, 1.5, 0.0, 0.0, 0.0, 0.0, 0.0]
        );

        // Stepping to auto (bound to Flat) disables EQ.
        app.step_audio_device(true);
        assert_eq!(app.config.audio_device, "auto");
        assert_eq!(app.audio_dsp.last_auto_eq_device(), Some("auto"));
        assert!(!app.config.eq_enabled);
        assert_eq!(app.config.eq_bands_db, [0.0; EQ_BAND_COUNT]);
        assert!(matches!(
            app.pending_session_cmds.back(),
            Some(SessionCommand::SetEqualizer { enabled: false, .. })
        ));

        // Disabling Auto-EQ suppresses switch; turning it back on applies active device's binding.
        app.toggle_device_auto_eq();
        assert!(!app.config.device_auto_eq_enabled);
        app.step_audio_device(true);
        assert_eq!(app.config.audio_device, "alsa/hw:CARD=DAC,DEV=0");
        assert!(!app.config.eq_enabled);
        app.toggle_device_auto_eq();
        assert!(app.config.device_auto_eq_enabled);
        assert!(app.config.eq_enabled);
        assert_eq!(
            app.config.eq_bands_db,
            EqPreset::BassBoost.bands_db().unwrap()
        );
    }

    #[tokio::test]
    async fn lyrics_offset_step_clamp_reset_and_video_mode_key_parity() {
        use sonata_core::cache::{
            lyric_offset_storage_key, MAX_LYRIC_OFFSET_MS, MIN_LYRIC_OFFSET_MS,
        };
        use sonata_core::lyrics::{LyricLine, LyricVoice};
        use sonata_core::player::PlaybackGeneration;

        async fn wait_for_lyric_offset(db: &sonata_core::cache::CacheDb, key: &str, expected: i32) {
            let deadline = tokio::time::Instant::now() + std::time::Duration::from_secs(2);
            loop {
                if db.get_lyric_offset_ms(key) == expected
                    || tokio::time::Instant::now() >= deadline
                {
                    break;
                }
                tokio::time::sleep(std::time::Duration::from_millis(5)).await;
            }
            assert_eq!(db.get_lyric_offset_ms(key), expected);
        }

        let (mut app, _srx, _arx) = App::new_for_test(AppConfig::default());
        let s = sonata_runtime::i18n::strings(app.config.language);

        // No active track -> no-op at 0ms.
        app.step_lyrics_offset(100);
        assert_eq!(app.lyrics_offset_ms, 0);

        let track1 = Track {
            id: "test-track-1".to_string(),
            title: "Test Song".to_string(),
            artist: "Test Artist".to_string(),
            album: "Test Album".to_string(),
            album_id: None,
            duration_secs: Some(180),
            thumbnail_url: None,
            source: ProviderSource::YouTubeMusic,
            liked: false,
            is_explicit: false,
            set_video_id: None,
            audio_badge: None,
        };
        let track2 = Track {
            id: "test-track-2".to_string(),
            title: "Second Song".to_string(),
            artist: "Test Artist".to_string(),
            album: "Test Album".to_string(),
            album_id: None,
            duration_secs: Some(200),
            thumbnail_url: None,
            source: ProviderSource::YouTubeMusic,
            liked: false,
            is_explicit: false,
            set_video_id: None,
            audio_badge: None,
        };

        app.playback.queue = vec![track1.clone(), track2.clone()];
        app.handle_session_event(SessionEvent::TrackTransition {
            generation: PlaybackGeneration::new(1),
            index: 0,
            track: track1.clone(),
            prepared: false,
        });
        assert_eq!(app.lyrics_offset_ms, 0);

        // Step +100ms twice and verify status + CacheDb persistence + export key.
        app.lyrics = LyricsState::Synced(vec![
            LyricLine {
                time_secs: 5.0,
                text: "First line".to_string(),
                words: Vec::new(),
                voice: LyricVoice::Lead,
            },
            LyricLine {
                time_secs: 10.0,
                text: "Second line".to_string(),
                words: Vec::new(),
                voice: LyricVoice::Lead,
            },
        ]);
        app.playback.position_secs = 9.9;

        app.step_lyrics_offset(100);
        assert_eq!(app.lyrics_offset_ms, 100);
        app.step_lyrics_offset(100);
        assert_eq!(app.lyrics_offset_ms, 200);
        assert!(app.status_line.contains(s.lyrics_offset_updated));
        assert!(app.status_line.contains("+200ms"));
        let db = app.cache_db.clone().expect("cache db");
        wait_for_lyric_offset(&db, &lyric_offset_storage_key("test-track-1", false), 200).await;
        assert_eq!(
            app.listen_telemetry.last_lyrics_export_key(),
            Some("test-track-1|Synced|2|Some(0)|false|false|200")
        );

        // Negative offset shifts effective lyrics clock forward (`9.9 - (-200ms) = 10.1s` -> line 1).
        app.step_lyrics_offset(-400);
        assert_eq!(app.lyrics_offset_ms, -200);
        assert_eq!(
            app.listen_telemetry.last_lyrics_export_key(),
            Some("test-track-1|Synced|2|Some(1)|false|false|-200")
        );

        // Clamping at +5000ms and -5000ms.
        app.step_lyrics_offset(10_000);
        assert_eq!(app.lyrics_offset_ms, MAX_LYRIC_OFFSET_MS);
        wait_for_lyric_offset(
            &db,
            &lyric_offset_storage_key("test-track-1", false),
            MAX_LYRIC_OFFSET_MS,
        )
        .await;
        app.step_lyrics_offset(-20_000);
        assert_eq!(app.lyrics_offset_ms, MIN_LYRIC_OFFSET_MS);
        wait_for_lyric_offset(
            &db,
            &lyric_offset_storage_key("test-track-1", false),
            MIN_LYRIC_OFFSET_MS,
        )
        .await;

        // Video mode uses an independent `:video` storage key.
        app.handle_session_event(SessionEvent::PlaybackOptionsChanged {
            playback_speed: 1.0,
            skip_silence: false,
            video_mode: true,
            sleep_timer_remaining_secs: None,
        });
        assert!(app.video_mode);
        assert_eq!(app.lyrics_offset_ms, 0);
        app.step_lyrics_offset(300);
        assert_eq!(app.lyrics_offset_ms, 300);
        wait_for_lyric_offset(&db, &lyric_offset_storage_key("test-track-1", true), 300).await;
        assert_eq!(
            db.get_lyric_offset_ms(&lyric_offset_storage_key("test-track-1", false)),
            MIN_LYRIC_OFFSET_MS
        );

        // Switching back to audio mode restores audio offset; reset clears to 0ms.
        app.handle_session_event(SessionEvent::PlaybackOptionsChanged {
            playback_speed: 1.0,
            skip_silence: false,
            video_mode: false,
            sleep_timer_remaining_secs: None,
        });
        assert_eq!(app.lyrics_offset_ms, MIN_LYRIC_OFFSET_MS);
        app.reset_lyrics_offset();
        assert_eq!(app.lyrics_offset_ms, 0);
        assert!(app.status_line.contains(s.lyrics_offset_reset));
        wait_for_lyric_offset(&db, &lyric_offset_storage_key("test-track-1", false), 0).await;

        // Track transition loads per-track offset (`test-track-2` -> 0, back to `test-track-1` in video -> 300).
        app.handle_session_event(SessionEvent::PlaybackOptionsChanged {
            playback_speed: 1.0,
            skip_silence: false,
            video_mode: true,
            sleep_timer_remaining_secs: None,
        });
        app.handle_session_event(SessionEvent::TrackTransition {
            generation: PlaybackGeneration::new(2),
            index: 1,
            track: track2,
            prepared: false,
        });
        assert_eq!(app.lyrics_offset_ms, 0);
        app.handle_session_event(SessionEvent::TrackTransition {
            generation: PlaybackGeneration::new(3),
            index: 0,
            track: track1,
            prepared: false,
        });
        assert_eq!(app.lyrics_offset_ms, 300);
    }

    #[tokio::test]
    async fn toggle_clap_discovery_and_hf_auto_update_enqueue_session_commands_and_save_config() {
        let cfg = AppConfig {
            clap_enabled: false,
            discovery_enabled: false,
            hf_auto_update_models: false,
            ..Default::default()
        };
        let (mut app, _srx, _arx) = App::new_for_test(cfg);
        app.pending_session_cmds.clear();
        let initial_saves = app
            .config_save_count
            .load(std::sync::atomic::Ordering::Relaxed);

        app.toggle_clap();
        assert!(app.config.clap_enabled);
        assert_eq!(
            app.config_save_count
                .load(std::sync::atomic::Ordering::Relaxed),
            initial_saves + 1
        );
        assert!(matches!(
            app.pending_session_cmds.back(),
            Some(SessionCommand::SetClap(true))
        ));

        app.toggle_discovery();
        assert!(app.config.discovery_enabled);
        assert_eq!(
            app.config_save_count
                .load(std::sync::atomic::Ordering::Relaxed),
            initial_saves + 2
        );
        assert!(matches!(
            app.pending_session_cmds.back(),
            Some(SessionCommand::SetDiscovery(true))
        ));

        app.toggle_hf_auto_update();
        assert!(app.config.hf_auto_update_models);
        assert_eq!(
            app.config_save_count
                .load(std::sync::atomic::Ordering::Relaxed),
            initial_saves + 3
        );

        app.toggle_clap();
        assert!(!app.config.clap_enabled);
        assert!(matches!(
            app.pending_session_cmds.back(),
            Some(SessionCommand::SetClap(false))
        ));

        app.toggle_discovery();
        assert!(!app.config.discovery_enabled);
        assert!(matches!(
            app.pending_session_cmds.back(),
            Some(SessionCommand::SetDiscovery(false))
        ));

        app.handle_app_event(AppEvent::ClapAnalysisFinished {
            play_seq: 1,
            track_id: "t1".to_string(),
        });
        assert!(app.clap_inflight_key.is_none());
    }

    #[tokio::test]
    async fn discovery_sync_stays_keyless_and_tracks_events() {
        let (mut app, _srx, _arx) = App::new_for_test(AppConfig::default());
        let keyless = app.build_discovery_sync_config();
        assert!(keyless.listenbrainz_username.is_none());
        assert!(keyless.listenbrainz_token.is_none());
        assert!(keyless.lastfm_api_key.is_none());
        assert!(!keyless.offline_only);

        app.scrobble_config.listenbrainz.username = "  neo  ".to_string();
        app.scrobble_config.listenbrainz.token = "lb-tok".to_string();
        app.scrobble_config.lastfm.api_key = "lfm-key".to_string();
        app.config.personal_only_mode = true;
        let wired = app.build_discovery_sync_config();
        assert_eq!(wired.listenbrainz_username.as_deref(), Some("neo"));
        assert_eq!(wired.listenbrainz_token.as_deref(), Some("lb-tok"));
        assert_eq!(wired.lastfm_api_key.as_deref(), Some("lfm-key"));
        assert!(wired.offline_only);

        app.discovery_sync_inflight = true;
        app.handle_app_event(AppEvent::DiscoverySynced {
            summary: "Discovery: 4 seeds, +20 stored (20 pool)".to_string(),
            candidate_count: 20,
        });
        assert!(!app.discovery_sync_inflight);
        assert_eq!(app.discovery_candidate_count, 20);
        assert_eq!(
            app.discovery_last_sync_summary.as_deref(),
            Some("Discovery: 4 seeds, +20 stored (20 pool)")
        );
        assert!(app.discovery_last_sync_epoch_secs.is_some());
    }

    #[tokio::test]
    async fn mix_request_dedupes_pool() {
        let (mut app, _srx, _arx) = App::new_for_test(AppConfig::default());
        let t1 = Track {
            id: "dup-1".to_string(),
            title: "Neon Rain".to_string(),
            artist: "N3ON".to_string(),
            album: String::new(),
            album_id: None,
            duration_secs: Some(180),
            thumbnail_url: None,
            source: ProviderSource::YouTubeMusic,
            liked: true,
            is_explicit: false,
            set_video_id: None,
            audio_badge: None,
        };
        app.liked_track_ids.insert(t1.id.clone());
        app.playback.queue = vec![t1.clone()];
        app.visible_tracks = vec![t1];
        let req = app.build_desktop_mix_request(true);
        assert_eq!(req.candidates.len(), 1);
        assert!(req.liked_track_ids.contains("dup-1"));
        assert!(req.force_refresh);
    }
}
