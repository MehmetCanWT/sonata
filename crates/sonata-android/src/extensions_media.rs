//! UniFFI typed extensions management, session maintenance, updates, JioSaavn streams, and motion artwork endpoints.
//!
//! 1. **Typed Extensions Bridge**: registry/plugin install, config/priority/action execution,
//!    verification/grant flows, session maintenance, search, and logs.
//! 2. **Auxiliary Media & Maintenance**: lyrics cache clearing, GitHub update checks, JioSaavn
//!    search/resolution/upgrades, and animated motion media resolution.

use crate::error::SonataAndroidError;
use crate::extensions_types::{
    settings_entries_to_map, AndroidExtensionActionResult, AndroidExtensionCatalog,
    AndroidExtensionLogEntry, AndroidExtensionMaintenanceReport, AndroidExtensionRoleKind,
    AndroidExtensionRoles, AndroidExtensionSettingEntry, AndroidExtensionsSnapshot,
    AndroidInstalledExtension, AndroidPendingExtensionVerification,
};
use crate::media_types::{
    AndroidJioSaavnStream, AndroidMotionMedia, AndroidTrack, AndroidUpdateInfo,
};
use crate::{run_blocking, SonataAndroidEngine};
use sonata_core::providers::jiosaavn;
use sonata_core::providers::Track;

#[uniffi::export(async_runtime = "tokio")]
impl SonataAndroidEngine {
    /// Returns a typed snapshot of user-added registries, installed extensions, and priority lists.
    pub async fn extensions_snapshot(
        &self,
    ) -> Result<AndroidExtensionsSnapshot, SonataAndroidError> {
        let mgr = self.extensions.clone();
        run_blocking("extensions_snapshot", move || {
            Ok::<_, SonataAndroidError>(mgr.snapshot().into())
        })
        .await
    }

    /// Adds a user-supplied HTTPS `registry.json` URL and returns its filtered JS catalog.
    pub async fn extensions_add_registry(
        &self,
        url: String,
        name: Option<String>,
    ) -> Result<AndroidExtensionCatalog, SonataAndroidError> {
        let doc = self.extensions.add_registry(&url, name).await?;
        Ok(doc.into())
    }

    /// Removes a saved registry URL and returns the updated snapshot.
    pub async fn extensions_remove_registry(
        &self,
        url: String,
    ) -> Result<AndroidExtensionsSnapshot, SonataAndroidError> {
        let mgr = self.extensions.clone();
        run_blocking("extensions_remove_registry", move || {
            mgr.remove_registry(&url)?;
            Ok::<_, anyhow::Error>(mgr.snapshot().into())
        })
        .await
    }

    /// Fetches a registry catalog without modifying saved registries.
    pub async fn extensions_fetch_registry(
        &self,
        url: String,
    ) -> Result<AndroidExtensionCatalog, SonataAndroidError> {
        let doc = self.extensions.fetch_registry(&url).await?;
        Ok(doc.into())
    }

    /// Installs or updates an extension package from a registry URL + ID (SHA-256 verified).
    pub async fn extensions_install_from_registry(
        &self,
        registry_url: String,
        ext_id: String,
    ) -> Result<AndroidInstalledExtension, SonataAndroidError> {
        let installed = self
            .extensions
            .install_from_registry(&registry_url, &ext_id)
            .await?;
        Ok(installed.into())
    }

    /// Installs or updates an extension package from raw archive bytes picked by the user.
    pub async fn extensions_install_from_bytes(
        &self,
        bytes: Vec<u8>,
    ) -> Result<AndroidInstalledExtension, SonataAndroidError> {
        let mgr = self.extensions.clone();
        run_blocking("extensions_install_bytes", move || {
            Ok::<_, anyhow::Error>(mgr.install_from_sflx_bytes(&bytes)?.into())
        })
        .await
    }

    /// Uninstalls an extension and returns the updated snapshot.
    pub async fn extensions_uninstall(
        &self,
        ext_id: String,
    ) -> Result<AndroidExtensionsSnapshot, SonataAndroidError> {
        let mgr = self.extensions.clone();
        run_blocking("extensions_uninstall", move || {
            mgr.uninstall(&ext_id)?;
            Ok::<_, anyhow::Error>(mgr.snapshot().into())
        })
        .await
    }

    /// Updates enablement, per-capability roles, quality selection, and typed settings patch.
    pub async fn extensions_update_config(
        &self,
        ext_id: String,
        enabled: bool,
        roles: AndroidExtensionRoles,
        selected_quality: Option<String>,
        settings: Vec<AndroidExtensionSettingEntry>,
    ) -> Result<AndroidInstalledExtension, SonataAndroidError> {
        let mgr = self.extensions.clone();
        run_blocking("extensions_update_config", move || {
            let updated = mgr.update_config(
                &ext_id,
                enabled,
                roles.into(),
                selected_quality,
                settings_entries_to_map(settings),
            )?;
            Ok::<_, anyhow::Error>(updated.into())
        })
        .await
    }

