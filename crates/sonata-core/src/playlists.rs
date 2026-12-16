//! Portable local personal playlists persisted atomically on disk without YouTube Music writes.
//!
//! 1. **Models (`PersonalPlaylist`, `ImportedPlaylist`, `is_personal_track_id`)**: Stores arbitrary
//!    local, FLAC, self-hosted server, or streaming tracks in user-curated playlists.
//! 2. **Portable I/O & Deduplication**: Formats and parses M3U8/M3U and JSON playlists bounded to
//!    `MAX_PLAYLIST_IMPORT_BYTES`, and removes duplicate tracks while preserving first-seen order.
//! 3. **Atomic Persistence (`PersonalPlaylistStore`)**: Manages CRUD, import/export, deduplication,
//!    and track reordering with `0o700` private directories, `0o600` temporary sibling files,
//!    `sync_all`, and atomic rename.

use crate::auth::{ensure_private_dir, write_private_file_atomic};
use crate::error::CoreError;
use crate::paths::CorePaths;
use crate::providers::jiosaavn::ID_PREFIX as JIOSAAVN_ID_PREFIX;
use crate::providers::local::{decode_local_track_id, encode_local_track_id, LOCAL_ID_PREFIX};
use crate::providers::servers::{
    JELLYFIN_ID_PREFIX, SMB_ID_PREFIX, SUBSONIC_ID_PREFIX, WEBDAV_ID_PREFIX,
};
use crate::providers::{Playlist, ProviderSource, Track};
use serde::{Deserialize, Serialize};
use std::collections::{HashMap, HashSet};
use std::fs::{self, File};
use std::io::Read as _;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock, Weak};
use std::time::{SystemTime, UNIX_EPOCH};

/// Canonical ID prefix assigned to locally stored personal playlists.
pub const PERSONAL_PLAYLIST_ID_PREFIX: &str = "personal:";

/// Maximum size in bytes accepted when importing playlist content from memory or disk (16 MiB).
pub const MAX_PLAYLIST_IMPORT_BYTES: usize = 16 * 1024 * 1024;

const SCHEMA_VERSION: u32 = 1;
const SPOTIFY_ID_PREFIX: &str = "spotify:";
const DEFAULT_IMPORTED_PLAYLIST_NAME: &str = "Imported Playlist";
static PLAYLIST_ID_SEQ: AtomicU64 = AtomicU64::new(1);

/// Returns `true` when `id` belongs to a local file or self-hosted server track (`local:`,
/// `jellyfin:`, `subsonic:`, `smb:`, or `webdav:`).
pub fn is_personal_track_id(id: &str) -> bool {
    let trimmed = id.trim();
    trimmed.starts_with(LOCAL_ID_PREFIX)
        || trimmed.starts_with(JELLYFIN_ID_PREFIX)
        || trimmed.starts_with(SUBSONIC_ID_PREFIX)
        || trimmed.starts_with(SMB_ID_PREFIX)
        || trimmed.starts_with(WEBDAV_ID_PREFIX)
}

/// Normalized playlist metadata and track list returned by [`parse_imported_playlist`].
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ImportedPlaylist {
    pub name: String,
    pub tracks: Vec<Track>,
}

impl PartialEq for ImportedPlaylist {
    fn eq(&self, other: &Self) -> bool {
        self.name == other.name && tracks_equal(&self.tracks, &other.tracks)
    }
}

impl Eq for ImportedPlaylist {}

fn tracks_equal(lhs: &[Track], rhs: &[Track]) -> bool {
    lhs.len() == rhs.len()
        && lhs.iter().zip(rhs.iter()).all(|(a, b)| {
            a.id == b.id
                && a.title == b.title
                && a.artist == b.artist
                && a.album == b.album
                && a.duration_secs == b.duration_secs
                && a.thumbnail_url == b.thumbnail_url
                && a.source == b.source
                && a.audio_badge == b.audio_badge
                && a.set_video_id == b.set_video_id
                && a.liked == b.liked
                && a.album_id == b.album_id
                && a.is_explicit == b.is_explicit
        })
}

/// Versioned JSON envelope emitted by [`export_playlist_json`] and accepted on import.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PlaylistExportEnvelope {
    pub version: u32,
    pub name: String,
    #[serde(default)]
    pub exported_at_epoch_secs: u64,
    pub tracks: Vec<Track>,
}

#[derive(Debug, Clone, Deserialize)]
struct ImportedPlaylistObjectFallback {
    #[serde(default)]
    name: String,
    tracks: Vec<Track>,
}

fn sanitize_m3u_text(value: &str) -> String {
    value
        .replace('\r', "")
        .replace('\n', " ")
        .trim()
        .to_string()
}

fn sanitize_m3u_id(value: &str) -> String {
    value
        .chars()
        .filter(|&c| c != '\r' && c != '\n')
        .collect::<String>()
        .trim()
        .to_string()
}

fn format_m3u_uri_line(clean_id: &str) -> String {
    if clean_id.starts_with(LOCAL_ID_PREFIX) {
        decode_local_track_id(clean_id)
            .map(|p| sanitize_m3u_id(&p.to_string_lossy()))
            .filter(|s| !s.is_empty())
            .unwrap_or_else(|| clean_id.to_string())
    } else if clean_id.starts_with(JELLYFIN_ID_PREFIX)
        || clean_id.starts_with(SUBSONIC_ID_PREFIX)
        || clean_id.starts_with(SMB_ID_PREFIX)
        || clean_id.starts_with(WEBDAV_ID_PREFIX)
        || clean_id.starts_with(SPOTIFY_ID_PREFIX)
        || clean_id.starts_with(JIOSAAVN_ID_PREFIX)
        || clean_id.is_empty()
    {
        clean_id.to_string()
    } else {
        format!("https://music.youtube.com/watch?v={clean_id}")
    }
}

/// Formats `name` and `tracks` into an extended M3U8 playlist document with Sonata metadata tags.
pub fn export_playlist_m3u8(name: &str, tracks: &[Track]) -> String {
    let mut lines = Vec::with_capacity(tracks.len() * 4 + 2);
    lines.push("#EXTM3U".to_string());
    lines.push(format!("#PLAYLIST:{}", sanitize_m3u_text(name)));

    for track in tracks {
        let dur = track
            .duration_secs
            .and_then(|d| i64::try_from(d).ok())
            .unwrap_or(-1);
        let artist = sanitize_m3u_text(&track.artist);
        let title = sanitize_m3u_text(&track.title);
        lines.push(format!("#EXTINF:{dur},{artist} - {title}"));

        let clean_id = sanitize_m3u_id(&track.id);
        lines.push(format!("#EXT-SONATA-ID:{clean_id}"));

        let album = sanitize_m3u_text(&track.album);
        if !album.is_empty() {
            lines.push(format!("#EXT-SONATA-ALBUM:{album}"));
        }

        lines.push(format_m3u_uri_line(&clean_id));
    }

    let mut out = lines.join("\n");
    out.push('\n');
    out
}

