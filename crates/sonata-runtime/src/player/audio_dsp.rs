//! Stateful Equalizer, normalization, device auto-EQ, audio device routing, and bit-transparent DSP controller.
//!
//! 1. **Preset & Band Control (`AudioDspController`)**: owns `active_eq_preset` and `last_auto_eq_device`
//!    to resolve, cycle, adjust, save, and delete built-in and custom 10-band EQ presets.
//! 2. **Device Routing & Exclusive Bit-Perfect Mode**: selects output devices, toggles exclusive mode
//!    with hardware DAC recommendation and `exclusive_supported` notices, and applies per-device Auto-EQ.
//! 3. **Bit-Transparent DSP**: unifies `compute_bit_transparent_dsp` consistently with `PlaybackSession`
//!    and `mpv` exclusive DSP bypass.

use crate::config::{
    detect_eq_preset, migrate_eq_bands_5_to_10, resolve_builtin_eq_preset_bands,
    sanitize_audio_device, sanitize_crossfade_secs, sanitize_eq_bands, sanitize_eq_preamp_db,
    AppConfig, EqPreset, NormalizationMode, DEFAULT_AUDIO_DEVICE, EQ_BAND_COUNT, EQ_MAX_DB,
    EQ_MIN_DB,
};
use crate::i18n::{strings, AppLanguage};
use crate::player::mpv::{
    audio_backend_supports_exclusive, is_bit_transparent_dsp, recommend_bit_perfect_device,
    AudioOutputDevice,
};
use crate::player::session::{AudioPipelineTelemetry, SessionCommand};

/// Resolved equalizer preset identity matching the active 10-band EQ curve.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum SelectedEqPreset {
    Builtin(EqPreset),
    Custom(String),
}

/// Structured mutation outcome returned by [`AudioDspController`] for client dispatch.
#[derive(Default)]
pub struct DspUpdateOutcome {
    pub commands: Vec<SessionCommand>,
    pub status_line: Option<String>,
    pub persist_now: bool,
    pub config_dirty: bool,
    pub refresh_bit_transparent: bool,
}

/// Outcome of saving or deleting a custom equalizer preset.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CustomEqPresetOutcome {
    pub ok: bool,
    pub status_line: String,
    pub persist_now: bool,
    pub saved_name: Option<String>,
}

/// Outcome of binding, unbinding, or cycling a per-device Auto-EQ profile.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DeviceEqBindOutcome {
    pub changed: bool,
    pub is_binding: bool,
    pub sanitized_device: String,
    pub status_line: String,
    pub should_apply_auto_eq: bool,
}

fn eq_curves_match(a: &[f32; EQ_BAND_COUNT], b: &[f32; EQ_BAND_COUNT]) -> bool {
    a.iter().zip(b.iter()).all(|(x, y)| (x - y).abs() < 0.05)
}

/// Owns equalizer preset tracking and per-device Auto-EQ deduplication across Desktop and TUI.
#[derive(Debug, Clone, Default)]
pub struct AudioDspController {
    last_auto_eq_device: Option<String>,
    active_eq_preset: Option<String>,
}

impl AudioDspController {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn last_auto_eq_device(&self) -> Option<&str> {
        self.last_auto_eq_device.as_deref()
    }

    pub fn clear_last_auto_eq_device(&mut self) {
        self.last_auto_eq_device = None;
    }

    pub fn active_eq_preset(&self) -> Option<&str> {
        self.active_eq_preset.as_deref()
    }

    /// Computes whether all software DSP stages are transparent or bypassed.
    ///
    /// Consistent with `PlaybackSession::sync_effective_dsp_to_driver` and `build_mpv_spawn_args`,
    /// enabling `config.audio_exclusive` bypasses all software DSP stages regardless of backend
    /// `exclusive_supported` (which is tracked independently by `AudioPipelineTelemetry::bit_perfect_state`).
    pub fn compute_bit_transparent_dsp(
        config: &AppConfig,
        video_mode: bool,
        playback_speed: f64,
    ) -> bool {
        if config.audio_exclusive {
            return true;
        }
        let effective_crossfade = if video_mode {
            0
        } else {
            sanitize_crossfade_secs(config.crossfade_secs)
        };
        let effective_automix = !video_mode && config.automix_enabled;
        is_bit_transparent_dsp(
            config.skip_silence,
            video_mode,
            config.eq_enabled,
            &config.eq_bands_db,
            config.eq_preamp_db,
            config.normalization_mode,
            playback_speed,
            effective_crossfade,
            effective_automix,
        )
    }

