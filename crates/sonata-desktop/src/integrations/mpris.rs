//! Cross-platform OS media controls integration (MPRIS2 D-Bus on Linux, SMTC/NowPlaying via `souvlaki` on Windows/macOS).
//!
//! 1. **MprisUpdate Channel**: accepts snapshot syncs and explicit seek events from the backend engine.
//! 2. **Linux Backend**: runs `mpris_server::Player` inside a dedicated single-threaded Tokio `LocalSet`.
//! 3. **macOS & Windows Backend**: publishes metadata, playback state, and media key events via `souvlaki::MediaControls`.

use crate::backend::{BackendCmd, UiWindowCmd};
#[cfg(target_os = "linux")]
use sonata_runtime::mpris::{spawn_linux_mpris, MprisCommand, MprisConfig};
pub(crate) use sonata_runtime::mpris::{MprisSnapshot, MprisUpdate};
use tokio::sync::mpsc::UnboundedSender;

#[cfg(target_os = "windows")]
static WINDOWS_MEDIA_HWND: std::sync::atomic::AtomicIsize = std::sync::atomic::AtomicIsize::new(0);

/// Registers the main window HWND on Windows so SMTC can bind cleanly when media controls start.
#[cfg(target_os = "windows")]
pub(crate) fn set_media_window_hwnd(hwnd: isize) {
    WINDOWS_MEDIA_HWND.store(hwnd, std::sync::atomic::Ordering::Relaxed);
}

#[cfg(target_os = "linux")]
fn spawn_desktop_linux_mpris(
    cmd_tx: UnboundedSender<BackendCmd>,
    win_tx: UnboundedSender<UiWindowCmd>,
) -> UnboundedSender<MprisUpdate> {
    let config = MprisConfig {
        thread_name: "sonata-mpris",
        desktop_entry: "sonata-desktop",
        track_id_prefix: "/xyz/mehmetcanwt/sonata/track",
        can_raise: true,
    };
    spawn_linux_mpris(config, move |cmd| match cmd {
        MprisCommand::SetPaused(paused) => {
            let _ = cmd_tx.send(BackendCmd::SetPaused { paused });
        }
        MprisCommand::TogglePause => {
            let _ = cmd_tx.send(BackendCmd::TogglePause);
        }
        MprisCommand::Stop => {
            let _ = cmd_tx.send(BackendCmd::Stop);
        }
        MprisCommand::NextTrack => {
            let _ = cmd_tx.send(BackendCmd::NextTrack);
        }
        MprisCommand::PrevTrack => {
            let _ = cmd_tx.send(BackendCmd::PrevTrack);
        }
        MprisCommand::SeekRelative(secs) => {
            let _ = cmd_tx.send(BackendCmd::SeekRelative { secs });
        }
        MprisCommand::SeekAbsolute(secs) => {
            let _ = cmd_tx.send(BackendCmd::SeekAbsolute { secs });
        }
        MprisCommand::SetVolume(pct) => {
            let _ = cmd_tx.send(BackendCmd::SetVolume { volume: pct });
        }
        MprisCommand::SetShuffle(shuffle) => {
            let _ = cmd_tx.send(BackendCmd::SetShuffle { shuffle });
        }
        MprisCommand::SetRepeat(mode) => {
            let _ = cmd_tx.send(BackendCmd::SetRepeat { mode });
        }
        MprisCommand::Raise => {
            let _ = win_tx.send(UiWindowCmd::ShowWindow);
        }
        MprisCommand::Quit => {
            let _ = win_tx.send(UiWindowCmd::QuitApp);
        }
    })
}

#[cfg(any(target_os = "macos", target_os = "windows", test))]
fn safe_non_negative_duration(secs: f64) -> std::time::Duration {
    if !secs.is_finite() || secs <= 0.0 {
        return std::time::Duration::ZERO;
    }
    std::time::Duration::try_from_secs_f64(secs).unwrap_or(std::time::Duration::ZERO)
}

#[cfg(any(target_os = "macos", target_os = "windows", test))]
fn safe_media_duration(secs: f64) -> Option<std::time::Duration> {
    if !secs.is_finite() || secs <= 0.5 {
        return None;
    }
    std::time::Duration::try_from_secs_f64(secs).ok()
}

#[cfg(any(target_os = "macos", target_os = "windows", test))]
fn souvlaki_metadata_key(
    track: Option<&sonata_core::providers::Track>,
    cover_url: Option<&str>,
    duration: Option<std::time::Duration>,
) -> String {
    track
        .map(|t| {
            let rounded_secs = duration
                .map(|d| d.as_secs_f64().round() as u64)
                .unwrap_or(0);
            format!(
                "{}|{}|{}|{}|{}",
                t.id,
                t.title,
                t.artist,
                cover_url.unwrap_or_default(),
                rounded_secs
            )
        })
        .unwrap_or_default()
}

