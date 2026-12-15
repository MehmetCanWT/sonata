//! YouTube Music and personal playlist CRUD handlers for the desktop backend.
//!
//! 1. **YTM Playlists**: `create_ytm_playlist`, `edit_playlist`, `add_track_to_playlist`, `remove_track_from_playlist`, and `toggle_save_playlist`.
//! 2. **Personal Playlists**: offloads local M3U8/JSON playlist storage (`PersonalPlaylistStore`) onto blocking tasks.

use super::{
    desktop_playlist_cache_key, desktop_track_matches_provider, is_liked_songs_playlist_id,
};
use crate::backend::events::ytm_playlist_ids_match;
use crate::backend::types::{InternalEvent, NavTarget};
use crate::backend::BackendEngine;
use base64::Engine as _;
use sonata_core::playlists::{
    is_personal_track_id, PersonalPlaylistStore, PERSONAL_PLAYLIST_ID_PREFIX,
};
use sonata_core::providers::{Playlist, Track};
use std::path::PathBuf;

impl BackendEngine {
    pub(in crate::backend) fn toggle_save_playlist(
        &mut self,
        id: String,
        title: String,
        thumbnail_url: Option<String>,
        save: bool,
    ) {
        let lang = self.published.config.language;
        if self.published.config.personal_only_mode {
            let s = sonata_runtime::i18n::strings(lang);
            self.published
                .status
                .mutate(|st| st.status_line = s.personal_only_short.to_string());
            return;
        }
        let norm_target = crate::settings::normalize_collection_id(&id);
        let previous_entry = self
            .published
            .playlists
            .ytm_playlists
            .iter()
            .find(|p| crate::settings::normalize_collection_id(&p.id) == norm_target)
            .cloned();
        let source = sonata_core::providers::catalog::provider_from_catalog_id(&id)
            .unwrap_or_else(|| self.catalog.active_provider())
            .provider_source();
        let next_playlists = if save {
            if previous_entry.is_none() {
                self.published.playlists.mutate(|pl| {
                    pl.ytm_playlists.push(Playlist {
                        id: id.clone(),
                        name: title.clone(),
                        source,
                        track_count: None,
                        thumbnail_url,
                        is_owned: false,
                    });
                });
            }
            self.published.status.mutate(|st| {
                st.status_line = sonata_runtime::i18n::fmt_saved_to_library(lang, &title)
            });
            self.published.playlists.ytm_playlists.clone()
        } else {
            let has_match = self.published.playlists.ytm_playlists.iter().any(|p| {
                !(p.is_owned || crate::settings::normalize_collection_id(&p.id) != norm_target)
            });
            if has_match {
                self.published.playlists.mutate(|pl| {
                    pl.ytm_playlists.retain(|p| {
                        p.is_owned || crate::settings::normalize_collection_id(&p.id) != norm_target
                    });
                });
            }
            self.published.status.mutate(|st| {
                st.status_line = sonata_runtime::i18n::fmt_removed_from_library(lang, &title);
            });
            self.published.playlists.ytm_playlists.clone()
        };
        self.put_library_async("ytm", next_playlists);
        if !self.catalog.is_active_signed_in() {
            return;
        }
        let catalog = std::sync::Arc::clone(&self.catalog);
        let int_tx = self.int_tx.clone();
        tokio::spawn(async move {
            if let Err(e) = catalog.set_playlist_saved(&id, save).await {
                let s = sonata_runtime::i18n::strings(lang);
                let _ = int_tx.send(InternalEvent::PlaylistSaveFailed {
                    playlist_id: id,
                    revert_save: !save,
                    previous_entry,
                    error: format!("{}: {e}", s.library_sync_failed),
                });
            }
        });
    }

    pub(in crate::backend) fn delete_remote_playlist(&mut self, playlist_id: String) {
        let lang = self.published.config.language;
        let s = sonata_runtime::i18n::strings(lang);
        if self.published.config.personal_only_mode {
            self.published
                .status
                .mutate(|st| st.status_line = s.personal_only_short.to_string());
            return;
        }
        if !self.catalog.is_active_signed_in() {
            let provider_name = self.catalog.active_provider().display_name();
            self.published
                .status
                .mutate(|st| st.status_line = format!("Sign in to {provider_name} first"));
            return;
        }
        let catalog = std::sync::Arc::clone(&self.catalog);
        let int_tx = self.int_tx.clone();
        self.published
            .status
            .mutate(|st| st.status_line = "Deleting playlist...".to_string());
        tokio::spawn(async move {
            let error = catalog
                .delete_playlist(&playlist_id)
                .await
                .err()
                .map(|err| err.to_string());
            let _ = int_tx.send(InternalEvent::RemotePlaylistDeleted { playlist_id, error });
        });
    }

