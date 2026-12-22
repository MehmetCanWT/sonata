//! Local-only SQLite WAL listening statistics engine with zero external telemetry.
//!
//! 1. **Storage (`StatsDb`)**: Opens `paths.stats_db_path()` (`stats.db`) in WAL mode with `0o700`
//!    parent directories and `0o600` database permissions on creation.
//! 2. **Recording (`record_play`)**: Persists track metadata, source tag, duration, listened seconds,
//!    and Unix timestamp strictly on-device.
//! 3. **Aggregations (`query_summary`)**: Computes totals, unique counts, daily listening streak,
//!    top artists/tracks/albums, and source breakdowns across `Week`, `Month`, `Year`, and `AllTime`.

use crate::auth::ensure_private_dir;
use crate::discovery::profile::{decode_embedding_fp16, encode_embedding_fp16};
pub use crate::discovery::profile::{BanditStateRecord, TasteClusterRecord};
use crate::error::CoreError;
use crate::paths::CorePaths;
use crate::playlists::normalize_title_for_dedup;
use rusqlite::{params, Connection, OptionalExtension};
use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, BTreeSet};
use std::path::Path;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

const STATS_SCHEMA_VERSION: i64 = 4;
const TOP_LIMIT: usize = 20;
const SESSION_GAP_SECS: u64 = 20 * 60;
const CHECKPOINT_WRITE_INTERVAL: usize = 64;

/// Implicit feedback outcome for a single recorded track playback event.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum PlayOutcome {
    Completed,
    Partial,
    EarlySkip,
    Browsed,
}

impl PlayOutcome {
    /// Classifies a playback event using real active listen time (`played_secs`) and track duration.
    /// Seek-safe: `<3s` is treated as neutral `Browsed` (accidental tap or fast browse).
    pub fn classify(duration_secs: u64, played_secs: u64) -> Self {
        if played_secs < 3 {
            return Self::Browsed;
        }
        if duration_secs > 0 {
            let ratio = played_secs as f64 / duration_secs as f64;
            if ratio >= 0.80 {
                return Self::Completed;
            }
            if played_secs >= 40 || ratio >= 0.45 {
                return Self::Partial;
            }
            if played_secs < 20 || ratio < 0.25 {
                return Self::EarlySkip;
            }
            Self::Partial
        } else if played_secs >= 120 {
            Self::Completed
        } else if played_secs >= 40 {
            Self::Partial
        } else if played_secs < 20 {
            Self::EarlySkip
        } else {
            Self::Partial
        }
    }

    pub fn as_str(self) -> &'static str {
        match self {
            Self::Completed => "completed",
            Self::Partial => "partial",
            Self::EarlySkip => "early_skip",
            Self::Browsed => "browsed",
        }
    }

    pub fn parse(raw: &str) -> Self {
        match raw.trim().to_ascii_lowercase().as_str() {
            "completed" => Self::Completed,
            "partial" => Self::Partial,
            "early_skip" => Self::EarlySkip,
            "browsed" => Self::Browsed,
            _ => Self::Completed,
        }
    }
}

/// Source-independent normalized key (`"<normalized_title>|<normalized_artist>"`) for mix stats.
pub fn canonical_track_key(title: &str, artist: &str) -> String {
    let t = normalize_title_for_dedup(title);
    let a = normalize_artist_key(artist);
    if t.is_empty() && a.is_empty() {
        String::new()
    } else {
        format!("{t}|{a}")
    }
}

/// Normalized primary artist key used for deduplication, exclusions, and MMR spacing.
pub fn normalize_artist_key(artist: &str) -> String {
    let primary = artist
        .split([',', '&'])
        .next()
        .unwrap_or(artist)
        .split(" feat.")
        .next()
        .unwrap_or(artist)
        .split(" ft.")
        .next()
        .unwrap_or(artist);
    normalize_title_for_dedup(primary)
}

/// Raw listening event row consumed by the personalized mixes engine.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct PlayEventRecord {
    pub track_id: String,
    pub canonical_key: String,
    pub title: String,
    pub artist: String,
    pub album: String,
    pub source_tag: String,
    pub duration_secs: u64,
    pub played_secs: u64,
    pub played_at_unix: u64,
    pub outcome: PlayOutcome,
    pub local_hour: Option<u8>,
    pub session_id: u64,
    pub manual_select: bool,
    pub thumbnail_url: Option<String>,
}

/// User-controlled exclusion ("Don't recommend again") scoped to a track or artist.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct MixExclusion {
    pub scope: String,
    pub key: String,
    pub display_label: String,
    pub created_at_unix: u64,
}

/// Persisted deterministic mix snapshot row in `stats.db`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct StoredMixSnapshot {
    pub mix_id: String,
    pub config_version: u32,
    pub seed: u64,
    pub generated_at_unix: u64,
    pub title: String,
    pub subtitle: String,
    pub tracks_json: String,
    #[serde(default)]
    pub scope_key: String,
    #[serde(default)]
    pub history_watermark: String,
}

/// Compact on-device taste summary aggregated from persisted `taste_clusters` rows.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, Default)]
pub struct TasteClusterSummary {
    pub cluster_count: u32,
    pub total_samples: u64,
    pub top_moods: Vec<(String, f32)>,
}

/// Persisted discovery candidate stored in `stats.db` (`discovery_candidates`).
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct StoredDiscoveryCandidate {
    pub candidate_key: String,
    pub title: String,
    pub artist: String,
    pub artist_key: String,
    pub recording_mbid: Option<String>,
    pub artist_mbid: Option<String>,
    pub source: String,
    pub seed_key: Option<String>,
    pub seed_cluster_id: Option<u16>,
    pub collab_score: f32,
    pub global_popularity: f32,
    pub tags: Vec<String>,
    pub resolved_track_id: Option<String>,
    pub resolve_state: String,
    pub fetched_at_unix: i64,
    pub expires_at_unix: i64,
}

/// Persisted exposure/dismissal entry stored in `stats.db` (`mix_exposure_log`).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct MixExposureRecord {
    pub canonical_key: String,
    pub mix_id: String,
    pub shown_at_unix: i64,
    pub outcome: String,
}

/// Cached cross-provider track resolution stored in `stats.db` (`provider_track_map`).
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct ProviderTrackMapRecord {
    pub canonical_key: String,
    pub provider_scope: String,
    pub track_id: String,
    pub recording_mbid: Option<String>,
    pub artist_mbid: Option<String>,
    pub duration_secs: Option<u64>,
    pub confidence: f32,
    pub verified_at_unix: i64,
}

/// Time range filter for [`StatsDb::query_summary`].
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum StatsWindow {
    Week,
    Month,
    Year,
    AllTime,
}

impl StatsWindow {
    fn start_unix(self, now_unix: u64) -> u64 {
        match self {
            Self::Week => now_unix.saturating_sub(7 * 86_400),
            Self::Month => now_unix.saturating_sub(30 * 86_400),
            Self::Year => now_unix.saturating_sub(365 * 86_400),
            Self::AllTime => 0,
        }
    }
}

/// Top-artist aggregation item.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ArtistStat {
    pub artist: String,
    pub plays: u64,
    pub minutes: u64,
}

/// Top-track aggregation item.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct TrackStat {
    pub track_id: String,
    pub title: String,
    pub artist: String,
    pub album: String,
    pub source_tag: String,
    pub plays: u64,
    pub minutes: u64,
}

/// Top-album aggregation item.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct AlbumStat {
    pub album: String,
    pub artist: String,
    pub plays: u64,
    pub minutes: u64,
}

/// Source-tag breakdown item (`YTM`, `LOC`, `FLAC`, `JFN`, `SUB`, `SMB`, `DAV`, etc.).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SourceStat {
    pub source_tag: String,
    pub plays: u64,
    pub minutes: u64,
}

/// Aggregated on-device listening report for a requested [`StatsWindow`].
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct StatsSummary {
    pub total_plays: u64,
    pub total_minutes: u64,
    pub unique_tracks: u64,
    pub unique_artists: u64,
    pub streak_days: u64,
    pub top_artists: Vec<ArtistStat>,
    pub top_tracks: Vec<TrackStat>,
    pub top_albums: Vec<AlbumStat>,
    pub source_breakdown: Vec<SourceStat>,
}

/// Thread-safe, offline SQLite WAL listening statistics store.
#[derive(Clone)]
pub struct StatsDb {
    conn: Arc<Mutex<Connection>>,
    write_ops: Arc<AtomicUsize>,
}

impl Drop for StatsDb {
    fn drop(&mut self) {
        if Arc::strong_count(&self.conn) == 1 {
            if let Ok(conn) = self.conn.lock() {
                let _ = conn.execute_batch("PRAGMA wal_checkpoint(TRUNCATE); PRAGMA optimize;");
            }
        }
    }
}

impl StatsDb {
    /// Opens the listening stats SQLite database under `paths.stats_db_path()`.
    pub fn open_with_paths(paths: &CorePaths) -> Result<Self, CoreError> {
        Self::open_at(&paths.stats_db_path())
    }

    /// Opens or initializes the listening stats SQLite database at `path`.
    pub fn open_at(path: &Path) -> Result<Self, CoreError> {
        if let Some(parent) = path.parent() {
            ensure_private_dir(parent).map_err(|err| CoreError::io(err.to_string()))?;
        }
        let mut opts = std::fs::OpenOptions::new();
        opts.write(true).create_new(true);
        #[cfg(unix)]
        {
            use std::os::unix::fs::OpenOptionsExt as _;
            opts.mode(0o600);
        }
        match opts.open(path) {
            Ok(_file) => {}
            Err(err) if err.kind() == std::io::ErrorKind::AlreadyExists => {}
            Err(err) => return Err(CoreError::io(err.to_string())),
        }
        let conn = Connection::open(path).map_err(|err| CoreError::cache(err.to_string()))?;
        let _ = conn.busy_timeout(Duration::from_secs(5));
        let schema_version: i64 = conn
            .pragma_query_value(None, "user_version", |row| row.get(0))
            .map_err(|err| CoreError::cache(err.to_string()))?;
        if schema_version > STATS_SCHEMA_VERSION {
            return Err(CoreError::cache(format!(
                "stats.db schema version {schema_version} exceeds supported {STATS_SCHEMA_VERSION}"
            )));
        }

        conn.execute_batch(
            "PRAGMA journal_mode = WAL;
             PRAGMA synchronous = NORMAL;
             PRAGMA foreign_keys = ON;
             PRAGMA temp_store = MEMORY;
             PRAGMA cache_size = -8192;
             PRAGMA mmap_size = 16777216;
             PRAGMA wal_autocheckpoint = 200;
             PRAGMA journal_size_limit = 2097152;",
        )
        .map_err(|err| CoreError::cache(err.to_string()))?;

        if schema_version < 1 {
            conn.execute_batch(
                "BEGIN IMMEDIATE;
                 CREATE TABLE IF NOT EXISTS play_events (
                     id INTEGER PRIMARY KEY AUTOINCREMENT,
                     track_id TEXT NOT NULL,
                     title TEXT NOT NULL,
                     artist TEXT NOT NULL,
                     album TEXT NOT NULL DEFAULT '',
                     source_tag TEXT NOT NULL DEFAULT '',
                     duration_secs INTEGER NOT NULL DEFAULT 0,
                     played_secs INTEGER NOT NULL DEFAULT 0,
                     played_at_unix INTEGER NOT NULL,
                     thumbnail_url TEXT NOT NULL DEFAULT ''
                 );
                 CREATE INDEX IF NOT EXISTS play_events_played_at_idx ON play_events(played_at_unix);
                 CREATE INDEX IF NOT EXISTS play_events_artist_idx ON play_events(artist);
                 CREATE INDEX IF NOT EXISTS play_events_track_idx ON play_events(track_id);
                 COMMIT;",
            )
            .map_err(|err| CoreError::cache(err.to_string()))?;
        }

        if schema_version < 2 {
            migrate_stats_v2(&conn)?;
        }
        if schema_version < 3 {
            migrate_stats_v3(&conn)?;
        }
        if schema_version < 4 {
            migrate_stats_v4(&conn)?;
        }
        // Self-heal pre-existing v4 DBs created before `thumbnail_url` was added to play_events.
        ensure_play_events_columns(&conn)?;

        Ok(Self {
            conn: Arc::new(Mutex::new(conn)),
            write_ops: Arc::new(AtomicUsize::new(0)),
        })
    }

    /// Runs `PRAGMA wal_checkpoint(TRUNCATE)` and `PRAGMA optimize` to keep WAL files compact.
    pub fn checkpoint(&self) -> Result<(), CoreError> {
        let conn = self.lock_conn();
        conn.execute_batch("PRAGMA wal_checkpoint(TRUNCATE); PRAGMA optimize;")
            .map_err(|err| CoreError::cache(err.to_string()))
    }

    fn bump_write_ops(&self, conn: &Connection) {
        let count = self.write_ops.fetch_add(1, Ordering::Relaxed) + 1;
        if count.is_multiple_of(CHECKPOINT_WRITE_INTERVAL) {
            let _ = conn.execute_batch("PRAGMA wal_checkpoint(TRUNCATE); PRAGMA optimize;");
        }
    }

