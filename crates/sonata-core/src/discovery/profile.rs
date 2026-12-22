//! On-device multi-cluster taste profiling, IEEE-754 fp16 embedding codec, and contextual
//! bandit weight adaptation for MixEngine v2.

use serde::{Deserialize, Serialize};

/// Maximum number of taste clusters retained per `(scope, time_bucket)` slice.
pub const MAX_TASTE_CLUSTERS_PER_BUCKET: usize = 6;
/// Time bucket index representing all listening hours combined (`0..=3` are circadian buckets).
pub const TIME_BUCKET_ALL: u8 = 4;
/// Spawn a new taste cluster when max cosine similarity to existing clusters is below this value.
pub const NEW_CLUSTER_COSINE_THRESHOLD: f32 = 0.55;

/// Persisted multi-cluster user taste profile centroid for one `(scope, time_bucket, cluster_id)`.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct TasteClusterRecord {
    pub scope: String,
    pub time_bucket: u8,
    pub cluster_id: u16,
    pub model_version: u32,
    pub pos_centroid: Vec<f32>,
    pub neg_centroid: Option<Vec<f32>>,
    pub mood_profile: Vec<(String, f32)>,
    pub energy_mean: f32,
    pub bpm_mean: f32,
    pub weight: f32,
    pub sample_count: u32,
    pub updated_at_unix: i64,
}

/// Persisted contextual-bandit scoring weights for a mix/time bucket.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct BanditStateRecord {
    pub bucket_key: String,
    pub w_collab: f32,
    pub w_audio_cos: f32,
    pub w_mood_fit: f32,
    pub w_novelty: f32,
    pub reward_ema: f32,
    pub updates: u32,
    pub updated_at_unix: i64,
}

impl BanditStateRecord {
    /// Returns normalized default bandit weights for `bucket_key`.
    pub fn default_for_bucket(bucket_key: impl Into<String>, now_unix: i64) -> Self {
        Self {
            bucket_key: bucket_key.into(),
            w_collab: 0.38,
            w_audio_cos: 0.28,
            w_mood_fit: 0.14,
            w_novelty: 0.20,
            reward_ema: 0.0,
            updates: 0,
            updated_at_unix: now_unix,
        }
    }

    /// Returns weights redistributed across `(w_collab, w_mood_fit, w_novelty)` when a candidate
    /// lacks a CLAP audio embedding.
    pub fn effective_weights(&self, has_audio_embedding: bool) -> (f32, f32, f32, f32) {
        let wc = self.w_collab.max(0.0);
        let wa = if has_audio_embedding {
            self.w_audio_cos.max(0.0)
        } else {
            0.0
        };
        let wm = self.w_mood_fit.max(0.0);
        let wn = self.w_novelty.max(0.0);
        let sum = wc + wa + wm + wn;
        if sum <= 1e-6 {
            if has_audio_embedding {
                (0.38, 0.28, 0.14, 0.20)
            } else {
                (0.52, 0.0, 0.20, 0.28)
            }
        } else {
            (wc / sum, wa / sum, wm / sum, wn / sum)
        }
    }
}

/// Input event used to update a `(scope, time_bucket)` taste cluster collection.
#[derive(Debug, Clone)]
pub struct ClusterUpdateInput<'a> {
    pub scope: &'a str,
    pub time_bucket: u8,
    pub model_version: u32,
    pub embedding: &'a [f32],
    pub anchors: &'a [(String, f32)],
    pub energy: Option<f32>,
    pub bpm: Option<f32>,
    /// Positive values pull `pos_centroid` toward `embedding`; negative values update
    /// `neg_centroid` and gently repel `pos_centroid`.
    pub signal_weight: f32,
    pub now_unix: i64,
}

/// Normalized feature vector passed to [`update_bandit_reward`].
#[derive(Debug, Clone, Copy, Default)]
pub struct BanditFeatures {
    pub collab: f32,
    pub audio_cos: f32,
    pub mood_fit: f32,
    pub novelty: f32,
}

