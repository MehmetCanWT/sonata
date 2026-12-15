//! Tidal user library (playlists, favorites) and account mutations (likes, follows, playlist CRUD).

use super::feeds::parse_tidal_items_tracks;
use super::{
    format_tidal_album_id, format_tidal_artist_id, format_tidal_playlist_id, json_id_string,
    tidal_image_url, TidalClient,
};
use crate::providers::catalog::{HomeCard, HomeCardKind};
use crate::providers::{
    parse_tidal_track_id, Playlist, ProviderSource, Track, TIDAL_ALBUM_PREFIX, TIDAL_ARTIST_PREFIX,
    TIDAL_LIKED_ID, TIDAL_PLAYLIST_PREFIX,
};
use anyhow::{anyhow, Result};
use serde_json::Value;
use std::collections::HashSet;

impl TidalClient {
    /// Fetches the user's Tidal library playlists (Liked Tracks + owned + favorited playlists).
    pub async fn fetch_library_playlists(&self) -> Result<Vec<Playlist>> {
        let session = self.ensure_valid_session(false).await?;
        let uid = session.user_id.trim();
        if uid.is_empty() {
            return Err(anyhow!("Tidal user ID is missing; sign in again"));
        }
        let owned_path = format!("users/{uid}/playlists");
        let fav_path = format!("users/{uid}/favorites/playlists");
        let limit_q = [("limit", "100".to_string())];
        let (owned_res, fav_res) = tokio::join!(
            self.get_json(&owned_path, &limit_q),
            self.get_json(&fav_path, &limit_q),
        );

        let mut playlists = vec![Playlist {
            id: TIDAL_LIKED_ID.to_string(),
            name: "Liked Songs".to_string(),
            source: ProviderSource::Tidal,
            track_count: None,
            thumbnail_url: None,
            is_owned: true,
        }];
        let mut seen = HashSet::new();
        seen.insert(TIDAL_LIKED_ID.to_string());

        if let Ok(owned) = owned_res {
            for pl in parse_tidal_playlists(&owned, true) {
                if seen.insert(pl.id.clone()) {
                    playlists.push(pl);
                }
            }
        }
        if let Ok(fav) = fav_res {
            for pl in parse_tidal_playlists(&fav, false) {
                if seen.insert(pl.id.clone()) {
                    playlists.push(pl);
                }
            }
        }
        Ok(playlists)
    }

    /// Fetches the signed-in Tidal user's favorite tracks.
    pub async fn fetch_favorite_tracks(&self) -> Result<Vec<Track>> {
        let session = self.ensure_valid_session(false).await?;
        let uid = session.user_id.trim();
        if uid.is_empty() {
            return Err(anyhow!("Tidal user ID is missing; sign in again"));
        }
        let data = self
            .get_json(
                &format!("users/{uid}/favorites/tracks"),
                &[
                    ("limit", "200".to_string()),
                    ("order", "DATE".to_string()),
                    ("orderDirection", "DESC".to_string()),
                ],
            )
            .await?;
        let mut tracks = parse_tidal_items_tracks(&data);
        for t in &mut tracks {
            t.liked = true;
        }
        Ok(tracks)
    }

    /// Fetches the signed-in Tidal user's favorite/saved albums.
    pub async fn fetch_saved_albums(&self) -> Result<Vec<HomeCard>> {
        let session = self.ensure_valid_session(false).await?;
        let uid = session.user_id.trim();
        if uid.is_empty() {
            return Ok(Vec::new());
        }
        let data = self
            .get_json(
                &format!("users/{uid}/favorites/albums"),
                &[("limit", "100".to_string())],
            )
            .await?;
        let Some(items) = data.get("items").and_then(Value::as_array) else {
            return Ok(Vec::new());
        };
        Ok(items
            .iter()
            .filter_map(|entry| {
                let alb = entry.get("item").unwrap_or(entry);
                let id = alb.get("id").and_then(json_id_string)?;
                let title = alb.get("title").and_then(Value::as_str)?.trim().to_string();
                if title.is_empty() {
                    return None;
                }
                let artist = alb
                    .pointer("/artist/name")
                    .or_else(|| alb.pointer("/artists/0/name"))
                    .and_then(Value::as_str)
                    .unwrap_or_default()
                    .trim()
                    .to_string();
                let thumbnail_url =
                    tidal_image_url(alb.get("cover").and_then(Value::as_str), "640x640");
                Some(HomeCard {
                    kind: HomeCardKind::Album,
                    id: format_tidal_album_id(&id),
                    title,
                    subtitle: artist,
                    thumbnail_url,
                    track: None,
                })
            })
            .collect())
    }

