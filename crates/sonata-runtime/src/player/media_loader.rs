//! Stateful client-local track media loader for lyrics, offsets, artwork, motion covers, and autoplay seeds.
//!
//! 1. **Per-Generation Task Lifecycle (`TrackMediaLoader`)**: owns `PlaybackTaskSet`, cover enrichment
//!    deduplication, deferred foreground media tracking, and 10-minute negative motion-cover caching.
//! 2. **Lyrics & Serialized Offsets**: fetches multi-provider lyrics with strict YTM isolation, orders
//!    and validates candidates, runs translation/romanization transforms, and serializes `CacheDb` offset writes.
//! 3. **Cover Art & Autoplay Helpers**: parses local `file://`/disk cover URLs, runs cover enrichment,
//!    schedules path-only or frame-decoded motion covers, and selects provider-isolated endless autoplay seeds.

use crate::catalog::CatalogSession;
use crate::i18n::{strings, AppLanguage};
use crate::media;
use crate::media::motion::{self, MotionCover};
use crate::player::helpers::{lyrics_provider_result_to_state, order_lyrics_provider_results};
use image::DynamicImage;
use reqwest::Client;
use sonata_core::cache::{clamp_lyric_offset_ms, lyric_offset_storage_key, CacheDb};
use sonata_core::extensions::ExtensionManager;
use sonata_core::lyrics::{
    has_advancing_timestamps, lrclib, romanize_lyrics_state, synced_lyrics_match_duration,
    translate_lyrics_state, LyricsProviderResult, LyricsState, LyricsSyncKind,
};
use sonata_core::paths::CorePaths;
use sonata_core::player::PlaybackTaskSet;
use sonata_core::playlists::is_personal_track_id;
use sonata_core::providers::{CatalogProvider, Track};
use std::collections::HashMap;
use std::future::Future;
use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};

/// Negative cache TTL preventing repeated remote lookups for tracks without motion covers.
pub const NEGATIVE_MOTION_CACHE_TTL: Duration = Duration::from_secs(10 * 60);
/// Maximum cached negative motion-cover entries retained in memory.
pub const MAX_NEGATIVE_MOTION_CACHE: usize = 256;

/// Action applied to a track's per-mode lyrics sync offset.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum LyricsOffsetAction {
    Set(i32),
    Step { current_ms: i32, delta_ms: i32 },
}

/// Result of updating and persisting a track's lyrics sync offset.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct LyricsOffsetUpdate {
    pub offset_ms: i32,
    pub status_line: String,
}

/// Canonical ordered and validated lyrics state resolved from multi-provider results.
#[derive(Debug, Clone)]
pub struct ResolvedLyrics {
    pub active_provider_id: Option<String>,
    pub lyrics: LyricsState,
    pub providers: Vec<LyricsProviderResult>,
}

/// Decoded cover enhancement payload emitted for both Desktop and TUI consumers.
#[derive(Debug, Clone)]
pub struct EnhancedCoverPayload {
    pub play_seq: u64,
    pub track_id: String,
    pub url: String,
    pub image: DynamicImage,
    pub png_bytes: Vec<u8>,
    pub art_path: Option<PathBuf>,
    pub ambient_rgb: (u8, u8, u8),
}

/// Owns per-generation media tasks, lyrics offset cache/write serialization, and motion-cover state.
pub struct TrackMediaLoader {
    tasks: PlaybackTaskSet,
    cover_started_play_seq: Option<u64>,
    motion_cover_attempted_play_seq: Option<u64>,
    missing_motion_covers: HashMap<String, Instant>,
    deferred_media_play_seq: Option<u64>,
    lyrics_offset_cache: HashMap<String, i32>,
    lyrics_offset_write_seq: Arc<AtomicU64>,
    lyrics_offset_key_seqs: Arc<std::sync::Mutex<HashMap<String, u64>>>,
    lyrics_offset_write_lock: Arc<tokio::sync::Mutex<()>>,
}

impl Default for TrackMediaLoader {
    fn default() -> Self {
        Self::new()
    }
}

impl TrackMediaLoader {
    pub fn new() -> Self {
        Self {
            tasks: PlaybackTaskSet::default(),
            cover_started_play_seq: None,
            motion_cover_attempted_play_seq: None,
            missing_motion_covers: HashMap::new(),
            deferred_media_play_seq: None,
            lyrics_offset_cache: HashMap::new(),
            lyrics_offset_write_seq: Arc::new(AtomicU64::new(0)),
            lyrics_offset_key_seqs: Arc::new(std::sync::Mutex::new(HashMap::new())),
            lyrics_offset_write_lock: Arc::new(tokio::sync::Mutex::new(())),
        }
    }

    pub fn cover_started_play_seq(&self) -> Option<u64> {
        self.cover_started_play_seq
    }

    #[doc(hidden)]
    pub fn set_cover_started_play_seq(&mut self, play_seq: Option<u64>) {
        self.cover_started_play_seq = play_seq;
    }

    pub fn motion_cover_attempted_play_seq(&self) -> Option<u64> {
        self.motion_cover_attempted_play_seq
    }