/// Converts a single IEEE-754 `f32` value to binary16 (`f16`) bits using round-to-nearest-even.
pub fn f32_to_fp16(value: f32) -> u16 {
    let bits = value.to_bits();
    let sign = ((bits >> 16) & 0x8000) as u16;
    let exp = ((bits >> 23) & 0xff) as i32;
    let mantissa = bits & 0x007f_ffff;

    if exp == 0xff {
        // Infinity or NaN.
        if mantissa == 0 {
            return sign | 0x7c00;
        }
        let nan_payload = ((mantissa >> 13) as u16).max(1);
        return sign | 0x7c00 | (nan_payload & 0x03ff);
    }

    let unbiased = exp - 127;
    if unbiased > 15 {
        // Overflow to signed infinity.
        return sign | 0x7c00;
    }

    if unbiased >= -14 {
        // Normal half-precision value.
        let half_exp = ((unbiased + 15) as u16) << 10;
        let half_mant = (mantissa >> 13) as u16;
        let round_bit = (mantissa >> 12) & 1;
        let sticky_bits = mantissa & 0x0fff;
        let mut out = sign | half_exp | half_mant;
        if round_bit != 0 && (sticky_bits != 0 || (half_mant & 1) != 0) {
            out = out.wrapping_add(1);
        }
        return out;
    }

    if unbiased < -24 {
        // Underflow to signed zero.
        return sign;
    }

    // Subnormal half-precision value.
    let shift = (-14 - unbiased) as u32;
    let full_mant = mantissa | 0x0080_0000;
    let half_mant = (full_mant >> (shift + 13)) as u16;
    let round_mask = 1u32 << (shift + 12);
    let sticky_mask = round_mask - 1;
    let round_bit = full_mant & round_mask;
    let sticky_bits = full_mant & sticky_mask;
    let mut out = sign | half_mant;
    if round_bit != 0 && (sticky_bits != 0 || (half_mant & 1) != 0) {
        out = out.wrapping_add(1);
    }
    out
}

/// Converts IEEE-754 binary16 (`f16`) bits back to `f32`.
pub fn fp16_to_f32(bits: u16) -> f32 {
    let sign = u32::from(bits & 0x8000) << 16;
    let exp = (bits >> 10) & 0x1f;
    let mant = bits & 0x03ff;

    let out_bits = if exp == 0 {
        if mant == 0 {
            sign
        } else {
            // Normalize subnormal value.
            let mut m = u32::from(mant);
            let mut e = -14i32;
            while (m & 0x0400) == 0 {
                m <<= 1;
                e -= 1;
            }
            m &= 0x03ff;
            let f_exp = ((e + 127) as u32) << 23;
            sign | f_exp | (m << 13)
        }
    } else if exp == 0x1f {
        if mant == 0 {
            sign | 0x7f80_0000
        } else {
            sign | 0x7fc0_0000 | (u32::from(mant) << 13)
        }
    } else {
        let f_exp = ((i32::from(exp) - 15 + 127) as u32) << 23;
        sign | f_exp | (u32::from(mant) << 13)
    };
    f32::from_bits(out_bits)
}

/// Encodes an `f32` embedding slice as packed little-endian IEEE-754 fp16 bytes.
pub fn encode_embedding_fp16(embedding: &[f32]) -> Vec<u8> {
    let mut out = Vec::with_capacity(embedding.len().saturating_mul(2));
    for &value in embedding {
        out.extend_from_slice(&f32_to_fp16(value).to_le_bytes());
    }
    out
}

/// Decodes packed little-endian IEEE-754 fp16 bytes into an `f32` embedding vector.
pub fn decode_embedding_fp16(bytes: &[u8]) -> Vec<f32> {
    let count = bytes.len() / 2;
    let mut out = Vec::with_capacity(count);
    for chunk in bytes.as_chunks::<2>().0 {
        out.push(fp16_to_f32(u16::from_le_bytes(*chunk)));
    }
    out
}

