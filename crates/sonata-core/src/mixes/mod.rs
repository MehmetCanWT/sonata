//! Offline-first, deterministic, explainable Personalized User Mixes engine (`sonata-core`).
//!
//! Zero network or UI dependencies: consumes local SQLite `stats.db` (v4) play outcomes,
//! exclusions, exposure history, resolved discovery candidates, candidate track pools (local
//! library + active provider library/history/shelves), optional CLAP embeddings, and optional
//! `automix` acoustic analysis (`bpm`, `vocal_activity`, `loudness_rms_db`) to build:
//! 1. **On Repeat** (`on_repeat`): short-term exponential decay heavy rotation.
//! 2. **Forgotten Favorites** (`forgotten`): dormancy sigmoid curve over historically loved tracks.
//! 3. **Discovery** (`discovery`): strictly unheard tracks from ListenBrainz/Last.fm discovery,
//!    session graph, and multi-cluster CLAP similarity ranked with contextual-bandit weights.
//! 4. **Time of Day** (`time_of_day`): circadian Laplace-smoothed listening fit.
//! 5. **Taste Cluster Mixes** (`cluster:0..N`): PMI session co-occurrence + CLAP taste clusters.

use crate::automix::sonata_models::ClapAnalysis;
use crate::discovery::profile::{
    cosine_similarity, update_taste_cluster_for_event, BanditStateRecord, ClusterUpdateInput,
    TasteClusterRecord, TIME_BUCKET_ALL,
};
use crate::error::CoreError;
use crate::providers::Track;
use crate::stats::{
    canonical_track_key, normalize_artist_key, MixExclusion, PlayEventRecord, PlayOutcome, StatsDb,
    StoredDiscoveryCandidate, StoredMixSnapshot,
};
use serde::{Deserialize, Serialize};
use std::collections::{HashMap, HashSet};
use std::path::Path;
use std::time::{SystemTime, UNIX_EPOCH};

mod single;
use single::build_single_mix;
use single::MixBuildContext;

pub const MIX_CONFIG_VERSION: u32 = 7;
pub const DEFAULT_MIX_TRACK_LIMIT: usize = 50;
const COLD_START_MIN_VALID_PLAYS: usize = 10;
const COLD_START_MIN_LIKES: usize = 3;
const DISCOVERY_UNHEARD_DAYS: u64 = 90;
const EXPOSURE_COOLDOWN_DAYS: u64 = 14;
const EXPOSURE_COOLDOWN_PENALTY: f64 = 0.30;
const MMR_LAMBDA: f64 = 0.68;

/// Category of personalized mix produced by [`MixEngine`].
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum MixKind {
    OnRepeat,
    ForgottenFavorites,
    Discovery,
    TimeOfDay,
    TasteCluster,
    ChillFocus,
    EnergyBoost,
}

/// Circadian listening bucket derived from local wall-clock hour (`0..=23`).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum TimeBucket {
    Morning,   // 06:00 - 11:59
    Afternoon, // 12:00 - 17:59
    Evening,   // 18:00 - 22:59
    LateNight, // 23:00 - 05:59
}

impl TimeBucket {
    pub fn from_hour(hour: u8) -> Self {
        match hour % 24 {
            6..=11 => Self::Morning,
            12..=17 => Self::Afternoon,
            18..=22 => Self::Evening,
            _ => Self::LateNight,
        }
    }

    pub fn index(self) -> usize {
        match self {
            Self::Morning => 0,
            Self::Afternoon => 1,
            Self::Evening => 2,
            Self::LateNight => 3,
        }
    }
}

/// Data-backed explanation ("Why is this track here?") localized by each client UI.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
pub enum MixReason {
    PlayedRecently {
        count: u32,
        days: u32,
    },
    ForgottenFavorite {
        days_since_last: u32,
        total_completed: u32,
    },
    LikedFavorite,
    SessionNeighbor {
        seed_title: String,
    },
    SimilarArtistInLibrary {
        seed_artist: String,
    },
    AcousticMatch {
        bpm: Option<u32>,
    },
    TimeOfDayFit {
        bucket: TimeBucket,
    },
    DiscoveredFromSeed {
        seed_title: String,
    },
    MoodClusterMatch {
        mood_label: String,
    },
    ListenBrainzExplore,
    ColdStartRecentlyAdded,
}

/// Optional acoustic features sourced from `sonata-core::automix` analysis cache.
#[derive(Debug, Clone, Copy, Default, Serialize, Deserialize)]
pub struct AcousticHint {
    pub bpm: f32,
    pub loudness_rms_db: f32,
    pub vocal_ratio: f32,
}

/// Single ranked track entry inside a [`MixSnapshot`].
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct MixTrack {
    pub track: Track,
    pub score: f32,
    pub reason: MixReason,
    pub cluster_id: Option<u16>,
}

/// Persisted deterministic snapshot of a single personalized mix.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct MixSnapshot {
    pub id: String,
    pub kind: MixKind,
    pub title: String,
    pub subtitle: String,
    pub seed: u64,
    pub config_version: u32,
    pub generated_at_unix: u64,
    pub is_personalized: bool,
    pub skipped_missing_count: u32,
    #[serde(default)]
    pub used_clap_count: u32,
    #[serde(default)]
    pub used_listening_events: u32,
    pub tracks: Vec<MixTrack>,
}

/// Inputs passed into [`MixEngine::generate_all`] or [`MixEngine::refresh_one`].
#[derive(Debug, Clone)]
pub struct MixBuildInput {
    pub candidates: Vec<Track>,
    pub liked_track_ids: HashSet<String>,
    pub disliked_track_ids: HashSet<String>,
    pub acoustic_by_track_id: HashMap<String, AcousticHint>,
    pub acoustic_by_canonical_key: HashMap<String, AcousticHint>,
    pub clap_by_track_id: HashMap<String, ClapAnalysis>,
    pub clap_by_canonical_key: HashMap<String, ClapAnalysis>,
    pub cover_url_by_track_id: HashMap<String, String>,
    pub local_hour: Option<u8>,
    pub now_unix: Option<u64>,
    pub track_limit: usize,
    pub scope_key: String,
    pub clap_enabled: bool,
    pub discovery_enabled: bool,
}

impl Default for MixBuildInput {
    fn default() -> Self {
        Self {
            candidates: Vec::new(),
            liked_track_ids: HashSet::new(),
            disliked_track_ids: HashSet::new(),
            acoustic_by_track_id: HashMap::new(),
            acoustic_by_canonical_key: HashMap::new(),
            clap_by_track_id: HashMap::new(),
            clap_by_canonical_key: HashMap::new(),
            cover_url_by_track_id: HashMap::new(),
            local_hour: None,
            now_unix: None,
            track_limit: 0,
            scope_key: String::new(),
            clap_enabled: true,
            discovery_enabled: true,
        }
    }
}

/// Pure-Rust deterministic `SplitMix64` PRNG for reproducible seeded tie-breaking and refresh.
#[derive(Debug, Clone)]
pub struct SplitMix64 {
    state: u64,
}

impl SplitMix64 {
    pub fn new(seed: u64) -> Self {
        Self {
            state: if seed == 0 {
                0x9E37_79B9_7F4A_7C15
            } else {
                seed
            },
        }
    }

    pub fn next_u64(&mut self) -> u64 {
        self.state = self.state.wrapping_add(0x9E37_79B9_7F4A_7C15);
        let mut z = self.state;
        z = (z ^ (z >> 30)).wrapping_mul(0xBF58_476D_1CE4_E5B9);
        z = (z ^ (z >> 27)).wrapping_mul(0x94D0_49BB_1331_11EB);
        z ^ (z >> 31)
    }

    pub fn next_f32(&mut self) -> f32 {
        ((self.next_u64() >> 40) as f32) / ((1u64 << 24) as f32)
    }
}

#[derive(Debug, Clone)]
struct TrackSignal {
    short_term_score: f64,
    long_term_score: f64,
    completed_decay_weight: f64,
    partial_decay_weight: f64,
    completed_count: u32,
    partial_count: u32,
    skip_count: u32,
    recent_7d_plays: u32,
    last_played_unix: u64,
    time_buckets: [u32; 4],
    sessions: HashSet<u64>,
}

