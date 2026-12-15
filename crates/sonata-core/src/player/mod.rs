//! Playback state for Sonata: queue, history, shuffle, and repeat, independent of any audio backend.
//!
//! 1. **Submodules**: `coordinator` (command-to-transition logic), `crossfade` (overlap policy and
//!    equal-power gain curves), `precache` (next-track prefetch state), and `tasks` (background
//!    playback task tracking).
//! 2. **Repeat Mode**: `RepeatMode` cycles off/all/one and provides display labels.
//! 3. **PlaybackState**: queue, current index, volume, and the active and upgraded Hi-Fi streams.
//! 4. **Navigation**: `commit_play`, `next_index`, `prev_index`, and `peek_next_index` (with a cached
//!    shuffle choice) plus `pop_prev_index` for history-based Previous.
//! 5. **Stream Swapping**: base and upgraded streams are tracked so a Hi-Fi upgrade can be applied or reverted.

pub mod coordinator;
pub mod crossfade;
pub mod precache;
pub mod tasks;

use crate::providers::hifi::ResolvedStream;
use crate::providers::Track;
pub use crossfade::{
    clamp_crossfade_secs, compute_equal_power_volumes, equal_power_fade_in, equal_power_fade_out,
    evaluate_crossfade_policy, is_consecutive_same_album, CrossfadeBypassReason, CrossfadeDecision,
    MAX_CROSSFADE_SECS, MIN_CROSSFADE_TRACK_SECS, MIN_OVERLAP_SECS,
};
pub use precache::{NextTrackPrecache, NextTrackPrecacheState, PrecacheKey};
use serde::{Deserialize, Serialize};
pub use tasks::{PlaybackTask, PlaybackTaskSet};

/// Monotonically increasing request generation isolating stale async playback work.
///
/// Increment on every new play request, including replaying the same track ID.
///
/// # Examples
///
/// ```
/// use sonata_core::player::PlaybackGeneration;
///
/// let mut gen = PlaybackGeneration::default();
/// let first = gen.advance();
/// let second = gen.advance();
/// assert!(second > first);
/// ```
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash, Default)]
pub struct PlaybackGeneration(pub u64);

impl PlaybackGeneration {
    pub const fn new(value: u64) -> Self {
        Self(value)
    }

    pub const fn value(self) -> u64 {
        self.0
    }

    /// Advances the counter by one and returns the newly allocated generation.
    pub fn advance(&mut self) -> Self {
        self.0 = self.0.wrapping_add(1);
        *self
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "snake_case")]
pub enum RepeatMode {
    #[default]
    Off,
    All,
    One,
}

/// Measured end-to-end bit-perfect verification state across OS audio backends.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "snake_case")]
pub enum BitPerfectState {
    /// Exclusive hardware output with bit-transparent DSP and native sample rate / bit depth.
    Active,
    /// Shared OS mixer where output sample rate currently matches the source stream without DSP.
    RateMatchedShared,
    /// Output sample rate or bit depth differs from the decoded source stream.
    Resampled,
    /// Active DSP stage (EQ, normalization, skip-silence, crossfade, or non-1.0x speed) alters PCM.
    BypassedByDsp,
    /// Exclusive mode is requested, but the active device or OS audio backend does not support it.
    UnsupportedByDeviceOrOs,
    /// Exclusive bit-perfect mode is disabled and no live rate match is active.
    #[default]
    Disabled,
}

/// Coarse hardware category of a selectable audio output endpoint.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "snake_case")]
pub enum AudioDeviceKind {
    UsbDac,
    DigitalOut,
    Wired,
    Bluetooth,
    Speaker,
    #[default]
    SystemDefault,
}

/// Underlying audio output backend reported by the platform audio layer.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "snake_case")]
pub enum AudioBackendKind {
    AlsaDirect,
    PipeWire,
    PulseAudio,
    Wasapi,
    CoreAudio,
    CoreAudioExclusive,
    #[default]
    Auto,
}

impl RepeatMode {
    pub fn next(self) -> Self {
        match self {
            Self::Off => Self::All,
            Self::All => Self::One,
            Self::One => Self::Off,
        }
    }

    pub fn label(self) -> &'static str {
        match self {
            Self::Off => "Off",
            Self::All => "All",
            Self::One => "One",
        }
    }
}

