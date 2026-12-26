use std::collections::HashMap;
use std::sync::Arc;

use artwork::{ArtworkQuery, ArtworkSearch};
use gpui::{Context, Entity, RenderImage, Task};
use image::{Delay, Frame, RgbaImage};
use music::{CoverSize, ItemId, MusicApi, Track, TrackId};
use sonata_core::paths::CorePaths;

use crate::{Io, Playback, Session, SessionEvent, Shelf, join};

/// How many albums' artwork is remembered. Past this an album's art is only loaded again when
/// one of its tracks plays.
const KEPT_ALBUMS: usize = 256;

/// Returns `true` when `raw` looks like a usable artwork URL rather than an empty value,
/// sentinel string, or known placeholder (such as Deezer's empty-hash cover).
pub fn is_usable_cover_url(raw: &str) -> bool {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return false;
    }
    let lower = trimmed.to_ascii_lowercase();
    if matches!(
        lower.as_str(),
        "none" | "null" | "n/a" | "undefined" | "about:blank"
    ) {
        return false;
    }
    if lower.contains("d41d8cd98f00b204e9800998ecf8427e") || lower.contains("/images/cover//") {
        return false;
    }
    lower.starts_with("http://")
        || lower.starts_with("https://")
        || lower.starts_with("file://")
        || lower.starts_with("asset://")
}

/// The artwork of one album: the large cover, and the full-resolution one when the provider
/// serves something bigger.
#[derive(Clone)]
struct Art {
    large: String,
    full: Option<String>,
}

/// The large and full-resolution artwork of the shown track, for the surfaces that draw it
/// bigger than a list thumbnail. It follows the track's own art whenever the provider can size
/// it up, falls back to public cover catalogs (Deezer -> iTunes -> MusicBrainz/CAA) when missing,
/// and lazily resolves Apple Music animated album artwork for fullscreen display.
pub struct Cover {
    session: Entity<Session>,
    playback: Entity<Playback>,
    paths: CorePaths,
    http: reqwest::Client,
    artwork_search: ArtworkSearch,
    track_id: Option<TrackId>,
    album: Option<ItemId>,
    thumbnail: Option<Arc<str>>,
    large: Option<String>,
    full: Option<String>,
    fallback: Option<(TrackId, String)>,
    motion: Option<(TrackId, Arc<RenderImage>)>,
    motion_attempted: Option<TrackId>,
    cache: HashMap<ItemId, Art>,
    io: Io,
    task: Option<Task<()>>,
    fallback_task: Option<Task<()>>,
    motion_task: Option<Task<()>>,
}

impl Cover {
    pub fn new(
        session: Entity<Session>,
        playback: Entity<Playback>,
        paths: CorePaths,
        io: Io,
        cx: &mut Context<Self>,
    ) -> Self {
        cx.observe(&playback, |this, _, cx| this.follow(cx))
            .detach();
        cx.subscribe(&session, |this, _, event, cx| match event {
            SessionEvent::SignedOut => this.forget(cx),
            SessionEvent::SignedIn | SessionEvent::Reconnected => {
                if this.motion.is_none() {
                    this.motion_attempted = None;
                }
                this.follow(cx);
            }
            SessionEvent::WentOffline | SessionEvent::LocalChanged => {}
        })
        .detach();
        let this = cx.weak_entity();
        cx.defer(move |cx| {
            this.update(cx, |this, cx| this.follow(cx)).ok();
        });

        Self {
            session,
            playback,
            paths,
            http: reqwest::Client::builder()
                .timeout(std::time::Duration::from_secs(12))
                .build()
                .unwrap_or_default(),
            artwork_search: ArtworkSearch::new(),
            track_id: None,
            album: None,
            thumbnail: None,
            large: None,
            full: None,
            fallback: None,
            motion: None,
            motion_attempted: None,
            cache: HashMap::new(),
            io,
            task: None,
            fallback_task: None,
            motion_task: None,
        }
    }

