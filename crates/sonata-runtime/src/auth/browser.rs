//! Firefox/Gecko SQLite and Chromium `yt-dlp` browser cookie extractors for Linux clients.
//!
//! 1. **Browser Discovery**: `list_supported_browsers` detects installed Gecko and Chromium
//!    browser profile directories under the user's home directory.
//! 2. **Gecko Extraction**: Copies `cookies.sqlite` (+ WAL/SHM) into a `0o700` temp directory
//!    and reads YouTube, Google, and Spotify rows with `rusqlite`.
//! 3. **Chromium Extraction**: Runs `yt-dlp --cookies-from-browser` with a bounded timeout and
//!    `0o600` output jar.

use crate::config::{resolve_distro_binary, AppConfig};
use rusqlite::Connection;
use sonata_core::auth::{
    build_from_rows, create_private_file, ensure_private_dir, parse_netscape_cookies, CookieRow,
    ExtractedCookies,
};
use std::fs;
#[cfg(unix)]
use std::os::unix::fs::PermissionsExt as _;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{Duration, Instant, SystemTime};

const YTDLP_COOKIE_TIMEOUT: Duration = Duration::from_secs(15);
static TMP_COUNTER: AtomicU64 = AtomicU64::new(0);

struct TempDirGuard {
    path: PathBuf,
}

impl TempDirGuard {
    fn new(path: PathBuf) -> std::io::Result<Self> {
        ensure_private_dir(&path)?;
        Ok(Self { path })
    }

    fn path(&self) -> &Path {
        &self.path
    }
}

impl Drop for TempDirGuard {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.path);
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct BrowserOption {
    pub id: &'static str,
    pub label: &'static str,
    pub detected: bool,
}

#[derive(Debug, Clone, Copy)]
struct ProfileDirSpec {
    rel_dir: &'static str,
    is_sandbox_profile: bool,
}

const fn dir(rel_dir: &'static str) -> ProfileDirSpec {
    ProfileDirSpec {
        rel_dir,
        is_sandbox_profile: false,
    }
}

const fn sandbox_dir(rel_dir: &'static str) -> ProfileDirSpec {
    ProfileDirSpec {
        rel_dir,
        is_sandbox_profile: true,
    }
}

const fn os_dirs(
    linux: &'static [ProfileDirSpec],
    macos: &'static [ProfileDirSpec],
    windows: &'static [ProfileDirSpec],
) -> &'static [ProfileDirSpec] {
    #[cfg(target_os = "macos")]
    {
        let _ = (linux, windows);
        macos
    }
    #[cfg(windows)]
    {
        let _ = (linux, macos);
        windows
    }
    #[cfg(not(any(target_os = "macos", windows)))]
    {
        let _ = (macos, windows);
        linux
    }
}

#[derive(Debug, Clone, Copy)]
struct BrowserSpec {
    id: &'static str,
    label: &'static str,
    rel_dirs: &'static [ProfileDirSpec],
    is_gecko: bool,
    ytdlp_name: &'static str,
}

