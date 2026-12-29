use gpui::div;
use gpui::prelude::*;
use gpui::{AnyElement, App, Context, SharedString, Window, rgb};
use i18n::t;
use state::{
    DiscordActivityType, DiscordBadge, DiscordDisplayType, DiscordName, DiscordStatus,
    DiscordTimestampMode, Outcome, Sonata, Toasts,
};
use ui::{ActiveTheme as _, Button, Field, Form, Label, MenuItem, Picker, Switch, Text};

use super::Row;
use super::{Group, SettingsView, Slot};
use crate::shared::row_button::RowButton as _;

impl SettingsView {
    /// The Discord page: live local IPC status (no login required), the interactive status
    /// preview card, pickers for every status format field, granular visibility chips, and the
    /// optional custom cover server address.
    pub(super) fn discord_groups(&self, cx: &App) -> Vec<Group> {
        let settings = self.settings.read(cx);
        let on = settings.discord_presence();
        let upload = on && settings.discord_upload_covers();
        let mut groups = vec![Group::untitled().rows([Slot::DiscordStatus, Slot::Discord])];
        if on {
            groups.push(Group::new("settings-discord-group-format").rows([
                Slot::DiscordActivityType,
                Slot::DiscordName,
                Slot::DiscordDisplayType,
                Slot::DiscordBadge,
                Slot::DiscordTimestamps,
            ]));
            groups.push(
                Group::new("settings-discord-group-details")
                    .rows([Slot::DiscordOptions])
                    .rows(upload.then_some(Slot::DiscordCoverServer)),
            );
        }
        groups
    }

    /// Shows the live Discord OAuth2 + Gateway v10 status and Sign in / Reconnect / Sign out actions.
    pub(super) fn discord_status_row(&self, cx: &mut Context<Self>) -> AnyElement {
        let theme = *cx.theme();
        let on = self.settings.read(cx).discord_presence();
        let status = Sonata::global(cx).discord.read(cx).status().clone();
        let (color, text): (_, SharedString) = match &status {
            DiscordStatus::Authorizing => (
                rgb(0xf0b232).into(),
                t!("settings-discord-status-authorizing"),
            ),
            DiscordStatus::NotSignedIn => (
                theme.muted_foreground,
                t!("settings-discord-status-signed-out"),
            ),
            DiscordStatus::AuthFailed => {
                (theme.danger, t!("settings-discord-status-auth-failed"))
            }
            DiscordStatus::Off if !on => {
                (theme.muted_foreground, t!("settings-discord-status-off"))
            }
            DiscordStatus::Off => (
                theme.muted_foreground,
                t!("settings-discord-status-off"),
            ),
            DiscordStatus::Connecting => (
                rgb(0xf0b232).into(),
                t!("settings-discord-status-connecting"),
            ),
            DiscordStatus::Reconnecting => (
                rgb(0xf0b232).into(),
                t!("settings-discord-status-reconnecting"),
            ),
            DiscordStatus::Connected(Some(user)) => (
                rgb(0x23a55a).into(),
                t!("settings-discord-status-connected-user", user = user.clone()),
            ),
            DiscordStatus::Connected(None) => (
                rgb(0x23a55a).into(),
                t!("settings-discord-status-connected"),
            ),
            DiscordStatus::Error(err) => (
                theme.danger,
                t!("settings-discord-status-error", error = err.clone()),
            ),
        };

        let show_sign_in = matches!(
            status,
            DiscordStatus::NotSignedIn | DiscordStatus::AuthFailed
        );
        let show_cancel = matches!(status, DiscordStatus::Authorizing);
        let show_reconnect = matches!(
            status,
            DiscordStatus::Connected(_) | DiscordStatus::Error(_)
        );
        let show_sign_out = matches!(
            status,
            DiscordStatus::Connecting
                | DiscordStatus::Connected(_)
                | DiscordStatus::Reconnecting
                | DiscordStatus::Error(_)
        );

        let controls = div()
            .flex()
            .items_center()
            .gap_2()
            .child(
                div()
                    .flex()
                    .items_center()
                    .gap_2()
                    .min_w_0()
                    .child(div().size(px_dot()).flex_none().rounded_full().bg(color))
                    .child(
                        Label::new(text)
                            .spoken("discord-gateway-status")
                            .text_size(theme.text(Text::Small))
                            .text_color(color)
                            .truncate(),
                    ),
            )
            .when(show_sign_in, |row| {
                row.child(
                    Button::new("discord-sign-in")
                        .flex_none()
                        .primary()
                        .small()
                        .label(t!("settings-discord-sign-in"))
                        .on_click(cx.listener(|_, _, _, cx| {
                            let discord = Sonata::global(cx).discord.clone();
                            discord.update(cx, |discord, cx| discord.sign_in(cx));
                        })),
                )
            })
            .when(show_cancel, |row| {
                row.child(
                    Button::new("discord-cancel-sign-in")
                        .flex_none()
                        .secondary()
                        .small()
                        .label(t!("settings-discord-cancel"))
                        .on_click(cx.listener(|_, _, _, cx| {
                            let discord = Sonata::global(cx).discord.clone();
                            discord.update(cx, |discord, cx| discord.cancel_sign_in(cx));
                        })),
                )
            })
            .when(show_reconnect, |row| {
                row.child(
                    Button::new("discord-reconnect")
                        .flex_none()
                        .secondary()
                        .small()
                        .label(t!("settings-discord-reconnect"))
                        .on_click(cx.listener(|_, _, _, cx| {
                            let discord = Sonata::global(cx).discord.clone();
                            discord.update(cx, |discord, cx| discord.reconnect(cx));
                        })),
                )
            })
            .when(show_sign_out, |row| {
                row.child(
                    Button::new("discord-sign-out")
                        .flex_none()
                        .secondary()
                        .small()
                        .label(t!("settings-discord-sign-out"))
                        .on_click(cx.listener(|_, _, _, cx| {
                            let discord = Sonata::global(cx).discord.clone();
                            discord.update(cx, |discord, cx| discord.sign_out(cx));
                        })),
                )
            });

        Row::new(t!("settings-discord-status"), controls)
            .yielding()
            .into_any_element()
    }

