//! Lyrics lookup orchestration for Sonata, centered on word-synced TTML/Unison/KRC/YRC and LRCLIB.
//!
//! 1. **Lookup Chain**: `fetch_lyrics` checks SQLite enrichment and on-disk `.lrc`/`.txt` caches,
//!    upgrading legacy line-only `.lrc` entries once when word-level or dual-voice lyrics exist.
//! 2. **Concurrent Queries**: queries `lrc.red`, Unison (`unison.betterlyrics.org`), LrcAPI (`api.lrc.cx`),
//!    BetterLyrics, LyricsPlus, binimum TTML, LRCLIB, Megalobiz, KuGou KRC, NetEase YRC, QQ Music,
//!    YouTube Music native lyrics, Genius, and Lyrics.ovh concurrently, preferring word-timed or
//!    dual-voice (`Lead`/`Counter`) sheets before line-only or plain lyrics.
//!    `fetch_all_lyrics_providers` fans out across all providers in parallel and returns every usable
//!    provider result sorted best-first so front-ends can expose live provider switching.
//! 3. **Candidate Selection**: `pick_best_lrclib_result` accepts only results whose artist and title
//!    match the track, preferring synced lyrics.
//! 4. **Quality Filtering**: credit and metadata lines are stripped from lyrics, and unusable results
//!    are rejected.
//! 5. **Persistence**: found lyrics are saved to the cache directory as Enhanced LRC (`v2:` +
//!    `<mm:ss.xxx>`) and to the enrichment table, with the media cache pruned afterwards.

use crate::cache::{prune_media_cache_async, CacheDb};
use crate::lyrics::{
    format_lrc, lyrics_candidate_matches, parse_lrc, providers, sanitize_artist, sanitize_title,
    synced_lyrics_match_duration, LyricLine, LyricVoice, LyricsProviderResult, LyricsState,
    LyricsSyncKind,
};
use crate::paths::CorePaths;
use crate::providers::ytmusic::YtMusicClient;
use crate::providers::{ProviderSource, Track};
use reqwest::Client;
use serde_json::Value;
use sha1::{Digest, Sha1};
use std::collections::{HashSet, VecDeque};
use std::path::{Path, PathBuf};
use std::sync::{Mutex, OnceLock};
use std::time::Duration;

type LrclibParsed = (Option<Vec<LyricLine>>, Option<Vec<String>>);

const MAX_SESSION_CHECKED_ENTRIES: usize = 4096;
const MAX_LRCLIB_JSON_BYTES: usize = 2 * 1024 * 1024;

#[derive(Default)]
struct SessionCheckedCache {
    entries: HashSet<String>,
    order: VecDeque<String>,
}

impl SessionCheckedCache {
    fn contains(&self, key: &str) -> bool {
        self.entries.contains(key)
    }

    fn insert(&mut self, key: String) {
        if self.entries.contains(&key) {
            return;
        }
        if self.order.len() >= MAX_SESSION_CHECKED_ENTRIES {
            if let Some(oldest) = self.order.pop_front() {
                self.entries.remove(&oldest);
            }
        }
        self.entries.insert(key.clone());
        self.order.push_back(key);
    }
}

static SESSION_WORD_UPGRADE_CHECKED: OnceLock<Mutex<SessionCheckedCache>> = OnceLock::new();

fn session_checked_cache() -> &'static Mutex<SessionCheckedCache> {
    SESSION_WORD_UPGRADE_CHECKED.get_or_init(|| Mutex::new(SessionCheckedCache::default()))
}

fn should_query_ytm_native_lyrics(track: &Track) -> bool {
    track.source == ProviderSource::YouTubeMusic
        && !track.is_jiosaavn()
        && !track.is_local()
        && !track.is_self_hosted()
        && !track.is_extension()
}

fn has_rich_timing(lines: &[LyricLine]) -> bool {
    lines
        .iter()
        .any(|l| !l.words.is_empty() || l.voice == LyricVoice::Counter)
}

async fn word_upgrade_checked(cache_key: &str, check_path: &Path) -> bool {
    if let Ok(guard) = session_checked_cache().lock() {
        if guard.contains(cache_key) {
            return true;
        }
    }
    if let Ok(raw) = tokio::fs::read_to_string(check_path).await {
        if let Ok(ts) = raw.trim().parse::<u64>() {
            let now = now_secs();
            if now >= ts && now - ts < 7 * 24 * 60 * 60 {
                return true;
            }
        }
    }
    false
}

async fn mark_word_upgrade_checked(cache_key: &str, check_path: &Path, cache_limit_bytes: u64) {
    if let Ok(mut guard) = session_checked_cache().lock() {
        guard.insert(cache_key.to_string());
    }
    if cache_limit_bytes > 0 {
        let check_path = check_path.to_path_buf();
        let stamp = now_secs().to_string();
        let _ = tokio::task::spawn_blocking(move || {
            crate::auth::write_private_file(&check_path, stamp.as_bytes())
        })
        .await;
    }
}

pub async fn fetch_lyrics(
    http: &Client,
    ytm: &YtMusicClient,
    track: &Track,
    cache_db: Option<&CacheDb>,
    paths: &CorePaths,
    cache_limit_bytes: u64,
) -> LyricsState {
    fetch_lyrics_with_extensions(http, ytm, track, cache_db, paths, cache_limit_bytes, None).await
}

pub async fn fetch_lyrics_with_extensions(
    http: &Client,
    ytm: &YtMusicClient,
    track: &Track,
    cache_db: Option<&CacheDb>,
    paths: &CorePaths,
    cache_limit_bytes: u64,
    extensions: Option<&crate::extensions::ExtensionManager>,
) -> LyricsState {
    fetch_lyrics_with_options(
        http,
        ytm,
        track,
        cache_db,
        paths,
        cache_limit_bytes,
        extensions,
        true,
    )
    .await
}