/// L2-normalizes `vec` in place when its Euclidean norm is finite and greater than `1e-9`.
pub fn l2_normalize(vec: &mut [f32]) {
    let sum_sq: f64 = vec
        .iter()
        .map(|&v| {
            let vf = f64::from(v);
            vf * vf
        })
        .sum();
    let norm = sum_sq.sqrt();
    if norm.is_finite() && norm > 1e-9 {
        let inv = 1.0 / norm;
        for v in vec.iter_mut() {
            *v = (f64::from(*v) * inv) as f32;
        }
    }
}

/// Computes cosine similarity in `[-1.0, 1.0]`, returning `0.0` for empty, mismatched, or zero inputs.
pub fn cosine_similarity(a: &[f32], b: &[f32]) -> f32 {
    if a.is_empty() || a.len() != b.len() {
        return 0.0;
    }
    let mut dot = 0.0f64;
    let mut na = 0.0f64;
    let mut nb = 0.0f64;
    for (&x, &y) in a.iter().zip(b.iter()) {
        let xf = f64::from(x);
        let yf = f64::from(y);
        if !xf.is_finite() || !yf.is_finite() {
            return 0.0;
        }
        dot += xf * yf;
        na += xf * xf;
        nb += yf * yf;
    }
    let denom = (na * nb).sqrt();
    if !denom.is_finite() || denom <= 1e-9 {
        0.0
    } else {
        (dot / denom).clamp(-1.0, 1.0) as f32
    }
}

