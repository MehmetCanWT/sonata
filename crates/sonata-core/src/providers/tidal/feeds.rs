//! Tidal Home, Explore, Moods/Genres, Mixes, and Track/Artist/Endless Radio feeds.

use super::{
    extract_artists_joined, format_tidal_album_id, format_tidal_artist_id, format_tidal_genre_id,
    format_tidal_mix_id, format_tidal_playlist_id, json_id_string, parse_tidal_track,
    tidal_image_url, TidalClient,
};
use crate::providers::catalog::{
    fill_mood_thumbnails_from_shelves, ExploreFeed, HomeCard, HomeCardKind, HomeShelf,
    MoodCategoryTile, MoodChip,
};
use crate::providers::{
    parse_tidal_track_id, Track, TIDAL_ARTIST_PREFIX, TIDAL_ARTIST_RADIO_PREFIX,
    TIDAL_GENRE_PREFIX, TIDAL_MIX_PREFIX,
};
use anyhow::Result;
use serde_json::Value;
use std::collections::{HashMap, HashSet};

const MOOD_ACCENTS: [(u8, u8, u8); 8] = [
    (64, 156, 255),
    (186, 104, 200),
    (77, 182, 172),
    (255, 138, 101),
    (129, 199, 132),
    (240, 98, 146),
    (149, 117, 205),
    (255, 213, 79),
];

impl TidalClient {
    /// Fetches Tidal personalized Home shelves (`/v1/pages/home`) enriched with chart shelves
    /// from `/v1/pages/explore` when Home does not already expose Top Tracks / Top Artists.
    pub async fn fetch_home_feed(&self) -> Result<Vec<HomeShelf>> {
        let phone_q = [("deviceType", "PHONE".to_string())];
        let (home_res, explore_res) = tokio::join!(
            self.get_json("pages/home", &phone_q),
            tokio::time::timeout(
                std::time::Duration::from_secs(4),
                self.get_json("pages/explore", &phone_q),
            ),
        );
        let mut shelves = match home_res {
            Ok(data) => parse_tidal_page_shelves(&data),
            Err(err) => {
                if let Ok(Ok(explore)) = explore_res {
                    return Ok(parse_tidal_page_shelves(&explore));
                }
                return Err(err);
            }
        };
        if let Ok(Ok(explore)) = explore_res {
            let explore_shelves = parse_tidal_page_shelves(&explore);
            if shelves.is_empty() {
                shelves = explore_shelves;
            } else {
                let mut seen_titles: HashSet<String> = shelves
                    .iter()
                    .map(|s| s.title.trim().to_ascii_lowercase())
                    .collect();
                for shelf in explore_shelves {
                    let lower = shelf.title.trim().to_ascii_lowercase();
                    let is_chart = lower.contains("top ")
                        || lower.contains("popular")
                        || lower.contains("chart")
                        || lower.contains("trending");
                    if is_chart && seen_titles.insert(lower) {
                        shelves.push(shelf);
                    }
                }
            }
        }
        Ok(shelves)
    }

    /// Fetches Tidal Explore shelves (plus personalized mixes/stations from Home) and Mood/Genre tiles.
    pub async fn fetch_explore_feed(&self) -> Result<ExploreFeed> {
        let _ = self.ensure_valid_session(false).await?;
        let phone_q = [("deviceType", "PHONE".to_string())];
        let (explore_res, home_res, genres_res, moods_res) = tokio::join!(
            self.get_json("pages/explore", &phone_q),
            tokio::time::timeout(
                std::time::Duration::from_secs(4),
                self.get_json("pages/home", &phone_q),
            ),
            self.get_json("pages/genres", &phone_q),
            self.get_json("pages/moods", &phone_q),
        );
        let mut shelves = explore_res
            .map(|v| parse_tidal_page_shelves(&v))
            .unwrap_or_default();
        if let Ok(Ok(home_val)) = home_res {
            let mut seen_titles: HashSet<String> = shelves
                .iter()
                .map(|s| s.title.trim().to_ascii_lowercase())
                .collect();
            for shelf in parse_tidal_page_shelves(&home_val) {
                let key = shelf.title.trim().to_ascii_lowercase();
                if seen_titles.insert(key) {
                    shelves.push(shelf);
                }
            }
        }
        let mut moods = Vec::new();
        if let Ok(v) = moods_res {
            moods.extend(parse_tidal_category_tiles(&v, 0));
        }
        if let Ok(v) = genres_res {
            let offset = moods.len();
            moods.extend(parse_tidal_category_tiles(&v, offset));
        }
        let mut seen = HashSet::new();
        moods.retain(|m| seen.insert(m.browse_id.clone()));
        fill_mood_thumbnails_from_shelves(&mut moods, &shelves);
        Ok(ExploreFeed { shelves, moods })
    }

