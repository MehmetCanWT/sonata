use std::borrow::Cow;
use std::fs::{self, File, OpenOptions};
use std::io::{self, Write};
use std::path::{Path, PathBuf};

use env_logger::{Env, Logger, Target};
use log::{Log, Metadata, Record};

const CONSOLE: &str = "warn,symphonia=error,lofty=error,discord_rich_presence=error";
const DISK: &str = "warn,symphonia=error,lofty=error,discord_rich_presence=error,sonata=debug,sonata::memory=info,sonata_core=debug,sonata_runtime=debug,ui=debug,music=debug,sound=debug,engine=debug,spotify=debug,soloist=debug,deezer=debug,youtube=debug,tidal=debug,subsonic=debug,plex=debug,jellyfin=debug,apple=debug,soundcloud=debug,artwork=debug,local=debug,scrobble=debug,lyrics=debug,lyric_sources=debug,ytmusic=debug,state::ahead=debug,state::potoken=debug,state::lyrics=debug,state::listening=debug,state::playback=debug,state::ai_filter=info,logic::lyrics=debug,webview=debug,gpui::window=info,gpui::window::a11y=warn";
const FILTER: &str = "SONATA_LOG";
const PREVIOUS: &str = "sonata.log.1";
const LIMIT: u64 = 16 * 1024 * 1024;
/// How many runs the log keeps, counting the one that is starting.
const SESSIONS: usize = 5;
/// The first line of every run, which is how a later start finds where each run began.
const STARTED: &str = "logging: sonata";

/// Logs to stderr only, for a process that is not the app, such as the Widevine host.
pub fn console() {
    env_logger::Builder::from_env(Env::default().default_filter_or(CONSOLE))
        .format_timestamp(None)
        .init();
}

pub fn init() {
    let console = env_logger::Builder::from_env(Env::default().default_filter_or(CONSOLE))
        .format_timestamp(None)
        .format_module_path(false)
        .build();

    let disk = open().map(|file| {
        env_logger::Builder::from_env(Env::new().filter_or(FILTER, DISK))
            .target(Target::Pipe(Box::new(file)))
            .build()
    });

    let (level, logger): (log::LevelFilter, Box<dyn Log>) = match disk {
        None => (console.filter(), Box::new(console)),
        Some(disk) => (
            console.filter().max(disk.filter()),
            Box::new(Fan { console, disk }),
        ),
    };

    if log::set_boxed_logger(Box::new(Redacted(logger))).is_ok() {
        log::set_max_level(level);
    }
    install_tracing_bridge();
    catch_panics();

    log::debug!("{STARTED} {} started", state::version());
}

/// Bridges `tracing::*` events (emitted by `sonata-core` and `sonata-runtime`) into the `log`
/// crate so they flow through [`Redacted`], disk rotation, and the in-app log ring buffer.
fn install_tracing_bridge() {
    use tracing_subscriber::prelude::*;

    let filter = tracing_subscriber::EnvFilter::try_from_env("SONATA_TRACING")
        .unwrap_or_else(|_| {
            tracing_subscriber::EnvFilter::new("warn,sonata_core=debug,sonata_runtime=debug")
        });
    let _ = tracing_subscriber::registry()
        .with(filter)
        .with(TracingToLogLayer)
        .try_init();
}

struct TracingToLogLayer;

#[derive(Default)]
struct TracingFieldVisitor {
    message: Option<String>,
    fields: Vec<String>,
}

impl tracing::field::Visit for TracingFieldVisitor {
    fn record_str(&mut self, field: &tracing::field::Field, value: &str) {
        if field.name() == "message" {
            self.message = Some(value.to_owned());
        } else {
            self.fields.push(format!("{}={value}", field.name()));
        }
    }

    fn record_debug(&mut self, field: &tracing::field::Field, value: &dyn std::fmt::Debug) {
        if field.name() == "message" {
            self.message = Some(format!("{value:?}"));
        } else {
            self.fields.push(format!("{}={value:?}", field.name()));
        }
    }
}

impl<S: tracing::Subscriber> tracing_subscriber::Layer<S> for TracingToLogLayer {
    fn on_event(
        &self,
        event: &tracing::Event<'_>,
        _ctx: tracing_subscriber::layer::Context<'_, S>,
    ) {
        let meta = event.metadata();
        let level = match *meta.level() {
            tracing::Level::ERROR => log::Level::Error,
            tracing::Level::WARN => log::Level::Warn,
            tracing::Level::INFO => log::Level::Info,
            tracing::Level::DEBUG => log::Level::Debug,
            tracing::Level::TRACE => log::Level::Trace,
        };
        let mut visitor = TracingFieldVisitor::default();
        event.record(&mut visitor);
        let msg = match (visitor.message, visitor.fields.is_empty()) {
            (Some(message), true) => message,
            (Some(message), false) => format!("{message} ({})", visitor.fields.join(", ")),
            (None, false) => visitor.fields.join(", "),
            (None, true) => String::new(),
        };
        log::log!(target: meta.target(), level, "{msg}");
    }
}

