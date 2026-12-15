//! Shared offline audio download pipeline for Linux Sonata clients (TUI and Desktop).
//!
//! 1. **Track Download (`download_track_into_store`)**: Resolves streams (with optional Hi-Fi
//!    upgrade), fetches redirect-hardened artwork, streams audio into a private `0o600` staging
//!    file with bounded size checks, and adopts it atomically into [`DownloadStore`].
//! 2. **Liked Music Sync (`fetch_liked_tracks_for_sync`, `sync_liked_tracks_into_store`)**:
//!    Reconciles YouTube Music Liked Songs against cached/live playlists and prunes removed
//!    entries when orphaned.
//! 3. **Container & Origin Helpers (`infer_download_container`, `urls_same_origin`)**: Infers
//!    output audio extensions and enforces strict same-origin matching for authenticated artwork.

use super::{DownloadCollectionRef, DownloadStore, DownloadTrackInput, LIKED_MUSIC_COLLECTION_ID};
use crate::catalog::CatalogSession;
use crate::i18n::AppLanguage;
use crate::media;
use crate::process::LinuxStreamResolver;
use anyhow::Result;
use reqwest::header::{HeaderMap, HeaderName, HeaderValue};
use sonata_core::cache::CacheDb;
use sonata_core::providers::hifi::extract_badge_kbps;
use sonata_core::providers::ytmusic::YtMusicClient;
use sonata_core::providers::{ProviderSource, Track};
use std::collections::HashSet;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::OnceLock;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

/// Maximum single audio download payload size (512 MiB).
pub const MAX_DOWNLOAD_AUDIO_BYTES: u64 = 512 * 1024 * 1024;
/// Maximum artwork download payload size (16 MiB).
pub const MAX_DOWNLOAD_ARTWORK_BYTES: usize = 16 * 1024 * 1024;

struct DownloadArtworkClients {
    no_redirect: reqwest::Client,
    safe_https: reqwest::Client,
}

fn shared_artwork_clients() -> Option<&'static DownloadArtworkClients> {
    static CLIENTS: OnceLock<Option<DownloadArtworkClients>> = OnceLock::new();
    CLIENTS
        .get_or_init(|| {
            let no_redirect = reqwest::Client::builder()
                .redirect(reqwest::redirect::Policy::none())
                .timeout(Duration::from_secs(15))
                .build()
                .ok()?;
            let policy = reqwest::redirect::Policy::custom(|attempt| {
                if attempt.previous().len() >= 4
                    || !sonata_core::motion::is_safe_public_https_url(attempt.url().as_str())
                {
                    attempt.stop()
                } else {
                    attempt.follow()
                }
            });
            let safe_https = reqwest::Client::builder()
                .redirect(policy)
                .timeout(Duration::from_secs(15))
                .build()
                .ok()?;
            Some(DownloadArtworkClients {
                no_redirect,
                safe_https,
            })
        })
        .as_ref()
}

/// Shared execution parameters for downloading tracks into [`DownloadStore`].
pub struct DownloadTrackContext<'a> {
    pub store: &'a DownloadStore,
    pub resolver: &'a LinuxStreamResolver,
    pub http: &'a reqwest::Client,
    pub cache_db: Option<&'a CacheDb>,
    pub hifi: bool,
    pub limit_bytes: Option<u64>,
    pub lang: AppLanguage,
}

struct StagingFileGuard(Option<PathBuf>);

impl StagingFileGuard {
    fn path(&self) -> &Path {
        self.0.as_deref().unwrap_or_else(|| Path::new(""))
    }

    fn disarm(&mut self) {
        self.0 = None;
    }
}

impl Drop for StagingFileGuard {
    fn drop(&mut self) {
        if let Some(path) = self.0.take() {
            let _ = std::fs::remove_file(path);
        }
    }
}

/// Returns `true` only when `a` and `b` are valid URLs sharing the same scheme, host, and
/// effective port (case-insensitive). Used to prevent forwarding auth headers to foreign CDNs.
pub fn urls_same_origin(a: &str, b: &str) -> bool {
    let (Ok(ua), Ok(ub)) = (reqwest::Url::parse(a), reqwest::Url::parse(b)) else {
        return false;
    };
    let (Some(ha), Some(hb)) = (ua.host_str(), ub.host_str()) else {
        return false;
    };
    ua.scheme().eq_ignore_ascii_case(ub.scheme())
        && ha.eq_ignore_ascii_case(hb)
        && ua.port_or_known_default().is_some()
        && ua.port_or_known_default() == ub.port_or_known_default()
}

