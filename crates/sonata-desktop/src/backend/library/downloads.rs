//! Offline track and collection download management for the desktop backend.
//!
//! 1. **Store Operations**: `refresh_downloads`, `download_track`, `download_collection`, `remove_downloaded_*`, and `clear_all_downloads`.
//! 2. **Shared Artwork Clients**: `shared_artwork_clients` reuses process-wide redirect-hardened `reqwest::Client` instances instead of constructing one per track.
//! 3. **Bounded Streaming**: `stream_response_to_staging_file` and `read_bounded_bytes` enforce size caps and private `0o600` staging files.

use crate::backend::types::{InternalEvent, UiWindowCmd};
use crate::backend::BackendEngine;
use reqwest::header::{HeaderMap, HeaderName, HeaderValue};
use sonata_core::providers::hifi::extract_badge_kbps;
use sonata_core::providers::{ProviderSource, Track};
use sonata_runtime::config::AppConfig;
use sonata_runtime::downloads::{
    normalize_collection_ownership_id, DownloadCollectionRef, DownloadStore, DownloadTrackInput,
    LIKED_MUSIC_COLLECTION_ID,
};
use sonata_runtime::i18n::AppLanguage;
use sonata_runtime::media;
use sonata_runtime::process::LinuxStreamResolver;
use std::collections::HashSet;
use std::path::PathBuf;
use std::sync::OnceLock;

const MAX_DOWNLOAD_AUDIO_BYTES: u64 = 512 * 1024 * 1024;
const MAX_DOWNLOAD_ARTWORK_BYTES: usize = 16 * 1024 * 1024;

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
                .timeout(std::time::Duration::from_secs(15))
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
                .timeout(std::time::Duration::from_secs(15))
                .build()
                .ok()?;
            Some(DownloadArtworkClients {
                no_redirect,
                safe_https,
            })
        })
        .as_ref()
}

async fn emit_downloads_loaded(
    store: &DownloadStore,
    int_tx: &tokio::sync::mpsc::UnboundedSender<InternalEvent>,
) {
    let (tracks_res, cols_res, synced_res, bytes_res) = tokio::join!(
        store.list_tracks_async(),
        store.list_collections_async(),
        store.list_synced_collection_ids_async(),
        store.total_bytes_async(),
    );
    let _ = int_tx.send(InternalEvent::DownloadsLoaded {
        tracks: tracks_res.unwrap_or_default(),
        collections: cols_res.unwrap_or_default(),
        synced_collection_ids: synced_res.unwrap_or_default().into_iter().collect(),
        total_bytes: bytes_res.unwrap_or(0),
    });
}

impl BackendEngine {
    pub(in crate::backend) fn refresh_downloads(&mut self) {
        let Some(store) = self.download_store.clone() else {
            return;
        };
        let int_tx = self.int_tx.clone();
        tokio::spawn(async move {
            emit_downloads_loaded(&store, &int_tx).await;
        });
    }

    async fn ensure_download_store(&mut self) -> Option<DownloadStore> {
        if self.download_store.is_none() {
            let dir = self.config.effective_downloads_dir();
            if let Ok(Ok(store)) =
                tokio::task::spawn_blocking(move || DownloadStore::open(dir)).await
            {
                self.resolver.set_downloads_store(Some(store.clone()));
                self.download_store = Some(store);
            }
        }
        self.download_store.clone()
    }

    pub(in crate::backend) async fn download_track(
        &mut self,
        track: Track,
        collection: Option<DownloadCollectionRef>,
    ) {
        let lang = self.config.language;
        let Some(store) = self.ensure_download_store().await else {
            let s = sonata_runtime::i18n::strings(lang);
            self.status_line = s.downloads_store_open_failed.to_string();
            return;
        };
        let track_id = track.id.clone();
        let title = track.title.clone();
        self.downloading_track_ids.insert(track_id.clone());
        self.revisions.downloads = self.revisions.downloads.wrapping_add(1);
        self.status_line = sonata_runtime::i18n::fmt_downloading_item(lang, &title);

        let resolver = self.resolver.clone();
        let http = self.http.clone();
        let cache_db = self.cache_db.clone();
        let hifi = self.config.hifi_substitution;
        let limit_bytes = self.config.downloads_limit_bytes();
        let int_tx = self.int_tx.clone();
        tokio::spawn(async move {
            let result = download_one_track_into_store(
                &store,
                &resolver,
                &http,
                cache_db.as_ref(),
                &track,
                collection,
                hifi,
                limit_bytes,
                lang,
            )
            .await
            .map_err(|err| err.to_string());
            let _ = int_tx.send(InternalEvent::TrackDownloadFinished {
                track_id,
                title,
                result,
                refresh_after: true,
            });
        });
    }

