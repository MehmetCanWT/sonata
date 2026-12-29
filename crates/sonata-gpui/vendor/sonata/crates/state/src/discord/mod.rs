use std::borrow::Cow;
use std::collections::HashMap;
use std::hash::Hash;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use artwork::{ArtworkQuery, ArtworkSearch};
use gpui::{App, Context, Entity, Task};
use music::features::PublicService;
use music::{ItemId, MediaKind, MusicProvider, Track, TrackId};
use sonata_runtime::discord::{
    DiscordActivity, DiscordAssets, DiscordButton, DiscordConfig, DiscordRpcHandle,
    DiscordRpcStatus, DiscordTimestamps,
};
use tokio::sync::watch;

use crate::{
    AppSettings, Cover, Devices, DiscordActivityType, DiscordBadge, DiscordDisplayType,
    DiscordName, DiscordTimestampMode, Io, Playback, Portraits, Session, SessionEvent, Shelf,
    join,
};

const MAX_START_DRIFT_SECONDS: u64 = 2;
const MAX_TEXT_UTF16_UNITS: usize = 128;
const MAX_IMAGE_UTF16_UNITS: usize = 300;
/// The longest link Discord takes behind a line or a picture of the status.
const MAX_LINK_UTF16_UNITS: usize = 256;
const MAX_BUTTON_LABEL_UTF16_UNITS: usize = 32;
const MAX_BUTTON_URL_BYTES: usize = 512;
/// What the status says when it names the music rather than a service.
const MUSIC: &str = "Music";
/// The key of Sonata's icon among the images uploaded to the Discord application, and its
/// tooltip.
const SONATA_KEY: &str = "sonata";
const SONATA: &str = "Sonata";
/// Where the Sonata button sends a friend who presses it.
const SONATA_URL: &str = "https://github.com/MehmetCanWT/sonata";
/// How long an uploaded cover is shown before it is uploaded again. The cover server keeps it for
/// three hours, so a status that runs longer never points at a picture that has gone.
const UPLOAD_FRESH: Duration = Duration::from_secs(150 * 60);
/// How many covers found by name, and how many uploads, are remembered. Past this a cover that
/// comes round again is only looked up again.
const KEPT_COVERS: usize = 128;

/// Live connection state of the Discord OAuth2 + Gateway v10 client.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub enum DiscordStatus {
    #[default]
    Off,
    NotSignedIn,
    Authorizing,
    Connecting,
    Connected(Option<String>),
    Reconnecting,
    AuthFailed,
    Error(String),
}

#[derive(Clone, Debug, Default, PartialEq)]
struct Desired {
    enabled: bool,
    shown: Shown,
}

#[derive(Clone, Debug, Default, PartialEq)]
enum Shown {
    #[default]
    Off,
    On(Box<Presence>),
}

#[derive(Clone, Debug, PartialEq)]
struct Presence {
    activity_type: DiscordActivityType,
    display_type: DiscordDisplayType,
    /// What the status calls itself, or `None` for Discord's own name, which is Sonata.
    listening: Option<String>,
    badge: Option<Badge>,
    details: String,
    state: Option<String>,
    image: Option<String>,
    image_text: Option<String>,
    started_at: Option<i64>,
    ends_at: Option<i64>,
    buttons: Option<Vec<Button>>,
    links: Links,
}

/// The pages the lines and the cover of the status open when clicked: the song from its title,
/// the first artist from the artist line and the album from the cover.
#[derive(Clone, Debug, Default, PartialEq)]
struct Links {
    track: Option<String>,
    artist: Option<String>,
    album: Option<String>,
}

/// A link under the status. Discord shows at most two, and only to other people, so the user
/// never sees their own buttons.
#[derive(Clone, Debug, PartialEq)]
struct Button {
    label: String,
    url: String,
}

/// The small picture on the cover: an image key uploaded to the Discord application, such as a
/// provider slug, or the https url of an artist's picture, with its tooltip.
#[derive(Clone, Debug, PartialEq)]
struct Badge {
    image: String,
    text: String,
}

#[derive(Default)]
struct Timing {
    listening_since: Option<i64>,
    track: Option<TrackId>,
    track_started_at: Option<i64>,
}

impl Timing {
    fn reset(&mut self) {
        *self = Self::default();
    }

    fn listening_since(&mut self) -> i64 {
        *self.listening_since.get_or_insert_with(unix_time)
    }

    fn track_started_at(&mut self, track: &Track, position: Duration) -> i64 {
        let measured = unix_time().saturating_sub(position.as_secs() as i64);
        let moved = self
            .track_started_at
            .is_none_or(|started_at| started_at.abs_diff(measured) > MAX_START_DRIFT_SECONDS);
        if moved || self.track != track.id {
            self.track = track.id.clone();
            self.track_started_at = Some(measured);
        }
        self.track_started_at.unwrap_or(measured)
    }
}

