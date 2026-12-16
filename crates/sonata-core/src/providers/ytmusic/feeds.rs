//! YouTube Music discovery feeds, library browsing, artist pages, and album details.
//!
//! 1. **Library & Playlists**: signed-in library playlists, albums, artists, and progressive track pagination.
//! 2. **Home, Explore & Mixes**: home shelves with mood chips, explore charts, mood categories, and radio mixes.
//! 3. **Artist & Album Pages**: artist channel resolution/pages/banners and album browse resolution/details.
//! 4. **Classification Helpers**: primary artist query normalization and playlist/mix ID classifiers.

use super::browse::{
    parse_artist_banner_url_json, parse_cards_tree_json, parse_mood_chips_json,
    parse_mood_tiles_json, MoodCategoryTile, MoodChip,
};
use super::parsers::{
    apply_collection_backfill, collect_playlists, collect_tracks, extract_search_album_browse_id,
    extract_search_artist_browse_id, find_artist_songs_endpoint, find_collection_header,
    find_home_continuation, find_radio_continuation, find_shelf_continuation,
    is_excluded_shelf_title, merge_home_shelves, parse_artist_page_json, parse_home_shelves_json,
    CollectionHeader,
};
use super::{
    insert_bounded_id_cache, insert_bounded_playlist_cache, parse_album_detail_json, AlbumDetail,
    ArtistPage, HomeCard, HomeCardKind, HomeShelf, YtMusicClient,
};
use crate::providers::{Playlist, ProviderSource, Track};
use anyhow::{anyhow, Result};
use regex::Regex;
use serde_json::json;
use std::sync::OnceLock;
use std::time::{Duration, Instant};

impl YtMusicClient {
    pub async fn fetch_library_playlists(&self) -> Result<Vec<Playlist>> {
        if !self.is_authenticated() {
            return Ok(Vec::new());
        }

        let mut playlists = vec![Playlist {
            id: "VLLM".to_string(),
            name: "Liked Music".to_string(),
            source: ProviderSource::YouTubeMusic,
            track_count: None,
            thumbnail_url: None,
            is_owned: false,
        }];

        let mut body = self.base_context().await;
        body["browseId"] = json!("FEmusic_liked_playlists");
        let data = self.post("browse", body).await?;
        collect_playlists(&data, &mut playlists);

        let mut cont = find_shelf_continuation(&data).or_else(|| find_home_continuation(&data));
        for _ in 0..8 {
            let Some(token) = cont.take() else { break };
            let mut next_body = self.base_context().await;
            next_body["continuation"] = json!(token);
            let Ok(page) = self.post("browse", next_body).await else {
                break;
            };
            let before = playlists.len();
            collect_playlists(&page, &mut playlists);
            let next_cont =
                find_shelf_continuation(&page).or_else(|| find_home_continuation(&page));
            if next_cont.as_deref() == Some(token.as_str()) || playlists.len() == before {
                break;
            }
            cont = next_cont;
        }

        if playlists.len() <= 1 {
            let mut landing_body = self.base_context().await;
            landing_body["browseId"] = json!("FEmusic_library_landing");
            if let Ok(landing) = self.post("browse", landing_body).await {
                collect_playlists(&landing, &mut playlists);
            }
        }

        // Deduplicate preserving order
        let mut seen = std::collections::HashSet::new();
        playlists.retain(|p| seen.insert(p.id.clone()));
        Ok(playlists)
    }

