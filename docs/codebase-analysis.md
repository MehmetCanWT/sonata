# Sonata Codebase Guide

This document is a durable map of Sonata's ownership boundaries and high-change areas. It intentionally avoids line counts, test totals, and completed phase histories because those values become stale quickly. Use current source, manifests, workflows, and `AGENTS.md` when exact status matters.

## 1. Workspace Ownership

Sonata is a five-crate Cargo workspace plus a native Android application and a webview frontend.

| Component | Ownership |
|---|---|
| [`crates/sonata-core`](../crates/sonata-core) | Portable business logic: paths, authentication, providers, lyrics, metadata and media discovery, cache, playback coordination, playlists, scrobbling, statistics, Sonata Connect protocol types, redaction, and update models. It owns no UI, subprocess, or platform runtime integration. |
| [`crates/sonata-runtime`](../crates/sonata-runtime) | Shared Desktop/TUI adapters: `mpv` playback, stream resolution, browser cookie extraction, configuration, downloads, telemetry, i18n, Discord, Sonata Connect hosting, image processing, and motion decoding. Platform-specific behavior stays behind this layer. |
| [`crates/sonata-tui`](../crates/sonata-tui) | Ratatui terminal shell. `app/` adapts shared runtime state; `ui/` renders terminal views and input behavior. TUI-only artwork, lyrics presentation, and modal state remain local. |
| [`crates/sonata-desktop`](../crates/sonata-desktop) | Tauri v2 host, backend commands, desktop settings, tray, and operating-system media controls. It exposes typed IPC to [`desktop-ui`](../desktop-ui). |
| [`desktop-ui`](../desktop-ui) | React and TypeScript webview frontend. It owns presentation state, typed command clients, and `en`/`tr`/`ru` UI catalogs, not provider or playback business logic. |
| [`crates/sonata-android`](../crates/sonata-android) | Cancellable async UniFFI bridge over `sonata-core`. It converts portable Rust types into Kotlin-facing records and must never depend on `sonata-runtime`. |
| [`android`](../android) | Native Jetpack Compose and Media3 client. ViewModel controllers own Android state orchestration; `PlaybackOrchestrator` owns generation-isolated playback; data modules own platform storage, local media, downloads, Canvas, and preferences. |
| [`android/baselineprofile`](../android/baselineprofile) | Release-only Baseline Profile generator and Macrobenchmark suite. It measures startup, Home scrolling, and Search navigation on an isolated API 35 managed emulator. |

## 2. Dependency Direction

The allowed direction is:

```text
sonata-tui ---------> sonata-runtime -----> sonata-core
sonata-desktop -----> sonata-runtime -----> sonata-core
sonata-android ----------------------------> sonata-core
android app --------> sonata-android through generated UniFFI bindings
desktop-ui ---------> sonata-desktop through typed Tauri IPC
```

Forbidden dependencies and platform leaks are enforced by [`scripts/check_boundaries.sh`](../scripts/check_boundaries.sh). The authoritative rules remain in [`AGENTS.md`](../AGENTS.md).

## 3. Critical Invariants

### Portable core

- `sonata-core` has no UI dependencies, subprocess launches, Linux-only crates, UniFFI dependency, or provider branches based on Android target detection.
- Workspace dependencies are declared in the root [`Cargo.toml`](../Cargo.toml) and consumed with `.workspace = true`.
- Every Rust source module starts with a structured `//!` overview and numbered responsibility list.

### Concurrency and playback

- Async and UI threads must not perform unbounded blocking process, file, or SQLite work.
- Playback side effects remain generation-isolated. Cancellation must not allow stale work to replace a newer stream or queue.
- Desktop and TUI share `sonata_runtime::player::PlaybackSession`; clients should not recreate its recovery, upgrade, or precache policies.
- Android keeps queue execution authority in `PlaybackOrchestrator`; ViewModel controllers project and coordinate UI state without creating a second queue.

### Security

- Create credential files with `0o600` and private directories with `0o700` on Unix.
- Redact URLs, cookies, authorization headers, and tokens before logging or surfacing errors.
- Credentialed self-hosted profiles require HTTPS unless explicit LAN HTTP opt-in passes post-DNS private-address validation.
- Authenticated or HTTP artwork is proxied through the private backend cache. Desktop CSP must not allow generic `http:` artwork.