impl Default for TrackSignal {
    fn default() -> Self {
        Self {
            short_term_score: 0.0,
            long_term_score: 0.0,
            completed_decay_weight: 0.0,
            partial_decay_weight: 0.0,
            completed_count: 0,
            partial_count: 0,
            skip_count: 0,
            recent_7d_plays: 0,
            last_played_unix: 0,
            time_buckets: [0; 4],
            sessions: HashSet::new(),
        }
    }
}

#[derive(Debug, Clone)]
struct CandidateEntry {
    track: Track,
    canonical_key: String,
    artist_key: String,
    album_key: String,
    liked: bool,
    order_idx: usize,
    acoustic: Option<AcousticHint>,
    clap: Option<ClapAnalysis>,
    discovery_meta: Option<DiscoveryCandidateMeta>,
}

#[derive(Debug, Clone)]
struct DiscoveryCandidateMeta {
    source: String,
    seed_title: Option<String>,
    collab_score: f32,
}

/// Offline-first Personalized Mix Engine backed by SQLite `StatsDb`.
pub struct MixEngine<'a> {
    stats: &'a StatsDb,
}

impl<'a> MixEngine<'a> {
    pub fn new(stats: &'a StatsDb) -> Self {
        Self { stats }
    }

    fn load_runtime_context(
        &self,
        input: &MixBuildInput,
        now_unix: u64,
    ) -> Result<RuntimeMixContext, CoreError> {
        let events = self.stats.query_play_events_for_mixes(2_500)?;
        let exclusions = self.stats.list_mix_exclusions()?;
        let db_disliked = self.stats.list_disliked_keys().unwrap_or_default();
        let db_liked = self.stats.list_liked_keys().unwrap_or_default();
        let (max_event_id, feedback_updated_at) =
            self.stats.current_history_watermark().unwrap_or((0, 0));
        let now_i64 = now_unix.min(i64::MAX as u64) as i64;
        let exposures = self.stats.list_recent_mix_exposures(0).unwrap_or_default();
        let mut dismissed_keys = HashSet::new();
        let mut recent_exposed_keys = HashSet::new();
        let cooldown_cutoff = now_unix.saturating_sub(EXPOSURE_COOLDOWN_DAYS * 86_400) as i64;
        for exp in exposures {
            let ck = exp.canonical_key.trim().to_lowercase();
            if ck.is_empty() {
                continue;
            }
            if exp.outcome == "dismissed" {
                dismissed_keys.insert(ck);
            } else if exp.shown_at_unix >= cooldown_cutoff {
                recent_exposed_keys.insert(ck);
            }
        }
        let discovery_rows = if input.discovery_enabled {
            self.stats
                .list_discovery_candidates(Some("resolved"), now_i64, 500)
                .unwrap_or_default()
        } else {
            Vec::new()
        };
        let scope = if input.scope_key.trim().is_empty() {
            "global"
        } else {
            input.scope_key.trim()
        };
        let time_bucket = TimeBucket::from_hour(input.local_hour.unwrap_or(14));
        let mut taste_clusters = self
            .stats
            .list_taste_clusters(scope, Some(time_bucket.index() as u8))
            .unwrap_or_default();
        if taste_clusters.is_empty() {
            taste_clusters = self
                .stats
                .list_taste_clusters(scope, Some(TIME_BUCKET_ALL))
                .unwrap_or_default();
        }
        let bandit_bucket = format!("discovery:{}", time_bucket.index());
        let bandit_state = self
            .stats
            .get_mix_bandit_state(&bandit_bucket)
            .ok()
            .flatten()
            .unwrap_or_else(|| BanditStateRecord::default_for_bucket(bandit_bucket, now_i64));
        Ok(RuntimeMixContext {
            events,
            exclusions,
            db_disliked,
            db_liked,
            max_event_id,
            feedback_updated_at,
            dismissed_keys,
            recent_exposed_keys,
            discovery_rows,
            taste_clusters,
            bandit_state,
            time_bucket,
        })
    }

    fn persist_taste_clusters(&self, clusters: &[TasteClusterRecord]) {
        if clusters.is_empty() || self.stats.is_history_paused().unwrap_or(false) {
            return;
        }
        for cluster in clusters {
            let _ = self.stats.upsert_taste_cluster(cluster);
        }
    }

    /// Generates (or loads cached deterministic) personalized mixes for the active pool.
    pub fn generate_all(
        &self,
        input: &MixBuildInput,
        force_refresh: bool,
    ) -> Result<Vec<MixSnapshot>, CoreError> {
        let now_unix = input.now_unix.unwrap_or_else(now_unix_secs);
        let ctx = self.load_runtime_context(input, now_unix)?;
        let base_seed = derive_day_seed(now_unix);

        let prepared = prepare_state(input, &ctx, now_unix);
        self.persist_taste_clusters(&prepared.taste_clusters);

        let watermark = build_mix_watermark(
            ctx.max_event_id,
            ctx.feedback_updated_at,
            input,
            prepared.used_clap_count,
            ctx.time_bucket,
        );
        let scope_key = input.scope_key.trim();

        let mix_specs: Vec<(String, MixKind, Option<u16>)> = vec![
            ("on_repeat".to_string(), MixKind::OnRepeat, None),
            ("forgotten".to_string(), MixKind::ForgottenFavorites, None),
            ("discovery".to_string(), MixKind::Discovery, None),
            ("time_of_day".to_string(), MixKind::TimeOfDay, None),
            ("daily_1".to_string(), MixKind::TasteCluster, Some(0)),
            ("daily_2".to_string(), MixKind::TasteCluster, Some(1)),
            ("chill_focus".to_string(), MixKind::ChillFocus, None),
            ("energy_boost".to_string(), MixKind::EnergyBoost, None),
        ];

        let mut snapshots = Vec::with_capacity(mix_specs.len());
        let mut to_persist: Vec<StoredMixSnapshot> = Vec::new();
        for (idx, (mix_id, kind, cluster_id)) in mix_specs.into_iter().enumerate() {
            let cached = self.stats.load_mix_snapshot(&mix_id)?;
            if !force_refresh {
                if let Some(ref c) = cached {
                    let watermark_ok = c.config_version == MIX_CONFIG_VERSION
                        && c.scope_key == scope_key
                        && c.history_watermark == watermark;
                    if watermark_ok {
                        if let Ok(mut cached_tracks) =
                            serde_json::from_str::<Vec<MixTrack>>(&c.tracks_json)
                        {
                            let mut skipped_missing = 0u32;
                            cached_tracks.retain(|mt| {
                                if is_missing_local_file(&mt.track) {
                                    skipped_missing += 1;
                                    return false;
                                }
                                !prepared.is_track_excluded(&mt.track)
                            });
                            for mt in &mut cached_tracks {
                                let hydrated = resolve_mix_cover(
                                    mt.track.thumbnail_url.as_deref(),
                                    &mt.track.id,
                                    &mt.track.title,
                                    &mt.track.artist,
                                    &prepared.cover_by_id,
                                    &prepared.cover_by_canon,
                                );
                                if hydrated.is_some() && mt.track.thumbnail_url != hydrated {
                                    mt.track.thumbnail_url = hydrated;
                                }
                            }
                            let was_cold_start_only = !cached_tracks.is_empty()
                                && cached_tracks.iter().all(|mt| {
                                    matches!(mt.reason, MixReason::ColdStartRecentlyAdded)
                                });
                            if !cached_tracks.is_empty()
                                && (!prepared.is_personalized || !was_cold_start_only)
                            {
                                snapshots.push(MixSnapshot {
                                    id: mix_id,
                                    kind,
                                    title: c.title.clone(),
                                    subtitle: c.subtitle.clone(),
                                    seed: c.seed,
                                    config_version: c.config_version,
                                    generated_at_unix: c.generated_at_unix,
                                    is_personalized: prepared.is_personalized,
                                    skipped_missing_count: skipped_missing
                                        .max(prepared.skipped_missing_count),
                                    used_clap_count: prepared.used_clap_count,
                                    used_listening_events: prepared.used_listening_events,
                                    tracks: cached_tracks,
                                });
                                continue;
                            }
                        }
                    }
                }
            }

            let default_seed = base_seed ^ (idx as u64 + 1).wrapping_mul(0x517C_C1B7_2722_0A95);
            let seed = if force_refresh {
                rotate_seed(
                    cached.as_ref().map(|s| s.seed).unwrap_or(default_seed),
                    now_unix,
                )
            } else {
                default_seed
            };

            let built = build_single_mix(
                &mix_id,
                kind,
                cluster_id,
                MixBuildContext {
                    seed,
                    now_unix,
                    local_hour: input.local_hour,
                    track_limit: input.track_limit,
                },
                &prepared,
            );
            if !built.tracks.is_empty() {
                if let Ok(tracks_json) = serde_json::to_string(&built.tracks) {
                    to_persist.push(StoredMixSnapshot {
                        mix_id: built.id.clone(),
                        config_version: built.config_version,
                        seed: built.seed,
                        generated_at_unix: built.generated_at_unix,
                        title: built.title.clone(),
                        subtitle: built.subtitle.clone(),
                        tracks_json,
                        scope_key: scope_key.to_string(),
                        history_watermark: watermark.clone(),
                    });
                }
                snapshots.push(built);
            }
        }
        if !to_persist.is_empty() {
            let _ = self.stats.save_mix_snapshots(&to_persist);
        }
        Ok(snapshots)
    }