#[expect(
    clippy::too_many_arguments,
    reason = "lyrics orchestration combines http/ytm/cache/paths/extensions and YTM isolation flag"
)]
pub async fn fetch_lyrics_with_options(
    http: &Client,
    ytm: &YtMusicClient,
    track: &Track,
    cache_db: Option<&CacheDb>,
    paths: &CorePaths,
    cache_limit_bytes: u64,
    extensions: Option<&crate::extensions::ExtensionManager>,
    allow_ytm_native: bool,
) -> LyricsState {
    if let Some(mgr) = extensions {
        let native_id = track
            .extension_parts()
            .map(|(_, id)| id)
            .or(Some(track.id.as_str()));
        if let Some(ext_lyrics @ LyricsState::Synced(_)) = mgr
            .fetch_lyrics(
                &track.title,
                &track.artist,
                &track.album,
                track.duration_secs,
                native_id,
            )
            .await
        {
            return ext_lyrics;
        }
    }
    let clean_title = sanitize_title(&track.title);
    let clean_artist = sanitize_artist(&track.artist);
    let artist = clean_artist.as_str();
    let (lrc_path, txt_path, check_path) =
        cache_paths(paths, artist, &clean_title, track.duration_secs);
    let dur_bucket = track.duration_secs.filter(|&d| d > 0).map(|d| d / 4);
    let cache_key = format!(
        "{}::{}::{}",
        artist.to_lowercase(),
        clean_title.to_lowercase(),
        dur_bucket.map_or_else(|| "any".to_string(), |b| b.to_string())
    );
    let is_ytm = allow_ytm_native && should_query_ytm_native_lyrics(track);

    let mut cached_synced_fallback: Option<Vec<LyricLine>> = None;
    let mut cached_plain_fallback: Option<Vec<String>> = None;

    let enrichment = if let Some(db) = cache_db.cloned() {
        let track_id = track.id.clone();
        tokio::task::spawn_blocking(move || db.get_track_enrichment(&track_id))
            .await
            .ok()
            .flatten()
    } else {
        None
    };

    if let Some(metadata) = enrichment {
        if metadata.lyrics_status == "FOUND" {
            if let Some(synced) = metadata.synced_lyrics.as_deref() {
                if let Some(parsed) = usable_synced_lyrics(parse_lrc(synced), track) {
                    if has_rich_timing(&parsed) {
                        return LyricsState::Synced(parsed);
                    }
                    cached_synced_fallback = Some(parsed);
                }
            }
            if cached_synced_fallback.is_none() {
                if let Some(plain) = metadata.plain_lyrics.as_deref() {
                    if let Some(lines) =
                        usable_plain_lyrics(plain.lines().map(str::to_string), track)
                    {
                        cached_plain_fallback = Some(lines);
                    }
                }
            }
        }
        let now = now_secs();
        if metadata.lyrics_status == "NOT_FOUND"
            && track.duration_secs.is_some()
            && metadata.updated_at >= 0
            && now >= metadata.updated_at as u64
            && now - (metadata.updated_at as u64) < 600
        {
            return LyricsState::NotFound;
        }
    }

    if cache_limit_bytes > 0 {
        if let Ok(cached) = tokio::fs::read_to_string(&lrc_path).await {
            if let Some(parsed) = usable_synced_lyrics(parse_lrc(&cached), track) {
                if has_rich_timing(&parsed) {
                    persist_lyrics(cache_db, track, Some(&parsed), None, "FOUND").await;
                    return LyricsState::Synced(parsed);
                }
                if cached_synced_fallback.is_none() {
                    cached_synced_fallback = Some(parsed);
                }
            }
        }
        if cached_synced_fallback.is_none() && cached_plain_fallback.is_none() {
            if let Ok(cached_txt) = tokio::fs::read_to_string(&txt_path).await {
                if let Some(plain) =
                    usable_plain_lyrics(cached_txt.lines().map(str::to_string), track)
                {
                    cached_plain_fallback = Some(plain);
                }
            }
        }
    }

    // If we already have line-only synced or plain lyrics and already checked synced upgrade
    // within the 7-day TTL, return the cached copy immediately.
    if let Some(ref lines) = cached_synced_fallback {
        if word_upgrade_checked(&cache_key, &check_path).await {
            return LyricsState::Synced(lines.clone());
        }
    } else if let Some(ref plain) = cached_plain_fallback {
        if word_upgrade_checked(&cache_key, &check_path).await {
            return LyricsState::Plain(plain.clone());
        }
    }

    // Query all synced providers concurrently: Apple TTML & Unison sources first (lrc.red, Unison,
    // LrcAPI, BetterLyrics, LyricsPlus, binimum), followed by LRCLIB, Megalobiz, KuGou, NetEase, and QQ Music.
    let (
        lrcred_raw,
        unison_raw,
        lrccx_raw,
        better_raw,
        lyricsplus_raw,
        ttml_raw,
        lrclib_raw,
        megalobiz_raw,
        kugou_raw,
        netease_raw,
        qq_raw,
    ) = tokio::join!(
        providers::fetch_lrcred_synced(
            http,
            &clean_title,
            artist,
            &track.album,
            track.duration_secs
        ),
        providers::fetch_unison_synced(
            http,
            is_ytm.then_some(track.id.as_str()),
            &clean_title,
            artist,
            &track.album,
            track.duration_secs
        ),
        providers::fetch_lrccx_synced(
            http,
            &clean_title,
            artist,
            &track.album,
            track.duration_secs
        ),
        providers::fetch_betterlyrics_synced(
            http,
            &clean_title,
            artist,
            &track.album,
            track.duration_secs
        ),
        providers::fetch_lyricsplus_synced(
            http,
            &clean_title,
            artist,
            &track.album,
            track.duration_secs
        ),
        providers::fetch_ttml_synced(
            http,
            &clean_title,
            artist,
            &track.album,
            track.duration_secs
        ),
        query_lrclib(http, artist, &clean_title, track),
        providers::fetch_megalobiz_synced(http, &clean_title, artist, track.duration_secs),
        providers::fetch_kugou_synced(http, &clean_title, artist, track.duration_secs),
        providers::fetch_netease_synced(http, &clean_title, artist, track.duration_secs),
        providers::fetch_qqmusic_synced(http, &clean_title, artist, track.duration_secs),
    );

    let lrcred_synced = lrcred_raw.and_then(|lines| usable_synced_lyrics(lines, track));
    let unison_synced = unison_raw.and_then(|lines| usable_synced_lyrics(lines, track));
    let lrccx_synced = lrccx_raw.and_then(|lines| usable_synced_lyrics(lines, track));
    let better_synced = better_raw.and_then(|lines| usable_synced_lyrics(lines, track));
    let lyricsplus_synced = lyricsplus_raw.and_then(|lines| usable_synced_lyrics(lines, track));
    let ttml_synced = ttml_raw.and_then(|lines| usable_synced_lyrics(lines, track));
    let (lrc_synced, lrc_plain) = match lrclib_raw {
        Some((synced, plain)) => (
            synced.and_then(|lines| usable_synced_lyrics(lines, track)),
            plain.and_then(|lines| usable_plain_lyrics(lines, track)),
        ),
        None => (None, None),
    };
    let megalobiz_synced = megalobiz_raw.and_then(|lines| usable_synced_lyrics(lines, track));
    let kugou_synced = kugou_raw.and_then(|lines| usable_synced_lyrics(lines, track));
    let netease_synced = netease_raw.and_then(|lines| usable_synced_lyrics(lines, track));
    let qq_synced = qq_raw.and_then(|lines| usable_synced_lyrics(lines, track));

    // Strict priority win only for metadata+duration/videoId-verified rich sources (`lrc.red` ISRC,
    // Unison community sync, LrcAPI TTML, and binimum TTML); BetterLyrics and LyricsPlus compete via
    // `score_synced_lyrics` so an unverified fuzzy match cannot override exact-duration timings.
    for lines in [
        lrcred_synced.as_ref(),
        unison_synced.as_ref(),
        lrccx_synced.as_ref(),
        ttml_synced.as_ref(),
    ]
    .into_iter()
    .flatten()
    {
        if has_rich_timing(lines) {
            if track.duration_secs.is_some() || lines.len() >= 8 {
                save_lrc(&lrc_path, lines, paths, cache_limit_bytes).await;
                persist_lyrics(cache_db, track, Some(lines), None, "FOUND").await;
            }
            return LyricsState::Synced(lines.clone());
        }
    }

    let mut candidates: Vec<(i64, Vec<LyricLine>)> = Vec::new();
    for (bonus, maybe_lines) in [
        (100i64, lrcred_synced),
        (92i64, unison_synced),
        (88i64, lrccx_synced),
        (85i64, ttml_synced),
        (75i64, lrc_synced),
        (68i64, lyricsplus_synced),
        (62i64, megalobiz_synced),
        (55i64, better_synced),
        (30i64, kugou_synced),
        (28i64, netease_synced),
        (20i64, qq_synced),
    ] {
        if let Some(lines) = maybe_lines {
            let score = score_synced_lyrics(&lines, track, bonus);
            candidates.push((score, lines));
        }
    }

    if let Some((best_score, best_lines)) = candidates.into_iter().max_by_key(|(score, _)| *score) {
        if let Some(cached_lines) = cached_synced_fallback {
            let cached_score = score_synced_lyrics(&cached_lines, track, 25);
            if cached_score > best_score && !has_rich_timing(&best_lines) {
                mark_word_upgrade_checked(&cache_key, &check_path, cache_limit_bytes).await;
                persist_lyrics(cache_db, track, Some(&cached_lines), None, "FOUND").await;
                return LyricsState::Synced(cached_lines);
            }
        }
        if !has_rich_timing(&best_lines) {
            mark_word_upgrade_checked(&cache_key, &check_path, cache_limit_bytes).await;
        }
        if track.duration_secs.is_some() || best_lines.len() >= 8 {
            save_lrc(&lrc_path, &best_lines, paths, cache_limit_bytes).await;
            persist_lyrics(cache_db, track, Some(&best_lines), None, "FOUND").await;
        }
        return LyricsState::Synced(best_lines);
    }

    if let Some(lines) = cached_synced_fallback {
        mark_word_upgrade_checked(&cache_key, &check_path, cache_limit_bytes).await;
        persist_lyrics(cache_db, track, Some(&lines), None, "FOUND").await;
        return LyricsState::Synced(lines);
    }

    // LRCLIB plain lyrics remain useful when no synchronized version exists.
    if let Some(plain) = lrc_plain {
        mark_word_upgrade_checked(&cache_key, &check_path, cache_limit_bytes).await;
        save_text(&txt_path, &plain.join("\n"), paths, cache_limit_bytes).await;
        persist_lyrics(cache_db, track, None, Some(&plain), "FOUND").await;
        return LyricsState::Plain(plain);
    }

    // YTM native or Genius plain fallback.
    if is_ytm {
        if let Some(raw_text) = ytm.fetch_native_lyrics(&track.id).await {
            if let Some(lines) =
                usable_plain_lyrics(raw_text.lines().map(|line| line.trim().to_string()), track)
            {
                mark_word_upgrade_checked(&cache_key, &check_path, cache_limit_bytes).await;
                save_text(&txt_path, &lines.join("\n"), paths, cache_limit_bytes).await;
                persist_lyrics(cache_db, track, None, Some(&lines), "FOUND").await;
                return LyricsState::Plain(lines);
            }
        }
        if let Some(plain) = cached_plain_fallback {
            mark_word_upgrade_checked(&cache_key, &check_path, cache_limit_bytes).await;
            return LyricsState::Plain(plain);
        }
        persist_lyrics(cache_db, track, None, None, "NOT_FOUND").await;
    } else if let Some((lines, from_genius)) = select_non_ytm_plain_fallback(
        providers::fetch_genius_lyrics(http, &clean_title, artist).await,
        cached_plain_fallback,
        track,
    ) {
        mark_word_upgrade_checked(&cache_key, &check_path, cache_limit_bytes).await;
        if from_genius {
            save_text(&txt_path, &lines.join("\n"), paths, cache_limit_bytes).await;
            persist_lyrics(cache_db, track, None, Some(&lines), "FOUND").await;
        }
        return LyricsState::Plain(lines);
    } else {
        persist_lyrics(cache_db, track, None, None, "NOT_FOUND").await;
    }

    LyricsState::NotFound
}

