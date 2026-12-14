//! UniFFI YouTube Music mutation methods, stream/video resolution, and lyrics lookup.
//!
//! 1. **Account & Playlist Mutations**: like/dislike, artist subscription, playback telemetry,
//!    playlist create/edit/save/cover upload, and track add/remove.
//! 2. **Stream & Lyrics Resolution**: fast/recovery/lossless/Hi-Fi stream resolution, music video
//!    candidates & streams, server lyrics, and multi-source lyrics lookup.

use crate::error::SonataAndroidError;
use crate::media_types::{
    lyrics_state_to_android, AndroidAudioQualityTier, AndroidHeader, AndroidLyricLine,
    AndroidLyricsProviderResult, AndroidLyricsSyncKind, AndroidMusicVideoCandidate,
    AndroidResolvedMusicVideo, AndroidResolvedStream, AndroidTrack,
};
use crate::SonataAndroidEngine;
use sonata_core::cache::DEFAULT_CACHE_LIMIT_BYTES;
use sonata_core::error::CoreError;
use sonata_core::lyrics::lrclib;
use sonata_core::providers::hifi::ResolvedStream;
use sonata_core::providers::servers::parse_server_item_id;
use sonata_core::providers::{
    is_deezer_id, is_qobuz_id, is_tidal_id, is_valid_ytm_video_id, CatalogProvider,
    StreamQualityTier, Track,
};

#[uniffi::export(async_runtime = "tokio")]
impl SonataAndroidEngine {
    /// Persists like/unlike status routed strictly to the active signed-in provider.
    pub async fn set_like_status(
        &self,
        video_id: String,
        liked: bool,
    ) -> Result<(), SonataAndroidError> {
        let trimmed = video_id.trim();
        if is_tidal_id(trimmed) {
            if !self.is_provider_enabled(CatalogProvider::Tidal) {
                return Ok(());
            }
            self.current_tidal().set_like_status(trimmed, liked).await?;
            return Ok(());
        }
        if is_qobuz_id(trimmed) {
            if !self.is_provider_enabled(CatalogProvider::Qobuz) {
                return Ok(());
            }
            self.current_qobuz().set_like_status(trimmed, liked).await?;
            return Ok(());
        }
        if is_deezer_id(trimmed) {
            if !self.is_provider_enabled(CatalogProvider::Deezer) {
                return Ok(());
            }
            self.current_deezer()
                .set_like_status(trimmed, liked)
                .await?;
            return Ok(());
        }
        if !self.is_provider_enabled(CatalogProvider::YouTubeMusic)
            || !is_valid_ytm_video_id(trimmed)
        {
            return Ok(());
        }
        let ytm = self.current_ytm();
        ytm.set_like_status(trimmed, liked).await?;
        Ok(())
    }

    /// Sets or clears the YouTube Music dislike signal strictly for YTM-native tracks while YTM is active and signed in.
    pub async fn set_dislike_status(
        &self,
        video_id: String,
        disliked: bool,
    ) -> Result<(), SonataAndroidError> {
        if self.current_active_provider() != CatalogProvider::YouTubeMusic {
            return Ok(());
        }
        self.require_provider_enabled(CatalogProvider::YouTubeMusic)?;
        let trimmed = video_id.trim();
        let ytm = self.current_ytm();
        ytm.set_dislike_flag(trimmed, disliked).await?;
        Ok(())
    }

