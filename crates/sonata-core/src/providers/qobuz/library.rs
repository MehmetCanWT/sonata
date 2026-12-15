//! Qobuz user library (playlists, favorite tracks) and account mutations.

use super::browse::parse_qobuz_track_list;
use super::feeds::{parse_qobuz_album_cards, parse_qobuz_artist_cards};
use super::{format_qobuz_playlist_id, qobuz_id_str, QobuzClient};
use crate::providers::catalog::HomeCard;
use crate::providers::{
    parse_qobuz_track_id, Playlist, ProviderSource, Track, QOBUZ_ALBUM_PREFIX, QOBUZ_ARTIST_PREFIX,
    QOBUZ_LIKED_ID, QOBUZ_PLAYLIST_PREFIX,
};
use anyhow::{anyhow, Result};
use serde_json::Value;
use std::collections::HashSet;

impl QobuzClient {
    /// Fetches the signed-in Qobuz user's library playlists (Favorite Tracks + user/subscribed playlists).
    pub async fn fetch_library_playlists(&self) -> Result<Vec<Playlist>> {
        let session = self.require_session().await?;
        let data = self
            .get_json(
                "playlist/getUserPlaylists",
                &[
                    ("user_id", session.user_id.clone()),
                    ("limit", "100".to_string()),
                ],
            )
            .await?;

        let mut playlists = vec![Playlist {
            id: QOBUZ_LIKED_ID.to_string(),
            name: "Liked Songs".to_string(),
            source: ProviderSource::Qobuz,
            track_count: None,
            thumbnail_url: None,
            is_owned: true,
        }];
        let mut seen = HashSet::new();
        seen.insert(QOBUZ_LIKED_ID.to_string());
        for pl in parse_qobuz_user_playlists(&data, &session.user_id) {
            if seen.insert(pl.id.clone()) {
                playlists.push(pl);
            }
        }
        Ok(playlists)
    }

    /// Fetches the signed-in Qobuz user's favorite tracks.
    pub async fn fetch_favorite_tracks(&self) -> Result<Vec<Track>> {
        let data = self
            .get_json(
                "favorite/getUserFavorites",
                &[("type", "tracks".to_string()), ("limit", "200".to_string())],
            )
            .await?;
        let mut tracks = parse_qobuz_track_list(&data, "/tracks/items", None);
        for t in &mut tracks {
            t.liked = true;
        }
        Ok(tracks)
    }

    /// Fetches the signed-in Qobuz user's favorite/saved albums.
    pub async fn fetch_saved_albums(&self) -> Result<Vec<HomeCard>> {
        let data = self
            .get_json(
                "favorite/getUserFavorites",
                &[("type", "albums".to_string()), ("limit", "100".to_string())],
            )
            .await?;
        Ok(parse_qobuz_album_cards(&data))
    }

    /// Fetches the signed-in Qobuz user's followed/favorite artists.
    pub async fn fetch_followed_artists(&self) -> Result<Vec<HomeCard>> {
        let data = self
            .get_json(
                "favorite/getUserFavorites",
                &[
                    ("type", "artists".to_string()),
                    ("limit", "100".to_string()),
                ],
            )
            .await?;
        Ok(parse_qobuz_artist_cards(&data))
    }

    /// Returns whether `raw_artist_id` is in the signed-in Qobuz user's favorite artist IDs.
    pub(crate) async fn is_artist_followed(&self, raw_artist_id: &str) -> bool {
        if !self.is_authenticated().await {
            return false;
        }
        tokio::time::timeout(
            std::time::Duration::from_secs(3),
            self.get_json("favorite/getUserFavoriteIds", &[]),
        )
        .await
        .ok()
        .and_then(Result::ok)
        .is_some_and(|data| parse_qobuz_favorite_artist_ids(&data).contains(raw_artist_id))
    }

    /// Likes or unlikes a Qobuz track (`qobuz:track:<id>`).
    pub async fn set_like_status(&self, track_id: &str, liked: bool) -> Result<()> {
        let raw_id = parse_qobuz_track_id(track_id)
            .ok_or_else(|| anyhow!("Invalid Qobuz track ID `{track_id}`"))?;
        let endpoint = if liked {
            "favorite/create"
        } else {
            "favorite/delete"
        };
        self.post_form(endpoint, &[("track_ids", raw_id.to_string())])
            .await?;
        Ok(())
    }