    pub async fn fetch_playlist_tracks_progressive<F>(
        &self,
        browse_or_id: &str,
        mut on_batch: F,
    ) -> Result<()>
    where
        F: FnMut(Vec<Track>, bool) + Send,
    {
        let browse_id = if browse_or_id.starts_with("VL")
            || browse_or_id.starts_with("FE")
            || browse_or_id.starts_with("MPRE")
        {
            browse_or_id.to_string()
        } else {
            format!("VL{browse_or_id}")
        };

        {
            let guard = self.playlist_cache.lock().await;
            if let Some((at, cached)) = guard.get(&browse_id) {
                if at.elapsed() < Duration::from_secs(10 * 60) {
                    on_batch(cached.clone(), true);
                    return Ok(());
                }
            }
        }

        let mut body = self.base_context().await;
        body["browseId"] = json!(browse_id);
        let browse_res = self.post("browse", body).await;
        let browse_succeeded = Self::is_valid_browse_response(&browse_res);

        let mut header = CollectionHeader::default();
        let mut page1 = Vec::new();
        let mut cont = None;

        if let Ok(data) = browse_res {
            header = find_collection_header(&data);
            collect_tracks(&data, &mut page1);
            cont = find_shelf_continuation(&data);
        }

        // Personal mixes / radio playlists (e.g. RDTMAK*, RDAMVM*, RDCLAK*, OLAK*) often
        // resolve via the `next` watch-playlist endpoint rather than `browse`.
        let mut used_next_endpoint = false;
        if page1.is_empty() {
            let raw_playlist_id = browse_id.strip_prefix("VL").unwrap_or(&browse_id);
            let mut next_body = self.base_context().await;
            next_body["playlistId"] = json!(raw_playlist_id);
            next_body["isAudioOnly"] = json!(true);
            next_body["enablePersistentPlaylistPanel"] = json!(true);
            next_body["tunerSettingValue"] = json!("AUTOMIX_SETTING_NORMAL");
            if let Ok(next_data) = self.post("next", next_body).await {
                collect_tracks(&next_data, &mut page1);
                cont = find_radio_continuation(&next_data)
                    .or_else(|| find_shelf_continuation(&next_data));
                used_next_endpoint = !page1.is_empty();
            }
        }

        if page1.is_empty() && cont.is_none() && !browse_succeeded {
            return Err(anyhow!(
                "YouTube Music returned no tracks for collection {browse_id}"
            ));
        }

        apply_collection_backfill(&mut page1, &browse_id, &header);
        on_batch(page1.clone(), true);

        let mut all_tracks = page1;
        let cont_endpoint = if used_next_endpoint { "next" } else { "browse" };
        let mut pagination_complete = true;
        for _ in 0..3 {
            let Some(token) = cont.take() else { break };
            let mut next_body = self.base_context().await;
            next_body["continuation"] = json!(token);
            let Ok(Ok(page)) =
                tokio::time::timeout(Duration::from_secs(3), self.post(cont_endpoint, next_body))
                    .await
            else {
                pagination_complete = false;
                break;
            };
            let mut batch = Vec::new();
            collect_tracks(&page, &mut batch);
            if batch.is_empty() {
                pagination_complete = false;
                break;
            }
            apply_collection_backfill(&mut batch, &browse_id, &header);
            on_batch(batch.clone(), false);
            all_tracks.extend(batch);
            let next_cont = if used_next_endpoint {
                find_radio_continuation(&page).or_else(|| find_shelf_continuation(&page))
            } else {
                find_shelf_continuation(&page)
            };
            if next_cont.as_deref() == Some(token.as_str()) {
                pagination_complete = false;
                break;
            }
            cont = next_cont;
        }

        if Self::should_cache_playlist_tracks(pagination_complete, cont.as_deref()) {
            let mut guard = self.playlist_cache.lock().await;
            insert_bounded_playlist_cache(&mut guard, browse_id, all_tracks);
        }

        Ok(())
    }

    pub async fn fetch_home_feed(&self) -> Result<Vec<HomeShelf>> {
        let mut home_body = self.base_context().await;
        home_body["browseId"] = json!("FEmusic_home");
        let mut charts_body = self.base_context().await;
        charts_body["browseId"] = json!("FEmusic_charts");

        let (home_res, charts_res) = tokio::join!(
            self.post("browse", home_body),
            tokio::time::timeout(
                Duration::from_millis(3200),
                self.post("browse", charts_body)
            ),
        );
        let home_data = home_res?;
        self.harvest_not_interested_tokens(&home_data).await;
        let chips = parse_mood_chips_json(&home_data);
        let mut shelves = Vec::new();
        merge_home_shelves(&mut shelves, parse_home_shelves_json(&home_data));
        let mut cont = find_home_continuation(&home_data);

        // Follow at most one continuation page when initial Home response has fewer than 6 shelves
        // so cold opens finish in 1–2 round-trips instead of stalling on 4 sequential continuations.
        if shelves.len() < 6 {
            if let Some(token) = cont.take() {
                let mut next_body = self.base_context().await;
                next_body["continuation"] = json!(token);
                let page_res = if shelves.is_empty() {
                    self.post("browse", next_body).await.ok()
                } else {
                    tokio::time::timeout(Duration::from_secs(3), self.post("browse", next_body))
                        .await
                        .ok()
                        .and_then(Result::ok)
                };
                if let Some(page) = page_res {
                    self.harvest_not_interested_tokens(&page).await;
                    merge_home_shelves(&mut shelves, parse_home_shelves_json(&page));
                }
            }
        }

        // Merge regional YouTube Music chart shelves (Top songs, Top artists, Trending) when available.
        if let Ok(Ok(ref charts_data)) = charts_res {
            let chart_shelves: Vec<HomeShelf> = parse_home_shelves_json(charts_data)
                .into_iter()
                .filter(|s| {
                    !is_excluded_shelf_title(&s.title)
                        && (!s.tracks.is_empty() || !s.cards.is_empty())
                })
                .collect();
            merge_home_shelves(&mut shelves, chart_shelves);
        }

        shelves.retain(|s| !is_excluded_shelf_title(&s.title));
        if shelves.is_empty() {
            return Err(anyhow!("YouTube Music home feed returned no shelves"));
        }
        if !chips.items.is_empty() {
            *self.home_chips_cache.lock().await =
                Some((Instant::now(), chips.items, shelves.clone()));
        }
        Ok(shelves)
    }

