//! Cross-platform Tauri v2 entry point of Sonata Desktop: frameless/overlay window, tray, and backend lifecycle.
//!
//! 1. **CLI**: handles `-h`/`--help` and `-v`/`--version` flags cleanly before launching the webview runtime.
//! 2. **Tauri Setup**: configures macOS `TitleBarStyle::Overlay` vs Windows/Linux window, sets up the native
//!    system tray (`ksni` StatusNotifierItem on Linux, `TrayIconBuilder` on macOS/Windows), and spawns `BackendHandle`.
//! 3. **Window & Signal Coordination**: routes tray/MPRIS `UiWindowCmd` actions and SIGINT/SIGTERM clean shutdowns.

#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod backend;
mod integrations;
mod ipc;
mod settings;

use crate::backend::{spawn_backend, BackendCmd, BackendHandle, UiWindowCmd};
use crate::ipc::{
    dispatch_cmd, extensions_add_registry, extensions_check_health, extensions_clear_session,
    extensions_complete_grant, extensions_fetch_registry, extensions_get_album,
    extensions_get_artist, extensions_get_playlist, extensions_get_snapshot, extensions_handle_url,
    extensions_install_from_file, extensions_install_from_registry,
    extensions_pending_verification, extensions_remove_registry, extensions_run_action,
    extensions_search, extensions_set_allow_local_network, extensions_set_priority,
    extensions_start_verification, extensions_uninstall, extensions_update_config,
    format_playlist_export, get_desktop_settings, get_platform, should_show_window_controls,
    subscribe_state, update_desktop_settings, window_close, window_minimize, window_set_mini_mode,
    window_start_dragging, window_toggle_fullscreen, window_toggle_maximize, AppState,
};
use crate::settings::DesktopSettings;
use sonata_runtime::config::AppConfig;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use tauri::{Emitter, Manager, RunEvent, WindowEvent};
use tokio::sync::mpsc;

static EXPLICIT_QUIT: AtomicBool = AtomicBool::new(false);
static WINDOW_VISIBLE: AtomicBool = AtomicBool::new(true);

#[cfg(all(target_os = "linux", target_env = "gnu"))]
fn configure_allocator() {
    // SAFETY: Called once at process startup before spawning worker threads; `libc::M_ARENA_MAX` is a valid glibc `mallopt` option.
    unsafe {
        libc::mallopt(libc::M_ARENA_MAX, 2);
    }
}

#[cfg(not(all(target_os = "linux", target_env = "gnu")))]
fn configure_allocator() {}

#[cfg(all(target_os = "linux", target_env = "gnu"))]
pub(crate) fn trim_allocator_heap() {
    // SAFETY: `libc::malloc_trim(0)` is thread-safe in glibc and releases free arena pages back to the OS.
    unsafe {
        libc::malloc_trim(0);
    }
}

#[cfg(not(all(target_os = "linux", target_env = "gnu")))]
pub(crate) fn trim_allocator_heap() {}

#[cfg(not(target_os = "linux"))]
use tauri::AppHandle;

#[cfg(not(target_os = "linux"))]
use crate::integrations::tray::{clear_tray_sink, register_tray_sink, TrayState};
#[cfg(not(target_os = "linux"))]
use tauri::menu::{Menu, MenuItem, PredefinedMenuItem};
#[cfg(not(target_os = "linux"))]
use tauri::tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent};

fn print_help() {
    println!(
        "sonata-desktop {}\n\
         Cross-platform Tauri v2 Sonata music player (Linux, macOS, Windows).\n\n\
         USAGE:\n    sonata-desktop [OPTIONS]\n\n\
         OPTIONS:\n    -h, --help        Print help information\n    -v, --version     Print version information\n\n\
         PATHS:\n    Core config:      {}\n    Desktop UI:       {}",
        env!("CARGO_PKG_VERSION"),
        AppConfig::config_path().display(),
        DesktopSettings::config_path().display(),
    );
}

#[cfg(unix)]
fn spawn_signal_watcher(win_tx: mpsc::UnboundedSender<UiWindowCmd>) {
    tauri::async_runtime::spawn(async move {
        let Ok(mut sigterm) =
            tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate())
        else {
            return;
        };
        let Ok(mut sigint) =
            tokio::signal::unix::signal(tokio::signal::unix::SignalKind::interrupt())
        else {
            return;
        };
        let Ok(mut sighup) = tokio::signal::unix::signal(tokio::signal::unix::SignalKind::hangup())
        else {
            return;
        };
        let mut received_once = false;
        loop {
            tokio::select! {
                _ = sigterm.recv() => {}
                _ = sigint.recv() => {}
                _ = sighup.recv() => {}
            }
            sonata_runtime::config::kill_all_managed_children_now();
            cleanup_single_instance_socket();
            if received_once {
                sonata_runtime::media::clear_now_playing();
                sonata_runtime::config::terminate_process_immediately(143);
            }
            received_once = true;
            EXPLICIT_QUIT.store(true, Ordering::Release);
            sonata_runtime::config::spawn_hard_exit_watchdog(
                std::time::Duration::from_millis(1800),
                || {
                    cleanup_single_instance_socket();
                    sonata_runtime::media::clear_now_playing();
                },
            );
            let _ = win_tx.send(UiWindowCmd::QuitApp);
        }
    });
}

