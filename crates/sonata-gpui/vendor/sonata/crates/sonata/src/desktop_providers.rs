//! Sonata Desktop platform adapters (`Qobuz`, `WebDAV`, `SMB`) wired to `sonata-core`.
//!
//! Authentication, session persistence, account profiles, library reads, playlist edits, and
//! search delegate directly to `sonata_core::providers::{qobuz, servers}`. Audio playback through
//! GPUI's native engine is not yet wired for these three adapters and reports `Unavailable`.

use std::collections::HashMap;
use std::sync::{Arc, RwLock};
use std::time::Duration;

use anyhow::{Context as _, Result, anyhow};
use async_trait::async_trait;
use music::features::Features;
use music::{
    Album, AlbumDetail, Artist, ArtistProfile, Catalog, Connection, CoverOrigin, Credit, InputSource,
    ItemId, MediaKind, MusicApi, MusicProvider, PlaybackConfig, PlaybackEvent, PlaybackEvents,
    PlaybackFactory, Player, Playlist, PlaylistDetail, PromptSink, ProviderSession, ReleaseType,
    SavedArtist, Shape, SignIn, SignInPrompt, Track, TrackId, UserProfile,
};
use sonata_core::paths::CorePaths;
use sonata_core::providers::catalog::{AccountProfile, HomeCard};
use sonata_core::providers::qobuz::{QobuzClient, QobuzSession};
use sonata_core::providers::servers::{
    ServerClient, ServerKind, ServerProfile, load_server_profiles, save_server_profiles,
};
use tokio::sync::mpsc;

const QOBUZ_SLUG: &str = "qobuz";
const WEBDAV_SLUG: &str = "webdav";
const SMB_SLUG: &str = "smb";

fn map_profile(profile: AccountProfile, fallback_id: &str) -> UserProfile {
    UserProfile {
        id: profile
            .handle
            .or(profile.email)
            .unwrap_or_else(|| fallback_id.to_owned()),
        display_name: profile.name,
        avatar: profile.avatar_url,
    }
}

fn map_track(track: sonata_core::providers::Track) -> Track {
    let cover = track.thumbnail_url.map(Arc::<str>::from);
    Track {
        id: Some(TrackId::Provider(track.id)),
        name: track.title,
        subtitle_len: 0,
        playable: true,
        artists: Arc::<str>::from(track.artist),
        artist_refs: Arc::from([]),
        album: Arc::<str>::from(track.album),
        album_artist: Arc::<str>::from(""),
        album_id: None,
        cover,
        duration: Duration::from_secs(track.duration_secs.unwrap_or(0)),
        ..Track::default()
    }
}

fn map_playlist(pl: sonata_core::providers::Playlist) -> Playlist {
    Playlist {
        id: ItemId::provider(pl.id),
        name: pl.name,
        owner: String::new(),
        owner_id: String::new(),
        owned: pl.is_owned,
        collaborative: false,
        blend: false,
        public: false,
        cover: pl.thumbnail_url,
        cover_origin: CoverOrigin::Provider,
        track_count: pl.track_count.unwrap_or(0) as u32,
        modified_at: None,
        ..Playlist::default()
    }
}

fn map_album_card(card: HomeCard) -> Album {
    Album {
        id: ItemId::provider(card.id),
        name: card.title,
        artists: card.subtitle,
        artist_refs: Vec::new(),
        cover_large: card.thumbnail_url.clone(),
        cover: card.thumbnail_url,
        release_type: ReleaseType::Album,
        year: 0,
        track_count: 0,
        release_date: None,
        label: String::new(),
        copyrights: Vec::new(),
        added_at: None,
    }
}

fn map_artist_card(card: HomeCard) -> SavedArtist {
    SavedArtist {
        id: ItemId::provider(card.id),
        name: card.title,
        cover: card.thumbnail_url,
        added_at: None,
    }
}

struct UnwiredPlayback;

