//! YouTube Music account mutations, playlist management, and listening history controls.
//!
//! 1. **Track & Artist Signals**: track like/unlike, dislike + recommendation dismissal, and artist subscriptions.
//! 2. **Playlist CRUD**: create, edit metadata, add/remove/move items, save/unsave, and upload custom covers.
//! 3. **Listening History**: fetch reverse-chronological history and remove individual history entries.

use super::parsers::{
    collect_history_feedback_tokens, collect_tracks, extract_undo_feedback_token,
};
use super::radio::{is_valid_ytm_video_id, no_redirect_http_client};
use super::{YtMusicClient, WEB_USER_AGENT};
use crate::providers::Track;
use anyhow::{anyhow, Result};
use serde_json::{json, Value};
use std::collections::HashMap;
use std::time::Duration;

impl YtMusicClient {
    pub async fn set_like_status(&self, video_id: &str, like: bool) -> Result<()> {
        if !self.is_authenticated() {
            return Err(anyhow!("Sign in to YouTube Music in your browser first"));
        }
        let video_id = video_id.trim();
        if video_id.is_empty() {
            return Err(anyhow!("Missing target video ID"));
        }
        if !is_valid_ytm_video_id(video_id) {
            return Err(anyhow!(
                "Refusing non-YouTube Music track ID for YTM like mutation"
            ));
        }
        let endpoint = if like { "like/like" } else { "like/removelike" };
        let mut body = self.base_context().await;
        body["target"] = json!({ "videoId": video_id });
        let resp = self.post(endpoint, body).await?;
        Self::ensure_mutation_response_ok(&resp, "track like update")?;
        self.invalidate_cache(Some("VLLM")).await;
        Ok(())
    }

    pub async fn add_to_playlist(&self, playlist_browse_id: &str, video_id: &str) -> Result<()> {
        self.add_tracks_to_playlist(playlist_browse_id, &[video_id.to_string()])
            .await
    }

    /// Appends one or more tracks to a YouTube Music playlist (`browse/edit_playlist`),
    /// routing `"VLLM"` / `"LM"` to `like/like`.
    pub async fn add_tracks_to_playlist(
        &self,
        playlist_browse_id: &str,
        video_ids: &[String],
    ) -> Result<()> {
        if !self.is_authenticated() {
            return Err(anyhow!("Sign in to YouTube Music in your browser first"));
        }
        let mut unique_ids = Vec::new();
        let mut seen = std::collections::HashSet::new();
        for id in video_ids {
            let clean = id.trim();
            if !clean.is_empty() && seen.insert(clean.to_string()) {
                unique_ids.push(clean.to_string());
            }
        }
        if unique_ids.is_empty() {
            return Ok(());
        }

        let raw_id = playlist_browse_id
            .trim()
            .strip_prefix("VL")
            .unwrap_or(playlist_browse_id.trim());
        if raw_id.is_empty() {
            return Err(anyhow!("Missing target playlist ID"));
        }
        if raw_id == "LM" {
            for vid in &unique_ids {
                self.set_like_status(vid, true).await?;
            }
            return Ok(());
        }

        // Filter out tracks already in this playlist before mutating to prevent duplicates.
        let browse_key = format!("VL{raw_id}");
        let existing_ids: std::collections::HashSet<String> = {
            let mut cached_ids = {
                let guard = self.playlist_cache.lock().await;
                guard
                    .get(&browse_key)
                    .map(|(_, tracks)| tracks.iter().map(|t| t.id.clone()).collect())
            };
            if cached_ids.is_none() {
                let mut fetched = Vec::new();
                if self
                    .fetch_playlist_tracks_progressive(&browse_key, |batch, _| {
                        fetched.extend(batch);
                    })
                    .await
                    .is_ok()
                {
                    cached_ids = Some(fetched.into_iter().map(|t| t.id).collect());
                }
            }
            cached_ids.unwrap_or_default()
        };
        let to_add: Vec<String> = unique_ids
            .into_iter()
            .filter(|vid| !existing_ids.contains(vid))
            .collect();
        if to_add.is_empty() {
            return Ok(());
        }

        let actions: Vec<Value> = to_add
            .iter()
            .map(|vid| {
                json!({
                    "action": "ACTION_ADD_VIDEO",
                    "addedVideoId": vid,
                    "dedupeOption": "DEDUPE_OPTION_SKIP"
                })
            })
            .collect();
        let mut body = self.base_context().await;
        body["playlistId"] = json!(raw_id);
        body["actions"] = json!(actions);
        let resp = self.post("browse/edit_playlist", body).await?;
        Self::ensure_playlist_mutation_succeeded(&resp, "playlist update")?;
        self.invalidate_cache(Some(raw_id)).await;
        Ok(())
    }

