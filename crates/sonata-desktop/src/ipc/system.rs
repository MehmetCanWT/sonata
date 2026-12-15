//! Window chrome controls, mini-player bounds restoration, and platform/WM queries for IPC.
//!
//! 1. **Tiling WM Detection**: Hides redundant titlebar window controls on Hyprland, Sway,
//!    and other Linux tiling WMs as well as macOS native traffic-light chrome.
//! 2. **Window Lifecycle**: Implements minimize, maximize toggle, close-to-tray, dragging,
//!    fullscreen toggle, and mini-player HiDPI bounds capture/restoration.

use crate::backend::UiWindowCmd;
use crate::ipc::AppState;
use tauri::{AppHandle, Manager, State};

pub(crate) const MINI_WINDOW_WIDTH: f64 = 392.0;
pub(crate) const MINI_WINDOW_HEIGHT: f64 = 132.0;
pub(crate) const MINI_WINDOW_MIN_WIDTH: f64 = 340.0;
pub(crate) const MINI_WINDOW_MIN_HEIGHT: f64 = 118.0;
pub(crate) const FULL_WINDOW_MIN_WIDTH: f64 = 780.0;
pub(crate) const FULL_WINDOW_MIN_HEIGHT: f64 = 540.0;
pub(crate) const FULL_WINDOW_DEFAULT_WIDTH: f64 = 1280.0;
pub(crate) const FULL_WINDOW_DEFAULT_HEIGHT: f64 = 820.0;

#[derive(Debug, Clone, Copy, PartialEq)]
pub(crate) struct SavedWindowBounds {
    pub width: f64,
    pub height: f64,
    pub x: Option<i32>,
    pub y: Option<i32>,
    pub maximized: bool,
}

#[tauri::command]
pub(crate) fn get_platform() -> &'static str {
    std::env::consts::OS
}

#[cfg(any(target_os = "linux", test))]
#[allow(clippy::too_many_arguments)]
pub(crate) fn is_tiling_wm_env(
    hyprland_sig: Option<&str>,
    sway_sock: Option<&str>,
    i3_sock: Option<&str>,
    niri_sock: Option<&str>,
    umbriel_sock: Option<&str>,
    xdg_current_desktop: Option<&str>,
    xdg_session_desktop: Option<&str>,
    desktop_session: Option<&str>,
) -> bool {
    const TILING_WMS: [&str; 13] = [
        "hyprland",
        "sway",
        "i3",
        "niri",
        "umbriel",
        "river",
        "bspwm",
        "dwm",
        "awesome",
        "qtile",
        "xmonad",
        "herbstluftwm",
        "leftwm",
    ];
    if [hyprland_sig, sway_sock, i3_sock, niri_sock, umbriel_sock]
        .into_iter()
        .flatten()
        .any(|v| !v.trim().is_empty())
    {
        return true;
    }
    [xdg_current_desktop, xdg_session_desktop, desktop_session]
        .into_iter()
        .flatten()
        .flat_map(|v| v.split(':'))
        .map(|token| token.trim().to_ascii_lowercase())
        .any(|token| TILING_WMS.contains(&token.as_str()))
}

#[cfg(target_os = "linux")]
fn is_tiling_wm() -> bool {
    let var = |key: &str| std::env::var(key).ok();
    is_tiling_wm_env(
        var("HYPRLAND_INSTANCE_SIGNATURE").as_deref(),
        var("SWAYSOCK").as_deref(),
        var("I3SOCK").as_deref(),
        var("NIRI_SOCKET").as_deref(),
        var("UMBRIEL_SOCKET").as_deref(),
        var("XDG_CURRENT_DESKTOP").as_deref(),
        var("XDG_SESSION_DESKTOP").as_deref(),
        var("DESKTOP_SESSION").as_deref(),
    )
}

#[tauri::command]
pub(crate) fn should_show_window_controls() -> bool {
    #[cfg(target_os = "macos")]
    {
        false
    }
    #[cfg(target_os = "linux")]
    {
        !is_tiling_wm()
    }
    #[cfg(not(any(target_os = "macos", target_os = "linux")))]
    {
        true
    }
}

#[tauri::command]
pub(crate) fn window_minimize(app: AppHandle) -> Result<(), String> {
    if let Some(win) = app.get_webview_window("main") {
        win.minimize().map_err(|e| e.to_string())?;
    }
    Ok(())
}

#[tauri::command]
pub(crate) fn window_toggle_maximize(app: AppHandle) -> Result<(), String> {
    if let Some(win) = app.get_webview_window("main") {
        if win.is_maximized().unwrap_or(false) {
            win.unmaximize().map_err(|e| e.to_string())?;
        } else {
            win.maximize().map_err(|e| e.to_string())?;
        }
    }
    Ok(())
}

#[tauri::command]
pub(crate) fn window_close(state: State<'_, AppState>) -> Result<(), String> {
    if crate::integrations::tray::is_tray_active() {
        let _ = state.win_tx.send(UiWindowCmd::HideWindow);
    } else {
        let _ = state.win_tx.send(UiWindowCmd::QuitApp);
    }
    Ok(())
}

