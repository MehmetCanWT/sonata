//! Automatic system / GTK theme detection and CSS color extraction.
//!
//! Reads the user's active GTK4/GTK3 configuration, named GTK themes (with
//! `@media (prefers-color-scheme: ...)` and `@import` resolution), standalone
//! `colors.css`, KDE `kdeglobals`, or XDG Desktop Portal `accent-color` without
//! hardcoding any specific shell or wallpaper tool.

use std::collections::{HashMap, HashSet};
use std::fs;
use std::path::{Path, PathBuf};

use sha2::{Digest, Sha256};
use ui::{Theme, ThemeKind, ThemeOverrides};

#[cfg(any(target_os = "linux", target_os = "freebsd"))]
use std::process::Command;

#[cfg(any(target_os = "linux", target_os = "freebsd"))]
use material_colors::color::Rgb;
#[cfg(any(target_os = "linux", target_os = "freebsd"))]
use material_colors::hct::Hct;
#[cfg(any(target_os = "linux", target_os = "freebsd"))]
use material_colors::scheme::variant::SchemeFidelity;

const MAX_IMPORT_DEPTH: usize = 8;
const MAX_ALIAS_DEPTH: usize = 16;
const MAX_CSS_BYTES: u64 = 2 * 1024 * 1024;
const READABLE_CONTRAST: f32 = 4.5;
const MIN_ACCENT_FG_CONTRAST: f32 = 3.5;

/// A resolved snapshot of the desktop's active theme palette.
#[derive(Clone, Debug, PartialEq)]
pub struct SystemThemeSnapshot {
    pub overrides: ThemeOverrides,
    pub is_light: bool,
    pub source_label: String,
    pub fingerprint: String,
    pub watched_files: Vec<PathBuf>,
}

impl SystemThemeSnapshot {
    /// Returns the palette overrides with optional OLED pure-black backgrounds applied on dark
    /// themes. Light themes stay untouched.
    pub fn overrides_with_options(&self, pure_black: bool) -> ThemeOverrides {
        let mut overrides = self.overrides.clone();
        if pure_black && !self.is_light {
            overrides.background = Some("#000000".into());
            overrides.sidebar = Some("#000000".into());
        }
        overrides
    }

    /// Builds a preview `Theme` from this snapshot for miniature cards and live swatch dots.
    pub fn palette(&self, pure_black: bool) -> Theme {
        let kind = if self.is_light {
            ThemeKind::Light
        } else {
            ThemeKind::Dark
        };
        Theme::for_kind(kind).with_overrides(&self.overrides_with_options(pure_black))
    }
}

/// Fast, subprocess-free system theme detection suitable for app startup.
pub fn detect(prefer_dark: Option<bool>) -> Option<SystemThemeSnapshot> {
    #[cfg(any(target_os = "linux", target_os = "freebsd"))]
    {
        detect_with_hints(prefer_dark, None, None, false)
    }
    #[cfg(not(any(target_os = "linux", target_os = "freebsd")))]
    {
        let _ = prefer_dark;
        None
    }
}

/// Full system theme detection accepting optional XDG Desktop Portal hints and an optional
/// `gsettings` CLI fallback.
pub fn detect_with_hints(
    prefer_dark: Option<bool>,
    portal_gtk_theme: Option<&str>,
    portal_accent: Option<(f64, f64, f64)>,
    allow_gsettings: bool,
) -> Option<SystemThemeSnapshot> {
    #[cfg(any(target_os = "linux", target_os = "freebsd"))]
    {
        let config_dir = dirs::config_dir()?;
        let home_dir = dirs::home_dir();
        let data_dirs = xdg_data_dirs(home_dir.as_deref());
        let gtk_theme_env = std::env::var("GTK_THEME").ok().filter(|v| !v.trim().is_empty());
        let (gsettings_theme, gsettings_prefer_dark) = if allow_gsettings {
            read_gsettings_hints()
        } else {
            (None, None)
        };
        let env = DetectEnv {
            config_dir,
            data_dirs,
            home_dir,
            gtk_theme_env,
            prefer_dark,
            portal_gtk_theme,
            portal_accent,
            gsettings_theme,
            gsettings_prefer_dark,
        };
        detect_in_env(&env)
    }
    #[cfg(not(any(target_os = "linux", target_os = "freebsd")))]
    {
        let _ = (prefer_dark, portal_gtk_theme, portal_accent, allow_gsettings);
        None
    }
}

/// Directories to watch (non-recursively) for live system theme updates.
pub fn watch_targets(current: Option<&SystemThemeSnapshot>) -> Vec<PathBuf> {
    let mut dirs = Vec::new();
    let mut push_unique = |path: PathBuf| {
        if path.is_dir() && !dirs.contains(&path) {
            dirs.push(path);
        }
    };

    if let Some(config_dir) = dirs::config_dir() {
        push_unique(config_dir.join("gtk-4.0"));
        push_unique(config_dir.join("gtk-3.0"));
        push_unique(config_dir);
    }
    if let Some(snapshot) = current {
        for file in &snapshot.watched_files {
            if let Some(parent) = file.parent() {
                push_unique(parent.to_path_buf());
            }
            if let Ok(canonical) = fs::canonicalize(file)
                && let Some(parent) = canonical.parent()
            {
                push_unique(parent.to_path_buf());
            }
        }
    }
    dirs
}

#[cfg(any(target_os = "linux", target_os = "freebsd"))]
fn xdg_data_dirs(home_dir: Option<&Path>) -> Vec<PathBuf> {
    let mut dirs = Vec::new();
    if let Some(data_home) = std::env::var_os("XDG_DATA_HOME").filter(|v| !v.is_empty()) {
        dirs.push(PathBuf::from(data_home));
    } else if let Some(home) = home_dir {
        dirs.push(home.join(".local/share"));
    }
    let system_dirs = std::env::var("XDG_DATA_DIRS")
        .ok()
        .filter(|v| !v.trim().is_empty())
        .unwrap_or_else(|| "/usr/local/share:/usr/share".to_owned());
    for entry in system_dirs.split(':').filter(|entry| !entry.is_empty()) {
        dirs.push(PathBuf::from(entry));
    }
    dirs
}

#[cfg(any(target_os = "linux", target_os = "freebsd"))]
fn read_gsettings_hints() -> (Option<String>, Option<bool>) {
    let gtk_theme = Command::new("gsettings")
        .args(["get", "org.gnome.desktop.interface", "gtk-theme"])
        .output()
        .ok()
        .filter(|out| out.status.success())
        .map(|out| {
            String::from_utf8_lossy(&out.stdout)
                .trim()
                .trim_matches('\'')
                .trim_matches('"')
                .to_owned()
        })
        .filter(|s| !s.is_empty());

    let prefer_dark = Command::new("gsettings")
        .args(["get", "org.gnome.desktop.interface", "color-scheme"])
        .output()
        .ok()
        .filter(|out| out.status.success())
        .and_then(|out| {
            let raw = String::from_utf8_lossy(&out.stdout);
            let value = raw.trim().trim_matches('\'').trim_matches('"');
            match value {
                "prefer-dark" => Some(true),
                "prefer-light" => Some(false),
                _ => None,
            }
        });

    (gtk_theme, prefer_dark)
}

#[cfg(any(target_os = "linux", target_os = "freebsd", test))]
struct DetectEnv<'a> {
    config_dir: PathBuf,
    data_dirs: Vec<PathBuf>,
    home_dir: Option<PathBuf>,
    gtk_theme_env: Option<String>,
    prefer_dark: Option<bool>,
    portal_gtk_theme: Option<&'a str>,
    portal_accent: Option<(f64, f64, f64)>,
    gsettings_theme: Option<String>,
    gsettings_prefer_dark: Option<bool>,
}

#[cfg(any(target_os = "linux", target_os = "freebsd", test))]
fn detect_in_env(env: &DetectEnv<'_>) -> Option<SystemThemeSnapshot> {
    let gtk4_dir = env.config_dir.join("gtk-4.0");
    let gtk3_dir = env.config_dir.join("gtk-3.0");
    let gtk4_ini = read_gtk_settings_ini(&gtk4_dir.join("settings.ini"));
    let gtk3_ini = read_gtk_settings_ini(&gtk3_dir.join("settings.ini"));

    let prefer_dark = env
        .prefer_dark
        .or(env.gsettings_prefer_dark)
        .or_else(|| {
            env.gtk_theme_env
                .as_deref()
                .and_then(theme_variant_prefer_dark)
        })
        .or(gtk4_ini.prefer_dark)
        .or(gtk3_ini.prefer_dark)
        .unwrap_or(true);

    // 1. User GTK4 dynamic CSS override (`gtk.css` and its `@import` chain only).
    if let Some(snapshot) = try_user_css_dir(
        &gtk4_dir,
        prefer_dark,
        "GTK4 · Dynamic",
        env.home_dir.as_deref(),
    ) {
        return Some(snapshot);
    }

    // 2. User GTK3 dynamic CSS override.
    if let Some(snapshot) = try_user_css_dir(
        &gtk3_dir,
        prefer_dark,
        "GTK3 · Dynamic",
        env.home_dir.as_deref(),
    ) {
        return Some(snapshot);
    }

    // 3. Active named GTK theme (Hyprland GTK, nwg-look, gsettings, GNOME, XFCE, Sway, etc.).
    let env_theme = env.gtk_theme_env.as_deref().map(str::trim).filter(|s| !s.is_empty());
    let (named_theme, named_prefer_dark) = if let Some(raw) = env_theme {
        let (name, variant_dark) = split_gtk_theme_env(raw);
        (Some(name.to_owned()), variant_dark.unwrap_or(prefer_dark))
    } else {
        let name = gtk4_ini
            .theme_name
            .as_deref()
            .or(gtk3_ini.theme_name.as_deref())
            .or(env.portal_gtk_theme)
            .or(env.gsettings_theme.as_deref())
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_owned);
        (name, prefer_dark)
    };

    if let Some(theme_name) = named_theme
        && let Some(snapshot) = try_named_gtk_theme(env, &theme_name, named_prefer_dark)
    {
        return Some(snapshot);
    }

    // 4. Standalone user `colors.css` fallback (only when gtk.css did not provide a theme).
    for (dir, label) in [
        (&gtk4_dir, "GTK4 · colors.css"),
        (&gtk3_dir, "GTK3 · colors.css"),
    ] {
        let colors_path = dir.join("colors.css");
        if colors_path.is_file()
            && let Some(snapshot) =
                try_css_file(&colors_path, None, prefer_dark, label, env.home_dir.as_deref())
        {
            return Some(snapshot);
        }
    }

    // 5. KDE Plasma `kdeglobals` fallback.
    let kdeglobals = env.config_dir.join("kdeglobals");
    if kdeglobals.is_file()
        && let Some(snapshot) = try_kdeglobals(&kdeglobals)
    {
        return Some(snapshot);
    }

    // 6. XDG Desktop Portal `accent-color` fallback.
    if let Some((r, g, b)) = env.portal_accent {
        return snapshot_from_portal_accent(r, g, b, prefer_dark);
    }

    None
}