impl PlaybackFactory for UnwiredPlayback {
    fn start(&self, _config: PlaybackConfig) -> (Box<dyn Player>, Box<dyn PlaybackEvents>) {
        let (tx, rx) = mpsc::unbounded_channel();
        (
            Box::new(UnwiredPlayer { events: tx }),
            Box::new(ChannelEvents { rx }),
        )
    }
}

struct UnwiredPlayer {
    events: mpsc::UnboundedSender<PlaybackEvent>,
}

impl Player for UnwiredPlayer {
    fn load(&self, track_id: &TrackId, _at: Duration, _seamless: bool) -> Result<()> {
        let _ = self.events.send(PlaybackEvent::Unavailable {
            id: Some(track_id.clone()),
            timed_out: false,
        });
        Ok(())
    }

    fn load_paused_at(&self, track_id: &TrackId, _at: Duration) -> Result<()> {
        let _ = self.events.send(PlaybackEvent::Paused {
            id: Some(track_id.clone()),
            at: Duration::ZERO,
        });
        Ok(())
    }

    fn preload(&self, _track_id: &TrackId, _segue: bool) -> Result<()> {
        Ok(())
    }

    fn play(&self) {}

    fn pause(&self) {}

    fn seek(&self, _position: Duration) {}

    fn set_gain(&self, _gain: f32) {}
}

struct ChannelEvents {
    rx: mpsc::UnboundedReceiver<PlaybackEvent>,
}

#[async_trait]
impl PlaybackEvents for ChannelEvents {
    async fn next(&mut self) -> Option<PlaybackEvent> {
        self.rx.recv().await
    }
}

// ---------------------------------------------------------------------------
// Qobuz provider backed by `sonata_core::providers::qobuz::QobuzClient`
// ---------------------------------------------------------------------------

pub struct QobuzProvider {
    paths: CorePaths,
    client: QobuzClient,
}

impl QobuzProvider {
    pub fn new(paths: CorePaths) -> Self {
        let client = QobuzClient::new(reqwest::Client::new(), paths.clone());
        Self { paths, client }
    }

    fn session_from(&self, profile: AccountProfile) -> ProviderSession {
        ProviderSession {
            profile: map_profile(profile, QOBUZ_SLUG),
            api: Arc::new(QobuzApi {
                client: self.client.clone(),
            }),
            playback: Arc::new(UnwiredPlayback),
            shape: Shape::Saved,
            authenticated: true,
            features: Features::default(),
        }
    }
}

#[async_trait]
impl MusicProvider for QobuzProvider {
    fn name(&self) -> &'static str {
        "Qobuz"
    }

    fn slug(&self) -> &'static str {
        QOBUZ_SLUG
    }

    fn sign_in_options(&self) -> Vec<SignIn> {
        vec![
            SignIn::Credentials {
                server: String::new(),
                username: String::new(),
                password: String::new(),
                name: None,
            },
            SignIn::Secret,
        ]
    }

    fn stored(&self) -> bool {
        QobuzSession::load(&self.paths).is_some()
    }

    fn account_name(&self) -> Option<String> {
        QobuzSession::load(&self.paths).map(|session| session.to_account_profile().name)
    }

    fn reach(&self) -> Option<String> {
        Some("www.qobuz.com".to_owned())
    }

    async fn restore(&self) -> Result<Option<ProviderSession>> {
        if QobuzSession::load(&self.paths).is_none() {
            return Ok(None);
        }
        let profile = self
            .client
            .fetch_account_profile()
            .await
            .or_else(|_| {
                QobuzSession::load(&self.paths)
                    .map(|session| session.to_account_profile())
                    .context("missing qobuz session")
            })?;
        Ok(Some(self.session_from(profile)))
    }

    async fn sign_in(
        &self,
        method: SignIn,
        prompt: PromptSink,
        mut input: InputSource,
    ) -> Result<ProviderSession> {
        let profile = match method {
            SignIn::Credentials {
                username, password, ..
            } => {
                self.client
                    .sign_in_with_credentials(&username, &password)
                    .await?
            }
            SignIn::Secret => {
                prompt(SignInPrompt::Secret);
                let token = input
                    .recv()
                    .await
                    .context("qobuz token sign-in was cancelled")?;
                self.client.sign_in_with_token(&token).await?
            }
            _ => anyhow::bail!("unsupported sign-in method for Qobuz"),
        };
        Ok(self.session_from(profile))
    }

    fn sign_out(&self) {
        let _ = QobuzSession::clear(&self.paths);
    }
}

