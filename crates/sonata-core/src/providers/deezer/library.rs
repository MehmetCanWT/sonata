//! Deezer user library (playlists, favorite tracks) and account mutations via `gw-light.php`.

use super::browse::parse_deezer_gw_track_list;
use super::{
    deezer_artist_image_url, deezer_cover_url, deezer_id_str, deezer_playlist_pic_url,
    extract_deezer_public_image, format_deezer_album_id, format_deezer_artist_id,
    format_deezer_playlist_id, DeezerClient,
};
use crate::providers::catalog::{HomeCard, HomeCardKind};
use crate::providers::{
    parse_deezer_track_id, Playlist, ProviderSource, Track, DEEZER_ALBUM_PREFIX,
    DEEZER_ARTIST_PREFIX, DEEZER_FLOW_ID, DEEZER_LIKED_ID, DEEZER_PLAYLIST_PREFIX,
};
use anyhow::{anyhow, Result};
use serde_json::{json, Value};
use std::collections::HashSet;
use std::time::{SystemTime, UNIX_EPOCH};

impl DeezerClient {
    /// Fetches the signed-in Deezer user's library playlists (Favorite Tracks + user/followed playlists).
    pub async fn fetch_library_playlists(&self) -> Result<Vec<Playlist>> {
        let session = self.require_session().await?;
        let mut playlists = vec![Playlist {
            id: DEEZER_LIKED_ID.to_string(),
            name: "Liked Songs".to_string(),
            source: ProviderSource::Deezer,
            track_count: None,
            thumbnail_url: None,
            is_owned: true,
        }];
        let mut seen = HashSet::new();
        seen.insert(DEEZER_LIKED_ID.to_string());

        let gw_res = self
            .gw_call(
                "deezer.pageProfile",
                json!({
                    "user_id": session.user_id,
                    "tab": "playlists",
                    "nb": 100,
                }),
            )
            .await;

        let (loved_cover, loved_count, parsed) = match gw_res {
            Ok(v) => parse_deezer_gw_user_playlists_with_loved(
                &v,
                &session.user_id,
                session.favorites_playlist_id.as_deref(),
            ),
            Err(_) => {
                let fallback = self
                    .public_get_json(
                        &format!("user/{}/playlists", session.user_id),
                        &[("limit", "100".to_string())],
                    )
                    .await
                    .map(|v| {
                        parse_deezer_public_user_playlists(
                            &v,
                            &session.user_id,
                            session.favorites_playlist_id.as_deref(),
                        )
                    })
                    .unwrap_or_default();
                (None, None, fallback)
            }
        };

        if let Some(first) = playlists.first_mut() {
            first.thumbnail_url = loved_cover;
            first.track_count = loved_count;
        }
        for pl in parsed {
            if seen.insert(pl.id.clone()) {
                playlists.push(pl);
            }
        }
        Ok(playlists)
    }

    /// Fetches the signed-in Deezer user's favorite/saved albums (`deezer:album:<id>`).
    pub async fn fetch_saved_albums(&self) -> Result<Vec<HomeCard>> {
        let session = self.require_session().await?;
        let gw_res = self
            .gw_call(
                "deezer.pageProfile",
                json!({
                    "user_id": session.user_id,
                    "tab": "albums",
                    "nb": 100,
                }),
            )
            .await;
        if let Ok(v) = gw_res {
            let cards = parse_deezer_gw_saved_albums(&v);
            if !cards.is_empty() {
                return Ok(cards);
            }
        }
        let pub_res = self
            .public_get_json(
                &format!("user/{}/albums", session.user_id),
                &[("limit", "100".to_string())],
            )
            .await;
        Ok(pub_res
            .map(|v| super::feeds::parse_deezer_album_cards(&v))
            .unwrap_or_default())
    }

