//! Native Tidal Hi-Res FLAC, Lossless FLAC, and AAC stream resolver (`playbackinfopostpaywall`).
//!
//! Supports both `application/vnd.tidal.bts` (direct FLAC/AAC URL) and `application/dash+xml`
//! (unencrypted Hi-Res DASH MPD parsed with `roxmltree` and bridged cleanly to Media3 ExoPlayer).

use super::TidalClient;
use crate::auth::write_private_file_atomic;
use crate::providers::hifi::ResolvedStream;
use crate::providers::{parse_tidal_track_id, StreamQualityTier};
use anyhow::{anyhow, Result};
use base64::engine::general_purpose::STANDARD;
use base64::Engine as _;
use serde_json::Value;
use std::path::Path;

/// Tidal `audioquality` parameter values ordered from highest to lowest fidelity.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TidalAudioQuality {
    HiResLossless,
    Lossless,
    High,
    Low,
}

impl TidalAudioQuality {
    pub fn as_api_param(self) -> &'static str {
        match self {
            Self::HiResLossless => "HI_RES_LOSSLESS",
            Self::Lossless => "LOSSLESS",
            Self::High => "HIGH",
            Self::Low => "LOW",
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) enum ParsedTidalManifest {
    Direct {
        url: String,
        badge: String,
    },
    DashMpd {
        mpd_xml: String,
        direct_base_url: Option<String>,
        badge: String,
    },
}

pub(crate) fn tidal_quality_ladder(quality: StreamQualityTier) -> &'static [TidalAudioQuality] {
    match quality {
        StreamQualityTier::Lossless => &[
            TidalAudioQuality::HiResLossless,
            TidalAudioQuality::Lossless,
            TidalAudioQuality::High,
            TidalAudioQuality::Low,
        ],
        StreamQualityTier::High => &[TidalAudioQuality::High, TidalAudioQuality::Low],
        StreamQualityTier::Medium | StreamQualityTier::Low => {
            &[TidalAudioQuality::Low, TidalAudioQuality::High]
        }
    }
}

impl TidalClient {
    /// Resolves a playable Tidal stream URL honoring the requested [StreamQualityTier].
    pub async fn resolve_stream_with_quality(
        &self,
        track_id: &str,
        quality: StreamQualityTier,
    ) -> Result<ResolvedStream> {
        let raw_id = parse_tidal_track_id(track_id)
            .ok_or_else(|| anyhow!("Invalid Tidal track ID `{track_id}`"))?;
        let ladder = tidal_quality_ladder(quality);

        let mut last_err = anyhow!("Tidal did not return a playable stream for `{raw_id}`");
        for &quality in ladder {
            let resp = self
                .get_json(
                    &format!("tracks/{raw_id}/playbackinfopostpaywall"),
                    &[
                        ("playbackmode", "STREAM".to_string()),
                        ("assetpresentation", "FULL".to_string()),
                        ("audioquality", quality.as_api_param().to_string()),
                    ],
                )
                .await;
            let data = match resp {
                Ok(v) => v,
                Err(err) => {
                    last_err = err;
                    continue;
                }
            };
            match parse_playback_info_manifest(&data) {
                Ok(ParsedTidalManifest::Direct { url, badge }) => {
                    return Ok(ResolvedStream {
                        url,
                        badge,
                        headers: Vec::new(),
                    });
                }
                Ok(ParsedTidalManifest::DashMpd {
                    mpd_xml,
                    direct_base_url,
                    badge,
                }) => {
                    if let Some(url) = direct_base_url {
                        return Ok(ResolvedStream {
                            url,
                            badge,
                            headers: Vec::new(),
                        });
                    }
                    let mpd_path =
                        write_dash_mpd_file(&self.paths.audio_cache_dir(), raw_id, &mpd_xml)?;
                    return Ok(ResolvedStream {
                        url: format!("file://{}", mpd_path.to_string_lossy()),
                        badge,
                        headers: Vec::new(),
                    });
                }
                Err(err) => {
                    last_err = err;
                }
            }
        }
        Err(last_err)
    }

