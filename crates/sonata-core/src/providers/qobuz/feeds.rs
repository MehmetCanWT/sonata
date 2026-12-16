//! Qobuz Home featured shelves, Explore genres, editorial radio playlists, and 100% Qobuz-native similar-artist radio.

use super::{
    extract_qobuz_image, format_qobuz_album_id, format_qobuz_artist_id, format_qobuz_genre_id,
    format_qobuz_playlist_id, parse_qobuz_track, qobuz_id_str, QobuzClient,
};
use crate::providers::catalog::{
    fill_mood_thumbnails_from_shelves, ExploreFeed, HomeCard, HomeCardKind, HomeShelf,
    MoodCategoryTile, MoodChip,
};
use crate::providers::{
    parse_qobuz_track_id, Track, QOBUZ_ARTIST_PREFIX, QOBUZ_ARTIST_RADIO_PREFIX, QOBUZ_GENRE_PREFIX,
};
use anyhow::Result;
use serde_json::Value;
use std::collections::{HashMap, HashSet};

const QOBUZ_GENRE_ACCENTS: [(u8, u8, u8); 8] = [
    (56, 142, 240),
    (171, 71, 188),
    (38, 166, 154),
    (255, 112, 67),
    (102, 187, 106),
    (236, 64, 122),
    (126, 87, 194),
    (255, 202, 40),
];

impl QobuzClient {
    /// Fetches Qobuz Home shelves (Top Tracks, Top Artists, Most Streamed, New Releases,
    /// Qobuz Curated Playlists, Ideal Discography).
    pub async fn fetch_home_feed(&self) -> Result<Vec<HomeShelf>> {
        let _ = self.require_session().await?;
        let q_new = [
            ("type", "new-releases".to_string()),
            ("limit", "20".to_string()),
        ];
        let q_ideal = [
            ("type", "ideal-discography".to_string()),
            ("limit", "20".to_string()),
        ];
        let q_streamed = [
            ("type", "most-streamed".to_string()),
            ("limit", "20".to_string()),
        ];
        let q_playlists = [
            ("type", "editor-picks".to_string()),
            ("limit", "20".to_string()),
        ];

        let (new_res, ideal_res, streamed_res, pl_res) = tokio::join!(
            self.get_json("album/getFeatured", &q_new),
            self.get_json("album/getFeatured", &q_ideal),
            self.get_json("album/getFeatured", &q_streamed),
            self.get_json("playlist/getFeatured", &q_playlists),
        );

        let streamed_val = streamed_res.ok();
        let pl_val = pl_res.ok();

        // Populate Top Tracks from the top featured Qobuz playlist so Qobuz Home has a real chart track shelf.
        let top_tracks: Vec<Track> = if let Some(ref pv) = pl_val {
            let first_pid = pv
                .pointer("/playlists/items/0/id")
                .or_else(|| pv.pointer("/items/0/id"))
                .and_then(qobuz_id_str);
            if let Some(pid) = first_pid {
                let q_pl = [
                    ("playlist_id", pid),
                    ("extra", "tracks".to_string()),
                    ("limit", "20".to_string()),
                ];
                tokio::time::timeout(
                    std::time::Duration::from_secs(4),
                    self.get_json("playlist/get", &q_pl),
                )
                .await
                .ok()
                .and_then(Result::ok)
                .map(|v| {
                    v.pointer("/tracks/items")
                        .and_then(Value::as_array)
                        .map(|arr| {
                            arr.iter()
                                .filter_map(|item| parse_qobuz_track(item, None))
                                .take(20)
                                .collect()
                        })
                        .unwrap_or_default()
                })
                .unwrap_or_default()
            } else {
                Vec::new()
            }
        } else {
            Vec::new()
        };

        let mut shelves = Vec::new();
        if !top_tracks.is_empty() {
            shelves.push(HomeShelf {
                title: "Top Tracks".to_string(),
                tracks: top_tracks,
                cards: Vec::new(),
            });
        }
        if let Some(ref v) = streamed_val {
            let top_artists = extract_qobuz_chart_artists(v, 12);
            if !top_artists.is_empty() {
                shelves.push(HomeShelf {
                    title: "Top Artists".to_string(),
                    tracks: Vec::new(),
                    cards: top_artists,
                });
            }
        }
        if let Ok(v) = new_res {
            let cards = parse_qobuz_album_cards(&v);
            if !cards.is_empty() {
                shelves.push(HomeShelf {
                    title: "New Releases".to_string(),
                    tracks: Vec::new(),
                    cards,
                });
            }
        }
        if let Some(ref v) = pl_val {
            let cards = parse_qobuz_playlist_cards(v);
            if !cards.is_empty() {
                shelves.push(HomeShelf {
                    title: "Qobuz Curated Playlists".to_string(),
                    tracks: Vec::new(),
                    cards,
                });
            }
        }
        if let Some(ref v) = streamed_val {
            let cards = parse_qobuz_album_cards(v);
            if !cards.is_empty() {
                shelves.push(HomeShelf {
                    title: "Most Streamed".to_string(),
                    tracks: Vec::new(),
                    cards,
                });
            }
        }
        if let Ok(v) = ideal_res {
            let cards = parse_qobuz_album_cards(&v);
            if !cards.is_empty() {
                shelves.push(HomeShelf {
                    title: "Ideal Discography".to_string(),
                    tracks: Vec::new(),
                    cards,
                });
            }
        }
        Ok(shelves)
    }

