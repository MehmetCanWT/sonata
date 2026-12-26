//! SQLite-backed metadata cache for Sonata, shared by all front-ends.
//!
//! 1. **Connection & Schema**: `CacheDb` wraps one mutex-guarded `rusqlite` connection, applies schema
//!    versioning, and bounds database size.
//! 2. **Stream Cache**: resolved stream URLs with quality badges, validated against URL expiry
//!    (`extract_url_expire`, `is_stream_url_fresh`).
//! 3. **Playlist & Library Cache**: serialized playlists and library listings with staleness tracking.
//! 4. **Track Enrichment & Lyrics Offsets**: per-track cover URLs, synced/plain lyrics, lyrics
//!    status, average bitrate, and persistent per-track lyrics sync offsets.
//! 5. **Maintenance**: runtime enable/disable (clearing records when disabled) and re-exports of the
//!    on-disk media cache pruning helpers from the `media` submodule.

use crate::error::CoreError;
use crate::paths::CorePaths;
use crate::providers::{Playlist, Track};
use rusqlite::{params, Connection, OptionalExtension};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

mod media;

pub use media::{
    enforce_media_cache_limit_async, enforce_media_cache_limit_in, prune_media_cache_async,
    prune_media_cache_in, start_media_cache_maintenance, MediaCacheMaintenanceHandle,
};

pub const DEFAULT_CACHE_LIMIT_GB: u8 = 1;
pub const MAX_CACHE_LIMIT_GB: u8 = 10;
pub const GIGABYTE: u64 = 1024 * 1024 * 1024;
pub const DEFAULT_CACHE_LIMIT_BYTES: u64 = (DEFAULT_CACHE_LIMIT_GB as u64) * GIGABYTE;
pub const MIN_LYRIC_OFFSET_MS: i32 = -5_000;
pub const MAX_LYRIC_OFFSET_MS: i32 = 5_000;
pub const LYRIC_OFFSET_STEP_MS: i32 = 100;

const CACHE_SCHEMA_VERSION: i64 = 9;
const MAX_CACHE_DB_PAGES: i64 = 32_768;
const MAX_CACHED_STREAMS: i64 = 2_048;
const MAX_CACHED_PLAYLISTS: i64 = 500;
const MAX_CACHED_LIBRARIES: i64 = 64;
const MAX_CACHED_ENRICHMENTS: i64 = 4_000;
const MAX_CACHED_ANALYSES: i64 = 8_000;
const MAX_CACHED_MOTION: i64 = 1_000;
const IN_QUERY_CHUNK_SIZE: usize = 400;
const MAX_PLAYLIST_JSON_BYTES: usize = 16 * 1024 * 1024;
const PRUNE_WRITE_INTERVAL: usize = 32;

#[derive(Debug, Clone, Default)]
pub struct TrackEnrichment {
    pub cover_url: Option<String>,
    pub cover_source: String,
    pub synced_lyrics: Option<String>,
    pub plain_lyrics: Option<String>,
    pub lyrics_status: String,
    pub average_bitrate: u32,
    pub updated_at: i64,
}

/// Persisted CLAP fp16 audio embedding and top anchor scores for a single track.
#[derive(Debug, Clone, PartialEq)]
pub struct CachedClapEmbedding {
    pub track_id: String,
    pub canonical_key: String,
    pub model_version: u32,
    pub embedding_fp16: Vec<u8>,
    pub anchor_scores: Vec<(String, f32)>,
    pub analyzed_at_unix: i64,
}

/// SQLite metadata cache shared by the TUI, desktop, and Android clients.
#[derive(Clone)]
pub struct CacheDb {
    conn: Arc<Mutex<Connection>>,
    enabled: Arc<AtomicBool>,
    write_ops: Arc<AtomicUsize>,
    lyrics_cache_dir: PathBuf,
}

impl CacheDb {
    /// Opens the SQLite metadata cache under explicit `CorePaths`.
    pub fn open_with_paths(paths: &CorePaths, enabled: bool) -> Option<Self> {
        let cache = Self::open_at(&paths.cache_db_path())?;
        cache.set_enabled(enabled);
        Some(cache)
    }

    pub fn open_at(path: &Path) -> Option<Self> {
        let lyrics_cache_dir = path
            .parent()
            .map(|parent| parent.join("lyrics"))
            .unwrap_or_else(|| PathBuf::from("lyrics"));
        if let Some(parent) = path.parent() {
            let mut builder = std::fs::DirBuilder::new();
            builder.recursive(true);
            #[cfg(unix)]
            {
                use std::os::unix::fs::DirBuilderExt as _;
                builder.mode(0o700);
            }
            if let Err(error) = builder.create(parent) {
                tracing::warn!(
                    "[sonata:cache] create-directory failed path={} error={error}",
                    parent.display()
                );
                return None;
            }
        }
        #[cfg(unix)]
        {
            use std::os::unix::fs::{OpenOptionsExt as _, PermissionsExt as _};
            let mut opts = std::fs::OpenOptions::new();
            opts.read(true).write(true).create(true).mode(0o600);
            if let Err(error) = opts.open(path) {
                tracing::warn!(
                    "[sonata:cache] precreate failed path={} error={error}",
                    path.display()
                );
                return None;
            }
            let _ = std::fs::set_permissions(path, std::fs::Permissions::from_mode(0o600));
        }
        let conn = match Connection::open(path) {
            Ok(conn) => conn,
            Err(error) => {
                tracing::warn!(
                    "[sonata:cache] open failed path={} error={error}",
                    path.display()
                );
                return None;
            }
        };
        let _ = conn.busy_timeout(Duration::from_secs(5));
        if let Err(error) = conn.pragma_update(None, "max_page_count", MAX_CACHE_DB_PAGES) {
            tracing::warn!("[sonata:cache] database-size-limit failed error={error}");
        }
        let schema_version: i64 =
            match conn.pragma_query_value(None, "user_version", |row| row.get(0)) {
                Ok(version) => version,
                Err(error) => {
                    tracing::warn!("[sonata:cache] schema-version-read failed error={error}");
                    return None;
                }
            };
        if schema_version > CACHE_SCHEMA_VERSION {
            tracing::warn!(
                "[sonata:cache] schema-too-new found={schema_version} supported={CACHE_SCHEMA_VERSION} path={}",
                path.display()
            );
            return None;
        }
        let prev_user_version = schema_version;
        if let Err(error) = conn.execute_batch(
            "PRAGMA journal_mode = WAL;
             PRAGMA synchronous = NORMAL;
             PRAGMA foreign_keys = ON;
             PRAGMA temp_store = MEMORY;
             PRAGMA cache_size = -4096;
             PRAGMA mmap_size = 8388608;
             PRAGMA wal_autocheckpoint = 250;
             PRAGMA journal_size_limit = 8388608;
             PRAGMA max_page_count = 32768;
             BEGIN IMMEDIATE;
             CREATE TABLE IF NOT EXISTS stream_cache (
                 cache_key TEXT PRIMARY KEY,
                 url TEXT NOT NULL,
                 badge TEXT NOT NULL,
                 expires_at INTEGER NOT NULL
             );
             CREATE TABLE IF NOT EXISTS playlist_cache (
                 playlist_key TEXT PRIMARY KEY,
                 name TEXT NOT NULL,
                 tracks_json TEXT NOT NULL,
                 updated_at INTEGER NOT NULL
             );
             CREATE TABLE IF NOT EXISTS library_cache (
                 library_key TEXT PRIMARY KEY,
                 playlists_json TEXT NOT NULL,
                 updated_at INTEGER NOT NULL
             );
             CREATE TABLE IF NOT EXISTS track_enrichment (
                 track_id TEXT PRIMARY KEY,
                 cover_url TEXT,
                 cover_source TEXT NOT NULL DEFAULT 'none',
                 synced_lyrics TEXT,
                 plain_lyrics TEXT,
                 lyrics_status TEXT NOT NULL DEFAULT 'NONE',
                 average_bitrate INTEGER NOT NULL DEFAULT 0,
                 updated_at INTEGER NOT NULL DEFAULT 0
             );
             CREATE TABLE IF NOT EXISTS lyrics_offsets (
                 track_id TEXT PRIMARY KEY,
                 offset_ms INTEGER NOT NULL,
                 updated_at INTEGER NOT NULL
             );
             CREATE TABLE IF NOT EXISTS track_analysis (
                 track_id TEXT PRIMARY KEY,
                 analysis_version INTEGER NOT NULL,
                 duration_secs REAL NOT NULL,
                 bpm REAL,
                 beats_json TEXT NOT NULL,
                 downbeats_json TEXT NOT NULL,
                 vocal_activity_json TEXT NOT NULL,
                 intro_end_secs REAL,
                 outro_start_secs REAL,
                 loudness_rms_db REAL NOT NULL,
                 camelot_key TEXT,
                 model_version INTEGER,
                 canonical_key TEXT NOT NULL DEFAULT '',
                 analyzed_at INTEGER NOT NULL
             );
             DROP TABLE IF EXISTS motif_analysis;
             DROP TABLE IF EXISTS verse_lyric_alignment;
             CREATE TABLE IF NOT EXISTS clap_embeddings (
                 track_id            TEXT PRIMARY KEY,
                 canonical_key       TEXT NOT NULL DEFAULT '',
                 model_version       INTEGER NOT NULL,
                 embedding_fp16      BLOB NOT NULL,
                 anchor_scores_json  TEXT NOT NULL,
                 analyzed_at_unix    INTEGER NOT NULL
             );
             CREATE TABLE IF NOT EXISTS external_graph_cache (
                 cache_key           TEXT PRIMARY KEY,
                 source              TEXT NOT NULL,
                 payload_json        TEXT NOT NULL,
                 fetched_at_unix     INTEGER NOT NULL,
                 expires_at_unix     INTEGER NOT NULL
             );
             CREATE TABLE IF NOT EXISTS motion_cache (
                 cache_key           TEXT PRIMARY KEY,
                 url                 TEXT,
                 fallback_url        TEXT,
                 portrait_url        TEXT,
                 is_hls              INTEGER NOT NULL DEFAULT 0,
                 source              TEXT NOT NULL DEFAULT 'none',
                 fetched_at_unix     INTEGER NOT NULL,
                 expires_at_unix     INTEGER NOT NULL
             );
             CREATE INDEX IF NOT EXISTS stream_cache_expiry_idx ON stream_cache(expires_at);
             CREATE INDEX IF NOT EXISTS playlist_cache_updated_idx ON playlist_cache(updated_at);
             CREATE INDEX IF NOT EXISTS library_cache_updated_idx ON library_cache(updated_at);
             CREATE INDEX IF NOT EXISTS track_enrichment_lyrics_idx ON track_enrichment(lyrics_status, updated_at);
             CREATE INDEX IF NOT EXISTS track_enrichment_updated_idx ON track_enrichment(updated_at);
             CREATE INDEX IF NOT EXISTS track_analysis_analyzed_idx ON track_analysis(analyzed_at);
             CREATE INDEX IF NOT EXISTS clap_embeddings_canonical_idx ON clap_embeddings(canonical_key);
             CREATE INDEX IF NOT EXISTS clap_embeddings_analyzed_idx ON clap_embeddings(analyzed_at_unix);
             CREATE INDEX IF NOT EXISTS external_graph_cache_expires_idx ON external_graph_cache(expires_at_unix);
             CREATE INDEX IF NOT EXISTS motion_cache_expires_idx ON motion_cache(expires_at_unix);
             PRAGMA user_version = 9;
             COMMIT;",
        ) {
            tracing::warn!(
                "[sonata:cache] schema-initialize failed path={} error={error}",
                path.display()
            );
            return None;
        }
        // Idempotent v5 -> v6 / v6 -> v7 column additions for existing tables.
        ensure_table_column(&conn, "track_analysis", "camelot_key", "TEXT");
        ensure_table_column(&conn, "track_analysis", "model_version", "INTEGER");
        ensure_table_column(
            &conn,
            "track_analysis",
            "canonical_key",
            "TEXT NOT NULL DEFAULT ''",
        );
        let _ = conn.execute_batch(
            "CREATE INDEX IF NOT EXISTS track_analysis_canonical_idx ON track_analysis(canonical_key);",
        );
        if prev_user_version > 0 && prev_user_version < 3 {
            // One-time invalidation of legacy durationless / pre-lrc.red cached lyrics.
            let _ = conn.execute(
                "UPDATE track_enrichment SET synced_lyrics = NULL, plain_lyrics = NULL, lyrics_status = 'NONE'",
                [],
            );
            let _ = std::fs::remove_dir_all(&lyrics_cache_dir);
        }
        let now = now_secs() as i64;
        if let Err(error) = conn.execute(
            "DELETE FROM stream_cache WHERE expires_at <= ?1",
            params![now],
        ) {
            tracing::warn!("[sonata:cache] stream-expiry-cleanup failed error={error}");
        }
        if prev_user_version > 0 && prev_user_version < 5 {
            // One-time legacy cover & volatile stream cleanup gated by persisted schema version < 5.
            if let Err(error) = conn.execute(
                "DELETE FROM stream_cache WHERE lower(url) LIKE '%googlevideo.com%'",
                [],
            ) {
                tracing::warn!("[sonata:cache] volatile-stream-cleanup failed error={error}");
            }
            if let Err(error) = conn.execute(
                "UPDATE track_enrichment SET cover_url = NULL, cover_source = 'none'
                 WHERE track_id NOT LIKE 'jiosaavn:%'
                   AND (lower(COALESCE(cover_url, '')) LIKE '%saavncdn%'
                     OR lower(COALESCE(cover_url, '')) LIKE '%jiosaavn%')",
                [],
            ) {
                tracing::warn!("[sonata:cache] legacy-cover-invalidation failed error={error}");
            }
            invalidate_legacy_covers(&conn);
        }
        prune_library_cache_to(&conn, MAX_CACHED_LIBRARIES);
        prune_track_enrichment_to(&conn, MAX_CACHED_ENRICHMENTS);
        prune_track_analysis_to(&conn, MAX_CACHED_ANALYSES);
        let _ = prune_clap_embeddings_conn(&conn, MAX_CACHED_ANALYSES);
        let _ = conn.execute(
            "DELETE FROM external_graph_cache WHERE expires_at_unix <= ?1",
            params![now],
        );
        let _ = conn.execute(
            "DELETE FROM motion_cache WHERE expires_at_unix <= ?1",
            params![now],
        );
        prune_motion_cache_to(&conn, MAX_CACHED_MOTION);
        Some(Self {
            conn: Arc::new(Mutex::new(conn)),
            enabled: Arc::new(AtomicBool::new(true)),
            write_ops: Arc::new(AtomicUsize::new(0)),
            lyrics_cache_dir,
        })
    }