    pub fn deferred_media_play_seq(&self) -> Option<u64> {
        self.deferred_media_play_seq
    }

    pub fn has_missing_motion_cover(&self, track_id: &str) -> bool {
        self.missing_motion_covers.contains_key(track_id)
    }

    /// Cancels all active media tasks and resets per-track generation markers.
    pub fn restart_for_track(&mut self) {
        self.tasks.restart();
        self.cover_started_play_seq = None;
        self.motion_cover_attempted_play_seq = None;
        self.deferred_media_play_seq = None;
    }

    /// Cancels all active media tasks (e.g. when playback stops).
    pub fn restart_tasks(&mut self) {
        self.restart_for_track();
    }

    /// Spawns a client-specific async task under the current track generation's `PlaybackTaskSet`.
    pub fn spawn<F>(&mut self, fut: F)
    where
        F: Future<Output = ()> + Send + 'static,
    {
        self.tasks.spawn(fut);
    }

    /// Cancels and awaits shutdown of active media tasks up to `timeout`.
    pub async fn shutdown(&mut self, timeout: Duration) -> bool {
        self.tasks.shutdown(timeout).await
    }

    /// Records that foreground-only media (such as music video discovery) was deferred while hidden.
    pub fn defer_foreground_media(&mut self, play_seq: u64) {
        self.deferred_media_play_seq = Some(play_seq);
    }

    /// Consumes a matching deferred media marker for `play_seq`.
    pub fn take_deferred_media_if_matching(&mut self, play_seq: u64) -> bool {
        if self.deferred_media_play_seq == Some(play_seq) {
            self.deferred_media_play_seq = None;
            true
        } else {
            false
        }
    }

    /// Strict YTM native lyrics gate: true only when YouTube Music is active AND signed in.
    pub fn allow_ytm_native(catalog: &CatalogSession) -> bool {
        catalog.is_provider_enabled(CatalogProvider::YouTubeMusic)
    }

    /// Orders parallel lyrics provider candidates by `provider_order`, filters invalid timestamps
    /// or duration mismatches, and selects the top usable candidate.
    pub fn resolve_lyrics_candidates(
        providers: Vec<LyricsProviderResult>,
        provider_order: &[String],
        track_duration_secs: Option<u64>,
    ) -> ResolvedLyrics {
        let ordered = order_lyrics_provider_results(providers, provider_order);
        let valid_ordered: Vec<LyricsProviderResult> = ordered
            .into_iter()
            .filter(|cand| {
                if cand.sync_kind == LyricsSyncKind::Plain {
                    return !cand.plain_lyrics.is_empty();
                }
                has_advancing_timestamps(&cand.lines)
                    && synced_lyrics_match_duration(&cand.lines, track_duration_secs)
            })
            .collect();

        if let Some(best) = valid_ordered.first().cloned() {
            ResolvedLyrics {
                active_provider_id: Some(best.provider_id.clone()),
                lyrics: lyrics_provider_result_to_state(&best),
                providers: valid_ordered,
            }
        } else {
            ResolvedLyrics {
                active_provider_id: None,
                lyrics: LyricsState::NotFound,
                providers: Vec::new(),
            }
        }
    }

    /// Spawns parallel multi-provider lyrics fetching on `self.tasks` with strict YTM isolation
    /// and canonical `order_lyrics_provider_results` ordering.
    #[allow(clippy::too_many_arguments)]
    pub fn spawn_lyrics_fetch<F>(
        &mut self,
        play_seq: u64,
        track: Track,
        http: Client,
        catalog: &CatalogSession,
        cache_db: Option<CacheDb>,
        paths: CorePaths,
        cache_limit_bytes: u64,
        extensions: Option<Arc<ExtensionManager>>,
        provider_order: Vec<String>,
        on_ready: F,
    ) where
        F: FnOnce(u64, String, LyricsState, Vec<LyricsProviderResult>) + Send + 'static,
    {
        let allow_ytm_native = Self::allow_ytm_native(catalog);
        let ytm = catalog.ytm();
        self.tasks.spawn(async move {
            let raw_providers = lrclib::fetch_all_lyrics_providers_with_options(
                &http,
                &ytm,
                &track,
                cache_db.as_ref(),
                &paths,
                cache_limit_bytes,
                extensions.as_deref(),
                allow_ytm_native,
            )
            .await;
            let providers = order_lyrics_provider_results(raw_providers, &provider_order);
            let lyrics = providers
                .first()
                .map(lyrics_provider_result_to_state)
                .unwrap_or(LyricsState::NotFound);
            on_ready(play_seq, track.id, lyrics, providers);
        });
    }

