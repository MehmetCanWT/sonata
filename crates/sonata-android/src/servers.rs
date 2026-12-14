//! UniFFI self-hosted music server CRUD, probing, browsing, and federated search endpoints.
//!
//! 1. **Profile Management**: list, upsert, delete, enable/disable, connection test, health probe,
//!    and speed test across `Jellyfin`, `Subsonic`, `WebDAV`, and `SMB`.
//! 2. **Browsing & Search**: server libraries, artists, albums, playlists, WebDAV folder browsing,
//!    single-server search, and concurrent cross-server search.

use crate::domain_types::{
    AndroidServerAlbum, AndroidServerHealthReport, AndroidServerLibrary, AndroidServerProfile,
    AndroidServerSearchResult, AndroidServerSpeedTestReport, AndroidWebDavListing,
};
use crate::error::SonataAndroidError;
use crate::media_types::{AndroidHomeCard, AndroidPlaylist, AndroidTrack};
use crate::SonataAndroidEngine;
use sonata_core::providers::servers::{
    encode_server_item_id, parse_server_item_id, save_server_profiles, webdav, ServerKind,
    ServerProfile,
};

#[uniffi::export(async_runtime = "tokio")]
impl SonataAndroidEngine {
    /// Lists all configured self-hosted music servers (`Jellyfin`, `Subsonic`, `WebDAV`, `SMB`).
    pub async fn list_servers(&self) -> Result<Vec<AndroidServerProfile>, SonataAndroidError> {
        let _guard = self.server_lock.lock().await;
        let profiles = self.load_servers_internal().await?;
        Ok(profiles
            .into_iter()
            .map(AndroidServerProfile::from)
            .collect())
    }

    /// Creates or updates a self-hosted music server profile and persists it with `0o600` permissions.
    pub async fn upsert_server(
        &self,
        profile: AndroidServerProfile,
    ) -> Result<Vec<AndroidServerProfile>, SonataAndroidError> {
        let mut core_profile: ServerProfile = profile.into();
        core_profile.name = core_profile.name.trim().to_string();
        core_profile.base_url = core_profile.normalized_base_url();
        if core_profile.name.is_empty() {
            return Err(SonataAndroidError::InvalidResponse {
                provider: "servers".to_string(),
                reason: "Server name must not be empty".to_string(),
            });
        }
        let has_smb_mount = core_profile.kind == ServerKind::Smb
            && core_profile
                .local_mount_path
                .as_ref()
                .is_some_and(|p| !p.as_os_str().is_empty());
        if core_profile.base_url.is_empty() && !has_smb_mount {
            return Err(SonataAndroidError::InvalidResponse {
                provider: "servers".to_string(),
                reason: "Server base URL must not be empty".to_string(),
            });
        }
        if core_profile.id.trim().is_empty() {
            core_profile.id = self.generate_server_id(core_profile.kind);
        } else {
            core_profile.id = core_profile.id.trim().to_string();
        }
        sonata_core::providers::servers::validate_server_transport(&core_profile).await?;
        core_profile = self.ensure_jellyfin_auth_if_needed(core_profile).await?;

        let _guard = self.server_lock.lock().await;
        let mut existing = self.load_servers_internal().await?;
        if let Some(pos) = existing.iter().position(|p| p.id == core_profile.id) {
            existing[pos] = core_profile;
        } else {
            existing.push(core_profile);
        }
        let paths = self.paths.clone();
        let to_save = existing.clone();
        tokio::task::spawn_blocking(move || save_server_profiles(&paths, &to_save))
            .await
            .map_err(|err| SonataAndroidError::Internal {
                reason: format!("Server config write task failed: {err}"),
            })??;
        Ok(existing
            .into_iter()
            .map(AndroidServerProfile::from)
            .collect())
    }

    /// Deletes a configured self-hosted music server profile by `server_id`.
    pub async fn delete_server(
        &self,
        server_id: String,
    ) -> Result<Vec<AndroidServerProfile>, SonataAndroidError> {
        let _guard = self.server_lock.lock().await;
        let mut existing = self.load_servers_internal().await?;
        existing.retain(|p| p.id != server_id);
        let paths = self.paths.clone();
        let to_save = existing.clone();
        tokio::task::spawn_blocking(move || save_server_profiles(&paths, &to_save))
            .await
            .map_err(|err| SonataAndroidError::Internal {
                reason: format!("Server config write task failed: {err}"),
            })??;
        Ok(existing
            .into_iter()
            .map(AndroidServerProfile::from)
            .collect())
    }