/// Serializes `name` and `tracks` into Sonata's versioned JSON playlist export envelope.
pub fn export_playlist_json(name: &str, tracks: &[Track]) -> Result<String, CoreError> {
    let envelope = PlaylistExportEnvelope {
        version: SCHEMA_VERSION,
        name: name.trim().to_string(),
        exported_at_epoch_secs: now_epoch_secs(),
        tracks: tracks.to_vec(),
    };
    serde_json::to_string_pretty(&envelope).map_err(|err| {
        CoreError::internal(format!("failed to serialize playlist export JSON: {err}"))
    })
}

fn resolve_imported_playlist_name(parsed_name: &str, fallback_name: &str) -> String {
    let primary = parsed_name.trim();
    if !primary.is_empty() {
        return primary.to_string();
    }
    let fallback = fallback_name.trim();
    if !fallback.is_empty() {
        return fallback.to_string();
    }
    DEFAULT_IMPORTED_PLAYLIST_NAME.to_string()
}

fn extract_ytm_video_id_from_url(uri: &str) -> Option<String> {
    let lower = uri.to_ascii_lowercase();
    let after_scheme_offset = if lower.starts_with("https://") {
        "https://".len()
    } else if lower.starts_with("http://") {
        "http://".len()
    } else {
        return None;
    };
    let after_scheme = &uri[after_scheme_offset..];
    let (host_port, rest) = match after_scheme.find('/') {
        Some(idx) => (&after_scheme[..idx], &after_scheme[idx + 1..]),
        None => (after_scheme, ""),
    };
    let host = host_port
        .split(':')
        .next()
        .unwrap_or("")
        .to_ascii_lowercase();

    if host == "youtu.be" {
        let path_part = rest
            .split(['?', '#'])
            .next()
            .unwrap_or("")
            .trim_matches('/');
        let segment = path_part.split('/').next().unwrap_or("").trim();
        if !segment.is_empty() {
            return Some(segment.to_string());
        }
        return None;
    }

    if host == "youtube.com" || host.ends_with(".youtube.com") {
        let (_, query_and_frag) = rest.split_once('?')?;
        let query = query_and_frag.split('#').next().unwrap_or("");
        for param in query.split('&') {
            if let Some(raw_v) = param.strip_prefix("v=") {
                let decoded = urlencoding::decode(raw_v)
                    .map(|s| s.into_owned())
                    .unwrap_or_else(|_| raw_v.to_string());
                let clean = decoded.trim();
                if !clean.is_empty() {
                    return Some(clean.to_string());
                }
            }
        }
    }

    None
}

fn parse_m3u_uri_to_track_id(uri: &str) -> String {
    if let Some(ytm_id) = extract_ytm_video_id_from_url(uri) {
        return ytm_id;
    }
    if uri.starts_with(LOCAL_ID_PREFIX)
        || uri.starts_with(JELLYFIN_ID_PREFIX)
        || uri.starts_with(SUBSONIC_ID_PREFIX)
        || uri.starts_with(SMB_ID_PREFIX)
        || uri.starts_with(WEBDAV_ID_PREFIX)
        || uri.starts_with(SPOTIFY_ID_PREFIX)
        || uri.starts_with(JIOSAAVN_ID_PREFIX)
    {
        return uri.to_string();
    }
    if let Some(raw_file_path) = uri.strip_prefix("file://") {
        let trimmed_host = raw_file_path
            .strip_prefix("localhost/")
            .map(|rest| format!("/{rest}"))
            .unwrap_or_else(|| raw_file_path.to_string());
        let decoded = urlencoding::decode(&trimmed_host)
            .map(|s| s.into_owned())
            .unwrap_or(trimmed_host);
        return encode_local_track_id(Path::new(&decoded));
    }
    let lower = uri.to_ascii_lowercase();
    if lower.starts_with("http://") || lower.starts_with("https://") {
        return uri.to_string();
    }
    encode_local_track_id(Path::new(uri))
}

fn parse_extinf_line(rest: &str) -> (Option<u64>, String, String) {
    let (dur_part, display_part) = match rest.split_once(',') {
        Some((d, t)) => (d.trim(), t.trim()),
        None => (rest.trim(), ""),
    };
    let duration_secs = dur_part
        .parse::<i64>()
        .ok()
        .or_else(|| dur_part.parse::<f64>().ok().map(|f| f.round() as i64))
        .filter(|&d| d >= 0)
        .map(|d| d as u64);

    let (artist, title) = if let Some((a, t)) = display_part.split_once(" - ") {
        (a.trim().to_string(), t.trim().to_string())
    } else {
        (String::new(), display_part.to_string())
    };
    (duration_secs, artist, title)
}

fn parse_imported_json(trimmed: &str, fallback_name: &str) -> Result<ImportedPlaylist, CoreError> {
    let (parsed_name, tracks) = if trimmed.starts_with('[') {
        let tracks: Vec<Track> = serde_json::from_str(trimmed).map_err(|err| {
            CoreError::invalid_response(
                "playlists",
                format!("malformed playlist JSON array: {err}"),
            )
        })?;
        (String::new(), tracks)
    } else if let Ok(env) = serde_json::from_str::<PlaylistExportEnvelope>(trimmed) {
        (env.name, env.tracks)
    } else if let Ok(personal) = serde_json::from_str::<PersonalPlaylist>(trimmed) {
        (personal.name, personal.tracks)
    } else {
        let obj: ImportedPlaylistObjectFallback = serde_json::from_str(trimmed).map_err(|err| {
            CoreError::invalid_response("playlists", format!("malformed playlist JSON: {err}"))
        })?;
        (obj.name, obj.tracks)
    };

    if tracks.is_empty() {
        return Err(CoreError::invalid_response(
            "playlists",
            "imported playlist contains no tracks",
        ));
    }

    Ok(ImportedPlaylist {
        name: resolve_imported_playlist_name(&parsed_name, fallback_name),
        tracks,
    })
}