    /// Fetch an artist only when YouTube Music supplied a concrete browse ID.
    pub async fn fetch_artist_page(&self, browse_id: &str) -> Result<ArtistPage> {
        {
            let guard = self.artist_cache.lock().await;
            if let Some((cached_at, cached)) = guard.get(browse_id) {
                if cached_at.elapsed() < Duration::from_secs(900) {
                    return Ok(cached.clone());
                }
            }
        }

        let mut body = self.base_context().await;
        body["browseId"] = json!(browse_id);
        let data = self.post("browse", body).await?;
        let mut page = parse_artist_page_json(browse_id, &data)
            .ok_or_else(|| anyhow!("YouTube Music artist page contained no usable content"))?;

        // Expand Top Songs past the preview rows only when the initial response has fewer than 10 tracks.
        if page.popular_tracks.len() < 10 {
            if let Some((songs_browse_id, songs_params)) = find_artist_songs_endpoint(&data) {
                let mut songs_body = self.base_context().await;
                songs_body["browseId"] = json!(songs_browse_id);
                if let Some(params) = songs_params {
                    songs_body["params"] = json!(params);
                }
                if let Ok(Ok(songs_data)) = tokio::time::timeout(
                    Duration::from_millis(2500),
                    self.post("browse", songs_body),
                )
                .await
                {
                    let mut full_tracks = Vec::new();
                    collect_tracks(&songs_data, &mut full_tracks);
                    if !full_tracks.is_empty() {
                        let mut seen = std::collections::HashSet::new();
                        let mut merged = Vec::new();
                        for t in page.popular_tracks.drain(..).chain(full_tracks) {
                            if !t.id.is_empty() && seen.insert(t.id.clone()) {
                                merged.push(t);
                                if merged.len() >= 24 {
                                    break;
                                }
                            }
                        }
                        page.popular_tracks = merged;
                    }
                }
            }
        }

        {
            let mut guard = self.artist_cache.lock().await;
            if guard.len() >= 32 {
                if let Some(oldest_key) = guard
                    .iter()
                    .min_by_key(|(_, (ts, _))| *ts)
                    .map(|(k, _)| k.clone())
                {
                    guard.remove(&oldest_key);
                }
            }
            guard.insert(browse_id.to_string(), (Instant::now(), page.clone()));
        }

        Ok(page)
    }

    /// Resolves a primary artist's `UC...` browse ID by querying YTM search with the Artists filter.
    pub async fn resolve_artist_browse_id(&self, name: &str) -> Result<Option<String>> {
        let primary = primary_artist_query(name);
        if primary.is_empty() {
            return Ok(None);
        }
        let cache_key = primary.to_ascii_lowercase();
        {
            let guard = self.artist_name_id_cache.lock().await;
            if let Some((ts, id)) = guard.get(&cache_key) {
                if ts.elapsed() < Duration::from_secs(30 * 60) {
                    return Ok(Some(id.clone()));
                }
            }
        }

        // Primary query with YouTube Music's Artists search filter.
        let mut body = self.base_context().await;
        body["query"] = json!(primary);
        body["params"] = json!("EgWKAQIgAWoKEAkQBRAKEAMQBA%3D%3D");
        let data = self.post("search", body).await?;
        if let Some(id) = extract_search_artist_browse_id(&data, &primary) {
            let mut guard = self.artist_name_id_cache.lock().await;
            insert_bounded_id_cache(&mut guard, cache_key, id.clone());
            return Ok(Some(id));
        }

        // Fallback to unfiltered search (Top Result card / linked artist run).
        let mut fallback = self.base_context().await;
        fallback["query"] = json!(primary);
        let fb_data = self.post("search", fallback).await?;
        let resolved = extract_search_artist_browse_id(&fb_data, &primary);
        if let Some(ref id) = resolved {
            let mut guard = self.artist_name_id_cache.lock().await;
            insert_bounded_id_cache(&mut guard, cache_key, id.clone());
        }
        Ok(resolved)
    }

