//! Unit tests for YouTube Music client caching, URL telemetry safety, ranking, and attribution.
//!
//! 1. **Locale & Cache Bounds**: language/region normalization and bounded LRU eviction.
//! 2. **Telemetry & Endpoints**: videostats URL validation, CPN generation, and mutation endpoint mapping.
//! 3. **Ranking & Attribution**: explicit-version preference, mix classifiers, and track attribution scoring.

use super::{
    accept_language_header, build_videostats_url, dislike_endpoint, generate_cpn,
    insert_bounded_playlist_cache, is_manual_user_playlist_id, is_mix_playlist_id,
    is_valid_ytm_video_id, normalize_endless_playlist_id, normalize_playback_playlist_id,
    prefer_explicit_order, primary_artist_query, rank_and_diversify_recommendations,
    select_best_ytm_attribution_match, subscribe_endpoint, validate_videostats_url, ArtistPage,
    Client, ExtractedCookies, HashMap, Instant, YtMusicClient, MAX_PLAYLIST_CACHE_ENTRIES,
};
use crate::providers::{ProviderSource, Track};

#[test]
fn dislike_endpoint_maps_flag() {
    assert_eq!(dislike_endpoint(true), "like/dislike");
    assert_eq!(dislike_endpoint(false), "like/removelike");
}

#[test]
fn subscribe_endpoint_maps_flag() {
    assert_eq!(subscribe_endpoint(true), "subscription/subscribe");
    assert_eq!(subscribe_endpoint(false), "subscription/unsubscribe");
}

fn dummy(id: &str, title: &str, artist: &str, is_explicit: bool) -> Track {
    Track {
        id: id.into(),
        title: title.into(),
        artist: artist.into(),
        album: String::new(),
        duration_secs: Some(200),
        thumbnail_url: None,
        source: ProviderSource::YouTubeMusic,
        audio_badge: None,
        set_video_id: None,
        liked: false,
        album_id: None,
        is_explicit,
    }
}

#[test]
fn extracts_primary_artist_name_without_features() {
    assert_eq!(primary_artist_query("The Weeknd, Daft Punk"), "The Weeknd");
    assert_eq!(
        primary_artist_query("The Weeknd feat. Daft Punk"),
        "The Weeknd"
    );
    assert_eq!(
        primary_artist_query("The Weeknd (ft. Ariana Grande)"),
        "The Weeknd"
    );
    assert_eq!(
        primary_artist_query("Tyler, The Creator"),
        "Tyler, The Creator"
    );
}

#[test]
fn promotes_explicit_tracks_above_clean_duplicates() {
    let mut tracks = vec![
        dummy("other", "Blinding Lights", "The Weeknd", false),
        dummy("clean", "Starboy (Clean)", "The Weeknd", false),
        dummy("explicit", "Starboy", "The Weeknd", true),
    ];
    prefer_explicit_order(&mut tracks);
    let ids: Vec<&str> = tracks.iter().map(|t| t.id.as_str()).collect();
    assert_eq!(ids, vec!["other", "explicit", "clean"]);
}

#[test]
fn filters_manual_playlists_and_recognizes_ytm_mixes() {
    assert!(is_manual_user_playlist_id("VLPLabc123"));
    assert!(is_manual_user_playlist_id("PLabc123"));
    assert!(!is_manual_user_playlist_id("RDCLAK5uy_abc"));
    assert!(is_mix_playlist_id("RDCLAK5uy_abc"));
    assert!(is_mix_playlist_id("RDTMAK5uy_xyz"));
    assert!(!is_mix_playlist_id("VLPLabc123"));
}

