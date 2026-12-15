//! Audio quality measurement and background Hi-Fi stream upgrade orchestration.
//!
//! 1. **Quality Tracker**: tracks local file byte sizes, live bitrates, codecs, sample rates, and
//!    bit depths to emit normalized `AudioQualityUpdated` badges without duplicate churn.
//! 2. **Hi-Fi Upgrades**: spawns generation-scoped upgrade resolution tasks against the active
//!    `PlaybackStreamSource` once playback starts.

use super::{AudioPipelineTelemetry, InternalResult, SessionActor, SessionEvent};
use crate::config::DEFAULT_AUDIO_DEVICE;
use crate::player::mpv::{
    audio_backend_supports_exclusive, classify_audio_device, compute_bitrate_kbps_from_bytes,
    evaluate_bit_perfect_state, format_measured_audio_badge, is_bit_transparent_dsp,
    normalize_audio_codec_label, resolve_effective_audio_device,
};
use sonata_core::player::{AudioDeviceKind, PlaybackGeneration};
use sonata_core::providers::hifi::{extract_badge_kbps, ResolvedStream};
use sonata_core::providers::{ProviderSource, Track};
use std::path::PathBuf;
use std::sync::Arc;

#[derive(Debug, Clone, Default)]
pub(super) struct AudioQualityTracker {
    pub track_id: String,
    pub base_badge: String,
    pub source_label: String,
    pub delivery: String,
    pub local_file_bytes: Option<u64>,
    pub codec: Option<String>,
    pub live_bitrate_bps: Option<u64>,
    pub stabilized_live_kbps: Option<u32>,
    pub sample_rate_hz: Option<u32>,
    pub bit_depth: Option<u8>,
    pub channels: Option<u32>,
    pub last_emitted_badge: Option<String>,
}

pub(super) fn classify_stream_delivery(stream: &ResolvedStream) -> &'static str {
    let trimmed = stream.url.trim();
    if trimmed.is_empty() || trimmed.starts_with("http://") || trimmed.starts_with("https://") {
        return "stream";
    }
    if trimmed.ends_with(".v3.audio") || stream.badge.to_ascii_lowercase().contains("cached") {
        return "cached";
    }
    "offline"
}

pub(super) fn source_label_for_track(track: &Track, stream: &ResolvedStream) -> String {
    match track.source_tag() {
        "LOC" => "Local".to_string(),
        "JIO" => "JioSaavn".to_string(),
        "JFN" => "Jellyfin".to_string(),
        "SUB" => "Subsonic".to_string(),
        "DAV" => "WebDAV".to_string(),
        "SMB" => "SMB".to_string(),
        "SPF" => {
            if stream.badge.to_ascii_lowercase().contains("jiosaavn") {
                "JioSaavn".to_string()
            } else {
                "Spotify".to_string()
            }
        }
        "YTM" => "YouTube Music".to_string(),
        other => other.to_string(),
    }
}

fn local_path_from_stream_url(url: &str) -> Option<PathBuf> {
    let trimmed = url.trim();
    if trimmed.is_empty() || trimmed.starts_with("http://") || trimmed.starts_with("https://") {
        return None;
    }
    let path_str = trimmed.strip_prefix("file://").unwrap_or(trimmed);
    (!path_str.is_empty()).then(|| PathBuf::from(path_str))
}

impl SessionActor {
    pub(super) fn begin_audio_quality_tracking(
        &mut self,
        generation: PlaybackGeneration,
        track_id: &str,
        track: Option<&Track>,
        stream: &ResolvedStream,
    ) {
        let source_label = track
            .map(|t| source_label_for_track(t, stream))
            .unwrap_or_default();
        let delivery = classify_stream_delivery(stream).to_string();
        self.audio_quality = AudioQualityTracker {
            track_id: track_id.to_string(),
            base_badge: stream.badge.clone(),
            source_label,
            delivery,
            ..AudioQualityTracker::default()
        };
        if let Some(local_path) = local_path_from_stream_url(&stream.url) {
            let tx = self.internal_tx.clone();
            let owned_track_id = track_id.to_string();
            self.playback_tasks.spawn(async move {
                let bytes = tokio::task::spawn_blocking(move || {
                    std::fs::metadata(&local_path)
                        .ok()
                        .map(|m| m.len())
                        .filter(|&n| n > 0)
                })
                .await
                .ok()
                .flatten();
                if let Some(bytes) = bytes {
                    let _ = tx
                        .send(InternalResult::LocalFileSize {
                            generation,
                            track_id: owned_track_id,
                            bytes,
                        })
                        .await;
                }
            });
        }
    }

