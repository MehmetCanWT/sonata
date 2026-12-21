use std::fs;
use std::path::{Path, PathBuf};
use std::process::Command;
use std::time::Duration;

use anyhow::{Context as _, Result, anyhow, ensure};
use gpui::{Context, Entity, Task};
use image::ImageReader;
use material_colors::color::Rgb;
use material_colors::hct::Hct;
use material_colors::quantize::{Quantizer, QuantizerCelebi};
use material_colors::scheme::variant::{
    SchemeContent, SchemeExpressive, SchemeFidelity, SchemeFruitSalad, SchemeMonochrome,
    SchemeNeutral, SchemeRainbow, SchemeTonalSpot, SchemeVibrant,
};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use ui::{Theme, ThemeKind, ThemeOverrides};

use crate::{AppSettings, ThemeOffer};

const SCHEMES: [&str; 10] = [
    "faithful",
    "m3-tonal-spot",
    "m3-content",
    "m3-fruit-salad",
    "m3-rainbow",
    "m3-monochrome",
    "vibrant",
    "soft",
    "dysfunctional",
    "muted",
];
const CACHE_VERSION: &str = "v3";
const OVERLAY_SCRIM: &str = "#0000008c";
const OVERLAY_FG: &str = "#fafafa";

/// Palette generator / external color-theme source.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "kebab-case")]
pub enum WallpaperSource {
    /// Follow the desktop's active system / GTK theme automatically.
    #[default]
    #[serde(alias = "noctalia")]
    System,
    /// Built-in Rust Faithful / Material You HCT extractor (no external CLI needed).
    Builtin,
    /// `matugen image <path> -j hex`.
    Matugen,
    /// `wallust run -q -s <path>` (or cached wallust colors JSON).
    Wallust,
    /// `wal -n -s -t -e -q -i <path>` (pywal `colors.json`).
    Pywal,
    /// Precomputed theme JSON file (Material dark/light tokens or pywal/wallust format).
    Json,
}

impl WallpaperSource {
    pub const ALL: [Self; 6] = [
        Self::System,
        Self::Builtin,
        Self::Matugen,
        Self::Wallust,
        Self::Pywal,
        Self::Json,
    ];

    pub fn id(self) -> &'static str {
        match self {
            Self::System => "system",
            Self::Builtin => "builtin",
            Self::Matugen => "matugen",
            Self::Wallust => "wallust",
            Self::Pywal => "pywal",
            Self::Json => "json",
        }
    }

    pub fn label(self) -> &'static str {
        match self {
            Self::System => "System",
            Self::Builtin => "Faithful",
            Self::Matugen => "Matugen",
            Self::Wallust => "Wallust",
            Self::Pywal => "Pywal",
            Self::Json => "JSON",
        }
    }

    pub fn is_system(self) -> bool {
        self == Self::System
    }

    pub fn uses_wallpaper(self) -> bool {
        matches!(
            self,
            Self::Builtin | Self::Matugen | Self::Wallust | Self::Pywal
        )
    }

    pub fn uses_scheme(self) -> bool {
        matches!(self, Self::Builtin | Self::Matugen)
    }
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(default)]
pub struct WallpaperChoice {
    pub source: WallpaperSource,
    pub image_path: String,
    pub scheme: String,
    pub mode: String,
    pub pure_black: bool,
    pub follow: bool,
}

impl Default for WallpaperChoice {
    fn default() -> Self {
        Self {
            source: WallpaperSource::System,
            image_path: String::new(),
            scheme: "faithful".into(),
            mode: "auto".into(),
            pure_black: false,
            follow: true,
        }
    }
}

pub struct WallpaperThemes {
    paths: sonata_core::paths::CorePaths,
    settings: Entity<AppSettings>,
    choice: WallpaperChoice,
    busy: bool,
    status: Option<String>,
    generation: u64,
    apply_task: Option<Task<()>>,
    watcher: Option<Task<()>>,
    last_system_path: Option<String>,
}

impl WallpaperThemes {
    pub fn new(
        paths: sonata_core::paths::CorePaths,
        settings: Entity<AppSettings>,
    ) -> Self {
        let choice = load_choice(&paths);
        Self {
            paths,
            settings,
            choice,
            busy: false,
            status: None,
            generation: 0,
            apply_task: None,
            watcher: None,
            last_system_path: None,
        }
    }

    pub fn choice(&self) -> &WallpaperChoice {
        &self.choice
    }

    pub fn busy(&self) -> bool {
        self.busy
    }

    pub fn status(&self) -> Option<&str> {
        self.status.as_deref()
    }

    pub fn set_source(&mut self, source: WallpaperSource, cx: &mut Context<Self>) {
        if self.choice.source == source {
            if source.is_system() {
                self.apply_system(cx);
            }
            return;
        }
        self.choice.source = source;
        self.save_choice();
        if source.is_system() {
            self.apply_system(cx);
        } else if source == WallpaperSource::Json && self.choice.image_path.trim().is_empty() {
            self.cancel_pending();
            self.status = Some("Choose a theme JSON file.".into());
            cx.notify();
        } else {
            self.apply(cx);
        }
    }

    pub fn set_path_and_apply(&mut self, path: String, cx: &mut Context<Self>) {
        let trimmed = path.trim().to_owned();
        self.choice.image_path = trimmed.clone();
        self.last_system_path = None;
        self.save_choice();
        if self.choice.source == WallpaperSource::Json && trimmed.is_empty() {
            self.cancel_pending();
            self.status = Some("Choose a theme JSON file.".into());
            cx.notify();
        } else if !self.choice.source.is_system() {
            self.apply(cx);
        } else {
            cx.notify();
        }
    }

