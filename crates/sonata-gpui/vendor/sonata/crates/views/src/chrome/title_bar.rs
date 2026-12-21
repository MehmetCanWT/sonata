use std::panic::Location;

#[cfg(any(target_os = "linux", target_os = "freebsd"))]
use gpui::Decorations;
use gpui::accesskit::Role;
use gpui::prelude::*;
use gpui::{
    AlignItems, AnyElement, App, Bounds, Display, Element, ElementId, GlobalElementId,
    InspectorElementId, JustifyContent, LayoutId, SharedString, Style, Window, div, point, px,
    relative,
};
use gpui::{
    AnyView, Context, Entity, EventEmitter, FontWeight, MouseButton, MouseDownEvent,
    MouseMoveEvent, MouseUpEvent, Pixels, Point, Rems, Render, svg,
};
use ui::TrafficLightControls;
use ui::WindowControls;
use ui::{
    ActiveTheme as _, Avatar, Button, Initials, Menu, MenuItem, Picker, Popovers, Popup,
    Separator, Skeleton, Slots, Spin, Text,
};

use crate::chrome::SidebarRight;
use crate::chrome::downloads::DownloadsButton;
use crate::chrome::panels::{self, Look};
use crate::screens::search::SearchView;
use crate::shared::cells;
use crate::shared::marks::ProviderMark;
use i18n::t;
use input::{OpenMiniPlayer, Refresh, TogglePowerbar, ToggleSidebar};
use router::{Destination, Navigation, SettingsPage, navigate, open_settings};
use state::{AppSettings, Item, SessionState, Shelf, Slot, Sonata};

const SYSTEM_ZOOMS: bool = cfg!(target_os = "windows");
/// The rule between the current screen's controls and the account and sidebar segment.
const SEGMENT_RULE: Pixels = px(1.);
/// The room between the back, forward and refresh buttons.
const HISTORY_GAP: Rems = Rems(0.25);

/// Tells whether the page a refresh reloaded is still waiting for its data.
pub(crate) type Busy = Box<dyn Fn(&App) -> bool>;

/// The height of AppKit's traffic-light buttons in screen points, which the interface scale does
/// not enlarge.
#[cfg(target_os = "macos")]
const TRAFFIC_LIGHTS_SIZE: f32 = 14.;
/// The extra room round corners leave before the traffic lights, since their wider curve
/// otherwise crowds the close button.
#[cfg(target_os = "macos")]
const TRAFFIC_LIGHTS_ROUND_PAD: f32 = 4.;
/// The bar's bottom border, which sits inside its height and so out of the centring.
#[cfg(target_os = "macos")]
const TITLE_BAR_BORDER: f32 = 1.;
/// Where hidden traffic lights go: past the window's left edge, where nothing draws or hits them.
#[cfg(target_os = "macos")]
const TRAFFIC_LIGHTS_HIDDEN: f32 = -200.;
/// The width of the three traffic lights and the gap the title bar leaves after them, in screen
/// points like their height.
#[cfg(target_os = "macos")]
const TRAFFIC_LIGHTS_SPAN: f32 = 65.;

#[derive(Clone, PartialEq)]
pub(crate) struct TitleBarOptions {
    pub navigation: bool,
    pub sidebar_open: bool,
    pub sidebar_right: Option<bool>,
    pub border: bool,
    /// Gives the bar the chrome's colour, for a shell whose page lies on it as a sheet.
    pub sheet: bool,
    pub content: Option<AnyView>,
    /// Lets the fullscreen ambient background show through behind the controls.
    pub transparent: bool,
}

impl Default for TitleBarOptions {
    fn default() -> Self {
        Self {
            navigation: false,
            sidebar_open: false,
            sidebar_right: None,
            border: true,
            sheet: false,
            content: None,
            transparent: false,
        }
    }
}

pub(crate) enum TitleBarEvent {
    ToggleSidebarRight,
}

