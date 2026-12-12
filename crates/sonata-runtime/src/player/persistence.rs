//! Atomic persistence for the Linux playback queue and resume position.
//!
//! 1. **Snapshot Model**: [`PersistedPlaybackSession`] captures queue tracks, active index, back
//!    history, playlist identifier, audio quality badge, and sanitized resume position without
//!    persisting resolved stream URLs or credentials.
//! 2. **Bounded Storage**: [`PersistedPlaybackSession::from_playback`] windows queues exceeding 500
//!    tracks around `current_index`, remaps valid history indices, and discards near-end resume
//!    positions; [`save_playback_session`] writes with `0o600` private permissions atomically.

use serde::{Deserialize, Serialize};
use sonata_core::auth::write_private_file_atomic;
use sonata_core::playlists::is_personal_track_id;
use sonata_core::providers::Track;
use std::path::Path;

pub const PLAYBACK_SESSION_SCHEMA_VERSION: u32 = 1;
pub const MAX_PERSISTED_QUEUE_TRACKS: usize = 500;
pub const MAX_PERSISTED_HISTORY_INDICES: usize = 100;
const NEAR_END_GUARD_SECS: f64 = 3.0;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PersistedPlaybackSession {
    pub version: u32,
    pub queue: Vec<Track>,
    pub current_index: Option<usize>,
    #[serde(default)]
    pub history: Vec<usize>,
    #[serde(default)]
    pub position_secs: f64,
    #[serde(default)]
    pub active_queue_playlist_id: Option<String>,
    #[serde(default)]
    pub stream_badge: String,
}

impl PersistedPlaybackSession {
    /// Builds a bounded, credential-free snapshot from live queue state.
    pub fn from_playback(
        queue: &[Track],
        current_index: Option<usize>,
        history: &[usize],
        position_secs: f64,
        active_queue_playlist_id: Option<String>,
        stream_badge: String,
    ) -> Option<Self> {
        if queue.is_empty() {
            return None;
        }
        let anchor = current_index.map(|i| i.min(queue.len() - 1)).unwrap_or(0);
        let (start, end) = if queue.len() <= MAX_PERSISTED_QUEUE_TRACKS {
            (0, queue.len())
        } else {
            let half = MAX_PERSISTED_QUEUE_TRACKS / 2;
            let mut s = anchor.saturating_sub(half);
            let mut e = s + MAX_PERSISTED_QUEUE_TRACKS;
            if e > queue.len() {
                e = queue.len();
                s = e.saturating_sub(MAX_PERSISTED_QUEUE_TRACKS);
            }
            (s, e)
        };

        let windowed_queue = queue[start..end].to_vec();
        let windowed_index = current_index.map(|i| i.min(queue.len() - 1) - start);
        let mut remapped_history: Vec<usize> = history
            .iter()
            .copied()
            .filter(|&idx| idx >= start && idx < end)
            .map(|idx| idx - start)
            .collect();
        if remapped_history.len() > MAX_PERSISTED_HISTORY_INDICES {
            let excess = remapped_history.len() - MAX_PERSISTED_HISTORY_INDICES;
            remapped_history.drain(..excess);
        }

        let active_duration = windowed_index.and_then(|i| windowed_queue.get(i)?.duration_secs);
        let sanitized_position = sanitize_resume_position_secs(position_secs, active_duration);
        let playlist_id = active_queue_playlist_id.filter(|id| !id.trim().is_empty());

        Some(Self {
            version: PLAYBACK_SESSION_SCHEMA_VERSION,
            queue: windowed_queue,
            current_index: windowed_index,
            history: remapped_history,
            position_secs: sanitized_position,
            active_queue_playlist_id: playlist_id,
            stream_badge,
        })
    }