#[derive(Debug, Clone)]
pub struct PlaybackState {
    pub queue: Vec<Track>,
    pub current_index: Option<usize>,
    pub upcoming_index: Option<usize>,
    pub history: Vec<usize>,
    pub paused: bool,
    pub position_secs: f64,
    pub duration_secs: f64,
    pub volume: u8,
    pub shuffle: bool,
    pub repeat: RepeatMode,
    pub stream_badge: String,
    pub loading_track: bool,
    pub active_stream: Option<ResolvedStream>,
    pub base_stream: Option<ResolvedStream>,
}

impl PlaybackState {
    pub fn new(volume: u8) -> Self {
        Self {
            queue: Vec::new(),
            current_index: None,
            upcoming_index: None,
            history: Vec::new(),
            paused: true,
            position_secs: 0.0,
            duration_secs: 0.0,
            volume,
            shuffle: false,
            repeat: RepeatMode::Off,
            stream_badge: String::new(),
            loading_track: false,
            active_stream: None,
            base_stream: None,
        }
    }

    pub fn current_track(&self) -> Option<&Track> {
        self.current_index.and_then(|idx| self.queue.get(idx))
    }

    pub fn clear_upcoming(&mut self) {
        self.upcoming_index = None;
    }

    /// Remaps `current_index` and `history` after inserting a track at `insert_at`, and clears `upcoming_index`.
    pub fn on_insert(&mut self, insert_at: usize) {
        if let Some(cur) = self.current_index {
            if insert_at <= cur {
                self.current_index = Some(cur + 1);
            }
        }
        for idx in &mut self.history {
            if *idx >= insert_at {
                *idx += 1;
            }
        }
        self.clear_upcoming();
    }

    /// Remaps `current_index` and `history` after removing `removed_idx`, and clears `upcoming_index`.
    pub fn on_remove(&mut self, removed_idx: usize) {
        if let Some(cur) = self.current_index {
            if removed_idx < cur {
                self.current_index = Some(cur - 1);
            } else if removed_idx == cur {
                self.current_index = None;
            }
        }
        self.history.retain_mut(|idx| {
            if *idx == removed_idx {
                false
            } else {
                if *idx > removed_idx {
                    *idx -= 1;
                }
                true
            }
        });
        self.clear_upcoming();
    }

    /// Remaps `current_index` and `history` after moving an item from `from` to `to`, and clears `upcoming_index`.
    pub fn on_move(&mut self, from: usize, to: usize) {
        let remap = |idx: usize| -> usize {
            if idx == from {
                to
            } else if from < idx && idx <= to {
                idx - 1
            } else if to <= idx && idx < from {
                idx + 1
            } else {
                idx
            }
        };
        self.current_index = self.current_index.map(remap);
        for idx in &mut self.history {
            *idx = remap(*idx);
        }
        self.clear_upcoming();
    }

    /// Shuffles upcoming tracks (keeping the current track at index `0`) and clears stale `history`/`upcoming_index`.
    pub fn shuffle_queue(&mut self) -> bool {
        if self.queue.len() <= 2 {
            return false;
        }
        let cur_track = self.current_index.map(|i| self.queue.remove(i));
        for i in (1..self.queue.len()).rev() {
            let j = (random_u64() as usize) % (i + 1);
            self.queue.swap(i, j);
        }
        if let Some(t) = cur_track {
            self.queue.insert(0, t);
            self.current_index = Some(0);
        }
        self.history.clear();
        self.clear_upcoming();
        true
    }

    pub fn commit_play(&mut self, index: usize, push_history: bool) {
        self.active_stream = None;
        self.base_stream = None;
        if push_history {
            if let Some(prev) = self.current_index {
                if prev != index && prev < self.queue.len() {
                    self.history.push(prev);
                    if self.history.len() > 100 {
                        let excess = self.history.len() - 100;
                        self.history.drain(..excess);
                    }
                }
            }
        }
        self.current_index = Some(index);
        self.upcoming_index = None;
    }

    pub fn set_active_stream(&mut self, stream: ResolvedStream) {
        self.active_stream = Some(stream);
        self.base_stream = None;
    }

    pub fn set_upgraded_stream(&mut self, stream: ResolvedStream) -> bool {
        let Some(active) = self.active_stream.take() else {
            return false;
        };
        if active.url == stream.url && active.badge == stream.badge {
            self.active_stream = Some(active);
            return false;
        }
        self.base_stream = Some(active);
        self.active_stream = Some(stream);
        true
    }

