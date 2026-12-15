//! Deezer catalog search, album/playlist/liked/Flow browsing, and full Artist page assembly.

use super::feeds::{
    parse_deezer_album_cards, parse_deezer_artist_cards, parse_deezer_playlist_cards,
};
use super::{
    deezer_id_str, extract_deezer_public_image, format_deezer_album_id, format_deezer_artist_id,
    format_deezer_artist_radio_id, parse_deezer_gw_track, parse_deezer_public_track, DeezerClient,
};
use crate::providers::catalog::ArtistPage;
use crate::providers::catalog::HomeShelf;
use crate::providers::{
    Track, DEEZER_ALBUM_PREFIX, DEEZER_ARTIST_PREFIX, DEEZER_ARTIST_RADIO_PREFIX, DEEZER_FLOW_ID,
    DEEZER_LIKED_ID, DEEZER_MIX_PREFIX, DEEZER_PLAYLIST_PREFIX,
};
use anyhow::{anyhow, Result};
use serde_json::{json, Value};
use std::collections::HashSet;

impl DeezerClient {
    /// Searches Deezer tracks for `query`, ranked by popularity (`rank` descending).
    pub async fn search_songs(&self, query: &str) -> Result<Vec<Track>> {
        let q = query.trim();
        if q.is_empty() {
            return Ok(Vec::new());
        }
        let data = self
            .public_get_json(
                "search/track",
                &[
                    ("q", q.to_string()),
                    ("limit", "30".to_string()),
                    ("order", "RANKING".to_string()),
                ],
            )
            .await?;
        let sorted = sort_deezer_data_desc(&data, |item| {
            item.get("rank").and_then(Value::as_u64).unwrap_or(0)
        });
        Ok(parse_deezer_public_track_list(&sorted, "/data", None))
    }

    pub(crate) async fn search_catalog(&self, q: &str) -> Result<HomeShelf> {
        let params = [
            ("q", q.to_string()),
            ("limit", "20".to_string()),
            ("order", "RANKING".to_string()),
        ];
        let (tracks, artists, albums, playlists) = tokio::join!(
            self.search_songs(q),
            self.public_get_json("search/artist", &params),
            self.public_get_json("search/album", &params),
            self.public_get_json("search/playlist", &params),
        );
        let mut cards = Vec::new();
        if let Ok(data) = artists {
            let sorted = sort_deezer_data_desc(&data, |item| {
                item.get("nb_fan").and_then(Value::as_u64).unwrap_or(0)
            });
            cards.extend(parse_deezer_artist_cards(&sorted));
        }
        if let Ok(data) = albums {
            cards.extend(parse_deezer_album_cards(&data));
        }
        if let Ok(data) = playlists {
            let sorted = sort_deezer_data_desc(&data, |item| {
                let fans = item.get("fans").and_then(Value::as_u64).unwrap_or(0);
                let tracks = item.get("nb_tracks").and_then(Value::as_u64).unwrap_or(0);
                fans.saturating_mul(1_000).saturating_add(tracks)
            });
            cards.extend(parse_deezer_playlist_cards(&sorted));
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

    /// Resolves an artist name to its canonical `deezer:artist:<id>` browse ID.
    pub async fn resolve_artist_browse_id(&self, name: &str) -> Result<Option<String>> {
        let primary = name.split([',', '&', '•']).next().unwrap_or(name).trim();
        if primary.is_empty() {
            return Ok(None);
        }
        let data = self
            .public_get_json(
                "search/artist",
                &[
                    ("q", primary.to_string()),
                    ("limit", "10".to_string()),
                    ("order", "RANKING".to_string()),
                ],
            )
            .await?;
        let items = data
            .get("data")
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
            .max_by_key(|a| a.get("nb_fan").and_then(Value::as_u64).unwrap_or(0));
        let picked = exact.or_else(|| {
            items
                .iter()
                .max_by_key(|a| a.get("nb_fan").and_then(Value::as_u64).unwrap_or(0))
        });
        Ok(picked
            .and_then(|a| a.get("id"))
            .and_then(deezer_id_str)
            .map(|id| format_deezer_artist_id(&id)))
    }

    /// Resolves an album title + artist name to its canonical `deezer:album:<id>` browse ID.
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
            .public_get_json(
                "search/album",
                &[("q", q.to_string()), ("limit", "10".to_string())],
            )
            .await?;
        let items = data
            .get("data")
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
            .and_then(deezer_id_str)
            .map(|id| format_deezer_album_id(&id)))
    }

