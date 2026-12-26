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
                seed,
                now_unix,
                input.local_hour,
                input.track_limit,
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
            next_seed,
            now_unix,
            input.local_hour,
            input.track_limit,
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
fn build_single_mix(
    mix_id: &str,
    kind: MixKind,
    cluster_id: Option<u16>,
    seed: u64,
    now_unix: u64,
    local_hour: Option<u8>,
    track_limit: usize,
    state: &PreparedMixState,
) -> MixSnapshot {
    let limit = if track_limit == 0 {
        DEFAULT_MIX_TRACK_LIMIT
    } else {
        track_limit.clamp(5, 100)
    };
    let active_bucket = TimeBucket::from_hour(local_hour.unwrap_or(14));
    let mut rng = SplitMix64::new(seed);

    let mut scored: Vec<(usize, f64, MixReason, Option<u16>)> =
        Vec::with_capacity(state.candidates.len());

    let unheard_cutoff = now_unix.saturating_sub(DISCOVERY_UNHEARD_DAYS * 86_400);

    for (idx, c) in state.candidates.iter().enumerate() {
        let sig = state.signals_by_key.get(&c.canonical_key);
        let artist_aff = state
            .artist_affinity
            .get(&c.artist_key)
            .copied()
            .unwrap_or(0.0);
        let cid = state.artist_cluster.get(&c.artist_key).copied();
        let jitter = (rng.next_f32() as f64) * 0.18;
        let exposure_mult = if state
            .recent_exposed_keys
            .contains(&c.canonical_key.to_lowercase())
        {
            EXPOSURE_COOLDOWN_PENALTY
        } else {
            1.0
        };

        // Hard Unheard filter for Discovery: skip any track with completed+partial >= 1
        // or listened within the last 90 days.
        if kind == MixKind::Discovery {
            let heard_count = sig
                .map(|s| s.completed_count + s.partial_count)
                .unwrap_or(0);
            let heard_recently =
                sig.is_some_and(|s| s.last_played_unix > 0 && s.last_played_unix >= unheard_cutoff);
            if heard_count >= 1 || heard_recently {
                continue;
            }
        }

        // Cold-start honest fallback: preserve recent/liked order without fabricating personalization,
        // while keeping Discovery focused on fresh unheard tracks whenever available in the pool.
        if !state.is_personalized {
            let base = (if kind == MixKind::Discovery {
                if !c.liked {
                    2.8
                } else {
                    0.35
                }
            } else if c.liked {
                2.5
            } else {
                1.2
            } + sig.map(|s| s.short_term_score.max(0.0)).unwrap_or(0.0)
                + (1.0 / (1.0 + c.order_idx as f64 * 0.08))
                + jitter)
                * exposure_mult;
            let reason = if kind == MixKind::Discovery && !c.liked {
                if let Some(ref meta) = c.discovery_meta {
                    if let Some(ref seed_title) = meta.seed_title {
                        MixReason::DiscoveredFromSeed {
                            seed_title: seed_title.clone(),
                        }
                    } else if meta.source.starts_with("listenbrainz") {
                        MixReason::ListenBrainzExplore
                    } else {
                        MixReason::ColdStartRecentlyAdded
                    }
                } else if !c.track.artist.trim().is_empty() && artist_aff > 0.25 {
                    MixReason::SimilarArtistInLibrary {
                        seed_artist: c.track.artist.clone(),
                    }
                } else {
                    MixReason::ColdStartRecentlyAdded
                }
            } else if c.liked {
                MixReason::LikedFavorite
            } else {
                MixReason::ColdStartRecentlyAdded
            };
            scored.push((idx, base, reason, cid));
            continue;
        }

        let (score, reason) = match kind {
            MixKind::OnRepeat => {
                let short = sig.map(|s| s.short_term_score).unwrap_or(0.0);
                let like_bonus = if c.liked { 1.8 } else { 0.0 };
                let s = short + like_bonus + artist_aff * 0.12 + jitter;
                let r = if let Some(sig) = sig.filter(|s| s.recent_7d_plays > 0) {
                    MixReason::PlayedRecently {
                        count: sig.recent_7d_plays,
                        days: 7,
                    }
                } else if c.liked {
                    MixReason::LikedFavorite
                } else if let Some((seed_title, _)) = state.session_neighbors.get(&c.canonical_key)
                {
                    MixReason::SessionNeighbor {
                        seed_title: seed_title.clone(),
                    }
                } else {
                    MixReason::ColdStartRecentlyAdded
                };
                (s, r)
            }
            MixKind::ForgottenFavorites => {
                let completed = sig.map(|s| s.completed_count).unwrap_or(0);
                let total_events = sig
                    .map(|s| s.completed_count + s.partial_count + s.skip_count)
                    .unwrap_or(0);
                let skip_rate = if total_events > 0 {
                    sig.map(|s| s.skip_count).unwrap_or(0) as f64 / total_events as f64
                } else {
                    0.0
                };
                let days_since = sig
                    .filter(|s| s.last_played_unix > 0)
                    .map(|s| now_unix.saturating_sub(s.last_played_unix) as f64 / 86_400.0)
                    .unwrap_or(60.0);
                // Sigmoid dormancy curve favoring tracks loved before and untouched for >= 14 days.
                let dormancy = 1.0 / (1.0 + (-(days_since - 28.0) / 10.0).exp());
                let recent_penalty = if days_since < 14.0 && completed > 0 {
                    0.15
                } else {
                    1.0
                };
                let love_base = (1.0 + completed as f64).ln() + if c.liked { 1.4 } else { 0.0 };
                let s = love_base * (1.0 - skip_rate).max(0.1) * dormancy * recent_penalty + jitter;
                let r = if completed > 0 && days_since >= 14.0 {
                    MixReason::ForgottenFavorite {
                        days_since_last: days_since.round().max(14.0) as u32,
                        total_completed: completed,
                    }
                } else if c.liked {
                    MixReason::LikedFavorite
                } else if let Some((seed_title, _)) = state.session_neighbors.get(&c.canonical_key)
                {
                    MixReason::SessionNeighbor {
                        seed_title: seed_title.clone(),
                    }
                } else {
                    MixReason::ColdStartRecentlyAdded
                };
                (s, r)
            }
            MixKind::Discovery => {
                let skips = sig.map(|s| s.skip_count).unwrap_or(0);
                let skip_pen = (skips as f64) * 0.9;
                let session_pmi = state
                    .session_neighbors
                    .get(&c.canonical_key)
                    .map(|(_, pmi)| *pmi)
                    .unwrap_or(0.0);
                let collab_feat = c
                    .discovery_meta
                    .as_ref()
                    .map(|m| f64::from(m.collab_score))
                    .unwrap_or_else(|| {
                        (session_pmi * 0.5 + artist_aff.max(0.0) * 0.2).clamp(0.0, 1.0)
                    });
                let (audio_cos, matched_mood) = match &c.clap {
                    Some(clap) if !state.taste_clusters.is_empty() => {
                        let (cos, mood) = best_cluster_match(clap, &state.taste_clusters);
                        (cos.max(0.0), mood)
                    }
                    _ => (0.0, None),
                };
                let mood_fit = match &c.clap {
                    Some(clap) => cluster_mood_overlap(clap, &state.taste_clusters),
                    None => 0.0,
                };
                let novelty_feat = if c.discovery_meta.is_some() {
                    1.0
                } else if !c.liked {
                    0.85
                } else {
                    0.15
                };
                let has_audio = c.clap.is_some() && !state.taste_clusters.is_empty();
                let (w_collab, w_audio_cos, w_mood_fit, w_novelty) =
                    state.bandit_state.effective_weights(has_audio);
                let hybrid = f64::from(w_collab) * collab_feat
                    + f64::from(w_audio_cos) * audio_cos
                    + f64::from(w_mood_fit) * mood_fit
                    + f64::from(w_novelty) * novelty_feat;
                let liked_factor = if c.liked { 0.25 } else { 1.0 };
                let seed_bonus = if c
                    .discovery_meta
                    .as_ref()
                    .is_some_and(|m| m.seed_title.is_some())
                {
                    0.12
                } else {
                    0.0
                };
                let s = (hybrid * 3.2 * liked_factor) + seed_bonus - skip_pen + jitter * 0.2;
                let r = if let Some(ref meta) = c.discovery_meta {
                    if let Some(ref seed_title) = meta.seed_title {
                        MixReason::DiscoveredFromSeed {
                            seed_title: seed_title.clone(),
                        }
                    } else if meta.source.starts_with("listenbrainz") {
                        MixReason::ListenBrainzExplore
                    } else if let Some(mood_label) = matched_mood {
                        MixReason::MoodClusterMatch { mood_label }
                    } else {
                        MixReason::ColdStartRecentlyAdded
                    }
                } else if let Some((seed_title, _)) = state.session_neighbors.get(&c.canonical_key)
                {
                    MixReason::SessionNeighbor {
                        seed_title: seed_title.clone(),
                    }
                } else if audio_cos > 0.35 {
                    if let Some(mood_label) = matched_mood {
                        MixReason::MoodClusterMatch { mood_label }
                    } else if let Some(ac) = c.acoustic.filter(|a| a.bpm > 40.0) {
                        MixReason::AcousticMatch {
                            bpm: Some(ac.bpm.round() as u32),
                        }
                    } else {
                        MixReason::ColdStartRecentlyAdded
                    }
                } else if artist_aff > 0.35 && !c.track.artist.trim().is_empty() {
                    let disp = state
                        .artist_display_name
                        .get(&c.artist_key)
                        .cloned()
                        .unwrap_or_else(|| c.track.artist.clone());
                    MixReason::SimilarArtistInLibrary { seed_artist: disp }
                } else if let Some(ac) = c.acoustic.filter(|a| a.bpm > 40.0) {
                    MixReason::AcousticMatch {
                        bpm: Some(ac.bpm.round() as u32),
                    }
                } else {
                    MixReason::ColdStartRecentlyAdded
                };
                (s, r)
            }
            MixKind::TimeOfDay => {
                let plays = sig
                    .map(|s| s.completed_count + s.partial_count)
                    .unwrap_or(0);
                let fresh_blend = if !c.liked && plays == 0 { 0.85 } else { 0.0 };
                let base = sig.map(|s| s.long_term_score).unwrap_or(0.0)
                    + if c.liked { 1.3 } else { 0.45 + fresh_blend }
                    + artist_aff * 0.18;
                let (mult, bucket_hits) = if let Some(s) = sig {
                    let total: u32 = s.time_buckets.iter().sum();
                    let b = s.time_buckets[active_bucket.index()];
                    let share = (b as f64 + 1.0) / (total as f64 + 4.0);
                    (1.0 + 0.6 * (share - 0.25), b)
                } else {
                    (1.0, 0)
                };
                let s = base * mult + jitter;
                let r = if bucket_hits > 0 {
                    MixReason::TimeOfDayFit {
                        bucket: active_bucket,
                    }
                } else if c.liked {
                    MixReason::LikedFavorite
                } else {
                    MixReason::TimeOfDayFit {
                        bucket: active_bucket,
                    }
                };
                (s, r)
            }
            MixKind::TasteCluster => {
                let target_cid = cluster_id.unwrap_or(0);
                let has_explicit_cluster =
                    state.cluster_descriptors.get(target_cid as usize).is_some();
                let clap_sim = c
                    .clap
                    .as_ref()
                    .map(|cl| best_cluster_match(cl, &state.taste_clusters).0)
                    .unwrap_or(0.0);
                let in_cluster = if has_explicit_cluster {
                    cid == Some(target_cid)
                        || state
                            .cluster_descriptors
                            .get(target_cid as usize)
                            .is_some_and(|d| d.artist_keys.contains(&c.artist_key))
                } else if c.clap.is_some() && !state.taste_clusters.is_empty() {
                    if target_cid.is_multiple_of(2) {
                        clap_sim >= 0.45
                    } else {
                        clap_sim < 0.45
                    }
                } else {
                    // Deterministic artist-partition fallback so Daily Mix 1 & 2 are always distinct.
                    let key_for_hash = if c.artist_key.is_empty() {
                        c.canonical_key.as_str()
                    } else {
                        c.artist_key.as_str()
                    };
                    (fnv1a_64(key_for_hash) % 2) == (target_cid as u64 % 2)
                };
                let clap_sim_boost = clap_sim.max(0.0) * 0.9;
                let plays = sig
                    .map(|s| s.completed_count + s.partial_count)
                    .unwrap_or(0);
                let fresh_blend = if !c.liked && plays == 0 { 0.95 } else { 0.0 };
                let cluster_bonus = if in_cluster { 2.4 } else { 0.0 };
                let base = sig.map(|s| s.long_term_score).unwrap_or(0.0)
                    + if c.liked { 1.15 } else { 0.45 + fresh_blend }
                    + artist_aff * 0.25
                    + cluster_bonus
                    + clap_sim_boost
                    + jitter;
                let seed_artist = state
                    .cluster_descriptors
                    .get(target_cid as usize)
                    .and_then(|d| d.artists.first().cloned())
                    .unwrap_or_else(|| c.track.artist.clone());
                let r = if let Some((seed_title, _)) = state.session_neighbors.get(&c.canonical_key)
                {
                    MixReason::SessionNeighbor {
                        seed_title: seed_title.clone(),
                    }
                } else if c.liked {
                    MixReason::LikedFavorite
                } else {
                    MixReason::SimilarArtistInLibrary { seed_artist }
                };
                (base, r)
            }
            MixKind::ChillFocus => {
                let plays = sig
                    .map(|s| s.completed_count + s.partial_count)
                    .unwrap_or(0);
                let fresh_blend = if !c.liked && plays == 0 { 0.90 } else { 0.0 };
                let base = sig.map(|s| s.long_term_score).unwrap_or(0.0)
                    + if c.liked { 1.1 } else { 0.5 + fresh_blend }
                    + artist_aff * 0.18;
                let calm_hours = sig
                    .map(|s| {
                        (s.time_buckets[TimeBucket::LateNight.index()]
                            + s.time_buckets[TimeBucket::Evening.index()])
                            as f64
                    })
                    .unwrap_or(0.0);
                let acoustic_chill = if let Some(ref clap) = c.clap {
                    clap_chill_score(clap) * 1.6
                } else {
                    c.acoustic.map_or_else(
                        || {
                            let hash_tilt =
                                ((fnv1a_64(&c.canonical_key) >> 8) % 100) as f64 / 100.0;
                            hash_tilt * 1.4
                        },
                        |ac| {
                            let bpm_fit = if ac.bpm > 40.0 {
                                ((118.0 - ac.bpm).max(-20.0) / 40.0) as f64
                            } else {
                                0.0
                            };
                            let vocal_fit = (1.0 - ac.vocal_ratio as f64) * 0.6;
                            bpm_fit + vocal_fit + 0.6
                        },
                    )
                };
                let clap_taste_sim = c
                    .clap
                    .as_ref()
                    .map(|cl| best_cluster_match(cl, &state.taste_clusters).0.max(0.0) * 0.5)
                    .unwrap_or(0.0);
                let s = base + calm_hours * 0.28 + acoustic_chill + clap_taste_sim + jitter;
                let r = if let Some(ac) = c.acoustic.filter(|a| a.bpm > 40.0) {
                    MixReason::AcousticMatch {
                        bpm: Some(ac.bpm.round() as u32),
                    }
                } else if calm_hours > 0.0 {
                    MixReason::TimeOfDayFit {
                        bucket: TimeBucket::LateNight,
                    }
                } else if c.liked {
                    MixReason::LikedFavorite
                } else {
                    MixReason::AcousticMatch { bpm: None }
                };
                (s, r)
            }
            MixKind::EnergyBoost => {
                let plays = sig
                    .map(|s| s.completed_count + s.partial_count)
                    .unwrap_or(0);
                let fresh_blend = if !c.liked && plays == 0 { 0.90 } else { 0.0 };
                let base = sig.map(|s| s.short_term_score.max(0.0)).unwrap_or(0.0) * 0.85
                    + if c.liked { 1.1 } else { 0.45 + fresh_blend }
                    + artist_aff * 0.22;
                let active_hours = sig
                    .map(|s| {
                        (s.time_buckets[TimeBucket::Morning.index()]
                            + s.time_buckets[TimeBucket::Afternoon.index()])
                            as f64
                    })
                    .unwrap_or(0.0);
                let acoustic_energy = if let Some(ref clap) = c.clap {
                    f64::from(clap_energy_score(clap)) * 2.4
                } else {
                    c.acoustic.map_or_else(
                        || {
                            let hash_tilt =
                                1.0 - (((fnv1a_64(&c.canonical_key) >> 8) % 100) as f64 / 100.0);
                            hash_tilt * 1.4
                        },
                        |ac| {
                            let bpm_fit = if ac.bpm > 40.0 {
                                ((ac.bpm - 102.0).max(-20.0) / 40.0) as f64
                            } else {
                                0.0
                            };
                            let loud_fit =
                                ((ac.loudness_rms_db + 18.0).clamp(0.0, 14.0) / 14.0) as f64;
                            bpm_fit + loud_fit * 0.7 + 0.5
                        },
                    )
                };
                let clap_taste_sim = c
                    .clap
                    .as_ref()
                    .map(|cl| best_cluster_match(cl, &state.taste_clusters).0.max(0.0) * 0.5)
                    .unwrap_or(0.0);
                let s = base + active_hours * 0.28 + acoustic_energy + clap_taste_sim + jitter;
                let r = if let Some(ac) = c.acoustic.filter(|a| a.bpm > 40.0) {
                    MixReason::AcousticMatch {
                        bpm: Some(ac.bpm.round() as u32),
                    }
                } else if active_hours > 0.0 {
                    MixReason::TimeOfDayFit {
                        bucket: TimeBucket::Morning,
                    }
                } else if let Some(sig) = sig.filter(|s| s.recent_7d_plays > 0) {
                    MixReason::PlayedRecently {
                        count: sig.recent_7d_plays,
                        days: 7,
                    }
                } else {
                    MixReason::AcousticMatch { bpm: None }
                };
                (s, r)
            }
        };

        let penalized_score = score * exposure_mult;
        if penalized_score > -2.0 {
            scored.push((idx, penalized_score, reason, cid));
        }
    }

    // Layer 4: MMR Diversity Re-ranking (lambda = 0.68), strict artist caps:
    // max 1/artist for Discovery, max 2/artist for other mixes, no consecutive same artist.
    let theta = MMR_LAMBDA;
    let max_per_artist = if kind == MixKind::Discovery { 1 } else { 2 };
    let allow_relaxation = kind != MixKind::Discovery;
    let selected = mmr_select(
        &scored,
        &state.candidates,
        limit,
        theta,
        max_per_artist,
        1,
        allow_relaxation,
    );

    // Layer 5: Sonic Arc Flow Sequencing (keep top 2 hooks, then smooth BPM/energy arc).
    let sequenced = sequence_sonic_arc(selected, &state.candidates);

    let tracks: Vec<MixTrack> = sequenced
        .into_iter()
        .map(|(idx, score, reason, cid)| MixTrack {
            track: state.candidates[idx].track.clone(),
            score: score as f32,
            reason,
            cluster_id: cid,
        })
        .collect();

    let top_artists_preview = collect_top_artist_names(&tracks, 3);
    let (title, subtitle) = match kind {
        MixKind::OnRepeat => (
            "On Repeat".to_string(),
            if top_artists_preview.is_empty() {
                "Heavy rotation".to_string()
            } else {
                top_artists_preview.join(", ")
            },
        ),
        MixKind::ForgottenFavorites => (
            "Forgotten Favorites".to_string(),
            if top_artists_preview.is_empty() {
                "Rediscover past favorites".to_string()
            } else {
                top_artists_preview.join(", ")
            },
        ),
        MixKind::Discovery => (
            "Discovery Mix".to_string(),
            if top_artists_preview.is_empty() {
                "Deep cuts tailored to you".to_string()
            } else {
                top_artists_preview.join(", ")
            },
        ),
        MixKind::TimeOfDay => {
            let label = match active_bucket {
                TimeBucket::Morning => "Morning Mix",
                TimeBucket::Afternoon => "Afternoon Mix",
                TimeBucket::Evening => "Evening Mix",
                TimeBucket::LateNight => "Late Night Mix",
            };
            (
                label.to_string(),
                if top_artists_preview.is_empty() {
                    "Matched to this time of day".to_string()
                } else {
                    top_artists_preview.join(", ")
                },
            )
        }
        MixKind::TasteCluster => {
            let num = cluster_id.unwrap_or(0) + 1;
            let artists_sub = state
                .cluster_descriptors
                .get(cluster_id.unwrap_or(0) as usize)
                .map(|d| d.artists.join(", "))
                .filter(|s| !s.is_empty())
                .unwrap_or_else(|| top_artists_preview.join(", "));
            (format!("Daily Mix {num}"), artists_sub)
        }
        MixKind::ChillFocus => (
            "Chill & Focus".to_string(),
            if top_artists_preview.is_empty() {
                "Calm atmospheric flow".to_string()
            } else {
                top_artists_preview.join(", ")
            },
        ),
        MixKind::EnergyBoost => (
            "Energy Boost".to_string(),
            if top_artists_preview.is_empty() {
                "Upbeat high-energy drive".to_string()
            } else {
                top_artists_preview.join(", ")
            },
        ),
    };

    MixSnapshot {
        id: mix_id.to_string(),
        kind,
        title,
        subtitle,
        seed,
        config_version: MIX_CONFIG_VERSION,
        generated_at_unix: now_unix,
        is_personalized: state.is_personalized,
        skipped_missing_count: state.skipped_missing_count,
        used_clap_count: state.used_clap_count,
        used_listening_events: state.used_listening_events,
        tracks,
    }
}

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
mod tests {
    use super::*;
    use crate::paths::CorePaths;
    use crate::providers::ProviderSource;
    use std::path::PathBuf;
    use std::sync::atomic::{AtomicU64, Ordering};

