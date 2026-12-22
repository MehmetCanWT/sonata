use std::time::{Duration, Instant};

use gpui::accesskit::Role;
use gpui::prelude::*;
use gpui::{
    AnyElement, App, ClipboardItem, Context, Entity, FontWeight, Render, ScrollHandle,
    SharedString, Window, div, px, svg,
};
use i18n::t;
use log::Level;
use state::{AppSettings, Outputs, Session, Sonata};
use ui::{
    ActiveTheme as _, Badge, Button, Input, Label, Scrollbar, Switch, Text, tabular,
};

use crate::chrome::Chrome;
use crate::shared::page::Page;

const COPIED_HOLD: Duration = Duration::from_millis(1500);

const LEVEL_FILTERS: [(Option<Level>, &str, &str); 5] = [
    (None, "diag-filter-all", "settings-logs-all"),
    (Some(Level::Error), "diag-filter-error", "settings-logs-error"),
    (Some(Level::Warn), "diag-filter-warn", "settings-logs-warn"),
    (Some(Level::Info), "diag-filter-info", "settings-logs-info"),
    (Some(Level::Debug), "diag-filter-debug", "settings-logs-debug"),
];

/// Combined standalone page for live frame/memory telemetry, runtime environment details,
/// embedded ONNX model verification status, and searchable redacted in-app logs.
pub(crate) struct DiagnosticsView {
    settings: Entity<AppSettings>,
    session: Entity<Session>,
    outputs: Entity<Outputs>,
    scrollbar: Entity<Scrollbar>,
    log_filter: Option<Level>,
    search: Entity<Input>,
    visible: bool,
    copied_until: Option<Instant>,
}

impl DiagnosticsView {
    pub(crate) fn new(cx: &mut Context<Self>) -> Self {
        let sonata = Sonata::global(cx);
        let settings = sonata.settings.clone();
        let session = sonata.session.clone();
        let outputs = sonata.outputs.clone();
        let model_analyzer = sonata.model_analyzer.clone();
        let id = cx.entity_id();
        let scrollbar = cx.new(|_| Scrollbar::new(ScrollHandle::new()).watching(id));
        let search = cx.new(|cx| {
            Input::new("diagnostics-log-search", cx)
                .icon("icons/search.svg")
                .compact()
                .clearable()
        });

        cx.observe(&settings, |_, _, cx| cx.notify()).detach();
        cx.observe(&session, |_, _, cx| cx.notify()).detach();
        cx.observe(&outputs, |_, _, cx| cx.notify()).detach();
        cx.observe(&model_analyzer, |_, _, cx| cx.notify()).detach();
        cx.subscribe(&model_analyzer, |_, _, _: &state::ModelAnalysisUpdated, cx| {
            cx.notify();
        })
        .detach();
        cx.observe(&search, |_, _, cx| cx.notify()).detach();
        let chrome = Chrome::entity(cx);
        cx.observe(&chrome, |_, _, cx| cx.notify()).detach();

        Self {
            settings,
            session,
            outputs,
            scrollbar,
            log_filter: None,
            search,
            visible: false,
            copied_until: None,
        }
    }

    pub(crate) fn set_visible(&mut self, visible: bool, cx: &mut Context<Self>) {
        if self.visible == visible {
            return;
        }
        self.visible = visible;
        cx.notify();
    }

    pub(crate) fn escape(&mut self, cx: &mut Context<Self>) {
        if !self.search.read(cx).text().is_empty() {
            self.search.update(cx, |input, cx| input.set_text("", cx));
            return;
        }
        if router::trail(cx).read(cx).can_go_back() {
            router::back(cx);
        }
    }