    fn lock_conn(&self) -> std::sync::MutexGuard<'_, Connection> {
        match self.conn.lock() {
            Ok(guard) => guard,
            Err(poisoned) => poisoned.into_inner(),
        }
    }

    /// Records a single completed or significant track listen locally in SQLite.
    #[allow(clippy::too_many_arguments)]
    pub fn record_play(
        &self,
        track_id: &str,
        title: &str,
        artist: &str,
        album: &str,
        source_tag: &str,
        duration_secs: u64,
        played_secs: u64,
        played_at_unix: u64,
    ) -> Result<(), CoreError> {
        let outcome = PlayOutcome::classify(duration_secs, played_secs);
        self.record_play_with_outcome(
            track_id,
            title,
            artist,
            album,
            source_tag,
            duration_secs,
            played_secs,
            played_at_unix,
            outcome,
            None,
            false,
        )
    }

    /// Records a listening event with explicit [`PlayOutcome`], optional local hour (`0..=23`),
    /// and manual-selection flag. Respects the `history_paused` privacy switch.
    #[allow(clippy::too_many_arguments)]
    pub fn record_play_with_outcome(
        &self,
        track_id: &str,
        title: &str,
        artist: &str,
        album: &str,
        source_tag: &str,
        duration_secs: u64,
        played_secs: u64,
        played_at_unix: u64,
        outcome: PlayOutcome,
        local_hour: Option<u8>,
        manual_select: bool,
    ) -> Result<(), CoreError> {
        self.record_play_with_outcome_and_thumb(
            track_id,
            title,
            artist,
            album,
            source_tag,
            duration_secs,
            played_secs,
            played_at_unix,
            outcome,
            local_hour,
            manual_select,
            None,
        )
    }

    /// Records a listening event along with an optional artwork URL so Mixes built from
    /// listening history retain covers without extra network lookups.
    #[allow(clippy::too_many_arguments)]
    pub fn record_play_with_outcome_and_thumb(
        &self,
        track_id: &str,
        title: &str,
        artist: &str,
        album: &str,
        source_tag: &str,
        duration_secs: u64,
        played_secs: u64,
        played_at_unix: u64,
        outcome: PlayOutcome,
        local_hour: Option<u8>,
        manual_select: bool,
        thumbnail_url: Option<&str>,
    ) -> Result<(), CoreError> {
        let conn = self.lock_conn();
        if is_history_paused_conn(&conn)? {
            return Ok(());
        }
        let clean_title = title.trim();
        let clean_artist = artist.trim();
        let clean_album = album.trim();
        let clean_source = source_tag.trim();
        let canonical = canonical_track_key(clean_title, clean_artist);
        let artist_key = normalize_artist_key(clean_artist);
        let session_id = resolve_session_id_conn(&conn, played_at_unix)?;
        let hour_val: i64 = local_hour.filter(|&h| h < 24).map(i64::from).unwrap_or(-1);
        let clean_thumb = thumbnail_url.map(str::trim).unwrap_or("");
        let completed_ratio = if duration_secs > 0 {
            (played_secs as f64 / duration_secs as f64).clamp(0.0, 1.0)
        } else {
            0.0
        };
        let provider_scope = if clean_source.is_empty() {
            ""
        } else {
            clean_source
        };
        let now_i64 = now_unix_secs().min(i64::MAX as u64) as i64;
        let played_at_i64 = played_at_unix.min(i64::MAX as u64) as i64;
        let dur_i64 = duration_secs.min(i64::MAX as u64) as i64;
        let played_i64 = played_secs.min(i64::MAX as u64) as i64;
        let track_id_clean = track_id.trim();

        conn.execute_batch("BEGIN IMMEDIATE;")
            .map_err(|err| CoreError::cache(err.to_string()))?;
        let tx_res: Result<(), CoreError> = (|| {
            conn.prepare_cached(
                "INSERT INTO play_events (
                    track_id, title, artist, album, source_tag, duration_secs, played_secs,
                    played_at_unix, canonical_key, outcome, local_hour, session_id, manual_select,
                    thumbnail_url, provider_scope, context_source, completed_ratio
                 ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13, ?14, ?15, '', ?16)",
            )
            .and_then(|mut stmt| {
                stmt.execute(params![
                    track_id_clean,
                    clean_title,
                    clean_artist,
                    clean_album,
                    clean_source,
                    dur_i64,
                    played_i64,
                    played_at_i64,
                    canonical,
                    outcome.as_str(),
                    hour_val,
                    session_id.min(i64::MAX as u64) as i64,
                    if manual_select { 1i64 } else { 0i64 },
                    clean_thumb,
                    provider_scope,
                    completed_ratio,
                ])
            })
            .map_err(|err| CoreError::cache(err.to_string()))?;

            if !canonical.is_empty() {
                update_track_affinity_conn(
                    &conn,
                    &canonical,
                    track_id_clean,
                    clean_title,
                    clean_artist,
                    clean_album,
                    clean_source,
                    clean_thumb,
                    outcome,
                    played_secs,
                    played_at_unix,
                    local_hour,
                    manual_select,
                    now_i64,
                )?;
            }
            if !artist_key.is_empty() {
                update_artist_affinity_conn(
                    &conn,
                    &artist_key,
                    clean_artist,
                    outcome,
                    played_secs,
                    played_at_unix,
                    now_i64,
                )?;
            }
            Ok(())
        })();
        match tx_res {
            Ok(()) => {
                conn.execute_batch("COMMIT;")
                    .map_err(|err| CoreError::cache(err.to_string()))?;
                self.bump_write_ops(&conn);
                Ok(())
            }
            Err(err) => {
                let _ = conn.execute_batch("ROLLBACK;");
                Err(err)
            }
        }
    }

    /// Queries recent listening events (newest first) for the personalized mixes engine.
    pub fn query_play_events_for_mixes(
        &self,
        limit: usize,
    ) -> Result<Vec<PlayEventRecord>, CoreError> {
        let conn = self.lock_conn();
        let capped = limit.clamp(1, 5_000) as i64;
        conn.prepare_cached(
            "SELECT track_id, canonical_key, title, artist, album, source_tag,
                    duration_secs, played_secs, played_at_unix, outcome,
                    local_hour, session_id, manual_select, thumbnail_url
             FROM play_events
             ORDER BY played_at_unix DESC, id DESC
             LIMIT ?1",
        )
        .and_then(|mut stmt| {
            stmt.query_map(params![capped], |row| {
                let title: String = row.get(2)?;
                let artist: String = row.get(3)?;
                let raw_key: String = row.get(1)?;
                let canonical_key = if raw_key.trim().is_empty() {
                    canonical_track_key(&title, &artist)
                } else {
                    raw_key
                };
                let outcome_raw: String = row.get(9)?;
                let hour_raw: i64 = row.get(10)?;
                let local_hour = if (0..24).contains(&hour_raw) {
                    Some(hour_raw as u8)
                } else {
                    None
                };
                let thumb_raw: String = row.get(13)?;
                let thumbnail_url = Some(thumb_raw.trim())
                    .filter(|s| !s.is_empty())
                    .map(str::to_string);
                Ok(PlayEventRecord {
                    track_id: row.get(0)?,
                    canonical_key,
                    title,
                    artist,
                    album: row.get(4)?,
                    source_tag: row.get(5)?,
                    duration_secs: row.get::<_, i64>(6)?.max(0) as u64,
                    played_secs: row.get::<_, i64>(7)?.max(0) as u64,
                    played_at_unix: row.get::<_, i64>(8)?.max(0) as u64,
                    outcome: PlayOutcome::parse(&outcome_raw),
                    local_hour,
                    session_id: row.get::<_, i64>(11)?.max(0) as u64,
                    manual_select: row.get::<_, i64>(12)? != 0,
                    thumbnail_url,
                })
            })?
            .collect::<rusqlite::Result<Vec<_>>>()
        })
        .map_err(|err| CoreError::cache(err.to_string()))
    }

    pub fn add_mix_exclusion(
        &self,
        scope: &str,
        key: &str,
        display_label: &str,
    ) -> Result<(), CoreError> {
        let norm_scope = match scope.trim().to_ascii_lowercase().as_str() {
            "artist" => "artist",
            _ => "track",
        };
        let norm_key = key.trim().to_lowercase();
        if norm_key.is_empty() {
            return Ok(());
        }
        let conn = self.lock_conn();
        conn.prepare_cached(
            "INSERT OR REPLACE INTO mix_exclusions (scope, key, display_label, created_at_unix)
             VALUES (?1, ?2, ?3, ?4)",
        )
        .and_then(|mut stmt| {
            stmt.execute(params![
                norm_scope,
                norm_key,
                display_label.trim(),
                now_unix_secs().min(i64::MAX as u64) as i64,
            ])
        })
        .map(|_| ())
        .map_err(|err| CoreError::cache(err.to_string()))?;
        let _ = conn.execute("DELETE FROM mix_snapshots", []);
        Ok(())
    }

    pub fn remove_mix_exclusion(&self, scope: &str, key: &str) -> Result<(), CoreError> {
        let norm_scope = match scope.trim().to_ascii_lowercase().as_str() {
            "artist" => "artist",
            _ => "track",
        };
        let norm_key = key.trim().to_lowercase();
        let conn = self.lock_conn();
        conn.execute(
            "DELETE FROM mix_exclusions WHERE scope = ?1 AND key = ?2",
            params![norm_scope, norm_key],
        )
        .map_err(|err| CoreError::cache(err.to_string()))?;
        let _ = conn.execute("DELETE FROM mix_snapshots", []);
        Ok(())
    }

    pub fn list_mix_exclusions(&self) -> Result<Vec<MixExclusion>, CoreError> {
        let conn = self.lock_conn();
        conn.prepare_cached(
            "SELECT scope, key, display_label, created_at_unix
             FROM mix_exclusions
             ORDER BY created_at_unix DESC, display_label ASC",
        )
        .and_then(|mut stmt| {
            stmt.query_map([], |row| {
                Ok(MixExclusion {
                    scope: row.get(0)?,
                    key: row.get(1)?,
                    display_label: row.get(2)?,
                    created_at_unix: row.get::<_, i64>(3)?.max(0) as u64,
                })
            })?
            .collect::<rusqlite::Result<Vec<_>>>()
        })
        .map_err(|err| CoreError::cache(err.to_string()))
    }

    pub fn load_mix_snapshot(&self, mix_id: &str) -> Result<Option<StoredMixSnapshot>, CoreError> {
        let conn = self.lock_conn();
        conn.prepare_cached(
            "SELECT mix_id, config_version, seed, generated_at_unix, title, subtitle, tracks_json,
                    scope_key, history_watermark
             FROM mix_snapshots
             WHERE mix_id = ?1",
        )
        .and_then(|mut stmt| {
            stmt.query_row(params![mix_id.trim()], |row| {
                Ok(StoredMixSnapshot {
                    mix_id: row.get(0)?,
                    config_version: row.get::<_, i64>(1)?.max(0) as u32,
                    seed: row.get::<_, i64>(2)? as u64,
                    generated_at_unix: row.get::<_, i64>(3)?.max(0) as u64,
                    title: row.get(4)?,
                    subtitle: row.get(5)?,
                    tracks_json: row.get(6)?,
                    scope_key: row.get(7)?,
                    history_watermark: row.get(8)?,
                })
            })
            .optional()
        })
        .map_err(|err| CoreError::cache(err.to_string()))
    }

    pub fn save_mix_snapshot(&self, snap: &StoredMixSnapshot) -> Result<(), CoreError> {
        self.save_mix_snapshots(std::slice::from_ref(snap))
    }

    /// Persists multiple mix snapshots in a single `BEGIN IMMEDIATE ... COMMIT` transaction.
    pub fn save_mix_snapshots(&self, snaps: &[StoredMixSnapshot]) -> Result<(), CoreError> {
        if snaps.is_empty() {
            return Ok(());
        }
        let conn = self.lock_conn();
        conn.execute_batch("BEGIN IMMEDIATE;")
            .map_err(|err| CoreError::cache(err.to_string()))?;
        let tx_res: Result<(), CoreError> = (|| {
            let mut stmt = conn
                .prepare_cached(
                    "INSERT OR REPLACE INTO mix_snapshots
                        (mix_id, config_version, seed, generated_at_unix, title, subtitle,
                         tracks_json, scope_key, history_watermark)
                     VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9)",
                )
                .map_err(|err| CoreError::cache(err.to_string()))?;
            for snap in snaps {
                stmt.execute(params![
                    snap.mix_id.trim(),
                    i64::from(snap.config_version),
                    snap.seed as i64,
                    snap.generated_at_unix.min(i64::MAX as u64) as i64,
                    snap.title.trim(),
                    snap.subtitle.trim(),
                    snap.tracks_json,
                    snap.scope_key.trim(),
                    snap.history_watermark.trim(),
                ])
                .map_err(|err| CoreError::cache(err.to_string()))?;
            }
            Ok(())
        })();
        match tx_res {
            Ok(()) => {
                conn.execute_batch("COMMIT;")
                    .map_err(|err| CoreError::cache(err.to_string()))?;
                self.bump_write_ops(&conn);
                Ok(())
            }
            Err(err) => {
                let _ = conn.execute_batch("ROLLBACK;");
                Err(err)
            }
        }
    }

    /// Returns `(max_play_event_id, max_feedback_updated_at_unix)` for live mix invalidation.
    pub fn current_history_watermark(&self) -> Result<(i64, i64), CoreError> {
        let conn = self.lock_conn();
        let max_ev: i64 = conn
            .prepare_cached("SELECT COALESCE(MAX(id), 0) FROM play_events")
            .and_then(|mut s| s.query_row([], |r| r.get(0)))
            .map_err(|err| CoreError::cache(err.to_string()))?;
        let max_fb: i64 = conn
            .prepare_cached("SELECT COALESCE(MAX(updated_at_unix), 0) FROM track_feedback")
            .and_then(|mut s| s.query_row([], |r| r.get(0)))
            .map_err(|err| CoreError::cache(err.to_string()))?;
        Ok((max_ev, max_fb))
    }

    /// Records explicit like/dislike feedback for a track keyed by canonical title+artist.
    pub fn set_track_feedback(
        &self,
        track_id: &str,
        title: &str,
        artist: &str,
        liked: bool,
        disliked: bool,
    ) -> Result<(), CoreError> {
        let canonical = canonical_track_key(title, artist);
        let key = if canonical.is_empty() {
            track_id.trim().to_lowercase()
        } else {
            canonical
        };
        if key.is_empty() {
            return Ok(());
        }
        let now = now_unix_secs().min(i64::MAX as u64) as i64;
        let conn = self.lock_conn();
        conn.prepare_cached(
            "INSERT OR REPLACE INTO track_feedback
                (canonical_key, track_id, liked, disliked, updated_at_unix)
             VALUES (?1, ?2, ?3, ?4, ?5)",
        )
        .and_then(|mut stmt| {
            stmt.execute(params![
                key,
                track_id.trim(),
                if liked { 1i64 } else { 0i64 },
                if disliked { 1i64 } else { 0i64 },
                now,
            ])
        })
        .map_err(|err| CoreError::cache(err.to_string()))?;
        let _ = conn.execute("DELETE FROM mix_snapshots", []);
        self.bump_write_ops(&conn);
        Ok(())
    }

    /// Batch-syncs liked tracks `(track_id, title, artist)` inside one transaction.
    /// Never overwrites rows marked `disliked = 1`, and skips already-liked rows to avoid
    /// bumping `updated_at_unix` unnecessarily. Returns the number of rows inserted or updated.
    pub fn sync_liked_tracks_batch(
        &self,
        items: &[(String, String, String)],
    ) -> Result<usize, CoreError> {
        if items.is_empty() {
            return Ok(0);
        }
        let now = now_unix_secs().min(i64::MAX as u64) as i64;
        let conn = self.lock_conn();
        conn.execute_batch("BEGIN IMMEDIATE;")
            .map_err(|err| CoreError::cache(err.to_string()))?;
        let tx_res = (|| -> Result<usize, CoreError> {
            let mut changed = 0usize;
            for (track_id, title, artist) in items {
                let tid = track_id.trim();
                let canonical = canonical_track_key(title, artist);
                let key = if canonical.is_empty() {
                    tid.to_lowercase()
                } else {
                    canonical
                };
                if key.is_empty() {
                    continue;
                }
                let existing: Option<(i64, i64)> = conn
                    .prepare_cached(
                        "SELECT liked, disliked FROM track_feedback WHERE canonical_key = ?1",
                    )
                    .and_then(|mut stmt| {
                        stmt.query_row(params![&key], |row| Ok((row.get(0)?, row.get(1)?)))
                            .optional()
                    })
                    .map_err(|err| CoreError::cache(err.to_string()))?;
                match existing {
                    Some((_, disliked)) if disliked != 0 => continue,
                    Some((liked, _)) if liked != 0 => continue,
                    Some(_) => {
                        conn.prepare_cached(
                            "UPDATE track_feedback
                             SET track_id = ?2, liked = 1, disliked = 0, updated_at_unix = ?3
                             WHERE canonical_key = ?1",
                        )
                        .and_then(|mut stmt| stmt.execute(params![&key, tid, now]))
                        .map_err(|err| CoreError::cache(err.to_string()))?;
                        changed += 1;
                    }
                    None => {
                        conn.prepare_cached(
                            "INSERT INTO track_feedback
                                (canonical_key, track_id, liked, disliked, updated_at_unix)
                             VALUES (?1, ?2, 1, 0, ?3)",
                        )
                        .and_then(|mut stmt| stmt.execute(params![&key, tid, now]))
                        .map_err(|err| CoreError::cache(err.to_string()))?;
                        changed += 1;
                    }
                }
            }
            if changed > 0 {
                let _ = conn.execute("DELETE FROM mix_snapshots", []);
            }
            conn.execute_batch("COMMIT;")
                .map_err(|err| CoreError::cache(err.to_string()))?;
            Ok(changed)
        })();
        match tx_res {
            Ok(changed) => {
                if changed > 0 {
                    self.bump_write_ops(&conn);
                }
                Ok(changed)
            }
            Err(err) => {
                let _ = conn.execute_batch("ROLLBACK;");
                Err(err)
            }
        }
    }
    pub fn list_disliked_keys(&self) -> Result<Vec<String>, CoreError> {
        let conn = self.lock_conn();
        conn.prepare_cached("SELECT canonical_key, track_id FROM track_feedback WHERE disliked = 1")
            .and_then(|mut stmt| {
                let rows = stmt.query_map([], |row| {
                    Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?))
                })?;
                let mut out = Vec::new();
                for row in rows {
                    let (canon, tid) = row?;
                    if !canon.is_empty() {
                        out.push(canon);
                    }
                    if !tid.is_empty() {
                        out.push(tid.to_lowercase());
                    }
                }
                Ok(out)
            })
            .map_err(|err| CoreError::cache(err.to_string()))
    }

    /// Lists canonical keys and track IDs explicitly marked as liked.
    pub fn list_liked_keys(&self) -> Result<Vec<String>, CoreError> {
        let conn = self.lock_conn();
        conn.prepare_cached(
            "SELECT canonical_key, track_id FROM track_feedback WHERE liked = 1 AND disliked = 0",
        )
        .and_then(|mut stmt| {
            let rows = stmt.query_map([], |row| {
                Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?))
            })?;
            let mut out = Vec::new();
            for row in rows {
                let (canon, tid) = row?;
                if !canon.is_empty() {
                    out.push(canon);
                }
                if !tid.is_empty() {
                    out.push(tid);
                }
            }
            Ok(out)
        })
        .map_err(|err| CoreError::cache(err.to_string()))
    }

    /// Aggregates persisted `taste_clusters` rows for `scope`, falling back to `"global"` if empty.
    pub fn summarize_taste_clusters(&self, scope: &str) -> Result<TasteClusterSummary, CoreError> {
        let clean_scope = scope.trim();
        let mut clusters = self.list_taste_clusters(clean_scope, None)?;
        if clusters.is_empty() && clean_scope != "global" {
            clusters = self.list_taste_clusters("global", None)?;
        }
        if clusters.is_empty() {
            return Ok(TasteClusterSummary::default());
        }

        let mut total_samples: u64 = 0;
        let mut mood_weighted: BTreeMap<String, f32> = BTreeMap::new();
        let mut weight_sum: f32 = 0.0;
        let has_positive_weight = clusters
            .iter()
            .any(|c| c.weight.is_finite() && c.weight > 0.0);

        for cluster in &clusters {
            total_samples = total_samples.saturating_add(u64::from(cluster.sample_count));
            let w = if has_positive_weight {
                if cluster.weight.is_finite() && cluster.weight > 0.0 {
                    cluster.weight
                } else {
                    0.0
                }
            } else {
                1.0
            };
            if w <= 0.0 {
                continue;
            }
            weight_sum += w;
            for (label, score) in &cluster.mood_profile {
                if !score.is_finite() {
                    continue;
                }
                *mood_weighted.entry(label.clone()).or_insert(0.0) += *score * w;
            }
        }

        let mut top_moods: Vec<(String, f32)> = if weight_sum > 0.0 {
            mood_weighted
                .into_iter()
                .map(|(label, sum)| (label, sum / weight_sum))
                .collect()
        } else {
            Vec::new()
        };
        top_moods.sort_by(|a, b| b.1.total_cmp(&a.1).then_with(|| a.0.cmp(&b.0)));

        Ok(TasteClusterSummary {
            cluster_count: clusters.len() as u32,
            total_samples,
            top_moods,
        })
    }

    /// Lists persisted multi-cluster taste centroids for `scope`, optionally filtered by `time_bucket`.
    pub fn list_taste_clusters(
        &self,
        scope: &str,
        time_bucket: Option<u8>,
    ) -> Result<Vec<TasteClusterRecord>, CoreError> {
        let conn = self.lock_conn();
        let clean_scope = scope.trim();
        let rows = match time_bucket {
            Some(bucket) => conn
                .prepare_cached(
                    "SELECT scope, time_bucket, cluster_id, model_version,
                            pos_centroid_fp16, neg_centroid_fp16, mood_profile_json,
                            energy_mean, bpm_mean, weight, sample_count, updated_at_unix
                     FROM taste_clusters
                     WHERE scope = ?1 AND time_bucket = ?2
                     ORDER BY cluster_id ASC",
                )
                .and_then(|mut stmt| {
                    stmt.query_map(
                        params![clean_scope, i64::from(bucket)],
                        parse_taste_cluster_row,
                    )?
                    .collect::<rusqlite::Result<Vec<_>>>()
                }),
            None => conn
                .prepare_cached(
                    "SELECT scope, time_bucket, cluster_id, model_version,
                            pos_centroid_fp16, neg_centroid_fp16, mood_profile_json,
                            energy_mean, bpm_mean, weight, sample_count, updated_at_unix
                     FROM taste_clusters
                     WHERE scope = ?1
                     ORDER BY time_bucket ASC, cluster_id ASC",
                )
                .and_then(|mut stmt| {
                    stmt.query_map(params![clean_scope], parse_taste_cluster_row)?
                        .collect::<rusqlite::Result<Vec<_>>>()
                }),
        }
        .map_err(|err| CoreError::cache(err.to_string()))?;
        Ok(rows)
    }

    /// Inserts or replaces a single [`TasteClusterRecord`] using packed fp16 centroid blobs.
    pub fn upsert_taste_cluster(&self, cluster: &TasteClusterRecord) -> Result<(), CoreError> {
        let pos_blob = encode_embedding_fp16(&cluster.pos_centroid);
        let neg_blob = cluster.neg_centroid.as_deref().map(encode_embedding_fp16);
        let mood_json = serde_json::to_string(&cluster.mood_profile)
            .map_err(|err| CoreError::cache(err.to_string()))?;
        let conn = self.lock_conn();
        conn.prepare_cached(
            "INSERT INTO taste_clusters (
                 scope, time_bucket, cluster_id, model_version,
                 pos_centroid_fp16, neg_centroid_fp16, mood_profile_json,
                 energy_mean, bpm_mean, weight, sample_count, updated_at_unix
             )
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12)
             ON CONFLICT(scope, time_bucket, cluster_id) DO UPDATE SET
                 model_version = excluded.model_version,
                 pos_centroid_fp16 = excluded.pos_centroid_fp16,
                 neg_centroid_fp16 = excluded.neg_centroid_fp16,
                 mood_profile_json = excluded.mood_profile_json,
                 energy_mean = excluded.energy_mean,
                 bpm_mean = excluded.bpm_mean,
                 weight = excluded.weight,
                 sample_count = excluded.sample_count,
                 updated_at_unix = excluded.updated_at_unix",
        )
        .and_then(|mut stmt| {
            stmt.execute(params![
                cluster.scope.trim(),
                i64::from(cluster.time_bucket),
                i64::from(cluster.cluster_id),
                i64::from(cluster.model_version),
                pos_blob,
                neg_blob,
                mood_json,
                f64::from(cluster.energy_mean),
                f64::from(cluster.bpm_mean),
                f64::from(cluster.weight),
                i64::from(cluster.sample_count),
                cluster.updated_at_unix,
            ])
        })
        .map_err(|err| CoreError::cache(err.to_string()))?;
        self.bump_write_ops(&conn);
        Ok(())
    }

    /// Upserts discovery candidates in a single transaction, returning the number of rows written.
    pub fn upsert_discovery_candidates(
        &self,
        candidates: &[StoredDiscoveryCandidate],
    ) -> Result<usize, CoreError> {
        if candidates.is_empty() {
            return Ok(0);
        }
        let conn = self.lock_conn();
        conn.execute_batch("BEGIN IMMEDIATE;")
            .map_err(|err| CoreError::cache(err.to_string()))?;
        let tx_res: Result<usize, CoreError> = (|| {
            let mut stmt = conn
                .prepare_cached(
                    "INSERT INTO discovery_candidates (
                         candidate_key, title, artist, artist_key, recording_mbid, artist_mbid,
                         source, seed_key, seed_cluster_id, collab_score, global_popularity,
                         tags_json, resolved_track_id, resolve_state, fetched_at_unix, expires_at_unix
                     )
                     VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13, ?14, ?15, ?16)
                     ON CONFLICT(candidate_key) DO UPDATE SET
                         title = excluded.title,
                         artist = excluded.artist,
                         artist_key = excluded.artist_key,
                         recording_mbid = COALESCE(excluded.recording_mbid, discovery_candidates.recording_mbid),
                         artist_mbid = COALESCE(excluded.artist_mbid, discovery_candidates.artist_mbid),
                         source = excluded.source,
                         seed_key = COALESCE(excluded.seed_key, discovery_candidates.seed_key),
                         seed_cluster_id = COALESCE(excluded.seed_cluster_id, discovery_candidates.seed_cluster_id),
                         collab_score = MAX(excluded.collab_score, discovery_candidates.collab_score),
                         global_popularity = MAX(excluded.global_popularity, discovery_candidates.global_popularity),
                         tags_json = excluded.tags_json,
                         resolved_track_id = COALESCE(discovery_candidates.resolved_track_id, excluded.resolved_track_id),
                         resolve_state = CASE
                             WHEN discovery_candidates.resolve_state = 'resolved' THEN 'resolved'
                             ELSE excluded.resolve_state
                         END,
                         fetched_at_unix = excluded.fetched_at_unix,
                         expires_at_unix = excluded.expires_at_unix",
                )
                .map_err(|err| CoreError::cache(err.to_string()))?;
            let mut written = 0usize;
            for c in candidates {
                let key = c.candidate_key.trim();
                if key.is_empty() {
                    continue;
                }
                let tags_json = serde_json::to_string(&c.tags).unwrap_or_else(|_| "[]".to_string());
                stmt.execute(params![
                    key,
                    c.title.trim(),
                    c.artist.trim(),
                    c.artist_key.trim(),
                    c.recording_mbid.as_deref(),
                    c.artist_mbid.as_deref(),
                    c.source.trim(),
                    c.seed_key.as_deref(),
                    c.seed_cluster_id.map(i64::from),
                    f64::from(c.collab_score),
                    f64::from(c.global_popularity),
                    tags_json,
                    c.resolved_track_id.as_deref(),
                    c.resolve_state.trim(),
                    c.fetched_at_unix,
                    c.expires_at_unix,
                ])
                .map_err(|err| CoreError::cache(err.to_string()))?;
                written += 1;
            }
            Ok(written)
        })();
        match tx_res {
            Ok(written) => {
                conn.execute_batch("COMMIT;")
                    .map_err(|err| CoreError::cache(err.to_string()))?;
                self.bump_write_ops(&conn);
                Ok(written)
            }
            Err(err) => {
                let _ = conn.execute_batch("ROLLBACK;");
                Err(err)
            }
        }
    }

    /// Lists non-expired discovery candidates ordered by descending `collab_score`.
    pub fn list_discovery_candidates(
        &self,
        resolve_state: Option<&str>,
        now_unix: i64,
        limit: usize,
    ) -> Result<Vec<StoredDiscoveryCandidate>, CoreError> {
        if limit == 0 {
            return Ok(Vec::new());
        }
        let capped = limit.clamp(1, 2_000) as i64;
        let conn = self.lock_conn();
        let rows = match resolve_state {
            Some(state) => conn
                .prepare_cached(
                    "SELECT candidate_key, title, artist, artist_key, recording_mbid, artist_mbid,
                            source, seed_key, seed_cluster_id, collab_score, global_popularity,
                            tags_json, resolved_track_id, resolve_state, fetched_at_unix, expires_at_unix
                     FROM discovery_candidates
                     WHERE resolve_state = ?1 AND expires_at_unix > ?2
                     ORDER BY collab_score DESC, fetched_at_unix DESC
                     LIMIT ?3",
                )
                .and_then(|mut stmt| {
                    stmt.query_map(params![state.trim(), now_unix, capped], parse_discovery_candidate_row)?
                        .collect::<rusqlite::Result<Vec<_>>>()
                }),
            None => conn
                .prepare_cached(
                    "SELECT candidate_key, title, artist, artist_key, recording_mbid, artist_mbid,
                            source, seed_key, seed_cluster_id, collab_score, global_popularity,
                            tags_json, resolved_track_id, resolve_state, fetched_at_unix, expires_at_unix
                     FROM discovery_candidates
                     WHERE expires_at_unix > ?1
                     ORDER BY collab_score DESC, fetched_at_unix DESC
                     LIMIT ?2",
                )
                .and_then(|mut stmt| {
                    stmt.query_map(params![now_unix, capped], parse_discovery_candidate_row)?
                        .collect::<rusqlite::Result<Vec<_>>>()
                }),
        }
        .map_err(|err| CoreError::cache(err.to_string()))?;
        Ok(rows)
    }

    /// Marks a discovery candidate as resolved to a playable provider `track_id`.
    pub fn mark_discovery_candidate_resolved(
        &self,
        candidate_key: &str,
        track_id: &str,
    ) -> Result<(), CoreError> {
        let conn = self.lock_conn();
        conn.prepare_cached(
            "UPDATE discovery_candidates
             SET resolved_track_id = ?2, resolve_state = 'resolved'
             WHERE candidate_key = ?1",
        )
        .and_then(|mut stmt| stmt.execute(params![candidate_key.trim(), track_id.trim()]))
        .map_err(|err| CoreError::cache(err.to_string()))?;
        Ok(())
    }

    /// Marks a discovery candidate as `not_found` after provider resolution failed.
    pub fn mark_discovery_candidate_not_found(&self, candidate_key: &str) -> Result<(), CoreError> {
        let conn = self.lock_conn();
        conn.prepare_cached(
            "UPDATE discovery_candidates
             SET resolve_state = 'not_found'
             WHERE candidate_key = ?1",
        )
        .and_then(|mut stmt| stmt.execute(params![candidate_key.trim()]))
        .map_err(|err| CoreError::cache(err.to_string()))?;
        Ok(())
    }

    /// Counts discovery candidates, optionally filtered by `resolve_state`.
    pub fn count_discovery_candidates(
        &self,
        resolve_state: Option<&str>,
    ) -> Result<u64, CoreError> {
        let conn = self.lock_conn();
        let count: i64 = match resolve_state {
            Some(state) => conn
                .prepare_cached(
                    "SELECT COUNT(*) FROM discovery_candidates WHERE resolve_state = ?1",
                )
                .and_then(|mut stmt| stmt.query_row(params![state.trim()], |r| r.get(0))),
            None => conn
                .prepare_cached("SELECT COUNT(*) FROM discovery_candidates")
                .and_then(|mut stmt| stmt.query_row([], |r| r.get(0))),
        }
        .map_err(|err| CoreError::cache(err.to_string()))?;
        Ok(count.max(0) as u64)
    }

    /// Deletes expired rows from `discovery_candidates`, returning the count removed.
    pub fn prune_expired_discovery_candidates(&self, now_unix: i64) -> Result<usize, CoreError> {
        let conn = self.lock_conn();
        conn.prepare_cached("DELETE FROM discovery_candidates WHERE expires_at_unix <= ?1")
            .and_then(|mut stmt| stmt.execute(params![now_unix]))
            .map_err(|err| CoreError::cache(err.to_string()))
    }

    /// Records a mix impression, click, play, skip, or dismissal in `mix_exposure_log`.
    pub fn record_mix_exposure(
        &self,
        canonical_key: &str,
        mix_id: &str,
        shown_at_unix: i64,
        outcome: &str,
    ) -> Result<(), CoreError> {
        let ck = canonical_key.trim();
        if ck.is_empty() {
            return Ok(());
        }
        let mix = mix_id.trim();
        let out = outcome.trim();
        let conn = self.lock_conn();
        if out == "shown" {
            let window_start = shown_at_unix.saturating_sub(12 * 3600);
            let exists: Option<i64> = conn
                .prepare_cached(
                    "SELECT 1 FROM mix_exposure_log
                     WHERE canonical_key = ?1
                       AND mix_id = ?2
                       AND outcome = 'shown'
                       AND shown_at_unix >= ?3
                     LIMIT 1",
                )
                .and_then(|mut stmt| {
                    stmt.query_row(params![ck, mix, window_start], |r| r.get(0))
                        .optional()
                })
                .map_err(|err| CoreError::cache(err.to_string()))?;
            if exists.is_some() {
                return Ok(());
            }
        }
        conn.prepare_cached(
            "INSERT INTO mix_exposure_log (canonical_key, mix_id, shown_at_unix, outcome)
             VALUES (?1, ?2, ?3, ?4)
             ON CONFLICT(canonical_key, mix_id, shown_at_unix) DO UPDATE SET
                 outcome = excluded.outcome",
        )
        .and_then(|mut stmt| stmt.execute(params![ck, mix, shown_at_unix, out]))
        .map_err(|err| CoreError::cache(err.to_string()))?;
        self.bump_write_ops(&conn);
        Ok(())
    }

    /// Lists exposure log rows with `shown_at_unix >= since_unix` (newest first).
    pub fn list_recent_mix_exposures(
        &self,
        since_unix: i64,
    ) -> Result<Vec<MixExposureRecord>, CoreError> {
        let conn = self.lock_conn();
        conn.prepare_cached(
            "SELECT canonical_key, mix_id, shown_at_unix, outcome
             FROM mix_exposure_log
             WHERE shown_at_unix >= ?1
             ORDER BY shown_at_unix DESC",
        )
        .and_then(|mut stmt| {
            stmt.query_map(params![since_unix], |r| {
                Ok(MixExposureRecord {
                    canonical_key: r.get(0)?,
                    mix_id: r.get(1)?,
                    shown_at_unix: r.get(2)?,
                    outcome: r.get(3)?,
                })
            })?
            .collect::<rusqlite::Result<Vec<_>>>()
        })
        .map_err(|err| CoreError::cache(err.to_string()))
    }

    /// Returns `true` if `canonical_key` was permanently dismissed or disliked.
    pub fn is_track_dismissed(&self, canonical_key: &str) -> Result<bool, CoreError> {
        let ck = canonical_key.trim().to_lowercase();
        if ck.is_empty() {
            return Ok(false);
        }
        let conn = self.lock_conn();
        let dismissed_log: Option<i64> = conn
            .prepare_cached(
                "SELECT 1 FROM mix_exposure_log
                 WHERE lower(canonical_key) = ?1 AND outcome = 'dismissed'
                 LIMIT 1",
            )
            .and_then(|mut stmt| stmt.query_row(params![&ck], |r| r.get(0)).optional())
            .map_err(|err| CoreError::cache(err.to_string()))?;
        if dismissed_log.is_some() {
            return Ok(true);
        }
        let disliked_fb: Option<i64> = conn
            .prepare_cached(
                "SELECT 1 FROM track_feedback
                 WHERE (lower(canonical_key) = ?1 OR lower(track_id) = ?1) AND disliked = 1
                 LIMIT 1",
            )
            .and_then(|mut stmt| stmt.query_row(params![&ck], |r| r.get(0)).optional())
            .map_err(|err| CoreError::cache(err.to_string()))?;
        Ok(disliked_fb.is_some())
    }

    /// Stores a verified cross-provider track resolution in `provider_track_map`.
    pub fn upsert_provider_track_map(
        &self,
        entry: &ProviderTrackMapRecord,
    ) -> Result<(), CoreError> {
        let ck = entry.canonical_key.trim();
        let scope = entry.provider_scope.trim();
        if ck.is_empty() || scope.is_empty() {
            return Ok(());
        }
        let conn = self.lock_conn();
        conn.prepare_cached(
            "INSERT INTO provider_track_map (
                 canonical_key, provider_scope, track_id, recording_mbid, artist_mbid,
                 duration_secs, confidence, verified_at_unix
             )
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8)
             ON CONFLICT(canonical_key, provider_scope) DO UPDATE SET
                 track_id = excluded.track_id,
                 recording_mbid = COALESCE(excluded.recording_mbid, provider_track_map.recording_mbid),
                 artist_mbid = COALESCE(excluded.artist_mbid, provider_track_map.artist_mbid),
                 duration_secs = COALESCE(excluded.duration_secs, provider_track_map.duration_secs),
                 confidence = excluded.confidence,
                 verified_at_unix = excluded.verified_at_unix",
        )
        .and_then(|mut stmt| {
            stmt.execute(params![
                ck,
                scope,
                entry.track_id.trim(),
                entry.recording_mbid.as_deref(),
                entry.artist_mbid.as_deref(),
                entry.duration_secs.map(|d| d.min(i64::MAX as u64) as i64),
                f64::from(entry.confidence),
                entry.verified_at_unix,
            ])
        })
        .map_err(|err| CoreError::cache(err.to_string()))?;
        self.bump_write_ops(&conn);
        Ok(())
    }

    /// Looks up a cached cross-provider track mapping for `(canonical_key, provider_scope)`.
    pub fn lookup_provider_track_map(
        &self,
        canonical_key: &str,
        provider_scope: &str,
    ) -> Result<Option<ProviderTrackMapRecord>, CoreError> {
        let conn = self.lock_conn();
        conn.prepare_cached(
            "SELECT canonical_key, provider_scope, track_id, recording_mbid, artist_mbid,
                    duration_secs, confidence, verified_at_unix
             FROM provider_track_map
             WHERE canonical_key = ?1 AND provider_scope = ?2",
        )
        .and_then(|mut stmt| {
            stmt.query_row(params![canonical_key.trim(), provider_scope.trim()], |r| {
                Ok(ProviderTrackMapRecord {
                    canonical_key: r.get(0)?,
                    provider_scope: r.get(1)?,
                    track_id: r.get(2)?,
                    recording_mbid: r.get(3)?,
                    artist_mbid: r.get(4)?,
                    duration_secs: r.get::<_, Option<i64>>(5)?.map(|d| d.max(0) as u64),
                    confidence: r.get::<_, f64>(6)? as f32,
                    verified_at_unix: r.get(7)?,
                })
            })
            .optional()
        })
        .map_err(|err| CoreError::cache(err.to_string()))
    }

    /// Loads persisted contextual bandit weights for `bucket_key`.
    pub fn get_mix_bandit_state(
        &self,
        bucket_key: &str,
    ) -> Result<Option<BanditStateRecord>, CoreError> {
        let conn = self.lock_conn();
        conn.prepare_cached(
            "SELECT bucket_key, w_collab, w_audio_cos, w_mood_fit, w_novelty,
                    reward_ema, updates, updated_at_unix
             FROM mix_bandit_state
             WHERE bucket_key = ?1",
        )
        .and_then(|mut stmt| {
            stmt.query_row(params![bucket_key.trim()], |r| {
                Ok(BanditStateRecord {
                    bucket_key: r.get(0)?,
                    w_collab: r.get::<_, f64>(1)? as f32,
                    w_audio_cos: r.get::<_, f64>(2)? as f32,
                    w_mood_fit: r.get::<_, f64>(3)? as f32,
                    w_novelty: r.get::<_, f64>(4)? as f32,
                    reward_ema: r.get::<_, f64>(5)? as f32,
                    updates: r.get::<_, i64>(6)?.max(0) as u32,
                    updated_at_unix: r.get(7)?,
                })
            })
            .optional()
        })
        .map_err(|err| CoreError::cache(err.to_string()))
    }

    /// Inserts or updates contextual bandit weights in `mix_bandit_state`.
    pub fn upsert_mix_bandit_state(&self, state: &BanditStateRecord) -> Result<(), CoreError> {
        let conn = self.lock_conn();
        conn.prepare_cached(
            "INSERT INTO mix_bandit_state (
                 bucket_key, w_collab, w_audio_cos, w_mood_fit, w_novelty,
                 reward_ema, updates, updated_at_unix
             )
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8)
             ON CONFLICT(bucket_key) DO UPDATE SET
                 w_collab = excluded.w_collab,
                 w_audio_cos = excluded.w_audio_cos,
                 w_mood_fit = excluded.w_mood_fit,
                 w_novelty = excluded.w_novelty,
                 reward_ema = excluded.reward_ema,
                 updates = excluded.updates,
                 updated_at_unix = excluded.updated_at_unix",
        )
        .and_then(|mut stmt| {
            stmt.execute(params![
                state.bucket_key.trim(),
                f64::from(state.w_collab),
                f64::from(state.w_audio_cos),
                f64::from(state.w_mood_fit),
                f64::from(state.w_novelty),
                f64::from(state.reward_ema),
                i64::from(state.updates),
                state.updated_at_unix,
            ])
        })
        .map_err(|err| CoreError::cache(err.to_string()))?;
        self.bump_write_ops(&conn);
        Ok(())
    }

    /// Returns `true` if `canonical_key` has a `completed` or `partial` listen at or after `since_unix`.
    pub fn has_listened_recently(
        &self,
        canonical_key: &str,
        since_unix: i64,
    ) -> Result<bool, CoreError> {
        let ck = canonical_key.trim();
        if ck.is_empty() {
            return Ok(false);
        }
        let conn = self.lock_conn();
        let found: Option<i64> = conn
            .prepare_cached(
                "SELECT 1 FROM play_events
                 WHERE canonical_key = ?1
                   AND played_at_unix >= ?2
                   AND outcome IN ('completed', 'partial')
                 LIMIT 1",
            )
            .and_then(|mut stmt| {
                stmt.query_row(params![ck, since_unix], |r| r.get(0))
                    .optional()
            })
            .map_err(|err| CoreError::cache(err.to_string()))?;
        Ok(found.is_some())
    }

    pub fn clear_mix_snapshots(&self) -> Result<(), CoreError> {
        let conn = self.lock_conn();
        conn.execute("DELETE FROM mix_snapshots", [])
            .map_err(|err| CoreError::cache(err.to_string()))?;
        Ok(())
    }

    pub fn is_history_paused(&self) -> Result<bool, CoreError> {
        self.is_mix_history_paused()
    }

    pub fn is_mix_history_paused(&self) -> Result<bool, CoreError> {
        let conn = self.lock_conn();
        is_history_paused_conn(&conn)
    }

    pub fn set_mix_history_paused(&self, paused: bool) -> Result<(), CoreError> {
        let conn = self.lock_conn();
        conn.execute(
            "INSERT OR REPLACE INTO mix_settings (key, value) VALUES ('history_paused', ?1)",
            params![if paused { "true" } else { "false" }],
        )
        .map_err(|err| CoreError::cache(err.to_string()))?;
        Ok(())
    }

    /// Clears all local listening history, derived affinities, taste clusters, and cached mix
    /// snapshots, then checkpoints WAL (privacy reset).
    pub fn clear_mix_history(&self) -> Result<(), CoreError> {
        let conn = self.lock_conn();
        let now = now_unix_secs().to_string();
        conn.execute_batch(
            "BEGIN IMMEDIATE;
             DELETE FROM play_events;
             DELETE FROM mix_snapshots;
             DELETE FROM track_affinity;
             DELETE FROM artist_affinity;
             DELETE FROM taste_clusters;
             DELETE FROM discovery_candidates;
             DELETE FROM mix_exposure_log;
             DELETE FROM mix_bandit_state;
             COMMIT;",
        )
        .map_err(|err| CoreError::cache(err.to_string()))?;
        conn.execute(
            "INSERT OR REPLACE INTO mix_settings (key, value) VALUES ('last_reset_unix', ?1)",
            params![now],
        )
        .map_err(|err| CoreError::cache(err.to_string()))?;
        let _ = conn.execute_batch("PRAGMA wal_checkpoint(TRUNCATE); PRAGMA optimize;");
        Ok(())
    }

    /// Queries an offline listening summary for `window` relative to the current system clock.
    pub fn query_summary(&self, window: StatsWindow) -> Result<StatsSummary, CoreError> {
        self.query_summary_at(window, now_unix_secs())
    }

    /// Queries an offline listening summary for `window` anchored at `now_unix`.
    pub fn query_summary_at(
        &self,
        window: StatsWindow,
        now_unix: u64,
    ) -> Result<StatsSummary, CoreError> {
        let start_unix = window.start_unix(now_unix).min(i64::MAX as u64) as i64;
        let end_unix = now_unix.min(i64::MAX as u64) as i64;
        let conn = self.lock_conn();

        let (total_plays, total_played_secs, unique_tracks, unique_artists): (i64, i64, i64, i64) =
            conn.prepare_cached(
                "SELECT
                    COUNT(*),
                    COALESCE(SUM(played_secs), 0),
                    COUNT(DISTINCT NULLIF(track_id, '')),
                    COUNT(DISTINCT NULLIF(artist, ''))
                 FROM play_events
                 WHERE played_at_unix >= ?1 AND played_at_unix <= ?2
                   AND outcome IN ('completed', 'partial')",
            )
            .and_then(|mut stmt| {
                stmt.query_row(params![start_unix, end_unix], |row| {
                    Ok((row.get(0)?, row.get(1)?, row.get(2)?, row.get(3)?))
                })
            })
            .map_err(|err| CoreError::cache(err.to_string()))?;

        let top_artists = conn
            .prepare_cached(
                "SELECT artist, COUNT(*) AS plays, COALESCE(SUM(played_secs), 0) AS secs
                 FROM play_events
                 WHERE played_at_unix >= ?1 AND played_at_unix <= ?2 AND artist != ''
                   AND outcome IN ('completed', 'partial')
                 GROUP BY artist
                 ORDER BY plays DESC, secs DESC, artist ASC
                 LIMIT ?3",
            )
            .and_then(|mut stmt| {
                stmt.query_map(params![start_unix, end_unix, TOP_LIMIT as i64], |row| {
                    let secs = row.get::<_, i64>(2)?.max(0) as u64;
                    Ok(ArtistStat {
                        artist: row.get(0)?,
                        plays: row.get::<_, i64>(1)?.max(0) as u64,
                        minutes: secs / 60,
                    })
                })?
                .collect::<rusqlite::Result<Vec<_>>>()
            })
            .map_err(|err| CoreError::cache(err.to_string()))?;

        let top_tracks = conn
            .prepare_cached(
                "SELECT track_id, title, artist, album, source_tag, COUNT(*) AS plays, COALESCE(SUM(played_secs), 0) AS secs
                 FROM play_events
                 WHERE played_at_unix >= ?1 AND played_at_unix <= ?2 AND title != ''
                   AND outcome IN ('completed', 'partial')
                 GROUP BY track_id, title, artist
                 ORDER BY plays DESC, secs DESC, title ASC
                 LIMIT ?3",
            )
            .and_then(|mut stmt| {
                stmt.query_map(params![start_unix, end_unix, TOP_LIMIT as i64], |row| {
                    let secs = row.get::<_, i64>(6)?.max(0) as u64;
                    Ok(TrackStat {
                        track_id: row.get(0)?,
                        title: row.get(1)?,
                        artist: row.get(2)?,
                        album: row.get(3)?,
                        source_tag: row.get(4)?,
                        plays: row.get::<_, i64>(5)?.max(0) as u64,
                        minutes: secs / 60,
                    })
                })?
                .collect::<rusqlite::Result<Vec<_>>>()
            })
            .map_err(|err| CoreError::cache(err.to_string()))?;

        let top_albums = conn
            .prepare_cached(
                "SELECT album, artist, COUNT(*) AS plays, COALESCE(SUM(played_secs), 0) AS secs
                 FROM play_events
                 WHERE played_at_unix >= ?1 AND played_at_unix <= ?2 AND album != ''
                   AND outcome IN ('completed', 'partial')
                 GROUP BY album, artist
                 ORDER BY plays DESC, secs DESC, album ASC
                 LIMIT ?3",
            )
            .and_then(|mut stmt| {
                stmt.query_map(params![start_unix, end_unix, TOP_LIMIT as i64], |row| {
                    let secs = row.get::<_, i64>(3)?.max(0) as u64;
                    Ok(AlbumStat {
                        album: row.get(0)?,
                        artist: row.get(1)?,
                        plays: row.get::<_, i64>(2)?.max(0) as u64,
                        minutes: secs / 60,
                    })
                })?
                .collect::<rusqlite::Result<Vec<_>>>()
            })
            .map_err(|err| CoreError::cache(err.to_string()))?;

        let source_breakdown = conn
            .prepare_cached(
                "SELECT CASE WHEN source_tag = '' THEN 'UNK' ELSE source_tag END AS tag,
                        COUNT(*) AS plays,
                        COALESCE(SUM(played_secs), 0) AS secs
                 FROM play_events
                 WHERE played_at_unix >= ?1 AND played_at_unix <= ?2
                   AND outcome IN ('completed', 'partial')
                 GROUP BY tag
                 ORDER BY plays DESC, secs DESC, tag ASC",
            )
            .and_then(|mut stmt| {
                stmt.query_map(params![start_unix, end_unix], |row| {
                    let secs = row.get::<_, i64>(2)?.max(0) as u64;
                    Ok(SourceStat {
                        source_tag: row.get(0)?,
                        plays: row.get::<_, i64>(1)?.max(0) as u64,
                        minutes: secs / 60,
                    })
                })?
                .collect::<rusqlite::Result<Vec<_>>>()
            })
            .map_err(|err| CoreError::cache(err.to_string()))?;

        let days: BTreeSet<u64> = conn
            .prepare_cached(
                "SELECT DISTINCT played_at_unix / 86400
                 FROM play_events
                 WHERE played_at_unix >= ?1 AND played_at_unix <= ?2
                   AND outcome IN ('completed', 'partial')",
            )
            .and_then(|mut stmt| {
                stmt.query_map(params![start_unix, end_unix], |row| {
                    Ok(row.get::<_, i64>(0)?.max(0) as u64)
                })?
                .collect::<rusqlite::Result<BTreeSet<u64>>>()
            })
            .map_err(|err| CoreError::cache(err.to_string()))?;

        let streak_days = compute_streak_days(&days, now_unix / 86_400);

        Ok(StatsSummary {
            total_plays: total_plays.max(0) as u64,
            total_minutes: (total_played_secs.max(0) as u64) / 60,
            unique_tracks: unique_tracks.max(0) as u64,
            unique_artists: unique_artists.max(0) as u64,
            streak_days,
            top_artists,
            top_tracks,
            top_albums,
            source_breakdown,
        })
    }
}

