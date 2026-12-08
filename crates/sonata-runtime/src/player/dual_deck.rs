//! Dual-deck `mpv` driver for true overlapping equal-power crossfade transitions.
//!
//! 1. **Dual-Deck Routing**: Manages primary Deck A and lazily spawned standby Deck B (`-b` IPC
//!    suffix), forwarding `MpvEvent` messages only from the active deck while silently dropping
//!    outgoing deck events.
//! 2. **Lifecycle & Safety**: Mirrors DSP, device, speed, and gapless state onto standby decks,
//!    tears down secondary decks in Exclusive or Video Mode, and cleanly shuts down both processes.

use super::mpv::MpvController;
use super::session::PlaybackAudioDriver;
use super::MpvEvent;
use crate::config::{
    sanitize_audio_device, sanitize_eq_bands, sanitize_eq_preamp_db, NormalizationMode,
    DEFAULT_AUDIO_DEVICE, EQ_BAND_COUNT,
};
use anyhow::Result;
use sonata_core::providers::hifi::ResolvedStream;
use std::future::Future;
use std::pin::Pin;
use std::sync::atomic::{AtomicU8, Ordering};
use std::sync::{Arc, Mutex};
use tokio::sync::mpsc;
use tokio::task::JoinHandle;

const DECK_A: u8 = 0;
const DECK_B: u8 = 1;
const DECK_RELAY_CHANNEL_CAPACITY: usize = 64;

#[derive(Debug, Clone)]
struct CachedDeckAudioState {
    volume: u8,
    speed: f64,
    skip_silence: bool,
    gapless: bool,
    eq_enabled: bool,
    eq_bands_db: [f32; EQ_BAND_COUNT],
    eq_preamp_db: f32,
    normalization_mode: NormalizationMode,
    audio_device: String,
    audio_exclusive: bool,
    video_mode: bool,
}

impl CachedDeckAudioState {
    fn new(volume: u8) -> Self {
        Self {
            volume: volume.min(100),
            speed: 1.0,
            skip_silence: false,
            gapless: true,
            eq_enabled: false,
            eq_bands_db: [0.0; EQ_BAND_COUNT],
            eq_preamp_db: 0.0,
            normalization_mode: NormalizationMode::Off,
            audio_device: DEFAULT_AUDIO_DEVICE.to_string(),
            audio_exclusive: false,
            video_mode: false,
        }
    }
}

/// Manages two `mpv` instances (Deck A and lazily spawned Deck B) for overlap crossfading.
pub struct DualDeckMpvDriver {
    decks: [Mutex<Option<Arc<MpvController>>>; 2],
    relay_handles: [Mutex<Option<JoinHandle<()>>>; 2],
    active_deck: Arc<AtomicU8>,
    cached: Mutex<CachedDeckAudioState>,
    session_event_tx: mpsc::Sender<MpvEvent>,
    secondary_lifecycle_lock: tokio::sync::Mutex<()>,
}

impl DualDeckMpvDriver {
    /// Spawns the primary deck (`mpv` Deck A) immediately and prepares dual-deck routing.
    pub async fn spawn(volume: u8, event_tx: mpsc::Sender<MpvEvent>) -> Result<Self> {
        let active_deck = Arc::new(AtomicU8::new(DECK_A));
        let (deck_a_tx, deck_a_rx) = mpsc::channel(DECK_RELAY_CHANNEL_CAPACITY);
        let deck_a = Arc::new(MpvController::spawn_with_suffix(volume, deck_a_tx, "").await?);
        let relay_a = spawn_deck_event_relay(
            DECK_A,
            Arc::clone(&active_deck),
            deck_a_rx,
            event_tx.clone(),
        );

        Ok(Self {
            decks: [Mutex::new(Some(deck_a)), Mutex::new(None)],
            relay_handles: [Mutex::new(Some(relay_a)), Mutex::new(None)],
            active_deck,
            cached: Mutex::new(CachedDeckAudioState::new(volume)),
            session_event_tx: event_tx,
            secondary_lifecycle_lock: tokio::sync::Mutex::new(()),
        })
    }

