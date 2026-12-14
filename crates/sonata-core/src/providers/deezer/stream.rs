//! Native Deezer FLAC (16-bit & Hi-Res 24-bit) and MP3 320/128 stream resolver.
//!
//! Fetches `TRACK_TOKEN` via `song.getData`, requests signed CDN URLs from
//! `media.deezer.com/v1/get_url`, probes the first decrypted stripe for exact FLAC bit depth and
//! sample rate, and exposes a Range-capable local loopback stream via `DeezerDecryptProxy`.

use super::bf::{
    decrypt_deezer_stripe_in_place, derive_deezer_blowfish_key, parse_flac_streaminfo, Blowfish,
    DEEZER_STRIPE_BYTES,
};
use super::proxy::{parse_content_range_total, DeezerDecryptProxy};
use super::{deezer_id_str, DeezerClient, DEEZER_MEDIA_URL};
use crate::error::CoreError;
use crate::providers::hifi::ResolvedStream;
use crate::providers::{parse_deezer_track_id, read_response_json_limited, StreamQualityTier};
use anyhow::{anyhow, Result};
use serde_json::{json, Value};

#[derive(Debug, Clone)]
pub(crate) struct MediaSourceInfo {
    pub(crate) url: String,
    pub(crate) format: String,
    pub(crate) encrypted: bool,
}