/// Counts consecutive UTC days with plays ending at `today_day` or `today_day - 1`.
pub fn compute_streak_days(days: &BTreeSet<u64>, today_day: u64) -> u64 {
    let Some(&latest) = days.iter().next_back() else {
        return 0;
    };
    if latest < today_day.saturating_sub(1) {
        return 0;
    }
    let mut streak = 0u64;
    let mut cursor = latest;
    loop {
        if days.contains(&cursor) {
            streak += 1;
            if cursor == 0 {
                break;
            }
            cursor -= 1;
        } else {
            break;
        }
    }
    streak
}

fn ensure_play_events_columns(conn: &Connection) -> Result<(), CoreError> {
    let mut existing_cols = BTreeSet::new();
    {
        let mut stmt = conn
            .prepare("PRAGMA table_info(play_events)")
            .map_err(|err| CoreError::cache(err.to_string()))?;
        let rows = stmt
            .query_map([], |row| row.get::<_, String>(1))
            .map_err(|err| CoreError::cache(err.to_string()))?;
        for col in rows.flatten() {
            existing_cols.insert(col);
        }
    }
    let required = [
        ("canonical_key", "TEXT NOT NULL DEFAULT ''"),
        ("outcome", "TEXT NOT NULL DEFAULT 'completed'"),
        ("local_hour", "INTEGER NOT NULL DEFAULT -1"),
        ("session_id", "INTEGER NOT NULL DEFAULT 0"),
        ("manual_select", "INTEGER NOT NULL DEFAULT 0"),
        ("thumbnail_url", "TEXT NOT NULL DEFAULT ''"),
        ("provider_scope", "TEXT NOT NULL DEFAULT ''"),
        ("context_source", "TEXT NOT NULL DEFAULT ''"),
        ("completed_ratio", "REAL NOT NULL DEFAULT 0.0"),
    ];
    for (name, spec) in required {
        if !existing_cols.contains(name) {
            conn.execute(
                &format!("ALTER TABLE play_events ADD COLUMN {name} {spec}"),
                [],
            )
            .map_err(|err| CoreError::cache(err.to_string()))?;
        }
    }
    Ok(())
}

