//! Dynamic "System" theme resolver for `sonata-tui`.
//!
//! Faithfully tracks desktop and terminal color generators without hardcoding a single tool:
//! 1. **Structured JSON Palettes**: Matugen (`colors.dark`/`colors.light`, per-token v3 objects,
//!    flat maps), Material 3 theme JSON, Pywal (`~/.cache/wal/colors.json`), and Wallust
//!    (`~/.cache/wallust/colors.json`).
//! 2. **GTK / Matugen CSS**: `~/.config/gtk-4.0/colors.css`, `~/.config/gtk-3.0/colors.css`,
//!    and dynamic `gtk.css` files (`@define-color`, `:root` custom properties, `@import`).
//! 3. **Terminal OSC Palette**: Bounded, non-blocking startup query of `OSC 10`, `OSC 11`, and
//!    `OSC 4;0..15` with DA1 termination for faithful terminal theme matching.
//! 4. **ANSI Fallback**: Safe `Color::Reset` + ANSI slot palette when no RGB source is available.

use super::{AnsiColor, RgbColor, Theme};
use serde_json::Value;
use std::collections::{HashMap, HashSet};
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::OnceLock;
use std::time::SystemTime;

pub(crate) const SYSTEM_THEME_NAME: &str = "System";

const MAX_PALETTE_BYTES: u64 = 1024 * 1024;
const MAX_IMPORT_DEPTH: usize = 4;
const MAX_ALIAS_DEPTH: usize = 16;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum SystemThemeSource {
    CustomJson,
    Matugen,
    Wallust,
    Pywal,
    GtkCss,
    TerminalOsc,
    AnsiFallback,
}

impl SystemThemeSource {
    pub(crate) const fn label(self) -> &'static str {
        match self {
            Self::CustomJson => "JSON",
            Self::Matugen => "Matugen",
            Self::Wallust => "Wallust",
            Self::Pywal => "Pywal",
            Self::GtkCss => "GTK",
            Self::TerminalOsc => "Terminal",
            Self::AnsiFallback => "ANSI",
        }
    }
}

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub(crate) struct TerminalPalette {
    pub bg: Option<(u8, u8, u8)>,
    pub fg: Option<(u8, u8, u8)>,
    pub ansi: [Option<(u8, u8, u8)>; 16],
}

impl TerminalPalette {
    fn is_usable(&self) -> bool {
        let ansi_count = self.ansi.iter().filter(|c| c.is_some()).count();
        (self.bg.is_some() && self.fg.is_some()) || ansi_count >= 8
    }
}

#[derive(Debug, Clone)]
pub(crate) struct SystemThemeResolution {
    pub theme: Theme,
    pub source: SystemThemeSource,
    pub fingerprint: u64,
}

static TERMINAL_PALETTE: OnceLock<Option<TerminalPalette>> = OnceLock::new();

/// Queries the terminal's active OSC 10/11/4 palette once at startup (before entering the alt
/// screen / spawning the input thread). Safe no-op on non-TTYs, `TERM=dumb`, or inside `tmux`.
pub(crate) fn init_terminal_palette() {
    let _ = TERMINAL_PALETTE.get_or_init(query_terminal_palette);
}

pub(crate) fn cached_terminal_palette() -> Option<&'static TerminalPalette> {
    TERMINAL_PALETTE.get().and_then(Option::as_ref)
}

#[derive(Debug, Clone)]
struct SystemEnv {
    config_dir: Option<PathBuf>,
    cache_dir: Option<PathBuf>,
    home_dir: Option<PathBuf>,
}

impl SystemEnv {
    fn from_process() -> Self {
        let home_dir = std::env::var_os("HOME")
            .filter(|v| !v.is_empty())
            .map(PathBuf::from);
        let config_dir = std::env::var_os("XDG_CONFIG_HOME")
            .filter(|v| !v.is_empty())
            .map(PathBuf::from)
            .or_else(|| home_dir.as_ref().map(|h| h.join(".config")));
        let cache_dir = std::env::var_os("XDG_CACHE_HOME")
            .filter(|v| !v.is_empty())
            .map(PathBuf::from)
            .or_else(|| home_dir.as_ref().map(|h| h.join(".cache")));
        Self {
            config_dir,
            cache_dir,
            home_dir,
        }
    }
}

#[derive(Debug, Clone, Copy)]
enum CandidateKind {
    CustomJson,
    MatugenJson,
    WallustJson,
    PywalJson,
    GtkColorsCss,
    GtkDynamicCss,
}

#[derive(Debug, Clone)]
struct CandidateFile {
    path: PathBuf,
    kind: CandidateKind,
}

fn candidate_files(env: &SystemEnv) -> Vec<CandidateFile> {
    let mut out = Vec::with_capacity(8);
    if let Some(cfg) = &env.config_dir {
        out.push(CandidateFile {
            path: cfg.join("sonata/system-theme.json"),
            kind: CandidateKind::CustomJson,
        });
        out.push(CandidateFile {
            path: cfg.join("matugen/colors.json"),
            kind: CandidateKind::MatugenJson,
        });
        out.push(CandidateFile {
            path: cfg.join("gtk-4.0/colors.css"),
            kind: CandidateKind::GtkColorsCss,
        });
        out.push(CandidateFile {
            path: cfg.join("gtk-3.0/colors.css"),
            kind: CandidateKind::GtkColorsCss,
        });
        out.push(CandidateFile {
            path: cfg.join("gtk-4.0/gtk.css"),
            kind: CandidateKind::GtkDynamicCss,
        });
    }
    if let Some(cache) = &env.cache_dir {
        out.push(CandidateFile {
            path: cache.join("matugen/colors.json"),
            kind: CandidateKind::MatugenJson,
        });
        out.push(CandidateFile {
            path: cache.join("wallust/colors.json"),
            kind: CandidateKind::WallustJson,
        });
        out.push(CandidateFile {
            path: cache.join("wal/colors.json"),
            kind: CandidateKind::PywalJson,
        });
    }
    out
}

/// Fast metadata-only fingerprint used by the periodic live-reload check.
pub(crate) fn quick_system_theme_fingerprint(osc: Option<&TerminalPalette>) -> u64 {
    let env = SystemEnv::from_process();
    quick_fingerprint_in_env(&env, osc)
}

fn quick_fingerprint_in_env(env: &SystemEnv, osc: Option<&TerminalPalette>) -> u64 {
    let mut hasher = Fnv1a::new();
    for cand in candidate_files(env) {
        if let Ok(meta) = fs::metadata(&cand.path) {
            if meta.is_file() {
                hasher.write_str(&cand.path.to_string_lossy());
                hasher.write_u64(meta.len());
                hasher.write_u64(mtime_nanos(&meta));
            }
        }
    }
    if let Some(cfg) = &env.config_dir {
        for rel in ["gtk-4.0/settings.ini", "gtk-3.0/settings.ini"] {
            let p = cfg.join(rel);
            if let Ok(meta) = fs::metadata(&p) {
                if meta.is_file() {
                    hasher.write_str(rel);
                    hasher.write_u64(meta.len());
                    hasher.write_u64(mtime_nanos(&meta));
                }
            }
        }
    }
    if let Some(pal) = osc {
        hash_terminal_palette(&mut hasher, pal);
    }
    hasher.finish()
}

/// Resolves the live `System` theme from the freshest available dynamic palette source.
pub(crate) fn resolve_system_theme(osc: Option<&TerminalPalette>) -> SystemThemeResolution {
    let env = SystemEnv::from_process();
    resolve_in_env(&env, osc)
}

