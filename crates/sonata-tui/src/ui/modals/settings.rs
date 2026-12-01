//! Settings modal row schema, entry builder, and renderer.
//!
//! 1. **Row Registry (`SettingsRow`)**: Defines the 40 typed setting rows and index constants.
//! 2. **Entry Builder (`build_settings_entries`)**: Formats localized labels, descriptions, toggles, swatches, and badges.
//! 3. **Renderer (`render_settings`)**: Renders the scrollable settings modal with section dividers and footer hints.

use super::audio::audio_device_display_name;
use super::sized_popup;
use crate::app::App;
use ratatui::layout::{Alignment, Constraint, Direction, Layout, Rect};
use ratatui::style::{Modifier, Style};
use ratatui::text::{Line, Span};
use ratatui::widgets::{Block, BorderType, Borders, Clear, Paragraph, Wrap};
use ratatui::Frame;
use sonata_core::updater::CURRENT_VERSION;
use sonata_runtime::config::{sanitize_crossfade_secs, AppConfig};
use sonata_runtime::hyprland;

/// Typed identifiers for every row rendered in the TUI settings modal (`0..40`).
#[repr(usize)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SettingsRow {
    PersonalOnlyMode = 0,
    JioSaavn = 1,
    AttributePersonalToYtm = 2,
    LocalMusic = 3,
    Servers = 4,
    ProviderMode = 5,
    HifiSubstitution = 6,
    Autoplay = 7,
    PlaybackSpeed = 8,
    SkipSilence = 9,
    GaplessPlayback = 10,
    Crossfade = 11,
    Automix = 12,
    AutomixModels = 13,
    SleepTimer = 14,
    Normalization = 15,
    Equalizer = 16,
    AudioDevice = 17,
    AudioExclusive = 18,
    AudioPipeline = 19,
    LyricsTranslate = 20,
    LyricsRomanize = 21,
    Language = 22,
    ColorTheme = 23,
    MotionCovers = 24,
    TransparentBg = 25,
    HyprOpacity = 26,
    CacheLimit = 27,
    DownloadsLimit = 28,
    DownloadsDir = 29,
    ClearDownloads = 30,
    AutoDownloadLiked = 31,
    DiscordRpc = 32,
    LastFm = 33,
    ListenBrainz = 34,
    ListeningStats = 35,
    Connect = 36,
    ConnectName = 37,
    BrowserSession = 38,
    VersionUpdates = 39,
}

impl SettingsRow {
    pub const COUNT: usize = 40;

    pub const fn from_index(idx: usize) -> Option<Self> {
        match idx {
            0 => Some(Self::PersonalOnlyMode),
            1 => Some(Self::JioSaavn),
            2 => Some(Self::AttributePersonalToYtm),
            3 => Some(Self::LocalMusic),
            4 => Some(Self::Servers),
            5 => Some(Self::ProviderMode),
            6 => Some(Self::HifiSubstitution),
            7 => Some(Self::Autoplay),
            8 => Some(Self::PlaybackSpeed),
            9 => Some(Self::SkipSilence),
            10 => Some(Self::GaplessPlayback),
            11 => Some(Self::Crossfade),
            12 => Some(Self::Automix),
            13 => Some(Self::AutomixModels),
            14 => Some(Self::SleepTimer),
            15 => Some(Self::Normalization),
            16 => Some(Self::Equalizer),
            17 => Some(Self::AudioDevice),
            18 => Some(Self::AudioExclusive),
            19 => Some(Self::AudioPipeline),
            20 => Some(Self::LyricsTranslate),
            21 => Some(Self::LyricsRomanize),
            22 => Some(Self::Language),
            23 => Some(Self::ColorTheme),
            24 => Some(Self::MotionCovers),
            25 => Some(Self::TransparentBg),
            26 => Some(Self::HyprOpacity),
            27 => Some(Self::CacheLimit),
            28 => Some(Self::DownloadsLimit),
            29 => Some(Self::DownloadsDir),
            30 => Some(Self::ClearDownloads),
            31 => Some(Self::AutoDownloadLiked),
            32 => Some(Self::DiscordRpc),
            33 => Some(Self::LastFm),
            34 => Some(Self::ListenBrainz),
            35 => Some(Self::ListeningStats),
            36 => Some(Self::Connect),
            37 => Some(Self::ConnectName),
            38 => Some(Self::BrowserSession),
            39 => Some(Self::VersionUpdates),
            _ => None,
        }
    }
}

