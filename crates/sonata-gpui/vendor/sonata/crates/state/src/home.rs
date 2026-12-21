use std::collections::HashSet;
use std::rc::Rc;
use std::sync::Arc;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use gpui::{App, Context, Entity, Task};
use music::features::EditorsPicks;
use music::{
    Album, GenreDetail, GenreItem, GenreSection, HomeFeed, ItemId, MusicApi, SectionLink, Track,
    TrackId,
};
use serde::{Deserialize, Serialize};

use crate::releases::account;
use crate::{
    Io, Library, LibraryPart, LibraryState, ModelAnalysisUpdated, Network, Releases, Session,
    SessionEvent, Shelf, Sonata, SonataModelKind, UserTasteProfile, join,
};

const GROUP_SIZE: usize = 10;
const LIMIT: usize = GROUP_SIZE * 3;
/// How long to wait before asking for the feed again after nothing of it arrived, per try;
/// a provider that answers 503 for a moment is usually back by the second one.
const RETRIES: [Duration; 3] = [
    Duration::from_secs(3),
    Duration::from_secs(10),
    Duration::from_secs(30),
];

/// How many rows Quick picks holds at most: the provider's own recent items first, then its
/// picks up to here.
const PICKS_LIMIT: usize = 30;

/// How many of the provider's recent items lead Quick picks at most, whatever the provider
/// lists.
const RECENT_LIMIT: usize = 10;

/// How many cards a shelf holds that Sonata adds to the provider's feed.
const ADDED_LIMIT: usize = 20;

/// Where an added shelf goes when the feed has no shelf to follow: after the provider's first.
const ADDED_PLACE: usize = 1;

/// How long the stored editors' picks stand in for the provider's own at the start of a run.
const KEEP_EDITORS: Duration = Duration::from_secs(7 * 24 * 60 * 60);

/// The Fluent keys the added shelves are titled with, the names of the pages they open.
const RELEASES_TITLE: &str = "nav-releases";
const EDITORS_TITLE: &str = "nav-new";
const MADE_FOR_YOU_TITLE: &str = "home-made-for-you";
const MIX_CANDIDATE_CAP: usize = 2_500;

type MixSignature = (Shelf, usize, bool, usize, i64, i64);

pub struct Home {
    library: Entity<Library>,
    session: Entity<Session>,
    io: Io,
    /// What the provider listed as played lately, as it came.
    recent: Rc<Vec<GenreItem>>,
    /// The tracks that follow the recent ones: the provider's Quick picks, or a mix from the
    /// library when the provider has none.
    picks: Rc<Vec<Track>>,
    /// True when `picks` came from the provider's own home feed rather than the local fallback.
    picks_from_provider: bool,
    /// `recent` and then `picks`, up to `PICKS_LIMIT`, which is what the page draws as Quick
    /// picks.
    quick_picks: Rc<Vec<GenreItem>>,
    picks_seed: u64,
    /// The provider's shelves, as its feed listed them.
    sections: Rc<Vec<GenreSection>>,
    /// Personalized shelves generated from `MixEngine` + Motif v2 embeddings.
    personalized_sections: Rc<Vec<GenreSection>>,
    /// Latest persisted user taste profile loaded from `StatsDb`.
    taste_profile: Option<UserTasteProfile>,
    /// `sections` with the shelves Sonata adds among them, which is what the page draws.
    page: Rc<Vec<GenreSection>>,
    releases: Entity<Releases>,
    /// The newest releases last put on the page, to tell when the feed of them lists others.
    released: Rc<Vec<Album>>,
    /// The shelf of editors' picks: the stored one until the provider's page of them answers.
    editors: Option<GenreSection>,
    cache: storage::Cache,
    /// Reads the editors' picks.
    picking: Option<Task<()>>,
    /// Whether the last read of the editors' picks failed, so the next load reads them again.
    unpicked: bool,
    feeding: bool,
    /// Why the last fetch brought nothing, kept until a lot lands.
    error: Option<String>,
    /// How many fetches have ended with no feed at all since the last sign-in.
    failures: usize,
    /// Whether the home page is on screen. While it is, a lot may add to the page but never
    /// change what is already drawn, so nothing jumps under the user's eyes.
    visible: bool,
    /// The last lot that would have changed something on screen, kept whole for the moment
    /// the page is out of sight.
    pending: Option<HomeFeed>,
    task: Option<Task<()>>,
    naming: Option<Task<()>>,
    mix_task: Option<Task<()>>,
    mix_signature: Option<MixSignature>,
    last_motif_enabled: bool,
}

/// The shelf of editors' picks as `cache.sqlite` keeps it.
#[derive(Serialize, Deserialize)]
struct Stored {
    saved: u64,
    shelf: GenreSection,
}