fn resolve_in_env(env: &SystemEnv, osc: Option<&TerminalPalette>) -> SystemThemeResolution {
    let fingerprint = quick_fingerprint_in_env(env, osc);
    let osc_prefer_dark = osc
        .and_then(|p| p.bg)
        .map(|bg| relative_luminance(bg) < 0.45);
    let prefer_dark = read_gtk_prefer_dark(env.config_dir.as_deref())
        .or(osc_prefer_dark)
        .unwrap_or(true);

    let candidates = candidate_files(env);

    // Tier 1: explicit user override file always wins if valid.
    for cand in candidates
        .iter()
        .filter(|c| matches!(c.kind, CandidateKind::CustomJson))
    {
        if let Some((theme, _)) = try_parse_candidate(cand, env, prefer_dark) {
            return SystemThemeResolution {
                theme,
                source: SystemThemeSource::CustomJson,
                fingerprint,
            };
        }
    }

    // Tier 2: among dynamic palette files (matugen, wallust, pywal, GTK colors/dynamic CSS),
    // pick the most recently modified valid file so switching tools updates immediately.
    let mut best: Option<(SystemTime, Theme, SystemThemeSource)> = None;
    for cand in candidates
        .iter()
        .filter(|c| !matches!(c.kind, CandidateKind::CustomJson))
    {
        let Ok(meta) = fs::metadata(&cand.path) else {
            continue;
        };
        if !meta.is_file() || meta.len() > MAX_PALETTE_BYTES {
            continue;
        }
        let mtime = meta.modified().unwrap_or(SystemTime::UNIX_EPOCH);
        if let Some((best_mtime, _, _)) = &best {
            if mtime < *best_mtime {
                continue;
            }
        }
        if let Some((theme, source)) = try_parse_candidate(cand, env, prefer_dark) {
            best = Some((mtime, theme, source));
        }
    }
    if let Some((_, theme, source)) = best {
        return SystemThemeResolution {
            theme,
            source,
            fingerprint,
        };
    }

    // Tier 3: live terminal OSC 10/11/4 palette.
    if let Some(pal) = osc.filter(|p| p.is_usable()) {
        return SystemThemeResolution {
            theme: build_from_terminal_palette(pal),
            source: SystemThemeSource::TerminalOsc,
            fingerprint,
        };
    }

    // Tier 4: pure ANSI fallback using terminal default colors.
    SystemThemeResolution {
        theme: ansi_fallback_theme(),
        source: SystemThemeSource::AnsiFallback,
        fingerprint,
    }
}

fn try_parse_candidate(
    cand: &CandidateFile,
    env: &SystemEnv,
    prefer_dark: bool,
) -> Option<(Theme, SystemThemeSource)> {
    let meta = fs::metadata(&cand.path).ok()?;
    if !meta.is_file() || meta.len() > MAX_PALETTE_BYTES {
        return None;
    }
    match cand.kind {
        CandidateKind::CustomJson => {
            let bytes = fs::read(&cand.path).ok()?;
            let (theme, _detected) = parse_json_palette(&bytes, prefer_dark)?;
            Some((theme, SystemThemeSource::CustomJson))
        }
        CandidateKind::MatugenJson => {
            let bytes = fs::read(&cand.path).ok()?;
            let (theme, _detected) = parse_json_palette(&bytes, prefer_dark)?;
            Some((theme, SystemThemeSource::Matugen))
        }
        CandidateKind::WallustJson => {
            let bytes = fs::read(&cand.path).ok()?;
            let (theme, _detected) = parse_json_palette(&bytes, prefer_dark)?;
            Some((theme, SystemThemeSource::Wallust))
        }
        CandidateKind::PywalJson => {
            let bytes = fs::read(&cand.path).ok()?;
            let (theme, _detected) = parse_json_palette(&bytes, prefer_dark)?;
            Some((theme, SystemThemeSource::Pywal))
        }
        CandidateKind::GtkColorsCss => {
            parse_css_palette_file(&cand.path, prefer_dark, env.home_dir.as_deref(), false)
        }
        CandidateKind::GtkDynamicCss => {
            parse_css_palette_file(&cand.path, prefer_dark, env.home_dir.as_deref(), true)
        }
    }
}

fn read_gtk_prefer_dark(config_dir: Option<&Path>) -> Option<bool> {
    let cfg = config_dir?;
    for rel in ["gtk-4.0/settings.ini", "gtk-3.0/settings.ini"] {
        let Ok(text) = fs::read_to_string(cfg.join(rel)) else {
            continue;
        };
        let mut in_settings = false;
        for raw in text.lines() {
            let line = raw.trim();
            if let Some(sec) = line.strip_prefix('[').and_then(|s| s.strip_suffix(']')) {
                in_settings = sec.trim().eq_ignore_ascii_case("Settings");
                continue;
            }
            if !in_settings {
                continue;
            }
            if let Some((k, v)) = line.split_once('=') {
                if k.trim() == "gtk-application-prefer-dark-theme" {
                    return match v
                        .trim()
                        .trim_matches('"')
                        .trim_matches('\'')
                        .to_ascii_lowercase()
                        .as_str()
                    {
                        "true" | "1" | "yes" => Some(true),
                        "false" | "0" | "no" => Some(false),
                        _ => None,
                    };
                }
            }
        }
    }
    None
}

/// Parses Matugen (v2 nested / v3 per-token), Material 3 flat/mode JSON, or Pywal/Wallust JSON.
pub(crate) fn parse_json_palette(
    bytes: &[u8],
    prefer_dark: bool,
) -> Option<(Theme, SystemThemeSource)> {
    let value: Value = serde_json::from_slice(bytes).ok()?;
    let mode_dark = value
        .get("mode")
        .and_then(Value::as_str)
        .and_then(|m| match m.trim().to_ascii_lowercase().as_str() {
            "light" => Some(false),
            "dark" => Some(true),
            _ => None,
        })
        .unwrap_or(prefer_dark);

    // Pywal / Wallust: { "special": { "background", "foreground" }, "colors": { "color0".."color15" } }
    if let (Some(special), Some(colors)) = (value.get("special"), value.get("colors")) {
        if let Some(theme) = build_from_pywal_json(special, colors) {
            return Some((theme, SystemThemeSource::Pywal));
        }
    }

    // Matugen v2 nested: { "colors": { "dark": { ... }, "light": { ... } } }
    if let Some(colors) = value.get("colors").and_then(Value::as_object) {
        if let Some(mode_obj) = select_mode_obj(colors, mode_dark) {
            if let Some(theme) = build_from_material_tokens(mode_obj, mode_dark) {
                return Some((theme, SystemThemeSource::Matugen));
            }
        }
        // Matugen v3 per-token: { "colors": { "primary": { "dark": { "color": "#..." }, ... } } }
        if let Some(theme) = build_from_matugen_per_token(colors, mode_dark) {
            return Some((theme, SystemThemeSource::Matugen));
        }
    }

    // Top-level mode objects: { "dark": { ... }, "light": { ... } }
    if let Some(root) = value.as_object() {
        if let Some(mode_obj) = select_mode_obj(root, mode_dark) {
            if let Some(theme) = build_from_material_tokens(mode_obj, mode_dark) {
                return Some((theme, SystemThemeSource::Matugen));
            }
        }
        if let Some(theme) = build_from_material_tokens(root, mode_dark) {
            return Some((theme, SystemThemeSource::Matugen));
        }
    }

    None
}

fn select_mode_obj(
    map: &serde_json::Map<String, Value>,
    prefer_dark: bool,
) -> Option<&serde_json::Map<String, Value>> {
    let (primary, fallback) = if prefer_dark {
        ("dark", "light")
    } else {
        ("light", "dark")
    };
    map.get(primary)
        .or_else(|| map.get(fallback))
        .or_else(|| map.get("default"))
        .and_then(Value::as_object)
}