    /// Refreshes a single mix with a rotated deterministic seed without touching other mixes
    /// or the active playback queue.
    pub fn refresh_one(
        &self,
        mix_id: &str,
        input: &MixBuildInput,
    ) -> Result<Option<MixSnapshot>, CoreError> {
        let now_unix = input.now_unix.unwrap_or_else(now_unix_secs);
        let ctx = self.load_runtime_context(input, now_unix)?;
        let prepared = prepare_state(input, &ctx, now_unix);
        self.persist_taste_clusters(&prepared.taste_clusters);
        let watermark = build_mix_watermark(
            ctx.max_event_id,
            ctx.feedback_updated_at,
            input,
            prepared.used_clap_count,
            ctx.time_bucket,
        );

        let (kind, cluster_id) = match mix_id.trim() {
            "on_repeat" => (MixKind::OnRepeat, None),
            "forgotten" => (MixKind::ForgottenFavorites, None),
            "discovery" => (MixKind::Discovery, None),
            "time_of_day" => (MixKind::TimeOfDay, None),
            "daily_1" => (MixKind::TasteCluster, Some(0)),
            "daily_2" => (MixKind::TasteCluster, Some(1)),
            "chill_focus" => (MixKind::ChillFocus, None),
            "energy_boost" => (MixKind::EnergyBoost, None),
            other => {
                if let Some(raw_idx) = other.strip_prefix("cluster:") {
                    let parsed = raw_idx.parse::<u16>().unwrap_or(0);
                    (MixKind::TasteCluster, Some(parsed))
                } else {
                    return Ok(None);
                }
            }
        };

        let prev_seed = self
            .stats
            .load_mix_snapshot(mix_id)?
            .map(|s| s.seed)
            .unwrap_or_else(|| derive_day_seed(now_unix));
        let next_seed = rotate_seed(prev_seed, now_unix);

        let built = build_single_mix(
            mix_id.trim(),
            kind,
            cluster_id,
            MixBuildContext {
                seed: next_seed,
                now_unix,
                local_hour: input.local_hour,
                track_limit: input.track_limit,
            },
            &prepared,
        );
        if built.tracks.is_empty() {
            return Ok(None);
        }
        let _ = self.persist_snapshot(&built, input.scope_key.trim(), &watermark);
        Ok(Some(built))
    }

    fn persist_snapshot(
        &self,
        snap: &MixSnapshot,
        scope_key: &str,
        watermark: &str,
    ) -> Result<(), CoreError> {
        let tracks_json =
            serde_json::to_string(&snap.tracks).map_err(|e| CoreError::cache(e.to_string()))?;
        self.stats.save_mix_snapshot(&StoredMixSnapshot {
            mix_id: snap.id.clone(),
            config_version: snap.config_version,
            seed: snap.seed,
            generated_at_unix: snap.generated_at_unix,
            title: snap.title.clone(),
            subtitle: snap.subtitle.clone(),
            tracks_json,
            scope_key: scope_key.to_string(),
            history_watermark: watermark.to_string(),
        })
    }
}

struct ClusterDescriptor {
    artists: Vec<String>,
    artist_keys: HashSet<String>,
}

type SessionNeighbors = HashMap<String, (String, f64)>;
type ArtistClusters = HashMap<String, u16>;

struct RuntimeMixContext {
    events: Vec<PlayEventRecord>,
    exclusions: Vec<MixExclusion>,
    db_disliked: Vec<String>,
    db_liked: Vec<String>,
    max_event_id: i64,
    feedback_updated_at: i64,
    dismissed_keys: HashSet<String>,
    recent_exposed_keys: HashSet<String>,
    discovery_rows: Vec<StoredDiscoveryCandidate>,
    taste_clusters: Vec<TasteClusterRecord>,
    bandit_state: BanditStateRecord,
    time_bucket: TimeBucket,
}

struct PreparedMixState {
    candidates: Vec<CandidateEntry>,
    signals_by_key: HashMap<String, TrackSignal>,
    artist_affinity: HashMap<String, f64>,
    artist_display_name: HashMap<String, String>,
    session_neighbors: SessionNeighbors, // target_key -> (seed_title, pmi)
    artist_cluster: ArtistClusters,
    cluster_descriptors: Vec<ClusterDescriptor>,
    excluded_tracks: HashSet<String>,
    excluded_artists: HashSet<String>,
    recent_exposed_keys: HashSet<String>,
    cover_by_id: HashMap<String, String>,
    cover_by_canon: HashMap<String, String>,
    taste_clusters: Vec<TasteClusterRecord>,
    bandit_state: BanditStateRecord,
    used_clap_count: u32,
    used_listening_events: u32,
    is_personalized: bool,
    skipped_missing_count: u32,
}

const DEEZER_EMPTY_MD5: &str = "d41d8cd98f00b204e9800998ecf8427e";

fn normalize_valid_cover(url: Option<&str>) -> Option<String> {
    let trimmed = url?.trim();
    if trimmed.is_empty()
        || trimmed.contains("/images/cover//")
        || trimmed.to_ascii_lowercase().contains(DEEZER_EMPTY_MD5)
    {
        return None;
    }
    Some(trimmed.replace("e-cdns-images.dzcdn.net", "cdn-images.dzcdn.net"))
}

fn resolve_mix_cover(
    existing: Option<&str>,
    track_id: &str,
    title: &str,
    artist: &str,
    cover_by_id: &HashMap<String, String>,
    cover_by_canon: &HashMap<String, String>,
) -> Option<String> {
    if let Some(valid) = normalize_valid_cover(existing) {
        return Some(valid);
    }
    if let Some(url) = cover_by_id.get(track_id) {
        return Some(url.clone());
    }
    let canon = canonical_track_key(title, artist);
    if !canon.is_empty() {
        if let Some(url) = cover_by_canon.get(&canon) {
            return Some(url.clone());
        }
    }
    if crate::providers::is_valid_ytm_video_id(track_id) {
        return Some(format!("https://i.ytimg.com/vi/{track_id}/hqdefault.jpg"));
    }
    None
}

impl PreparedMixState {
    fn is_track_excluded(&self, track: &Track) -> bool {
        let canon = canonical_track_key(&track.title, &track.artist);
        let artist_key = normalize_artist_key(&track.artist);
        self.excluded_tracks.contains(&track.id.to_lowercase())
            || (!canon.is_empty() && self.excluded_tracks.contains(&canon))
            || (!artist_key.is_empty() && self.excluded_artists.contains(&artist_key))
    }
}

fn is_missing_local_file(track: &Track) -> bool {
    let Some(raw) = track.id.strip_prefix("local:") else {
        return false;
    };
    let clean = raw.trim().strip_prefix("file://").unwrap_or(raw.trim());
    if clean.is_empty() || clean.starts_with("content://") {
        return false;
    }
    !Path::new(clean).exists()
}