/// Infers the offline audio container extension from HTTP `Content-Type`, URL path extension, or
/// resolved quality badge (defaulting to `"m4a"`).
pub fn infer_download_container(url: &str, content_type: Option<&str>, badge: &str) -> String {
    if let Some(ct) = content_type {
        let lower = ct.to_ascii_lowercase();
        if lower.contains("flac") {
            return "flac".to_string();
        }
        if lower.contains("opus") || lower.contains("ogg") {
            return "opus".to_string();
        }
        if lower.contains("webm") {
            return "webm".to_string();
        }
        if lower.contains("mpeg") || lower.contains("mp3") {
            return "mp3".to_string();
        }
        if lower.contains("mp4") || lower.contains("aac") || lower.contains("m4a") {
            return "m4a".to_string();
        }
        if lower.contains("wav") {
            return "wav".to_string();
        }
    }
    let path_part = url.split('?').next().unwrap_or(url);
    if let Some(ext) = path_part.rsplit('.').next() {
        let lower = ext.to_ascii_lowercase();
        if matches!(
            lower.as_str(),
            "flac" | "opus" | "ogg" | "webm" | "m4a" | "mp4" | "mp3" | "aac" | "wav"
        ) {
            return lower;
        }
    }
    let badge_lower = badge.to_ascii_lowercase();
    if badge_lower.contains("flac") {
        "flac".to_string()
    } else if badge_lower.contains("opus") {
        "opus".to_string()
    } else if badge_lower.contains("mp3") {
        "mp3".to_string()
    } else {
        "m4a".to_string()
    }
}

async fn read_bounded_bytes(mut resp: reqwest::Response, max_bytes: usize) -> Option<Vec<u8>> {
    if resp
        .content_length()
        .is_some_and(|len| len > max_bytes as u64)
    {
        return None;
    }
    let mut out = Vec::new();
    while let Ok(Some(chunk)) = resp.chunk().await {
        if out.len().saturating_add(chunk.len()) > max_bytes {
            return None;
        }
        out.extend_from_slice(&chunk);
    }
    if out.is_empty() {
        None
    } else {
        Some(out)
    }
}

async fn stream_response_to_staging_file(
    mut resp: reqwest::Response,
    staging_dir: &Path,
    max_bytes: u64,
) -> Result<StagingFileGuard> {
    use tokio::io::AsyncWriteExt as _;

    if let Some(len) = resp.content_length() {
        if len > max_bytes {
            anyhow::bail!(
                "download size ({len} bytes) exceeds {} MiB limit",
                max_bytes / (1024 * 1024)
            );
        }
    }

    let dir_owned = staging_dir.to_path_buf();
    tokio::task::spawn_blocking(move || sonata_core::auth::ensure_private_dir(&dir_owned))
        .await
        .map_err(|e| anyhow::anyhow!("staging dir task failed: {e}"))??;

    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or(0);
    static COUNTER: AtomicU64 = AtomicU64::new(0);
    let seq = COUNTER.fetch_add(1, Ordering::Relaxed);
    let tmp_path = staging_dir.join(format!("stream.{}.{nanos}.{seq}.tmp", std::process::id()));
    let guard = StagingFileGuard(Some(tmp_path.clone()));

    let mut opts = tokio::fs::OpenOptions::new();
    opts.write(true).create_new(true);
    #[cfg(unix)]
    opts.mode(0o600);
    let mut file = opts.open(&tmp_path).await?;

    let mut written: u64 = 0;
    while let Some(chunk) = resp.chunk().await? {
        written = written.saturating_add(chunk.len() as u64);
        if written > max_bytes {
            drop(file);
            anyhow::bail!(
                "download exceeded {} MiB safety limit",
                max_bytes / (1024 * 1024)
            );
        }
        file.write_all(&chunk).await?;
    }
    file.flush().await?;
    file.sync_all().await?;
    drop(file);

    if written == 0 {
        anyhow::bail!("downloaded audio payload is empty");
    }
    Ok(guard)
}

