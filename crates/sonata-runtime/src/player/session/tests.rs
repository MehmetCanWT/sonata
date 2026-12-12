//! Deterministic unit tests for [`PlaybackSession`] audio quality, transport controls,
//! sleep-timer fades, and crossfade ramps.
//!
//! 1. **Test Doubles**: `RecordingDriver` and `StaticSource` isolate actor transitions without
//!    spawning live `mpv` or `yt-dlp` subprocesses.
//! 2. **Coverage**: verifies FLAC bitrate measurement, speed/silence/video-mode switching, sleep
//!    timer fade/restore, and crossfade ramp + video-mode bypass behavior.

use super::{
    clamp_crossfade_secs, compute_crossfade_entry_volume, compute_crossfade_exit_volume,
    AudioPipelineTelemetry, PlaybackAudioDriver, PlaybackSession, PlaybackSessionConfig,
    PlaybackStreamSource, SessionCommand, SessionEvent, SessionPolicy,
};
use crate::downloads::test_support::TempTestDir;
use crate::player::mpv::{AudioOutputDevice, MpvAudioParams, MpvEvent};
use sonata_core::player::RepeatMode;
use sonata_core::providers::hifi::ResolvedStream;
use sonata_core::providers::{ProviderSource, Track};
use std::future::Future;
use std::pin::Pin;
use std::sync::{Arc, Mutex};
use std::time::Duration;
use tokio::sync::mpsc;

#[derive(Debug, Clone, PartialEq)]
enum TestDriverCall {
    Load(String),
    LoadAt(String, f64),
    Stop,
    Paused(bool),
    Seek(f64),
    Volume(u8),
    Speed(f64),
    ActiveSpeed(f64),
    SkipSilence(bool),
    Gapless(bool),
    Equalizer {
        enabled: bool,
        bands_db: [f32; 10],
        preamp_db: f32,
    },
    NormalizationMode(crate::config::NormalizationMode),
    AudioDevice(String),
    AudioExclusive(bool),
    RefreshAudioDevices,
    VideoMode {
        enabled: bool,
        url: Option<String>,
        headers: Vec<(String, String)>,
        seek_secs: Option<f64>,
    },
    PrepareSecondaryDeck,
    TeardownSecondaryDeck,
    StartOverlapNext {
        url: String,
        initial_volume: u8,
    },
    StartOverlapNextAt {
        url: String,
        initial_volume: u8,
        start_secs: f64,
    },
    OutgoingVolume(u8),
    OutgoingPaused(bool),
    OutgoingAbLoop(Option<f64>, Option<f64>),
    StopOutgoing,
    Shutdown,
}

#[derive(Default)]
struct RecordingDriver {
    calls: Mutex<Vec<TestDriverCall>>,
    dual_deck: bool,
}

impl RecordingDriver {
    fn dual_deck() -> Self {
        Self {
            calls: Mutex::new(Vec::new()),
            dual_deck: true,
        }
    }

    fn calls(&self) -> Vec<TestDriverCall> {
        self.calls.lock().expect("driver lock").clone()
    }

    fn clear_calls(&self) {
        self.calls.lock().expect("driver lock").clear();
    }
}

impl PlaybackAudioDriver for RecordingDriver {
    fn load_stream(&self, stream: &ResolvedStream) {
        self.calls
            .lock()
            .expect("driver lock")
            .push(TestDriverCall::Load(stream.url.clone()));
    }

    fn load_stream_at(&self, stream: &ResolvedStream, start_secs: f64) {
        self.calls
            .lock()
            .expect("driver lock")
            .push(TestDriverCall::LoadAt(stream.url.clone(), start_secs));
    }

    fn stop(&self) {
        self.calls
            .lock()
            .expect("driver lock")
            .push(TestDriverCall::Stop);
    }

    fn set_paused(&self, paused: bool) {
        self.calls
            .lock()
            .expect("driver lock")
            .push(TestDriverCall::Paused(paused));
    }

    fn seek_absolute(&self, secs: f64) {
        self.calls
            .lock()
            .expect("driver lock")
            .push(TestDriverCall::Seek(secs));
    }

    fn set_volume(&self, volume: u8) {
        self.calls
            .lock()
            .expect("driver lock")
            .push(TestDriverCall::Volume(volume));
    }

    fn set_speed(&self, speed: f64) {
        self.calls
            .lock()
            .expect("driver lock")
            .push(TestDriverCall::Speed(speed));
    }

    fn set_active_speed(&self, speed: f64) {
        self.calls
            .lock()
            .expect("driver lock")
            .push(TestDriverCall::ActiveSpeed(speed));
    }

    fn set_skip_silence(&self, enabled: bool) {
        self.calls
            .lock()
            .expect("driver lock")
            .push(TestDriverCall::SkipSilence(enabled));
    }

    fn set_gapless(&self, enabled: bool) {
        self.calls
            .lock()
            .expect("driver lock")
            .push(TestDriverCall::Gapless(enabled));
    }

    fn set_equalizer(&self, enabled: bool, bands_db: [f32; 10], preamp_db: f32) {
        self.calls
            .lock()
            .expect("driver lock")
            .push(TestDriverCall::Equalizer {
                enabled,
                bands_db,
                preamp_db,
            });
    }

    fn set_normalization_mode(&self, mode: crate::config::NormalizationMode) {
        self.calls
            .lock()
            .expect("driver lock")
            .push(TestDriverCall::NormalizationMode(mode));
    }

    fn set_audio_device(&self, device: &str) {
        self.calls
            .lock()
            .expect("driver lock")
            .push(TestDriverCall::AudioDevice(device.to_string()));
    }

    fn set_audio_exclusive(&self, enabled: bool) {
        self.calls
            .lock()
            .expect("driver lock")
            .push(TestDriverCall::AudioExclusive(enabled));
    }

    fn refresh_audio_devices(&self) {
        self.calls
            .lock()
            .expect("driver lock")
            .push(TestDriverCall::RefreshAudioDevices);
    }

    fn set_video_mode(
        &self,
        enabled: bool,
        url: Option<String>,
        headers: Vec<(String, String)>,
        seek_secs: Option<f64>,
    ) -> Pin<Box<dyn Future<Output = Result<(), String>> + Send + '_>> {
        self.calls
            .lock()
            .expect("driver lock")
            .push(TestDriverCall::VideoMode {
                enabled,
                url,
                headers,
                seek_secs,
            });
        Box::pin(async { Ok(()) })
    }

    fn supports_dual_deck(&self) -> bool {
        self.dual_deck
    }

    fn prepare_secondary_deck(
        &self,
    ) -> Pin<Box<dyn Future<Output = Result<(), String>> + Send + '_>> {
        self.calls
            .lock()
            .expect("driver lock")
            .push(TestDriverCall::PrepareSecondaryDeck);
        Box::pin(async { Ok(()) })
    }

    fn teardown_secondary_deck(&self) -> Pin<Box<dyn Future<Output = ()> + Send + '_>> {
        self.calls
            .lock()
            .expect("driver lock")
            .push(TestDriverCall::TeardownSecondaryDeck);
        Box::pin(async {})
    }

    fn start_overlap_next(
        &self,
        stream: &ResolvedStream,
        initial_volume: u8,
    ) -> Pin<Box<dyn Future<Output = Result<(), String>> + Send + '_>> {
        self.calls
            .lock()
            .expect("driver lock")
            .push(TestDriverCall::StartOverlapNext {
                url: stream.url.clone(),
                initial_volume,
            });
        Box::pin(async { Ok(()) })
    }

    fn start_overlap_next_at(
        &self,
        stream: &ResolvedStream,
        initial_volume: u8,
        start_secs: f64,
    ) -> Pin<Box<dyn Future<Output = Result<(), String>> + Send + '_>> {
        let mut calls = self.calls.lock().expect("driver lock");
        if start_secs.is_finite() && start_secs >= 0.05 {
            calls.push(TestDriverCall::StartOverlapNextAt {
                url: stream.url.clone(),
                initial_volume,
                start_secs,
            });
        } else {
            calls.push(TestDriverCall::StartOverlapNext {
                url: stream.url.clone(),
                initial_volume,
            });
        }
        Box::pin(async { Ok(()) })
    }

    fn set_outgoing_volume(&self, volume: u8) {
        self.calls
            .lock()
            .expect("driver lock")
            .push(TestDriverCall::OutgoingVolume(volume));
    }

    fn set_outgoing_paused(&self, paused: bool) {
        self.calls
            .lock()
            .expect("driver lock")
            .push(TestDriverCall::OutgoingPaused(paused));
    }

    fn set_outgoing_ab_loop(&self, start_secs: Option<f64>, end_secs: Option<f64>) {
        self.calls
            .lock()
            .expect("driver lock")
            .push(TestDriverCall::OutgoingAbLoop(start_secs, end_secs));
    }

    fn stop_outgoing(&self) {
        self.calls
            .lock()
            .expect("driver lock")
            .push(TestDriverCall::StopOutgoing);
    }

    fn shutdown(&self) -> Pin<Box<dyn Future<Output = ()> + Send + '_>> {
        self.calls
            .lock()
            .expect("driver lock")
            .push(TestDriverCall::Shutdown);
        Box::pin(async {})
    }
}

struct StaticSource {
    stream: ResolvedStream,
}

impl PlaybackStreamSource for StaticSource {
    fn resolve_fast(
        &self,
        _track: Track,
    ) -> Pin<Box<dyn Future<Output = Result<ResolvedStream, String>> + Send>> {
        let s = self.stream.clone();
        Box::pin(async move { Ok(s) })
    }

    fn resolve_recovery(
        &self,
        _track: Track,
    ) -> Pin<Box<dyn Future<Output = Result<ResolvedStream, String>> + Send>> {
        let s = self.stream.clone();
        Box::pin(async move { Ok(s) })
    }

    fn resolve_hifi_upgrade(
        &self,
        _track: Track,
        _current: ResolvedStream,
        _allow_hifi: bool,
    ) -> Pin<Box<dyn Future<Output = Option<ResolvedStream>> + Send>> {
        Box::pin(async { None })
    }

    fn precache_hifi_audio(
        &self,
        _track: Track,
        _allow_hifi: bool,
    ) -> Pin<Box<dyn Future<Output = Option<ResolvedStream>> + Send>> {
        Box::pin(async { None })
    }
}

fn make_track(id: &str, duration_secs: u64) -> Track {
    make_track_with_album(id, "Album", duration_secs)
}

fn make_track_with_album(id: &str, album: &str, duration_secs: u64) -> Track {
    Track {
        id: id.to_string(),
        title: format!("Track {id}"),
        artist: "Artist".to_string(),
        album: album.to_string(),
        duration_secs: Some(duration_secs),
        thumbnail_url: None,
        source: ProviderSource::YouTubeMusic,
        audio_badge: None,
        set_video_id: None,
        liked: false,
        album_id: None,
        is_explicit: false,
    }
}

fn fast_test_config() -> PlaybackSessionConfig {
    PlaybackSessionConfig {
        client_name: "session-unit-test",
        initial_volume: 80,
        initial_muted: false,
        initial_shuffle: false,
        initial_repeat: RepeatMode::Off,
        initial_gapless: true,
        initial_crossfade_secs: 0,
        initial_automix_enabled: false,
        automix_service: None,
        initial_eq_enabled: false,
        initial_eq_bands_db: [0.0; 10],
        initial_eq_preamp_db: 0.0,
        initial_normalization_mode: crate::config::NormalizationMode::Off,
        initial_audio_device: crate::config::DEFAULT_AUDIO_DEVICE.to_string(),
        initial_audio_exclusive: false,
        policy: SessionPolicy {
            hifi_substitution: false,
            jiosaavn_enabled: false,
            cache_enabled: false,
        },
        stale_error_grace: Duration::from_millis(50),
        shutdown_timeout: Duration::from_millis(500),
        tick_interval: Duration::from_millis(40),
        position_steering: false,
    }
}

async fn recv_event_matching<F>(
    events: &mut mpsc::Receiver<SessionEvent>,
    mut pred: F,
) -> SessionEvent
where
    F: FnMut(&SessionEvent) -> bool,
{
    tokio::time::timeout(Duration::from_secs(4), async {
        while let Some(ev) = events.recv().await {
            if pred(&ev) {
                return ev;
            }
        }
        panic!("session event channel closed before matching event arrived");
    })
    .await
    .expect("timed out waiting for SessionEvent")
}