/// Watches playback and settings, and hands each new presence to the shared Gateway actor.
pub struct Discord {
    playback: Entity<Playback>,
    settings: Entity<AppSettings>,
    session: Entity<Session>,
    cover: Entity<Cover>,
    portraits: Entity<Portraits>,
    handle: DiscordRpcHandle,
    last_desired: Desired,
    status: DiscordStatus,
    timing: Timing,
    io: Io,
    artwork: ArtworkSearch,
    /// Covers found by name, and the queries that found nothing, so neither is asked twice.
    found: HashMap<ArtworkQuery, Option<String>>,
    /// The query whose search failed last, which counts as a miss until another search starts.
    failed: Option<ArtworkQuery>,
    /// Covers uploaded from the provider's own art, by server and source picture, with when they
    /// went up.
    uploaded: HashMap<String, (String, Instant)>,
    /// When a tick should refresh the uploaded cover in the current presence.
    upload_expires_at: Option<Instant>,
    /// The upload that failed last, which falls back to the search until another upload starts.
    upload_failed: Option<String>,
    /// The search or upload the last presence went without, taken by `look_up` once it is
    /// published.
    wanted: Option<Wanted>,
    /// The search or upload still running, so a presence published meanwhile does not start it
    /// twice.
    asked: Option<Wanted>,
    /// The artist whose picture the last presence went without, asked of `portraits` once it is
    /// published.
    portrait: Option<ItemId>,
    lookup: Option<Task<()>>,
    _status_task: Task<()>,
}

/// What `look_up` is to fetch: a cover found by name, or failing that the provider's own one
/// uploaded where Discord can reach it.
#[derive(Clone, PartialEq, Eq)]
enum Wanted {
    Search(ArtworkQuery),
    Upload(Upload),
}

/// The provider's own cover at `source`, kept in `Discord::uploaded` under `key`. It has no
/// `Debug`, since `source` carries the credentials of a self-hosted server.
#[derive(Clone, PartialEq, Eq)]
struct Upload {
    key: String,
    source: String,
    /// The listener's own cover server as typed in the settings, empty for the official one.
    server: String,
}

impl Discord {
    pub(crate) fn new(
        playback: Entity<Playback>,
        settings: Entity<AppSettings>,
        session: Entity<Session>,
        cover: Entity<Cover>,
        portraits: Entity<Portraits>,
        devices: Entity<Devices>,
        cx: &mut Context<Self>,
    ) -> Self {
        let io = Io::global(cx);
        let initial_enabled = settings.read(cx).discord_presence();
        let handle = {
            let _guard = io.handle().enter();
            DiscordRpcHandle::spawn(DiscordConfig {
                enabled: initial_enabled,
                ..DiscordConfig::default()
            })
        };
        let mut status_rx: watch::Receiver<DiscordRpcStatus> = handle.subscribe_status();
        let initial_status = map_status(status_rx.borrow().clone());
        let _status_task = cx.spawn(async move |this, cx| {
            while status_rx.changed().await.is_ok() {
                let next = map_status(status_rx.borrow().clone());
                if this
                    .update(cx, |this, cx| {
                        if this.status != next {
                            this.status = next;
                            cx.notify();
                        }
                    })
                    .is_err()
                {
                    break;
                }
            }
        });

        cx.observe(&playback, |this, _, cx| this.publish(cx))
            .detach();
        let ticks = playback.read(cx).ticks().clone();
        cx.observe(&ticks, |this, _, cx| {
            if this.drifted(cx)
                || this
                    .upload_expires_at
                    .is_some_and(|at| Instant::now() >= at)
            {
                this.publish(cx);
            }
        })
        .detach();
        cx.subscribe(&session, |this, _, event, cx| {
            if let SessionEvent::SignedOut = event {
                this.forget();
                this.publish(cx);
            }
        })
        .detach();
        cx.observe(&settings, |this, _, cx| this.publish(cx))
            .detach();
        cx.observe(&cover, |this, _, cx| this.publish(cx)).detach();
        cx.observe(&portraits, |this, _, cx| this.publish(cx))
            .detach();
        cx.observe(&devices, |this, _, cx| this.publish(cx))
            .detach();

        let mut this = Self {
            playback,
            settings,
            session,
            cover,
            portraits,
            handle,
            last_desired: Desired::default(),
            status: initial_status,
            timing: Timing::default(),
            io,
            artwork: ArtworkSearch::new(),
            found: HashMap::new(),
            failed: None,
            uploaded: HashMap::new(),
            upload_expires_at: None,
            upload_failed: None,
            wanted: None,
            asked: None,
            portrait: None,
            lookup: None,
            _status_task,
        };
        this.publish(cx);
        this
    }

    pub fn status(&self) -> &DiscordStatus {
        &self.status
    }

    /// Starts Discord OAuth2 PKCE (`S256`) sign-in in the default browser.
    pub fn sign_in(&mut self, cx: &mut Context<Self>) {
        if !self.settings.read(cx).discord_presence() {
            self.settings
                .update(cx, |settings, cx| settings.set_discord_presence(true, cx));
        }
        let _guard = self.io.handle().enter();
        if let Err(error) = self.handle.start_oauth_login() {
            self.status = DiscordStatus::Error(error.to_string());
            cx.notify();
        }
    }

    /// Cancels an in-flight browser OAuth2 sign-in attempt.
    pub fn cancel_sign_in(&mut self, cx: &mut Context<Self>) {
        self.handle.cancel_oauth_login();
        cx.notify();
    }