    /// Fetches Qobuz Explore shelves (Top Tracks, Top Artists, New Releases, Most Streamed,
    /// Qobuz Curated Playlists, Press Awards, Fresh Playlists) and top-level genres.
    pub async fn fetch_explore_feed(&self) -> Result<ExploreFeed> {
        let _ = self.require_session().await?;
        let q_new = [
            ("type", "new-releases".to_string()),
            ("limit", "20".to_string()),
        ];
        let q_streamed = [
            ("type", "most-streamed".to_string()),
            ("limit", "20".to_string()),
        ];
        let q_awards = [
            ("type", "press-awards".to_string()),
            ("limit", "20".to_string()),
        ];
        let q_picks = [
            ("type", "editor-picks".to_string()),
            ("limit", "20".to_string()),
        ];
        let q_recent = [
            ("type", "last-created".to_string()),
            ("limit", "20".to_string()),
        ];
        let (new_res, streamed_res, awards_res, picks_res, recent_res, genres_res) = tokio::join!(
            self.get_json("album/getFeatured", &q_new),
            self.get_json("album/getFeatured", &q_streamed),
            self.get_json("album/getFeatured", &q_awards),
            self.get_json("playlist/getFeatured", &q_picks),
            self.get_json("playlist/getFeatured", &q_recent),
            self.get_json("genre/list", &[]),
        );

        let streamed_val = streamed_res.ok();
        let picks_val = picks_res.ok();

        let top_tracks: Vec<Track> = if let Some(ref pv) = picks_val {
            let first_pid = pv
                .pointer("/playlists/items/0/id")
                .or_else(|| pv.pointer("/items/0/id"))
                .and_then(qobuz_id_str);
            if let Some(pid) = first_pid {
                let q_pl = [
                    ("playlist_id", pid),
                    ("extra", "tracks".to_string()),
                    ("limit", "20".to_string()),
                ];
                tokio::time::timeout(
                    std::time::Duration::from_secs(4),
                    self.get_json("playlist/get", &q_pl),
                )
                .await
                .ok()
                .and_then(Result::ok)
                .map(|v| {
                    v.pointer("/tracks/items")
                        .and_then(Value::as_array)
                        .map(|arr| {
                            arr.iter()
                                .filter_map(|item| parse_qobuz_track(item, None))
                                .take(20)
                                .collect()
                        })
                        .unwrap_or_default()
                })
                .unwrap_or_default()
            } else {
                Vec::new()
            }
        } else {
            Vec::new()
        };

        let mut shelves = Vec::new();
        if !top_tracks.is_empty() {
            shelves.push(HomeShelf {
                title: "Top Tracks".to_string(),
                tracks: top_tracks,
                cards: Vec::new(),
            });
        }
        if let Some(ref v) = streamed_val {
            let top_artists = extract_qobuz_chart_artists(v, 12);
            if !top_artists.is_empty() {
                shelves.push(HomeShelf {
                    title: "Top Artists".to_string(),
                    tracks: Vec::new(),
                    cards: top_artists,
                });
            }
        }
        if let Some(ref v) = picks_val {
            let cards = parse_qobuz_playlist_cards(v);
            if !cards.is_empty() {
                shelves.push(HomeShelf {
                    title: "Qobuz Curated Playlists".to_string(),
                    tracks: Vec::new(),
                    cards,
                });
            }
        }
        if let Ok(v) = new_res {
            let cards = parse_qobuz_album_cards(&v);
            if !cards.is_empty() {
                shelves.push(HomeShelf {
                    title: "New Releases".to_string(),
                    tracks: Vec::new(),
                    cards,
                });
            }
        }
        if let Some(ref v) = streamed_val {
            let cards = parse_qobuz_album_cards(v);
            if !cards.is_empty() {
                shelves.push(HomeShelf {
                    title: "Most Streamed".to_string(),
                    tracks: Vec::new(),
                    cards,
                });
            }
        }
        if let Ok(v) = awards_res {
            let cards = parse_qobuz_album_cards(&v);
            if !cards.is_empty() {
                shelves.push(HomeShelf {
                    title: "Press Awards".to_string(),
                    tracks: Vec::new(),
                    cards,
                });
            }
        }
        if let Ok(v) = recent_res {
            let cards = parse_qobuz_playlist_cards(&v);
            if !cards.is_empty() {
                shelves.push(HomeShelf {
                    title: "Fresh Playlists".to_string(),
                    tracks: Vec::new(),
                    cards,
                });
            }
        }
        let mut moods = genres_res
            .map(|v| parse_qobuz_genre_tiles(&v))
            .unwrap_or_default();
        fill_mood_thumbnails_from_shelves(&mut moods, &shelves);
        Ok(ExploreFeed { shelves, moods })
    }