#[tokio::test]
async fn emits_measured_audio_quality_for_live_and_local_flac_streams() {
    let dir = TempTestDir::new("session_local_flac");
    let flac_path = dir.path().join("lossless.flac");
    // 198_000 bytes over 1.8s -> 880 kbps exact
    std::fs::write(&flac_path, vec![0u8; 198_000]).expect("write test flac");

    let driver = Arc::new(RecordingDriver::default());
    let source = Arc::new(StaticSource {
        stream: ResolvedStream {
            url: flac_path.to_string_lossy().into_owned(),
            badge: "FLAC · Local".to_string(),
            headers: Vec::new(),
        },
    });
    let (mpv_tx, mpv_rx) = mpsc::channel(32);
    let mut session = PlaybackSession::spawn(
        fast_test_config(),
        Arc::clone(&driver) as Arc<dyn PlaybackAudioDriver>,
        source,
        mpv_rx,
    );

    session
        .handle
        .send(SessionCommand::PlayQueue {
            tracks: vec![make_track("local-flac", 2)],
            start_index: 0,
            push_history: false,
        })
        .await
        .expect("play queue");

    recv_event_matching(&mut session.events, |e| {
        matches!(e, SessionEvent::StreamLoaded { .. })
    })
    .await;

    mpv_tx.send(MpvEvent::PlaybackStarted).await.unwrap();
    mpv_tx.send(MpvEvent::Duration(1.8)).await.unwrap();
    mpv_tx
        .send(MpvEvent::AudioCodec(Some("flac".to_string())))
        .await
        .unwrap();
    mpv_tx
        .send(MpvEvent::AudioParams(Some(MpvAudioParams {
            sample_rate_hz: Some(44100),
            bit_depth: Some(16),
            format: Some("s16".to_string()),
            channels: Some(2),
        })))
        .await
        .unwrap();

    let local_ev = recv_event_matching(&mut session.events, |e| {
        matches!(
            e,
            SessionEvent::AudioQualityUpdated { badge, .. }
                if badge == "FLAC · 880 kbps · 16-bit/44.1kHz"
        )
    })
    .await;
    assert!(matches!(
        local_ev,
        SessionEvent::AudioQualityUpdated {
            bitrate_kbps: Some(880),
            sample_rate_hz: Some(44100),
            bit_depth: Some(16),
            ..
        }
    ));

    // Live audio-bitrate overrides file-size calculation when present (e.g., 24-bit/96kHz stream)
    mpv_tx
        .send(MpvEvent::AudioBitrate(Some(2_450_000)))
        .await
        .unwrap();
    mpv_tx
        .send(MpvEvent::AudioParams(Some(MpvAudioParams {
            sample_rate_hz: Some(96000),
            bit_depth: Some(24),
            format: Some("s24".to_string()),
            channels: Some(2),
        })))
        .await
        .unwrap();

    recv_event_matching(&mut session.events, |e| {
        matches!(
            e,
            SessionEvent::AudioQualityUpdated { badge, .. }
                if badge == "FLAC · 2450 kbps · 24-bit/96kHz"
        )
    })
    .await;

    session.handle.shutdown().await;
}

#[tokio::test]
async fn stabilizes_vbr_audio_bitrate_without_badge_flicker() {
    let driver = Arc::new(RecordingDriver::default());
    let source = Arc::new(StaticSource {
        stream: ResolvedStream {
            url: "https://cdn.example.com/audio.m4a".to_string(),
            badge: "AAC 320kbps · JioSaavn".to_string(),
            headers: Vec::new(),
        },
    });
    let (mpv_tx, mpv_rx) = mpsc::channel(32);
    let mut session = PlaybackSession::spawn(
        fast_test_config(),
        Arc::clone(&driver) as Arc<dyn PlaybackAudioDriver>,
        source,
        mpv_rx,
    );

    session
        .handle
        .send(SessionCommand::PlayQueue {
            tracks: vec![make_track("vbr-1", 180)],
            start_index: 0,
            push_history: false,
        })
        .await
        .expect("play queue");

    recv_event_matching(&mut session.events, |e| {
        matches!(e, SessionEvent::StreamLoaded { .. })
    })
    .await;

    mpv_tx.send(MpvEvent::PlaybackStarted).await.unwrap();
    mpv_tx
        .send(MpvEvent::AudioCodec(Some("aac".to_string())))
        .await
        .unwrap();

    for bps in [321_000_u64, 314_000, 328_000, 309_000] {
        mpv_tx
            .send(MpvEvent::AudioBitrate(Some(bps)))
            .await
            .unwrap();
    }

    recv_event_matching(&mut session.events, |e| {
        matches!(
            e,
            SessionEvent::AudioQualityUpdated { badge, bitrate_kbps: Some(320), .. }
                if badge == "AAC · 320 kbps"
        )
    })
    .await;

    // Drain briefly to verify no 321/314/328/309 kbps jitter badges were emitted.
    while let Ok(Some(ev)) =
        tokio::time::timeout(Duration::from_millis(60), session.events.recv()).await
    {
        if let SessionEvent::AudioQualityUpdated { badge, .. } = ev {
            assert_eq!(badge, "AAC · 320 kbps");
        }
    }

    session.handle.shutdown().await;
}

#[tokio::test]
async fn handles_speed_skip_silence_and_video_mode_switch() {
    let driver = Arc::new(RecordingDriver::default());
    let source = Arc::new(StaticSource {
        stream: ResolvedStream {
            url: "https://example.com/audio.webm".to_string(),
            badge: "OPUS 256kbps · Extreme".to_string(),
            headers: vec![("User-Agent".to_string(), "SonataTest/1.0".to_string())],
        },
    });
    let (mpv_tx, mpv_rx) = mpsc::channel(32);
    let mut session = PlaybackSession::spawn(
        fast_test_config(),
        Arc::clone(&driver) as Arc<dyn PlaybackAudioDriver>,
        source,
        mpv_rx,
    );

    session
        .handle
        .send(SessionCommand::PlayQueue {
            tracks: vec![make_track("vid-1", 180)],
            start_index: 0,
            push_history: false,
        })
        .await
        .unwrap();
    recv_event_matching(&mut session.events, |e| {
        matches!(e, SessionEvent::StreamLoaded { .. })
    })
    .await;
    mpv_tx.send(MpvEvent::PlaybackStarted).await.unwrap();
    mpv_tx.send(MpvEvent::Position(42.5)).await.unwrap();

    // Speed clamping
    session
        .handle
        .send(SessionCommand::SetPlaybackSpeed(4.0))
        .await
        .unwrap();
    recv_event_matching(&mut session.events, |e| {
        matches!(
            e,
            SessionEvent::PlaybackOptionsChanged { playback_speed, .. }
                if (*playback_speed - 2.0).abs() < 1e-6
        )
    })
    .await;

    // Enable skip silence in audio mode
    session
        .handle
        .send(SessionCommand::SetSkipSilence(true))
        .await
        .unwrap();
    recv_event_matching(&mut session.events, |e| {
        matches!(
            e,
            SessionEvent::PlaybackOptionsChanged {
                skip_silence: true,
                video_mode: false,
                ..
            }
        )
    })
    .await;

    // Switch to video mode: skip_silence auto-disables and preserves headers & position
    session
        .handle
        .send(SessionCommand::SetVideoMode {
            enabled: true,
            url: Some("https://example.com/video720.mp4".to_string()),
            headers: vec![(
                "Referer".to_string(),
                "https://music.youtube.com/".to_string(),
            )],
            seek_secs: Some(42.5),
        })
        .await
        .unwrap();
    recv_event_matching(&mut session.events, |e| {
        matches!(
            e,
            SessionEvent::PlaybackOptionsChanged {
                skip_silence: false,
                video_mode: true,
                ..
            }
        )
    })
    .await;

    // Exit video mode: skip_silence preference resumes
    session
        .handle
        .send(SessionCommand::SetVideoMode {
            enabled: false,
            url: None,
            headers: Vec::new(),
            seek_secs: Some(50.0),
        })
        .await
        .unwrap();
    recv_event_matching(&mut session.events, |e| {
        matches!(
            e,
            SessionEvent::PlaybackOptionsChanged {
                skip_silence: true,
                video_mode: false,
                ..
            }
        )
    })
    .await;

    let calls = driver.calls();
    assert!(calls.contains(&TestDriverCall::Speed(2.0)));
    assert!(calls.contains(&TestDriverCall::SkipSilence(true)));
    assert!(calls.contains(&TestDriverCall::SkipSilence(false)));
    assert!(calls.iter().any(|c| matches!(
        c,
        TestDriverCall::VideoMode {
            enabled: true,
            url: Some(u),
            headers,
            seek_secs: Some(pos),
        } if u == "https://example.com/video720.mp4"
            && headers == &vec![("Referer".to_string(), "https://music.youtube.com/".to_string())]
            && (*pos - 42.5).abs() < 1e-6
    )));

    session.handle.shutdown().await;
}

#[tokio::test]
async fn sleep_timer_fades_volume_pauses_and_restores_volume() {
    let driver = Arc::new(RecordingDriver::default());
    let source = Arc::new(StaticSource {
        stream: ResolvedStream {
            url: "https://example.com/audio.webm".to_string(),
            badge: "AAC · 320 kbps".to_string(),
            headers: Vec::new(),
        },
    });
    let (mpv_tx, mpv_rx) = mpsc::channel(32);
    let mut session = PlaybackSession::spawn(
        fast_test_config(),
        Arc::clone(&driver) as Arc<dyn PlaybackAudioDriver>,
        source,
        mpv_rx,
    );

    session
        .handle
        .send(SessionCommand::PlayQueue {
            tracks: vec![make_track("sleep-1", 300)],
            start_index: 0,
            push_history: false,
        })
        .await
        .unwrap();
    recv_event_matching(&mut session.events, |e| {
        matches!(e, SessionEvent::StreamLoaded { .. })
    })
    .await;
    mpv_tx.send(MpvEvent::PlaybackStarted).await.unwrap();

    // 1-second sleep timer enters fade immediately (min(5s, 1s) = 1s fade) and pauses + restores 80
    session
        .handle
        .send(SessionCommand::SetSleepTimer(Some(1)))
        .await
        .unwrap();

    recv_event_matching(&mut session.events, |e| {
        matches!(e, SessionEvent::PausedChanged { paused: true, .. })
    })
    .await;
    recv_event_matching(&mut session.events, |e| {
        matches!(
            e,
            SessionEvent::PlaybackOptionsChanged {
                sleep_timer_remaining_secs: None,
                ..
            }
        )
    })
    .await;

    let volumes: Vec<u8> = driver
        .calls()
        .into_iter()
        .filter_map(|c| match c {
            TestDriverCall::Volume(v) => Some(v),
            _ => None,
        })
        .collect();
    assert!(
        volumes.iter().any(|&v| v < 80),
        "expected smooth fade volumes below 80, got {volumes:?}"
    );
    assert_eq!(
        volumes.last().copied(),
        Some(80),
        "expected volume restored to 80 after pause, got {volumes:?}"
    );

    session.handle.shutdown().await;
}

#[tokio::test]
async fn handles_gapless_and_crossfade_ramp_bypassed_in_video_mode() {
    assert_eq!(clamp_crossfade_secs(0), 0);
    assert_eq!(clamp_crossfade_secs(7), 7);
    assert_eq!(clamp_crossfade_secs(99), 12);
    assert_eq!(compute_crossfade_exit_volume(80, 2.0, 4.0), 40);
    assert_eq!(compute_crossfade_exit_volume(80, 0.0, 4.0), 0);
    assert_eq!(compute_crossfade_entry_volume(80, 1.0, 4.0), 20);
    assert_eq!(compute_crossfade_entry_volume(80, 4.0, 4.0), 80);

    let driver = Arc::new(RecordingDriver::default());
    let source = Arc::new(StaticSource {
        stream: ResolvedStream {
            url: "https://example.com/audio.webm".to_string(),
            badge: "OPUS 256kbps".to_string(),
            headers: Vec::new(),
        },
    });
    let (mpv_tx, mpv_rx) = mpsc::channel(32);
    let mut session = PlaybackSession::spawn(
        fast_test_config(),
        Arc::clone(&driver) as Arc<dyn PlaybackAudioDriver>,
        source,
        mpv_rx,
    );

    session
        .handle
        .send(SessionCommand::SetGapless(false))
        .await
        .unwrap();
    session
        .handle
        .send(SessionCommand::SetCrossfade(15))
        .await
        .unwrap();
    session
        .handle
        .send(SessionCommand::PlayQueue {
            tracks: vec![
                make_track_with_album("cf-1", "Album A", 20),
                make_track_with_album("cf-2", "Album B", 20),
            ],
            start_index: 0,
            push_history: false,
        })
        .await
        .unwrap();
    recv_event_matching(&mut session.events, |e| {
        matches!(e, SessionEvent::StreamLoaded { .. })
    })
    .await;
    mpv_tx.send(MpvEvent::PlaybackStarted).await.unwrap();
    mpv_tx.send(MpvEvent::Duration(20.0)).await.unwrap();

    // Advance into the final 8s (capped at 40% of 20s = 8s) so exit ramp lowers volume below 80.
    mpv_tx.send(MpvEvent::Position(16.0)).await.unwrap();
    tokio::time::sleep(Duration::from_millis(120)).await;

    let exit_vols: Vec<u8> = driver
        .calls()
        .into_iter()
        .filter_map(|c| match c {
            TestDriverCall::Volume(v) => Some(v),
            _ => None,
        })
        .collect();
    assert!(
        exit_vols.iter().any(|&v| v < 80),
        "expected crossfade exit volume ramp below 80, got {exit_vols:?}"
    );

    // Video mode automatically bypasses crossfade and restores configured volume 80.
    session
        .handle
        .send(SessionCommand::SetVideoMode {
            enabled: true,
            url: Some("https://example.com/vid.mp4".to_string()),
            headers: Vec::new(),
            seek_secs: Some(16.0),
        })
        .await
        .unwrap();
    recv_event_matching(&mut session.events, |e| {
        matches!(
            e,
            SessionEvent::PlaybackOptionsChanged {
                video_mode: true,
                ..
            }
        )
    })
    .await;

    let after_video_vols: Vec<u8> = driver
        .calls()
        .into_iter()
        .filter_map(|c| match c {
            TestDriverCall::Volume(v) => Some(v),
            _ => None,
        })
        .collect();
    assert_eq!(after_video_vols.last().copied(), Some(80));

    // Exit video mode and trigger natural track end -> next track fades in from 0.
    session
        .handle
        .send(SessionCommand::SetVideoMode {
            enabled: false,
            url: None,
            headers: Vec::new(),
            seek_secs: Some(18.0),
        })
        .await
        .unwrap();
    recv_event_matching(&mut session.events, |e| {
        matches!(
            e,
            SessionEvent::PlaybackOptionsChanged {
                video_mode: false,
                ..
            }
        )
    })
    .await;
    mpv_tx.send(MpvEvent::PlaybackStarted).await.unwrap();
    mpv_tx.send(MpvEvent::Position(18.5)).await.unwrap();
    tokio::time::sleep(Duration::from_millis(90)).await;
    mpv_tx.send(MpvEvent::TrackEnded).await.unwrap();
    recv_event_matching(
        &mut session.events,
        |e| matches!(e, SessionEvent::StreamLoaded { track_id, .. } if track_id == "cf-2"),
    )
    .await;
    mpv_tx.send(MpvEvent::PlaybackStarted).await.unwrap();
    tokio::time::sleep(Duration::from_millis(120)).await;

    let calls = driver.calls();
    assert!(calls.contains(&TestDriverCall::Gapless(false)));
    assert!(
        calls.contains(&TestDriverCall::Volume(0)),
        "expected entry fade-in starting from 0, got {calls:?}"
    );

    session.handle.shutdown().await;
}