struct QobuzApi {
    client: QobuzClient,
}

#[async_trait]
impl MusicApi for QobuzApi {
    fn share_url(&self, kind: MediaKind, id: &str) -> Option<String> {
        let raw = id.rsplit(':').next().unwrap_or(id);
        let segment = match kind {
            MediaKind::Track => "track",
            MediaKind::Album => "album",
            MediaKind::Artist => "interpreter",
            MediaKind::Playlist => "playlist",
        };
        Some(format!("https://play.qobuz.com/{segment}/{raw}"))
    }

    async fn profile(&self) -> Result<UserProfile> {
        Ok(map_profile(
            self.client.fetch_account_profile().await?,
            QOBUZ_SLUG,
        ))
    }

    async fn artist(&self, artist_id: &str) -> Result<Artist> {
        let page = self.client.fetch_artist_page(artist_id).await?;
        Ok(Artist {
            name: page.name,
            cover_large: page.thumbnail_url,
            biography: page.description,
            top_tracks: page.popular_tracks.into_iter().map(map_track).collect(),
            albums: page.releases.into_iter().map(map_album_card).collect(),
            ..Artist::default()
        })
    }

    async fn artist_profile(&self, artist_id: &str) -> Result<ArtistProfile> {
        let page = self.client.fetch_artist_page(artist_id).await?;
        Ok(ArtistProfile {
            name: page.name,
            cover_large: page.thumbnail_url,
            biography: page.description,
        })
    }

    async fn artist_images(&self, _ids: Vec<String>) -> Result<HashMap<String, String>> {
        Ok(HashMap::new())
    }

    async fn saved_tracks(&self) -> Result<Vec<Track>> {
        Ok(self
            .client
            .fetch_favorite_tracks()
            .await?
            .into_iter()
            .map(map_track)
            .collect())
    }

    async fn set_track_saved(&self, track_id: &str, saved: bool) -> Result<()> {
        self.client.set_like_status(track_id, saved).await
    }

    async fn track(&self, _track_id: &str) -> Result<Track> {
        Err(anyhow!("single track lookup is not yet wired for Qobuz"))
    }

    async fn credits(&self, _track_id: &str) -> Result<Vec<Credit>> {
        Ok(Vec::new())
    }

    async fn playlists(&self) -> Result<Vec<Playlist>> {
        Ok(self
            .client
            .fetch_library_playlists()
            .await?
            .into_iter()
            .map(map_playlist)
            .collect())
    }

    async fn create_playlist(&self, name: &str) -> Result<String> {
        self.client.create_playlist(name, "", &[]).await
    }

    async fn rename_playlist(&self, playlist_id: &str, name: &str) -> Result<()> {
        self.client
            .edit_playlist_metadata(playlist_id, Some(name), None)
            .await
    }

    async fn delete_playlist(&self, playlist_id: &str) -> Result<()> {
        self.client.delete_playlist(playlist_id).await
    }

    async fn remove_playlist_from_library(&self, playlist_id: &str) -> Result<()> {
        self.client.set_playlist_saved(playlist_id, false).await
    }

    async fn add_playlist_to_library(&self, playlist_id: &str) -> Result<()> {
        self.client.set_playlist_saved(playlist_id, true).await
    }

    async fn add_track_to_playlist(&self, playlist_id: &str, track_id: &str) -> Result<()> {
        self.client
            .add_tracks_to_playlist(playlist_id, &[track_id.to_owned()])
            .await
    }

