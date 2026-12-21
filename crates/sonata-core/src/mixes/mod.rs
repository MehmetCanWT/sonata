//! Offline-first, deterministic, explainable Personalized User Mixes engine (`sonata-core`).
//!
//! Zero network or UI dependencies: consumes local SQLite `stats.db` (v2) play outcomes,
//! exclusions, candidate track pools (local library + active provider library/history/shelves),
//! and optional `automix` acoustic analysis (`bpm`, `vocal_activity`, `loudness_rms_db`) to build:
//! 1. **On Repeat** (`on_repeat`): short-term exponential decay heavy rotation.
//! 2. **Forgotten Favorites** (`forgotten`): dormancy sigmoid curve over historically loved tracks.
//! 3. **Discovery** (`discovery`): deep cuts & high-affinity underplayed tracks via session graph
//!    and artist/album/acoustic similarity.
//! 4. **Time of Day** (`time_of_day`): circadian Laplace-smoothed listening fit.
//! 5. **Taste Cluster Mixes** (`cluster:0..N`): PMI session co-occurrence + Label Propagation.

use crate::automix::MotifAnalysis;
use crate::error::CoreError;
use crate::providers::Track;
use crate::stats::{
    canonical_track_key, normalize_artist_key, MixExclusion, PlayEventRecord, PlayOutcome, StatsDb,
    StoredMixSnapshot, UserTasteProfile,
};
use serde::{Deserialize, Serialize};
use std::collections::{HashMap, HashSet};
use std::path::Path;
use std::time::{SystemTime, UNIX_EPOCH};

pub const MIX_CONFIG_VERSION: u32 = 6;
pub const DEFAULT_MIX_TRACK_LIMIT: usize = 50;
const COLD_START_MIN_VALID_PLAYS: usize = 10;
const COLD_START_MIN_LIKES: usize = 3;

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
    pub used_motif_count: u32,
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
    pub motif_by_track_id: HashMap<String, MotifAnalysis>,
    pub motif_by_canonical_key: HashMap<String, MotifAnalysis>,
    pub cover_url_by_track_id: HashMap<String, String>,
    pub local_hour: Option<u8>,
    pub now_unix: Option<u64>,
    pub track_limit: usize,
    pub scope_key: String,
    pub motif_enabled: bool,
}

impl Default for MixBuildInput {
    fn default() -> Self {
        Self {
            candidates: Vec::new(),
            liked_track_ids: HashSet::new(),
            disliked_track_ids: HashSet::new(),
            acoustic_by_track_id: HashMap::new(),
            acoustic_by_canonical_key: HashMap::new(),
            motif_by_track_id: HashMap::new(),
            motif_by_canonical_key: HashMap::new(),
            cover_url_by_track_id: HashMap::new(),
            local_hour: None,
            now_unix: None,
            track_limit: 0,
            scope_key: String::new(),
            motif_enabled: true,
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
    motif: Option<MotifAnalysis>,
}

/// Offline-first Personalized Mix Engine backed by SQLite `StatsDb`.
pub struct MixEngine<'a> {
    stats: &'a StatsDb,
}

impl<'a> MixEngine<'a> {
    pub fn new(stats: &'a StatsDb) -> Self {
        Self { stats }
    }