    /// Fetches Tidal home mood filter chips sourced from Tidal moods & genres.
    pub async fn fetch_home_mood_chips(&self) -> Result<Vec<MoodChip>> {
        let explore = self.fetch_explore_feed().await?;
        Ok(explore
            .moods
            .into_iter()
            .take(12)
            .map(|tile| MoodChip {
                label: tile.title,
                params: tile.browse_id,
            })
            .collect())
    }

    /// Fetches curated shelves for a Tidal mood/genre page (`tidal:genre:<apiPath>`).
    pub async fn fetch_mood_category(
        &self,
        browse_id: &str,
        params: &str,
    ) -> Result<Vec<HomeShelf>> {
        let raw_path = browse_id
            .trim()
            .strip_prefix(TIDAL_GENRE_PREFIX)
            .or_else(|| params.trim().strip_prefix(TIDAL_GENRE_PREFIX))
            .unwrap_or_else(|| browse_id.trim())
            .trim_start_matches('/');
        if raw_path.is_empty() {
            return self.fetch_home_feed().await;
        }
        let api_path = if raw_path.starts_with("pages/") {
            raw_path.to_string()
        } else {
            format!("pages/{raw_path}")
        };
        let data = self
            .get_json(&api_path, &[("deviceType", "PHONE".to_string())])
            .await?;
        Ok(parse_tidal_page_shelves(&data))
    }

    /// Fetches Tidal My Mixes plus mix/radio/station shelves from Home & Explore for the Radio tab.
    pub async fn fetch_radio_mixes(&self) -> Result<Vec<HomeShelf>> {
        let _ = self.ensure_valid_session(false).await?;
        let phone_q = [("deviceType", "PHONE".to_string())];
        let (mixes_res, home_res, explore_res) = tokio::join!(
            self.get_json("pages/my_collection_my_mixes", &phone_q),
            tokio::time::timeout(
                std::time::Duration::from_secs(4),
                self.get_json("pages/home", &phone_q),
            ),
            tokio::time::timeout(
                std::time::Duration::from_secs(4),
                self.get_json("pages/explore", &phone_q),
            ),
        );
        let mut shelves = Vec::new();
        let mut seen_titles: HashSet<String> = HashSet::new();
        if let Ok(data) = mixes_res {
            for shelf in parse_tidal_page_shelves(&data) {
                let key = shelf.title.trim().to_ascii_lowercase();
                if seen_titles.insert(key) {
                    shelves.push(shelf);
                }
            }
        }
        for page_res in [home_res, explore_res] {
            if let Ok(Ok(page)) = page_res {
                for shelf in parse_tidal_page_shelves(&page) {
                    let lower = shelf.title.trim().to_ascii_lowercase();
                    let has_mix = shelf
                        .cards
                        .iter()
                        .any(|c| c.id.starts_with(TIDAL_MIX_PREFIX))
                        || lower.contains("mix")
                        || lower.contains("radio")
                        || lower.contains("station")
                        || lower.contains("for you")
                        || lower.contains("discovery");
                    if has_mix && seen_titles.insert(lower) {
                        shelves.push(shelf);
                    }
                }
            }
        }
        Ok(shelves)
    }