    /// Subscribes or unsubscribes to an artist channel routed strictly to the active signed-in provider.
    pub async fn set_artist_subscription(
        &self,
        channel_id: String,
        subscribed: bool,
    ) -> Result<(), SonataAndroidError> {
        let trimmed = channel_id.trim();
        if is_tidal_id(trimmed) {
            self.require_provider_enabled(CatalogProvider::Tidal)?;
            self.current_tidal()
                .set_artist_subscription(trimmed, subscribed)
                .await?;
            return Ok(());
        }
        if is_qobuz_id(trimmed) {
            self.require_provider_enabled(CatalogProvider::Qobuz)?;
            self.current_qobuz()
                .set_artist_subscription(trimmed, subscribed)
                .await?;
            return Ok(());
        }
        if is_deezer_id(trimmed) {
            self.require_provider_enabled(CatalogProvider::Deezer)?;
            self.current_deezer()
                .set_artist_subscription(trimmed, subscribed)
                .await?;
            return Ok(());
        }
        match self.require_active_signed_in_provider()? {
            CatalogProvider::YouTubeMusic => {
                let ytm = self.current_ytm();
                ytm.set_artist_subscription(trimmed, subscribed).await?;
            }
            CatalogProvider::Tidal => {
                self.current_tidal()
                    .set_artist_subscription(trimmed, subscribed)
                    .await?;
            }
            CatalogProvider::Qobuz => {
                self.current_qobuz()
                    .set_artist_subscription(trimmed, subscribed)
                    .await?;
            }
            CatalogProvider::Deezer => {
                self.current_deezer()
                    .set_artist_subscription(trimmed, subscribed)
                    .await?;
            }
        }
        Ok(())
    }

    /// Reports single-track playback telemetry strictly to the active signed-in provider (YouTube Music or Deezer).
    pub async fn report_playback(
        &self,
        video_id: String,
        playlist_id: Option<String>,
        duration_secs: Option<u64>,
    ) -> Result<(), SonataAndroidError> {
        let trimmed = video_id.trim();
        let active = self.current_active_provider();
        if !self.is_provider_signed_in(active) {
            return Ok(());
        }
        match active {
            CatalogProvider::YouTubeMusic => {
                if !is_valid_ytm_video_id(trimmed) {
                    return Ok(());
                }
                let ytm = self.current_ytm();
                ytm.report_playback(trimmed, None, duration_secs).await?;
                Ok(())
            }
            CatalogProvider::Deezer => {
                if !is_deezer_id(trimmed) {
                    return Ok(());
                }
                self.current_deezer()
                    .report_playback(trimmed, playlist_id.as_deref(), duration_secs)
                    .await?;
                Ok(())
            }
            CatalogProvider::Tidal | CatalogProvider::Qobuz => Ok(()),
        }
    }

    /// Appends one or more tracks to a playlist routed strictly to the active signed-in provider.
    pub async fn add_tracks_to_playlist(
        &self,
        playlist_id: String,
        video_ids: Vec<String>,
    ) -> Result<(), SonataAndroidError> {
        if is_tidal_id(&playlist_id) {
            self.require_provider_enabled(CatalogProvider::Tidal)?;
            self.current_tidal()
                .add_tracks_to_playlist(&playlist_id, &video_ids)
                .await?;
            self.invalidate_cached_playlists().await;
            return Ok(());
        }
        if is_qobuz_id(&playlist_id) {
            self.require_provider_enabled(CatalogProvider::Qobuz)?;
            self.current_qobuz()
                .add_tracks_to_playlist(&playlist_id, &video_ids)
                .await?;
            self.invalidate_cached_playlists().await;
            return Ok(());
        }
        if is_deezer_id(&playlist_id) {
            self.require_provider_enabled(CatalogProvider::Deezer)?;
            self.current_deezer()
                .add_tracks_to_playlist(&playlist_id, &video_ids)
                .await?;
            self.invalidate_cached_playlists().await;
            return Ok(());
        }
        self.require_provider_enabled(CatalogProvider::YouTubeMusic)?;
        let ytm = self.current_ytm();
        ytm.add_tracks_to_playlist(&playlist_id, &video_ids).await?;
        self.invalidate_cached_playlists().await;
        Ok(())
    }

