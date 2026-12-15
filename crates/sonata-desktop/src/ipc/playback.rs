//! Playback, audio pipeline, automix, and timed lyrics DTO projections for desktop IPC.
//!
//! 1. **Lyrics Projection (`UiLyricsDto`)**: Converts synced word/line timings and speaker
//!    voice metadata into frontend-ready millisecond spans.
//! 2. **Audio & Mixing Telemetry**: Projects `AudioOutputDevice`, `AudioPipelineTelemetry`,
//!    and `MixingState` alongside lightweight `ProgressTickDto` stream ticks.
//! 3. **Delta Slices**: Defines `UiQueueSliceDto`, `UiPlaybackSliceDto`, `UiAudioSliceDto`,
//!    and `UiLyricsSliceDto` for revisioned `SnapshotDelta` IPC updates.

use crate::backend::DesktopSnapshot;
use crate::ipc::library::sanitize_ui_tracks;
use serde::Serialize;
use sonata_core::lyrics::{
    LyricLine, LyricVoice, LyricsProviderResult, LyricsState, LyricsSyncKind,
};
use sonata_core::player::{AudioBackendKind, AudioDeviceKind, BitPerfectState, RepeatMode};
use sonata_core::providers::hifi::VideoQualityStream;
use sonata_core::providers::Track;
use sonata_runtime::player::{AudioOutputDevice, AudioPipelineTelemetry, MixingState};

#[derive(Debug, Clone, Serialize)]
pub(crate) struct UiTimedWordDto {
    pub text: String,
    pub start_ms: u64,
    pub end_ms: u64,
}

#[derive(Debug, Clone, Serialize)]
pub(crate) struct UiTimedLineDto {
    pub text: String,
    pub start_ms: u64,
    pub end_ms: u64,
    pub words: Vec<UiTimedWordDto>,
    pub speaker: Option<String>,
    pub background: bool,
}

pub(crate) fn is_parenthesized_bg(text: &str) -> bool {
    let trimmed = text.trim();
    trimmed.starts_with('(') && trimmed.ends_with(')') && trimmed.len() > 2
}

pub(crate) fn timed_line_from(line: &LyricLine, next_line_start_ms: Option<u64>) -> UiTimedLineDto {
    let start_ms = (line.time_secs.max(0.0) * 1000.0).round() as u64;
    let is_bg = is_parenthesized_bg(&line.text);
    let mut words = Vec::with_capacity(line.words.len());
    for (idx, w) in line.words.iter().enumerate() {
        let ws = (w.start_secs.max(0.0) * 1000.0).round() as u64;
        let next_word_start = line
            .words
            .get(idx + 1)
            .map(|nw| (nw.start_secs.max(0.0) * 1000.0).round() as u64);
        let explicit_end = w
            .end_secs
            .map(|e| (e.max(0.0) * 1000.0).round() as u64)
            .filter(|&e| e > ws);
        let we = explicit_end.unwrap_or_else(|| {
            if let Some(nw_start) = next_word_start {
                if nw_start > ws {
                    nw_start.clamp(ws + 100, ws + 2400)
                } else {
                    ws + 260
                }
            } else if let Some(nl_start) = next_line_start_ms {
                if nl_start > ws {
                    nl_start.clamp(ws + 180, ws + 2600)
                } else {
                    ws + 450
                }
            } else {
                ws + 450
            }
        });
        words.push(UiTimedWordDto {
            text: w.text.clone(),
            start_ms: ws,
            end_ms: we,
        });
    }

    let end_ms = if let Some(last) = words.last() {
        last.end_ms.max(start_ms + 200)
    } else if is_bg {
        let natural_end =
            start_ms + ((line.text.trim().chars().count() as u64) * 85).clamp(1400, 3600);
        if let Some(nl_start) = next_line_start_ms {
            if nl_start > start_ms + 250 {
                natural_end.min(nl_start)
            } else {
                natural_end
            }
        } else {
            natural_end
        }
    } else if let Some(nl_start) = next_line_start_ms {
        if nl_start > start_ms {
            nl_start.clamp(start_ms + 300, start_ms + 8000)
        } else {
            start_ms + 3200
        }
    } else {
        start_ms + 3200
    };

    UiTimedLineDto {
        text: line.text.clone(),
        start_ms,
        end_ms,
        words,
        speaker: match line.voice {
            LyricVoice::Lead => Some("Lead".to_string()),
            LyricVoice::Counter => Some("Counter".to_string()),
        },
        background: is_bg,
    }
}

impl From<&LyricLine> for UiTimedLineDto {
    fn from(line: &LyricLine) -> Self {
        timed_line_from(line, None)
    }
}

#[derive(Debug, Clone, Serialize)]
#[serde(tag = "kind")]
pub(crate) enum UiLyricsDto {
    Empty,
    Loading,
    Synced { lines: Vec<UiTimedLineDto> },
    Plain { text: String },
    Unavailable,
}