    pub async fn remove_from_playlist(
        &self,
        playlist_browse_id: &str,
        video_id: &str,
        set_video_id: &str,
    ) -> Result<()> {
        if !self.is_authenticated() {
            return Err(anyhow!("Sign in to YouTube Music in your browser first"));
        }
        let raw_id = playlist_browse_id
            .trim()
            .strip_prefix("VL")
            .unwrap_or(playlist_browse_id.trim());
        let clean_video_id = video_id.trim();
        let clean_set_video_id = set_video_id.trim();
        if raw_id.is_empty() || clean_video_id.is_empty() {
            return Err(anyhow!("Missing playlist or video ID"));
        }
        if raw_id == "LM" {
            self.set_like_status(clean_video_id, false).await?;
            return Ok(());
        }
        if clean_set_video_id.is_empty() {
            return Err(anyhow!("Missing playlist item ID"));
        }
        let mut body = self.base_context().await;
        body["playlistId"] = json!(raw_id);
        body["actions"] = json!([{
            "action": "ACTION_REMOVE_VIDEO",
            "removedVideoId": clean_video_id,
            "setVideoId": clean_set_video_id
        }]);
        let resp = self.post("browse/edit_playlist", body).await?;
        Self::ensure_playlist_mutation_succeeded(&resp, "playlist item removal")?;
        self.invalidate_cache(Some(raw_id)).await;
        Ok(())
    }

    pub(super) fn build_move_playlist_track_action(
        set_video_id: &str,
        successor_set_video_id: Option<&str>,
    ) -> Value {
        let mut action = json!({
            "action": "ACTION_MOVE_VIDEO_BEFORE",
            "setVideoId": set_video_id.trim(),
        });
        if let Some(succ) = successor_set_video_id
            .map(str::trim)
            .filter(|s| !s.is_empty())
        {
            action["movedSetVideoIdSuccessor"] = json!(succ);
        }
        action
    }

    /// Reorders a track within a YouTube Music playlist (`ACTION_MOVE_VIDEO_BEFORE`).
    /// When `successor_set_video_id` is `None`, the track is moved to the end of the playlist.
    pub async fn move_playlist_track(
        &self,
        playlist_browse_id: &str,
        set_video_id: &str,
        successor_set_video_id: Option<&str>,
    ) -> Result<()> {
        if !self.is_authenticated() {
            return Err(anyhow!("Sign in to YouTube Music in your browser first"));
        }
        let raw_id = playlist_browse_id
            .trim()
            .strip_prefix("VL")
            .unwrap_or(playlist_browse_id.trim());
        if raw_id.is_empty() || raw_id == "LM" {
            return Err(anyhow!("This playlist cannot be reordered"));
        }
        let clean_set_video_id = set_video_id.trim();
        if clean_set_video_id.is_empty() {
            return Err(anyhow!("Missing playlist item ID"));
        }
        let mut body = self.base_context().await;
        body["playlistId"] = json!(raw_id);
        body["actions"] = json!([Self::build_move_playlist_track_action(
            clean_set_video_id,
            successor_set_video_id
        )]);
        let resp = self.post("browse/edit_playlist", body).await?;
        Self::ensure_playlist_mutation_succeeded(&resp, "playlist item reorder")?;
        self.invalidate_cache(Some(raw_id)).await;
        Ok(())
    }

    pub async fn create_playlist(&self, title: &str) -> Result<String> {
        let created = self.create_playlist_with_tracks(title, "", &[]).await?;
        Ok(created.strip_prefix("VL").unwrap_or(&created).to_string())
    }

