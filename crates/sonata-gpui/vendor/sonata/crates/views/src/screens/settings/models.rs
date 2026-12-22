use gpui::accesskit::Role;
use gpui::prelude::*;
use gpui::{AnyElement, App, Context, FontWeight, MouseUpEvent, SharedString, div, px};
use i18n::t;
use router::{Destination, navigate};
use state::Sonata;
use ui::{ActiveTheme as _, Badge, Button, Label, Scrubber, Switch, Text, tabular};

use super::Row;
use super::{Group, SettingsView, Slot};

const CROSSFADE_MIN_SECS: u8 = 0;
const CROSSFADE_MAX_SECS: u8 = 12;
const CROSSFADE_WIDTH: f32 = 1.;
const CROSSFADE_LABEL: f32 = 0.7;

impl SettingsView {
    pub(super) fn models_groups(&self, cx: &App) -> Vec<Group> {
        let _ = cx;
        vec![
            Group::new("settings-group-models-status").rows([Slot::ModelsStatus]),
            Group::new("Beat This! small0 (MIT)").rows([
                Slot::BeatThisEnabled,
                Slot::AutomixEnabled,
                Slot::CrossfadeSecs,
            ]),
            Group::new("CLAP Audio (Apache-2.0)").rows([Slot::ClapEnabled, Slot::DiscoveryEnabled]),
            Group::new("Hugging Face model updates").rows([Slot::HfAutoUpdateEnabled]),
        ]
    }

