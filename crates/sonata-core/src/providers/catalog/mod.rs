//! Provider-agnostic catalog DTOs, capability flags, active-provider persistence, and `CatalogSession`.
//!
//! Shared by YouTube Music, Tidal, Qobuz, Deezer, and the Android/Desktop/TUI bridges so every
//! client screen consumes one unified catalog model without cross-provider leakage.

mod adapter;
mod session;

pub use adapter::{BoxFuture, CatalogProviderAdapter};
pub use session::{provider_from_catalog_id, CatalogAdapters, CatalogSession};

use crate::auth::write_private_file_atomic;
use crate::paths::CorePaths;
use crate::providers::{CatalogProvider, Track};
use serde::{Deserialize, Serialize};
use std::fs;

/// Unified signed-in user profile across streaming catalog providers.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct AccountProfile {
    pub name: String,
    pub email: Option<String>,
    pub handle: Option<String>,
    pub avatar_url: Option<String>,
}

/// Kind of editorial or catalog card rendered on Home, Explore, Radio, and Artist pages.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum HomeCardKind {
    Playlist,
    Album,
    Artist,
    Song,
    Video,
    Mood,
}

/// A single card inside a horizontal shelf or grid.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct HomeCard {
    pub kind: HomeCardKind,
    pub id: String,
    pub title: String,
    pub subtitle: String,
    pub thumbnail_url: Option<String>,
    pub track: Option<Track>,
}

/// A titled section of tracks and/or editorial cards on Home, Explore, or Radio screens.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct HomeShelf {
    pub title: String,
    pub tracks: Vec<Track>,
    pub cards: Vec<HomeCard>,
}

/// Filter pill displayed above the Home feed (e.g., Energize, Relax, Focus, Jazz, Hi-Res).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct MoodChip {
    pub label: String,
    pub params: String,
}

/// Genre or mood category tile displayed on Home / All Moods.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct MoodCategoryTile {
    pub title: String,
    pub browse_id: String,
    pub params: String,
    pub accent_rgb: (u8, u8, u8),
    #[serde(default)]
    pub thumbnail_url: Option<String>,
}

/// Backfills missing `thumbnail_url` fields on mood/genre tiles using real album, playlist,
/// or track cover URLs already fetched from the same provider's shelves.
pub fn fill_mood_thumbnails_from_shelves(moods: &mut [MoodCategoryTile], shelves: &[HomeShelf]) {
    let mut pool: Vec<(String, String)> = Vec::new();
    let mut seen_urls = std::collections::HashSet::new();
    for shelf in shelves {
        let shelf_lower = shelf.title.to_lowercase();
        for card in &shelf.cards {
            if let Some(url) = card
                .thumbnail_url
                .as_deref()
                .map(str::trim)
                .filter(|u| !u.is_empty())
            {
                if seen_urls.insert(url.to_string()) {
                    let haystack = format!(
                        "{} {} {}",
                        shelf_lower,
                        card.title.to_lowercase(),
                        card.subtitle.to_lowercase()
                    );
                    pool.push((haystack, url.to_string()));
                }
            }
        }
        for track in &shelf.tracks {
            if let Some(url) = track
                .thumbnail_url
                .as_deref()
                .map(str::trim)
                .filter(|u| !u.is_empty())
            {
                if seen_urls.insert(url.to_string()) {
                    let haystack = format!(
                        "{} {} {} {}",
                        shelf_lower,
                        track.title.to_lowercase(),
                        track.artist.to_lowercase(),
                        track.album.to_lowercase()
                    );
                    pool.push((haystack, url.to_string()));
                }
            }
        }
    }
    if pool.is_empty() {
        return;
    }
    let mut used = std::collections::HashSet::new();
    for mood in moods.iter() {
        if let Some(ref url) = mood.thumbnail_url {
            used.insert(url.clone());
        }
    }
    let mut cursor = 0usize;
    for mood in moods.iter_mut() {
        if mood
            .thumbnail_url
            .as_deref()
            .is_some_and(|u| !u.trim().is_empty())
        {
            continue;
        }
        let tokens: Vec<String> = mood
            .title
            .to_lowercase()
            .split(|c: char| !c.is_alphanumeric())
            .filter(|w| w.chars().count() >= 3)
            .map(str::to_string)
            .collect();
        let matched = if !tokens.is_empty() {
            pool.iter()
                .find(|(hay, url)| !used.contains(url) && tokens.iter().any(|t| hay.contains(t)))
                .or_else(|| {
                    pool.iter()
                        .find(|(hay, _)| tokens.iter().any(|t| hay.contains(t)))
                })
                .map(|(_, url)| url.clone())
        } else {
            None
        };
        let chosen = matched.or_else(|| {
            for offset in 0..pool.len() {
                let idx = (cursor + offset) % pool.len();
                let url = &pool[idx].1;
                if !used.contains(url) {
                    cursor = (idx + 1) % pool.len();
                    return Some(url.clone());
                }
            }
            let url = pool[cursor % pool.len()].1.clone();
            cursor = (cursor + 1) % pool.len();
            Some(url)
        });
        if let Some(url) = chosen {
            used.insert(url.clone());
            mood.thumbnail_url = Some(url);
        }
    }
}

/// Combined Explore screen payload: curated shelves plus genre/mood tiles.
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct ExploreFeed {
    pub shelves: Vec<HomeShelf>,
    pub moods: Vec<MoodCategoryTile>,
}

