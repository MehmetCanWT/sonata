---
version: alpha
name: Sonata Signature — Atmospheric Obsidian & Luminous Glass
description: Unified cross-platform design system for Sonata across Android, Desktop (GPUI), and TUI. Deep acoustic night surfaces, frosted crystalline glass layers with specular refraction rims, and artwork-reactive hue-shifted ice-cyan to aurora-violet luminous energy.
colors:
  primary: "#6CE5FF"
  on-primary: "#041520"
  primary-container: "#123348"
  secondary: "#7C9BFF"
  tertiary: "#B68CFF"
  success: "#3EE69C"
  warning: "#FFC257"
  error: "#FF6B7A"
  dark:
    surface-lowest: "#060910"
    surface: "#0A0E17"
    surface-low: "#0E1420"
    surface-container: "#131B2B"
    surface-high: "#1A2438"
    surface-highest: "#222F47"
    on-surface: "#F0F4FC"
    on-surface-variant: "#9AA8C2"
    outline: "#2A3750"
    outline-variant: "#1B2436"
    primary: "#6CE5FF"
    on-primary: "#041520"
    primary-container: "#123348"
    secondary: "#7C9BFF"
    tertiary: "#B68CFF"
    success: "#3EE69C"
    warning: "#FFC257"
    error: "#FF6B7A"
  light:
    surface-lowest: "#FFFFFF"
    surface: "#F4F7FC"
    surface-low: "#EBF0F8"
    surface-container: "#FFFFFF"
    surface-high: "#E2E9F5"
    surface-highest: "#D5DFEE"
    on-surface: "#0D1320"
    on-surface-variant: "#4B5872"
    outline: "#C5D0E3"
    outline-variant: "#DCE3F0"
    primary: "#00688C"
    on-primary: "#FFFFFF"
    primary-container: "#D4F1FC"
    secondary: "#3258D6"
    tertiary: "#6D3FD6"
    success: "#0F7B4E"
    warning: "#A66200"
    error: "#C92A3E"
typography:
  display-lg:
    fontFamily: Plus Jakarta Sans
    fontSize: 34px
    fontWeight: 800
    lineHeight: 1.15
    letterSpacing: -0.03em
  headline-md:
    fontFamily: Plus Jakarta Sans
    fontSize: 22px
    fontWeight: 700
    lineHeight: 1.25
    letterSpacing: -0.02em
  title-md:
    fontFamily: Plus Jakarta Sans
    fontSize: 16px
    fontWeight: 600
    lineHeight: 1.35
    letterSpacing: 0em
  body-lg:
    fontFamily: Plus Jakarta Sans
    fontSize: 15px
    fontWeight: 400
    lineHeight: 1.47
    letterSpacing: 0em
  body-md:
    fontFamily: Plus Jakarta Sans
    fontSize: 13.5px
    fontWeight: 400
    lineHeight: 1.41
    letterSpacing: 0em
  label-md:
    fontFamily: Plus Jakarta Sans
    fontSize: 12px
    fontWeight: 600
    lineHeight: 1.33
    letterSpacing: 0.015em
    fontFeature: "'tnum' 1"
  label-sm:
    fontFamily: Plus Jakarta Sans
    fontSize: 11px
    fontWeight: 500
    lineHeight: 1.27
    letterSpacing: 0.02em
    fontFeature: "'tnum' 1"
rounded:
  xs: 4px
  sm: 8px
  md: 12px
  lg: 14px
  xl: 22px
  full: 9999px
spacing:
  unit: 8px
  xs: 4px
  sm: 8px
  md: 16px
  lg: 24px
  xl: 32px
  gutter: 16px
  card-gap: 12px
  glass-padding: 16px
motion:
  snappy:
    duration: 160ms
    delay: 0ms
    timingFunction: cubic-bezier(0.22, 1, 0.36, 1)
  standard:
    duration: 220ms
    delay: 0ms
    timingFunction: cubic-bezier(0.22, 1, 0.36, 1)
  ambient:
    duration: 320ms
    delay: 0ms
    timingFunction: cubic-bezier(0.22, 1, 0.36, 1)
