//! Background Discovery Mix sync worker and lazy provider track resolution.
//!
//! 1. **Periodic Candidate Sync**: `maybe_run_discovery_sync` triggers
//!    `sonata_core::discovery::sync_discovery_candidates` on a 24-hour cadence (or earlier when
//!    the pending candidate pool drops below `min_pending_pool`).
//! 2. **Lazy Provider Resolution**: `resolve_pending_candidates_lazy` resolves up to `limit`
//!    pending candidates against the active streaming provider, caching verified matches
//!    (`confidence >= 0.78`) inside `provider_track_map` and stopping once `target_verified_count`
//!    is reached.

use anyhow::Result;
use sonata_core::cache::CacheDb;
use sonata_core::discovery::{sync_discovery_candidates, DiscoverySyncConfig, DiscoverySyncReport};
use sonata_core::providers::Track;
use sonata_core::stats::{canonical_track_key, ProviderTrackMapRecord, StatsDb};
use std::collections::HashSet;
use std::future::Future;

/// Default interval between background Discovery Mix sync runs (24 hours).
pub const DEFAULT_DISCOVERY_SYNC_INTERVAL_SECS: u64 = 24 * 60 * 60;
/// Minimum pending candidate pool size before triggering an early background refill.
pub const DEFAULT_MIN_PENDING_POOL: usize = 100;
/// Maximum number of pending candidates resolved in one lazy foreground/background pass.
pub const DEFAULT_LAZY_RESOLVE_LIMIT: usize = 80;
/// Verified playable candidate target at which a lazy resolution pass stops early.
pub const DEFAULT_TARGET_VERIFIED_COUNT: usize = 40;
/// Minimum title/artist match confidence required to accept a provider track mapping.
pub const DEFAULT_MATCH_CONFIDENCE_THRESHOLD: f32 = 0.78;

/// Scheduling and batching knobs for the runtime Discovery Mix worker.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct DiscoverySyncWorkerConfig {
    pub interval_secs: u64,
    pub min_pending_pool: usize,
    pub lazy_resolve_limit: usize,
    pub target_verified_count: usize,
}

impl Default for DiscoverySyncWorkerConfig {
    fn default() -> Self {
        Self {
            interval_secs: DEFAULT_DISCOVERY_SYNC_INTERVAL_SECS,
            min_pending_pool: DEFAULT_MIN_PENDING_POOL,
            lazy_resolve_limit: DEFAULT_LAZY_RESOLVE_LIMIT,
            target_verified_count: DEFAULT_TARGET_VERIFIED_COUNT,
        }
    }
}

/// Summary counters returned by [`resolve_pending_candidates_lazy`].
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct LazyResolveSummary {
    pub attempted: usize,
    pub resolved: usize,
    pub already_mapped: usize,
    pub not_found: usize,
    pub errors: usize,
}

/// Minimal candidate record decoupled from concrete SQLite row structs for unit testing.
#[derive(Debug, Clone, PartialEq, Eq)]
struct PendingCandidateRef {
    candidate_key: String,
    title: String,
    artist: String,
}

/// Internal persistence abstraction allowing deterministic unit tests for lazy resolution caps.
trait CandidateResolveStore {
    fn list_pending(&self, limit: usize) -> Vec<PendingCandidateRef>;
    fn lookup_mapped(&self, canonical_key: &str, provider_key: &str) -> Option<String>;
    fn upsert_map(
        &self,
        canonical_key: &str,
        provider_key: &str,
        provider_track_id: &str,
        confidence: f32,
    );
    fn mark_resolved(&self, candidate_key: &str, provider_track_id: &str);
    fn mark_not_found(&self, candidate_key: &str);
}

fn now_unix_secs() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0)
}

struct StatsDbResolveStore<'a> {
    stats_db: &'a StatsDb,
}