#[cfg(any(target_os = "macos", target_os = "windows"))]
mod souvlaki_impl {
    #[cfg(target_os = "windows")]
    use super::WINDOWS_MEDIA_HWND;
    use super::{
        safe_media_duration, safe_non_negative_duration, souvlaki_metadata_key, BackendCmd,
        MprisUpdate, UiWindowCmd,
    };
    use souvlaki::{
        MediaControlEvent, MediaControls, MediaMetadata, MediaPlayback, MediaPosition,
        PlatformConfig, SeekDirection,
    };
    #[cfg(target_os = "windows")]
    use std::ffi::c_void;
    #[cfg(target_os = "windows")]
    use std::sync::atomic::Ordering;
    use tokio::sync::mpsc::{self, UnboundedSender};

    pub(super) fn spawn_souvlaki_controls(
        cmd_tx: UnboundedSender<BackendCmd>,
        win_tx: UnboundedSender<UiWindowCmd>,
    ) -> UnboundedSender<MprisUpdate> {
        let (tx, mut rx) = mpsc::unbounded_channel::<MprisUpdate>();

        if let Err(err) = std::thread::Builder::new()
            .name("sonata-media-controls".into())
            .spawn(move || {
                #[cfg(target_os = "windows")]
                let hwnd = {
                    let raw_hwnd = WINDOWS_MEDIA_HWND.load(Ordering::Relaxed);
                    if raw_hwnd != 0 {
                        Some(raw_hwnd as *mut c_void)
                    } else {
                        None
                    }
                };
                #[cfg(not(target_os = "windows"))]
                let hwnd = None;
                let config = PlatformConfig {
                    display_name: "Sonata",
                    dbus_name: "dev.sonata.Desktop",
                    hwnd,
                };
                let Ok(mut controls) = MediaControls::new(config) else {
                    tracing::warn!("failed to initialize OS media controls");
                    while rx.blocking_recv().is_some() {}
                    return;
                };

                if let Err(err) = controls.attach(move |event: MediaControlEvent| match event {
                    MediaControlEvent::Play => {
                        let _ = cmd_tx.send(BackendCmd::SetPaused { paused: false });
                    }
                    MediaControlEvent::Pause => {
                        let _ = cmd_tx.send(BackendCmd::SetPaused { paused: true });
                    }
                    MediaControlEvent::Toggle => {
                        let _ = cmd_tx.send(BackendCmd::TogglePause);
                    }
                    MediaControlEvent::Next => {
                        let _ = cmd_tx.send(BackendCmd::NextTrack);
                    }
                    MediaControlEvent::Previous => {
                        let _ = cmd_tx.send(BackendCmd::PrevTrack);
                    }
                    MediaControlEvent::Stop => {
                        let _ = cmd_tx.send(BackendCmd::Stop);
                    }
                    MediaControlEvent::Seek(dir) => {
                        let delta = match dir {
                            SeekDirection::Forward => 10.0,
                            SeekDirection::Backward => -10.0,
                        };
                        let _ = cmd_tx.send(BackendCmd::SeekRelative { secs: delta });
                    }
                    MediaControlEvent::SeekBy(dir, dur) => {
                        let secs = dur.as_secs_f64();
                        let signed = match dir {
                            SeekDirection::Forward => secs,
                            SeekDirection::Backward => -secs,
                        };
                        let _ = cmd_tx.send(BackendCmd::SeekRelative { secs: signed });
                    }
                    MediaControlEvent::SetPosition(MediaPosition(dur)) => {
                        let _ = cmd_tx.send(BackendCmd::SeekAbsolute {
                            secs: dur.as_secs_f64(),
                        });
                    }
                    MediaControlEvent::SetVolume(vol) => {
                        let pct = (vol.clamp(0.0, 1.0) * 100.0).round() as u8;
                        let _ = cmd_tx.send(BackendCmd::SetVolume { volume: pct });
                    }
                    MediaControlEvent::SetShuffle(shuffle) => {
                        let _ = cmd_tx.send(BackendCmd::SetShuffle { shuffle });
                    }
                    MediaControlEvent::Raise => {
                        let _ = win_tx.send(UiWindowCmd::ShowWindow);
                    }
                    MediaControlEvent::Quit => {
                        let _ = win_tx.send(UiWindowCmd::QuitApp);
                    }
                    MediaControlEvent::OpenUri(_) => {}
                    _ => {}
                }) {
                    tracing::warn!(?err, "failed to attach OS media controls callback");
                    while rx.blocking_recv().is_some() {}
                    return;
                }

                let mut last_track_key = String::new();
                let mut last_has_track = false;
                let mut last_paused = true;
                while let Some(ev) = rx.blocking_recv() {
                    match ev {
                        MprisUpdate::Seeked(secs) => {
                            if last_has_track {
                                let progress =
                                    Some(MediaPosition(safe_non_negative_duration(secs)));
                                let playback = if last_paused {
                                    MediaPlayback::Paused { progress }
                                } else {
                                    MediaPlayback::Playing { progress }
                                };
                                let _ = controls.set_playback(playback);
                            }
                        }
                        MprisUpdate::Sync(snap) => {
                            let track = snap.track.as_ref();
                            last_has_track = track.is_some();
                            last_paused = snap.paused;
                            let cover_url = track.and_then(|t| {
                                snap.art_path
                                    .as_deref()
                                    .and_then(|p| {
                                        reqwest::Url::from_file_path(p).ok().map(String::from)
                                    })
                                    .or_else(|| {
                                        sonata_runtime::mpris::sanitize_external_art_fallback(t)
                                    })
                            });
                            let duration = safe_media_duration(snap.duration_secs);
                            let track_key =
                                souvlaki_metadata_key(track, cover_url.as_deref(), duration);
                            if track_key != last_track_key {
                                last_track_key = track_key;
                                if let Some(t) = track {
                                    let _ = controls.set_metadata(MediaMetadata {
                                        title: Some(&t.title),
                                        album: (!t.album.is_empty()).then_some(t.album.as_str()),
                                        artist: (!t.artist.is_empty()).then_some(t.artist.as_str()),
                                        cover_url: cover_url.as_deref(),
                                        duration,
                                    });
                                } else {
                                    let _ = controls.set_metadata(MediaMetadata::default());
                                }
                            }
                            let progress = Some(MediaPosition(safe_non_negative_duration(
                                snap.position_secs,
                            )));
                            let playback = match track {
                                None => MediaPlayback::Stopped,
                                Some(_) if snap.paused => MediaPlayback::Paused { progress },
                                Some(_) => MediaPlayback::Playing { progress },
                            };
                            let _ = controls.set_playback(playback);
                        }
                    }
                }
            })
        {
            tracing::warn!(?err, "failed to spawn media controls thread");
        }

        tx
    }
}

