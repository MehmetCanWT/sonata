//! UniFFI personal playlists, scrobbling, listening statistics, and local ReplayGain endpoints.
//!
//! 1. **Personal Playlists**: CRUD, track add/remove/reorder, M3U8/JSON export & import,
//!    deduplication, and YouTube Music play attribution.
//! 2. **Scrobbling & Stats**: Last.fm/ListenBrainz config and submissions, SQLite listening stats,
//!    and local file ReplayGain tag extraction.

use crate::domain_types::{
    AndroidDeduplicateResult, AndroidPersonalPlaylist, AndroidScrobbleConfig, AndroidStatsSummary,
    AndroidStatsWindow,
};
use crate::error::SonataAndroidError;
use crate::media_types::{AndroidReplayGain, AndroidTrack};
use crate::{run_blocking, SonataAndroidEngine};
use sonata_core::error::CoreError;
use sonata_core::providers::local::parse_replaygain_tags;
use sonata_core::providers::Track;
use sonata_core::scrobble::{ScrobbleConfig, ScrobbleTrack};
use sonata_core::stats::StatsWindow;
use std::path::PathBuf;
use std::sync::Arc;

#[uniffi::export(async_runtime = "tokio")]
impl SonataAndroidEngine {
    /// Lists all locally persisted personal playlists.
    pub async fn list_personal_playlists(
        &self,
    ) -> Result<Vec<AndroidPersonalPlaylist>, SonataAndroidError> {
        let store = self.personal_playlists.clone();
        let items = run_blocking("Personal playlists read", move || store.list()).await?;
        Ok(items
            .into_iter()
            .map(AndroidPersonalPlaylist::from)
            .collect())
    }

    /// Creates a new locally persisted personal playlist.
    pub async fn create_personal_playlist(
        &self,
        name: String,
    ) -> Result<AndroidPersonalPlaylist, SonataAndroidError> {
        let store = self.personal_playlists.clone();
        let created =
            run_blocking("Personal playlists create", move || store.create(&name)).await?;
        Ok(AndroidPersonalPlaylist::from(created))
    }

    /// Renames an existing locally persisted personal playlist.
    pub async fn rename_personal_playlist(
        &self,
        playlist_id: String,
        new_name: String,
    ) -> Result<AndroidPersonalPlaylist, SonataAndroidError> {
        let store = self.personal_playlists.clone();
        let updated = run_blocking("Personal playlists rename", move || {
            store.rename(&playlist_id, &new_name)
        })
        .await?;
        Ok(AndroidPersonalPlaylist::from(updated))
    }

    /// Deletes a locally persisted personal playlist by ID.
    pub async fn delete_personal_playlist(
        &self,
        playlist_id: String,
    ) -> Result<bool, SonataAndroidError> {
        let store = self.personal_playlists.clone();
        run_blocking("Personal playlists delete", move || {
            store.delete(&playlist_id)
        })
        .await
    }

    /// Appends a local, server, or streaming track to a personal playlist without calling YouTube Music APIs.
    pub async fn add_track_to_personal_playlist(
        &self,
        playlist_id: String,
        track: AndroidTrack,
    ) -> Result<AndroidPersonalPlaylist, SonataAndroidError> {
        let store = self.personal_playlists.clone();
        let core_track: Track = track.into();
        let updated = run_blocking("Personal playlists add-track", move || {
            store.add_track(&playlist_id, core_track)
        })
        .await?;
        Ok(AndroidPersonalPlaylist::from(updated))
    }

    /// Removes a track by ID from a locally persisted personal playlist.
    pub async fn remove_track_from_personal_playlist(
        &self,
        playlist_id: String,
        track_id: String,
    ) -> Result<AndroidPersonalPlaylist, SonataAndroidError> {
        let store = self.personal_playlists.clone();
        let updated = run_blocking("Personal playlists remove-track", move || {
            store.remove_track(&playlist_id, &track_id)
        })
        .await?;
        Ok(AndroidPersonalPlaylist::from(updated))
    }