    /// Clears Rich Presence, removes saved OAuth2 credentials, and disconnects from Gateway.
    pub fn sign_out(&mut self, cx: &mut Context<Self>) {
        self.handle.sign_out();
        cx.notify();
    }

    /// Wakes the Gateway worker immediately to retry connecting and republishing.
    pub fn reconnect(&mut self, cx: &mut Context<Self>) {
        self.handle.reconnect();
        self.publish(cx);
    }

    /// Lets go of the covers found and uploaded, and of any lookup under way, as signing out
    /// does.
    fn forget(&mut self) {
        self.found = HashMap::new();
        self.uploaded = HashMap::new();
        self.failed = None;
        self.upload_failed = None;
        self.wanted = None;
        self.asked = None;
        self.portrait = None;
        self.lookup = None;
    }

    /// Whether the start time shown for a playing track has drifted beyond the allowed slack.
    fn drifted(&self, cx: &App) -> bool {
        let started_at = match &self.last_desired.shown {
            Shown::On(presence) => presence.started_at,
            Shown::Off => None,
        };
        let Some(started_at) = started_at else {
            return false;
        };
        let settings = self.settings.read(cx);
        if settings.discord_timestamps() == DiscordTimestampMode::Off {
            return false;
        }
        // without details the status counts from when listening began, not from the track
        if settings.discord_without_details() {
            return false;
        }
        let playback = self.playback.read(cx);
        let position = match playback.steered(cx) {
            Some(_) => playback.shown_time(cx).0,
            None => playback.live_position(),
        };
        let measured = unix_time().saturating_sub(position.as_secs() as i64);
        started_at.abs_diff(measured) > MAX_START_DRIFT_SECONDS
    }

    fn publish(&mut self, cx: &mut Context<Self>) {
        let desired = self.desired(cx);
        if self.last_desired != desired {
            self.handle.try_update_config(DiscordConfig {
                enabled: desired.enabled,
                ..DiscordConfig::default()
            });
            self.handle.try_set_activity(gateway_activity(&desired.shown));
            self.last_desired = desired;
        }
        if let Some(artist) = self.portrait.take() {
            self.portraits
                .update(cx, |portraits, cx| portraits.want(&artist, cx));
        }
        self.look_up(cx);
    }

    /// Searches for the cover the last presence went without, or uploads the provider's own
    /// one, then publishes again with it. Replacing the previous task throws away the answer
    /// for a track that is no longer playing.
    fn look_up(&mut self, cx: &mut Context<Self>) {
        let Some(wanted) = self.wanted.take() else {
            return;
        };
        if self.asked.as_ref() == Some(&wanted) {
            return;
        }
        self.asked = Some(wanted.clone());
        match &wanted {
            Wanted::Search(_) => self.failed = None,
            Wanted::Upload(_) => self.upload_failed = None,
        }

        let search = self.artwork.clone();
        let io = self.io.clone();
        self.lookup = Some(match wanted {
            Wanted::Search(query) => cx.spawn(async move |this, cx| {
                let wanted = query.clone();
                let found = join(io.spawn(async move { search.find(&wanted).await })).await;

                this.update(cx, |this, cx| {
                    this.lookup = None;
                    this.asked = None;
                    match found {
                        Ok(cover) => keep(&mut this.found, query, cover),
                        Err(error) => {
                            log::warn!("discord: cannot look up the artwork: {error:#}");
                            this.failed = Some(query);
                        }
                    }
                    this.publish(cx);
                })
                .ok();
            }),
            Wanted::Upload(upload) => cx.spawn(async move |this, cx| {
                let source = upload.source.clone();
                let server = upload.server.clone();
                let uploaded =
                    join(io.spawn(async move { search.upload(&source, &server).await })).await;

                this.update(cx, |this, cx| {
                    this.lookup = None;
                    this.asked = None;
                    match uploaded {
                        Ok(url) => {
                            let now = Instant::now();
                            drop_stale(&mut this.uploaded, now);
                            keep(&mut this.uploaded, upload.key, (url, now));
                        }
                        Err(error) => {
                            log::warn!("discord: cannot upload the cover: {error:#}");
                            this.upload_failed = Some(upload.key);
                        }
                    }
                    this.publish(cx);
                })
                .ok();
            }),
        });
    }