    /// Fetches the signed-in Tidal user's followed/favorite artists.
    pub async fn fetch_followed_artists(&self) -> Result<Vec<HomeCard>> {
        let session = self.ensure_valid_session(false).await?;
        let uid = session.user_id.trim();
        if uid.is_empty() {
            return Ok(Vec::new());
        }
        let data = self
            .get_json(
                &format!("users/{uid}/favorites/artists"),
                &[("limit", "100".to_string())],
            )
            .await?;
        let Some(items) = data.get("items").and_then(Value::as_array) else {
            return Ok(Vec::new());
        };
        Ok(items
            .iter()
            .filter_map(|entry| {
                let art = entry.get("item").unwrap_or(entry);
                let id = art.get("id").and_then(json_id_string)?;
                let name = art.get("name").and_then(Value::as_str)?.trim().to_string();
                if name.is_empty() {
                    return None;
                }
                let thumbnail_url =
                    tidal_image_url(art.get("picture").and_then(Value::as_str), "640x640");
                Some(HomeCard {
                    kind: HomeCardKind::Artist,
                    id: format_tidal_artist_id(&id),
                    title: name,
                    subtitle: "Artist".to_string(),
                    thumbnail_url,
                    track: None,
                })
            })
            .collect())
    }

    /// Returns whether `raw_artist_id` is present in the signed-in Tidal user's favorite artist IDs.
    pub(crate) async fn is_artist_followed(&self, raw_artist_id: &str) -> bool {
        if !self.is_authenticated().await {
            return false;
        }
        let Ok(session) = self.ensure_valid_session(false).await else {
            return false;
        };
        let uid = session.user_id.trim();
        if uid.is_empty() {
            return false;
        }
        tokio::time::timeout(
            std::time::Duration::from_secs(3),
            self.get_json(&format!("users/{uid}/favorites/ids"), &[]),
        )
        .await
        .ok()
        .and_then(Result::ok)
        .is_some_and(|data| parse_tidal_favorite_artist_ids(&data).contains(raw_artist_id))
    }

    /// Likes or unlikes a Tidal track (`tidal:track:<id>`).
    pub async fn set_like_status(&self, track_id: &str, liked: bool) -> Result<()> {
        let raw_id = parse_tidal_track_id(track_id)
            .ok_or_else(|| anyhow!("Invalid Tidal track ID `{track_id}`"))?;
        let session = self.ensure_valid_session(false).await?;
        let uid = session.user_id.trim();
        if liked {
            self.post_form(
                &format!("users/{uid}/favorites/tracks"),
                &[("trackIds", raw_id.to_string())],
                None,
            )
            .await?;
        } else {
            self.delete_req(&format!("users/{uid}/favorites/tracks/{raw_id}"), None)
                .await?;
        }
        Ok(())
    }

    /// Follows or unfollows a Tidal artist (`tidal:artist:<id>`).
    pub async fn set_artist_subscription(&self, artist_id: &str, subscribed: bool) -> Result<()> {
        let raw_id = artist_id
            .trim()
            .strip_prefix(TIDAL_ARTIST_PREFIX)
            .unwrap_or_else(|| artist_id.trim());
        if raw_id.is_empty() || !raw_id.bytes().all(|b| b.is_ascii_digit()) {
            return Err(anyhow!("Invalid Tidal artist ID `{artist_id}`"));
        }
        let session = self.ensure_valid_session(false).await?;
        let uid = session.user_id.trim();
        if subscribed {
            self.post_form(
                &format!("users/{uid}/favorites/artists"),
                &[("artistIds", raw_id.to_string())],
                None,
            )
            .await?;
        } else {
            self.delete_req(&format!("users/{uid}/favorites/artists/{raw_id}"), None)
                .await?;
        }
        Ok(())
    }

