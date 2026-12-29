//! Context-aware, category-tabbed settings modal schema, entry builder, and renderer.
//!
//! 1. **Row & Category Registry (`SettingsRow`, `SettingsCategory`)**: Typed setting rows organized
//!    into 5 categories (`Platform`, `Audio`, `Appearance`, `Storage`, `System`) plus `All`.
//! 2. **Context-Aware Builder (`build_settings_entries`)**: Hides obsolete or irrelevant rows
//!    (e.g. YouTube-only FLAC upgrade/JioSaavn/browser rows on lossless platforms, Hyprland opacity
//!    outside Hyprland, and disabled feature sub-rows).
//! 3. **Renderer (`render_settings`)**: Draws clickable category tabs, row counter,
//!    right-edge scroll indicator, toggles, and localized descriptions/hints.

use super::audio::audio_device_display_name;
use super::sized_popup;
use crate::app::App;
use ratatui::layout::{Alignment, Constraint, Direction, Layout, Rect};
use ratatui::style::{Modifier, Style};
use ratatui::text::{Line, Span};
use ratatui::widgets::{Block, BorderType, Borders, Clear, Paragraph, Wrap};
use ratatui::Frame;
use sonata_core::providers::CatalogProvider;
use sonata_core::updater::CURRENT_VERSION;
use sonata_runtime::config::{sanitize_crossfade_secs, AppConfig};
use sonata_runtime::hyprland;

pub(crate) const SETTINGS_TAB_COUNT: usize = 6;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum SettingsCategory {
    All = 0,
    Platform = 1,
    Audio = 2,
    Appearance = 3,
    Storage = 4,
    System = 5,
}

impl SettingsCategory {
    pub(crate) const fn from_tab(idx: usize) -> Self {
        match idx {
            1 => Self::Platform,
            2 => Self::Audio,
            3 => Self::Appearance,
            4 => Self::Storage,
            5 => Self::System,
            _ => Self::All,
        }
    }
}

/// Typed identifiers for every row rendered in the TUI settings modal.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum SettingsRow {
    StreamingPlatform,
    ProviderAccounts,
    PersonalOnlyMode,
    JioSaavn,
    AttributePersonalToYtm,
    LocalMusic,
    Servers,
    AudioQuality,
    HifiSubstitution,
    Autoplay,
    PlaybackSpeed,
    SkipSilence,
    GaplessPlayback,
    Crossfade,
    Automix,
    ClapModel,
    Discovery,
    HfAutoUpdate,
    ModelsStatus,
    SleepTimer,
    Normalization,
    Equalizer,
    AudioDevice,
    AudioExclusive,
    AudioPipeline,
    LyricsTranslate,
    LyricsRomanize,
    Language,
    ColorTheme,
    TransparentBg,
    HyprOpacity,
    CacheLimit,
    DownloadsLimit,
    DownloadsDir,
    ClearDownloads,
    AutoDownloadLiked,
    AutoUpgradeFlac,
    UpdateDownloadsNow,
    SmartSyncInterval,
    ActiveUserCounter,
    DiscordRpc,
    DiscordAccount,
    LastFm,
    ListenBrainz,
    ListeningStats,
    BrowserSession,
    VersionUpdates,
    Extensions,
}

#[cfg(test)]
pub(crate) fn settings_popup_rect(area: Rect, row_count: usize) -> Rect {
    let target_h = (row_count as u16 + 5).min(area.height);
    sized_popup(40, 84, target_h, area)
}

pub(crate) fn settings_label_width(row_width: u16) -> u16 {
    32.min(row_width.saturating_sub(16))
}

pub(crate) enum SettingValueKind {
    Toggle(bool, &'static str, &'static str),
    Text(String),
    OpacityBar(f32),
    ThemeSwatch(String),
    UpdateBadge(String, bool),
}

pub(crate) struct SettingEntry {
    pub(crate) row: SettingsRow,
    pub(crate) category: SettingsCategory,
    pub(crate) section: Option<&'static str>,
    pub(crate) label: &'static str,
    pub(crate) description: &'static str,
    pub(crate) value: SettingValueKind,
    pub(crate) adjustable: bool,
}

pub(crate) fn visible_settings_count(app: &App) -> usize {
    build_settings_entries(app).len()
}

pub(crate) fn settings_row_at(app: &App, idx: usize) -> Option<SettingsRow> {
    build_settings_entries(app).get(idx).map(|e| e.row)
}