    /// Returns the sanitized effective active audio output device ID.
    pub fn effective_active_audio_device(
        config: &AppConfig,
        audio_pipeline: &AudioPipelineTelemetry,
    ) -> String {
        let pipeline_dev = audio_pipeline.active_device.trim();
        if !pipeline_dev.is_empty() {
            sanitize_audio_device(pipeline_dev)
        } else {
            sanitize_audio_device(&config.audio_device)
        }
    }

    /// Resolves a human-readable localized label for `device_id` using discovered `audio_devices`.
    pub fn audio_device_label(
        audio_devices: &[AudioOutputDevice],
        device_id: &str,
        lang: AppLanguage,
    ) -> String {
        let s = strings(lang);
        let sanitized = sanitize_audio_device(device_id);
        if sanitized == DEFAULT_AUDIO_DEVICE {
            return s.output_device_auto.to_string();
        }
        audio_devices
            .iter()
            .find(|d| d.name == sanitized)
            .map(|d| d.description.clone())
            .unwrap_or(sanitized)
    }

    /// Resolves the localized display name for a built-in preset or returns the custom preset name.
    pub fn display_eq_preset_name(canonical: &str, lang: AppLanguage) -> String {
        let trimmed = canonical.trim();
        for preset in EqPreset::BUILTIN {
            if preset.label().eq_ignore_ascii_case(trimmed) {
                return preset.label_for(lang).to_string();
            }
        }
        trimmed.to_string()
    }

    /// Resolves which built-in or custom preset matches `config.eq_bands_db`, preferring
    /// `self.active_eq_preset` when curves still match.
    pub fn resolve_selected_eq_preset(&self, config: &AppConfig) -> Option<SelectedEqPreset> {
        let current = sanitize_eq_bands(config.eq_bands_db);
        if let Some(ref active_name) = self.active_eq_preset {
            if let Some(bands) = config.resolve_eq_preset_bands(active_name) {
                if eq_curves_match(&current, &bands) {
                    if resolve_builtin_eq_preset_bands(active_name).is_some() {
                        return Some(SelectedEqPreset::Builtin(detect_eq_preset(&bands)));
                    }
                    if let Some(canonical) = config.canonical_eq_preset_name(active_name) {
                        return Some(SelectedEqPreset::Custom(canonical));
                    }
                }
            }
        }
        let builtin = detect_eq_preset(&current);
        if builtin != EqPreset::Custom {
            return Some(SelectedEqPreset::Builtin(builtin));
        }
        config
            .custom_eq_presets
            .iter()
            .find(|preset| eq_curves_match(&current, &sanitize_eq_bands(preset.bands_db)))
            .map(|preset| SelectedEqPreset::Custom(preset.name.clone()))
    }

    /// Returns the localized label for the currently active EQ preset (or `"Custom"`).
    pub fn current_eq_preset_label(&self, config: &AppConfig) -> String {
        match self.resolve_selected_eq_preset(config) {
            Some(SelectedEqPreset::Builtin(preset)) => {
                preset.label_for(config.language).to_string()
            }
            Some(SelectedEqPreset::Custom(name)) => name,
            None => EqPreset::Custom.label_for(config.language).to_string(),
        }
    }

    /// Applies 10-band equalizer state to `config` and emits `SessionCommand::SetEqualizer`.
    pub fn apply_equalizer(
        &mut self,
        config: &mut AppConfig,
        enabled: bool,
        bands_db: [f32; EQ_BAND_COUNT],
        persist: bool,
    ) -> DspUpdateOutcome {
        let sanitized = sanitize_eq_bands(bands_db);
        config.eq_enabled = enabled;
        config.eq_bands_db = sanitized;
        if let Some(ref active) = self.active_eq_preset {
            if !config
                .resolve_eq_preset_bands(active)
                .is_some_and(|b| eq_curves_match(&sanitized, &b))
            {
                self.active_eq_preset = None;
            }
        }
        let status_line = if persist {
            let lang = config.language;
            let s = strings(lang);
            Some(if enabled {
                let label = self
                    .resolve_selected_eq_preset(config)
                    .map(|sel| match sel {
                        SelectedEqPreset::Builtin(p) => p.label_for(lang).to_string(),
                        SelectedEqPreset::Custom(n) => n,
                    })
                    .unwrap_or_else(|| detect_eq_preset(&sanitized).label_for(lang).to_string());
                format!("{}: {}", s.equalizer, label)
            } else {
                format!("{}: {}", s.equalizer, s.disabled)
            })
        } else {
            None
        };
        DspUpdateOutcome {
            commands: vec![SessionCommand::SetEqualizer {
                enabled,
                bands_db: sanitized,
            }],
            status_line,
            persist_now: persist,
            config_dirty: persist,
            refresh_bit_transparent: true,
        }
    }

