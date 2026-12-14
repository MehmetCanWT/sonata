//! On-disk audio stream caching, validation, and in-memory stream cache helpers.
//!
//! 1. **Instance-Scoped Paths**: Reads and writes versioned audio cache entries strictly under
//!    the resolver's injected `CorePaths::audio_cache_dir()`.
//! 2. **Non-Blocking Offload**: Offloads synchronous filesystem and SQLite cache operations via
//!    `tokio::task::spawn_blocking` without holding locks across `.await` points.

use super::*;
use crate::cache::prune_media_cache_in;
use crate::paths::CorePaths;
use std::io::Read;
use tokio::io::AsyncWriteExt;

pub(super) const MAX_MEM_CACHE_ENTRIES: usize = 256;
const MEM_CACHE_TTL: Duration = Duration::from_secs(20 * 60);
const MAX_AUDIO_DOWNLOAD_BYTES: usize = 80 * 1024 * 1024;
static PART_FILE_SEQ: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);

struct TempAudioPart {
    path: std::path::PathBuf,
    keep: bool,
}

impl TempAudioPart {
    fn new(path: std::path::PathBuf) -> Self {
        Self { path, keep: false }
    }

    fn keep(&mut self) {
        self.keep = true;
    }
}

impl Drop for TempAudioPart {
    fn drop(&mut self) {
        if !self.keep {
            let path = std::mem::take(&mut self.path);
            if let Ok(handle) = tokio::runtime::Handle::try_current() {
                handle.spawn_blocking(move || {
                    let _ = std::fs::remove_file(&path);
                });
            } else {
                let _ = std::fs::remove_file(&path);
            }
        }
    }
}

pub(super) fn sanitize_track_id(id: &str) -> String {
    let cleaned: String = id
        .chars()
        .map(|character| {
            if character.is_ascii_alphanumeric() || character == '-' || character == '_' {
                character
            } else {
                '_'
            }
        })
        .collect();
    if cleaned.is_empty() {
        "track".to_string()
    } else {
        cleaned
    }
}

pub(super) fn audio_file_paths(
    paths: &CorePaths,
    track_id: &str,
) -> (std::path::PathBuf, std::path::PathBuf) {
    let safe_id = sanitize_track_id(track_id);
    let directory = paths.audio_cache_dir();
    // Versioned paths prevent previously sourced upgrades from being reused as YTM audio.
    (
        directory.join(format!("{safe_id}.v3.audio")),
        directory.join(format!("{safe_id}.v3.badge")),
    )
}

fn looks_like_audio(bytes: &[u8]) -> bool {
    bytes.starts_with(b"fLaC")
        || bytes.starts_with(b"OggS")
        || bytes.starts_with(b"ID3")
        || bytes.starts_with(&[0x1a, 0x45, 0xdf, 0xa3])
        || (bytes.len() >= 8 && &bytes[4..8] == b"ftyp")
        || (bytes.len() >= 2 && bytes[0] == 0xff && bytes[1] & 0xe0 == 0xe0)
        || (bytes.len() >= 12 && bytes.starts_with(b"RIFF") && &bytes[8..12] == b"WAVE")
}

pub(super) fn cached_audio_stream(paths: &CorePaths, track_id: &str) -> Option<ResolvedStream> {
    let (audio_path, badge_path) = audio_file_paths(paths, track_id);
    let metadata = std::fs::metadata(&audio_path).ok()?;
    if metadata.len() < 8192 {
        return None;
    }
    let mut header = [0; 12];
    let header_len = std::fs::File::open(&audio_path)
        .ok()?
        .read(&mut header)
        .ok()?;
    if !looks_like_audio(&header[..header_len]) {
        tracing::warn!("[sonata:resolver] cache=discarded invalid-audio track_id={track_id}");
        let _ = std::fs::remove_file(&audio_path);
        let _ = std::fs::remove_file(&badge_path);
        return None;
    }
    let badge = std::fs::read_to_string(&badge_path)
        .ok()
        .map(|value| value.trim().trim_end_matches(" · Cached").to_string())
        .filter(|value| !value.is_empty())
        .unwrap_or_else(|| "YTM".to_string());
    // Filesystems commonly mount with noatime. The badge is a small sidecar
    // whose modification time is the explicit LRU access marker.
    let _ = crate::auth::write_private_file_atomic(&badge_path, badge.as_bytes());
    Some(ResolvedStream {
        url: audio_path.to_string_lossy().into_owned(),
        badge,
        headers: Vec::new(),
    })
}

pub(super) async fn cached_audio_stream_async(
    paths: &CorePaths,
    track_id: &str,
) -> Option<ResolvedStream> {
    let paths = paths.clone();
    let track_id = track_id.to_string();
    tokio::task::spawn_blocking(move || cached_audio_stream(&paths, &track_id))
        .await
        .ok()
        .flatten()
}