#[cfg(windows)]
fn spawn_signal_watcher(win_tx: mpsc::UnboundedSender<UiWindowCmd>) {
    tauri::async_runtime::spawn(async move {
        let Ok(mut ctrl_c) = tokio::signal::windows::ctrl_c() else {
            return;
        };
        let mut ctrl_break = tokio::signal::windows::ctrl_break().ok();
        let mut ctrl_close = tokio::signal::windows::ctrl_close().ok();
        let mut ctrl_shutdown = tokio::signal::windows::ctrl_shutdown().ok();
        let mut received_once = false;
        loop {
            tokio::select! {
                _ = ctrl_c.recv() => {}
                _ = async {
                    if let Some(ref mut s) = ctrl_break {
                        let _ = s.recv().await;
                    } else {
                        std::future::pending::<()>().await;
                    }
                } => {}
                _ = async {
                    if let Some(ref mut s) = ctrl_close {
                        let _ = s.recv().await;
                    } else {
                        std::future::pending::<()>().await;
                    }
                } => {}
                _ = async {
                    if let Some(ref mut s) = ctrl_shutdown {
                        let _ = s.recv().await;
                    } else {
                        std::future::pending::<()>().await;
                    }
                } => {}
            }
            sonata_runtime::config::kill_all_managed_children_now();
            if received_once {
                sonata_runtime::media::clear_now_playing();
                sonata_runtime::config::terminate_process_immediately(0);
            }
            received_once = true;
            EXPLICIT_QUIT.store(true, Ordering::Release);
            sonata_runtime::config::spawn_hard_exit_watchdog(
                std::time::Duration::from_millis(1800),
                || {
                    sonata_runtime::media::clear_now_playing();
                },
            );
            let _ = win_tx.send(UiWindowCmd::QuitApp);
        }
    });
}

#[cfg(not(target_os = "linux"))]
fn setup_tray_icon(
    app: &AppHandle,
    backend: BackendHandle,
    win_tx: mpsc::UnboundedSender<UiWindowCmd>,
    initial_language: sonata_runtime::i18n::AppLanguage,
) -> tauri::Result<()> {
    let init_s = sonata_runtime::i18n::strings(initial_language);
    let show_item = MenuItem::with_id(app, "show_hide", init_s.tray_show_hide, true, None::<&str>)?;
    let play_item = MenuItem::with_id(
        app,
        "play_pause",
        init_s.tray_play_pause,
        true,
        None::<&str>,
    )?;
    let next_item = MenuItem::with_id(app, "next", init_s.next_track, true, None::<&str>)?;
    let prev_item = MenuItem::with_id(app, "prev", init_s.previous_track, true, None::<&str>)?;
    let quit_item = MenuItem::with_id(app, "quit", init_s.tray_quit, true, None::<&str>)?;

    let menu = Menu::with_items(
        app,
        &[
            &show_item,
            &PredefinedMenuItem::separator(app)?,
            &play_item,
            &next_item,
            &prev_item,
            &PredefinedMenuItem::separator(app)?,
            &quit_item,
        ],
    )?;

    let mut builder = TrayIconBuilder::with_id("sonata-tray")
        .menu(&menu)
        .tooltip("Sonata")
        .show_menu_on_left_click(false);
    if let Some(icon) = app.default_window_icon() {
        builder = builder.icon(icon.clone());
    }

    let backend_menu = backend.clone();
    let win_menu = win_tx.clone();
    let win_click = win_tx;
    let tray = builder
        .on_menu_event(move |_app, event| match event.id.as_ref() {
            "show_hide" => {
                let _ = win_menu.send(UiWindowCmd::ToggleWindow);
            }
            "play_pause" => backend_menu.send(BackendCmd::TogglePause),
            "next" => backend_menu.send(BackendCmd::NextTrack),
            "prev" => backend_menu.send(BackendCmd::PrevTrack),
            "quit" => {
                let _ = win_menu.send(UiWindowCmd::QuitApp);
            }
            _ => {}
        })
        .on_tray_icon_event(move |_tray, event| {
            if let TrayIconEvent::Click {
                button: MouseButton::Left,
                button_state: MouseButtonState::Up,
                ..
            } = event
            {
                let _ = win_click.send(UiWindowCmd::ToggleWindow);
            }
        })
        .build(app)?;

    let tray_menu_item = play_item;
    let show_menu_item = show_item;
    let next_menu_item = next_item;
    let prev_menu_item = prev_item;
    let quit_menu_item = quit_item;
    register_tray_sink(move |state: &TrayState| {
        let s = sonata_runtime::i18n::strings(state.language);
        let tip = match (&state.title, &state.artist) {
            (Some(title), Some(artist)) if !artist.is_empty() => format!("{title} — {artist}"),
            (Some(title), _) => title.clone(),
            _ => "Sonata".to_string(),
        };
        let _ = tray.set_tooltip(Some(&tip));
        let _ = show_menu_item.set_text(if state.window_visible {
            s.tray_hide_window
        } else {
            s.tray_show_window
        });
        let _ = tray_menu_item.set_text(if state.paused || !state.has_track {
            s.play
        } else {
            s.pause
        });
        let _ = next_menu_item.set_text(s.next_track);
        let _ = prev_menu_item.set_text(s.previous_track);
        let _ = quit_menu_item.set_text(s.tray_quit);
        let _ = tray_menu_item.set_enabled(state.has_track);
        let _ = next_menu_item.set_enabled(state.has_track);
        let _ = prev_menu_item.set_enabled(state.has_track);
    });

    Ok(())
}

fn is_safe_asset_scope_dir(
    dir: &std::path::Path,
    allowed_art_cache: &std::path::Path,
    allowed_downloads_art: &std::path::Path,
) -> Option<std::path::PathBuf> {
    let home = dirs::home_dir();
    is_safe_asset_scope_dir_with_home(
        dir,
        home.as_deref(),
        allowed_art_cache,
        allowed_downloads_art,
    )
}

fn is_forbidden_windows_root(canon: &std::path::Path) -> bool {
    let normalized = canon
        .to_string_lossy()
        .replace('\\', "/")
        .to_ascii_lowercase();
    let trimmed = normalized.strip_prefix("//?/").unwrap_or(&normalized);
    let trimmed = trimmed.trim_end_matches('/');
    let Some(after_drive) = trimmed
        .as_bytes()
        .first()
        .is_some_and(u8::is_ascii_alphabetic)
        .then(|| trimmed.get(1..))
        .flatten()
        .and_then(|rest| rest.strip_prefix(":/"))
    else {
        return false;
    };
    if after_drive == "users" {
        return true;
    }
    [
        "windows",
        "program files",
        "program files (x86)",
        "programdata",
    ]
    .iter()
    .any(|root| {
        after_drive == *root
            || after_drive
                .strip_prefix(root)
                .is_some_and(|rest| rest.starts_with('/'))
    })
}

