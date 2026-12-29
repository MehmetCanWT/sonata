use gpui::prelude::*;
use gpui::{AnyElement, App, Context, PathPromptOptions, SharedString, div};
use i18n::t;
use music::features::Keeps;
use state::{Network, Shelf, Sonata};
use ui::{ActiveTheme as _, Button, Label, Switch};

use super::Row;
use super::{Group, SettingsView, Slot};
use crate::shared::confirm::{Confirm, Kind};
use crate::shared::row_button::RowButton as _;

/// The bytes in a gigabyte, the unit the cache limit is set in.
const GIGABYTE: u64 = 1 << 30;
const MEGABYTE: u64 = 1 << 20;

impl SettingsView {
    /// The storage section: the cache of played tracks with what it takes and a way to empty
    /// it, offline mode, and what the downloads take. The cache settings show only for a
    /// provider whose played tracks are kept, and the way to the downloads folder only for one
    /// that saves them as plain files. The space each takes always shows, since files stay on
    /// disk across providers.
    pub(super) fn storage_groups(&self, cx: &App) -> Vec<Group> {
        let session = self.session.read(cx);
        let features = session.features_of(Shelf::Streaming);
        let mut cache = Vec::new();
        if features.has::<Keeps>() {
            cache.push(Slot::KeepTracks);
            if self.playback.read(cx).keep_tracks() && !self.soloist_plays(cx) {
                cache.push(Slot::CacheSize);
            }
        }
        cache.push(Slot::CacheUsage);
        let mut downloads = vec![Slot::OfflineMode, Slot::OpenDownloads, Slot::DownloadsUsage];
        downloads.retain(|slot| *slot != Slot::OpenDownloads || session.downloads() || !self.playback.read(cx).vault().downloads_root().as_os_str().is_empty());
        vec![
            Group::new("settings-group-cache").rows(cache),
            Group::new("settings-group-downloads").rows(downloads),
        ]
    }

    /// What the cached tracks take on disk, with a button that removes them all. Downloads stay.
    pub(super) fn cache_usage_row(&self, cx: &mut Context<Self>) -> AnyElement {
        let theme = *cx.theme();
        let used = self.playback.read(cx).usage().map(|(cache, _)| cache);
        let control = div()
            .flex()
            .items_center()
            .gap_3()
            .child(
                Label::new(size(used))
                    .spoken("cache-used")
                    .text_color(theme.muted_foreground),
            )
            .child(
                Button::new("clear-cache")
                    .label(t!("settings-cache-clear"))
                    .small()
                    .outline()
                    .disabled(used.is_none_or(|used| used == 0))
                    .on_click(cx.listener(|this, _, _, cx| {
                        this.playback
                            .update(cx, |playback, cx| playback.clear_cache(cx));
                    })),
            );
        Row::new(t!("settings-space-used"), control).into_any_element()
    }

    /// Offline mode, which keeps Sonata to what was downloaded until it is turned off again.
    pub(super) fn offline_mode_row(&self, cx: &mut Context<Self>) -> AnyElement {
        let on = Network::offline(cx);
        Row::switch(
            t!("settings-offline-mode"),
            Switch::new("offline-mode", on).on_click(move |_, _, cx| {
                let network = Network::global(cx);
                network.update(cx, |network, cx| network.set_offline(!on, cx));
            }),
        )
        .into_any_element()
    }