    /// Toggles `config.eq_enabled` while preserving bands.
    pub fn toggle_equalizer(&mut self, config: &mut AppConfig) -> DspUpdateOutcome {
        let next_enabled = !config.eq_enabled;
        let mut outcome = self.apply_equalizer(config, next_enabled, config.eq_bands_db, true);
        let s = strings(config.language);
        outcome.status_line = Some(format!(
            "{}: {}",
            s.equalizer,
            if next_enabled { s.enabled } else { s.disabled }
        ));
        outcome
    }

    /// Sets a single EQ band (`0..10`) to `db`, clamping within `[-12.0, 12.0]`.
    pub fn set_eq_band(
        &mut self,
        config: &mut AppConfig,
        band: usize,
        db: f32,
        persist: bool,
    ) -> Option<DspUpdateOutcome> {
        if band >= EQ_BAND_COUNT || !db.is_finite() {
            return None;
        }
        let mut bands = sanitize_eq_bands(config.eq_bands_db);
        bands[band] = db.clamp(EQ_MIN_DB, EQ_MAX_DB);
        self.active_eq_preset = None;
        let mut outcome = self.apply_equalizer(config, config.eq_enabled, bands, persist);
        outcome.config_dirty = true;
        Some(outcome)
    }

    /// Adjusts a single EQ band (`0..10`) by `delta_db`, clamping within `[-12.0, 12.0]`.
    pub fn adjust_eq_band(
        &mut self,
        config: &mut AppConfig,
        band: usize,
        delta_db: f32,
    ) -> Option<DspUpdateOutcome> {
        if band >= EQ_BAND_COUNT || !delta_db.is_finite() {
            return None;
        }
        let bands = sanitize_eq_bands(config.eq_bands_db);
        self.set_eq_band(config, band, bands[band] + delta_db, false)
    }

