//! Qobuz catalog search, album/playlist/liked track browsing, and full Artist page assembly.

use super::feeds::{
    parse_qobuz_album_cards, parse_qobuz_artist_cards, parse_qobuz_artist_top_tracks,
    parse_qobuz_playlist_cards,
};
use super::{
    extract_qobuz_image, format_qobuz_album_id, format_qobuz_artist_id,
    format_qobuz_artist_radio_id, parse_qobuz_track, qobuz_id_str, QobuzClient,
};
use crate::providers::catalog::ArtistPage;
use crate::providers::catalog::HomeShelf;
use crate::providers::{
    Track, QOBUZ_ALBUM_PREFIX, QOBUZ_ARTIST_PREFIX, QOBUZ_ARTIST_RADIO_PREFIX, QOBUZ_LIKED_ID,
    QOBUZ_PLAYLIST_PREFIX,
};
use anyhow::{anyhow, Result};
use serde_json::Value;
use std::collections::HashSet;

impl QobuzClient {
    /// Searches Qobuz tracks for `query`.
    pub async fn search_songs(&self, query: &str) -> Result<Vec<Track>> {
        let q = query.trim();
        if q.is_empty() {
            return Ok(Vec::new());
        }
        Ok(self.search_catalog(q).await?.tracks)
    }

    pub(crate) async fn search_catalog(&self, q: &str) -> Result<HomeShelf> {
        let data = self
            .get_json(
                "catalog/search",
                &[("query", q.to_string()), ("limit", "30".to_string())],
            )
            .await?;
        let sorted_artists = sort_qobuz_section_desc(&data, "artists", |item| {
            item.get("albums_count")
                .and_then(Value::as_u64)
                .unwrap_or(0)
        });
        let sorted_albums = sort_qobuz_section_desc(&data, "albums", |item| {
            item.get("popularity").and_then(Value::as_u64).unwrap_or(0)
        });
        let sorted_playlists = sort_qobuz_section_desc(&data, "playlists", |item| {
            item.get("users_count")
                .or_else(|| item.get("tracks_count"))
                .and_then(Value::as_u64)
                .unwrap_or(0)
        });
        let sorted_tracks = sort_qobuz_section_desc(&data, "tracks", |item| {
            item.get("popularity").and_then(Value::as_u64).unwrap_or(0)
        });
        let mut cards = parse_qobuz_artist_cards(&sorted_artists);
        cards.extend(parse_qobuz_album_cards(&sorted_albums));
        cards.extend(parse_qobuz_playlist_cards(&sorted_playlists));
        Ok(HomeShelf {
            title: q.into(),
            tracks: parse_qobuz_track_list(&sorted_tracks, "/tracks/items", None),
            cards,
        })
    }

    /// Resolves an artist name to its canonical `qobuz:artist:<id>` browse ID.
    pub async fn resolve_artist_browse_id(&self, name: &str) -> Result<Option<String>> {
        let primary = name.split([',', '&', '•']).next().unwrap_or(name).trim();
        if primary.is_empty() {
            return Ok(None);
        }
        let data = self
            .get_json(
                "catalog/search",
                &[
                    ("query", primary.to_string()),
                    ("type", "artists".to_string()),
                    ("limit", "5".to_string()),
                ],
            )
            .await?;
        let items = data
            .pointer("/artists/items")
            .and_then(Value::as_array)
            .map(Vec::as_slice)
            .unwrap_or(&[]);
        let target = primary.to_ascii_lowercase();
        let exact = items.iter().find(|a| {
            a.get("name")
                .and_then(Value::as_str)
                .is_some_and(|n| n.trim().to_ascii_lowercase() == target)
        });
        let picked = exact.or_else(|| items.first());
        Ok(picked
            .and_then(|a| a.get("id"))
            .and_then(qobuz_id_str)
            .map(|id| format_qobuz_artist_id(&id)))
    }