    /// Creates a private YouTube Music playlist and optionally seeds it with `video_ids`,
    /// returning the normalized `VL...` browse ID.
    pub async fn create_playlist_with_tracks(
        &self,
        title: &str,
        description: &str,
        video_ids: &[String],
    ) -> Result<String> {
        if !self.is_authenticated() {
            return Err(anyhow!("Sign in to YouTube Music in your browser first"));
        }
        let clean_title = title.trim();
        if clean_title.is_empty() {
            return Err(anyhow!("Playlist title cannot be empty"));
        }
        let mut clean_ids = Vec::new();
        let mut seen = std::collections::HashSet::new();
        for id in video_ids {
            let trimmed = id.trim();
            if !trimmed.is_empty() && seen.insert(trimmed.to_string()) {
                clean_ids.push(trimmed.to_string());
            }
        }
        let mut body = self.base_context().await;
        body["title"] = json!(clean_title);
        if !description.trim().is_empty() {
            body["description"] = json!(description.trim());
        }
        body["privacyStatus"] = json!("PRIVATE");
        if !clean_ids.is_empty() {
            body["videoIds"] = json!(clean_ids);
        }
        let resp = self.post("playlist/create", body).await?;
        Self::ensure_mutation_response_ok(&resp, "playlist creation")?;
        let pid = resp
            .get("playlistId")
            .and_then(|v| v.as_str())
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .ok_or_else(|| anyhow!("Missing playlistId in response"))?;
        Ok(if pid.starts_with("VL") {
            pid.to_string()
        } else {
            format!("VL{pid}")
        })
    }

    /// Updates a user-owned YouTube Music playlist's title, description, and/or privacy status
    /// via `browse/edit_playlist` and invalidates local caches.
    pub async fn edit_playlist_metadata(
        &self,
        playlist_browse_id: &str,
        title: Option<&str>,
        description: Option<&str>,
        privacy: Option<&str>,
    ) -> Result<()> {
        if !self.is_authenticated() {
            return Err(anyhow!("Sign in to YouTube Music first"));
        }
        let raw_id = playlist_browse_id
            .trim()
            .strip_prefix("VL")
            .unwrap_or(playlist_browse_id.trim());
        if raw_id.is_empty() || raw_id == "LM" {
            return Err(anyhow!("This playlist cannot be edited"));
        }

        let mut actions: Vec<Value> = Vec::new();
        if let Some(name) = title.map(str::trim).filter(|s| !s.is_empty()) {
            actions.push(json!({
                "action": "ACTION_SET_PLAYLIST_NAME",
                "playlistName": name
            }));
        }
        if let Some(desc) = description {
            actions.push(json!({
                "action": "ACTION_SET_PLAYLIST_DESCRIPTION",
                "playlistDescription": desc.trim()
            }));
        }
        if let Some(priv_raw) = privacy.map(str::trim).filter(|s| !s.is_empty()) {
            let normalized = match priv_raw.to_ascii_uppercase().as_str() {
                "PUBLIC" => "PUBLIC",
                "UNLISTED" => "UNLISTED",
                _ => "PRIVATE",
            };
            actions.push(json!({
                "action": "ACTION_SET_PLAYLIST_PRIVACY",
                "playlistPrivacy": normalized
            }));
        }
        if actions.is_empty() {
            return Ok(());
        }

        let mut body = self.base_context().await;
        body["playlistId"] = json!(raw_id);
        body["actions"] = json!(actions);
        let resp = self.post("browse/edit_playlist", body).await?;
        Self::ensure_playlist_mutation_succeeded(&resp, "playlist metadata update")?;
        self.invalidate_cache(Some(raw_id)).await;
        Ok(())
    }

