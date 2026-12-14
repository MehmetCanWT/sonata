//! Native Qobuz Hi-Res FLAC (24-bit/192kHz), Lossless FLAC (16-bit/44.1kHz), and MP3 320 stream resolver.

use super::QobuzClient;
use crate::providers::hifi::ResolvedStream;
use crate::providers::{parse_qobuz_track_id, StreamQualityTier};
use anyhow::{anyhow, Result};
use serde_json::Value;

/// Qobuz API v0.2 `format_id` tiers.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum QobuzFormatId {
    /// 24-bit / up to 192 kHz Hi-Res FLAC.
    HiRes192 = 27,
    /// 24-bit / up to 96 kHz Hi-Res FLAC.
    HiRes96 = 7,
    /// 16-bit / 44.1 kHz CD-quality FLAC.
    Flac16 = 6,
    /// MP3 320 kbps.
    Mp3320 = 5,
}

impl QobuzFormatId {
    pub fn as_param(self) -> &'static str {
        match self {
            Self::HiRes192 => "27",
            Self::HiRes96 => "7",
            Self::Flac16 => "6",
            Self::Mp3320 => "5",
        }
    }
}

pub(crate) fn qobuz_format_ladder(quality: StreamQualityTier) -> &'static [QobuzFormatId] {
    match quality {
        StreamQualityTier::Lossless => &[
            QobuzFormatId::HiRes192,
            QobuzFormatId::HiRes96,
            QobuzFormatId::Flac16,
            QobuzFormatId::Mp3320,
        ],
        StreamQualityTier::High | StreamQualityTier::Medium | StreamQualityTier::Low => {
            &[QobuzFormatId::Mp3320]
        }
    }
}

impl QobuzClient {
    /// Resolves a signed Qobuz `track/getFileUrl` audio stream honoring the requested [StreamQualityTier].
    pub async fn resolve_stream_with_quality(
        &self,
        track_id: &str,
        quality: StreamQualityTier,
    ) -> Result<ResolvedStream> {
        let raw_id = parse_qobuz_track_id(track_id)
            .ok_or_else(|| anyhow!("Invalid Qobuz track ID `{track_id}`"))?;
        let ladder = qobuz_format_ladder(quality);

        let mut last_err = anyhow!("Qobuz did not return a full playable stream for `{raw_id}`");
        for &format_id in ladder {
            let params = [
                ("format_id", format_id.as_param().to_string()),
                ("intent", "stream".to_string()),
                ("track_id", raw_id.to_string()),
            ];
            let resp = self.get_signed_json("track/getFileUrl", &params).await;
            let data = match resp {
                Ok(v) => v,
                Err(err) => {
                    last_err = err;
                    continue;
                }
            };
            match parse_qobuz_file_url(&data, format_id) {
                Ok(stream) => return Ok(stream),
                Err(err) => last_err = err,
            }
        }
        Err(last_err)
    }

    /// Resolves a signed Qobuz `track/getFileUrl` audio stream with automatic fidelity ladder fallback.
    pub async fn resolve_stream(
        &self,
        track_id: &str,
        prefer_lossless: bool,
    ) -> Result<ResolvedStream> {
        let tier = if prefer_lossless {
            StreamQualityTier::Lossless
        } else {
            StreamQualityTier::High
        };
        self.resolve_stream_with_quality(track_id, tier).await
    }
}

/// Parses a Qobuz `track/getFileUrl` response, rejecting 30-second previews (`sample: true`).
pub(crate) fn parse_qobuz_file_url(
    data: &Value,
    requested: QobuzFormatId,
) -> Result<ResolvedStream> {
    if data.get("sample").and_then(Value::as_bool).unwrap_or(false) {
        return Err(anyhow!(
            "Qobuz returned a preview sample instead of a full stream (active Qobuz streaming subscription required)"
        ));
    }
    let url = data
        .get("url")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|u| u.starts_with("https://") || u.starts_with("http://"))
        .ok_or_else(|| anyhow!("Qobuz track/getFileUrl response missing playable URL"))?
        .to_string();

    let returned_format = data
        .get("format_id")
        .and_then(Value::as_u64)
        .unwrap_or(requested as u64);
    let bit_depth = data.get("bit_depth").and_then(Value::as_u64);
    let sampling_rate = data.get("sampling_rate").and_then(Value::as_f64);
    let badge = format_qobuz_quality_badge(returned_format, bit_depth, sampling_rate);

    Ok(ResolvedStream {
        url,
        badge,
        headers: Vec::new(),
    })
}

pub(crate) fn format_qobuz_quality_badge(
    format_id: u64,
    bit_depth: Option<u64>,
    sampling_rate_khz: Option<f64>,
) -> String {
    if format_id == 5 {
        return "MP3 320kbps".to_string();
    }
    let bits = bit_depth.unwrap_or(if format_id == 6 { 16 } else { 24 });
    let sr = sampling_rate_khz.unwrap_or(44.1);
    if (sr.fract()).abs() < 0.05 {
        format!("FLAC {bits}-bit/{}kHz", sr.round() as u64)
    } else {
        format!("FLAC {bits}-bit/{sr:.1}kHz")
    }
}