    pub(in crate::backend) fn remove_downloaded_track(&mut self, track_id: String) {
        let Some(store) = self.download_store.clone() else {
            return;
        };
        let int_tx = self.int_tx.clone();
        let lang = self.config.language;
        tokio::spawn(async move {
            match store.delete_track_async(track_id).await {
                Ok(true) => {
                    let s = sonata_runtime::i18n::strings(lang);
                    let _ = int_tx.send(InternalEvent::StatusMessage(
                        s.removed_track_from_downloads.to_string(),
                    ));
                }
                Ok(false) => {}
                Err(err) => {
                    let s = sonata_runtime::i18n::strings(lang);
                    let _ = int_tx.send(InternalEvent::StatusMessage(format!(
                        "{}: {err}",
                        s.failed_remove_download
                    )));
                }
            }
            emit_downloads_loaded(&store, &int_tx).await;
        });
    }

    pub(in crate::backend) async fn download_collection(
        &mut self,
        collection_id: String,
        title: String,
        source: ProviderSource,
        artwork_url: Option<String>,
        tracks: Vec<Track>,
    ) {
        let norm_id = normalize_collection_ownership_id(&collection_id).to_string();
        if norm_id.is_empty() || tracks.is_empty() {
            return;
        }
        let lang = self.config.language;
        let Some(store) = self.ensure_download_store().await else {
            let s = sonata_runtime::i18n::strings(lang);
            self.status_line = s.downloads_store_open_failed.to_string();
            return;
        };
        let col_meta = DownloadCollectionRef {
            collection_id: norm_id.clone(),
            title: title.clone(),
            source,
            artwork_url: artwork_url.clone(),
            position: 0,
        };
        let _ = store.mark_collection_synced_async(col_meta).await;
        self.synced_collection_ids.insert(norm_id.clone());
        self.enqueue_synced_collection_tracks(norm_id, title, source, artwork_url, tracks)
            .await;
    }