    /// Filters tracks to personal-only sources when strict personal mode is active.
    pub fn retain_personal_only(&mut self) -> bool {
        let orig_active_id = self
            .current_index
            .and_then(|i| self.queue.get(i))
            .map(|t| t.id.clone());
        let mut index_map = vec![None; self.queue.len()];
        let mut filtered = Vec::with_capacity(self.queue.len());
        for (old_idx, track) in self.queue.drain(..).enumerate() {
            if is_personal_track_id(&track.id) {
                index_map[old_idx] = Some(filtered.len());
                filtered.push(track);
            }
        }
        self.queue = filtered;
        if self.queue.is_empty() {
            self.current_index = None;
            self.history.clear();
            self.position_secs = 0.0;
            self.stream_badge.clear();
            return false;
        }
        let mapped_index = self
            .current_index
            .and_then(|old| index_map.get(old).copied().flatten());
        let active_survived = mapped_index
            .and_then(|new_idx| self.queue.get(new_idx))
            .is_some_and(|t| orig_active_id.as_deref() == Some(t.id.as_str()));
        self.current_index = mapped_index.or(Some(0));
        self.history = self
            .history
            .drain(..)
            .filter_map(|old| index_map.get(old).copied().flatten())
            .collect();
        if !active_survived {
            self.position_secs = 0.0;
            self.stream_badge.clear();
        } else {
            let dur = self
                .current_index
                .and_then(|i| self.queue.get(i)?.duration_secs);
            self.position_secs = sanitize_resume_position_secs(self.position_secs, dur);
        }
        true
    }
}

/// Normalizes a persisted playback position and resets near-end offsets to `0.0`.
pub fn sanitize_resume_position_secs(position_secs: f64, duration_secs: Option<u64>) -> f64 {
    if !position_secs.is_finite() || position_secs <= 0.0 {
        return 0.0;
    }
    match duration_secs {
        Some(dur) if dur > 0 => {
            let dur_f = dur as f64;
            if dur_f > NEAR_END_GUARD_SECS && position_secs >= dur_f - NEAR_END_GUARD_SECS {
                0.0
            } else {
                position_secs.min(dur_f)
            }
        }
        _ => position_secs,
    }
}

/// Reads and validates a persisted playback session JSON file, returning `None` on missing/corrupt input.
pub fn load_playback_session(path: &Path) -> Option<PersistedPlaybackSession> {
    let raw = std::fs::read_to_string(path).ok()?;
    let mut session: PersistedPlaybackSession = serde_json::from_str(&raw).ok()?;
    if session.version != PLAYBACK_SESSION_SCHEMA_VERSION || session.queue.is_empty() {
        return None;
    }
    session.current_index = session
        .current_index
        .map(|i| i.min(session.queue.len() - 1))
        .or(Some(0));
    let len = session.queue.len();
    session.history.retain(|&idx| idx < len);
    if session.history.len() > MAX_PERSISTED_HISTORY_INDICES {
        let excess = session.history.len() - MAX_PERSISTED_HISTORY_INDICES;
        session.history.drain(..excess);
    }
    let dur = session
        .current_index
        .and_then(|i| session.queue.get(i)?.duration_secs);
    session.position_secs = sanitize_resume_position_secs(session.position_secs, dur);
    session.active_queue_playlist_id = session
        .active_queue_playlist_id
        .filter(|id| !id.trim().is_empty());
    Some(session)
}

/// Atomically persists the session snapshot with `0o600` permissions, or removes the file when empty.
pub fn save_playback_session(
    path: &Path,
    session: Option<&PersistedPlaybackSession>,
) -> std::io::Result<()> {
    let Some(session) = session.filter(|s| !s.queue.is_empty()) else {
        return remove_playback_session(path);
    };
    let bytes = serde_json::to_vec(session)
        .map_err(|err| std::io::Error::new(std::io::ErrorKind::InvalidData, err))?;
    write_private_file_atomic(path, &bytes)
}