impl CandidateResolveStore for StatsDbResolveStore<'_> {
    fn list_pending(&self, limit: usize) -> Vec<PendingCandidateRef> {
        self.stats_db
            .list_discovery_candidates(Some("pending"), now_unix_secs(), limit)
            .unwrap_or_default()
            .into_iter()
            .map(|c| PendingCandidateRef {
                candidate_key: c.candidate_key,
                title: c.title,
                artist: c.artist,
            })
            .collect()
    }

    fn lookup_mapped(&self, canonical_key: &str, provider_key: &str) -> Option<String> {
        self.stats_db
            .lookup_provider_track_map(canonical_key, provider_key)
            .ok()
            .flatten()
            .map(|rec| rec.track_id)
    }

    fn upsert_map(
        &self,
        canonical_key: &str,
        provider_key: &str,
        provider_track_id: &str,
        confidence: f32,
    ) {
        let _ = self
            .stats_db
            .upsert_provider_track_map(&ProviderTrackMapRecord {
                canonical_key: canonical_key.to_string(),
                provider_scope: provider_key.to_string(),
                track_id: provider_track_id.to_string(),
                recording_mbid: None,
                artist_mbid: None,
                duration_secs: None,
                confidence,
                verified_at_unix: now_unix_secs(),
            });
    }

    fn mark_resolved(&self, candidate_key: &str, provider_track_id: &str) {
        let _ = self
            .stats_db
            .mark_discovery_candidate_resolved(candidate_key, provider_track_id);
    }

    fn mark_not_found(&self, candidate_key: &str) {
        let _ = self
            .stats_db
            .mark_discovery_candidate_not_found(candidate_key);
    }
}

/// Runs `sync_discovery_candidates` when `force` is set, the 24-hour interval has elapsed, or
/// the pending candidate pool has fallen below `worker_cfg.min_pending_pool`.
#[allow(clippy::too_many_arguments)]
pub async fn maybe_run_discovery_sync(
    http: &reqwest::Client,
    cache_db: &CacheDb,
    stats_db: &StatsDb,
    worker_cfg: &DiscoverySyncWorkerConfig,
    sync_cfg: &DiscoverySyncConfig,
    last_sync_epoch_secs: Option<i64>,
    now_epoch_secs: i64,
    force: bool,
) -> Result<Option<DiscoverySyncReport>> {
    if !force {
        let interval_due = last_sync_epoch_secs.is_none_or(|last| {
            now_epoch_secs.saturating_sub(last) >= worker_cfg.interval_secs as i64
        });
        if !interval_due {
            let db = stats_db.clone();
            let min_pool = worker_cfg.min_pending_pool;
            let pending_len = tokio::task::spawn_blocking(move || {
                db.list_discovery_candidates(Some("pending"), now_epoch_secs, min_pool)
                    .map(|v| v.len())
                    .unwrap_or(0)
            })
            .await
            .unwrap_or(0);
            if pending_len >= worker_cfg.min_pending_pool {
                return Ok(None);
            }
        }
    }

    let report = sync_discovery_candidates(http, stats_db, cache_db, sync_cfg, now_epoch_secs)
        .await
        .map_err(|err| anyhow::anyhow!("discovery sync failed: {err}"))?;
    Ok(Some(report))
}

/// Lazily resolves pending discovery candidates against the active streaming provider via
/// `search_fn`, persisting matches with confidence `>= 0.78`.
pub async fn resolve_pending_candidates_lazy<F, Fut>(
    stats_db: &StatsDb,
    provider_key: &str,
    worker_cfg: &DiscoverySyncWorkerConfig,
    search_fn: F,
) -> Result<LazyResolveSummary>
where
    F: FnMut(String) -> Fut,
    Fut: Future<Output = Result<Vec<Track>>>,
{
    let store = StatsDbResolveStore { stats_db };
    Ok(resolve_candidates_with_store(
        &store,
        provider_key,
        worker_cfg.lazy_resolve_limit,
        worker_cfg.target_verified_count,
        search_fn,
    )
    .await)
}

