# How Sonata Works

See [architecture.md](architecture.md) for the crate, UniFFI, and process layout.

## 1. Authentication

### Native Streaming Providers (YouTube Music, Deezer, Tidal, Qobuz)
1. **Desktop & Terminal**: [`sonata-runtime/src/auth/browser.rs`](../crates/sonata-runtime/src/auth/browser.rs) extracts logged-in session cookies from supported local browsers (Gecko profiles are copied into a `0o700` temp directory cleaned on drop; Chromium browsers run `yt-dlp --cookies-from-browser` with a bounded timeout). [`sonata-core/src/auth/cookies.rs`](../crates/sonata-core/src/auth/cookies.rs) parses Netscape/header formats and persists `~/.cache/sonata/yt_cookies.txt` using owner-only `0o600` creation permissions.
2. **Android**: In-app WebView login sheets authenticate directly with **YouTube Music**, **Deezer** (ARL/cookie), **Tidal** (OAuth/session), or **Qobuz**, saving credentials privately under `filesDir/sonata/` (`0o600`). **Sign Out** and **Account Switching** asynchronously clear WebView cookies, `WebStorage`, cache, history, and local disk caches so playlists, pins, and history stay strictly isolated per provider.
3. For every InnerTube request, `YtMusicClient` sends cookies alongside `Authorization: SAPISIDHASH <ts>_<sha1(ts + " " + SAPISID + " " + origin)>` (covering `SAPISID` / `__Secure-1PAPISID` / `__Secure-3PAPISID` and `X-Goog-PageId` for Brand Channels).
4. Logs and surfaced errors pass through `sonata_core::redaction`, scrubbing cookies, authorization headers, `arl` tokens, and signed media URLs.

### Spotify
- Public playlists work **without credentials** via `fetch_embed_playlist` (`providers/spotify/embed.rs`).
- With an optional `sp_dc` cookie, `SpotifyClient` (`providers/spotify/mod.rs`) authenticates GraphQL requests and matches Spotify tracks to YouTube audio (`providers/hifi/matching.rs`).

## 2. Playback, Quality Upgrades & Attribution

1. **Fast start**: `sonata-core::providers::hifi::StreamResolver` (configured per client via `ResolverProfile`) prefers cached files and pure-Rust InnerTube responses first; on Linux, `sonata-runtime::process::LinuxStreamResolver` adds bounded `yt-dlp` fallback and recovery.
2. **Native Extreme Audio (`itag=774` / `141`)**: `TVHTML5` InnerTube negotiation paired with the zero-AST `base.js` cipher hook (`providers/hifi/cipher.rs`, executed via sandboxed `CliJsCipherBridge` in `sonata-runtime` using `deno` or Node `--permission` on desktop/TUI, or `AndroidJsCipherSolver` WebView on Android) unlocks ~256–321 kbps Opus and 256 kbps AAC Extreme streams.
3. **Hi-Fi & JioSaavn upgrades**: Background quality upgrades (`resolve_hifi_upgrade` plus consolidated pure-Rust `sonata-core::providers::jiosaavn` shared across Linux and Android via UniFFI) check cached, online, and offline tracks against user quality targets (`AudioQualityTier`), hot-swapping cleanly at current playback position (preserving play/pause state and settings) when a strictly higher bitrate stream is verified.
4. **Watchtime, History & Playlist Management**: Remote playback automatically reports back to the active streaming service (`YtMusicClient::report_playback`, Deezer `log.listen`, etc.) so Listening History, algorithmic recommendations, and annual recaps stay accurate — while local/self-hosted playback always stays strictly local. Sonata supports creating, editing, uploading custom covers, and deleting playlists directly across YouTube Music, Deezer, Tidal, and Qobuz.
5. **High-res artwork & animated Canvas**: `sonata-core::media` upscales artwork URLs and matches Deezer/iTunes covers, while `sonata-core::motion` (`MotionMedia`) discovers Apple Music HLS (`editorialVideo`), Tidal, and Community Canvas streams. Linux decodes frames via `ffmpeg` (`sonata-runtime::media::motion`); Android pairs slim LRU caching in `CanvasResolver.kt` with Media3 `PlayerSurface` and 15 bounded procedural mood animations (`SonataAnimatedArtworks.kt`).

## 3. Lyrics Pipeline

`lyrics/lrclib.rs::fetch_lyrics` resolves synced lyrics from **LRCLIB**, synced `.lrc` sidecars/caches, and multi-provider sources using concurrent scoring — with **no on-device forced-alignment model**:

