use super::*;

pub(super) struct MixBuildContext {
    pub(super) seed: u64,
    pub(super) now_unix: u64,
    pub(super) local_hour: Option<u8>,
    pub(super) track_limit: usize,
}

pub(super) fn build_single_mix(
    mix_id: &str,
    kind: MixKind,
    cluster_id: Option<u16>,
    context: MixBuildContext,
    state: &PreparedMixState,
) -> MixSnapshot {
    let MixBuildContext {
        seed,
        now_unix,
        local_hour,
        track_limit,
    } = context;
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
