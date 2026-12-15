//! Tidal search, album/playlist/mix track browsing, and full Artist page assembly.

use super::feeds::{parse_tidal_card, parse_tidal_items_tracks};
use super::{
    format_tidal_album_id, format_tidal_artist_id, format_tidal_artist_radio_id, json_id_string,
    tidal_image_url, TidalClient,
};
use crate::providers::catalog::HomeShelf;
use crate::providers::catalog::{ArtistPage, HomeCard};
use crate::providers::{
    Track, TIDAL_ALBUM_PREFIX, TIDAL_ARTIST_PREFIX, TIDAL_ARTIST_RADIO_PREFIX, TIDAL_LIKED_ID,
    TIDAL_MIX_PREFIX, TIDAL_PLAYLIST_PREFIX,
};
use anyhow::{anyhow, Result};
use serde_json::Value;

impl TidalClient {
    /// Searches Tidal tracks for `query`, sorted by popularity descending.
    pub async fn search_songs(&self, query: &str) -> Result<Vec<Track>> {
        let q = query.trim();
        if q.is_empty() {
            return Ok(Vec::new());
        }
        let data = self
            .get_json(
                "search/tracks",
                &[("query", q.to_string()), ("limit", "30".to_string())],
            )
            .await?;
        let sorted = sort_tidal_items_by_popularity(&data);
        Ok(parse_tidal_items_tracks(&sorted))
    }

    pub(crate) async fn search_catalog(&self, q: &str) -> Result<HomeShelf> {
        let params = [("query", q.to_string()), ("limit", "20".to_string())];
        let (tracks, artists, albums, playlists) = tokio::join!(
            self.search_songs(q),
            self.get_json("search/artists", &params),
            self.get_json("search/albums", &params),
            self.get_json("search/playlists", &params),
        );
        let mut cards = Vec::new();
        if let Ok(data) = artists {
            let sorted = sort_tidal_items_by_popularity(&data);
            cards.extend(
                sorted["items"]
                    .as_array()
                    .into_iter()
                    .flatten()
                    .filter_map(|v| parse_tidal_card(v, "ARTIST_LIST")),
            );
        }
        if let Ok(data) = albums {
            let sorted = sort_tidal_items_by_popularity(&data);
            cards.extend(
                sorted["items"]
                    .as_array()
                    .into_iter()
                    .flatten()
                    .filter_map(|v| parse_tidal_card(v, "ALBUM_LIST")),
            );
        }
        if let Ok(data) = playlists {
            let sorted = sort_tidal_items_by_popularity(&data);
            cards.extend(
                sorted["items"]
                    .as_array()
                    .into_iter()
                    .flatten()
                    .filter_map(|v| parse_tidal_card(v, "PLAYLIST_LIST")),
            );
        }
        // One unavailable category must not hide successful results from the others.
        let tracks = if cards.is_empty() {
            tracks?
        } else {
            tracks.unwrap_or_default()
        };
        Ok(HomeShelf {
            title: q.into(),
            tracks,
            cards,
        })
    }

    /// Resolves an artist name to its canonical `tidal:artist:<id>` browse ID.
    pub async fn resolve_artist_browse_id(&self, name: &str) -> Result<Option<String>> {
        let primary = name.split([',', '&', '•']).next().unwrap_or(name).trim();
        if primary.is_empty() {
            return Ok(None);
        }
        let data = self
            .get_json(
                "search/artists",
                &[("query", primary.to_string()), ("limit", "10".to_string())],
            )
            .await?;
        let items = data
            .get("items")
            .and_then(Value::as_array)
            .map(Vec::as_slice)
            .unwrap_or(&[]);
        let target = primary.to_ascii_lowercase();
        let exact = items
            .iter()
            .filter(|a| {
                a.get("name")
                    .and_then(Value::as_str)
                    .is_some_and(|n| n.trim().to_ascii_lowercase() == target)
            })
            .max_by_key(|a| a.get("popularity").and_then(Value::as_u64).unwrap_or(0));
        let picked = exact.or_else(|| {
            items
                .iter()
                .max_by_key(|a| a.get("popularity").and_then(Value::as_u64).unwrap_or(0))
        });
        Ok(picked
            .and_then(|a| a.get("id"))
            .and_then(json_id_string)
            .map(|id| format_tidal_artist_id(&id)))
    }