pub(crate) struct TitleBar {
    navigation: Entity<Navigation>,
    settings: Entity<AppSettings>,
    search: Entity<SearchView>,
    options: TitleBarOptions,
    grabbed: bool,
    /// Set by a refresh and dropped once the page has its data or the user moves on, so the
    /// refresh button turns for exactly that long.
    busy: Option<Busy>,
    /// The refresh icon's turn, which springs back to rest once `busy` is gone.
    spin: Spin,
    /// The place of the refresh button, which grows and folds as pages that reload come and go.
    slots: Slots,
    downloads: Entity<DownloadsButton>,
    /// The account menu's group, so it closes when another of the bar's menus opens.
    popovers: Popovers,
    /// Where a right click on the bar opened its menu.
    context_menu: Option<Point<Pixels>>,
}

impl EventEmitter<TitleBarEvent> for TitleBar {}

impl TitleBar {
    pub fn new(search: Entity<SearchView>, cx: &mut Context<Self>) -> Self {
        let navigation = router::trail(cx);
        let settings = Sonata::global(cx).settings.clone();

        cx.observe(&navigation, |this, _, cx| {
            this.busy = None;
            cx.notify();
        })
        .detach();
        cx.observe(&settings, |_, _, cx| cx.notify()).detach();
        cx.observe(&search, |_, _, cx| cx.notify()).detach();
        cx.observe(&Sonata::global(cx).session.clone(), |_, _, cx| cx.notify())
            .detach();
        // Radio placed in the bar shows once there is a station.
        cx.observe(&Sonata::global(cx).radio_stations.clone(), |_, _, cx| {
            cx.notify()
        })
        .detach();
        // and Comments while a song can carry them
        cx.observe(&Sonata::global(cx).comments.clone(), |_, _, cx| cx.notify())
            .detach();
        Self {
            navigation,
            settings,
            search,
            options: TitleBarOptions::default(),
            grabbed: false,
            busy: None,
            spin: Spin::default(),
            slots: Slots::new(HISTORY_GAP),
            downloads: cx.new(DownloadsButton::new),
            popovers: Popovers::default(),
            context_menu: None,
        }
    }

    /// Turns the refresh button until `busy` says the reloaded page has its data.
    pub fn refreshing(&mut self, busy: Busy, cx: &mut Context<Self>) {
        self.busy = Some(busy);
        cx.notify();
    }

    pub fn set_options(&mut self, options: TitleBarOptions, cx: &mut Context<Self>) {
        if self.options == options {
            return;
        }
        self.options = options;
        cx.notify();
    }

    /// Turns the refresh icon while a reloaded page waits for its data, and answers how far it
    /// is turned now.
    fn turn(&mut self, window: &Window, cx: &mut Context<Self>) -> f32 {
        if self.busy.as_ref().is_some_and(|busy| !busy(cx)) {
            self.busy = None;
        }
        match self.busy.is_some() {
            true => self.spin.start(),
            false => self.spin.stop(),
        }
        self.spin.turn(window, cx)
    }

    /// The refresh button, which grows into its place on a page that reloads and folds away on
    /// one that does not.
    fn refresh(
        &mut self,
        slot: Slot,
        turn: f32,
        window: &Window,
        cx: &mut Context<Self>,
    ) -> Option<AnyElement> {
        let refreshes = self.navigation.read(cx).current().refreshes();
        let id = SharedString::from(format!("{}-refresh", slot.id()));
        let button = panels::face(Item::Refresh, slot, slot.variant(), id.clone(), cx)
            .turned(turn)
            .on_click(|_, window, cx| window.dispatch_action(Box::new(Refresh), cx));
        self.slots.slot(id, refreshes, button, window, cx)
    }

