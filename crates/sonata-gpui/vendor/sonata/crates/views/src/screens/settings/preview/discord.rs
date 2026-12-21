//! A replica of the activity card Discord shows in a profile for the status Sonata sets, in
//! Discord's own dark theme, sizes and type. It follows every setting on the page and draws the
//! status the way `state::discord` would send it for the track playing, or the last one played
//! while nothing is loaded. It is also where those settings change: the status name opens a menu
//! of names, the badge opens a menu of pictures and shows a pencil while hovered, and the buttons
//! turn on and off where they stand.
//! A badge or button that is off is drawn as a dashed outline with a plus, and a button that is
//! on carries a cross while it can be changed. Screen readers hear it as a named group of its
//! text lines, the pickers of the name and the badge and, while the card can be changed, a toggle
//! button for each button.

use std::cell::Cell;
use std::time::{Duration, Instant};

use gpui::accesskit::Role;
use gpui::prelude::*;
use gpui::{
    AnyElement, App, Context, Div, ElementId, FontWeight, Hsla, Pixels, SharedString, Subscription,
    Window, div, px, relative, rgb, rgba, svg,
};
use i18n::t;
use state::{DiscordActivityType, DiscordBadge, DiscordName, DiscordTimestampMode, Sonata};
use ui::ActiveTheme as _;
use ui::{Artwork, HoverFade, Label, Menu, MenuItem, Picker, Popover, Popovers, Text, tabular};

use super::PreviewFrame;
use super::Tick;
use crate::screens::settings::SettingsView;
use crate::shared::marks::ProviderMark;

/// The face Discord's cards are set in here.
const FONT: &str = "Inter";
/// The activity card's own fill.
const CARD: u32 = 0x2b2d31;
/// The card's header line, "Listening to …".
const HEADER: u32 = 0xdbdee1;
/// The track's title.
const TITLE: u32 = 0xf2f3f5;
/// The artist line.
const TEXT: u32 = 0xdbdee1;
/// The times either side of the progress bar.
const MUTED: u32 = 0x949ba4;
/// The progress bar's track and its fill.
const BAR: u32 = 0x4e5058;
const BAR_FILL: u32 = 0xdbdee1;
/// A secondary button and its label.
const BUTTON: u32 = 0x4e5058;
const BUTTON_TEXT: u32 = 0xffffff;
/// Sonata's application icon, which Discord shows in place of art the status leaves out: the
/// mark in black on white.
const APP_ICON: u32 = 0xffffff;
const APP_MARK: u32 = 0x000000;
/// The badge's disc is the provider's own colour with its mark in white on it.
const BADGE_MARK: u32 = 0xffffff;
/// How wide the card stands and how far its content sits from its edge.
const CARD_WIDTH: Pixels = px(372.);
const CARD_PAD: Pixels = px(12.);
const CARD_RADIUS: Pixels = px(8.);
/// How much room the popout leaves around the card.
const SURFACE_PAD: Pixels = px(20.);
/// The large image, its corners and the gap to the text beside it.
const ART: Pixels = px(120.);
const ART_RADIUS: Pixels = px(8.);
const ART_GAP: Pixels = px(12.);
/// The provider badge, the ring of card colour around it, and how far it hangs past the art.
const BADGE_SIZE: Pixels = px(32.);
const BADGE_RING: Pixels = px(4.);
const BADGE_OVERHANG: Pixels = px(4.);
/// Sonata's mark on the application icon, as a share of the icon.
const APP_MARK_SHARE: f32 = 0.56;
/// Sonata's mark on the badge, as a share of the badge, the same share as in the `sonata` image
/// uploaded to the Discord application.
const SONATA_MARK_SHARE: f32 = 0.63;
/// A provider's mark on the badge, as a share of the badge.
const BADGE_MARK_SHARE: f32 = 0.5;
/// Discord's type sizes: the header, the title, the artist and album lines, the times and the
/// buttons.
const HEADER_SIZE: Pixels = px(14.);
const TITLE_SIZE: Pixels = px(16.);
const TEXT_SIZE: Pixels = px(14.);
const TIME_SIZE: Pixels = px(14.);
const BUTTON_SIZE: Pixels = px(14.);
/// The progress bar's height, and the room between it and the times either side.
const BAR_HEIGHT: Pixels = px(4.);
const BAR_GAP: Pixels = px(12.);
/// The room between the album line and the times under it.
const TIME_GAP: Pixels = px(8.);
/// A button's height and corners, and the gap between two.
const BUTTON_HEIGHT: Pixels = px(32.);
const BUTTON_RADIUS: Pixels = px(8.);
const BUTTON_GAP: Pixels = px(8.);
/// How far through the track the card starts, as a share of its length, before it counts on.
const START_SHARE: f32 = 0.3;
/// What the status calls itself when the setting names Sonata, Discord's name for the app.
const SONATA: &str = "Sonata";
/// The dashed outline and the plus of a badge or button that is off, white at low strength
/// over the card.
const GHOST_EDGE: u32 = 0xffffff4d;
const GHOST_TEXT: u32 = 0xffffff8c;
/// How large the plus on a badge or button that is off draws.
const PLUS: Pixels = px(14.);
/// The cross at the right end of a button that is on and can be changed, how large it draws and
/// how far it sits from the button's edge.
const CROSS: Pixels = px(12.);
const CROSS_INSET: Pixels = px(10.);
/// The popover key of the status name's menu, how far the header's hover fill reaches past
/// its text, and the fill itself, white at low strength over the card.
const NAME_MENU: &str = "discord-name";
const NAME_INSET: Pixels = px(4.);
const NAME_HOVER: u32 = 0xffffff14;
/// The popover key of the badge's menu.
const BADGE_MENU: &str = "discord-badge";
/// The shade laid over the badge while hovered, under the pencil, how far it reaches past the
/// disc so no light edge of the picture shows around it, and how long it takes to fade.
const BADGE_SHADE: u32 = 0x000000a6;
const SHADE_BLEED: Pixels = px(1.);
const SHADE_FADE: Duration = Duration::from_millis(140);

