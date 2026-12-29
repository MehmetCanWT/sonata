//! Desktop async service wrappers around `sonata_core::{mixes, stats, cache, discovery}`.
//!
//! Keeps `sonata-tui` and other desktop clients aligned with Android's MixEngine v2,
//! multi-cluster CLAP taste profiling, mix exposure tracking, and contextual bandit updates.

use anyhow::Result;
use sonata_core::automix::{ClapAnalysis, TrackAnalysis};
use sonata_core::cache::CacheDb;
use sonata_core::discovery::profile::{
    decode_embedding_fp16, update_bandit_reward, update_taste_cluster_for_event, BanditFeatures,
    BanditStateRecord, ClusterUpdateInput, TIME_BUCKET_ALL,
};
use sonata_core::mixes::{
    AcousticHint, MixBuildInput, MixEngine, MixSnapshot, TimeBucket, DEFAULT_MIX_TRACK_LIMIT,
};
use sonata_core::providers::Track;
use sonata_core::stats::{canonical_track_key, StatsDb};
use std::collections::{HashMap, HashSet};
use std::time::{SystemTime, UNIX_EPOCH};

/// Parameters for generating or refreshing desktop personalized mixes.
#[derive(Debug, Clone, Default)]
pub struct DesktopMixRequest {
    pub candidates: Vec<Track>,
    pub liked_track_ids: HashSet<String>,
    pub disliked_track_ids: HashSet<String>,
    pub local_hour: Option<u8>,
    pub scope_key: String,
    pub clap_enabled: bool,
    pub discovery_enabled: bool,
    pub force_refresh: bool,
}

#[derive(Default)]
struct MixModelHints {
    acoustic_by_id: HashMap<String, AcousticHint>,
    acoustic_by_key: HashMap<String, AcousticHint>,
    clap_by_id: HashMap<String, ClapAnalysis>,
    clap_by_key: HashMap<String, ClapAnalysis>,
}

fn now_unix_secs() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0)
}

