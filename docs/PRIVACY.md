# Privacy Policy

**Effective Date:** December 20, 2026

**Sonata** is a local-first music player across **Android (`GMS` & `FOSS`)**, **Cross-Platform Desktop (`sonata-desktop` on Linux, macOS, and Windows)**, and **Terminal (`sonata`)**. Your music library, credentials, listening history, and playback sessions run directly on your device.

---

## 1. Zero Ad/Analytics SDKs & Opt-Out Anonymous Active User Counter

- **No Advertising, Crash, or Behavioral Tracking SDKs:** Sonata contains **zero** ad networks, Firebase Analytics, Crashlytics, marketing beacons, or third-party telemetry SDKs. Android builds also disable encrypted Google Play dependency metadata (`dependenciesInfo` disabled for reproducible builds).
- **Scoped Update Permission:** `REQUEST_INSTALL_PACKAGES` is declared solely so users who explicitly tap **Download & Install** on an in-app GitHub Releases update prompt (`ApkUpdater.kt`) can launch Android's system `PackageInstaller` for the downloaded APK via scoped `FileProvider`.
- **Opt-Out Deduplicated Anonymous Active User Counter (GMS & FOSS):**
  - To display an accurate active user count on the Sonata website without tracking individuals or double-counting devices, Sonata sends a minimal anonymous heartbeat at most **once every 24 hours** to our open-source Cloudflare Worker (`https://sonata-stats.trwinner9.workers.dev/v1/heartbeat`, source in [`website/worker/active-users-worker.ts`](../website/worker/active-users-worker.ts)).
  - **User Control:** Enabled by default on both `GMS` and `FOSS` builds, and can be **turned off at any time** under *Settings → Data & Updates → Anonymous Active User Counter*. When disabled, zero heartbeats are sent.
  - **Strict 1-Device-1-Count Deduplication:** Sonata computes a one-way salted SHA-256 hash (`device_hash`) from Android's app-scoped `Settings.Secure.ANDROID_ID` (with zero extra Android permissions; falling back to a locally generated random UUIDv4 if unavailable). The Cloudflare D1 table uses `PRIMARY KEY (device_hash)` so **a single physical device is never counted more than once**, even across reinstalls.
  - **Exact Payload Sent:** `{ "device_hash": "<64-hex-sha256>", "platform": "android", "flavor": "gms|foss", "version": "<versionName>" }`.
  - **What Is NEVER Sent or Stored:** No IP addresses are stored in the database, no names, no emails, no account IDs, no cookies, no listening history, no search queries, no playlists, no hardware serial/IMEI, and no location data.
  - **Public Aggregate Stats:** `GET /v1/stats` exposes only non-identifying aggregate counters (`total_users`, `active_30d`, `active_24h`, and `by_flavor`).

## 2. Authentication, Provider Isolation & Session Storage

- **Supported Native Streaming Providers:** Sonata supports direct authentication with **YouTube Music**, **Tidal**, **Qobuz**, and **Deezer** (plus optional **Spotify** public embeds / `sp_dc`).
- **Strict Provider Isolation:** Library playlists, liked songs, saved albums, followed artists, pinned items, listening history, and home recommendations are strictly isolated to the currently active provider. Signing out clears WebView cookies, `WebStorage`, cache, history, and local provider caches so previous account data never leaks across providers.
- **Local Stays Strictly Local:** Playback of **Local Music** and self-hosted servers (**Jellyfin**, **Subsonic/Navidrome**, **WebDAV**, **SMB2/SMB3**) stays strictly local and is **never** attributed or reported to YouTube Music, Deezer, Tidal, or Qobuz.
- **Desktop & Terminal (Browser Cookie Extraction):** Sonata can read session cookies locally from supported desktop browsers (Zen Browser, Firefox, LibreWolf, Floorp, Chrome, Chromium, Brave, Vivaldi, and Edge). Extracted cookies are stored locally under `~/.cache/sonata/` with owner-only `0o600` file permissions inside `0o700` directories.
- **Android (In-App WebView Sign-In & Keystore Encryption):** Provider session cookies/tokens are stored privately inside the app's sandboxed `filesDir/sonata/` (`0o600` on Unix). Persisted Sonata Connect HMAC tokens and optional Discord tokens are encrypted at rest with `AndroidKeyStore` AES-256-GCM (`AndroidKeyStoreSecretCipher`).
- Provider credentials are sent **solely** over HTTPS to their respective streaming provider (`music.youtube.com`, `tidal.com`, `qobuz.com`, `deezer.com`, or `open.spotify.com`).

## 3. Direct Third-Party & Local Network Requests

Depending on the providers and optional features you enable, Sonata sends direct HTTPS requests from your device to:

