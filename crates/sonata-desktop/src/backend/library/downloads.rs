//! Offline track and collection download management for the desktop backend.
//!
//! 1. **Store Operations**: `refresh_downloads`, `download_track`, `download_collection`, `remove_downloaded_*`, and `clear_all_downloads`.
//! 2. **Shared Runtime Delegation**: Delegates HTTP streaming, private `0o600` staging, redirect-hardened artwork fetching, and Liked Music sync to `sonata_runtime::downloads`.

use crate::backend::types::{InternalEvent, UiWindowCmd};
use crate::backend::BackendEngine;
use sonata_core::providers::{ProviderSource, Track};
use sonata_runtime::config::AppConfig;
use sonata_runtime::downloads::{
    download_track_into_store, fetch_liked_tracks_for_provider_sync,
    normalize_collection_ownership_id, sync_liked_tracks_into_store,
    upgrade_lossy_downloads_in_store, DownloadCollectionRef, DownloadStore, DownloadTrackContext,
    LIKED_MUSIC_COLLECTION_ID,
};
use std::collections::HashSet;
use std::path::PathBuf;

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
            let dir = self.published.config.effective_downloads_dir();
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
        let lang = self.published.config.language;
        let Some(store) = self.ensure_download_store().await else {
            let s = sonata_runtime::i18n::strings(lang);
            self.published
                .status
                .mutate(|st| st.status_line = s.downloads_store_open_failed.to_string());
            return;
        };
        let track_id = track.id.clone();
        let title = track.title.clone();
        self.published
            .downloads
            .mutate(|d| d.downloading_track_ids.insert(track_id.clone()));
        self.published
            .status
            .mutate(|st| st.status_line = sonata_runtime::i18n::fmt_downloading_item(lang, &title));

        let resolver = self.resolver.clone();
        let http = self.http.clone();
        let cache_db = self.cache_db.clone();
        let hifi = self.published.config.hifi_substitution;
        let limit_bytes = self.published.config.downloads_limit_bytes();
        let int_tx = self.int_tx.clone();
        tokio::spawn(async move {
            let ctx = DownloadTrackContext {
                store: &store,
                resolver: &resolver,
                http: &http,
                cache_db: cache_db.as_ref(),
                hifi,
                limit_bytes,
                lang,
            };
            let result = download_track_into_store(&ctx, &track, collection)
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
        let lang = self.published.config.language;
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
        let lang = self.published.config.language;
        let Some(store) = self.ensure_download_store().await else {
            let s = sonata_runtime::i18n::strings(lang);
            self.published
                .status
                .mutate(|st| st.status_line = s.downloads_store_open_failed.to_string());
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
        self.published
            .downloads
            .mutate(|d| d.synced_collection_ids.insert(norm_id.clone()));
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
        let lang = self.published.config.language;
        let Some(store) = self.ensure_download_store().await else {
            return;
        };
        let mut seen_ids = HashSet::new();
        let mut already_downloaded_attach = Vec::new();
        let mut to_download = Vec::new();
        let mut newly_downloading = Vec::new();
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
            if self
                .published
                .downloads
                .downloaded_track_ids
                .contains(&track.id)
            {
                already_downloaded_attach.push((track.id, col_ref));
            } else if self
                .published
                .downloads
                .downloading_track_ids
                .contains(&track.id)
            {
                self.in_flight_collection_owners
                    .entry(track.id)
                    .or_default()
                    .push(col_ref);
            } else {
                newly_downloading.push(track.id.clone());
                to_download.push((track, col_ref));
            }
        }
        if !newly_downloading.is_empty() {
            self.published.downloads.mutate(|d| {
                for tid in newly_downloading {
                    d.downloading_track_ids.insert(tid);
                }
            });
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
        if to_download.is_empty() {
            let s = sonata_runtime::i18n::strings(lang);
            self.published.status.mutate(|st| {
                st.status_line = format!("{}: {title}", s.playlist_synced_offline);
            });
            return;
        }
        if let Some(prev) = self.collection_download_tasks.remove(&norm_id) {
            prev.abort();
        }
        self.published.status.mutate(|st| {
            st.status_line =
                sonata_runtime::i18n::fmt_downloading_collection(lang, to_download.len(), &title);
        });

        let resolver = self.resolver.clone();
        let http = self.http.clone();
        let cache_db = self.cache_db.clone();
        let hifi = self.published.config.hifi_substitution;
        let limit_bytes = self.published.config.downloads_limit_bytes();
        let int_tx = self.int_tx.clone();
        let task_col_id = norm_id.clone();
        let handle = tokio::spawn(async move {
            let ctx = DownloadTrackContext {
                store: &store,
                resolver: &resolver,
                http: &http,
                cache_db: cache_db.as_ref(),
                hifi,
                limit_bytes,
                lang,
            };
            let mut saved = 0usize;
            let mut errors = 0usize;
            for (track, col_ref) in to_download {
                let track_id = track.id.clone();
                let track_title = track.title.clone();
                let res = download_track_into_store(&ctx, &track, Some(col_ref))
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
        self.published
            .downloads
            .mutate(|d| d.synced_collection_ids.remove(&norm_id));
        for owners in self.in_flight_collection_owners.values_mut() {
            owners.retain(|c| normalize_collection_ownership_id(&c.collection_id) != norm_id);
        }
        self.in_flight_collection_owners
            .retain(|_, owners| !owners.is_empty());
        if norm_id == LIKED_MUSIC_COLLECTION_ID && self.published.config.auto_download_liked {
            self.published
                .config
                .mutate(|cfg| cfg.auto_download_liked = false);
            self.save_config_async();
        }
        let Some(store) = self.download_store.clone() else {
            return;
        };
        let int_tx = self.int_tx.clone();
        let lang = self.published.config.language;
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
        if !self
            .published
            .downloads
            .synced_collection_ids
            .contains(&norm_id)
        {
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
        self.published
            .playlists
            .ytm_playlists
            .iter()
            .find(|p| p.id == LIKED_MUSIC_COLLECTION_ID)
            .map(|p| p.name.clone())
            .filter(|name| !name.trim().is_empty())
            .unwrap_or_else(|| {
                sonata_runtime::i18n::strings(self.published.config.language)
                    .liked_music
                    .to_string()
            })
    }

    pub(in crate::backend) async fn trigger_auto_download_liked_track(&mut self, track: Track) {
        if !self.published.config.auto_download_liked
            || self.published.config.personal_only_mode
            || self
                .published
                .downloads
                .downloading_track_ids
                .contains(&track.id)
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
        if !self.published.config.auto_download_liked {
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
        if !self.published.config.auto_download_liked || self.published.config.personal_only_mode {
            return;
        }
        let Some(store) = self.ensure_download_store().await else {
            return;
        };
        let lang = self.published.config.language;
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
        self.published.downloads.mutate(|d| {
            d.synced_collection_ids
                .insert(LIKED_MUSIC_COLLECTION_ID.to_string());
            for t in &tracks {
                if !d.downloaded_track_ids.contains(&t.id) {
                    d.downloading_track_ids.insert(t.id.clone());
                }
            }
        });

        let resolver = self.resolver.clone();
        let http = self.http.clone();
        let cache_db = self.cache_db.clone();
        let hifi = self.published.config.hifi_substitution;
        let limit_bytes = self.published.config.downloads_limit_bytes();
        let int_tx = self.int_tx.clone();
        tokio::spawn(async move {
            let ctx = DownloadTrackContext {
                store: &store,
                resolver: &resolver,
                http: &http,
                cache_db: cache_db.as_ref(),
                hifi,
                limit_bytes,
                lang,
            };
            let (saved, errors) = sync_liked_tracks_into_store(
                &ctx,
                &title,
                artwork_url,
                tracks,
                prune_removed,
                |track_id, track_title, result| {
                    let _ = int_tx.send(InternalEvent::TrackDownloadFinished {
                        track_id,
                        title: track_title,
                        result,
                        refresh_after: false,
                    });
                },
            )
            .await;
            let _ = int_tx.send(InternalEvent::CollectionDownloadFinished {
                collection_id: Some(LIKED_MUSIC_COLLECTION_ID.to_string()),
                title,
                saved,
                errors,
            });
        });
    }

    pub(in crate::backend) async fn trigger_auto_download_liked_sync(&mut self) {
        if !self.published.config.auto_download_liked || self.published.config.personal_only_mode {
            return;
        }
        let Some(store) = self.ensure_download_store().await else {
            return;
        };
        let lang = self.published.config.language;
        let title = self.liked_collection_title();
        let catalog = std::sync::Arc::clone(&self.catalog);
        let cache_db = self.cache_db.clone();
        let resolver = self.resolver.clone();
        let http = self.http.clone();
        let hifi = self.published.config.hifi_substitution;
        let limit_bytes = self.published.config.downloads_limit_bytes();
        let int_tx = self.int_tx.clone();
        let in_memory_vllm = self
            .published
            .detail
            .playlist_id
            .as_deref()
            .is_some_and(super::is_liked_songs_playlist_id)
            .then(|| self.published.detail.playlist_tracks.clone())
            .filter(|v| !v.is_empty());

        tokio::spawn(async move {
            let (tracks, live_ok) = fetch_liked_tracks_for_provider_sync(
                &catalog,
                cache_db.clone(),
                &title,
                in_memory_vllm,
            )
            .await;
            if tracks.is_empty() {
                return;
            }
            let artwork_url = tracks.first().and_then(|t| t.thumbnail_url.clone());
            let ctx = DownloadTrackContext {
                store: &store,
                resolver: &resolver,
                http: &http,
                cache_db: cache_db.as_ref(),
                hifi,
                limit_bytes,
                lang,
            };
            let (saved, errors) = sync_liked_tracks_into_store(
                &ctx,
                &title,
                artwork_url,
                tracks,
                live_ok,
                |track_id, track_title, result| {
                    let _ = int_tx.send(InternalEvent::TrackDownloadFinished {
                        track_id,
                        title: track_title,
                        result,
                        refresh_after: false,
                    });
                },
            )
            .await;
            let _ = int_tx.send(InternalEvent::CollectionDownloadFinished {
                collection_id: Some(LIKED_MUSIC_COLLECTION_ID.to_string()),
                title,
                saved,
                errors,
            });
        });
    }

    pub(in crate::backend) fn clear_all_downloads(&mut self) {
        let Some(store) = self.download_store.clone() else {
            return;
        };
        let int_tx = self.int_tx.clone();
        let lang = self.published.config.language;
        let s = sonata_runtime::i18n::strings(lang);
        self.published
            .status
            .mutate(|st| st.status_line = s.clearing_offline_downloads.to_string());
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
        self.published
            .config
            .mutate(|cfg| cfg.downloads_dir = normalized);
        self.save_config_async();
        let target_dir = self.published.config.effective_downloads_dir();
        let lang = self.published.config.language;
        let open_dir = target_dir.clone();
        let open_res = tokio::task::spawn_blocking(move || DownloadStore::open(&open_dir))
            .await
            .unwrap_or_else(|e| Err(anyhow::anyhow!("download store open task failed: {e}")));
        let s = sonata_runtime::i18n::strings(lang);
        match open_res {
            Ok(store) => {
                self.resolver.set_downloads_store(Some(store.clone()));
                self.download_store = Some(store);
                let _ = self
                    .win_tx
                    .send(UiWindowCmd::AllowAssetDir(target_dir.join("artwork")));
                self.published.status.mutate(|st| {
                    st.status_line = format!("{}: {}", s.downloads_dir, target_dir.display());
                });
                self.refresh_downloads();
            }
            Err(err) => {
                self.published.status.mutate(|st| {
                    st.status_line = format!("{}: {err}", s.invalid_downloads_folder);
                });
            }
        }
    }

    pub(in crate::backend) fn step_downloads_limit(&mut self, forward: bool) {
        const STEPS: &[u8] = &[0, 1, 2, 5, 10, 20, 50, 100];
        let cur = self.published.config.downloads_limit_gb;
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
        let next_gb = STEPS[next_idx];
        self.published
            .config
            .mutate(|cfg| cfg.downloads_limit_gb = next_gb);
        self.save_config_async();
        if let Some(limit) = self.published.config.downloads_limit_bytes() {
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
        let lang = self.published.config.language;
        let s = sonata_runtime::i18n::strings(lang);
        self.published.status.mutate(|st| {
            st.status_line = format!(
                "{}: {}",
                s.downloads_limit,
                AppConfig::downloads_limit_label_for(lang, next_gb)
            );
        });
    }

    pub(in crate::backend) async fn upgrade_lossy_downloads(&mut self) {
        if self.published.downloads.upgrading_downloads || self.published.config.personal_only_mode
        {
            return;
        }
        let Some(store) = self.ensure_download_store().await else {
            return;
        };
        self.published
            .downloads
            .mutate(|d| d.upgrading_downloads = true);
        self.published.status.mutate(|st| {
            st.status_line = "Checking downloads for lossless FLAC upgrades...".to_string();
        });
        let resolver = self.resolver.clone();
        let http = self.http.clone();
        let cache_db = self.cache_db.clone();
        let limit_bytes = self.published.config.downloads_limit_bytes();
        let lang = self.published.config.language;
        let int_tx = self.int_tx.clone();
        tokio::spawn(async move {
            let ctx = DownloadTrackContext {
                store: &store,
                resolver: &resolver,
                http: &http,
                cache_db: cache_db.as_ref(),
                hifi: true,
                limit_bytes,
                lang,
            };
            let report = upgrade_lossy_downloads_in_store(&ctx).await;
            let _ = int_tx.send(InternalEvent::LossyDownloadsUpgraded(report));
        });
    }
}