fn migrate_stats_v2(conn: &Connection) -> Result<(), CoreError> {
    let mut existing_cols = BTreeSet::new();
    {
        let mut stmt = conn
            .prepare("PRAGMA table_info(play_events)")
            .map_err(|err| CoreError::cache(err.to_string()))?;
        let rows = stmt
            .query_map([], |row| row.get::<_, String>(1))
            .map_err(|err| CoreError::cache(err.to_string()))?;
        for col in rows.flatten() {
            existing_cols.insert(col);
        }
    }
    let additions = [
        ("canonical_key", "TEXT NOT NULL DEFAULT ''"),
        ("outcome", "TEXT NOT NULL DEFAULT 'completed'"),
        ("local_hour", "INTEGER NOT NULL DEFAULT -1"),
        ("session_id", "INTEGER NOT NULL DEFAULT 0"),
        ("manual_select", "INTEGER NOT NULL DEFAULT 0"),
        ("thumbnail_url", "TEXT NOT NULL DEFAULT ''"),
    ];
    conn.execute_batch("BEGIN IMMEDIATE;")
        .map_err(|err| CoreError::cache(err.to_string()))?;
    for (name, spec) in additions {
        if !existing_cols.contains(name) {
            if let Err(err) = conn.execute(
                &format!("ALTER TABLE play_events ADD COLUMN {name} {spec}"),
                [],
            ) {
                let _ = conn.execute_batch("ROLLBACK;");
                return Err(CoreError::cache(err.to_string()));
            }
        }
    }
    if let Err(err) = conn.execute_batch(
        "CREATE INDEX IF NOT EXISTS play_events_canonical_idx ON play_events(canonical_key);
         CREATE INDEX IF NOT EXISTS play_events_session_idx ON play_events(session_id);
         CREATE TABLE IF NOT EXISTS mix_exclusions (
             scope TEXT NOT NULL,
             key TEXT NOT NULL,
             display_label TEXT NOT NULL DEFAULT '',
             created_at_unix INTEGER NOT NULL,
             PRIMARY KEY (scope, key)
         );
         CREATE TABLE IF NOT EXISTS mix_snapshots (
             mix_id TEXT PRIMARY KEY,
             config_version INTEGER NOT NULL,
             seed INTEGER NOT NULL,
             generated_at_unix INTEGER NOT NULL,
             title TEXT NOT NULL,
             subtitle TEXT NOT NULL,
             tracks_json TEXT NOT NULL
         );
         CREATE TABLE IF NOT EXISTS mix_settings (
             key TEXT PRIMARY KEY,
             value TEXT NOT NULL
         );
         PRAGMA user_version = 2;
         COMMIT;",
    ) {
        let _ = conn.execute_batch("ROLLBACK;");
        return Err(CoreError::cache(err.to_string()));
    }
    Ok(())
}