    /// Uploads a custom cover image to YouTube Music (`playlist_image_upload/playlist_custom_thumbnail`)
    /// and binds the resulting Scotty blob ID to the playlist via `ACTION_SET_CUSTOM_THUMBNAIL`.
    pub async fn upload_playlist_cover(
        &self,
        playlist_browse_id: &str,
        image_bytes: &[u8],
        mime_type: &str,
    ) -> Result<()> {
        if !self.is_authenticated() {
            return Err(anyhow!("Sign in to YouTube Music first"));
        }
        let raw_id = playlist_browse_id
            .trim()
            .strip_prefix("VL")
            .unwrap_or(playlist_browse_id.trim());
        if raw_id.is_empty() || raw_id == "LM" {
            return Err(anyhow!("This playlist cover cannot be edited"));
        }
        if image_bytes.is_empty() || image_bytes.len() > 10 * 1024 * 1024 {
            return Err(anyhow!("Cover image must be between 1 byte and 10 MB"));
        }

        self.ensure_channel_scope().await;
        let scope = self.channel_scope.read().await.clone().unwrap_or_default();
        let (cookie_hdr, auth_hdr) = match (
            self.cookies.ytm_cookie_header(),
            self.cookies.ytm_sapisidhash(),
        ) {
            (Some(c), Some(a)) => (c, a),
            _ => return Err(anyhow!("Missing YouTube Music auth cookies")),
        };

        let mime = match mime_type.trim().to_ascii_lowercase().as_str() {
            "image/png" => "image/png",
            "image/webp" => "image/webp",
            _ => "image/jpeg",
        };
        const UPLOAD_ENDPOINT: &str =
            "https://music.youtube.com/playlist_image_upload/playlist_custom_thumbnail";

        // Step 1: Reserve resumable Scotty upload slot.
        let mut start_req = self
            .http
            .post(UPLOAD_ENDPOINT)
            .header("User-Agent", WEB_USER_AGENT)
            .header("Origin", "https://music.youtube.com")
            .header("X-Origin", "https://music.youtube.com")
            .header("Referer", "https://music.youtube.com/")
            .header("Cookie", &cookie_hdr)
            .header("Authorization", &auth_hdr)
            .header("X-Goog-AuthUser", "0")
            .header("X-Goog-Upload-Command", "start")
            .header("X-Goog-Upload-Protocol", "resumable")
            .header(
                "X-Goog-Upload-Header-Content-Length",
                image_bytes.len().to_string(),
            )
            .header("X-Goog-Upload-Header-Content-Type", mime)
            .header("Content-Length", "0");
        if let Some(ref page_id) = scope.page_id {
            start_req = start_req.header("X-Goog-PageId", page_id);
        }
        let start_resp = start_req.send().await?;
        if !start_resp.status().is_success() {
            return Err(anyhow!(
                "YouTube Music cover upload handshake failed (HTTP {})",
                start_resp.status()
            ));
        }

        let upload_url = start_resp
            .headers()
            .get("x-goog-upload-url")
            .and_then(|v| v.to_str().ok())
            .map(str::to_string)
            .or_else(|| {
                start_resp
                    .headers()
                    .get("x-guploader-uploadid")
                    .and_then(|v| v.to_str().ok())
                    .map(|uid| {
                        format!("{UPLOAD_ENDPOINT}?upload_id={uid}&upload_protocol=resumable")
                    })
            })
            .ok_or_else(|| anyhow!("Missing upload URL / upload ID from YouTube Music"))?;

        let parsed_upload = reqwest::Url::parse(upload_url.trim())
            .map_err(|err| anyhow!("Invalid YouTube Music upload URL: {err}"))?;
        let upload_host = parsed_upload
            .host_str()
            .map(|h| h.trim_end_matches('.').to_ascii_lowercase())
            .unwrap_or_default();
        let allowed_google_upload_host = upload_host == "music.youtube.com"
            || upload_host.ends_with(".youtube.com")
            || upload_host.ends_with(".googleapis.com")
            || upload_host.ends_with(".googleusercontent.com");
        if parsed_upload.scheme() != "https"
            || !parsed_upload.username().is_empty()
            || parsed_upload.password().is_some()
            || !allowed_google_upload_host
        {
            return Err(anyhow!("Rejected untrusted YouTube Music upload URL"));
        }

        // Step 2: Upload raw image bytes and finalize to receive the encrypted blob ID.
        let mut put_req = no_redirect_http_client()?
            .post(parsed_upload)
            .timeout(Duration::from_secs(30))
            .header("User-Agent", WEB_USER_AGENT)
            .header("Origin", "https://music.youtube.com")
            .header("X-Origin", "https://music.youtube.com")
            .header("Referer", "https://music.youtube.com/")
            .header("Cookie", &cookie_hdr)
            .header("Authorization", &auth_hdr)
            .header("X-Goog-AuthUser", "0")
            .header("X-Goog-Upload-Command", "upload, finalize")
            .header("X-Goog-Upload-Offset", "0")
            .header("Content-Type", mime)
            .body(image_bytes.to_vec());
        if let Some(ref page_id) = scope.page_id {
            put_req = put_req.header("X-Goog-PageId", page_id);
        }
        let put_resp = put_req.send().await?;
        if !put_resp.status().is_success() {
            return Err(anyhow!(
                "YouTube Music cover image upload failed (HTTP {})",
                put_resp.status()
            ));
        }
        let raw_text =
            crate::providers::read_response_text_limited(put_resp, 1024 * 1024, "ytmusic").await?;
        let trimmed = raw_text
            .strip_prefix(")]}'\n")
            .or_else(|| raw_text.strip_prefix(")]}'"))
            .unwrap_or(&raw_text)
            .trim();
        let blob_id = serde_json::from_str::<Value>(trimmed)
            .ok()
            .and_then(|v| {
                v.get("encryptedBlobId")
                    .or_else(|| v.get("playlistScottyEncryptedBlobId"))
                    .and_then(Value::as_str)
                    .map(str::to_string)
            })
            .filter(|s| !s.is_empty())
            .or_else(|| {
                if !trimmed.is_empty() && !trimmed.starts_with('{') && !trimmed.starts_with('<') {
                    Some(trimmed.to_string())
                } else {
                    None
                }
            })
            .ok_or_else(|| anyhow!("Missing encryptedBlobId from YouTube Music upload response"))?;

        // Step 3: Bind custom thumbnail blob to the playlist via browse/edit_playlist.
        let mut body = self.base_context().await;
        body["playlistId"] = json!(raw_id);
        body["actions"] = json!([{
            "action": "ACTION_SET_CUSTOM_THUMBNAIL",
            "addedCustomThumbnail": {
                "imageKey": {
                    "type": "PLAYLIST_IMAGE_TYPE_CUSTOM_THUMBNAIL",
                    "name": "studio_square_thumbnail"
                },
                "playlistScottyEncryptedBlobId": blob_id
            }
        }]);
        let primary = self.post("browse/edit_playlist", body).await;
        let ok = primary.as_ref().is_ok_and(|resp| {
            Self::ensure_playlist_mutation_succeeded(resp, "custom playlist cover").is_ok()
        });
        if !ok {
            let mut fallback = self.base_context().await;
            fallback["playlistId"] = json!(raw_id);
            fallback["actions"] = json!([{
                "action": "ACTION_SET_CUSTOM_THUMBNAIL",
                "addedCustomThumbnail": {
                    "playlistScottyEncryptedBlobId": blob_id
                }
            }]);
            let resp = self.post("browse/edit_playlist", fallback).await?;
            Self::ensure_playlist_mutation_succeeded(&resp, "custom playlist cover")?;
        }
        self.invalidate_cache(Some(raw_id)).await;
        Ok(())
    }

