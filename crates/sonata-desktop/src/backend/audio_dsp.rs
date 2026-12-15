//! Thin desktop backend adapter delegating equalizer, normalization, device routing,
//! and bit-transparent DSP state management to [`sonata_runtime::player::AudioDspController`].

use super::BackendEngine;
use sonata_runtime::config::{NormalizationMode, EQ_BAND_COUNT};
use sonata_runtime::player::{AudioDspController, DspUpdateOutcome};

impl BackendEngine {
    pub(super) fn refresh_bit_transparent_dsp(&mut self) {
        let next = AudioDspController::compute_bit_transparent_dsp(
            &self.published.config,
            self.published.playback.video_mode,
            self.published.playback.playback_speed,
        );
        if self.published.playback.bit_transparent_dsp != next {
            self.published
                .playback
                .mutate(|pb| pb.bit_transparent_dsp = next);
        }
    }

    pub(super) fn effective_active_audio_device(&self) -> String {
        AudioDspController::effective_active_audio_device(
            &self.published.config,
            &self.published.audio.audio_pipeline,
        )
    }

    async fn apply_dsp_outcome(&mut self, outcome: DspUpdateOutcome, save_immediately: bool) {
        if let Some(status) = outcome.status_line {
            self.published.status.mutate(|st| st.status_line = status);
        }
        if outcome.refresh_bit_transparent {
            self.refresh_bit_transparent_dsp();
        }
        if outcome.config_dirty {
            if save_immediately {
                self.save_config_async();
            } else {
                self.config_dirty = true;
            }
        }
        for cmd in outcome.commands {
            let _ = self.session.send(cmd).await;
        }
    }

    pub(super) async fn maybe_apply_auto_eq_for_device(&mut self, active_device: &str) -> bool {
        let devices = self.published.audio.audio_devices.clone();
        let outcome = self.published.config.mutate(|cfg| {
            self.audio_dsp
                .resolve_and_apply_device_auto_eq(cfg, &devices, active_device)
        });
        if let Some(outcome) = outcome {
            self.apply_dsp_outcome(outcome, true).await;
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
        let outcome = self.published.config.mutate(|cfg| {
            self.audio_dsp
                .apply_equalizer(cfg, enabled, bands_db, persist)
        });
        self.apply_dsp_outcome(outcome, false).await;
    }

    pub(super) async fn apply_equalizer_preamp_command(&mut self, preamp_db: f32, persist: bool) {
        let outcome = self.published.config.mutate(|cfg| {
            self.audio_dsp
                .apply_equalizer_preamp(cfg, preamp_db, persist)
        });
        self.apply_dsp_outcome(outcome, false).await;
    }

    pub(super) async fn apply_normalization_command(&mut self, mode: NormalizationMode) {
        let outcome = self
            .published
            .config
            .mutate(|cfg| self.audio_dsp.apply_normalization(cfg, mode));
        self.apply_dsp_outcome(outcome, false).await;
    }

    pub(super) async fn apply_audio_device_command(&mut self, device: &str) {
        let devices = self.published.audio.audio_devices.clone();
        let mut next_cfg = (*self.published.config).clone();
        let mut next_pipeline = self.published.audio.audio_pipeline.clone();
        let outcome =
            self.audio_dsp
                .apply_audio_device(&mut next_cfg, &mut next_pipeline, &devices, device);
        self.published.config.set(next_cfg);
        self.published
            .audio
            .mutate(|audio| audio.audio_pipeline = next_pipeline);
        self.apply_dsp_outcome(outcome, true).await;
    }

    pub(super) async fn apply_audio_exclusive_command(&mut self, enabled: bool) {
        let mut next_cfg = (*self.published.config).clone();
        let mut next_pipeline = self.published.audio.audio_pipeline.clone();
        let outcome =
            self.audio_dsp
                .apply_audio_exclusive(&mut next_cfg, &mut next_pipeline, enabled);
        self.published.config.set(next_cfg);
        self.published
            .audio
            .mutate(|audio| audio.audio_pipeline = next_pipeline);
        self.apply_dsp_outcome(outcome, true).await;
    }

    /// One-click Bit-Perfect Mode toggle: delegates hardware DAC recommendation and
    /// Exclusive Mode transition to [`AudioDspController`].
    pub(super) async fn toggle_bit_perfect_mode_command(&mut self) {
        let devices = self.published.audio.audio_devices.clone();
        let mut next_cfg = (*self.published.config).clone();
        let mut next_pipeline = self.published.audio.audio_pipeline.clone();
        let outcome =
            self.audio_dsp
                .toggle_bit_perfect_mode(&mut next_cfg, &mut next_pipeline, &devices);
        self.published.config.set(next_cfg);
        self.published
            .audio
            .mutate(|audio| audio.audio_pipeline = next_pipeline);
        self.apply_dsp_outcome(outcome, true).await;
    }
}
