//! Equalizer, loudness normalization, audio device routing, and bit-transparent DSP state helpers.
//!
//! 1. **Pure State Helpers**: `compute_bit_transparent_dsp`, `apply_equalizer_state`, `resolve_connect_eq_bands`,
//!    `apply_normalization_state`, `save_custom_eq_preset_state`, `delete_custom_eq_preset_state`,
//!    `set_device_auto_eq_enabled_state`, `set_device_eq_profile_state`, and `resolve_and_apply_device_auto_eq`.
//! 2. **Engine Command Bridge**: forwards sanitized DSP and output-device commands to `PlaybackSession`.

use super::BackendEngine;
use sonata_runtime::config::{
    detect_eq_preset, migrate_eq_bands_5_to_10, resolve_builtin_eq_preset_bands,
    sanitize_audio_device, sanitize_crossfade_secs, sanitize_eq_bands, sanitize_eq_preamp_db,
    AppConfig, NormalizationMode, DEFAULT_AUDIO_DEVICE, EQ_BAND_COUNT,
};
use sonata_runtime::player::mpv::{
    audio_backend_supports_exclusive, is_bit_transparent_dsp, recommend_bit_perfect_device,
};
use sonata_runtime::player::SessionCommand;

pub(crate) fn compute_bit_transparent_dsp(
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

pub(crate) fn apply_equalizer_state(
    config: &mut AppConfig,
    config_dirty: &mut bool,
    status_line: &mut String,
    lang: sonata_runtime::i18n::AppLanguage,
    enabled: bool,
    bands_db: [f32; EQ_BAND_COUNT],
    persist: bool,
) -> [f32; EQ_BAND_COUNT] {
    let sanitized = sanitize_eq_bands(bands_db);
    config.eq_enabled = enabled;
    config.eq_bands_db = sanitized;
    if persist {
        *config_dirty = true;
        let s = sonata_runtime::i18n::strings(lang);
        *status_line = if enabled {
            format!(
                "{}: {}",
                s.equalizer,
                detect_eq_preset(&sanitized).label_for(lang)
            )
        } else {
            format!("{}: {}", s.equalizer, s.disabled)
        };
    }
    sanitized
}

pub(crate) fn resolve_connect_eq_bands(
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

pub(crate) fn apply_normalization_state(
    config: &mut AppConfig,
    config_dirty: &mut bool,
    status_line: &mut String,
    lang: sonata_runtime::i18n::AppLanguage,
    mode: NormalizationMode,
) {
    config.normalization_mode = mode;
    *config_dirty = true;
    let s = sonata_runtime::i18n::strings(lang);
    *status_line = format!("{}: {}", s.normalization, mode.label_for(lang));
}

pub(crate) fn save_custom_eq_preset_state(
    config: &mut AppConfig,
    status_line: &mut String,
    lang: sonata_runtime::i18n::AppLanguage,
    name: &str,
    bands_db: [f32; EQ_BAND_COUNT],
) -> bool {
    let s = sonata_runtime::i18n::strings(lang);
    match config.upsert_custom_eq_preset(name, bands_db) {
        Some(saved) => {
            *status_line = format!("{}: {}", s.eq_preset_saved, saved.name);
            true
        }
        None => {
            *status_line = s.eq_preset_invalid_name.to_string();
            false
        }
    }
}

pub(crate) fn delete_custom_eq_preset_state(
    config: &mut AppConfig,
    status_line: &mut String,
    lang: sonata_runtime::i18n::AppLanguage,
    name: &str,
) -> bool {
    let s = sonata_runtime::i18n::strings(lang);
    let trimmed = name.trim();
    if resolve_builtin_eq_preset_bands(trimmed).is_some() || trimmed.eq_ignore_ascii_case("Custom")
    {
        *status_line = s.eq_preset_delete_builtin_err.to_string();
        return false;
    }
    if config.delete_custom_eq_preset(trimmed) {
        *status_line = format!("{}: {trimmed}", s.eq_preset_deleted);
        true
    } else {
        *status_line = s.eq_preset_not_found.to_string();
        false
    }
}

pub(crate) fn set_device_auto_eq_enabled_state(
    config: &mut AppConfig,
    last_auto_eq_device: &mut Option<String>,
    status_line: &mut String,
    lang: sonata_runtime::i18n::AppLanguage,
    enabled: bool,
) {
    config.device_auto_eq_enabled = enabled;
    *last_auto_eq_device = None;
    let s = sonata_runtime::i18n::strings(lang);
    *status_line = if enabled {
        s.device_auto_eq_enabled_notice.to_string()
    } else {
        s.device_auto_eq_disabled_notice.to_string()
    };
}

pub(crate) fn set_device_eq_profile_state(
    config: &mut AppConfig,
    status_line: &mut String,
    lang: sonata_runtime::i18n::AppLanguage,
    device: &str,
    preset: Option<&str>,
) -> bool {
    let s = sonata_runtime::i18n::strings(lang);
    let trimmed_device = device.trim();
    if !config.set_device_eq_profile(trimmed_device, preset) {
        *status_line = s.device_eq_bind_failed.to_string();
        return false;
    }
    if let Some(bound_name) = config.device_eq_profiles.get(trimmed_device) {
        *status_line = format!(
            "{}: {} -> {}",
            s.device_eq_bound_notice, trimmed_device, bound_name
        );
    } else {
        *status_line = format!("{}: {}", s.device_eq_unbound_notice, trimmed_device);
    }
    true
}

pub(crate) fn resolve_and_apply_device_auto_eq(
    config: &mut AppConfig,
    last_auto_eq_device: &mut Option<String>,
    status_line: &mut String,
    lang: sonata_runtime::i18n::AppLanguage,
    active_device: &str,
) -> Option<(bool, [f32; EQ_BAND_COUNT])> {
    let device_id = sanitize_audio_device(active_device);
    if last_auto_eq_device.as_deref() == Some(device_id.as_str()) {
        return None;
    }
    *last_auto_eq_device = Some(device_id.clone());
    let (preset_name, bands_db, should_enable_eq) =
        config.resolve_auto_eq_for_device(&device_id)?;
    let sanitized = sanitize_eq_bands(bands_db);
    config.eq_enabled = should_enable_eq;
    config.eq_bands_db = sanitized;
    let s = sonata_runtime::i18n::strings(lang);
    *status_line = format!(
        "{}: {} ({})",
        s.device_auto_eq_applied, preset_name, device_id
    );
    Some((should_enable_eq, sanitized))
}

impl BackendEngine {
    pub(super) fn refresh_bit_transparent_dsp(&mut self) {
        self.bit_transparent_dsp =
            compute_bit_transparent_dsp(&self.config, self.video_mode, self.playback_speed);
    }

    pub(super) fn effective_active_audio_device(&self) -> String {
        let pipeline_dev = self.audio_pipeline.active_device.trim();
        if !pipeline_dev.is_empty() {
            sanitize_audio_device(pipeline_dev)
        } else {
            sanitize_audio_device(&self.config.audio_device)
        }
    }

    pub(super) async fn maybe_apply_auto_eq_for_device(&mut self, active_device: &str) -> bool {
        let lang = self.config.language;
        if let Some((enabled, bands_db)) = resolve_and_apply_device_auto_eq(
            &mut self.config,
            &mut self.last_auto_eq_device,
            &mut self.status_line,
            lang,
            active_device,
        ) {
            self.revisions.config = self.revisions.config.wrapping_add(1);
            self.save_config_async();
            self.refresh_bit_transparent_dsp();
            let _ = self
                .session
                .send(SessionCommand::SetEqualizer { enabled, bands_db })
                .await;
            true
        } else {
            false
        }
    }

    pub(super) async fn apply_equalizer_command(
        &mut self,
        enabled: bool,
        bands_db: [f32; EQ_BAND_COUNT],
        persist: bool,
    ) {
        let lang = self.config.language;
        let sanitized = apply_equalizer_state(
            &mut self.config,
            &mut self.config_dirty,
            &mut self.status_line,
            lang,
            enabled,
            bands_db,
            persist,
        );
        self.revisions.config = self.revisions.config.wrapping_add(1);
        self.refresh_bit_transparent_dsp();
        let _ = self
            .session
            .send(SessionCommand::SetEqualizer {
                enabled,
                bands_db: sanitized,
            })
            .await;
    }

    pub(super) async fn apply_equalizer_preamp_command(&mut self, preamp_db: f32, persist: bool) {
        let sanitized = sanitize_eq_preamp_db(preamp_db);
        self.config.eq_preamp_db = sanitized;
        if persist {
            self.config_dirty = true;
            let s = sonata_runtime::i18n::strings(self.config.language);
            self.status_line = format!("{}: {:+.1} dB", s.eq_preamp, sanitized);
        }
        self.revisions.config = self.revisions.config.wrapping_add(1);
        self.refresh_bit_transparent_dsp();
        let _ = self
            .session
            .send(SessionCommand::SetEqualizerPreamp(sanitized))
            .await;
    }

    pub(super) async fn apply_normalization_command(&mut self, mode: NormalizationMode) {
        let lang = self.config.language;
        apply_normalization_state(
            &mut self.config,
            &mut self.config_dirty,
            &mut self.status_line,
            lang,
            mode,
        );
        self.revisions.config = self.revisions.config.wrapping_add(1);
        self.refresh_bit_transparent_dsp();
        let _ = self
            .session
            .send(SessionCommand::SetNormalizationMode(mode))
            .await;
    }

    pub(super) async fn apply_audio_device_command(&mut self, device: &str) {
        let sanitized = sanitize_audio_device(device);
        self.config.audio_device = sanitized.clone();
        self.revisions.config = self.revisions.config.wrapping_add(1);
        self.audio_pipeline.configured_device = sanitized.clone();
        self.audio_pipeline.exclusive_supported =
            audio_backend_supports_exclusive(&sanitized, self.audio_pipeline.current_ao.as_deref());
        self.revisions.audio = self.revisions.audio.wrapping_add(1);
        self.save_config_async();
        let _ = self
            .session
            .send(SessionCommand::SetAudioDevice(sanitized.clone()))
            .await;
        let s = sonata_runtime::i18n::strings(self.config.language);
        let label = if sanitized == DEFAULT_AUDIO_DEVICE {
            s.output_device_auto
        } else {
            self.audio_devices
                .iter()
                .find(|d| d.name == sanitized)
                .map(|d| d.description.as_str())
                .unwrap_or(sanitized.as_str())
        };
        self.status_line = format!("{}: {}", s.output_device, label);
        self.maybe_apply_auto_eq_for_device(&sanitized).await;
    }

    pub(super) async fn apply_audio_exclusive_command(&mut self, enabled: bool) {
        self.config.audio_exclusive = enabled;
        self.revisions.config = self.revisions.config.wrapping_add(1);
        self.audio_pipeline.audio_exclusive = enabled;
        self.audio_pipeline.dac_contention_notice = None;
        self.revisions.audio = self.revisions.audio.wrapping_add(1);
        self.refresh_bit_transparent_dsp();
        self.save_config_async();
        let _ = self
            .session
            .send(SessionCommand::SetAudioExclusive(enabled))
            .await;
        let s = sonata_runtime::i18n::strings(self.config.language);
        self.status_line = format!(
            "{}: {}",
            s.exclusive_mode,
            if enabled { s.enabled } else { s.disabled }
        );
    }

    /// One-click Bit-Perfect Mode toggle: enabling automatically selects the best available
    /// direct hardware DAC (e.g. `alsa/hw:*`, `wasapi/*`, `coreaudio*`) when the current output
    /// is a shared mixer, then engages Exclusive Mode with non-destructive DSP bypass.
    pub(super) async fn toggle_bit_perfect_mode_command(&mut self) {
        let enable = !self.config.audio_exclusive;
        if enable {
            if let Some(best_device) =
                recommend_bit_perfect_device(&self.audio_devices, &self.config.audio_device)
            {
                if best_device != sanitize_audio_device(&self.config.audio_device) {
                    self.apply_audio_device_command(&best_device).await;
                }
            }
        }
        self.apply_audio_exclusive_command(enable).await;
    }
}
