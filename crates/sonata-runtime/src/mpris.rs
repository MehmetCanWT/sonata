//! Shared Linux MPRIS2 D-Bus media integration for Sonata TUI and Desktop clients.
//!
//! 1. **Shared Snapshot & Commands (`MprisSnapshot`, `MprisUpdate`, `MprisCommand`, `MprisConfig`)**:
//!    platform-neutral types passed between client backends and OS media control adapters.
//! 2. **Artwork URL Sanitization (`sanitize_external_art_fallback`)**: suppresses local/self-hosted
//!    tracks, non-HTTPS/private hosts, and URLs containing auth parameters before publishing to
//!    external metadata sinks (MPRIS2, SMTC, `now_playing.json`).
//! 3. **Linux Backend (`spawn_linux_mpris`)**: publishes `mpris:artUrl` (static cover) and custom
//!    `sonata:motionArtUrl` (animated `.mp4` cover) via `mpris_server::Player` on a dedicated
//!    single-threaded Tokio `LocalSet`, forwarding OS media key callbacks via `on_command`.

use sonata_core::player::RepeatMode;
use sonata_core::providers::Track;
use std::path::PathBuf;

/// Playback snapshot synchronized to OS media controls (MPRIS2 on Linux, SMTC/NowPlaying on Windows/macOS).
#[derive(Debug, Clone, Default)]
pub struct MprisSnapshot {
    pub track: Option<Track>,
    pub art_path: Option<PathBuf>,
    pub motion_cover_path: Option<PathBuf>,
    pub position_secs: f64,
    pub duration_secs: f64,
    pub paused: bool,
    pub muted: bool,
    pub volume: u8,
    pub shuffle: bool,
    pub repeat: RepeatMode,
    pub queue_len: usize,
    pub current_index: Option<usize>,
}

/// Incremental update sent to an OS media control adapter.
#[derive(Debug, Clone)]
pub enum MprisUpdate {
    Sync(Box<MprisSnapshot>),
    Seeked(f64),
}

/// Incoming media control command emitted by Linux MPRIS2 D-Bus clients.
#[derive(Debug, Clone, Copy, PartialEq)]
pub enum MprisCommand {
    SetPaused(bool),
    TogglePause,
    Stop,
    NextTrack,
    PrevTrack,
    SeekRelative(f64),
    SeekAbsolute(f64),
    SetVolume(u8),
    SetShuffle(bool),
    SetRepeat(RepeatMode),
    Raise,
    Quit,
}

/// Client-specific MPRIS2 registration parameters distinguishing TUI and Desktop instances.
#[derive(Debug, Clone, Copy)]
pub struct MprisConfig {
    pub thread_name: &'static str,
    pub desktop_entry: &'static str,
    pub track_id_prefix: &'static str,
    pub can_raise: bool,
}

/// Returns a safe HTTPS artwork URL for external metadata sinks (MPRIS, SMTC, `now_playing.json`).
/// Local/self-hosted tracks, cleartext `http://` URLs, private hosts, and URLs with auth params are suppressed.
pub fn sanitize_external_art_fallback(track: &Track) -> Option<String> {
    if track.is_local() || track.is_self_hosted() {
        return None;
    }
    let raw = track.thumbnail_url.as_deref()?.trim();
    if raw.is_empty()
        || !sonata_core::motion::is_safe_public_https_url(raw)
        || sonata_core::redaction::url_has_sensitive_auth(raw)
    {
        return None;
    }
    Some(raw.to_string())
}

#[cfg(target_os = "linux")]
mod linux_impl {
    use super::{
        sanitize_external_art_fallback, MprisCommand, MprisConfig, MprisUpdate, RepeatMode, Track,
    };
    use mpris_server::{LoopStatus, Metadata, PlaybackStatus, Player, Time, TrackId};
    use std::sync::Arc;
    use tokio::sync::mpsc::{self, UnboundedSender};

    pub(super) fn sanitize_track_id(prefix: &str, track_id: &str) -> TrackId {
        let clean: String = track_id
            .chars()
            .map(|c| if c.is_ascii_alphanumeric() { c } else { '_' })
            .collect();
        let suffix = if clean.is_empty() { "unknown" } else { &clean };
        let base = prefix.trim_end_matches('/');
        let path = format!("{base}/{suffix}");
        TrackId::try_from(path).unwrap_or(TrackId::NO_TRACK)
    }

