//! UniFFI personal playlists, scrobbling, listening statistics, and local ReplayGain endpoints.
//!
//! 1. **Personal Playlists**: CRUD, track add/remove/reorder, M3U8/JSON export & import,
//!    deduplication, and YouTube Music play attribution.
//! 2. **Scrobbling & Stats**: Last.fm/ListenBrainz config and submissions, SQLite listening stats,
//!    and local file ReplayGain tag extraction.

use crate::domain_types::{
    AndroidDeduplicateResult, AndroidMixExclusion, AndroidPersonalMix, AndroidPersonalPlaylist,
    AndroidScrobbleConfig, AndroidStatsSummary, AndroidStatsWindow,
};
use crate::error::SonataAndroidError;
use crate::media_types::{AndroidReplayGain, AndroidTrack};
use crate::{run_blocking, SonataAndroidEngine};
use sonata_core::error::CoreError;
use sonata_core::mixes::{AcousticHint, MixBuildInput, MixEngine, DEFAULT_MIX_TRACK_LIMIT};
use sonata_core::providers::local::parse_replaygain_tags;
use sonata_core::providers::Track;
use sonata_core::scrobble::{ScrobbleConfig, ScrobbleTrack};
use sonata_core::stats::{canonical_track_key, PlayOutcome, StatsDb, StatsWindow};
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
        motif_enabled: bool,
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
                motif_by_track_id: hints.motifs_by_id,
                motif_by_canonical_key: hints.motifs_by_key,
                cover_url_by_track_id,
                local_hour,
                now_unix: None,
                track_limit: DEFAULT_MIX_TRACK_LIMIT,
                scope_key,
                motif_enabled,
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
        motif_enabled: bool,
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
                motif_by_track_id: hints.motifs_by_id,
                motif_by_canonical_key: hints.motifs_by_key,
                cover_url_by_track_id,
                local_hour,
                now_unix: None,
                track_limit: DEFAULT_MIX_TRACK_LIMIT,
                scope_key,
                motif_enabled,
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
    motifs_by_id: HashMap<String, sonata_core::automix::MotifAnalysis>,
    motifs_by_key: HashMap<String, sonata_core::automix::MotifAnalysis>,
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

    let motifs_by_id = cache.get_motif_analyses_for_ids(&ids);
    let motifs_by_key = cache.get_motif_analyses_by_canonical_keys(&canonical_keys);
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
        motifs_by_id,
        motifs_by_key,
    }
}