    pub fn restore_base_stream(&mut self) -> Option<ResolvedStream> {
        let base = self.base_stream.take()?;
        self.active_stream = Some(base.clone());
        Some(base)
    }

    pub fn peek_next_index(&mut self) -> Option<usize> {
        let cur = self.current_index?;
        if self.queue.is_empty() {
            self.upcoming_index = None;
            return None;
        }
        if self.repeat == RepeatMode::One {
            self.upcoming_index = Some(cur);
            return Some(cur);
        }
        if self.shuffle && self.queue.len() > 1 {
            if let Some(cached) = self.upcoming_index {
                if cached < self.queue.len() && cached != cur {
                    return Some(cached);
                }
            }
            let next = self.next_index()?;
            self.upcoming_index = Some(next);
            return Some(next);
        }
        self.upcoming_index = None;
        self.next_index()
    }

    pub fn pop_prev_index(&mut self) -> Option<usize> {
        while let Some(idx) = self.history.pop() {
            if idx < self.queue.len() && Some(idx) != self.current_index {
                return Some(idx);
            }
        }
        self.prev_index()
    }

    fn pick_shuffled_other_index(&self, cur: usize) -> usize {
        // Cycle-aware, artist-spread shuffle: prefer tracks not played in the current cycle
        // and avoid repeating the current track's artist back-to-back when another artist exists.
        let cur_artist = self
            .queue
            .get(cur)
            .map(|t| t.artist.trim().to_ascii_lowercase())
            .unwrap_or_default();
        let cycle_window = self.queue.len().saturating_sub(1);
        let recent_start = self.history.len().saturating_sub(cycle_window);
        let recent = &self.history[recent_start..];

        let unplayed: Vec<usize> = (0..self.queue.len())
            .filter(|&i| i != cur && !recent.contains(&i))
            .collect();
        let pool: Vec<usize> = if unplayed.is_empty() {
            (0..self.queue.len()).filter(|&i| i != cur).collect()
        } else {
            unplayed
        };
        let distinct_artist: Vec<usize> = if cur_artist.is_empty() {
            Vec::new()
        } else {
            pool.iter()
                .copied()
                .filter(|&i| self.queue[i].artist.trim().to_ascii_lowercase() != cur_artist)
                .collect()
        };
        let candidates = if distinct_artist.is_empty() {
            &pool
        } else {
            &distinct_artist
        };
        candidates[(random_u64() as usize) % candidates.len()]
    }

    pub fn manual_next_index(&mut self) -> Option<usize> {
        let cur = self.current_index?;
        if self.queue.is_empty() {
            self.upcoming_index = None;
            return None;
        }
        if self.repeat == RepeatMode::One {
            self.upcoming_index = None;
        }
        if self.shuffle && self.queue.len() > 1 {
            if let Some(cached) = self.upcoming_index {
                if cached < self.queue.len() && cached != cur {
                    return Some(cached);
                }
            }
            return Some(self.pick_shuffled_other_index(cur));
        }
        if cur + 1 < self.queue.len() {
            Some(cur + 1)
        } else if self.repeat == RepeatMode::All {
            Some(0)
        } else {
            None
        }
    }

    pub fn next_index(&self) -> Option<usize> {
        let cur = self.current_index?;
        if self.queue.is_empty() {
            return None;
        }
        if self.repeat == RepeatMode::One {
            return Some(cur);
        }
        if self.shuffle && self.queue.len() > 1 {
            return Some(self.pick_shuffled_other_index(cur));
        }
        if cur + 1 < self.queue.len() {
            Some(cur + 1)
        } else if self.repeat == RepeatMode::All {
            Some(0)
        } else {
            None
        }
    }

    pub fn prev_index(&self) -> Option<usize> {
        let cur = self.current_index?;
        if self.queue.is_empty() {
            return None;
        }
        if cur > 0 {
            Some(cur - 1)
        } else if self.repeat == RepeatMode::All {
            Some(self.queue.len() - 1)
        } else {
            Some(0)
        }
    }
}