impl From<&LyricsState> for UiLyricsDto {
    fn from(l: &LyricsState) -> Self {
        match l {
            LyricsState::Idle => Self::Empty,
            LyricsState::Loading => Self::Loading,
            LyricsState::Synced(lines) => {
                let converted = lines
                    .iter()
                    .enumerate()
                    .map(|(idx, line)| {
                        let is_bg = is_parenthesized_bg(&line.text);
                        let next_start_ms = if is_bg {
                            lines.get(idx + 1)
                        } else {
                            lines[idx + 1..]
                                .iter()
                                .find(|nl| !is_parenthesized_bg(&nl.text))
                        }
                        .map(|nl| (nl.time_secs.max(0.0) * 1000.0).round() as u64);
                        timed_line_from(line, next_start_ms)
                    })
                    .collect();
                Self::Synced { lines: converted }
            }
            LyricsState::Plain(lines) => Self::Plain {
                text: lines.join("\n"),
            },
            LyricsState::NotFound => Self::Unavailable,
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub(crate) struct AudioOutputDeviceDto {
    pub name: String,
    pub description: String,
    pub kind: AudioDeviceKind,
    pub backend: AudioBackendKind,
    pub supports_exclusive: bool,
}

impl From<&AudioOutputDevice> for AudioOutputDeviceDto {
    fn from(d: &AudioOutputDevice) -> Self {
        Self {
            name: d.name.clone(),
            description: d.description.clone(),
            kind: d.kind,
            backend: d.backend,
            supports_exclusive: d.supports_exclusive,
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub(crate) struct AudioPipelineDto {
    pub source_label: String,
    pub delivery: String,
    pub codec: Option<String>,
    pub bitrate_kbps: Option<u32>,
    pub input_sample_rate_hz: Option<u32>,
    pub input_bit_depth: Option<u8>,
    pub input_channels: Option<u32>,
    pub output_sample_rate_hz: Option<u32>,
    pub output_bit_depth: Option<u8>,
    pub output_channels: Option<u32>,
    pub resampled: bool,
    pub current_ao: Option<String>,
    pub configured_device: String,
    pub active_device: String,
    pub device_fallback_active: bool,
    pub audio_exclusive: bool,
    pub exclusive_supported: bool,
    pub bit_perfect_state: BitPerfectState,
    pub device_kind: AudioDeviceKind,
    pub dac_contention_notice: Option<String>,
}

impl From<&AudioPipelineTelemetry> for AudioPipelineDto {
    fn from(p: &AudioPipelineTelemetry) -> Self {
        let delivery = match p.delivery.as_str() {
            "offline" => "offline",
            "cached" => "cached",
            _ => "stream",
        }
        .to_string();
        Self {
            source_label: p.source_label.clone(),
            delivery,
            codec: p.codec.clone(),
            bitrate_kbps: p.bitrate_kbps,
            input_sample_rate_hz: p.input_sample_rate_hz,
            input_bit_depth: p.input_bit_depth,
            input_channels: p.input_channels,
            output_sample_rate_hz: p.output_sample_rate_hz,
            output_bit_depth: p.output_bit_depth,
            output_channels: p.output_channels,
            resampled: p.resampled,
            current_ao: p.current_ao.clone(),
            configured_device: p.configured_device.clone(),
            active_device: p.active_device.clone(),
            device_fallback_active: p.device_fallback_active,
            audio_exclusive: p.audio_exclusive,
            exclusive_supported: p.exclusive_supported,
            bit_perfect_state: p.bit_perfect_state,
            device_kind: p.device_kind,
            dac_contention_notice: p.dac_contention_notice.clone(),
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub(crate) struct MixingStateDto {
    pub active: bool,
    pub kind: String,
    pub outgoing_title: String,
    pub incoming_title: String,
    pub progress: f32,
    pub duration_secs: f64,
    pub out_bpm: Option<f64>,
    pub in_bpm: Option<f64>,
    pub current_tempo_ratio: f64,
    pub loop_bars: Option<u8>,
}

impl From<&MixingState> for MixingStateDto {
    fn from(m: &MixingState) -> Self {
        Self {
            active: m.active,
            kind: m.kind.clone(),
            outgoing_title: m.outgoing_title.clone(),
            incoming_title: m.incoming_title.clone(),
            progress: m.progress,
            duration_secs: m.duration_secs,
            out_bpm: m.out_bpm,
            in_bpm: m.in_bpm,
            current_tempo_ratio: m.current_tempo_ratio,
            loop_bars: m.loop_bars,
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub(crate) struct ProgressTickDto {
    pub position_secs: f64,
    pub duration_secs: f64,
    pub paused: bool,
    pub loading_track: bool,
    pub playback_speed: f64,
}

#[derive(Debug, Clone, Serialize)]
pub(crate) struct UiQueueSliceDto {
    pub queue: Vec<Track>,
}

impl From<&DesktopSnapshot> for UiQueueSliceDto {
    fn from(s: &DesktopSnapshot) -> Self {
        Self {
            queue: sanitize_ui_tracks(&s.queue.queue),
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub(crate) struct UiPlaybackSliceDto {
    pub current_index: Option<usize>,
    pub paused: bool,
    pub muted: bool,
    pub position_secs: f64,
    pub duration_secs: f64,
    pub volume: u8,
    pub shuffle: bool,
    pub repeat: RepeatMode,
    pub autoplay: bool,
    pub stream_badge: String,
    pub upgrading_quality: bool,
    pub loading_track: bool,
    pub playback_speed: f64,
    pub skip_silence: bool,
    pub bit_transparent_dsp: bool,
    pub sleep_timer_remaining_secs: Option<u64>,
    pub video_mode: bool,
    pub video_loading: bool,
    pub has_music_video_candidate: bool,
    pub available_video_qualities: Vec<String>,
    pub art_path: Option<String>,
    pub ambient_rgb: (u8, u8, u8),
    pub has_motion_cover: bool,
    pub motion_cover_path: Option<String>,
    pub mixing_state: Option<MixingStateDto>,
}

impl UiPlaybackSliceDto {
    pub(crate) fn from_snapshot(s: &DesktopSnapshot, live_pos: f64, live_dur: f64) -> Self {
        let p = &s.playback;
        let duration_secs = if live_dur > 0.0 {
            live_dur
        } else {
            p.duration_secs
        };
        Self {
            current_index: p.current_index,
            paused: p.paused,
            muted: p.muted,
            position_secs: live_pos,
            duration_secs,
            volume: p.volume,
            shuffle: p.shuffle,
            repeat: p.repeat,
            autoplay: s.config.autoplay,
            stream_badge: p.stream_badge.clone(),
            upgrading_quality: p.upgrading_quality,
            loading_track: p.loading_track,
            playback_speed: p.playback_speed,
            skip_silence: p.skip_silence,
            bit_transparent_dsp: p.bit_transparent_dsp,
            sleep_timer_remaining_secs: p.sleep_timer_remaining_secs,
            video_mode: p.video_mode,
            video_loading: p.video_loading,
            has_music_video_candidate: p.has_music_video_candidate,
            available_video_qualities: p
                .available_video_qualities
                .iter()
                .map(|q: &VideoQualityStream| q.quality_label.clone())
                .collect(),
            art_path: p
                .art_path
                .as_ref()
                .map(|path| path.to_string_lossy().into_owned()),
            ambient_rgb: p.ambient_rgb,
            has_motion_cover: p.motion_cover_path.is_some(),
            motion_cover_path: p
                .motion_cover_path
                .as_ref()
                .map(|path| path.to_string_lossy().into_owned()),
            mixing_state: p.mixing_state.as_ref().map(MixingStateDto::from),
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub(crate) struct UiAudioSliceDto {
    pub audio_devices: Vec<AudioOutputDeviceDto>,
    pub audio_pipeline: AudioPipelineDto,
}

impl From<&DesktopSnapshot> for UiAudioSliceDto {
    fn from(s: &DesktopSnapshot) -> Self {
        let a = &s.audio;
        Self {
            audio_devices: a
                .audio_devices
                .iter()
                .map(AudioOutputDeviceDto::from)
                .collect(),
            audio_pipeline: AudioPipelineDto::from(&a.audio_pipeline),
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub(crate) struct UiLyricsProviderDto {
    pub provider_id: String,
    pub provider_name: String,
    pub sync_kind: LyricsSyncKind,
    pub is_synced: bool,
    pub is_word_synced: bool,
}

impl From<&LyricsProviderResult> for UiLyricsProviderDto {
    fn from(r: &LyricsProviderResult) -> Self {
        Self {
            provider_id: r.provider_id.clone(),
            provider_name: r.provider_name.clone(),
            sync_kind: r.sync_kind,
            is_synced: r.sync_kind != LyricsSyncKind::Plain,
            is_word_synced: r.sync_kind == LyricsSyncKind::WordSynced,
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub(crate) struct UiLyricsSliceDto {
    pub lyrics: UiLyricsDto,
    pub lyrics_providers: Vec<UiLyricsProviderDto>,
    pub active_lyrics_provider_id: Option<String>,
    pub lyrics_offset_ms: i32,
    pub translated_lyrics: Option<Vec<String>>,
    pub romanized_lyrics: Option<Vec<String>>,
}

impl From<&DesktopSnapshot> for UiLyricsSliceDto {
    fn from(s: &DesktopSnapshot) -> Self {
        let l = &s.lyrics;
        Self {
            lyrics: UiLyricsDto::from(&l.lyrics),
            lyrics_providers: l
                .lyrics_providers
                .iter()
                .map(UiLyricsProviderDto::from)
                .collect(),
            active_lyrics_provider_id: l.active_lyrics_provider_id.clone(),
            lyrics_offset_ms: l.lyrics_offset_ms,
            translated_lyrics: l.translated_lyrics.clone(),
            romanized_lyrics: l.romanized_lyrics.clone(),
        }
    }
}