fn parse_imported_m3u8(raw: &str, fallback_name: &str) -> Result<ImportedPlaylist, CoreError> {
    let mut playlist_name: Option<String> = None;
    let mut pending_duration: Option<u64> = None;
    let mut pending_artist: Option<String> = None;
    let mut pending_title: Option<String> = None;
    let mut pending_sonata_id: Option<String> = None;
    let mut pending_album: Option<String> = None;
    let mut tracks = Vec::new();

    for line in raw.lines() {
        let trimmed = line.trim();
        if trimmed.is_empty() {
            continue;
        }
        if let Some(name_val) = trimmed.strip_prefix("#PLAYLIST:") {
            let clean = name_val.trim();
            if !clean.is_empty() {
                playlist_name = Some(clean.to_string());
            }
            continue;
        }
        if let Some(extinf_val) = trimmed.strip_prefix("#EXTINF:") {
            let (dur, artist, title) = parse_extinf_line(extinf_val);
            pending_duration = dur;
            pending_artist = Some(artist);
            pending_title = Some(title);
            continue;
        }
        if let Some(id_val) = trimmed.strip_prefix("#EXT-SONATA-ID:") {
            let clean = id_val.trim();
            if !clean.is_empty() {
                pending_sonata_id = Some(clean.to_string());
            }
            continue;
        }
        if let Some(album_val) = trimmed.strip_prefix("#EXT-SONATA-ALBUM:") {
            let clean = album_val.trim();
            if !clean.is_empty() {
                pending_album = Some(clean.to_string());
            }
            continue;
        }
        if trimmed.starts_with('#') {
            continue;
        }

        let id = pending_sonata_id
            .take()
            .unwrap_or_else(|| parse_m3u_uri_to_track_id(trimmed));
        let duration_secs = pending_duration.take();
        let artist = pending_artist.take().unwrap_or_default();
        let album = pending_album.take().unwrap_or_default();
        let raw_title = pending_title.take().unwrap_or_default();
        let title = if !raw_title.is_empty() {
            raw_title
        } else if id.starts_with(LOCAL_ID_PREFIX) {
            decode_local_track_id(&id)
                .and_then(|p| {
                    p.file_stem()
                        .and_then(|s| s.to_str())
                        .map(|s| s.to_string())
                })
                .filter(|s| !s.is_empty())
                .unwrap_or_else(|| id.clone())
        } else {
            id.clone()
        };

        let source = if id.starts_with(SPOTIFY_ID_PREFIX) {
            ProviderSource::Spotify
        } else {
            ProviderSource::YouTubeMusic
        };

        tracks.push(Track {
            id,
            title,
            artist,
            album,
            duration_secs,
            thumbnail_url: None,
            source,
            audio_badge: None,
            set_video_id: None,
            liked: false,
            album_id: None,
            is_explicit: false,
        });
    }

    if tracks.is_empty() {
        return Err(CoreError::invalid_response(
            "playlists",
            "imported playlist contains no tracks",
        ));
    }

    Ok(ImportedPlaylist {
        name: resolve_imported_playlist_name(playlist_name.as_deref().unwrap_or(""), fallback_name),
        tracks,
    })
}

/// Auto-detects JSON (`PlaylistExportEnvelope`, `PersonalPlaylist`, or `Vec<Track>`) vs M3U8
/// and parses playlist metadata and tracks up to [`MAX_PLAYLIST_IMPORT_BYTES`].
pub fn parse_imported_playlist(
    raw: &str,
    fallback_name: &str,
) -> Result<ImportedPlaylist, CoreError> {
    if raw.len() > MAX_PLAYLIST_IMPORT_BYTES {
        return Err(CoreError::invalid_response(
            "playlists",
            format!("imported playlist exceeds maximum size of {MAX_PLAYLIST_IMPORT_BYTES} bytes"),
        ));
    }
    let trimmed = raw.trim_start_matches('\u{FEFF}').trim();
    if trimmed.is_empty() {
        return Err(CoreError::invalid_response(
            "playlists",
            "imported playlist content cannot be empty",
        ));
    }

    if trimmed.starts_with('{') || trimmed.starts_with('[') {
        parse_imported_json(trimmed, fallback_name)
    } else {
        parse_imported_m3u8(trimmed, fallback_name)
    }
}

fn normalize_track_id_for_dedup(id: &str) -> String {
    let trimmed = id.trim();
    if trimmed.starts_with(LOCAL_ID_PREFIX) {
        decode_local_track_id(trimmed)
            .map(|p| format!("{LOCAL_ID_PREFIX}{}", p.to_string_lossy().to_lowercase()))
            .unwrap_or_else(|| trimmed.to_lowercase())
    } else {
        trimmed.to_string()
    }
}

fn collapse_whitespace_lowercase(value: &str) -> String {
    value
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ")
        .to_lowercase()
}

pub(crate) fn normalize_title_for_dedup(title: &str) -> String {
    const SUFFIXES: [&str; 10] = [
        "(official audio)",
        "(official video)",
        "(lyric video)",
        "(official lyric video)",
        "(official music video)",
        "[official audio]",
        "[official video]",
        "[lyric video]",
        "[official lyric video]",
        "[official music video]",
    ];

    let mut current = collapse_whitespace_lowercase(title);
    loop {
        let mut stripped = false;
        for suffix in SUFFIXES {
            if let Some(prefix) = current.strip_suffix(suffix) {
                current = prefix.trim().to_string();
                stripped = true;
                break;
            }
        }
        if !stripped {
            break;
        }
    }
    current
}

/// Removes duplicate tracks while preserving first-seen order.
///
/// Deduplicates by normalized track ID (case-insensitive for `local:` paths, trimmed otherwise)
/// and by normalized `(title, artist)` fingerprint when both fields are non-empty.
pub fn deduplicate_tracks(tracks: &[Track]) -> (Vec<Track>, usize) {
    let mut seen_ids = HashSet::with_capacity(tracks.len());
    let mut seen_fingerprints = HashSet::with_capacity(tracks.len());
    let mut deduped = Vec::with_capacity(tracks.len());
    let mut removed_count = 0usize;

    for track in tracks {
        let norm_id = normalize_track_id_for_dedup(&track.id);
        let norm_title = normalize_title_for_dedup(&track.title);
        let norm_artist = collapse_whitespace_lowercase(&track.artist);
        let fingerprint = if !norm_title.is_empty() && !norm_artist.is_empty() {
            Some((norm_title, norm_artist))
        } else {
            None
        };

        let is_dup_id = !norm_id.is_empty() && seen_ids.contains(&norm_id);
        let is_dup_fp = fingerprint
            .as_ref()
            .is_some_and(|fp| seen_fingerprints.contains(fp));

        if is_dup_id || is_dup_fp {
            removed_count += 1;
            continue;
        }

        if !norm_id.is_empty() {
            seen_ids.insert(norm_id);
        }
        if let Some(fp) = fingerprint {
            seen_fingerprints.insert(fp);
        }
        deduped.push(track.clone());
    }

    (deduped, removed_count)
}

fn sanitize_export_filename_stem(name: &str) -> String {
    let mut out = String::with_capacity(name.len().min(96));
    let mut prev_underscore = false;
    for ch in name.trim().chars() {
        if out.len() >= 96 {
            break;
        }
        let allowed = ch.is_alphanumeric() || matches!(ch, ' ' | '-' | '_');
        if allowed {
            out.push(ch);
            prev_underscore = false;
        } else if !prev_underscore {
            out.push('_');
            prev_underscore = true;
        }
    }
    let cleaned = out.trim_matches([' ', '.', '_']);
    if cleaned.is_empty() {
        "playlist".to_string()
    } else {
        cleaned.to_string()
    }
}