    pub(in crate::backend) fn create_ytm_playlist(&mut self, title: &str) {
        let trimmed = title.trim().to_string();
        if trimmed.is_empty() {
            return;
        }
        let lang = self.published.config.language;
        let s = sonata_runtime::i18n::strings(lang);
        if self.published.config.personal_only_mode {
            self.published
                .status
                .mutate(|st| st.status_line = s.personal_only_short.to_string());
            return;
        }
        if !self.catalog.is_active_signed_in() {
            let provider_name = self.catalog.active_provider().display_name();
            self.published
                .status
                .mutate(|st| st.status_line = format!("Sign in to {provider_name} first"));
            return;
        }
        let active_provider = self.catalog.active_provider();
        let catalog = std::sync::Arc::clone(&self.catalog);
        let int_tx = self.int_tx.clone();
        self.published.status.mutate(|st| {
            st.status_line = sonata_runtime::i18n::fmt_creating_playlist(lang, &trimmed);
        });
        tokio::spawn(async move {
            match catalog.create_playlist(&trimmed, "", &[]).await {
                Ok(pid) => {
                    let id = if active_provider
                        == sonata_core::providers::CatalogProvider::YouTubeMusic
                        && !pid.starts_with("VL")
                    {
                        format!("VL{pid}")
                    } else {
                        pid
                    };
                    let pl = Playlist {
                        id,
                        name: trimmed,
                        source: active_provider.provider_source(),
                        track_count: Some(0),
                        thumbnail_url: None,
                        is_owned: true,
                    };
                    let _ = int_tx.send(InternalEvent::PlaylistCreated(pl));
                }
                Err(e) => {
                    let s = sonata_runtime::i18n::strings(lang);
                    let _ = int_tx.send(InternalEvent::StatusMessage(format!(
                        "{}: {e}",
                        s.create_playlist_failed
                    )));
                }
            }
        });
    }