    pub fn large(&self) -> Option<&str> {
        self.large.as_deref()
    }

    /// Returns the large artwork only when it belongs to `album`.
    pub fn large_for(&self, album: &ItemId) -> Option<&str> {
        self.large
            .as_deref()
            .filter(|_| self.album.as_ref() == Some(album))
    }

    /// The full-resolution artwork for a cover that fills the screen, only when it belongs to
    /// `album` and the provider serves something bigger than the large one.
    pub fn full_for(&self, album: &ItemId) -> Option<&str> {
        self.full
            .as_deref()
            .filter(|_| self.album.as_ref() == Some(album))
    }

    /// Returns a public-catalog fallback cover URL resolved for `track_id` when the platform
    /// track omitted artwork or served a placeholder.
    pub fn fallback_for(&self, track_id: &TrackId) -> Option<&str> {
        self.fallback
            .as_ref()
            .filter(|(id, _)| id == track_id)
            .map(|(_, url)| url.as_str())
    }

    /// Returns decoded Apple Music / Tidal animated artwork frames for `track_id` when ready.
    pub fn motion_for(&self, track_id: &TrackId) -> Option<Arc<RenderImage>> {
        self.motion
            .as_ref()
            .filter(|(id, _)| id == track_id)
            .map(|(_, img)| img.clone())
    }

    fn forget(&mut self, cx: &mut Context<Self>) {
        self.task = None;
        self.fallback_task = None;
        self.motion_task = None;
        self.track_id = None;
        self.album = None;
        self.thumbnail = None;
        self.large = None;
        self.full = None;
        self.fallback = None;
        if let Some((_, old)) = self.motion.take() {
            cx.drop_image(old, None);
        }
        self.motion_attempted = None;
        self.cache.clear();
        cx.notify();
    }

    /// Follows the shown track. Both covers come straight from the track's thumbnail when the
    /// provider can size it up, and the album's art is loaded only when it cannot. Missing covers
    /// trigger public catalog fallback search (Deezer -> iTunes -> MusicBrainz/CAA), and online
    /// tracks lazily resolve Apple Music animated artwork.
    fn follow(&mut self, cx: &mut Context<Self>) {
        let shown = self.playback.read(cx).shown_track(cx);
        let (track_id, album, thumbnail) = match &shown {
            Some(track) => (
                track.id.clone(),
                track.album_id.clone(),
                track
                    .cover
                    .clone()
                    .filter(|url| is_usable_cover_url(url.as_ref())),
            ),
            None => (None, None, None),
        };
        if track_id == self.track_id && album == self.album && thumbnail == self.thumbnail {
            self.ensure_motion_loaded(shown.as_ref(), cx);
            return;
        }
        let track_changed = track_id != self.track_id;
        self.track_id = track_id;
        let client = album.as_ref().and_then(|id| self.client(id, cx));
        let derive = |size| client.as_ref()?.cover_at(thumbnail.as_deref()?, size);
        let (large, full) = (derive(CoverSize::Large), derive(CoverSize::Full));
        self.thumbnail = thumbnail.clone();
        if album != self.album {
            self.task = None;
            self.album = album.clone();
        }
        if track_changed {
            self.fallback_task = None;
            self.motion_task = None;
            self.fallback = None;
            if let Some((_, old)) = self.motion.take() {
                cx.drop_image(old, None);
            }
            self.motion_attempted = None;
        }

        let cached = album.as_ref().and_then(|id| self.cache.get(id)).cloned();
        self.large = large.or_else(|| cached.as_ref().map(|art| art.large.clone()));
        self.full = full.or_else(|| cached.and_then(|art| art.full));
        cx.notify();

        if let Some(track) = shown.as_ref()
            && track_changed
            && self.large.is_none()
            && (thumbnail.is_none() || self.fallback.is_none())
        {
            self.load_fallback(track, cx);
        }
        self.ensure_motion_loaded(shown.as_ref(), cx);

        let Some(id) = album else {
            return;
        };
        if self.large.is_some() || self.task.is_some() {
            return;
        }
        self.load(id, cx);
    }