    fn to_mpris_loop(mode: RepeatMode) -> LoopStatus {
        match mode {
            RepeatMode::Off => LoopStatus::None,
            RepeatMode::All => LoopStatus::Playlist,
            RepeatMode::One => LoopStatus::Track,
        }
    }

    fn from_mpris_loop(status: LoopStatus) -> RepeatMode {
        match status {
            LoopStatus::None => RepeatMode::Off,
            LoopStatus::Playlist => RepeatMode::All,
            LoopStatus::Track => RepeatMode::One,
        }
    }

    pub(super) fn secs_to_time(secs: f64) -> Time {
        if !secs.is_finite() || secs <= 0.0 {
            return Time::from_micros(0);
        }
        let micros = (secs * 1_000_000.0).min(i64::MAX as f64).round() as i64;
        Time::from_micros(micros)
    }

    pub(super) fn local_art_url(path: &std::path::Path) -> Option<String> {
        reqwest::Url::from_file_path(path).ok().map(String::from)
    }

    pub(super) fn compute_nav_capabilities(
        queue_len: usize,
        current_index: Option<usize>,
        repeat: RepeatMode,
    ) -> (bool, bool) {
        if queue_len == 0 {
            return (false, false);
        }
        let Some(idx) = current_index else {
            return (false, false);
        };
        let wraps = matches!(repeat, RepeatMode::All | RepeatMode::One);
        let can_next = wraps || idx + 1 < queue_len;
        let can_prev = wraps || idx > 0;
        (can_next, can_prev)
    }

    #[derive(Default, PartialEq)]
    struct LastSent {
        track_id: String,
        title: String,
        artist: String,
        album: String,
        art_url: Option<String>,
        motion_art_url: Option<String>,
        duration_secs: u64,
        status: String,
        loop_status: String,
        shuffle: bool,
        volume_pct: u8,
        can_go_next: bool,
        can_go_prev: bool,
    }

    pub(super) fn build_metadata(
        track_id_prefix: &str,
        track: Option<&Track>,
        art_url: Option<&str>,
        motion_art_url: Option<&str>,
        dur_secs: u64,
    ) -> Metadata {
        let mut meta = Metadata::new();
        if let Some(t) = track {
            meta.set_trackid(Some(sanitize_track_id(track_id_prefix, &t.id)));
            meta.set_title(Some(t.title.clone()));
            if !t.artist.is_empty() {
                meta.set_artist(Some(vec![t.artist.clone()]));
            }
            if !t.album.is_empty() {
                meta.set_album(Some(t.album.clone()));
            }
            if dur_secs > 0 {
                meta.set_length(Some(Time::from_secs(dur_secs as i64)));
            }
            if let Some(art) = art_url {
                meta.set_art_url(Some(art.to_string()));
            }
            if let Some(motion) = motion_art_url {
                #[allow(deprecated)]
                let motion_val = mpris_server::zbus::zvariant::Value::from(motion.to_string());
                meta.set_value("sonata:motionArtUrl", Some(motion_val));
            }
        } else {
            meta.set_trackid(Some(TrackId::NO_TRACK));
        }
        meta
    }