    /// Resolves `name` to a `UC...` channel ID and fetches the full `ArtistPage`.
    pub async fn fetch_artist_by_name(&self, name: &str) -> Result<ArtistPage> {
        let browse_id = self
            .resolve_artist_browse_id(name)
            .await?
            .ok_or_else(|| anyhow!("No YouTube Music artist channel found for '{name}'"))?;
        self.fetch_artist_page(&browse_id).await
    }

    /// Resolves an album title + artist name to its `MPRE...` / `OLAK...` album browse ID.
    pub async fn resolve_album_browse_id(
        &self,
        album_name: &str,
        artist_name: &str,
    ) -> Result<Option<String>> {
        let clean_album = album_name.trim();
        if clean_album.is_empty() {
            return Ok(None);
        }
        let primary_artist = primary_artist_query(artist_name);
        let cache_key = format!(
            "{}::{}",
            clean_album.to_ascii_lowercase(),
            primary_artist.to_ascii_lowercase()
        );
        {
            let guard = self.album_browse_id_cache.lock().await;
            if let Some((ts, id)) = guard.get(&cache_key) {
                if ts.elapsed() < Duration::from_secs(30 * 60) {
                    return Ok(Some(id.clone()));
                }
            }
        }
        let query = if primary_artist.is_empty() {
            clean_album.to_string()
        } else {
            format!("{clean_album} {primary_artist}")
        };

        let mut body = self.base_context().await;
        body["query"] = json!(query);
        // Filter to Albums.
        body["params"] = json!("EgWKAQIYAWoKEAkQBRAKEAMQBA%3D%3D");
        let data = self.post("search", body).await?;
        if let Some(id) = extract_search_album_browse_id(&data, clean_album) {
            let mut guard = self.album_browse_id_cache.lock().await;
            insert_bounded_id_cache(&mut guard, cache_key, id.clone());
            return Ok(Some(id));
        }

        if !primary_artist.is_empty() {
            let mut fallback = self.base_context().await;
            fallback["query"] = json!(clean_album);
            fallback["params"] = json!("EgWKAQIYAWoKEAkQBRAKEAMQBA%3D%3D");
            if let Ok(fb_data) = self.post("search", fallback).await {
                if let Some(id) = extract_search_album_browse_id(&fb_data, clean_album) {
                    let mut guard = self.album_browse_id_cache.lock().await;
                    insert_bounded_id_cache(&mut guard, cache_key, id.clone());
                    return Ok(Some(id));
                }
            }
        }
        Ok(None)
    }