fn ensure_table_column(
    conn: &Connection,
    table: &str,
    column: &str,
    spec: &str,
) -> Result<(), CoreError> {
    let mut exists = false;
    {
        let mut stmt = conn
            .prepare(&format!("PRAGMA table_info({table})"))
            .map_err(|err| CoreError::cache(err.to_string()))?;
        let rows = stmt
            .query_map([], |row| row.get::<_, String>(1))
            .map_err(|err| CoreError::cache(err.to_string()))?;
        for col in rows.flatten() {
            if col == column {
                exists = true;
                break;
            }
        }
    }
    if !exists {
        conn.execute(
            &format!("ALTER TABLE {table} ADD COLUMN {column} {spec}"),
            [],
        )
        .map_err(|err| CoreError::cache(err.to_string()))?;
    }
    Ok(())
}

fn hour_to_bucket_idx(hour: Option<u8>) -> Option<usize> {
    hour.filter(|&h| h < 24).map(|h| match h {
        6..=11 => 0,
        12..=17 => 1,
        18..=22 => 2,
        _ => 3,
    })
}

#[allow(clippy::too_many_arguments)]
fn update_track_affinity_conn(
    conn: &Connection,
    canonical_key: &str,
    track_id: &str,
    title: &str,
    artist: &str,
    album: &str,
    source_tag: &str,
    thumbnail_url: &str,
    outcome: PlayOutcome,
    played_secs: u64,
    played_at_unix: u64,
    local_hour: Option<u8>,
    manual_select: bool,
    now_i64: i64,
) -> Result<(), CoreError> {
    let existing: Option<(i64, i64, i64, i64, i64, i64, String)> = conn
        .prepare_cached(
            "SELECT completed_count, partial_count, skip_count, manual_count,
                    total_played_secs, last_played_unix, hour_hist_json
             FROM track_affinity WHERE canonical_key = ?1",
        )
        .and_then(|mut s| {
            s.query_row(params![canonical_key], |r| {
                Ok((
                    r.get(0)?,
                    r.get(1)?,
                    r.get(2)?,
                    r.get(3)?,
                    r.get(4)?,
                    r.get(5)?,
                    r.get(6)?,
                ))
            })
            .optional()
        })
        .map_err(|err| CoreError::cache(err.to_string()))?;

    let (mut completed, mut partial, mut skips, mut manual, mut total_secs, mut last_ts, mut hist) =
        match existing {
            Some((c, p, s, m, t, l, h_json)) => {
                let parsed = serde_json::from_str::<[u32; 4]>(&h_json).unwrap_or([0; 4]);
                (c, p, s, m, t, l, parsed)
            }
            None => (0, 0, 0, 0, 0, 0, [0; 4]),
        };

    match outcome {
        PlayOutcome::Completed => completed += 1,
        PlayOutcome::Partial => partial += 1,
        PlayOutcome::EarlySkip => skips += 1,
        PlayOutcome::Browsed => {}
    }
    if manual_select && matches!(outcome, PlayOutcome::Completed | PlayOutcome::Partial) {
        manual += 1;
    }
    total_secs = total_secs.saturating_add(played_secs.min(i64::MAX as u64) as i64);
    last_ts = last_ts.max(played_at_unix.min(i64::MAX as u64) as i64);
    if matches!(outcome, PlayOutcome::Completed | PlayOutcome::Partial) {
        if let Some(idx) = hour_to_bucket_idx(local_hour) {
            hist[idx] = hist[idx].saturating_add(1);
        }
    }
    let affinity_score =
        (completed as f64) * 1.0 + (partial as f64) * 0.35 + (manual as f64) * 0.40
            - (skips as f64) * 0.85;
    let hist_json = serde_json::to_string(&hist).unwrap_or_else(|_| "[0,0,0,0]".to_string());

    conn.prepare_cached(
        "INSERT INTO track_affinity (
            canonical_key, track_id, title, artist, album, source_tag, thumbnail_url,
            completed_count, partial_count, skip_count, manual_count, total_played_secs,
            last_played_unix, hour_hist_json, affinity_score, updated_at_unix
         ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13, ?14, ?15, ?16)
         ON CONFLICT(canonical_key) DO UPDATE SET
            track_id = CASE WHEN excluded.track_id != '' THEN excluded.track_id ELSE track_affinity.track_id END,
            title = CASE WHEN excluded.title != '' THEN excluded.title ELSE track_affinity.title END,
            artist = CASE WHEN excluded.artist != '' THEN excluded.artist ELSE track_affinity.artist END,
            album = CASE WHEN excluded.album != '' THEN excluded.album ELSE track_affinity.album END,
            source_tag = CASE WHEN excluded.source_tag != '' THEN excluded.source_tag ELSE track_affinity.source_tag END,
            thumbnail_url = CASE WHEN excluded.thumbnail_url != '' THEN excluded.thumbnail_url ELSE track_affinity.thumbnail_url END,
            completed_count = excluded.completed_count,
            partial_count = excluded.partial_count,
            skip_count = excluded.skip_count,
            manual_count = excluded.manual_count,
            total_played_secs = excluded.total_played_secs,
            last_played_unix = excluded.last_played_unix,
            hour_hist_json = excluded.hour_hist_json,
            affinity_score = excluded.affinity_score,
            updated_at_unix = excluded.updated_at_unix",
    )
    .and_then(|mut s| {
        s.execute(params![
            canonical_key,
            track_id,
            title,
            artist,
            album,
            source_tag,
            thumbnail_url,
            completed,
            partial,
            skips,
            manual,
            total_secs,
            last_ts,
            hist_json,
            affinity_score,
            now_i64,
        ])
    })
    .map(|_| ())
    .map_err(|err| CoreError::cache(err.to_string()))
}