struct UpgradeableSource {
    base: ResolvedStream,
    upgraded: ResolvedStream,
    upgrade_calls: Arc<std::sync::atomic::AtomicUsize>,
}

impl PlaybackStreamSource for UpgradeableSource {
    fn resolve_fast(
        &self,
        _track: Track,
    ) -> Pin<Box<dyn Future<Output = Result<ResolvedStream, String>> + Send>> {
        let s = self.base.clone();
        Box::pin(async move { Ok(s) })
    }

    fn resolve_recovery(
        &self,
        _track: Track,
    ) -> Pin<Box<dyn Future<Output = Result<ResolvedStream, String>> + Send>> {
        let s = self.base.clone();
        Box::pin(async move { Ok(s) })
    }

    fn resolve_hifi_upgrade(
        &self,
        _track: Track,
        _current: ResolvedStream,
        _allow_hifi: bool,
    ) -> Pin<Box<dyn Future<Output = Option<ResolvedStream>> + Send>> {
        let calls = Arc::clone(&self.upgrade_calls);
        let u = self.upgraded.clone();
        Box::pin(async move {
            calls.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
            Some(u)
        })
    }

    fn precache_hifi_audio(
        &self,
        _track: Track,
        _allow_hifi: bool,
    ) -> Pin<Box<dyn Future<Output = Option<ResolvedStream>> + Send>> {
        Box::pin(async { None })
    }
}

#[tokio::test]
async fn video_mode_blocks_hifi_upgrade_tracks_video_errors_and_preserves_paused_state() {
    use std::sync::atomic::{AtomicUsize, Ordering};

    let driver = Arc::new(RecordingDriver::default());
    let upgrade_calls = Arc::new(AtomicUsize::new(0));
    let source = Arc::new(UpgradeableSource {
        base: ResolvedStream {
            url: "https://example.com/audio-base.webm".to_string(),
            badge: "OPUS 128kbps".to_string(),
            headers: Vec::new(),
        },
        upgraded: ResolvedStream {
            url: "https://example.com/audio-hifi.flac".to_string(),
            badge: "FLAC · 900 kbps".to_string(),
            headers: Vec::new(),
        },
        upgrade_calls: Arc::clone(&upgrade_calls),
    });
    let mut cfg = fast_test_config();
    cfg.policy.hifi_substitution = true;
    cfg.initial_gapless = false;
    cfg.initial_muted = true;

    let (mpv_tx, mpv_rx) = mpsc::channel(32);
    let mut session = PlaybackSession::spawn(
        cfg,
        Arc::clone(&driver) as Arc<dyn PlaybackAudioDriver>,
        source,
        mpv_rx,
    );

    // Initial gapless and muted flags are pushed to driver on startup.
    tokio::time::sleep(Duration::from_millis(30)).await;
    let startup_calls = driver.calls();
    assert!(startup_calls.contains(&TestDriverCall::Gapless(false)));
    assert!(startup_calls.contains(&TestDriverCall::Volume(0)));

    session
        .handle
        .send(SessionCommand::PlayQueue {
            tracks: vec![make_track("v-err-1", 180)],
            start_index: 0,
            push_history: false,
        })
        .await
        .unwrap();
    recv_event_matching(&mut session.events, |e| {
        matches!(e, SessionEvent::StreamLoaded { .. })
    })
    .await;
    mpv_tx.send(MpvEvent::PlaybackStarted).await.unwrap();
    recv_event_matching(&mut session.events, |e| {
        matches!(e, SessionEvent::PlaybackStarted { .. })
    })
    .await;

    // Pause before switching to video mode; transient PlaybackStarted/Paused(false) must keep paused.
    session
        .handle
        .send(SessionCommand::SetPaused(true))
        .await
        .unwrap();
    recv_event_matching(&mut session.events, |e| {
        matches!(e, SessionEvent::PausedChanged { paused: true, .. })
    })
    .await;

    let upgrades_before_video = upgrade_calls.load(Ordering::SeqCst);
    session
        .handle
        .send(SessionCommand::SetVideoMode {
            enabled: true,
            url: Some("https://example.com/video720.mp4".to_string()),
            headers: Vec::new(),
            seek_secs: Some(15.0),
        })
        .await
        .unwrap();
    recv_event_matching(&mut session.events, |e| {
        matches!(
            e,
            SessionEvent::PlaybackOptionsChanged {
                video_mode: true,
                ..
            }
        )
    })
    .await;

    mpv_tx.send(MpvEvent::Paused(false)).await.unwrap();
    mpv_tx.send(MpvEvent::PlaybackStarted).await.unwrap();
    tokio::time::sleep(Duration::from_millis(40)).await;
    assert!(session.handle.progress().paused);

    // Triggering policy update while in video mode must NOT fire Hi-Fi audio upgrade.
    session
        .handle
        .send(SessionCommand::UpdatePolicy {
            policy: SessionPolicy {
                hifi_substitution: true,
                jiosaavn_enabled: false,
                cache_enabled: true,
            },
            trigger_upgrade: true,
        })
        .await
        .unwrap();
    tokio::time::sleep(Duration::from_millis(40)).await;
    assert_eq!(upgrade_calls.load(Ordering::SeqCst), upgrades_before_video);

    // Video stream PlaybackError must NOT be dropped as stale.
    tokio::time::sleep(Duration::from_millis(60)).await;
    mpv_tx
        .send(MpvEvent::PlaybackError {
            error: "video 403".to_string(),
            file: Some("https://example.com/video720.mp4".to_string()),
        })
        .await
        .unwrap();
    recv_event_matching(&mut session.events, |e| {
        matches!(e, SessionEvent::RecoveryStarted { .. })
    })
    .await;

    session.handle.shutdown().await;
}

#[tokio::test]
async fn stream_upgrade_preserves_paused_state_and_non_recoverable_eof_unfreezes() {
    let driver = Arc::new(RecordingDriver::default());
    let source = Arc::new(UpgradeableSource {
        base: ResolvedStream {
            url: "/tmp/local_unknown_dur.mp3".to_string(),
            badge: "MP3 · Local".to_string(),
            headers: Vec::new(),
        },
        upgraded: ResolvedStream {
            url: "https://example.com/upgraded.flac".to_string(),
            badge: "FLAC · 900 kbps".to_string(),
            headers: Vec::new(),
        },
        upgrade_calls: Arc::new(std::sync::atomic::AtomicUsize::new(0)),
    });
    let mut cfg = fast_test_config();
    cfg.policy.hifi_substitution = true;

    let (mpv_tx, mpv_rx) = mpsc::channel(32);
    let mut session = PlaybackSession::spawn(
        cfg,
        Arc::clone(&driver) as Arc<dyn PlaybackAudioDriver>,
        source,
        mpv_rx,
    );

    let mut t1 = make_track("eof-1", 0);
    t1.duration_secs = None;
    let t2 = make_track("eof-2", 120);

    session
        .handle
        .send(SessionCommand::PlayQueue {
            tracks: vec![t1, t2],
            start_index: 0,
            push_history: false,
        })
        .await
        .unwrap();
    recv_event_matching(
        &mut session.events,
        |e| matches!(e, SessionEvent::StreamLoaded { track_id, .. } if track_id == "eof-1"),
    )
    .await;
    mpv_tx.send(MpvEvent::PlaybackStarted).await.unwrap();
    recv_event_matching(&mut session.events, |e| {
        matches!(e, SessionEvent::StreamUpgraded { .. })
    })
    .await;
    mpv_tx.send(MpvEvent::PlaybackStarted).await.unwrap();

    // Wait past stale_error_grace, then emit TrackEnded with duration_secs == 0.0 -> must advance to eof-2.
    tokio::time::sleep(Duration::from_millis(70)).await;
    mpv_tx.send(MpvEvent::TrackEnded).await.unwrap();
    recv_event_matching(&mut session.events, |e| {
        matches!(
            e,
            SessionEvent::TrackEnded {
                track_id,
                advancing: true,
                ..
            } if track_id == "eof-1"
        )
    })
    .await;
    recv_event_matching(
        &mut session.events,
        |e| matches!(e, SessionEvent::StreamLoaded { track_id, .. } if track_id == "eof-2"),
    )
    .await;

    // Also verify paused state survives StreamUpgrade when paused while upgrade is in flight.
    struct GatedUpgradeSource {
        base: ResolvedStream,
        upgraded: ResolvedStream,
        gate: Arc<tokio::sync::Notify>,
    }
    impl PlaybackStreamSource for GatedUpgradeSource {
        fn resolve_fast(
            &self,
            _track: Track,
        ) -> Pin<Box<dyn Future<Output = Result<ResolvedStream, String>> + Send>> {
            let s = self.base.clone();
            Box::pin(async move { Ok(s) })
        }
        fn resolve_recovery(
            &self,
            _track: Track,
        ) -> Pin<Box<dyn Future<Output = Result<ResolvedStream, String>> + Send>> {
            let s = self.base.clone();
            Box::pin(async move { Ok(s) })
        }
        fn resolve_hifi_upgrade(
            &self,
            _track: Track,
            _current: ResolvedStream,
            _allow_hifi: bool,
        ) -> Pin<Box<dyn Future<Output = Option<ResolvedStream>> + Send>> {
            let gate = Arc::clone(&self.gate);
            let u = self.upgraded.clone();
            Box::pin(async move {
                gate.notified().await;
                Some(u)
            })
        }
        fn precache_hifi_audio(
            &self,
            _track: Track,
            _allow_hifi: bool,
        ) -> Pin<Box<dyn Future<Output = Option<ResolvedStream>> + Send>> {
            Box::pin(async { None })
        }
    }

    session.handle.shutdown().await;

    let gate = Arc::new(tokio::sync::Notify::new());
    let gated_driver = Arc::new(RecordingDriver::default());
    let gated_source = Arc::new(GatedUpgradeSource {
        base: ResolvedStream {
            url: "https://example.com/base.webm".to_string(),
            badge: "OPUS 128kbps".to_string(),
            headers: Vec::new(),
        },
        upgraded: ResolvedStream {
            url: "https://example.com/hifi.flac".to_string(),
            badge: "FLAC · 900 kbps".to_string(),
            headers: Vec::new(),
        },
        gate: Arc::clone(&gate),
    });
    let mut gated_cfg = fast_test_config();
    gated_cfg.policy.hifi_substitution = true;
    let (mpv_tx2, mpv_rx2) = mpsc::channel(32);
    let mut gated_session = PlaybackSession::spawn(
        gated_cfg,
        Arc::clone(&gated_driver) as Arc<dyn PlaybackAudioDriver>,
        gated_source,
        mpv_rx2,
    );
    gated_session
        .handle
        .send(SessionCommand::PlayQueue {
            tracks: vec![make_track("upg-pause-1", 180)],
            start_index: 0,
            push_history: false,
        })
        .await
        .unwrap();
    recv_event_matching(&mut gated_session.events, |e| {
        matches!(e, SessionEvent::StreamLoaded { .. })
    })
    .await;
    mpv_tx2.send(MpvEvent::PlaybackStarted).await.unwrap();
    recv_event_matching(&mut gated_session.events, |e| {
        matches!(e, SessionEvent::UpgradeStarted { .. })
    })
    .await;

    // Pause before the upgrade completes, then release the upgrade.
    gated_session
        .handle
        .send(SessionCommand::SetPaused(true))
        .await
        .unwrap();
    recv_event_matching(&mut gated_session.events, |e| {
        matches!(e, SessionEvent::PausedChanged { paused: true, .. })
    })
    .await;
    gate.notify_one();
    recv_event_matching(&mut gated_session.events, |e| {
        matches!(e, SessionEvent::StreamUpgraded { .. })
    })
    .await;
    mpv_tx2.send(MpvEvent::Paused(false)).await.unwrap();
    mpv_tx2.send(MpvEvent::PlaybackStarted).await.unwrap();
    tokio::time::sleep(Duration::from_millis(40)).await;
    assert!(gated_session.handle.progress().paused);

    gated_session.handle.shutdown().await;
}