    pub(super) fn discord_activity_type_row(&self, cx: &mut Context<Self>) -> AnyElement {
        let chosen = self.settings.read(cx).discord_activity_type();
        let picker = Picker::new(
            "discord-activity-type",
            &self.popovers,
            i18n::lookup(chosen.key(), None),
        )
        .width(Picker::REGULAR)
        .items(DiscordActivityType::ALL.map(|choice| {
            MenuItem::new(choice.id(), i18n::lookup(choice.key(), None))
                .selected(choice == chosen)
                .on_click(cx.listener(move |this, _, _, cx| {
                    this.settings.update(cx, |settings, cx| {
                        settings.set_discord_activity_type(choice, cx)
                    });
                    this.popovers.close();
                    cx.notify();
                }))
        }));
        Row::picker(t!("settings-discord-activity-type"), picker).into_any_element()
    }

    pub(super) fn discord_name_row(&self, cx: &mut Context<Self>) -> AnyElement {
        let chosen = self.settings.read(cx).discord_name();
        let picker = Picker::new(
            "discord-status-name",
            &self.popovers,
            i18n::lookup(chosen.key(), None),
        )
        .width(Picker::REGULAR)
        .items(DiscordName::ALL.map(|choice| {
            MenuItem::new(choice.id(), i18n::lookup(choice.key(), None))
                .selected(choice == chosen)
                .on_click(cx.listener(move |this, _, _, cx| {
                    this.settings
                        .update(cx, |settings, cx| settings.set_discord_name(choice, cx));
                    this.popovers.close();
                    cx.notify();
                }))
        }));
        Row::picker(t!("settings-discord-name"), picker).into_any_element()
    }

    pub(super) fn discord_display_type_row(&self, cx: &mut Context<Self>) -> AnyElement {
        let chosen = self.settings.read(cx).discord_display_type();
        let picker = Picker::new(
            "discord-display-type",
            &self.popovers,
            i18n::lookup(chosen.key(), None),
        )
        .width(Picker::REGULAR)
        .items(DiscordDisplayType::ALL.map(|choice| {
            MenuItem::new(choice.id(), i18n::lookup(choice.key(), None))
                .selected(choice == chosen)
                .on_click(cx.listener(move |this, _, _, cx| {
                    this.settings.update(cx, |settings, cx| {
                        settings.set_discord_display_type(choice, cx)
                    });
                    this.popovers.close();
                    cx.notify();
                }))
        }));
        Row::picker(t!("settings-discord-display-type"), picker).into_any_element()
    }