fn lookup_acoustic(
    track_id: &str,
    canon: &str,
    by_id: &HashMap<String, AcousticHint>,
    by_canon: &HashMap<String, AcousticHint>,
) -> Option<AcousticHint> {
    by_id.get(track_id).copied().or_else(|| {
        (!canon.is_empty())
            .then(|| by_canon.get(canon).copied())
            .flatten()
    })
}

fn lookup_clap(
    enabled: bool,
    track_id: &str,
    canon: &str,
    by_id: &HashMap<String, ClapAnalysis>,
    by_canon: &HashMap<String, ClapAnalysis>,
) -> Option<ClapAnalysis> {
    if !enabled {
        return None;
    }
    by_id.get(track_id).cloned().or_else(|| {
        (!canon.is_empty())
            .then(|| by_canon.get(canon).cloned())
            .flatten()
    })
}

fn prepare_state(
    input: &MixBuildInput,
    ctx: &RuntimeMixContext,
    now_unix: u64,
) -> PreparedMixState {
    let events = &ctx.events;
    let mut excluded_tracks: HashSet<String> = HashSet::new();
    let mut excluded_artists: HashSet<String> = HashSet::new();
    for ex in &ctx.exclusions {
        if ex.scope == "artist" {
            excluded_artists.insert(ex.key.trim().to_lowercase());
            excluded_artists.insert(normalize_artist_key(&ex.key));
        } else {
            excluded_tracks.insert(ex.key.trim().to_lowercase());
        }
    }
    for key in &input.disliked_track_ids {
        let clean = key.trim().to_lowercase();
        if !clean.is_empty() {
            excluded_tracks.insert(clean);
        }
    }
    for key in &ctx.db_disliked {
        let clean = key.trim().to_lowercase();
        if !clean.is_empty() {
            excluded_tracks.insert(clean);
        }
    }
    for key in &ctx.dismissed_keys {
        excluded_tracks.insert(key.clone());
    }
    let db_liked_set: HashSet<String> = ctx
        .db_liked
        .iter()
        .map(|s| s.trim().to_lowercase())
        .filter(|s| !s.is_empty())
        .collect();

    // Map known canonical track keys to display titles for discovery seed explanations.
    let mut title_by_canon: HashMap<String, String> = HashMap::new();
    for ev in events {
        let ck = if ev.canonical_key.is_empty() {
            canonical_track_key(&ev.title, &ev.artist)
        } else {
            ev.canonical_key.clone()
        };
        if !ck.is_empty() && !ev.title.trim().is_empty() {
            title_by_canon
                .entry(ck)
                .or_insert_with(|| ev.title.trim().to_string());
        }
    }
    for track in &input.candidates {
        let ck = canonical_track_key(&track.title, &track.artist);
        if !ck.is_empty() && !track.title.trim().is_empty() {
            title_by_canon
                .entry(ck)
                .or_insert_with(|| track.title.trim().to_string());
        }
    }

    // Index resolved discovery candidates by resolved_track_id and canonical_key.
    let mut discovery_by_id: HashMap<String, DiscoveryCandidateMeta> = HashMap::new();
    let mut discovery_by_canon: HashMap<String, DiscoveryCandidateMeta> = HashMap::new();
    for row in &ctx.discovery_rows {
        let seed_title = row
            .seed_key
            .as_deref()
            .and_then(|sk| title_by_canon.get(sk).cloned());
        let meta = DiscoveryCandidateMeta {
            source: row.source.clone(),
            seed_title,
            collab_score: row.collab_score.clamp(0.0, 1.0),
        };
        if let Some(ref tid) = row.resolved_track_id {
            if !tid.trim().is_empty() {
                discovery_by_id.insert(tid.trim().to_string(), meta.clone());
            }
        }
        if !row.candidate_key.trim().is_empty() {
            discovery_by_canon.insert(row.candidate_key.trim().to_string(), meta);
        }
    }

    // Build cover lookup table from cache enrichment, live candidates, and historical play events.
    let mut cover_by_id: HashMap<String, String> = HashMap::new();
    let mut cover_by_canon: HashMap<String, String> = HashMap::new();
    for (id, url) in &input.cover_url_by_track_id {
        if let Some(valid) = normalize_valid_cover(Some(url.as_str())) {
            cover_by_id.entry(id.clone()).or_insert(valid);
        }
    }
    for track in &input.candidates {
        if let Some(valid) = normalize_valid_cover(track.thumbnail_url.as_deref()) {
            cover_by_id
                .entry(track.id.clone())
                .or_insert_with(|| valid.clone());
            let canon = canonical_track_key(&track.title, &track.artist);
            if !canon.is_empty() {
                cover_by_canon.entry(canon).or_insert(valid);
            }
        }
    }
    for ev in events {
        if let Some(valid) = normalize_valid_cover(ev.thumbnail_url.as_deref()) {
            cover_by_id
                .entry(ev.track_id.clone())
                .or_insert_with(|| valid.clone());
            let canon = if ev.canonical_key.is_empty() {
                canonical_track_key(&ev.title, &ev.artist)
            } else {
                ev.canonical_key.clone()
            };
            if !canon.is_empty() {
                cover_by_canon.entry(canon).or_insert(valid);
            }
        }
    }

    // Build deduplicated candidate pool (checking local file existence & exclusions).
    let mut candidates = Vec::new();
    let mut seen_ids = HashSet::new();
    let mut seen_canon = HashSet::new();
    let mut skipped_missing_count = 0u32;
    let mut artist_display_name: HashMap<String, String> = HashMap::new();

    for (idx, track) in input.candidates.iter().enumerate() {
        if track.id.trim().is_empty() || track.title.trim().is_empty() {
            continue;
        }
        if is_missing_local_file(track) {
            skipped_missing_count += 1;
            continue;
        }
        let canon = canonical_track_key(&track.title, &track.artist);
        let artist_key = normalize_artist_key(&track.artist);
        if excluded_tracks.contains(&track.id.to_lowercase())
            || (!canon.is_empty() && excluded_tracks.contains(&canon))
            || (!artist_key.is_empty() && excluded_artists.contains(&artist_key))
        {
            continue;
        }
        if !seen_ids.insert(track.id.clone()) {
            continue;
        }
        if !canon.is_empty() && !seen_canon.insert(canon.clone()) {
            continue;
        }
        if !artist_key.is_empty() && !track.artist.trim().is_empty() {
            artist_display_name
                .entry(artist_key.clone())
                .or_insert_with(|| track.artist.trim().to_string());
        }
        let liked = track.liked
            || input.liked_track_ids.contains(&track.id)
            || db_liked_set.contains(&track.id.to_lowercase())
            || (!canon.is_empty() && db_liked_set.contains(&canon));
        let mut hydrated_track = track.clone();
        hydrated_track.thumbnail_url = resolve_mix_cover(
            hydrated_track.thumbnail_url.as_deref(),
            &hydrated_track.id,
            &hydrated_track.title,
            &hydrated_track.artist,
            &cover_by_id,
            &cover_by_canon,
        );
        candidates.push(CandidateEntry {
            acoustic: lookup_acoustic(
                &track.id,
                &canon,
                &input.acoustic_by_track_id,
                &input.acoustic_by_canonical_key,
            ),
            clap: lookup_clap(
                input.clap_enabled,
                &track.id,
                &canon,
                &input.clap_by_track_id,
                &input.clap_by_canonical_key,
            ),
            discovery_meta: discovery_by_id.get(&track.id).cloned().or_else(|| {
                (!canon.is_empty())
                    .then(|| discovery_by_canon.get(&canon).cloned())
                    .flatten()
            }),
            album_key: crate::playlists::normalize_title_for_dedup(&track.album),
            canonical_key: if canon.is_empty() {
                track.id.to_lowercase()
            } else {
                canon
            },
            artist_key,
            liked,
            order_idx: idx,
            track: hydrated_track,
        });
    }

    // Also include historically played tracks not already in input.candidates (unless local & missing).
    let base_len = candidates.len();
    for (extra_idx, ev) in events.iter().enumerate() {
        if ev.track_id.trim().is_empty() || ev.title.trim().is_empty() {
            continue;
        }
        if ev.outcome == PlayOutcome::Browsed || ev.outcome == PlayOutcome::EarlySkip {
            continue;
        }
        let canon = if ev.canonical_key.is_empty() {
            canonical_track_key(&ev.title, &ev.artist)
        } else {
            ev.canonical_key.clone()
        };
        let artist_key = normalize_artist_key(&ev.artist);
        if excluded_tracks.contains(&ev.track_id.to_lowercase())
            || (!canon.is_empty() && excluded_tracks.contains(&canon))
            || (!artist_key.is_empty() && excluded_artists.contains(&artist_key))
        {
            continue;
        }
        if seen_ids.contains(&ev.track_id) || (!canon.is_empty() && seen_canon.contains(&canon)) {
            continue;
        }
        let synth = Track {
            id: ev.track_id.clone(),
            title: ev.title.clone(),
            artist: ev.artist.clone(),
            album: ev.album.clone(),
            duration_secs: (ev.duration_secs > 0).then_some(ev.duration_secs),
            thumbnail_url: resolve_mix_cover(
                ev.thumbnail_url.as_deref(),
                &ev.track_id,
                &ev.title,
                &ev.artist,
                &cover_by_id,
                &cover_by_canon,
            ),
            source: infer_source_from_id(&ev.track_id),
            audio_badge: None,
            set_video_id: None,
            liked: input.liked_track_ids.contains(&ev.track_id),
            album_id: None,
            is_explicit: false,
        };
        if is_missing_local_file(&synth) {
            skipped_missing_count += 1;
            continue;
        }
        seen_ids.insert(synth.id.clone());
        if !canon.is_empty() {
            seen_canon.insert(canon.clone());
        }
        if !artist_key.is_empty() && !ev.artist.trim().is_empty() {
            artist_display_name
                .entry(artist_key.clone())
                .or_insert_with(|| ev.artist.trim().to_string());
        }
        let synth_liked = input.liked_track_ids.contains(&synth.id)
            || db_liked_set.contains(&synth.id.to_lowercase())
            || (!canon.is_empty() && db_liked_set.contains(&canon));
        candidates.push(CandidateEntry {
            acoustic: lookup_acoustic(
                &synth.id,
                &canon,
                &input.acoustic_by_track_id,
                &input.acoustic_by_canonical_key,
            ),
            clap: lookup_clap(
                input.clap_enabled,
                &synth.id,
                &canon,
                &input.clap_by_track_id,
                &input.clap_by_canonical_key,
            ),
            discovery_meta: discovery_by_id.get(&synth.id).cloned().or_else(|| {
                (!canon.is_empty())
                    .then(|| discovery_by_canon.get(&canon).cloned())
                    .flatten()
            }),
            album_key: crate::playlists::normalize_title_for_dedup(&synth.album),
            canonical_key: if canon.is_empty() {
                synth.id.to_lowercase()
            } else {
                canon
            },
            artist_key,
            liked: synth_liked,
            order_idx: base_len + extra_idx,
            track: synth,
        });
    }

    // Layer 1: Implicit feedback signals + exponential decay + session tracking.
    let mut signals_by_key: HashMap<String, TrackSignal> = HashMap::new();
    let mut artist_affinity: HashMap<String, f64> = HashMap::new();
    let mut session_tracks: HashMap<u64, Vec<(String, String, String)>> = HashMap::new(); // sid -> (canon, title, artist_key)
    let mut valid_play_count = 0usize;
    let mut session_seen_track: HashSet<(u64, String)> = HashSet::new();

    for ev in events {
        let key = if ev.canonical_key.is_empty() {
            canonical_track_key(&ev.title, &ev.artist)
        } else {
            ev.canonical_key.clone()
        };
        if key.is_empty() {
            continue;
        }
        let artist_key = normalize_artist_key(&ev.artist);
        let age_days = now_unix.saturating_sub(ev.played_at_unix) as f64 / 86_400.0;
        let decay_short = (-std::f64::consts::LN_2 * age_days / 7.0).exp();
        let decay_long = (-std::f64::consts::LN_2 * age_days / 45.0).exp();

        let is_repeat_in_session =
            ev.session_id > 0 && !session_seen_track.insert((ev.session_id, key.clone()));
        let mut weight = match ev.outcome {
            PlayOutcome::Completed => {
                valid_play_count += 1;
                if is_repeat_in_session {
                    1.40
                } else {
                    1.00
                }
            }
            PlayOutcome::Partial => {
                valid_play_count += 1;
                0.35
            }
            PlayOutcome::EarlySkip => -0.85,
            PlayOutcome::Browsed => 0.0,
        };
        if ev.manual_select && weight > 0.0 {
            weight += 0.40;
        }

        let entry = signals_by_key.entry(key.clone()).or_default();
        entry.short_term_score += weight * decay_short;
        entry.long_term_score += weight * decay_long;
        match ev.outcome {
            PlayOutcome::Completed => {
                entry.completed_count += 1;
                entry.completed_decay_weight += decay_long;
                if age_days <= 7.0 {
                    entry.recent_7d_plays += 1;
                }
                entry.last_played_unix = entry.last_played_unix.max(ev.played_at_unix);
            }
            PlayOutcome::Partial => {
                entry.partial_count += 1;
                entry.partial_decay_weight += 0.35 * decay_long;
                if age_days <= 7.0 {
                    entry.recent_7d_plays += 1;
                }
                entry.last_played_unix = entry.last_played_unix.max(ev.played_at_unix);
            }
            PlayOutcome::EarlySkip => {
                entry.skip_count += 1;
            }
            PlayOutcome::Browsed => {}
        }
        if let Some(h) = ev.local_hour {
            if matches!(ev.outcome, PlayOutcome::Completed | PlayOutcome::Partial) {
                entry.time_buckets[TimeBucket::from_hour(h).index()] += 1;
            }
        }
        if ev.session_id > 0 && matches!(ev.outcome, PlayOutcome::Completed | PlayOutcome::Partial)
        {
            entry.sessions.insert(ev.session_id);
            session_tracks.entry(ev.session_id).or_default().push((
                key,
                ev.title.clone(),
                artist_key.clone(),
            ));
        }
        if !artist_key.is_empty() && weight != 0.0 {
            *artist_affinity.entry(artist_key).or_insert(0.0) += weight * decay_long;
        }
    }

    // Add explicit like affinity to artists too.
    let mut liked_count = 0usize;
    for c in &candidates {
        if c.liked {
            liked_count += 1;
            if !c.artist_key.is_empty() {
                *artist_affinity.entry(c.artist_key.clone()).or_insert(0.0) += 1.5;
            }
        }
    }

    // Layer 2: PMI session co-occurrence graph + deterministic Label Propagation taste clusters.
    let (session_neighbors, artist_cluster, cluster_descriptors) =
        build_session_clusters(&session_tracks, &artist_affinity, &artist_display_name);

    let is_personalized =
        valid_play_count >= COLD_START_MIN_VALID_PLAYS || liked_count >= COLD_START_MIN_LIKES;

    // Build/update multi-cluster CLAP taste profiles from liked, completed, skipped, and disliked tracks.
    let scope = if input.scope_key.trim().is_empty() {
        "global"
    } else {
        input.scope_key.trim()
    };
    let mut taste_clusters = ctx.taste_clusters.clone();
    if input.clap_enabled {
        let now_i64 = now_unix.min(i64::MAX as u64) as i64;
        let bucket_idx = ctx.time_bucket.index() as u8;
        let disliked_claps = collect_disliked_claps(input, &excluded_tracks);
        update_clusters_from_pool(
            &mut taste_clusters,
            &candidates,
            &signals_by_key,
            &disliked_claps,
            scope,
            bucket_idx,
            now_i64,
        );
    }
    let used_clap_count = candidates.iter().filter(|c| c.clap.is_some()).count() as u32;
    let used_listening_events = events.len() as u32;

    PreparedMixState {
        candidates,
        signals_by_key,
        artist_affinity,
        artist_display_name,
        session_neighbors,
        artist_cluster,
        cluster_descriptors,
        excluded_tracks,
        excluded_artists,
        recent_exposed_keys: ctx.recent_exposed_keys.clone(),
        cover_by_id,
        cover_by_canon,
        taste_clusters,
        bandit_state: ctx.bandit_state.clone(),
        used_clap_count,
        used_listening_events,
        is_personalized,
        skipped_missing_count,
    }
}

