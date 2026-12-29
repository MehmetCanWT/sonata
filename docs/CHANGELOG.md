# Changelog

All notable changes to **Sonata** will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

## [1.2.5] - 2026-12-29

### Added
- **Modernized HTTP/TLS & API Stack**: Unified Android networking on `SonataHttpClient` (shared HTTP/2 pool, `MODERN_TLS` HTTPS-only mode, removed all 6 legacy `HttpURLConnection` call sites), hardened Rust/GPUI TLS 1.2+/1.3 + `tcp_nodelay` + HTTP/2 keep-alive, and upgraded Discord REST API endpoints from `v9` to `v10`.
- **TUI Nerd Font v3 Icon Pack**: Replaced ASCII glyphs with verified 1-cell Nerd Font v3 Material Design (`nf-md-*`) icons, added symmetric `center_in_cells()` alignment, and removed the solid accent background from the TUI Play button.

### Changed
- **Performance Optimizations (Desktop GPUI, TUI, Android & Core)**: Parallelized startup, warm extension runtime pool, pooled SQLite/mmap, dynamic artwork resizer/threads, visible-window TUI table rendering, shared Android `SonataEngineHolder`, narrowed Compose `StateFlow` slices, off-main-thread startup prefs/cache, and `LazyLayoutCacheWindow`.

### Fixed
- **ListenBrainz**: Sent MetaBrainz-compliant `User-Agent` and `Accept: application/json`, and detected HTML gateway verification pages and empty HTTP 200 responses cleanly.
- **Discord OAuth2**: Classified permanent refresh rejections (`invalid_client`, `invalid_grant`, HTTP 401) to clear stale persisted sessions without breaking `AuthFailed` UI, extended offline reconnect backoff to 120s, and deduplicated repeated disconnect warnings.
- **Desktop GPUI Wake Portal**: Cached refused portal inhibit flag combinations per session and silenced transient `zbus::proxy` `GetAll` request-object warnings.
- **Zero Warnings & CI Hardening**: Patched `RUSTSEC-2026-0724` (`zbus`), eliminated live iTunes flakiness in `ThumbnailFallbackTest`, and cleared Clippy and Android Kotlin test warnings.

### Models & Serverless Discovery (Breaking)
- **Removed custom bundled models**: Retired `Sonata Motif v2`, `Sonata Cadence v2`, and `Sonata Verse v1` (along with the on-device forced-alignment model). Installers, packages, and APKs now ship **zero bundled ONNX models**.
- **Hugging Face auto-updating `MIT` / `Apache-2.0` models**: Clients download models directly from Hugging Face with LFS SHA-256 verification, atomic swaps, and automatic 24-hour latest-revision checks tracked in `hf-models-state.json`.
  - **Discovery (`Apache-2.0`)**: `Xenova/clap-htsat-unfused` (`onnx/audio_model_quantized.onnx`, 512-d FP16 embeddings) paired with multi-cluster taste profiles.
  - **Automix (`MIT` + Pure Rust DSP)**: `jenila-ai/beat-this-small0-onnx` (`CPJKU/beat_this` `small0`) for beat/downbeat tracking, `onnx-community/silero-vad` (`onnx/model_int8.onnx`) for vocal activity detection, and pure Rust DSP for Camelot key (chroma/Krumhansl) and RMS/LUFS loudness.
- **Serverless Discovery (`MixEngine v2`)**: Added direct device requests to MetaBrainz **ListenBrainz Labs** and **MusicBrainz WS/2** (`CC0 1.0`, `1 req/s` rate limit, local TTL cache, zero Sonata server) with Unheard filtering, a 14-day exposure cooldown, and MMR diversification.
- **Lyrics**: Synced lyrics continue via LRCLIB, synced `.lrc` files, and existing multi-provider sources without an on-device forced-alignment model.

### On-Device AI Models (Motif v2, Cadence v2, Verse v1)
- Bundled and verified all three on-device ONNX models (`sonata-core`, `sonata-runtime`, `sonata-gpui`, `sonata-tui`, `android`) with strict per-model health and toggle isolation so a missing, corrupt, or disabled model never blocks the other two.
- **Motif v2 & User Taste Profile**: expanded listening history access to 2,500 events, wired explicit like/dislike feedback sync and idempotent startup batch backfill across Desktop, TUI, and Android, added skip/dislike repulsion and privacy-pause guards to `UserTasteProfile`, surfaced live taste profile summaries and Made for You personalized mixes, added throttled library warm-up, and unified cross-provider `canonical_track_key` matching.
- **Cadence v2 (Automix)**: upgraded to Sonata Cadence v2 (`4.6 MiB`, 7 outputs adding neural beat/downbeat logits, 40–220 BPM tempo head, and LUFS loudness alongside vocal activity, section energy, and 24-key Camelot harmony), cleaned up legacy v1 files, eliminated redundant Mel spectrogram computation, enabled live re-planning when track analysis finishes, fixed outro-window `intro_end_secs` rebasing, and added streaming, cached, local, and SMB audio window decoding across Desktop and Android.
- **Cadence v2 cache & decoding hardening**: invalidated stale v1 cached track analyses across Core, Runtime, Desktop GPUI, and Android without bleeding v1 fields into v2 merges, widened `tempo_probs` peak decoding to a ±1 BPM local mass window with 4/4 downbeat fallback, updated remaining EN/TR/RU Cadence v2 UI copy, and added v2 output assertions to Android instrumented tests.
- **Verse v1 (Forced Alignment)**: enabled streaming, vault, local, and SMB plain-lyrics alignment up to 600s without overwriting synced timestamps, triggered alignment on provider switches and setting toggles, matched Rust chunk thresholds on Android, and surfaced alignment indicators across themes.

### Desktop & TUI
- Migrated Sonata Desktop to a native GPUI client (`crates/sonata-gpui`) with universal streaming, vault, and local playback plus live on-device model diagnostics, and retired the legacy desktop frontend.
- Added TUI model toggle commands, standalone Motif analysis, Verse forced alignment, explicit feedback sync, and per-model Settings status.
- Removed the obsolete scheduled Android emulator CI job and added native Desktop tests to CI and local boundary checks.
- Fixed CI path-filter handling on large commits (avoiding piped `SIGPIPE`) and updated Windows Desktop SVG icon parsing for `usvg 0.51`.

### Android
- Added Discord OAuth sign-in, Gateway v9 presence reliability improvements, unified `SonataAudioSourceResolver` (`Download -> Local -> SimpleCache -> SMB -> Stream`) with singleflight coalescing, and live ONNX model counters.
- Added Android Auto tabs, grouped home shelves, configurable playback controls, car lyrics and playlist actions. The car and phone share a playback queue, including when the car connects first.
- Bound each car selection to its original list and position. Fixed empty uncached playlists, missing release icons and a player-thread crash during lyric updates.
- Android Auto keeps the active lyric visible through backing vocals and blank cues. Short lyrics no longer repeat the song name. Longer lyrics use timed pages.
- Animated cover lookups on Android can recover from temporary failures and refresh expired links. Album cards retry when track details arrive.

### Artwork and licensing
- Prefer matching Apple catalog covers across providers. Preserve source artwork when no suitable match is available. See the [privacy policy](PRIVACY.md) for lookup details.
- Dual-licensed Sonata under [MIT](../LICENSE-MIT) or [Apache-2.0](../LICENSE-APACHE) (`MIT OR Apache-2.0`) across workspace manifests, packages, desktop metadata, and the website.

## [1.2.2] - 2026-12-16

### Android
- Added personalized mixes, localized artwork and listening history. Updated provider sign-in, playlist membership checks and track like controls.
- Added an iTunes artwork fallback for missing covers while preserving animated artwork priority.
- Android now resolves custom lyric fonts off the main thread. Basic Home uses artwork colors for the cover glow. Animated cards pause during scrolling and resume when the list settles. The Mix grid prepares upcoming cover rows before they enter the viewport.
- Updated ONNX Runtime Android to 1.21.1 for 16 KB JNI library alignment.
- Android Home now prioritizes song, artist and popularity charts across Basic, Crimson Reliquary and Material 3. Ranked tracks and covers show their position. Provider headers and Deezer count labels follow the selected language. Deezer Home also includes the artist chart when available.

## [1.2.1] - 2026-12-16

### Fixed & Changed
- **Multi-Provider Catalog Search, Playlist Isolation & Native Sharing (`sonata-core`, `sonata-desktop`, `desktop-ui`, `sonata-tui`, `android`)**:
  - Added full catalog search (`songs`, `artists`, `albums`, `playlists`) across Deezer, Tidal, Qobuz, and YouTube Music ranked by listens/popularity and artist followers, with side-by-side circular artist portraits and cover grids in Android Search and rich search tabs + clickable Top Result in Desktop UI.
  - Enforced strict provider track-ID isolation in `CatalogSession` and native Deezer/Tidal/Qobuz playlist mutations (rejecting foreign track IDs instead of YTM matching or silent no-ops), isolated JioSaavn search strictly to YouTube Music on Desktop, updated Desktop/TUI playlist cache invalidation keys across all providers, and generated native Deezer/Tidal/Qobuz share URLs on Android.
- **Android UI, Now Playing & Liquid Glass (`android`)**:
  - Wired Now Playing artist name taps to open Artist pages across Basic, Crimson Reliquary, and Material 3 themes.
  - Fixed Liquid Glass backdrop coordinate handoff across theme switches, downsampled AGSL lens corner-radius scaling, translucent floating control tints, and foreground backdrop binding for Artist, Now Playing, and Held Context Menus.
  - Removed rounded-corner outer clipping on gallery cards (`M3GalleryCard`, `CrimsonGalleryCard`, `ServersScreen`) so bottom-left titles and subtitles no longer clip.

## [1.2.0] - 2026-12-15

### Changed
- **Deepened Cross-Platform Core, Runtime, Desktop & Android Architecture (`sonata-core`, `sonata-runtime`, `sonata-desktop`, `sonata-android`, `android`)**:
  - Unified multi-provider `CatalogSession` in `sonata-core` behind `CatalogProviderAdapter`.
  - Collapsed Desktop backend/IPC 4-way mirror into `Arc`-backed `PublishedState` and direct `BackendCmd` serde serialization.
  - Deepened `sonata-runtime` playback helpers into `ListenTelemetryController`, `AudioDspController`, and `TrackMediaLoader`.
  - Split Android `SonataEngineGateway` into 6 narrow domain seams, retired the 1,340-LOC `FakeSonataEngineGateway`, added Rust FFI tests, consolidated `PlaybackOrchestrator`, `SessionCoordinator`, `AudioPipelineCoordinator`, declarative `SonataPreferences` schema, and typed `ExtensionSessionCoordinator` (removing all 17 `extensions*Json` endpoints), and broke `SonataViewModel` circular `by lazy` initialization via compile-time `LazyControllerPorts`.

### Fixed
- **Playback, Motion Covers & Lyrics (`sonata-core`, `sonata-runtime`, `sonata-desktop`, `sonata-tui`, `android`)**:
  - Fixed Deezer proxy streaming timeout & mid-stream resume and expanded `mpv` seek demuxer cache (`64M`/`32M`, `hr-seek`).
  - Encoded motion covers as all-intra Baseline H.264 (`sonata-loop-v2`), added Desktop freeze watchdog, and eliminated Kitty TUI upload flicker.
  - Fixed Android lyrics manual scroll snap-back, kept scroll anchor stable on normal lines during `(...)` vocals, and set `lrc.red` as default `#1` lyrics provider across all platforms.

## [1.1.9] - 2026-12-15

### Changed & Fixed
- **External Track & Lyrics Export Gate (`now_playing.json`, `lyrics.json`, `sonata-core`, `sonata-runtime`, `sonata-desktop`, `sonata-tui`)**:
  - Kept Desktop 250ms lyric/playback export active when hidden to tray (`!window_visible`) or in compact mode (skipping UI IPC while continuing live bar/widget updates) and fixed TUI dropping mid-second lyric transitions from `now_playing.json` / `lyrics.json`.
  - Added `source_name` (human-readable platform name alongside `source` tag) and `updated_at_ms` (millisecond timestamp for smooth 60/120fps widget interpolation) to `NowPlayingExport` and `LyricsExport`; unified TUI external `art_url` sanitization with `sanitize_external_art_fallback`.
  - Switched live telemetry writes to non-fsync `write_ephemeral_file_atomic` (with Windows sharing-violation retry), guarded all export writers against `is_process_shutting_down()` so late background writes never recreate deleted files after `clear_now_playing()`, added `liked`/`quality`/`ambient_rgb`/`lyrics_offset_ms` to `ExportFingerprint`, and ensured `RunEvent::Exit` always calls `clear_now_playing()`.
- **Zero-Drift Tmux/Kitty `U=1` Artwork, Animated Covers, Close-to-Tray, Hard Process Cleanup & Performance (`sonata-core`, `sonata-runtime`, `sonata-desktop`, `desktop-ui`, `sonata-tui`)**:
  - Replaced TUI raw cursor Kitty image drawing (`\x1b[s\x1b[y;xH`) with Kitty Graphics Protocol **Unicode Placeholders (`U=1`, `U+10EEEE` + frozen 297-entry diacritics + `Color::Indexed(50..100)`)** rendered directly inside `ratatui` cells (`crates/sonata-tui/src/ui/kitty.rs`): artwork stays 100% locked inside tmux panes across lyrics redraws, status bars, splits, and modals; animated motion covers drop `z=-1` and upload each frame lazily once so loops transmit zero PNG/passthrough bytes per frame; cleanup deletes only Sonata's own IDs (`50`, `60..100`) instead of global `d=A`; added `TIOCGWINSZ` cell pixel aspect-ratio probing, immediate motion start on `toggle_motion_covers`, and `Triangle` resize filter for Halfblocks animations.
  - Restored Desktop **close-to-tray** when the system tray is active (`WindowEvent::CloseRequested`, `window_close`, `RunEvent::ExitRequested`) without blocking the GTK main thread; updated Linux `ksni` tray icon to render the new Sonata icon (`32x32.png`/`64x64.png`); added `ok\n` ACK handshake to the single-instance Unix socket so relaunch takes over frozen/unresponsive instances; added `umbriel` / `UMBRIEL_SOCKET` to `is_tiling_wm_env`.
  - Hardened process lifecycle & cleanup across TUI and Desktop: spawned long-lived `mpv` on an immortal Linux process-lifetime thread with `PR_SET_PDEATHSIG(SIGKILL)`, added a lock-free global child PID registry (`kill_all_managed_children_now`), reversed shutdown order so `mpv` dies first (in parallel with bounded task teardown), added 1.5–2s hard-exit watchdogs and second-signal immediate termination (`SIGTERM`/`SIGINT`/`SIGHUP`), aborted `collection_download_tasks`/`DiscordRpc`/`Connect` connections cleanly, added MPRIS instance-suffix fallback (`sonata.instance<pid>`), and added `PR_SET_PDEATHSIG`/timeouts to `ffmpeg`, `yt-dlp`, and `hyprctl`.
  - Added full Windows & macOS lifecycle parity: Win32 `OpenProcess`/`TerminateProcess` in `kill_pid_now`, process-lifetime `JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE` Job Object for `mpv.exe`, Windows Named Pipe single-instance lock (`\\.\pipe\sonata-desktop-single-instance-<user>`) with `"show\n"`/`"ok\n"` ACK, Windows `ctrl_c`/`ctrl_break`/`ctrl_close`/`ctrl_shutdown` signal watchers in Desktop & TUI, overwrite-safe motion MP4 `replace_motion_file`, macOS `RunEvent::Reopen` Dock-click window restore, non-blocking macOS `Cmd+Q` / Dock Quit in `RunEvent::ExitRequested`, and Unix single-instance socket path length cap (`<= 100` bytes for macOS `sun_path`).
  - Repaired Desktop & Runtime animated artwork: ref-counted `motionBlobCache` in `ArtworkImage.tsx` eliminating mount double-fetch, broken `usedBlobFallback` retry, and global `URL.revokeObjectURL` races; added RAII `MotionTempFileGuard` + stale `.tmp` pruning, 64 KiB head / 32 KiB tail `sonata-loop-v1` marker scan, `libopenh264` `-vf` scale filter, RFC 8216 contiguous `#EXT-X-BYTERANGE` parsing, 2-minute transient Apple backoff, and 10-minute TTL negative motion cache.
  - Eliminated TUI & Desktop performance bottlenecks: stopped continuous 62.5 Hz TUI redraws during static synced lyrics and fixed `calm_tick` starvation (restoring lyrics auto-realign & smart sync), honored `reduce_motion` in `UiEffects`, switched Desktop `export_now_playing` to non-blocking background writers (`write_now_playing_bg`/`write_lyrics_export_bg`), increased `sonata-bg` blocking threads to 8, and eliminated 4 Hz React re-render storms in `useInterpolatedPosition`, `useActiveLyricIndices`, `MediaCard`, and `App` window resize.
- **Desktop Single-Instance Lock, Clean Window Close, TUI PTY Shutdown & Safe Audio Routing (`sonata-runtime`, `sonata-desktop`, `desktop-ui`, `sonata-tui`)**:
  - Added a Unix domain single-instance lock (`$XDG_RUNTIME_DIR/sonata-desktop-single-instance.sock`) to `sonata-desktop` so re-launching focuses/restores the existing window (`ShowWindow`) and exits cleanly instead of spawning duplicate Desktop + `mpv` processes.
  - Changed Desktop window close (`WindowEvent::CloseRequested`, `window_close`, `RunEvent::ExitRequested`) to shut down the backend and `mpv` cleanly and unlink the single-instance socket rather than silently hiding to the tray with `mpv` still alive.
  - Fixed TUI shutdown deadlock on closed terminals (`/dev/pts/* (deleted)`): `app.shutdown_playback_tasks().await` now tears down `mpv` before joining `sonata-tui-input`, `InputThreadGuard::shutdown_and_join` uses a bounded 150ms wait, and PTY hangup exits cleanly without spinning at 100% CPU.
  - Fixed `recommend_bit_perfect_device` auto-selecting dead/unplugged `alsa/hdmi:*` ports on Linux (restricting auto-recommended `AlsaDirect` targets to real USB DACs and S/PDIF/Optical `iec958`) and replaced remaining hardcoded `"YouTube Music"` status/UI messages across Desktop, TUI, and `desktop-ui` with dynamic active platform names (`Deezer`, `Tidal`, `Qobuz`, `YouTube Music`).
