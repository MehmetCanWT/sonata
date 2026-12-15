//! Multi-provider catalog adapter seam and real provider implementations.
//!
//! Abstracts `YtMusicClient`, `TidalClient`, `QobuzClient`, and `DeezerClient` behind
//! [`CatalogProviderAdapter`] so [`super::CatalogSession`] centralizes strict provider
//! isolation and target routing without duplicating 4-way dispatch across every method.

use super::{AccountProfile, ArtistPage, ExploreFeed, HomeCard, HomeShelf, MoodChip};
use crate::error::CoreError;
use crate::providers::deezer::DeezerClient;
use crate::providers::hifi::ResolvedStream;
use crate::providers::qobuz::QobuzClient;
use crate::providers::tidal::TidalClient;
use crate::providers::ytmusic::{AlbumDetail, YtMusicClient};
use crate::providers::{CatalogProvider, Playlist, StreamQualityTier, Track};
use anyhow::Result;
use std::future::Future;
use std::pin::Pin;

/// Boxed `Send` future returned by object-safe [`CatalogProviderAdapter`] methods.
pub type BoxFuture<'a, T> = Pin<Box<dyn Future<Output = T> + Send + 'a>>;

/// Unified async catalog operations implemented by each native streaming provider and test fakes.
pub trait CatalogProviderAdapter: Send + Sync {
    fn provider(&self) -> CatalogProvider;
    fn is_signed_in(&self) -> bool;
    fn cached_profile(&self) -> Option<AccountProfile>;
    fn set_language<'a>(&'a self, lang: &'a str) -> BoxFuture<'a, ()>;
    fn clear_session<'a>(&'a self) -> BoxFuture<'a, ()>;

    fn fetch_account_profile(&self) -> BoxFuture<'_, Result<AccountProfile>>;
    fn fetch_library_playlists(&self) -> BoxFuture<'_, Result<Vec<Playlist>>>;
    fn fetch_saved_albums(&self) -> BoxFuture<'_, Result<Vec<HomeCard>>>;
    fn fetch_followed_artists(&self) -> BoxFuture<'_, Result<Vec<HomeCard>>>;
    fn fetch_home_with_chips<'a>(
        &'a self,
        mood_params: Option<&'a str>,
    ) -> BoxFuture<'a, Result<(Vec<MoodChip>, Vec<HomeShelf>)>>;
    fn fetch_home_mood_chips(&self) -> BoxFuture<'_, Result<Vec<MoodChip>>>;
    fn fetch_home_feed(&self) -> BoxFuture<'_, Result<Vec<HomeShelf>>>;
    fn fetch_explore_feed(&self) -> BoxFuture<'_, Result<ExploreFeed>>;
    fn fetch_mood_category<'a>(
        &'a self,
        browse_id: &'a str,
        params: &'a str,
    ) -> BoxFuture<'a, Result<Vec<HomeShelf>>>;
    fn fetch_radio_mixes(&self) -> BoxFuture<'_, Result<Vec<HomeShelf>>>;
    fn fetch_listening_history(&self) -> BoxFuture<'_, Result<Vec<Track>>>;
    fn search_songs<'a>(&'a self, query: &'a str) -> BoxFuture<'a, Result<Vec<Track>>>;
    fn search_catalog<'a>(&'a self, query: &'a str) -> BoxFuture<'a, Result<HomeShelf>>;
    fn fetch_collection_tracks<'a>(
        &'a self,
        browse_id: &'a str,
    ) -> BoxFuture<'a, Result<Vec<Track>>>;
    fn fetch_album_detail<'a>(
        &'a self,
        browse_id: &'a str,
    ) -> BoxFuture<'a, Result<Option<AlbumDetail>>>;
    fn fetch_artist_page<'a>(&'a self, browse_id: &'a str) -> BoxFuture<'a, Result<ArtistPage>>;
    fn resolve_artist_browse_id<'a>(
        &'a self,
        name: &'a str,
    ) -> BoxFuture<'a, Result<Option<String>>>;
    fn fetch_artist_by_name<'a>(&'a self, name: &'a str) -> BoxFuture<'a, Result<ArtistPage>>;
    fn resolve_album_browse_id<'a>(
        &'a self,
        album_name: &'a str,
        artist_name: &'a str,
    ) -> BoxFuture<'a, Result<Option<String>>>;
    fn fetch_radio_queue<'a>(&'a self, track_id: &'a str) -> BoxFuture<'a, Result<Vec<Track>>>;
    fn fetch_endless_radio_queue<'a>(
        &'a self,
        seed_ids: &'a [String],
        playlist_id: Option<&'a str>,
        exclude_ids: &'a [String],
        preferred_artists: &'a [String],
    ) -> BoxFuture<'a, Result<Vec<Track>>>;

    fn set_like_status<'a>(&'a self, track_id: &'a str, liked: bool) -> BoxFuture<'a, Result<()>>;
    fn set_dislike_status<'a>(
        &'a self,
        track_id: &'a str,
        disliked: bool,
    ) -> BoxFuture<'a, Result<()>>;
    fn set_artist_subscription<'a>(
        &'a self,
        channel_id: &'a str,
        subscribed: bool,
    ) -> BoxFuture<'a, Result<()>>;
    fn set_album_saved<'a>(&'a self, album_id: &'a str, saved: bool) -> BoxFuture<'a, Result<()>>;
    fn set_playlist_saved<'a>(
        &'a self,
        playlist_id: &'a str,
        saved: bool,
    ) -> BoxFuture<'a, Result<()>>;
    fn create_playlist<'a>(
        &'a self,
        title: &'a str,
        description: &'a str,
        track_ids: &'a [String],
    ) -> BoxFuture<'a, Result<String>>;
    fn add_tracks_to_playlist<'a>(
        &'a self,
        playlist_id: &'a str,
        track_ids: &'a [String],
    ) -> BoxFuture<'a, Result<()>>;
    fn remove_track_from_playlist<'a>(
        &'a self,
        playlist_id: &'a str,
        track_id: &'a str,
        set_video_id: Option<&'a str>,
    ) -> BoxFuture<'a, Result<()>>;
    fn edit_playlist_metadata<'a>(
        &'a self,
        playlist_id: &'a str,
        title: Option<&'a str>,
        description: Option<&'a str>,
        privacy: Option<&'a str>,
    ) -> BoxFuture<'a, Result<()>>;
    fn delete_playlist<'a>(&'a self, playlist_id: &'a str) -> BoxFuture<'a, Result<()>>;
    fn report_playback<'a>(
        &'a self,
        track_id: &'a str,
        playlist_id: Option<&'a str>,
        duration_secs: Option<u64>,
    ) -> BoxFuture<'a, Result<()>>;
    fn report_watchtime<'a>(
        &'a self,
        track_id: &'a str,
        listened_secs: u64,
        duration_secs: Option<u64>,
    ) -> BoxFuture<'a, Result<()>>;
    fn resolve_native_stream<'a>(
        &'a self,
        track_id: &'a str,
        quality: StreamQualityTier,
    ) -> BoxFuture<'a, Result<Option<ResolvedStream>>>;
}