    pub(super) fn discord_badge_row(&self, cx: &mut Context<Self>) -> AnyElement {
        let chosen = self.settings.read(cx).discord_badge();
        let picker = Picker::new(
            "discord-badge-picker",
            &self.popovers,
            i18n::lookup(chosen.key(), None),
        )
        .width(Picker::REGULAR)
        .items(DiscordBadge::ALL.map(|choice| {
            MenuItem::new(choice.id(), i18n::lookup(choice.key(), None))
                .selected(choice == chosen)
                .on_click(cx.listener(move |this, _, _, cx| {
                    this.settings
                        .update(cx, |settings, cx| settings.set_discord_badge(choice, cx));
                    this.popovers.close();
                    cx.notify();
                }))
        }));
        Row::picker(t!("settings-discord-badge"), picker).into_any_element()
    }

    pub(super) fn discord_timestamps_row(&self, cx: &mut Context<Self>) -> AnyElement {
        let chosen = self.settings.read(cx).discord_timestamps();
        let picker = Picker::new(
            "discord-timestamps",
            &self.popovers,
            i18n::lookup(chosen.key(), None),
        )
        .width(Picker::REGULAR)
        .items(DiscordTimestampMode::ALL.map(|choice| {
            MenuItem::new(choice.id(), i18n::lookup(choice.key(), None))
                .selected(choice == chosen)
                .on_click(cx.listener(move |this, _, _, cx| {
                    this.settings.update(cx, |settings, cx| {
                        settings.set_discord_timestamps(choice, cx)
                    });
                    this.popovers.close();
                    cx.notify();
                }))
        }));
        Row::picker(t!("settings-discord-timestamps"), picker).into_any_element()
    }

    /// The address of the listener's own cover server and the button that saves it. The field
    /// is compact and the button small, so the two stand the same height. On a narrow page the
    /// field narrows and the label stays whole.
    pub(super) fn discord_cover_server_row(&self, cx: &mut Context<Self>) -> AnyElement {
        let save = Button::new("discord-cover-server-save")
            .flex_none()
            .secondary()
            .small()
            .label(t!("common-save"))
            .on_click(cx.listener(|this, _, _, cx| this.save_cover_server(cx)));

        Row::new(
            t!("common-server-address"),
            div().flex_1().min_w_0().flex().justify_end().child(
                Form::new("settings-discord-cover-server-form")
                    .flex_1()
                    .min_w_0()
                    .max_w(Picker::WIDE)
                    .field(Field::new(&self.cover_server, cx).end(save))
                    .on_submit(cx.listener(|this, _, _, cx| this.save_cover_server(cx))),
            ),
        )
        .yielding()
        .into_any_element()
    }

    /// Keeps the address typed in the field as the listener's own cover server.
    fn save_cover_server(&mut self, cx: &mut Context<Self>) {
        let typed = self.cover_server.read(cx).text().trim().to_owned();
        if typed.is_empty() {
            return Toasts::show(Outcome::Info, "toast-cover-server-empty", cx);
        }
        self.settings.update(cx, |settings, cx| {
            settings.set_discord_cover_server(typed, cx)
        });
        Toasts::show(Outcome::Done, "toast-cover-server-saved", cx);
    }

    /// The switch at the Discord page's title that puts the playing track on the profile.
    pub(super) fn discord_switch(&self, cx: &mut Context<Self>) -> AnyElement {
        let on = self.settings.read(cx).discord_presence();

        Switch::new("discord", on)
            .name(t!("settings-discord"))
            .on_click(cx.listener(move |this, _, _, cx| {
                this.settings
                    .update(cx, |settings, cx| settings.set_discord_presence(!on, cx));
            }))
            .into_any_element()
    }

    /// The status card, whose name and badge change where they stand while buttons stay locked.
    pub(super) fn discord_card(&self, window: &Window, cx: &mut Context<Self>) -> AnyElement {
        super::preview::discord::preview(&self.previews.discord, self, window, cx)
    }