    pub(super) fn current_measured_kbps(&self) -> Option<u32> {
        let fallback_kbps = extract_badge_kbps(&self.audio_quality.base_badge);
        let local_kbps = self
            .audio_quality
            .local_file_bytes
            .and_then(|bytes| compute_bitrate_kbps_from_bytes(bytes, self.playback.duration_secs));
        self.audio_quality
            .stabilized_live_kbps
            .or(local_kbps)
            .or(fallback_kbps)
    }

    pub(super) fn build_audio_pipeline_telemetry(&self) -> AudioPipelineTelemetry {
        let codec = self
            .audio_quality
            .codec
            .as_deref()
            .map(normalize_audio_codec_label);
        let bitrate_kbps = if self.audio_quality.track_id.is_empty() {
            None
        } else {
            self.current_measured_kbps()
        };
        let input_sample_rate_hz = self.audio_quality.sample_rate_hz;
        let output_sample_rate_hz = self.output_sample_rate_hz;
        let resampled = matches!(
            (input_sample_rate_hz, output_sample_rate_hz),
            (Some(in_hz), Some(out_hz)) if in_hz > 0 && out_hz > 0 && in_hz != out_hz
        );
        let exclusive_supported =
            audio_backend_supports_exclusive(&self.active_audio_device, self.current_ao.as_deref());
        let device_kind = self
            .available_audio_devices
            .iter()
            .find(|d| d.name == self.active_audio_device)
            .map(|d| d.kind)
            .unwrap_or_else(|| classify_audio_device(&self.active_audio_device, "").0);
        let effective_bit_transparent = self.audio_exclusive
            || is_bit_transparent_dsp(
                self.skip_silence_pref,
                self.video_mode,
                self.eq_enabled,
                &self.eq_bands_db,
                self.eq_preamp_db,
                self.normalization_mode,
                self.playback_speed,
                self.effective_crossfade_secs(),
                !self.video_mode && !self.audio_exclusive && self.automix_enabled,
            );
        let bit_perfect_state = evaluate_bit_perfect_state(
            self.audio_exclusive,
            exclusive_supported,
            effective_bit_transparent,
            input_sample_rate_hz,
            output_sample_rate_hz,
            self.audio_quality.bit_depth,
            self.output_bit_depth,
            resampled,
        );
        let delivery = if self.audio_quality.delivery.is_empty() {
            "stream".to_string()
        } else {
            self.audio_quality.delivery.clone()
        };
        AudioPipelineTelemetry {
            source_label: self.audio_quality.source_label.clone(),
            delivery,
            codec,
            bitrate_kbps,
            input_sample_rate_hz,
            input_bit_depth: self.audio_quality.bit_depth,
            input_channels: self.audio_quality.channels,
            output_sample_rate_hz,
            output_bit_depth: self.output_bit_depth,
            output_channels: self.output_channels,
            resampled,
            current_ao: self.current_ao.clone(),
            configured_device: self.configured_audio_device.clone(),
            active_device: self.active_audio_device.clone(),
            device_fallback_active: self.device_fallback_active,
            audio_exclusive: self.audio_exclusive,
            exclusive_supported,
            bit_perfect_state,
            device_kind,
            dac_contention_notice: self.dac_contention_notice.clone(),
        }
    }

    pub(super) async fn maybe_emit_audio_pipeline(&mut self) {
        let telemetry = self.build_audio_pipeline_telemetry();
        if self.last_emitted_pipeline.as_ref() == Some(&telemetry) {
            return;
        }
        self.last_emitted_pipeline = Some(telemetry.clone());
        self.emit(SessionEvent::AudioPipelineUpdated(telemetry))
            .await;
    }

    pub(super) async fn reconcile_audio_devices(&mut self, force_emit: bool) {
        let prev_device = self.active_audio_device.clone();
        let prev_was_external_dac = prev_device != DEFAULT_AUDIO_DEVICE
            && !self.device_fallback_active
            && matches!(
                classify_audio_device(&prev_device, "").0,
                AudioDeviceKind::UsbDac | AudioDeviceKind::DigitalOut
            );
        let (effective, fallback) = resolve_effective_audio_device(
            &self.configured_audio_device,
            &self.available_audio_devices,
        );
        let reattached =
            self.device_fallback_active && !fallback && effective != DEFAULT_AUDIO_DEVICE;
        if fallback && prev_was_external_dac && !self.playback.paused {
            self.set_paused(true).await;
        }
        if effective != self.active_audio_device {
            self.driver.set_audio_device(&effective);
            if reattached && self.audio_exclusive {
                self.driver.set_audio_exclusive(true);
            }
        }
        self.active_audio_device = effective;
        self.device_fallback_active = fallback;

        let snapshot = (
            self.available_audio_devices.clone(),
            self.active_audio_device.clone(),
            self.device_fallback_active,
        );
        if force_emit || self.last_emitted_devices.as_ref() != Some(&snapshot) {
            self.last_emitted_devices = Some(snapshot);
            self.emit(SessionEvent::AudioDevicesUpdated {
                devices: self.available_audio_devices.clone(),
                active_device: self.active_audio_device.clone(),
                fallback_active: self.device_fallback_active,
            })
            .await;
        }
        self.maybe_emit_audio_pipeline().await;
    }

