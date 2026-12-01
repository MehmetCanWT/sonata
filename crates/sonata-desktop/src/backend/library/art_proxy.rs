//! Self-hosted artwork caching proxy and thumbnail URL rewriting helpers for Desktop views.
//!
//! 1. **Proxy Detection**: `needs_backend_art_proxy` and `profile_needs_backend_art_proxy` identify
//!    cleartext or authenticated self-hosted artwork URLs that must bypass direct WebView loading.
//! 2. **Art Caching**: `cache_self_hosted_art_url` and `proxy_self_hosted_art_map` fetch bounded
//!    artwork payloads into the private desktop art cache via `ServerClient`.
//! 3. **Rewriting**: `rewrite_*_thumbs` and `collect_*_thumbs` swap remote URLs on tracks, cards,
//!    playlists, albums, and artist pages with cached local file paths.

use sonata_core::paths::CorePaths;
use sonata_core::providers::servers::{ServerClient, ServerKind, ServerProfile};
use sonata_core::providers::ytmusic::{AlbumDetail, ArtistPage, HomeCard};
use sonata_core::providers::{Playlist, Track};
use sonata_runtime::media;
use std::collections::{HashMap, HashSet};
use std::path::PathBuf;
use std::sync::Arc;
use tokio::sync::Semaphore;

const MAX_SELF_HOSTED_ART_BYTES: usize = 8 * 1024 * 1024;
const MAX_SELF_HOSTED_ART_BATCH: usize = 64;

pub(in crate::backend) fn needs_backend_art_proxy(url: &str) -> bool {
    let trimmed = url.trim();
    trimmed.starts_with("http://")
        || (trimmed.starts_with("https://") && trimmed.contains("/rest/getCoverArt.view"))
}

pub(in crate::backend) fn profile_needs_backend_art_proxy(
    profile: &ServerProfile,
    url: &str,
) -> bool {
    let trimmed = url.trim();
    needs_backend_art_proxy(trimmed)
        || (trimmed.starts_with("https://")
            && matches!(
                profile.kind,
                ServerKind::Jellyfin | ServerKind::Subsonic | ServerKind::WebDav
            ))
}

pub(in crate::backend) async fn cache_self_hosted_art_url(
    client: &ServerClient,
    profile: &ServerProfile,
    url: &str,
    paths: &CorePaths,
    cache_limit_bytes: u64,
) -> Option<((u8, u8, u8), PathBuf)> {
    let trimmed = url.trim();
    if trimmed.is_empty() {
        return None;
    }
    let cache_path = media::art_cache_path_in(paths, trimmed);
    if tokio::fs::try_exists(&cache_path).await.unwrap_or(false) {
        if let Some(ambient) = media::cached_art_ambient_rgb(cache_path.clone()).await {
            return Some((ambient, cache_path));
        }
    }
    let bytes = client
        .fetch_artwork_bytes(profile, trimmed, MAX_SELF_HOSTED_ART_BYTES)
        .await
        .ok()?;
    let (img, _png, path) = media::decode_and_cache_art_bytes(
        bytes,
        trimmed,
        paths,
        cache_limit_bytes.max(64 * 1024 * 1024),
    )
    .await?;
    Some((media::extract_ambient_rgb(&img), path))
}