    /// The row that shows the active downloads folder with buttons to open it or pick a new
    /// folder. Always visible across providers so the download location can be configured.
    pub(super) fn open_downloads_row(&self, cx: &mut Context<Self>) -> AnyElement {
        // every account of a provider keeps its downloads in the provider's own folder
        let provider = self
            .session
            .read(cx)
            .provider_slug()
            .map(music::credentials::kind);
        let vault = self.playback.read(cx).vault().clone();
        let current_root = vault.downloads_root();
        let current_label = current_root.to_string_lossy().into_owned();
        let theme = *cx.theme();

        let open_vault = vault.clone();
        let choose_vault = vault;
        let control = div()
            .flex()
            .items_center()
            .gap_2()
            .child(
                div()
                    .max_w(gpui::px(220.))
                    .overflow_hidden()
                    .text_ellipsis()
                    .text_size(theme.text(ui::Text::Small))
                    .text_color(theme.muted_foreground)
                    .child(current_label),
            )
            .child(
                Button::new("open-downloads")
                    .label(t!("settings-downloads-open"))
                    .outward(cx)
                    .on_click(move |_, _, _| {
                        let target = match provider {
                            Some(provider) => open_vault.downloads_of(provider),
                            None => Ok(open_vault.downloads_root()),
                        };
                        let opened = target
                            .and_then(|folder| open::that_detached(folder).map_err(Into::into));
                        if let Err(error) = opened {
                            log::warn!("settings: cannot open downloads folder: {error:#}");
                        }
                    }),
            )
            .child(
                Button::new("choose-download-folder")
                    .label("Choose folder")
                    .small()
                    .outline()
                    .on_click(cx.listener(move |this, _, _, cx| {
                        let receiver = cx.prompt_for_paths(PathPromptOptions {
                            files: false,
                            directories: true,
                            multiple: false,
                            prompt: None,
                        });
                        let vault = choose_vault.clone();
                        let playback = this.playback.clone();
                        cx.spawn(async move |this, cx| {
                            if let Ok(Ok(Some(paths))) = receiver.await
                                && let Some(path) = paths.into_iter().next()
                            {
                                match vault.set_downloads_root(path) {
                                    Ok(()) => {
                                        this.update(cx, |_, cx| {
                                            playback.update(cx, |pb, cx| pb.measure_storage(cx));
                                            cx.notify();
                                        })
                                        .ok();
                                    }
                                    Err(error) => {
                                        log::warn!(
                                            "settings: cannot change the downloads folder: {error:#}"
                                        );
                                    }
                                }
                            }
                        })
                        .detach();
                    })),
            );
        Row::new(t!("settings-downloads-open"), control).into_any_element()
    }

    /// What the downloads take on disk, with a button that removes them all once confirmed.
    pub(super) fn downloads_usage_row(&self, cx: &mut Context<Self>) -> AnyElement {
        let theme = *cx.theme();
        let used = self
            .playback
            .read(cx)
            .usage()
            .map(|(_, downloads)| downloads);
        let control = div()
            .flex()
            .items_center()
            .gap_3()
            .child(
                Label::new(size(used))
                    .spoken("downloads-used")
                    .text_color(theme.muted_foreground),
            )
            .child(
                Button::new("remove-downloads")
                    .label(t!("settings-downloads-remove"))
                    .small()
                    .outline()
                    .disabled(used.is_none_or(|used| used == 0))
                    .on_click(|_, _, cx| {
                        Confirm::ask(
                            Kind::Downloads,
                            |cx| {
                                let downloads = Sonata::global(cx).downloads.clone();
                                downloads.update(cx, |downloads, cx| downloads.remove_all(cx));
                            },
                            cx,
                        );
                    }),
            );
        Row::new(t!("settings-space-used"), control).into_any_element()
    }
}

/// A size in bytes as a short label: gigabytes to one decimal from a gigabyte up, whole
/// megabytes below. Nothing measured yet reads as measuring.
fn size(bytes: Option<u64>) -> SharedString {
    let Some(bytes) = bytes else {
        return t!("settings-size-measuring");
    };
    let mut args = i18n::FluentArgs::new();
    match bytes >= GIGABYTE {
        true => {
            args.set("value", format!("{:.1}", bytes as f64 / GIGABYTE as f64));
            i18n::lookup("unit-gb", Some(&args))
        }
        false => {
            args.set("value", (bytes / MEGABYTE) as i64);
            i18n::lookup("unit-mb", Some(&args))
        }
    }
}