    /// Fetches a Tidal track radio, artist radio, or mix queue (`tidal:track:*`, `tidal:artist_radio:*`, `tidal:mix:*`).
    pub async fn fetch_radio_queue(&self, seed_id: &str) -> Result<Vec<Track>> {
        let trimmed = seed_id.trim();
        if let Some(track_id) = parse_tidal_track_id(trimmed) {
            let data = self
                .get_json(
                    &format!("tracks/{track_id}/radio"),
                    &[("limit", "50".to_string())],
                )
                .await?;
            return Ok(parse_tidal_items_tracks(&data));
        }
        if let Some(artist_id) = trimmed
            .strip_prefix(TIDAL_ARTIST_RADIO_PREFIX)
            .or_else(|| trimmed.strip_prefix(TIDAL_ARTIST_PREFIX))
        {
            let data = self
                .get_json(
                    &format!("artists/{}/radio", artist_id.trim()),
                    &[("limit", "50".to_string())],
                )
                .await?;
            return Ok(parse_tidal_items_tracks(&data));
        }
        if let Some(mix_id) = trimmed.strip_prefix(TIDAL_MIX_PREFIX) {
            return self.fetch_mix_tracks(mix_id.trim()).await;
        }
        Ok(Vec::new())
    }

    /// Fetches Tidal-only endless continuation tracks from up to 2 Tidal seed tracks with artist diversification.
    pub async fn fetch_endless_radio_queue(
        &self,
        seed_ids: &[String],
        playlist_id: Option<&str>,
        exclude_ids: &[String],
        preferred_artists: &[String],
    ) -> Result<Vec<Track>> {
        let mut valid_seeds: Vec<String> = Vec::new();
        for raw in seed_ids {
            if let Some(tid) = parse_tidal_track_id(raw) {
                if !valid_seeds.iter().any(|s| s == tid) {
                    valid_seeds.push(tid.to_string());
                    if valid_seeds.len() >= 2 {
                        break;
                    }
                }
            }
        }
        let mut candidates = Vec::new();
        if let Some(first) = valid_seeds.first() {
            if let Ok(data) = self
                .get_json(
                    &format!("tracks/{first}/radio"),
                    &[("limit", "35".to_string())],
                )
                .await
            {
                candidates.extend(parse_tidal_items_tracks(&data));
            }
        }
        if let Some(second) = valid_seeds.get(1) {
            if let Ok(data) = self
                .get_json(
                    &format!("tracks/{second}/radio"),
                    &[("limit", "25".to_string())],
                )
                .await
            {
                candidates.extend(parse_tidal_items_tracks(&data));
            }
        }
        if candidates.is_empty() {
            if let Some(mix_id) = playlist_id.and_then(|p| p.trim().strip_prefix(TIDAL_MIX_PREFIX))
            {
                if let Ok(mix_tracks) = self.fetch_mix_tracks(mix_id).await {
                    candidates.extend(mix_tracks);
                }
            }
        }
        Ok(diversify_provider_radio(
            candidates,
            seed_ids,
            exclude_ids,
            preferred_artists,
            15,
        ))
    }

    pub(crate) async fn fetch_mix_tracks(&self, mix_id: &str) -> Result<Vec<Track>> {
        if let Ok(data) = self
            .get_json(
                &format!("mixes/{mix_id}/items"),
                &[("limit", "100".to_string())],
            )
            .await
        {
            let tracks = parse_tidal_items_tracks(&data);
            if !tracks.is_empty() {
                return Ok(tracks);
            }
        }
        let page = self
            .get_json(
                "pages/mix",
                &[
                    ("mixId", mix_id.to_string()),
                    ("deviceType", "PHONE".to_string()),
                ],
            )
            .await?;
        let mut tracks = Vec::new();
        for shelf in parse_tidal_page_shelves(&page) {
            tracks.extend(shelf.tracks);
        }
        Ok(tracks)
    }
}

pub(crate) fn parse_tidal_items_tracks(val: &Value) -> Vec<Track> {
    let items = val
        .get("items")
        .and_then(Value::as_array)
        .or_else(|| val.pointer("/tracks/items").and_then(Value::as_array))
        .or_else(|| val.as_array());
    let Some(arr) = items else {
        return Vec::new();
    };
    let mut seen = HashSet::new();
    arr.iter()
        .filter_map(parse_tidal_track)
        .filter(|t| seen.insert(t.id.clone()))
        .collect()
}

