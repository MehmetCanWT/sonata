# Contributing to Sonata

Thank you for your interest in contributing to **Sonata**!

## Project Expectations

- **Primary language**: All code, comments, module headers, documentation, UI strings, and logs must be written in **English**.
- **Workspace boundaries**:
  - Shared portable engine logic belongs in `crates/sonata-core` (no UI dependencies, no subprocesses, no Linux-only crates).
  - Shared Desktop/TUI runtime adapters (`mpv`, `yt-dlp`, `ffmpeg`, CLI JS cipher, browser cookies, platform config, `i18n`, telemetry) belong in `crates/sonata-runtime`.
  - Terminal client lives in `crates/sonata-tui` (`sonata`).
  - The cross-platform Tauri v2 desktop host lives in `crates/sonata-desktop` (`sonata-desktop`), with its React frontend in `desktop-ui/`.
  - UniFFI Android bridge lives in `crates/sonata-android`, and the Kotlin/Jetpack Compose client lives in `android/`.
- **Module headers**: Every Rust source file (`*.rs`) must begin with a `//!` overview and numbered component breakdown (see [codebase-analysis.md](codebase-analysis.md)).
- **Theme & localization parity**: Keep Android **`Basic`** (default), **`Crimson Reliquary`**, and **`Material 3`** structurally distinct across `System`, `Light`, and true-black `Dark` modes. Keep `en`/`tr`/`ru` strings synchronized across `desktop-ui/src/i18n/`, `crates/sonata-runtime/src/i18n/`, and `android/app/src/main/java/dev/sonata/android/ui/i18n/SonataStrings.kt`.
- **Security**: Create cookie/auth files with `0o600` permissions, private cache/runtime directories with `0o700`, keep secrets out of settings backups, and scrub URLs/tokens through `sonata_core::redaction` before logging.

## Development Setup

### Rust Workspace (Desktop, TUI & Core)

Install the Rust stable toolchain (`rustfmt` and `clippy` components), `mpv`, `yt-dlp`, `ffmpeg`, Node.js, and a C compiler. Desktop platform packages differ by operating system. Linux development additionally needs the Tauri/WebKit, graphics, audio, and D-Bus libraries used by the selected distribution; macOS and Windows builds require their standard Tauri v2 prerequisites.

```sh
git clone https://github.com/MehmetCanWT/sonata.git
cd sonata

# Fast single-client checks (.cargo/config.toml aliases)
cargo check-tui
cargo check-desktop
cargo check-android
cargo test-android
```

### Android Client (`android/`)

Building and testing the Android app locally requires **JDK 21**, **Android SDK 35**, **NDK `27.2.12479018`**, `aarch64-linux-android` Rust target, and `cargo-ndk`:

```sh
rustup target add aarch64-linux-android
cargo ndk -t arm64-v8a -P 31 -o android/app/src/main/jniLibs build -p sonata-android --release --locked

cd android
./gradlew testFossDebugUnitTest testGmsDebugUnitTest --console=plain
./gradlew :app:assembleFossDebug :app:assembleGmsDebug --console=plain
```

> [!NOTE]
> If you change `#[uniffi::export]` APIs or records in `crates/sonata-android/src/lib.rs`, regenerate Kotlin bindings from an unstripped debug cdylib (`cargo build --locked -p sonata-android --lib`) into `android/app/src/main/java/uniffi/sonata_android/sonata_android.kt` before building Android.

### Android Performance Profiles (`android/baselineprofile/`)

Compile Baseline Profile and Macrobenchmark sources for both distribution flavors without installing an APK:

```sh
cd android
./gradlew :baselineprofile:compileFossNonMinifiedReleaseKotlin :baselineprofile:compileFossBenchmarkReleaseKotlin :baselineprofile:compileGmsNonMinifiedReleaseKotlin :baselineprofile:compileGmsBenchmarkReleaseKotlin --console=plain
```

Generate the FOSS release profile only on the configured Pixel 6 API 35 managed emulator:

```sh
cd android
./gradlew :app:generateFossReleaseBaselineProfile --console=plain
```

Never run the Baseline Profile or Macrobenchmark instrumentation tasks on a user's physical device. The managed-device configuration uses an isolated AOSP ATD emulator and does not preserve app data.

## Verification Before Opening a Pull Request

All pull requests must pass boundary checks, formatting, workspace checks, Clippy with zero warnings, all unit tests (Rust + Android JVM when touching `android/` or `crates/sonata-android`), and UniFFI binding drift verification:

```sh
./scripts/check_boundaries.sh
cargo fmt --all -- --check
cargo check --workspace --all-targets --message-format=short
cargo clippy --workspace --all-targets --all-features --locked -- -D warnings
cargo test --offline -p sonata-core -p sonata-runtime -p sonata-desktop -p sonata-tui -p sonata-android
cargo build --locked -p sonata-android --lib && cargo run --locked -p sonata-android --features bindgen-cli --bin uniffi-bindgen -- generate --no-format --library target/debug/libsonata_android.so --language kotlin --out-dir /tmp/uniffi-check && diff -u android/app/src/main/java/uniffi/sonata_android/sonata_android.kt /tmp/uniffi-check/uniffi/sonata_android/sonata_android.kt
cd android && ./gradlew testFossDebugUnitTest testGmsDebugUnitTest --console=plain
./gradlew :baselineprofile:compileFossNonMinifiedReleaseKotlin :baselineprofile:compileFossBenchmarkReleaseKotlin :baselineprofile:compileGmsNonMinifiedReleaseKotlin :baselineprofile:compileGmsBenchmarkReleaseKotlin --console=plain
```

## Commit & Pull Request Guidelines

- Follow **Conventional Commits**:
  - `feat(core): ...`, `fix(android): ...`, `perf(desktop): ...`, `docs: ...`, `refactor: ...`, `test: ...`
- Update [CHANGELOG.md](CHANGELOG.md) under `## [Unreleased]` for user-visible changes.
- Add unit tests in the relevant crate (`#[cfg(test)]`) or `android/app/src/test/java/dev/sonata/android/` for bug fixes, parsers, theme tokens, and state helpers.
- Keep pull requests focused on a single concern so they remain easy to review.