    fn header(&self, show_fps: bool, cx: &mut Context<Self>) -> AnyElement {
        let theme = *cx.theme();
        let can_back = router::trail(cx).read(cx).can_go_back();
        let log_path = state::log_file();

        let left = div()
            .flex()
            .items_start()
            .gap_3()
            .min_w_0()
            .when(can_back, |this| {
                this.child(
                    Button::new("diagnostics-back")
                        .ghost()
                        .small()
                        .icon("icons/chevron-left.svg")
                        .tooltip("nav-back")
                        .on_click(|_, _, cx| router::back(cx)),
                )
            })
            .child(
                div()
                    .flex()
                    .flex_col()
                    .gap_1()
                    .min_w_0()
                    .child(
                        div()
                            .flex()
                            .items_center()
                            .gap_2()
                            .child(
                                svg()
                                    .path(icons::path("icons/gauge.svg"))
                                    .size(px(20.))
                                    .flex_none()
                                    .text_color(theme.primary),
                            )
                            .child(
                                Label::new(t!("settings-page-logs"))
                                    .title()
                                    .heading("diagnostics-title", 1),
                            ),
                    )
                    .child(
                        div()
                            .text_size(theme.text(Text::Small))
                            .text_color(theme.muted_foreground)
                            .child(t!("diagnostics-subtitle")),
                    ),
            );

        let right = div()
            .flex()
            .flex_wrap()
            .items_center()
            .gap_2()
            .child(
                div()
                    .flex()
                    .items_center()
                    .gap_2()
                    .px_3()
                    .h(theme.metrics.control_small + px(4.))
                    .rounded(theme.radius)
                    .border_1()
                    .border_color(theme.border)
                    .bg(theme.secondary)
                    .child(
                        div()
                            .text_size(theme.text(Text::Small))
                            .text_color(theme.foreground)
                            .whitespace_nowrap()
                            .child(t!("settings-fps-overlay")),
                    )
                    .child(
                        Switch::new("diag-fps-overlay", show_fps)
                            .name(t!("settings-fps-overlay"))
                            .on_click(cx.listener(move |this, _, _, cx| {
                                this.settings.update(cx, |settings, cx| {
                                    settings.set_show_fps_overlay(!show_fps, cx)
                                });
                            })),
                    ),
            )
            .child(
                Button::new("diagnostics-reset-stats")
                    .outline()
                    .small()
                    .icon("icons/refresh-cw.svg")
                    .label(t!("settings-telemetry-reset"))
                    .on_click(cx.listener(|_, _, _, cx| {
                        state::telemetry::reset_frame_stats();
                        cx.notify();
                    })),
            )
            .child(
                Button::new("diagnostics-open-log-file")
                    .outline()
                    .small()
                    .icon("icons/external-link.svg")
                    .label(t!("settings-log-open"))
                    .disabled(log_path.is_none())
                    .on_click(move |_, _, _| {
                        let Some(path) = &log_path else { return };
                        if let Err(error) =
                            crate::screens::settings::snapshot(path).and_then(open::that_detached)
                        {
                            log::warn!(
                                "diagnostics: cannot open a copy of {}: {error}",
                                path.display()
                            );
                        }
                    }),
            );

        div()
            .flex()
            .flex_wrap()
            .items_center()
            .justify_between()
            .gap_4()
            .child(left)
            .child(right)
            .into_any_element()
    }

    fn metrics_grid(&self, snap: &state::telemetry::TelemetrySnapshot, cx: &App) -> AnyElement {
        let theme = *cx.theme();
        let fps_dot = (snap.sample_count > 0).then_some(if snap.fps >= 50.0 {
            theme.status_success
        } else if snap.fps >= 25.0 {
            theme.status_warning
        } else {
            theme.status_error
        });

        let card = |label: SharedString, value: String, dot: Option<gpui::Hsla>| {
            div()
                .flex()
                .flex_col()
                .flex_1()
                .min_w(px(118.))
                .gap_1()
                .px_3()
                .py_2p5()
                .rounded(theme.radius)
                .border_1()
                .border_color(theme.border)
                .bg(theme.popover)
                .child(
                    div()
                        .flex()
                        .items_center()
                        .gap_1p5()
                        .child(
                            div()
                                .text_size(theme.text(Text::Tiny))
                                .text_color(theme.muted_foreground)
                                .truncate()
                                .child(label),
                        )
                        .when_some(dot, |this, color| {
                            this.child(div().size(px(6.)).rounded_full().flex_none().bg(color))
                        }),
                )
                .child(
                    div()
                        .text_size(theme.text(Text::Body))
                        .font_weight(FontWeight::SEMIBOLD)
                        .font_features(tabular())
                        .text_color(theme.foreground)
                        .truncate()
                        .child(value),
                )
        };

        div()
            .flex()
            .flex_wrap()
            .gap_2p5()
            .child(card("FPS".into(), format!("{:.1}", snap.fps), fps_dot))
            .child(card(
                "Avg".into(),
                format!("{:.2} ms", snap.avg_frame_ms),
                None,
            ))
            .child(card(
                "p50".into(),
                format!("{:.2} ms", snap.p50_frame_ms),
                None,
            ))
            .child(card(
                "p95".into(),
                format!("{:.2} ms", snap.p95_frame_ms),
                None,
            ))
            .child(card(
                "p99".into(),
                format!("{:.2} ms", snap.p99_frame_ms),
                None,
            ))
            .child(card(
                "RAM".into(),
                format!("{:.1} MiB", snap.rss_mib),
                None,
            ))
            .child(card(
                "CPU".into(),
                format!("{:.1}%", snap.cpu_percent),
                None,
            ))
            .child(card(
                t!("diagnostics-samples"),
                snap.sample_count.to_string(),
                None,
            ))
            .into_any_element()
    }