    /// Runs `PRAGMA wal_checkpoint(TRUNCATE)` and `PRAGMA optimize` to keep cache WAL compact.
    pub fn checkpoint(&self) {
        let conn = self.lock_conn();
        let _ = conn.execute_batch("PRAGMA wal_checkpoint(TRUNCATE); PRAGMA optimize;");
    }

    /// Disable cache reads and writes, and discard retained database records when turned off.
    pub fn set_enabled(&self, enabled: bool) {
        let was_enabled = self.enabled.swap(enabled, Ordering::SeqCst);
        if !enabled && was_enabled {
            let conn = Arc::clone(&self.conn);
            let enabled_flag = Arc::clone(&self.enabled);
            if let Ok(runtime) = tokio::runtime::Handle::try_current() {
                runtime.spawn_blocking(move || {
                    Self::clear_cached_records_if_disabled(&conn, &enabled_flag)
                });
            } else {
                Self::clear_cached_records_if_disabled(&conn, &enabled_flag);
            }
        }
    }

    fn lock_mutex(conn: &Mutex<Connection>) -> std::sync::MutexGuard<'_, Connection> {
        match conn.lock() {
            Ok(guard) => guard,
            Err(poisoned) => {
                tracing::warn!("[sonata:cache] recovering from poisoned database mutex");
                poisoned.into_inner()
            }
        }
    }

    fn lock_conn(&self) -> std::sync::MutexGuard<'_, Connection> {
        Self::lock_mutex(&self.conn)
    }

    fn clear_cached_records_if_disabled(conn: &Mutex<Connection>, enabled: &AtomicBool) {
        let conn = Self::lock_mutex(conn);
        if enabled.load(Ordering::SeqCst) {
            return;
        }
        if let Err(error) = conn.execute_batch(
            "BEGIN IMMEDIATE;
             DELETE FROM stream_cache;
             DELETE FROM playlist_cache;
             DELETE FROM library_cache;
             DELETE FROM track_enrichment;
             DELETE FROM track_analysis;
             DELETE FROM clap_embeddings;
             DELETE FROM external_graph_cache;
             COMMIT;
             PRAGMA wal_checkpoint(TRUNCATE);
             VACUUM;",
        ) {
            tracing::warn!("[sonata:cache] clear failed error={error}");
        }
    }

    fn clear_lyrics_records(conn: &Mutex<Connection>, lyrics_cache_dir: &Path) {
        {
            let guard = Self::lock_mutex(conn);
            if let Err(error) = guard.execute(
                "UPDATE track_enrichment SET synced_lyrics = NULL, plain_lyrics = NULL, lyrics_status = 'NONE'",
                [],
            ) {
                tracing::warn!("[sonata:cache] lyrics-clear failed error={error}");
            }
        }
        let _ = std::fs::remove_dir_all(lyrics_cache_dir);
    }

    /// Clears all persisted synced/plain lyrics from SQLite enrichment and on-disk `.lrc`/`.txt` files.
    pub fn clear_lyrics_cache(&self) {
        Self::clear_lyrics_records(&self.conn, &self.lyrics_cache_dir);
    }

    pub fn invalidate_stream(&self, track_id: &str) {
        let guard = self.lock_conn();
        let jio_key = if track_id.starts_with("jio:") {
            track_id.to_string()
        } else {
            format!("jio:{track_id}")
        };
        if let Err(error) = guard.execute(
            "DELETE FROM stream_cache WHERE cache_key IN (?1, ?2, ?3, ?4, ?5, ?6)",
            params![
                track_id,
                format!("yt:{track_id}"),
                format!("hifi:{track_id}"),
                jio_key,
                format!("tidal:{track_id}"),
                format!("qobuz:{track_id}"),
            ],
        ) {
            tracing::warn!("[sonata:cache] stream-invalidate failed error={error}");
        }
    }

    /// Purges all cached stream URLs (for example on sign-in / sign-out transitions).
    pub fn clear_stream_cache(&self) {
        let guard = self.lock_conn();
        if let Err(error) = guard.execute("DELETE FROM stream_cache", []) {
            tracing::warn!("[sonata:cache] stream-clear failed error={error}");
        }
    }

    pub fn get_track_enrichment(&self, track_id: &str) -> Option<TrackEnrichment> {
        if !self.enabled.load(Ordering::Relaxed) {
            return None;
        }
        let guard = self.lock_conn();
        let mut stmt = guard
            .prepare_cached(
                "SELECT cover_url, cover_source, synced_lyrics, plain_lyrics, lyrics_status, average_bitrate, updated_at
                 FROM track_enrichment WHERE track_id = ?1",
            )
            .ok()?;
        stmt.query_row(params![track_id], |row| {
            Ok(TrackEnrichment {
                cover_url: row.get(0)?,
                cover_source: row.get(1)?,
                synced_lyrics: row.get(2)?,
                plain_lyrics: row.get(3)?,
                lyrics_status: row.get(4)?,
                average_bitrate: row.get::<_, i64>(5)?.max(0) as u32,
                updated_at: row.get(6)?,
            })
        })
        .ok()
    }

    pub fn set_track_cover(&self, track_id: &str, url: &str, source: &str) {
        if !self.enabled.load(Ordering::Relaxed)
            || !matches!(
                source,
                "deezer"
                    | "apple"
                    | "ytm"
                    | "spotify"
                    | "jiosaavn"
                    | "tidal"
                    | "qobuz"
                    | "musicbrainz"
            )
        {
            return;
        }
        let conn = self.lock_conn();
        if let Err(error) = conn
            .prepare_cached(
                "INSERT INTO track_enrichment (track_id, cover_url, cover_source)
                 VALUES (?1, ?2, ?3)
                 ON CONFLICT(track_id) DO UPDATE SET cover_url = excluded.cover_url, cover_source = excluded.cover_source",
            )
            .and_then(|mut stmt| stmt.execute(params![track_id, url, source]))
        {
            tracing::warn!("[sonata:cache] cover-write failed track_id={track_id} error={error}");
        } else if self
            .write_ops
            .fetch_add(1, Ordering::Relaxed)
            .is_multiple_of(PRUNE_WRITE_INTERVAL)
        {
            prune_track_enrichment_to(&conn, MAX_CACHED_ENRICHMENTS);
        }
    }

    /// Returns a map of `track_id -> cover_url` for all enriched tracks with non-empty covers.
    pub fn get_track_covers_map(&self) -> std::collections::HashMap<String, String> {
        let mut map = std::collections::HashMap::new();
        if !self.enabled.load(Ordering::Relaxed) {
            return map;
        }
        let conn = self.lock_conn();
        let Ok(mut stmt) = conn.prepare_cached(
            "SELECT track_id, cover_url FROM track_enrichment
             WHERE cover_url IS NOT NULL AND trim(cover_url) != ''",
        ) else {
            return map;
        };
        if let Ok(rows) = stmt.query_map([], |row| {
            Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?))
        }) {
            for (id, url) in rows.flatten() {
                let clean = url.trim();
                if !clean.is_empty() {
                    map.insert(id, clean.to_string());
                }
            }
        }
        map
    }

    pub fn set_track_lyrics(
        &self,
        track_id: &str,
        synced: Option<&str>,
        plain: Option<&str>,
        status: &str,
        updated_at: i64,
    ) {
        if !self.enabled.load(Ordering::Relaxed) || !matches!(status, "FOUND" | "NOT_FOUND") {
            return;
        }
        let conn = self.lock_conn();
        if let Err(error) = conn
            .prepare_cached(
                "INSERT INTO track_enrichment (track_id, synced_lyrics, plain_lyrics, lyrics_status, updated_at)
                 VALUES (?1, ?2, ?3, ?4, ?5)
                 ON CONFLICT(track_id) DO UPDATE SET synced_lyrics = excluded.synced_lyrics,
                     plain_lyrics = excluded.plain_lyrics, lyrics_status = excluded.lyrics_status,
                     updated_at = excluded.updated_at",
            )
            .and_then(|mut stmt| stmt.execute(params![track_id, synced, plain, status, updated_at]))
        {
            tracing::warn!("[sonata:cache] lyrics-write failed track_id={track_id} error={error}");
        } else if self
            .write_ops
            .fetch_add(1, Ordering::Relaxed)
            .is_multiple_of(PRUNE_WRITE_INTERVAL)
        {
            prune_track_enrichment_to(&conn, MAX_CACHED_ENRICHMENTS);
        }
    }

    pub fn set_average_bitrate(&self, track_id: &str, bitrate: u32) {
        if !self.enabled.load(Ordering::Relaxed) {
            return;
        }
        let conn = self.lock_conn();
        if let Err(error) = conn
            .prepare_cached(
                "INSERT INTO track_enrichment (track_id, average_bitrate)
                 VALUES (?1, ?2)
                 ON CONFLICT(track_id) DO UPDATE SET average_bitrate = excluded.average_bitrate",
            )
            .and_then(|mut stmt| stmt.execute(params![track_id, bitrate]))
        {
            tracing::warn!("[sonata:cache] bitrate-write failed track_id={track_id} error={error}");
        } else if self
            .write_ops
            .fetch_add(1, Ordering::Relaxed)
            .is_multiple_of(PRUNE_WRITE_INTERVAL)
        {
            prune_track_enrichment_to(&conn, MAX_CACHED_ENRICHMENTS);
        }
    }

    pub fn get_stream(&self, key: &str) -> Option<(String, String)> {
        if !self.enabled.load(Ordering::Relaxed) {
            return None;
        }
        let now = now_secs() as i64;
        let guard = self.lock_conn();
        let mut stmt = guard
            .prepare_cached("SELECT url, badge, expires_at FROM stream_cache WHERE cache_key = ?1")
            .ok()?;
        stmt.query_row(params![key], |row| {
            let url: String = row.get(0)?;
            let badge: String = row.get(1)?;
            let exp: i64 = row.get(2)?;
            Ok((url, badge, exp))
        })
        .ok()
        .and_then(|(url, badge, exp)| if exp > now { Some((url, badge)) } else { None })
    }

    pub fn put_stream(&self, key: &str, url: &str, badge: &str) {
        if !self.enabled.load(Ordering::Relaxed)
            || contains_ignore_ascii_case(url, b"googlevideo.com")
        {
            return;
        }
        let now = now_secs() as i64;
        let max_ttl = now + 25 * 60;
        let expires_at = extract_url_expire(url)
            .map(|e| (e as i64).saturating_sub(180).min(max_ttl))
            .unwrap_or(max_ttl);
        if expires_at <= now {
            return;
        }
        let guard = self.lock_conn();
        if let Err(error) = guard
            .prepare_cached(
                "INSERT INTO stream_cache (cache_key, url, badge, expires_at) VALUES (?1, ?2, ?3, ?4)
                 ON CONFLICT(cache_key) DO UPDATE SET url = excluded.url, badge = excluded.badge, expires_at = excluded.expires_at",
            )
            .and_then(|mut stmt| stmt.execute(params![key, url, badge, expires_at]))
        {
            tracing::warn!("[sonata:cache] stream-write failed error={error}");
        } else if self
            .write_ops
            .fetch_add(1, Ordering::Relaxed)
            .is_multiple_of(PRUNE_WRITE_INTERVAL)
        {
            if let Err(error) = guard
                .prepare_cached(
                    "DELETE FROM stream_cache WHERE cache_key IN
                     (SELECT cache_key FROM stream_cache ORDER BY expires_at DESC LIMIT -1 OFFSET ?1)",
                )
                .and_then(|mut stmt| stmt.execute(params![MAX_CACHED_STREAMS]))
            {
                tracing::warn!("[sonata:cache] stream-prune failed error={error}");
            }
        }
    }

    /// Returns `(name, tracks, is_fresh)` if cached on disk.
    pub fn get_playlist(&self, key: &str) -> Option<(String, Vec<Track>, bool)> {
        if !self.enabled.load(Ordering::Relaxed) {
            return None;
        }
        let now = now_secs() as i64;
        let guard = self.lock_conn();
        let (name, json, updated_at): (String, String, i64) = guard
            .prepare_cached(
                "SELECT name, tracks_json, updated_at FROM playlist_cache WHERE playlist_key = ?1",
            )
            .ok()?
            .query_row(params![key], |row| {
                Ok((row.get(0)?, row.get(1)?, row.get(2)?))
            })
            .ok()?;
        drop(guard);
        let tracks: Vec<Track> = match serde_json::from_str(&json) {
            Ok(tracks) => tracks,
            Err(error) => {
                tracing::warn!(
                    "[sonata:cache] playlist-discarded key={key} reason=invalid-json error={error}"
                );
                let conn = self.lock_conn();
                let _ = conn.execute(
                    "DELETE FROM playlist_cache WHERE playlist_key = ?1",
                    params![key],
                );
                return None;
            }
        };
        let is_fresh = updated_at >= 0 && now >= updated_at && now - updated_at < 300;
        Some((name, tracks, is_fresh))
    }

    pub fn put_playlist(&self, key: &str, name: &str, tracks: &[Track]) {
        if !self.enabled.load(Ordering::Relaxed) {
            return;
        }
        let Ok(json) = serde_json::to_string(tracks) else {
            return;
        };
        if json.len() > MAX_PLAYLIST_JSON_BYTES {
            tracing::warn!("[sonata:cache] playlist-write skipped key={key} reason=cache-entry-too-large bytes={}", json.len());
            return;
        }
        let now = now_secs() as i64;
        let guard = self.lock_conn();
        if let Err(error) = guard
            .prepare_cached(
                "INSERT INTO playlist_cache (playlist_key, name, tracks_json, updated_at) VALUES (?1, ?2, ?3, ?4)
                 ON CONFLICT(playlist_key) DO UPDATE SET name = excluded.name, tracks_json = excluded.tracks_json, updated_at = excluded.updated_at",
            )
            .and_then(|mut stmt| stmt.execute(params![key, name, json, now]))
        {
            tracing::warn!("[sonata:cache] playlist-write failed key={key} error={error}");
        } else if self
            .write_ops
            .fetch_add(1, Ordering::Relaxed)
            .is_multiple_of(PRUNE_WRITE_INTERVAL)
        {
            if let Err(error) = guard
                .prepare_cached(
                    "DELETE FROM playlist_cache WHERE playlist_key IN
                     (SELECT playlist_key FROM playlist_cache ORDER BY updated_at DESC LIMIT -1 OFFSET ?1)",
                )
                .and_then(|mut stmt| stmt.execute(params![MAX_CACHED_PLAYLISTS]))
            {
                tracing::warn!("[sonata:cache] playlist-prune failed error={error}");
            }
        }
    }

    pub fn invalidate_playlist(&self, key: Option<&str>) {
        let guard = self.lock_conn();
        let result = match key {
            Some(k) => guard.execute(
                "DELETE FROM playlist_cache WHERE playlist_key = ?1",
                params![k],
            ),
            None => guard.execute("DELETE FROM playlist_cache", []),
        };
        if let Err(error) = result {
            tracing::warn!("[sonata:cache] playlist-invalidate failed error={error}");
        }
    }

    pub fn get_library(&self, key: &str) -> Option<Vec<Playlist>> {
        if !self.enabled.load(Ordering::Relaxed) {
            return None;
        }
        let guard = self.lock_conn();
        let json: String = guard
            .prepare_cached("SELECT playlists_json FROM library_cache WHERE library_key = ?1")
            .ok()?
            .query_row(params![key], |row| row.get(0))
            .ok()?;
        drop(guard);
        match serde_json::from_str(&json) {
            Ok(playlists) => Some(playlists),
            Err(error) => {
                tracing::warn!(
                    "[sonata:cache] library-discarded key={key} reason=invalid-json error={error}"
                );
                let conn = self.lock_conn();
                let _ = conn.execute(
                    "DELETE FROM library_cache WHERE library_key = ?1",
                    params![key],
                );
                None
            }
        }
    }

    pub fn put_library(&self, key: &str, playlists: &[Playlist]) {
        if !self.enabled.load(Ordering::Relaxed) {
            return;
        }
        let Ok(json) = serde_json::to_string(playlists) else {
            return;
        };
        if json.len() > MAX_PLAYLIST_JSON_BYTES {
            tracing::warn!("[sonata:cache] library-write skipped key={key} reason=cache-entry-too-large bytes={}", json.len());
            return;
        }
        let now = now_secs() as i64;
        let guard = self.lock_conn();
        if let Err(error) = guard
            .prepare_cached(
                "INSERT INTO library_cache (library_key, playlists_json, updated_at) VALUES (?1, ?2, ?3)
                 ON CONFLICT(library_key) DO UPDATE SET playlists_json = excluded.playlists_json, updated_at = excluded.updated_at",
            )
            .and_then(|mut stmt| stmt.execute(params![key, json, now]))
        {
            tracing::warn!("[sonata:cache] library-write failed key={key} error={error}");
        } else if self
            .write_ops
            .fetch_add(1, Ordering::Relaxed)
            .is_multiple_of(PRUNE_WRITE_INTERVAL)
        {
            prune_library_cache_to(&guard, MAX_CACHED_LIBRARIES);
        }
    }

    /// Returns the persisted lyrics sync offset in milliseconds for `track_id`, or `0` if unset.
    ///
    /// User-configured sync offsets remain readable even when ephemeral metadata caching is disabled.
    pub fn get_lyric_offset_ms(&self, track_id: &str) -> i32 {
        if track_id.is_empty() {
            return 0;
        }
        let guard = self.lock_conn();
        let Ok(mut stmt) =
            guard.prepare_cached("SELECT offset_ms FROM lyrics_offsets WHERE track_id = ?1")
        else {
            return 0;
        };
        stmt.query_row(params![track_id], |row| row.get::<_, i64>(0))
            .ok()
            .map(|ms| {
                clamp_lyric_offset_ms(ms.clamp(i64::from(i32::MIN), i64::from(i32::MAX)) as i32)
            })
            .unwrap_or(0)
    }

    /// Persists a clamped per-track lyrics sync offset in milliseconds, deleting rows reset to `0`.
    ///
    /// User-configured sync offsets persist independently of ephemeral cache enablement and pruning.
    pub fn set_lyric_offset_ms(&self, track_id: &str, offset_ms: i32) {
        if track_id.is_empty() {
            return;
        }
        let clamped = clamp_lyric_offset_ms(offset_ms);
        let guard = self.lock_conn();
        if clamped == 0 {
            if let Err(error) = guard
                .prepare_cached("DELETE FROM lyrics_offsets WHERE track_id = ?1")
                .and_then(|mut stmt| stmt.execute(params![track_id]))
            {
                tracing::warn!(
                    "[sonata:cache] lyric-offset-delete failed track_id={track_id} error={error}"
                );
            }
            return;
        }
        let now = now_secs() as i64;
        if let Err(error) = guard
            .prepare_cached(
                "INSERT INTO lyrics_offsets (track_id, offset_ms, updated_at)
                 VALUES (?1, ?2, ?3)
                 ON CONFLICT(track_id) DO UPDATE SET offset_ms = excluded.offset_ms, updated_at = excluded.updated_at",
            )
            .and_then(|mut stmt| stmt.execute(params![track_id, i64::from(clamped), now]))
        {
            tracing::warn!(
                "[sonata:cache] lyric-offset-write failed track_id={track_id} error={error}"
            );
        }
    }

    /// Loads persisted Automix `TrackAnalysis` for `track_id`, respecting cache enablement.
    pub fn get_track_analysis(&self, track_id: &str) -> Option<crate::automix::TrackAnalysis> {
        struct TrackAnalysisRow {
            analysis_version: i64,
            duration_secs: f64,
            bpm: Option<f64>,
            beats_json: String,
            downbeats_json: String,
            vocal_activity_json: String,
            intro_end_secs: Option<f64>,
            outro_start_secs: Option<f64>,
            loudness_rms_db: f64,
            camelot_key: Option<String>,
            model_version: Option<i64>,
            analyzed_at: i64,
        }

        if !self.enabled.load(Ordering::Relaxed) || track_id.is_empty() {
            return None;
        }
        let guard = self.lock_conn();
        let row_data = guard
            .prepare_cached(
                "SELECT analysis_version, duration_secs, bpm, beats_json, downbeats_json,
                        vocal_activity_json, intro_end_secs, outro_start_secs, loudness_rms_db,
                        camelot_key, model_version, analyzed_at
                 FROM track_analysis WHERE track_id = ?1",
            )
            .ok()?
            .query_row(params![track_id], |row| {
                Ok(TrackAnalysisRow {
                    analysis_version: row.get(0)?,
                    duration_secs: row.get(1)?,
                    bpm: row.get(2)?,
                    beats_json: row.get(3)?,
                    downbeats_json: row.get(4)?,
                    vocal_activity_json: row.get(5)?,
                    intro_end_secs: row.get(6)?,
                    outro_start_secs: row.get(7)?,
                    loudness_rms_db: row.get(8)?,
                    camelot_key: row.get(9)?,
                    model_version: row.get(10)?,
                    analyzed_at: row.get(11)?,
                })
            })
            .ok()?;
        drop(guard);

        let Ok(beats) = serde_json::from_str::<Vec<f64>>(&row_data.beats_json) else {
            let conn = self.lock_conn();
            let _ = conn.execute(
                "DELETE FROM track_analysis WHERE track_id = ?1",
                params![track_id],
            );
            return None;
        };
        let Ok(downbeats) = serde_json::from_str::<Vec<f64>>(&row_data.downbeats_json) else {
            let conn = self.lock_conn();
            let _ = conn.execute(
                "DELETE FROM track_analysis WHERE track_id = ?1",
                params![track_id],
            );
            return None;
        };
        let Ok(vocal_activity) = serde_json::from_str::<Vec<f32>>(&row_data.vocal_activity_json)
        else {
            let conn = self.lock_conn();
            let _ = conn.execute(
                "DELETE FROM track_analysis WHERE track_id = ?1",
                params![track_id],
            );
            return None;
        };

        Some(crate::automix::TrackAnalysis {
            track_id: track_id.to_string(),
            analysis_version: row_data.analysis_version.max(0) as u32,
            duration_secs: row_data.duration_secs,
            bpm: row_data.bpm,
            beats,
            downbeats,
            vocal_activity,
            intro_end_secs: row_data.intro_end_secs,
            outro_start_secs: row_data.outro_start_secs,
            loudness_rms_db: row_data.loudness_rms_db,
            camelot_key: row_data.camelot_key,
            model_version: row_data.model_version.and_then(|v| u32::try_from(v).ok()),
            analyzed_at: row_data.analyzed_at,
        })
    }

    /// Persists an Automix `TrackAnalysis` record, respecting cache enablement.
    pub fn set_track_analysis(&self, analysis: &crate::automix::TrackAnalysis) {
        self.set_track_analysis_with_key(analysis, "");
    }

    /// Persists an Automix `TrackAnalysis` record along with its normalized `canonical_key`.
    pub fn set_track_analysis_with_key(
        &self,
        analysis: &crate::automix::TrackAnalysis,
        canonical_key: &str,
    ) {
        if !self.enabled.load(Ordering::Relaxed) || analysis.track_id.is_empty() {
            return;
        }
        let (Ok(beats_json), Ok(downbeats_json), Ok(vocal_activity_json)) = (
            serde_json::to_string(&analysis.beats),
            serde_json::to_string(&analysis.downbeats),
            serde_json::to_string(&analysis.vocal_activity),
        ) else {
            return;
        };

        let guard = self.lock_conn();
        if let Err(error) = guard
            .prepare_cached(
                "INSERT INTO track_analysis (
                     track_id, analysis_version, duration_secs, bpm, beats_json, downbeats_json,
                     vocal_activity_json, intro_end_secs, outro_start_secs, loudness_rms_db,
                     camelot_key, model_version, canonical_key, analyzed_at
                 )
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13, ?14)
                 ON CONFLICT(track_id) DO UPDATE SET
                     analysis_version = excluded.analysis_version,
                     duration_secs = excluded.duration_secs,
                     bpm = excluded.bpm,
                     beats_json = excluded.beats_json,
                     downbeats_json = excluded.downbeats_json,
                     vocal_activity_json = excluded.vocal_activity_json,
                     intro_end_secs = excluded.intro_end_secs,
                     outro_start_secs = excluded.outro_start_secs,
                     loudness_rms_db = excluded.loudness_rms_db,
                     camelot_key = excluded.camelot_key,
                     model_version = excluded.model_version,
                     canonical_key = CASE WHEN excluded.canonical_key != '' THEN excluded.canonical_key ELSE track_analysis.canonical_key END,
                     analyzed_at = excluded.analyzed_at",
            )
            .and_then(|mut stmt| {
                stmt.execute(params![
                    analysis.track_id,
                    i64::from(analysis.analysis_version),
                    analysis.duration_secs,
                    analysis.bpm,
                    beats_json,
                    downbeats_json,
                    vocal_activity_json,
                    analysis.intro_end_secs,
                    analysis.outro_start_secs,
                    analysis.loudness_rms_db,
                    analysis.camelot_key,
                    analysis.model_version.map(i64::from),
                    canonical_key.trim(),
                    analysis.analyzed_at,
                ])
            })
        {
            tracing::warn!(
                "[sonata:cache] track-analysis-write failed track_id={} error={error}",
                analysis.track_id
            );
        } else if self
            .write_ops
            .fetch_add(1, Ordering::Relaxed)
            .is_multiple_of(PRUNE_WRITE_INTERVAL)
        {
            prune_track_analysis_to(&guard, MAX_CACHED_ANALYSES);
        }
    }

    /// Removes persisted Automix `TrackAnalysis` for `track_id`.
    pub fn delete_track_analysis(&self, track_id: &str) {
        if track_id.is_empty() {
            return;
        }
        let guard = self.lock_conn();
        if let Err(error) = guard
            .prepare_cached("DELETE FROM track_analysis WHERE track_id = ?1")
            .and_then(|mut stmt| stmt.execute(params![track_id]))
        {
            tracing::warn!(
                "[sonata:cache] track-analysis-delete failed track_id={track_id} error={error}"
            );
        }
    }

    /// Loads a persisted CLAP embedding record by `track_id`.
    pub fn get_clap_embedding(
        &self,
        track_id: &str,
    ) -> Result<Option<CachedClapEmbedding>, CoreError> {
        if !self.enabled.load(Ordering::Relaxed) || track_id.trim().is_empty() {
            return Ok(None);
        }
        let guard = self.lock_conn();
        let row = guard
            .prepare_cached(
                "SELECT track_id, canonical_key, model_version, embedding_fp16,
                        anchor_scores_json, analyzed_at_unix
                 FROM clap_embeddings WHERE track_id = ?1",
            )
            .and_then(|mut stmt| {
                stmt.query_row(params![track_id.trim()], parse_clap_row)
                    .optional()
            })
            .map_err(|err| CoreError::cache(err.to_string()))?;
        Ok(row)
    }

    /// Loads the newest persisted CLAP embedding matching `canonical_key`.
    pub fn get_clap_embedding_by_canonical(
        &self,
        canonical_key: &str,
    ) -> Result<Option<CachedClapEmbedding>, CoreError> {
        let key = canonical_key.trim();
        if !self.enabled.load(Ordering::Relaxed) || key.is_empty() {
            return Ok(None);
        }
        let guard = self.lock_conn();
        let row = guard
            .prepare_cached(
                "SELECT track_id, canonical_key, model_version, embedding_fp16,
                        anchor_scores_json, analyzed_at_unix
                 FROM clap_embeddings
                 WHERE canonical_key = ?1
                 ORDER BY analyzed_at_unix DESC, rowid DESC
                 LIMIT 1",
            )
            .and_then(|mut stmt| stmt.query_row(params![key], parse_clap_row).optional())
            .map_err(|err| CoreError::cache(err.to_string()))?;
        Ok(row)
    }

    /// Inserts or updates a CLAP fp16 embedding row in `clap_embeddings`.
    pub fn upsert_clap_embedding(
        &self,
        track_id: &str,
        canonical_key: &str,
        model_version: u32,
        embedding_fp16: &[u8],
        anchor_scores_json: &str,
    ) -> Result<(), CoreError> {
        let tid = track_id.trim();
        if !self.enabled.load(Ordering::Relaxed) || tid.is_empty() {
            return Ok(());
        }
        let now = now_secs() as i64;
        let guard = self.lock_conn();
        guard
            .prepare_cached(
                "INSERT INTO clap_embeddings (
                     track_id, canonical_key, model_version, embedding_fp16,
                     anchor_scores_json, analyzed_at_unix
                 )
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6)
                 ON CONFLICT(track_id) DO UPDATE SET
                     canonical_key = CASE WHEN excluded.canonical_key != '' THEN excluded.canonical_key ELSE clap_embeddings.canonical_key END,
                     model_version = excluded.model_version,
                     embedding_fp16 = excluded.embedding_fp16,
                     anchor_scores_json = excluded.anchor_scores_json,
                     analyzed_at_unix = excluded.analyzed_at_unix",
            )
            .and_then(|mut stmt| {
                stmt.execute(params![
                    tid,
                    canonical_key.trim(),
                    i64::from(model_version),
                    embedding_fp16,
                    anchor_scores_json,
                    now,
                ])
            })
            .map_err(|err| CoreError::cache(err.to_string()))?;
        if self
            .write_ops
            .fetch_add(1, Ordering::Relaxed)
            .is_multiple_of(PRUNE_WRITE_INTERVAL)
        {
            let _ = prune_clap_embeddings_conn(&guard, MAX_CACHED_ANALYSES);
        }
        Ok(())
    }

    /// Returns the total number of persisted rows in `clap_embeddings`.
    pub fn count_clap_embeddings(&self) -> Result<u64, CoreError> {
        if !self.enabled.load(Ordering::Relaxed) {
            return Ok(0);
        }
        let guard = self.lock_conn();
        let count: i64 = guard
            .prepare_cached("SELECT COUNT(*) FROM clap_embeddings")
            .and_then(|mut s| s.query_row([], |r| r.get(0)))
            .map_err(|err| CoreError::cache(err.to_string()))?;
        Ok(count.max(0) as u64)
    }

    /// Lists up to `limit` newest CLAP embedding records.
    pub fn list_clap_embeddings(
        &self,
        limit: usize,
    ) -> Result<Vec<CachedClapEmbedding>, CoreError> {
        if !self.enabled.load(Ordering::Relaxed) || limit == 0 {
            return Ok(Vec::new());
        }
        let capped = limit.min(MAX_CACHED_ANALYSES as usize) as i64;
        let guard = self.lock_conn();
        let rows = guard
            .prepare_cached(
                "SELECT track_id, canonical_key, model_version, embedding_fp16,
                        anchor_scores_json, analyzed_at_unix
                 FROM clap_embeddings
                 ORDER BY analyzed_at_unix DESC, rowid DESC
                 LIMIT ?1",
            )
            .and_then(|mut stmt| {
                stmt.query_map(params![capped], parse_clap_row)?
                    .collect::<rusqlite::Result<Vec<_>>>()
            })
            .map_err(|err| CoreError::cache(err.to_string()))?;
        Ok(rows)
    }

    /// Prunes `clap_embeddings` to at most `max_rows` newest records, returning deleted row count.
    pub fn prune_clap_embeddings_to(&self, max_rows: usize) -> Result<usize, CoreError> {
        let guard = self.lock_conn();
        prune_clap_embeddings_conn(&guard, max_rows.min(i64::MAX as usize) as i64)
    }

    /// Fetches a non-expired JSON payload from `external_graph_cache`.
    pub fn get_external_graph_cache(
        &self,
        cache_key: &str,
        now_unix: i64,
    ) -> Result<Option<String>, CoreError> {
        let key = cache_key.trim();
        if !self.enabled.load(Ordering::Relaxed) || key.is_empty() {
            return Ok(None);
        }
        let guard = self.lock_conn();
        let payload = guard
            .prepare_cached(
                "SELECT payload_json FROM external_graph_cache
                 WHERE cache_key = ?1 AND expires_at_unix > ?2",
            )
            .and_then(|mut stmt| {
                stmt.query_row(params![key, now_unix], |row| row.get(0))
                    .optional()
            })
            .map_err(|err| CoreError::cache(err.to_string()))?;
        Ok(payload)
    }

    /// Inserts or replaces an entry in `external_graph_cache` with a TTL in seconds.
    pub fn put_external_graph_cache(
        &self,
        cache_key: &str,
        source: &str,
        payload_json: &str,
        now_unix: i64,
        ttl_secs: i64,
    ) -> Result<(), CoreError> {
        let key = cache_key.trim();
        if !self.enabled.load(Ordering::Relaxed) || key.is_empty() || ttl_secs <= 0 {
            return Ok(());
        }
        let expires_at = now_unix.saturating_add(ttl_secs);
        let guard = self.lock_conn();
        guard
            .prepare_cached(
                "INSERT INTO external_graph_cache (
                     cache_key, source, payload_json, fetched_at_unix, expires_at_unix
                 )
                 VALUES (?1, ?2, ?3, ?4, ?5)
                 ON CONFLICT(cache_key) DO UPDATE SET
                     source = excluded.source,
                     payload_json = excluded.payload_json,
                     fetched_at_unix = excluded.fetched_at_unix,
                     expires_at_unix = excluded.expires_at_unix",
            )
            .and_then(|mut stmt| {
                stmt.execute(params![
                    key,
                    source.trim(),
                    payload_json,
                    now_unix,
                    expires_at,
                ])
            })
            .map_err(|err| CoreError::cache(err.to_string()))?;
        Ok(())
    }

    /// Deletes expired entries from `external_graph_cache`, returning the number of deleted rows.
    pub fn prune_external_graph_cache(&self, now_unix: i64) -> Result<usize, CoreError> {
        let guard = self.lock_conn();
        guard
            .prepare_cached("DELETE FROM external_graph_cache WHERE expires_at_unix <= ?1")
            .and_then(|mut stmt| stmt.execute(params![now_unix]))
            .map_err(|err| CoreError::cache(err.to_string()))
    }

    /// Reads a fresh animated-artwork entry from `motion_cache`.
    /// Returns `None` on miss/expiry, `Some(None)` on fresh negative hit, `Some(Some(media))` on hit.
    pub fn get_motion_cache(&self, cache_key: &str) -> Option<Option<crate::motion::MotionMedia>> {
        let key = cache_key.trim();
        if !self.enabled.load(Ordering::Relaxed) || key.is_empty() {
            return None;
        }
        let now = now_secs() as i64;
        let guard = self.lock_conn();
        type MotionCacheRow = (Option<String>, Option<String>, Option<String>, i64, String);
        let row: Option<MotionCacheRow> = guard
            .prepare_cached(
                "SELECT url, fallback_url, portrait_url, is_hls, source
                 FROM motion_cache
                 WHERE cache_key = ?1 AND expires_at_unix > ?2",
            )
            .and_then(|mut stmt| {
                stmt.query_row(params![key, now], |r| {
                    Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?))
                })
                .optional()
            })
            .ok()
            .flatten();
        let (url_opt, fallback_url, portrait_url, is_hls, source_str) = row?;
        let Some(url) = url_opt.filter(|u| !u.trim().is_empty()) else {
            return Some(None);
        };
        let source = match source_str.as_str() {
            "apple_music" => crate::motion::MotionMediaSource::AppleMusic,
            "apple_music_html" => crate::motion::MotionMediaSource::AppleMusicHtml,
            "tidal" => crate::motion::MotionMediaSource::Tidal,
            _ => crate::motion::MotionMediaSource::Community,
        };
        let kind = if is_hls != 0 {
            crate::motion::MotionMediaKind::Hls
        } else {
            crate::motion::MotionMediaKind::Mp4
        };
        Some(Some(crate::motion::MotionMedia {
            url,
            fallback_url,
            portrait_url,
            kind,
            source,
        }))
    }

    /// Persists a positive or negative animated-artwork result in `motion_cache`.
    pub fn set_motion_cache(
        &self,
        cache_key: &str,
        media: Option<&crate::motion::MotionMedia>,
        ttl_secs: u64,
    ) {
        let key = cache_key.trim();
        if !self.enabled.load(Ordering::Relaxed) || key.is_empty() || ttl_secs == 0 {
            return;
        }
        let now = now_secs() as i64;
        let expires_at = now.saturating_add(ttl_secs as i64);
        let guard = self.lock_conn();
        let (url, fallback_url, portrait_url, is_hls, source) = match media {
            Some(m) => (
                Some(m.url.as_str()),
                m.fallback_url.as_deref(),
                m.portrait_url.as_deref(),
                if m.kind == crate::motion::MotionMediaKind::Hls {
                    1i64
                } else {
                    0i64
                },
                match m.source {
                    crate::motion::MotionMediaSource::AppleMusic => "apple_music",
                    crate::motion::MotionMediaSource::AppleMusicHtml => "apple_music_html",
                    crate::motion::MotionMediaSource::Tidal => "tidal",
                    crate::motion::MotionMediaSource::Community => "community",
                },
            ),
            None => (None, None, None, 0i64, "none"),
        };
        if let Err(error) = guard
            .prepare_cached(
                "INSERT INTO motion_cache (
                     cache_key, url, fallback_url, portrait_url, is_hls, source,
                     fetched_at_unix, expires_at_unix
                 ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8)
                 ON CONFLICT(cache_key) DO UPDATE SET
                     url = excluded.url,
                     fallback_url = excluded.fallback_url,
                     portrait_url = excluded.portrait_url,
                     is_hls = excluded.is_hls,
                     source = excluded.source,
                     fetched_at_unix = excluded.fetched_at_unix,
                     expires_at_unix = excluded.expires_at_unix",
            )
            .and_then(|mut stmt| {
                stmt.execute(params![
                    key,
                    url,
                    fallback_url,
                    portrait_url,
                    is_hls,
                    source,
                    now,
                    expires_at,
                ])
            })
        {
            tracing::warn!("[sonata:cache] motion-cache-upsert failed error={error}");
        }
        if self
            .write_ops
            .fetch_add(1, Ordering::Relaxed)
            .is_multiple_of(PRUNE_WRITE_INTERVAL)
        {
            let _ = guard.execute(
                "DELETE FROM motion_cache WHERE expires_at_unix <= ?1",
                params![now],
            );
            prune_motion_cache_to(&guard, MAX_CACHED_MOTION);
        }
    }

    /// Clears all persisted animated-artwork cache entries.
    pub fn clear_motion_cache(&self) {
        let guard = self.lock_conn();
        if let Err(error) = guard.execute("DELETE FROM motion_cache", []) {
            tracing::warn!("[sonata:cache] motion-clear failed error={error}");
        }
    }

    /// Batch-loads cached `TrackAnalysis` records for the provided track IDs (chunked `IN`).
    pub fn get_track_analyses_for_ids(
        &self,
        ids: &[String],
    ) -> std::collections::HashMap<String, crate::automix::TrackAnalysis> {
        self.query_track_analysis_map_by_column("track_id", ids)
    }

    /// Batch-loads cached `TrackAnalysis` records keyed by normalized `canonical_key`.
    pub fn get_track_analyses_by_canonical_keys(
        &self,
        keys: &[String],
    ) -> std::collections::HashMap<String, crate::automix::TrackAnalysis> {
        self.query_track_analysis_map_by_column("canonical_key", keys)
    }

    fn query_track_analysis_map_by_column(
        &self,
        column: &str,
        values: &[String],
    ) -> std::collections::HashMap<String, crate::automix::TrackAnalysis> {
        let mut out = std::collections::HashMap::new();
        if !self.enabled.load(Ordering::Relaxed) || values.is_empty() {
            return out;
        }
        let clean: Vec<&str> = values
            .iter()
            .map(|s| s.trim())
            .filter(|s| !s.is_empty())
            .collect();
        if clean.is_empty() {
            return out;
        }
        let guard = self.lock_conn();
        for chunk in clean.chunks(IN_QUERY_CHUNK_SIZE) {
            let placeholders = std::iter::repeat_n("?", chunk.len())
                .collect::<Vec<_>>()
                .join(",");
            let sql = format!(
                "SELECT {column}, track_id, analysis_version, duration_secs, bpm, beats_json,
                        downbeats_json, vocal_activity_json, intro_end_secs, outro_start_secs,
                        loudness_rms_db, camelot_key, model_version, analyzed_at
                 FROM track_analysis WHERE {column} IN ({placeholders})"
            );
            let Ok(mut stmt) = guard.prepare(&sql) else {
                continue;
            };
            let params_iter = rusqlite::params_from_iter(chunk.iter().copied());
            let Ok(rows) = stmt.query_map(params_iter, |row| {
                Ok((
                    row.get::<_, String>(0)?,
                    row.get::<_, String>(1)?,
                    row.get::<_, i64>(2)?,
                    row.get::<_, f64>(3)?,
                    row.get::<_, Option<f64>>(4)?,
                    row.get::<_, String>(5)?,
                    row.get::<_, String>(6)?,
                    row.get::<_, String>(7)?,
                    row.get::<_, Option<f64>>(8)?,
                    row.get::<_, Option<f64>>(9)?,
                    row.get::<_, f64>(10)?,
                    row.get::<_, Option<String>>(11)?,
                    row.get::<_, Option<i64>>(12)?,
                    row.get::<_, i64>(13)?,
                ))
            }) else {
                continue;
            };
            for row in rows.flatten() {
                let (
                    map_key,
                    track_id,
                    analysis_version,
                    duration_secs,
                    bpm,
                    beats_json,
                    downbeats_json,
                    vocal_json,
                    intro_end_secs,
                    outro_start_secs,
                    loudness_rms_db,
                    camelot_key,
                    model_version,
                    analyzed_at,
                ) = row;
                let (Ok(beats), Ok(downbeats), Ok(vocal_activity)) = (
                    serde_json::from_str::<Vec<f64>>(&beats_json),
                    serde_json::from_str::<Vec<f64>>(&downbeats_json),
                    serde_json::from_str::<Vec<f32>>(&vocal_json),
                ) else {
                    continue;
                };
                out.insert(
                    map_key,
                    crate::automix::TrackAnalysis {
                        track_id,
                        analysis_version: analysis_version.max(0) as u32,
                        duration_secs,
                        bpm,
                        beats,
                        downbeats,
                        vocal_activity,
                        intro_end_secs,
                        outro_start_secs,
                        loudness_rms_db,
                        camelot_key,
                        model_version: model_version.and_then(|v| u32::try_from(v).ok()),
                        analyzed_at,
                    },
                );
            }
        }
        out
    }

    /// Returns cached analysis counts as `(clap_embeddings_count, track_analysis_count, 0)`.
    pub fn count_model_analyses(&self) -> (u64, u64, u64) {
        if !self.enabled.load(Ordering::Relaxed) {
            return (0, 0, 0);
        }
        let guard = self.lock_conn();
        let count_of = |sql: &str| -> u64 {
            guard
                .prepare_cached(sql)
                .and_then(|mut s| s.query_row([], |r| r.get::<_, i64>(0)))
                .unwrap_or(0)
                .max(0) as u64
        };
        (
            count_of("SELECT COUNT(*) FROM clap_embeddings"),
            count_of("SELECT COUNT(*) FROM track_analysis"),
            0,
        )
    }
}