pub(crate) fn spawn_mpris(
    cmd_tx: UnboundedSender<BackendCmd>,
    win_tx: UnboundedSender<UiWindowCmd>,
) -> UnboundedSender<MprisUpdate> {
    #[cfg(target_os = "linux")]
    {
        spawn_desktop_linux_mpris(cmd_tx, win_tx)
    }
    #[cfg(any(target_os = "macos", target_os = "windows"))]
    {
        souvlaki_impl::spawn_souvlaki_controls(cmd_tx, win_tx)
    }
}

#[cfg(test)]
mod souvlaki_helper_tests {
    use super::{safe_media_duration, safe_non_negative_duration, souvlaki_metadata_key};
    use std::time::Duration;

    #[test]
    fn safe_duration_helpers_handle_non_finite_negative_and_overflow_values() {
        assert_eq!(safe_non_negative_duration(f64::NAN), Duration::ZERO);
        assert_eq!(safe_non_negative_duration(f64::INFINITY), Duration::ZERO);
        assert_eq!(
            safe_non_negative_duration(f64::NEG_INFINITY),
            Duration::ZERO
        );
        assert_eq!(safe_non_negative_duration(-12.5), Duration::ZERO);
        assert_eq!(safe_non_negative_duration(f64::MAX), Duration::ZERO);
        assert_eq!(
            safe_non_negative_duration(42.5),
            Duration::from_secs_f64(42.5)
        );

        assert_eq!(safe_media_duration(f64::NAN), None);
        assert_eq!(safe_media_duration(f64::INFINITY), None);
        assert_eq!(safe_media_duration(0.5), None);
        assert_eq!(safe_media_duration(f64::MAX), None);
        assert_eq!(
            safe_media_duration(185.4),
            Some(Duration::from_secs_f64(185.4))
        );
    }

    #[test]
    fn souvlaki_metadata_key_changes_when_async_artwork_or_duration_arrives() {
        let track = sonata_core::providers::Track {
            id: "test-track-1".to_string(),
            title: "Test Track".to_string(),
            artist: "Test Artist".to_string(),
            album: "Test Album".to_string(),
            album_id: None,
            duration_secs: Some(200),
            thumbnail_url: None,
            source: sonata_core::providers::ProviderSource::YouTubeMusic,
            liked: false,
            is_explicit: false,
            set_video_id: None,
            audio_badge: None,
        };
        let initial = souvlaki_metadata_key(Some(&track), None, None);
        let with_art = souvlaki_metadata_key(Some(&track), Some("file:///tmp/cover.jpg"), None);
        let with_dur = souvlaki_metadata_key(
            Some(&track),
            Some("file:///tmp/cover.jpg"),
            safe_media_duration(201.2),
        );
        assert_ne!(initial, with_art);
        assert_ne!(with_art, with_dur);
        assert_eq!(souvlaki_metadata_key(None, None, None), "");
    }

    #[test]
    fn mpris_snapshot_defaults_and_wraps_compactly_in_update() {
        let snap = super::MprisSnapshot::default();
        assert!(snap.track.is_none());
        assert!(!snap.paused);
        assert_eq!(snap.queue_len, 0);
        assert!(matches!(
            super::MprisUpdate::Sync(Box::new(snap)),
            super::MprisUpdate::Sync(_)
        ));
    }
}