/// Writes a panic to the log before the default hook prints it. A Sonata started from a
/// desktop entry or a tray has no terminal to lose it to, so this is the only place a crash
/// leaves a trace. `RUST_BACKTRACE` still decides whether there is a backtrace to write.
fn catch_panics() {
    let default = std::panic::take_hook();

    std::panic::set_hook(Box::new(move |panic| {
        let thread = std::thread::current();
        let name = thread.name().unwrap_or("unnamed");
        let backtrace = std::backtrace::Backtrace::capture();
        match backtrace.status() {
            std::backtrace::BacktraceStatus::Captured => {
                log::error!("panic: {panic} on the {name} thread\n{backtrace}")
            }
            _ => log::error!("panic: {panic} on the {name} thread"),
        }
        log::logger().flush();
        default(panic);
    }));
}

/// The log file under the size limit: a write that would carry it past `LIMIT` rotates it
/// first and lands in a fresh file, so a flood of lines churns through the two files instead
/// of filling the disk.
struct Capped {
    path: PathBuf,
    file: File,
    written: u64,
}

impl Write for Capped {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        let overflowing = self.written + buf.len() as u64 > LIMIT;
        if overflowing && self.written > 0 {
            rotate(&self.path);
            if let Some(file) = append(&self.path) {
                self.file = file;
                self.written = 0;
            }
        }
        let count = self.file.write(buf)?;
        self.written += count as u64;
        Ok(count)
    }

    fn flush(&mut self) -> io::Result<()> {
        self.file.flush()
    }
}

/// Passes every record on with [`music::redact`] applied to its message, so neither the terminal
/// nor the file Sonata asks people to attach to a bug report carries a token, an account name or
/// the home folder. This covers the lines other crates write as well as Sonata's own.
struct Redacted(Box<dyn Log>);

impl Log for Redacted {
    fn enabled(&self, metadata: &Metadata) -> bool {
        self.0.enabled(metadata)
    }

    fn log(&self, record: &Record) {
        if !self.0.enabled(record.metadata()) {
            return;
        }
        let text = record.args().to_string();
        match music::redact(&text) {
            Cow::Borrowed(_) => {
                state::telemetry::push_log(record.level(), record.target(), text);
                self.0.log(record);
            }
            Cow::Owned(clean) => {
                state::telemetry::push_log(record.level(), record.target(), clean.clone());
                self.0.log(
                    &Record::builder()
                        .args(format_args!("{clean}"))
                        .metadata(record.metadata().clone())
                        .module_path(record.module_path())
                        .file(record.file())
                        .line(record.line())
                        .build(),
                );
            }
        }
    }

    fn flush(&self) {
        self.0.flush();
    }
}

struct Fan {
    console: Logger,
    disk: Logger,
}

impl Log for Fan {
    fn enabled(&self, metadata: &Metadata) -> bool {
        self.console.enabled(metadata) || self.disk.enabled(metadata)
    }

    fn log(&self, record: &Record) {
        self.console.log(record);
        self.disk.log(record);
    }

    fn flush(&self) {
        self.console.flush();
        self.disk.flush();
    }
}

fn open() -> Option<Capped> {
    let path = state::log_file()?;
    fs::create_dir_all(path.parent()?).ok()?;
    trim(&path);

    let outgrown = fs::metadata(&path).is_ok_and(|file| file.len() > LIMIT);
    if outgrown {
        rotate(&path);
    }

    let file = append(&path)?;
    let written = file.metadata().map(|file| file.len()).unwrap_or(0);
    Some(Capped {
        path,
        file,
        written,
    })
}

/// Cuts the log down to its last `SESSIONS - 1` runs, so the run that is starting makes
/// `SESSIONS`. Once the log holds that many, everything in `PREVIOUS` is older, so it goes too.
fn trim(path: &Path) {
    let Ok(text) = fs::read_to_string(path) else {
        return;
    };
    let marker = format!("] {STARTED} ");
    let starts: Vec<usize> = text
        .match_indices(&marker)
        .map(|(at, _)| text[..at].rfind('\n').map_or(0, |line| line + 1))
        .collect();
    let Some(&keep) = starts
        .len()
        .checked_sub(SESSIONS - 1)
        .and_then(|first| starts.get(first))
    else {
        return;
    };
    if let Some(folder) = path.parent() {
        let _ = fs::remove_file(folder.join(PREVIOUS));
    }
    if keep > 0 {
        let _ = fs::write(path, &text[keep..]);
    }
}

fn append(path: &Path) -> Option<File> {
    OpenOptions::new().create(true).append(true).open(path).ok()
}

/// Moves the file to `PREVIOUS`, dropping what was there, so however much is written the
/// two files together never exceed twice the limit.
fn rotate(path: &Path) {
    let Some(folder) = path.parent() else { return };
    let _ = fs::rename(path, folder.join(PREVIOUS));
}