#[tauri::command]
pub(crate) fn window_start_dragging(app: AppHandle) -> Result<(), String> {
    if let Some(win) = app.get_webview_window("main") {
        win.start_dragging().map_err(|e| e.to_string())?;
    }
    Ok(())
}

#[tauri::command]
pub(crate) fn window_toggle_fullscreen(
    app: AppHandle,
    enabled: Option<bool>,
) -> Result<bool, String> {
    if let Some(win) = app.get_webview_window("main") {
        let current = win.is_fullscreen().unwrap_or(false);
        let next = enabled.unwrap_or(!current);
        if next != current {
            win.set_fullscreen(next).map_err(|e| e.to_string())?;
        }
        return Ok(next);
    }
    Ok(false)
}

pub(crate) fn compute_saved_window_bounds(
    physical_size: Option<(u32, u32)>,
    scale_factor: Option<f64>,
    outer_position: Option<(i32, i32)>,
    maximized: bool,
) -> SavedWindowBounds {
    let scale = scale_factor
        .filter(|s| s.is_finite() && *s > 0.0)
        .unwrap_or(1.0);
    let (width, height) = physical_size
        .map(|(w, h)| {
            (
                (f64::from(w) / scale).max(FULL_WINDOW_MIN_WIDTH),
                (f64::from(h) / scale).max(FULL_WINDOW_MIN_HEIGHT),
            )
        })
        .unwrap_or((FULL_WINDOW_DEFAULT_WIDTH, FULL_WINDOW_DEFAULT_HEIGHT));
    SavedWindowBounds {
        width,
        height,
        x: outer_position.map(|(x, _)| x),
        y: outer_position.map(|(_, y)| y),
        maximized,
    }
}

pub(crate) fn resolve_restore_window_bounds(
    saved: Option<SavedWindowBounds>,
) -> (f64, f64, Option<(i32, i32)>, bool) {
    match saved {
        Some(bounds) => (
            bounds.width.max(FULL_WINDOW_MIN_WIDTH),
            bounds.height.max(FULL_WINDOW_MIN_HEIGHT),
            bounds.x.zip(bounds.y),
            bounds.maximized,
        ),
        None => (
            FULL_WINDOW_DEFAULT_WIDTH,
            FULL_WINDOW_DEFAULT_HEIGHT,
            None,
            false,
        ),
    }
}

#[tauri::command]
pub(crate) fn window_set_mini_mode(
    app: AppHandle,
    state: State<'_, AppState>,
    enabled: bool,
) -> Result<bool, String> {
    let Some(win) = app.get_webview_window("main") else {
        return Ok(false);
    };

    if enabled {
        if win.is_fullscreen().unwrap_or(false) {
            win.set_fullscreen(false).map_err(|e| e.to_string())?;
        }
        let was_maximized = win.is_maximized().unwrap_or(false);
        let captured_size = win.inner_size().ok().map(|s| (s.width, s.height));
        let captured_scale = win.scale_factor().ok();
        let captured_pos = win.outer_position().ok().map(|p| (p.x, p.y));
        if was_maximized {
            win.unmaximize().map_err(|e| e.to_string())?;
        }
        {
            let mut guard = state
                .mini_restore_bounds
                .lock()
                .map_err(|_| "window bounds lock poisoned".to_string())?;
            if guard.is_none() {
                *guard = Some(compute_saved_window_bounds(
                    captured_size,
                    captured_scale,
                    captured_pos,
                    was_maximized,
                ));
            }
        }
        win.set_min_size(Some(tauri::Size::Logical(tauri::LogicalSize::new(
            MINI_WINDOW_MIN_WIDTH,
            MINI_WINDOW_MIN_HEIGHT,
        ))))
        .map_err(|e| e.to_string())?;
        win.set_size(tauri::Size::Logical(tauri::LogicalSize::new(
            MINI_WINDOW_WIDTH,
            MINI_WINDOW_HEIGHT,
        )))
        .map_err(|e| e.to_string())?;
        win.set_always_on_top(true).map_err(|e| e.to_string())?;
        Ok(true)
    } else {
        let saved = {
            let mut guard = state
                .mini_restore_bounds
                .lock()
                .map_err(|_| "window bounds lock poisoned".to_string())?;
            guard.take()
        };
        win.set_always_on_top(false).map_err(|e| e.to_string())?;
        win.set_min_size(Some(tauri::Size::Logical(tauri::LogicalSize::new(
            FULL_WINDOW_MIN_WIDTH,
            FULL_WINDOW_MIN_HEIGHT,
        ))))
        .map_err(|e| e.to_string())?;
        let (width, height, pos, maximized) = resolve_restore_window_bounds(saved);
        win.set_size(tauri::Size::Logical(tauri::LogicalSize::new(width, height)))
            .map_err(|e| e.to_string())?;
        if let Some((x, y)) = pos {
            let _ = win.set_position(tauri::Position::Physical(tauri::PhysicalPosition::new(
                x, y,
            )));
        }
        if maximized {
            win.maximize().map_err(|e| e.to_string())?;
        }
        Ok(false)
    }
}