/// Removes any persisted playback session file, ignoring `NotFound`.
pub fn remove_playback_session(path: &Path) -> std::io::Result<()> {
    match std::fs::remove_file(path) {
        Ok(()) => Ok(()),
        Err(err) if err.kind() == std::io::ErrorKind::NotFound => Ok(()),
        Err(err) => Err(err),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::downloads::test_support::TempTestDir;
    use sonata_core::providers::ProviderSource;

    fn sample_track(id: &str, duration_secs: Option<u64>) -> Track {
        Track {
            id: id.to_string(),
            title: format!("Title {id}"),
            artist: format!("Artist {id}"),
            album: String::new(),
            duration_secs,
            thumbnail_url: Some(format!("https://img.example/{id}.jpg")),
            source: ProviderSource::YouTubeMusic,
            audio_badge: None,
            set_video_id: None,
            liked: false,
            album_id: None,
            is_explicit: false,
        }
    }

    #[test]
    fn round_trip_persists_queue_history_and_sanitizes_position() {
        let dir = TempTestDir::new("playback-session-roundtrip");
        let path = dir.path().join("playback_session.json");
        let tracks = vec![
            sample_track("t1", Some(180)),
            sample_track("t2", Some(240)),
            sample_track("t3", Some(200)),
        ];
        let session = PersistedPlaybackSession::from_playback(
            &tracks,
            Some(1),
            &[0, 2],
            92.5,
            Some("PL_123".to_string()),
            "FLAC 24/96".to_string(),
        )
        .expect("non-empty queue should produce session");

        save_playback_session(&path, Some(&session)).expect("save should succeed");
        let loaded = load_playback_session(&path).expect("load should succeed");

        assert_eq!(loaded.version, session.version);
        assert_eq!(
            loaded
                .queue
                .iter()
                .map(|t| t.id.as_str())
                .collect::<Vec<_>>(),
            vec!["t1", "t2", "t3"]
        );
        assert_eq!(
            loaded
                .queue
                .iter()
                .map(|t| t.title.as_str())
                .collect::<Vec<_>>(),
            vec!["Title t1", "Title t2", "Title t3"]
        );
        assert_eq!(loaded.current_index, Some(1));
        assert_eq!(loaded.history, vec![0, 2]);
        assert!((loaded.position_secs - 92.5).abs() < 1e-6);
        assert_eq!(loaded.active_queue_playlist_id.as_deref(), Some("PL_123"));
        assert_eq!(loaded.stream_badge, "FLAC 24/96");

        save_playback_session(&path, None).expect("clear should succeed");
        assert!(load_playback_session(&path).is_none());
    }

    #[test]
    fn windows_large_queues_around_current_index_and_remaps_history() {
        let tracks: Vec<Track> = (0..700)
            .map(|i| sample_track(&format!("t{i}"), Some(200)))
            .collect();
        let history = vec![5, 398, 399, 699];
        let session = PersistedPlaybackSession::from_playback(
            &tracks,
            Some(400),
            &history,
            45.0,
            None,
            String::new(),
        )
        .expect("windowed session");

        assert_eq!(session.queue.len(), MAX_PERSISTED_QUEUE_TRACKS);
        let cur = session.current_index.expect("active index");
        assert_eq!(session.queue[cur].id, "t400");
        assert!(session.history.iter().all(|&i| i < session.queue.len()));
        assert_eq!(
            session
                .history
                .iter()
                .map(|&i| session.queue[i].id.as_str())
                .collect::<Vec<_>>(),
            vec!["t398", "t399"]
        );
    }

    #[test]
    fn resets_near_end_and_non_finite_positions() {
        assert_eq!(sanitize_resume_position_secs(177.5, Some(180)), 0.0);
        assert_eq!(sanitize_resume_position_secs(180.0, Some(180)), 0.0);
        assert_eq!(sanitize_resume_position_secs(f64::NAN, Some(180)), 0.0);
        assert_eq!(sanitize_resume_position_secs(-5.0, Some(180)), 0.0);
        assert_eq!(sanitize_resume_position_secs(120.0, Some(180)), 120.0);
    }

    #[test]
    fn retain_personal_only_drops_non_personal_tracks_and_remaps_index() {
        let tracks = vec![
            sample_track("ytm_1", Some(180)),
            sample_track("local:song.flac", Some(220)),
            sample_track("smb:nas:track.flac", Some(240)),
        ];
        let mut session = PersistedPlaybackSession::from_playback(
            &tracks,
            Some(2),
            &[0, 1],
            55.0,
            None,
            "FLAC".to_string(),
        )
        .unwrap();
        assert!(session.retain_personal_only());
        assert_eq!(session.queue.len(), 2);
        assert_eq!(session.current_index, Some(1));
        assert_eq!(session.history, vec![0]);
        assert!((session.position_secs - 55.0).abs() < 1e-6);
    }

    #[test]
    fn ignores_corrupt_or_wrong_version_json() {
        let dir = TempTestDir::new("playback-session-corrupt");
        let path = dir.path().join("playback_session.json");
        std::fs::write(&path, b"{not json").unwrap();
        assert!(load_playback_session(&path).is_none());

        std::fs::write(&path, br#"{"version":99,"queue":[]}"#).unwrap();
        assert!(load_playback_session(&path).is_none());
    }
}