/// Clamps a per-track lyrics sync offset in milliseconds to `[MIN_LYRIC_OFFSET_MS, MAX_LYRIC_OFFSET_MS]`.
pub fn clamp_lyric_offset_ms(offset_ms: i32) -> i32 {
    offset_ms.clamp(MIN_LYRIC_OFFSET_MS, MAX_LYRIC_OFFSET_MS)
}

/// Applies a lyrics sync offset in milliseconds to a playback position in seconds.
///
/// Positive offsets delay lyrics so they appear later: `(position_secs - offset_ms / 1000.0).max(0.0)`.
pub fn apply_lyric_offset_secs(position_secs: f64, offset_ms: i32) -> f64 {
    let clamped = clamp_lyric_offset_ms(offset_ms);
    (position_secs - f64::from(clamped) / 1000.0).max(0.0)
}

/// Computes the playback seek target in seconds when jumping to a synced lyric line timestamp.
///
/// Positive offsets shift playback later to match the delayed lyric display: `(line_time_secs + offset_ms / 1000.0).max(0.0)`.
pub fn lyric_seek_target_secs(line_time_secs: f64, offset_ms: i32) -> f64 {
    let clamped = clamp_lyric_offset_ms(offset_ms);
    (line_time_secs + f64::from(clamped) / 1000.0).max(0.0)
}