    /// Fetches the signed-in listener's reverse-chronological YTM listening history (`FEmusic_history`).
    pub async fn fetch_listening_history(&self) -> Result<Vec<Track>> {
        if !self.is_authenticated() {
            return Ok(Vec::new());
        }
        let mut body = self.base_context().await;
        body["browseId"] = json!("FEmusic_history");
        let data = self.post("browse", body).await?;
        let mut tokens = HashMap::new();
        collect_history_feedback_tokens(&data, &mut tokens);
        *self.history_feedback_tokens.write().await = tokens;
        let mut tracks = Vec::new();
        collect_tracks(&data, &mut tracks);
        let mut seen = std::collections::HashSet::new();
        tracks.retain(|t| !t.id.is_empty() && seen.insert(t.id.clone()));
        tracks.truncate(50);
        Ok(tracks)
    }

    /// Removes `video_id` from the signed-in listener's YTM listening history (`FEmusic_history`)
    /// using cached or freshly fetched InnerTube feedback tokens.
    pub async fn remove_from_listening_history(&self, video_id: &str) -> Result<bool> {
        let vid = video_id.trim();
        if !self.is_authenticated() || !is_valid_ytm_video_id(vid) {
            return Ok(false);
        }
        let mut tokens = self
            .history_feedback_tokens
            .read()
            .await
            .get(vid)
            .cloned()
            .unwrap_or_default();
        if tokens.is_empty() {
            let _ = self.fetch_listening_history().await?;
            tokens = self
                .history_feedback_tokens
                .read()
                .await
                .get(vid)
                .cloned()
                .unwrap_or_default();
        }
        if tokens.is_empty() {
            return Ok(false);
        }
        let mut body = self.base_context().await;
        body["feedbackTokens"] = json!(tokens);
        body["isFeedbackTokenUnencrypted"] = json!(false);
        body["shouldMerge"] = json!(false);
        let response = self.post("feedback", body).await?;
        Self::ensure_feedback_succeeded(&response, "listening history removal")?;
        self.history_feedback_tokens.write().await.remove(vid);
        Ok(true)
    }