pub(super) async fn proxy_self_hosted_art_map(
    client: &ServerClient,
    profile: &ServerProfile,
    urls: Vec<String>,
    paths: &CorePaths,
    cache_limit_bytes: u64,
) -> HashMap<String, String> {
    let mut seen = HashSet::new();
    let targets: Vec<String> = urls
        .into_iter()
        .filter(|u| profile_needs_backend_art_proxy(profile, u) && seen.insert(u.clone()))
        .take(MAX_SELF_HOSTED_ART_BATCH)
        .collect();
    if targets.is_empty() {
        return HashMap::new();
    }
    let sem = Arc::new(Semaphore::new(4));
    let mut handles = Vec::with_capacity(targets.len());
    for raw_url in targets {
        let sem = Arc::clone(&sem);
        let client = client.clone();
        let profile = profile.clone();
        let paths = paths.clone();
        handles.push(tokio::spawn(async move {
            let Ok(_permit) = sem.acquire().await else {
                return None;
            };
            let cache_path = media::art_cache_path_in(&paths, &raw_url);
            if tokio::fs::try_exists(&cache_path).await.unwrap_or(false) {
                return Some((raw_url, cache_path.to_string_lossy().into_owned()));
            }
            let bytes = client
                .fetch_artwork_bytes(&profile, &raw_url, MAX_SELF_HOSTED_ART_BYTES)
                .await
                .ok()?;
            let (_img, _png, saved) = media::decode_and_cache_art_bytes(
                bytes,
                &raw_url,
                &paths,
                cache_limit_bytes.max(64 * 1024 * 1024),
            )
            .await?;
            Some((raw_url, saved.to_string_lossy().into_owned()))
        }));
    }
    let mut mapped = HashMap::new();
    for handle in handles {
        if let Ok(Some((raw, local))) = handle.await {
            mapped.insert(raw, local);
        }
    }
    mapped
}

fn rewrite_url_opt_for_profile(
    url: &mut Option<String>,
    map: &HashMap<String, String>,
    profile: &ServerProfile,
) {
    if let Some(ref cur) = *url {
        if let Some(local) = map.get(cur) {
            *url = Some(local.clone());
        } else if profile_needs_backend_art_proxy(profile, cur) {
            *url = None;
        }
    }
}

pub(super) fn rewrite_cards_thumbs(
    cards: &mut [HomeCard],
    map: &HashMap<String, String>,
    profile: &ServerProfile,
) {
    for card in cards {
        rewrite_url_opt_for_profile(&mut card.thumbnail_url, map, profile);
        if let Some(ref mut track) = card.track {
            if let Some(ref cur) = track.thumbnail_url {
                if let Some(local) = map.get(cur) {
                    track.thumbnail_url = Some(local.clone());
                }
            }
        }
    }
}

pub(super) fn rewrite_playlists_thumbs(
    playlists: &mut [Playlist],
    map: &HashMap<String, String>,
    profile: &ServerProfile,
) {
    for pl in playlists {
        rewrite_url_opt_for_profile(&mut pl.thumbnail_url, map, profile);
    }
}

pub(super) fn rewrite_tracks_thumbs(tracks: &mut [Track], map: &HashMap<String, String>) {
    for track in tracks {
        if let Some(ref cur) = track.thumbnail_url {
            if let Some(local) = map.get(cur) {
                track.thumbnail_url = Some(local.clone());
            }
        }
    }
}

pub(super) fn rewrite_artist_thumbs(
    artist: &mut ArtistPage,
    map: &HashMap<String, String>,
    profile: &ServerProfile,
) {
    rewrite_url_opt_for_profile(&mut artist.thumbnail_url, map, profile);
    if let Some(ref mut latest) = artist.latest_release {
        rewrite_url_opt_for_profile(&mut latest.thumbnail_url, map, profile);
    }
    rewrite_cards_thumbs(&mut artist.releases, map, profile);
    rewrite_cards_thumbs(&mut artist.related_artists, map, profile);
    rewrite_tracks_thumbs(&mut artist.popular_tracks, map);
}

pub(super) fn collect_artist_thumbs(artist: &ArtistPage, out: &mut Vec<String>) {
    if let Some(ref u) = artist.thumbnail_url {
        out.push(u.clone());
    }
    if let Some(ref latest) = artist.latest_release {
        if let Some(ref u) = latest.thumbnail_url {
            out.push(u.clone());
        }
    }
    for card in &artist.releases {
        if let Some(ref u) = card.thumbnail_url {
            out.push(u.clone());
        }
    }
    for card in &artist.related_artists {
        if let Some(ref u) = card.thumbnail_url {
            out.push(u.clone());
        }
    }
    for track in &artist.popular_tracks {
        if let Some(ref u) = track.thumbnail_url {
            out.push(u.clone());
        }
    }
}