fn update_artist_affinity_conn(
    conn: &Connection,
    artist_key: &str,
    display_name: &str,
    outcome: PlayOutcome,
    played_secs: u64,
    played_at_unix: u64,
    now_i64: i64,
) -> Result<(), CoreError> {
    let existing: Option<(i64, i64, i64, i64)> = conn
        .prepare_cached(
            "SELECT completed_count, skip_count, total_played_secs, last_played_unix
             FROM artist_affinity WHERE artist_key = ?1",
        )
        .and_then(|mut s| {
            s.query_row(params![artist_key], |r| {
                Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?))
            })
            .optional()
        })
        .map_err(|err| CoreError::cache(err.to_string()))?;

    let (mut completed, mut skips, mut total_secs, mut last_ts) = existing.unwrap_or((0, 0, 0, 0));
    match outcome {
        PlayOutcome::Completed => completed += 1,
        PlayOutcome::EarlySkip => skips += 1,
        PlayOutcome::Partial | PlayOutcome::Browsed => {}
    }
    total_secs = total_secs.saturating_add(played_secs.min(i64::MAX as u64) as i64);
    last_ts = last_ts.max(played_at_unix.min(i64::MAX as u64) as i64);
    let affinity_score = (completed as f64) * 1.0 - (skips as f64) * 0.85;

    conn.prepare_cached(
        "INSERT INTO artist_affinity (
            artist_key, display_name, completed_count, skip_count,
            total_played_secs, last_played_unix, affinity_score, updated_at_unix
         ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8)
         ON CONFLICT(artist_key) DO UPDATE SET
            display_name = CASE WHEN excluded.display_name != '' THEN excluded.display_name ELSE artist_affinity.display_name END,
            completed_count = excluded.completed_count,
            skip_count = excluded.skip_count,
            total_played_secs = excluded.total_played_secs,
            last_played_unix = excluded.last_played_unix,
            affinity_score = excluded.affinity_score,
            updated_at_unix = excluded.updated_at_unix",
    )
    .and_then(|mut s| {
        s.execute(params![
            artist_key,
            display_name,
            completed,
            skips,
            total_secs,
            last_ts,
            affinity_score,
            now_i64,
        ])
    })
    .map(|_| ())
    .map_err(|err| CoreError::cache(err.to_string()))
}

fn migrate_stats_v3(conn: &Connection) -> Result<(), CoreError> {
    conn.execute_batch("BEGIN IMMEDIATE;")
        .map_err(|err| CoreError::cache(err.to_string()))?;
    let tx_res: Result<(), CoreError> = (|| {
        ensure_table_column(
            conn,
            "play_events",
            "provider_scope",
            "TEXT NOT NULL DEFAULT ''",
        )?;
        ensure_table_column(
            conn,
            "play_events",
            "context_source",
            "TEXT NOT NULL DEFAULT ''",
        )?;
        ensure_table_column(
            conn,
            "play_events",
            "completed_ratio",
            "REAL NOT NULL DEFAULT 0.0",
        )?;
        ensure_table_column(
            conn,
            "mix_snapshots",
            "scope_key",
            "TEXT NOT NULL DEFAULT ''",
        )?;
        ensure_table_column(
            conn,
            "mix_snapshots",
            "history_watermark",
            "TEXT NOT NULL DEFAULT ''",
        )?;

        conn.execute_batch(
            "CREATE INDEX IF NOT EXISTS play_events_outcome_time_idx
                 ON play_events(outcome, played_at_unix DESC, id DESC);
             CREATE INDEX IF NOT EXISTS play_events_time_id_idx
                 ON play_events(played_at_unix DESC, id DESC);
             CREATE INDEX IF NOT EXISTS play_events_source_time_idx
                 ON play_events(source_tag, played_at_unix DESC);
             CREATE TABLE IF NOT EXISTS track_affinity (
                 canonical_key TEXT PRIMARY KEY,
                 track_id TEXT NOT NULL,
                 title TEXT NOT NULL,
                 artist TEXT NOT NULL,
                 album TEXT NOT NULL DEFAULT '',
                 source_tag TEXT NOT NULL DEFAULT '',
                 thumbnail_url TEXT NOT NULL DEFAULT '',
                 completed_count INTEGER NOT NULL DEFAULT 0,
                 partial_count INTEGER NOT NULL DEFAULT 0,
                 skip_count INTEGER NOT NULL DEFAULT 0,
                 manual_count INTEGER NOT NULL DEFAULT 0,
                 total_played_secs INTEGER NOT NULL DEFAULT 0,
                 last_played_unix INTEGER NOT NULL DEFAULT 0,
                 hour_hist_json TEXT NOT NULL DEFAULT '[0,0,0,0]',
                 affinity_score REAL NOT NULL DEFAULT 0.0,
                 updated_at_unix INTEGER NOT NULL DEFAULT 0
             );
             CREATE TABLE IF NOT EXISTS artist_affinity (
                 artist_key TEXT PRIMARY KEY,
                 display_name TEXT NOT NULL DEFAULT '',
                 completed_count INTEGER NOT NULL DEFAULT 0,
                 skip_count INTEGER NOT NULL DEFAULT 0,
                 total_played_secs INTEGER NOT NULL DEFAULT 0,
                 last_played_unix INTEGER NOT NULL DEFAULT 0,
                 affinity_score REAL NOT NULL DEFAULT 0.0,
                 updated_at_unix INTEGER NOT NULL DEFAULT 0
             );
             CREATE TABLE IF NOT EXISTS track_feedback (
                 canonical_key TEXT PRIMARY KEY,
                 track_id TEXT NOT NULL DEFAULT '',
                 liked INTEGER NOT NULL DEFAULT 0,
                 disliked INTEGER NOT NULL DEFAULT 0,
                 updated_at_unix INTEGER NOT NULL
             );
             UPDATE play_events
             SET provider_scope = source_tag
             WHERE provider_scope = '' AND source_tag != '';
             UPDATE play_events
             SET completed_ratio = CASE
                 WHEN duration_secs > 0 THEN MIN(1.0, MAX(0.0, CAST(played_secs AS REAL) / CAST(duration_secs AS REAL)))
                 ELSE 0.0
             END
             WHERE completed_ratio = 0.0 AND played_secs > 0 AND duration_secs > 0;",
        )
        .map_err(|err| CoreError::cache(err.to_string()))?;

        // Backfill track_affinity & artist_affinity from existing play_events.
        struct BackfillRow {
            track_id: String,
            raw_canonical_key: String,
            title: String,
            artist: String,
            album: String,
            source_tag: String,
            played_secs: i64,
            played_at: i64,
            outcome: String,
            hour_i64: i64,
            manual_i64: i64,
        }
        let rows: Vec<BackfillRow> = {
            let mut stmt = conn
                .prepare(
                    "SELECT track_id, canonical_key, title, artist, album, source_tag,
                            played_secs, played_at_unix, outcome, local_hour, manual_select
                     FROM play_events ORDER BY id ASC",
                )
                .map_err(|err| CoreError::cache(err.to_string()))?;
            let collected = stmt
                .query_map([], |r| {
                    Ok(BackfillRow {
                        track_id: r.get(0)?,
                        raw_canonical_key: r.get(1)?,
                        title: r.get(2)?,
                        artist: r.get(3)?,
                        album: r.get(4)?,
                        source_tag: r.get(5)?,
                        played_secs: r.get(6)?,
                        played_at: r.get(7)?,
                        outcome: r.get(8)?,
                        hour_i64: r.get(9)?,
                        manual_i64: r.get(10)?,
                    })
                })
                .map_err(|err| CoreError::cache(err.to_string()))?
                .collect::<rusqlite::Result<Vec<_>>>()
                .map_err(|err| CoreError::cache(err.to_string()))?;
            collected
        };
        let now_i64 = now_unix_secs().min(i64::MAX as u64) as i64;
        for row in rows {
            let ck = if row.raw_canonical_key.trim().is_empty() {
                canonical_track_key(&row.title, &row.artist)
            } else {
                row.raw_canonical_key
            };
            let outcome = PlayOutcome::parse(&row.outcome);
            let hour = (0..24)
                .contains(&row.hour_i64)
                .then_some(row.hour_i64 as u8);
            if !ck.is_empty() {
                update_track_affinity_conn(
                    conn,
                    &ck,
                    &row.track_id,
                    &row.title,
                    &row.artist,
                    &row.album,
                    &row.source_tag,
                    "",
                    outcome,
                    row.played_secs.max(0) as u64,
                    row.played_at.max(0) as u64,
                    hour,
                    row.manual_i64 != 0,
                    now_i64,
                )?;
            }
            let akey = normalize_artist_key(&row.artist);
            if !akey.is_empty() {
                update_artist_affinity_conn(
                    conn,
                    &akey,
                    &row.artist,
                    outcome,
                    row.played_secs.max(0) as u64,
                    row.played_at.max(0) as u64,
                    now_i64,
                )?;
            }
        }
        conn.execute_batch("PRAGMA user_version = 3; COMMIT;")
            .map_err(|err| CoreError::cache(err.to_string()))?;
        Ok(())
    })();
    if let Err(err) = tx_res {
        let _ = conn.execute_batch("ROLLBACK;");
        return Err(err);
    }
    Ok(())
}

fn parse_taste_cluster_row(row: &rusqlite::Row<'_>) -> rusqlite::Result<TasteClusterRecord> {
    let pos_blob: Vec<u8> = row.get(4)?;
    let neg_blob: Option<Vec<u8>> = row.get(5)?;
    let mood_json: String = row.get(6)?;
    let mood_profile = serde_json::from_str::<Vec<(String, f32)>>(&mood_json).unwrap_or_default();
    Ok(TasteClusterRecord {
        scope: row.get(0)?,
        time_bucket: row.get::<_, i64>(1)?.clamp(0, u8::MAX as i64) as u8,
        cluster_id: row.get::<_, i64>(2)?.clamp(0, u16::MAX as i64) as u16,
        model_version: row.get::<_, i64>(3)?.max(0) as u32,
        pos_centroid: decode_embedding_fp16(&pos_blob),
        neg_centroid: neg_blob.as_deref().map(decode_embedding_fp16),
        mood_profile,
        energy_mean: row.get::<_, f64>(7)? as f32,
        bpm_mean: row.get::<_, f64>(8)? as f32,
        weight: row.get::<_, f64>(9)? as f32,
        sample_count: row.get::<_, i64>(10)?.max(0) as u32,
        updated_at_unix: row.get(11)?,
    })
}

fn parse_discovery_candidate_row(
    row: &rusqlite::Row<'_>,
) -> rusqlite::Result<StoredDiscoveryCandidate> {
    let tags_json: String = row.get(11)?;
    let tags = serde_json::from_str::<Vec<String>>(&tags_json).unwrap_or_default();
    Ok(StoredDiscoveryCandidate {
        candidate_key: row.get(0)?,
        title: row.get(1)?,
        artist: row.get(2)?,
        artist_key: row.get(3)?,
        recording_mbid: row.get(4)?,
        artist_mbid: row.get(5)?,
        source: row.get(6)?,
        seed_key: row.get(7)?,
        seed_cluster_id: row.get::<_, Option<i64>>(8)?.map(|v| v.max(0) as u16),
        collab_score: row.get::<_, f64>(9)? as f32,
        global_popularity: row.get::<_, f64>(10)? as f32,
        tags,
        resolved_track_id: row.get(12)?,
        resolve_state: row.get(13)?,
        fetched_at_unix: row.get(14)?,
        expires_at_unix: row.get(15)?,
    })
}