async fn fetch_download_artwork(
    art_url: &str,
    stream_url: &str,
    stream_headers: &[(String, String)],
) -> Option<Vec<u8>> {
    let same_origin = urls_same_origin(art_url, stream_url);
    let allowed_external = sonata_core::motion::is_safe_public_https_url(art_url);
    if !same_origin && !allowed_external {
        return None;
    }
    let clients = shared_artwork_clients()?;
    if same_origin && !stream_headers.is_empty() {
        let mut req = clients.no_redirect.get(art_url);
        for (k, v) in stream_headers {
            if let (Ok(name), Ok(val)) = (
                HeaderName::from_bytes(k.as_bytes()),
                HeaderValue::from_str(v),
            ) {
                req = req.header(name, val);
            }
        }
        match req.send().await {
            Ok(resp) if resp.status().is_success() => {
                read_bounded_bytes(resp, MAX_DOWNLOAD_ARTWORK_BYTES).await
            }
            _ => None,
        }
    } else {
        match clients.safe_https.get(art_url).send().await {
            Ok(resp) if resp.status().is_success() => {
                read_bounded_bytes(resp, MAX_DOWNLOAD_ARTWORK_BYTES).await
            }
            _ => None,
        }
    }
}

/// Summary of an automated or manual lossy-to-FLAC offline download upgrade pass.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct LosslessUpgradeReport {
    pub checked: usize,
    pub upgraded: usize,
    pub unavailable: usize,
    pub failed: usize,
}

/// Returns true when a download badge or container already represents lossless audio.
pub fn is_lossless_audio_badge(badge: &str, container: &str) -> bool {
    let b = badge.to_ascii_lowercase();
    let c = container.to_ascii_lowercase();
    matches!(c.as_str(), "flac" | "alac" | "wav" | "aiff")
        || b.contains("flac")
        || b.contains("alac")
        || b.contains("lossless")
        || b.contains("hi-res")
        || b.contains("24-bit")
}

/// Resolves, downloads (or copies if local), and saves `track` into `ctx.store`.
///
/// When `track` is already downloaded, attaches `collection` ownership (or promotes manual
/// ownership when `collection` is `None`) without re-downloading.
pub async fn download_track_into_store(
    ctx: &DownloadTrackContext<'_>,
    track: &Track,
    collection: Option<DownloadCollectionRef>,
) -> Result<()> {
    if ctx.store.get_track_async(track.id.clone()).await?.is_some() {
        if let Some(col) = collection {
            ctx.store
                .attach_track_to_collection_async(track.id.clone(), col)
                .await?;
        } else {
            ctx.store
                .mark_manual_download_async(track.id.clone())
                .await?;
        }
        return Ok(());
    }

    let native_lossless_provider = matches!(
        track.source,
        sonata_core::providers::ProviderSource::Deezer
            | sonata_core::providers::ProviderSource::Tidal
            | sonata_core::providers::ProviderSource::Qobuz
    );
    let resolved = if !track.is_self_hosted()
        && !track.is_local()
        && !native_lossless_provider
        && ctx.hifi
    {
        match ctx.resolver.resolve_lossless_download(track, true).await {
            Ok(Some(stream)) => stream,
            Ok(None) => {
                let mut base = ctx.resolver.resolve_fast(track).await?;
                if let Some(upgraded) = ctx.resolver.resolve_hifi_upgrade(track, &base, true).await
                {
                    base = upgraded;
                }
                base
            }
            Err(err) => {
                if sonata_core::extensions::is_verification_required_error(&err.to_string()) {
                    return Err(err);
                }
                let mut base = ctx.resolver.resolve_fast(track).await?;
                if let Some(upgraded) = ctx.resolver.resolve_hifi_upgrade(track, &base, true).await
                {
                    base = upgraded;
                }
                base
            }
        }
    } else {
        let mut base = ctx.resolver.resolve_fast(track).await?;
        if !track.is_self_hosted() && !native_lossless_provider && ctx.hifi {
            if let Some(upgraded) = ctx.resolver.resolve_hifi_upgrade(track, &base, true).await {
                base = upgraded;
            }
        }
        base
    };

    let artwork_url = match track
        .thumbnail_url
        .as_deref()
        .map(str::trim)
        .filter(|u| !u.is_empty())
    {
        Some(url) => Some(media::upscale_artwork_url(url)),
        None => media::resolve_track_cover(ctx.http, ctx.cache_db, track)
            .await
            .map(|(url, _)| url),
    };

    let artwork_bytes = match artwork_url.as_deref() {
        Some(art_url) => fetch_download_artwork(art_url, &resolved.url, &resolved.headers).await,
        None => None,
    };

    let badge = if resolved.badge.trim().is_empty() {
        track
            .audio_badge
            .clone()
            .unwrap_or_else(|| crate::i18n::strings(ctx.lang).badge_audio.to_string())
    } else {
        resolved.badge.clone()
    };
    let bitrate_kbps = extract_badge_kbps(&badge);

    if resolved.url.starts_with("http://") || resolved.url.starts_with("https://") {
        let mut header_map = HeaderMap::new();
        for (k, v) in &resolved.headers {
            if let (Ok(name), Ok(val)) = (
                HeaderName::from_bytes(k.as_bytes()),
                HeaderValue::from_str(v),
            ) {
                header_map.insert(name, val);
            }
        }
        let resp = ctx
            .http
            .get(&resolved.url)
            .headers(header_map)
            .timeout(Duration::from_secs(180))
            .send()
            .await?;
        if !resp.status().is_success() {
            anyhow::bail!("HTTP {}", resp.status().as_u16());
        }
        let content_type = resp
            .headers()
            .get(reqwest::header::CONTENT_TYPE)
            .and_then(|v| v.to_str().ok())
            .map(str::to_string);
        let container = infer_download_container(&resolved.url, content_type.as_deref(), &badge);
        let staging_dir = ctx.store.root().join("audio");
        let mut staged =
            stream_response_to_staging_file(resp, &staging_dir, MAX_DOWNLOAD_AUDIO_BYTES).await?;
        let staged_path = staged.path().to_path_buf();
        let input = DownloadTrackInput {
            track: track.clone(),
            audio_badge: badge,
            bitrate_kbps,
            container,
            artwork_url,
            collection,
        };
        ctx.store
            .adopt_track_from_file_async(input, staged_path, artwork_bytes)
            .await?;
        staged.disarm();
    } else {
        let source_path = PathBuf::from(&resolved.url);
        let container = infer_download_container(&resolved.url, None, &badge);
        let input = DownloadTrackInput {
            track: track.clone(),
            audio_badge: badge,
            bitrate_kbps,
            container,
            artwork_url,
            collection,
        };
        ctx.store
            .save_track_from_file_async(input, source_path, artwork_bytes)
            .await?;
    }

    if let Some(limit) = ctx.limit_bytes {
        let _ = ctx.store.prune_to_limit_async(limit).await;
    }
    Ok(())
}