fn is_safe_asset_scope_dir_with_home(
    dir: &std::path::Path,
    home_dir: Option<&std::path::Path>,
    allowed_art_cache: &std::path::Path,
    allowed_downloads_art: &std::path::Path,
) -> Option<std::path::PathBuf> {
    if dir.as_os_str().is_empty() {
        return None;
    }
    let canon = std::fs::canonicalize(dir).ok()?;
    if !canon.is_dir() || canon.parent().is_none() || is_forbidden_windows_root(&canon) {
        return None;
    }

    let exact_forbidden: Vec<std::path::PathBuf> = [
        home_dir.map(|p| p.to_path_buf()),
        dirs::config_dir(),
        dirs::cache_dir(),
        dirs::data_dir(),
        dirs::data_local_dir(),
        dirs::state_dir(),
        Some(std::path::PathBuf::from("/")),
        Some(std::path::PathBuf::from("/home")),
        Some(std::path::PathBuf::from("/Users")),
        Some(std::path::PathBuf::from("/mnt")),
        Some(std::path::PathBuf::from("/media")),
        Some(std::path::PathBuf::from("/tmp")),
        Some(std::path::PathBuf::from("/root")),
    ]
    .into_iter()
    .flatten()
    .filter_map(|p| std::fs::canonicalize(&p).ok().or(Some(p)))
    .collect();
    if exact_forbidden.iter().any(|bad| bad == &canon) {
        return None;
    }

    for sys in [
        "/etc", "/usr", "/var", "/proc", "/sys", "/dev", "/boot", "/bin", "/sbin", "/lib",
        "/lib64", "/opt",
    ] {
        let sys_path = std::path::Path::new(sys);
        if canon == sys_path || canon.starts_with(sys_path) {
            return None;
        }
    }

    let art_canon = std::fs::canonicalize(allowed_art_cache)
        .unwrap_or_else(|_| allowed_art_cache.to_path_buf());
    let downloads_art_canon = (!allowed_downloads_art.as_os_str().is_empty()).then(|| {
        std::fs::canonicalize(allowed_downloads_art)
            .unwrap_or_else(|_| allowed_downloads_art.to_path_buf())
    });
    let explicitly_allowed = canon.starts_with(&art_canon)
        || downloads_art_canon
            .as_ref()
            .is_some_and(|dl| canon.starts_with(dl));

    if let Some(home) = home_dir {
        let home_canon = std::fs::canonicalize(home).unwrap_or_else(|_| home.to_path_buf());
        if let Ok(rel) = canon.strip_prefix(&home_canon) {
            let has_dot_component = rel.components().any(|comp| {
                matches!(
                    comp,
                    std::path::Component::Normal(seg)
                        if seg.to_string_lossy().starts_with('.')
                )
            });
            if has_dot_component && !explicitly_allowed {
                return None;
            }
        }
    }

    for sensitive_root in [
        dirs::config_dir(),
        dirs::data_dir(),
        dirs::data_local_dir(),
        dirs::state_dir(),
    ]
    .into_iter()
    .flatten()
    {
        let root_canon = std::fs::canonicalize(&sensitive_root).unwrap_or(sensitive_root);
        let allowed_under_downloads_art = downloads_art_canon
            .as_ref()
            .is_some_and(|dl| canon.starts_with(dl));
        if canon.starts_with(&root_canon) && !allowed_under_downloads_art {
            return None;
        }
    }

    if let Some(cache_root) = dirs::cache_dir() {
        let cache_canon = std::fs::canonicalize(&cache_root).unwrap_or(cache_root);
        if canon.starts_with(&cache_canon) && !canon.starts_with(&art_canon) {
            return None;
        }
    }

    Some(canon)
}

fn allow_asset_dir(app: &tauri::AppHandle, dir: &std::path::Path) {
    let art_cache = AppConfig::art_cache_dir();
    let downloads_art = AppConfig::configured_downloads_dir().join("artwork");
    let Some(canon) = is_safe_asset_scope_dir(dir, &art_cache, &downloads_art) else {
        if !dir.as_os_str().is_empty() {
            tracing::warn!(path = %dir.display(), "refused overly broad or missing asset protocol scope");
        }
        return;
    };
    let scope = app.asset_protocol_scope();
    let _ = scope.allow_directory(canon, true);
}

fn open_extension_verification_window(
    app: &tauri::AppHandle,
    backend: BackendHandle,
    ext_id: String,
    auth_url: String,
) {
    if let Some(existing) = app.get_webview_window("ext-auth") {
        let _ = existing.close();
    }
    let Ok(parsed_url) = tauri::Url::parse(&auth_url) else {
        tracing::warn!(ext_id = %ext_id, "invalid extension verification URL");
        return;
    };
    if !matches!(parsed_url.scheme(), "https" | "http") {
        tracing::warn!(ext_id = %ext_id, "refused non-http extension verification URL");
        return;
    }

    let app_for_nav = app.clone();
    let ext_for_nav = ext_id.clone();
    let handled = Arc::new(AtomicBool::new(false));
    let title = format!("Verify {ext_id}");

    let builder =
        tauri::WebviewWindowBuilder::new(app, "ext-auth", tauri::WebviewUrl::External(parsed_url))
            .title(&title)
            .inner_size(520.0, 680.0)
            .center()
            .resizable(true)
            .on_navigation(move |nav_url| {
                let raw = nav_url.as_str();
                let is_callback_scheme = !matches!(
                    nav_url.scheme(),
                    "https" | "http" | "about" | "blob" | "data" | "javascript"
                );
                let has_grant_query = nav_url
                    .query()
                    .is_some_and(|q| q.contains("grant=") || q.contains("cb_version=v2grant"));
                if is_callback_scheme || has_grant_query {
                    if sonata_core::extensions::signed_session::parse_grant_from_input(raw)
                        .is_some()
                    {
                        if handled.swap(true, Ordering::SeqCst) {
                            return false;
                        }
                        let raw_owned = raw.to_string();
                        let ext_owned = ext_for_nav.clone();
                        let app_done = app_for_nav.clone();
                        let backend_done = backend.clone();
                        tauri::async_runtime::spawn(async move {
                            let mgr = backend_done.extensions();
                            let res = mgr.complete_session_grant(&ext_owned, &raw_owned).await;
                            let payload = match &res {
                                Ok(()) => serde_json::json!({
                                    "extId": ext_owned,
                                    "ok": true,
                                    "error": serde_json::Value::Null
                                }),
                                Err(err) => serde_json::json!({
                                    "extId": ext_owned,
                                    "ok": false,
                                    "error": err.to_string()
                                }),
                            };
                            let _ = app_done.emit("extension-verification-completed", payload);
                            if let Some(win) = app_done.get_webview_window("ext-auth") {
                                let _ = win.close();
                            }
                        });
                        return false;
                    }
                    if is_callback_scheme {
                        return false;
                    }
                }
                true
            });

    if let Err(err) = builder.build() {
        tracing::warn!(ext_id = %ext_id, error = %err, "failed to open extension verification window");
    }
}