- **Music Catalog, Streaming, Library & History Sync:**
  - **YouTube Music (`music.youtube.com`, Google Video CDNs):** Search, Home/Explore/Radio feeds, Library playlists (create/edit/delete/custom covers), likes, stream resolution (`TVHTML5` / `WEB_REMIX`), and `report_playback` watchtime reporting when signed in to YouTube Music.
  - **Deezer (`deezer.com`, `api.deezer.com`, Deezer media CDNs):** Native Hi-Res FLAC (up to 24-bit/192 kHz) and lossless streaming, liked songs, saved albums, followed artists, playlists (create/edit/delete/custom covers), personalized Home/Flow recommendations, and `log.listen` history sync when signed in to Deezer.
  - **Tidal (`tidal.com`, `api.tidal.com`):** Lossless/Hi-Res streaming, liked songs, saved albums, followed artists, playlists (create/edit/delete), and Home/Explore feeds when signed in to Tidal.
  - **Qobuz (`qobuz.com`, `www.qobuz.com/api.json`):** Lossless/Hi-Res FLAC streaming, favorites (tracks, albums, artists), playlists (create/edit/delete), and catalog browsing when signed in to Qobuz.
  - **Spotify (`open.spotify.com`):** Public embed playlists (no login needed) or optional `sp_dc` library access.
  - **JioSaavn (`jiosaavn.com`, opt-in module, default OFF):** Only queried when enabled under *Settings → Sources & Modules* (and automatically included in downloads when enabled). Automatically disabled in Personal Only Mode.
- **Lyrics Providers:** `lrc.red`, BetterLyrics, LyricsPlus v2, Apple Music TTML catalogue proxy (`lyrics-api.binimum.org`), LRCLIB (`lrclib.net`), KuGou (`kugou.com`), NetEase (`music.163.com`), QQ Music (`c.y.qq.com`), YouTube Music native lyrics, and Genius (`genius.com`). Skipped completely in Personal Only Mode.
- **Artwork & Motion Covers (Canvas):** Sonata can send artist, song and album names to Apple’s iTunes Search service (`itunes.apple.com`) to look up artwork, including for music from other services. Artwork can load from Apple’s CDN (`mzstatic.com`) or the original provider. Motion artwork uses Apple Music HLS (`editorialVideo`), Tidal and community Canvas manifests. Personal Only Mode disables Apple catalog lookups on Android.
- **Optional Integrations & LAN Handoff:**
  - **Discord Rich Presence (opt-in):** Uses the official Sonata Discord Application ID (`1520387624861438002`) via local IPC sockets/pipes on Desktop or opt-in WebSocket Gateway on Android.
  - **Last.fm / ListenBrainz Scrobbling (opt-in):** Submits played track metadata only when you configure an account token/session.
  - **Sonata Connect (LAN only, opt-in):** Discovers and pairs devices on your local network (UDP `45389`, TCP `45390`) using a 6-digit PIN, explicit Approve/Reject confirmation, and HMAC-SHA1 signed requests with replay protection.
- **Release Checks:** GitHub Releases API (`api.github.com/repos/MehmetCanWT/sonata/releases`) when checking for Sonata app updates.
- **Anonymous Active User Counter (opt-out):** `sonata-stats.trwinner9.workers.dev/v1/heartbeat` (only when *Anonymous Active User Counter* is enabled in Settings; see Section 1).

Each third-party service is governed by its own privacy policy when your device connects to it.

## 4. On-Device Storage, Backups, Sharing & Redacted Logs

- **Linux / macOS / Windows Config & Cache:**
  - Configuration and TOML themes: `~/.config/sonata/` (`config.toml`, `themes/*.toml`).
  - Media, artwork, lyrics, and SQLite WAL metadata cache: `~/.cache/sonata/`, bounded by your configured cache limit.
  - Diagnostics logs: `~/.cache/sonata/sonata.log` (capped at 10 MiB, `0o600` permissions) with URLs, cookies, and `Authorization` / `SAPISID` / `sp_dc` / `arl` values scrubbed via `sonata_core::redaction`, plus `~/.cache/sonata/sonata-tui.log` (capped at 2 MiB).
  - Local integrations: `$XDG_RUNTIME_DIR/sonata/now_playing.json` and `lyrics.json` (removed on clean exit) and session D-Bus MPRIS2 (`org.mpris.MediaPlayer2.sonata`).
- **Android Local Storage, Offline Library, Updates & Share Cards:**
  - Preferences, offline downloads, and local playlists stay inside private app storage (unless you explicitly save a share card image to `Pictures/Sonata` or export downloaded audio via MediaStore). User-initiated app updates temporarily download into app-private `cacheDir/updates/`.
  - JSON settings backup/restore (`SonataPreferences`) excludes all authentication cookies, session tokens, and device identifiers.
  - Visual Share Sheet renders PNG cards locally on-device using Android Canvas and shares via scoped `androidx.core.content.FileProvider` URIs only when you tap **Share Link**, **Share Image**, or **Save Image**.

See also our [Terms of Service](TERMS.md).