fn extract_hex_leaf(val: &Value, prefer_dark: bool) -> Option<(u8, u8, u8)> {
    if let Some(s) = val.as_str() {
        return parse_hex_rgb(s);
    }
    let obj = val.as_object()?;
    if let Some(c) = obj.get("color").and_then(Value::as_str) {
        if let Some(rgb) = parse_hex_rgb(c) {
            return Some(rgb);
        }
    }
    let (primary, fallback) = if prefer_dark {
        ("dark", "light")
    } else {
        ("light", "dark")
    };
    for key in [primary, "default", fallback] {
        if let Some(nested) = obj.get(key) {
            if let Some(rgb) = extract_hex_leaf(nested, prefer_dark) {
                return Some(rgb);
            }
        }
    }
    None
}

fn build_from_material_tokens(
    tokens: &serde_json::Map<String, Value>,
    prefer_dark: bool,
) -> Option<Theme> {
    let get = |name: &str| {
        tokens
            .get(name)
            .and_then(|v| extract_hex_leaf(v, prefer_dark))
    };
    let bg = get("background").or_else(|| get("surface"))?;
    let fg = get("on_background").or_else(|| get("on_surface"))?;
    let accent = get("primary")?;
    let is_dark = relative_luminance(bg) < 0.45;
    let surface = get("surface_container")
        .or_else(|| get("surface_container_low"))
        .or_else(|| get("surface"))
        .unwrap_or_else(|| mix_rgb(bg, fg, if is_dark { 0.05 } else { 0.04 }));
    let muted = get("on_surface_variant")
        .map(|c| ensure_contrast(c, bg, fg, 4.0))
        .unwrap_or_else(|| mix_rgb(bg, fg, 0.60));
    let border = get("outline_variant")
        .or_else(|| get("outline"))
        .unwrap_or_else(|| mix_rgb(bg, fg, 0.22));
    let highlight_bg = get("surface_container_high")
        .or_else(|| get("surface_container_highest"))
        .unwrap_or_else(|| mix_rgb(bg, accent, if is_dark { 0.20 } else { 0.16 }));
    let highlight_fg = get("on_surface")
        .map(|c| ensure_contrast(c, highlight_bg, fg, 4.5))
        .unwrap_or_else(|| {
            ensure_contrast(
                fg,
                highlight_bg,
                if is_dark {
                    (245, 245, 250)
                } else {
                    (16, 18, 24)
                },
                4.5,
            )
        });
    let accent_readable = ensure_contrast(accent, bg, fg, 3.5);
    let lyrics_active = accent_readable;
    let lyrics_inactive = get("outline")
        .map(|c| ensure_contrast(mix_rgb(bg, c, 0.85), bg, fg, 2.8))
        .unwrap_or_else(|| mix_rgb(bg, fg, 0.48));
    let error = get("error")
        .map(|c| ensure_contrast(c, bg, fg, 3.0))
        .unwrap_or(if is_dark {
            (0xff, 0x6b, 0x7a)
        } else {
            (0xc9, 0x2a, 0x3e)
        });
    let success = get("tertiary")
        .filter(|&t| rgb_distance(t, error) > 45.0)
        .map(|c| ensure_contrast(c, bg, fg, 3.0))
        .unwrap_or(if is_dark {
            (0x3e, 0xe6, 0x9c)
        } else {
            (0x0f, 0x7b, 0x4e)
        });
    let warning = get("secondary")
        .filter(|&s| rgb_distance(s, success) > 45.0 && rgb_distance(s, error) > 45.0)
        .map(|c| ensure_contrast(c, bg, fg, 3.0))
        .unwrap_or(if is_dark {
            (0xff, 0xc2, 0x57)
        } else {
            (0xa6, 0x62, 0x00)
        });

    Some(theme_from_rgb(
        bg,
        surface,
        fg,
        muted,
        accent_readable,
        border,
        highlight_bg,
        highlight_fg,
        lyrics_active,
        lyrics_inactive,
        success,
        warning,
        error,
    ))
}

fn build_from_matugen_per_token(
    colors: &serde_json::Map<String, Value>,
    prefer_dark: bool,
) -> Option<Theme> {
    build_from_material_tokens(colors, prefer_dark)
}

fn build_from_pywal_json(special: &Value, colors: &Value) -> Option<Theme> {
    let pick = |obj: &Value, key: &str| -> Option<(u8, u8, u8)> {
        obj.get(key).and_then(Value::as_str).and_then(parse_hex_rgb)
    };
    let bg = pick(special, "background").or_else(|| pick(colors, "color0"))?;
    let fg = pick(special, "foreground").or_else(|| pick(colors, "color15"))?;
    let c1 = pick(colors, "color1");
    let c2 = pick(colors, "color2");
    let c3 = pick(colors, "color3");
    let c4 = pick(colors, "color4");
    let c5 = pick(colors, "color5");
    let c6 = pick(colors, "color6");
    let c7 = pick(colors, "color7");
    let c8 = pick(colors, "color8");
    let cursor = pick(special, "cursor");
    let color0 = pick(colors, "color0");

    let accent_raw = [c4, c6, cursor, c5, c1]
        .into_iter()
        .flatten()
        .find(|&c| contrast_ratio(c, bg) >= 2.2)
        .or(c4)
        .or(c6)
        .or(cursor)
        .unwrap_or(fg);

    Some(build_from_ansi16_values(
        bg, fg, color0, c1, c2, c3, c4, c5, c6, c7, c8, accent_raw,
    ))
}

fn build_from_terminal_palette(pal: &TerminalPalette) -> Theme {
    let bg = pal.bg.or(pal.ansi[0]).unwrap_or((0x12, 0x14, 0x1c));
    let fg = pal
        .fg
        .or(pal.ansi[15])
        .or(pal.ansi[7])
        .unwrap_or((0xe6, 0xed, 0xf3));
    let accent_raw = [
        pal.ansi[4],
        pal.ansi[12],
        pal.ansi[6],
        pal.ansi[14],
        pal.ansi[5],
    ]
    .into_iter()
    .flatten()
    .find(|&c| contrast_ratio(c, bg) >= 2.2)
    .or(pal.ansi[4])
    .or(pal.ansi[6])
    .unwrap_or(fg);

    build_from_ansi16_values(
        bg,
        fg,
        pal.ansi[0],
        pal.ansi[9].or(pal.ansi[1]),
        pal.ansi[10].or(pal.ansi[2]),
        pal.ansi[11].or(pal.ansi[3]),
        pal.ansi[12].or(pal.ansi[4]),
        pal.ansi[13].or(pal.ansi[5]),
        pal.ansi[14].or(pal.ansi[6]),
        pal.ansi[7],
        pal.ansi[8],
        accent_raw,
    )
}