    /// Removes a track from a user-owned playlist routed strictly to the active signed-in provider.
    pub async fn remove_track_from_playlist(
        &self,
        playlist_id: String,
        video_id: String,
        set_video_id: Option<String>,
    ) -> Result<(), SonataAndroidError> {
        if is_tidal_id(&playlist_id) {
            self.require_provider_enabled(CatalogProvider::Tidal)?;
            self.current_tidal()
                .remove_track_from_playlist(&playlist_id, &video_id)
                .await?;
            self.invalidate_cached_playlists().await;
            return Ok(());
        }
        if is_qobuz_id(&playlist_id) {
            self.require_provider_enabled(CatalogProvider::Qobuz)?;
            self.current_qobuz()
                .remove_track_from_playlist(&playlist_id, &video_id)
                .await?;
            self.invalidate_cached_playlists().await;
            return Ok(());
        }
        if is_deezer_id(&playlist_id) {
            self.require_provider_enabled(CatalogProvider::Deezer)?;
            self.current_deezer()
                .remove_track_from_playlist(&playlist_id, &video_id)
                .await?;
            self.invalidate_cached_playlists().await;
            return Ok(());
        }
        self.require_provider_enabled(CatalogProvider::YouTubeMusic)?;
        let ytm = self.current_ytm();
        let raw_playlist_id = playlist_id
            .trim()
            .strip_prefix("VL")
            .unwrap_or(playlist_id.trim());
        if raw_playlist_id == "LM" {
            ytm.remove_from_playlist(&playlist_id, &video_id, "")
                .await?;
            self.invalidate_cached_playlists().await;
            return Ok(());
        }
        let resolved_set_id = match set_video_id.filter(|s| !s.trim().is_empty()) {
            Some(id) => id,
            None => {
                let mut found: Option<String> = None;
                let target_id = video_id.trim();
                ytm.fetch_playlist_tracks_progressive(&playlist_id, |batch, _| {
                    if found.is_none() {
                        if let Some(track) = batch.into_iter().find(|t| t.id == target_id) {
                            found = track.set_video_id;
                        }
                    }
                })
                .await?;
                found.ok_or_else(|| SonataAndroidError::NotFound {
                    reason: "Track entry could not be resolved in this YouTube Music playlist"
                        .to_string(),
                })?
            }
        };
        ytm.remove_from_playlist(&playlist_id, &video_id, &resolved_set_id)
            .await?;
        self.invalidate_cached_playlists().await;
        Ok(())
    }

    /// Creates a new playlist strictly on the active signed-in catalog provider.
    pub async fn create_playlist(
        &self,
        title: String,
        description: String,
        video_ids: Vec<String>,
    ) -> Result<String, SonataAndroidError> {
        let pid = match self.require_active_signed_in_provider()? {
            CatalogProvider::YouTubeMusic => {
                self.current_ytm()
                    .create_playlist_with_tracks(&title, &description, &video_ids)
                    .await?
            }
            CatalogProvider::Tidal => {
                self.current_tidal()
                    .create_playlist(&title, &description, &video_ids)
                    .await?
            }
            CatalogProvider::Qobuz => {
                self.current_qobuz()
                    .create_playlist(&title, &description, &video_ids)
                    .await?
            }
            CatalogProvider::Deezer => {
                self.current_deezer()
                    .create_playlist(&title, &description, &video_ids)
                    .await?
            }
        };
        self.invalidate_cached_playlists().await;
        Ok(pid)
    }

    /// Saves or removes an external playlist or album routed strictly to the active signed-in provider.
    pub async fn set_playlist_saved(
        &self,
        playlist_id: String,
        saved: bool,
    ) -> Result<(), SonataAndroidError> {
        if is_tidal_id(&playlist_id) {
            self.require_provider_enabled(CatalogProvider::Tidal)?;
            self.current_tidal()
                .set_playlist_saved(&playlist_id, saved)
                .await?;
            self.invalidate_cached_playlists().await;
            return Ok(());
        }
        if is_qobuz_id(&playlist_id) {
            self.require_provider_enabled(CatalogProvider::Qobuz)?;
            self.current_qobuz()
                .set_playlist_saved(&playlist_id, saved)
                .await?;
            self.invalidate_cached_playlists().await;
            return Ok(());
        }
        if is_deezer_id(&playlist_id) {
            self.require_provider_enabled(CatalogProvider::Deezer)?;
            self.current_deezer()
                .set_playlist_saved(&playlist_id, saved)
                .await?;
            self.invalidate_cached_playlists().await;
            return Ok(());
        }
        self.require_provider_enabled(CatalogProvider::YouTubeMusic)?;
        let ytm = self.current_ytm();
        ytm.set_playlist_saved(&playlist_id, saved).await?;
        self.invalidate_cached_playlists().await;
        Ok(())
    }