/// What the Discord page's preview keeps between frames.
pub(in crate::screens::settings) struct DiscordPreview {
    /// When the card started counting, which settings opening last set.
    since: Cell<Instant>,
    /// The second-hand that moves the elapsed time on.
    tick: Tick,
    /// Redraws the card once the artist's picture for the badge arrives.
    _portraits: Subscription,
}

/// What the status shows about time: a bar to the end of the track, the time since listening
/// started when the details are hidden, or nothing while paused.
enum Timing {
    Bar { elapsed: Duration, total: Duration },
    Elapsed(Duration),
    Still,
}

impl DiscordPreview {
    pub(in crate::screens::settings) fn new(cx: &mut Context<SettingsView>) -> Self {
        let portraits = Sonata::global(cx).portraits.clone();
        Self {
            since: Cell::new(Instant::now()),
            tick: Tick::default(),
            _portraits: cx.observe(&portraits, |_, _, cx| cx.notify()),
        }
    }

    /// Settings opened, so the card counts from a new start.
    pub(super) fn opened(&self) {
        self.since.set(Instant::now());
    }
}

/// The Discord page's card, the one Discord shows for the status Sonata sets. It shows the
/// track playing at its own position, paused while Sonata is paused, or the last one played
/// counting on from part way through while nothing is loaded. While the status is on its name,
/// badge and buttons change where they stand, and a line under the card says so. While it is
/// off the card dims and shows only what the status would.
pub(in crate::screens::settings) fn preview(
    state: &DiscordPreview,
    view: &SettingsView,
    window: &Window,
    cx: &mut Context<SettingsView>,
) -> AnyElement {
    let theme = *cx.theme();
    let sample = view.previews.sample(cx);
    let settings = view.settings.read(cx);
    let choice = settings.discord_badge();
    let hidden = settings.discord_without_details();
    let show_title = settings.discord_show_title();
    let show_artist = settings.discord_show_artist();
    let show_album = settings.discord_show_album();
    let show_artwork = settings.discord_show_artwork();
    let activity_type = settings.discord_activity_type();
    let timestamp_mode = settings.discord_timestamps();
    let public_art = sample
        .id
        .as_ref()
        .and_then(|id| view.session.read(cx).provider_for(id))
        .is_some_and(|provider| provider.public_art());
    // the artist's picture is asked for only while the badge can show it
    let portrait = sample
        .artist_id
        .as_ref()
        .filter(|_| choice == DiscordBadge::Artist && !hidden && public_art)
        .and_then(|id| {
            Sonata::global(cx)
                .portraits
                .clone()
                .update(cx, |portraits, cx| {
                    portraits.want(id, cx);
                    portraits.get(id).flatten().map(str::to_owned)
                })
        });
    let settings = view.settings.read(cx);
    let playback = view.playback.read(cx);
    let paused = playback.track().is_some() && !playback.wants_playing();
    let position = playback.track().map(|_| playback.live_position());
    let on = settings.discord_presence();
    let name = settings.discord_name();
    let local_art = settings.artwork_for_local_files();

    let session = view.session.read(cx);
    let provider = sample
        .id
        .as_ref()
        .and_then(|id| session.provider_for(id))
        .map(|provider| (provider.slug(), provider.name(), provider.listening_to()))
        .or_else(|| {
            let slug = session.provider_slug()?;
            let name = session.provider_name()?;
            Some((slug, name, name))
        });
    let local = sample.id.as_ref().is_some_and(music::TrackId::is_local);
    let listen_on = provider
        .filter(|(slug, _, _)| matches!(*slug, "youtube" | "deezer" | "tidal" | "qobuz"))
        .map(|(_, name, _)| name)
        .or_else(|| {
            session
                .provider_slug()
                .filter(|slug| matches!(*slug, "youtube" | "deezer" | "tidal" | "qobuz"))
                .and_then(|_| session.provider_name())
        })
        .unwrap_or("YouTube Music");

    let listening: SharedString = match name {
        DiscordName::Sonata => SONATA.into(),
        DiscordName::Provider => provider
            .map(|(_, _, listening)| SharedString::from(listening))
            .unwrap_or_else(|| SONATA.into()),
        DiscordName::Music => t!("settings-discord-preview-music"),
        DiscordName::Title => sample.title.clone(),
        DiscordName::Artist => sample.artist.clone(),
        // an album with no artist named falls back the way the status itself does
        DiscordName::AlbumArtist => match sample.album_artist.trim().is_empty() {
            true => t!("settings-discord-preview-music"),
            false => sample.album_artist.clone(),
        },
        DiscordName::ArtistTitle => format!("{} - {}", sample.artist, sample.title).into(),
    };
    let elapsed = state.since.get().elapsed();
    let total = sample.duration.max(Duration::from_secs(1));
    // the track playing shows where it is, and the last one played counts on from part way in
    let at = position
        .map(|position| position.min(total))
        .unwrap_or_else(|| {
            let start = total.mul_f32(START_SHARE);
            Duration::from_secs((start + elapsed).as_secs() % total.as_secs().max(1))
        });
    let timing = match (paused, timestamp_mode, hidden) {
        (true, _, _) | (_, DiscordTimestampMode::Off, _) => Timing::Still,
        (false, _, true) | (false, DiscordTimestampMode::Elapsed, false) => Timing::Elapsed(at),
        (false, DiscordTimestampMode::Progress, false) => Timing::Bar { elapsed: at, total },
    };
    // the second-hand keeps step with the clock the card shows
    let counted = match (hidden, position) {
        (false, Some(position)) => position,
        _ => elapsed,
    };
    if on && !matches!(timing, Timing::Still) {
        let next = Duration::from_secs(1) - Duration::from_nanos(u64::from(counted.subsec_nanos()));
        state.tick.after(next, window, cx);
    }
    let art = match hidden || !show_artwork || (local && !local_art) {
        true => None,
        false => sample.large_cover(cx),
    };
    // the badge stands in for what it cannot show the way the status itself does
    let provider_face = provider.map(|(slug, name, _)| Face::Provider {
        slug,
        name,
        brand: ProviderMark::of(slug).disc(cx),
    });
    let face = match choice {
        DiscordBadge::Off => None,
        DiscordBadge::Provider => provider_face,
        DiscordBadge::Sonata => Some(Face::Sonata),
        DiscordBadge::Artist => match portrait {
            Some(url) if url.starts_with("https://") => Some(Face::Artist(url)),
            _ => provider_face,
        },
    };
    let badge = Badge {
        face,
        menu: on.then(|| {
            let menu = Menu::new("discord-badge-menu")
                .name(t!("settings-discord-badge"))
                .min_w(Picker::NARROW)
                .left_0()
                .items(DiscordBadge::ALL.map(|item| {
                    MenuItem::new(item.id(), i18n::lookup(item.key(), None))
                        .selected(item == choice)
                        .on_click(cx.listener(move |this, _, _, cx| {
                            this.settings
                                .update(cx, |settings, cx| settings.set_discord_badge(item, cx));
                            cx.notify();
                        }))
                }));
            (view.popovers.clone(), menu)
        }),
    };
    // Both buttons are mandatory on Desktop and Android and cannot be toggled off.
    let buttons = vec![
        Link {
            id: "discord-preview-provider-button",
            label: t!("settings-discord-preview-listen-on", provider = listen_on),
        },
        Link {
            id: "discord-preview-sonata-button",
            label: t!("get-sonata"),
        },
    ];

    let header_text = match activity_type {
        DiscordActivityType::Listening => {
            t!("settings-discord-preview-listening", name = &listening)
        }
        DiscordActivityType::Playing => {
            t!("settings-discord-preview-playing", name = &listening)
        }
        DiscordActivityType::Watching => {
            t!("settings-discord-preview-watching", name = &listening)
        }
        DiscordActivityType::Competing => {
            t!("settings-discord-preview-competing", name = &listening)
        }
    };
    let header = Label::new(header_text)
        .spoken("discord-preview-header")
        .min_w_0()
        .text_size(HEADER_SIZE)
        .text_color(rgb(HEADER))
        .truncate();
    let header = match on {
        true => Popover::new(NAME_MENU, view.popovers.clone())
            .name(t!("settings-discord-name"))
            .face(
                div()
                    .id("discord-preview-name")
                    .flex()
                    .items_center()
                    .gap(NAME_INSET)
                    .min_w_0()
                    .mx(-NAME_INSET)
                    .px(NAME_INSET)
                    .rounded(BUTTON_RADIUS)
                    .hover(|style| style.bg(rgba(NAME_HOVER)))
                    .child(header)
                    .child(
                        svg()
                            .path(icons::path("icons/chevron-down.svg"))
                            .size(PLUS)
                            .flex_none()
                            .text_color(rgb(HEADER)),
                    ),
            )
            .menu(
                Menu::new("discord-name-menu")
                    .name(t!("settings-discord-name"))
                    .min_w(Picker::NARROW)
                    .left_0()
                    .items(DiscordName::ALL.map(|choice| {
                        MenuItem::new(choice.id(), i18n::lookup(choice.key(), None))
                            .selected(choice == name)
                            .on_click(cx.listener(move |this, _, _, cx| {
                                this.settings.update(cx, |settings, cx| {
                                    settings.set_discord_name(choice, cx)
                                });
                                cx.notify();
                            }))
                    })),
            )
            .commands()
            // the hover fill hugs the name rather than spanning the card
            .self_start()
            .max_w_full()
            .into_any_element(),
        false => header.into_any_element(),
    };

    let (title, artist, album) = match hidden {
        true => (t!("discord-listening"), None, None),
        false => (
            if show_title {
                sample.title.clone()
            } else {
                t!("discord-listening")
            },
            show_artist.then(|| sample.artist.clone()),
            (show_album && !sample.album.is_empty()).then(|| sample.album.clone()),
        ),
    };
    let card = div()
        .id("discord-preview")
        .role(Role::Group)
        .aria_label(t!("settings-discord-preview"))
        .w(CARD_WIDTH)
        .p(CARD_PAD)
        .flex()
        .flex_col()
        .gap(CARD_PAD)
        .rounded(CARD_RADIUS)
        .bg(rgb(CARD))
        .font_family(FONT)
        .child(header)
        .child(
            div()
                .flex()
                .items_center()
                .gap(ART_GAP)
                .child(image(art, badge))
                .child(details(title, artist, album, timing)),
        )
        .when(!buttons.is_empty(), |card| {
            card.child(
                div()
                    .flex()
                    .flex_col()
                    .gap(BUTTON_GAP)
                    .children(buttons.into_iter().map(link)),
            )
        });

    PreviewFrame::new(
        div()
            .w_full()
            .flex()
            .flex_col()
            .items_center()
            .gap(CARD_PAD)
            .p(SURFACE_PAD)
            .bg(theme.background)
            .child(card.when(!on, |card| card.opacity(super::DIMMED)))
            .when(on, |surface| {
                surface.child(
                    Label::new(t!("settings-discord-preview-hint"))
                        .spoken("discord-preview-hint")
                        .text_size(theme.text(Text::Small))
                        .text_color(theme.muted_foreground),
                )
            }),
    )
    .into_any_element()
}