impl CatalogProviderAdapter for YtMusicClient {
    fn provider(&self) -> CatalogProvider {
        CatalogProvider::YouTubeMusic
    }

    fn is_signed_in(&self) -> bool {
        self.is_authenticated()
    }

    fn cached_profile(&self) -> Option<AccountProfile> {
        None
    }

    fn set_language<'a>(&'a self, lang: &'a str) -> BoxFuture<'a, ()> {
        Box::pin(async move { YtMusicClient::set_language(self, lang).await })
    }

    fn clear_session<'a>(&'a self) -> BoxFuture<'a, ()> {
        Box::pin(async {})
    }

    fn fetch_account_profile(&self) -> BoxFuture<'_, Result<AccountProfile>> {
        Box::pin(async move { YtMusicClient::fetch_account_profile(self).await })
    }

    fn fetch_library_playlists(&self) -> BoxFuture<'_, Result<Vec<Playlist>>> {
        Box::pin(async move { YtMusicClient::fetch_library_playlists(self).await })
    }

    fn fetch_saved_albums(&self) -> BoxFuture<'_, Result<Vec<HomeCard>>> {
        Box::pin(async move {
            let (albums, _) = self.fetch_library_albums_and_artists().await;
            Ok(albums)
        })
    }

    fn fetch_followed_artists(&self) -> BoxFuture<'_, Result<Vec<HomeCard>>> {
        Box::pin(async move { YtMusicClient::fetch_followed_artists(self).await })
    }

    fn fetch_home_with_chips<'a>(
        &'a self,
        mood_params: Option<&'a str>,
    ) -> BoxFuture<'a, Result<(Vec<MoodChip>, Vec<HomeShelf>)>> {
        Box::pin(async move { YtMusicClient::fetch_home_with_chips(self, mood_params).await })
    }

    fn fetch_home_mood_chips(&self) -> BoxFuture<'_, Result<Vec<MoodChip>>> {
        Box::pin(async move {
            let (chips, _) = YtMusicClient::fetch_home_with_chips(self, None).await?;
            Ok(chips)
        })
    }

    fn fetch_home_feed(&self) -> BoxFuture<'_, Result<Vec<HomeShelf>>> {
        Box::pin(async move { YtMusicClient::fetch_home_feed(self).await })
    }

    fn fetch_explore_feed(&self) -> BoxFuture<'_, Result<ExploreFeed>> {
        Box::pin(async move {
            let (shelves, moods) = self.fetch_explore().await?;
            Ok(ExploreFeed { shelves, moods })
        })
    }

    fn fetch_mood_category<'a>(
        &'a self,
        browse_id: &'a str,
        params: &'a str,
    ) -> BoxFuture<'a, Result<Vec<HomeShelf>>> {
        Box::pin(async move { YtMusicClient::fetch_mood_category(self, browse_id, params).await })
    }

    fn fetch_radio_mixes(&self) -> BoxFuture<'_, Result<Vec<HomeShelf>>> {
        Box::pin(async move { YtMusicClient::fetch_radio_mixes(self).await })
    }

    fn fetch_listening_history(&self) -> BoxFuture<'_, Result<Vec<Track>>> {
        Box::pin(async move { YtMusicClient::fetch_listening_history(self).await })
    }

    fn search_songs<'a>(&'a self, query: &'a str) -> BoxFuture<'a, Result<Vec<Track>>> {
        Box::pin(async move { YtMusicClient::search_songs(self, query).await })
    }
    fn search_catalog<'a>(&'a self, query: &'a str) -> BoxFuture<'a, Result<HomeShelf>> {
        Box::pin(async move { YtMusicClient::search_catalog(self, query).await })
    }

    fn fetch_collection_tracks<'a>(
        &'a self,
        browse_id: &'a str,
    ) -> BoxFuture<'a, Result<Vec<Track>>> {
        Box::pin(async move {
            let mut tracks = Vec::new();
            self.fetch_playlist_tracks_progressive(browse_id, |batch, _| {
                tracks.extend(batch);
            })
            .await?;
            Ok(tracks)
        })
    }

    fn fetch_album_detail<'a>(
        &'a self,
        browse_id: &'a str,
    ) -> BoxFuture<'a, Result<Option<AlbumDetail>>> {
        Box::pin(async move {
            YtMusicClient::fetch_album_detail(self, browse_id)
                .await
                .map(Some)
        })
    }

    fn fetch_artist_page<'a>(&'a self, browse_id: &'a str) -> BoxFuture<'a, Result<ArtistPage>> {
        Box::pin(async move { YtMusicClient::fetch_artist_page(self, browse_id).await })
    }

    fn resolve_artist_browse_id<'a>(
        &'a self,
        name: &'a str,
    ) -> BoxFuture<'a, Result<Option<String>>> {
        Box::pin(async move { YtMusicClient::resolve_artist_browse_id(self, name).await })
    }

    fn fetch_artist_by_name<'a>(&'a self, name: &'a str) -> BoxFuture<'a, Result<ArtistPage>> {
        Box::pin(async move { YtMusicClient::fetch_artist_by_name(self, name).await })
    }

    fn resolve_album_browse_id<'a>(
        &'a self,
        album_name: &'a str,
        artist_name: &'a str,
    ) -> BoxFuture<'a, Result<Option<String>>> {
        Box::pin(async move {
            YtMusicClient::resolve_album_browse_id(self, album_name, artist_name).await
        })
    }

    fn fetch_radio_queue<'a>(&'a self, track_id: &'a str) -> BoxFuture<'a, Result<Vec<Track>>> {
        Box::pin(async move { YtMusicClient::fetch_radio_queue(self, track_id).await })
    }

    fn fetch_endless_radio_queue<'a>(
        &'a self,
        seed_ids: &'a [String],
        playlist_id: Option<&'a str>,
        exclude_ids: &'a [String],
        preferred_artists: &'a [String],
    ) -> BoxFuture<'a, Result<Vec<Track>>> {
        Box::pin(async move {
            YtMusicClient::fetch_endless_radio_queue(
                self,
                seed_ids,
                playlist_id,
                exclude_ids,
                preferred_artists,
            )
            .await
        })
    }

    fn set_like_status<'a>(&'a self, track_id: &'a str, liked: bool) -> BoxFuture<'a, Result<()>> {
        Box::pin(async move { YtMusicClient::set_like_status(self, track_id, liked).await })
    }

    fn set_dislike_status<'a>(
        &'a self,
        track_id: &'a str,
        disliked: bool,
    ) -> BoxFuture<'a, Result<()>> {
        Box::pin(async move { YtMusicClient::set_dislike_flag(self, track_id, disliked).await })
    }

    fn set_artist_subscription<'a>(
        &'a self,
        channel_id: &'a str,
        subscribed: bool,
    ) -> BoxFuture<'a, Result<()>> {
        Box::pin(async move {
            YtMusicClient::set_artist_subscription(self, channel_id, subscribed).await
        })
    }

    fn set_album_saved<'a>(&'a self, album_id: &'a str, saved: bool) -> BoxFuture<'a, Result<()>> {
        Box::pin(async move { YtMusicClient::set_playlist_saved(self, album_id, saved).await })
    }

    fn set_playlist_saved<'a>(
        &'a self,
        playlist_id: &'a str,
        saved: bool,
    ) -> BoxFuture<'a, Result<()>> {
        Box::pin(async move { YtMusicClient::set_playlist_saved(self, playlist_id, saved).await })
    }

    fn create_playlist<'a>(
        &'a self,
        title: &'a str,
        description: &'a str,
        track_ids: &'a [String],
    ) -> BoxFuture<'a, Result<String>> {
        Box::pin(async move {
            YtMusicClient::create_playlist_with_tracks(self, title, description, track_ids).await
        })
    }

    fn add_tracks_to_playlist<'a>(
        &'a self,
        playlist_id: &'a str,
        track_ids: &'a [String],
    ) -> BoxFuture<'a, Result<()>> {
        Box::pin(async move {
            YtMusicClient::add_tracks_to_playlist(self, playlist_id, track_ids).await
        })
    }

    fn remove_track_from_playlist<'a>(
        &'a self,
        playlist_id: &'a str,
        track_id: &'a str,
        set_video_id: Option<&'a str>,
    ) -> BoxFuture<'a, Result<()>> {
        Box::pin(async move {
            let raw_playlist_id = playlist_id
                .trim()
                .strip_prefix("VL")
                .unwrap_or(playlist_id.trim());
            if raw_playlist_id == "LM" {
                return self.remove_from_playlist(playlist_id, track_id, "").await;
            }
            let resolved_set_id = match set_video_id.map(str::trim).filter(|s| !s.is_empty()) {
                Some(id) => id.to_string(),
                None => {
                    let mut found: Option<String> = None;
                    let target_id = track_id.trim();
                    self.fetch_playlist_tracks_progressive(playlist_id, |batch, _| {
                        if found.is_none() {
                            if let Some(track) = batch.into_iter().find(|t| t.id == target_id) {
                                found = track.set_video_id;
                            }
                        }
                    })
                    .await?;
                    found.ok_or_else(|| {
                        CoreError::not_found(
                            "Track entry could not be resolved in this YouTube Music playlist",
                        )
                    })?
                }
            };
            self.remove_from_playlist(playlist_id, track_id, &resolved_set_id)
                .await
        })
    }

    fn edit_playlist_metadata<'a>(
        &'a self,
        playlist_id: &'a str,
        title: Option<&'a str>,
        description: Option<&'a str>,
        privacy: Option<&'a str>,
    ) -> BoxFuture<'a, Result<()>> {
        Box::pin(async move {
            YtMusicClient::edit_playlist_metadata(self, playlist_id, title, description, privacy)
                .await
        })
    }

    fn delete_playlist<'a>(&'a self, playlist_id: &'a str) -> BoxFuture<'a, Result<()>> {
        Box::pin(async move { YtMusicClient::delete_playlist(self, playlist_id).await })
    }

    fn report_playback<'a>(
        &'a self,
        track_id: &'a str,
        _playlist_id: Option<&'a str>,
        duration_secs: Option<u64>,
    ) -> BoxFuture<'a, Result<()>> {
        Box::pin(async move {
            YtMusicClient::report_playback(self, track_id, None, duration_secs).await
        })
    }

    fn report_watchtime<'a>(
        &'a self,
        track_id: &'a str,
        listened_secs: u64,
        duration_secs: Option<u64>,
    ) -> BoxFuture<'a, Result<()>> {
        Box::pin(async move {
            YtMusicClient::report_watchtime(self, track_id, listened_secs, duration_secs).await
        })
    }

    fn resolve_native_stream<'a>(
        &'a self,
        _track_id: &'a str,
        _quality: StreamQualityTier,
    ) -> BoxFuture<'a, Result<Option<ResolvedStream>>> {
        Box::pin(async { Ok(None) })
    }
}