/// Scans existing offline downloads and replaces lossy tracks with verified lossless FLAC streams
/// whenever available, keeping the original file intact if resolution or transfer fails.
pub async fn upgrade_lossy_downloads_in_store(
    ctx: &DownloadTrackContext<'_>,
) -> LosslessUpgradeReport {
    let mut report = LosslessUpgradeReport::default();
    let Ok(existing) = ctx.store.list_tracks_async().await else {
        return report;
    };

    for item in existing {
        if is_lossless_audio_badge(&item.audio_badge, &item.container) {
            continue;
        }
        let track = item.to_track();
        if track.is_local()
            || track.is_self_hosted()
            || matches!(
                track.source,
                sonata_core::providers::ProviderSource::Deezer
                    | sonata_core::providers::ProviderSource::Tidal
                    | sonata_core::providers::ProviderSource::Qobuz
            )
        {
            continue;
        }
        report.checked += 1;

        let resolved = match ctx.resolver.resolve_lossless_download(&track, false).await {
            Ok(Some(stream)) => stream,
            Ok(None) => {
                report.unavailable += 1;
                continue;
            }
            Err(_) => {
                report.failed += 1;
                continue;
            }
        };

        let container_hint = infer_download_container(&resolved.url, None, &resolved.badge);
        if !is_lossless_audio_badge(&resolved.badge, &container_hint) {
            report.unavailable += 1;
            continue;
        }

        let upgrade_res: Result<()> = async {
            let badge = if resolved.badge.trim().is_empty() {
                "FLAC".to_string()
            } else {
                resolved.badge.clone()
            };
            let bitrate_kbps = extract_badge_kbps(&badge);
            if resolved.url.starts_with("http://") || resolved.url.starts_with("https://") {
                let mut header_map = HeaderMap::new();
                for (k, v) in &resolved.headers {
                    if let (Ok(name), Ok(val)) = (
                        HeaderName::from_bytes(k.as_bytes()),
                        HeaderValue::from_str(v),
                    ) {
                        header_map.insert(name, val);
                    }
                }
                let resp = ctx
                    .http
                    .get(&resolved.url)
                    .headers(header_map)
                    .timeout(Duration::from_secs(180))
                    .send()
                    .await?;
                if !resp.status().is_success() {
                    anyhow::bail!("HTTP {}", resp.status().as_u16());
                }
                let content_type = resp
                    .headers()
                    .get(reqwest::header::CONTENT_TYPE)
                    .and_then(|v| v.to_str().ok())
                    .map(str::to_string);
                let container =
                    infer_download_container(&resolved.url, content_type.as_deref(), &badge);
                if !is_lossless_audio_badge(&badge, &container) {
                    anyhow::bail!("Resolved download stream is not lossless");
                }
                let staging_dir = ctx.store.root().join("audio");
                let mut staged =
                    stream_response_to_staging_file(resp, &staging_dir, MAX_DOWNLOAD_AUDIO_BYTES)
                        .await?;
                let staged_path = staged.path().to_path_buf();
                let input = DownloadTrackInput {
                    track: track.clone(),
                    audio_badge: badge,
                    bitrate_kbps,
                    container,
                    artwork_url: track.thumbnail_url.clone(),
                    collection: None,
                };
                ctx.store
                    .adopt_track_from_file_async(input, staged_path, None)
                    .await?;
                staged.disarm();
            } else {
                let source_path = PathBuf::from(&resolved.url);
                let container = infer_download_container(&resolved.url, None, &badge);
                let input = DownloadTrackInput {
                    track: track.clone(),
                    audio_badge: badge,
                    bitrate_kbps,
                    container,
                    artwork_url: track.thumbnail_url.clone(),
                    collection: None,
                };
                ctx.store
                    .save_track_from_file_async(input, source_path, None)
                    .await?;
            }
            Ok(())
        }
        .await;

        match upgrade_res {
            Ok(()) => report.upgraded += 1,
            Err(_) => report.failed += 1,
        }
    }

    if let Some(limit) = ctx.limit_bytes {
        let _ = ctx.store.prune_to_limit_async(limit).await;
    }
    report
}