const SUPPORTED_BROWSERS: &[BrowserSpec] = &[
    BrowserSpec {
        id: "zen",
        label: "Zen Browser",
        rel_dirs: os_dirs(
            &[
                dir(".zen"),
                dir(".config/zen"),
                sandbox_dir(".var/app/app.zen_browser.zen/.zen"),
                sandbox_dir(".var/app/io.github.zen_browser.zen/.zen"),
            ],
            &[dir("Library/Application Support/zen/Profiles")],
            &[dir("AppData/Roaming/zen/Profiles")],
        ),
        is_gecko: true,
        ytdlp_name: "",
    },
    BrowserSpec {
        id: "firefox",
        label: "Firefox",
        rel_dirs: os_dirs(
            &[
                dir(".mozilla/firefox"),
                dir(".config/mozilla/firefox"),
                sandbox_dir(".var/app/org.mozilla.firefox/.mozilla/firefox"),
                sandbox_dir("snap/firefox/common/.mozilla/firefox"),
            ],
            &[dir("Library/Application Support/Firefox/Profiles")],
            &[dir("AppData/Roaming/Mozilla/Firefox/Profiles")],
        ),
        is_gecko: true,
        ytdlp_name: "",
    },
    BrowserSpec {
        id: "librewolf",
        label: "LibreWolf",
        rel_dirs: os_dirs(
            &[
                dir(".librewolf"),
                dir(".config/librewolf"),
                sandbox_dir(".var/app/io.gitlab.librewolf-community/.librewolf"),
            ],
            &[dir("Library/Application Support/LibreWolf/Profiles")],
            &[dir("AppData/Roaming/librewolf/Profiles")],
        ),
        is_gecko: true,
        ytdlp_name: "",
    },
    BrowserSpec {
        id: "floorp",
        label: "Floorp",
        rel_dirs: os_dirs(
            &[
                dir(".floorp"),
                dir(".config/floorp"),
                sandbox_dir(".var/app/one.ablaze.floorp/.floorp"),
            ],
            &[dir("Library/Application Support/Floorp/Profiles")],
            &[dir("AppData/Roaming/Floorp/Profiles")],
        ),
        is_gecko: true,
        ytdlp_name: "",
    },
    BrowserSpec {
        id: "chrome",
        label: "Google Chrome",
        rel_dirs: os_dirs(
            &[
                dir(".config/google-chrome"),
                sandbox_dir(".var/app/com.google.Chrome/config/google-chrome"),
            ],
            &[dir("Library/Application Support/Google/Chrome")],
            &[dir("AppData/Local/Google/Chrome/User Data")],
        ),
        is_gecko: false,
        ytdlp_name: "chrome",
    },
    BrowserSpec {
        id: "chromium",
        label: "Chromium",
        rel_dirs: os_dirs(
            &[
                dir(".config/chromium"),
                sandbox_dir(".var/app/org.chromium.Chromium/config/chromium"),
                sandbox_dir("snap/chromium/common/chromium"),
            ],
            &[dir("Library/Application Support/Chromium")],
            &[dir("AppData/Local/Chromium/User Data")],
        ),
        is_gecko: false,
        ytdlp_name: "chromium",
    },
    BrowserSpec {
        id: "brave",
        label: "Brave Browser",
        rel_dirs: os_dirs(
            &[
                dir(".config/BraveSoftware/Brave-Browser"),
                sandbox_dir(".var/app/com.brave.Browser/config/BraveSoftware/Brave-Browser"),
                sandbox_dir("snap/brave/current/.config/BraveSoftware/Brave-Browser"),
            ],
            &[dir(
                "Library/Application Support/BraveSoftware/Brave-Browser",
            )],
            &[dir("AppData/Local/BraveSoftware/Brave-Browser/User Data")],
        ),
        is_gecko: false,
        ytdlp_name: "brave",
    },
    BrowserSpec {
        id: "vivaldi",
        label: "Vivaldi",
        rel_dirs: os_dirs(
            &[
                dir(".config/vivaldi"),
                sandbox_dir(".var/app/com.vivaldi.Vivaldi/config/vivaldi"),
            ],
            &[dir("Library/Application Support/Vivaldi")],
            &[dir("AppData/Local/Vivaldi/User Data")],
        ),
        is_gecko: false,
        ytdlp_name: "vivaldi",
    },
    BrowserSpec {
        id: "edge",
        label: "Microsoft Edge",
        rel_dirs: os_dirs(
            &[
                dir(".config/microsoft-edge"),
                sandbox_dir(".var/app/com.microsoft.Edge/config/microsoft-edge"),
            ],
            &[dir("Library/Application Support/Microsoft Edge")],
            &[dir("AppData/Local/Microsoft/Edge/User Data")],
        ),
        is_gecko: false,
        ytdlp_name: "edge",
    },
];

fn detect_browser_dir(spec: &BrowserSpec) -> Option<(PathBuf, bool)> {
    let home = dirs::home_dir()?;
    spec.rel_dirs.iter().find_map(|entry| {
        let p = home.join(entry.rel_dir);
        p.exists().then_some((p, entry.is_sandbox_profile))
    })
}

