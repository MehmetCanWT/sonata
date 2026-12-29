//! Entry point for the Sonata terminal UI.
//!
//! 1. **CLI**: handles `--version` and `--help` before touching the terminal.
//! 2. **Diagnostics**: redirects stderr and initializes persistent telemetry so logs never corrupt the screen.
//! 3. **Terminal Setup**: detects the graphics protocol, enters raw mode and the alternate screen with
//!    mouse capture, and installs a panic hook that restores the terminal.
//! 4. **Runtime Wiring**: creates the `App`, spawns the mpv controller, and connects app and mpv event channels.
//! 5. **Event Loop**: multiplexes input, app events, mpv events, and timer ticks, then shuts down
//!    playback tasks and restores the terminal on exit.

mod app;
mod ext_cli;
mod input;
mod mpris;
mod theme;
mod theme_tui;
mod ui;

use anyhow::Result;
use app::{App, AppEvent};
use crossterm::event::{self, DisableMouseCapture, EnableMouseCapture, Event, KeyEventKind};
use crossterm::execute;
use crossterm::terminal::{
    disable_raw_mode, enable_raw_mode, EnterAlternateScreen, LeaveAlternateScreen,
};
use ratatui::backend::CrosstermBackend;
use ratatui::Terminal;
use ratatui_image::picker::{Picker, ProtocolType};
use sonata_runtime::config::AppConfig;
use sonata_runtime::player::{DualDeckMpvDriver, NoopAudioDriver, PlaybackAudioDriver};
use std::io::{self, Write as _};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use tokio::sync::mpsc;

pub(crate) fn is_inside_tmux() -> bool {
    std::env::var_os("TMUX").is_some_and(|v| !v.is_empty())
}

fn parse_tmux_allow_passthrough(raw: &str) -> bool {
    matches!(raw.trim().to_ascii_lowercase().as_str(), "on" | "all")
}

fn tmux_query_stdout(args: &[&str]) -> Option<String> {
    let mut cmd = std::process::Command::new("tmux");
    sonata_runtime::config::configure_background_std_command(&mut cmd);
    cmd.args(args)
        .stdin(std::process::Stdio::null())
        .stdout(std::process::Stdio::piped())
        .stderr(std::process::Stdio::null());
    let mut child = cmd.spawn().ok()?;
    let deadline = std::time::Instant::now() + std::time::Duration::from_millis(800);
    let exited_ok = loop {
        match child.try_wait() {
            Ok(Some(status)) => break status.success(),
            Ok(None) if std::time::Instant::now() < deadline => {
                std::thread::sleep(std::time::Duration::from_millis(2));
            }
            _ => {
                let _ = child.kill();
                let _ = child.wait();
                break false;
            }
        }
    };
    if !exited_ok {
        return None;
    }
    let mut buf = Vec::new();
    if let Some(mut stdout) = child.stdout.take() {
        let _ = io::Read::read_to_end(&mut stdout, &mut buf);
    }
    let text = String::from_utf8_lossy(&buf).trim().to_string();
    (!text.is_empty()).then_some(text)
}

fn tmux_allows_passthrough() -> bool {
    if let Some(val) = tmux_query_stdout(&["display-message", "-p", "#{allow-passthrough}"]) {
        return parse_tmux_allow_passthrough(&val);
    }
    for args in [
        &["show-options", "-pv", "allow-passthrough"][..],
        &["show-options", "-wv", "allow-passthrough"][..],
        &["show-options", "-gv", "allow-passthrough"][..],
    ] {
        if let Some(trimmed) = tmux_query_stdout(args) {
            return parse_tmux_allow_passthrough(&trimmed);
        }
    }
    false
}

/// Wraps a raw Kitty APC escape sequence (`\x1b_G...\x1b\\`) in a tmux DCS passthrough
/// envelope (`\x1bPtmux;...\x1b\\`) with every inner ESC byte doubled.
pub(crate) fn wrap_tmux_passthrough(apc: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(apc.len() + 16);
    out.extend_from_slice(b"\x1bPtmux;");
    for &b in apc {
        if b == 0x1b {
            out.push(0x1b);
        }
        out.push(b);
    }
    out.extend_from_slice(b"\x1b\\");
    out
}

