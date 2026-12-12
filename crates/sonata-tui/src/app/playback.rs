//! TUI playback session adapter, client-local lyrics/artwork loading, Kitty graphics, and status export.
//!
//! 1. **Session Bridge**: translates TUI transport controls into `SessionCommand`s and mirrors
//!    `SessionEvent`s and coalesced `PlaybackProgress` into local UI state.
//! 2. **Client Media Tasks**: owns TUI-local lyrics, cover art, cover enrichment, and motion cover
//!    frame decoding under a per-generation `PlaybackTaskSet`.
//! 3. **Terminal Graphics & Export**: renders Kitty inline images and writes deduplicated
//!    `$XDG_RUNTIME_DIR/sonata/now_playing.json` state.

use super::{
    tui_track_source_tag, ActiveModal, App, AppEvent, ExportFingerprint, SelectedEqPreset,
};
use base64::Engine as _;
use ratatui_image::picker::ProtocolType;
use sonata_core::lyrics::{lrclib, romanize_lyrics_state, translate_lyrics_state, LyricsState};
use sonata_core::player::RepeatMode;
use sonata_core::providers::Track;
use sonata_core::redaction::sensitive_text;
use sonata_core::scrobble::{should_scrobble, ScrobbleTrack, ScrobbleTracker};
use sonata_runtime::config::{
    detect_eq_preset, resolve_builtin_eq_preset_bands, sanitize_audio_device,
    sanitize_crossfade_secs, sanitize_eq_bands, AppConfig, EqPreset, DEFAULT_AUDIO_DEVICE,
    EQ_BAND_COUNT, EQ_MAX_DB, EQ_MIN_DB, MAX_CROSSFADE_SECS,
};
use sonata_runtime::media;
use sonata_runtime::player::{mpv::audio_backend_supports_exclusive, SessionCommand, SessionEvent};
use std::io::Write;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

pub const PLAYBACK_SPEED_PRESETS: &[f64] = &[0.75, 1.0, 1.25, 1.5, 1.75, 2.0];
pub const SLEEP_TIMER_PRESET_SECS: &[Option<u64>] = &[
    None,
    Some(15 * 60),
    Some(30 * 60),
    Some(45 * 60),
    Some(60 * 60),
];

fn eq_curves_match(a: &[f32; EQ_BAND_COUNT], b: &[f32; EQ_BAND_COUNT]) -> bool {
    a.iter().zip(b.iter()).all(|(x, y)| (x - y).abs() < 0.05)
}

/// Preserves source context tags (e.g., `Cached`, `Offline`, `JioSaavn`, `Jellyfin`) when
/// replacing an initial stream badge with live measured `mpv` codec/bitrate/bit-depth telemetry.
pub fn merge_measured_audio_badge(existing_badge: &str, measured_badge: &str) -> String {
    const SOURCE_TAGS: &[&str] = &[
        "Cached", "Offline", "JioSaavn", "Jellyfin", "Subsonic", "WebDAV", "Video",
    ];
    let measured_trimmed = measured_badge.trim();
    if measured_trimmed.is_empty() {
        return existing_badge.to_string();
    }
    let mut parts: Vec<String> = vec![measured_trimmed.to_string()];
    for token in existing_badge.split(" · ").map(str::trim) {
        if SOURCE_TAGS
            .iter()
            .any(|tag| tag.eq_ignore_ascii_case(token))
            && !parts
                .iter()
                .any(|p| p.to_ascii_lowercase().contains(&token.to_ascii_lowercase()))
        {
            parts.push(token.to_string());
        }
    }
    parts.join(" · ")
}