    /// Fetches all tracks for a Deezer album, playlist, Flow, liked library, mix, or artist radio.
    pub async fn fetch_collection_tracks(&self, browse_id: &str) -> Result<Vec<Track>> {
        let trimmed = browse_id.trim();
        if trimmed == DEEZER_LIKED_ID {
            return self.fetch_favorite_tracks().await;
        }
        if trimmed == DEEZER_FLOW_ID {
            return self.fetch_flow_tracks().await;
        }
        if let Some(album_id) = trimmed.strip_prefix(DEEZER_ALBUM_PREFIX) {
            let raw_id = album_id.trim();
            let album_path = format!("album/{raw_id}");
            let tracks_path = format!("album/{raw_id}/tracks");
            let q_tracks = [("limit", "200".to_string())];
            let (album_res, tracks_res) = tokio::join!(
                self.public_get_json(&album_path, &[]),
                self.public_get_json(&tracks_path, &q_tracks),
            );
            let album_json = album_res.ok();
            if let Ok(tracks_json) = tracks_res {
                let list =
                    parse_deezer_public_track_list(&tracks_json, "/data", album_json.as_ref());
                if !list.is_empty() {
                    return Ok(list);
                }
            }
            if let Some(album_data) = album_json {
                return Ok(parse_deezer_public_track_list(
                    &album_data,
                    "/tracks/data",
                    Some(&album_data),
                ));
            }
            return Err(anyhow!("Failed to load Deezer album `{raw_id}`"));
        }
        if let Some(playlist_id) = trimmed.strip_prefix(DEEZER_PLAYLIST_PREFIX) {
            let raw_id = playlist_id.trim();
            if let Ok(public_tracks) = self
                .public_get_json(
                    &format!("playlist/{raw_id}/tracks"),
                    &[("limit", "200".to_string())],
                )
                .await
            {
                let list = parse_deezer_public_track_list(&public_tracks, "/data", None);
                if !list.is_empty() {
                    return Ok(list);
                }
            }
            // Private playlists require authenticated gw-light.php `playlist.getSongs`.
            let gw_data = self
                .gw_call(
                    "playlist.getSongs",
                    json!({
                        "playlist_id": raw_id,
                        "nb": 200,
                        "start": 0,
                    }),
                )
                .await?;
            return Ok(parse_deezer_gw_track_list(&gw_data));
        }
        if let Some(mix_id) = trimmed.strip_prefix(DEEZER_MIX_PREFIX) {
            let raw_id = mix_id.trim();
            let data = self
                .public_get_json(
                    &format!("radio/{raw_id}/tracks"),
                    &[("limit", "40".to_string())],
                )
                .await?;
            return Ok(parse_deezer_public_track_list(&data, "/data", None));
        }
        if let Some(artist_id) = trimmed.strip_prefix(DEEZER_ARTIST_RADIO_PREFIX) {
            let raw_id = artist_id.trim();
            let data = self
                .public_get_json(
                    &format!("artist/{raw_id}/radio"),
                    &[("limit", "30".to_string())],
                )
                .await?;
            return Ok(parse_deezer_public_track_list(&data, "/data", None));
        }
        Err(anyhow!("Unsupported Deezer collection ID `{browse_id}`"))
    }

