//! Adapter exposing `sonata_core::lyrics`'s full multi-provider synced lyrics lookup
//! (lrc.red v1/match/search, Unison, LRCLIB, Megalobiz, KuGou, NetEase, QQ Music, Genius,
//! Lyrics.ovh) as a native GPUI `music::LyricsProvider`.

use std::sync::Arc;
use std::time::Duration;

use anyhow::Result;
use async_trait::async_trait;
use music::{Lyrics, LyricsHit, LyricsLine, LyricsProvider, LyricsQuery, LyricsWord, Voice};
use reqwest::Client;
use sonata_core::cache::CacheDb;
use sonata_core::lyrics::{LyricLine, LyricVoice, LyricsSyncKind};
use sonata_core::paths::CorePaths;
use sonata_core::providers::ytmusic::YtMusicClient;
use sonata_core::providers::{ProviderSource, Track};

pub const CORE_LYRICS_SOURCE: &str = "Sonata Core";

pub struct SonataCoreLyrics {
    http: Client,
    ytm: YtMusicClient,
    paths: CorePaths,
    cache_db: Option<Arc<CacheDb>>,
}

impl SonataCoreLyrics {
    pub fn new(http: Client, paths: CorePaths, cache_db: Option<Arc<CacheDb>>) -> Self {
        let ytm = YtMusicClient::new(http.clone(), Default::default());
        Self {
            http,
            ytm,
            paths,
            cache_db,
        }
    }
}

fn duration_from_secs_f64(secs: f64) -> Duration {
    if secs.is_finite() && secs > 0.0 {
        Duration::from_secs_f64(secs)
    } else {
        Duration::ZERO
    }
}

fn convert_line(line: LyricLine) -> LyricsLine {
    let words = (!line.words.is_empty()).then(|| {
        line.words
            .into_iter()
            .map(|w| {
                let start = duration_from_secs_f64(w.start_secs);
                let end = w
                    .end_secs
                    .map(duration_from_secs_f64)
                    .filter(|d| *d >= start)
                    .unwrap_or_else(|| start + Duration::from_millis(350));
                LyricsWord {
                    start,
                    end,
                    text: w.text,
                }
            })
            .collect()
    });
    let voice = match line.voice {
        LyricVoice::Lead => Voice::Lead,
        LyricVoice::Counter => Voice::Counter,
    };
    LyricsLine {
        start: duration_from_secs_f64(line.time_secs),
        end: None,
        text: line.text,
        romanized: None,
        words,
        secondary: Vec::new(),
        voice,
    }
}

#[async_trait]
impl LyricsProvider for SonataCoreLyrics {
    fn name(&self) -> &'static str {
        CORE_LYRICS_SOURCE
    }

    async fn search(&self, query: &LyricsQuery) -> Result<Vec<LyricsHit>> {
        let track = Track {
            id: query
                .track
                .as_ref()
                .map(|t| t.id.clone())
                .unwrap_or_else(|| format!("gpui:{}:{}", query.artist, query.title)),
            title: query.title.clone(),
            artist: query.artist.clone(),
            album: query.album.clone().unwrap_or_default(),
            duration_secs: (query.duration.as_secs() > 0).then_some(query.duration.as_secs()),
            source: ProviderSource::YouTubeMusic,
            thumbnail_url: None,
            audio_badge: None,
            liked: false,
            set_video_id: None,
            album_id: None,
            is_explicit: false,
        };
        let results = sonata_core::lyrics::lrclib::fetch_all_lyrics_providers(
            &self.http,
            &self.ytm,
            &track,
            self.cache_db.as_deref(),
            &self.paths,
            64 * 1024 * 1024,
        )
        .await;
        let hits = results
            .into_iter()
            .filter_map(|res| {
                let (lyrics, trust) = match res.sync_kind {
                    LyricsSyncKind::WordSynced if !res.lines.is_empty() => {
                        let lines: Arc<[LyricsLine]> =
                            res.lines.into_iter().map(convert_line).collect();
                        (Lyrics::Synced { lines }, 210)
                    }
                    LyricsSyncKind::LineSynced if !res.lines.is_empty() => {
                        let lines: Arc<[LyricsLine]> =
                            res.lines.into_iter().map(convert_line).collect();
                        (Lyrics::Synced { lines }, 175)
                    }
                    LyricsSyncKind::Plain if !res.plain_lyrics.is_empty() => (
                        Lyrics::Plain {
                            text: res.plain_lyrics.join("\n"),
                            romanized: None,
                        },
                        90,
                    ),
                    _ => return None,
                };
                Some(LyricsHit {
                    source: CORE_LYRICS_SOURCE,
                    trust,
                    lyrics,
                    instrumental: false,
                    title: query.title.clone(),
                    artist: query.artist.clone(),
                    album: query.album.clone(),
                    duration: (query.duration.as_secs() > 0).then_some(query.duration),
                    writers: Vec::new(),
                    attribution: None,
                })
            })
            .collect();
        Ok(hits)
    }
}
