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
use anyhow::Result;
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

    /// Fetches personalized Deezer Home shelves driven purely by the listener's taste profile
    /// (Flow, Recently Played, personalized `page.get("home")`, related artists, artist radios &
    /// albums). Falls back to `/chart/0` only when the account has zero taste signals.
    pub async fn fetch_home_feed(&self) -> Result<Vec<HomeShelf>> {
        let _session = self.require_session().await?;
        let lang = self.language.read().await.clone();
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
        let (flow_res, history_res, favorites_res, page_home_res) = tokio::join!(
            self.fetch_flow_tracks(),
            self.fetch_listening_history(),
            self.fetch_favorite_tracks(),
            self.gw_call("page.get", page_home_body),
        );

        let flow_tracks = flow_res.ok().unwrap_or_default();
        let history_tracks = history_res.ok().unwrap_or_default();
        let favorite_tracks = favorites_res.ok().unwrap_or_default();
        let (artist_weights, _) =
            build_taste_artist_weights(&history_tracks, &favorite_tracks, &flow_tracks);
        let user_likes_holiday = history_tracks
            .iter()
            .chain(favorite_tracks.iter())
            .any(is_seasonal_holiday_track);

        let bundle = self
            .fetch_taste_discovery_bundle(&history_tracks, &favorite_tracks, &flow_tracks)
            .await;

        let mut shelves = Vec::new();
        if !flow_tracks.is_empty() {
            shelves.push(HomeShelf {
                title: "Flow".to_string(),
                tracks: flow_tracks.iter().take(12).cloned().collect(),
                cards: Vec::new(),
            });
        }
        if !history_tracks.is_empty() {
            shelves.push(HomeShelf {
                title: "Recently Played".to_string(),
                tracks: history_tracks.iter().take(12).cloned().collect(),
                cards: Vec::new(),
            });
        }
        if let Ok(page_home) = page_home_res {
            for shelf in parse_deezer_page_home_shelves(&page_home) {
                if !is_generic_chart_shelf_title(&shelf.title) {
                    shelves.push(shelf);
                }
            }
        }

        let has_taste_signals = !bundle.tracks.is_empty()
            || !bundle.artists.is_empty()
            || !flow_tracks.is_empty()
            || !history_tracks.is_empty()
            || !favorite_tracks.is_empty();

        if has_taste_signals {
            let mut shown: Vec<Track> = flow_tracks.iter().take(12).cloned().collect();
            shown.extend(history_tracks.iter().take(12).cloned());
            let fresh_tracks = deduplicate_chart_tracks(&shown, bundle.tracks);
            if !fresh_tracks.is_empty() {
                let ranked = rank_regional_tracks_for_taste(
                    fresh_tracks,
                    &artist_weights,
                    &HashSet::new(),
                    user_likes_holiday,
                );
                shelves.push(HomeShelf {
                    title: "Top Tracks".to_string(),
                    tracks: ranked.into_iter().take(20).collect(),
                    cards: Vec::new(),
                });
            }
            if !bundle.artists.is_empty() {
                shelves.push(HomeShelf {
                    title: "Top Artists".to_string(),
                    tracks: Vec::new(),
                    cards: bundle.artists.into_iter().take(16).collect(),
                });
            }
            if !bundle.albums.is_empty() {
                shelves.push(HomeShelf {
                    title: "Top Albums".to_string(),
                    tracks: Vec::new(),
                    cards: bundle.albums.into_iter().take(16).collect(),
                });
            }
        } else if let Ok(chart) = self
            .public_get_json("chart/0", &[("limit", "20".to_string())])
            .await
        {
            let (top_tracks, artist_seeds, chart_albums) = fallback_chart_entries(Some(&chart));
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
            if !chart_albums.is_empty() {
                shelves.push(HomeShelf {
                    title: "Top Albums".to_string(),
                    tracks: Vec::new(),
                    cards: chart_albums,
                });
            }
        }
        Ok(shelves)
    }

    /// Fetches Deezer Explore shelves driven purely by the listener's taste profile
    /// (related artists' top tracks, artist radio discovery, taste albums, personalized
    /// `page.get("home")` shelves, and Flow) plus genre tiles. Falls back to `/chart/0` only
    /// when a brand-new account has zero taste signals.
    pub async fn fetch_explore_feed(&self) -> Result<ExploreFeed> {
        let _session = self.require_session().await?;
        let lang = self.language.read().await.clone();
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

        let (flow_res, history_res, favorites_res, page_home_res, page_channels_res, genres_res) = tokio::join!(
            self.fetch_flow_tracks(),
            self.fetch_listening_history(),
            self.fetch_favorite_tracks(),
            self.gw_call("page.get", page_home_body),
            self.gw_call("page.get", page_channels_body),
            self.public_get_json("genre", &[]),
        );

        let flow_tracks = flow_res.ok().unwrap_or_default();
        let history_tracks = history_res.ok().unwrap_or_default();
        let favorite_tracks = favorites_res.ok().unwrap_or_default();
        let bundle = self
            .fetch_taste_discovery_bundle(&history_tracks, &favorite_tracks, &flow_tracks)
            .await;

        let mut shelves = Vec::new();
        let mut seen_titles: HashSet<String> = HashSet::new();
        let mut push_shelf = |shelf: HomeShelf| {
            let key = shelf.title.trim().to_ascii_lowercase();
            if (!shelf.tracks.is_empty() || !shelf.cards.is_empty()) && seen_titles.insert(key) {
                shelves.push(shelf);
            }
        };

        let has_taste_signals = !bundle.tracks.is_empty()
            || !bundle.artists.is_empty()
            || !flow_tracks.is_empty()
            || !history_tracks.is_empty()
            || !favorite_tracks.is_empty();

        let mut primary_top_tracks: Vec<Track> = Vec::new();
        if has_taste_signals {
            let top_tracks: Vec<Track> = bundle.tracks.into_iter().take(20).collect();
            if !top_tracks.is_empty() {
                primary_top_tracks = top_tracks.clone();
                push_shelf(HomeShelf {
                    title: "Top Tracks".to_string(),
                    tracks: top_tracks,
                    cards: Vec::new(),
                });
            }

            if !bundle.artists.is_empty() {
                push_shelf(HomeShelf {
                    title: "Top Artists".to_string(),
                    tracks: Vec::new(),
                    cards: bundle.artists.into_iter().take(16).collect(),
                });
            }

            if let Ok(page_home) = page_home_res {
                for shelf in parse_deezer_page_home_shelves(&page_home) {
                    if !is_generic_chart_shelf_title(&shelf.title) {
                        push_shelf(shelf);
                    }
                }
            }

            if !bundle.albums.is_empty() {
                push_shelf(HomeShelf {
                    title: "Top Albums".to_string(),
                    tracks: Vec::new(),
                    cards: bundle.albums.into_iter().take(16).collect(),
                });
            }

            if !flow_tracks.is_empty() {
                let deduped_flow = deduplicate_chart_tracks(&primary_top_tracks, flow_tracks);
                if !deduped_flow.is_empty() {
                    push_shelf(HomeShelf {
                        title: "Flow".to_string(),
                        tracks: deduped_flow.into_iter().take(12).collect(),
                        cards: Vec::new(),
                    });
                }
            }
        } else if let Ok(chart) = self
            .public_get_json("chart/0", &[("limit", "20".to_string())])
            .await
        {
            let (top_tracks, artist_seeds, chart_albums) = fallback_chart_entries(Some(&chart));
            if !top_tracks.is_empty() {
                push_shelf(HomeShelf {
                    title: "Top Tracks".to_string(),
                    tracks: top_tracks.into_iter().take(20).collect(),
                    cards: Vec::new(),
                });
            }
            if !artist_seeds.is_empty() {
                let artist_cards = self.resolve_chart_artist_cards(artist_seeds).await;
                if !artist_cards.is_empty() {
                    push_shelf(HomeShelf {
                        title: "Top Artists".to_string(),
                        tracks: Vec::new(),
                        cards: artist_cards,
                    });
                }
            }
            if !chart_albums.is_empty() {
                push_shelf(HomeShelf {
                    title: "Top Albums".to_string(),
                    tracks: Vec::new(),
                    cards: chart_albums,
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
    /// Builds a pure taste-profile discovery bundle (related artists, their top tracks, artist
    /// radios, and albums) strictly from the listener's history, favorites, and Flow.
    async fn fetch_taste_discovery_bundle(
        &self,
        history: &[Track],
        favorites: &[Track],
        flow: &[Track],
    ) -> TasteDiscoveryBundle {
        let (artist_weights, seed_track_ids) = build_taste_artist_weights(history, favorites, flow);
        let user_likes_holiday = history
            .iter()
            .chain(favorites.iter())
            .any(is_seasonal_holiday_track);
        let recent_ids: HashSet<String> = history
            .iter()
            .take(10)
            .map(|t| t.id.clone())
            .filter(|id| !id.is_empty())
            .collect();

        let mut bundle = TasteDiscoveryBundle::default();
        if seed_track_ids.is_empty() {
            bundle.tracks =
                diversify_taste_tracks(flow.to_vec(), &recent_ids, user_likes_holiday, 20);
            return bundle;
        }

        let budget = std::time::Duration::from_millis(3500);
        let client = self.clone();
        let fetched = tokio::time::timeout(budget, async move {
            let mut seed_artist_ids: Vec<String> = Vec::new();
            let mut seen_aid = HashSet::new();
            let mut track_set = tokio::task::JoinSet::new();
            for tid in seed_track_ids.into_iter().take(4) {
                let c = client.clone();
                track_set.spawn(async move {
                    c.public_get_json(&format!("track/{tid}"), &[]).await.ok()
                });
            }
            while let Some(res) = track_set.join_next().await {
                if let Ok(Some(t)) = res {
                    if let Some(aid) = t.pointer("/artist/id").and_then(deezer_id_str) {
                        if seen_aid.insert(aid.clone()) {
                            seed_artist_ids.push(aid);
                        }
                    }
                }
            }

            let mut related_cards = Vec::new();
            let mut related_ids = Vec::new();
            let mut seen_rel = HashSet::new();
            let mut radio_tracks = Vec::new();
            let mut album_cards = Vec::new();
            let mut seen_albums = HashSet::new();

            let mut seed_set = tokio::task::JoinSet::new();
            for aid in seed_artist_ids.into_iter().take(4) {
                let c = client.clone();
                seed_set.spawn(async move {
                    let q6 = [("limit", "6".to_string())];
                    let q15 = [("limit", "15".to_string())];
                    let p_rel = format!("artist/{aid}/related");
                    let p_rad = format!("artist/{aid}/radio");
                    let p_alb = format!("artist/{aid}/albums");
                    let (rel, rad, alb) = tokio::join!(
                        c.public_get_json(&p_rel, &q6),
                        c.public_get_json(&p_rad, &q15),
                        c.public_get_json(&p_alb, &q6),
                    );
                    (rel.ok(), rad.ok(), alb.ok())
                });
            }
            while let Some(res) = seed_set.join_next().await {
                let Ok((rel_opt, rad_opt, alb_opt)) = res else {
                    continue;
                };
                if let Some(rel) = rel_opt {
                    if let Some(arr) = rel.get("data").and_then(Value::as_array) {
                        for item in arr {
                            let Some(rid) = item.get("id").and_then(deezer_id_str) else {
                                continue;
                            };
                            if !seen_rel.insert(rid.clone()) {
                                continue;
                            }
                            let Some(name) = item
                                .get("name")
                                .and_then(Value::as_str)
                                .map(str::trim)
                                .filter(|s| !s.is_empty())
                            else {
                                continue;
                            };
                            let subtitle = item
                                .get("nb_fan")
                                .and_then(Value::as_u64)
                                .filter(|&n| n > 0)
                                .map(super::browse::format_fan_count)
                                .unwrap_or_else(|| "Artist".to_string());
                            related_cards.push(HomeCard {
                                kind: HomeCardKind::Artist,
                                id: format_deezer_artist_id(&rid),
                                title: name.to_string(),
                                subtitle,
                                thumbnail_url: extract_deezer_public_image(item),
                                track: None,
                            });
                            if related_ids.len() < 4 {
                                related_ids.push(rid);
                            }
                        }
                    }
                }
                if let Some(rad) = rad_opt {
                    radio_tracks.extend(parse_deezer_public_track_list(&rad, "/data", None));
                }
                if let Some(alb) = alb_opt {
                    for card in parse_deezer_album_cards(&alb) {
                        let key = card.title.trim().to_ascii_lowercase();
                        if !key.is_empty() && seen_albums.insert(key) {
                            album_cards.push(card);
                        }
                    }
                }
            }

            let mut related_top_tracks = Vec::new();
            let mut rel_set = tokio::task::JoinSet::new();
            for rid in related_ids.into_iter().take(4) {
                let c = client.clone();
                rel_set.spawn(async move {
                    let q5 = [("limit", "5".to_string())];
                    let q3 = [("limit", "3".to_string())];
                    let p_top = format!("artist/{rid}/top");
                    let p_alb = format!("artist/{rid}/albums");
                    let (top, alb) = tokio::join!(
                        c.public_get_json(&p_top, &q5),
                        c.public_get_json(&p_alb, &q3),
                    );
                    (top.ok(), alb.ok())
                });
            }
            while let Some(res) = rel_set.join_next().await {
                let Ok((top_opt, alb_opt)) = res else {
                    continue;
                };
                if let Some(top) = top_opt {
                    related_top_tracks.extend(parse_deezer_public_track_list(&top, "/data", None));
                }
                if let Some(alb) = alb_opt {
                    for card in parse_deezer_album_cards(&alb) {
                        let key = card.title.trim().to_ascii_lowercase();
                        if !key.is_empty() && seen_albums.insert(key) {
                            album_cards.push(card);
                        }
                    }
                }
            }

            (related_cards, related_top_tracks, radio_tracks, album_cards)
        })
        .await;

        let mut raw_tracks = Vec::new();
        if let Ok((rel_cards, rel_top, rad_tracks, alb_cards)) = fetched {
            let rel_names: HashSet<String> = rel_cards
                .iter()
                .map(|c| c.title.trim().to_ascii_lowercase())
                .collect();
            raw_tracks.extend(rel_top);
            raw_tracks.extend(rad_tracks);
            raw_tracks.extend(flow.iter().cloned());
            bundle.artists = rel_cards;
            bundle.albums = rank_cards_for_taste(alb_cards, &artist_weights, &rel_names);
        } else {
            raw_tracks.extend(flow.iter().cloned());
        }
        bundle.tracks = diversify_taste_tracks(raw_tracks, &recent_ids, user_likes_holiday, 20);
        bundle
    }
}

#[derive(Default)]
struct TasteDiscoveryBundle {
    tracks: Vec<Track>,
    artists: Vec<HomeCard>,
    albums: Vec<HomeCard>,
}

fn is_generic_chart_shelf_title(title: &str) -> bool {
    let lower = title.trim().to_ascii_lowercase();
    lower.contains("top 100")
        || lower == "charts"
        || lower == "top worldwide"
        || lower.contains("listeler")
        || lower.contains("чарт")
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

fn normalize_primary_artist(raw: &str) -> String {
    raw.split([',', '&', '/'])
        .next()
        .unwrap_or(raw)
        .split(" feat.")
        .next()
        .unwrap_or(raw)
        .split(" ft.")
        .next()
        .unwrap_or(raw)
        .trim()
        .to_lowercase()
}

pub(crate) fn build_taste_artist_weights(
    history: &[Track],
    favorites: &[Track],
    flow: &[Track],
) -> (HashMap<String, i32>, Vec<String>) {
    let mut weights: HashMap<String, i32> = HashMap::new();
    let mut seed_track_ids: Vec<String> = Vec::new();
    let mut seen_seed_artists: HashSet<String> = HashSet::new();

    for (idx, track) in history.iter().take(40).enumerate() {
        let key = normalize_primary_artist(&track.artist);
        if !key.is_empty() {
            let bonus = (40 - idx as i32).max(2);
            *weights.entry(key.clone()).or_insert(0) += bonus;
            if seed_track_ids.len() < 4 && seen_seed_artists.insert(key) {
                if let Some(tid) = parse_deezer_track_id(&track.id) {
                    seed_track_ids.push(tid.to_string());
                }
            }
        }
    }
    for (idx, track) in favorites.iter().take(40).enumerate() {
        let key = normalize_primary_artist(&track.artist);
        if !key.is_empty() {
            let bonus = (24 - (idx as i32 / 2)).max(4);
            *weights.entry(key.clone()).or_insert(0) += bonus;
            if seed_track_ids.len() < 4 && seen_seed_artists.insert(key) {
                if let Some(tid) = parse_deezer_track_id(&track.id) {
                    seed_track_ids.push(tid.to_string());
                }
            }
        }
    }
    for (idx, track) in flow.iter().take(30).enumerate() {
        let key = normalize_primary_artist(&track.artist);
        if !key.is_empty() {
            let bonus = (16 - (idx as i32 / 2)).max(2);
            *weights.entry(key.clone()).or_insert(0) += bonus;
            if seed_track_ids.len() < 4 && seen_seed_artists.insert(key) {
                if let Some(tid) = parse_deezer_track_id(&track.id) {
                    seed_track_ids.push(tid.to_string());
                }
            }
        }
    }
    (weights, seed_track_ids)
}

pub(crate) fn diversify_taste_tracks(
    tracks: Vec<Track>,
    exclude_ids: &HashSet<String>,
    user_likes_holiday: bool,
    limit: usize,
) -> Vec<Track> {
    let mut seen_ids = HashSet::new();
    let mut seen_keys = HashSet::new();
    let mut artist_counts: HashMap<String, usize> = HashMap::new();
    let mut out = Vec::new();

    for track in tracks {
        if !track.id.is_empty()
            && (exclude_ids.contains(&track.id) || !seen_ids.insert(track.id.clone()))
        {
            continue;
        }
        let key = format!(
            "{}|{}",
            track.title.trim().to_lowercase(),
            track.artist.trim().to_lowercase()
        );
        if key != "|" && !seen_keys.insert(key) {
            continue;
        }
        if !user_likes_holiday && is_seasonal_holiday_track(&track) {
            continue;
        }
        let artist_key = normalize_primary_artist(&track.artist);
        let count = artist_counts.entry(artist_key).or_insert(0);
        if *count >= 2 {
            continue;
        }
        *count += 1;
        out.push(track);
        if out.len() >= limit {
            break;
        }
    }
    out
}

pub(crate) fn is_seasonal_holiday_track(track: &Track) -> bool {
    let t = track.title.to_lowercase();
    const KEYWORDS: &[&str] = &[
        "christmas",
        "xmas",
        "jingle bell",
        "santa claus",
        "merry christmas",
        "happy xmas",
        "winter wonderland",
        "frosty the snowman",
        "silent night",
        "noel",
        "feliz navidad",
    ];
    KEYWORDS.iter().any(|kw| t.contains(kw))
}

pub(crate) fn rank_regional_tracks_for_taste(
    tracks: Vec<Track>,
    artist_weights: &HashMap<String, i32>,
    related_artists: &HashSet<String>,
    user_likes_holiday: bool,
) -> Vec<Track> {
    let mut scored: Vec<(i32, usize, Track)> = tracks
        .into_iter()
        .enumerate()
        .map(|(idx, track)| {
            let artist_key = normalize_primary_artist(&track.artist);
            let mut score = artist_weights.get(&artist_key).copied().unwrap_or(0);
            if score == 0 && related_artists.contains(&artist_key) {
                score += 18;
            }
            if !user_likes_holiday && is_seasonal_holiday_track(&track) && score == 0 {
                score -= 1000;
            }
            (score, idx, track)
        })
        .collect();
    scored.sort_by(|a, b| b.0.cmp(&a.0).then_with(|| a.1.cmp(&b.1)));
    scored.into_iter().map(|(_, _, t)| t).collect()
}

pub(crate) fn rank_cards_for_taste(
    cards: Vec<HomeCard>,
    artist_weights: &HashMap<String, i32>,
    related_artists: &HashSet<String>,
) -> Vec<HomeCard> {
    if artist_weights.is_empty() && related_artists.is_empty() {
        return cards;
    }
    let mut scored: Vec<(i32, usize, HomeCard)> = cards
        .into_iter()
        .enumerate()
        .map(|(idx, card)| {
            let title_key = normalize_primary_artist(&card.title);
            let subtitle_key = normalize_primary_artist(&card.subtitle);
            let mut score = artist_weights
                .get(&title_key)
                .copied()
                .max(artist_weights.get(&subtitle_key).copied())
                .unwrap_or(0);
            if score == 0 {
                let haystack = format!("{} {}", card.title, card.subtitle).to_lowercase();
                for (artist, weight) in artist_weights {
                    if artist.len() >= 3 && haystack.contains(artist) {
                        score = score.max(*weight);
                    }
                }
            }
            if score == 0
                && (related_artists.contains(&title_key) || related_artists.contains(&subtitle_key))
            {
                score = 18;
            }
            (score, idx, card)
        })
        .collect();
    scored.sort_by(|a, b| b.0.cmp(&a.0).then_with(|| a.1.cmp(&b.1)));
    scored.into_iter().map(|(_, _, c)| c).collect()
}

fn deduplicate_chart_tracks(primary: &[Track], secondary: Vec<Track>) -> Vec<Track> {
    let seen_ids: HashSet<&str> = primary
        .iter()
        .map(|t| t.id.trim())
        .filter(|id| !id.is_empty())
        .collect();
    let seen_keys: HashSet<String> = primary
        .iter()
        .map(|t| {
            format!(
                "{}|{}",
                t.title.trim().to_lowercase(),
                t.artist.trim().to_lowercase()
            )
        })
        .filter(|k| k != "|")
        .collect();
    secondary
        .into_iter()
        .filter(|t| {
            let id = t.id.trim();
            let key = format!(
                "{}|{}",
                t.title.trim().to_lowercase(),
                t.artist.trim().to_lowercase()
            );
            (id.is_empty() || !seen_ids.contains(id)) && (key == "|" || !seen_keys.contains(&key))
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::deduplicate_chart_tracks;
    use crate::providers::{ProviderSource, Track};

    fn test_track(id: &str, title: &str, artist: &str) -> Track {
        Track {
            id: id.to_string(),
            title: title.to_string(),
            artist: artist.to_string(),
            album: "Test Album".to_string(),
            duration_secs: Some(180),
            thumbnail_url: None,
            source: ProviderSource::Deezer,
            audio_badge: None,
            set_video_id: None,
            liked: false,
            album_id: None,
            is_explicit: false,
        }
    }

    #[test]
    fn deduplicate_chart_tracks_filters_matching_ids_and_title_artist() {
        let primary = vec![
            test_track("dz-1", "Test Song One", "Test Artist A"),
            test_track("dz-2", "Test Song Two", "Test Artist B"),
        ];
        let secondary = vec![
            test_track("dz-1", "Test Song One", "Test Artist A"),
            test_track("dz-99", "  test song two ", "TEST ARTIST B"),
            test_track("dz-3", "Test Song Three", "Test Artist C"),
        ];
        let deduped = deduplicate_chart_tracks(&primary, secondary);
        assert_eq!(deduped.len(), 1);
        assert_eq!(deduped[0].id, "dz-3");
    }
}