    fn desired(&mut self, cx: &App) -> Desired {
        self.wanted = None;
        self.portrait = None;
        self.upload_expires_at = None;
        let settings = self.settings.read(cx);
        // nothing is read or built for a status that is turned off
        if !settings.discord_presence() {
            self.timing.reset();
            return Desired {
                enabled: false,
                shown: Shown::Off,
            };
        }
        let playback = self.playback.read(cx);
        // while another device has playback, the status is what plays there
        let (track, playing, position) = match playback.steered(cx) {
            Some(steered) => (
                playback.shown_track(cx).map(Cow::Owned),
                steered.state.playing,
                playback.shown_time(cx).0,
            ),
            None => (
                playback.track().map(Cow::Borrowed),
                playback.wants_playing(),
                playback.live_position(),
            ),
        };
        let Some(track) = track.as_deref() else {
            self.timing.reset();
            return Desired {
                enabled: true,
                shown: Shown::Off,
            };
        };
        // a paused status stays up when enabled, but without the timestamps, so nothing keeps counting
        let since = self.timing.listening_since();
        if !playing && !settings.discord_show_paused() {
            return Desired {
                enabled: true,
                shown: Shown::Off,
            };
        }
        let session = self.session.read(cx);
        let provider = track.id.as_ref().and_then(|id| session.provider_for(id));
        let activity_type = settings.discord_activity_type();
        let display_type = settings.discord_display_type();
        let timestamp_mode = settings.discord_timestamps();
        let named = provider.and_then(|provider| {
            listening(settings.discord_name(), track, provider.listening_to())
        });
        let hidden = settings.discord_without_details();
        let badge = self.badge(settings.discord_badge(), track, provider, hidden, cx);
        let mandatory_buttons = Some(buttons(session, provider, track, hidden));
        if hidden {
            let started_at =
                (playing && timestamp_mode != DiscordTimestampMode::Off).then_some(since);
            return Desired {
                enabled: true,
                shown: Shown::On(Box::new(Presence {
                    activity_type,
                    display_type,
                    listening: named,
                    badge,
                    details: anonymous_details(),
                    state: None,
                    image: None,
                    image_text: None,
                    started_at,
                    ends_at: None,
                    buttons: mandatory_buttons,
                    links: Links::default(),
                })),
            };
        }

        let show_title = settings.discord_show_title();
        let show_artist = settings.discord_show_artist();
        let show_artwork = settings.discord_show_artwork();
        let show_links = settings.discord_show_links();
        let started_at = (playing && timestamp_mode != DiscordTimestampMode::Off)
            .then(|| self.timing.track_started_at(track, position));
        let duration = track.duration.as_secs() as i64;
        let ends_at = (timestamp_mode == DiscordTimestampMode::Progress)
            .then_some(started_at)
            .flatten()
            .filter(|_| duration > 0)
            .map(|started_at| started_at.saturating_add(duration));
        let public_art = provider.is_some_and(|provider| provider.public_art());
        let lookup =
            !track.id.as_ref().is_some_and(TrackId::is_local) || settings.artwork_for_local_files();
        let upload = !public_art && settings.discord_upload_covers();
        let image = if show_artwork {
            self.artwork(track, public_art, lookup, upload, cx)
        } else {
            None
        };
        let raw_links = if show_links {
            links(session, track)
        } else {
            Links::default()
        };
        Desired {
            enabled: true,
            shown: Shown::On(Box::new(Presence {
                activity_type,
                display_type,
                listening: named,
                badge,
                details: if show_title {
                    fit_text(&track.name).unwrap_or_else(anonymous_details)
                } else {
                    anonymous_details()
                },
                state: show_artist.then(|| fit_text(&track.artists)).flatten(),
                image,
                image_text: settings
                    .discord_show_album()
                    .then(|| fit_text(&track.album))
                    .flatten(),
                started_at,
                ends_at,
                buttons: mandatory_buttons,
                links: Links {
                    track: show_title.then_some(raw_links.track).flatten(),
                    artist: show_artist.then_some(raw_links.artist).flatten(),
                    album: show_artwork.then_some(raw_links.album).flatten(),
                },
            })),
        }
    }

    /// The small picture `choice` asks for. The artist's picture is the first credited artist's,
    /// shown only when the provider's art is public and Discord can fetch it. While it is being
    /// asked for, when there is none, or when hidden details would give the artist away, the
    /// provider's badge stands in. An artist not yet asked about is left in `portrait`.
    fn badge(
        &mut self,
        choice: DiscordBadge,
        track: &Track,
        provider: Option<&dyn MusicProvider>,
        hidden: bool,
        cx: &App,
    ) -> Option<Badge> {
        let provider_badge = || {
            provider.map(|provider| Badge {
                image: provider.kind().to_owned(),
                text: provider.name().to_owned(),
            })
        };
        match choice {
            DiscordBadge::Off => None,
            DiscordBadge::Provider => provider_badge(),
            DiscordBadge::Sonata => Some(Badge {
                image: SONATA_KEY.to_owned(),
                text: SONATA.to_owned(),
            }),
            DiscordBadge::Artist => {
                let artist = (!hidden && provider.is_some_and(|provider| provider.public_art()))
                    .then(|| first_artist(track))
                    .flatten();
                let Some((id, name)) = artist else {
                    return provider_badge();
                };
                let picture = match self.portraits.read(cx).get(id) {
                    Some(picture) => picture.filter(|url| shareable(url)).map(str::to_owned),
                    None => {
                        self.portrait = Some(id.clone());
                        None
                    }
                };
                match picture {
                    Some(image) => Some(Badge {
                        image,
                        text: fit_text(name).unwrap_or_else(|| SONATA.to_owned()),
                    }),
                    None => provider_badge(),
                }
            }
        }
    }