/// The badge on the large image: what it shows, if anything, and while the card can be changed
/// the popovers and the menu of pictures it opens.
struct Badge {
    face: Option<Face>,
    menu: Option<(Popovers, Menu)>,
}

/// What the badge shows: the provider by slug, name and own colour, an artist's picture by url,
/// or Sonata's icon.
enum Face {
    Provider {
        slug: &'static str,
        name: &'static str,
        brand: Hsla,
    },
    Artist(String),
    Sonata,
}

/// One mandatory locked button under the status: its id and label.
struct Link {
    id: &'static str,
    label: SharedString,
}

/// A locked button under the status the way Discord draws it, with a lock icon at its right end.
fn link(link: Link) -> impl IntoElement {
    let Link { id, label } = link;

    div()
        .id(id)
        .role(Role::Button)
        .aria_label(label.clone())
        .relative()
        .h(BUTTON_HEIGHT)
        .w_full()
        .flex()
        .items_center()
        .justify_center()
        .gap_1()
        .rounded(BUTTON_RADIUS)
        .text_size(BUTTON_SIZE)
        .font_weight(FontWeight::MEDIUM)
        .bg(rgb(BUTTON))
        .text_color(rgb(BUTTON_TEXT))
        .child(label)
        .child(
            svg()
                .path(icons::path("icons/lock.svg"))
                .absolute()
                .right(CROSS_INSET)
                .top((BUTTON_HEIGHT - CROSS) / 2.)
                .size(CROSS)
                .text_color(rgba(GHOST_TEXT)),
        )
}