    /// Marks a YouTube Music video as disliked.
    pub async fn set_dislike_status(&self, video_id: &str) -> Result<()> {
        self.set_dislike_flag(video_id, true).await
    }

    /// Sets (`disliked == true` → `like/dislike` + optional `feedback` "Not interested" dismiss)
    /// or clears (`disliked == false` → `like/removelike` + optional `feedback` undo) the
    /// dislike / recommendation-dismissal signal for a YouTube Music track.
    pub async fn set_dislike_flag(&self, video_id: &str, disliked: bool) -> Result<()> {
        if !self.is_authenticated() {
            return Err(anyhow!("Sign in to YouTube Music in your browser first"));
        }
        let video_id = video_id.trim();
        if video_id.is_empty() {
            return Err(anyhow!("Missing target video ID"));
        }
        if !is_valid_ytm_video_id(video_id) {
            return Err(anyhow!(
                "Refusing non-YouTube Music track ID for YTM dislike mutation"
            ));
        }
        let mut body = self.base_context().await;
        body["target"] = json!({ "videoId": video_id });
        let resp = self.post(dislike_endpoint(disliked), body).await?;
        Self::ensure_mutation_response_ok(&resp, "track dislike update")?;

        if disliked {
            let mut token_entry = self
                .not_interested_feedback_tokens
                .read()
                .await
                .get(video_id)
                .cloned();
            if token_entry.is_none() {
                let mut next_body = self.base_context().await;
                next_body["videoId"] = json!(video_id);
                next_body["isAudioOnly"] = json!(true);
                if let Ok(Ok(next_data)) =
                    tokio::time::timeout(Duration::from_secs(3), self.post("next", next_body)).await
                {
                    self.harvest_not_interested_tokens(&next_data).await;
                    token_entry = self
                        .not_interested_feedback_tokens
                        .read()
                        .await
                        .get(video_id)
                        .cloned();
                }
            }
            if let Some(entry) = token_entry {
                let mut fb_body = self.base_context().await;
                fb_body["feedbackTokens"] = json!([entry.dismiss_token]);
                fb_body["isFeedbackTokenUnencrypted"] = json!(false);
                fb_body["shouldMerge"] = json!(false);
                match tokio::time::timeout(Duration::from_secs(4), self.post("feedback", fb_body))
                    .await
                {
                    Ok(Ok(resp)) => {
                        if let Some(undo) = extract_undo_feedback_token(&resp).or(entry.undo_token)
                        {
                            let mut guard = self.not_interested_undo_tokens.write().await;
                            if guard.len() >= 256 && !guard.contains_key(video_id) {
                                if let Some(evict_key) = guard.keys().next().cloned() {
                                    guard.remove(&evict_key);
                                }
                            }
                            guard.insert(video_id.to_string(), undo);
                        }
                    }
                    Ok(Err(err)) => {
                        tracing::debug!(
                            provider = "ytmusic",
                            video_id = %video_id,
                            error = %err,
                            "not-interested feedback call failed after dislike"
                        );
                    }
                    Err(_) => {
                        tracing::debug!(
                            provider = "ytmusic",
                            video_id = %video_id,
                            "not-interested feedback call timed out after dislike"
                        );
                    }
                }
            }
        } else if let Some(undo_token) = self
            .not_interested_undo_tokens
            .write()
            .await
            .remove(video_id)
        {
            let mut fb_body = self.base_context().await;
            fb_body["feedbackTokens"] = json!([undo_token]);
            fb_body["isFeedbackTokenUnencrypted"] = json!(false);
            fb_body["shouldMerge"] = json!(false);
            if let Ok(Err(err)) =
                tokio::time::timeout(Duration::from_secs(4), self.post("feedback", fb_body)).await
            {
                tracing::debug!(
                    provider = "ytmusic",
                    video_id = %video_id,
                    error = %err,
                    "undo not-interested feedback call failed after removelike"
                );
            }
        }

        self.invalidate_cache(Some("VLLM")).await;
        Ok(())
    }