fn migrate_stats_v4(conn: &Connection) -> Result<(), CoreError> {
    conn.execute_batch(
        "BEGIN IMMEDIATE;
         DROP TABLE IF EXISTS user_taste_profile;
         CREATE TABLE IF NOT EXISTS taste_clusters (
             scope             TEXT NOT NULL,
             time_bucket       INTEGER NOT NULL,
             cluster_id        INTEGER NOT NULL,
             model_version     INTEGER NOT NULL,
             pos_centroid_fp16 BLOB NOT NULL,
             neg_centroid_fp16 BLOB,
             mood_profile_json TEXT NOT NULL,
             energy_mean       REAL NOT NULL DEFAULT 0.5,
             bpm_mean          REAL NOT NULL DEFAULT 115.0,
             weight            REAL NOT NULL DEFAULT 0.0,
             sample_count      INTEGER NOT NULL DEFAULT 0,
             updated_at_unix   INTEGER NOT NULL,
             PRIMARY KEY (scope, time_bucket, cluster_id)
         );
         CREATE TABLE IF NOT EXISTS discovery_candidates (
             candidate_key     TEXT PRIMARY KEY,
             title             TEXT NOT NULL,
             artist            TEXT NOT NULL,
             artist_key        TEXT NOT NULL,
             recording_mbid    TEXT,
             artist_mbid       TEXT,
             source            TEXT NOT NULL,
             seed_key          TEXT,
             seed_cluster_id   INTEGER,
             collab_score      REAL NOT NULL DEFAULT 0.0,
             global_popularity REAL NOT NULL DEFAULT 0.0,
             tags_json         TEXT NOT NULL DEFAULT '[]',
             resolved_track_id TEXT,
             resolve_state     TEXT NOT NULL DEFAULT 'pending',
             fetched_at_unix   INTEGER NOT NULL,
             expires_at_unix   INTEGER NOT NULL
         );
         CREATE INDEX IF NOT EXISTS discovery_candidates_state_idx
             ON discovery_candidates(resolve_state, expires_at_unix);
         CREATE INDEX IF NOT EXISTS discovery_candidates_artist_idx
             ON discovery_candidates(artist_key);
         CREATE INDEX IF NOT EXISTS discovery_candidates_cluster_idx
             ON discovery_candidates(seed_cluster_id);
         CREATE TABLE IF NOT EXISTS mix_exposure_log (
             canonical_key  TEXT NOT NULL,
             mix_id         TEXT NOT NULL,
             shown_at_unix  INTEGER NOT NULL,
             outcome        TEXT NOT NULL DEFAULT 'shown',
             PRIMARY KEY (canonical_key, mix_id, shown_at_unix)
         );
         CREATE INDEX IF NOT EXISTS mix_exposure_key_time_idx
             ON mix_exposure_log(canonical_key, shown_at_unix DESC);
         CREATE TABLE IF NOT EXISTS provider_track_map (
             canonical_key    TEXT NOT NULL,
             provider_scope   TEXT NOT NULL,
             track_id         TEXT NOT NULL,
             recording_mbid   TEXT,
             artist_mbid      TEXT,
             duration_secs    INTEGER,
             confidence       REAL NOT NULL DEFAULT 0.0,
             verified_at_unix INTEGER NOT NULL,
             PRIMARY KEY (canonical_key, provider_scope)
         );
         CREATE INDEX IF NOT EXISTS provider_track_map_mbid_idx
             ON provider_track_map(recording_mbid)
             WHERE recording_mbid IS NOT NULL;
         CREATE TABLE IF NOT EXISTS mix_bandit_state (
             bucket_key       TEXT PRIMARY KEY,
             w_collab         REAL NOT NULL,
             w_audio_cos      REAL NOT NULL,
             w_mood_fit       REAL NOT NULL,
             w_novelty        REAL NOT NULL,
             reward_ema       REAL NOT NULL DEFAULT 0.0,
             updates          INTEGER NOT NULL DEFAULT 0,
             updated_at_unix  INTEGER NOT NULL
         );
         PRAGMA user_version = 4;
         COMMIT;",
    )
    .map_err(|err| CoreError::cache(err.to_string()))?;
    Ok(())
}

fn is_history_paused_conn(conn: &Connection) -> Result<bool, CoreError> {
    let val: Option<String> = conn
        .prepare_cached("SELECT value FROM mix_settings WHERE key = 'history_paused'")
        .and_then(|mut stmt| stmt.query_row([], |row| row.get(0)).optional())
        .map_err(|err| CoreError::cache(err.to_string()))?;
    Ok(matches!(val.as_deref(), Some("true" | "1")))
}

fn resolve_session_id_conn(conn: &Connection, played_at_unix: u64) -> Result<u64, CoreError> {
    let last: Option<(i64, i64)> = conn
        .prepare_cached(
            "SELECT played_at_unix, session_id FROM play_events ORDER BY id DESC LIMIT 1",
        )
        .and_then(|mut stmt| {
            stmt.query_row([], |row| Ok((row.get(0)?, row.get(1)?)))
                .optional()
        })
        .map_err(|err| CoreError::cache(err.to_string()))?;
    match last {
        Some((last_ts, last_sid)) if last_sid > 0 => {
            let last_ts_u = last_ts.max(0) as u64;
            let gap = played_at_unix.abs_diff(last_ts_u);
            if gap <= SESSION_GAP_SECS {
                Ok(last_sid as u64)
            } else {
                Ok((last_sid as u64).saturating_add(1))
            }
        }
        _ => Ok(1),
    }
}