#[test]
fn normalizes_playback_playlist_ids_and_builds_videostats_urls() {
    assert_eq!(
        normalize_playback_playlist_id("VLPLabc123").as_deref(),
        Some("PLabc123")
    );
    assert_eq!(
        normalize_playback_playlist_id("OLAK5uy_xyz").as_deref(),
        Some("OLAK5uy_xyz")
    );
    assert_eq!(normalize_playback_playlist_id("LM").as_deref(), Some("LM"));
    assert_eq!(normalize_playback_playlist_id("MPREb_album"), None);

    let cpn1 = generate_cpn();
    let cpn2 = generate_cpn();
    assert_eq!(cpn1.len(), 16);
    assert_ne!(cpn1, cpn2);

    let pb = build_videostats_url(
        "https://s.youtube.com/api/stats/playback?docid=abc&ei=123",
        "CPN1234567890123",
        Some("VLPLtest99"),
        Some(210),
        false,
        "en",
    );
    assert!(pb.starts_with("https://music.youtube.com/api/stats/playback?"));
    assert!(pb.contains("cpn=CPN1234567890123"));
    assert!(pb.contains("c=WEB_REMIX"));
    assert!(pb.contains("hl=en"));
    assert!(!pb.contains("list="));
    assert!(pb.contains("cmt=0"));
    assert!(!pb.contains("final=1"));

    let wt = build_videostats_url(
        "https://s.youtube.com/api/stats/watchtime?docid=abc&ver=2",
        "CPN1234567890123",
        Some("MPREb_album"),
        Some(210),
        true,
        "tr-TR",
    );
    assert!(wt.starts_with("https://music.youtube.com/api/stats/watchtime?"));
    assert!(wt.contains("st=0.000"));
    assert!(wt.contains("et=35.000"));
    assert!(wt.contains("final=1"));
    assert!(wt.contains("hl=tr"));
    assert!(!wt.contains("list="));
    assert_eq!(wt.matches("ver=2").count(), 1);
}

#[tokio::test]
async fn set_language_normalizes_codes_and_clears_caches_on_change() {
    let client =
        YtMusicClient::new(Client::new(), ExtractedCookies::default()).with_language("en-US");
    assert_eq!(client.language.read().await.as_str(), "en");
    assert_eq!(accept_language_header("en"), "en-US,en;q=0.9");
    assert_eq!(accept_language_header("tr"), "tr-TR,tr;q=0.9");
    assert_eq!(accept_language_header("ru"), "ru-RU,ru;q=0.9");

    client
        .playlist_cache
        .lock()
        .await
        .insert("VL1".to_string(), (Instant::now(), Vec::new()));
    client
        .artist_cache
        .lock()
        .await
        .insert("UC1".to_string(), (Instant::now(), ArtistPage::default()));

    // Same normalized language and region ("en-US" -> hl="en", gl="US") keeps caches intact.
    client.set_language("en-US").await;
    assert_eq!(client.language.read().await.as_str(), "en");
    assert_eq!(client.region.read().await.as_str(), "US");
    assert_eq!(client.playlist_cache.lock().await.len(), 1);
    assert_eq!(client.artist_cache.lock().await.len(), 1);

    // Region-only change ("en-GB" -> hl="en", gl="GB") clears both caches.
    client.set_language("en-GB").await;
    assert_eq!(client.language.read().await.as_str(), "en");
    assert_eq!(client.region.read().await.as_str(), "GB");
    assert!(client.playlist_cache.lock().await.is_empty());
    assert!(client.artist_cache.lock().await.is_empty());

    client
        .playlist_cache
        .lock()
        .await
        .insert("VL1".to_string(), (Instant::now(), Vec::new()));
    client
        .artist_cache
        .lock()
        .await
        .insert("UC1".to_string(), (Instant::now(), ArtistPage::default()));

    // Switching to Turkish normalizes "tr-TR" -> "tr" and clears both caches.
    client.set_language("tr-TR").await;
    assert_eq!(client.language.read().await.as_str(), "tr");
    assert!(client.playlist_cache.lock().await.is_empty());
    assert!(client.artist_cache.lock().await.is_empty());
    assert_eq!(client.base_context().await["context"]["client"]["hl"], "tr");

    // Switching to Russian normalizes "ru_RU" -> "ru".
    client.set_language("ru_RU").await;
    assert_eq!(client.language.read().await.as_str(), "ru");
    assert_eq!(client.base_context().await["context"]["client"]["hl"], "ru");

    // Unsupported language falls back to "en".
    client.set_language("fr").await;
    assert_eq!(client.language.read().await.as_str(), "en");
}

#[tokio::test]
async fn playlist_cache_is_bounded_by_max_entries() {
    let mut cache = HashMap::new();
    for idx in 0..(MAX_PLAYLIST_CACHE_ENTRIES + 8) {
        insert_bounded_playlist_cache(&mut cache, format!("VL{idx}"), Vec::new());
        assert!(cache.len() <= MAX_PLAYLIST_CACHE_ENTRIES);
    }
    assert_eq!(cache.len(), MAX_PLAYLIST_CACHE_ENTRIES);
}