/// Lists supported browsers sorted with locally installed/detected browsers first.
pub fn list_supported_browsers() -> Vec<BrowserOption> {
    let mut list: Vec<BrowserOption> = SUPPORTED_BROWSERS
        .iter()
        .map(|spec| BrowserOption {
            id: spec.id,
            label: spec.label,
            detected: detect_browser_dir(spec).is_some(),
        })
        .collect();
    list.sort_by_key(|b| !b.detected);
    list
}

struct ExtractedCandidate {
    cookies: ExtractedCookies,
    ytm_rows: Option<Vec<CookieRow>>,
}

/// Extracts YouTube Music cookies strictly from the user-selected browser (`id`), without falling back.
pub fn extract_ytm_cookies_from_browser(browser_id: &str) -> ExtractedCookies {
    let low = browser_id.trim().to_ascii_lowercase();
    let Some(spec) = SUPPORTED_BROWSERS
        .iter()
        .find(|s| s.id == low || s.label.to_ascii_lowercase() == low)
    else {
        return ExtractedCookies::default();
    };

    let extracted = if spec.is_gecko {
        try_gecko_dirs(spec.label, spec.rel_dirs)
    } else if let Some((dir, is_sandbox)) = detect_browser_dir(spec) {
        try_chromium_via_ytdlp(spec.ytdlp_name, Some((&dir, is_sandbox))).map(|mut c| {
            c.cookies.browser_name = Some(spec.label.to_string());
            c
        })
    } else {
        None
    };

    match extracted {
        Some(mut c) if c.cookies.has_ytm_auth() => {
            c.cookies.spotify_sp_dc = None;
            c.cookies.browser_name = Some(spec.label.to_string());
            let jar_path = AppConfig::cache_dir().join("yt_cookies.txt");
            finalize_ytm_jar(c, &jar_path)
        }
        _ => ExtractedCookies::default(),
    }
}

/// Discovers and extracts YouTube Music & Spotify cookies automatically from installed browsers.
pub fn extract_browser_cookies(preferred_browser: Option<&str>) -> ExtractedCookies {
    let jar_path = AppConfig::cache_dir().join("yt_cookies.txt");
    let mut result = ExtractedCandidate {
        cookies: ExtractedCookies::default(),
        ytm_rows: None,
    };

    if let Some(pref) = preferred_browser {
        let low = pref.to_ascii_lowercase();
        for spec in SUPPORTED_BROWSERS {
            if spec.label.to_ascii_lowercase().contains(&low) || spec.id == low {
                let found = if spec.is_gecko {
                    try_gecko_dirs(spec.label, spec.rel_dirs)
                } else {
                    detect_browser_dir(spec).and_then(|(dir, is_sandbox)| {
                        try_chromium_via_ytdlp(spec.ytdlp_name, Some((&dir, is_sandbox)))
                    })
                };
                if let Some(c) = found {
                    return finalize_ytm_jar(c, &jar_path);
                }
            }
        }
    }

    // 1. Try Gecko-based browsers first (pure Rust SQLite read, zero keyring prompts).
    for spec in SUPPORTED_BROWSERS.iter().filter(|s| s.is_gecko) {
        if let Some(found) = try_gecko_dirs(spec.label, spec.rel_dirs) {
            if found.cookies.has_ytm_auth() || found.cookies.has_spotify_auth() {
                merge_candidates(&mut result, found);
                if result.cookies.has_ytm_auth() && result.cookies.has_spotify_auth() {
                    return finalize_ytm_jar(result, &jar_path);
                }
            }
        }
    }

    // 2. Try Chromium-based browsers via yt-dlp cookie extraction if anything is still missing.
    for spec in SUPPORTED_BROWSERS.iter().filter(|s| !s.is_gecko) {
        if let Some((dir, is_sandbox)) = detect_browser_dir(spec) {
            if let Some(found) = try_chromium_via_ytdlp(spec.ytdlp_name, Some((&dir, is_sandbox))) {
                if found.cookies.has_ytm_auth() || found.cookies.has_spotify_auth() {
                    merge_candidates(&mut result, found);
                    if result.cookies.has_ytm_auth() && result.cookies.has_spotify_auth() {
                        return finalize_ytm_jar(result, &jar_path);
                    }
                }
            }
        }
    }

    finalize_ytm_jar(result, &jar_path)
}