fn collect_disliked_claps(
    input: &MixBuildInput,
    excluded_tracks: &HashSet<String>,
) -> Vec<ClapAnalysis> {
    let mut out = Vec::new();
    let mut seen_keys: HashSet<String> = HashSet::new();
    for (id, clap) in &input.clap_by_track_id {
        if clap.embedding.is_empty() {
            continue;
        }
        let lower = id.trim().to_lowercase();
        if excluded_tracks.contains(&lower) && seen_keys.insert(format!("id:{lower}")) {
            out.push(clap.clone());
        }
    }
    for (canon, clap) in &input.clap_by_canonical_key {
        if clap.embedding.is_empty() {
            continue;
        }
        let lower = canon.trim().to_lowercase();
        if excluded_tracks.contains(&lower) && seen_keys.insert(format!("canon:{lower}")) {
            out.push(clap.clone());
        }
    }
    out
}

fn update_clusters_from_pool(
    clusters: &mut Vec<TasteClusterRecord>,
    candidates: &[CandidateEntry],
    signals_by_key: &HashMap<String, TrackSignal>,
    disliked_claps: &[ClapAnalysis],
    scope: &str,
    time_bucket: u8,
    now_unix: i64,
) {
    // Positive pass first so clusters are seeded before negative repulsion applies.
    for c in candidates {
        let Some(ref clap) = c.clap else {
            continue;
        };
        if clap.embedding.is_empty() {
            continue;
        }
        let sig = signals_by_key.get(&c.canonical_key);
        let pos_w = (if c.liked { 2.0 } else { 0.0 })
            + sig
                .map(|s| s.completed_decay_weight.min(5.0) + s.partial_decay_weight.min(2.0))
                .unwrap_or(0.0);
        if pos_w <= 0.0 {
            continue;
        }
        let energy = Some(clap_energy_score(clap));
        let bpm = c.acoustic.filter(|a| a.bpm > 40.0).map(|a| a.bpm);
        let _ = update_taste_cluster_for_event(
            clusters,
            &ClusterUpdateInput {
                scope,
                time_bucket,
                model_version: clap.model_version.max(1),
                embedding: &clap.embedding,
                anchors: &clap.top_anchors,
                energy,
                bpm,
                signal_weight: pos_w as f32,
                now_unix,
            },
        );
    }

    // Negative pass: repel from early-skipped tracks.
    for c in candidates {
        let Some(ref clap) = c.clap else {
            continue;
        };
        if clap.embedding.is_empty() {
            continue;
        }
        let skips = signals_by_key
            .get(&c.canonical_key)
            .map(|s| s.skip_count)
            .unwrap_or(0);
        if skips == 0 {
            continue;
        }
        let repel = (f32::from(skips as u16) * 0.35).min(1.0);
        let _ = update_taste_cluster_for_event(
            clusters,
            &ClusterUpdateInput {
                scope,
                time_bucket,
                model_version: clap.model_version.max(1),
                embedding: &clap.embedding,
                anchors: &[],
                energy: None,
                bpm: None,
                signal_weight: -repel,
                now_unix,
            },
        );
    }

    // Negative pass: repel from disliked / excluded / dismissed tracks.
    for clap in disliked_claps {
        if clap.embedding.is_empty() {
            continue;
        }
        let _ = update_taste_cluster_for_event(
            clusters,
            &ClusterUpdateInput {
                scope,
                time_bucket,
                model_version: clap.model_version.max(1),
                embedding: &clap.embedding,
                anchors: &[],
                energy: None,
                bpm: None,
                signal_weight: -0.8,
                now_unix,
            },
        );
    }
}