    /// Enables or disables an existing self-hosted music server profile.
    pub async fn set_server_enabled(
        &self,
        server_id: String,
        enabled: bool,
    ) -> Result<Vec<AndroidServerProfile>, SonataAndroidError> {
        let _guard = self.server_lock.lock().await;
        let mut existing = self.load_servers_internal().await?;
        let target = existing
            .iter_mut()
            .find(|p| p.id == server_id)
            .ok_or_else(|| SonataAndroidError::NotFound {
                reason: format!("Music server `{server_id}` was not found"),
            })?;
        target.enabled = enabled;
        let paths = self.paths.clone();
        let to_save = existing.clone();
        tokio::task::spawn_blocking(move || save_server_profiles(&paths, &to_save))
            .await
            .map_err(|err| SonataAndroidError::Internal {
                reason: format!("Server config write task failed: {err}"),
            })??;
        Ok(existing
            .into_iter()
            .map(AndroidServerProfile::from)
            .collect())
    }

    /// Tests connectivity and credentials against a server profile without persisting it.
    pub async fn test_server_connection(
        &self,
        profile: AndroidServerProfile,
    ) -> Result<String, SonataAndroidError> {
        let mut core_profile: ServerProfile = profile.into();
        core_profile.base_url = core_profile.normalized_base_url();
        sonata_core::providers::servers::validate_server_transport(&core_profile).await?;
        core_profile = self.ensure_jellyfin_auth_if_needed(core_profile).await?;
        let status = self.server_client().ping(&core_profile).await?;
        Ok(status)
    }

    /// Probes reachability and measures round-trip ping latency for a persisted server.
    pub async fn probe_server_health(
        &self,
        server_id: String,
    ) -> Result<AndroidServerHealthReport, SonataAndroidError> {
        let profile = self.find_server_profile(&server_id).await?;
        let report = self.server_client().probe_server_health(&profile).await;
        Ok(AndroidServerHealthReport::from(report))
    }

    /// Runs a real sample download/read throughput benchmark (`Mbps`) against a persisted server.
    pub async fn run_server_speed_test(
        &self,
        server_id: String,
    ) -> Result<AndroidServerSpeedTestReport, SonataAndroidError> {
        let profile = self.find_server_profile(&server_id).await?;
        let report = self.server_client().run_speed_test(&profile).await;
        Ok(AndroidServerSpeedTestReport::from(report))
    }

    /// Lists music libraries or top-level WebDAV folders exposed by `server_id`.
    pub async fn list_server_libraries(
        &self,
        server_id: String,
    ) -> Result<Vec<AndroidServerLibrary>, SonataAndroidError> {
        let profile = self.find_server_profile(&server_id).await?;
        let libraries = self.server_client().list_libraries(&profile).await?;
        Ok(libraries
            .into_iter()
            .map(AndroidServerLibrary::from)
            .collect())
    }

    /// Lists album artists from `server_id`, optionally filtered by `library_id`.
    pub async fn list_server_artists(
        &self,
        server_id: String,
        library_id: Option<String>,
    ) -> Result<Vec<AndroidHomeCard>, SonataAndroidError> {
        let profile = self.find_server_profile(&server_id).await?;
        let cards = self
            .server_client()
            .list_artists(&profile, library_id.as_deref())
            .await?;
        Ok(cards.into_iter().map(AndroidHomeCard::from).collect())
    }

    /// Lists albums from `server_id`, optionally filtered by `library_id` or `artist_id`.
    pub async fn list_server_albums(
        &self,
        server_id: String,
        library_id: Option<String>,
        artist_id: Option<String>,
    ) -> Result<Vec<AndroidHomeCard>, SonataAndroidError> {
        let profile = self.find_server_profile(&server_id).await?;
        let raw_artist = artist_id
            .as_deref()
            .map(|aid| parse_server_item_id(aid).map_or_else(|| aid.to_string(), |r| r.item_id));
        let cards = self
            .server_client()
            .list_albums(&profile, library_id.as_deref(), raw_artist.as_deref())
            .await?;
        Ok(cards.into_iter().map(AndroidHomeCard::from).collect())
    }

    /// Fetches album metadata and tracks for a prefixed self-hosted `album_id`.
    pub async fn get_server_album(
        &self,
        album_id: String,
    ) -> Result<AndroidServerAlbum, SonataAndroidError> {
        let (profile, _) = self.find_server_for_item(&album_id).await?;
        let detail = self.server_client().get_album(&profile, &album_id).await?;
        Ok(AndroidServerAlbum {
            id: detail.id,
            title: detail.title,
            subtitle: detail.subtitle,
            year: detail.year,
            cover_url: detail.cover_url,
            tracks: detail.tracks.into_iter().map(AndroidTrack::from).collect(),
        })
    }