    /// Moves a track from `from_index` to `to_index` inside a locally persisted personal playlist.
    pub async fn reorder_personal_playlist_track(
        &self,
        playlist_id: String,
        from_index: u32,
        to_index: u32,
    ) -> Result<AndroidPersonalPlaylist, SonataAndroidError> {
        let store = self.personal_playlists.clone();
        let from = usize::try_from(from_index).unwrap_or(usize::MAX);
        let to = usize::try_from(to_index).unwrap_or(usize::MAX);
        let updated = run_blocking("Personal playlists reorder", move || {
            store.reorder_track(&playlist_id, from, to)
        })
        .await?;
        Ok(AndroidPersonalPlaylist::from(updated))
    }

    /// Formats a playlist and its tracks as an extended M3U8 document.
    pub async fn export_playlist_m3u8(&self, name: String, tracks: Vec<AndroidTrack>) -> String {
        let core_tracks: Vec<Track> = tracks.into_iter().map(Track::from).collect();
        sonata_core::playlists::export_playlist_m3u8(&name, &core_tracks)
    }

    /// Formats a playlist and its tracks as a versioned JSON export envelope.
    pub async fn export_playlist_json(
        &self,
        name: String,
        tracks: Vec<AndroidTrack>,
    ) -> Result<String, SonataAndroidError> {
        let core_tracks: Vec<Track> = tracks.into_iter().map(Track::from).collect();
        let json = sonata_core::playlists::export_playlist_json(&name, &core_tracks)?;
        Ok(json)
    }

    /// Parses M3U8 or JSON playlist content and persists it as a new personal playlist.
    pub async fn import_personal_playlist(
        &self,
        content: String,
        fallback_name: String,
    ) -> Result<AndroidPersonalPlaylist, SonataAndroidError> {
        let store = self.personal_playlists.clone();
        let created = run_blocking("Personal playlists import", move || {
            store.import_content(&content, &fallback_name)
        })
        .await?;
        Ok(AndroidPersonalPlaylist::from(created))
    }

    /// Removes duplicate tracks from a personal playlist while preserving first-seen order.
    pub async fn deduplicate_personal_playlist(
        &self,
        playlist_id: String,
    ) -> Result<AndroidDeduplicateResult, SonataAndroidError> {
        let store = self.personal_playlists.clone();
        let (playlist, removed) = run_blocking("Personal playlists deduplicate", move || {
            store.deduplicate(&playlist_id)
        })
        .await?;
        Ok(AndroidDeduplicateResult {
            playlist: AndroidPersonalPlaylist::from(playlist),
            removed_count: u32::try_from(removed).unwrap_or(u32::MAX),
        })
    }

    /// Attributes a local or self-hosted track play to YouTube Music listening history when signed in.
    pub async fn attribute_personal_track_to_ytm(
        &self,
        track: AndroidTrack,
    ) -> Result<Option<String>, SonataAndroidError> {
        let ytm = self.current_ytm();
        let core_track: Track = track.into();
        let matched = ytm.attribute_personal_track_to_ytm(&core_track).await?;
        Ok(matched)
    }

    /// Loads persisted Last.fm and ListenBrainz scrobbling configuration (`scrobble.json`).
    pub async fn get_scrobble_config(&self) -> Result<AndroidScrobbleConfig, SonataAndroidError> {
        let _guard = self.scrobble_lock.lock().await;
        let cfg = self.load_scrobble_config_internal().await?;
        Ok(AndroidScrobbleConfig::from(cfg))
    }

    /// Atomically saves Last.fm and ListenBrainz scrobbling configuration (`0o700` dir / `0o600` file).
    pub async fn save_scrobble_config(
        &self,
        config: AndroidScrobbleConfig,
    ) -> Result<AndroidScrobbleConfig, SonataAndroidError> {
        let _guard = self.scrobble_lock.lock().await;
        let paths = self.paths.clone();
        let core_cfg: ScrobbleConfig = config.into();
        let saved = run_blocking("Scrobble config write", move || {
            core_cfg.save_to_paths(&paths)?;
            Ok::<_, CoreError>(core_cfg)
        })
        .await?;
        Ok(AndroidScrobbleConfig::from(saved))
    }

