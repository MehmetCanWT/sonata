use std::collections::VecDeque;
use std::sync::{Mutex, OnceLock, PoisonError};
use std::time::{Duration, Instant};

use hdrhistogram::Histogram;
use log::Level;
use sysinfo::{Pid, ProcessRefreshKind, ProcessesToUpdate, System};

const MAX_LOG_ENTRIES: usize = 600;
const FRAME_WINDOW: usize = 120;
const SAMPLE_INTERVAL: Duration = Duration::from_secs(1);

#[derive(Clone, Debug)]
pub struct LogEntry {
    pub timestamp: String,
    pub level: Level,
    pub target: String,
    pub message: String,
}

#[derive(Clone, Debug, Default)]
pub struct TelemetrySnapshot {
    pub fps: f32,
    pub avg_frame_ms: f32,
    pub p50_frame_ms: f32,
    pub p95_frame_ms: f32,
    pub p99_frame_ms: f32,
    pub rss_mib: f32,
    pub cpu_percent: f32,
    pub sample_count: u64,
}

struct LogStore {
    entries: VecDeque<LogEntry>,
    revision: u64,
}

impl Default for LogStore {
    fn default() -> Self {
        Self {
            entries: VecDeque::with_capacity(MAX_LOG_ENTRIES),
            revision: 0,
        }
    }
}

struct FrameMonitor {
    last_frame: Option<Instant>,
    recent_ms: VecDeque<f32>,
    histogram: Histogram<u64>,
    sys: Option<System>,
    pid: Pid,
    last_sys_sample: Option<Instant>,
    rss_mib: f32,
    cpu_percent: f32,
}

impl FrameMonitor {
    fn new() -> Self {
        let mut sys = System::new().ok();
        let pid = Pid::from_u32(std::process::id());
        let (rss_mib, cpu_percent) = if let Some(sys) = sys.as_mut() {
            sys.refresh_processes_specifics(
                ProcessesToUpdate::Some(&[pid]),
                true,
                ProcessRefreshKind::nothing().with_memory().with_cpu(),
            );
            sys.process(pid)
                .map(|p| (p.memory() as f32 / (1024.0 * 1024.0), p.cpu_usage()))
                .unwrap_or((0.0, 0.0))
        } else {
            (0.0, 0.0)
        };
        Self {
            last_frame: None,
            recent_ms: VecDeque::with_capacity(FRAME_WINDOW),
            histogram: Histogram::<u64>::new_with_bounds(1, 60_000_000, 2)
                .expect("valid hdrhistogram bounds"),
            sys,
            pid,
            last_sys_sample: Some(Instant::now()),
            rss_mib,
            cpu_percent,
        }
    }

    fn record_frame(&mut self) -> TelemetrySnapshot {
        let now = Instant::now();
        if let Some(prev) = self.last_frame {
            let delta = now.saturating_duration_since(prev);
            let micros = (delta.as_micros() as u64).clamp(1, 60_000_000);
            let ms = micros as f32 / 1000.0;
            // Ignore long idle gaps (> 5s) when the app sat quietly without animations.
            if ms <= 5000.0 {
                if self.recent_ms.len() >= FRAME_WINDOW {
                    self.recent_ms.pop_front();
                }
                self.recent_ms.push_back(ms);
                let _ = self.histogram.record(micros);
            }
        }
        self.last_frame = Some(now);
        self.maybe_refresh_sys(now);
        self.snapshot()
    }

    fn maybe_refresh_sys(&mut self, now: Instant) {
        if self
            .last_sys_sample
            .is_some_and(|t| now.saturating_duration_since(t) < SAMPLE_INTERVAL)
        {
            return;
        }
        if let Some(sys) = self.sys.as_mut() {
            sys.refresh_processes_specifics(
                ProcessesToUpdate::Some(&[self.pid]),
                true,
                ProcessRefreshKind::nothing().with_memory().with_cpu(),
            );
            if let Some(p) = sys.process(self.pid) {
                self.rss_mib = p.memory() as f32 / (1024.0 * 1024.0);
                self.cpu_percent = p.cpu_usage();
            }
        }
        self.last_sys_sample = Some(now);
    }