    /// Cover art for the track. The provider's own art is used only when it is public, since
    /// Discord fetches the image through its own proxy, so a path on disk is unreachable and a
    /// self-hosted url would hand over the credentials that fetch it. Without it, the cover is
    /// the provider's own one or the local file's uploaded to a temporary public host when
    /// `upload` allows, since nothing else is sure to be the same picture. Otherwise, or when the
    /// upload failed, it is one found by name when `lookup` allows, and a url past Discord's length
    /// limit is skipped in favour of that lookup. A search or upload not yet
    /// made is left in `wanted` for `look_up`.
    fn artwork(
        &mut self,
        track: &Track,
        public_art: bool,
        lookup: bool,
        upload: bool,
        cx: &App,
    ) -> Option<String> {
        let own = public_art
            .then(|| {
                track
                    .album_id
                    .as_ref()
                    .and_then(|album| self.cover.read(cx).large_for(album))
                    .map(str::to_owned)
                    .or_else(|| track.cover.as_deref().map(str::to_owned))
                    .filter(|cover| shareable(cover))
            })
            .flatten();
        if own.is_some() {
            return own;
        }
        if upload && let Some(cover) = self.own_upload(track, cx) {
            return cover;
        }
        if !lookup {
            return None;
        }

        let query = ArtworkQuery::for_track(track)?;
        match self.found.get(&query) {
            Some(found) => found.clone(),
            None if self.failed.as_ref() == Some(&query) => None,
            None => {
                self.wanted = Some(Wanted::Search(query));
                None
            }
        }
    }

    /// Returns an uploaded cover and records its expiration, or queues an upload and returns
    /// `Some(None)`. A missing source or failed upload returns `None` for artwork lookup.
    fn own_upload(&mut self, track: &Track, cx: &App) -> Option<Option<String>> {
        // a provider url or a local file, neither of which leaves the machine, only the picture
        let album_cover = track
            .album_id
            .as_ref()
            .and_then(|album| self.cover.read(cx).large_for(album))
            .map(str::to_owned);
        let own_cover = track.cover.as_deref().map(str::to_owned);
        let source = match track.id.as_ref().is_some_and(TrackId::is_local) {
            true => own_cover,
            false => album_cover.or(own_cover),
        }
        .filter(|source| {
            ["https://", "http://", "file://"]
                .iter()
                .any(|scheme| source.starts_with(scheme))
        })?;
        let settings = self.settings.read(cx);
        // No official cover server is configured; without a custom address no cover leaves the machine.
        let server = Some(settings.discord_cover_server().trim())
            .filter(|server| !server.is_empty())?
            .to_owned();
        // an upload belongs to the server that took it and the picture it came from, since
        // tracks of one album may each carry their own art
        let key = format!("{server}\n{source}");
        if let Some((url, at)) = self.uploaded.get(&key)
            && at.elapsed() < UPLOAD_FRESH
        {
            self.upload_expires_at = Some(*at + UPLOAD_FRESH);
            return Some(Some(url.clone()));
        }
        if self.upload_failed.as_ref() == Some(&key) {
            return None;
        }
        self.wanted = Some(Wanted::Upload(Upload {
            key,
            source,
            server,
        }));
        Some(None)
    }
}

fn map_status(status: DiscordRpcStatus) -> DiscordStatus {
    match status {
        DiscordRpcStatus::Disabled => DiscordStatus::Off,
        DiscordRpcStatus::NotSignedIn | DiscordRpcStatus::Disconnected => DiscordStatus::NotSignedIn,
        DiscordRpcStatus::Authorizing => DiscordStatus::Authorizing,
        DiscordRpcStatus::Connecting => DiscordStatus::Connecting,
        DiscordRpcStatus::Connected { username } => DiscordStatus::Connected(username),
        DiscordRpcStatus::Reconnecting => DiscordStatus::Reconnecting,
        DiscordRpcStatus::AuthFailed => DiscordStatus::AuthFailed,
        DiscordRpcStatus::Error(msg) => DiscordStatus::Error(msg),
    }
}

/// Puts `value` under `key`, first letting another entry go once `map` holds `KEPT_COVERS`.
/// Which one goes does not matter, since any of them is only a lookup saved.
fn keep<K: Clone + Eq + Hash, V>(map: &mut HashMap<K, V>, key: K, value: V) {
    if map.len() >= KEPT_COVERS && !map.contains_key(&key) {
        let evicted = map.keys().next().cloned();
        if let Some(evicted) = evicted {
            map.remove(&evicted);
        }
    }
    map.insert(key, value);
}

/// Lets go of the uploads too old to show again, which `own_upload` would upload anew anyway.
fn drop_stale(uploaded: &mut HashMap<String, (String, Instant)>, now: Instant) {
    uploaded.retain(|_, (_, at)| now.saturating_duration_since(*at) < UPLOAD_FRESH);
}