/// Locally persisted user playlist capable of holding local, server, and streaming tracks.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PersonalPlaylist {
    pub id: String,
    pub name: String,
    #[serde(default)]
    pub tracks: Vec<Track>,
    #[serde(default)]
    pub created_at_epoch_secs: u64,
    #[serde(default)]
    pub updated_at_epoch_secs: u64,
}

impl PartialEq for PersonalPlaylist {
    fn eq(&self, other: &Self) -> bool {
        self.id == other.id
            && self.name == other.name
            && self.created_at_epoch_secs == other.created_at_epoch_secs
            && self.updated_at_epoch_secs == other.updated_at_epoch_secs
            && self.tracks.len() == other.tracks.len()
            && self
                .tracks
                .iter()
                .zip(other.tracks.iter())
                .all(|(a, b)| a.id == b.id && a.title == b.title && a.artist == b.artist)
    }
}

impl Eq for PersonalPlaylist {}

impl PersonalPlaylist {
    /// Converts this personal playlist into Sonata's shared [`Playlist`] summary model.
    pub fn to_playlist(&self) -> Playlist {
        Playlist {
            id: self.id.clone(),
            name: self.name.clone(),
            source: ProviderSource::YouTubeMusic,
            track_count: Some(self.tracks.len()),
            thumbnail_url: self.tracks.iter().find_map(|t| t.thumbnail_url.clone()),
            is_owned: true,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
struct PersistedPersonalPlaylists {
    #[serde(default = "default_schema_version")]
    version: u32,
    #[serde(default)]
    playlists: Vec<PersonalPlaylist>,
}

fn default_schema_version() -> u32 {
    SCHEMA_VERSION
}

fn now_epoch_secs() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

fn generate_playlist_id() -> String {
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or(0);
    let seq = PLAYLIST_ID_SEQ.fetch_add(1, Ordering::Relaxed);
    format!("{PERSONAL_PLAYLIST_ID_PREFIX}{nanos:x}_{seq}")
}

static PLAYLIST_PATH_LOCKS: OnceLock<Mutex<HashMap<PathBuf, Weak<Mutex<()>>>>> = OnceLock::new();

fn shared_lock_for_path(path: &Path) -> Arc<Mutex<()>> {
    let table = PLAYLIST_PATH_LOCKS.get_or_init(|| Mutex::new(HashMap::new()));
    let mut guard = table.lock().unwrap_or_else(|p| p.into_inner());
    let key = path.to_path_buf();
    if let Some(existing) = guard.get(&key).and_then(Weak::upgrade) {
        return existing;
    }
    guard.retain(|_, weak| weak.strong_count() > 0);
    let lock = Arc::new(Mutex::new(()));
    guard.insert(key, Arc::downgrade(&lock));
    lock
}

/// Thread-safe, atomically persisted store for [`PersonalPlaylist`] records.
#[derive(Debug, Clone)]
pub struct PersonalPlaylistStore {
    path: PathBuf,
    lock: Arc<Mutex<()>>,
}

impl PersonalPlaylistStore {
    /// Opens a personal playlist store backed by `paths.personal_playlists_path()`.
    pub fn new(paths: &CorePaths) -> Self {
        Self::from_path(paths.personal_playlists_path())
    }

    /// Opens a personal playlist store backed by an explicit file path.
    pub fn from_path(path: impl Into<PathBuf>) -> Self {
        let path = path.into();
        let lock = shared_lock_for_path(&path);
        Self { path, lock }
    }

    /// Returns the backing JSON file path.
    pub fn path(&self) -> &Path {
        &self.path
    }

    /// Lists all saved personal playlists in creation/stored order.
    pub fn list(&self) -> Result<Vec<PersonalPlaylist>, CoreError> {
        let _guard = self
            .lock
            .lock()
            .map_err(|_| CoreError::internal("personal playlists store lock poisoned"))?;
        self.read_all_unlocked()
    }

    /// Looks up one personal playlist by its ID.
    pub fn get(&self, playlist_id: &str) -> Result<Option<PersonalPlaylist>, CoreError> {
        let _guard = self
            .lock
            .lock()
            .map_err(|_| CoreError::internal("personal playlists store lock poisoned"))?;
        let items = self.read_all_unlocked()?;
        Ok(items.into_iter().find(|p| p.id == playlist_id))
    }

    /// Creates a new empty personal playlist and persists it atomically.
    pub fn create(&self, name: &str) -> Result<PersonalPlaylist, CoreError> {
        self.create_inner(name, Vec::new())
    }

    /// Creates a new personal playlist pre-populated with `tracks` in order via a single atomic write.
    pub fn create_with_tracks(
        &self,
        name: &str,
        tracks: &[Track],
    ) -> Result<PersonalPlaylist, CoreError> {
        if tracks.is_empty() {
            return Err(CoreError::invalid_response(
                "playlists",
                "personal playlist tracks cannot be empty",
            ));
        }
        self.create_inner(name, tracks.to_vec())
    }

    fn create_inner(&self, name: &str, tracks: Vec<Track>) -> Result<PersonalPlaylist, CoreError> {
        let clean = name.trim();
        if clean.is_empty() {
            return Err(CoreError::invalid_response(
                "playlists",
                "personal playlist name cannot be empty",
            ));
        }

        let _guard = self
            .lock
            .lock()
            .map_err(|_| CoreError::internal("personal playlists store lock poisoned"))?;
        let mut items = self.read_all_unlocked()?;
        let now = now_epoch_secs();
        let created = PersonalPlaylist {
            id: generate_playlist_id(),
            name: clean.to_string(),
            tracks,
            created_at_epoch_secs: now,
            updated_at_epoch_secs: now,
        };
        items.push(created.clone());
        self.write_all_unlocked(&items)?;
        Ok(created)
    }

    /// Renames an existing personal playlist and persists the change atomically.
    pub fn rename(&self, playlist_id: &str, new_name: &str) -> Result<PersonalPlaylist, CoreError> {
        let clean = new_name.trim();
        if clean.is_empty() {
            return Err(CoreError::invalid_response(
                "playlists",
                "personal playlist name cannot be empty",
            ));
        }

        let _guard = self
            .lock
            .lock()
            .map_err(|_| CoreError::internal("personal playlists store lock poisoned"))?;
        let mut items = self.read_all_unlocked()?;
        let Some(target) = items.iter_mut().find(|p| p.id == playlist_id) else {
            return Err(CoreError::not_found(format!(
                "personal playlist `{playlist_id}` not found"
            )));
        };
        target.name = clean.to_string();
        target.updated_at_epoch_secs = now_epoch_secs();
        let updated = target.clone();
        self.write_all_unlocked(&items)?;
        Ok(updated)
    }

    /// Deletes a personal playlist by ID, returning `true` when an entry was removed.
    pub fn delete(&self, playlist_id: &str) -> Result<bool, CoreError> {
        let _guard = self
            .lock
            .lock()
            .map_err(|_| CoreError::internal("personal playlists store lock poisoned"))?;
        let mut items = self.read_all_unlocked()?;
        let before = items.len();
        items.retain(|p| p.id != playlist_id);
        let removed = items.len() != before;
        if removed {
            self.write_all_unlocked(&items)?;
        }
        Ok(removed)
    }

    /// Appends `track` (local, server, or streaming) to `playlist_id` if not already present.
    pub fn add_track(
        &self,
        playlist_id: &str,
        track: Track,
    ) -> Result<PersonalPlaylist, CoreError> {
        let _guard = self
            .lock
            .lock()
            .map_err(|_| CoreError::internal("personal playlists store lock poisoned"))?;
        let mut items = self.read_all_unlocked()?;
        let Some(target) = items.iter_mut().find(|p| p.id == playlist_id) else {
            return Err(CoreError::not_found(format!(
                "personal playlist `{playlist_id}` not found"
            )));
        };
        if !target.tracks.iter().any(|t| t.id == track.id) {
            target.tracks.push(track);
            target.updated_at_epoch_secs = now_epoch_secs();
        }
        let updated = target.clone();
        self.write_all_unlocked(&items)?;
        Ok(updated)
    }

    /// Removes all occurrences of `track_id` from `playlist_id`.
    pub fn remove_track(
        &self,
        playlist_id: &str,
        track_id: &str,
    ) -> Result<PersonalPlaylist, CoreError> {
        let _guard = self
            .lock
            .lock()
            .map_err(|_| CoreError::internal("personal playlists store lock poisoned"))?;
        let mut items = self.read_all_unlocked()?;
        let Some(target) = items.iter_mut().find(|p| p.id == playlist_id) else {
            return Err(CoreError::not_found(format!(
                "personal playlist `{playlist_id}` not found"
            )));
        };
        let before = target.tracks.len();
        target.tracks.retain(|t| t.id != track_id);
        if target.tracks.len() != before {
            target.updated_at_epoch_secs = now_epoch_secs();
        }
        let updated = target.clone();
        self.write_all_unlocked(&items)?;
        Ok(updated)
    }

    /// Moves a track from `from_index` to `to_index` within `playlist_id`.
    pub fn reorder_track(
        &self,
        playlist_id: &str,
        from_index: usize,
        to_index: usize,
    ) -> Result<PersonalPlaylist, CoreError> {
        let _guard = self
            .lock
            .lock()
            .map_err(|_| CoreError::internal("personal playlists store lock poisoned"))?;
        let mut items = self.read_all_unlocked()?;
        let Some(target) = items.iter_mut().find(|p| p.id == playlist_id) else {
            return Err(CoreError::not_found(format!(
                "personal playlist `{playlist_id}` not found"
            )));
        };
        let len = target.tracks.len();
        if from_index >= len || to_index >= len {
            return Err(CoreError::invalid_response(
                "playlists",
                format!(
                    "reorder indices ({from_index} -> {to_index}) out of bounds for {len} tracks"
                ),
            ));
        }
        if from_index != to_index {
            let item = target.tracks.remove(from_index);
            target.tracks.insert(to_index, item);
            target.updated_at_epoch_secs = now_epoch_secs();
            let updated = target.clone();
            self.write_all_unlocked(&items)?;
            return Ok(updated);
        }
        Ok(target.clone())
    }

    /// Removes duplicate tracks from `playlist_id` atomically while preserving first-seen order.
    pub fn deduplicate(&self, playlist_id: &str) -> Result<(PersonalPlaylist, usize), CoreError> {
        let _guard = self
            .lock
            .lock()
            .map_err(|_| CoreError::internal("personal playlists store lock poisoned"))?;
        let mut items = self.read_all_unlocked()?;
        let Some(target) = items.iter_mut().find(|p| p.id == playlist_id) else {
            return Err(CoreError::not_found(format!(
                "personal playlist `{playlist_id}` not found"
            )));
        };
        let (deduped, removed) = deduplicate_tracks(&target.tracks);
        if removed == 0 {
            return Ok((target.clone(), 0));
        }
        target.tracks = deduped;
        target.updated_at_epoch_secs = now_epoch_secs();
        let updated = target.clone();
        self.write_all_unlocked(&items)?;
        Ok((updated, removed))
    }

    /// Parses M3U8 or JSON playlist content and persists a new personal playlist via [`Self::create_with_tracks`].
    pub fn import_content(
        &self,
        raw: &str,
        fallback_name: &str,
    ) -> Result<PersonalPlaylist, CoreError> {
        let imported = parse_imported_playlist(raw, fallback_name)?;
        self.create_with_tracks(&imported.name, &imported.tracks)
    }

    /// Exports `name` and `tracks` in `"m3u8"` or `"json"` format inside `dir` with `0o700`/`0o600` permissions.
    pub fn export_to_file(
        &self,
        name: &str,
        tracks: &[Track],
        format: &str,
        dir: &Path,
    ) -> Result<PathBuf, CoreError> {
        let fmt_lower = format.trim().to_ascii_lowercase();
        let (ext, payload) = match fmt_lower.as_str() {
            "m3u8" | "m3u" => (fmt_lower.as_str(), export_playlist_m3u8(name, tracks)),
            "json" => ("json", export_playlist_json(name, tracks)?),
            other => {
                return Err(CoreError::invalid_response(
                    "playlists",
                    format!("unsupported playlist export format `{other}`"),
                ));
            }
        };

        ensure_private_dir(dir)
            .map_err(|err| CoreError::io(format!("failed to create {}: {err}", dir.display())))?;

        let stem = sanitize_export_filename_stem(name);
        let out_path = dir.join(format!("{stem}.{ext}"));
        write_private_file_atomic(&out_path, payload.as_bytes()).map_err(|err| {
            CoreError::io(format!(
                "failed to export playlist to {}: {err}",
                out_path.display()
            ))
        })?;

        Ok(out_path)
    }

    /// Reads a playlist file bounded to [`MAX_PLAYLIST_IMPORT_BYTES`] and imports it as a personal playlist.
    pub fn import_from_file(&self, path: &Path) -> Result<PersonalPlaylist, CoreError> {
        let meta = fs::metadata(path).map_err(|err| {
            CoreError::io(format!(
                "failed to inspect playlist file {}: {err}",
                path.display()
            ))
        })?;
        if meta.len() > MAX_PLAYLIST_IMPORT_BYTES as u64 {
            return Err(CoreError::invalid_response(
                "playlists",
                format!("playlist file exceeds maximum size of {MAX_PLAYLIST_IMPORT_BYTES} bytes"),
            ));
        }

        let file = File::open(path).map_err(|err| {
            CoreError::io(format!(
                "failed to open playlist file {}: {err}",
                path.display()
            ))
        })?;
        let cap = (meta.len() as usize).min(MAX_PLAYLIST_IMPORT_BYTES);
        let mut bytes = Vec::with_capacity(cap);
        file.take((MAX_PLAYLIST_IMPORT_BYTES as u64) + 1)
            .read_to_end(&mut bytes)
            .map_err(|err| {
                CoreError::io(format!(
                    "failed to read playlist file {}: {err}",
                    path.display()
                ))
            })?;
        if bytes.len() > MAX_PLAYLIST_IMPORT_BYTES {
            return Err(CoreError::invalid_response(
                "playlists",
                format!("playlist file exceeds maximum size of {MAX_PLAYLIST_IMPORT_BYTES} bytes"),
            ));
        }

        let raw = String::from_utf8(bytes).map_err(|err| {
            CoreError::invalid_response(
                "playlists",
                format!("playlist file is not valid UTF-8: {err}"),
            )
        })?;
        let fallback_name = path
            .file_stem()
            .and_then(|s| s.to_str())
            .unwrap_or(DEFAULT_IMPORTED_PLAYLIST_NAME);
        self.import_content(&raw, fallback_name)
    }

    fn read_all_unlocked(&self) -> Result<Vec<PersonalPlaylist>, CoreError> {
        if !self.path.exists() {
            return Ok(Vec::new());
        }
        let raw = fs::read_to_string(&self.path).map_err(|err| {
            CoreError::io(format!(
                "failed to read personal playlists {}: {err}",
                self.path.display()
            ))
        })?;
        if raw.trim().is_empty() {
            return Ok(Vec::new());
        }
        let parsed: PersistedPersonalPlaylists = serde_json::from_str(&raw).map_err(|err| {
            CoreError::invalid_response(
                "playlists",
                format!("malformed personal playlists JSON: {err}"),
            )
        })?;
        Ok(parsed.playlists)
    }

    fn write_all_unlocked(&self, playlists: &[PersonalPlaylist]) -> Result<(), CoreError> {
        let parent = self.path.parent().ok_or_else(|| {
            CoreError::io(format!(
                "personal playlists path {} has no parent directory",
                self.path.display()
            ))
        })?;
        ensure_private_dir(parent).map_err(|err| {
            CoreError::io(format!("failed to create {}: {err}", parent.display()))
        })?;

        let payload = PersistedPersonalPlaylists {
            version: SCHEMA_VERSION,
            playlists: playlists.to_vec(),
        };
        let mut json = serde_json::to_string_pretty(&payload).map_err(|err| {
            CoreError::internal(format!("failed to serialize personal playlists: {err}"))
        })?;
        json.push('\n');

        write_private_file_atomic(&self.path, json.as_bytes()).map_err(|err| {
            CoreError::io(format!(
                "failed to persist personal playlists {}: {err}",
                self.path.display()
            ))
        })?;
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn unique_temp_root(label: &str) -> PathBuf {
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0);
        let dir = std::env::temp_dir().join(format!(
            "sonata_playlists_{label}_{}_{}",
            std::process::id(),
            nanos
        ));
        let _ = fs::remove_dir_all(&dir);
        dir
    }

    fn sample_track(id: &str, title: &str) -> Track {
        Track {
            id: id.to_string(),
            title: title.to_string(),
            artist: "Artist".to_string(),
            album: "Album".to_string(),
            duration_secs: Some(210),
            thumbnail_url: None,
            source: ProviderSource::YouTubeMusic,
            audio_badge: Some("FLAC · 880 kbps".to_string()),
            set_video_id: None,
            liked: false,
            album_id: None,
            is_explicit: false,
        }
    }

    #[test]
    fn detects_personal_track_id_prefixes() {
        assert!(is_personal_track_id("local:%2Fmusic%2Fsong.flac"));
        assert!(is_personal_track_id("jellyfin:srv1:item42"));
        assert!(is_personal_track_id("subsonic:srv2:tr-1"));
        assert!(is_personal_track_id("smb:nas:Album/01.flac"));
        assert!(is_personal_track_id("webdav:cloud:/Music/01.opus"));
        assert!(!is_personal_track_id("dQw4w9WgXcQ"));
        assert!(!is_personal_track_id("jiosaavn:abc123"));
        assert!(!is_personal_track_id("spotify:track:123"));
    }

    #[test]
    fn personal_playlist_crud_reorder_and_private_permissions() {
        let root = unique_temp_root("crud");
        let paths = CorePaths::for_app_roots(root.join("cfg"), root.join("cache"));
        let store = PersonalPlaylistStore::new(&paths);

        assert!(store.list().expect("empty list").is_empty());

        let p1 = store.create("FLAC Favorites").expect("create p1");
        assert!(p1.id.starts_with(PERSONAL_PLAYLIST_ID_PREFIX));
        assert_eq!(p1.name, "FLAC Favorites");

        let renamed = store.rename(&p1.id, "Lossless Gems").expect("rename");
        assert_eq!(renamed.name, "Lossless Gems");

        let t_local = sample_track("local:%2Ftmp%2F01.flac", "One");
        let t_smb = sample_track("smb:nas:02.flac", "Two");
        let t_ytm = sample_track("dQw4w9WgXcQ", "Three");

        store.add_track(&p1.id, t_local.clone()).expect("add local");
        store.add_track(&p1.id, t_smb.clone()).expect("add smb");
        store.add_track(&p1.id, t_ytm.clone()).expect("add ytm");
        // Duplicate track id is ignored cleanly.
        let after_dup = store.add_track(&p1.id, t_smb.clone()).expect("add dup");
        assert_eq!(after_dup.tracks.len(), 3);

        let reordered = store.reorder_track(&p1.id, 2, 0).expect("reorder");
        assert_eq!(
            reordered
                .tracks
                .iter()
                .map(|t| t.id.as_str())
                .collect::<Vec<_>>(),
            vec!["dQw4w9WgXcQ", "local:%2Ftmp%2F01.flac", "smb:nas:02.flac"]
        );

        assert!(store.reorder_track(&p1.id, 3, 0).is_err());
        assert!(store.reorder_track(&p1.id, 0, 3).is_err());
        assert!(store.reorder_track("missing-playlist", 0, 1).is_err());
        let noop = store
            .reorder_track(&p1.id, 1, 1)
            .expect("same-index reorder");
        assert_eq!(noop.tracks.len(), 3);
        assert_eq!(noop.tracks[0].id, "dQw4w9WgXcQ");

        let after_remove = store
            .remove_track(&p1.id, "local:%2Ftmp%2F01.flac")
            .expect("remove track");
        assert_eq!(after_remove.tracks.len(), 2);

        let summary = after_remove.to_playlist();
        assert!(summary.is_owned);
        assert_eq!(summary.track_count, Some(2));
        assert_eq!(summary.name, "Lossless Gems");

        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt as _;
            let dir_mode = fs::metadata(&paths.config_dir)
                .expect("dir meta")
                .permissions()
                .mode()
                & 0o777;
            let file_mode = fs::metadata(paths.personal_playlists_path())
                .expect("file meta")
                .permissions()
                .mode()
                & 0o777;
            assert_eq!(dir_mode, 0o700);
            assert_eq!(file_mode, 0o600);
        }

        assert!(store.delete(&p1.id).expect("delete"));
        assert!(!store.delete(&p1.id).expect("delete missing"));
        assert!(store.list().expect("list after delete").is_empty());

        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn create_with_tracks_validates_inputs_and_preserves_order_atomically() {
        let root = unique_temp_root("create_with_tracks");
        let paths = CorePaths::for_app_roots(root.join("cfg"), root.join("cache"));
        let store = PersonalPlaylistStore::new(&paths);

        let t1 = sample_track("test-track-1", "First");
        let t2 = sample_track("local:%2Fmusic%2Fsecond.flac", "Second");
        let t3 = sample_track("test-track-3", "Third");

        assert!(store
            .create_with_tracks("   ", std::slice::from_ref(&t1))
            .is_err());
        assert!(store.create_with_tracks("Queue Mix", &[]).is_err());
        assert!(store.list().expect("list remains empty").is_empty());

        let created = store
            .create_with_tracks("  Night Queue  ", &[t1.clone(), t2.clone(), t3.clone()])
            .expect("create_with_tracks succeeds");
        assert!(created.id.starts_with(PERSONAL_PLAYLIST_ID_PREFIX));
        assert_eq!(created.name, "Night Queue");
        assert_eq!(
            created
                .tracks
                .iter()
                .map(|t| t.id.as_str())
                .collect::<Vec<_>>(),
            vec![
                "test-track-1",
                "local:%2Fmusic%2Fsecond.flac",
                "test-track-3"
            ]
        );

        let persisted = store.list().expect("read persisted playlists");
        assert_eq!(persisted.len(), 1);
        assert_eq!(persisted[0], created);

        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn export_m3u8_formats_uris_albums_and_strips_crlf() {
        let mut t_ytm = sample_track("test-ytm-1", "Track\r\nOne");
        t_ytm.artist = "Test\nArtist".to_string();
        t_ytm.album = "Album\r\nName".to_string();

        let mut t_local = sample_track("local:%2Fmusic%2F01.flac", "Local Song");
        t_local.album = String::new();
        t_local.duration_secs = None;

        let t_jf = sample_track("jellyfin:srv1:item7", "Server Track");
        let mut t_sp = sample_track("spotify:track:test99", "Spotify Track");
        t_sp.source = ProviderSource::Spotify;

        let m3u8 = export_playlist_m3u8("Mix\r\nName", &[t_ytm, t_local, t_jf, t_sp]);
        assert!(m3u8.starts_with("#EXTM3U\n#PLAYLIST:Mix Name\n"));
        assert!(m3u8.contains("#EXTINF:210,Test Artist - Track One\n"));
        assert!(m3u8.contains("#EXT-SONATA-ID:test-ytm-1\n"));
        assert!(m3u8.contains("#EXT-SONATA-ALBUM:Album Name\n"));
        assert!(m3u8.contains("https://music.youtube.com/watch?v=test-ytm-1\n"));
        assert!(m3u8.contains("#EXTINF:-1,Artist - Local Song\n"));
        assert!(m3u8.contains("/music/01.flac\n"));
        assert!(m3u8.contains("jellyfin:srv1:item7\n"));
        assert!(m3u8.contains("spotify:track:test99\n"));
        assert!(!m3u8.contains('\r'));
        // Empty album does not emit #EXT-SONATA-ALBUM.
        assert_eq!(m3u8.matches("#EXT-SONATA-ALBUM:").count(), 3);
    }

    #[test]
    fn parse_imported_playlist_handles_m3u8_variants_and_json_formats() {
        // M3U8 round-trip
        let t1 = sample_track("test-track-1", "First Song");
        let t2 = sample_track("local:%2Faudio%2Fsecond.flac", "Second Song");
        let m3u8 = export_playlist_m3u8("Roundtrip Mix", &[t1.clone(), t2.clone()]);
        let parsed_m3u8 = parse_imported_playlist(&m3u8, "Fallback").expect("parse exported m3u8");
        assert_eq!(parsed_m3u8.name, "Roundtrip Mix");
        assert_eq!(parsed_m3u8.tracks.len(), 2);
        assert_eq!(parsed_m3u8.tracks[0].id, "test-track-1");
        assert_eq!(parsed_m3u8.tracks[0].album, "Album");
        assert_eq!(parsed_m3u8.tracks[1].id, "local:%2Faudio%2Fsecond.flac");

        // External M3U8 without #EXT-SONATA-ID tags
        let external_m3u8 = "\u{FEFF}#EXTM3U\r\n\
            #EXTINF:185,Test Artist A - First External\r\n\
            https://music.youtube.com/watch?v=yt-abc-123&list=PLtest\r\n\
            #EXTINF:200,Test Artist B - Short Link\r\n\
            https://youtu.be/yt-short-9?si=xyz\r\n\
            #EXTINF:-1,Test Artist C - File URI\r\n\
            file:///music/My%20Song.flac\r\n\
            /music/raw_path.opus\r\n\
            webdav:srv:/Audio/track.m4a\r\n";
        let ext_parsed =
            parse_imported_playlist(external_m3u8, "External Fallback").expect("parse external");
        assert_eq!(ext_parsed.name, "External Fallback");
        assert_eq!(ext_parsed.tracks.len(), 5);
        assert_eq!(ext_parsed.tracks[0].id, "yt-abc-123");
        assert_eq!(ext_parsed.tracks[0].artist, "Test Artist A");
        assert_eq!(ext_parsed.tracks[0].title, "First External");
        assert_eq!(ext_parsed.tracks[1].id, "yt-short-9");
        assert_eq!(ext_parsed.tracks[2].id, "local:%2Fmusic%2FMy%20Song.flac");
        assert_eq!(ext_parsed.tracks[3].id, "local:%2Fmusic%2Fraw_path.opus");
        assert_eq!(ext_parsed.tracks[3].title, "raw_path");
        assert_eq!(ext_parsed.tracks[4].id, "webdav:srv:/Audio/track.m4a");

        // JSON: PlaylistExportEnvelope
        let json_env = export_playlist_json("JSON Mix", &[t1.clone(), t2.clone()]).expect("json");
        let parsed_env = parse_imported_playlist(&json_env, "Fallback").expect("parse json env");
        assert_eq!(parsed_env.name, "JSON Mix");
        assert_eq!(parsed_env.tracks.len(), 2);

        // JSON: PersonalPlaylist
        let personal = PersonalPlaylist {
            id: "personal:1".to_string(),
            name: "Personal Export".to_string(),
            tracks: vec![t1.clone()],
            created_at_epoch_secs: 100,
            updated_at_epoch_secs: 200,
        };
        let personal_json = serde_json::to_string(&personal).expect("serialize personal");
        let parsed_personal =
            parse_imported_playlist(&personal_json, "Fallback").expect("parse personal");
        assert_eq!(parsed_personal.name, "Personal Export");
        assert_eq!(parsed_personal.tracks.len(), 1);

        // JSON: Vec<Track>
        let vec_json = serde_json::to_string(&vec![t1, t2]).expect("serialize vec");
        let parsed_vec = parse_imported_playlist(&vec_json, "Array Fallback").expect("parse vec");
        assert_eq!(parsed_vec.name, "Array Fallback");
        assert_eq!(parsed_vec.tracks.len(), 2);

        // Error cases
        assert!(parse_imported_playlist("   \n ", "Empty").is_err());
        assert!(parse_imported_playlist("#EXTM3U\n#PLAYLIST:Empty\n", "Empty").is_err());
        assert!(parse_imported_playlist("[]", "Empty Array").is_err());
        assert!(parse_imported_playlist("{broken", "Broken").is_err());

        let oversized = "a".repeat(MAX_PLAYLIST_IMPORT_BYTES + 1);
        assert!(parse_imported_playlist(&oversized, "Too Big").is_err());
    }

    #[test]
    fn deduplicate_tracks_preserves_order_and_normalizes_ids_and_fingerprints() {
        let mut tracks = Vec::new();
        let mut t1 = sample_track("test-id-1", "Night   Drive (Official Audio)");
        t1.artist = "Test  Artist".to_string();
        tracks.push(t1);

        // Same normalized (title, artist) despite different ID and suffix
        let mut t2 = sample_track("test-id-2", "night drive (Official Video)");
        t2.artist = "test artist".to_string();
        tracks.push(t2);

        // Same normalized (title, artist) with Lyric Video suffix
        let mut t3 = sample_track("test-id-3", "Night Drive (Lyric Video)");
        t3.artist = "TEST ARTIST".to_string();
        tracks.push(t3);

        // Local track followed by case-variant local path duplicate
        let mut t4 = sample_track("local:%2FMusic%2FSong.flac", "Unique One");
        t4.artist = "Artist One".to_string();
        tracks.push(t4);

        let mut t5 = sample_track("local:%2fmusic%2fsong.flac", "Different Title");
        t5.artist = "Different Artist".to_string();
        tracks.push(t5);

        // Non-local trimmed ID duplicate
        let mut t6 = sample_track("  test-id-1  ", "Completely Different");
        t6.artist = "Other".to_string();
        tracks.push(t6);

        // Empty artist must NOT deduplicate by (title, artist) when IDs differ
        let mut t7 = sample_track("test-empty-artist-1", "Instrumental");
        t7.artist = String::new();
        tracks.push(t7);

        let mut t8 = sample_track("test-empty-artist-2", "Instrumental");
        t8.artist = String::new();
        tracks.push(t8);

        let (deduped, removed) = deduplicate_tracks(&tracks);
        assert_eq!(removed, 4);
        assert_eq!(
            deduped.iter().map(|t| t.id.as_str()).collect::<Vec<_>>(),
            vec![
                "test-id-1",
                "local:%2FMusic%2FSong.flac",
                "test-empty-artist-1",
                "test-empty-artist-2",
            ]
        );
    }

    #[test]
    fn store_import_export_file_and_deduplicate_work_end_to_end() {
        let root = unique_temp_root("store_io");
        let paths = CorePaths::for_app_roots(root.join("cfg"), root.join("cache"));
        let store = PersonalPlaylistStore::new(&paths);

        let mut t1 = sample_track("test-track-1", "Signal Path (Official Audio)");
        t1.artist = "Test Artist".to_string();
        let mut t2 = sample_track("test-track-2", "Signal Path");
        t2.artist = "test artist".to_string();
        let mut t3 = sample_track("local:%2Fmusic%2Fsong.flac", "Lossless");
        t3.artist = "Studio".to_string();

        let created = store
            .create_with_tracks(
                "../../Unsafe: Playlist?",
                &[t1.clone(), t2.clone(), t3.clone()],
            )
            .expect("create playlist");
        let (deduped, removed) = store.deduplicate(&created.id).expect("deduplicate");
        assert_eq!(removed, 1);
        assert_eq!(deduped.tracks.len(), 2);

        let (deduped_again, removed_again) = store.deduplicate(&created.id).expect("deduplicate 2");
        assert_eq!(removed_again, 0);
        assert_eq!(deduped_again.tracks.len(), 2);

        let export_dir = root.join("exports");
        let m3u8_path = store
            .export_to_file(&deduped.name, &deduped.tracks, "m3u8", &export_dir)
            .expect("export m3u8");
        assert_eq!(m3u8_path.parent(), Some(export_dir.as_path()));
        assert_eq!(m3u8_path.extension().and_then(|e| e.to_str()), Some("m3u8"));
        let file_name = m3u8_path.file_name().and_then(|n| n.to_str()).unwrap();
        assert!(!file_name.contains(".."));
        assert!(!file_name.contains(':'));

        let json_path = store
            .export_to_file(&deduped.name, &deduped.tracks, "json", &export_dir)
            .expect("export json");
        assert_eq!(json_path.extension().and_then(|e| e.to_str()), Some("json"));

        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt as _;
            let dir_mode = fs::metadata(&export_dir).unwrap().permissions().mode() & 0o777;
            let file_mode = fs::metadata(&m3u8_path).unwrap().permissions().mode() & 0o777;
            assert_eq!(dir_mode, 0o700);
            assert_eq!(file_mode, 0o600);
        }

        let imported_from_m3u8 = store
            .import_from_file(&m3u8_path)
            .expect("import m3u8 file");
        assert_eq!(imported_from_m3u8.tracks.len(), 2);

        let imported_from_json = store
            .import_from_file(&json_path)
            .expect("import json file");
        assert_eq!(imported_from_json.tracks.len(), 2);

        // Oversized file is rejected before reading into memory
        let huge_path = root.join("huge.m3u8");
        {
            let file = File::create(&huge_path).expect("create sparse huge file");
            file.set_len((MAX_PLAYLIST_IMPORT_BYTES as u64) + 1)
                .expect("set len");
        }
        assert!(store.import_from_file(&huge_path).is_err());

        let jio_track = Track {
            id: "jiosaavn:test_song_1".to_string(),
            title: "Jio Song".to_string(),
            artist: "Test Artist".to_string(),
            album: String::new(),
            album_id: None,
            duration_secs: Some(180),
            thumbnail_url: None,
            source: ProviderSource::YouTubeMusic,
            audio_badge: None,
            set_video_id: None,
            liked: false,
            is_explicit: false,
        };
        let exported = export_playlist_m3u8("Jio Mix", &[jio_track]);
        assert!(exported.contains("\njiosaavn:test_song_1\n"));
        assert!(!exported.contains("watch?v=jiosaavn:"));

        let store_a = PersonalPlaylistStore::new(&paths);
        let store_b = PersonalPlaylistStore::new(&paths);
        assert!(Arc::ptr_eq(&store_a.lock, &store_b.lock));

        let _ = fs::remove_dir_all(&root);
    }
}