    pub fn use_system_wallpaper(&mut self, cx: &mut Context<Self>) {
        self.choice.image_path.clear();
        self.last_system_path = None;
        self.save_choice();
        if !self.choice.source.is_system() {
            self.apply(cx);
        } else {
            cx.notify();
        }
    }

    pub fn set_scheme(&mut self, scheme: &str, cx: &mut Context<Self>) {
        if !SCHEMES.contains(&scheme) {
            return;
        }
        if self.choice.scheme == scheme {
            return;
        }
        self.choice.scheme = scheme.to_owned();
        self.save_choice();
        if self.choice.source.uses_scheme() {
            self.apply(cx);
        } else {
            cx.notify();
        }
    }

    pub fn set_mode(&mut self, mode: &str, cx: &mut Context<Self>) {
        if !["auto", "dark", "light"].contains(&mode) {
            return;
        }
        if self.choice.mode == mode {
            return;
        }
        self.choice.mode = mode.to_owned();
        self.save_choice();
        if !self.choice.source.is_system() {
            self.apply(cx);
        } else {
            cx.notify();
        }
    }

    pub fn set_pure_black(&mut self, enabled: bool, cx: &mut Context<Self>) {
        if self.choice.pure_black == enabled {
            return;
        }
        self.choice.pure_black = enabled;
        self.save_choice();
        self.settings
            .update(cx, |settings, cx| settings.set_system_pure_black(enabled, cx));
        if self.choice.source.is_system() {
            self.apply_system(cx);
        } else {
            self.apply(cx);
        }
    }

    pub fn set_follow(&mut self, enabled: bool, cx: &mut Context<Self>) {
        if self.choice.follow == enabled {
            return;
        }
        self.choice.follow = enabled;
        self.save_choice();
        if enabled {
            self.start_follow(cx);
            if self.choice.source.uses_wallpaper() && self.choice.image_path.trim().is_empty() {
                self.apply(cx);
                return;
            }
        }
        cx.notify();
    }

    /// Syncs the dynamic source selector when the user clicks the System card in the rail.
    pub fn select_system_from_rail(&mut self, cx: &mut Context<Self>) {
        self.cancel_pending();
        if self.choice.source != WallpaperSource::System {
            self.choice.source = WallpaperSource::System;
            self.save_choice();
        }
        self.status = self
            .settings
            .read(cx)
            .system_gtk()
            .map(|gtk| format!("Following {}", gtk.source_label));
        cx.notify();
    }

    /// Immediately switches Sonata to the live desktop / GTK system theme.
    pub fn apply_system(&mut self, cx: &mut Context<Self>) {
        self.cancel_pending();
        let pure_black = self.choice.pure_black;
        let (look, overrides, source_label) = self.settings.update(cx, |settings, cx| {
            settings.set_system_pure_black(pure_black, cx);
            settings.refresh_system_gtk(cx);
            settings.set_theme(ThemeKind::System.id(), cx);
            (
                settings.look(),
                settings.theme_overrides(),
                settings
                    .system_gtk()
                    .map(|gtk| gtk.source_label.clone()),
            )
        });
        Theme::fade(look, &overrides, cx);
        self.status = source_label.map(|label| format!("Following {label}"));
        cx.notify();
    }

    pub fn detect_system_wallpaper(&mut self, cx: &mut Context<Self>) {
        match system_wallpaper() {
            Ok(path) => {
                self.choice.image_path.clear();
                self.last_system_path = Some(path);
                self.status = Some("Using the system wallpaper.".into());
                self.save_choice();
                if self.choice.source.uses_wallpaper() {
                    self.apply(cx);
                    return;
                }
            }
            Err(error) => self.status = Some(format!("System wallpaper unavailable: {error}")),
        }
        cx.notify();
    }

    pub fn apply(&mut self, cx: &mut Context<Self>) {
        if self.choice.source.is_system() {
            self.apply_system(cx);
            return;
        }
        self.generation = self.generation.wrapping_add(1);
        let run_id = self.generation;
        self.busy = true;
        self.status = Some("Updating palette…".into());
        let choice = self.choice.clone();
        let paths = self.paths.clone();
        cx.notify();

        self.apply_task = Some(cx.spawn(async move |this, cx| {
            let generated = cx
                .background_executor()
                .spawn(async move { generate_offer(&paths, &choice) })
                .await;
            let _ = this.update(cx, |this, cx| {
                if this.generation != run_id {
                    return;
                }
                this.busy = false;
                this.apply_task = None;
                match generated {
                    Ok((offer, source_note)) => {
                        let result = this.settings.update(cx, |settings, cx| {
                            let family = settings.install_theme(&offer, cx)?;
                            match this.choice.mode.as_str() {
                                "dark" => settings.set_theme(format!("{family}/dark"), cx),
                                "light" => settings.set_theme(format!("{family}/light"), cx),
                                _ => {
                                    settings.set_theme_family(&family, cx);
                                }
                            }
                            let look = settings.look();
                            let overrides = settings.theme_overrides();
                            Ok::<_, anyhow::Error>((look, overrides))
                        });
                        match result {
                            Ok((look, overrides)) => {
                                Theme::fade(look, &overrides, cx);
                                match this.persist_choice() {
                                    Ok(()) => this.status = Some(source_note),
                                    Err(error) => {
                                        this.status = Some(format!(
                                            "Theme applied, but settings could not be saved: {error}"
                                        ));
                                    }
                                }
                            }
                            Err(error) => {
                                if this.choice.follow && this.choice.image_path.is_empty() {
                                    this.last_system_path = None;
                                }
                                this.status =
                                    Some(format!("Could not install wallpaper theme: {error:#}"));
                            }
                        }
                    }
                    Err(error) => {
                        if this.choice.follow && this.choice.image_path.is_empty() {
                            this.last_system_path = None;
                        }
                        this.status =
                            Some(format!("Could not generate wallpaper theme: {error:#}"));
                    }
                }
                cx.notify();
            });
        }));
    }