    /// Resolves an album title + artist name to its canonical `qobuz:album:<id>` browse ID.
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
                "catalog/search",
                &[
                    ("query", q.to_string()),
                    ("type", "albums".to_string()),
                    ("limit", "10".to_string()),
                ],
            )
            .await?;
        let items = data
            .pointer("/albums/items")
            .and_then(Value::as_array)
            .map(Vec::as_slice)
            .unwrap_or(&[]);
        let target = album_name.trim().to_ascii_lowercase();
        let exact = items.iter().find(|al| {
            al.get("title")
                .and_then(Value::as_str)
                .is_some_and(|t| t.trim().to_ascii_lowercase() == target)
        });
        let picked = exact.or_else(|| items.first());
        Ok(picked
            .and_then(|a| a.get("id"))
            .and_then(qobuz_id_str)
            .map(|id| format_qobuz_album_id(&id)))
    }

    /// Fetches all tracks for a Qobuz album, playlist, liked library, or similar-artist radio.
    pub async fn fetch_collection_tracks(&self, browse_id: &str) -> Result<Vec<Track>> {
        let trimmed = browse_id.trim();
        if trimmed == QOBUZ_LIKED_ID {
            return self.fetch_favorite_tracks().await;
        }
        if let Some(album_id) = trimmed.strip_prefix(QOBUZ_ALBUM_PREFIX) {
            let data = self
                .get_json("album/get", &[("album_id", album_id.trim().to_string())])
                .await?;
            return Ok(parse_qobuz_track_list(&data, "/tracks/items", Some(&data)));
        }
        if let Some(playlist_id) = trimmed.strip_prefix(QOBUZ_PLAYLIST_PREFIX) {
            let data = self
                .get_json(
                    "playlist/get",
                    &[
                        ("playlist_id", playlist_id.trim().to_string()),
                        ("extra", "tracks".to_string()),
                        ("limit", "200".to_string()),
                    ],
                )
                .await?;
            return Ok(parse_qobuz_track_list(&data, "/tracks/items", None));
        }
        if let Some(artist_id) = trimmed.strip_prefix(QOBUZ_ARTIST_RADIO_PREFIX) {
            return self
                .fetch_radio_queue(&format_qobuz_artist_radio_id(artist_id))
                .await;
        }
        Err(anyhow!("Unsupported Qobuz collection ID `{browse_id}`"))
    }

    /// Fetches a full Qobuz artist page (bio, popular tracks, releases, similar artists, and artist radio).
    pub async fn fetch_artist_page(&self, browse_id: &str) -> Result<ArtistPage> {
        let raw_id = browse_id
            .trim()
            .strip_prefix(QOBUZ_ARTIST_PREFIX)
            .unwrap_or_else(|| browse_id.trim());
        if raw_id.is_empty() || !raw_id.bytes().all(|b| b.is_ascii_digit()) {
            return Err(anyhow!("Invalid Qobuz artist ID `{browse_id}`"));
        }
        let q_artist = [
            ("artist_id", raw_id.to_string()),
            ("extra", "albums,tracks_appears_on".to_string()),
            ("limit", "30".to_string()),
        ];
        let q_similar = [
            ("artist_id", raw_id.to_string()),
            ("limit", "15".to_string()),
        ];
        let (artist_res, similar_res, is_followed) = tokio::join!(
            self.get_json("artist/get", &q_artist),
            self.get_json("artist/getSimilarArtists", &q_similar),
            self.is_artist_followed(raw_id),
        );
        let artist_json = artist_res?;
        let similar_json = similar_res.unwrap_or(Value::Null);
        let mut page = parse_qobuz_artist_page(raw_id, &artist_json, &similar_json);
        page.is_subscribed = is_followed;
        Ok(page)
    }

    pub async fn fetch_artist_by_name(&self, name: &str) -> Result<ArtistPage> {
        let id = self
            .resolve_artist_browse_id(name)
            .await?
            .ok_or_else(|| anyhow!("Qobuz artist `{name}` was not found"))?;
        self.fetch_artist_page(&id).await
    }
}

pub(crate) fn parse_qobuz_track_list(
    val: &Value,
    pointer: &str,
    fallback_album: Option<&Value>,
) -> Vec<Track> {
    let Some(arr) = val.pointer(pointer).and_then(Value::as_array) else {
        return Vec::new();
    };
    let mut seen = HashSet::new();
    arr.iter()
        .filter_map(|item| parse_qobuz_track(item, fallback_album))
        .filter(|t| seen.insert(t.id.clone()))
        .collect()
}

pub(crate) fn parse_qobuz_artist_page(
    raw_id: &str,
    artist_json: &Value,
    similar_json: &Value,
) -> ArtistPage {
    let canonical_id = format_qobuz_artist_id(raw_id);
    let name = artist_json
        .get("name")
        .and_then(Value::as_str)
        .unwrap_or("Artist")
        .trim()
        .to_string();
    let thumbnail_url = artist_json.get("image").and_then(extract_qobuz_image);
    let description = artist_json
        .pointer("/biography/summary")
        .or_else(|| artist_json.pointer("/biography/content"))
        .and_then(Value::as_str)
        .map(strip_basic_html_tags)
        .filter(|s| !s.is_empty());
    let popular_tracks = parse_qobuz_artist_top_tracks(artist_json);
    let releases = parse_qobuz_album_cards(artist_json);
    let latest_release = releases.first().cloned();
    let related_artists = parse_qobuz_artist_cards(similar_json);
    let radio_id = format_qobuz_artist_radio_id(raw_id);

    ArtistPage {
        id: canonical_id.clone(),
        channel_id: Some(canonical_id),
        is_subscribed: false,
        name,
        subtitle: "Qobuz Artist".to_string(),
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

fn sort_qobuz_section_desc<F>(val: &Value, section: &str, key: F) -> Value
where
    F: Fn(&Value) -> u64,
{
    let Some(arr) = val
        .get(section)
        .and_then(|s| s.get("items"))
        .and_then(Value::as_array)
    else {
        return val.clone();
    };
    let mut items = arr.clone();
    items.sort_by_key(|item| std::cmp::Reverse(key(item)));
    serde_json::json!({ section: { "items": items } })
}

fn strip_basic_html_tags(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    let mut inside_tag = false;
    for ch in raw.chars() {
        match ch {
            '<' => inside_tag = true,
            '>' => inside_tag = false,
            _ if !inside_tag => out.push(ch),
            _ => {}
        }
    }
    out.split_whitespace().collect::<Vec<_>>().join(" ")
}