    /// Spawns the desktop dual-deck driver (alias for [`DualDeckMpvDriver::spawn`]).
    pub async fn spawn_desktop(volume: u8, event_tx: mpsc::Sender<MpvEvent>) -> Result<Self> {
        Self::spawn(volume, event_tx).await
    }

    fn active_idx(&self) -> usize {
        usize::from(self.active_deck.load(Ordering::Acquire) != DECK_A)
    }

    fn outgoing_idx(&self) -> usize {
        1 - self.active_idx()
    }

    fn deck_controller(&self, idx: usize) -> Option<Arc<MpvController>> {
        self.decks[idx].lock().ok().and_then(|g| g.clone())
    }

    fn active_controller(&self) -> Option<Arc<MpvController>> {
        self.deck_controller(self.active_idx())
    }

    fn outgoing_controller(&self) -> Option<Arc<MpvController>> {
        self.deck_controller(self.outgoing_idx())
    }

    fn both_controllers(&self) -> [Option<Arc<MpvController>>; 2] {
        [self.deck_controller(0), self.deck_controller(1)]
    }

    fn sync_dsp_and_device(ctrl: &MpvController, state: &CachedDeckAudioState) {
        ctrl.set_speed(state.speed);
        ctrl.set_gapless(state.gapless);
        ctrl.set_equalizer(state.eq_enabled, state.eq_bands_db, state.eq_preamp_db);
        ctrl.set_normalization_mode(state.normalization_mode);
        ctrl.set_skip_silence(state.skip_silence && !state.video_mode);
        ctrl.set_audio_device(&state.audio_device);
        if state.audio_exclusive {
            ctrl.set_audio_exclusive(true);
        }
    }

    async fn ensure_standby_ready_locked(
        &self,
    ) -> std::result::Result<(u8, Arc<MpvController>), String> {
        let cached = self
            .cached
            .lock()
            .expect("dual deck cached state lock")
            .clone();
        if cached.audio_exclusive || cached.video_mode {
            return Err("secondary deck disabled in exclusive or video mode".to_string());
        }

        let active = self.active_deck.load(Ordering::Acquire);
        let standby_u8 = if active == DECK_A { DECK_B } else { DECK_A };
        let standby_idx = usize::from(standby_u8);

        if let Some(existing) = self.deck_controller(standby_idx) {
            Self::sync_dsp_and_device(&existing, &cached);
            return Ok((standby_u8, existing));
        }

        let suffix = if standby_u8 == DECK_A { "" } else { "-b" };
        let (deck_tx, deck_rx) = mpsc::channel(DECK_RELAY_CHANNEL_CAPACITY);
        let ctrl = Arc::new(
            MpvController::spawn_with_suffix(cached.volume, deck_tx, suffix)
                .await
                .map_err(|err| err.to_string())?,
        );
        Self::sync_dsp_and_device(&ctrl, &cached);

        let relay = spawn_deck_event_relay(
            standby_u8,
            Arc::clone(&self.active_deck),
            deck_rx,
            self.session_event_tx.clone(),
        );
        if let Ok(mut guard) = self.relay_handles[standby_idx].lock() {
            if let Some(prev) = guard.replace(relay) {
                prev.abort();
            }
        }
        if let Ok(mut guard) = self.decks[standby_idx].lock() {
            *guard = Some(Arc::clone(&ctrl));
        }

        Ok((standby_u8, ctrl))
    }

    async fn teardown_standby_locked(&self) {
        let standby_idx = self.outgoing_idx();
        let ctrl = self.decks[standby_idx]
            .lock()
            .ok()
            .and_then(|mut g| g.take());
        if let Ok(mut guard) = self.relay_handles[standby_idx].lock() {
            if let Some(handle) = guard.take() {
                handle.abort();
            }
        }
        if let Some(ctrl) = ctrl {
            ctrl.shutdown().await;
        }
    }
}