    /// Creates a new Tidal playlist and optionally seeds it with Tidal track IDs.
    pub async fn create_playlist(
        &self,
        title: &str,
        description: &str,
        track_ids: &[String],
    ) -> Result<String> {
        if track_ids
            .iter()
            .any(|id| parse_tidal_track_id(id).is_none())
        {
            return Err(anyhow!("One or more track IDs do not belong to Tidal"));
        }
        let session = self.ensure_valid_session(false).await?;
        let uid = session.user_id.trim();
        let data = self
            .post_form(
                &format!("users/{uid}/playlists"),
                &[
                    ("title", title.trim().to_string()),
                    ("description", description.trim().to_string()),
                ],
                None,
            )
            .await?;
        let uuid = data
            .get("uuid")
            .and_then(Value::as_str)
            .ok_or_else(|| anyhow!("Tidal playlist creation did not return a UUID"))?;
        let canonical = format_tidal_playlist_id(uuid);
        if !track_ids.is_empty() {
            self.add_tracks_to_playlist(&canonical, track_ids).await?;
        }
        Ok(canonical)
    }

    /// Appends Tidal tracks to a Tidal playlist (`If-None-Match` ETag concurrency control).
    pub async fn add_tracks_to_playlist(
        &self,
        playlist_id: &str,
        track_ids: &[String],
    ) -> Result<()> {
        if playlist_id.trim() == TIDAL_LIKED_ID {
            for tid in track_ids {
                self.set_like_status(tid, true).await?;
            }
            return Ok(());
        }
        let uuid = playlist_id
            .trim()
            .strip_prefix(TIDAL_PLAYLIST_PREFIX)
            .ok_or_else(|| anyhow!("Invalid Tidal playlist ID `{playlist_id}`"))?;
        if track_ids.is_empty() {
            return Ok(());
        }
        let raw_ids: Vec<&str> = track_ids
            .iter()
            .filter_map(|id| parse_tidal_track_id(id))
            .collect();
        if raw_ids.len() != track_ids.len() {
            return Err(anyhow!("One or more track IDs do not belong to Tidal"));
        }
        let (_, etag) = self
            .get_json_with_etag(&format!("playlists/{uuid}"), &[])
            .await?;
        self.post_form(
            &format!("playlists/{uuid}/items"),
            &[
                ("onArtifactNotFound", "SKIP".to_string()),
                ("onDupes", "SKIP".to_string()),
                ("trackIds", raw_ids.join(",")),
            ],
            etag.as_deref(),
        )
        .await?;
        Ok(())
    }

    /// Removes a track from a user-owned Tidal playlist by locating its index + ETag.
    pub async fn remove_track_from_playlist(
        &self,
        playlist_id: &str,
        track_id: &str,
    ) -> Result<()> {
        if playlist_id.trim() == TIDAL_LIKED_ID {
            return self.set_like_status(track_id, false).await;
        }
        let uuid = playlist_id
            .trim()
            .strip_prefix(TIDAL_PLAYLIST_PREFIX)
            .ok_or_else(|| anyhow!("Invalid Tidal playlist ID `{playlist_id}`"))?;
        let target_raw = parse_tidal_track_id(track_id)
            .ok_or_else(|| anyhow!("Invalid Tidal track ID `{track_id}`"))?;
        let (items_json, etag) = self
            .get_json_with_etag(
                &format!("playlists/{uuid}/items"),
                &[("limit", "200".to_string())],
            )
            .await?;
        let index = items_json
            .get("items")
            .and_then(Value::as_array)
            .and_then(|arr| {
                arr.iter().position(|entry| {
                    let item = entry.get("item").unwrap_or(entry);
                    item.get("id").and_then(json_id_string).as_deref() == Some(target_raw)
                })
            })
            .ok_or_else(|| anyhow!("Track not found in Tidal playlist `{uuid}`"))?;
        self.delete_req(&format!("playlists/{uuid}/items/{index}"), etag.as_deref())
            .await
    }

    /// Saves or removes a Tidal album (`tidal:album:<id>`) from user favorites.
    pub async fn set_album_saved(&self, album_id: &str, saved: bool) -> Result<()> {
        let raw_id = album_id
            .trim()
            .strip_prefix(TIDAL_ALBUM_PREFIX)
            .unwrap_or_else(|| album_id.trim());
        if raw_id.is_empty() || !raw_id.bytes().all(|b| b.is_ascii_digit()) {
            return Err(anyhow!("Invalid Tidal album ID `{album_id}`"));
        }
        let session = self.ensure_valid_session(false).await?;
        let uid = session.user_id.trim();
        if saved {
            self.post_form(
                &format!("users/{uid}/favorites/albums"),
                &[("albumIds", raw_id.to_string())],
                None,
            )
            .await?;
        } else {
            self.delete_req(&format!("users/{uid}/favorites/albums/{raw_id}"), None)
                .await?;
        }
        Ok(())
    }