    /// Fetches Qobuz genre filter chips for the Home mood bar.
    pub async fn fetch_home_mood_chips(&self) -> Result<Vec<MoodChip>> {
        let data = self.get_json("genre/list", &[]).await?;
        Ok(parse_qobuz_genre_tiles(&data)
            .into_iter()
            .take(12)
            .map(|tile| MoodChip {
                label: tile.title,
                params: tile.browse_id,
            })
            .collect())
    }

    /// Fetches Qobuz featured albums and playlists filtered by `qobuz:genre:<id>`.
    pub async fn fetch_mood_category(
        &self,
        browse_id: &str,
        params: &str,
    ) -> Result<Vec<HomeShelf>> {
        let genre_id = browse_id
            .trim()
            .strip_prefix(QOBUZ_GENRE_PREFIX)
            .or_else(|| params.trim().strip_prefix(QOBUZ_GENRE_PREFIX))
            .unwrap_or_else(|| browse_id.trim());
        if genre_id.is_empty() {
            return self.fetch_home_feed().await;
        }
        let q_albums = [
            ("type", "new-releases".to_string()),
            ("genre_id", genre_id.to_string()),
            ("limit", "20".to_string()),
        ];
        let q_playlists = [
            ("type", "editor-picks".to_string()),
            ("genre_id", genre_id.to_string()),
            ("limit", "20".to_string()),
        ];
        let (albums_res, playlists_res) = tokio::join!(
            self.get_json("album/getFeatured", &q_albums),
            self.get_json("playlist/getFeatured", &q_playlists),
        );
        let mut shelves = Vec::new();
        if let Ok(v) = albums_res {
            let cards = parse_qobuz_album_cards(&v);
            if !cards.is_empty() {
                shelves.push(HomeShelf {
                    title: "Featured Albums".to_string(),
                    tracks: Vec::new(),
                    cards,
                });
            }
        }
        if let Ok(v) = playlists_res {
            let cards = parse_qobuz_playlist_cards(&v);
            if !cards.is_empty() {
                shelves.push(HomeShelf {
                    title: "Genre Playlists".to_string(),
                    tracks: Vec::new(),
                    cards,
                });
            }
        }
        Ok(shelves)
    }