#[cfg_attr(not(test), allow(dead_code))]
pub const SETTINGS_ROW_LOCAL_MUSIC: usize = SettingsRow::LocalMusic as usize;
#[cfg_attr(not(test), allow(dead_code))]
pub const SETTINGS_ROW_AUTO_DOWNLOAD_LIKED: usize = SettingsRow::AutoDownloadLiked as usize;
#[cfg_attr(not(test), allow(dead_code))]
pub const SETTINGS_ROW_SERVERS: usize = SettingsRow::Servers as usize;
#[cfg_attr(not(test), allow(dead_code))]
pub const SETTINGS_ROW_AUTOMIX: usize = SettingsRow::Automix as usize;
#[cfg_attr(not(test), allow(dead_code))]
pub const SETTINGS_ROW_AUTOMIX_MODELS: usize = SettingsRow::AutomixModels as usize;
#[cfg_attr(not(test), allow(dead_code))]
pub const SETTINGS_ROW_NORMALIZATION: usize = SettingsRow::Normalization as usize;
#[cfg_attr(not(test), allow(dead_code))]
pub const SETTINGS_ROW_EQUALIZER: usize = SettingsRow::Equalizer as usize;
#[cfg_attr(not(test), allow(dead_code))]
pub const SETTINGS_ROW_AUDIO_DEVICE: usize = SettingsRow::AudioDevice as usize;
#[cfg_attr(not(test), allow(dead_code))]
pub const SETTINGS_ROW_AUDIO_EXCLUSIVE: usize = SettingsRow::AudioExclusive as usize;
#[cfg_attr(not(test), allow(dead_code))]
pub const SETTINGS_ROW_AUDIO_PIPELINE: usize = SettingsRow::AudioPipeline as usize;
#[cfg_attr(not(test), allow(dead_code))]
pub const SETTINGS_ROW_DOWNLOADS_DIR: usize = SettingsRow::DownloadsDir as usize;
#[cfg_attr(not(test), allow(dead_code))]
pub const SETTINGS_ROW_LASTFM: usize = SettingsRow::LastFm as usize;
#[cfg_attr(not(test), allow(dead_code))]
pub const SETTINGS_ROW_LISTENBRAINZ: usize = SettingsRow::ListenBrainz as usize;
#[cfg_attr(not(test), allow(dead_code))]
pub const SETTINGS_ROW_CONNECT: usize = SettingsRow::Connect as usize;
#[cfg_attr(not(test), allow(dead_code))]
pub const SETTINGS_ROW_CONNECT_NAME: usize = SettingsRow::ConnectName as usize;
pub const SETTINGS_ROW_COUNT: usize = SettingsRow::COUNT;

#[cfg_attr(not(test), allow(dead_code))]
pub fn settings_popup_rect(area: Rect, row_count: usize) -> Rect {
    let target_h = (row_count as u16 + 5).min(area.height);
    sized_popup(40, 84, target_h, area)
}

pub fn settings_label_width(row_width: u16) -> u16 {
    32.min(row_width.saturating_sub(16))
}

pub(crate) enum SettingValueKind {
    Toggle(bool, &'static str, &'static str),
    Text(String),
    OpacityBar(f32, bool),
    ThemeSwatch(String),
    UpdateBadge(String, bool),
}

pub(crate) struct SettingEntry {
    pub(crate) section: Option<&'static str>,
    pub(crate) label: &'static str,
    pub(crate) description: &'static str,
    pub(crate) value: SettingValueKind,
    pub(crate) adjustable: bool,
}