#[test]
fn ranks_and_diversifies_endless_recommendations() {
    assert_eq!(
        normalize_endless_playlist_id("VLPLabc123").as_deref(),
        Some("RDAMPLPLabc123")
    );
    assert_eq!(
        normalize_endless_playlist_id("RDCLAK5uy_abc").as_deref(),
        Some("RDCLAK5uy_abc")
    );
    assert_eq!(normalize_endless_playlist_id("VLLM"), None);

    let playlist_batch = vec![
        dummy("seed1", "Seed Song", "Seed Artist", false),
        dummy("t1", "Midnight Run", "Artist A", false),
        dummy("t2", "City Lights", "Artist A", false),
        dummy("t3", "Neon Echo", "Artist A", false),
        dummy("clutter", "Track Behind the Scenes", "Artist B", false),
    ];
    let seed_batch = vec![
        dummy("excluded1", "Already Played", "Artist C", false),
        dummy("t1_dup", "Midnight Run (Clean)", "Artist A", false),
        dummy("consensus", "Consensus Hit", "Artist D", false),
        dummy("t4", "Velvet Sky", "Artist E", false),
    ];
    let secondary_batch = vec![
        dummy("consensus", "Consensus Hit", "Artist D", true),
        dummy("t5", "Aurora", "Artist F", false),
    ];

    let ranked = rank_and_diversify_recommendations(
        &[
            (true, playlist_batch),
            (false, seed_batch),
            (false, secondary_batch),
        ],
        &["seed1".to_string()],
        &["excluded1".to_string()],
        &["Artist D".to_string()],
        10,
    );
    let ids: Vec<&str> = ranked.iter().map(|t| t.id.as_str()).collect();
    assert!(!ids.contains(&"seed1"));
    assert!(!ids.contains(&"excluded1"));
    // "t1_dup" should dedupe with "t1" by canonical (title, artist)
    assert_eq!(
        ranked
            .iter()
            .filter(|t| t.title.starts_with("Midnight Run"))
            .count(),
        1
    );
    // Multi-batch consensus hit ranks in the top 2 and promotes explicit without
    // letting preferred_artists override a stronger automix consensus track.
    assert!(ids.iter().take(2).any(|id| *id == "consensus"));
    let consensus = ranked
        .iter()
        .find(|t| t.id == "consensus")
        .expect("consensus track present");
    assert!(consensus.is_explicit);
    // Non-music clutter tracks are hard-filtered out of recommendations.
    assert!(!ids.contains(&"clutter"));
    assert!(ids.contains(&"t4"));
    // Same primary artist should not appear consecutively when alternatives exist
    for pair in ranked.windows(2) {
        assert_ne!(
            primary_artist_query(&pair[0].artist),
            primary_artist_query(&pair[1].artist)
        );
    }
}

#[test]
fn selects_ytm_attribution_match_with_strict_title_artist_and_duration() {
    let mut local_track = dummy(
        "local:%2Fmusic%2Fmidnight.flac",
        "Midnight City (Remastered)",
        "M83",
        false,
    );
    local_track.duration_secs = Some(243);

    let mut wrong_artist = dummy("vidWrongArt", "Midnight City", "Cover Band", false);
    wrong_artist.duration_secs = Some(243);

    let mut wrong_duration = dummy("vidWrongDur", "Midnight City", "M83", false);
    wrong_duration.duration_secs = Some(320); // > 15s off

    let mut near_duration_match = dummy("vidGoodMatc", "Midnight City", "M83", false);
    near_duration_match.duration_secs = Some(250); // 7s off (<= 15s)

    let candidates = [wrong_artist, wrong_duration, near_duration_match];
    let matched = select_best_ytm_attribution_match(&local_track, &candidates)
        .expect("should select close match");
    assert_eq!(matched.id, "vidGoodMatc");

    // Unknown candidate duration is allowed when title/artist match strongly.
    let mut unknown_dur = dummy("vidUnknown1", "Midnight City", "M83", false);
    unknown_dur.duration_secs = None;
    let unknown_candidates = [unknown_dur];
    let matched_unknown =
        select_best_ytm_attribution_match(&local_track, &unknown_candidates).expect("unknown dur");
    assert_eq!(matched_unknown.id, "vidUnknown1");
}

