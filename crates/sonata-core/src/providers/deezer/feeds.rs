//! Deezer Home feeds (Flow, Charts, New Releases, Mixes), Explore genres, and 100% Deezer-native radio.

use super::browse::{parse_deezer_gw_track_list, parse_deezer_public_track_list};
use super::{
    deezer_id_str, extract_deezer_public_image, format_deezer_album_id, format_deezer_artist_id,
    format_deezer_genre_id, format_deezer_mix_id, format_deezer_playlist_id, DeezerClient,
};
use crate::providers::catalog::{
    ExploreFeed, HomeCard, HomeCardKind, HomeShelf, MoodCategoryTile, MoodChip,
};
use crate::providers::{
    parse_deezer_track_id, Track, DEEZER_ARTIST_PREFIX, DEEZER_ARTIST_RADIO_PREFIX, DEEZER_FLOW_ID,
    DEEZER_GENRE_PREFIX, DEEZER_MIX_PREFIX,
};
use anyhow::Result;
use serde_json::{json, Value};
use std::collections::{HashMap, HashSet};

const DEEZER_GENRE_ACCENTS: [(u8, u8, u8); 8] = [
    (162, 56, 255),
    (239, 84, 102),
    (46, 196, 182),
    (255, 159, 28),
    (56, 142, 240),
    (102, 187, 106),
    (236, 64, 122),
    (126, 87, 194),
];

impl DeezerClient {
    /// Fetches the signed-in user's personalized Deezer Flow tracks via `radio.getUserRadio`.
    pub async fn fetch_flow_tracks(&self) -> Result<Vec<Track>> {
        let session = self.require_session().await?;
        let data = self
            .gw_call(
                "radio.getUserRadio",
                json!({
                    "user_id": session.user_id,
                    "config_id": "",
                }),
            )
            .await?;
        Ok(parse_deezer_gw_track_list(&data))
    }

    /// Fetches personalized Deezer Home shelves (Flow, Recently Played, algorithmic recommendations,
    /// plus Top Tracks / New Releases / Mixes).
    pub async fn fetch_home_feed(&self) -> Result<Vec<HomeShelf>> {
        let _ = self.require_session().await?;
        let q20 = [("limit", "20".to_string())];
        let page_home_body = json!({
            "page": "home",
            "version": "2.5",
            "support": {
                "filterable-grid": ["flow"],
                "grid": ["channel", "album", "artist", "playlist", "radio", "smarttracklist"],
                "horizontal-grid": ["album", "artist", "playlist", "radio", "smarttracklist"],
                "item-highlight": ["radio"],
                "large-card": ["album", "playlist", "smarttracklist"],
                "list": ["episode"],
            },
            "lang": self.language.read().await.clone(),
        });
        let (flow_res, history_res, page_home_res, chart_res, releases_res, radios_res) = tokio::join!(
            self.fetch_flow_tracks(),
            self.fetch_listening_history(),
            self.gw_call("page.get", page_home_body),
            self.public_get_json("chart/0", &q20),
            self.public_get_json("editorial/0/releases", &q20),
            self.public_get_json("radio/top", &q20),
        );

        let mut shelves = Vec::new();
        if let Ok(flow_tracks) = flow_res {
            if !flow_tracks.is_empty() {
                shelves.push(HomeShelf {
                    title: "Flow".to_string(),
                    tracks: flow_tracks.into_iter().take(12).collect(),
                    cards: Vec::new(),
                });
            }
        }
        if let Ok(history_tracks) = history_res {
            if !history_tracks.is_empty() {
                shelves.push(HomeShelf {
                    title: "Recently Played".to_string(),
                    tracks: history_tracks.into_iter().take(12).collect(),
                    cards: Vec::new(),
                });
            }
        }
        if let Ok(page_home) = page_home_res {
            shelves.extend(parse_deezer_page_home_shelves(&page_home));
        }
        if let Ok(chart) = chart_res {
            let top_tracks = parse_deezer_public_track_list(&chart, "/tracks/data", None);
            if !top_tracks.is_empty() {
                shelves.push(HomeShelf {
                    title: "Top Tracks".to_string(),
                    tracks: top_tracks.into_iter().take(12).collect(),
                    cards: Vec::new(),
                });
            }
            if let Some(pl_obj) = chart.get("playlists") {
                let cards = parse_deezer_playlist_cards(pl_obj);
                if !cards.is_empty() {
                    shelves.push(HomeShelf {
                        title: "Deezer Curated Playlists".to_string(),
                        tracks: Vec::new(),
                        cards,
                    });
                }
            }
            if let Some(alb_obj) = chart.get("albums") {
                let cards = parse_deezer_album_cards(alb_obj);
                if !cards.is_empty() {
                    shelves.push(HomeShelf {
                        title: "Top Albums".to_string(),
                        tracks: Vec::new(),
                        cards,
                    });
                }
            }
        }
        if let Ok(rel) = releases_res {
            let cards = parse_deezer_album_cards(&rel);
            if !cards.is_empty() {
                shelves.push(HomeShelf {
                    title: "New Releases".to_string(),
                    tracks: Vec::new(),
                    cards,
                });
            }
        }
        if let Ok(radios) = radios_res {
            let cards = parse_deezer_radio_cards(&radios);
            if !cards.is_empty() {
                shelves.push(HomeShelf {
                    title: "Mixes & Stations".to_string(),
                    tracks: Vec::new(),
                    cards,
                });
            }
        }
        Ok(shelves)
    }