    /// Fetches personalized YouTube Music radio & mix shelves (`FEmusic_mixed_for_you` + Home/Explore mixes),
    /// strictly excluding manual `VLPL...` user playlists.
    pub async fn fetch_radio_mixes(&self) -> Result<Vec<HomeShelf>> {
        let mut mixed_body = self.base_context().await;
        mixed_body["browseId"] = json!("FEmusic_mixed_for_you");
        let mut home_body = self.base_context().await;
        home_body["browseId"] = json!("FEmusic_home");
        let mut exp_body = self.base_context().await;
        exp_body["browseId"] = json!("FEmusic_explore");

        let (mixed_res, home_res, exp_res) = tokio::join!(
            tokio::time::timeout(Duration::from_secs(6), self.post("browse", mixed_body)),
            tokio::time::timeout(Duration::from_secs(6), self.post("browse", home_body)),
            tokio::time::timeout(Duration::from_secs(5), self.post("browse", exp_body)),
        );

        let mut mixed_cards: Vec<HomeCard> = Vec::new();
        let mut seen_ids = std::collections::HashSet::new();

        if let Ok(Ok(mixed_data)) = mixed_res {
            self.harvest_not_interested_tokens(&mixed_data).await;
            for shelf in parse_home_shelves_json(&mixed_data) {
                for card in shelf.cards {
                    if !is_manual_user_playlist_id(&card.id) && seen_ids.insert(card.id.clone()) {
                        mixed_cards.push(card);
                    }
                }
            }
            let mut cont = find_home_continuation(&mixed_data);
            for _ in 0..2 {
                let Some(token) = cont.take() else { break };
                let mut next_body = self.base_context().await;
                next_body["continuation"] = json!(token);
                let Ok(Ok(page)) =
                    tokio::time::timeout(Duration::from_secs(4), self.post("browse", next_body))
                        .await
                else {
                    break;
                };
                for shelf in parse_home_shelves_json(&page) {
                    for card in shelf.cards {
                        if !is_manual_user_playlist_id(&card.id) && seen_ids.insert(card.id.clone())
                        {
                            mixed_cards.push(card);
                        }
                    }
                }
                let next_cont = find_home_continuation(&page);
                if next_cont.as_deref() == Some(token.as_str()) {
                    break;
                }
                cont = next_cont;
            }
        }

        let mut signature_cards = Vec::new();
        let mut personal_mix_cards = Vec::new();
        let mut mood_mix_cards = Vec::new();
        for card in mixed_cards {
            match classify_mix_card(&card.title) {
                MixBucket::Signature => signature_cards.push(card),
                MixBucket::Mood => mood_mix_cards.push(card),
                MixBucket::Personal => personal_mix_cards.push(card),
            }
        }

        let mut out = Vec::new();
        if !signature_cards.is_empty() {
            out.push(HomeShelf {
                title: "shelf_signature_mixes".to_string(),
                tracks: Vec::new(),
                cards: signature_cards,
            });
        }
        if !personal_mix_cards.is_empty() {
            out.push(HomeShelf {
                title: "shelf_your_mixes".to_string(),
                tracks: Vec::new(),
                cards: personal_mix_cards,
            });
        }
        if !mood_mix_cards.is_empty() {
            out.push(HomeShelf {
                title: "shelf_mood_mixes".to_string(),
                tracks: Vec::new(),
                cards: mood_mix_cards,
            });
        }

        // Supplement with mix/radio shelves from Home (+1 continuation) and Explore.
        let mut extra_shelves = Vec::new();
        if let Ok(Ok(home_data)) = home_res {
            extra_shelves.extend(parse_home_shelves_json(&home_data));
            if let Some(token) = find_home_continuation(&home_data) {
                let mut next_body = self.base_context().await;
                next_body["continuation"] = json!(token);
                if let Ok(Ok(page)) =
                    tokio::time::timeout(Duration::from_secs(4), self.post("browse", next_body))
                        .await
                {
                    extra_shelves.extend(parse_home_shelves_json(&page));
                }
            }
        }
        if let Ok(Ok(exp_data)) = exp_res {
            extra_shelves.extend(parse_home_shelves_json(&exp_data));
        }

        for shelf in extra_shelves {
            if is_excluded_shelf_title(&shelf.title) {
                continue;
            }
            let lower_title = shelf.title.to_ascii_lowercase();
            let shelf_is_mix_or_radio = lower_title.contains("mix")
                || lower_title.contains("radio")
                || lower_title.contains("mood")
                || lower_title.contains("energy")
                || lower_title.contains("discover")
                || lower_title.contains("station");
            let filtered_cards: Vec<HomeCard> = shelf
                .cards
                .into_iter()
                .filter(|card| {
                    !is_manual_user_playlist_id(&card.id)
                        && (is_mix_playlist_id(&card.id) || shelf_is_mix_or_radio)
                        && seen_ids.insert(card.id.clone())
                })
                .collect();
            if !filtered_cards.is_empty() {
                out.push(HomeShelf {
                    title: shelf.title,
                    tracks: Vec::new(),
                    cards: filtered_cards,
                });
            }
        }

        Ok(out)
    }