fn merge_candidates(dst: &mut ExtractedCandidate, src: ExtractedCandidate) {
    if !dst.cookies.has_ytm_auth() && src.cookies.has_ytm_auth() {
        dst.cookies.ytm_cookies = src.cookies.ytm_cookies;
        if src.ytm_rows.is_some() {
            dst.ytm_rows = src.ytm_rows;
        }
        if src.cookies.netscape_file.is_some() {
            dst.cookies.netscape_file = src.cookies.netscape_file;
        }
    }
    if dst.cookies.spotify_sp_dc.is_none() && src.cookies.spotify_sp_dc.is_some() {
        dst.cookies.spotify_sp_dc = src.cookies.spotify_sp_dc;
    }
    if let Some(b) = src.cookies.browser_name {
        match &dst.cookies.browser_name {
            None => dst.cookies.browser_name = Some(b),
            Some(prev) if !prev.contains(&b) => {
                dst.cookies.browser_name = Some(format!("{prev} + {b}"));
            }
            _ => {}
        }
    }
}

fn finalize_ytm_jar(mut candidate: ExtractedCandidate, jar_path: &Path) -> ExtractedCookies {
    if candidate.cookies.has_ytm_auth() {
        if let Some(rows) = candidate.ytm_rows.as_deref() {
            let browser = candidate
                .cookies
                .browser_name
                .as_deref()
                .unwrap_or("browser");
            let built = build_from_rows(browser, rows, Some(jar_path));
            if built.netscape_file.is_some() {
                candidate.cookies.netscape_file = built.netscape_file;
            }
        }
    }
    candidate.cookies
}

fn try_gecko_dirs(browser_name: &str, rel_dirs: &[ProfileDirSpec]) -> Option<ExtractedCandidate> {
    let home = dirs::home_dir()?;
    let mut best = ExtractedCandidate {
        cookies: ExtractedCookies::default(),
        ytm_rows: None,
    };
    for entry in rel_dirs {
        let base = home.join(entry.rel_dir);
        if !base.exists() {
            continue;
        }
        if let Some(found) = try_gecko_dir(browser_name, &base) {
            merge_candidates(&mut best, found);
            if best.cookies.has_ytm_auth() && best.cookies.has_spotify_auth() {
                return Some(best);
            }
        }
    }
    if best.cookies.has_ytm_auth() || best.cookies.has_spotify_auth() {
        Some(best)
    } else {
        None
    }
}

fn try_gecko_dir(browser_name: &str, base: &Path) -> Option<ExtractedCandidate> {
    if !base.exists() {
        return None;
    }

    let mut dbs: Vec<(SystemTime, PathBuf)> = fs::read_dir(base)
        .ok()?
        .flatten()
        .map(|e| e.path().join("cookies.sqlite"))
        .filter(|p| p.exists())
        .filter_map(|p| {
            let mtime = fs::metadata(&p).and_then(|m| m.modified()).ok()?;
            Some((mtime, p))
        })
        .collect();

    // Check most recently modified profiles first.
    dbs.sort_by_key(|a| std::cmp::Reverse(a.0));

    let mut best = ExtractedCandidate {
        cookies: ExtractedCookies::default(),
        ytm_rows: None,
    };
    for (_, db_path) in dbs {
        if let Some(parsed) = read_gecko_sqlite(browser_name, &db_path) {
            if parsed.cookies.has_ytm_auth() || parsed.cookies.has_spotify_auth() {
                merge_candidates(&mut best, parsed);
                if best.cookies.has_ytm_auth() && best.cookies.has_spotify_auth() {
                    break;
                }
            }
        }
    }

    if best.cookies.has_ytm_auth() || best.cookies.has_spotify_auth() {
        Some(best)
    } else {
        None
    }
}