const MULTI_PROVIDER_TIMEOUT: Duration = Duration::from_secs(4);

/// Queries ALL lyrics providers in parallel and returns every usable result sorted best-first
/// (`WordSynced` -> `LineSynced` -> `Plain`).
pub async fn fetch_all_lyrics_providers(
    http: &Client,
    ytm: &YtMusicClient,
    track: &Track,
    cache_db: Option<&CacheDb>,
    paths: &CorePaths,
    cache_limit_bytes: u64,
) -> Vec<LyricsProviderResult> {
    fetch_all_lyrics_providers_with_extensions(
        http,
        ytm,
        track,
        cache_db,
        paths,
        cache_limit_bytes,
        None,
    )
    .await
}

/// Queries ALL lyrics providers (plus enabled lyrics extensions) in parallel and returns every
/// usable result sorted best-first (`WordSynced` -> `LineSynced` -> `Plain`).
///
/// The best result is persisted into SQLite enrichment and on-disk `.lrc`/`.txt` caches; if all
/// live providers return empty (e.g. offline), falls back to any valid cached lyrics.
pub async fn fetch_all_lyrics_providers_with_extensions(
    http: &Client,
    ytm: &YtMusicClient,
    track: &Track,
    cache_db: Option<&CacheDb>,
    paths: &CorePaths,
    cache_limit_bytes: u64,
    extensions: Option<&crate::extensions::ExtensionManager>,
) -> Vec<LyricsProviderResult> {
    fetch_all_lyrics_providers_with_options(
        http,
        ytm,
        track,
        cache_db,
        paths,
        cache_limit_bytes,
        extensions,
        true,
    )
    .await
}