    /// Subscribes (`subscribed == true` → `subscription/subscribe`) or unsubscribes
    /// (`subscribed == false` → `subscription/unsubscribe`) to a YouTube Music artist channel.
    pub async fn set_artist_subscription(&self, channel_id: &str, subscribed: bool) -> Result<()> {
        if !self.is_authenticated() {
            return Err(anyhow!("Sign in to YouTube Music in your browser first"));
        }
        let raw = channel_id.trim();
        let canonical = Self::canonical_artist_channel_id(raw);
        if canonical.is_empty() {
            return Err(anyhow!("Missing target artist channel ID"));
        }
        let mut body = self.base_context().await;
        body["channelIds"] = json!([canonical]);
        let resp = self.post(subscribe_endpoint(subscribed), body).await?;
        Self::ensure_mutation_response_ok(&resp, "artist subscription update")?;
        let mut cache = self.artist_cache.lock().await;
        cache.remove(raw);
        cache.remove(canonical);
        cache.remove(&format!("MPLA{canonical}"));
        Ok(())
    }

    /// Saves or removes a YouTube Music playlist or album (`MPREb_...` / `OLAK5uy_...`) from the user's library.
    pub async fn set_playlist_saved(&self, playlist_id: &str, save: bool) -> Result<()> {
        if !self.is_authenticated() {
            return Err(anyhow!("Sign in to YouTube Music in your browser first"));
        }
        let raw_id = playlist_id.trim();
        let bare_id = raw_id.strip_prefix("VL").unwrap_or(raw_id);
        if bare_id.is_empty() {
            return Err(anyhow!("Missing target playlist ID"));
        }
        // YTM album browse IDs (`MPREb_...`) must be resolved to their audio playlist ID (`OLAK5uy_...`)
        // before calling InnerTube `like/like` or `like/removelike`.
        let target_id = if bare_id.starts_with("MPREb_") {
            let detail = self.fetch_album_detail(bare_id).await?;
            detail
                .playlist_id
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(|s| s.strip_prefix("VL").unwrap_or(s).to_string())
                .ok_or_else(|| anyhow!("Album `{bare_id}` has no saveable playlist ID"))?
        } else {
            bare_id.to_string()
        };
        let mut body = self.base_context().await;
        body["target"] = json!({ "playlistId": target_id });
        let endpoint = if save { "like/like" } else { "like/removelike" };
        let resp = self.post(endpoint, body).await?;
        Self::ensure_mutation_response_ok(&resp, "playlist save update")?;
        self.invalidate_cache(None).await;
        Ok(())
    }

    /// Permanently deletes a user-owned YouTube Music playlist.
    pub async fn delete_playlist(&self, playlist_id: &str) -> Result<()> {
        if !self.is_authenticated() {
            return Err(anyhow!("Sign in to YouTube Music in your browser first"));
        }
        let raw_id = playlist_id.trim();
        let bare_id = raw_id.strip_prefix("VL").unwrap_or(raw_id);
        if bare_id.is_empty() {
            return Err(anyhow!("Missing target playlist ID"));
        }
        let mut body = self.base_context().await;
        body["playlistId"] = json!(bare_id);
        let resp = self.post("playlist/delete", body).await?;
        Self::ensure_mutation_response_ok(&resp, "playlist deletion")?;
        self.invalidate_cache(None).await;
        Ok(())
    }
}

/// Maps the dislike flag to the InnerTube rating endpoint.
pub(super) fn dislike_endpoint(disliked: bool) -> &'static str {
    if disliked {
        "like/dislike"
    } else {
        "like/removelike"
    }
}

/// Maps the artist subscription flag to the InnerTube subscription endpoint.
pub(super) fn subscribe_endpoint(subscribed: bool) -> &'static str {
    if subscribed {
        "subscription/subscribe"
    } else {
        "subscription/unsubscribe"
    }
}