async fn resolve_candidates_with_store<S, F, Fut>(
    store: &S,
    provider_key: &str,
    limit: usize,
    target_verified: usize,
    mut search_fn: F,
) -> LazyResolveSummary
where
    S: CandidateResolveStore,
    F: FnMut(String) -> Fut,
    Fut: Future<Output = Result<Vec<Track>>>,
{
    let mut summary = LazyResolveSummary::default();
    if limit == 0 || target_verified == 0 {
        return summary;
    }

    let pending = store.list_pending(limit);
    for cand in pending {
        if summary.attempted >= limit || summary.resolved >= target_verified {
            break;
        }
        summary.attempted += 1;

        let canonical_key = if cand.candidate_key.trim().is_empty() {
            canonical_track_key(&cand.title, &cand.artist)
        } else {
            cand.candidate_key.clone()
        };

        if let Some(existing_id) = store.lookup_mapped(&canonical_key, provider_key) {
            store.mark_resolved(&cand.candidate_key, &existing_id);
            summary.already_mapped += 1;
            summary.resolved += 1;
            continue;
        }

        let query = format!("{} {}", cand.artist.trim(), cand.title.trim())
            .trim()
            .to_string();
        if query.is_empty() {
            store.mark_not_found(&cand.candidate_key);
            summary.not_found += 1;
            continue;
        }

        let tracks = match search_fn(query).await {
            Ok(items) => items,
            Err(err) => {
                tracing::debug!(
                    event = "discovery_resolve_search_failed",
                    provider = %provider_key,
                    candidate_key = %cand.candidate_key,
                    error = %err,
                    "discovery candidate provider search failed"
                );
                summary.errors += 1;
                continue;
            }
        };

        let best = tracks
            .into_iter()
            .map(|track| {
                let conf = score_candidate_match(&cand.title, &cand.artist, &track);
                (conf, track)
            })
            .max_by(|a, b| a.0.total_cmp(&b.0));

        if let Some((confidence, track)) = best {
            if confidence >= DEFAULT_MATCH_CONFIDENCE_THRESHOLD && !track.id.trim().is_empty() {
                store.upsert_map(&canonical_key, provider_key, &track.id, confidence);
                store.mark_resolved(&cand.candidate_key, &track.id);
                summary.resolved += 1;
                continue;
            }
        }

        store.mark_not_found(&cand.candidate_key);
        summary.not_found += 1;
    }

    summary
}

/// Computes a `[0.0, 1.0]` confidence score comparing a discovery candidate against a provider
/// search result using normalized title (55%) and artist (45%) similarity.
pub fn score_candidate_match(candidate_title: &str, candidate_artist: &str, track: &Track) -> f32 {
    let title_sim = text_similarity(candidate_title, &track.title);
    let artist_sim = text_similarity(candidate_artist, &track.artist);
    if title_sim < 0.35 || artist_sim < 0.25 {
        return (0.55 * title_sim + 0.45 * artist_sim).min(0.65);
    }
    (0.55 * title_sim + 0.45 * artist_sim).clamp(0.0, 1.0)
}

fn normalize_match_text(raw: &str) -> String {
    let lower = raw.trim().to_lowercase();
    let stripped = strip_edition_suffixes(&lower);
    let mut out = String::with_capacity(stripped.len());
    let mut prev_space = true;
    for ch in stripped.chars() {
        if ch.is_alphanumeric() {
            out.push(ch);
            prev_space = false;
        } else if !prev_space {
            out.push(' ');
            prev_space = true;
        }
    }
    out.trim().to_string()
}