fn spawn_deck_event_relay(
    deck_idx: u8,
    active_deck: Arc<AtomicU8>,
    deck_rx: mpsc::Receiver<MpvEvent>,
    session_event_tx: mpsc::Sender<MpvEvent>,
) -> JoinHandle<()> {
    tokio::spawn(relay_deck_events(
        deck_idx,
        active_deck,
        deck_rx,
        session_event_tx,
    ))
}

async fn relay_deck_events(
    deck_idx: u8,
    active_deck: Arc<AtomicU8>,
    mut deck_rx: mpsc::Receiver<MpvEvent>,
    session_event_tx: mpsc::Sender<MpvEvent>,
) {
    while let Some(ev) = deck_rx.recv().await {
        if active_deck.load(Ordering::Acquire) != deck_idx {
            continue;
        }
        if matches!(ev, MpvEvent::Position(_)) {
            let _ = session_event_tx.try_send(ev);
        } else if session_event_tx.send(ev).await.is_err() {
            break;
        }
    }
}

impl PlaybackAudioDriver for DualDeckMpvDriver {
    fn load_stream(&self, stream: &ResolvedStream) {
        if let Some(out) = self.outgoing_controller() {
            out.stop();
        }
        if let Some(active) = self.active_controller() {
            active.load_stream(stream);
        }
    }

    fn load_stream_at(&self, stream: &ResolvedStream, start_secs: f64) {
        if let Some(out) = self.outgoing_controller() {
            out.stop();
        }
        if let Some(active) = self.active_controller() {
            active.load_stream_at(stream, start_secs);
        }
    }

    fn stop(&self) {
        if let Some(out) = self.outgoing_controller() {
            out.stop();
        }
        if let Some(active) = self.active_controller() {
            active.stop();
        }
    }

    fn set_paused(&self, paused: bool) {
        if let Some(active) = self.active_controller() {
            active.set_paused(paused);
        }
    }

    fn seek_absolute(&self, secs: f64) {
        if let Some(out) = self.outgoing_controller() {
            out.stop();
        }
        if let Some(active) = self.active_controller() {
            active.seek_absolute(secs);
        }
    }

    fn set_volume(&self, volume: u8) {
        let clamped = volume.min(100);
        if let Ok(mut guard) = self.cached.lock() {
            guard.volume = clamped;
        }
        if let Some(active) = self.active_controller() {
            active.set_volume(clamped);
        }
    }

    fn set_speed(&self, speed: f64) {
        if let Ok(mut guard) = self.cached.lock() {
            guard.speed = speed;
        }
        for ctrl in self.both_controllers().into_iter().flatten() {
            ctrl.set_speed(speed);
        }
    }

    fn set_active_speed(&self, speed: f64) {
        if let Some(active) = self.active_controller() {
            active.set_speed(speed);
        }
    }

    fn set_skip_silence(&self, enabled: bool) {
        if let Ok(mut guard) = self.cached.lock() {
            guard.skip_silence = enabled;
        }
        for ctrl in self.both_controllers().into_iter().flatten() {
            ctrl.set_skip_silence(enabled);
        }
    }

    fn set_gapless(&self, enabled: bool) {
        if let Ok(mut guard) = self.cached.lock() {
            guard.gapless = enabled;
        }
        for ctrl in self.both_controllers().into_iter().flatten() {
            ctrl.set_gapless(enabled);
        }
    }

    fn set_equalizer(&self, enabled: bool, bands_db: [f32; EQ_BAND_COUNT], preamp_db: f32) {
        let sanitized = sanitize_eq_bands(bands_db);
        let sanitized_preamp = sanitize_eq_preamp_db(preamp_db);
        if let Ok(mut guard) = self.cached.lock() {
            guard.eq_enabled = enabled;
            guard.eq_bands_db = sanitized;
            guard.eq_preamp_db = sanitized_preamp;
        }
        for ctrl in self.both_controllers().into_iter().flatten() {
            ctrl.set_equalizer(enabled, sanitized, sanitized_preamp);
        }
    }