    pub(super) fn spawn_linux_mpris<F>(
        config: MprisConfig,
        on_command: F,
    ) -> UnboundedSender<MprisUpdate>
    where
        F: Fn(MprisCommand) + Send + Sync + 'static,
    {
        let (tx, mut rx) = mpsc::unbounded_channel::<MprisUpdate>();
        let on_command = Arc::new(on_command);

        if let Err(err) = std::thread::Builder::new()
            .name(config.thread_name.into())
            .spawn(move || {
                let rt = match tokio::runtime::Builder::new_current_thread()
                    .enable_all()
                    .build()
                {
                    Ok(rt) => rt,
                    Err(err) => {
                        tracing::warn!(
                            ?err,
                            thread = config.thread_name,
                            "failed to build MPRIS tokio runtime"
                        );
                        return;
                    }
                };
                let local = tokio::task::LocalSet::new();
                local.block_on(&rt, async move {
                    let build_player = |bus_suffix: &str| {
                        Player::builder(bus_suffix)
                            .identity("Sonata")
                            .desktop_entry(config.desktop_entry)
                            .can_quit(true)
                            .can_raise(config.can_raise)
                            .can_control(true)
                            .can_play(true)
                            .can_pause(true)
                            .can_go_next(false)
                            .can_go_previous(false)
                            .can_seek(true)
                            .build()
                    };
                    let player = match build_player("sonata").await {
                        Ok(player) => player,
                        Err(primary_err) => {
                            let fallback_suffix = format!("sonata.instance{}", std::process::id());
                            match build_player(&fallback_suffix).await {
                                Ok(player) => player,
                                Err(err) => {
                                    tracing::warn!(
                                        ?primary_err,
                                        ?err,
                                        thread = config.thread_name,
                                        "MPRIS D-Bus unavailable; draining updates"
                                    );
                                    while rx.recv().await.is_some() {}
                                    return;
                                }
                            }
                        }
                    };

                    {
                        let cb = Arc::clone(&on_command);
                        player.connect_play(move |_| cb(MprisCommand::SetPaused(false)));
                    }
                    {
                        let cb = Arc::clone(&on_command);
                        player.connect_pause(move |_| cb(MprisCommand::SetPaused(true)));
                    }
                    {
                        let cb = Arc::clone(&on_command);
                        player.connect_play_pause(move |_| cb(MprisCommand::TogglePause));
                    }
                    {
                        let cb = Arc::clone(&on_command);
                        player.connect_stop(move |_| cb(MprisCommand::Stop));
                    }
                    {
                        let cb = Arc::clone(&on_command);
                        player.connect_next(move |_| cb(MprisCommand::NextTrack));
                    }
                    {
                        let cb = Arc::clone(&on_command);
                        player.connect_previous(move |_| cb(MprisCommand::PrevTrack));
                    }
                    {
                        let cb = Arc::clone(&on_command);
                        player.connect_seek(move |_, delta| {
                            let secs = delta.as_micros() as f64 / 1_000_000.0;
                            cb(MprisCommand::SeekRelative(secs));
                        });
                    }
                    {
                        let cb = Arc::clone(&on_command);
                        player.connect_set_position(move |p, track_id, pos| {
                            if let Some(current) = p.metadata().trackid() {
                                if &current != track_id {
                                    return;
                                }
                            }
                            let secs = (pos.as_micros() as f64 / 1_000_000.0).max(0.0);
                            cb(MprisCommand::SeekAbsolute(secs));
                        });
                    }
                    {
                        let cb = Arc::clone(&on_command);
                        player.connect_set_volume(move |_, vol| {
                            let pct = (vol.clamp(0.0, 1.0) * 100.0).round() as u8;
                            cb(MprisCommand::SetVolume(pct));
                        });
                    }
                    {
                        let cb = Arc::clone(&on_command);
                        player.connect_set_shuffle(move |_, shuffle| {
                            cb(MprisCommand::SetShuffle(shuffle));
                        });
                    }
                    {
                        let cb = Arc::clone(&on_command);
                        player.connect_set_loop_status(move |_, loop_status| {
                            cb(MprisCommand::SetRepeat(from_mpris_loop(loop_status)));
                        });
                    }
                    if config.can_raise {
                        let cb = Arc::clone(&on_command);
                        player.connect_raise(move |_| cb(MprisCommand::Raise));
                    }
                    {
                        let cb = Arc::clone(&on_command);
                        player.connect_quit(move |_| cb(MprisCommand::Quit));
                    }

                    let mut run_task = tokio::task::spawn_local(player.run());
                    let mut last = LastSent::default();

                    loop {
                        let ev = tokio::select! {
                            res = &mut run_task => {
                                tracing::warn!(
                                    ?res,
                                    thread = config.thread_name,
                                    "MPRIS D-Bus loop exited; draining updates"
                                );
                                while rx.recv().await.is_some() {}
                                return;
                            }
                            maybe_ev = rx.recv() => {
                                match maybe_ev {
                                    Some(ev) => ev,
                                    None => break,
                                }
                            }
                        };
                        match ev {
                            MprisUpdate::Seeked(secs) => {
                                let time = secs_to_time(secs);
                                player.set_position(time);
                                let _ = player.seeked(time).await;
                            }
                            MprisUpdate::Sync(snap) => {
                                player.set_position(secs_to_time(snap.position_secs));

                                let track = snap.track.as_ref();
                                let playback_status = match track {
                                    None => PlaybackStatus::Stopped,
                                    Some(_) if snap.paused => PlaybackStatus::Paused,
                                    Some(_) => PlaybackStatus::Playing,
                                };

                                let eff_vol = if snap.muted { 0 } else { snap.volume };
                                let (can_go_next, can_go_prev) = compute_nav_capabilities(
                                    snap.queue_len,
                                    snap.current_index,
                                    snap.repeat,
                                );
                                let loop_status = to_mpris_loop(snap.repeat);
                                let art_url = snap
                                    .art_path
                                    .as_deref()
                                    .and_then(local_art_url)
                                    .or_else(|| track.and_then(sanitize_external_art_fallback));
                                let motion_art_url =
                                    snap.motion_cover_path.as_deref().and_then(local_art_url);

                                let dur_secs = snap
                                    .duration_secs
                                    .max(track.and_then(|t| t.duration_secs).unwrap_or(0) as f64)
                                    .round() as u64;

                                let next_state = LastSent {
                                    track_id: track.map(|t| t.id.clone()).unwrap_or_default(),
                                    title: track.map(|t| t.title.clone()).unwrap_or_default(),
                                    artist: track.map(|t| t.artist.clone()).unwrap_or_default(),
                                    album: track.map(|t| t.album.clone()).unwrap_or_default(),
                                    art_url: art_url.clone(),
                                    motion_art_url: motion_art_url.clone(),
                                    duration_secs: dur_secs,
                                    status: playback_status.as_str().to_string(),
                                    loop_status: loop_status.as_str().to_string(),
                                    shuffle: snap.shuffle,
                                    volume_pct: eff_vol,
                                    can_go_next,
                                    can_go_prev,
                                };

                                if next_state.track_id != last.track_id
                                    || next_state.title != last.title
                                    || next_state.artist != last.artist
                                    || next_state.album != last.album
                                    || next_state.art_url != last.art_url
                                    || next_state.motion_art_url != last.motion_art_url
                                    || next_state.duration_secs != last.duration_secs
                                {
                                    let meta = build_metadata(
                                        config.track_id_prefix,
                                        track,
                                        art_url.as_deref(),
                                        motion_art_url.as_deref(),
                                        dur_secs,
                                    );
                                    let _ = player.set_metadata(meta).await;
                                }

                                if next_state.status != last.status {
                                    let _ = player.set_playback_status(playback_status).await;
                                }
                                if next_state.loop_status != last.loop_status {
                                    let _ = player.set_loop_status(loop_status).await;
                                }
                                if next_state.shuffle != last.shuffle {
                                    let _ = player.set_shuffle(snap.shuffle).await;
                                }
                                if next_state.volume_pct != last.volume_pct {
                                    let _ = player.set_volume(eff_vol as f64 / 100.0).await;
                                }
                                if next_state.can_go_next != last.can_go_next {
                                    let _ = player.set_can_go_next(can_go_next).await;
                                }
                                if next_state.can_go_prev != last.can_go_prev {
                                    let _ = player.set_can_go_previous(can_go_prev).await;
                                }

                                last = next_state;
                            }
                        }
                    }

                    run_task.abort();
                });
            })
        {
            tracing::warn!(
                ?err,
                thread = config.thread_name,
                "failed to spawn MPRIS thread"
            );
        }

        tx
    }
}