/// The large image with the badge at its bottom right, or Sonata's application icon when the
/// status carries no art, as Discord falls back to it. A badge the status leaves out is drawn as
/// a dashed circle with a plus while it can be changed, and not at all otherwise. One that can
/// be changed shows a pencil while hovered and opens its menu on a click.
fn image(art: Option<String>, badge: Badge) -> Div {
    let picture = match art {
        Some(url) => Artwork::new(Some(url))
            .size(ART)
            .corner_radius(ART_RADIUS)
            .into_any_element(),
        None => app_icon(ART, ART_RADIUS, APP_MARK_SHARE),
    };
    let Badge { face, menu } = badge;
    let spoken = face.as_ref().map(|face| match face {
        Face::Provider { name, .. } => SharedString::from(*name),
        Face::Artist(_) => t!("settings-discord-badge-artist"),
        Face::Sonata => SharedString::from(SONATA),
    });
    let disc = match face {
        Some(Face::Provider { slug, brand, .. }) => div()
            .size(BADGE_SIZE)
            .flex()
            .items_center()
            .justify_center()
            .rounded_full()
            .bg(brand)
            .child(
                svg()
                    .path(icons::path(ProviderMark::of(slug).logo()))
                    .size(BADGE_SIZE * BADGE_MARK_SHARE)
                    .text_color(rgb(BADGE_MARK)),
            )
            .into_any_element(),
        Some(Face::Artist(url)) => Artwork::new(Some(url))
            .size(BADGE_SIZE)
            .circle()
            .into_any_element(),
        Some(Face::Sonata) => app_icon(BADGE_SIZE, BADGE_SIZE / 2., SONATA_MARK_SHARE),
        None if menu.is_some() => div()
            .size(BADGE_SIZE)
            .flex()
            .items_center()
            .justify_center()
            .rounded_full()
            .border_1()
            .border_dashed()
            .border_color(rgba(GHOST_EDGE))
            .child(
                svg()
                    .path(icons::path("icons/plus.svg"))
                    .size(PLUS)
                    .text_color(rgba(GHOST_TEXT)),
            )
            .into_any_element(),
        None => return div().relative().flex_none().size(ART).child(picture),
    };
    let ring = div()
        .relative()
        .size(BADGE_SIZE + BADGE_RING * 2.)
        .p(BADGE_RING)
        .rounded_full()
        .bg(rgb(CARD))
        .child(disc);
    let badge = match menu {
        Some((popovers, menu)) => Popover::new(BADGE_MENU, popovers)
            .name(t!("settings-discord-badge"))
            .face(Shaded { ring })
            .menu(menu)
            .commands()
            .absolute()
            .right(-BADGE_OVERHANG)
            .bottom(-BADGE_OVERHANG)
            .into_any_element(),
        None => ring
            .id("discord-preview-badge")
            .role(Role::Image)
            .when_some(spoken, |ring, spoken| ring.aria_label(spoken))
            .absolute()
            .right(-BADGE_OVERHANG)
            .bottom(-BADGE_OVERHANG)
            .into_any_element(),
    };

    div()
        .relative()
        .flex_none()
        .size(ART)
        .child(picture)
        .child(badge)
}