    /// Resolves a playable Tidal stream URL (or local MPD `file://` URI for DASH Hi-Res) and quality badge.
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

fn write_dash_mpd_file(cache_dir: &Path, raw_id: &str, xml: &str) -> Result<std::path::PathBuf> {
    let safe_id: String = raw_id
        .chars()
        .filter(|c| c.is_ascii_alphanumeric() || *c == '_' || *c == '-')
        .collect();
    let path = cache_dir.join(format!("tidal_dash_{safe_id}.mpd"));
    write_private_file_atomic(&path, xml.as_bytes())?;
    Ok(path)
}

/// Parses a Tidal `playbackinfopostpaywall` JSON payload into a direct URL or validated DASH MPD.
pub(crate) fn parse_playback_info_manifest(data: &Value) -> Result<ParsedTidalManifest> {
    let mime = data
        .get("manifestMimeType")
        .and_then(Value::as_str)
        .ok_or_else(|| anyhow!("Tidal playbackinfo missing manifestMimeType"))?;
    let manifest_b64 = data
        .get("manifest")
        .and_then(Value::as_str)
        .ok_or_else(|| anyhow!("Tidal playbackinfo missing manifest"))?;
    let decoded = STANDARD
        .decode(manifest_b64.trim())
        .map_err(|err| anyhow!("Tidal manifest base64 decode failed: {err}"))?;

    let bit_depth = data.get("bitDepth").and_then(Value::as_u64);
    let sample_rate = data.get("sampleRate").and_then(Value::as_u64);
    let audio_quality = data
        .get("audioQuality")
        .and_then(Value::as_str)
        .unwrap_or("LOSSLESS");

    if mime.eq_ignore_ascii_case("application/vnd.tidal.bts") {
        let bts: Value = serde_json::from_slice(&decoded)
            .map_err(|err| anyhow!("Tidal BTS manifest JSON invalid: {err}"))?;
        let enc = bts
            .get("encryptionType")
            .and_then(Value::as_str)
            .unwrap_or("NONE");
        if !enc.eq_ignore_ascii_case("NONE") {
            return Err(anyhow!("Tidal BTS stream is DRM-encrypted ({enc})"));
        }
        let url = bts
            .get("urls")
            .and_then(Value::as_array)
            .and_then(|arr| arr.first())
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|u| u.starts_with("https://") || u.starts_with("http://"))
            .ok_or_else(|| anyhow!("Tidal BTS manifest missing playable URL"))?
            .to_string();
        let codecs = bts
            .get("codecs")
            .and_then(Value::as_str)
            .unwrap_or_default();
        let badge = format_tidal_quality_badge(codecs, audio_quality, bit_depth, sample_rate);
        return Ok(ParsedTidalManifest::Direct { url, badge });
    }

    if mime.eq_ignore_ascii_case("application/dash+xml") {
        let xml = String::from_utf8(decoded)
            .map_err(|err| anyhow!("Tidal DASH MPD is not valid UTF-8: {err}"))?;
        let doc = roxmltree::Document::parse(&xml)
            .map_err(|err| anyhow!("Tidal DASH MPD XML parse failed: {err}"))?;
        let has_drm = doc.descendants().any(|node| {
            node.tag_name()
                .name()
                .eq_ignore_ascii_case("ContentProtection")
        });
        if has_drm {
            return Err(anyhow!("Tidal DASH MPD contains DRM ContentProtection"));
        }
        let mut codecs = String::new();
        let mut mpd_sample_rate = sample_rate;
        let mut direct_base_url: Option<String> = None;
        let mut has_segment_template = false;
        for node in doc.descendants() {
            let tag = node.tag_name().name();
            if tag.eq_ignore_ascii_case("Representation") {
                if codecs.is_empty() {
                    if let Some(c) = node.attribute("codecs") {
                        codecs = c.to_string();
                    }
                }
                if mpd_sample_rate.is_none() {
                    mpd_sample_rate = node
                        .attribute("audioSamplingRate")
                        .and_then(|s| s.parse::<u64>().ok());
                }
            } else if tag.eq_ignore_ascii_case("SegmentTemplate")
                || tag.eq_ignore_ascii_case("SegmentList")
            {
                has_segment_template = true;
            } else if tag.eq_ignore_ascii_case("BaseURL") && direct_base_url.is_none() {
                if let Some(text) = node.text().map(str::trim) {
                    if text.starts_with("https://") || text.starts_with("http://") {
                        direct_base_url = Some(text.to_string());
                    }
                }
            }
        }
        let badge = format_tidal_quality_badge(&codecs, audio_quality, bit_depth, mpd_sample_rate);
        return Ok(ParsedTidalManifest::DashMpd {
            mpd_xml: xml,
            direct_base_url: (!has_segment_template).then_some(direct_base_url).flatten(),
            badge,
        });
    }

    Err(anyhow!("Unsupported Tidal manifest MIME type `{mime}`"))
}

pub(crate) fn format_tidal_quality_badge(
    codecs: &str,
    audio_quality: &str,
    bit_depth: Option<u64>,
    sample_rate_hz: Option<u64>,
) -> String {
    let lower_codec = codecs.to_ascii_lowercase();
    let is_flac = lower_codec.contains("flac")
        || audio_quality.eq_ignore_ascii_case("LOSSLESS")
        || audio_quality.eq_ignore_ascii_case("HI_RES_LOSSLESS");
    if is_flac {
        let bits = bit_depth.unwrap_or_else(|| {
            if audio_quality.eq_ignore_ascii_case("HI_RES_LOSSLESS") {
                24
            } else {
                16
            }
        });
        let hz = sample_rate_hz.unwrap_or(44_100);
        let khz = if hz.is_multiple_of(1000) {
            format!("{}kHz", hz / 1000)
        } else {
            format!("{:.1}kHz", hz as f64 / 1000.0)
        };
        return format!("FLAC {bits}-bit/{khz}");
    }
    if audio_quality.eq_ignore_ascii_case("LOW") {
        "AAC 96kbps".to_string()
    } else {
        "AAC 320kbps".to_string()
    }
}