    fn snapshot(&self) -> TelemetrySnapshot {
        let avg_ms = if self.recent_ms.is_empty() {
            0.0
        } else {
            self.recent_ms.iter().sum::<f32>() / self.recent_ms.len() as f32
        };
        let fps = if avg_ms > 0.001 {
            (1000.0 / avg_ms).min(1000.0)
        } else {
            0.0
        };
        let len = self.histogram.len();
        TelemetrySnapshot {
            fps,
            avg_frame_ms: avg_ms,
            p50_frame_ms: if len > 0 {
                self.histogram.value_at_quantile(0.50) as f32 / 1000.0
            } else {
                0.0
            },
            p95_frame_ms: if len > 0 {
                self.histogram.value_at_quantile(0.95) as f32 / 1000.0
            } else {
                0.0
            },
            p99_frame_ms: if len > 0 {
                self.histogram.value_at_quantile(0.99) as f32 / 1000.0
            } else {
                0.0
            },
            rss_mib: self.rss_mib,
            cpu_percent: self.cpu_percent,
            sample_count: len,
        }
    }
}

static LOG_STORE: OnceLock<Mutex<LogStore>> = OnceLock::new();
static FRAME_MONITOR: OnceLock<Mutex<FrameMonitor>> = OnceLock::new();

fn log_store() -> &'static Mutex<LogStore> {
    LOG_STORE.get_or_init(|| Mutex::new(LogStore::default()))
}

fn frame_monitor() -> &'static Mutex<FrameMonitor> {
    FRAME_MONITOR.get_or_init(|| Mutex::new(FrameMonitor::new()))
}

fn now_hms() -> String {
    let time = jiff::Timestamp::now()
        .to_zoned_datetime(jiff::tz::TimeZone::system())
        .time();
    format!("{:02}:{:02}:{:02}", time.hour(), time.minute(), time.second())
}

/// Appends one redacted log entry into the bounded in-memory ring buffer.
pub fn push_log(level: Level, target: &str, message: String) {
    let mut store = log_store().lock().unwrap_or_else(PoisonError::into_inner);
    if store.entries.len() >= MAX_LOG_ENTRIES {
        store.entries.pop_front();
    }
    store.entries.push_back(LogEntry {
        timestamp: now_hms(),
        level,
        target: target.to_owned(),
        message,
    });
    store.revision = store.revision.wrapping_add(1);
}

/// Returns a snapshot of log entries at or more severe than `min_level` (`None` = all).
pub fn snapshot_logs(min_level: Option<Level>) -> Vec<LogEntry> {
    let store = log_store().lock().unwrap_or_else(PoisonError::into_inner);
    store
        .entries
        .iter()
        .filter(|entry| min_level.is_none_or(|min| entry.level <= min))
        .cloned()
        .collect()
}

pub fn log_revision() -> u64 {
    log_store()
        .lock()
        .unwrap_or_else(PoisonError::into_inner)
        .revision
}

pub fn clear_logs() {
    let mut store = log_store().lock().unwrap_or_else(PoisonError::into_inner);
    store.entries.clear();
    store.revision = store.revision.wrapping_add(1);
}

/// Records one rendered frame delta and returns updated FPS / percentile / RSS metrics.
pub fn record_frame() -> TelemetrySnapshot {
    frame_monitor()
        .lock()
        .unwrap_or_else(PoisonError::into_inner)
        .record_frame()
}

/// Returns the latest telemetry snapshot, refreshing process RSS/CPU at most once per second.
pub fn telemetry_snapshot() -> TelemetrySnapshot {
    let mut mon = frame_monitor()
        .lock()
        .unwrap_or_else(PoisonError::into_inner);
    mon.maybe_refresh_sys(Instant::now());
    mon.snapshot()
}

/// Resets the frame-time histogram and rolling FPS window.
pub fn reset_frame_stats() {
    let mut mon = frame_monitor()
        .lock()
        .unwrap_or_else(PoisonError::into_inner);
    mon.last_frame = None;
    mon.recent_ms.clear();
    mon.histogram.reset();
}
