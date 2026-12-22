//! Deterministic unit tests for [`PlaybackSession`] audio quality, transport controls,
//! sleep-timer fades, crossfade ramps, automix cueing, and queue/restore lifecycle.
//!
//! 1. **Test Doubles & Harness**: `RecordingDriver`, `StaticSource`, `UpgradeableSource`, and
//!    `SessionHarness` isolate actor transitions without spawning live `mpv` or `yt-dlp` subprocesses.
//! 2. **Automix Fixtures**: Shared `make_automix_service`, `make_vocal_profile`, and
//!    `make_test_analysis` builders feed deterministic beat/vocal maps into `AutomixService`.
//! 3. **Coverage**: Exercises FLAC/VBR telemetry, speed/silence/video-mode switching, sleep-timer
//!    fades, single- and dual-deck crossfade ramps, automix beat-sync/tempo-ramp/LoopMix,
//!    equalizer/normalization/audio-device fallback, queue reorder/like sync, and cold restore.

use super::{
    clamp_crossfade_secs, compute_crossfade_entry_volume, compute_crossfade_exit_volume,
    AudioPipelineTelemetry, PlaybackAudioDriver, PlaybackSession, PlaybackSessionConfig,
    PlaybackStreamSource, SessionCommand, SessionEvent, SessionPolicy,
};
use crate::automix::AutomixService;
use crate::config::NormalizationMode;
use crate::downloads::test_support::TempTestDir;
use crate::player::mpv::{AudioOutputDevice, MpvAudioParams, MpvEvent};
use sonata_core::automix::{TrackAnalysis, AUTOMIX_ANALYSIS_VERSION};
use sonata_core::cache::CacheDb;
use sonata_core::player::RepeatMode;
use sonata_core::providers::hifi::ResolvedStream;
use sonata_core::providers::{ProviderSource, Track};
use std::future::Future;
use std::ops::Range;
use std::pin::Pin;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;
use tokio::sync::{mpsc, Notify};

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
    NormalizationMode(NormalizationMode),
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

    fn record(&self, call: TestDriverCall) {
        self.calls.lock().expect("driver lock").push(call);
    }

    fn calls(&self) -> Vec<TestDriverCall> {
        self.calls.lock().expect("driver lock").clone()
    }

    fn clear_calls(&self) {
        self.calls.lock().expect("driver lock").clear();
    }

    fn volumes(&self) -> Vec<u8> {
        self.calls()
            .into_iter()
            .filter_map(|c| match c {
                TestDriverCall::Volume(v) => Some(v),
                _ => None,
            })
            .collect()
    }

    fn outgoing_volumes(&self) -> Vec<u8> {
        self.calls()
            .into_iter()
            .filter_map(|c| match c {
                TestDriverCall::OutgoingVolume(v) => Some(v),
                _ => None,
            })
            .collect()
    }

    fn speeds(&self) -> Vec<f64> {
        self.calls()
            .into_iter()
            .filter_map(|c| match c {
                TestDriverCall::Speed(s) => Some(s),
                _ => None,
            })
            .collect()
    }

    fn active_speeds(&self) -> Vec<f64> {
        self.calls()
            .into_iter()
            .filter_map(|c| match c {
                TestDriverCall::ActiveSpeed(s) => Some(s),
                _ => None,
            })
            .collect()
    }
}

impl PlaybackAudioDriver for RecordingDriver {
    fn load_stream(&self, stream: &ResolvedStream) {
        self.record(TestDriverCall::Load(stream.url.clone()));
    }

    fn load_stream_at(&self, stream: &ResolvedStream, start_secs: f64) {
        self.record(TestDriverCall::LoadAt(stream.url.clone(), start_secs));
    }

    fn stop(&self) {
        self.record(TestDriverCall::Stop);
    }

    fn set_paused(&self, paused: bool) {
        self.record(TestDriverCall::Paused(paused));
    }

    fn seek_absolute(&self, secs: f64) {
        self.record(TestDriverCall::Seek(secs));
    }

    fn set_volume(&self, volume: u8) {
        self.record(TestDriverCall::Volume(volume));
    }

    fn set_speed(&self, speed: f64) {
        self.record(TestDriverCall::Speed(speed));
    }

    fn set_active_speed(&self, speed: f64) {
        self.record(TestDriverCall::ActiveSpeed(speed));
    }

    fn set_skip_silence(&self, enabled: bool) {
        self.record(TestDriverCall::SkipSilence(enabled));
    }

    fn set_gapless(&self, enabled: bool) {
        self.record(TestDriverCall::Gapless(enabled));
    }

    fn set_equalizer(&self, enabled: bool, bands_db: [f32; 10], preamp_db: f32) {
        self.record(TestDriverCall::Equalizer {
            enabled,
            bands_db,
            preamp_db,
        });
    }

    fn set_normalization_mode(&self, mode: NormalizationMode) {
        self.record(TestDriverCall::NormalizationMode(mode));
    }

    fn set_audio_device(&self, device: &str) {
        self.record(TestDriverCall::AudioDevice(device.to_string()));
    }

    fn set_audio_exclusive(&self, enabled: bool) {
        self.record(TestDriverCall::AudioExclusive(enabled));
    }

    fn refresh_audio_devices(&self) {
        self.record(TestDriverCall::RefreshAudioDevices);
    }

    fn set_video_mode(
        &self,
        enabled: bool,
        url: Option<String>,
        headers: Vec<(String, String)>,
        seek_secs: Option<f64>,
    ) -> Pin<Box<dyn Future<Output = Result<(), String>> + Send + '_>> {
        self.record(TestDriverCall::VideoMode {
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
        self.record(TestDriverCall::PrepareSecondaryDeck);
        Box::pin(async { Ok(()) })
    }

    fn teardown_secondary_deck(&self) -> Pin<Box<dyn Future<Output = ()> + Send + '_>> {
        self.record(TestDriverCall::TeardownSecondaryDeck);
        Box::pin(async {})
    }

    fn start_overlap_next(
        &self,
        stream: &ResolvedStream,
        initial_volume: u8,
    ) -> Pin<Box<dyn Future<Output = Result<(), String>> + Send + '_>> {
        self.record(TestDriverCall::StartOverlapNext {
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
        if start_secs.is_finite() && start_secs >= 0.05 {
            self.record(TestDriverCall::StartOverlapNextAt {
                url: stream.url.clone(),
                initial_volume,
                start_secs,
            });
        } else {
            self.record(TestDriverCall::StartOverlapNext {
                url: stream.url.clone(),
                initial_volume,
            });
        }
        Box::pin(async { Ok(()) })
    }

    fn set_outgoing_volume(&self, volume: u8) {
        self.record(TestDriverCall::OutgoingVolume(volume));
    }

    fn set_outgoing_paused(&self, paused: bool) {
        self.record(TestDriverCall::OutgoingPaused(paused));
    }

    fn set_outgoing_ab_loop(&self, start_secs: Option<f64>, end_secs: Option<f64>) {
        self.record(TestDriverCall::OutgoingAbLoop(start_secs, end_secs));
    }

    fn stop_outgoing(&self) {
        self.record(TestDriverCall::StopOutgoing);
    }

    fn shutdown(&self) -> Pin<Box<dyn Future<Output = ()> + Send + '_>> {
        self.record(TestDriverCall::Shutdown);
        Box::pin(async {})
    }
}

struct StaticSource {
    stream: ResolvedStream,
}

impl StaticSource {
    fn new(url: impl Into<String>, badge: impl Into<String>) -> Arc<Self> {
        Arc::new(Self {
            stream: ResolvedStream {
                url: url.into(),
                badge: badge.into(),
                headers: Vec::new(),
            },
        })
    }

    fn with_headers(
        url: impl Into<String>,
        badge: impl Into<String>,
        headers: Vec<(String, String)>,
    ) -> Arc<Self> {
        Arc::new(Self {
            stream: ResolvedStream {
                url: url.into(),
                badge: badge.into(),
                headers,
            },
        })
    }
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

struct UpgradeableSource {
    base: ResolvedStream,
    upgraded: ResolvedStream,
    upgrade_calls: Arc<AtomicUsize>,
    gate: Option<Arc<Notify>>,
}

impl UpgradeableSource {
    fn new(
        base_url: &str,
        base_badge: &str,
        upgraded_url: &str,
        upgraded_badge: &str,
    ) -> (Arc<Self>, Arc<AtomicUsize>) {
        let upgrade_calls = Arc::new(AtomicUsize::new(0));
        let src = Arc::new(Self {
            base: ResolvedStream {
                url: base_url.to_string(),
                badge: base_badge.to_string(),
                headers: Vec::new(),
            },
            upgraded: ResolvedStream {
                url: upgraded_url.to_string(),
                badge: upgraded_badge.to_string(),
                headers: Vec::new(),
            },
            upgrade_calls: Arc::clone(&upgrade_calls),
            gate: None,
        });
        (src, upgrade_calls)
    }