    fn ensure_motion_loaded(&mut self, shown: Option<&Track>, cx: &mut Context<Self>) {
        if let Some(track) = shown
            && let Some(track_id) = track.id.as_ref()
            && self.motion.is_none()
            && self.motion_task.is_none()
            && self.motion_attempted.as_ref() != Some(track_id)
            && !track.artists.trim().is_empty()
            && !track.name.trim().is_empty()
        {
            self.motion_attempted = Some(track_id.clone());
            self.load_motion(track, crate::Network::offline(cx), cx);
        }
    }

    fn load_fallback(&mut self, track: &Track, cx: &mut Context<Self>) {
        let Some(track_id) = track.id.clone() else {
            return;
        };
        let Some(query) = ArtworkQuery::for_track(track) else {
            return;
        };
        let search = self.artwork_search.clone();
        let wanted_id = track_id;
        let io = self.io.clone();
        self.fallback_task = Some(cx.spawn(async move |this, cx| {
            let found = join(io.spawn(async move { search.find(&query).await })).await;
            this.update(cx, |this, cx| {
                this.fallback_task = None;
                if this.track_id.as_ref() != Some(&wanted_id) {
                    return;
                }
                if let Ok(Some(url)) = found
                    && is_usable_cover_url(&url)
                {
                    this.fallback = Some((wanted_id, url));
                    cx.notify();
                }
            })
            .ok();
        }));
    }

    fn load_motion(&mut self, track: &Track, cache_only: bool, cx: &mut Context<Self>) {
        let Some(track_id) = track.id.clone() else {
            return;
        };
        let core_track = sonata_core::providers::Track {
            id: track_id.to_string(),
            title: track.name.clone(),
            artist: track.artists.to_string(),
            album: track.album.to_string(),
            duration_secs: (track.duration.as_secs() > 0).then_some(track.duration.as_secs()),
            source: sonata_core::providers::ProviderSource::YouTubeMusic,
            thumbnail_url: track.cover.as_deref().map(str::to_owned),
            audio_badge: None,
            liked: false,
            set_video_id: None,
            album_id: None,
            is_explicit: track.explicit,
        };
        let http = self.http.clone();
        let paths = self.paths.clone();
        let io = self.io.clone();
        let wanted_id = track_id;
        self.motion_task = Some(cx.spawn(async move |this, cx| {
            let decoded = join(io.spawn(async move {
                if cache_only {
                    let cache_path = paths.art_cache_dir().join(format!(
                        "motion_{}.mp4",
                        sonata_core::media::motion_cache_key_hex(&core_track)
                    ));
                    if !cache_path.is_file() {
                        return Ok(None);
                    }
                }
                let Some((_, motion)) =
                    sonata_runtime::media::motion::resolve_motion_cover_with_path(
                        &http,
                        &core_track,
                        &paths,
                        true,
                        480,
                        12.0,
                        72,
                    )
                    .await
                else {
                    return Ok(None);
                };
                let frame_ms = (1000.0 / motion.fps.clamp(4.0, 30.0)).round() as u32;
                let delay = Delay::from_numer_denom_ms(frame_ms.max(33), 1);
                let mut frames = Vec::with_capacity(motion.frames_rgba.len());
                for mut rgba in motion.frames_rgba {
                    if rgba.len() != (motion.width as usize) * (motion.height as usize) * 4 {
                        continue;
                    }
                    // GPUI RenderImage expects BGRA byte order.
                    for pixel in rgba.as_chunks_mut::<4>().0 {
                        pixel.swap(0, 2);
                    }
                    if let Some(buf) = RgbaImage::from_raw(motion.width, motion.height, rgba) {
                        frames.push(Frame::from_parts(buf, 0, 0, delay));
                    }
                }
                Ok((!frames.is_empty()).then(|| Arc::new(RenderImage::new(frames))))
            }))
            .await;

            this.update(cx, |this, cx| {
                this.motion_task = None;
                if this.track_id.as_ref() != Some(&wanted_id) {
                    return;
                }
                if let Ok(Some(image)) = decoded {
                    if let Some((_, old)) = this.motion.take() {
                        cx.drop_image(old, None);
                    }
                    this.motion = Some((wanted_id, image));
                    cx.notify();
                }
            })
            .ok();
        }));
    }