#[allow(clippy::too_many_arguments)]
fn build_from_ansi16_values(
    bg: (u8, u8, u8),
    fg: (u8, u8, u8),
    color0: Option<(u8, u8, u8)>,
    color1: Option<(u8, u8, u8)>,
    color2: Option<(u8, u8, u8)>,
    color3: Option<(u8, u8, u8)>,
    _color4: Option<(u8, u8, u8)>,
    _color5: Option<(u8, u8, u8)>,
    _color6: Option<(u8, u8, u8)>,
    color7: Option<(u8, u8, u8)>,
    color8: Option<(u8, u8, u8)>,
    accent_raw: (u8, u8, u8),
) -> Theme {
    let is_dark = relative_luminance(bg) < 0.45;
    let accent = ensure_contrast(accent_raw, bg, fg, 3.5);
    let surface = match color0 {
        Some(c0) if rgb_distance(c0, bg) >= 10.0 => c0,
        _ => mix_rgb(bg, fg, if is_dark { 0.055 } else { 0.045 }),
    };
    let muted_base = color8
        .filter(|&c| contrast_ratio(c, bg) >= 3.8)
        .or(color7.map(|c| mix_rgb(bg, c, 0.78)))
        .unwrap_or_else(|| mix_rgb(bg, fg, 0.60));
    let muted = ensure_contrast(muted_base, bg, fg, 4.0);
    let border = color8
        .filter(|&c| rgb_distance(c, bg) >= 22.0)
        .unwrap_or_else(|| mix_rgb(bg, fg, 0.22));
    let highlight_bg = mix_rgb(bg, accent, if is_dark { 0.22 } else { 0.16 });
    let highlight_fg = ensure_contrast(
        fg,
        highlight_bg,
        if is_dark {
            (245, 247, 252)
        } else {
            (16, 18, 24)
        },
        4.5,
    );
    let lyrics_active = accent;
    let lyrics_inactive = mix_rgb(bg, fg, 0.45);
    let success = color2
        .map(|c| ensure_contrast(c, bg, fg, 3.0))
        .unwrap_or(if is_dark {
            (0x3e, 0xe6, 0x9c)
        } else {
            (0x0f, 0x7b, 0x4e)
        });
    let warning = color3
        .map(|c| ensure_contrast(c, bg, fg, 3.0))
        .unwrap_or(if is_dark {
            (0xff, 0xc2, 0x57)
        } else {
            (0xa6, 0x62, 0x00)
        });
    let error = color1
        .map(|c| ensure_contrast(c, bg, fg, 3.0))
        .unwrap_or(if is_dark {
            (0xff, 0x6b, 0x7a)
        } else {
            (0xc9, 0x2a, 0x3e)
        });

    theme_from_rgb(
        bg,
        surface,
        fg,
        muted,
        accent,
        border,
        highlight_bg,
        highlight_fg,
        lyrics_active,
        lyrics_inactive,
        success,
        warning,
        error,
    )
}

#[allow(clippy::too_many_arguments)]
fn theme_from_rgb(
    bg: (u8, u8, u8),
    surface: (u8, u8, u8),
    fg: (u8, u8, u8),
    muted: (u8, u8, u8),
    accent: (u8, u8, u8),
    border: (u8, u8, u8),
    highlight_bg: (u8, u8, u8),
    highlight_fg: (u8, u8, u8),
    lyrics_active: (u8, u8, u8),
    lyrics_inactive: (u8, u8, u8),
    success: (u8, u8, u8),
    warning: (u8, u8, u8),
    error: (u8, u8, u8),
) -> Theme {
    let rgb = |(r, g, b)| RgbColor::Rgb(r, g, b);
    Theme {
        name: SYSTEM_THEME_NAME.into(),
        transparent_bg: None,
        hyprland_opacity: None,
        bg: rgb(bg),
        surface: rgb(surface),
        fg: rgb(fg),
        muted: rgb(muted),
        accent: rgb(accent),
        border: rgb(border),
        highlight_bg: rgb(highlight_bg),
        highlight_fg: rgb(highlight_fg),
        lyrics_active: rgb(lyrics_active),
        lyrics_inactive: rgb(lyrics_inactive),
        success: rgb(success),
        warning: rgb(warning),
        error: rgb(error),
    }
}

pub(crate) fn ansi_fallback_theme() -> Theme {
    Theme {
        name: SYSTEM_THEME_NAME.into(),
        transparent_bg: None,
        hyprland_opacity: None,
        bg: RgbColor::Reset,
        surface: RgbColor::Reset,
        fg: RgbColor::Ansi(AnsiColor::White),
        muted: RgbColor::Ansi(AnsiColor::Gray),
        accent: RgbColor::Ansi(AnsiColor::Blue),
        border: RgbColor::Ansi(AnsiColor::DarkGray),
        highlight_bg: RgbColor::Ansi(AnsiColor::DarkGray),
        highlight_fg: RgbColor::Ansi(AnsiColor::White),
        lyrics_active: RgbColor::Ansi(AnsiColor::Cyan),
        lyrics_inactive: RgbColor::Ansi(AnsiColor::DarkGray),
        success: RgbColor::Ansi(AnsiColor::Green),
        warning: RgbColor::Ansi(AnsiColor::Yellow),
        error: RgbColor::Ansi(AnsiColor::Red),
    }
}

// ---------------------------------------------------------------------------
// GTK / Matugen CSS parsing (`@define-color`, `:root` vars, shallow `@import`)
// ---------------------------------------------------------------------------

struct CssSheet<'a> {
    home_dir: Option<&'a Path>,
    defines: HashMap<String, String>,
    vars: HashMap<String, String>,
    visited: HashSet<PathBuf>,
    saw_dynamic_import: bool,
}

impl<'a> CssSheet<'a> {
    fn new(home_dir: Option<&'a Path>) -> Self {
        Self {
            home_dir,
            defines: HashMap::new(),
            vars: HashMap::new(),
            visited: HashSet::new(),
            saw_dynamic_import: false,
        }
    }

    fn parse_file(&mut self, path: &Path, depth: usize) {
        if depth > MAX_IMPORT_DEPTH {
            return;
        }
        let canon = fs::canonicalize(path).unwrap_or_else(|_| path.to_path_buf());
        if !self.visited.insert(canon) {
            return;
        }
        let Ok(meta) = fs::metadata(path) else {
            return;
        };
        if !meta.is_file() || meta.len() > MAX_PALETTE_BYTES {
            return;
        }
        let Ok(text) = fs::read_to_string(path) else {
            return;
        };
        self.parse_str(&text, path.parent(), depth);
    }

    fn parse_str(&mut self, input: &str, base_dir: Option<&Path>, depth: usize) {
        let cleaned = strip_css_comments(input);
        for raw_stmt in cleaned.split([';', '{', '}']) {
            let stmt = raw_stmt.trim();
            if stmt.is_empty() {
                continue;
            }
            if let Some(rest) = strip_prefix_ci(stmt, "@import") {
                if let Some(target) = parse_css_import_target(rest.trim()) {
                    let lower = target.to_ascii_lowercase();
                    if lower.contains("color")
                        || lower.contains("matugen")
                        || lower.contains("wal")
                        || lower.contains("wallust")
                        || lower.contains("noctalia")
                        || lower.contains("caelestia")
                        || lower.contains("theme")
                    {
                        self.saw_dynamic_import = true;
                    }
                    if let Some(resolved) = resolve_import_path(&target, base_dir, self.home_dir) {
                        self.parse_file(&resolved, depth + 1);
                    }
                }
            } else if let Some(rest) = strip_prefix_ci(stmt, "@define-color") {
                let trimmed = rest.trim();
                if let Some(idx) = trimmed.find(char::is_whitespace) {
                    let name = trimmed[..idx].trim().to_ascii_lowercase();
                    let expr = trimmed[idx..].trim().to_string();
                    if !name.is_empty() && !expr.is_empty() {
                        self.defines.insert(name, expr);
                    }
                }
            } else if let Some((k, v)) = stmt.split_once(':') {
                let key = k.trim();
                if key.starts_with("--") {
                    let val = v.trim();
                    if !val.is_empty() {
                        self.vars.insert(key.to_ascii_lowercase(), val.to_string());
                    }
                }
            }
        }
    }

    fn lookup(&self, names: &[&str]) -> Option<(u8, u8, u8)> {
        for name in names {
            let lower = name.to_ascii_lowercase();
            if let Some(expr) = self.defines.get(&lower) {
                if let Some(rgb) = self.eval_expr(expr, 0) {
                    return Some(rgb);
                }
            }
            let var_name = format!("--{}", lower.replace('_', "-"));
            if let Some(expr) = self.vars.get(&var_name) {
                if let Some(rgb) = self.eval_expr(expr, 0) {
                    return Some(rgb);
                }
            }
        }
        None
    }

    fn has_material_tokens(&self) -> bool {
        let keys = [
            "primary",
            "on_background",
            "surface_container",
            "surface_container_low",
            "outline_variant",
        ];
        keys.iter().any(|k| {
            self.defines.contains_key(*k)
                || self
                    .vars
                    .contains_key(&format!("--{}", k.replace('_', "-")))
        })
    }