    /// Fetches Deezer Explore shelves (Editor's Selection, Top Playlists) and genre tiles.
    pub async fn fetch_explore_feed(&self) -> Result<ExploreFeed> {
        let _ = self.require_session().await?;
        let q20 = [("limit", "20".to_string())];
        let (selection_res, playlists_res, genres_res) = tokio::join!(
            self.public_get_json("editorial/0/selection", &q20),
            self.public_get_json("chart/0/playlists", &q20),
            self.public_get_json("genre", &[]),
        );

        let mut shelves = Vec::new();
        if let Ok(sel) = selection_res {
            let cards = parse_deezer_album_cards(&sel);
            if !cards.is_empty() {
                shelves.push(HomeShelf {
                    title: "Editors' Picks".to_string(),
                    tracks: Vec::new(),
                    cards,
                });
            }
        }
        if let Ok(pl) = playlists_res {
            let cards = parse_deezer_playlist_cards(&pl);
            if !cards.is_empty() {
                shelves.push(HomeShelf {
                    title: "Trending Playlists".to_string(),
                    tracks: Vec::new(),
                    cards,
                });
            }
        }
        let moods = genres_res
            .map(|v| parse_deezer_genre_tiles(&v))
            .unwrap_or_default();
        Ok(ExploreFeed { shelves, moods })
    }

    /// Fetches Deezer genre chips for the Home mood filter bar.
    pub async fn fetch_home_mood_chips(&self) -> Result<Vec<MoodChip>> {
        let data = self.public_get_json("genre", &[]).await?;
        Ok(parse_deezer_genre_tiles(&data)
            .into_iter()
            .take(12)
            .map(|tile| MoodChip {
                label: tile.title,
                params: tile.browse_id,
            })
            .collect())
    }