fn strip_edition_suffixes(input: &str) -> String {
    let mut result = String::with_capacity(input.len());
    let mut depth = 0usize;
    let mut bracket = String::new();
    for ch in input.chars() {
        match ch {
            '(' | '[' => {
                if depth == 0 {
                    bracket.clear();
                }
                depth += 1;
            }
            ')' | ']' if depth > 0 => {
                depth -= 1;
                if depth == 0 {
                    let b = bracket.trim();
                    let is_noise = b.contains("remaster")
                        || b.contains("official")
                        || b.contains("audio")
                        || b.contains("video")
                        || b.contains("lyrics")
                        || b.contains("explicit")
                        || b.contains("feat")
                        || b.contains("ft.");
                    if !is_noise {
                        result.push(' ');
                        result.push_str(b);
                        result.push(' ');
                    }
                    bracket.clear();
                }
            }
            _ => {
                if depth > 0 {
                    bracket.push(ch);
                } else {
                    result.push(ch);
                }
            }
        }
    }
    if depth > 0 && !bracket.is_empty() {
        result.push(' ');
        result.push_str(&bracket);
    }
    if let Some((head, tail)) = result.split_once(" - ") {
        let t = tail.trim();
        if t.contains("remaster") || t.contains("single") || t.contains("radio edit") {
            return head.to_string();
        }
    }
    result
}