#[cfg(any(target_os = "linux", target_os = "freebsd", test))]
fn try_user_css_dir(
    dir: &Path,
    prefer_dark: bool,
    source_label: &str,
    home_dir: Option<&Path>,
) -> Option<SystemThemeSnapshot> {
    let gtk_css = dir.join("gtk.css");
    if !gtk_css.is_file() {
        return None;
    }
    let dark_overlay = if prefer_dark {
        let candidate = dir.join("gtk-dark.css");
        candidate.is_file().then_some(candidate)
    } else {
        None
    };
    try_css_file(
        &gtk_css,
        dark_overlay.as_deref(),
        prefer_dark,
        source_label,
        home_dir,
    )
}

#[cfg(any(target_os = "linux", target_os = "freebsd", test))]
fn try_named_gtk_theme(
    env: &DetectEnv<'_>,
    theme_name: &str,
    prefer_dark: bool,
) -> Option<SystemThemeSnapshot> {
    let mut roots = Vec::new();
    for data_dir in &env.data_dirs {
        roots.push(data_dir.join("themes").join(theme_name));
    }
    if let Some(home) = &env.home_dir {
        let dot_themes = home.join(".themes").join(theme_name);
        if let Some(pos) = roots.iter().position(|p| p.starts_with(home)) {
            roots.insert(pos + 1, dot_themes);
        } else {
            roots.insert(0, dot_themes);
        }
    }

    for root in roots {
        if !root.is_dir() {
            continue;
        }
        for (subdir, version) in [("gtk-4.0", "GTK4"), ("gtk-3.0", "GTK3")] {
            let version_dir = root.join(subdir);
            if !version_dir.is_dir() {
                continue;
            }
            let dark_css = version_dir.join("gtk-dark.css");
            let regular_css = version_dir.join("gtk.css");
            let entry = if prefer_dark && dark_css.is_file() {
                dark_css
            } else if regular_css.is_file() {
                regular_css
            } else {
                continue;
            };
            let label = format!("{version} · {theme_name}");
            if let Some(snapshot) =
                try_css_file(&entry, None, prefer_dark, &label, env.home_dir.as_deref())
            {
                return Some(snapshot);
            }
        }
    }
    None
}

#[cfg(any(target_os = "linux", target_os = "freebsd", test))]
fn try_css_file(
    entry: &Path,
    overlay: Option<&Path>,
    prefer_dark: bool,
    source_label: &str,
    home_dir: Option<&Path>,
) -> Option<SystemThemeSnapshot> {
    let mut sheet = CssSheet::new(prefer_dark, home_dir);
    sheet.parse_file(entry, 0);
    if let Some(extra) = overlay {
        sheet.parse_file(extra, 0);
    }
    build_snapshot_from_sheet(&sheet, source_label)
}

#[cfg(any(target_os = "linux", target_os = "freebsd", test))]
#[derive(Default)]
struct GtkSettingsIni {
    theme_name: Option<String>,
    prefer_dark: Option<bool>,
}

#[cfg(any(target_os = "linux", target_os = "freebsd", test))]
fn read_gtk_settings_ini(path: &Path) -> GtkSettingsIni {
    let Ok(text) = fs::read_to_string(path) else {
        return GtkSettingsIni::default();
    };
    let mut out = GtkSettingsIni::default();
    let mut in_settings = false;
    for raw in text.lines() {
        let line = raw.trim();
        if line.is_empty() || line.starts_with('#') || line.starts_with(';') {
            continue;
        }
        if let Some(section) = line.strip_prefix('[').and_then(|s| s.strip_suffix(']')) {
            in_settings = section.trim().eq_ignore_ascii_case("Settings");
            continue;
        }
        if !in_settings {
            continue;
        }
        let Some((key, value)) = line.split_once('=') else {
            continue;
        };
        let key = key.trim();
        let value = value.trim().trim_matches('"').trim_matches('\'');
        if key == "gtk-theme-name" && !value.is_empty() {
            out.theme_name = Some(value.to_owned());
        } else if key == "gtk-application-prefer-dark-theme" {
            out.prefer_dark = match value.to_ascii_lowercase().as_str() {
                "true" | "1" | "yes" => Some(true),
                "false" | "0" | "no" => Some(false),
                _ => None,
            };
        }
    }
    out
}

#[cfg(any(target_os = "linux", target_os = "freebsd", test))]
fn split_gtk_theme_env(raw: &str) -> (&str, Option<bool>) {
    if let Some((name, variant)) = raw.rsplit_once(':') {
        let lower = variant.trim().to_ascii_lowercase();
        let mode = match lower.as_str() {
            "dark" => Some(true),
            "light" => Some(false),
            _ => None,
        };
        if mode.is_some() && !name.trim().is_empty() {
            return (name.trim(), mode);
        }
    }
    (raw, theme_variant_prefer_dark(raw))
}

#[cfg(any(target_os = "linux", target_os = "freebsd", test))]
fn theme_variant_prefer_dark(raw: &str) -> Option<bool> {
    let lower = raw.trim().to_ascii_lowercase();
    if lower.ends_with(":dark") || lower.ends_with("-dark") {
        Some(true)
    } else if lower.ends_with(":light") || lower.ends_with("-light") {
        Some(false)
    } else {
        None
    }
}

#[derive(Clone, Copy, Debug, PartialEq)]
struct RgbaColor {
    r: f32,
    g: f32,
    b: f32,
    a: f32,
}

impl RgbaColor {
    const fn new(r: f32, g: f32, b: f32, a: f32) -> Self {
        Self { r, g, b, a }
    }

    const fn from_u8(r: u8, g: u8, b: u8, a: u8) -> Self {
        Self {
            r: r as f32 / 255.,
            g: g as f32 / 255.,
            b: b as f32 / 255.,
            a: a as f32 / 255.,
        }
    }

    fn clamped(self) -> Self {
        Self {
            r: self.r.clamp(0., 1.),
            g: self.g.clamp(0., 1.),
            b: self.b.clamp(0., 1.),
            a: self.a.clamp(0., 1.),
        }
    }

    fn with_alpha_u8(self, alpha: u8) -> Self {
        Self {
            a: alpha as f32 / 255.,
            ..self
        }
    }

    fn opaque(self) -> Self {
        Self { a: 1., ..self }
    }

    fn over(self, backdrop: Self) -> Self {
        let a = self.a.clamp(0., 1.);
        if a >= 0.999 {
            return self.opaque();
        }
        let inv = 1. - a;
        Self {
            r: self.r * a + backdrop.r * inv,
            g: self.g * a + backdrop.g * inv,
            b: self.b * a + backdrop.b * inv,
            a: 1.,
        }
    }

    fn mix(self, other: Self, t: f32) -> Self {
        let t = t.clamp(0., 1.);
        let inv = 1. - t;
        Self {
            r: self.r * inv + other.r * t,
            g: self.g * inv + other.g * t,
            b: self.b * inv + other.b * t,
            a: self.a * inv + other.a * t,
        }
    }

    fn shade(self, factor: f32) -> Self {
        let (h, s, l) = self.to_hsl();
        Self::from_hsl(h, s, (l * factor).clamp(0., 1.), self.a)
    }

    fn relative_luminance(self) -> f32 {
        let linear = |c: f32| {
            let c = c.clamp(0., 1.);
            if c <= 0.04045 {
                c / 12.92
            } else {
                ((c + 0.055) / 1.055).powf(2.4)
            }
        };
        0.2126 * linear(self.r) + 0.7152 * linear(self.g) + 0.0722 * linear(self.b)
    }

    fn contrast(self, other: Self) -> f32 {
        let l1 = self.relative_luminance();
        let l2 = other.relative_luminance();
        (l1.max(l2) + 0.05) / (l1.min(l2) + 0.05)
    }

    fn to_hsl(self) -> (f32, f32, f32) {
        let max = self.r.max(self.g).max(self.b);
        let min = self.r.min(self.g).min(self.b);
        let delta = max - min;
        let l = (max + min) * 0.5;
        if delta <= 1e-6 {
            return (0., 0., l);
        }
        let s = if l > 0.5 {
            delta / (2. - max - min)
        } else {
            delta / (max + min)
        };
        let mut h = if (max - self.r).abs() <= 1e-6 {
            (self.g - self.b) / delta + if self.g < self.b { 6. } else { 0. }
        } else if (max - self.g).abs() <= 1e-6 {
            (self.b - self.r) / delta + 2.
        } else {
            (self.r - self.g) / delta + 4.
        };
        h /= 6.;
        (h, s, l)
    }

    fn from_hsl(h: f32, s: f32, l: f32, a: f32) -> Self {
        let h = h.rem_euclid(1.);
        let s = s.clamp(0., 1.);
        let l = l.clamp(0., 1.);
        if s <= 1e-6 {
            return Self::new(l, l, l, a);
        }
        let q = if l < 0.5 {
            l * (1. + s)
        } else {
            l + s - l * s
        };
        let p = 2. * l - q;
        let hue_to_rgb = |mut t: f32| {
            t = t.rem_euclid(1.);
            if t < 1. / 6. {
                p + (q - p) * 6. * t
            } else if t < 0.5 {
                q
            } else if t < 2. / 3. {
                p + (q - p) * (2. / 3. - t) * 6.
            } else {
                p
            }
        };
        Self::new(
            hue_to_rgb(h + 1. / 3.),
            hue_to_rgb(h),
            hue_to_rgb(h - 1. / 3.),
            a,
        )
    }

    fn to_hex_rgb(self) -> String {
        let c = self.clamped();
        format!(
            "#{:02x}{:02x}{:02x}",
            (c.r * 255.).round() as u8,
            (c.g * 255.).round() as u8,
            (c.b * 255.).round() as u8,
        )
    }

    fn to_hex_rgba(self) -> String {
        let c = self.clamped();
        format!(
            "#{:02x}{:02x}{:02x}{:02x}",
            (c.r * 255.).round() as u8,
            (c.g * 255.).round() as u8,
            (c.b * 255.).round() as u8,
            (c.a * 255.).round() as u8,
        )
    }
}

struct CssSheet<'a> {
    prefer_dark: bool,
    home_dir: Option<&'a Path>,
    define_colors: HashMap<String, (usize, String)>,
    css_vars: HashMap<String, (usize, String)>,
    seq: usize,
    visited: HashSet<PathBuf>,
    watched_files: Vec<PathBuf>,
}

