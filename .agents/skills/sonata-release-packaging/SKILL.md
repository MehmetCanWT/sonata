---
name: sonata-release-packaging
description: Sonata version bumps, release.yml behavior, Linux package desktop-ID parity, signed Android APK, offline Flathub build. Use when bumping versions, debugging GitHub Actions releases, or preparing Linux/Android/Flathub packages.
---

# Sonata Release & Packaging

## Version bump `X.Y.Z` (all 8 together)
`Cargo.toml` `[workspace.package]` · `PKGBUILD` · `PKGBUILD.desktop` · `flake.nix` (`sonata` + `sonata-desktop`) · `packaging/flatpak/dev.sonata.Desktop.metainfo.xml` `<release>` · `CHANGELOG.md` (`[Unreleased]` → `## [X.Y.Z] - YYYY-MM-DD`) · `crates/sonata-desktop/tauri.conf.json` · `desktop-ui/package.json`.
Android: `android/app/build.gradle.kts` fallback `appVersionName` + `appVersionCode = MAJOR*10000 + MINOR*100 + PATCH`.

## `release.yml`
- Triggers: push to `main`, `workflow_dispatch`. `DV` from `Cargo.toml`, `AV`/`AV_CODE` from `build.gradle.kts`.
- Skip guard: rebuilds only if release `v${DV}` lacks `Sonata-v${DV}-x86_64.AppImage` / `-windows-x64.exe` / `-macos-arm64.dmg`, or `v${AV}` lacks `Sonata-v${AV}-arm64.apk`. Bump before pushing.
- Re-release same version: `gh release delete vX.Y.Z --yes --cleanup-tag` before push; changelog entries under `## [X.Y.Z]` (publish `awk` extracts until next `## [`, else `--generate-notes`).
- `publish` uploads 11 artifacts (`.AppImage`, `.zsync`, `.deb`, `.rpm`, `.tar.gz`, `-windows-x64.exe`, `-windows-x64-setup.exe`, `-windows-x64.msi`, `-macos-arm64.dmg`, `-macos-arm64.app.tar.gz`, `-arm64.apk`) + `SHA256SUMS.txt`.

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

## Signed Android APK
```sh
cargo ndk -t arm64-v8a -P 31 -o android/app/src/main/jniLibs build -p sonata-android --release --locked
cd android && ./gradlew :app:assembleRelease -PsonataVersion="${AV}" -PsonataVersionCode="${AV_CODE}" --console=plain
# → android/app/build/outputs/apk/release/app-release.apk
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