pub(super) fn collect_cards_thumbs(cards: &[HomeCard], out: &mut Vec<String>) {
    for card in cards {
        if let Some(ref u) = card.thumbnail_url {
            out.push(u.clone());
        }
        if let Some(ref track) = card.track {
            if let Some(ref u) = track.thumbnail_url {
                out.push(u.clone());
            }
        }
    }
}

pub(super) fn rewrite_album_thumbs(
    album: &mut AlbumDetail,
    map: &HashMap<String, String>,
    profile: &ServerProfile,
) {
    rewrite_url_opt_for_profile(&mut album.cover_url, map, profile);
    rewrite_tracks_thumbs(&mut album.tracks, map);
    rewrite_cards_thumbs(&mut album.other_versions, map, profile);
}

#[cfg(test)]
mod tests {
    use super::{profile_needs_backend_art_proxy, rewrite_tracks_thumbs};
    use sonata_core::providers::servers::{encode_server_item_id, ServerKind, ServerProfile};
    use sonata_core::providers::{ProviderSource, Track};
    use std::collections::HashMap;

    #[test]
    fn profile_needs_backend_art_proxy_covers_https_self_hosted_and_preserves_track_urls() {
        let jf = ServerProfile::new("jf-1", "JF", ServerKind::Jellyfin, "https://jf.example");
        let wd = ServerProfile::new("wd-1", "WD", ServerKind::WebDav, "https://dav.example");
        let smb = ServerProfile::new("smb-1", "SMB", ServerKind::Smb, "smb://nas/music");

        assert!(profile_needs_backend_art_proxy(
            &jf,
            "https://jf.example/Items/1/Images/Primary"
        ));
        assert!(profile_needs_backend_art_proxy(
            &wd,
            "https://dav.example/Album/cover.jpg"
        ));
        assert!(profile_needs_backend_art_proxy(
            &smb,
            "http://nas.local/cover.jpg"
        ));
        assert!(!profile_needs_backend_art_proxy(
            &jf,
            "/tmp/sonata/art/cached.png"
        ));
        assert!(!profile_needs_backend_art_proxy(
            &smb,
            "https://public.example/cover.jpg"
        ));

        let mut tracks = vec![
            Track {
                id: encode_server_item_id(ServerKind::Jellyfin, "jf-1", "1"),
                title: "First".to_string(),
                artist: "Test Artist".to_string(),
                album: String::new(),
                album_id: None,
                duration_secs: None,
                thumbnail_url: Some("https://jf.example/Items/1/Images/Primary".to_string()),
                source: ProviderSource::YouTubeMusic,
                audio_badge: None,
                set_video_id: None,
                liked: false,
                is_explicit: false,
            },
            Track {
                id: encode_server_item_id(ServerKind::Jellyfin, "jf-1", "65"),
                title: "Past64".to_string(),
                artist: "Test Artist".to_string(),
                album: String::new(),
                album_id: None,
                duration_secs: None,
                thumbnail_url: Some("https://jf.example/Items/65/Images/Primary".to_string()),
                source: ProviderSource::YouTubeMusic,
                audio_badge: None,
                set_video_id: None,
                liked: false,
                is_explicit: false,
            },
        ];
        let mut map = HashMap::new();
        map.insert(
            "https://jf.example/Items/1/Images/Primary".to_string(),
            "/cache/art/1.png".to_string(),
        );
        rewrite_tracks_thumbs(&mut tracks, &map);
        assert_eq!(tracks[0].thumbnail_url.as_deref(), Some("/cache/art/1.png"));
        assert_eq!(
            tracks[1].thumbnail_url.as_deref(),
            Some("https://jf.example/Items/65/Images/Primary")
        );
    }
}