#[tokio::test]
async fn crossfade_exit_restores_volume_on_backward_seek_and_next_track_removal() {
    let driver = Arc::new(RecordingDriver::default());
    let source = Arc::new(StaticSource {
        stream: ResolvedStream {
            url: "https://example.com/audio.webm".to_string(),
            badge: "OPUS 256kbps".to_string(),
            headers: Vec::new(),
        },
    });
    let (mpv_tx, mpv_rx) = mpsc::channel(32);
    let mut session = PlaybackSession::spawn(
        fast_test_config(),
        Arc::clone(&driver) as Arc<dyn PlaybackAudioDriver>,
        source,
        mpv_rx,
    );

    session
        .handle
        .send(SessionCommand::SetCrossfade(8))
        .await
        .unwrap();
    session
        .handle
        .send(SessionCommand::PlayQueue {
            tracks: vec![
                make_track_with_album("cf-seek-1", "Album A", 20),
                make_track_with_album("cf-seek-2", "Album B", 20),
            ],
            start_index: 0,
            push_history: false,
        })
        .await
        .unwrap();
    recv_event_matching(&mut session.events, |e| {
        matches!(e, SessionEvent::StreamLoaded { .. })
    })
    .await;
    mpv_tx.send(MpvEvent::PlaybackStarted).await.unwrap();
    mpv_tx.send(MpvEvent::Duration(20.0)).await.unwrap();

    // Enter fade window (final 8s).
    mpv_tx.send(MpvEvent::Position(16.0)).await.unwrap();
    tokio::time::sleep(Duration::from_millis(100)).await;
    let last_vol = driver
        .calls()
        .into_iter()
        .filter_map(|c| match c {
            TestDriverCall::Volume(v) => Some(v),
            _ => None,
        })
        .next_back()
        .unwrap();
    assert!(last_vol < 80, "expected attenuated volume, got {last_vol}");

    // Seek backward out of fade window -> volume immediately restores to 80.
    session
        .handle
        .send(SessionCommand::SeekAbsolute(4.0))
        .await
        .unwrap();
    recv_event_matching(&mut session.events, |e| {
        matches!(e, SessionEvent::Seeked { .. })
    })
    .await;
    let vol_after_seek = driver
        .calls()
        .into_iter()
        .filter_map(|c| match c {
            TestDriverCall::Volume(v) => Some(v),
            _ => None,
        })
        .next_back();
    assert_eq!(vol_after_seek, Some(80));

    // Re-enter fade window, then remove next track -> volume restores to 80.
    mpv_tx.send(MpvEvent::Position(16.0)).await.unwrap();
    tokio::time::sleep(Duration::from_millis(100)).await;
    session
        .handle
        .send(SessionCommand::RemoveFromQueue(1))
        .await
        .unwrap();
    recv_event_matching(&mut session.events, |e| {
        matches!(e, SessionEvent::QueueChanged { .. })
    })
    .await;
    let vol_after_remove = driver
        .calls()
        .into_iter()
        .filter_map(|c| match c {
            TestDriverCall::Volume(v) => Some(v),
            _ => None,
        })
        .next_back();
    assert_eq!(vol_after_remove, Some(80));

    session.handle.shutdown().await;
}

#[tokio::test]
async fn full_event_channel_does_not_stall_session_actor() {
    let driver = Arc::new(RecordingDriver::default());
    let source = Arc::new(StaticSource {
        stream: ResolvedStream {
            url: "https://example.com/audio.webm".to_string(),
            badge: "OPUS 256kbps".to_string(),
            headers: Vec::new(),
        },
    });
    let (mpv_tx, mpv_rx) = mpsc::channel(32);
    let session = PlaybackSession::spawn(
        fast_test_config(),
        Arc::clone(&driver) as Arc<dyn PlaybackAudioDriver>,
        source,
        mpv_rx,
    );

    session
        .handle
        .send(SessionCommand::PlayQueue {
            tracks: vec![make_track("stall-1", 300)],
            start_index: 0,
            push_history: false,
        })
        .await
        .unwrap();
    mpv_tx.send(MpvEvent::PlaybackStarted).await.unwrap();

    // Intentionally never drain `session.events` while overflowing SESSION_EVENT_CAPACITY (128).
    for i in 0..160u32 {
        session
            .handle
            .send(SessionCommand::SeekAbsolute(f64::from(i)))
            .await
            .unwrap();
    }

    let report = tokio::time::timeout(Duration::from_secs(2), session.handle.shutdown())
        .await
        .expect("session actor must shut down without stalling on full event channel");
    assert!(report.tasks_joined_cleanly);
}

#[tokio::test]
async fn pushes_initial_and_updated_equalizer_and_normalization_to_driver() {
    use crate::config::NormalizationMode;

    let driver = Arc::new(RecordingDriver::default());
    let source = Arc::new(StaticSource {
        stream: ResolvedStream {
            url: "https://example.com/audio.webm".to_string(),
            badge: "OPUS 256kbps".to_string(),
            headers: Vec::new(),
        },
    });
    let mut cfg = fast_test_config();
    cfg.initial_eq_enabled = true;
    cfg.initial_eq_bands_db = [15.0, 2.5, 0.0, -20.0, f32::NAN, 1.0, 0.0, -1.5, 0.0, 2.0];
    cfg.initial_normalization_mode = NormalizationMode::ReplayGainTrack;

    let (_mpv_tx, mpv_rx) = mpsc::channel(16);
    let session = PlaybackSession::spawn(
        cfg,
        Arc::clone(&driver) as Arc<dyn PlaybackAudioDriver>,
        source,
        mpv_rx,
    );

    tokio::time::sleep(Duration::from_millis(30)).await;
    let startup_calls = driver.calls();
    assert!(startup_calls.contains(&TestDriverCall::Equalizer {
        enabled: true,
        bands_db: [12.0, 2.5, 0.0, -12.0, 0.0, 1.0, 0.0, -1.5, 0.0, 2.0],
        preamp_db: 0.0,
    }));
    assert!(startup_calls.contains(&TestDriverCall::NormalizationMode(
        NormalizationMode::ReplayGainTrack
    )));

    session
        .handle
        .send(SessionCommand::SetEqualizer {
            enabled: true,
            bands_db: [5.0, 4.5, 3.0, 1.5, 0.0, 0.0, 0.5, 0.5, 1.0, 1.0],
        })
        .await
        .unwrap();
    session
        .handle
        .send(SessionCommand::SetNormalizationMode(
            NormalizationMode::Dynamic,
        ))
        .await
        .unwrap();

    session.handle.shutdown().await;

    let calls = driver.calls();
    assert!(calls.contains(&TestDriverCall::Equalizer {
        enabled: true,
        bands_db: [5.0, 4.5, 3.0, 1.5, 0.0, 0.0, 0.5, 0.5, 1.0, 1.0],
        preamp_db: 0.0,
    }));
    assert!(calls.contains(&TestDriverCall::NormalizationMode(
        NormalizationMode::Dynamic
    )));
}

#[tokio::test]
async fn tracks_audio_devices_fallback_exclusive_and_pipeline_telemetry() {
    let dir = TempTestDir::new("session_pipeline_telemetry");
    let cached_path = dir.path().join("track-1.v3.audio");
    std::fs::write(&cached_path, vec![0u8; 32_768]).expect("write cached audio");

    let driver = Arc::new(RecordingDriver::default());
    let source = Arc::new(StaticSource {
        stream: ResolvedStream {
            url: cached_path.to_string_lossy().into_owned(),
            badge: "FLAC · Cached".to_string(),
            headers: Vec::new(),
        },
    });
    let mut cfg = fast_test_config();
    cfg.initial_audio_device = "alsa/hw:CARD=USB_DAC,DEV=0".to_string();
    cfg.initial_audio_exclusive = true;

    let (mpv_tx, mpv_rx) = mpsc::channel(32);
    let mut session = PlaybackSession::spawn(
        cfg,
        Arc::clone(&driver) as Arc<dyn PlaybackAudioDriver>,
        source,
        mpv_rx,
    );

    tokio::time::sleep(Duration::from_millis(30)).await;
    let startup_calls = driver.calls();
    assert!(startup_calls.contains(&TestDriverCall::AudioDevice(
        "alsa/hw:CARD=USB_DAC,DEV=0".to_string()
    )));
    assert!(startup_calls.contains(&TestDriverCall::AudioExclusive(true)));

    // 1. Device list arrives WITHOUT the configured USB DAC -> fallback to "auto" while preserving configured_device
    let partial_devices = vec![
        AudioOutputDevice {
            name: "auto".to_string(),
            description: "Auto".to_string(),
        },
        AudioOutputDevice {
            name: "pipewire/built-in".to_string(),
            description: "Built-in Audio".to_string(),
        },
    ];
    mpv_tx
        .send(MpvEvent::AudioDevices(partial_devices.clone()))
        .await
        .unwrap();
    mpv_tx
        .send(MpvEvent::CurrentAo(Some("pipewire".to_string())))
        .await
        .unwrap();

    recv_event_matching(&mut session.events, |e| {
        matches!(
            e,
            SessionEvent::AudioDevicesUpdated {
                active_device,
                fallback_active: true,
                ..
            } if active_device == "auto"
        )
    })
    .await;

    let fallback_pipeline = recv_event_matching(&mut session.events, |e| {
        matches!(
            e,
            SessionEvent::AudioPipelineUpdated(AudioPipelineTelemetry {
                device_fallback_active: true,
                exclusive_supported: false,
                ..
            })
        )
    })
    .await;
    if let SessionEvent::AudioPipelineUpdated(p) = fallback_pipeline {
        assert_eq!(p.configured_device, "alsa/hw:CARD=USB_DAC,DEV=0");
        assert_eq!(p.active_device, "auto");
        assert!(p.audio_exclusive);
        assert_eq!(p.current_ao.as_deref(), Some("pipewire"));
    }

    // 2. Refresh devices and plug USB DAC back in -> restores configured device automatically
    session
        .handle
        .send(SessionCommand::RefreshAudioDevices)
        .await
        .unwrap();
    let full_devices = vec![
        AudioOutputDevice {
            name: "auto".to_string(),
            description: "Auto".to_string(),
        },
        AudioOutputDevice {
            name: "pipewire".to_string(),
            description: "PipeWire".to_string(),
        },
        AudioOutputDevice {
            name: "alsa/hw:CARD=USB_DAC,DEV=0".to_string(),
            description: "USB DAC".to_string(),
        },
    ];
    mpv_tx
        .send(MpvEvent::AudioDevices(full_devices.clone()))
        .await
        .unwrap();
    mpv_tx
        .send(MpvEvent::CurrentAo(Some("alsa".to_string())))
        .await
        .unwrap();

    recv_event_matching(&mut session.events, |e| {
        matches!(
            e,
            SessionEvent::AudioDevicesUpdated {
                active_device,
                fallback_active: false,
                ..
            } if active_device == "alsa/hw:CARD=USB_DAC,DEV=0"
        )
    })
    .await;

    // 3. Play track and check cached delivery + resampled detection (44.1 kHz -> 48 kHz vs 44.1 kHz -> 44.1 kHz)
    session
        .handle
        .send(SessionCommand::PlayQueue {
            tracks: vec![make_track("pipe-1", 120)],
            start_index: 0,
            push_history: false,
        })
        .await
        .unwrap();
    recv_event_matching(&mut session.events, |e| {
        matches!(e, SessionEvent::StreamLoaded { .. })
    })
    .await;

    mpv_tx.send(MpvEvent::PlaybackStarted).await.unwrap();
    mpv_tx
        .send(MpvEvent::AudioCodec(Some("flac".to_string())))
        .await
        .unwrap();
    mpv_tx
        .send(MpvEvent::AudioBitrate(Some(880_000)))
        .await
        .unwrap();
    mpv_tx
        .send(MpvEvent::AudioParams(Some(MpvAudioParams {
            sample_rate_hz: Some(44100),
            bit_depth: Some(16),
            format: Some("s16".to_string()),
            channels: Some(2),
        })))
        .await
        .unwrap();
    mpv_tx
        .send(MpvEvent::AudioOutParams(Some(MpvAudioParams {
            sample_rate_hz: Some(48000),
            bit_depth: Some(32),
            format: Some("s32".to_string()),
            channels: Some(2),
        })))
        .await
        .unwrap();

    let resampled_ev = recv_event_matching(&mut session.events, |e| {
        matches!(
            e,
            SessionEvent::AudioPipelineUpdated(p)
                if p.resampled
                    && p.input_sample_rate_hz == Some(44100)
                    && p.output_sample_rate_hz == Some(48000)
        )
    })
    .await;
    if let SessionEvent::AudioPipelineUpdated(p) = resampled_ev {
        assert_eq!(p.source_label, "YouTube Music");
        assert_eq!(p.delivery, "cached");
        assert_eq!(p.codec.as_deref(), Some("FLAC"));
        assert_eq!(p.bitrate_kbps, Some(880));
        assert_eq!(p.input_bit_depth, Some(16));
        assert_eq!(p.input_channels, Some(2));
        assert_eq!(p.output_bit_depth, Some(32));
        assert_eq!(p.output_channels, Some(2));
        assert!(p.exclusive_supported);
    }

    // Matching output rate clears resampled flag
    mpv_tx
        .send(MpvEvent::AudioOutParams(Some(MpvAudioParams {
            sample_rate_hz: Some(44100),
            bit_depth: Some(24),
            format: Some("s24".to_string()),
            channels: Some(2),
        })))
        .await
        .unwrap();
    recv_event_matching(&mut session.events, |e| {
        matches!(
            e,
            SessionEvent::AudioPipelineUpdated(p)
                if !p.resampled
                    && p.input_sample_rate_hz == Some(44100)
                    && p.output_sample_rate_hz == Some(44100)
        )
    })
    .await;

    // 4. Switch device and toggle exclusive via SessionCommand
    session
        .handle
        .send(SessionCommand::SetAudioDevice("pipewire".to_string()))
        .await
        .unwrap();
    session
        .handle
        .send(SessionCommand::SetAudioExclusive(false))
        .await
        .unwrap();
    recv_event_matching(&mut session.events, |e| {
        matches!(
            e,
            SessionEvent::AudioPipelineUpdated(p)
                if p.active_device == "pipewire" && !p.audio_exclusive && !p.exclusive_supported
        )
    })
    .await;

    session.handle.shutdown().await;

    let calls = driver.calls();
    assert!(calls.contains(&TestDriverCall::RefreshAudioDevices));
    assert!(calls.contains(&TestDriverCall::AudioDevice("auto".to_string())));
    assert!(calls.contains(&TestDriverCall::AudioDevice("pipewire".to_string())));
    assert!(calls.contains(&TestDriverCall::AudioExclusive(false)));
}