    fn load(&mut self, id: ItemId, cx: &mut Context<Self>) {
        let Some(client) = self.client(&id, cx) else {
            return;
        };

        let io = self.io.clone();
        let wanted = id.clone();
        self.task = Some(cx.spawn(async move |this, cx| {
            let found = join(io.spawn(async move {
                let large = client.album(wanted.as_str()).await?.album.cover_large;
                let full = large
                    .as_deref()
                    .and_then(|cover| client.cover_at(cover, CoverSize::Full));
                anyhow::Ok(large.map(|large| Art { large, full }))
            }))
            .await;

            this.update(cx, |this, cx| {
                this.task = None;
                match found {
                    Ok(Some(art)) => {
                        if this.cache.len() >= KEPT_ALBUMS && !this.cache.contains_key(&id) {
                            let evicted = this.cache.keys().next().cloned();
                            if let Some(evicted) = evicted {
                                this.cache.remove(&evicted);
                            }
                        }
                        this.cache.insert(id.clone(), art.clone());
                        if this.album.as_ref() == Some(&id) && this.large.is_none() {
                            this.large = Some(art.large);
                            let kept = this.full.take();
                            this.full = art.full.or(kept);
                            cx.notify();
                        }
                    }
                    Ok(None) => {
                        if this.album.as_ref() == Some(&id)
                            && this.large.is_none()
                            && this.fallback.is_none()
                            && this.fallback_task.is_none()
                            && let Some(track) = this.playback.read(cx).shown_track(cx)
                        {
                            this.load_fallback(&track, cx);
                        }
                    }
                    Err(error) => {
                        log::warn!("cover: cannot load {id}: {error:#}");
                        crate::noted(&error, cx);
                    }
                }
            })
            .ok();
        }));
    }

    /// The client that serves album `id`: the local library for a music folder album, the
    /// signed-in provider otherwise.
    fn client(&self, id: &ItemId, cx: &Context<Self>) -> Option<Arc<dyn MusicApi>> {
        self.session.read(cx).client_of(Shelf::of(id))
    }
}

#[cfg(test)]
mod tests {
    use super::is_usable_cover_url;

    #[test]
    fn rejects_none_cover() {
        for bad in [
            "",
            "   ",
            "none",
            "NONE",
            " null ",
            "n/a",
            "N/A",
            "undefined",
            "about:blank",
            "https://e-cdns-images.dzcdn.net/images/cover/d41d8cd98f00b204e9800998ecf8427e/500x500-000000-80-0-0.jpg",
            "https://e-cdns-images.dzcdn.net/images/cover/D41D8CD98F00B204E9800998ECF8427E/500x500.jpg",
            "https://e-cdns-images.dzcdn.net/images/cover//500x500.jpg",
            "/images/cover.jpg",
            "ftp://example.com/cover.jpg",
            "data:image/png;base64,abc",
        ] {
            assert!(!is_usable_cover_url(bad), "expected reject for {bad:?}");
        }
        for good in [
            "https://e-cdns-images.dzcdn.net/images/cover/abc123/500x500.jpg",
            "http://example.com/art.png",
            "file:///home/user/cover.jpg",
            "asset://mixes/mix_cover_on_repeat_tr.webp",
            "  https://i.ytimg.com/vi/abc/hqdefault.jpg  ",
        ] {
            assert!(is_usable_cover_url(good), "expected accept for {good:?}");
        }
    }
}