/// Fetches Liked Songs for the active catalog provider (`YTM`, `Deezer`, `Tidal`, `Qobuz`)
/// for offline auto-sync, returning `(tracks, fetched_live)`.
pub async fn fetch_liked_tracks_for_provider_sync(
    catalog: &CatalogSession,
    cache_db: Option<CacheDb>,
    title: &str,
    in_memory_liked: Option<Vec<Track>>,
) -> (Vec<Track>, bool) {
    match catalog.active_provider() {
        sonata_core::providers::CatalogProvider::YouTubeMusic => {
            fetch_liked_tracks_for_sync(&catalog.ytm(), cache_db, title, in_memory_liked).await
        }
        other => {
            if !catalog.is_provider_signed_in(other) {
                return (in_memory_liked.unwrap_or_default(), false);
            }
            let liked_id = catalog.active_liked_collection_id();
            match catalog.fetch_collection_tracks(liked_id).await {
                Ok(tracks) => (tracks, true),
                Err(_) => (in_memory_liked.unwrap_or_default(), false),
            }
        }
    }
}

/// Fetches YouTube Music Liked Songs (`VLLM`) for offline auto-sync, preferring a fresh live fetch
/// (and updating the SQLite cache) with fallback to cached `YTM:VLLM` and `in_memory_vllm`.
///
/// Returns `(tracks, fetched_live)` where `fetched_live` controls whether missing tracks can be
/// safely pruned.
pub async fn fetch_liked_tracks_for_sync(
    ytm: &YtMusicClient,
    cache_db: Option<CacheDb>,
    title: &str,
    in_memory_vllm: Option<Vec<Track>>,
) -> (Vec<Track>, bool) {
    let mut fetched: Vec<Track> = Vec::new();
    let live_ok = if ytm.is_authenticated() {
        ytm.invalidate_cache(Some(LIKED_MUSIC_COLLECTION_ID)).await;
        ytm.fetch_playlist_tracks_progressive(LIKED_MUSIC_COLLECTION_ID, |batch, _| {
            fetched.extend(batch);
        })
        .await
        .is_ok()
    } else {
        false
    };

    let tracks = if live_ok && !fetched.is_empty() {
        if let Some(db) = cache_db {
            let tracks_clone = fetched.clone();
            let title_clone = title.to_string();
            let _ = tokio::task::spawn_blocking(move || {
                db.put_playlist("YTM:VLLM", &title_clone, &tracks_clone);
            })
            .await;
        }
        fetched
    } else if let Some(cached) = match cache_db {
        Some(db) => {
            tokio::task::spawn_blocking(move || db.get_playlist("YTM:VLLM").map(|(_, t, _)| t))
                .await
                .ok()
                .flatten()
        }
        None => None,
    }
    .filter(|v| !v.is_empty())
    {
        cached
    } else {
        in_memory_vllm.unwrap_or_default()
    };

    (tracks, live_ok)
}