#[tokio::test]
async fn dual_deck_crossfade_overlaps_equal_power_and_stops_outgoing() {
    let driver = Arc::new(RecordingDriver::dual_deck());
    let source = Arc::new(StaticSource {
        stream: ResolvedStream {
            url: "https://example.com/audio.webm".to_string(),
            badge: "OPUS 256kbps".to_string(),
            headers: Vec::new(),
        },
    });
    let (mpv_tx, mpv_rx) = mpsc::channel(32);
    let mut session = PlaybackSession::spawn(
        fast_test_config(),
        Arc::clone(&driver) as Arc<dyn PlaybackAudioDriver>,
        source,
        mpv_rx,
    );

    session
        .handle
        .send(SessionCommand::SetCrossfade(2))
        .await
        .unwrap();
    session
        .handle
        .send(SessionCommand::PlayQueue {
            tracks: vec![
                make_track_with_album("dd-1", "Album A", 25),
                make_track_with_album("dd-2", "Album B", 25),
            ],
            start_index: 0,
            push_history: false,
        })
        .await
        .unwrap();
    recv_event_matching(
        &mut session.events,
        |e| matches!(e, SessionEvent::StreamLoaded { track_id, .. } if track_id == "dd-1"),
    )
    .await;
    mpv_tx.send(MpvEvent::PlaybackStarted).await.unwrap();
    mpv_tx.send(MpvEvent::Duration(25.0)).await.unwrap();
    driver.clear_calls();

    // Enter 20s lookahead window -> prepares secondary deck and pre-resolves dd-2.
    mpv_tx.send(MpvEvent::Position(10.0)).await.unwrap();
    tokio::time::sleep(Duration::from_millis(80)).await;
    assert!(driver
        .calls()
        .contains(&TestDriverCall::PrepareSecondaryDeck));

    // Enter 2s crossfade window -> overlaps dd-2 without stopping outgoing deck.
    mpv_tx.send(MpvEvent::Position(23.5)).await.unwrap();
    recv_event_matching(
        &mut session.events,
        |e| matches!(e, SessionEvent::StreamLoaded { track_id, .. } if track_id == "dd-2"),
    )
    .await;

    let pre_start_calls = driver.calls();
    assert!(
        !pre_start_calls.contains(&TestDriverCall::Stop),
        "outgoing deck must not be stopped during dual-deck transition: {pre_start_calls:?}"
    );
    assert!(pre_start_calls.contains(&TestDriverCall::StartOverlapNext {
        url: "https://example.com/audio.webm".to_string(),
        initial_volume: 0,
    }));

    // While waiting for PlaybackStarted on incoming deck, outgoing remains at full volume.
    tokio::time::sleep(Duration::from_millis(120)).await;
    assert!(
        !driver
            .calls()
            .iter()
            .any(|c| matches!(c, TestDriverCall::OutgoingVolume(_))),
        "outgoing volume must stay full while waiting for PlaybackStarted"
    );

    // Incoming playback starts -> equal-power ramp runs on 50ms ticks and completes within ~1.6s.
    mpv_tx.send(MpvEvent::PlaybackStarted).await.unwrap();
    tokio::time::sleep(Duration::from_millis(450)).await;
    let mid_calls = driver.calls();
    let out_vols: Vec<u8> = mid_calls
        .iter()
        .filter_map(|c| match c {
            TestDriverCall::OutgoingVolume(v) => Some(*v),
            _ => None,
        })
        .collect();
    let in_vols: Vec<u8> = mid_calls
        .iter()
        .filter_map(|c| match c {
            TestDriverCall::Volume(v) => Some(*v),
            _ => None,
        })
        .collect();
    assert!(
        out_vols.iter().any(|&v| v < 80 && v > 0),
        "expected equal-power fade-out on outgoing deck, got {out_vols:?}"
    );
    assert!(
        in_vols.iter().any(|&v| v > 0 && v < 80),
        "expected equal-power fade-in on incoming deck, got {in_vols:?}"
    );

    tokio::time::sleep(Duration::from_millis(1300)).await;
    let end_calls = driver.calls();
    assert!(end_calls.contains(&TestDriverCall::StopOutgoing));
    assert_eq!(
        end_calls
            .iter()
            .filter_map(|c| match c {
                TestDriverCall::Volume(v) => Some(*v),
                _ => None,
            })
            .next_back(),
        Some(80)
    );

    session.handle.shutdown().await;
}

#[tokio::test]
async fn dual_deck_crossfade_pause_resume_lockstep_and_cancel_on_seek_and_skip() {
    let driver = Arc::new(RecordingDriver::dual_deck());
    let source = Arc::new(StaticSource {
        stream: ResolvedStream {
            url: "https://example.com/audio.webm".to_string(),
            badge: "OPUS 256kbps".to_string(),
            headers: Vec::new(),
        },
    });
    let (mpv_tx, mpv_rx) = mpsc::channel(32);
    let mut session = PlaybackSession::spawn(
        fast_test_config(),
        Arc::clone(&driver) as Arc<dyn PlaybackAudioDriver>,
        source,
        mpv_rx,
    );

    session
        .handle
        .send(SessionCommand::SetCrossfade(4))
        .await
        .unwrap();
    session
        .handle
        .send(SessionCommand::PlayQueue {
            tracks: vec![
                make_track_with_album("lock-1", "Album A", 25),
                make_track_with_album("lock-2", "Album B", 25),
                make_track_with_album("lock-3", "Album C", 25),
            ],
            start_index: 0,
            push_history: false,
        })
        .await
        .unwrap();
    recv_event_matching(
        &mut session.events,
        |e| matches!(e, SessionEvent::StreamLoaded { track_id, .. } if track_id == "lock-1"),
    )
    .await;
    mpv_tx.send(MpvEvent::PlaybackStarted).await.unwrap();
    mpv_tx.send(MpvEvent::Duration(25.0)).await.unwrap();
    mpv_tx.send(MpvEvent::Position(10.0)).await.unwrap();
    tokio::time::sleep(Duration::from_millis(80)).await;
    mpv_tx.send(MpvEvent::Position(21.5)).await.unwrap();
    recv_event_matching(
        &mut session.events,
        |e| matches!(e, SessionEvent::StreamLoaded { track_id, .. } if track_id == "lock-2"),
    )
    .await;
    mpv_tx.send(MpvEvent::PlaybackStarted).await.unwrap();
    tokio::time::sleep(Duration::from_millis(120)).await;

    // Pause during active overlap pauses both active and outgoing decks in lockstep.
    driver.clear_calls();
    session
        .handle
        .send(SessionCommand::SetPaused(true))
        .await
        .unwrap();
    recv_event_matching(&mut session.events, |e| {
        matches!(e, SessionEvent::PausedChanged { paused: true, .. })
    })
    .await;
    let pause_calls = driver.calls();
    assert!(pause_calls.contains(&TestDriverCall::Paused(true)));
    assert!(pause_calls.contains(&TestDriverCall::OutgoingPaused(true)));
    assert!(!pause_calls.contains(&TestDriverCall::StopOutgoing));

    // Resume restarts overlap cleanly without dropping outgoing deck.
    driver.clear_calls();
    session
        .handle
        .send(SessionCommand::SetPaused(false))
        .await
        .unwrap();
    recv_event_matching(&mut session.events, |e| {
        matches!(e, SessionEvent::PausedChanged { paused: false, .. })
    })
    .await;
    let resume_calls = driver.calls();
    assert!(resume_calls.contains(&TestDriverCall::Paused(false)));
    assert!(resume_calls.contains(&TestDriverCall::OutgoingPaused(false)));

    // Seek cancels active overlap immediately, stops outgoing, and restores volume.
    driver.clear_calls();
    session
        .handle
        .send(SessionCommand::SeekAbsolute(5.0))
        .await
        .unwrap();
    recv_event_matching(&mut session.events, |e| {
        matches!(e, SessionEvent::Seeked { .. })
    })
    .await;
    let seek_calls = driver.calls();
    assert!(seek_calls.contains(&TestDriverCall::StopOutgoing));
    assert!(seek_calls.contains(&TestDriverCall::Volume(80)));

    // Trigger overlap to lock-3, then skip via Next -> cancels overlap immediately.
    mpv_tx.send(MpvEvent::Duration(25.0)).await.unwrap();
    mpv_tx.send(MpvEvent::Position(10.0)).await.unwrap();
    tokio::time::sleep(Duration::from_millis(80)).await;
    mpv_tx.send(MpvEvent::Position(21.5)).await.unwrap();
    recv_event_matching(
        &mut session.events,
        |e| matches!(e, SessionEvent::StreamLoaded { track_id, .. } if track_id == "lock-3"),
    )
    .await;
    driver.clear_calls();
    session.handle.send(SessionCommand::Next).await.unwrap();
    recv_event_matching(&mut session.events, |e| {
        matches!(e, SessionEvent::PausedChanged { paused: true, .. })
    })
    .await;
    let skip_calls = driver.calls();
    assert!(skip_calls.contains(&TestDriverCall::StopOutgoing));
    assert!(skip_calls.contains(&TestDriverCall::Volume(80)));

    session.handle.shutdown().await;
}