    pub(in crate::backend) async fn enqueue_synced_collection_tracks(
        &mut self,
        norm_id: String,
        title: String,
        source: ProviderSource,
        artwork_url: Option<String>,
        tracks: Vec<Track>,
    ) {
        let lang = self.config.language;
        let Some(store) = self.ensure_download_store().await else {
            return;
        };
        let mut seen_ids = HashSet::new();
        let mut already_downloaded_attach = Vec::new();
        let mut to_download = Vec::new();
        for (pos, track) in tracks.into_iter().enumerate() {
            if track.id.is_empty() || !seen_ids.insert(track.id.clone()) {
                continue;
            }
            let col_ref = DownloadCollectionRef {
                collection_id: norm_id.clone(),
                title: title.clone(),
                source,
                artwork_url: artwork_url.clone(),
                position: pos,
            };
            if self.downloaded_track_ids.contains(&track.id) {
                already_downloaded_attach.push((track.id, col_ref));
            } else if self.downloading_track_ids.contains(&track.id) {
                self.in_flight_collection_owners
                    .entry(track.id)
                    .or_default()
                    .push(col_ref);
            } else {
                self.downloading_track_ids.insert(track.id.clone());
                to_download.push((track, col_ref));
            }
        }
        if !already_downloaded_attach.is_empty() {
            let store_attach = store.clone();
            let int_tx_attach = self.int_tx.clone();
            let should_refresh = to_download.is_empty();
            tokio::spawn(async move {
                for (tid, cref) in already_downloaded_attach {
                    let _ = store_attach
                        .attach_track_to_collection_async(tid, cref)
                        .await;
                }
                if should_refresh {
                    emit_downloads_loaded(&store_attach, &int_tx_attach).await;
                }
            });
        }
        self.revisions.downloads = self.revisions.downloads.wrapping_add(1);
        if to_download.is_empty() {
            let s = sonata_runtime::i18n::strings(lang);
            self.status_line = format!("{}: {title}", s.playlist_synced_offline);
            return;
        }
        if let Some(prev) = self.collection_download_tasks.remove(&norm_id) {
            prev.abort();
        }
        self.status_line =
            sonata_runtime::i18n::fmt_downloading_collection(lang, to_download.len(), &title);

        let resolver = self.resolver.clone();
        let http = self.http.clone();
        let cache_db = self.cache_db.clone();
        let hifi = self.config.hifi_substitution;
        let limit_bytes = self.config.downloads_limit_bytes();
        let int_tx = self.int_tx.clone();
        let task_col_id = norm_id.clone();
        let handle = tokio::spawn(async move {
            let mut saved = 0usize;
            let mut errors = 0usize;
            for (track, col_ref) in to_download {
                let track_id = track.id.clone();
                let track_title = track.title.clone();
                let res = download_one_track_into_store(
                    &store,
                    &resolver,
                    &http,
                    cache_db.as_ref(),
                    &track,
                    Some(col_ref),
                    hifi,
                    limit_bytes,
                    lang,
                )
                .await
                .map_err(|err| err.to_string());
                match res {
                    Ok(()) => saved += 1,
                    Err(_) => errors += 1,
                }
                let _ = int_tx.send(InternalEvent::TrackDownloadFinished {
                    track_id,
                    title: track_title,
                    result: res,
                    refresh_after: false,
                });
            }
            let _ = int_tx.send(InternalEvent::CollectionDownloadFinished {
                collection_id: Some(task_col_id),
                title,
                saved,
                errors,
            });
        });
        self.collection_download_tasks.insert(norm_id, handle);
    }

    pub(in crate::backend) fn remove_downloaded_collection(&mut self, collection_id: String) {
        let norm_id = normalize_collection_ownership_id(&collection_id).to_string();
        if let Some(handle) = self.collection_download_tasks.remove(&norm_id) {
            handle.abort();
        }
        self.synced_collection_ids.remove(&norm_id);
        for owners in self.in_flight_collection_owners.values_mut() {
            owners.retain(|c| normalize_collection_ownership_id(&c.collection_id) != norm_id);
        }
        self.in_flight_collection_owners
            .retain(|_, owners| !owners.is_empty());
        if norm_id == LIKED_MUSIC_COLLECTION_ID && self.config.auto_download_liked {
            self.config.auto_download_liked = false;
            self.revisions.config = self.revisions.config.wrapping_add(1);
            self.save_config_async();
        }
        self.revisions.downloads = self.revisions.downloads.wrapping_add(1);
        let Some(store) = self.download_store.clone() else {
            return;
        };
        let int_tx = self.int_tx.clone();
        let lang = self.config.language;
        tokio::spawn(async move {
            let removed = store
                .unmark_collection_synced_and_prune_async(norm_id)
                .await
                .unwrap_or(0);
            let _ = int_tx.send(InternalEvent::StatusMessage(
                sonata_runtime::i18n::fmt_removed_collection_freed(lang, removed),
            ));
            emit_downloads_loaded(&store, &int_tx).await;
        });
    }

    pub(in crate::backend) async fn reconcile_synced_collection_if_enabled(
        &mut self,
        collection_id: &str,
        title: String,
        source: ProviderSource,
        artwork_url: Option<String>,
        tracks: Vec<Track>,
    ) {
        let norm_id = normalize_collection_ownership_id(collection_id).to_string();
        if !self.synced_collection_ids.contains(&norm_id) {
            return;
        }
        let Some(store) = self.download_store.clone() else {
            return;
        };
        let track_ids_set: HashSet<String> = tracks.iter().map(|t| t.id.clone()).collect();
        let existing_ids = store
            .list_collection_track_ids_async(norm_id.clone())
            .await
            .unwrap_or_default();
        let mut pruned_any = false;
        for existing_id in existing_ids {
            if !track_ids_set.contains(&existing_id)
                && store
                    .detach_collection_and_prune_if_orphaned_async(existing_id, norm_id.clone())
                    .await
                    .unwrap_or(false)
            {
                pruned_any = true;
            }
        }
        if pruned_any {
            self.refresh_downloads();
        }
        if !tracks.is_empty() {
            self.enqueue_synced_collection_tracks(norm_id, title, source, artwork_url, tracks)
                .await;
        }
    }