    /// Updates a user-owned playlist's title/description routed strictly to the active signed-in provider.
    pub async fn edit_playlist_metadata(
        &self,
        playlist_id: String,
        title: Option<String>,
        description: Option<String>,
        privacy: Option<String>,
    ) -> Result<(), SonataAndroidError> {
        if is_tidal_id(&playlist_id) {
            self.require_provider_enabled(CatalogProvider::Tidal)?;
            self.current_tidal()
                .edit_playlist_metadata(&playlist_id, title.as_deref(), description.as_deref())
                .await?;
            self.invalidate_cached_playlists().await;
            return Ok(());
        }
        if is_qobuz_id(&playlist_id) {
            self.require_provider_enabled(CatalogProvider::Qobuz)?;
            self.current_qobuz()
                .edit_playlist_metadata(&playlist_id, title.as_deref(), description.as_deref())
                .await?;
            self.invalidate_cached_playlists().await;
            return Ok(());
        }
        if is_deezer_id(&playlist_id) {
            self.require_provider_enabled(CatalogProvider::Deezer)?;
            self.current_deezer()
                .edit_playlist_metadata(&playlist_id, title.as_deref(), description.as_deref())
                .await?;
            self.invalidate_cached_playlists().await;
            return Ok(());
        }
        self.require_provider_enabled(CatalogProvider::YouTubeMusic)?;
        let ytm = self.current_ytm();
        ytm.edit_playlist_metadata(
            &playlist_id,
            title.as_deref(),
            description.as_deref(),
            privacy.as_deref(),
        )
        .await?;
        self.invalidate_cached_playlists().await;
        Ok(())
    }

    /// Permanently deletes a user-owned playlist routed strictly to the active signed-in provider.
    pub async fn delete_playlist(&self, playlist_id: String) -> Result<(), SonataAndroidError> {
        if is_tidal_id(&playlist_id) {
            self.require_provider_enabled(CatalogProvider::Tidal)?;
            self.current_tidal().delete_playlist(&playlist_id).await?;
            self.invalidate_cached_playlists().await;
            return Ok(());
        }
        if is_qobuz_id(&playlist_id) {
            self.require_provider_enabled(CatalogProvider::Qobuz)?;
            self.current_qobuz().delete_playlist(&playlist_id).await?;
            self.invalidate_cached_playlists().await;
            return Ok(());
        }
        if is_deezer_id(&playlist_id) {
            self.require_provider_enabled(CatalogProvider::Deezer)?;
            self.current_deezer().delete_playlist(&playlist_id).await?;
            self.invalidate_cached_playlists().await;
            return Ok(());
        }
        self.require_provider_enabled(CatalogProvider::YouTubeMusic)?;
        let ytm = self.current_ytm();
        ytm.delete_playlist(&playlist_id).await?;
        self.invalidate_cached_playlists().await;
        Ok(())
    }

    /// Uploads a custom cover image (`JPEG`/`PNG`/`WebP` bytes) to YouTube Music and binds it to the playlist.
    pub async fn upload_playlist_cover(
        &self,
        playlist_id: String,
        image_bytes: Vec<u8>,
        mime_type: String,
    ) -> Result<(), SonataAndroidError> {
        self.require_provider_enabled(CatalogProvider::YouTubeMusic)?;
        let ytm = self.current_ytm();
        ytm.upload_playlist_cover(&playlist_id, &image_bytes, &mime_type)
            .await?;
        self.invalidate_cached_playlists().await;
        Ok(())
    }