    fn cancel_pending(&mut self) {
        self.generation = self.generation.wrapping_add(1);
        self.apply_task = None;
        self.busy = false;
    }

    // SONATA-THEME: wallpaper preferences live beside Sonata's normal config.
    fn save_choice(&mut self) {
        if let Err(error) = self.persist_choice() {
            self.status = Some(format!("Could not save wallpaper theme settings: {error}"));
        }
    }

    fn persist_choice(&self) -> Result<()> {
        let path = choice_path(&self.paths);
        fs::create_dir_all(&self.paths.config_dir)?;
        let bytes = serde_json::to_vec_pretty(&self.choice)?;
        let temp = path.with_extension("json.tmp");
        fs::write(&temp, bytes)?;
        fs::rename(temp, path)?;
        Ok(())
    }

    pub fn start_follow(&mut self, cx: &mut Context<Self>) {
        if self.watcher.is_some() {
            return;
        }
        self.watcher = Some(cx.spawn(async move |this, cx| loop {
            cx.background_executor().timer(Duration::from_secs(5)).await;
            let should_follow = this
                .read_with(cx, |this, _| {
                    this.choice.follow
                        && this.choice.source.uses_wallpaper()
                        && this.choice.image_path.is_empty()
                })
                .unwrap_or(false);
            if !should_follow {
                continue;
            }
            let path = cx
                .background_executor()
                .spawn(async { system_wallpaper() })
                .await
                .ok();
            let Some(path) = path else { continue };
            let (changed, busy) = this
                .read_with(cx, |this, _| {
                    (
                        this.last_system_path.as_deref() != Some(path.as_str()),
                        this.busy,
                    )
                })
                .unwrap_or((false, true));
            if changed && !busy {
                let _ = this.update(cx, |this, cx| {
                    if !this.busy {
                        this.last_system_path = Some(path);
                        this.apply(cx);
                    }
                });
            }
        }));
    }
}

fn choice_path(paths: &sonata_core::paths::CorePaths) -> PathBuf {
    paths.config_dir.join("wallpaper-theme.json")
}

fn load_choice(paths: &sonata_core::paths::CorePaths) -> WallpaperChoice {
    fs::read(choice_path(paths))
        .ok()
        .and_then(|bytes| serde_json::from_slice(&bytes).ok())
        .unwrap_or_default()
}

/// Detects the active wallpaper across common Linux desktop tools (no single-tool lock-in).
fn system_wallpaper() -> Result<String> {
    for tool in ["swww", "awww"] {
        if let Ok(output) = Command::new(tool).arg("query").output()
            && output.status.success()
            && let Some(path) = parse_swww_path(&String::from_utf8_lossy(&output.stdout))
        {
            return Ok(path);
        }
    }
    if let Ok(output) = Command::new("hyprctl")
        .args(["hyprpaper", "listactive"])
        .output()
        && output.status.success()
        && let Some(path) = parse_hyprpaper_path(&String::from_utf8_lossy(&output.stdout))
    {
        return Ok(path);
    }
    for key in ["picture-uri-dark", "picture-uri"] {
        if let Ok(output) = Command::new("gsettings")
            .args(["get", "org.gnome.desktop.background", key])
            .output()
            && output.status.success()
            && let Some(path) = parse_gsettings_uri(&String::from_utf8_lossy(&output.stdout))
        {
            return Ok(path);
        }
    }
    if let Some(cache) = dirs::cache_dir()
        && let Ok(raw) = fs::read_to_string(cache.join("wal/wal"))
    {
        let path = raw.trim();
        if !path.is_empty() && Path::new(path).is_file() {
            return Ok(path.to_owned());
        }
    }
    Err(anyhow!(
        "no wallpaper detected (checked swww, awww, hyprpaper, gsettings, and pywal cache)"
    ))
}

fn parse_swww_path(stdout: &str) -> Option<String> {
    stdout.lines().find_map(|line| {
        let (_, rest) = line.split_once("image:")?;
        let path = rest.trim().trim_matches('"');
        (!path.is_empty() && Path::new(path).is_file()).then(|| path.to_owned())
    })
}

fn parse_hyprpaper_path(stdout: &str) -> Option<String> {
    stdout.lines().find_map(|line| {
        let (_, rest) = line.split_once('=')?;
        let path = rest.trim().trim_matches('"');
        (!path.is_empty() && Path::new(path).is_file()).then(|| path.to_owned())
    })
}

fn parse_gsettings_uri(stdout: &str) -> Option<String> {
    let raw = stdout.trim().trim_matches('\'').trim_matches('"');
    let path = raw.strip_prefix("file://").unwrap_or(raw);
    let decoded = percent_decode_path(path);
    (!decoded.is_empty() && Path::new(&decoded).is_file()).then_some(decoded)
}

fn percent_decode_path(input: &str) -> String {
    let bytes = input.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%'
            && i + 2 < bytes.len()
            && let (Some(hi), Some(lo)) = (hex_val(bytes[i + 1]), hex_val(bytes[i + 2]))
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

fn hex_val(b: u8) -> Option<u8> {
    match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        b'A'..=b'F' => Some(b - b'A' + 10),
        _ => None,
    }
}