    fn eval_expr(&self, expr: &str, depth: usize) -> Option<(u8, u8, u8)> {
        if depth > MAX_ALIAS_DEPTH {
            return None;
        }
        let s = expr.trim();
        if let Some(rgb) = parse_hex_rgb(s) {
            return Some(rgb);
        }
        if let Some(alias) = s.strip_prefix('@') {
            let key = alias.trim().to_ascii_lowercase();
            return self
                .defines
                .get(&key)
                .and_then(|v| self.eval_expr(v, depth + 1));
        }
        if let Some(inner) = strip_func(s, "var") {
            let mut parts = split_top_level_commas(inner);
            if let Some(var_name) = parts.next() {
                let key = var_name.trim().to_ascii_lowercase();
                if let Some(val) = self.vars.get(&key) {
                    if let Some(rgb) = self.eval_expr(val, depth + 1) {
                        return Some(rgb);
                    }
                }
            }
            if let Some(fallback) = parts.next() {
                return self.eval_expr(fallback, depth + 1);
            }
            return None;
        }
        if let Some(inner) = strip_func(s, "rgb").or_else(|| strip_func(s, "rgba")) {
            return parse_css_rgb_args(inner);
        }
        if let Some(inner) = strip_func(s, "alpha") {
            let mut parts = split_top_level_commas(inner);
            let base = parts.next()?;
            return self.eval_expr(base, depth + 1);
        }
        if let Some(inner) = strip_func(s, "mix") {
            let mut parts = split_top_level_commas(inner);
            let a = self.eval_expr(parts.next()?, depth + 1)?;
            let b = self.eval_expr(parts.next()?, depth + 1)?;
            let t = parts.next()?.trim().parse::<f32>().ok()?;
            return Some(mix_rgb(a, b, t));
        }
        if let Some(inner) = strip_func(s, "shade") {
            let mut parts = split_top_level_commas(inner);
            let c = self.eval_expr(parts.next()?, depth + 1)?;
            let factor = parts.next()?.trim().parse::<f32>().ok()?;
            let scale = |v: u8| ((v as f32) * factor).round().clamp(0.0, 255.0) as u8;
            return Some((scale(c.0), scale(c.1), scale(c.2)));
        }
        None
    }
}

fn parse_css_palette_file(
    path: &Path,
    _prefer_dark: bool,
    home_dir: Option<&Path>,
    require_dynamic: bool,
) -> Option<(Theme, SystemThemeSource)> {
    let mut sheet = CssSheet::new(home_dir);
    sheet.parse_file(path, 0);
    let is_material = sheet.has_material_tokens();
    if require_dynamic && !is_material && !sheet.saw_dynamic_import {
        return None;
    }
    let bg = sheet.lookup(&["background", "window_bg_color", "theme_bg_color", "surface"])?;
    let fg = sheet.lookup(&[
        "on_background",
        "on_surface",
        "window_fg_color",
        "theme_fg_color",
        "view_fg_color",
    ])?;
    let accent = sheet.lookup(&[
        "primary",
        "accent_bg_color",
        "accent_color",
        "theme_selected_bg_color",
    ])?;
    let is_dark = relative_luminance(bg) < 0.45;
    let surface = sheet
        .lookup(&[
            "surface_container",
            "surface_container_low",
            "view_bg_color",
            "card_bg_color",
            "popover_bg_color",
            "headerbar_bg_color",
        ])
        .unwrap_or_else(|| mix_rgb(bg, fg, if is_dark { 0.05 } else { 0.04 }));
    let muted = sheet
        .lookup(&["on_surface_variant", "outline", "insensitive_fg_color"])
        .map(|c| ensure_contrast(c, bg, fg, 3.0))
        .unwrap_or_else(|| mix_rgb(bg, fg, 0.56));
    let border = sheet
        .lookup(&["outline_variant", "borders", "border_color", "outline"])
        .unwrap_or_else(|| mix_rgb(bg, fg, 0.22));
    let highlight_bg = sheet
        .lookup(&[
            "surface_container_high",
            "surface_container_highest",
            "primary_container",
            "theme_selected_bg_color",
        ])
        .unwrap_or_else(|| mix_rgb(bg, accent, if is_dark { 0.20 } else { 0.16 }));
    let highlight_fg = sheet
        .lookup(&[
            "on_primary_container",
            "on_surface",
            "accent_fg_color",
            "theme_selected_fg_color",
        ])
        .map(|c| ensure_contrast(c, highlight_bg, fg, 4.5))
        .unwrap_or_else(|| {
            ensure_contrast(
                fg,
                highlight_bg,
                if is_dark {
                    (245, 245, 250)
                } else {
                    (16, 18, 24)
                },
                4.5,
            )
        });
    let accent_readable = ensure_contrast(accent, bg, fg, 3.0);
    let lyrics_active = accent_readable;
    let lyrics_inactive = sheet
        .lookup(&["outline", "on_surface_variant"])
        .map(|c| ensure_contrast(mix_rgb(bg, c, 0.85), bg, fg, 2.3))
        .unwrap_or_else(|| mix_rgb(bg, fg, 0.44));
    let error = sheet
        .lookup(&["error", "error_color", "error_bg_color"])
        .map(|c| ensure_contrast(c, bg, fg, 3.0))
        .unwrap_or(if is_dark {
            (0xff, 0x6b, 0x7a)
        } else {
            (0xc9, 0x2a, 0x3e)
        });
    let success = sheet
        .lookup(&["tertiary", "success_color", "success_bg_color"])
        .filter(|&t| rgb_distance(t, error) > 45.0)
        .map(|c| ensure_contrast(c, bg, fg, 3.0))
        .unwrap_or(if is_dark {
            (0x3e, 0xe6, 0x9c)
        } else {
            (0x0f, 0x7b, 0x4e)
        });
    let warning = sheet
        .lookup(&["warning_color", "warning_bg_color", "secondary"])
        .filter(|&s| rgb_distance(s, success) > 45.0 && rgb_distance(s, error) > 45.0)
        .map(|c| ensure_contrast(c, bg, fg, 3.0))
        .unwrap_or(if is_dark {
            (0xff, 0xc2, 0x57)
        } else {
            (0xa6, 0x62, 0x00)
        });

    let source = if is_material {
        SystemThemeSource::Matugen
    } else {
        SystemThemeSource::GtkCss
    };
    Some((
        theme_from_rgb(
            bg,
            surface,
            fg,
            muted,
            accent_readable,
            border,
            highlight_bg,
            highlight_fg,
            lyrics_active,
            lyrics_inactive,
            success,
            warning,
            error,
        ),
        source,
    ))
}

fn strip_css_comments(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    let mut rest = input;
    while let Some(start) = rest.find("/*") {
        out.push_str(&rest[..start]);
        if let Some(end) = rest[start + 2..].find("*/") {
            rest = &rest[start + 2 + end + 2..];
        } else {
            return out;
        }
    }
    out.push_str(rest);
    out
}

fn strip_prefix_ci<'a>(s: &'a str, prefix: &str) -> Option<&'a str> {
    if s.len() >= prefix.len()
        && s.is_char_boundary(prefix.len())
        && s[..prefix.len()].eq_ignore_ascii_case(prefix)
    {
        Some(&s[prefix.len()..])
    } else {
        None
    }
}

fn strip_func<'a>(s: &'a str, name: &str) -> Option<&'a str> {
    let after = strip_prefix_ci(s, name)?;
    let inner = after.strip_prefix('(')?.strip_suffix(')')?;
    Some(inner)
}