fn read_gecko_sqlite(browser_name: &str, db_path: &Path) -> Option<ExtractedCandidate> {
    let seq = TMP_COUNTER.fetch_add(1, Ordering::Relaxed);
    let cache_dir = AppConfig::cache_dir();
    let tmp_dir = cache_dir.join(format!("tmp_cookies_{}_{}", std::process::id(), seq));
    let guard = TempDirGuard::new(tmp_dir).ok()?;
    let tmp_db = guard.path().join("cookies.sqlite");
    fs::copy(db_path, &tmp_db).ok()?;

    // Copy WAL and SHM files if present so live browser sessions are captured cleanly.
    for ext in ["wal", "shm"] {
        let src_sidecar = PathBuf::from(format!("{}-{ext}", db_path.display()));
        let dst_sidecar = PathBuf::from(format!("{}-{ext}", tmp_db.display()));
        if src_sidecar.exists() {
            let _ = fs::copy(src_sidecar, dst_sidecar);
        } else {
            let _ = fs::remove_file(dst_sidecar);
        }
    }

    let collected_rows = {
        let conn = Connection::open(&tmp_db).ok()?;
        let mut stmt = conn
            .prepare(
                "SELECT host, path, isSecure, expiry, name, value FROM moz_cookies \
                 WHERE host LIKE '%youtube.com%' OR host LIKE '%google.com%' OR host LIKE '%spotify.com%'",
            )
            .ok()?;

        let rows = stmt
            .query_map([], |row| {
                let host: String = row.get(0)?;
                Ok(CookieRow {
                    is_subdomain: host.starts_with('.'),
                    host,
                    path: row.get(1)?,
                    is_secure: row.get::<_, i64>(2)? != 0,
                    expiry: row.get(3)?,
                    name: row.get(4)?,
                    value: row.get(5)?,
                })
            })
            .ok()?;

        rows.flatten().collect::<Vec<_>>()
    };

    let out = build_from_rows(browser_name, &collected_rows, None);
    let ytm_rows = out.has_ytm_auth().then_some(collected_rows);
    Some(ExtractedCandidate {
        cookies: out,
        ytm_rows,
    })
}

fn is_valid_ytdlp_browser(browser: &str) -> bool {
    !browser.is_empty()
        && SUPPORTED_BROWSERS
            .iter()
            .any(|spec| !spec.is_gecko && spec.ytdlp_name == browser)
}

struct TempFileGuard(PathBuf);

impl Drop for TempFileGuard {
    fn drop(&mut self) {
        let _ = fs::remove_file(&self.0);
    }
}

fn format_ytdlp_cookie_arg(
    browser: &str,
    profile_dir: Option<&Path>,
    is_sandbox_profile: bool,
) -> String {
    match profile_dir {
        Some(dir) if is_sandbox_profile => format!("{browser}:{}", dir.to_string_lossy()),
        _ => browser.to_string(),
    }
}

#[cfg(test)]
fn filter_chromium_cookie_dump(
    browser: &str,
    content: &str,
    jar_path: &Path,
) -> Option<ExtractedCookies> {
    let candidate = extract_chromium_cookie_candidate(browser, content)?;
    Some(finalize_ytm_jar(candidate, jar_path))
}

fn extract_chromium_cookie_candidate(browser: &str, content: &str) -> Option<ExtractedCandidate> {
    let rows = parse_netscape_cookies(content);
    if rows.is_empty() {
        return None;
    }
    let out = build_from_rows(browser, &rows, None);
    if out.has_ytm_auth() || out.has_spotify_auth() {
        let ytm_rows = out.has_ytm_auth().then_some(rows);
        Some(ExtractedCandidate {
            cookies: out,
            ytm_rows,
        })
    } else {
        None
    }
}