    pub(super) fn models_status_card(&self, cx: &mut Context<Self>) -> AnyElement {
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
                let spec = entry.kind.spec();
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
                let note = last_error.map(|e| (e, theme.status_error)).or_else(|| {
                    last_skip.map(|s| (s, theme.status_warning))
                });
                div()
                    .flex()
                    .flex_col()
                    .gap_0p5()
                    .min_w_0()
                    .py_1p5()
                    .child(
                        div()
                            .flex()
                            .flex_wrap()
                            .items_center()
                            .justify_between()
                            .gap_3()
                            .min_w_0()
                            .text_size(theme.text(Text::Small))
                            .child(
                                div()
                                    .flex()
                                    .flex_col()
                                    .gap_0p5()
                                    .min_w_0()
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
                                                    .child(spec.display_name.to_owned()),
                                            )
                                            .child(
                                                div()
                                                    .flex_none()
                                                    .text_size(theme.text(Text::Tiny))
                                                    .text_color(theme.muted_foreground)
                                                    .font_features(tabular())
                                                    .child(format!(
                                                        "v{} · {}",
                                                        spec.model_version, spec.license
                                                    )),
                                            ),
                                    )
                                    .child(
                                        div()
                                            .min_w_0()
                                            .truncate()
                                            .text_size(theme.text(Text::Tiny))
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
                                            .text_size(theme.text(Text::Tiny))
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
            .my_1()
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
                    .pb_2()
                    .border_b_1()
                    .border_color(theme.border)
                    .child(
                        div()
                            .flex()
                            .items_center()
                            .gap_2()
                            .child(
                                Label::new(t!("settings-telemetry-models"))
                                    .font_weight(FontWeight::SEMIBOLD)
                                    .text_color(theme.foreground),
                            )
                            .child(Badge::text(badge_label).text_color(badge_color)),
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
                                Button::new("models-warm-up")
                                    .outline()
                                    .small()
                                    .disabled(warming_up)
                                    .label(warmup_label)
                                    .on_click(move |_, _, cx| {
                                        warmup_entity.update(cx, |m, cx| m.warm_up_library(cx));
                                    }),
                            )
                            .child(
                                Button::new("models-check-hf-updates")
                                    .outline()
                                    .small()
                                    .disabled(syncing)
                                    .label(sync_label)
                                    .on_click(move |_, _, cx| {
                                        sync_entity.update(cx, |m, cx| m.sync_hf_models(true, cx));
                                    }),
                            )
                            .child(
                                Button::new("models-open-diagnostics")
                                    .outline()
                                    .small()
                                    .icon("icons/gauge.svg")
                                    .label(t!("settings-models-open-diagnostics"))
                                    .on_click(|_, _, cx| navigate(Destination::Diagnostics, cx)),
                            ),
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
            .child(
                div()
                    .flex()
                    .flex_col()
                    .gap_1()
                    .pt(px(2.))
                    .children(rows),
            )
            .when_some(taste_summary, |this, summary| {
                this.child(taste_cluster_summary_block(&summary, &theme))
            })
            .into_any_element()
    }

    pub(super) fn beat_this_enabled_row(&self, cx: &mut Context<Self>) -> AnyElement {
        let on = self.settings.read(cx).ai_beat_this_enabled();
        Row::switch(
            "Beat This! small0 (MIT)".into(),
            Switch::new("ai-beat-this-enabled", on).on_click(cx.listener(move |this, _, _, cx| {
                this.settings.update(cx, |settings, cx| {
                    settings.set_ai_beat_this_enabled(!on, cx);
                });
            })),
        )
        .detail(
            "Extract beats, downbeats, tempo, vocal activity (Silero VAD), and cue points locally for Automix".into(),
        )
        .into_any_element()
    }

    pub(super) fn automix_enabled_row(&self, cx: &mut Context<Self>) -> AnyElement {
        let settings = self.settings.read(cx);
        let beat_this_on = settings.ai_beat_this_enabled();
        let on = settings.ai_automix_enabled();
        Row::switch(
            t!("settings-automix-enabled"),
            Switch::new("ai-automix-enabled", on)
                .disabled(!beat_this_on)
                .on_click(cx.listener(move |this, _, _, cx| {
                    this.settings.update(cx, |settings, cx| {
                        settings.set_ai_automix_enabled(!on, cx);
                    });
                })),
        )
        .detail("Use Beat This! beat/downbeat cues and smooth fade ramps between tracks".into())
        .disabled(!beat_this_on)
        .into_any_element()
    }

    pub(super) fn crossfade_secs_row(&self, cx: &mut Context<Self>) -> AnyElement {
        let theme = *cx.theme();
        let settings = self.settings.read(cx);
        let enabled = settings.ai_beat_this_enabled() && settings.ai_automix_enabled();
        let current = self
            .pending_crossfade
            .unwrap_or_else(|| settings.ai_crossfade_secs())
            .clamp(CROSSFADE_MIN_SECS, CROSSFADE_MAX_SECS);
        let span = (CROSSFADE_MAX_SECS - CROSSFADE_MIN_SECS) as f32;
        let fraction = (current - CROSSFADE_MIN_SECS) as f32 / span;
        let value_label: SharedString = if current == 0 {
            t!("settings-sleep-off")
        } else {
            t!("settings-crossfade-secs-value", secs = u64::from(current))
        };

        let control = div()
            .flex()
            .items_center()
            .gap_3()
            .child(
                Label::new(value_label.clone())
                    .spoken("settings-crossfade-value")
                    .flex_none()
                    .w(theme.metrics.cover * CROSSFADE_LABEL)
                    .whitespace_nowrap()
                    .text_right()
                    .text_color(if enabled && current > 0 {
                        theme.foreground
                    } else {
                        theme.muted_foreground
                    }),
            )
            .child(
                div()
                    .id("settings-crossfade-slider")
                    .role(Role::Group)
                    .aria_label(t!("settings-crossfade-secs"))
                    .w(theme.metrics.cover * CROSSFADE_WIDTH)
                    .child(
                        Scrubber::new(&self.crossfade, fraction)
                            .name(t!("settings-crossfade-secs"))
                            .value(value_label)
                            .colors(
                                theme.progress_bar,
                                theme.muted_foreground.opacity(0.3),
                                theme.foreground,
                            )
                            .on_move(cx.listener(move |this, fraction: &f32, _, cx| {
                                let next = CROSSFADE_MIN_SECS
                                    + (fraction.clamp(0., 1.) * span).round() as u8;
                                this.pending_crossfade = Some(next);
                                cx.notify();
                            }))
                            .on_release(cx.listener(|this, _: &MouseUpEvent, _, cx| {
                                let Some(secs) = this.pending_crossfade.take() else {
                                    return;
                                };
                                this.settings.update(cx, |settings, cx| {
                                    settings.set_ai_crossfade_secs(secs, cx);
                                });
                            })),
                    ),
            );

        Row::new(t!("settings-crossfade-secs"), control)
            .detail(t!("settings-crossfade-secs-detail"))
            .disabled(!enabled)
            .into_any_element()
    }

    pub(super) fn clap_enabled_row(&self, cx: &mut Context<Self>) -> AnyElement {
        let on = self.settings.read(cx).ai_clap_enabled();
        Row::switch(
            "CLAP Audio (Apache-2.0)".into(),
            Switch::new("ai-clap-enabled", on).on_click(cx.listener(move |this, _, _, cx| {
                this.settings.update(cx, |settings, cx| {
                    settings.set_ai_clap_enabled(!on, cx);
                });
            })),
        )
        .detail(
            "Extract 512-D zero-shot audio embeddings and mood anchors locally for taste clustering and similarity".into(),
        )
        .into_any_element()
    }

    pub(super) fn discovery_enabled_row(&self, cx: &mut Context<Self>) -> AnyElement {
        let on = self.settings.read(cx).ai_discovery_enabled();
        Row::switch(
            "Discovery Mixes".into(),
            Switch::new("ai-discovery-enabled", on).on_click(cx.listener(move |this, _, _, cx| {
                this.settings.update(cx, |settings, cx| {
                    settings.set_ai_discovery_enabled(!on, cx);
                });
            })),
        )
        .detail(
            "Build personalized discovery mixes from your CLAP taste clusters and listening history".into(),
        )
        .into_any_element()
    }

    pub(super) fn hf_auto_update_enabled_row(&self, cx: &mut Context<Self>) -> AnyElement {
        let on = self.settings.read(cx).ai_hf_auto_update_models();
        Row::switch(
            "Auto-update from Hugging Face".into(),
            Switch::new("ai-hf-auto-update-enabled", on).on_click(cx.listener(
                move |this, _, _, cx| {
                    this.settings.update(cx, |settings, cx| {
                        settings.set_ai_hf_auto_update_models(!on, cx);
                    });
                },
            )),
        )
        .detail(
            "Check Hugging Face Hub for verified ONNX revisions of CLAP Audio, Beat This! small0, and Silero VAD".into(),
        )
        .into_any_element()
    }
}

pub(crate) fn taste_cluster_summary_block(
    summary: &state::TasteClusterSummary,
    theme: &ui::Theme,
) -> AnyElement {
    let pills = summary.top_moods.iter().take(6).map(|(label, score)| {
        let pct = (score * 100.0).clamp(0.0, 100.0);
        div()
            .px_2()
            .py_0p5()
            .rounded(theme.radius)
            .border_1()
            .border_color(theme.border)
            .bg(theme.secondary)
            .text_size(theme.text(Text::Tiny))
            .text_color(theme.foreground)
            .font_features(tabular())
            .child(format!("{label} {pct:.0}%"))
    });

    div()
        .flex()
        .flex_col()
        .gap_1p5()
        .pt_2()
        .mt_1()
        .border_t_1()
        .border_color(theme.border)
        .text_size(theme.text(Text::Tiny))
        .child(
            div()
                .flex()
                .items_center()
                .justify_between()
                .gap_2()
                .child(
                    div()
                        .font_weight(FontWeight::SEMIBOLD)
                        .text_color(theme.foreground)
                        .child("Taste clusters"),
                )
                .child(
                    div()
                        .text_color(theme.muted_foreground)
                        .font_features(tabular())
                        .child(format!(
                            "{} clusters · {} samples",
                            summary.cluster_count, summary.total_samples
                        )),
                ),
        )
        .when(!summary.top_moods.is_empty(), |this| {
            this.child(div().flex().flex_wrap().gap_1p5().children(pills))
        })
        .into_any_element()
}