components:
  glass-bar:
    backgroundColor: rgba(14, 20, 32, 0.56)
    borderColor: rgba(220, 238, 255, 0.16)
    rounded: "{rounded.full}"
    padding: "{spacing.sm}"
  glass-card:
    backgroundColor: "{colors.dark.surface-container}"
    borderColor: "{colors.dark.outline-variant}"
    rounded: "{rounded.lg}"
    padding: "{spacing.md}"
  button-primary:
    backgroundColor: "{colors.dark.primary}"
    textColor: "{colors.dark.on-primary}"
    rounded: "{rounded.md}"
    typography: "{typography.label-md}"
  player-bar:
    backgroundColor: "{colors.dark.surface-low}"
    borderTopColor: "{colors.dark.outline-variant}"
    accentColor: "{colors.dark.primary}"
  tui-pane:
    backgroundColor: "#0D1320"
    borderColor: "#1E2B42"
    activeBorderColor: "#6CE5FF"
---

# Sonata Signature — Atmospheric Obsidian & Luminous Glass

## Overview

Sonata Signature is an acoustic-first design system uniting **Android (Jetpack Compose)**, **Desktop (GPUI)**, and **TUI (Ratatui)** under a single calm, high-contrast visual language. On Android, Sonata ships three distinct, first-class themes sharing WCAG AA (`>= 4.5:1`) contrast verification, `48dp` interactive touch targets, tabular numerals (`tnum`), and centralized `SonataMotion` curves:

- **Sonata Signature (Default — Atmospheric Obsidian & Luminous Glass):** Deep acoustic obsidian night surfaces recede behind album artwork and live synchronized lyrics, paired with toggleable frosted crystalline Liquid Glass chrome (`sonataSpecularRim`) and hue-shifted luminous ice-cyan energy.
- **Material 3 Expressive (Tonal Material You + Toggleable Liquid Glass):** Authentic Material 3 architecture (`64×32dp` `secondaryContainer` active pill navigation, tonal `Surface`/`Card` hierarchy, `FilledTonalIconButton`, `Material3ExpressiveShapes` wired into `MaterialTheme.shapes`, Android 12+ wallpaper dynamic color and WCAG-verified custom palettes across 5 styles, wavy progress scrubber, and morphing Play/Pause transport) that honors the user's Liquid Glass toggle (`LocalLiquidGlassEnabled`) — layering floating `adaptiveLiquidGlass` chrome when enabled and falling back to pure opaque tonal Material 3 (`NavigationBar` + `NavigationBarItem` + tonal `Surface`) when disabled.
- **Crimson Reliquary (Gothic Velvet Editorial):** Deep crimson-velvet surfaces paired with antique editorial serif typography, warm gold-and-garnet accents, `0.5dp` antique filigree hairlines, and toggleable `sonataSpecularRim` floating Crimson Liquid Glass bars.

Desktop and TUI presets — **Catppuccin**, **Rosé Pine**, **Gruvbox**, **Tokyo Night**, **Nord**, and **Dracula** — remain supported as first-class themes and inherit the upgraded typography, tabular numerals, spacing, contrast floor, and chrome polish.

## Colors

Instead of flat monochrome charcoal, Sonata uses cool acoustic obsidian neutrals paired with hand-tuned hue-shifted luminous accents that curve naturally from **Ice-Cyan (`#6CE5FF`)** into **Cobalt-Periwinkle (`#7C9BFF`)** and **Aurora-Violet (`#B68CFF`)**. In Daylight mode, surfaces shift to crisp atmospheric mist (`#F4F7FC`) anchored by deep marine ink (`#0D1320`) and high-contrast marine cyan (`#00688C`).

- Every foreground/background text pairing meets or exceeds **WCAG AA 4.5:1**.
- Semantic tones are exposed directly on Android `LunariaThemeTokens` (`success`, `warning`, `destructive`) with safe light/dark defaults for all presets: **Success (`#3EE69C` / `#0F7B4E`)** for lossless delivery and cached downloads, **Warning (`#FFC257` / `#A66200`)** for active Automix/ReplayGain stages, and **Error (`#FF6B7A` / `#C92A3E`)** for destructive actions and failures.
- Artwork-reactive tinting, mesh gradient fallbacks (`#0E1420`, `#1A2438`, `#060910`, `#123348`), blurred backdrop fallbacks (`#0A0E17`), and collage/replay card washes use deep obsidian-to-luminous-slate depth tones rather than flat charcoal grays, preserving secondary text contrast.

## Typography