    /// Fetches Deezer releases, chart playlists, and top artists for `deezer:genre:<id>`.
    pub async fn fetch_mood_category(
        &self,
        browse_id: &str,
        params: &str,
    ) -> Result<Vec<HomeShelf>> {
        let genre_id = browse_id
            .trim()
            .strip_prefix(DEEZER_GENRE_PREFIX)
            .or_else(|| params.trim().strip_prefix(DEEZER_GENRE_PREFIX))
            .unwrap_or_else(|| browse_id.trim());
        if genre_id.is_empty() || genre_id == "0" {
            return self.fetch_home_feed().await;
        }
        let p_rel = format!("editorial/{genre_id}/releases");
        let p_charts = format!("editorial/{genre_id}/charts");
        let p_artists = format!("genre/{genre_id}/artists");
        let q20 = [("limit", "20".to_string())];
        let (releases_res, charts_res, artists_res) = tokio::join!(
            self.public_get_json(&p_rel, &q20),
            self.public_get_json(&p_charts, &q20),
            self.public_get_json(&p_artists, &q20),
        );
        let mut shelves = Vec::new();
        if let Ok(rel) = releases_res {
            let cards = parse_deezer_album_cards(&rel);
            if !cards.is_empty() {
                shelves.push(HomeShelf {
                    title: "Featured Albums".to_string(),
                    tracks: Vec::new(),
                    cards,
                });
            }
        }
        if let Ok(charts) = charts_res {
            let tracks = parse_deezer_public_track_list(&charts, "/tracks/data", None);
            if !tracks.is_empty() {
                shelves.push(HomeShelf {
                    title: "Top Tracks".to_string(),
                    tracks: tracks.into_iter().take(12).collect(),
                    cards: Vec::new(),
                });
            }
            if let Some(pl) = charts.get("playlists") {
                let cards = parse_deezer_playlist_cards(pl);
                if !cards.is_empty() {
                    shelves.push(HomeShelf {
                        title: "Genre Playlists".to_string(),
                        tracks: Vec::new(),
                        cards,
                    });
                }
            }
        }
        if let Ok(arts) = artists_res {
            let cards = parse_deezer_artist_cards(&arts);
            if !cards.is_empty() {
                shelves.push(HomeShelf {
                    title: "Top Artists".to_string(),
                    tracks: Vec::new(),
                    cards,
                });
            }
        }
        Ok(shelves)
    }

    /// Fetches Deezer Flow + editorial radio mixes for the Radio & Mixes tab.
    pub async fn fetch_radio_mixes(&self) -> Result<Vec<HomeShelf>> {
        let _ = self.require_session().await?;
        let q20 = [("limit", "20".to_string())];
        let (top_res, lists_res) = tokio::join!(
            self.public_get_json("radio/top", &q20),
            self.public_get_json("radio/lists", &q20),
        );

        let mut shelves = vec![HomeShelf {
            title: "Made For You".to_string(),
            tracks: Vec::new(),
            cards: vec![HomeCard {
                kind: HomeCardKind::Playlist,
                id: DEEZER_FLOW_ID.to_string(),
                title: "Flow".to_string(),
                subtitle: "Infinite personalized mix".to_string(),
                thumbnail_url: None,
                track: None,
            }],
        }];
        if let Ok(v) = top_res {
            let cards = parse_deezer_radio_cards(&v);
            if !cards.is_empty() {
                shelves.push(HomeShelf {
                    title: "Deezer Stations".to_string(),
                    tracks: Vec::new(),
                    cards,
                });
            }
        }
        if let Ok(v) = lists_res {
            let cards = parse_deezer_radio_cards(&v);
            if !cards.is_empty() {
                shelves.push(HomeShelf {
                    title: "Mood & Theme Mixes".to_string(),
                    tracks: Vec::new(),
                    cards,
                });
            }
        }
        Ok(shelves)
    }

    /// 100% Deezer-native radio queue seeded by `deezer:track:<id>`, `deezer:artist[_radio]:<id>`,
    /// `deezer:mix:<id>`, or `deezer:flow`.
    pub async fn fetch_radio_queue(&self, seed_id: &str) -> Result<Vec<Track>> {
        let trimmed = seed_id.trim();
        if trimmed == DEEZER_FLOW_ID {
            return self.fetch_flow_tracks().await;
        }
        if let Some(mix_id) = trimmed.strip_prefix(DEEZER_MIX_PREFIX) {
            let data = self
                .public_get_json(
                    &format!("radio/{}/tracks", mix_id.trim()),
                    &[("limit", "30".to_string())],
                )
                .await?;
            return Ok(parse_deezer_public_track_list(&data, "/data", None));
        }

        let artist_id = if let Some(raw_tid) = parse_deezer_track_id(trimmed) {
            let track_json = self
                .public_get_json(&format!("track/{raw_tid}"), &[])
                .await?;
            track_json.pointer("/artist/id").and_then(deezer_id_str)
        } else {
            trimmed
                .strip_prefix(DEEZER_ARTIST_RADIO_PREFIX)
                .or_else(|| trimmed.strip_prefix(DEEZER_ARTIST_PREFIX))
                .map(|s| s.trim().to_string())
        };
        let Some(aid) = artist_id.filter(|s| !s.is_empty()) else {
            return Ok(Vec::new());
        };
        self.build_artist_radio(&aid, &[trimmed.to_string()], &[], &[], 25)
            .await
    }