/// Spawns a Linux MPRIS2 D-Bus player thread using `config`, invoking `on_command` on OS media events.
#[cfg(target_os = "linux")]
pub fn spawn_linux_mpris<F>(
    config: MprisConfig,
    on_command: F,
) -> tokio::sync::mpsc::UnboundedSender<MprisUpdate>
where
    F: Fn(MprisCommand) + Send + Sync + 'static,
{
    linux_impl::spawn_linux_mpris(config, on_command)
}

#[cfg(all(test, target_os = "linux"))]
mod tests {
    use super::linux_impl::*;
    use super::*;
    use sonata_core::providers::ProviderSource;

    fn sample_track(source: ProviderSource, thumbnail_url: Option<&str>) -> Track {
        Track {
            id: "test-track-1".to_string(),
            title: "Test Track".to_string(),
            artist: "Test Artist".to_string(),
            album: "Test Album".to_string(),
            album_id: None,
            duration_secs: Some(200),
            thumbnail_url: thumbnail_url.map(str::to_string),
            source,
            liked: false,
            is_explicit: false,
            set_video_id: None,
            audio_badge: None,
        }
    }

    #[test]
    fn sanitizes_arbitrary_track_ids_into_valid_dbus_paths() {
        assert_eq!(
            sanitize_track_id("/xyz/mehmetcanwt/sonata/track", "dQw4w9W_gX-c:123").as_str(),
            "/xyz/mehmetcanwt/sonata/track/dQw4w9W_gX_c_123"
        );
        assert_eq!(
            sanitize_track_id("/xyz/mehmetcanwt/sonata/track", "").as_str(),
            "/xyz/mehmetcanwt/sonata/track/unknown"
        );
        assert_eq!(
            sanitize_track_id("/xyz/mehmetcanwt/sonata/tui/track", "abc:1").as_str(),
            "/xyz/mehmetcanwt/sonata/tui/track/abc_1"
        );
    }