    async fn remove_track_from_playlist(&self, playlist_id: &str, track_id: &str) -> Result<()> {
        self.client
            .remove_track_from_playlist(playlist_id, track_id)
            .await
    }

    async fn saved_albums(&self) -> Result<Vec<Album>> {
        Ok(self
            .client
            .fetch_saved_albums()
            .await?
            .into_iter()
            .map(map_album_card)
            .collect())
    }

    async fn set_album_saved(&self, album_id: &str, saved: bool) -> Result<()> {
        self.client.set_album_saved(album_id, saved).await
    }

    async fn saved_artists(&self) -> Result<Vec<SavedArtist>> {
        Ok(self
            .client
            .fetch_followed_artists()
            .await?
            .into_iter()
            .map(map_artist_card)
            .collect())
    }

    async fn set_artist_saved(&self, artist_id: &str, saved: bool) -> Result<()> {
        self.client.set_artist_subscription(artist_id, saved).await
    }

    async fn album(&self, album_id: &str) -> Result<AlbumDetail> {
        let tracks = self.client.fetch_collection_tracks(album_id).await?;
        let first = tracks.first();
        let name = first.map(|t| t.album.clone()).unwrap_or_default();
        let artists = first.map(|t| t.artist.clone()).unwrap_or_default();
        let cover = first.and_then(|t| t.thumbnail_url.clone());
        let mapped: Vec<Track> = tracks.into_iter().map(map_track).collect();
        Ok(AlbumDetail {
            album: Album {
                id: ItemId::provider(album_id),
                name,
                artists,
                artist_refs: Vec::new(),
                cover_large: cover.clone(),
                cover,
                release_type: ReleaseType::Album,
                year: 0,
                track_count: mapped.len() as u32,
                release_date: None,
                label: String::new(),
                copyrights: Vec::new(),
                added_at: None,
            },
            tracks: mapped,
            release_at: None,
        })
    }

    async fn album_tracks(&self, album_id: &str) -> Result<Vec<Track>> {
        Ok(self
            .client
            .fetch_collection_tracks(album_id)
            .await?
            .into_iter()
            .map(map_track)
            .collect())
    }

    async fn playlist(&self, playlist_id: &str) -> Result<PlaylistDetail> {
        let tracks: Vec<Track> = self
            .client
            .fetch_collection_tracks(playlist_id)
            .await?
            .into_iter()
            .map(map_track)
            .collect();
        let name = self
            .client
            .fetch_library_playlists()
            .await
            .ok()
            .and_then(|list| list.into_iter().find(|pl| pl.id == playlist_id))
            .map(|pl| pl.name)
            .unwrap_or_else(|| "Playlist".to_owned());
        Ok(PlaylistDetail {
            playlist: Playlist {
                id: ItemId::provider(playlist_id),
                name,
                track_count: tracks.len() as u32,
                ..Playlist::default()
            },
            tracks,
            continuation: None,
        })
    }

    async fn playlist_tracks(&self, playlist_id: &str) -> Result<Vec<Track>> {
        Ok(self
            .client
            .fetch_collection_tracks(playlist_id)
            .await?
            .into_iter()
            .map(map_track)
            .collect())
    }

    async fn playlist_covers(&self, _playlist_id: &str, _wanted: usize) -> Result<Vec<String>> {
        Ok(Vec::new())
    }

    async fn search(&self, query: &str) -> Result<Vec<Track>> {
        Ok(self
            .client
            .search_songs(query)
            .await?
            .into_iter()
            .map(map_track)
            .collect())
    }
}

// ---------------------------------------------------------------------------
// Self-hosted WebDAV / SMB providers backed by `sonata_core::providers::servers`
// ---------------------------------------------------------------------------

pub struct ServerProvider {
    kind: ServerKind,
    slug: &'static str,
    name: &'static str,
    paths: CorePaths,
    client: ServerClient,
    active: RwLock<Option<ServerProfile>>,
}