/// Writes a Kitty graphics APC command, wrapping it in tmux DCS passthrough when running inside tmux.
pub(crate) fn write_kitty_apc(out: &mut impl io::Write, apc: &[u8]) -> io::Result<()> {
    if is_inside_tmux() {
        out.write_all(&wrap_tmux_passthrough(apc))
    } else {
        out.write_all(apc)
    }
}

#[cfg(unix)]
fn stdout_is_writable() -> bool {
    let mut pfd = libc::pollfd {
        fd: libc::STDOUT_FILENO,
        events: libc::POLLOUT,
        revents: 0,
    };
    // SAFETY: `pfd` is a valid stack `pollfd` with count 1 and 0ms timeout.
    let rc = unsafe { libc::poll(&mut pfd, 1, 0) };
    rc > 0
        && (pfd.revents & libc::POLLOUT) != 0
        && (pfd.revents & (libc::POLLERR | libc::POLLHUP | libc::POLLNVAL)) == 0
}

#[cfg(not(unix))]
fn stdout_is_writable() -> bool {
    true
}

fn restore_terminal_state(clear_kitty: bool) {
    let _ = disable_raw_mode();
    if !stdout_is_writable() {
        return;
    }
    let mut stdout = io::stdout();
    if clear_kitty {
        let _ =
            ui::kitty::write_delete_sonata_images(&mut stdout, ui::kitty::MAX_KITTY_MOTION_FRAMES);
        let _ = stdout.flush();
    }
    let _ = execute!(
        stdout,
        LeaveAlternateScreen,
        DisableMouseCapture,
        crossterm::cursor::Show
    );
}

struct TerminalGuard {
    terminal: Terminal<CrosstermBackend<io::Stdout>>,
    clear_kitty: bool,
    restored: bool,
}

impl TerminalGuard {
    fn enter(clear_kitty: bool) -> Result<Self> {
        enable_raw_mode()?;
        let mut stdout = io::stdout();
        if let Err(err) = execute!(stdout, EnterAlternateScreen, EnableMouseCapture) {
            restore_terminal_state(clear_kitty);
            return Err(err.into());
        }
        let backend = CrosstermBackend::new(stdout);
        let mut terminal = match Terminal::new(backend) {
            Ok(term) => term,
            Err(err) => {
                restore_terminal_state(clear_kitty);
                return Err(err.into());
            }
        };
        if let Err(err) = terminal.clear() {
            restore_terminal_state(clear_kitty);
            return Err(err.into());
        }
        Ok(Self {
            terminal,
            clear_kitty,
            restored: false,
        })
    }

    fn terminal_mut(&mut self) -> &mut Terminal<CrosstermBackend<io::Stdout>> {
        &mut self.terminal
    }

    fn restore(&mut self) {
        if self.restored {
            return;
        }
        self.restored = true;
        restore_terminal_state(self.clear_kitty);
    }
}

impl Drop for TerminalGuard {
    fn drop(&mut self) {
        self.restore();
    }
}

struct InputThreadGuard {
    shutdown: Arc<AtomicBool>,
    handle: Option<std::thread::JoinHandle<()>>,
}

impl InputThreadGuard {
    fn signal_shutdown(&self) {
        self.shutdown.store(true, Ordering::Relaxed);
    }

    fn detach(&mut self) {
        self.shutdown.store(true, Ordering::Relaxed);
        let _ = self.handle.take();
    }

    fn shutdown_and_join(&mut self) {
        self.shutdown.store(true, Ordering::Relaxed);
        if let Some(handle) = self.handle.take() {
            // Bounded wait: crossterm::event::read can spin indefinitely on a deleted PTY;
            // never deadlock process shutdown or prevent mpv cleanup.
            let deadline = std::time::Instant::now() + std::time::Duration::from_millis(150);
            while !handle.is_finished() && std::time::Instant::now() < deadline {
                std::thread::sleep(std::time::Duration::from_millis(10));
            }
            if handle.is_finished() {
                let _ = handle.join();
            }
        }
    }
}

impl Drop for InputThreadGuard {
    fn drop(&mut self) {
        self.shutdown_and_join();
    }
}

