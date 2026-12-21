//! The Theme section of Appearance: one card per theme on a rail that scrolls sideways, each
//! card a soft, flat miniature of the Sonata window painted in that theme, followed by a sleek
//! instant-apply panel for live desktop / GTK and wallpaper-derived palettes.

use gpui::accesskit::Role;
use gpui::prelude::*;
use gpui::{
    AnyElement, Context, Div, FontWeight, Hsla, PathPromptOptions, Pixels, SharedString, div,
    linear_color_stop, linear_gradient, px, svg,
};
use i18n::t;
use state::{ThemeFamily, WallpaperSource};
use ui::{
    ActiveTheme as _, Badge, Button, Label, Look, Menu, MenuItem, Modal, OptionCard, Picker, Rail,
    Separator, Spinner, Switch, TabBar, Text, Theme, ThemeKind,
};

use super::SettingsView;
use super::rows::Announced as _;
use crate::shared::theme_miniature::{CARD, SLICES, THUMB, sliced};

/// The popover key of the variant menu, which one card at a time owns.
const VARIANTS: &str = "theme-variants";
/// The side of a variant's swatch in the menu.
const SWATCH: f32 = 14.;
/// The side of a live system color dot.
const DOT: f32 = 12.;
/// How large the open folder glyph draws on its card.
const GLYPH: Pixels = px(18.);

const WALLPAPER_SCHEMES: [(&str, &str); 10] = [
    ("faithful", "Faithful"),
    ("m3-tonal-spot", "Tonal Spot"),
    ("m3-content", "Content"),
    ("vibrant", "Vibrant"),
    ("soft", "Soft"),
    ("muted", "Muted"),
    ("dysfunctional", "Expressive"),
    ("m3-fruit-salad", "Fruit Salad"),
    ("m3-rainbow", "Rainbow"),
    ("m3-monochrome", "Monochrome"),
];

/// One card of the rail: a built-in theme or a family of theme files.
enum Entry {
    Kind(ThemeKind),
    Family(ThemeFamily),
}

impl SettingsView {
    /// The theme cards on one rail: System, Dark and Light, then every family of theme files,
    /// then the card that opens the themes folder, followed by the dynamic theme panel.
    pub(super) fn theme_cards(&self, cx: &mut Context<Self>) -> AnyElement {
        let theme = *cx.theme();
        let (selected, chosen_family, adaptive, families) = {
            let settings = self.settings.read(cx);
            (
                settings.theme().to_owned(),
                settings
                    .theme_variant()
                    .map(|(family, _)| family.id.clone()),
                settings.adaptive_theme(),
                settings.theme_families().to_vec(),
            )
        };
        let built_in = ThemeKind::ALL.iter().any(|kind| kind.id() == selected);
        let missing = !built_in && chosen_family.is_none();
        let count = ThemeKind::ALL.len() + families.len() + usize::from(missing);

        let mut cards = ThemeKind::ALL
            .into_iter()
            .map(Entry::Kind)
            .chain(families.into_iter().map(Entry::Family))
            .enumerate()
            .map(|(place, entry)| {
                let chosen = match &entry {
                    Entry::Kind(kind) => kind.id() == selected,
                    Entry::Family(family) => chosen_family.as_ref() == Some(&family.id),
                };
                self.theme_card(entry, chosen, adaptive, (place, count), cx)
            })
            .collect::<Vec<_>>();

        if missing {
            let name = t!("common-unavailable", name = selected);
            cards.push(
                OptionCard::new("unavailable-theme")
                    .choice(name.clone(), true, count - 1, count)
                    .w(CARD)
                    .thumb_height(THUMB)
                    .label(name)
                    .selected(true)
                    .disabled(true)
                    .into_any_element(),
            );
        }

        let settings = self.settings.clone();
        cards.push(
            OptionCard::new("open-theme-folder")
                .role(Role::Button)
                .aria_label(t!("settings-open-folder"))
                .w(CARD)
                .thumb_height(THUMB)
                .dashed()
                .thumb(
                    div()
                        .size_full()
                        .flex()
                        .items_center()
                        .justify_center()
                        .child(
                            svg()
                                .path(icons::path("icons/folder-plus.svg"))
                                .size(GLYPH)
                                .text_color(theme.muted_foreground),
                        ),
                )
                .label(t!("settings-open-folder"))
                .on_click(move |_, _, cx| {
                    let path =
                        settings.update(cx, |settings, _| settings.ensure_themes_directory());
                    if let Err(error) = open::that_detached(&path) {
                        log::warn!("settings: cannot open {}: {error}", path.display());
                    }
                })
                .into_any_element(),
        );

        // the ring around the chosen card stands outside it, so the rail leaves it room
        let room = theme.metrics.pad;
        let rail = Rail::new("theme-cards")
            .py(room)
            .arrows_at(room + THUMB / 2.)
            .children(cards);
        div()
            .flex()
            .flex_col()
            .gap(theme.metrics.inset)
            .child(rail)
            .child(self.dynamic_theme_panel(adaptive, cx))
            .into_any_element()
    }