/// Returns the SQLite storage key for per-track lyrics sync offsets, isolating Music Video mode.
pub fn lyric_offset_storage_key(track_id: &str, video_mode: bool) -> String {
    if video_mode {
        format!("{track_id}:video")
    } else {
        track_id.to_string()
    }
}

impl Drop for CacheDb {
    fn drop(&mut self) {
        if Arc::strong_count(&self.conn) == 1 {
            if let Ok(conn) = self.conn.lock() {
                let _ = conn.execute_batch("PRAGMA optimize; PRAGMA wal_checkpoint(PASSIVE);");
            }
        }
    }
}

fn prune_motion_cache_to(conn: &Connection, limit: i64) {
    let _ = conn.execute(
        "DELETE FROM motion_cache WHERE cache_key NOT IN (
             SELECT cache_key FROM motion_cache ORDER BY fetched_at_unix DESC LIMIT ?1
         )",
        params![limit],
    );
}

fn prune_library_cache_to(conn: &Connection, limit: i64) {
    if let Err(error) = conn
        .prepare_cached(
            "DELETE FROM library_cache WHERE library_key IN
             (SELECT library_key FROM library_cache ORDER BY updated_at DESC, rowid DESC LIMIT -1 OFFSET ?1)",
        )
        .and_then(|mut stmt| stmt.execute(params![limit]))
    {
        tracing::warn!("[sonata:cache] library-prune failed error={error}");
    }
}