impl Home {
    pub fn new(
        library: Entity<Library>,
        session: Entity<Session>,
        releases: Entity<Releases>,
        io: Io,
        cx: &mut Context<Self>,
    ) -> Self {
        let picks_seed = fastrand::u64(..);

        cx.subscribe(&session, |this, _, event, cx| match event {
            SessionEvent::SignedIn => this.reload(cx),
            SessionEvent::SignedOut => {
                this.clear();
                cx.notify();
            }
            SessionEvent::LocalChanged => {
                if this.is_local(cx) {
                    this.reload(cx);
                }
            }
            SessionEvent::Reconnected | SessionEvent::WentOffline => {}
        })
        .detach();

        cx.observe(&library, |this, _, cx| this.mix(cx)).detach();
        cx.observe(&releases, |this, releases, cx| {
            let latest = releases.read(cx).latest();
            if Rc::ptr_eq(&latest, &this.released) {
                return;
            }
            this.released = latest;
            this.compose();
            cx.notify();
        })
        .detach();
        // A restore that ends offline sends no event of its own, and Quick picks wait for it.
        cx.observe(&session, |this, _, cx| {
            this.mix(cx);
            cx.notify();
        })
        .detach();

        let last_motif_enabled = if cx.has_global::<Sonata>() {
            let sonata = Sonata::global(cx);
            let analyzer = sonata.model_analyzer.clone();
            let settings = sonata.settings.clone();
            let motif_on = settings.read(cx).ai_motif_enabled();
            cx.subscribe(&analyzer, |this, _, event: &ModelAnalysisUpdated, cx| {
                if event.kind == SonataModelKind::Motif {
                    this.mix(cx);
                }
            })
            .detach();
            cx.observe(&settings, |this, settings, cx| {
                let on = settings.read(cx).ai_motif_enabled();
                if this.last_motif_enabled != on {
                    this.last_motif_enabled = on;
                    this.mix_signature = None;
                    if !on {
                        this.personalized_sections = Rc::new(Vec::new());
                        this.compose();
                        cx.notify();
                    } else {
                        this.mix(cx);
                    }
                }
            })
            .detach();
            motif_on
        } else {
            false
        };

        let mut home = Self {
            library,
            session,
            io,
            recent: Rc::new(Vec::new()),
            picks: Rc::new(Vec::new()),
            picks_from_provider: false,
            quick_picks: Rc::new(Vec::new()),
            picks_seed,
            sections: Rc::new(Vec::new()),
            personalized_sections: Rc::new(Vec::new()),
            taste_profile: None,
            page: Rc::new(Vec::new()),
            releases,
            released: Rc::new(Vec::new()),
            editors: None,
            cache: storage::Cache::standard(),
            picking: None,
            unpicked: false,
            feeding: false,
            error: None,
            failures: 0,
            visible: false,
            pending: None,
            task: None,
            naming: None,
            mix_task: None,
            mix_signature: None,
            last_motif_enabled,
        };
        home.feed(cx);
        home
    }

    /// The shelves the page draws: the provider's, and among them the new releases and the
    /// editors' picks where the provider has those pages but no shelf of its own for them.
    pub fn sections(&self) -> Rc<Vec<GenreSection>> {
        self.page.clone()
    }

    pub fn personalized_sections(&self) -> Rc<Vec<GenreSection>> {
        self.personalized_sections.clone()
    }

    pub fn taste_profile(&self) -> Option<&UserTasteProfile> {
        self.taste_profile.as_ref()
    }

    pub fn is_feeding(&self) -> bool {
        self.feeding
    }

    /// Why the page is empty, when the feed failed rather than came back empty. Nothing while
    /// a fetch is in flight or the page has anything to draw, Quick picks mixed from the library
    /// included, so the failure only shows where there is nothing else.
    pub fn error(&self) -> Option<&str> {
        match self.feeding || !self.sections.is_empty() || !self.quick_picks.is_empty() {
            true => None,
            false => self.error.as_deref(),
        }
    }

    /// Asks for the feed again after a failure, with the pauses between tries started over.
    pub fn retry(&mut self, cx: &mut Context<Self>) {
        self.failures = 0;
        self.task = None;
        self.feed(cx);
    }

    fn client(&self, cx: &App) -> Option<Arc<dyn MusicApi>> {
        self.session.read(cx).browsing_client()
    }

    fn shelf(&self, cx: &App) -> Shelf {
        self.session.read(cx).primary_shelf()
    }

    pub fn is_local(&self, cx: &App) -> bool {
        self.shelf(cx) == Shelf::Local
    }

    fn clear(&mut self) {
        self.task = None;
        self.naming = None;
        self.mix_task = None;
        self.mix_signature = None;
        self.picking = None;
        self.unpicked = false;
        self.recent = Rc::new(Vec::new());
        self.picks = Rc::new(Vec::new());
        self.picks_from_provider = false;
        self.quick_picks = Rc::new(Vec::new());
        self.sections = Rc::new(Vec::new());
        self.personalized_sections = Rc::new(Vec::new());
        self.taste_profile = None;
        self.page = Rc::new(Vec::new());
        self.editors = None;
        self.feeding = false;
        self.error = None;
        self.failures = 0;
        self.pending = None;
    }