#[tokio::test]
async fn crossfade_policy_bypasses_exclusive_video_repeat_one_and_same_album() {
    let driver = Arc::new(RecordingDriver::dual_deck());
    let source = Arc::new(StaticSource {
        stream: ResolvedStream {
            url: "https://example.com/audio.webm".to_string(),
            badge: "OPUS 256kbps".to_string(),
            headers: Vec::new(),
        },
    });
    let (mpv_tx, mpv_rx) = mpsc::channel(32);
    let mut session = PlaybackSession::spawn(
        fast_test_config(),
        Arc::clone(&driver) as Arc<dyn PlaybackAudioDriver>,
        source,
        mpv_rx,
    );

    session
        .handle
        .send(SessionCommand::SetCrossfade(6))
        .await
        .unwrap();

    // 1. Consecutive tracks from the same album bypass crossfade when unshuffled.
    session
        .handle
        .send(SessionCommand::PlayQueue {
            tracks: vec![
                make_track_with_album("alb-1", "Shared Album", 20),
                make_track_with_album("alb-2", "Shared Album", 20),
                make_track_with_album("alb-3", "Different Album", 20),
            ],
            start_index: 0,
            push_history: false,
        })
        .await
        .unwrap();
    recv_event_matching(
        &mut session.events,
        |e| matches!(e, SessionEvent::StreamLoaded { track_id, .. } if track_id == "alb-1"),
    )
    .await;
    mpv_tx.send(MpvEvent::PlaybackStarted).await.unwrap();
    mpv_tx.send(MpvEvent::Duration(20.0)).await.unwrap();
    driver.clear_calls();
    mpv_tx.send(MpvEvent::Position(16.0)).await.unwrap();
    tokio::time::sleep(Duration::from_millis(120)).await;
    assert!(
        !driver.calls().iter().any(|c| matches!(
            c,
            TestDriverCall::PrepareSecondaryDeck
                | TestDriverCall::StartOverlapNext { .. }
                | TestDriverCall::Volume(_)
        )),
        "expected consecutive same-album tracks to bypass crossfade: {:?}",
        driver.calls()
    );

    // 2. Exclusive mode tears down secondary deck and bypasses crossfade even across albums.
    session
        .handle
        .send(SessionCommand::PlayIndex {
            index: 1,
            push_history: false,
        })
        .await
        .unwrap();
    recv_event_matching(
        &mut session.events,
        |e| matches!(e, SessionEvent::StreamLoaded { track_id, .. } if track_id == "alb-2"),
    )
    .await;
    mpv_tx.send(MpvEvent::PlaybackStarted).await.unwrap();
    mpv_tx.send(MpvEvent::Duration(20.0)).await.unwrap();

    driver.clear_calls();
    session
        .handle
        .send(SessionCommand::SetAudioExclusive(true))
        .await
        .unwrap();
    recv_event_matching(&mut session.events, |e| {
        matches!(
            e,
            SessionEvent::AudioPipelineUpdated(p) if p.audio_exclusive
        )
    })
    .await;
    assert!(driver
        .calls()
        .contains(&TestDriverCall::TeardownSecondaryDeck));
    mpv_tx.send(MpvEvent::Position(16.0)).await.unwrap();
    tokio::time::sleep(Duration::from_millis(120)).await;
    assert!(
        !driver.calls().iter().any(|c| matches!(
            c,
            TestDriverCall::PrepareSecondaryDeck | TestDriverCall::StartOverlapNext { .. }
        )),
        "expected Exclusive Mode to bypass crossfade: {:?}",
        driver.calls()
    );

    // 3. Repeat One bypasses crossfade even when Exclusive Mode is turned off.
    session
        .handle
        .send(SessionCommand::SetAudioExclusive(false))
        .await
        .unwrap();
    session
        .handle
        .send(SessionCommand::SetRepeat(RepeatMode::One))
        .await
        .unwrap();
    recv_event_matching(&mut session.events, |e| {
        matches!(
            e,
            SessionEvent::ModeChanged {
                repeat: RepeatMode::One,
                ..
            }
        )
    })
    .await;
    driver.clear_calls();
    mpv_tx.send(MpvEvent::Position(16.0)).await.unwrap();
    tokio::time::sleep(Duration::from_millis(120)).await;
    assert!(
        !driver.calls().iter().any(|c| matches!(
            c,
            TestDriverCall::PrepareSecondaryDeck | TestDriverCall::StartOverlapNext { .. }
        )),
        "expected Repeat One to bypass crossfade: {:?}",
        driver.calls()
    );

    // 4. Video Mode tears down secondary deck and bypasses crossfade.
    session
        .handle
        .send(SessionCommand::SetRepeat(RepeatMode::Off))
        .await
        .unwrap();
    driver.clear_calls();
    session
        .handle
        .send(SessionCommand::SetVideoMode {
            enabled: true,
            url: Some("https://example.com/vid.mp4".to_string()),
            headers: Vec::new(),
            seek_secs: Some(16.0),
        })
        .await
        .unwrap();
    recv_event_matching(&mut session.events, |e| {
        matches!(
            e,
            SessionEvent::PlaybackOptionsChanged {
                video_mode: true,
                ..
            }
        )
    })
    .await;
    assert!(driver
        .calls()
        .contains(&TestDriverCall::TeardownSecondaryDeck));
    mpv_tx.send(MpvEvent::PlaybackStarted).await.unwrap();
    mpv_tx.send(MpvEvent::Position(16.5)).await.unwrap();
    tokio::time::sleep(Duration::from_millis(120)).await;
    assert!(
        !driver.calls().iter().any(|c| matches!(
            c,
            TestDriverCall::PrepareSecondaryDeck | TestDriverCall::StartOverlapNext { .. }
        )),
        "expected Video Mode to bypass crossfade: {:?}",
        driver.calls()
    );

    session.handle.shutdown().await;
}

#[tokio::test]
async fn automix_beat_aligned_cueing_and_plain_crossfade_fallback() {
    use crate::automix::AutomixService;
    use sonata_core::automix::{TrackAnalysis, AUTOMIX_ANALYSIS_VERSION};
    use sonata_core::cache::CacheDb;

    let tmp = TempTestDir::new("session_automix_cue");
    let db = CacheDb::open_at(&tmp.path().join("cache.db")).expect("open cache db");
    let automix = AutomixService::new(tmp.path().join("models"), Some(db));

    // Outgoing 180s @ 120 BPM: heavy vocals 10..160s, clean outro 160..180s.
    let mut out_vocals = vec![0.05f32; 180];
    for v in &mut out_vocals[10..160] {
        *v = 0.85;
    }
    // Incoming 180s @ 120 BPM: vocals 0..4s (forces in_cue >= 4.0s!), clean 4..16s, vocals 16..170s.
    let mut in_vocals = vec![0.85f32; 180];
    for v in &mut in_vocals[4..16] {
        *v = 0.05;
    }

    let make_analysis = |id: &str, vocal_activity: Vec<f32>, outro: Option<f64>| {
        let mut beats = Vec::new();
        let mut downbeats = Vec::new();
        for i in 0..360 {
            let t = (i as f64) * 0.5;
            beats.push(t);
            if i % 4 == 0 {
                downbeats.push(t);
            }
        }
        TrackAnalysis {
            track_id: id.to_string(),
            analysis_version: AUTOMIX_ANALYSIS_VERSION,
            duration_secs: 180.0,
            bpm: Some(120.0),
            beats,
            downbeats,
            vocal_activity,
            intro_end_secs: Some(16.0),
            outro_start_secs: outro,
            loudness_rms_db: -12.0,
            analyzed_at: 1_700_000_000,
        }
    };

    automix
        .save_analysis(make_analysis("amx-1", out_vocals, Some(160.0)))
        .await;
    automix
        .save_analysis(make_analysis("amx-2", in_vocals, Some(170.0)))
        .await;

    let driver = Arc::new(RecordingDriver::dual_deck());
    let source = Arc::new(StaticSource {
        stream: ResolvedStream {
            url: "https://example.com/automix.webm".to_string(),
            badge: "OPUS 256kbps".to_string(),
            headers: Vec::new(),
        },
    });
    let (mpv_tx, mpv_rx) = mpsc::channel(32);
    let cfg = fast_test_config().with_automix_service(automix);
    let mut session = PlaybackSession::spawn(
        cfg,
        Arc::clone(&driver) as Arc<dyn PlaybackAudioDriver>,
        source,
        mpv_rx,
    );

    session
        .handle
        .send(SessionCommand::SetCrossfade(6))
        .await
        .unwrap();
    session
        .handle
        .send(SessionCommand::SetAutomix(true))
        .await
        .unwrap();
    session
        .handle
        .send(SessionCommand::PlayQueue {
            tracks: vec![
                make_track_with_album("amx-1", "Album A", 180),
                make_track_with_album("amx-2", "Album B", 180),
                make_track_with_album("amx-3", "Album C", 180),
            ],
            start_index: 0,
            push_history: false,
        })
        .await
        .unwrap();

    recv_event_matching(
        &mut session.events,
        |e| matches!(e, SessionEvent::StreamLoaded { track_id, .. } if track_id == "amx-1"),
    )
    .await;
    mpv_tx.send(MpvEvent::PlaybackStarted).await.unwrap();
    mpv_tx.send(MpvEvent::Duration(180.0)).await.unwrap();
    driver.clear_calls();

    // Enter 48s Automix lookahead window -> prepares secondary deck and plans BeatAlignedCrossfade.
    mpv_tx.send(MpvEvent::Position(140.0)).await.unwrap();
    tokio::time::sleep(Duration::from_millis(120)).await;
    assert!(driver
        .calls()
        .contains(&TestDriverCall::PrepareSecondaryDeck));
    assert!(
        !driver.calls().iter().any(|c| matches!(
            c,
            TestDriverCall::StartOverlapNext { .. } | TestDriverCall::StartOverlapNextAt { .. }
        )),
        "must wait for beat-aligned out_cue_secs before overlapping"
    );

    // Reach clean outro downbeat (around 160s, well before plain 174s crossfade point) ->
    // triggers dual-deck overlap with non-zero in_cue_secs (>= 4.0s).
    mpv_tx.send(MpvEvent::Position(162.5)).await.unwrap();
    let loaded_ev = recv_event_matching(
        &mut session.events,
        |e| matches!(e, SessionEvent::StreamLoaded { track_id, .. } if track_id == "amx-2"),
    )
    .await;
    if let SessionEvent::StreamLoaded { resume_at, .. } = loaded_ev {
        assert!(
            resume_at >= 4.0,
            "expected beat-aligned incoming cue >= 4.0s to skip intro vocals, got {resume_at}"
        );
    }
    assert!(driver.calls().iter().any(|c| matches!(
        c,
        TestDriverCall::StartOverlapNextAt { start_secs, .. } if *start_secs >= 4.0
    )));

    // Complete overlap to amx-2, then test fallback when amx-3 has no cached analysis.
    mpv_tx.send(MpvEvent::PlaybackStarted).await.unwrap();
    mpv_tx.send(MpvEvent::Duration(180.0)).await.unwrap();
    tokio::time::sleep(Duration::from_millis(100)).await;
    session
        .handle
        .send(SessionCommand::SeekAbsolute(10.0))
        .await
        .unwrap();
    recv_event_matching(&mut session.events, |e| {
        matches!(e, SessionEvent::Seeked { .. })
    })
    .await;
    driver.clear_calls();

    // Enter lookahead for unanalyzed amx-3 -> falls back to C1 plain crossfade at remaining <= 6s.
    mpv_tx.send(MpvEvent::Position(145.0)).await.unwrap();
    tokio::time::sleep(Duration::from_millis(100)).await;
    assert!(!driver.calls().iter().any(|c| matches!(
        c,
        TestDriverCall::StartOverlapNext { .. } | TestDriverCall::StartOverlapNextAt { .. }
    )));

    mpv_tx.send(MpvEvent::Position(175.0)).await.unwrap();
    let fallback_ev = recv_event_matching(
        &mut session.events,
        |e| matches!(e, SessionEvent::StreamLoaded { track_id, .. } if track_id == "amx-3"),
    )
    .await;
    if let SessionEvent::StreamLoaded { resume_at, .. } = fallback_ev {
        assert_eq!(resume_at, 0.0);
    }
    assert!(driver.calls().iter().any(|c| matches!(
        c,
        TestDriverCall::StartOverlapNext {
            url,
            initial_volume: 0,
        } if url == "https://example.com/automix.webm"
    )));

    session.handle.shutdown().await;
}

#[tokio::test]
async fn automix_tempo_ramp_glides_speed_and_restores_on_completion_and_cancel() {
    use crate::automix::AutomixService;
    use sonata_core::automix::{TrackAnalysis, AUTOMIX_ANALYSIS_VERSION};
    use sonata_core::cache::CacheDb;

    let tmp = TempTestDir::new("session_automix_tempo_ramp");
    let db = CacheDb::open_at(&tmp.path().join("cache.db")).expect("open cache db");
    let automix = AutomixService::new(tmp.path().join("models"), Some(db));

    // Outgoing 180s @ 120 BPM (clean outro 176..180s -> 4s overlap); Incoming @ 126 BPM -> ratio ~0.9524.
    let mut out_vocals = vec![0.05f32; 180];
    for v in &mut out_vocals[10..176] {
        *v = 0.85;
    }
    let mut in_vocals = vec![0.05f32; 180];
    for v in &mut in_vocals[16..170] {
        *v = 0.85;
    }

    let make_analysis = |id: &str, bpm: f64, vocal_activity: Vec<f32>, outro: Option<f64>| {
        let step = 60.0 / bpm;
        let count = (180.0 / step).floor() as usize;
        let mut beats = Vec::with_capacity(count);
        let mut downbeats = Vec::new();
        for i in 0..count {
            let t = (i as f64) * step;
            beats.push(t);
            if i % 4 == 0 {
                downbeats.push(t);
            }
        }
        TrackAnalysis {
            track_id: id.to_string(),
            analysis_version: AUTOMIX_ANALYSIS_VERSION,
            duration_secs: 180.0,
            bpm: Some(bpm),
            beats,
            downbeats,
            vocal_activity,
            intro_end_secs: Some(16.0),
            outro_start_secs: outro,
            loudness_rms_db: -12.0,
            analyzed_at: 1_700_000_000,
        }
    };

    automix
        .save_analysis(make_analysis(
            "tr-1",
            120.0,
            out_vocals.clone(),
            Some(176.0),
        ))
        .await;
    automix
        .save_analysis(make_analysis("tr-2", 126.0, in_vocals.clone(), Some(170.0)))
        .await;
    automix
        .save_analysis(make_analysis("tr-3", 120.0, in_vocals, Some(170.0)))
        .await;

    let driver = Arc::new(RecordingDriver::dual_deck());
    let source = Arc::new(StaticSource {
        stream: ResolvedStream {
            url: "https://example.com/tempo.webm".to_string(),
            badge: "OPUS 256kbps".to_string(),
            headers: Vec::new(),
        },
    });
    let (mpv_tx, mpv_rx) = mpsc::channel(64);
    let cfg = fast_test_config().with_automix_service(automix);
    let mut session = PlaybackSession::spawn(
        cfg,
        Arc::clone(&driver) as Arc<dyn PlaybackAudioDriver>,
        source,
        mpv_rx,
    );

    session
        .handle
        .send(SessionCommand::SetCrossfade(3))
        .await
        .unwrap();
    session
        .handle
        .send(SessionCommand::SetAutomix(true))
        .await
        .unwrap();
    session
        .handle
        .send(SessionCommand::PlayQueue {
            tracks: vec![
                make_track_with_album("tr-1", "Album A", 180),
                make_track_with_album("tr-2", "Album B", 180),
                make_track_with_album("tr-3", "Album C", 180),
            ],
            start_index: 0,
            push_history: false,
        })
        .await
        .unwrap();

    recv_event_matching(
        &mut session.events,
        |e| matches!(e, SessionEvent::StreamLoaded { track_id, .. } if track_id == "tr-1"),
    )
    .await;
    mpv_tx.send(MpvEvent::PlaybackStarted).await.unwrap();
    mpv_tx.send(MpvEvent::Duration(180.0)).await.unwrap();
    driver.clear_calls();

    // Enter lookahead -> trigger overlap at 176.5s.
    mpv_tx.send(MpvEvent::Position(160.0)).await.unwrap();
    tokio::time::sleep(Duration::from_millis(100)).await;
    mpv_tx.send(MpvEvent::Position(176.5)).await.unwrap();

    let mixing_start = recv_event_matching(&mut session.events, |e| {
        matches!(e, SessionEvent::MixingStateChanged(Some(_)))
    })
    .await;
    if let SessionEvent::MixingStateChanged(Some(ms)) = mixing_start {
        assert!(ms.active);
        assert_eq!(ms.kind, "beat_sync");
        assert_eq!(ms.out_bpm, Some(120.0));
        assert_eq!(ms.in_bpm, Some(126.0));
        assert!(ms.current_tempo_ratio < 0.97);
    } else {
        panic!("expected MixingStateChanged(Some)");
    }

    mpv_tx.send(MpvEvent::PlaybackStarted).await.unwrap();
    let mixing_end = recv_event_matching(&mut session.events, |e| {
        matches!(e, SessionEvent::MixingStateChanged(None))
    })
    .await;
    assert!(matches!(mixing_end, SessionEvent::MixingStateChanged(None)));

    let active_speeds: Vec<f64> = driver
        .calls()
        .iter()
        .filter_map(|c| match c {
            TestDriverCall::ActiveSpeed(s) => Some(*s),
            _ => None,
        })
        .collect();
    assert!(
        active_speeds.iter().any(|&s| s < 0.97),
        "expected ramped active-deck tempo speed < 0.97 during overlap, got {active_speeds:?}"
    );
    let both_deck_speeds: Vec<f64> = driver
        .calls()
        .iter()
        .filter_map(|c| match c {
            TestDriverCall::Speed(s) => Some(*s),
            _ => None,
        })
        .collect();
    assert!(
        both_deck_speeds.iter().all(|&s| (s - 1.0).abs() < 1e-6),
        "tempo ramp must not call set_speed on both decks during overlap; got {both_deck_speeds:?}"
    );
    assert_eq!(both_deck_speeds.last().copied(), Some(1.0));

    // Verify cancellation during overlap restores user's custom playback_speed and emits MixingStateChanged(None).
    session
        .handle
        .send(SessionCommand::SetPlaybackSpeed(1.25))
        .await
        .unwrap();
    mpv_tx.send(MpvEvent::Duration(180.0)).await.unwrap();
    mpv_tx.send(MpvEvent::Position(160.0)).await.unwrap();
    tokio::time::sleep(Duration::from_millis(100)).await;
    driver.clear_calls();

    mpv_tx.send(MpvEvent::Position(177.2)).await.unwrap();
    recv_event_matching(&mut session.events, |e| {
        matches!(e, SessionEvent::MixingStateChanged(Some(_)))
    })
    .await;
    session
        .handle
        .send(SessionCommand::SeekAbsolute(15.0))
        .await
        .unwrap();
    recv_event_matching(&mut session.events, |e| {
        matches!(e, SessionEvent::MixingStateChanged(None))
    })
    .await;
    let cancel_calls = driver.calls();
    assert!(cancel_calls.contains(&TestDriverCall::StopOutgoing));
    assert_eq!(
        cancel_calls
            .iter()
            .filter_map(|c| match c {
                TestDriverCall::Speed(s) => Some(*s),
                _ => None,
            })
            .next_back(),
        Some(1.25)
    );

    session.handle.shutdown().await;
}

