//! UniFFI personal playlists, scrobbling, listening statistics, and local ReplayGain endpoints.
//!
//! 1. **Personal Playlists**: CRUD, track add/remove/reorder, M3U8/JSON export & import,
//!    deduplication, and YouTube Music play attribution.
//! 2. **Scrobbling & Stats**: Last.fm/ListenBrainz config and submissions, SQLite listening stats,
//!    and local file ReplayGain tag extraction.

use crate::domain_types::{
    AndroidDeduplicateResult, AndroidDiscoveryCandidate, AndroidDiscoverySeed,
    AndroidLocalTrackTags, AndroidMixExclusion, AndroidPersonalMix, AndroidPersonalPlaylist,
    AndroidScrobbleCheckResult, AndroidScrobbleConfig, AndroidStatsSummary, AndroidStatsWindow,
};
use crate::error::SonataAndroidError;
use crate::media_types::{AndroidReplayGain, AndroidTrack};
use crate::{run_blocking, SonataAndroidEngine};
use sonata_core::automix::ClapAnalysis;
use sonata_core::discovery::{
    profile::{
        decode_embedding_fp16, update_bandit_reward, update_taste_cluster_for_event,
        BanditFeatures, BanditStateRecord, ClusterUpdateInput, TIME_BUCKET_ALL,
    },
    select_discovery_seeds, sync_discovery_candidates, DiscoverySyncConfig,
};
use sonata_core::error::CoreError;
use sonata_core::mixes::{AcousticHint, MixBuildInput, MixEngine, DEFAULT_MIX_TRACK_LIMIT};
use sonata_core::providers::local::parse_replaygain_tags;
use sonata_core::providers::Track;
use sonata_core::scrobble::{LastFmConfig, ListenBrainzConfig, ScrobbleConfig, ScrobbleTrack};
use sonata_core::stats::{
    canonical_track_key, PlayOutcome, ProviderTrackMapRecord, StatsDb, StatsWindow,
};
use std::collections::{HashMap, HashSet};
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

    /// Verifies a ListenBrainz token against `/1/validate-token` without modifying saved config.
    pub async fn verify_listenbrainz(
        &self,
        token: String,
        username: String,
    ) -> AndroidScrobbleCheckResult {
        let cfg = ListenBrainzConfig {
            enabled: true,
            token: token.trim().to_string(),
            username: username.trim().to_string(),
        };
        AndroidScrobbleCheckResult::from(self.scrobble_client.validate_listenbrainz(&cfg).await)
    }

    /// Verifies Last.fm credentials via `user.getInfo` without modifying saved config.
    pub async fn verify_lastfm(
        &self,
        api_key: String,
        api_secret: String,
        session_key: String,
        username: String,
    ) -> AndroidScrobbleCheckResult {
        let cfg = LastFmConfig {
            enabled: true,
            api_key: api_key.trim().to_string(),
            api_secret: api_secret.trim().to_string(),
            session_key: session_key.trim().to_string(),
            username: username.trim().to_string(),
        };
        AndroidScrobbleCheckResult::from(self.scrobble_client.validate_lastfm(&cfg).await)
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

    /// Records an implicit-feedback playback outcome (`Completed`, `Partial`, `EarlySkip`, `Browsed`)
    /// with actual listened seconds, local wall-clock hour, and manual-select signal.
    #[allow(clippy::too_many_arguments)]
    pub async fn record_play_outcome(
        &self,
        track: AndroidTrack,
        source_tag: String,
        played_secs: u64,
        local_hour: Option<u8>,
        manual_select: bool,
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
        let outcome = PlayOutcome::classify(duration_secs, played_secs);
        if outcome == PlayOutcome::Browsed {
            return Ok(());
        }
        let timestamp = played_at_unix.unwrap_or_else(Self::current_unix_secs);
        run_blocking("Play outcome record", move || {
            let db = Self::open_or_get_stats_db_blocking(&stats_db, &paths)?;
            db.record_play_with_outcome_and_thumb(
                &core_track.id,
                &core_track.title,
                &core_track.artist,
                &core_track.album,
                &resolved_tag,
                duration_secs,
                played_secs,
                timestamp,
                outcome,
                local_hour,
                manual_select,
                core_track.thumbnail_url.as_deref(),
            )?;
            Ok::<(), SonataAndroidError>(())
        })
        .await
    }

    /// Generates offline-first Personalized User Mixes (On Repeat, Forgotten Favorites, Discovery,
    /// Time of Day, and Taste Cluster Mixes) from local `stats.db` + active candidate pool.
    #[allow(clippy::too_many_arguments)]
    pub async fn get_personal_mixes(
        &self,
        candidates: Vec<AndroidTrack>,
        liked_track_ids: Vec<String>,
        disliked_track_ids: Vec<String>,
        local_hour: Option<u8>,
        force_refresh: bool,
        scope_key: String,
        clap_enabled: bool,
    ) -> Result<Vec<AndroidPersonalMix>, SonataAndroidError> {
        let stats_db = Arc::clone(&self.stats_db);
        let paths = self.paths.clone();
        let cache_db = self.cache_db.clone();
        let core_candidates: Vec<Track> = candidates.into_iter().map(Track::from).collect();
        let liked_set: HashSet<String> = liked_track_ids.into_iter().collect();
        let mut disliked_set: HashSet<String> = disliked_track_ids.into_iter().collect();
        let mixes = run_blocking("Personal mixes generate", move || {
            let db = Self::open_or_get_stats_db_blocking(&stats_db, &paths)?;
            if let Ok(keys) = db.list_disliked_keys() {
                disliked_set.extend(keys);
            }
            let hints = load_mix_model_hints(cache_db.as_ref(), &db, &core_candidates);
            let cover_url_by_track_id = cache_db
                .as_ref()
                .map(|db| db.get_track_covers_map())
                .unwrap_or_default();
            let input = MixBuildInput {
                candidates: core_candidates,
                liked_track_ids: liked_set,
                disliked_track_ids: disliked_set,
                acoustic_by_track_id: hints.acoustic_by_id,
                acoustic_by_canonical_key: hints.acoustic_by_key,
                clap_by_track_id: hints.clap_by_id,
                clap_by_canonical_key: hints.clap_by_key,
                cover_url_by_track_id,
                local_hour,
                now_unix: None,
                track_limit: DEFAULT_MIX_TRACK_LIMIT,
                scope_key,
                clap_enabled,
                discovery_enabled: true,
            };
            MixEngine::new(&db)
                .generate_all(&input, force_refresh)
                .map_err(SonataAndroidError::from)
        })
        .await?;
        Ok(mixes.into_iter().map(AndroidPersonalMix::from).collect())
    }

    /// Rotates the deterministic seed for a single personalized mix without touching playback.
    #[allow(clippy::too_many_arguments)]
    pub async fn refresh_personal_mix(
        &self,
        mix_id: String,
        candidates: Vec<AndroidTrack>,
        liked_track_ids: Vec<String>,
        disliked_track_ids: Vec<String>,
        local_hour: Option<u8>,
        scope_key: String,
        clap_enabled: bool,
    ) -> Result<Option<AndroidPersonalMix>, SonataAndroidError> {
        let stats_db = Arc::clone(&self.stats_db);
        let paths = self.paths.clone();
        let cache_db = self.cache_db.clone();
        let core_candidates: Vec<Track> = candidates.into_iter().map(Track::from).collect();
        let liked_set: HashSet<String> = liked_track_ids.into_iter().collect();
        let mut disliked_set: HashSet<String> = disliked_track_ids.into_iter().collect();
        let refreshed = run_blocking("Personal mix refresh", move || {
            let db = Self::open_or_get_stats_db_blocking(&stats_db, &paths)?;
            if let Ok(keys) = db.list_disliked_keys() {
                disliked_set.extend(keys);
            }
            let hints = load_mix_model_hints(cache_db.as_ref(), &db, &core_candidates);
            let cover_url_by_track_id = cache_db
                .as_ref()
                .map(|db| db.get_track_covers_map())
                .unwrap_or_default();
            let input = MixBuildInput {
                candidates: core_candidates,
                liked_track_ids: liked_set,
                disliked_track_ids: disliked_set,
                acoustic_by_track_id: hints.acoustic_by_id,
                acoustic_by_canonical_key: hints.acoustic_by_key,
                clap_by_track_id: hints.clap_by_id,
                clap_by_canonical_key: hints.clap_by_key,
                cover_url_by_track_id,
                local_hour,
                now_unix: None,
                track_limit: DEFAULT_MIX_TRACK_LIMIT,
                scope_key,
                clap_enabled,
                discovery_enabled: true,
            };
            MixEngine::new(&db)
                .refresh_one(&mix_id, &input)
                .map_err(SonataAndroidError::from)
        })
        .await?;
        Ok(refreshed.map(AndroidPersonalMix::from))
    }

    /// Adds a track or artist exclusion ("Don't recommend again") and invalidates cached mix snapshots.
    pub async fn exclude_from_mixes(
        &self,
        scope: String,
        key: String,
        display_label: String,
    ) -> Result<(), SonataAndroidError> {
        let stats_db = Arc::clone(&self.stats_db);
        let paths = self.paths.clone();
        run_blocking("Mix exclusion add", move || {
            let db = Self::open_or_get_stats_db_blocking(&stats_db, &paths)?;
            db.add_mix_exclusion(&scope, &key, &display_label)
                .map_err(SonataAndroidError::from)
        })
        .await
    }

    /// Removes a previously added mix exclusion.
    pub async fn remove_mix_exclusion(
        &self,
        scope: String,
        key: String,
    ) -> Result<(), SonataAndroidError> {
        let stats_db = Arc::clone(&self.stats_db);
        let paths = self.paths.clone();
        run_blocking("Mix exclusion remove", move || {
            let db = Self::open_or_get_stats_db_blocking(&stats_db, &paths)?;
            db.remove_mix_exclusion(&scope, &key)
                .map_err(SonataAndroidError::from)
        })
        .await
    }

    /// Lists all active "Don't recommend again" track/artist exclusions.
    pub async fn list_mix_exclusions(
        &self,
    ) -> Result<Vec<AndroidMixExclusion>, SonataAndroidError> {
        let stats_db = Arc::clone(&self.stats_db);
        let paths = self.paths.clone();
        let items = run_blocking("Mix exclusions list", move || {
            let db = Self::open_or_get_stats_db_blocking(&stats_db, &paths)?;
            db.list_mix_exclusions().map_err(SonataAndroidError::from)
        })
        .await?;
        Ok(items.into_iter().map(AndroidMixExclusion::from).collect())
    }

    /// Returns whether local listening history recording is currently paused.
    pub async fn is_mix_history_paused(&self) -> Result<bool, SonataAndroidError> {
        let stats_db = Arc::clone(&self.stats_db);
        let paths = self.paths.clone();
        run_blocking("Mix history paused read", move || {
            let db = Self::open_or_get_stats_db_blocking(&stats_db, &paths)?;
            db.is_mix_history_paused().map_err(SonataAndroidError::from)
        })
        .await
    }

    /// Pauses or resumes local listening history recording for mixes and stats.
    pub async fn set_mix_history_paused(&self, paused: bool) -> Result<(), SonataAndroidError> {
        let stats_db = Arc::clone(&self.stats_db);
        let paths = self.paths.clone();
        run_blocking("Mix history paused write", move || {
            let db = Self::open_or_get_stats_db_blocking(&stats_db, &paths)?;
            db.set_mix_history_paused(paused)
                .map_err(SonataAndroidError::from)
        })
        .await
    }

    /// Clears all local listening history and mix snapshots (clean cold-start reset).
    pub async fn clear_mix_history(&self) -> Result<(), SonataAndroidError> {
        let stats_db = Arc::clone(&self.stats_db);
        let paths = self.paths.clone();
        run_blocking("Mix history clear", move || {
            let db = Self::open_or_get_stats_db_blocking(&stats_db, &paths)?;
            db.clear_mix_history().map_err(SonataAndroidError::from)
        })
        .await
    }

    /// Selects top discovery seed tracks from local listening history and taste clusters.
    pub async fn get_discovery_seeds(
        &self,
        max_seeds: u32,
    ) -> Result<Vec<AndroidDiscoverySeed>, SonataAndroidError> {
        let stats_db = Arc::clone(&self.stats_db);
        let paths = self.paths.clone();
        run_blocking("Discovery seeds select", move || {
            let db = Self::open_or_get_stats_db_blocking(&stats_db, &paths)?;
            let seeds = select_discovery_seeds(&db, max_seeds as usize)
                .map_err(SonataAndroidError::from)?;
            Ok::<_, SonataAndroidError>(
                seeds
                    .into_iter()
                    .map(|s| AndroidDiscoverySeed {
                        canonical_key: s.canonical_key,
                        title: s.title,
                        artist: s.artist,
                        artist_key: s.artist_key,
                        recording_mbid: None,
                        artist_mbid: None,
                        weight: s.weight,
                        cluster_id: s.cluster_id.map(i64::from),
                    })
                    .collect(),
            )
        })
        .await
    }

    /// Runs remote discovery candidate sync (ListenBrainz / Last.fm similarity) and persists results.
    pub async fn sync_discovery_candidates(
        &self,
        _force: bool,
        max_seeds: u32,
        max_candidates: u32,
    ) -> Result<u32, SonataAndroidError> {
        let scrobble_cfg = {
            let _guard = self.scrobble_lock.lock().await;
            self.load_scrobble_config_internal().await?
        };
        let stats_db = Arc::clone(&self.stats_db);
        let paths = self.paths.clone();
        let db = run_blocking("Discovery stats DB open", move || {
            Self::open_or_get_stats_db_blocking(&stats_db, &paths)
        })
        .await?;
        let Some(cache_db) = self.cache_db.clone() else {
            return Ok(0);
        };
        let max_s = (max_seeds as usize).max(1);
        let max_per_seed = ((max_candidates as usize) / max_s).clamp(1, 50);
        let cfg = DiscoverySyncConfig {
            max_seeds: max_s,
            max_candidates_per_seed: max_per_seed,
            lastfm_api_key: (!scrobble_cfg.lastfm.api_key.trim().is_empty())
                .then(|| scrobble_cfg.lastfm.api_key.clone()),
            listenbrainz_username: (!scrobble_cfg.listenbrainz.username.trim().is_empty())
                .then(|| scrobble_cfg.listenbrainz.username.clone()),
            listenbrainz_token: (!scrobble_cfg.listenbrainz.token.trim().is_empty())
                .then(|| scrobble_cfg.listenbrainz.token.clone()),
            offline_only: false,
        };
        let now_unix = Self::current_unix_secs() as i64;
        let report = sync_discovery_candidates(&self.http, &db, &cache_db, &cfg, now_unix)
            .await
            .map_err(|err| {
                scrub_android_err(
                    SonataAndroidError::from(err),
                    &[
                        cfg.lastfm_api_key.as_deref().unwrap_or(""),
                        cfg.listenbrainz_token.as_deref().unwrap_or(""),
                    ],
                )
            })?;
        Ok(u32::try_from(report.candidates_stored).unwrap_or(u32::MAX))
    }

    /// Lists pending (unresolved) discovery candidates from `stats.db`.
    pub async fn list_pending_discovery_candidates(
        &self,
        limit: u32,
    ) -> Result<Vec<AndroidDiscoveryCandidate>, SonataAndroidError> {
        let stats_db = Arc::clone(&self.stats_db);
        let paths = self.paths.clone();
        run_blocking("Discovery candidates list", move || {
            let db = Self::open_or_get_stats_db_blocking(&stats_db, &paths)?;
            let now_unix = Self::current_unix_secs() as i64;
            let items = db
                .list_discovery_candidates(Some("pending"), now_unix, limit as usize)
                .map_err(SonataAndroidError::from)?;
            Ok::<_, SonataAndroidError>(
                items
                    .into_iter()
                    .map(|c| AndroidDiscoveryCandidate {
                        candidate_key: c.candidate_key,
                        title: c.title,
                        artist: c.artist,
                        artist_key: c.artist_key,
                        recording_mbid: c.recording_mbid,
                        artist_mbid: c.artist_mbid,
                        source: c.source,
                        seed_key: c.seed_key,
                        seed_cluster_id: c.seed_cluster_id.map(i64::from),
                        collab_score: c.collab_score,
                        global_popularity: c.global_popularity,
                        tags: c.tags,
                        resolved_track_id: c.resolved_track_id,
                        resolve_state: c.resolve_state,
                    })
                    .collect(),
            )
        })
        .await
    }

    /// Marks a discovery candidate as resolved to a concrete provider track ID.
    pub async fn mark_discovery_candidate_resolved(
        &self,
        candidate_key: String,
        provider_track_id: String,
        provider: String,
    ) -> Result<(), SonataAndroidError> {
        let stats_db = Arc::clone(&self.stats_db);
        let paths = self.paths.clone();
        let resolved_provider = {
            let trimmed = provider.trim();
            if trimmed.is_empty() {
                self.catalog.active_provider().as_key().to_string()
            } else {
                trimmed.to_string()
            }
        };
        let now_unix = Self::current_unix_secs() as i64;
        run_blocking("Discovery candidate resolve", move || {
            let db = Self::open_or_get_stats_db_blocking(&stats_db, &paths)?;
            db.mark_discovery_candidate_resolved(&candidate_key, &provider_track_id)
                .map_err(SonataAndroidError::from)?;
            let _ = db.upsert_provider_track_map(&ProviderTrackMapRecord {
                canonical_key: candidate_key.trim().to_string(),
                provider_scope: resolved_provider,
                track_id: provider_track_id.trim().to_string(),
                recording_mbid: None,
                artist_mbid: None,
                duration_secs: None,
                confidence: 1.0,
                verified_at_unix: now_unix,
            });
            Ok::<(), SonataAndroidError>(())
        })
        .await
    }

    /// Marks a discovery candidate as not found on active providers.
    pub async fn mark_discovery_candidate_not_found(
        &self,
        candidate_key: String,
    ) -> Result<(), SonataAndroidError> {
        let stats_db = Arc::clone(&self.stats_db);
        let paths = self.paths.clone();
        run_blocking("Discovery candidate not found", move || {
            let db = Self::open_or_get_stats_db_blocking(&stats_db, &paths)?;
            db.mark_discovery_candidate_not_found(&candidate_key)
                .map_err(SonataAndroidError::from)
        })
        .await
    }

    /// Records a mix impression/exposure for diversity cooldown and bandit attribution.
    pub async fn record_mix_exposure(
        &self,
        mix_id: String,
        _track_id: String,
        canonical_key: String,
        exposure_kind: String,
    ) -> Result<(), SonataAndroidError> {
        let stats_db = Arc::clone(&self.stats_db);
        let paths = self.paths.clone();
        run_blocking("Mix exposure record", move || {
            let db = Self::open_or_get_stats_db_blocking(&stats_db, &paths)?;
            let now_unix = Self::current_unix_secs() as i64;
            db.record_mix_exposure(&canonical_key, &mix_id, now_unix, &exposure_kind)
                .map_err(SonataAndroidError::from)
        })
        .await
    }

    /// Updates online CLAP taste clusters using the cached embedding for `track_id` and playback outcome.
    pub async fn update_taste_cluster_from_event(
        &self,
        track_id: String,
        outcome: String,
        _played_secs: u64,
    ) -> Result<(), SonataAndroidError> {
        let stats_db = Arc::clone(&self.stats_db);
        let paths = self.paths.clone();
        let cache_db = self.cache_db.clone();
        run_blocking("Taste cluster update", move || {
            let Some(cache) = cache_db else {
                return Ok::<(), SonataAndroidError>(());
            };
            let Some(clap) = cache
                .get_clap_embedding(&track_id)
                .map_err(SonataAndroidError::from)?
            else {
                return Ok::<(), SonataAndroidError>(());
            };
            let db = Self::open_or_get_stats_db_blocking(&stats_db, &paths)?;
            let signal_weight = match outcome.trim().to_ascii_lowercase().as_str() {
                "completed" | "liked" => 1.0_f32,
                "partial" => 0.4_f32,
                "early_skip" | "earlyskip" | "disliked" => -0.8_f32,
                _ => return Ok(()),
            };
            let emb = decode_embedding_fp16(&clap.embedding_fp16);
            let now_unix = Self::current_unix_secs() as i64;
            let mut clusters = db
                .list_taste_clusters("global", Some(TIME_BUCKET_ALL))
                .map_err(SonataAndroidError::from)?;
            let input = ClusterUpdateInput {
                scope: "global",
                time_bucket: TIME_BUCKET_ALL,
                model_version: clap.model_version,
                embedding: &emb,
                anchors: &clap.anchor_scores,
                energy: None,
                bpm: None,
                signal_weight,
                now_unix,
            };
            if let Some(updated) = update_taste_cluster_for_event(&mut clusters, &input) {
                db.upsert_taste_cluster(&updated)
                    .map_err(SonataAndroidError::from)?;
            }
            Ok(())
        })
        .await
    }

    /// Applies a contextual bandit reward update for `cluster_id`.
    pub async fn update_mix_bandit_reward(
        &self,
        cluster_id: i64,
        reward: f32,
    ) -> Result<(), SonataAndroidError> {
        let stats_db = Arc::clone(&self.stats_db);
        let paths = self.paths.clone();
        run_blocking("Mix bandit reward update", move || {
            let db = Self::open_or_get_stats_db_blocking(&stats_db, &paths)?;
            let bucket_key = format!("cluster:{cluster_id}");
            let now_unix = Self::current_unix_secs() as i64;
            let mut state = db
                .get_mix_bandit_state(&bucket_key)
                .map_err(SonataAndroidError::from)?
                .unwrap_or_else(|| BanditStateRecord::default_for_bucket(&bucket_key, now_unix));
            update_bandit_reward(&mut state, BanditFeatures::default(), reward, now_unix);
            db.upsert_mix_bandit_state(&state)
                .map_err(SonataAndroidError::from)
        })
        .await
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

    /// Reads editable metadata tags and embedded cover presence from a local audio file via `lofty`.
    pub async fn read_local_track_tags(
        &self,
        file_path: String,
    ) -> Result<AndroidLocalTrackTags, SonataAndroidError> {
        let trimmed = file_path.trim();
        let plain = trimmed.strip_prefix("file://").unwrap_or(trimmed).trim();
        if plain.is_empty() {
            return Err(SonataAndroidError::Io {
                reason: "File path is empty".to_string(),
            });
        }
        let path = PathBuf::from(plain);
        run_blocking("Local tag read", move || {
            sonata_core::providers::local_tags::read_local_track_tags(&path)
                .map(AndroidLocalTrackTags::from)
        })
        .await
    }

    /// Atomically writes metadata tags and optional front cover art to a local audio file via `lofty`.
    pub async fn write_local_track_tags(
        &self,
        file_path: String,
        tags: AndroidLocalTrackTags,
        cover_bytes: Option<Vec<u8>>,
        remove_cover: bool,
    ) -> Result<(), SonataAndroidError> {
        let trimmed = file_path.trim();
        let plain = trimmed.strip_prefix("file://").unwrap_or(trimmed).trim();
        if plain.is_empty() {
            return Err(SonataAndroidError::Io {
                reason: "File path is empty".to_string(),
            });
        }
        let path = PathBuf::from(plain);
        let core_tags: sonata_core::providers::local_tags::LocalTrackTags = tags.into();
        run_blocking("Local tag write", move || {
            sonata_core::providers::local_tags::write_local_track_tags(
                &path,
                &core_tags,
                cover_bytes.as_deref(),
                remove_cover,
                true,
            )
        })
        .await
    }
}

fn scrub_android_err(err: SonataAndroidError, secrets: &[&str]) -> SonataAndroidError {
    let scrub = |raw: String| -> String {
        let mut cleaned = sonata_core::redaction::sensitive_text(&raw);
        for secret in secrets {
            let s = secret.trim();
            if !s.is_empty() && cleaned.contains(s) {
                cleaned = cleaned.replace(s, "[redacted]");
            }
        }
        cleaned
    };
    match err {
        SonataAndroidError::AuthRequired { reason } => SonataAndroidError::AuthRequired {
            reason: scrub(reason),
        },
        SonataAndroidError::RateLimited {
            retry_after_secs,
            reason,
        } => SonataAndroidError::RateLimited {
            retry_after_secs,
            reason: scrub(reason),
        },
        SonataAndroidError::Offline { reason } => SonataAndroidError::Offline {
            reason: scrub(reason),
        },
        SonataAndroidError::Timeout { reason } => SonataAndroidError::Timeout {
            reason: scrub(reason),
        },
        SonataAndroidError::Cancelled { reason } => SonataAndroidError::Cancelled {
            reason: scrub(reason),
        },
        SonataAndroidError::NotFound { reason } => SonataAndroidError::NotFound {
            reason: scrub(reason),
        },
        SonataAndroidError::InvalidResponse { provider, reason } => {
            SonataAndroidError::InvalidResponse {
                provider,
                reason: scrub(reason),
            }
        }
        SonataAndroidError::Cache { reason } => SonataAndroidError::Cache {
            reason: scrub(reason),
        },
        SonataAndroidError::Io { reason } => SonataAndroidError::Io {
            reason: scrub(reason),
        },
        SonataAndroidError::Internal { reason } => SonataAndroidError::Internal {
            reason: scrub(reason),
        },
    }
}

fn to_acoustic_hint(ana: &sonata_core::automix::TrackAnalysis) -> AcousticHint {
    let vocal_ratio = if ana.vocal_activity.is_empty() {
        0.5
    } else {
        ana.vocal_activity.iter().copied().sum::<f32>() / (ana.vocal_activity.len() as f32)
    };
    AcousticHint {
        bpm: ana.bpm.unwrap_or(0.0) as f32,
        loudness_rms_db: ana.loudness_rms_db as f32,
        vocal_ratio,
    }
}

#[derive(Default)]
struct MixModelHints {
    acoustic_by_id: HashMap<String, AcousticHint>,
    acoustic_by_key: HashMap<String, AcousticHint>,
    clap_by_id: HashMap<String, ClapAnalysis>,
    clap_by_key: HashMap<String, ClapAnalysis>,
}

fn load_mix_model_hints(
    cache_db: Option<&sonata_core::cache::CacheDb>,
    stats_db: &StatsDb,
    candidates: &[Track],
) -> MixModelHints {
    let Some(cache) = cache_db else {
        return MixModelHints::default();
    };
    let mut ids: Vec<String> = Vec::with_capacity(candidates.len());
    let mut canonical_set: HashSet<String> = HashSet::new();
    for track in candidates {
        ids.push(track.id.clone());
        let key = canonical_track_key(&track.title, &track.artist);
        if !key.is_empty() {
            canonical_set.insert(key);
        }
    }
    if let Ok(events) = stats_db.query_play_events_for_mixes(2_500) {
        for ev in events {
            if !ev.canonical_key.trim().is_empty() {
                canonical_set.insert(ev.canonical_key);
            } else {
                let key = canonical_track_key(&ev.title, &ev.artist);
                if !key.is_empty() {
                    canonical_set.insert(key);
                }
            }
            if !ev.track_id.trim().is_empty() {
                ids.push(ev.track_id);
            }
        }
    }
    ids.sort();
    ids.dedup();
    let canonical_keys: Vec<String> = canonical_set.into_iter().collect();

    let mut clap_by_id = HashMap::new();
    let mut clap_by_key = HashMap::new();
    if let Ok(rows) = cache.list_clap_embeddings(4_000) {
        let id_set: HashSet<&str> = ids.iter().map(String::as_str).collect();
        let key_set: HashSet<&str> = canonical_keys.iter().map(String::as_str).collect();
        for row in rows {
            let ana = ClapAnalysis {
                model_version: row.model_version,
                embedding: decode_embedding_fp16(&row.embedding_fp16),
                top_anchors: row.anchor_scores,
            };
            if id_set.contains(row.track_id.as_str()) {
                clap_by_id.insert(row.track_id.clone(), ana.clone());
            }
            if !row.canonical_key.is_empty() && key_set.contains(row.canonical_key.as_str()) {
                clap_by_key.entry(row.canonical_key).or_insert(ana);
            }
        }
    }
    let analyses_by_id = cache.get_track_analyses_for_ids(&ids);
    let analyses_by_key = cache.get_track_analyses_by_canonical_keys(&canonical_keys);

    let acoustic_by_id: HashMap<String, AcousticHint> = analyses_by_id
        .into_iter()
        .map(|(k, v)| (k, to_acoustic_hint(&v)))
        .collect();
    let acoustic_by_key: HashMap<String, AcousticHint> = analyses_by_key
        .into_iter()
        .map(|(k, v)| (k, to_acoustic_hint(&v)))
        .collect();

    MixModelHints {
        acoustic_by_id,
        acoustic_by_key,
        clap_by_id,
        clap_by_key,
    }
}