    /// 100% Deezer-native endless continuation queue (ZERO YouTube Music calls).
    pub async fn fetch_endless_radio_queue(
        &self,
        seed_ids: &[String],
        playlist_id: Option<&str>,
        exclude_ids: &[String],
        preferred_artists: &[String],
    ) -> Result<Vec<Track>> {
        if playlist_id.is_some_and(|p| p.trim() == DEEZER_FLOW_ID) {
            let flow = self.fetch_flow_tracks().await.unwrap_or_default();
            if !flow.is_empty() {
                return Ok(diversify_deezer_radio(
                    flow,
                    seed_ids,
                    exclude_ids,
                    preferred_artists,
                    15,
                ));
            }
        }
        let Some(first_tid) = seed_ids.iter().find_map(|id| parse_deezer_track_id(id)) else {
            return Ok(Vec::new());
        };
        let track_json = self
            .public_get_json(&format!("track/{first_tid}"), &[])
            .await?;
        let Some(aid) = track_json.pointer("/artist/id").and_then(deezer_id_str) else {
            return Ok(Vec::new());
        };
        self.build_artist_radio(&aid, seed_ids, exclude_ids, preferred_artists, 15)
            .await
    }

    async fn build_artist_radio(
        &self,
        seed_artist_id: &str,
        seed_ids: &[String],
        exclude_ids: &[String],
        preferred_artists: &[String],
        limit: usize,
    ) -> Result<Vec<Track>> {
        let p_radio = format!("artist/{seed_artist_id}/radio");
        let p_related = format!("artist/{seed_artist_id}/related");
        let q30 = [("limit", "30".to_string())];
        let q5 = [("limit", "5".to_string())];
        let (radio_res, related_res) = tokio::join!(
            self.public_get_json(&p_radio, &q30),
            self.public_get_json(&p_related, &q5),
        );
        let mut candidates = radio_res
            .map(|v| parse_deezer_public_track_list(&v, "/data", None))
            .unwrap_or_default();

        if candidates.len() < limit {
            if let Ok(rel) = related_res {
                let related_ids: Vec<String> = rel
                    .get("data")
                    .and_then(Value::as_array)
                    .map(|arr| {
                        arr.iter()
                            .filter_map(|a| a.get("id").and_then(deezer_id_str))
                            .take(4)
                            .collect()
                    })
                    .unwrap_or_default();
                for aid in related_ids {
                    if let Ok(top) = self
                        .public_get_json(
                            &format!("artist/{aid}/top"),
                            &[("limit", "8".to_string())],
                        )
                        .await
                    {
                        candidates.extend(parse_deezer_public_track_list(&top, "/data", None));
                    }
                }
            }
        }
        Ok(diversify_deezer_radio(
            candidates,
            seed_ids,
            exclude_ids,
            preferred_artists,
            limit,
        ))
    }
}