impl ServerProvider {
    pub fn webdav(paths: CorePaths) -> Self {
        Self::new(ServerKind::WebDav, WEBDAV_SLUG, "WebDAV", paths)
    }

    pub fn smb(paths: CorePaths) -> Self {
        Self::new(ServerKind::Smb, SMB_SLUG, "SMB", paths)
    }

    fn new(kind: ServerKind, slug: &'static str, name: &'static str, paths: CorePaths) -> Self {
        let loaded = load_server_profiles(&paths)
            .ok()
            .and_then(|list| list.into_iter().find(|p| p.kind == kind && p.enabled));
        Self {
            kind,
            slug,
            name,
            paths,
            client: ServerClient::new(),
            active: RwLock::new(loaded),
        }
    }

    fn saved_profile(&self) -> Option<ServerProfile> {
        self.active.read().ok().and_then(|g| g.clone()).or_else(|| {
            load_server_profiles(&self.paths)
                .ok()
                .and_then(|list| list.into_iter().find(|p| p.kind == self.kind && p.enabled))
        })
    }

    fn persist_profile(&self, profile: ServerProfile) -> Result<()> {
        let mut profiles = load_server_profiles(&self.paths).unwrap_or_default();
        profiles.retain(|existing| existing.kind != self.kind || existing.id != profile.id);
        profiles.push(profile.clone());
        save_server_profiles(&self.paths, &profiles)
            .map_err(|err| anyhow!("cannot save {} server profile: {err}", self.name))?;
        if let Ok(mut guard) = self.active.write() {
            *guard = Some(profile);
        }
        Ok(())
    }

    fn session_from(&self, profile: ServerProfile) -> ProviderSession {
        ProviderSession {
            profile: UserProfile {
                id: profile.username.clone().unwrap_or_else(|| profile.base_url.clone()),
                display_name: profile.name.clone(),
                avatar: None,
            },
            api: Arc::new(ServerApi {
                client: self.client.clone(),
                profile,
            }),
            playback: Arc::new(UnwiredPlayback),
            shape: Shape::Catalog(Catalog::Fixed),
            authenticated: true,
            features: Features::default(),
        }
    }
}

#[async_trait]
impl MusicProvider for ServerProvider {
    fn name(&self) -> &'static str {
        self.name
    }

    fn slug(&self) -> &'static str {
        self.slug
    }

    fn sign_in_options(&self) -> Vec<SignIn> {
        vec![SignIn::Credentials {
            server: String::new(),
            username: String::new(),
            password: String::new(),
            name: None,
        }]
    }

    fn stored(&self) -> bool {
        self.saved_profile().is_some()
    }

    fn account_name(&self) -> Option<String> {
        self.saved_profile().map(|profile| profile.name)
    }

    fn location(&self) -> Option<String> {
        self.saved_profile().map(|profile| profile.base_url)
    }

    fn connection(&self) -> Option<Connection> {
        self.saved_profile().map(|profile| Connection {
            server: profile.base_url,
            username: profile.username.unwrap_or_default(),
            name: Some(profile.name),
        })
    }

    async fn restore(&self) -> Result<Option<ProviderSession>> {
        let Some(profile) = self.saved_profile() else {
            return Ok(None);
        };
        Ok(Some(self.session_from(profile)))
    }

    async fn sign_in(
        &self,
        method: SignIn,
        _prompt: PromptSink,
        _input: InputSource,
    ) -> Result<ProviderSession> {
        let SignIn::Credentials {
            server,
            username,
            password,
            name,
        } = method
        else {
            anyhow::bail!("unsupported sign-in method for {}", self.name);
        };
        let previous = self.saved_profile();
        let password = match (password.is_empty(), &previous) {
            (true, Some(prev)) => prev.password.clone().unwrap_or_default(),
            _ => password,
        };
        let display_name = name
            .map(|n| n.trim().to_owned())
            .filter(|n| !n.is_empty())
            .unwrap_or_else(|| self.name.to_owned());
        let id = format!("gpui-{}", self.slug);
        let mut profile = ServerProfile::new(id, display_name, self.kind, server.trim());
        profile.username = (!username.trim().is_empty()).then(|| username.trim().to_owned());
        profile.password = (!password.is_empty()).then_some(password);
        self.client
            .ping(&profile)
            .await
            .map_err(|err| anyhow!("cannot connect to {}: {err}", self.name))?;
        self.persist_profile(profile.clone())?;
        Ok(self.session_from(profile))
    }

    fn sign_out(&self) {
        if let Ok(mut profiles) = load_server_profiles(&self.paths) {
            profiles.retain(|existing| existing.kind != self.kind);
            let _ = save_server_profiles(&self.paths, &profiles);
        }
        if let Ok(mut guard) = self.active.write() {
            *guard = None;
        }
    }
}