#[tokio::test]
async fn automix_loopmix_engages_and_clears_outgoing_ab_loop() {
    use crate::automix::AutomixService;
    use sonata_core::automix::{TrackAnalysis, AUTOMIX_ANALYSIS_VERSION};
    use sonata_core::cache::CacheDb;

    let tmp = TempTestDir::new("session_automix_loopmix");
    let db = CacheDb::open_at(&tmp.path().join("cache.db")).expect("open cache db");
    let automix = AutomixService::new(tmp.path().join("models"), Some(db));

    // Outgoing 180s @ 120 BPM: clean 2-bar instrumental bridge at 140..144s, heavy vocals elsewhere,
    // short 2s natural tail (< target 8s overlap) so TransitionPlanner picks TransitionKind::LoopMix.
    let mut out_vocals = vec![0.85f32; 180];
    for v in &mut out_vocals[140..144] {
        *v = 0.05;
    }
    for v in &mut out_vocals[178..180] {
        *v = 0.05;
    }
    let mut in_vocals = vec![0.05f32; 180];
    for v in &mut in_vocals[16..170] {
        *v = 0.85;
    }

    let make_analysis = |id: &str, vocal_activity: Vec<f32>, outro: Option<f64>| {
        let mut beats = Vec::new();
        let mut downbeats = Vec::new();
        for i in 0..360 {
            let t = (i as f64) * 0.5;
            beats.push(t);
            if i % 4 == 0 {
                downbeats.push(t);
            }
        }
        TrackAnalysis {
            track_id: id.to_string(),
            analysis_version: AUTOMIX_ANALYSIS_VERSION,
            duration_secs: 180.0,
            bpm: Some(120.0),
            beats,
            downbeats,
            vocal_activity,
            intro_end_secs: Some(16.0),
            outro_start_secs: outro,
            loudness_rms_db: -12.0,
            analyzed_at: 1_700_000_000,
        }
    };

    automix
        .save_analysis(make_analysis("lm-1", out_vocals, Some(178.0)))
        .await;
    automix
        .save_analysis(make_analysis("lm-2", in_vocals, Some(170.0)))
        .await;

    let driver = Arc::new(RecordingDriver::dual_deck());
    let source = Arc::new(StaticSource {
        stream: ResolvedStream {
            url: "https://example.com/loopmix.webm".to_string(),
            badge: "OPUS 256kbps".to_string(),
            headers: Vec::new(),
        },
    });
    let (mpv_tx, mpv_rx) = mpsc::channel(64);
    let cfg = fast_test_config().with_automix_service(automix);
    let mut session = PlaybackSession::spawn(
        cfg,
        Arc::clone(&driver) as Arc<dyn PlaybackAudioDriver>,
        source,
        mpv_rx,
    );

    session
        .handle
        .send(SessionCommand::SetCrossfade(8))
        .await
        .unwrap();
    session
        .handle
        .send(SessionCommand::SetAutomix(true))
        .await
        .unwrap();
    session
        .handle
        .send(SessionCommand::PlayQueue {
            tracks: vec![
                make_track_with_album("lm-1", "Album A", 180),
                make_track_with_album("lm-2", "Album B", 180),
            ],
            start_index: 0,
            push_history: false,
        })
        .await
        .unwrap();

    recv_event_matching(
        &mut session.events,
        |e| matches!(e, SessionEvent::StreamLoaded { track_id, .. } if track_id == "lm-1"),
    )
    .await;
    mpv_tx.send(MpvEvent::PlaybackStarted).await.unwrap();
    mpv_tx.send(MpvEvent::Duration(180.0)).await.unwrap();
    driver.clear_calls();

    // Enter lookahead and reach the LoopMix out_cue_secs (140s).
    mpv_tx.send(MpvEvent::Position(136.0)).await.unwrap();
    tokio::time::sleep(Duration::from_millis(120)).await;
    mpv_tx.send(MpvEvent::Position(140.5)).await.unwrap();

    let mixing_ev = recv_event_matching(&mut session.events, |e| {
        matches!(e, SessionEvent::MixingStateChanged(Some(_)))
    })
    .await;
    if let SessionEvent::MixingStateChanged(Some(ms)) = mixing_ev {
        assert_eq!(ms.kind, "loop_mix");
        assert!(ms.loop_bars.is_some());
    } else {
        panic!("expected MixingStateChanged(Some) for LoopMix");
    }

    assert!(driver.calls().iter().any(|c| matches!(
        c,
        TestDriverCall::OutgoingAbLoop(Some(a), Some(b)) if *b > *a
    )));

    // Cancel via SeekAbsolute -> must clear A-B loop and stop outgoing.
    session
        .handle
        .send(SessionCommand::SeekAbsolute(5.0))
        .await
        .unwrap();
    recv_event_matching(&mut session.events, |e| {
        matches!(e, SessionEvent::MixingStateChanged(None))
    })
    .await;
    let calls = driver.calls();
    assert!(calls.contains(&TestDriverCall::OutgoingAbLoop(None, None)));
    assert!(calls.contains(&TestDriverCall::StopOutgoing));

    session.handle.shutdown().await;
}

#[tokio::test]
async fn move_queue_item_preserves_current_index_with_duplicate_track_ids() {
    let driver = Arc::new(RecordingDriver::default());
    let source = Arc::new(StaticSource {
        stream: ResolvedStream {
            url: "https://example.com/dup.webm".to_string(),
            badge: "OPUS 256kbps".to_string(),
            headers: Vec::new(),
        },
    });
    let (_mpv_tx, mpv_rx) = mpsc::channel(32);
    let mut session = PlaybackSession::spawn(
        fast_test_config(),
        Arc::clone(&driver) as Arc<dyn PlaybackAudioDriver>,
        source,
        mpv_rx,
    );

    // Queue: [dup (0), other (1), dup (2) <- current, tail (3)]
    session
        .handle
        .send(SessionCommand::PlayQueue {
            tracks: vec![
                make_track_with_album("test-dup-1", "Album A", 180),
                make_track_with_album("test-other-1", "Album B", 180),
                make_track_with_album("test-dup-1", "Album A", 180),
                make_track_with_album("test-tail-1", "Album C", 180),
            ],
            start_index: 2,
            push_history: false,
        })
        .await
        .unwrap();
    recv_event_matching(&mut session.events, |e| {
        matches!(e, SessionEvent::TrackTransition { index: 2, .. })
    })
    .await;

    // Move index 0 -> 3 (from < cur <= to): current must shift from 2 -> 1 (not snap to 0 or 3).
    session
        .handle
        .send(SessionCommand::MoveQueueItem { from: 0, to: 3 })
        .await
        .unwrap();
    let ev = recv_event_matching(&mut session.events, |e| {
        matches!(e, SessionEvent::QueueChanged { .. })
    })
    .await;
    match ev {
        SessionEvent::QueueChanged {
            queue,
            current_index,
            ..
        } => {
            assert_eq!(current_index, Some(1));
            assert_eq!(queue[1].id, "test-dup-1");
            assert_eq!(queue[3].id, "test-dup-1");
        }
        other => panic!("unexpected event: {other:?}"),
    }

    // Move index 3 -> 0 (to <= cur < from): current must shift from 1 -> 2.
    session
        .handle
        .send(SessionCommand::MoveQueueItem { from: 3, to: 0 })
        .await
        .unwrap();
    let ev = recv_event_matching(&mut session.events, |e| {
        matches!(e, SessionEvent::QueueChanged { .. })
    })
    .await;
    assert!(matches!(
        ev,
        SessionEvent::QueueChanged {
            current_index: Some(2),
            ..
        }
    ));

    // Move current index itself 2 -> 3 (cur == from): current must follow to 3.
    session
        .handle
        .send(SessionCommand::MoveQueueItem { from: 2, to: 3 })
        .await
        .unwrap();
    let ev = recv_event_matching(&mut session.events, |e| {
        matches!(e, SessionEvent::QueueChanged { .. })
    })
    .await;
    assert!(matches!(
        ev,
        SessionEvent::QueueChanged {
            current_index: Some(3),
            ..
        }
    ));

    session.handle.shutdown().await;
}

#[tokio::test]
async fn update_and_clear_track_likes_sync_session_queue() {
    let driver = Arc::new(RecordingDriver::default());
    let source = Arc::new(StaticSource {
        stream: ResolvedStream {
            url: "https://example.com/like.webm".to_string(),
            badge: "OPUS 256kbps".to_string(),
            headers: Vec::new(),
        },
    });
    let (_mpv_tx, mpv_rx) = mpsc::channel(16);
    let mut session = PlaybackSession::spawn(
        fast_test_config(),
        Arc::clone(&driver) as Arc<dyn PlaybackAudioDriver>,
        source,
        mpv_rx,
    );

    let mut t1 = make_track_with_album("test-track-1", "Album A", 180);
    t1.liked = true;
    let t2 = make_track_with_album("test-track-2", "Album B", 180);
    session
        .handle
        .send(SessionCommand::PlayQueue {
            tracks: vec![t1, t2],
            start_index: 0,
            push_history: false,
        })
        .await
        .unwrap();
    recv_event_matching(&mut session.events, |e| {
        matches!(e, SessionEvent::QueueChanged { .. })
    })
    .await;

    session
        .handle
        .send(SessionCommand::UpdateTrackLiked {
            track_id: "test-track-1".to_string(),
            liked: false,
        })
        .await
        .unwrap();
    session
        .handle
        .send(SessionCommand::UpdateTrackLiked {
            track_id: "test-track-2".to_string(),
            liked: true,
        })
        .await
        .unwrap();
    // Trigger QueueChanged via MoveQueueItem to inspect session-owned queue state.
    session
        .handle
        .send(SessionCommand::MoveQueueItem { from: 0, to: 1 })
        .await
        .unwrap();
    let ev = recv_event_matching(&mut session.events, |e| {
        matches!(e, SessionEvent::QueueChanged { .. })
    })
    .await;
    match ev {
        SessionEvent::QueueChanged { queue, .. } => {
            assert!(queue
                .iter()
                .find(|t| t.id == "test-track-1")
                .is_some_and(|t| !t.liked));
            assert!(queue
                .iter()
                .find(|t| t.id == "test-track-2")
                .is_some_and(|t| t.liked));
        }
        other => panic!("unexpected event: {other:?}"),
    }

    session
        .handle
        .send(SessionCommand::ClearTrackLikes)
        .await
        .unwrap();
    session
        .handle
        .send(SessionCommand::MoveQueueItem { from: 0, to: 1 })
        .await
        .unwrap();
    let ev = recv_event_matching(&mut session.events, |e| {
        matches!(e, SessionEvent::QueueChanged { .. })
    })
    .await;
    match ev {
        SessionEvent::QueueChanged { queue, .. } => {
            assert!(queue.iter().all(|t| !t.liked));
        }
        other => panic!("unexpected event: {other:?}"),
    }

    session.handle.shutdown().await;
}