    fn set_normalization_mode(&self, mode: NormalizationMode) {
        if let Ok(mut guard) = self.cached.lock() {
            guard.normalization_mode = mode;
        }
        for ctrl in self.both_controllers().into_iter().flatten() {
            ctrl.set_normalization_mode(mode);
        }
    }

    fn set_audio_device(&self, device: &str) {
        let sanitized = sanitize_audio_device(device);
        if let Ok(mut guard) = self.cached.lock() {
            guard.audio_device = sanitized.clone();
        }
        for ctrl in self.both_controllers().into_iter().flatten() {
            ctrl.set_audio_device(&sanitized);
        }
    }

    fn set_audio_exclusive(&self, enabled: bool) {
        if let Ok(mut guard) = self.cached.lock() {
            guard.audio_exclusive = enabled;
        }
        if enabled {
            if let Some(active) = self.active_controller() {
                active.set_audio_exclusive(true);
            }
        } else {
            for ctrl in self.both_controllers().into_iter().flatten() {
                ctrl.set_audio_exclusive(false);
            }
        }
    }

    fn refresh_audio_devices(&self) {
        if let Some(active) = self.active_controller() {
            active.refresh_audio_devices();
        }
    }

    fn set_video_mode(
        &self,
        enabled: bool,
        url: Option<String>,
        headers: Vec<(String, String)>,
        seek_secs: Option<f64>,
    ) -> Pin<Box<dyn Future<Output = std::result::Result<(), String>> + Send + '_>> {
        Box::pin(async move {
            let _lock = self.secondary_lifecycle_lock.lock().await;
            if let Ok(mut guard) = self.cached.lock() {
                guard.video_mode = enabled;
            }
            if enabled {
                self.teardown_standby_locked().await;
            }
            if let Some(active) = self.active_controller() {
                active
                    .set_video_mode(enabled, url, headers, seek_secs)
                    .await
                    .map_err(|err| err.to_string())
            } else {
                Ok(())
            }
        })
    }

    fn supports_dual_deck(&self) -> bool {
        true
    }

    fn prepare_secondary_deck(
        &self,
    ) -> Pin<Box<dyn Future<Output = std::result::Result<(), String>> + Send + '_>> {
        Box::pin(async move {
            let _lock = self.secondary_lifecycle_lock.lock().await;
            let disabled = self
                .cached
                .lock()
                .map(|g| g.audio_exclusive || g.video_mode)
                .unwrap_or(false);
            if disabled {
                return Ok(());
            }
            self.ensure_standby_ready_locked().await.map(|_| ())
        })
    }

    fn teardown_secondary_deck(&self) -> Pin<Box<dyn Future<Output = ()> + Send + '_>> {
        Box::pin(async move {
            let _lock = self.secondary_lifecycle_lock.lock().await;
            self.teardown_standby_locked().await;
        })
    }

    fn start_overlap_next(
        &self,
        stream: &ResolvedStream,
        initial_volume: u8,
    ) -> Pin<Box<dyn Future<Output = std::result::Result<(), String>> + Send + '_>> {
        self.start_overlap_next_at(stream, initial_volume, 0.0)
    }

    fn start_overlap_next_at(
        &self,
        stream: &ResolvedStream,
        initial_volume: u8,
        start_secs: f64,
    ) -> Pin<Box<dyn Future<Output = std::result::Result<(), String>> + Send + '_>> {
        let stream = stream.clone();
        let seek_secs = if start_secs.is_finite() && start_secs >= 0.05 {
            Some(start_secs)
        } else {
            None
        };
        Box::pin(async move {
            let _lock = self.secondary_lifecycle_lock.lock().await;
            let (standby_u8, standby_ctrl) = self.ensure_standby_ready_locked().await?;
            standby_ctrl.set_volume(initial_volume.min(100));
            self.active_deck.store(standby_u8, Ordering::Release);
            if let Some(secs) = seek_secs {
                standby_ctrl.load_stream_at(&stream, secs);
            } else {
                standby_ctrl.load_stream(&stream);
            }
            Ok(())
        })
    }

    fn set_outgoing_volume(&self, volume: u8) {
        if let Some(out) = self.outgoing_controller() {
            out.set_volume(volume.min(100));
        }
    }

    fn set_outgoing_paused(&self, paused: bool) {
        if let Some(out) = self.outgoing_controller() {
            out.set_paused(paused);
        }
    }

    fn set_outgoing_ab_loop(&self, start_secs: Option<f64>, end_secs: Option<f64>) {
        if let Some(out) = self.outgoing_controller() {
            out.set_ab_loop(start_secs, end_secs);
        }
    }

    fn stop_outgoing(&self) {
        if let Some(out) = self.outgoing_controller() {
            out.set_ab_loop(None, None);
            out.stop();
        }
    }

    fn shutdown(&self) -> Pin<Box<dyn Future<Output = ()> + Send + '_>> {
        Box::pin(async move {
            let _lock = self.secondary_lifecycle_lock.lock().await;
            for handle_slot in &self.relay_handles {
                if let Ok(mut guard) = handle_slot.lock() {
                    if let Some(handle) = guard.take() {
                        handle.abort();
                    }
                }
            }
            let deck_a = self.decks[0].lock().ok().and_then(|mut g| g.take());
            let deck_b = self.decks[1].lock().ok().and_then(|mut g| g.take());
            match (deck_a, deck_b) {
                (Some(a), Some(b)) => {
                    tokio::join!(a.shutdown(), b.shutdown());
                }
                (Some(a), None) => a.shutdown().await,
                (None, Some(b)) => b.shutdown().await,
                (None, None) => {}
            }
        })
    }
}