/// The badge that can be changed, under a shade with a pencil that fades in while the pointer
/// is over it.
#[derive(IntoElement)]
struct Shaded {
    ring: Div,
}

impl RenderOnce for Shaded {
    fn render(self, window: &mut Window, cx: &mut App) -> impl IntoElement {
        let fade = window.use_keyed_state((ElementId::from(BADGE_MENU), "shade"), cx, |_, _| {
            HoverFade::new(SHADE_FADE)
        });
        let shade = fade.update(cx, |fade, cx| fade.level(window, cx));

        self.ring
            .id("discord-preview-badge-ring")
            .on_hover(move |hovered, window, cx| {
                fade.update(cx, |fade, _| fade.set(*hovered));
                window.refresh();
            })
            .when(shade > 0., |ring| {
                ring.child(
                    div()
                        .absolute()
                        .top(BADGE_RING - SHADE_BLEED)
                        .left(BADGE_RING - SHADE_BLEED)
                        .size(BADGE_SIZE + SHADE_BLEED * 2.)
                        .flex()
                        .items_center()
                        .justify_center()
                        .rounded_full()
                        .bg(rgba(BADGE_SHADE))
                        .opacity(shade)
                        .child(
                            svg()
                                .path(icons::path("icons/pencil.svg"))
                                .size(PLUS)
                                .text_color(rgb(BADGE_MARK)),
                        ),
                )
            })
    }
}