    /// Generates (or loads cached deterministic) personalized mixes for the active pool.
    pub fn generate_all(
        &self,
        input: &MixBuildInput,
        force_refresh: bool,
    ) -> Result<Vec<MixSnapshot>, CoreError> {
        let now_unix = input.now_unix.unwrap_or_else(now_unix_secs);
        let events = self.stats.query_play_events_for_mixes(2_500)?;
        let exclusions = self.stats.list_mix_exclusions()?;
        let db_disliked = self.stats.list_disliked_keys().unwrap_or_default();
        let db_liked = self.stats.list_liked_keys().unwrap_or_default();
        let (max_event_id, feedback_updated_at) =
            self.stats.current_history_watermark().unwrap_or((0, 0));
        let base_seed = derive_day_seed(now_unix);

        let prepared = prepare_state(
            input,
            &events,
            &exclusions,
            &db_disliked,
            &db_liked,
            now_unix,
        );
        if let Some(ref profile) = prepared.taste_profile {
            if !self.stats.is_history_paused().unwrap_or(false) {
                let _ = self.stats.save_user_taste_profile(profile);
            }
        }

        let time_bucket = TimeBucket::from_hour(input.local_hour.unwrap_or(14));
        let watermark = build_mix_watermark(
            max_event_id,
            feedback_updated_at,
            input,
            prepared.used_motif_count,
            time_bucket,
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
                                    used_motif_count: prepared.used_motif_count,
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
        let events = self.stats.query_play_events_for_mixes(2_500)?;
        let exclusions = self.stats.list_mix_exclusions()?;
        let db_disliked = self.stats.list_disliked_keys().unwrap_or_default();
        let db_liked = self.stats.list_liked_keys().unwrap_or_default();
        let (max_event_id, feedback_updated_at) =
            self.stats.current_history_watermark().unwrap_or((0, 0));
        let prepared = prepare_state(
            input,
            &events,
            &exclusions,
            &db_disliked,
            &db_liked,
            now_unix,
        );
        if let Some(ref profile) = prepared.taste_profile {
            if !self.stats.is_history_paused().unwrap_or(false) {
                let _ = self.stats.save_user_taste_profile(profile);
            }
        }
        let time_bucket = TimeBucket::from_hour(input.local_hour.unwrap_or(14));
        let watermark = build_mix_watermark(
            max_event_id,
            feedback_updated_at,
            input,
            prepared.used_motif_count,
            time_bucket,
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
    cover_by_id: HashMap<String, String>,
    cover_by_canon: HashMap<String, String>,
    taste_centroid: Option<Vec<f32>>,
    taste_profile: Option<UserTasteProfile>,
    used_motif_count: u32,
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

fn lookup_motif(
    enabled: bool,
    track_id: &str,
    canon: &str,
    by_id: &HashMap<String, MotifAnalysis>,
    by_canon: &HashMap<String, MotifAnalysis>,
) -> Option<MotifAnalysis> {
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
    events: &[PlayEventRecord],
    exclusions: &[MixExclusion],
    db_disliked: &[String],
    db_liked: &[String],
    now_unix: u64,
) -> PreparedMixState {
    let mut excluded_tracks: HashSet<String> = HashSet::new();
    let mut excluded_artists: HashSet<String> = HashSet::new();
    for ex in exclusions {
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
    for key in db_disliked {
        let clean = key.trim().to_lowercase();
        if !clean.is_empty() {
            excluded_tracks.insert(clean);
        }
    }
    let db_liked_set: HashSet<String> = db_liked
        .iter()
        .map(|s| s.trim().to_lowercase())
        .filter(|s| !s.is_empty())
        .collect();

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
            motif: lookup_motif(
                input.motif_enabled,
                &track.id,
                &canon,
                &input.motif_by_track_id,
                &input.motif_by_canonical_key,
            ),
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
            motif: lookup_motif(
                input.motif_enabled,
                &synth.id,
                &canon,
                &input.motif_by_track_id,
                &input.motif_by_canonical_key,
            ),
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

    // Build normalized 64-D Motif user taste profile (centroid + mood + genre) from liked/completed tracks,
    // repelling away from early-skipped and disliked Motif vectors.
    let disliked_motifs = if input.motif_enabled {
        collect_disliked_motifs(input, &excluded_tracks)
    } else {
        Vec::new()
    };
    let taste_profile = if input.motif_enabled {
        compute_taste_profile(
            &candidates,
            &signals_by_key,
            &disliked_motifs,
            input.scope_key.trim(),
            now_unix,
        )
    } else {
        None
    };
    let taste_centroid = taste_profile.as_ref().map(|p| p.centroid.clone());
    let used_motif_count = candidates.iter().filter(|c| c.motif.is_some()).count() as u32;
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
        cover_by_id,
        cover_by_canon,
        taste_centroid,
        taste_profile,
        used_motif_count,
        used_listening_events,
        is_personalized,
        skipped_missing_count,
    }
}

fn cosine_similarity(a: &[f32], b: &[f32]) -> f64 {
    if a.is_empty() || a.len() != b.len() {
        return 0.0;
    }
    let mut dot = 0.0f64;
    let mut na = 0.0f64;
    let mut nb = 0.0f64;
    for (&x, &y) in a.iter().zip(b.iter()) {
        let xf = f64::from(x);
        let yf = f64::from(y);
        dot += xf * yf;
        na += xf * xf;
        nb += yf * yf;
    }
    let denom = (na * nb).sqrt();
    if denom <= 1e-9 {
        0.0
    } else {
        (dot / denom).clamp(-1.0, 1.0)
    }
}

fn collect_disliked_motifs(
    input: &MixBuildInput,
    excluded_tracks: &HashSet<String>,
) -> Vec<MotifAnalysis> {
    let mut out = Vec::new();
    let mut seen_keys: HashSet<String> = HashSet::new();
    for (id, motif) in &input.motif_by_track_id {
        if motif.embedding.is_empty() {
            continue;
        }
        let lower = id.trim().to_lowercase();
        if excluded_tracks.contains(&lower) && seen_keys.insert(format!("id:{lower}")) {
            out.push(motif.clone());
        }
    }
    for (canon, motif) in &input.motif_by_canonical_key {
        if motif.embedding.is_empty() {
            continue;
        }
        let lower = canon.trim().to_lowercase();
        if excluded_tracks.contains(&lower) && seen_keys.insert(format!("canon:{lower}")) {
            out.push(motif.clone());
        }
    }
    out
}

fn compute_taste_profile(
    candidates: &[CandidateEntry],
    signals_by_key: &HashMap<String, TrackSignal>,
    disliked_motifs: &[MotifAnalysis],
    scope_key: &str,
    now_unix: u64,
) -> Option<UserTasteProfile> {
    let mut sum: Vec<f64> = Vec::new();
    let mut mood_sum = [0.0f64; 4];
    let mut genre_sum: Vec<f64> = Vec::new();
    let mut total_w = 0.0f64;
    let mut sample_count = 0u32;
    let mut model_version = 2u32;
    for c in candidates {
        let Some(ref motif) = c.motif else {
            continue;
        };
        if motif.embedding.is_empty() {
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
        if sum.is_empty() {
            sum.resize(motif.embedding.len(), 0.0);
        }
        if sum.len() != motif.embedding.len() {
            continue;
        }
        for (dst, &val) in sum.iter_mut().zip(motif.embedding.iter()) {
            *dst += f64::from(val) * pos_w;
        }
        for (dst, &val) in mood_sum.iter_mut().zip(motif.mood_scores.iter()) {
            *dst += f64::from(val.clamp(0.0, 1.0)) * pos_w;
        }
        if genre_sum.is_empty() && !motif.genre_scores.is_empty() {
            genre_sum.resize(motif.genre_scores.len(), 0.0);
        }
        if genre_sum.len() == motif.genre_scores.len() {
            for (dst, &val) in genre_sum.iter_mut().zip(motif.genre_scores.iter()) {
                *dst += f64::from(val.clamp(0.0, 1.0)) * pos_w;
            }
        }
        model_version = motif.model_version.max(1);
        total_w += pos_w;
        sample_count += 1;
    }
    if sample_count == 0 || total_w <= 0.0 || sum.is_empty() {
        return None;
    }
    // Repel centroid away from early-skipped tracks (-0.35 per skip, capped at -1.0).
    for c in candidates {
        let Some(ref motif) = c.motif else {
            continue;
        };
        if motif.embedding.len() != sum.len() {
            continue;
        }
        let skips = signals_by_key
            .get(&c.canonical_key)
            .map(|s| s.skip_count)
            .unwrap_or(0);
        if skips == 0 {
            continue;
        }
        let repel = (f64::from(skips) * 0.35).min(1.0);
        for (dst, &val) in sum.iter_mut().zip(motif.embedding.iter()) {
            *dst -= f64::from(val) * repel;
        }
    }
    // Repel centroid away from disliked/excluded tracks (-0.8 per track).
    for motif in disliked_motifs {
        if motif.embedding.len() != sum.len() {
            continue;
        }
        for (dst, &val) in sum.iter_mut().zip(motif.embedding.iter()) {
            *dst -= f64::from(val) * 0.8;
        }
    }
    let norm = sum.iter().map(|v| v * v).sum::<f64>().sqrt();
    if norm <= 1e-9 {
        return None;
    }
    let centroid: Vec<f32> = sum.into_iter().map(|v| (v / norm) as f32).collect();
    let mood_pref: [f32; 4] = [
        (mood_sum[0] / total_w) as f32,
        (mood_sum[1] / total_w) as f32,
        (mood_sum[2] / total_w) as f32,
        (mood_sum[3] / total_w) as f32,
    ];
    let genre_pref: Vec<f32> = genre_sum
        .into_iter()
        .map(|v| (v / total_w) as f32)
        .collect();
    let scope = if scope_key.is_empty() {
        "global".to_string()
    } else {
        scope_key.to_string()
    };
    Some(UserTasteProfile {
        scope,
        model_version,
        centroid,
        mood_pref,
        genre_pref,
        sample_count,
        updated_at_unix: now_unix,
    })
}

fn motif_genre_score(motif: &MotifAnalysis, indices: &[usize]) -> f64 {
    let mut best = 0.0f64;
    for &idx in indices {
        if let Some(&v) = motif.genre_scores.get(idx) {
            best = best.max(f64::from(v.clamp(0.0, 1.0)));
        }
    }
    best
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

    for (idx, c) in state.candidates.iter().enumerate() {
        let sig = state.signals_by_key.get(&c.canonical_key);
        let artist_aff = state
            .artist_affinity
            .get(&c.artist_key)
            .copied()
            .unwrap_or(0.0);
        let cid = state.artist_cluster.get(&c.artist_key).copied();
        let jitter = (rng.next_f32() as f64) * 0.18;

        // Cold-start honest fallback: preserve recent/liked order without fabricating personalization,
        // while keeping Discovery focused on fresh unheard tracks whenever available in the pool.
        if !state.is_personalized {
            let base = if kind == MixKind::Discovery {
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
                + jitter;
            let reason = if kind == MixKind::Discovery && !c.liked {
                if !c.track.artist.trim().is_empty() && artist_aff > 0.25 {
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
                let plays = sig
                    .map(|s| s.completed_count + s.partial_count)
                    .unwrap_or(0);
                let skips = sig.map(|s| s.skip_count).unwrap_or(0);
                let novelty = 1.0 / (1.0 + plays as f64 * 1.4);
                let skip_pen = (skips as f64) * 0.9;
                let session_boost = state
                    .session_neighbors
                    .get(&c.canonical_key)
                    .map(|(_, pmi)| *pmi * 0.95)
                    .unwrap_or(0.0);
                let acoustic_boost = if c.acoustic.is_some() { 0.25 } else { 0.0 };
                let motif_taste_boost = match (&c.motif, &state.taste_centroid) {
                    (Some(m), Some(centroid)) => {
                        cosine_similarity(&m.embedding, centroid).max(0.0) * 1.4
                    }
                    _ => 0.0,
                };
                // Strongly favor genuinely unheard & non-liked tracks (e.g., provider radio/recommendations)
                // while demoting already-liked tracks so Discovery Mix actually introduces new music.
                let unheard_bonus = if !c.liked && plays == 0 { 2.6 } else { 0.0 };
                let liked_factor = if c.liked { 0.25 } else { 1.0 };
                let s = ((artist_aff.max(0.0) * 0.48
                    + session_boost
                    + unheard_bonus
                    + 0.9
                    + acoustic_boost
                    + motif_taste_boost)
                    * novelty
                    * liked_factor)
                    - skip_pen
                    + jitter;
                let r = if let Some((seed_title, _)) = state.session_neighbors.get(&c.canonical_key)
                {
                    MixReason::SessionNeighbor {
                        seed_title: seed_title.clone(),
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
                let in_cluster = if has_explicit_cluster {
                    cid == Some(target_cid)
                        || state
                            .cluster_descriptors
                            .get(target_cid as usize)
                            .is_some_and(|d| d.artist_keys.contains(&c.artist_key))
                } else if let (Some(ref motif), Some(ref centroid)) =
                    (&c.motif, &state.taste_centroid)
                {
                    // Embedding-clustered fallback when session PMI is sparse: split along
                    // similarity to user taste centroid vs complementary half.
                    let sim = cosine_similarity(&motif.embedding, centroid);
                    if target_cid.is_multiple_of(2) {
                        sim >= 0.45
                    } else {
                        sim < 0.45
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
                let motif_sim_boost = match (&c.motif, &state.taste_centroid) {
                    (Some(m), Some(centroid)) => {
                        cosine_similarity(&m.embedding, centroid).max(0.0) * 0.9
                    }
                    _ => 0.0,
                };
                let plays = sig
                    .map(|s| s.completed_count + s.partial_count)
                    .unwrap_or(0);
                let fresh_blend = if !c.liked && plays == 0 { 0.95 } else { 0.0 };
                let cluster_bonus = if in_cluster { 2.4 } else { 0.0 };
                let base = sig.map(|s| s.long_term_score).unwrap_or(0.0)
                    + if c.liked { 1.15 } else { 0.45 + fresh_blend }
                    + artist_aff * 0.25
                    + cluster_bonus
                    + motif_sim_boost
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
                let acoustic_chill = if let Some(ref motif) = c.motif {
                    // mood_scores = [energy, valence, chill, acousticness]
                    let mood_fit = f64::from(motif.mood_scores[2].clamp(0.0, 1.0)) * 1.4
                        + f64::from(motif.mood_scores[3].clamp(0.0, 1.0)) * 0.8
                        + f64::from((1.0 - motif.mood_scores[0]).clamp(0.0, 1.0)) * 0.9;
                    // genres: lofi_chill(8), ambient(10), classical(14), acoustic_folk(15)
                    let genre_fit = motif_genre_score(motif, &[8, 10, 14, 15]) * 0.7;
                    mood_fit + genre_fit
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
                let motif_taste_sim = match (&c.motif, &state.taste_centroid) {
                    (Some(m), Some(centroid)) => {
                        cosine_similarity(&m.embedding, centroid).max(0.0) * 0.5
                    }
                    _ => 0.0,
                };
                let s = base + calm_hours * 0.28 + acoustic_chill + motif_taste_sim + jitter;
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
                let acoustic_energy = if let Some(ref motif) = c.motif {
                    // mood_scores = [energy, valence, chill, acousticness]
                    let mood_fit = f64::from(motif.mood_scores[0].clamp(0.0, 1.0)) * 1.5
                        + f64::from(motif.mood_scores[1].clamp(0.0, 1.0)) * 0.5
                        + f64::from((1.0 - motif.mood_scores[2]).clamp(0.0, 1.0)) * 0.7;
                    // genres: rock(0), metal(1), hiphop_rap(6), trap_phonk(7), electronic_edm(9)
                    let genre_fit = motif_genre_score(motif, &[0, 1, 6, 7, 9]) * 0.7;
                    mood_fit + genre_fit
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
                let motif_taste_sim = match (&c.motif, &state.taste_centroid) {
                    (Some(m), Some(centroid)) => {
                        cosine_similarity(&m.embedding, centroid).max(0.0) * 0.5
                    }
                    _ => 0.0,
                };
                let s = base + active_hours * 0.28 + acoustic_energy + motif_taste_sim + jitter;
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

        if score > -2.0 {
            scored.push((idx, score, reason, cid));
        }
    }

    // Layer 4: MMR Diversity Re-ranking with graceful single-artist relaxation.
    let theta = match kind {
        MixKind::OnRepeat => 0.78,
        MixKind::Discovery => 0.60,
        _ => 0.70,
    };
    let max_per_artist = if kind == MixKind::OnRepeat { 5 } else { 4 };
    let selected = mmr_select(&scored, &state.candidates, limit, theta, max_per_artist, 3);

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
        used_motif_count: state.used_motif_count,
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

    for strict_pass in [true, false] {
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
    if let (Some(ref ma), Some(ref mb)) = (&a.motif, &b.motif) {
        let emb_sim = cosine_similarity(&ma.embedding, &mb.embedding).max(0.0);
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
    used_motif_count: u32,
    time_bucket: TimeBucket,
) -> String {
    let liked_hash = hash_string_set(&input.liked_track_ids);
    let disliked_hash = hash_string_set(&input.disliked_track_ids);
    let motif_bit = u8::from(input.motif_enabled);
    format!(
        "{max_event_id}:{feedback_updated_at}:{liked_hash}:{disliked_hash}:{used_motif_count}:{motif_bit}:{}",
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
    fn motif_ranks_chill_energy_and_discovery_deterministically() {
        let root = temp_dir("motif_ranking");
        let paths = CorePaths::for_app_roots(&root, &root);
        let db = StatsDb::open_with_paths(&paths).unwrap();
        let now = 1_750_000_000u64;

        let chill_track = mk_track("dz:chill", "Calm Waves", "Artist A", "A");
        let energy_track = mk_track("dz:energy", "Hyper Beat", "Artist B", "B");
        let liked_seed = mk_track("dz:seed", "Seed", "Artist C", "C");
        let discovery_match = mk_track("dz:match", "Soundalike", "Artist D", "D");
        let discovery_other = mk_track("dz:other", "Distant", "Artist E", "E");

        let mut emb_seed = vec![0.0f32; 64];
        emb_seed[0] = 1.0;
        let mut emb_match = vec![0.0f32; 64];
        emb_match[0] = 0.98;
        emb_match[1] = 0.19;
        let mut emb_other = vec![0.0f32; 64];
        emb_other[2] = 1.0;

        let mut motif_by_track_id = HashMap::new();
        motif_by_track_id.insert(
            "dz:chill".to_string(),
            MotifAnalysis {
                model_version: 2,
                embedding: emb_other.clone(),
                mood_scores: [0.1, 0.4, 0.95, 0.85],
                genre_scores: {
                    let mut g = vec![0.0f32; 20];
                    g[10] = 0.95; // ambient
                    g
                },
            },
        );
        motif_by_track_id.insert(
            "dz:energy".to_string(),
            MotifAnalysis {
                model_version: 2,
                embedding: emb_other.clone(),
                mood_scores: [0.98, 0.8, 0.05, 0.05],
                genre_scores: {
                    let mut g = vec![0.0f32; 20];
                    g[9] = 0.95; // electronic_edm
                    g
                },
            },
        );
        motif_by_track_id.insert(
            "dz:seed".to_string(),
            MotifAnalysis {
                model_version: 2,
                embedding: emb_seed,
                mood_scores: [0.5, 0.5, 0.5, 0.5],
                genre_scores: vec![0.0f32; 20],
            },
        );
        motif_by_track_id.insert(
            "dz:match".to_string(),
            MotifAnalysis {
                model_version: 2,
                embedding: emb_match,
                mood_scores: [0.5, 0.5, 0.5, 0.5],
                genre_scores: vec![0.0f32; 20],
            },
        );
        motif_by_track_id.insert(
            "dz:other".to_string(),
            MotifAnalysis {
                model_version: 2,
                embedding: emb_other,
                mood_scores: [0.5, 0.5, 0.5, 0.5],
                genre_scores: vec![0.0f32; 20],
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
            motif_by_track_id,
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
    fn taste_profile_repels_skipped_and_disliked_and_respects_history_pause() {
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

        let mut emb_like = vec![0.0f32; 64];
        emb_like[0] = 1.0;
        let mut emb_skip = vec![0.0f32; 64];
        emb_skip[1] = 1.0;
        let mut emb_dis = vec![0.0f32; 64];
        emb_dis[2] = 1.0;

        let mut motif_by_track_id = HashMap::new();
        motif_by_track_id.insert(
            t_like.id.clone(),
            MotifAnalysis {
                model_version: 2,
                embedding: emb_like,
                mood_scores: [0.5, 0.5, 0.5, 0.5],
                genre_scores: vec![0.1; 20],
            },
        );
        motif_by_track_id.insert(
            t_skip.id.clone(),
            MotifAnalysis {
                model_version: 2,
                embedding: emb_skip,
                mood_scores: [0.5, 0.5, 0.5, 0.5],
                genre_scores: vec![0.1; 20],
            },
        );
        motif_by_track_id.insert(
            t_dis.id.clone(),
            MotifAnalysis {
                model_version: 2,
                embedding: emb_dis,
                mood_scores: [0.5, 0.5, 0.5, 0.5],
                genre_scores: vec![0.1; 20],
            },
        );

        let input = MixBuildInput {
            candidates: vec![t_like.clone(), t_skip.clone(), t_dis.clone()],
            liked_track_ids: HashSet::from([t_like.id.clone()]),
            disliked_track_ids: HashSet::from([t_dis.id.clone()]),
            motif_by_track_id,
            now_unix: Some(now),
            local_hour: Some(12),
            track_limit: 10,
            scope_key: "test".to_string(),
            motif_enabled: true,
            ..Default::default()
        };

        let engine = MixEngine::new(&db);
        let _ = engine.generate_all(&input, true).unwrap();
        let saved = db
            .load_user_taste_profile("test")
            .unwrap()
            .expect("saved profile");
        assert!(saved.centroid[0] > 0.0, "positive pull along dim 0");
        assert!(saved.centroid[1] < 0.0, "skip repulsion along dim 1");
        assert!(saved.centroid[2] < 0.0, "dislike repulsion along dim 2");

        // When history is paused, profile must NOT be saved/updated.
        db.clear_mix_history().unwrap();
        db.set_mix_history_paused(true).unwrap();
        let _ = engine.generate_all(&input, true).unwrap();
        assert_eq!(db.load_user_taste_profile("test").unwrap(), None);

        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn mix_watermark_changes_on_likes_dislikes_and_motif_toggle() {
        let base = MixBuildInput {
            liked_track_ids: HashSet::from(["a".to_string()]),
            disliked_track_ids: HashSet::new(),
            motif_enabled: true,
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

        let mut changed_motif = base;
        changed_motif.motif_enabled = false;
        assert_ne!(
            w_base,
            build_mix_watermark(10, 20, &changed_motif, 3, TimeBucket::Afternoon)
        );
    }
}