/// Converts GPUI's `Shown` presence into a shared `sonata_runtime::discord::DiscordActivity`
/// ready for Discord Gateway v10 `op: 3` (with timestamps scaled to Unix milliseconds).
fn gateway_activity(shown: &Shown) -> Option<DiscordActivity> {
    let Shown::On(presence) = shown else {
        return None;
    };

    let activity_type = match presence.activity_type {
        DiscordActivityType::Listening => 2,
        DiscordActivityType::Playing => 0,
        DiscordActivityType::Watching => 3,
        DiscordActivityType::Competing => 5,
    };
    let status_display_type = match presence.display_type {
        DiscordDisplayType::Name => 0,
        DiscordDisplayType::State if presence.state.is_some() => 1,
        DiscordDisplayType::Details => 2,
        DiscordDisplayType::State => 0,
    };
    let assets = if presence.image.is_some()
        || presence.image_text.is_some()
        || presence.badge.is_some()
    {
        Some(DiscordAssets {
            large_image: presence.image.clone(),
            large_text: presence.image_text.clone(),
            small_image: presence.badge.as_ref().map(|b| b.image.clone()),
            small_text: presence.badge.as_ref().map(|b| b.text.clone()),
        })
    } else {
        None
    };
    let buttons = presence
        .buttons
        .as_deref()
        .unwrap_or(&[])
        .iter()
        .map(|b| DiscordButton {
            label: b.label.clone(),
            url: b.url.clone(),
        })
        .collect();
    let timestamps = presence.started_at.map(|start_s| DiscordTimestamps {
        start: start_s.saturating_mul(1000),
        end: presence.ends_at.map(|end_s| end_s.saturating_mul(1000)),
    });

    Some(DiscordActivity {
        name: presence.listening.clone(),
        activity_type,
        details: Some(presence.details.clone()),
        state: presence.state.clone(),
        timestamps,
        assets,
        buttons,
        status_display_type: Some(status_display_type),
        instance: Some(false),
    })
}

/// Always emits both mandatory buttons: "Listen on <Platform>" and "Get Sonata".
fn buttons(
    session: &Session,
    provider: Option<&dyn MusicProvider>,
    track: &Track,
    hidden: bool,
) -> Vec<Button> {
    let (platform_name, url) = platform_button(session, provider, track, hidden);
    vec![
        Button {
            label: fit_button_label(&format!("Listen on {platform_name}")),
            url,
        },
        Button {
            label: "Get Sonata".to_string(),
            url: SONATA_URL.to_string(),
        },
    ]
}

fn platform_button(
    session: &Session,
    provider: Option<&dyn MusicProvider>,
    track: &Track,
    hidden: bool,
) -> (&'static str, String) {
    let fallback_slug = session
        .provider_slug()
        .filter(|slug| is_public_platform(slug))
        .unwrap_or("youtube");

    if hidden {
        let slug = provider
            .map(MusicProvider::slug)
            .filter(|slug| is_public_platform(slug))
            .unwrap_or(fallback_slug);
        return (platform_display_name(slug), platform_home_url(slug).to_owned());
    }

    if track
        .id
        .as_ref()
        .is_some_and(|id| Shelf::of_track(id) == Shelf::Streaming)
        && let Some((provider, id)) = provider.zip(track.provider_id())
        && let Some(url) = session
            .client_of(Shelf::Streaming)
            .and_then(|client| client.share_url(MediaKind::Track, id))
            .filter(|url| button_url_ok(url))
    {
        return (provider.name(), url);
    }

    let slug = provider
        .map(MusicProvider::slug)
        .filter(|slug| is_public_platform(slug))
        .unwrap_or(fallback_slug);
    let url = platform_search_url(slug, track)
        .filter(|url| button_url_ok(url))
        .unwrap_or_else(|| platform_home_url(slug).to_owned());
    (platform_display_name(slug), url)
}

fn is_public_platform(slug: &str) -> bool {
    matches!(slug, "youtube" | "deezer" | "tidal" | "qobuz")
}

fn platform_display_name(slug: &str) -> &'static str {
    match slug {
        "deezer" => "Deezer",
        "tidal" => "Tidal",
        "qobuz" => "Qobuz",
        _ => "YouTube Music",
    }
}

fn platform_home_url(slug: &str) -> &'static str {
    match slug {
        "deezer" => "https://www.deezer.com",
        "tidal" => "https://listen.tidal.com",
        "qobuz" => "https://play.qobuz.com",
        _ => "https://music.youtube.com",
    }
}

fn platform_search_url(slug: &str, track: &Track) -> Option<String> {
    let query = [track.artists.trim(), track.name.trim()]
        .into_iter()
        .filter(|part| !part.is_empty())
        .collect::<Vec<_>>()
        .join(" ");
    if query.is_empty() {
        return None;
    }
    let encoded = percent_encode_query(&query);
    let url = match slug {
        "deezer" => format!("https://www.deezer.com/search/{encoded}"),
        "tidal" => format!("https://listen.tidal.com/search?q={encoded}"),
        "qobuz" => format!("https://play.qobuz.com/search/{encoded}"),
        _ => format!("https://music.youtube.com/search?q={encoded}"),
    };
    Some(url)
}

fn percent_encode_query(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    for byte in raw.bytes() {
        if byte.is_ascii_alphanumeric() || matches!(byte, b'-' | b'_' | b'.' | b'~') {
            out.push(byte as char);
        } else if byte == b' ' {
            out.push_str("%20");
        } else {
            out.push('%');
            out.push(hex_digit(byte >> 4));
            out.push(hex_digit(byte & 0x0f));
        }
    }
    out
}