fn generate_offer(
    paths: &sonata_core::paths::CorePaths,
    choice: &WallpaperChoice,
) -> Result<(ThemeOffer, String)> {
    ensure!(
        SCHEMES.contains(&choice.scheme.as_str()),
        "unknown wallpaper scheme"
    );
    if choice.source == WallpaperSource::Json {
        let json_path = choice.image_path.trim();
        ensure!(!json_path.is_empty(), "enter the path to a theme JSON file");
        let file = Path::new(json_path);
        ensure!(file.is_file(), "theme JSON file does not exist");
        let metadata = fs::metadata(file).context("cannot inspect theme JSON file")?;
        ensure!(
            metadata.len() <= 2 * 1024 * 1024,
            "theme JSON file exceeds 2 MiB"
        );
        let bytes = fs::read(file).context("cannot read theme JSON file")?;
        let (dark, light, note) = parse_theme_json(&bytes, choice.pure_black, "Theme JSON")?;
        let offer = ThemeOffer::generated_wallpaper(dark, light)?;
        return Ok((offer, note));
    }

    let image_path = match choice.image_path.trim() {
        "" => system_wallpaper()?,
        path => path.to_owned(),
    };
    let file = Path::new(&image_path);
    ensure!(file.is_file(), "wallpaper image does not exist");
    let metadata = fs::metadata(file).context("cannot inspect wallpaper image")?;
    ensure!(
        metadata.len() <= 512 * 1024 * 1024,
        "wallpaper image exceeds 512 MiB"
    );
    let bytes = fs::read(file).context("cannot read wallpaper image")?;
    let hash = Sha256::digest(&bytes)
        .iter()
        .map(|byte| format!("{byte:02x}"))
        .collect::<String>();
    let (dark, light, note) = cached_palettes(paths, file, &bytes, &hash, choice)?;
    let offer = ThemeOffer::generated_wallpaper(dark, light)?;
    Ok((offer, note))
}

fn cached_palettes(
    paths: &sonata_core::paths::CorePaths,
    image_path: &Path,
    image_bytes: &[u8],
    hash: &str,
    choice: &WallpaperChoice,
) -> Result<(ThemeOverrides, ThemeOverrides, String)> {
    let cache = paths.cache_dir.join("wallpaper-palettes");
    fs::create_dir_all(&cache).context("cannot create wallpaper palette cache")?;
    let stem = format!(
        "{CACHE_VERSION}-{}-{hash}-{}-{}",
        choice.source.id(),
        choice.scheme,
        choice.pure_black
    );
    let dark_path = cache.join(format!("{stem}-dark.json"));
    let light_path = cache.join(format!("{stem}-light.json"));
    let note_path = cache.join(format!("{stem}-source.txt"));
    if let (Ok(dark), Ok(light)) = (fs::read(&dark_path), fs::read(&light_path))
        && let (Ok(dark), Ok(light)) =
            (serde_json::from_slice(&dark), serde_json::from_slice(&light))
        && let Ok(note) = fs::read_to_string(&note_path)
    {
        return Ok((dark, light, note));
    }

    let result = match choice.source {
        WallpaperSource::Builtin => {
            builtin_palettes(image_bytes, &choice.scheme, choice.pure_black)?
        }
        WallpaperSource::Matugen => matugen_palettes(image_path, &choice.scheme, choice.pure_black)
            .or_else(|err| {
                let mut res = builtin_palettes(image_bytes, &choice.scheme, choice.pure_black)?;
                res.2 = format!(
                    "Matugen unavailable ({err}); used built-in ({}).",
                    choice.scheme
                );
                Ok::<_, anyhow::Error>(res)
            })?,
        WallpaperSource::Wallust => wallust_palettes(image_path, choice.pure_black).or_else(|err| {
            let mut res = builtin_palettes(image_bytes, &choice.scheme, choice.pure_black)?;
            res.2 = format!(
                "Wallust unavailable ({err}); used built-in ({}).",
                choice.scheme
            );
            Ok::<_, anyhow::Error>(res)
        })?,
        WallpaperSource::Pywal => pywal_palettes(image_path, choice.pure_black).or_else(|err| {
            let mut res = builtin_palettes(image_bytes, &choice.scheme, choice.pure_black)?;
            res.2 = format!(
                "Pywal unavailable ({err}); used built-in ({}).",
                choice.scheme
            );
            Ok::<_, anyhow::Error>(res)
        })?,
        WallpaperSource::System | WallpaperSource::Json => {
            unreachable!("system and json sources handled before image loading")
        }
    };
    write_cache(&dark_path, &result.0)?;
    write_cache(&light_path, &result.1)?;
    fs::write(note_path, &result.2).context("cannot cache wallpaper palette source")?;
    Ok(result)
}

fn write_cache(path: &Path, value: &ThemeOverrides) -> Result<()> {
    let temp = path.with_extension("json.tmp");
    fs::write(&temp, serde_json::to_vec(value)?)?;
    fs::rename(temp, path)?;
    Ok(())
}

fn matugen_palettes(
    image_path: &Path,
    scheme: &str,
    pure_black: bool,
) -> Result<(ThemeOverrides, ThemeOverrides, String)> {
    let matugen_type = match scheme {
        "m3-content" => "scheme-content",
        "m3-fruit-salad" => "scheme-fruit-salad",
        "m3-rainbow" => "scheme-rainbow",
        "m3-monochrome" => "scheme-monochrome",
        "vibrant" => "scheme-vibrant",
        "faithful" => "scheme-fidelity",
        "soft" | "muted" => "scheme-neutral",
        "dysfunctional" => "scheme-expressive",
        _ => "scheme-tonal-spot",
    };
    let output = Command::new("matugen")
        .args(["image"])
        .arg(image_path)
        .args(["-t", matugen_type, "-j", "hex"])
        .output()
        .context("matugen command is unavailable")?;
    ensure!(output.status.success(), "matugen could not generate a palette");
    ensure!(
        output.stdout.len() <= 1024 * 1024,
        "matugen palette output exceeds 1 MiB"
    );
    parse_theme_json(
        &output.stdout,
        pure_black,
        &format!("Matugen ({matugen_type})"),
    )
}