#[cfg(unix)]
fn redirect_tui_diagnostics() -> io::Result<()> {
    use sonata_core::auth::ensure_private_dir;
    use std::fs::{self, OpenOptions};
    use std::os::fd::AsRawFd;
    use std::os::unix::fs::{OpenOptionsExt as _, PermissionsExt as _};

    const MAX_LOG_BYTES: u64 = 2 * 1024 * 1024;

    let cache_dir = AppConfig::cache_dir();
    let _ = ensure_private_dir(&cache_dir);
    let log_path = cache_dir.join("sonata-tui.log");
    let truncate = fs::metadata(&log_path).is_ok_and(|metadata| metadata.len() > MAX_LOG_BYTES);
    let mut options = OpenOptions::new();
    options.create(true).write(true).mode(0o600);
    if truncate {
        options.truncate(true);
    } else {
        options.append(true);
    }
    let log_file = options
        .open(&log_path)
        .or_else(|_| OpenOptions::new().write(true).open("/dev/null"))?;
    let _ = fs::set_permissions(&log_path, fs::Permissions::from_mode(0o600));

    // Keep async diagnostics out of the terminal's alternate screen.
    // SAFETY: both descriptors are valid for this call. `dup2` duplicates the open
    // file descriptor before `log_file` is dropped, and STDERR_FILENO is process-owned.
    let result = unsafe { libc::dup2(log_file.as_raw_fd(), libc::STDERR_FILENO) };
    if result == -1 {
        Err(io::Error::last_os_error())
    } else {
        Ok(())
    }
}

#[cfg(not(unix))]
fn redirect_tui_diagnostics() -> io::Result<()> {
    Ok(())
}

#[derive(Clone, Copy)]
struct TerminalEnv<'a> {
    term: &'a str,
    term_program: &'a str,
    has_kitty_window_id: bool,
    has_ghostty_resources: bool,
    has_wezterm_env: bool,
    has_konsole_version: bool,
}

fn fallback_protocol_for_env(env: TerminalEnv<'_>) -> Option<ProtocolType> {
    let term_lower = env.term.to_ascii_lowercase();
    let prog_lower = env.term_program.to_ascii_lowercase();
    if term_lower.contains("ghostty")
        || prog_lower.contains("ghostty")
        || env.has_ghostty_resources
        || term_lower.contains("kitty")
        || env.has_kitty_window_id
        || env.has_konsole_version
    {
        Some(ProtocolType::Kitty)
    } else if prog_lower.contains("iterm")
        || term_lower.contains("iterm")
        || prog_lower.contains("wezterm")
        || term_lower.contains("wezterm")
        || env.has_wezterm_env
    {
        Some(ProtocolType::Iterm2)
    } else if term_lower.starts_with("foot") {
        Some(ProtocolType::Sixel)
    } else {
        None
    }
}

fn resolve_picker_protocol(
    detected: ProtocolType,
    env: TerminalEnv<'_>,
    in_tmux: bool,
    tmux_passthrough: bool,
) -> ProtocolType {
    if in_tmux && !tmux_passthrough {
        // Without tmux `allow-passthrough on|all`, tmux silently drops Kitty APC graphics sequences.
        // Fall back to Halfblocks instead of leaving a blank artwork frame.
        return if detected == ProtocolType::Kitty {
            ProtocolType::Halfblocks
        } else {
            detected
        };
    }
    if detected == ProtocolType::Halfblocks {
        if let Some(proto) = fallback_protocol_for_env(env) {
            return proto;
        }
    }
    detected
}

#[expect(
    deprecated,
    reason = "tmux stdio query falls back to hardcoded 8x16; TIOCGWINSZ provides real cell pixel ratio"
)]
pub(crate) fn picker_from_font_size(size: (u16, u16)) -> Picker {
    Picker::from_fontsize(size.into())
}