    /// The items of one of the bar's slots: working controls, or tiles while the bars are
    /// arranged.
    fn items(
        &mut self,
        slot: Slot,
        turn: f32,
        window: &Window,
        cx: &mut Context<Self>,
    ) -> AnyElement {
        let base = div()
            .id(SharedString::from(format!("titlebar-{}", slot.id())))
            .flex()
            .when(slot == Slot::TitleCenter, |this| this.min_w_0())
            .when(slot != Slot::TitleCenter, |this| this.flex_none())
            .items_center()
            .gap(panels::spacing(window))
            .occlude()
            .on_mouse_down(MouseButton::Left, |_, _, cx| cx.stop_propagation());
        if panels::tiled(cx) {
            let tiles = panels::tiles(slot, slot.variant(), window, cx);
            return panels::frame(slot, base, window, cx)
                .children(tiles)
                .into_any_element();
        }
        let drawn = panels::items(slot, cx)
            .into_iter()
            .map(|item| {
                let element = match item {
                    Item::Refresh => self.refresh(slot, turn, window, cx),
                    Item::Search if panels::look(item, slot) != Look::Button => {
                        let width = panels::field_width(cx);
                        Some(
                            self.search
                                .update(cx, |search, cx| search.title_field(width, window, cx)),
                        )
                    }
                    item => panels::control(item, slot, slot.variant(), window, cx),
                };
                (item, element)
            })
            .collect();
        base.role(Role::Toolbar)
            .aria_label(i18n::lookup(slot.key(), None))
            .children(panels::lay_out(slot, drawn, cx))
            .into_any_element()
    }

    /// Opens the bar's menu at `position`. The bars have nothing to offer while they are being
    /// arranged.
    fn open_menu(&mut self, position: Point<Pixels>, cx: &mut Context<Self>) {
        if panels::tiled(cx) || !self.options.navigation {
            return;
        }
        self.context_menu = Some(position);
        cx.notify();
    }

    /// The menu a right click on the bar opened: the sidebars to show or hide, and the way to the
    /// customize page.
    fn menu(&self, window: &Window, cx: &mut Context<Self>) -> Option<Popup> {
        let position = self.context_menu?;
        let mut items = Vec::new();
        items.push(
            MenuItem::new("toolbar-sidebar", t!("toolbar-sidebar"))
                .checked(self.options.sidebar_open)
                .on_click(|_, window, cx| window.dispatch_action(Box::new(ToggleSidebar), cx)),
        );
        if let Some(open) = self
            .options
            .sidebar_right
            .filter(|_| SidebarRight::available(window))
        {
            items.push(
                MenuItem::new("toolbar-sidebar-right", t!("toolbar-sidebar-right"))
                    .checked(open)
                    .on_click(
                        cx.listener(|_, _, _, cx| cx.emit(TitleBarEvent::ToggleSidebarRight)),
                    ),
            );
        }
        items.push(MenuItem::separator("toolbar-rule"));
        items.push(
            MenuItem::new("toolbar-customize", t!("panels-customize"))
                .icon("icons/pencil.svg")
                .on_click(|_, _, cx| navigate(Destination::Customize, cx)),
        );
        let menu = Menu::new("toolbar-menu")
            .min_w(Picker::REGULAR)
            .name(t!("toolbar-menu"))
            .items(items);
        Some(
            Popup::new(position, menu).on_close(cx.listener(|this, _, _, cx| {
                this.context_menu = None;
                cx.notify();
            })),
        )
    }

    fn lyrics_toggle(&self, open: bool, cx: &mut Context<Self>) -> impl IntoElement {
        div()
            .flex()
            .flex_none()
            .items_center()
            .occlude()
            .on_mouse_down(MouseButton::Left, |_, _, cx| cx.stop_propagation())
            .child(
                Button::new("sidebar-right-toggle")
                    .ghost()
                    .small()
                    .icon(match open {
                        true => "icons/panel-right-close.svg",
                        false => "icons/panel-right-open.svg",
                    })
                    .tooltip("nav-sidebar-right")
                    .aria_expanded(open)
                    .on_click(
                        cx.listener(|_, _, _, cx| cx.emit(TitleBarEvent::ToggleSidebarRight)),
                    ),
            )
    }