- **MPV Lifecycle & Concurrent Playback Recovery, 120Hz Desktop Optimization, Updated Icons, Stats Labels & Android Nav Glow (`sonata-runtime`, `sonata-desktop`, `desktop-ui`, `sonata-tui`, `android`)**:
  - Added Linux `PR_SET_PDEATHSIG(SIGKILL)` on spawned `mpv` child processes, `SIGHUP` + Linux `CloseRequested` immediate `shutdown_sync()` in Desktop, and terminal hangup (`POLLHUP`) polling in TUI so closing either client never leaves audio playing in the background.
  - Added automatic `EBUSY` / audio-device contention recovery (`MpvEvent::AudioOutputBusy`): when another Sonata instance or app holds an exclusive ALSA device, `mpv` now automatically falls back to shared output (`pipewire,pulse,alsa` + `auto`) and reloads playback cleanly instead of running silently with a racing timestamp bar.
  - Synced Desktop & TUI app icons, favicons, Sidebar brand mark, and `.desktop` launcher entries (`sonata-desktop.desktop`, `sonata-tui.desktop`) with the updated Android Sonata icon.
  - Optimized Desktop for smooth 120Hz scrolling and view transitions: enabled hybrid Intel/AMD + NVIDIA Wayland GPU DMA-BUF compositing (`GDK_BACKEND=wayland`, `__NV_DISABLE_EXPLICIT_SYNC=1`, software fallback only on pure-NVIDIA or `SONATA_SOFTWARE_RENDER=1`), switched `ArtworkImage` to `decoding="async"` + `React.memo`, memoized `MediaCard` & `CenterContent` with `useDeferredValue`, rAF-coalesced `HorizontalScroller`, added CSS `content-visibility: auto` / `contain` rules, and set Vite `build.target: "esnext"`.
  - Centered Desktop's floating status toast pill above the persistent `80px` PlayerDock and replaced remaining hardcoded `"YouTube Music"` startup/playlist/subtitle strings with the active streaming platform name; formatted listening stats source tags (`DZR`/`TDL`/`QBZ`/`YTM`/`LOC`/etc.) as readable platform names across TUI and Android and fixed TUI stat-row playback `ProviderSource` mapping.
  - Refined Android bottom navigation bars across all three themes (**Basic**, **Material 3 Expressive**, **Crimson Reliquary**) to remove the active tab background box/pill and cleanly highlight the active page while dimming inactive tabs.
- **TUI Deezer Playlists, Full-Line Lyrics Glow, Simplified Category Settings & Cross-Platform i18n (`sonata-runtime`, `sonata-tui`, `desktop-ui`, `android`)**:
  - Removed obsolete legacy `ProviderMode` ("Music Providers") setting from TUI Settings and decoupled sidebar/search from `provider_mode.uses_ytm()`, fixing Deezer/Tidal/Qobuz playlists being hidden when `config.toml` still held `provider_mode = "spotify"`; keyed TUI library cache and like-invalidation per active provider.
  - Skipped unnecessary FLAC matching/upgrade substitution for native lossless platforms (**Deezer**, **Tidal**, **Qobuz**) in `PlaybackSession`, `downloads/pipeline.rs`, Desktop `SettingsView.tsx`, TUI Settings, and Android `DownloadsCategoryContent` (showing YTM-only upgrade/JioSaavn rows only when YouTube Music is active).
  - Replaced TUI character-by-character karaoke sweep in `now_playing.rs` with full-sentence luminous glow while preserving smooth crossfade transitions.
  - Redesigned TUI Settings into a context-aware, category-tabbed modal (`All`, `Platform`, `Audio`, `Appearance`, `Storage`, `System` with `Tab`/`1`–`6`/mouse clicks, item counter, and right-edge scrollbar) that hides irrelevant rows automatically.
  - Audited and eliminated hardcoded English UI strings across Desktop (`ExtensionsSettingsSection`, `PlayerDock`, `CommandPalette`, `SettingsView`, `ru.ts`), TUI (`extensions.rs`, `settings.rs`, `general.rs`, `input/mod.rs`, `library.rs`, `app/mod.rs`), and Android (`LyricFontPickerSheet`, `AudioOutputDeviceRouter`, `SettingsAppearanceAndStorageSections`, `LocalMusicScanner`) with 100% EN/TR/RU parity.

### Added
- **Native Deezer Provider & Multi-Provider Library Parity (`sonata-core`, `sonata-android`, `android`)**:
  - Added full native **Deezer** support alongside YouTube Music, Tidal, and Qobuz: Hi-Res FLAC up to **24-bit / 192 kHz**, liked songs, saved albums, followed artists, custom playlist covers, native `log.listen` history sync, and personalized Home/Flow recommendations.
  - Added direct **Playlist Deletion** across YouTube Music (`playlist/delete`), Deezer (`playlist.delete`), Tidal (`DELETE /v1/playlists/{uuid}`), and Qobuz (`playlist/delete`) with confirmation dialog in the playlist context menu.
  - Added native **Album Favoriting (Save / Unsave)** across all four providers: Deezer (`album.addFavorite`/`deleteFavorite`), Tidal (`users/{uid}/favorites/albums`), Qobuz (`favorite/create`/`delete` `album_ids`), and YouTube Music (`MPREb_` -> `OLAK5uy_` `like/like`/`removelike`), wired to Detail & Artist screens across all 3 Android themes.
  - Added public Android **Audio Pipeline** output transport & hardware profile telemetry (Bluetooth/USB/Speaker/Headphone route, negotiated sample rate, and channel mask).
- **Live Active User Counter Deployed (`website`, `website/worker`, `README.md`, `android`)**:
  - Added zero-SDK `ActiveUserCounter.kt` across both **GMS** and **FOSS** Android builds (default ON, toggleable in *Settings → Data & Updates*): computes a one-way salted SHA-256 `device_hash` from `Settings.Secure.ANDROID_ID` (fallback persisted UUIDv4) and sends at most 1 heartbeat per 24h so a single physical device can never be counted twice.
  - Deployed free-tier hardened Cloudflare Worker + D1 API (`https://sonata-stats.trwinner9.workers.dev`, 5-minute Edge Cache on `/v1/stats` and `/v1/badge.json`) and wired auto-updating live Active Users counters into `README.md` (Shields.io endpoint badge) and the Sonata website Hero.
- **Reorderable Lyrics Providers & Lyrics Screen UX (`android`, `sonata-core`)**:
  - Added persistent, reorderable lyrics provider priority (`lyricsProviderOrder`, defaulting to **NetEase** at `#1`) inside the Now Playing provider sheet with up/down priority buttons and automatic top-down fallback when the top provider lacks lyrics for a track.
  - Enabled `FLAG_KEEP_SCREEN_ON` while Lyrics are open across all 3 themes, added 5-second auto-realign back to the active line after manual scrolling, fixed parent vertical-dismiss gesture blocking lyrics scrolling, and removed the redundant bottom `Sözler:` footer text.
- **Smart Offline Sync Intervals & Auto-FLAC Upgrade Toggle (`android`)**:
  - Added toggleable **Auto-Upgrade Lossy Downloads to FLAC** (`autoUpgradeDownloadsToFlac`, default OFF) alongside manual **Update Downloads**.
  - Added configurable **Smart Offline Sync interval** (`1h / 3h / 6h / 12h / 24h`, default `6h`) wired into `SmartOfflineSyncScheduler` (`JobScheduler`) and cold-start sync checks.
- **Legal & Documentation**: Added [TERMS.md](TERMS.md) and updated [PRIVACY.md](PRIVACY.md), [README.md](../README.md), website copy, and `docs/` for multi-provider streaming and the opt-out active user counter.
- **Desktop & TUI Feature Parity (`sonata-runtime`, `sonata-desktop`, `desktop-ui`, `sonata-tui`)**:
  - Added shared `CatalogSession` (`crates/sonata-runtime/src/catalog.rs`) and wired full multi-provider streaming (**YouTube Music**, **Deezer**, **Tidal**, **Qobuz**) with strict provider isolation, per-provider sign-in/sign-out (browser cookies, Deezer ARL, Tidal Device Code, Qobuz credentials/token), and colorful real brand SVG icons (`StreamingPlatformPicker.tsx`) into Desktop and TUI.
  - Wired `StreamQualityTier` (`Lossless` / `High` / `Medium` / `Low`) across `AppConfig`, `LinuxStreamResolver`, Desktop Settings, and TUI Settings, plus dedicated lossless download resolution (`resolve_lossless_download`), toggleable **Auto-Upgrade Downloads to FLAC** + manual **Update Downloads**, and configurable **Smart Offline Sync Interval** (`1h / 3h / 6h / 12h / 24h`).
  - Added parallel multi-provider lyrics fetching (`lrclib::fetch_all_lyrics_providers_with_options`), persistent reorderable lyrics provider priority (default **NetEase `#1`**), per-track provider switching, and 5-second auto-realign after manual scroll in Desktop (`ImmersiveLyricsView.tsx`) and TUI (`P` modal + mouse wheel scroll over lyrics).
  - Added direct remote playlist deletion, Artist Follow/Following toggle, active provider branding in Search (replacing hardcoded `"Built-in"`/`"YouTube"`), removed Dislike UI/commands, enforced local-stays-local listen reporting (including Deezer `log.listen`), and added the opt-out anonymous **Active User Counter** (`crates/sonata-runtime/src/active_users.rs`, flavors `desktop` and `tui`).
- **Universal DAC & Effortless Bit-Perfect Playback (`sonata-core`, `sonata-runtime`, `sonata-desktop`, `desktop-ui`, `sonata-tui`, `android`)**:
  - Added portable `BitPerfectState`, `AudioDeviceKind`, and `AudioBackendKind` telemetry across `sonata-core`, `sonata-runtime`, Sonata Connect, Desktop, TUI, and Android.
  - Implemented OS-agnostic DAC classification (`classify_audio_device`), one-click best-DAC routing (`recommend_bit_perfect_device`), truthful live `BitPerfectState` evaluation (`evaluate_bit_perfect_state`), non-destructive software DSP auto-bypass/restore in Exclusive Mode (EQ, ReplayGain/Dynamic Loudnorm, skip-silence, crossfade, speed), DAC contention (`EBUSY` / WASAPI) warnings, and external USB DAC unplug auto-pause safety across Desktop and TUI (`b` shortcut in TUI Audio Pipeline, 1-click **Bit-Perfect Mode** pill/card in Desktop TopBar, Settings, and Signal Path modal).
  - Implemented Android 14+ (API 34) Path A USB DAC bit-perfect controller (`UsbBitPerfectController.kt`) using standard `AudioManager.getSupportedMixerAttributes` / `setPreferredMixerAttributes(MIXER_BEHAVIOR_BIT_PERFECT)`, `ExoPlayer.setPreferredAudioDevice`, native integer PCM passthrough in `DefaultAudioSink` & `SonataDspAudioProcessor`, unplug auto-pause safety, truthful `AudioPipelineModal` badge, and *USB DAC Bit-Perfect* toggle in Settings (`en`/`tr`/`ru`).
