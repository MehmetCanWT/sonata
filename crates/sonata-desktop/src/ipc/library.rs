//! Library, browse, search, playlist, detail, liked, downloads, and local track DTO projections.
//!
//! 1. **Browse & Search DTOs**: Navigation targets, home/explore shelves, mood tiles, album/artist
//!    pages, and rich search projections.
//! 2. **Track Art Sanitization**: Strips unproxied external `http(s)` URLs from self-hosted tracks
//!    before crossing the webview IPC boundary.
//! 3. **Delta Slices**: Defines `UiPlaylistsSliceDto`, `UiHomeSliceDto`, `UiExploreSliceDto`,
//!    `UiRadioSliceDto`, `UiHistorySliceDto`, `UiSearchSliceDto`, `UiDetailSliceDto`,
//!    `UiLikedSliceDto`, `UiDownloadsSliceDto`, and `UiLocalSliceDto` plus `format_playlist_export`.

use crate::backend::{
    AlbumDetail, DesktopSnapshot, MoodCategoryTile, MoodChip, NavTarget, RichSearchResult,
};
use serde::{Deserialize, Serialize};
use sonata_core::playlists::PersonalPlaylist;
use sonata_core::providers::ytmusic::{ArtistPage, HomeCard, HomeCardKind, HomeShelf};
use sonata_core::providers::{Playlist, ProviderSource, Track};
use sonata_runtime::downloads::{DownloadedCollection, DownloadedTrack};

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(tag = "kind")]
pub(crate) enum NavTargetDto {
    Home,
    Explore,
    Radio,
    Library,
    History,
    Stats,
    Search,
    Queue,
    Playlist {
        id: String,
    },
    Album {
        id: String,
    },
    Artist {
        id: String,
    },
    MoodCategory {
        title: String,
        browse_id: String,
        params: String,
    },
    ShelfDetail {
        title: String,
    },
    Settings,
}

impl From<&NavTarget> for NavTargetDto {
    fn from(nav: &NavTarget) -> Self {
        match nav {
            NavTarget::Home => Self::Home,
            NavTarget::Explore => Self::Explore,
            NavTarget::Radio => Self::Radio,
            NavTarget::Library => Self::Library,
            NavTarget::History => Self::History,
            NavTarget::Stats => Self::Stats,
            NavTarget::Search => Self::Search,
            NavTarget::Queue => Self::Queue,
            NavTarget::Playlist(id) => Self::Playlist { id: id.clone() },
            NavTarget::Album(id) => Self::Album { id: id.clone() },
            NavTarget::Artist(id) => Self::Artist { id: id.clone() },
            NavTarget::MoodCategory {
                title,
                browse_id,
                params,
            } => Self::MoodCategory {
                title: title.clone(),
                browse_id: browse_id.clone(),
                params: params.clone(),
            },
            NavTarget::ShelfDetail { title } => Self::ShelfDetail {
                title: title.clone(),
            },
            NavTarget::Settings => Self::Settings,
        }
    }
}

impl From<NavTargetDto> for NavTarget {
    fn from(nav: NavTargetDto) -> Self {
        match nav {
            NavTargetDto::Home => Self::Home,
            NavTargetDto::Explore => Self::Explore,
            NavTargetDto::Radio => Self::Radio,
            NavTargetDto::Library => Self::Library,
            NavTargetDto::History => Self::History,
            NavTargetDto::Stats => Self::Stats,
            NavTargetDto::Search => Self::Search,
            NavTargetDto::Queue => Self::Queue,
            NavTargetDto::Playlist { id } => Self::Playlist(id),
            NavTargetDto::Album { id } => Self::Album(id),
            NavTargetDto::Artist { id } => Self::Artist(id),
            NavTargetDto::MoodCategory {
                title,
                browse_id,
                params,
            } => Self::MoodCategory {
                title,
                browse_id,
                params,
            },
            NavTargetDto::ShelfDetail { title } => Self::ShelfDetail { title },
            NavTargetDto::Settings => Self::Settings,
        }
    }
}

pub(crate) fn sanitize_ui_track(track: &Track) -> Track {
    let mut out = track.clone();
    if out.is_self_hosted() {
        if let Some(ref url) = out.thumbnail_url {
            let trimmed = url.trim();
            if trimmed.starts_with("http://") || trimmed.starts_with("https://") {
                out.thumbnail_url = None;
            }
        }
    }
    out
}