    fn runtime_card(&self, cx: &App) -> AnyElement {
        let theme = *cx.theme();
        let version: SharedString = match state::commit() {
            Some(commit) => format!("{} ({commit})", state::version()).into(),
            None => state::version().into(),
        };
        let service: SharedString = {
            let session = self.session.read(cx);
            if session.local_only() {
                t!("login-offline-title")
            } else {
                session
                    .provider_name()
                    .map(SharedString::from)
                    .unwrap_or_else(|| t!("common-not-connected"))
            }
        };
        let output: SharedString = match self.outputs.read(cx).current() {
            Some(device) => format!(
                "{} · {:.1} kHz",
                device.name,
                f64::from(device.format.rate) / 1000.0
            )
            .into(),
            None => t!("settings-output-idle"),
        };
        let log_path = state::log_file();
        let log_display: SharedString = log_path
            .as_ref()
            .map(|p| SharedString::from(p.display().to_string()))
            .unwrap_or_else(|| t!("common-not-available"));

        let kv = |label: SharedString, value: SharedString, trailing: Option<AnyElement>| {
            div()
                .flex()
                .items_center()
                .justify_between()
                .gap_3()
                .min_w_0()
                .py_1()
                .text_size(theme.text(Text::Small))
                .child(
                    div()
                        .flex_none()
                        .text_color(theme.muted_foreground)
                        .child(label),
                )
                .child(
                    div()
                        .flex()
                        .items_center()
                        .justify_end()
                        .gap_1p5()
                        .min_w_0()
                        .child(
                            div()
                                .min_w_0()
                                .truncate()
                                .text_color(theme.foreground)
                                .font_weight(FontWeight::MEDIUM)
                                .child(value),
                        )
                        .children(trailing),
                )
        };

        let copy_path = log_path.map(|path| {
            Button::new("diagnostics-copy-log-path")
                .ghost()
                .small()
                .icon("icons/copy.svg")
                .tooltip("common-copy")
                .on_click(move |_, _, cx| {
                    cx.write_to_clipboard(ClipboardItem::new_string(path.display().to_string()));
                })
                .into_any_element()
        });

        div()
            .flex()
            .flex_col()
            .gap_2()
            .min_w_0()
            .p_4()
            .rounded(theme.radius)
            .border_1()
            .border_color(theme.border)
            .bg(theme.popover)
            .child(
                div()
                    .flex()
                    .items_center()
                    .justify_between()
                    .gap_2()
                    .pb_1()
                    .border_b_1()
                    .border_color(theme.border)
                    .child(
                        Label::new(t!("diagnostics-runtime-title"))
                            .font_weight(FontWeight::SEMIBOLD)
                            .text_color(theme.foreground),
                    ),
            )
            .child(kv(t!("diagnostics-runtime-version"), version, None))
            .child(kv(t!("diagnostics-runtime-service"), service, None))
            .child(kv(t!("diagnostics-runtime-output"), output, None))
            .child(kv(
                t!("diagnostics-runtime-log-file"),
                log_display,
                copy_path,
            ))
            .into_any_element()
    }