    static MIX_TEST_COUNTER: AtomicU64 = AtomicU64::new(0);

    fn temp_dir(name: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!(
            "sonata_mixes_{name}_{}_{}",
            std::process::id(),
            MIX_TEST_COUNTER.fetch_add(1, Ordering::Relaxed)
        ));
        let _ = std::fs::remove_dir_all(&dir);
        dir
    }

    fn mk_track(id: &str, title: &str, artist: &str, album: &str) -> Track {
        Track {
            id: id.to_string(),
            title: title.to_string(),
            artist: artist.to_string(),
            album: album.to_string(),
            duration_secs: Some(210),
            thumbnail_url: None,
            source: ProviderSource::Deezer,
            audio_badge: None,
            set_video_id: None,
            liked: false,
            album_id: None,
            is_explicit: false,
        }
    }

    #[test]
    fn play_outcome_classification_handles_seek_and_skip_thresholds() {
        assert_eq!(PlayOutcome::classify(200, 2), PlayOutcome::Browsed);
        assert_eq!(PlayOutcome::classify(200, 12), PlayOutcome::EarlySkip);
        assert_eq!(PlayOutcome::classify(200, 100), PlayOutcome::Partial);
        assert_eq!(PlayOutcome::classify(200, 175), PlayOutcome::Completed);
    }

    #[test]
    fn cold_start_honesty_and_deterministic_seeded_generation() {
        let root = temp_dir("cold_start");
        let paths = CorePaths::for_app_roots(&root, &root);
        let db = StatsDb::open_with_paths(&paths).unwrap();
        let candidates = (0..8)
            .map(|i| {
                mk_track(
                    &format!("deezer:track:{i}"),
                    &format!("Song {i}"),
                    &format!("Artist {}", i % 4),
                    "Album",
                )
            })
            .collect();
        let input = MixBuildInput {
            candidates,
            now_unix: Some(1_750_000_000),
            local_hour: Some(21),
            track_limit: 10,
            ..Default::default()
        };
        let engine = MixEngine::new(&db);
        let first = engine.generate_all(&input, false).unwrap();
        assert_eq!(first.len(), 8);
        assert!(!first[0].is_personalized);
        // Re-fetching later the same day returns the exact cached daily snapshot without shuffling.
        let mut later_same_day = input.clone();
        later_same_day.now_unix = Some(1_750_000_000 + 1800);
        let second = engine.generate_all(&later_same_day, false).unwrap();
        assert_eq!(second.len(), 8);
        for i in 0..8 {
            assert_eq!(first[i].id, second[i].id);
            assert_eq!(
                first[i]
                    .tracks
                    .iter()
                    .map(|t| &t.track.id)
                    .collect::<Vec<_>>(),
                second[i]
                    .tracks
                    .iter()
                    .map(|t| &t.track.id)
                    .collect::<Vec<_>>(),
            );
        }
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn single_artist_relaxation_and_exclusions_and_missing_local_files() {
        let root = temp_dir("single_artist_exclusions");
        let paths = CorePaths::for_app_roots(&root, &root);
        let db = StatsDb::open_with_paths(&paths).unwrap();
        let now = 1_750_000_000u64;
        let mut candidates = Vec::new();
        for i in 0..12 {
            let id = format!("deezer:track:{i}");
            candidates.push(mk_track(
                &id,
                &format!("Track {i}"),
                "Solo Artist",
                "Solo Album",
            ));
            db.record_play_with_outcome(
                &id,
                &format!("Track {i}"),
                "Solo Artist",
                "Solo Album",
                "DZR",
                200,
                190,
                now - (i as u64) * 300,
                PlayOutcome::Completed,
                Some(20),
                true,
            )
            .unwrap();
        }
        // Add a missing local file to verify skipped_missing_count.
        candidates.push(mk_track(
            "local:/definitely/missing/song_404.flac",
            "Ghost Track",
            "Ghost",
            "",
        ));

        let input = MixBuildInput {
            candidates,
            now_unix: Some(now),
            local_hour: Some(20),
            track_limit: 10,
            ..Default::default()
        };
        let engine = MixEngine::new(&db);
        let mixes = engine.generate_all(&input, false).unwrap();
        let on_repeat = mixes.iter().find(|m| m.id == "on_repeat").unwrap();
        assert!(on_repeat.is_personalized);
        assert_eq!(on_repeat.skipped_missing_count, 1);
        assert_eq!(on_repeat.tracks.len(), 10);

        // Excluding a track removes it immediately on next generation.
        db.add_mix_exclusion(
            "track",
            &canonical_track_key("Track 0", "Solo Artist"),
            "Track 0",
        )
        .unwrap();
        let after_ex = engine.generate_all(&input, true).unwrap();
        let on_repeat2 = after_ex.iter().find(|m| m.id == "on_repeat").unwrap();
        assert!(!on_repeat2
            .tracks
            .iter()
            .any(|t| t.track.id == "deezer:track:0"));

        // Clearing history resets back to cold start cleanly.
        db.clear_mix_history().unwrap();
        let after_clear = engine.generate_all(&input, true).unwrap();
        assert!(!after_clear[0].is_personalized);

        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn paused_history_ignores_new_events_and_clusters_separate_sessions() {
        let root = temp_dir("clusters_pause");
        let paths = CorePaths::for_app_roots(&root, &root);
        let db = StatsDb::open_with_paths(&paths).unwrap();
        let now = 1_750_000_000u64;

        // Session 1: Ambient cluster (Artists A & B)
        for rep in 0..3 {
            let base = now - 5 * 86_400 + rep * 86_400;
            for (k, (id, title, art)) in [
                ("deezer:track:a1", "Night 1", "Ambient A"),
                ("deezer:track:b1", "Night 2", "Ambient B"),
            ]
            .iter()
            .enumerate()
            {
                db.record_play_with_outcome(
                    id,
                    title,
                    art,
                    "Alb",
                    "DZR",
                    200,
                    195,
                    base + (k as u64) * 180,
                    PlayOutcome::Completed,
                    Some(23),
                    false,
                )
                .unwrap();
            }
        }
        // Session 2: Rock cluster (Artists C & D) separated by >20 min
        for rep in 0..3 {
            let base = now - 5 * 86_400 + rep * 86_400 + 7200;
            for (k, (id, title, art)) in [
                ("deezer:track:c1", "Riff 1", "Rock C"),
                ("deezer:track:d1", "Riff 2", "Rock D"),
            ]
            .iter()
            .enumerate()
            {
                db.record_play_with_outcome(
                    id,
                    title,
                    art,
                    "Alb2",
                    "DZR",
                    200,
                    195,
                    base + (k as u64) * 180,
                    PlayOutcome::Completed,
                    Some(10),
                    false,
                )
                .unwrap();
            }
        }

        // Pause history and verify events are not written.
        db.set_mix_history_paused(true).unwrap();
        assert!(db.is_mix_history_paused().unwrap());
        let before = db.query_play_events_for_mixes(100).unwrap().len();
        db.record_play(
            "deezer:track:ignored",
            "Ignored",
            "Nobody",
            "",
            "DZR",
            200,
            200,
            now,
        )
        .unwrap();
        assert_eq!(db.query_play_events_for_mixes(100).unwrap().len(), before);

        let engine = MixEngine::new(&db);
        let mixes = engine
            .generate_all(
                &MixBuildInput {
                    candidates: vec![
                        mk_track("deezer:track:fresh1", "Fresh 1", "New Artist 1", "AlbF"),
                        mk_track("deezer:track:fresh2", "Fresh 2", "New Artist 2", "AlbF2"),
                    ],
                    now_unix: Some(now),
                    local_hour: Some(23),
                    track_limit: 15,
                    ..Default::default()
                },
                false,
            )
            .unwrap();
        assert_eq!(mixes.len(), 8);
        assert!(mixes.iter().any(|m| m.kind == MixKind::OnRepeat));
        assert!(mixes.iter().any(|m| m.kind == MixKind::ForgottenFavorites));
        assert!(mixes.iter().any(|m| m.kind == MixKind::Discovery));
        assert!(mixes.iter().any(|m| m.kind == MixKind::TimeOfDay));
        assert!(mixes.iter().any(|m| m.kind == MixKind::TasteCluster));
        assert!(mixes.iter().any(|m| m.kind == MixKind::ChillFocus));
        assert!(mixes.iter().any(|m| m.kind == MixKind::EnergyBoost));

        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn clap_ranks_chill_energy_and_discovery_deterministically() {
        let root = temp_dir("clap_ranking");
        let paths = CorePaths::for_app_roots(&root, &root);
        let db = StatsDb::open_with_paths(&paths).unwrap();
        let now = 1_750_000_000u64;

        let chill_track = mk_track("dz:chill", "Calm Waves", "Artist A", "A");
        let energy_track = mk_track("dz:energy", "Hyper Beat", "Artist B", "B");
        let liked_seed = mk_track("dz:seed", "Seed", "Artist C", "C");
        let discovery_match = mk_track("dz:match", "Soundalike", "Artist D", "D");
        let discovery_other = mk_track("dz:other", "Distant", "Artist E", "E");

        let mut emb_seed = vec![0.0f32; 8];
        emb_seed[0] = 1.0;
        let mut emb_match = vec![0.0f32; 8];
        emb_match[0] = 0.98;
        emb_match[1] = 0.19;
        let mut emb_other = vec![0.0f32; 8];
        emb_other[2] = 1.0;

        let mut clap_by_track_id = HashMap::new();
        clap_by_track_id.insert(
            "dz:chill".to_string(),
            ClapAnalysis {
                model_version: 101,
                embedding: emb_other.clone(),
                top_anchors: vec![("ambient".to_string(), 0.95), ("calm".to_string(), 0.9)],
            },
        );
        clap_by_track_id.insert(
            "dz:energy".to_string(),
            ClapAnalysis {
                model_version: 101,
                embedding: emb_other.clone(),
                top_anchors: vec![("energetic".to_string(), 0.95), ("edm".to_string(), 0.9)],
            },
        );
        clap_by_track_id.insert(
            "dz:seed".to_string(),
            ClapAnalysis {
                model_version: 101,
                embedding: emb_seed,
                top_anchors: vec![("dreamy".to_string(), 0.8)],
            },
        );
        clap_by_track_id.insert(
            "dz:match".to_string(),
            ClapAnalysis {
                model_version: 101,
                embedding: emb_match,
                top_anchors: vec![("dreamy".to_string(), 0.8)],
            },
        );
        clap_by_track_id.insert(
            "dz:other".to_string(),
            ClapAnalysis {
                model_version: 101,
                embedding: emb_other,
                top_anchors: vec![("speech".to_string(), 0.5)],
            },
        );

        let liked_track_ids: HashSet<String> = ["dz:seed", "dz:l1", "dz:l2"]
            .into_iter()
            .map(String::from)
            .collect();
        let input = MixBuildInput {
            candidates: vec![
                chill_track,
                energy_track,
                liked_seed,
                discovery_match,
                discovery_other,
                mk_track("dz:l1", "L1", "Artist F", "F"),
                mk_track("dz:l2", "L2", "Artist G", "G"),
            ],
            liked_track_ids,
            clap_by_track_id,
            now_unix: Some(now),
            local_hour: Some(22),
            track_limit: 10,
            ..Default::default()
        };

        let engine = MixEngine::new(&db);
        let mixes = engine.generate_all(&input, true).unwrap();
        let chill = mixes
            .iter()
            .find(|m| m.kind == MixKind::ChillFocus)
            .unwrap();
        let energy = mixes
            .iter()
            .find(|m| m.kind == MixKind::EnergyBoost)
            .unwrap();
        let disc = mixes.iter().find(|m| m.kind == MixKind::Discovery).unwrap();

        assert_eq!(chill.tracks[0].track.id, "dz:chill");
        assert_eq!(energy.tracks[0].track.id, "dz:energy");
        assert_eq!(disc.tracks[0].track.id, "dz:match");
        assert_eq!(disc.used_clap_count, 5);

        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn discovery_enforces_unheard_filter_artist_cap_cooldown_and_dismissed() {
        let root = temp_dir("discovery_v2");
        let db = StatsDb::open_at(&root.join("stats.db")).unwrap();
        let now = 1_750_000_000u64;

        // Seed history with 12 plays so engine is personalized.
        for i in 0..12 {
            db.record_play_with_outcome(
                &format!("dz:heard_{i}"),
                &format!("Heard {i}"),
                "Old Artist",
                "Old Alb",
                "DZR",
                200,
                195,
                now - (i + 1) * 3_600,
                PlayOutcome::Completed,
                Some(14),
                true,
            )
            .unwrap();
        }
        // Track heard once 100 days ago still has completed_count >= 1 -> excluded from Discovery.
        db.record_play_with_outcome(
            "dz:old_heard",
            "Ancient Play",
            "Ancient Artist",
            "Alb",
            "DZR",
            200,
            195,
            now - 100 * 86_400,
            PlayOutcome::Completed,
            Some(14),
            false,
        )
        .unwrap();

        // Dismiss one unheard candidate permanently.
        db.record_mix_exposure(
            &canonical_track_key("Dismissed Gem", "Fresh Artist D"),
            "discovery",
            now as i64 - 86_400,
            "dismissed",
        )
        .unwrap();

        // Cooldown one unheard candidate shown 3 days ago.
        db.record_mix_exposure(
            &canonical_track_key("Cooldown Track", "Fresh Artist C"),
            "discovery",
            now as i64 - 3 * 86_400,
            "shown",
        )
        .unwrap();

        // Store two resolved ListenBrainz candidates (same artist -> cap at 1 in Discovery).
        db.upsert_discovery_candidates(&[
            StoredDiscoveryCandidate {
                candidate_key: canonical_track_key("LB Pick 1", "Fresh Artist A"),
                title: "LB Pick 1".to_string(),
                artist: "Fresh Artist A".to_string(),
                artist_key: normalize_artist_key("Fresh Artist A"),
                recording_mbid: Some("r1".to_string()),
                artist_mbid: Some("a1".to_string()),
                source: "listenbrainz_similar_recordings".to_string(),
                seed_key: Some(canonical_track_key("Heard 0", "Old Artist")),
                seed_cluster_id: None,
                collab_score: 0.98,
                global_popularity: 0.5,
                tags: Vec::new(),
                resolved_track_id: Some("dz:lb1".to_string()),
                resolve_state: "resolved".to_string(),
                fetched_at_unix: now as i64,
                expires_at_unix: now as i64 + 86_400 * 30,
            },
            StoredDiscoveryCandidate {
                candidate_key: canonical_track_key("LB Pick 2", "Fresh Artist A"),
                title: "LB Pick 2".to_string(),
                artist: "Fresh Artist A".to_string(),
                artist_key: normalize_artist_key("Fresh Artist A"),
                recording_mbid: Some("r2".to_string()),
                artist_mbid: Some("a1".to_string()),
                source: "listenbrainz_similar_recordings".to_string(),
                seed_key: None,
                seed_cluster_id: None,
                collab_score: 0.95,
                global_popularity: 0.5,
                tags: Vec::new(),
                resolved_track_id: Some("dz:lb2".to_string()),
                resolve_state: "resolved".to_string(),
                fetched_at_unix: now as i64,
                expires_at_unix: now as i64 + 86_400 * 30,
            },
        ])
        .unwrap();

        let input = MixBuildInput {
            candidates: vec![
                mk_track("dz:old_heard", "Ancient Play", "Ancient Artist", "Alb"),
                mk_track("dz:dismissed", "Dismissed Gem", "Fresh Artist D", "Alb"),
                mk_track("dz:cooldown", "Cooldown Track", "Fresh Artist C", "Alb"),
                mk_track("dz:lb1", "LB Pick 1", "Fresh Artist A", "AlbA"),
                mk_track("dz:lb2", "LB Pick 2", "Fresh Artist A", "AlbA"),
                mk_track("dz:fresh_b", "Fresh B", "Fresh Artist B", "AlbB"),
            ],
            now_unix: Some(now),
            local_hour: Some(14),
            track_limit: 10,
            ..Default::default()
        };

        let engine = MixEngine::new(&db);
        let mixes = engine.generate_all(&input, true).unwrap();
        let disc = mixes.iter().find(|m| m.kind == MixKind::Discovery).unwrap();
        let ids: Vec<&str> = disc.tracks.iter().map(|t| t.track.id.as_str()).collect();

        assert!(!ids.contains(&"dz:old_heard"));
        assert!(!ids.contains(&"dz:heard_0"));
        assert!(!ids.contains(&"dz:dismissed"));
        let artist_a_count = disc
            .tracks
            .iter()
            .filter(|t| t.track.artist == "Fresh Artist A")
            .count();
        assert_eq!(
            artist_a_count, 1,
            "Discovery must cap at 1 track per artist"
        );
        assert_eq!(disc.tracks[0].track.id, "dz:lb1");
        assert!(matches!(
            disc.tracks[0].reason,
            MixReason::DiscoveredFromSeed { .. }
        ));
        let fresh_b_score = disc
            .tracks
            .iter()
            .find(|t| t.track.id == "dz:fresh_b")
            .unwrap()
            .score;
        let cooldown_score = disc
            .tracks
            .iter()
            .find(|t| t.track.id == "dz:cooldown")
            .unwrap()
            .score;
        assert!(
            fresh_b_score > cooldown_score,
            "14-day exposure cooldown must demote recently shown tracks"
        );

        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn hydrates_mix_covers_from_history_and_cache_even_for_cached_snapshots() {
        let root = temp_dir("cover_hydration");
        let db = StatsDb::open_at(&root.join("stats.db")).unwrap();
        let now = 1_700_500_000u64;
        db.record_play_with_outcome_and_thumb(
            "deezer:track:101",
            "Track A",
            "Artist A",
            "Album A",
            "DZR",
            180,
            180,
            now - 120,
            PlayOutcome::Completed,
            Some(14),
            true,
            Some("https://e-cdns-images.dzcdn.net/images/cover/aaa/500x500-000000-80-0-0.jpg"),
        )
        .unwrap();
        db.record_play_with_outcome(
            "deezer:track:102",
            "Track B",
            "Artist B",
            "Album B",
            "DZR",
            190,
            190,
            now - 60,
            PlayOutcome::Completed,
            Some(14),
            true,
        )
        .unwrap();

        let engine = MixEngine::new(&db);
        // First generate snapshots with NO cache covers so track 102 is cached with thumbnail_url=None.
        let initial = engine
            .generate_all(
                &MixBuildInput {
                    now_unix: Some(now),
                    local_hour: Some(14),
                    track_limit: 10,
                    ..Default::default()
                },
                false,
            )
            .unwrap();
        let on_repeat_initial = initial.iter().find(|m| m.id == "on_repeat").unwrap();
        let t101 = on_repeat_initial
            .tracks
            .iter()
            .find(|t| t.track.id == "deezer:track:101")
            .unwrap();
        let t102 = on_repeat_initial
            .tracks
            .iter()
            .find(|t| t.track.id == "deezer:track:102")
            .unwrap();
        assert_eq!(
            t101.track.thumbnail_url.as_deref(),
            Some("https://cdn-images.dzcdn.net/images/cover/aaa/500x500-000000-80-0-0.jpg")
        );
        assert_eq!(t102.track.thumbnail_url, None);

        // Second call hits cached snapshot; passing cover_url_by_track_id must hydrate track 102 in place.
        let mut covers = HashMap::new();
        covers.insert(
            "deezer:track:102".to_string(),
            "https://cdn-images.dzcdn.net/images/cover/bbb/1000x1000-000000-80-0-0.jpg".to_string(),
        );
        let hydrated = engine
            .generate_all(
                &MixBuildInput {
                    cover_url_by_track_id: covers,
                    now_unix: Some(now + 10),
                    local_hour: Some(14),
                    track_limit: 10,
                    ..Default::default()
                },
                false,
            )
            .unwrap();
        let on_repeat_hydrated = hydrated.iter().find(|m| m.id == "on_repeat").unwrap();
        let t102_after = on_repeat_hydrated
            .tracks
            .iter()
            .find(|t| t.track.id == "deezer:track:102")
            .unwrap();
        assert_eq!(
            t102_after.track.thumbnail_url.as_deref(),
            Some("https://cdn-images.dzcdn.net/images/cover/bbb/1000x1000-000000-80-0-0.jpg")
        );

        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn hydrates_valid_ytm_video_id_cover_when_thumbnail_missing() {
        let covers = HashMap::new();
        assert_eq!(
            resolve_mix_cover(
                None,
                "testVidId01",
                "Slowed Track",
                "Test Artist",
                &covers,
                &covers
            )
            .as_deref(),
            Some("https://i.ytimg.com/vi/testVidId01/hqdefault.jpg")
        );
        assert_eq!(
            resolve_mix_cover(None, "102", "Short ID", "Test Artist", &covers, &covers),
            None
        );
        assert_eq!(
            resolve_mix_cover(
                None,
                "deezer:track:102",
                "Deezer Track",
                "Test Artist",
                &covers,
                &covers
            ),
            None
        );
    }

    #[test]
    fn taste_clusters_repel_skipped_and_disliked_and_respect_history_pause() {
        let root = temp_dir("taste_repulsion");
        let db = StatsDb::open_at(&root.join("stats.db")).unwrap();
        let now = 1_750_000_000u64;

        let t_like = mk_track("dz:like", "Like Me", "Artist A", "A");
        let t_skip = mk_track("dz:skip", "Skip Me", "Artist B", "B");
        let t_dis = mk_track("dz:dis", "Dislike Me", "Artist C", "C");

        // Record 2 early skips for t_skip.
        for i in 0..2 {
            db.record_play_with_outcome(
                &t_skip.id,
                &t_skip.title,
                &t_skip.artist,
                &t_skip.album,
                "DZR",
                200,
                10,
                now - 60 * (i + 1),
                PlayOutcome::EarlySkip,
                Some(12),
                false,
            )
            .unwrap();
        }

        let mut emb_like = vec![0.0f32; 8];
        emb_like[0] = 1.0;
        let mut emb_skip = vec![0.0f32; 8];
        emb_skip[1] = 1.0;
        let mut emb_dis = vec![0.0f32; 8];
        emb_dis[2] = 1.0;

        let mut clap_by_track_id = HashMap::new();
        clap_by_track_id.insert(
            t_like.id.clone(),
            ClapAnalysis {
                model_version: 101,
                embedding: emb_like,
                top_anchors: vec![("ambient".to_string(), 0.8)],
            },
        );
        clap_by_track_id.insert(
            t_skip.id.clone(),
            ClapAnalysis {
                model_version: 101,
                embedding: emb_skip,
                top_anchors: vec![("harsh".to_string(), 0.7)],
            },
        );
        clap_by_track_id.insert(
            t_dis.id.clone(),
            ClapAnalysis {
                model_version: 101,
                embedding: emb_dis,
                top_anchors: vec![("noisy".to_string(), 0.7)],
            },
        );

        let input = MixBuildInput {
            candidates: vec![t_like.clone(), t_skip.clone(), t_dis.clone()],
            liked_track_ids: HashSet::from([t_like.id.clone()]),
            disliked_track_ids: HashSet::from([t_dis.id.clone()]),
            clap_by_track_id,
            now_unix: Some(now),
            local_hour: Some(12),
            track_limit: 10,
            scope_key: "test".to_string(),
            clap_enabled: true,
            discovery_enabled: true,
            ..Default::default()
        };

        let engine = MixEngine::new(&db);
        let _ = engine.generate_all(&input, true).unwrap();
        let clusters = db.list_taste_clusters("test", None).unwrap();
        assert!(!clusters.is_empty(), "expected persisted taste clusters");
        assert!(
            clusters[0].pos_centroid[0] > 0.0,
            "positive pull along dim 0"
        );
        assert!(
            clusters[0].pos_centroid[1] < 0.0,
            "skip repulsion along dim 1"
        );
        assert!(
            clusters[0].pos_centroid[2] < 0.0,
            "dislike repulsion along dim 2"
        );
        assert!(clusters[0].neg_centroid.is_some());

        // When history is paused, taste clusters must NOT be saved/updated.
        db.clear_mix_history().unwrap();
        db.set_mix_history_paused(true).unwrap();
        let _ = engine.generate_all(&input, true).unwrap();
        assert!(db.list_taste_clusters("test", None).unwrap().is_empty());

        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn mix_watermark_changes_on_likes_dislikes_clap_and_discovery_toggles() {
        let base = MixBuildInput {
            liked_track_ids: HashSet::from(["a".to_string()]),
            disliked_track_ids: HashSet::new(),
            clap_enabled: true,
            discovery_enabled: true,
            ..Default::default()
        };
        let w_base = build_mix_watermark(10, 20, &base, 3, TimeBucket::Afternoon);

        let mut changed_likes = base.clone();
        changed_likes.liked_track_ids.insert("b".to_string());
        assert_ne!(
            w_base,
            build_mix_watermark(10, 20, &changed_likes, 3, TimeBucket::Afternoon)
        );

        let mut changed_dislikes = base.clone();
        changed_dislikes.disliked_track_ids.insert("x".to_string());
        assert_ne!(
            w_base,
            build_mix_watermark(10, 20, &changed_dislikes, 3, TimeBucket::Afternoon)
        );

        let mut changed_clap = base.clone();
        changed_clap.clap_enabled = false;
        assert_ne!(
            w_base,
            build_mix_watermark(10, 20, &changed_clap, 3, TimeBucket::Afternoon)
        );

        let mut changed_disc = base;
        changed_disc.discovery_enabled = false;
        assert_ne!(
            w_base,
            build_mix_watermark(10, 20, &changed_disc, 3, TimeBucket::Afternoon)
        );
    }
}