fn best_cluster_match(
    clap: &ClapAnalysis,
    clusters: &[TasteClusterRecord],
) -> (f64, Option<String>) {
    let mut best_sim = 0.0f64;
    let mut best_mood: Option<String> = None;
    for cluster in clusters {
        if cluster.pos_centroid.len() != clap.embedding.len() {
            continue;
        }
        let pos = f64::from(cosine_similarity(&clap.embedding, &cluster.pos_centroid));
        let neg_pen = cluster
            .neg_centroid
            .as_deref()
            .filter(|n| n.len() == clap.embedding.len())
            .map(|n| f64::from(cosine_similarity(&clap.embedding, n)).max(0.0) * 0.35)
            .unwrap_or(0.0);
        let effective = (pos - neg_pen).clamp(-1.0, 1.0);
        if effective > best_sim {
            best_sim = effective;
            best_mood = cluster.mood_profile.first().map(|(label, _)| label.clone());
        }
    }
    (best_sim, best_mood)
}

fn cluster_mood_overlap(clap: &ClapAnalysis, clusters: &[TasteClusterRecord]) -> f64 {
    if clap.top_anchors.is_empty() || clusters.is_empty() {
        return 0.0;
    }
    let mut best = 0.0f64;
    for cluster in clusters {
        if cluster.mood_profile.is_empty() {
            continue;
        }
        let mut dot = 0.0f64;
        for (a_label, a_score) in &clap.top_anchors {
            if let Some((_, c_score)) = cluster
                .mood_profile
                .iter()
                .find(|(l, _)| l.eq_ignore_ascii_case(a_label))
            {
                dot += f64::from(a_score.clamp(0.0, 1.0)) * f64::from(c_score.clamp(0.0, 1.0));
            }
        }
        best = best.max(dot.clamp(0.0, 1.0));
    }
    best
}

fn clap_anchor_keyword_score(clap: &ClapAnalysis, keywords: &[&str]) -> f64 {
    let mut score = 0.0f64;
    let mut hits = 0.0f64;
    for (label, val) in &clap.top_anchors {
        let lower = label.to_ascii_lowercase();
        if keywords.iter().any(|kw| lower.contains(kw)) {
            score += f64::from(val.clamp(0.0, 1.0));
            hits += 1.0;
        }
    }
    if hits > 0.0 {
        (score / hits.sqrt()).clamp(0.0, 2.0)
    } else {
        0.0
    }
}

fn clap_chill_score(clap: &ClapAnalysis) -> f64 {
    const CHILL_KW: &[&str] = &[
        "ambient",
        "calm",
        "chill",
        "soft",
        "acoustic",
        "piano",
        "lofi",
        "lo-fi",
        "sleep",
        "meditat",
        "folk",
        "classical",
        "relax",
        "warm",
        "downtempo",
        "dream",
        "gentle",
        "peace",
        "study",
        "focus",
        "quiet",
        "slow",
        "mellow",
    ];
    const ENERGY_KW: &[&str] = &[
        "energetic",
        "upbeat",
        "fast",
        "driving",
        "rock",
        "metal",
        "electronic",
        "edm",
        "dance",
        "hip-hop",
        "hip hop",
        "rap",
        "trap",
        "phonk",
        "aggressive",
        "intense",
        "loud",
        "party",
        "workout",
        "hyper",
        "punk",
        "heavy",
    ];
    (clap_anchor_keyword_score(clap, CHILL_KW) * 1.4
        - clap_anchor_keyword_score(clap, ENERGY_KW) * 0.5)
        .max(0.0)
}

fn clap_energy_score(clap: &ClapAnalysis) -> f32 {
    const ENERGY_KW: &[&str] = &[
        "energetic",
        "upbeat",
        "fast",
        "driving",
        "rock",
        "metal",
        "electronic",
        "edm",
        "dance",
        "hip-hop",
        "hip hop",
        "rap",
        "trap",
        "phonk",
        "aggressive",
        "intense",
        "loud",
        "party",
        "workout",
        "hyper",
        "punk",
        "heavy",
        "powerful",
    ];
    const CHILL_KW: &[&str] = &[
        "ambient",
        "calm",
        "chill",
        "soft",
        "acoustic",
        "sleep",
        "slow",
        "mellow",
        "quiet",
        "relax",
        "downtempo",
    ];
    let pos = clap_anchor_keyword_score(clap, ENERGY_KW);
    let neg = clap_anchor_keyword_score(clap, CHILL_KW);
    (0.5 + 0.45 * (pos - neg)).clamp(0.0, 1.0) as f32
}