fn text_similarity(a: &str, b: &str) -> f32 {
    let na = normalize_match_text(a);
    let nb = normalize_match_text(b);
    if na.is_empty() || nb.is_empty() {
        return 0.0;
    }
    if na == nb {
        return 1.0;
    }
    let ta: HashSet<&str> = na.split_whitespace().collect();
    let tb: HashSet<&str> = nb.split_whitespace().collect();
    let intersection = ta.intersection(&tb).count() as f32;
    let union = ta.union(&tb).count() as f32;
    let jaccard = if union > 0.0 {
        intersection / union
    } else {
        0.0
    };
    let containment = if !ta.is_empty() && !tb.is_empty() {
        intersection / (ta.len().min(tb.len()) as f32)
    } else {
        0.0
    };
    if na.contains(&nb) || nb.contains(&na) {
        (0.55 * jaccard + 0.45 * containment).max(0.84)
    } else {
        (0.70 * jaccard + 0.30 * containment).clamp(0.0, 1.0)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use sonata_core::providers::ProviderSource;
    use std::cell::RefCell;
    use std::collections::HashMap;

    fn test_track(id: &str, title: &str, artist: &str) -> Track {
        Track {
            id: id.to_string(),
            title: title.to_string(),
            artist: artist.to_string(),
            album: String::new(),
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

    struct MockStore {
        pending: Vec<PendingCandidateRef>,
        mapped: RefCell<HashMap<(String, String), String>>,
        resolved: RefCell<Vec<(String, String)>>,
        not_found: RefCell<Vec<String>>,
    }

    impl CandidateResolveStore for MockStore {
        fn list_pending(&self, limit: usize) -> Vec<PendingCandidateRef> {
            self.pending.iter().take(limit).cloned().collect()
        }

        fn lookup_mapped(&self, canonical_key: &str, provider_key: &str) -> Option<String> {
            self.mapped
                .borrow()
                .get(&(canonical_key.to_string(), provider_key.to_string()))
                .cloned()
        }

        fn upsert_map(
            &self,
            canonical_key: &str,
            provider_key: &str,
            provider_track_id: &str,
            _confidence: f32,
        ) {
            self.mapped.borrow_mut().insert(
                (canonical_key.to_string(), provider_key.to_string()),
                provider_track_id.to_string(),
            );
        }

        fn mark_resolved(&self, candidate_key: &str, provider_track_id: &str) {
            self.resolved
                .borrow_mut()
                .push((candidate_key.to_string(), provider_track_id.to_string()));
        }

        fn mark_not_found(&self, candidate_key: &str) {
            self.not_found.borrow_mut().push(candidate_key.to_string());
        }
    }

    #[test]
    fn score_candidate_match_rewards_exact_and_edition_variants_and_rejects_mismatch() {
        let exact = test_track("t1", "Midnight City", "M83");
        assert!((score_candidate_match("Midnight City", "M83", &exact) - 1.0).abs() < 1e-5);

        let remaster = test_track("t2", "Midnight City (2022 Remaster)", "M83");
        assert!(
            score_candidate_match("Midnight City", "M83", &remaster)
                >= DEFAULT_MATCH_CONFIDENCE_THRESHOLD
        );

        let official_audio = test_track("t3", "Blinding Lights [Official Audio]", "The Weeknd");
        assert!(
            score_candidate_match("Blinding Lights", "The Weeknd", &official_audio)
                >= DEFAULT_MATCH_CONFIDENCE_THRESHOLD
        );

        let wrong_artist = test_track("t4", "Midnight City", "Totally Different Band");
        assert!(
            score_candidate_match("Midnight City", "M83", &wrong_artist)
                < DEFAULT_MATCH_CONFIDENCE_THRESHOLD
        );

        let wrong_both = test_track("t5", "Ocean Eyes", "Billie Eilish");
        assert!(score_candidate_match("Midnight City", "M83", &wrong_both) < 0.3);
    }

    #[tokio::test]
    async fn resolve_candidates_respects_lazy_limit_target_and_threshold() {
        let pending = vec![
            PendingCandidateRef {
                candidate_key: "cached|artist".to_string(),
                title: "Cached".to_string(),
                artist: "Artist".to_string(),
            },
            PendingCandidateRef {
                candidate_key: "hit|band".to_string(),
                title: "Hit".to_string(),
                artist: "Band".to_string(),
            },
            PendingCandidateRef {
                candidate_key: "miss|ghost".to_string(),
                title: "Miss".to_string(),
                artist: "Ghost".to_string(),
            },
            PendingCandidateRef {
                candidate_key: "over|cap".to_string(),
                title: "Over".to_string(),
                artist: "Cap".to_string(),
            },
        ];
        let mut initial_map = HashMap::new();
        initial_map.insert(
            ("cached|artist".to_string(), "ytm".to_string()),
            "pre-1".to_string(),
        );
        let store = MockStore {
            pending,
            mapped: RefCell::new(initial_map),
            resolved: RefCell::new(Vec::new()),
            not_found: RefCell::new(Vec::new()),
        };

        let mut searches = 0usize;
        let summary = resolve_candidates_with_store(&store, "ytm", 3, 2, |q| {
            searches += 1;
            async move {
                if q == "Band Hit" {
                    Ok(vec![test_track("ytm-2", "Hit", "Band")])
                } else {
                    Ok(vec![test_track("ytm-bad", "Completely Unrelated", "Other")])
                }
            }
        })
        .await;

        assert_eq!(
            searches, 1,
            "already-mapped + resolved hit target=2 immediately"
        );
        assert_eq!(summary.attempted, 2);
        assert_eq!(summary.already_mapped, 1);
        assert_eq!(summary.resolved, 2);
        assert_eq!(summary.not_found, 0);
        assert_eq!(store.resolved.borrow().len(), 2);
        assert_eq!(
            store
                .mapped
                .borrow()
                .get(&("hit|band".to_string(), "ytm".to_string())),
            Some(&"ytm-2".to_string())
        );
    }

    #[tokio::test]
    async fn resolve_candidates_marks_low_confidence_as_not_found_and_caps_attempts() {
        let pending = vec![
            PendingCandidateRef {
                candidate_key: "alpha|one".to_string(),
                title: "Alpha".to_string(),
                artist: "One".to_string(),
            },
            PendingCandidateRef {
                candidate_key: "beta|two".to_string(),
                title: "Beta".to_string(),
                artist: "Two".to_string(),
            },
        ];
        let store = MockStore {
            pending,
            mapped: RefCell::new(HashMap::new()),
            resolved: RefCell::new(Vec::new()),
            not_found: RefCell::new(Vec::new()),
        };

        let summary = resolve_candidates_with_store(&store, "deezer", 1, 10, |_| async {
            Ok(vec![test_track("d-wrong", "Wrong Song", "Wrong Artist")])
        })
        .await;

        assert_eq!(summary.attempted, 1);
        assert_eq!(summary.resolved, 0);
        assert_eq!(summary.not_found, 1);
        assert_eq!(*store.not_found.borrow(), vec!["alpha|one".to_string()]);
    }
}