fn main() -> anyhow::Result<()> {
    configure_allocator();

    #[cfg(target_os = "linux")]
    if std::env::var_os("GST_PLUGIN_FEATURE_RANK").is_none() {
        // Avoid NVDEC/VA-API zero-copy NV12 green chroma glitches in WebKitGTK <video>.
        std::env::set_var(
            "GST_PLUGIN_FEATURE_RANK",
            "avdec_h264:MAX,nvh264dec:NONE,nvh265dec:NONE,vah264dec:NONE,vah265dec:NONE,vaapih264dec:NONE,vaapidecodebin:NONE",
        );
    }

    #[cfg(target_os = "linux")]
    {
        // Prefer native Wayland over XWayland for 120Hz frame pacing and crisp scrolling.
        if std::env::var_os("WAYLAND_DISPLAY").is_some()
            && std::env::var_os("GDK_BACKEND").is_none()
        {
            std::env::set_var("GDK_BACKEND", "wayland");
        }

        let has_nvidia = std::path::Path::new("/proc/driver/nvidia/version").exists()
            || std::path::Path::new("/sys/module/nvidia").exists();
        let has_mesa_igpu = std::fs::read_dir("/sys/class/drm")
            .ok()
            .into_iter()
            .flatten()
            .flatten()
            .any(|entry| {
                let name = entry.file_name();
                let s = name.to_string_lossy();
                if !s.starts_with("card") || s.contains('-') {
                    return false;
                }
                std::fs::read_to_string(entry.path().join("device/vendor"))
                    .map(|v| {
                        let t = v.trim().to_ascii_lowercase();
                        t == "0x8086" || t == "0x1002"
                    })
                    .unwrap_or(false)
            });
        let force_software = std::env::var("SONATA_SOFTWARE_RENDER")
            .is_ok_and(|v| matches!(v.trim(), "1" | "true" | "yes"));

        if has_nvidia && std::env::var_os("__NV_DISABLE_EXPLICIT_SYNC").is_none() {
            std::env::set_var("__NV_DISABLE_EXPLICIT_SYNC", "1");
        }
        // Keep zero-copy DMA-BUF GPU acceleration enabled on Intel/AMD Mesa (including hybrid
        // Intel/AMD + NVIDIA laptops) for 120Hz smooth scrolling; fall back only on pure-NVIDIA
        // setups or explicit SONATA_SOFTWARE_RENDER=1.
        if std::env::var_os("WEBKIT_DISABLE_DMABUF_RENDERER").is_none()
            && (force_software || (has_nvidia && !has_mesa_igpu))
        {
            std::env::set_var("WEBKIT_DISABLE_DMABUF_RENDERER", "1");
        }
    }

    let args: Vec<String> = std::env::args().skip(1).collect();
    if args.iter().any(|a| a == "-v" || a == "--version") {
        println!("sonata-desktop {}", env!("CARGO_PKG_VERSION"));
        return Ok(());
    }
    if args.iter().any(|a| a == "-h" || a == "--help") {
        print_help();
        return Ok(());
    }

    let _telemetry_guard = sonata_runtime::telemetry::init("desktop");
    let desktop_settings = DesktopSettings::load();

    let tauri_rt = tokio::runtime::Builder::new_multi_thread()
        .worker_threads(2)
        .max_blocking_threads(4)
        .thread_name("sonata-tauri")
        .enable_all()
        .build()?;
    tauri::async_runtime::set(tauri_rt.handle().clone());

    let (win_tx, mut win_rx) = mpsc::unbounded_channel::<UiWindowCmd>();
    #[cfg(unix)]
    let _single_instance_guard = match acquire_single_instance(win_tx.clone()) {
        SingleInstanceStatus::Primary(guard) => Some(guard),
        SingleInstanceStatus::DelegatedToExisting => return Ok(()),
    };
    #[cfg(windows)]
    let _single_instance_guard =
        match tauri_rt.block_on(acquire_windows_single_instance(win_tx.clone())) {
            SingleInstanceStatus::Primary(guard) => Some(guard),
            SingleInstanceStatus::DelegatedToExisting => return Ok(()),
        };
    #[cfg(any(unix, windows))]
    spawn_signal_watcher(win_tx.clone());

    let app = tauri::Builder::default()
        .invoke_handler(tauri::generate_handler![
            subscribe_state,
            dispatch_cmd,
            get_desktop_settings,
            update_desktop_settings,
            get_platform,
            should_show_window_controls,
            window_minimize,
            window_toggle_maximize,
            window_close,
            window_start_dragging,
            window_toggle_fullscreen,
            window_set_mini_mode,
            format_playlist_export,
            extensions_get_snapshot,
            extensions_add_registry,
            extensions_remove_registry,
            extensions_fetch_registry,
            extensions_install_from_registry,
            extensions_install_from_file,
            extensions_uninstall,
            extensions_update_config,
            extensions_set_priority,
            extensions_set_allow_local_network,
            extensions_run_action,
            extensions_check_health,
            extensions_search,
            extensions_get_album,
            extensions_get_playlist,
            extensions_get_artist,
            extensions_handle_url,
            extensions_start_verification,
            extensions_pending_verification,
            extensions_complete_grant,
            extensions_clear_session,
        ])
        .on_window_event(|window, event| {
            if let WindowEvent::CloseRequested { api, .. } = event {
                if window.label() == "main" {
                    if !EXPLICIT_QUIT.load(Ordering::Acquire)
                        && crate::integrations::tray::is_tray_active()
                    {
                        api.prevent_close();
                        let _ = window.hide();
                        WINDOW_VISIBLE.store(false, Ordering::Relaxed);
                        if let Some(state) = window.app_handle().try_state::<AppState>() {
                            state.backend.send(BackendCmd::SetWindowVisible(false));
                        }
                        trim_allocator_heap();
                    } else if !EXPLICIT_QUIT.swap(true, Ordering::AcqRel) {
                        api.prevent_close();
                        if let Some(state) = window.app_handle().try_state::<AppState>() {
                            let _ = state.win_tx.send(UiWindowCmd::QuitApp);
                        }
                    }
                }
            }
        })
        .setup(move |app| {
            let handle = app.handle().clone();

            #[cfg(target_os = "macos")]
            if let Some(win) = handle.get_webview_window("main") {
                let _ = win.set_decorations(true);
                let _ = win.set_title_bar_style(tauri::TitleBarStyle::Overlay);
            }

            if let Some(win) = handle.get_webview_window("main") {
                let _ = win.show();
            }

            #[cfg(target_os = "windows")]
            if let Some(win) = handle.get_webview_window("main") {
                if let Ok(hwnd) = win.hwnd() {
                    crate::integrations::mpris::set_media_window_hwnd(hwnd.0 as isize);
                }
            }

            let backend = spawn_backend(win_tx.clone())
                .map_err(|err| std::io::Error::other(err.to_string()))?;
            backend.send(BackendCmd::SetWindowVisible(true));

            let startup_cfg = AppConfig::load();
            let art_cache = AppConfig::art_cache_dir();
            let _ = sonata_core::auth::ensure_private_dir(&art_cache);
            allow_asset_dir(&handle, &art_cache);
            let downloads_dir = startup_cfg.effective_downloads_dir();
            let _ = sonata_runtime::downloads::ensure_downloads_dir(&downloads_dir);
            allow_asset_dir(&handle, &downloads_dir.join("artwork"));
            for dir in startup_cfg.effective_local_music_dirs() {
                allow_asset_dir(&handle, &dir);
            }
            for profile in sonata_core::providers::servers::load_server_profiles(
                &AppConfig::default_core_paths(),
            )
            .unwrap_or_default()
            {
                if let Some(mount) = profile.local_mount_path {
                    allow_asset_dir(&handle, &mount);
                }
            }

            #[cfg(not(target_os = "linux"))]
            if let Err(err) = setup_tray_icon(
                &handle,
                backend.clone(),
                win_tx.clone(),
                desktop_settings.language,
            ) {
                tracing::warn!(?err, "failed to create system tray icon");
            }

            app.manage(AppState {
                backend: backend.clone(),
                win_tx: win_tx.clone(),
                settings: Mutex::new(desktop_settings.clone()),
                mini_restore_bounds: Mutex::new(None),
                subscribe_task: Mutex::new((0, None)),
            });

            let app_win = handle.clone();
            let backend_win = backend;
            tauri::async_runtime::spawn(async move {
                while let Some(cmd) = win_rx.recv().await {
                    match cmd {
                        UiWindowCmd::ShowWindow => {
                            if let Some(win) = app_win.get_webview_window("main") {
                                let _ = win.show();
                                let _ = win.unminimize();
                                let _ = win.set_focus();
                            }
                            WINDOW_VISIBLE.store(true, Ordering::Relaxed);
                            backend_win.send(BackendCmd::SetWindowVisible(true));
                        }
                        UiWindowCmd::HideWindow => {
                            if let Some(win) = app_win.get_webview_window("main") {
                                let _ = win.hide();
                            }
                            WINDOW_VISIBLE.store(false, Ordering::Relaxed);
                            backend_win.send(BackendCmd::SetWindowVisible(false));
                            trim_allocator_heap();
                        }
                        UiWindowCmd::ToggleWindow => {
                            if let Some(win) = app_win.get_webview_window("main") {
                                let visible = WINDOW_VISIBLE.load(Ordering::Relaxed);
                                if visible {
                                    let _ = win.hide();
                                    WINDOW_VISIBLE.store(false, Ordering::Relaxed);
                                    backend_win.send(BackendCmd::SetWindowVisible(false));
                                    trim_allocator_heap();
                                } else {
                                    let _ = win.show();
                                    let _ = win.unminimize();
                                    let _ = win.set_focus();
                                    WINDOW_VISIBLE.store(true, Ordering::Relaxed);
                                    backend_win.send(BackendCmd::SetWindowVisible(true));
                                }
                            }
                        }
                        UiWindowCmd::QuitApp => {
                            EXPLICIT_QUIT.store(true, Ordering::Release);
                            #[cfg(unix)]
                            cleanup_single_instance_socket();
                            #[cfg(not(target_os = "linux"))]
                            clear_tray_sink();
                            sonata_runtime::config::spawn_hard_exit_watchdog(
                                std::time::Duration::from_millis(2000),
                                || {
                                    #[cfg(unix)]
                                    cleanup_single_instance_socket();
                                    sonata_runtime::media::clear_now_playing();
                                },
                            );
                            let shutdown_handle = backend_win.clone();
                            let _ = tokio::task::spawn_blocking(move || {
                                shutdown_handle.shutdown_sync();
                            })
                            .await;
                            sonata_runtime::config::kill_all_managed_children_now();
                            app_win.exit(0);
                            break;
                        }
                        UiWindowCmd::AllowAssetDir(dir) => {
                            allow_asset_dir(&app_win, &dir);
                        }
                        UiWindowCmd::OpenExtensionVerification { ext_id, auth_url } => {
                            open_extension_verification_window(
                                &app_win,
                                backend_win.clone(),
                                ext_id,
                                auth_url,
                            );
                        }
                    }
                }
            });

            Ok(())
        })
        .build(tauri::generate_context!())?;

    app.run(|app_handle, event| match event {
        #[cfg(target_os = "macos")]
        RunEvent::Reopen { .. } => {
            if let Some(win) = app_handle.get_webview_window("main") {
                let _ = win.show();
                let _ = win.unminimize();
                let _ = win.set_focus();
            }
            WINDOW_VISIBLE.store(true, Ordering::Relaxed);
            if let Some(state) = app_handle.try_state::<AppState>() {
                state.backend.send(BackendCmd::SetWindowVisible(true));
            }
        }
        RunEvent::ExitRequested { api, .. } => {
            #[cfg(target_os = "macos")]
            {
                // On macOS, Cmd+Q / Dock Quit emits ExitRequested while closing the window via
                // the red traffic-light button already hides to tray/Dock in CloseRequested.
                let _ = api;
                EXPLICIT_QUIT.store(true, Ordering::Release);
            }
            #[cfg(not(target_os = "macos"))]
            if !EXPLICIT_QUIT.load(Ordering::Acquire) && crate::integrations::tray::is_tray_active()
            {
                api.prevent_exit();
            }
        }
        RunEvent::Exit => {
            EXPLICIT_QUIT.store(true, Ordering::Release);
            sonata_runtime::config::mark_process_shutting_down();
            #[cfg(unix)]
            cleanup_single_instance_socket();
            #[cfg(not(target_os = "linux"))]
            clear_tray_sink();
            if let Some(state) = app_handle.try_state::<AppState>() {
                state.backend.shutdown_sync();
            }
            sonata_runtime::media::clear_now_playing();
            sonata_runtime::config::kill_all_managed_children_now();
        }
        _ => {}
    });

    Ok(())
}