pub(super) fn insert_bounded_cache(
    cache: &mut HashMap<String, (Instant, ResolvedStream)>,
    key: String,
    stream: ResolvedStream,
) {
    cache.retain(|_, (inserted_at, _)| inserted_at.elapsed() < MEM_CACHE_TTL);
    if cache.len() >= MAX_MEM_CACHE_ENTRIES {
        if let Some(oldest_key) = cache
            .iter()
            .min_by_key(|(_, (inserted_at, _))| *inserted_at)
            .map(|(key, _)| key.clone())
        {
            cache.remove(&oldest_key);
        }
    }
    cache.insert(key, (Instant::now(), stream));
}

impl StreamResolver {
    pub async fn invalidate_stream(&self, track_id: &str) {
        {
            let mut cache = self.cache.lock().await;
            cache.remove(track_id);
            cache.remove(&format!("yt:{track_id}"));
            for tier in ["lossless", "high", "medium", "low"] {
                cache.remove(&format!("yt:{tier}:{track_id}"));
            }
            cache.remove(&format!("hifi:{track_id}"));
            if !track_id.starts_with("jio:") {
                cache.remove(&format!("jio:{track_id}"));
            }
        }
        if let Some(database) = self.cache_db.clone() {
            let track_id = track_id.to_string();
            let _ =
                tokio::task::spawn_blocking(move || database.invalidate_stream(&track_id)).await;
        }
        let (audio_path, badge_path) = audio_file_paths(&self.paths, track_id);
        let _ = tokio::fs::remove_file(audio_path).await;
        let _ = tokio::fs::remove_file(badge_path).await;
    }

    pub(super) async fn get_cached_fresh(&self, key: &str) -> Option<ResolvedStream> {
        let mem_candidate = {
            let cache = self.cache.lock().await;
            cache.get(key).and_then(|(inserted_at, stream)| {
                (inserted_at.elapsed() < MEM_CACHE_TTL
                    && !stream.url.to_ascii_lowercase().contains("googlevideo.com"))
                .then(|| stream.clone())
            })
        };
        if let Some(stream) = mem_candidate {
            if crate::cache::is_stream_url_fresh_async(&stream.url).await {
                tracing::debug!(
                    "[sonata:resolver] cache-hit=memory key={key} source={}",
                    if stream.url.starts_with("http") {
                        "remote"
                    } else {
                        "local"
                    }
                );
                return Some(stream);
            }
        }
        if let Some(database) = self.cache_db.clone() {
            let key_owned = key.to_string();
            let disk_entry = tokio::task::spawn_blocking(move || database.get_stream(&key_owned))
                .await
                .ok()
                .flatten();
            if let Some((url, badge)) = disk_entry {
                if !url.to_ascii_lowercase().contains("googlevideo.com")
                    && crate::cache::is_stream_url_fresh_async(&url).await
                {
                    let stream = ResolvedStream {
                        url,
                        badge,
                        headers: Vec::new(),
                    };
                    let mut cache = self.cache.lock().await;
                    insert_bounded_cache(&mut cache, key.to_string(), stream.clone());
                    tracing::debug!(
                        "[sonata:resolver] cache-hit=disk key={key} source={}",
                        if stream.url.starts_with("http") {
                            "remote"
                        } else {
                            "local"
                        }
                    );
                    return Some(stream);
                }
            }
        }
        None
    }

    pub(super) async fn put_cached(&self, key: String, stream: ResolvedStream) {
        if stream.url.to_ascii_lowercase().contains("googlevideo.com") {
            tracing::debug!(
                "[sonata:resolver] cache=excluded volatile-source key={key} source=googlevideo"
            );
            return;
        }
        if let Some(database) = self.cache_db.clone() {
            let db_key = key.clone();
            let db_url = stream.url.clone();
            let db_badge = stream.badge.clone();
            let _ = tokio::task::spawn_blocking(move || {
                database.put_stream(&db_key, &db_url, &db_badge);
            })
            .await;
        }
        let mut cache = self.cache.lock().await;
        insert_bounded_cache(&mut cache, key, stream);
    }

    pub(super) async fn cache_average_bitrate(&self, track_id: &str, badge: &str) {
        if let (Some(database), Some(kbps)) = (self.cache_db.clone(), extract_badge_kbps(badge)) {
            let track_id = track_id.to_string();
            let _ = tokio::task::spawn_blocking(move || {
                database.set_average_bitrate(&track_id, kbps);
            })
            .await;
        }
    }