fn wallust_palettes(
    image_path: &Path,
    pure_black: bool,
) -> Result<(ThemeOverrides, ThemeOverrides, String)> {
    let output = Command::new("wallust")
        .args(["run", "-q", "-s"])
        .arg(image_path)
        .output()
        .context("wallust command is unavailable")?;
    ensure!(output.status.success(), "wallust could not generate a palette");
    let cache = dirs::cache_dir().context("no cache directory")?;
    let wal_dir = cache.join("wallust");
    let candidate = [wal_dir.join("colors.json"), cache.join("wal/colors.json")]
        .into_iter()
        .find(|path| path.is_file())
        .context("wallust did not produce a colors.json file")?;
    let bytes = fs::read(candidate).context("cannot read wallust colors.json")?;
    parse_theme_json(&bytes, pure_black, "Wallust")
}

fn pywal_palettes(
    image_path: &Path,
    pure_black: bool,
) -> Result<(ThemeOverrides, ThemeOverrides, String)> {
    let output = Command::new("wal")
        .args(["-n", "-s", "-t", "-e", "-q", "-i"])
        .arg(image_path)
        .output()
        .context("wal (pywal) command is unavailable")?;
    ensure!(output.status.success(), "pywal could not generate a palette");
    let cache = dirs::cache_dir().context("no cache directory")?;
    let colors = cache.join("wal/colors.json");
    let bytes = fs::read(&colors).context("cannot read ~/.cache/wal/colors.json")?;
    parse_theme_json(&bytes, pure_black, "Pywal")
}

/// Parses Material (`dark`/`light` token maps), Matugen (`colors.dark`/`colors.light`), or
/// Pywal/Wallust (`special` + `colors.color0..color15`) JSON theme files.
fn parse_theme_json(
    bytes: &[u8],
    pure_black: bool,
    source_label: &str,
) -> Result<(ThemeOverrides, ThemeOverrides, String)> {
    let value: serde_json::Value =
        serde_json::from_slice(bytes).context("invalid palette JSON")?;

    // Format 1: { "dark": { "background": "#..." }, "light": { ... } }
    if let (Some(dark_obj), Some(light_obj)) = (value.get("dark"), value.get("light")) {
        let dark = map_tokens(dark_obj, pure_black)?;
        let light = map_tokens(light_obj, false)?;
        return Ok((dark, light, format!("Palette loaded from {source_label}.")));
    }

    // Format 2: Matugen `{ "colors": { "dark": { ... }, "light": { ... } } }`
    if let Some(colors) = value.get("colors")
        && let (Some(dark_obj), Some(light_obj)) = (colors.get("dark"), colors.get("light"))
    {
        let dark = map_tokens(dark_obj, pure_black)?;
        let light = map_tokens(light_obj, false)?;
        return Ok((dark, light, format!("Palette loaded from {source_label}.")));
    }

    // Format 3: Pywal / Wallust `{ "special": { "background", "foreground" }, "colors": { "color0".."color15" } }`
    if let (Some(special), Some(colors)) = (value.get("special"), value.get("colors")) {
        let (dark, light) = map_pywal_tokens(special, colors, pure_black)?;
        return Ok((dark, light, format!("Palette loaded from {source_label}.")));
    }

    Err(anyhow!(
        "unsupported theme JSON schema (expected dark/light Material tokens or pywal special/colors)"
    ))
}

fn append_alpha(color: &str, alpha_hex: &str) -> String {
    let trimmed = color.trim().strip_prefix('#').unwrap_or_else(|| color.trim());
    if trimmed.len() == 6 && trimmed.bytes().all(|b| b.is_ascii_hexdigit()) {
        format!("#{trimmed}{alpha_hex}")
    } else if trimmed.len() == 8 && trimmed.bytes().all(|b| b.is_ascii_hexdigit()) {
        format!("#{}{alpha_hex}", &trimmed[..6])
    } else {
        color.to_owned()
    }
}