    /// Drops the feed and asks the provider for it again, showing the loading shelves meanwhile.
    pub fn reload(&mut self, cx: &mut Context<Self>) {
        self.clear();
        self.feed(cx);
        cx.notify();
    }

    /// Fetches the feed again and refreshes the library it mixes Quick picks from. Local folders
    /// are rescanned first, so files added outside Sonata appear too.
    pub fn refresh(&mut self, cx: &mut Context<Self>) {
        let shelf = self.shelf(cx);
        self.library.update(cx, |library, cx| match shelf.local() {
            true => library.reload(shelf, cx),
            false => library.refresh(shelf, cx),
        });
        self.reload(cx);
    }

    pub fn feed(&mut self, cx: &mut Context<Self>) {
        if self.feeding || !self.sections.is_empty() {
            return;
        }
        let Some(client) = self.client(cx) else {
            return;
        };

        self.feeding = true;
        self.error = None;
        self.pick(cx);
        self.released = self.releases.update(cx, |releases, cx| {
            releases.peek(cx);
            releases.latest()
        });
        let io = self.io.clone();
        self.task = Some(cx.spawn(async move |this, cx| {
            let opened = join(io.spawn(async move { client.home_paged().await })).await;
            let mut feed = match opened {
                Ok(feed) => feed,
                Err(error) => {
                    log::warn!("home: cannot load the feed: {error:#}");
                    this.update(cx, |this, cx| {
                        this.error = Some(crate::blamed(&error, cx));
                        this.fed(cx);
                    })
                    .ok();
                    return;
                }
            };

            // Every lot is the whole feed so far, so each one replaces the last on the page.
            while let Some(lot) = feed.recv().await {
                let landed = this.update(cx, |this, cx| {
                    match lot {
                        Ok(feed) => this.land(feed, cx),
                        Err(error) => {
                            log::warn!("home: cannot load the feed: {error:#}");
                            this.error = Some(crate::blamed(&error, cx));
                        }
                    }
                    cx.notify();
                });
                if landed.is_err() {
                    return;
                }
            }
            this.update(cx, |this, cx| this.fed(cx)).ok();
        }));
    }

    /// Puts a lot on the page. With the page in view only what is missing lands: a shelf
    /// already drawn keeps its rows even when the lot has other ones for it, Quick picks may
    /// only grow at their end, and the lot is kept whole to land once the page is out of
    /// sight. Out of sight, the lot lands as it is.
    fn land(&mut self, feed: HomeFeed, cx: &mut Context<Self>) {
        self.error = None;
        Network::reached(cx);
        if !self.visible {
            self.pending = None;
            self.take(feed, cx);
            return;
        }

        let mut held = false;
        let mut sections = pruned(&feed.sections);
        for section in &mut sections {
            let shown = self
                .sections
                .iter()
                .find(|shown| shown.title == section.title);
            if let Some(shown) = shown.filter(|shown| shown.items != section.items) {
                *section = shown.clone();
                held = true;
            }
        }
        let grown = feed.listen_again.starts_with(&self.recent);
        let listen_again = match grown {
            true => feed.listen_again.clone(),
            false => self.recent.as_ref().clone(),
        };
        let quick_picks = feed
            .quick_picks
            .clone()
            .filter(|picks| picks.starts_with(&self.picks));
        held |= !grown || (feed.quick_picks.is_some() && quick_picks.is_none());

        self.pending = held.then_some(feed);
        self.take(
            HomeFeed {
                listen_again,
                quick_picks,
                sections,
            },
            cx,
        );
    }

    /// Puts a lot on the page as it is.
    fn take(&mut self, feed: HomeFeed, cx: &mut Context<Self>) {
        let mut recent = feed.listen_again;
        recent.truncate(RECENT_LIMIT);
        self.recent = Rc::new(recent);
        if let Some(quick_picks) = feed.quick_picks {
            self.picks = Rc::new(quick_picks);
            self.picks_from_provider = true;
        }
        self.merge();
        self.sections = Rc::new(pruned(&feed.sections));
        self.compose();
        self.name_playlists(feed.sections, cx);
    }

    /// Reads the editors' picks for a shelf of them, where the provider has such a page: the
    /// ones stored by an earlier run at once, then the provider's, which take their place and
    /// are stored for the next run.
    fn pick(&mut self, cx: &mut Context<Self>) {
        if self.picking.is_some() && !self.unpicked {
            return;
        }
        let session = self.session.read(cx);
        if session.local_only() {
            return;
        }
        let picks = session
            .features_of(Shelf::Streaming)
            .get::<dyn EditorsPicks>();
        let (Some(picks), Some(slug), Some(account)) =
            (picks, session.provider_slug(), account(session))
        else {
            return;
        };
        let key = editors_key(slug, &account);
        self.unpicked = false;

        let io = self.io.clone();
        let cache = self.cache.clone();
        self.picking = Some(cx.spawn(async move |this, cx| {
            let stored = {
                let cache = cache.clone();
                let key = key.clone();
                io.spawn_blocking(move || remembered(&cache, &key)).await
            };
            if let Ok(Some(shelf)) = stored {
                let kept = this.update(cx, |this, cx| {
                    this.editors = Some(shelf);
                    this.compose();
                    cx.notify();
                });
                if kept.is_err() {
                    return;
                }
            }

            let read = join(io.spawn(async move { picks.editors_picks().await })).await;
            let shelf = match read {
                Ok(detail) => editors_shelf(detail),
                Err(error) => {
                    log::warn!("home: cannot load the editors' picks: {error:#}");
                    this.update(cx, |this, _| this.unpicked = true).ok();
                    return;
                }
            };
            if let Some(shelf) = shelf.clone() {
                io.spawn_blocking(move || remember(&cache, &key, shelf))
                    .await
                    .ok();
            }
            this.update(cx, |this, cx| {
                this.editors = shelf;
                this.compose();
                cx.notify();
            })
            .ok();
        }));
    }

