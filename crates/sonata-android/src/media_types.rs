//! UniFFI record/enum DTOs and pure FFI parsers for media, YouTube Music, lyrics, and updates.
//!
//! 1. **Catalog & Stream Records**: `AndroidTrack`, `AndroidPlaylist`, `AndroidHomeShelf`,
//!    `AndroidArtistPage`, `AndroidResolvedStream`, `AndroidResolvedMusicVideo`, and `From` impls.
//! 2. **Lyrics & Metadata Parsers**: Exported `parse_lyrics_text`, `parse_ttml_lyrics`, and
//!    `parse_flac_header` helpers alongside `lyric_lines_to_android` and `lyrics_state_to_android`.

use serde::{Deserialize, Serialize};
use sonata_core::lyrics::{self, LyricsProviderResult, LyricsState, LyricsSyncKind};
use sonata_core::motion::{MotionMedia, MotionMediaKind};
use sonata_core::providers::catalog::{
    AccountProfile, ActiveProviderState, ProviderAccountStatus, ProviderCapabilities,
};
use sonata_core::providers::hifi::{ResolvedMusicVideo, ResolvedStream, VideoQualityStream};
use sonata_core::providers::jiosaavn::ResolvedJioSaavnStream;
use sonata_core::providers::local::{
    parse_flac_header_bytes, parse_flac_header_bytes_with_picture, FlacHeaderTags, ReplayGainTags,
};
use sonata_core::providers::ytmusic::{
    ArtistPage, HomeCard, HomeCardKind, HomeShelf, MoodCategoryTile, MoodChip, MusicVideoCandidate,
    MusicVideoSyncSegment,
};
use sonata_core::providers::{
    provider_source_from_track_id, CatalogProvider, Playlist, StreamQualityTier, Track,
};

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, uniffi::Enum)]
pub enum AndroidCatalogProvider {
    YouTubeMusic,
    Tidal,
    Qobuz,
    Deezer,
}

impl From<CatalogProvider> for AndroidCatalogProvider {
    fn from(p: CatalogProvider) -> Self {
        match p {
            CatalogProvider::YouTubeMusic => Self::YouTubeMusic,
            CatalogProvider::Tidal => Self::Tidal,
            CatalogProvider::Qobuz => Self::Qobuz,
            CatalogProvider::Deezer => Self::Deezer,
        }
    }
}