    /// Spawns background lyrics translation and/or romanization tasks on `self.tasks`.
    #[allow(clippy::too_many_arguments)]
    pub fn spawn_lyrics_transforms<FT, FR>(
        &mut self,
        play_seq: u64,
        track_id: String,
        lyrics: &LyricsState,
        http: &Client,
        paths: &CorePaths,
        translate_lang: Option<String>,
        run_romanize: bool,
        on_translated: FT,
        on_romanized: FR,
    ) where
        FT: FnOnce(u64, String, String, Option<Vec<String>>) + Send + 'static,
        FR: FnOnce(u64, String, Option<Vec<String>>) + Send + 'static,
    {
        if translate_lang.is_none() && !run_romanize {
            return;
        }
        let has_lines = matches!(lyrics, LyricsState::Synced(lines) if !lines.is_empty())
            || matches!(lyrics, LyricsState::Plain(lines) if !lines.is_empty());
        if !has_lines {
            return;
        }

        if let Some(target_lang) = translate_lang {
            let tid = track_id.clone();
            let http_t = http.clone();
            let paths_t = paths.clone();
            let state_t = lyrics.clone();
            self.tasks.spawn(async move {
                let lines = translate_lyrics_state(&http_t, &paths_t, &tid, &state_t, &target_lang)
                    .await
                    .unwrap_or(None);
                on_translated(play_seq, tid, target_lang, lines);
            });
        }
        if run_romanize {
            let http_r = http.clone();
            let paths_r = paths.clone();
            let state_r = lyrics.clone();
            self.tasks.spawn(async move {
                let lines = romanize_lyrics_state(&http_r, &paths_r, &track_id, &state_r)
                    .await
                    .unwrap_or(None);
                on_romanized(play_seq, track_id, lines);
            });
        }
    }

    /// Formats a signed millisecond lyrics offset (`"0ms"`, `"+200ms"`, `"-150ms"`).
    pub fn format_lyrics_offset_value(offset_ms: i32) -> String {
        if offset_ms == 0 {
            "0ms".to_string()
        } else {
            format!("{offset_ms:+}ms")
        }
    }

    /// Formats a localized status notice for a clamped lyrics offset update.
    pub fn format_lyrics_offset_status(lang: AppLanguage, offset_ms: i32) -> String {
        let s = strings(lang);
        if offset_ms == 0 {
            s.lyrics_offset_reset.to_string()
        } else {
            format!(
                "{}: {}",
                s.lyrics_offset_updated,
                Self::format_lyrics_offset_value(offset_ms)
            )
        }
    }

    /// Returns a cached lyrics offset for `(track_id, video_mode)` if present in memory.
    pub fn cached_lyrics_offset(&self, track_id: &str, video_mode: bool) -> Option<i32> {
        let trimmed = track_id.trim();
        if trimmed.is_empty() {
            return None;
        }
        let key = lyric_offset_storage_key(trimmed, video_mode);
        self.lyrics_offset_cache.get(&key).copied()
    }

    /// Stores a DB-loaded lyrics offset only if no newer in-memory edit already exists for its key.
    pub fn record_loaded_lyrics_offset(
        &mut self,
        track_id: &str,
        video_mode: bool,
        offset_ms: i32,
    ) -> i32 {
        let key = lyric_offset_storage_key(track_id.trim(), video_mode);
        *self.lyrics_offset_cache.entry(key).or_insert(offset_ms)
    }

    /// Loads the persisted lyrics offset for `(track_id, video_mode)` (using the in-memory cache
    /// when warm and `CacheDb` off-thread otherwise).
    pub async fn load_lyrics_offset_now(
        &mut self,
        cache_db: Option<&CacheDb>,
        track_id: Option<&str>,
        video_mode: bool,
    ) -> i32 {
        let Some(trimmed) = track_id.map(str::trim).filter(|id| !id.is_empty()) else {
            return 0;
        };
        let key = lyric_offset_storage_key(trimmed, video_mode);
        if let Some(&cached) = self.lyrics_offset_cache.get(&key) {
            return cached;
        }
        let offset = if let Some(db) = cache_db.cloned() {
            let db_key = key.clone();
            tokio::task::spawn_blocking(move || db.get_lyric_offset_ms(&db_key))
                .await
                .unwrap_or(0)
        } else {
            0
        };
        *self.lyrics_offset_cache.entry(key).or_insert(offset)
    }

    /// Returns a cached lyrics offset synchronously or spawns a background `CacheDb` lookup.
    pub fn resolve_or_spawn_lyrics_offset<F>(
        &self,
        cache_db: Option<CacheDb>,
        track_id: Option<&str>,
        video_mode: bool,
        on_loaded: F,
    ) -> Option<i32>
    where
        F: FnOnce(String, bool, i32) + Send + 'static,
    {
        let Some(trimmed) = track_id.map(str::trim).filter(|id| !id.is_empty()) else {
            return Some(0);
        };
        let key = lyric_offset_storage_key(trimmed, video_mode);
        if let Some(&cached) = self.lyrics_offset_cache.get(&key) {
            return Some(cached);
        }
        let Some(db) = cache_db else {
            return Some(0);
        };
        let owned_id = trimmed.to_string();
        tokio::spawn(async move {
            let offset_ms = tokio::task::spawn_blocking(move || db.get_lyric_offset_ms(&key))
                .await
                .unwrap_or(0);
            on_loaded(owned_id, video_mode, offset_ms);
        });
        None
    }

