use std::path::PathBuf;

use clap_complete::Shell;
use serde::{Deserialize, Serialize};

/// Type of possible CLI commands: whether is can be executed right there or needs to be sent as request
pub enum CommandType {
    /// Plain `sonata` or `sonata <paths|links>`: claims the instance or hands the items over.
    Launch(Vec<String>),
    /// Answered by this process alone, whether or not Sonata runs.
    Local(Local),
    /// Sent to the running instance, which is started first if the request allows it. The
    /// answer is printed in `Format`.
    Remote(Request, Format),
}

/// How a command line prints what it is answered.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Format {
    /// For a person to read: words, and tables with a header.
    Text,
    /// For a script: the answer as JSON on one line. Stands for `--json`
    Json,
}

/// Local CLI commands that can be executed without `Sonata` running or requesting is's socket
pub enum Local {
    /// Prints the completion script for a shell. Stands for `sonata completions <shell>`
    Completions(Shell),
}

/// CLI commands that need to sent request to the running `Sonata` application
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "kebab-case")]
pub enum Request {
    /// Commands serving playback manipulation
    Playback(PlaybackCommand),
    /// Commands serving queue manipulation
    Queue(QueueCommand),
    /// Commands serving provider manipulation
    Provider(ProviderCommand),
    /// A search on the current provider. Stands for `sonata search <query>`
    Search(SearchQuery),
    /// What plays, sent again every time it changes, until the command line hangs up. Stands
    /// for `sonata watch`
    Watch(Watch),
    /// Commands serving Sonata Session, listening together with other Sonata apps
    Session(SessionCommand),
    /// Commands serving the listener's playlists. Stands for `sonata playlist ...`
    Playlists(PlaylistCommand),
    /// The lyrics of the current track, as already held, without looking any up. Stands for
    /// `sonata lyrics`
    Lyrics,
    /// Reads or changes whether the current track is a favorite. Stands for `sonata like`
    Like(Option<Switch>),
}

impl Request {
    /// Whether the answer is a stream of replies rather than one, so the command line waits
    /// for as long as it takes rather than giving up on a slow answer.
    pub fn streams(&self) -> bool {
        matches!(self, Self::Watch(_))
    }
}

/// Commands serving playlist management
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "kebab-case")]
pub enum PlaylistCommand {
    /// Lists the playlists in the library. Stands for `sonata playlist list`
    List,
    /// Creates a playlist, optionally filled with track ids. Stands for
    /// `sonata playlist create <name>`
    Create {
        name: String,
        tracks: Vec<String>,
        local: bool,
    },
    /// Renames a playlist. Stands for `sonata playlist rename <id> <name>`
    Rename { id: String, name: String },
    /// Sets whether a playlist is public. Stands for `sonata playlist public <id> on|off`
    Visibility { id: String, public: bool },
    /// Adds track ids to a playlist. Stands for `sonata playlist add <id> <track>...`
    AddTracks { id: String, tracks: Vec<String> },
    /// Drops track ids from a playlist. Stands for `sonata playlist remove <id> <track>...`
    RemoveTracks { id: String, tracks: Vec<String> },
    /// Deletes a playlist. Stands for `sonata playlist delete <id>`
    Delete { id: String },
}

/// How `sonata watch` follows what plays.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct Watch {
    /// Also a line every second while a track plays, for a clock. Stands for `--position`
    pub position: bool,
}

/// What to search for on the current provider, and how much of it to answer.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct SearchQuery {
    pub text: String,
    /// Only hits of this kind, every kind when `None`.
    pub kind: Option<Kind>,
    pub limit: u16,
}

/// What a search hit is.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "kebab-case")]
pub enum Kind {
    Song,
    Album,
    Artist,
    Playlist,
}