fn hex_digit(nibble: u8) -> char {
    match nibble {
        0..=9 => (b'0' + nibble) as char,
        _ => (b'A' + (nibble - 10)) as char,
    }
}

fn button_url_ok(url: &str) -> bool {
    url.starts_with("https://") && url.len() <= MAX_BUTTON_URL_BYTES
}

fn fit_button_label(value: &str) -> String {
    let mut units = 0;
    let mut fitted = String::new();
    for ch in value.trim().chars() {
        units += ch.len_utf16();
        if units > MAX_BUTTON_LABEL_UTF16_UNITS {
            break;
        }
        fitted.push(ch);
    }
    let mut fitted = fitted.trim_end().to_owned();
    if fitted.chars().count() == 1 {
        fitted.push('\u{a0}');
    }
    fitted
}

/// The pages behind the status lines, for a song of a public streaming service. A song of the
/// listener's own server or a file gets none, since its page means nothing to anyone else, and a
/// link Discord would refuse is left out rather than losing the whole status.
fn links(session: &Session, track: &Track) -> Links {
    if !track
        .id
        .as_ref()
        .is_some_and(|id| Shelf::of_track(id) == Shelf::Streaming)
    {
        return Links::default();
    }
    let Some(id) = track.provider_id() else {
        return Links::default();
    };
    let Some(client) = session
        .client_of(Shelf::Streaming)
        .filter(|_| session.features_of(Shelf::Streaming).has::<PublicService>())
    else {
        return Links::default();
    };
    let page = |kind: MediaKind, id: &str| client.share_url(kind, id).filter(|url| linkable(url));
    Links {
        track: page(MediaKind::Track, id),
        artist: first_artist(track)
            .and_then(|(artist, _)| page(MediaKind::Artist, artist.as_str())),
        album: track
            .album_id
            .as_ref()
            .filter(|album| !album.is_empty())
            .and_then(|album| page(MediaKind::Album, album.as_str())),
    }
}

/// Whether Discord takes `url` as the link of a status line or picture.
fn linkable(url: &str) -> bool {
    url.starts_with("https://") && url.encode_utf16().count() <= MAX_LINK_UTF16_UNITS
}

/// The id and name of the track's first credited artist that has an artist page.
fn first_artist(track: &Track) -> Option<(&ItemId, &str)> {
    track
        .artist_refs
        .iter()
        .filter(|artist| !artist.channel)
        .find_map(|artist| Some((artist.id.as_ref()?, artist.name.as_str())))
}

/// Whether Discord can show the image at `url`: it fetches only https, and refuses a url past
/// its length limit.
fn shareable(url: &str) -> bool {
    url.starts_with("https://") && url.encode_utf16().count() <= MAX_IMAGE_UTF16_UNITS
}

/// What the status calls itself for `name`, or `None` to leave Discord's own name, which is
/// Sonata. `provider` is what the provider the track came from calls listening to it. A value
/// the track leaves empty, such as an album artist the provider does not name, says Music
/// rather than borrowing another field.
fn listening(name: DiscordName, track: &Track, provider: &str) -> Option<String> {
    let music = || Some(MUSIC.to_owned());
    match name {
        DiscordName::Sonata => None,
        DiscordName::Provider => Some(provider.to_owned()),
        DiscordName::Music => music(),
        DiscordName::Title => fit_text(&track.name).or_else(music),
        DiscordName::Artist => fit_text(&track.artists).or_else(music),
        DiscordName::AlbumArtist => fit_text(&track.album_artist).or_else(music),
        DiscordName::ArtistTitle => {
            let artists = track.artists.trim();
            let title = track.name.trim();
            fit_text(&match (artists.is_empty(), title.is_empty()) {
                (false, false) => format!("{artists} - {title}"),
                (false, true) => artists.to_owned(),
                (true, false) => title.to_owned(),
                (true, true) => MUSIC.to_owned(),
            })
        }
    }
}

/// What the status says when the track is deliberately left out of it.
fn anonymous_details() -> String {
    let text = "Listening to music".to_string();
    fit_text(&text).unwrap_or(text)
}

/// Cuts a value to what Discord accepts in a text field, or drops it if nothing is left.
/// A lone character is padded with a non-breaking space, which Discord counts as the second
/// unit it insists on and draws as nothing.
fn fit_text(value: &str) -> Option<String> {
    let mut units = 0;
    let mut fitted = String::new();
    for character in value.trim().chars() {
        units += character.len_utf16();
        if units > MAX_TEXT_UTF16_UNITS {
            break;
        }
        fitted.push(character);
    }

    let mut fitted = fitted.trim_end().to_owned();
    match fitted.chars().count() {
        0 => None,
        1 => {
            fitted.push('\u{a0}');
            Some(fitted)
        }
        _ => Some(fitted),
    }
}

fn unix_time() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs() as i64
}

#[cfg(test)]
mod tests {
    use super::*;

    fn track(artists: &str, album_artist: &str) -> Track {
        Track {
            name: "Blue Monday".to_owned(),
            artists: artists.into(),
            album_artist: album_artist.into(),
            ..Default::default()
        }
    }