    /// Fetches the signed-in Deezer user's followed/favorite artists (`deezer:artist:<id>`).
    pub async fn fetch_followed_artists(&self) -> Result<Vec<HomeCard>> {
        let session = self.require_session().await?;
        let gw_res = self
            .gw_call(
                "deezer.pageProfile",
                json!({
                    "user_id": session.user_id,
                    "tab": "artists",
                    "nb": 100,
                }),
            )
            .await;
        if let Ok(v) = gw_res {
            let cards = parse_deezer_gw_followed_artists(&v);
            if !cards.is_empty() || v.pointer("/TAB/artists/data").is_some() {
                return Ok(cards);
            }
        }
        let pub_res = self
            .public_get_json(
                &format!("user/{}/artists", session.user_id),
                &[("limit", "100".to_string())],
            )
            .await;
        Ok(pub_res
            .map(|v| super::feeds::parse_deezer_artist_cards(&v))
            .unwrap_or_default())
    }

    /// Returns whether `raw_artist_id` is in the signed-in Deezer user's followed artists.
    pub(crate) async fn is_artist_followed(&self, raw_artist_id: &str) -> bool {
        if !self.is_authenticated().await {
            return false;
        }
        let target = format_deezer_artist_id(raw_artist_id);
        tokio::time::timeout(
            std::time::Duration::from_secs(3),
            self.fetch_followed_artists(),
        )
        .await
        .ok()
        .and_then(Result::ok)
        .is_some_and(|cards| cards.iter().any(|c| c.id == target))
    }

    /// Fetches the signed-in Deezer user's recent listening history (`deezer.pageProfile` tab `history`).
    pub async fn fetch_listening_history(&self) -> Result<Vec<Track>> {
        let session = self.require_session().await?;
        let data = self
            .gw_call(
                "deezer.pageProfile",
                json!({
                    "user_id": session.user_id,
                    "tab": "history",
                    "nb": 60,
                }),
            )
            .await?;
        let list_val = data
            .pointer("/TAB/history")
            .or_else(|| data.get("HISTORY"))
            .unwrap_or(&data);
        Ok(parse_deezer_gw_track_list(list_val))
    }

    /// Reports a played track to Deezer (`log.listen`) so Listening History, Flow, Daily Mixes,
    /// and My Deezer Year (Rewind) reflect playback from Sonata.
    pub async fn report_playback(
        &self,
        track_id: &str,
        collection_id: Option<&str>,
        duration_secs: Option<u64>,
    ) -> Result<()> {
        let raw_id = parse_deezer_track_id(track_id)
            .ok_or_else(|| anyhow!("Invalid Deezer track ID `{track_id}`"))?;
        let session = self.require_session().await?;
        let now_secs = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map_or(0, |d| d.as_secs());
        let format_code = if session.can_stream_lossless {
            9
        } else if session.can_stream_hq {
            3
        } else {
            1
        };
        let ctxt = match collection_id.map(str::trim).filter(|s| !s.is_empty()) {
            Some(cid) if cid == DEEZER_FLOW_ID => json!({ "t": "flow", "id": session.user_id }),
            Some(cid) if cid.starts_with(DEEZER_ALBUM_PREFIX) => {
                json!({ "t": "album_page", "id": cid.trim_start_matches(DEEZER_ALBUM_PREFIX) })
            }
            Some(cid) if cid.starts_with(DEEZER_PLAYLIST_PREFIX) => {
                json!({ "t": "playlist_page", "id": cid.trim_start_matches(DEEZER_PLAYLIST_PREFIX) })
            }
            _ => json!({ "t": "search_page", "id": raw_id }),
        };
        let listened_secs = duration_secs.unwrap_or(45).clamp(30, 3600);
        let payload = json!({
            "params": {
                "media": {
                    "id": raw_id,
                    "type": "song",
                    "format": format_code,
                },
                "type": 1,
                "stat": {
                    "seek": 0,
                    "pause": 0,
                    "sync": 1,
                },
                "lt": listened_secs,
                "ctxt": ctxt,
                "dev": {
                    "v": "10020250101",
                    "t": 0,
                },
                "ts_listen": now_secs,
                "is_shuffle": false,
                "next": false,
            }
        });
        let _ = self.gw_call("log.listen", payload).await?;
        Ok(())
    }