struct ServerApi {
    client: ServerClient,
    profile: ServerProfile,
}

#[async_trait]
impl MusicApi for ServerApi {
    fn share_url(&self, _kind: MediaKind, _id: &str) -> Option<String> {
        None
    }

    async fn profile(&self) -> Result<UserProfile> {
        Ok(UserProfile {
            id: self
                .profile
                .username
                .clone()
                .unwrap_or_else(|| self.profile.base_url.clone()),
            display_name: self.profile.name.clone(),
            avatar: None,
        })
    }

    async fn artist(&self, artist_id: &str) -> Result<Artist> {
        let albums = self
            .client
            .list_albums(&self.profile, None, Some(artist_id))
            .await
            .map_err(|e| anyhow!("{e}"))?
            .into_iter()
            .map(map_album_card)
            .collect();
        Ok(Artist {
            name: artist_id.to_owned(),
            albums,
            ..Artist::default()
        })
    }

    async fn artist_profile(&self, artist_id: &str) -> Result<ArtistProfile> {
        Ok(ArtistProfile {
            name: artist_id.to_owned(),
            cover_large: None,
            biography: None,
        })
    }

    async fn artist_images(&self, _ids: Vec<String>) -> Result<HashMap<String, String>> {
        Ok(HashMap::new())
    }

    async fn saved_tracks(&self) -> Result<Vec<Track>> {
        Ok(Vec::new())
    }

    async fn set_track_saved(&self, _track_id: &str, _saved: bool) -> Result<()> {
        Err(anyhow!("saving tracks is not supported on {}", self.profile.name))
    }

    async fn track(&self, _track_id: &str) -> Result<Track> {
        Err(anyhow!("single track lookup is not supported on {}", self.profile.name))
    }

    async fn credits(&self, _track_id: &str) -> Result<Vec<Credit>> {
        Ok(Vec::new())
    }

    async fn playlists(&self) -> Result<Vec<Playlist>> {
        Ok(self
            .client
            .list_playlists(&self.profile)
            .await
            .map_err(|e| anyhow!("{e}"))?
            .into_iter()
            .map(map_playlist)
            .collect())
    }

    async fn create_playlist(&self, _name: &str) -> Result<String> {
        Err(anyhow!("creating playlists is not supported on {}", self.profile.name))
    }

    async fn rename_playlist(&self, _playlist_id: &str, _name: &str) -> Result<()> {
        Err(anyhow!("renaming playlists is not supported on {}", self.profile.name))
    }

    async fn delete_playlist(&self, _playlist_id: &str) -> Result<()> {
        Err(anyhow!("deleting playlists is not supported on {}", self.profile.name))
    }

    async fn remove_playlist_from_library(&self, _playlist_id: &str) -> Result<()> {
        Err(anyhow!("removing playlists is not supported on {}", self.profile.name))
    }

    async fn add_playlist_to_library(&self, _playlist_id: &str) -> Result<()> {
        Err(anyhow!("adding playlists is not supported on {}", self.profile.name))
    }