    /// Follows or unfollows a Qobuz artist (`qobuz:artist:<id>`).
    pub async fn set_artist_subscription(&self, artist_id: &str, subscribed: bool) -> Result<()> {
        let raw_id = artist_id
            .trim()
            .strip_prefix(QOBUZ_ARTIST_PREFIX)
            .unwrap_or_else(|| artist_id.trim());
        if raw_id.is_empty() || !raw_id.bytes().all(|b| b.is_ascii_digit()) {
            return Err(anyhow!("Invalid Qobuz artist ID `{artist_id}`"));
        }
        let endpoint = if subscribed {
            "favorite/create"
        } else {
            "favorite/delete"
        };
        self.post_form(endpoint, &[("artist_ids", raw_id.to_string())])
            .await?;
        Ok(())
    }

    /// Creates a new Qobuz playlist and optionally seeds it with Qobuz track IDs.
    pub async fn create_playlist(
        &self,
        title: &str,
        description: &str,
        track_ids: &[String],
    ) -> Result<String> {
        if track_ids
            .iter()
            .any(|id| parse_qobuz_track_id(id).is_none())
        {
            return Err(anyhow!("One or more track IDs do not belong to Qobuz"));
        }
        let data = self
            .post_form(
                "playlist/create",
                &[
                    ("name", title.trim().to_string()),
                    ("description", description.trim().to_string()),
                    ("is_public", "false".to_string()),
                ],
            )
            .await?;
        let raw_id = data
            .get("id")
            .and_then(qobuz_id_str)
            .ok_or_else(|| anyhow!("Qobuz playlist creation did not return an ID"))?;
        let canonical = format_qobuz_playlist_id(&raw_id);
        if !track_ids.is_empty() {
            self.add_tracks_to_playlist(&canonical, track_ids).await?;
        }
        Ok(canonical)
    }

    /// Appends Qobuz tracks to a Qobuz playlist.
    pub async fn add_tracks_to_playlist(
        &self,
        playlist_id: &str,
        track_ids: &[String],
    ) -> Result<()> {
        if playlist_id.trim() == QOBUZ_LIKED_ID {
            for tid in track_ids {
                self.set_like_status(tid, true).await?;
            }
            return Ok(());
        }
        let raw_pid = playlist_id
            .trim()
            .strip_prefix(QOBUZ_PLAYLIST_PREFIX)
            .ok_or_else(|| anyhow!("Invalid Qobuz playlist ID `{playlist_id}`"))?;
        if track_ids.is_empty() {
            return Ok(());
        }
        let raw_tids: Vec<&str> = track_ids
            .iter()
            .filter_map(|id| parse_qobuz_track_id(id))
            .collect();
        if raw_tids.len() != track_ids.len() {
            return Err(anyhow!("One or more track IDs do not belong to Qobuz"));
        }
        self.post_form(
            "playlist/addTracks",
            &[
                ("playlist_id", raw_pid.to_string()),
                ("track_ids", raw_tids.join(",")),
                ("no_duplicate", "true".to_string()),
            ],
        )
        .await?;
        Ok(())
    }

    /// Removes a track from a Qobuz playlist (resolving `playlist_track_id` when required).
    pub async fn remove_track_from_playlist(
        &self,
        playlist_id: &str,
        track_id: &str,
    ) -> Result<()> {
        if playlist_id.trim() == QOBUZ_LIKED_ID {
            return self.set_like_status(track_id, false).await;
        }
        let raw_pid = playlist_id
            .trim()
            .strip_prefix(QOBUZ_PLAYLIST_PREFIX)
            .ok_or_else(|| anyhow!("Invalid Qobuz playlist ID `{playlist_id}`"))?;
        let raw_tid = parse_qobuz_track_id(track_id)
            .ok_or_else(|| anyhow!("Invalid Qobuz track ID `{track_id}`"))?;

        let playlist_json = self
            .get_json(
                "playlist/get",
                &[
                    ("playlist_id", raw_pid.to_string()),
                    ("extra", "tracks".to_string()),
                    ("limit", "200".to_string()),
                ],
            )
            .await?;
        let playlist_track_id = playlist_json
            .pointer("/tracks/items")
            .and_then(Value::as_array)
            .and_then(|arr| {
                arr.iter().find_map(|item| {
                    let id = item.get("id").and_then(qobuz_id_str)?;
                    if id == raw_tid {
                        item.get("playlist_track_id")
                            .and_then(qobuz_id_str)
                            .or(Some(id))
                    } else {
                        None
                    }
                })
            })
            .unwrap_or_else(|| raw_tid.to_string());

        self.post_form(
            "playlist/deleteTracks",
            &[
                ("playlist_id", raw_pid.to_string()),
                ("playlist_track_ids", playlist_track_id),
            ],
        )
        .await?;
        Ok(())
    }