fn prune_track_enrichment_to(conn: &Connection, limit: i64) {
    if let Err(error) = conn
        .prepare_cached(
            "DELETE FROM track_enrichment WHERE track_id IN
             (SELECT track_id FROM track_enrichment ORDER BY updated_at DESC, rowid DESC LIMIT -1 OFFSET ?1)",
        )
        .and_then(|mut stmt| stmt.execute(params![limit]))
    {
        tracing::warn!("[sonata:cache] track-enrichment-prune failed error={error}");
    }
}

fn prune_track_analysis_to(conn: &Connection, limit: i64) {
    if let Err(error) = conn
        .prepare_cached(
            "DELETE FROM track_analysis WHERE track_id IN
             (SELECT track_id FROM track_analysis ORDER BY analyzed_at DESC, rowid DESC LIMIT -1 OFFSET ?1)",
        )
        .and_then(|mut stmt| stmt.execute(params![limit]))
    {
        tracing::warn!("[sonata:cache] track-analysis-prune failed error={error}");
    }
}

fn ensure_table_column(conn: &Connection, table: &str, column: &str, col_type: &str) {
    let exists = conn
        .prepare(&format!("PRAGMA table_info({table})"))
        .and_then(|mut stmt| {
            let mut rows = stmt.query([])?;
            while let Some(row) = rows.next()? {
                let name: String = row.get(1)?;
                if name == column {
                    return Ok(true);
                }
            }
            Ok(false)
        })
        .unwrap_or(false);
    if !exists {
        let sql = format!("ALTER TABLE {table} ADD COLUMN {column} {col_type}");
        if let Err(error) = conn.execute(&sql, []) {
            tracing::warn!(
                "[sonata:cache] {table} column migration failed column={column} error={error}"
            );
        }
    }
}