fn to_acoustic_hint(ana: &TrackAnalysis) -> AcousticHint {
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

fn load_mix_model_hints(
    cache_db: Option<&CacheDb>,
    stats_db: &StatsDb,
    candidates: &[Track],
    clap_enabled: bool,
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
    if clap_enabled {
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
    }

    let acoustic_by_id: HashMap<String, AcousticHint> = cache
        .get_track_analyses_for_ids(&ids)
        .into_iter()
        .map(|(k, v)| (k, to_acoustic_hint(&v)))
        .collect();
    let acoustic_by_key: HashMap<String, AcousticHint> = cache
        .get_track_analyses_by_canonical_keys(&canonical_keys)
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

fn prepare_mix_input(
    stats_db: &StatsDb,
    cache_db: Option<&CacheDb>,
    mut req: DesktopMixRequest,
) -> MixBuildInput {
    if let Ok(keys) = stats_db.list_disliked_keys() {
        req.disliked_track_ids.extend(keys);
    }
    let hints = load_mix_model_hints(cache_db, stats_db, &req.candidates, req.clap_enabled);
    let cover_url_by_track_id = cache_db
        .map(|db| db.get_track_covers_map())
        .unwrap_or_default();
    MixBuildInput {
        candidates: req.candidates,
        liked_track_ids: req.liked_track_ids,
        disliked_track_ids: req.disliked_track_ids,
        acoustic_by_track_id: hints.acoustic_by_id,
        acoustic_by_canonical_key: hints.acoustic_by_key,
        clap_by_track_id: hints.clap_by_id,
        clap_by_canonical_key: hints.clap_by_key,
        cover_url_by_track_id,
        local_hour: req.local_hour,
        now_unix: None,
        track_limit: DEFAULT_MIX_TRACK_LIMIT,
        scope_key: req.scope_key,
        clap_enabled: req.clap_enabled,
        discovery_enabled: req.discovery_enabled,
    }
}

/// Generates (or loads cached) personalized mixes for desktop clients via [`MixEngine`].
pub async fn build_desktop_mixes(
    stats_db: StatsDb,
    cache_db: Option<CacheDb>,
    req: DesktopMixRequest,
) -> Result<Vec<MixSnapshot>> {
    let force_refresh = req.force_refresh;
    tokio::task::spawn_blocking(move || {
        let input = prepare_mix_input(&stats_db, cache_db.as_ref(), req);
        MixEngine::new(&stats_db)
            .generate_all(&input, force_refresh)
            .map_err(|err| anyhow::anyhow!("failed to build desktop mixes: {err}"))
    })
    .await
    .map_err(|err| anyhow::anyhow!("desktop mix build task failed: {err}"))?
}

/// Rotates the deterministic seed for a single personalized mix on desktop.
pub async fn refresh_desktop_mix(
    stats_db: StatsDb,
    cache_db: Option<CacheDb>,
    mix_id: String,
    req: DesktopMixRequest,
) -> Result<Option<MixSnapshot>> {
    tokio::task::spawn_blocking(move || {
        let input = prepare_mix_input(&stats_db, cache_db.as_ref(), req);
        MixEngine::new(&stats_db)
            .refresh_one(&mix_id, &input)
            .map_err(|err| anyhow::anyhow!("failed to refresh desktop mix '{mix_id}': {err}"))
    })
    .await
    .map_err(|err| anyhow::anyhow!("desktop mix refresh task failed: {err}"))?
}

/// Records a mix impression, play, skip, or dismissal for cooldown and bandit attribution.
pub async fn record_desktop_mix_exposure(
    stats_db: StatsDb,
    canonical_key: String,
    mix_id: String,
    outcome: &str,
) {
    if canonical_key.trim().is_empty() || mix_id.trim().is_empty() {
        return;
    }
    let outcome_owned = outcome.to_string();
    let _ = tokio::task::spawn_blocking(move || {
        let now_unix = now_unix_secs();
        if let Err(err) =
            stats_db.record_mix_exposure(&canonical_key, &mix_id, now_unix, &outcome_owned)
        {
            tracing::debug!(
                event = "desktop_mix_exposure_failed",
                mix_id = %mix_id,
                error = %err,
                "failed recording desktop mix exposure"
            );
        }
    })
    .await;
}

/// Updates both the circadian `time_bucket` and `TIME_BUCKET_ALL` CLAP taste clusters
/// for a playback or feedback event.
pub async fn update_desktop_taste_from_event(
    stats_db: StatsDb,
    cache_db: Option<CacheDb>,
    track_id: String,
    outcome: &str,
    local_hour: Option<u8>,
    scope: String,
) {
    let signal_weight = match outcome.trim().to_ascii_lowercase().as_str() {
        "completed" | "liked" => 1.0_f32,
        "partial" => 0.4_f32,
        "early_skip" | "earlyskip" | "disliked" => -0.8_f32,
        _ => return,
    };
    let Some(cache) = cache_db else {
        return;
    };
    let _ = tokio::task::spawn_blocking(move || {
        if stats_db.is_history_paused().unwrap_or(false) {
            return;
        }
        let Ok(Some(clap)) = cache.get_clap_embedding(&track_id) else {
            return;
        };
        let embedding = decode_embedding_fp16(&clap.embedding_fp16);
        let clean_scope = if scope.trim().is_empty() {
            "global"
        } else {
            scope.trim()
        };
        let now_unix = now_unix_secs();
        let mut buckets = vec![TIME_BUCKET_ALL];
        if let Some(hour) = local_hour {
            let circadian = TimeBucket::from_hour(hour).index() as u8;
            if circadian != TIME_BUCKET_ALL {
                buckets.push(circadian);
            }
        }
        for time_bucket in buckets {
            let Ok(mut clusters) = stats_db.list_taste_clusters(clean_scope, Some(time_bucket))
            else {
                continue;
            };
            let input = ClusterUpdateInput {
                scope: clean_scope,
                time_bucket,
                model_version: clap.model_version,
                embedding: &embedding,
                anchors: &clap.anchor_scores,
                energy: None,
                bpm: None,
                signal_weight,
                now_unix,
            };
            if let Some(updated) = update_taste_cluster_for_event(&mut clusters, &input) {
                if let Err(err) = stats_db.upsert_taste_cluster(&updated) {
                    tracing::debug!(
                        event = "desktop_taste_cluster_upsert_failed",
                        scope = %clean_scope,
                        time_bucket,
                        error = %err,
                        "failed updating desktop taste cluster"
                    );
                }
            }
        }
    })
    .await;
}

/// Applies a contextual bandit reward update for `bucket_key` in `stats_db`.
pub async fn update_desktop_bandit_reward(stats_db: StatsDb, bucket_key: String, reward: f32) {
    if bucket_key.trim().is_empty() || !reward.is_finite() {
        return;
    }
    let _ = tokio::task::spawn_blocking(move || {
        let now_unix = now_unix_secs();
        let mut state = match stats_db.get_mix_bandit_state(&bucket_key) {
            Ok(Some(existing)) => existing,
            Ok(None) => BanditStateRecord::default_for_bucket(&bucket_key, now_unix),
            Err(err) => {
                tracing::debug!(
                    event = "desktop_bandit_read_failed",
                    bucket_key = %bucket_key,
                    error = %err,
                    "failed loading desktop bandit state"
                );
                return;
            }
        };
        update_bandit_reward(&mut state, BanditFeatures::default(), reward, now_unix);
        if let Err(err) = stats_db.upsert_mix_bandit_state(&state) {
            tracing::debug!(
                event = "desktop_bandit_write_failed",
                bucket_key = %bucket_key,
                error = %err,
                "failed saving desktop bandit state"
            );
        }
    })
    .await;
}

#[cfg(test)]
mod tests {
    use super::*;
    use sonata_core::automix::{CLAP_AUDIO_MODEL_VERSION, CLAP_EMBEDDING_DIM};
    use sonata_core::discovery::profile::encode_embedding_fp16;
    use sonata_core::providers::ProviderSource;
    use sonata_core::stats::PlayOutcome;
    use std::path::PathBuf;
    use std::sync::atomic::{AtomicU64, Ordering};

    static TEST_SEQ: AtomicU64 = AtomicU64::new(0);

    fn temp_dir(tag: &str) -> PathBuf {
        let seq = TEST_SEQ.fetch_add(1, Ordering::Relaxed);
        let dir = std::env::temp_dir().join(format!(
            "sonata_rt_pmix_{tag}_{}_{}",
            std::process::id(),
            seq
        ));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).expect("create temp dir");
        dir
    }

    fn make_track(id: &str, title: &str, artist: &str) -> Track {
        Track {
            id: id.to_string(),
            title: title.to_string(),
            artist: artist.to_string(),
            album: "Test Album".to_string(),
            duration_secs: Some(200),
            thumbnail_url: None,
            source: ProviderSource::YouTubeMusic,
            audio_badge: None,
            set_video_id: None,
            liked: false,
            album_id: None,
            is_explicit: false,
        }
    }

    fn seed_clap(cache_db: &CacheDb, track: &Track) {
        let mut emb = vec![0.0_f32; CLAP_EMBEDDING_DIM];
        emb[0] = 0.8;
        emb[1] = 0.6;
        let fp16 = encode_embedding_fp16(&emb);
        let key = canonical_track_key(&track.title, &track.artist);
        cache_db
            .upsert_clap_embedding(
                &track.id,
                &key,
                CLAP_AUDIO_MODEL_VERSION,
                &fp16,
                r#"[["ambient",0.9]]"#,
            )
            .expect("seed clap embedding");
    }

    #[tokio::test]
    async fn mix_lab_smoke() {
        let dir = temp_dir("mix_lab");
        let stats_db = StatsDb::open_at(&dir.join("stats.db")).expect("open stats db");
        let cache_db = CacheDb::open_at(&dir.join("cache.db")).expect("open cache db");
        let now = now_unix_secs() as u64;

        let tracks = vec![
            make_track("t1", "Echoes", "Drift"),
            make_track("t2", "Pulse", "Drift"),
            make_track("t3", "Nightfall", "Sol"),
        ];
        for t in &tracks {
            seed_clap(&cache_db, t);
            stats_db
                .record_play_with_outcome_and_thumb(
                    &t.id,
                    &t.title,
                    &t.artist,
                    &t.album,
                    "ytm",
                    200,
                    195,
                    now.saturating_sub(60),
                    PlayOutcome::Completed,
                    Some(21),
                    true,
                    None,
                )
                .expect("record play");
        }

        let req = DesktopMixRequest {
            candidates: tracks,
            liked_track_ids: HashSet::from(["t1".to_string()]),
            disliked_track_ids: HashSet::new(),
            local_hour: Some(21),
            scope_key: "desktop".to_string(),
            clap_enabled: true,
            discovery_enabled: true,
            force_refresh: true,
        };

        let mixes = build_desktop_mixes(stats_db.clone(), Some(cache_db.clone()), req.clone())
            .await
            .expect("build mixes");
        assert!(!mixes.is_empty());

        let refreshed = refresh_desktop_mix(stats_db, Some(cache_db), "on_repeat".to_string(), req)
            .await
            .expect("refresh mix");
        assert!(refreshed.is_some());

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn taste_clusters_sync() {
        let dir = temp_dir("taste_sync");
        let stats_db = StatsDb::open_at(&dir.join("stats.db")).expect("open stats db");
        let cache_db = CacheDb::open_at(&dir.join("cache.db")).expect("open cache db");
        let track = make_track("t9", "Horizon", "Mira");
        seed_clap(&cache_db, &track);

        update_desktop_taste_from_event(
            stats_db.clone(),
            Some(cache_db),
            track.id,
            "completed",
            Some(20),
            "desktop".to_string(),
        )
        .await;

        let evening = TimeBucket::from_hour(20).index() as u8;
        let bucket_rows = stats_db
            .list_taste_clusters("desktop", Some(evening))
            .expect("list circadian clusters");
        let all_rows = stats_db
            .list_taste_clusters("desktop", Some(TIME_BUCKET_ALL))
            .expect("list all-hours clusters");
        assert_eq!(bucket_rows.len(), 1);
        assert_eq!(all_rows.len(), 1);

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn bandit_nudge() {
        let dir = temp_dir("bandit_nudge");
        let stats_db = StatsDb::open_at(&dir.join("stats.db")).expect("open stats db");

        update_desktop_bandit_reward(stats_db.clone(), "discovery:2".to_string(), 0.9).await;
        let state = stats_db
            .get_mix_bandit_state("discovery:2")
            .expect("read bandit state")
            .expect("bandit state persisted");
        assert_eq!(state.updates, 1);
        assert!(state.reward_ema > 0.0);

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn exposure_logs_once() {
        let dir = temp_dir("exposure");
        let stats_db = StatsDb::open_at(&dir.join("stats.db")).expect("open stats db");

        record_desktop_mix_exposure(
            stats_db.clone(),
            "echoes|drift".to_string(),
            "discovery".to_string(),
            "played",
        )
        .await;
        let rows = stats_db
            .list_recent_mix_exposures(0)
            .expect("list exposures");
        assert_eq!(rows.len(), 1);
        assert_eq!(rows[0].canonical_key, "echoes|drift");
        assert_eq!(rows[0].mix_id, "discovery");
        assert_eq!(rows[0].outcome, "played");

        let _ = std::fs::remove_dir_all(&dir);
    }
}