    #[test]
    fn local_art_url_percent_encodes_special_path_characters() {
        let uri = local_art_url(std::path::Path::new("/tmp/My Cover #1?.jpg"))
            .expect("absolute path converts to file URI");
        assert_eq!(uri, "file:///tmp/My%20Cover%20%231%3F.jpg");
        assert!(local_art_url(std::path::Path::new("relative/cover.jpg")).is_none());
    }

    #[test]
    fn compute_nav_capabilities_respects_bounds_and_repeat_mode() {
        assert_eq!(
            compute_nav_capabilities(0, None, RepeatMode::Off),
            (false, false)
        );
        assert_eq!(
            compute_nav_capabilities(3, None, RepeatMode::Off),
            (false, false)
        );
        assert_eq!(
            compute_nav_capabilities(3, Some(0), RepeatMode::Off),
            (true, false)
        );
        assert_eq!(
            compute_nav_capabilities(3, Some(1), RepeatMode::Off),
            (true, true)
        );
        assert_eq!(
            compute_nav_capabilities(3, Some(2), RepeatMode::Off),
            (false, true)
        );
        assert_eq!(
            compute_nav_capabilities(1, Some(0), RepeatMode::Off),
            (false, false)
        );
        assert_eq!(
            compute_nav_capabilities(1, Some(0), RepeatMode::All),
            (true, true)
        );
        assert_eq!(
            compute_nav_capabilities(1, Some(0), RepeatMode::One),
            (true, true)
        );
    }

    #[test]
    fn build_metadata_preserves_static_art_url_and_sets_motion_art_url() {
        let track = sample_track(ProviderSource::YouTubeMusic, None);
        let meta = build_metadata(
            "/xyz/mehmetcanwt/sonata/track",
            Some(&track),
            Some("file:///tmp/cover.png"),
            Some("file:///tmp/motion.mp4"),
            200,
        );
        assert_eq!(meta.art_url().as_deref(), Some("file:///tmp/cover.png"));
        assert_eq!(
            meta.get_value("sonata:motionArtUrl")
                .and_then(|v| <&str>::try_from(v).ok()),
            Some("file:///tmp/motion.mp4")
        );
    }

    #[test]
    fn secs_to_time_handles_non_finite_and_negative_values() {
        use mpris_server::Time;
        assert_eq!(secs_to_time(f64::NAN), Time::from_micros(0));
        assert_eq!(secs_to_time(f64::INFINITY), Time::from_micros(0));
        assert_eq!(secs_to_time(-12.5), Time::from_micros(0));
        assert_eq!(secs_to_time(1.5), Time::from_micros(1_500_000));
    }

    #[test]
    fn sanitize_external_art_fallback_suppresses_local_private_and_auth_urls() {
        let public = sample_track(
            ProviderSource::YouTubeMusic,
            Some("https://lh3.googleusercontent.com/cover=w544-h544"),
        );
        assert_eq!(
            sanitize_external_art_fallback(&public).as_deref(),
            Some("https://lh3.googleusercontent.com/cover=w544-h544")
        );

        let mut local = sample_track(
            ProviderSource::YouTubeMusic,
            Some("https://lh3.googleusercontent.com/cover"),
        );
        local.id = "local:/music/song.flac".to_string();
        assert!(sanitize_external_art_fallback(&local).is_none());

        let http = sample_track(
            ProviderSource::YouTubeMusic,
            Some("http://lh3.googleusercontent.com/cover"),
        );
        assert!(sanitize_external_art_fallback(&http).is_none());

        let with_token = sample_track(
            ProviderSource::YouTubeMusic,
            Some("https://example.com/art.jpg?token=secret"),
        );
        assert!(sanitize_external_art_fallback(&with_token).is_none());
    }
}