    fn liked_collection_title(&self) -> String {
        self.ytm_playlists
            .iter()
            .find(|p| p.id == LIKED_MUSIC_COLLECTION_ID)
            .map(|p| p.name.clone())
            .filter(|name| !name.trim().is_empty())
            .unwrap_or_else(|| {
                sonata_runtime::i18n::strings(self.config.language)
                    .liked_music
                    .to_string()
            })
    }

    pub(in crate::backend) async fn trigger_auto_download_liked_track(&mut self, track: Track) {
        if !self.config.auto_download_liked
            || self.config.personal_only_mode
            || self.downloading_track_ids.contains(&track.id)
        {
            return;
        }
        let col = DownloadCollectionRef {
            collection_id: LIKED_MUSIC_COLLECTION_ID.to_string(),
            title: self.liked_collection_title(),
            source: ProviderSource::YouTubeMusic,
            artwork_url: track.thumbnail_url.clone(),
            position: 0,
        };
        self.download_track(track, Some(col)).await;
    }

    pub(in crate::backend) fn detach_liked_track_and_prune(&mut self, track_id: String) {
        if !self.config.auto_download_liked {
            return;
        }
        let Some(store) = self.download_store.clone() else {
            return;
        };
        let int_tx = self.int_tx.clone();
        tokio::spawn(async move {
            let _ = store
                .detach_collection_and_prune_if_orphaned_async(
                    track_id,
                    LIKED_MUSIC_COLLECTION_ID.to_string(),
                )
                .await;
            emit_downloads_loaded(&store, &int_tx).await;
        });
    }

    pub(in crate::backend) async fn sync_liked_music_auto_downloads(
        &mut self,
        tracks: Vec<Track>,
        prune_removed: bool,
    ) {
        if !self.config.auto_download_liked || self.config.personal_only_mode {
            return;
        }
        let Some(store) = self.ensure_download_store().await else {
            return;
        };
        let lang = self.config.language;
        let title = self.liked_collection_title();
        let artwork_url = tracks.first().and_then(|t| t.thumbnail_url.clone());
        let _ = store
            .mark_collection_synced_async(DownloadCollectionRef {
                collection_id: LIKED_MUSIC_COLLECTION_ID.to_string(),
                title: title.clone(),
                source: ProviderSource::YouTubeMusic,
                artwork_url: artwork_url.clone(),
                position: 0,
            })
            .await;
        self.synced_collection_ids
            .insert(LIKED_MUSIC_COLLECTION_ID.to_string());
        for t in &tracks {
            if !self.downloaded_track_ids.contains(&t.id) {
                self.downloading_track_ids.insert(t.id.clone());
            }
        }
        self.revisions.downloads = self.revisions.downloads.wrapping_add(1);

        let resolver = self.resolver.clone();
        let http = self.http.clone();
        let cache_db = self.cache_db.clone();
        let hifi = self.config.hifi_substitution;
        let limit_bytes = self.config.downloads_limit_bytes();
        let int_tx = self.int_tx.clone();
        tokio::spawn(async move {
            sync_liked_tracks_into_store(
                &store,
                &resolver,
                &http,
                cache_db.as_ref(),
                &int_tx,
                title,
                artwork_url,
                tracks,
                prune_removed,
                hifi,
                limit_bytes,
                lang,
            )
            .await;
        });
    }