    /// Clamps, caches, and serializes persistence of a lyrics sync offset update to `CacheDb`.
    ///
    /// Rapid consecutive steps increment `lyrics_offset_write_seq` and serialize behind
    /// `lyrics_offset_write_lock` so stale writes are dropped and `CacheDb` never sees out-of-order updates.
    pub fn update_lyrics_offset(
        &mut self,
        cache_db: Option<CacheDb>,
        track_id: Option<&str>,
        video_mode: bool,
        action: LyricsOffsetAction,
        lang: AppLanguage,
    ) -> Option<LyricsOffsetUpdate> {
        let trimmed = track_id.map(str::trim).filter(|id| !id.is_empty())?;
        let next_raw = match action {
            LyricsOffsetAction::Set(offset_ms) => offset_ms,
            LyricsOffsetAction::Step {
                current_ms,
                delta_ms,
            } => current_ms.saturating_add(delta_ms),
        };
        let clamped = clamp_lyric_offset_ms(next_raw);
        let key = lyric_offset_storage_key(trimmed, video_mode);
        self.lyrics_offset_cache.insert(key.clone(), clamped);

        if let Some(db) = cache_db {
            let seq = self
                .lyrics_offset_write_seq
                .fetch_add(1, Ordering::AcqRel)
                .saturating_add(1);
            self.lyrics_offset_key_seqs
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner())
                .insert(key.clone(), seq);
            let key_seqs = Arc::clone(&self.lyrics_offset_key_seqs);
            let write_lock = Arc::clone(&self.lyrics_offset_write_lock);
            let is_latest_for_key = |seqs: &std::sync::Mutex<HashMap<String, u64>>, k: &str| {
                seqs.lock()
                    .unwrap_or_else(|poisoned| poisoned.into_inner())
                    .get(k)
                    .copied()
                    == Some(seq)
            };
            if let Ok(handle) = tokio::runtime::Handle::try_current() {
                handle.spawn(async move {
                    let _guard = write_lock.lock().await;
                    let _ = tokio::task::spawn_blocking(move || {
                        let current = key_seqs
                            .lock()
                            .unwrap_or_else(|poisoned| poisoned.into_inner())
                            .get(&key)
                            .copied();
                        if current == Some(seq) {
                            db.set_lyric_offset_ms(&key, clamped);
                        }
                    })
                    .await;
                });
            } else if is_latest_for_key(&key_seqs, &key) {
                db.set_lyric_offset_ms(&key, clamped);
            }
        }