    /// Granular visibility chips for every field shown in the Desktop Discord status.
    pub(super) fn discord_options(&self, cx: &mut Context<Self>) -> AnyElement {
        let theme = *cx.theme();
        let settings = self.settings.read(cx);
        let show_title = settings.discord_show_title();
        let show_artist = settings.discord_show_artist();
        let show_album = settings.discord_show_album();
        let show_artwork = settings.discord_show_artwork();
        let show_links = settings.discord_show_links();
        let paused = settings.discord_show_paused();
        let hidden = settings.discord_without_details();
        let upload = settings.discord_upload_covers();
        let local = settings.artwork_for_local_files();

        let option =
            |id: &'static str, icon: &'static str, key: &'static str, on: bool, cx: &App| {
                Button::new(id)
                    .icon(icon)
                    .chip(i18n::lookup(key, None), None, on, cx)
                    .tooltip(format!("{key}-detail"))
            };
        let shown = [
            option(
                "discord-show-title",
                "icons/music.svg",
                "settings-discord-show-title",
                show_title,
                cx,
            )
            .on_click(cx.listener(move |this, _, _, cx| {
                this.settings.update(cx, |settings, cx| {
                    settings.set_discord_show_title(!show_title, cx)
                });
            })),
            option(
                "discord-show-artist",
                "icons/mic-vocal.svg",
                "settings-discord-show-artist",
                show_artist,
                cx,
            )
            .on_click(cx.listener(move |this, _, _, cx| {
                this.settings.update(cx, |settings, cx| {
                    settings.set_discord_show_artist(!show_artist, cx)
                });
            })),
            option(
                "discord-show-album",
                "icons/disc-3.svg",
                "settings-discord-show-album",
                show_album,
                cx,
            )
            .on_click(cx.listener(move |this, _, _, cx| {
                this.settings.update(cx, |settings, cx| {
                    settings.set_discord_show_album(!show_album, cx)
                });
            })),
            option(
                "discord-show-artwork",
                "icons/image.svg",
                "settings-discord-show-artwork",
                show_artwork,
                cx,
            )
            .on_click(cx.listener(move |this, _, _, cx| {
                this.settings.update(cx, |settings, cx| {
                    settings.set_discord_show_artwork(!show_artwork, cx)
                });
            })),
            option(
                "discord-show-links",
                "icons/external-link.svg",
                "settings-discord-show-links",
                show_links,
                cx,
            )
            .on_click(cx.listener(move |this, _, _, cx| {
                this.settings.update(cx, |settings, cx| {
                    settings.set_discord_show_links(!show_links, cx)
                });
            })),
            option(
                "discord-show-paused",
                "icons/pause.svg",
                "settings-discord-show-paused",
                paused,
                cx,
            )
            .on_click(cx.listener(move |this, _, _, cx| {
                this.settings.update(cx, |settings, cx| {
                    settings.set_discord_show_paused(!paused, cx)
                });
            })),
            option(
                "discord-anonymous",
                "icons/lock.svg",
                "settings-discord-anonymous",
                hidden,
                cx,
            )
            .on_click(cx.listener(move |this, _, _, cx| {
                this.settings.update(cx, |settings, cx| {
                    settings.set_discord_without_details(!hidden, cx)
                });
            })),
            option(
                "artwork-for-local-files",
                "icons/file-music.svg",
                "settings-artwork-for-local-files",
                local,
                cx,
            )
            .on_click(cx.listener(move |this, _, _, cx| {
                this.settings.update(cx, |settings, cx| {
                    settings.set_artwork_for_local_files(!local, cx)
                });
            })),
            option(
                "discord-upload-covers",
                "icons/upload.svg",
                "settings-discord-upload-covers",
                upload,
                cx,
            )
            .on_click(cx.listener(move |this, _, _, cx| {
                this.settings.update(cx, |settings, cx| {
                    settings.set_discord_upload_covers(!upload, cx)
                });
            })),
        ];

        div()
            .flex()
            .flex_col()
            .gap_2()
            .pt(theme.metrics.pad)
            .child(div().flex().items_center().gap_2().flex_wrap().children(shown))
            .child(
                Label::new(t!("settings-discord-buttons-locked"))
                    .spoken("discord-buttons-locked")
                    .text_size(theme.text(Text::Small))
                    .text_color(theme.muted_foreground),
            )
            .into_any_element()
    }
}

fn px_dot() -> gpui::Pixels {
    gpui::px(8.)
}