    pub(super) async fn download_to_audio_cache(
        &self,
        track_id: &str,
        stream: &ResolvedStream,
    ) -> Option<ResolvedStream> {
        let limit = self.profile().cache_limit_bytes;
        if limit == 0 || is_bounded_fast_start_url(&stream.url) {
            return None;
        }
        let mut request = self.http.get(&stream.url);
        for (name, value) in &stream.headers {
            request = request.header(name, value);
        }
        let mut response = request.timeout(Duration::from_secs(20)).send().await.ok()?;
        if !response.status().is_success() {
            return None;
        }
        let is_text = response
            .headers()
            .get(reqwest::header::CONTENT_TYPE)
            .and_then(|value| value.to_str().ok())
            .is_some_and(|content_type| content_type.to_ascii_lowercase().starts_with("text/"));
        if is_text
            || response
                .content_length()
                .is_some_and(|length| length > MAX_AUDIO_DOWNLOAD_BYTES as u64)
        {
            return None;
        }
        let (audio_path, badge_path) = audio_file_paths(&self.paths, track_id);
        let clean_badge = stream
            .badge
            .strip_suffix(" · Cached")
            .unwrap_or(&stream.badge)
            .trim()
            .to_string();
        let unique = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|duration| duration.as_nanos())
            .unwrap_or(0);
        let process_id = std::process::id();
        let seq = PART_FILE_SEQ.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        let part_path = audio_path.with_extension(format!("{process_id}.{unique}.{seq}.part"));
        let mut temporary = TempAudioPart::new(part_path.clone());
        let audio_cache_dir = self.paths.audio_cache_dir();
        tokio::task::spawn_blocking(move || crate::auth::ensure_private_dir(&audio_cache_dir))
            .await
            .ok()?
            .ok()?;
        let mut opts = tokio::fs::OpenOptions::new();
        opts.write(true).create_new(true);
        #[cfg(unix)]
        opts.mode(0o600);
        let mut file = opts.open(&part_path).await.ok()?;
        let mut bytes_written = 0_usize;
        let mut header = [0_u8; 12];
        let mut header_len = 0_usize;

        tracing::info!(
            event = "next_precache_downloading",
            track_id,
            quality = %clean_badge,
            "downloading audio cache entry"
        );
        loop {
            let next_chunk =
                match tokio::time::timeout(Duration::from_secs(20), response.chunk()).await {
                    Ok(Ok(chunk)) => chunk,
                    _ => {
                        tracing::warn!(
                            event = "next_precache_failed",
                            track_id,
                            reason = "download-timeout-or-error",
                            "audio cache download failed"
                        );
                        return None;
                    }
                };
            let Some(chunk) = next_chunk else { break };
            if bytes_written.saturating_add(chunk.len()) > MAX_AUDIO_DOWNLOAD_BYTES {
                tracing::warn!(
                    event = "next_precache_failed",
                    track_id,
                    reason = "download-too-large",
                    "audio cache download exceeded limit"
                );
                return None;
            }
            let available_header = header.len().saturating_sub(header_len).min(chunk.len());
            header[header_len..header_len + available_header]
                .copy_from_slice(&chunk[..available_header]);
            header_len += available_header;
            if file.write_all(&chunk).await.is_err() {
                tracing::warn!(
                    event = "next_precache_failed",
                    track_id,
                    reason = "cache-write-failed",
                    "audio cache write failed"
                );
                return None;
            }
            bytes_written += chunk.len();
        }
        if file.flush().await.is_err()
            || bytes_written < 8192
            || !looks_like_audio(&header[..header_len])
        {
            tracing::warn!(
                event = "next_precache_failed",
                track_id,
                reason = "invalid-audio",
                "downloaded cache entry is not audio"
            );
            return None;
        }
        drop(file);
        let badge_path_owned = badge_path.clone();
        let badge_bytes = clean_badge.as_bytes().to_vec();
        let badge_written = tokio::task::spawn_blocking(move || {
            crate::auth::write_private_file(&badge_path_owned, &badge_bytes)
        })
        .await;
        if tokio::fs::rename(&part_path, &audio_path).await.is_err()
            || !matches!(badge_written, Ok(Ok(())))
        {
            let _ = tokio::fs::remove_file(&audio_path).await;
            let _ = tokio::fs::remove_file(&badge_path).await;
            tracing::warn!(
                event = "next_precache_failed",
                track_id,
                reason = "cache-commit-failed",
                "audio cache commit failed"
            );
            return None;
        }
        temporary.keep();
        let paths_for_prune = self.paths.clone();
        let _ = tokio::task::spawn_blocking(move || prune_media_cache_in(&paths_for_prune, limit))
            .await;
        tracing::info!(
            event = "next_precache_ready",
            track_id,
            quality = %clean_badge,
            bytes = bytes_written,
            "audio cache entry ready"
        );
        cached_audio_stream_async(&self.paths, track_id).await
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::auth::ExtractedCookies;
    use crate::cache::CacheDb;
    use crate::providers::profile::{
        FastStartMode, ResolverProfile, StreamFallbackMode, UpgradeDelivery,
    };
    use crate::providers::ytmusic::YtMusicClient;

