//! UniFFI extensions management, updates, JioSaavn streams, and motion artwork endpoints.
//!
//! 1. **Extensions JSON Bridge**: registry/plugin install, config/priority/action execution,
//!    verification/grant flows, search, and logs.
//! 2. **Auxiliary Media & Maintenance**: lyrics cache clearing, GitHub update checks, JioSaavn
//!    search/resolution/upgrades, and animated motion media resolution.

use crate::error::SonataAndroidError;
use crate::media_types::{
    AndroidJioSaavnStream, AndroidMotionMedia, AndroidTrack, AndroidUpdateInfo,
};
use crate::{run_blocking, SonataAndroidEngine};
use sonata_core::extensions::store::ExtensionRoleConfig;
use sonata_core::extensions::ExtensionRoleKind;
use sonata_core::providers::jiosaavn;
use sonata_core::providers::Track;

#[uniffi::export(async_runtime = "tokio")]
impl SonataAndroidEngine {
    /// Returns JSON snapshot of user-added registries, installed extensions, and priority lists.
    pub async fn extensions_snapshot_json(&self) -> Result<String, SonataAndroidError> {
        let mgr = self.extensions.clone();
        run_blocking("extensions_snapshot", move || {
            serde_json::to_string(&mgr.snapshot()).map_err(|e| SonataAndroidError::Internal {
                reason: e.to_string(),
            })
        })
        .await
    }

    /// Adds a user-supplied HTTPS `registry.json` URL and returns its filtered JS catalog as JSON.
    pub async fn extensions_add_registry_json(
        &self,
        url: String,
        name: Option<String>,
    ) -> Result<String, SonataAndroidError> {
        let doc = self.extensions.add_registry(&url, name).await?;
        serde_json::to_string(&doc).map_err(|e| SonataAndroidError::Internal {
            reason: e.to_string(),
        })
    }

    /// Removes a saved registry URL and returns the updated snapshot JSON.
    pub async fn extensions_remove_registry_json(
        &self,
        url: String,
    ) -> Result<String, SonataAndroidError> {
        let mgr = self.extensions.clone();
        run_blocking("extensions_remove_registry", move || {
            mgr.remove_registry(&url)?;
            serde_json::to_string(&mgr.snapshot()).map_err(|e| anyhow::anyhow!(e))
        })
        .await
    }

    /// Fetches a registry catalog JSON without modifying saved registries.
    pub async fn extensions_fetch_registry_json(
        &self,
        url: String,
    ) -> Result<String, SonataAndroidError> {
        let doc = self.extensions.fetch_registry(&url).await?;
        serde_json::to_string(&doc).map_err(|e| SonataAndroidError::Internal {
            reason: e.to_string(),
        })
    }

    /// Installs or updates an extension package from a registry URL + ID (SHA-256 verified).
    pub async fn extensions_install_from_registry_json(
        &self,
        registry_url: String,
        ext_id: String,
    ) -> Result<String, SonataAndroidError> {
        let installed = self
            .extensions
            .install_from_registry(&registry_url, &ext_id)
            .await?;
        serde_json::to_string(&installed).map_err(|e| SonataAndroidError::Internal {
            reason: e.to_string(),
        })
    }

    /// Installs or updates an extension package from raw archive bytes picked by the user.
    pub async fn extensions_install_from_bytes_json(
        &self,
        bytes: Vec<u8>,
    ) -> Result<String, SonataAndroidError> {
        let mgr = self.extensions.clone();
        run_blocking("extensions_install_bytes", move || {
            let installed = mgr.install_from_sflx_bytes(&bytes)?;
            serde_json::to_string(&installed).map_err(|e| anyhow::anyhow!(e))
        })
        .await
    }

    /// Uninstalls an extension and returns the updated snapshot JSON.
    pub async fn extensions_uninstall_json(
        &self,
        ext_id: String,
    ) -> Result<String, SonataAndroidError> {
        let mgr = self.extensions.clone();
        run_blocking("extensions_uninstall", move || {
            mgr.uninstall(&ext_id)?;
            serde_json::to_string(&mgr.snapshot()).map_err(|e| anyhow::anyhow!(e))
        })
        .await
    }

    /// Updates enablement, per-capability roles JSON, quality selection, and settings patch JSON.
    pub async fn extensions_update_config_json(
        &self,
        ext_id: String,
        enabled: bool,
        roles_json: String,
        selected_quality: Option<String>,
        settings_json: String,
    ) -> Result<String, SonataAndroidError> {
        let mgr = self.extensions.clone();
        run_blocking("extensions_update_config", move || {
            let roles: ExtensionRoleConfig = serde_json::from_str(&roles_json)
                .map_err(|e| anyhow::anyhow!("invalid roles JSON: {e}"))?;
            let settings: std::collections::HashMap<String, serde_json::Value> =
                if settings_json.trim().is_empty() {
                    std::collections::HashMap::new()
                } else {
                    serde_json::from_str(&settings_json)
                        .map_err(|e| anyhow::anyhow!("invalid settings JSON: {e}"))?
                };
            let updated = mgr.update_config(&ext_id, enabled, roles, selected_quality, settings)?;
            serde_json::to_string(&updated).map_err(|e| anyhow::anyhow!(e))
        })
        .await
    }