#[tokio::test]
async fn attribute_personal_track_to_ytm_returns_none_when_unauthenticated() {
    let client = YtMusicClient::new(
        crate::providers::build_http_client(),
        ExtractedCookies::default(),
    );
    let track = dummy("local:%2Fmusic%2Fsong.flac", "Song", "Artist", false);
    let res = client
        .attribute_personal_track_to_ytm(&track)
        .await
        .expect("unauthenticated attribution returns Ok(None)");
    assert!(res.is_none());
}

#[tokio::test]
async fn excludes_local_and_self_hosted_ids_from_ytm_video_helpers() {
    assert!(is_valid_ytm_video_id("dQw4w9WgXcQ"));
    assert!(!is_valid_ytm_video_id(""));
    assert!(!is_valid_ytm_video_id("local:%2Fmusic%2Fsong.flac"));
    assert!(!is_valid_ytm_video_id("jiosaavn:abc"));
    assert!(!is_valid_ytm_video_id("webdav:dav-1:/Music/song.flac"));
    assert!(!is_valid_ytm_video_id("smb:nas-1:Artist/song.flac"));
    assert!(!is_valid_ytm_video_id("jellyfin:jf-1:item-42"));
    assert!(!is_valid_ytm_video_id("subsonic:sub-1:tr-9"));
    assert!(!is_valid_ytm_video_id("tidal:track:12345678"));
    assert!(!is_valid_ytm_video_id("qobuz:track:87654321"));
    assert!(!is_valid_ytm_video_id("ext:tidal-ext:99"));

    let cookies = ExtractedCookies::from_ytm_cookie_header("SAPISID=fake_secret");
    let client = YtMusicClient::new(crate::providers::build_http_client(), cookies);
    for non_ytm_id in [
        "webdav:dav-1:/Music/song.flac",
        "local:%2Fmusic%2Fsong.flac",
        "tidal:track:12345678",
        "qobuz:track:87654321",
        "ext:tidal-ext:99",
    ] {
        client
            .report_playback(non_ytm_id, None, Some(180))
            .await
            .expect("non-ytm id short-circuits report_playback");
        client
            .report_watchtime(non_ytm_id, 45, Some(180))
            .await
            .expect("non-ytm id short-circuits report_watchtime");
        assert!(client
            .fetch_radio_queue(non_ytm_id)
            .await
            .expect("non-ytm id short-circuits fetch_radio_queue")
            .is_empty());
        assert!(!client
            .remove_from_listening_history(non_ytm_id)
            .await
            .expect("non-ytm id short-circuits remove_from_listening_history"));
        assert!(client.set_like_status(non_ytm_id, true).await.is_err());
        assert!(client.set_dislike_status(non_ytm_id).await.is_err());
    }
    assert!(client
        .fetch_endless_radio_queue(
            &[
                "tidal:track:12345678".to_string(),
                "qobuz:track:87654321".to_string()
            ],
            None,
            &[],
            &[],
        )
        .await
        .expect("non-ytm seeds short-circuit endless radio")
        .is_empty());
}

#[test]
fn canonical_artist_channel_id_strips_library_mpla_prefix() {
    assert_eq!(
        YtMusicClient::canonical_artist_channel_id("MPLAUCedvG7p3d"),
        "UCedvG7p3d"
    );
    assert_eq!(
        YtMusicClient::canonical_artist_channel_id("UCedvG7p3d"),
        "UCedvG7p3d"
    );
    assert_eq!(
        YtMusicClient::canonical_artist_channel_id("MPLAcustom"),
        "MPLAcustom"
    );
}

#[tokio::test]
async fn ensure_channel_scope_does_not_cache_transient_error_and_caches_confirmed_results() {
    use super::ChannelScope;
    use std::time::Duration;

    let offline_http = reqwest::Client::builder()
        .proxy(reqwest::Proxy::all("http://127.0.0.1:1").expect("build offline proxy"))
        .timeout(Duration::from_millis(250))
        .build()
        .expect("build offline client");
    let cookies = ExtractedCookies::from_ytm_cookie_header("SAPISID=test-token-1");
    let client = YtMusicClient::new(offline_http, cookies);

    // Transient network failure must not poison channel_scope with default empty scope.
    client.ensure_channel_scope().await;
    assert!(
        client.channel_scope.read().await.is_none(),
        "transient failure must leave channel_scope uncached for retry"
    );

    // Explicit Err(()) leaves channel_scope None.
    client.apply_brand_scope_result(Err(())).await;
    assert!(client.channel_scope.read().await.is_none());

    // Confirmed brand account caches the scope.
    let brand = ChannelScope {
        data_sync_id: Some("1234567890||".to_string()),
        page_id: Some("1000000000".to_string()),
    };
    client
        .apply_brand_scope_result(Ok(Some(brand.clone())))
        .await;
    assert_eq!(
        client
            .channel_scope
            .read()
            .await
            .as_ref()
            .and_then(|s| s.page_id.as_deref()),
        brand.page_id.as_deref()
    );

    // Confirmed non-brand account (Ok(None)) caches default scope so we do not re-query.
    *client.channel_scope.write().await = None;
    client.apply_brand_scope_result(Ok(None)).await;
    assert!(client.channel_scope.read().await.is_some());
    assert!(client
        .channel_scope
        .read()
        .await
        .as_ref()
        .unwrap()
        .page_id
        .is_none());
}