    /// Resolves an album title + artist name to its canonical `tidal:album:<id>` browse ID.
    pub async fn resolve_album_browse_id(
        &self,
        album_name: &str,
        artist_name: &str,
    ) -> Result<Option<String>> {
        let q = format!("{} {}", artist_name.trim(), album_name.trim());
        let q = q.trim();
        if q.is_empty() {
            return Ok(None);
        }
        let data = self
            .get_json(
                "search/albums",
                &[("query", q.to_string()), ("limit", "10".to_string())],
            )
            .await?;
        let items = data
            .get("items")
            .and_then(Value::as_array)
            .map(Vec::as_slice)
            .unwrap_or(&[]);
        let album_lower = album_name.trim().to_ascii_lowercase();
        let exact = items.iter().find(|al| {
            al.get("title")
                .and_then(Value::as_str)
                .is_some_and(|t| t.trim().to_ascii_lowercase() == album_lower)
        });
        let picked = exact.or_else(|| items.first());
        Ok(picked
            .and_then(|a| a.get("id"))
            .and_then(json_id_string)
            .map(|id| format_tidal_album_id(&id)))
    }

    /// Fetches all tracks for a Tidal album, playlist, mix, liked library, or artist radio.
    pub async fn fetch_collection_tracks(&self, browse_id: &str) -> Result<Vec<Track>> {
        let trimmed = browse_id.trim();
        if trimmed == TIDAL_LIKED_ID {
            return self.fetch_favorite_tracks().await;
        }
        if let Some(album_id) = trimmed.strip_prefix(TIDAL_ALBUM_PREFIX) {
            let data = self
                .get_json(
                    &format!("albums/{}/tracks", album_id.trim()),
                    &[("limit", "100".to_string())],
                )
                .await?;
            return Ok(parse_tidal_items_tracks(&data));
        }
        if let Some(playlist_uuid) = trimmed.strip_prefix(TIDAL_PLAYLIST_PREFIX) {
            let data = self
                .get_json(
                    &format!("playlists/{}/items", playlist_uuid.trim()),
                    &[("limit", "100".to_string())],
                )
                .await?;
            return Ok(parse_tidal_items_tracks(&data));
        }
        if let Some(mix_id) = trimmed.strip_prefix(TIDAL_MIX_PREFIX) {
            return self.fetch_mix_tracks(mix_id.trim()).await;
        }
        if let Some(artist_id) = trimmed.strip_prefix(TIDAL_ARTIST_RADIO_PREFIX) {
            let data = self
                .get_json(
                    &format!("artists/{}/radio", artist_id.trim()),
                    &[("limit", "50".to_string())],
                )
                .await?;
            return Ok(parse_tidal_items_tracks(&data));
        }
        Err(anyhow!("Unsupported Tidal collection ID `{browse_id}`"))
    }

    /// Fetches a full Tidal artist page (bio, top tracks, albums, similar artists, and artist radio ID).
    pub async fn fetch_artist_page(&self, browse_id: &str) -> Result<ArtistPage> {
        let raw_id = browse_id
            .trim()
            .strip_prefix(TIDAL_ARTIST_PREFIX)
            .unwrap_or_else(|| browse_id.trim());
        if raw_id.is_empty() || !raw_id.bytes().all(|b| b.is_ascii_digit()) {
            return Err(anyhow!("Invalid Tidal artist ID `{browse_id}`"));
        }
        let artist_path = format!("artists/{raw_id}");
        let bio_path = format!("artists/{raw_id}/bio");
        let top_path = format!("artists/{raw_id}/toptracks");
        let albums_path = format!("artists/{raw_id}/albums");
        let similar_path = format!("artists/{raw_id}/similar");
        let top_q = [("limit", "20".to_string())];
        let albums_q = [("limit", "30".to_string())];
        let similar_q = [("limit", "15".to_string())];
        let (artist_res, bio_res, top_res, albums_res, similar_res, is_followed) = tokio::join!(
            self.get_json(&artist_path, &[]),
            self.get_json(&bio_path, &[]),
            self.get_json(&top_path, &top_q),
            self.get_json(&albums_path, &albums_q),
            self.get_json(&similar_path, &similar_q),
            self.is_artist_followed(raw_id),
        );
        let artist_json = artist_res?;
        let bio_json = bio_res.ok();
        let top_json = top_res.unwrap_or(Value::Null);
        let albums_json = albums_res.unwrap_or(Value::Null);
        let similar_json = similar_res.unwrap_or(Value::Null);

        let mut page = parse_tidal_artist_page(
            raw_id,
            &artist_json,
            bio_json.as_ref(),
            &top_json,
            &albums_json,
            &similar_json,
        );
        page.is_subscribed = is_followed;
        Ok(page)
    }