impl<'a> CssSheet<'a> {
    fn new(prefer_dark: bool, home_dir: Option<&'a Path>) -> Self {
        Self {
            prefer_dark,
            home_dir,
            define_colors: HashMap::new(),
            css_vars: HashMap::new(),
            seq: 0,
            visited: HashSet::new(),
            watched_files: Vec::new(),
        }
    }

    fn parse_file(&mut self, path: &Path, depth: usize) {
        if depth > MAX_IMPORT_DEPTH {
            return;
        }
        let canonical = fs::canonicalize(path).unwrap_or_else(|_| path.to_path_buf());
        if !self.visited.insert(canonical) {
            return;
        }
        let Ok(metadata) = fs::metadata(path) else {
            return;
        };
        if !metadata.is_file() || metadata.len() > MAX_CSS_BYTES {
            return;
        }
        let Ok(content) = fs::read_to_string(path) else {
            return;
        };
        let path_buf = path.to_path_buf();
        if !self.watched_files.contains(&path_buf) {
            self.watched_files.push(path_buf);
        }
        let stripped = strip_css_comments(&content);
        let base_dir = path.parent();
        self.scan_block(&stripped, base_dir, depth);
    }

    fn scan_block(&mut self, css: &str, base_dir: Option<&Path>, depth: usize) {
        let bytes = css.as_bytes();
        let len = bytes.len();
        let mut i = 0;

        while i < len {
            while i < len && bytes[i].is_ascii_whitespace() {
                i += 1;
            }
            if i >= len {
                break;
            }

            if bytes[i] == b';' {
                i += 1;
                continue;
            }

            if bytes[i] == b'@' {
                let start = i;
                if let Some((stmt_end, is_block)) = find_statement_or_block_end(css, i) {
                    if is_block {
                        let open = find_char_outside_quotes(css, start, b'{').unwrap_or(stmt_end);
                        let prelude = css[start..open].trim();
                        let body = &css[open + 1..stmt_end];
                        let lower = prelude.to_ascii_lowercase();
                        if lower.starts_with("@media") && media_matches(&lower, self.prefer_dark) {
                            self.scan_block(body, base_dir, depth);
                        }
                    } else {
                        let statement = css[start..stmt_end].trim();
                        self.handle_at_statement(statement, base_dir, depth);
                    }
                    i = stmt_end + 1;
                    continue;
                }
                break;
            }

            // Regular rule block (only `:root { ... }` matters for custom properties).
            let Some((stmt_end, is_block)) = find_statement_or_block_end(css, i) else {
                break;
            };
            if is_block {
                let open = find_char_outside_quotes(css, i, b'{').unwrap_or(stmt_end);
                let selector = css[i..open].trim();
                let body = &css[open + 1..stmt_end];
                if selector
                    .split(',')
                    .any(|part| part.trim().eq_ignore_ascii_case(":root"))
                {
                    self.parse_root_vars(body);
                }
            }
            i = stmt_end + 1;
        }
    }

    fn handle_at_statement(&mut self, statement: &str, base_dir: Option<&Path>, depth: usize) {
        if let Some(rest) = strip_prefix_ascii_case(statement, "@import") {
            if let Some(target) = parse_import_path(rest.trim())
                && let Some(resolved) = resolve_import_path(&target, base_dir, self.home_dir)
            {
                self.parse_file(&resolved, depth + 1);
            }
            return;
        }
        if let Some(rest) = strip_prefix_ascii_case(statement, "@define-color") {
            let trimmed = rest.trim();
            if let Some(split) = trimmed.find(char::is_whitespace) {
                let name = trimmed[..split].trim();
                let expr = trimmed[split..].trim();
                if !name.is_empty() && !expr.is_empty() {
                    self.seq += 1;
                    self.define_colors
                        .insert(name.to_owned(), (self.seq, expr.to_owned()));
                }
            }
        }
    }

    fn parse_root_vars(&mut self, body: &str) {
        for decl in split_top_level(body, ';') {
            let decl = decl.trim();
            if !decl.starts_with("--") {
                continue;
            }
            let Some((name, value)) = decl.split_once(':') else {
                continue;
            };
            let name = name.trim();
            let value = value.trim();
            if !name.is_empty() && !value.is_empty() {
                self.seq += 1;
                self.css_vars
                    .insert(name.to_owned(), (self.seq, value.to_owned()));
            }
        }
    }

    fn lookup_define(&self, name: &str) -> Option<RgbaColor> {
        self.resolve_define_inner(name, 0)
    }

    fn lookup_var(&self, name: &str) -> Option<RgbaColor> {
        self.resolve_var_inner(name, 0)
    }

    fn resolve_define_inner(&self, name: &str, depth: usize) -> Option<RgbaColor> {
        if depth > MAX_ALIAS_DEPTH {
            return None;
        }
        if let Some((_, expr)) = self.define_colors.get(name)
            && let Some(color) = self.eval_expr(expr, depth + 1)
        {
            return Some(color);
        }
        let css_name = format!("--{}", name.replace('_', "-"));
        let (_, expr) = self.css_vars.get(&css_name)?;
        self.eval_expr(expr, depth + 1)
    }

    fn resolve_var_inner(&self, name: &str, depth: usize) -> Option<RgbaColor> {
        if depth > MAX_ALIAS_DEPTH {
            return None;
        }
        let normalized = if name.starts_with("--") {
            name.to_owned()
        } else {
            format!("--{name}")
        };
        if let Some((_, expr)) = self.css_vars.get(&normalized)
            && let Some(color) = self.eval_expr(expr, depth + 1)
        {
            return Some(color);
        }
        let define_name = normalized
            .trim_start_matches("--")
            .replace('-', "_");
        let (_, expr) = self.define_colors.get(&define_name)?;
        self.eval_expr(expr, depth + 1)
    }

    fn lookup_any(&self, define_keys: &[&str], var_keys: &[&str]) -> Option<RgbaColor> {
        for key in define_keys {
            if let Some(color) = self.lookup_define(key) {
                return Some(color);
            }
        }
        for key in var_keys {
            if let Some(color) = self.lookup_var(key) {
                return Some(color);
            }
        }
        None
    }

    fn eval_expr(&self, raw: &str, depth: usize) -> Option<RgbaColor> {
        if depth > MAX_ALIAS_DEPTH {
            return None;
        }
        let expr = raw.trim().trim_end_matches("!important").trim();
        if expr.is_empty() {
            return None;
        }

        if let Some(hex) = parse_hex_color(expr) {
            return Some(hex);
        }

        if let Some(name) = expr.strip_prefix('@') {
            return self.resolve_define_inner(name.trim(), depth + 1);
        }

        if let Some((func, args)) = split_function_call(expr) {
            let func_lower = func.to_ascii_lowercase();
            match func_lower.as_str() {
                "var" => {
                    let parts = split_top_level(args, ',');
                    let var_name = parts.first()?.trim();
                    if let Some(color) = self.resolve_var_inner(var_name, depth + 1) {
                        return Some(color);
                    }
                    if let Some(fallback) = parts.get(1) {
                        return self.eval_expr(fallback, depth + 1);
                    }
                    return None;
                }
                "rgb" | "rgba" => return parse_rgb_function(args),
                "hsl" | "hsla" => return parse_hsl_function(args),
                "alpha" => {
                    let parts = split_top_level(args, ',');
                    if parts.len() != 2 {
                        return None;
                    }
                    let base = self.eval_expr(parts[0], depth + 1)?;
                    let factor = parse_number_or_fraction(parts[1])?;
                    return Some(RgbaColor::new(
                        base.r,
                        base.g,
                        base.b,
                        (base.a * factor).clamp(0., 1.),
                    ));
                }
                "shade" => {
                    let parts = split_top_level(args, ',');
                    if parts.len() != 2 {
                        return None;
                    }
                    let base = self.eval_expr(parts[0], depth + 1)?;
                    let factor = parse_number(parts[1])?;
                    return Some(base.shade(factor));
                }
                "lighter" => {
                    let base = self.eval_expr(args, depth + 1)?;
                    return Some(base.shade(1.3));
                }
                "darker" => {
                    let base = self.eval_expr(args, depth + 1)?;
                    return Some(base.shade(0.7));
                }
                "mix" => {
                    let parts = split_top_level(args, ',');
                    if parts.len() != 3 {
                        return None;
                    }
                    let c1 = self.eval_expr(parts[0], depth + 1)?;
                    let c2 = self.eval_expr(parts[1], depth + 1)?;
                    let factor = parse_number_or_fraction(parts[2])?;
                    return Some(c1.mix(c2, factor));
                }
                "color-mix" => return self.eval_color_mix(args, depth + 1),
                "oklab" => return self.eval_oklab(args, depth + 1),
                _ => return None,
            }
        }

        parse_named_color(expr)
    }

    fn eval_color_mix(&self, args: &str, depth: usize) -> Option<RgbaColor> {
        let parts = split_top_level(args, ',');
        if parts.len() < 3 {
            return None;
        }
        if parts[1].to_ascii_lowercase().contains("currentcolor")
            || parts[2].to_ascii_lowercase().contains("currentcolor")
        {
            return None;
        }
        let (c1_str, p1) = split_color_and_percent(parts[1].trim());
        let (c2_str, p2) = split_color_and_percent(parts[2].trim());
        let c1 = self.eval_expr(c1_str, depth + 1)?;
        let c2 = self.eval_expr(c2_str, depth + 1)?;
        let (w1, w2) = match (p1, p2) {
            (Some(a), Some(b)) => (a, b),
            (Some(a), None) => (a, (1. - a).max(0.)),
            (None, Some(b)) => ((1. - b).max(0.), b),
            (None, None) => (0.5, 0.5),
        };
        let total = w1 + w2;
        if total <= 1e-6 {
            return None;
        }
        Some(c1.mix(c2, w2 / total))
    }

    fn eval_oklab(&self, args: &str, depth: usize) -> Option<RgbaColor> {
        let trimmed = args.trim();
        let rest = strip_prefix_ascii_case(trimmed, "from")?;
        let rest = rest.trim();
        let source_end = rest.find(char::is_whitespace)?;
        let source_expr = &rest[..source_end];
        let components = rest[source_end..].trim();
        let base = self.eval_expr(source_expr, depth + 1)?;
        let (mut l, a, b) = srgb_to_oklab(base);
        let lower = components.to_ascii_lowercase();
        if let Some(val) = parse_oklab_clamp(&lower, "min(l,") {
            l = l.min(val);
        } else if let Some(val) = parse_oklab_clamp(&lower, "max(l,") {
            l = l.max(val);
        }
        Some(oklab_to_srgb(l.clamp(0., 1.), a, b, base.a))
    }
}

fn parse_oklab_clamp(components: &str, prefix: &str) -> Option<f32> {
    let start = components.find(prefix)? + prefix.len();
    let end = components[start..].find(')')? + start;
    parse_number(components[start..end].trim())
}