#[test]
fn ensure_playlist_mutation_and_feedback_validators_enforce_success() {
    use serde_json::json;

    // browse/edit_playlist validator
    assert!(YtMusicClient::ensure_playlist_mutation_succeeded(
        &json!({"status": "STATUS_SUCCEEDED"}),
        "playlist update"
    )
    .is_ok());
    assert!(YtMusicClient::ensure_playlist_mutation_succeeded(
        &json!({"status": "STATUS_FAILED"}),
        "playlist update"
    )
    .is_err());
    assert!(YtMusicClient::ensure_playlist_mutation_succeeded(
        &json!({"status": "STATUS_UNKNOWN"}),
        "playlist update"
    )
    .is_err());
    assert!(
        YtMusicClient::ensure_playlist_mutation_succeeded(&json!({}), "playlist update").is_err()
    );
    assert!(YtMusicClient::ensure_playlist_mutation_succeeded(
        &json!({"status": "STATUS_SUCCEEDED", "error": {"code": 403}}),
        "playlist update"
    )
    .is_err());

    // feedback validator
    assert!(YtMusicClient::ensure_feedback_succeeded(
        &json!({"feedbackResponses": [{"isProcessed": true}]}),
        "listening history removal"
    )
    .is_ok());
    assert!(YtMusicClient::ensure_feedback_succeeded(
        &json!({"feedbackResponses": [{"isProcessed": false}]}),
        "listening history removal"
    )
    .is_err());
    assert!(YtMusicClient::ensure_feedback_succeeded(
        &json!({"feedbackResponses": [{"isProcessed": true}, {"isProcessed": false}]}),
        "listening history removal"
    )
    .is_err());
    assert!(YtMusicClient::ensure_feedback_succeeded(
        &json!({"feedbackResponses": []}),
        "listening history removal"
    )
    .is_err());
    assert!(YtMusicClient::ensure_feedback_succeeded(
        &json!({"feedbackResponses": [{"isProcessed": true}], "error": {"code": 400}}),
        "listening history removal"
    )
    .is_err());

    // general like/subscription mutation validator
    assert!(YtMusicClient::ensure_mutation_response_ok(
        &json!({"actions": []}),
        "track like update"
    )
    .is_ok());
    assert!(YtMusicClient::ensure_mutation_response_ok(
        &json!({"error": {"code": 403}}),
        "track like update"
    )
    .is_err());
    assert!(YtMusicClient::ensure_mutation_response_ok(
        &json!({"status": "STATUS_FAILED"}),
        "artist subscription update"
    )
    .is_err());
}

#[tokio::test]
async fn remove_from_playlist_validates_ids_and_routes_liked_music_without_set_video_id() {
    use std::time::Duration;

    let offline_http = reqwest::Client::builder()
        .proxy(reqwest::Proxy::all("http://127.0.0.1:1").expect("build offline proxy"))
        .timeout(Duration::from_millis(250))
        .build()
        .expect("build offline client");
    let cookies = ExtractedCookies::from_ytm_cookie_header("SAPISID=test-token-1");
    let client = YtMusicClient::new(offline_http, cookies);

    let empty_like = client
        .set_like_status("   ", true)
        .await
        .expect_err("blank video id rejected");
    assert!(empty_like.to_string().contains("Missing target video ID"));

    let empty_pl = client
        .remove_from_playlist("   ", "test-track-1", "set-1")
        .await
        .expect_err("blank playlist id rejected");
    assert!(empty_pl
        .to_string()
        .contains("Missing playlist or video ID"));

    let empty_vid = client
        .remove_from_playlist("VLPL123", "   ", "set-1")
        .await
        .expect_err("blank video id rejected");
    assert!(empty_vid
        .to_string()
        .contains("Missing playlist or video ID"));

    let empty_set = client
        .remove_from_playlist("VLPL123", "test-track-1", "   ")
        .await
        .expect_err("regular playlist requires set_video_id");
    assert!(empty_set.to_string().contains("Missing playlist item ID"));

    // VLLM and LM must bypass set_video_id validation and route directly to like/removelike
    // (which fails here due to the offline proxy rather than "Missing playlist item ID").
    for liked_id in ["VLLM", "LM", " VLLM "] {
        let err = client
            .remove_from_playlist(liked_id, "test-track-1", "")
            .await
            .expect_err("offline proxy rejects network call");
        assert!(
            !err.to_string().contains("Missing playlist item ID"),
            "liked playlist {liked_id} should route to set_like_status without set_video_id, got: {err}"
        );
    }
}