fn try_chromium_via_ytdlp(
    browser: &str,
    profile_dir: Option<(&Path, bool)>,
) -> Option<ExtractedCandidate> {
    if !is_valid_ytdlp_browser(browser) {
        tracing::warn!(
            browser = browser,
            "rejected unsupported yt-dlp cookie browser"
        );
        return None;
    }

    let cache_dir = AppConfig::cache_dir();
    ensure_private_dir(&cache_dir).ok()?;
    let seq = TMP_COUNTER.fetch_add(1, Ordering::Relaxed);
    let cache_file = cache_dir.join(format!(
        "cookies_{browser}_{}_{seq}.txt",
        std::process::id()
    ));
    let _ = fs::remove_file(&cache_file);
    let _ = create_private_file(&cache_file).ok()?;
    let _tmp_guard = TempFileGuard(cache_file.clone());

    let (dir, is_sandbox) = match profile_dir {
        Some((dir, is_sandbox)) => (Some(dir), is_sandbox),
        None => (None, false),
    };
    let cookie_arg = format_ytdlp_cookie_arg(browser, dir, is_sandbox);

    let ytdlp_bin = resolve_distro_binary("yt-dlp");
    let mut cmd = Command::new(&ytdlp_bin);
    crate::config::configure_background_std_command(&mut cmd);
    let mut child = cmd
        .args([
            "--cookies-from-browser",
            &cookie_arg,
            "--cookies",
            &cache_file.to_string_lossy(),
            "--skip-download",
            "--no-warnings",
            "--quiet",
            "https://music.youtube.com/",
        ])
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .spawn()
        .ok()?;

    let deadline = Instant::now() + YTDLP_COOKIE_TIMEOUT;
    let status = loop {
        match child.try_wait() {
            Ok(Some(status)) => break Some(status),
            Ok(None) => {
                if Instant::now() >= deadline {
                    tracing::warn!(
                        browser = browser,
                        "yt-dlp --cookies-from-browser timed out after 15s"
                    );
                    let _ = child.kill();
                    let _ = child.wait();
                    break None;
                }
                std::thread::sleep(Duration::from_millis(50));
            }
            Err(_) => {
                let _ = child.kill();
                let _ = child.wait();
                break None;
            }
        }
    }?;

    if !status.success() {
        return None;
    }

    #[cfg(unix)]
    let _ = fs::set_permissions(&cache_file, fs::Permissions::from_mode(0o600));
    let content = fs::read_to_string(&cache_file).ok()?;
    if content.trim().is_empty() {
        return None;
    }
    extract_chromium_cookie_candidate(browser, &content)
}

#[cfg(test)]
mod tests {
    use super::*;
    use sonata_core::auth::write_private_file;

    #[test]
    fn validates_ytdlp_browser_ids() {
        assert!(is_valid_ytdlp_browser("chrome"));
        assert!(is_valid_ytdlp_browser("brave"));
        assert!(!is_valid_ytdlp_browser("firefox"));
        assert!(!is_valid_ytdlp_browser("../evil"));
        assert!(!is_valid_ytdlp_browser(""));
    }

    #[test]
    fn cleans_up_temp_dir_on_drop_and_enforces_private_permissions() {
        let seq = TMP_COUNTER.fetch_add(1, Ordering::Relaxed);
        let dir = std::env::temp_dir().join(format!(
            "sonata_cookie_guard_{}_{}",
            std::process::id(),
            seq
        ));
        let file = dir.join("yt_cookies.txt");
        {
            let guard = TempDirGuard::new(dir.clone()).expect("create temp dir");
            write_private_file(&file, b"secret=1\n").expect("write private cookie file");
            assert!(guard.path().exists());
            #[cfg(unix)]
            {
                let dir_mode = fs::metadata(&dir).unwrap().permissions().mode() & 0o777;
                let file_mode = fs::metadata(&file).unwrap().permissions().mode() & 0o777;
                assert_eq!(dir_mode, 0o700);
                assert_eq!(file_mode, 0o600);
            }
        }
        assert!(!dir.exists());
    }

    #[test]
    fn snap_and_flatpak_paths_keep_explicit_profile_while_windows_and_standard_omit_it() {
        let snap_brave =
            Path::new("/home/alice/snap/brave/current/.config/BraveSoftware/Brave-Browser");
        assert_eq!(
            format_ytdlp_cookie_arg("brave", Some(snap_brave), true),
            format!("brave:{}", snap_brave.display())
        );

        let flatpak_brave =
            Path::new("/home/alice/.var/app/com.brave.Browser/config/BraveSoftware/Brave-Browser");
        assert_eq!(
            format_ytdlp_cookie_arg("brave", Some(flatpak_brave), true),
            format!("brave:{}", flatpak_brave.display())
        );

        let standard_brave = Path::new("/home/alice/.config/BraveSoftware/Brave-Browser");
        assert_eq!(
            format_ytdlp_cookie_arg("brave", Some(standard_brave), false),
            "brave"
        );

        let windows_chrome = Path::new(r"C:\Users\Alice\AppData\Local\Google\Chrome\User Data");
        assert_eq!(
            format_ytdlp_cookie_arg("chrome", Some(windows_chrome), false),
            "chrome"
        );
    }

