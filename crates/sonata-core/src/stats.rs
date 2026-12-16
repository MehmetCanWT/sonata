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
use std::sync::{Arc, Mutex};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

const STATS_SCHEMA_VERSION: i64 = 2;
const TOP_LIMIT: usize = 20;
const SESSION_GAP_SECS: u64 = 20 * 60;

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
             BEGIN IMMEDIATE;
             CREATE TABLE IF NOT EXISTS play_events (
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
             CREATE INDEX IF NOT EXISTS play_events_played_at_idx ON play_events(played_at_unix);
             CREATE INDEX IF NOT EXISTS play_events_artist_idx ON play_events(artist);
             CREATE INDEX IF NOT EXISTS play_events_track_idx ON play_events(track_id);
             COMMIT;",
        )
        .map_err(|err| CoreError::cache(err.to_string()))?;

        migrate_stats_v2(&conn)?;

        Ok(Self {
            conn: Arc::new(Mutex::new(conn)),
        })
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
        let conn = self.lock_conn();
        if is_history_paused_conn(&conn)? {
            return Ok(());
        }
        let clean_title = title.trim();
        let clean_artist = artist.trim();
        let canonical = canonical_track_key(clean_title, clean_artist);
        let session_id = resolve_session_id_conn(&conn, played_at_unix)?;
        let hour_val: i64 = local_hour.filter(|&h| h < 24).map(i64::from).unwrap_or(-1);
        conn.prepare_cached(
            "INSERT INTO play_events (
                track_id, title, artist, album, source_tag, duration_secs, played_secs,
                played_at_unix, canonical_key, outcome, local_hour, session_id, manual_select
             ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13)",
        )
        .and_then(|mut stmt| {
            stmt.execute(params![
                track_id.trim(),
                clean_title,
                clean_artist,
                album.trim(),
                source_tag.trim(),
                duration_secs.min(i64::MAX as u64) as i64,
                played_secs.min(i64::MAX as u64) as i64,
                played_at_unix.min(i64::MAX as u64) as i64,
                canonical,
                outcome.as_str(),
                hour_val,
                session_id.min(i64::MAX as u64) as i64,
                if manual_select { 1i64 } else { 0i64 },
            ])
        })
        .map(|_| ())
        .map_err(|err| CoreError::cache(err.to_string()))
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
                    local_hour, session_id, manual_select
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
            "SELECT mix_id, config_version, seed, generated_at_unix, title, subtitle, tracks_json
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
                })
            })
            .optional()
        })
        .map_err(|err| CoreError::cache(err.to_string()))
    }

    pub fn save_mix_snapshot(&self, snap: &StoredMixSnapshot) -> Result<(), CoreError> {
        let conn = self.lock_conn();
        conn.prepare_cached(
            "INSERT OR REPLACE INTO mix_snapshots
                (mix_id, config_version, seed, generated_at_unix, title, subtitle, tracks_json)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7)",
        )
        .and_then(|mut stmt| {
            stmt.execute(params![
                snap.mix_id.trim(),
                i64::from(snap.config_version),
                snap.seed as i64,
                snap.generated_at_unix.min(i64::MAX as u64) as i64,
                snap.title.trim(),
                snap.subtitle.trim(),
                snap.tracks_json,
            ])
        })
        .map(|_| ())
        .map_err(|err| CoreError::cache(err.to_string()))
    }

    pub fn clear_mix_snapshots(&self) -> Result<(), CoreError> {
        let conn = self.lock_conn();
        conn.execute("DELETE FROM mix_snapshots", [])
            .map_err(|err| CoreError::cache(err.to_string()))?;
        Ok(())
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

    /// Clears all local listening history and cached mix snapshots (privacy reset).
    pub fn clear_mix_history(&self) -> Result<(), CoreError> {
        let conn = self.lock_conn();
        let now = now_unix_secs().to_string();
        conn.execute_batch(
            "BEGIN IMMEDIATE; DELETE FROM play_events; DELETE FROM mix_snapshots; COMMIT;",
        )
        .map_err(|err| CoreError::cache(err.to_string()))?;
        conn.execute(
            "INSERT OR REPLACE INTO mix_settings (key, value) VALUES ('last_reset_unix', ?1)",
            params![now],
        )
        .map_err(|err| CoreError::cache(err.to_string()))?;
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
}