impl DeezerClient {
    /// Resolves a playable native Deezer stream honoring the requested [StreamQualityTier].
    pub async fn resolve_stream_with_quality(
        &self,
        track_id: &str,
        quality: StreamQualityTier,
    ) -> Result<ResolvedStream> {
        let raw_id = parse_deezer_track_id(track_id)
            .ok_or_else(|| anyhow!("Invalid Deezer track ID `{track_id}`"))?;
        let mut session = self.require_session().await?;
        if session.license_token.trim().is_empty() {
            let (refreshed, _) = self.fetch_user_data_with_arl(&session.arl).await?;
            session = refreshed;
        }

        let song_data = self
            .gw_call("song.getData", json!({ "sng_id": raw_id }))
            .await?;

        let primary_token = song_data
            .get("TRACK_TOKEN")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_string);
        let fallback_id = song_data
            .pointer("/FALLBACK/SNG_ID")
            .and_then(deezer_id_str);
        let fallback_token = song_data
            .pointer("/FALLBACK/TRACK_TOKEN")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_string);

        let mut candidates: Vec<(String, String)> = Vec::new();
        if let Some(tok) = primary_token {
            candidates.push((raw_id.to_string(), tok));
        }
        if let (Some(fid), Some(ftok)) = (fallback_id, fallback_token) {
            if !candidates.iter().any(|(_, t)| t == &ftok) {
                candidates.push((fid, ftok));
            }
        }
        if candidates.is_empty() {
            return Err(anyhow!(
                "Deezer song.getData did not return a TRACK_TOKEN for `{raw_id}`"
            ));
        }

        let mut last_err = anyhow!("Deezer did not return a playable media stream for `{raw_id}`");
        for (effective_id, track_token) in candidates {
            match self
                .request_media_url(&session, &track_token, quality)
                .await
            {
                Ok(media) => {
                    return self.finalize_resolved_stream(&effective_id, media).await;
                }
                Err(err) => {
                    // If license_token expired, refresh once via deezer.getUserData and retry.
                    let msg = err.to_string();
                    if msg.contains("2002") || msg.contains("license") {
                        if let Ok((refreshed, _)) =
                            self.fetch_user_data_with_arl(&session.arl).await
                        {
                            session = refreshed;
                            if let Ok(media) = self
                                .request_media_url(&session, &track_token, quality)
                                .await
                            {
                                return self.finalize_resolved_stream(&effective_id, media).await;
                            }
                        }
                    }
                    last_err = err;
                }
            }
        }
        Err(last_err)
    }

    /// Resolves a playable native Deezer stream (Hi-Res/Lossless FLAC -> MP3 320 -> MP3 128).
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

    async fn request_media_url(
        &self,
        session: &super::DeezerSession,
        track_token: &str,
        quality: StreamQualityTier,
    ) -> Result<MediaSourceInfo> {
        let primary = self
            .request_media_url_with_formats(session, track_token, deezer_requested_formats(quality))
            .await;
        match primary {
            Ok(media) => Ok(media),
            Err(_) if quality == StreamQualityTier::Lossless => {
                self.request_media_url_with_formats(
                    session,
                    track_token,
                    deezer_classic_lossless_formats(),
                )
                .await
            }
            Err(_) if quality == StreamQualityTier::Low => {
                self.request_media_url_with_formats(
                    session,
                    track_token,
                    deezer_fallback_low_formats(),
                )
                .await
            }
            Err(err) => Err(err),
        }
    }

    async fn request_media_url_with_formats(
        &self,
        session: &super::DeezerSession,
        track_token: &str,
        formats: Vec<Value>,
    ) -> Result<MediaSourceInfo> {
        let payload = json!({
            "license_token": session.license_token,
            "media": [{
                "type": "FULL",
                "formats": formats,
            }],
            "track_tokens": [track_token],
        });

        let resp = self
            .http
            .post(DEEZER_MEDIA_URL)
            .header("Cookie", format!("arl={}", session.arl))
            .header("Origin", "https://www.deezer.com")
            .header("Referer", "https://www.deezer.com/")
            .json(&payload)
            .send()
            .await
            .map_err(|err| CoreError::from_reqwest("deezer", &err))?;

        let status = resp.status();
        let data: Value = read_response_json_limited(resp, 1024 * 1024, "deezer").await?;
        if !status.is_success() {
            return Err(anyhow!(
                "Deezer media.deezer.com/v1/get_url failed ({status}): {data}"
            ));
        }

        parse_media_get_url_response(&data)
    }

    async fn finalize_resolved_stream(
        &self,
        effective_sng_id: &str,
        media: MediaSourceInfo,
    ) -> Result<ResolvedStream> {
        let upper_fmt = media.format.to_ascii_uppercase();
        let is_flac = upper_fmt.contains("FLAC");
        let is_aac = upper_fmt.contains("AAC");
        let content_type = if is_flac {
            "audio/flac"
        } else if is_aac {
            "audio/aac"
        } else {
            "audio/mpeg"
        };
        let extension = if is_flac {
            "flac"
        } else if is_aac {
            "aac"
        } else {
            "mp3"
        };
        let bf_key = media
            .encrypted
            .then(|| derive_deezer_blowfish_key(effective_sng_id));

        // Probe the first 2048-byte stripe so we know exact total length and real FLAC bit/kHz.
        let (total_len, flac_info) =
            probe_first_stripe(&self.http, &media.url, bf_key, is_flac).await;
        let badge = format_deezer_quality_badge(&media.format, flac_info);

        if bf_key.is_none() {
            return Ok(ResolvedStream {
                url: media.url,
                badge,
                headers: Vec::new(),
            });
        }

        let proxy = DeezerDecryptProxy::global().await?;
        let local_url = proxy
            .register_stream(
                self.http.clone(),
                media.url,
                bf_key,
                content_type,
                extension,
                total_len,
            )
            .await?;

        Ok(ResolvedStream {
            url: local_url,
            badge,
            headers: Vec::new(),
        })
    }
}

async fn probe_first_stripe(
    http: &reqwest::Client,
    url: &str,
    bf_key: Option<[u8; 16]>,
    parse_flac: bool,
) -> (Option<u64>, Option<(u8, u32)>) {
    let range_end = DEEZER_STRIPE_BYTES - 1;
    let Ok(resp) = http
        .get(url)
        .header(reqwest::header::RANGE, format!("bytes=0-{range_end}"))
        .send()
        .await
    else {
        return (None, None);
    };
    if !resp.status().is_success() {
        return (None, None);
    }
    let total_len = resp
        .headers()
        .get(reqwest::header::CONTENT_RANGE)
        .and_then(|v| v.to_str().ok())
        .and_then(parse_content_range_total)
        .or_else(|| {
            (resp.status() == reqwest::StatusCode::OK)
                .then(|| resp.content_length())
                .flatten()
        });
    if !parse_flac {
        return (total_len, None);
    }
    let Ok(bytes) = resp.bytes().await else {
        return (total_len, None);
    };
    if bytes.len() < 42 {
        return (total_len, None);
    }
    let mut stripe = bytes[..bytes.len().min(DEEZER_STRIPE_BYTES)].to_vec();
    if let Some(key) = bf_key {
        let bf = Blowfish::new(&key);
        decrypt_deezer_stripe_in_place(&bf, 0, &mut stripe);
    }
    (total_len, parse_flac_streaminfo(&stripe))
}

