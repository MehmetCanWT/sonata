//! Local-only SQLite WAL listening statistics engine with zero external telemetry.
//!
//! 1. **Storage (`StatsDb`)**: Opens `paths.stats_db_path()` (`stats.db`) in WAL mode with `0o700`
//!    parent directories and `0o600` database permissions on creation.
//! 2. **Recording (`record_play`)**: Persists track metadata, source tag, duration, listened seconds,
//!    and Unix timestamp strictly on-device.
//! 3. **Aggregations (`query_summary`)**: Computes totals, unique counts, daily listening streak,
//!    top artists/tracks/albums, and source breakdowns across `Week`, `Month`, `Year`, and `AllTime`.

use crate::auth::ensure_private_dir;
use crate::error::CoreError;
use crate::paths::CorePaths;
use crate::playlists::normalize_title_for_dedup;
use rusqlite::{params, Connection, OptionalExtension};
use serde::{Deserialize, Serialize};
use std::collections::BTreeSet;
use std::path::Path;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

const STATS_SCHEMA_VERSION: i64 = 3;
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

/// Persisted on-device user taste embedding profile computed from Motif v2 vectors.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct UserTasteProfile {
    pub scope: String,
    pub model_version: u32,
    pub centroid: Vec<f32>,
    pub mood_pref: [f32; 4],
    pub genre_pref: Vec<f32>,
    pub sample_count: u32,
    pub updated_at_unix: u64,
}

/// Labeled descending mood and genre preferences derived from a [`UserTasteProfile`].
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct TasteProfileSummary {
    pub top_moods: Vec<(String, f32)>,
    pub top_genres: Vec<(String, f32)>,
}