/// Steps through the discrete playback speed presets (`0.75x..=2.0x`).
pub fn step_speed_preset(current: f64, forward: bool) -> f64 {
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
pub fn next_sleep_preset(current_remaining_secs: Option<u64>, forward: bool) -> Option<u64> {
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
pub fn format_sleep_countdown(secs: u64) -> String {
    let hours = secs / 3600;
    let mins = (secs % 3600) / 60;
    let rem_secs = secs % 60;
    if hours > 0 {
        format!("{hours}:{mins:02}:{rem_secs:02}")
    } else {
        format!("{mins:02}:{rem_secs:02}")
    }
}

async fn resolve_art_path_async(
    url: &str,
    paths: &sonata_core::paths::CorePaths,
) -> Option<std::path::PathBuf> {
    let candidate = url
        .strip_prefix("file://")
        .map(std::path::PathBuf::from)
        .or_else(|| url.starts_with('/').then(|| std::path::PathBuf::from(url)))
        .unwrap_or_else(|| media::art_cache_path_in(paths, url));
    if tokio::fs::try_exists(&candidate).await.unwrap_or(false) {
        Some(candidate)
    } else {
        None
    }
}

impl App {
    fn now_unix_secs() -> u64 {
        SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_secs())
            .unwrap_or(0)
    }

    pub fn start_listen_tracking(&mut self, play_seq: u64, track: &Track) {
        let now_unix = Self::now_unix_secs();
        let scrobble_track = ScrobbleTrack::from_track(track);
        self.scrobble_tracker = Some(ScrobbleTracker::start(
            track.id.clone(),
            scrobble_track.clone(),
            now_unix,
        ));
        self.active_listen_session = Some(super::TuiListenSession {
            play_seq,
            track: track.clone(),
            started_at_unix: now_unix,
            accumulated_secs: 0.0,
            last_tick: Some(Instant::now()),
            stats_recorded: false,
        });
        if self.scrobble_config.any_configured()
            && !scrobble_track.title.trim().is_empty()
            && !scrobble_track.artist.trim().is_empty()
        {
            let client = self.scrobble_client.clone();
            let cfg = self.scrobble_config.clone();
            let tx = self.tx.clone();
            tokio::spawn(async move {
                match client.update_now_playing(&cfg, &scrobble_track).await {
                    Ok(()) => {
                        let _ = tx.send(AppEvent::ScrobbleError(None));
                    }
                    Err(err) => {
                        let safe = sensitive_text(&err.to_string());
                        tracing::debug!(client = "tui", error = %safe, "scrobble now-playing failed");
                        let _ = tx.send(AppEvent::ScrobbleError(Some(safe)));
                    }
                }
            });
        }
    }

    pub fn pause_listen_tracking(&mut self) {
        if let Some(ref mut sess) = self.active_listen_session {
            if let Some(prev) = sess.last_tick.take() {
                let delta = prev.elapsed().as_secs_f64().clamp(0.0, 2.0);
                sess.accumulated_secs += delta;
            }
        }
    }

    pub fn resume_listen_tracking(&mut self) {
        if let Some(ref mut sess) = self.active_listen_session {
            if sess.last_tick.is_none() {
                sess.last_tick = Some(Instant::now());
            }
        }
    }

    pub fn advance_listen_tracking(&mut self) {
        if self.playback.paused || self.playback.loading_track {
            return;
        }
        let delta = match self.active_listen_session.as_mut() {
            Some(sess) if sess.play_seq == self.play_seq => {
                let now = Instant::now();
                let delta = sess
                    .last_tick
                    .map(|prev| {
                        now.saturating_duration_since(prev)
                            .as_secs_f64()
                            .clamp(0.0, 2.0)
                    })
                    .unwrap_or(0.0);
                sess.last_tick = Some(now);
                sess.accumulated_secs += delta;
                delta
            }
            _ => return,
        };
        if let Some(tracker) = self.scrobble_tracker.as_mut() {
            if let Some((strack, started_at)) = tracker.advance(delta) {
                if self.scrobble_config.any_configured() {
                    let client = self.scrobble_client.clone();
                    let cfg = self.scrobble_config.clone();
                    let track_owned = strack.clone();
                    let tx = self.tx.clone();
                    tokio::spawn(async move {
                        match client.scrobble(&cfg, &track_owned, Some(started_at)).await {
                            Ok(()) => {
                                let _ = tx.send(AppEvent::ScrobbleError(None));
                            }
                            Err(err) => {
                                let safe = sensitive_text(&err.to_string());
                                tracing::debug!(client = "tui", error = %safe, "scrobble submit failed");
                                let _ = tx.send(AppEvent::ScrobbleError(Some(safe)));
                            }
                        }
                    });
                }
            }
        }
    }

    pub fn finalize_listen_stats(&mut self) {
        self.pause_listen_tracking();
        let Some(ref mut sess) = self.active_listen_session else {
            return;
        };
        if sess.stats_recorded {
            return;
        }
        let played_secs = sess.accumulated_secs.round() as u64;
        let duration_secs = sess.track.duration_secs.unwrap_or(0);
        if !should_scrobble(sess.track.duration_secs, played_secs) {
            return;
        }
        sess.stats_recorded = true;
        let ytm_watchtime_track = (!self.config.personal_only_mode
            && self.ytm.is_authenticated()
            && !sess.track.id.is_empty()
            && !sess.track.id.starts_with("local:")
            && !sess.track.id.starts_with("jiosaavn:")
            && sonata_core::providers::servers::parse_server_item_id(&sess.track.id).is_none())
        .then(|| {
            (
                self.ytm.clone(),
                sess.track.id.clone(),
                sess.track.duration_secs,
            )
        });
        if let Some((ytm, vid, dur)) = ytm_watchtime_track {
            tokio::spawn(async move {
                let _ = ytm.report_watchtime(&vid, played_secs, dur).await;
            });
        }
        let Some(db) = self.stats_db.clone() else {
            return;
        };
        let track = sess.track.clone();
        let started_at = sess.started_at_unix;
        let source_tag = tui_track_source_tag(&track).to_string();
        let refresh_win =
            matches!(self.modal, ActiveModal::ListeningStats(_)).then_some(self.stats_window);
        let tx = self.tx.clone();
        tokio::task::spawn_blocking(move || {
            if let Err(err) = db.record_play(
                &track.id,
                &track.title,
                &track.artist,
                &track.album,
                &source_tag,
                duration_secs,
                played_secs,
                started_at,
            ) {
                tracing::debug!(client = "tui", error = %err, "failed to record listening stat");
                return;
            }
            if let Some(window) = refresh_win {
                if let Ok(summary) = db.query_summary(window) {
                    let _ = tx.send(AppEvent::StatsLoaded { window, summary });
                }
            }
        });
    }

    pub fn toggle_gapless(&mut self) {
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

    pub fn step_crossfade(&mut self, forward: bool) {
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

    pub fn toggle_automix(&mut self) {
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

    pub fn trigger_automix_models_action(&mut self) {
        let s = sonata_runtime::i18n::strings(self.config.language);
        if self.automix_downloading {
            self.status_line = s.automix_models_downloading_notice.to_string();
            return;
        }
        if self.automix_service.models_status().ready {
            self.delete_automix_models();
            return;
        }
        self.automix_downloading = true;
        self.automix_error = None;
        self.status_line = s.automix_models_downloading_notice.to_string();
        let service = self.automix_service.clone();
        let tx = self.tx.clone();
        tokio::spawn(async move {
            let res = service.download_models().await;
            let _ = tx.send(AppEvent::AutomixModelsDownloadFinished(res));
        });
    }

    pub fn delete_automix_models(&mut self) {
        let s = sonata_runtime::i18n::strings(self.config.language);
        match self.automix_service.delete_models() {
            Ok(_) => {
                self.automix_error = None;
                self.status_line = s.automix_models_deleted_notice.to_string();
            }
            Err(err) => {
                self.automix_error = Some(err.clone());
                self.status_line = format!("{}: {err}", s.automix_models_delete_failed);
            }
        }
    }

    pub fn set_equalizer(&mut self, enabled: bool, bands_db: [f32; EQ_BAND_COUNT], persist: bool) {
        let sanitized = sanitize_eq_bands(bands_db);
        self.config.eq_enabled = enabled;
        self.config.eq_bands_db = sanitized;
        if persist {
            self.config_dirty = false;
            self.save_config_async();
        } else {
            self.config_dirty = true;
        }
        self.enqueue_session_cmd(SessionCommand::SetEqualizer {
            enabled,
            bands_db: sanitized,
        });
    }

    pub fn toggle_equalizer(&mut self) {
        let next_enabled = !self.config.eq_enabled;
        self.set_equalizer(next_enabled, self.config.eq_bands_db, true);
        let s = sonata_runtime::i18n::strings(self.config.language);
        self.status_line = format!(
            "{}: {}",
            s.equalizer,
            if next_enabled { s.enabled } else { s.disabled }
        );
    }

    pub fn adjust_eq_band(&mut self, band: usize, delta_db: f32) {
        if band >= EQ_BAND_COUNT || !delta_db.is_finite() {
            return;
        }
        let mut bands = sanitize_eq_bands(self.config.eq_bands_db);
        bands[band] = (bands[band] + delta_db).clamp(EQ_MIN_DB, EQ_MAX_DB);
        self.active_eq_preset = None;
        self.set_equalizer(self.config.eq_enabled, bands, false);
    }

    pub fn resolve_selected_eq_preset(&self) -> Option<SelectedEqPreset> {
        let current = sanitize_eq_bands(self.config.eq_bands_db);
        if let Some(ref active_name) = self.active_eq_preset {
            if let Some(bands) = self.config.resolve_eq_preset_bands(active_name) {
                if eq_curves_match(&current, &bands) {
                    if resolve_builtin_eq_preset_bands(active_name).is_some() {
                        return Some(SelectedEqPreset::Builtin(detect_eq_preset(&bands)));
                    }
                    if let Some(canonical) = self.config.canonical_eq_preset_name(active_name) {
                        return Some(SelectedEqPreset::Custom(canonical));
                    }
                }
            }
        }
        let builtin = detect_eq_preset(&current);
        if builtin != EqPreset::Custom {
            return Some(SelectedEqPreset::Builtin(builtin));
        }
        self.config
            .custom_eq_presets
            .iter()
            .find(|preset| eq_curves_match(&current, &sanitize_eq_bands(preset.bands_db)))
            .map(|preset| SelectedEqPreset::Custom(preset.name.clone()))
    }

    pub fn display_eq_preset_name(&self, canonical: &str) -> String {
        let trimmed = canonical.trim();
        for preset in EqPreset::BUILTIN {
            if preset.label().eq_ignore_ascii_case(trimmed) {
                return preset.label_for(self.config.language).to_string();
            }
        }
        crate::ui::sanitize_tui_text(trimmed)
    }

    pub fn current_eq_preset_label(&self) -> String {
        match self.resolve_selected_eq_preset() {
            Some(SelectedEqPreset::Builtin(preset)) => {
                preset.label_for(self.config.language).to_string()
            }
            Some(SelectedEqPreset::Custom(name)) => crate::ui::sanitize_tui_text(&name),
            None => EqPreset::Custom.label_for(self.config.language).to_string(),
        }
    }

    pub fn cycle_eq_preset(&mut self, forward: bool) {
        let mut presets: Vec<(String, [f32; EQ_BAND_COUNT])> =
            Vec::with_capacity(EqPreset::BUILTIN.len() + self.config.custom_eq_presets.len());
        for preset in EqPreset::BUILTIN {
            presets.push((
                preset.label().to_string(),
                preset.bands_db().unwrap_or([0.0; EQ_BAND_COUNT]),
            ));
        }
        for custom in &self.config.custom_eq_presets {
            presets.push((custom.name.clone(), sanitize_eq_bands(custom.bands_db)));
        }
        let len = presets.len();
        let cur_idx = match self.resolve_selected_eq_preset() {
            Some(SelectedEqPreset::Builtin(builtin)) => EqPreset::BUILTIN
                .iter()
                .position(|p| *p == builtin)
                .unwrap_or(0),
            Some(SelectedEqPreset::Custom(name)) => self
                .config
                .custom_eq_presets
                .iter()
                .position(|p| p.name.eq_ignore_ascii_case(&name))
                .map(|idx| EqPreset::BUILTIN.len() + idx)
                .unwrap_or_else(|| if forward { len - 1 } else { 0 }),
            None => {
                if forward {
                    len - 1
                } else {
                    0
                }
            }
        };
        let next_idx = if forward {
            (cur_idx + 1) % len
        } else {
            (cur_idx + len - 1) % len
        };
        let (canonical_name, bands) = presets[next_idx].clone();
        self.active_eq_preset = Some(canonical_name.clone());
        self.set_equalizer(self.config.eq_enabled, bands, true);
        let s = sonata_runtime::i18n::strings(self.config.language);
        self.status_line = format!(
            "{}: {}",
            s.equalizer,
            self.display_eq_preset_name(&canonical_name)
        );
    }

    pub fn reset_eq_flat(&mut self) {
        let bands = [0.0; EQ_BAND_COUNT];
        self.active_eq_preset = Some("Flat".to_string());
        self.set_equalizer(self.config.eq_enabled, bands, true);
        let s = sonata_runtime::i18n::strings(self.config.language);
        self.status_line = format!("{}: {}", s.equalizer, s.eq_preset_flat);
    }

    pub fn select_custom_eq_preset(&mut self, idx: usize) {
        let Some(preset) = self.config.custom_eq_presets.get(idx).cloned() else {
            return;
        };
        self.active_eq_preset = Some(preset.name.clone());
        self.set_equalizer(
            self.config.eq_enabled,
            sanitize_eq_bands(preset.bands_db),
            true,
        );
        let s = sonata_runtime::i18n::strings(self.config.language);
        self.status_line = format!(
            "{}: {}",
            s.equalizer,
            self.display_eq_preset_name(&preset.name)
        );
    }

    pub fn open_equalizer_modal(&mut self) {
        self.eq_save_input = None;
        self.modal = ActiveModal::Equalizer { selected_band: 0 };
    }

    pub fn close_equalizer_modal(&mut self) {
        self.eq_save_input = None;
        self.flush_config();
        self.modal = ActiveModal::None;
    }

    pub fn open_eq_save_prompt(&mut self) {
        self.eq_save_input = Some(String::new());
    }

    pub fn save_custom_eq_preset(&mut self, name: &str) -> bool {
        let bands = sanitize_eq_bands(self.config.eq_bands_db);
        let s = sonata_runtime::i18n::strings(self.config.language);
        match self.config.upsert_custom_eq_preset(name, bands) {
            Some(saved) => {
                self.active_eq_preset = Some(saved.name.clone());
                self.config_dirty = false;
                self.save_config_async();
                self.status_line = format!(
                    "{}: {}",
                    s.eq_preset_saved,
                    crate::ui::sanitize_tui_text(&saved.name)
                );
                true
            }
            None => {
                self.status_line = s.eq_preset_invalid_name.to_string();
                false
            }
        }
    }

    pub fn delete_selected_custom_eq_preset(&mut self) -> bool {
        let s = sonata_runtime::i18n::strings(self.config.language);
        match self.resolve_selected_eq_preset() {
            Some(SelectedEqPreset::Builtin(_)) => {
                self.status_line = s.eq_preset_delete_builtin_err.to_string();
                false
            }
            Some(SelectedEqPreset::Custom(name)) if self.config.delete_custom_eq_preset(&name) => {
                if self
                    .active_eq_preset
                    .as_deref()
                    .is_some_and(|active| active.eq_ignore_ascii_case(&name))
                {
                    self.active_eq_preset = None;
                }
                self.save_config_async();
                self.status_line = format!(
                    "{}: {}",
                    s.eq_preset_deleted,
                    crate::ui::sanitize_tui_text(&name)
                );
                true
            }
            Some(SelectedEqPreset::Custom(_)) | None => {
                self.status_line = s.eq_preset_not_found.to_string();
                false
            }
        }
    }

    pub fn effective_active_audio_device(&self) -> String {
        let active = self.audio_pipeline.active_device.trim();
        if !active.is_empty() {
            sanitize_audio_device(active)
        } else {
            sanitize_audio_device(&self.config.audio_device)
        }
    }

    pub fn audio_device_label(&self, device_id: &str) -> String {
        let s = sonata_runtime::i18n::strings(self.config.language);
        let sanitized = sanitize_audio_device(device_id);
        if sanitized == DEFAULT_AUDIO_DEVICE {
            return s.output_device_auto.to_string();
        }
        self.audio_devices
            .iter()
            .find(|d| d.name == sanitized)
            .map(|d| crate::ui::sanitize_tui_text(&d.description))
            .unwrap_or_else(|| crate::ui::sanitize_tui_text(&sanitized))
    }

    pub fn toggle_device_auto_eq(&mut self) {
        let next = !self.config.device_auto_eq_enabled;
        self.config.device_auto_eq_enabled = next;
        self.save_config_async();
        let s = sonata_runtime::i18n::strings(self.config.language);
        if next {
            self.last_auto_eq_device = None;
            if !self.apply_auto_eq_for_active_device() {
                self.status_line = s.device_auto_eq_enabled_notice.to_string();
            }
        } else {
            self.status_line = s.device_auto_eq_disabled_notice.to_string();
        }
    }

    pub fn cycle_active_device_eq_binding(&mut self, forward: bool) {
        let device_id = self.effective_active_audio_device();
        let mut candidates: Vec<Option<String>> =
            Vec::with_capacity(1 + EqPreset::BUILTIN.len() + self.config.custom_eq_presets.len());
        candidates.push(None);
        for preset in EqPreset::BUILTIN {
            let canonical = self
                .config
                .canonical_eq_preset_name(preset.label())
                .unwrap_or_else(|| preset.label().to_string());
            candidates.push(Some(canonical));
        }
        for custom in &self.config.custom_eq_presets {
            candidates.push(Some(custom.name.clone()));
        }
        let current_bound = self
            .config
            .device_eq_profiles
            .get(&device_id)
            .and_then(|name| self.config.canonical_eq_preset_name(name));
        let cur_idx = match current_bound {
            Some(ref bound) => candidates
                .iter()
                .position(|cand| {
                    cand.as_deref()
                        .is_some_and(|name| name.eq_ignore_ascii_case(bound))
                })
                .unwrap_or(0),
            None => 0,
        };
        let len = candidates.len();
        let next_idx = if forward {
            (cur_idx + 1) % len
        } else {
            (cur_idx + len - 1) % len
        };
        let next_binding = candidates[next_idx].as_deref();
        let s = sonata_runtime::i18n::strings(self.config.language);
        if self.config.set_device_eq_profile(&device_id, next_binding) {
            self.save_config_async();
            let dev_label = self.audio_device_label(&device_id);
            self.status_line = match next_binding {
                Some(preset_name) => format!(
                    "{}: {} → {}",
                    s.device_eq_bound_notice,
                    dev_label,
                    self.display_eq_preset_name(preset_name)
                ),
                None => format!("{}: {}", s.device_eq_unbound_notice, dev_label),
            };
        } else {
            self.status_line = s.device_eq_bind_failed.to_string();
        }
    }

    pub fn apply_auto_eq_for_active_device(&mut self) -> bool {
        let device_id = self.effective_active_audio_device();
        if self.last_auto_eq_device.as_deref() == Some(device_id.as_str()) {
            return false;
        }
        self.last_auto_eq_device = Some(device_id.clone());
        let Some((preset, bands, enable)) = self.config.resolve_auto_eq_for_device(&device_id)
        else {
            return false;
        };
        self.active_eq_preset = Some(preset.clone());
        self.set_equalizer(enable, bands, true);
        let s = sonata_runtime::i18n::strings(self.config.language);
        let preset_label = self.display_eq_preset_name(&preset);
        let dev_label = self.audio_device_label(&device_id);
        self.status_line = format!(
            "{}: {} ({})",
            s.device_auto_eq_applied, preset_label, dev_label
        );
        true
    }

    pub fn step_normalization_mode(&mut self, forward: bool) {
        let next = if forward {
            self.config.normalization_mode.next()
        } else {
            self.config.normalization_mode.prev()
        };
        self.config.normalization_mode = next;
        self.save_config_async();
        self.enqueue_session_cmd(SessionCommand::SetNormalizationMode(next));
        let s = sonata_runtime::i18n::strings(self.config.language);
        self.status_line = format!(
            "{}: {}",
            s.normalization,
            next.label_for(self.config.language)
        );
    }

    pub fn is_bit_transparent_dsp(&self) -> bool {
        let crossfade = if self.video_mode || self.config.audio_exclusive {
            0
        } else {
            sanitize_crossfade_secs(self.config.crossfade_secs)
        };
        let effective_automix =
            !self.video_mode && !self.config.audio_exclusive && self.config.automix_enabled;
        sonata_runtime::player::mpv::is_bit_transparent_dsp(
            self.config.skip_silence,
            self.video_mode,
            self.config.eq_enabled,
            &self.config.eq_bands_db,
            self.config.eq_preamp_db,
            self.config.normalization_mode,
            self.playback_speed,
            crossfade,
            effective_automix,
        )
    }

    pub fn handle_session_event(&mut self, event: SessionEvent) {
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
                self.scrobble_tracker = None;
                self.active_listen_session = None;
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
                    if let Some((seek_id, seek_secs)) = self.pending_connect_seek.take() {
                        if seek_id == track.id && seek_secs.is_finite() && seek_secs > 0.5 {
                            self.enqueue_session_cmd(SessionCommand::SeekAbsolute(seek_secs));
                        }
                    }
                    self.status_line.clear();
                    if !self.config.personal_only_mode && self.ytm.is_authenticated() {
                        if sonata_core::playlists::is_personal_track_id(&track.id) {
                            if self.config.effective_attribute_personal_to_ytm() {
                                let ytm = self.ytm.clone();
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
                        } else if !track
                            .id
                            .starts_with(sonata_core::providers::jiosaavn::ID_PREFIX)
                        {
                            let ytm = self.ytm.clone();
                            let vid = track.id.clone();
                            let duration = track.duration_secs;
                            tokio::spawn(async move {
                                if let Err(err) = ytm.report_playback(&vid, None, duration).await {
                                    tracing::debug!(
                                        client = "tui",
                                        track_id = %vid,
                                        error = %err,
                                        "ytm playback reporting failed"
                                    );
                                }
                            });
                        }
                    }
                } else {
                    self.resume_listen_tracking();
                }
                self.start_cover_enrichment();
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
                        let play_seq = self.play_seq;
                        let lyrics_tx = self.tx.clone();
                        let lyrics_http = self.http.clone();
                        let lyrics_ytm = self.ytm.clone();
                        let lyrics_cache = self.cache_db.clone();
                        let lyrics_paths = self.paths.clone();
                        let lyrics_limit = self.config.cache_limit_bytes();
                        let lyrics_ext = self.resolver.extension_manager();
                        self.media_tasks.spawn(async move {
                            let lyrics = lrclib::fetch_lyrics_with_extensions(
                                &lyrics_http,
                                &lyrics_ytm,
                                &lyrics_track,
                                lyrics_cache.as_ref(),
                                &lyrics_paths,
                                lyrics_limit,
                                lyrics_ext.as_deref(),
                            )
                            .await;
                            let _ = lyrics_tx.send(AppEvent::LyricsReady {
                                play_seq,
                                track_id: lyrics_track.id,
                                lyrics,
                            });
                        });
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
                if !self.config.personal_only_mode
                    && self.config.autoplay
                    && self.playback.repeat == RepeatMode::Off
                    && !self.playback.queue.is_empty()
                {
                    let play_seq = self.play_seq;
                    let is_ytm_seed = |t: &Track| {
                        !t.id.is_empty()
                            && !t.id.starts_with("local:")
                            && !t.id.starts_with("jiosaavn:")
                            && sonata_core::providers::servers::parse_server_item_id(&t.id)
                                .is_none()
                    };
                    let mut seeds: Vec<String> = Vec::new();
                    if let Some(first) = self.playback.queue.iter().find(|t| is_ytm_seed(t)) {
                        seeds.push(first.id.clone());
                    }
                    if let Some(cur) = self.playback.current_track().filter(|t| is_ytm_seed(t)) {
                        if !seeds.iter().any(|id| id == &cur.id) {
                            seeds.push(cur.id.clone());
                        }
                    }
                    let excludes: Vec<String> =
                        self.playback.queue.iter().map(|t| t.id.clone()).collect();
                    let preferred_artists: Vec<String> = Vec::new();
                    // Do not attach `self.current_playlist_id` (sidebar view state) to endless radio.
                    let playlist_id: Option<String> = None;
                    let ytm = self.ytm.clone();
                    let tx = self.tx.clone();
                    self.playback.loading_track = true;
                    self.playback.paused = true;
                    let s = sonata_runtime::i18n::strings(self.config.language);
                    self.playback.stream_badge = s.badge_radio.to_string();
                    self.media_tasks.spawn(async move {
                        let tracks = ytm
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
                self.scrobble_tracker = None;
                self.active_listen_session = None;
                self.play_seq = generation.value();
                self.media_tasks.restart();
                self.reload_lyrics_offset();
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
                    self.last_lyrics_export_key = None;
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
                    && self.config.audio_device != DEFAULT_AUDIO_DEVICE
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
                if became_fallback && self.config.audio_device != DEFAULT_AUDIO_DEVICE {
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

    pub fn step_audio_device(&mut self, forward: bool) {
        if self.audio_devices.is_empty() {
            self.enqueue_session_cmd(SessionCommand::RefreshAudioDevices);
            let s = sonata_runtime::i18n::strings(self.config.language);
            let label = if sanitize_audio_device(&self.config.audio_device) == DEFAULT_AUDIO_DEVICE
            {
                s.output_device_auto.to_string()
            } else {
                crate::ui::sanitize_tui_text(&self.config.audio_device)
            };
            self.status_line = format!("{}: {label}", s.output_device);
            return;
        }
        let cur_idx = self
            .audio_devices
            .iter()
            .position(|d| d.name == self.config.audio_device);
        let len = self.audio_devices.len();
        let next_idx = match cur_idx {
            Some(idx) => {
                if forward {
                    (idx + 1) % len
                } else {
                    (idx + len - 1) % len
                }
            }
            None => {
                if forward {
                    0
                } else {
                    len - 1
                }
            }
        };
        let next_dev = self.audio_devices[next_idx].clone();
        let sanitized = sanitize_audio_device(&next_dev.name);
        self.config.audio_device = sanitized.clone();
        self.audio_pipeline.configured_device = sanitized.clone();
        self.audio_pipeline.active_device = sanitized.clone();
        self.audio_pipeline.device_fallback_active = false;
        self.audio_pipeline.exclusive_supported =
            audio_backend_supports_exclusive(&sanitized, self.audio_pipeline.current_ao.as_deref());
        self.save_config_async();
        self.enqueue_session_cmd(SessionCommand::SetAudioDevice(sanitized));
        let s = sonata_runtime::i18n::strings(self.config.language);
        let label = if next_dev.name == DEFAULT_AUDIO_DEVICE {
            s.output_device_auto.to_string()
        } else {
            crate::ui::sanitize_tui_text(&next_dev.description)
        };
        self.status_line = format!("{}: {label}", s.output_device);
        self.apply_auto_eq_for_active_device();
    }

    pub fn refresh_audio_devices(&mut self) {
        self.enqueue_session_cmd(SessionCommand::RefreshAudioDevices);
        let s = sonata_runtime::i18n::strings(self.config.language);
        self.status_line = format!("{}: {}", s.output_device, s.refresh);
    }

    pub fn toggle_audio_exclusive(&mut self) {
        let next = !self.config.audio_exclusive;
        self.config.audio_exclusive = next;
        self.audio_pipeline.audio_exclusive = next;
        self.save_config_async();
        self.enqueue_session_cmd(SessionCommand::SetAudioExclusive(next));
        let s = sonata_runtime::i18n::strings(self.config.language);
        self.status_line = if next && !self.audio_pipeline.exclusive_supported {
            format!(
                "{}: {} — {}",
                s.exclusive_mode, s.enabled, s.exclusive_unsupported_notice
            )
        } else {
            format!(
                "{}: {}",
                s.exclusive_mode,
                if next { s.enabled } else { s.disabled }
            )
        };
    }

    pub fn now_playing_audio_telemetry(&self) -> media::NowPlayingAudioTelemetry {
        let audio_device = if self.audio_pipeline.active_device.trim().is_empty() {
            sanitize_audio_device(&self.config.audio_device)
        } else {
            self.audio_pipeline.active_device.clone()
        };
        media::NowPlayingAudioTelemetry {
            audio_device,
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

    pub fn sleep_timer_remaining_secs(&self) -> Option<u64> {
        let deadline = self.sleep_timer_deadline?;
        let rem = deadline.saturating_duration_since(Instant::now());
        let secs = rem.as_secs() + u64::from(rem.subsec_nanos() > 0);
        (secs > 0).then_some(secs)
    }

    pub fn set_playback_speed(&mut self, speed: f64) {
        let sanitized = sonata_runtime::config::sanitize_playback_speed(speed);
        self.playback_speed = sanitized;
        self.config.playback_speed = sanitized;
        self.save_config_async();
        self.enqueue_session_cmd(SessionCommand::SetPlaybackSpeed(sanitized));
        self.sync_discord_rpc();
        let s = sonata_runtime::i18n::strings(self.config.language);
        self.status_line = format!("{}: {:.2}x", s.playback_speed, sanitized);
    }

    pub fn step_playback_speed(&mut self, forward: bool) {
        let next = step_speed_preset(self.playback_speed, forward);
        self.set_playback_speed(next);
    }

    pub fn toggle_skip_silence(&mut self) {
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

    pub fn cycle_sleep_timer(&mut self, forward: bool) {
        let next = next_sleep_preset(self.sleep_timer_remaining_secs(), forward);
        self.sleep_timer_deadline = next.map(|secs| Instant::now() + Duration::from_secs(secs));
        self.enqueue_session_cmd(SessionCommand::SetSleepTimer(next));
        let s = sonata_runtime::i18n::strings(self.config.language);
        self.status_line = match next {
            Some(secs) => format!("{}: {}m", s.sleep_timer, secs / 60),
            None => format!("{}: {}", s.sleep_timer, s.off),
        };
    }

    pub fn toggle_lyrics_translate(&mut self) {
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

    pub fn toggle_lyrics_romanize(&mut self) {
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
    pub fn format_lyrics_offset_value(offset_ms: i32) -> String {
        if offset_ms == 0 {
            "0ms".to_string()
        } else {
            format!("{offset_ms:+}ms")
        }
    }

    /// Loads `lyrics_offset_ms` from `CacheDb` for the currently active track and `video_mode`.
    pub fn reload_lyrics_offset(&mut self) {
        let track_id = self.playback.current_track().map(|t| t.id.clone());
        self.reload_lyrics_offset_for_track_id(track_id.as_deref());
    }

    fn reload_lyrics_offset_for_track_id(&mut self, track_id: Option<&str>) {
        match (track_id, self.cache_db.clone()) {
            (Some(id), Some(db)) if !id.trim().is_empty() => {
                let key = sonata_core::cache::lyric_offset_storage_key(id, self.video_mode);
                if let Some(&cached) = self.lyrics_offset_cache.get(&key) {
                    self.lyrics_offset_ms = cached;
                    return;
                }
                self.lyrics_offset_ms = 0;
                let tx = self.tx.clone();
                let track_id_owned = id.to_string();
                let video_mode = self.video_mode;
                tokio::spawn(async move {
                    let offset_ms =
                        tokio::task::spawn_blocking(move || db.get_lyric_offset_ms(&key))
                            .await
                            .unwrap_or(0);
                    let _ = tx.send(AppEvent::LyricsOffsetLoaded {
                        track_id: track_id_owned,
                        video_mode,
                        offset_ms,
                    });
                });
            }
            _ => {
                self.lyrics_offset_ms = 0;
            }
        }
    }

    fn apply_lyrics_offset_update(&mut self, next_offset_ms: i32, reset: bool) {
        let Some(track) = self.playback.current_track().cloned() else {
            return;
        };
        if track.id.trim().is_empty() {
            return;
        }
        let clamped = sonata_core::cache::clamp_lyric_offset_ms(next_offset_ms);
        let key = sonata_core::cache::lyric_offset_storage_key(&track.id, self.video_mode);
        self.lyrics_offset_cache.insert(key.clone(), clamped);
        if let Some(db) = self.cache_db.clone() {
            let seq = self
                .lyrics_offset_write_seq
                .fetch_add(1, std::sync::atomic::Ordering::AcqRel)
                + 1;
            let latest_seq = std::sync::Arc::clone(&self.lyrics_offset_write_seq);
            let write_lock = std::sync::Arc::clone(&self.lyrics_offset_write_lock);
            tokio::spawn(async move {
                let _guard = write_lock.lock().await;
                let _ = tokio::task::spawn_blocking(move || {
                    if latest_seq.load(std::sync::atomic::Ordering::Acquire) == seq {
                        db.set_lyric_offset_ms(&key, clamped);
                    }
                })
                .await;
            });
        }
        self.lyrics_offset_ms = clamped;
        self.last_lyrics_export_key = None;
        self.export_now_playing();
        let s = sonata_runtime::i18n::strings(self.config.language);
        self.status_line = if reset {
            format!("{}: 0ms", s.lyrics_offset_reset)
        } else {
            format!(
                "{}: {}",
                s.lyrics_offset_updated,
                Self::format_lyrics_offset_value(clamped)
            )
        };
    }

    /// Steps the active track's persistent lyrics sync offset by `delta_ms` (`[-5000, +5000]`).
    pub fn step_lyrics_offset(&mut self, delta_ms: i32) {
        let next = sonata_core::cache::clamp_lyric_offset_ms(
            self.lyrics_offset_ms.saturating_add(delta_ms),
        );
        self.apply_lyrics_offset_update(next, false);
    }

    /// Resets the active track's persistent lyrics sync offset to `0ms`.
    pub fn reset_lyrics_offset(&mut self) {
        self.apply_lyrics_offset_update(0, true);
    }

    pub fn refresh_lyrics_transforms(&mut self) {
        if !self.config.lyrics_translate && !self.config.lyrics_romanize {
            return;
        }
        let Some(track) = self.playback.current_track().cloned() else {
            return;
        };
        if !matches!(
            self.lyrics,
            LyricsState::Synced(ref lines) if !lines.is_empty()
        ) && !matches!(
            self.lyrics,
            LyricsState::Plain(ref lines) if !lines.is_empty()
        ) {
            return;
        }
        let play_seq = self.play_seq;
        let lyrics_state = self.lyrics.clone();
        let http = self.http.clone();
        let paths = self.paths.clone();
        let tx = self.tx.clone();

        if self.config.lyrics_translate && self.translated_lyrics.is_none() {
            let target_lang = self.config.language.code().to_string();
            let track_id = track.id.clone();
            let http_t = http.clone();
            let paths_t = paths.clone();
            let state_t = lyrics_state.clone();
            let tx_t = tx.clone();
            self.media_tasks.spawn(async move {
                let res =
                    translate_lyrics_state(&http_t, &paths_t, &track_id, &state_t, &target_lang)
                        .await;
                let lines = res.unwrap_or(None);
                let _ = tx_t.send(AppEvent::LyricsTranslated {
                    play_seq,
                    track_id,
                    target_lang,
                    lines,
                });
            });
        }
        if self.config.lyrics_romanize && self.romanized_lyrics.is_none() {
            let track_id = track.id;
            self.media_tasks.spawn(async move {
                let res = romanize_lyrics_state(&http, &paths, &track_id, &lyrics_state).await;
                let lines = res.unwrap_or(None);
                let _ = tx.send(AppEvent::LyricsRomanized {
                    play_seq,
                    track_id,
                    lines,
                });
            });
        }
    }

    pub fn toggle_hifi_substitution(&mut self) {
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
        if self.config.personal_only_mode {
            return;
        }
        if self.cover_started_play_seq == Some(self.play_seq) {
            return;
        }
        let Some(track) = self.playback.current_track().cloned() else {
            return;
        };

        let play_seq = self.play_seq;
        self.cover_started_play_seq = Some(play_seq);
        let http = self.http.clone();
        let cache_db = self.cache_db.clone();
        let paths = self.paths.clone();
        let cache_limit = self.config.cache_limit_bytes();
        let tx = self.tx.clone();
        self.media_tasks.spawn(async move {
            let Some((url, _source)) =
                media::resolve_track_cover(&http, cache_db.as_ref(), &track).await
            else {
                return;
            };
            let Some((image, png_bytes)) =
                media::fetch_and_decode_art(&http, &url, &paths, cache_limit).await
            else {
                return;
            };
            let art_path = resolve_art_path_async(&url, &paths).await;
            let _ = tx.send(AppEvent::ArtworkEnhanced {
                play_seq,
                track_id: track.id,
                url,
                image,
                png_bytes,
                art_path,
            });
        });
    }

    fn start_client_media_for_track(&mut self, play_seq: u64, track: Track) {
        self.media_tasks.restart();
        self.clear_kitty_images();
        self.cover_started_play_seq = None;
        self.reload_lyrics_offset_for_track_id(Some(&track.id));
        self.lyrics = LyricsState::Loading;
        self.translated_lyrics = None;
        self.romanized_lyrics = None;
        self.lyrics_scroll_init = false;
        self.lyrics_scroll_target = 0.0;
        self.lyrics_scroll_vel = 0.0;
        self.lyrics_prev_active = None;
        self.lyrics_cur_active = None;
        self.album_art = None;
        self.resolved_art_path = None;
        self.kitty_art_png = None;
        self.anim_art_frames.clear();
        self.kitty_motion_b64.clear();
        self.motion_cover_path = None;
        self.anim_art_idx = 0;
        self.last_anim_step = Instant::now();
        self.album_art_track_id = Some(track.id.clone());

        let http = self.http.clone();
        let lyrics_tx = self.tx.clone();
        let lyrics_http = http.clone();
        let lyrics_ytm = self.ytm.clone();
        let lyrics_cache = self.cache_db.clone();
        let lyrics_paths = self.paths.clone();
        let lyrics_limit = self.config.cache_limit_bytes();
        let lyrics_track = track.clone();
        let lyrics_ext = self.resolver.extension_manager();
        self.media_tasks.spawn(async move {
            let lyrics = lrclib::fetch_lyrics_with_extensions(
                &lyrics_http,
                &lyrics_ytm,
                &lyrics_track,
                lyrics_cache.as_ref(),
                &lyrics_paths,
                lyrics_limit,
                lyrics_ext.as_deref(),
            )
            .await;
            let _ = lyrics_tx.send(AppEvent::LyricsReady {
                play_seq,
                track_id: lyrics_track.id,
                lyrics,
            });
        });

        if let Some(url) = track.thumbnail_url.clone() {
            let url = media::upscale_artwork_url(&url);
            let art_tx = self.tx.clone();
            let art_http = http.clone();
            let art_paths = self.paths.clone();
            let art_limit = self.config.cache_limit_bytes();
            let track_id = track.id.clone();
            self.media_tasks.spawn(async move {
                if let Some((img, png_bytes)) =
                    media::fetch_and_decode_art(&art_http, &url, &art_paths, art_limit).await
                {
                    let art_path = resolve_art_path_async(&url, &art_paths).await;
                    let _ = art_tx.send(AppEvent::ArtworkReady {
                        play_seq,
                        track_id,
                        url,
                        image: img,
                        png_bytes,
                        art_path,
                    });
                } else if let Some(art_path) = resolve_art_path_async(&url, &art_paths).await {
                    let _ = art_tx.send(AppEvent::ArtPathReady {
                        play_seq,
                        track_id,
                        art_path,
                    });
                }
            });
        }
        self.start_cover_enrichment();

        if !self.config.personal_only_mode && self.config.motion_covers {
            let anim_tx = self.tx.clone();
            let anim_http = http;
            let anim_track = track;
            let anim_paths = self.paths.clone();
            let anim_enabled = self.config.motion_covers;
            if self.config.reduce_motion {
                self.media_tasks.spawn(async move {
                    if let Some(motion_path) = sonata_runtime::motion::resolve_motion_cover_path(
                        &anim_http,
                        &anim_track,
                        &anim_paths,
                        anim_enabled,
                    )
                    .await
                    {
                        if tokio::fs::metadata(&motion_path)
                            .await
                            .is_ok_and(|m| m.is_file())
                        {
                            let _ = anim_tx.send(AppEvent::MotionPathReady {
                                play_seq,
                                track_id: anim_track.id,
                                motion_path,
                            });
                        }
                    }
                });
            } else {
                let picker = self.picker.clone();
                let need_kitty_png = picker.protocol_type() == ProtocolType::Kitty;
                let (max_dim, target_fps, max_frames) = if need_kitty_png {
                    (320, 15.0, 40)
                } else {
                    (360, 15.0, 40)
                };
                self.media_tasks.spawn(async move {
                    let Some((motion_path, motion)) =
                        sonata_runtime::motion::resolve_motion_cover_with_path(
                            &anim_http,
                            &anim_track,
                            &anim_paths,
                            anim_enabled,
                            max_dim,
                            target_fps,
                            max_frames,
                        )
                        .await
                    else {
                        return;
                    };
                    let fps = motion.fps;
                    let frames = tokio::task::spawn_blocking(move || {
                        use image::codecs::png::{CompressionType, FilterType, PngEncoder};
                        use image::ImageEncoder as _;

                        let mut decoded = Vec::with_capacity(motion.frames_rgba.len());
                        for rgba in motion.frames_rgba {
                            if need_kitty_png {
                                let mut buf = Vec::new();
                                let encoder = PngEncoder::new_with_quality(
                                    &mut buf,
                                    CompressionType::Fast,
                                    FilterType::Sub,
                                );
                                if encoder
                                    .write_image(
                                        &rgba,
                                        motion.width,
                                        motion.height,
                                        image::ExtendedColorType::Rgba8,
                                    )
                                    .is_err()
                                {
                                    continue;
                                }
                                decoded.push((None, buf));
                            } else {
                                let Some(img_buf) =
                                    image::RgbaImage::from_raw(motion.width, motion.height, rgba)
                                else {
                                    continue;
                                };
                                let dyn_img = image::DynamicImage::ImageRgba8(img_buf);
                                decoded
                                    .push((Some(picker.new_resize_protocol(dyn_img)), Vec::new()));
                            }
                        }
                        decoded
                    })
                    .await
                    .unwrap_or_default();
                    if !frames.is_empty() {
                        let _ = anim_tx.send(AppEvent::AnimatedArtworkReady {
                            play_seq,
                            track_id: anim_track.id,
                            fps,
                            motion_path,
                            frames,
                        });
                    }
                });
            }
        }
    }

    pub fn play_selected_track(&mut self) {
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

    pub fn clear_kitty_images(&mut self) {
        if self.picker.protocol_type() == ProtocolType::Kitty {
            let mut out = std::io::stdout();
            let _ = out.write_all(b"\x1b_Ga=d,d=A,q=2\x1b\\");
            let _ = out.flush();
            self.kitty_drawn_track = None;
            self.kitty_motion_uploaded_track = None;
            self.kitty_motion_b64.clear();
            self.kitty_motion_count = 0;
            self.kitty_motion_last_drawn = None;
            self.kitty_motion_buf_slot = 0;
        }
    }

    pub fn sync_kitty_artwork(&mut self) {
        if self.picker.protocol_type() != ProtocolType::Kitty {
            return;
        }
        if self.modal != ActiveModal::None {
            if self.kitty_drawn_track.is_some() || self.kitty_motion_last_drawn.is_some() {
                self.clear_kitty_images();
            }
            return;
        }
        let (Some(track_id), Some(rect)) = (self.album_art_track_id.clone(), self.last_art_rect)
        else {
            return;
        };
        if rect.width == 0 || rect.height == 0 {
            return;
        }

        if !self.anim_art_frames.is_empty()
            && self.config.motion_covers
            && !self.config.reduce_motion
        {
            let count = self.anim_art_frames.len();
            let idx = self.anim_art_idx % count;
            if self.kitty_motion_uploaded_track.as_deref() == Some(track_id.as_str())
                && self.kitty_motion_last_drawn == Some((idx, rect))
            {
                return;
            }
            if self.kitty_motion_b64.len() != count
                || self.kitty_motion_uploaded_track.as_deref() != Some(track_id.as_str())
            {
                self.kitty_motion_b64 = vec![String::new(); count];
            }
            if self.kitty_motion_b64[idx].is_empty() {
                let png = &self.anim_art_frames[idx].1;
                if png.is_empty() {
                    return;
                }
                self.kitty_motion_b64[idx] = base64::engine::general_purpose::STANDARD.encode(png);
            }
            let b64_bytes = self.kitty_motion_b64[idx].as_bytes();
            if b64_bytes.is_empty() {
                return;
            }

            let next_id: u32 = if self.kitty_motion_buf_slot == 0 {
                2
            } else {
                3
            };
            let prev_id: u32 = if next_id == 2 { 3 } else { 2 };
            let mut out = std::io::stdout();
            if self.kitty_drawn_track.is_some() {
                let _ = out.write_all(b"\x1b_Ga=d,d=i,i=1,q=2\x1b\\");
                self.kitty_drawn_track = None;
            }
            let total_chunks = b64_bytes.len().div_ceil(4096);
            let _ = write!(out, "\x1b[s\x1b[{};{}H", rect.y + 1, rect.x + 1);
            for (c_idx, chunk) in b64_bytes.chunks(4096).enumerate() {
                let more = usize::from(c_idx + 1 < total_chunks);
                if c_idx == 0 {
                    let _ = write!(
                        out,
                        "\x1b_Ga=T,f=100,i={next_id},p=1,c={},r={},C=1,z=-1,q=2,m={more};",
                        rect.width, rect.height
                    );
                } else {
                    let _ = write!(out, "\x1b_Gm={more};");
                }
                let _ = out.write_all(chunk);
                let _ = out.write_all(b"\x1b\\");
            }
            let _ = write!(out, "\x1b[u\x1b_Ga=d,d=i,i={prev_id},q=2\x1b\\");
            let _ = out.flush();
            self.kitty_motion_buf_slot = 1 - self.kitty_motion_buf_slot;
            self.kitty_motion_uploaded_track = Some(track_id);
            self.kitty_motion_count = count;
            self.kitty_motion_last_drawn = Some((idx, rect));
            return;
        }

        let Some(png) = self.kitty_art_png.as_ref() else {
            return;
        };
        let target = (track_id, rect);
        if self.kitty_drawn_track.as_ref() == Some(&target) {
            return;
        }

        let b64 = base64::engine::general_purpose::STANDARD.encode(png);
        let bytes = b64.as_bytes();
        let mut out = std::io::stdout();
        let _ = out.write_all(b"\x1b_Ga=d,d=i,i=1,q=2\x1b\\");
        let _ = write!(out, "\x1b[s\x1b[{};{}H", rect.y + 1, rect.x + 1);

        let chunks: Vec<&[u8]> = bytes.chunks(4096).collect();
        for (idx, chunk) in chunks.iter().enumerate() {
            let more = usize::from(idx + 1 < chunks.len());
            if idx == 0 {
                let _ = write!(
                    out,
                    "\x1b_Ga=T,f=100,i=1,q=2,C=1,c={},r={},m={};",
                    rect.width, rect.height, more
                );
            } else {
                let _ = write!(out, "\x1b_Gm={more};");
            }
            let _ = out.write_all(chunk);
            let _ = out.write_all(b"\x1b\\");
        }
        let _ = out.write_all(b"\x1b[u");
        let _ = out.flush();
        self.kitty_drawn_track = Some(target);
    }

    pub fn play_next_track(&mut self) {
        self.enqueue_session_cmd(SessionCommand::Next);
    }

    pub fn play_prev_track(&mut self) {
        self.enqueue_session_cmd(SessionCommand::Previous {
            restart_if_after_secs: None,
        });
    }

    pub fn toggle_pause(&mut self) {
        self.enqueue_session_cmd(SessionCommand::TogglePause);
    }

    pub fn toggle_mute(&mut self) {
        self.muted = !self.muted;
        self.enqueue_session_cmd(SessionCommand::ToggleMute);
    }

    pub fn set_volume(&mut self, vol: u8, save_now: bool) {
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

    pub fn adjust_volume(&mut self, delta: i8) {
        let next = (self.playback.volume as i16 + delta as i16).clamp(0, 100) as u8;
        self.set_volume(next, true);
    }

    pub fn interpolated_position(&self) -> f64 {
        let progress = self.session.progress();
        if progress.generation.value() == self.play_seq && progress.generation.value() > 0 {
            progress.interpolated_position()
        } else {
            self.playback.position_secs
        }
    }

    pub fn toggle_shuffle(&mut self) {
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

    pub fn cycle_repeat(&mut self) {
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

    pub fn toggle_autoplay(&mut self) {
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

    pub fn seek(&mut self, secs: f64) {
        self.enqueue_session_cmd(SessionCommand::SeekRelative(secs));
    }

    pub fn seek_to(&mut self, secs: f64) {
        self.enqueue_session_cmd(SessionCommand::SeekAbsolute(secs));
    }

    pub fn export_now_playing(&mut self) {
        let track = self.playback.current_track();
        let status = match track {
            None => "Stopped",
            Some(_) if self.playback.loading_track => "Loading",
            Some(_) if self.playback.paused => "Paused",
            Some(_) => "Playing",
        };
        let track_id = track.map(|t| t.id.as_str()).unwrap_or("");
        let cur_pos = self.interpolated_position().max(0.0);
        let lyric_pos = sonata_core::cache::apply_lyric_offset_secs(cur_pos, self.lyrics_offset_ms);
        let dur_secs_f = self.playback.duration_secs.max(0.0);
        let pos_secs = cur_pos.floor() as u64;
        let dur_secs = dur_secs_f.floor() as u64;

        let cached_art_path = self
            .resolved_art_path
            .as_ref()
            .map(|p| p.to_string_lossy().into_owned())
            .or_else(|| {
                self.last_exported_state.as_ref().and_then(|prev| {
                    if prev.track_id == track_id {
                        prev.art_path.clone()
                    } else {
                        None
                    }
                })
            });

        let art_path = cached_art_path;
        let safe_art_url = track.and_then(|t| {
            if t.is_local() || t.is_self_hosted() {
                return None;
            }
            t.thumbnail_url.as_deref().and_then(|u| {
                let trimmed = u.trim();
                (!trimmed.starts_with("http://")
                    && !sonata_core::redaction::url_has_sensitive_auth(trimmed))
                .then_some(trimmed)
            })
        });
        let motion_art_path = self.motion_cover_path.as_deref();
        let motion_art_path_str = motion_art_path.map(|p| p.to_string_lossy().into_owned());
        let motion_art_url = motion_art_path.and_then(media::path_to_file_url);
        let ambient_rgb = match self.base_theme.accent {
            crate::theme::RgbColor::Rgb(r, g, b) => Some((r, g, b)),
            _ => None,
        };

        let audio_telemetry = Some(self.now_playing_audio_telemetry());
        let export = media::NowPlayingExport::build(media::NowPlayingInput {
            client: "tui",
            status,
            track,
            quality: &self.playback.stream_badge,
            position_secs: cur_pos,
            duration_secs: dur_secs_f,
            lyrics: &self.lyrics,
            lyric_position_secs: lyric_pos,
            translated_lyrics: self.translated_lyrics.as_deref(),
            romanized_lyrics: self.romanized_lyrics.as_deref(),
            art_path: art_path.as_deref(),
            art_url: safe_art_url,
            motion_art_path: motion_art_path_str.as_deref(),
            motion_art_url: motion_art_url.as_deref(),
            ambient_rgb,
        })
        .with_audio(audio_telemetry.clone());

        let lyrics_key = format!(
            "{track_id}|{}|{}|{:?}|{}|{}|{}",
            export.lyrics.state,
            export.lyrics.line_count,
            export.lyrics.active_index,
            self.translated_lyrics.is_some(),
            self.romanized_lyrics.is_some(),
            self.lyrics_offset_ms,
        );
        if self.last_lyrics_export_key.as_ref() != Some(&lyrics_key) {
            self.last_lyrics_export_key = Some(lyrics_key);
            let full_lyrics = media::LyricsExport::build(
                "tui",
                track,
                &self.lyrics,
                lyric_pos,
                self.translated_lyrics.as_deref(),
                self.romanized_lyrics.as_deref(),
            );
            media::write_lyrics_export_bg(full_lyrics);
        }

        let fingerprint = ExportFingerprint {
            track_id: track_id.to_string(),
            status: status.to_string(),
            lyric: export.lyric.clone(),
            lyric_index: export.lyrics.active_index,
            lyric_word_index: export
                .lyrics
                .current
                .as_ref()
                .and_then(|c| c.active_word.as_ref().map(|w| w.index)),
            lyrics_state: export.lyrics.state.clone(),
            has_translation: self.translated_lyrics.is_some(),
            has_romanization: self.romanized_lyrics.is_some(),
            art_path: art_path.clone(),
            motion_art_path: motion_art_path_str,
            pos_secs,
            dur_secs,
            audio: audio_telemetry,
        };
        if self.last_exported_state.as_ref() == Some(&fingerprint) {
            return;
        }
        self.last_exported_state = Some(fingerprint);
        media::write_now_playing_bg(export);
        self.sync_mpris(art_path.as_deref().map(std::path::PathBuf::from));
    }

    pub fn sync_mpris(&self, art_path_override: Option<std::path::PathBuf>) {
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

    pub fn clear_now_playing(&self) {
        media::clear_now_playing();
    }

    pub(super) fn discord_config_from(
        config: &AppConfig,
    ) -> sonata_runtime::discord::DiscordConfig {
        sonata_runtime::discord::DiscordConfig {
            enabled: config.discord_rpc_enabled,
            ..sonata_runtime::discord::DiscordConfig::default()
        }
    }

    fn discord_track_info(track: &Track) -> sonata_runtime::discord::DiscordTrackInfo {
        let mut info = sonata_runtime::discord::DiscordTrackInfo::from_track(track);
        if sonata_core::playlists::is_personal_track_id(&track.id)
            || track.is_local()
            || track.is_self_hosted()
        {
            info.listen_url = None;
            info.buttons.clear();
            info.artwork_url = None;
        }
        info
    }

    pub fn sync_discord_rpc(&self) {
        let cfg = Self::discord_config_from(&self.config);
        if !cfg.enabled {
            self.discord_rpc.try_update_config(cfg);
            return;
        }
        let Some(track) = self.playback.current_track() else {
            self.discord_rpc.try_clear_activity();
            return;
        };
        let info = Self::discord_track_info(track);
        let pos = self.playback.position_secs;
        let state = if self.playback.paused || self.playback.loading_track {
            sonata_runtime::discord::DiscordPlaybackState::paused(
                Some(info),
                pos,
                self.playback_speed,
            )
        } else {
            sonata_runtime::discord::DiscordPlaybackState::playing(info, pos, self.playback_speed)
        };
        self.discord_rpc.try_update_playback(state);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use sonata_core::providers::ProviderSource;

    #[test]
    fn tui_discord_track_info_strips_ytm_links_for_self_hosted_tracks() {
        let track = Track {
            id: "subsonic:srv1:tr9".to_string(),
            title: "Local FLAC".to_string(),
            artist: "Home Artist".to_string(),
            album: "Navidrome".to_string(),
            album_id: None,
            duration_secs: Some(180),
            thumbnail_url: None,
            source: ProviderSource::YouTubeMusic,
            liked: false,
            is_explicit: false,
            set_video_id: None,
            audio_badge: Some("FLAC".to_string()),
        };
        let info = App::discord_track_info(&track);
        assert!(info.listen_url.is_none());
        assert!(info.buttons.is_empty());
        assert!(info.artwork_url.is_none());
    }

    #[test]
    fn tui_discord_config_locks_app_id_and_respects_enabled() {
        let cfg = AppConfig {
            discord_rpc_enabled: true,
            discord_app_id: Some("123456789012345678".to_string()),
            ..Default::default()
        };
        let dc = App::discord_config_from(&cfg);
        assert!(dc.enabled);
        assert_eq!(
            dc.effective_app_id(),
            sonata_runtime::discord::DEFAULT_SONATA_DISCORD_APP_ID
        );
    }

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
            AudioOutputDevice {
                name: "auto".to_string(),
                description: "Autoselect device".to_string(),
            },
            AudioOutputDevice {
                name: "pipewire/alsa_output.pci".to_string(),
                description: "PipeWire Built-in Audio".to_string(),
            },
            AudioOutputDevice {
                name: "alsa/hw:CARD=DAC,DEV=0".to_string(),
                description: "USB Audio DAC".to_string(),
            },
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
            AudioOutputDevice {
                name: "auto".to_string(),
                description: "Autoselect device".to_string(),
            },
            AudioOutputDevice {
                name: "alsa/hw:CARD=DAC,DEV=0".to_string(),
                description: "USB DAC".to_string(),
            },
            AudioOutputDevice {
                name: "pipewire/hdmi".to_string(),
                description: "HDMI Audio".to_string(),
            },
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
            app.last_auto_eq_device.as_deref(),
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
        assert_eq!(app.last_auto_eq_device.as_deref(), Some("pipewire/hdmi"));
        assert!(app.config.eq_enabled);
        assert_eq!(
            app.config.eq_bands_db,
            [2.5, 1.0, 0.0, -0.5, 1.5, 0.0, 0.0, 0.0, 0.0, 0.0]
        );

        // Stepping to auto (bound to Flat) disables EQ.
        app.step_audio_device(true);
        assert_eq!(app.config.audio_device, "auto");
        assert_eq!(app.last_auto_eq_device.as_deref(), Some("auto"));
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
            app.last_lyrics_export_key.as_deref(),
            Some("test-track-1|Synced|2|Some(0)|false|false|200")
        );

        // Negative offset shifts effective lyrics clock forward (`9.9 - (-200ms) = 10.1s` -> line 1).
        app.step_lyrics_offset(-400);
        assert_eq!(app.lyrics_offset_ms, -200);
        assert_eq!(
            app.last_lyrics_export_key.as_deref(),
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
}
