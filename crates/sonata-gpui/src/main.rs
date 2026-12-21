use std::borrow::Cow;

use gpui::prelude::*;
use gpui::{
    App, Bounds, Context, Pixels, Render, Window, WindowBounds, WindowOptions, div, px, rgb, size,
};

const INTER: &[u8] = include_bytes!(concat!(
    env!("CARGO_MANIFEST_DIR"),
    "/vendor/sonata/assets/fonts/Inter-Regular.ttf"
));
const WINDOW_SIZE: gpui::Size<Pixels> = size(px(1180.), px(760.));
const SIDEBAR_WIDTH: Pixels = px(224.);
const PLAYER_BAR_HEIGHT: Pixels = px(88.);

struct SonataShell;

impl Render for SonataShell {
    fn render(&mut self, _: &mut Window, _: &mut Context<Self>) -> impl IntoElement {
        let background = rgb(0x121212);
        let sidebar = rgb(0x181818);
        let surface = rgb(0x202020);
        let raised = rgb(0x282828);
        let foreground = rgb(0xf5f5f5);
        let muted = rgb(0xa4a4a4);
        let accent = rgb(0xc6f36b);

        div()
            .size_full()
            .flex()
            .flex_col()
            .font_family("Inter")
            .bg(background)
            .text_color(foreground)
            .child(
                div()
                    .flex_1()
                    .min_h_0()
                    .flex()
                    .child(
                        div()
                            .w(SIDEBAR_WIDTH)
                            .flex_none()
                            .flex()
                            .flex_col()
                            .gap_6()
                            .p_5()
                            .bg(sidebar)
                            .child(
                                div()
                                    .text_size(px(20.))
                                    .font_weight(gpui::FontWeight::BOLD)
                                    .child("SONATA"),
                            )
                            .child(
                                div()
                                    .flex()
                                    .flex_col()
                                    .gap_2()
                                    .children([
                                        nav_item("Home", true, accent, foreground, muted),
                                        nav_item("Search", false, accent, foreground, muted),
                                        nav_item("Library", false, accent, foreground, muted),
                                    ]),
                            )
                            .child(div().flex_1())
                            .child(
                                div()
                                    .flex()
                                    .flex_col()
                                    .gap_2()
                                    .child(nav_item("Settings", false, accent, foreground, muted))
                                    .child(
                                        div()
                                            .text_size(px(11.))
                                            .text_color(muted)
                                            .child("Sonata backend ready"),
                                    ),
                            ),
                    )
                    .child(
                        div()
                            .flex_1()
                            .min_w_0()
                            .flex()
                            .flex_col()
                            .bg(background)
                            .child(
                                div()
                                    .h(px(64.))
                                    .flex_none()
                                    .flex()
                                    .items_center()
                                    .justify_between()
                                    .px_8()
                                    .border_b_1()
                                    .border_color(surface)
                                    .child(
                                        div()
                                            .text_size(px(24.))
                                            .font_weight(gpui::FontWeight::SEMIBOLD)
                                            .child("Good evening"),
                                    )
                                    .child(
                                        div()
                                            .px_3()
                                            .py_2()
                                            .rounded(px(6.))
                                            .bg(surface)
                                            .text_color(muted)
                                            .child("⌘ K  Search"),
                                    ),
                            )
                            .child(
                                div()
                                    .flex_1()
                                    .min_h_0()
                                    .p_8()
                                    .child(
                                        div()
                                            .flex()
                                            .flex_col()
                                            .gap_5()
                                            .child(
                                                div()
                                                    .text_size(px(15.))
                                                    .text_color(muted)
                                                    .child("Your music, ready when you are."),
                                            )
                                            .child(
                                                div()
                                                    .flex()
                                                    .gap_4()
                                                    .children([
                                                        album_card("Recently played", "Continue listening", raised, foreground, muted, accent),
                                                        album_card("Quick picks", "Made for Sonata", raised, foreground, muted, accent),
                                                        album_card("Your library", "Saved albums", raised, foreground, muted, accent),
                                                    ]),
                                            ),
                                    ),
                            ),
                    ),
            )
            .child(
                div()
                    .h(PLAYER_BAR_HEIGHT)
                    .flex_none()
                    .flex()
                    .items_center()
                    .justify_between()
                    .gap_6()
                    .px_6()
                    .bg(surface)
                    .border_t_1()
                    .border_color(raised)
                    .child(
                        div()
                            .flex()
                            .items_center()
                            .gap_3()
                            .child(div().size(px(48.)).rounded(px(4.)).bg(raised))
                            .child(
                                div()
                                    .flex()
                                    .flex_col()
                                    .gap_1()
                                    .child("Nothing playing")
                                    .child(div().text_size(px(12.)).text_color(muted).child("Sonata")),
                            ),
                    )
                    .child(
                        div()
                            .flex()
                            .items_center()
                            .gap_5()
                            .text_color(foreground)
                            .child("◀")
                            .child(div().px_3().py_2().rounded(px(20.)).bg(accent).text_color(background).child("▶"))
                            .child("▶"),
                    )
                    .child(
                        div()
                            .w(px(220.))
                            .flex()
                            .items_center()
                            .gap_3()
                            .text_color(muted)
                            .child("🔊")
                            .child(div().h(px(4.)).flex_1().rounded(px(2.)).bg(raised).child(div().w(px(70.)).h_full().rounded(px(2.)).bg(accent))),
                    ),
            )
    }
}

fn nav_item(label: &'static str, selected: bool, accent: gpui::Rgba, foreground: gpui::Rgba, muted: gpui::Rgba) -> impl IntoElement {
    div()
        .px_3()
        .py_2()
        .rounded(px(6.))
        .bg(if selected { rgb(0x282d24) } else { rgb(0x181818) })
        .text_color(if selected { foreground } else { muted })
        .child(if selected { format!("●  {label}") } else { format!("○  {label}") })
        .when(selected, |this| this.border_l_2().border_color(accent))
}

fn album_card(title: &'static str, subtitle: &'static str, raised: gpui::Rgba, foreground: gpui::Rgba, muted: gpui::Rgba, accent: gpui::Rgba) -> impl IntoElement {
    div()
        .w(px(188.))
        .flex_none()
        .flex()
        .flex_col()
        .gap_3()
        .p_3()
        .rounded(px(8.))
        .bg(raised)
        .child(div().h(px(144.)).rounded(px(5.)).bg(rgb(0x353535)).child(div().p_3().text_color(accent).child("SONATA")))
        .child(div().text_color(foreground).child(title))
        .child(div().text_size(px(12.)).text_color(muted).child(subtitle))
}

fn main() {
    let _backend_marker = sonata_core::SONATA_USER_AGENT;
    let _config_path = sonata_runtime::config::AppConfig::config_path();

    gpui_platform::application().run(|cx: &mut App| {
        cx.text_system()
            .add_fonts(vec![Cow::Borrowed(INTER)])
            .expect("cannot load Inter");

        cx.open_window(
            WindowOptions {
                window_bounds: Some(WindowBounds::Windowed(Bounds::centered(
                    None, WINDOW_SIZE, cx,
                ))),
                ..Default::default()
            },
            |window, cx| {
                window.set_rem_size(px(16.));
                cx.new(|_| SonataShell)
            },
        )
        .detach_and_log_err(cx);
        cx.activate(true);
    });
}