    /// Fetches a full Deezer artist page (top tracks, releases, related artists, and artist radio).
    pub async fn fetch_artist_page(&self, browse_id: &str) -> Result<ArtistPage> {
        let raw_id = browse_id
            .trim()
            .strip_prefix(DEEZER_ARTIST_PREFIX)
            .unwrap_or_else(|| browse_id.trim());
        if raw_id.is_empty() || !raw_id.bytes().all(|b| b.is_ascii_digit()) {
            return Err(anyhow!("Invalid Deezer artist ID `{browse_id}`"));
        }
        let p_artist = format!("artist/{raw_id}");
        let p_top = format!("artist/{raw_id}/top");
        let p_albums = format!("artist/{raw_id}/albums");
        let p_related = format!("artist/{raw_id}/related");
        let q15 = [("limit", "15".to_string())];
        let q30 = [("limit", "30".to_string())];
        let (artist_res, top_res, albums_res, related_res, is_followed) = tokio::join!(
            self.public_get_json(&p_artist, &[]),
            self.public_get_json(&p_top, &q15),
            self.public_get_json(&p_albums, &q30),
            self.public_get_json(&p_related, &q15),
            self.is_artist_followed(raw_id),
        );
        let artist_json = artist_res?;
        let top_json = top_res.unwrap_or(Value::Null);
        let albums_json = albums_res.unwrap_or(Value::Null);
        let related_json = related_res.unwrap_or(Value::Null);
        let mut page =
            parse_deezer_artist_page(raw_id, &artist_json, &top_json, &albums_json, &related_json);
        page.is_subscribed = is_followed;
        Ok(page)
    }

    pub async fn fetch_artist_by_name(&self, name: &str) -> Result<ArtistPage> {
        let id = self
            .resolve_artist_browse_id(name)
            .await?
            .ok_or_else(|| anyhow!("Deezer artist `{name}` was not found"))?;
        self.fetch_artist_page(&id).await
    }
}

pub(crate) fn parse_deezer_public_track_list(
    val: &Value,
    pointer: &str,
    fallback_album: Option<&Value>,
) -> Vec<Track> {
    let Some(arr) = val.pointer(pointer).and_then(Value::as_array) else {
        return Vec::new();
    };
    let mut seen = HashSet::new();
    arr.iter()
        .filter_map(|item| parse_deezer_public_track(item, fallback_album))
        .filter(|t| seen.insert(t.id.clone()))
        .collect()
}

pub(crate) fn parse_deezer_gw_track_list(val: &Value) -> Vec<Track> {
    let arr = val
        .get("data")
        .and_then(Value::as_array)
        .or_else(|| val.as_array());
    let Some(items) = arr else {
        return Vec::new();
    };
    let mut seen = HashSet::new();
    items
        .iter()
        .filter_map(parse_deezer_gw_track)
        .filter(|t| seen.insert(t.id.clone()))
        .collect()
}

pub(crate) fn parse_deezer_artist_page(
    raw_id: &str,
    artist_json: &Value,
    top_json: &Value,
    albums_json: &Value,
    related_json: &Value,
) -> ArtistPage {
    let canonical_id = format_deezer_artist_id(raw_id);
    let name = artist_json
        .get("name")
        .and_then(Value::as_str)
        .unwrap_or("Artist")
        .trim()
        .to_string();
    let thumbnail_url = extract_deezer_public_image(artist_json);
    let subscribers = artist_json
        .get("nb_fan")
        .and_then(Value::as_u64)
        .filter(|&n| n > 0)
        .map(format_fan_count);
    let popular_tracks = parse_deezer_public_track_list(top_json, "/data", None);
    let releases = parse_deezer_album_cards(albums_json);
    let latest_release = releases.first().cloned();
    let related_artists = parse_deezer_artist_cards(related_json);
    let radio_id = format_deezer_artist_radio_id(raw_id);

    ArtistPage {
        id: canonical_id.clone(),
        channel_id: Some(canonical_id),
        is_subscribed: false,
        name,
        subtitle: "Deezer Artist".to_string(),
        description: None,
        subscribers,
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

pub(crate) fn sort_deezer_data_desc<F>(val: &Value, key: F) -> Value
where
    F: Fn(&Value) -> u64,
{
    let Some(arr) = val.get("data").and_then(Value::as_array) else {
        return val.clone();
    };
    let mut items = arr.clone();
    items.sort_by_key(|item| std::cmp::Reverse(key(item)));
    json!({ "data": items })
}

pub(crate) fn format_fan_count(n: u64) -> String {
    if n >= 1_000_000 {
        format!("{:.1}M fans", n as f64 / 1_000_000.0)
    } else if n >= 1_000 {
        format!("{:.1}K fans", n as f64 / 1_000.0)
    } else {
        format!("{n} fans")
    }
}