    /// Sets the active playback quality tier ceiling across all streaming providers and clears cached stream URLs.
    pub async fn set_audio_quality(&self, tier: AndroidAudioQualityTier) {
        let core_tier: StreamQualityTier = tier.into();
        {
            let mut guard = self
                .audio_quality
                .write()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            *guard = core_tier;
        }
        let resolver = self.current_resolver();
        resolver.set_quality_tier(core_tier);
        resolver.clear_all_stream_caches().await;
    }

    /// Resolves a fast-start audio stream URL and HTTP headers for Media3 `ExoPlayer`.
    /// Enforces strict isolation: inactive or signed-out catalog providers are disabled.
    pub async fn resolve_stream(
        &self,
        track: AndroidTrack,
    ) -> Result<AndroidResolvedStream, SonataAndroidError> {
        let quality = self.current_audio_quality();
        if is_tidal_id(&track.id) {
            self.require_provider_enabled(CatalogProvider::Tidal)?;
            let stream = self
                .current_tidal()
                .resolve_stream_with_quality(&track.id, quality)
                .await?;
            return Ok(stream.into());
        }
        if is_qobuz_id(&track.id) {
            self.require_provider_enabled(CatalogProvider::Qobuz)?;
            let stream = self
                .current_qobuz()
                .resolve_stream_with_quality(&track.id, quality)
                .await?;
            return Ok(stream.into());
        }
        if is_deezer_id(&track.id) {
            self.require_provider_enabled(CatalogProvider::Deezer)?;
            let stream = self
                .current_deezer()
                .resolve_stream_with_quality(&track.id, quality)
                .await?;
            return Ok(stream.into());
        }
        if parse_server_item_id(&track.id).is_some() {
            let (profile, _item_ref) = self.find_server_for_item(&track.id).await?;
            sonata_core::providers::servers::validate_server_transport(&profile).await?;
            let core_track: Track = track.into();
            let stream = self.server_client().resolve_stream(&profile, &core_track)?;
            let badge = stream
                .audio_badge
                .clone()
                .filter(|b| !b.trim().is_empty())
                .or_else(|| stream.codec.clone().map(|c| c.to_ascii_uppercase()))
                .unwrap_or_default();
            return Ok(AndroidResolvedStream {
                url: stream.url,
                badge,
                headers: stream
                    .headers
                    .into_iter()
                    .map(|(name, value)| AndroidHeader { name, value })
                    .collect(),
            });
        }
        let core_track: Track = track.into();
        if !core_track.is_extension() && !core_track.is_jiosaavn() {
            self.require_provider_enabled(CatalogProvider::YouTubeMusic)?;
        }
        let resolver = self.current_resolver();
        let stream = resolver.resolve_fast_typed(&core_track).await?;
        Ok(stream.into())
    }

    /// Invalidates stale cached streams and re-resolves a fresh recovery stream after mid-track error.
    pub async fn resolve_recovery(
        &self,
        track: AndroidTrack,
    ) -> Result<AndroidResolvedStream, SonataAndroidError> {
        if is_tidal_id(&track.id)
            || is_qobuz_id(&track.id)
            || is_deezer_id(&track.id)
            || parse_server_item_id(&track.id).is_some()
        {
            return self.resolve_stream(track).await;
        }
        let core_track: Track = track.into();
        if !core_track.is_extension() && !core_track.is_jiosaavn() {
            self.require_provider_enabled(CatalogProvider::YouTubeMusic)?;
        }
        let resolver = self.current_resolver();
        let stream = resolver.resolve_recovery_typed(&core_track).await?;
        Ok(stream.into())
    }