impl Drop for DualDeckMpvDriver {
    fn drop(&mut self) {
        for handle_slot in &self.relay_handles {
            if let Ok(mut guard) = handle_slot.lock() {
                if let Some(handle) = guard.take() {
                    handle.abort();
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::{relay_deck_events, CachedDeckAudioState, DECK_A, DECK_B};
    use crate::player::MpvEvent;
    use std::sync::atomic::{AtomicU8, Ordering};
    use std::sync::Arc;
    use tokio::sync::mpsc;

    #[tokio::test]
    async fn relay_forwards_only_active_deck_events_and_drops_outgoing() {
        let active_deck = Arc::new(AtomicU8::new(DECK_A));
        let (session_tx, mut session_rx) = mpsc::channel(16);
        let (deck_a_tx, deck_a_rx) = mpsc::channel(16);
        let (deck_b_tx, deck_b_rx) = mpsc::channel(16);

        let relay_a = tokio::spawn(relay_deck_events(
            DECK_A,
            Arc::clone(&active_deck),
            deck_a_rx,
            session_tx.clone(),
        ));
        let relay_b = tokio::spawn(relay_deck_events(
            DECK_B,
            Arc::clone(&active_deck),
            deck_b_rx,
            session_tx,
        ));

        deck_a_tx.send(MpvEvent::Position(12.5)).await.unwrap();
        deck_b_tx.send(MpvEvent::Position(99.0)).await.unwrap();
        deck_b_tx.send(MpvEvent::TrackEnded).await.unwrap();
        tokio::task::yield_now().await;

        let ev1 = session_rx.recv().await.unwrap();
        assert!(matches!(ev1, MpvEvent::Position(p) if (p - 12.5).abs() < 1e-6));

        // Swap active deck to Deck B; Deck A events (including TrackEnded) must be dropped silently.
        active_deck.store(DECK_B, Ordering::Release);
        deck_a_tx.send(MpvEvent::TrackEnded).await.unwrap();
        deck_a_tx.send(MpvEvent::Position(15.0)).await.unwrap();
        deck_b_tx.send(MpvEvent::PlaybackStarted).await.unwrap();
        tokio::task::yield_now().await;

        let ev2 = session_rx.recv().await.unwrap();
        assert!(matches!(ev2, MpvEvent::PlaybackStarted));

        drop(deck_a_tx);
        drop(deck_b_tx);
        let _ = tokio::join!(relay_a, relay_b);
        assert!(session_rx.try_recv().is_err());
    }

    #[test]
    fn cached_deck_audio_state_clamps_volume_and_defaults_cleanly() {
        let state = CachedDeckAudioState::new(150);
        assert_eq!(state.volume, 100);
        assert_eq!(state.speed, 1.0);
        assert!(state.gapless);
        assert!(!state.audio_exclusive);
        assert!(!state.video_mode);
    }

    #[test]
    fn set_active_speed_preserves_cached_deck_speed() {
        use super::{DualDeckMpvDriver, PlaybackAudioDriver};
        use std::sync::Mutex;

        let (tx, _rx) = mpsc::channel(4);
        let driver = DualDeckMpvDriver {
            decks: [Mutex::new(None), Mutex::new(None)],
            relay_handles: [Mutex::new(None), Mutex::new(None)],
            active_deck: Arc::new(AtomicU8::new(DECK_A)),
            cached: Mutex::new(CachedDeckAudioState::new(80)),
            session_event_tx: tx,
            secondary_lifecycle_lock: tokio::sync::Mutex::new(()),
        };

        driver.set_speed(1.25);
        assert!((driver.cached.lock().unwrap().speed - 1.25).abs() < 1e-6);

        driver.set_active_speed(1.05);
        assert!(
            (driver.cached.lock().unwrap().speed - 1.25).abs() < 1e-6,
            "set_active_speed must not overwrite cached.speed mirrored to standby deck"
        );
    }

    #[test]
    fn set_equalizer_and_sync_forward_eq_preamp_to_both_decks() {
        use super::{DualDeckMpvDriver, MpvController, PlaybackAudioDriver};
        use std::sync::Mutex;

        let (deck_a, _rx_a) = MpvController::new_test_stub();
        let (deck_b, _rx_b) = MpvController::new_test_stub();
        let deck_a = Arc::new(deck_a);
        let deck_b = Arc::new(deck_b);
        let (tx, _rx) = mpsc::channel(4);
        let driver = DualDeckMpvDriver {
            decks: [
                Mutex::new(Some(Arc::clone(&deck_a))),
                Mutex::new(Some(Arc::clone(&deck_b))),
            ],
            relay_handles: [Mutex::new(None), Mutex::new(None)],
            active_deck: Arc::new(AtomicU8::new(DECK_A)),
            cached: Mutex::new(CachedDeckAudioState::new(80)),
            session_event_tx: tx,
            secondary_lifecycle_lock: tokio::sync::Mutex::new(()),
        };

        let bands = [2.0, 1.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0];
        driver.set_equalizer(true, bands, 4.5);

        assert!((driver.cached.lock().unwrap().eq_preamp_db - 4.5).abs() < 1e-6);
        assert!((deck_a.test_eq_preamp_db() - 4.5).abs() < 1e-6);
        assert!((deck_b.test_eq_preamp_db() - 4.5).abs() < 1e-6);

        let (fresh_standby, _rx_fresh) = MpvController::new_test_stub();
        let cached = driver.cached.lock().unwrap().clone();
        DualDeckMpvDriver::sync_dsp_and_device(&fresh_standby, &cached);
        assert!((fresh_standby.test_eq_preamp_db() - 4.5).abs() < 1e-6);
    }
}