    #[tokio::test]
    async fn invalidate_stream_evicts_jio_and_raw_keys_from_memory_and_sqlite() {
        let nanos = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0);
        let root = std::env::temp_dir().join(format!(
            "sonata_hifi_invalidate_{}_{}",
            std::process::id(),
            nanos
        ));
        let paths = CorePaths::for_app_roots(&root, &root);
        let cache_db = CacheDb::open_at(&root.join("cache.sqlite")).expect("open sqlite cache");
        let http = crate::providers::build_http_client();
        let cookies = ExtractedCookies::default();
        let ytm = YtMusicClient::new(http.clone(), cookies.clone());
        let profile = ResolverProfile {
            fast_start: FastStartMode::BoundedRange,
            upgrade_delivery: UpgradeDelivery::ReturnRemoteStream,
            fallback: StreamFallbackMode::InnerTubeOnly,
            bootstrap_timeout: Duration::from_secs(2),
            jiosaavn_enabled: true,
            cache_limit_bytes: 64 * 1024 * 1024,
        };
        let resolver = StreamResolver::with_profile(
            http,
            ytm,
            cookies,
            Some(cache_db.clone()),
            paths,
            profile,
        );

        let stream = ResolvedStream {
            url: "https://example.test/stream.m4a".to_string(),
            badge: "320k AAC".to_string(),
            headers: Vec::new(),
        };
        resolver
            .put_cached("jio:jiosaavn:test-track-1".to_string(), stream.clone())
            .await;
        resolver
            .put_cached("jiosaavn:test-track-1".to_string(), stream.clone())
            .await;
        resolver
            .put_cached("jio:test-track-2".to_string(), stream.clone())
            .await;
        resolver
            .put_cached("yt:other-track".to_string(), stream)
            .await;

        resolver.invalidate_stream("jiosaavn:test-track-1").await;
        {
            let mem = resolver.cache.lock().await;
            assert!(!mem.contains_key("jio:jiosaavn:test-track-1"));
            assert!(!mem.contains_key("jiosaavn:test-track-1"));
            assert!(mem.contains_key("jio:test-track-2"));
            assert!(mem.contains_key("yt:other-track"));
        }
        assert!(cache_db.get_stream("jio:jiosaavn:test-track-1").is_none());
        assert!(cache_db.get_stream("jiosaavn:test-track-1").is_none());

        resolver.invalidate_stream("jio:test-track-2").await;
        assert!(!resolver.cache.lock().await.contains_key("jio:test-track-2"));
        assert!(cache_db.get_stream("jio:test-track-2").is_none());
        assert!(resolver.cache.lock().await.contains_key("yt:other-track"));

        let _ = std::fs::remove_dir_all(&root);
    }

    #[tokio::test]
    async fn get_cached_fresh_checks_local_existence_async_without_blocking_mutex() {
        let nanos = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0);
        let root = std::env::temp_dir().join(format!(
            "sonata_hifi_local_async_{}_{}",
            std::process::id(),
            nanos
        ));
        std::fs::create_dir_all(&root).unwrap();
        let existing_file = root.join("cached.flac");
        std::fs::write(&existing_file, b"fLaC").unwrap();
        let missing_file = root.join("missing.flac");

        let paths = CorePaths::for_app_roots(&root, &root);
        let http = crate::providers::build_http_client();
        let cookies = ExtractedCookies::default();
        let ytm = YtMusicClient::new(http.clone(), cookies.clone());
        let resolver = StreamResolver::with_profile(
            http,
            ytm,
            cookies,
            None,
            paths,
            ResolverProfile {
                fast_start: FastStartMode::BoundedRange,
                upgrade_delivery: UpgradeDelivery::ReturnRemoteStream,
                fallback: StreamFallbackMode::InnerTubeOnly,
                bootstrap_timeout: Duration::from_secs(2),
                jiosaavn_enabled: true,
                cache_limit_bytes: 64 * 1024 * 1024,
            },
        );

        resolver
            .put_cached(
                "jio:jiosaavn:test-track-1".to_string(),
                ResolvedStream {
                    url: existing_file.to_string_lossy().into_owned(),
                    badge: "320".to_string(),
                    headers: Vec::new(),
                },
            )
            .await;
        resolver
            .put_cached(
                "jio:jiosaavn:missing-track".to_string(),
                ResolvedStream {
                    url: missing_file.to_string_lossy().into_owned(),
                    badge: "320".to_string(),
                    headers: Vec::new(),
                },
            )
            .await;

        assert!(resolver
            .get_cached_fresh("jio:jiosaavn:test-track-1")
            .await
            .is_some());
        assert!(resolver
            .get_cached_fresh("jio:jiosaavn:missing-track")
            .await
            .is_none());

        let _ = std::fs::remove_dir_all(&root);
    }
}