    /// The account button and the menu it opens: a profile and active-service header, quick
    /// tools, appearance and customization shortcuts, live diagnostics and quick toggles, then
    /// account management and Settings. Platform switching lives directly in Settings.
    fn account(&self, cx: &mut Context<Self>) -> impl IntoElement {
        let theme = *cx.theme();
        let session = Sonata::global(cx).session.clone();
        let (avatar, service_icon, service_color, service_name, own_page) = {
            let session = session.read(cx);
            let offline = session.local_only();
            let (avatar, display_name) = match session.state() {
                SessionState::SignedIn(profile) => (
                    match &profile.avatar {
                        Some(avatar) => Avatar::new(Some(avatar.clone()))
                            .size(px(34.))
                            .into_any_element(),
                        None => Initials::new(profile.display_name.clone(), px(34.))
                            .when(offline, |this| this.icon(crate::shared::blend::LOCAL_MARK))
                            .into_any_element(),
                    },
                    Some(SharedString::from(profile.display_name.clone())),
                ),
                _ => (
                    Skeleton::new().size(px(34.)).circle().into_any_element(),
                    None,
                ),
            };
            let (icon, color, name) = if offline {
                (
                    crate::shared::blend::LOCAL_MARK,
                    theme.foreground,
                    t!("login-offline-title"),
                )
            } else if let Some(slug) = session.provider_slug() {
                let name = session
                    .provider_name()
                    .map(SharedString::from)
                    .unwrap_or_else(|| SharedString::from(slug));
                (
                    ProviderMark::of(slug).logo(),
                    ProviderMark::of(slug).brand(cx),
                    name,
                )
            } else {
                ("icons/user.svg", theme.muted_foreground, t!("common-not-connected"))
            };
            let own_page = session
                .own_page()
                .map(|id| cells::account(id.to_owned(), Shelf::Streaming, cx));
            ((avatar, display_name), icon, color, name, own_page)
        };
        let (profile_avatar, display_name) = avatar;
        let profile_card = div()
            .flex()
            .flex_col()
            .gap_1()
            .child(
                div()
                    .flex()
                    .items_center()
                    .gap_2p5()
                    .px_2p5()
                    .py_2()
                    .rounded(theme.radius)
                    .bg(theme.secondary.opacity(0.6))
                    .border_1()
                    .border_color(theme.border)
                    .child(div().flex_none().child(profile_avatar))
                    .child(
                        div()
                            .flex()
                            .flex_col()
                            .flex_1()
                            .min_w_0()
                            .gap_0p5()
                            .child(
                                div()
                                    .truncate()
                                    .text_size(theme.text(Text::Body))
                                    .font_weight(FontWeight::SEMIBOLD)
                                    .text_color(theme.foreground)
                                    .child(display_name.unwrap_or_else(|| t!("tool-account"))),
                            )
                            .child(
                                div()
                                    .flex()
                                    .items_center()
                                    .gap_1p5()
                                    .min_w_0()
                                    .child(
                                        svg()
                                            .path(icons::path(service_icon))
                                            .size(px(13.))
                                            .flex_none()
                                            .text_color(service_color),
                                    )
                                    .child(
                                        div()
                                            .truncate()
                                            .text_size(theme.text(Text::Small))
                                            .text_color(theme.muted_foreground)
                                            .child(service_name),
                                    ),
                            ),
                    ),
            )
            .child(Separator::horizontal().mx_1().mt_1());

        let (powerbar_key, history_key, settings_key, show_fps, offline_mode) = {
            let settings = self.settings.read(cx);
            let keybinds = settings.keybinds();
            (
                input::shown("toggle-powerbar", keybinds).map(SharedString::from),
                input::shown("open-history", keybinds).map(SharedString::from),
                input::shown("open-settings", keybinds).map(SharedString::from),
                settings.show_fps_overlay(),
                settings.offline_mode(),
            )
        };
        let settings_entity = self.settings.clone();
        let own = own_page.map(|page| {
            MenuItem::new("account-view", t!("account-view"))
                .icon("icons/user.svg")
                .on_click(move |_, _, cx| navigate(page.clone(), cx))
        });
        let own_rule = own
            .as_ref()
            .map(|_| MenuItem::separator("account-view-rule"));

        div()
            .flex()
            .flex_none()
            .items_center()
            .occlude()
            .on_mouse_down(MouseButton::Left, |_, _, cx| cx.stop_propagation())
            .child(
                Picker::icon("account", &self.popovers, "icons/circle-user-round.svg")
                    .tooltip("tool-account")
                    .name(t!("tool-account"))
                    .width(Picker::WIDE)
                    .fit()
                    .header(profile_card)
                    .items(own)
                    .items(own_rule)
                    .item(
                        MenuItem::new("account-powerbar", t!("powerbar-title"))
                            .icon("icons/sparkles.svg")
                            .when_some(powerbar_key, MenuItem::shortcut)
                            .on_click(|_, window, cx| {
                                window.dispatch_action(Box::new(TogglePowerbar), cx)
                            }),
                    )
                    .item(
                        MenuItem::new("account-mini-player", t!("mini-player-new"))
                            .icon("icons/picture-in-picture-2.svg")
                            .on_click(|_, window, cx| {
                                window.dispatch_action(Box::new(OpenMiniPlayer), cx)
                            }),
                    )
                    .item(
                        MenuItem::new("account-equalizer", t!("settings-equalizer"))
                            .icon("icons/sliders-horizontal.svg")
                            .on_click(|_, _, cx| navigate(Destination::Equalizer, cx)),
                    )
                    .item(
                        MenuItem::new("account-history", t!("nav-history"))
                            .icon("icons/rotate-ccw-clock.svg")
                            .when_some(history_key, MenuItem::shortcut)
                            .on_click(|_, _, cx| navigate(Destination::History, cx)),
                    )
                    .item(MenuItem::separator("account-appearance-rule"))
                    .item(
                        MenuItem::new("account-themes", t!("settings-page-appearance"))
                            .icon("icons/palette.svg")
                            .on_click(|_, _, cx| {
                                navigate(Destination::Settings(SettingsPage::Appearance), cx)
                            }),
                    )
                    .item(
                        MenuItem::new("account-customize", t!("panels-customize"))
                            .icon("icons/pencil.svg")
                            .on_click(|_, _, cx| navigate(Destination::Customize, cx)),
                    )
                    .item(
                        MenuItem::new("account-keybinds", t!("settings-page-keybinds"))
                            .icon("icons/keyboard.svg")
                            .on_click(|_, _, cx| {
                                navigate(Destination::Settings(SettingsPage::Keybinds), cx)
                            }),
                    )
                    .item(MenuItem::separator("account-diagnostics-rule"))
                    .item(
                        MenuItem::new("account-diagnostics", t!("settings-page-logs"))
                            .icon("icons/gauge.svg")
                            .on_click(|_, _, cx| navigate(Destination::Diagnostics, cx)),
                    )
                    .item(
                        MenuItem::new("account-fps-overlay", t!("menu-fps-overlay"))
                            .icon("icons/info.svg")
                            .checked(show_fps)
                            .stays_open()
                            .on_click({
                                let settings = settings_entity.clone();
                                move |_, _, cx| {
                                    settings.update(cx, |settings, cx| {
                                        settings.set_show_fps_overlay(!show_fps, cx)
                                    });
                                }
                            }),
                    )
                    .item(
                        MenuItem::new("account-offline-mode", t!("settings-offline-mode"))
                            .icon("icons/wifi-off.svg")
                            .checked(offline_mode)
                            .stays_open()
                            .on_click(move |_, _, cx| {
                                settings_entity.update(cx, |settings, cx| {
                                    settings.set_offline_mode(!offline_mode, cx)
                                });
                            }),
                    )
                    .item(MenuItem::separator("account-settings-rule"))
                    .item(
                        MenuItem::new("account-manage", t!("account-manage"))
                            .icon("icons/user-round.svg")
                            .on_click(|_, _, cx| {
                                navigate(Destination::Settings(SettingsPage::Providers), cx)
                            }),
                    )
                    .item(
                        MenuItem::new("account-settings", t!("nav-settings"))
                            .icon("icons/settings.svg")
                            .when_some(settings_key, MenuItem::shortcut)
                            .on_click(|_, _, cx| open_settings(cx)),
                    ),
            )
    }