    /// Fetches Qobuz editorial stations, curated mixes, and popular radio playlists for the Radio & Mixes tab.
    pub async fn fetch_radio_mixes(&self) -> Result<Vec<HomeShelf>> {
        let _ = self.require_session().await?;
        let q_picks = [
            ("type", "editor-picks".to_string()),
            ("limit", "20".to_string()),
        ];
        let q_recent = [
            ("type", "last-created".to_string()),
            ("limit", "20".to_string()),
        ];
        let q_streamed = [
            ("type", "most-streamed".to_string()),
            ("limit", "20".to_string()),
        ];
        let (picks_res, recent_res, streamed_res) = tokio::join!(
            self.get_json("playlist/getFeatured", &q_picks),
            self.get_json("playlist/getFeatured", &q_recent),
            self.get_json("album/getFeatured", &q_streamed),
        );
        let mut shelves = Vec::new();
        if let Ok(v) = picks_res {
            let cards = parse_qobuz_playlist_cards(&v);
            if !cards.is_empty() {
                shelves.push(HomeShelf {
                    title: "Qobuz Editorial Stations".to_string(),
                    tracks: Vec::new(),
                    cards,
                });
            }
        }
        if let Ok(v) = recent_res {
            let cards = parse_qobuz_playlist_cards(&v);
            if !cards.is_empty() {
                shelves.push(HomeShelf {
                    title: "Curated Mixes".to_string(),
                    tracks: Vec::new(),
                    cards,
                });
            }
        }
        if let Ok(v) = streamed_res {
            let artists = extract_qobuz_chart_artists(&v, 12);
            if !artists.is_empty() {
                shelves.push(HomeShelf {
                    title: "Top Artists".to_string(),
                    tracks: Vec::new(),
                    cards: artists,
                });
            }
        }
        Ok(shelves)
    }

    /// 100% Qobuz-native similar-artist radio queue seeded by `qobuz:track:<id>` or `qobuz:artist[_radio]:<id>`.
    pub async fn fetch_radio_queue(&self, seed_id: &str) -> Result<Vec<Track>> {
        let trimmed = seed_id.trim();
        let artist_id = if let Some(raw_tid) = parse_qobuz_track_id(trimmed) {
            let track_json = self
                .get_json("track/get", &[("track_id", raw_tid.to_string())])
                .await?;
            track_json
                .pointer("/performer/id")
                .or_else(|| track_json.pointer("/album/artist/id"))
                .and_then(qobuz_id_str)
        } else {
            trimmed
                .strip_prefix(QOBUZ_ARTIST_RADIO_PREFIX)
                .or_else(|| trimmed.strip_prefix(QOBUZ_ARTIST_PREFIX))
                .map(|s| s.trim().to_string())
        };
        let Some(aid) = artist_id.filter(|s| !s.is_empty()) else {
            return Ok(Vec::new());
        };
        self.build_similar_artist_radio(&aid, &[trimmed.to_string()], &[], &[], 25)
            .await
    }

    /// 100% Qobuz-native endless continuation queue using similar artists (ZERO YouTube Music calls).
    pub async fn fetch_endless_radio_queue(
        &self,
        seed_ids: &[String],
        _playlist_id: Option<&str>,
        exclude_ids: &[String],
        preferred_artists: &[String],
    ) -> Result<Vec<Track>> {
        let Some(first_tid) = seed_ids.iter().find_map(|id| parse_qobuz_track_id(id)) else {
            return Ok(Vec::new());
        };
        let track_json = self
            .get_json("track/get", &[("track_id", first_tid.to_string())])
            .await?;
        let Some(aid) = track_json
            .pointer("/performer/id")
            .or_else(|| track_json.pointer("/album/artist/id"))
            .and_then(qobuz_id_str)
        else {
            return Ok(Vec::new());
        };
        self.build_similar_artist_radio(&aid, seed_ids, exclude_ids, preferred_artists, 15)
            .await
    }

    async fn build_similar_artist_radio(
        &self,
        seed_artist_id: &str,
        seed_ids: &[String],
        exclude_ids: &[String],
        preferred_artists: &[String],
        limit: usize,
    ) -> Result<Vec<Track>> {
        let similar_json = self
            .get_json(
                "artist/getSimilarArtists",
                &[
                    ("artist_id", seed_artist_id.to_string()),
                    ("limit", "8".to_string()),
                ],
            )
            .await
            .unwrap_or(Value::Null);

        let mut artist_ids: Vec<String> = similar_json
            .pointer("/artists/items")
            .and_then(Value::as_array)
            .map(|arr| {
                arr.iter()
                    .filter_map(|a| a.get("id").and_then(qobuz_id_str))
                    .take(5)
                    .collect()
            })
            .unwrap_or_default();
        if !artist_ids.iter().any(|id| id == seed_artist_id) {
            artist_ids.insert(0, seed_artist_id.to_string());
        }

        let mut candidates = Vec::new();
        for aid in artist_ids.into_iter().take(6) {
            if let Ok(art_json) = self
                .get_json(
                    "artist/get",
                    &[
                        ("artist_id", aid),
                        ("extra", "tracks_appears_on,albums".to_string()),
                        ("limit", "10".to_string()),
                    ],
                )
                .await
            {
                candidates.extend(parse_qobuz_artist_top_tracks(&art_json));
            }
        }
        Ok(diversify_qobuz_radio(
            candidates,
            seed_ids,
            exclude_ids,
            preferred_artists,
            limit,
        ))
    }
}