fn random_u64() -> u64 {
    let mut rand_bytes = [0u8; 8];
    if getrandom::fill(&mut rand_bytes).is_ok() {
        u64::from_le_bytes(rand_bytes)
    } else {
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_nanos() as u64)
            .unwrap_or(17)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::providers::ProviderSource;

    fn dummy_track(id: &str) -> Track {
        Track {
            id: id.into(),
            title: id.into(),
            artist: "Artist".into(),
            album: String::new(),
            duration_secs: Some(180),
            thumbnail_url: None,
            source: ProviderSource::YouTubeMusic,
            audio_badge: None,
            set_video_id: None,
            liked: false,
            album_id: None,
            is_explicit: false,
        }
    }

    #[test]
    fn peek_next_and_history_stay_consistent_in_shuffle() {
        let mut st = PlaybackState::new(80);
        st.queue = vec![
            dummy_track("t0"),
            dummy_track("t1"),
            dummy_track("t2"),
            dummy_track("t3"),
        ];
        st.shuffle = true;
        st.commit_play(0, false);

        let peek1 = st.peek_next_index().expect("shuffled next");
        let peek2 = st.peek_next_index().expect("cached shuffled next");
        assert_eq!(peek1, peek2);
        assert_ne!(peek1, 0);

        st.commit_play(peek1, true);
        assert_eq!(st.current_index, Some(peek1));
        assert_eq!(st.pop_prev_index(), Some(0));

        let mut seen = std::collections::HashSet::new();
        for _ in 0..48 {
            st.clear_upcoming();
            let candidate = st.next_index().expect("shuffle next");
            assert_ne!(candidate, peek1);
            seen.insert(candidate);
        }
        assert!(seen.len() >= 2);
    }

    #[test]
    fn repeat_all_loops_playlist_and_repeat_one_only_repeats_on_auto_peek() {
        let mut st = PlaybackState::new(80);
        st.queue = vec![dummy_track("t0"), dummy_track("t1"), dummy_track("t2")];
        st.repeat = RepeatMode::All;
        st.commit_play(0, false);

        assert_eq!(st.peek_next_index(), Some(1));
        assert_eq!(st.prev_index(), Some(2));
        st.commit_play(2, true);
        assert_eq!(st.peek_next_index(), Some(0));
        assert_eq!(st.manual_next_index(), Some(0));

        st.repeat = RepeatMode::One;
        st.commit_play(0, false);
        assert_eq!(st.peek_next_index(), Some(0));
        assert_eq!(st.manual_next_index(), Some(1));

        st.commit_play(2, false);
        assert_eq!(st.manual_next_index(), None);
    }

    #[test]
    fn queue_mutations_remap_or_invalidate_history_and_upcoming() {
        let mut st = PlaybackState::new(80);
        st.queue = vec![
            dummy_track("t0"),
            dummy_track("t1"),
            dummy_track("t2"),
            dummy_track("t3"),
        ];
        st.current_index = Some(2);
        st.history = vec![0, 1];
        st.upcoming_index = Some(3);

        // Insert after current (PlayTrackNext at 3): history [0, 1] unchanged, upcoming cleared.
        st.queue.insert(3, dummy_track("tx"));
        st.on_insert(3);
        assert_eq!(st.current_index, Some(2));
        assert_eq!(st.history, vec![0, 1]);
        assert_eq!(st.upcoming_index, None);

        // Insert before history index 1 (at 1): history becomes [0, 2], current shifts 2 -> 3.
        st.queue.insert(1, dummy_track("ty"));
        st.on_insert(1);
        assert_eq!(st.current_index, Some(3));
        assert_eq!(st.history, vec![0, 2]);

        // Move item from 0 to 4: current 3 -> 2, history [0, 2] -> [4, 1].
        let moved = st.queue.remove(0);
        st.queue.insert(4, moved);
        st.on_move(0, 4);
        assert_eq!(st.current_index, Some(2));
        assert_eq!(st.history, vec![4, 1]);
        assert_eq!(st.upcoming_index, None);

        // Remove item at 1 (in history): dropped, history index 4 -> 3, current 2 -> 1.
        st.queue.remove(1);
        st.on_remove(1);
        assert_eq!(st.current_index, Some(1));
        assert_eq!(st.history, vec![3]);
        assert_eq!(st.upcoming_index, None);

        // Shuffle clears history & upcoming and keeps current track at 0.
        st.upcoming_index = Some(2);
        let cur_id = st.current_track().unwrap().id.clone();
        assert!(st.shuffle_queue());
        assert_eq!(st.current_index, Some(0));
        assert_eq!(st.current_track().unwrap().id, cur_id);
        assert!(st.history.is_empty());
        assert_eq!(st.upcoming_index, None);
    }
}