    fn gated(
        base_url: &str,
        base_badge: &str,
        upgraded_url: &str,
        upgraded_badge: &str,
    ) -> (Arc<Self>, Arc<Notify>) {
        let gate = Arc::new(Notify::new());
        let src = Arc::new(Self {
            base: ResolvedStream {
                url: base_url.to_string(),
                badge: base_badge.to_string(),
                headers: Vec::new(),
            },
            upgraded: ResolvedStream {
                url: upgraded_url.to_string(),
                badge: upgraded_badge.to_string(),
                headers: Vec::new(),
            },
            upgrade_calls: Arc::new(AtomicUsize::new(0)),
            gate: Some(Arc::clone(&gate)),
        });
        (src, gate)
    }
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
        let gate = self.gate.clone();
        let u = self.upgraded.clone();
        Box::pin(async move {
            if let Some(g) = gate {
                g.notified().await;
            }
            calls.fetch_add(1, Ordering::SeqCst);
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
        initial_clap_enabled: false,
        initial_discovery_enabled: true,
        initial_hf_auto_update_models: true,
        automix_service: None,
        initial_eq_enabled: false,
        initial_eq_bands_db: [0.0; 10],
        initial_eq_preamp_db: 0.0,
        initial_normalization_mode: NormalizationMode::Off,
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

fn make_automix_service(label: &str) -> (TempTestDir, AutomixService) {
    let tmp = TempTestDir::new(label);
    let db = CacheDb::open_at(&tmp.path().join("cache.db")).expect("open cache db");
    let automix = AutomixService::new(tmp.path().join("models"), Some(db));
    (tmp, automix)
}

fn make_vocal_profile(default_level: f32, ranges: &[(Range<usize>, f32)]) -> Vec<f32> {
    let mut profile = vec![default_level; 180];
    for (range, level) in ranges {
        for v in &mut profile[range.clone()] {
            *v = *level;
        }
    }
    profile
}

fn make_test_analysis(
    id: &str,
    bpm: f64,
    vocal_activity: Vec<f32>,
    outro: Option<f64>,
) -> TrackAnalysis {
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
        camelot_key: None,
        model_version: None,
        analyzed_at: 1_700_000_000,
    }
}

struct SessionHarness {
    driver: Arc<RecordingDriver>,
    mpv_tx: mpsc::Sender<MpvEvent>,
    session: PlaybackSession,
}

impl SessionHarness {
    fn spawn_with(
        cfg: PlaybackSessionConfig,
        driver: Arc<RecordingDriver>,
        source: Arc<dyn PlaybackStreamSource>,
        mpv_cap: usize,
    ) -> Self {
        let (mpv_tx, mpv_rx) = mpsc::channel(mpv_cap);
        let session = PlaybackSession::spawn(
            cfg,
            Arc::clone(&driver) as Arc<dyn PlaybackAudioDriver>,
            source,
            mpv_rx,
        );
        Self {
            driver,
            mpv_tx,
            session,
        }
    }

    fn spawn_static(url: &str, badge: &str) -> Self {
        Self::spawn_with(
            fast_test_config(),
            Arc::new(RecordingDriver::default()),
            StaticSource::new(url, badge),
            32,
        )
    }

    fn spawn_dual_deck(cfg: PlaybackSessionConfig, url: &str, badge: &str) -> Self {
        Self::spawn_with(
            cfg,
            Arc::new(RecordingDriver::dual_deck()),
            StaticSource::new(url, badge),
            64,
        )
    }

    async fn send(&self, cmd: SessionCommand) {
        self.session.handle.send(cmd).await.unwrap();
    }

    async fn send_mpv(&self, ev: MpvEvent) {
        self.mpv_tx.send(ev).await.unwrap();
    }

    async fn play_queue(&self, tracks: Vec<Track>) {
        self.send(SessionCommand::PlayQueue {
            tracks,
            start_index: 0,
            push_history: false,
        })
        .await;
    }

    async fn recv_matching<F>(&mut self, mut pred: F) -> SessionEvent
    where
        F: FnMut(&SessionEvent) -> bool,
    {
        tokio::time::timeout(Duration::from_secs(4), async {
            while let Some(ev) = self.session.events.recv().await {
                if pred(&ev) {
                    return ev;
                }
            }
            panic!("session event channel closed before matching event arrived");
        })
        .await
        .expect("timed out waiting for SessionEvent")
    }

    async fn wait_any_loaded(&mut self) -> SessionEvent {
        self.recv_matching(|e| matches!(e, SessionEvent::StreamLoaded { .. }))
            .await
    }

    async fn wait_loaded(&mut self, expected_id: &str) -> SessionEvent {
        self.recv_matching(
            |e| matches!(e, SessionEvent::StreamLoaded { track_id, .. } if track_id == expected_id),
        )
        .await
    }

    async fn wait_paused(&mut self, expected: bool) {
        self.recv_matching(
            |e| matches!(e, SessionEvent::PausedChanged { paused, .. } if *paused == expected),
        )
        .await;
    }

    async fn wait_video_mode(&mut self, expected: bool) {
        self.recv_matching(|e| {
            matches!(
                e,
                SessionEvent::PlaybackOptionsChanged { video_mode, .. } if *video_mode == expected
            )
        })
        .await;
    }

    async fn start_automix_queue(
        &mut self,
        crossfade_secs: u8,
        tracks: Vec<Track>,
        first_id: &str,
        duration_secs: f64,
    ) {
        self.send(SessionCommand::SetCrossfade(crossfade_secs))
            .await;
        self.send(SessionCommand::SetAutomix(true)).await;
        self.play_queue(tracks).await;
        self.wait_loaded(first_id).await;
        self.send_mpv(MpvEvent::PlaybackStarted).await;
        self.send_mpv(MpvEvent::Duration(duration_secs)).await;
    }

    async fn shutdown(self) {
        self.session.handle.shutdown().await;
    }
}

#[tokio::test]
async fn emits_measured_audio_quality_for_live_and_local_flac_streams() {
    let dir = TempTestDir::new("session_local_flac");
    let flac_path = dir.path().join("lossless.flac");
    // 198_000 bytes over 1.8s -> 880 kbps exact
    std::fs::write(&flac_path, vec![0u8; 198_000]).expect("write test flac");

    let mut h = SessionHarness::spawn_static(&flac_path.to_string_lossy(), "FLAC · Local");
    h.play_queue(vec![make_track("local-flac", 2)]).await;
    h.wait_any_loaded().await;

    h.send_mpv(MpvEvent::PlaybackStarted).await;
    h.send_mpv(MpvEvent::Duration(1.8)).await;
    h.send_mpv(MpvEvent::AudioCodec(Some("flac".to_string())))
        .await;
    h.send_mpv(MpvEvent::AudioParams(Some(MpvAudioParams {
        sample_rate_hz: Some(44100),
        bit_depth: Some(16),
        format: Some("s16".to_string()),
        channels: Some(2),
    })))
    .await;

    let local_ev = h
        .recv_matching(|e| {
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
    h.send_mpv(MpvEvent::AudioBitrate(Some(2_450_000))).await;
    h.send_mpv(MpvEvent::AudioParams(Some(MpvAudioParams {
        sample_rate_hz: Some(96000),
        bit_depth: Some(24),
        format: Some("s24".to_string()),
        channels: Some(2),
    })))
    .await;

    h.recv_matching(|e| {
        matches!(
            e,
            SessionEvent::AudioQualityUpdated { badge, .. }
                if badge == "FLAC · 2450 kbps · 24-bit/96kHz"
        )
    })
    .await;

    h.shutdown().await;
}

#[tokio::test]
async fn stabilizes_vbr_audio_bitrate_without_badge_flicker() {
    let mut h = SessionHarness::spawn_static(
        "https://cdn.example.com/audio.m4a",
        "AAC 320kbps · JioSaavn",
    );
    h.play_queue(vec![make_track("vbr-1", 180)]).await;
    h.wait_any_loaded().await;

    h.send_mpv(MpvEvent::PlaybackStarted).await;
    h.send_mpv(MpvEvent::AudioCodec(Some("aac".to_string())))
        .await;

    for bps in [321_000_u64, 314_000, 328_000, 309_000] {
        h.send_mpv(MpvEvent::AudioBitrate(Some(bps))).await;
    }

    h.recv_matching(|e| {
        matches!(
            e,
            SessionEvent::AudioQualityUpdated { badge, bitrate_kbps: Some(320), .. }
                if badge == "AAC · 320 kbps"
        )
    })
    .await;

    // Drain briefly to verify no 321/314/328/309 kbps jitter badges were emitted.
    while let Ok(Some(ev)) =
        tokio::time::timeout(Duration::from_millis(60), h.session.events.recv()).await
    {
        if let SessionEvent::AudioQualityUpdated { badge, .. } = ev {
            assert_eq!(badge, "AAC · 320 kbps");
        }
    }

    h.shutdown().await;
}

#[tokio::test]
async fn handles_speed_skip_silence_and_video_mode_switch() {
    let mut h = SessionHarness::spawn_with(
        fast_test_config(),
        Arc::new(RecordingDriver::default()),
        StaticSource::with_headers(
            "https://example.com/audio.webm",
            "OPUS 256kbps · Extreme",
            vec![("User-Agent".to_string(), "SonataTest/1.0".to_string())],
        ),
        32,
    );

    h.play_queue(vec![make_track("vid-1", 180)]).await;
    h.wait_any_loaded().await;
    h.send_mpv(MpvEvent::PlaybackStarted).await;
    h.send_mpv(MpvEvent::Position(42.5)).await;

    // Speed clamping
    h.send(SessionCommand::SetPlaybackSpeed(4.0)).await;
    h.recv_matching(|e| {
        matches!(
            e,
            SessionEvent::PlaybackOptionsChanged { playback_speed, .. }
                if (*playback_speed - 2.0).abs() < 1e-6
        )
    })
    .await;

    // Enable skip silence in audio mode
    h.send(SessionCommand::SetSkipSilence(true)).await;
    h.recv_matching(|e| {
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
    h.send(SessionCommand::SetVideoMode {
        enabled: true,
        url: Some("https://example.com/video720.mp4".to_string()),
        headers: vec![(
            "Referer".to_string(),
            "https://music.youtube.com/".to_string(),
        )],
        seek_secs: Some(42.5),
    })
    .await;
    h.recv_matching(|e| {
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
    h.send(SessionCommand::SetVideoMode {
        enabled: false,
        url: None,
        headers: Vec::new(),
        seek_secs: Some(50.0),
    })
    .await;
    h.recv_matching(|e| {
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

    let calls = h.driver.calls();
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

    h.shutdown().await;
}

#[tokio::test]
async fn sleep_timer_fades_volume_pauses_and_restores_volume() {
    let mut h = SessionHarness::spawn_static("https://example.com/audio.webm", "AAC · 320 kbps");
    h.play_queue(vec![make_track("sleep-1", 300)]).await;
    h.wait_any_loaded().await;
    h.send_mpv(MpvEvent::PlaybackStarted).await;

    // 1-second sleep timer enters fade immediately (min(5s, 1s) = 1s fade) and pauses + restores 80
    h.send(SessionCommand::SetSleepTimer(Some(1))).await;
    h.wait_paused(true).await;
    h.recv_matching(|e| {
        matches!(
            e,
            SessionEvent::PlaybackOptionsChanged {
                sleep_timer_remaining_secs: None,
                ..
            }
        )
    })
    .await;

    let volumes = h.driver.volumes();
    assert!(
        volumes.iter().any(|&v| v < 80),
        "expected smooth fade volumes below 80, got {volumes:?}"
    );
    assert_eq!(
        volumes.last().copied(),
        Some(80),
        "expected volume restored to 80 after pause, got {volumes:?}"
    );

    h.shutdown().await;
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

    let mut h = SessionHarness::spawn_static("https://example.com/audio.webm", "OPUS 256kbps");

    h.send(SessionCommand::SetGapless(false)).await;
    h.send(SessionCommand::SetCrossfade(15)).await;
    h.play_queue(vec![
        make_track_with_album("cf-1", "Album A", 20),
        make_track_with_album("cf-2", "Album B", 20),
    ])
    .await;
    h.wait_any_loaded().await;
    h.send_mpv(MpvEvent::PlaybackStarted).await;
    h.send_mpv(MpvEvent::Duration(20.0)).await;

    // Advance into the final 8s (capped at 40% of 20s = 8s) so exit ramp lowers volume below 80.
    h.send_mpv(MpvEvent::Position(16.0)).await;
    tokio::time::sleep(Duration::from_millis(120)).await;

    let exit_vols = h.driver.volumes();
    assert!(
        exit_vols.iter().any(|&v| v < 80),
        "expected crossfade exit volume ramp below 80, got {exit_vols:?}"
    );

    // Video mode automatically bypasses crossfade and restores configured volume 80.
    h.send(SessionCommand::SetVideoMode {
        enabled: true,
        url: Some("https://example.com/vid.mp4".to_string()),
        headers: Vec::new(),
        seek_secs: Some(16.0),
    })
    .await;
    h.wait_video_mode(true).await;
    assert_eq!(h.driver.volumes().last().copied(), Some(80));

    // Exit video mode and trigger natural track end -> next track fades in from 0.
    h.send(SessionCommand::SetVideoMode {
        enabled: false,
        url: None,
        headers: Vec::new(),
        seek_secs: Some(18.0),
    })
    .await;
    h.wait_video_mode(false).await;
    h.send_mpv(MpvEvent::PlaybackStarted).await;
    h.send_mpv(MpvEvent::Position(18.5)).await;
    tokio::time::sleep(Duration::from_millis(90)).await;
    h.send_mpv(MpvEvent::TrackEnded).await;
    h.wait_loaded("cf-2").await;
    h.send_mpv(MpvEvent::PlaybackStarted).await;
    tokio::time::sleep(Duration::from_millis(120)).await;

    let calls = h.driver.calls();
    assert!(calls.contains(&TestDriverCall::Gapless(false)));
    assert!(
        calls.contains(&TestDriverCall::Volume(0)),
        "expected entry fade-in starting from 0, got {calls:?}"
    );

    h.shutdown().await;
}

#[tokio::test]
async fn video_mode_blocks_hifi_upgrade_tracks_video_errors_and_preserves_paused_state() {
    let (source, upgrade_calls) = UpgradeableSource::new(
        "https://example.com/audio-base.webm",
        "OPUS 128kbps",
        "https://example.com/audio-hifi.flac",
        "FLAC · 900 kbps",
    );
    let mut cfg = fast_test_config();
    cfg.policy.hifi_substitution = true;
    cfg.initial_gapless = false;
    cfg.initial_muted = true;

    let mut h = SessionHarness::spawn_with(cfg, Arc::new(RecordingDriver::default()), source, 32);

    // Initial gapless and muted flags are pushed to driver on startup.
    tokio::time::sleep(Duration::from_millis(30)).await;
    let startup_calls = h.driver.calls();
    assert!(startup_calls.contains(&TestDriverCall::Gapless(false)));
    assert!(startup_calls.contains(&TestDriverCall::Volume(0)));

    h.play_queue(vec![make_track("v-err-1", 180)]).await;
    h.wait_any_loaded().await;
    h.send_mpv(MpvEvent::PlaybackStarted).await;
    h.recv_matching(|e| matches!(e, SessionEvent::PlaybackStarted { .. }))
        .await;

    // Pause before switching to video mode; transient PlaybackStarted/Paused(false) must keep paused.
    h.send(SessionCommand::SetPaused(true)).await;
    h.wait_paused(true).await;

    let upgrades_before_video = upgrade_calls.load(Ordering::SeqCst);
    h.send(SessionCommand::SetVideoMode {
        enabled: true,
        url: Some("https://example.com/video720.mp4".to_string()),
        headers: Vec::new(),
        seek_secs: Some(15.0),
    })
    .await;
    h.wait_video_mode(true).await;

    h.send_mpv(MpvEvent::Paused(false)).await;
    h.send_mpv(MpvEvent::PlaybackStarted).await;
    tokio::time::sleep(Duration::from_millis(40)).await;
    assert!(h.session.handle.progress().paused);

    // Triggering policy update while in video mode must NOT fire Hi-Fi audio upgrade.
    h.send(SessionCommand::UpdatePolicy {
        policy: SessionPolicy {
            hifi_substitution: true,
            jiosaavn_enabled: false,
            cache_enabled: true,
        },
        trigger_upgrade: true,
    })
    .await;
    tokio::time::sleep(Duration::from_millis(40)).await;
    assert_eq!(upgrade_calls.load(Ordering::SeqCst), upgrades_before_video);

    // Video stream PlaybackError must NOT be dropped as stale.
    tokio::time::sleep(Duration::from_millis(60)).await;
    h.send_mpv(MpvEvent::PlaybackError {
        error: "video 403".to_string(),
        file: Some("https://example.com/video720.mp4".to_string()),
    })
    .await;
    h.recv_matching(|e| matches!(e, SessionEvent::RecoveryStarted { .. }))
        .await;

    h.shutdown().await;
}

#[tokio::test]
async fn stream_upgrade_preserves_paused_state_and_non_recoverable_eof_unfreezes() {
    let (source, _) = UpgradeableSource::new(
        "/tmp/local_unknown_dur.mp3",
        "MP3 · Local",
        "https://example.com/upgraded.flac",
        "FLAC · 900 kbps",
    );
    let mut cfg = fast_test_config();
    cfg.policy.hifi_substitution = true;
    let mut h = SessionHarness::spawn_with(cfg, Arc::new(RecordingDriver::default()), source, 32);

    let mut t1 = make_track("eof-1", 0);
    t1.duration_secs = None;
    let t2 = make_track("eof-2", 120);

    h.play_queue(vec![t1, t2]).await;
    h.wait_loaded("eof-1").await;
    h.send_mpv(MpvEvent::PlaybackStarted).await;
    h.recv_matching(|e| matches!(e, SessionEvent::StreamUpgraded { .. }))
        .await;
    h.send_mpv(MpvEvent::PlaybackStarted).await;

    // Wait past stale_error_grace, then emit TrackEnded with duration_secs == 0.0 -> must advance to eof-2.
    tokio::time::sleep(Duration::from_millis(70)).await;
    h.send_mpv(MpvEvent::TrackEnded).await;
    h.recv_matching(|e| {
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
    h.wait_loaded("eof-2").await;
    h.shutdown().await;

    // Also verify paused state survives StreamUpgrade when paused while upgrade is in flight.
    let (gated_source, gate) = UpgradeableSource::gated(
        "https://example.com/base.webm",
        "OPUS 128kbps",
        "https://example.com/hifi.flac",
        "FLAC · 900 kbps",
    );
    let mut gated_cfg = fast_test_config();
    gated_cfg.policy.hifi_substitution = true;
    let mut gated = SessionHarness::spawn_with(
        gated_cfg,
        Arc::new(RecordingDriver::default()),
        gated_source,
        32,
    );
    gated.play_queue(vec![make_track("upg-pause-1", 180)]).await;
    gated.wait_any_loaded().await;
    gated.send_mpv(MpvEvent::PlaybackStarted).await;
    gated
        .recv_matching(|e| matches!(e, SessionEvent::UpgradeStarted { .. }))
        .await;

    // Pause before the upgrade completes, then release the upgrade.
    gated.send(SessionCommand::SetPaused(true)).await;
    gated.wait_paused(true).await;
    gate.notify_one();
    gated
        .recv_matching(|e| matches!(e, SessionEvent::StreamUpgraded { .. }))
        .await;
    gated.send_mpv(MpvEvent::Paused(false)).await;
    gated.send_mpv(MpvEvent::PlaybackStarted).await;
    tokio::time::sleep(Duration::from_millis(40)).await;
    assert!(gated.session.handle.progress().paused);

    gated.shutdown().await;
}

#[tokio::test]
async fn crossfade_exit_restores_volume_on_backward_seek_and_next_track_removal() {
    let mut h = SessionHarness::spawn_static("https://example.com/audio.webm", "OPUS 256kbps");

    h.send(SessionCommand::SetCrossfade(8)).await;
    h.play_queue(vec![
        make_track_with_album("cf-seek-1", "Album A", 20),
        make_track_with_album("cf-seek-2", "Album B", 20),
    ])
    .await;
    h.wait_any_loaded().await;
    h.send_mpv(MpvEvent::PlaybackStarted).await;
    h.send_mpv(MpvEvent::Duration(20.0)).await;

    // Enter fade window (final 8s).
    h.send_mpv(MpvEvent::Position(16.0)).await;
    tokio::time::sleep(Duration::from_millis(100)).await;
    let last_vol = h.driver.volumes().into_iter().next_back().unwrap();
    assert!(last_vol < 80, "expected attenuated volume, got {last_vol}");

    // Seek backward out of fade window -> volume immediately restores to 80.
    h.send(SessionCommand::SeekAbsolute(4.0)).await;
    h.recv_matching(|e| matches!(e, SessionEvent::Seeked { .. }))
        .await;
    assert_eq!(h.driver.volumes().into_iter().next_back(), Some(80));

    // Re-enter fade window, then remove next track -> volume restores to 80.
    h.send_mpv(MpvEvent::Position(16.0)).await;
    tokio::time::sleep(Duration::from_millis(100)).await;
    h.send(SessionCommand::RemoveFromQueue(1)).await;
    h.recv_matching(|e| matches!(e, SessionEvent::QueueChanged { .. }))
        .await;
    assert_eq!(h.driver.volumes().into_iter().next_back(), Some(80));

    h.shutdown().await;
}

#[tokio::test]
async fn full_event_channel_does_not_stall_session_actor() {
    let h = SessionHarness::spawn_static("https://example.com/audio.webm", "OPUS 256kbps");
    h.play_queue(vec![make_track("stall-1", 300)]).await;
    h.send_mpv(MpvEvent::PlaybackStarted).await;

    // Intentionally never drain `session.events` while overflowing SESSION_EVENT_CAPACITY (128).
    for i in 0..160u32 {
        h.send(SessionCommand::SeekAbsolute(f64::from(i))).await;
    }

    let report = tokio::time::timeout(Duration::from_secs(2), h.session.handle.shutdown())
        .await
        .expect("session actor must shut down without stalling on full event channel");
    assert!(report.tasks_joined_cleanly);
}

#[tokio::test]
async fn pushes_initial_and_updated_equalizer_and_normalization_to_driver() {
    let mut cfg = fast_test_config();
    cfg.initial_eq_enabled = true;
    cfg.initial_eq_bands_db = [15.0, 2.5, 0.0, -20.0, f32::NAN, 1.0, 0.0, -1.5, 0.0, 2.0];
    cfg.initial_normalization_mode = NormalizationMode::ReplayGainTrack;

    let h = SessionHarness::spawn_with(
        cfg,
        Arc::new(RecordingDriver::default()),
        StaticSource::new("https://example.com/audio.webm", "OPUS 256kbps"),
        16,
    );

    tokio::time::sleep(Duration::from_millis(30)).await;
    let startup_calls = h.driver.calls();
    assert!(startup_calls.contains(&TestDriverCall::Equalizer {
        enabled: true,
        bands_db: [12.0, 2.5, 0.0, -12.0, 0.0, 1.0, 0.0, -1.5, 0.0, 2.0],
        preamp_db: 0.0,
    }));
    assert!(startup_calls.contains(&TestDriverCall::NormalizationMode(
        NormalizationMode::ReplayGainTrack
    )));

    h.send(SessionCommand::SetEqualizer {
        enabled: true,
        bands_db: [5.0, 4.5, 3.0, 1.5, 0.0, 0.0, 0.5, 0.5, 1.0, 1.0],
    })
    .await;
    h.send(SessionCommand::SetNormalizationMode(
        NormalizationMode::Dynamic,
    ))
    .await;

    let driver = Arc::clone(&h.driver);
    h.shutdown().await;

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

    let mut cfg = fast_test_config();
    cfg.initial_audio_device = "alsa/hw:CARD=USB_DAC,DEV=0".to_string();
    cfg.initial_audio_exclusive = true;

    let mut h = SessionHarness::spawn_with(
        cfg,
        Arc::new(RecordingDriver::default()),
        StaticSource::new(cached_path.to_string_lossy(), "FLAC · Cached"),
        32,
    );

    tokio::time::sleep(Duration::from_millis(30)).await;
    let startup_calls = h.driver.calls();
    assert!(startup_calls.contains(&TestDriverCall::AudioDevice(
        "alsa/hw:CARD=USB_DAC,DEV=0".to_string()
    )));
    assert!(startup_calls.contains(&TestDriverCall::AudioExclusive(true)));

    // 1. Device list arrives WITHOUT the configured USB DAC -> fallback to "auto" while preserving configured_device
    let partial_devices = vec![
        AudioOutputDevice::new("auto", "Auto"),
        AudioOutputDevice::new("pipewire/built-in", "Built-in Audio"),
    ];
    h.send_mpv(MpvEvent::AudioDevices(partial_devices)).await;
    h.send_mpv(MpvEvent::CurrentAo(Some("pipewire".to_string())))
        .await;

    h.recv_matching(|e| {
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

    let fallback_pipeline = h
        .recv_matching(|e| {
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
    h.send(SessionCommand::RefreshAudioDevices).await;
    let full_devices = vec![
        AudioOutputDevice::new("auto", "Auto"),
        AudioOutputDevice::new("pipewire", "PipeWire"),
        AudioOutputDevice::new("alsa/hw:CARD=USB_DAC,DEV=0", "USB DAC"),
    ];
    h.send_mpv(MpvEvent::AudioDevices(full_devices)).await;
    h.send_mpv(MpvEvent::CurrentAo(Some("alsa".to_string())))
        .await;

    h.recv_matching(|e| {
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
    h.play_queue(vec![make_track("pipe-1", 120)]).await;
    h.wait_any_loaded().await;

    h.send_mpv(MpvEvent::PlaybackStarted).await;
    h.send_mpv(MpvEvent::AudioCodec(Some("flac".to_string())))
        .await;
    h.send_mpv(MpvEvent::AudioBitrate(Some(880_000))).await;
    h.send_mpv(MpvEvent::AudioParams(Some(MpvAudioParams {
        sample_rate_hz: Some(44100),
        bit_depth: Some(16),
        format: Some("s16".to_string()),
        channels: Some(2),
    })))
    .await;
    h.send_mpv(MpvEvent::AudioOutParams(Some(MpvAudioParams {
        sample_rate_hz: Some(48000),
        bit_depth: Some(32),
        format: Some("s32".to_string()),
        channels: Some(2),
    })))
    .await;

    let resampled_ev = h
        .recv_matching(|e| {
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
    h.send_mpv(MpvEvent::AudioOutParams(Some(MpvAudioParams {
        sample_rate_hz: Some(44100),
        bit_depth: Some(24),
        format: Some("s24".to_string()),
        channels: Some(2),
    })))
    .await;
    h.recv_matching(|e| {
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
    h.send(SessionCommand::SetAudioDevice("pipewire".to_string()))
        .await;
    h.send(SessionCommand::SetAudioExclusive(false)).await;
    h.recv_matching(|e| {
        matches!(
            e,
            SessionEvent::AudioPipelineUpdated(p)
                if p.active_device == "pipewire" && !p.audio_exclusive && !p.exclusive_supported
        )
    })
    .await;

    let driver = Arc::clone(&h.driver);
    h.shutdown().await;

    let calls = driver.calls();
    assert!(calls.contains(&TestDriverCall::RefreshAudioDevices));
    assert!(calls.contains(&TestDriverCall::AudioDevice("auto".to_string())));
    assert!(calls.contains(&TestDriverCall::AudioDevice("pipewire".to_string())));
    assert!(calls.contains(&TestDriverCall::AudioExclusive(false)));
}

#[tokio::test]
async fn dual_deck_crossfade_overlaps_equal_power_and_stops_outgoing() {
    let mut h = SessionHarness::spawn_dual_deck(
        fast_test_config(),
        "https://example.com/audio.webm",
        "OPUS 256kbps",
    );

    h.send(SessionCommand::SetCrossfade(2)).await;
    h.play_queue(vec![
        make_track_with_album("dd-1", "Album A", 25),
        make_track_with_album("dd-2", "Album B", 25),
    ])
    .await;
    h.wait_loaded("dd-1").await;
    h.send_mpv(MpvEvent::PlaybackStarted).await;
    h.send_mpv(MpvEvent::Duration(25.0)).await;
    h.driver.clear_calls();

    // Enter 20s lookahead window -> prepares secondary deck and pre-resolves dd-2.
    h.send_mpv(MpvEvent::Position(10.0)).await;
    tokio::time::sleep(Duration::from_millis(80)).await;
    assert!(h
        .driver
        .calls()
        .contains(&TestDriverCall::PrepareSecondaryDeck));

    // Enter 2s crossfade window -> overlaps dd-2 without stopping outgoing deck.
    h.send_mpv(MpvEvent::Position(23.5)).await;
    h.wait_loaded("dd-2").await;

    let pre_start_calls = h.driver.calls();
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
        h.driver.outgoing_volumes().is_empty(),
        "outgoing volume must stay full while waiting for PlaybackStarted"
    );

    // Incoming playback starts -> equal-power ramp runs on 50ms ticks and completes within ~1.6s.
    h.send_mpv(MpvEvent::PlaybackStarted).await;
    tokio::time::sleep(Duration::from_millis(450)).await;
    let out_vols = h.driver.outgoing_volumes();
    let in_vols = h.driver.volumes();
    assert!(
        out_vols.iter().any(|&v| v < 80 && v > 0),
        "expected equal-power fade-out on outgoing deck, got {out_vols:?}"
    );
    assert!(
        in_vols.iter().any(|&v| v > 0 && v < 80),
        "expected equal-power fade-in on incoming deck, got {in_vols:?}"
    );

    tokio::time::sleep(Duration::from_millis(1300)).await;
    assert!(h.driver.calls().contains(&TestDriverCall::StopOutgoing));
    assert_eq!(h.driver.volumes().into_iter().next_back(), Some(80));

    h.shutdown().await;
}

#[tokio::test]
async fn dual_deck_crossfade_pause_resume_lockstep_and_cancel_on_seek_and_skip() {
    let mut h = SessionHarness::spawn_dual_deck(
        fast_test_config(),
        "https://example.com/audio.webm",
        "OPUS 256kbps",
    );

    h.send(SessionCommand::SetCrossfade(4)).await;
    h.play_queue(vec![
        make_track_with_album("lock-1", "Album A", 25),
        make_track_with_album("lock-2", "Album B", 25),
        make_track_with_album("lock-3", "Album C", 25),
    ])
    .await;
    h.wait_loaded("lock-1").await;
    h.send_mpv(MpvEvent::PlaybackStarted).await;
    h.send_mpv(MpvEvent::Duration(25.0)).await;
    h.send_mpv(MpvEvent::Position(10.0)).await;
    tokio::time::sleep(Duration::from_millis(80)).await;
    h.send_mpv(MpvEvent::Position(21.5)).await;
    h.wait_loaded("lock-2").await;
    h.send_mpv(MpvEvent::PlaybackStarted).await;
    tokio::time::sleep(Duration::from_millis(120)).await;

    // Pause during active overlap pauses both active and outgoing decks in lockstep.
    h.driver.clear_calls();
    h.send(SessionCommand::SetPaused(true)).await;
    h.wait_paused(true).await;
    let pause_calls = h.driver.calls();
    assert!(pause_calls.contains(&TestDriverCall::Paused(true)));
    assert!(pause_calls.contains(&TestDriverCall::OutgoingPaused(true)));
    assert!(!pause_calls.contains(&TestDriverCall::StopOutgoing));

    // Resume restarts overlap cleanly without dropping outgoing deck.
    h.driver.clear_calls();
    h.send(SessionCommand::SetPaused(false)).await;
    h.wait_paused(false).await;
    let resume_calls = h.driver.calls();
    assert!(resume_calls.contains(&TestDriverCall::Paused(false)));
    assert!(resume_calls.contains(&TestDriverCall::OutgoingPaused(false)));

    // Seek cancels active overlap immediately, stops outgoing, and restores volume.
    h.driver.clear_calls();
    h.send(SessionCommand::SeekAbsolute(5.0)).await;
    h.recv_matching(|e| matches!(e, SessionEvent::Seeked { .. }))
        .await;
    let seek_calls = h.driver.calls();
    assert!(seek_calls.contains(&TestDriverCall::StopOutgoing));
    assert!(seek_calls.contains(&TestDriverCall::Volume(80)));

    // Trigger overlap to lock-3, then skip via Next -> cancels overlap immediately.
    h.send_mpv(MpvEvent::Duration(25.0)).await;
    h.send_mpv(MpvEvent::Position(10.0)).await;
    tokio::time::sleep(Duration::from_millis(80)).await;
    h.send_mpv(MpvEvent::Position(21.5)).await;
    h.wait_loaded("lock-3").await;
    h.driver.clear_calls();
    h.send(SessionCommand::Next).await;
    h.wait_paused(true).await;
    let skip_calls = h.driver.calls();
    assert!(skip_calls.contains(&TestDriverCall::StopOutgoing));
    assert!(skip_calls.contains(&TestDriverCall::Volume(80)));

    h.shutdown().await;
}

#[tokio::test]
async fn crossfade_policy_bypasses_exclusive_video_repeat_one_and_same_album() {
    let mut h = SessionHarness::spawn_dual_deck(
        fast_test_config(),
        "https://example.com/audio.webm",
        "OPUS 256kbps",
    );

    h.send(SessionCommand::SetCrossfade(6)).await;

    // 1. Consecutive tracks from the same album bypass crossfade when unshuffled.
    h.play_queue(vec![
        make_track_with_album("alb-1", "Shared Album", 20),
        make_track_with_album("alb-2", "Shared Album", 20),
        make_track_with_album("alb-3", "Different Album", 20),
    ])
    .await;
    h.wait_loaded("alb-1").await;
    h.send_mpv(MpvEvent::PlaybackStarted).await;
    h.send_mpv(MpvEvent::Duration(20.0)).await;
    h.driver.clear_calls();
    h.send_mpv(MpvEvent::Position(16.0)).await;
    tokio::time::sleep(Duration::from_millis(120)).await;
    assert!(
        !h.driver.calls().iter().any(|c| matches!(
            c,
            TestDriverCall::PrepareSecondaryDeck
                | TestDriverCall::StartOverlapNext { .. }
                | TestDriverCall::Volume(_)
        )),
        "expected consecutive same-album tracks to bypass crossfade: {:?}",
        h.driver.calls()
    );

    // 2. Exclusive mode tears down secondary deck and bypasses crossfade even across albums.
    h.send(SessionCommand::PlayIndex {
        index: 1,
        push_history: false,
    })
    .await;
    h.wait_loaded("alb-2").await;
    h.send_mpv(MpvEvent::PlaybackStarted).await;
    h.send_mpv(MpvEvent::Duration(20.0)).await;

    h.driver.clear_calls();
    h.send(SessionCommand::SetAudioExclusive(true)).await;
    h.recv_matching(|e| matches!(e, SessionEvent::AudioPipelineUpdated(p) if p.audio_exclusive))
        .await;
    assert!(h
        .driver
        .calls()
        .contains(&TestDriverCall::TeardownSecondaryDeck));
    h.send_mpv(MpvEvent::Position(16.0)).await;
    tokio::time::sleep(Duration::from_millis(120)).await;
    assert!(
        !h.driver.calls().iter().any(|c| matches!(
            c,
            TestDriverCall::PrepareSecondaryDeck | TestDriverCall::StartOverlapNext { .. }
        )),
        "expected Exclusive Mode to bypass crossfade: {:?}",
        h.driver.calls()
    );

    // 3. Repeat One bypasses crossfade even when Exclusive Mode is turned off.
    h.send(SessionCommand::SetAudioExclusive(false)).await;
    h.send(SessionCommand::SetRepeat(RepeatMode::One)).await;
    h.recv_matching(|e| {
        matches!(
            e,
            SessionEvent::ModeChanged {
                repeat: RepeatMode::One,
                ..
            }
        )
    })
    .await;
    h.driver.clear_calls();
    h.send_mpv(MpvEvent::Position(16.0)).await;
    tokio::time::sleep(Duration::from_millis(120)).await;
    assert!(
        !h.driver.calls().iter().any(|c| matches!(
            c,
            TestDriverCall::PrepareSecondaryDeck | TestDriverCall::StartOverlapNext { .. }
        )),
        "expected Repeat One to bypass crossfade: {:?}",
        h.driver.calls()
    );

    // 4. Video Mode tears down secondary deck and bypasses crossfade.
    h.send(SessionCommand::SetRepeat(RepeatMode::Off)).await;
    h.driver.clear_calls();
    h.send(SessionCommand::SetVideoMode {
        enabled: true,
        url: Some("https://example.com/vid.mp4".to_string()),
        headers: Vec::new(),
        seek_secs: Some(16.0),
    })
    .await;
    h.wait_video_mode(true).await;
    assert!(h
        .driver
        .calls()
        .contains(&TestDriverCall::TeardownSecondaryDeck));
    h.send_mpv(MpvEvent::PlaybackStarted).await;
    h.send_mpv(MpvEvent::Position(16.5)).await;
    tokio::time::sleep(Duration::from_millis(120)).await;
    assert!(
        !h.driver.calls().iter().any(|c| matches!(
            c,
            TestDriverCall::PrepareSecondaryDeck | TestDriverCall::StartOverlapNext { .. }
        )),
        "expected Video Mode to bypass crossfade: {:?}",
        h.driver.calls()
    );

    h.shutdown().await;
}

#[tokio::test]
async fn automix_beat_aligned_cueing_and_plain_crossfade_fallback() {
    let (_tmp, automix) = make_automix_service("session_automix_cue");

    // Outgoing 180s @ 120 BPM: heavy vocals 10..160s, clean outro 160..180s.
    let out_vocals = make_vocal_profile(0.05, &[(10..160, 0.85)]);
    // Incoming 180s @ 120 BPM: vocals 0..4s (forces in_cue >= 4.0s!), clean 4..16s, vocals 16..170s.
    let in_vocals = make_vocal_profile(0.85, &[(4..16, 0.05)]);

    automix
        .save_analysis(make_test_analysis("amx-1", 120.0, out_vocals, Some(160.0)))
        .await;
    automix
        .save_analysis(make_test_analysis("amx-2", 120.0, in_vocals, Some(170.0)))
        .await;

    let mut h = SessionHarness::spawn_dual_deck(
        fast_test_config().with_automix_service(automix),
        "https://example.com/automix.webm",
        "OPUS 256kbps",
    );
    h.start_automix_queue(
        6,
        vec![
            make_track_with_album("amx-1", "Album A", 180),
            make_track_with_album("amx-2", "Album B", 180),
            make_track_with_album("amx-3", "Album C", 180),
        ],
        "amx-1",
        180.0,
    )
    .await;
    h.driver.clear_calls();

    // Enter 48s Automix lookahead window -> prepares secondary deck and plans BeatAlignedCrossfade.
    h.send_mpv(MpvEvent::Position(140.0)).await;
    tokio::time::sleep(Duration::from_millis(120)).await;
    assert!(h
        .driver
        .calls()
        .contains(&TestDriverCall::PrepareSecondaryDeck));
    assert!(
        !h.driver.calls().iter().any(|c| matches!(
            c,
            TestDriverCall::StartOverlapNext { .. } | TestDriverCall::StartOverlapNextAt { .. }
        )),
        "must wait for beat-aligned out_cue_secs before overlapping"
    );

    // Reach clean outro downbeat (around 160s, well before plain 174s crossfade point) ->
    // triggers dual-deck overlap with non-zero in_cue_secs (>= 4.0s).
    h.send_mpv(MpvEvent::Position(162.5)).await;
    if let SessionEvent::StreamLoaded { resume_at, .. } = h.wait_loaded("amx-2").await {
        assert!(
            resume_at >= 4.0,
            "expected beat-aligned incoming cue >= 4.0s to skip intro vocals, got {resume_at}"
        );
    }
    assert!(h.driver.calls().iter().any(|c| matches!(
        c,
        TestDriverCall::StartOverlapNextAt { start_secs, .. } if *start_secs >= 4.0
    )));

    // Complete overlap to amx-2, then test fallback when amx-3 has no cached analysis.
    h.send_mpv(MpvEvent::PlaybackStarted).await;
    h.send_mpv(MpvEvent::Duration(180.0)).await;
    tokio::time::sleep(Duration::from_millis(100)).await;
    h.send(SessionCommand::SeekAbsolute(10.0)).await;
    h.recv_matching(|e| matches!(e, SessionEvent::Seeked { .. }))
        .await;
    h.driver.clear_calls();

    // Enter lookahead for unanalyzed amx-3 -> falls back to C1 plain crossfade at remaining <= 6s.
    h.send_mpv(MpvEvent::Position(145.0)).await;
    tokio::time::sleep(Duration::from_millis(100)).await;
    assert!(!h.driver.calls().iter().any(|c| matches!(
        c,
        TestDriverCall::StartOverlapNext { .. } | TestDriverCall::StartOverlapNextAt { .. }
    )));

    h.send_mpv(MpvEvent::Position(175.0)).await;
    if let SessionEvent::StreamLoaded { resume_at, .. } = h.wait_loaded("amx-3").await {
        assert_eq!(resume_at, 0.0);
    }
    assert!(h.driver.calls().iter().any(|c| matches!(
        c,
        TestDriverCall::StartOverlapNext {
            url,
            initial_volume: 0,
        } if url == "https://example.com/automix.webm"
    )));

    h.shutdown().await;
}

#[tokio::test]
async fn automix_tempo_ramp_glides_speed_and_restores_on_completion_and_cancel() {
    let (_tmp, automix) = make_automix_service("session_automix_tempo_ramp");

    // Outgoing 180s @ 120 BPM (clean outro 176..180s -> 4s overlap); Incoming @ 126 BPM -> ratio ~0.9524.
    let out_vocals = make_vocal_profile(0.05, &[(10..176, 0.85)]);
    let in_vocals = make_vocal_profile(0.05, &[(16..170, 0.85)]);

    automix
        .save_analysis(make_test_analysis("tr-1", 120.0, out_vocals, Some(176.0)))
        .await;
    automix
        .save_analysis(make_test_analysis(
            "tr-2",
            126.0,
            in_vocals.clone(),
            Some(170.0),
        ))
        .await;
    automix
        .save_analysis(make_test_analysis("tr-3", 120.0, in_vocals, Some(170.0)))
        .await;

    let mut h = SessionHarness::spawn_dual_deck(
        fast_test_config().with_automix_service(automix),
        "https://example.com/tempo.webm",
        "OPUS 256kbps",
    );
    h.start_automix_queue(
        3,
        vec![
            make_track_with_album("tr-1", "Album A", 180),
            make_track_with_album("tr-2", "Album B", 180),
            make_track_with_album("tr-3", "Album C", 180),
        ],
        "tr-1",
        180.0,
    )
    .await;
    h.driver.clear_calls();

    // Enter lookahead -> trigger overlap at 176.5s.
    h.send_mpv(MpvEvent::Position(160.0)).await;
    tokio::time::sleep(Duration::from_millis(100)).await;
    h.send_mpv(MpvEvent::Position(176.5)).await;

    let mixing_start = h
        .recv_matching(|e| matches!(e, SessionEvent::MixingStateChanged(Some(_))))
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

    h.send_mpv(MpvEvent::PlaybackStarted).await;
    let mixing_end = h
        .recv_matching(|e| matches!(e, SessionEvent::MixingStateChanged(None)))
        .await;
    assert!(matches!(mixing_end, SessionEvent::MixingStateChanged(None)));

    let active_speeds = h.driver.active_speeds();
    assert!(
        active_speeds.iter().any(|&s| s < 0.97),
        "expected ramped active-deck tempo speed < 0.97 during overlap, got {active_speeds:?}"
    );
    let both_deck_speeds = h.driver.speeds();
    assert!(
        both_deck_speeds.iter().all(|&s| (s - 1.0).abs() < 1e-6),
        "tempo ramp must not call set_speed on both decks during overlap; got {both_deck_speeds:?}"
    );
    assert_eq!(both_deck_speeds.last().copied(), Some(1.0));

    // Verify cancellation during overlap restores user's custom playback_speed and emits MixingStateChanged(None).
    h.send(SessionCommand::SetPlaybackSpeed(1.25)).await;
    h.send_mpv(MpvEvent::Duration(180.0)).await;
    h.send_mpv(MpvEvent::Position(160.0)).await;
    tokio::time::sleep(Duration::from_millis(100)).await;
    h.driver.clear_calls();

    h.send_mpv(MpvEvent::Position(177.2)).await;
    h.recv_matching(|e| matches!(e, SessionEvent::MixingStateChanged(Some(_))))
        .await;
    h.send(SessionCommand::SeekAbsolute(15.0)).await;
    h.recv_matching(|e| matches!(e, SessionEvent::MixingStateChanged(None)))
        .await;
    assert!(h.driver.calls().contains(&TestDriverCall::StopOutgoing));
    assert_eq!(h.driver.speeds().into_iter().next_back(), Some(1.25));

    h.shutdown().await;
}

#[tokio::test]
async fn automix_loopmix_engages_and_clears_outgoing_ab_loop() {
    let (_tmp, automix) = make_automix_service("session_automix_loopmix");

    // Outgoing 180s @ 120 BPM: clean 2-bar instrumental bridge at 140..144s, heavy vocals elsewhere,
    // short 2s natural tail (< target 8s overlap) so TransitionPlanner picks TransitionKind::LoopMix.
    let out_vocals = make_vocal_profile(0.85, &[(140..144, 0.05), (178..180, 0.05)]);
    let in_vocals = make_vocal_profile(0.05, &[(16..170, 0.85)]);

    automix
        .save_analysis(make_test_analysis("lm-1", 120.0, out_vocals, Some(178.0)))
        .await;
    automix
        .save_analysis(make_test_analysis("lm-2", 120.0, in_vocals, Some(170.0)))
        .await;

    let mut h = SessionHarness::spawn_dual_deck(
        fast_test_config().with_automix_service(automix),
        "https://example.com/loopmix.webm",
        "OPUS 256kbps",
    );
    h.start_automix_queue(
        8,
        vec![
            make_track_with_album("lm-1", "Album A", 180),
            make_track_with_album("lm-2", "Album B", 180),
        ],
        "lm-1",
        180.0,
    )
    .await;
    h.driver.clear_calls();

    // Enter lookahead and reach the LoopMix out_cue_secs (140s).
    h.send_mpv(MpvEvent::Position(136.0)).await;
    tokio::time::sleep(Duration::from_millis(120)).await;
    h.send_mpv(MpvEvent::Position(140.5)).await;

    let mixing_ev = h
        .recv_matching(|e| matches!(e, SessionEvent::MixingStateChanged(Some(_))))
        .await;
    if let SessionEvent::MixingStateChanged(Some(ms)) = mixing_ev {
        assert_eq!(ms.kind, "loop_mix");
        assert!(ms.loop_bars.is_some());
    } else {
        panic!("expected MixingStateChanged(Some) for LoopMix");
    }

    assert!(h.driver.calls().iter().any(|c| matches!(
        c,
        TestDriverCall::OutgoingAbLoop(Some(a), Some(b)) if *b > *a
    )));

    // Cancel via SeekAbsolute -> must clear A-B loop and stop outgoing.
    h.send(SessionCommand::SeekAbsolute(5.0)).await;
    h.recv_matching(|e| matches!(e, SessionEvent::MixingStateChanged(None)))
        .await;
    let calls = h.driver.calls();
    assert!(calls.contains(&TestDriverCall::OutgoingAbLoop(None, None)));
    assert!(calls.contains(&TestDriverCall::StopOutgoing));

    h.shutdown().await;
}

#[tokio::test]
async fn move_queue_item_preserves_current_index_with_duplicate_track_ids() {
    let mut h = SessionHarness::spawn_static("https://example.com/dup.webm", "OPUS 256kbps");

    // Queue: [dup (0), other (1), dup (2) <- current, tail (3)]
    h.send(SessionCommand::PlayQueue {
        tracks: vec![
            make_track_with_album("test-dup-1", "Album A", 180),
            make_track_with_album("test-other-1", "Album B", 180),
            make_track_with_album("test-dup-1", "Album A", 180),
            make_track_with_album("test-tail-1", "Album C", 180),
        ],
        start_index: 2,
        push_history: false,
    })
    .await;
    h.recv_matching(|e| matches!(e, SessionEvent::TrackTransition { index: 2, .. }))
        .await;

    // Move index 0 -> 3 (from < cur <= to): current must shift from 2 -> 1 (not snap to 0 or 3).
    h.send(SessionCommand::MoveQueueItem { from: 0, to: 3 })
        .await;
    match h
        .recv_matching(|e| matches!(e, SessionEvent::QueueChanged { .. }))
        .await
    {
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
    h.send(SessionCommand::MoveQueueItem { from: 3, to: 0 })
        .await;
    let ev = h
        .recv_matching(|e| matches!(e, SessionEvent::QueueChanged { .. }))
        .await;
    assert!(matches!(
        ev,
        SessionEvent::QueueChanged {
            current_index: Some(2),
            ..
        }
    ));

    // Move current index itself 2 -> 3 (cur == from): current must follow to 3.
    h.send(SessionCommand::MoveQueueItem { from: 2, to: 3 })
        .await;
    let ev = h
        .recv_matching(|e| matches!(e, SessionEvent::QueueChanged { .. }))
        .await;
    assert!(matches!(
        ev,
        SessionEvent::QueueChanged {
            current_index: Some(3),
            ..
        }
    ));

    h.shutdown().await;
}

#[tokio::test]
async fn update_and_clear_track_likes_sync_session_queue() {
    let mut h = SessionHarness::spawn_static("https://example.com/like.webm", "OPUS 256kbps");

    let mut t1 = make_track_with_album("test-track-1", "Album A", 180);
    t1.liked = true;
    let t2 = make_track_with_album("test-track-2", "Album B", 180);
    h.play_queue(vec![t1, t2]).await;
    h.recv_matching(|e| matches!(e, SessionEvent::QueueChanged { .. }))
        .await;

    h.send(SessionCommand::UpdateTrackLiked {
        track_id: "test-track-1".to_string(),
        liked: false,
    })
    .await;
    h.send(SessionCommand::UpdateTrackLiked {
        track_id: "test-track-2".to_string(),
        liked: true,
    })
    .await;
    // Trigger QueueChanged via MoveQueueItem to inspect session-owned queue state.
    h.send(SessionCommand::MoveQueueItem { from: 0, to: 1 })
        .await;
    match h
        .recv_matching(|e| matches!(e, SessionEvent::QueueChanged { .. }))
        .await
    {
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

    h.send(SessionCommand::ClearTrackLikes).await;
    h.send(SessionCommand::MoveQueueItem { from: 0, to: 1 })
        .await;
    match h
        .recv_matching(|e| matches!(e, SessionEvent::QueueChanged { .. }))
        .await
    {
        SessionEvent::QueueChanged { queue, .. } => {
            assert!(queue.iter().all(|t| !t.liked));
        }
        other => panic!("unexpected event: {other:?}"),
    }

    h.shutdown().await;
}

#[tokio::test]
async fn sleep_timer_fade_cancels_active_loopmix_dual_overlap_and_stops_outgoing() {
    let (_tmp, automix) = make_automix_service("session_sleep_timer_loopmix");

    let out_vocals = make_vocal_profile(0.85, &[(140..144, 0.05), (178..180, 0.05)]);
    let in_vocals = make_vocal_profile(0.05, &[(16..170, 0.85)]);
    automix
        .save_analysis(make_test_analysis("slm-1", 120.0, out_vocals, Some(178.0)))
        .await;
    automix
        .save_analysis(make_test_analysis("slm-2", 120.0, in_vocals, Some(170.0)))
        .await;

    let mut h = SessionHarness::spawn_dual_deck(
        fast_test_config().with_automix_service(automix),
        "https://example.com/loopmix-sleep.webm",
        "OPUS 256kbps",
    );
    h.start_automix_queue(
        8,
        vec![
            make_track_with_album("slm-1", "Album A", 180),
            make_track_with_album("slm-2", "Album B", 180),
        ],
        "slm-1",
        180.0,
    )
    .await;

    h.send_mpv(MpvEvent::Position(136.0)).await;
    tokio::time::sleep(Duration::from_millis(120)).await;
    h.send_mpv(MpvEvent::Position(140.5)).await;

    h.recv_matching(|e| matches!(e, SessionEvent::MixingStateChanged(Some(_))))
        .await;
    h.driver.clear_calls();

    // 1-second sleep timer enters fade immediately -> must cancel LoopMix overlap and stop outgoing deck.
    h.send(SessionCommand::SetSleepTimer(Some(1))).await;
    h.recv_matching(|e| matches!(e, SessionEvent::MixingStateChanged(None)))
        .await;
    h.wait_paused(true).await;

    let calls = h.driver.calls();
    assert!(calls.contains(&TestDriverCall::OutgoingAbLoop(None, None)));
    assert!(calls.contains(&TestDriverCall::StopOutgoing));
    assert!(calls.contains(&TestDriverCall::Paused(true)));

    h.shutdown().await;
}

#[tokio::test]
async fn non_finite_mpv_metrics_and_seeks_do_not_poison_playback() {
    let mut h = SessionHarness::spawn_static("https://example.com/audio.webm", "OPUS 256kbps");

    h.play_queue(vec![make_track("nan-guard-1", 180)]).await;
    h.wait_loaded("nan-guard-1").await;
    h.send_mpv(MpvEvent::PlaybackStarted).await;
    h.send_mpv(MpvEvent::Duration(180.0)).await;
    h.send_mpv(MpvEvent::Position(25.0)).await;
    tokio::time::sleep(Duration::from_millis(20)).await;

    h.driver.clear_calls();
    h.send_mpv(MpvEvent::Duration(f64::NAN)).await;
    h.send_mpv(MpvEvent::Duration(f64::INFINITY)).await;
    h.send_mpv(MpvEvent::Position(f64::NAN)).await;
    h.send_mpv(MpvEvent::Position(f64::NEG_INFINITY)).await;
    h.send(SessionCommand::SeekAbsolute(f64::NAN)).await;
    h.send(SessionCommand::SeekRelative(f64::INFINITY)).await;
    tokio::time::sleep(Duration::from_millis(30)).await;

    let progress = h.session.handle.progress();
    assert!(progress.position_secs.is_finite());
    assert!(progress.duration_secs.is_finite());
    assert!((progress.duration_secs - 180.0).abs() < 1e-6);
    assert!(progress.position_secs >= 25.0);
    assert!(!h
        .driver
        .calls()
        .iter()
        .any(|c| matches!(c, TestDriverCall::Seek(_))));

    h.shutdown().await;
}

#[tokio::test]
async fn restore_queue_remains_paused_and_resumes_at_saved_position_on_play() {
    let mut cfg = fast_test_config();
    cfg.initial_shuffle = true;
    cfg.initial_repeat = RepeatMode::All;
    let mut h = SessionHarness::spawn_with(
        cfg,
        Arc::new(RecordingDriver::default()),
        StaticSource::new("https://audio.example/restored.opus", "OPUS 160"),
        16,
    );

    let tracks = vec![
        make_track("rest-1", 180),
        make_track("rest-2", 240),
        make_track("rest-3", 210),
    ];
    h.send(SessionCommand::RestoreQueue {
        tracks,
        current_index: Some(1),
        history: vec![0],
        position_secs: 74.5,
        stream_badge: "OPUS 160".to_string(),
    })
    .await;

    h.recv_matching(|e| {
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
    assert!(!h
        .driver
        .calls()
        .iter()
        .any(|c| matches!(c, TestDriverCall::Load(_) | TestDriverCall::LoadAt(_, _))));
    let progress = h.session.handle.progress();
    assert!(progress.paused);
    assert!((progress.position_secs - 74.5).abs() < 1e-6);

    // Seeking while cold-restored updates the pending resume position.
    h.send(SessionCommand::SeekAbsolute(95.0)).await;
    h.recv_matching(
        |e| matches!(e, SessionEvent::Seeked { position_secs, .. } if (*position_secs - 95.0).abs() < 1e-6),
    )
    .await;

    let snap = h
        .session
        .handle
        .snapshot_persistence()
        .await
        .expect("restored session should snapshot cleanly");
    assert_eq!(snap.current_index, Some(1));
    assert_eq!(snap.history, vec![0]);
    assert!((snap.position_secs - 95.0).abs() < 1e-6);

    // Pressing play starts track 1 at 95.0s and advances cleanly to track 2 (rest-3).
    h.send(SessionCommand::SetPaused(false)).await;
    h.recv_matching(|e| {
        matches!(
            e,
            SessionEvent::StreamLoaded { track_id, resume_at, .. }
                if track_id == "rest-2" && (*resume_at - 95.0).abs() < 1e-6
        )
    })
    .await;
    h.send_mpv(MpvEvent::PlaybackStarted).await;
    tokio::time::sleep(Duration::from_millis(20)).await;
    assert!(h
        .driver
        .calls()
        .iter()
        .any(|c| matches!(c, TestDriverCall::LoadAt(u, pos) if u.contains("restored.opus") && (*pos - 95.0).abs() < 1e-6)));

    h.driver.clear_calls();
    h.send(SessionCommand::Next).await;
    h.recv_matching(|e| {
        matches!(
            e,
            SessionEvent::StreamLoaded { track_id, resume_at, .. }
                if track_id == "rest-3" && *resume_at < 0.05
        )
    })
    .await;
    h.send_mpv(MpvEvent::PlaybackStarted).await;
    tokio::time::sleep(Duration::from_millis(20)).await;
    let snap_next = h.session.handle.snapshot_persistence().await.unwrap();
    assert_eq!(snap_next.current_index, Some(2));
    assert_eq!(snap_next.history, vec![0, 1]);

    h.shutdown().await;
}

#[tokio::test]
async fn restore_position_is_cleared_if_user_skips_before_resuming() {
    let mut h = SessionHarness::spawn_static("https://audio.example/skip.opus", "OPUS");

    h.send(SessionCommand::RestoreQueue {
        tracks: vec![make_track("skip-1", 180), make_track("skip-2", 200)],
        current_index: Some(0),
        history: Vec::new(),
        position_secs: 60.0,
        stream_badge: "OPUS".to_string(),
    })
    .await;
    h.recv_matching(|e| matches!(e, SessionEvent::SessionRestored { .. }))
        .await;

    h.send(SessionCommand::Next).await;
    h.recv_matching(|e| {
        matches!(
            e,
            SessionEvent::StreamLoaded { track_id, resume_at, .. }
                if track_id == "skip-2" && *resume_at < 0.05
        )
    })
    .await;

    h.shutdown().await;
}

#[tokio::test]
async fn exclusive_mode_auto_bypasses_and_restores_dsp_and_pauses_on_dac_unplug() {
    use sonata_core::player::BitPerfectState;

    let mut h = SessionHarness::spawn_static("https://audio.example/hi-res.flac", "FLAC");
    let full_devices = vec![
        AudioOutputDevice::new("auto", "Auto"),
        AudioOutputDevice::new("alsa/hw:CARD=USB_DAC,DEV=0", "FiiO K7 USB DAC"),
    ];
    h.send_mpv(MpvEvent::AudioDevices(full_devices)).await;
    h.send(SessionCommand::SetAudioDevice(
        "alsa/hw:CARD=USB_DAC,DEV=0".to_string(),
    ))
    .await;
    h.send_mpv(MpvEvent::CurrentAo(Some("alsa".to_string())))
        .await;

    // Enable EQ, Normalization, Skip-Silence, and Speed != 1.0x
    let custom_eq = [3.0, 2.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 1.5, 2.0];
    h.send(SessionCommand::SetEqualizer {
        enabled: true,
        bands_db: custom_eq,
    })
    .await;
    h.send(SessionCommand::SetNormalizationMode(
        NormalizationMode::Dynamic,
    ))
    .await;
    h.send(SessionCommand::SetSkipSilence(true)).await;
    h.send(SessionCommand::SetPlaybackSpeed(1.25)).await;
    tokio::time::sleep(Duration::from_millis(25)).await;

    // Engage Exclusive Mode -> automatically bypasses all software DSP non-destructively
    h.driver.clear_calls();
    h.send(SessionCommand::SetAudioExclusive(true)).await;
    h.recv_matching(|e| {
        matches!(
            e,
            SessionEvent::AudioPipelineUpdated(p)
                if p.audio_exclusive && p.bit_perfect_state == BitPerfectState::Active
        )
    })
    .await;

    let bypass_calls = h.driver.calls();
    assert!(bypass_calls.contains(&TestDriverCall::Equalizer {
        enabled: false,
        bands_db: [0.0; crate::config::EQ_BAND_COUNT],
        preamp_db: 0.0,
    }));
    assert!(bypass_calls.contains(&TestDriverCall::NormalizationMode(NormalizationMode::Off)));
    assert!(bypass_calls.contains(&TestDriverCall::SkipSilence(false)));
    assert!(bypass_calls.contains(&TestDriverCall::Speed(1.0)));
    assert!(bypass_calls.contains(&TestDriverCall::AudioExclusive(true)));

    // Start playing on the external USB DAC, then unplug it -> playback pauses safely
    h.play_queue(vec![make_track("dac-1", 180)]).await;
    h.wait_any_loaded().await;
    h.send_mpv(MpvEvent::PlaybackStarted).await;
    tokio::time::sleep(Duration::from_millis(20)).await;

    h.driver.clear_calls();
    h.send_mpv(MpvEvent::AudioDevices(vec![AudioOutputDevice::new(
        "auto", "Auto",
    )]))
    .await;
    h.recv_matching(|e| matches!(e, SessionEvent::PausedChanged { paused: true, .. }))
        .await;
    assert!(h.driver.calls().contains(&TestDriverCall::Paused(true)));

    // Disable Exclusive Mode -> saved EQ, Normalization, Skip-Silence, and Speed are restored
    h.driver.clear_calls();
    h.send(SessionCommand::SetAudioExclusive(false)).await;
    tokio::time::sleep(Duration::from_millis(25)).await;
    let restore_calls = h.driver.calls();
    assert!(restore_calls.contains(&TestDriverCall::Equalizer {
        enabled: true,
        bands_db: custom_eq,
        preamp_db: 0.0,
    }));
    assert!(restore_calls.contains(&TestDriverCall::NormalizationMode(
        NormalizationMode::Dynamic
    )));
    assert!(restore_calls.contains(&TestDriverCall::SkipSilence(true)));
    assert!(restore_calls.contains(&TestDriverCall::Speed(1.25)));

    h.shutdown().await;
}