1. **Local cache**: Checks SQLite + `.lrc`/`.txt` cache files first, upgrading legacy durationless/plain caches lazily via `.wordcheck`.
2. **Concurrent fetch (`tokio::join!`)**: Queries Apple Music TTML sources (`lrc.red` ISRC lookup, BetterLyrics, LyricsPlus v2, `lyrics-api.binimum.org`), LRCLIB, KuGou KRC, NetEase YRC, and QQ Music in parallel while rejecting version mismatches (`Remix`, `Slowed`, `Live`, etc.) and oversized duration deltas.
3. **Scoring & rendering**: Prefers high-density word-level timings and dual-voice `Lead`/`Counter`/`(x-bg)` spans; falls back to LRCLIB plain -> YTM native -> Genius.

## 4. On-Device Models, Automix & Serverless Discovery

Sonata ships **zero bundled ONNX models**, keeping APKs and desktop/terminal binaries small.

### Model Downloads & Auto-Updates
- **Direct Hugging Face fetches**: Ready-to-use `MIT` and `Apache-2.0` ONNX models are downloaded straight from Hugging Face onto the user's device:
  - `Xenova/clap-htsat-unfused` (`onnx/audio_model_quantized.onnx`, `Apache-2.0`)
  - `jenila-ai/beat-this-small0-onnx` (`CPJKU/beat_this` `small0`, `MIT`)
  - `onnx-community/silero-vad` (`onnx/model_int8.onnx`, `MIT`)
- **Integrity & atomic updates**: Each download is verified against its Hugging Face **LFS SHA-256** digest and installed via **atomic swap** so interrupted downloads never corrupt active models.
- **24-hour revision checks**: Clients check upstream Hugging Face revisions automatically every **24 hours**, persisting installed revisions and update metadata in `hf-models-state.json`.

### Automix
- Beat and downbeat tracking runs on **`Beat This! small0`** (`jenila-ai/beat-this-small0-onnx`, `MIT`).
- Vocal/voice activity detection runs on **`Silero VAD`** (`onnx-community/silero-vad`, `MIT`).
- Harmonic and loudness analysis runs in **pure Rust DSP** (Camelot key estimation via chroma / Krumhansl profiles, plus RMS / LUFS loudness measurement).

### Discovery & MixEngine v2
- **Audio embeddings**: **`CLAP Audio`** (`Xenova/clap-htsat-unfused`, `Apache-2.0`) produces **512-d FP16** embeddings on device for similarity matching and **multi-cluster taste profiles**.
- **Serverless metadata & similarity**: Direct device requests to **ListenBrainz Labs** and **MusicBrainz WS/2** (`CC0 1.0` data) run under a `1 req/s` rate limit with a local TTL cache — zero Sonata server or proxy.
- **Ranking & freshness (`MixEngine v2`)**: Generates personalized mixes using an **Unheard filter**, a **14-day exposure cooldown**, and **MMR (Maximal Marginal Relevance)** diversification.

## 5. Visual Polish, Localization & Updates

- **Desktop (`crates/sonata-gpui`, installed as `sonata-desktop`)**: Cross-platform GPU-accelerated native GPUI client sharing `sonata-core` directly, with Dark/Light/System GTK/wallpaper themes, word-synced lyrics, zero bundled ONNX models (auto-updating Hugging Face `MIT`/`Apache-2.0` models on demand), live diagnostics/logs, system tray, and MPRIS2 media controls.
- **Terminal (`sonata`)**: Ratatui TUI with Kitty/Sixel/Halfblock artwork, double-buffered `360x360` Kitty motion covers, `tachyonfx` region-scoped transitions (`ui/fx.rs`), and 60 FPS spring synced lyrics.
- **Android (`android/`)**: Three polished design systems — monochrome editorial **`Basic`**, gothic **`Crimson Reliquary`**, and **`Material 3 Expressive`** (`System`, `Light`, and true-black `#000000` `Dark`) — with full-bleed Playlist/Album/Artist covers enabled by default across all themes, visual PNG Share Cards (`SonataShareSheet.kt`), configurable Smart Offline Sync (`1h–24h`) + toggleable Auto-FLAC download upgrades, opt-out SHA-256 deduplicated `ActiveUserCounter` (`GMS` & `FOSS`), hardware 60/90/120 Hz pacing, `en`/`tr`/`ru` UI localization (`SonataStrings.kt`, `AppLanguage.SYSTEM` default), and user-initiated GitHub Releases APK downloads via `ApkUpdater.kt`.