- **Android:** `Plus Jakarta Sans` (bundled Open-Source `sonata_sans_*` weights Regular through ExtraBold). Display headings tighten tracking (`-0.03em`), body copy uses zero tracking (`15sp` / `13.5sp` with `1.41–1.47` leading), and numeric labels (`labelLarge`, `labelMedium`, `labelSmall`) enforce `fontFeatureSettings = "tnum"`.
- **Desktop (GPUI):** System UI sans with clean `Metrics` scaling (`14px` design base, `1.25` leading, `px(26)` content inset, `px(148)` cover art).
- **TUI (Ratatui):** Monospace grid with bold active titles, `▸` playing indicators, luminous `▎` active lyric marker, and crisp muted secondary columns (`#8C9BB5` dark / `#4B5872` light).

## Layout

- **Base grid:** `8px` spatial unit (`4px` micro-step), generous `16px` page gutters on mobile and `26px` insets on desktop.
- **Cage-free hierarchy:** Prefer open whitespace, tonal surface shifts, and single `0.5dp–1px` hairlines over nested box-in-box borders.
- **Android touch targets:** Every interactive navigation and action pill maintains at least `48×48dp` hit area.
- **TUI workspace:** Top hairline dock (`Borders::TOP`) replaces the redundant 4-sided rounded cage on the player bar, reclaiming horizontal breathing room while keeping all mouse hitboxes intact.

## Elevation & Depth

- **Surface stack (Dark):** Void (`#060910`) → Canvas (`#0A0E17`) → Panel/Dock (`#0E1420`) → Card (`#131B2B`) → Popover (`#1A2438`) → Hover Lift (`#222F47`).
- **Atmospheric radial wash:** Two subtle corner pools (`#16324A` 36% and `#1B2148` 28% in dark; `#D4F1FC` 55% and `#DDE6FF` 45% in light) prevent pure-flat void feel behind artwork.
- **Liquid Glass (Android):** `10dp` frosted backdrop blur (`20dp` performance frost), `56%` dark / `64%` light tint, and a directional `0.75dp` top-left cool-white specular refraction rim (`sonataSpecularRim`) that fades cleanly across the mid-span into a subtle bottom-right glint on floating `liveBackdrop` bars and pills. Non-backdrop cards and flat fallbacks remain cage-free with `0.5dp` hairline borders (`tokens.settingsDivider` / `tokens.cardStroke` at `65%`).
- **Frosted Glass (Desktop GPUI):** `GLASS_FILL = 0.24`, `GLASS_BLUR = 12px`, `POPOVER_FILL = 0.84`, `BAR_FILL = 0.66`, `BAR_BLUR = 20px`, `BAR_SATURATION = 1.65`.

## Shapes

Consistent organic corner progression across platforms:

- **Controls & inputs:** `8px–12px` (`Subtle` `8px`, `Rounded` `12px`).
- **Cards & album sleeves:** `14px` (Android `cardCornerRadius = 14.dp`, Desktop `cover` rounded concentric to inset).
- **Floating bars & navigation pills:** `22px` or `full` capsule (`9999px`).

## Motion & Micro-interaction

- **Easing:** Crisp deceleration curve `cubic-bezier(0.22, 1, 0.36, 1)` (`SonataMotion.SignatureEasing` on Android) — never `ease-in` or abrupt snaps except when reduced-motion (`LocalReduceAnimation`) is active.
- **Durations:** Centralized in Android `SonataMotion` (`snappySpec` `160ms`, `standardSpec` `220ms`, `ambientSpec` `320ms` for palette and backdrop crossfades), automatically collapsing to `snap()` under reduced motion.
- **TUI animations:** Drift-free frame pacing with `export_now_playing()` decoupled from artwork animation frames; buffered `256 KiB` Kitty APC pre-uploads outside `draw_frame()`.

## Voice & Content Strategy

- Direct, sentence-case UI labels across **EN + TR + RU** catalogs (plus GPUI Fluent locales).
- UI eyebrow and badge labels use clean sentence case with weight/color hierarchy (`11–12sp`, `SemiBold`, `0.1sp` letter spacing) — no forced `.uppercase(...)`, no tracked-out ALL CAPS micro-eyebrows, no decorative numbering prefixes, and no unnecessary bracket noise (`[FLAC]` → clean `FLAC` tint label; ` — ` → ` · `).
- Zero hardcoded sample/fake tracks, artists, or preview telemetry in UI state.