impl From<AndroidCatalogProvider> for CatalogProvider {
    fn from(p: AndroidCatalogProvider) -> Self {
        match p {
            AndroidCatalogProvider::YouTubeMusic => Self::YouTubeMusic,
            AndroidCatalogProvider::Tidal => Self::Tidal,
            AndroidCatalogProvider::Qobuz => Self::Qobuz,
            AndroidCatalogProvider::Deezer => Self::Deezer,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, uniffi::Enum)]
pub enum AndroidAudioQualityTier {
    Lossless,
    High,
    Medium,
    Low,
}

impl From<StreamQualityTier> for AndroidAudioQualityTier {
    fn from(tier: StreamQualityTier) -> Self {
        match tier {
            StreamQualityTier::Lossless => Self::Lossless,
            StreamQualityTier::High => Self::High,
            StreamQualityTier::Medium => Self::Medium,
            StreamQualityTier::Low => Self::Low,
        }
    }
}

impl From<AndroidAudioQualityTier> for StreamQualityTier {
    fn from(tier: AndroidAudioQualityTier) -> Self {
        match tier {
            AndroidAudioQualityTier::Lossless => Self::Lossless,
            AndroidAudioQualityTier::High => Self::High,
            AndroidAudioQualityTier::Medium => Self::Medium,
            AndroidAudioQualityTier::Low => Self::Low,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidProviderCapabilities {
    pub supports_music_video: bool,
    pub supports_remote_history: bool,
    pub supports_dislikes: bool,
    pub supports_playlist_cover_upload: bool,
    pub supports_explicit_switch: bool,
    pub supports_mood_chips: bool,
    pub supports_radio_mixes: bool,
}

impl From<ProviderCapabilities> for AndroidProviderCapabilities {
    fn from(c: ProviderCapabilities) -> Self {
        Self {
            supports_music_video: c.supports_music_video,
            supports_remote_history: c.supports_remote_history,
            supports_dislikes: c.supports_dislikes,
            supports_playlist_cover_upload: c.supports_playlist_cover_upload,
            supports_explicit_switch: c.supports_explicit_switch,
            supports_mood_chips: c.supports_mood_chips,
            supports_radio_mixes: c.supports_radio_mixes,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidProviderAccountStatus {
    pub provider: AndroidCatalogProvider,
    pub signed_in: bool,
    pub profile: Option<AndroidAccountProfile>,
}

impl From<ProviderAccountStatus> for AndroidProviderAccountStatus {
    fn from(s: ProviderAccountStatus) -> Self {
        Self {
            provider: s.provider.into(),
            signed_in: s.signed_in,
            profile: s.profile.map(AndroidAccountProfile::from),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidActiveProviderState {
    pub active_provider: AndroidCatalogProvider,
    pub capabilities: AndroidProviderCapabilities,
    pub accounts: Vec<AndroidProviderAccountStatus>,
}

impl From<ActiveProviderState> for AndroidActiveProviderState {
    fn from(s: ActiveProviderState) -> Self {
        Self {
            active_provider: s.active_provider.into(),
            capabilities: s.capabilities.into(),
            accounts: s
                .accounts
                .into_iter()
                .map(AndroidProviderAccountStatus::from)
                .collect(),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidTidalPkceAuthStart {
    pub authorize_url: String,
    pub code_verifier: String,
    pub redirect_uri: String,
    pub client_unique_key: String,
}

impl From<sonata_core::providers::tidal::TidalPkceAuthStart> for AndroidTidalPkceAuthStart {
    fn from(s: sonata_core::providers::tidal::TidalPkceAuthStart) -> Self {
        Self {
            authorize_url: s.authorize_url,
            code_verifier: s.code_verifier,
            redirect_uri: s.redirect_uri,
            client_unique_key: s.client_unique_key,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidTidalDeviceAuthSession {
    pub device_code: String,
    pub user_code: String,
    pub verification_uri: String,
    pub verification_uri_complete: String,
    pub expires_in_secs: u64,
    pub interval_secs: u64,
}

impl From<sonata_core::providers::tidal::TidalDeviceAuthSession> for AndroidTidalDeviceAuthSession {
    fn from(s: sonata_core::providers::tidal::TidalDeviceAuthSession) -> Self {
        Self {
            device_code: s.device_code,
            user_code: s.user_code,
            verification_uri: s.verification_uri,
            verification_uri_complete: s.verification_uri_complete,
            expires_in_secs: s.expires_in_secs,
            interval_secs: s.interval_secs,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Enum)]
pub enum AndroidTidalDeviceAuthPollOutcome {
    Pending,
    SlowDown,
    Expired,
    Authorized { profile: AndroidAccountProfile },
}

impl From<sonata_core::providers::tidal::TidalDeviceAuthPollOutcome>
    for AndroidTidalDeviceAuthPollOutcome
{
    fn from(o: sonata_core::providers::tidal::TidalDeviceAuthPollOutcome) -> Self {
        match o {
            sonata_core::providers::tidal::TidalDeviceAuthPollOutcome::Pending => Self::Pending,
            sonata_core::providers::tidal::TidalDeviceAuthPollOutcome::SlowDown => Self::SlowDown,
            sonata_core::providers::tidal::TidalDeviceAuthPollOutcome::Expired => Self::Expired,
            sonata_core::providers::tidal::TidalDeviceAuthPollOutcome::Authorized(p) => {
                Self::Authorized { profile: p.into() }
            }
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidJioSaavnStream {
    pub url: String,
    pub bitrate_kbps: u32,
    pub badge: String,
    pub title: String,
    pub artist: String,
    pub duration_secs: u64,
}

impl From<ResolvedJioSaavnStream> for AndroidJioSaavnStream {
    fn from(s: ResolvedJioSaavnStream) -> Self {
        Self {
            url: s.url,
            bitrate_kbps: s.bitrate_kbps,
            badge: s.badge,
            title: s.title,
            artist: s.artist,
            duration_secs: s.duration_secs,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidMotionMedia {
    pub url: String,
    pub fallback_url: Option<String>,
    pub portrait_url: Option<String>,
    pub is_hls: bool,
    pub source: String,
}

impl From<MotionMedia> for AndroidMotionMedia {
    fn from(media: MotionMedia) -> Self {
        Self {
            url: media.url,
            fallback_url: media.fallback_url,
            portrait_url: media.portrait_url,
            is_hls: media.kind == MotionMediaKind::Hls,
            source: media.source.label().to_string(),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidAccountProfile {
    pub name: String,
    pub email: Option<String>,
    pub handle: Option<String>,
    pub avatar_url: Option<String>,
}

impl From<AccountProfile> for AndroidAccountProfile {
    fn from(p: AccountProfile) -> Self {
        Self {
            name: p.name,
            email: p.email,
            handle: p.handle,
            avatar_url: p.avatar_url,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidPlaylist {
    pub id: String,
    pub name: String,
    pub thumbnail_url: Option<String>,
    #[serde(default)]
    #[uniffi(default = false)]
    pub is_owned: bool,
}

impl From<&Playlist> for AndroidPlaylist {
    fn from(p: &Playlist) -> Self {
        Self {
            id: p.id.clone(),
            name: p.name.clone(),
            thumbnail_url: p.thumbnail_url.clone(),
            is_owned: p.is_owned,
        }
    }
}

impl From<Playlist> for AndroidPlaylist {
    fn from(p: Playlist) -> Self {
        Self {
            id: p.id,
            name: p.name,
            thumbnail_url: p.thumbnail_url,
            is_owned: p.is_owned,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidTrack {
    pub id: String,
    pub title: String,
    pub artist: String,
    pub album: String,
    pub duration_secs: Option<u64>,
    pub thumbnail_url: Option<String>,
    pub liked: bool,
    #[serde(default)]
    #[uniffi(default = None)]
    pub album_id: Option<String>,
    #[serde(default)]
    #[uniffi(default = false)]
    pub is_explicit: bool,
}

impl From<&Track> for AndroidTrack {
    fn from(t: &Track) -> Self {
        Self {
            id: t.id.clone(),
            title: t.title.clone(),
            artist: t.artist.clone(),
            album: t.album.clone(),
            duration_secs: t.duration_secs,
            thumbnail_url: t.thumbnail_url.clone(),
            liked: t.liked,
            album_id: t.album_id.clone(),
            is_explicit: t.is_explicit,
        }
    }
}

impl From<Track> for AndroidTrack {
    fn from(t: Track) -> Self {
        Self {
            id: t.id,
            title: t.title,
            artist: t.artist,
            album: t.album,
            duration_secs: t.duration_secs,
            thumbnail_url: t.thumbnail_url,
            liked: t.liked,
            album_id: t.album_id,
            is_explicit: t.is_explicit,
        }
    }
}

impl From<AndroidTrack> for Track {
    fn from(t: AndroidTrack) -> Self {
        let source = provider_source_from_track_id(&t.id);
        Self {
            id: t.id,
            title: t.title,
            artist: t.artist,
            album: t.album,
            duration_secs: t.duration_secs,
            thumbnail_url: t.thumbnail_url,
            source,
            audio_badge: None,
            set_video_id: None,
            liked: t.liked,
            album_id: t.album_id,
            is_explicit: t.is_explicit,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, uniffi::Enum)]
pub enum AndroidHomeCardKind {
    Playlist,
    Album,
    Artist,
    Song,
    Video,
    Mood,
}

impl From<HomeCardKind> for AndroidHomeCardKind {
    fn from(k: HomeCardKind) -> Self {
        match k {
            HomeCardKind::Playlist => Self::Playlist,
            HomeCardKind::Album => Self::Album,
            HomeCardKind::Artist => Self::Artist,
            HomeCardKind::Song => Self::Song,
            HomeCardKind::Video => Self::Video,
            HomeCardKind::Mood => Self::Mood,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidHomeCard {
    pub kind: AndroidHomeCardKind,
    pub id: String,
    pub title: String,
    pub subtitle: String,
    pub thumbnail_url: Option<String>,
    pub track: Option<AndroidTrack>,
}

impl From<&HomeCard> for AndroidHomeCard {
    fn from(c: &HomeCard) -> Self {
        Self {
            kind: c.kind.into(),
            id: c.id.clone(),
            title: c.title.clone(),
            subtitle: c.subtitle.clone(),
            thumbnail_url: c.thumbnail_url.clone(),
            track: c.track.as_ref().map(AndroidTrack::from),
        }
    }
}

impl From<HomeCard> for AndroidHomeCard {
    fn from(c: HomeCard) -> Self {
        Self {
            kind: c.kind.into(),
            id: c.id,
            title: c.title,
            subtitle: c.subtitle,
            thumbnail_url: c.thumbnail_url,
            track: c.track.map(AndroidTrack::from),
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidHomeShelf {
    pub title: String,
    pub tracks: Vec<AndroidTrack>,
    pub cards: Vec<AndroidHomeCard>,
}

impl From<&HomeShelf> for AndroidHomeShelf {
    fn from(s: &HomeShelf) -> Self {
        Self {
            title: s.title.clone(),
            tracks: s.tracks.iter().map(AndroidTrack::from).collect(),
            cards: s.cards.iter().map(AndroidHomeCard::from).collect(),
        }
    }
}

impl From<HomeShelf> for AndroidHomeShelf {
    fn from(s: HomeShelf) -> Self {
        Self {
            title: s.title,
            tracks: s.tracks.into_iter().map(AndroidTrack::from).collect(),
            cards: s.cards.into_iter().map(AndroidHomeCard::from).collect(),
        }
    }
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct AndroidMoodChip {
    pub label: String,
    pub params: String,
}

impl From<MoodChip> for AndroidMoodChip {
    fn from(c: MoodChip) -> Self {
        Self {
            label: c.label,
            params: c.params,
        }
    }
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct AndroidMoodCategory {
    pub title: String,
    pub browse_id: String,
    pub params: String,
    pub accent_color: u32, // 0xFF000000 | ((r as u32) << 16) | ((g as u32) << 8) | (b as u32)
    pub thumbnail_url: Option<String>,
}

impl From<MoodCategoryTile> for AndroidMoodCategory {
    fn from(t: MoodCategoryTile) -> Self {
        let (r, g, b) = t.accent_rgb;
        Self {
            title: t.title,
            browse_id: t.browse_id,
            params: t.params,
            accent_color: 0xFF00_0000 | ((r as u32) << 16) | ((g as u32) << 8) | (b as u32),
            thumbnail_url: t.thumbnail_url,
        }
    }
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct AndroidExploreFeed {
    pub shelves: Vec<AndroidHomeShelf>,
    pub moods: Vec<AndroidMoodCategory>,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct AndroidMusicVideoSyncSegment {
    pub music_start_ms: u64,
    pub video_start_ms: u64,
    pub duration_ms: u64,
}

impl From<MusicVideoSyncSegment> for AndroidMusicVideoSyncSegment {
    fn from(s: MusicVideoSyncSegment) -> Self {
        Self {
            music_start_ms: s.music_start_ms,
            video_start_ms: s.video_start_ms,
            duration_ms: s.duration_ms,
        }
    }
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct AndroidMusicVideoCandidate {
    pub video_id: String,
    pub title: String,
    pub thumbnail_url: Option<String>,
    pub duration_secs: Option<u64>,
    pub sync_segments: Vec<AndroidMusicVideoSyncSegment>,
}

impl From<MusicVideoCandidate> for AndroidMusicVideoCandidate {
    fn from(c: MusicVideoCandidate) -> Self {
        Self {
            video_id: c.video_id,
            title: c.title,
            thumbnail_url: c.thumbnail_url,
            duration_secs: c.duration_secs,
            sync_segments: c
                .sync_segments
                .into_iter()
                .map(AndroidMusicVideoSyncSegment::from)
                .collect(),
        }
    }
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct AndroidVideoQualityStream {
    pub quality_label: String,
    pub height: u32,
    pub fps: u32,
    pub video_url: String,
    pub mime_type: String,
    pub bitrate_bps: u64,
    pub is_muxed: bool,
}

impl From<VideoQualityStream> for AndroidVideoQualityStream {
    fn from(q: VideoQualityStream) -> Self {
        Self {
            quality_label: q.quality_label,
            height: q.height,
            fps: q.fps,
            video_url: q.video_url,
            mime_type: q.mime_type,
            bitrate_bps: q.bitrate_bps,
            is_muxed: q.is_muxed,
        }
    }
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct AndroidResolvedMusicVideo {
    pub video_id: String,
    pub qualities: Vec<AndroidVideoQualityStream>,
    pub audio_url: Option<String>,
    pub audio_badge: String,
    pub headers: Vec<AndroidHeader>,
}

impl From<ResolvedMusicVideo> for AndroidResolvedMusicVideo {
    fn from(v: ResolvedMusicVideo) -> Self {
        Self {
            video_id: v.video_id,
            qualities: v
                .qualities
                .into_iter()
                .map(AndroidVideoQualityStream::from)
                .collect(),
            audio_url: v.audio_url,
            audio_badge: v.audio_badge,
            headers: v
                .headers
                .into_iter()
                .map(|(name, value)| AndroidHeader { name, value })
                .collect(),
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidArtistPage {
    pub id: String,
    #[serde(default)]
    #[uniffi(default = None)]
    pub channel_id: Option<String>,
    #[serde(default)]
    #[uniffi(default = false)]
    pub is_subscribed: bool,
    pub name: String,
    pub subtitle: String,
    #[serde(default)]
    #[uniffi(default = None)]
    pub description: Option<String>,
    pub subscribers: Option<String>,
    #[serde(default)]
    #[uniffi(default = None)]
    pub monthly_listeners: Option<String>,
    pub thumbnail_url: Option<String>,
    pub shuffle_playlist_id: Option<String>,
    pub radio_playlist_id: Option<String>,
    pub latest_release: Option<AndroidHomeCard>,
    pub popular_tracks: Vec<AndroidTrack>,
    pub releases: Vec<AndroidHomeCard>,
    pub related_artists: Vec<AndroidHomeCard>,
}

impl From<&ArtistPage> for AndroidArtistPage {
    fn from(a: &ArtistPage) -> Self {
        Self {
            id: a.id.clone(),
            channel_id: a.channel_id.clone(),
            is_subscribed: a.is_subscribed,
            name: a.name.clone(),
            subtitle: a.subtitle.clone(),
            description: a.description.clone(),
            subscribers: a.subscribers.clone(),
            monthly_listeners: a.monthly_listeners.clone(),
            thumbnail_url: a.thumbnail_url.clone(),
            shuffle_playlist_id: a.shuffle_playlist_id.clone(),
            radio_playlist_id: a.radio_playlist_id.clone(),
            latest_release: a.latest_release.as_ref().map(AndroidHomeCard::from),
            popular_tracks: a.popular_tracks.iter().map(AndroidTrack::from).collect(),
            releases: a.releases.iter().map(AndroidHomeCard::from).collect(),
            related_artists: a
                .related_artists
                .iter()
                .map(AndroidHomeCard::from)
                .collect(),
        }
    }
}

impl From<ArtistPage> for AndroidArtistPage {
    fn from(a: ArtistPage) -> Self {
        Self {
            id: a.id,
            channel_id: a.channel_id,
            is_subscribed: a.is_subscribed,
            name: a.name,
            subtitle: a.subtitle,
            description: a.description,
            subscribers: a.subscribers,
            monthly_listeners: a.monthly_listeners,
            thumbnail_url: a.thumbnail_url,
            shuffle_playlist_id: a.shuffle_playlist_id,
            radio_playlist_id: a.radio_playlist_id,
            latest_release: a.latest_release.map(AndroidHomeCard::from),
            popular_tracks: a
                .popular_tracks
                .into_iter()
                .map(AndroidTrack::from)
                .collect(),
            releases: a.releases.into_iter().map(AndroidHomeCard::from).collect(),
            related_artists: a
                .related_artists
                .into_iter()
                .map(AndroidHomeCard::from)
                .collect(),
        }
    }
}

#[derive(Clone, uniffi::Record)]
pub struct AndroidHeader {
    pub name: String,
    pub value: String,
}

impl std::fmt::Debug for AndroidHeader {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("AndroidHeader")
            .field("name", &self.name)
            .field("value", &"[redacted]")
            .finish()
    }
}

#[derive(Clone, uniffi::Record)]
pub struct AndroidResolvedStream {
    pub url: String,
    pub badge: String,
    pub headers: Vec<AndroidHeader>,
}

impl std::fmt::Debug for AndroidResolvedStream {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("AndroidResolvedStream")
            .field("url", &sonata_core::redaction::stream_url(&self.url))
            .field("badge", &self.badge)
            .field("headers", &self.headers)
            .finish()
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct AndroidReplayGain {
    pub track_gain_db: Option<f32>,
    pub album_gain_db: Option<f32>,
    pub track_peak: Option<f32>,
    pub album_peak: Option<f32>,
}

impl From<ReplayGainTags> for AndroidReplayGain {
    fn from(tags: ReplayGainTags) -> Self {
        Self {
            track_gain_db: tags.track_gain_db,
            album_gain_db: tags.album_gain_db,
            track_peak: tags.track_peak,
            album_peak: tags.album_peak,
        }
    }
}

impl From<ResolvedStream> for AndroidResolvedStream {
    fn from(s: ResolvedStream) -> Self {
        Self {
            url: s.url,
            badge: s.badge,
            headers: s
                .headers
                .into_iter()
                .map(|(name, value)| AndroidHeader { name, value })
                .collect(),
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidLyricWord {
    pub start_secs: f64,
    pub end_secs: Option<f64>,
    pub text: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidLyricLine {
    pub time_secs: f64,
    pub text: String,
    pub words: Vec<AndroidLyricWord>,
    pub is_counter_voice: bool,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, uniffi::Enum)]
pub enum AndroidLyricsSyncKind {
    WordSynced,
    LineSynced,
    Plain,
}

impl From<LyricsSyncKind> for AndroidLyricsSyncKind {
    fn from(kind: LyricsSyncKind) -> Self {
        match kind {
            LyricsSyncKind::WordSynced => Self::WordSynced,
            LyricsSyncKind::LineSynced => Self::LineSynced,
            LyricsSyncKind::Plain => Self::Plain,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidLyricsProviderResult {
    pub provider_id: String,
    pub provider_name: String,
    pub sync_kind: AndroidLyricsSyncKind,
    pub is_synced: bool,
    pub is_word_synced: bool,
    pub lines: Vec<AndroidLyricLine>,
    pub plain_lyrics: Vec<String>,
}

impl From<LyricsProviderResult> for AndroidLyricsProviderResult {
    fn from(res: LyricsProviderResult) -> Self {
        let sync_kind = AndroidLyricsSyncKind::from(res.sync_kind);
        let is_synced = sync_kind != AndroidLyricsSyncKind::Plain;
        let is_word_synced = sync_kind == AndroidLyricsSyncKind::WordSynced;
        let lines = if is_synced {
            lyric_lines_to_android(res.lines)
        } else {
            res.plain_lyrics
                .iter()
                .map(|text| AndroidLyricLine {
                    time_secs: -1.0,
                    text: text.clone(),
                    words: Vec::new(),
                    is_counter_voice: false,
                })
                .collect()
        };
        Self {
            provider_id: res.provider_id,
            provider_name: res.provider_name,
            sync_kind,
            is_synced,
            is_word_synced,
            lines,
            plain_lyrics: res.plain_lyrics,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidFlacHeaderMetadata {
    pub title: Option<String>,
    pub artist: Option<String>,
    pub album_artist: Option<String>,
    pub album: Option<String>,
    pub duration_secs: Option<u64>,
    pub exact_duration_secs: Option<f64>,
    pub sample_rate_hz: u32,
    pub channels: u32,
    pub bits_per_sample: u32,
    pub lyrics: Option<String>,
    pub picture_mime: Option<String>,
    pub picture_bytes: Option<Vec<u8>>,
    pub has_picture_block: bool,
}

impl From<FlacHeaderTags> for AndroidFlacHeaderMetadata {
    fn from(tags: FlacHeaderTags) -> Self {
        Self {
            title: tags.title,
            artist: tags.artist,
            album_artist: tags.album_artist,
            album: tags.album,
            duration_secs: tags.duration_secs,
            exact_duration_secs: tags.exact_duration_secs,
            sample_rate_hz: tags.sample_rate.unwrap_or(0),
            channels: u32::from(tags.channels.unwrap_or(0)),
            bits_per_sample: u32::from(tags.bits_per_sample.unwrap_or(0)),
            lyrics: tags.lyrics,
            picture_mime: tags.picture_mime,
            picture_bytes: tags.picture_bytes,
            has_picture_block: tags.has_picture_block,
        }
    }
}

pub(crate) fn lyric_lines_to_android(lines: Vec<lyrics::LyricLine>) -> Vec<AndroidLyricLine> {
    lines
        .into_iter()
        .map(|l| AndroidLyricLine {
            time_secs: l.time_secs,
            text: l.text,
            words: l
                .words
                .into_iter()
                .map(|w| AndroidLyricWord {
                    start_secs: w.start_secs,
                    end_secs: w.end_secs,
                    text: w.text,
                })
                .collect(),
            is_counter_voice: l.voice == lyrics::LyricVoice::Counter,
        })
        .collect()
}

pub(crate) fn lyrics_state_to_android(state: LyricsState) -> Vec<AndroidLyricLine> {
    match state {
        LyricsState::Synced(lines) => lyric_lines_to_android(lines),
        LyricsState::Plain(lines) => lines
            .into_iter()
            .map(|text| AndroidLyricLine {
                time_secs: -1.0,
                text,
                words: Vec::new(),
                is_counter_voice: false,
            })
            .collect(),
        LyricsState::Idle | LyricsState::Loading | LyricsState::NotFound => Vec::new(),
    }
}

/// Parses TTML XML, enhanced/standard LRC (including `[offset:ms]` and word tags), or plain text lyrics.
#[uniffi::export]
pub fn parse_lyrics_text(raw: String) -> Vec<AndroidLyricLine> {
    lyrics_state_to_android(lyrics::parse_lyrics_auto(&raw))
}

/// Parses Apple-style TTML XML lyrics (including word spans, `x-bg`, and counter-voice agents).
#[uniffi::export]
pub fn parse_ttml_lyrics(xml: String) -> Vec<AndroidLyricLine> {
    let cleaned = xml.trim().trim_start_matches('\u{FEFF}').trim();
    let Some(lines) = lyrics::ttml::parse_ttml(cleaned) else {
        return Vec::new();
    };
    lyric_lines_to_android(lyrics::split_inline_background_vocals(lines))
}

/// Parses FLAC `STREAMINFO`, `VORBIS_COMMENT`, and optional bounded `PICTURE` metadata blocks.
#[uniffi::export]
pub fn parse_flac_header(
    bytes: Vec<u8>,
    extract_picture: bool,
) -> Option<AndroidFlacHeaderMetadata> {
    let parsed = if extract_picture {
        parse_flac_header_bytes_with_picture(&bytes, None)
    } else {
        parse_flac_header_bytes(&bytes, None)
    }?;
    Some(AndroidFlacHeaderMetadata::from(parsed))
}

#[derive(Debug, Clone, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidUpdateInfo {
    pub current_version: String,
    pub latest_version: String,
    pub update_available: bool,
    pub release_url: String,
    pub apk_download_url: Option<String>,
    pub release_notes: String,
}

impl From<sonata_core::updater::UpdateCheckResult> for AndroidUpdateInfo {
    fn from(res: sonata_core::updater::UpdateCheckResult) -> Self {
        Self {
            current_version: res.current_version,
            latest_version: res.latest_version,
            update_available: res.update_available,
            release_url: res.release_url,
            apk_download_url: res.apk_download_url,
            release_notes: res.release_notes,
        }
    }
}