/// Parses Tidal `/v1/pages/*` JSON rows/modules into unified `HomeShelf` entries.
pub(crate) fn parse_tidal_page_shelves(val: &Value) -> Vec<HomeShelf> {
    let Some(rows) = val.get("rows").and_then(Value::as_array) else {
        return Vec::new();
    };
    let mut shelves = Vec::new();
    for row in rows {
        let Some(modules) = row.get("modules").and_then(Value::as_array) else {
            continue;
        };
        for module in modules {
            let title = module
                .get("title")
                .and_then(Value::as_str)
                .map(str::trim)
                .unwrap_or_default()
                .to_string();
            let module_type = module
                .get("type")
                .and_then(Value::as_str)
                .unwrap_or_default();
            let mut tracks = Vec::new();
            let mut cards = Vec::new();

            if let Some(items) = module.pointer("/pagedList/items").and_then(Value::as_array) {
                for item in items {
                    if module_type.contains("TRACK")
                        || (item.get("duration").is_some() && item.get("album").is_some())
                    {
                        if let Some(track) = parse_tidal_track(item) {
                            tracks.push(track);
                        }
                    } else if let Some(card) = parse_tidal_card(item, module_type) {
                        cards.push(card);
                    }
                }
            }
            if let Some(mix) = module.get("mix") {
                if let Some(card) = parse_tidal_card(mix, "MIX_LIST") {
                    cards.push(card);
                }
            }
            if let Some(album) = module.get("album") {
                if let Some(card) = parse_tidal_card(album, "ALBUM_LIST") {
                    cards.push(card);
                }
            }
            if let Some(playlist) = module.get("playlist") {
                if let Some(card) = parse_tidal_card(playlist, "PLAYLIST_LIST") {
                    cards.push(card);
                }
            }

            if !tracks.is_empty() || !cards.is_empty() {
                shelves.push(HomeShelf {
                    title: if title.is_empty() {
                        "Tidal".to_string()
                    } else {
                        title
                    },
                    tracks,
                    cards,
                });
            }
        }
    }
    shelves
}

pub(crate) fn parse_tidal_card(val: &Value, hint_type: &str) -> Option<HomeCard> {
    let item = val.get("item").unwrap_or(val);
    let upper = hint_type.to_ascii_uppercase();

    // Mix card
    if upper.contains("MIX") || item.get("mixType").is_some() {
        let id = item.get("id").and_then(json_id_string)?;
        let title = item
            .get("title")
            .and_then(Value::as_str)?
            .trim()
            .to_string();
        if title.is_empty() {
            return None;
        }
        let subtitle = item
            .get("subTitle")
            .or_else(|| item.get("subtitle"))
            .and_then(Value::as_str)
            .unwrap_or_default()
            .trim()
            .to_string();
        let thumb = item
            .pointer("/images/MEDIUM/url")
            .or_else(|| item.pointer("/images/LARGE/url"))
            .or_else(|| item.pointer("/images/SMALL/url"))
            .and_then(Value::as_str)
            .map(str::to_string)
            .or_else(|| tidal_image_url(item.get("graphic").and_then(Value::as_str), "640x640"));
        return Some(HomeCard {
            kind: HomeCardKind::Playlist,
            id: format_tidal_mix_id(&id),
            title,
            subtitle,
            thumbnail_url: thumb,
            track: None,
        });
    }

    // Playlist card
    if upper.contains("PLAYLIST") || item.get("uuid").is_some() {
        let uuid = item
            .get("uuid")
            .or_else(|| item.get("id"))
            .and_then(json_id_string)?;
        let title = item
            .get("title")
            .and_then(Value::as_str)?
            .trim()
            .to_string();
        if title.is_empty() {
            return None;
        }
        let subtitle = item
            .get("description")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_string)
            .or_else(|| {
                item.get("numberOfTracks")
                    .and_then(Value::as_u64)
                    .map(|n| format!("{n} tracks"))
            })
            .unwrap_or_default();
        let thumb = tidal_image_url(
            item.get("squareImage")
                .or_else(|| item.get("image"))
                .and_then(Value::as_str),
            "640x640",
        );
        return Some(HomeCard {
            kind: HomeCardKind::Playlist,
            id: format_tidal_playlist_id(&uuid),
            title,
            subtitle,
            thumbnail_url: thumb,
            track: None,
        });
    }

    // Artist card
    if upper.contains("ARTIST") || (item.get("name").is_some() && item.get("title").is_none()) {
        let id = item.get("id").and_then(json_id_string)?;
        let name = item.get("name").and_then(Value::as_str)?.trim().to_string();
        if name.is_empty() {
            return None;
        }
        let thumb = tidal_image_url(item.get("picture").and_then(Value::as_str), "480x480");
        return Some(HomeCard {
            kind: HomeCardKind::Artist,
            id: format_tidal_artist_id(&id),
            title: name,
            subtitle: "Artist".to_string(),
            thumbnail_url: thumb,
            track: None,
        });
    }

    // Album card
    if upper.contains("ALBUM")
        || item.get("cover").is_some()
        || item.get("numberOfTracks").is_some()
    {
        let id = item.get("id").and_then(json_id_string)?;
        let title = item
            .get("title")
            .and_then(Value::as_str)?
            .trim()
            .to_string();
        if title.is_empty() {
            return None;
        }
        let artist = extract_artists_joined(item);
        let year = item
            .get("releaseDate")
            .and_then(Value::as_str)
            .and_then(|d| d.get(..4))
            .unwrap_or_default();
        let subtitle = match (artist.is_empty(), year.is_empty()) {
            (false, false) => format!("{artist} · {year}"),
            (false, true) => artist,
            (true, false) => year.to_string(),
            (true, true) => String::new(),
        };
        let thumb = tidal_image_url(item.get("cover").and_then(Value::as_str), "640x640");
        return Some(HomeCard {
            kind: HomeCardKind::Album,
            id: format_tidal_album_id(&id),
            title,
            subtitle,
            thumbnail_url: thumb,
            track: None,
        });
    }

    None
}