    fn dynamic_theme_panel(&self, adaptive: bool, cx: &mut Context<Self>) -> impl IntoElement {
        let theme = *cx.theme();
        let (choice, busy, status) = {
            let wallpaper = self.wallpaper_themes.read(cx);
            (
                wallpaper.choice().clone(),
                wallpaper.busy(),
                wallpaper.status().map(str::to_owned),
            )
        };
        let (system_label, system_palette) = {
            let settings = self.settings.read(cx);
            let pure_black = settings.system_pure_black();
            match settings.system_gtk() {
                Some(gtk) => (Some(gtk.source_label.clone()), gtk.palette(pure_black)),
                None => (None, Theme::for_kind(settings.system_theme())),
            }
        };

        let header = div()
            .flex()
            .flex_wrap()
            .items_center()
            .justify_between()
            .gap_3()
            .child(
                div()
                    .flex()
                    .items_center()
                    .gap_2()
                    .child(
                        Label::new(t!("settings-theme-dynamic"))
                            .font_weight(FontWeight::SEMIBOLD),
                    )
                    .when(busy, |row| row.child(Spinner::new("theme-source-busy")))
                    .when(!busy && choice.source.is_system(), |row| {
                        row.child(Badge::text(t!("settings-theme-auto-badge")))
                    }),
            )
            .child(
                TabBar::segmented(
                    "theme-source",
                    WallpaperSource::ALL
                        .map(|source| (source, SharedString::from(source.label()))),
                    choice.source,
                    cx.listener(|this, source: &WallpaperSource, _, cx| {
                        let source = *source;
                        this.wallpaper_themes
                            .update(cx, |wallpaper, cx| wallpaper.set_source(source, cx));
                    }),
                )
                .max_w_full(),
            );

        let body = if choice.source.is_system() {
            let status_text = match system_label {
                Some(source) => t!("settings-theme-system-following", source = source),
                None => t!("settings-theme-system-fallback"),
            };
            div()
                .flex()
                .flex_col()
                .gap_3()
                .child(
                    div()
                        .flex()
                        .flex_wrap()
                        .items_center()
                        .justify_between()
                        .gap_3()
                        .child(
                            div()
                                .flex()
                                .items_center()
                                .gap_3()
                                .min_w_0()
                                .child(palette_dots(&system_palette, theme.border))
                                .child(
                                    div()
                                        .min_w_0()
                                        .text_size(theme.text(Text::Small))
                                        .text_color(theme.muted_foreground)
                                        .child(status_text),
                                ),
                        ),
                )
                .when(adaptive, |col| {
                    col.child(
                        div()
                            .text_size(theme.text(Text::Small))
                            .text_color(theme.muted_foreground)
                            .child(t!("settings-theme-adaptive-note")),
                    )
                })
                .child(
                    div()
                        .flex()
                        .items_center()
                        .justify_between()
                        .gap_3()
                        .child(
                            div()
                                .text_size(theme.text(Text::Label))
                                .child(t!("settings-theme-pure-black")),
                        )
                        .child(
                            Switch::new("wallpaper-pure-black", choice.pure_black).on_click(
                                cx.listener(move |this, _, _, cx| {
                                    this.wallpaper_themes.update(cx, |wallpaper, cx| {
                                        wallpaper.set_pure_black(!choice.pure_black, cx);
                                    });
                                }),
                            ),
                        ),
                )
                .into_any_element()
        } else {
            let is_json = choice.source == WallpaperSource::Json;
            let show_reset = !is_json && !choice.image_path.is_empty();
            let current_mode: &'static str = match choice.mode.as_str() {
                "dark" => "dark",
                "light" => "light",
                _ => "auto",
            };

            let file_row = div()
                .flex()
                .flex_wrap()
                .items_center()
                .gap_2()
                .child(
                    div()
                        .flex_1()
                        .min_w(px(180.))
                        .child(self.wallpaper_path.clone()),
                )
                .child(
                    Button::new("wallpaper-browse")
                        .label(t!("settings-theme-browse"))
                        .small()
                        .outline()
                        .on_click(cx.listener(|this, _, _, cx| {
                            this.browse_wallpaper_file(cx);
                        })),
                )
                .when(show_reset, |row| {
                    row.child(
                        Button::new("wallpaper-system-source")
                            .label(t!("settings-theme-use-system-wallpaper"))
                            .small()
                            .ghost()
                            .on_click(cx.listener(|this, _, _, cx| {
                                this.wallpaper_path
                                    .update(cx, |input, cx| input.set_text("", cx));
                                this.wallpaper_themes.update(cx, |wallpaper, cx| {
                                    wallpaper.use_system_wallpaper(cx);
                                });
                            })),
                    )
                });

            let scheme_row = choice.source.uses_scheme().then(|| {
                let chips = WALLPAPER_SCHEMES
                    .into_iter()
                    .map(|(scheme_id, label)| {
                        let selected = choice.scheme == scheme_id;
                        Button::new(SharedString::from(format!("wallpaper-scheme-{scheme_id}")))
                            .label(label)
                            .small()
                            .outline()
                            .selected(selected)
                            .on_click(cx.listener(move |this, _, _, cx| {
                                this.wallpaper_themes.update(cx, |wallpaper, cx| {
                                    wallpaper.set_scheme(scheme_id, cx);
                                });
                            }))
                            .into_any_element()
                    })
                    .collect::<Vec<_>>();
                div()
                    .flex()
                    .flex_col()
                    .gap_2()
                    .child(
                        div()
                            .text_size(theme.text(Text::Small))
                            .text_color(theme.muted_foreground)
                            .child(t!("settings-theme-scheme")),
                    )
                    .child(div().flex().flex_wrap().gap_1p5().children(chips))
            });

            let footer = div()
                .flex()
                .flex_wrap()
                .items_center()
                .justify_between()
                .gap_3()
                .child(
                    TabBar::segmented(
                        "wallpaper-mode",
                        [
                            ("auto", t!("settings-theme-mode-auto")),
                            ("dark", t!("theme-dark")),
                            ("light", t!("theme-light")),
                        ],
                        current_mode,
                        cx.listener(|this, mode: &&'static str, _, cx| {
                            let mode = *mode;
                            this.wallpaper_themes
                                .update(cx, |wallpaper, cx| wallpaper.set_mode(mode, cx));
                        }),
                    )
                    .max_w_full(),
                )
                .child(
                    div()
                        .flex()
                        .flex_wrap()
                        .items_center()
                        .gap_4()
                        .child(
                            div()
                                .flex()
                                .items_center()
                                .gap_2()
                                .child(
                                    Switch::new("wallpaper-pure-black", choice.pure_black)
                                        .on_click(cx.listener(move |this, _, _, cx| {
                                            this.wallpaper_themes.update(cx, |wallpaper, cx| {
                                                wallpaper.set_pure_black(!choice.pure_black, cx);
                                            });
                                        })),
                                )
                                .child(
                                    div()
                                        .text_size(theme.text(Text::Small))
                                        .child(t!("settings-theme-pure-black")),
                                ),
                        )
                        .when(!is_json, |row| {
                            row.child(
                                div()
                                    .flex()
                                    .items_center()
                                    .gap_2()
                                    .child(
                                        Switch::new("wallpaper-follow", choice.follow).on_click(
                                            cx.listener(move |this, _, _, cx| {
                                                this.wallpaper_themes.update(
                                                    cx,
                                                    |wallpaper, cx| {
                                                        wallpaper.set_follow(!choice.follow, cx);
                                                    },
                                                );
                                            }),
                                        ),
                                    )
                                    .child(
                                        div()
                                            .text_size(theme.text(Text::Small))
                                            .child(t!("settings-theme-follow-wallpaper")),
                                    ),
                            )
                        }),
                );