    pub(super) async fn refresh_measured_audio_quality(&mut self) {
        if self.audio_quality.track_id.is_empty() || self.playback.loading_track {
            return;
        }
        let fallback_kbps = extract_badge_kbps(&self.audio_quality.base_badge);
        if let Some(bps) = self.audio_quality.live_bitrate_bps {
            let raw_kbps = ((bps as f64) / 1000.0).round() as u32;
            if raw_kbps > 0 {
                match self.audio_quality.stabilized_live_kbps {
                    None => {
                        let locked = match fallback_kbps {
                            Some(nom) if (raw_kbps as i32 - nom as i32).abs() <= 48 => nom,
                            _ => raw_kbps,
                        };
                        self.audio_quality.stabilized_live_kbps = Some(locked);
                    }
                    Some(locked) => {
                        if raw_kbps.abs_diff(locked) >= 128
                            && raw_kbps.abs_diff(locked) * 100 >= locked * 35
                        {
                            self.audio_quality.stabilized_live_kbps = Some(raw_kbps);
                        }
                    }
                }
            }
        }
        let measured_kbps = self.current_measured_kbps();

        if let Some(badge) = format_measured_audio_badge(
            self.audio_quality.codec.as_deref(),
            measured_kbps,
            self.audio_quality.bit_depth,
            self.audio_quality.sample_rate_hz,
            Some(&self.audio_quality.base_badge),
        ) {
            if self.audio_quality.last_emitted_badge.as_deref() != Some(badge.as_str()) {
                self.audio_quality.last_emitted_badge = Some(badge.clone());
                self.playback.stream_badge = badge.clone();

                let codec = self
                    .audio_quality
                    .codec
                    .as_deref()
                    .map(normalize_audio_codec_label);
                let track_id = self.audio_quality.track_id.clone();
                let sample_rate_hz = self.audio_quality.sample_rate_hz;
                let bit_depth = self.audio_quality.bit_depth;

                self.emit(SessionEvent::AudioQualityUpdated {
                    generation: self.generation,
                    track_id,
                    badge,
                    codec,
                    bitrate_kbps: measured_kbps,
                    sample_rate_hz,
                    bit_depth,
                })
                .await;
            }
        }

        self.maybe_emit_audio_pipeline().await;
    }

    pub(super) async fn start_hifi_upgrade(&mut self) {
        if self.video_mode
            || self.playback.paused
            || self.playback.loading_track
            || self.upgrade_started_generation == Some(self.generation)
        {
            return;
        }
        let (Some(track), Some(stream)) = (
            self.playback.current_track().cloned(),
            self.playback.active_stream.clone(),
        ) else {
            return;
        };
        if matches!(
            track.source,
            ProviderSource::Deezer | ProviderSource::Tidal | ProviderSource::Qobuz
        ) {
            return;
        }
        if track.source == ProviderSource::Spotify
            && (!self.config.policy.hifi_substitution
                || !self.source.needs_hifi_upgrade(&stream.badge, &stream.url))
        {
            return;
        }

        let generation = self.generation;
        self.upgrade_started_generation = Some(generation);
        self.upgrading_quality = true;
        tracing::info!(
            event = "upgrade_resolving",
            client = self.config.client_name,
            track_id = %track.id,
            title = %track.title,
            artist = %track.artist,
            provider = ?track.source,
            play_seq = generation.value(),
            current_quality = %stream.badge,
            "resolving higher quality stream"
        );
        self.emit(SessionEvent::UpgradeStarted {
            generation,
            track_id: track.id.clone(),
        })
        .await;

        let source = Arc::clone(&self.source);
        let tx = self.internal_tx.clone();
        let allow_hifi = self.config.policy.hifi_substitution;
        let client_name = self.config.client_name;
        let track_id = track.id.clone();
        self.playback_tasks.spawn(async move {
            if let Some(upgraded) = source.resolve_hifi_upgrade(track, stream, allow_hifi).await {
                let _ = tx
                    .send(InternalResult::StreamUpgrade {
                        generation,
                        track_id,
                        stream: upgraded,
                    })
                    .await;
            } else {
                tracing::info!(
                    event = "upgrade_unavailable",
                    client = client_name,
                    track_id = %track_id,
                    play_seq = generation.value(),
                    "no higher quality stream available"
                );
                let _ = tx
                    .send(InternalResult::UpgradeFinished {
                        generation,
                        track_id,
                    })
                    .await;
            }
        });
    }
}