pub(crate) fn build_settings_entries(app: &App) -> Vec<SettingEntry> {
    let s = sonata_runtime::i18n::strings(app.config.language);
    let transparent = app.effective_transparent_bg();
    let on_hyprland = hyprland::is_hyprland();
    let opacity = app.effective_hyprland_opacity();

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
        format!("⚠ {device_display} → {}", s.output_device_auto)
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
        SettingValueKind::Text(format!("● {} · {}", s.enabled, s.output_shared))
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

    vec![
        SettingEntry {
            section: Some(s.sources),
            label: s.personal_only_mode,
            description: s.personal_only_mode_desc,
            value: SettingValueKind::Toggle(app.config.personal_only_mode, s.enabled, s.disabled),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.jiosaavn_module,
            description: s.jiosaavn_module_desc,
            value: SettingValueKind::Toggle(app.config.jiosaavn_enabled, jio_status, s.disabled),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.attribute_personal_to_ytm,
            description: s.attribute_personal_to_ytm_desc,
            value: SettingValueKind::Toggle(
                app.config.scrobble_servers_to_ytm,
                s.enabled,
                s.disabled,
            ),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.local_music,
            description: s.local_music_desc,
            value: SettingValueKind::Text(local_text),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.servers,
            description: s.servers_desc,
            value: SettingValueKind::Text(servers_text),
            adjustable: true,
        },
        SettingEntry {
            section: Some(s.tui_sec_audio),
            label: s.tui_providers,
            description: s.tui_providers_desc,
            value: SettingValueKind::Text(
                app.config
                    .provider_mode
                    .label_for(app.config.language)
                    .to_string(),
            ),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.hifi_upgrade,
            description: s.hifi_upgrade_desc,
            value: SettingValueKind::Toggle(app.config.hifi_substitution, s.enabled, s.disabled),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.autoplay,
            description: s.autoplay_desc,
            value: SettingValueKind::Toggle(app.config.autoplay, s.enabled, s.disabled),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.playback_speed,
            description: s.playback_speed_desc,
            value: SettingValueKind::Text(format!("{:.2}x", app.playback_speed)),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.skip_silence,
            description: s.skip_silence_desc,
            value: SettingValueKind::Toggle(app.config.skip_silence, s.enabled, s.disabled),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.gapless_playback,
            description: s.gapless_playback_desc,
            value: SettingValueKind::Toggle(app.config.gapless_enabled, s.enabled, s.disabled),
            adjustable: true,
        },
        SettingEntry {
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
        },
        SettingEntry {
            section: None,
            label: s.automix,
            description: s.automix_desc,
            value: SettingValueKind::Toggle(app.config.automix_enabled, s.enabled, s.disabled),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.automix_models_label,
            description: {
                let status = app.automix_service.models_status();
                if app.automix_downloading || status.downloading {
                    s.automix_models_downloading_notice
                } else if status.ready {
                    s.automix_delete_models
                } else {
                    s.automix_download_models
                }
            },
            value: SettingValueKind::Text({
                let status = app.automix_service.models_status();
                if app.automix_downloading || status.downloading {
                    s.automix_models_downloading.to_string()
                } else if status.ready {
                    if status.total_bytes > 0 {
                        format!(
                            "{} ({:.1} MB)",
                            s.automix_models_ready,
                            (status.total_bytes as f64) / (1024.0 * 1024.0)
                        )
                    } else {
                        s.automix_models_ready.to_string()
                    }
                } else {
                    s.automix_models_missing.to_string()
                }
            }),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.sleep_timer,
            description: s.sleep_timer_desc,
            value: SettingValueKind::Text(match app.sleep_timer_remaining_secs() {
                Some(secs) => crate::app::playback::format_sleep_countdown(secs),
                None => s.off.to_string(),
            }),
            adjustable: true,
        },
        SettingEntry {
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
        },
        SettingEntry {
            section: None,
            label: s.equalizer_title,
            description: s.equalizer_desc,
            value: SettingValueKind::Text(eq_summary),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.output_device,
            description: device_desc,
            value: SettingValueKind::Text(device_value),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.exclusive_mode,
            description: exclusive_desc,
            value: exclusive_value,
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.audio_pipeline_title,
            description: s.tui_audio_pipeline_hints,
            value: SettingValueKind::Text(pipeline_summary),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.translate_lyrics,
            description: s.translate_lyrics_desc,
            value: SettingValueKind::Toggle(app.config.lyrics_translate, s.enabled, s.disabled),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.romanize_lyrics,
            description: s.romanize_lyrics_desc,
            value: SettingValueKind::Toggle(app.config.lyrics_romanize, s.enabled, s.disabled),
            adjustable: true,
        },
        SettingEntry {
            section: Some(s.tui_sec_appearance),
            label: s.language,
            description: s.language_desc,
            value: SettingValueKind::Text(app.config.language.label().to_string()),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.color_theme,
            description: s.color_theme_desc,
            value: SettingValueKind::ThemeSwatch(
                sonata_runtime::i18n::display_theme_name(app.config.language, &app.base_theme.name)
                    .into_owned(),
            ),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.motion_covers,
            description: s.motion_covers_desc,
            value: SettingValueKind::Toggle(
                app.config.motion_covers && !app.config.reduce_motion,
                s.enabled,
                s.static_label,
            ),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.tui_transparent_bg,
            description: s.tui_transparent_bg_desc,
            value: SettingValueKind::Toggle(transparent, s.enabled_glass, s.solid_label),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.tui_hypr_opacity,
            description: s.tui_hypr_opacity_desc,
            value: SettingValueKind::OpacityBar(opacity, on_hyprland),
            adjustable: on_hyprland,
        },
        SettingEntry {
            section: Some(s.tui_sec_storage),
            label: s.cache_limit,
            description: s.cache_limit_desc,
            value: SettingValueKind::Text(AppConfig::cache_limit_label_for(
                app.config.language,
                app.config.cache_limit_gb,
            )),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.downloads_limit,
            description: s.downloads_limit_desc,
            value: SettingValueKind::Text(dl_limit_text),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.downloads_dir,
            description: s.downloads_dir_desc,
            value: SettingValueKind::Text(dl_dir_text),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.clear_downloads,
            description: s.downloads_usage,
            value: SettingValueKind::Text(dl_usage_text),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.auto_download_liked,
            description: s.auto_download_liked_desc,
            value: SettingValueKind::Toggle(app.config.auto_download_liked, s.enabled, s.disabled),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.discord_rpc,
            description: s.discord_rpc_desc,
            value: SettingValueKind::Toggle(app.config.discord_rpc_enabled, s.enabled, s.disabled),
            adjustable: true,
        },
        SettingEntry {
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
        },
        SettingEntry {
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
        },
        SettingEntry {
            section: None,
            label: s.listening_stats,
            description: s.listening_stats_desc,
            value: SettingValueKind::Text(format!(
                "{} {} · {}{}",
                app.stats_summary.total_plays,
                s.total_plays,
                app.stats_summary.total_minutes,
                s.min_short
            )),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.sonata_connect,
            description: s.sonata_connect_desc,
            value: SettingValueKind::Text(if !app.config.connect_enabled {
                s.disabled.to_string()
            } else {
                let pin = app.connect_pin.as_deref().unwrap_or("------");
                let port = app.connect_http_port.unwrap_or(0);
                format!("PIN {pin} (:{port})")
            }),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.connect_device_name,
            description: s.sonata_connect_desc,
            value: SettingValueKind::Text(app.config.effective_connect_device_name().to_string()),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.tui_browser_session,
            description: s.tui_browser_session_desc,
            value: SettingValueKind::Text(app.browser_label.clone()),
            adjustable: true,
        },
        SettingEntry {
            section: None,
            label: s.tui_version_updates,
            description: s.tui_version_updates_desc,
            value: SettingValueKind::UpdateBadge(update_label, has_update),
            adjustable: true,
        },
    ]
}