fn srgb_to_linear(c: f32) -> f32 {
    let c = c.clamp(0., 1.);
    if c <= 0.04045 {
        c / 12.92
    } else {
        ((c + 0.055) / 1.055).powf(2.4)
    }
}

fn linear_to_srgb(c: f32) -> f32 {
    let c = c.clamp(0., 1.);
    if c <= 0.0031308 {
        c * 12.92
    } else {
        1.055 * c.powf(1. / 2.4) - 0.055
    }
}

fn srgb_to_oklab(color: RgbaColor) -> (f32, f32, f32) {
    let r = srgb_to_linear(color.r);
    let g = srgb_to_linear(color.g);
    let b = srgb_to_linear(color.b);

    let l = 0.41222146 * r + 0.53633255 * g + 0.051445995 * b;
    let m = 0.2119035 * r + 0.6806995 * g + 0.10739696 * b;
    let s = 0.08830246 * r + 0.28171885 * g + 0.6299787 * b;

    let l_ = l.cbrt();
    let m_ = m.cbrt();
    let s_ = s.cbrt();

    (
        0.21045426 * l_ + 0.7936178 * m_ - 0.004072047 * s_,
        1.9779985 * l_ - 2.4285922 * m_ + 0.4505937 * s_,
        0.025904037 * l_ + 0.78277177 * m_ - 0.80867577 * s_,
    )
}

fn oklab_to_srgb(l: f32, a: f32, b: f32, alpha: f32) -> RgbaColor {
    let l_ = l + 0.39633778 * a + 0.21580376 * b;
    let m_ = l - 0.105561346 * a - 0.06385417 * b;
    let s_ = l - 0.08948418 * a - 1.2914855 * b;

    let l3 = l_ * l_ * l_;
    let m3 = m_ * m_ * m_;
    let s3 = s_ * s_ * s_;

    let r = 4.0767417 * l3 - 3.3077116 * m3 + 0.23096994 * s3;
    let g = -1.268438 * l3 + 2.6097574 * m3 - 0.34131938 * s3;
    let bl = -0.0041960863 * l3 - 0.7034186 * m3 + 1.7076147 * s3;

    RgbaColor::new(
        linear_to_srgb(r),
        linear_to_srgb(g),
        linear_to_srgb(bl),
        alpha,
    )
    .clamped()
}

fn build_snapshot_from_sheet(sheet: &CssSheet<'_>, source_label: &str) -> Option<SystemThemeSnapshot> {
    let raw_bg = sheet.lookup_any(
        &[
            "window_bg_color",
            "theme_bg_color",
            "view_bg_color",
            "theme_base_color",
        ],
        &[
            "--window-bg-color",
            "--theme-bg-color",
            "--view-bg-color",
            "--mSurface",
        ],
    )?;

    let raw_fg = sheet.lookup_any(
        &[
            "window_fg_color",
            "theme_fg_color",
            "view_fg_color",
            "theme_text_color",
        ],
        &[
            "--window-fg-color",
            "--theme-fg-color",
            "--view-fg-color",
            "--mOnSurface",
        ],
    );

    let raw_accent = sheet.lookup_any(
        &[
            "accent_bg_color",
            "accent_color",
            "theme_selected_bg_color",
        ],
        &[
            "--accent-bg-color",
            "--accent-color",
            "--theme-selected-bg-color",
            "--mPrimary",
        ],
    );

    // Require background + at least foreground or accent so empty/unrelated CSS never wins.
    if raw_fg.is_none() && raw_accent.is_none() {
        return None;
    }

    let bg_backdrop = if sheet.prefer_dark {
        RgbaColor::from_u8(0x12, 0x12, 0x12, 0xff)
    } else {
        RgbaColor::from_u8(0xfa, 0xfa, 0xfa, 0xff)
    };
    let window_bg = raw_bg.over(bg_backdrop);
    let is_light = window_bg.relative_luminance() >= 0.42;

    let window_fg = raw_fg
        .map(|fg| fg.over(window_bg))
        .unwrap_or_else(|| {
            if is_light {
                RgbaColor::from_u8(0x17, 0x17, 0x17, 0xff)
            } else {
                RgbaColor::from_u8(0xf2, 0xf2, 0xf3, 0xff)
            }
        });

    let sidebar_bg = sheet
        .lookup_any(
            &[
                "sidebar_bg_color",
                "secondary_sidebar_bg_color",
                "headerbar_bg_color",
                "card_bg_color",
            ],
            &[
                "--sidebar-bg-color",
                "--secondary-sidebar-bg-color",
                "--headerbar-bg-color",
                "--card-bg-color",
                "--mSurfaceVariant",
            ],
        )
        .map(|c| c.over(window_bg))
        .unwrap_or_else(|| window_bg.mix(window_fg, 0.04));

    let surface = sheet
        .lookup_any(
            &[
                "card_bg_color",
                "overview_bg_color",
                "headerbar_bg_color",
                "sidebar_bg_color",
            ],
            &[
                "--card-bg-color",
                "--overview-bg-color",
                "--headerbar-bg-color",
                "--sidebar-bg-color",
                "--mSurfaceVariant",
            ],
        )
        .map(|c| c.over(window_bg))
        .unwrap_or_else(|| window_bg.mix(window_fg, 0.07));

    let popover_bg = sheet
        .lookup_any(
            &["popover_bg_color", "dialog_bg_color"],
            &["--popover-bg-color", "--dialog-bg-color"],
        )
        .map(|c| c.over(window_bg))
        .unwrap_or(surface);

    let popover_fg = sheet
        .lookup_any(
            &["popover_fg_color", "dialog_fg_color"],
            &["--popover-fg-color", "--dialog-fg-color"],
        )
        .map(|c| c.over(popover_bg))
        .unwrap_or(window_fg);

    let accent = raw_accent
        .map(|c| c.over(window_bg))
        .unwrap_or_else(|| {
            if is_light {
                RgbaColor::from_u8(0x25, 0x63, 0xeb, 0xff)
            } else {
                RgbaColor::from_u8(0x67, 0x96, 0xe4, 0xff)
            }
        });

    let raw_accent_fg = sheet.lookup_any(
        &["accent_fg_color", "theme_selected_fg_color"],
        &[
            "--accent-fg-color",
            "--theme-selected-fg-color",
            "--mOnPrimary",
        ],
    );
    let accent_fg = ensure_contrast_fg(raw_accent_fg, accent, MIN_ACCENT_FG_CONTRAST);

    let danger = sheet
        .lookup_any(
            &[
                "destructive_bg_color",
                "error_bg_color",
                "error_color",
                "destructive_color",
            ],
            &[
                "--destructive-bg-color",
                "--error-bg-color",
                "--error-color",
                "--destructive-color",
                "--mError",
            ],
        )
        .map(|c| c.over(window_bg))
        .unwrap_or_else(|| {
            if is_light {
                RgbaColor::from_u8(0xdc, 0x26, 0x26, 0xff)
            } else {
                RgbaColor::from_u8(0xe5, 0x48, 0x4d, 0xff)
            }
        });

    let raw_danger_fg = sheet.lookup_any(
        &["destructive_fg_color", "error_fg_color"],
        &["--destructive-fg-color", "--error-fg-color", "--mOnError"],
    );
    let danger_fg = ensure_contrast_fg(raw_danger_fg, danger, MIN_ACCENT_FG_CONTRAST);

    let status_error = sheet
        .lookup_any(
            &["error_color", "error_bg_color", "destructive_bg_color"],
            &["--error-color", "--error-bg-color", "--destructive-bg-color"],
        )
        .map(|c| c.over(window_bg))
        .unwrap_or(danger);

    let status_warning = sheet
        .lookup_any(
            &["warning_color", "warning_bg_color"],
            &["--warning-color", "--warning-bg-color"],
        )
        .map(|c| c.over(window_bg))
        .unwrap_or_else(|| {
            if is_light {
                RgbaColor::from_u8(0xd9, 0x77, 0x06, 0xff)
            } else {
                RgbaColor::from_u8(0xfb, 0xbf, 0x24, 0xff)
            }
        });

    let status_success = sheet
        .lookup_any(
            &["success_color", "success_bg_color"],
            &["--success-color", "--success-bg-color"],
        )
        .map(|c| c.over(window_bg))
        .unwrap_or_else(|| {
            if is_light {
                RgbaColor::from_u8(0x16, 0xa3, 0x4a, 0xff)
            } else {
                RgbaColor::from_u8(0x4a, 0xde, 0x80, 0xff)
            }
        });

    let status_info = sheet
        .lookup_any(
            &["accent_color", "accent_bg_color"],
            &["--accent-color", "--accent-bg-color", "--mSecondary"],
        )
        .map(|c| c.over(window_bg))
        .unwrap_or(accent);

    let raw_muted_fg = sheet.lookup_any(
        &["insensitive_fg_color"],
        &["--mOnSurfaceVariant"],
    );
    let muted_fg = readable_muted(raw_muted_fg, window_bg, sidebar_bg, surface, window_fg);

    let headerbar_bg = sheet
        .lookup_any(&["headerbar_bg_color"], &["--headerbar-bg-color"])
        .map(|c| c.over(window_bg))
        .unwrap_or(surface);

    let raw_border = sheet.lookup_any(
        &["borders", "sidebar_border_color", "headerbar_border_color"],
        &["--mOutline", "--sidebar-border-color", "--headerbar-border-color"],
    );
    let raw_hover = sheet.lookup_any(&[], &["--mHover"]);

    let overrides = build_overrides(SemanticPalette {
        window_bg,
        window_fg,
        sidebar_bg,
        surface,
        popover_bg,
        popover_fg,
        accent,
        accent_fg,
        danger,
        danger_fg,
        status_error,
        status_warning,
        status_success,
        status_info,
        muted_fg,
        headerbar_bg,
        raw_border,
        raw_hover,
        is_light,
    });

    let fingerprint = compute_fingerprint(source_label, is_light, &overrides);
    Some(SystemThemeSnapshot {
        overrides,
        is_light,
        source_label: source_label.to_owned(),
        fingerprint,
        watched_files: sheet.watched_files.clone(),
    })
}

struct SemanticPalette {
    window_bg: RgbaColor,
    window_fg: RgbaColor,
    sidebar_bg: RgbaColor,
    surface: RgbaColor,
    popover_bg: RgbaColor,
    popover_fg: RgbaColor,
    accent: RgbaColor,
    accent_fg: RgbaColor,
    danger: RgbaColor,
    danger_fg: RgbaColor,
    status_error: RgbaColor,
    status_warning: RgbaColor,
    status_success: RgbaColor,
    status_info: RgbaColor,
    muted_fg: RgbaColor,
    headerbar_bg: RgbaColor,
    raw_border: Option<RgbaColor>,
    raw_hover: Option<RgbaColor>,
    is_light: bool,
}