#[cfg(unix)]
static SINGLE_INSTANCE_SOCK: std::sync::OnceLock<std::path::PathBuf> = std::sync::OnceLock::new();

#[cfg(unix)]
struct SingleInstanceGuard {
    path: std::path::PathBuf,
}

#[cfg(unix)]
impl Drop for SingleInstanceGuard {
    fn drop(&mut self) {
        let _ = std::fs::remove_file(&self.path);
    }
}

#[cfg(any(unix, windows))]
enum SingleInstanceStatus {
    Primary(SingleInstanceGuard),
    DelegatedToExisting,
}

#[cfg(windows)]
struct SingleInstanceGuard {
    _task: Option<tokio::task::JoinHandle<()>>,
}

#[cfg(windows)]
impl Drop for SingleInstanceGuard {
    fn drop(&mut self) {
        if let Some(task) = self._task.take() {
            task.abort();
        }
    }
}

#[cfg(windows)]
fn default_windows_single_instance_pipe_name() -> String {
    let user = std::env::var("USERNAME").unwrap_or_else(|_| "user".into());
    let safe_user: String = user
        .chars()
        .filter(|c| c.is_ascii_alphanumeric() || *c == '-' || *c == '_')
        .take(32)
        .collect();
    let suffix = if safe_user.is_empty() {
        "user"
    } else {
        safe_user.as_str()
    };
    format!(r"\\.\pipe\sonata-desktop-single-instance-{suffix}")
}