    #[allow(clippy::too_many_arguments)]
    pub(in crate::backend) fn edit_playlist(
        &mut self,
        playlist_id: String,
        title: Option<String>,
        description: Option<String>,
        privacy: Option<String>,
        cover_path: Option<PathBuf>,
        cover_base64: Option<String>,
        cover_mime: Option<String>,
    ) {
        if playlist_id.starts_with(PERSONAL_PLAYLIST_ID_PREFIX) {
            if let Some(new_name) = title
                .map(|s| s.trim().to_string())
                .filter(|s| !s.is_empty())
            {
                self.rename_personal_playlist(&playlist_id, &new_name);
            }
            return;
        }
        let lang = self.published.config.language;
        let s = sonata_runtime::i18n::strings(lang);
        if self.published.config.personal_only_mode {
            self.published
                .status
                .mutate(|st| st.status_line = s.personal_only_short.to_string());
            return;
        }
        if !self.catalog.is_active_signed_in() {
            let provider_name = self.catalog.active_provider().display_name();
            self.published
                .status
                .mutate(|st| st.status_line = format!("Sign in to {provider_name} first"));
            return;
        }
        let clean_title = title
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty());
        let clean_description = description.map(|d| d.trim().to_string());
        let clean_privacy = privacy
            .map(|p| p.trim().to_ascii_uppercase())
            .filter(|p| matches!(p.as_str(), "PRIVATE" | "UNLISTED" | "PUBLIC"));
        let clean_cover_b64 = cover_base64
            .map(|b| b.trim().to_string())
            .filter(|b| !b.is_empty());
        if clean_title.is_none()
            && clean_description.is_none()
            && clean_privacy.is_none()
            && clean_cover_b64.is_none()
            && cover_path.is_none()
        {
            return;
        }
        let catalog = std::sync::Arc::clone(&self.catalog);
        let cache_db = self.cache_db.clone();
        let int_tx = self.int_tx.clone();
        let provider_name = self.catalog.active_provider().display_name();
        self.published.status.mutate(|st| {
            st.status_line =
                sonata_runtime::i18n::fmt_updating_playlist_provider(lang, provider_name);
        });
        tokio::spawn(async move {
            if clean_title.is_some() || clean_description.is_some() || clean_privacy.is_some() {
                if let Err(e) = catalog
                    .edit_playlist_metadata(
                        &playlist_id,
                        clean_title.as_deref(),
                        clean_description.as_deref(),
                        clean_privacy.as_deref(),
                    )
                    .await
                {
                    let s = sonata_runtime::i18n::strings(lang);
                    let _ = int_tx.send(InternalEvent::StatusMessage(format!(
                        "{}: {e}",
                        s.rename_playlist_failed
                    )));
                    return;
                }
            }
            let mut cover_updated = false;
            if let Some(raw_b64) = clean_cover_b64 {
                let (data_mime, b64_payload) = if let Some(rest) = raw_b64.strip_prefix("data:") {
                    if let Some((meta, payload)) = rest.split_once(";base64,") {
                        (Some(meta.trim().to_string()), payload.trim())
                    } else {
                        (None, raw_b64.as_str())
                    }
                } else {
                    (None, raw_b64.as_str())
                };
                let mime = normalize_cover_mime(cover_mime.as_deref().or(data_mime.as_deref()));
                match base64::engine::general_purpose::STANDARD.decode(b64_payload) {
                    Ok(bytes) => {
                        if bytes.is_empty() || bytes.len() > 10 * 1024 * 1024 {
                            let s = sonata_runtime::i18n::strings(lang);
                            let _ = int_tx.send(InternalEvent::StatusMessage(
                                s.cover_upload_failed.to_string(),
                            ));
                            return;
                        }
                        if let Err(e) = catalog
                            .upload_playlist_cover(&playlist_id, &bytes, mime)
                            .await
                        {
                            let s = sonata_runtime::i18n::strings(lang);
                            let _ = int_tx.send(InternalEvent::StatusMessage(format!(
                                "{}: {e}",
                                s.cover_upload_failed
                            )));
                            return;
                        }
                        cover_updated = true;
                    }
                    Err(e) => {
                        let s = sonata_runtime::i18n::strings(lang);
                        let _ = int_tx.send(InternalEvent::StatusMessage(format!(
                            "{}: {e}",
                            s.cover_read_failed
                        )));
                        return;
                    }
                }
            } else if let Some(path) = cover_path {
                let mime = match path
                    .extension()
                    .and_then(|e| e.to_str())
                    .map(|e| e.to_ascii_lowercase())
                    .as_deref()
                {
                    Some("png") => "image/png",
                    Some("webp") => "image/webp",
                    _ => "image/jpeg",
                };
                match tokio::fs::read(&path).await {
                    Ok(bytes) => {
                        if let Err(e) = catalog
                            .upload_playlist_cover(&playlist_id, &bytes, mime)
                            .await
                        {
                            let s = sonata_runtime::i18n::strings(lang);
                            let _ = int_tx.send(InternalEvent::StatusMessage(format!(
                                "{}: {e}",
                                s.cover_upload_failed
                            )));
                            return;
                        }
                        cover_updated = true;
                    }
                    Err(e) => {
                        let s = sonata_runtime::i18n::strings(lang);
                        let _ = int_tx.send(InternalEvent::StatusMessage(format!(
                            "{}: {e}",
                            s.cover_read_failed
                        )));
                        return;
                    }
                }
            }
            if let Some(db) = cache_db {
                let norm_id = crate::settings::normalize_collection_id(&playlist_id);
                let cache_key = desktop_playlist_cache_key(&playlist_id);
                let is_ytm =
                    sonata_core::providers::catalog::provider_from_catalog_id(&playlist_id)
                        .is_none();
                let cache_key_vl = format!("YTM:VL{norm_id}");
                let _ = tokio::task::spawn_blocking(move || {
                    db.invalidate_playlist(Some(&cache_key));
                    if is_ytm {
                        db.invalidate_playlist(Some(&cache_key_vl));
                    }
                })
                .await;
            }
            let _ = int_tx.send(InternalEvent::PlaylistUpdated {
                playlist_id,
                title: clean_title,
                cover_updated,
            });
        });
    }

    pub(in crate::backend) fn add_track_to_playlist(
        &mut self,
        track: Track,
        playlist_id: String,
        playlist_name: String,
    ) {
        if playlist_id.starts_with(PERSONAL_PLAYLIST_ID_PREFIX) {
            self.add_track_to_personal_playlist(track, playlist_id);
            return;
        }
        let lang = self.published.config.language;
        let s = sonata_runtime::i18n::strings(lang);
        if self.published.config.personal_only_mode {
            self.published
                .status
                .mutate(|st| st.status_line = s.personal_only_short.to_string());
            return;
        }
        if is_personal_track_id(&track.id) {
            self.published.status.mutate(|st| {
                st.status_line = s.personal_tracks_only_personal_playlists.to_string();
            });
            return;
        }
        if !self.catalog.is_active_signed_in() {
            let provider_name = self.catalog.active_provider().display_name();
            self.published
                .status
                .mutate(|st| st.status_line = format!("Sign in to {provider_name} first"));
            return;
        }
        let catalog = std::sync::Arc::clone(&self.catalog);
        let cache_db = self.cache_db.clone();
        let int_tx = self.int_tx.clone();
        self.published.status.mutate(|st| {
            st.status_line =
                sonata_runtime::i18n::fmt_adding_to_playlist(lang, &track.title, &playlist_name);
        });
        tokio::spawn(async move {
            let target_provider =
                sonata_core::providers::catalog::provider_from_catalog_id(&playlist_id)
                    .unwrap_or(sonata_core::providers::CatalogProvider::YouTubeMusic);
            let vid = if desktop_track_matches_provider(&track, target_provider) {
                Some(track.id.clone())
            } else if target_provider == sonata_core::providers::CatalogProvider::YouTubeMusic {
                let q = format!("{} {}", track.artist, track.title);
                catalog
                    .search_songs(&q)
                    .await
                    .ok()
                    .and_then(|v| v.into_iter().next())
                    .map(|t| t.id)
            } else {
                None
            };
            let Some(vid) = vid else {
                let s = sonata_runtime::i18n::strings(lang);
                let msg =
                    if target_provider == sonata_core::providers::CatalogProvider::YouTubeMusic {
                        s.could_not_match_ytm.to_string()
                    } else {
                        format!(
                            "Could not match track on {}",
                            target_provider.display_name()
                        )
                    };
                let _ = int_tx.send(InternalEvent::StatusMessage(msg));
                return;
            };
            match catalog
                .add_tracks_to_playlist(&playlist_id, std::slice::from_ref(&vid))
                .await
            {
                Ok(()) => {
                    if let Some(db) = cache_db.clone() {
                        let cache_key = desktop_playlist_cache_key(&playlist_id);
                        let _ = tokio::task::spawn_blocking(move || {
                            db.invalidate_playlist(Some(&cache_key));
                        })
                        .await;
                    }
                    let _ = int_tx.send(InternalEvent::PlaylistTrackAddedToSynced {
                        playlist_id,
                        track: track.clone(),
                    });
                    let _ = int_tx.send(InternalEvent::StatusMessage(
                        sonata_runtime::i18n::fmt_added_to_playlist(
                            lang,
                            &track.title,
                            &playlist_name,
                        ),
                    ));
                }
                Err(e) => {
                    let s = sonata_runtime::i18n::strings(lang);
                    let _ = int_tx.send(InternalEvent::StatusMessage(format!(
                        "{}: {e}",
                        s.add_failed
                    )));
                }
            }
        });
    }

    pub(in crate::backend) fn remove_track_from_playlist(&mut self, idx: usize) {
        let Some(pl_id) = self.published.detail.playlist_id.clone() else {
            return;
        };
        if pl_id.starts_with(PERSONAL_PLAYLIST_ID_PREFIX) {
            self.remove_track_from_personal_playlist(&pl_id, idx);
            return;
        }
        let Some(track) = self.published.detail.playlist_tracks.get(idx).cloned() else {
            return;
        };
        if is_liked_songs_playlist_id(&pl_id) {
            self.set_track_like_status(track, false);
            return;
        }
        let lang = self.published.config.language;
        let s = sonata_runtime::i18n::strings(lang);
        if self.published.config.personal_only_mode {
            self.published
                .status
                .mutate(|st| st.status_line = s.personal_only_short.to_string());
            return;
        }
        let is_non_ytm = sonata_core::providers::is_tidal_id(&pl_id)
            || sonata_core::providers::is_qobuz_id(&pl_id)
            || sonata_core::providers::is_deezer_id(&pl_id);
        let set_vid = track.set_video_id.clone();
        if !is_non_ytm && set_vid.is_none() {
            self.published.status.mutate(|st| {
                st.status_line = s.track_missing_set_video_id_desktop.to_string();
            });
            return;
        }
        let restore_track = track.clone();
        self.published.detail.mutate(|d| {
            d.playlist_tracks.remove(idx);
        });

        let catalog = std::sync::Arc::clone(&self.catalog);
        let cache_db = self.cache_db.clone();
        let int_tx = self.int_tx.clone();
        self.published.status.mutate(|st| {
            st.status_line = sonata_runtime::i18n::fmt_removing_from_playlist(lang, &track.title);
        });
        tokio::spawn(async move {
            match catalog
                .remove_track_from_playlist(&pl_id, &track.id, set_vid.as_deref())
                .await
            {
                Ok(()) => {
                    if let Some(db) = cache_db.clone() {
                        let cache_key = desktop_playlist_cache_key(&pl_id);
                        let _ = tokio::task::spawn_blocking(move || {
                            db.invalidate_playlist(Some(&cache_key));
                        })
                        .await;
                    }
                    let _ = int_tx.send(InternalEvent::PlaylistTrackRemovedFromSynced {
                        playlist_id: pl_id,
                        track_id: track.id,
                    });
                    let _ = int_tx.send(InternalEvent::StatusMessage(
                        sonata_runtime::i18n::fmt_removed_from_playlist(lang, &track.title),
                    ));
                }
                Err(e) => {
                    let s = sonata_runtime::i18n::strings(lang);
                    let _ = int_tx.send(InternalEvent::PlaylistTrackRemoveFailed {
                        playlist_id: pl_id,
                        index: idx,
                        track: restore_track,
                        error: format!("{}: {e}", s.remove_failed),
                    });
                }
            }
        });
    }

    pub(in crate::backend) fn create_personal_playlist(&mut self, name: &str) {
        let clean = name.trim().to_string();
        if clean.is_empty() {
            return;
        }
        let paths = self.paths.clone();
        let int_tx = self.int_tx.clone();
        let lang = self.published.config.language;
        self.published.status.mutate(|st| {
            st.status_line = sonata_runtime::i18n::fmt_creating_personal_playlist(lang, &clean);
        });
        tokio::spawn(async move {
            let res = tokio::task::spawn_blocking(move || {
                let store = PersonalPlaylistStore::new(&paths);
                let created = store.create(&clean)?;
                let all = store.list()?;
                Ok::<_, sonata_core::error::CoreError>((created, all))
            })
            .await;
            match res {
                Ok(Ok((created, all))) => {
                    let _ = int_tx.send(InternalEvent::PersonalPlaylistsLoaded(all));
                    let _ = int_tx.send(InternalEvent::StatusMessage(
                        sonata_runtime::i18n::fmt_created_personal_playlist(lang, &created.name),
                    ));
                }
                Ok(Err(e)) => {
                    let s = sonata_runtime::i18n::strings(lang);
                    let _ = int_tx.send(InternalEvent::StatusMessage(format!(
                        "{}: {e}",
                        s.personal_playlist_failed
                    )));
                }
                Err(e) => {
                    let s = sonata_runtime::i18n::strings(lang);
                    let _ = int_tx.send(InternalEvent::StatusMessage(format!(
                        "{}: {e}",
                        s.personal_playlist_task_failed
                    )));
                }
            }
        });
    }

    pub(in crate::backend) fn save_queue_as_personal_playlist(&mut self, name: &str) {
        let lang = self.published.config.language;
        let (clean, tracks) = match crate::backend::validate_save_queue_as_playlist(
            &self.published.queue.queue,
            name,
            lang,
        ) {
            Ok(pair) => pair,
            Err(err_status) => {
                self.published
                    .status
                    .mutate(|st| st.status_line = err_status);
                return;
            }
        };
        let paths = self.paths.clone();
        let int_tx = self.int_tx.clone();
        self.published.status.mutate(|st| {
            st.status_line = sonata_runtime::i18n::fmt_creating_personal_playlist(lang, &clean);
        });
        tokio::spawn(async move {
            let res = tokio::task::spawn_blocking(move || {
                let store = PersonalPlaylistStore::new(&paths);
                let created = store.create_with_tracks(&clean, &tracks)?;
                let all = store.list()?;
                Ok::<_, sonata_core::error::CoreError>((created, all))
            })
            .await;
            match res {
                Ok(Ok((created, all))) => {
                    let s = sonata_runtime::i18n::strings(lang);
                    let _ = int_tx.send(InternalEvent::PersonalPlaylistsLoaded(all));
                    let _ = int_tx.send(InternalEvent::StatusMessage(format!(
                        "{}: {}",
                        s.queue_saved_as_playlist, created.name
                    )));
                }
                Ok(Err(e)) => {
                    let s = sonata_runtime::i18n::strings(lang);
                    let _ = int_tx.send(InternalEvent::StatusMessage(format!(
                        "{}: {e}",
                        s.personal_playlist_failed
                    )));
                }
                Err(e) => {
                    let s = sonata_runtime::i18n::strings(lang);
                    let _ = int_tx.send(InternalEvent::StatusMessage(format!(
                        "{}: {e}",
                        s.personal_playlist_task_failed
                    )));
                }
            }
        });
    }

    pub(in crate::backend) fn import_personal_playlist(
        &mut self,
        content: String,
        fallback_name: String,
    ) {
        let lang = self.published.config.language;
        if content.len() > sonata_core::playlists::MAX_PLAYLIST_IMPORT_BYTES {
            let s = sonata_runtime::i18n::strings(lang);
            self.published
                .status
                .mutate(|st| st.status_line = s.playlist_import_failed.to_string());
            return;
        }
        let paths = self.paths.clone();
        let int_tx = self.int_tx.clone();
        tokio::spawn(async move {
            let res = tokio::task::spawn_blocking(move || {
                let store = PersonalPlaylistStore::new(&paths);
                let created = store.import_content(&content, &fallback_name)?;
                let all = store.list()?;
                Ok::<_, sonata_core::error::CoreError>((created, all))
            })
            .await;
            match res {
                Ok(Ok((created, all))) => {
                    let s = sonata_runtime::i18n::strings(lang);
                    let _ = int_tx.send(InternalEvent::PersonalPlaylistsLoaded(all));
                    let _ = int_tx.send(InternalEvent::StatusMessage(format!(
                        "{}: {} ({})",
                        s.playlist_imported,
                        created.name,
                        created.tracks.len()
                    )));
                }
                Ok(Err(e)) => {
                    let s = sonata_runtime::i18n::strings(lang);
                    let _ = int_tx.send(InternalEvent::StatusMessage(format!(
                        "{}: {e}",
                        s.playlist_import_failed
                    )));
                }
                Err(e) => {
                    let s = sonata_runtime::i18n::strings(lang);
                    let _ = int_tx.send(InternalEvent::StatusMessage(format!(
                        "{}: {e}",
                        s.personal_playlist_task_failed
                    )));
                }
            }
        });
    }

    pub(in crate::backend) fn deduplicate_personal_playlist(&mut self, playlist_id: &str) {
        let lang = self.published.config.language;
        if !playlist_id.starts_with(PERSONAL_PLAYLIST_ID_PREFIX) {
            let s = sonata_runtime::i18n::strings(lang);
            self.published
                .status
                .mutate(|st| st.status_line = s.playlist_dedup_personal_only.to_string());
            return;
        }
        let paths = self.paths.clone();
        let pid = playlist_id.to_string();
        let int_tx = self.int_tx.clone();
        tokio::spawn(async move {
            let res = tokio::task::spawn_blocking(move || {
                let store = PersonalPlaylistStore::new(&paths);
                let (updated, removed) = store.deduplicate(&pid)?;
                let all = store.list()?;
                Ok::<_, sonata_core::error::CoreError>((updated, removed, all))
            })
            .await;
            match res {
                Ok(Ok((updated, removed, all))) => {
                    let _ = int_tx.send(InternalEvent::PersonalPlaylistsLoaded(all));
                    let _ = int_tx.send(InternalEvent::StatusMessage(
                        crate::backend::format_dedup_status(lang, &updated.name, removed),
                    ));
                }
                Ok(Err(e)) => {
                    let s = sonata_runtime::i18n::strings(lang);
                    let _ = int_tx.send(InternalEvent::StatusMessage(format!(
                        "{}: {e}",
                        s.personal_playlist_failed
                    )));
                }
                Err(e) => {
                    let s = sonata_runtime::i18n::strings(lang);
                    let _ = int_tx.send(InternalEvent::StatusMessage(format!(
                        "{}: {e}",
                        s.personal_playlist_task_failed
                    )));
                }
            }
        });
    }

    pub(in crate::backend) fn export_playlist(
        &mut self,
        name: String,
        tracks: Vec<Track>,
        format: String,
    ) {
        let lang = self.published.config.language;
        let paths = self.paths.clone();
        let export_dir = self
            .published
            .config
            .effective_downloads_dir()
            .join("playlists");
        let int_tx = self.int_tx.clone();
        tokio::spawn(async move {
            let res = tokio::task::spawn_blocking(move || {
                let store = PersonalPlaylistStore::new(&paths);
                store.export_to_file(&name, &tracks, &format, &export_dir)
            })
            .await;
            match res {
                Ok(Ok(path)) => {
                    let s = sonata_runtime::i18n::strings(lang);
                    let _ = int_tx.send(InternalEvent::StatusMessage(format!(
                        "{}: {}",
                        s.playlist_exported,
                        path.display()
                    )));
                }
                Ok(Err(e)) => {
                    let s = sonata_runtime::i18n::strings(lang);
                    let _ = int_tx.send(InternalEvent::StatusMessage(format!(
                        "{}: {e}",
                        s.personal_playlist_failed
                    )));
                }
                Err(e) => {
                    let s = sonata_runtime::i18n::strings(lang);
                    let _ = int_tx.send(InternalEvent::StatusMessage(format!(
                        "{}: {e}",
                        s.personal_playlist_task_failed
                    )));
                }
            }
        });
    }

    pub(in crate::backend) fn rename_personal_playlist(&mut self, playlist_id: &str, name: &str) {
        let clean = name.trim().to_string();
        if clean.is_empty() {
            return;
        }
        let paths = self.paths.clone();
        let pid = playlist_id.to_string();
        let int_tx = self.int_tx.clone();
        let lang = self.published.config.language;
        tokio::spawn(async move {
            let res = tokio::task::spawn_blocking(move || {
                let store = PersonalPlaylistStore::new(&paths);
                let updated = store.rename(&pid, &clean)?;
                let all = store.list()?;
                Ok::<_, sonata_core::error::CoreError>((updated, all))
            })
            .await;
            if let Ok(Ok((updated, all))) = res {
                let _ = int_tx.send(InternalEvent::PersonalPlaylistsLoaded(all));
                let _ = int_tx.send(InternalEvent::StatusMessage(
                    sonata_runtime::i18n::fmt_renamed_personal_playlist(lang, &updated.name),
                ));
            }
        });
    }

    pub(in crate::backend) fn delete_personal_playlist(&mut self, playlist_id: &str) {
        let paths = self.paths.clone();
        let pid = playlist_id.to_string();
        let int_tx = self.int_tx.clone();
        let lang = self.published.config.language;
        if self.published.detail.playlist_id.as_deref() == Some(playlist_id) {
            self.published
                .status
                .mutate(|st| st.active_nav = NavTarget::Library);
            self.published.detail.mutate(|d| {
                d.playlist_id = None;
                d.playlist_tracks.clear();
            });
        }
        tokio::spawn(async move {
            let res = tokio::task::spawn_blocking(move || {
                let store = PersonalPlaylistStore::new(&paths);
                let removed = store.delete(&pid)?;
                let all = store.list()?;
                Ok::<_, sonata_core::error::CoreError>((removed, all))
            })
            .await;
            if let Ok(Ok((removed, all))) = res {
                let _ = int_tx.send(InternalEvent::PersonalPlaylistsLoaded(all));
                if removed {
                    let s = sonata_runtime::i18n::strings(lang);
                    let _ = int_tx.send(InternalEvent::StatusMessage(
                        s.deleted_personal_playlist.to_string(),
                    ));
                }
            }
        });
    }

    pub(in crate::backend) fn add_track_to_personal_playlist(
        &mut self,
        track: Track,
        playlist_id: String,
    ) {
        let paths = self.paths.clone();
        let int_tx = self.int_tx.clone();
        let title = track.title.clone();
        let lang = self.published.config.language;
        let pid = playlist_id.clone();
        let added_track = track.clone();
        tokio::spawn(async move {
            let res = tokio::task::spawn_blocking(move || {
                let store = PersonalPlaylistStore::new(&paths);
                let updated = store.add_track(&playlist_id, track)?;
                let all = store.list()?;
                Ok::<_, sonata_core::error::CoreError>((updated, all))
            })
            .await;
            match res {
                Ok(Ok((updated, all))) => {
                    let _ = int_tx.send(InternalEvent::PersonalPlaylistsLoaded(all));
                    let _ = int_tx.send(InternalEvent::PlaylistTrackAddedToSynced {
                        playlist_id: pid,
                        track: added_track,
                    });
                    let _ = int_tx.send(InternalEvent::StatusMessage(
                        sonata_runtime::i18n::fmt_added_to_playlist(lang, &title, &updated.name),
                    ));
                }
                Ok(Err(e)) => {
                    let s = sonata_runtime::i18n::strings(lang);
                    let _ = int_tx.send(InternalEvent::StatusMessage(format!(
                        "{}: {e}",
                        s.personal_playlist_add_failed
                    )));
                }
                Err(e) => {
                    let s = sonata_runtime::i18n::strings(lang);
                    let _ = int_tx.send(InternalEvent::StatusMessage(format!(
                        "{}: {e}",
                        s.personal_playlist_task_failed
                    )));
                }
            }
        });
    }

    pub(in crate::backend) fn remove_track_from_personal_playlist(
        &mut self,
        playlist_id: &str,
        index: usize,
    ) {
        let Some(track) = self
            .published
            .playlists
            .personal_playlists
            .iter()
            .find(|p| p.id == playlist_id)
            .and_then(|p| p.tracks.get(index))
            .cloned()
        else {
            return;
        };
        let paths = self.paths.clone();
        let pid = playlist_id.to_string();
        let track_id_removed = track.id.clone();
        let int_tx = self.int_tx.clone();
        tokio::spawn(async move {
            let pid_inner = pid.clone();
            let res = tokio::task::spawn_blocking(move || {
                let store = PersonalPlaylistStore::new(&paths);
                store.remove_track(&pid_inner, &track.id)?;
                store.list()
            })
            .await;
            if let Ok(Ok(all)) = res {
                let _ = int_tx.send(InternalEvent::PersonalPlaylistsLoaded(all));
                let _ = int_tx.send(InternalEvent::PlaylistTrackRemovedFromSynced {
                    playlist_id: pid,
                    track_id: track_id_removed,
                });
            }
        });
    }

    pub(in crate::backend) fn reorder_playlist_track(
        &mut self,
        playlist_id: &str,
        from_index: usize,
        to_index: usize,
    ) {
        if playlist_id.starts_with(PERSONAL_PLAYLIST_ID_PREFIX) {
            self.reorder_personal_playlist_track(playlist_id, from_index, to_index);
            return;
        }
        let lang = self.published.config.language;
        let s = sonata_runtime::i18n::strings(lang);
        if self.published.config.personal_only_mode {
            self.published
                .status
                .mutate(|st| st.status_line = s.personal_only_short.to_string());
            return;
        }
        if sonata_core::providers::is_tidal_id(playlist_id)
            || sonata_core::providers::is_qobuz_id(playlist_id)
            || sonata_core::providers::is_deezer_id(playlist_id)
        {
            let provider_name = self.catalog.active_provider().display_name();
            self.published.status.mutate(|st| {
                st.status_line =
                    format!("Reordering tracks is not supported on {provider_name} playlists")
            });
            return;
        }
        if !self
            .catalog
            .is_provider_enabled(sonata_core::providers::CatalogProvider::YouTubeMusic)
        {
            self.published
                .status
                .mutate(|st| st.status_line = s.sign_in_ytm_edit_playlists.to_string());
            return;
        }
        if is_liked_songs_playlist_id(playlist_id) {
            return;
        }
        if !self
            .published
            .detail
            .playlist_id
            .as_deref()
            .is_some_and(|open| ytm_playlist_ids_match(open, playlist_id))
        {
            return;
        }
        let len = self.published.detail.playlist_tracks.len();
        if from_index >= len || to_index >= len || from_index == to_index {
            return;
        }
        let Some(moved_set_video_id) = self.published.detail.playlist_tracks[from_index]
            .set_video_id
            .clone()
        else {
            self.published.status.mutate(|st| {
                st.status_line = s.track_missing_set_video_id_desktop.to_string();
            });
            return;
        };
        let successor_set_video_id = if to_index + 1 < len {
            let succ_orig_idx = if from_index < to_index {
                to_index + 1
            } else {
                to_index
            };
            let succ = self.published.detail.playlist_tracks[succ_orig_idx]
                .set_video_id
                .clone();
            if succ.is_none() {
                self.published.status.mutate(|st| {
                    st.status_line = s.track_missing_set_video_id_desktop.to_string();
                });
                return;
            }
            succ
        } else {
            None
        };
        let previous_tracks = self.published.detail.mutate(|d| {
            let prev = d.playlist_tracks.clone();
            let moved = d.playlist_tracks.remove(from_index);
            d.playlist_tracks.insert(to_index, moved);
            prev
        });
        let provider_name = self.catalog.active_provider().display_name();
        self.published.status.mutate(|st| {
            st.status_line =
                sonata_runtime::i18n::fmt_reordering_playlist_provider(lang, provider_name);
        });

        let ytm = self.catalog.ytm();
        let cache_db = self.cache_db.clone();
        let int_tx = self.int_tx.clone();
        let pl_id = self
            .published
            .detail
            .playlist_id
            .clone()
            .unwrap_or_else(|| playlist_id.to_string());
        tokio::spawn(async move {
            match ytm
                .move_playlist_track(
                    &pl_id,
                    &moved_set_video_id,
                    successor_set_video_id.as_deref(),
                )
                .await
            {
                Ok(()) => {
                    if let Some(db) = cache_db {
                        let norm_id = crate::settings::normalize_collection_id(&pl_id);
                        let cache_key = desktop_playlist_cache_key(&pl_id);
                        let is_ytm =
                            sonata_core::providers::catalog::provider_from_catalog_id(&pl_id)
                                .is_none();
                        let cache_key_vl = format!("YTM:VL{norm_id}");
                        let _ = tokio::task::spawn_blocking(move || {
                            db.invalidate_playlist(Some(&cache_key));
                            if is_ytm {
                                db.invalidate_playlist(Some(&cache_key_vl));
                            }
                        })
                        .await;
                    }
                    let _ = int_tx.send(InternalEvent::StatusMessage(
                        sonata_runtime::i18n::fmt_playlist_order_updated_provider(
                            lang,
                            provider_name,
                        ),
                    ));
                }
                Err(e) => {
                    let s = sonata_runtime::i18n::strings(lang);
                    let _ = int_tx.send(InternalEvent::PlaylistTrackReorderFailed {
                        playlist_id: pl_id,
                        previous_tracks,
                        error: format!("{}: {e}", s.playlist_reorder_failed),
                    });
                }
            }
        });
    }

    pub(in crate::backend) fn reorder_personal_playlist_track(
        &mut self,
        playlist_id: &str,
        from_index: usize,
        to_index: usize,
    ) {
        let can_reorder = self
            .published
            .playlists
            .personal_playlists
            .iter()
            .find(|p| p.id == playlist_id)
            .is_some_and(|p| {
                let len = p.tracks.len();
                from_index < len && to_index < len && from_index != to_index
            });
        if !can_reorder {
            return;
        }
        let updated_tracks = self.published.playlists.mutate(|pl| {
            let target = pl
                .personal_playlists
                .iter_mut()
                .find(|p| p.id == playlist_id)
                .expect("checked above");
            let moved = target.tracks.remove(from_index);
            target.tracks.insert(to_index, moved);
            target.tracks.clone()
        });
        if self.published.detail.playlist_id.as_deref() == Some(playlist_id) {
            self.published
                .detail
                .mutate(|d| d.playlist_tracks = updated_tracks);
        }
        let paths = self.paths.clone();
        let pid = playlist_id.to_string();
        let int_tx = self.int_tx.clone();
        let lang = self.published.config.language;
        tokio::spawn(async move {
            let res = tokio::task::spawn_blocking(move || {
                let store = PersonalPlaylistStore::new(&paths);
                store.reorder_track(&pid, from_index, to_index)?;
                store.list()
            })
            .await;
            match res {
                Ok(Ok(all)) => {
                    let _ = int_tx.send(InternalEvent::PersonalPlaylistsLoaded(all));
                }
                Ok(Err(e)) => {
                    let s = sonata_runtime::i18n::strings(lang);
                    let _ = int_tx.send(InternalEvent::StatusMessage(format!(
                        "{}: {e}",
                        s.personal_playlist_failed
                    )));
                }
                Err(e) => {
                    let s = sonata_runtime::i18n::strings(lang);
                    let _ = int_tx.send(InternalEvent::StatusMessage(format!(
                        "{}: {e}",
                        s.personal_playlist_task_failed
                    )));
                }
            }
        });
    }
}

fn normalize_cover_mime(raw: Option<&str>) -> &'static str {
    match raw.map(str::trim).map(str::to_ascii_lowercase).as_deref() {
        Some("image/png") => "image/png",
        Some("image/webp") => "image/webp",
        _ => "image/jpeg",
    }
}