    /// Updates priority order for `Metadata`, `Stream`, or `Lyrics` role.
    pub async fn extensions_set_priority(
        &self,
        kind: AndroidExtensionRoleKind,
        ordered_ids: Vec<String>,
    ) -> Result<AndroidExtensionsSnapshot, SonataAndroidError> {
        let mgr = self.extensions.clone();
        run_blocking("extensions_set_priority", move || {
            mgr.set_priority(kind.into(), ordered_ids)?;
            Ok::<_, anyhow::Error>(mgr.snapshot().into())
        })
        .await
    }

    /// Toggles opt-in local network access for extensions (RFC1918/localhost).
    pub async fn extensions_set_allow_local_network(
        &self,
        allow: bool,
    ) -> Result<AndroidExtensionsSnapshot, SonataAndroidError> {
        let mgr = self.extensions.clone();
        run_blocking("extensions_allow_local_network", move || {
            mgr.set_allow_local_network(allow)?;
            Ok::<_, anyhow::Error>(mgr.snapshot().into())
        })
        .await
    }

    /// Runs a custom action button exported by an extension (e.g. `testConnection`).
    pub async fn extensions_run_action(
        &self,
        ext_id: String,
        action: String,
    ) -> Result<AndroidExtensionActionResult, SonataAndroidError> {
        let val = self.extensions.run_action(&ext_id, &action).await?;
        Ok(val.into())
    }

    /// Searches an enabled metadata extension and returns playable `AndroidTrack` results.
    pub async fn extensions_search(
        &self,
        ext_id: String,
        query: String,
        filter: Option<String>,
        limit: u32,
    ) -> Result<Vec<AndroidTrack>, SonataAndroidError> {
        let res = self
            .extensions
            .search(&ext_id, &query, filter.as_deref(), limit as usize)
            .await?;
        Ok(res.tracks.into_iter().map(AndroidTrack::from).collect())
    }

    /// Starts signed-session bootstrap for `ext_id`, returning a pending challenge if verification is needed.
    pub async fn extensions_start_verification(
        &self,
        ext_id: String,
    ) -> Result<Option<AndroidPendingExtensionVerification>, SonataAndroidError> {
        let pending = self.extensions.start_session_verification(&ext_id).await?;
        Ok(pending.map(Into::into))
    }

    /// Returns any active pending verification challenge (for `ext_id` or latest).
    pub async fn extensions_pending_verification(
        &self,
        ext_id: Option<String>,
    ) -> Result<Option<AndroidPendingExtensionVerification>, SonataAndroidError> {
        let mgr = self.extensions.clone();
        run_blocking("extensions_pending_verification", move || {
            Ok::<_, SonataAndroidError>(mgr.pending_verification(ext_id.as_deref()).map(Into::into))
        })
        .await
    }

    /// Exchanges a completed verification grant (token or callback URL) and returns updated snapshot.
    pub async fn extensions_complete_grant(
        &self,
        ext_id: String,
        grant_or_url: String,
    ) -> Result<AndroidExtensionsSnapshot, SonataAndroidError> {
        self.extensions
            .complete_session_grant(&ext_id, &grant_or_url)
            .await?;
        let mgr = self.extensions.clone();
        run_blocking("extensions_complete_grant_snapshot", move || {
            Ok::<_, SonataAndroidError>(mgr.snapshot().into())
        })
        .await
    }

    /// Clears stored signed-session credentials for `ext_id` and returns updated snapshot.
    pub async fn extensions_clear_session(
        &self,
        ext_id: String,
    ) -> Result<AndroidExtensionsSnapshot, SonataAndroidError> {
        let mgr = self.extensions.clone();
        run_blocking("extensions_clear_session", move || {
            mgr.clear_session(&ext_id)?;
            Ok::<_, anyhow::Error>(mgr.snapshot().into())
        })
        .await
    }

    /// Runs a foreground or background signed-session maintenance pass across enabled extensions.
    pub async fn extensions_maintain_sessions(
        &self,
        allow_interactive: bool,
        can_offer_interactive: bool,
    ) -> Result<AndroidExtensionMaintenanceReport, SonataAndroidError> {
        Ok(self
            .extensions
            .maintain_sessions(allow_interactive, can_offer_interactive)
            .await
            .into())
    }

    /// Returns recent secret-redacted extension diagnostic logs.
    pub async fn extensions_logs(
        &self,
    ) -> Result<Vec<AndroidExtensionLogEntry>, SonataAndroidError> {
        let mgr = self.extensions.clone();
        run_blocking("extensions_logs", move || {
            Ok::<_, SonataAndroidError>(mgr.recent_logs().into_iter().map(Into::into).collect())
        })
        .await
    }

    /// Clears the in-memory extension diagnostic log buffer.
    pub async fn extensions_clear_logs(&self) {
        self.extensions.clear_logs();
    }

    /// Clears persisted lyrics from SQLite enrichment and on-disk `.lrc`/`.txt` cache files.
    pub async fn clear_lyrics_cache(&self) {
        let cache_db = self.cache_db.clone();
        let lyrics_dir = self.paths.lyrics_cache_dir();
        let _ = tokio::task::spawn_blocking(move || {
            if let Some(ref db) = cache_db {
                db.clear_lyrics_cache();
            } else {
                let _ = std::fs::remove_dir_all(lyrics_dir);
            }
        })
        .await;
    }