macro_rules! impl_native_hifi_adapter {
    (
        $client:ty,
        $provider:expr,
        history => $history_body:expr,
        report_playback => $playback_body:expr
    ) => {
        impl CatalogProviderAdapter for $client {
            fn provider(&self) -> CatalogProvider {
                $provider
            }

            fn is_signed_in(&self) -> bool {
                self.is_authenticated_sync()
            }

            fn cached_profile(&self) -> Option<AccountProfile> {
                self.cached_profile_sync()
            }

            fn set_language<'a>(&'a self, lang: &'a str) -> BoxFuture<'a, ()> {
                Box::pin(async move { <$client>::set_language(self, lang).await })
            }

            fn clear_session<'a>(&'a self) -> BoxFuture<'a, ()> {
                Box::pin(async move { <$client>::clear_session(self).await })
            }

            fn fetch_account_profile(&self) -> BoxFuture<'_, Result<AccountProfile>> {
                Box::pin(async move { <$client>::fetch_account_profile(self).await })
            }

            fn fetch_library_playlists(&self) -> BoxFuture<'_, Result<Vec<Playlist>>> {
                Box::pin(async move { <$client>::fetch_library_playlists(self).await })
            }

            fn fetch_saved_albums(&self) -> BoxFuture<'_, Result<Vec<HomeCard>>> {
                Box::pin(async move { <$client>::fetch_saved_albums(self).await })
            }

            fn fetch_followed_artists(&self) -> BoxFuture<'_, Result<Vec<HomeCard>>> {
                Box::pin(async move { <$client>::fetch_followed_artists(self).await })
            }

            fn fetch_home_with_chips<'a>(
                &'a self,
                mood_params: Option<&'a str>,
            ) -> BoxFuture<'a, Result<(Vec<MoodChip>, Vec<HomeShelf>)>> {
                Box::pin(async move {
                    let chips = self.fetch_home_mood_chips().await.unwrap_or_default();
                    let shelves = match mood_params {
                        Some(p) => self.fetch_mood_category(p, p).await?,
                        None => self.fetch_home_feed().await?,
                    };
                    Ok((chips, shelves))
                })
            }

            fn fetch_home_mood_chips(&self) -> BoxFuture<'_, Result<Vec<MoodChip>>> {
                Box::pin(async move { <$client>::fetch_home_mood_chips(self).await })
            }

            fn fetch_home_feed(&self) -> BoxFuture<'_, Result<Vec<HomeShelf>>> {
                Box::pin(async move { <$client>::fetch_home_feed(self).await })
            }

            fn fetch_explore_feed(&self) -> BoxFuture<'_, Result<ExploreFeed>> {
                Box::pin(async move { <$client>::fetch_explore_feed(self).await })
            }

            fn fetch_mood_category<'a>(
                &'a self,
                browse_id: &'a str,
                params: &'a str,
            ) -> BoxFuture<'a, Result<Vec<HomeShelf>>> {
                Box::pin(
                    async move { <$client>::fetch_mood_category(self, browse_id, params).await },
                )
            }

            fn fetch_radio_mixes(&self) -> BoxFuture<'_, Result<Vec<HomeShelf>>> {
                Box::pin(async move { <$client>::fetch_radio_mixes(self).await })
            }

            fn fetch_listening_history(&self) -> BoxFuture<'_, Result<Vec<Track>>> {
                let f: fn(&$client) -> BoxFuture<'_, Result<Vec<Track>>> = $history_body;
                f(self)
            }

            fn search_songs<'a>(&'a self, query: &'a str) -> BoxFuture<'a, Result<Vec<Track>>> {
                Box::pin(async move { <$client>::search_songs(self, query).await })
            }
            fn search_catalog<'a>(&'a self, query: &'a str) -> BoxFuture<'a, Result<HomeShelf>> {
                Box::pin(async move { <$client>::search_catalog(self, query).await })
            }

            fn fetch_collection_tracks<'a>(
                &'a self,
                browse_id: &'a str,
            ) -> BoxFuture<'a, Result<Vec<Track>>> {
                Box::pin(async move { <$client>::fetch_collection_tracks(self, browse_id).await })
            }

            fn fetch_album_detail<'a>(
                &'a self,
                _browse_id: &'a str,
            ) -> BoxFuture<'a, Result<Option<AlbumDetail>>> {
                Box::pin(async { Ok(None) })
            }

            fn fetch_artist_page<'a>(
                &'a self,
                browse_id: &'a str,
            ) -> BoxFuture<'a, Result<ArtistPage>> {
                Box::pin(async move { <$client>::fetch_artist_page(self, browse_id).await })
            }

            fn resolve_artist_browse_id<'a>(
                &'a self,
                name: &'a str,
            ) -> BoxFuture<'a, Result<Option<String>>> {
                Box::pin(async move { <$client>::resolve_artist_browse_id(self, name).await })
            }

            fn fetch_artist_by_name<'a>(
                &'a self,
                name: &'a str,
            ) -> BoxFuture<'a, Result<ArtistPage>> {
                Box::pin(async move { <$client>::fetch_artist_by_name(self, name).await })
            }

            fn resolve_album_browse_id<'a>(
                &'a self,
                album_name: &'a str,
                artist_name: &'a str,
            ) -> BoxFuture<'a, Result<Option<String>>> {
                Box::pin(async move {
                    <$client>::resolve_album_browse_id(self, album_name, artist_name).await
                })
            }

            fn fetch_radio_queue<'a>(
                &'a self,
                track_id: &'a str,
            ) -> BoxFuture<'a, Result<Vec<Track>>> {
                Box::pin(async move { <$client>::fetch_radio_queue(self, track_id).await })
            }

            fn fetch_endless_radio_queue<'a>(
                &'a self,
                seed_ids: &'a [String],
                playlist_id: Option<&'a str>,
                exclude_ids: &'a [String],
                preferred_artists: &'a [String],
            ) -> BoxFuture<'a, Result<Vec<Track>>> {
                Box::pin(async move {
                    <$client>::fetch_endless_radio_queue(
                        self,
                        seed_ids,
                        playlist_id,
                        exclude_ids,
                        preferred_artists,
                    )
                    .await
                })
            }

            fn set_like_status<'a>(
                &'a self,
                track_id: &'a str,
                liked: bool,
            ) -> BoxFuture<'a, Result<()>> {
                Box::pin(async move { <$client>::set_like_status(self, track_id, liked).await })
            }

            fn set_dislike_status<'a>(
                &'a self,
                _track_id: &'a str,
                _disliked: bool,
            ) -> BoxFuture<'a, Result<()>> {
                Box::pin(async { Ok(()) })
            }

            fn set_artist_subscription<'a>(
                &'a self,
                channel_id: &'a str,
                subscribed: bool,
            ) -> BoxFuture<'a, Result<()>> {
                Box::pin(async move {
                    <$client>::set_artist_subscription(self, channel_id, subscribed).await
                })
            }

            fn set_album_saved<'a>(
                &'a self,
                album_id: &'a str,
                saved: bool,
            ) -> BoxFuture<'a, Result<()>> {
                Box::pin(async move { <$client>::set_album_saved(self, album_id, saved).await })
            }

            fn set_playlist_saved<'a>(
                &'a self,
                playlist_id: &'a str,
                saved: bool,
            ) -> BoxFuture<'a, Result<()>> {
                Box::pin(
                    async move { <$client>::set_playlist_saved(self, playlist_id, saved).await },
                )
            }

            fn create_playlist<'a>(
                &'a self,
                title: &'a str,
                description: &'a str,
                track_ids: &'a [String],
            ) -> BoxFuture<'a, Result<String>> {
                Box::pin(async move {
                    <$client>::create_playlist(self, title, description, track_ids).await
                })
            }

            fn add_tracks_to_playlist<'a>(
                &'a self,
                playlist_id: &'a str,
                track_ids: &'a [String],
            ) -> BoxFuture<'a, Result<()>> {
                Box::pin(async move {
                    <$client>::add_tracks_to_playlist(self, playlist_id, track_ids).await
                })
            }

            fn remove_track_from_playlist<'a>(
                &'a self,
                playlist_id: &'a str,
                track_id: &'a str,
                _set_video_id: Option<&'a str>,
            ) -> BoxFuture<'a, Result<()>> {
                Box::pin(async move {
                    <$client>::remove_track_from_playlist(self, playlist_id, track_id).await
                })
            }

            fn edit_playlist_metadata<'a>(
                &'a self,
                playlist_id: &'a str,
                title: Option<&'a str>,
                description: Option<&'a str>,
                _privacy: Option<&'a str>,
            ) -> BoxFuture<'a, Result<()>> {
                Box::pin(async move {
                    <$client>::edit_playlist_metadata(self, playlist_id, title, description).await
                })
            }

            fn delete_playlist<'a>(&'a self, playlist_id: &'a str) -> BoxFuture<'a, Result<()>> {
                Box::pin(async move { <$client>::delete_playlist(self, playlist_id).await })
            }

            fn report_playback<'a>(
                &'a self,
                track_id: &'a str,
                playlist_id: Option<&'a str>,
                duration_secs: Option<u64>,
            ) -> BoxFuture<'a, Result<()>> {
                let f: for<'b> fn(
                    &'b $client,
                    &'b str,
                    Option<&'b str>,
                    Option<u64>,
                ) -> BoxFuture<'b, Result<()>> = $playback_body;
                f(self, track_id, playlist_id, duration_secs)
            }

            fn report_watchtime<'a>(
                &'a self,
                _track_id: &'a str,
                _listened_secs: u64,
                _duration_secs: Option<u64>,
            ) -> BoxFuture<'a, Result<()>> {
                Box::pin(async { Ok(()) })
            }

            fn resolve_native_stream<'a>(
                &'a self,
                track_id: &'a str,
                quality: StreamQualityTier,
            ) -> BoxFuture<'a, Result<Option<ResolvedStream>>> {
                Box::pin(async move {
                    <$client>::resolve_stream_with_quality(self, track_id, quality)
                        .await
                        .map(Some)
                })
            }
        }
    };
}

impl_native_hifi_adapter!(
    TidalClient,
    CatalogProvider::Tidal,
    history => |_| Box::pin(async { Ok(Vec::new()) }),
    report_playback => |_, _, _, _| Box::pin(async { Ok(()) })
);

impl_native_hifi_adapter!(
    QobuzClient,
    CatalogProvider::Qobuz,
    history => |_| Box::pin(async { Ok(Vec::new()) }),
    report_playback => |_, _, _, _| Box::pin(async { Ok(()) })
);

impl_native_hifi_adapter!(
    DeezerClient,
    CatalogProvider::Deezer,
    history => |client| Box::pin(async move { DeezerClient::fetch_listening_history(client).await }),
    report_playback => |client, track_id, playlist_id, duration_secs| {
        Box::pin(async move {
            DeezerClient::report_playback(client, track_id, playlist_id, duration_secs).await
        })
    }
);
