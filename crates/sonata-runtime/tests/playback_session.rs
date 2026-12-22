//! Deterministic state-machine tests for the shared Linux [`PlaybackSession`].
//!
//! 1. **Doubles**: In-memory `FakeAudioDriver`, `FakeStreamSource`, and `TestHarness` capture
//!    every driver call and let tests gate or fail stream resolution, recovery, upgrades, and
//!    precaches without spawning `mpv`.
//! 2. **Coverage**: Exercises all 10 required session invariants: stale generation rejection,
//!    normal/repeat-one/repeat-all end transitions, previous-history behavior, seek clamping,
//!    recovery retry budget, upgrade swap and fallback, precache lifecycle, bounded shutdown,
//!    simultaneous mpv end/error signals, and idle `pause=false` suppression.

use sonata_core::player::{PlaybackGeneration, RepeatMode};
use sonata_core::providers::hifi::ResolvedStream;
use sonata_core::providers::{ProviderSource, Track};
use sonata_runtime::player::{
    MpvEvent, PlaybackAudioDriver, PlaybackSession, PlaybackSessionConfig, PlaybackStreamSource,
    PrecacheNotice, SessionCommand, SessionEvent, SessionPolicy, ShutdownReport,
};
use std::collections::{HashMap, VecDeque};
use std::future::Future;
use std::pin::Pin;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;
use tokio::sync::{mpsc, oneshot, Notify};