#[cfg(windows)]
async fn acquire_windows_single_instance(
    win_tx: mpsc::UnboundedSender<UiWindowCmd>,
) -> SingleInstanceStatus {
    use tokio::io::{AsyncReadExt as _, AsyncWriteExt as _};
    use tokio::net::windows::named_pipe::{ClientOptions, ServerOptions};

    let pipe_name = default_windows_single_instance_pipe_name();
    match ServerOptions::new()
        .first_pipe_instance(true)
        .create(&pipe_name)
    {
        Ok(mut server) => {
            let task = tokio::spawn(async move {
                loop {
                    if server.connect().await.is_err() {
                        break;
                    }
                    let mut connected = server;
                    server = match ServerOptions::new().create(&pipe_name) {
                        Ok(next) => next,
                        Err(_) => {
                            let mut req = [0u8; 8];
                            let _ = tokio::time::timeout(
                                std::time::Duration::from_millis(200),
                                connected.read(&mut req),
                            )
                            .await;
                            let _ = connected.write_all(b"ok\n").await;
                            let _ = connected.flush().await;
                            let _ = win_tx.send(UiWindowCmd::ShowWindow);
                            break;
                        }
                    };
                    let mut req = [0u8; 8];
                    let _ = tokio::time::timeout(
                        std::time::Duration::from_millis(200),
                        connected.read(&mut req),
                    )
                    .await;
                    let _ = connected.write_all(b"ok\n").await;
                    let _ = connected.flush().await;
                    let _ = win_tx.send(UiWindowCmd::ShowWindow);
                }
            });
            SingleInstanceStatus::Primary(SingleInstanceGuard { _task: Some(task) })
        }
        Err(_) => {
            for _ in 0..5 {
                if let Ok(mut client) = ClientOptions::new().open(&pipe_name) {
                    let delegated =
                        tokio::time::timeout(std::time::Duration::from_millis(500), async {
                            client.write_all(b"show\n").await.ok()?;
                            client.flush().await.ok()?;
                            let mut ack = [0u8; 8];
                            let n = client.read(&mut ack).await.ok()?;
                            ack[..n].starts_with(b"ok").then_some(())
                        })
                        .await
                        .ok()
                        .flatten()
                        .is_some();
                    if delegated {
                        return SingleInstanceStatus::DelegatedToExisting;
                    }
                    break;
                }
                tokio::time::sleep(std::time::Duration::from_millis(40)).await;
            }
            SingleInstanceStatus::Primary(SingleInstanceGuard { _task: None })
        }
    }
}

#[cfg(unix)]
fn cleanup_single_instance_socket() {
    if let Some(path) = SINGLE_INSTANCE_SOCK.get() {
        let _ = std::fs::remove_file(path);
    }
}