fn map_tokens(tokens: &serde_json::Value, pure_black: bool) -> Result<ThemeOverrides> {
    let token = |name: &str| -> Result<String> {
        let entry = tokens
            .get(name)
            .ok_or_else(|| anyhow!("palette is missing {name}"))?;
        let hex = entry
            .as_str()
            .or_else(|| entry.get("color").and_then(serde_json::Value::as_str))
            .ok_or_else(|| anyhow!("palette token {name} is not a hex string"))?;
        Ok(hex.to_owned())
    };
    let background = if pure_black {
        "#000000".into()
    } else {
        token("background")?
    };
    let foreground = token("on_background")?;
    let border = token("outline_variant")?;
    let surface_low = token("surface_container_low").unwrap_or_else(|_| background.clone());
    let surface = token("surface_container").unwrap_or_else(|_| surface_low.clone());
    let on_surface = token("on_surface").unwrap_or_else(|_| foreground.clone());
    let on_surface_variant =
        token("on_surface_variant").unwrap_or_else(|_| on_surface.clone());
    let surface_high = token("surface_container_high").unwrap_or_else(|_| surface.clone());
    let surface_highest =
        token("surface_container_highest").unwrap_or_else(|_| surface_high.clone());
    let primary = token("primary")?;
    let on_primary = token("on_primary").unwrap_or_else(|_| background.clone());
    let primary_container = token("primary_container").unwrap_or_else(|_| primary.clone());
    let error = token("error").unwrap_or_else(|_| "#e5484d".into());
    let on_error = token("on_error").unwrap_or_else(|_| "#fafafa".into());
    let tertiary = token("tertiary").unwrap_or_else(|_| primary.clone());
    let secondary = token("secondary").unwrap_or_else(|_| primary.clone());
    let sidebar = if pure_black {
        "#000000".into()
    } else {
        token("surface").unwrap_or_else(|_| background.clone())
    };

    Ok(ThemeOverrides {
        background: Some(background),
        foreground: Some(foreground.clone()),
        border: Some(border.clone()),
        muted: Some(surface_low),
        overlay: Some(OVERLAY_SCRIM.into()),
        overlay_foreground: Some(OVERLAY_FG.into()),
        muted_foreground: Some(on_surface_variant.clone()),
        secondary: Some(surface_high.clone()),
        secondary_hover: Some(append_alpha(&surface_highest, "88")),
        secondary_active: Some(append_alpha(&surface_highest, "a6")),
        primary: Some(primary.clone()),
        primary_foreground: Some(on_primary),
        primary_hover: Some(append_alpha(&primary_container, "d9")),
        danger: Some(error.clone()),
        danger_foreground: Some(on_error),
        danger_hover: Some(append_alpha(&error, "d9")),
        popover: Some(surface),
        popover_foreground: Some(on_surface),
        progress_bar: Some(primary.clone()),
        selection: Some(primary.clone()),
        sidebar: Some(sidebar),
        sidebar_accent: Some(append_alpha(&primary, "38")),
        sidebar_border: Some(border.clone()),
        title_bar_border: Some(border.clone()),
        table_head: Some(append_alpha(&surface_high, "d9")),
        table_head_foreground: Some(on_surface_variant),
        table_row_border: Some(append_alpha(&border, "80")),
        table_hover: Some(append_alpha(&foreground, "14")),
        table_active: Some(append_alpha(&primary, "33")),
        table_active_border: Some(primary),
        status_error: Some(error),
        status_success: Some(tertiary.clone()),
        status_warning: Some(tertiary),
        status_info: Some(secondary),
        ..ThemeOverrides::default()
    })
}

fn map_pywal_tokens(
    special: &serde_json::Value,
    colors: &serde_json::Value,
    pure_black: bool,
) -> Result<(ThemeOverrides, ThemeOverrides)> {
    let pick = |obj: &serde_json::Value, key: &str| -> Option<String> {
        obj.get(key)
            .and_then(serde_json::Value::as_str)
            .map(str::to_owned)
    };
    let bg = pick(special, "background")
        .or_else(|| pick(colors, "color0"))
        .context("pywal palette missing background/color0")?;
    let fg = pick(special, "foreground")
        .or_else(|| pick(colors, "color15"))
        .context("pywal palette missing foreground/color15")?;
    let accent = pick(colors, "color4")
        .or_else(|| pick(colors, "color6"))
        .or_else(|| pick(special, "cursor"))
        .unwrap_or_else(|| fg.clone());
    let alt_accent = pick(colors, "color2").unwrap_or_else(|| accent.clone());
    let warning = pick(colors, "color3").unwrap_or_else(|| accent.clone());
    let error = pick(colors, "color1").unwrap_or_else(|| "#ef4444".into());
    let border = pick(colors, "color8").unwrap_or_else(|| bg.clone());
    let muted_fg = pick(colors, "color7").unwrap_or_else(|| fg.clone());
    let surface = pick(colors, "color0").unwrap_or_else(|| bg.clone());

    let dark_bg = if pure_black {
        "#000000".into()
    } else {
        bg
    };
    let dark = ThemeOverrides {
        background: Some(dark_bg.clone()),
        foreground: Some(fg.clone()),
        border: Some(border.clone()),
        muted: Some(surface.clone()),
        overlay: Some(OVERLAY_SCRIM.into()),
        overlay_foreground: Some(OVERLAY_FG.into()),
        muted_foreground: Some(muted_fg.clone()),
        secondary: Some(border.clone()),
        secondary_hover: Some(append_alpha(&border, "88")),
        secondary_active: Some(append_alpha(&border, "a6")),
        primary: Some(accent.clone()),
        primary_foreground: Some(dark_bg.clone()),
        primary_hover: Some(append_alpha(&alt_accent, "d9")),
        danger: Some(error.clone()),
        danger_foreground: Some(dark_bg.clone()),
        danger_hover: Some(append_alpha(&error, "d9")),
        popover: Some(surface.clone()),
        popover_foreground: Some(fg.clone()),
        progress_bar: Some(accent.clone()),
        selection: Some(accent.clone()),
        sidebar: Some(dark_bg),
        sidebar_accent: Some(append_alpha(&accent, "38")),
        sidebar_border: Some(border.clone()),
        title_bar_border: Some(border.clone()),
        table_head: Some(append_alpha(&surface, "d9")),
        table_head_foreground: Some(muted_fg),
        table_row_border: Some(append_alpha(&border, "80")),
        table_hover: Some(append_alpha(&fg, "14")),
        table_active: Some(append_alpha(&accent, "33")),
        table_active_border: Some(accent.clone()),
        status_error: Some(error),
        status_success: Some(alt_accent),
        status_warning: Some(warning),
        status_info: Some(accent),
        ..ThemeOverrides::default()
    };

    // Light variant derives from the same accent color using Material Faithful HCT so light mode stays legible.
    let light = match parse_hex_rgb(&dark.primary.clone().unwrap_or_default()) {
        Some(rgb) => material_theme(<Hct as From<Rgb>>::from(rgb), "faithful", false, false),
        None => dark.clone(),
    };
    Ok((dark, light))
}

