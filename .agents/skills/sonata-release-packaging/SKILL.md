---
name: sonata-release-packaging
description: Sonata version bumps, release.yml behavior, Linux package desktop-ID parity, signed Android APK, offline Flathub build. Use when bumping versions, debugging GitHub Actions releases, or preparing Linux/Android/Flathub packages.
---

# Sonata Release & Packaging

## Version bump `X.Y.Z` (all manifests together)
Handled automatically in pure bash/`awk`/`sed`/`jq` inside `.github/workflows/release.yml` (`check` job) on `workflow_dispatch` (`hotfix`/`minor`/`major`), or manually across:
`Cargo.toml` (`[workspace.package]`) · `Cargo.lock` (5 workspace crates) · `PKGBUILD` · `PKGBUILD.desktop` · `flake.nix` (`sonata` + `sonata-desktop`) · `packaging/flatpak/dev.sonata.Desktop.metainfo.xml` (`<release>`) · `CHANGELOG.md` (`[Unreleased]` → `## [X.Y.Z] - YYYY-MM-DD`) · `crates/sonata-desktop/tauri.conf.json` · `desktop-ui/package{,-lock}.json` · `website/package{,-lock}.json` · `android/app/build.gradle.kts` (`appVersionName` + `appVersionCode = MAJOR*10000 + MINOR*100 + PATCH`).

## `release.yml`
- Pure workflow (bash + `awk` + `sed` + `jq` + `sha256sum` + `gh`); Python is used only when `rebuild_onnx=true` (or no published ONNX models exist) via `scripts/export_automix_models.py`.
- Triggers: push to `main` (auto skip-guard mode), `workflow_dispatch` (`release_type`: `hotfix` | `auto` | `minor` | `major` | `rebuild`, `target`: `all` | `android` | `desktop`, `summary`, `rebuild_onnx`).
- One-click Hotfix / SemVer bump: on `workflow_dispatch` (`hotfix`/`minor`/`major`), `check` (the only non-`publish` job with `contents: write`) bumps all manifests, commits with `[skip ci]`, pushes to `main`, and passes `release_sha` to all build jobs so `update_available` triggers cleanly for users without deleting tags.
- `target` routing: `all` -> `v${VER}` (`Sonata v${VER}`); `android` -> `android-v${AV}` (`Sonata Android v${AV}`); `desktop` -> `desktop-v${DV}` (`Sonata Desktop v${DV}`); `hotfix` appends ` (Hotfix)` to title.
- Release notes: generated in pure `bash` + `awk` inside `publish` with top banner `![Sonata](https://raw.githubusercontent.com/MehmetCanWT/sonata/main/assets/sonata-banner.png)`, optional `## Hotfix` summary, concise top-level changelog bullets (falling back to filtered `git log`), unified download note, collapsible `<details>` full technical changelog when trimmed, and GitHub compare link.
- Automix ONNX models: `automix` job includes `beat_this_final0_q8.onnx`, `vocals_umxhq_int8.onnx`, and `automix-models-manifest.json` (`jq`-generated for the unified release tag) by reusing `latest`/`automix-models-v1` (or exporting from PyTorch when `rebuild_onnx=true`). `sonata-core` checks `releases/latest/download/automix-models-manifest.json` first and falls back to `automix-models-v1`.
- `publish` uploads desktop installers (`.AppImage`, `.zsync`, `.deb`, `.rpm`, `.tar.gz`, `-windows-x64.exe`, `-windows-x64-setup.exe`, `-windows-x64.msi`, `-macos-arm64.dmg`, `-macos-arm64.app.tar.gz`, `sonata-v*-macos-arm64.tar.gz`), dual Android+Wear OS APKs (`-GMS-arm64.apk` and `-FOSS-arm64.apk`), Automix ONNX models + manifest, and `SHA256SUMS.txt`.

## CI hygiene
- Root `permissions: contents: read` (write only `publish`). All `uses:` pinned to 40-char SHA. `appimagetool` pinned tag + `APPIMAGETOOL_SHA256` (never `continuous`).
- `pages.yml`: `permissions: {}`; `build` `contents: read`, `deploy` `pages: write` + `id-token: write`; `upload-pages-artifact` ≥ v5.0.0, `deploy-pages` ≥ v5.0.1, `setup-node` ≥ v7.1.0.
- Install `appstream`; `appstreamcli validate --no-net --pedantic`; `appimagetool --no-appstream`.
- `macos-latest` only. Ubuntu: `apt-get` `libglib2.0-dev` + WebKitGTK deps (no `cache-apt-pkgs-action`).
- NDK jobs: export `ANDROID_NDK_HOME` + `ANDROID_NDK_ROOT`; no root-owned absolute paths in `actions/cache`.
- Before push: audit Windows/macOS `#[cfg]` paths; after push: read logs incl. warnings.

## Linux desktop-ID / icon parity
| Target | Desktop file | Icon |
|---|---|---|
| deb, rpm, `PKGBUILD.desktop`, `flake.nix` | `assets/sonata-desktop.desktop` | `sonata-desktop` (`assets/sonata-desktop.svg`) |
| Flatpak `dev.sonata.Desktop.yml` | `dev.sonata.Desktop.desktop` | `sed` → `dev.sonata.Desktop` (`sonata-icon.png`, `sonata-desktop.svg`) |
| AppImage (`release.yml`) | inline `dev.sonata.Sonata.desktop` + `.appdata.xml` | `sonata` (256px `rsvg-convert` of `sonata-logo.svg`) |

## Signed Android APKs
```sh
cargo ndk -t arm64-v8a -P 31 -o android/app/src/main/jniLibs build -p sonata-android --release --locked
cd android && ./gradlew :app:assembleGmsRelease :app:assembleFossRelease -PsonataVersion="${AV}" -PsonataVersionCode="${AV_CODE}" --no-daemon --console=plain
# → android/app/build/outputs/apk/gms/release/app-gms-release.apk (Sonata-v${AV}-GMS-arm64.apk)
# → android/app/build/outputs/apk/foss/release/app-foss-release.apk (Sonata-v${AV}-FOSS-arm64.apk)
```
Signing: `ANDROID_KEYSTORE_PATH`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD` (or `~/.config/sonata/keystore.properties`; CI `ANDROID_KEYSTORE_BASE64`). Missing signing fails fast; `-PallowUnsignedRelease=true` only for local tests.

## Flathub (`org.gnome.Platform//47`, rust-stable + node22 extensions)
```sh
./scripts/generate-flatpak-cargo-sources.sh packaging/flatpak/cargo-sources.json  # needs flatpak-cargo-generator.py
appstreamcli validate --no-net --pedantic packaging/flatpak/dev.sonata.Desktop.metainfo.xml
desktop-file-validate assets/sonata-desktop.desktop
! grep -q "0000000000000000" packaging/flatpak/dev.sonata.Desktop.yml
flatpak-builder --force-clean --sandbox --user --install-deps-from=flathub --repo=repo builddir packaging/flatpak/dev.sonata.Desktop.yml
flatpak run --command=flatpak-builder-lint org.flatpak.Builder manifest packaging/flatpak/dev.sonata.Desktop.yml
flatpak run --command=flatpak-builder-lint org.flatpak.Builder repo repo
```
Flathub PR: replace `type: dir` (`path: ../..`) with tagged tarball/commit + `sha256`, add `- cargo-sources.json`.