    /// Rebuilds what the page draws: the provider's shelves, with the new releases and the
    /// editors' picks among them unless the provider has a shelf of its own that opens their
    /// page. With the page in view a shelf already drawn stays where it is with the cards it
    /// has, and one that only arrives now goes to the end, so nothing moves under the
    /// listener's eyes, and one whose cards are gone stays as it was drawn. Out of sight each
    /// goes to its place near the top. While the feed is still on its way and has brought no
    /// shelf yet, the added ones wait for it rather than be pushed aside when it lands.
    fn compose(&mut self) {
        let mut page = self.sections.as_ref().clone();
        if page.is_empty() && (self.feeding || self.recent.is_empty()) {
            if !self.personalized_sections.is_empty() {
                page.extend(self.personalized_sections.iter().cloned());
            }
            self.page = Rc::new(page);
            return;
        }
        let held = self.visible && !self.page.is_empty();
        let releases = (!self.released.is_empty()).then(|| GenreSection {
            title: RELEASES_TITLE.to_owned(),
            items: self
                .released
                .iter()
                .take(ADDED_LIMIT)
                .cloned()
                .map(GenreItem::Album)
                .collect(),
            more: Some(SectionLink::Releases),
        });

        let drawn = |link: &SectionLink| {
            self.page
                .iter()
                .position(|section| section.more.as_ref() == Some(link))
                .filter(|_| held)
        };
        // The drawn ones go back first and from the top down, so each lands where it was.
        let mut added = [
            (SectionLink::Releases, releases),
            (SectionLink::Picks, self.editors.clone()),
        ]
        .map(|(link, added)| (drawn(&link), link, added));
        added.sort_by_key(|(drawn, ..)| drawn.unwrap_or(usize::MAX));
        for (drawn, link, added) in added {
            let link = Some(link);
            if page.iter().any(|section| section.more == link) {
                continue;
            }
            match (drawn, added) {
                (Some(at), _) => page.insert(at.min(page.len()), self.page[at].clone()),
                (None, None) => {}
                (None, Some(added)) if held => page.push(added),
                (None, Some(added)) => {
                    // The editors' picks follow the new releases, whichever of the two put
                    // that shelf on the page.
                    let at = page
                        .iter()
                        .position(|section| section.more == Some(SectionLink::Releases))
                        .map_or(ADDED_PLACE, |at| at + 1);
                    page.insert(at.min(page.len()), added);
                }
            }
        }
        if !self.personalized_sections.is_empty() {
            let insert_at = page
                .iter()
                .position(|section| section.more == Some(SectionLink::Picks))
                .or_else(|| {
                    page.iter()
                        .position(|section| section.more == Some(SectionLink::Releases))
                })
                .map_or(0, |at| at + 1);
            for (offset, section) in self.personalized_sections.iter().cloned().enumerate() {
                page.insert((insert_at + offset).min(page.len()), section);
            }
        }
        self.page = Rc::new(page);
    }

    /// Rebuilds what the page draws as Quick picks: the recent items, then the picks that are
    /// not among them already, up to `PICKS_LIMIT`.
    fn merge(&mut self) {
        let mut quick_picks = self.recent.as_ref().clone();
        let played: HashSet<&TrackId> = self
            .recent
            .iter()
            .filter_map(|item| match item {
                GenreItem::Track(track) => track.id.as_ref(),
                _ => None,
            })
            .collect();
        let room = PICKS_LIMIT.saturating_sub(quick_picks.len());
        let picks: Vec<GenreItem> = self
            .picks
            .iter()
            .filter(|track| track.id.as_ref().is_none_or(|id| !played.contains(id)))
            .take(room)
            .cloned()
            .map(GenreItem::Track)
            .collect();
        quick_picks.extend(picks);
        quick_picks.truncate(PICKS_LIMIT);
        self.quick_picks = Rc::new(quick_picks);
    }

    /// Tells the feed whether the home page is on screen. Leaving it lands whatever was held
    /// back while it was, so the page comes back changed rather than changing in view.
    pub fn set_visible(&mut self, visible: bool, cx: &mut Context<Self>) {
        self.visible = visible;
        if visible {
            return;
        }
        match self.pending.take() {
            Some(pending) => self.take(pending, cx),
            None => self.compose(),
        }
        cx.notify();
    }