#[expect(
    clippy::too_many_arguments,
    reason = "multi-provider lyrics fanout takes http/ytm/cache/paths/extensions and YTM isolation flag"
)]
pub async fn fetch_all_lyrics_providers_with_options(
    http: &Client,
    ytm: &YtMusicClient,
    track: &Track,
    cache_db: Option<&CacheDb>,
    paths: &CorePaths,
    cache_limit_bytes: u64,
    extensions: Option<&crate::extensions::ExtensionManager>,
    allow_ytm_native: bool,
) -> Vec<LyricsProviderResult> {
    let clean_title = sanitize_title(&track.title);
    let clean_artist = sanitize_artist(&track.artist);
    let artist = clean_artist.as_str();
    let is_ytm = allow_ytm_native && should_query_ytm_native_lyrics(track);
    let (lrc_path, txt_path, _) = cache_paths(paths, artist, &clean_title, track.duration_secs);

    let ext_fut = async {
        let mgr = extensions?;
        let native_id = track
            .extension_parts()
            .map(|(_, id)| id)
            .or(Some(track.id.as_str()));
        tokio::time::timeout(
            MULTI_PROVIDER_TIMEOUT,
            mgr.fetch_lyrics(
                &track.title,
                &track.artist,
                &track.album,
                track.duration_secs,
                native_id,
            ),
        )
        .await
        .ok()
        .flatten()
    };

    let ytm_fut = async {
        if !is_ytm {
            return None;
        }
        tokio::time::timeout(Duration::from_secs(5), ytm.fetch_native_lyrics(&track.id))
            .await
            .ok()
            .flatten()
    };

    let (
        ext_res,
        lrcred_raw,
        unison_raw,
        lrccx_raw,
        better_raw,
        lyricsplus_raw,
        ttml_raw,
        lrclib_raw,
        megalobiz_raw,
        kugou_raw,
        netease_raw,
        qq_raw,
        ytm_raw,
        genius_raw,
        lyricsovh_raw,
    ) = tokio::join!(
        ext_fut,
        async {
            tokio::time::timeout(
                MULTI_PROVIDER_TIMEOUT,
                providers::fetch_lrcred_synced(
                    http,
                    &clean_title,
                    artist,
                    &track.album,
                    track.duration_secs,
                ),
            )
            .await
            .ok()
            .flatten()
        },
        async {
            tokio::time::timeout(
                MULTI_PROVIDER_TIMEOUT,
                providers::fetch_unison_synced(
                    http,
                    is_ytm.then_some(track.id.as_str()),
                    &clean_title,
                    artist,
                    &track.album,
                    track.duration_secs,
                ),
            )
            .await
            .ok()
            .flatten()
        },
        async {
            tokio::time::timeout(
                MULTI_PROVIDER_TIMEOUT,
                providers::fetch_lrccx_synced(
                    http,
                    &clean_title,
                    artist,
                    &track.album,
                    track.duration_secs,
                ),
            )
            .await
            .ok()
            .flatten()
        },
        async {
            tokio::time::timeout(
                MULTI_PROVIDER_TIMEOUT,
                providers::fetch_betterlyrics_synced(
                    http,
                    &clean_title,
                    artist,
                    &track.album,
                    track.duration_secs,
                ),
            )
            .await
            .ok()
            .flatten()
        },
        async {
            tokio::time::timeout(
                MULTI_PROVIDER_TIMEOUT,
                providers::fetch_lyricsplus_synced(
                    http,
                    &clean_title,
                    artist,
                    &track.album,
                    track.duration_secs,
                ),
            )
            .await
            .ok()
            .flatten()
        },
        async {
            tokio::time::timeout(
                MULTI_PROVIDER_TIMEOUT,
                providers::fetch_ttml_synced(
                    http,
                    &clean_title,
                    artist,
                    &track.album,
                    track.duration_secs,
                ),
            )
            .await
            .ok()
            .flatten()
        },
        async {
            tokio::time::timeout(
                MULTI_PROVIDER_TIMEOUT,
                query_lrclib(http, artist, &clean_title, track),
            )
            .await
            .ok()
            .flatten()
        },
        async {
            tokio::time::timeout(
                MULTI_PROVIDER_TIMEOUT,
                providers::fetch_megalobiz_synced(http, &clean_title, artist, track.duration_secs),
            )
            .await
            .ok()
            .flatten()
        },
        async {
            tokio::time::timeout(
                MULTI_PROVIDER_TIMEOUT,
                providers::fetch_kugou_synced(http, &clean_title, artist, track.duration_secs),
            )
            .await
            .ok()
            .flatten()
        },
        async {
            tokio::time::timeout(
                MULTI_PROVIDER_TIMEOUT,
                providers::fetch_netease_synced(http, &clean_title, artist, track.duration_secs),
            )
            .await
            .ok()
            .flatten()
        },
        async {
            tokio::time::timeout(
                MULTI_PROVIDER_TIMEOUT,
                providers::fetch_qqmusic_synced(http, &clean_title, artist, track.duration_secs),
            )
            .await
            .ok()
            .flatten()
        },
        ytm_fut,
        async {
            tokio::time::timeout(
                MULTI_PROVIDER_TIMEOUT,
                providers::fetch_genius_lyrics(http, &clean_title, artist),
            )
            .await
            .ok()
            .flatten()
        },
        async {
            tokio::time::timeout(
                Duration::from_secs(5),
                providers::fetch_lyricsovh_plain(http, &clean_title, artist),
            )
            .await
            .ok()
            .flatten()
        },
    );

    let mut results = Vec::new();

    if let Some(ext_state) = ext_res {
        match ext_state {
            LyricsState::Synced(lines) => {
                if let Some(usable) = usable_synced_lyrics(lines, track) {
                    results.push(make_synced_provider_result(
                        "extension",
                        "Extension",
                        usable,
                        track,
                        110,
                    ));
                }
            }
            LyricsState::Plain(lines) => {
                if let Some(usable) = usable_plain_lyrics(lines, track) {
                    results.push(make_plain_provider_result(
                        "extension",
                        "Extension",
                        usable,
                        45,
                    ));
                }
            }
            LyricsState::Idle | LyricsState::Loading | LyricsState::NotFound => {}
        }
    }

    for (id, name, bonus, raw_lines) in [
        ("lrcred", "lrc.red", 100i64, lrcred_raw),
        ("unison", "Unison", 92i64, unison_raw),
        ("lrccx", "LrcAPI", 88i64, lrccx_raw),
        ("ttml", "TTML", 85i64, ttml_raw),
        ("lyricsplus", "LyricsPlus", 68i64, lyricsplus_raw),
        ("megalobiz", "Megalobiz", 62i64, megalobiz_raw),
        ("betterlyrics", "BetterLyrics", 55i64, better_raw),
        ("kugou", "KuGou", 30i64, kugou_raw),
        ("netease", "NetEase", 28i64, netease_raw),
        ("qqmusic", "QQ Music", 20i64, qq_raw),
    ] {
        if let Some(usable) = raw_lines.and_then(|lines| usable_synced_lyrics(lines, track)) {
            results.push(make_synced_provider_result(id, name, usable, track, bonus));
        }
    }

    if let Some((lrc_synced_raw, lrc_plain_raw)) = lrclib_raw {
        if let Some(usable) = lrc_synced_raw.and_then(|lines| usable_synced_lyrics(lines, track)) {
            results.push(make_synced_provider_result(
                "lrclib", "LRCLIB", usable, track, 75,
            ));
        } else if let Some(usable) =
            lrc_plain_raw.and_then(|lines| usable_plain_lyrics(lines, track))
        {
            results.push(make_plain_provider_result("lrclib", "LRCLIB", usable, 35));
        }
    }

    if let Some(usable) = ytm_raw.and_then(|raw_text| {
        usable_plain_lyrics(raw_text.lines().map(|line| line.trim().to_string()), track)
    }) {
        results.push(make_plain_provider_result(
            "ytmusic",
            "YouTube Music",
            usable,
            40,
        ));
    }

    if let Some(usable) = genius_raw.and_then(|lines| usable_plain_lyrics(lines, track)) {
        results.push(make_plain_provider_result("genius", "Genius", usable, 30));
    }

    if let Some(usable) = lyricsovh_raw.and_then(|lines| usable_plain_lyrics(lines, track)) {
        results.push(make_plain_provider_result(
            "lyricsovh",
            "Lyrics.ovh",
            usable,
            20,
        ));
    }

    sort_provider_results(&mut results);

    if let Some(best) = results.first() {
        match best.sync_kind {
            LyricsSyncKind::WordSynced | LyricsSyncKind::LineSynced => {
                if track.duration_secs.is_some() || best.lines.len() >= 8 {
                    save_lrc(&lrc_path, &best.lines, paths, cache_limit_bytes).await;
                    persist_lyrics(cache_db, track, Some(&best.lines), None, "FOUND").await;
                }
            }
            LyricsSyncKind::Plain => {
                save_text(
                    &txt_path,
                    &best.plain_lyrics.join("\n"),
                    paths,
                    cache_limit_bytes,
                )
                .await;
                persist_lyrics(cache_db, track, None, Some(&best.plain_lyrics), "FOUND").await;
            }
        }
        return results;
    }

    // Offline fallback: return cached SQLite enrichment or disk cache if all live providers failed.
    if let Some(cached) =
        load_cached_provider_fallback(track, cache_db, &lrc_path, &txt_path, cache_limit_bytes)
            .await
    {
        results.push(cached);
    }
    results
}

fn make_synced_provider_result(
    provider_id: &str,
    provider_name: &str,
    lines: Vec<LyricLine>,
    track: &Track,
    source_bonus: i64,
) -> LyricsProviderResult {
    let is_word_synced = lines.iter().any(|l| !l.words.is_empty());
    let sync_kind = if is_word_synced {
        LyricsSyncKind::WordSynced
    } else {
        LyricsSyncKind::LineSynced
    };
    let score = score_synced_lyrics(&lines, track, source_bonus);
    let plain_lyrics = lines.iter().map(|l| l.text.clone()).collect();
    LyricsProviderResult {
        provider_id: provider_id.to_string(),
        provider_name: provider_name.to_string(),
        sync_kind,
        lines,
        plain_lyrics,
        score,
    }
}