    /// Fetches the home feed along with top-level mood filter pills (`chipCloudChipRenderer`),
    /// following up to 2 continuation pages so filtered Home feeds stay rich.
    pub async fn fetch_home_with_chips(
        &self,
        params: Option<&str>,
    ) -> Result<(Vec<MoodChip>, Vec<HomeShelf>)> {
        let param_str = params.filter(|s| !s.is_empty());
        if param_str.is_none() {
            let guard = self.home_chips_cache.lock().await;
            if let Some((ts, chips, shelves)) = guard.as_ref() {
                if ts.elapsed() < Duration::from_secs(90) && !chips.is_empty() {
                    return Ok((chips.clone(), shelves.clone()));
                }
            }
        }
        let mut body = self.base_context().await;
        body["browseId"] = json!("FEmusic_home");
        if let Some(p) = param_str {
            body["params"] = json!(p);
        }
        let data = self.post("browse", body).await?;
        self.harvest_not_interested_tokens(&data).await;
        let chips = parse_mood_chips_json(&data);
        if chips.dropped_rows > 0 {
            tracing::debug!(
                provider = "ytmusic",
                endpoint = "home_chips",
                dropped_rows = chips.dropped_rows,
                "dropped malformed mood chip rows"
            );
        }
        let mut shelves = Vec::new();
        merge_home_shelves(&mut shelves, parse_home_shelves_json(&data));
        let mut cont = find_home_continuation(&data);
        if shelves.len() < 6 {
            if let Some(token) = cont.take() {
                let mut next_body = self.base_context().await;
                next_body["continuation"] = json!(token);
                if let Ok(Ok(page)) =
                    tokio::time::timeout(Duration::from_secs(3), self.post("browse", next_body))
                        .await
                {
                    self.harvest_not_interested_tokens(&page).await;
                    merge_home_shelves(&mut shelves, parse_home_shelves_json(&page));
                }
            }
        }
        if param_str.is_none() && !chips.items.is_empty() && !shelves.is_empty() {
            *self.home_chips_cache.lock().await =
                Some((Instant::now(), chips.items.clone(), shelves.clone()));
        }
        Ok((chips.items, shelves))
    }

    /// Fetches `FEmusic_explore` (with continuations), regional `FEmusic_charts`,
    /// `FEmusic_new_releases`, and `FEmusic_moods_and_genres` category tiles.
    pub async fn fetch_explore(&self) -> Result<(Vec<HomeShelf>, Vec<MoodCategoryTile>)> {
        let mut exp_body = self.base_context().await;
        exp_body["browseId"] = json!("FEmusic_explore");
        let mut charts_body = self.base_context().await;
        charts_body["browseId"] = json!("FEmusic_charts");
        let mut releases_body = self.base_context().await;
        releases_body["browseId"] = json!("FEmusic_new_releases");
        let mut mixed_body = self.base_context().await;
        mixed_body["browseId"] = json!("FEmusic_mixed_for_you");
        let mut moods_body = self.base_context().await;
        moods_body["browseId"] = json!("FEmusic_moods_and_genres");

        let (exp_res, charts_res, releases_res, mixed_res, moods_res) = tokio::join!(
            self.post("browse", exp_body),
            tokio::time::timeout(
                Duration::from_millis(3500),
                self.post("browse", charts_body)
            ),
            tokio::time::timeout(
                Duration::from_millis(3500),
                self.post("browse", releases_body)
            ),
            tokio::time::timeout(Duration::from_millis(3000), self.post("browse", mixed_body)),
            tokio::time::timeout(Duration::from_millis(4000), self.post("browse", moods_body)),
        );

        let mut shelves = Vec::new();
        let mut cont = None;
        if let Ok(ref exp_data) = exp_res {
            self.harvest_not_interested_tokens(exp_data).await;
            merge_home_shelves(&mut shelves, parse_home_shelves_json(exp_data));
            cont = find_home_continuation(exp_data);
        }
        if let Some(token) = cont.take() {
            let mut next_body = self.base_context().await;
            next_body["continuation"] = json!(token);
            if let Ok(Ok(page)) =
                tokio::time::timeout(Duration::from_secs(3), self.post("browse", next_body)).await
            {
                self.harvest_not_interested_tokens(&page).await;
                merge_home_shelves(&mut shelves, parse_home_shelves_json(&page));
            }
        }
        if let Ok(Ok(ref charts_data)) = charts_res {
            merge_home_shelves(&mut shelves, parse_home_shelves_json(charts_data));
        }
        if let Ok(Ok(ref releases_data)) = releases_res {
            merge_home_shelves(&mut shelves, parse_home_shelves_json(releases_data));
        }
        if let Ok(Ok(ref mixed_data)) = mixed_res {
            merge_home_shelves(&mut shelves, parse_home_shelves_json(mixed_data));
        }

        let mut parsed_tiles = moods_res
            .ok()
            .and_then(Result::ok)
            .map(|v| parse_mood_tiles_json(&v))
            .unwrap_or_default();
        if parsed_tiles.items.is_empty() {
            if let Ok(ref v) = exp_res {
                parsed_tiles = parse_mood_tiles_json(v);
            }
        }
        if parsed_tiles.dropped_rows > 0 {
            tracing::debug!(
                provider = "ytmusic",
                endpoint = "explore_moods",
                dropped_rows = parsed_tiles.dropped_rows,
                "dropped malformed mood tile rows"
            );
        }
        crate::providers::catalog::fill_mood_thumbnails_from_shelves(
            &mut parsed_tiles.items,
            &shelves,
        );
        Ok((shelves, parsed_tiles.items))
    }