fn build_session_clusters(
    session_tracks: &HashMap<u64, Vec<(String, String, String)>>,
    artist_affinity: &HashMap<String, f64>,
    artist_display_name: &HashMap<String, String>,
) -> (SessionNeighbors, ArtistClusters, Vec<ClusterDescriptor>) {
    let total_sessions = session_tracks.len().max(1) as f64;
    let mut artist_session_freq: HashMap<String, usize> = HashMap::new();
    let mut artist_pair_freq: HashMap<(String, String), usize> = HashMap::new();
    let mut track_session_freq: HashMap<String, usize> = HashMap::new();
    let mut track_pair_freq: HashMap<(String, String), usize> = HashMap::new();
    let mut track_title_by_key: HashMap<String, String> = HashMap::new();

    for items in session_tracks.values() {
        let mut uniq_artists: Vec<String> = items
            .iter()
            .map(|(_, _, a)| a.clone())
            .filter(|a| !a.is_empty())
            .collect();
        uniq_artists.sort();
        uniq_artists.dedup();
        for a in &uniq_artists {
            *artist_session_freq.entry(a.clone()).or_insert(0) += 1;
        }
        for i in 0..uniq_artists.len() {
            for j in (i + 1)..uniq_artists.len() {
                *artist_pair_freq
                    .entry((uniq_artists[i].clone(), uniq_artists[j].clone()))
                    .or_insert(0) += 1;
            }
        }

        let mut uniq_tracks: Vec<String> = Vec::new();
        for (k, title, _) in items {
            track_title_by_key
                .entry(k.clone())
                .or_insert_with(|| title.clone());
            if !uniq_tracks.contains(k) {
                uniq_tracks.push(k.clone());
            }
        }
        uniq_tracks.sort();
        for k in &uniq_tracks {
            *track_session_freq.entry(k.clone()).or_insert(0) += 1;
        }
        for i in 0..uniq_tracks.len() {
            for j in (i + 1)..uniq_tracks.len() {
                *track_pair_freq
                    .entry((uniq_tracks[i].clone(), uniq_tracks[j].clone()))
                    .or_insert(0) += 1;
            }
        }
    }

    // Track-level PMI neighbors for "Played in the same sessions as X" explanations.
    let mut session_neighbors: SessionNeighbors = HashMap::new();
    for ((a, b), count) in track_pair_freq {
        let pa = *track_session_freq.get(&a).unwrap_or(&1) as f64 / total_sessions;
        let pb = *track_session_freq.get(&b).unwrap_or(&1) as f64 / total_sessions;
        let pab = count as f64 / total_sessions;
        let pmi = (pab / (pa * pb).max(1e-9)).ln().max(0.0);
        if pmi <= 0.0 {
            continue;
        }
        if let Some(title_a) = track_title_by_key.get(&a) {
            let entry = session_neighbors
                .entry(b.clone())
                .or_insert_with(|| (title_a.clone(), pmi));
            if pmi > entry.1 {
                *entry = (title_a.clone(), pmi);
            }
        }
        if let Some(title_b) = track_title_by_key.get(&b) {
            let entry = session_neighbors
                .entry(a.clone())
                .or_insert_with(|| (title_b.clone(), pmi));
            if pmi > entry.1 {
                *entry = (title_b.clone(), pmi);
            }
        }
    }

    // Artist co-occurrence PMI adjacency graph + deterministic Label Propagation.
    let mut nodes: Vec<String> = artist_session_freq.keys().cloned().collect();
    nodes.sort();
    if nodes.len() < 4 {
        return (session_neighbors, HashMap::new(), Vec::new());
    }
    let mut adj: HashMap<String, Vec<(String, f64)>> = HashMap::new();
    for ((a, b), count) in artist_pair_freq {
        let pa = *artist_session_freq.get(&a).unwrap_or(&1) as f64 / total_sessions;
        let pb = *artist_session_freq.get(&b).unwrap_or(&1) as f64 / total_sessions;
        let pab = count as f64 / total_sessions;
        let pmi = (pab / (pa * pb).max(1e-9)).ln().max(0.0);
        if pmi > 0.05 {
            adj.entry(a.clone()).or_default().push((b.clone(), pmi));
            adj.entry(b).or_default().push((a, pmi));
        }
    }

    let mut labels: HashMap<String, usize> = nodes
        .iter()
        .enumerate()
        .map(|(i, n)| (n.clone(), i))
        .collect();
    for _iter in 0..8 {
        let mut changed = false;
        for node in &nodes {
            let Some(neighbors) = adj.get(node) else {
                continue;
            };
            let mut weight_by_label: HashMap<usize, f64> = HashMap::new();
            for (nbr, w) in neighbors {
                if let Some(&lbl) = labels.get(nbr) {
                    *weight_by_label.entry(lbl).or_insert(0.0) += *w;
                }
            }
            if let Some((&best_lbl, _)) = weight_by_label.iter().max_by(|a, b| {
                a.1.partial_cmp(b.1)
                    .unwrap_or(std::cmp::Ordering::Equal)
                    .then_with(|| b.0.cmp(a.0))
            }) {
                if labels.get(node) != Some(&best_lbl) {
                    labels.insert(node.clone(), best_lbl);
                    changed = true;
                }
            }
        }
        if !changed {
            break;
        }
    }

    let mut members_by_label: HashMap<usize, Vec<String>> = HashMap::new();
    for (artist, lbl) in labels {
        members_by_label.entry(lbl).or_default().push(artist);
    }

    let mut ranked_clusters: Vec<(f64, Vec<String>)> = members_by_label
        .into_values()
        .filter(|m| m.len() >= 2)
        .map(|mut members| {
            members.sort_by(|a, b| {
                let sa = artist_affinity.get(a).copied().unwrap_or(0.0);
                let sb = artist_affinity.get(b).copied().unwrap_or(0.0);
                sb.partial_cmp(&sa)
                    .unwrap_or(std::cmp::Ordering::Equal)
                    .then_with(|| a.cmp(b))
            });
            let total_aff: f64 = members
                .iter()
                .map(|a| artist_affinity.get(a).copied().unwrap_or(0.0).max(0.0))
                .sum();
            (total_aff, members)
        })
        .collect();
    ranked_clusters.sort_by(|a, b| {
        b.0.partial_cmp(&a.0)
            .unwrap_or(std::cmp::Ordering::Equal)
            .then_with(|| b.1.len().cmp(&a.1.len()))
    });

    let mut artist_cluster = HashMap::new();
    let mut descriptors = Vec::new();
    for (cid, (_, members)) in ranked_clusters.into_iter().take(4).enumerate() {
        let mut names = Vec::new();
        let mut keys = HashSet::new();
        for a in members {
            artist_cluster.insert(a.clone(), cid as u16);
            keys.insert(a.clone());
            if let Some(disp) = artist_display_name.get(&a) {
                if names.len() < 3 && !names.contains(disp) {
                    names.push(disp.clone());
                }
            }
        }
        if !names.is_empty() {
            descriptors.push(ClusterDescriptor {
                artists: names,
                artist_keys: keys,
            });
        }
    }

    (session_neighbors, artist_cluster, descriptors)
}