    /// The thin upright rule that sets the account and sidebar segment apart from the controls
    /// of the current screen.
    fn segment_rule(cx: &App) -> impl IntoElement {
        let theme = cx.theme();

        div()
            .flex_none()
            .w(SEGMENT_RULE)
            .h(theme.metrics.control_small / 2.)
            .mx_1()
            .bg(theme.border)
    }

    fn toggle(&self) -> impl IntoElement {
        let icon = match self.options.sidebar_open {
            true => "icons/panel-left-close.svg",
            false => "icons/panel-left-open.svg",
        };

        div()
            .flex()
            .flex_none()
            .items_center()
            .occlude()
            .on_mouse_down(MouseButton::Left, |_, _, cx| cx.stop_propagation())
            .child(
                Button::new("sidebar-toggle")
                    .ghost()
                    .flex()
                    .small()
                    .icon(icon)
                    .tooltip("nav-sidebar")
                    .aria_expanded(self.options.sidebar_open)
                    .on_click(|_, window, cx| window.dispatch_action(Box::new(ToggleSidebar), cx)),
            )
    }
}

impl Render for TitleBar {
    fn render(&mut self, window: &mut Window, cx: &mut Context<Self>) -> impl IntoElement {
        panels::animate(window, cx);
        let turn = self.turn(window, cx);
        let start = self.items(Slot::TitleStart, turn, window, cx);
        let center = self.items(Slot::TitleCenter, turn, window, cx);
        let end = self.items(Slot::TitleEnd, turn, window, cx);
        self.slots.settle();
        let menu = self.menu(window, cx);
        let theme = cx.theme();
        let height = ui::snapped(theme.metrics.title_bar, window);
        let navigation = self.options.navigation;
        let sidebar_right = self
            .options
            .sidebar_right
            .filter(|_| SidebarRight::available(window));
        let content = self.options.content.clone();
        let window_fullscreen = window.is_fullscreen();
        let settings = self.settings.read(cx);
        #[cfg(any(target_os = "linux", target_os = "freebsd"))]
        let controls =
            matches!(window.window_decorations(), Decorations::Client { .. }) && !window_fullscreen;
        #[cfg(not(any(target_os = "linux", target_os = "freebsd")))]
        let controls = settings.window_controls() && !window_fullscreen;
        // Fullscreen hides the traffic lights, so the toggle sits as far from the left edge as
        // the right sidebar's toggle does from the right.
        let inset =
            traffic_lights_inset(settings, height, window.zoom()).filter(|_| !window_fullscreen);
        let decorated = cfg!(not(target_os = "macos")) && controls;
        let leading = decorated && settings.controls_on_left();
        #[cfg(not(target_os = "macos"))]
        let traffic_light = settings
            .traffic_light_controls()
            .then(|| settings.traffic_light_reversed());
        #[cfg(target_os = "macos")]
        let traffic_light = None;
        #[cfg(any(target_os = "linux", target_os = "freebsd"))]
        let radius = crate::chrome::window_radius(settings, cx, window);
        #[cfg(not(any(target_os = "linux", target_os = "freebsd")))]
        let radius: Option<Pixels> = None;

        div()
            .id("title-bar")
            .role(Role::Banner)
            .flex()
            .items_center()
            .w_full()
            .h(height)
            .flex_none()
            .when_some(radius, |this, radius| this.rounded_t(radius))
            // A sheet's bar is chrome, which paints its own part of any window. The page colour
            // a see-through window gets from the root, under every shell without a sheet.
            .when(
                !self.options.transparent && (self.options.sheet || !theme.transparent),
                |this| {
                    this.bg(match self.options.sheet {
                        true => theme.sidebar,
                        false => theme.background,
                    })
                },
            )
            // The height is a border box, so a bar that drops its border centres its controls
            // one pixel lower than one that keeps it. The edge is always an edge; only its
            // colour goes, and fullscreen's controls land where the workspace's do.
            .border_b_1()
            .border_color(match self.options.border {
                true => theme.title_bar_border,
                false => gpui::transparent_black(),
            })
            .window_control_area(gpui::WindowControlArea::Drag)
            .on_mouse_down(
                MouseButton::Left,
                cx.listener(
                    |this, event: &MouseDownEvent, window, _| match event.click_count {
                        1 => this.grabbed = true,
                        2 if !SYSTEM_ZOOMS => titlebar_double_click(window),
                        _ => {}
                    },
                ),
            )
            .on_mouse_up(
                MouseButton::Left,
                cx.listener(|this, _: &MouseUpEvent, _, _| this.grabbed = false),
            )
            .on_mouse_down(
                MouseButton::Right,
                cx.listener(|this, event: &MouseDownEvent, _, cx| {
                    this.open_menu(event.position, cx);
                }),
            )
            .on_mouse_down_out(cx.listener(|this, _: &MouseDownEvent, _, _| this.grabbed = false))
            .on_mouse_move(cx.listener(|this, _: &MouseMoveEvent, window, _| {
                if this.grabbed {
                    this.grabbed = false;
                    window.start_window_move();
                }
            }))
            .child(
                div()
                    .flex()
                    .flex_none()
                    .items_center()
                    .map(|this| match (leading, inset) {
                        (true, _) => this.pl_2(),
                        (false, Some(inset)) => this.pl(inset),
                        (false, None) => this.pl_3(),
                    })
                    // The sidebar toggle sits as close to the history buttons as they sit to
                    // each other.
                    .map(|this| match navigation {
                        true => this.pr_1(),
                        false => this.pr_3(),
                    })
                    .gap_1()
                    .when(leading, |this| {
                        this.child(window_controls(true, traffic_light))
                    })
                    .when(navigation, |this| this.child(self.toggle())),
            )
            .child(
                div()
                    .flex()
                    .flex_1()
                    .min_w_0()
                    .gap(panels::spacing(window))
                    .items_center()
                    .when(navigation, |this| this.child(start))
                    .when_else(
                        navigation,
                        |this| this.child(Centred { child: center }),
                        |this| this.child(div().flex_1()),
                    )
                    .when(navigation, |this| {
                        this.child(
                            div()
                                .flex_none()
                                .occlude()
                                .on_mouse_down(MouseButton::Left, |_, _, cx| cx.stop_propagation())
                                .child(self.downloads.clone()),
                        )
                    })
                    .map(|this| match (navigation, content) {
                        (true, Some(content)) => this.child(content).child(Self::segment_rule(cx)),
                        (_, content) => this.children(content),
                    })
                    .map(|this| match navigation || sidebar_right.is_some() {
                        true => this.pr_1(),
                        false => this.pr_3(),
                    }),
            )
            .when(navigation || sidebar_right.is_some(), |this| {
                this.child(
                    div()
                        .flex()
                        .flex_none()
                        .items_center()
                        .gap_1()
                        .pr_3()
                        // The end slot stands right beside the account button, past the rule after
                        // the current screen's controls, so it stays put as they come and go.
                        .when(navigation, |this| this.child(end).child(self.account(cx)))
                        .when_some(sidebar_right, |this, open| {
                            this.child(self.lyrics_toggle(open, cx))
                        }),
                )
            })
            .when(decorated && !leading, |this| {
                this.child(
                    div()
                        .flex_none()
                        .when(
                            cfg!(target_os = "windows") && traffic_light.is_none(),
                            |this| this.h_full().self_stretch(),
                        )
                        .when(
                            !cfg!(target_os = "windows") || traffic_light.is_some(),
                            |this| this.pr_2(),
                        )
                        .child(window_controls(false, traffic_light)),
                )
            })
            .children(menu)
    }
}