    /// Resolves lossless FLAC from native Tidal/Qobuz/Deezer or enabled extensions first; when `allow_opus` is true
    /// (initial downloads) and no lossless stream is available, falls back to YouTube Music (Opus preferred)
    /// ONLY when YouTube Music is the active signed-in provider.
    pub async fn resolve_lossless_download(
        &self,
        track: AndroidTrack,
        allow_opus: bool,
    ) -> Result<Option<AndroidResolvedStream>, SonataAndroidError> {
        if is_tidal_id(&track.id) {
            self.require_provider_enabled(CatalogProvider::Tidal)?;
            let stream = self
                .current_tidal()
                .resolve_stream_with_quality(&track.id, StreamQualityTier::Lossless)
                .await?;
            return Ok(Some(stream.into()));
        }
        if is_qobuz_id(&track.id) {
            self.require_provider_enabled(CatalogProvider::Qobuz)?;
            let stream = self
                .current_qobuz()
                .resolve_stream_with_quality(&track.id, StreamQualityTier::Lossless)
                .await?;
            return Ok(Some(stream.into()));
        }
        if is_deezer_id(&track.id) {
            self.require_provider_enabled(CatalogProvider::Deezer)?;
            let stream = self
                .current_deezer()
                .resolve_stream_with_quality(&track.id, StreamQualityTier::Lossless)
                .await?;
            return Ok(Some(stream.into()));
        }
        let track: Track = track.into();
        match self
            .extensions
            .resolve_lossless_stream_for_track(&track)
            .await
        {
            Ok(Some(stream)) => return Ok(Some(stream.into())),
            Ok(None) => {}
            Err(err) => {
                if sonata_core::extensions::is_verification_required_error(&err.to_string())
                    || self.extensions.pending_verification(None).is_some()
                {
                    return Err(CoreError::classify_anyhow(&err).into());
                }
                if !allow_opus {
                    return Err(CoreError::classify_anyhow(&err).into());
                }
            }
        }
        if !allow_opus || !self.is_provider_enabled(CatalogProvider::YouTubeMusic) {
            return Ok(None);
        }
        Ok(self
            .current_resolver()
            .resolve_youtube_opus(&track)
            .await
            .map(Into::into))
    }

    /// Attempts a background Hi-Fi stream upgrade and local cache download for an active track.
    pub async fn resolve_hifi_upgrade(
        &self,
        track: AndroidTrack,
        current: AndroidResolvedStream,
    ) -> Option<AndroidResolvedStream> {
        if is_tidal_id(&track.id)
            || is_qobuz_id(&track.id)
            || is_deezer_id(&track.id)
            || parse_server_item_id(&track.id).is_some()
        {
            return None;
        }
        let resolver = self.current_resolver();
        let core_track: Track = track.into();
        if core_track.is_extension() {
            return self
                .extensions
                .resolve_lossless_stream_for_track(&core_track)
                .await
                .ok()
                .flatten()
                .filter(|stream| stream.url != current.url)
                .map(AndroidResolvedStream::from);
        }
        if !core_track.is_jiosaavn() && !self.is_provider_enabled(CatalogProvider::YouTubeMusic) {
            return None;
        }
        let core_stream = ResolvedStream {
            url: current.url,
            badge: current.badge,
            headers: current
                .headers
                .into_iter()
                .map(|h| (h.name, h.value))
                .collect(),
        };
        if matches!(
            self.current_audio_quality(),
            StreamQualityTier::Medium | StreamQualityTier::Low
        ) {
            return None;
        }
        let allow_hifi = matches!(
            self.current_audio_quality(),
            StreamQualityTier::Lossless | StreamQualityTier::High
        );
        resolver
            .resolve_hifi_upgrade(&core_track, &core_stream, allow_hifi)
            .await
            .map(AndroidResolvedStream::from)
    }

    /// Checks whether an official or counterpart Music Video exists strictly for YTM-native tracks when YTM is active & signed in.
    pub async fn resolve_music_video_candidate(
        &self,
        track: AndroidTrack,
    ) -> Option<AndroidMusicVideoCandidate> {
        if !self.is_provider_enabled(CatalogProvider::YouTubeMusic) {
            return None;
        }
        let core_track: Track = track.into();
        if !core_track.is_ytm_native() {
            return None;
        }
        let ytm = self.current_ytm();
        ytm.resolve_music_video_candidate(&core_track)
            .await
            .map(AndroidMusicVideoCandidate::from)
    }

