use gpui::prelude::*;
use gpui::{AnyElement, Context, FontWeight, Pixels, SharedString, Window, div, px};
use i18n::t;
use router::{Destination, navigate};
use state::{PersonalMixCard, Playback};
use ui::{ActiveTheme as _, Button, Card, Label, PinKind, Text};

use crate::shared::album_grid::CardGrid;

use super::HomeView;

pub(super) fn render_header_actions(
    view: &HomeView,
    cx: &mut Context<HomeView>,
) -> AnyElement {
    let home = view.home.clone();
    let (mixes_loading, discovery_count, discovery_syncing) = {
        let state = home.read(cx);
        (
            state.mixes_loading(),
            state.discovery_candidate_count(),
            state.discovery_sync_inflight(),
        )
    };
    let home_sync = home.clone();
    let home_refresh = home.clone();

    div()
        .flex()
        .flex_none()
        .items_center()
        .gap_2()
        .when(discovery_count > 0 && !discovery_syncing, |this| {
            this.child(
                div()
                    .px_2p5()
                    .py_1()
                    .rounded_full()
                    .bg(cx.theme().secondary.opacity(0.65))
                    .border_1()
                    .border_color(cx.theme().border)
                    .text_size(cx.theme().text(Text::Tiny))
                    .font_weight(FontWeight::SEMIBOLD)
                    .text_color(cx.theme().muted_foreground)
                    .child(t!("home-mixes-discovery-count", count = discovery_count)),
            )
        })
        .child(
            Button::new("home-mixes-sync-discovery")
                .label(if discovery_syncing {
                    t!("home-mixes-syncing")
                } else {
                    t!("home-mixes-sync")
                })
                .small()
                .outline()
                .disabled(discovery_syncing)
                .on_click(move |_, _, cx| {
                    home_sync.update(cx, |h, cx| h.sync_discovery(true, cx));
                }),
        )
        .child(
            Button::new("home-mixes-refresh")
                .label(t!("home-mixes-refresh"))
                .small()
                .ghost()
                .icon("icons/refresh-cw.svg")
                .disabled(mixes_loading)
                .on_click(move |_, _, cx| {
                    home_refresh.update(cx, |h, cx| h.refresh_personal_mixes(true, cx));
                }),
        )
        .into_any_element()
}

pub(super) fn render_section(
    view: &HomeView,
    width: Pixels,
    window: &Window,
    cx: &mut Context<HomeView>,
) -> AnyElement {
    let theme = *cx.theme();
    let home = view.home.clone();
    let playback = view.playback.clone();
    let (mixes, mixes_loading, discovery_syncing) = {
        let state = home.read(cx);
        (
            state.personal_mixes().to_vec(),
            state.mixes_loading(),
            state.discovery_sync_inflight(),
        )
    };

    let layout = CardGrid::layout(width, window, cx);
    let header = div()
        .flex()
        .items_center()
        .justify_between()
        .gap_3()
        .child(
            div()
                .flex()
                .items_center()
                .gap_2p5()
                .child(
                    div()
                        .w(px(3.))
                        .h(px(18.))
                        .rounded_full()
                        .bg(theme.primary),
                )
                .child(
                    Label::new(t!("home-personal-mixes"))
                        .title()
                        .heading("home-personal-mixes-heading", 2),
                )
                .when(mixes_loading || discovery_syncing, |this| {
                    this.child(
                        div()
                            .text_size(theme.text(Text::Small))
                            .text_color(theme.muted_foreground)
                            .child(if discovery_syncing {
                                t!("home-mixes-syncing")
                            } else {
                                t!("home-mixes-building")
                            }),
                    )
                }),
        );

    let body = if mixes.is_empty() {
        div()
            .px_4()
            .py_5()
            .rounded(theme.radius + px(2.))
            .bg(theme.secondary.opacity(0.32))
            .border_1()
            .border_color(theme.border)
            .text_size(theme.text(Text::Small))
            .text_color(theme.muted_foreground)
            .child(if mixes_loading {
                t!("home-mixes-building")
            } else {
                t!("home-mixes-empty")
            })
            .into_any_element()
    } else {
        let rows = mixes.chunks(layout.columns.max(1)).map(|chunk| {
            let cards = chunk
                .iter()
                .cloned()
                .map(|mix| render_mix_playlist_card(mix, layout.card, &home, &playback).into_any_element());
            CardGrid::new(layout).children(cards).into_any_element()
        });
        div()
            .flex()
            .flex_col()
            .gap_5()
            .children(rows)
            .into_any_element()
    };

    div()
        .id("home-personal-mixes")
        .flex()
        .flex_col()
        .gap_3p5()
        .child(header)
        .child(body)
        .into_any_element()
}

fn render_mix_playlist_card(
    mix: PersonalMixCard,
    card_width: Pixels,
    home: &gpui::Entity<state::Home>,
    playback: &gpui::Entity<Playback>,
) -> Card {
    let route_id = SharedString::from(format!("mix:{}", mix.id));
    let count_text = t!("home-mixes-tracks", count = mix.track_count);
    let meta = if mix.used_clap_count > 0 {
        format!("{count_text} · CLAP")
    } else {
        count_text.to_string()
    };
    let tracks: Vec<music::Track> = mix.tracks.iter().map(|item| item.track.clone()).collect();
    let first = mix
        .tracks
        .first()
        .map(|item| (item.track.clone(), item.cluster_id));
    let mix_id = mix.id.clone();
    let play_entity = playback.clone();
    let home_entity = home.clone();

    Card::new(
        SharedString::from(format!("mix-card-{}", mix.id)),
        SharedString::from(mix.title),
    )
    .eyebrow(i18n::translate(mix.badge))
    .description(SharedString::from(mix.subtitle))
    .cover(Some(state::mix_cover_asset_url(mix.slug)))
    .fallback(PinKind::Playlist.icon())
    .tile(card_width)
    .flat()
    .weight(FontWeight::SEMIBOLD)
    .underline()
    .meta(ui::ClippedText::new("meta", meta))
    .play(false, move |_, _, cx| {
        if !tracks.is_empty() {
            play_entity.update(cx, |pb, cx| pb.start(tracks.clone(), 0, None, cx));
            if let Some((track, cluster_id)) = first.clone() {
                home_entity.update(cx, |h, cx| {
                    h.record_mix_play(mix_id.clone(), track, cluster_id, cx);
                });
            }
        }
    })
    .press(move |_, _, cx| navigate(Destination::Playlist(route_id.clone()), cx))
}
