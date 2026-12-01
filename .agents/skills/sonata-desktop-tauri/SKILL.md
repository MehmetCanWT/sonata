---
name: sonata-desktop-tauri
description: Sonata Tauri v2 desktop invariants (crates/sonata-desktop, desktop-ui/) — Linux tray, close-to-tray, window chrome, UI/IPC contracts, motion artwork, memory bounds, local build. Use when editing desktop backend, tray, React UI, lyrics sync, or building desktop binaries.
---

# Sonata Desktop Invariants

## Tray & window
- Linux tray = pure-Rust `ksni` (`src/integrations/tray.rs`). Tauri `"tray-icon"` feature only under `cfg(any(macos, windows))` in `Cargo.toml` (`libappindicator-sys` panics `EXIT=101` without ayatana).
- `main.rs`: when `!EXPLICIT_QUIT && is_tray_active()`, `CloseRequested` → `prevent_close()` + `hide()`; `ExitRequested` → `prevent_exit()`. Visibility via `WINDOW_VISIBLE` atomic (GTK `is_visible()` lags on Wayland). Only tray `UiWindowCmd::QuitApp`, `SIGINT`, `SIGTERM` set `EXPLICIT_QUIT`.
- `ipc.rs` `should_show_window_controls`: hide custom controls on macOS + tiling WMs (`HYPRLAND_INSTANCE_SIGNATURE`, `SWAYSOCK`, `I3SOCK`, `NIRI_SOCKET`, `XDG_CURRENT_DESKTOP`). Controls never overlap `TopBar` pills.

## UI & IPC
- Matte obsidian; no Liquid Glass, no violet.
- `desktop-ui/src/lib/ipc.ts` starts from `createEmptySnapshot()`.
- Layout: `@container` on `<main>` and `PlayerDock`; `shrink-0` on rows in `flex-col`; carousels in `HorizontalScroller` + `.no-scrollbar`; `MediaCard layout="grid"` (`w-full`) in grids.
- `UiHomeCardDto` keeps `HomeCardKind` (`Song/Video/Mood/Album/Artist/Playlist`) + `track`; `Song`/`Video` click → `PlayTracks`.
- Discord RPC: built-in `DEFAULT_SONATA_DISCORD_APP_ID`, no custom ID input. "Listen on Sonata" → `SONATA_PROJECT_URL`. `assets.large_image` never `.mp4`/HLS.
- `PlayerDock`: static cover, no `<video>`, no kbps/sleep timer, single `Mic2` toggle. `ImmersiveLyricsView`: 50/50 stage, letter karaoke via `lib/lyricsSync.ts`, `timed_line_from` end times in `ipc.rs`, 45ms ticks.
- `ImmersiveLyricsView` auto-follow: never pause on bare `onScroll`; only wheel `|deltaY| >= 4` or touch drag `>= 12px`; re-center via `ResizeObserver`; top `Sync` pill.
- `ArtistView`: `@xl:grid-cols-[248px_1fr]` only if `latestRelease`; strip `MPLA` before `UC` in `fetch_artist_banner`; keep downloads.
- Keep `stabilized_live_kbps` (`sonata-runtime/src/player/session/quality.rs`).
- Connect: port `45390`; Save never regenerates PIN (`ConnectHandle::set_device_name`); localized Approve/Reject for `/connect/pair/request`; i18n keys for notices.

## Media & MPRIS
- Linux startup `GST_PLUGIN_FEATURE_RANK` override (if unset: `avdec_h264:MAX`, NVDEC/VA-API `NONE`) — prevents NV12 green frames.
- Motion `.mp4` (`sonata-runtime/src/media/motion.rs`): `+faststart`, `start_time=0`, `-bf 0`, `yuv420p`, tag `sonata-loop-v1`. `ArtworkImage.tsx` preloads to `blob:` LRU (cap `2`), sync `onEnded` rewind.
- Never abort art/motion/lyrics tasks or clear `motion_cover_path` on `SetWindowVisible(false)`/`SetUiCompact(true)`. Always emit `mpris:artUrl`, `sonata:motionArtUrl`, `$XDG_RUNTIME_DIR/sonata/{now_playing,lyrics}.json` (`schema_version = 2`) — desktop + TUI, all modes.

## Memory & security
- No Rust thumbnail prefetcher; no direct `image` dep in `sonata-desktop`. Public `https://` art loads in React; self-hosted/auth art via `ServerClient::fetch_artwork_bytes` + `sonata_runtime::media::decode_and_cache_art_bytes`.
- Tokio `sonata-tauri`/`sonata-bg`: `worker_threads(2)`, `max_blocking_threads(4)`; signal watchers on `tauri::async_runtime`.
- glibc: `M_ARENA_MAX=2`, `malloc_trim(0)` on tray hide/cover decode; no-op stubs under `cfg(not(all(linux, gnu)))`.
- mpv: `--cache-secs=20`, `--demuxer-max-bytes=16M` audio / `32M` video, `--demuxer-max-back-bytes=8M`. `YtMusicClient::playlist_cache` cap `24`.
- `useInterpolatedPosition` isolated from `PlayerScrubBar` (250ms) and `QueueEtaPill` (5s); pause loops on `document.hidden`.
- No `tauri-plugin-opener`. Keep `is_safe_asset_scope_dir` guard on `allow_asset_dir`.

## Build config & cfg
- `tauri.conf.json`: `beforeBuildCommand` runs from `crates/` (`../desktop-ui`); `frontendDist` from `crates/sonata-desktop/` (`../../desktop-ui/dist`).
- `vite.config.ts` `manualChunks`: every chunk < 500 kB.
- `mpris.rs`/`tray.rs`/`hyprland.rs`: wildcard `_ => {}` on `souvlaki::MediaControlEvent`; gate OS imports with `cfg(target_os = ...)` / `cfg(any(target_os = "linux", test))` so Windows/macOS pass `-D warnings`.

## Local build (frontend first — Tauri embeds `dist/`)
```sh
cd desktop-ui && npm run typecheck && npm run build && npm test && cd ..
cargo build --release --locked -p sonata-tui -p sonata-desktop
install -Dm755 target/release/sonata ~/.local/bin/sonata
install -Dm755 target/release/sonata-desktop ~/.local/bin/sonata-desktop
install -Dm644 assets/sonata-desktop.desktop ~/.local/share/applications/sonata-desktop.desktop
install -Dm644 assets/sonata-desktop.svg ~/.local/share/icons/hicolor/scalable/apps/sonata-desktop.svg
timeout 4 ~/.local/bin/sonata-desktop   # expect 124, never 101
```