            div()
                .flex()
                .flex_col()
                .gap_3()
                .child(file_row)
                .children(scheme_row)
                .child(footer)
                .when_some(status, |col, status| {
                    col.child(
                        div()
                            .text_size(theme.text(Text::Small))
                            .text_color(theme.muted_foreground)
                            .child(status),
                    )
                })
                .into_any_element()
        };

        div()
            .flex()
            .flex_col()
            .gap_3()
            .p_4()
            .rounded(theme.radius)
            .bg(theme.secondary.opacity(0.45))
            .border_1()
            .border_color(theme.border)
            .child(header)
            .child(Separator::horizontal())
            .child(body)
    }

    fn browse_wallpaper_file(&mut self, cx: &mut Context<Self>) {
        let receiver = cx.prompt_for_paths(PathPromptOptions {
            files: true,
            directories: false,
            multiple: false,
            prompt: None,
        });
        self.wallpaper_browse_task = Some(cx.spawn(async move |this, cx| {
            let path = match receiver.await {
                Ok(Ok(Some(paths))) => paths.into_iter().next(),
                _ => None,
            };
            let Some(path) = path else {
                return;
            };
            let path_str = path.to_string_lossy().into_owned();
            let _ = this.update(cx, |this, cx| {
                this.wallpaper_path
                    .update(cx, |input, cx| input.set_text(path_str.clone(), cx));
                this.wallpaper_themes
                    .update(cx, |wallpaper, cx| wallpaper.set_path_and_apply(path_str, cx));
            });
        }));
    }

    /// One card, placed by its index and the rail's length: its miniature and its name. A
    /// family of several variants names the variant a click picks after its own name, and that
    /// line opens the menu of all of them.
    fn theme_card(
        &self,
        entry: Entry,
        chosen: bool,
        adaptive: bool,
        (place, count): (usize, usize),
        cx: &mut Context<Self>,
    ) -> AnyElement {
        let look = self.look(cx);
        let radius = cx.theme().radius;

        match entry {
            Entry::Kind(kind) => {
                let (palettes, detail) = match kind {
                    ThemeKind::System => {
                        let settings = self.settings.read(cx);
                        let pure_black = settings.system_pure_black();
                        match settings.system_gtk().filter(|_| !adaptive) {
                            Some(gtk) => (
                                vec![gtk.palette(pure_black)],
                                Some(SharedString::from(gtk.source_label.clone())),
                            ),
                            None => (vec![Theme::dark(), Theme::light()], None),
                        }
                    }
                    kind => (vec![Theme::for_kind(kind)], None),
                };
                OptionCard::new(kind.id())
                    .choice(kind.label(), chosen, place, count)
                    .w(CARD)
                    .thumb_height(THUMB)
                    .thumb(sliced(&palettes, radius, 1.))
                    .label(kind.label())
                    .when_some(detail, |card, detail| card.detail(detail))
                    .selected(chosen)
                    .on_click(cx.listener(move |this, _, _, cx| {
                        let overrides = this.settings.update(cx, |settings, cx| {
                            settings.set_theme(kind.id(), cx);
                            if kind == ThemeKind::System {
                                settings.refresh_system_gtk(cx);
                            }
                            settings.theme_overrides()
                        });
                        if kind == ThemeKind::System {
                            this.wallpaper_themes
                                .update(cx, |w, cx| w.select_system_from_rail(cx));
                        }
                        Theme::fade(Look { kind, ..look }, &overrides, cx);
                        cx.notify();
                    }))
                    .into_any_element()
            }
            Entry::Family(family) => {
                let palettes = family
                    .variants
                    .iter()
                    .take(SLICES)
                    .map(|variant| variant.palette())
                    .collect::<Vec<_>>();
                let several = family.variants.len() > 1;
                // the variant on show while the family is chosen, else the one a click would pick
                let settings = self.settings.read(cx);
                let picked = match chosen {
                    true => settings.theme_variant().map(|(_, variant)| variant),
                    false => settings.family_variant(&family.id, cx),
                }
                .filter(|_| several)
                .map(|variant| (variant.id.clone(), variant.name.clone()));
                let label = match &picked {
                    Some((_, name)) => format!("{} {name}", family.name),
                    None => family.name.clone(),
                };
                let id = family.id.clone();
                let doomed = family.id.clone();

                let card =
                    OptionCard::new(SharedString::from(format!("theme-family:{}", family.id)))
                        .choice(SharedString::from(label.clone()), chosen, place, count)
                        .w(CARD)
                        .thumb_height(THUMB)
                        .thumb(sliced(&palettes, radius, 1.))
                        .label(label)
                        .selected(chosen)
                        .disabled(adaptive)
                        .when(adaptive, |card| {
                            card.tooltip("settings-theme-unavailable")
                                .aria_description(t!("settings-theme-unavailable"))
                        })
                        .on_click(cx.listener(move |this, _, _, cx| {
                            let overrides = this.settings.update(cx, |settings, cx| {
                                settings.set_theme_family(&id, cx);
                                settings.theme_overrides()
                            });
                            Theme::fade(
                                Look {
                                    kind: ThemeKind::Dark,
                                    ..look
                                },
                                &overrides,
                                cx,
                            );
                            cx.notify();
                        }))
                        .when(!family.bundled, |card| {
                            card.on_delete(
                                "settings-theme-delete",
                                cx.listener(move |this, _, _, cx| {
                                    this.deleting_theme = Some(doomed.clone());
                                    cx.notify();
                                }),
                            )
                        });
                match picked {
                    Some((picked, _)) => self.with_variants(card, &family, &picked, cx),
                    None => card,
                }
                .into_any_element()
            }
        }
    }

    /// The question before the user's theme family is deleted, or `None` while none waits or
    /// the family is already gone.
    pub(super) fn theme_delete_modal(&self, cx: &mut Context<Self>) -> Option<Modal> {
        let id = self.deleting_theme.as_deref()?;
        let name = self
            .settings
            .read(cx)
            .theme_families()
            .iter()
            .find(|family| family.id == id)?
            .name
            .clone();
        let modal = Modal::new(
            "theme-delete",
            t!("settings-theme-delete-title", name = &name),
        )
        .detail(t!("settings-theme-delete-detail"))
        .action(
            Button::new("cancel-theme-delete")
                .ghost()
                .label(t!("common-cancel"))
                .on_click(cx.listener(|this, _, _, cx| this.close_theme_delete(cx))),
        )
        .action(
            Button::new("apply-theme-delete")
                .destructive()
                .label(t!("common-delete"))
                .on_click(cx.listener(|this, _, _, cx| this.delete_theme(cx))),
        )
        .on_dismiss(cx.listener(|this, _, _, cx| this.close_theme_delete(cx)));
        Some(modal)
    }

    pub(super) fn close_theme_delete(&mut self, cx: &mut Context<Self>) {
        self.deleting_theme = None;
        cx.notify();
    }

    /// Deletes the family the dialog asked about. When it was the theme in use the window fades
    /// to Dark, the theme settings fall back to.
    fn delete_theme(&mut self, cx: &mut Context<Self>) {
        let Some(id) = self.deleting_theme.take() else {
            return;
        };
        let look = self.look(cx);
        let fell_back = self.settings.update(cx, |settings, cx| {
            let chosen = settings
                .theme_variant()
                .is_some_and(|(family, _)| family.id == id);
            settings.delete_theme_family(&id, cx) && chosen
        });
        if fell_back {
            let overrides = self.settings.read(cx).theme_overrides();
            Theme::fade(
                Look {
                    kind: ThemeKind::Dark,
                    ..look
                },
                &overrides,
                cx,
            );
        }
        if self.theme_variants.as_deref() == Some(id.as_str()) {
            self.theme_variants = None;
        }
        cx.notify();
    }

    /// Gives a family's card the menu of its variants, `picked` checked, opened from its name.
    /// Only the family whose menu opened last owns the popover, so the name on any other card
    /// hands it to its own.
    fn with_variants(
        &self,
        card: OptionCard,
        family: &ThemeFamily,
        picked: &str,
        cx: &mut Context<Self>,
    ) -> OptionCard {
        if self.theme_variants.as_deref() != Some(family.id.as_str()) {
            let id = family.id.clone();
            return card.on_variants(cx.listener(move |this, _, _, cx| {
                this.theme_variants = Some(id.clone());
                this.popovers.open(VARIANTS);
                cx.notify();
            }));
        }

        let look = self.look(cx);
        let items = family.variants.iter().map(|variant| {
            let id = variant.id.clone();
            MenuItem::new(
                SharedString::from(format!("theme-variant:{}", variant.id)),
                variant.name.clone(),
            )
            .leading(swatch(&variant.palette()))
            .checked(picked == variant.id)
            .on_click(cx.listener(move |this, _, _, cx| {
                let overrides = this.settings.update(cx, |settings, cx| {
                    settings.set_theme(id.clone(), cx);
                    settings.theme_overrides()
                });
                Theme::fade(
                    Look {
                        kind: ThemeKind::Dark,
                        ..look
                    },
                    &overrides,
                    cx,
                );
                this.popovers.close();
                cx.notify();
            }))
        });
        let menu = Menu::new("theme-variants-menu")
            .min_w(Picker::REGULAR)
            .items(items);

        card.variant_menu(VARIANTS, &self.popovers, menu)
    }
}

/// Four circular swatches previewing the active system palette (background, sidebar, accent,
/// foreground).
fn palette_dots(palette: &Theme, border: Hsla) -> Div {
    div()
        .flex()
        .items_center()
        .gap_1()
        .flex_none()
        .children(
            [
                palette.background,
                palette.sidebar,
                palette.primary,
                palette.foreground,
            ]
            .into_iter()
            .map(|color| {
                div()
                    .size(px(DOT))
                    .rounded_full()
                    .bg(color)
                    .border_1()
                    .border_color(border)
            }),
        )
}

/// A variant's swatch in the menu: a circle cut on the diagonal into its page colour at the top
/// left and its accent at the bottom right. The cut blends over one pixel so its edge stays
/// smooth.
fn swatch(palette: &Theme) -> Div {
    let blend = 0.5 / SWATCH;
    div()
        .size(px(SWATCH))
        .flex_none()
        .rounded_full()
        .bg(linear_gradient(
            135.,
            linear_color_stop(palette.background, 0.5 - blend),
            linear_color_stop(palette.primary, 0.5 + blend),
        ))
}
