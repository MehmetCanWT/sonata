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