### Cross-client behavior

- Shared provider, lyrics, playback, telemetry, and protocol behavior belongs in core or runtime layers, not duplicated client code.
- User-visible text uses typed `en`/`tr`/`ru` catalogs across Desktop, Runtime/TUI, and Android.
- The official Discord Application ID is fixed at `1520387624861438002`.
- External runtime JSON is serialized from typed structures.

## 4. High-Change Surfaces

These areas deserve small, ownership-preserving changes and focused tests:

- [`crates/sonata-android/src/lib.rs`](../crates/sonata-android/src/lib.rs): UniFFI records, conversions, and exported engine operations share one large bridge surface. Preserve generated binding parity.
- [`crates/sonata-core/src/providers/ytmusic/mod.rs`](../crates/sonata-core/src/providers/ytmusic/mod.rs): session, request, mutation, history, telemetry, and recommendation operations share one client authority.
- [`android/app/src/main/java/dev/sonata/android/viewmodel/PlaybackQueueController.kt`](../android/app/src/main/java/dev/sonata/android/viewmodel/PlaybackQueueController.kt): queue, stream upgrade, lyrics, Canvas, crossfade, and Automix orchestration.
- [`android/app/src/main/java/dev/sonata/android/viewmodel/LibraryAndPlaylistsController.kt`](../android/app/src/main/java/dev/sonata/android/viewmodel/LibraryAndPlaylistsController.kt): history, likes, playlists, collection navigation, and artist loading.
- [`crates/sonata-tui/src/app/playback.rs`](../crates/sonata-tui/src/app/playback.rs) and [`library.rs`](../crates/sonata-tui/src/app/library.rs): terminal adapters for several independent domains while retaining one `App` state owner.
- [`android/app/src/main/java/dev/sonata/android/ui/i18n/SonataStrings.kt`](../android/app/src/main/java/dev/sonata/android/ui/i18n/SonataStrings.kt): three language catalogs and their typed access surface.

Large files are not defects by themselves. Extract only coherent private modules. Preserve public APIs, state ownership, cancellation, generation checks, and tests. Do not introduce one-implementation interfaces or duplicate mutable state to reduce file size.

## 5. Verification Sources

Run the gates in [`AGENTS.md`](../AGENTS.md) for the changed scope. The baseline Rust gate is:

```sh
./scripts/check_boundaries.sh
cargo fmt --all -- --check
cargo check --workspace --all-targets --message-format=short
cargo clippy --workspace --all-targets --all-features --locked -- -D warnings
cargo test --offline -p sonata-core -p sonata-runtime -p sonata-desktop -p sonata-tui -p sonata-android
```

Android JVM changes require JDK 21:

```sh
cd android
./gradlew testFossDebugUnitTest testGmsDebugUnitTest --console=plain
```

Baseline Profile and Macrobenchmark changes require device-free source compilation for both flavors:

```sh
cd android
./gradlew :baselineprofile:compileFossNonMinifiedReleaseKotlin :baselineprofile:compileFossBenchmarkReleaseKotlin :baselineprofile:compileGmsNonMinifiedReleaseKotlin :baselineprofile:compileGmsBenchmarkReleaseKotlin --console=plain
```

Desktop frontend changes require:

```sh
cd desktop-ui
npm run typecheck
npm run build
npm test
```

CI definitions in [`.github/workflows/ci.yml`](../.github/workflows/ci.yml) are the current automation source. A successful Rust check does not prove Android, Desktop runtime, packaging, emulator, or physical-device behavior.

## 6. Maintenance Rules

Update this guide only when ownership, dependency direction, critical invariants, primary entry points, or verification commands change. Do not add volatile line counts, test counts, temporary audit results, or speculative roadmaps.

Record user-facing product changes under `## [Unreleased]` in [`docs/CHANGELOG.md`](CHANGELOG.md). Record architecture decisions in [`docs/adr/`](adr/) and integration contracts in [`docs/integrations.md`](integrations.md).