        Some(LyricsOffsetUpdate {
            offset_ms: clamped,
            status_line: Self::format_lyrics_offset_status(lang, clamped),
        })
    }

    /// Parses a local filesystem cover candidate from a raw path or `file://` URL, rejecting remote/data URLs.
    pub fn parse_local_cover_candidate(raw: &str) -> Option<PathBuf> {
        let trimmed = raw.trim();
        if trimmed.is_empty() {
            return None;
        }
        if trimmed
            .get(..7)
            .is_some_and(|p| p.eq_ignore_ascii_case("file://"))
        {
            return reqwest::Url::parse(trimmed)
                .ok()
                .and_then(|u| u.to_file_path().ok());
        }
        if trimmed.starts_with("http://")
            || trimmed.starts_with("https://")
            || trimmed.starts_with("data:")
        {
            return None;
        }
        Some(PathBuf::from(trimmed))
    }

    /// Resolves `raw` to an existing local file path asynchronously.
    pub async fn resolve_local_cover_path_async(raw: &str) -> Option<PathBuf> {
        let candidate = Self::parse_local_cover_candidate(raw)?;
        tokio::fs::metadata(&candidate)
            .await
            .is_ok_and(|m| m.is_file())
            .then_some(candidate)
    }

    /// Synchronous variant of [`Self::resolve_local_cover_path_async`] for tests.
    pub fn resolve_local_cover_path_sync(raw: &str) -> Option<PathBuf> {
        let candidate = Self::parse_local_cover_candidate(raw)?;
        candidate.is_file().then_some(candidate)
    }

    /// Resolves either a local cover file or an already-cached remote artwork path in `paths`.
    pub async fn resolve_cached_art_path_async(
        url_or_path: &str,
        paths: &CorePaths,
    ) -> Option<PathBuf> {
        if let Some(local) = Self::resolve_local_cover_path_async(url_or_path).await {
            return Some(local);
        }
        let upscaled = media::upscale_artwork_url(url_or_path);
        let cached = media::art_cache_path_in(paths, &upscaled);
        if tokio::fs::try_exists(&cached).await.unwrap_or(false) {
            return Some(cached);
        }
        let direct = media::art_cache_path_in(paths, url_or_path);
        tokio::fs::try_exists(&direct)
            .await
            .unwrap_or(false)
            .then_some(direct)
    }

    /// Resolves `(local_cover, initial_art_path)` synchronously before starting remote art fetches.
    pub async fn resolve_initial_art_paths(
        thumbnail_url: Option<&str>,
        paths: &CorePaths,
    ) -> (Option<PathBuf>, Option<PathBuf>) {
        let Some(raw) = thumbnail_url else {
            return (None, None);
        };
        let local_cover = Self::resolve_local_cover_path_async(raw).await;
        if let Some(ref path) = local_cover {
            return (local_cover.clone(), Some(path.clone()));
        }
        let upscaled = media::upscale_artwork_url(raw);
        let cached = media::art_cache_path_in(paths, &upscaled);
        let next_art_path = tokio::fs::try_exists(&cached)
            .await
            .unwrap_or(false)
            .then_some(cached);
        (None, next_art_path)
    }

    /// Spawns cover enrichment (Deezer/iTunes high-res lookup + decode + ambient tint) once per `play_seq`.
    #[allow(clippy::too_many_arguments)]
    pub fn spawn_cover_enrichment<F>(
        &mut self,
        play_seq: u64,
        track: &Track,
        personal_only_mode: bool,
        http: &Client,
        cache_db: Option<CacheDb>,
        paths: &CorePaths,
        cache_limit_bytes: u64,
        on_enhanced: F,
    ) -> bool
    where
        F: FnOnce(EnhancedCoverPayload) + Send + 'static,
    {
        if personal_only_mode || self.cover_started_play_seq == Some(play_seq) {
            return false;
        }
        self.cover_started_play_seq = Some(play_seq);
        let http = http.clone();
        let paths = paths.clone();
        let track_clone = track.clone();
        self.tasks.spawn(async move {
            let Some((url, _source)) =
                media::resolve_track_cover(&http, cache_db.as_ref(), &track_clone).await
            else {
                return;
            };
            let Some((image, png_bytes)) =
                media::fetch_and_decode_art(&http, &url, &paths, cache_limit_bytes).await
            else {
                return;
            };
            let ambient_rgb = media::extract_ambient_rgb(&image);
            let path = media::art_cache_path_in(&paths, &url);
            let art_path = tokio::fs::try_exists(&path)
                .await
                .unwrap_or(false)
                .then_some(path);
            on_enhanced(EnhancedCoverPayload {
                play_seq,
                track_id: track_clone.id,
                url,
                image,
                png_bytes,
                art_path,
                ambient_rgb,
            });
        });
        true
    }

    /// Returns `true` when `track_id` is within the 10-minute negative motion-cover cache window.
    pub fn is_motion_cover_negative_cached(&self, track_id: &str) -> bool {
        self.missing_motion_covers
            .get(track_id)
            .is_some_and(|at| at.elapsed() < NEGATIVE_MOTION_CACHE_TTL)
    }

    /// Removes `track_id` from the negative motion-cover cache after a successful load.
    pub fn mark_motion_cover_ready(&mut self, track_id: &str) {
        self.missing_motion_covers.remove(track_id);
    }

    /// Records a negative motion-cover result for `track_id` (bounded at [`MAX_NEGATIVE_MOTION_CACHE`]).
    pub fn mark_motion_cover_missing(
        &mut self,
        play_seq: u64,
        current_play_seq: u64,
        track_id: String,
    ) {
        if !track_id.is_empty() {
            if self.missing_motion_covers.len() >= MAX_NEGATIVE_MOTION_CACHE {
                self.missing_motion_covers.clear();
            }
            self.missing_motion_covers.insert(track_id, Instant::now());
        }
        if play_seq == current_play_seq {
            self.motion_cover_attempted_play_seq = Some(play_seq);
        }
    }

    /// Clears negative motion-cover cache entries and current-generation attempt gate.
    pub fn clear_motion_cover_negative_cache(&mut self) {
        self.missing_motion_covers.clear();
        self.motion_cover_attempted_play_seq = None;
    }

    /// Returns `true` when motion-cover resolution may be attempted for `(play_seq, track_id)`.
    #[allow(clippy::too_many_arguments)]
    pub fn should_attempt_motion_cover(
        &self,
        play_seq: u64,
        track_id: &str,
        personal_only_mode: bool,
        motion_covers: bool,
        reduce_motion: bool,
        window_visible: bool,
        has_motion_cover: bool,
    ) -> bool {
        !personal_only_mode
            && motion_covers
            && !reduce_motion
            && window_visible
            && !has_motion_cover
            && self.motion_cover_attempted_play_seq != Some(play_seq)
            && !self.is_motion_cover_negative_cached(track_id)
    }

    /// Spawns path-only motion cover resolution (for Desktop WebView playback) when eligible.
    #[allow(clippy::too_many_arguments)]
    pub fn spawn_motion_cover_path<FR, FM>(
        &mut self,
        play_seq: u64,
        track: &Track,
        personal_only_mode: bool,
        motion_covers: bool,
        reduce_motion: bool,
        window_visible: bool,
        has_motion_cover: bool,
        http: &Client,
        paths: &CorePaths,
        on_ready: FR,
        on_missing: FM,
    ) -> bool
    where
        FR: FnOnce(u64, String, PathBuf) + Send + 'static,
        FM: FnOnce(u64, String) + Send + 'static,
    {
        if !self.should_attempt_motion_cover(
            play_seq,
            &track.id,
            personal_only_mode,
            motion_covers,
            reduce_motion,
            window_visible,
            has_motion_cover,
        ) {
            return false;
        }
        self.motion_cover_attempted_play_seq = Some(play_seq);
        let anim_http = http.clone();
        let anim_paths = paths.clone();
        let anim_track = track.clone();
        self.tasks.spawn(async move {
            if let Some(path) =
                motion::resolve_motion_cover_path(&anim_http, &anim_track, &anim_paths, true).await
            {
                on_ready(play_seq, anim_track.id, path);
            } else {
                on_missing(play_seq, anim_track.id);
            }
        });
        true
    }

    /// Spawns frame-decoded motion cover resolution (for TUI Kitty/halfblock rendering) when eligible.
    #[allow(clippy::too_many_arguments)]
    pub fn spawn_motion_cover_decoded<FR, FM>(
        &mut self,
        play_seq: u64,
        track: &Track,
        personal_only_mode: bool,
        motion_covers: bool,
        reduce_motion: bool,
        window_visible: bool,
        has_motion_cover: bool,
        http: &Client,
        paths: &CorePaths,
        max_dim: u32,
        target_fps: f32,
        max_frames: usize,
        on_ready: FR,
        on_missing: FM,
    ) -> bool
    where
        FR: FnOnce(u64, String, PathBuf, MotionCover) + Send + 'static,
        FM: FnOnce(u64, String) + Send + 'static,
    {
        if !self.should_attempt_motion_cover(
            play_seq,
            &track.id,
            personal_only_mode,
            motion_covers,
            reduce_motion,
            window_visible,
            has_motion_cover,
        ) {
            return false;
        }
        self.motion_cover_attempted_play_seq = Some(play_seq);
        let anim_http = http.clone();
        let anim_paths = paths.clone();
        let anim_track = track.clone();
        self.tasks.spawn(async move {
            if let Some((path, cover)) = motion::resolve_motion_cover_with_path(
                &anim_http,
                &anim_track,
                &anim_paths,
                true,
                max_dim,
                target_fps,
                max_frames,
            )
            .await
            {
                on_ready(play_seq, anim_track.id, path, cover);
            } else {
                on_missing(play_seq, anim_track.id);
            }
        });
        true
    }
}