#[allow(clippy::too_many_arguments)]
fn mmr_select(
    scored: &[(usize, f64, MixReason, Option<u16>)],
    candidates: &[CandidateEntry],
    limit: usize,
    theta: f64,
    max_per_artist: usize,
    min_artist_gap: usize,
    allow_relaxation: bool,
) -> Vec<(usize, f64, MixReason, Option<u16>)> {
    if scored.is_empty() || limit == 0 {
        return Vec::new();
    }
    let min_s = scored.iter().map(|x| x.1).fold(f64::INFINITY, f64::min);
    let max_s = scored.iter().map(|x| x.1).fold(f64::NEG_INFINITY, f64::max);
    let span = (max_s - min_s).max(1e-6);

    let mut remaining: Vec<usize> = (0..scored.len()).collect();
    let mut chosen: Vec<(usize, f64, MixReason, Option<u16>)> = Vec::with_capacity(limit);
    let mut artist_counts: HashMap<&str, usize> = HashMap::new();

    let passes: &[bool] = if allow_relaxation {
        &[true, false]
    } else {
        &[true]
    };
    for &strict_pass in passes {
        while chosen.len() < limit && !remaining.is_empty() {
            let mut best_pos: Option<usize> = None;
            let mut best_mmr = f64::NEG_INFINITY;

            for (pos, &s_idx) in remaining.iter().enumerate() {
                let (cand_idx, raw_score, _, _) = &scored[s_idx];
                let cand = &candidates[*cand_idx];
                let a_key = cand.artist_key.as_str();

                if strict_pass && !a_key.is_empty() {
                    if artist_counts.get(a_key).copied().unwrap_or(0) >= max_per_artist {
                        continue;
                    }
                    let recent_conflict = chosen
                        .iter()
                        .rev()
                        .take(min_artist_gap)
                        .any(|(ci, _, _, _)| candidates[*ci].artist_key == a_key);
                    if recent_conflict {
                        continue;
                    }
                }

                let norm_score = (*raw_score - min_s) / span;
                let max_sim = chosen
                    .iter()
                    .map(|(ci, _, _, _)| candidate_similarity(cand, &candidates[*ci]))
                    .fold(0.0_f64, f64::max);
                let mmr = theta * norm_score - (1.0 - theta) * max_sim;
                if mmr > best_mmr {
                    best_mmr = mmr;
                    best_pos = Some(pos);
                }
            }

            let Some(pos) = best_pos else {
                break;
            };
            let s_idx = remaining.remove(pos);
            let item = scored[s_idx].clone();
            let a_key = candidates[item.0].artist_key.as_str();
            if !a_key.is_empty() {
                *artist_counts.entry(a_key).or_insert(0) += 1;
            }
            chosen.push(item);
        }
    }

    chosen
}

fn candidate_similarity(a: &CandidateEntry, b: &CandidateEntry) -> f64 {
    let mut sim = 0.0;
    if !a.artist_key.is_empty() && a.artist_key == b.artist_key {
        sim += 0.55;
    }
    if !a.album_key.is_empty() && a.album_key == b.album_key {
        sim += 0.25;
    }
    if let (Some(ref ca), Some(ref cb)) = (&a.clap, &b.clap) {
        let emb_sim = f64::from(cosine_similarity(&ca.embedding, &cb.embedding)).max(0.0);
        sim += 0.25 * emb_sim;
    } else if let (Some(ac_a), Some(ac_b)) = (a.acoustic, b.acoustic) {
        let bpm_sim = (1.0 - (ac_a.bpm - ac_b.bpm).abs() as f64 / 60.0).clamp(0.0, 1.0);
        let rms_sim = (1.0 - (ac_a.loudness_rms_db - ac_b.loudness_rms_db).abs() as f64 / 18.0)
            .clamp(0.0, 1.0);
        let vocal_sim = (1.0 - (ac_a.vocal_ratio - ac_b.vocal_ratio).abs() as f64).clamp(0.0, 1.0);
        sim += 0.20 * ((bpm_sim + rms_sim + vocal_sim) / 3.0);
    }
    sim
}

fn sequence_sonic_arc(
    mut selected: Vec<(usize, f64, MixReason, Option<u16>)>,
    candidates: &[CandidateEntry],
) -> Vec<(usize, f64, MixReason, Option<u16>)> {
    if selected.len() <= 3 {
        return selected;
    }
    let analyzed_count = selected
        .iter()
        .filter(|(idx, _, _, _)| candidates[*idx].acoustic.is_some_and(|a| a.bpm > 40.0))
        .count();
    if analyzed_count < 3 {
        return selected;
    }
    // Keep top 2 hook tracks first, then greedy nearest-neighbor on BPM/energy for smooth flow.
    let mut out = Vec::with_capacity(selected.len());
    out.push(selected.remove(0));
    out.push(selected.remove(0));
    while !selected.is_empty() {
        let prev = candidates[out.last().unwrap().0].acoustic;
        let next_pos = if let Some(prev_ac) = prev {
            selected
                .iter()
                .enumerate()
                .min_by(|(_, a), (_, b)| {
                    let da = acoustic_distance(prev_ac, candidates[a.0].acoustic);
                    let db = acoustic_distance(prev_ac, candidates[b.0].acoustic);
                    da.partial_cmp(&db).unwrap_or(std::cmp::Ordering::Equal)
                })
                .map(|(p, _)| p)
                .unwrap_or(0)
        } else {
            0
        };
        out.push(selected.remove(next_pos));
    }
    out
}

fn acoustic_distance(a: AcousticHint, b: Option<AcousticHint>) -> f64 {
    let Some(b) = b else {
        return 100.0;
    };
    let bpm_diff = (a.bpm - b.bpm).abs() as f64 / 20.0;
    let rms_diff = (a.loudness_rms_db - b.loudness_rms_db).abs() as f64 / 6.0;
    let vocal_diff = (a.vocal_ratio - b.vocal_ratio).abs() as f64 * 2.0;
    bpm_diff + rms_diff + vocal_diff
}

fn collect_top_artist_names(tracks: &[MixTrack], max_n: usize) -> Vec<String> {
    let mut out = Vec::new();
    let mut seen = HashSet::new();
    for mt in tracks {
        let name = mt.track.artist.trim();
        let key = normalize_artist_key(name);
        if !name.is_empty() && seen.insert(key) {
            out.push(name.to_string());
            if out.len() >= max_n {
                break;
            }
        }
    }
    out
}

fn infer_source_from_id(id: &str) -> crate::providers::ProviderSource {
    if id.starts_with("deezer:") {
        crate::providers::ProviderSource::Deezer
    } else if id.starts_with("tidal:") {
        crate::providers::ProviderSource::Tidal
    } else if id.starts_with("qobuz:") {
        crate::providers::ProviderSource::Qobuz
    } else {
        crate::providers::ProviderSource::YouTubeMusic
    }
}

fn hash_string_set(set: &HashSet<String>) -> u64 {
    if set.is_empty() {
        return 0;
    }
    let mut sorted: Vec<&str> = set.iter().map(String::as_str).collect();
    sorted.sort_unstable();
    let mut hash: u64 = 0xcbf2_9ce4_8422_2325;
    for s in sorted {
        for b in s.as_bytes() {
            hash ^= *b as u64;
            hash = hash.wrapping_mul(0x0000_0100_0000_01b3);
        }
        hash ^= 0xff;
        hash = hash.wrapping_mul(0x0000_0100_0000_01b3);
    }
    hash
}

fn build_mix_watermark(
    max_event_id: i64,
    feedback_updated_at: i64,
    input: &MixBuildInput,
    used_clap_count: u32,
    time_bucket: TimeBucket,
) -> String {
    let liked_hash = hash_string_set(&input.liked_track_ids);
    let disliked_hash = hash_string_set(&input.disliked_track_ids);
    let clap_bit = u8::from(input.clap_enabled);
    let disc_bit = u8::from(input.discovery_enabled);
    format!(
        "{max_event_id}:{feedback_updated_at}:{liked_hash}:{disliked_hash}:{used_clap_count}:{clap_bit}:{disc_bit}:{}",
        time_bucket.index()
    )
}

fn fnv1a_64(input: &str) -> u64 {
    let mut hash: u64 = 0xcbf2_9ce4_8422_2325;
    for b in input.as_bytes() {
        hash ^= *b as u64;
        hash = hash.wrapping_mul(0x0000_0100_0000_01b3);
    }
    hash
}

fn derive_day_seed(now_unix: u64) -> u64 {
    let day = now_unix / 86_400;
    let mut rng = SplitMix64::new(day.wrapping_mul(0x9E37_79B9_7F4A_7C15) ^ 0xA5A5_5A5A_F0F0_0F0F);
    rng.next_u64()
}

fn rotate_seed(prev: u64, now_unix: u64) -> u64 {
    let mut rng = SplitMix64::new(prev ^ now_unix.wrapping_mul(0xBF58_476D_1CE4_E5B9));
    let next = rng.next_u64();
    if next == prev {
        next.wrapping_add(1)
    } else {
        next
    }
}

fn now_unix_secs() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

#[cfg(test)]
mod tests;