    /// Sends a `Now Playing` update to configured Last.fm / ListenBrainz scrobblers.
    pub async fn scrobble_now_playing(
        &self,
        track: AndroidTrack,
    ) -> Result<(), SonataAndroidError> {
        let cfg = {
            let _guard = self.scrobble_lock.lock().await;
            self.load_scrobble_config_internal().await?
        };
        if !cfg.any_configured() {
            return Ok(());
        }
        let core_track: Track = track.into();
        let scrobble_track = ScrobbleTrack::from_track(&core_track);
        self.scrobble_client
            .update_now_playing(&cfg, &scrobble_track)
            .await?;
        Ok(())
    }

    /// Submits a completed scrobble to configured Last.fm / ListenBrainz scrobblers.
    pub async fn scrobble_submit(
        &self,
        track: AndroidTrack,
        timestamp_unix: Option<u64>,
    ) -> Result<(), SonataAndroidError> {
        let cfg = {
            let _guard = self.scrobble_lock.lock().await;
            self.load_scrobble_config_internal().await?
        };
        if !cfg.any_configured() {
            return Ok(());
        }
        let core_track: Track = track.into();
        let scrobble_track = ScrobbleTrack::from_track(&core_track);
        self.scrobble_client
            .scrobble(&cfg, &scrobble_track, timestamp_unix)
            .await?;
        Ok(())
    }

    /// Records a single on-device listening event into SQLite `stats.db` via `spawn_blocking`.
    pub async fn record_listening_stat(
        &self,
        track: AndroidTrack,
        source_tag: String,
        played_secs: u64,
        played_at_unix: Option<u64>,
    ) -> Result<(), SonataAndroidError> {
        let stats_db = Arc::clone(&self.stats_db);
        let paths = self.paths.clone();
        let core_track: Track = track.into();
        let trimmed_tag = source_tag.trim();
        let resolved_tag = if trimmed_tag.is_empty() {
            core_track.source_tag().to_string()
        } else {
            trimmed_tag.to_string()
        };
        let duration_secs = core_track.duration_secs.unwrap_or(0);
        let timestamp = played_at_unix.unwrap_or_else(Self::current_unix_secs);
        run_blocking("Listening stats record", move || {
            let db = Self::open_or_get_stats_db_blocking(&stats_db, &paths)?;
            db.record_play(
                &core_track.id,
                &core_track.title,
                &core_track.artist,
                &core_track.album,
                &resolved_tag,
                duration_secs,
                played_secs,
                timestamp,
            )?;
            Ok::<(), SonataAndroidError>(())
        })
        .await
    }

    /// Queries on-device listening statistics from SQLite `stats.db` for the requested time window.
    pub async fn query_listening_stats(
        &self,
        window: AndroidStatsWindow,
    ) -> Result<AndroidStatsSummary, SonataAndroidError> {
        let stats_db = Arc::clone(&self.stats_db);
        let paths = self.paths.clone();
        let core_window: StatsWindow = window.into();
        let summary = run_blocking("Listening stats query", move || {
            let db = Self::open_or_get_stats_db_blocking(&stats_db, &paths)?;
            db.query_summary(core_window)
                .map_err(SonataAndroidError::from)
        })
        .await?;
        Ok(AndroidStatsSummary::from(summary))
    }

    /// Reads ReplayGain (or RFC 7845 Opus R128) loudness and peak tags from a local audio file.
    pub async fn read_replaygain_tags(&self, file_path: String) -> Option<AndroidReplayGain> {
        let trimmed = file_path.trim();
        let plain = trimmed.strip_prefix("file://").unwrap_or(trimmed).trim();
        if plain.is_empty() {
            return None;
        }
        let path = PathBuf::from(plain);
        tokio::task::spawn_blocking(move || {
            parse_replaygain_tags(&path).map(AndroidReplayGain::from)
        })
        .await
        .ok()
        .flatten()
    }
}