fn build_overrides(p: SemanticPalette) -> ThemeOverrides {
    let muted = if p.surface.contrast(p.window_bg) >= 1.12 {
        p.surface
    } else {
        p.window_bg.mix(p.window_fg, 0.10)
    };

    let border = p
        .raw_border
        .map(|c| c.over(p.window_bg))
        .filter(|c| {
            c.contrast(p.window_bg) >= 1.18
                && c.contrast(p.sidebar_bg) >= 1.18
                && c.contrast(p.window_fg) >= 1.25
        })
        .unwrap_or_else(|| p.window_fg.with_alpha_u8(if p.is_light { 0x26 } else { 0x2e }));

    let sidebar_border = p.sidebar_bg.mix(p.window_fg, 0.10);
    let title_bar_border = p.window_bg.mix(p.window_fg, 0.10);
    let table_row_border = p.window_fg.with_alpha_u8(0x1f);

    let secondary_hover = p
        .raw_hover
        .map(|c| c.over(p.surface).with_alpha_u8(0x88))
        .unwrap_or_else(|| p.surface.mix(p.window_fg, 0.12).with_alpha_u8(0x88));
    let secondary_active = p.surface.mix(p.window_fg, 0.20).with_alpha_u8(0xa6);

    let shift_target = if p.is_light {
        RgbaColor::from_u8(0x00, 0x00, 0x00, 0xff)
    } else {
        RgbaColor::from_u8(0xff, 0xff, 0xff, 0xff)
    };
    let primary_hover = p.accent.mix(shift_target, 0.14).with_alpha_u8(0xd9);
    let danger_hover = p.danger.mix(shift_target, 0.12).with_alpha_u8(0xd9);

    ThemeOverrides {
        background: Some(p.window_bg.to_hex_rgb()),
        foreground: Some(p.window_fg.to_hex_rgb()),
        border: Some(if border.a < 0.999 {
            border.to_hex_rgba()
        } else {
            border.to_hex_rgb()
        }),
        muted: Some(muted.to_hex_rgb()),
        overlay: Some("#0000008c".into()),
        overlay_foreground: Some("#fafafa".into()),
        muted_foreground: Some(p.muted_fg.to_hex_rgb()),
        secondary: Some(p.surface.to_hex_rgb()),
        secondary_hover: Some(secondary_hover.to_hex_rgba()),
        secondary_active: Some(secondary_active.to_hex_rgba()),
        primary: Some(p.accent.to_hex_rgb()),
        primary_foreground: Some(p.accent_fg.to_hex_rgb()),
        primary_hover: Some(primary_hover.to_hex_rgba()),
        danger: Some(p.danger.to_hex_rgb()),
        danger_foreground: Some(p.danger_fg.to_hex_rgb()),
        danger_hover: Some(danger_hover.to_hex_rgba()),
        popover: Some(p.popover_bg.to_hex_rgb()),
        popover_foreground: Some(p.popover_fg.to_hex_rgb()),
        progress_bar: Some(p.accent.to_hex_rgb()),
        selection: Some(p.accent.to_hex_rgb()),
        sidebar: Some(p.sidebar_bg.to_hex_rgb()),
        sidebar_accent: Some(p.accent.with_alpha_u8(0x38).to_hex_rgba()),
        sidebar_border: Some(sidebar_border.to_hex_rgb()),
        title_bar_border: Some(title_bar_border.to_hex_rgb()),
        table_head: Some(p.headerbar_bg.with_alpha_u8(0xd9).to_hex_rgba()),
        table_head_foreground: Some(p.muted_fg.to_hex_rgb()),
        table_row_border: Some(table_row_border.to_hex_rgba()),
        table_hover: Some(p.window_fg.with_alpha_u8(0x14).to_hex_rgba()),
        table_active: Some(p.accent.with_alpha_u8(0x33).to_hex_rgba()),
        table_active_border: Some(p.accent.to_hex_rgb()),
        status_error: Some(p.status_error.to_hex_rgb()),
        status_success: Some(p.status_success.to_hex_rgb()),
        status_warning: Some(p.status_warning.to_hex_rgb()),
        status_info: Some(p.status_info.to_hex_rgb()),
        radius: None,
        font_size: None,
    }
}

fn ensure_contrast_fg(candidate: Option<RgbaColor>, bg: RgbaColor, min_contrast: f32) -> RgbaColor {
    if let Some(fg) = candidate {
        let resolved = fg.over(bg);
        if resolved.contrast(bg) >= min_contrast {
            return resolved;
        }
    }
    let dark_fg = RgbaColor::from_u8(0x0f, 0x11, 0x15, 0xff);
    let light_fg = RgbaColor::from_u8(0xfa, 0xfa, 0xfa, 0xff);
    if dark_fg.contrast(bg) >= light_fg.contrast(bg) {
        dark_fg
    } else {
        light_fg
    }
}

fn readable_muted(
    candidate: Option<RgbaColor>,
    window_bg: RgbaColor,
    sidebar_bg: RgbaColor,
    surface: RgbaColor,
    window_fg: RgbaColor,
) -> RgbaColor {
    if let Some(raw) = candidate {
        let resolved = raw.over(window_bg);
        if resolved.contrast(window_bg) >= READABLE_CONTRAST
            && resolved.contrast(sidebar_bg) >= READABLE_CONTRAST
        {
            return resolved;
        }
    }
    let (h, s, mut l) = window_bg.mix(window_fg, 0.68).to_hsl();
    let (_, _, fg_l) = window_fg.to_hsl();
    let step = if fg_l >= l { 0.01 } else { -0.01 };
    let mut muted = RgbaColor::from_hsl(h, s, l, 1.);
    for _ in 0..100 {
        if muted.contrast(window_bg) >= READABLE_CONTRAST
            && muted.contrast(sidebar_bg) >= READABLE_CONTRAST
            && muted.contrast(surface) >= READABLE_CONTRAST
        {
            return muted;
        }
        let next = l + step;
        if !(0. ..=1.).contains(&next) {
            break;
        }
        l = next;
        muted = RgbaColor::from_hsl(h, s, l, 1.);
    }
    window_fg
}

#[cfg(any(target_os = "linux", target_os = "freebsd", test))]
fn try_kdeglobals(path: &Path) -> Option<SystemThemeSnapshot> {
    let text = fs::read_to_string(path).ok()?;
    let mut section = String::new();
    let mut values: HashMap<(String, String), RgbaColor> = HashMap::new();

    for raw in text.lines() {
        let line = raw.trim();
        if line.is_empty() || line.starts_with('#') || line.starts_with(';') {
            continue;
        }
        if let Some(name) = line.strip_prefix('[').and_then(|s| s.strip_suffix(']')) {
            section = name.trim().to_owned();
            continue;
        }
        let Some((key, val)) = line.split_once('=') else {
            continue;
        };
        if let Some(color) = parse_kde_rgb(val.trim()) {
            values.insert((section.clone(), key.trim().to_owned()), color);
        }
    }

    let get = |sec: &str, key: &str| values.get(&(sec.to_owned(), key.to_owned())).copied();
    let window_bg = get("Colors:Window", "BackgroundNormal")?;
    let window_fg = get("Colors:Window", "ForegroundNormal")?;
    let is_light = window_bg.relative_luminance() >= 0.42;
    let sidebar_bg = get("Colors:View", "BackgroundNormal")
        .or_else(|| get("Colors:Header", "BackgroundNormal"))
        .unwrap_or_else(|| window_bg.mix(window_fg, 0.04));
    let surface = get("Colors:Button", "BackgroundNormal")
        .or_else(|| get("Colors:Header", "BackgroundNormal"))
        .unwrap_or_else(|| window_bg.mix(window_fg, 0.07));
    let accent = get("Colors:Selection", "BackgroundNormal").unwrap_or_else(|| {
        if is_light {
            RgbaColor::from_u8(0x25, 0x63, 0xeb, 0xff)
        } else {
            RgbaColor::from_u8(0x3d, 0xae, 0xe9, 0xff)
        }
    });
    let accent_fg = ensure_contrast_fg(
        get("Colors:Selection", "ForegroundNormal"),
        accent,
        MIN_ACCENT_FG_CONTRAST,
    );
    let danger = get("Colors:Window", "ForegroundNegative").unwrap_or_else(|| {
        if is_light {
            RgbaColor::from_u8(0xdc, 0x26, 0x26, 0xff)
        } else {
            RgbaColor::from_u8(0xda, 0x44, 0x53, 0xff)
        }
    });
    let danger_fg = ensure_contrast_fg(None, danger, MIN_ACCENT_FG_CONTRAST);
    let status_warning = get("Colors:Window", "ForegroundNeutral").unwrap_or_else(|| {
        if is_light {
            RgbaColor::from_u8(0xd9, 0x77, 0x06, 0xff)
        } else {
            RgbaColor::from_u8(0xf6, 0x74, 0x00, 0xff)
        }
    });
    let status_success = get("Colors:Window", "ForegroundPositive").unwrap_or_else(|| {
        if is_light {
            RgbaColor::from_u8(0x16, 0xa3, 0x4a, 0xff)
        } else {
            RgbaColor::from_u8(0x27, 0xae, 0x60, 0xff)
        }
    });
    let muted_fg = readable_muted(
        get("Colors:Window", "ForegroundInactive"),
        window_bg,
        sidebar_bg,
        surface,
        window_fg,
    );
    let headerbar_bg = get("Colors:Header", "BackgroundNormal").unwrap_or(surface);

    let overrides = build_overrides(SemanticPalette {
        window_bg,
        window_fg,
        sidebar_bg,
        surface,
        popover_bg: surface,
        popover_fg: window_fg,
        accent,
        accent_fg,
        danger,
        danger_fg,
        status_error: danger,
        status_warning,
        status_success,
        status_info: accent,
        muted_fg,
        headerbar_bg,
        raw_border: None,
        raw_hover: None,
        is_light,
    });
    let source_label = "KDE Plasma".to_owned();
    let fingerprint = compute_fingerprint(&source_label, is_light, &overrides);
    Some(SystemThemeSnapshot {
        overrides,
        is_light,
        source_label,
        fingerprint,
        watched_files: vec![path.to_path_buf()],
    })
}

#[cfg(any(target_os = "linux", target_os = "freebsd", test))]
fn parse_kde_rgb(raw: &str) -> Option<RgbaColor> {
    let mut parts = raw.split(',');
    let r: u8 = parts.next()?.trim().parse().ok()?;
    let g: u8 = parts.next()?.trim().parse().ok()?;
    let b: u8 = parts.next()?.trim().parse().ok()?;
    if parts.next().is_some() {
        return None;
    }
    Some(RgbaColor::from_u8(r, g, b, 255))
}