## Components

- **Android Sonata Signature (Home, Now Playing, Track Rows & Mini-Player):** Tight `36sp` (`-1.1sp` tracking) display masthead with active provider subtitle above a responsive 2-column (3-column tablet) frosted bento quick-resume grid (`58dp` cards, flush square artwork, `1.5dp` luminous cyan border + `6dp` glow shadow on the active track); sculptural `22dp`-rounded floating Now Playing plinth (`28dp` elevation, `1dp` diagonal specular refraction rim) above borderless transport controls; active `CompactTrackRow` inside a luminous frosted capsule (`14dp`, `1dp` accent rim `38%`) with `tnum` indices; and `GlassMiniPlayer` with clean Play/Pause in inline mode and a borderless translucent cyan pill fill (`16%`) when expanded.
- **Android Material 3 Expressive:** Shares the exact unified `FloatingTabBar` + `GlassMiniPlayer` bottom chrome (`58dp` expanded / `48dp` inline, full capsule `50%` shape, scroll-collapse inline mode, travelling pill indicator, and `sonataSpecularRim` toggleable Liquid Glass) tinted with Material 3 `colorScheme` tokens (`primary` translucent travelling pill indicator and `surfaceContainer` backdrop). Includes `Material3ExpressiveShapes` (`4/8/12/16/28dp`) wired into `MaterialTheme.shapes`, toggleable glass/tonal top bar controls (`48dp` circles and `56dp` Search Bar pill), `TextButton` (`>= 48dp`) section actions, `48dp`-tall `M3WavyProgressSlider`, dynamic wallpaper & WCAG-verified custom palettes (`Material3Fallback*` and `generateMaterial3ColorScheme`), and a signature `72dp` morphing Play/Pause transport (`22dp` squircle playing ↔ `36dp` circle paused).
- **Android Crimson Reliquary:** Gothic Velvet Editorial layout combining antique serif display typography, `0.5dp` antique filigree hairline framing (`tokens.cardStroke`), the exact unified `FloatingTabBar` + `GlassMiniPlayer` bottom chrome (`58dp` expanded / `48dp` inline, full capsule `50%` shape, scroll-collapse inline mode, travelling pill indicator, and `sonataSpecularRim` toggleable Liquid Glass) tinted with Crimson Velvet tokens, WCAG-verified error/success/warning semantic tokens, `SonataMotion` transitions, and `>= 48dp` interactive hit targets across Home, Explore, Library, Detail, Artist, and Now Playing.
- **Android Explore Deduplication:** Track-list chart shelves (`Top Tracks`, `Top Worldwide`, etc.) deduplicate across ID and normalized `(title, artist)` at both Deezer core and Explore UI layers, suppressing redundant shelves with `<4` unique songs and hiding the synthetic `Trending & Viral Hits` row whenever a ranked chart shelf is already displayed.
- **Desktop Floating Island & Mix Stage (GPUI):** Defaults to `PlayerBarIsland::Fits` + `PlayerBarLayout::Centered` (`860px` max width, `shadow_lg`). Home opens with a bold display masthead above a frosted **Personal Mixes** showcase stage (no bordered status chips) and hairline-framed cover tiles (`primary` halo when playing).
- **TUI Cage-Free Studio Split-Pane (Ratatui):** `1-row` Studio Top Masthead (`◈ SONATA`), single hairline column dividers (`Borders::RIGHT`/`Borders::LEFT`, `Borders::NONE` tonal track table, `Borders::BOTTOM` 2-row `⌕` command search bar), `▎ ` highlight symbol on sidebar entries, inverted luminous Play/Pause accent pill in the top-hairline dock, and `▎ ` accent bar anchored on the first line of the active synced lyric.

## Do's and Don'ts

- **Do** keep `tnum` active on all durations, queue indices, bitrates, and volume percentages.
- **Do** preserve every optional theme preset while keeping Sonata Signature as the default.
- **Do** verify `>= 4.5:1` WCAG AA contrast in automated unit tests across both Obsidian Dark and Daylight Light.
- **Don't** hardcode pure `#000000` or pure `#FFFFFF` text directly on tinted glass without consulting theme tokens.
- **Don't** stack 4-sided bordered boxes inside bordered boxes when a single hairline or surface tint suffices.
- **Don't** shrink interactive tap targets below `48dp` on Android.