pub(crate) fn parse_qobuz_album_cards(val: &Value) -> Vec<HomeCard> {
    let items = val
        .pointer("/albums/items")
        .and_then(Value::as_array)
        .or_else(|| val.get("items").and_then(Value::as_array));
    let Some(arr) = items else {
        return Vec::new();
    };
    arr.iter()
        .filter_map(|album| {
            let id = album.get("id").and_then(qobuz_id_str)?;
            let title = album
                .get("title")
                .and_then(Value::as_str)?
                .trim()
                .to_string();
            if title.is_empty() {
                return None;
            }
            let artist = album
                .pointer("/artist/name")
                .and_then(Value::as_str)
                .unwrap_or_default()
                .trim();
            let year = album
                .get("release_date_original")
                .and_then(Value::as_str)
                .and_then(|d| d.get(..4))
                .unwrap_or_default();
            let subtitle = match (artist.is_empty(), year.is_empty()) {
                (false, false) => format!("{artist} · {year}"),
                (false, true) => artist.to_string(),
                (true, false) => year.to_string(),
                (true, true) => String::new(),
            };
            let thumbnail_url = album.get("image").and_then(extract_qobuz_image);
            Some(HomeCard {
                kind: HomeCardKind::Album,
                id: format_qobuz_album_id(&id),
                title,
                subtitle,
                thumbnail_url,
                track: None,
            })
        })
        .collect()
}

pub(crate) fn parse_qobuz_playlist_cards(val: &Value) -> Vec<HomeCard> {
    let items = val
        .pointer("/playlists/items")
        .and_then(Value::as_array)
        .or_else(|| val.get("items").and_then(Value::as_array));
    let Some(arr) = items else {
        return Vec::new();
    };
    arr.iter()
        .filter_map(|pl| {
            let id = pl.get("id").and_then(qobuz_id_str)?;
            let title = pl.get("name").and_then(Value::as_str)?.trim().to_string();
            if title.is_empty() {
                return None;
            }
            let subtitle = pl
                .get("tracks_count")
                .and_then(Value::as_u64)
                .map(|n| format!("{n} tracks"))
                .unwrap_or_default();
            let thumbnail_url = pl
                .get("images300")
                .or_else(|| pl.get("images150"))
                .or_else(|| pl.get("images"))
                .and_then(Value::as_array)
                .and_then(|imgs| imgs.first())
                .and_then(Value::as_str)
                .map(str::to_string)
                .or_else(|| {
                    pl.get("image_rectangle")
                        .and_then(Value::as_array)
                        .and_then(|a| a.first())
                        .and_then(Value::as_str)
                        .map(str::to_string)
                });
            Some(HomeCard {
                kind: HomeCardKind::Playlist,
                id: format_qobuz_playlist_id(&id),
                title,
                subtitle,
                thumbnail_url,
                track: None,
            })
        })
        .collect()
}

pub(crate) fn extract_qobuz_chart_artists(val: &Value, limit: usize) -> Vec<HomeCard> {
    let items = val
        .pointer("/albums/items")
        .and_then(Value::as_array)
        .or_else(|| val.get("items").and_then(Value::as_array));
    let Some(arr) = items else {
        return Vec::new();
    };
    let mut seen = HashSet::new();
    let mut out = Vec::new();
    for album in arr {
        let Some(artist) = album.get("artist") else {
            continue;
        };
        let Some(id) = artist.get("id").and_then(qobuz_id_str) else {
            continue;
        };
        if !seen.insert(id.clone()) {
            continue;
        }
        let Some(name) = artist
            .get("name")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty())
        else {
            continue;
        };
        if name.eq_ignore_ascii_case("various artists") {
            continue;
        }
        let thumbnail_url = artist
            .get("image")
            .and_then(extract_qobuz_image)
            .or_else(|| album.get("image").and_then(extract_qobuz_image));
        out.push(HomeCard {
            kind: HomeCardKind::Artist,
            id: format_qobuz_artist_id(&id),
            title: name.to_string(),
            subtitle: "Artist".to_string(),
            thumbnail_url,
            track: None,
        });
        if out.len() >= limit {
            break;
        }
    }
    out
}