    #[test]
    fn filter_chromium_cookie_dump_rejects_empty_and_points_to_filtered_jar() {
        let seq = TMP_COUNTER.fetch_add(1, Ordering::Relaxed);
        let dir = std::env::temp_dir().join(format!(
            "sonata_chromium_filter_{}_{}",
            std::process::id(),
            seq
        ));
        let guard = TempDirGuard::new(dir.clone()).expect("create temp dir");
        let jar_path = guard.path().join("yt_cookies.txt");

        assert!(filter_chromium_cookie_dump("brave", "", &jar_path).is_none());
        assert!(filter_chromium_cookie_dump(
            "brave",
            ".unrelated.org\tTRUE\t/\tTRUE\t1900000000\tSID\tabc\n",
            &jar_path
        )
        .is_none());

        let mixed_dump = concat!(
            ".unrelated.org\tTRUE\t/\tTRUE\t1900000000\tSECRET\tshould_not_leak\n",
            ".youtube.com\tTRUE\t/\tTRUE\t1900000000\tSAPISID\tsapi_val\n",
            ".youtube.com\tTRUE\t/\tTRUE\t1900000000\tSID\tsid_val\n",
        );
        let out =
            filter_chromium_cookie_dump("brave", mixed_dump, &jar_path).expect("valid ytm auth");
        assert_eq!(out.netscape_file.as_deref(), Some(jar_path.as_path()));
        let filtered_text = fs::read_to_string(&jar_path).expect("read filtered jar");
        assert!(filtered_text.contains("SAPISID"));
        assert!(!filtered_text.contains("should_not_leak"));
    }

    #[test]
    fn multi_profile_scan_does_not_clobber_authenticated_yt_cookies_jar() {
        let seq = TMP_COUNTER.fetch_add(1, Ordering::Relaxed);
        let dir = std::env::temp_dir().join(format!(
            "sonata_jar_preserve_{}_{}",
            std::process::id(),
            seq
        ));
        let guard = TempDirGuard::new(dir).expect("create temp dir");
        let jar_path = guard.path().join("yt_cookies.txt");

        let ytm_dump = concat!(
            ".youtube.com\tTRUE\t/\tTRUE\t1900000000\tSAPISID\tytm_auth_sapisid\n",
            ".youtube.com\tTRUE\t/\tTRUE\t1900000000\tSID\tytm_auth_sid\n",
        );
        let spotify_plus_unauth_yt = concat!(
            ".spotify.com\tTRUE\t/\tTRUE\t1900000000\tsp_dc\tspotify_token_1\n",
            ".youtube.com\tTRUE\t/\tTRUE\t1900000000\tCONSENT\tYES+cb\n",
        );

        let mut merged =
            extract_chromium_cookie_candidate("firefox", ytm_dump).expect("ytm candidate");
        let second = extract_chromium_cookie_candidate("brave", spotify_plus_unauth_yt)
            .expect("spotify candidate");
        merge_candidates(&mut merged, second);

        let finalized = finalize_ytm_jar(merged, &jar_path);
        assert!(finalized.has_ytm_auth());
        assert_eq!(finalized.spotify_sp_dc.as_deref(), Some("spotify_token_1"));
        let jar_contents = fs::read_to_string(&jar_path).expect("read jar");
        assert!(jar_contents.contains("ytm_auth_sapisid"));
        assert!(!jar_contents.contains("CONSENT"));

        // Direct Spotify-only dump with unauthenticated YT cookies must not clobber existing jar.
        let spotify_only = filter_chromium_cookie_dump("brave", spotify_plus_unauth_yt, &jar_path)
            .expect("spotify auth");
        assert_eq!(
            spotify_only.spotify_sp_dc.as_deref(),
            Some("spotify_token_1")
        );
        let jar_after = fs::read_to_string(&jar_path).expect("read jar after");
        assert!(jar_after.contains("ytm_auth_sapisid"));
        assert!(!jar_after.contains("CONSENT"));
    }
}