#[cfg(any(target_os = "linux", target_os = "freebsd"))]
fn snapshot_from_portal_accent(
    r: f64,
    g: f64,
    b: f64,
    prefer_dark: bool,
) -> Option<SystemThemeSnapshot> {
    if !(0. ..=1.).contains(&r) || !(0. ..=1.).contains(&g) || !(0. ..=1.).contains(&b) {
        return None;
    }
    let rgb = Rgb::new(
        (r * 255.).round() as u8,
        (g * 255.).round() as u8,
        (b * 255.).round() as u8,
    );
    let source = <Hct as From<Rgb>>::from(rgb);
    let scheme = SchemeFidelity::new(source, prefer_dark, Some(0.)).scheme;
    let tone = |palette: &material_colors::palette::TonalPalette, amount| {
        let rgb = palette.tone(amount);
        Some(RgbaColor::from_u8(rgb.red, rgb.green, rgb.blue, 255))
    };
    let (accent_t, accent_on_t, text_t, surface_t, surface_high_t, outline_t) = if prefer_dark {
        (80, 20, 90, 6, 12, 60)
    } else {
        (40, 100, 10, 99, 95, 50)
    };
    let window_bg = tone(&scheme.neutral_palette, surface_t)?;
    let window_fg = tone(&scheme.neutral_palette, text_t)?;
    let surface = tone(&scheme.neutral_palette, surface_high_t)?;
    let accent = tone(&scheme.primary_palette, accent_t)?;
    let accent_fg = ensure_contrast_fg(
        tone(&scheme.primary_palette, accent_on_t),
        accent,
        MIN_ACCENT_FG_CONTRAST,
    );
    let danger = if prefer_dark {
        RgbaColor::from_u8(0xe5, 0x48, 0x4d, 0xff)
    } else {
        RgbaColor::from_u8(0xdc, 0x26, 0x26, 0xff)
    };
    let danger_fg = ensure_contrast_fg(None, danger, MIN_ACCENT_FG_CONTRAST);
    let status_warning = if prefer_dark {
        RgbaColor::from_u8(0xfb, 0xbf, 0x24, 0xff)
    } else {
        RgbaColor::from_u8(0xd9, 0x77, 0x06, 0xff)
    };
    let status_success = if prefer_dark {
        RgbaColor::from_u8(0x4a, 0xde, 0x80, 0xff)
    } else {
        RgbaColor::from_u8(0x16, 0xa3, 0x4a, 0xff)
    };
    let status_info = tone(&scheme.secondary_palette, accent_t).unwrap_or(accent);
    let raw_muted_fg = tone(&scheme.neutral_variant_palette, if prefer_dark { 80 } else { 30 });
    let muted_fg = readable_muted(raw_muted_fg, window_bg, window_bg, surface, window_fg);
    let raw_border = tone(&scheme.neutral_variant_palette, outline_t);

    let overrides = build_overrides(SemanticPalette {
        window_bg,
        window_fg,
        sidebar_bg: window_bg.mix(window_fg, 0.03),
        surface,
        popover_bg: surface,
        popover_fg: window_fg,
        accent,
        accent_fg,
        danger,
        danger_fg,
        status_error: danger,
        status_warning,
        status_success,
        status_info,
        muted_fg,
        headerbar_bg: surface,
        raw_border,
        raw_hover: None,
        is_light: !prefer_dark,
    });
    let is_light = !prefer_dark;
    let source_label = "Desktop Portal".to_owned();
    let fingerprint = compute_fingerprint(&source_label, is_light, &overrides);
    Some(SystemThemeSnapshot {
        overrides,
        is_light,
        source_label,
        fingerprint,
        watched_files: Vec::new(),
    })
}

fn compute_fingerprint(source_label: &str, is_light: bool, overrides: &ThemeOverrides) -> String {
    let mut hasher = Sha256::new();
    hasher.update(source_label.as_bytes());
    hasher.update([u8::from(is_light)]);
    if let Ok(json) = serde_json::to_vec(overrides) {
        hasher.update(&json);
    }
    hasher
        .finalize()
        .iter()
        .map(|byte| format!("{byte:02x}"))
        .collect()
}

fn strip_css_comments(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    let mut chars = input.chars().peekable();
    let mut in_quote: Option<char> = None;

    while let Some(ch) = chars.next() {
        if let Some(q) = in_quote {
            out.push(ch);
            if ch == '\\' {
                if let Some(next) = chars.next() {
                    out.push(next);
                }
            } else if ch == q {
                in_quote = None;
            }
            continue;
        }
        if ch == '"' || ch == '\'' {
            in_quote = Some(ch);
            out.push(ch);
            continue;
        }
        if ch == '/' && chars.peek() == Some(&'*') {
            chars.next();
            let mut prev = '\0';
            for c in chars.by_ref() {
                if prev == '*' && c == '/' {
                    break;
                }
                prev = c;
            }
            out.push(' ');
            continue;
        }
        out.push(ch);
    }
    out
}

fn find_statement_or_block_end(css: &str, start: usize) -> Option<(usize, bool)> {
    let bytes = css.as_bytes();
    let mut i = start;
    let mut depth = 0usize;
    let mut in_quote: Option<u8> = None;

    while i < bytes.len() {
        let b = bytes[i];
        if let Some(q) = in_quote {
            if b == b'\\' {
                i += 2;
                continue;
            }
            if b == q {
                in_quote = None;
            }
            i += 1;
            continue;
        }
        match b {
            b'"' | b'\'' => in_quote = Some(b),
            b';' if depth == 0 => return Some((i, false)),
            b'{' => depth += 1,
            b'}' => {
                if depth == 1 {
                    return Some((i, true));
                }
                depth = depth.saturating_sub(1);
            }
            _ => {}
        }
        i += 1;
    }
    None
}

fn find_char_outside_quotes(css: &str, start: usize, needle: u8) -> Option<usize> {
    let bytes = css.as_bytes();
    let mut i = start;
    let mut in_quote: Option<u8> = None;
    while i < bytes.len() {
        let b = bytes[i];
        if let Some(q) = in_quote {
            if b == b'\\' {
                i += 2;
                continue;
            }
            if b == q {
                in_quote = None;
            }
        } else if b == b'"' || b == b'\'' {
            in_quote = Some(b);
        } else if b == needle {
            return Some(i);
        }
        i += 1;
    }
    None
}

fn media_matches(lower_prelude: &str, prefer_dark: bool) -> bool {
    let compact: String = lower_prelude
        .chars()
        .filter(|c| !c.is_ascii_whitespace())
        .collect();
    if compact.contains("prefers-contrast:more") || compact.contains("prefers-contrast:high") {
        return false;
    }
    if compact.contains("prefers-color-scheme:dark") {
        return prefer_dark;
    }
    if compact.contains("prefers-color-scheme:light") {
        return !prefer_dark;
    }
    true
}

fn parse_import_path(raw: &str) -> Option<String> {
    let trimmed = raw.trim();
    if let Some(args) = strip_prefix_ascii_case(trimmed, "url(") {
        let close = args.rfind(')')?;
        let inner = args[..close].trim();
        return Some(strip_quotes(inner).to_owned());
    }
    let quoted = trimmed.starts_with('"') || trimmed.starts_with('\'');
    if quoted {
        let path_part = strip_quotes(trimmed);
        return (!path_part.is_empty()).then(|| path_part.to_owned());
    }
    None
}

fn strip_quotes(s: &str) -> &str {
    let s = s.trim();
    if let Some(inner) = s.strip_prefix('"').and_then(|v| v.strip_suffix('"')) {
        inner
    } else if let Some(inner) = s.strip_prefix('\'').and_then(|v| v.strip_suffix('\'')) {
        inner
    } else {
        s
    }
}

fn resolve_import_path(
    target: &str,
    base_dir: Option<&Path>,
    home_dir: Option<&Path>,
) -> Option<PathBuf> {
    let trimmed = target.trim();
    if trimmed.is_empty()
        || trimmed.starts_with("http://")
        || trimmed.starts_with("https://")
        || trimmed.starts_with("resource://")
    {
        return None;
    }
    let path_str = if let Some(rest) = trimmed.strip_prefix("file://") {
        percent_decode(rest)
    } else {
        trimmed.to_owned()
    };
    if let Some(rel) = path_str.strip_prefix("~/") {
        return home_dir.map(|home| home.join(rel));
    }
    let candidate = Path::new(&path_str);
    if candidate.is_absolute() {
        Some(candidate.to_path_buf())
    } else {
        base_dir.map(|dir| dir.join(candidate))
    }
}

fn percent_decode(input: &str) -> String {
    let bytes = input.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%'
            && i + 2 < bytes.len()
            && let (Some(hi), Some(lo)) = (hex_digit(bytes[i + 1]), hex_digit(bytes[i + 2]))
        {
            out.push((hi << 4) | lo);
            i += 3;
        } else {
            out.push(bytes[i]);
            i += 1;
        }
    }
    String::from_utf8(out).unwrap_or_else(|_| input.to_owned())
}

fn hex_digit(b: u8) -> Option<u8> {
    match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        b'A'..=b'F' => Some(b - b'A' + 10),
        _ => None,
    }
}

fn strip_prefix_ascii_case<'a>(s: &'a str, prefix: &str) -> Option<&'a str> {
    let head = s.get(..prefix.len())?;
    head.eq_ignore_ascii_case(prefix)
        .then(|| &s[prefix.len()..])
}

fn split_function_call(expr: &str) -> Option<(&str, &str)> {
    let open = expr.find('(')?;
    if !expr.ends_with(')') {
        return None;
    }
    let name = expr[..open].trim();
    if name.is_empty()
        || !name
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
    {
        return None;
    }
    Some((name, &expr[open + 1..expr.len() - 1]))
}

fn split_top_level(input: &str, delimiter: char) -> Vec<&str> {
    let mut parts = Vec::new();
    let mut depth = 0usize;
    let mut in_quote: Option<char> = None;
    let mut start = 0usize;
    let mut escaped = false;

    for (idx, ch) in input.char_indices() {
        if let Some(q) = in_quote {
            if escaped {
                escaped = false;
            } else if ch == '\\' {
                escaped = true;
            } else if ch == q {
                in_quote = None;
            }
            continue;
        }
        match ch {
            '"' | '\'' => in_quote = Some(ch),
            '(' => depth += 1,
            ')' => depth = depth.saturating_sub(1),
            c if c == delimiter && depth == 0 => {
                parts.push(&input[start..idx]);
                start = idx + ch.len_utf8();
            }
            _ => {}
        }
    }
    if start <= input.len() {
        parts.push(&input[start..]);
    }
    parts
}