/// Selects up to 2 provider-isolated seed track IDs for endless autoplay radio.
pub fn select_endless_autoplay_seeds(
    active_provider: CatalogProvider,
    queue: &[Track],
    current_index: Option<usize>,
) -> Vec<String> {
    let is_active_seed = |t: &Track| {
        !is_personal_track_id(&t.id)
            && !t.is_local()
            && !t.is_self_hosted()
            && !t.is_jiosaavn()
            && !t.is_extension()
            && match active_provider {
                CatalogProvider::YouTubeMusic => t.is_ytm_native(),
                CatalogProvider::Tidal => t.is_tidal(),
                CatalogProvider::Qobuz => t.is_qobuz(),
                CatalogProvider::Deezer => t.is_deezer(),
            }
    };
    let mut seeds = Vec::new();
    if let Some(first) = queue.iter().find(|t| is_active_seed(t)) {
        seeds.push(first.id.clone());
    }
    if let Some(cur) = current_index
        .and_then(|idx| queue.get(idx))
        .filter(|t| is_active_seed(t))
    {
        if !seeds.iter().any(|id| id == &cur.id) {
            seeds.push(cur.id.clone());
        }
    }
    if seeds.len() < 2 {
        for t in queue.iter().filter(|t| is_active_seed(t)) {
            if !seeds.iter().any(|id| id == &t.id) {
                seeds.push(t.id.clone());
                if seeds.len() >= 2 {
                    break;
                }
            }
        }
    }
    seeds
}

/// Collects track IDs to exclude from endless autoplay recommendations (queue + recent history).
pub fn collect_endless_autoplay_excludes(
    queue: &[Track],
    recent_history: &[Track],
    max_history: usize,
) -> Vec<String> {
    queue
        .iter()
        .map(|t| t.id.clone())
        .chain(
            recent_history
                .iter()
                .take(max_history)
                .map(|t| t.id.clone()),
        )
        .collect()
}