- **Material 3 Expressive Desktop UI Rebuild (`desktop-ui`, `sonata-desktop`)**:
  - Rebuilt the entire Desktop UI from the ground up in **Material 3 Expressive** (matching Sonata Android's `Material3Theme.kt` 5-tier tonal dark/light surface architecture, `28px` main viewport container, tonal `secondaryContainer` full-pill Navigation Rail indicators, floating `24px` Player Dock, tactile Play/Pause squircle-to-circle morph button, signature animated **WavyScrubber** progress bar in PlayerDock & Immersive Lyrics, `22px` tonal cards, `28px` dialogs, and live Bit-Perfect DAC chrome).

### Changed
- **Website Launch Overhaul (`website`)**: Redesigned the product website with an OLED obsidian & light Bento architecture powered by `motion` + `lenis`, local **Plus Jakarta Sans** WOFF2 typography, real vector brand/platform icons (`simple-icons` + custom SVGs across Deezer, Qobuz, Tidal, YouTube Music, Jellyfin, Navidrome, WebDAV, SMB, Wear OS, Android Auto, Linux distros, macOS, Windows, Rust, Tauri, and Kotlin), studio WebP renders & `og-image.jpg`, real Android launcher icons (**Basic Editorial**, **Crimson Reliquary**, **Material 3 Expressive**), interactive **10-Band 64-Bit Studio EQ** presets & **Personal Only Mode** toggle, prominent live **Active User Counter** telemetry pill in the Hero header (with grammatically accurate singular/plural copy), sandboxed `.sflx` Extension Support highlight, and synced `en`/`tr`/`ru` catalogs.
- **Full-Bleed Artwork & Theme Polish (`android`)**:
  - Enabled full-bleed Playlist, Album, and Artist hero covers across all three themes (**Basic**, **Crimson Reliquary**, **Material 3 Expressive**) with 2×2 collage fallbacks, and defaulted `fullScreenCoverArt` and `fullScreenDetailCover` to ON.
  - Polished **Material 3 Expressive** chrome (tonal `secondaryContainer` active nav pills, hairline card borders, active provider pill, cleaner mini player), added a new artwork-driven **Material 3 Now Playing** screen (`Material3NowPlaying.kt` with dynamic pastel/vivid/dark palette + automatic WCAG dark/light ink & status bar contrast, peeking horizontal cover carousel, short in-art quality tag + floating lyrics pill, minimalist scrubber, centered metadata, frameless transport, and clean audio/queue bottom bar), and polished **Settings** (tonal icon badges, `16.dp` grouped cards, localized streaming account labels, build flavor badge next to version).
- **Cleaner Download & Local Source Rules (`android`)**:
  - Removed redundant *Include Extensions* and *Include JioSaavn* download toggles (enabled extensions and JioSaavn are automatically utilized during download resolution, including `jiosaavn:` tracks under `LOSSLESS_FLAC`).
  - Removed *Attribute Personal Playlists to YouTube Music* from Sources so local/self-hosted playback always stays strictly local while remote services always report to their own active service.
  - Removed the `footerAboutUpdates` "no trackers or analytics SDKs" note in *Settings → Data & Updates*.

### Fixed
- **Website Release Links & Stats Hygiene (`website`)**: Upgraded `website/src/lib/release.ts` to resolve live GitHub `/releases/latest` (fallback `?per_page=5`) asset `browser_download_url` and filenames dynamically with `localStorage` caching and `releases/latest` offline/fallback targets, separated `Sonata-vX-GMS-arm64.apk` and `Sonata-vX-FOSS-arm64.apk` Android cards, added `sonata-vX-macos-arm64.tar.gz` macOS TUI download links, added `by_flavor` stats support and singular/plural live user counter display in Hero and Privacy, and fixed sticky navbar backdrop-blur compositing across dark, light, and mobile viewports.
- **Strict Provider Isolation & Exact Platform Quality Tags (`android`, `sonata-core`, `sonata-android`)**: Enforced exact native quality tags per tier across **Qobuz** (`format_id` 27/7/6/5), **Tidal** (`audioquality` `HI_RES_LOSSLESS`/`LOSSLESS`/`HIGH`/`LOW`), **Deezer** (`formats` `FLAC_24`/`FLAC`/`MP3_320`/`MP3_128`/`MP3_64`/`AAC_64`), and **YouTube Music** (`itag` 774/141/251/140/250/249/139); strictly disabled inactive or signed-out providers (including unauthenticated YouTube Music cipher warmup, streams, browse, mutations, and native lyrics); removed Disliked Songs UI across all Android themes and track menus; fixed Discord WebView login (Desktop UA, `WebSocket.prototype.send` & webpack token hooks, `@JavascriptInterface`, manual token fallback) and Gateway v10 Rich Presence auto-healing.
- **TUI Album Art in Ghostty inside tmux (`sonata-tui`, Fixes #3)**: Detected `$TMUX` + `allow-passthrough` (`on`/`all`) and `$GHOSTTY_RESOURCES_DIR`, wrapped Kitty graphics APC sequences (`\x1b_G...\x1b\\`) in tmux DCS passthrough (`\x1bPtmux;...\x1b\\` with doubled ESC bytes, keeping cursor positioning outside DCS), and automatically fell back to `Halfblocks` when `allow-passthrough` is disabled instead of rendering a blank artwork frame.
- **Desktop UI Stability, Context Menus, Playlist Deletion/Sorting, Layout Polish & WebKitGTK Performance (`sonata-desktop`, `sonata-runtime`, `desktop-ui`, `android`)**:
  - Eliminated Desktop and Fullscreen Lyrics lag/stutter on Linux WebKitGTK: removed continuous 60fps SVG wave animation (`WavyScrubber`), all `backdrop-blur` layers, per-row lyric `filter: blur(...)`, scroll-container `mask-image`, permanent `.art-zoom` `will-change: transform`, and 60fps karaoke `requestAnimationFrame` / `textShadow` / `backgroundClip` re-renders; switched `ImmersiveSyncedLyricsPanel` to index-only updates (`useActiveLyricIndices`), added a sleek CSS-animated "Loading lyrics..." stage, and disabled JioSaavn / Hi-Fi substitution / motion covers by default (`AppConfig::default()`, `SonataPreferences.kt`).
  - Polished the Material 3 Expressive Desktop UI for spatial layout, density, and visual hierarchy: flush tonal Sidebar + flat canvas, embedded TopBar search, persistent full-width `80px` 3-zone PlayerDock with floating Audio Quality / Normalize / Bit-Perfect popover, dense 3×3 Home track grid + frameless circular artists, Explore featured split card + 5-track preview, Search unified 40/60 Top Result split card + underline tabs, zero-noise Album/Artist heroes + elevated Artist Top Tracks card, full-viewport 36/64 Queue Overlay with active equalizer circle, and calm single-tone 40/60 Fullscreen Lyrics.
  - Disabled broken WebKitGTK DMA-BUF compositing on Linux (`WEBKIT_DISABLE_DMABUF_RENDERER=1`), stabilized `ArtworkImage`, fixed Tailwind v4 `@layer base`, added consistent right-click context menus across cards/tracks/sidebar/queue, synchronized playlist deletion and WebKitGTK drag-and-drop / directional sorting (`Title`/`Artist`/`Duration`), and eliminated layout overflows.
- **Desktop & TUI Active-Platform Sign-In State, Username & Avatar Sync (`sonata-desktop`, `desktop-ui`, `sonata-tui`)**: Fixed Desktop and TUI showing "Sign In" / guest status despite active **Deezer**, **Tidal**, **Qobuz**, or **YouTube Music** sessions; synced `ytm_profile` separately from the active provider profile, hydrated & cached the active platform's username and avatar on startup/switch/login across Desktop Sidebar/Settings/Library and TUI Header/Sidebar/Settings/Provider modals.
- **Android Unified Grab-and-Drag Reordering (`android`)**: Replaced fragile per-row drag handlers and up/down arrow buttons across Playlist/Collection track reordering (Basic, Crimson Reliquary, Material 3), Lyrics Provider Priority sheet, and Extensions Stream Priority tab with container-level `PointerEventPass.Initial` drag engines (`DragReorderList.kt`: `LazyListDragReorderState` + `ReorderableColumn`), occurrence-unique stable keys (`buildStableOccurrenceKeys`), parent scroll & `ModalBottomSheet` dismiss locking while dragging, paused background polling during drag, and guaranteed order commit on release/cancel.

## [1.1.7] - 2026-12-13

### Fixed
- Lossless FLAC downloads on Android now use a dedicated resolver that checks every provider and extension. A confirmed miss is reported as unavailable instead of an error, and extension failures are no longer hidden. When Opus fallback is allowed, an Opus stream is accepted rather than failing the download.
- Extension stream resolution tries the extension that owns the track first, and rejects lossless results whose format is not FLAC, ALAC, or Lossless.
- Hi-Fi stream lookup through InnerTube handles more responses.

## [1.1.6] - 2026-12-12

### Fixed
- Android prepares audio upgrades while the current track plays. It transfers the latest position and pause state once the replacement is ready. Unsupported sources leave the current player active.
- Android validates FLAC frames from supported single-track MP4 files and saves them as seekable FLAC audio. Browser verification can resume a matching pending request after an app restart.
- Android isolates verification cookies by extension on supported WebView versions. Session checks resume when internet access returns, and verification pages interrupted by a network error can reload automatically.
- Android preserves required extension request headers during playback and downloads. Sessions refresh on the server schedule while the app is running. Verification opens in Sonata and keeps the system browser available as an option.
- Android can apply a cached lossless stream while playing an older offline copy. With Lossless FLAC selected for downloads, Sonata queues existing lossy files for replacement and keeps the original until the new audio passes the codec check and the download index is saved.
- Cold-start playback restoration across Android, Desktop, and TUI now persists and restores the full playback queue, shuffle order/history, playlist context, and paused resume position instead of resetting to a single-track queue at `0:00`, so Repeat All continues cycling the restored playlist and Repeat Off with Endless mode transitions into endless radio when the queue ends.

## [1.1.5] - 2026-12-11

### Added

- **Android Home-Screen Music Widgets (`android`)**:
  - Added three launcher and in-app picker entries: the light/dark horizontal player with synced lyrics, the full-cover portrait player, and the stacked amber player with softened album art.
  - Connected the widgets to track artwork, playback progress, and transport controls. Portrait and amber support likes, and amber adds sharing, shuffle, and repeat.
  - Matched the configuration preview to the launcher widget.
  - Refined widget typography, artwork placement, and touch targets. Playback and track controls stay on the home screen, and sharing opens Android's share sheet.
  - Keep timed lyrics on the horizontal widget monotonic without stutter across clock corrections, remove button tap flash with transparent no-ripple touch targets, and adapt all three widgets to fill their resized launcher host bounds without wasted space.
- **Android Baseline Profile & Macrobenchmark Infrastructure (`android`)**:
  - Added a release-only `:baselineprofile` module with FOSS/GMS variant matching, an isolated Pixel 6 API 35 AOSP ATD managed emulator, deterministic startup/Home/Search profile journeys, and cold-start/Home-scroll/Search-open macrobenchmarks.
  - Wired generated profiles into release builds with dex layout optimization, added device-free source compilation to CI, and prohibited running profile instrumentation on user physical devices.

## [1.1.4] - 2026-12-08

### Added

- **10-Band Graphic + Parametric Studio Equalizer (`android`, `sonata-runtime`, `sonata-desktop`, `desktop-ui`, `sonata-tui`, `sonata-core`)**:
  - Upgraded the Sonata EQ system across all platforms from 5 bands to 10 ISO octave bands (`31 Hz`–`16 kHz`), `12` built-in presets (adding `Harman`, `Deep Sub`, `Rock`, `Classical`, `Treble Sparkle`, and `Podcast`), Preamp gain (`-12..+12 dB`), automatic legacy `5->10` log-frequency migration, and dynamic-length `ConnectAudioSettings.eq_bands_db`.
  - Added interactive frequency response curve visualization and EqualizerAPO AutoEQ `.txt` profile import in both Desktop `SettingsView` and Android `EqualizerStudioSheet`.
  - Added Android 64-bit RBJ biquad DSP studio engine (`EqualizerModels.kt`, `SonataDspAudioProcessor.kt`) with 5 filter topologies (`PK`, `LS`, `HS`, `LP`, `HP`), Bass/Treble tone shelves, Auto-Headroom, Soft Limiter, Mid/Side Stereo Width, BS2B-style Headphone Crossfeed, Stereo Balance, A/B Bypass comparison, and opt-in 32-band 512-pt Hann FFT spectrum visualization accessible from Now Playing, Audio Controls, Stats for Nerds, and Settings.

### Changed

- **Cross-Client Simplification & Dead-Code Cleanup (`sonata-core`, `sonata-runtime`, `sonata-desktop`, `desktop-ui`, `sonata-tui`, `android`, `website`, `packaging/`)**:
  - Consolidated DSP bit-transparency, effective EQ/preamp checks, mpv spawn/filter builders, private `0o600`/`0o700` file helpers, Automix window merge helpers, and browser OS profile lists across Rust crates; removed unused legacy tempo-stretch dependency, 6 dead UniFFI exports (with regenerated Kotlin bindings and `arm64-v8a` `jniLibs`), dead Desktop/TUI/Android UI components, unused i18n keys, unused Android resources, orphan screenshots, duplicate website logo, and obsolete `libayatana-appindicator` packaging dependencies.
  - Scoped `androidx.wear.compose:compose-ui-tooling` to `compileOnly` + `debugImplementation` so Android release APKs omit preview tooling.

### Fixed

- **Repeat All Playlist Looping, Smart Shuffle & Repeat UI Parity (`android`, `sonata-core`, `desktop-ui`)**:
  - Mapped `PlaybackService` / `QueueAwarePlayer` (with explicit Media3 `Player.Listener` forwarding) so single-item `ExoPlayer` stays at `REPEAT_MODE_OFF` during `REPEAT_MODE_ALL` (and when `sleepAtEndOfTrack` is active), allowing `onTrackEnded()` and `DualDeckCrossfadeController` to advance and loop the full playlist queue cleanly without swallowing playback state/clock events; wrapped `selectUpcomingPrecacheCandidates` across the queue boundary under `REPEAT_MODE_ALL`.
  - Upgraded Shuffle to smart artist-spread Fisher-Yates (`PlaybackQueueShuffler.smartShuffle` / `reshuffleForRepeatCycle` on Android, cycle-aware artist-spread shuffle in `sonata-core`), reshuffling into a fresh boundary-safe cycle when Repeat All wraps instead of replaying the initial order, and shifted Endless Autoplay seeds (`buildEndlessSeeds`) to a recent sliding vibe window.
  - Added adjacent next + previous track pre-caching and background quality pre-upgrading (`selectAdjacentPrecacheCandidates` + `resolveQualityUpgradeForTrack`) so instant skips and Automix transitions use already-upgraded streams.
  - Updated manual `Next` across `sonata-core` (`PlaybackState::manual_next_index`) and Android (`PlaybackQueueShuffler.nextIndex(isAutoAdvance = false)`) so `RepeatMode::One` / `REPEAT_MODE_ONE` loops the current track on natural completion while letting manual Next advance in the queue, and preserved history/upcoming index remapping on queue mutations.
  - Fixed `RepeatMode` snake_case serialization parity (`"off"` / `"all"` / `"one"`) across `desktop-ui` components (`PlayerDock`, `QueuePanel`, `ImmersiveLyricsView`, `CommandPalette`) and localized playlist/track repeat tooltips and labels.

- **End-to-End Automix Early Transitions & Streaming Analysis (`android`, `sonata-core`, `sonata-runtime`)**:
  - Enabled beat-aligned Automix transitions with a default `8s` overlap (`DEFAULT_AUTOMIX_OVERLAP_SECS`) even when the standalone plain Crossfade toggle is OFF across `sonata-core`, `sonata-runtime`, and Android `PlaybackQueueController`/`AndroidAutomixEngine`.
  - Isolated per-deck `DefaultLoadControl` instances in `PlaybackService`, preserved standby pre-buffering on manual seeks near the end (`onSeekKeepStandby`), removed 50 Hz Sonic WSOLA tempo-ramp/loop-seek jitter, and added peak-safe dual-deck headroom scaling (`computePeakSafeOverlapPair`) with `20 ms` DSP gain slewing for artifact-free mixes.
  - Extended Android `MediaCodecAutomixPcmDecoder` to analyze online HTTP/HTTPS streams (`YTM`, `JioSaavn`, self-hosted) with bounded private `0o600` temp-file fallback, cross-origin redirect header stripping, truncated outro fallback, and guaranteed cleanup; fixed `mergeTrackAnalyses` outro vocal splicing across Rust and Android, eliminated `inFlightPrefetch` race drops via shared `CompletableDeferred` stream resolution, deferred transient bypass caching while `durationMs` is still `0`, and added `10s` early muted `standbyPlayer` pre-buffering with `20ms` near-cue polling in `DualDeckCrossfadeController`.

- **Cross-Platform DSP, Server Editor, UI & Equalizer Fixes (`sonata-runtime`, `sonata-desktop`, `desktop-ui`, `sonata-tui`, `android`)**:
  - Applied EQ `preamp_db` in `DualDeckMpvDriver`, fixed EQ trim algebraic cancellation and canonical `"Harman"` preset cycling in TUI, fixed Windows `yt-dlp` cookie argument formatting and Windows Discord named-pipe discovery, preserved existing server credentials and `enabled` state when editing profiles in Desktop `serverEditor` (plus wired SMB `share`), fixed Desktop `PlayerDock` lyrics toggle, `TrackRow` double-click duplicate playback, and `Modals` YTM playlist filter.
  - Fixed Android `EqualizerStudioSheet` losing edits on dismiss, spinning its spectrum `LaunchedEffect` while paused, rendering low-contrast switches/filter chips in Basic Dark theme, and scrolling the parent sheet while dragging vertical EQ sliders/curve; defaulted Android lyrics translation (`"auto"`) to follow the active app/device language.

## [1.1.3] - 2026-12-06

### Added

- **Android GMS / FOSS Flavors & Wear OS Sync (`android`, `sonata-core`)**:
  - Split Android builds into side-by-side installable `foss` (`dev.sonata.android.foss`) and `gms` (`dev.sonata.android`) product flavors with GMS-preferred APK asset selection in `sonata-core::updater` and `ApkUpdater.kt`.
  - Added Wear OS Companion / session sync support (`WearSessionSync`, `WatchSessionSyncDialog`, `ui/wear/`, `WearStrings`), theme-matched dynamic launcher icons (`LauncherIconManager` for Basic, Crimson, Material 3), lyric share/video export (`LyricShareSheet`, `LyricVideoExporter`), and lyric font customization (`LyricFontRepository`, `LyricFontPickerSheet`).
- **Unique Keyframe-Only Mood & Radio Station WebP Artwork (`android`)**:
  - Generated 23 unique seamless 3.0s (`320x180`, keyframe-only `VP8`, zero `ALPH` delta frames) animated WebP loops and static JPEG posters (`mood_*` + `radio_mood_*`), plus `RadioMoodStationArtwork` for Radio mood stations.

### Changed

- **Unified Home Layout & Fast SWR Caching (`android`, `sonata-core`)**:
  - Aligned Basic, Crimson Reliquary, and Material 3 Home screens (`HomeShelfLayout` 4-row track pagers, widescreen video shelves, unified `Recents`, `Find Your Mood` after lead shelf, and direct video launch for Music Videos).
  - Decoupled Home cold-start fetches, added bounded YTM ID/playlist/home-chip caches in `sonata-core`, and added `HomeFeedSwrCache` (`0o600`) with instant cached hydration for Home, playlists, albums, and artists.
- **CI & Release Packaging Updates (`.github/workflows/`)**:
  - Updated `ci.yml` Android Gradle tasks for `foss`/`gms` flavors (`testFossDebugUnitTest`, `testGmsDebugUnitTest`, `connectedFossDebugAndroidTest`), added manual SemVer bump/hotfix support in `release.yml`, and hardened `sdkmanager` `build-tools;35.0.0` provisioning.

### Fixed

- **Android UI, Lyrics Controls & WebP Decoding (`android`)**:
  - Locked floating Romanize/Translate lyrics buttons to neutral dark translucent glass with white borders (`EnhancedLyricsPanel`), fixed scroll-hiding player controls behavior, replaced theme dividers, and ensured `AnimatedWebpPosterView` restarts recycled `AnimatedImageDrawable` instances cleanly without black block tearing.
- **TUI Shutdown & Automix ONNX Manifests (`sonata-tui`, `sonata-core`, `scripts/`)**:
  - Handled TTY hangup (`POLLHUP`/`POLLERR`/`POLLNVAL`) and `SIGINT` alongside terminal draw error guards in `sonata-tui`, and supported `releases/latest` `automix-models-manifest.json` tag validation in `sonata-core`.

## [1.1.2] - 2026-12-01

### Added

- **Resilient Android Background Downloads & Queue Deduplication (`android`)**:
  - Replaced competing per-playlist download coroutines with a centralized reference-counted `DownloadQueueCoordinator`, canonical `VL`-prefixed collection ID ownership, and isolated per-playlist UI sync/loading indicators across `DetailScreen` and `HeldContextMenu`.
  - Added `DownloadForegroundService` (`dataSync` + bounded `PARTIAL_WAKE_LOCK`), `DownloadResumeScheduler` / `DownloadResumeJobService`, persisted pending queues, mid-transfer Wi-Fi enforcement (`evaluateNetworkState`), `ConnectivityManager.NetworkCallback` auto-resume on network/Wi-Fi recovery, localized waiting notifications (`en`/`tr`/`ru`), and bounded retries for transient online errors.
- **Desktop YouTube Music Playlist Editor & Track Reordering (`sonata-core`, `sonata-runtime`, `sonata-desktop`, `desktop-ui`)**:
  - Added `YtMusicClient::move_playlist_track` (`ACTION_MOVE_VIDEO_BEFORE`) and `ReorderPlaylistTrack` IPC/backend support with optimistic reordering, SQLite cache invalidation, and automatic rollback on failure across `AlbumView` and the playlist editor modal.
  - Redesigned the `EditPlaylist` modal with a click-and-drop visual cover image picker (PNG/JPEG/WebP preview + base64 upload), description and visibility controls (`PRIVATE`/`UNLISTED`/`PUBLIC`), and inline drag/button track reordering synced directly to YouTube Music.

- **Auto-Download Liked Music & Synced Playlist Offline Toggle (`sonata-runtime`, `sonata-desktop`, `desktop-ui`, `sonata-tui`, `android`)**:
  - Added reference-counted offline ownership (`manual_download`, `collection_tracks`, and `synced_collections` schema v2/v3 on Linux; `syncedCollectionIds`, `manualDownload`, and persisted `synced_collections_v1` on Android) so enabling Auto-Download Liked Music automatically syncs Liked Music (`VLLM`), auto-downloads newly liked songs, and safely prunes unliked/removed tracks only when neither manually downloaded nor owned by another synced playlist.
  - Added playlist offline sync toggling and cross-playlist download deduplication (attaching shared or in-flight track ownership without duplicate queues or disk writes), clickable cancellation/removal of synced playlists on Desktop (`Remove downloaded playlist`) and Android (`DownloadDone` / progress button toggle), and automatic offline downloading/pruning when adding or removing tracks or reopening synced playlists.
- **Desktop Playlist Editing, Deletion & Drag Reordering (`sonata-desktop`, `desktop-ui`)**:
  - Exposed personal and editable YouTube Music playlist editing (title/description/optional cover path), personal playlist deletion confirmation, and Move Up/Down + HTML5 drag-and-drop track reordering (`ReorderPersonalPlaylistTrack`) across `AlbumView`, `LibraryView`, `Modals`, and `TrackRow`.
- **Full TUI Mouse Control (`sonata-tui`)**:
  - Extended `UiRects` and `ModalMouseRects` with full mouse routing across sidebar library source tabs, player toolbar buttons (shuffle, repeat, like, mute, settings, equalizer, listening stats, help, mini mode), synced lyrics click-to-seek and offset `[-]`/`[+]` controls, Equalizer band click/drag/wheel and preset/Auto-EQ buttons, Listening Stats / Server Browser tabs, Settings/ThemePicker rows, and `[×]` / outside-popup modal dismissal.
- **Lyrics Providers & Cross-Client Sync (`sonata-core`, `desktop-ui`, `android`)**:
  - Added the public **Unison** (`unison.betterlyrics.org`) community word/line-synced lyrics provider, upgraded `lrc.red` lookup to try `/match.json` before `/search.json`, and expanded LyricsPlus v2 mirror coverage in `sonata-core`.
  - Added organic sine-bell word lift, softer feathered karaoke sweeps, depth-of-field inactive blur (clearing on hover/manual scroll), and animated 3-dot instrumental break indicators in Desktop `ImmersiveLyricsView`, plus matching draw-phase animated `InstrumentalBreakDots` (including intro breaks) in Android `EnhancedLyricsPanel`.

### Changed

- **Android ViewModel, UI State Slices & Service Modularization (`android`, `sonata-android`)**:
  - Decomposed `SonataViewModel.kt` into focused domain controllers under `viewmodel/` (`AuthAndEngineController`, `ServersAndSourcesController`, `SearchAndExploreController`, `DownloadsController`, `LibraryAndPlaylistsController`, `EcosystemAndStatsController`, `VideoAndRadioController`, `PlaybackQueueController`), split the 105-field `SonataUiState` into 12 `@Immutable` `StateFlow` slices (`UiStateSlices.kt`) collected at leaf composables, and bounded in-memory caches via `BoundedCaches.kt` (`putBounded`, `TimedBoundedCache`).
  - Modularized `PlaybackService.kt` into `playback/AudioOutputDeviceRouter.kt`, `DualDeckCrossfadeController.kt`, `SonataMediaSessionController.kt`, and `SonataMediaDataSource.kt` while preserving `PlaybackOrchestrator` and `EndedStateTransitionGuard` invariants.
  - Consolidated `SmbClient.kt` lyrics and FLAC tag/picture parsing onto `sonata-core` (`parse_lyrics_auto`, `parse_ttml`, `parse_flac_header_bytes_with_picture`) via UniFFI (`sonata-android`) and removed the dead `SonataWidgetProvider.kt` / `SonataWidgetControlReceiver` code.
- **Desktop & TUI Modularization, Sliced IPC & Cleanup (`sonata-desktop`, `desktop-ui`, `sonata-tui`)**:
  - Split `sonata-desktop` `backend/mod.rs`, `backend/library.rs`, and `ipc.rs` into domain submodules, added revisioned `SnapshotRevisions` / `SnapshotDelta` IPC updates alongside narrowed `useShallow` Zustand selectors in `desktop-ui`, and removed 12 legacy fields from `DesktopSettings`.
  - Split `sonata-tui` `ui/modals.rs` and `input.rs` into `ui/modals/*` and `input/*` submodules, coalesced `term_rx` event draining, and avoided double-writes on downloads via `DownloadStore::adopt_track_from_file_async`.
  - Uninstalled unused npm dependencies across `desktop-ui` (`@tanstack/react-virtual`, `@radix-ui/react-popover`, `@radix-ui/react-scroll-area`) and `website` (`@radix-ui/react-tooltip`) with synced lockfiles.
- **Install Scripts, CI, Flatpak & Website Hardening (`install.sh`, `install-desktop.sh`, `scripts/`, `.github/`, `packaging/flatpak/`, `website/`)**:
  - Extracted shared POSIX installer helpers into `scripts/install-common.sh` with deterministic `scripts/sync_install_scripts.sh` (`--check` enforced in `scripts/check_boundaries.sh`), removed legacy pre-Tauri apt packages from `.github/workflows/{ci,release}.yml`, pinned `actions/setup-python` in `automix-models.yml`, tightened `check_boundaries.sh` (`normal,build,no-proc-macro` tree checks and fail-closed `rg` wrappers), and added static CLI `ffmpeg` 7.1.5 + offline npm cache configuration to `packaging/flatpak/dev.sonata.Desktop.yml`.
  - Removed hardcoded `DEFAULT_VERSION` in `website/src/lib/release.ts` (derived from `package.json`) and stale `v1.0.6` placeholder in `.github/ISSUE_TEMPLATE/bug_report.yml`, and localized remaining `DownloadSection`, `EngineSection` SVG, `Navbar`, `sonata-core`/`sonata-runtime` (`shelf_*_mixes`, `RepeatMode::i18n_key`, `SONATA_USER_AGENT`), and Android strings across `en`/`tr`/`ru`.

### Fixed

- **Security, Hardcoding & Async I/O (`sonata-core`, `sonata-runtime`, `sonata-desktop`, `sonata-tui`)**:
  - Replaced hand-rolled `constant_time_eq` in `sonata_core::connect` with CSPRNG-keyed `hmac::Mac::verify_slice`, unified private atomic writes (`0o700` dir, `0o600` file, `sync_all`, `drop(file)` before rename) under `write_private_file_atomic`, and replaced remaining unbounded `.json()`/`.text()` HTTP reads with `read_response_json_limited` / `read_response_text_limited`.
  - Removed the hardcoded `fHI8X4OXluQ` probe video ID and `yt-dlp-wins` prelude in `cipher.rs` in favor of dynamic `video_id`-scoped `base.js` discovery, gated legacy SQLite `saavncdn` cleanup behind `CACHE_SCHEMA_VERSION = 5`, added `MediaCacheMaintenanceHandle` abort-on-drop, skipped duplicate `/player` POST calls in `report_watchtime`, reused shared HTTP clients, and offloaded remaining synchronous SQLite/FS/`canonicalize` paths off async/UI threads.

- **Lyrics Credit & Header Filtering (`sonata-core`)**:
  - Expanded `is_generic_credit_line` and `is_track_title_artist_header` across `parse_lyrics_auto`, `usable_synced_lyrics`, and `usable_plain_lyrics` to strip leading/trailing `"Artist - Title"` headers, CJK KuGou/NetEase/QQ credits, section labels (`[Intro]`, `[Verse 1]`), and platform watermarks while preserving real mid-song lyrics and cleaning cached `.lrc`/SQLite entries on read.
- **Android Automix, Playback, Downloads & UI Keys (`android`)**:
  - Fixed `MediaCodecAutomixPcmDecoder.decodeWindow` infinite drain loop and `MediaCodec`/IO-thread leaks by signaling `BUFFER_FLAG_END_OF_STREAM` when exceeding the bounded window, checking `ensureActive()`, updating `maxWindowFrames` on `INFO_OUTPUT_FORMAT_CHANGED`, and bounding consecutive `INFO_TRY_AGAIN_LATER` retries after EOS.
  - Paused `outgoingPlayer` and released `standbyPlayer` on audio-focus loss / `playWhenReady` changes during dual-deck crossfades, and preserved active Automix tempo ramps across `PlaybackAudioBridge.syncAllTo` in `promoteStandbyDeck`.
  - Fixed `setSleepTimerImpl` to pause active Sonata Connect remote peers and wait for ExoPlayer sink drain before resetting `sleepFadeMultiplier` to `1.0f`.
  - Trimmed `state.query` comparisons in `search()` so trailing whitespace no longer drops Personal Only / Server results or leaves `serverSearchLoading` spinning.
  - Rejected unexpected `200 OK` / mismatched `Content-Range` responses on non-zero offsets in `DownloadManager.streamChunkedHttpRanges`, and preserved companion offline video metadata when re-downloading track audio.
  - Disambiguated remaining `LazyRow`/`LazyColumn` item keys with indices/deduplication across `HomeScreen`, `ExploreScreen`, and `ServersScreen`.
  - Configured `MediaLibrarySession` with an immutable `MainActivity` `sessionActivity` `PendingIntent`, `DefaultMediaNotificationProvider` (`ic_sonata_moon`), and `MEDIA_BUTTON` manifest filter on `PlaybackService` so Samsung One UI `MediaOngoingActivity` / status-bar Now Bar pill and notification tap-to-open populate reliably.
- **Desktop, Core & Runtime (`sonata-core`, `sonata-runtime`, `sonata-desktop`, `desktop-ui`)**:
  - Allowed Sonata's dedicated downloads `artwork/` directory in `is_safe_asset_scope_dir` / `tauri.conf.json`, moved WebDAV cover caching into `<cache_dir>/art/webdav/` with `ServerClient::with_cache_dir` and `Url::from_file_path`, and decoded `file://` URLs before `convertFileSrc` in `resolveArtworkSrc`.
  - Cancelled active dual-deck overlap / LoopMix loops when `tick_sleep_timer()` enters fade-out or expires.
  - Persisted explicit `is_artist` on `PinnedCollection` (with `UC...` and `en`/`tr`/`ru` fallbacks) so pinned artists open as `Artist` across locales.
  - Routed blank-username secrets in the Add Music Server modal to Jellyfin `api_key` and WebDAV `bearer_token`, and switched "Download All" in `AlbumView` and `ArtistView` to `DownloadCollection`.

## [1.1.1] - 2026-11-30

### Fixed

- **Android Stability, Auth & State Sync (`android`, `sonata-android`)**:
  - Guarded all `SonataViewModel` engine access paths with `requireEngineOrNull()` and lock-safe bootstrap retry so engine initialization errors surface localized UI errors instead of crashing.
  - Cleared all account caches, preference keys, pending overrides, and feed cooldown timestamps on `signOut()` and `completeLogin()` to prevent cross-account bleed and stale Home feeds.
  - Ensured `SmartOfflineSyncCoordinator` and cold-launch bootstrap await `preferences.ensureLoadedState()` before reading settings.
  - Replaced out-of-order `Dispatchers.IO` drag-reorder writes with a sequential FIFO channel and generation-gated snapshots, added TTL-scoped pending overrides for Artist follow / Saved playlists / Liked Songs, deduplicated Compose `LazyColumn`/`LazyRow` keys, fixed Artist Latest Release save button, open Downloads refresh on delete, single-track reorder banner visibility, and `CancellationException`-safe `runSuspendCatching`.
  - Enforced post-DNS LAN HTTP transport validation in `SonataAndroidEngine::resolve_stream`, atomic unique temp files and playlist cache invalidation for `android_playlists.json`.
- **Rust Core & Providers (`sonata-core`)**:
  - Made `CacheDb::clear_lyrics_cache()` synchronous, offloaded `download_automix_models` disk I/O + SHA-256 verification with `Drop`-guarded `.part` cleanup, prevented transient Brand Account scope errors from poisoning sessions, validated InnerTube mutation/feedback responses and `VLLM`/`LM` removals, fixed empty playlist / truncated pagination caching, `jio:` stream cache invalidation, region-only `set_language` cache clears, and Genius lyrics plain-text fallback.
- **Desktop, Runtime & TUI (`sonata-runtime`, `sonata-desktop`, `desktop-ui`, `sonata-tui`)**:
  - Fixed `SetSleepTimer` minutes-to-seconds conversion, replaced partial `snapshot_structure_fingerprint` with monotonic `snapshot_revision`, preserved `originalIndex` when removing filtered/sorted playlist tracks in `AlbumView`, and synced like/unlike state with `VLLM` removal and rollback across Desktop, TUI, and `PlaybackSession`.
  - Scoped Dual-Deck Automix tempo ramps to the active deck only (`set_active_speed`), fixed `MoveQueueItem` index arithmetic with duplicate track IDs, reset `mpv` codec/audio telemetry at track boundaries, guarded macOS/Windows `souvlaki` metadata/duration updates, fixed frameless window controls with compact Queue open, hardened Desktop `sign_out()`, and switched `path_to_file_url` to `reqwest::Url::from_file_path`.
- **CI**: Fixed `android-instrumented` macOS `pipefail` / BSD `find -quit` failures in `.github/workflows/ci.yml` and removed the AI issue triage workflow.

## [1.1.0] - 2026-11-30

### Changed

- Android now confirms YouTube Music session import explicitly, supports first-party secure cookies, preserves other WebView sessions, and allows retry after persistence errors.
- Android uses new Library artwork and a crescent launcher icon.
- Media diagnostics omit playback URLs and sign-out handles deletion failures.

## [1.0.12] - 2026-11-30

### Fixed

- **Android YouTube Music Sign-In**: Complete sign-in when the YouTube Music session is available after the Google redirect, even if the WebView page is still loading.
- **Android YouTube Music Session Persistence**: Save login sessions atomically and report storage failures before marking the user signed in.
- **Android Playlist Shuffle Glow**: Draw the active Shuffle button’s glow without an elevation shadow in the Basic dark theme.

## [1.0.11] - 2026-11-30

### Added

- **Android Playlist Reordering, Disliked Songs, Artist Follow Sync & Silent Download Notifications (`sonata-core`, `sonata-android`, `android`)**:
  - Added YouTube Music artist channel subscription parsing (`channel_id`, `is_subscribed`) and `set_artist_subscription` (`subscription/subscribe` / `subscription/unsubscribe`) sync, wired to a persistent glowing-white Follow star button on the Android Artist screen.
  - Added reversible YouTube Music `Dislike` + `feedback` ("Not interested" dismiss & undo token) algorithm syncing (`set_dislike_flag`), recommendation/Home/Explore/Radio exclusion, and a bottom-of-Library **Disliked Songs** playlist where dislikes can be reviewed and removed cleanly.
  - Added playlist track reordering (`reorder_personal_playlist_track` + local/custom order persistence) with drag handles and up/down controls, a compact 4-button Playlist Hero header (`[Shuffle]` `[Play]` `[Download]` `[⋯]`) with persisted per-playlist Shuffle toggle, redesigned `StatsScreen` + `LibraryListeningStatsCard`, custom background artwork on non-clickable Library Experience cards, exclusive `Download` / `Remove Download` track menu actions, deterministic single-shuffle (`PlaybackQueueShuffler`), LIFO `Add to Queue` / `Play Next` insertion, and silent determinate download progress notifications (`DownloadNotificationController`) with full `en`/`tr`/`ru` localization.

- **Automix Phase 3B: Tempo-Ramping, Instrumental LoopMix & Mixing UI (`sonata-core`, `sonata-runtime`, `sonata-desktop`, `desktop-ui`, `sonata-tui`, `sonata-android`, `android`)**: Added pitch-preserving raised-cosine tempo-ramping (`compute_tempo_ramp_ratio`) and instrumental `LoopMix` planning/synthesis (`TransitionKind::LoopMix`, `plan_instrumental_loopmix`, `synthesize_loopmix_tail`) in `sonata-core`, live `mpv` A-B loop & tempo-ramp dual-deck overlap (`MixingState`, `SessionEvent::MixingStateChanged`) in `sonata-runtime`, Android UniFFI & ExoPlayer tempo-ramp/loop playback, and localized `en`/`tr`/`ru` live **Mixing** progress, BPM glide, and LoopMix bar indicators across Desktop, TUI, and Android.
- **Automix Phase 3A: Beat-Aligned & Vocal-Aware ONNX Transitions (`sonata-core`, `sonata-runtime`, `sonata-desktop`, `desktop-ui`, `sonata-tui`, `sonata-android`, `android`)**: Added pure-Rust Automix log-Mel & stereo STFT DSP, SQLite `track_analysis` schema v4, SHA-256-verified `automix-models-v1` ONNX model management, and `TransitionPlanner` (`sonata_core::automix`), backed by dynamic-loading `ort` `OrtAutomixBackend` + bounded 45s `ffmpeg` PCM decoding in `sonata-runtime` (`DualDeckMpvDriver::start_overlap_next_at`), on-device `onnxruntime-android` + `MediaCodec` decoding on Android, opt-in Settings toggles & model controls (`false` by default) with `en`/`tr`/`ru` localization, and `THIRD_PARTY_NOTICES.md`.
- **True Overlapping Dual-Deck Crossfade (`sonata-core`, `sonata-runtime`, `sonata-desktop`, `desktop-ui`, `sonata-tui`)**: Added shared crossfade policy evaluation and equal-power quarter-sine/cosine gain curves (`sonata_core::player::crossfade`) backed by `DualDeckMpvDriver` (primary Deck A + lazily spawned `-b` standby Deck B with active-deck event relay filtering and single-deck equal-power fallback), 20s lookahead pre-resolution, 1.5s playback-start buffer hold, 50ms lockstep pause/resume overlap ramps, cancellation on seek/skip/stop, and automatic bypass & standby teardown on Exclusive Mode, Video Mode, Repeat-One, and consecutive same-album tracks across Desktop and TUI with `en`/`tr`/`ru` localization.
- **Android Smart Offline Sync (`android`)**: Added budget-bounded (`1–20 GB`) Smart Offline Sync for pinned playlists/albums and Liked Songs (`SmartOfflineSyncPlanner`, `SmartOfflineSyncCoordinator`, `SmartOfflineSyncScheduler`, `SmartOfflineSyncJobService`) with Wi-Fi-only metered network guarding, secret-free backup JSON persistence, live `Downloads` settings and manager status/budget controls, and `en`/`tr`/`ru` localization.
- **Sonata Connect Remote Audio Controls & Live Pipeline Telemetry (`sonata-core`, `sonata-desktop`, `sonata-tui`, `android`)**: Extended `ConnectStateSnapshot` (`ConnectAudioSettings`, `ConnectAudioPipeline`) and `ConnectCommand` (`SetEqualizer`, `SetNormalization`, `SetAudioDevice`, `SetAudioExclusive`) backward-compatibly, served live audio settings, output devices, and 4-stage `AudioPipeline` telemetry from Desktop and TUI hosts with `config.toml` persistence and per-device Auto-EQ, and added monochrome Remote Audio Pipeline and Remote Audio Controls cards in Android's `ConnectSheet` with `en`/`tr`/`ru` localization.
- **M3U8/JSON Playlist Import, Export & Duplicate Removal (`sonata-core`, `sonata-runtime`, `sonata-android`, `sonata-desktop`, `desktop-ui`, `sonata-tui`, `android`)**: Added portable extended M3U8 (`#EXTM3U`, `#PLAYLIST:`, `#EXTINF:`, `#EXT-SONATA-ID:`, `#EXT-SONATA-ALBUM:`) and versioned JSON (`PlaylistExportEnvelope`) playlist export, 16 MiB-bounded M3U8/JSON import, and order-preserving duplicate track removal (`PersonalPlaylistStore::{import_content, import_from_file, export_to_file, deduplicate}`, `deduplicate_tracks`) across Desktop (`format_playlist_export`, `AlbumView`, `LibraryView`, Command Palette), TUI (`u` import modal, `M`/`J` export, `U` deduplicate), and Android (UniFFI async engine methods, `OpenDocument` import, `CreateDocument` export, and personal-playlist deduplication with `en`/`tr`/`ru` localization).
- **Always-on-Top Mini-Player (`sonata-desktop`, `desktop-ui`)**: Added a compact, draggable matte-obsidian floating Mini-Player (`MiniPlayerView.tsx`, `TopBar` toggle, `Shift+M` shortcut, Command Palette action) backed by `window_set_mini_mode` with window bounds save/restore, clickable progress/seek bar, transport and like controls, expand/close actions, and `en`/`tr`/`ru` localization while preserving navigation state.
- **Drag-and-Drop Queue Reordering & Save Queue as Personal Playlist (`sonata-core`, `sonata-runtime`, `sonata-desktop`, `desktop-ui`)**: Added `GripVertical` HTML5 drag-and-drop reordering (`MoveQueueItem`) alongside Up/Down arrows in `QueuePanel.tsx`, plus saving the active playback queue atomically as a personal playlist (`PersonalPlaylistStore::create_with_tracks`, `SaveQueueAsPersonalPlaylist`, `QueuePanel` `ListPlus` button, `Modals` dialog, Command Palette action, and `en`/`tr`/`ru` localization).
- **Desktop Command Palette (`desktop-ui`)**: Added a keyboard-driven `Ctrl+K` / `Cmd+K` Command Palette (`CommandPalette.tsx`, with a compact `TopBar` launcher outside hero overlays) featuring live search, filtered playlists and tracks from active state, built-in and custom 5-band EQ presets, live output device switching, exclusive mode & normalization toggles, Theme (`System` / `Dark` / `Light`), view navigation, Sleep Timer, Stats for Nerds (`audioPipeline`) modal, playback controls, and `en`/`tr`/`ru` localization.
- **Persistent Per-Track Lyrics Sync Offset (`sonata-core`, `sonata-runtime`, `sonata-desktop`, `desktop-ui`, `sonata-tui`)**: Added per-track lyrics timing offset persistence in SQLite (`lyrics_offsets` table keyed by `track_id` and `track_id:video`, clamped to `[-5000ms, +5000ms]` in `±100ms` steps, automatic row deletion at `0ms`), Desktop Immersive Lyrics `-100ms` / reset / `+100ms` toolbar pill, TUI Lyrics pane controls (`{`, `}`, `\`) with active offset badge, `lyrics.json`/`now_playing.json` export sync, and `en`/`tr`/`ru` localization.
- **Custom 5-Band EQ Presets & Automatic Per-Device EQ Switching (`sonata-runtime`, `sonata-desktop`, `desktop-ui`, `sonata-tui`, `android`)**: Added named user-defined 5-band EQ presets (save, apply, delete with reserved built-in name protection and stale device-binding pruning) and automatic per-output-device EQ profile switching (`device_auto_eq_enabled` and `device_eq_profiles` on Desktop/TUI; `AudioDeviceCallback`-backed Bluetooth/USB/Wired/Speaker routing on Android) with deduplicated manual-slider preservation, backup JSON round-trip, and `en`/`tr`/`ru` localization.
- **macOS Terminal Client Support (`sonata-tui`, `.github/workflows`, `README.md`, `docs`)**: Guarded Linux-only MPRIS items for zero-warning macOS builds, added iTerm2 graphics protocol fallback detection, added macOS `sonata-tui` clippy/test/release checks in CI, and added `sonata-v<version>-macos-arm64.tar.gz` release packaging.
- **Android 4-Mode Loudness Normalization & ReplayGain Tag Parser (`sonata-core`, `sonata-android`, `android`)**: Added pure-Rust FLAC/ID3v2/Opus/MP4 ReplayGain tag parsing (`read_replaygain_tags` via UniFFI), replaced Android's `LoudnessEnhancer` toggle with a 4-mode `SonataDspAudioProcessor` normalization stage (`Off`, `ReplayGain Track`, `ReplayGain Album`, `Dynamic` targeting `-14 dBFS` RMS with `-50 dBFS` silence gate and `<= 0.98` soft peak limiter), Media3 stream metadata ReplayGain extraction, `AudioPipelineModal` normalization status + live gain readout, legacy preference migration, and `en`/`tr`/`ru` localization.
- **5-Band Equalizer & 4-Mode Loudness Normalization (`sonata-runtime`, `sonata-desktop`, `desktop-ui`, `sonata-tui`)**: Added Android-parity 5-band peaking EQ (`60`, `230`, `910`, `3600`, `14000` Hz, `Q=1.0`, `-12..+12 dB` in `0.5 dB` steps, automatic negative headroom trim, 6 presets + `Custom`, Flat EQ filter bypass) and 4-mode loudness normalization (`Off`, `ReplayGain Track`, `ReplayGain Album`, `Dynamic` EBU R128 `-14 LUFS`) with live `mpv` filter updates, Desktop Settings controls, TUI Equalizer modal (`A`), and `en`/`tr`/`ru` localization.
- **Audio Output Device Picker, Exclusive Mode & 4-Stage Audio Pipeline Inspector (`sonata-runtime`, `sonata-desktop`, `desktop-ui`, `sonata-tui`, `docs`)**: Added selectable output devices (`audio_device` with virtual ALSA plugin filtering and safe `"auto"` fallback when unplugged without overwriting saved config), hardware Exclusive Mode (`audio_exclusive`), a 4-stage "Stats for Nerds" `AudioPipeline` inspector (Desktop `AudioPipelineModal` from Settings & Immersive Lyrics; TUI `'I'` modal), `Native Rate` vs `Resampled` detection, `now_playing.json` v2 `audio` telemetry (`docs/integrations.md`), and `en`/`tr`/`ru` localization.

### Changed

- **Android Per-Track Lyrics Sync Offset Step Alignment (`android`)**: Aligned `LyricsOffsetStepperRow` and `stepTrackLyricOffsetMs` from `±250ms` to `±100ms` (`[-5000ms, +5000ms]`), isolated video-mode storage keys (`trackId:video`), added tap/long-press reset formatting, and unified `effectiveLyricsPositionMs` / `lyricSeekTargetMs` sign math across Desktop, TUI, and Android.
- **Rust Dependency & Audit Hygiene (`Cargo.toml`, `Cargo.lock`, `.cargo/audit.toml`)**: Dropped `ratatui-image`'s `image-defaults` feature to eliminate unmaintained `paste` (`RUSTSEC-2024-0436`), `ravif`, and `rav1e` from `Cargo.lock`, and documented the remaining upstream transitive Tauri/GTK/`zbus`/`uniffi-bindgen` advisories in `.cargo/audit.toml`.

### Fixed

- **Desktop Wayland GTK Titlebar Warning (`sonata-desktop`)**: Start the main Tauri window hidden and show it in `setup` after platform titlebar configuration to eliminate the startup `gtk_window_set_titlebar() called on a realized window` warning on Wayland.
- **Android Instrumented Compose UI Tests (`android`)**: Aligned `SonataComposeUiTest.kt` with the updated Connect approval flow (`onRequestPairApproval`, `onCancelPairing`) and disambiguated the search bar node matcher.

## [1.0.10] - 2026-11-27

### Added

- **Project Website & Updated v1.0.10 Docs (`website`, `.github/workflows/pages.yml`, `README.md`, `PRIVACY.md`, `docs`)**: Added a fast static GitHub Pages showcase website (`Vite + React 19 + TypeScript + Tailwind CSS v4 + shadcn/ui`, `en`/`tr`/`ru` localization, Dark & Light modes) and updated documentation to reflect the unified monochrome `Basic` Android theme and shipped `v1.0.10` features.
- **Sonata Connect Interactive Approval, Trusted Devices & Now Playing Switcher (`sonata-core`, `sonata-runtime`, `sonata-desktop`, `sonata-tui`, `android`)**:
  - Bound Sonata Connect to fixed default TCP port `45390` (with ephemeral fallback if busy) alongside UDP discovery port `45389`, aligned Android and Rust JSON wire schemas (`PairRequest`, `PairAck` token, `ConnectStateSnapshot`, `snake_case` commands), and preserved the active Connect PIN when saving settings or updating the device name.
  - Added interactive Approve/Reject pairing request endpoints (`POST /connect/pair/request`, `GET /connect/pair/status`, `GET /connect/trust`) with pop-up approval modals on Desktop and TUI, plus persistent trusted device storage without auto-connecting until explicitly chosen by the user.
  - Added a Now Playing Devices picker, clickable `"Playing on <DeviceName>"` indicator on both the full Now Playing screen and above the mini player bar, and full remote playback/queue/seek/volume routing (including `Play Next` / `Add to Queue` synchronization) until Disconnect.
- **MPRIS2 Animated Covers & Typed Runtime Telemetry (`sonata-desktop`, `sonata-tui`, `sonata-runtime`, `docs`)**:
  - Added `sonata:motionArtUrl` to MPRIS2 metadata across both Desktop and TUI (always active when motion covers are enabled, even in tray/mini mode) while keeping `mpris:artUrl` static.
  - Upgraded `$XDG_RUNTIME_DIR/sonata/now_playing.json` and `lyrics.json` to typed schema v2 (`docs/integrations.md`).

### Changed

- **Cross-Platform Desktop Migration (`sonata-desktop`, `desktop-ui`, `sonata-runtime`)**:
  - Migrated `sonata-desktop` from Linux-only GPUI to **Tauri v2** supporting Linux, macOS, and Windows with a React 19 + TypeScript + Tailwind CSS v4 + shadcn/ui matte obsidian interface (sidebar, rounded viewport, Album/Artist/Immersive Lyrics views, floating matte player dock, queue panel, Dark Obsidian & Light modes, `en`/`tr`/`ru` localization, zero Liquid Glass) and removed legacy GPUI code.
  - Replaced `ksni` with Tauri's cross-platform `TrayIconBuilder` and added `souvlaki` OS media controls for macOS and Windows alongside Linux MPRIS2 (`mpris.rs`, `tray.rs`).
  - Added cross-platform `mpv` Named Pipe / CoreAudio / WASAPI IPC, Discord Rich Presence Named Pipes, Windows `CREATE_NO_WINDOW` subprocess flags, sidecar/Homebrew binary discovery, OS-aware Connect metadata, and macOS/Windows browser cookie paths in `sonata-runtime`.
  - Updated CI, Flatpak (`org.gnome.Platform` 47 / WebKitGTK 4.1), boundary checks, and cross-platform release packaging (`.AppImage`, `.deb`, `.rpm`, `.tar.gz`, Windows `.exe`/`-setup.exe`/`.msi`, macOS `.dmg`/`.app.tar.gz`, and `.apk`).
- **Locked Official Discord Application ID & Full `en`/`tr`/`ru` Localization (`sonata-runtime`, `sonata-desktop`, `sonata-tui`, `desktop-ui`, `android`)**:
  - Locked Discord Rich Presence to immutable official Application ID `1520387624861438002` across all clients and removed editable custom App ID controls.
  - Audited and localized user-facing UI, dialog, tray, status, and error strings across English, Turkish, and Russian in Android, Desktop UI, TUI, and Rust backend/runtime layers.

### Fixed

- **Android Discord Sign-In & Rich Presence RPC (`android`)**:
  - Fixed React SPA login detection (`doUpdateVisitedHistory`), passive `Authorization` header + JS hook + `evaluateJavascript` token extraction, `/api/v9/users/@me` verification, subframe schemes (`about:`, `blob:`, `data:`), dark WebView surface with load progress and localized error/retry UI, Gateway `User-Agent`, compact `IDENTIFY`, error status preservation, `401`/`403` `AuthFailed` reporting, and external-assets fallbacks.
- **Desktop & Android Lyrics, Artwork & Build Tooling (`desktop-ui`, `sonata-desktop`, `android`)**:
  - Fixed seamless looping of animated album covers (`yuv420p`, `start_time=0`), WebKitGTK NVDEC/VA-API green-frame glitches, desktop lyrics auto-follow stability during window moves, Library Artists detail layout/banner/downloads, and Android duet/parenthetical synced lyrics alignment.
  - Upgraded Android build tooling to AGP `9.5.3` and Gradle `9.6.0` with zero SDK XML or Kotlin deprecation warnings.

### Performance

- **Desktop & Runtime RAM Reduction (`sonata-desktop`, `desktop-ui`, `sonata-runtime`, `sonata-core`)**:
  - Removed the legacy GPUI-era desktop thumbnail prefetcher, unbounded `REPAIRED_ART_PATHS` set, and `thumb_rev` snapshot churn in `sonata-desktop` (React loads card thumbnails directly via `https://`).
  - Consolidated and capped desktop Tokio worker/blocking thread pools, eliminated the dedicated signal-watcher OS thread, and bounded Linux glibc malloc arenas (`M_ARENA_MAX=2`) with `malloc_trim(0)` on tray hide and cover decode.
  - Lowered `mpv` demuxer cache budgets (`16M` audio / `32M` video, `8M` back-buffer, `20s` cache-secs) and capped `YtMusicClient::playlist_cache` at 24 entries.
  - Isolated `PlayerScrubBar` (4Hz) and `QueueEtaPill` (5s) from 60fps `useInterpolatedPosition` re-renders, paused position/motion-video loops when hidden to tray, and reduced motion `.mp4` RAM blob cache from 6 to 2 entries.

### Security

- **Sandboxed YouTube JS Cipher Solver (`sonata-runtime`, `sonata-core`)**: Switched `CliJsCipherBridge` runtime priority to prefer `deno` (`--no-prompt --no-remote --allow-read=...`) and require Node.js `--permission` / `--experimental-permission` (`--allow-fs-read=...`), refusing unsandboxed `node`/`bun` execution, clearing inherited environment secrets, canonicalizing script paths, and writing cipher cache files with `.create_new(true)` (`0o600`).
- **Tauri Asset Protocol Scoping & Desktop Link Validation (`sonata-desktop`, `desktop-ui`, `sonata-core`)**: Restricted static `assetProtocol.scope` in `tauri.conf.json` to `$CACHE/sonata/art/**` and `$APPCACHE/art/**` (removing broad `$CACHE/**`, `$DATA/**`, and `$APPDATA/**`), dynamically scoped only configured art cache, downloads, local music, and SMB mount directories via `AppHandle::asset_protocol_scope()`, and enforced `https://github.com/MehmetCanWT/sonata` validation on updater `release_url` / asset URLs in both Rust and `SettingsView.tsx`.
- **Sonata Connect Replay, Auth & CSRF Hardening (`sonata-core`, `sonata-runtime`, `android`)**: Replaced `/dev/urandom` fallback entropy in `sonata-core` with fail-closed OS CSPRNG (`getrandom`), bound Connect signatures to canonical `METHOD\nPATH\nTIMESTAMP\nNONCE\nBODY` with ±60s clock-skew checks and nonce replay tracking across `/connect/state`, `/connect/trust`, and `/connect/command`, removed empty-body trust fallback, enforced `X-Sonata-Device-Id` ownership on `/connect/pair/status`, rejected browser cross-origin requests (`403`) and non-JSON `POST`s (`415`), and capped pending pairing requests (`8`).
- **WebDAV, SMB, FFmpeg & Runtime File Permissions (`sonata-core`, `sonata-runtime`, `sonata-tui`)**: Switched authenticated WebDAV requests (`send_propfind`, `fetch_url_bytes_bounded`) to `no_redirect_http_client()`, enforced canonical SMB mount containment during `walk_smb_audio` traversal, restricted local MP4 `ffmpeg` remux/decode calls with `-protocol_whitelist file,pipe -enable_drefs 0`, and enforced `0o700`/`0o600` permissions on `AppConfig` directories/saves and `sonata-tui.log`.
- **Android Keystore Secret Encryption, Network Config & MediaSession IPC (`android`)**: Encrypted persisted Connect HMAC tokens and Discord tokens with `AndroidKeyStore` AES-256-GCM (`AndroidKeyStoreSecretCipher`) with transparent legacy plaintext migration, added missing public API/lyrics/artwork domains to HTTPS-only rules in `network_security_config.xml`, and enforced `onConnect` controller verification on exported `PlaybackService`.
- **Self-Hosted Transport Policy, Artwork Proxy, Pages Pinning & Desktop Hardening (`sonata-core`, `sonata-runtime`, `sonata-desktop`, `sonata-tui`, `sonata-android`, `android`, `desktop-ui`, `.github/workflows/pages.yml`)**:
  - Enforced HTTPS-by-default for credentialed Jellyfin, Subsonic, and WebDAV server profiles across Desktop, TUI, and Android, with an explicit per-profile `allow_insecure_lan_http` opt-in restricted after DNS resolution strictly to loopback/private/link-local addresses and localized warnings in all clients (`SEC-001`).
  - Proxied self-hosted `http://` and authenticated Subsonic artwork through the Rust backend into the private `0o700`/`0o600` art cache served via scoped `asset://` URLs without relaxing Desktop CSP (`REL-001`).
  - Pinned `.github/workflows/pages.yml` actions to full commit SHAs and split workflow permissions to job scope (`build`: `contents: read`; `deploy`: `pages: write`, `id-token: write`) (`SEC-002`).
  - Removed the unused `tauri-plugin-opener` dependency and capability from `sonata-desktop` / `desktop-ui`, and constrained recursive `allow_asset_dir` scopes to reject filesystem roots, home/config directories, and unrelated cache/data paths.

## [1.0.9] - 2026-11-25

### Fixed

- **Core Engine & Parsers (`sonata-core`)**:
  - Guarded MP4 `mvhd` v1 parsing (`payload.len() >= 32`), fixed `size == 0` EOF box sizing, prevented `u64` offset overflows with `checked_add`, and capped `parse_mp4_moov` recursion depth at 32 (`providers/local.rs`).
  - Parsed `#HttpOnly_` Netscape cookie rows (`sp_dc`, `LOGIN_INFO`) instead of discarding them (`auth/cookies.rs`).
  - Unwrapped `library_id` and `artist_id` in WebDAV `list_artists` / `list_albums` (`providers/servers/mod.rs`), and attached required YouTube `googlevideo.com` headers for Spotify-resolved InnerTube streams (`providers/hifi/innertube.rs`).
  - Excluded `local:` and self-hosted track IDs from YouTube Music lyrics, playback reporting, video matching, and ID validation while preserving Genius plain-lyrics fallback; unified bounded `SESSION_WORD_UPGRADE_CHECKED` dedup and created parent directories in `save_text` (`lyrics/lrclib.rs`, `providers/ytmusic/mod.rs`).
  - Preserved non-timestamp parentheticals in NetEase YRC word-timed lines, reset `current_end` on LyricsPlus `flush()`, and replaced untrusted `u64` timestamp adds with `saturating_add` (`lyrics/providers.rs`).
  - Eliminated first-open TOCTOU truncation race on `stats.db` using atomic `create_new(true)` (`stats.rs`) and restored real-time karaoke sweep and inline parenthesized background-vocal splitting across lyrics providers.
- **Linux Runtime & Packaging (`sonata-runtime`, `.github/workflows/release.yml`)**:
  - Fixed `mpv` `http-header-fields` format (`Name: Value`), replaced `--really-quiet` with `--no-terminal --msg-level=all=error`, added transparent `mpv` respawn and child reaping on unexpected IPC EOF, and added 4-argument `loadfile` compatibility for `mpv < 0.38` (`player/mpv.rs`).
  - Added explicit `-f mp4` output format and `libx264` -> `libopenh264` -> `mpeg4` -> `copy` fallbacks for Fedora `ffmpeg-free` HLS motion-cover transcoding (`media/motion.rs`).
  - Added `:PATH` suffix for out-of-`PATH` JS runtimes, cached `--js-runtimes` fallback for older `yt-dlp`, and enabled JioSaavn-only precaching (`process/ytdlp.rs`).
  - Preserved Discord RPC reconnect backoff across playback ticks and offloaded socket discovery (`discord.rs`); synchronized Video Mode / pause state, `duration == 0` EOF handling, crossfade seek volume restore, and startup `gapless`/`muted` settings (`player/session/`).
  - Restricted stale download `.tmp` cleanup to files aged `>= 10` minutes (`downloads.rs`), fixed Snap Brave and temp cookie jar cleanup (`auth/browser.rs`), kept Sonata Connect HTTP accept loops resilient across transient errors (`connect.rs`), and updated Fedora `.rpm` spec `Requires: libwayland-client` plus `Recommends: ffmpeg-free, yt-dlp, nodejs, xdg-utils`.
- **Desktop, TUI & Android (`sonata-desktop`, `sonata-tui`, `android`)**:
  - Fixed Desktop titlebar close-to-tray leaving windows unreopenable from Tray/MPRIS (`views/chrome.rs`, `views/mod.rs`, `main.rs`), cached GTK/Qt palettes and offloaded theme reloads (`theme/`), fixed shared playlist modal `Enter` dispatch, remapped `PlayTracks` `start_index` under Personal Only Mode, guarded stale Local Music/server scans and concurrent server saves, and prevented TUI background cache maintenance task leaks and concurrent download tracking wipes.
  - Routed Android `createPersonalPlaylist` unconditionally to local personal playlists, moved cold-start `SharedPreferences` reads off the Main thread, guarded stale Local Music scans, added native `sonata-smb://` download support and 0-byte chunked download EOF guards (`DownloadManager.kt`), scoped Discord WebView cookie clearing (`DiscordLoginScreen.kt`), preserved HTTP 429 `Retry-After` cooldowns (`DiscordRpcClient.kt`), migrated `build.gradle.kts` to `kotlin { compilerOptions }`, and cleared all non-generated Android Lint errors (`AndroidManifest.xml`, `AudioPipelineState.kt`, `PlaybackService.kt`, `RuntimeShaderCache.kt`, `DownloadsScreen.kt`).
- **Workspace Hygiene**:
  - Added missing `//!` module documentation headers across all Rust crates and removed unused `#[allow(dead_code)]` stubs.

### Security

- Enforced same-origin validation on WebDAV `PROPFIND` targets and media fetches plus unique temp filenames for cover caching (`webdav.rs`), rejected `..` parent traversal on SMB paths (`smb.rs`), and restricted offline cover download auth headers to same-origin URLs on Desktop and TUI.
- Redacted embedded URLs and inline `Bearer` tokens inside `redaction::json_payload` (`redaction.rs`), masked server password/token inputs in Desktop (`views/mod.rs`), blocked private local/NAS IDs from hitting YouTube Music APIs on Android, and disabled Android cloud auto-backup (`android:allowBackup="false"`).

## [1.0.8] - 2026-11-24

### Added

- **Self-Hosted Music Servers & Diagnostics (`sonata-core`, `sonata-runtime`, `sonata-desktop`, `sonata-tui`, `sonata-android`, `android`)**:
  - Added portable Jellyfin, Subsonic/Navidrome, SMB, and WebDAV server providers (`providers/servers/`), native Android SMB2/SMB3 TCP streaming via `smbj` (`SmbClient`, seekable `SmbDataSource`), WebDAV HTTP `Range` FLAC tag/artwork/artist/lyrics enrichment, Jellyfin `/Audio/{id}/Lyrics`, sidecar `.ttml`/`.lrc`/`.txt` lyrics parsing (with inline background-vocal splitting), pure-Rust RFC 1321 MD5 Subsonic salting, `roxmltree` WebDAV `PROPFIND` parsing, `0o600`/`0o700` credential/cover storage, automatic secret/credential redaction, and stream auth header injection across Linux and Android (`PlaybackService`).
  - Added an inset-grouped full-screen `ServerEditorScreen` with protocol-specific fields (including dedicated SMB Host/Port/Share/Subfolder), segmented `Folders | Albums | Artists` SMB/WebDAV browsing, per-source **Artist Pages** (`ArtistScreen` with `artist.json`/`artist.nfo`/`artist.jpg` support even in Personal Only Mode), live **Alive / Reachability** (`ms`) status badges, **`Mbps` Speed Test** probes (`probe_server_health`, `run_speed_test`), and per-source **Rescan** controls.

- **Sources & Modules Hub, Personal Only Mode & Optional YTM Playback Attribution (`sonata-core`, `sonata-runtime`, `sonata-desktop`, `sonata-tui`, `sonata-android`, `android`)**:
  - Added a dedicated **Sources & Modules** settings section grouping self-hosted servers, local music folders (with Android junk audio exclusion filter and Storage Access Framework folder picker), and pluggable streaming modules (including **JioSaavn** under Modules).
  - Added non-destructive **Personal Only Mode**, sealing Home, Explore, Radio, Search, Playback upgrades, Queue advance, Lyrics, and Guest vs. Account Listening History to device-local and personal server sources (with **Remove from Last Played** support), while keeping all user credentials and module preferences intact for seamless re-enabling.
  - Added optional **YouTube Music Playback Attribution** (`attribute_personal_track_to_ytm`) so personal, local, and self-hosted listens can optionally be matched and reported to YouTube Music listen history.

- **Local Audio Library, Per-Source Library Tabs & Isolated Personal Playlists (`sonata-core`, `sonata-runtime`, `sonata-desktop`, `sonata-tui`, `sonata-android`, `android`)**:
  - Added portable desktop/TUI local folder scanning (`providers/local.rs` with FLAC/ID3/Ogg/Opus metadata and folder cover extraction) and Android MediaStore scanning (`LocalMusicScanner.kt`).
  - Added dynamic per-source Library tabs (`YouTube`, `Local`, `Jellyfin`, `Subsonic`, `SMB`, `WebDAV`) showing songs, albums, and collections per active source.
  - Added an isolated `PersonalPlaylistStore` (`playlists.rs`, `0o600`/`0o700`) so local, FLAC, and self-hosted tracks can be added to personal playlists without ever mutating YouTube Music APIs.

- **Shared Linux Offline Downloads (`sonata-runtime`, `sonata-desktop`, `sonata-tui`)**:
  - Added shared offline downloads storage (`~/.local/share/sonata/downloads/`, SQLite WAL `downloads.db`) with offline-first priority in `LinuxStreamResolver`, shared seamlessly between `sonata` (TUI) and `sonata-desktop`.

- **Discord Rich Presence Across Linux & Android (`sonata-runtime`, `sonata-desktop`, `sonata-tui`, `android`)**:
  - Added zero-dependency Linux local Discord IPC presence (`sonata-runtime::discord`) and native Android Gateway v10 WebSocket + WebView login + `/external-assets` artwork proxy (with auth state excluded from settings backups).
  - Configured official Sonata Discord Application ID (`1520387624861438002`) with live track/artist/album/artwork metadata and a **"Listen on Sonata"** profile button.

- **Real-Time Measured Audio Quality Badges (`sonata-core`, `sonata-runtime`, `sonata-desktop`, `sonata-tui`, `android`)**:
  - Measured real playback codec, bitrate (e.g. `FLAC · 888 kbps · 16-bit/44.1kHz`), bit depth, and sample rate via live `mpv` IPC (`audio-params` / `audio-bitrate` / `file-size`) and Android Media3 ExoPlayer `AudioPipelineState` with SMB file-size / HTTP `Content-Length` / `Content-Range` telemetry — cleanly stripping server protocol names from quality pills.

- **Desktop Music Video Mode, Portable Lyrics Translation & Playback Enhancements (`sonata-core`, `sonata-runtime`, `sonata-desktop`, `sonata-tui`)**:
  - Added Desktop **Music / Video** mode toggle with selectable video quality, `segmentMap` / SponsorBlock timeline synchronization, and `SetVideoMode` integration.
  - Added portable lyrics translation & romanization (`sonata-core::lyrics::translate`, `0o700`/`0o600` disk cache) wired into Desktop and TUI.
  - Added Desktop & TUI **Playback Speed (`0.75x–2.0x`)**, **Skip Silence**, and **Sleep Timer (`15/30/45/60m` with 5-second fade-out)**.

- **Sonata Connect LAN Handoff (`sonata-core`, `sonata-runtime`, `sonata-desktop`, `sonata-tui`, `android`)**:
  - Added local network device discovery (UDP port `45389`), 6-digit PIN pairing with HMAC-SHA1 request signing, remote playback controls, and live queue handoff (`TransferQueue`) between Desktop, TUI, and Android.

- **Gapless Playback & Crossfade (`sonata-runtime`, `sonata-desktop`, `sonata-tui`, `android`)**:
  - Added configurable gapless playback and `0–12s` crossfade across Linux `mpv` sessions and Android Media3 (automatically bypassed in Video mode).

- **Last.fm & ListenBrainz Scrobbling + On-Device Listening Stats (`sonata-core`, `sonata-runtime`, `sonata-desktop`, `sonata-tui`, `sonata-android`, `android`)**:
  - Added portable Last.fm & ListenBrainz scrobbling (`scrobble.rs`, `0o600` `scrobble.json`, credential/token redaction).
  - Added on-device SQLite WAL listening statistics (`stats.rs`, `stats.db`) with dedicated Stats views on Android (`StatsScreen`), Desktop (`views/stats.rs`), and TUI.

- **Android Auto Support (`android`)**:
  - Upgraded `PlaybackService` to `MediaLibraryService` with `SonataAutoBrowser`, `SonataAutoDataProvider`, and `automotive_app_desc.xml` for in-car browsing and playback.

- **Flatpak/Flathub Packaging, Compose UI Tests & Sources Documentation (`packaging`, `android`, `docs`)**:
  - Finalized Flathub-ready Flatpak manifest (`dev.sonata.Desktop.yml`, `flathub.json`, `generate-flatpak-cargo-sources.sh`) and pedantic AppStream metadata (`dev.sonata.Desktop.metainfo.xml`).
  - Added Jetpack Compose UI instrumentation test suite (`SonataComposeUiTest.kt`) plus comprehensive [local-and-cloud-sources.md](local-and-cloud-sources.md), [flathub.md](flathub.md), and [cross-platform.md](cross-platform.md) guides linked from `README.md`.

### Changed

- **Modular Architecture Refactors (`sonata-core`, `sonata-runtime`, `sonata-desktop`, `android`)**:
  - Split large Rust modules into focused submodules (`providers/ytmusic/parsers/`, `player/session/`, `views/fullscreen/`).
  - Decomposed large Android files (`SonataViewModel.kt`, `CategorizedSettingsSheet.kt`, `NowPlayingScreen.kt`) into dedicated domain helpers and sub-screens (`viewmodel/*`, `ui/screens/settings/*`, `ui/player/*`).

## [1.0.7] - 2026-11-24

### Added

- **Desktop Feature Parity: Find Your Mood on Home, Playlist Pinning, Add-to-Library (`+`), Live Refresh & Proactive Personalized Autoplay (`sonata-runtime`, `sonata-desktop`)**:
  - Added **Recently Played**, **Pinned**, and **Find Your Mood** shelves directly on Desktop Home, localized mood chips and tiles (`localize_mood_title`), and rendered both track and card shelves inside `MoodCategory` pages.
  - Enforced playlist ownership (`is_owned`) across Library, Sidebar, and Playlist detail views: non-owned playlists hide Edit controls and display a `+` / `✓` Add-to-Library action synced with YouTube Music (`set_playlist_saved`), plus Pin/Unpin support that promotes pinned playlists to the top of Library/Sidebar and Home.
  - Live-refreshed opened playlists in the background so creator edits appear immediately, updated Liked Music (`VLLM`) cover art from the latest liked song, and added listener artist-affinity ranking + proactive endless autoplay prefetching (`fetch_endless_radio_queue`) for seamless queue continuation.

- **Optional Now Playing Music/Video Mode, Quality Selector, Offline Video Downloads & Fullscreen Video (`sonata-core`, `sonata-android`, `android`)**:
  - Detected official/counterpart YouTube Music videos (`resolve_music_video_candidate` / `parse_music_video_counterpart_json`) and adaptive/muxed video formats (`resolve_music_video_streams`) in `sonata-core` + UniFFI.
  - Added a top **Music / Video** mode toggle inside `NowPlayingScreen` whenever a track has an available music video, with a dismissible audio-quality drop warning dialog (`"Do not show again"` persisted in `SonataPreferences`), selectable video resolution (`Auto`, `1080p`, `720p`, `480p`, `360p`), and an immersive landscape fullscreen video overlay (`FullscreenMusicVideoOverlay`) with stable tap-to-toggle overlay controls.
  - Added **Download videos if available** (`downloadVideosIfAvailable`) and **Video Download Quality** (`1080p` / `720p` / `480p` / `360p`) under Downloads settings with offline companion video storage in `SonataDownloadManager` and offline Video mode playback.
  - Synchronized Music/Video switches and Video-mode lyrics timelines via YouTube Music `segmentMap` and SponsorBlock `music_offtopic` segments, widened manual per-mode lyric offset to `±30s`, disabled `skipSilenceEnabled` during Video playback, and fixed `CanvasVideoSurface` animated artwork resuming when switching back to Music mode.

- **Playlist Pinning, External Add-to-Library (`+`) & Live Collection Refresh (`sonata-core`, `sonata-android`, `android`)**:
  - Added collection/playlist pinning for owned and external playlists, Liked Music, and Downloads, automatically placing pinned items at the top of Library and in a new **Pinned** (`Sabitlenenler`) shelf directly beneath Last Played on Home.
  - Detected YouTube Music playlist ownership from InnerTube metadata (`Playlist.is_owned`) so non-owned playlists hide the Edit button and instead display a `+` / `✓` Add-to-Library action (persisted locally and synced via `like/like` / `like/removelike` when signed in).
  - Bypassed the 5-minute playlist cache (`fetch_collection_tracks_fresh`) whenever opening a playlist so creator updates (added or removed tracks and cover art) immediately appear.

- **YouTube Music Moods, Genres & Dynamic Feed Language (`sonata-core`, `sonata-runtime`, `sonata-desktop`, `sonata-tui`, `sonata-android`, `android`)**:
  - Propagated active UI language (`en`/`tr`/`ru`) dynamically to YouTube Music `hl` context, `Accept-Language`, and playback telemetry URLs, clearing cached artist/playlist metadata on language switch.
  - Exported `fetch_explore_feed`, `fetch_mood_category`, `fetch_home_mood_chips`, and `fetch_home_mood_feed` over UniFFI (`AndroidMoodChip`, `AndroidMoodCategory`, `AndroidExploreFeed`) and wired live Home mood filter chips, dynamic Moods & Genres tiles, and a dedicated `MoodCategoryScreen` browse view.
  - Expanded shelf and section localization (`localizeShelfTitle`, `localizeMoodTitle`) and multilingual (`en`/`tr`/`ru`) shelf classification across Home, Explore, Radio, Artist, and Detail views, plus wired `artworkTintedPages` across Detail and Artist screens.

- **Personalized Recommendations, Endless Radio Continuation & Persisted Playback Modes (`sonata-core`, `sonata-runtime`, `sonata-desktop`, `sonata-tui`, `sonata-android`, `android`)**:
  - Added multi-seed personalized `fetch_endless_radio_queue` with `AUTOMIX_SETTING_NORMAL` / persistent playlist panel support, playlist automix continuation (`RDAMPL`), listener artist-affinity weighting, and diversity-balanced ranking (deduplication, non-music suppression, and consecutive/sliding-window artist limits) exported to Desktop, TUI, and Android.
  - Upgraded Android Home, Explore, and Radio recommendations (artist-affinity Top Picks, Trending & Viral scoring, recency-weighted Artist Stations, Discovery & Personal station launches, and `BasicExploreScreen` personalized picks) plus proactive endless continuation prefetching.
  - Persisted endless playback (`autoplay`), `shuffle`, and `repeat` modes across restarts across Desktop/TUI (`AppConfig`) and Android (`SonataPreferences`, excluding secrets from backup, clamping restored repeat mode).
- **Complete Localization (`en`, `tr`, `ru`) & Adaptive Tab Bar Labels (`sonata-runtime`, `sonata-desktop`, `sonata-tui`, `android`)**:
  - Extended `sonata-runtime::i18n` and Android `SonataStrings` (`en`/`tr`/`ru`), including shelf and mood title localization (`localize_shelf_title` / `localizeShelfTitle`, `localizeMoodTitle`), across Settings, Home, Explore, Radio, Library, Search, Artist, Downloads, Now Playing, context menus, share sheets, and ViewModel status messages.
  - Added adaptive density-capped auto-shrinking labels (`NavTabLabel`) and adjusted tab bar insets in `SonataNavigationChrome` / `FloatingTabBar` to eliminate horizontal text clipping on longer Turkish and Russian navigation labels.
- **Multilingual Localization (`en`, `tr`, `ru`) Across All Clients**: Added English, Turkish, and Russian UI translations across Android (`AppLanguage.SYSTEM` default following device locale), Desktop, and TUI (`AppLanguage::En` default) with live language switching in Settings.
- **YouTube Music Playlist Editing & Custom Cover Sync (`sonata-core`, `sonata-desktop`, `sonata-android`, `android`)**: Added playlist rename, description/privacy updates (`browse/edit_playlist`), and custom cover image upload (3-step resumable upload + `ACTION_SET_CUSTOM_THUMBNAIL`) synced directly to the signed-in YouTube Music account on both Desktop and Android.
- **Android In-App APK Auto-Download & Installer (`android`)**: Added automatic arm64 APK download into `cacheDir/updates/` with immediate Android PackageInstaller launch (`FileProvider` + `REQUEST_INSTALL_PACKAGES` permission prompt fallback) from the Update Available dialog.
- **Automated GitHub AI Issue Triage & Templates (`.github`)**: Added `.github/workflows/issue-triage.yml` backed by GitHub Models (`openai/gpt-4o-mini` with multilingual fallback) to classify and label new issues (`bug`, `feature request`, `question`, `android`, `desktop`, `tui`, `needs-info`) and request missing logs, screenshots, version/environment, and reproduction steps, plus structured bug/feature issue forms.

### Fixed

- **Desktop Mood Category Routing & Instant Thumbnail Cache Refresh (`sonata-desktop`)**: Routed `HomeCardKind::Mood` clicks through `OpenMoodByTitle` (`mood_tiles` -> `home_chips` -> `search_rich` fallback) while filtering legacy mood-only shelves, prioritized active detail-page fetches via `prefetch_thumbnails_urgent`, and bumped `thumb_rev` on `ThumbnailsReady` so `MediaCache::clear_missing` immediately invalidates negative cache entries and increases `MAX_CONCURRENT_DECODES` to `16`.
- **Android Library Downloads, Gestures & Smooth Scrim Gradients (`android`)**:
  - Removed the duplicate Downloads manager row in Library and updated the Downloads playlist grid card to display clean full-bleed album artwork from the most recently downloaded song (falling back to the Downloads gradient icon when no cover is available).
  - Fixed `ThinSlider` drag gesture handling with `rememberUpdatedState`, zero-width layout guards, and `try/finally` finish-callback cleanup, and updated `FloatingTabBar` horizontal drag gestures to read `rememberUpdatedState(tabs)`.
  - Replaced `Color.Transparent` gradient stops across UI cards, overlays, and artwork scrims with smoothstep-eased `smoothScrimBrush` / `artworkScrimBrush` and RGB-matched zero-alpha stops to eliminate mid-fade banding.
- **README Download Badge (`README.md`)**: Removed the duplicate lower Android download badge under `# Download` while retaining the top hero badge.
- **Desktop Player Bar Alignment & Collection Header Spacing (`sonata-desktop`)**: Aligned bottom player bar action icons, explicit badge, and volume controls onto a consistent centerline; fixed playlist/album header artwork wash fill and top tracklist spacing so tracks never overlap the cover header.
- **TUI 60 FPS Spring Lyrics Scroll & Luminous Wave (`sonata-tui`)**: Added critically damped spring scroll and upward luminous `tachyonfx` sweep transitions for synced lyrics.

## [1.0.6] - 2026-11-23

### Added

- **Monochrome Basic Theme, Neutral Crystal-Clear Liquid Glass & Expanded Settings (`android`)**: Added the `Basic` monochrome editorial design theme overhaul (Home, Explore duotone mood sleeves, Album/Playlist detail, and Artist hero) while preserving Violet and Moonflower layouts; unified Liquid Glass across all themes to crystal-clear neutral refraction (removing colored theme glass tints) with working live toggle; rebuilt Settings into a pure monochrome 9-category inset-grouped menu with live search, download quality tiers (`Highest` to `Data Saver` with per-song MB estimates), `Include JioSaavn` offline source toggle, Internal/External download storage selector + live usage meter, Home content visibility controls, full-screen cover/detail toggles, total duration toggle, sleep timer fade-out, status bar/badge toggles, live Nerd Stats telemetry pill, and image cache clearing.
- **Desktop Image Cache Stabilization & Fullscreen Lyrics Overhaul (`sonata-desktop`)**: Fixed image flickering and heavy CPU spikes on large playlists by raising the image cache budget (`160 MiB` soft / `256 MiB` hard cap), adding a 4-second anti-thrash eviction guard, capping concurrent decodes, and windowing the `Next up` queue; redesigned Fullscreen Now Playing lyrics with centered cover/metadata, word-synced highlight sweep, interlude markers, right-aligned counter-vocals, and distance-based fade.
- **Desktop Audio-Only Background Freeze & Low-Power Mini Mode (`sonata-desktop`)**: Observed native GPUI window visibility (`observe_window_visibility`) and window bounds (`observe_window_bounds`) so minimizing to the taskbar, switching workspaces, closing to the system tray, or shrinking into mini-player dimensions (`<= 520x260`) completely freezes all UI timers, karaoke ticks, ambient wave drift, progress-slider redraws, and `ffmpeg` motion-cover decoding while keeping full-quality audio playback, Hi-Fi upgrades, MPRIS2, and tray controls running cleanly.
- **Shared Linux Runtime Crate & `PlaybackSession` (`sonata-runtime`)**: Extracted Linux-only adapters (`mpv`, `yt-dlp`, `ffmpeg`, CLI JS cipher bridge, browser cookie extraction, XDG TOML config, Hyprland IPC, image decoding, and tracing) into a dedicated `sonata-runtime` crate and unified TUI and Desktop playback orchestration under a single `PlaybackSession` state machine with bounded non-dropping command/event channels and coalesced progress updates.
- **Automated Architecture, Security & Android CI Verification**: Added `scripts/check_boundaries.sh` (verifying Cargo dependency direction and forbidden crate/process boundaries), parser fuzz-corpus and adversarial redaction tests in `sonata-core`, Android JVM unit tests (`testDebugUnitTest`) and `arm64-v8a` `cargo ndk` builds in PR CI, and an Android instrumented suite (`NativeEngineInstrumentedTest`) verifying real native library loading, `0700`/`0600` permissions, and async cancellation.

### Changed

- **Cancellable Async Android UniFFI Bridge (`sonata-android`, `android`)**: Converted long-running Android FFI operations to native UniFFI Tokio `async fn` (`#[uniffi::export(async_runtime = "tokio")]`), removing the private Tokio `Runtime` and all `Runtime::block_on` calls so cancelled Kotlin coroutines immediately cancel and drop in-flight Rust futures.
- **Consolidated Provider & Motion Media Parsers (`sonata-core`, `sonata-desktop`, `sonata-android`, `android`)**: Consolidated Desktop `ytm_extra.rs` into pure `sonata-core::providers::ytmusic` parsers (`browse`, `album`, `search`) with shelf-order preservation and dropped-row reporting; consolidated Android JioSaavn search/decryption/upgrade matching and remote Canvas/motion discovery (`MotionMedia`) into `sonata-core` + UniFFI while retaining Android Media3, downloads, and LRU caching in Kotlin.
- **Explicit Core Paths, Profiles & Typed Errors (`sonata-core`)**: Replaced process-wide path/policy statics and provider `cfg!(target_os = "android")` branches with instance-scoped `CorePaths`, explicit `ResolverProfile`, and redacted `CoreError` / `SonataAndroidError` variants, reducing Android transitive dependencies and stripped `arm64-v8a/libsonata_android.so` size below the `1.0.5` baseline.

### Fixed

- **Android Playback Lifecycle & Foreground Service Transitions (`android`)**: Introduced `PlaybackOrchestrator` with monotonic playback generations, generation-keyed recovery budgets, typed `RateLimited` handling, atomic stream swaps preserving play/pause state and position, narrow `STATE_ENDED -> STATE_BUFFERING` suppression across pending queue transitions, and full job/bridge teardown in `onCleared()`.
- **Idle Play/Pause State in Shared Linux Session (`sonata-runtime`, `sonata-desktop`, `sonata-tui`)**: Ignored initial `mpv --idle=yes` `pause=false` property notifications when no track is loaded so Desktop and TUI accurately display the Play icon instead of Pause while idle.
- **Android Cold-Start StrictMode & UI Contrast (`android`)**: Moved `SonataPreferences` and `SonataDownloadManager` `SharedPreferences` reads off the main thread to eliminate startup `DiskReadViolation` stalls; added top clearance for the Home sign-in banner under the floating action pill, lifted `ArtistCollageArt` thumbnails with a bottom readability scrim, and added a top status-bar protection scrim over bright Now Playing covers.
- **Narrow-Window TUI Text Clipping (`sonata-tui`)**: Wrapped centered lyrics placeholders, adapted the Search placeholder to available bar width, and truncated narrow footer status strings with an ellipsis.
- **Desktop Fullscreen Ambient Waves, Subpixel Karaoke, Spring Scroll & TUI Character Sweep (`sonata-desktop`, `sonata-tui`)**: Replaced coarse byte-boundary highlights with a 45–60 FPS subpixel feathered letter-by-letter karaoke sweep (`ui/lyrics.rs`) backed by `shape_line`-measured wrapping (eliminating right-edge text overflow) and critically damped spring scroll + staggered per-row wave transitions across both Fullscreen and the Right Panel; upgraded TUI synced lyrics to 30 FPS character-by-character luminous sweep with parallel `tachyonfx` line transitions; anchored the search suggestions popover to live measured search-pill bounds; upgraded cover color extraction to a 24-bin dual-hue palette with centered `[-1, 1]` Perlin gradient noise, layered runner-up pools, smooth cover-change color washes, and background-rendered animated wave drift.

## [1.0.5] - 2026-11-23

### Added

- **Floating Glass Desktop Redesign (`sonata-desktop`)**: Rebuilt the desktop shell with `gpui-kit` components, compositor blur (`WindowBackgroundAppearance::Blurred`), frameless client chrome (`--decorated` / `--scheme`), 29 live-reloading CSS themes with WCAG contrast lifting and GTK/Qt palette sync, procedural gradient covers for Moods & Genres, and a live Sonata-only CPU & RAM (RSS) usage readout in Settings.
- **`tachyonfx` Terminal Animations (`sonata-tui`)**: Added region-scoped shader-like transitions (`Startup`, `TrackList`, `LyricsLine`, `PlayerBar`, `Modal`) powered by `tachyonfx` with automatic idle frame gating so CPU usage drops to zero when animations settle.
- **Multi-Distro Linux Release Packaging**: Extended `.github/workflows/release.yml`, `PKGBUILD`, `PKGBUILD.desktop`, and `flake.nix` to ship native `.deb` (Debian/Ubuntu), `.rpm` (Fedora/openSUSE), `.tar.gz` + AUR `PKGBUILD`s (Arch), NixOS Flake, and AppImage + `.zsync` bundles.
- **Direct GitHub Releases Update Actions**: Wired update buttons in Desktop and TUI Settings to open the GitHub Releases page directly.

### Changed

- **Full-Sentence Glowing Synced Lyrics (`sonata-desktop`, `sonata-tui`)**: Replaced word-by-word underlining with full-sentence lighting; on Desktop, active lines bloom smoothly over `320 ms` in pure white with left/right lead & counter-voice alignment and harmonious overlapping `(...)` background vocal highlights.
- **Isolated Album-Art Fullscreen (`sonata-desktop`)**: Hid the underlying app shell when Fullscreen Now Playing is open to prevent bleed-through and background clicks, and derived an opaque album-art color theme and accent from the active cover.
- **Single-Track YouTube Music History Reporting (`sonata-core`, `sonata-tui`, `sonata-desktop`, `sonata-android`)**: Removed `playlistId` / `list=` parameters from YouTube Music `report_playback` telemetry so only individual played songs are reported to listening history.
- **Bit-Transparent Android Playback (`android`)**: Removed the built-in 5-band Equalizer and LoudnessEnhancer DSP effects and their UI controls from Android to match the unfiltered audio path on Desktop and TUI.

### Performance

- **Major Desktop & TUI RAM/CPU Reduction (`sonata-core`, `sonata-desktop`, `sonata-tui`)**: Reclaimed evicted GPUI GPU atlas textures via `cx.drop_image(...)`, capped motion covers to `360x360 @ 15 fps` (lazy-loaded only while Fullscreen is open), lowered playback tick frequency from `60 Hz` to `4 Hz` (`250 ms`), reduced SQLite `mmap_size` to `8 MiB`, and split TUI ticks into `33 ms` active animation vs `250 ms` calm playback (dropping Desktop RSS from `~854 MiB` to `~325–356 MiB` and settled CPU to `0.00%`).

### Fixed

- **Desktop Image Flickering, HD Artist Banners & Hover Corners (`sonata-desktop`, `sonata-core`)**: Fixed `MediaCache` LRU thrashing with `32 MiB` budget, `256px` square covers, hit-first lookups (zero `stat()` syscalls on hits), negative caching, coalesced `16 ms` redraws, rounded hover scrims, uniform square sizing on mixed shelves (`Listen again`), and preserved `1600x900` HD artist banners with self-healing disk cache upgrade.
- **Artist, Album & Playlist Navigation & Visual Polish (`sonata-desktop`)**: Fixed album track parsing so play counts (`"802M plays"`) are never treated as artist names, resolved primary artists directly to the Artist page instead of falling back to Search, added true per-pixel bottom alpha fades for artist banners and `header_wash` blurs, added song thumbnails and persistent liked-track heart indicators on Artist Top Songs, fixed `[E]` explicit badge and Like/Dislike alignment in the player bar, added Shuffle/Repeat active indicator dots, and centered the search suggestions dropdown directly beneath the search bar.

## [1.0.4] - 2026-11-23

### Added

- **Optional JioSaavn 320kbps AAC Module (`sonata-core`, `sonata-tui`, `sonata-desktop`)**: Added JioSaavn playback, catalog search, and automatic background quality upgrades (`<300kbps -> 320kbps AAC`), toggleable from Settings in both TUI and Desktop.
- **Multi-Provider Animated Album Artwork (`sonata-core`)**: Expanded motion cover resolution to query Apple Music AMP catalog `editorialVideo` (via anonymous web-player JWT), Apple Music HTML fallback, Tidal `album.videoCover` (`1280x1280.mp4`), and Community Canvas JSON manifest, with HLS `ffmpeg` fallback alongside byte-range fMP4 segment downloads.
- **Android-Style Now Playing Quality Tag (`sonata-desktop`)**: Added the frosted lossless-wave quality pill (`Upgrading Quality` while upgrading, then active stream codec/bitrate) centered beneath the progress bar between elapsed and remaining time in Fullscreen Now Playing, as well as the player bar, lyrics stage, and mini player.
- **Categorized TUI Settings & Toggleable Motion Artwork**: Redesigned the TUI Settings modal into categorized sections (`AUDIO & SOURCES`, `APPEARANCE & COMPOSITOR`, `STORAGE & SYSTEM`) with color swatches, visual opacity slider bar, contextual setting descriptions, full mouse scroll support, and an **Animated Album Artwork** toggle in both TUI and Desktop Settings.
- **NixOS Flake & AppImage `zsync` Auto-Updates**: Added `flake.nix` for NixOS/Nix builds, expanded `install.sh` / `install-desktop.sh` and browser cookie discovery for NixOS, Arch, Fedora (Flatpak), and Ubuntu (Snap/Flatpak), and configured AppImage `.zsync` update metadata in `.github/workflows/release.yml` for Gear Lever automatic updates.

### Changed

- **Direct Bit-Perfect Audio Playback (`sonata-core`, `sonata-tui`, `sonata-desktop`)**: Completely removed `EnhancerMode` / `--af` lavfi DSP filters so audio plays directly unfiltered as decoded.
- **Default Desktop Theme Only (`sonata-core`, `sonata-desktop`)**: Removed extra built-in desktop theme variants (`Spotify`, `YouTube Music`, light skins, and theme selector chips) so `sonata-desktop` uses the default `Sonata Glass` theme exclusively, while keeping custom/built-in TUI themes intact.
- **Cleaner Quality Badges (`sonata-core`, `sonata-desktop`, `sonata-tui`)**: Removed `" · Cached"` suffixes from cached stream badges across Desktop and TUI (showing only the quality in TUI) and removed `"MOTION"` pills from Desktop artwork/chrome.
- **Background Quality Upgrade From Local Cache**: `StreamResolver::resolve_fast` returns local cached audio immediately while `resolve_hifi_upgrade` and `PlaybackState::set_upgraded_stream` still upgrade cached tracks in place to peak YTM Extreme or JioSaavn 320kbps AAC when available.
- **TUI Player Bar & Version Hygiene**: Removed version strings from the main TUI player bar/footer so only the unclipped stream quality badge is shown, while keeping version and update details inside Settings (with a compact version-free update indicator on the Settings footer hint when an update is available).
- **Android-Aligned Lyrics Sync & Desktop/TUI Rendering**: Aligned `active_line_index` and word-by-word karaoke sweep timing (`0.05s` line lookahead, linear `0ms`-lead word sweeps without artificial span truncation), validated `.lrc` and SQLite caches against newly discovered track durations, enabled counter-voice alignment & italic background-vocal styling in Desktop root stage lyrics, and switched TUI lyrics to theme-aware palette colors.

### Fixed

- **Fedora PipeWire / `ffmpeg-free` No-Audio Issue (#1)**: Fixed silent playback on Fedora Linux by removing `--af` DSP filters and launching `mpv` with `--no-config`, `--ao=pipewire,pulse,alsa`, `--audio-client-name=Sonata`, `--aid=auto`, and `--mute=no`.
- **TUI Kitty Animated Artwork Rendering**: Fixed `last_art_rect` detection when motion frames arrive and replaced the 60-frame bulk Kitty pre-upload with compact double-buffered (`i=2`/`i=3`) `360x360` transmission to prevent terminal graphics memory overflow and event-loop stalls.

## [1.0.3] - 2026-11-22

### Performance

- **Release Profile & `sonata-core`**: Enabled thin LTO (`lto = "thin"`) and single codegen unit (`codegen-units = 1`) for release builds; fixed `CACHE_SCHEMA_VERSION` (`3`) so existing SQLite caches reopen properly, enabled 64 MiB `mmap_size`, switched hot queries to `prepare_cached`, amortized `stream_cache`/`playlist_cache` pruning to every 32 writes, eliminated per-call heap allocations in URL helpers and `fetch_and_decode_art`, cached Spotify bundle regexes in `LazyLock` and replaced dynamic regexes with slice scanning, tuned `reqwest` connection pooling, parallelized `StreamResolver::warm` with `tokio::join!`, and gated `MpvController` debug payload redaction behind `tracing::enabled!(DEBUG)`.
- **`sonata-android` UniFFI Bridge**: Added owned `From<T>` conversions to move playlists, tracks, home shelves, and artist pages across FFI without deep cloning, and released the `loaded_hash` mutex before calling the Android WebView JS cipher solver.
- **`sonata-tui` & `sonata-desktop`**: Short-circuited `export_now_playing()` when playback state is unchanged and reused cached artwork paths to eliminate 30 Hz `stat()` syscalls; eliminated per-word `String` allocations in `render_active_tui_lyric_line`; gated `sonata-desktop` motion cover frame ticks on `!paused`; upgraded `BlurredLyricCache` to refresh LRU recency on hit and bounded Gaussian blur rasterization to nearby verses (`distance <= 8`).
- **Android Compose UI, Data & R8**: Deferred `ThinSlider` sheen and `MeshGradientBackground` color/brush animations to draw-phase reads with cached radial gradient brushes; removed duplicate `drawThemeAtmosphericBackdrop` overdraw in `MainActivity`; cached `VioletTheme`/`MoonflowerTheme` atmospheric `Path`/`Brush`/`Stroke` objects across scroll frames; deferred `boundsInRoot()` calculations via `LayoutBoundsHolder` until long-press/options menu open; memoized `GlassSelectionPill` effect lambdas with `0.5f` lens backdrop scale; added `contentType`, hoisted scroll state, and remembered `TextStyle` in `EnhancedLyricsPanel`; short-circuited no-op `PlaybackClockState.sync` ticks; offloaded `SonataWidgetUpdater` and backup file I/O to `Dispatchers.IO`; guarded `POST_NOTIFICATIONS` launcher checks on cold start; and tightened `proguard-rules.pro` keep rules to enable full R8 shrinking and optimization across Media3, Coil 3, and app classes.

## [1.0.2] - 2026-11-22

### Added

- **Dual `Violet` & `Moonflower` Themes (Light & Dark, Default = `Violet` + `System`)**: Split theme styling into dedicated modular theme definitions (`VioletTheme.kt`, `MoonflowerTheme.kt`) with distinct light and dark atmospheric canvases, typography treatments, layout shapes, and Liquid Glass surfaces.
- **Pinkish Liquid Glass Navigation Pill (`GlassSelectionPill.kt`)**: Added refractive pinkish Liquid Glass styling for the active bottom navigation tab pill and translucent bottom chrome in both `Violet` and `Moonflower` light/dark modes.
- **Theme-Specific `"YOUR LISTENING EXPERIENCE"` Raster Artwork**: Generated high-resolution `1200x756` PNG illustrations (`bg_listening_exp_violet*.png` purple moon editions and `bg_listening_exp_moonflower*.png` pink blooming flower editions) in `drawable-nodpi` for Library summary cards.
- **YouTube Music Playback Reporting (`report_playback`) & Live `Library -> Artists` Sync**: Wired YouTube Music playback history telemetry across `sonata-core`, `sonata-tui`, `sonata-desktop`, and `sonata-android` (including YouTube Music `videoId` resolution for JioSaavn-upgraded streams so Annual Replay / Watch History stays accurate), plus immediate promotion of played artists to the top of `Library -> Artists`.
- **Top-Right `[History | Avatar]` Liquid Glass Capsule & `ListeningHistoryScreen`**: Removed the Home top-left moon logo, added a Liquid Glass listening history button next to the profile avatar on Home, and introduced a dedicated `ListeningHistoryScreen`.
- **Visual Share Sheet (`SonataShareSheet.kt`)**: Added artwork-and-theme-reactive preview cards tailored per Track, Album, Playlist, and Artist with a subtle bottom-right Sonata watermark and one-tap **Share Link**, **Share Image** (`FileProvider`), and **Save Image** (`Pictures/Sonata`) actions.
- **15 Unique Centered `Find Your Mood` Animations & Moon Badges**: Gave every mood card its own seamlessly looping centered artwork animation (`SonataAnimatedArtworks.kt`) with small top-right moon emblem badges across `Top Picks for You` and `Find Your Mood`.

### Changed

- **Background Quality Upgrade for Cached & Offline Tracks**: Unified `launchBackgroundQualityUpgrade` in `SonataViewModel.kt` so cached and offline-downloaded tracks still check for higher-bitrate streams matching the user's `AudioQualityTier` and seamlessly upgrade playback.
- **Modular Android UI Architecture & Streamlined Dependencies**: Split oversized Android screens into focused components (`HomeScreen.kt`, `ExploreScreen.kt`, `LibraryScreen.kt`, `DetailScreen.kt`, `NowPlayingScreen.kt`, `SearchScreen.kt`, `SonataNavigationChrome.kt`, `SonataIcons.kt`, `SonataPalette.kt`, `SonataShimmer.kt`), enabled Gradle build/configuration caches on JDK 21, and removed F-Droid/IzzyOnDroid/Fastlane metadata plus in-app `REQUEST_INSTALL_PACKAGES` permission (updates open external browser download).
- **Refreshed `Radio`, `Explore` & `Settings` Layouts**: Removed stale caching and merged/deduplicated `New Releases` across `Explore`, filled out `Radio` mixes density, refined the Settings hub, added progressive blur dissolve on `ArtistScreen` hero headers, and exact-fitted `Top Picks for You` and `Find Your Mood` rows.

### Fixed

- **Account Switching WebView Reset**: Cleared WebView cookies, `WebStorage`, cache, and history asynchronously before launching Google Sign-In (`prompt=select_account`) and gated auto-capture on visiting the auth flow so switching accounts never bounces back into the previous session.
- **Sticky Share Notification Banner**: Auto-cleared the share save status notification after 2 seconds so `"Saved image to Pictures/Sonata"` does not persist across tab switches.
- **Detail Header Text/Cover Overlap & Library Artist Keys**: Refactored `SonataSplitHeroHeader` (`SonataCards.kt`, `DetailScreen.kt`) so titles never overlap cover art or placeholder icons on Downloads, Albums, and Playlists, and fixed duplicate LazyRow keys when synthesizing un-enriched recent artist cards in `LibraryScreen.kt`.

## [1.0.1] - 2026-11-22

### Added

- **Lunaria Moonflower Theme & Typography**: Introduced a dedicated moon-themed Lunaria color palette (`LunariaPalette.kt`: `#B79CED` Petal Lavender, `#8F96D9` Lunar Mist, `#EDE8F8` Moon Glow) and bundled open-source **Plus Jakarta Sans** (SIL OFL-1.1) app-wide typography while preserving the dedicated Lyrics display font.
- **Full-Screen Artist Page & Backend (`ArtistScreen.kt`)**: Added native in-app Artist pages powered by `fetch_artist_page`, `fetch_artist_by_name`, and `resolve_artist_browse_id` with full-bleed hero artwork dissolving seamlessly into the page background, centered sculptural Shuffle / `PLAY` / Subscribe controls, tilted layered-sleeve **Latest release** spotlight card, numbered multi-column **Popular tracks** with quick Play button, Albums & Singles, Similar Artists, About bio, and 15-minute LRU caching.
- **Editorial Explore & Material 3 Expressive Search Pages**: Redesigned **Explore** with an editorial hero carousel and 4-row horizontal paging **Trending & Viral Hits** columns, and redesigned **Search** with wrapped quick-search chips, scalloped **Recent searches** cards, and full-width responsive **Samples** portrait grids with zero right-edge overflow or portrait dead space.
- **Modules Settings & JioSaavn High-Bitrate Source (`JioSaavnSource.kt`)**: Added a **Modules** category in Settings with an opt-in **JioSaavn** toggle (default OFF, with a matching accuracy notice) that searches JioSaavn in parallel and upgrades playback seamlessly whenever a strictly higher-bitrate (up to 320 kbps AAC) stream is found.
- **Downloaded Track Badges**: Surfaced crisp downloaded track icons (`↓`) beside artist names across album/playlist details, Quick Picks, Search, Library, and Artist Popular tracks.
- **Radio & Mixes Tab (`RadioMixesTab.kt`)**: Added a 5th bottom tab with dedicated YouTube Music Mix fetching (`fetch_radio_mixes`: Featured Mixes, Signature Mixes, Mood Mixes) and personalized quick-start radio (`fetch_radio_queue`).
- **Held Context Menu, Anchored 3-Dot Menu & Add to Playlist (`HeldContextMenu.kt`, `TrackOptionsMenu.kt`, `AddToPlaylistSheet.kt`)**: Added lifted long-press context menus across tracks, albums, playlists, and Top Picks; anchored Liquid Glass 3-dot track menus with no dimming scrim; and full YouTube Music `Add to Playlist` / `Create Playlist` support (`add_tracks_to_playlist`, `create_playlist`).
- **In-App Downloads Playlist & Offline Playback (`DownloadManager.kt`, `DownloadsScreen.kt`)**: Added permanent offline track/collection downloads surfaced as a first-class in-app **Downloads** playlist inside Library with offline-first playback and cache eviction (`Remove from Cache`).
- **Animated Album Art (Canvas) & Procedural Animated Covers (`CanvasResolver.kt`, `CanvasVideoPlayer.kt`, `SonataAnimatedArtworks.kt`)**: Multi-provider Canvas video resolver (Apple Music HLS, Tidal, Community MP4 with local `CanvasClipFileCache` for non-faststart MP4s) plus 14 original centered, bounds-clipped animated covers for Personal/Discovery Stations and Find Your Mood.
- **Now Playing Options Menu, Audio Pipeline & Full-Screen Categorized Settings (`NowPlayingOptionsMenu.kt`, `AudioPipelineModal.kt`, `CategorizedSettingsSheet.kt`, `UserMenuSheet.kt`)**: Added Liquid Glass Now Playing `⋯` options popover (housing Audio Controls, Sleep Timer, Lyrics Offset, Romanize, Translate, Download, Open Album/Artist), 4-stage Audio Signal Chain inspector, Liquid Glass Account menu, and clean neutral full-screen Settings with **60 / 90 / 120 FPS** hardware refresh rate support.
- **Liquid Glass Reference Guide**: Documented Sonata's optical refraction shader parameters, surface rules, and `LayerBackdrop` sibling guardrails.

### Changed

- **Android 60 / 90 / 120 Hz Performance & R8 Release Pipeline**: Added `androidx.profileinstaller:1.4.1`, zero-recomposition `ScrollActivityTracker`, `graphicsLayer`-driven `MarqueeText` & lyric spring lift, `0.20f` Liquid Glass backdrop scaling, hardware-accelerated `ReleaseArt` scrims, cached `SonataPreferences` / `ThumbnailFallback`, off-main-thread `DownloadManager` & `CanvasCache` init, async `ExoPlayer.release()`, and stable LazyList keys with `SaveableStateProvider`.
- **Personalized Home Ordering & Lyrics Controls**: Reordered Home (`Top Picks for You` -> `Last Played` -> `Son Dinlenenler` -> `Find Your Mood` -> `Your Playlists` -> `New Albums & Singles` -> `Trending`), removed `Forgotten Favorites`, placed the Lyrics `Translate` toggle cleanly between `Lyrics` and `Queue` (automatically swapping to `Shuffle` / `Repeat` / `Autoplay` when Queue is open), positioned the Now Playing `⋯` menu in the upper-right with full natural height (no unnecessary scrolling), and refined the quality badge into a steady gray base with a slow left-to-right white glowing sweep.
- **YouTube Music URL Link Sharing & Collection `⋯` Menu**: Replaced plain-text share snippets with clean YouTube Music URLs (`https://music.youtube.com/watch?v=...`, `/playlist?list=...`, `/browse/...`, `/channel/...`) so Android Share Sheet previews links properly, and wired the album/playlist header `⋯` button to a full collection options menu.

### Fixed

- **Security (`RUSTSEC-2026-0592`)**: Upgraded `url` (`2.5.8 -> 2.5.9`) and `form_urlencoded` (`1.2.2 -> 1.2.3`) in `Cargo.lock` to resolve the nested `blob:` URL stack overflow advisory in CI `cargo audit`.
- **Album/Playlist Downloads, Overlapping Lyrics & Card Corner Clipping**: Stripped fast-start `&range=` query parameters and added `resolveRecovery` retries + live progress/checkmark feedback for album/playlist downloads; enabled simultaneous active glow for overlapping background vocals like `(hey)` in synced lyrics; and removed unpadded rounded clipping from outer card columns so corner letters are never shaved off.

- **Account Auth, Empty Library Playlists & Explicit Audio Quality**: Added `__Secure-1PAPISID` + triple-hash `SAPISIDHASH`, Brand Channel `X-Goog-PageId` scoping, grid+list playlist parsing with continuations, explicit track preference (`prefer_explicit_order` / `resolve_explicit_counterpart`), mid-track recovery (`resolveRecovery`), and 512 KiB `ChunkedDataSource` range caps.
- **Album Track Metadata Backfill & Open Album**: Backfilled omitted album track artist names, cover artwork, and `album_id` from collection headers, and routed `Open Album` directly to the real album detail page instead of Search.
- **Stability, Deduplication & Navigation**: Fixed `RenderNode` self-referential `SIGSEGV` crashes on Liquid Glass overlays, strictly deduplicated `Last Played` by ID and canonical title+artist, fixed `SweptKaraokeLyricText` line-wrap clipping, fixed auto-search on type, and added hierarchical `BackHandler` navigation across Settings submenus, Search, and tabs.

## [1.0.0] - 2026-11-21

### Added

- **Android Client (`Sonata` Mobile & Tablet)**: Native Jetpack Compose + Media3 ExoPlayer client powered by `sonata-core` via UniFFI (`crates/sonata-android`), featuring full-bleed adaptive portrait Now Playing, two-column tablet landscape Now Playing with persistent media controls, multi-column tablet Explore/Library grids, interactive YouTube Music sign-in, fresh live Home feed on every launch, and an offscreen V8 WebView JS cipher bridge.
- **120 Hz Android Performance & R8 Release Build**: Isolated `@Stable PlaybackClockState` (eliminating 10 Hz root recomposition storms), Compose compiler stability config for UniFFI types, Coil 3 hardware-bitmap & exact pixel downsampling cache, cached Liquid Glass shadow/highlight layers, zero Main-thread cold-start blocking (`~202 ms` cold launch, `< 1%` jank at 120 Hz), and R8 minification + resource shrinking (`~19 MB` release APK).
- **In-App Android APK Updater & Per-Platform Update Notifications**: Automatic startup update popup with live background download progress (`MB` / `%`) and seamless Android `FileProvider` package installer handoff (`ApkUpdater.kt`), plus per-platform release stream filtering (`v*` unified, `android-v*` Android-only, `desktop-v*` Desktop/TUI-only) in `crates/sonata-core/src/updater.rs`.
- **Native Extreme Audio (`itag=774` / `itag=141`)**: Authenticated `TVHTML5` (`tv_samsung` `5.20260707`) InnerTube client and zero-AST `base.js` cipher hook (`crates/sonata-core/src/providers/hifi/cipher.rs`) that unlocks YouTube Music Premium **`itag=774` (~256–321 kbps Opus Extreme)**, **`itag=141` (256 kbps AAC Extreme)**, and age-restricted streams across Android, Desktop, and TUI.
- **High-Precision Word-Synced & Duet Lyrics**: Concurrent `lrc.red` (ISRC-keyed Apple Music TTML), BetterLyrics, LyricsPlus v2, and LRCLIB/KuGou/NetEase/QQ lookup with strict version-word isolation (`Extended`, `Remix`, `Slowed`, `Live`, etc.), tight `<= 3.5s` duration matching, duet `Lead`/`Counter` alignment, nested TTML leaf-span parsing, and a steered monotonic karaoke clock.
- **Built-in Update Notifications (Desktop & TUI)**: Automatic startup GitHub Releases checks in `sonata-desktop` (header pill + clickable **Download Update** button in Settings) and `sonata` TUI (`[Update vX.Y.Z]` player bar badge + status alert + interactive Settings check).
- **Automated GitHub Release Builds (`.github/workflows/release-builds.yml`)**: Pushing `vX.Y.Z`, `android-vX.Y.Z`, or `desktop-vX.Y.Z` tags automatically builds and publishes versioned **Linux `x86_64` AppImage**, **Android `arm64-v8a` APK**, `SHA256SUMS.txt`, and structured `CHANGELOG.md` release notes.
- **Unified Moonlight Crescent Brand Identity**: New minimalist crescent moon emblem (`assets/sonata-logo.svg` / `assets/sonata-desktop.svg`) shared across README, Linux AppImage, desktop `.desktop` entry, and Android adaptive launcher icon.
- **Desktop GUI Skins & Personalized Home Feed**: Selectable **Sonata Glass**, **Spotify**, and **YouTube Music** skins in `sonata-desktop`, multi-page personalized YouTube Music Home feed with continuation pagination, personal mixes, and interactive *Find your mood* pills.
- **Animated Motion Covers**: In-RAM Apple Music `768x768` H.264 HLS animated album artwork pipeline for smooth looping playback in both `sonata-desktop` (24 fps GPU textures) and `sonata-tui` (20 fps Kitty Graphics GPU frame swapping).
- **One-Line Installers & Arch Packaging**: Standalone POSIX installers ([`install.sh`](../install.sh), [`install-desktop.sh`](../install-desktop.sh)) and updated [`PKGBUILD`](../PKGBUILD) / [`PKGBUILD.desktop`](../PKGBUILD.desktop) targeting `1.0.0`.
- **Waybar / Hyprlock Rich Telemetry**: Extended `now_playing.json` fields (`track_id`, `is_playing`, `is_paused`, `liked`, `progress_ratio`, `progress_percent`, `remaining_secs`, `remaining`, `text`, `alt`, `class`, `tooltip`).

### Changed

- Adopted Semantic Versioning starting at **`1.0.0`** across Cargo workspace crates, Android `versionName` / `versionCode` (`MAJOR * 10000 + MINOR * 100 + PATCH`), AUR `PKGBUILD`s, and GitHub Release artifacts.
- Bumped SQLite cache schema (`PRAGMA user_version = 3`) with automatic one-time invalidation of legacy durationless lyrics cache entries and unified `clear_lyrics_cache()` support.
- Reorganized `sonata-core`, `sonata-tui`, and `sonata-desktop` into modular submodules and improved 3-tier responsive Mini Player auto-activation and fullscreen playback ergonomics.

### Fixed

- Fixed blank track lists in `sonata-desktop` playlist/queue views and tightened player bar Like button placement.
- Fixed premature EOF track-skipping when seeking forward on uncached `googlevideo.com` streams via `mpv` HTTP reconnection and timestamp recovery.
- Fixed Hyprland `0.57.2` window opacity control, Wayland fullscreen geometry desync, and TUI resize/Kitty placement artifacts.
- Fixed Android lyric startup/buffering drift, stale SQLite lyrics cache persistence, and cross-version lyrics mismatches.
- Enforced `0o600` cookie file permissions and `0o700` private cache/runtime directories on creation.

## [0.1.0] - 2026-11-20

### Added

- Initial Cargo workspace with `sonata-core`, `sonata-tui` (`sonata`), `sonata-desktop` (`sonata-desktop`), and `sonata-android` placeholder.
- Browser cookie authentication for YouTube Music and Spotify (`sp_dc`), two-way YouTube Music library sync, and public Spotify playlist import.
- Fast-start `mpv` JSON-IPC playback with background Hi-Fi upgrade, lookahead precaching, DSP presets, and shared bounded SQLite/media cache.
- Terminal UI (`sonata`) with Kitty/Sixel/Halfblock artwork, mouse-resizable panes, synced lyrics, Mini Mode, and TOML themes.
- Initial GPUI Wayland desktop client (`sonata-desktop`) with ambient glass shaders, MPRIS2, System Tray, and `now_playing.json` export.
- Arch Linux `PKGBUILD` and `PKGBUILD.desktop` packaging.

[Unreleased]: https://github.com/MehmetCanWT/sonata/compare/v1.0.2...HEAD
[1.0.2]: https://github.com/MehmetCanWT/sonata/compare/v1.0.1...v1.0.2
[1.0.1]: https://github.com/MehmetCanWT/sonata/compare/v1.0.0...v1.0.1
[1.0.0]: https://github.com/MehmetCanWT/sonata/releases/tag/v1.0.0