fn split_top_level_commas(s: &str) -> impl Iterator<Item = &str> {
    let mut depth = 0usize;
    let mut start = 0usize;
    let mut parts = Vec::new();
    for (i, ch) in s.char_indices() {
        match ch {
            '(' => depth += 1,
            ')' => depth = depth.saturating_sub(1),
            ',' if depth == 0 => {
                parts.push(&s[start..i]);
                start = i + 1;
            }
            _ => {}
        }
    }
    parts.push(&s[start..]);
    parts.into_iter()
}

fn parse_css_import_target(rest: &str) -> Option<String> {
    let s = rest.trim();
    let s = if let Some(inner) = strip_func(s, "url") {
        inner.trim()
    } else {
        s
    };
    let unquoted = s.trim_matches('"').trim_matches('\'').trim();
    if unquoted.is_empty() || unquoted.contains("://") && !unquoted.starts_with("file://") {
        return None;
    }
    Some(
        unquoted
            .strip_prefix("file://")
            .unwrap_or(unquoted)
            .to_string(),
    )
}

fn resolve_import_path(
    target: &str,
    base_dir: Option<&Path>,
    home_dir: Option<&Path>,
) -> Option<PathBuf> {
    if let Some(rest) = target.strip_prefix("~/") {
        return home_dir.map(|h| h.join(rest));
    }
    let p = Path::new(target);
    if p.is_absolute() {
        return Some(p.to_path_buf());
    }
    base_dir.map(|b| b.join(p))
}

fn parse_css_rgb_args(inner: &str) -> Option<(u8, u8, u8)> {
    let main = inner.split('/').next()?.trim();
    let tokens: Vec<&str> = if main.contains(',') {
        main.split(',').map(str::trim).collect()
    } else {
        main.split_whitespace().collect()
    };
    if tokens.len() < 3 {
        return None;
    }
    let parse_ch = |t: &str| -> Option<u8> {
        if let Some(pct) = t.strip_suffix('%') {
            let v = pct.trim().parse::<f32>().ok()?;
            Some((v.clamp(0.0, 100.0) * 2.55).round() as u8)
        } else {
            let v = t.parse::<f32>().ok()?;
            Some(v.clamp(0.0, 255.0).round() as u8)
        }
    };
    Some((
        parse_ch(tokens[0])?,
        parse_ch(tokens[1])?,
        parse_ch(tokens[2])?,
    ))
}

// ---------------------------------------------------------------------------
// Terminal OSC 10 / 11 / 4 palette query & parser
// ---------------------------------------------------------------------------

#[cfg(unix)]
fn query_terminal_palette() -> Option<TerminalPalette> {
    use std::io::Write as _;
    use std::time::{Duration, Instant};

    if std::env::var_os("TMUX").is_some_and(|v| !v.is_empty()) {
        return None;
    }
    let term = std::env::var("TERM").unwrap_or_default();
    if term.is_empty() || term == "dumb" {
        return None;
    }
    // SAFETY: `isatty` only inspects standard file descriptor numbers.
    let is_tty =
        unsafe { libc::isatty(libc::STDIN_FILENO) == 1 && libc::isatty(libc::STDOUT_FILENO) == 1 };
    if !is_tty {
        return None;
    }

    struct TermiosGuard {
        orig: libc::termios,
    }
    impl Drop for TermiosGuard {
        fn drop(&mut self) {
            // SAFETY: `self.orig` was obtained from a successful `tcgetattr` on STDIN_FILENO.
            unsafe {
                let _ = libc::tcsetattr(libc::STDIN_FILENO, libc::TCSANOW, &self.orig);
            }
        }
    }

    let mut orig: libc::termios = // SAFETY: zeroed POD struct overwritten by `tcgetattr`.
        unsafe { std::mem::zeroed() };
    // SAFETY: `orig` points to a valid `termios` buffer for STDIN_FILENO.
    if unsafe { libc::tcgetattr(libc::STDIN_FILENO, &mut orig) } != 0 {
        return None;
    }
    let _guard = TermiosGuard { orig };
    let mut raw = orig;
    raw.c_lflag &= !(libc::ICANON | libc::ECHO | libc::ISIG);
    raw.c_cc[libc::VMIN] = 0;
    raw.c_cc[libc::VTIME] = 0;
    // SAFETY: `raw` is a valid modified copy of `orig` for STDIN_FILENO.
    if unsafe { libc::tcsetattr(libc::STDIN_FILENO, libc::TCSANOW, &raw) } != 0 {
        return None;
    }

    let mut query = String::with_capacity(256);
    query.push_str("\x1b]10;?\x1b\\\x1b]11;?\x1b\\");
    for idx in 0..16u8 {
        query.push_str(&format!("\x1b]4;{idx};?\x1b\\"));
    }
    query.push_str("\x1b[c");

    {
        let mut stdout = std::io::stdout().lock();
        if stdout.write_all(query.as_bytes()).is_err() || stdout.flush().is_err() {
            return None;
        }
    }

    let deadline = Instant::now() + Duration::from_millis(80);
    let mut buf = Vec::with_capacity(1024);
    let mut chunk = [0u8; 512];
    while buf.len() < 4096 {
        let now = Instant::now();
        if now >= deadline {
            break;
        }
        let remain_ms = deadline.duration_since(now).as_millis().min(80) as i32;
        let mut pfd = libc::pollfd {
            fd: libc::STDIN_FILENO,
            events: libc::POLLIN,
            revents: 0,
        };
        // SAFETY: `pfd` is a valid stack `pollfd` with count 1.
        let rc = unsafe { libc::poll(&mut pfd, 1, remain_ms) };
        if rc <= 0 || (pfd.revents & libc::POLLIN) == 0 {
            break;
        }
        // SAFETY: `chunk` is a valid mutable byte buffer of length `chunk.len()`.
        let n = unsafe {
            libc::read(
                libc::STDIN_FILENO,
                chunk.as_mut_ptr().cast::<libc::c_void>(),
                chunk.len(),
            )
        };
        if n <= 0 {
            break;
        }
        buf.extend_from_slice(&chunk[..n as usize]);
        if contains_da1_response(&buf) {
            break;
        }
    }

    let palette = parse_osc_responses(&String::from_utf8_lossy(&buf));
    palette.is_usable().then_some(palette)
}

#[cfg(not(unix))]
fn query_terminal_palette() -> Option<TerminalPalette> {
    None
}

fn contains_da1_response(buf: &[u8]) -> bool {
    let mut i = 0;
    while i + 3 < buf.len() {
        if buf[i] == 0x1b && buf[i + 1] == b'[' && buf[i + 2] == b'?' {
            let mut j = i + 3;
            while j < buf.len() && (buf[j].is_ascii_digit() || buf[j] == b';') {
                j += 1;
            }
            if j < buf.len() && buf[j] == b'c' {
                return true;
            }
        }
        i += 1;
    }
    false
}

/// Parses OSC 10 (fg), OSC 11 (bg), and OSC 4;N (ANSI 0..15) replies terminated by BEL or ST.
pub(crate) fn parse_osc_responses(raw: &str) -> TerminalPalette {
    let mut palette = TerminalPalette::default();
    let bytes = raw.as_bytes();
    let mut i = 0;
    while i + 1 < bytes.len() {
        if bytes[i] == 0x1b && bytes[i + 1] == b']' {
            let start = i + 2;
            let mut end = start;
            let mut next_i = bytes.len();
            while end < bytes.len() {
                if bytes[end] == 0x07 {
                    next_i = end + 1;
                    break;
                }
                if bytes[end] == 0x1b && end + 1 < bytes.len() && bytes[end + 1] == b'\\' {
                    next_i = end + 2;
                    break;
                }
                end += 1;
            }
            if next_i <= bytes.len() && end > start {
                let body = &raw[start..end];
                apply_osc_body(&mut palette, body);
            }
            i = next_i;
        } else {
            i += 1;
        }
    }
    palette
}