/// Where AppKit's traffic lights sit for the current settings and a title bar of `height`,
/// measured from the window's top-left corner. They are centred in the bar and kept as far from
/// the left edge as from the top, which centres them in the corner, with a little more room for
/// round corners. Hidden controls are moved off the window, since AppKit rebuilds them. `zoom`
/// is the window's interface scale, which grows the bar but not AppKit's buttons.
#[cfg(target_os = "macos")]
pub fn traffic_lights(settings: &AppSettings, height: Pixels, zoom: f32) -> gpui::Point<Pixels> {
    let left = match settings.window_controls() {
        true => traffic_lights_left(settings, height, zoom),
        false => gpui::px(TRAFFIC_LIGHTS_HIDDEN),
    };
    gpui::point(left, traffic_lights_offset(height, zoom))
}

#[cfg(target_os = "macos")]
fn traffic_lights_left(settings: &AppSettings, height: Pixels, zoom: f32) -> Pixels {
    let pad = match settings.window_rounding() {
        ui::Rounding::Round => gpui::px(TRAFFIC_LIGHTS_ROUND_PAD / zoom),
        _ => Pixels::ZERO,
    };
    traffic_lights_offset(height, zoom) + pad
}

#[cfg(target_os = "macos")]
fn traffic_lights_offset(height: Pixels, zoom: f32) -> Pixels {
    let room = height - gpui::px(TITLE_BAR_BORDER + TRAFFIC_LIGHTS_SIZE / zoom);
    room / 2.
}