    /// The end of a fetch. One that brought nothing is tried again after a `RETRIES` pause,
    /// since a provider's home is the kind of call that fails for a moment and then works.
    fn fed(&mut self, cx: &mut Context<Self>) {
        self.feeding = false;
        self.compose();
        self.mix(cx);
        if self.sections.is_empty() && self.recent.is_empty() {
            if let Some(&after) = RETRIES.get(self.failures) {
                self.failures += 1;
                self.task = Some(cx.spawn(async move |this, cx| {
                    cx.background_executor().timer(after).await;
                    this.update(cx, |this, cx| this.feed(cx)).ok();
                }));
            }
        } else {
            self.failures = 0;
        }
        // A feed with no shelf of new releases of its own gets one from the followed artists'
        // feed, which is then read again once it is half a day old.
        let arrived = !self.sections.is_empty() || !self.recent.is_empty();
        let lacking = arrived
            && !self
                .sections
                .iter()
                .any(|section| section.more == Some(SectionLink::Releases));
        if lacking {
            self.releases
                .update(cx, |releases, cx| releases.freshen(cx));
        }
        cx.notify();
    }

    fn name_playlists(&mut self, sections: Vec<GenreSection>, cx: &mut Context<Self>) {
        if !sections
            .iter()
            .any(|section| section.items.iter().any(blank))
        {
            return;
        }
        let Some(client) = self.client(cx) else {
            return;
        };

        let io = self.io.clone();
        self.naming = Some(cx.spawn(async move |this, cx| {
            let named = io
                .spawn(async move { client.name_home_playlists(sections).await })
                .await;
            let Ok(named) = named else {
                return;
            };

            this.update(cx, |this, cx| {
                this.sections = Rc::new(named);
                this.compose();
                cx.notify();
            })
            .ok();
        }));
    }

    /// What the page draws as Quick picks: what the provider listed as played lately, mixed,
    /// tracks beside albums, playlists and artists in the provider's own order, and after
    /// them the provider's picks, up to `PICKS_LIMIT` rows in all.
    pub fn quick_picks(&self) -> Rc<Vec<GenreItem>> {
        self.quick_picks.clone()
    }

    /// Whether Quick picks are still on their way: the account is still being restored, the
    /// feed is in flight and nothing of it has landed yet, or the library the picks would
    /// otherwise be mixed from is.
    pub fn is_loading(&self, cx: &App) -> bool {
        let shelf = self.shelf(cx);
        self.session.read(cx).is_pending()
            || (self.feeding && self.quick_picks.is_empty())
            || self.library.read(cx).loading(shelf, LibraryPart::Tracks)
    }

    /// Mixes picks from the library when the provider sent none, and builds Motif v2
    /// personalized mixes whenever enabled and `stats_db` is available (even when the provider
    /// already returned Quick picks).
    fn mix(&mut self, cx: &mut Context<Self>) {
        if self.feeding || self.session.read(cx).is_pending() {
            return;
        }
        let shelf = self.shelf(cx);
        let ready = matches!(self.library.read(cx).state(shelf), LibraryState::Ready(_));
        if self.picks.is_empty() && ready {
            self.picks = picks(&self.library, shelf, self.picks_seed, cx);
            self.picks_from_provider = false;
            self.merge();
            cx.notify();
        }

        if !cx.has_global::<Sonata>() {
            return;
        }
        let (motif_enabled, stats_db, cache_db) = {
            let sonata = Sonata::global(cx);
            (
                sonata.settings.read(cx).ai_motif_enabled(),
                sonata.stats_db.clone(),
                sonata.cache_db.clone(),
            )
        };
        let Some(stats_db) = stats_db else {
            return;
        };
        if !motif_enabled {
            return;
        }

        let mut seen = HashSet::new();
        let mut tracks = Vec::new();
        let mut liked_ids = HashSet::new();
        {
            let library = self.library.read(cx);
            if ready {
                for track in library.state(shelf).tracks() {
                    if let Some(ref id) = track.id {
                        let id_str = id.to_string();
                        if library.saved(id) {
                            liked_ids.insert(id_str.clone());
                        }
                        if seen.insert(id_str) {
                            tracks.push(track.clone());
                            if tracks.len() >= MIX_CANDIDATE_CAP {
                                break;
                            }
                        }
                    }
                }
            }
            if tracks.len() < MIX_CANDIDATE_CAP {
                for track in Sonata::global(cx).history.read(cx).tracks() {
                    if let Some(ref id) = track.id {
                        let id_str = id.to_string();
                        if library.saved(id) {
                            liked_ids.insert(id_str.clone());
                        }
                        if seen.insert(id_str) {
                            tracks.push(track.clone());
                            if tracks.len() >= MIX_CANDIDATE_CAP {
                                break;
                            }
                        }
                    }
                }
            }
        }
        if tracks.is_empty() {
            return;
        }
        let prev_sig = self.mix_signature;
        let scope_key = self
            .session
            .read(cx)
            .provider_slug()
            .unwrap_or("local")
            .to_owned();
        let io = self.io.clone();
        self.mix_task = Some(cx.spawn(async move |this, cx| {
            let built = io
                .spawn_blocking(move || {
                    let motif_count = cache_db
                        .as_deref()
                        .map(|db| db.count_model_analyses().0)
                        .unwrap_or(0);
                    let (max_event_id, feedback_updated_at) =
                        stats_db.current_history_watermark().unwrap_or((0, 0));
                    let sig: MixSignature = (
                        shelf,
                        tracks.len(),
                        motif_enabled,
                        motif_count as usize,
                        max_event_id,
                        feedback_updated_at,
                    );
                    if prev_sig == Some(sig) {
                        return None;
                    }
                    let personalized = build_personalized_picks(
                        &tracks,
                        &liked_ids,
                        &stats_db,
                        cache_db.as_deref(),
                        &scope_key,
                        motif_enabled,
                    );
                    let taste_profile = stats_db.load_user_taste_profile(&scope_key).ok().flatten();
                    Some((sig, personalized, taste_profile))
                })
                .await
                .ok()
                .flatten();
            let Some((sig, personalized, taste_profile)) = built else {
                return;
            };
            this.update(cx, |this, cx| {
                this.mix_signature = Some(sig);
                this.taste_profile = taste_profile;
                if let Some(personalized) = personalized
                    && !personalized.is_empty()
                {
                    let section = GenreSection {
                        title: MADE_FOR_YOU_TITLE.to_owned(),
                        items: personalized
                            .iter()
                            .take(ADDED_LIMIT)
                            .cloned()
                            .map(GenreItem::Track)
                            .collect(),
                        more: None,
                    };
                    this.personalized_sections = Rc::new(vec![section]);
                    if !this.picks_from_provider || this.picks.is_empty() {
                        this.picks = Rc::new(personalized);
                        this.merge();
                    }
                    this.compose();
                } else {
                    this.personalized_sections = Rc::new(Vec::new());
                    this.compose();
                }
                cx.notify();
            })
            .ok();
        }));
    }
}