    #[test]
    fn the_album_artist_names_the_status() {
        let track = track("New Order, Arthur Baker", "New Order");
        let name = listening(DiscordName::AlbumArtist, &track, "Spotify");
        assert_eq!(name.as_deref(), Some("New Order"));
    }

    #[test]
    fn a_missing_album_artist_says_music_rather_than_the_track_artists() {
        let track = track("New Order, Arthur Baker", "  ");
        let name = listening(DiscordName::AlbumArtist, &track, "Spotify");
        assert_eq!(name.as_deref(), Some(MUSIC));
    }

    #[test]
    fn the_track_artists_still_name_the_status() {
        let track = track("New Order, Arthur Baker", "New Order");
        let name = listening(DiscordName::Artist, &track, "Spotify");
        assert_eq!(name.as_deref(), Some("New Order, Arthur Baker"));
        let both = listening(DiscordName::ArtistTitle, &track, "Spotify");
        assert_eq!(
            both.as_deref(),
            Some("New Order, Arthur Baker - Blue Monday")
        );
    }

    #[test]
    fn platform_search_and_button_limits_hold() {
        let track = track("Daft Punk", "Daft Punk");
        for slug in ["youtube", "deezer", "tidal", "qobuz"] {
            let url = platform_search_url(slug, &track).expect("search url");
            assert!(button_url_ok(&url), "{slug}: {url}");
            let label = fit_button_label(&format!("Listen on {}", platform_display_name(slug)));
            assert!(label.encode_utf16().count() <= MAX_BUTTON_LABEL_UTF16_UNITS);
            assert!(button_url_ok(platform_home_url(slug)));
        }
        assert!(fit_button_label("A".repeat(80).as_str()).encode_utf16().count() <= 32);
    }

    #[test]
    fn activity_maps_granular_fields_and_keeps_two_buttons() {
        let shown = Shown::On(Box::new(Presence {
            activity_type: DiscordActivityType::Watching,
            display_type: DiscordDisplayType::State,
            listening: Some("Sonata".to_owned()),
            badge: None,
            details: "Blue Monday".to_owned(),
            state: None,
            image: None,
            image_text: Some("Power, Corruption & Lies".to_owned()),
            started_at: Some(1_700_000_000),
            ends_at: None,
            buttons: Some(vec![
                Button {
                    label: "Listen on Deezer".to_owned(),
                    url: "https://www.deezer.com/track/1".to_owned(),
                },
                Button {
                    label: "Get Sonata".to_owned(),
                    url: SONATA_URL.to_owned(),
                },
            ]),
            links: Links::default(),
        }));
        let act = gateway_activity(&shown).expect("activity");
        let value =
            sonata_runtime::discord::build_gateway_presence_payload(Some(&act), None, "online");
        let entry = &value["d"]["activities"][0];
        assert_eq!(entry["type"], 3);
        assert_eq!(entry["status_display_type"], 0);
        assert_eq!(entry["details"], "Blue Monday");
        assert!(entry.get("state").is_none());
        assert_eq!(entry["assets"]["large_text"], "Power, Corruption & Lies");
        assert!(entry["assets"].get("large_image").is_none());
        assert_eq!(entry["timestamps"]["start"], 1_700_000_000_000i64);
        assert!(entry["timestamps"].get("end").is_none());
        assert_eq!(entry["buttons"].as_array().map(Vec::len), Some(2));
        assert_eq!(entry["buttons"][0], "Listen on Deezer");
        assert_eq!(entry["buttons"][1], "Get Sonata");
        assert_eq!(entry["metadata"]["button_urls"][1], SONATA_URL);
    }

    #[test]
    fn status_display_type_uses_state_or_details_when_present() {
        let shown = Shown::On(Box::new(Presence {
            activity_type: DiscordActivityType::Listening,
            display_type: DiscordDisplayType::Details,
            listening: None,
            badge: None,
            details: "Midnight City".to_owned(),
            state: Some("M83".to_owned()),
            image: Some("https://cdn-images.dzcdn.net/cover.jpg".to_owned()),
            image_text: None,
            started_at: Some(1_700_000_000),
            ends_at: Some(1_700_000_240),
            buttons: Some(vec![
                Button {
                    label: "Listen on YouTube Music".to_owned(),
                    url: "https://music.youtube.com".to_owned(),
                },
                Button {
                    label: "Get Sonata".to_owned(),
                    url: SONATA_URL.to_owned(),
                },
            ]),
            links: Links::default(),
        }));
        let act = gateway_activity(&shown).expect("activity");
        let value = sonata_runtime::discord::build_gateway_presence_payload(
            Some(&act),
            Some("mp:external/cover.jpg"),
            "online",
        );
        let entry = &value["d"]["activities"][0];
        assert_eq!(entry["type"], 2);
        assert_eq!(entry["status_display_type"], 2);
        assert_eq!(entry["timestamps"]["end"], 1_700_000_240_000i64);
        assert_eq!(entry["assets"]["large_image"], "mp:external/cover.jpg");
        assert_eq!(entry["buttons"].as_array().map(Vec::len), Some(2));
    }
}
