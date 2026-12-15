//! Cross-platform system tray integration: pure-Rust StatusNotifierItem (`ksni`) on Linux and Tauri `TrayIcon` on macOS/Windows.
//!
//! 1. **TrayState & Readiness**: mirrors playback metadata, pause state, and window visibility alongside `is_tray_active()`.
//! 2. **Linux Native Tray (`ksni`)**: rasterizes a matte obsidian circular badge (`SONATA_TRAY_ICON`) and exports D-Bus StatusNotifierItem without requiring `libayatana-appindicator3`.
//! 3. **Desktop Bridge (macOS / Windows)**: forwards `TrayHandle` updates to Tauri's `TrayIconBuilder` sink.

use crate::backend::{BackendCmd, UiWindowCmd};
#[cfg(target_os = "linux")]
use sonata_runtime::i18n::strings;
use sonata_runtime::i18n::AppLanguage;
use std::sync::atomic::{AtomicBool, Ordering};
use tokio::sync::mpsc::UnboundedSender;

#[cfg(not(target_os = "linux"))]
use std::sync::{Arc, OnceLock, RwLock};

static TRAY_ACTIVE: AtomicBool = AtomicBool::new(false);

/// Returns `true` when an active system tray host/D-Bus item is registered.
#[allow(dead_code)]
pub(crate) fn is_tray_active() -> bool {
    TRAY_ACTIVE.load(Ordering::Relaxed)
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct TrayState {
    pub title: Option<String>,
    pub artist: Option<String>,
    pub paused: bool,
    pub has_track: bool,
    pub window_visible: bool,
    pub language: AppLanguage,
}

impl Default for TrayState {
    fn default() -> Self {
        Self {
            title: None,
            artist: None,
            paused: true,
            has_track: false,
            window_visible: true,
            language: AppLanguage::En,
        }
    }
}

#[cfg(target_os = "linux")]
mod linux_tray {
    use super::*;
    use ksni::TrayMethods;
    use std::sync::LazyLock;
    use std::time::Duration;

    pub(crate) struct TrayHandle {
        inner: ksni::Handle<SonataTray>,
    }

    impl TrayHandle {
        pub(crate) async fn update(&self, state: TrayState) {
            if self
                .inner
                .update(move |tray| {
                    tray.state = state;
                })
                .await
                .is_none()
            {
                tracing::warn!("system tray handle unavailable during state update");
            }
        }

        pub(crate) async fn shutdown(&self) {
            TRAY_ACTIVE.store(false, Ordering::Relaxed);
            let awaiter = self.inner.shutdown();
            if tokio::time::timeout(Duration::from_millis(500), awaiter)
                .await
                .is_err()
            {
                tracing::warn!("timed out waiting for system tray shutdown");
            }
        }
    }

    static SONATA_TRAY_ICON: LazyLock<Vec<ksni::Icon>> = LazyLock::new(|| {
        const ICON_32: &[u8] = include_bytes!("../../icons/32x32.png");
        const ICON_64: &[u8] = include_bytes!("../../icons/64x64.png");
        let mut icons = Vec::with_capacity(2);
        for bytes in [ICON_32, ICON_64] {
            if let Some((width, height, data)) = sonata_runtime::media::decode_png_to_argb32(bytes)
            {
                icons.push(ksni::Icon {
                    width,
                    height,
                    data,
                });
            }
        }
        icons
    });

    pub(super) struct SonataTray {
        state: TrayState,
        cmd_tx: UnboundedSender<BackendCmd>,
        win_tx: UnboundedSender<UiWindowCmd>,
    }

    impl ksni::Tray for SonataTray {
        fn id(&self) -> String {
            "sonata-desktop".to_string()
        }

        fn category(&self) -> ksni::Category {
            ksni::Category::ApplicationStatus
        }

        fn title(&self) -> String {
            "Sonata".to_string()
        }

        fn icon_name(&self) -> String {
            "sonata-desktop".to_string()
        }

        fn icon_pixmap(&self) -> Vec<ksni::Icon> {
            SONATA_TRAY_ICON.clone()
        }

        fn tool_tip(&self) -> ksni::ToolTip {
            let s = strings(self.state.language);
            let description = match (&self.state.title, &self.state.artist) {
                (Some(title), Some(artist)) if !artist.is_empty() => format!("{title} — {artist}"),
                (Some(title), _) => title.clone(),
                _ => s.tray_ready.to_string(),
            };
            ksni::ToolTip {
                title: "Sonata".to_string(),
                description,
                ..Default::default()
            }
        }

        fn activate(&mut self, _x: i32, _y: i32) {
            let _ = self.win_tx.send(UiWindowCmd::ToggleWindow);
        }

        fn menu(&self) -> Vec<ksni::MenuItem<Self>> {
            use ksni::menu::{MenuItem, StandardItem};

            let s = strings(self.state.language);
            let (toggle_label, toggle_cmd) = if self.state.window_visible {
                (s.tray_hide_window, UiWindowCmd::HideWindow)
            } else {
                (s.tray_show_window, UiWindowCmd::ShowWindow)
            };
            let play_label = if self.state.paused || !self.state.has_track {
                s.play
            } else {
                s.pause
            };

            vec![
                MenuItem::Standard(StandardItem {
                    label: toggle_label.to_string(),
                    activate: Box::new(move |tray: &mut Self| {
                        let _ = tray.win_tx.send(toggle_cmd.clone());
                    }),
                    ..Default::default()
                }),
                MenuItem::Separator,
                MenuItem::Standard(StandardItem {
                    label: play_label.to_string(),
                    enabled: self.state.has_track,
                    activate: Box::new(|tray: &mut Self| {
                        let _ = tray.cmd_tx.send(BackendCmd::TogglePause);
                    }),
                    ..Default::default()
                }),
                MenuItem::Standard(StandardItem {
                    label: s.next_track.to_string(),
                    enabled: self.state.has_track,
                    activate: Box::new(|tray: &mut Self| {
                        let _ = tray.cmd_tx.send(BackendCmd::NextTrack);
                    }),
                    ..Default::default()
                }),
                MenuItem::Standard(StandardItem {
                    label: s.previous_track.to_string(),
                    enabled: self.state.has_track,
                    activate: Box::new(|tray: &mut Self| {
                        let _ = tray.cmd_tx.send(BackendCmd::PrevTrack);
                    }),
                    ..Default::default()
                }),
                MenuItem::Separator,
                MenuItem::Standard(StandardItem {
                    label: s.tray_quit.to_string(),
                    activate: Box::new(|tray: &mut Self| {
                        let _ = tray.win_tx.send(UiWindowCmd::QuitApp);
                    }),
                    ..Default::default()
                }),
            ]
        }
    }

    pub(crate) async fn spawn_tray(
        cmd_tx: UnboundedSender<BackendCmd>,
        win_tx: UnboundedSender<UiWindowCmd>,
    ) -> Option<TrayHandle> {
        let tray = SonataTray {
            state: TrayState::default(),
            cmd_tx,
            win_tx,
        };
        match tray.spawn().await {
            Ok(inner) => {
                TRAY_ACTIVE.store(true, Ordering::Relaxed);
                Some(TrayHandle { inner })
            }
            Err(err) => {
                TRAY_ACTIVE.store(false, Ordering::Relaxed);
                tracing::warn!(?err, "failed to spawn Linux StatusNotifierItem system tray");
                None
            }
        }
    }
}

#[cfg(not(target_os = "linux"))]
mod tauri_tray {
    use super::*;

    type TraySink = Box<dyn Fn(&TrayState) + Send + Sync>;

    static TRAY_SINK: OnceLock<RwLock<Option<Arc<TraySink>>>> = OnceLock::new();
    static LAST_TRAY_STATE: OnceLock<RwLock<Option<TrayState>>> = OnceLock::new();

    fn sink_lock() -> &'static RwLock<Option<Arc<TraySink>>> {
        TRAY_SINK.get_or_init(|| RwLock::new(None))
    }

    fn last_state_lock() -> &'static RwLock<Option<TrayState>> {
        LAST_TRAY_STATE.get_or_init(|| RwLock::new(None))
    }

    /// Registers the UI-side Tauri tray updater invoked whenever backend [`TrayState`] changes.
    pub(crate) fn register_tray_sink<F>(updater: F)
    where
        F: Fn(&TrayState) + Send + Sync + 'static,
    {
        let cb: Arc<TraySink> = Arc::new(Box::new(updater));
        if let Ok(mut guard) = sink_lock().write() {
            *guard = Some(Arc::clone(&cb));
            TRAY_ACTIVE.store(true, Ordering::Relaxed);
        }
        if let Ok(guard) = last_state_lock().read() {
            if let Some(ref state) = *guard {
                cb(state);
            }
        }
    }

    /// Clears the registered tray sink during shutdown.
    pub(crate) fn clear_tray_sink() {
        TRAY_ACTIVE.store(false, Ordering::Relaxed);
        if let Ok(mut guard) = sink_lock().write() {
            *guard = None;
        }
        if let Ok(mut guard) = last_state_lock().write() {
            *guard = None;
        }
    }

    pub(crate) struct TrayHandle {
        state: tokio::sync::Mutex<TrayState>,
    }

    impl TrayHandle {
        pub(crate) async fn update(&self, state: TrayState) {
            {
                let mut guard = self.state.lock().await;
                *guard = state.clone();
            }
            if let Ok(mut guard) = last_state_lock().write() {
                *guard = Some(state.clone());
            }
            let sink = sink_lock().read().ok().and_then(|g| g.clone());
            if let Some(cb) = sink {
                cb(&state);
            }
        }

        pub(crate) async fn shutdown(&self) {
            clear_tray_sink();
        }
    }

    pub(crate) async fn spawn_tray(
        _cmd_tx: UnboundedSender<BackendCmd>,
        _win_tx: UnboundedSender<UiWindowCmd>,
    ) -> Option<TrayHandle> {
        Some(TrayHandle {
            state: tokio::sync::Mutex::new(TrayState::default()),
        })
    }
}

#[cfg(target_os = "linux")]
pub(crate) use linux_tray::{spawn_tray, TrayHandle};

#[cfg(not(target_os = "linux"))]
pub(crate) use tauri_tray::{clear_tray_sink, register_tray_sink, spawn_tray, TrayHandle};