    pub(in crate::backend) async fn trigger_auto_download_liked_sync(&mut self) {
        if !self.config.auto_download_liked || self.config.personal_only_mode {
            return;
        }
        let Some(store) = self.ensure_download_store().await else {
            return;
        };
        let lang = self.config.language;
        let title = self.liked_collection_title();
        let ytm = self.ytm.clone();
        let cache_db = self.cache_db.clone();
        let resolver = self.resolver.clone();
        let http = self.http.clone();
        let hifi = self.config.hifi_substitution;
        let limit_bytes = self.config.downloads_limit_bytes();
        let int_tx = self.int_tx.clone();
        let in_memory_vllm = self
            .playlist_id
            .as_deref()
            .is_some_and(super::is_liked_songs_playlist_id)
            .then(|| self.playlist_tracks.clone())
            .filter(|v| !v.is_empty());

        tokio::spawn(async move {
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
                if let Some(db) = cache_db.clone() {
                    let tracks_clone = fetched.clone();
                    let title_clone = title.clone();
                    let _ = tokio::task::spawn_blocking(move || {
                        db.put_playlist("YTM:VLLM", &title_clone, &tracks_clone);
                    })
                    .await;
                }
                fetched
            } else if let Some(cached) = match cache_db.clone() {
                Some(db) => tokio::task::spawn_blocking(move || {
                    db.get_playlist("YTM:VLLM").map(|(_, t, _)| t)
                })
                .await
                .ok()
                .flatten(),
                None => None,
            }
            .filter(|v| !v.is_empty())
            {
                cached
            } else {
                in_memory_vllm.unwrap_or_default()
            };

            if tracks.is_empty() {
                return;
            }
            let artwork_url = tracks.first().and_then(|t| t.thumbnail_url.clone());
            sync_liked_tracks_into_store(
                &store,
                &resolver,
                &http,
                cache_db.as_ref(),
                &int_tx,
                title,
                artwork_url,
                tracks,
                live_ok,
                hifi,
                limit_bytes,
                lang,
            )
            .await;
        });
    }

    pub(in crate::backend) fn clear_all_downloads(&mut self) {
        let Some(store) = self.download_store.clone() else {
            return;
        };
        let int_tx = self.int_tx.clone();
        let lang = self.config.language;
        let s = sonata_runtime::i18n::strings(lang);
        self.status_line = s.clearing_offline_downloads.to_string();
        tokio::spawn(async move {
            let report = store.prune_to_limit_async(0).await.unwrap_or_default();
            let _ = int_tx.send(InternalEvent::StatusMessage(
                sonata_runtime::i18n::fmt_cleared_offline_tracks(lang, report.removed_tracks),
            ));
            emit_downloads_loaded(&store, &int_tx).await;
        });
    }

    pub(in crate::backend) async fn set_downloads_dir(&mut self, dir: Option<PathBuf>) {
        let normalized = dir.and_then(|p| {
            let s = p.to_string_lossy().trim().to_string();
            if s.is_empty() {
                None
            } else {
                Some(PathBuf::from(s))
            }
        });
        self.config.downloads_dir = normalized;
        self.revisions.config = self.revisions.config.wrapping_add(1);
        self.save_config_async();
        let target_dir = self.config.effective_downloads_dir();
        let open_dir = target_dir.clone();
        let open_res = tokio::task::spawn_blocking(move || DownloadStore::open(&open_dir))
            .await
            .unwrap_or_else(|e| Err(anyhow::anyhow!("download store open task failed: {e}")));
        let s = sonata_runtime::i18n::strings(self.config.language);
        match open_res {
            Ok(store) => {
                self.resolver.set_downloads_store(Some(store.clone()));
                self.download_store = Some(store);
                let _ = self
                    .win_tx
                    .send(UiWindowCmd::AllowAssetDir(target_dir.join("artwork")));
                self.status_line = format!("{}: {}", s.downloads_dir, target_dir.display());
                self.refresh_downloads();
            }
            Err(err) => {
                self.status_line = format!("{}: {err}", s.invalid_downloads_folder);
            }
        }
    }

    pub(in crate::backend) fn step_downloads_limit(&mut self, forward: bool) {
        const STEPS: &[u8] = &[0, 1, 2, 5, 10, 20, 50, 100];
        let cur = self.config.downloads_limit_gb;
        let idx = STEPS
            .iter()
            .position(|&v| v == cur)
            .unwrap_or(if cur == 0 { 0 } else { 3 });
        let next_idx = if forward {
            (idx + 1) % STEPS.len()
        } else if idx == 0 {
            STEPS.len() - 1
        } else {
            idx - 1
        };
        self.config.downloads_limit_gb = STEPS[next_idx];
        self.revisions.config = self.revisions.config.wrapping_add(1);
        self.save_config_async();
        if let Some(limit) = self.config.downloads_limit_bytes() {
            if let Some(store) = self.download_store.clone() {
                let int_tx = self.int_tx.clone();
                tokio::spawn(async move {
                    let report = store.prune_to_limit_async(limit).await.unwrap_or_default();
                    if report.removed_tracks > 0 {
                        emit_downloads_loaded(&store, &int_tx).await;
                    }
                });
            }
        }
        let s = sonata_runtime::i18n::strings(self.config.language);
        self.status_line = format!(
            "{}: {}",
            s.downloads_limit,
            AppConfig::downloads_limit_label_for(
                self.config.language,
                self.config.downloads_limit_gb
            )
        );
    }
}

