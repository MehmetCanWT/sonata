//! Deezer Home feeds (Flow, Charts, New Releases, Mixes), Explore genres, and 100% Deezer-native radio.

use super::browse::{parse_deezer_gw_track_list, parse_deezer_public_track_list};
use super::{
    deezer_id_str, extract_deezer_public_image, format_deezer_album_id, format_deezer_artist_id,
    format_deezer_genre_id, format_deezer_mix_id, format_deezer_playlist_id, DeezerClient,
};
use crate::providers::catalog::{
    fill_mood_thumbnails_from_shelves, ExploreFeed, HomeCard, HomeCardKind, HomeShelf,
    MoodCategoryTile, MoodChip,
};
use crate::providers::{
    parse_deezer_track_id, Track, DEEZER_ARTIST_PREFIX, DEEZER_ARTIST_RADIO_PREFIX, DEEZER_FLOW_ID,
    DEEZER_GENRE_PREFIX, DEEZER_MIX_PREFIX,
};
use anyhow::{anyhow, Result};
use serde_json::{json, Value};
use std::collections::{HashMap, HashSet};

type ChartArtistSeed = (String, String, Option<String>);

const DEEZER_CHANNEL_PREFIX: &str = "deezer:channel:";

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
    /// plus regional Top Tracks / Top Artists / Top Albums / Curated Playlists / Mixes).
    pub async fn fetch_home_feed(&self) -> Result<Vec<HomeShelf>> {
        let session = self.require_session().await?;
        let lang = self.language.read().await.clone();
        let regional_chart_id = deezer_regional_chart_playlist_id(&session.country, &lang);
        let regional_chart_path = format!("playlist/{regional_chart_id}/tracks");
        let q20 = [("limit", "20".to_string())];
        let q50 = [("limit", "50".to_string())];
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
            "lang": lang,
        });
        let (
            flow_res,
            history_res,
            page_home_res,
            regional_chart_res,
            chart_res,
            releases_res,
            radios_res,
        ) = tokio::join!(
            self.fetch_flow_tracks(),
            self.fetch_listening_history(),
            self.gw_call("page.get", page_home_body),
            self.public_get_json(&regional_chart_path, &q50),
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

        // Prefer official regional Deezer Charts playlist for Top Tracks, Top Artists, and Top Albums
        // because Deezer's legacy `/chart/0/artists` and `/chart/0/albums` endpoints return stale or
        // non-music audiobook entries.
        let regional_val = regional_chart_res.ok();
        let chart_val = chart_res.ok();

        let (top_tracks, artist_seeds, chart_albums) = if let Some(ref reg) = regional_val {
            let tracks = parse_deezer_public_track_list(reg, "/data", None);
            if !tracks.is_empty() {
                let seeds = extract_chart_artist_seeds(reg, "/data", 10);
                let albums = extract_chart_album_cards(reg, "/data", 16);
                (tracks, seeds, albums)
            } else {
                fallback_chart_entries(chart_val.as_ref())
            }
        } else {
            fallback_chart_entries(chart_val.as_ref())
        };

        if !top_tracks.is_empty() {
            shelves.push(HomeShelf {
                title: "Top Tracks".to_string(),
                tracks: top_tracks.into_iter().take(20).collect(),
                cards: Vec::new(),
            });
        }
        if !artist_seeds.is_empty() {
            let artist_cards = self.resolve_chart_artist_cards(artist_seeds).await;
            if !artist_cards.is_empty() {
                shelves.push(HomeShelf {
                    title: "Top Artists".to_string(),
                    tracks: Vec::new(),
                    cards: artist_cards,
                });
            }
        }
        if let Some(ref chart) = chart_val {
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
        }
        if !chart_albums.is_empty() {
            shelves.push(HomeShelf {
                title: "Top Albums".to_string(),
                tracks: Vec::new(),
                cards: chart_albums,
            });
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

    /// Fetches rich Deezer Explore shelves (regional Top Tracks, Top Worldwide, Top Artists,
    /// Top Albums, personalized Made For You / Mixes from Home, Trending Playlists, Stations)
    /// plus genre tiles.
    pub async fn fetch_explore_feed(&self) -> Result<ExploreFeed> {
        let session = self.require_session().await?;
        let lang = self.language.read().await.clone();
        let regional_chart_id = deezer_regional_chart_playlist_id(&session.country, &lang);
        let regional_chart_path = format!("playlist/{regional_chart_id}/tracks");
        let worldwide_chart_id = "3155776842";
        let same_as_worldwide = regional_chart_id == worldwide_chart_id;
        let q20 = [("limit", "20".to_string())];
        let q50 = [("limit", "50".to_string())];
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
            "lang": lang,
        });

        let page_channels_body = json!({
            "page": "channels/explore",
            "version": "2.5",
            "support": {
                "grid": ["channel"],
                "horizontal-grid": ["channel"],
                "large-card": ["channel"],
            },
            "lang": lang,
        });

        let (
            regional_res,
            worldwide_res,
            page_home_res,
            page_channels_res,
            flow_res,
            playlists_res,
            releases_res,
            radios_res,
            genres_res,
        ) = tokio::join!(
            self.public_get_json(&regional_chart_path, &q50),
            async {
                if same_as_worldwide {
                    Err(anyhow!("same as regional"))
                } else {
                    self.public_get_json("playlist/3155776842/tracks", &q20)
                        .await
                }
            },
            self.gw_call("page.get", page_home_body),
            self.gw_call("page.get", page_channels_body),
            self.fetch_flow_tracks(),
            self.public_get_json("chart/0/playlists", &q20),
            self.public_get_json("editorial/0/releases", &q20),
            self.public_get_json("radio/top", &q20),
            self.public_get_json("genre", &[]),
        );

        let mut shelves = Vec::new();
        let mut seen_titles: HashSet<String> = HashSet::new();
        let mut push_shelf = |shelf: HomeShelf| {
            let key = shelf.title.trim().to_ascii_lowercase();
            if (!shelf.tracks.is_empty() || !shelf.cards.is_empty()) && seen_titles.insert(key) {
                shelves.push(shelf);
            }
        };

        let regional_val = regional_res.ok();
        let worldwide_val = worldwide_res.ok();

        // 1. Regional Top Songs
        if let Some(ref reg) = regional_val {
            let top_tracks = parse_deezer_public_track_list(reg, "/data", None);
            if !top_tracks.is_empty() {
                push_shelf(HomeShelf {
                    title: "Top Tracks".to_string(),
                    tracks: top_tracks.into_iter().take(20).collect(),
                    cards: Vec::new(),
                });
            }
        }

        // 2. Top Worldwide / Universal Hits
        if let Some(ref ww) = worldwide_val {
            let ww_tracks = parse_deezer_public_track_list(ww, "/data", None);
            if !ww_tracks.is_empty() {
                push_shelf(HomeShelf {
                    title: "Top Worldwide".to_string(),
                    tracks: ww_tracks.into_iter().take(20).collect(),
                    cards: Vec::new(),
                });
            }
        }

        // 3. Top Artists (derived & enriched from official regional/worldwide chart tracks)
        let artist_source = regional_val.as_ref().or(worldwide_val.as_ref());
        if let Some(src) = artist_source {
            let seeds = extract_chart_artist_seeds(src, "/data", 10);
            if !seeds.is_empty() {
                let cards = self.resolve_chart_artist_cards(seeds).await;
                if !cards.is_empty() {
                    push_shelf(HomeShelf {
                        title: "Top Artists".to_string(),
                        tracks: Vec::new(),
                        cards,
                    });
                }
            }
        }

        // 4. Trending & Universal Curated Playlists
        if let Ok(pl) = playlists_res {
            let cards = parse_deezer_playlist_cards(&pl);
            if !cards.is_empty() {
                push_shelf(HomeShelf {
                    title: "Top Playlists".to_string(),
                    tracks: Vec::new(),
                    cards,
                });
            }
        }

        // 5. Personalized Deezer Mixes, Playlists & Picks for the user (`page.get` home + Flow)
        if let Ok(page_home) = page_home_res {
            for shelf in parse_deezer_page_home_shelves(&page_home) {
                push_shelf(shelf);
            }
        }
        if let Ok(flow_tracks) = flow_res {
            if !flow_tracks.is_empty() {
                push_shelf(HomeShelf {
                    title: "Flow".to_string(),
                    tracks: flow_tracks.into_iter().take(12).collect(),
                    cards: Vec::new(),
                });
            }
        }

        // 6. Top Albums (derived from official chart) & New Releases
        if let Some(src) = artist_source {
            let albums = extract_chart_album_cards(src, "/data", 16);
            if !albums.is_empty() {
                push_shelf(HomeShelf {
                    title: "Top Albums".to_string(),
                    tracks: Vec::new(),
                    cards: albums,
                });
            }
        }
        if let Ok(rel) = releases_res {
            let cards = parse_deezer_album_cards(&rel);
            if !cards.is_empty() {
                push_shelf(HomeShelf {
                    title: "New Releases".to_string(),
                    tracks: Vec::new(),
                    cards,
                });
            }
        }

        // 7. Editorial Mixes & Stations
        if let Ok(radios) = radios_res {
            let cards = parse_deezer_radio_cards(&radios);
            if !cards.is_empty() {
                push_shelf(HomeShelf {
                    title: "Mixes & Stations".to_string(),
                    tracks: Vec::new(),
                    cards,
                });
            }
        }

        let mut moods = Vec::new();
        let mut seen_mood_titles = HashSet::new();
        if let Ok(ch_val) = page_channels_res {
            for tile in parse_deezer_channel_tiles(&ch_val) {
                let key = tile.title.trim().to_lowercase();
                if seen_mood_titles.insert(key) {
                    moods.push(tile);
                }
            }
        }
        // Only fall back to legacy `/genre` stock-photo tiles when `channels/explore` returned nothing.
        if moods.is_empty() {
            if let Ok(genre_val) = genres_res {
                for tile in parse_deezer_genre_tiles(&genre_val) {
                    let key = tile.title.trim().to_lowercase();
                    if seen_mood_titles.insert(key) {
                        moods.push(tile);
                    }
                }
            }
        }
        fill_mood_thumbnails_from_shelves(&mut moods, &shelves);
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

    /// Fetches Deezer releases, chart playlists, and top artists for `deezer:genre:<id>`
    /// or curated channel shelves for `deezer:channel:<page>`.
    pub async fn fetch_mood_category(
        &self,
        browse_id: &str,
        params: &str,
    ) -> Result<Vec<HomeShelf>> {
        if let Some(raw_channel) = browse_id
            .trim()
            .strip_prefix(DEEZER_CHANNEL_PREFIX)
            .or_else(|| params.trim().strip_prefix(DEEZER_CHANNEL_PREFIX))
        {
            let page_target = raw_channel.trim().trim_start_matches('/');
            if !page_target.is_empty() {
                let lang = self.language.read().await.clone();
                let body = json!({
                    "page": page_target,
                    "version": "2.5",
                    "support": {
                        "grid": ["album", "artist", "playlist", "radio", "smarttracklist"],
                        "horizontal-grid": ["album", "artist", "playlist", "radio", "smarttracklist"],
                        "large-card": ["album", "playlist", "smarttracklist"],
                        "item-highlight": ["album", "playlist", "radio"],
                    },
                    "lang": lang,
                });
                let is_personal_channel = page_target.eq_ignore_ascii_case("channels/foryou");
                let account_lang_mismatch = {
                    let guard = self.gw_ctx.read().await;
                    guard
                        .account_lang
                        .as_deref()
                        .is_some_and(|acct| acct != lang)
                };
                if !is_personal_channel && (account_lang_mismatch || lang != "en") {
                    if let Ok(page_val) = self
                        .gw_call_public_localized("page.get", body.clone())
                        .await
                    {
                        let shelves = parse_deezer_page_home_shelves(&page_val);
                        if !shelves.is_empty() {
                            return Ok(shelves);
                        }
                    }
                }
                if let Ok(page_val) = self.gw_call("page.get", body).await {
                    let shelves = parse_deezer_page_home_shelves(&page_val);
                    if !shelves.is_empty() {
                        return Ok(shelves);
                    }
                }
            }
        }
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
        let q20 = [("limit", "20".to_string())];
        let (releases_res, charts_res) = tokio::join!(
            self.public_get_json(&p_rel, &q20),
            self.public_get_json(&p_charts, &q20),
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
            let artist_seeds = extract_chart_artist_seeds(&charts, "/tracks/data", 10);
            if !artist_seeds.is_empty() {
                let cards = self.resolve_chart_artist_cards(artist_seeds).await;
                if !cards.is_empty() {
                    shelves.push(HomeShelf {
                        title: "Top Artists".to_string(),
                        tracks: Vec::new(),
                        cards,
                    });
                }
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
        Ok(shelves)
    }

    /// Fetches Deezer Flow + personalized mixes + editorial radio stations for the Radio & Mixes tab.
    pub async fn fetch_radio_mixes(&self) -> Result<Vec<HomeShelf>> {
        let _ = self.require_session().await?;
        let q20 = [("limit", "20".to_string())];
        let page_home_body = json!({
            "page": "home",
            "version": "2.5",
            "support": {
                "filterable-grid": ["flow"],
                "grid": ["playlist", "radio", "smarttracklist"],
                "horizontal-grid": ["playlist", "radio", "smarttracklist"],
                "item-highlight": ["radio"],
                "large-card": ["playlist", "smarttracklist"],
            },
            "lang": self.language.read().await.clone(),
        });
        let (flow_res, page_home_res, top_res, lists_res) = tokio::join!(
            self.fetch_flow_tracks(),
            self.gw_call("page.get", page_home_body),
            self.public_get_json("radio/top", &q20),
            self.public_get_json("radio/lists", &q20),
        );

        let flow_cover = flow_res
            .ok()
            .and_then(|tracks| tracks.into_iter().find_map(|t| t.thumbnail_url));

        let mut made_for_you_cards = vec![HomeCard {
            kind: HomeCardKind::Playlist,
            id: DEEZER_FLOW_ID.to_string(),
            title: "Flow".to_string(),
            subtitle: "Infinite personalized mix".to_string(),
            thumbnail_url: flow_cover,
            track: None,
        }];
        let mut seen_ids: HashSet<String> = HashSet::new();
        seen_ids.insert(DEEZER_FLOW_ID.to_string());

        if let Ok(page_home) = page_home_res {
            for shelf in parse_deezer_page_home_shelves(&page_home) {
                let lower = shelf.title.to_ascii_lowercase();
                let is_mix_shelf = lower.contains("mix")
                    || lower.contains("for you")
                    || lower.contains("daily")
                    || lower.contains("radio")
                    || lower.contains("flow")
                    || lower.contains("station");
                for card in shelf.cards {
                    if card.kind != HomeCardKind::Playlist {
                        continue;
                    }
                    let card_lower =
                        format!("{} {}", card.title, card.subtitle).to_ascii_lowercase();
                    if (is_mix_shelf
                        || card.id.starts_with(DEEZER_MIX_PREFIX)
                        || card_lower.contains("mix")
                        || card_lower.contains("daily")
                        || card_lower.contains("flow"))
                        && seen_ids.insert(card.id.clone())
                    {
                        made_for_you_cards.push(card);
                    }
                }
            }
        }

        let mut shelves = vec![HomeShelf {
            title: "Made For You".to_string(),
            tracks: Vec::new(),
            cards: made_for_you_cards,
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

    /// Enriches charting artist seeds with real artist portraits and fan counts via `/artist/{id}`.
    async fn resolve_chart_artist_cards(&self, seeds: Vec<ChartArtistSeed>) -> Vec<HomeCard> {
        let mut set = tokio::task::JoinSet::new();
        for (idx, (raw_id, name, fallback_cover)) in seeds.into_iter().enumerate() {
            let client = self.clone();
            set.spawn(async move {
                let fetched = tokio::time::timeout(
                    std::time::Duration::from_secs(4),
                    client.public_get_json(&format!("artist/{raw_id}"), &[]),
                )
                .await
                .ok()
                .and_then(Result::ok);
                let card = if let Some(val) = fetched {
                    let resolved_name = val
                        .get("name")
                        .and_then(Value::as_str)
                        .map(str::trim)
                        .filter(|s| !s.is_empty())
                        .map(str::to_string)
                        .unwrap_or(name);
                    let subtitle = val
                        .get("nb_fan")
                        .and_then(Value::as_u64)
                        .filter(|&n| n > 0)
                        .map(super::browse::format_fan_count)
                        .unwrap_or_else(|| "Artist".to_string());
                    let thumbnail_url = extract_deezer_public_image(&val).or(fallback_cover);
                    HomeCard {
                        kind: HomeCardKind::Artist,
                        id: format_deezer_artist_id(&raw_id),
                        title: resolved_name,
                        subtitle,
                        thumbnail_url,
                        track: None,
                    }
                } else {
                    HomeCard {
                        kind: HomeCardKind::Artist,
                        id: format_deezer_artist_id(&raw_id),
                        title: name,
                        subtitle: "Artist".to_string(),
                        thumbnail_url: fallback_cover,
                        track: None,
                    }
                };
                (idx, card)
            });
        }
        let mut ordered = Vec::new();
        while let Some(res) = set.join_next().await {
            if let Ok(item) = res {
                ordered.push(item);
            }
        }
        ordered.sort_by_key(|(idx, _)| *idx);
        ordered.into_iter().map(|(_, card)| card).collect()
    }
}

/// Maps a Deezer account country code (or UI language fallback) to the official `Deezer Charts`
/// daily Top 100 playlist ID.
pub(crate) fn deezer_regional_chart_playlist_id(country: &str, language: &str) -> &'static str {
    match country.trim().to_ascii_uppercase().as_str() {
        "TR" => "1116189071",        // Top Turkey
        "US" => "1313621735",        // Top USA
        "GB" | "UK" => "1111142221", // Top UK
        "DE" => "1111143121",        // Top Germany
        "FR" => "1109890291",        // Top France
        "BR" => "1111141961",        // Top Brazil
        "ES" => "1116190041",        // Top Spain
        "IT" => "1116187241",        // Top Italy
        "JP" => "1362508955",        // Top Japan
        "CA" => "1652248171",        // Top Canada
        "AU" => "1313616925",        // Top Australia
        "CO" => "1116188451",        // Top Colombia
        "AR" => "1279119721",        // Top Argentina
        "CL" => "1279119121",        // Top Chile
        "BE" => "1266968331",        // Top Belgium
        "AT" => "1313615765",        // Top Austria
        "DK" => "1313618905",        // Top Denmark
        "CZ" => "1266969571",        // Top Czech Republic
        "HR" => "1266971131",        // Top Croatia
        "BG" => "1362494565",        // Top Bulgaria
        _ => match language.trim().to_ascii_lowercase().as_str() {
            l if l.starts_with("tr") => "1116189071",
            _ => "3155776842", // Top Worldwide
        },
    }
}

fn fallback_chart_entries(
    chart_val: Option<&Value>,
) -> (Vec<Track>, Vec<ChartArtistSeed>, Vec<HomeCard>) {
    let Some(chart) = chart_val else {
        return (Vec::new(), Vec::new(), Vec::new());
    };
    let tracks = parse_deezer_public_track_list(chart, "/tracks/data", None);
    let seeds = extract_chart_artist_seeds(chart, "/tracks/data", 10);
    let albums = extract_chart_album_cards(chart, "/tracks/data", 16);
    (tracks, seeds, albums)
}

/// Extracts ranked unique charting artists from a Deezer public track list (`(raw_id, name, fallback_cover)`).
pub(crate) fn extract_chart_artist_seeds(
    val: &Value,
    pointer: &str,
    limit: usize,
) -> Vec<ChartArtistSeed> {
    let Some(arr) = val.pointer(pointer).and_then(Value::as_array) else {
        return Vec::new();
    };
    // Accumulate chart score per artist (weighted by chart rank) while preserving first appearance order.
    let mut index_by_id: HashMap<String, usize> = HashMap::new();
    let mut entries: Vec<(usize, usize, String, String, Option<String>)> = Vec::new();
    for (idx, item) in arr.iter().take(50).enumerate() {
        let Some(artist) = item.get("artist") else {
            continue;
        };
        let Some(raw_id) = artist.get("id").and_then(deezer_id_str) else {
            continue;
        };
        let Some(name) = artist
            .get("name")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty())
        else {
            continue;
        };
        let weight = 50usize.saturating_sub(idx);
        if let Some(&pos) = index_by_id.get(&raw_id) {
            entries[pos].0 += weight;
        } else {
            let fallback_cover = item
                .get("album")
                .and_then(extract_deezer_public_image)
                .or_else(|| extract_deezer_public_image(artist));
            let pos = entries.len();
            index_by_id.insert(raw_id.clone(), pos);
            entries.push((weight, idx, raw_id, name.to_string(), fallback_cover));
        }
    }
    entries.sort_by(|a, b| b.0.cmp(&a.0).then_with(|| a.1.cmp(&b.1)));
    entries
        .into_iter()
        .take(limit)
        .map(|(_, _, id, name, cover)| (id, name, cover))
        .collect()
}

/// Extracts unique charting album cards from a Deezer public track list.
pub(crate) fn extract_chart_album_cards(val: &Value, pointer: &str, limit: usize) -> Vec<HomeCard> {
    let Some(arr) = val.pointer(pointer).and_then(Value::as_array) else {
        return Vec::new();
    };
    let mut seen = HashSet::new();
    let mut cards = Vec::new();
    for item in arr {
        let Some(album) = item.get("album") else {
            continue;
        };
        let Some(raw_id) = album.get("id").and_then(deezer_id_str) else {
            continue;
        };
        if !seen.insert(raw_id.clone()) {
            continue;
        }
        let Some(title) = album
            .get("title")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty())
        else {
            continue;
        };
        let artist = item
            .pointer("/artist/name")
            .and_then(Value::as_str)
            .map(str::trim)
            .unwrap_or_default()
            .to_string();
        let thumbnail_url = extract_deezer_public_image(album);
        cards.push(HomeCard {
            kind: HomeCardKind::Album,
            id: format_deezer_album_id(&raw_id),
            title: title.to_string(),
            subtitle: artist,
            thumbnail_url,
            track: None,
        });
        if cards.len() >= limit {
            break;
        }
    }
    cards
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
            let subtitle = if item_type == "album" {
                data.get("ART_NAME")
                    .or_else(|| item.get("subtitle"))
                    .and_then(Value::as_str)
                    .map(str::trim)
                    .unwrap_or_default()
                    .to_string()
            } else {
                item.get("subtitle")
                    .or_else(|| data.get("ART_NAME"))
                    .and_then(Value::as_str)
                    .map(str::trim)
                    .unwrap_or_default()
                    .to_string()
            };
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

fn is_deezer_non_music_section(section: &Value) -> bool {
    let title = section
        .get("title")
        .and_then(Value::as_str)
        .unwrap_or_default()
        .to_lowercase();
    if title.contains("podcast")
        || title.contains("audiobook")
        || title.contains("sesli kitap")
        || title.contains("подкаст")
        || title.contains("аудиокниг")
    {
        return true;
    }
    if let Some(first) = section
        .get("items")
        .and_then(Value::as_array)
        .and_then(|arr| arr.first())
    {
        let target = first
            .get("target")
            .and_then(Value::as_str)
            .unwrap_or_default()
            .to_ascii_lowercase();
        if target.contains("podcast") || target.contains("audiobook") {
            return true;
        }
    }
    false
}

pub(crate) fn parse_deezer_channel_tiles(val: &Value) -> Vec<MoodCategoryTile> {
    let Some(sections) = val.get("sections").and_then(Value::as_array) else {
        return Vec::new();
    };
    let mut tiles = Vec::new();
    let mut seen_targets = HashSet::new();
    for section in sections {
        if is_deezer_non_music_section(section) {
            continue;
        }
        let Some(items) = section.get("items").and_then(Value::as_array) else {
            continue;
        };
        for item in items {
            let item_type = item
                .get("type")
                .and_then(Value::as_str)
                .unwrap_or_default()
                .to_ascii_lowercase();
            let target = item
                .get("target")
                .and_then(Value::as_str)
                .map(|s| s.trim().trim_start_matches('/'))
                .filter(|s| !s.is_empty());
            if item_type != "channel" && !target.is_some_and(|t| t.starts_with("channels/")) {
                continue;
            }
            let data = item.get("data").unwrap_or(item);
            let title = item
                .get("title")
                .or_else(|| data.get("TITLE"))
                .or_else(|| data.get("NAME"))
                .and_then(Value::as_str)
                .map(str::trim)
                .filter(|s| !s.is_empty());
            let Some(title) = title else {
                continue;
            };
            let Some(target) = target.or_else(|| {
                item.get("item_id")
                    .and_then(Value::as_str)
                    .map(|s| s.trim().trim_start_matches('/'))
                    .filter(|s| !s.is_empty())
            }) else {
                continue;
            };
            let target_lower = target.to_ascii_lowercase();
            if target_lower.contains("podcast") || target_lower.contains("audiobook") {
                continue;
            }
            if !seen_targets.insert(target.to_string()) {
                continue;
            }
            // Deezer music channels expose their curated playlist/editorial cover via
            // `image_linked_item` (`{ md5, type }`); fall back to `pictures[0]` or `data.PICTURE`.
            let (pic_md5, pic_type) = if let Some(md5) = item
                .pointer("/image_linked_item/md5")
                .and_then(Value::as_str)
                .filter(|s| !s.trim().is_empty())
            {
                (
                    Some(md5),
                    item.pointer("/image_linked_item/type")
                        .and_then(Value::as_str)
                        .or(Some("playlist")),
                )
            } else if let Some(md5) = item
                .pointer("/pictures/0/md5")
                .and_then(Value::as_str)
                .filter(|s| !s.trim().is_empty())
            {
                (
                    Some(md5),
                    item.pointer("/pictures/0/type")
                        .and_then(Value::as_str)
                        .or(Some("misc")),
                )
            } else if let Some(md5) = data
                .pointer("/pictures/0/md5")
                .and_then(Value::as_str)
                .filter(|s| !s.trim().is_empty())
            {
                (
                    Some(md5),
                    data.pointer("/pictures/0/type")
                        .and_then(Value::as_str)
                        .or(Some("misc")),
                )
            } else {
                (
                    data.get("PICTURE").and_then(Value::as_str),
                    data.get("PICTURE_TYPE")
                        .and_then(Value::as_str)
                        .or(Some("misc")),
                )
            };
            let thumbnail_url = pic_md5
                .and_then(|m| super::deezer_playlist_pic_url(m, pic_type, 500))
                .or_else(|| extract_deezer_public_image(data));
            let browse_id = format!("{DEEZER_CHANNEL_PREFIX}{target}");
            let idx = tiles.len();
            tiles.push(MoodCategoryTile {
                title: title.to_string(),
                browse_id: browse_id.clone(),
                params: browse_id,
                accent_rgb: DEEZER_GENRE_ACCENTS[idx % DEEZER_GENRE_ACCENTS.len()],
                thumbnail_url,
            });
        }
    }
    tiles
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
            let thumbnail_url = extract_deezer_public_image(g);
            Some((id, title, thumbnail_url))
        })
        .enumerate()
        .map(|(idx, (id, title, thumbnail_url))| {
            let browse_id = format_deezer_genre_id(&id);
            MoodCategoryTile {
                title,
                browse_id: browse_id.clone(),
                params: browse_id,
                accent_rgb: DEEZER_GENRE_ACCENTS[idx % DEEZER_GENRE_ACCENTS.len()],
                thumbnail_url,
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