    fn models_card(&self, cx: &App) -> AnyElement {
        let theme = *cx.theme();
        let sonata = Sonata::global(cx);
        let status = sonata.models.status(false);
        let (clap_count, beat_this_count, _) = sonata
            .cache_db
            .as_ref()
            .map(|db| db.count_model_analyses())
            .unwrap_or((0, 0, 0));
        let model_analyzer = sonata.model_analyzer.clone();
        let (warming_up, syncing, sync_summary) = {
            let analyzer = model_analyzer.read(cx);
            (
                analyzer.is_warming_up(),
                analyzer.is_syncing(),
                analyzer.last_sync_summary().map(str::to_owned),
            )
        };
        let diagnostics: Vec<(Option<String>, Option<String>)> = status
            .models
            .iter()
            .map(|entry| {
                let analyzer = model_analyzer.read(cx);
                (
                    analyzer.last_error(entry.kind).map(str::to_owned),
                    analyzer.last_skip_reason(entry.kind).map(str::to_owned),
                )
            })
            .collect();
        let scope = sonata.session.read(cx).provider_slug().unwrap_or("local");
        let taste_summary = sonata
            .stats_db
            .as_ref()
            .and_then(|db| db.summarize_taste_clusters(scope).ok())
            .filter(|summary| {
                summary.cluster_count > 0
                    || summary.total_samples > 0
                    || !summary.top_moods.is_empty()
            });
        let total_mib = status.total_bytes as f64 / (1024.0 * 1024.0);
        let total_models = status.models.len();
        let verified_count = status.models.iter().filter(|m| m.verified).count();
        let badge_color = if verified_count == total_models && total_models > 0 {
            theme.status_success
        } else if verified_count > 0 {
            theme.status_warning
        } else {
            theme.status_error
        };
        let badge_label = if verified_count == total_models && total_models > 0 {
            t!("diagnostics-models-verified")
        } else if verified_count > 0 {
            t!(
                "settings-models-partial-health",
                verified = verified_count,
                total = total_models
            )
        } else {
            t!("diagnostics-models-degraded")
        };

        let rows = status
            .models
            .into_iter()
            .zip(diagnostics)
            .map(|(entry, (last_error, last_skip))| {
                let exists = entry.path.is_file();
                let color = if entry.verified {
                    theme.status_success
                } else if exists {
                    theme.status_warning
                } else {
                    theme.status_error
                };
                let state_text = if entry.verified {
                    t!("diagnostics-model-ok")
                } else if exists {
                    t!("diagnostics-model-hash")
                } else {
                    t!("diagnostics-model-missing")
                };
                let count = match entry.kind.as_key() {
                    "clap_audio" => clap_count,
                    "beat_this" => beat_this_count,
                    "silero_vad" => beat_this_count,
                    _ => 0,
                };
                let mib = entry.size_bytes as f64 / (1024.0 * 1024.0);
                let note = last_error
                    .map(|e| (e, theme.status_error))
                    .or_else(|| last_skip.map(|s| (s, theme.status_warning)));
                div()
                    .flex()
                    .flex_col()
                    .gap_0p5()
                    .min_w_0()
                    .py_1()
                    .child(
                        div()
                            .flex()
                            .items_center()
                            .justify_between()
                            .gap_3()
                            .min_w_0()
                            .text_size(theme.text(Text::Small))
                            .child(
                                div()
                                    .flex()
                                    .items_center()
                                    .gap_2()
                                    .min_w_0()
                                    .child(
                                        div()
                                            .flex_none()
                                            .font_weight(FontWeight::MEDIUM)
                                            .text_color(theme.foreground)
                                            .child(entry.kind.spec().display_name.to_owned()),
                                    )
                                    .child(
                                        div()
                                            .min_w_0()
                                            .truncate()
                                            .text_color(theme.muted_foreground)
                                            .child(entry.filename),
                                    ),
                            )
                            .child(
                                div()
                                    .flex()
                                    .flex_none()
                                    .items_center()
                                    .gap_2()
                                    .font_features(tabular())
                                    .child(
                                        div()
                                            .text_size(theme.text(Text::Tiny))
                                            .text_color(theme.muted_foreground)
                                            .child(t!(
                                                "settings-models-analyzed-count",
                                                count = count
                                            )),
                                    )
                                    .child(
                                        div()
                                            .text_color(theme.muted_foreground)
                                            .child(format!("{mib:.1} MiB")),
                                    )
                                    .child(
                                        div()
                                            .px_1p5()
                                            .py_0p5()
                                            .rounded(theme.radius)
                                            .text_size(theme.text(Text::Tiny))
                                            .font_weight(FontWeight::SEMIBOLD)
                                            .text_color(color)
                                            .bg(color.opacity(0.14))
                                            .child(state_text),
                                    ),
                            ),
                    )
                    .when_some(note, |this, (msg, note_color)| {
                        this.child(
                            div()
                                .min_w_0()
                                .truncate()
                                .text_size(theme.text(Text::Tiny))
                                .text_color(note_color)
                                .child(msg),
                        )
                    })
            });

        let warmup_label: SharedString = if warming_up {
            "Warming up…".into()
        } else {
            "Warm up CLAP library".into()
        };
        let warmup_entity = model_analyzer.clone();
        let sync_label: SharedString = if syncing {
            "Checking…".into()
        } else {
            "Check HF updates".into()
        };
        let sync_entity = model_analyzer.clone();

        div()
            .flex()
            .flex_col()
            .gap_2()
            .min_w_0()
            .p_4()
            .rounded(theme.radius)
            .border_1()
            .border_color(theme.border)
            .bg(theme.popover)
            .child(
                div()
                    .flex()
                    .flex_wrap()
                    .items_center()
                    .justify_between()
                    .gap_2()
                    .pb_1()
                    .border_b_1()
                    .border_color(theme.border)
                    .child(
                        Label::new(t!("settings-telemetry-models"))
                            .font_weight(FontWeight::SEMIBOLD)
                            .text_color(theme.foreground),
                    )
                    .child(
                        div()
                            .flex()
                            .flex_wrap()
                            .items_center()
                            .gap_2()
                            .child(
                                div()
                                    .text_size(theme.text(Text::Tiny))
                                    .text_color(theme.muted_foreground)
                                    .font_features(tabular())
                                    .child(format!("{total_mib:.1} MiB")),
                            )
                            .child(
                                Button::new("diagnostics-models-warm-up")
                                    .outline()
                                    .small()
                                    .disabled(warming_up)
                                    .label(warmup_label)
                                    .on_click(move |_, _, cx| {
                                        warmup_entity.update(cx, |m, cx| m.warm_up_library(cx));
                                    }),
                            )
                            .child(
                                Button::new("diagnostics-models-check-hf-updates")
                                    .outline()
                                    .small()
                                    .disabled(syncing)
                                    .label(sync_label)
                                    .on_click(move |_, _, cx| {
                                        sync_entity.update(cx, |m, cx| m.sync_hf_models(true, cx));
                                    }),
                            )
                            .child(Badge::text(badge_label).text_color(badge_color)),
                    ),
            )
            .when_some(sync_summary, |this, summary| {
                this.child(
                    div()
                        .min_w_0()
                        .truncate()
                        .text_size(theme.text(Text::Tiny))
                        .text_color(theme.muted_foreground)
                        .child(summary),
                )
            })
            .children(rows)
            .when_some(taste_summary, |this, summary| {
                this.child(super::settings::taste_cluster_summary_block(
                    &summary, &theme,
                ))
            })
            .into_any_element()
    }

