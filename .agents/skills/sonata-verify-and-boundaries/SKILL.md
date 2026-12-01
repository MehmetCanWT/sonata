---
name: sonata-verify-and-boundaries
description: Sonata pre-merge gate details — check_boundaries.sh rules, frontend and metadata checks, commit hygiene. Use when verifying Rust, desktop, or cross-crate changes before commit/merge. (Base gate commands are in AGENTS.md.)
---

# Sonata Verification

Base Rust gate, module-doc, redaction, `0o600`/`0o700`, blocking-I/O rules: see AGENTS.md. Iterate with `cargo check-tui|check-desktop|check-android`, `cargo test-android`.

## `./scripts/check_boundaries.sh` (run first) enforces
1. No `(std|tokio)::process::Command` in `sonata-core/src`.
2. No `cfg!(target_os = "android")` in `sonata-core/src/providers` (use `ResolverProfile`).
3. No `sonata-runtime` refs in `sonata-core` / `sonata-android`.
4. `cargo tree -p sonata-android -e normal`: no `image`, `dirs`, `toml v0.8`, `tracing-appender`.
5. No `block_on` in `sonata-android/src`.
6. `cargo metadata` DAG matches AGENTS.md boundaries.
7. Removed stays removed: `sonata-desktop/src/backend/ytm_extra.rs`, `JioSaavnSource.kt`, Kotlin `APPLE_AMP_BASE`, `TIDAL_SEARCH_URL`, `COMMUNITY_MANIFEST_URL`, `obtainAppleJwt`.

CI (`ci.yml`) additionally runs `cargo test --workspace --all-targets --locked` and `cargo audit`.

## Desktop frontend (before rebuilding `sonata-desktop`)
```sh
cd desktop-ui && npm run typecheck && npm run build && npm test
```

## Metadata & supply chain (`.desktop`, AppStream, Flatpak, `Cargo.lock` edits)
```sh
appstreamcli validate --no-net --pedantic packaging/flatpak/dev.sonata.Desktop.metainfo.xml
desktop-file-validate assets/sonata-desktop.desktop
! grep -q "0000000000000000" packaging/flatpak/dev.sonata.Desktop.yml
cargo audit
```

## Commit hygiene
Stage explicitly (`git add -u` or paths); never commit untracked local reports (`docs/security-audit-*.md`).