fn parse_clap_row(row: &rusqlite::Row<'_>) -> rusqlite::Result<CachedClapEmbedding> {
    let anchors_json: String = row.get(4)?;
    let anchor_scores =
        serde_json::from_str::<Vec<(String, f32)>>(&anchors_json).unwrap_or_default();
    Ok(CachedClapEmbedding {
        track_id: row.get(0)?,
        canonical_key: row.get(1)?,
        model_version: row.get::<_, i64>(2)?.max(0) as u32,
        embedding_fp16: row.get(3)?,
        anchor_scores,
        analyzed_at_unix: row.get(5)?,
    })
}

fn prune_clap_embeddings_conn(conn: &Connection, limit: i64) -> Result<usize, CoreError> {
    conn.prepare_cached(
        "DELETE FROM clap_embeddings WHERE track_id IN
         (SELECT track_id FROM clap_embeddings ORDER BY analyzed_at_unix DESC, rowid DESC LIMIT -1 OFFSET ?1)",
    )
    .and_then(|mut stmt| stmt.execute(params![limit.max(0)]))
    .map_err(|err| CoreError::cache(err.to_string()))
}

fn invalidate_legacy_covers(conn: &Connection) {
    let playlist_rows = conn
        .prepare(
            "SELECT playlist_key, tracks_json FROM playlist_cache
             WHERE lower(tracks_json) LIKE '%saavncdn%' OR lower(tracks_json) LIKE '%jiosaavn%'",
        )
        .and_then(|mut statement| {
            statement
                .query_map([], |row| {
                    Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?))
                })?
                .collect::<rusqlite::Result<Vec<_>>>()
        });
    if let Ok(rows) = playlist_rows {
        for (key, json) in rows {
            let Ok(mut tracks) = serde_json::from_str::<Vec<Track>>(&json) else {
                continue;
            };
            let mut changed = false;
            for track in &mut tracks {
                if !track.is_jiosaavn()
                    && track
                        .thumbnail_url
                        .as_deref()
                        .is_some_and(is_legacy_cover_url)
                {
                    track.thumbnail_url = None;
                    changed = true;
                }
            }
            if changed {
                if let Ok(cleaned) = serde_json::to_string(&tracks) {
                    let _ = conn.execute(
                        "UPDATE playlist_cache SET tracks_json = ?1 WHERE playlist_key = ?2",
                        params![cleaned, key],
                    );
                }
            }
        }
    }

    let library_rows = conn
        .prepare(
            "SELECT library_key, playlists_json FROM library_cache
             WHERE lower(playlists_json) LIKE '%saavncdn%' OR lower(playlists_json) LIKE '%jiosaavn%'",
        )
        .and_then(|mut statement| {
            statement
                .query_map([], |row| Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?)))?
                .collect::<rusqlite::Result<Vec<_>>>()
        });
    if let Ok(rows) = library_rows {
        for (key, json) in rows {
            let Ok(mut playlists) = serde_json::from_str::<Vec<Playlist>>(&json) else {
                continue;
            };
            let mut changed = false;
            for playlist in &mut playlists {
                if playlist
                    .thumbnail_url
                    .as_deref()
                    .is_some_and(is_legacy_cover_url)
                {
                    playlist.thumbnail_url = None;
                    changed = true;
                }
            }
            if changed {
                if let Ok(cleaned) = serde_json::to_string(&playlists) {
                    let _ = conn.execute(
                        "UPDATE library_cache SET playlists_json = ?1 WHERE library_key = ?2",
                        params![cleaned, key],
                    );
                }
            }
        }
    }
}

fn contains_ignore_ascii_case(haystack: &str, needle: &[u8]) -> bool {
    haystack
        .as_bytes()
        .windows(needle.len())
        .any(|window| window.eq_ignore_ascii_case(needle))
}

fn is_legacy_cover_url(url: &str) -> bool {
    contains_ignore_ascii_case(url, b"saavncdn") || contains_ignore_ascii_case(url, b"jiosaavn")
}

fn now_secs() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

pub fn extract_url_expire(url: &str) -> Option<u64> {
    let idx = url.find("expire=")?;
    let rest = &url[idx + "expire=".len()..];
    let len = rest.bytes().take_while(|b| b.is_ascii_digit()).count();
    rest.get(..len)?.parse::<u64>().ok()
}

pub fn is_stream_url_fresh(url: &str) -> bool {
    if !url.starts_with("http") {
        return std::path::Path::new(url).exists();
    }
    is_remote_stream_url_fresh(url)
}

/// Async-safe freshness check that avoids blocking `Path::exists()` on local stream paths.
pub async fn is_stream_url_fresh_async(url: &str) -> bool {
    if !url.starts_with("http") {
        return tokio::fs::try_exists(url).await.unwrap_or(false);
    }
    is_remote_stream_url_fresh(url)
}