    /// Fetches the signed-in Deezer user's favorite (loved) tracks.
    pub async fn fetch_favorite_tracks(&self) -> Result<Vec<Track>> {
        let session = self.require_session().await?;
        let gw_res = self
            .gw_call(
                "favorite_song.getList",
                json!({
                    "user_id": session.user_id,
                    "nb": 200,
                    "start": 0,
                }),
            )
            .await;

        let mut tracks = match gw_res {
            Ok(v) => parse_deezer_gw_track_list(&v),
            Err(first_err) => {
                if let Some(fav_pid) = session.favorites_playlist_id.as_deref() {
                    let v = self
                        .gw_call(
                            "playlist.getSongs",
                            json!({
                                "playlist_id": fav_pid,
                                "nb": 200,
                                "start": 0,
                            }),
                        )
                        .await?;
                    parse_deezer_gw_track_list(&v)
                } else {
                    return Err(first_err);
                }
            }
        };
        for t in &mut tracks {
            t.liked = true;
        }
        Ok(tracks)
    }

    /// Likes or unlikes a Deezer track (`deezer:track:<id>`).
    pub async fn set_like_status(&self, track_id: &str, liked: bool) -> Result<()> {
        let raw_id = parse_deezer_track_id(track_id)
            .ok_or_else(|| anyhow!("Invalid Deezer track ID `{track_id}`"))?;
        let method = if liked {
            "favorite_song.add"
        } else {
            "favorite_song.remove"
        };
        self.gw_call(method, json!({ "SNG_ID": raw_id })).await?;
        Ok(())
    }

    /// Follows or unfollows a Deezer artist (`deezer:artist:<id>`).
    pub async fn set_artist_subscription(&self, artist_id: &str, subscribed: bool) -> Result<()> {
        let raw_id = artist_id
            .trim()
            .strip_prefix(DEEZER_ARTIST_PREFIX)
            .unwrap_or_else(|| artist_id.trim());
        if raw_id.is_empty() || !raw_id.bytes().all(|b| b.is_ascii_digit()) {
            return Err(anyhow!("Invalid Deezer artist ID `{artist_id}`"));
        }
        let method = deezer_artist_favorite_method(subscribed);
        self.gw_call(method, json!({ "ART_ID": raw_id })).await?;
        Ok(())
    }

    /// Creates a new Deezer playlist and optionally seeds it with Deezer track IDs.
    pub async fn create_playlist(
        &self,
        title: &str,
        description: &str,
        track_ids: &[String],
    ) -> Result<String> {
        let songs: Vec<Value> = track_ids
            .iter()
            .filter_map(|id| parse_deezer_track_id(id))
            .map(|raw| json!([raw, 0]))
            .collect();
        if !track_ids.is_empty() && songs.len() != track_ids.len() {
            return Err(anyhow!("One or more track IDs do not belong to Deezer"));
        }
        let data = self
            .gw_call(
                "playlist.create",
                json!({
                    "title": title.trim(),
                    "description": description.trim(),
                    "status": 1,
                    "songs": songs,
                }),
            )
            .await?;
        let raw_id = deezer_id_str(&data)
            .or_else(|| data.get("PLAYLIST_ID").and_then(deezer_id_str))
            .ok_or_else(|| anyhow!("Deezer playlist creation did not return an ID"))?;
        Ok(format_deezer_playlist_id(&raw_id))
    }