#[tokio::test]
async fn sleep_timer_fade_cancels_active_loopmix_dual_overlap_and_stops_outgoing() {
    use crate::automix::AutomixService;
    use sonata_core::automix::{TrackAnalysis, AUTOMIX_ANALYSIS_VERSION};
    use sonata_core::cache::CacheDb;

    let tmp = TempTestDir::new("session_sleep_timer_loopmix");
    let db = CacheDb::open_at(&tmp.path().join("cache.db")).expect("open cache db");
    let automix = AutomixService::new(tmp.path().join("models"), Some(db));

    let mut out_vocals = vec![0.85f32; 180];
    for v in &mut out_vocals[140..144] {
        *v = 0.05;
    }
    for v in &mut out_vocals[178..180] {
        *v = 0.05;
    }
    let mut in_vocals = vec![0.05f32; 180];
    for v in &mut in_vocals[16..170] {
        *v = 0.85;
    }
    let make_analysis = |id: &str, vocal_activity: Vec<f32>, outro: Option<f64>| {
        let mut beats = Vec::new();
        let mut downbeats = Vec::new();
        for i in 0..360 {
            let t = (i as f64) * 0.5;
            beats.push(t);
            if i % 4 == 0 {
                downbeats.push(t);
            }
        }
        TrackAnalysis {
            track_id: id.to_string(),
            analysis_version: AUTOMIX_ANALYSIS_VERSION,
            duration_secs: 180.0,
            bpm: Some(120.0),
            beats,
            downbeats,
            vocal_activity,
            intro_end_secs: Some(16.0),
            outro_start_secs: outro,
            loudness_rms_db: -12.0,
            analyzed_at: 1_700_000_000,
        }
    };
    automix
        .save_analysis(make_analysis("slm-1", out_vocals, Some(178.0)))
        .await;
    automix
        .save_analysis(make_analysis("slm-2", in_vocals, Some(170.0)))
        .await;

    let driver = Arc::new(RecordingDriver::dual_deck());
    let source = Arc::new(StaticSource {
        stream: ResolvedStream {
            url: "https://example.com/loopmix-sleep.webm".to_string(),
            badge: "OPUS 256kbps".to_string(),
            headers: Vec::new(),
        },
    });
    let (mpv_tx, mpv_rx) = mpsc::channel(64);
    let cfg = fast_test_config().with_automix_service(automix);
    let mut session = PlaybackSession::spawn(
        cfg,
        Arc::clone(&driver) as Arc<dyn PlaybackAudioDriver>,
        source,
        mpv_rx,
    );

    session
        .handle
        .send(SessionCommand::SetCrossfade(8))
        .await
        .unwrap();
    session
        .handle
        .send(SessionCommand::SetAutomix(true))
        .await
        .unwrap();
    session
        .handle
        .send(SessionCommand::PlayQueue {
            tracks: vec![
                make_track_with_album("slm-1", "Album A", 180),
                make_track_with_album("slm-2", "Album B", 180),
            ],
            start_index: 0,
            push_history: false,
        })
        .await
        .unwrap();

    recv_event_matching(
        &mut session.events,
        |e| matches!(e, SessionEvent::StreamLoaded { track_id, .. } if track_id == "slm-1"),
    )
    .await;
    mpv_tx.send(MpvEvent::PlaybackStarted).await.unwrap();
    mpv_tx.send(MpvEvent::Duration(180.0)).await.unwrap();

    mpv_tx.send(MpvEvent::Position(136.0)).await.unwrap();
    tokio::time::sleep(Duration::from_millis(120)).await;
    mpv_tx.send(MpvEvent::Position(140.5)).await.unwrap();

    recv_event_matching(&mut session.events, |e| {
        matches!(e, SessionEvent::MixingStateChanged(Some(_)))
    })
    .await;
    driver.clear_calls();

    // 1-second sleep timer enters fade immediately -> must cancel LoopMix overlap and stop outgoing deck.
    session
        .handle
        .send(SessionCommand::SetSleepTimer(Some(1)))
        .await
        .unwrap();

    recv_event_matching(&mut session.events, |e| {
        matches!(e, SessionEvent::MixingStateChanged(None))
    })
    .await;
    recv_event_matching(&mut session.events, |e| {
        matches!(e, SessionEvent::PausedChanged { paused: true, .. })
    })
    .await;

    let calls = driver.calls();
    assert!(calls.contains(&TestDriverCall::OutgoingAbLoop(None, None)));
    assert!(calls.contains(&TestDriverCall::StopOutgoing));
    assert!(calls.contains(&TestDriverCall::Paused(true)));

    session.handle.shutdown().await;
}

#[tokio::test]
async fn non_finite_mpv_metrics_and_seeks_do_not_poison_playback() {
    let driver = Arc::new(RecordingDriver::default());
    let source = Arc::new(StaticSource {
        stream: ResolvedStream {
            url: "https://example.com/audio.webm".to_string(),
            badge: "OPUS 256kbps".to_string(),
            headers: Vec::new(),
        },
    });
    let (mpv_tx, mpv_rx) = mpsc::channel(16);
    let mut session = PlaybackSession::spawn(
        fast_test_config(),
        Arc::clone(&driver) as Arc<dyn PlaybackAudioDriver>,
        source,
        mpv_rx,
    );

    session
        .handle
        .send(SessionCommand::PlayQueue {
            tracks: vec![make_track("nan-guard-1", 180)],
            start_index: 0,
            push_history: false,
        })
        .await
        .unwrap();

    recv_event_matching(
        &mut session.events,
        |e| matches!(e, SessionEvent::StreamLoaded { track_id, .. } if track_id == "nan-guard-1"),
    )
    .await;
    mpv_tx.send(MpvEvent::PlaybackStarted).await.unwrap();
    mpv_tx.send(MpvEvent::Duration(180.0)).await.unwrap();
    mpv_tx.send(MpvEvent::Position(25.0)).await.unwrap();
    tokio::time::sleep(Duration::from_millis(20)).await;

    driver.clear_calls();
    mpv_tx.send(MpvEvent::Duration(f64::NAN)).await.unwrap();
    mpv_tx
        .send(MpvEvent::Duration(f64::INFINITY))
        .await
        .unwrap();
    mpv_tx.send(MpvEvent::Position(f64::NAN)).await.unwrap();
    mpv_tx
        .send(MpvEvent::Position(f64::NEG_INFINITY))
        .await
        .unwrap();
    session
        .handle
        .send(SessionCommand::SeekAbsolute(f64::NAN))
        .await
        .unwrap();
    session
        .handle
        .send(SessionCommand::SeekRelative(f64::INFINITY))
        .await
        .unwrap();
    tokio::time::sleep(Duration::from_millis(30)).await;

    let progress = session.handle.progress();
    assert!(progress.position_secs.is_finite());
    assert!(progress.duration_secs.is_finite());
    assert!((progress.duration_secs - 180.0).abs() < 1e-6);
    assert!(progress.position_secs >= 25.0);
    assert!(!driver
        .calls()
        .iter()
        .any(|c| matches!(c, TestDriverCall::Seek(_))));

    session.handle.shutdown().await;
}

#[tokio::test]
async fn restore_queue_remains_paused_and_resumes_at_saved_position_on_play() {
    let driver = Arc::new(RecordingDriver::default());
    let source = Arc::new(StaticSource {
        stream: ResolvedStream {
            url: "https://audio.example/restored.opus".to_string(),
            badge: "OPUS 160".to_string(),
            headers: Vec::new(),
        },
    });
    let (mpv_tx, mpv_rx) = mpsc::channel(16);
    let mut cfg = fast_test_config();
    cfg.initial_shuffle = true;
    cfg.initial_repeat = RepeatMode::All;
    let mut session = PlaybackSession::spawn(
        cfg,
        Arc::clone(&driver) as Arc<dyn PlaybackAudioDriver>,
        source,
        mpv_rx,
    );

    let tracks = vec![
        make_track("rest-1", 180),
        make_track("rest-2", 240),
        make_track("rest-3", 210),
    ];
    session
        .handle
        .send(SessionCommand::RestoreQueue {
            tracks: tracks.clone(),
            current_index: Some(1),
            history: vec![0],
            position_secs: 74.5,
            stream_badge: "OPUS 160".to_string(),
        })
        .await
        .unwrap();

    recv_event_matching(&mut session.events, |e| {
        matches!(
            e,
            SessionEvent::SessionRestored {
                current_index: Some(1),
                ..
            }
        )
    })
    .await;

    // Restoring a cold session must not resolve or start playing automatically.
    assert!(!driver
        .calls()
        .iter()
        .any(|c| matches!(c, TestDriverCall::Load(_) | TestDriverCall::LoadAt(_, _))));
    let progress = session.handle.progress();
    assert!(progress.paused);
    assert!((progress.position_secs - 74.5).abs() < 1e-6);

    // Seeking while cold-restored updates the pending resume position.
    session
        .handle
        .send(SessionCommand::SeekAbsolute(95.0))
        .await
        .unwrap();
    recv_event_matching(
        &mut session.events,
        |e| matches!(e, SessionEvent::Seeked { position_secs, .. } if (*position_secs - 95.0).abs() < 1e-6),
    )
    .await;

    let snap = session
        .handle
        .snapshot_persistence()
        .await
        .expect("restored session should snapshot cleanly");
    assert_eq!(snap.current_index, Some(1));
    assert_eq!(snap.history, vec![0]);
    assert!((snap.position_secs - 95.0).abs() < 1e-6);

    // Pressing play starts track 1 at 95.0s and advances cleanly to track 2 (rest-3).
    session
        .handle
        .send(SessionCommand::SetPaused(false))
        .await
        .unwrap();
    recv_event_matching(&mut session.events, |e| {
        matches!(
            e,
            SessionEvent::StreamLoaded { track_id, resume_at, .. }
                if track_id == "rest-2" && (*resume_at - 95.0).abs() < 1e-6
        )
    })
    .await;
    mpv_tx.send(MpvEvent::PlaybackStarted).await.unwrap();
    tokio::time::sleep(Duration::from_millis(20)).await;
    assert!(driver
        .calls()
        .iter()
        .any(|c| matches!(c, TestDriverCall::LoadAt(u, pos) if u.contains("restored.opus") && (*pos - 95.0).abs() < 1e-6)));

    driver.clear_calls();
    session.handle.send(SessionCommand::Next).await.unwrap();
    recv_event_matching(
        &mut session.events,
        |e| matches!(e, SessionEvent::StreamLoaded { track_id, resume_at, .. } if track_id == "rest-3" && *resume_at < 0.05),
    )
    .await;
    mpv_tx.send(MpvEvent::PlaybackStarted).await.unwrap();
    tokio::time::sleep(Duration::from_millis(20)).await;
    let snap_next = session.handle.snapshot_persistence().await.unwrap();
    assert_eq!(snap_next.current_index, Some(2));
    assert_eq!(snap_next.history, vec![0, 1]);

    session.handle.shutdown().await;
}

#[tokio::test]
async fn restore_position_is_cleared_if_user_skips_before_resuming() {
    let driver = Arc::new(RecordingDriver::default());
    let source = Arc::new(StaticSource {
        stream: ResolvedStream {
            url: "https://audio.example/skip.opus".to_string(),
            badge: "OPUS".to_string(),
            headers: Vec::new(),
        },
    });
    let (_mpv_tx, mpv_rx) = mpsc::channel(16);
    let mut session = PlaybackSession::spawn(
        fast_test_config(),
        Arc::clone(&driver) as Arc<dyn PlaybackAudioDriver>,
        source,
        mpv_rx,
    );

    session
        .handle
        .send(SessionCommand::RestoreQueue {
            tracks: vec![make_track("skip-1", 180), make_track("skip-2", 200)],
            current_index: Some(0),
            history: Vec::new(),
            position_secs: 60.0,
            stream_badge: "OPUS".to_string(),
        })
        .await
        .unwrap();
    recv_event_matching(&mut session.events, |e| {
        matches!(e, SessionEvent::SessionRestored { .. })
    })
    .await;

    session.handle.send(SessionCommand::Next).await.unwrap();
    recv_event_matching(
        &mut session.events,
        |e| matches!(e, SessionEvent::StreamLoaded { track_id, resume_at, .. } if track_id == "skip-2" && *resume_at < 0.05),
    )
    .await;

    session.handle.shutdown().await;
}