fn parse_hex_rgb(hex: &str) -> Option<Rgb> {
    let trimmed = hex.trim().strip_prefix('#')?;
    if trimmed.len() != 6 {
        return None;
    }
    let r = u8::from_str_radix(&trimmed[0..2], 16).ok()?;
    let g = u8::from_str_radix(&trimmed[2..4], 16).ok()?;
    let b = u8::from_str_radix(&trimmed[4..6], 16).ok()?;
    Some(Rgb::new(r, g, b))
}

fn builtin_palettes(
    image_bytes: &[u8],
    scheme_id: &str,
    pure_black: bool,
) -> Result<(ThemeOverrides, ThemeOverrides, String)> {
    let mut reader = ImageReader::new(std::io::Cursor::new(image_bytes))
        .with_guessed_format()
        .context("cannot identify wallpaper format")?;
    let mut limits = image::Limits::default();
    limits.max_image_width = Some(20_000);
    limits.max_image_height = Some(20_000);
    limits.max_alloc = Some(256 * 1024 * 1024);
    reader.limits(limits);
    let image = reader
        .decode()
        .context("cannot decode wallpaper image")?
        .resize(96, 96, image::imageops::FilterType::Triangle)
        .to_rgb8();
    let pixels: Vec<Rgb> = image.pixels().map(|p| Rgb::new(p[0], p[1], p[2])).collect();
    let quantized = QuantizerCelebi::quantize(&pixels, 16);
    let seed = quantized
        .color_to_count
        .iter()
        .max_by_key(|(_, count)| *count)
        .map(|(color, _)| *color)
        .context("wallpaper contains no usable colors")?;
    let source = <Hct as From<Rgb>>::from(seed);
    let dark = material_theme(source, scheme_id, true, pure_black);
    let light = material_theme(source, scheme_id, false, false);
    Ok((
        dark,
        light,
        format!("Generated palette with built-in HCT engine ({scheme_id})."),
    ))
}