    /// Appends Deezer tracks to a Deezer playlist.
    pub async fn add_tracks_to_playlist(
        &self,
        playlist_id: &str,
        track_ids: &[String],
    ) -> Result<()> {
        if playlist_id.trim() == DEEZER_LIKED_ID {
            for tid in track_ids {
                self.set_like_status(tid, true).await?;
            }
            return Ok(());
        }
        let raw_pid = playlist_id
            .trim()
            .strip_prefix(DEEZER_PLAYLIST_PREFIX)
            .ok_or_else(|| anyhow!("Invalid Deezer playlist ID `{playlist_id}`"))?;
        if track_ids.is_empty() {
            return Ok(());
        }
        let songs: Vec<(String, Value)> = track_ids
            .iter()
            .filter_map(|id| {
                parse_deezer_track_id(id).map(|raw| (raw.to_string(), json!([raw, 0])))
            })
            .collect();
        if songs.len() != track_ids.len() {
            return Err(anyhow!("One or more track IDs do not belong to Deezer"));
        }
        let existing_ids: HashSet<String> = self
            .gw_call(
                "playlist.getSongs",
                json!({
                    "playlist_id": raw_pid,
                    "nb": 500,
                    "start": 0,
                }),
            )
            .await
            .ok()
            .map(|data| {
                parse_deezer_gw_track_list(&data)
                    .into_iter()
                    .filter_map(|t| parse_deezer_track_id(&t.id).map(str::to_string))
                    .collect()
            })
            .unwrap_or_default();
        let mut seen = existing_ids;
        let new_songs: Vec<Value> = songs
            .into_iter()
            .filter_map(|(raw_id, entry)| seen.insert(raw_id).then_some(entry))
            .collect();
        if new_songs.is_empty() {
            return Ok(());
        }
        match self
            .gw_call(
                "playlist.addSongs",
                json!({
                    "playlist_id": raw_pid,
                    "songs": new_songs,
                    "offset": -1,
                }),
            )
            .await
        {
            Ok(_) => Ok(()),
            Err(err) if err.to_string().contains("ERROR_DATA_EXISTS") => Ok(()),
            Err(err) => Err(err),
        }
    }

    /// Removes a track from a Deezer playlist.
    pub async fn remove_track_from_playlist(
        &self,
        playlist_id: &str,
        track_id: &str,
    ) -> Result<()> {
        if playlist_id.trim() == DEEZER_LIKED_ID {
            return self.set_like_status(track_id, false).await;
        }
        let raw_pid = playlist_id
            .trim()
            .strip_prefix(DEEZER_PLAYLIST_PREFIX)
            .ok_or_else(|| anyhow!("Invalid Deezer playlist ID `{playlist_id}`"))?;
        let raw_tid = parse_deezer_track_id(track_id)
            .ok_or_else(|| anyhow!("Invalid Deezer track ID `{track_id}`"))?;
        self.gw_call(
            "playlist.deleteSongs",
            json!({
                "playlist_id": raw_pid,
                "songs": [[raw_tid, 0]],
            }),
        )
        .await?;
        Ok(())
    }

    /// Adds or removes a Deezer album (`deezer:album:<id>`) from the user's favorites.
    pub async fn set_album_saved(&self, album_id: &str, saved: bool) -> Result<()> {
        let raw_id = album_id
            .trim()
            .strip_prefix(DEEZER_ALBUM_PREFIX)
            .unwrap_or_else(|| album_id.trim());
        if raw_id.is_empty() || !raw_id.bytes().all(|b| b.is_ascii_digit()) {
            return Err(anyhow!("Invalid Deezer album ID `{album_id}`"));
        }
        let method = if saved {
            "album.addFavorite"
        } else {
            "album.deleteFavorite"
        };
        self.gw_call(method, json!({ "ALB_ID": raw_id, "CT": 0 }))
            .await?;
        Ok(())
    }

    /// Adds or removes an external Deezer playlist or album from the user's library.
    pub async fn set_playlist_saved(&self, playlist_id: &str, saved: bool) -> Result<()> {
        let trimmed = playlist_id.trim();
        if trimmed.starts_with(DEEZER_ALBUM_PREFIX) {
            return self.set_album_saved(trimmed, saved).await;
        }
        let raw_pid = trimmed
            .strip_prefix(DEEZER_PLAYLIST_PREFIX)
            .ok_or_else(|| anyhow!("Invalid Deezer playlist ID `{playlist_id}`"))?;
        let method = if saved {
            "playlist.addFavorite"
        } else {
            "playlist.removeFavorite"
        };
        self.gw_call(method, json!({ "PARENT_PLAYLIST_ID": raw_pid }))
            .await?;
        Ok(())
    }

