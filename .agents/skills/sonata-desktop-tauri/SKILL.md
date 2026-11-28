---
name: sonata-desktop-tauri
description: >-
  Architectural invariants, Wayland/Hyprland tray & window lifecycle rules,
  UI/IPC contracts, and local build runbook for Sonata's Tauri v2 desktop app
  (crates/sonata-desktop and desktop-ui/). Use when modifying desktop backend,
  tray, window chrome, React UI, lyrics sync, or local desktop binaries.
---

# Sonata Tauri v2 Desktop Invariants

Follow these Sonata-specific desktop guardrails whenever modifying `crates/sonata-desktop/` or `desktop-ui/`.

## 1. Linux System Tray (`ksni`, Never Tauri `tray-icon` on Linux)

- Tauri's `tray-icon` feature pulls `libappindicator-sys`, which panics at startup (`EXIT=101`) when `libayatana-appindicator3` is missing (default Arch/Hyprland setups).
- Keep pure-Rust `ksni` (`crates/sonata-desktop/src/integrations/tray.rs`) on Linux and restrict Tauri's `"tray-icon"` feature strictly to `#[cfg(any(target_os = "macos", target_os = "windows"))]` in `crates/sonata-desktop/Cargo.toml`.

## 2. Close-to-Tray on Tiling WMs (`Meta+Q` / WM Close)

- In `crates/sonata-desktop/src/main.rs`, intercept both `WindowEvent::CloseRequested` (`api.prevent_close()` + `window.hide()`) and `RunEvent::ExitRequested` (`api.prevent_exit()`) whenever `!EXPLICIT_QUIT && is_tray_active()`.
- Track visibility via `WINDOW_VISIBLE` atomic because GTK `is_visible()` can lag on Wayland.
- Only explicit tray `Quit` (`UiWindowCmd::QuitApp`), `SIGINT`, or `SIGTERM` may set `EXPLICIT_QUIT`.

## 3. Tiling WM Window Chrome

- Keep `should_show_window_controls` in `crates/sonata-desktop/src/ipc.rs` enabled to hide custom minimize/maximize/close buttons on macOS and Linux tiling WMs (`HYPRLAND_INSTANCE_SIGNATURE`, `SWAYSOCK`, `I3SOCK`, `NIRI_SOCKET`, `XDG_CURRENT_DESKTOP`).
- Never overlap window control buttons over `TopBar` pills.

## 4. UI Craft, Responsive Layout & IPC Contracts

- **Visual language**: Preserve matte obsidian surfaces (zero Liquid Glass, zero violet hues).
- **Zero sample/preview data**: Initialize `desktop-ui/src/lib/ipc.ts` with `createEmptySnapshot()` (no hardcoded sample tracks or real artist/song names anywhere in app code).
- **Responsive containers**: Use CSS `@container` queries on `<main>` and `PlayerDock`; keep `shrink-0` on horizontal rows inside `flex-col` parents so items never collapse vertically; wrap horizontal carousels/chips in `HorizontalScroller` with `.no-scrollbar`; use `w-full` (`layout="grid"`) for `MediaCard` inside CSS grids.
- **Home card types**: Preserve `HomeCardKind` (`Song`/`Video`/`Mood`/`Album`/`Artist`/`Playlist`) and `track` in `UiHomeCardDto` (`crates/sonata-desktop/src/ipc.rs`). Clicking `Song`/`Video` cards must trigger `PlayTracks` directly instead of opening an empty playlist view.
- **Discord RPC**: Connect/disconnect directly using built-in `DEFAULT_SONATA_DISCORD_APP_ID`; never expose a manual `Custom Discord App ID` input in `SettingsView.tsx`. `"Listen on Sonata"` buttons must always open `SONATA_PROJECT_URL` (`https://github.com/MehmetCanWT/sonata`), not YouTube Music URLs; `assets.large_image` only supports static/animated image URLs (never `.mp4`/HLS motion video URIs).
- **PlayerDock & Fullscreen Karaoke**: Keep `PlayerDock` uncluttered (static cover art only, no animated `<video>`, no `kbps`/sleep-timer clutter, and only one `Mic2` lyrics toggle without a duplicate `Maximize2` button). Render `ImmersiveLyricsView` as the clean 50/50 stage with letter-by-letter glowing karaoke powered by `desktop-ui/src/lib/lyricsSync.ts`, accurate `timed_line_from` end times in `crates/sonata-desktop/src/ipc.rs`, and 45ms progress ticks.
- **VBR Bitrate Stability**: Preserve `stabilized_live_kbps` in `crates/sonata-runtime/src/player/session/quality.rs` so VBR streams do not flicker kbps every tick.

## 5. Animated Artwork, MPRIS & View Stability Invariants