    /// Resolves adaptive/fallback video quality streams and companion audio for `video_id` strictly when YTM is enabled.
    pub async fn resolve_music_video_streams(
        &self,
        video_id: String,
    ) -> Result<AndroidResolvedMusicVideo, SonataAndroidError> {
        self.require_provider_enabled(CatalogProvider::YouTubeMusic)?;
        let resolver = self.current_resolver();
        let resolved = resolver
            .resolve_music_video_streams(&video_id)
            .await
            .map_err(|err| CoreError::classify_anyhow(&err))?;
        Ok(resolved.into())
    }

    /// Fetches lyrics hosted directly on a self-hosted server (WebDAV sidecar/FLAC or Jellyfin Lyrics) without online lookup.
    pub async fn fetch_server_lyrics(&self, track: AndroidTrack) -> Vec<AndroidLyricLine> {
        self.fetch_server_lyrics_internal(&track.id).await
    }

    /// Fetches synced or plain lyrics lines for the active track (preferring self-hosted server lyrics first).
    pub async fn fetch_lyrics(&self, track: AndroidTrack) -> Vec<AndroidLyricLine> {
        let server_lyrics = self.fetch_server_lyrics_internal(&track.id).await;
        if !server_lyrics.is_empty() {
            return server_lyrics;
        }
        let http = self.http.clone();
        let ytm = self.current_ytm();
        let cache = self.cache_db.clone();
        let paths = self.paths.clone();
        let core_track: Track = track.into();
        let allow_ytm_native = self.is_provider_enabled(CatalogProvider::YouTubeMusic);
        let state = lrclib::fetch_lyrics_with_options(
            &http,
            &ytm,
            &core_track,
            cache.as_ref(),
            &paths,
            DEFAULT_CACHE_LIMIT_BYTES,
            Some(&self.extensions),
            allow_ytm_native,
        )
        .await;
        lyrics_state_to_android(state)
    }

    /// Queries ALL lyrics providers concurrently (including self-hosted server and extensions)
    /// and returns every usable provider result sorted best-first (`WordSynced` -> `LineSynced` -> `Plain`).
    pub async fn fetch_all_lyrics(&self, track: AndroidTrack) -> Vec<AndroidLyricsProviderResult> {
        let track_id = track.id.clone();
        let http = self.http.clone();
        let ytm = self.current_ytm();
        let cache = self.cache_db.clone();
        let paths = self.paths.clone();
        let core_track: Track = track.into();
        let allow_ytm_native = self.is_provider_enabled(CatalogProvider::YouTubeMusic);

        let (server_lines, provider_results) = tokio::join!(
            self.fetch_server_lyrics_internal(&track_id),
            lrclib::fetch_all_lyrics_providers_with_options(
                &http,
                &ytm,
                &core_track,
                cache.as_ref(),
                &paths,
                DEFAULT_CACHE_LIMIT_BYTES,
                Some(&self.extensions),
                allow_ytm_native,
            ),
        );

        let mut out: Vec<AndroidLyricsProviderResult> = provider_results
            .into_iter()
            .map(AndroidLyricsProviderResult::from)
            .collect();

        if !server_lines.is_empty() {
            let is_synced = server_lines.iter().any(|l| l.time_secs >= 0.0);
            let is_word_synced = server_lines.iter().any(|l| !l.words.is_empty());
            let sync_kind = if is_word_synced {
                AndroidLyricsSyncKind::WordSynced
            } else if is_synced {
                AndroidLyricsSyncKind::LineSynced
            } else {
                AndroidLyricsSyncKind::Plain
            };
            let plain_lyrics = server_lines.iter().map(|l| l.text.clone()).collect();
            let server_result = AndroidLyricsProviderResult {
                provider_id: "server".to_string(),
                provider_name: "Server Lyrics".to_string(),
                sync_kind,
                is_synced,
                is_word_synced,
                lines: server_lines,
                plain_lyrics,
            };
            if is_synced {
                out.insert(0, server_result);
            } else {
                let first_plain_idx = out.iter().position(|r| !r.is_synced).unwrap_or(out.len());
                out.insert(first_plain_idx, server_result);
            }
        }

        out
    }
}