    /// Updates a user-owned Deezer playlist's title and/or description.
    pub async fn edit_playlist_metadata(
        &self,
        playlist_id: &str,
        title: Option<&str>,
        description: Option<&str>,
    ) -> Result<()> {
        let raw_pid = playlist_id
            .trim()
            .strip_prefix(DEEZER_PLAYLIST_PREFIX)
            .ok_or_else(|| anyhow!("Invalid Deezer playlist ID `{playlist_id}`"))?;
        let mut obj = serde_json::Map::new();
        obj.insert("playlist_id".to_string(), json!(raw_pid));
        if let Some(t) = title.map(str::trim).filter(|s| !s.is_empty()) {
            obj.insert("title".to_string(), json!(t));
        }
        if let Some(d) = description {
            obj.insert("description".to_string(), json!(d.trim()));
        }
        if obj.len() == 1 {
            return Ok(());
        }
        self.gw_call("playlist.update", Value::Object(obj)).await?;
        Ok(())
    }

    /// Permanently deletes a user-owned Deezer playlist.
    pub async fn delete_playlist(&self, playlist_id: &str) -> Result<()> {
        let raw_pid = playlist_id
            .trim()
            .strip_prefix(DEEZER_PLAYLIST_PREFIX)
            .ok_or_else(|| anyhow!("Invalid Deezer playlist ID `{playlist_id}`"))?;
        self.gw_call("playlist.delete", json!({ "playlist_id": raw_pid }))
            .await?;
        Ok(())
    }
}

pub(crate) fn parse_deezer_gw_user_playlists_with_loved(
    val: &Value,
    current_user_id: &str,
    favorites_playlist_id: Option<&str>,
) -> (Option<String>, Option<usize>, Vec<Playlist>) {
    let arr = val
        .pointer("/TAB/playlists/data")
        .and_then(Value::as_array)
        .or_else(|| val.get("data").and_then(Value::as_array));
    let Some(items) = arr else {
        return (None, None, Vec::new());
    };
    let mut loved_cover: Option<String> = None;
    let mut loved_count: Option<usize> = None;
    let mut out = Vec::new();
    for pl in items {
        let Some(id) = pl.get("PLAYLIST_ID").and_then(deezer_id_str) else {
            continue;
        };
        let track_count = pl
            .get("NB_SONG")
            .and_then(|v| {
                v.as_u64()
                    .or_else(|| v.as_str().and_then(|s| s.parse::<u64>().ok()))
            })
            .map(|n| n as usize);
        let pic_md5 = pl
            .get("PLAYLIST_PICTURE")
            .or_else(|| pl.get("MD5_IMAGE"))
            .or_else(|| pl.get("PICTURE"))
            .and_then(Value::as_str);
        let pic_type = pl.get("PICTURE_TYPE").and_then(Value::as_str);
        let thumbnail_url = pic_md5.and_then(|m| deezer_playlist_pic_url(m, pic_type, 500));

        // Capture Deezer's built-in "Loved Tracks" cover & count for `deezer:liked`.
        let pl_type = pl.get("TYPE").and_then(|v| {
            v.as_str()
                .and_then(|s| s.parse::<u64>().ok())
                .or_else(|| v.as_u64())
        });
        if pl_type == Some(4) || favorites_playlist_id == Some(id.as_str()) {
            if loved_cover.is_none() {
                loved_cover = thumbnail_url;
            }
            if loved_count.is_none() {
                loved_count = track_count;
            }
            continue;
        }
        let Some(name) = pl
            .get("TITLE")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty())
        else {
            continue;
        };
        let owner_id = pl.get("PARENT_USER_ID").and_then(deezer_id_str);
        let is_owned = !current_user_id.is_empty() && owner_id.as_deref() == Some(current_user_id);
        out.push(Playlist {
            id: format_deezer_playlist_id(&id),
            name: name.to_string(),
            source: ProviderSource::Deezer,
            track_count,
            thumbnail_url,
            is_owned,
        });
    }
    (loved_cover, loved_count, out)
}