fn blank(item: &GenreItem) -> bool {
    match item {
        GenreItem::Playlist(playlist) => playlist.name.is_empty(),
        _ => false,
    }
}

fn pruned(sections: &[GenreSection]) -> Vec<GenreSection> {
    sections
        .iter()
        .filter_map(|section| {
            let items: Vec<GenreItem> = section
                .items
                .iter()
                .filter(|item| !blank(item))
                .cloned()
                .collect();

            (!items.is_empty()).then(|| GenreSection {
                title: section.title.clone(),
                items,
                more: section.more.clone(),
            })
        })
        .collect()
}

/// The shelf of editors' picks a provider's page of them makes: what the page leads with, or
/// its first shelf when it leads with nothing. `None` for a page with neither.
fn editors_shelf(detail: GenreDetail) -> Option<GenreSection> {
    let mut items: Vec<GenreItem> = detail
        .featured
        .into_iter()
        .map(|featured| featured.item)
        .collect();
    if items.is_empty() {
        items = detail
            .sections
            .into_iter()
            .find(|section| !section.items.is_empty())?
            .items;
    }
    items.truncate(ADDED_LIMIT);

    Some(GenreSection {
        title: EDITORS_TITLE.to_owned(),
        items,
        more: Some(SectionLink::Picks),
    })
}

/// The shelf of editors' picks stored under `key` within `KEEP_EDITORS`. This blocks on
/// sqlite.
fn remembered(cache: &storage::Cache, key: &str) -> Option<GenreSection> {
    let stored = cache.read(key, |text| serde_json::from_str::<Stored>(text).ok());
    match stored {
        Ok(stored) => stored
            .flatten()
            .filter(|stored| now().saturating_sub(stored.saved) < KEEP_EDITORS.as_secs())
            .map(|stored| stored.shelf),
        Err(error) => {
            log::warn!("home: {error:#}");
            None
        }
    }
}

/// Stores the shelf of editors' picks under `key`, replacing the one kept before. This blocks
/// on sqlite.
fn remember(cache: &storage::Cache, key: &str, shelf: GenreSection) {
    let saved = now();
    let written = serde_json::to_string(&Stored { saved, shelf })
        .map_err(anyhow::Error::from)
        .and_then(|value| cache.write(key, &value, saved as i64));
    if let Err(error) = written {
        log::warn!("home: cannot store the editors' picks: {error:#}");
    }
}

/// Where the editors' picks of one account are kept. A provider picks them by the account's
/// country, so another account on the same provider never reads them.
fn editors_key(slug: &str, account: &str) -> String {
    format!("home-editors-v2/{slug}/{account}")
}

fn now() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs()
}

fn picks(library: &Entity<Library>, shelf: Shelf, seed: u64, cx: &App) -> Rc<Vec<Track>> {
    let tracks = library.read(cx).state(shelf).tracks();
    Rc::new(mixed_tracks(tracks, seed))
}