pub(crate) fn sanitize_ui_tracks(tracks: &[Track]) -> Vec<Track> {
    tracks.iter().map(sanitize_ui_track).collect()
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct UiHomeCardDto {
    pub id: String,
    pub title: String,
    pub subtitle: String,
    pub thumbnail_url: Option<String>,
    pub kind: String,
    pub is_playlist: bool,
    pub is_album: bool,
    pub is_artist: bool,
    pub source: ProviderSource,
    pub browse_params: Option<String>,
    pub track: Option<Track>,
}

impl From<&HomeCard> for UiHomeCardDto {
    fn from(c: &HomeCard) -> Self {
        let source = c
            .track
            .as_ref()
            .map(|t| t.source)
            .unwrap_or(ProviderSource::YouTubeMusic);
        let kind = match c.kind {
            HomeCardKind::Playlist => "Playlist",
            HomeCardKind::Album => "Album",
            HomeCardKind::Artist => "Artist",
            HomeCardKind::Song => "Song",
            HomeCardKind::Video => "Video",
            HomeCardKind::Mood => "Mood",
        };
        Self {
            id: c.id.clone(),
            title: c.title.clone(),
            subtitle: c.subtitle.clone(),
            thumbnail_url: c.thumbnail_url.clone(),
            kind: kind.to_string(),
            is_playlist: c.kind == HomeCardKind::Playlist,
            is_album: c.kind == HomeCardKind::Album,
            is_artist: c.kind == HomeCardKind::Artist,
            source,
            browse_params: None,
            track: c.track.as_ref().map(sanitize_ui_track),
        }
    }
}

impl From<UiHomeCardDto> for HomeCard {
    fn from(c: UiHomeCardDto) -> Self {
        let kind = match c.kind.as_str() {
            "Artist" => HomeCardKind::Artist,
            "Album" => HomeCardKind::Album,
            "Song" => HomeCardKind::Song,
            "Video" => HomeCardKind::Video,
            "Mood" => HomeCardKind::Mood,
            "Playlist" => HomeCardKind::Playlist,
            _ if c.is_artist => HomeCardKind::Artist,
            _ if c.is_album => HomeCardKind::Album,
            _ => HomeCardKind::Playlist,
        };
        Self {
            kind,
            id: c.id,
            title: c.title,
            subtitle: c.subtitle,
            thumbnail_url: c.thumbnail_url,
            track: c.track,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct UiHomeShelfDto {
    pub title: String,
    pub cards: Vec<UiHomeCardDto>,
    pub tracks: Vec<Track>,
}

impl From<&HomeShelf> for UiHomeShelfDto {
    fn from(s: &HomeShelf) -> Self {
        Self {
            title: s.title.clone(),
            cards: s.cards.iter().map(UiHomeCardDto::from).collect(),
            tracks: sanitize_ui_tracks(&s.tracks),
        }
    }
}

impl From<UiHomeShelfDto> for HomeShelf {
    fn from(s: UiHomeShelfDto) -> Self {
        Self {
            title: s.title,
            cards: s.cards.into_iter().map(HomeCard::from).collect(),
            tracks: s.tracks,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct UiMoodChipDto {
    pub title: String,
    pub params: String,
}

impl From<&MoodChip> for UiMoodChipDto {
    fn from(c: &MoodChip) -> Self {
        Self {
            title: c.label.clone(),
            params: c.params.clone(),
        }
    }
}

impl From<UiMoodChipDto> for MoodChip {
    fn from(c: UiMoodChipDto) -> Self {
        Self {
            label: c.title,
            params: c.params,
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub(crate) struct UiMoodCategoryTileDto {
    pub title: String,
    pub browse_id: String,
    pub params: String,
    pub color: Option<String>,
}

impl From<&MoodCategoryTile> for UiMoodCategoryTileDto {
    fn from(t: &MoodCategoryTile) -> Self {
        let (r, g, b) = t.accent_rgb;
        Self {
            title: t.title.clone(),
            browse_id: t.browse_id.clone(),
            params: t.params.clone(),
            color: Some(format!("#{r:02x}{g:02x}{b:02x}")),
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub(crate) struct UiAlbumDetailDto {
    pub id: String,
    pub title: String,
    pub artist: String,
    pub artist_id: Option<String>,
    pub year: Option<String>,
    pub thumbnail_url: Option<String>,
    pub tracks: Vec<Track>,
    pub description: Option<String>,
    pub audio_playlist_id: Option<String>,
    pub is_saved: bool,
}

impl From<&AlbumDetail> for UiAlbumDetailDto {
    fn from(a: &AlbumDetail) -> Self {
        let (artist, artist_id) = a
            .artists
            .first()
            .cloned()
            .unwrap_or_else(|| (a.subtitle.clone(), None));
        Self {
            id: a.id.clone(),
            title: a.title.clone(),
            artist,
            artist_id,
            year: a.year.clone(),
            thumbnail_url: a.cover_url.clone(),
            tracks: sanitize_ui_tracks(&a.tracks),
            description: a.duration_text.clone(),
            audio_playlist_id: a.playlist_id.clone(),
            is_saved: a.saved,
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub(crate) struct UiArtistPageDto {
    pub id: String,
    pub channel_id: Option<String>,
    pub is_subscribed: bool,
    pub name: String,
    pub description: Option<String>,
    pub thumbnail_url: Option<String>,
    pub banner_url: Option<String>,
    pub subscribers: Option<String>,
    pub top_tracks: Vec<Track>,
    pub albums: Vec<UiHomeCardDto>,
    pub singles: Vec<UiHomeCardDto>,
    pub playlists: Vec<UiHomeCardDto>,
    pub related_artists: Vec<UiHomeCardDto>,
}

pub(crate) fn is_single_or_ep_release(subtitle: &str) -> bool {
    let sub_low = subtitle.to_ascii_lowercase();
    sub_low
        .split(|c: char| !c.is_ascii_alphanumeric())
        .any(|tok| tok == "ep" || tok == "single")
}

impl From<&ArtistPage> for UiArtistPageDto {
    fn from(a: &ArtistPage) -> Self {
        let mut albums = Vec::new();
        let mut singles = Vec::new();
        let mut playlists = Vec::new();
        for card in &a.releases {
            let dto = UiHomeCardDto::from(card);
            if card.kind == HomeCardKind::Playlist {
                playlists.push(dto);
            } else if is_single_or_ep_release(&card.subtitle) {
                singles.push(dto);
            } else {
                albums.push(dto);
            }
        }
        Self {
            id: a.id.clone(),
            channel_id: a.channel_id.clone(),
            is_subscribed: a.is_subscribed,
            name: a.name.clone(),
            description: a.description.clone(),
            thumbnail_url: a.thumbnail_url.clone(),
            banner_url: a.thumbnail_url.clone(),
            subscribers: a
                .subscribers
                .clone()
                .or_else(|| a.monthly_listeners.clone()),
            top_tracks: sanitize_ui_tracks(&a.popular_tracks),
            albums,
            singles,
            playlists,
            related_artists: a.related_artists.iter().map(UiHomeCardDto::from).collect(),
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub(crate) struct UiRichSearchResultDto {
    pub top_result: Option<UiHomeCardDto>,
    pub top_track: Option<Track>,
    pub songs: Vec<Track>,
    pub albums: Vec<UiHomeCardDto>,
    pub artists: Vec<UiHomeCardDto>,
    pub playlists: Vec<UiHomeCardDto>,
}

impl From<&RichSearchResult> for UiRichSearchResultDto {
    fn from(r: &RichSearchResult) -> Self {
        Self {
            top_result: r
                .artists
                .first()
                .or_else(|| r.albums.first())
                .map(UiHomeCardDto::from),
            top_track: r.songs.first().map(sanitize_ui_track),
            songs: sanitize_ui_tracks(&r.songs),
            albums: r.albums.iter().map(UiHomeCardDto::from).collect(),
            artists: r.artists.iter().map(UiHomeCardDto::from).collect(),
            playlists: r.playlists.iter().map(UiHomeCardDto::from).collect(),
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub(crate) struct UiPlaylistsSliceDto {
    pub ytm_playlists: Vec<Playlist>,
    pub library_albums: Vec<UiHomeCardDto>,
    pub library_artists: Vec<UiHomeCardDto>,
    pub library_extras_loading: bool,
    pub personal_playlists: Vec<PersonalPlaylist>,
}

impl From<&DesktopSnapshot> for UiPlaylistsSliceDto {
    fn from(s: &DesktopSnapshot) -> Self {
        Self {
            ytm_playlists: s.ytm_playlists.clone(),
            library_albums: s.library_albums.iter().map(UiHomeCardDto::from).collect(),
            library_artists: s.library_artists.iter().map(UiHomeCardDto::from).collect(),
            library_extras_loading: s.library_extras_loading,
            personal_playlists: s.personal_playlists.clone(),
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub(crate) struct UiHomeSliceDto {
    pub home_chips: Vec<UiMoodChipDto>,
    pub active_home_chip: Option<UiMoodChipDto>,
    pub home_shelves: Vec<UiHomeShelfDto>,
    pub home_loading: bool,
    pub home_error: Option<String>,
}

impl From<&DesktopSnapshot> for UiHomeSliceDto {
    fn from(s: &DesktopSnapshot) -> Self {
        Self {
            home_chips: s.home_chips.iter().map(UiMoodChipDto::from).collect(),
            active_home_chip: s.active_home_chip.as_ref().map(UiMoodChipDto::from),
            home_shelves: s.home_shelves.iter().map(UiHomeShelfDto::from).collect(),
            home_loading: s.home_loading,
            home_error: s.home_error.clone(),
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub(crate) struct UiExploreSliceDto {
    pub explore_shelves: Vec<UiHomeShelfDto>,
    pub mood_tiles: Vec<UiMoodCategoryTileDto>,
    pub explore_loading: bool,
    pub mood_page_title: String,
    pub mood_page_shelves: Vec<UiHomeShelfDto>,
    pub mood_page_loading: bool,
    pub shelf_detail: Option<UiHomeShelfDto>,
}

impl From<&DesktopSnapshot> for UiExploreSliceDto {
    fn from(s: &DesktopSnapshot) -> Self {
        Self {
            explore_shelves: s.explore_shelves.iter().map(UiHomeShelfDto::from).collect(),
            mood_tiles: s
                .mood_tiles
                .iter()
                .map(UiMoodCategoryTileDto::from)
                .collect(),
            explore_loading: s.explore_loading,
            mood_page_title: s.mood_page_title.clone(),
            mood_page_shelves: s
                .mood_page_shelves
                .iter()
                .map(UiHomeShelfDto::from)
                .collect(),
            mood_page_loading: s.mood_page_loading,
            shelf_detail: s.shelf_detail.as_ref().map(UiHomeShelfDto::from),
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub(crate) struct UiRadioSliceDto {
    pub radio_shelves: Vec<UiHomeShelfDto>,
    pub radio_loading: bool,
}

impl From<&DesktopSnapshot> for UiRadioSliceDto {
    fn from(s: &DesktopSnapshot) -> Self {
        Self {
            radio_shelves: s.radio_shelves.iter().map(UiHomeShelfDto::from).collect(),
            radio_loading: s.radio_loading,
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub(crate) struct UiHistorySliceDto {
    pub history_tracks: Vec<Track>,
    pub history_loading: bool,
    pub last_played_tracks: Vec<Track>,
    pub recent_searches: Vec<String>,
}

impl From<&DesktopSnapshot> for UiHistorySliceDto {
    fn from(s: &DesktopSnapshot) -> Self {
        Self {
            history_tracks: sanitize_ui_tracks(&s.history_tracks),
            history_loading: s.history_loading,
            last_played_tracks: sanitize_ui_tracks(&s.last_played_tracks),
            recent_searches: s.recent_searches.clone(),
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub(crate) struct UiSearchSliceDto {
    pub search_suggestions: Vec<String>,
    pub search_query: String,
    pub search_results: Vec<Track>,
    pub search_rich: UiRichSearchResultDto,
    pub search_loading: bool,
}

impl From<&DesktopSnapshot> for UiSearchSliceDto {
    fn from(s: &DesktopSnapshot) -> Self {
        Self {
            search_suggestions: s.search_suggestions.clone(),
            search_query: s.search_query.clone(),
            search_results: sanitize_ui_tracks(&s.search_results),
            search_rich: UiRichSearchResultDto::from(&s.search_rich),
            search_loading: s.search_loading,
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub(crate) struct UiDetailSliceDto {
    pub playlist_id: Option<String>,
    pub playlist_heading: String,
    pub playlist_subtitle: String,
    pub playlist_cover_url: Option<String>,
    pub playlist_editable: bool,
    pub playlist_tracks: Vec<Track>,
    pub playlist_loading: bool,
    pub album_detail: Option<UiAlbumDetailDto>,
    pub album_loading: bool,
    pub album_error: Option<String>,
    pub artist_page: Option<UiArtistPageDto>,
    pub artist_banner_url: Option<String>,
    pub artist_loading: bool,
    pub artist_error: Option<String>,
}

impl From<&DesktopSnapshot> for UiDetailSliceDto {
    fn from(s: &DesktopSnapshot) -> Self {
        Self {
            playlist_id: s.playlist_id.clone(),
            playlist_heading: s.playlist_heading.clone(),
            playlist_subtitle: s.playlist_subtitle.clone(),
            playlist_cover_url: s.playlist_cover_url.clone(),
            playlist_editable: s.playlist_editable,
            playlist_tracks: sanitize_ui_tracks(&s.playlist_tracks),
            playlist_loading: s.playlist_loading,
            album_detail: s.album_detail.as_ref().map(UiAlbumDetailDto::from),
            album_loading: s.album_loading,
            album_error: s.album_error.clone(),
            artist_page: s.artist_page.as_ref().map(UiArtistPageDto::from),
            artist_banner_url: s.artist_banner_url.clone(),
            artist_loading: s.artist_loading,
            artist_error: s.artist_error.clone(),
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub(crate) struct UiLikedSliceDto {
    pub liked_track_ids: Vec<String>,
}

impl From<&DesktopSnapshot> for UiLikedSliceDto {
    fn from(s: &DesktopSnapshot) -> Self {
        Self {
            liked_track_ids: s.liked_track_ids.iter().cloned().collect(),
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub(crate) struct UiDownloadsSliceDto {
    pub downloaded_tracks: Vec<DownloadedTrack>,
    pub downloaded_collections: Vec<DownloadedCollection>,
    pub synced_collection_ids: Vec<String>,
    pub downloaded_track_ids: Vec<String>,
    pub downloading_track_ids: Vec<String>,
    pub upgrading_downloads: bool,
    pub downloads_total_bytes: u64,
}

impl From<&DesktopSnapshot> for UiDownloadsSliceDto {
    fn from(s: &DesktopSnapshot) -> Self {
        Self {
            downloaded_tracks: s.downloaded_tracks.clone(),
            downloaded_collections: s.downloaded_collections.clone(),
            synced_collection_ids: s.synced_collection_ids.iter().cloned().collect(),
            downloaded_track_ids: s.downloaded_track_ids.iter().cloned().collect(),
            downloading_track_ids: s.downloading_track_ids.iter().cloned().collect(),
            upgrading_downloads: s.upgrading_downloads,
            downloads_total_bytes: s.downloads_total_bytes,
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub(crate) struct UiLocalSliceDto {
    pub local_tracks: Vec<Track>,
    pub local_scanning: bool,
}

impl From<&DesktopSnapshot> for UiLocalSliceDto {
    fn from(s: &DesktopSnapshot) -> Self {
        Self {
            local_tracks: s.local_scan.tracks.clone(),
            local_scanning: s.local_scanning,
        }
    }
}

#[tauri::command]
pub(crate) fn format_playlist_export(
    name: String,
    tracks: Vec<Track>,
    format: String,
) -> Result<String, String> {
    match format.trim().to_ascii_lowercase().as_str() {
        "m3u8" | "m3u" => Ok(sonata_core::playlists::export_playlist_m3u8(&name, &tracks)),
        "json" => {
            sonata_core::playlists::export_playlist_json(&name, &tracks).map_err(|e| e.to_string())
        }
        other => Err(format!("unsupported playlist export format `{other}`")),
    }
}