fn make_plain_provider_result(
    provider_id: &str,
    provider_name: &str,
    plain_lyrics: Vec<String>,
    score: i64,
) -> LyricsProviderResult {
    LyricsProviderResult {
        provider_id: provider_id.to_string(),
        provider_name: provider_name.to_string(),
        sync_kind: LyricsSyncKind::Plain,
        lines: Vec::new(),
        plain_lyrics,
        score,
    }
}

pub(crate) fn sort_provider_results(results: &mut [LyricsProviderResult]) {
    results.sort_by(|a, b| {
        b.sync_kind
            .cmp(&a.sync_kind)
            .then_with(|| b.score.cmp(&a.score))
            .then_with(|| a.provider_id.cmp(&b.provider_id))
    });
}

async fn load_cached_provider_fallback(
    track: &Track,
    cache_db: Option<&CacheDb>,
    lrc_path: &Path,
    txt_path: &Path,
    cache_limit_bytes: u64,
) -> Option<LyricsProviderResult> {
    if let Some(db) = cache_db.cloned() {
        let track_id = track.id.clone();
        if let Ok(Some(metadata)) =
            tokio::task::spawn_blocking(move || db.get_track_enrichment(&track_id)).await
        {
            if metadata.lyrics_status == "FOUND" {
                if let Some(synced) = metadata.synced_lyrics.as_deref() {
                    if let Some(parsed) = usable_synced_lyrics(parse_lrc(synced), track) {
                        return Some(make_synced_provider_result(
                            "cache", "Cached", parsed, track, 25,
                        ));
                    }
                }
                if let Some(plain) = metadata.plain_lyrics.as_deref() {
                    if let Some(lines) =
                        usable_plain_lyrics(plain.lines().map(str::to_string), track)
                    {
                        return Some(make_plain_provider_result("cache", "Cached", lines, 10));
                    }
                }
            }
        }
    }
    if cache_limit_bytes > 0 {
        if let Ok(cached) = tokio::fs::read_to_string(lrc_path).await {
            if let Some(parsed) = usable_synced_lyrics(parse_lrc(&cached), track) {
                return Some(make_synced_provider_result(
                    "cache", "Cached", parsed, track, 25,
                ));
            }
        }
        if let Ok(cached_txt) = tokio::fs::read_to_string(txt_path).await {
            if let Some(lines) = usable_plain_lyrics(cached_txt.lines().map(str::to_string), track)
            {
                return Some(make_plain_provider_result("cache", "Cached", lines, 10));
            }
        }
    }
    None
}

fn select_non_ytm_plain_fallback(
    genius_lines: Option<Vec<String>>,
    cached_plain_fallback: Option<Vec<String>>,
    track: &Track,
) -> Option<(Vec<String>, bool)> {
    if let Some(lines) = genius_lines.and_then(|raw| usable_plain_lyrics(raw, track)) {
        return Some((lines, true));
    }
    cached_plain_fallback.map(|plain| (plain, false))
}

/// Scores synced lyric candidates deterministically by word-timing density, dual-voice lines,
/// duration coverage, line-count sanity, and source priority bonus.
pub fn score_synced_lyrics(lines: &[LyricLine], track: &Track, source_bonus: i64) -> i64 {
    if lines.is_empty() {
        return i64::MIN / 2;
    }
    let mut score = source_bonus;
    let worded_count = lines.iter().filter(|l| !l.words.is_empty()).count();
    if worded_count >= lines.len() / 3 {
        score += 300;
    }
    if lines.iter().any(|l| l.voice == LyricVoice::Counter) {
        score += 80;
    }
    if let Some(dur) = track.duration_secs.filter(|&d| d > 0) {
        let dur_f = dur as f64;
        let last_ts = lines.last().map(|l| l.time_secs).unwrap_or(0.0);
        if last_ts >= dur_f * 0.65 && last_ts <= dur_f + 3.0 {
            score += 120;
        } else if last_ts < dur_f * 0.45 {
            score -= 150;
        }
    }
    if (8..=160).contains(&lines.len()) {
        score += 50;
    }
    score
}

async fn query_lrclib(
    http: &Client,
    artist: &str,
    clean_title: &str,
    track: &Track,
) -> Option<LrclibParsed> {
    if crate::http::check_host_cooldown("lrclib.net").is_some() {
        return None;
    }
    let mut get_fallback: Option<LrclibParsed> = None;
    if !artist.is_empty() && !clean_title.is_empty() {
        let mut req = http
            .get("https://lrclib.net/api/get")
            .header("User-Agent", crate::SONATA_REPO_USER_AGENT)
            .query(&[("artist_name", artist), ("track_name", clean_title)])
            .timeout(Duration::from_secs(4));
        if !track.album.is_empty() {
            req = req.query(&[("album_name", track.album.as_str())]);
        }
        if let Some(dur) = track.duration_secs {
            req = req.query(&[("duration", dur.to_string().as_str())]);
        }
        if let Ok(resp) = req.send().await {
            if matches!(resp.status().as_u16(), 429 | 503) {
                let cooldown = crate::http::parse_retry_after(resp.headers())
                    .unwrap_or(Duration::from_secs(15));
                crate::http::record_host_cooldown("lrclib.net", cooldown);
                return None;
            }
            if resp.status().is_success() {
                if let Ok(val) = crate::providers::read_response_json_limited::<Value>(
                    resp,
                    MAX_LRCLIB_JSON_BYTES,
                    "lrclib",
                )
                .await
                {
                    let dur_ok = match (
                        track.duration_secs,
                        val.get("duration")
                            .and_then(|v| v.as_f64())
                            .map(|d| d.round() as u64)
                            .filter(|&d| d > 0),
                    ) {
                        (Some(target), Some(cand)) => target.abs_diff(cand) <= 7,
                        _ => true,
                    };
                    if dur_ok {
                        let parsed = parse_lrclib_item(&val);
                        if parsed
                            .0
                            .as_deref()
                            .is_some_and(|lines| lines.iter().any(|l| !l.words.is_empty()))
                        {
                            return Some(parsed);
                        }
                        if parsed.0.is_some() || parsed.1.is_some() {
                            get_fallback = Some(parsed);
                        }
                    }
                }
            }
        }
    }

    let q = if artist.is_empty() || artist == "Unknown Artist" {
        clean_title.to_string()
    } else {
        format!("{artist} {clean_title}")
    };
    let search_parsed = match http
        .get("https://lrclib.net/api/search")
        .header("User-Agent", crate::SONATA_REPO_USER_AGENT)
        .query(&[("q", q.as_str())])
        .timeout(Duration::from_secs(4))
        .send()
        .await
    {
        Ok(resp) if matches!(resp.status().as_u16(), 429 | 503) => {
            let cooldown =
                crate::http::parse_retry_after(resp.headers()).unwrap_or(Duration::from_secs(15));
            crate::http::record_host_cooldown("lrclib.net", cooldown);
            None
        }
        Ok(resp) if resp.status().is_success() => crate::providers::read_response_json_limited::<
            Vec<Value>,
        >(resp, MAX_LRCLIB_JSON_BYTES, "lrclib")
        .await
        .ok()
        .and_then(|arr| pick_best_lrclib_result(&arr, clean_title, artist, track.duration_secs)),
        _ => None,
    };

    match (get_fallback, search_parsed) {
        (Some(g), Some(s)) => {
            let s_has_words =
                s.0.as_deref()
                    .is_some_and(|lines| lines.iter().any(|l| !l.words.is_empty()));
            if s_has_words || g.0.is_none() {
                Some(s)
            } else {
                Some(g)
            }
        }
        (None, Some(s)) => Some(s),
        (Some(g), None) => Some(g),
        (None, None) => None,
    }
}