/// Synchronizes `tracks` into the Liked Music offline collection (`VLLM`), optionally pruning
/// removed tracks when `prune_removed` is `true`, and invokes `on_track` after each track.
///
/// Returns `(saved_count, error_count)`.
pub async fn sync_liked_tracks_into_store<F>(
    ctx: &DownloadTrackContext<'_>,
    title: &str,
    artwork_url: Option<String>,
    tracks: Vec<Track>,
    prune_removed: bool,
    mut on_track: F,
) -> (usize, usize)
where
    F: FnMut(String, String, std::result::Result<(), String>),
{
    let liked_ids: HashSet<String> = tracks.iter().map(|t| t.id.clone()).collect();
    if prune_removed {
        if let Ok(existing_ids) = ctx
            .store
            .list_collection_track_ids_async(LIKED_MUSIC_COLLECTION_ID.to_string())
            .await
        {
            for existing_id in existing_ids {
                if !liked_ids.contains(&existing_id) {
                    let _ = ctx
                        .store
                        .detach_collection_and_prune_if_orphaned_async(
                            existing_id,
                            LIKED_MUSIC_COLLECTION_ID.to_string(),
                        )
                        .await;
                }
            }
        }
    }

    let _ = ctx
        .store
        .mark_collection_synced_async(DownloadCollectionRef {
            collection_id: LIKED_MUSIC_COLLECTION_ID.to_string(),
            title: title.to_string(),
            source: ProviderSource::YouTubeMusic,
            artwork_url: artwork_url.clone(),
            position: 0,
        })
        .await;

    let mut saved = 0usize;
    let mut errors = 0usize;
    for (pos, track) in tracks.into_iter().enumerate() {
        let col_ref = DownloadCollectionRef {
            collection_id: LIKED_MUSIC_COLLECTION_ID.to_string(),
            title: title.to_string(),
            source: ProviderSource::YouTubeMusic,
            artwork_url: artwork_url.clone(),
            position: pos,
        };
        let track_id = track.id.clone();
        let track_title = track.title.clone();
        let res = download_track_into_store(ctx, &track, Some(col_ref))
            .await
            .map_err(|err| sonata_core::redaction::sensitive_text(&err.to_string()));
        match res {
            Ok(()) => saved += 1,
            Err(_) => errors += 1,
        }
        on_track(track_id, track_title, res);
    }
    (saved, errors)
}

#[cfg(test)]
mod tests {
    use super::{infer_download_container, urls_same_origin};

    #[test]
    fn same_origin_matches_exact_scheme_host_and_effective_port() {
        assert!(urls_same_origin(
            "https://music.example.com/Items/1/Images/Primary",
            "https://music.example.com:443/Audio/1/universal"
        ));
        assert!(urls_same_origin(
            "http://NAS.local:8080/art.jpg",
            "http://nas.local:8080/track.flac"
        ));
        assert!(!urls_same_origin(
            "https://cdn-images.dzcdn.net/images/cover/abc/500x500.jpg",
            "https://music.example.com/Audio/1/universal"
        ));
        assert!(!urls_same_origin(
            "https://music.example.com/cover.jpg",
            "https://music.example.com:8920/Audio/1/universal"
        ));
        assert!(!urls_same_origin(
            "http://music.example.com/cover.jpg",
            "https://music.example.com/Audio/1/universal"
        ));
        assert!(!urls_same_origin(
            "https://music.example.com/cover.jpg",
            "/home/user/Music/song.flac"
        ));
        assert!(!urls_same_origin(
            "https://lh3.googleusercontent.com/art=w544",
            "https://jellyfin.home:8096/Items/1/Download"
        ));
    }

    #[test]
    fn infer_download_container_checks_mime_extension_and_badge() {
        assert_eq!(
            infer_download_container("https://example.com/stream", Some("audio/flac"), "OPUS"),
            "flac"
        );
        assert_eq!(
            infer_download_container("https://example.com/song.opus?token=1", None, "AAC"),
            "opus"
        );
        assert_eq!(
            infer_download_container("https://example.com/stream", None, "FLAC 24-bit"),
            "flac"
        );
        assert_eq!(
            infer_download_container("https://example.com/stream", None, "128kbps"),
            "m4a"
        );
    }
}