fn parse_hex_color(expr: &str) -> Option<RgbaColor> {
    let hex = expr.trim().strip_prefix('#')?;
    if !hex.bytes().all(|b| b.is_ascii_hexdigit()) {
        return None;
    }
    match hex.len() {
        3 => {
            let r = u8::from_str_radix(&hex[0..1], 16).ok()? * 17;
            let g = u8::from_str_radix(&hex[1..2], 16).ok()? * 17;
            let b = u8::from_str_radix(&hex[2..3], 16).ok()? * 17;
            Some(RgbaColor::from_u8(r, g, b, 255))
        }
        4 => {
            let r = u8::from_str_radix(&hex[0..1], 16).ok()? * 17;
            let g = u8::from_str_radix(&hex[1..2], 16).ok()? * 17;
            let b = u8::from_str_radix(&hex[2..3], 16).ok()? * 17;
            let a = u8::from_str_radix(&hex[3..4], 16).ok()? * 17;
            Some(RgbaColor::from_u8(r, g, b, a))
        }
        6 => {
            let r = u8::from_str_radix(&hex[0..2], 16).ok()?;
            let g = u8::from_str_radix(&hex[2..4], 16).ok()?;
            let b = u8::from_str_radix(&hex[4..6], 16).ok()?;
            Some(RgbaColor::from_u8(r, g, b, 255))
        }
        8 => {
            let r = u8::from_str_radix(&hex[0..2], 16).ok()?;
            let g = u8::from_str_radix(&hex[2..4], 16).ok()?;
            let b = u8::from_str_radix(&hex[4..6], 16).ok()?;
            let a = u8::from_str_radix(&hex[6..8], 16).ok()?;
            Some(RgbaColor::from_u8(r, g, b, a))
        }
        _ => None,
    }
}

fn parse_rgb_function(args: &str) -> Option<RgbaColor> {
    let (channels, alpha_str) = if args.contains(',') {
        let parts = split_top_level(args, ',');
        if parts.len() == 3 {
            (parts, None)
        } else if parts.len() == 4 {
            let alpha = parts[3].trim();
            (parts[..3].to_vec(), Some(alpha))
        } else {
            return None;
        }
    } else {
        let (rgb_part, alpha_part) = match args.split_once('/') {
            Some((left, right)) => (left.trim(), Some(right.trim())),
            None => (args.trim(), None),
        };
        let parts: Vec<&str> = rgb_part.split_whitespace().collect();
        if parts.len() != 3 {
            return None;
        }
        (parts, alpha_part)
    };
    let r = parse_channel(channels[0].trim())?;
    let g = parse_channel(channels[1].trim())?;
    let b = parse_channel(channels[2].trim())?;
    let a = match alpha_str {
        Some(raw) => parse_number_or_fraction(raw)?.clamp(0., 1.),
        None => 1.,
    };
    Some(RgbaColor::new(r, g, b, a).clamped())
}

fn parse_hsl_function(args: &str) -> Option<RgbaColor> {
    let (channels, alpha_str) = if args.contains(',') {
        let parts = split_top_level(args, ',');
        if parts.len() == 3 {
            (parts, None)
        } else if parts.len() == 4 {
            let alpha = parts[3].trim();
            (parts[..3].to_vec(), Some(alpha))
        } else {
            return None;
        }
    } else {
        let (hsl_part, alpha_part) = match args.split_once('/') {
            Some((left, right)) => (left.trim(), Some(right.trim())),
            None => (args.trim(), None),
        };
        let parts: Vec<&str> = hsl_part.split_whitespace().collect();
        if parts.len() != 3 {
            return None;
        }
        (parts, alpha_part)
    };
    let h = parse_hue(channels[0].trim())?;
    let s = parse_number_or_fraction(channels[1].trim())?.clamp(0., 1.);
    let l = parse_number_or_fraction(channels[2].trim())?.clamp(0., 1.);
    let a = match alpha_str {
        Some(raw) => parse_number_or_fraction(raw)?.clamp(0., 1.),
        None => 1.,
    };
    Some(RgbaColor::from_hsl(h, s, l, a))
}

fn parse_channel(raw: &str) -> Option<f32> {
    if let Some(pct) = raw.strip_suffix('%') {
        Some((pct.trim().parse::<f32>().ok()? / 100.).clamp(0., 1.))
    } else {
        Some((raw.parse::<f32>().ok()? / 255.).clamp(0., 1.))
    }
}

fn parse_hue(raw: &str) -> Option<f32> {
    let lower = raw.to_ascii_lowercase();
    let deg = if let Some(v) = lower.strip_suffix("deg") {
        v.trim().parse::<f32>().ok()?
    } else if let Some(v) = lower.strip_suffix("turn") {
        v.trim().parse::<f32>().ok()? * 360.
    } else if let Some(v) = lower.strip_suffix("rad") {
        v.trim().parse::<f32>().ok()?.to_degrees()
    } else if let Some(v) = lower.strip_suffix("grad") {
        v.trim().parse::<f32>().ok()? * 0.9
    } else {
        lower.parse::<f32>().ok()?
    };
    Some((deg / 360.).rem_euclid(1.))
}

fn parse_number_or_fraction(raw: &str) -> Option<f32> {
    let trimmed = raw.trim();
    if let Some(pct) = trimmed.strip_suffix('%') {
        Some(pct.trim().parse::<f32>().ok()? / 100.)
    } else {
        trimmed.parse::<f32>().ok()
    }
}

fn parse_number(raw: &str) -> Option<f32> {
    raw.trim().parse::<f32>().ok()
}

fn split_color_and_percent(token: &str) -> (&str, Option<f32>) {
    let trimmed = token.trim();
    if let Some(idx) = trimmed.rfind(char::is_whitespace) {
        let maybe_pct = trimmed[idx..].trim();
        if let Some(pct) = maybe_pct.strip_suffix('%')
            && let Ok(val) = pct.trim().parse::<f32>()
        {
            return (trimmed[..idx].trim(), Some((val / 100.).clamp(0., 1.)));
        }
    }
    (trimmed, None)
}