#[cfg(unix)]
fn default_single_instance_socket_path() -> std::path::PathBuf {
    const MAX_UNIX_SOCK_BYTES: usize = 100;
    if let Some(dir) = std::env::var_os("XDG_RUNTIME_DIR").filter(|v| !v.is_empty()) {
        let candidate = std::path::PathBuf::from(dir).join("sonata-desktop-single-instance.sock");
        if candidate.as_os_str().len() <= MAX_UNIX_SOCK_BYTES {
            return candidate;
        }
    }
    let user = std::env::var("USER").unwrap_or_else(|_| "user".into());
    let safe_user: String = user
        .chars()
        .filter(|c| c.is_ascii_alphanumeric() || *c == '-' || *c == '_')
        .take(24)
        .collect();
    let suffix = if safe_user.is_empty() {
        "user"
    } else {
        safe_user.as_str()
    };
    let candidate = std::env::temp_dir().join(format!("sonata-desktop-{suffix}.sock"));
    if candidate.as_os_str().len() <= MAX_UNIX_SOCK_BYTES {
        candidate
    } else {
        // Keep well below macOS's 104-byte sockaddr_un.sun_path limit.
        std::path::PathBuf::from(format!("/tmp/snt-desk-{suffix}.sock"))
    }
}

#[cfg(unix)]
fn acquire_single_instance(win_tx: mpsc::UnboundedSender<UiWindowCmd>) -> SingleInstanceStatus {
    let path = default_single_instance_socket_path();
    let status = acquire_single_instance_at(&path, win_tx);
    if matches!(status, SingleInstanceStatus::Primary(_)) {
        let _ = SINGLE_INSTANCE_SOCK.set(path);
    }
    status
}

#[cfg(unix)]
fn acquire_single_instance_at(
    path: &std::path::Path,
    win_tx: mpsc::UnboundedSender<UiWindowCmd>,
) -> SingleInstanceStatus {
    use std::io::{Read as _, Write as _};
    use std::os::unix::fs::PermissionsExt as _;
    use std::os::unix::net::{UnixListener, UnixStream};

    if let Ok(mut stream) = UnixStream::connect(path) {
        let _ = stream.set_write_timeout(Some(std::time::Duration::from_millis(500)));
        let _ = stream.set_read_timeout(Some(std::time::Duration::from_millis(500)));
        if stream.write_all(b"show\n").is_ok() && stream.flush().is_ok() {
            let mut ack = [0u8; 8];
            if let Ok(n) = stream.read(&mut ack) {
                if ack[..n].starts_with(b"ok") {
                    return SingleInstanceStatus::DelegatedToExisting;
                }
            }
        }
        // Existing listener failed to acknowledge within 500ms (hung instance); replace socket.
    }

    let _ = std::fs::remove_file(path);
    match UnixListener::bind(path) {
        Ok(listener) => {
            let _ = std::fs::set_permissions(path, std::fs::Permissions::from_mode(0o600));
            let _ = std::thread::Builder::new()
                .name("sonata-single-instance".into())
                .spawn(move || {
                    for mut conn in listener.incoming().flatten() {
                        let _ = conn.set_write_timeout(Some(std::time::Duration::from_millis(250)));
                        let _ = conn.write_all(b"ok\n");
                        let _ = conn.flush();
                        let _ = win_tx.send(UiWindowCmd::ShowWindow);
                    }
                });
            SingleInstanceStatus::Primary(SingleInstanceGuard {
                path: path.to_path_buf(),
            })
        }
        Err(_) => SingleInstanceStatus::Primary(SingleInstanceGuard {
            path: std::path::PathBuf::new(),
        }),
    }
}

#[cfg(test)]
mod tests {
    #[cfg(unix)]
    #[test]
    fn single_instance_socket_delegates_second_launch_to_existing_window() {
        let sock = std::env::temp_dir().join(format!(
            "sonata-single-inst-test-{}.sock",
            std::process::id()
        ));
        let _ = std::fs::remove_file(&sock);
        let (tx1, mut rx1) = tokio::sync::mpsc::unbounded_channel();
        let first = super::acquire_single_instance_at(&sock, tx1);
        assert!(matches!(first, super::SingleInstanceStatus::Primary(_)));

        let (tx2, _rx2) = tokio::sync::mpsc::unbounded_channel();
        let second = super::acquire_single_instance_at(&sock, tx2);
        assert!(matches!(
            second,
            super::SingleInstanceStatus::DelegatedToExisting
        ));

        let received = std::thread::spawn(move || {
            let start = std::time::Instant::now();
            while start.elapsed() < std::time::Duration::from_secs(2) {
                if let Ok(cmd) = rx1.try_recv() {
                    return matches!(cmd, super::UiWindowCmd::ShowWindow);
                }
                std::thread::sleep(std::time::Duration::from_millis(10));
            }
            false
        })
        .join()
        .expect("receiver thread");
        assert!(received);
        drop(first);
        assert!(!sock.exists());
    }

    #[cfg(unix)]
    #[test]
    fn single_instance_takes_over_unresponsive_hung_socket() {
        use std::os::unix::net::UnixListener;

        let sock = std::env::temp_dir().join(format!(
            "sonata-single-inst-hung-{}.sock",
            std::process::id()
        ));
        let _ = std::fs::remove_file(&sock);
        // Bind a listener that never accepts/ACKs (simulating a frozen previous instance).
        let _hung_listener = UnixListener::bind(&sock).expect("bind hung listener");

        let (tx, _rx) = tokio::sync::mpsc::unbounded_channel();
        let status = super::acquire_single_instance_at(&sock, tx);
        assert!(matches!(status, super::SingleInstanceStatus::Primary(_)));
        drop(status);
        assert!(!sock.exists());
    }