    /// Fetches shelves for a mood or genre category browse endpoint.
    pub async fn fetch_mood_category(
        &self,
        browse_id: &str,
        params: &str,
    ) -> Result<Vec<HomeShelf>> {
        let mut body = self.base_context().await;
        body["browseId"] = json!(browse_id);
        if !params.is_empty() {
            body["params"] = json!(params);
        }
        let data = self.post("browse", body).await?;
        Ok(parse_home_shelves_json(&data))
    }

    /// Fetches the signed-in user's subscribed YouTube Music artists (`FEmusic_library_corpus_artists`),
    /// normalizing `MPLAUC...` browse IDs to canonical `UC...` channel IDs and following continuations.
    pub async fn fetch_followed_artists(&self) -> Result<Vec<HomeCard>> {
        if !self.is_authenticated() {
            return Ok(Vec::new());
        }

        let mut body = self.base_context().await;
        body["browseId"] = json!("FEmusic_library_corpus_artists");
        let data = self.post("browse", body).await?;

        let mut artists = Vec::new();
        let mut seen = std::collections::HashSet::new();
        collect_normalized_ytm_artists(&data, &mut artists, &mut seen);

        let mut cont = find_shelf_continuation(&data).or_else(|| find_home_continuation(&data));
        for _ in 0..5 {
            let Some(token) = cont.take() else { break };
            let mut next_body = self.base_context().await;
            next_body["continuation"] = json!(token);
            let Ok(page) = self.post("browse", next_body).await else {
                break;
            };
            let before = artists.len();
            collect_normalized_ytm_artists(&page, &mut artists, &mut seen);
            let next_cont =
                find_shelf_continuation(&page).or_else(|| find_home_continuation(&page));
            if next_cont.as_deref() == Some(token.as_str()) || artists.len() == before {
                break;
            }
            cont = next_cont;
        }

        Ok(artists)
    }

    /// Fetches saved library albums and track artists.
    pub async fn fetch_library_albums_and_artists(&self) -> (Vec<HomeCard>, Vec<HomeCard>) {
        let mut albums_body = self.base_context().await;
        albums_body["browseId"] = json!("FEmusic_liked_albums");
        let mut artists_body = self.base_context().await;
        artists_body["browseId"] = json!("FEmusic_library_corpus_track_artists");

        let (alb_res, art_res) = tokio::join!(
            self.post("browse", albums_body),
            self.post("browse", artists_body),
        );

        let albums = alb_res
            .map(|v| parse_cards_tree_json(&v, HomeCardKind::Album))
            .unwrap_or_default();
        let artists = art_res
            .map(|v| parse_cards_tree_json(&v, HomeCardKind::Artist))
            .unwrap_or_default();
        if albums.dropped_rows > 0 || artists.dropped_rows > 0 {
            tracing::debug!(
                provider = "ytmusic",
                endpoint = "library_extras",
                dropped_albums = albums.dropped_rows,
                dropped_artists = artists.dropped_rows,
                "dropped malformed library card rows"
            );
        }
        (albums.items, artists.items)
    }

    /// Fetches full album details including tracks, clickable artists, and alternate versions.
    pub async fn fetch_album_detail(&self, browse_id: &str) -> Result<AlbumDetail> {
        let mut body = self.base_context().await;
        body["browseId"] = json!(browse_id);
        let data = self.post("browse", body).await?;
        let parsed = parse_album_detail_json(browse_id, &data).map_err(anyhow::Error::new)?;
        if parsed.dropped_rows > 0 {
            tracing::debug!(
                provider = "ytmusic",
                endpoint = "album_detail",
                browse_id = browse_id,
                dropped_rows = parsed.dropped_rows,
                "dropped malformed album track rows"
            );
        }
        Ok(parsed.detail)
    }

