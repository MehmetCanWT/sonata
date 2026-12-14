<div align="center">

<img src="assets/sonata-banner.png" alt="Sonata banner" width="100%" />

<br/><br/>

[![Latest release](https://img.shields.io/github/v/release/MehmetCanWT/sonata?style=for-the-badge&color=B79CED&labelColor=0d1117)](https://github.com/MehmetCanWT/sonata/releases/latest)
[![Active Users](https://img.shields.io/endpoint?url=https%3A%2F%2Fsonata-stats.trwinner9.workers.dev%2Fv1%2Fbadge.json&style=for-the-badge&labelColor=0d1117)](PRIVACY.md)
[![License](https://img.shields.io/github/license/MehmetCanWT/sonata?style=for-the-badge&color=8F96D9&labelColor=0d1117)](LICENSE)
[![Downloads](https://img.shields.io/github/downloads/MehmetCanWT/sonata/total?style=for-the-badge&color=7C6CE0&labelColor=0d1117)](https://github.com/MehmetCanWT/sonata/releases)
[![Engine](https://img.shields.io/badge/Engine-Rust%20%2B%20UniFFI-f97316?style=for-the-badge&labelColor=0d1117)](#architecture)

<br/>

<a href="https://github.com/MehmetCanWT/sonata/releases/latest" target="_blank" rel="noopener noreferrer"><img src="https://cdn.jsdelivr.net/gh/JMcrafter26/badges@main/src/assets/supported/android/cozy.svg" alt="Download for Android" height="54"/></a>

<br/><br/>

### Aesthetic Cross-Platform Music Player — Android, Desktop (Linux, macOS, Windows) &amp; Terminal

[**Download**](#download) · [**Screenshots**](#screenshots) · [**Features**](#features) · [**Local &amp; Cloud Sources**](docs/local-and-cloud-sources.md) · [**Docs**](#documentation) · [**Build from Source**](#build-from-source) · [**Privacy**](PRIVACY.md) · [**Terms**](TERMS.md) · [**Disclaimer**](#disclaimer)

<br/>

</div>

> [!IMPORTANT]
> Sonata is an independent open-source music client and is not affiliated with, endorsed by, or connected to Google, YouTube Music, Tidal, Qobuz, Deezer, Spotify, or JioSaavn in any way. Use it at your own discretion.

---

<div align="center">

<h1><a id="features"></a>Features</h1>

<table>
  <tr>
    <td width="50%" valign="top">

#### Multi-Provider Streaming &amp; Hi-Res Lossless Audio
- **4 Native Streaming Providers** — sign in directly to **YouTube Music** (`TVHTML5` `itag=774` Opus Extreme / `itag=141` AAC Extreme), **Deezer** (native Hi-Res FLAC up to **24-bit / 192 kHz**, liked songs, saved albums, followed artists, custom playlist covers, `log.listen` history &amp; algorithmic Home/Flow), **Tidal** (lossless/Hi-Res, favorites &amp; playlists), and **Qobuz** (lossless/Hi-Res FLAC &amp; favorites) with strict **provider isolation** — switching or signing out never leaks another service's playlists, pins, or history.
- **Full Library Sync &amp; Direct Playlist Management** — create, edit, upload custom covers, and **delete playlists directly from Sonata** across YouTube Music, Deezer, Tidal, and Qobuz. Remote playback automatically syncs history and likes back to your active streaming service, while local/self-hosted playback stays **strictly local**.
- **Smart Offline Downloads &amp; Auto-FLAC Upgrade** — download in `Lossless FLAC` down to `Data Saver` (automatically leveraging enabled extensions and JioSaavn when active), toggle **Auto-Upgrade Lossy Downloads to FLAC** on or off, and configure **Smart Offline Sync intervals** (`1h / 3h / 6h / 12h / 24h`) with internal/external storage support.
- **10-Band Studio EQ, Automix &amp; Audio Pipeline** — 64-bit RBJ biquad parametric/graphic studio EQ (with AutoEQ import), beat-aligned dual-deck Automix &amp; `0–12s` crossfade, and a live 4-stage **Audio Pipeline Inspector** showing source codec/bitrate, DSP chain, and Android public output transport &amp; hardware profile (Bluetooth/USB/Speaker route, sample rate, channel mask).

#### Cross-Platform Ecosystem
- **Android (`GMS` &amp; `FOSS` Flavors, Phone, Tablet &amp; Wear OS)** — native Jetpack Compose + Media3 ExoPlayer client backed by async Rust (`sonata-core` via UniFFI), adaptive portrait/landscape layouts, 3 home-screen music widgets with synced lyrics, Android Auto, Wear OS session sync, and **60 / 90 / 120 Hz** pacing.
- **Cross-Platform Desktop (`sonata-desktop`)** — Tauri v2 (Linux, macOS, Windows) with a React 19 + TypeScript + Tailwind CSS v4 + shadcn/ui matte obsidian interface, Dark &amp; Light modes, 60 FPS interpolated word-synced immersive lyrics, MPRIS2 / OS media controls (`souvlaki`), System Tray, and `en`/`tr`/`ru` UI localization.
- **Terminal Client (`sonata`)** — ultra-fast Ratatui TUI (Linux &amp; macOS) with Kitty/Ghostty/WezTerm/iTerm2/Sixel/Halfblock artwork, animated motion covers, 60 FPS character-by-character lyrics with `tachyonfx` transitions, `en`/`tr`/`ru` localization, and responsive Mini Mode.

    </td>
    <td width="50%" valign="top">

#### Android Design Systems &amp; Full-Bleed Artwork
- **Three Polished Android Design Systems (`System`, `Light` &amp; True-Black `Dark`)** — monochrome editorial **Basic**, gothic **Crimson Reliquary**, and **Material 3 Expressive** (tonal `secondaryContainer` active pills, hairline card surfaces, refined mini player, and active provider pill).
- **Full-Bleed Edge-to-Edge Artwork (Default ON)** — full-bleed Playlist, Album, and Artist hero covers across **all three themes** (with automatic 2×2 track collage fallbacks) plus full-screen Now Playing cover art enabled by default.
- **Duotone Mood Sleeves &amp; Visual Share Cards** — 15 looping procedural animated mood covers paired with palette-matched visual share cards (`SonataShareSheet`) and animated lyric video export (`LyricVideoExporter`).
- **Animated Album Covers (Canvas) &amp; Word-Synced Lyrics** — Apple Music HLS / Tidal / Community Canvas motion covers plus multi-provider word-synced &amp; dual-voice karaoke lyrics (`lrc.red` TTML, BetterLyrics, LyricsPlus, LRCLIB, KuGou, NetEase, QQ Music, YTM, Genius) with live translation, romanization, custom lyric fonts, and per-track timing offsets.
- **Sonata Connect, Discord RPC, Scrobbling &amp; Stats** — LAN device handoff (UDP `45389` / TCP `45390`) with 6-digit PIN &amp; Approve/Reject pairing, official Sonata Discord Rich Presence, Last.fm &amp; ListenBrainz scrobbling, and on-device SQLite Listening Stats.

#### Controls, Local Sources &amp; Transparent Privacy
- **Polished Categorized Settings** — searchable 9-category settings with tonal icon badges, localized streaming account switcher (`en`/`tr`/`ru`), playback speed, silence skip, sleep timer with fade-out, and flavor-tagged version telemetry.
- **Local &amp; Self-Hosted Sources + Personal Only Mode** — browse and stream directly from **Local Music** folders (with junk exclusion &amp; SAF folder picker), **Jellyfin**, **Subsonic / Navidrome**, **WebDAV**, and **SMB2/SMB3** (`smbj`) shares with embedded FLAC tags, `artist.json`/`artist.nfo`, folder cover art, sidecar `.ttml`/`.lrc` lyrics, live `kbps` telemetry, and full offline/personal network isolation ([docs/local-and-cloud-sources.md](docs/local-and-cloud-sources.md)).
- **Zero Ad/Analytics SDKs + Opt-Out Deduplicated Active User Counter** — no ad networks, no Firebase, no Crashlytics, `AndroidKeyStore` AES-256-GCM encryption, sandboxed JS cipher, reproducible APKs (`dependenciesInfo` disabled), plus a transparent opt-out **Anonymous Active User Counter** (both `GMS` &amp; `FOSS`, SHA-256 `ANDROID_ID` deduplication so 1 device = 1 count, toggleable in *Settings → Data &amp; Updates*; backed by our open-source Cloudflare Worker + D1 in [`website/worker/`](website/worker/README.md)). See [PRIVACY.md](PRIVACY.md) and [TERMS.md](TERMS.md).
- **Built-in Updates** — GitHub Releases update alerts across Android, Desktop, and Terminal, plus in-app arm64 APK auto-download &amp; `PackageInstaller` launch on Android.

    </td>
  </tr>
</table>

</div>

---

<div align="center">

<h1><a id="screenshots"></a>Desktop &amp; Terminal Screenshots</h1>

<table>
  <tr>
    <th width="50%">Desktop (<code>sonata-desktop</code>)</th>
    <th width="50%">Terminal TUI (<code>sonata</code> — Linux &amp; macOS)</th>
  </tr>
  <tr>
    <td align="center" width="50%">
      <img src="assets/hyprland-glass-desktop.png" alt="Sonata Linux Wayland Desktop" width="100%" />
    </td>
    <td align="center" width="50%">
      <img src="assets/hyprland-glass.png" alt="Sonata Terminal TUI" width="100%" />
    </td>
  </tr>
</table>

</div>

---

<div align="center">

<h1><a id="download"></a>Download</h1>

<table>
  <tr>
    <td width="50%" valign="top">

#### Android (Mobile, Tablet &amp; Wear OS, `arm64-v8a`)
- **Two Side-by-Side Flavors:** **`GMS`** (`dev.sonata.android`, includes Wear OS Data Layer support) and **`FOSS`** (`dev.sonata.android.foss`, zero proprietary libraries).
- **Obtainium (Auto-Updates):** Add `https://github.com/MehmetCanWT/sonata` with APK filter `Sonata-.*-arm64\.apk$`.
- **Direct APK:** Grab the latest signed **`GMS`** or **`FOSS`** APK from [GitHub Releases](https://github.com/MehmetCanWT/sonata/releases/latest).

    </td>
    <td width="50%" valign="top">

#### Desktop (Linux, macOS, Windows) &amp; Terminal
- **Linux Packages &amp; AppImage:** Download **`.deb`**, **`.rpm`**, **`.tar.gz`**, or **`AppImage`** from [GitHub Releases](https://github.com/MehmetCanWT/sonata/releases/latest) (`--tui` launches the terminal client).
- **macOS (`arm64`) &amp; Windows (`x64`):** Download Desktop (**`.dmg`** / **`.app.tar.gz`** or **`-setup.exe`** / **`.msi`** / portable **`.exe`**) or the macOS Terminal TUI (**`sonata-*-macos-arm64.tar.gz`**; install runtime dependencies via `brew install mpv yt-dlp ffmpeg`) from [GitHub Releases](https://github.com/MehmetCanWT/sonata/releases/latest).
- **One-Line Installer:**
  ```sh
  # Terminal client (sonata)
  curl -fsSL https://raw.githubusercontent.com/MehmetCanWT/sonata/main/install.sh | sh

  # Desktop GUI (sonata-desktop)
  curl -fsSL https://raw.githubusercontent.com/MehmetCanWT/sonata/main/install-desktop.sh | sh
  ```
- **Arch Linux / NixOS / Flatpak:** `makepkg -si` (`PKGBUILD` / `PKGBUILD.desktop`), `flake.nix`, or Flathub manifest ([docs/flathub.md](docs/flathub.md)).

    </td>
  </tr>
</table>

</div>

---

<a id="architecture"></a>
<a id="build-from-source"></a>

<details>
<summary><strong>Architecture &amp; Build from Source</strong></summary>

### Workspace Layout

| Crate / Folder | Role |
|---|---|
| `crates/sonata-core` | Portable Rust engine (auth, Hi-Fi cipher &amp; stream resolution, YouTube Music / Deezer / Tidal / Qobuz / Spotify / JioSaavn providers, multi-provider TTML/YRC/KRC/LRCLIB lyrics, SQLite WAL cache, motion media discovery, redaction, updater) |
| `crates/sonata-runtime` | Shared desktop/TUI runtime adapter (Linux, macOS, Windows) (`mpv` IPC, `PlaybackSession`, shared Linux download pipeline &amp; MPRIS2 server, browser cookie extraction, `yt-dlp` fast-start/recovery, `ffmpeg` motion decoding, `en`/`tr`/`ru` i18n, XDG TOML config, Hyprland IPC) |
| `crates/sonata-android` + `android/` | Cancellable async UniFFI Rust bridge (`libsonata_android.so`) + Jetpack Compose / Media3 ExoPlayer Android app (`Basic`, `Crimson Reliquary`, and `Material 3 Expressive` design systems across `System`, `Light`, and true-black `Dark`, `GMS`/`FOSS` flavors, `en`/`tr`/`ru` i18n, multi-provider playlist/cover/delete editor, Smart Offline Sync, Active User Counter, 10-band Studio EQ, Automix, Android Auto, Wear OS, Sonata Connect, Discord RPC, Scrobbling &amp; Stats, Share Sheet, 3 Widgets, in-app APK updater) + Baseline Profile and Macrobenchmark module |
| `crates/sonata-desktop` + `desktop-ui/` | Cross-platform Tauri v2 desktop client (Linux, macOS, Windows) with React + Tailwind CSS v4 + shadcn/ui matte obsidian UI, MPRIS2 / `souvlaki` media controls &amp; system tray |
| `crates/sonata-tui` | Ratatui terminal client (Linux &amp; macOS) with Kitty/Ghostty/WezTerm/iTerm2/Sixel/Halfblock artwork, `tachyonfx` transitions &amp; 60 FPS synced lyrics |
| `website/` + `website/worker/` | Product landing site (Vite + React + Tailwind) and open-source Cloudflare Worker + D1 deduplicated active user counter API |

### Build Commands

```sh
# Rust workspace (Desktop & Terminal TUI — Linux / macOS)
cargo build --release --locked -p sonata-tui -p sonata-desktop

# Android native library + release APKs (JDK 21, Android SDK 35, NDK 27.2.12479018, cargo-ndk)
rustup target add aarch64-linux-android
cargo ndk -t arm64-v8a -P 31 -o android/app/src/main/jniLibs build -p sonata-android --release --locked
cd android && ./gradlew :app:assembleGmsRelease :app:assembleFossRelease --console=plain
```

### Verification Suite

```sh
./scripts/check_boundaries.sh
cargo fmt --all -- --check
cargo clippy --workspace --all-targets --all-features --locked -- -W unreachable_pub -D warnings
cargo test --offline -p sonata-core -p sonata-runtime -p sonata-desktop -p sonata-tui -p sonata-android
cd android && ./gradlew testFossDebugUnitTest testGmsDebugUnitTest :app:lintFossDebug :app:lintGmsDebug --console=plain
```

</details>

---

<div align="center">

<h1><a id="documentation"></a>Documentation</h1>

| Guide | Topic |
|---|---|
| [Third-Party Integrations](docs/integrations.md) | MPRIS2 `sonata:motionArtUrl`, structured `$XDG_RUNTIME_DIR/sonata/now_playing.json` (`schema_version = 2`) &amp; `lyrics.json` for Waybar / Quickshell / widgets |
| [Local &amp; Cloud Sources](docs/local-and-cloud-sources.md) | Folder structure, Personal Only Mode, Jellyfin / Subsonic / WebDAV / SMB metadata, `artist.json`/`artist.nfo`, artwork, `.ttml`/`.lrc` lyrics &amp; FLAC `kbps` / `itag` badges |
| [Flatpak &amp; Flathub](docs/flathub.md) | `dev.sonata.Desktop` sandbox permissions, offline `cargo-sources.json` generation &amp; Flathub validation |
| [Cross-Platform Feature Guide](docs/cross-platform.md) | Feature matrix across Android, Desktop (`sonata-desktop` — Linux, macOS, Windows), and Terminal (`sonata` — Linux &amp; macOS) |
| [Architecture](docs/architecture.md) | Workspace crate boundaries, UniFFI bridge &amp; playback session internals |
| [Active User Counter Worker](website/worker/README.md) | Self-hostable Cloudflare Worker + D1 schema (`PRIMARY KEY (device_hash)`) powering deduplicated active device counts |
| [Privacy Policy](PRIVACY.md) | Local storage, `0o600`/`0o700` credentials, zero ad/analytics SDKs &amp; opt-out deduplicated active user counter |
| [Terms of Service](TERMS.md) | MIT open-source license, BYO third-party streaming account compliance, extensions disclaimer &amp; warranty limits |

</div>

---

<div align="center">

<h1><a id="disclaimer"></a>Disclaimer &amp; Legal Notice</h1>

Sonata is an independent, community-driven third-party audio player and client. It is **not** associated with Google LLC, YouTube Music, Tidal, Qobuz, Deezer, Spotify AB, JioSaavn, or any of their parent companies.

- **Extensions.** Sonata does not host media. Users choose which third-party extensions to install. The project does not control or endorse their services or content.
- **Responsibility.** Use only content and services you have permission to access. You are responsible for your use of extensions and for following applicable laws and service terms. See [TERMS.md](TERMS.md) and the [MIT License](LICENSE) for warranty and liability limits.
- **Privacy:** All session cookies and caches are stored locally on your device with restricted permissions (`0o600`/`0o700`). Sonata contains zero ad or analytics SDKs; the optional active user counter is strictly SHA-256 deduplicated and can be disabled anytime in Settings. See [PRIVACY.md](PRIVACY.md).

</div>

---

<div align="center">

<h1><a id="license"></a>License</h1>

This project is licensed under the **MIT License**. See the [LICENSE](LICENSE) file for details.

</div>