/// Summarizes a [`UserTasteProfile`] using canonical Motif mood and genre labels.
pub fn summarize_taste_profile(profile: &UserTasteProfile) -> TasteProfileSummary {
    let mut top_moods: Vec<(String, f32)> = crate::automix::sonata_models::MOTIF_MOOD_LABELS
        .iter()
        .zip(profile.mood_pref.iter())
        .map(|(&label, &score)| (label.to_string(), score))
        .collect();
    top_moods.sort_by(|a, b| b.1.total_cmp(&a.1));

    let mut top_genres: Vec<(String, f32)> = crate::automix::sonata_models::MOTIF_GENRE_LABELS
        .iter()
        .zip(profile.genre_pref.iter())
        .map(|(&label, &score)| (label.to_string(), score))
        .collect();
    top_genres.sort_by(|a, b| b.1.total_cmp(&a.1));

    TasteProfileSummary {
        top_moods,
        top_genres,
    }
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

    /// Saves the user's Motif taste centroid, mood preference, and genre preference profile.
    pub fn save_user_taste_profile(&self, profile: &UserTasteProfile) -> Result<(), CoreError> {
        let centroid_json = serde_json::to_string(&profile.centroid)
            .map_err(|e| CoreError::cache(e.to_string()))?;
        let mood_pref_json = serde_json::to_string(&profile.mood_pref.as_slice())
            .map_err(|e| CoreError::cache(e.to_string()))?;
        let genre_pref_json = serde_json::to_string(&profile.genre_pref)
            .map_err(|e| CoreError::cache(e.to_string()))?;
        let conn = self.lock_conn();
        conn.prepare_cached(
            "INSERT OR REPLACE INTO user_taste_profile
                (scope, model_version, centroid_json, mood_pref_json, genre_pref_json,
                 sample_count, updated_at_unix)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7)",
        )
        .and_then(|mut stmt| {
            stmt.execute(params![
                profile.scope.trim(),
                i64::from(profile.model_version),
                centroid_json,
                mood_pref_json,
                genre_pref_json,
                i64::from(profile.sample_count),
                profile.updated_at_unix.min(i64::MAX as u64) as i64,
            ])
        })
        .map_err(|err| CoreError::cache(err.to_string()))?;
        self.bump_write_ops(&conn);
        Ok(())
    }

    /// Loads the persisted [`UserTasteProfile`] for `scope`, if available.
    pub fn load_user_taste_profile(
        &self,
        scope: &str,
    ) -> Result<Option<UserTasteProfile>, CoreError> {
        let conn = self.lock_conn();
        let row: Option<(i64, String, String, String, i64, i64)> = conn
            .prepare_cached(
                "SELECT model_version, centroid_json, mood_pref_json, genre_pref_json,
                        sample_count, updated_at_unix
                 FROM user_taste_profile WHERE scope = ?1",
            )
            .and_then(|mut stmt| {
                stmt.query_row(params![scope.trim()], |r| {
                    Ok((
                        r.get(0)?,
                        r.get(1)?,
                        r.get(2)?,
                        r.get(3)?,
                        r.get(4)?,
                        r.get(5)?,
                    ))
                })
                .optional()
            })
            .map_err(|err| CoreError::cache(err.to_string()))?;
        let Some((model_version, c_json, m_json, g_json, sample_count, updated_at)) = row else {
            return Ok(None);
        };
        let Ok(centroid) = serde_json::from_str::<Vec<f32>>(&c_json) else {
            return Ok(None);
        };
        let Ok(mood_vec) = serde_json::from_str::<Vec<f32>>(&m_json) else {
            return Ok(None);
        };
        if mood_vec.len() != 4 {
            return Ok(None);
        }
        let mut mood_pref = [0.0f32; 4];
        mood_pref.copy_from_slice(&mood_vec);
        let genre_pref = serde_json::from_str::<Vec<f32>>(&g_json).unwrap_or_default();
        Ok(Some(UserTasteProfile {
            scope: scope.trim().to_string(),
            model_version: model_version.max(0) as u32,
            centroid,
            mood_pref,
            genre_pref,
            sample_count: sample_count.max(0) as u32,
            updated_at_unix: updated_at.max(0) as u64,
        }))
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

    /// Clears all local listening history, derived affinities, taste profile, and cached mix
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
             DELETE FROM user_taste_profile;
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
             CREATE TABLE IF NOT EXISTS user_taste_profile (
                 scope TEXT PRIMARY KEY,
                 model_version INTEGER NOT NULL,
                 centroid_json TEXT NOT NULL,
                 mood_pref_json TEXT NOT NULL,
                 genre_pref_json TEXT NOT NULL,
                 sample_count INTEGER NOT NULL,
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

        let profile = UserTasteProfile {
            scope: "global".to_string(),
            model_version: 2,
            centroid: vec![0.5; 64],
            mood_pref: [0.6, 0.4, 0.7, 0.3],
            genre_pref: vec![0.2; 20],
            sample_count: 12,
            updated_at_unix: 1_750_000_100,
        };
        db.save_user_taste_profile(&profile).unwrap();
        assert_eq!(db.load_user_taste_profile("global").unwrap(), Some(profile));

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
        assert_eq!(db.load_user_taste_profile("global").unwrap(), None);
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

        // summarize_taste_profile sorts moods & genres descending with canonical labels.
        let mut genre_pref = vec![0.0f32; 20];
        genre_pref[10] = 0.91; // ambient
        genre_pref[0] = 0.42; // rock
        let summary = summarize_taste_profile(&UserTasteProfile {
            scope: "global".to_string(),
            model_version: 2,
            centroid: vec![1.0; 64],
            mood_pref: [0.2, 0.5, 0.9, 0.7],
            genre_pref,
            sample_count: 3,
            updated_at_unix: 100,
        });
        assert_eq!(summary.top_moods[0].0, "chill");
        assert_eq!(summary.top_genres[0].0, "ambient");
        assert_eq!(summary.top_genres[1].0, "rock");

        let _ = std::fs::remove_dir_all(&root);
    }
}