- **Linux WebKitGTK green-frame prevention**: Keep the startup `GST_PLUGIN_FEATURE_RANK` override in `crates/sonata-desktop/src/main.rs` on Linux (when unset: `avdec_h264:MAX`, NVDEC/VA-API decoders `NONE`) so hybrid Wayland GPUs do not hit zero-copy NV12 neon-green chroma glitches in `<video>`.
- **Seamless motion-cover looping**: Normalize cached/downloaded motion `.mp4` files in `crates/sonata-runtime/src/media/motion.rs` to `+faststart` `moov`, `start_time=0`, zero B-frames (`-bf 0`), `yuv420p`, tagged `sonata-loop-v1`; preload into RAM `blob:` URLs via `ArtworkImage.tsx`'s bounded LRU cache with synchronous `onEnded` rewind so loops never pause or stall.
- **Always-on MPRIS & telemetry**: Never abort artwork/motion/lyrics tasks or clear `motion_cover_path` on `SetWindowVisible(false)` or `SetUiCompact(true)`. Emit static `mpris:artUrl`, custom `sonata:motionArtUrl`, and structured `$XDG_RUNTIME_DIR/sonata/{now_playing,lyrics}.json` (`schema_version = 2`) in both desktop and TUI across all view modes (including tray and `reduce_motion`).
- **Lyrics auto-follow & Library Artists**: Never use bare `onScroll` to pause `autoFollow` in `ImmersiveLyricsView.tsx` (breaks on Hyprland `Super`+drag and clicks); pause only on vertical wheel (`|deltaY| >= 4`) or touch drag (`>= 12px`), re-center via `ResizeObserver`, and surface a top `Sync` pill. In `ArtistView.tsx`, apply `@xl:grid-cols-[248px_1fr]` only when `latestRelease` exists (render full-width `TrackRow` lists for Library Artists), strip `MPLA` before `UC` in `fetch_artist_banner`, and keep download actions available.
- **Sonata Connect PIN & Interactive Pairing**: Keep default TCP port `45390`. Never regenerate the Connect PIN on Settings Save (update display name via `ConnectHandle::set_device_name`), surface a localized Approve/Reject prompt for incoming `/connect/pair/request` requests, and localize port-fallback/status notices via i18n keys.
- **Tauri v2 Path & Cross-Platform `#[cfg]` Rules**: In `crates/sonata-desktop/tauri.conf.json`, `beforeBuildCommand` runs from `crates/` (`../desktop-ui`) while `frontendDist` resolves from `crates/sonata-desktop/` (`../../desktop-ui/dist`). Keep `manualChunks` in `desktop-ui/vite.config.ts` below 500 kB. When editing `mpris.rs`, `tray.rs`, or `hyprland.rs`, keep a wildcard `_ => {}` arm on `souvlaki::MediaControlEvent` and gate OS-specific imports/helpers cleanly (`#[cfg(target_os = "linux")]`, `#[cfg(target_os = "windows")]`, `#[cfg(any(target_os = "linux", test))]`) so Windows/macOS CI compiles under `-D warnings`.

## 6. Desktop Memory & Defense-in-Depth Invariants

- **No Rust desktop thumbnail prefetcher**: Keep legacy card prefetching removed and avoid adding `image` as a direct dependency of `crates/sonata-desktop` (no `REPAIRED_ART_PATHS` sets or `thumb_rev` snapshot churn). React loads public `https://` artwork directly; self-hosted `http://` and authenticated artwork is proxied on demand via `ServerClient::fetch_artwork_bytes` + `sonata_runtime::media::decode_and_cache_art_bytes`.
- **Bounded runtimes, allocators & media caches**: Cap desktop Tokio runtimes (`worker_threads(2)`, `max_blocking_threads(4)` on `sonata-tauri` and `sonata-bg`), run Unix signal watchers on `tauri::async_runtime`, bound Linux glibc malloc arenas (`M_ARENA_MAX=2` + `malloc_trim(0)` on tray hide/cover decode with `#[cfg(not(all(target_os = "linux", target_env = "gnu")))]` no-op stubs), keep `mpv` demuxer cache bounded (`--cache-secs=20`, `--demuxer-max-bytes=16M` audio / `32M` video, `--demuxer-max-back-bytes=8M`), and keep `YtMusicClient::playlist_cache` capped (`24` entries).
- **UI tick isolation & motion LRU cap**: Keep `useInterpolatedPosition` isolated from `PlayerScrubBar` (250ms) and `QueueEtaPill` (5s), pause position/motion loops when `document.hidden`, and cap motion `.mp4` RAM `blob:` cache at `2` entries.
- **Least-privilege plugins & asset scopes**: Keep unused `tauri-plugin-opener` / `@tauri-apps/plugin-opener` removed, and preserve `is_safe_asset_scope_dir` guarding `allow_asset_dir` against filesystem roots, `$HOME`, config/data/state directories, and unrelated `$CACHE` paths.

## 7. Local Build & Smoke Test Runbook

Tauri embeds `desktop-ui/dist/` at Rust compile time—always build the frontend **before** `cargo build`:

```sh
cd desktop-ui && npm run typecheck && npm run build && npm test && cd ..
cargo build --release --locked -p sonata-tui -p sonata-desktop
install -Dm755 target/release/sonata ~/.local/bin/sonata
install -Dm755 target/release/sonata-desktop ~/.local/bin/sonata-desktop
install -Dm644 assets/sonata-desktop.desktop ~/.local/share/applications/sonata-desktop.desktop
install -Dm644 assets/sonata-desktop.svg ~/.local/share/icons/hicolor/scalable/apps/sonata-desktop.svg
(command -v update-desktop-database >/dev/null 2>&1 && update-desktop-database ~/.local/share/applications || true)
timeout 4 ~/.local/bin/sonata-desktop
```

Expect `timeout` exit code `124` (healthy running event loop), never `101`.