fn now_unix_secs() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::path::PathBuf;
    use std::sync::atomic::{AtomicU64, Ordering};

    static TEST_COUNTER: AtomicU64 = AtomicU64::new(0);

    fn temp_stats_dir(name: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!(
            "sonata_stats_{name}_{}_{}",
            std::process::id(),
            TEST_COUNTER.fetch_add(1, Ordering::Relaxed)
        ));
        let _ = std::fs::remove_dir_all(&dir);
        dir
    }

    #[test]
    fn records_plays_and_queries_windows_streaks_and_breakdowns() {
        let root = temp_stats_dir("summary");
        let paths = CorePaths::for_app_roots(&root, &root);
        let db = StatsDb::open_with_paths(&paths).expect("open stats db");

        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt as _;
            let mode = std::fs::metadata(paths.stats_db_path())
                .expect("db metadata")
                .permissions()
                .mode()
                & 0o777;
            assert_eq!(mode, 0o600);
        }

        let now = 1_700_500_000u64;
        let day = 86_400u64;

        // 3-day consecutive streak ending today (`now`, `now - 1d`, `now - 2d`)
        db.record_play(
            "t1",
            "Song A",
            "Artist 1",
            "Album X",
            "YTM",
            200,
            180,
            now - 60,
        )
        .unwrap();
        db.record_play(
            "t1",
            "Song A",
            "Artist 1",
            "Album X",
            "YTM",
            200,
            180,
            now - day,
        )
        .unwrap();
        db.record_play(
            "local:1",
            "Song B",
            "Artist 2",
            "Album Y",
            "LOC",
            240,
            240,
            now - 2 * day,
        )
        .unwrap();

        // Older play in Month window (15 days ago) — breaks streak gap before 2d ago
        db.record_play(
            "jf:1",
            "Song C",
            "Artist 1",
            "Album X",
            "JFN",
            300,
            300,
            now - 15 * day,
        )
        .unwrap();

        // Older play in Year window (120 days ago)
        db.record_play(
            "t4",
            "Song D",
            "Artist 3",
            "Album Z",
            "SPF",
            180,
            180,
            now - 120 * day,
        )
        .unwrap();

        // Older play only in AllTime (500 days ago)
        db.record_play(
            "t5",
            "Song E",
            "Artist 4",
            "Album W",
            "SUB",
            120,
            120,
            now - 500 * day,
        )
        .unwrap();

        let week = db.query_summary_at(StatsWindow::Week, now).unwrap();
        assert_eq!(week.total_plays, 3);
        assert_eq!(week.total_minutes, 10);
        assert_eq!(week.unique_tracks, 2);
        assert_eq!(week.unique_artists, 2);
        assert_eq!(week.streak_days, 3);
        assert_eq!(week.top_artists[0].artist, "Artist 1");
        assert_eq!(week.top_artists[0].plays, 2);
        assert_eq!(week.top_tracks[0].title, "Song A");
        assert_eq!(week.top_albums[0].album, "Album X");
        assert_eq!(week.source_breakdown.len(), 2);

        let month = db.query_summary_at(StatsWindow::Month, now).unwrap();
        assert_eq!(month.total_plays, 4);
        assert_eq!(month.total_minutes, 15);
        assert_eq!(month.streak_days, 3);

        let year = db.query_summary_at(StatsWindow::Year, now).unwrap();
        assert_eq!(year.total_plays, 5);
        assert_eq!(year.total_minutes, 18);

        let all = db.query_summary_at(StatsWindow::AllTime, now).unwrap();
        assert_eq!(all.total_plays, 6);
        assert_eq!(all.total_minutes, 20);
        assert_eq!(all.unique_tracks, 5);
        assert_eq!(all.unique_artists, 4);

        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn streak_resets_when_last_play_older_than_yesterday() {
        let days = BTreeSet::from([100, 101, 102]);
        assert_eq!(compute_streak_days(&days, 102), 3);
        assert_eq!(compute_streak_days(&days, 103), 3);
        assert_eq!(compute_streak_days(&days, 104), 0);
        assert_eq!(compute_streak_days(&BTreeSet::new(), 104), 0);
    }

    #[test]
    fn reopening_existing_stats_db_preserves_data_under_concurrency() {
        let root = temp_stats_dir("reopen");
        let db_path = root.join("stats.db");
        let db = StatsDb::open_at(&db_path).expect("initial open");
        db.record_play(
            "t1",
            "Song A",
            "Artist 1",
            "Album X",
            "YTM",
            200,
            180,
            1_700_500_000,
        )
        .expect("record play");
        drop(db);

        let handles: Vec<_> = (0..8)
            .map(|_| {
                let p = db_path.clone();
                std::thread::spawn(move || StatsDb::open_at(&p).expect("reopen"))
            })
            .collect();
        for handle in handles {
            let reopened = handle.join().expect("thread join");
            let summary = reopened
                .query_summary_at(StatsWindow::AllTime, 1_700_500_000)
                .expect("query after reopen");
            assert_eq!(summary.total_plays, 1);
            assert_eq!(summary.top_tracks[0].title, "Song A");
        }

        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn play_events_thumbnail_column_migrates_and_roundtrips() {
        let root = temp_stats_dir("thumb_migrate");
        std::fs::create_dir_all(&root).expect("create temp dir");
        let db_path = root.join("stats.db");
        {
            let raw = Connection::open(&db_path).expect("raw open");
            raw.execute_batch(
                "CREATE TABLE play_events (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    track_id TEXT NOT NULL,
                    title TEXT NOT NULL,
                    artist TEXT NOT NULL,
                    album TEXT NOT NULL DEFAULT '',
                    source_tag TEXT NOT NULL DEFAULT '',
                    duration_secs INTEGER NOT NULL DEFAULT 0,
                    played_secs INTEGER NOT NULL DEFAULT 0,
                    played_at_unix INTEGER NOT NULL
                );
                INSERT INTO play_events (track_id, title, artist, album, source_tag, duration_secs, played_secs, played_at_unix)
                VALUES ('deezer:track:1', 'Old', 'Artist', 'Alb', 'DZR', 180, 180, 1700000000);",
            )
            .expect("seed old table");
        }

        let db = StatsDb::open_at(&db_path).expect("migrate open");
        db.record_play_with_outcome_and_thumb(
            "deezer:track:2",
            "New",
            "Artist",
            "Alb",
            "DZR",
            200,
            190,
            1_700_000_100,
            PlayOutcome::Completed,
            Some(14),
            true,
            Some("https://cdn-images.dzcdn.net/images/cover/abc/500x500-000000-80-0-0.jpg"),
        )
        .expect("record with thumb");

        let rows = db.query_play_events_for_mixes(10).expect("query");
        assert_eq!(rows.len(), 2);
        assert_eq!(
            rows[0].thumbnail_url.as_deref(),
            Some("https://cdn-images.dzcdn.net/images/cover/abc/500x500-000000-80-0-0.jpg")
        );
        assert_eq!(rows[1].thumbnail_url, None);

        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn v3_schema_feedback_affinities_taste_profile_and_batched_snapshots() {
        let root = temp_stats_dir("v3_features");
        let db_path = root.join("stats.db");
        let db = StatsDb::open_at(&db_path).expect("open v3 db");

        db.record_play_with_outcome_and_thumb(
            "tidal:track:1",
            "Track One",
            "Artist Alpha",
            "Album A",
            "TDL",
            200,
            195,
            1_750_000_000,
            PlayOutcome::Completed,
            Some(9),
            true,
            Some("https://example.com/a.jpg"),
        )
        .unwrap();

        db.set_track_feedback("tidal:track:2", "Skip Me", "Artist Beta", false, true)
            .unwrap();
        db.set_track_feedback("tidal:track:1", "Track One", "Artist Alpha", true, false)
            .unwrap();
        assert!(db
            .list_disliked_keys()
            .unwrap()
            .contains(&"tidal:track:2".to_string()));
        assert!(db
            .list_liked_keys()
            .unwrap()
            .contains(&"tidal:track:1".to_string()));

        let cluster = TasteClusterRecord {
            scope: "global".to_string(),
            time_bucket: 0,
            cluster_id: 0,
            model_version: 101,
            pos_centroid: vec![0.5f32, -0.25, 0.75, 0.0],
            neg_centroid: Some(vec![0.0f32, 1.0, 0.0, 0.0]),
            mood_profile: vec![("ambient".to_string(), 0.9)],
            energy_mean: 0.35,
            bpm_mean: 92.0,
            weight: 3.5,
            sample_count: 4,
            updated_at_unix: 1_750_000_100,
        };
        db.upsert_taste_cluster(&cluster).unwrap();
        let clusters = db.list_taste_clusters("global", Some(0)).unwrap();
        assert_eq!(clusters.len(), 1);
        assert_eq!(clusters[0].model_version, 101);
        assert!(clusters[0].neg_centroid.is_some());
        assert!((clusters[0].pos_centroid[0] - 0.5).abs() < 0.002);

        let (ev_id, fb_ts) = db.current_history_watermark().unwrap();
        assert_eq!(ev_id, 1);
        assert!(fb_ts > 0);

        db.save_mix_snapshots(&[
            StoredMixSnapshot {
                mix_id: "on_repeat".to_string(),
                config_version: 6,
                seed: 1,
                generated_at_unix: 1_750_000_100,
                title: "On Repeat".to_string(),
                subtitle: "Artist Alpha".to_string(),
                tracks_json: "[]".to_string(),
                scope_key: "tidal".to_string(),
                history_watermark: "1:1".to_string(),
            },
            StoredMixSnapshot {
                mix_id: "discovery".to_string(),
                config_version: 6,
                seed: 2,
                generated_at_unix: 1_750_000_100,
                title: "Discovery Mix".to_string(),
                subtitle: "".to_string(),
                tracks_json: "[]".to_string(),
                scope_key: "tidal".to_string(),
                history_watermark: "1:1".to_string(),
            },
        ])
        .unwrap();
        let loaded = db.load_mix_snapshot("on_repeat").unwrap().unwrap();
        assert_eq!(loaded.scope_key, "tidal");
        assert_eq!(loaded.history_watermark, "1:1");

        db.checkpoint().unwrap();
        db.clear_mix_history().unwrap();
        assert!(db.list_taste_clusters("global", None).unwrap().is_empty());
        assert_eq!(db.current_history_watermark().unwrap().0, 0);

        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn sync_liked_tracks_batch_preserves_dislikes_and_is_idempotent() {
        let root = temp_stats_dir("sync_liked_batch");
        let db = StatsDb::open_at(&root.join("stats.db")).expect("open db");

        db.set_track_feedback("t-disliked", "No Thanks", "Artist X", false, true)
            .unwrap();
        let batch = vec![
            (
                "t-1".to_string(),
                "Song One".to_string(),
                "Artist A".to_string(),
            ),
            (
                "t-disliked".to_string(),
                "No Thanks".to_string(),
                "Artist X".to_string(),
            ),
            (
                "t-2".to_string(),
                "Song Two".to_string(),
                "Artist B".to_string(),
            ),
        ];
        assert_eq!(db.sync_liked_tracks_batch(&batch).unwrap(), 2);
        let (_, fb_ts_first) = db.current_history_watermark().unwrap();
        assert!(db.list_liked_keys().unwrap().contains(&"t-1".to_string()));
        assert!(db.list_liked_keys().unwrap().contains(&"t-2".to_string()));
        assert!(db
            .list_disliked_keys()
            .unwrap()
            .contains(&"t-disliked".to_string()));
        assert!(!db
            .list_liked_keys()
            .unwrap()
            .contains(&"t-disliked".to_string()));

        // Re-running with the same batch changes 0 rows and preserves feedback timestamp.
        assert_eq!(db.sync_liked_tracks_batch(&batch).unwrap(), 0);
        let (_, fb_ts_second) = db.current_history_watermark().unwrap();
        assert_eq!(fb_ts_first, fb_ts_second);

        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn cluster_summary_vibes() {
        let root = temp_stats_dir("cluster_summary");
        let db = StatsDb::open_at(&root.join("stats.db")).expect("open db");

        assert_eq!(
            db.summarize_taste_clusters("tidal").unwrap(),
            TasteClusterSummary::default()
        );

        db.upsert_taste_cluster(&TasteClusterRecord {
            scope: "global".to_string(),
            time_bucket: 0,
            cluster_id: 0,
            model_version: 101,
            pos_centroid: vec![1.0, 0.0, 0.0, 0.0],
            neg_centroid: None,
            mood_profile: vec![("chill".to_string(), 0.9), ("ambient".to_string(), 0.6)],
            energy_mean: 0.3,
            bpm_mean: 90.0,
            weight: 3.0,
            sample_count: 5,
            updated_at_unix: 100,
        })
        .unwrap();
        db.upsert_taste_cluster(&TasteClusterRecord {
            scope: "global".to_string(),
            time_bucket: 2,
            cluster_id: 1,
            model_version: 101,
            pos_centroid: vec![0.0, 1.0, 0.0, 0.0],
            neg_centroid: None,
            mood_profile: vec![("chill".to_string(), 0.1), ("electronic".to_string(), 0.8)],
            energy_mean: 0.7,
            bpm_mean: 128.0,
            weight: 1.0,
            sample_count: 2,
            updated_at_unix: 101,
        })
        .unwrap();

        // Missing scope falls back to "global".
        let summary = db.summarize_taste_clusters("tidal").unwrap();
        assert_eq!(summary.cluster_count, 2);
        assert_eq!(summary.total_samples, 7);
        assert_eq!(summary.top_moods[0].0, "chill");
        assert!((summary.top_moods[0].1 - 0.7).abs() < 1e-5);
        assert_eq!(summary.top_moods[1].0, "ambient");
        assert!((summary.top_moods[1].1 - 0.45).abs() < 1e-5);
        assert_eq!(summary.top_moods[2].0, "electronic");
        assert!((summary.top_moods[2].1 - 0.2).abs() < 1e-5);

        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn v3_to_v4_migration_and_discovery_exposure_map_bandit_crud() {
        let root = temp_stats_dir("v4_migrate");
        std::fs::create_dir_all(&root).expect("create temp dir");
        let db_path = root.join("stats.db");
        {
            let raw = Connection::open(&db_path).expect("raw v3 open");
            raw.execute_batch(
                "CREATE TABLE play_events (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    track_id TEXT NOT NULL,
                    title TEXT NOT NULL,
                    artist TEXT NOT NULL,
                    album TEXT NOT NULL DEFAULT '',
                    source_tag TEXT NOT NULL DEFAULT '',
                    duration_secs INTEGER NOT NULL DEFAULT 0,
                    played_secs INTEGER NOT NULL DEFAULT 0,
                    played_at_unix INTEGER NOT NULL,
                    thumbnail_url TEXT NOT NULL DEFAULT '',
                    canonical_key TEXT NOT NULL DEFAULT '',
                    outcome TEXT NOT NULL DEFAULT 'completed',
                    local_hour INTEGER NOT NULL DEFAULT -1,
                    session_id INTEGER NOT NULL DEFAULT 0,
                    manual_select INTEGER NOT NULL DEFAULT 0,
                    provider_scope TEXT NOT NULL DEFAULT '',
                    context_source TEXT NOT NULL DEFAULT '',
                    completed_ratio REAL NOT NULL DEFAULT 0.0
                );
                CREATE TABLE mix_exclusions (scope TEXT NOT NULL, key TEXT NOT NULL, display_label TEXT NOT NULL DEFAULT '', created_at_unix INTEGER NOT NULL, PRIMARY KEY (scope, key));
                CREATE TABLE mix_snapshots (mix_id TEXT PRIMARY KEY, config_version INTEGER NOT NULL, seed INTEGER NOT NULL, generated_at_unix INTEGER NOT NULL, title TEXT NOT NULL, subtitle TEXT NOT NULL, tracks_json TEXT NOT NULL, scope_key TEXT NOT NULL DEFAULT '', history_watermark TEXT NOT NULL DEFAULT '');
                CREATE TABLE mix_settings (key TEXT PRIMARY KEY, value TEXT NOT NULL);
                CREATE TABLE track_affinity (canonical_key TEXT PRIMARY KEY, track_id TEXT NOT NULL, title TEXT NOT NULL, artist TEXT NOT NULL, album TEXT NOT NULL DEFAULT '', source_tag TEXT NOT NULL DEFAULT '', thumbnail_url TEXT NOT NULL DEFAULT '', completed_count INTEGER NOT NULL DEFAULT 0, partial_count INTEGER NOT NULL DEFAULT 0, skip_count INTEGER NOT NULL DEFAULT 0, manual_count INTEGER NOT NULL DEFAULT 0, total_played_secs INTEGER NOT NULL DEFAULT 0, last_played_unix INTEGER NOT NULL DEFAULT 0, hour_hist_json TEXT NOT NULL DEFAULT '[0,0,0,0]', affinity_score REAL NOT NULL DEFAULT 0.0, updated_at_unix INTEGER NOT NULL DEFAULT 0);
                CREATE TABLE artist_affinity (artist_key TEXT PRIMARY KEY, display_name TEXT NOT NULL DEFAULT '', completed_count INTEGER NOT NULL DEFAULT 0, skip_count INTEGER NOT NULL DEFAULT 0, total_played_secs INTEGER NOT NULL DEFAULT 0, last_played_unix INTEGER NOT NULL DEFAULT 0, affinity_score REAL NOT NULL DEFAULT 0.0, updated_at_unix INTEGER NOT NULL DEFAULT 0);
                CREATE TABLE track_feedback (canonical_key TEXT PRIMARY KEY, track_id TEXT NOT NULL DEFAULT '', liked INTEGER NOT NULL DEFAULT 0, disliked INTEGER NOT NULL DEFAULT 0, updated_at_unix INTEGER NOT NULL);
                CREATE TABLE user_taste_profile (scope TEXT PRIMARY KEY, model_version INTEGER NOT NULL, centroid_json TEXT NOT NULL, mood_pref_json TEXT NOT NULL, genre_pref_json TEXT NOT NULL, sample_count INTEGER NOT NULL, updated_at_unix INTEGER NOT NULL);
                INSERT INTO play_events (track_id, title, artist, source_tag, duration_secs, played_secs, played_at_unix, canonical_key, outcome)
                VALUES ('t-old', 'Old Song', 'Old Artist', 'DZR', 200, 195, 1750000000, 'old song|old artist', 'completed');
                PRAGMA user_version = 3;",
            )
            .expect("seed v3 db");
        }

        let db = StatsDb::open_at(&db_path).expect("migrate v3 -> v4");
        {
            let conn = db.lock_conn();
            let legacy_table_count: i64 = conn
                .query_row(
                    "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = 'user_taste_profile'",
                    [],
                    |r| r.get(0),
                )
                .unwrap();
            assert_eq!(legacy_table_count, 0);
        }
        assert!(db
            .has_listened_recently("old song|old artist", 1_749_999_000)
            .unwrap());
        assert!(!db
            .has_listened_recently("old song|old artist", 1_750_000_001)
            .unwrap());

        let cands = vec![
            StoredDiscoveryCandidate {
                candidate_key: "fresh|artist".to_string(),
                title: "Fresh".to_string(),
                artist: "Artist".to_string(),
                artist_key: "artist".to_string(),
                recording_mbid: Some("mbid-r1".to_string()),
                artist_mbid: Some("mbid-a1".to_string()),
                source: "listenbrainz_similar_recordings".to_string(),
                seed_key: Some("old song|old artist".to_string()),
                seed_cluster_id: Some(1),
                collab_score: 0.87,
                global_popularity: 0.4,
                tags: vec!["ambient".to_string()],
                resolved_track_id: None,
                resolve_state: "pending".to_string(),
                fetched_at_unix: 1_750_000_000,
                expires_at_unix: 1_750_100_000,
            },
            StoredDiscoveryCandidate {
                candidate_key: "expired|artist".to_string(),
                title: "Expired".to_string(),
                artist: "Artist".to_string(),
                artist_key: "artist".to_string(),
                recording_mbid: None,
                artist_mbid: None,
                source: "lastfm_similar".to_string(),
                seed_key: None,
                seed_cluster_id: None,
                collab_score: 0.3,
                global_popularity: 0.1,
                tags: Vec::new(),
                resolved_track_id: None,
                resolve_state: "pending".to_string(),
                fetched_at_unix: 1_749_000_000,
                expires_at_unix: 1_749_900_000,
            },
        ];
        assert_eq!(db.upsert_discovery_candidates(&cands).unwrap(), 2);
        assert_eq!(db.count_discovery_candidates(Some("pending")).unwrap(), 2);
        assert_eq!(
            db.prune_expired_discovery_candidates(1_750_000_000)
                .unwrap(),
            1
        );
        assert_eq!(db.count_discovery_candidates(None).unwrap(), 1);

        db.mark_discovery_candidate_resolved("fresh|artist", "deezer:track:999")
            .unwrap();
        let resolved = db
            .list_discovery_candidates(Some("resolved"), 1_750_000_000, 10)
            .unwrap();
        assert_eq!(resolved.len(), 1);
        assert_eq!(
            resolved[0].resolved_track_id.as_deref(),
            Some("deezer:track:999")
        );

        db.mark_discovery_candidate_not_found("fresh|artist")
            .unwrap();
        assert_eq!(db.count_discovery_candidates(Some("not_found")).unwrap(), 1);

        db.record_mix_exposure("fresh|artist", "discovery", 1_750_000_050, "dismissed")
            .unwrap();
        assert!(db.is_track_dismissed("fresh|artist").unwrap());
        assert_eq!(
            db.list_recent_mix_exposures(1_750_000_000).unwrap().len(),
            1
        );

        let map_entry = ProviderTrackMapRecord {
            canonical_key: "fresh|artist".to_string(),
            provider_scope: "deezer".to_string(),
            track_id: "deezer:track:999".to_string(),
            recording_mbid: Some("mbid-r1".to_string()),
            artist_mbid: Some("mbid-a1".to_string()),
            duration_secs: Some(212),
            confidence: 0.96,
            verified_at_unix: 1_750_000_050,
        };
        db.upsert_provider_track_map(&map_entry).unwrap();
        assert_eq!(
            db.lookup_provider_track_map("fresh|artist", "deezer")
                .unwrap(),
            Some(map_entry)
        );

        let bandit = BanditStateRecord::default_for_bucket("discovery:2", 1_750_000_050);
        db.upsert_mix_bandit_state(&bandit).unwrap();
        assert_eq!(
            db.get_mix_bandit_state("discovery:2").unwrap(),
            Some(bandit)
        );

        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn exposure_dedups_shown() {
        let root = temp_stats_dir("exposure_dedup");
        let db = StatsDb::open_at(&root.join("stats.db")).unwrap();
        let t0 = 1_750_000_000_i64;

        db.record_mix_exposure("track|artist", "daily_mix", t0, "shown")
            .unwrap();
        db.record_mix_exposure("track|artist", "daily_mix", t0 + 60, "shown")
            .unwrap();
        db.record_mix_exposure("track|artist", "daily_mix", t0 + 12 * 3600, "shown")
            .unwrap();
        assert_eq!(db.list_recent_mix_exposures(0).unwrap().len(), 1);

        // Different mix or non-shown outcomes still record.
        db.record_mix_exposure("track|artist", "discovery", t0 + 60, "shown")
            .unwrap();
        db.record_mix_exposure("track|artist", "daily_mix", t0 + 60, "play")
            .unwrap();
        assert_eq!(db.list_recent_mix_exposures(0).unwrap().len(), 3);

        // Outside the 12h window, a new shown impression is recorded.
        db.record_mix_exposure("track|artist", "daily_mix", t0 + 12 * 3600 + 1, "shown")
            .unwrap();
        assert_eq!(db.list_recent_mix_exposures(0).unwrap().len(), 4);

        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn backfills_missing_thumb() {
        let root = temp_stats_dir("missing_thumb_v4");
        std::fs::create_dir_all(&root).unwrap();
        let db_path = root.join("stats.db");
        {
            let conn = Connection::open(&db_path).unwrap();
            conn.execute_batch(
                "CREATE TABLE play_events (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    track_id TEXT NOT NULL,
                    title TEXT NOT NULL,
                    artist TEXT NOT NULL,
                    album TEXT NOT NULL DEFAULT '',
                    source_tag TEXT NOT NULL DEFAULT '',
                    duration_secs INTEGER NOT NULL DEFAULT 0,
                    played_secs INTEGER NOT NULL DEFAULT 0,
                    played_at_unix INTEGER NOT NULL
                 );
                 PRAGMA user_version = 4;",
            )
            .unwrap();
        }
        let db = StatsDb::open_at(&db_path).unwrap();
        assert_eq!(db.query_play_events_for_mixes(10).unwrap().len(), 0);
        let _ = std::fs::remove_dir_all(&root);
    }
}