fn build_personalized_picks(
    tracks: &[Track],
    liked_track_ids: &HashSet<String>,
    stats_db: &sonata_core::stats::StatsDb,
    cache_db: Option<&sonata_core::cache::CacheDb>,
    scope_key: &str,
    motif_enabled: bool,
) -> Option<Vec<Track>> {
    use std::collections::HashMap;
    use sonata_core::mixes::{AcousticHint, MixBuildInput, MixEngine};
    use sonata_core::providers::{ProviderSource, Track as CoreTrack};
    use sonata_core::stats::canonical_track_key;

    let mut by_id: HashMap<String, Track> = HashMap::new();
    let mut candidates = Vec::new();
    let mut seen_ids = HashSet::new();
    let mut seen_keys = HashSet::new();
    let mut track_ids = Vec::new();
    let mut canonical_keys = Vec::new();
    let mut cover_url_by_track_id = HashMap::new();

    for track in tracks
        .iter()
        .filter(|t| t.playable && t.id.is_some())
        .take(MIX_CANDIDATE_CAP)
    {
        let Some(ref id) = track.id else { continue };
        let id_str = id.to_string();
        let canonical = canonical_track_key(&track.name, &track.artists);
        let source = if id.is_local() {
            ProviderSource::Extension
        } else {
            match scope_key.to_ascii_lowercase().as_str() {
                "youtube" | "ytm" => ProviderSource::YouTubeMusic,
                "tidal" | "tdl" => ProviderSource::Tidal,
                "qobuz" | "qbz" => ProviderSource::Qobuz,
                "deezer" | "dzr" => ProviderSource::Deezer,
                "spotify" | "spf" => ProviderSource::Spotify,
                other => ProviderSource::from_short_tag(other).unwrap_or(ProviderSource::YouTubeMusic),
            }
        };
        if let Some(ref cover) = track.cover {
            cover_url_by_track_id.insert(id_str.clone(), cover.to_string());
        }
        let liked = liked_track_ids.contains(&id_str);
        candidates.push(CoreTrack {
            id: id_str.clone(),
            title: track.name.clone(),
            artist: track.artists.to_string(),
            album: track.album.to_string(),
            duration_secs: (track.duration.as_secs() > 0).then_some(track.duration.as_secs()),
            thumbnail_url: track.cover.as_deref().map(str::to_owned),
            source,
            audio_badge: None,
            set_video_id: None,
            liked,
            album_id: track.album_id.as_ref().map(|a| a.to_string()),
            is_explicit: track.explicit,
        });
        if seen_ids.insert(id_str.clone()) {
            track_ids.push(id_str.clone());
        }
        if !canonical.is_empty() && seen_keys.insert(canonical.clone()) {
            canonical_keys.push(canonical);
        }
        by_id.insert(id_str, track.clone());
    }
    if candidates.is_empty() {
        return None;
    }

    if let Ok(events) = stats_db.query_play_events_for_mixes(MIX_CANDIDATE_CAP) {
        for ev in events {
            if !ev.track_id.is_empty() && seen_ids.insert(ev.track_id.clone()) {
                track_ids.push(ev.track_id);
            }
            if !ev.canonical_key.is_empty() && seen_keys.insert(ev.canonical_key.clone()) {
                canonical_keys.push(ev.canonical_key);
            }
        }
    }

    let to_hint = |a: sonata_core::automix::TrackAnalysis| AcousticHint {
        bpm: a.bpm.unwrap_or(0.0) as f32,
        loudness_rms_db: a.loudness_rms_db as f32,
        vocal_ratio: if a.vocal_activity.is_empty() {
            0.0
        } else {
            a.vocal_activity.iter().copied().sum::<f32>() / a.vocal_activity.len() as f32
        },
    };
    let (
        acoustic_by_track_id,
        acoustic_by_canonical_key,
        motif_by_track_id,
        motif_by_canonical_key,
    ) = match cache_db {
        Some(db) => {
            let a_id = db
                .get_track_analyses_for_ids(&track_ids)
                .into_iter()
                .map(|(k, v)| (k, to_hint(v)))
                .collect();
            let a_key = db
                .get_track_analyses_by_canonical_keys(&canonical_keys)
                .into_iter()
                .map(|(k, v)| (k, to_hint(v)))
                .collect();
            let (m_id, m_key) = if motif_enabled {
                (
                    db.get_motif_analyses_for_ids(&track_ids),
                    db.get_motif_analyses_by_canonical_keys(&canonical_keys),
                )
            } else {
                (HashMap::new(), HashMap::new())
            };
            (a_id, a_key, m_id, m_key)
        }
        None => (HashMap::new(), HashMap::new(), HashMap::new(), HashMap::new()),
    };

    let input = MixBuildInput {
        candidates,
        liked_track_ids: liked_track_ids.clone(),
        acoustic_by_track_id,
        acoustic_by_canonical_key,
        motif_by_track_id,
        motif_by_canonical_key,
        cover_url_by_track_id,
        local_hour: Some(jiff::ZonedDateTime::now().hour().clamp(0, 23) as u8),
        track_limit: LIMIT,
        scope_key: scope_key.to_owned(),
        motif_enabled,
        ..Default::default()
    };

    let snapshots = MixEngine::new(stats_db).generate_all(&input, false).ok()?;
    let mut seen = HashSet::new();
    let mut out = Vec::new();
    let has_signal = snapshots
        .iter()
        .any(|s| s.is_personalized || s.used_listening_events > 0 || s.used_motif_count > 0);
    if !has_signal {
        return None;
    }
    for snapshot in snapshots {
        for item in snapshot.tracks {
            if seen.insert(item.track.id.clone())
                && let Some(track) = by_id.get(&item.track.id)
            {
                out.push(track.clone());
                if out.len() >= LIMIT {
                    return Some(out);
                }
            }
        }
    }
    (!out.is_empty()).then_some(out)
}