fn track(id: &str, duration_secs: u64) -> Track {
    Track {
        id: id.to_string(),
        title: format!("Title {id}"),
        artist: "Artist".to_string(),
        album: "Album".to_string(),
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

fn stream(url: &str, badge: &str) -> ResolvedStream {
    ResolvedStream {
        url: url.to_string(),
        badge: badge.to_string(),
        headers: Vec::new(),
    }
}

#[derive(Debug, Clone, PartialEq)]
enum DriverOp {
    Load(String),
    LoadAt(String, f64),
    Stop,
    SetPaused(bool),
    SeekAbsolute(f64),
    SetVolume(u8),
    Shutdown,
}

#[derive(Default)]
struct FakeAudioDriver {
    ops: Mutex<Vec<DriverOp>>,
    shutdown_called: AtomicBool,
}

impl FakeAudioDriver {
    fn record(&self, op: DriverOp) {
        self.ops.lock().expect("driver lock").push(op);
    }

    fn snapshot(&self) -> Vec<DriverOp> {
        self.ops.lock().expect("driver lock").clone()
    }

    fn clear(&self) {
        self.ops.lock().expect("driver lock").clear();
    }
}

impl PlaybackAudioDriver for FakeAudioDriver {
    fn load_stream(&self, stream: &ResolvedStream) {
        self.record(DriverOp::Load(stream.url.clone()));
    }

    fn load_stream_at(&self, stream: &ResolvedStream, start_secs: f64) {
        self.record(DriverOp::LoadAt(stream.url.clone(), start_secs));
    }

    fn stop(&self) {
        self.record(DriverOp::Stop);
    }

    fn set_paused(&self, paused: bool) {
        self.record(DriverOp::SetPaused(paused));
    }

    fn seek_absolute(&self, secs: f64) {
        self.record(DriverOp::SeekAbsolute(secs));
    }

    fn set_volume(&self, volume: u8) {
        self.record(DriverOp::SetVolume(volume));
    }

    fn shutdown(&self) -> Pin<Box<dyn Future<Output = ()> + Send + '_>> {
        self.shutdown_called.store(true, Ordering::SeqCst);
        self.record(DriverOp::Shutdown);
        Box::pin(async {})
    }
}

type FastResult = Result<ResolvedStream, String>;

struct DropCounter {
    count: Arc<AtomicUsize>,
    notify: Arc<Notify>,
}

impl Drop for DropCounter {
    fn drop(&mut self) {
        self.count.fetch_add(1, Ordering::SeqCst);
        self.notify.notify_waiters();
    }
}

#[derive(Default)]
struct FakeStreamSource {
    fast_gates: Mutex<HashMap<String, oneshot::Receiver<FastResult>>>,
    fast_results: Mutex<HashMap<String, VecDeque<FastResult>>>,
    recovery_results: Mutex<HashMap<String, VecDeque<FastResult>>>,
    upgrade_gates: Mutex<HashMap<String, oneshot::Receiver<Option<ResolvedStream>>>>,
    upgrade_results: Mutex<HashMap<String, VecDeque<Option<ResolvedStream>>>>,
    precache_gates: Mutex<HashMap<String, oneshot::Receiver<Option<ResolvedStream>>>>,
    precache_results: Mutex<HashMap<String, VecDeque<Option<ResolvedStream>>>>,
    recovery_calls: AtomicUsize,
    precache_calls: AtomicUsize,
    dropped_tasks: Arc<AtomicUsize>,
    drop_notify: Arc<Notify>,
}

impl FakeStreamSource {
    fn insert_gate<T>(
        gates: &Mutex<HashMap<String, oneshot::Receiver<T>>>,
        id: &str,
    ) -> oneshot::Sender<T> {
        let (tx, rx) = oneshot::channel();
        gates.lock().expect("gate lock").insert(id.to_string(), rx);
        tx
    }

    fn take_scripted<T>(results: &Mutex<HashMap<String, VecDeque<T>>>, id: &str) -> Option<T> {
        results
            .lock()
            .expect("results lock")
            .get_mut(id)
            .and_then(VecDeque::pop_front)
    }

    fn take_gate<T>(
        gates: &Mutex<HashMap<String, oneshot::Receiver<T>>>,
        id: &str,
    ) -> Option<oneshot::Receiver<T>> {
        gates.lock().expect("gate lock").remove(id)
    }

    fn drop_guard(&self) -> DropCounter {
        DropCounter {
            count: Arc::clone(&self.dropped_tasks),
            notify: Arc::clone(&self.drop_notify),
        }
    }

    fn gate_fast(&self, id: &str) -> oneshot::Sender<FastResult> {
        Self::insert_gate(&self.fast_gates, id)
    }

    fn set_recovery(&self, id: &str, res: FastResult) {
        self.recovery_results
            .lock()
            .expect("recovery lock")
            .entry(id.to_string())
            .or_default()
            .push_back(res);
    }

    fn gate_upgrade(&self, id: &str) -> oneshot::Sender<Option<ResolvedStream>> {
        Self::insert_gate(&self.upgrade_gates, id)
    }

    fn gate_precache(&self, id: &str) -> oneshot::Sender<Option<ResolvedStream>> {
        Self::insert_gate(&self.precache_gates, id)
    }
}

impl PlaybackStreamSource for FakeStreamSource {
    fn resolve_fast(&self, track: Track) -> Pin<Box<dyn Future<Output = FastResult> + Send>> {
        let gate = Self::take_gate(&self.fast_gates, &track.id);
        let scripted = Self::take_scripted(&self.fast_results, &track.id);
        let drop_guard = self.drop_guard();
        Box::pin(async move {
            let _guard = drop_guard;
            if let Some(rx) = gate {
                rx.await.unwrap_or_else(|_| Err("gate dropped".to_string()))
            } else if let Some(res) = scripted {
                res
            } else {
                Ok(stream(
                    &format!("https://stream.test/{}/base", track.id),
                    "AAC 128kbps",
                ))
            }
        })
    }

    fn resolve_recovery(&self, track: Track) -> Pin<Box<dyn Future<Output = FastResult> + Send>> {
        self.recovery_calls.fetch_add(1, Ordering::SeqCst);
        let scripted = Self::take_scripted(&self.recovery_results, &track.id);
        Box::pin(async move {
            scripted.unwrap_or_else(|| {
                Ok(stream(
                    &format!("https://stream.test/{}/recovered", track.id),
                    "AAC 128kbps",
                ))
            })
        })
    }

    fn resolve_hifi_upgrade(
        &self,
        track: Track,
        _current: ResolvedStream,
        _allow_hifi: bool,
    ) -> Pin<Box<dyn Future<Output = Option<ResolvedStream>> + Send>> {
        let gate = Self::take_gate(&self.upgrade_gates, &track.id);
        let scripted = Self::take_scripted(&self.upgrade_results, &track.id);
        Box::pin(async move {
            if let Some(rx) = gate {
                rx.await.ok().flatten()
            } else {
                scripted.flatten()
            }
        })
    }

    fn precache_hifi_audio(
        &self,
        track: Track,
        _allow_hifi: bool,
    ) -> Pin<Box<dyn Future<Output = Option<ResolvedStream>> + Send>> {
        self.precache_calls.fetch_add(1, Ordering::SeqCst);
        let gate = Self::take_gate(&self.precache_gates, &track.id);
        let scripted = Self::take_scripted(&self.precache_results, &track.id);
        let drop_guard = self.drop_guard();
        Box::pin(async move {
            let _guard = drop_guard;
            if let Some(rx) = gate {
                rx.await.ok().flatten()
            } else {
                scripted.flatten()
            }
        })
    }
}

fn test_config() -> PlaybackSessionConfig {
    PlaybackSessionConfig {
        client_name: "test",
        initial_volume: 80,
        initial_muted: false,
        initial_shuffle: false,
        initial_repeat: RepeatMode::Off,
        initial_gapless: true,
        initial_crossfade_secs: 0,
        initial_automix_enabled: false,
        initial_clap_enabled: true,
        initial_discovery_enabled: true,
        initial_hf_auto_update_models: true,
        automix_service: None,
        initial_eq_enabled: false,
        initial_eq_bands_db: [0.0; 10],
        initial_eq_preamp_db: 0.0,
        initial_normalization_mode: sonata_runtime::config::NormalizationMode::Off,
        initial_audio_device: sonata_runtime::config::DEFAULT_AUDIO_DEVICE.to_string(),
        initial_audio_exclusive: false,
        policy: SessionPolicy {
            hifi_substitution: true,
            jiosaavn_enabled: false,
            cache_enabled: true,
        },
        stale_error_grace: Duration::ZERO,
        shutdown_timeout: Duration::from_millis(250),
        tick_interval: Duration::from_millis(20),
        position_steering: false,
    }
}

struct TestHarness {
    driver: Arc<FakeAudioDriver>,
    source: Arc<FakeStreamSource>,
    mpv_tx: mpsc::Sender<MpvEvent>,
    session: PlaybackSession,
}

impl TestHarness {
    fn spawn() -> Self {
        Self::spawn_with(test_config(), Arc::new(FakeStreamSource::default()))
    }

    fn spawn_with_config(cfg: PlaybackSessionConfig) -> Self {
        Self::spawn_with(cfg, Arc::new(FakeStreamSource::default()))
    }

    fn spawn_with(cfg: PlaybackSessionConfig, source: Arc<FakeStreamSource>) -> Self {
        let driver = Arc::new(FakeAudioDriver::default());
        let (mpv_tx, mpv_rx) = mpsc::channel(32);
        let session = PlaybackSession::spawn(
            cfg,
            Arc::clone(&driver) as Arc<dyn PlaybackAudioDriver>,
            Arc::clone(&source) as Arc<dyn PlaybackStreamSource>,
            mpv_rx,
        );
        Self {
            driver,
            source,
            mpv_tx,
            session,
        }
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

    async fn recv_until<F>(&mut self, mut predicate: F) -> SessionEvent
    where
        F: FnMut(&SessionEvent) -> bool,
    {
        tokio::time::timeout(Duration::from_secs(2), async {
            while let Some(ev) = self.session.events.recv().await {
                if predicate(&ev) {
                    return ev;
                }
            }
            panic!("event stream closed before expected event arrived");
        })
        .await
        .expect("timed out waiting for expected SessionEvent")
    }

    async fn wait_loaded(&mut self, expected_id: &str) -> PlaybackGeneration {
        match self
            .recv_until(
                |e| matches!(e, SessionEvent::StreamLoaded { track_id, .. } if track_id == expected_id),
            )
            .await
        {
            SessionEvent::StreamLoaded { generation, .. } => generation,
            _ => unreachable!(),
        }
    }

    async fn wait_transition(
        &mut self,
        expected_index: usize,
        expected_id: &str,
    ) -> PlaybackGeneration {
        match self
            .recv_until(|e| {
                matches!(
                    e,
                    SessionEvent::TrackTransition { index, track, .. }
                        if *index == expected_index && track.id == expected_id
                )
            })
            .await
        {
            SessionEvent::TrackTransition { generation, .. } => generation,
            _ => unreachable!(),
        }
    }

    async fn start_playback(&mut self) -> PlaybackGeneration {
        self.send_mpv(MpvEvent::PlaybackStarted).await;
        match self
            .recv_until(|e| matches!(e, SessionEvent::PlaybackStarted { .. }))
            .await
        {
            SessionEvent::PlaybackStarted { generation, .. } => generation,
            _ => unreachable!(),
        }
    }

    async fn start_track_playing(
        &mut self,
        tracks: Vec<Track>,
        expected_id: &str,
    ) -> PlaybackGeneration {
        self.play_queue(tracks).await;
        self.wait_loaded(expected_id).await;
        self.start_playback().await
    }

    async fn finish_track_at(&self, pos_secs: f64) {
        self.send_mpv(MpvEvent::Position(pos_secs)).await;
        self.send_mpv(MpvEvent::TrackEnded).await;
    }

    async fn wait_precache(&mut self, expected_id: &str, expected_notice: PrecacheNotice) {
        self.recv_until(|e| {
            matches!(
                e,
                SessionEvent::PrecacheUpdated {
                    next_track_id,
                    notice,
                    ..
                } if next_track_id == expected_id && *notice == expected_notice
            )
        })
        .await;
    }

    async fn wait_seeked(&mut self) -> f64 {
        match self
            .recv_until(|e| matches!(e, SessionEvent::Seeked { .. }))
            .await
        {
            SessionEvent::Seeked { position_secs, .. } => position_secs,
            _ => unreachable!(),
        }
    }

    async fn drain_events(&mut self) -> Vec<SessionEvent> {
        tokio::time::sleep(Duration::from_millis(35)).await;
        let mut out = Vec::new();
        while let Ok(ev) = self.session.events.try_recv() {
            out.push(ev);
        }
        out
    }

    async fn shutdown(self) -> ShutdownReport {
        self.session.handle.shutdown().await
    }
}

#[tokio::test]
async fn stale_generation_rejection() {
    let source = Arc::new(FakeStreamSource::default());
    let gate_a = source.gate_fast("a");
    let mut h = TestHarness::spawn_with(test_config(), source);

    h.play_queue(vec![track("a", 180), track("b", 200)]).await;
    let gen_a = h.wait_transition(0, "a").await;

    // Request track B before A finishes resolving.
    h.send(SessionCommand::PlayIndex {
        index: 1,
        push_history: true,
    })
    .await;
    let gen_b = h.wait_loaded("b").await;
    assert!(gen_b > gen_a);

    // Late resolution of A cannot overwrite B.
    let _ = gate_a.send(Ok(stream("https://stream.test/a/late", "AAC 128kbps")));
    let trailing = h.drain_events().await;
    assert!(
        !trailing
            .iter()
            .any(|e| matches!(e, SessionEvent::StreamLoaded { track_id, .. } if track_id == "a")),
        "stale A stream must be rejected"
    );
    assert!(
        !h.driver.snapshot().iter().any(
            |op| matches!(op, DriverOp::Load(u) | DriverOp::LoadAt(u, _) if u.contains("/a/"))
        ),
        "audio driver must never load stale A"
    );

    // Same-track replay rejects stale upgrade from earlier generation.
    let upgrade_gate = h.source.gate_upgrade("b");
    h.send_mpv(MpvEvent::PlaybackStarted).await;
    h.recv_until(
        |e| matches!(e, SessionEvent::UpgradeStarted { generation, .. } if *generation == gen_b),
    )
    .await;

    // Replay B (same track ID, new generation).
    h.send(SessionCommand::PlayIndex {
        index: 1,
        push_history: false,
    })
    .await;
    let loaded_b2 = h
        .recv_until(|e| {
            matches!(e, SessionEvent::StreamLoaded { generation, track_id, .. } if track_id == "b" && *generation > gen_b)
        })
        .await;
    let gen_b2 = match loaded_b2 {
        SessionEvent::StreamLoaded { generation, .. } => generation,
        _ => unreachable!(),
    };
    assert!(gen_b2 > gen_b);

    let _ = upgrade_gate.send(Some(stream(
        "https://stream.test/b/old_hifi",
        "OPUS 274kbps",
    )));
    let after_replay = h.drain_events().await;
    assert!(!after_replay
        .iter()
        .any(|e| matches!(e, SessionEvent::StreamUpgraded { stream, .. } if stream.url.contains("old_hifi"))));

    h.shutdown().await;
}

#[tokio::test]
async fn normal_and_repeat_one_end_transitions() {
    let mut h = TestHarness::spawn();

    h.play_queue(vec![track("a", 100), track("b", 120)]).await;
    h.wait_loaded("a").await;

    // Repeat One: natural end replays A on a newer generation.
    h.send(SessionCommand::SetRepeat(RepeatMode::One)).await;
    let gen1 = h.start_playback().await;
    h.finish_track_at(99.0).await;

    let replayed = h
        .recv_until(|e| {
            matches!(e, SessionEvent::TrackTransition { generation, index: 0, track, .. } if track.id == "a" && *generation > gen1)
        })
        .await;
    assert!(matches!(
        replayed,
        SessionEvent::TrackTransition { index: 0, .. }
    ));
    h.wait_loaded("a").await;

    // Repeat Off: A ends -> advances to B; B ends -> QueueFinished.
    h.send(SessionCommand::SetRepeat(RepeatMode::Off)).await;
    h.start_playback().await;
    h.finish_track_at(98.5).await;

    h.wait_transition(1, "b").await;
    h.wait_loaded("b").await;

    h.start_playback().await;
    h.finish_track_at(119.0).await;

    let ended = h
        .recv_until(|e| {
            matches!(e, SessionEvent::TrackEnded { track_id, advancing: false, .. } if track_id == "b")
        })
        .await;
    assert!(matches!(
        ended,
        SessionEvent::TrackEnded {
            advancing: false,
            ..
        }
    ));
    h.recv_until(|e| matches!(e, SessionEvent::QueueFinished { .. }))
        .await;
    assert!(h.session.handle.progress().paused);

    h.shutdown().await;
}

#[tokio::test]
async fn repeat_all_loops_playlist_without_queue_finished() {
    let mut h = TestHarness::spawn();

    h.send(SessionCommand::SetRepeat(RepeatMode::All)).await;
    h.start_track_playing(vec![track("a", 100), track("b", 120)], "a")
        .await;
    h.finish_track_at(99.0).await;

    h.wait_transition(1, "b").await;
    h.wait_loaded("b").await;

    h.start_playback().await;
    h.finish_track_at(119.0).await;

    h.wait_transition(0, "a").await;

    h.shutdown().await;
}

#[tokio::test]
async fn previous_history_behavior() {
    let mut h = TestHarness::spawn();

    h.play_queue(vec![track("a", 180), track("b", 180), track("c", 180)])
        .await;
    h.wait_loaded("a").await;

    // A -> Next -> B (history: [0]) -> PlayIndex(2, push_history: true) -> C (history: [0, 1])
    h.send(SessionCommand::Next).await;
    h.wait_loaded("b").await;

    h.send(SessionCommand::PlayIndex {
        index: 2,
        push_history: true,
    })
    .await;
    h.wait_loaded("c").await;
    h.start_playback().await;
    h.send_mpv(MpvEvent::Position(12.0)).await;
    tokio::time::sleep(Duration::from_millis(15)).await;

    // Desktop-style previous after 4s restarts C to 0s without popping history.
    h.send(SessionCommand::Previous {
        restart_if_after_secs: Some(4.0),
    })
    .await;
    assert_eq!(h.wait_seeked().await, 0.0);

    // Now at 0s: Previous pops B from history.
    h.send(SessionCommand::Previous {
        restart_if_after_secs: Some(4.0),
    })
    .await;
    h.wait_transition(1, "b").await;

    // TUI-style previous (no threshold) pops A from history.
    h.send(SessionCommand::Previous {
        restart_if_after_secs: None,
    })
    .await;
    h.wait_transition(0, "a").await;

    h.shutdown().await;
}

#[tokio::test]
async fn seek_clamping() {
    let mut h = TestHarness::spawn();

    h.start_track_playing(vec![track("a", 180)], "a").await;
    h.driver.clear();

    h.send(SessionCommand::SeekAbsolute(999.0)).await;
    assert!((h.wait_seeked().await - 180.0).abs() < 1e-6);

    h.send(SessionCommand::SeekAbsolute(-40.0)).await;
    assert_eq!(h.wait_seeked().await, 0.0);

    h.send(SessionCommand::SeekRelative(-10.0)).await;
    assert_eq!(h.wait_seeked().await, 0.0);

    h.send(SessionCommand::SeekAbsolute(175.0)).await;
    h.wait_seeked().await;

    h.send(SessionCommand::SeekRelative(25.0)).await;
    assert!((h.wait_seeked().await - 180.0).abs() < 1e-6);

    let seeks: Vec<f64> = h
        .driver
        .snapshot()
        .into_iter()
        .filter_map(|op| match op {
            DriverOp::SeekAbsolute(s) => Some(s),
            _ => None,
        })
        .collect();
    assert_eq!(seeks, vec![180.0, 0.0, 0.0, 175.0, 180.0]);

    h.shutdown().await;
}

#[tokio::test]
async fn recovery_retry_budget() {
    let source = Arc::new(FakeStreamSource::default());
    source.set_recovery(
        "a",
        Ok(stream("https://stream.test/a/retry1", "AAC 128kbps")),
    );
    source.set_recovery(
        "a",
        Ok(stream("https://stream.test/a/retry2", "AAC 128kbps")),
    );
    let mut h = TestHarness::spawn_with(test_config(), source);

    h.start_track_playing(vec![track("a", 180)], "a").await;
    h.send_mpv(MpvEvent::Position(42.0)).await;
    tokio::time::sleep(Duration::from_millis(15)).await;

    // 1st error on gen 1: consumes recovery budget and resumes at ~42s.
    h.send_mpv(MpvEvent::PlaybackError {
        error: "403 Forbidden".to_string(),
        file: Some("https://stream.test/a/base".to_string()),
    })
    .await;
    h.recv_until(|e| matches!(e, SessionEvent::RecoveryStarted { .. }))
        .await;
    let recovered = h
        .recv_until(|e| matches!(e, SessionEvent::StreamLoaded { is_retry: true, .. }))
        .await;
    match recovered {
        SessionEvent::StreamLoaded { resume_at, .. } => {
            assert!((42.0..43.0).contains(&resume_at))
        }
        _ => unreachable!(),
    }
    assert_eq!(h.source.recovery_calls.load(Ordering::SeqCst), 1);

    // 2nd error on same gen 1: budget exhausted, emits PlaybackError without calling recovery again.
    h.start_playback().await;
    h.send_mpv(MpvEvent::PlaybackError {
        error: "403 again".to_string(),
        file: Some("https://stream.test/a/retry1".to_string()),
    })
    .await;
    h.recv_until(
        |e| matches!(e, SessionEvent::PlaybackError { error, .. } if error == "403 again"),
    )
    .await;
    assert_eq!(h.source.recovery_calls.load(Ordering::SeqCst), 1);

    // Replay A -> fresh generation -> fresh recovery budget.
    h.send(SessionCommand::PlayIndex {
        index: 0,
        push_history: false,
    })
    .await;
    h.recv_until(|e| {
        matches!(
            e,
            SessionEvent::StreamLoaded {
                is_retry: false,
                ..
            }
        )
    })
    .await;
    h.start_playback().await;
    h.send_mpv(MpvEvent::PlaybackError {
        error: "network reset".to_string(),
        file: Some("https://stream.test/a/base".to_string()),
    })
    .await;
    h.recv_until(|e| matches!(e, SessionEvent::StreamLoaded { is_retry: true, .. }))
        .await;
    assert_eq!(h.source.recovery_calls.load(Ordering::SeqCst), 2);

    h.shutdown().await;
}

#[tokio::test]
async fn upgrade_swap_and_fallback() {
    let source = Arc::new(FakeStreamSource::default());
    let upgrade_gate = source.gate_upgrade("a");
    let mut h = TestHarness::spawn_with(test_config(), source);

    h.play_queue(vec![track("a", 180)]).await;
    h.wait_loaded("a").await;
    h.send_mpv(MpvEvent::PlaybackStarted).await;
    h.recv_until(|e| matches!(e, SessionEvent::UpgradeStarted { .. }))
        .await;
    h.send_mpv(MpvEvent::Position(30.0)).await;
    tokio::time::sleep(Duration::from_millis(15)).await;

    // Pause before upgrade completes: upgrade must preserve paused=true.
    h.send(SessionCommand::SetPaused(true)).await;
    h.recv_until(|e| matches!(e, SessionEvent::PausedChanged { paused: true, .. }))
        .await;
    h.driver.clear();

    upgrade_gate
        .send(Some(stream(
            "https://stream.test/a/hifi",
            "OPUS 274kbps · Extreme",
        )))
        .unwrap();
    match h
        .recv_until(|e| matches!(e, SessionEvent::StreamUpgraded { .. }))
        .await
    {
        SessionEvent::StreamUpgraded {
            stream, resume_at, ..
        } => {
            assert_eq!(stream.url, "https://stream.test/a/hifi");
            assert!((resume_at - 30.0).abs() < 0.5);
        }
        _ => unreachable!(),
    }
    let ops = h.driver.snapshot();
    assert!(ops
        .iter()
        .any(|op| matches!(op, DriverOp::LoadAt(u, _) if u == "https://stream.test/a/hifi")));
    assert_eq!(ops.last(), Some(&DriverOp::SetPaused(true)));

    // Upgraded stream errors -> restores original base stream without consuming recovery budget.
    h.driver.clear();
    h.send_mpv(MpvEvent::PlaybackError {
        error: "codec error".to_string(),
        file: Some("https://stream.test/a/hifi".to_string()),
    })
    .await;
    match h
        .recv_until(|e| matches!(e, SessionEvent::UpgradeFallback { .. }))
        .await
    {
        SessionEvent::UpgradeFallback { stream, .. } => {
            assert_eq!(stream.url, "https://stream.test/a/base");
        }
        _ => unreachable!(),
    }
    assert!(h
        .driver
        .snapshot()
        .iter()
        .any(|op| matches!(op, DriverOp::LoadAt(u, _) if u == "https://stream.test/a/base")));
    assert_eq!(h.source.recovery_calls.load(Ordering::SeqCst), 0);

    h.shutdown().await;
}

#[tokio::test]
async fn precache_schedule_cancellation_adoption_and_failed_result() {
    let source = Arc::new(FakeStreamSource::default());
    let gate_b = source.gate_precache("b");
    let gate_c = source.gate_precache("c");
    let gate_d = source.gate_precache("d");
    let mut h = TestHarness::spawn_with(test_config(), source);

    h.start_track_playing(vec![track("a", 100), track("b", 100), track("d", 100)], "a")
        .await;

    // Outside 10s lead window -> no precache.
    h.send_mpv(MpvEvent::Position(85.0)).await;
    let quiet = h.drain_events().await;
    assert!(!quiet
        .iter()
        .any(|e| matches!(e, SessionEvent::PrecacheUpdated { .. })));

    // Inside 10s lead window -> schedules B.
    h.send_mpv(MpvEvent::Position(92.0)).await;
    h.wait_precache("b", PrecacheNotice::Scheduled).await;

    // Insert C next -> cancels B and schedules C!
    h.send(SessionCommand::PlayTrackNext(track("c", 100))).await;
    h.wait_precache("b", PrecacheNotice::Cancelled).await;
    h.wait_precache("c", PrecacheNotice::Scheduled).await;
    drop(gate_b);

    // Track A ends while C's precache is still pending -> C starts fast and adopts pending precache.
    h.finish_track_at(99.0).await;
    h.wait_loaded("c").await;
    h.send_mpv(MpvEvent::PlaybackStarted).await;
    h.recv_until(|e| matches!(e, SessionEvent::PlaybackStarted { track, .. } if track.id == "c"))
        .await;

    // Now finish C's adopted precache with a Hi-Fi stream -> adopted & upgraded!
    gate_c
        .send(Some(stream("/cache/c.opus", "OPUS 274kbps · Cached")))
        .unwrap();
    h.wait_precache("c", PrecacheNotice::Adopted).await;
    h.recv_until(|e| {
        matches!(e, SessionEvent::StreamUpgraded { track_id, stream, .. } if track_id == "c" && stream.url == "/cache/c.opus")
    })
    .await;

    // Now test adopted precache returning None (failed result): queue is [a, c, b, d], remove b so next is d.
    h.send(SessionCommand::RemoveFromQueue(2)).await;
    h.recv_until(|e| matches!(e, SessionEvent::QueueChanged { .. }))
        .await;
    h.send_mpv(MpvEvent::Position(92.0)).await;
    h.wait_precache("d", PrecacheNotice::Scheduled).await;
    h.finish_track_at(99.0).await;
    h.wait_loaded("d").await;
    h.send_mpv(MpvEvent::PlaybackStarted).await;
    h.recv_until(|e| matches!(e, SessionEvent::PlaybackStarted { track, .. } if track.id == "d"))
        .await;
    gate_d.send(None).unwrap();
    h.wait_precache("d", PrecacheNotice::Failed).await;
    assert!(!h.session.handle.progress().paused);

    h.shutdown().await;
}

#[tokio::test]
async fn shutdown_cancellation_and_bounded_join() {
    let source = Arc::new(FakeStreamSource::default());
    let _hung_fast = source.gate_fast("a");
    let mut h = TestHarness::spawn_with(test_config(), source);
    let driver = Arc::clone(&h.driver);
    let source_ref = Arc::clone(&h.source);

    h.play_queue(vec![track("a", 180)]).await;
    h.recv_until(|e| matches!(e, SessionEvent::TrackTransition { .. }))
        .await;
    tokio::time::sleep(Duration::from_millis(15)).await;

    let started = std::time::Instant::now();
    let report = h.shutdown().await;
    assert!(report.tasks_joined_cleanly);
    assert!(started.elapsed() < Duration::from_millis(250));
    assert!(driver.shutdown_called.load(Ordering::SeqCst));
    assert!(source_ref.dropped_tasks.load(Ordering::SeqCst) >= 1);
}

#[tokio::test]
async fn event_ordering_under_simultaneous_mpv_end_and_error_signals() {
    // Case A: Natural TrackEnded immediately followed by trailing PlaybackError -> advances cleanly.
    {
        let mut h = TestHarness::spawn();
        h.start_track_playing(vec![track("a", 100), track("b", 100)], "a")
            .await;
        h.send_mpv(MpvEvent::Position(99.0)).await;
        tokio::time::sleep(Duration::from_millis(10)).await;

        // Enqueue both TrackEnded and PlaybackError back-to-back.
        h.send_mpv(MpvEvent::TrackEnded).await;
        h.send_mpv(MpvEvent::PlaybackError {
            error: "trailing eof error".to_string(),
            file: Some("https://stream.test/a/base".to_string()),
        })
        .await;

        h.wait_loaded("b").await;
        assert_eq!(h.source.recovery_calls.load(Ordering::SeqCst), 0);
        h.shutdown().await;
    }

    // Case B: Active PlaybackError immediately followed by TrackEnded -> recovers cleanly, no QueueFinished.
    {
        let mut h = TestHarness::spawn();
        h.start_track_playing(vec![track("a", 100)], "a").await;
        h.send_mpv(MpvEvent::Position(99.0)).await;
        tokio::time::sleep(Duration::from_millis(10)).await;

        h.send_mpv(MpvEvent::PlaybackError {
            error: "connection reset".to_string(),
            file: Some("https://stream.test/a/base".to_string()),
        })
        .await;
        h.send_mpv(MpvEvent::TrackEnded).await;

        h.recv_until(|e| matches!(e, SessionEvent::StreamLoaded { is_retry: true, .. }))
            .await;
        let rest = h.drain_events().await;
        assert!(!rest
            .iter()
            .any(|e| matches!(e, SessionEvent::QueueFinished { .. })));
        assert_eq!(h.source.recovery_calls.load(Ordering::SeqCst), 1);
        h.shutdown().await;
    }

    // Case C: Premature EOF followed immediately by duplicate PlaybackError -> single recovery only.
    {
        let mut h = TestHarness::spawn();
        h.start_track_playing(vec![track("a", 180)], "a").await;
        h.send_mpv(MpvEvent::Position(25.0)).await;
        tokio::time::sleep(Duration::from_millis(10)).await;

        h.send_mpv(MpvEvent::TrackEnded).await;
        h.send_mpv(MpvEvent::PlaybackError {
            error: "duplicate network error".to_string(),
            file: Some("https://stream.test/a/base".to_string()),
        })
        .await;

        h.recv_until(|e| matches!(e, SessionEvent::StreamLoaded { is_retry: true, .. }))
            .await;
        assert_eq!(h.source.recovery_calls.load(Ordering::SeqCst), 1);
        h.shutdown().await;
    }

    // Case D: Stale TrackEnded inside stale_error_grace window is ignored.
    {
        let mut cfg = test_config();
        cfg.stale_error_grace = Duration::from_secs(5);
        let mut h = TestHarness::spawn_with_config(cfg);
        h.start_track_playing(vec![track("a", 100)], "a").await;
        h.finish_track_at(99.0).await;

        let rest = h.drain_events().await;
        assert!(!rest.iter().any(|e| matches!(
            e,
            SessionEvent::TrackEnded { .. } | SessionEvent::QueueFinished { .. }
        )));
        h.shutdown().await;
    }
}

/// 10. Idle `mpv --idle=yes` reporting `pause=false` must not flip an idle session to playing.
#[tokio::test]
async fn idle_mpv_unpaused_event_does_not_mark_session_playing() {
    let mut h = TestHarness::spawn();

    // Simulate mpv's initial `observe_property("pause")` report while idle.
    h.send_mpv(MpvEvent::Paused(false)).await;
    let drained = h.drain_events().await;

    assert!(
        !drained
            .iter()
            .any(|e| matches!(e, SessionEvent::PausedChanged { paused: false, .. })),
        "idle session must not emit PausedChanged(false), got: {drained:?}"
    );
    let progress = h.session.handle.progress();
    assert!(progress.paused, "idle session must remain paused");
    assert_eq!(progress.position_secs, 0.0);
    assert!(progress.anchor_at.is_none());

    h.shutdown().await;
}