pub(crate) fn parse_deezer_page_home_shelves(val: &Value) -> Vec<HomeShelf> {
    let Some(sections) = val.get("sections").and_then(Value::as_array) else {
        return Vec::new();
    };
    let mut shelves = Vec::new();
    for section in sections {
        let title = section
            .get("title")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty());
        let Some(title) = title else {
            continue;
        };
        let Some(items) = section.get("items").and_then(Value::as_array) else {
            continue;
        };
        let mut cards = Vec::new();
        for item in items {
            let item_type = item
                .get("type")
                .and_then(Value::as_str)
                .unwrap_or_default()
                .to_ascii_lowercase();
            let data = item.get("data").unwrap_or(item);
            let card_title = item
                .get("title")
                .or_else(|| data.get("TITLE"))
                .or_else(|| data.get("ALB_TITLE"))
                .or_else(|| data.get("ART_NAME"))
                .and_then(Value::as_str)
                .map(str::trim)
                .filter(|s| !s.is_empty());
            let Some(card_title) = card_title else {
                continue;
            };
            let subtitle = item
                .get("subtitle")
                .or_else(|| data.get("ART_NAME"))
                .and_then(Value::as_str)
                .map(str::trim)
                .unwrap_or_default()
                .to_string();
            let pic_md5 = item
                .pointer("/pictures/0/md5")
                .and_then(Value::as_str)
                .or_else(|| data.get("PLAYLIST_PICTURE").and_then(Value::as_str))
                .or_else(|| data.get("ALB_PICTURE").and_then(Value::as_str))
                .or_else(|| data.get("ART_PICTURE").and_then(Value::as_str));
            let pic_type = item
                .pointer("/pictures/0/type")
                .and_then(Value::as_str)
                .or_else(|| data.get("PICTURE_TYPE").and_then(Value::as_str));

            let parsed = match item_type.as_str() {
                "album" => data
                    .get("ALB_ID")
                    .or_else(|| item.get("item_id"))
                    .and_then(deezer_id_str)
                    .map(|id| HomeCard {
                        kind: HomeCardKind::Album,
                        id: format_deezer_album_id(&id),
                        title: card_title.to_string(),
                        subtitle,
                        thumbnail_url: pic_md5.and_then(|m| super::deezer_cover_url(m, 500)),
                        track: None,
                    }),
                "playlist" => data
                    .get("PLAYLIST_ID")
                    .or_else(|| item.get("item_id"))
                    .and_then(deezer_id_str)
                    .map(|id| HomeCard {
                        kind: HomeCardKind::Playlist,
                        id: format_deezer_playlist_id(&id),
                        title: card_title.to_string(),
                        subtitle,
                        thumbnail_url: pic_md5
                            .and_then(|m| super::deezer_playlist_pic_url(m, pic_type, 500)),
                        track: None,
                    }),
                "artist" => data
                    .get("ART_ID")
                    .or_else(|| item.get("item_id"))
                    .and_then(deezer_id_str)
                    .map(|id| HomeCard {
                        kind: HomeCardKind::Artist,
                        id: format_deezer_artist_id(&id),
                        title: card_title.to_string(),
                        subtitle: if subtitle.is_empty() {
                            "Artist".to_string()
                        } else {
                            subtitle
                        },
                        thumbnail_url: pic_md5.and_then(|m| super::deezer_artist_image_url(m, 500)),
                        track: None,
                    }),
                "radio" => data
                    .get("RADIO_ID")
                    .or_else(|| item.get("item_id"))
                    .and_then(deezer_id_str)
                    .map(|id| HomeCard {
                        kind: HomeCardKind::Playlist,
                        id: format_deezer_mix_id(&id),
                        title: card_title.to_string(),
                        subtitle,
                        thumbnail_url: pic_md5
                            .and_then(|m| super::deezer_playlist_pic_url(m, Some("misc"), 500)),
                        track: None,
                    }),
                _ => None,
            };
            if let Some(c) = parsed {
                cards.push(c);
            }
        }
        if !cards.is_empty() {
            shelves.push(HomeShelf {
                title: title.to_string(),
                tracks: Vec::new(),
                cards,
            });
            if shelves.len() >= 6 {
                break;
            }
        }
    }
    shelves
}

pub(crate) fn parse_deezer_album_cards(val: &Value) -> Vec<HomeCard> {
    let Some(arr) = val.get("data").and_then(Value::as_array) else {
        return Vec::new();
    };
    arr.iter()
        .filter_map(|album| {
            let id = album.get("id").and_then(deezer_id_str)?;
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
                .get("release_date")
                .and_then(Value::as_str)
                .and_then(|d| d.get(..4))
                .unwrap_or_default();
            let subtitle = match (artist.is_empty(), year.is_empty()) {
                (false, false) => format!("{artist} · {year}"),
                (false, true) => artist.to_string(),
                (true, false) => year.to_string(),
                (true, true) => String::new(),
            };
            Some(HomeCard {
                kind: HomeCardKind::Album,
                id: format_deezer_album_id(&id),
                title,
                subtitle,
                thumbnail_url: extract_deezer_public_image(album),
                track: None,
            })
        })
        .collect()
}