#[test]
fn build_move_playlist_track_action_handles_successor_and_end_of_list() {
    let before = YtMusicClient::build_move_playlist_track_action("set-a", Some("set-b"));
    assert_eq!(before["action"], "ACTION_MOVE_VIDEO_BEFORE");
    assert_eq!(before["setVideoId"], "set-a");
    assert_eq!(before["movedSetVideoIdSuccessor"], "set-b");

    let end = YtMusicClient::build_move_playlist_track_action("set-a", None);
    assert_eq!(end["action"], "ACTION_MOVE_VIDEO_BEFORE");
    assert_eq!(end["setVideoId"], "set-a");
    assert!(end.get("movedSetVideoIdSuccessor").is_none());

    let blank_succ = YtMusicClient::build_move_playlist_track_action("set-a", Some("   "));
    assert!(blank_succ.get("movedSetVideoIdSuccessor").is_none());
}

#[tokio::test]
async fn move_playlist_track_validates_auth_and_ids() {
    let unauth_client = YtMusicClient::new(
        crate::providers::build_http_client(),
        ExtractedCookies::default(),
    );
    let unauth_err = unauth_client
        .move_playlist_track("VLPL123", "set-1", Some("set-2"))
        .await
        .expect_err("unauthenticated reorder rejected");
    assert!(unauth_err.to_string().contains("Sign in"));

    let cookies = ExtractedCookies::from_ytm_cookie_header("SAPISID=test-token-1");
    let client = YtMusicClient::new(crate::providers::build_http_client(), cookies);
    let lm_err = client
        .move_playlist_track("VLLM", "set-1", None)
        .await
        .expect_err("LM playlist reorder rejected");
    assert!(lm_err.to_string().contains("cannot be reordered"));

    let empty_set = client
        .move_playlist_track("VLPL123", "   ", Some("set-2"))
        .await
        .expect_err("blank set_video_id rejected");
    assert!(empty_set.to_string().contains("Missing playlist item ID"));
}

#[tokio::test]
async fn set_language_clears_caches_on_region_only_change() {
    let client = YtMusicClient::new(
        crate::providers::build_http_client(),
        ExtractedCookies::default(),
    );
    client.set_language("en-US").await;
    client.playlist_cache.lock().await.insert(
        "VLPL1".to_string(),
        (
            Instant::now(),
            vec![dummy("test-track-1", "Song", "Test Artist", false)],
        ),
    );
    client.artist_cache.lock().await.insert(
        "UCtest".to_string(),
        (Instant::now(), ArtistPage::default()),
    );

    // Switching region only (en-US -> en-GB) must clear locale-dependent caches.
    client.set_language("en-GB").await;
    assert!(client.playlist_cache.lock().await.is_empty());
    assert!(client.artist_cache.lock().await.is_empty());

    // Re-populating and calling set_language with the same en-GB locale preserves caches.
    client.playlist_cache.lock().await.insert(
        "VLPL1".to_string(),
        (
            Instant::now(),
            vec![dummy("test-track-1", "Song", "Test Artist", false)],
        ),
    );
    client.set_language("en-GB").await;
    assert_eq!(client.playlist_cache.lock().await.len(), 1);
}