fn apply_osc_body(palette: &mut TerminalPalette, body: &str) {
    if let Some(spec) = body.strip_prefix("10;") {
        if let Some(rgb) = parse_osc_color(spec) {
            palette.fg = Some(rgb);
        }
    } else if let Some(spec) = body.strip_prefix("11;") {
        if let Some(rgb) = parse_osc_color(spec) {
            palette.bg = Some(rgb);
        }
    } else if let Some(rest) = body.strip_prefix("4;") {
        if let Some((idx_str, spec)) = rest.split_once(';') {
            if let Ok(idx) = idx_str.parse::<usize>() {
                if idx < 16 {
                    if let Some(rgb) = parse_osc_color(spec) {
                        palette.ansi[idx] = Some(rgb);
                    }
                }
            }
        }
    }
}

fn parse_osc_color(spec: &str) -> Option<(u8, u8, u8)> {
    let s = spec.trim();
    if let Some(rgb) = parse_hex_rgb(s) {
        return Some(rgb);
    }
    let body = s.strip_prefix("rgb:")?;
    let mut parts = body.split('/');
    let r = scale_hex_component(parts.next()?)?;
    let g = scale_hex_component(parts.next()?)?;
    let b = scale_hex_component(parts.next()?)?;
    Some((r, g, b))
}

fn scale_hex_component(comp: &str) -> Option<u8> {
    if comp.is_empty() || comp.len() > 4 || !comp.bytes().all(|b| b.is_ascii_hexdigit()) {
        return None;
    }
    let val = u32::from_str_radix(comp, 16).ok()?;
    let max = (1u32 << (comp.len() * 4)) - 1;
    Some(((val * 255 + max / 2) / max).min(255) as u8)
}

// ---------------------------------------------------------------------------
// Color parsing, contrast math, and hashing helpers
// ---------------------------------------------------------------------------

fn parse_hex_rgb(input: &str) -> Option<(u8, u8, u8)> {
    let hex = input.trim().strip_prefix('#')?;
    if !hex.bytes().all(|b| b.is_ascii_hexdigit()) {
        return None;
    }
    match hex.len() {
        6 | 8 => {
            let r = u8::from_str_radix(&hex[0..2], 16).ok()?;
            let g = u8::from_str_radix(&hex[2..4], 16).ok()?;
            let b = u8::from_str_radix(&hex[4..6], 16).ok()?;
            Some((r, g, b))
        }
        3 => {
            let r = u8::from_str_radix(&hex[0..1], 16).ok()? * 17;
            let g = u8::from_str_radix(&hex[1..2], 16).ok()? * 17;
            let b = u8::from_str_radix(&hex[2..3], 16).ok()? * 17;
            Some((r, g, b))
        }
        _ => None,
    }
}

fn relative_luminance((r, g, b): (u8, u8, u8)) -> f32 {
    let lin = |c: u8| {
        let v = c as f32 / 255.0;
        if v <= 0.04045 {
            v / 12.92
        } else {
            ((v + 0.055) / 1.055).powf(2.4)
        }
    };
    0.2126 * lin(r) + 0.7152 * lin(g) + 0.0722 * lin(b)
}

fn contrast_ratio(a: (u8, u8, u8), b: (u8, u8, u8)) -> f32 {
    let l1 = relative_luminance(a);
    let l2 = relative_luminance(b);
    (l1.max(l2) + 0.05) / (l1.min(l2) + 0.05)
}

fn rgb_distance(a: (u8, u8, u8), b: (u8, u8, u8)) -> f32 {
    let dr = a.0 as f32 - b.0 as f32;
    let dg = a.1 as f32 - b.1 as f32;
    let db = a.2 as f32 - b.2 as f32;
    (dr * dr + dg * dg + db * db).sqrt()
}

fn mix_rgb(a: (u8, u8, u8), b: (u8, u8, u8), t: f32) -> (u8, u8, u8) {
    let t = t.clamp(0.0, 1.0);
    let mix = |x: u8, y: u8| ((x as f32) + ((y as f32) - (x as f32)) * t).round() as u8;
    (mix(a.0, b.0), mix(a.1, b.1), mix(a.2, b.2))
}

fn ensure_contrast(
    color: (u8, u8, u8),
    bg: (u8, u8, u8),
    target_fg: (u8, u8, u8),
    min_ratio: f32,
) -> (u8, u8, u8) {
    if contrast_ratio(color, bg) >= min_ratio {
        return color;
    }
    let mut best = color;
    for step in 1..=10 {
        let cand = mix_rgb(color, target_fg, step as f32 / 10.0);
        if contrast_ratio(cand, bg) >= min_ratio {
            return cand;
        }
        best = cand;
    }
    best
}

fn mtime_nanos(meta: &fs::Metadata) -> u64 {
    meta.modified()
        .ok()
        .and_then(|t| t.duration_since(SystemTime::UNIX_EPOCH).ok())
        .map(|d| d.as_nanos() as u64)
        .unwrap_or(0)
}

fn hash_terminal_palette(hasher: &mut Fnv1a, pal: &TerminalPalette) {
    for opt in [pal.bg, pal.fg].into_iter().chain(pal.ansi) {
        match opt {
            Some((r, g, b)) => {
                hasher.write_u64(1);
                hasher.write_u64(((r as u64) << 16) | ((g as u64) << 8) | (b as u64));
            }
            None => hasher.write_u64(0),
        }
    }
}

struct Fnv1a(u64);

impl Fnv1a {
    const fn new() -> Self {
        Self(0xcbf2_9ce4_8422_2325)
    }

    fn write_bytes(&mut self, bytes: &[u8]) {
        for &b in bytes {
            self.0 ^= b as u64;
            self.0 = self.0.wrapping_mul(0x0100_0000_01b3);
        }
    }

    fn write_str(&mut self, s: &str) {
        self.write_bytes(s.as_bytes());
    }

    fn write_u64(&mut self, v: u64) {
        self.write_bytes(&v.to_le_bytes());
    }

    const fn finish(self) -> u64 {
        self.0
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_matugen_v2_nested_dark_and_light_json() {
        let json = br##"{
            "colors": {
                "dark": {
                    "background": "#101318",
                    "surface_container": "#1c2026",
                    "on_background": "#e1e2e9",
                    "on_surface_variant": "#c3c6cf",
                    "primary": "#a3c9fe",
                    "secondary": "#bcc7db",
                    "tertiary": "#d9bde3",
                    "outline": "#8d9199",
                    "outline_variant": "#43474e",
                    "surface_container_high": "#272a30",
                    "on_surface": "#e1e2e9",
                    "error": "#ffb4ab"
                },
                "light": {
                    "background": "#f9f9ff",
                    "surface_container": "#edeef4",
                    "on_background": "#191c20",
                    "primary": "#39608f"
                }
            }
        }"##;
        let (dark, src) = parse_json_palette(json, true).expect("dark matugen palette");
        assert_eq!(src, SystemThemeSource::Matugen);
        assert_eq!(dark.name, "System");
        assert_eq!(dark.bg, RgbColor::Rgb(0x10, 0x13, 0x18));
        assert_eq!(dark.surface, RgbColor::Rgb(0x1c, 0x20, 0x26));
        assert_eq!(dark.accent, RgbColor::Rgb(0xa3, 0xc9, 0xfe));
        assert_eq!(dark.error, RgbColor::Rgb(0xff, 0xb4, 0xab));

        let (light, _) = parse_json_palette(json, false).expect("light matugen palette");
        assert_eq!(light.bg, RgbColor::Rgb(0xf9, 0xf9, 0xff));
        assert_eq!(light.accent, RgbColor::Rgb(0x39, 0x60, 0x8f));
    }