    fn logs_card(&self, cx: &mut Context<Self>) -> AnyElement {
        let theme = *cx.theme();
        let active_level = self.log_filter;
        let query = self.search.read(cx).text().trim().to_lowercase();
        let all_entries = state::telemetry::snapshot_logs(None);
        let counts = [
            all_entries.len(),
            all_entries
                .iter()
                .filter(|e| e.level <= Level::Error)
                .count(),
            all_entries
                .iter()
                .filter(|e| e.level <= Level::Warn)
                .count(),
            all_entries
                .iter()
                .filter(|e| e.level <= Level::Info)
                .count(),
            all_entries
                .iter()
                .filter(|e| e.level <= Level::Debug)
                .count(),
        ];

        let filtered: Vec<_> = all_entries
            .into_iter()
            .filter(|entry| active_level.is_none_or(|min| entry.level <= min))
            .filter(|entry| {
                query.is_empty()
                    || entry.target.to_lowercase().contains(&query)
                    || entry.message.to_lowercase().contains(&query)
            })
            .collect();

        let copy_text = filtered
            .iter()
            .map(|e| format!("{} [{}] {}: {}", e.timestamp, e.level, e.target, e.message))
            .collect::<Vec<_>>()
            .join("\n");
        let copied = self
            .copied_until
            .is_some_and(|until| Instant::now() < until);
        let log_path = state::log_file();

        let filters = LEVEL_FILTERS
            .into_iter()
            .zip(counts)
            .map(|((level, id, key), count)| {
                let selected = active_level == level;
                let label = format!("{} ({count})", i18n::lookup(key, None));
                let mut button = Button::new(id)
                    .small()
                    .label(label)
                    .on_click(cx.listener(move |this, _, _, cx| {
                        this.log_filter = level;
                        cx.notify();
                    }));
                if !selected {
                    button = button.outline();
                }
                button
            });

        let body: AnyElement = if filtered.is_empty() {
            div()
                .min_h(px(220.))
                .flex()
                .items_center()
                .justify_center()
                .p_6()
                .text_size(theme.text(Text::Small))
                .text_color(theme.muted_foreground)
                .child(t!("settings-logs-empty"))
                .into_any_element()
        } else {
            div()
                .id("diagnostics-logs-scroll")
                .min_h(px(300.))
                .max_h(px(480.))
                .overflow_y_scroll()
                .p_3()
                .flex()
                .flex_col()
                .gap_1p5()
                .children(filtered.into_iter().rev().enumerate().map(|(idx, entry)| {
                    let level_color = match entry.level {
                        Level::Error => theme.status_error,
                        Level::Warn => theme.status_warning,
                        Level::Info => theme.status_info,
                        Level::Debug | Level::Trace => theme.muted_foreground,
                    };
                    div()
                        .id(("diag-log-entry", idx))
                        .flex()
                        .items_start()
                        .gap_2p5()
                        .min_w_0()
                        .text_size(theme.text(Text::Tiny))
                        .font_features(tabular())
                        .child(
                            div()
                                .flex_none()
                                .w(px(62.))
                                .text_color(theme.muted_foreground)
                                .child(entry.timestamp),
                        )
                        .child(
                            div()
                                .flex_none()
                                .w(px(50.))
                                .flex()
                                .justify_center()
                                .px_1()
                                .py_0p5()
                                .rounded(theme.radius)
                                .font_weight(FontWeight::SEMIBOLD)
                                .text_color(level_color)
                                .bg(level_color.opacity(0.14))
                                .child(SharedString::from(entry.level.to_string())),
                        )
                        .child(
                            div()
                                .flex_none()
                                .max_w(px(190.))
                                .truncate()
                                .text_color(theme.muted_foreground)
                                .child(entry.target),
                        )
                        .child(
                            div()
                                .flex_1()
                                .min_w_0()
                                .text_color(theme.foreground)
                                .child(entry.message),
                        )
                }))
                .into_any_element()
        };

        div()
            .flex()
            .flex_col()
            .min_w_0()
            .rounded(theme.radius)
            .border_1()
            .border_color(theme.border)
            .bg(theme.popover)
            .child(
                div()
                    .p_3()
                    .border_b_1()
                    .border_color(theme.border)
                    .flex()
                    .flex_col()
                    .gap_2p5()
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
                                    .flex_col()
                                    .gap_0p5()
                                    .min_w_0()
                                    .child(
                                        Label::new(t!("settings-logs-title"))
                                            .font_weight(FontWeight::SEMIBOLD)
                                            .text_color(theme.foreground),
                                    )
                                    .child(
                                        div()
                                            .text_size(theme.text(Text::Small))
                                            .text_color(theme.muted_foreground)
                                            .child(t!("settings-logs-detail")),
                                    ),
                            )
                            .child(
                                div()
                                    .flex()
                                    .flex_wrap()
                                    .items_center()
                                    .gap_1p5()
                                    .child(
                                        Button::new("diag-logs-copy")
                                            .outline()
                                            .small()
                                            .icon(if copied {
                                                "icons/check.svg"
                                            } else {
                                                "icons/copy.svg"
                                            })
                                            .label(if copied {
                                                t!("diagnostics-copied")
                                            } else {
                                                t!("settings-logs-copy")
                                            })
                                            .on_click(cx.listener(move |this, _, _, cx| {
                                                cx.write_to_clipboard(ClipboardItem::new_string(
                                                    copy_text.clone(),
                                                ));
                                                this.copied_until =
                                                    Some(Instant::now() + COPIED_HOLD);
                                                cx.spawn(async move |this, cx| {
                                                    cx.background_executor()
                                                        .timer(COPIED_HOLD)
                                                        .await;
                                                    this.update(cx, |this, cx| {
                                                        this.copied_until = None;
                                                        cx.notify();
                                                    })
                                                    .ok();
                                                })
                                                .detach();
                                                cx.notify();
                                            })),
                                    )
                                    .child(
                                        Button::new("diag-logs-clear")
                                            .outline()
                                            .small()
                                            .icon("icons/trash-2.svg")
                                            .label(t!("settings-logs-clear"))
                                            .on_click(cx.listener(|_, _, _, cx| {
                                                state::telemetry::clear_logs();
                                                cx.notify();
                                            })),
                                    )
                                    .child(
                                        Button::new("diag-logs-open-file")
                                            .outline()
                                            .small()
                                            .icon("icons/folder-open.svg")
                                            .label(t!("settings-log-open"))
                                            .disabled(log_path.is_none())
                                            .on_click(move |_, _, _| {
                                                let Some(path) = &log_path else { return };
                                                if let Err(error) =
                                                    crate::screens::settings::snapshot(path)
                                                        .and_then(open::that_detached)
                                                {
                                                    log::warn!(
                                                        "diagnostics: cannot open a copy of {}: {error}",
                                                        path.display()
                                                    );
                                                }
                                            }),
                                    ),
                            ),
                    )
                    .child(
                        div()
                            .flex()
                            .flex_wrap()
                            .items_center()
                            .justify_between()
                            .gap_2()
                            .child(div().flex().flex_wrap().gap_1p5().children(filters))
                            .child(
                                div()
                                    .w(px(260.))
                                    .max_w_full()
                                    .child(self.search.clone()),
                            ),
                    ),
            )
            .child(body)
            .into_any_element()
    }
}