fn material_theme(source: Hct, scheme_id: &str, dark: bool, pure_black: bool) -> ThemeOverrides {
    let scheme = match scheme_id {
        "m3-content" => SchemeContent::new(source, dark, Some(0.)).scheme,
        "m3-fruit-salad" => SchemeFruitSalad::new(source, dark, Some(0.)).scheme,
        "m3-rainbow" => SchemeRainbow::new(source, dark, Some(0.)).scheme,
        "m3-monochrome" => SchemeMonochrome::new(source, dark, Some(0.)).scheme,
        "vibrant" => SchemeVibrant::new(source, dark, Some(0.)).scheme,
        "faithful" => SchemeFidelity::new(source, dark, Some(0.)).scheme,
        "soft" | "muted" => SchemeNeutral::new(source, dark, Some(0.)).scheme,
        "dysfunctional" => SchemeExpressive::new(source, dark, Some(0.)).scheme,
        _ => SchemeTonalSpot::new(source, dark, Some(0.)).scheme,
    };
    let tone = |palette: &material_colors::palette::TonalPalette, amount| {
        let rgb = palette.tone(amount);
        format!("#{:02x}{:02x}{:02x}", rgb.red, rgb.green, rgb.blue)
    };
    let (accent, accent_on, container, text, surface, surface_high, surface_low, outline) =
        match dark {
            true => (80, 20, 30, 90, 6, 12, 4, 60),
            false => (40, 100, 90, 10, 99, 95, 98, 50),
        };
    let background = if dark && pure_black {
        "#000000".into()
    } else {
        tone(&scheme.neutral_palette, surface)
    };
    let foreground = tone(&scheme.neutral_palette, text);
    let muted_foreground = tone(
        &scheme.neutral_variant_palette,
        if dark { 80 } else { 30 },
    );
    let border = tone(&scheme.neutral_variant_palette, outline);
    let surface_hi = tone(&scheme.neutral_palette, surface_high);
    let primary = tone(&scheme.primary_palette, accent);
    let primary_container = tone(&scheme.primary_palette, container);
    let error = if dark { "#e5484d" } else { "#dc2626" }.to_owned();
    let success = if dark { "#4ade80" } else { "#16a34a" }.to_owned();
    let warning = if dark { "#fbbf24" } else { "#d97706" }.to_owned();
    let info = tone(&scheme.secondary_palette, accent);

    ThemeOverrides {
        background: Some(background.clone()),
        foreground: Some(foreground.clone()),
        border: Some(border.clone()),
        muted: Some(tone(&scheme.neutral_palette, surface_low)),
        overlay: Some(OVERLAY_SCRIM.into()),
        overlay_foreground: Some(OVERLAY_FG.into()),
        muted_foreground: Some(muted_foreground.clone()),
        secondary: Some(surface_hi.clone()),
        secondary_hover: Some(append_alpha(
            &tone(&scheme.neutral_palette, if dark { 18 } else { 92 }),
            "88",
        )),
        secondary_active: Some(append_alpha(
            &tone(&scheme.neutral_palette, if dark { 22 } else { 88 }),
            "a6",
        )),
        primary: Some(primary.clone()),
        primary_foreground: Some(tone(&scheme.primary_palette, accent_on)),
        primary_hover: Some(append_alpha(&primary_container, "d9")),
        danger: Some(error.clone()),
        danger_foreground: Some("#fafafa".into()),
        danger_hover: Some(append_alpha(&error, "d9")),
        popover: Some(surface_hi.clone()),
        popover_foreground: Some(foreground.clone()),
        progress_bar: Some(primary.clone()),
        selection: Some(primary.clone()),
        sidebar: Some(background),
        sidebar_accent: Some(append_alpha(&primary, "38")),
        sidebar_border: Some(border.clone()),
        title_bar_border: Some(border.clone()),
        table_head: Some(append_alpha(&surface_hi, "d9")),
        table_head_foreground: Some(muted_foreground),
        table_row_border: Some(append_alpha(&border, "80")),
        table_hover: Some(append_alpha(&foreground, "14")),
        table_active: Some(append_alpha(&primary, "33")),
        table_active_border: Some(primary),
        status_error: Some(error),
        status_success: Some(success),
        status_warning: Some(warning),
        status_info: Some(info),
        ..ThemeOverrides::default()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn old_wallpaper_choice_defaults_to_system_source_and_migrates_noctalia() {
        let legacy = br#"{"image_path":"/tmp/wall.png","scheme":"faithful","mode":"dark"}"#;
        let choice: WallpaperChoice = serde_json::from_slice(legacy).unwrap();
        assert_eq!(choice.source, WallpaperSource::System);
        assert_eq!(choice.scheme, "faithful");
        assert_eq!(choice.mode, "dark");

        let noctalia = br#"{"source":"noctalia","scheme":"faithful","mode":"auto"}"#;
        let migrated: WallpaperChoice = serde_json::from_slice(noctalia).unwrap();
        assert_eq!(migrated.source, WallpaperSource::System);
    }

    #[test]
    fn wallpaper_sources_start_with_system_and_omit_noctalia() {
        assert_eq!(WallpaperSource::ALL[0], WallpaperSource::System);
        assert!(WallpaperSource::ALL.iter().all(|s| s.id() != "noctalia"));
    }

    #[test]
    fn parses_material_dark_light_json_and_pure_black() {
        let json = br##"{
            "dark": {
                "background": "#101014",
                "on_background": "#f1f1f5",
                "outline_variant": "#33333d",
                "primary": "#e46780"
            },
            "light": {
                "background": "#fafafe",
                "on_background": "#18181f",
                "outline_variant": "#d0d0d8",
                "primary": "#9c2f47"
            }
        }"##;
        let (dark, light, _) = parse_theme_json(json, true, "test").unwrap();
        assert_eq!(dark.background.as_deref(), Some("#000000"));
        assert_eq!(dark.primary.as_deref(), Some("#e46780"));
        assert_eq!(dark.overlay.as_deref(), Some(OVERLAY_SCRIM));
        assert_eq!(dark.sidebar_accent.as_deref(), Some("#e4678038"));
        assert_eq!(dark.invalid_color(), None);
        assert_eq!(light.background.as_deref(), Some("#fafafe"));
        assert_eq!(light.invalid_color(), None);
    }

    #[test]
    fn parses_matugen_nested_colors_and_pywal_format() {
        let matugen = br##"{
            "colors": {
                "dark": { "background": { "color": "#111111" }, "on_background": { "color": "#eeeeee" }, "outline_variant": { "color": "#222222" }, "primary": { "color": "#88aaff" } },
                "light": { "background": { "color": "#fafafa" }, "on_background": { "color": "#111111" }, "outline_variant": { "color": "#cccccc" }, "primary": { "color": "#2244aa" } }
            }
        }"##;
        let (dark, light, _) = parse_theme_json(matugen, false, "matugen").unwrap();
        assert_eq!(dark.primary.as_deref(), Some("#88aaff"));
        assert_eq!(dark.overlay.as_deref(), Some(OVERLAY_SCRIM));
        assert_eq!(dark.invalid_color(), None);
        assert_eq!(light.invalid_color(), None);

        let pywal = br##"{
            "special": { "background": "#1a1b26", "foreground": "#c0caf5", "cursor": "#7aa2f7" },
            "colors": { "color0": "#15161e", "color1": "#f7768e", "color2": "#9ece6a", "color4": "#7aa2f7", "color7": "#a9b1d6", "color8": "#414868" }
        }"##;
        let (dark, light, _) = parse_theme_json(pywal, false, "pywal").unwrap();
        assert_eq!(dark.background.as_deref(), Some("#1a1b26"));
        assert_eq!(dark.primary.as_deref(), Some("#7aa2f7"));
        assert_eq!(dark.overlay.as_deref(), Some(OVERLAY_SCRIM));
        assert_eq!(dark.invalid_color(), None);
        assert!(light.background.is_some());
        assert_eq!(light.invalid_color(), None);
    }

    #[test]
    fn builtin_faithful_scheme_sets_pure_black_background_and_valid_tokens() {
        let hct = <Hct as From<Rgb>>::from(Rgb::new(186, 126, 138));
        let dark = material_theme(hct, "faithful", true, true);
        let light = material_theme(hct, "faithful", false, false);
        assert_eq!(dark.background.as_deref(), Some("#000000"));
        assert_eq!(dark.overlay.as_deref(), Some(OVERLAY_SCRIM));
        assert!(dark.primary.is_some());
        assert!(dark.primary.as_deref().is_some_and(|c| c.starts_with('#')));
        assert_eq!(dark.invalid_color(), None);
        assert_ne!(light.background.as_deref(), Some("#000000"));
        assert!(
            light
                .background
                .as_deref()
                .is_some_and(|c| c.starts_with('#'))
        );
        assert_eq!(light.invalid_color(), None);
    }

    #[test]
    fn percent_decode_handles_spaces() {
        assert_eq!(percent_decode_path("/tmp/my%20wall.png"), "/tmp/my wall.png");
    }
}