    /// Strips the Library Artists `"MPLA"` prefix when the remainder is a `UC...` channel ID.
    pub fn canonical_artist_channel_id(browse_id: &str) -> &str {
        browse_id
            .strip_prefix("MPLA")
            .filter(|rest| rest.starts_with("UC"))
            .unwrap_or(browse_id)
    }

    /// Fetches a wide artist channel banner URL (`>= 1.5` aspect ratio) if available.
    pub async fn fetch_artist_banner(&self, browse_id: &str) -> Option<String> {
        let canonical = Self::canonical_artist_channel_id(browse_id);
        let mut body = self.base_context().await;
        body["browseId"] = json!(canonical);
        let data = self.post("browse", body).await.ok()?;
        parse_artist_banner_url_json(&data)
    }
}

pub(super) fn collect_normalized_ytm_artists(
    data: &serde_json::Value,
    out: &mut Vec<HomeCard>,
    seen: &mut std::collections::HashSet<String>,
) {
    let parsed = parse_cards_tree_json(data, HomeCardKind::Artist);
    for mut card in parsed.items {
        let canonical = YtMusicClient::canonical_artist_channel_id(card.id.trim()).to_string();
        if !canonical.starts_with("UC") {
            continue;
        }
        card.id = canonical.clone();
        card.kind = HomeCardKind::Artist;
        if seen.insert(canonical) {
            out.push(card);
        }
    }
}

pub(super) fn primary_artist_query(raw: &str) -> String {
    static PAREN_FEAT_RE: OnceLock<Regex> = OnceLock::new();
    let paren_re = PAREN_FEAT_RE.get_or_init(|| {
        Regex::new(r"(?i)\s*[\(\[]\s*(?:feat\.?|ft\.?|featuring|with)\b[^\)\]]*[\)\]]").unwrap()
    });
    let cleaned = paren_re.replace_all(raw.trim(), "");

    static INLINE_FEAT_RE: OnceLock<Regex> = OnceLock::new();
    let inline_re = INLINE_FEAT_RE
        .get_or_init(|| Regex::new(r"(?i)\s+(?:feat\.?|ft\.?|featuring|x|×)\s+.*$").unwrap());
    let no_feat = inline_re.replace(cleaned.trim(), "").trim().to_string();

    let lower = no_feat.to_ascii_lowercase();
    if !lower.starts_with("tyler, the creator") && !lower.starts_with("earth, wind") {
        if let Some((first, _)) = no_feat.split_once(',') {
            let trimmed = first.trim();
            if !trimmed.is_empty() {
                return trimmed.to_string();
            }
        }
    }
    no_feat
}

pub(super) fn is_manual_user_playlist_id(id: &str) -> bool {
    let trimmed = id.trim();
    trimmed.starts_with("VLPL")
        || trimmed.starts_with("PL")
        || trimmed == "VLLM"
        || trimmed == "VLSE"
        || trimmed == "LM"
        || trimmed == "SE"
}

pub(super) fn is_mix_playlist_id(id: &str) -> bool {
    let stripped = id.trim().strip_prefix("VL").unwrap_or(id.trim());
    stripped.starts_with("RDCLAK")
        || stripped.starts_with("RDTMAK")
        || stripped.starts_with("RDEM")
        || stripped.starts_with("RDAMPL")
        || stripped.starts_with("RDAT")
        || stripped.starts_with("RDAMVM")
        || stripped.starts_with("RD")
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum MixBucket {
    Signature,
    Mood,
    Personal,
}

fn classify_mix_card(title: &str) -> MixBucket {
    let lower = title.trim().to_ascii_lowercase();
    if matches!(
        lower.as_str(),
        "my supermix"
            | "supermix"
            | "discover mix"
            | "new release mix"
            | "replay mix"
            | "archive mix"
    ) || lower.contains("supermix")
        && !lower.contains("chill")
        && !lower.contains("feel good")
        && !lower.contains("focus")
        && !lower.contains("energy")
        && !lower.contains("workout")
        && !lower.contains("party")
        && !lower.contains("romance")
    {
        return MixBucket::Signature;
    }
    if lower.contains("chill")
        || lower.contains("feel good")
        || lower.contains("focus")
        || lower.contains("energy")
        || lower.contains("workout")
        || lower.contains("party")
        || lower.contains("romance")
        || lower.contains("sleep")
        || lower.contains("commute")
        || lower.contains("sad")
        || lower.contains("mood")
    {
        return MixBucket::Mood;
    }
    MixBucket::Personal
}