    /// Updates priority order for `"metadata"`, `"stream"`, or `"lyrics"` role.
    pub async fn extensions_set_priority_json(
        &self,
        kind: String,
        ordered_ids: Vec<String>,
    ) -> Result<String, SonataAndroidError> {
        let mgr = self.extensions.clone();
        run_blocking("extensions_set_priority", move || {
            let role_kind = match kind.to_ascii_lowercase().as_str() {
                "metadata" => ExtensionRoleKind::Metadata,
                "lyrics" => ExtensionRoleKind::Lyrics,
                _ => ExtensionRoleKind::Stream,
            };
            mgr.set_priority(role_kind, ordered_ids)?;
            serde_json::to_string(&mgr.snapshot()).map_err(|e| anyhow::anyhow!(e))
        })
        .await
    }

    /// Toggles opt-in local network access for extensions (RFC1918/localhost).
    pub async fn extensions_set_allow_local_network_json(
        &self,
        allow: bool,
    ) -> Result<String, SonataAndroidError> {
        let mgr = self.extensions.clone();
        run_blocking("extensions_allow_local_network", move || {
            mgr.set_allow_local_network(allow)?;
            serde_json::to_string(&mgr.snapshot()).map_err(|e| anyhow::anyhow!(e))
        })
        .await
    }

    /// Runs a custom action button exported by an extension (e.g. `testConnection`).
    pub async fn extensions_run_action_json(
        &self,
        ext_id: String,
        action: String,
    ) -> Result<String, SonataAndroidError> {
        let val = self.extensions.run_action(&ext_id, &action).await?;
        serde_json::to_string(&val).map_err(|e| SonataAndroidError::Internal {
            reason: e.to_string(),
        })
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

    /// Starts signed-session bootstrap for `ext_id`, returning pending challenge JSON or `"null"`.
    pub async fn extensions_start_verification_json(
        &self,
        ext_id: String,
    ) -> Result<String, SonataAndroidError> {
        let pending = self.extensions.start_session_verification(&ext_id).await?;
        serde_json::to_string(&pending).map_err(|e| SonataAndroidError::Internal {
            reason: e.to_string(),
        })
    }

    /// Returns any active pending verification challenge JSON (for `ext_id` or latest) or `"null"`.
    pub async fn extensions_pending_verification_json(
        &self,
        ext_id: Option<String>,
    ) -> Result<String, SonataAndroidError> {
        let mgr = self.extensions.clone();
        run_blocking("extensions_pending_verification", move || {
            let pending = mgr.pending_verification(ext_id.as_deref());
            serde_json::to_string(&pending).map_err(|e| anyhow::anyhow!(e))
        })
        .await
    }

    /// Exchanges a completed verification grant (token or callback URL) and returns updated snapshot JSON.
    pub async fn extensions_complete_grant_json(
        &self,
        ext_id: String,
        grant_or_url: String,
    ) -> Result<String, SonataAndroidError> {
        self.extensions
            .complete_session_grant(&ext_id, &grant_or_url)
            .await?;
        let mgr = self.extensions.clone();
        run_blocking("extensions_complete_grant_snapshot", move || {
            serde_json::to_string(&mgr.snapshot()).map_err(|e| anyhow::anyhow!(e))
        })
        .await
    }

    /// Clears stored signed-session credentials for `ext_id` and returns updated snapshot JSON.
    pub async fn extensions_clear_session_json(
        &self,
        ext_id: String,
    ) -> Result<String, SonataAndroidError> {
        let mgr = self.extensions.clone();
        run_blocking("extensions_clear_session", move || {
            mgr.clear_session(&ext_id)?;
            serde_json::to_string(&mgr.snapshot()).map_err(|e| anyhow::anyhow!(e))
        })
        .await
    }

    /// Returns recent secret-redacted extension diagnostic logs as JSON array.
    pub async fn extensions_logs_json(&self) -> Result<String, SonataAndroidError> {
        let mgr = self.extensions.clone();
        run_blocking("extensions_logs_json", move || {
            serde_json::to_string(&mgr.recent_logs()).map_err(|e| anyhow::anyhow!(e))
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
    pub async fn resolve_motion_media(
        &self,
        track: AndroidTrack,
        storefront: Option<String>,
        country_code: Option<String>,
    ) -> Result<Option<AndroidMotionMedia>, SonataAndroidError> {
        let http = self.http.clone();
        let core_track = Track::from(track);
        let found = sonata_core::motion::resolve_motion_media(
            &http,
            &core_track,
            storefront.as_deref(),
            country_code.as_deref(),
        )
        .await;
        Ok(found.map(AndroidMotionMedia::from))
    }
}