fn parse_named_color(expr: &str) -> Option<RgbaColor> {
    match expr.to_ascii_lowercase().as_str() {
        "white" => Some(RgbaColor::from_u8(0xff, 0xff, 0xff, 0xff)),
        "black" => Some(RgbaColor::from_u8(0x00, 0x00, 0x00, 0xff)),
        "transparent" => Some(RgbaColor::from_u8(0x00, 0x00, 0x00, 0x00)),
        "red" => Some(RgbaColor::from_u8(0xff, 0x00, 0x00, 0xff)),
        "green" => Some(RgbaColor::from_u8(0x00, 0x80, 0x00, 0xff)),
        "blue" => Some(RgbaColor::from_u8(0x00, 0x00, 0xff, 0xff)),
        "gray" | "grey" => Some(RgbaColor::from_u8(0x80, 0x80, 0x80, 0xff)),
        "yellow" => Some(RgbaColor::from_u8(0xff, 0xff, 0x00, 0xff)),
        "orange" => Some(RgbaColor::from_u8(0xff, 0xa5, 0x00, 0xff)),
        "purple" => Some(RgbaColor::from_u8(0x80, 0x00, 0x80, 0xff)),
        "cyan" => Some(RgbaColor::from_u8(0x00, 0xff, 0xff, 0xff)),
        "magenta" => Some(RgbaColor::from_u8(0xff, 0x00, 0xff, 0xff)),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn test_env(root: &Path) -> DetectEnv<'static> {
        DetectEnv {
            config_dir: root.join("config"),
            data_dirs: vec![root.join("data")],
            home_dir: Some(root.join("home")),
            gtk_theme_env: None,
            prefer_dark: None,
            portal_gtk_theme: None,
            portal_accent: None,
            gsettings_theme: None,
            gsettings_prefer_dark: None,
        }
    }

    #[test]
    fn detects_gtk4_imported_noctalia_style_css_and_ignores_stale_colors_css() {
        let tmp = tempfile::tempdir().unwrap();
        let env = test_env(tmp.path());
        let gtk4 = env.config_dir.join("gtk-4.0");
        fs::create_dir_all(&gtk4).unwrap();

        fs::write(
            gtk4.join("gtk.css"),
            r#"@import url("dynamic.css");
windowcontrols { opacity: 0; }
"#,
        )
        .unwrap();
        fs::write(
            gtk4.join("dynamic.css"),
            r#"
@define-color accent_color #6796e4;
@define-color accent_bg_color #6796e4;
@define-color accent_fg_color #181d25;
@define-color destructive_bg_color #fd4663;
@define-color destructive_fg_color #181d25;
@define-color window_bg_color #0e1a30;
@define-color window_fg_color #f2f2f3;
@define-color sidebar_bg_color #12233f;
@define-color sidebar_border_color @window_bg_color;
@define-color card_bg_color #12233f;
@define-color popover_bg_color #12233f;
@define-color popover_fg_color #f2f2f3;
@define-color headerbar_bg_color #0e1a30;

:root {
    --warning-color: #a760d2;
    --success-color: #695cd6;
    --shade-color: rgba(0, 0, 0, 0.36);
}
"#,
        )
        .unwrap();
        // Stale colors.css from a different tool must be ignored because gtk.css doesn't import it.
        fs::write(
            gtk4.join("colors.css"),
            r#"
@define-color window_bg_color #16130e;
@define-color window_fg_color #eae1d8;
@define-color accent_bg_color #eebf70;
"#,
        )
        .unwrap();

        let snap = detect_in_env(&env).expect("expected gtk4 dynamic snapshot");
        assert_eq!(snap.source_label, "GTK4 · Dynamic");
        assert!(!snap.is_light);
        assert_eq!(snap.overrides.background.as_deref(), Some("#0e1a30"));
        assert_eq!(snap.overrides.sidebar.as_deref(), Some("#12233f"));
        assert_eq!(snap.overrides.primary.as_deref(), Some("#6796e4"));
        assert_eq!(snap.overrides.status_warning.as_deref(), Some("#a760d2"));
        assert_eq!(snap.overrides.status_success.as_deref(), Some("#695cd6"));
        assert_eq!(snap.overrides.overlay.as_deref(), Some("#0000008c"));
        assert_eq!(snap.overrides.invalid_color(), None);
        assert_eq!(snap.watched_files.len(), 2);

        let bg = parse_hex_color(snap.overrides.background.as_deref().unwrap()).unwrap();
        let muted_fg = parse_hex_color(snap.overrides.muted_foreground.as_deref().unwrap()).unwrap();
        assert!(muted_fg.contrast(bg) >= READABLE_CONTRAST);
    }

    #[test]
    fn detects_named_gtk_theme_with_media_prefers_color_scheme_and_libadwaita_syntax() {
        let tmp = tempfile::tempdir().unwrap();
        let mut env = test_env(tmp.path());
        let theme_gtk4 = env
            .data_dirs[0]
            .join("themes/adw-gtk3-dark/gtk-4.0");
        fs::create_dir_all(&theme_gtk4).unwrap();
        fs::write(
            theme_gtk4.join("gtk.css"),
            "@import url('libadwaita.css');\n@import url('libadwaita-tweaks.css');\n",
        )
        .unwrap();
        fs::write(
            theme_gtk4.join("libadwaita.css"),
            r#"
@define-color blue_3 #3584e4;
@define-color red_3 #e01b24;
@define-color red_4 #c01c28;
@define-color window_bg_color #fafafb;
@define-color window_fg_color RGB(0 0 6 / 80%);
@define-color sidebar_bg_color #ebebed;
@define-color accent_color oklab(from @accent_bg_color min(l, 0.5) a b);
@define-color borders color-mix(in srgb, currentColor 15%, transparent);
@media (prefers-color-scheme: dark) { @define-color accent_color oklab(from @accent_bg_color max(l, 0.85) a b); @define-color destructive_bg_color @red_4; @define-color window_bg_color #222226; @define-color window_fg_color white; @define-color sidebar_bg_color #2e2e32; @define-color card_bg_color RGB(255 255 255 / 8%); }
"#,
        )
        .unwrap();
        fs::write(
            theme_gtk4.join("libadwaita-tweaks.css"),
            r#"
@define-color accent_bg_color @blue_3;
@define-color accent_fg_color white;
:root {
  --window-bg-color: @window_bg_color;
  --accent-bg-color: @accent_bg_color;
}
"#,
        )
        .unwrap();

        env.gtk_theme_env = Some("adw-gtk3-dark".to_owned());
        let dark = detect_in_env(&env).expect("expected dark adw-gtk3 snapshot");
        assert_eq!(dark.source_label, "GTK4 · adw-gtk3-dark");
        assert!(!dark.is_light);
        assert_eq!(dark.overrides.background.as_deref(), Some("#222226"));
        assert_eq!(dark.overrides.sidebar.as_deref(), Some("#2e2e32"));
        assert_eq!(dark.overrides.primary.as_deref(), Some("#3584e4"));
        assert_eq!(dark.overrides.danger.as_deref(), Some("#c01c28"));
        assert_eq!(dark.overrides.invalid_color(), None);

        // Switching prefer_dark to false must pick the light rules instead of @media dark.
        env.gtk_theme_env = None;
        env.prefer_dark = Some(false);
        let gtk3_dir = env.config_dir.join("gtk-3.0");
        fs::create_dir_all(&gtk3_dir).unwrap();
        fs::write(
            gtk3_dir.join("settings.ini"),
            "[Settings]\ngtk-theme-name=adw-gtk3-dark\ngtk-application-prefer-dark-theme=false\n",
        )
        .unwrap();
        let light = detect_in_env(&env).expect("expected light adw-gtk3 snapshot");
        assert!(light.is_light);
        assert_eq!(light.overrides.background.as_deref(), Some("#fafafb"));
        assert_eq!(light.overrides.sidebar.as_deref(), Some("#ebebed"));
        assert_eq!(light.overrides.invalid_color(), None);
    }

    #[test]
    fn detects_breeze_style_alias_chain_and_rgba() {
        let tmp = tempfile::tempdir().unwrap();
        let mut env = test_env(tmp.path());
        let theme_gtk4 = env.data_dirs[0].join("themes/Breeze-Dark/gtk-4.0");
        fs::create_dir_all(&theme_gtk4).unwrap();
        fs::write(
            theme_gtk4.join("gtk.css"),
            r#"
@define-color theme_fg_color_breeze #fcfcfc;
@define-color theme_bg_color_breeze #202326;
@define-color theme_selected_bg_color_breeze #3daee9;
@define-color theme_selected_fg_color_breeze #fcfcfc;
@define-color insensitive_fg_color_breeze rgba(229, 229, 229, 0.35);
@define-color borders_breeze #4c4e51;
@define-color theme_fg_color @theme_fg_color_breeze;
@define-color theme_bg_color @theme_bg_color_breeze;
@define-color theme_selected_bg_color @theme_selected_bg_color_breeze;
@define-color theme_selected_fg_color @theme_selected_fg_color_breeze;
@define-color borders @borders_breeze;
@define-color insensitive_fg_color @insensitive_fg_color_breeze;
"#,
        )
        .unwrap();
        env.portal_gtk_theme = Some("Breeze-Dark");

        let snap = detect_in_env(&env).expect("expected Breeze-Dark snapshot");
        assert_eq!(snap.source_label, "GTK4 · Breeze-Dark");
        assert_eq!(snap.overrides.background.as_deref(), Some("#202326"));
        assert_eq!(snap.overrides.primary.as_deref(), Some("#3daee9"));
        assert_eq!(snap.overrides.border.as_deref(), Some("#4c4e51"));
        assert_eq!(snap.overrides.invalid_color(), None);
        let bg = parse_hex_color(snap.overrides.background.as_deref().unwrap()).unwrap();
        let muted = parse_hex_color(snap.overrides.muted_foreground.as_deref().unwrap()).unwrap();
        assert!(muted.contrast(bg) >= READABLE_CONTRAST);
    }

    #[test]
    fn detects_gtk3_override_when_gtk4_missing() {
        let tmp = tempfile::tempdir().unwrap();
        let env = test_env(tmp.path());
        let gtk3 = env.config_dir.join("gtk-3.0");
        fs::create_dir_all(&gtk3).unwrap();
        fs::write(
            gtk3.join("gtk.css"),
            r#"
@define-color window_bg_color #1e1e2e;
@define-color window_fg_color #cdd6f4;
@define-color accent_bg_color #cba6f7;
"#,
        )
        .unwrap();

        let snap = detect_in_env(&env).expect("expected GTK3 snapshot");
        assert_eq!(snap.source_label, "GTK3 · Dynamic");
        assert_eq!(snap.overrides.background.as_deref(), Some("#1e1e2e"));
        assert_eq!(snap.overrides.primary.as_deref(), Some("#cba6f7"));
        assert_eq!(snap.overrides.invalid_color(), None);
    }

    #[test]
    fn falls_back_to_standalone_colors_css_and_kdeglobals() {
        let tmp = tempfile::tempdir().unwrap();
        let env = test_env(tmp.path());
        let gtk4 = env.config_dir.join("gtk-4.0");
        fs::create_dir_all(&gtk4).unwrap();
        fs::write(
            gtk4.join("colors.css"),
            r#"
@define-color window_bg_color #16130e;
@define-color window_fg_color #eae1d8;
@define-color accent_bg_color #eebf70;
"#,
        )
        .unwrap();

        let snap = detect_in_env(&env).expect("expected colors.css snapshot");
        assert_eq!(snap.source_label, "GTK4 · colors.css");
        assert_eq!(snap.overrides.background.as_deref(), Some("#16130e"));
        assert_eq!(snap.overrides.primary.as_deref(), Some("#eebf70"));

        fs::remove_file(gtk4.join("colors.css")).unwrap();
        fs::write(
            env.config_dir.join("kdeglobals"),
            r#"
[Colors:Window]
BackgroundNormal=32,35,38
ForegroundNormal=252,252,252
ForegroundInactive=161,169,177
ForegroundNegative=218,68,83
ForegroundPositive=39,174,96
ForegroundNeutral=246,116,0

[Colors:Selection]
BackgroundNormal=61,174,233
ForegroundNormal=252,252,252
"#,
        )
        .unwrap();

        let kde = detect_in_env(&env).expect("expected kdeglobals snapshot");
        assert_eq!(kde.source_label, "KDE Plasma");
        assert_eq!(kde.overrides.background.as_deref(), Some("#202326"));
        assert_eq!(kde.overrides.primary.as_deref(), Some("#3daee9"));
        assert_eq!(kde.overrides.invalid_color(), None);
    }

    #[test]
    fn guards_against_import_cycles_and_missing_imports() {
        let tmp = tempfile::tempdir().unwrap();
        let env = test_env(tmp.path());
        let gtk4 = env.config_dir.join("gtk-4.0");
        fs::create_dir_all(&gtk4).unwrap();
        fs::write(
            gtk4.join("gtk.css"),
            "@import url(\"a.css\");\n@import url(\"missing.css\");\n",
        )
        .unwrap();
        fs::write(
            gtk4.join("a.css"),
            "@import url(\"b.css\");\n@define-color window_bg_color #10141c;\n",
        )
        .unwrap();
        fs::write(
            gtk4.join("b.css"),
            "@import url(\"a.css\");\n@define-color window_fg_color #e6edf3;\n@define-color accent_bg_color #58a6ff;\n",
        )
        .unwrap();

        let snap = detect_in_env(&env).expect("expected snapshot without cycle hang");
        assert_eq!(snap.overrides.background.as_deref(), Some("#10141c"));
        assert_eq!(snap.overrides.primary.as_deref(), Some("#58a6ff"));
    }

    #[test]
    fn pure_black_option_only_applies_to_dark_themes() {
        let tmp = tempfile::tempdir().unwrap();
        let env = test_env(tmp.path());
        let gtk4 = env.config_dir.join("gtk-4.0");
        fs::create_dir_all(&gtk4).unwrap();
        fs::write(
            gtk4.join("gtk.css"),
            "@define-color window_bg_color #0e1a30;\n@define-color window_fg_color #f2f2f3;\n@define-color sidebar_bg_color #12233f;\n",
        )
        .unwrap();
        let dark = detect_in_env(&env).unwrap();
        let oled = dark.overrides_with_options(true);
        assert_eq!(oled.background.as_deref(), Some("#000000"));
        assert_eq!(oled.sidebar.as_deref(), Some("#000000"));

        fs::write(
            gtk4.join("gtk.css"),
            "@define-color window_bg_color #fafafb;\n@define-color window_fg_color #171717;\n@define-color sidebar_bg_color #ebebed;\n",
        )
        .unwrap();
        let light = detect_in_env(&env).unwrap();
        let light_oled = light.overrides_with_options(true);
        assert_eq!(light_oled.background.as_deref(), Some("#fafafb"));
        assert_eq!(light_oled.sidebar.as_deref(), Some("#ebebed"));
    }

    #[cfg(any(target_os = "linux", target_os = "freebsd"))]
    #[test]
    fn portal_accent_fallback_produces_valid_palette() {
        let tmp = tempfile::tempdir().unwrap();
        let mut env = test_env(tmp.path());
        env.portal_accent = Some((0.4, 0.6, 0.9));
        env.prefer_dark = Some(true);
        let dark = detect_in_env(&env).expect("expected portal dark snapshot");
        assert_eq!(dark.source_label, "Desktop Portal");
        assert!(!dark.is_light);
        assert_eq!(dark.overrides.invalid_color(), None);

        env.prefer_dark = Some(false);
        let light = detect_in_env(&env).expect("expected portal light snapshot");
        assert_eq!(light.source_label, "Desktop Portal");
        assert!(light.is_light);
        assert_eq!(light.overrides.invalid_color(), None);
    }
}