fn infer_container(url: &str, content_type: Option<&str>, badge: &str) -> String {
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
            "flac" | "opus" | "ogg" | "webm" | "m4a" | "mp3" | "aac" | "wav"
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

#[allow(clippy::too_many_arguments)]
async fn sync_liked_tracks_into_store(
    store: &DownloadStore,
    resolver: &LinuxStreamResolver,
    http: &reqwest::Client,
    cache_db: Option<&sonata_core::cache::CacheDb>,
    int_tx: &tokio::sync::mpsc::UnboundedSender<InternalEvent>,
    title: String,
    artwork_url: Option<String>,
    tracks: Vec<Track>,
    prune_removed: bool,
    hifi: bool,
    limit_bytes: Option<u64>,
    lang: AppLanguage,
) {
    let liked_ids: HashSet<String> = tracks.iter().map(|t| t.id.clone()).collect();
    if prune_removed {
        if let Ok(existing_ids) = store
            .list_collection_track_ids_async(LIKED_MUSIC_COLLECTION_ID.to_string())
            .await
        {
            for existing_id in existing_ids {
                if !liked_ids.contains(&existing_id) {
                    let _ = store
                        .detach_collection_and_prune_if_orphaned_async(
                            existing_id,
                            LIKED_MUSIC_COLLECTION_ID.to_string(),
                        )
                        .await;
                }
            }
        }
    }

    let mut saved = 0usize;
    let mut errors = 0usize;
    for (pos, track) in tracks.into_iter().enumerate() {
        let col_ref = DownloadCollectionRef {
            collection_id: LIKED_MUSIC_COLLECTION_ID.to_string(),
            title: title.clone(),
            source: ProviderSource::YouTubeMusic,
            artwork_url: artwork_url.clone(),
            position: pos,
        };
        let track_id = track.id.clone();
        let track_title = track.title.clone();
        let res = download_one_track_into_store(
            store,
            resolver,
            http,
            cache_db,
            &track,
            Some(col_ref),
            hifi,
            limit_bytes,
            lang,
        )
        .await
        .map_err(|err| err.to_string());
        match res {
            Ok(()) => saved += 1,
            Err(_) => errors += 1,
        }
        let _ = int_tx.send(InternalEvent::TrackDownloadFinished {
            track_id,
            title: track_title,
            result: res,
            refresh_after: false,
        });
    }
    let _ = int_tx.send(InternalEvent::CollectionDownloadFinished {
        collection_id: Some(LIKED_MUSIC_COLLECTION_ID.to_string()),
        title,
        saved,
        errors,
    });
}

#[allow(clippy::too_many_arguments)]
async fn download_one_track_into_store(
    store: &DownloadStore,
    resolver: &LinuxStreamResolver,
    http: &reqwest::Client,
    cache_db: Option<&sonata_core::cache::CacheDb>,
    track: &Track,
    collection: Option<DownloadCollectionRef>,
    hifi: bool,
    limit_bytes: Option<u64>,
    lang: AppLanguage,
) -> anyhow::Result<()> {
    if store.get_track_async(track.id.clone()).await?.is_some() {
        if let Some(col) = collection {
            store
                .attach_track_to_collection_async(track.id.clone(), col)
                .await?;
        } else {
            store.mark_manual_download_async(track.id.clone()).await?;
        }
        return Ok(());
    }

    let mut resolved = resolver.resolve_fast(track).await?;
    if !track.is_self_hosted() && hifi {
        if let Some(upgraded) = resolver.resolve_hifi_upgrade(track, &resolved, true).await {
            resolved = upgraded;
        }
    }

    let artwork_url = match track
        .thumbnail_url
        .as_deref()
        .map(str::trim)
        .filter(|u| !u.is_empty())
    {
        Some(url) => Some(media::upscale_artwork_url(url)),
        None => media::resolve_track_cover(http, cache_db, track)
            .await
            .map(|(url, _)| url),
    };

    let artwork_bytes = if let Some(ref art_url) = artwork_url {
        let same_origin = urls_same_origin(art_url, &resolved.url);
        let allowed_external = sonata_core::motion::is_safe_public_https_url(art_url);
        if !same_origin && !allowed_external {
            None
        } else if same_origin && !resolved.headers.is_empty() {
            match shared_artwork_clients() {
                Some(clients) => {
                    let mut req = clients.no_redirect.get(art_url);
                    for (k, v) in &resolved.headers {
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
                }
                None => None,
            }
        } else {
            match shared_artwork_clients() {
                Some(clients) => match clients.safe_https.get(art_url).send().await {
                    Ok(resp) if resp.status().is_success() => {
                        read_bounded_bytes(resp, MAX_DOWNLOAD_ARTWORK_BYTES).await
                    }
                    _ => None,
                },
                None => None,
            }
        }
    } else {
        None
    };

    let badge = if resolved.badge.trim().is_empty() {
        track
            .audio_badge
            .clone()
            .unwrap_or_else(|| sonata_runtime::i18n::strings(lang).badge_audio.to_string())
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
        let resp = http
            .get(&resolved.url)
            .headers(header_map)
            .timeout(std::time::Duration::from_secs(180))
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
        let container = infer_container(&resolved.url, content_type.as_deref(), &badge);
        let staging_dir = store.root().join("audio");
        let staged =
            stream_response_to_staging_file(resp, &staging_dir, MAX_DOWNLOAD_AUDIO_BYTES).await?;
        let input = DownloadTrackInput {
            track: track.clone(),
            audio_badge: badge,
            bitrate_kbps,
            container,
            artwork_url,
            collection,
        };
        store
            .save_track_from_file_async(input, staged.0.clone(), artwork_bytes)
            .await?;
        drop(staged);
    } else {
        let source_path = PathBuf::from(&resolved.url);
        let container = infer_container(&resolved.url, None, &badge);
        let input = DownloadTrackInput {
            track: track.clone(),
            audio_badge: badge,
            bitrate_kbps,
            container,
            artwork_url,
            collection,
        };
        store
            .save_track_from_file_async(input, source_path, artwork_bytes)
            .await?;
    }

    if let Some(limit) = limit_bytes {
        let _ = store.prune_to_limit_async(limit).await;
    }
    Ok(())
}

struct StagingFileGuard(PathBuf);

impl Drop for StagingFileGuard {
    fn drop(&mut self) {
        let _ = std::fs::remove_file(&self.0);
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
    staging_dir: &std::path::Path,
    max_bytes: u64,
) -> anyhow::Result<StagingFileGuard> {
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

    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or(0);
    static COUNTER: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);
    let seq = COUNTER.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
    let tmp_path = staging_dir.join(format!("stream.{}.{nanos}.{seq}.tmp", std::process::id()));
    let guard = StagingFileGuard(tmp_path.clone());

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
    drop(file);

    if written == 0 {
        anyhow::bail!("downloaded audio payload is empty");
    }
    Ok(guard)
}

pub(crate) fn urls_same_origin(a: &str, b: &str) -> bool {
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

#[cfg(test)]
mod tests {
    use super::urls_same_origin;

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
    }
}