async fn persist_lyrics(
    cache_db: Option<&CacheDb>,
    track: &Track,
    synced: Option<&[LyricLine]>,
    plain: Option<&[String]>,
    status: &str,
) {
    let Some(cache_db) = cache_db.cloned() else {
        return;
    };
    let track_id = track.id.clone();
    let synced_lrc = synced.map(format_lrc);
    let plain_text = plain.map(|lines| lines.join("\n"));
    let status = status.to_string();
    let updated_at = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|duration| duration.as_secs().min(i64::MAX as u64) as i64)
        .unwrap_or(0);
    let _ = tokio::task::spawn_blocking(move || {
        cache_db.set_track_lyrics(
            &track_id,
            synced_lrc.as_deref(),
            plain_text.as_deref(),
            &status,
            updated_at,
        );
    })
    .await;
}

fn now_secs() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|duration| duration.as_secs())
        .unwrap_or(0)
}

fn lrclib_item_matches(
    item: &Value,
    req_title: &str,
    req_artist: &str,
    req_dur: Option<u64>,
) -> bool {
    let cand_title = item.get("trackName").and_then(|v| v.as_str()).unwrap_or("");
    let cand_artist = item
        .get("artistName")
        .and_then(|v| v.as_str())
        .unwrap_or("");
    let cand_dur = item
        .get("duration")
        .and_then(|v| v.as_f64())
        .map(|d| d.round() as u64);
    lyrics_candidate_matches(
        req_title,
        req_artist,
        req_dur,
        cand_title,
        cand_artist,
        cand_dur,
    )
}

fn lrclib_duration_diff(item: &Value, req_dur: Option<u64>) -> u64 {
    let Some(target) = req_dur else {
        return 0;
    };
    let Some(cand_dur) = item
        .get("duration")
        .and_then(|v| v.as_f64())
        .map(|d| d.round() as u64)
        .filter(|&d| d > 0)
    else {
        return 50;
    };
    target.abs_diff(cand_dur)
}

fn pick_best_lrclib_result(
    arr: &[Value],
    req_title: &str,
    req_artist: &str,
    req_dur: Option<u64>,
) -> Option<LrclibParsed> {
    let mut synced_best: Option<(bool, u64, LrclibParsed)> = None;
    let mut plain_best: Option<(u64, LrclibParsed)> = None;
    for item in arr {
        if !lrclib_item_matches(item, req_title, req_artist, req_dur) {
            continue;
        }
        let diff = lrclib_duration_diff(item, req_dur);
        let parsed = parse_lrclib_item(item);
        if let Some(ref lines) = parsed.0 {
            let worded = lines.iter().any(|l| !l.words.is_empty());
            let replace = synced_best
                .as_ref()
                .is_none_or(|(best_worded, best_diff, _)| {
                    (worded && !*best_worded) || (worded == *best_worded && diff < *best_diff)
                });
            if replace {
                synced_best = Some((worded, diff, parsed));
            }
        } else if parsed.1.is_some() {
            let replace = plain_best
                .as_ref()
                .is_none_or(|(best_diff, _)| diff < *best_diff);
            if replace {
                plain_best = Some((diff, parsed));
            }
        }
    }
    synced_best
        .map(|(_, _, parsed)| parsed)
        .or_else(|| plain_best.map(|(_, parsed)| parsed))
}

fn parse_lrclib_item(item: &Value) -> LrclibParsed {
    let synced = item
        .get("syncedLyrics")
        .and_then(|v| v.as_str())
        .filter(|s| !s.trim().is_empty())
        .map(parse_lrc)
        .filter(|v| !v.is_empty());
    let plain = item
        .get("plainLyrics")
        .and_then(|v| v.as_str())
        .filter(|s| !s.trim().is_empty())
        .map(|s| s.lines().map(str::to_string).collect());
    (synced, plain)
}

fn is_truncated_for_duration(lines: &[LyricLine], duration_secs: Option<u64>) -> bool {
    let Some(dur) = duration_secs.filter(|&d| d >= 90) else {
        return false;
    };
    let last_ts = lines
        .iter()
        .map(|l| {
            l.words
                .iter()
                .map(|w| w.end_secs.unwrap_or(w.start_secs))
                .fold(l.time_secs, f64::max)
        })
        .fold(0.0_f64, f64::max);
    lines.len() >= 4 && last_ts < (dur as f64) * 0.45
}

fn usable_synced_lyrics(lines: Vec<LyricLine>, track: &Track) -> Option<Vec<LyricLine>> {
    let total = lines.len();
    let filtered: Vec<_> = lines
        .into_iter()
        .enumerate()
        .filter(|(idx, line)| {
            if crate::lyrics::is_generic_credit_line(&line.text) {
                return false;
            }
            let in_header = *idx < 6 && line.time_secs <= 20.0;
            let in_outro = total >= 8 && *idx + 2 >= total;
            !((in_header || in_outro) && is_track_title_artist_header(&line.text, track))
        })
        .map(|(_, line)| line)
        .collect();
    let split = crate::lyrics::split_inline_background_vocals(filtered);
    (split.len() >= 2
        && crate::lyrics::has_advancing_timestamps(&split)
        && synced_lyrics_match_duration(&split, track.duration_secs)
        && !is_truncated_for_duration(&split, track.duration_secs))
    .then_some(split)
}

fn usable_plain_lyrics(
    lines: impl IntoIterator<Item = String>,
    track: &Track,
) -> Option<Vec<String>> {
    let raw: Vec<String> = lines
        .into_iter()
        .map(|line| line.trim().to_string())
        .filter(|line| !line.is_empty() && !crate::lyrics::is_generic_credit_line(line))
        .collect();
    let total = raw.len();
    let lines: Vec<String> = raw
        .into_iter()
        .enumerate()
        .filter(|(idx, line)| {
            let in_header_or_outro = *idx < 6 || *idx + 2 >= total;
            !(in_header_or_outro && is_track_title_artist_header(line, track))
        })
        .map(|(_, line)| line)
        .collect();
    (lines.len() >= 2).then_some(lines)
}

fn is_track_title_artist_header(line: &str, track: &Track) -> bool {
    let normalized = normalize_lyric_text(line);
    if normalized.is_empty() {
        return true;
    }
    let title = normalize_lyric_text(&sanitize_title(&track.title));
    let raw_title = normalize_lyric_text(&track.title);
    let artist = normalize_lyric_text(&track.artist);
    let clean_artist = normalize_lyric_text(&sanitize_artist(&track.artist));
    if (!title.is_empty() && normalized == title)
        || (!raw_title.is_empty() && normalized == raw_title)
        || (!artist.is_empty() && normalized == artist)
        || (!clean_artist.is_empty() && normalized == clean_artist)
    {
        return true;
    }

    let core_title = {
        let c = crate::lyrics::title_core(&track.title);
        if c.is_empty() {
            crate::lyrics::norm_words(&sanitize_title(&track.title))
        } else {
            c
        }
    };
    let core_words: Vec<&str> = core_title.split_whitespace().collect();
    let artists: Vec<String> = crate::lyrics::artist_names_set(&track.artist)
        .into_iter()
        .filter(|a| !a.is_empty() && a != "unknown artist")
        .collect();
    if core_words.is_empty() || artists.is_empty() {
        return false;
    }

    let line_norm = crate::lyrics::norm_words(line);
    let line_words: Vec<&str> = line_norm.split_whitespace().collect();
    if !core_words.iter().all(|w| line_words.contains(w)) {
        return false;
    }

    let mut max_matched_artist_words = 0usize;
    for a in &artists {
        let aw: Vec<&str> = a.split_whitespace().collect();
        if !aw.is_empty() && aw.iter().all(|w| line_words.contains(w)) {
            max_matched_artist_words = max_matched_artist_words.max(aw.len());
        }
    }
    if max_matched_artist_words == 0 {
        return false;
    }

    line_words.len() <= core_words.len() + max_matched_artist_words + 4
}