fn detect_picker() -> Picker {
    let mut picker = Picker::from_query_stdio().unwrap_or_else(|_| {
        ui::kitty::query_tty_font_size()
            .map(picker_from_font_size)
            .unwrap_or_else(Picker::halfblocks)
    });
    let term = std::env::var("TERM").unwrap_or_default();
    let prog = std::env::var("TERM_PROGRAM")
        .ok()
        .filter(|s| !s.is_empty())
        .or_else(|| std::env::var("LC_TERMINAL").ok())
        .unwrap_or_default();
    let has_kitty = std::env::var_os("KITTY_WINDOW_ID").is_some_and(|v| !v.is_empty());
    let has_ghostty = std::env::var_os("GHOSTTY_RESOURCES_DIR").is_some_and(|v| !v.is_empty());
    let has_wezterm = std::env::var_os("WEZTERM_PANE").is_some_and(|v| !v.is_empty())
        || std::env::var_os("WEZTERM_EXECUTABLE").is_some_and(|v| !v.is_empty());
    let has_konsole = std::env::var_os("KONSOLE_VERSION").is_some_and(|v| !v.is_empty());
    let in_tmux = is_inside_tmux();
    let tmux_passthrough = in_tmux && tmux_allows_passthrough();
    let resolved = resolve_picker_protocol(
        picker.protocol_type(),
        TerminalEnv {
            term: &term,
            term_program: &prog,
            has_kitty_window_id: has_kitty,
            has_ghostty_resources: has_ghostty,
            has_wezterm_env: has_wezterm,
            has_konsole_version: has_konsole,
        },
        in_tmux,
        tmux_passthrough,
    );
    let font_size = picker.font_size();
    if in_tmux && font_size.width == 8 && font_size.height == 16 {
        if let Some(real_font_size) = ui::kitty::query_tty_font_size() {
            picker = picker_from_font_size(real_font_size);
        }
    }
    picker.set_protocol_type(resolved);
    picker
}

fn print_help() {
    println!(
        "sonata {}\n\
         Fast, modular terminal music player for YouTube Music and Spotify.\n\n\
         USAGE:\n    sonata [OPTIONS]\n\n\
         OPTIONS:\n    -h, --help       Print help information\n    -v, --version    Print version information\n\n\
         CONFIG:\n    Config file:     {}\n    Custom themes:   {}/*.toml",
        env!("CARGO_PKG_VERSION"),
        AppConfig::config_path().display(),
        AppConfig::themes_dir().display()
    );
}

#[cfg(unix)]
fn stdin_has_hangup() -> bool {
    let mut pfd = libc::pollfd {
        fd: libc::STDIN_FILENO,
        events: libc::POLLHUP | libc::POLLERR | libc::POLLNVAL,
        revents: 0,
    };
    // SAFETY: `pfd` is a valid stack-allocated `pollfd` with count 1 and 0ms timeout.
    let rc = unsafe { libc::poll(&mut pfd, 1, 0) };
    if rc > 0 {
        (pfd.revents & (libc::POLLHUP | libc::POLLERR | libc::POLLNVAL)) != 0
    } else {
        rc < 0 && io::Error::last_os_error().raw_os_error() != Some(libc::EINTR)
    }
}

#[cfg(not(unix))]
fn stdin_has_hangup() -> bool {
    false
}

fn draw_frame(term_guard: &mut TerminalGuard, app: &mut App) -> bool {
    if let Err(error) = term_guard.terminal_mut().draw(|f| ui::render(f, app)) {
        tracing::warn!(%error, "terminal draw failed; shutting down TUI");
        app.should_quit = true;
        return false;
    }
    true
}

fn dispatch_term_event(app: &mut App, ev: Event, had_resize: &mut bool) -> bool {
    match ev {
        Event::Key(key) if key.kind == KeyEventKind::Press => {
            input::handle_key(app, key);
            true
        }
        Event::Mouse(mouse) => {
            input::handle_mouse(app, mouse);
            true
        }
        Event::Resize(_, _) => {
            *had_resize = true;
            true
        }
        _ => false,
    }
}