pub(crate) fn parse_deezer_playlist_cards(val: &Value) -> Vec<HomeCard> {
    let Some(arr) = val.get("data").and_then(Value::as_array) else {
        return Vec::new();
    };
    arr.iter()
        .filter_map(|pl| {
            let id = pl.get("id").and_then(deezer_id_str)?;
            let title = pl.get("title").and_then(Value::as_str)?.trim().to_string();
            if title.is_empty() {
                return None;
            }
            let subtitle = pl
                .get("nb_tracks")
                .and_then(Value::as_u64)
                .map(|n| format!("{n} tracks"))
                .unwrap_or_default();
            Some(HomeCard {
                kind: HomeCardKind::Playlist,
                id: format_deezer_playlist_id(&id),
                title,
                subtitle,
                thumbnail_url: extract_deezer_public_image(pl),
                track: None,
            })
        })
        .collect()
}

pub(crate) fn parse_deezer_radio_cards(val: &Value) -> Vec<HomeCard> {
    let Some(arr) = val.get("data").and_then(Value::as_array) else {
        return Vec::new();
    };
    arr.iter()
        .filter_map(|r| {
            let id = r.get("id").and_then(deezer_id_str)?;
            let title = r.get("title").and_then(Value::as_str)?.trim().to_string();
            if title.is_empty() {
                return None;
            }
            let subtitle = r
                .get("description")
                .and_then(Value::as_str)
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .unwrap_or("Deezer Mix")
                .to_string();
            Some(HomeCard {
                kind: HomeCardKind::Playlist,
                id: format_deezer_mix_id(&id),
                title,
                subtitle,
                thumbnail_url: extract_deezer_public_image(r),
                track: None,
            })
        })
        .collect()
}

pub(crate) fn parse_deezer_artist_cards(val: &Value) -> Vec<HomeCard> {
    let Some(arr) = val.get("data").and_then(Value::as_array) else {
        return Vec::new();
    };
    arr.iter()
        .filter_map(|a| {
            let id = a.get("id").and_then(deezer_id_str)?;
            let name = a.get("name").and_then(Value::as_str)?.trim().to_string();
            if name.is_empty() {
                return None;
            }
            let subtitle = a
                .get("nb_fan")
                .and_then(Value::as_u64)
                .filter(|&n| n > 0)
                .map(super::browse::format_fan_count)
                .unwrap_or_else(|| "Artist".to_string());
            Some(HomeCard {
                kind: HomeCardKind::Artist,
                id: format_deezer_artist_id(&id),
                title: name,
                subtitle,
                thumbnail_url: extract_deezer_public_image(a),
                track: None,
            })
        })
        .collect()
}

pub(crate) fn parse_deezer_genre_tiles(val: &Value) -> Vec<MoodCategoryTile> {
    let Some(items) = val.get("data").and_then(Value::as_array) else {
        return Vec::new();
    };
    items
        .iter()
        .filter_map(|g| {
            let id = g.get("id").and_then(deezer_id_str)?;
            if id == "0" {
                return None;
            }
            let title = g.get("name").and_then(Value::as_str)?.trim().to_string();
            if title.is_empty() {
                return None;
            }
            Some((id, title))
        })
        .enumerate()
        .map(|(idx, (id, title))| {
            let browse_id = format_deezer_genre_id(&id);
            MoodCategoryTile {
                title,
                browse_id: browse_id.clone(),
                params: browse_id,
                accent_rgb: DEEZER_GENRE_ACCENTS[idx % DEEZER_GENRE_ACCENTS.len()],
            }
        })
        .collect()
}

pub(crate) fn diversify_deezer_radio(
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