/// Online multi-cluster k-means update with Rocchio push/pull.
///
/// Spawns a new cluster when no existing cluster for `(scope, time_bucket, model_version)`
/// matches within [`NEW_CLUSTER_COSINE_THRESHOLD`] and fewer than
/// [`MAX_TASTE_CLUSTERS_PER_BUCKET`] clusters exist. Returns the updated or newly created cluster.
pub fn update_taste_cluster_for_event(
    existing: &mut Vec<TasteClusterRecord>,
    input: &ClusterUpdateInput<'_>,
) -> Option<TasteClusterRecord> {
    if input.embedding.is_empty()
        || !input.signal_weight.is_finite()
        || input.signal_weight.abs() <= 1e-5
    {
        return None;
    }
    let mut emb = input.embedding.to_vec();
    if emb.iter().any(|v| !v.is_finite()) {
        return None;
    }
    l2_normalize(&mut emb);
    let emb_norm_sq: f32 = emb.iter().map(|v| v * v).sum();
    if emb_norm_sq <= 1e-6 {
        return None;
    }

    let dim = emb.len();
    let matching_indices: Vec<usize> = existing
        .iter()
        .enumerate()
        .filter(|(_, c)| {
            c.scope == input.scope
                && c.time_bucket == input.time_bucket
                && c.model_version == input.model_version
                && c.pos_centroid.len() == dim
        })
        .map(|(idx, _)| idx)
        .collect();

    let best_match = matching_indices
        .iter()
        .map(|&idx| (idx, cosine_similarity(&existing[idx].pos_centroid, &emb)))
        .max_by(|a, b| a.1.total_cmp(&b.1));

    if input.signal_weight > 0.0 {
        let should_spawn = match best_match {
            None => true,
            Some((_, max_cos)) => {
                max_cos < NEW_CLUSTER_COSINE_THRESHOLD
                    && matching_indices.len() < MAX_TASTE_CLUSTERS_PER_BUCKET
            }
        };

        if should_spawn {
            let used_ids: std::collections::HashSet<u16> = existing
                .iter()
                .filter(|c| c.scope == input.scope && c.time_bucket == input.time_bucket)
                .map(|c| c.cluster_id)
                .collect();
            let cluster_id = (0..MAX_TASTE_CLUSTERS_PER_BUCKET as u16)
                .find(|id| !used_ids.contains(id))
                .unwrap_or(used_ids.len() as u16);

            let mut mood_profile: Vec<(String, f32)> = input
                .anchors
                .iter()
                .filter(|(label, score)| !label.trim().is_empty() && score.is_finite())
                .map(|(label, score)| (label.trim().to_string(), score.clamp(0.0, 1.0)))
                .collect();
            mood_profile.sort_by(|a, b| b.1.total_cmp(&a.1));
            mood_profile.truncate(12);

            let record = TasteClusterRecord {
                scope: input.scope.to_string(),
                time_bucket: input.time_bucket,
                cluster_id,
                model_version: input.model_version,
                pos_centroid: emb,
                neg_centroid: None,
                mood_profile,
                energy_mean: input.energy.unwrap_or(0.5).clamp(0.0, 1.0),
                bpm_mean: input.bpm.unwrap_or(115.0).clamp(40.0, 220.0),
                weight: input.signal_weight,
                sample_count: 1,
                updated_at_unix: input.now_unix,
            };
            existing.push(record.clone());
            return Some(record);
        }

        let (best_idx, _) = best_match?;
        let cluster = &mut existing[best_idx];
        let new_weight = (cluster.weight + input.signal_weight).max(input.signal_weight);
        let alpha = (input.signal_weight / new_weight).clamp(0.05, 0.45);
        for (dst, &val) in cluster.pos_centroid.iter_mut().zip(emb.iter()) {
            *dst = *dst * (1.0 - alpha) + val * alpha;
        }
        l2_normalize(&mut cluster.pos_centroid);
        if let Some(energy) = input.energy.filter(|v| v.is_finite()) {
            cluster.energy_mean =
                cluster.energy_mean * (1.0 - alpha) + energy.clamp(0.0, 1.0) * alpha;
        }
        if let Some(bpm) = input.bpm.filter(|v| v.is_finite() && *v > 40.0) {
            cluster.bpm_mean = cluster.bpm_mean * (1.0 - alpha) + bpm.clamp(40.0, 220.0) * alpha;
        }
        merge_mood_profile(&mut cluster.mood_profile, input.anchors, alpha);
        cluster.weight = new_weight;
        cluster.sample_count = cluster.sample_count.saturating_add(1);
        cluster.updated_at_unix = input.now_unix;
        return Some(cluster.clone());
    }

    // Negative feedback: update neg_centroid and apply bounded Rocchio repulsion to pos_centroid.
    let (best_idx, _) = best_match?;
    let mag = (-input.signal_weight).clamp(0.05, 2.0);
    let cluster = &mut existing[best_idx];
    let beta = (0.25 * mag).clamp(0.08, 0.45);
    match cluster.neg_centroid {
        Some(ref mut neg) if neg.len() == dim => {
            for (dst, &val) in neg.iter_mut().zip(emb.iter()) {
                *dst = *dst * (1.0 - beta) + val * beta;
            }
            l2_normalize(neg);
        }
        _ => {
            cluster.neg_centroid = Some(emb.clone());
        }
    }

    let repel = (0.08 * mag).clamp(0.02, 0.25);
    let mut pushed: Vec<f32> = cluster
        .pos_centroid
        .iter()
        .zip(emb.iter())
        .map(|(&p, &n)| p - n * repel)
        .collect();
    let pushed_norm_sq: f32 = pushed.iter().map(|v| v * v).sum();
    if pushed_norm_sq.is_finite() && pushed_norm_sq > 1e-8 {
        l2_normalize(&mut pushed);
        cluster.pos_centroid = pushed;
    }
    cluster.updated_at_unix = input.now_unix;
    Some(cluster.clone())
}

fn merge_mood_profile(profile: &mut Vec<(String, f32)>, anchors: &[(String, f32)], alpha: f32) {
    if anchors.is_empty() {
        return;
    }
    let mut map: std::collections::HashMap<String, f32> = profile
        .iter()
        .map(|(k, v)| (k.clone(), v * (1.0 - alpha)))
        .collect();
    for (label, score) in anchors {
        let clean = label.trim();
        if clean.is_empty() || !score.is_finite() {
            continue;
        }
        *map.entry(clean.to_string()).or_insert(0.0) += score.clamp(0.0, 1.0) * alpha;
    }
    let mut merged: Vec<(String, f32)> = map.into_iter().filter(|(_, v)| *v > 0.005).collect();
    merged.sort_by(|a, b| b.1.total_cmp(&a.1));
    merged.truncate(12);
    *profile = merged;
}