pub(crate) fn settings_row_index(app: &App, row: SettingsRow) -> usize {
    build_settings_entries(app)
        .iter()
        .position(|e| e.row == row)
        .unwrap_or(0)
}

pub(crate) fn build_settings_entries(app: &App) -> Vec<SettingEntry> {
    let s = sonata_runtime::i18n::strings(app.config.language);
    let transparent = app.effective_transparent_bg();
    let on_hyprland = hyprland::is_hyprland();
    let opacity = app.effective_hyprland_opacity();
    let active_provider = app.catalog.active_provider();
    let is_ytm = active_provider == CatalogProvider::YouTubeMusic;

    let (update_label, has_update) = match &app.update_info {
        Some(info) if info.update_available => (
            format!("v{CURRENT_VERSION} → v{}", info.latest_version),
            true,
        ),
        Some(_) => (format!("v{CURRENT_VERSION} · {}", s.up_to_date), false),
        None => (
            format!("v{CURRENT_VERSION} · {}", s.check_update_hint),
            false,
        ),
    };

    let dl_limit_text =
        AppConfig::downloads_limit_label_for(app.config.language, app.config.downloads_limit_gb);
    let dl_dir_text = app
        .config
        .effective_downloads_dir()
        .to_string_lossy()
        .into_owned();
    let dl_usage_text = format!(
        "{:.1} MB · {} {}",
        app.downloads_total_bytes as f64 / (1024.0 * 1024.0),
        app.downloaded_tracks.len(),
        s.tracks
    );
    let servers_text = if app.server_profiles.is_empty() {
        s.none_enter_to_add.to_string()
    } else {
        format!("{} {}", app.server_profiles.len(), s.configured_enter)
    };
    let local_text = if !app.config.local_music_enabled {
        s.disabled.to_string()
    } else if app.local_scanning {
        s.scanning.to_string()
    } else {
        format!(
            "{} {} · {} {}",
            app.config.effective_local_music_dirs().len(),
            s.folders,
            app.local_scan.tracks.len(),
            s.tracks
        )
    };
    let jio_status = if app.config.personal_only_mode && app.config.jiosaavn_enabled {
        s.off
    } else {
        s.enabled_320k
    };
    let eq_preset_label = app.current_eq_preset_label();
    let eq_summary = format!(
        "{} · {}",
        if app.config.eq_enabled {
            s.on_label
        } else {
            s.off
        },
        eq_preset_label
    );
    let device_display = audio_device_display_name(app, s);
    let device_value = if app.audio_pipeline.device_fallback_active {
        format!(
            "{} {device_display} → {}",
            crate::ui::icons::WARN,
            s.output_device_auto
        )
    } else {
        device_display
    };
    let device_desc = if app.audio_pipeline.device_fallback_active {
        s.output_device_fallback_notice
    } else {
        s.output_device_desc
    };
    let exclusive_unsupported =
        app.config.audio_exclusive && !app.audio_pipeline.exclusive_supported;
    let exclusive_value = if exclusive_unsupported {
        SettingValueKind::Text(format!(
            "{} {} · {}",
            crate::ui::icons::BULLET,
            s.enabled,
            s.output_shared
        ))
    } else {
        SettingValueKind::Toggle(app.config.audio_exclusive, s.enabled, s.disabled)
    };
    let exclusive_desc = if exclusive_unsupported {
        s.exclusive_unsupported_notice
    } else {
        s.exclusive_mode_desc
    };
    let pipeline_summary = format!(
        "{} · {}",
        if app.is_bit_transparent_dsp() {
            s.bit_transparent
        } else {
            s.active_dsp
        },
        if app.config.audio_exclusive && app.audio_pipeline.exclusive_supported {
            s.output_exclusive
        } else {
            s.output_shared
        }
    );

    let provider_state = app.catalog.active_provider_state(app.ytm_profile.clone());
    let connected_count = provider_state
        .accounts
        .iter()
        .filter(|a| a.signed_in)
        .count();
    let active_user = app
        .active_profile
        .as_ref()
        .or_else(|| {
            provider_state
                .accounts
                .iter()
                .find(|a| a.provider == active_provider && a.signed_in)
                .and_then(|a| a.profile.as_ref())
        })
        .map(|p| p.name.trim())
        .filter(|n| !n.is_empty());
    let active_platform_value = match active_user {
        Some(name) => format!("{} ({name})", active_provider.display_name()),
        None => active_provider.display_name().to_string(),
    };
    let quality_label =
        sonata_runtime::i18n::audio_quality_label(app.config.language, app.config.audio_quality);
    let ext_count = app
        .resolver
        .extension_manager()
        .map_or(0, |m| m.snapshot().installed.len());

    let mut all = Vec::with_capacity(42);

    all.push(SettingEntry {
        row: SettingsRow::StreamingPlatform,
        category: SettingsCategory::Platform,
        section: Some(s.sources),
        label: s.streaming_platform,
        description: s.streaming_platform_desc,
        value: SettingValueKind::Text(active_platform_value),
        adjustable: true,
    });
    all.push(SettingEntry {
        row: SettingsRow::ProviderAccounts,
        category: SettingsCategory::Platform,
        section: None,
        label: s.provider_accounts,
        description: s.provider_accounts_desc,
        value: SettingValueKind::Text(format!("{connected_count}/4 · {}", s.open_action)),
        adjustable: true,
    });
    all.push(SettingEntry {
        row: SettingsRow::PersonalOnlyMode,
        category: SettingsCategory::Platform,
        section: None,
        label: s.personal_only_mode,
        description: s.personal_only_mode_desc,
        value: SettingValueKind::Toggle(app.config.personal_only_mode, s.enabled, s.disabled),
        adjustable: true,
    });
    all.push(SettingEntry {
        row: SettingsRow::LocalMusic,
        category: SettingsCategory::Platform,
        section: None,
        label: s.local_music,
        description: s.local_music_desc,
        value: SettingValueKind::Text(local_text),
        adjustable: true,
    });
    all.push(SettingEntry {
        row: SettingsRow::Servers,
        category: SettingsCategory::Platform,
        section: None,
        label: s.servers,
        description: s.servers_desc,
        value: SettingValueKind::Text(servers_text),
        adjustable: true,
    });
    if is_ytm {
        all.push(SettingEntry {
            row: SettingsRow::JioSaavn,
            category: SettingsCategory::Platform,
            section: None,
            label: s.jiosaavn_module,
            description: s.jiosaavn_module_desc,
            value: SettingValueKind::Toggle(app.config.jiosaavn_enabled, jio_status, s.disabled),
            adjustable: true,
        });
        all.push(SettingEntry {
            row: SettingsRow::AttributePersonalToYtm,
            category: SettingsCategory::Platform,
            section: None,
            label: s.attribute_personal_to_ytm,
            description: s.attribute_personal_to_ytm_desc,
            value: SettingValueKind::Toggle(
                app.config.scrobble_servers_to_ytm,
                s.enabled,
                s.disabled,
            ),
            adjustable: true,
        });
        all.push(SettingEntry {
            row: SettingsRow::BrowserSession,
            category: SettingsCategory::Platform,
            section: None,
            label: s.tui_browser_session,
            description: s.tui_browser_session_desc,
            value: SettingValueKind::Text(app.browser_label.clone()),
            adjustable: true,
        });
    }

    all.push(SettingEntry {
        row: SettingsRow::AudioQuality,
        category: SettingsCategory::Audio,
        section: Some(s.tui_sec_audio),
        label: s.audio_quality,
        description: s.audio_quality_desc,
        value: SettingValueKind::Text(quality_label.to_string()),
        adjustable: true,
    });
    if is_ytm {
        all.push(SettingEntry {
            row: SettingsRow::HifiSubstitution,
            category: SettingsCategory::Audio,
            section: None,
            label: s.hifi_upgrade,
            description: s.hifi_upgrade_desc,
            value: SettingValueKind::Toggle(app.config.hifi_substitution, s.enabled, s.disabled),
            adjustable: true,
        });
    }
    all.push(SettingEntry {
        row: SettingsRow::AudioDevice,
        category: SettingsCategory::Audio,
        section: None,
        label: s.output_device,
        description: device_desc,
        value: SettingValueKind::Text(device_value),
        adjustable: true,
    });
    all.push(SettingEntry {
        row: SettingsRow::AudioExclusive,
        category: SettingsCategory::Audio,
        section: None,
        label: s.exclusive_mode,
        description: exclusive_desc,
        value: exclusive_value,
        adjustable: true,
    });
    all.push(SettingEntry {
        row: SettingsRow::AudioPipeline,
        category: SettingsCategory::Audio,
        section: None,
        label: s.audio_pipeline_title,
        description: s.tui_audio_pipeline_hints,
        value: SettingValueKind::Text(pipeline_summary),
        adjustable: true,
    });
    all.push(SettingEntry {
        row: SettingsRow::Equalizer,
        category: SettingsCategory::Audio,
        section: None,
        label: s.equalizer_title,
        description: s.equalizer_desc,
        value: SettingValueKind::Text(eq_summary),
        adjustable: true,
    });
    all.push(SettingEntry {
        row: SettingsRow::Normalization,
        category: SettingsCategory::Audio,
        section: None,
        label: s.normalization,
        description: s.normalization_desc,
        value: SettingValueKind::Text(
            app.config
                .normalization_mode
                .label_for(app.config.language)
                .to_string(),
        ),
        adjustable: true,
    });
    all.push(SettingEntry {
        row: SettingsRow::Autoplay,
        category: SettingsCategory::Audio,
        section: None,
        label: s.autoplay,
        description: s.autoplay_desc,
        value: SettingValueKind::Toggle(app.config.autoplay, s.enabled, s.disabled),
        adjustable: true,
    });
    all.push(SettingEntry {
        row: SettingsRow::GaplessPlayback,
        category: SettingsCategory::Audio,
        section: None,
        label: s.gapless_playback,
        description: s.gapless_playback_desc,
        value: SettingValueKind::Toggle(app.config.gapless_enabled, s.enabled, s.disabled),
        adjustable: true,
    });
    all.push(SettingEntry {
        row: SettingsRow::Crossfade,
        category: SettingsCategory::Audio,
        section: None,
        label: s.crossfade,
        description: s.crossfade_desc,
        value: SettingValueKind::Text({
            let secs = sanitize_crossfade_secs(app.config.crossfade_secs);
            if app.video_mode && secs > 0 {
                format!("{secs}s ({})", s.video)
            } else if secs == 0 {
                s.off.to_string()
            } else {
                format!("{secs}s")
            }
        }),
        adjustable: true,
    });
    all.push(SettingEntry {
        row: SettingsRow::Automix,
        category: SettingsCategory::Audio,
        section: None,
        label: s.automix,
        description: s.beat_this_model_desc,
        value: SettingValueKind::Toggle(app.config.automix_enabled, s.enabled, s.disabled),
        adjustable: true,
    });
    all.push(SettingEntry {
        row: SettingsRow::ClapModel,
        category: SettingsCategory::Audio,
        section: None,
        label: "CLAP Audio Embeddings",
        description: "On-device 512-D LAION CLAP embeddings for taste clustering and similarity.",
        value: SettingValueKind::Toggle(app.config.clap_enabled, s.enabled, s.disabled),
        adjustable: true,
    });
    all.push(SettingEntry {
        row: SettingsRow::Discovery,
        category: SettingsCategory::Audio,
        section: None,
        label: "Music Discovery",
        description: "Taste-driven seed discovery via ListenBrainz and Last.fm similarity graphs.",
        value: SettingValueKind::Toggle(app.config.discovery_enabled, s.enabled, s.disabled),
        adjustable: true,
    });
    all.push(SettingEntry {
        row: SettingsRow::HfAutoUpdate,
        category: SettingsCategory::Audio,
        section: None,
        label: "HF Auto-Update Models",
        description:
            "Automatically fetch updated CLAP, BeatThis, and SileroVAD weights from Hugging Face.",
        value: SettingValueKind::Toggle(app.config.hf_auto_update_models, s.enabled, s.disabled),
        adjustable: true,
    });
    all.push(SettingEntry {
        row: SettingsRow::ModelsStatus,
        category: SettingsCategory::Audio,
        section: None,
        label: s.models_status_title,
        description: "Press Enter to check/update Hugging Face ONNX models now.",
        value: SettingValueKind::Text({
            use sonata_core::automix::{inspect_sonata_models_status, SonataModelKind};
            if app.hf_sync_inflight {
                "Syncing Hugging Face models...".to_string()
            } else {
                let st = inspect_sonata_models_status(app.automix_service.models_dir(), false);
                let clap_cnt = app
                    .cache_db
                    .as_ref()
                    .and_then(|db| db.count_clap_embeddings().ok())
                    .unwrap_or(0);
                let badge =
                    |kind: SonataModelKind| if st.is_verified(kind) { "✓" } else { "✗" };
                let health = format!(
                    "CLAP {} ({clap_cnt}) · BeatThis {} · SileroVAD {}",
                    badge(SonataModelKind::ClapAudio),
                    badge(SonataModelKind::BeatThis),
                    badge(SonataModelKind::SileroVad),
                );
                let base = if st.all_verified {
                    let mb = format!("{:.1}", st.total_bytes as f64 / (1024.0 * 1024.0));
                    format!("{health} · {mb}M")
                } else {
                    health
                };
                let mut parts = vec![base];
                if app.discovery_sync_inflight {
                    parts.push("Discovery syncing...".to_string());
                } else {
                    parts.push(format!("Discovery {}", app.discovery_candidate_count));
                }
                if let Some(summary) = &app.hf_last_sync_summary {
                    parts.push(summary.clone());
                }
                if let Some(summary) = &app.discovery_last_sync_summary {
                    parts.push(summary.clone());
                }
                parts.join(" · ")
            }
        }),
        adjustable: true,
    });
    all.push(SettingEntry {
        row: SettingsRow::PlaybackSpeed,
        category: SettingsCategory::Audio,
        section: None,
        label: s.playback_speed,
        description: s.playback_speed_desc,
        value: SettingValueKind::Text(format!("{:.2}x", app.playback_speed)),
        adjustable: true,
    });
    all.push(SettingEntry {
        row: SettingsRow::SkipSilence,
        category: SettingsCategory::Audio,
        section: None,
        label: s.skip_silence,
        description: s.skip_silence_desc,
        value: SettingValueKind::Toggle(app.config.skip_silence, s.enabled, s.disabled),
        adjustable: true,
    });
    all.push(SettingEntry {
        row: SettingsRow::SleepTimer,
        category: SettingsCategory::Audio,
        section: None,
        label: s.sleep_timer,
        description: s.sleep_timer_desc,
        value: SettingValueKind::Text(match app.sleep_timer_remaining_secs() {
            Some(secs) => crate::app::playback::format_sleep_countdown(secs),
            None => s.off.to_string(),
        }),
        adjustable: true,
    });

    all.push(SettingEntry {
        row: SettingsRow::Language,
        category: SettingsCategory::Appearance,
        section: Some(s.tui_sec_appearance),
        label: s.language,
        description: s.language_desc,
        value: SettingValueKind::Text(app.config.language.label().to_string()),
        adjustable: true,
    });
    all.push(SettingEntry {
        row: SettingsRow::ColorTheme,
        category: SettingsCategory::Appearance,
        section: None,
        label: s.color_theme,
        description: s.color_theme_desc,
        value: SettingValueKind::ThemeSwatch(
            sonata_runtime::i18n::display_theme_name(app.config.language, &app.base_theme.name)
                .into_owned(),
        ),
        adjustable: true,
    });
    all.push(SettingEntry {
        row: SettingsRow::LyricsTranslate,
        category: SettingsCategory::Appearance,
        section: None,
        label: s.translate_lyrics,
        description: s.translate_lyrics_desc,
        value: SettingValueKind::Toggle(app.config.lyrics_translate, s.enabled, s.disabled),
        adjustable: true,
    });
    all.push(SettingEntry {
        row: SettingsRow::LyricsRomanize,
        category: SettingsCategory::Appearance,
        section: None,
        label: s.romanize_lyrics,
        description: s.romanize_lyrics_desc,
        value: SettingValueKind::Toggle(app.config.lyrics_romanize, s.enabled, s.disabled),
        adjustable: true,
    });
    all.push(SettingEntry {
        row: SettingsRow::TransparentBg,
        category: SettingsCategory::Appearance,
        section: None,
        label: s.tui_transparent_bg,
        description: s.tui_transparent_bg_desc,
        value: SettingValueKind::Toggle(transparent, s.enabled_glass, s.solid_label),
        adjustable: true,
    });
    if on_hyprland {
        all.push(SettingEntry {
            row: SettingsRow::HyprOpacity,
            category: SettingsCategory::Appearance,
            section: None,
            label: s.tui_hypr_opacity,
            description: s.tui_hypr_opacity_desc,
            value: SettingValueKind::OpacityBar(opacity),
            adjustable: true,
        });
    }

    all.push(SettingEntry {
        row: SettingsRow::CacheLimit,
        category: SettingsCategory::Storage,
        section: Some(s.tui_sec_storage),
        label: s.cache_limit,
        description: s.cache_limit_desc,
        value: SettingValueKind::Text(AppConfig::cache_limit_label_for(
            app.config.language,
            app.config.cache_limit_gb,
        )),
        adjustable: true,
    });
    all.push(SettingEntry {
        row: SettingsRow::DownloadsLimit,
        category: SettingsCategory::Storage,
        section: None,
        label: s.downloads_limit,
        description: s.downloads_limit_desc,
        value: SettingValueKind::Text(dl_limit_text),
        adjustable: true,
    });
    all.push(SettingEntry {
        row: SettingsRow::DownloadsDir,
        category: SettingsCategory::Storage,
        section: None,
        label: s.downloads_dir,
        description: s.downloads_dir_desc,
        value: SettingValueKind::Text(dl_dir_text),
        adjustable: true,
    });
    all.push(SettingEntry {
        row: SettingsRow::AutoDownloadLiked,
        category: SettingsCategory::Storage,
        section: None,
        label: s.auto_download_liked,
        description: s.auto_download_liked_desc,
        value: SettingValueKind::Toggle(app.config.auto_download_liked, s.enabled, s.disabled),
        adjustable: true,
    });
    if is_ytm {
        all.push(SettingEntry {
            row: SettingsRow::AutoUpgradeFlac,
            category: SettingsCategory::Storage,
            section: None,
            label: s.auto_upgrade_downloads_flac,
            description: s.auto_upgrade_downloads_flac_desc,
            value: SettingValueKind::Toggle(
                app.config.auto_upgrade_downloads_to_flac,
                s.enabled,
                s.disabled,
            ),
            adjustable: true,
        });
        all.push(SettingEntry {
            row: SettingsRow::UpdateDownloadsNow,
            category: SettingsCategory::Storage,
            section: None,
            label: s.update_downloads_now,
            description: s.update_downloads_now_desc,
            value: SettingValueKind::Text(if app.upgrading_downloads {
                s.running_ellipsis.to_string()
            } else {
                s.open_action.to_string()
            }),
            adjustable: true,
        });
    }
    all.push(SettingEntry {
        row: SettingsRow::SmartSyncInterval,
        category: SettingsCategory::Storage,
        section: None,
        label: s.smart_sync_interval,
        description: s.smart_sync_interval_desc,
        value: SettingValueKind::Text(format!(
            "{}{}",
            sonata_runtime::config::sanitize_smart_sync_interval_hours(
                app.config.smart_sync_interval_hours
            ),
            s.hours_short
        )),
        adjustable: true,
    });
    all.push(SettingEntry {
        row: SettingsRow::ClearDownloads,
        category: SettingsCategory::Storage,
        section: None,
        label: s.clear_downloads,
        description: s.downloads_usage,
        value: SettingValueKind::Text(dl_usage_text),
        adjustable: true,
    });

    all.push(SettingEntry {
        row: SettingsRow::DiscordRpc,
        category: SettingsCategory::System,
        section: Some(s.tui_settings_sec_integrations),
        label: s.discord_rpc,
        description: s.discord_rpc_desc,
        value: SettingValueKind::Toggle(app.config.discord_rpc_enabled, s.enabled, s.disabled),
        adjustable: true,
    });
    let discord_account_text = match app.discord_rpc.status() {
        sonata_runtime::discord::DiscordRpcStatus::Connected { username } => {
            let name = username.as_deref().unwrap_or(s.discord_connected);
            format!(
                "{} {name} ({})",
                crate::ui::icons::BULLET,
                s.discord_sign_out_hint
            )
        }
        sonata_runtime::discord::DiscordRpcStatus::Authorizing => {
            format!("{} (Enter)", s.discord_authorizing)
        }
        sonata_runtime::discord::DiscordRpcStatus::Connecting => s.discord_connecting.to_string(),
        sonata_runtime::discord::DiscordRpcStatus::Reconnecting => {
            s.discord_reconnecting.to_string()
        }
        sonata_runtime::discord::DiscordRpcStatus::AuthFailed => format!(
            "{} {} · {}",
            crate::ui::icons::WARN,
            s.discord_auth_failed,
            s.discord_sign_in_hint
        ),
        sonata_runtime::discord::DiscordRpcStatus::Error(err) => {
            format!("{} {}", crate::ui::icons::WARN, err)
        }
        sonata_runtime::discord::DiscordRpcStatus::NotSignedIn
        | sonata_runtime::discord::DiscordRpcStatus::Disabled
        | sonata_runtime::discord::DiscordRpcStatus::Disconnected => {
            s.discord_sign_in_hint.to_string()
        }
    };
    all.push(SettingEntry {
        row: SettingsRow::DiscordAccount,
        category: SettingsCategory::System,
        section: None,
        label: s.discord_account,
        description: s.discord_account_desc,
        value: SettingValueKind::Text(discord_account_text),
        adjustable: true,
    });
    all.push(SettingEntry {
        row: SettingsRow::LastFm,
        category: SettingsCategory::System,
        section: None,
        label: s.lastfm_scrobbling,
        description: s.lastfm_scrobbling_desc,
        value: SettingValueKind::Toggle(
            app.scrobble_config.lastfm.enabled,
            if app.scrobble_config.lastfm.is_configured() {
                s.enabled
            } else {
                s.incomplete
            },
            s.disabled,
        ),
        adjustable: true,
    });
    all.push(SettingEntry {
        row: SettingsRow::ListenBrainz,
        category: SettingsCategory::System,
        section: None,
        label: s.listenbrainz_scrobbling,
        description: s.listenbrainz_scrobbling_desc,
        value: SettingValueKind::Toggle(
            app.scrobble_config.listenbrainz.enabled,
            if app.scrobble_config.listenbrainz.is_configured() {
                s.enabled
            } else {
                s.incomplete
            },
            s.disabled,
        ),
        adjustable: true,
    });
    all.push(SettingEntry {
        row: SettingsRow::ListeningStats,
        category: SettingsCategory::System,
        section: None,
        label: s.listening_stats,
        description: s.listening_stats_desc,
        value: SettingValueKind::Text({
            let mut base = format!(
                "{} {} · {}{}",
                app.stats_summary.total_plays,
                s.total_plays,
                app.stats_summary.total_minutes,
                s.min_short
            );
            if app.discovery_candidate_count > 0 {
                base.push_str(&format!(" · {} disc", app.discovery_candidate_count));
            }
            if !app.personal_mixes.is_empty() {
                base.push_str(&format!(" · {} mixes", app.personal_mixes.len()));
            }
            if let Some(ref taste) = app.taste_clusters {
                if taste.cluster_count > 0 || taste.total_samples > 0 {
                    base.push_str(&format!(
                        " · {}c ({})",
                        taste.cluster_count, taste.total_samples
                    ));
                }
                if let Some((mood, _)) = taste.top_moods.first().filter(|(_, score)| *score > 0.0) {
                    base.push_str(&format!(" · {mood}"));
                }
            }
            base
        }),
        adjustable: true,
    });
    all.push(SettingEntry {
        row: SettingsRow::Extensions,
        category: SettingsCategory::System,
        section: None,
        label: s.extensions_title,
        description: s.extensions_desc,
        value: SettingValueKind::Text(
            s.extensions_installed_count
                .replace("{count}", &ext_count.to_string()),
        ),
        adjustable: true,
    });
    all.push(SettingEntry {
        row: SettingsRow::ActiveUserCounter,
        category: SettingsCategory::System,
        section: None,
        label: s.active_user_counter,
        description: s.active_user_counter_desc,
        value: SettingValueKind::Toggle(
            app.config.active_user_counter_enabled,
            s.enabled,
            s.disabled,
        ),
        adjustable: true,
    });
    all.push(SettingEntry {
        row: SettingsRow::VersionUpdates,
        category: SettingsCategory::System,
        section: None,
        label: s.tui_version_updates,
        description: s.tui_version_updates_desc,
        value: SettingValueKind::UpdateBadge(update_label, has_update),
        adjustable: true,
    });

    let active_tab = SettingsCategory::from_tab(app.settings_tab);
    if active_tab == SettingsCategory::All {
        all
    } else {
        let mut filtered: Vec<SettingEntry> = all
            .into_iter()
            .filter(|e| e.category == active_tab)
            .collect();
        for entry in &mut filtered {
            entry.section = None;
        }
        filtered
    }
}

#[path = "settings/render.rs"]
mod render;
pub(super) use render::render_settings;
