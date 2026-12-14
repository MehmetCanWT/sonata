//! Linux MPRIS2 D-Bus media integration adapter for the Sonata terminal client.
//!
//! Delegates the Linux `mpris_server::Player` event loop to `sonata_runtime::mpris`
//! and translates incoming [`MprisCommand`]s into [`AppEvent::Mpris`] events.

use crate::app::AppEvent;
#[cfg(target_os = "linux")]
use crate::app::MprisCmd;
#[cfg(target_os = "linux")]
use sonata_runtime::mpris::{spawn_linux_mpris, MprisCommand, MprisConfig};
pub(crate) use sonata_runtime::mpris::{MprisSnapshot as TuiMprisSnapshot, MprisUpdate};
use tokio::sync::mpsc::UnboundedSender;

pub(crate) fn spawn_mpris(app_tx: UnboundedSender<AppEvent>) -> UnboundedSender<MprisUpdate> {
    #[cfg(target_os = "linux")]
    {
        let config = MprisConfig {
            thread_name: "sonata-tui-mpris",
            desktop_entry: "sonata",
            track_id_prefix: "/xyz/mehmetcanwt/sonata/tui/track",
            can_raise: false,
        };
        spawn_linux_mpris(config, move |cmd| {
            let mapped = match cmd {
                MprisCommand::SetPaused(paused) => MprisCmd::SetPaused(paused),
                MprisCommand::TogglePause => MprisCmd::TogglePause,
                MprisCommand::Stop => MprisCmd::Stop,
                MprisCommand::NextTrack => MprisCmd::NextTrack,
                MprisCommand::PrevTrack => MprisCmd::PrevTrack,
                MprisCommand::SeekRelative(secs) => MprisCmd::SeekRelative(secs),
                MprisCommand::SeekAbsolute(secs) => MprisCmd::SeekAbsolute(secs),
                MprisCommand::SetVolume(pct) => MprisCmd::SetVolume(pct),
                MprisCommand::SetShuffle(shuffle) => MprisCmd::SetShuffle(shuffle),
                MprisCommand::SetRepeat(mode) => MprisCmd::SetRepeat(mode),
                MprisCommand::Quit => MprisCmd::Quit,
                MprisCommand::Raise => return,
            };
            let _ = app_tx.send(AppEvent::Mpris(mapped));
        })
    }
    #[cfg(not(target_os = "linux"))]
    {
        let _ = app_tx;
        let (tx, mut rx) = tokio::sync::mpsc::unbounded_channel();
        tokio::spawn(async move { while rx.recv().await.is_some() {} });
        tx
    }
}