/// How far past the traffic lights the title bar's content starts while macOS shows them, or
/// `None` when it takes the same padding as the right edge.
fn traffic_lights_inset(settings: &AppSettings, height: Pixels, zoom: f32) -> Option<Pixels> {
    #[cfg(target_os = "macos")]
    if settings.window_controls() {
        let span = gpui::px(TRAFFIC_LIGHTS_SPAN / zoom);
        return Some(traffic_lights_left(settings, height, zoom) + span);
    }
    #[cfg(not(target_os = "macos"))]
    let _ = (settings, height, zoom);
    None
}

/// The window controls Sonata draws. `traffic_light` holds whether the dots are reversed when
/// they are drawn as traffic lights, and is `None` for the plain controls.
fn window_controls(leading: bool, traffic_light: Option<bool>) -> AnyElement {
    match traffic_light {
        Some(reversed) => TrafficLightControls::new(leading)
            .reversed(reversed)
            .into_any_element(),
        None => WindowControls::new(leading).into_any_element(),
    }
}

/// Runs the title bar's double-click action. macOS performs the action set in System Settings;
/// the window zooms everywhere else, since there is no such preference.
fn titlebar_double_click(window: &Window) {
    #[cfg(target_os = "macos")]
    window.titlebar_double_click();
    #[cfg(not(target_os = "macos"))]
    window.zoom_window();
}