    #[test]
    fn tauri_asset_protocol_scope_excludes_broad_user_directories() {
        let conf: serde_json::Value = serde_json::from_str(include_str!("../tauri.conf.json"))
            .expect("valid tauri.conf.json");
        let scope = conf["app"]["security"]["assetProtocol"]["scope"]
            .as_array()
            .expect("assetProtocol.scope array");
        let entries: Vec<&str> = scope.iter().filter_map(|v| v.as_str()).collect();
        for forbidden in [
            "$CACHE/**",
            "$APPCACHE/**",
            "$DATA/**",
            "$APPDATA/**",
            "$HOME/.cache/sonata/**",
        ] {
            assert!(
                !entries.contains(&forbidden),
                "broad scope entry `{forbidden}` must not be exposed"
            );
        }
        assert!(entries.contains(&"$CACHE/sonata/art/**"));
    }

    #[test]
    fn tauri_main_window_starts_hidden_and_frameless() {
        let conf: serde_json::Value = serde_json::from_str(include_str!("../tauri.conf.json"))
            .expect("valid tauri.conf.json");
        let windows = conf["app"]["windows"]
            .as_array()
            .expect("app.windows array");
        let main = windows
            .iter()
            .find(|w| w["label"].as_str() == Some("main"))
            .expect("main window config");
        assert_eq!(main["decorations"].as_bool(), Some(false));
        assert_eq!(main["visible"].as_bool(), Some(false));
    }

    #[test]
    fn asset_scope_validator_rejects_broad_roots_and_allows_art_cache_and_music_subdirs() {
        use super::is_safe_asset_scope_dir;
        let art_cache = sonata_runtime::config::AppConfig::art_cache_dir();
        let downloads_root = sonata_runtime::config::AppConfig::default_downloads_dir();
        let downloads_art = downloads_root.join("artwork");
        assert!(
            is_safe_asset_scope_dir(std::path::Path::new("/"), &art_cache, &downloads_art)
                .is_none()
        );
        if let Some(home) = dirs::home_dir() {
            assert!(is_safe_asset_scope_dir(&home, &art_cache, &downloads_art).is_none());
        }
        if let Some(cfg) = dirs::config_dir() {
            assert!(is_safe_asset_scope_dir(&cfg, &art_cache, &downloads_art).is_none());
        }
        if let Some(cache) = dirs::cache_dir() {
            assert!(is_safe_asset_scope_dir(&cache, &art_cache, &downloads_art).is_none());
        }
        if let Some(data_local) = dirs::data_local_dir() {
            assert!(is_safe_asset_scope_dir(&data_local, &art_cache, &downloads_art).is_none());
        }
        if downloads_root.is_dir() {
            assert!(
                is_safe_asset_scope_dir(&downloads_root, &art_cache, &downloads_art).is_none(),
                "parent downloads dir containing downloads.db must remain rejected"
            );
        }
        let nanos = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0);
        let temp_art =
            std::env::temp_dir().join(format!("sonata_scope_art_{}_{}", std::process::id(), nanos));
        let temp_music = std::env::temp_dir().join(format!(
            "sonata_scope_music_{}_{}",
            std::process::id(),
            nanos
        ));
        let temp_dl_art = std::env::temp_dir().join(format!(
            "sonata_scope_dl_{}_{}/artwork",
            std::process::id(),
            nanos
        ));
        std::fs::create_dir_all(&temp_art).expect("mkdir art");
        std::fs::create_dir_all(&temp_music).expect("mkdir music");
        std::fs::create_dir_all(&temp_dl_art).expect("mkdir dl art");
        assert!(is_safe_asset_scope_dir(&temp_art, &temp_art, &temp_dl_art).is_some());
        assert!(is_safe_asset_scope_dir(&temp_music, &temp_art, &temp_dl_art).is_some());
        assert!(is_safe_asset_scope_dir(&temp_dl_art, &temp_art, &temp_dl_art).is_some());

        let fake_home = std::env::temp_dir().join(format!(
            "sonata_scope_home_{}_{}",
            std::process::id(),
            nanos
        ));
        let ssh_dir = fake_home.join(".ssh");
        let hidden_nested = fake_home.join("Music").join(".secret");
        let home_art = fake_home.join(".cache").join("sonata").join("art");
        let home_dl_art = fake_home
            .join(".local")
            .join("share")
            .join("sonata")
            .join("downloads")
            .join("artwork");
        std::fs::create_dir_all(&ssh_dir).expect("mkdir .ssh");
        std::fs::create_dir_all(&hidden_nested).expect("mkdir hidden_nested");
        std::fs::create_dir_all(&home_art).expect("mkdir home_art");
        std::fs::create_dir_all(&home_dl_art).expect("mkdir home_dl_art");
        assert!(super::is_safe_asset_scope_dir_with_home(
            &ssh_dir,
            Some(&fake_home),
            &home_art,
            &home_dl_art
        )
        .is_none());
        assert!(super::is_safe_asset_scope_dir_with_home(
            &hidden_nested,
            Some(&fake_home),
            &home_art,
            &home_dl_art
        )
        .is_none());
        assert!(super::is_safe_asset_scope_dir_with_home(
            &home_art,
            Some(&fake_home),
            &home_art,
            &home_dl_art
        )
        .is_some());
        assert!(super::is_safe_asset_scope_dir_with_home(
            &home_dl_art,
            Some(&fake_home),
            &home_art,
            &home_dl_art
        )
        .is_some());
        assert!(super::is_forbidden_windows_root(std::path::Path::new(
            "C:\\Windows\\System32"
        )));
        assert!(super::is_forbidden_windows_root(std::path::Path::new(
            "C:\\Users"
        )));
        assert!(super::is_forbidden_windows_root(std::path::Path::new(
            "D:\\Windows\\System32"
        )));
        assert!(super::is_forbidden_windows_root(std::path::Path::new(
            "E:\\Program Files\\Sonata"
        )));
        assert!(!super::is_forbidden_windows_root(std::path::Path::new(
            "C:\\Users\\Alice\\Music"
        )));

        let _ = std::fs::remove_dir_all(&fake_home);
        let _ = std::fs::remove_dir_all(&temp_art);
        let _ = std::fs::remove_dir_all(&temp_music);
        if let Some(parent) = temp_dl_art.parent() {
            let _ = std::fs::remove_dir_all(parent);
        }
    }
}