#[test]
fn empty_playlist_browse_validity_and_truncation_cache_guards() {
    use anyhow::anyhow;
    use serde_json::json;

    assert!(YtMusicClient::is_valid_browse_response(&Ok(json!({
        "contents": {}
    }))));
    assert!(!YtMusicClient::is_valid_browse_response(&Ok(json!({
        "error": {"code": 404}
    }))));
    assert!(!YtMusicClient::is_valid_browse_response(&Err(anyhow!(
        "network failure"
    ))));

    assert!(YtMusicClient::should_cache_playlist_tracks(true, None));
    assert!(!YtMusicClient::should_cache_playlist_tracks(false, None));
    assert!(!YtMusicClient::should_cache_playlist_tracks(
        true,
        Some("next-page-token")
    ));
}

#[test]
fn validate_videostats_url_accepts_google_https_and_rejects_untrusted() {
    assert!(validate_videostats_url("https://s.youtube.com/api/stats/playback").is_ok());
    assert!(validate_videostats_url("https://music.youtube.com/api/stats/watchtime").is_ok());
    assert!(validate_videostats_url("https://video.google.com/stats").is_ok());
    assert!(validate_videostats_url("http://s.youtube.com/api/stats/playback").is_err());
    assert!(validate_videostats_url("https://evil.example/stats").is_err());
    assert!(validate_videostats_url("https://youtube.com.evil.example/stats").is_err());
    assert!(validate_videostats_url("https://user@s.youtube.com/stats").is_err());
}

#[tokio::test]
async fn watchtime_token_cache_evicts_when_full_and_consumes_once() {
    use crate::providers::ytmusic::MAX_WATCHTIME_TOKEN_ENTRIES;
    let client = YtMusicClient::new(
        crate::providers::build_http_client(),
        ExtractedCookies::default(),
    );
    for i in 0..(MAX_WATCHTIME_TOKEN_ENTRIES + 8) {
        client
            .cache_watchtime_token(&format!("vid-{i}"), format!("https://s.youtube.com/wt/{i}"))
            .await;
    }
    assert!(client.watchtime_tokens.lock().await.len() <= MAX_WATCHTIME_TOKEN_ENTRIES);

    let latest = format!("vid-{}", MAX_WATCHTIME_TOKEN_ENTRIES + 7);
    assert_eq!(
        client.take_cached_watchtime_token(&latest).await.as_deref(),
        Some(
            format!(
                "https://s.youtube.com/wt/{}",
                MAX_WATCHTIME_TOKEN_ENTRIES + 7
            )
            .as_str()
        )
    );
    assert!(client.take_cached_watchtime_token(&latest).await.is_none());
}

#[test]
fn followed_artists_normalizes_mpla_prefix_and_deduplicates() {
    use super::feeds::collect_normalized_ytm_artists;
    use super::HomeCardKind;
    use serde_json::json;

    let payload = json!({
        "contents": [
            {
                "musicResponsiveListItemRenderer": {
                    "navigationEndpoint": {
                        "browseEndpoint": { "browseId": "MPLAUCartist0001" }
                    },
                    "flexColumns": [
                        { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [{ "text": "Artist One" }] } } },
                        { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [{ "text": "1.2M subscribers" }] } } }
                    ]
                }
            },
            {
                "musicTwoRowItemRenderer": {
                    "title": { "runs": [{ "text": "Artist One Duplicate" }] },
                    "subtitle": { "runs": [{ "text": "Artist" }] },
                    "navigationEndpoint": {
                        "browseEndpoint": { "browseId": "UCartist0001" }
                    }
                }
            },
            {
                "musicTwoRowItemRenderer": {
                    "title": { "runs": [{ "text": "Not An Artist Album" }] },
                    "subtitle": { "runs": [{ "text": "Album" }] },
                    "navigationEndpoint": {
                        "browseEndpoint": { "browseId": "MPREb_12345" }
                    }
                }
            },
            {
                "musicTwoRowItemRenderer": {
                    "title": { "runs": [{ "text": "Artist Two" }] },
                    "subtitle": { "runs": [{ "text": "500K subscribers" }] },
                    "navigationEndpoint": {
                        "browseEndpoint": { "browseId": "UCartist0002" }
                    }
                }
            }
        ]
    });

    let mut out = Vec::new();
    let mut seen = std::collections::HashSet::new();
    collect_normalized_ytm_artists(&payload, &mut out, &mut seen);
    assert_eq!(out.len(), 2);
    assert_eq!(out[0].id, "UCartist0001");
    assert_eq!(out[0].kind, HomeCardKind::Artist);
    assert_eq!(out[1].id, "UCartist0002");
    assert_eq!(out[1].kind, HomeCardKind::Artist);
}
