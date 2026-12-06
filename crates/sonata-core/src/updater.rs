//! GitHub Releases update checker for Sonata desktop, TUI, and Android clients.
//!
//! 1. **Per-Platform Filtering**: `UpdateTarget` scopes checks to matching release streams
//!    (`v*` unified releases, `android-v*` Android-only, `desktop-v*` Desktop/TUI-only, `tui-v*`).
//! 2. **Semver Comparison**: Parses plain, `v`-prefixed, and platform-prefixed `major.minor.patch` tags cleanly.
//! 3. **GitHub API Client**: `check_for_updates_for` queries recent GitHub Releases with a 6s timeout and `404` fallback.

use anyhow::Result;
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::time::Duration;

pub const CURRENT_VERSION: &str = env!("CARGO_PKG_VERSION");
pub const GITHUB_RELEASES_LIST_API: &str =
    "https://api.github.com/repos/MehmetCanWT/sonata/releases?per_page=20";
pub const GITHUB_RELEASES_PAGE: &str = "https://github.com/MehmetCanWT/sonata/releases";

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum UpdateTarget {
    All,
    Android,
    Desktop,
    Tui,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct UpdateCheckResult {
    pub current_version: String,
    pub latest_version: String,
    pub update_available: bool,
    pub release_url: String,
    pub apk_download_url: Option<String>,
    pub appimage_download_url: Option<String>,
    pub release_notes: String,
}

/// Checks GitHub Releases for a newer unified release of Sonata.
pub async fn check_for_updates(http: &reqwest::Client) -> Result<UpdateCheckResult> {
    check_for_updates_for(http, UpdateTarget::All, CURRENT_VERSION).await
}

/// Checks GitHub Releases for the newest release applicable to `target`.
pub async fn check_for_updates_for(
    http: &reqwest::Client,
    target: UpdateTarget,
    current_version: &str,
) -> Result<UpdateCheckResult> {
    let effective_current = if current_version.trim().is_empty() {
        CURRENT_VERSION
    } else {
        current_version.trim()
    };
    let user_agent = format!("sonata/{effective_current}");
    let response = http
        .get(GITHUB_RELEASES_LIST_API)
        .header("User-Agent", user_agent)
        .header("Accept", "application/vnd.github+json")
        .timeout(Duration::from_secs(6))
        .send()
        .await?;

    if response.status() == reqwest::StatusCode::NOT_FOUND {
        return Ok(up_to_date_result(effective_current));
    }

    let response = response.error_for_status()?;
    let bytes =
        crate::providers::read_response_bytes_limited(response, 2 * 1024 * 1024, "updater").await?;
    let payload: Value = serde_json::from_slice(&bytes)?;
    Ok(parse_releases_for_target(
        &payload,
        target,
        effective_current,
    ))
}

fn up_to_date_result(current_version: &str) -> UpdateCheckResult {
    UpdateCheckResult {
        current_version: current_version.to_string(),
        latest_version: current_version.to_string(),
        update_available: false,
        release_url: GITHUB_RELEASES_PAGE.to_string(),
        apk_download_url: None,
        appimage_download_url: None,
        release_notes: String::new(),
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum TagScope {
    Unified,
    AndroidOnly,
    DesktopAndTui,
    TuiOnly,
}

fn classify_tag(raw_tag: &str) -> Option<(TagScope, &str)> {
    let trimmed = raw_tag.trim();
    if let Some(rest) = trimmed
        .strip_prefix("android-v")
        .or_else(|| trimmed.strip_prefix("android-V"))
    {
        return Some((TagScope::AndroidOnly, rest.trim()));
    }
    if let Some(rest) = trimmed
        .strip_prefix("desktop-v")
        .or_else(|| trimmed.strip_prefix("desktop-V"))
    {
        return Some((TagScope::DesktopAndTui, rest.trim()));
    }
    if let Some(rest) = trimmed
        .strip_prefix("tui-v")
        .or_else(|| trimmed.strip_prefix("tui-V"))
    {
        return Some((TagScope::TuiOnly, rest.trim()));
    }
    let rest = trimmed
        .strip_prefix('v')
        .or_else(|| trimmed.strip_prefix('V'))
        .unwrap_or(trimmed)
        .trim();
    (!rest.is_empty()).then_some((TagScope::Unified, rest))
}

fn scope_matches_target(
    scope: TagScope,
    target: UpdateTarget,
    has_apk: bool,
    has_appimage: bool,
) -> bool {
    match (target, scope) {
        (UpdateTarget::All, _) => true,
        (UpdateTarget::Android, TagScope::AndroidOnly) => true,
        (UpdateTarget::Android, TagScope::Unified) => has_apk,
        (UpdateTarget::Android, TagScope::DesktopAndTui | TagScope::TuiOnly) => false,
        (UpdateTarget::Desktop, TagScope::DesktopAndTui) => true,
        (UpdateTarget::Desktop, TagScope::Unified) => has_appimage,
        (UpdateTarget::Desktop, TagScope::AndroidOnly | TagScope::TuiOnly) => false,
        (UpdateTarget::Tui, TagScope::TuiOnly | TagScope::DesktopAndTui) => true,
        (UpdateTarget::Tui, TagScope::Unified) => has_appimage,
        (UpdateTarget::Tui, TagScope::AndroidOnly) => false,
    }
}

fn parse_releases_for_target(
    payload: &Value,
    target: UpdateTarget,
    current_version: &str,
) -> UpdateCheckResult {
    let releases: Vec<&Value> = match payload.as_array() {
        Some(arr) => arr.iter().collect(),
        None if payload.is_object() => vec![payload],
        None => return up_to_date_result(current_version),
    };

    let mut best: Option<(ParsedSemver, UpdateCheckResult)> = None;
    for release in releases {
        if release
            .get("draft")
            .and_then(Value::as_bool)
            .unwrap_or(false)
            || release
                .get("prerelease")
                .and_then(Value::as_bool)
                .unwrap_or(false)
        {
            continue;
        }
        let Some(raw_tag) = release.get("tag_name").and_then(Value::as_str) else {
            continue;
        };
        let Some((scope, ver_str)) = classify_tag(raw_tag) else {
            continue;
        };
        let Some(parsed_semver) = parse_semver(ver_str) else {
            continue;
        };
        let candidate = parse_release_json(release, ver_str, current_version);
        if !scope_matches_target(
            scope,
            target,
            candidate.apk_download_url.is_some(),
            candidate.appimage_download_url.is_some(),
        ) {
            continue;
        }
        let replace = match &best {
            Some((best_ver, _)) => parsed_semver > *best_ver,
            None => true,
        };
        if replace {
            best = Some((parsed_semver, candidate));
        }
    }

    best.map(|(_, result)| result)
        .unwrap_or_else(|| up_to_date_result(current_version))
}

fn is_trusted_release_url(raw: &str) -> bool {
    let Ok(url) = reqwest::Url::parse(raw.trim()) else {
        return false;
    };
    if url.scheme() != "https" || !url.username().is_empty() || url.password().is_some() {
        return false;
    }
    let Some(host) = url.host_str() else {
        return false;
    };
    if !host.eq_ignore_ascii_case("github.com") {
        return false;
    }
    let path = url.path().to_ascii_lowercase();
    path == "/mehmetcanwt/sonata" || path.starts_with("/mehmetcanwt/sonata/")
}

fn is_trusted_asset_url(raw: &str) -> bool {
    let Ok(url) = reqwest::Url::parse(raw.trim()) else {
        return false;
    };
    if url.scheme() != "https" || !url.username().is_empty() || url.password().is_some() {
        return false;
    }
    let Some(host) = url.host_str() else {
        return false;
    };
    if host.eq_ignore_ascii_case("github.com") {
        let path = url.path().to_ascii_lowercase();
        return path.starts_with("/mehmetcanwt/sonata/");
    }
    host.eq_ignore_ascii_case("objects.githubusercontent.com")
        || host.eq_ignore_ascii_case("release-assets.githubusercontent.com")
}

fn parse_release_json(
    payload: &Value,
    normalized_version: &str,
    current_version: &str,
) -> UpdateCheckResult {
    let latest_version = if normalized_version.is_empty() {
        current_version.to_string()
    } else {
        normalized_version.to_string()
    };

    let release_url = payload
        .get("html_url")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|url| !url.is_empty() && is_trusted_release_url(url))
        .unwrap_or(GITHUB_RELEASES_PAGE)
        .to_string();

    let release_notes = payload
        .get("body")
        .and_then(Value::as_str)
        .unwrap_or("")
        .trim()
        .to_string();

    let mut gms_apk_url = None;
    let mut foss_apk_url = None;
    let mut fallback_apk_url = None;
    let mut appimage_download_url = None;
    if let Some(assets) = payload.get("assets").and_then(Value::as_array) {
        for asset in assets {
            let Some(url) = asset
                .get("browser_download_url")
                .and_then(Value::as_str)
                .map(str::trim)
                .filter(|url| !url.is_empty() && is_trusted_asset_url(url))
            else {
                continue;
            };
            let lower = url.to_ascii_lowercase();
            if lower.ends_with("-gms-arm64.apk") {
                if gms_apk_url.is_none() {
                    gms_apk_url = Some(url.to_string());
                }
            } else if lower.ends_with("-foss-arm64.apk") {
                if foss_apk_url.is_none() {
                    foss_apk_url = Some(url.to_string());
                }
            } else if lower.ends_with(".apk") {
                if fallback_apk_url.is_none() {
                    fallback_apk_url = Some(url.to_string());
                }
            } else if appimage_download_url.is_none() && lower.ends_with(".appimage") {
                appimage_download_url = Some(url.to_string());
            }
        }
    }
    let apk_download_url = gms_apk_url.or(foss_apk_url).or(fallback_apk_url);

    let update_available = is_newer_version(&latest_version, current_version);
    UpdateCheckResult {
        current_version: current_version.to_string(),
        latest_version,
        update_available,
        release_url,
        apk_download_url,
        appimage_download_url,
        release_notes,
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord)]
struct ParsedSemver {
    major: u64,
    minor: u64,
    patch: u64,
    is_stable: bool,
}

fn parse_semver(version: &str) -> Option<ParsedSemver> {
    let trimmed = version.trim();
    let without_platform = trimmed
        .strip_prefix("android-")
        .or_else(|| trimmed.strip_prefix("desktop-"))
        .or_else(|| trimmed.strip_prefix("tui-"))
        .unwrap_or(trimmed);
    let without_v = without_platform
        .strip_prefix('v')
        .or_else(|| without_platform.strip_prefix('V'))
        .unwrap_or(without_platform);
    let without_build = without_v.split('+').next()?;
    let (core, is_stable) = match without_build.split_once('-') {
        Some((core, _pre)) => (core, false),
        None => (without_build, true),
    };
    let mut parts = core.split('.');
    let major = parts.next()?.parse::<u64>().ok()?;
    let minor = parts.next().unwrap_or("0").parse::<u64>().ok()?;
    let patch = parts.next().unwrap_or("0").parse::<u64>().ok()?;
    if parts.next().is_some() {
        return None;
    }
    Some(ParsedSemver {
        major,
        minor,
        patch,
        is_stable,
    })
}

pub fn is_newer_version(latest: &str, current: &str) -> bool {
    match (parse_semver(latest), parse_semver(current)) {
        (Some(latest_ver), Some(current_ver)) => latest_ver > current_ver,
        _ => false,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn compares_semver_versions_and_prereleases() {
        assert!(is_newer_version("1.0.1", "1.0.0"));
        assert!(is_newer_version("android-v1.0.1", "1.0.0"));
        assert!(is_newer_version("desktop-v1.1.0", "1.0.0"));
        assert!(is_newer_version("v1.0.0-rc1", "0.1.0"));
        assert!(!is_newer_version("v1.0.0-rc1", "1.0.0"));
        assert!(is_newer_version("1.0.0", "v1.0.0-rc1"));
        assert!(!is_newer_version("1.0.0", "1.0.0"));
        assert!(!is_newer_version("v1.0.0", "1.0.0"));
        assert!(!is_newer_version("0.9.9", "1.0.0"));
        assert!(!is_newer_version("invalid", "1.0.0"));
    }

    #[test]
    fn filters_android_and_desktop_releases_independently() {
        let payload = json!([
            {
                "tag_name": "android-v1.0.1",
                "html_url": "https://github.com/MehmetCanWT/sonata/releases/tag/android-v1.0.1",
                "body": "Android performance release",
                "assets": [
                    {
                        "name": "Sonata-android-v1.0.1-arm64.apk",
                        "browser_download_url": "https://github.com/MehmetCanWT/sonata/releases/download/android-v1.0.1/Sonata-android-v1.0.1-arm64.apk"
                    }
                ]
            },
            {
                "tag_name": "v1.0.0",
                "html_url": "https://github.com/MehmetCanWT/sonata/releases/tag/v1.0.0",
                "body": "Unified 1.0.0 release",
                "assets": [
                    {
                        "name": "Sonata-v1.0.0-arm64.apk",
                        "browser_download_url": "https://github.com/MehmetCanWT/sonata/releases/download/v1.0.0/Sonata-v1.0.0-arm64.apk"
                    },
                    {
                        "name": "Sonata-v1.0.0-x86_64.AppImage",
                        "browser_download_url": "https://github.com/MehmetCanWT/sonata/releases/download/v1.0.0/Sonata-v1.0.0-x86_64.AppImage"
                    }
                ]
            }
        ]);

        // Android sees android-v1.0.1 as an update!
        let android = parse_releases_for_target(&payload, UpdateTarget::Android, "1.0.0");
        assert!(android.update_available);
        assert_eq!(android.latest_version, "1.0.1");
        assert_eq!(
            android.apk_download_url.as_deref(),
            Some("https://github.com/MehmetCanWT/sonata/releases/download/android-v1.0.1/Sonata-android-v1.0.1-arm64.apk")
        );

        // Desktop & TUI MUST NOT be notified for android-v1.0.1!
        let desktop = parse_releases_for_target(&payload, UpdateTarget::Desktop, "1.0.0");
        assert!(!desktop.update_available);
        assert_eq!(desktop.latest_version, "1.0.0");
        assert_eq!(
            desktop.appimage_download_url.as_deref(),
            Some("https://github.com/MehmetCanWT/sonata/releases/download/v1.0.0/Sonata-v1.0.0-x86_64.AppImage")
        );

        let tui = parse_releases_for_target(&payload, UpdateTarget::Tui, "1.0.0");
        assert!(!tui.update_available);
        assert_eq!(tui.latest_version, "1.0.0");
    }

    #[test]
    fn desktop_only_release_notifies_desktop_and_tui_but_not_android() {
        let payload = json!([
            {
                "tag_name": "desktop-v1.0.2",
                "html_url": "https://github.com/MehmetCanWT/sonata/releases/tag/desktop-v1.0.2",
                "body": "Desktop shader polish",
                "assets": [
                    {
                        "name": "Sonata-desktop-v1.0.2-x86_64.AppImage",
                        "browser_download_url": "https://github.com/MehmetCanWT/sonata/releases/download/desktop-v1.0.2/Sonata-desktop-v1.0.2-x86_64.AppImage"
                    }
                ]
            },
            {
                "tag_name": "v1.0.0",
                "html_url": "https://github.com/MehmetCanWT/sonata/releases/tag/v1.0.0",
                "body": "Unified 1.0.0",
                "assets": [
                    {
                        "name": "Sonata-v1.0.0-arm64.apk",
                        "browser_download_url": "https://github.com/MehmetCanWT/sonata/releases/download/v1.0.0/Sonata-v1.0.0-arm64.apk"
                    },
                    {
                        "name": "Sonata-v1.0.0-x86_64.AppImage",
                        "browser_download_url": "https://github.com/MehmetCanWT/sonata/releases/download/v1.0.0/Sonata-v1.0.0-x86_64.AppImage"
                    }
                ]
            }
        ]);

        assert!(
            parse_releases_for_target(&payload, UpdateTarget::Desktop, "1.0.0").update_available
        );
        assert!(parse_releases_for_target(&payload, UpdateTarget::Tui, "1.0.0").update_available);
        assert!(
            !parse_releases_for_target(&payload, UpdateTarget::Android, "1.0.0").update_available
        );
    }

    #[test]
    fn unified_partial_release_notifies_only_platforms_with_assets() {
        let appimage_only = json!([
            {
                "tag_name": "v1.0.4",
                "html_url": "https://github.com/MehmetCanWT/sonata/releases/tag/v1.0.4",
                "body": "Desktop/TUI 1.0.4",
                "assets": [
                    {
                        "name": "Sonata-v1.0.4-x86_64.AppImage",
                        "browser_download_url": "https://github.com/MehmetCanWT/sonata/releases/download/v1.0.4/Sonata-v1.0.4-x86_64.AppImage"
                    }
                ]
            }
        ]);
        assert!(
            parse_releases_for_target(&appimage_only, UpdateTarget::Desktop, "1.0.3")
                .update_available
        );
        assert!(
            parse_releases_for_target(&appimage_only, UpdateTarget::Tui, "1.0.3").update_available
        );
        assert!(
            !parse_releases_for_target(&appimage_only, UpdateTarget::Android, "1.0.3")
                .update_available
        );

        let apk_only = json!([
            {
                "tag_name": "v1.0.4",
                "html_url": "https://github.com/MehmetCanWT/sonata/releases/tag/v1.0.4",
                "body": "Android 1.0.4",
                "assets": [
                    {
                        "name": "Sonata-v1.0.4-arm64.apk",
                        "browser_download_url": "https://github.com/MehmetCanWT/sonata/releases/download/v1.0.4/Sonata-v1.0.4-arm64.apk"
                    }
                ]
            }
        ]);
        assert!(
            !parse_releases_for_target(&apk_only, UpdateTarget::Desktop, "1.0.3").update_available
        );
        assert!(!parse_releases_for_target(&apk_only, UpdateTarget::Tui, "1.0.3").update_available);
        assert!(
            parse_releases_for_target(&apk_only, UpdateTarget::Android, "1.0.3").update_available
        );
    }

    #[test]
    fn rejects_untrusted_release_and_asset_urls() {
        let evil_payload = json!([
            {
                "tag_name": "v9.9.9",
                "html_url": "javascript:alert(1)",
                "body": "Spoofed release",
                "assets": [
                    {
                        "name": "Sonata-v9.9.9-arm64.apk",
                        "browser_download_url": "https://evil.example.invalid/Sonata.apk"
                    },
                    {
                        "name": "Sonata-v9.9.9-x86_64.AppImage",
                        "browser_download_url": "http://github.com/MehmetCanWT/sonata/releases/download/v9.9.9/Sonata.AppImage"
                    }
                ]
            }
        ]);
        let res = parse_releases_for_target(&evil_payload, UpdateTarget::All, "1.0.0");
        assert_eq!(res.release_url, GITHUB_RELEASES_PAGE);
        assert!(res.apk_download_url.is_none());
        assert!(res.appimage_download_url.is_none());

        assert!(is_trusted_release_url(
            "https://github.com/MehmetCanWT/sonata/releases/tag/v1.0.10"
        ));
        assert!(!is_trusted_release_url(
            "https://user:pass@github.com/MehmetCanWT/sonata"
        ));
        assert!(!is_trusted_release_url(
            "https://github.com/other/repo/releases"
        ));
        assert!(is_trusted_asset_url(
            "https://objects.githubusercontent.com/github-production-release-asset-2e65be/Sonata.apk"
        ));
        assert!(is_trusted_asset_url(
            "https://release-assets.githubusercontent.com/abc/Sonata.AppImage"
        ));
    }

    #[test]
    fn prefers_gms_apk_over_foss_and_fallback_regardless_of_asset_order() {
        let foss_first = json!([
            {
                "tag_name": "v1.1.3",
                "html_url": "https://github.com/MehmetCanWT/sonata/releases/tag/v1.1.3",
                "body": "Dual flavor release",
                "assets": [
                    {
                        "name": "Sonata-v1.1.3-FOSS-arm64.apk",
                        "browser_download_url": "https://github.com/MehmetCanWT/sonata/releases/download/v1.1.3/Sonata-v1.1.3-FOSS-arm64.apk"
                    },
                    {
                        "name": "Sonata-v1.1.3-GMS-arm64.apk",
                        "browser_download_url": "https://github.com/MehmetCanWT/sonata/releases/download/v1.1.3/Sonata-v1.1.3-GMS-arm64.apk"
                    }
                ]
            }
        ]);
        let res = parse_releases_for_target(&foss_first, UpdateTarget::Android, "1.1.2");
        assert_eq!(
            res.apk_download_url.as_deref(),
            Some("https://github.com/MehmetCanWT/sonata/releases/download/v1.1.3/Sonata-v1.1.3-GMS-arm64.apk")
        );

        let foss_with_generic = json!([
            {
                "tag_name": "v1.1.3",
                "html_url": "https://github.com/MehmetCanWT/sonata/releases/tag/v1.1.3",
                "body": "FOSS + fallback",
                "assets": [
                    {
                        "name": "Sonata-v1.1.3-universal.apk",
                        "browser_download_url": "https://github.com/MehmetCanWT/sonata/releases/download/v1.1.3/Sonata-v1.1.3-universal.apk"
                    },
                    {
                        "name": "Sonata-v1.1.3-FOSS-arm64.apk",
                        "browser_download_url": "https://github.com/MehmetCanWT/sonata/releases/download/v1.1.3/Sonata-v1.1.3-FOSS-arm64.apk"
                    }
                ]
            }
        ]);
        let res_foss =
            parse_releases_for_target(&foss_with_generic, UpdateTarget::Android, "1.1.2");
        assert_eq!(
            res_foss.apk_download_url.as_deref(),
            Some("https://github.com/MehmetCanWT/sonata/releases/download/v1.1.3/Sonata-v1.1.3-FOSS-arm64.apk")
        );
    }
}