/// Updates contextual bandit weights from an observed reward in `[-1.0, 1.0]`, keeping weights
/// bounded in `[0.05, 0.65]` and normalized to sum to `1.0`.
pub fn update_bandit_reward(
    state: &mut BanditStateRecord,
    features: BanditFeatures,
    reward: f32,
    now_unix: i64,
) {
    if !reward.is_finite() {
        return;
    }
    let clamped_reward = reward.clamp(-1.0, 1.0);
    let baseline = if state.updates == 0 {
        0.0
    } else {
        state.reward_ema
    };
    let advantage = (clamped_reward - baseline).clamp(-1.0, 1.0);
    state.reward_ema = if state.updates == 0 {
        clamped_reward
    } else {
        0.85 * state.reward_ema + 0.15 * clamped_reward
    };

    let lr = 0.06 / (1.0 + state.updates as f32 * 0.02).sqrt();
    let update_dim = |w: f32, feat: f32| -> f32 {
        let f = if feat.is_finite() {
            feat.clamp(0.0, 1.0)
        } else {
            0.0
        };
        (w + lr * advantage * f).clamp(0.05, 0.65)
    };

    let mut wc = update_dim(state.w_collab, features.collab);
    let mut wa = update_dim(state.w_audio_cos, features.audio_cos);
    let mut wm = update_dim(state.w_mood_fit, features.mood_fit);
    let mut wn = update_dim(state.w_novelty, features.novelty);

    let sum = wc + wa + wm + wn;
    if sum > 1e-6 {
        wc /= sum;
        wa /= sum;
        wm /= sum;
        wn /= sum;
    } else {
        wc = 0.38;
        wa = 0.28;
        wm = 0.14;
        wn = 0.20;
    }
    state.w_collab = wc;
    state.w_audio_cos = wa;
    state.w_mood_fit = wm;
    state.w_novelty = wn;
    state.updates = state.updates.saturating_add(1);
    state.updated_at_unix = now_unix;
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn fp16_round_trip_preserves_normal_zero_and_sign_values() {
        let samples = vec![0.0f32, -0.0, 1.0, -1.0, 0.5, -0.25, 0.12345, 42.5, -12.75];
        let encoded = encode_embedding_fp16(&samples);
        assert_eq!(encoded.len(), samples.len() * 2);
        let decoded = decode_embedding_fp16(&encoded);
        assert_eq!(decoded.len(), samples.len());
        for (orig, dec) in samples.iter().zip(decoded.iter()) {
            let tol = (orig.abs() * 0.002).max(0.001);
            assert!(
                (orig - dec).abs() <= tol,
                "fp16 mismatch orig={orig} decoded={dec}"
            );
        }
        assert!(fp16_to_f32(f32_to_fp16(f32::INFINITY)).is_infinite());
        assert!(fp16_to_f32(f32_to_fp16(f32::NEG_INFINITY)).is_infinite());
        assert!(fp16_to_f32(f32_to_fp16(f32::NAN)).is_nan());
        // Subnormal round-trip stays small and finite.
        let sub = 1.0e-5f32;
        let sub_dec = fp16_to_f32(f32_to_fp16(sub));
        assert!(sub_dec.is_finite() && (sub - sub_dec).abs() < 1.0e-6);
        // Trailing odd byte ignored safely.
        assert_eq!(decode_embedding_fp16(&[0x00, 0x3c, 0xff]), vec![1.0]);
    }

    #[test]
    fn cluster_splitting_respects_threshold_and_max_cap() {
        let mut clusters = Vec::new();
        for axis in 0..8 {
            let mut emb = vec![0.0f32; 8];
            emb[axis] = 1.0;
            let res = update_taste_cluster_for_event(
                &mut clusters,
                &ClusterUpdateInput {
                    scope: "global",
                    time_bucket: TIME_BUCKET_ALL,
                    model_version: 101,
                    embedding: &emb,
                    anchors: &[("electronic".to_string(), 0.8)],
                    energy: Some(0.8),
                    bpm: Some(128.0),
                    signal_weight: 1.0,
                    now_unix: 1_750_000_000 + axis as i64,
                },
            );
            assert!(res.is_some());
        }
        assert_eq!(clusters.len(), MAX_TASTE_CLUSTERS_PER_BUCKET);
        let ids: std::collections::HashSet<u16> = clusters.iter().map(|c| c.cluster_id).collect();
        assert_eq!(ids.len(), MAX_TASTE_CLUSTERS_PER_BUCKET);
    }

    #[test]
    fn rocchio_push_pull_updates_positive_and_negative_centroids() {
        let mut clusters = Vec::new();
        let pos_a = vec![1.0f32, 0.0, 0.0, 0.0];
        let pos_b = vec![0.9f32, 0.4358899, 0.0, 0.0];
        let neg = vec![0.0f32, 1.0, 0.0, 0.0];

        update_taste_cluster_for_event(
            &mut clusters,
            &ClusterUpdateInput {
                scope: "global",
                time_bucket: 2,
                model_version: 101,
                embedding: &pos_a,
                anchors: &[("ambient".to_string(), 0.9)],
                energy: Some(0.25),
                bpm: Some(85.0),
                signal_weight: 1.0,
                now_unix: 100,
            },
        );
        assert_eq!(clusters.len(), 1);
        assert!(clusters[0].neg_centroid.is_none());

        // Positive pull moves centroid toward pos_b (increases dim 1).
        update_taste_cluster_for_event(
            &mut clusters,
            &ClusterUpdateInput {
                scope: "global",
                time_bucket: 2,
                model_version: 101,
                embedding: &pos_b,
                anchors: &[("chill".to_string(), 0.8)],
                energy: Some(0.35),
                bpm: Some(92.0),
                signal_weight: 1.0,
                now_unix: 110,
            },
        );
        let dim1_after_pull = clusters[0].pos_centroid[1];
        assert!(dim1_after_pull > 0.05);

        // Negative push creates neg_centroid and repels pos_centroid away from neg (decreases dim 1).
        update_taste_cluster_for_event(
            &mut clusters,
            &ClusterUpdateInput {
                scope: "global",
                time_bucket: 2,
                model_version: 101,
                embedding: &neg,
                anchors: &[],
                energy: None,
                bpm: None,
                signal_weight: -1.0,
                now_unix: 120,
            },
        );
        assert!(clusters[0].neg_centroid.is_some());
        assert!(clusters[0].pos_centroid[1] < dim1_after_pull);
        assert!((clusters[0].neg_centroid.as_ref().unwrap()[1] - 1.0).abs() < 1e-4);
    }

    #[test]
    fn bandit_reward_updates_normalize_weights_and_track_ema() {
        let mut state = BanditStateRecord::default_for_bucket("discovery:2", 1_750_000_000);
        let initial_collab = state.w_collab;
        let initial_novelty = state.w_novelty;

        for step in 0..10 {
            update_bandit_reward(
                &mut state,
                BanditFeatures {
                    collab: 1.0,
                    audio_cos: 0.2,
                    mood_fit: 0.1,
                    novelty: 0.0,
                },
                0.9,
                1_750_000_000 + step,
            );
        }

        let sum = state.w_collab + state.w_audio_cos + state.w_mood_fit + state.w_novelty;
        assert!((sum - 1.0).abs() < 1e-4);
        assert!(state.w_collab > initial_collab);
        assert!(state.w_novelty <= initial_novelty + 0.01);
        assert!(state.reward_ema > 0.5);
        assert_eq!(state.updates, 10);
    }
}