    async fn add_track_to_playlist(&self, _playlist_id: &str, _track_id: &str) -> Result<()> {
        Err(anyhow!("editing playlists is not supported on {}", self.profile.name))
    }

    async fn remove_track_from_playlist(&self, _playlist_id: &str, _track_id: &str) -> Result<()> {
        Err(anyhow!("editing playlists is not supported on {}", self.profile.name))
    }

    async fn saved_albums(&self) -> Result<Vec<Album>> {
        Ok(self
            .client
            .list_albums(&self.profile, None, None)
            .await
            .map_err(|e| anyhow!("{e}"))?
            .into_iter()
            .map(map_album_card)
            .collect())
    }

    async fn set_album_saved(&self, _album_id: &str, _saved: bool) -> Result<()> {
        Err(anyhow!("saving albums is not supported on {}", self.profile.name))
    }

    async fn saved_artists(&self) -> Result<Vec<SavedArtist>> {
        Ok(self
            .client
            .list_artists(&self.profile, None)
            .await
            .map_err(|e| anyhow!("{e}"))?
            .into_iter()
            .map(map_artist_card)
            .collect())
    }

    async fn set_artist_saved(&self, _artist_id: &str, _saved: bool) -> Result<()> {
        Err(anyhow!("saving artists is not supported on {}", self.profile.name))
    }

    async fn album(&self, album_id: &str) -> Result<AlbumDetail> {
        let detail = self
            .client
            .get_album(&self.profile, album_id)
            .await
            .map_err(|e| anyhow!("{e}"))?;
        let tracks: Vec<Track> = detail.tracks.into_iter().map(map_track).collect();
        Ok(AlbumDetail {
            album: Album {
                id: ItemId::provider(detail.id),
                name: detail.title,
                artists: detail.subtitle,
                artist_refs: Vec::new(),
                cover_large: detail.cover_url.clone(),
                cover: detail.cover_url,
                release_type: ReleaseType::Album,
                year: detail.year.and_then(|y| y.parse().ok()).unwrap_or(0),
                track_count: tracks.len() as u32,
                release_date: None,
                label: String::new(),
                copyrights: Vec::new(),
                added_at: None,
            },
            tracks,
            release_at: None,
        })
    }

    async fn album_tracks(&self, album_id: &str) -> Result<Vec<Track>> {
        Ok(self
            .client
            .get_album(&self.profile, album_id)
            .await
            .map_err(|e| anyhow!("{e}"))?
            .tracks
            .into_iter()
            .map(map_track)
            .collect())
    }

    async fn playlist(&self, playlist_id: &str) -> Result<PlaylistDetail> {
        let tracks: Vec<Track> = self
            .client
            .get_playlist_tracks(&self.profile, playlist_id)
            .await
            .map_err(|e| anyhow!("{e}"))?
            .into_iter()
            .map(map_track)
            .collect();
        Ok(PlaylistDetail {
            playlist: Playlist {
                id: ItemId::provider(playlist_id),
                name: "Playlist".to_owned(),
                track_count: tracks.len() as u32,
                ..Playlist::default()
            },
            tracks,
            continuation: None,
        })
    }

    async fn playlist_tracks(&self, playlist_id: &str) -> Result<Vec<Track>> {
        Ok(self
            .client
            .get_playlist_tracks(&self.profile, playlist_id)
            .await
            .map_err(|e| anyhow!("{e}"))?
            .into_iter()
            .map(map_track)
            .collect())
    }

    async fn playlist_covers(&self, _playlist_id: &str, _wanted: usize) -> Result<Vec<String>> {
        Ok(Vec::new())
    }

    async fn search(&self, query: &str) -> Result<Vec<Track>> {
        Ok(self
            .client
            .search(&self.profile, query, 50)
            .await
            .map_err(|e| anyhow!("{e}"))?
            .tracks
            .into_iter()
            .map(map_track)
            .collect())
    }
}