    /// Cycles forward or backward through built-in presets followed by saved custom presets.
    pub fn cycle_eq_preset(&mut self, config: &mut AppConfig, forward: bool) -> DspUpdateOutcome {
        let mut presets: Vec<(String, [f32; EQ_BAND_COUNT])> =
            Vec::with_capacity(EqPreset::BUILTIN.len() + config.custom_eq_presets.len());
        for preset in EqPreset::BUILTIN {
            presets.push((
                preset.label().to_string(),
                preset.bands_db().unwrap_or([0.0; EQ_BAND_COUNT]),
            ));
        }
        for custom in &config.custom_eq_presets {
            presets.push((custom.name.clone(), sanitize_eq_bands(custom.bands_db)));
        }
        let len = presets.len();
        let cur_idx = match self.resolve_selected_eq_preset(config) {
            Some(SelectedEqPreset::Builtin(builtin)) => EqPreset::BUILTIN
                .iter()
                .position(|p| *p == builtin)
                .unwrap_or(0),
            Some(SelectedEqPreset::Custom(name)) => config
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
        let mut outcome = self.apply_equalizer(config, config.eq_enabled, bands, true);
        let s = strings(config.language);
        outcome.status_line = Some(format!(
            "{}: {}",
            s.equalizer,
            Self::display_eq_preset_name(&canonical_name, config.language)
        ));
        outcome
    }

    /// Resets the 10-band EQ curve to flat (`0.0` dB across all bands).
    pub fn reset_eq_flat(&mut self, config: &mut AppConfig) -> DspUpdateOutcome {
        let bands = [0.0; EQ_BAND_COUNT];
        self.active_eq_preset = Some("Flat".to_string());
        let mut outcome = self.apply_equalizer(config, config.eq_enabled, bands, true);
        let s = strings(config.language);
        outcome.status_line = Some(format!("{}: {}", s.equalizer, s.eq_preset_flat));
        outcome
    }

    /// Selects a saved custom preset by index if present.
    pub fn select_custom_eq_preset(
        &mut self,
        config: &mut AppConfig,
        idx: usize,
    ) -> Option<DspUpdateOutcome> {
        let preset = config.custom_eq_presets.get(idx).cloned()?;
        self.active_eq_preset = Some(preset.name.clone());
        let mut outcome = self.apply_equalizer(
            config,
            config.eq_enabled,
            sanitize_eq_bands(preset.bands_db),
            true,
        );
        let s = strings(config.language);
        outcome.status_line = Some(format!(
            "{}: {}",
            s.equalizer,
            Self::display_eq_preset_name(&preset.name, config.language)
        ));
        Some(outcome)
    }

    /// Saves or updates a custom 10-band EQ preset under `name`, protecting built-in names.
    pub fn save_custom_eq_preset(
        &mut self,
        config: &mut AppConfig,
        name: &str,
        bands_db: [f32; EQ_BAND_COUNT],
    ) -> CustomEqPresetOutcome {
        let s = strings(config.language);
        match config.upsert_custom_eq_preset(name, bands_db) {
            Some(saved) => {
                self.active_eq_preset = Some(saved.name.clone());
                CustomEqPresetOutcome {
                    ok: true,
                    status_line: format!("{}: {}", s.eq_preset_saved, saved.name),
                    persist_now: true,
                    saved_name: Some(saved.name),
                }
            }
            None => CustomEqPresetOutcome {
                ok: false,
                status_line: s.eq_preset_invalid_name.to_string(),
                persist_now: false,
                saved_name: None,
            },
        }
    }

    /// Deletes a named custom EQ preset while protecting built-in presets and `"Custom"`.
    pub fn delete_custom_eq_preset(
        &mut self,
        config: &mut AppConfig,
        name: &str,
    ) -> CustomEqPresetOutcome {
        let s = strings(config.language);
        let trimmed = name.trim();
        if resolve_builtin_eq_preset_bands(trimmed).is_some()
            || trimmed.eq_ignore_ascii_case("Custom")
        {
            return CustomEqPresetOutcome {
                ok: false,
                status_line: s.eq_preset_delete_builtin_err.to_string(),
                persist_now: false,
                saved_name: None,
            };
        }
        if config.delete_custom_eq_preset(trimmed) {
            if self
                .active_eq_preset
                .as_deref()
                .is_some_and(|active| active.eq_ignore_ascii_case(trimmed))
            {
                self.active_eq_preset = None;
            }
            CustomEqPresetOutcome {
                ok: true,
                status_line: format!("{}: {trimmed}", s.eq_preset_deleted),
                persist_now: true,
                saved_name: None,
            }
        } else {
            CustomEqPresetOutcome {
                ok: false,
                status_line: s.eq_preset_not_found.to_string(),
                persist_now: false,
                saved_name: None,
            }
        }
    }

    /// Deletes whichever custom EQ preset is currently active/matched.
    pub fn delete_selected_custom_eq_preset(
        &mut self,
        config: &mut AppConfig,
    ) -> CustomEqPresetOutcome {
        let s = strings(config.language);
        match self.resolve_selected_eq_preset(config) {
            Some(SelectedEqPreset::Builtin(_)) => CustomEqPresetOutcome {
                ok: false,
                status_line: s.eq_preset_delete_builtin_err.to_string(),
                persist_now: false,
                saved_name: None,
            },
            Some(SelectedEqPreset::Custom(name)) => self.delete_custom_eq_preset(config, &name),
            None => CustomEqPresetOutcome {
                ok: false,
                status_line: s.eq_preset_not_found.to_string(),
                persist_now: false,
                saved_name: None,
            },
        }
    }

    /// Applies equalizer preamp gain in dB (`-12.0..=12.0`) and emits `SetEqualizerPreamp`.
    pub fn apply_equalizer_preamp(
        &self,
        config: &mut AppConfig,
        preamp_db: f32,
        persist: bool,
    ) -> DspUpdateOutcome {
        let sanitized = sanitize_eq_preamp_db(preamp_db);
        config.eq_preamp_db = sanitized;
        let status_line = if persist {
            let s = strings(config.language);
            Some(format!("{}: {:+.1} dB", s.eq_preamp, sanitized))
        } else {
            None
        };
        DspUpdateOutcome {
            commands: vec![SessionCommand::SetEqualizerPreamp(sanitized)],
            status_line,
            persist_now: persist,
            config_dirty: persist,
            refresh_bit_transparent: true,
        }
    }

    /// Resolves Sonata Connect EQ bands from an optional preset name or band array (supporting 5->10 migration).
    pub fn resolve_connect_eq_bands(
        &mut self,
        config: &AppConfig,
        preset: Option<&str>,
        bands_db: Option<&[f32]>,
    ) -> [f32; EQ_BAND_COUNT] {
        if let Some(raw_preset) = preset.map(str::trim).filter(|p| !p.is_empty()) {
            if let Some(resolved) = config.resolve_eq_preset_bands(raw_preset) {
                self.active_eq_preset = Some(
                    config
                        .canonical_eq_preset_name(raw_preset)
                        .unwrap_or_else(|| raw_preset.to_string()),
                );
                return resolved;
            }
        }
        if let Some(raw_bands) = bands_db.filter(|b| !b.is_empty()) {
            self.active_eq_preset = None;
            return migrate_eq_bands_5_to_10(raw_bands);
        }
        sanitize_eq_bands(config.eq_bands_db)
    }

    /// Pure Connect EQ resolution without mutating controller preset state.
    pub fn resolve_connect_eq_bands_stateless(
        config: &AppConfig,
        preset: Option<&str>,
        bands_db: Option<&[f32]>,
    ) -> [f32; EQ_BAND_COUNT] {
        if let Some(raw_preset) = preset.map(str::trim).filter(|p| !p.is_empty()) {
            if let Some(resolved) = config.resolve_eq_preset_bands(raw_preset) {
                return resolved;
            }
        }
        if let Some(raw_bands) = bands_db.filter(|b| !b.is_empty()) {
            return migrate_eq_bands_5_to_10(raw_bands);
        }
        sanitize_eq_bands(config.eq_bands_db)
    }

    /// Applies loudness normalization `mode` and emits `SessionCommand::SetNormalizationMode`.
    pub fn apply_normalization(
        &self,
        config: &mut AppConfig,
        mode: NormalizationMode,
    ) -> DspUpdateOutcome {
        config.normalization_mode = mode;
        let s = strings(config.language);
        DspUpdateOutcome {
            commands: vec![SessionCommand::SetNormalizationMode(mode)],
            status_line: Some(format!(
                "{}: {}",
                s.normalization,
                mode.label_for(config.language)
            )),
            persist_now: true,
            config_dirty: true,
            refresh_bit_transparent: true,
        }
    }

    /// Steps through loudness normalization modes forward or backward.
    pub fn step_normalization(&self, config: &mut AppConfig, forward: bool) -> DspUpdateOutcome {
        let next = if forward {
            config.normalization_mode.next()
        } else {
            config.normalization_mode.prev()
        };
        self.apply_normalization(config, next)
    }

    /// Enables or disables per-device Auto-EQ, clearing device deduplication cache.
    pub fn set_device_auto_eq_enabled(
        &mut self,
        config: &mut AppConfig,
        enabled: bool,
    ) -> DspUpdateOutcome {
        config.device_auto_eq_enabled = enabled;
        self.last_auto_eq_device = None;
        let s = strings(config.language);
        DspUpdateOutcome {
            commands: Vec::new(),
            status_line: Some(if enabled {
                s.device_auto_eq_enabled_notice.to_string()
            } else {
                s.device_auto_eq_disabled_notice.to_string()
            }),
            persist_now: true,
            config_dirty: true,
            refresh_bit_transparent: false,
        }
    }

    /// Binds or unbinds an output device to an EQ preset name.
    pub fn set_device_eq_profile(
        &mut self,
        config: &mut AppConfig,
        audio_devices: &[AudioOutputDevice],
        device: &str,
        preset: Option<&str>,
    ) -> DeviceEqBindOutcome {
        let lang = config.language;
        let s = strings(lang);
        let trimmed_device = device.trim();
        let sanitized_device = sanitize_audio_device(trimmed_device);
        let is_binding = preset.map(str::trim).is_some_and(|p| !p.is_empty());
        if !config.set_device_eq_profile(trimmed_device, preset) {
            return DeviceEqBindOutcome {
                changed: false,
                is_binding,
                sanitized_device,
                status_line: s.device_eq_bind_failed.to_string(),
                should_apply_auto_eq: false,
            };
        }
        let dev_label = Self::audio_device_label(audio_devices, trimmed_device, lang);
        let status_line = if let Some(bound_name) = config.device_eq_profiles.get(trimmed_device) {
            format!(
                "{}: {} -> {}",
                s.device_eq_bound_notice,
                dev_label,
                Self::display_eq_preset_name(bound_name, lang)
            )
        } else {
            format!("{}: {}", s.device_eq_unbound_notice, dev_label)
        };
        DeviceEqBindOutcome {
            changed: true,
            is_binding,
            sanitized_device,
            status_line,
            should_apply_auto_eq: is_binding && config.device_auto_eq_enabled,
        }
    }

    /// Cycles the EQ preset binding for `active_device` (`None` -> built-ins -> custom presets).
    pub fn cycle_device_eq_binding(
        &mut self,
        config: &mut AppConfig,
        audio_devices: &[AudioOutputDevice],
        active_device: &str,
        forward: bool,
    ) -> DeviceEqBindOutcome {
        let device_id = sanitize_audio_device(active_device);
        let mut candidates: Vec<Option<String>> =
            Vec::with_capacity(1 + EqPreset::BUILTIN.len() + config.custom_eq_presets.len());
        candidates.push(None);
        for preset in EqPreset::BUILTIN {
            let canonical = config
                .canonical_eq_preset_name(preset.label())
                .unwrap_or_else(|| preset.label().to_string());
            candidates.push(Some(canonical));
        }
        for custom in &config.custom_eq_presets {
            candidates.push(Some(custom.name.clone()));
        }
        let current_bound = config
            .device_eq_profiles
            .get(&device_id)
            .and_then(|name| config.canonical_eq_preset_name(name));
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
        let next_binding = candidates[next_idx].clone();
        self.set_device_eq_profile(config, audio_devices, &device_id, next_binding.as_deref())
    }

    /// Applies Auto-EQ for `active_device` if enabled and changed since the previous application.
    pub fn resolve_and_apply_device_auto_eq(
        &mut self,
        config: &mut AppConfig,
        audio_devices: &[AudioOutputDevice],
        active_device: &str,
    ) -> Option<DspUpdateOutcome> {
        let device_id = sanitize_audio_device(active_device);
        if self.last_auto_eq_device.as_deref() == Some(device_id.as_str()) {
            return None;
        }
        self.last_auto_eq_device = Some(device_id.clone());
        let (preset_name, bands_db, should_enable_eq) =
            config.resolve_auto_eq_for_device(&device_id)?;
        let sanitized = sanitize_eq_bands(bands_db);
        self.active_eq_preset = Some(preset_name.clone());
        config.eq_enabled = should_enable_eq;
        config.eq_bands_db = sanitized;
        let lang = config.language;
        let s = strings(lang);
        let preset_label = Self::display_eq_preset_name(&preset_name, lang);
        let dev_label = Self::audio_device_label(audio_devices, &device_id, lang);
        Some(DspUpdateOutcome {
            commands: vec![SessionCommand::SetEqualizer {
                enabled: should_enable_eq,
                bands_db: sanitized,
            }],
            status_line: Some(format!(
                "{}: {} ({})",
                s.device_auto_eq_applied, preset_label, dev_label
            )),
            persist_now: true,
            config_dirty: true,
            refresh_bit_transparent: true,
        })
    }

    /// Selects `device`, updates `config` and `audio_pipeline`, and applies per-device Auto-EQ if bound.
    pub fn apply_audio_device(
        &mut self,
        config: &mut AppConfig,
        audio_pipeline: &mut AudioPipelineTelemetry,
        audio_devices: &[AudioOutputDevice],
        device: &str,
    ) -> DspUpdateOutcome {
        let sanitized = sanitize_audio_device(device);
        config.audio_device = sanitized.clone();
        audio_pipeline.configured_device = sanitized.clone();
        audio_pipeline.active_device = sanitized.clone();
        audio_pipeline.device_fallback_active = false;
        audio_pipeline.exclusive_supported =
            audio_backend_supports_exclusive(&sanitized, audio_pipeline.current_ao.as_deref());

        let lang = config.language;
        let s = strings(lang);
        let label = Self::audio_device_label(audio_devices, &sanitized, lang);
        let mut status_line = format!("{}: {}", s.output_device, label);
        let mut commands = vec![SessionCommand::SetAudioDevice(sanitized.clone())];
        let mut refresh_bit_transparent = false;

        if let Some(auto_eq) =
            self.resolve_and_apply_device_auto_eq(config, audio_devices, &sanitized)
        {
            commands.extend(auto_eq.commands);
            if let Some(auto_status) = auto_eq.status_line {
                status_line = auto_status;
            }
            refresh_bit_transparent |= auto_eq.refresh_bit_transparent;
        }

        DspUpdateOutcome {
            commands,
            status_line: Some(status_line),
            persist_now: true,
            config_dirty: true,
            refresh_bit_transparent,
        }
    }

    /// Cycles through discovered `audio_devices` (or refreshes when none are cached yet).
    pub fn step_audio_device(
        &mut self,
        config: &mut AppConfig,
        audio_pipeline: &mut AudioPipelineTelemetry,
        audio_devices: &[AudioOutputDevice],
        forward: bool,
    ) -> DspUpdateOutcome {
        let s = strings(config.language);
        if audio_devices.is_empty() {
            let label =
                Self::audio_device_label(audio_devices, &config.audio_device, config.language);
            return DspUpdateOutcome {
                commands: vec![SessionCommand::RefreshAudioDevices],
                status_line: Some(format!("{}: {label}", s.output_device)),
                persist_now: false,
                config_dirty: false,
                refresh_bit_transparent: false,
            };
        }
        let cur_idx = audio_devices
            .iter()
            .position(|d| d.name == config.audio_device);
        let len = audio_devices.len();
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
        let next_dev = audio_devices[next_idx].name.clone();
        self.apply_audio_device(config, audio_pipeline, audio_devices, &next_dev)
    }

    /// Enables or disables Exclusive Mode, clearing DAC contention notices and reporting
    /// unsupported backends consistently.
    pub fn apply_audio_exclusive(
        &self,
        config: &mut AppConfig,
        audio_pipeline: &mut AudioPipelineTelemetry,
        enabled: bool,
    ) -> DspUpdateOutcome {
        config.audio_exclusive = enabled;
        audio_pipeline.audio_exclusive = enabled;
        audio_pipeline.dac_contention_notice = None;
        let s = strings(config.language);
        let status_line = if enabled && !audio_pipeline.exclusive_supported {
            format!(
                "{}: {} — {}",
                s.exclusive_mode, s.enabled, s.exclusive_unsupported_notice
            )
        } else {
            format!(
                "{}: {}",
                s.exclusive_mode,
                if enabled { s.enabled } else { s.disabled }
            )
        };
        DspUpdateOutcome {
            commands: vec![SessionCommand::SetAudioExclusive(enabled)],
            status_line: Some(status_line),
            persist_now: true,
            config_dirty: true,
            refresh_bit_transparent: true,
        }
    }

    /// One-click Bit-Perfect Mode toggle: selects the best direct hardware DAC when enabling
    /// (if available and different from the current device), then toggles Exclusive Mode.
    pub fn toggle_bit_perfect_mode(
        &mut self,
        config: &mut AppConfig,
        audio_pipeline: &mut AudioPipelineTelemetry,
        audio_devices: &[AudioOutputDevice],
    ) -> DspUpdateOutcome {
        let enable = !config.audio_exclusive;
        let mut commands = Vec::new();
        if enable {
            if let Some(best_device) =
                recommend_bit_perfect_device(audio_devices, &config.audio_device)
            {
                let sanitized_best = sanitize_audio_device(&best_device);
                if sanitized_best != sanitize_audio_device(&config.audio_device) {
                    let dev_outcome = self.apply_audio_device(
                        config,
                        audio_pipeline,
                        audio_devices,
                        &sanitized_best,
                    );
                    commands.extend(dev_outcome.commands);
                }
            }
        }
        let excl_outcome = self.apply_audio_exclusive(config, audio_pipeline, enable);
        commands.extend(excl_outcome.commands);
        DspUpdateOutcome {
            commands,
            status_line: excl_outcome.status_line,
            persist_now: true,
            config_dirty: true,
            refresh_bit_transparent: true,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn compute_bit_transparent_dsp_respects_exclusive_bypass_and_video_mode() {
        let mut cfg = AppConfig::default();
        assert!(AudioDspController::compute_bit_transparent_dsp(
            &cfg, false, 1.0
        ));
        assert!(AudioDspController::compute_bit_transparent_dsp(
            &cfg, true, 1.0
        ));

        cfg.skip_silence = true;
        assert!(!AudioDspController::compute_bit_transparent_dsp(
            &cfg, false, 1.0
        ));
        assert!(AudioDspController::compute_bit_transparent_dsp(
            &cfg, true, 1.0
        ));

        cfg.eq_enabled = true;
        cfg.eq_bands_db = [2.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0];
        assert!(!AudioDspController::compute_bit_transparent_dsp(
            &cfg, true, 1.0
        ));

        cfg.eq_bands_db = [0.0; EQ_BAND_COUNT];
        assert!(AudioDspController::compute_bit_transparent_dsp(
            &cfg, true, 1.0
        ));
        assert!(!AudioDspController::compute_bit_transparent_dsp(
            &cfg, false, 1.0
        ));

        cfg.normalization_mode = NormalizationMode::ReplayGainTrack;
        assert!(!AudioDspController::compute_bit_transparent_dsp(
            &cfg, true, 1.0
        ));

        // Exclusive mode always bypasses software DSP stages consistently with SessionActor.
        cfg.crossfade_secs = 4;
        cfg.automix_enabled = true;
        cfg.audio_exclusive = true;
        assert!(AudioDspController::compute_bit_transparent_dsp(
            &cfg, false, 1.5
        ));
    }

    #[test]
    fn custom_eq_presets_save_cycle_delete_and_connect_resolution() {
        let mut dsp = AudioDspController::new();
        let mut cfg = AppConfig::default();

        // Reject invalid and reserved preset names.
        assert!(
            !dsp.save_custom_eq_preset(&mut cfg, "   ", [0.0; EQ_BAND_COUNT])
                .ok
        );
        assert!(
            !dsp.save_custom_eq_preset(&mut cfg, "Flat", [0.0; EQ_BAND_COUNT])
                .ok
        );
        assert!(
            !dsp.save_custom_eq_preset(&mut cfg, "Custom", [0.0; EQ_BAND_COUNT])
                .ok
        );

        // Band adjustment clears active preset and clamps values.
        let adj = dsp.adjust_eq_band(&mut cfg, 0, 18.0).expect("valid band");
        assert!(adj.config_dirty);
        assert_eq!(cfg.eq_bands_db[0], EQ_MAX_DB);
        assert!(dsp.active_eq_preset().is_none());

        let saved_bands = cfg.eq_bands_db;
        let saved = dsp.save_custom_eq_preset(&mut cfg, "  Warm Studio  ", saved_bands);
        assert!(saved.ok);
        assert_eq!(saved.saved_name.as_deref(), Some("Warm Studio"));
        assert_eq!(dsp.current_eq_preset_label(&cfg), "Warm Studio");

        // Cycle forward wraps to Flat, backward wraps back to Warm Studio.
        dsp.cycle_eq_preset(&mut cfg, true);
        assert_eq!(cfg.eq_bands_db, EqPreset::Flat.bands_db().unwrap());
        dsp.cycle_eq_preset(&mut cfg, false);
        assert_eq!(dsp.current_eq_preset_label(&cfg), "Warm Studio");

        // Built-ins cannot be deleted.
        dsp.cycle_eq_preset(&mut cfg, true);
        assert!(!dsp.delete_selected_custom_eq_preset(&mut cfg).ok);

        // Custom preset deletes cleanly.
        dsp.cycle_eq_preset(&mut cfg, false);
        assert!(dsp.delete_selected_custom_eq_preset(&mut cfg).ok);
        assert!(cfg.custom_eq_presets.is_empty());

        // Connect EQ resolution supports named presets and 5->10 band migration.
        let bass = dsp.resolve_connect_eq_bands(&cfg, Some("Bass Boost"), None);
        assert_eq!(bass, EqPreset::BassBoost.bands_db().unwrap());
        assert_eq!(dsp.active_eq_preset(), Some("Bass Boost"));
        let migrated =
            dsp.resolve_connect_eq_bands(&cfg, None, Some(&[18.0, -15.0, 0.0, 2.0, 1.0]));
        assert_eq!(migrated[0], 12.0);
        assert!(dsp.active_eq_preset().is_none());
    }

    #[test]
    fn device_auto_eq_and_exclusive_bit_perfect_flow() {
        let mut dsp = AudioDspController::new();
        let mut cfg = AppConfig::default();
        let devices = vec![
            AudioOutputDevice::new("auto", "Autoselect device"),
            AudioOutputDevice::new("pipewire/alsa_output.pci", "PipeWire Built-in Audio"),
            AudioOutputDevice::new("alsa/hw:CARD=DAC,DEV=0", "USB Audio DAC"),
        ];
        let mut pipeline = AudioPipelineTelemetry {
            configured_device: "auto".to_string(),
            active_device: "auto".to_string(),
            exclusive_supported: false,
            ..Default::default()
        };

        // Bind custom EQ to USB DAC.
        assert!(
            dsp.save_custom_eq_preset(
                &mut cfg,
                "DAC Tune",
                [3.0, 1.0, 0.0, 0.0, 1.5, 0.0, 0.0, 0.0, 0.0, 0.0],
            )
            .ok
        );
        let bind = dsp.set_device_eq_profile(
            &mut cfg,
            &devices,
            "alsa/hw:CARD=DAC,DEV=0",
            Some("DAC Tune"),
        );
        assert!(bind.changed && bind.is_binding && bind.should_apply_auto_eq);

        // Toggle bit-perfect mode recommends hardware DAC, applies Auto-EQ, and enables exclusive.
        let bp = dsp.toggle_bit_perfect_mode(&mut cfg, &mut pipeline, &devices);
        assert_eq!(cfg.audio_device, "alsa/hw:CARD=DAC,DEV=0");
        assert!(cfg.audio_exclusive);
        assert!(pipeline.exclusive_supported);
        assert!(cfg.eq_enabled);
        assert_eq!(dsp.last_auto_eq_device(), Some("alsa/hw:CARD=DAC,DEV=0"));
        assert!(bp.commands.iter().any(
            |c| matches!(c, SessionCommand::SetAudioDevice(d) if d == "alsa/hw:CARD=DAC,DEV=0")
        ));
        assert!(bp
            .commands
            .iter()
            .any(|c| matches!(c, SessionCommand::SetAudioExclusive(true))));

        // Same-device Auto-EQ deduplicates without overwriting manual tweaks.
        let _ = dsp.adjust_eq_band(&mut cfg, 2, 2.0);
        assert!(dsp
            .resolve_and_apply_device_auto_eq(&mut cfg, &devices, "alsa/hw:CARD=DAC,DEV=0")
            .is_none());
        assert!((cfg.eq_bands_db[2] - 2.0).abs() < 1e-4);

        // Exclusive toggle on unsupported backend surfaces unsupported notice while keeping DSP bypassed.
        let _ = dsp.apply_audio_device(
            &mut cfg,
            &mut pipeline,
            &devices,
            "pipewire/alsa_output.pci",
        );
        assert!(!pipeline.exclusive_supported);
        let excl = dsp.apply_audio_exclusive(&mut cfg, &mut pipeline, true);
        let s = strings(cfg.language);
        assert!(excl
            .status_line
            .as_deref()
            .is_some_and(|line| line.contains(s.exclusive_unsupported_notice)));
        assert!(AudioDspController::compute_bit_transparent_dsp(
            &cfg, false, 1.0
        ));
    }
}
