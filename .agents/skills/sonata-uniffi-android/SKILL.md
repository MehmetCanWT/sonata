---
name: sonata-uniffi-android
description: Sonata UniFFI Rust↔Kotlin bridge, binding regeneration, arm64 native lib, R8/Compose rules, PlaybackOrchestrator invariants, Android tests. Use when editing crates/sonata-android, UniFFI bindings, SonataEngineGateway, or Android playback.
---

# Sonata UniFFI & Android

## Bridge (`crates/sonata-android/src/lib.rs`)
- `uniffi` features `["cli", "tokio"]`, `cdylib` + `rlib`. I/O methods: `#[uniffi::export(async_runtime = "tokio")]`. No `block_on`; sync disk/SQLite via `spawn_blocking`.
- Storage roots: `CorePaths::for_app_roots(config_dir, cache_dir)`.
- `SonataEngineGateway.kt`: `runSuspendCatching` rethrows `CancellationException` (cancels UniFFI future).

## Regenerate bindings (keep `--no-format`; CI diffs)
```sh
cargo build --locked -p sonata-android --lib
cargo run --locked -p sonata-android --bin uniffi-bindgen -- generate --no-format \
  --library target/debug/libsonata_android.so --language kotlin --out-dir android/app/src/main/java
# drift check: --out-dir /tmp/uniffi-check, then
# diff -u android/app/src/main/java/uniffi/sonata_android/sonata_android.kt /tmp/uniffi-check/uniffi/sonata_android/sonata_android.kt
```
Native lib (NDK `27.2.12479018`): `cargo ndk -t arm64-v8a -P 31 -o android/app/src/main/jniLibs build -p sonata-android --release --locked`

## Compose / R8 / network
- `compose_compiler_config.conf`: `uniffi.sonata_android.*`, `dev.sonata.android.data.*` stable.
- `proguard-rules.pro` keeps `com.sun.jna.**`, `uniffi.sonata_android.**`, smbj (`com.hierynomus.**`, `net.engio.mbassy.**`, `org.bouncycastle.crypto.**`). Don't re-add `kotlinx.coroutines` or `WebViewJsCipherSolver`/`@JavascriptInterface` rules.
- `network_security_config.xml` is sole source (no manifest `usesCleartextTraffic`): public domains `cleartextTrafficPermitted="false"`, LAN IPs allowed.

## `PlaybackOrchestrator.kt` contracts
1. `PlaybackGenerationCounter`: one generation for play/resolve/recovery/upgrade/lyrics/canvas/prefetch; stale results rejected via `PlaybackEligibility.canAcceptGenerationResult`.
2. `RecoveryBudget`: `DEFAULT_MAX_ATTEMPTS = 2`, keyed by generation.
3. `RateLimitPolicy`: typed `SonataAndroidException.RateLimited(retryAfterSecs)`, never message matching.
4. `EndedStateTransitionGuard`: `STATE_ENDED` → report `BUFFERING` only while next-track transition pending; clear on `READY`, `IDLE`, pause, stop, end-of-queue.
5. `performAtomicStreamSwap`: check `isStillCurrent()`, snapshot position + play intent, `replaceMediaItem` → `prepare()` → `play()/pause()`, `onCommitted` only on success.

## Other invariants
- `DiscordLoginScreen.kt` WebView in Compose `Dialog`: never `LAYER_TYPE_HARDWARE`; `MATCH_PARENT`, bg `#0A0B10`, `domStorageEnabled` + `databaseEnabled = true`; allow `about:`/`blob:`/`data:` subframes; loading + localized error/SSL retry.
- `runTest` + real `Dispatchers.IO`/`ServerSocket`: `delay` is virtual — poll with wall-clock deadline + `Thread.sleep(10)`.
- Connect: approved hosts = trusted devices, no auto-connect on discovery; route controls to remote only while selected until Disconnect; localized "Playing on <Device>" on Now Playing + mini player.

## Verify (JDK 21 `JAVA_HOME`)
```sh
cargo check-android && cargo test-android
cd android && ./gradlew testDebugUnitTest --console=plain
./gradlew connectedDebugAndroidTest --console=plain   # emulator ONLY (never on user physical phone; debug uninstalls release & wipes session)
```
Physical device update & verify (in-place signed release — preserves account/data):
```sh
(cd android && ./gradlew :app:assembleRelease --console=plain) && adb -s <serial> install -r -d android/app/build/outputs/apk/release/app-release.apk
adb -s <serial> shell am start -W -n dev.sonata.android/.MainActivity
```