#[tokio::main]
async fn main() -> Result<()> {
    let args: Vec<String> = std::env::args().skip(1).collect();
    if args.first().map(String::as_str) == Some("ext") {
        return ext_cli::run_ext_cli(&args[1..]).await;
    }
    if args.iter().any(|a| a == "-v" || a == "--version") {
        println!("sonata {}", env!("CARGO_PKG_VERSION"));
        return Ok(());
    }
    if args.iter().any(|a| a == "-h" || a == "--help") {
        print_help();
        return Ok(());
    }

    let redirect_error = redirect_tui_diagnostics().err();
    let _telemetry_guard = sonata_runtime::telemetry::init("tui");
    if let Some(error) = redirect_error {
        tracing::warn!(%error, "TUI diagnostic redirection failed");
    }
    let config = AppConfig::load();
    // Query terminal graphics protocol and font metrics before entering alternate screen
    let picker = detect_picker();
    theme::init_terminal_palette();

    let is_kitty = picker.protocol_type() == ProtocolType::Kitty;
    let orig_hook = std::panic::take_hook();
    std::panic::set_hook(Box::new(move |info| {
        restore_terminal_state(is_kitty);
        tracing::error!(%info, "sonata TUI panicked");
        orig_hook(info);
    }));

    let mut term_guard = TerminalGuard::enter(is_kitty)?;

    let (app_tx, mut app_rx) = mpsc::unbounded_channel::<AppEvent>();
    let (mpv_tx, mpv_rx) = mpsc::channel(64);

    let preload_cfg = config.clone();
    let preload_paths = AppConfig::default_core_paths();
    let (mpv_res, preloaded_res) = tokio::join!(
        DualDeckMpvDriver::spawn(config.volume, mpv_tx),
        tokio::task::spawn_blocking(move || app::PreloadedAppState::load(
            &preload_cfg,
            &preload_paths
        )),
    );
    let preloaded = match preloaded_res {
        Ok(state) => state,
        Err(error) => {
            tracing::warn!(%error, "parallel preload task failed; loading synchronously");
            app::PreloadedAppState::load(&config, &AppConfig::default_core_paths())
        }
    };
    let (driver, mpv_warning): (Arc<dyn PlaybackAudioDriver>, Option<String>) = match mpv_res {
        Ok(ctrl) => (Arc::new(ctrl), None),
        Err(e) => {
            tracing::error!(error = %e, "mpv failed to start; TUI falling back to NoopAudioDriver");
            let s = sonata_runtime::i18n::strings(config.language);
            (
                Arc::new(NoopAudioDriver),
                Some(format!("{}: {e}", s.warning_label)),
            )
        }
    };

    let (mut app, mut session_rx) = App::new_with_preloaded(
        config.clone(),
        picker,
        app_tx.clone(),
        driver,
        mpv_rx,
        preloaded,
    );
    if let Some(warning) = mpv_warning {
        app.status_line = warning;
    }

    app.start_background_init();
    app.flush_session_commands().await;

    let input_shutdown = Arc::new(AtomicBool::new(false));
    let input_shutdown_flag = Arc::clone(&input_shutdown);
    let (term_tx, mut term_rx) = mpsc::unbounded_channel::<Event>();
    let input_handle = std::thread::Builder::new()
        .name("sonata-tui-input".into())
        .spawn(move || {
            while !input_shutdown_flag.load(Ordering::Relaxed) {
                if stdin_has_hangup() {
                    break;
                }
                match event::poll(std::time::Duration::from_millis(100)) {
                    Ok(true) => match event::read() {
                        Ok(ev) => {
                            if term_tx.send(ev).is_err() {
                                break;
                            }
                        }
                        Err(_) => break,
                    },
                    Ok(false) => {
                        if stdin_has_hangup() {
                            break;
                        }
                    }
                    Err(_) => break,
                }
            }
        })?;
    let mut input_guard = InputThreadGuard {
        shutdown: input_shutdown,
        handle: Some(input_handle),
    };

    let mut fast_tick = tokio::time::interval(std::time::Duration::from_millis(16));
    fast_tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
    let mut lyrics_tick = tokio::time::interval(std::time::Duration::from_millis(90));
    lyrics_tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
    let mut calm_tick = tokio::time::interval(std::time::Duration::from_millis(250));
    calm_tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
    let mut tty_watch_tick = tokio::time::interval(std::time::Duration::from_millis(500));
    tty_watch_tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);

    #[cfg(unix)]
    let mut quit_sig_rx = {
        let (sig_tx, sig_rx) = tokio::sync::watch::channel(false);
        let clear_kitty_on_sig = is_kitty;
        tokio::spawn(async move {
            let Ok(mut sigterm) =
                tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate())
            else {
                return;
            };
            let Ok(mut sighup) =
                tokio::signal::unix::signal(tokio::signal::unix::SignalKind::hangup())
            else {
                return;
            };
            let Ok(mut sigint) =
                tokio::signal::unix::signal(tokio::signal::unix::SignalKind::interrupt())
            else {
                return;
            };
            let mut signaled_once = false;
            loop {
                tokio::select! {
                    _ = sigterm.recv() => {}
                    _ = sighup.recv() => {}
                    _ = sigint.recv() => {}
                }
                sonata_runtime::config::kill_all_managed_children_now();
                if signaled_once {
                    sonata_runtime::media::clear_now_playing();
                    restore_terminal_state(clear_kitty_on_sig);
                    sonata_runtime::config::terminate_process_immediately(143);
                }
                signaled_once = true;
                let _ = sig_tx.send(true);
                sonata_runtime::config::spawn_hard_exit_watchdog(
                    std::time::Duration::from_millis(1500),
                    move || {
                        sonata_runtime::media::clear_now_playing();
                        restore_terminal_state(clear_kitty_on_sig);
                    },
                );
            }
        });
        sig_rx
    };

    #[cfg(windows)]
    let mut quit_sig_rx = {
        let (sig_tx, sig_rx) = tokio::sync::watch::channel(false);
        let clear_kitty_on_sig = is_kitty;
        tokio::spawn(async move {
            let Ok(mut ctrl_c) = tokio::signal::windows::ctrl_c() else {
                return;
            };
            let mut ctrl_break = tokio::signal::windows::ctrl_break().ok();
            let mut ctrl_close = tokio::signal::windows::ctrl_close().ok();
            let mut ctrl_shutdown = tokio::signal::windows::ctrl_shutdown().ok();
            let mut signaled_once = false;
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
                if signaled_once {
                    sonata_runtime::media::clear_now_playing();
                    restore_terminal_state(clear_kitty_on_sig);
                    sonata_runtime::config::terminate_process_immediately(0);
                }
                signaled_once = true;
                let _ = sig_tx.send(true);
                sonata_runtime::config::spawn_hard_exit_watchdog(
                    std::time::Duration::from_millis(1500),
                    move || {
                        sonata_runtime::media::clear_now_playing();
                        restore_terminal_state(clear_kitty_on_sig);
                    },
                );
            }
        });
        sig_rx
    };

    if draw_frame(&mut term_guard, &mut app) {
        let mut discord_status_rx = app.discord_rpc.subscribe_status();
        while !app.should_quit {
            #[cfg(any(unix, windows))]
            let term_sig = async {
                let _ = quit_sig_rx.wait_for(|&v| v).await;
            };
            #[cfg(not(any(unix, windows)))]
            let term_sig = std::future::pending::<()>();

            let playing = !app.playback.paused
                && !app.playback.loading_track
                && app.playback.current_track().is_some();
            let has_synced_lyrics = matches!(
                app.lyrics,
                sonata_core::lyrics::LyricsState::Synced(ref lines) if !lines.is_empty()
            );
            let needs_fast_tick = app.fx.is_running()
                || app.is_lyrics_scrolling()
                || app.has_active_animated_artwork()
                || (playing
                    && has_synced_lyrics
                    && app.lyrics_changed_at.elapsed() < std::time::Duration::from_millis(320));

            tokio::select! {
                _ = term_sig => {
                    app.should_quit = true;
                }
                res = discord_status_rx.changed() => {
                    if res.is_ok() && !draw_frame(&mut term_guard, &mut app) {
                        break;
                    }
                }
                _ = tty_watch_tick.tick() => {
                    if stdin_has_hangup() {
                        app.should_quit = true;
                    }
                }
                _ = fast_tick.tick(), if needs_fast_tick => {
                    let playback_dirty = if playing { app.tick_playback() } else { false };
                    app.pump_kitty_motion_uploads(3);
                    let art_dirty = app.tick_animated_artwork();
                    if playback_dirty || art_dirty || app.fx.is_running() || app.is_lyrics_scrolling() {
                        if !draw_frame(&mut term_guard, &mut app) {
                            break;
                        }
                        if playback_dirty {
                            app.export_now_playing();
                        }
                    }
                }
                _ = lyrics_tick.tick(), if playing && has_synced_lyrics && !needs_fast_tick => {
                    if app.tick_playback() {
                        if !draw_frame(&mut term_guard, &mut app) {
                            break;
                        }
                        app.export_now_playing();
                    }
                }
                _ = calm_tick.tick(), if playing || app.uses_system_theme() || app.sleep_timer_deadline.is_some() || app.lyrics_manual_scroll_until.is_some() || app.config.auto_download_liked || app.config.auto_upgrade_downloads_to_flac => {
                    app.smart_sync_tick();
                    let theme_changed = app.refresh_system_theme_if_changed();
                    let lyrics_realigned = app.check_lyrics_auto_realign();
                    let tick_dirty = if playing && !needs_fast_tick {
                        app.tick_playback()
                    } else {
                        false
                    };
                    if tick_dirty || theme_changed || lyrics_realigned || app.sleep_timer_deadline.is_some() {
                        if !draw_frame(&mut term_guard, &mut app) {
                            break;
                        }
                        app.export_now_playing();
                    }
                }
                ev = term_rx.recv() => {
                    let Some(ev) = ev else {
                        app.should_quit = true;
                        break;
                    };
                    let mut had_resize = false;
                    let mut handled = dispatch_term_event(&mut app, ev, &mut had_resize);
                    while !app.should_quit {
                        match term_rx.try_recv() {
                            Ok(more) => {
                                if dispatch_term_event(&mut app, more, &mut had_resize) {
                                    handled = true;
                                }
                            }
                            Err(_) => break,
                        }
                    }
                    if !handled {
                        continue;
                    }
                    if had_resize {
                        app.handle_terminal_resize();
                        let _ = term_guard.terminal_mut().clear();
                    }
                    app.flush_session_commands().await;
                    if !draw_frame(&mut term_guard, &mut app) {
                        break;
                    }
                    app.export_now_playing();
                }
                Some(sev) = session_rx.recv() => {
                    app.handle_session_event(sev);
                    while let Ok(more) = session_rx.try_recv() {
                        app.handle_session_event(more);
                    }
                    app.flush_session_commands().await;
                    if !draw_frame(&mut term_guard, &mut app) {
                        break;
                    }
                    app.export_now_playing();
                }
                Some(aev) = app_rx.recv() => {
                    app.handle_app_event(aev);
                    // Drain queued updates so we don't redraw like a caffeinated squirrel
                    while let Ok(more) = app_rx.try_recv() {
                        app.handle_app_event(more);
                    }
                    app.flush_session_commands().await;
                    if !draw_frame(&mut term_guard, &mut app) {
                        break;
                    }
                    app.export_now_playing();
                }
                else => break,
            }
        }
    }

    // Signal input thread non-blockingly and shut down mpv FIRST so a stuck PTY reader
    // can never keep playback alive after closing the terminal.
    input_guard.signal_shutdown();
    app.shutdown_playback_tasks().await;
    app.clear_kitty_images();
    app.clear_now_playing();
    let _ = tokio::time::timeout(
        std::time::Duration::from_millis(400),
        app.restore_hyprland_opacity(),
    )
    .await;
    let final_cfg = app.config.clone();
    let _ = tokio::time::timeout(
        std::time::Duration::from_millis(600),
        tokio::task::spawn_blocking(move || final_cfg.save()),
    )
    .await;
    drop(app);
    sonata_runtime::config::kill_all_managed_children_now();
    term_guard.restore();
    if stdin_has_hangup() {
        input_guard.detach();
        drop(_telemetry_guard);
        sonata_runtime::config::terminate_process_immediately(0);
    }
    input_guard.shutdown_and_join();

    Ok(())
}