/// Commands serving playback manipulation
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "kebab-case")]
pub enum PlaybackCommand {
    /// Triggers current playback's Play. Stands for `sonata play`
    Play,
    /// Pauses current playback. Stands for `sonata pause`
    Pause,
    /// Pauses what plays, or resumes what is paused. Stands for `sonata toggle`
    Toggle,
    /// Plays next song in the queue. Stands for `sonata next`
    Next,
    /// Plays previous song in the queue. Stands for `sonata prev`
    Previous,
    /// Puts current playback's slider on provided procentage (0% is start, 100% is end of the track). Stands for `sonata seek N`, where N is in [0, 100]
    Seek(u8),
    /// Moves the current track to a time or by a step from where it is, in whole seconds and
    /// held inside the track. Stands for `sonata seek 1:30`, `sonata seek +10` or `sonata seek -10`
    SeekTime(Time),
    /// Returns current track's information. Stands for `sonata current`
    CurrentTrack,
    /// Returns or sets volume in order to `Switch`. Stands for `sonata volume < +/-N|N >`
    Volume(Option<Level>),
    /// Returns or sets playback mute. Stands for `sonata mute [on|off|toggle]`
    Mute(Option<Switch>),
    /// Returns or sets playback shuffle in order to `Switch`. Stands for `sonata shuffle <on|off|toggle>`
    Shuffle(Option<Switch>),
    /// Returns or sets playback repeat in order to `Repeat`. Stands for `sonata repeat <off|all|one>`
    Repeat(Option<Repeat>),
}

/// Commands serving provider manipulation
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "kebab-case")]
pub enum ProviderCommand {
    /// Lists every provider, whether it has an account and which one is current. Stands for
    /// `sonata providers`
    List,
    /// Returns the current provider's slug, or switches to the one named, which has to have an
    /// account. Stands for `sonata provider [slug]`
    Current(Option<String>),
}

/// Commands serving Sonata Session
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "kebab-case")]
pub enum SessionCommand {
    /// Returns the session Sonata is in, if any. Stands for `sonata session`
    Status,
    /// Starts a session on the current provider. Stands for `sonata session start`
    Start,
    /// Joins the session a six-digit code names, or opens the dialog that takes one when none is
    /// given. Stands for `sonata session join [code]`
    Join(Option<String>),
    /// Leaves the session, ending it when Sonata hosts it. Stands for `sonata session leave`
    Leave,
}

/// Commands serving queue manipulation
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "kebab-case")]
pub enum QueueCommand {
    /// Returns a read-only snapshot of the queue, without changing playback. Stands for
    /// `sonata queue`
    Snapshot,
    /// Queues items after the ones queued by hand. Stands for `sonata add <items>`
    Add(Vec<Item>),
    /// Queues items right after the current track. Stands for `sonata play-next <items>`
    PlayNext(Vec<Item>),
    /// Queues items at a 1-based position in the upcoming queue: 1 plays next. Stands for
    /// `sonata add --at N <items>`
    At { items: Vec<Item>, position: usize },
    /// Plays items at once, right after the current track so the rest of the queue follows
    /// them. Stands for `sonata play <items>`
    Play(Vec<Item>),
    /// Removes the upcoming queue row with this occurrence id. Stands for `sonata queue remove <uid>`
    Remove { uid: String },
    /// Moves an upcoming row to a gap in the upcoming queue. Stands for
    /// `sonata queue move <uid> <gap>`
    Move { uid: String, gap: usize },
    /// Drops everything queued after the current track. Stands for `sonata queue clear`
    ClearUpcoming,
}

/// Something to queue: a link of the current provider, or a file the running Sonata reads.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "kebab-case")]
pub enum Item {
    Link(String),
    /// Always absolute, since the running Sonata sits in another folder.
    Path(PathBuf),
    /// The best hit of this kind for a search on the current provider, the one `sonata search`
    /// lists first. It is queued alone. Stands for `sonata add -s <query>`
    Search {
        text: String,
        kind: Kind,
    },
    /// The best match of this kind in the local library, ranked as the search page ranks it,
    /// with no provider asked. It is queued alone. Stands for `sonata add -s <query> --local`
    Local {
        text: String,
        kind: Kind,
    },
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "kebab-case")]
pub enum Level {
    To(u8),
    By(i8),
}

/// A point in a track for `seek` to move to: whole seconds from its start, or a signed step
/// from where it plays now.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "kebab-case")]
pub enum Time {
    To(u64),
    By(i64),
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "kebab-case")]
pub enum Switch {
    On,
    Off,
    Toggle,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "kebab-case")]
pub enum Repeat {
    Off,
    All,
    One,
}