/// Extracts Tidal mood/genre navigation links (`PAGE_LINKS` modules) into `MoodCategoryTile`s.
pub(crate) fn parse_tidal_category_tiles(
    val: &Value,
    color_offset: usize,
) -> Vec<MoodCategoryTile> {
    let Some(rows) = val.get("rows").and_then(Value::as_array) else {
        return Vec::new();
    };
    let mut tiles = Vec::new();
    for row in rows {
        let Some(modules) = row.get("modules").and_then(Value::as_array) else {
            continue;
        };
        for module in modules {
            let items = module.pointer("/pagedList/items").and_then(Value::as_array);
            let Some(arr) = items else { continue };
            for item in arr {
                let title = item
                    .get("title")
                    .or_else(|| item.get("name"))
                    .and_then(Value::as_str)
                    .map(str::trim)
                    .filter(|s| !s.is_empty());
                let api_path = item
                    .get("apiPath")
                    .or_else(|| item.get("path"))
                    .and_then(Value::as_str)
                    .map(str::trim)
                    .filter(|s| !s.is_empty());
                if let (Some(title), Some(api_path)) = (title, api_path) {
                    let lower_path = api_path.to_ascii_lowercase();
                    let lower_title = title.to_ascii_lowercase();
                    if lower_path.contains("podcast") || lower_title.contains("podcast") {
                        continue;
                    }
                    let browse_id = format_tidal_genre_id(api_path);
                    let accent = MOOD_ACCENTS[(color_offset + tiles.len()) % MOOD_ACCENTS.len()];
                    let raw_img = item
                        .get("image")
                        .or_else(|| item.get("squareImage"))
                        .or_else(|| item.get("icon"))
                        .and_then(Value::as_str)
                        .or_else(|| item.pointer("/images/MEDIUM/url").and_then(Value::as_str))
                        .or_else(|| item.pointer("/images/LARGE/url").and_then(Value::as_str));
                    let thumbnail_url = raw_img.and_then(|s| {
                        let trimmed = s.trim();
                        if trimmed.is_empty() {
                            None
                        } else if trimmed.starts_with("http://") || trimmed.starts_with("https://")
                        {
                            Some(trimmed.to_string())
                        } else {
                            tidal_image_url(Some(trimmed), "640x640")
                        }
                    });
                    tiles.push(MoodCategoryTile {
                        title: title.to_string(),
                        browse_id: browse_id.clone(),
                        params: browse_id,
                        accent_rgb: accent,
                        thumbnail_url,
                    });
                }
            }
        }
    }
    tiles
}

pub(crate) fn diversify_provider_radio(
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