impl Render for DiagnosticsView {
    fn render(&mut self, window: &mut Window, cx: &mut Context<Self>) -> impl IntoElement {
        let theme = *cx.theme();
        let show_fps = self.settings.read(cx).show_fps_overlay();
        let snap = if self.visible && !show_fps {
            window.request_animation_frame();
            state::telemetry::record_frame()
        } else {
            state::telemetry::telemetry_snapshot()
        };
        let two_cols = Chrome::content(window, cx) >= px(820.);

        Page::new("diagnostics", &self.scrollbar)
            .side(theme.metrics.inset)
            .child(
                div()
                    .id("diagnostics-region")
                    .role(Role::Region)
                    .aria_label(t!("settings-page-logs"))
                    .w_full()
                    .flex()
                    .justify_center()
                    .child(
                        div()
                            .w_full()
                            .max_w(px(1080.))
                            .flex()
                            .flex_col()
                            .gap_5()
                            .pt(theme.metrics.inset)
                            .pb(theme.metrics.inset * 2.)
                            .child(self.header(show_fps, cx))
                            .child(self.metrics_grid(&snap, cx))
                            .child(
                                div()
                                    .grid()
                                    .grid_cols(if two_cols { 2 } else { 1 })
                                    .gap_4()
                                    .child(self.runtime_card(cx))
                                    .child(self.models_card(cx)),
                            )
                            .child(self.logs_card(cx)),
                    ),
            )
    }
}