/// Sonata's application icon at `size`: the mark in black on white, rounded by `radius`, the
/// mark taking `share` of the icon.
fn app_icon(size: Pixels, radius: Pixels, share: f32) -> AnyElement {
    div()
        .size(size)
        .flex()
        .items_center()
        .justify_center()
        .rounded(radius)
        .bg(rgb(APP_ICON))
        .child(
            svg()
                .path(icons::path("icons/sonata.svg"))
                .size(size * share)
                .text_color(rgb(APP_MARK)),
        )
        .into_any_element()
}

/// The text beside the image: the title, the artist, the album, and the time the status shows.
fn details(
    title: SharedString,
    artist: Option<SharedString>,
    album: Option<SharedString>,
    timing: Timing,
) -> Div {
    let time = |id: &'static str, value: Duration| {
        Label::new(elapsed_clock(value))
            .spoken(id)
            .flex_none()
            .text_size(TIME_SIZE)
            .text_color(rgb(MUTED))
            .font_features(tabular())
    };

    div()
        .flex_1()
        .min_w_0()
        .flex()
        .flex_col()
        .child(
            Label::new(title)
                .spoken("discord-preview-title")
                .text_size(TITLE_SIZE)
                .font_weight(FontWeight::SEMIBOLD)
                .text_color(rgb(TITLE))
                .truncate(),
        )
        .children(artist.map(|artist| {
            Label::new(artist)
                .spoken("discord-preview-artist")
                .text_size(TEXT_SIZE)
                .text_color(rgb(TEXT))
                .truncate()
        }))
        .children(album.map(|album| {
            Label::new(album)
                .spoken("discord-preview-album")
                .text_size(TEXT_SIZE)
                .text_color(rgb(TEXT))
                .truncate()
        }))
        .map(|this| match timing {
            Timing::Bar { elapsed, total } => this.child(
                div()
                    .mt(TIME_GAP)
                    .flex()
                    .items_center()
                    .gap(BAR_GAP)
                    .child(time("discord-preview-elapsed", elapsed))
                    .child(
                        div()
                            .flex_1()
                            .h(BAR_HEIGHT)
                            .rounded_full()
                            .bg(rgb(BAR))
                            .child(
                                div()
                                    .h_full()
                                    .w(relative(elapsed.as_secs_f32() / total.as_secs_f32()))
                                    .rounded_full()
                                    .bg(rgb(BAR_FILL)),
                            ),
                    )
                    .child(time("discord-preview-total", total)),
            ),
            Timing::Elapsed(elapsed) => this.child(
                Label::new(t!(
                    "settings-discord-preview-elapsed",
                    time = elapsed_clock(elapsed)
                ))
                .spoken("discord-preview-elapsed")
                .mt_1()
                .text_size(TIME_SIZE)
                .text_color(rgb(MUTED))
                .font_features(tabular()),
            ),
            Timing::Still => this,
        })
}

/// Time since listening started the way Discord counts it, minutes and seconds both padded.
fn elapsed_clock(value: Duration) -> String {
    let total = value.as_secs();
    match total / 3600 {
        0 => format!("{:02}:{:02}", total / 60, total % 60),
        hours => format!("{hours:02}:{:02}:{:02}", total % 3600 / 60, total % 60),
    }
}
