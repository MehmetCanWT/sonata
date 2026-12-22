<div align="center">

<img src="assets/readme/hero-material3.png" alt="Sonata — Open-Source Cross-Platform Lossless Music Player" width="100%" />

<br/><br/>

[![Latest Release](https://img.shields.io/github/v/release/MehmetCanWT/sonata?style=for-the-badge&logo=github&color=8ED0C8&labelColor=0d1117)](https://github.com/MehmetCanWT/sonata/releases/latest)
[![Active Users](https://img.shields.io/endpoint?url=https%3A%2F%2Fsonata-stats.trwinner9.workers.dev%2Fv1%2Fbadge.json&style=for-the-badge&labelColor=0d1117)](docs/PRIVACY.md)
[![Downloads](https://img.shields.io/github/downloads/MehmetCanWT/sonata/total?style=for-the-badge&color=94B8FF&labelColor=0d1117)](https://github.com/MehmetCanWT/sonata/releases)
[![Engine](https://img.shields.io/badge/Core-Rust%20%2B%20UniFFI-f97316?style=for-the-badge&logo=rust&logoColor=white&labelColor=0d1117)](#architecture)
[![License](https://img.shields.io/github/license/MehmetCanWT/sonata?style=for-the-badge&color=B79CED&labelColor=0d1117)](#legal)

<br/>

<a href="https://github.com/MehmetCanWT/sonata/releases/latest" target="_blank" rel="noopener noreferrer"><img src="https://img.shields.io/badge/Download_for-Android-3DDC84?style=for-the-badge&logo=android&logoColor=white&labelColor=0d1117" alt="Download for Android" height="52"/></a>

<br/>

![Android](https://img.shields.io/badge/Android-GMS%20%26%20FOSS-3DDC84?style=flat-square&logo=android&logoColor=white&labelColor=161b22)
![Linux](https://img.shields.io/badge/Linux-Desktop%20%26%20TUI-FCC624?style=flat-square&logo=linux&logoColor=black&labelColor=161b22)
![macOS](https://img.shields.io/badge/macOS-Desktop%20%26%20TUI-ffffff?style=flat-square&logo=apple&logoColor=white&labelColor=161b22)
![Windows](https://img.shields.io/badge/Windows-Desktop-0078D4?style=flat-square&logo=windows&logoColor=white&labelColor=161b22)

<br/>

**Shared Rust Core · Native Hi-Res FLAC (24-bit / 192 kHz) · `.sflx` Extensions · Zero Ads & Trackers**

<br/>

[**Showcase**](#showcase) · [**Capabilities**](#capabilities) · [**Download**](#download) · [**Architecture**](#architecture) · [**Docs**](#documentation) · [**Legal & License**](#legal)

</div>

---

<div align="center">

<h2 id="showcase">Showcase</h2>

<img src="assets/readme/three-themes.png" alt="Sonata Android — Material 3 Expressive, Basic OLED, and Crimson Reliquary Themes" width="100%" />

<sub><strong>Three Android Design Systems</strong> — Material 3 Expressive · Basic OLED · Crimson Reliquary (System, Light &amp; True-Black Dark)</sub>

<br/><br/>

<img src="assets/readme/audiophile-dsp.png" alt="Sonata Studio Equalizer and Live 4-Stage FLAC Audio Pipeline" width="100%" />

<sub><strong>Audiophile DSP &amp; Signal Transparency</strong> — 10-Band Graphic/Parametric Studio EQ · AutoEQ <code>.txt</code> Import · Live FLAC Audio Pipeline</sub>

<br/><br/>

<img src="assets/readme/mobile-experience.png" alt="Sonata Material 3 Home, Explore, Synced Lyrics, and Basic OLED Home" width="100%" />

<sub><strong>Mobile Experience</strong> — Multi-Source Home · Mood &amp; Radio Discovery · 60 FPS Word-Synced Lyrics · Pure Black OLED</sub>

<br/><br/>

<table>
  <tr>
    <th width="50%">Desktop GUI (<code>sonata-desktop</code> — Linux · macOS · Windows)</th>
    <th width="50%">Terminal Client (<code>sonata</code> — Linux · macOS)</th>
  </tr>
  <tr>
    <td align="center" width="50%">
      <img src="assets/hyprland-glass-desktop.png" alt="Sonata Cross-Platform Desktop GUI" width="100%" />
    </td>
    <td align="center" width="50%">
      <img src="assets/hyprland-glass.png" alt="Sonata Ratatui Terminal TUI" width="100%" />
    </td>
  </tr>
</table>

</div>

---

<h2 id="capabilities" align="center">Capabilities</h2>

| Pillar | What Sonata Ships |
| :--- | :--- |
| **Native Streaming** | Direct sign-in to **YouTube Music** (`Opus 774` / `AAC 141`), **Deezer** (Hi-Res FLAC up to **24-bit / 192 kHz**), **Tidal**, and **Qobuz** — strict provider isolation, full playlist CRUD & custom cover uploads. |
| **Local & Self-Hosted** | **Local Music** folders (SAF picker & junk filter), **Jellyfin**, **Subsonic / Navidrome**, **WebDAV**, and **SMB2/SMB3** (`smbj`) with embedded FLAC tags, `.ttml`/`.lrc` sidecars & **Personal Only Mode** ([guide](docs/local-and-cloud-sources.md)). |
| **`.sflx` Extensions** | Sandboxed `boa_engine` runtime compatible with **SpotiFLAC** & **MornyeApp** extensions — zero bundled bloat, user-installed only, drag-to-reorder resolver priority. |
| **Lossless & Offline** | Verified seekable `.flac` downloads (down to Data Saver), toggleable **Auto-Upgrade to FLAC**, **Smart Offline Sync** (`1h–24h`), and internal/SD storage support. |
| **Audiophile DSP** | **10-band 64-bit RBJ** Graphic & Parametric Studio EQ, EqualizerAPO **AutoEQ `.txt`** import, **BS2B** crossfeed, ReplayGain / EBU R128, beat-aligned dual-deck **Automix** (`0–12s`, `Beat This! small0` + `Silero VAD` + pure Rust DSP), Exclusive Mode & **Live Audio Pipeline**. |
| **Discovery & Models** | **Zero bundled ONNX models** (smaller APK/binary). Ready-to-use `MIT` / `Apache-2.0` models downloaded directly from Hugging Face with LFS SHA-256 verification and automatic 24-hour revision updates (`hf-models-state.json`). Serverless Discovery mixes via **CLAP Audio** (512-d FP16) + **ListenBrainz Labs** / **MusicBrainz WS/2** (`1 req/s` rate limit, local TTL cache, **MixEngine v2**). |
| **Visuals & Lyrics** | 3 Android themes, full-bleed & animated **Canvas** covers, 15 duotone mood sleeves, share cards & lyric video export, 60 FPS word-synced/karaoke lyrics (`lrc.red`, BetterLyrics, LyricsPlus, LRCLIB, synced `.lrc`, NetEase, KuGou, QQ, YTM, Genius — no forced-alignment model) with live translation & romanization. |
| **Cross-Platform & Sync** | **Android** (`GMS` & `FOSS`, Phone/Tablet, Android Auto, Wear OS, 3 widgets, `60/90/120 Hz`), **GPUI Desktop** (MPRIS2 / native media controls, Tray), **Ratatui TUI** (Kitty/Ghostty/WezTerm/Sixel, `tachyonfx`), Discord RPC, Last.fm & ListenBrainz, `en`/`tr`/`ru` i18n. |

<details>
<summary><strong>View Architecture &amp; Pipeline Diagrams (Native Sources · <code>.sflx</code> Runtime · Lossless Downloads)</strong></summary>
<br/>
<div align="center">
  <img src="assets/readme/architecture-sources.png" alt="Sonata Native Multi-Provider Architecture" width="100%" />
  <br/><br/>
  <img src="assets/readme/architecture-extensions.png" alt="Sonata SpotiFLAC and MornyeApp .sflx Extension Runtime" width="100%" />
  <br/><br/>
  <img src="assets/readme/lossless-pipeline.png" alt="Sonata Verified Lossless FLAC Downloads and Mid-Track Upgrade" width="100%" />
</div>
</details>

---

<h2 id="download" align="center">Download &amp; Install</h2>

<table>
  <tr>
    <td width="50%" valign="top">

### Android (`arm64-v8a`)
- **Direct APK:** Grab signed **`GMS`** (`dev.sonata.android`, Wear OS Data Layer) or **`FOSS`** (`dev.sonata.android.foss`, zero proprietary libs) from [GitHub Releases](https://github.com/MehmetCanWT/sonata/releases/latest).
- **Obtainium Auto-Updates:** Add `https://github.com/MehmetCanWT/sonata` with APK filter:
  ```regex
  Sonata-.*-arm64\.apk$
  ```
- **In-App Updater:** Built-in GitHub Releases alert & `PackageInstaller` auto-download.

    </td>
    <td width="50%" valign="top">

### Desktop &amp; Terminal
- **One-Line Install (Linux / macOS):**
  ```sh
  # Terminal TUI (sonata)
  curl -fsSL https://raw.githubusercontent.com/MehmetCanWT/sonata/main/install.sh | sh

  # Desktop GUI (sonata-desktop)
  curl -fsSL https://raw.githubusercontent.com/MehmetCanWT/sonata/main/install-desktop.sh | sh
  ```
- **Packages:** `.deb`, `.rpm`, `AppImage`, `.tar.gz`, macOS `.dmg` (`arm64`), Windows `.exe`/`.msi` (`x64`) on [GitHub Releases](https://github.com/MehmetCanWT/sonata/releases/latest) (`--tui` launches terminal mode; macOS TUI requires `brew install mpv yt-dlp ffmpeg`).
- **Distros:** Arch `PKGBUILD` / `PKGBUILD.desktop`, Nix `flake.nix`, Flatpak ([docs/flathub.md](docs/flathub.md)).

    </td>
  </tr>
</table>

---

<a id="architecture"></a>
<a id="build-from-source"></a>

<details>
<summary><strong>Architecture &amp; Build from Source</strong></summary>

### Workspace Crates

| Crate / Path | Role |
| :--- | :--- |
| `crates/sonata-core` | Portable Rust core — native providers (YTM, Deezer, Tidal, Qobuz, Local/Self-Hosted), sandboxed `.sflx` runtime (`boa_engine`), Hi-Fi cipher, Hugging Face auto-updating ONNX model manager (`hf-models-state.json`), serverless Discovery (`MixEngine v2`, ListenBrainz Labs / MusicBrainz WS/2), multi-provider lyrics, SQLite WAL cache, motion art & updater |
| `crates/sonata-runtime` | Shared Desktop/TUI runtime — `mpv` IPC, `PlaybackSession`, MPRIS2 / `souvlaki`, browser cookie extraction, `yt-dlp` recovery, `ffmpeg` motion art, Hyprland IPC |
| `crates/sonata-android` + `android/` | Async UniFFI bridge (`libsonata_android.so`) + Jetpack Compose / Media3 ExoPlayer app (3 design systems, `GMS`/`FOSS`, Studio EQ, Automix, Android Auto, Wear OS, 3 widgets, Baseline Profile) |
| `crates/sonata-gpui` | Standalone GPU-accelerated cross-platform GPUI desktop app (`sonata-desktop`) |
| `crates/sonata-tui` | Ratatui terminal client with Kitty/Ghostty/WezTerm/iTerm2/Sixel/Halfblock art & `tachyonfx` 60 FPS lyrics |
| `website/` + `website/worker/` | Landing page + open-source Cloudflare Worker & D1 deduplicated active user counter |

### Build & Verify

```sh
# Desktop GUI (GPUI) & Terminal TUI
cargo build --release --locked -p sonata-tui
cargo build --manifest-path crates/sonata-gpui/Cargo.toml --release -p sonata --bin sonata

# Android native library & release APKs (JDK 21, SDK 35, NDK 27.2.12479018, cargo-ndk)
rustup target add aarch64-linux-android
cargo ndk -t arm64-v8a -P 31 -o android/app/src/main/jniLibs build -p sonata-android --release --locked
cd android && ./gradlew :app:assembleGmsRelease :app:assembleFossRelease --console=plain

# Workspace verification suite
./scripts/check_boundaries.sh
cargo fmt --all -- --check
cargo clippy --workspace --all-targets --all-features --locked -- -W unreachable_pub -D warnings
cargo test --workspace
cd android && ./gradlew testFossDebugUnitTest testGmsDebugUnitTest :app:lintFossDebug :app:lintGmsDebug --console=plain
```

</details>

<br/>

<h2 id="documentation" align="center">Documentation</h2>

All project documentation, policies, changelogs, and architecture records live in [`docs/`](docs/):

| Guide | Coverage |
| :--- | :--- |
| [Changelog](docs/CHANGELOG.md) | Release history, features, and fixes across Android, Desktop, and Terminal |
| [Contributing](docs/CONTRIBUTING.md) | Development setup, code style, testing, and pull request guidelines |
| [Local & Cloud Sources](docs/local-and-cloud-sources.md) | Personal Only Mode, Jellyfin / Subsonic / WebDAV / SMB, tags, sidecar lyrics & quality badges |
| [Third-Party Integrations](docs/integrations.md) | MPRIS2 `sonata:motionArtUrl`, `$XDG_RUNTIME_DIR/sonata/now_playing.json` v2 & `lyrics.json` for Waybar / Quickshell |
| [Cross-Platform Guide](docs/cross-platform.md) | Feature matrix across Android, Desktop (`sonata-desktop`), and Terminal (`sonata`) |
| [Architecture](docs/architecture.md) | Workspace crate boundaries, UniFFI bridge & playback session internals |
| [How It Works](docs/how-it-works.md) | Streaming pipeline, cipher resolution, caching, and DSP flow |
| [Codebase Analysis](docs/codebase-analysis.md) | Repository layout, module ownership, and maintenance conventions |
| [Android Research](docs/android-research.md) | Android audio pipeline, Compose performance, and Wear OS notes |
| [Architecture Decision Records](docs/adr/0002-core-runtime-android-boundary.md) | [ADR-0001 Baseline](docs/adr/0001-baseline.md) · [ADR-0002 Core/Runtime/Android Boundary](docs/adr/0002-core-runtime-android-boundary.md) |
| [Flatpak & Flathub](docs/flathub.md) | `dev.sonata.Desktop` sandbox permissions, offline `cargo-sources.json` & validation |
| [Active User Counter Worker](docs/active-users-worker.md) | Self-hostable Cloudflare Worker + D1 schema (`PRIMARY KEY (device_hash)`) |
| [Privacy Policy](docs/PRIVACY.md) | Local-only storage, opt-out active user counter, and zero ad/analytics SDK guarantee |
| [Terms of Service](docs/TERMS.md) | Usage terms, third-party account compliance, and warranty/liability limits |
| [Third-Party Notices](docs/THIRD_PARTY_NOTICES.md) | Open-source attributions, Hugging Face `MIT`/`Apache-2.0` ONNX models, MetaBrainz APIs, and licenses |

---

<a id="disclaimer"></a>
<a id="license"></a>
<h2 id="legal" align="center">Legal, Privacy &amp; License</h2>

- **Disclaimer:** Sonata is an independent, community-driven open-source audio player and client. It is **not** affiliated with, endorsed by, or connected to Google LLC, YouTube Music, Tidal, Qobuz, Deezer, Spotify AB, JioSaavn, or any of their parent companies.
- **Extensions & Responsibility:** Sonata does not host media. Third-party `.sflx` extensions are installed solely at the user's discretion; the project does not control or endorse external services or content. Use only media and services you have permission to access.
- **Privacy:** Zero ad or analytics SDKs (no Firebase, no Crashlytics). Credentials and caches stay local (`0o600`/`0o700`, `AndroidKeyStore` AES-256-GCM). The optional anonymous active user counter uses SHA-256 device deduplication and can be disabled anytime in *Settings → Data & Updates*. Read the full [**Privacy Policy**](docs/PRIVACY.md).
- **Terms of Service:** Usage terms, third-party account compliance, and warranty/liability limits are detailed in [**Terms of Service**](docs/TERMS.md).
- **License & Notices:** Dual-licensed under [**MIT**](LICENSE-MIT) or [**Apache-2.0**](LICENSE-APACHE) (`MIT OR Apache-2.0`). Zero bundled ONNX models; optional `MIT` / `Apache-2.0` models auto-update directly from Hugging Face. See [**Third-Party Notices**](docs/THIRD_PARTY_NOTICES.md).

<div align="center">
  <br/>
  <sub><a href="docs/CHANGELOG.md">Changelog</a> · <a href="docs/CONTRIBUTING.md">Contributing</a> · <a href="docs/PRIVACY.md">Privacy Policy</a> · <a href="docs/TERMS.md">Terms of Service</a> · <a href="docs/THIRD_PARTY_NOTICES.md">Notices</a> · <a href="LICENSE-MIT">MIT</a> / <a href="LICENSE-APACHE">Apache-2.0</a></sub>
</div>