/// Full artist profile page across providers.
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct ArtistPage {
    pub id: String,
    pub channel_id: Option<String>,
    pub is_subscribed: bool,
    pub name: String,
    pub subtitle: String,
    pub description: Option<String>,
    pub subscribers: Option<String>,
    pub monthly_listeners: Option<String>,
    pub thumbnail_url: Option<String>,
    pub shuffle_playlist_id: Option<String>,
    pub radio_playlist_id: Option<String>,
    pub latest_release: Option<HomeCard>,
    pub popular_tracks: Vec<Track>,
    pub releases: Vec<HomeCard>,
    pub related_artists: Vec<HomeCard>,
}

/// Feature capability matrix for the currently active catalog provider.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub struct ProviderCapabilities {
    pub supports_music_video: bool,
    pub supports_remote_history: bool,
    pub supports_dislikes: bool,
    pub supports_playlist_cover_upload: bool,
    pub supports_explicit_switch: bool,
    pub supports_mood_chips: bool,
    pub supports_radio_mixes: bool,
}

impl ProviderCapabilities {
    pub fn for_provider(provider: CatalogProvider) -> Self {
        match provider {
            CatalogProvider::YouTubeMusic => Self {
                supports_music_video: true,
                supports_remote_history: true,
                supports_dislikes: true,
                supports_playlist_cover_upload: true,
                supports_explicit_switch: true,
                supports_mood_chips: true,
                supports_radio_mixes: true,
            },
            CatalogProvider::Tidal => Self {
                supports_music_video: false,
                supports_remote_history: false,
                supports_dislikes: false,
                supports_playlist_cover_upload: false,
                supports_explicit_switch: false,
                supports_mood_chips: true,
                supports_radio_mixes: true,
            },
            CatalogProvider::Qobuz => Self {
                supports_music_video: false,
                supports_remote_history: false,
                supports_dislikes: false,
                supports_playlist_cover_upload: false,
                supports_explicit_switch: false,
                supports_mood_chips: true,
                supports_radio_mixes: true,
            },
            CatalogProvider::Deezer => Self {
                supports_music_video: false,
                supports_remote_history: true,
                supports_dislikes: false,
                supports_playlist_cover_upload: false,
                supports_explicit_switch: false,
                supports_mood_chips: true,
                supports_radio_mixes: true,
            },
        }
    }
}

/// Connection and profile summary for a single native catalog provider.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ProviderAccountStatus {
    pub provider: CatalogProvider,
    pub signed_in: bool,
    pub profile: Option<AccountProfile>,
}

/// Snapshot of the currently active catalog provider and all native provider accounts.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ActiveProviderState {
    pub active_provider: CatalogProvider,
    pub capabilities: ProviderCapabilities,
    pub accounts: Vec<ProviderAccountStatus>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
struct PersistedActiveProvider {
    active_provider: CatalogProvider,
}

/// Private (`0o600`) atomic persistence for the user's selected primary catalog provider.
pub struct ActiveProviderStore;

impl ActiveProviderStore {
    pub fn load(paths: &CorePaths) -> CatalogProvider {
        let path = paths.active_provider_path();
        let Ok(bytes) = fs::read(path) else {
            return CatalogProvider::YouTubeMusic;
        };
        serde_json::from_slice::<PersistedActiveProvider>(&bytes)
            .map(|p| p.active_provider)
            .unwrap_or(CatalogProvider::YouTubeMusic)
    }

    pub fn save(paths: &CorePaths, provider: CatalogProvider) -> std::io::Result<()> {
        let payload = serde_json::to_vec(&PersistedActiveProvider {
            active_provider: provider,
        })
        .map_err(std::io::Error::other)?;
        write_private_file_atomic(&paths.active_provider_path(), &payload)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::{SystemTime, UNIX_EPOCH};

    #[test]
    fn provider_capabilities_isolate_ytm_only_features() {
        let ytm = ProviderCapabilities::for_provider(CatalogProvider::YouTubeMusic);
        assert!(ytm.supports_music_video);
        assert!(ytm.supports_remote_history);
        assert!(ytm.supports_playlist_cover_upload);

        for provider in [CatalogProvider::Tidal, CatalogProvider::Qobuz] {
            let caps = ProviderCapabilities::for_provider(provider);
            assert!(!caps.supports_music_video);
            assert!(!caps.supports_remote_history);
            assert!(!caps.supports_playlist_cover_upload);
            assert!(caps.supports_mood_chips);
            assert!(caps.supports_radio_mixes);
        }
        let deezer = ProviderCapabilities::for_provider(CatalogProvider::Deezer);
        assert!(!deezer.supports_music_video);
        assert!(deezer.supports_remote_history);
        assert!(deezer.supports_mood_chips);
        assert!(deezer.supports_radio_mixes);
    }

    #[test]
    fn active_provider_store_persists_and_reloads_atomically() {
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let root = std::env::temp_dir().join(format!("sonata_active_provider_test_{nanos}"));
        let paths = CorePaths::for_app_roots(root.join("cfg"), root.join("cache"));

        assert_eq!(
            ActiveProviderStore::load(&paths),
            CatalogProvider::YouTubeMusic
        );
        ActiveProviderStore::save(&paths, CatalogProvider::Tidal).expect("save tidal");
        assert_eq!(ActiveProviderStore::load(&paths), CatalogProvider::Tidal);
        ActiveProviderStore::save(&paths, CatalogProvider::Qobuz).expect("save qobuz");
        assert_eq!(ActiveProviderStore::load(&paths), CatalogProvider::Qobuz);

        let _ = fs::remove_dir_all(&root);
    }
}