#[cfg(test)]
mod tests {
    use super::{
        fallback_protocol_for_env, parse_tmux_allow_passthrough, resolve_picker_protocol,
        wrap_tmux_passthrough, ProtocolType, TerminalEnv,
    };

    fn test_env<'a>(
        term: &'a str,
        term_program: &'a str,
        has_kitty_window_id: bool,
        has_ghostty_resources: bool,
        has_wezterm_env: bool,
        has_konsole_version: bool,
    ) -> TerminalEnv<'a> {
        TerminalEnv {
            term,
            term_program,
            has_kitty_window_id,
            has_ghostty_resources,
            has_wezterm_env,
            has_konsole_version,
        }
    }

    #[test]
    fn fallback_protocol_for_env_detects_kitty_ghostty_iterm2_wezterm_konsole_foot_and_plain() {
        assert_eq!(
            fallback_protocol_for_env(test_env("xterm-ghostty", "", false, false, false, false)),
            Some(ProtocolType::Kitty)
        );
        assert_eq!(
            fallback_protocol_for_env(test_env(
                "xterm-256color",
                "ghostty",
                false,
                false,
                false,
                false
            )),
            Some(ProtocolType::Kitty)
        );
        assert_eq!(
            fallback_protocol_for_env(test_env("tmux-256color", "tmux", false, true, false, false)),
            Some(ProtocolType::Kitty)
        );
        assert_eq!(
            fallback_protocol_for_env(test_env("xterm-kitty", "", false, false, false, false)),
            Some(ProtocolType::Kitty)
        );
        assert_eq!(
            fallback_protocol_for_env(test_env("xterm-256color", "", true, false, false, false)),
            Some(ProtocolType::Kitty)
        );
        assert_eq!(
            fallback_protocol_for_env(test_env("xterm-256color", "", false, false, false, true)),
            Some(ProtocolType::Kitty)
        );
        assert_eq!(
            fallback_protocol_for_env(test_env(
                "xterm-256color",
                "iTerm.app",
                false,
                false,
                false,
                false
            )),
            Some(ProtocolType::Iterm2)
        );
        assert_eq!(
            fallback_protocol_for_env(test_env(
                "xterm-256color",
                "iTerm2",
                false,
                false,
                false,
                false
            )),
            Some(ProtocolType::Iterm2)
        );
        assert_eq!(
            fallback_protocol_for_env(test_env(
                "xterm-256color",
                "WezTerm",
                false,
                false,
                false,
                false
            )),
            Some(ProtocolType::Iterm2)
        );
        assert_eq!(
            fallback_protocol_for_env(test_env("xterm-256color", "", false, false, true, false)),
            Some(ProtocolType::Iterm2)
        );
        assert_eq!(
            fallback_protocol_for_env(test_env("foot-extra", "", false, false, false, false)),
            Some(ProtocolType::Sixel)
        );
        assert_eq!(
            fallback_protocol_for_env(test_env(
                "xterm-256color",
                "Apple_Terminal",
                false,
                false,
                false,
                false
            )),
            None
        );
        assert_eq!(
            fallback_protocol_for_env(test_env("", "", false, false, false, false)),
            None
        );
    }

    #[test]
    fn tmux_passthrough_protocol_resolution_handles_ghostty_with_and_without_passthrough() {
        // Ghostty inside tmux with allow-passthrough off -> must fall back to Halfblocks (never blank Kitty).
        assert_eq!(
            resolve_picker_protocol(
                ProtocolType::Kitty,
                test_env("xterm-ghostty", "tmux", false, true, false, false),
                true,
                false,
            ),
            ProtocolType::Halfblocks
        );
        assert_eq!(
            resolve_picker_protocol(
                ProtocolType::Halfblocks,
                test_env("tmux-256color", "tmux", false, true, false, false),
                true,
                false,
            ),
            ProtocolType::Halfblocks
        );
        // Ghostty inside tmux with allow-passthrough on -> detects Kitty via GHOSTTY_RESOURCES_DIR.
        assert_eq!(
            resolve_picker_protocol(
                ProtocolType::Halfblocks,
                test_env("tmux-256color", "tmux", false, true, false, false),
                true,
                true,
            ),
            ProtocolType::Kitty
        );
        assert!(parse_tmux_allow_passthrough("on\n"));
        assert!(parse_tmux_allow_passthrough("all"));
        assert!(!parse_tmux_allow_passthrough("off"));
        assert!(!parse_tmux_allow_passthrough(""));
    }

    #[test]
    fn wrap_tmux_passthrough_doubles_inner_escapes_and_adds_dcs_frame() {
        let apc = b"\x1b_Ga=d,d=A,q=2\x1b\\";
        let wrapped = wrap_tmux_passthrough(apc);
        assert_eq!(wrapped, b"\x1bPtmux;\x1b\x1b_Ga=d,d=A,q=2\x1b\x1b\\\x1b\\");
    }
}