/// Ranks top listener-preferred artists across queue, recent plays, and listening history.
pub fn rank_listener_preferred_artists(
    queue: &[Track],
    last_played: &[Track],
    history: &[Track],
) -> Vec<String> {
    let mut weights: HashMap<String, (String, u32)> = HashMap::new();
    let mut bump = |raw: &str, pts: u32| {
        let trimmed = raw.split(['•', ',', ';']).next().unwrap_or(raw).trim();
        if trimmed.is_empty() || trimmed.eq_ignore_ascii_case("unknown artist") {
            return;
        }
        let key = trimmed.to_ascii_lowercase();
        let entry = weights
            .entry(key)
            .or_insert_with(|| (trimmed.to_string(), 0));
        entry.1 = entry.1.saturating_add(pts);
    };
    for (i, t) in queue.iter().rev().take(8).enumerate() {
        bump(&t.artist, 12u32.saturating_sub(i as u32));
    }
    for (i, t) in last_played.iter().take(20).enumerate() {
        bump(&t.artist, 10u32.saturating_sub((i / 2) as u32).max(2));
    }
    for (i, t) in history.iter().take(30).enumerate() {
        bump(&t.artist, 6u32.saturating_sub((i / 6) as u32).max(1));
    }
    let mut ranked: Vec<(String, u32)> = weights.into_values().collect();
    ranked.sort_by_key(|a| std::cmp::Reverse(a.1));
    ranked.into_iter().take(12).map(|(name, _)| name).collect()
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::downloads::test_support::TempTestDir;
    use sonata_core::cache::{MAX_LYRIC_OFFSET_MS, MIN_LYRIC_OFFSET_MS};
    use sonata_core::lyrics::{LyricLine, LyricVoice};
    use sonata_core::providers::ytmusic::YtMusicClient;
    use sonata_core::providers::{ProviderSource, StreamQualityTier};

    fn sample_track(id: &str, artist: &str, source: ProviderSource) -> Track {
        Track {
            id: id.to_string(),
            title: format!("Title {id}"),
            artist: artist.to_string(),
            album: "Album".to_string(),
            album_id: None,
            duration_secs: Some(180),
            thumbnail_url: None,
            source,
            liked: false,
            is_explicit: false,
            set_video_id: None,
            audio_badge: None,
        }
    }

    #[test]
    fn resolve_lyrics_candidates_orders_filters_and_falls_back_to_valid_provider() {
        let order = vec!["netease".to_string(), "lrclib".to_string()];
        // Top-ranked NetEase has non-advancing timestamps -> filtered out in favor of lrclib.
        let invalid_netease = LyricsProviderResult {
            provider_id: "netease".to_string(),
            provider_name: "NetEase".to_string(),
            sync_kind: LyricsSyncKind::LineSynced,
            lines: vec![
                LyricLine {
                    time_secs: 5.0,
                    text: "Same".to_string(),
                    voice: LyricVoice::Lead,
                    words: Vec::new(),
                },
                LyricLine {
                    time_secs: 5.0,
                    text: "Still same".to_string(),
                    voice: LyricVoice::Lead,
                    words: Vec::new(),
                },
            ],
            plain_lyrics: Vec::new(),
            score: 100,
        };
        let valid_lrclib = LyricsProviderResult {
            provider_id: "lrclib".to_string(),
            provider_name: "LRCLIB".to_string(),
            sync_kind: LyricsSyncKind::LineSynced,
            lines: vec![
                LyricLine {
                    time_secs: 1.0,
                    text: "Line 1".to_string(),
                    voice: LyricVoice::Lead,
                    words: Vec::new(),
                },
                LyricLine {
                    time_secs: 10.0,
                    text: "Line 2".to_string(),
                    voice: LyricVoice::Lead,
                    words: Vec::new(),
                },
            ],
            plain_lyrics: Vec::new(),
            score: 80,
        };
        let resolved = TrackMediaLoader::resolve_lyrics_candidates(
            vec![invalid_netease, valid_lrclib],
            &order,
            Some(180),
        );
        assert_eq!(resolved.active_provider_id.as_deref(), Some("lrclib"));
        assert!(matches!(resolved.lyrics, LyricsState::Synced(_)));
        assert_eq!(resolved.providers.len(), 1);
    }

    #[tokio::test]
    async fn allow_ytm_native_enforces_strict_provider_isolation() {
        let dir = TempTestDir::new("media_loader_ytm_gate");
        let paths = CorePaths::for_app_roots(dir.path(), dir.path());
        let http = sonata_core::providers::build_http_client();
        let ytm_anon = YtMusicClient::new(http.clone(), Default::default());
        let catalog = CatalogSession::new(
            http.clone(),
            paths.clone(),
            ytm_anon,
            None,
            "en",
            StreamQualityTier::Lossless,
        );
        // Anonymous YTM is not signed in -> allow_ytm_native must be false.
        assert!(!TrackMediaLoader::allow_ytm_native(&catalog));

        // Signed-in YTM while active -> true.
        let ytm_signed = YtMusicClient::new(
            http,
            sonata_core::auth::ExtractedCookies::from_ytm_cookie_header("SAPISID=test-token"),
        );
        catalog.set_ytm(ytm_signed);
        assert!(TrackMediaLoader::allow_ytm_native(&catalog));

        // Switching active provider away from YTM -> false.
        catalog
            .set_active_provider(CatalogProvider::Deezer, None)
            .await
            .expect("switch to deezer");
        assert!(!TrackMediaLoader::allow_ytm_native(&catalog));
    }

    #[tokio::test]
    async fn lyrics_offset_caches_clamps_separates_video_mode_and_serializes_db_writes() {
        let dir = TempTestDir::new("media_loader_offsets");
        let db_path = dir.path().join("cache.db");
        let db = CacheDb::open_at(&db_path).expect("open CacheDb");
        let mut loader = TrackMediaLoader::new();

        assert!(loader
            .update_lyrics_offset(
                Some(db.clone()),
                None,
                false,
                LyricsOffsetAction::Set(100),
                AppLanguage::En,
            )
            .is_none());

        let step1 = loader
            .update_lyrics_offset(
                Some(db.clone()),
                Some("track-1"),
                false,
                LyricsOffsetAction::Step {
                    current_ms: 0,
                    delta_ms: 200,
                },
                AppLanguage::En,
            )
            .expect("step1");
        assert_eq!(step1.offset_ms, 200);
        assert_eq!(step1.status_line, "Lyrics sync offset updated: +200ms");

        let video_step = loader
            .update_lyrics_offset(
                Some(db.clone()),
                Some("track-1"),
                true,
                LyricsOffsetAction::Set(-300),
                AppLanguage::En,
            )
            .expect("video step");
        assert_eq!(video_step.offset_ms, -300);

        let clamped_hi = loader
            .update_lyrics_offset(
                Some(db.clone()),
                Some("track-1"),
                false,
                LyricsOffsetAction::Set(25_000),
                AppLanguage::En,
            )
            .expect("clamp hi");
        assert_eq!(clamped_hi.offset_ms, MAX_LYRIC_OFFSET_MS);

        let clamped_lo = loader
            .update_lyrics_offset(
                Some(db.clone()),
                Some("track-1"),
                false,
                LyricsOffsetAction::Set(-25_000),
                AppLanguage::En,
            )
            .expect("clamp lo");
        assert_eq!(clamped_lo.offset_ms, MIN_LYRIC_OFFSET_MS);

        // Wait briefly for serialized DB write task and verify separation of audio vs video keys.
        let key_audio = lyric_offset_storage_key("track-1", false);
        let key_video = lyric_offset_storage_key("track-1", true);
        for _ in 0..40 {
            if db.get_lyric_offset_ms(&key_audio) == MIN_LYRIC_OFFSET_MS
                && db.get_lyric_offset_ms(&key_video) == -300
            {
                break;
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
        assert_eq!(db.get_lyric_offset_ms(&key_audio), MIN_LYRIC_OFFSET_MS);
        assert_eq!(db.get_lyric_offset_ms(&key_video), -300);
        assert_eq!(
            loader
                .load_lyrics_offset_now(Some(&db), Some("track-1"), false)
                .await,
            MIN_LYRIC_OFFSET_MS
        );
        assert_eq!(
            loader
                .load_lyrics_offset_now(Some(&db), Some("track-1"), true)
                .await,
            -300
        );

        let reset = loader
            .update_lyrics_offset(
                Some(db.clone()),
                Some("track-1"),
                false,
                LyricsOffsetAction::Set(0),
                AppLanguage::En,
            )
            .expect("reset");
        assert_eq!(reset.offset_ms, 0);
        assert_eq!(reset.status_line, "Lyrics sync offset reset");
    }

    #[test]
    fn negative_motion_cache_and_local_cover_parsing() {
        let mut loader = TrackMediaLoader::new();
        assert!(loader.should_attempt_motion_cover(1, "t1", false, true, false, true, false));
        loader.mark_motion_cover_missing(1, 1, "t1".to_string());
        assert!(loader.is_motion_cover_negative_cached("t1"));
        assert!(!loader.should_attempt_motion_cover(2, "t1", false, true, false, true, false));
        loader.mark_motion_cover_ready("t1");
        assert!(!loader.is_motion_cover_negative_cached("t1"));
        assert!(loader.should_attempt_motion_cover(2, "t1", false, true, false, true, false));

        let dir = TempTestDir::new("media_loader_local_cover");
        let file = dir.path().join("cover art.png");
        std::fs::write(&file, b"png").expect("write");
        let file_url = reqwest::Url::from_file_path(&file)
            .expect("url")
            .to_string();
        assert_eq!(
            TrackMediaLoader::resolve_local_cover_path_sync(&file_url),
            Some(file.clone())
        );
        assert_eq!(
            TrackMediaLoader::resolve_local_cover_path_sync(file.to_string_lossy().as_ref()),
            Some(file)
        );
        assert!(
            TrackMediaLoader::parse_local_cover_candidate("https://example.com/a.jpg").is_none()
        );
        assert!(
            TrackMediaLoader::parse_local_cover_candidate("data:image/png;base64,AA").is_none()
        );
    }

    #[test]
    fn endless_autoplay_helpers_isolate_providers_and_rank_artists() {
        let ytm = sample_track(
            "dQw4w9WgXcQ",
            "Artist A • Artist B",
            ProviderSource::YouTubeMusic,
        );
        let dz1 = sample_track("deezer:track:1", "Artist C", ProviderSource::Deezer);
        let dz2 = sample_track("deezer:track:2", "Artist A", ProviderSource::Deezer);
        let local = sample_track(
            "local:/a.flac",
            "Local Artist",
            ProviderSource::YouTubeMusic,
        );
        let queue = vec![local, ytm.clone(), dz1, dz2];

        assert_eq!(
            select_endless_autoplay_seeds(CatalogProvider::YouTubeMusic, &queue, Some(2)),
            vec!["dQw4w9WgXcQ"]
        );
        assert_eq!(
            select_endless_autoplay_seeds(CatalogProvider::Deezer, &queue, Some(3)),
            vec!["deezer:track:1", "deezer:track:2"]
        );

        let excludes = collect_endless_autoplay_excludes(&queue[..2], &queue[2..], 1);
        assert_eq!(
            excludes,
            vec!["local:/a.flac", "dQw4w9WgXcQ", "deezer:track:1"]
        );

        let ranked = rank_listener_preferred_artists(&queue, &[ytm], &[]);
        assert_eq!(ranked[0], "Artist A");
    }
}