fn mixed_tracks(tracks: &[Track], seed: u64) -> Vec<Track> {
    let mut random = fastrand::Rng::with_seed(seed);
    let mut selected = tracks
        .iter()
        .enumerate()
        .filter(|(_, track)| track.playable && track.id.is_some())
        .map(|(index, _)| index)
        .take(GROUP_SIZE)
        .collect::<Vec<_>>();
    let recent = selected.iter().copied().collect::<HashSet<_>>();
    let mut remaining = tracks
        .iter()
        .enumerate()
        .filter(|(index, track)| track.playable && track.id.is_some() && !recent.contains(index))
        .map(|(index, _)| index)
        .collect::<Vec<_>>();
    random.shuffle(&mut remaining);

    let random_count = GROUP_SIZE.min(remaining.len());
    selected.extend(remaining.drain(..random_count));

    let mut artists = selected
        .iter()
        .map(|index| artist_key(&tracks[*index]))
        .collect::<HashSet<_>>();
    let mut fallback = Vec::new();
    let mut diverse_count = 0;
    for index in remaining {
        if diverse_count < GROUP_SIZE && artists.insert(artist_key(&tracks[index])) {
            selected.push(index);
            diverse_count += 1;
        } else {
            fallback.push(index);
        }
    }

    selected.extend(fallback.into_iter().take(LIMIT - selected.len()));
    let mut mixed = selected
        .into_iter()
        .map(|index| tracks[index].clone())
        .collect::<Vec<_>>();
    random.shuffle(&mut mixed);
    mixed
}

fn artist_key(track: &Track) -> &str {
    track
        .artist_refs
        .first()
        .map(|artist| {
            artist
                .id
                .as_ref()
                .map(ItemId::as_str)
                .unwrap_or(&artist.name)
        })
        .unwrap_or(&track.artists)
}

#[cfg(test)]
mod tests {
    use std::collections::HashSet;
    use std::time::Duration;

    use music::{ArtistRef, ItemId, Track, TrackId};

    use super::{GROUP_SIZE, LIMIT, mixed_tracks};

    fn track(index: usize, artist: usize, playable: bool) -> Track {
        Track {
            id: Some(TrackId::from(format!("track-{index}"))),
            name: format!("Track {index}"),
            playable,
            artists: format!("Artist {artist}").into(),
            artist_refs: std::sync::Arc::from([ArtistRef {
                name: format!("Artist {artist}"),
                id: Some(ItemId::provider(format!("artist-{artist}"))),
                channel: false,
            }]),
            duration: Duration::from_secs(180),
            ..Default::default()
        }
    }

    #[test]
    fn mixed_selection_is_stable_and_has_no_duplicates() {
        let tracks = (0..60)
            .map(|index| track(index, index, true))
            .collect::<Vec<_>>();

        let first = mixed_tracks(&tracks, 42);
        let second = mixed_tracks(&tracks, 42);
        let ids = first
            .iter()
            .filter_map(|track| track.id.as_ref())
            .collect::<HashSet<_>>();

        assert_eq!(first, second);
        assert_eq!(first.len(), LIMIT);
        assert_eq!(ids.len(), LIMIT);
        for index in 0..GROUP_SIZE {
            let expected = format!("track-{index}");
            assert!(first.iter().any(|track| track.has_id(&expected)));
        }
    }

    #[test]
    fn mixed_selection_excludes_unavailable_tracks() {
        let tracks = (0..50)
            .map(|index| track(index, index, index % 2 == 0))
            .collect::<Vec<_>>();

        let selected = mixed_tracks(&tracks, 7);

        assert_eq!(selected.len(), 25);
        assert!(selected.iter().all(|track| track.playable));
    }

    #[test]
    fn mixed_selection_adds_artist_variety() {
        let tracks = (0..64)
            .map(|index| track(index, index.saturating_sub(23), true))
            .collect::<Vec<_>>();

        let selected = mixed_tracks(&tracks, 99);
        let artists = selected
            .iter()
            .map(|track| &track.artists)
            .collect::<HashSet<_>>();

        assert!(artists.len() > GROUP_SIZE);
    }
}