    /// Checks GitHub Releases for a newer Sonata Android APK release.
    pub async fn check_for_updates(&self) -> Result<AndroidUpdateInfo, SonataAndroidError> {
        let http = self.http.clone();
        let res = sonata_core::updater::check_for_updates_for(
            &http,
            sonata_core::updater::UpdateTarget::Android,
            sonata_core::updater::CURRENT_VERSION,
        )
        .await?;
        Ok(res.into())
    }

    /// Checks GitHub Releases for a newer Sonata Android APK release against an explicit installed versionName.
    pub async fn check_for_updates_for_version(
        &self,
        current_version: String,
    ) -> Result<AndroidUpdateInfo, SonataAndroidError> {
        let http = self.http.clone();
        let res = sonata_core::updater::check_for_updates_for(
            &http,
            sonata_core::updater::UpdateTarget::Android,
            &current_version,
        )
        .await?;
        Ok(res.into())
    }

    /// Searches JioSaavn catalog using the shared Rust provider parser and YTM attribution.
    pub async fn search_jiosaavn(
        &self,
        query: String,
        limit: u32,
    ) -> Result<Vec<AndroidTrack>, SonataAndroidError> {
        let http = self.http.clone();
        let tracks = jiosaavn::search_tracks_typed(&http, &query, limit as usize).await?;
        Ok(tracks.into_iter().map(AndroidTrack::from).collect())
    }

    /// Resolves a direct `jiosaavn:<id>` track stream via shared Rust DES-ECB decryption.
    pub async fn resolve_jiosaavn_by_id(
        &self,
        raw_id: String,
    ) -> Result<Option<AndroidJioSaavnStream>, SonataAndroidError> {
        let http = self.http.clone();
        let resolved = jiosaavn::resolve_by_id_typed(&http, &raw_id).await?;
        Ok(resolved.map(AndroidJioSaavnStream::from))
    }

    /// Searches JioSaavn for a strict metadata match whose verified bitrate beats `current_bitrate_kbps`.
    pub async fn find_jiosaavn_upgrade(
        &self,
        track: AndroidTrack,
        current_bitrate_kbps: u32,
    ) -> Result<Option<AndroidJioSaavnStream>, SonataAndroidError> {
        let http = self.http.clone();
        let core_track = Track::from(track);
        let resolved =
            jiosaavn::find_higher_quality_stream_typed(&http, &core_track, current_bitrate_kbps)
                .await?;
        Ok(resolved.map(AndroidJioSaavnStream::from))
    }

    /// Discovers platform-neutral animated album artwork across Apple Music, Tidal, and Community Canvas.
    /// Uses persistent `sonata_cache.db` `motion_cache` (6h positive TTL, 30m negative TTL).
    pub async fn resolve_motion_media(
        &self,
        track: AndroidTrack,
        storefront: Option<String>,
        country_code: Option<String>,
    ) -> Result<Option<AndroidMotionMedia>, SonataAndroidError> {
        const MOTION_POSITIVE_TTL_SECS: u64 = 6 * 60 * 60;
        const MOTION_NEGATIVE_TTL_SECS: u64 = 30 * 60;
        let http = self.http.clone();
        let core_track = Track::from(track);
        let cache_key = format!(
            "{}:{}",
            sonata_core::media::motion_cache_key_hex(&core_track),
            storefront.as_deref().unwrap_or("us").to_ascii_lowercase()
        );
        if let Some(ref db) = self.cache_db {
            let db_clone = db.clone();
            let key_clone = cache_key.clone();
            if let Ok(Some(cached)) =
                tokio::task::spawn_blocking(move || db_clone.get_motion_cache(&key_clone)).await
            {
                return Ok(cached.map(AndroidMotionMedia::from));
            }
        }
        let found = sonata_core::motion::resolve_motion_media(
            &http,
            &core_track,
            storefront.as_deref(),
            country_code.as_deref(),
        )
        .await;
        if let Some(ref db) = self.cache_db {
            let db_clone = db.clone();
            let found_clone = found.clone();
            let ttl = if found_clone.is_some() {
                MOTION_POSITIVE_TTL_SECS
            } else {
                MOTION_NEGATIVE_TTL_SECS
            };
            let _ = tokio::task::spawn_blocking(move || {
                db_clone.set_motion_cache(&cache_key, found_clone.as_ref(), ttl);
            })
            .await;
        }
        Ok(found.map(AndroidMotionMedia::from))
    }

    /// Resolves a missing or broken static track cover across Deezer, iTunes, and MusicBrainz/CAA.
    pub async fn resolve_fallback_artwork_url(&self, track: AndroidTrack) -> Option<String> {
        let http = self.http.clone();
        let core_track = Track::from(track);
        sonata_core::media::resolve_fallback_artwork_url(&http, self.cache_db.as_ref(), &core_track)
            .await
            .map(|(url, _source)| url)
    }
}