fn is_remote_stream_url_fresh(url: &str) -> bool {
    if let Some(exp) = extract_url_expire(url) {
        exp > now_secs().saturating_add(180)
    } else {
        true
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::providers::ProviderSource;
    use std::sync::atomic::AtomicU64;

    static TEST_DB_COUNTER: AtomicU64 = AtomicU64::new(0);

    fn unique_test_db_path(prefix: &str) -> PathBuf {
        let seq = TEST_DB_COUNTER.fetch_add(1, Ordering::Relaxed);
        std::env::temp_dir().join(format!("sonata_{prefix}_{}_{}.db", std::process::id(), seq))
    }

    fn cleanup_test_db(path: &PathBuf) {
        let _ = std::fs::remove_file(path);
        let _ = std::fs::remove_file(format!("{}-wal", path.display()));
        let _ = std::fs::remove_file(format!("{}-shm", path.display()));
    }

    #[test]
    fn extracts_youtube_expire_param() {
        let url = "https://rr4.googlevideo.com/videoplayback?expire=1795030319&itag=774";
        assert_eq!(extract_url_expire(url), Some(1795030319));
        assert_eq!(extract_url_expire("https://example.com/test.mp4"), None);
    }

    #[test]
    fn persists_streams_and_playlists_in_sqlite() {
        let tmp = unique_test_db_path("test");
        let db = CacheDb::open_at(&tmp).expect("open sqlite cache");
        db.put_stream("yt:123", "https://example.com/audio.webm", "OPUS 321kbps");
        let got = db.get_stream("yt:123").expect("cached stream");
        assert_eq!(got.0, "https://example.com/audio.webm");
        assert_eq!(got.1, "OPUS 321kbps");

        let tracks = vec![Track {
            id: "123".into(),
            title: "Song".into(),
            artist: "Artist".into(),
            album: String::new(),
            duration_secs: Some(180),
            thumbnail_url: None,
            source: ProviderSource::YouTubeMusic,
            audio_badge: None,
            set_video_id: None,
            liked: false,
            album_id: None,
            is_explicit: false,
        }];
        db.put_playlist("ytm:VLLM", "Liked Music", &tracks);
        let (name, loaded, fresh) = db.get_playlist("ytm:VLLM").expect("cached playlist");
        assert_eq!(name, "Liked Music");
        assert_eq!(loaded.len(), 1);
        assert!(fresh);

        cleanup_test_db(&tmp);
    }

    #[test]
    fn excludes_volatile_googlevideo_streams() {
        let tmp = unique_test_db_path("volatile");
        let db = CacheDb::open_at(&tmp).expect("open sqlite cache");
        db.put_stream(
            "yt:123",
            "https://rr1.googlevideo.com/videoplayback?expire=1795030319&itag=251",
            "OPUS 263kbps",
        );
        assert!(db.get_stream("yt:123").is_none());
        cleanup_test_db(&tmp);
    }

    #[test]
    fn reopens_existing_v3_database() {
        let tmp = unique_test_db_path("reopen_v3");
        {
            let db = CacheDb::open_at(&tmp).expect("initial open");
            db.put_stream("yt:abc", "https://example.com/a.m4a", "AAC 256kbps");
        }
        let reopened = CacheDb::open_at(&tmp).expect("reopen v3 cache");
        let got = reopened.get_stream("yt:abc").expect("persisted stream");
        assert_eq!(got.0, "https://example.com/a.m4a");
        assert_eq!(got.1, "AAC 256kbps");
        cleanup_test_db(&tmp);
    }

    #[cfg(unix)]
    #[test]
    fn creates_private_cache_directory_and_database_permissions() {
        use std::os::unix::fs::PermissionsExt as _;

        let seq = TEST_DB_COUNTER.fetch_add(1, Ordering::Relaxed);
        let dir =
            std::env::temp_dir().join(format!("sonata_cache_priv_{}_{}", std::process::id(), seq));
        let _ = std::fs::remove_dir_all(&dir);
        let db_path = dir.join("sonata_cache.db");

        let _db = CacheDb::open_at(&db_path).expect("open private sqlite cache");
        let dir_mode = std::fs::metadata(&dir)
            .expect("dir metadata")
            .permissions()
            .mode()
            & 0o777;
        let db_mode = std::fs::metadata(&db_path)
            .expect("db metadata")
            .permissions()
            .mode()
            & 0o777;
        assert_eq!(dir_mode, 0o700);
        assert_eq!(db_mode, 0o600);

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn lyric_offset_helpers_clamp_and_apply_sign_convention() {
        assert_eq!(clamp_lyric_offset_ms(-9_500), MIN_LYRIC_OFFSET_MS);
        assert_eq!(clamp_lyric_offset_ms(9_500), MAX_LYRIC_OFFSET_MS);
        assert_eq!(clamp_lyric_offset_ms(-300), -300);

        // Positive offset delays lyrics (effective lyrics clock moves earlier).
        assert!((apply_lyric_offset_secs(10.0, 200) - 9.8).abs() < 1e-9);
        assert!((apply_lyric_offset_secs(0.1, 500) - 0.0).abs() < 1e-9);
        // Negative offset advances lyrics (effective lyrics clock moves later).
        assert!((apply_lyric_offset_secs(10.0, -300) - 10.3).abs() < 1e-9);

        // Seeking to a lyric line adds the offset back to playback time.
        assert!((lyric_seek_target_secs(12.0, 200) - 12.2).abs() < 1e-9);
        assert!((lyric_seek_target_secs(0.1, -500) - 0.0).abs() < 1e-9);

        assert_eq!(
            lyric_offset_storage_key("test-track-1", false),
            "test-track-1"
        );
        assert_eq!(
            lyric_offset_storage_key("test-track-1", true),
            "test-track-1:video"
        );
    }

    #[test]
    fn persists_updates_clamps_and_resets_lyric_offsets() {
        let tmp = unique_test_db_path("lyric_offsets");
        {
            let db = CacheDb::open_at(&tmp).expect("open sqlite cache");
            assert_eq!(db.get_lyric_offset_ms("test-track-1"), 0);

            db.set_lyric_offset_ms("test-track-1", 300);
            assert_eq!(db.get_lyric_offset_ms("test-track-1"), 300);

            // Clamping on write.
            db.set_lyric_offset_ms("test-track-1", 12_000);
            assert_eq!(db.get_lyric_offset_ms("test-track-1"), MAX_LYRIC_OFFSET_MS);
            db.set_lyric_offset_ms("test-track-1", -12_000);
            assert_eq!(db.get_lyric_offset_ms("test-track-1"), MIN_LYRIC_OFFSET_MS);

            // Video key isolation.
            let video_key = lyric_offset_storage_key("test-track-1", true);
            db.set_lyric_offset_ms(&video_key, 400);
            assert_eq!(db.get_lyric_offset_ms("test-track-1"), MIN_LYRIC_OFFSET_MS);
            assert_eq!(db.get_lyric_offset_ms(&video_key), 400);

            // Resetting to 0 deletes the row cleanly.
            db.set_lyric_offset_ms("test-track-1", 0);
            assert_eq!(db.get_lyric_offset_ms("test-track-1"), 0);
            let count: i64 = db
                .lock_conn()
                .query_row(
                    "SELECT COUNT(*) FROM lyrics_offsets WHERE track_id = ?1",
                    params!["test-track-1"],
                    |row| row.get(0),
                )
                .expect("count lyrics_offsets row");
            assert_eq!(count, 0);

            // Clearing ephemeral cache or disabling caching must not drop user offsets.
            db.clear_lyrics_cache();
            db.set_enabled(false);
            assert_eq!(db.get_lyric_offset_ms(&video_key), 400);
            db.set_lyric_offset_ms(&video_key, -200);
            assert_eq!(db.get_lyric_offset_ms(&video_key), -200);
        }

        // Persisted across reopen without wiping existing tables.
        let reopened = CacheDb::open_at(&tmp).expect("reopen sqlite cache");
        assert_eq!(
            reopened.get_lyric_offset_ms(&lyric_offset_storage_key("test-track-1", true)),
            -200
        );
        cleanup_test_db(&tmp);
    }

    #[test]
    fn track_analysis_round_trip_and_cache_enable_flag() {
        use crate::automix::{TrackAnalysis, AUTOMIX_ANALYSIS_VERSION};

        let tmp = unique_test_db_path("track_analysis");
        let db = CacheDb::open_at(&tmp).expect("open sqlite cache");
        assert!(db.get_track_analysis("test-track-1").is_none());

        let sample = TrackAnalysis {
            track_id: "test-track-1".into(),
            analysis_version: AUTOMIX_ANALYSIS_VERSION,
            duration_secs: 215.5,
            bpm: Some(124.5),
            beats: vec![0.5, 1.0, 1.5, 2.0],
            downbeats: vec![0.5, 2.5],
            vocal_activity: vec![0.1, 0.85, 0.9, 0.2],
            intro_end_secs: Some(12.0),
            outro_start_secs: Some(196.0),
            loudness_rms_db: -11.25,
            camelot_key: Some("8A".into()),
            model_version: Some(1),
            analyzed_at: 1_700_000_123,
        };
        db.set_track_analysis(&sample);
        let loaded = db
            .get_track_analysis("test-track-1")
            .expect("loaded track analysis");
        assert_eq!(loaded, sample);

        let updated = TrackAnalysis {
            bpm: Some(125.0),
            ..sample
        };
        db.set_track_analysis(&updated);
        assert_eq!(db.get_track_analysis("test-track-1"), Some(updated.clone()));

        db.delete_track_analysis("test-track-1");
        assert!(db.get_track_analysis("test-track-1").is_none());

        // Respects cache enablement: writes ignored and reads return None when disabled.
        db.set_track_analysis(&updated);
        db.set_enabled(false);
        assert!(db.get_track_analysis("test-track-1").is_none());
        db.set_track_analysis(&updated);
        db.set_enabled(true);
        assert!(db.get_track_analysis("test-track-1").is_none());

        cleanup_test_db(&tmp);
    }

    #[test]
    fn migrates_v3_database_to_v4_without_wiping_existing_tables() {
        let tmp = unique_test_db_path("migrate_v3_v4");
        {
            let conn = Connection::open(&tmp).expect("create raw v3 sqlite");
            conn.execute_batch(
                "CREATE TABLE stream_cache (cache_key TEXT PRIMARY KEY, url TEXT NOT NULL, badge TEXT NOT NULL, expires_at INTEGER NOT NULL);
                 CREATE TABLE playlist_cache (playlist_key TEXT PRIMARY KEY, name TEXT NOT NULL, tracks_json TEXT NOT NULL, updated_at INTEGER NOT NULL);
                 CREATE TABLE library_cache (library_key TEXT PRIMARY KEY, playlists_json TEXT NOT NULL, updated_at INTEGER NOT NULL);
                 CREATE TABLE track_enrichment (track_id TEXT PRIMARY KEY, cover_url TEXT, cover_source TEXT NOT NULL DEFAULT 'none', synced_lyrics TEXT, plain_lyrics TEXT, lyrics_status TEXT NOT NULL DEFAULT 'NONE', average_bitrate INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL DEFAULT 0);
                 CREATE TABLE lyrics_offsets (track_id TEXT PRIMARY KEY, offset_ms INTEGER NOT NULL, updated_at INTEGER NOT NULL);
                 PRAGMA user_version = 3;",
            )
            .expect("init v3 schema");
            conn.execute(
                "INSERT INTO track_enrichment (track_id, synced_lyrics, lyrics_status, updated_at) VALUES (?1, ?2, ?3, ?4)",
                params!["test-track-1", "[00:01.00]Hello", "FOUND", 1_700_000_000],
            )
            .expect("insert v3 lyrics");
            conn.execute(
                "INSERT INTO lyrics_offsets (track_id, offset_ms, updated_at) VALUES (?1, ?2, ?3)",
                params!["test-track-1", 250, 1_700_000_000],
            )
            .expect("insert v3 offset");
        }

        let db = CacheDb::open_at(&tmp).expect("open migrated v4 db");
        let version: i64 = db
            .lock_conn()
            .pragma_query_value(None, "user_version", |r| r.get(0))
            .expect("read user_version");
        assert_eq!(version, CACHE_SCHEMA_VERSION);

        let enrichment = db
            .get_track_enrichment("test-track-1")
            .expect("v3 track_enrichment preserved");
        assert_eq!(enrichment.synced_lyrics.as_deref(), Some("[00:01.00]Hello"));
        assert_eq!(enrichment.lyrics_status, "FOUND");
        assert_eq!(db.get_lyric_offset_ms("test-track-1"), 250);

        cleanup_test_db(&tmp);
    }

    #[tokio::test]
    async fn clear_lyrics_cache_completes_synchronously_inside_tokio_runtime() {
        let tmp = unique_test_db_path("clear_lyrics_sync");
        let db = std::sync::Arc::new(CacheDb::open_at(&tmp).expect("open sqlite cache"));
        db.set_track_lyrics(
            "test-track-1",
            Some("[00:01.00]Synced line"),
            Some("Plain line"),
            "FOUND",
            1_700_000_000,
        );
        std::fs::create_dir_all(&db.lyrics_cache_dir).expect("create lyrics dir");
        let lrc_file = db.lyrics_cache_dir.join("test-track-1.lrc");
        std::fs::write(&lrc_file, "[00:01.00]Synced line").expect("write cached lrc");

        let db_for_blocking = std::sync::Arc::clone(&db);
        tokio::task::spawn_blocking(move || {
            db_for_blocking.clear_lyrics_cache();
            let enrichment = db_for_blocking
                .get_track_enrichment("test-track-1")
                .expect("track_enrichment row remains");
            assert!(enrichment.synced_lyrics.is_none());
            assert!(enrichment.plain_lyrics.is_none());
            assert_eq!(enrichment.lyrics_status, "NONE");
            assert!(
                !db_for_blocking.lyrics_cache_dir.exists(),
                "lyrics cache directory must be removed before clear_lyrics_cache returns"
            );
        })
        .await
        .expect("spawn_blocking join");

        cleanup_test_db(&tmp);
    }

    #[test]
    fn invalidate_stream_clears_raw_yt_hifi_and_jio_keys() {
        let tmp = unique_test_db_path("invalidate_stream_jio");
        let db = CacheDb::open_at(&tmp).expect("open sqlite cache");

        db.put_stream("test-track-1", "https://example.test/raw", "RAW");
        db.put_stream("yt:test-track-1", "https://example.test/yt", "AAC");
        db.put_stream("hifi:test-track-1", "https://example.test/hifi", "FLAC");
        db.put_stream("jio:test-track-1", "https://example.test/jio", "320");
        db.put_stream("jio:test-track-2", "https://example.test/jio2", "320");
        db.put_stream("yt:other-track", "https://example.test/other", "AAC");

        db.invalidate_stream("test-track-1");
        assert!(db.get_stream("test-track-1").is_none());
        assert!(db.get_stream("yt:test-track-1").is_none());
        assert!(db.get_stream("hifi:test-track-1").is_none());
        assert!(db.get_stream("jio:test-track-1").is_none());
        assert!(db.get_stream("jio:test-track-2").is_some());
        assert!(db.get_stream("yt:other-track").is_some());

        // Already jio:-prefixed ID is deleted cleanly without double-prefixing.
        db.invalidate_stream("jio:test-track-2");
        assert!(db.get_stream("jio:test-track-2").is_none());
        assert!(db.get_stream("yt:other-track").is_some());

        cleanup_test_db(&tmp);
    }

    #[test]
    fn clear_cached_records_if_disabled_skips_when_re_enabled() {
        let tmp = unique_test_db_path("clear_when_re_enabled");
        let db = CacheDb::open_at(&tmp).expect("open sqlite cache");
        db.put_stream("test-track-1", "https://example.test/raw", "RAW");

        // Re-enabled flag protects existing records from a delayed background wipe.
        CacheDb::clear_cached_records_if_disabled(&db.conn, &db.enabled);
        assert!(db.get_stream("test-track-1").is_some());

        db.set_enabled(false);
        assert!(db.get_stream("test-track-1").is_none());
        db.set_enabled(true);
        assert!(db.get_stream("test-track-1").is_none());

        cleanup_test_db(&tmp);
    }

    #[test]
    fn prune_helpers_evict_oldest_entries_and_preserve_lyrics_offsets() {
        let tmp = unique_test_db_path("prune_bounded_tables");
        let db = CacheDb::open_at(&tmp).expect("open sqlite cache");

        db.set_lyric_offset_ms("offset-track-1", 250);
        db.put_library("lib-old", &[]);
        {
            let conn = db.lock_conn();
            conn.execute(
                "UPDATE library_cache SET updated_at = 10 WHERE library_key = 'lib-old'",
                [],
            )
            .expect("backdate lib-old");
        }
        db.put_library("lib-new", &[]);
        {
            let conn = db.lock_conn();
            conn.execute(
                "UPDATE library_cache SET updated_at = 20 WHERE library_key = 'lib-new'",
                [],
            )
            .expect("update lib-new");
            prune_library_cache_to(&conn, 1);
        }
        assert!(db.get_library("lib-old").is_none());
        assert!(db.get_library("lib-new").is_some());

        db.set_track_cover("enr-cover-only", "https://example.test/c.jpg", "deezer");
        db.set_track_lyrics("enr-old-lyrics", Some("[00:01.00]old"), None, "FOUND", 100);
        db.set_track_lyrics("enr-new-lyrics", Some("[00:01.00]new"), None, "FOUND", 200);
        {
            let conn = db.lock_conn();
            prune_track_enrichment_to(&conn, 1);
        }
        assert!(db.get_track_enrichment("enr-cover-only").is_none());
        assert!(db.get_track_enrichment("enr-old-lyrics").is_none());
        assert!(db.get_track_enrichment("enr-new-lyrics").is_some());

        let old_analysis = crate::automix::TrackAnalysis {
            track_id: "an-old".to_string(),
            analysis_version: crate::automix::AUTOMIX_ANALYSIS_VERSION,
            duration_secs: 180.0,
            bpm: Some(120.0),
            beats: vec![1.0],
            downbeats: vec![1.0],
            vocal_activity: vec![0.1],
            intro_end_secs: None,
            outro_start_secs: None,
            loudness_rms_db: -10.0,
            camelot_key: None,
            model_version: None,
            analyzed_at: 100,
        };
        let mut new_analysis = old_analysis.clone();
        new_analysis.track_id = "an-new".to_string();
        new_analysis.analyzed_at = 200;
        db.set_track_analysis(&old_analysis);
        db.set_track_analysis(&new_analysis);
        {
            let conn = db.lock_conn();
            prune_track_analysis_to(&conn, 1);
        }
        assert!(db.get_track_analysis("an-old").is_none());
        assert!(db.get_track_analysis("an-new").is_some());
        assert_eq!(db.get_lyric_offset_ms("offset-track-1"), 250);

        cleanup_test_db(&tmp);
    }

    #[test]
    fn v4_to_v5_migration_clears_legacy_covers_once_and_skips_v5_reopen() {
        let tmp = unique_test_db_path("migrate_v4_v5_once");
        {
            let conn = Connection::open(&tmp).expect("create raw v4 sqlite");
            conn.execute_batch(
                "CREATE TABLE stream_cache (cache_key TEXT PRIMARY KEY, url TEXT NOT NULL, badge TEXT NOT NULL, expires_at INTEGER NOT NULL);
                 CREATE TABLE playlist_cache (playlist_key TEXT PRIMARY KEY, name TEXT NOT NULL, tracks_json TEXT NOT NULL, updated_at INTEGER NOT NULL);
                 CREATE TABLE library_cache (library_key TEXT PRIMARY KEY, playlists_json TEXT NOT NULL, updated_at INTEGER NOT NULL);
                 CREATE TABLE track_enrichment (track_id TEXT PRIMARY KEY, cover_url TEXT, cover_source TEXT NOT NULL DEFAULT 'none', synced_lyrics TEXT, plain_lyrics TEXT, lyrics_status TEXT NOT NULL DEFAULT 'NONE', average_bitrate INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL DEFAULT 0);
                 CREATE TABLE lyrics_offsets (track_id TEXT PRIMARY KEY, offset_ms INTEGER NOT NULL, updated_at INTEGER NOT NULL);
                 CREATE TABLE track_analysis (track_id TEXT PRIMARY KEY, analysis_version INTEGER NOT NULL, duration_secs REAL NOT NULL, bpm REAL, beats_json TEXT NOT NULL, downbeats_json TEXT NOT NULL, vocal_activity_json TEXT NOT NULL, intro_end_secs REAL, outro_start_secs REAL, loudness_rms_db REAL NOT NULL, analyzed_at INTEGER NOT NULL);
                 PRAGMA user_version = 4;",
            )
            .expect("init v4 schema");
            conn.execute(
                "INSERT INTO track_enrichment (track_id, cover_url, cover_source, updated_at) VALUES (?1, ?2, ?3, ?4)",
                params!["test-track-1", "https://c.saavncdn.com/legacy.jpg", "deezer", 1_700_000_000],
            )
            .expect("insert legacy cover");
        }

        // First open upgrades v4 -> v5 and executes one-time legacy cleanup.
        {
            let db = CacheDb::open_at(&tmp).expect("upgrade v4 -> v5");
            let enr = db
                .get_track_enrichment("test-track-1")
                .expect("row retained");
            assert!(enr.cover_url.is_none());
            assert_eq!(enr.cover_source, "none");
        }

        // Insert a probe row with v5 already set and reopen: the v5 startup path must skip the legacy scan.
        {
            let conn = Connection::open(&tmp).expect("reopen raw v5 sqlite");
            conn.execute(
                "INSERT INTO track_enrichment (track_id, cover_url, cover_source, updated_at) VALUES (?1, ?2, ?3, ?4)",
                params!["probe-track-v5", "https://example.test/saavncdn-probe.jpg", "deezer", 1_700_000_000],
            )
            .expect("insert v5 probe row");
        }
        {
            let db = CacheDb::open_at(&tmp).expect("reopen v5");
            let probe = db
                .get_track_enrichment("probe-track-v5")
                .expect("probe row untouched");
            assert_eq!(
                probe.cover_url.as_deref(),
                Some("https://example.test/saavncdn-probe.jpg")
            );
        }

        cleanup_test_db(&tmp);
    }

    #[test]
    fn v7_to_v8_migration_drops_legacy_tables_and_roundtrips_clap_and_graph_cache() {
        let tmp = unique_test_db_path("migrate_v7_v8");
        {
            let conn = Connection::open(&tmp).expect("create raw v7 sqlite");
            conn.execute_batch(
                "CREATE TABLE stream_cache (cache_key TEXT PRIMARY KEY, url TEXT NOT NULL, badge TEXT NOT NULL, expires_at INTEGER NOT NULL);
                 CREATE TABLE playlist_cache (playlist_key TEXT PRIMARY KEY, name TEXT NOT NULL, tracks_json TEXT NOT NULL, updated_at INTEGER NOT NULL);
                 CREATE TABLE library_cache (library_key TEXT PRIMARY KEY, playlists_json TEXT NOT NULL, updated_at INTEGER NOT NULL);
                 CREATE TABLE track_enrichment (track_id TEXT PRIMARY KEY, cover_url TEXT, cover_source TEXT NOT NULL DEFAULT 'none', synced_lyrics TEXT, plain_lyrics TEXT, lyrics_status TEXT NOT NULL DEFAULT 'NONE', average_bitrate INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL DEFAULT 0);
                 CREATE TABLE lyrics_offsets (track_id TEXT PRIMARY KEY, offset_ms INTEGER NOT NULL, updated_at INTEGER NOT NULL);
                 CREATE TABLE track_analysis (track_id TEXT PRIMARY KEY, analysis_version INTEGER NOT NULL, duration_secs REAL NOT NULL, bpm REAL, beats_json TEXT NOT NULL, downbeats_json TEXT NOT NULL, vocal_activity_json TEXT NOT NULL, intro_end_secs REAL, outro_start_secs REAL, loudness_rms_db REAL NOT NULL, camelot_key TEXT, model_version INTEGER, canonical_key TEXT NOT NULL DEFAULT '', analyzed_at INTEGER NOT NULL);
                 CREATE TABLE motif_analysis (track_id TEXT PRIMARY KEY, model_version INTEGER NOT NULL, embedding_json TEXT NOT NULL, mood_scores_json TEXT NOT NULL, genre_scores_json TEXT NOT NULL, canonical_key TEXT NOT NULL DEFAULT '', analyzed_at INTEGER NOT NULL);
                 CREATE TABLE verse_lyric_alignment (track_id TEXT NOT NULL, lyrics_hash TEXT NOT NULL, model_version INTEGER NOT NULL, lines_json TEXT NOT NULL, aligned_at INTEGER NOT NULL, PRIMARY KEY (track_id, lyrics_hash, model_version));
                 PRAGMA user_version = 7;",
            )
            .expect("init v7 schema");
            conn.execute(
                "INSERT INTO track_analysis (track_id, analysis_version, duration_secs, bpm, beats_json, downbeats_json, vocal_activity_json, loudness_rms_db, analyzed_at)
                 VALUES ('legacy-1', 1, 180.0, 120.0, '[1.0]', '[1.0]', '[0.2]', -10.0, 1700000000)",
                [],
            )
            .expect("insert v7 analysis row");
        }

        let db = CacheDb::open_at(&tmp).expect("upgrade v7 -> v8");
        let existing = db
            .get_track_analysis("legacy-1")
            .expect("legacy row preserved");
        assert_eq!(existing.bpm, Some(120.0));

        // Legacy tables must have been dropped on upgrade.
        {
            let conn = db.lock_conn();
            let dropped_count: i64 = conn
                .query_row(
                    "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name IN ('motif_analysis', 'verse_lyric_alignment')",
                    [],
                    |r| r.get(0),
                )
                .expect("check sqlite_master");
            assert_eq!(dropped_count, 0);
        }

        // Round-trip clap_embeddings.
        let fp16_bytes = crate::discovery::profile::encode_embedding_fp16(&[0.5f32, -0.25, 0.75]);
        let anchors_json = r#"[["ambient",0.91],["calm",0.72]]"#;
        db.upsert_clap_embedding("t-clap-1", "song|artist", 101, &fp16_bytes, anchors_json)
            .expect("upsert clap");
        let got = db
            .get_clap_embedding("t-clap-1")
            .expect("get clap ok")
            .expect("clap row");
        assert_eq!(got.canonical_key, "song|artist");
        assert_eq!(got.model_version, 101);
        assert_eq!(got.embedding_fp16, fp16_bytes);
        assert_eq!(got.anchor_scores.len(), 2);
        assert_eq!(got.anchor_scores[0].0, "ambient");
        assert!(db
            .get_clap_embedding_by_canonical("song|artist")
            .unwrap()
            .is_some());
        assert_eq!(db.count_clap_embeddings().unwrap(), 1);
        assert_eq!(db.list_clap_embeddings(10).unwrap().len(), 1);

        db.upsert_clap_embedding("t-clap-2", "song2|artist", 101, &fp16_bytes, "[]")
            .expect("upsert clap 2");
        let pruned = db.prune_clap_embeddings_to(1).expect("prune clap");
        assert_eq!(pruned, 1);
        assert_eq!(db.count_clap_embeddings().unwrap(), 1);

        // Round-trip external_graph_cache with expiry & prune.
        db.put_external_graph_cache("mb:artist:test", "musicbrainz", r#"{"id":"abc"}"#, 1000, 60)
            .expect("put graph cache");
        assert_eq!(
            db.get_external_graph_cache("mb:artist:test", 1059).unwrap(),
            Some(r#"{"id":"abc"}"#.to_string())
        );
        assert_eq!(
            db.get_external_graph_cache("mb:artist:test", 1060).unwrap(),
            None
        );
        assert_eq!(db.prune_external_graph_cache(1060).unwrap(), 1);

        // Round-trip motion_cache positive, negative, and clear.
        let media = crate::motion::MotionMedia {
            url: "https://example.test/motion.m3u8".to_owned(),
            fallback_url: Some("https://example.test/fallback.mp4".to_owned()),
            portrait_url: None,
            kind: crate::motion::MotionMediaKind::Hls,
            source: crate::motion::MotionMediaSource::AppleMusic,
        };
        db.set_motion_cache("motion-key-1", Some(&media), 3600);
        assert_eq!(db.get_motion_cache("motion-key-1"), Some(Some(media)));
        db.set_motion_cache("motion-key-miss", None, 600);
        assert_eq!(db.get_motion_cache("motion-key-miss"), Some(None));
        db.clear_motion_cache();
        assert_eq!(db.get_motion_cache("motion-key-1"), None);
        assert_eq!(db.get_motion_cache("motion-key-miss"), None);

        cleanup_test_db(&tmp);
    }
}