pub(crate) fn parse_qobuz_artist_cards(val: &Value) -> Vec<HomeCard> {
    let items = val
        .pointer("/artists/items")
        .and_then(Value::as_array)
        .or_else(|| val.get("items").and_then(Value::as_array));
    let Some(arr) = items else {
        return Vec::new();
    };
    arr.iter()
        .filter_map(|a| {
            let id = a.get("id").and_then(qobuz_id_str)?;
            let name = a.get("name").and_then(Value::as_str)?.trim().to_string();
            if name.is_empty() {
                return None;
            }
            let thumbnail_url = a.get("image").and_then(extract_qobuz_image);
            Some(HomeCard {
                kind: HomeCardKind::Artist,
                id: format_qobuz_artist_id(&id),
                title: name,
                subtitle: "Artist".to_string(),
                thumbnail_url,
                track: None,
            })
        })
        .collect()
}

pub(crate) fn parse_qobuz_genre_tiles(val: &Value) -> Vec<MoodCategoryTile> {
    let Some(items) = val.pointer("/genres/items").and_then(Value::as_array) else {
        return Vec::new();
    };
    items
        .iter()
        .enumerate()
        .filter_map(|(idx, g)| {
            let id = g.get("id").and_then(qobuz_id_str)?;
            let title = g.get("name").and_then(Value::as_str)?.trim().to_string();
            if title.is_empty() {
                return None;
            }
            let browse_id = format_qobuz_genre_id(&id);
            let thumbnail_url = g.get("image").and_then(extract_qobuz_image);
            Some(MoodCategoryTile {
                title,
                browse_id: browse_id.clone(),
                params: browse_id,
                accent_rgb: QOBUZ_GENRE_ACCENTS[idx % QOBUZ_GENRE_ACCENTS.len()],
                thumbnail_url,
            })
        })
        .collect()
}

pub(crate) fn parse_qobuz_artist_top_tracks(art_json: &Value) -> Vec<Track> {
    let mut tracks = Vec::new();
    for pointer in ["/tracks/items", "/tracks_appears_on/items"] {
        if let Some(arr) = art_json.pointer(pointer).and_then(Value::as_array) {
            for item in arr {
                if let Some(t) = parse_qobuz_track(item, None) {
                    tracks.push(t);
                }
            }
        }
    }
    tracks
}

pub(crate) fn diversify_qobuz_radio(
    candidates: Vec<Track>,
    seed_ids: &[String],
    exclude_ids: &[String],
    preferred_artists: &[String],
    limit: usize,
) -> Vec<Track> {
    let mut blocked: HashSet<String> = exclude_ids.iter().cloned().collect();
    for s in seed_ids {
        blocked.insert(s.clone());
    }
    let pref: HashSet<String> = preferred_artists
        .iter()
        .map(|a| a.trim().to_ascii_lowercase())
        .filter(|a| !a.is_empty())
        .collect();
    let mut seen_ids = HashSet::new();
    let mut artist_counts: HashMap<String, usize> = HashMap::new();
    let mut ranked: Vec<(i32, usize, Track)> = Vec::new();
    for (idx, track) in candidates.into_iter().enumerate() {
        if blocked.contains(&track.id) || !seen_ids.insert(track.id.clone()) {
            continue;
        }
        let artist_key = track.artist.trim().to_ascii_lowercase();
        let count = artist_counts.entry(artist_key.clone()).or_insert(0);
        if *count >= 2 {
            continue;
        }
        *count += 1;
        let boost = if pref.contains(&artist_key) { 10 } else { 0 };
        ranked.push((boost - (*count as i32 * 3), idx, track));
    }
    ranked.sort_by(|a, b| b.0.cmp(&a.0).then_with(|| a.1.cmp(&b.1)));
    ranked.into_iter().take(limit).map(|(_, _, t)| t).collect()
}