#[cfg(test)]
fn is_metadata_line(line: &str, track: &Track) -> bool {
    crate::lyrics::is_generic_credit_line(line) || is_track_title_artist_header(line, track)
}

fn normalize_lyric_text(value: &str) -> String {
    crate::lyrics::norm_words(value)
}

async fn save_lrc(path: &Path, lines: &[LyricLine], paths: &CorePaths, cache_limit_bytes: u64) {
    if cache_limit_bytes == 0 {
        return;
    }
    let body = format!("{}\n", format_lrc(lines));
    save_text(path, &body, paths, cache_limit_bytes).await;
}

async fn save_text(path: &Path, text: &str, paths: &CorePaths, cache_limit_bytes: u64) {
    if cache_limit_bytes == 0 {
        return;
    }
    let path_owned = path.to_path_buf();
    let bytes = text.as_bytes().to_vec();
    let written =
        tokio::task::spawn_blocking(move || crate::auth::write_private_file(&path_owned, &bytes))
            .await;
    if matches!(written, Ok(Ok(()))) {
        prune_media_cache_async(paths.clone(), cache_limit_bytes).await;
    }
}

fn cache_paths(
    paths: &CorePaths,
    artist: &str,
    title: &str,
    duration_secs: Option<u64>,
) -> (PathBuf, PathBuf, PathBuf) {
    let mut hasher = Sha1::new();
    let bucket = duration_secs
        .filter(|&d| d > 0)
        .map(|d| (d / 4).to_string())
        .unwrap_or_else(|| "any".to_string());
    hasher.update(
        format!("{artist}::{title}::{bucket}")
            .to_lowercase()
            .as_bytes(),
    );
    let hex: String = hasher
        .finalize()
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect();
    let dir = paths.lyrics_cache_dir();
    (
        dir.join(format!("{hex}.lrc")),
        dir.join(format!("{hex}.txt")),
        dir.join(format!("{hex}.wordcheck2")),
    )
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn rejects_unrelated_lrclib_candidates() {
        let arr = vec![
            json!({
                "trackName": "Ikraar Karoon",
                "artistName": "Other Singer",
                "duration": 210.0,
                "syncedLyrics": "[00:01.00] Hindi lyrics"
            }),
            json!({
                "trackName": "Black",
                "artistName": "GAZIROVKA",
                "duration": 166.0,
                "syncedLyrics": "[00:05.00] Мои глаза голодные"
            }),
        ];
        let picked = pick_best_lrclib_result(&arr, "Black", "GAZIROVKA", Some(166))
            .expect("matching track selected");
        let lines = picked.0.expect("synced lyrics");
        assert_eq!(lines[0].text, "Мои глаза голодные");

        let none = pick_best_lrclib_result(&arr[..1], "Black", "GAZIROVKA", Some(166));
        assert!(none.is_none());
    }

    #[test]
    fn rejects_credit_and_track_metadata_from_synced_lyrics() {
        let track = Track {
            id: "track".into(),
            title: "The Emptiness Machine".into(),
            artist: "Linkin Park".into(),
            album: String::new(),
            duration_secs: None,
            thumbnail_url: None,
            source: ProviderSource::YouTubeMusic,
            audio_badge: None,
            set_video_id: None,
            liked: false,
            album_id: None,
            is_explicit: false,
        };
        let lyrics = parse_lrc(
            "[00:01.00] Lyrics by: Someone\n[00:03.00] Linkin Park\n[00:05.00] The Emptiness Machine\n[00:07.00] Real line",
        );
        assert!(usable_synced_lyrics(lyrics, &track).is_none());
    }

    #[test]
    fn scores_word_synced_duet_full_coverage_above_truncated_line_only() {
        use crate::lyrics::LyricWord;

        let track = Track {
            id: "t1".into(),
            title: "Duet".into(),
            artist: "Artists".into(),
            album: String::new(),
            duration_secs: Some(180),
            thumbnail_url: None,
            source: ProviderSource::YouTubeMusic,
            audio_badge: None,
            set_video_id: None,
            liked: false,
            album_id: None,
            is_explicit: false,
        };

        let rich_lines: Vec<LyricLine> = (0..12)
            .map(|i| LyricLine {
                time_secs: 10.0 + i as f64 * 14.0, // ends at 164s (within [117, 183])
                text: format!("Line {i}"),
                words: vec![LyricWord {
                    start_secs: 10.0 + i as f64 * 14.0,
                    end_secs: Some(11.0 + i as f64 * 14.0),
                    text: format!("Line {i}"),
                }],
                voice: if i % 2 == 1 {
                    LyricVoice::Counter
                } else {
                    LyricVoice::Lead
                },
            })
            .collect();

        let truncated_line_only: Vec<LyricLine> = (0..4)
            .map(|i| LyricLine::new(5.0 + i as f64 * 10.0, format!("Short {i}"))) // ends at 35s (< 81s)
            .collect();

        let rich_score = score_synced_lyrics(&rich_lines, &track, 40);
        let short_score = score_synced_lyrics(&truncated_line_only, &track, 35);
        assert_eq!(rich_score, 40 + 300 + 80 + 120 + 50);
        assert_eq!(short_score, 35 - 150);
        assert!(rich_score > short_score);
    }

    #[tokio::test]
    async fn shared_session_checked_cache_and_save_text_and_ytm_exclusion() {
        let nanos = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0);
        let root = std::env::temp_dir().join(format!(
            "sonata_lrclib_test_{}_{}",
            std::process::id(),
            nanos
        ));
        let paths = CorePaths::for_app_roots(&root, &root);

        let key = format!("test-artist-{nanos}::test-title");
        let missing_check = root.join("nonexistent_check.wordcheck2");
        assert!(!word_upgrade_checked(&key, &missing_check).await);
        mark_word_upgrade_checked(&key, &missing_check, 0).await;
        assert!(word_upgrade_checked(&key, &missing_check).await);

        let mut bounded = SessionCheckedCache::default();
        for i in 0..(MAX_SESSION_CHECKED_ENTRIES + 5) {
            bounded.insert(format!("k_{i}"));
        }
        assert_eq!(bounded.entries.len(), MAX_SESSION_CHECKED_ENTRIES);
        assert!(!bounded.contains("k_0"));
        assert!(bounded.contains(&format!("k_{}", MAX_SESSION_CHECKED_ENTRIES + 4)));

        let txt_path = paths.lyrics_cache_dir().join("nested.txt");
        save_text(&txt_path, "Line one\nLine two", &paths, 1024 * 1024).await;
        let saved = tokio::fs::read_to_string(&txt_path)
            .await
            .expect("txt saved with parent dir created");
        assert_eq!(saved, "Line one\nLine two");

        let make_track = |id: &str, source: ProviderSource| Track {
            id: id.to_string(),
            title: "Song".to_string(),
            artist: "Artist".to_string(),
            album: String::new(),
            duration_secs: None,
            thumbnail_url: None,
            source,
            audio_badge: None,
            set_video_id: None,
            liked: false,
            album_id: None,
            is_explicit: false,
        };
        assert!(should_query_ytm_native_lyrics(&make_track(
            "dQw4w9WgXcQ",
            ProviderSource::YouTubeMusic
        )));
        assert!(!should_query_ytm_native_lyrics(&make_track(
            "local:%2Fmusic%2Fsong.flac",
            ProviderSource::YouTubeMusic
        )));
        assert!(!should_query_ytm_native_lyrics(&make_track(
            "webdav:dav-1:/song.flac",
            ProviderSource::YouTubeMusic
        )));
        assert!(!should_query_ytm_native_lyrics(&make_track(
            "smb:nas-1:song.flac",
            ProviderSource::YouTubeMusic
        )));
        assert!(!should_query_ytm_native_lyrics(&make_track(
            "jiosaavn:123",
            ProviderSource::YouTubeMusic
        )));

        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn non_ytm_plain_fallback_uses_cached_plain_when_genius_is_unusable_or_missing() {
        let track = Track {
            id: "local:%2Fmusic%2Ftest-track-1.flac".into(),
            title: "Test Song".into(),
            artist: "Test Artist".into(),
            album: String::new(),
            duration_secs: Some(180),
            thumbnail_url: None,
            source: ProviderSource::YouTubeMusic,
            audio_badge: None,
            set_video_id: None,
            liked: false,
            album_id: None,
            is_explicit: false,
        };
        let cached = vec![
            "First cached lyric line".to_string(),
            "Second cached lyric line".to_string(),
            "Third cached lyric line".to_string(),
        ];

        // Unusable Genius output (metadata/credits only) must fall back to cached plain lyrics.
        let unusable_genius = Some(vec![
            "Lyrics by: Test Writer".to_string(),
            "Test Artist".to_string(),
            "Test Song".to_string(),
        ]);
        let resolved = select_non_ytm_plain_fallback(unusable_genius, Some(cached.clone()), &track);
        assert_eq!(resolved, Some((cached.clone(), false)));

        // Missing Genius output must also fall back to cached plain lyrics.
        let resolved_none = select_non_ytm_plain_fallback(None, Some(cached.clone()), &track);
        assert_eq!(resolved_none, Some((cached.clone(), false)));

        // Usable Genius output takes precedence and marks itself for disk persistence.
        let usable_genius = vec![
            "Fresh lyric line one".to_string(),
            "Fresh lyric line two".to_string(),
            "Fresh lyric line three".to_string(),
            "Fresh lyric line four".to_string(),
        ];
        let resolved_fresh =
            select_non_ytm_plain_fallback(Some(usable_genius.clone()), Some(cached), &track);
        assert_eq!(resolved_fresh, Some((usable_genius, true)));
    }

    #[test]
    fn strips_leading_artist_title_headers_and_cjk_credits_but_keeps_mid_song_chorus() {
        let track = Track {
            id: "test-track-header-1".into(),
            title: "Test Song".into(),
            artist: "Test Artist".into(),
            album: String::new(),
            duration_secs: Some(180),
            thumbnail_url: None,
            source: ProviderSource::YouTubeMusic,
            audio_badge: None,
            set_video_id: None,
            liked: false,
            album_id: None,
            is_explicit: false,
        };

        assert!(is_metadata_line("Test Artist - Test Song", &track));
        assert!(is_metadata_line("Test Song - Test Artist", &track));
        assert!(is_metadata_line("作词 : Test Writer", &track));
        assert!(!is_metadata_line("Artist of my heart", &track));

        let synced = parse_lrc(
            "[00:00.50] Test Artist - Test Song\n\
             [00:02.00] 作词 : Test Writer\n\
             [00:04.00] Synced by testuser\n\
             [00:12.00] First real verse line\n\
             [01:05.00] Test Song\n\
             [01:25.00] Second real verse line\n\
             [02:10.00] Final chorus line\n",
        );
        let cleaned = usable_synced_lyrics(synced, &track).expect("usable synced lyrics");
        let texts: Vec<&str> = cleaned.iter().map(|l| l.text.as_str()).collect();
        assert_eq!(
            texts,
            vec![
                "First real verse line",
                "Test Song",
                "Second real verse line",
                "Final chorus line",
            ]
        );
    }

    #[cfg(unix)]
    #[tokio::test]
    async fn save_text_creates_private_file_and_parent_directory() {
        use std::os::unix::fs::PermissionsExt as _;

        let unique = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0);
        let root = std::env::temp_dir().join(format!(
            "sonata-lrclib-priv-{}-{}",
            std::process::id(),
            unique
        ));
        let paths = CorePaths::new(root.clone(), root.clone());
        let target = root.join("lyrics").join("test-track.lrc");

        save_text(
            &target,
            "[00:01.00] Private test lyric\n",
            &paths,
            1024 * 1024,
        )
        .await;

        let dir_mode = std::fs::metadata(target.parent().unwrap())
            .expect("parent dir metadata")
            .permissions()
            .mode()
            & 0o777;
        let file_mode = std::fs::metadata(&target)
            .expect("lyrics file metadata")
            .permissions()
            .mode()
            & 0o777;
        assert_eq!(dir_mode, 0o700);
        assert_eq!(file_mode, 0o600);

        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn sorts_multi_provider_results_word_synced_then_line_synced_then_plain() {
        use crate::lyrics::LyricWord;

        let track = Track {
            id: "multi-1".into(),
            title: "Song".into(),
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
        };

        let word_lines: Vec<LyricLine> = (0..10)
            .map(|i| LyricLine {
                time_secs: 10.0 + i as f64 * 15.0,
                text: format!("Word line {i}"),
                words: vec![LyricWord {
                    start_secs: 10.0 + i as f64 * 15.0,
                    end_secs: Some(12.0 + i as f64 * 15.0),
                    text: format!("Word{i}"),
                }],
                voice: LyricVoice::Lead,
            })
            .collect();
        let line_synced: Vec<LyricLine> = (0..10)
            .map(|i| LyricLine::new(10.0 + i as f64 * 15.0, format!("Synced line {i}")))
            .collect();

        let mut results = vec![
            make_plain_provider_result("genius", "Genius", vec!["A".into(), "B".into()], 30),
            make_synced_provider_result("megalobiz", "Megalobiz", line_synced.clone(), &track, 62),
            make_synced_provider_result("lrclib", "LRCLIB", line_synced, &track, 75),
            make_synced_provider_result("lrccx", "LrcAPI", word_lines.clone(), &track, 88),
            make_synced_provider_result("lrcred", "lrc.red", word_lines, &track, 100),
            make_plain_provider_result(
                "ytmusic",
                "YouTube Music",
                vec!["A".into(), "B".into()],
                40,
            ),
        ];

        sort_provider_results(&mut results);
        let ids: Vec<&str> = results.iter().map(|r| r.provider_id.as_str()).collect();
        assert_eq!(
            ids,
            vec![
                "lrcred",
                "lrccx",
                "lrclib",
                "megalobiz",
                "ytmusic",
                "genius"
            ]
        );
        assert_eq!(results[0].sync_kind, LyricsSyncKind::WordSynced);
        assert_eq!(results[2].sync_kind, LyricsSyncKind::LineSynced);
        assert_eq!(results[4].sync_kind, LyricsSyncKind::Plain);
    }
}