    /// Saves or removes an external Tidal playlist or album from user favorites.
    pub async fn set_playlist_saved(&self, playlist_id: &str, saved: bool) -> Result<()> {
        let trimmed = playlist_id.trim();
        if trimmed.starts_with(TIDAL_ALBUM_PREFIX) {
            return self.set_album_saved(trimmed, saved).await;
        }
        let uuid = trimmed
            .strip_prefix(TIDAL_PLAYLIST_PREFIX)
            .ok_or_else(|| anyhow!("Invalid Tidal playlist ID `{playlist_id}`"))?;
        let session = self.ensure_valid_session(false).await?;
        let uid = session.user_id.trim();
        if saved {
            self.post_form(
                &format!("users/{uid}/favorites/playlists"),
                &[("uuids", uuid.to_string())],
                None,
            )
            .await?;
        } else {
            self.delete_req(&format!("users/{uid}/favorites/playlists/{uuid}"), None)
                .await?;
        }
        Ok(())
    }

    /// Edits title/description of a user-owned Tidal playlist.
    pub async fn edit_playlist_metadata(
        &self,
        playlist_id: &str,
        title: Option<&str>,
        description: Option<&str>,
    ) -> Result<()> {
        let uuid = playlist_id
            .trim()
            .strip_prefix(TIDAL_PLAYLIST_PREFIX)
            .ok_or_else(|| anyhow!("Invalid Tidal playlist ID `{playlist_id}`"))?;
        let (_, etag) = self
            .get_json_with_etag(&format!("playlists/{uuid}"), &[])
            .await?;
        let mut form = Vec::new();
        if let Some(t) = title.map(str::trim).filter(|s| !s.is_empty()) {
            form.push(("title", t.to_string()));
        }
        if let Some(d) = description {
            form.push(("description", d.trim().to_string()));
        }
        if form.is_empty() {
            return Ok(());
        }
        self.post_form(&format!("playlists/{uuid}"), &form, etag.as_deref())
            .await?;
        Ok(())
    }

    /// Permanently deletes a user-owned Tidal playlist.
    pub async fn delete_playlist(&self, playlist_id: &str) -> Result<()> {
        let uuid = playlist_id
            .trim()
            .strip_prefix(TIDAL_PLAYLIST_PREFIX)
            .ok_or_else(|| anyhow!("Invalid Tidal playlist ID `{playlist_id}`"))?;
        let etag = self
            .get_json_with_etag(&format!("playlists/{uuid}"), &[])
            .await
            .ok()
            .and_then(|(_, tag)| tag);
        self.delete_req(&format!("playlists/{uuid}"), etag.as_deref())
            .await
    }
}

pub(crate) fn parse_tidal_favorite_artist_ids(val: &Value) -> std::collections::HashSet<String> {
    val.get("ARTIST")
        .or_else(|| val.get("artists"))
        .and_then(Value::as_array)
        .map(|arr| arr.iter().filter_map(json_id_string).collect())
        .unwrap_or_default()
}

pub(crate) fn parse_tidal_playlists(val: &Value, is_owned: bool) -> Vec<Playlist> {
    let Some(items) = val.get("items").and_then(Value::as_array) else {
        return Vec::new();
    };
    items
        .iter()
        .filter_map(|entry| {
            let item = entry.get("playlist").unwrap_or(entry);
            let uuid = item.get("uuid").and_then(Value::as_str)?.trim();
            let title = item.get("title").and_then(Value::as_str)?.trim();
            if uuid.is_empty() || title.is_empty() {
                return None;
            }
            let track_count = item
                .get("numberOfTracks")
                .and_then(Value::as_u64)
                .map(|n| n as usize);
            let thumbnail_url = tidal_image_url(
                item.get("squareImage")
                    .or_else(|| item.get("image"))
                    .and_then(Value::as_str),
                "480x480",
            );
            Some(Playlist {
                id: format_tidal_playlist_id(uuid),
                name: title.to_string(),
                source: ProviderSource::Tidal,
                track_count,
                thumbnail_url,
                is_owned,
            })
        })
        .collect()
}
