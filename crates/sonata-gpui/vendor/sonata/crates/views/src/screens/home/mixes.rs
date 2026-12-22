use gpui::prelude::*;
use gpui::{AnyElement, Context, FontWeight, Pixels, SharedString, div};
use router::{Destination, navigate};
use state::{PersonalMixCard, Playback};
use ui::{ActiveTheme as _, Button, Card, PinKind, Text};

use super::HomeView;

pub(super) fn render_section(
    view: &HomeView,
    width: Pixels,
    cx: &mut Context<HomeView>,
) -> AnyElement {
    let theme = *cx.theme();
    let home = view.home.clone();
    let playback = view.playback.clone();
    let (mixes, mixes_loading, discovery_count, discovery_syncing) = {
        let state = home.read(cx);
        (
            state.personal_mixes().to_vec(),
            state.mixes_loading(),
            state.discovery_candidate_count(),
            state.discovery_sync_inflight(),
        )
    };

    let status_text: Option<SharedString> = if discovery_syncing {
        Some("Syncing…".into())
    } else if discovery_count > 0 {
        Some(format!("{discovery_count} discovery").into())
    } else if mixes_loading {
        Some("Building…".into())
    } else {
        None
    };

    let home_sync = home.clone();
    let home_refresh = home.clone();
    let header = div()
        .flex()
        .items_center()
        .justify_between()
        .gap_3()
        .child(
            div()
                .flex()
                .items_center()
                .gap_2()
                .child(
                    div()
                        .text_size(theme.text(Text::Heading))
                        .font_weight(FontWeight::BOLD)
                        .text_color(theme.foreground)
                        .child("Personal Mixes"),
                )
                .when_some(status_text, |this, text| {
                    this.child(
                        div()
                            .px_2()
                            .py_0p5()
                            .rounded_full()
                            .bg(theme.popover)
                            .border_1()
                            .border_color(theme.border)
                            .text_size(theme.text(Text::Tiny))
                            .text_color(theme.muted_foreground)
                            .child(text),
                    )
                }),
        )
        .child(
            div()
                .flex()
                .items_center()
                .gap_1p5()
                .child(
                    Button::new("home-mixes-sync-discovery")
                        .label(if discovery_syncing {
                            "Syncing…"
                        } else {
                            "Sync discovery"
                        })
                        .small()
                        .ghost()
                        .disabled(discovery_syncing)
                        .on_click(move |_, _, cx| {
                            home_sync.update(cx, |h, cx| h.sync_discovery(true, cx));
                        }),
                )
                .child(
                    Button::new("home-mixes-refresh")
                        .label("Refresh")
                        .small()
                        .ghost()
                        .icon("icons/refresh-cw.svg")
                        .disabled(mixes_loading)
                        .on_click(move |_, _, cx| {
                            home_refresh.update(cx, |h, cx| h.refresh_personal_mixes(true, cx));
                        }),
                ),
        );

    let columns: u16 = if f32::from(width) >= 1240.0 {
        6
    } else if f32::from(width) >= 980.0 {
        5
    } else if f32::from(width) >= 720.0 {
        4
    } else if f32::from(width) >= 500.0 {
        3
    } else {
        2
    };

    let body = if mixes.is_empty() {
        div()
            .py_4()
            .text_size(theme.text(Text::Small))
            .text_color(theme.muted_foreground)
            .child(if mixes_loading {
                "Building your personalized mixes…"
            } else {
                "Listen to a few tracks to build your mixes."
            })
            .into_any_element()
    } else {
        div()
            .grid()
            .grid_cols(columns)
            .gap_3()
            .children(
                mixes
                    .into_iter()
                    .map(|mix| render_mix_playlist_card(mix, &home, &playback)),
            )
            .into_any_element()
    };

    div()
        .id("home-personal-mixes")
        .flex()
        .flex_col()
        .gap_3()
        .child(header)
        .child(body)
        .into_any_element()
}

fn render_mix_playlist_card(
    mix: PersonalMixCard,
    home: &gpui::Entity<state::Home>,
    playback: &gpui::Entity<Playback>,
) -> Card {
    let route_id = SharedString::from(format!("mix:{}", mix.id));
    let meta = if mix.used_clap_count > 0 {
        format!("{} tracks · CLAP", mix.track_count)
    } else {
        format!("{} tracks", mix.track_count)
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
    .aria_description(SharedString::from(mix.subtitle))
    .cover(mix.cover_url)
    .fallback(PinKind::Playlist.icon())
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