pub(crate) fn parse_media_get_url_response(data: &Value) -> Result<MediaSourceInfo> {
    let entry = data
        .get("data")
        .and_then(Value::as_array)
        .and_then(|arr| arr.first())
        .ok_or_else(|| anyhow!("Deezer get_url returned empty data array"))?;

    if let Some(errs) = entry
        .get("errors")
        .and_then(Value::as_array)
        .filter(|e| !e.is_empty())
    {
        let code = errs[0].get("code").and_then(Value::as_u64).unwrap_or(0);
        let msg = errs[0]
            .get("message")
            .and_then(Value::as_str)
            .unwrap_or("Stream unavailable");
        return Err(anyhow!("Deezer media error ({code}): {msg}"));
    }

    let media = entry
        .get("media")
        .and_then(Value::as_array)
        .and_then(|arr| arr.first())
        .ok_or_else(|| {
            anyhow!("Deezer returned no playable media (active Premium subscription required)")
        })?;

    let format = media
        .get("format")
        .and_then(Value::as_str)
        .unwrap_or("FLAC")
        .trim()
        .to_string();
    let cipher = media
        .pointer("/cipher/type")
        .and_then(Value::as_str)
        .unwrap_or("BF_CBC_STRIPE");
    let encrypted = cipher.eq_ignore_ascii_case("BF_CBC_STRIPE");

    let url = media
        .get("sources")
        .and_then(Value::as_array)
        .and_then(|arr| {
            arr.iter()
                .filter_map(|s| s.get("url").and_then(Value::as_str))
                .map(str::trim)
                .find(|u| u.starts_with("https://") || u.starts_with("http://"))
        })
        .ok_or_else(|| anyhow!("Deezer media response missing CDN source URL"))?
        .to_string();

    Ok(MediaSourceInfo {
        url,
        format,
        encrypted,
    })
}

pub(crate) fn deezer_classic_lossless_formats() -> Vec<Value> {
    ["FLAC", "MP3_320", "MP3_128"]
        .iter()
        .map(|fmt| json!({ "cipher": "BF_CBC_STRIPE", "format": fmt }))
        .collect()
}

pub(crate) fn deezer_fallback_low_formats() -> Vec<Value> {
    ["MP3_128"]
        .iter()
        .map(|fmt| json!({ "cipher": "BF_CBC_STRIPE", "format": fmt }))
        .collect()
}

pub(crate) fn deezer_requested_formats(quality: StreamQualityTier) -> Vec<Value> {
    let names: &[&str] = match quality {
        StreamQualityTier::Lossless => &["FLAC_24", "FLAC", "MP3_320", "MP3_128"],
        StreamQualityTier::High => &["MP3_320", "MP3_128"],
        StreamQualityTier::Medium => &["MP3_128", "MP3_320"],
        StreamQualityTier::Low => &["MP3_64", "AAC_64", "MP3_128"],
    };
    names
        .iter()
        .map(|fmt| json!({ "cipher": "BF_CBC_STRIPE", "format": fmt }))
        .collect()
}

pub(crate) fn format_deezer_quality_badge(format: &str, flac_info: Option<(u8, u32)>) -> String {
    let upper = format.trim().to_ascii_uppercase();
    if upper.contains("FLAC") {
        if let Some((bits, sr_hz)) = flac_info {
            let sr_khz = sr_hz as f64 / 1000.0;
            if (sr_khz.fract()).abs() < 0.05 {
                return format!("FLAC {bits}-bit/{}kHz", sr_khz.round() as u64);
            }
            return format!("FLAC {bits}-bit/{sr_khz:.1}kHz");
        }
        if upper.contains("24") {
            return "FLAC 24-bit".to_string();
        }
        return "FLAC 16-bit/44.1kHz".to_string();
    }
    if upper.contains("320") {
        return "MP3 320kbps".to_string();
    }
    if upper.contains("128") {
        return "MP3 128kbps".to_string();
    }
    if upper.contains("AAC") && upper.contains("64") {
        return "AAC 64kbps".to_string();
    }
    if upper.contains("64") {
        return "MP3 64kbps".to_string();
    }
    format!("Deezer {upper}")
}