/// The title bar's center slot. It fills the room between the side controls and draws its items
/// at the middle of the window, or as near to it as that room allows. The shift is taken from the
/// frame's own layout, so the items never lag a frame behind when the side controls change.
/// It also tells the bars that room, which a field drawn there while they are arranged keeps to.
/// While the bars are arranged it keeps room on either side for the ring the slot draws around a
/// field.
struct Centred {
    child: AnyElement,
}

impl Element for Centred {
    type RequestLayoutState = LayoutId;
    type PrepaintState = ();

    fn id(&self) -> Option<ElementId> {
        None
    }

    fn source_location(&self) -> Option<&'static Location<'static>> {
        None
    }

    fn request_layout(
        &mut self,
        _id: Option<&GlobalElementId>,
        _inspector_id: Option<&InspectorElementId>,
        window: &mut Window,
        cx: &mut App,
    ) -> (LayoutId, Self::RequestLayoutState) {
        let child = self.child.request_layout(window, cx);
        let mut style = Style {
            display: Display::Flex,
            flex_grow: 1.,
            flex_shrink: 1.,
            flex_basis: relative(0.).into(),
            align_items: Some(AlignItems::Center),
            justify_content: Some(JustifyContent::Center),
            ..Style::default()
        };
        style.min_size.width = px(0.).into();
        (window.request_layout(style, [child], cx), child)
    }

    fn prepaint(
        &mut self,
        _id: Option<&GlobalElementId>,
        _inspector_id: Option<&InspectorElementId>,
        bounds: Bounds<Pixels>,
        child: &mut Self::RequestLayoutState,
        window: &mut Window,
        cx: &mut App,
    ) {
        panels::centre_room(bounds.size.width, window, cx);
        let laid = window.layout_bounds(*child);
        let inset = panels::centre_inset(window, cx);
        let middle = window.pixel_snap((window.viewport_size().width - laid.size.width) / 2.);
        let first = bounds.left() + inset;
        let last = (bounds.right() - laid.size.width - inset).max(first);
        let shift = window.pixel_snap(middle.clamp(first, last)) - laid.left();
        window.with_element_offset(point(shift, Pixels::ZERO), |window| {
            self.child.prepaint(window, cx)
        });
    }

    fn paint(
        &mut self,
        _id: Option<&GlobalElementId>,
        _inspector_id: Option<&InspectorElementId>,
        _bounds: Bounds<Pixels>,
        _child: &mut Self::RequestLayoutState,
        _prepaint: &mut Self::PrepaintState,
        window: &mut Window,
        cx: &mut App,
    ) {
        self.child.paint(window, cx);
    }
}