    /// Lists playlists exposed by `server_id`.
    pub async fn list_server_playlists(
        &self,
        server_id: String,
    ) -> Result<Vec<AndroidPlaylist>, SonataAndroidError> {
        let profile = self.find_server_profile(&server_id).await?;
        let playlists = self.server_client().list_playlists(&profile).await?;
        Ok(playlists.into_iter().map(AndroidPlaylist::from).collect())
    }

    /// Fetches tracks for a prefixed self-hosted `playlist_id` (or WebDAV folder item ID).
    pub async fn get_server_playlist_tracks(
        &self,
        playlist_id: String,
    ) -> Result<Vec<AndroidTrack>, SonataAndroidError> {
        let (profile, _) = self.find_server_for_item(&playlist_id).await?;
        let tracks = self
            .server_client()
            .get_playlist_tracks(&profile, &playlist_id)
            .await?;
        Ok(tracks.into_iter().map(AndroidTrack::from).collect())
    }

    /// Lists immediate subfolders and audio tracks for a WebDAV folder path (`None` = root).
    pub async fn browse_webdav_folder(
        &self,
        server_id: String,
        folder_path: Option<String>,
    ) -> Result<AndroidWebDavListing, SonataAndroidError> {
        let profile = self.find_server_profile(&server_id).await?;
        if profile.kind != ServerKind::WebDav {
            return Err(SonataAndroidError::NotFound {
                reason: format!("Server `{}` is not a WebDAV server", profile.id),
            });
        }
        let target = folder_path.as_deref().map(|raw| {
            parse_server_item_id(raw)
                .filter(|item| item.kind == ServerKind::WebDav)
                .map_or_else(|| raw.to_string(), |item| item.item_id)
        });
        let listing = webdav::browse_folder_enriched(
            &profile,
            target.as_deref(),
            Some(&self.paths.cache_dir),
        )
        .await?;
        let folders = listing
            .folders
            .into_iter()
            .map(|folder| AndroidServerLibrary {
                id: encode_server_item_id(ServerKind::WebDav, &profile.id, &folder.path),
                name: folder.name,
                kind: "folder".to_string(),
            })
            .collect();
        let tracks = listing.tracks.into_iter().map(AndroidTrack::from).collect();
        Ok(AndroidWebDavListing { folders, tracks })
    }

    /// Searches a single configured self-hosted server (`server_id`).
    pub async fn search_server(
        &self,
        server_id: String,
        query: String,
        limit: u32,
    ) -> Result<AndroidServerSearchResult, SonataAndroidError> {
        let profile = self.find_server_profile(&server_id).await?;
        let res = self
            .server_client()
            .search(&profile, &query, limit as usize)
            .await?;
        Ok(AndroidServerSearchResult::from(res))
    }

    /// Searches all enabled self-hosted servers concurrently and merges results.
    pub async fn search_all_servers(
        &self,
        query: String,
        limit_per_server: u32,
    ) -> Result<AndroidServerSearchResult, SonataAndroidError> {
        let clean_query = query.trim().to_string();
        if clean_query.is_empty() {
            return Ok(AndroidServerSearchResult::default());
        }
        let profiles = self.load_servers_internal().await?;
        let enabled: Vec<ServerProfile> = profiles.into_iter().filter(|p| p.enabled).collect();
        if enabled.is_empty() {
            return Ok(AndroidServerSearchResult::default());
        }

        let client = self.server_client();
        let mut join_set = tokio::task::JoinSet::new();
        for profile in enabled {
            let client = client.clone();
            let q = clean_query.clone();
            let lim = limit_per_server as usize;
            join_set.spawn(async move { client.search(&profile, &q, lim).await });
        }

        let mut merged = AndroidServerSearchResult::default();
        while let Some(joined) = join_set.join_next().await {
            if let Ok(Ok(res)) = joined {
                merged
                    .tracks
                    .extend(res.tracks.into_iter().map(AndroidTrack::from));
                merged
                    .albums
                    .extend(res.albums.into_iter().map(AndroidHomeCard::from));
                merged
                    .artists
                    .extend(res.artists.into_iter().map(AndroidHomeCard::from));
                merged
                    .playlists
                    .extend(res.playlists.into_iter().map(AndroidHomeCard::from));
            }
        }
        Ok(merged)
    }
}