    /// Adds or removes a Qobuz album (`qobuz:album:<id>`) from user favorites.
    pub async fn set_album_saved(&self, album_id: &str, saved: bool) -> Result<()> {
        let raw_id = album_id
            .trim()
            .strip_prefix(QOBUZ_ALBUM_PREFIX)
            .unwrap_or_else(|| album_id.trim());
        if raw_id.is_empty() {
            return Err(anyhow!("Invalid Qobuz album ID `{album_id}`"));
        }
        let endpoint = if saved {
            "favorite/create"
        } else {
            "favorite/delete"
        };
        self.post_form(endpoint, &[("album_ids", raw_id.to_string())])
            .await?;
        Ok(())
    }

    /// Subscribes or unsubscribes to an external Qobuz playlist or favorites/unfavorites an album.
    pub async fn set_playlist_saved(&self, playlist_id: &str, saved: bool) -> Result<()> {
        let trimmed = playlist_id.trim();
        if trimmed.starts_with(QOBUZ_ALBUM_PREFIX) {
            return self.set_album_saved(trimmed, saved).await;
        }
        let raw_pid = trimmed
            .strip_prefix(QOBUZ_PLAYLIST_PREFIX)
            .ok_or_else(|| anyhow!("Invalid Qobuz playlist ID `{playlist_id}`"))?;
        let endpoint = if saved {
            "playlist/subscribe"
        } else {
            "playlist/unsubscribe"
        };
        self.post_form(endpoint, &[("playlist_id", raw_pid.to_string())])
            .await?;
        Ok(())
    }

    /// Permanently deletes a user-owned Qobuz playlist.
    pub async fn delete_playlist(&self, playlist_id: &str) -> Result<()> {
        let raw_pid = playlist_id
            .trim()
            .strip_prefix(QOBUZ_PLAYLIST_PREFIX)
            .ok_or_else(|| anyhow!("Invalid Qobuz playlist ID `{playlist_id}`"))?;
        self.post_form("playlist/delete", &[("playlist_id", raw_pid.to_string())])
            .await?;
        Ok(())
    }

    /// Updates a user-owned Qobuz playlist's title and/or description.
    pub async fn edit_playlist_metadata(
        &self,
        playlist_id: &str,
        title: Option<&str>,
        description: Option<&str>,
    ) -> Result<()> {
        let raw_pid = playlist_id
            .trim()
            .strip_prefix(QOBUZ_PLAYLIST_PREFIX)
            .ok_or_else(|| anyhow!("Invalid Qobuz playlist ID `{playlist_id}`"))?;
        let mut form = vec![("playlist_id", raw_pid.to_string())];
        if let Some(t) = title.map(str::trim).filter(|s| !s.is_empty()) {
            form.push(("name", t.to_string()));
        }
        if let Some(d) = description {
            form.push(("description", d.trim().to_string()));
        }
        if form.len() == 1 {
            return Ok(());
        }
        self.post_form("playlist/update", &form).await?;
        Ok(())
    }
}

pub(crate) fn parse_qobuz_favorite_artist_ids(val: &Value) -> std::collections::HashSet<String> {
    val.get("artists")
        .and_then(Value::as_array)
        .map(|arr| arr.iter().filter_map(qobuz_id_str).collect())
        .unwrap_or_default()
}

pub(crate) fn parse_qobuz_user_playlists(val: &Value, current_user_id: &str) -> Vec<Playlist> {
    let Some(items) = val.pointer("/playlists/items").and_then(Value::as_array) else {
        return Vec::new();
    };
    items
        .iter()
        .filter_map(|pl| {
            let id = pl.get("id").and_then(qobuz_id_str)?;
            let name = pl.get("name").and_then(Value::as_str)?.trim().to_string();
            if name.is_empty() {
                return None;
            }
            let track_count = pl
                .get("tracks_count")
                .and_then(Value::as_u64)
                .map(|n| n as usize);
            let thumbnail_url = pl
                .get("images300")
                .or_else(|| pl.get("images150"))
                .or_else(|| pl.get("images"))
                .and_then(Value::as_array)
                .and_then(|imgs| imgs.first())
                .and_then(Value::as_str)
                .map(str::to_string);
            let owner_id = pl.pointer("/owner/id").and_then(qobuz_id_str);
            let is_owned =
                !current_user_id.is_empty() && owner_id.as_deref() == Some(current_user_id);
            Some(Playlist {
                id: format_qobuz_playlist_id(&id),
                name,
                source: ProviderSource::Qobuz,
                track_count,
                thumbnail_url,
                is_owned,
            })
        })
        .collect()
}