    #[test]
    fn parses_matugen_v3_per_token_json() {
        let json = br##"{
            "mode": "dark",
            "colors": {
                "background": { "dark": { "color": "#111318" }, "light": { "color": "#f9f9ff" } },
                "on_background": { "dark": { "color": "#e2e2e9" }, "light": { "color": "#191c20" } },
                "primary": { "dark": { "color": "#aac7ff" }, "light": { "color": "#415f91" } },
                "surface_container": { "dark": { "color": "#1d2024" }, "light": { "color": "#ededf4" } }
            }
        }"##;
        let (theme, src) = parse_json_palette(json, false).expect("json mode=dark wins");
        assert_eq!(src, SystemThemeSource::Matugen);
        assert_eq!(theme.bg, RgbColor::Rgb(0x11, 0x13, 0x18));
        assert_eq!(theme.accent, RgbColor::Rgb(0xaa, 0xc7, 0xff));
        assert_eq!(theme.surface, RgbColor::Rgb(0x1d, 0x20, 0x24));
    }

    #[test]
    fn parses_pywal_and_wallust_json() {
        let json = br##"{
            "special": {
                "background": "#0f111a",
                "foreground": "#eceff4",
                "cursor": "#88c0d0"
            },
            "colors": {
                "color0": "#0f111a",
                "color1": "#ff5370",
                "color2": "#c3e88d",
                "color3": "#ffcb6b",
                "color4": "#82aaff",
                "color7": "#babed8",
                "color8": "#4b5263",
                "color15": "#eceff4"
            }
        }"##;
        let (theme, src) = parse_json_palette(json, true).expect("pywal palette");
        assert_eq!(src, SystemThemeSource::Pywal);
        assert_eq!(theme.bg, RgbColor::Rgb(0x0f, 0x11, 0x1a));
        assert_eq!(theme.fg, RgbColor::Rgb(0xec, 0xef, 0xf4));
        assert_eq!(theme.accent, RgbColor::Rgb(0x82, 0xaa, 0xff));
        assert_eq!(theme.success, RgbColor::Rgb(0xc3, 0xe8, 0x8d));
        assert_eq!(theme.warning, RgbColor::Rgb(0xff, 0xcb, 0x6b));
        assert_eq!(theme.error, RgbColor::Rgb(0xff, 0x53, 0x70));
        // Surface should be subtly separated from identical color0/bg
        assert_ne!(theme.surface, theme.bg);
    }

    #[test]
    fn parses_matugen_gtk_css_with_aliases_and_vars() {
        let mut sheet = CssSheet::new(None);
        sheet.parse_str(
            r#"
            /* matugen gtk output */
            @define-color background #111318;
            @define-color on_background #e2e2e9;
            @define-color primary #aac7ff;
            @define-color surface_container @background;
            :root {
                --error: rgb(255, 180, 171);
                --outline-variant: #44474e;
            }
            "#,
            None,
            0,
        );
        assert!(sheet.has_material_tokens());
        assert_eq!(sheet.lookup(&["background"]), Some((0x11, 0x13, 0x18)));
        assert_eq!(
            sheet.lookup(&["surface_container"]),
            Some((0x11, 0x13, 0x18))
        );
        assert_eq!(sheet.lookup(&["error"]), Some((255, 180, 171)));
        assert_eq!(sheet.lookup(&["outline_variant"]), Some((0x44, 0x47, 0x4e)));
    }

    #[test]
    fn parses_osc_10_11_4_with_bel_and_st_and_da1_detection() {
        let raw = "\x1b]10;rgb:eeee/f1f1/f5f5\x07\x1b]11;rgb:1414/1616/1e1e\x1b\\\x1b]4;4;rgb:7a7a/a2a2/f7f7\x1b\\\x1b]4;1;#f7768e\x07\x1b[?62;22c";
        assert!(contains_da1_response(raw.as_bytes()));
        let pal = parse_osc_responses(raw);
        assert_eq!(pal.fg, Some((0xee, 0xf1, 0xf5)));
        assert_eq!(pal.bg, Some((0x14, 0x16, 0x1e)));
        assert_eq!(pal.ansi[4], Some((0x7a, 0xa2, 0xf7)));
        assert_eq!(pal.ansi[1], Some((0xf7, 0x76, 0x8e)));
        assert!(pal.is_usable());

        let theme = build_from_terminal_palette(&pal);
        assert_eq!(theme.bg, RgbColor::Rgb(0x14, 0x16, 0x1e));
        assert_eq!(theme.fg, RgbColor::Rgb(0xee, 0xf1, 0xf5));
        assert_eq!(theme.accent, RgbColor::Rgb(0x7a, 0xa2, 0xf7));
        assert_eq!(theme.error, RgbColor::Rgb(0xf7, 0x76, 0x8e));
    }

    #[test]
    fn freshest_dynamic_file_wins_and_falls_back_to_osc_then_ansi() {
        let root = std::env::temp_dir().join(format!(
            "sonata-system-theme-test-{}-{}",
            std::process::id(),
            SystemTime::now()
                .duration_since(SystemTime::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        let cfg = root.join("config");
        let cache = root.join("cache");
        fs::create_dir_all(cfg.join("matugen")).unwrap();
        fs::create_dir_all(cache.join("wal")).unwrap();
        let env = SystemEnv {
            config_dir: Some(cfg.clone()),
            cache_dir: Some(cache.clone()),
            home_dir: Some(root.clone()),
        };

        // Empty env with no OSC -> AnsiFallback
        let res = resolve_in_env(&env, None);
        assert_eq!(res.source, SystemThemeSource::AnsiFallback);
        assert_eq!(res.theme.bg, RgbColor::Reset);

        // Empty env with OSC -> TerminalOsc
        let osc = TerminalPalette {
            bg: Some((0x11, 0x22, 0x33)),
            fg: Some((0xee, 0xee, 0xff)),
            ansi: [None; 16],
        };
        let res = resolve_in_env(&env, Some(&osc));
        assert_eq!(res.source, SystemThemeSource::TerminalOsc);
        assert_eq!(res.theme.bg, RgbColor::Rgb(0x11, 0x22, 0x33));

        // Write pywal then newer matugen -> matugen wins
        fs::write(
            cache.join("wal/colors.json"),
            r##"{"special":{"background":"#010203","foreground":"#fefefe"},"colors":{"color4":"#3366ff"}}"##,
        )
        .unwrap();
        std::thread::sleep(std::time::Duration::from_millis(20));
        fs::write(
            cfg.join("matugen/colors.json"),
            r##"{"colors":{"dark":{"background":"#101018","on_background":"#f0f0f8","primary":"#ff88cc"}}}"##,
        )
        .unwrap();
        let res = resolve_in_env(&env, Some(&osc));
        assert_eq!(res.source, SystemThemeSource::Matugen);
        assert_eq!(res.theme.accent, RgbColor::Rgb(0xff, 0x88, 0xcc));

        // Explicit custom override always wins regardless of mtime
        fs::create_dir_all(cfg.join("sonata")).unwrap();
        fs::write(
            cfg.join("sonata/system-theme.json"),
            r##"{"colors":{"dark":{"background":"#050505","on_background":"#ffffff","primary":"#00ffaa"}}}"##,
        )
        .unwrap();
        let res = resolve_in_env(&env, Some(&osc));
        assert_eq!(res.source, SystemThemeSource::CustomJson);
        assert_eq!(res.theme.accent, RgbColor::Rgb(0x00, 0xff, 0xaa));

        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn scale_hex_component_handles_1_2_3_4_digits() {
        assert_eq!(scale_hex_component("f"), Some(255));
        assert_eq!(scale_hex_component("0"), Some(0));
        assert_eq!(scale_hex_component("80"), Some(128));
        assert_eq!(scale_hex_component("ffff"), Some(255));
        assert_eq!(scale_hex_component("7a7a"), Some(0x7a));
        assert_eq!(scale_hex_component("xyz"), None);
    }
}