pub(super) fn render_settings(frame: &mut Frame<'_>, area: Rect, app: &mut App, selected: usize) {
    let s = sonata_runtime::i18n::strings(app.config.language);
    let selected = selected.min(SETTINGS_ROW_COUNT - 1);
    let entries = build_settings_entries(app);

    // Total inner rows: 3 section headers + 11 items + 2 spacers + divider + description + footer.
    let target_h = (entries.len() as u16 + 11).min(area.height);
    let popup = sized_popup(44, 86, target_h, area);
    frame.render_widget(Clear, popup);

    let block = Block::default()
        .title(s.tui_settings_title)
        .title_alignment(Alignment::Center)
        .borders(Borders::ALL)
        .border_type(BorderType::Rounded)
        .border_style(Style::default().fg(app.theme.accent))
        .style(Style::default().bg(app.theme.surface).fg(app.theme.fg));
    let inner = block.inner(popup);
    frame.render_widget(block, popup);
    super::begin_modal_mouse(frame, popup, app);

    if inner.height < 4 || inner.width < 12 {
        return;
    }

    let show_desc = inner.height >= 20;
    let show_sections = inner.height >= 17;
    let bottom_reserved: u16 = if show_desc { 4 } else { 2 };
    let list_avail_h = inner.height.saturating_sub(bottom_reserved);

    // Flatten visual lines (optional section headers + setting rows), tracking selected visual row.
    enum VisualRow<'a> {
        Section(&'static str),
        Setting(usize, &'a SettingEntry),
    }

    let mut visual_rows: Vec<VisualRow<'_>> = Vec::with_capacity(entries.len() + 3);
    let mut selected_visual_idx = 0usize;
    for (idx, entry) in entries.iter().enumerate() {
        if show_sections {
            if let Some(sec) = entry.section {
                visual_rows.push(VisualRow::Section(sec));
            }
        }
        if idx == selected {
            selected_visual_idx = visual_rows.len();
        }
        visual_rows.push(VisualRow::Setting(idx, entry));
    }

    let max_rows = list_avail_h as usize;
    let scroll_start = if visual_rows.len() <= max_rows || selected_visual_idx < max_rows / 2 {
        0
    } else {
        (selected_visual_idx - max_rows / 2).min(visual_rows.len() - max_rows)
    };

    for (v_offset, v_row) in visual_rows
        .iter()
        .skip(scroll_start)
        .take(max_rows)
        .enumerate()
    {
        let row_rect = Rect {
            x: inner.x,
            y: inner.y + v_offset as u16,
            width: inner.width,
            height: 1,
        };
        match v_row {
            VisualRow::Section(title) => {
                let title_len = title.chars().count();
                let rule_w = row_rect.width.saturating_sub(title_len as u16 + 6) as usize;
                let line = Line::from(vec![
                    Span::styled(" ── ", Style::default().fg(app.theme.border)),
                    Span::styled(
                        *title,
                        Style::default()
                            .fg(app.theme.accent)
                            .add_modifier(Modifier::BOLD),
                    ),
                    Span::styled(
                        format!(" {}", "─".repeat(rule_w)),
                        Style::default().fg(app.theme.border),
                    ),
                ]);
                frame.render_widget(Paragraph::new(line), row_rect);
            }
            VisualRow::Setting(index, entry) => {
                app.ui_rects.modal.rows.push((row_rect, *index));
                let is_selected = *index == selected;
                let row_style = if is_selected {
                    Style::default().bg(app.theme.highlight_bg)
                } else {
                    Style::default().bg(app.theme.surface)
                };
                frame.render_widget(Block::default().style(row_style), row_rect);

                let label_w = settings_label_width(row_rect.width);
                let cols = Layout::default()
                    .direction(Direction::Horizontal)
                    .constraints([
                        Constraint::Length(1),
                        Constraint::Length(2),
                        Constraint::Length(label_w),
                        Constraint::Min(10),
                        Constraint::Length(1),
                    ])
                    .split(row_rect);

                let marker = if is_selected { "▎" } else { " " };
                frame.render_widget(
                    Paragraph::new(Span::styled(
                        marker,
                        row_style.fg(app.theme.accent).add_modifier(Modifier::BOLD),
                    )),
                    cols[0],
                );
                frame.render_widget(
                    Paragraph::new(Span::styled(
                        if is_selected { "▶" } else { "·" },
                        row_style.fg(if is_selected {
                            app.theme.accent
                        } else {
                            app.theme.muted
                        }),
                    )),
                    cols[1],
                );

                let label_style = if is_selected {
                    row_style
                        .fg(app.theme.highlight_fg)
                        .add_modifier(Modifier::BOLD)
                } else {
                    row_style.fg(app.theme.fg)
                };
                frame.render_widget(
                    Paragraph::new(Span::styled(entry.label, label_style)),
                    cols[2],
                );

                let arrow_style = if is_selected {
                    row_style.fg(app.theme.accent).add_modifier(Modifier::BOLD)
                } else {
                    row_style.fg(app.theme.muted)
                };

                let mut val_spans: Vec<Span<'_>> = Vec::new();
                if entry.adjustable && is_selected {
                    val_spans.push(Span::styled("◀ ", arrow_style));
                }
                match &entry.value {
                    SettingValueKind::Toggle(enabled, on_lbl, off_lbl) => {
                        let (dot, lbl, color) = if *enabled {
                            ("● ", *on_lbl, app.theme.success)
                        } else {
                            ("○ ", *off_lbl, app.theme.muted)
                        };
                        val_spans.push(Span::styled(
                            dot,
                            row_style.fg(color).add_modifier(Modifier::BOLD),
                        ));
                        val_spans.push(Span::styled(
                            lbl,
                            row_style
                                .fg(if *enabled { color } else { app.theme.muted })
                                .add_modifier(if is_selected {
                                    Modifier::BOLD
                                } else {
                                    Modifier::empty()
                                }),
                        ));
                    }
                    SettingValueKind::Text(text) => {
                        let color = if entry.adjustable {
                            app.theme.accent
                        } else {
                            app.theme.muted
                        };
                        val_spans.push(Span::styled(
                            text.clone(),
                            row_style.fg(color).add_modifier(if is_selected {
                                Modifier::BOLD
                            } else {
                                Modifier::empty()
                            }),
                        ));
                    }
                    SettingValueKind::ThemeSwatch(name) => {
                        val_spans.push(Span::styled("█", row_style.fg(app.theme.accent)));
                        val_spans.push(Span::styled("█", row_style.fg(app.theme.success)));
                        val_spans.push(Span::styled("█ ", row_style.fg(app.theme.highlight_fg)));
                        val_spans.push(Span::styled(
                            name.clone(),
                            row_style.fg(app.theme.accent).add_modifier(Modifier::BOLD),
                        ));
                    }
                    SettingValueKind::OpacityBar(val, unlocked) => {
                        if *unlocked {
                            let pct = (val * 100.0).round() as u32;
                            let steps = ((val - 0.5).clamp(0.0, 0.5) / 0.5 * 8.0).round() as usize;
                            let fill = "━".repeat(steps.min(8));
                            let rest = "─".repeat(8usize.saturating_sub(steps.min(8)));
                            val_spans.push(Span::styled(fill, row_style.fg(app.theme.accent)));
                            val_spans.push(Span::styled("●", row_style.fg(app.theme.highlight_fg)));
                            val_spans.push(Span::styled(rest, row_style.fg(app.theme.border)));
                            val_spans.push(Span::styled(
                                format!(" {pct}%"),
                                row_style.fg(app.theme.fg).add_modifier(Modifier::BOLD),
                            ));
                        } else {
                            val_spans.push(Span::styled(
                                s.tui_opacity_locked,
                                row_style.fg(app.theme.muted),
                            ));
                        }
                    }
                    SettingValueKind::UpdateBadge(text, is_new) => {
                        let color = if *is_new {
                            app.theme.warning
                        } else {
                            app.theme.success
                        };
                        val_spans.push(Span::styled(
                            text.clone(),
                            row_style.fg(color).add_modifier(Modifier::BOLD),
                        ));
                    }
                }
                if entry.adjustable && is_selected {
                    val_spans.push(Span::styled(" ▶", arrow_style));
                }

                frame.render_widget(
                    Paragraph::new(Line::from(val_spans)).alignment(Alignment::Right),
                    cols[3],
                );
            }
        }
    }

    let footer_start_y = inner.y + inner.height.saturating_sub(bottom_reserved);
    let divider_rect = Rect {
        x: inner.x,
        y: footer_start_y,
        width: inner.width,
        height: 1,
    };
    if divider_rect.width > 2 {
        let rule = "─".repeat(divider_rect.width.saturating_sub(2) as usize);
        frame.render_widget(
            Paragraph::new(Span::styled(rule, Style::default().fg(app.theme.border)))
                .alignment(Alignment::Center),
            divider_rect,
        );
    }

    if show_desc {
        let desc_rect = Rect {
            x: inner.x + 1,
            y: footer_start_y + 1,
            width: inner.width.saturating_sub(2),
            height: 2,
        };
        let desc_text = entries.get(selected).map(|e| e.description).unwrap_or("");
        frame.render_widget(
            Paragraph::new(Span::styled(
                desc_text,
                Style::default().fg(app.theme.muted),
            ))
            .wrap(Wrap { trim: true })
            .alignment(Alignment::Center),
            desc_rect,
        );
    }

    let hint_rect = Rect {
        x: inner.x,
        y: inner.y + inner.height.saturating_sub(1),
        width: inner.width,
        height: 1,
    };
    let hint = if hint_rect.width >= 66 {
        s.tui_settings_hints_wide
    } else {
        s.tui_settings_hints_narrow
    };
    frame.render_widget(
        Paragraph::new(Span::styled(hint, Style::default().fg(app.theme.muted)))
            .alignment(Alignment::Center),
        hint_rect,
    );
}