pub(crate) fn parse_deezer_gw_saved_albums(val: &Value) -> Vec<HomeCard> {
    let arr = val
        .pointer("/TAB/albums/data")
        .and_then(Value::as_array)
        .or_else(|| val.get("data").and_then(Value::as_array));
    let Some(items) = arr else {
        return Vec::new();
    };
    items
        .iter()
        .filter_map(|alb| {
            let id = alb.get("ALB_ID").and_then(deezer_id_str)?;
            let title = alb
                .get("ALB_TITLE")
                .and_then(Value::as_str)?
                .trim()
                .to_string();
            if title.is_empty() {
                return None;
            }
            let artist = alb
                .get("ART_NAME")
                .and_then(Value::as_str)
                .unwrap_or_default()
                .trim();
            let year = alb
                .get("PHYSICAL_RELEASE_DATE")
                .or_else(|| alb.get("DIGITAL_RELEASE_DATE"))
                .and_then(Value::as_str)
                .and_then(|d| d.get(..4))
                .unwrap_or_default();
            let subtitle = match (artist.is_empty(), year.is_empty()) {
                (false, false) => format!("{artist} · {year}"),
                (false, true) => artist.to_string(),
                (true, false) => year.to_string(),
                (true, true) => String::new(),
            };
            let thumbnail_url = alb
                .get("ALB_PICTURE")
                .and_then(Value::as_str)
                .and_then(|md5| deezer_cover_url(md5, 500));
            Some(HomeCard {
                kind: HomeCardKind::Album,
                id: format_deezer_album_id(&id),
                title,
                subtitle,
                thumbnail_url,
                track: None,
            })
        })
        .collect()
}

pub(crate) fn deezer_artist_favorite_method(subscribed: bool) -> &'static str {
    if subscribed {
        "artist.addFavorite"
    } else {
        "artist.deleteFavorite"
    }
}

pub(crate) fn parse_deezer_gw_followed_artists(val: &Value) -> Vec<HomeCard> {
    let arr = val
        .pointer("/TAB/artists/data")
        .and_then(Value::as_array)
        .or_else(|| val.get("data").and_then(Value::as_array));
    let Some(items) = arr else {
        return Vec::new();
    };
    items
        .iter()
        .filter_map(|art| {
            let id = art.get("ART_ID").and_then(deezer_id_str)?;
            let name = art
                .get("ART_NAME")
                .and_then(Value::as_str)?
                .trim()
                .to_string();
            if name.is_empty() {
                return None;
            }
            let thumbnail_url = art
                .get("ART_PICTURE")
                .and_then(Value::as_str)
                .and_then(|md5| deezer_artist_image_url(md5, 500));
            Some(HomeCard {
                kind: HomeCardKind::Artist,
                id: format_deezer_artist_id(&id),
                title: name,
                subtitle: "Artist".to_string(),
                thumbnail_url,
                track: None,
            })
        })
        .collect()
}

fn parse_deezer_public_user_playlists(
    val: &Value,
    current_user_id: &str,
    favorites_playlist_id: Option<&str>,
) -> Vec<Playlist> {
    let Some(items) = val.get("data").and_then(Value::as_array) else {
        return Vec::new();
    };
    items
        .iter()
        .filter_map(|pl| {
            let id = pl.get("id").and_then(deezer_id_str)?;
            if pl
                .get("is_loved_track")
                .and_then(Value::as_bool)
                .unwrap_or(false)
                || favorites_playlist_id == Some(id.as_str())
            {
                return None;
            }
            let name = pl.get("title").and_then(Value::as_str)?.trim().to_string();
            if name.is_empty() {
                return None;
            }
            let track_count = pl
                .get("nb_tracks")
                .and_then(Value::as_u64)
                .map(|n| n as usize);
            let owner_id = pl.pointer("/creator/id").and_then(deezer_id_str);
            let is_owned =
                !current_user_id.is_empty() && owner_id.as_deref() == Some(current_user_id);
            Some(Playlist {
                id: format_deezer_playlist_id(&id),
                name,
                source: ProviderSource::Deezer,
                track_count,
                thumbnail_url: extract_deezer_public_image(pl),
                is_owned,
            })
        })
        .collect()
}