    /// Resolves an artist name on Tidal and fetches their full `ArtistPage`.
    pub async fn fetch_artist_by_name(&self, name: &str) -> Result<ArtistPage> {
        let id = self
            .resolve_artist_browse_id(name)
            .await?
            .ok_or_else(|| anyhow!("Tidal artist `{name}` was not found"))?;
        self.fetch_artist_page(&id).await
    }
}

pub(crate) fn parse_tidal_artist_page(
    raw_id: &str,
    artist_json: &Value,
    bio_json: Option<&Value>,
    top_json: &Value,
    albums_json: &Value,
    similar_json: &Value,
) -> ArtistPage {
    let canonical_id = format_tidal_artist_id(raw_id);
    let name = artist_json
        .get("name")
        .and_then(Value::as_str)
        .unwrap_or("Artist")
        .trim()
        .to_string();
    let thumbnail_url = tidal_image_url(
        artist_json.get("picture").and_then(Value::as_str),
        "750x750",
    );
    let description = bio_json
        .and_then(|b| b.get("text").and_then(Value::as_str))
        .map(strip_tidal_wimp_links)
        .filter(|s| !s.is_empty());
    let popular_tracks = parse_tidal_items_tracks(top_json);
    let releases: Vec<HomeCard> = albums_json
        .get("items")
        .and_then(Value::as_array)
        .map(|arr| {
            arr.iter()
                .filter_map(|v| parse_tidal_card(v, "ALBUM_LIST"))
                .collect()
        })
        .unwrap_or_default();
    let latest_release = releases.first().cloned();
    let related_artists: Vec<HomeCard> = similar_json
        .get("items")
        .and_then(Value::as_array)
        .map(|arr| {
            arr.iter()
                .filter_map(|v| parse_tidal_card(v, "ARTIST_LIST"))
                .collect()
        })
        .unwrap_or_default();

    let radio_id = format_tidal_artist_radio_id(raw_id);
    ArtistPage {
        id: canonical_id.clone(),
        channel_id: Some(canonical_id),
        is_subscribed: false,
        name,
        subtitle: "Tidal Artist".to_string(),
        description,
        subscribers: None,
        monthly_listeners: None,
        thumbnail_url,
        shuffle_playlist_id: Some(radio_id.clone()),
        radio_playlist_id: Some(radio_id),
        latest_release,
        popular_tracks,
        releases,
        related_artists,
    }
}

fn sort_tidal_items_by_popularity(val: &Value) -> Value {
    let Some(arr) = val.get("items").and_then(Value::as_array) else {
        return val.clone();
    };
    let mut items = arr.clone();
    items.sort_by_key(|item| {
        std::cmp::Reverse(item.get("popularity").and_then(Value::as_u64).unwrap_or(0))
    });
    serde_json::json!({ "items": items })
}

/// Strips `[wimpLink ...]` markup tags from Tidal artist biographies.
fn strip_tidal_wimp_links(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    let mut rest = raw;
    while let Some(start) = rest.find("[wimpLink") {
        out.push_str(&rest[..start]);
        let after = &rest[start..];
        if let Some(end) = after.find(']') {
            rest = &after[end + 1..];
        } else {
            break;
        }
    }
    out.push_str(rest);
    out.replace("[/wimpLink]", "").trim().to_string()
}
