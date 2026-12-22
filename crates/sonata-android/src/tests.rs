//! Unit tests for `sonata-android` UniFFI conversions, persistence, servers, and Automix helpers.
//!
//! 1. **DTO & Media Conversions**: JioSaavn, motion media, FLAC headers, lyrics, and server records.
//! 2. **Persistence & State**: cookie lifecycle, cached profile/playlists, personal playlists, and stats.
//! 3. **Automix & DSP**: model status, analysis caching, mel/STFT helpers, and transition planning.

use super::*;
use crate::domain_types::f32_slice_to_le_bytes;
use sonata_core::automix::{self as core_automix, TransitionKind, TransitionPlan};
use sonata_core::error::CoreError;
use sonata_core::motion::{MotionMedia, MotionMediaKind};
use sonata_core::providers::hifi::ResolvedStream;
use sonata_core::providers::jiosaavn::ResolvedJioSaavnStream;
use sonata_core::providers::servers::save_server_profiles;
use sonata_core::providers::ytmusic::{
    ArtistPage, HomeCard, HomeCardKind, HomeShelf, MoodCategoryTile, MoodChip,
};
use sonata_core::providers::{Playlist, ProviderSource, Track};

#[test]
fn converts_jiosaavn_stream_and_motion_media_records() {
    let js = AndroidJioSaavnStream::from(ResolvedJioSaavnStream {
        url: "https://aac.saavncdn.com/123/song_320.mp4".to_string(),
        bitrate_kbps: 320,
        badge: "AAC 320kbps · JioSaavn".to_string(),
        title: "Starboy".to_string(),
        artist: "The Weeknd".to_string(),
        duration_secs: 230,
    });
    assert_eq!(js.bitrate_kbps, 320);
    assert_eq!(js.badge, "AAC 320kbps · JioSaavn");

    let motion = AndroidMotionMedia::from(MotionMedia {
        url: "https://mvod.itunes.apple.com/square.m3u8".to_string(),
        fallback_url: Some("https://mvod.itunes.apple.com/tall.m3u8".to_string()),
        portrait_url: Some("https://mvod.itunes.apple.com/tall.m3u8".to_string()),
        kind: MotionMediaKind::Hls,
        source: sonata_core::motion::MotionMediaSource::AppleMusic,
    });
    assert!(motion.is_hls);
    assert_eq!(motion.source, "Apple Music");
    assert_eq!(
        motion.portrait_url.as_deref(),
        Some("https://mvod.itunes.apple.com/tall.m3u8")
    );
}

#[test]
fn disk_cache_roundtrip_permissions_and_removal() {
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| d.as_nanos());
    let dir = std::env::temp_dir().join(format!(
        "sonata_android_cache_test_{}_{}",
        std::process::id(),
        nanos
    ));

    let profile = AndroidAccountProfile {
        name: "Tester".to_string(),
        email: Some("tester@example.com".to_string()),
        handle: Some("@tester".to_string()),
        avatar_url: Some("https://example.com/avatar.png".to_string()),
    };
    save_cached_json_in(&dir, CACHE_PROFILE_FILE, &profile);

    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt as _;
        let dir_mode = fs::metadata(&dir).unwrap().permissions().mode() & 0o777;
        assert_eq!(dir_mode, 0o700);
        let file_mode = fs::metadata(dir.join(CACHE_PROFILE_FILE))
            .unwrap()
            .permissions()
            .mode()
            & 0o777;
        assert_eq!(file_mode, 0o600);
    }

    let loaded_profile: AndroidAccountProfile =
        load_cached_json_from(&dir, CACHE_PROFILE_FILE).expect("profile should load");
    assert_eq!(loaded_profile.name, profile.name);
    assert_eq!(loaded_profile.email, profile.email);
    assert_eq!(loaded_profile.handle, profile.handle);
    assert_eq!(loaded_profile.avatar_url, profile.avatar_url);

    // Simulate a legacy android_home.json left by an older build and confirm cleanup removes it.
    let legacy_shelves = vec![AndroidHomeShelf {
        title: "Quick picks".to_string(),
        tracks: vec![],
        cards: vec![AndroidHomeCard {
            kind: AndroidHomeCardKind::Song,
            id: "vid123".to_string(),
            title: "Song".to_string(),
            subtitle: "Artist".to_string(),
            thumbnail_url: None,
            track: None,
        }],
    }];
    save_cached_json_in(&dir, CACHE_HOME_FILE, &legacy_shelves);
    assert!(dir.join(CACHE_HOME_FILE).exists());
    remove_cached_json_from(&dir, CACHE_HOME_FILE);
    assert!(!dir.join(CACHE_HOME_FILE).exists());

    let playlists = vec![AndroidPlaylist {
        id: "PL123".to_string(),
        name: "Favorites".to_string(),
        thumbnail_url: None,
        is_owned: true,
    }];
    save_cached_json_in(&dir, CACHE_PLAYLISTS_FILE, &playlists);
    let loaded_playlists: Vec<AndroidPlaylist> =
        load_cached_json_from(&dir, CACHE_PLAYLISTS_FILE).expect("playlists should load");
    assert_eq!(loaded_playlists.len(), 1);
    assert_eq!(loaded_playlists[0].id, "PL123");

    remove_cached_json_from(&dir, CACHE_PROFILE_FILE);
    assert!(load_cached_json_from::<AndroidAccountProfile>(&dir, CACHE_PROFILE_FILE).is_none());

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn track_card_and_shelf_conversions_preserve_all_fields() {
    let track = Track {
        id: "vid_123".to_string(),
        title: "Starboy".to_string(),
        artist: "The Weeknd".to_string(),
        album: "Starboy".to_string(),
        duration_secs: Some(230),
        thumbnail_url: Some("https://example.com/thumb.jpg".to_string()),
        source: ProviderSource::YouTubeMusic,
        audio_badge: Some("256kbps".to_string()),
        set_video_id: Some("set_9".to_string()),
        liked: true,
        album_id: Some("MPREb_123".to_string()),
        is_explicit: true,
    };

    let android_track = AndroidTrack::from(&track);
    assert_eq!(android_track.id, "vid_123");
    assert_eq!(android_track.title, "Starboy");
    assert_eq!(android_track.artist, "The Weeknd");
    assert_eq!(android_track.album, "Starboy");
    assert_eq!(android_track.duration_secs, Some(230));
    assert_eq!(
        android_track.thumbnail_url.as_deref(),
        Some("https://example.com/thumb.jpg")
    );
    assert!(android_track.liked);
    assert_eq!(android_track.album_id.as_deref(), Some("MPREb_123"));
    assert!(android_track.is_explicit);

    let roundtrip_track = Track::from(android_track.clone());
    assert_eq!(roundtrip_track.id, track.id);
    assert_eq!(roundtrip_track.title, track.title);
    assert_eq!(roundtrip_track.artist, track.artist);
    assert_eq!(roundtrip_track.album, track.album);
    assert_eq!(roundtrip_track.duration_secs, track.duration_secs);
    assert_eq!(roundtrip_track.thumbnail_url, track.thumbnail_url);
    assert_eq!(roundtrip_track.liked, track.liked);
    assert_eq!(roundtrip_track.album_id, track.album_id);
    assert_eq!(roundtrip_track.is_explicit, track.is_explicit);

    let playlist = Playlist {
        id: "PL_42".to_string(),
        name: "Night Mix".to_string(),
        source: ProviderSource::YouTubeMusic,
        track_count: Some(12),
        thumbnail_url: Some("https://example.com/pl.jpg".to_string()),
        is_owned: true,
    };
    let android_pl = AndroidPlaylist::from(&playlist);
    assert_eq!(android_pl.id, "PL_42");
    assert_eq!(android_pl.name, "Night Mix");
    assert!(android_pl.is_owned);
    assert_eq!(
        android_pl.thumbnail_url.as_deref(),
        Some("https://example.com/pl.jpg")
    );

    assert_eq!(
        AndroidHomeCardKind::from(HomeCardKind::Playlist),
        AndroidHomeCardKind::Playlist
    );
    assert_eq!(
        AndroidHomeCardKind::from(HomeCardKind::Album),
        AndroidHomeCardKind::Album
    );
    assert_eq!(
        AndroidHomeCardKind::from(HomeCardKind::Artist),
        AndroidHomeCardKind::Artist
    );
    assert_eq!(
        AndroidHomeCardKind::from(HomeCardKind::Song),
        AndroidHomeCardKind::Song
    );
    assert_eq!(
        AndroidHomeCardKind::from(HomeCardKind::Video),
        AndroidHomeCardKind::Video
    );
    assert_eq!(
        AndroidHomeCardKind::from(HomeCardKind::Mood),
        AndroidHomeCardKind::Mood
    );

    let home_card = HomeCard {
        kind: HomeCardKind::Song,
        id: "vid_123".to_string(),
        title: "Starboy".to_string(),
        subtitle: "The Weeknd".to_string(),
        thumbnail_url: Some("https://example.com/card.jpg".to_string()),
        track: Some(track.clone()),
    };
    let shelf = HomeShelf {
        title: "Quick picks".to_string(),
        tracks: vec![track],
        cards: vec![home_card],
    };
    let android_shelf = AndroidHomeShelf::from(&shelf);
    assert_eq!(android_shelf.title, "Quick picks");
    assert_eq!(android_shelf.tracks.len(), 1);
    assert_eq!(android_shelf.cards.len(), 1);
    assert_eq!(android_shelf.cards[0].kind, AndroidHomeCardKind::Song);
    assert_eq!(
        android_shelf.cards[0].track.as_ref().map(|t| t.id.as_str()),
        Some("vid_123")
    );
}

#[test]
fn artist_page_stream_and_update_info_conversions() {
    let artist_page = ArtistPage {
        id: "UC12345".to_string(),
        channel_id: Some("UC12345".to_string()),
        is_subscribed: true,
        name: "The Weeknd".to_string(),
        subtitle: "Artist".to_string(),
        description: Some("Bio".to_string()),
        subscribers: Some("36M subscribers".to_string()),
        monthly_listeners: Some("110M monthly listeners".to_string()),
        thumbnail_url: Some("https://example.com/artist.jpg".to_string()),
        shuffle_playlist_id: Some("RDAM_1".to_string()),
        radio_playlist_id: Some("RD_1".to_string()),
        latest_release: Some(HomeCard {
            kind: HomeCardKind::Album,
            id: "MPREb_1".to_string(),
            title: "Hurry Up Tomorrow".to_string(),
            subtitle: "2025".to_string(),
            thumbnail_url: None,
            track: None,
        }),
        popular_tracks: Vec::new(),
        releases: Vec::new(),
        related_artists: Vec::new(),
    };
    let android_artist = AndroidArtistPage::from(&artist_page);
    assert_eq!(android_artist.id, "UC12345");
    assert_eq!(android_artist.name, "The Weeknd");
    assert_eq!(android_artist.description.as_deref(), Some("Bio"));
    assert_eq!(
        android_artist.monthly_listeners.as_deref(),
        Some("110M monthly listeners")
    );
    assert_eq!(
        android_artist
            .latest_release
            .as_ref()
            .map(|c| c.title.as_str()),
        Some("Hurry Up Tomorrow")
    );

    let stream = ResolvedStream {
        url: "https://example.com/audio.webm".to_string(),
        badge: "Opus 251 · Extreme".to_string(),
        headers: vec![("User-Agent".to_string(), "SonataTest/1.0".to_string())],
    };
    let android_stream = AndroidResolvedStream::from(stream);
    assert_eq!(android_stream.url, "https://example.com/audio.webm");
    assert_eq!(android_stream.badge, "Opus 251 · Extreme");
    assert_eq!(android_stream.headers.len(), 1);
    assert_eq!(android_stream.headers[0].name, "User-Agent");
    assert_eq!(android_stream.headers[0].value, "SonataTest/1.0");

    let update = sonata_core::updater::UpdateCheckResult {
        current_version: "1.0.1".to_string(),
        latest_version: "1.0.2".to_string(),
        update_available: true,
        release_url: "https://github.com/MehmetCanWT/sonata/releases/tag/v1.0.2".to_string(),
        apk_download_url: Some(
            "https://github.com/MehmetCanWT/sonata/releases/download/v1.0.2/Sonata-v1.0.2-arm64.apk"
                .to_string(),
        ),
        appimage_download_url: None,
        release_notes: "## Highlights".to_string(),
    };
    let android_update = AndroidUpdateInfo::from(update);
    assert!(android_update.update_available);
    assert_eq!(android_update.current_version, "1.0.1");
    assert_eq!(android_update.latest_version, "1.0.2");
    assert!(android_update
        .apk_download_url
        .as_deref()
        .unwrap()
        .contains("Sonata-v1.0.2-arm64.apk"));

    let err = SonataAndroidError::from(anyhow::anyhow!("boom"));
    assert_eq!(err.to_string(), "boom");

    let chip = AndroidMoodChip::from(MoodChip {
        label: "Energize".to_string(),
        params: "ggMPOg1uX1lMbVZ".to_string(),
    });
    assert_eq!(chip.label, "Energize");
    assert_eq!(chip.params, "ggMPOg1uX1lMbVZ");

    let mood = AndroidMoodCategory::from(MoodCategoryTile {
        title: "Focus".to_string(),
        browse_id: "FEmusic_moods_and_genres_category".to_string(),
        params: "ggMPOg1uX1JOQWZ".to_string(),
        accent_rgb: (0x12, 0x34, 0x56),
        thumbnail_url: Some("https://cdn.example.com/focus.jpg".to_string()),
    });
    assert_eq!(mood.title, "Focus");
    assert_eq!(mood.browse_id, "FEmusic_moods_and_genres_category");
    assert_eq!(mood.params, "ggMPOg1uX1JOQWZ");
    assert_eq!(mood.accent_color, 0xFF12_3456);
    assert_eq!(
        mood.thumbnail_url.as_deref(),
        Some("https://cdn.example.com/focus.jpg")
    );
}

struct MockJsCipherSolver {
    load_calls: std::sync::atomic::AtomicUsize,
    fail_next_load: std::sync::atomic::AtomicBool,
}

impl AndroidJsCipherSolver for MockJsCipherSolver {
    fn ensure_loaded(&self, _player_hash: String, _hooked_script: String) -> bool {
        self.load_calls
            .fetch_add(1, std::sync::atomic::Ordering::SeqCst);
        !self
            .fail_next_load
            .swap(false, std::sync::atomic::Ordering::SeqCst)
    }

    fn solve(&self, player_hash: String, sig: String, n: String) -> Option<AndroidSolvedCipher> {
        if player_hash == "hash_a" {
            Some(AndroidSolvedCipher {
                sig: Some(format!("decoded_{sig}")),
                n: Some(format!("transformed_{n}")),
            })
        } else {
            None
        }
    }
}

#[test]
fn cipher_bridge_adapter_caches_loaded_hash_and_delegates_solve() {
    let solver = Arc::new(MockJsCipherSolver {
        load_calls: std::sync::atomic::AtomicUsize::new(0),
        fail_next_load: std::sync::atomic::AtomicBool::new(true),
    });

    struct SharedSolver(Arc<MockJsCipherSolver>);
    impl AndroidJsCipherSolver for SharedSolver {
        fn ensure_loaded(&self, player_hash: String, hooked_script: String) -> bool {
            self.0.ensure_loaded(player_hash, hooked_script)
        }
        fn solve(
            &self,
            player_hash: String,
            sig: String,
            n: String,
        ) -> Option<AndroidSolvedCipher> {
            self.0.solve(player_hash, sig, n)
        }
    }

    let adapter = AndroidCipherBridgeAdapter {
        solver: Box::new(SharedSolver(Arc::clone(&solver))),
        loaded_hash: std::sync::Mutex::new(None),
    };

    // Failed load is not cached, so the second attempt invokes ensure_loaded again.
    assert!(!adapter.ensure_loaded("hash_a", "script_a"));
    assert!(adapter.ensure_loaded("hash_a", "script_a"));
    // Subsequent call with the same loaded hash hits the cache without calling ensure_loaded.
    assert!(adapter.ensure_loaded("hash_a", "script_a"));
    assert_eq!(
        solver.load_calls.load(std::sync::atomic::Ordering::SeqCst),
        2
    );

    let solved = adapter
        .solve("hash_a", "s1", "n1")
        .expect("solve should return mapped pair");
    assert_eq!(solved.sig.as_deref(), Some("decoded_s1"));
    assert_eq!(solved.n.as_deref(), Some("transformed_n1"));

    // Different player hash invalidates cache and triggers a fresh load.
    assert!(adapter.ensure_loaded("hash_b", "script_b"));
    assert_eq!(
        solver.load_calls.load(std::sync::atomic::Ordering::SeqCst),
        3
    );
    assert!(adapter.solve("hash_b", "s1", "n1").is_none());
}

#[tokio::test]
async fn engine_lifecycle_auth_validation_and_sign_out() {
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| d.as_nanos());
    let base_dir = std::env::temp_dir().join(format!(
        "sonata_android_engine_test_{}_{}",
        std::process::id(),
        nanos
    ));
    let cfg_dir = base_dir.join("config");
    let cache_dir = base_dir.join("cache");
    let legacy_home = cache_dir.join("sonata").join(CACHE_HOME_FILE);
    fs::create_dir_all(legacy_home.parent().unwrap()).unwrap();
    fs::write(&legacy_home, b"[]").unwrap();
    assert!(legacy_home.exists());

    let engine = SonataAndroidEngine::new(
        cfg_dir.to_string_lossy().into_owned(),
        cache_dir.to_string_lossy().into_owned(),
    )
    .expect("engine should initialize cleanly");

    // Verify legacy home cache removal on init using the engine's isolated cache dir.
    assert!(!engine.paths.cache_dir.join(CACHE_HOME_FILE).exists());
    assert!(!engine.is_signed_in());
    assert!(engine.get_cached_account_profile().await.is_none());
    assert!(engine.get_cached_library_playlists().await.is_empty());

    // Seed profile and playlists cache files directly into engine.paths.cache_dir and confirm sign_out purges them.
    save_cached_json_in(
        &engine.paths.cache_dir,
        CACHE_PROFILE_FILE,
        &AndroidAccountProfile {
            name: "Cached".to_string(),
            email: None,
            handle: None,
            avatar_url: None,
        },
    );
    save_cached_json_in(
        &engine.paths.cache_dir,
        CACHE_PLAYLISTS_FILE,
        &vec![AndroidPlaylist {
            id: "PL1".to_string(),
            name: "Mix".to_string(),
            thumbnail_url: None,
            is_owned: true,
        }],
    );
    assert!(engine.paths.cache_dir.join(CACHE_PROFILE_FILE).exists());
    assert!(engine.paths.cache_dir.join(CACHE_PLAYLISTS_FILE).exists());

    let missing_auth = engine
        .set_ytm_cookie_header("VISITOR_INFO1_LIVE=abc".to_string())
        .await;
    assert!(matches!(
        missing_auth,
        Err(SonataAndroidError::AuthRequired { .. })
    ));

    let session_path = engine.paths.ytm_session_cookie_path();
    fs::create_dir_all(&session_path).unwrap();
    let blocked_save = engine
        .set_ytm_cookie_header("SAPISID=test".to_string())
        .await;
    assert!(matches!(blocked_save, Err(SonataAndroidError::Io { .. })));
    assert!(!engine.is_signed_in());
    fs::remove_dir(&session_path).unwrap();

    engine
        .set_ytm_cookie_header("__Secure-1PAPISID=test".to_string())
        .await
        .unwrap();
    assert!(engine.is_signed_in());
    drop(engine);
    let engine = SonataAndroidEngine::new(
        cfg_dir.to_string_lossy().into_owned(),
        cache_dir.to_string_lossy().into_owned(),
    )
    .expect("engine should restore the saved session");
    assert!(engine.is_signed_in());

    engine.set_language("tr-TR".to_string()).await;
    assert_eq!(engine.current_language(), "tr-TR");

    engine.sign_out().await;
    assert!(!session_path.exists());
    assert!(!engine.is_signed_in());
    assert_eq!(engine.current_language(), "tr-TR");
    assert!(!engine.paths.cache_dir.join(CACHE_PROFILE_FILE).exists());
    assert!(!engine.paths.cache_dir.join(CACHE_PLAYLISTS_FILE).exists());

    let _ = fs::remove_dir_all(&base_dir);
}

#[test]
fn maps_core_errors_into_typed_redacted_android_errors_and_builds_android_profile() {
    let dirty =
        "Cookie: SAPISID=secret-sapi; https://rr1.googlevideo.com/videoplayback?sig=secret-sig";
    let rate_err = SonataAndroidError::from(CoreError::rate_limited(
        Some(std::time::Duration::from_secs(45)),
        dirty,
    ));
    assert!(matches!(
        rate_err,
        SonataAndroidError::RateLimited {
            retry_after_secs: Some(45),
            ..
        }
    ));
    let rate_msg = rate_err.to_string();
    assert!(!rate_msg.contains("secret-sapi"));
    assert!(!rate_msg.contains("secret-sig"));

    let auth_err = SonataAndroidError::from(CoreError::auth_required("HTTP 401"));
    assert!(matches!(auth_err, SonataAndroidError::AuthRequired { .. }));
    assert_eq!(auth_err.to_string(), "HTTP 401");

    let offline_err = SonataAndroidError::from(CoreError::offline("dns failure"));
    assert!(matches!(offline_err, SonataAndroidError::Offline { .. }));

    let timeout_err = SonataAndroidError::from(CoreError::timeout("request timeout"));
    assert!(matches!(timeout_err, SonataAndroidError::Timeout { .. }));

    let cancel_err = SonataAndroidError::from(CoreError::cancelled("aborted"));
    assert!(matches!(cancel_err, SonataAndroidError::Cancelled { .. }));

    let not_found_err = SonataAndroidError::from(CoreError::not_found("missing track"));
    assert!(matches!(not_found_err, SonataAndroidError::NotFound { .. }));

    let profile = android_resolver_profile();
    assert_eq!(profile.fast_start, FastStartMode::DirectUrl);
    assert_eq!(
        profile.upgrade_delivery,
        UpgradeDelivery::ReturnRemoteStream
    );
    assert_eq!(
        profile.bootstrap_timeout,
        std::time::Duration::from_millis(8500)
    );
    assert!(!profile.jiosaavn_enabled);
}

#[tokio::test]
async fn server_crud_redaction_and_stream_routing() {
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| d.as_nanos());
    let base_dir = std::env::temp_dir().join(format!(
        "sonata_android_servers_test_{}_{}",
        std::process::id(),
        nanos
    ));
    let engine = SonataAndroidEngine::new(
        base_dir.join("cfg").to_string_lossy().into_owned(),
        base_dir.join("cache").to_string_lossy().into_owned(),
    )
    .expect("engine should initialize");

    assert!(engine.list_servers().await.expect("list empty").is_empty());

    let jf = AndroidServerProfile {
        id: "jf-home".to_string(),
        name: "Home Jellyfin".to_string(),
        kind: AndroidServerKind::Jellyfin,
        base_url: "https://jf.internal/".to_string(),
        enabled: true,
        username: Some("alice".to_string()),
        password: Some("jf-secret-pw".to_string()),
        api_key: Some("jf-secret-key".to_string()),
        access_token: Some("jf-secret-tok".to_string()),
        user_id: Some("uid-1".to_string()),
        bearer_token: None,
        library_ids: vec!["lib-1".to_string()],
        share: None,
        domain: None,
        local_mount_path: None,
        allow_insecure_lan_http: false,
    };
    let dav = AndroidServerProfile {
        id: "".to_string(),
        name: "NAS WebDAV".to_string(),
        kind: AndroidServerKind::WebDav,
        base_url: "https://dav.internal/music/".to_string(),
        enabled: true,
        username: Some("bob".to_string()),
        password: Some("dav-secret-pw".to_string()),
        api_key: None,
        access_token: None,
        user_id: None,
        bearer_token: Some("dav-secret-bearer".to_string()),
        library_ids: vec![],
        share: None,
        domain: None,
        local_mount_path: None,
        allow_insecure_lan_http: false,
    };

    // Credentialed http:// must be rejected by default without allow_insecure_lan_http.
    let mut rejected_http = jf.clone();
    rejected_http.base_url = "http://192.168.1.50:8096".to_string();
    assert!(engine.upsert_server(rejected_http).await.is_err());

    // Public http:// must remain rejected even when allow_insecure_lan_http is true.
    let mut rejected_public = jf.clone();
    rejected_public.base_url = "http://93.184.216.34:8096".to_string();
    rejected_public.allow_insecure_lan_http = true;
    assert!(engine.upsert_server(rejected_public).await.is_err());

    let dbg_jf = format!("{jf:?}");
    assert!(!dbg_jf.contains("jf-secret-pw"));
    assert!(!dbg_jf.contains("jf-secret-key"));
    assert!(!dbg_jf.contains("jf-secret-tok"));

    let after_jf = engine.upsert_server(jf).await.expect("upsert jf");
    assert_eq!(after_jf.len(), 1);
    assert_eq!(after_jf[0].base_url, "https://jf.internal");

    let after_dav = engine.upsert_server(dav).await.expect("upsert dav");
    assert_eq!(after_dav.len(), 2);
    let dav_id = after_dav[1].id.clone();
    assert!(dav_id.starts_with("dav-"));

    let toggled = engine
        .set_server_enabled(dav_id.clone(), false)
        .await
        .expect("disable dav");
    assert!(!toggled.iter().find(|s| s.id == dav_id).unwrap().enabled);

    let jf_track = AndroidTrack {
        id: "jellyfin:jf-home:item-99".to_string(),
        title: "Track 1".to_string(),
        artist: "Artist".to_string(),
        album: "Album".to_string(),
        duration_secs: Some(200),
        thumbnail_url: None,
        liked: false,
        album_id: None,
        is_explicit: false,
    };
    let resolved = engine
        .resolve_stream(jf_track.clone())
        .await
        .expect("resolve jellyfin stream");
    assert_eq!(
        resolved.url,
        "https://jf.internal/Audio/item-99/stream?static=true"
    );
    assert!(resolved
        .headers
        .iter()
        .any(|h| h.name == "X-Emby-Token" && h.value == "jf-secret-tok"));

    let dav_track = AndroidTrack {
        id: format!("webdav:{dav_id}:/Music/song.flac"),
        title: "Song".to_string(),
        artist: "Bob".to_string(),
        album: "Album".to_string(),
        duration_secs: Some(180),
        thumbnail_url: None,
        liked: false,
        album_id: None,
        is_explicit: false,
    };
    let dav_resolved = engine
        .resolve_stream(dav_track)
        .await
        .expect("resolve webdav stream");
    assert_eq!(dav_resolved.url, "https://dav.internal/Music/song.flac");
    assert!(dav_resolved
        .headers
        .iter()
        .any(|h| h.name == "Authorization" && h.value == "Bearer dav-secret-bearer"));

    let recovered = engine
        .resolve_recovery(jf_track.clone())
        .await
        .expect("resolve_recovery");
    assert_eq!(recovered.url, resolved.url);
    assert!(engine
        .resolve_hifi_upgrade(jf_track.clone(), resolved)
        .await
        .is_none());
    assert!(engine
        .resolve_explicit_counterpart(jf_track.clone())
        .await
        .is_none());
    assert!(engine
        .resolve_music_video_candidate(jf_track)
        .await
        .is_none());

    let after_del = engine.delete_server(dav_id).await.expect("delete dav");
    assert_eq!(after_del.len(), 1);
    assert_eq!(after_del[0].id, "jf-home");

    let _ = fs::remove_dir_all(&base_dir);
}

#[tokio::test]
async fn smb_health_speed_test_personal_playlists_and_attribution() {
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| d.as_nanos());
    let base_dir = std::env::temp_dir().join(format!(
        "sonata_android_faz3_test_{}_{}",
        std::process::id(),
        nanos
    ));
    let smb_mount = base_dir.join("smb_mount");
    let album_dir = smb_mount.join("Artist").join("Album");
    fs::create_dir_all(&album_dir).expect("create smb mount");
    let sample_audio = album_dir.join("01 - Lossless.flac");
    let payload = vec![0x66u8; 64 * 1024];
    fs::write(&sample_audio, &payload).expect("write dummy flac");

    let engine = SonataAndroidEngine::new(
        base_dir.join("cfg").to_string_lossy().into_owned(),
        base_dir.join("cache").to_string_lossy().into_owned(),
    )
    .expect("engine should initialize");

    let listener = tokio::net::TcpListener::bind("127.0.0.1:0")
        .await
        .expect("bind ephemeral tcp listener");
    let port = listener.local_addr().expect("local addr").port();
    let accept_task = tokio::spawn(async move {
        for _ in 0..3 {
            let _ = listener.accept().await;
        }
    });

    let smb = AndroidServerProfile {
        id: String::new(),
        name: "Home NAS SMB".to_string(),
        kind: AndroidServerKind::Smb,
        base_url: format!("smb://127.0.0.1:{port}/Music"),
        enabled: true,
        username: Some("nasuser".to_string()),
        password: Some("nas-secret".to_string()),
        api_key: None,
        access_token: None,
        user_id: None,
        bearer_token: None,
        library_ids: Vec::new(),
        share: Some("Music".to_string()),
        domain: Some("WORKGROUP".to_string()),
        local_mount_path: Some(smb_mount.to_string_lossy().into_owned()),
        allow_insecure_lan_http: false,
    };

    let servers = engine.upsert_server(smb).await.expect("upsert smb");
    assert_eq!(servers.len(), 1);
    let smb_id = servers[0].id.clone();
    assert!(smb_id.starts_with("smb-"));
    assert_eq!(servers[0].kind, AndroidServerKind::Smb);
    assert_eq!(servers[0].share.as_deref(), Some("Music"));
    assert_eq!(servers[0].domain.as_deref(), Some("WORKGROUP"));

    let health = engine
        .probe_server_health(smb_id.clone())
        .await
        .expect("probe smb health");
    assert!(health.alive, "expected SMB health alive: {health:?}");
    assert!(health.latency_ms.is_some());

    let speed = engine
        .run_server_speed_test(smb_id.clone())
        .await
        .expect("run smb speed test");
    assert!(speed.alive, "expected SMB speed test alive: {speed:?}");
    assert_eq!(speed.bytes_tested, payload.len() as u64);
    assert!(speed.download_mbps.is_some_and(|v| v > 0.0));

    accept_task.abort();

    // Personal playlists CRUD & track routing
    assert!(engine
        .list_personal_playlists()
        .await
        .expect("list empty personal playlists")
        .is_empty());

    let created = engine
        .create_personal_playlist("FLAC Favorites".to_string())
        .await
        .expect("create personal playlist");
    assert!(created.id.starts_with("personal:"));
    assert_eq!(created.name, "FLAC Favorites");

    let renamed = engine
        .rename_personal_playlist(created.id.clone(), "Lossless Rotation".to_string())
        .await
        .expect("rename personal playlist");
    assert_eq!(renamed.name, "Lossless Rotation");

    let local_track = AndroidTrack {
        id: "local:42".to_string(),
        title: "Midnight Groove".to_string(),
        artist: "Sonata Quartet".to_string(),
        album: "Sessions".to_string(),
        duration_secs: Some(215),
        thumbnail_url: None,
        liked: false,
        album_id: None,
        is_explicit: false,
    };
    let with_track = engine
        .add_track_to_personal_playlist(created.id.clone(), local_track.clone())
        .await
        .expect("add track to personal playlist");
    assert_eq!(with_track.tracks.len(), 1);
    assert_eq!(with_track.tracks[0].id, "local:42");

    let after_remove = engine
        .remove_track_from_personal_playlist(created.id.clone(), "local:42".to_string())
        .await
        .expect("remove track from personal playlist");
    assert!(after_remove.tracks.is_empty());

    assert!(engine
        .delete_personal_playlist(created.id.clone())
        .await
        .expect("delete personal playlist"));
    assert!(engine
        .list_personal_playlists()
        .await
        .expect("list after delete")
        .is_empty());

    // Unauthenticated YTM attribution returns Ok(None) cleanly without network calls.
    let attributed = engine
        .attribute_personal_track_to_ytm(local_track)
        .await
        .expect("attribute_personal_track_to_ytm");
    assert!(attributed.is_none());

    let _ = fs::remove_dir_all(&base_dir);
}

#[tokio::test]
async fn scrobble_config_redaction_and_listening_stats_windows() {
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| d.as_nanos());
    let base_dir = std::env::temp_dir().join(format!(
        "sonata_android_faz4_test_{}_{}",
        std::process::id(),
        nanos
    ));
    let engine = SonataAndroidEngine::new(
        base_dir.join("cfg").to_string_lossy().into_owned(),
        base_dir.join("cache").to_string_lossy().into_owned(),
    )
    .expect("engine should initialize");

    // Default scrobble config is disabled/empty.
    let initial_cfg = engine
        .get_scrobble_config()
        .await
        .expect("get default scrobble config");
    assert!(!initial_cfg.lastfm.enabled);
    assert!(!initial_cfg.listenbrainz.enabled);

    let scrobble_cfg = AndroidScrobbleConfig {
        lastfm: AndroidLastFmConfig {
            enabled: true,
            api_key: "secret-lfm-key".to_string(),
            api_secret: "secret-lfm-sec".to_string(),
            session_key: "secret-lfm-sk".to_string(),
            username: "alice".to_string(),
        },
        listenbrainz: AndroidListenBrainzConfig {
            enabled: true,
            token: "secret-lb-tok".to_string(),
            username: "alice_lb".to_string(),
        },
    };
    let dbg = format!("{scrobble_cfg:?}");
    assert!(!dbg.contains("secret-lfm-key"));
    assert!(!dbg.contains("secret-lfm-sec"));
    assert!(!dbg.contains("secret-lfm-sk"));
    assert!(!dbg.contains("secret-lb-tok"));
    assert!(dbg.contains("alice"));
    assert!(dbg.contains("[redacted]"));

    let saved_cfg = engine
        .save_scrobble_config(scrobble_cfg.clone())
        .await
        .expect("save scrobble config");
    assert_eq!(saved_cfg, scrobble_cfg);
    assert_eq!(
        engine.get_scrobble_config().await.expect("reload scrobble"),
        scrobble_cfg
    );

    // Unconfigured scrobble calls are no-ops without network.
    let track = AndroidTrack {
        id: "yt_faz4_1".to_string(),
        title: "Midnight City".to_string(),
        artist: "M83".to_string(),
        album: "Hurry Up".to_string(),
        duration_secs: Some(240),
        thumbnail_url: None,
        liked: true,
        album_id: None,
        is_explicit: false,
    };
    engine
        .save_scrobble_config(AndroidScrobbleConfig::default())
        .await
        .expect("reset scrobble config");
    engine
        .scrobble_now_playing(track.clone())
        .await
        .expect("unconfigured now playing succeeds");
    engine
        .scrobble_submit(track.clone(), Some(1_700_000_000))
        .await
        .expect("unconfigured submit succeeds");

    // Listening stats record + window queries.
    let now = SonataAndroidEngine::current_unix_secs();
    let day = 86_400u64;
    engine
        .record_listening_stat(track.clone(), String::new(), 240, Some(now - 60))
        .await
        .expect("record ytm stat");
    engine
        .record_listening_stat(
            AndroidTrack {
                id: "local:9".to_string(),
                title: "Local Echo".to_string(),
                artist: "Studio Artist".to_string(),
                album: "Sessions".to_string(),
                duration_secs: Some(180),
                thumbnail_url: None,
                liked: false,
                album_id: None,
                is_explicit: false,
            },
            String::new(),
            180,
            Some(now - 20 * day),
        )
        .await
        .expect("record local stat");

    let week = engine
        .query_listening_stats(AndroidStatsWindow::Week)
        .await
        .expect("query week");
    assert_eq!(week.total_plays, 1);
    assert_eq!(week.total_minutes, 4);
    assert_eq!(week.unique_tracks, 1);
    assert_eq!(week.source_breakdown[0].source_tag, "YTM");

    let month = engine
        .query_listening_stats(AndroidStatsWindow::Month)
        .await
        .expect("query month");
    assert_eq!(month.total_plays, 2);
    assert_eq!(month.total_minutes, 7);
    assert_eq!(month.unique_artists, 2);
    assert!(month
        .source_breakdown
        .iter()
        .any(|s| s.source_tag == "LOC" && s.plays == 1));

    let all = engine
        .query_listening_stats(AndroidStatsWindow::AllTime)
        .await
        .expect("query all time");
    assert_eq!(all.total_plays, 2);

    let _ = fs::remove_dir_all(&base_dir);
}

#[tokio::test]
async fn reads_replaygain_tags_from_synthetic_flac_off_thread() {
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| d.as_nanos());
    let base_dir = std::env::temp_dir().join(format!(
        "sonata_android_rg_test_{}_{}",
        std::process::id(),
        nanos
    ));
    fs::create_dir_all(&base_dir).expect("create temp dir");
    let engine = SonataAndroidEngine::new(
        base_dir.join("cfg").to_string_lossy().into_owned(),
        base_dir.join("cache").to_string_lossy().into_owned(),
    )
    .expect("engine should initialize");

    // Build synthetic FLAC with STREAMINFO + VORBIS_COMMENT ReplayGain tags.
    let mut flac = Vec::new();
    flac.extend_from_slice(b"fLaC");
    flac.push(0x00);
    flac.extend_from_slice(&[0x00, 0x00, 34]);
    flac.extend_from_slice(&[0u8; 34]);
    let tags = [
        "REPLAYGAIN_TRACK_GAIN=-5.25 dB",
        "REPLAYGAIN_ALBUM_GAIN=-6.50 dB",
        "REPLAYGAIN_TRACK_PEAK=0.92",
        "REPLAYGAIN_ALBUM_PEAK=0.97",
    ];
    let mut vc = Vec::new();
    vc.extend_from_slice(&6u32.to_le_bytes());
    vc.extend_from_slice(b"Sonata");
    vc.extend_from_slice(&(tags.len() as u32).to_le_bytes());
    for tag in tags {
        vc.extend_from_slice(&(tag.len() as u32).to_le_bytes());
        vc.extend_from_slice(tag.as_bytes());
    }
    let vc_len = vc.len() as u32;
    flac.push(0x84);
    flac.push(((vc_len >> 16) & 0xFF) as u8);
    flac.push(((vc_len >> 8) & 0xFF) as u8);
    flac.push((vc_len & 0xFF) as u8);
    flac.extend_from_slice(&vc);

    let flac_path = base_dir.join("sample.flac");
    fs::write(&flac_path, &flac).expect("write flac");

    let rg = engine
        .read_replaygain_tags(flac_path.to_string_lossy().into_owned())
        .await
        .expect("read replaygain tags");
    assert!((rg.track_gain_db.unwrap() - (-5.25)).abs() < 1e-5);
    assert!((rg.album_gain_db.unwrap() - (-6.50)).abs() < 1e-5);
    assert!((rg.track_peak.unwrap() - 0.92).abs() < 1e-5);
    assert!((rg.album_peak.unwrap() - 0.97).abs() < 1e-5);

    assert!(engine
        .read_replaygain_tags(base_dir.join("missing.flac").to_string_lossy().into_owned())
        .await
        .is_none());

    let _ = fs::remove_dir_all(&base_dir);
}

#[tokio::test]
async fn playlist_export_import_and_deduplicate_round_trip() {
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| d.as_nanos());
    let base_dir = std::env::temp_dir().join(format!(
        "sonata_android_playlist_io_test_{}_{}",
        std::process::id(),
        nanos
    ));
    let engine = SonataAndroidEngine::new(
        base_dir.join("cfg").to_string_lossy().into_owned(),
        base_dir.join("cache").to_string_lossy().into_owned(),
    )
    .expect("engine should initialize");

    let tracks = vec![
        AndroidTrack {
            id: "test-track-1".to_string(),
            title: "Signal Path (Official Audio)".to_string(),
            artist: "Test Artist".to_string(),
            album: "Test Album".to_string(),
            duration_secs: Some(200),
            thumbnail_url: None,
            liked: false,
            album_id: None,
            is_explicit: false,
        },
        AndroidTrack {
            id: "test-track-2".to_string(),
            title: "Signal Path".to_string(),
            artist: "test artist".to_string(),
            album: "Test Album".to_string(),
            duration_secs: Some(200),
            thumbnail_url: None,
            liked: false,
            album_id: None,
            is_explicit: false,
        },
        AndroidTrack {
            id: "local:%2Fmusic%2Fsong.flac".to_string(),
            title: "Local Gem".to_string(),
            artist: "Studio".to_string(),
            album: "Sessions".to_string(),
            duration_secs: Some(180),
            thumbnail_url: None,
            liked: false,
            album_id: None,
            is_explicit: false,
        },
    ];

    let m3u8 = engine
        .export_playlist_m3u8("Exported Mix".to_string(), tracks.clone())
        .await;
    assert!(m3u8.contains("#EXTM3U"));
    assert!(m3u8.contains("#PLAYLIST:Exported Mix"));
    assert!(m3u8.contains("https://music.youtube.com/watch?v=test-track-1"));
    assert!(m3u8.contains("/music/song.flac"));

    let json = engine
        .export_playlist_json("Exported Mix".to_string(), tracks)
        .await
        .expect("export json");
    assert!(json.contains("\"version\": 1"));
    assert!(json.contains("Exported Mix"));

    let imported_m3u8 = engine
        .import_personal_playlist(m3u8, "Fallback".to_string())
        .await
        .expect("import m3u8");
    assert_eq!(imported_m3u8.name, "Exported Mix");
    assert_eq!(imported_m3u8.tracks.len(), 3);

    let imported_json = engine
        .import_personal_playlist(json, "Fallback".to_string())
        .await
        .expect("import json");
    assert_eq!(imported_json.name, "Exported Mix");
    assert_eq!(imported_json.tracks.len(), 3);

    let deduped = engine
        .deduplicate_personal_playlist(imported_json.id.clone())
        .await
        .expect("deduplicate personal playlist");
    assert_eq!(deduped.removed_count, 1);
    assert_eq!(deduped.playlist.tracks.len(), 2);
    assert_eq!(deduped.playlist.tracks[0].id, "test-track-1");
    assert_eq!(deduped.playlist.tracks[1].id, "local:%2Fmusic%2Fsong.flac");

    let _ = fs::remove_dir_all(&base_dir);
}

#[tokio::test]
async fn reorder_personal_playlist_track_moves_persists_and_rejects_out_of_bounds() {
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| d.as_nanos());
    let base_dir = std::env::temp_dir().join(format!(
        "sonata_android_reorder_test_{}_{}",
        std::process::id(),
        nanos
    ));
    let cfg_dir = base_dir.join("cfg");
    let cache_dir = base_dir.join("cache");
    let engine = SonataAndroidEngine::new(
        cfg_dir.to_string_lossy().into_owned(),
        cache_dir.to_string_lossy().into_owned(),
    )
    .expect("engine init");

    let playlist = engine
        .create_personal_playlist("Reorder Test".to_string())
        .await
        .expect("create playlist");
    for n in 1..=3 {
        engine
            .add_track_to_personal_playlist(
                playlist.id.clone(),
                AndroidTrack {
                    id: format!("test-track-{n}"),
                    title: format!("Test Title {n}"),
                    artist: "Test Artist".to_string(),
                    album: "Test Album".to_string(),
                    duration_secs: Some(180),
                    thumbnail_url: None,
                    liked: false,
                    album_id: None,
                    is_explicit: false,
                },
            )
            .await
            .expect("add track");
    }

    let moved = engine
        .reorder_personal_playlist_track(playlist.id.clone(), 2, 0)
        .await
        .expect("reorder");
    let ids: Vec<&str> = moved.tracks.iter().map(|t| t.id.as_str()).collect();
    assert_eq!(ids, ["test-track-3", "test-track-1", "test-track-2"]);

    let listed = engine.list_personal_playlists().await.expect("list");
    let persisted = listed
        .iter()
        .find(|p| p.id == playlist.id)
        .expect("persisted playlist");
    let persisted_ids: Vec<&str> = persisted.tracks.iter().map(|t| t.id.as_str()).collect();
    assert_eq!(persisted_ids, ids);

    assert!(engine
        .reorder_personal_playlist_track(playlist.id.clone(), 3, 0)
        .await
        .is_err());
    assert!(engine
        .reorder_personal_playlist_track(playlist.id.clone(), 0, u32::MAX)
        .await
        .is_err());
    assert!(engine
        .reorder_personal_playlist_track("missing-playlist".to_string(), 0, 1)
        .await
        .is_err());

    let unchanged = engine
        .list_personal_playlists()
        .await
        .expect("list after errors");
    let unchanged_ids: Vec<&str> = unchanged
        .iter()
        .find(|p| p.id == playlist.id)
        .expect("playlist")
        .tracks
        .iter()
        .map(|t| t.id.as_str())
        .collect();
    assert_eq!(unchanged_ids, ids);

    // Unauthenticated dislike & artist subscription calls fail locally without network calls.
    assert!(engine
        .set_dislike_status("test-track-1".to_string(), true)
        .await
        .is_err());
    assert!(engine
        .set_dislike_status("test-track-1".to_string(), false)
        .await
        .is_err());
    assert!(engine
        .set_artist_subscription("UCtestchannel1".to_string(), true)
        .await
        .is_err());
    assert!(engine
        .set_artist_subscription("UCtestchannel1".to_string(), false)
        .await
        .is_err());

    let _ = fs::remove_dir_all(&base_dir);
}

#[tokio::test]
async fn automix_specs_status_cache_dsp_and_transition_plan_roundtrip() {
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| d.as_nanos());
    let base_dir = std::env::temp_dir().join(format!(
        "sonata_android_automix_test_{}_{}",
        std::process::id(),
        nanos
    ));
    let cfg_dir = base_dir.join("cfg");
    let cache_dir = base_dir.join("cache");
    let engine = SonataAndroidEngine::new(
        cfg_dir.to_string_lossy().into_owned(),
        cache_dir.to_string_lossy().into_owned(),
    )
    .expect("engine init");

    let hf_status = engine
        .get_hf_models_status(false)
        .await
        .expect("hf models status");
    assert_eq!(hf_status.len(), 3);

    let analysis = AndroidTrackAnalysis {
        track_id: "test-track-1".to_string(),
        analysis_version: core_automix::AUTOMIX_ANALYSIS_VERSION,
        duration_secs: 180.0,
        bpm: Some(120.0),
        beats_secs: (0..360).map(|i| (i as f64) * 0.5).collect(),
        downbeats_secs: (0..90).map(|i| (i as f64) * 2.0).collect(),
        vocal_activity: vec![0.1; 180],
        intro_end_secs: Some(8.0),
        outro_start_secs: Some(164.0),
        loudness_rms_db: -11.5,
        camelot_key: Some("8A".to_string()),
        model_version: Some(core_automix::BEAT_THIS_MODEL_VERSION),
        analyzed_at: 1_700_000_000,
    };
    engine
        .save_track_analysis_with_key(analysis.clone(), "track one|test artist".to_string())
        .await
        .expect("save analysis");
    let loaded = engine
        .get_cached_track_analysis("test-track-1".to_string())
        .await
        .expect("cached analysis exists");
    assert_eq!(loaded, analysis);

    let clap = AndroidClapAnalysis {
        model_version: core_automix::CLAP_AUDIO_MODEL_VERSION,
        embedding: vec![0.125; core_automix::CLAP_EMBEDDING_DIM],
        top_anchors: vec![AndroidAnchorScore {
            label: "chill".to_string(),
            score: 0.85,
        }],
    };
    engine
        .save_clap_embedding(
            "test-track-1".to_string(),
            "track one|test artist".to_string(),
            clap.clone(),
        )
        .await
        .expect("save clap embedding");
    let loaded_clap = engine
        .get_clap_embedding("test-track-1".to_string())
        .await
        .expect("get clap embedding")
        .expect("cached clap exists");
    assert_eq!(
        loaded_clap.embedding.len(),
        core_automix::CLAP_EMBEDDING_DIM
    );
    assert_eq!(loaded_clap.top_anchors.len(), 1);

    let clap_mel = engine
        .compute_clap_mel_features(vec![0.1f32; 48_000], 48_000)
        .await
        .expect("compute clap mel");
    assert!(clap_mel.frames > 0);
    assert_eq!(clap_mel.n_mels, core_automix::dsp::CLAP_N_MELS as u32);
    assert_eq!(clap_mel.sample_rate, core_automix::dsp::CLAP_SAMPLE_RATE);

    let mono_le = f32_slice_to_le_bytes(&vec![0.2f32; 22_050]);
    let mel = engine.compute_sonata_mel(mono_le.clone()).await;
    assert!(mel.frames > 0);
    assert_eq!(mel.n_mels, 128);
    assert_eq!(mel.data.len(), (mel.frames as usize) * 128 * 4);

    let finished = engine
        .finish_beat_this_and_vad_analysis(
            "test-track-2".to_string(),
            4.0,
            -12.0,
            Some("8A".to_string()),
            vec![-2.0; 200],
            vec![-2.0; 200],
            vec![0.05, 0.8, 0.9, 0.1],
            1.0,
        )
        .await
        .expect("finish beat_this and vad analysis");
    assert_eq!(finished.track_id, "test-track-2");
    assert_eq!(
        finished.model_version,
        Some(core_automix::BEAT_THIS_MODEL_VERSION)
    );
    assert_eq!(finished.intro_end_secs, Some(1.0));
    assert_eq!(finished.outro_start_secs, Some(3.0));

    let counts = engine.get_model_analysis_counts().await;
    assert_eq!(counts.clap_count, 1);
    assert_eq!(counts.discovery_candidate_count, 0);

    let bad_download = engine
        .download_or_update_hf_model("nonexistent".to_string(), false)
        .await;
    assert!(bad_download.is_err());

    let bounds = engine
        .compute_intro_outro_and_rms(mono_le, vec![0.1; 10], 10.0)
        .await;
    assert!(bounds.loudness_rms_db > -20.0 && bounds.loudness_rms_db < 0.0);

    let t1 = AndroidTrack {
        id: "test-track-1".to_string(),
        title: "Track One".to_string(),
        artist: "Test Artist".to_string(),
        album: "Album A".to_string(),
        duration_secs: Some(180),
        thumbnail_url: None,
        liked: false,
        album_id: None,
        is_explicit: false,
    };
    let t2 = AndroidTrack {
        id: "test-track-2".to_string(),
        title: "Track Two".to_string(),
        artist: "Test Artist".to_string(),
        album: "Album B".to_string(),
        duration_secs: Some(180),
        thumbnail_url: None,
        liked: false,
        album_id: None,
        is_explicit: false,
    };

    engine
        .record_play_outcome(t1.clone(), "local".to_string(), 175, Some(14), true, None)
        .await
        .expect("record play");
    engine
        .sync_track_feedback(
            t2.id.clone(),
            t2.title.clone(),
            t2.artist.clone(),
            false,
            true,
        )
        .await
        .expect("sync dislike");
    engine
        .checkpoint_stats_db()
        .await
        .expect("checkpoint stats");

    let mixes = engine
        .get_personal_mixes(
            vec![t1.clone(), t2.clone()],
            vec![],
            vec![t2.id.clone()],
            Some(14),
            true,
            "YouTubeMusic:false".to_string(),
            true,
        )
        .await
        .expect("generate mixes");
    assert!(!mixes.is_empty());
    for mix in &mixes {
        assert!(
            mix.tracks.iter().all(|mt| mt.track.id != t2.id),
            "disliked track must be excluded from mixes"
        );
    }

    let fallback = engine
        .plan_automix_transition(
            false,
            6,
            false,
            false,
            0,
            false,
            Some(0),
            Some(1),
            Some(t1.clone()),
            Some(t2.clone()),
            180.0,
            Some(180.0),
            Some(analysis.clone()),
            Some(analysis.clone()),
        )
        .await;
    assert_eq!(fallback.kind, "plain_crossfade_fallback");

    let beat_plan = engine
        .plan_automix_transition(
            true,
            8,
            false,
            false,
            0,
            false,
            Some(0),
            Some(1),
            Some(t1),
            Some(t2),
            180.0,
            Some(180.0),
            Some(analysis.clone()),
            Some(analysis),
        )
        .await;
    assert_eq!(beat_plan.kind, "beat_aligned_crossfade");
    assert!(beat_plan.overlap_secs >= 2.0 && beat_plan.overlap_secs <= 12.0);
    assert!((beat_plan.tempo_ramp_start_ratio - beat_plan.tempo_ratio).abs() < 1e-6);

    let loop_plan = AndroidTransitionPlan::from(TransitionPlan {
        kind: TransitionKind::LoopMix,
        out_cue_secs: 164.0,
        in_cue_secs: 4.0,
        overlap_secs: 8.0,
        tempo_ratio: 1.02,
        tempo_ramp_start_ratio: 1.02,
        vocal_clash_avoided: true,
        out_bpm: Some(120.0),
        in_bpm: Some(122.4),
        loop_mix: Some(sonata_core::automix::LoopMixPlan {
            bar_count: 2,
            loop_start_secs: 164.0,
            loop_end_secs: 168.0,
            repeat_count: 2,
            target_duration_secs: 8.0,
            vocal_activity_avg: 0.08,
        }),
        out_camelot_key: None,
        in_camelot_key: None,
        harmonic_compatible: None,
        reason: "loopmix_instrumental_outro".to_string(),
    });
    assert_eq!(loop_plan.kind, "loop_mix");
    assert_eq!(loop_plan.loop_mix_bars, Some(2));
    assert_eq!(loop_plan.loop_start_secs, Some(164.0));
    assert_eq!(loop_plan.loop_end_secs, Some(168.0));
    assert!((loop_plan.tempo_ramp_start_ratio - 1.02).abs() < 1e-6);

    let _ = fs::remove_dir_all(&base_dir);
}

#[tokio::test]
async fn resolve_stream_enforces_post_dns_lan_http_validation() {
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| d.as_nanos());
    let base_dir = std::env::temp_dir().join(format!(
        "sonata_android_resolve_stream_lan_http_{}_{}",
        std::process::id(),
        nanos
    ));
    let engine = SonataAndroidEngine::new(
        base_dir.join("config").to_string_lossy().into_owned(),
        base_dir.join("cache").to_string_lossy().into_owned(),
    )
    .expect("create android engine");

    // Persist a credentialed cleartext HTTP profile whose hostname passes sync checks when
    // allow_insecure_lan_http=true (simulating DNS rebinding after save) so resolve_stream
    // must enforce async post-DNS validate_server_transport and reject it.
    let invalid_http: ServerProfile = AndroidServerProfile {
        id: "jf-invalid-http".to_string(),
        kind: AndroidServerKind::Jellyfin,
        name: "Invalid HTTP".to_string(),
        base_url: "http://nonexistent.invalid:8096".to_string(),
        enabled: true,
        username: Some("test-user".to_string()),
        password: None,
        api_key: None,
        access_token: Some("test-token-1".to_string()),
        user_id: Some("test-user-1".to_string()),
        bearer_token: None,
        library_ids: vec![],
        share: None,
        domain: None,
        local_mount_path: None,
        allow_insecure_lan_http: true,
    }
    .into();
    let lan_http: ServerProfile = AndroidServerProfile {
        id: "jf-lan-http".to_string(),
        kind: AndroidServerKind::Jellyfin,
        name: "Loopback HTTP".to_string(),
        base_url: "http://127.0.0.1:8096".to_string(),
        enabled: true,
        username: Some("test-user".to_string()),
        password: None,
        api_key: None,
        access_token: Some("test-token-1".to_string()),
        user_id: Some("test-user-1".to_string()),
        bearer_token: None,
        library_ids: vec![],
        share: None,
        domain: None,
        local_mount_path: None,
        allow_insecure_lan_http: true,
    }
    .into();
    save_server_profiles(&engine.paths, &[invalid_http, lan_http])
        .expect("persist server profiles");

    let blocked_track = AndroidTrack {
        id: "jellyfin:jf-invalid-http:test-track-1".to_string(),
        title: "Test Track".to_string(),
        artist: "Test Artist".to_string(),
        album: "Test Album".to_string(),
        duration_secs: Some(180),
        thumbnail_url: None,
        liked: false,
        album_id: None,
        is_explicit: false,
    };
    assert!(
        engine.resolve_stream(blocked_track).await.is_err(),
        "resolve_stream must reject cleartext HTTP host failing post-DNS LAN check"
    );

    let lan_track = AndroidTrack {
        id: "jellyfin:jf-lan-http:test-track-1".to_string(),
        title: "Test Track".to_string(),
        artist: "Test Artist".to_string(),
        album: "Test Album".to_string(),
        duration_secs: Some(180),
        thumbnail_url: None,
        liked: false,
        album_id: None,
        is_explicit: false,
    };
    let resolved = engine
        .resolve_stream(lan_track)
        .await
        .expect("loopback HTTP with opt-in should resolve");
    assert!(resolved.url.starts_with("http://127.0.0.1:8096/"));

    let _ = fs::remove_dir_all(&base_dir);
}

#[tokio::test]
async fn save_cached_json_concurrent_writes_and_playlist_cache_invalidation() {
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| d.as_nanos());
    let base_dir = std::env::temp_dir().join(format!(
        "sonata_android_cached_json_concurrency_{}_{}",
        std::process::id(),
        nanos
    ));
    let engine = SonataAndroidEngine::new(
        base_dir.join("config").to_string_lossy().into_owned(),
        base_dir.join("cache").to_string_lossy().into_owned(),
    )
    .expect("create android engine");

    let dir = engine.paths.cache_dir.clone();
    let handles: Vec<_> = (0..8)
        .map(|i| {
            let dir_clone = dir.clone();
            std::thread::spawn(move || {
                for j in 0..10 {
                    let playlists = vec![AndroidPlaylist {
                        id: format!("VLPL-{i}-{j}"),
                        name: format!("Test Playlist {i}-{j}"),
                        thumbnail_url: None,
                        is_owned: true,
                    }];
                    save_cached_json_in(&dir_clone, CACHE_PLAYLISTS_FILE, &playlists);
                }
            })
        })
        .collect();
    for handle in handles {
        handle.join().expect("writer thread join");
    }

    let loaded: Vec<AndroidPlaylist> =
        load_cached_json_from(&dir, CACHE_PLAYLISTS_FILE).expect("valid json after race");
    assert_eq!(loaded.len(), 1);

    // No leftover .tmp files should remain in cache_dir.
    let leftover_tmps: Vec<_> = fs::read_dir(&dir)
        .expect("read cache dir")
        .flatten()
        .filter(|e| e.file_name().to_string_lossy().ends_with(".tmp"))
        .collect();
    assert!(
        leftover_tmps.is_empty(),
        "expected zero leftover .tmp files, found: {leftover_tmps:?}"
    );

    engine.invalidate_cached_playlists().await;
    assert!(
        !dir.join(CACHE_PLAYLISTS_FILE).exists(),
        "invalidate_cached_playlists must remove stale android_playlists.json"
    );

    engine
        .set_ytm_cookie_header("SAPISID=test_sapisid_cookie".to_string())
        .await
        .unwrap();
    assert!(engine.is_signed_in());
    engine.sign_out().await;
    assert!(!engine.is_signed_in());

    let _ = fs::remove_dir_all(&base_dir);
}

#[test]
fn ffi_flac_header_and_lyrics_parsers_delegate_to_core() {
    let mut flac = Vec::new();
    flac.extend_from_slice(b"fLaC");
    // STREAMINFO (34 bytes, non-last): 44100 Hz, 2 ch, 16-bit, 8_820_000 samples (200s)
    flac.extend_from_slice(&[0x00, 0x00, 0x00, 34]);
    let mut streaminfo = [0u8; 34];
    streaminfo[10] = 0x0A;
    streaminfo[11] = 0xC4;
    streaminfo[12] = 0x42;
    streaminfo[13] = 0xF0;
    let total_samples: u64 = 8_820_000;
    streaminfo[14] = ((total_samples >> 24) & 0xFF) as u8;
    streaminfo[15] = ((total_samples >> 16) & 0xFF) as u8;
    streaminfo[16] = ((total_samples >> 8) & 0xFF) as u8;
    streaminfo[17] = (total_samples & 0xFF) as u8;
    flac.extend_from_slice(&streaminfo);

    // VORBIS_COMMENT (non-last)
    let mut vc = Vec::new();
    vc.extend_from_slice(&4u32.to_le_bytes());
    vc.extend_from_slice(b"Lavf");
    let comments = [
        "TITLE=Test Track",
        "ARTIST=Test Artist",
        "ALBUM=Test Album",
        "LYRICS=[00:02.00] First line",
    ];
    vc.extend_from_slice(&(comments.len() as u32).to_le_bytes());
    for c in comments {
        vc.extend_from_slice(&(c.len() as u32).to_le_bytes());
        vc.extend_from_slice(c.as_bytes());
    }
    flac.push(0x04);
    flac.push(((vc.len() >> 16) & 0xFF) as u8);
    flac.push(((vc.len() >> 8) & 0xFF) as u8);
    flac.push((vc.len() & 0xFF) as u8);
    flac.extend_from_slice(&vc);

    // PICTURE (last)
    let mut pic = Vec::new();
    pic.extend_from_slice(&3u32.to_be_bytes());
    pic.extend_from_slice(&9u32.to_be_bytes());
    pic.extend_from_slice(b"image/png");
    pic.extend_from_slice(&0u32.to_be_bytes()); // desc len
    pic.extend_from_slice(&[0u8; 16]); // dimensions
    let payload = [0x89u8, b'P', b'N', b'G'];
    pic.extend_from_slice(&(payload.len() as u32).to_be_bytes());
    pic.extend_from_slice(&payload);
    flac.push(0x86);
    flac.push(((pic.len() >> 16) & 0xFF) as u8);
    flac.push(((pic.len() >> 8) & 0xFF) as u8);
    flac.push((pic.len() & 0xFF) as u8);
    flac.extend_from_slice(&pic);

    let meta_no_pic = parse_flac_header(flac.clone(), false).expect("FLAC header without picture");
    assert_eq!(meta_no_pic.title.as_deref(), Some("Test Track"));
    assert_eq!(meta_no_pic.artist.as_deref(), Some("Test Artist"));
    assert_eq!(meta_no_pic.album.as_deref(), Some("Test Album"));
    assert_eq!(meta_no_pic.duration_secs, Some(200));
    assert_eq!(meta_no_pic.sample_rate_hz, 44_100);
    assert_eq!(meta_no_pic.channels, 2);
    assert_eq!(meta_no_pic.bits_per_sample, 16);
    assert_eq!(meta_no_pic.lyrics.as_deref(), Some("[00:02.00] First line"));
    assert!(meta_no_pic.has_picture_block);
    assert!(meta_no_pic.picture_bytes.is_none());

    let meta_with_pic = parse_flac_header(flac, true).expect("FLAC header with picture");
    assert_eq!(meta_with_pic.picture_mime.as_deref(), Some("image/png"));
    assert_eq!(meta_with_pic.picture_bytes.as_deref(), Some(&payload[..]));

    // LRC with [offset:500], multi-timestamp, and word tags
    let synced = parse_lyrics_text(
        "[ar:Test Artist]\n[offset:500]\n[00:02.50][01:00.00] Hello <00:03.00>world <00:03.50>now"
            .to_string(),
    );
    assert_eq!(synced.len(), 2);
    assert!((synced[0].time_secs - 2.0).abs() < 0.02);
    assert_eq!(synced[0].text, "Hello world now");
    assert_eq!(synced[0].words.len(), 2);
    assert!((synced[1].time_secs - 59.5).abs() < 0.02);

    // Inline background vocals split
    let inline = parse_lyrics_text(
        "[00:04.50] Main lyric (echo line)\n[00:08.50] Next line word(s)".to_string(),
    );
    assert_eq!(inline.len(), 3);
    assert_eq!(inline[0].text, "Main lyric");
    assert_eq!(inline[1].text, "(echo line)");
    assert_eq!(inline[2].text, "Next line word(s)");

    // Plain fallback
    let plain = parse_lyrics_text("Line one\nLine two".to_string());
    assert_eq!(plain.len(), 2);
    assert_eq!(plain[0].time_secs, -1.0);
    assert_eq!(plain[0].text, "Line one");

    // TTML karaoke + x-bg + counter-voice
    let ttml = r#"
        <tt xmlns="http://www.w3.org/ns/ttml" xmlns:ttm="http://www.w3.org/ns/ttml#metadata">
          <head><metadata>
            <ttm:agent type="person" xml:id="v1"/>
            <ttm:agent type="person" xml:id="v2"/>
          </metadata></head>
          <body><div>
            <p begin="2.10" end="4.60" ttm:agent="v1">
              <span begin="2.10" end="2.60">Hello</span> <span begin="2.60" end="4.60">world</span>
              <span ttm:role="x-bg"><span begin="3.80" end="4.50">(echo)</span></span>
            </p>
            <p begin="5.00" end="6.50" ttm:agent="v2">
              <span begin="5.00" end="6.50">Reply</span>
            </p>
          </div></body>
        </tt>
    "#;
    let ttml_lines = parse_ttml_lyrics(ttml.to_string());
    assert_eq!(ttml_lines.len(), 3);
    assert_eq!(ttml_lines[0].text, "Hello world");
    assert_eq!(ttml_lines[0].words.len(), 2);
    assert!(!ttml_lines[0].is_counter_voice);
    assert_eq!(ttml_lines[1].text, "(echo)");
    assert_eq!(ttml_lines[2].text, "Reply");
    assert!(ttml_lines[2].is_counter_voice);
}

#[tokio::test]
async fn catalog_router_enforces_zero_ytm_leakage_when_tidal_or_qobuz_active() {
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap_or_default()
        .as_nanos();
    let dir = std::env::temp_dir().join(format!("sonata_android_router_isolation_{nanos}"));
    let cfg = dir.join("cfg").to_string_lossy().to_string();
    let cache = dir.join("cache").to_string_lossy().to_string();
    let engine = SonataAndroidEngine::new(cfg, cache).expect("engine init");

    // Even if YTM cookies were previously set, switching active provider to Tidal or Qobuz
    // MUST block all YTM discovery, radio, history, like, and music-video calls.
    for provider in [AndroidCatalogProvider::Tidal, AndroidCatalogProvider::Qobuz] {
        let state = engine
            .set_active_provider(provider)
            .await
            .expect("switch active provider");
        assert_eq!(state.active_provider, provider);
        assert!(!state.capabilities.supports_music_video);
        assert!(!state.capabilities.supports_remote_history);

        assert!(matches!(
            engine.fetch_home_feed().await,
            Err(SonataAndroidError::AuthRequired { .. })
        ));
        assert!(matches!(
            engine.fetch_explore_feed().await,
            Err(SonataAndroidError::AuthRequired { .. })
        ));
        assert!(matches!(
            engine.fetch_radio_mixes().await,
            Err(SonataAndroidError::AuthRequired { .. })
        ));
        assert!(matches!(
            engine.search_songs("daft punk".to_string()).await,
            Err(SonataAndroidError::AuthRequired { .. })
        ));
        assert!(engine
            .fetch_listening_history()
            .await
            .expect("non-ytm history is local-only")
            .is_empty());
        assert!(!engine
            .remove_from_listening_history("dQw4w9WgXcQ".to_string())
            .await
            .expect("history removal blocked"));
        engine
            .report_playback("dQw4w9WgXcQ".to_string(), None, Some(180))
            .await
            .expect("playback telemetry no-ops when non-ytm active");
        let ytm_track = AndroidTrack {
            id: "dQw4w9WgXcQ".to_string(),
            title: "Never Gonna Give You Up".to_string(),
            artist: "Rick Astley".to_string(),
            album: String::new(),
            duration_secs: Some(213),
            thumbnail_url: None,
            liked: false,
            album_id: None,
            is_explicit: false,
        };
        assert!(engine
            .resolve_music_video_candidate(ytm_track.clone())
            .await
            .is_none());
        assert!(engine
            .resolve_explicit_counterpart(ytm_track)
            .await
            .is_none());
    }

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn converts_multi_provider_lyrics_results_for_word_line_and_plain() {
    use sonata_core::lyrics::{
        LyricLine, LyricVoice, LyricWord, LyricsProviderResult, LyricsSyncKind,
    };

    let word_res = AndroidLyricsProviderResult::from(LyricsProviderResult {
        provider_id: "lrcred".to_string(),
        provider_name: "lrc.red".to_string(),
        sync_kind: LyricsSyncKind::WordSynced,
        lines: vec![LyricLine {
            time_secs: 1.5,
            text: "Hello world".to_string(),
            words: vec![
                LyricWord {
                    start_secs: 1.5,
                    end_secs: Some(2.0),
                    text: "Hello".to_string(),
                },
                LyricWord {
                    start_secs: 2.0,
                    end_secs: Some(2.5),
                    text: "world".to_string(),
                },
            ],
            voice: LyricVoice::Lead,
        }],
        plain_lyrics: vec!["Hello world".to_string()],
        score: 500,
    });
    assert_eq!(word_res.provider_id, "lrcred");
    assert_eq!(word_res.sync_kind, AndroidLyricsSyncKind::WordSynced);
    assert!(word_res.is_synced);
    assert!(word_res.is_word_synced);
    assert_eq!(word_res.lines.len(), 1);
    assert_eq!(word_res.lines[0].words.len(), 2);

    let plain_res = AndroidLyricsProviderResult::from(LyricsProviderResult {
        provider_id: "lyricsovh".to_string(),
        provider_name: "Lyrics.ovh".to_string(),
        sync_kind: LyricsSyncKind::Plain,
        lines: Vec::new(),
        plain_lyrics: vec!["Line one".to_string(), "Line two".to_string()],
        score: 20,
    });
    assert_eq!(plain_res.sync_kind, AndroidLyricsSyncKind::Plain);
    assert!(!plain_res.is_synced);
    assert!(!plain_res.is_word_synced);
    assert_eq!(plain_res.lines.len(), 2);
    assert!((plain_res.lines[0].time_secs - (-1.0)).abs() < 0.001);
    assert_eq!(plain_res.plain_lyrics, vec!["Line one", "Line two"]);
}

#[tokio::test]
async fn disabled_or_signed_out_providers_never_interact_with_ytm() {
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap_or_default()
        .as_nanos();
    let dir = std::env::temp_dir().join(format!("sonata_android_strict_disable_{nanos}"));
    let cfg = dir.join("cfg").to_string_lossy().to_string();
    let cache = dir.join("cache").to_string_lossy().to_string();
    let engine = SonataAndroidEngine::new(cfg, cache).expect("engine init");

    // Default state: YouTube Music is NOT signed in -> every YTM endpoint must be disabled.
    assert!(!engine.is_signed_in());
    assert!(!engine.warm_cipher_solver().await);
    assert!(matches!(
        engine.fetch_home_feed().await,
        Err(SonataAndroidError::AuthRequired { .. })
    ));
    assert!(matches!(
        engine.fetch_explore_feed().await,
        Err(SonataAndroidError::AuthRequired { .. })
    ));
    assert!(matches!(
        engine.search_songs("daft punk".to_string()).await,
        Err(SonataAndroidError::AuthRequired { .. })
    ));
    assert!(matches!(
        engine.fetch_home_mood_chips().await,
        Err(SonataAndroidError::AuthRequired { .. })
    ));
    let ytm_track = AndroidTrack {
        id: "dQw4w9WgXcQ".to_string(),
        title: "Never Gonna Give You Up".to_string(),
        artist: "Rick Astley".to_string(),
        album: String::new(),
        duration_secs: Some(213),
        thumbnail_url: None,
        liked: false,
        album_id: None,
        is_explicit: false,
    };
    assert!(matches!(
        engine.resolve_stream(ytm_track.clone()).await,
        Err(SonataAndroidError::AuthRequired { .. })
    ));
    assert!(matches!(
        engine.resolve_recovery(ytm_track.clone()).await,
        Err(SonataAndroidError::AuthRequired { .. })
    ));
    assert!(engine
        .resolve_lossless_download(ytm_track.clone(), true)
        .await
        .expect("lossless download returns None when YTM disabled")
        .is_none());
    assert!(matches!(
        engine.set_playlist_saved("PL123".to_string(), true).await,
        Err(SonataAndroidError::AuthRequired { .. })
    ));
    assert!(matches!(
        engine.delete_playlist("PL123".to_string()).await,
        Err(SonataAndroidError::AuthRequired { .. })
    ));
    assert!(engine.fetch_saved_albums().await.unwrap().is_empty());
    assert!(engine.fetch_followed_artists().await.unwrap().is_empty());

    // Even if YTM cookies exist, switching active provider to Deezer completely disables YTM.
    engine
        .set_ytm_cookie_header("SAPISID=test_cookie_value".to_string())
        .await
        .expect("set ytm cookie");
    assert!(engine.is_signed_in());
    engine
        .set_active_provider(AndroidCatalogProvider::Deezer)
        .await
        .expect("switch to deezer");
    assert!(!engine.warm_cipher_solver().await);
    assert!(matches!(
        engine.resolve_stream(ytm_track.clone()).await,
        Err(SonataAndroidError::AuthRequired { .. })
    ));
    assert!(engine
        .resolve_lossless_download(ytm_track, true)
        .await
        .expect("no YTM opus fallback when Deezer active")
        .is_none());

    let _ = std::fs::remove_dir_all(&dir);
}

fn new_phase04_test_engine(prefix: &str) -> (SonataAndroidEngine, std::path::PathBuf) {
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| d.as_nanos());
    let dir = std::env::temp_dir().join(format!("{prefix}_{}_{}", std::process::id(), nanos));
    let cfg = dir.join("cfg").to_string_lossy().into_owned();
    let cache = dir.join("cache").to_string_lossy().into_owned();
    let engine = SonataAndroidEngine::new(cfg, cache).expect("engine init");
    (engine, dir)
}

fn phase04_track(
    id: &str,
    title: &str,
    artist: &str,
    album: &str,
    duration_secs: Option<u64>,
) -> AndroidTrack {
    AndroidTrack {
        id: id.to_string(),
        title: title.to_string(),
        artist: artist.to_string(),
        album: album.to_string(),
        duration_secs,
        thumbnail_url: None,
        liked: false,
        album_id: None,
        is_explicit: false,
    }
}

#[tokio::test]
async fn listening_stats_filter_all_four_windows_and_infer_all_source_tags() {
    let (engine, dir) = new_phase04_test_engine("sonata_android_stats_windows");
    let now = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .expect("unix clock")
        .as_secs();
    let day = 86_400u64;

    let samples = vec![
        (
            phase04_track("yt_week", "Song Week", "Artist A", "Album 1", Some(240)),
            "",
            240u64,
            now - 120,
        ),
        (
            phase04_track("local:2", "Song Month", "Artist B", "Album 2", Some(180)),
            "",
            180u64,
            now - 15 * day,
        ),
        (
            phase04_track(
                "jellyfin:srv:3",
                "Song Year",
                "Artist A",
                "Album 3",
                Some(300),
            ),
            "",
            300u64,
            now - 120 * day,
        ),
        (
            phase04_track(
                "subsonic:srv:4",
                "Song Old Sub",
                "Artist C",
                "Album 4",
                Some(120),
            ),
            "",
            120u64,
            now - 400 * day,
        ),
        (
            phase04_track(
                "smb:nas:5",
                "Song Old Smb",
                "Artist D",
                "Album 5",
                Some(120),
            ),
            "",
            120u64,
            now - 410 * day,
        ),
        (
            phase04_track(
                "webdav:dav:6",
                "Song Old Dav",
                "Artist E",
                "Album 6",
                Some(120),
            ),
            "",
            120u64,
            now - 420 * day,
        ),
        (
            phase04_track(
                "jiosaavn:7",
                "Song Old Jio",
                "Artist F",
                "Album 7",
                Some(120),
            ),
            "",
            120u64,
            now - 430 * day,
        ),
    ];

    for (track, tag, secs, ts) in samples {
        engine
            .record_listening_stat(track, tag.to_string(), secs, Some(ts))
            .await
            .expect("record stat");
    }

    let week = engine
        .query_listening_stats(AndroidStatsWindow::Week)
        .await
        .expect("week");
    assert_eq!(week.total_plays, 1);
    assert_eq!(week.total_minutes, 4);
    assert_eq!(week.unique_tracks, 1);
    assert_eq!(week.unique_artists, 1);
    assert!(week.streak_days >= 1);
    assert_eq!(week.top_artists.len(), 1);
    assert_eq!(week.top_tracks.len(), 1);
    assert_eq!(week.top_albums.len(), 1);
    assert_eq!(week.source_breakdown[0].source_tag, "YTM");

    let month = engine
        .query_listening_stats(AndroidStatsWindow::Month)
        .await
        .expect("month");
    assert_eq!(month.total_plays, 2);
    assert_eq!(month.total_minutes, 7);
    assert_eq!(month.unique_artists, 2);
    assert!(month
        .source_breakdown
        .iter()
        .any(|s| s.source_tag == "LOC" && s.plays == 1));

    let year = engine
        .query_listening_stats(AndroidStatsWindow::Year)
        .await
        .expect("year");
    assert_eq!(year.total_plays, 3);
    assert_eq!(year.total_minutes, 12);
    assert!(year
        .source_breakdown
        .iter()
        .any(|s| s.source_tag == "JFN" && s.plays == 1));
    assert_eq!(year.top_artists[0].artist, "Artist A");
    assert_eq!(year.top_artists[0].plays, 2);

    let all = engine
        .query_listening_stats(AndroidStatsWindow::AllTime)
        .await
        .expect("all time");
    assert_eq!(all.total_plays, 7);
    assert_eq!(all.total_minutes, 20);
    assert_eq!(all.unique_tracks, 7);
    assert_eq!(all.unique_artists, 6);
    for expected_tag in ["YTM", "LOC", "JFN", "SUB", "SMB", "DAV", "JIO"] {
        assert!(
            all.source_breakdown
                .iter()
                .any(|s| s.source_tag == expected_tag && s.plays == 1),
            "missing source tag {expected_tag} in {:?}",
            all.source_breakdown
                .iter()
                .map(|s| &s.source_tag)
                .collect::<Vec<_>>()
        );
    }

    let _ = std::fs::remove_dir_all(&dir);
}

#[tokio::test]
async fn personal_playlist_crud_errors_json_array_import_and_idempotent_dedup() {
    let (engine, dir) = new_phase04_test_engine("sonata_android_playlist_edge");

    assert!(engine
        .create_personal_playlist("   ".to_string())
        .await
        .is_err());
    let created = engine
        .create_personal_playlist("Night Drive".to_string())
        .await
        .expect("create");
    assert!(engine
        .rename_personal_playlist(created.id.clone(), "   ".to_string())
        .await
        .is_err());
    assert!(engine
        .rename_personal_playlist("personal:missing".to_string(), "New".to_string())
        .await
        .is_err());
    assert!(engine
        .add_track_to_personal_playlist(
            "personal:missing".to_string(),
            phase04_track("t0", "Zero", "Artist", "Album", Some(120)),
        )
        .await
        .is_err());
    assert!(engine
        .remove_track_from_personal_playlist("personal:missing".to_string(), "t0".to_string())
        .await
        .is_err());
    assert!(engine
        .deduplicate_personal_playlist("personal:missing".to_string())
        .await
        .is_err());
    assert!(engine
        .import_personal_playlist("   \n ".to_string(), "Fallback".to_string())
        .await
        .is_err());
    assert!(engine
        .import_personal_playlist("{not valid json".to_string(), "Fallback".to_string())
        .await
        .is_err());
    assert!(engine
        .import_personal_playlist(
            "#EXTM3U\n#PLAYLIST:Empty\n".to_string(),
            "Fallback".to_string()
        )
        .await
        .is_err());

    let tracks = vec![
        phase04_track(
            "t1",
            "Anthem (Official Video)",
            "Test Artist",
            "LP",
            Some(200),
        ),
        phase04_track(
            "t1",
            "Anthem (Official Video)",
            "Test Artist",
            "LP",
            Some(200),
        ),
        phase04_track("t2", "Anthem (Lyric Video)", "test artist", "LP", Some(200)),
        phase04_track("t3", "Closing Ballad", "Test Artist", "LP", Some(180)),
    ];
    let json_envelope = engine
        .export_playlist_json("".to_string(), tracks)
        .await
        .expect("export json");
    let imported = engine
        .import_personal_playlist(json_envelope, "Fallback Mix".to_string())
        .await
        .expect("import with fallback");
    assert_eq!(imported.name, "Fallback Mix");
    assert_eq!(imported.tracks.len(), 4);

    let first_dedup = engine
        .deduplicate_personal_playlist(imported.id.clone())
        .await
        .expect("first dedup");
    assert_eq!(first_dedup.removed_count, 2);
    assert_eq!(
        first_dedup
            .playlist
            .tracks
            .iter()
            .map(|t| t.id.as_str())
            .collect::<Vec<_>>(),
        vec!["t1", "t3"]
    );

    let second_dedup = engine
        .deduplicate_personal_playlist(imported.id.clone())
        .await
        .expect("second dedup");
    assert_eq!(second_dedup.removed_count, 0);

    let _ = std::fs::remove_dir_all(&dir);
}

#[tokio::test]
async fn servers_validation_and_search_all_servers_edge_cases() {
    let (engine, dir) = new_phase04_test_engine("sonata_android_server_edge");

    let empty_name = AndroidServerProfile {
        id: String::new(),
        name: "   ".to_string(),
        kind: AndroidServerKind::Jellyfin,
        base_url: "https://jf.internal".to_string(),
        enabled: true,
        username: None,
        password: None,
        api_key: None,
        access_token: None,
        user_id: None,
        bearer_token: None,
        library_ids: vec![],
        share: None,
        domain: None,
        local_mount_path: None,
        allow_insecure_lan_http: false,
    };
    assert!(engine.upsert_server(empty_name.clone()).await.is_err());

    let empty_url = AndroidServerProfile {
        name: "Valid Name".to_string(),
        base_url: "  ".to_string(),
        ..empty_name.clone()
    };
    assert!(engine.upsert_server(empty_url).await.is_err());

    assert!(matches!(
        engine
            .set_server_enabled("missing-srv".to_string(), false)
            .await,
        Err(SonataAndroidError::NotFound { .. })
    ));
    let after_missing_delete = engine
        .delete_server("missing-srv".to_string())
        .await
        .expect("idempotent delete");
    assert!(after_missing_delete.is_empty());

    let disabled_jf = AndroidServerProfile {
        id: "jf-disabled".to_string(),
        name: "Disabled JF".to_string(),
        kind: AndroidServerKind::Jellyfin,
        base_url: "https://jf.internal".to_string(),
        enabled: false,
        ..empty_name
    };
    engine
        .upsert_server(disabled_jf)
        .await
        .expect("save disabled jf");

    assert!(matches!(
        engine
            .browse_webdav_folder("jf-disabled".to_string(), None)
            .await,
        Err(SonataAndroidError::NotFound { .. })
    ));

    let blank_search = engine
        .search_all_servers("   ".to_string(), 10)
        .await
        .expect("blank search");
    assert!(blank_search.tracks.is_empty());

    let skipped_disabled = engine
        .search_all_servers("Daft".to_string(), 10)
        .await
        .expect("disabled server skipped cleanly");
    assert!(skipped_disabled.tracks.is_empty());

    let _ = std::fs::remove_dir_all(&dir);
}

#[tokio::test]
async fn automix_planner_handles_bypass_branches_and_zero_crossfade_default() {
    let (engine, dir) = new_phase04_test_engine("sonata_android_automix_edge");
    let t1 = phase04_track("t1", "Song 1", "Artist 1", "Album A", Some(180));
    let t2 = phase04_track("t2", "Song 2", "Artist 2", "Album B", Some(180));

    let video_bypass = engine
        .plan_automix_transition(
            true,
            8,
            true,
            false,
            0,
            false,
            Some(0),
            Some(1),
            Some(t1.clone()),
            Some(t2.clone()),
            180.0,
            Some(180.0),
            None,
            None,
        )
        .await;
    assert_eq!(video_bypass.kind, "bypass");

    let excl_bypass = engine
        .plan_automix_transition(
            true,
            8,
            false,
            true,
            0,
            false,
            Some(0),
            Some(1),
            Some(t1.clone()),
            Some(t2.clone()),
            180.0,
            Some(180.0),
            None,
            None,
        )
        .await;
    assert_eq!(excl_bypass.kind, "bypass");

    let repeat_one_bypass = engine
        .plan_automix_transition(
            true,
            8,
            false,
            false,
            1,
            false,
            Some(0),
            Some(1),
            Some(t1.clone()),
            Some(t2.clone()),
            180.0,
            Some(180.0),
            None,
            None,
        )
        .await;
    assert_eq!(repeat_one_bypass.kind, "bypass");

    let no_next_bypass = engine
        .plan_automix_transition(
            true,
            8,
            false,
            false,
            0,
            false,
            Some(0),
            None,
            Some(t1.clone()),
            None,
            180.0,
            None,
            None,
            None,
        )
        .await;
    assert_eq!(no_next_bypass.kind, "bypass");

    let disabled_zero = engine
        .plan_automix_transition(
            false,
            0,
            false,
            false,
            0,
            false,
            Some(0),
            Some(1),
            Some(t1.clone()),
            Some(t2.clone()),
            180.0,
            Some(180.0),
            None,
            None,
        )
        .await;
    assert_eq!(disabled_zero.kind, "bypass");

    let automix_zero_crossfade = engine
        .plan_automix_transition(
            true,
            0,
            false,
            false,
            0,
            false,
            Some(0),
            Some(1),
            Some(t1),
            Some(t2),
            180.0,
            Some(180.0),
            None,
            None,
        )
        .await;
    assert_eq!(automix_zero_crossfade.kind, "plain_crossfade_fallback");
    assert_eq!(automix_zero_crossfade.overlap_secs, 8.0);
    assert_eq!(automix_zero_crossfade.out_cue_secs, 172.0);

    let _ = std::fs::remove_dir_all(&dir);
}

fn crc32_ieee(data: &[u8]) -> u32 {
    let mut crc = 0xFFFF_FFFFu32;
    for &b in data {
        crc ^= b as u32;
        for _ in 0..8 {
            let mask = (crc & 1).wrapping_neg();
            crc = (crc >> 1) ^ (0xEDB8_8320 & mask);
        }
    }
    !crc
}

fn build_stored_zip(entries: &[(&str, &[u8])]) -> Vec<u8> {
    let mut out = Vec::new();
    let mut central = Vec::new();
    for (name, data) in entries {
        let name_bytes = name.as_bytes();
        let crc = crc32_ieee(data);
        let size = data.len() as u32;
        let offset = out.len() as u32;

        // Local file header (stored, method = 0)
        out.extend_from_slice(&0x0403_4B50u32.to_le_bytes());
        out.extend_from_slice(&20u16.to_le_bytes());
        out.extend_from_slice(&0u16.to_le_bytes());
        out.extend_from_slice(&0u16.to_le_bytes());
        out.extend_from_slice(&0u16.to_le_bytes());
        out.extend_from_slice(&0u16.to_le_bytes());
        out.extend_from_slice(&crc.to_le_bytes());
        out.extend_from_slice(&size.to_le_bytes());
        out.extend_from_slice(&size.to_le_bytes());
        out.extend_from_slice(&(name_bytes.len() as u16).to_le_bytes());
        out.extend_from_slice(&0u16.to_le_bytes());
        out.extend_from_slice(name_bytes);
        out.extend_from_slice(data);

        // Central directory file header
        central.extend_from_slice(&0x0201_4B50u32.to_le_bytes());
        central.extend_from_slice(&20u16.to_le_bytes());
        central.extend_from_slice(&20u16.to_le_bytes());
        central.extend_from_slice(&0u16.to_le_bytes());
        central.extend_from_slice(&0u16.to_le_bytes());
        central.extend_from_slice(&0u16.to_le_bytes());
        central.extend_from_slice(&0u16.to_le_bytes());
        central.extend_from_slice(&crc.to_le_bytes());
        central.extend_from_slice(&size.to_le_bytes());
        central.extend_from_slice(&size.to_le_bytes());
        central.extend_from_slice(&(name_bytes.len() as u16).to_le_bytes());
        central.extend_from_slice(&0u16.to_le_bytes());
        central.extend_from_slice(&0u16.to_le_bytes());
        central.extend_from_slice(&0u16.to_le_bytes());
        central.extend_from_slice(&0u16.to_le_bytes());
        central.extend_from_slice(&0u32.to_le_bytes());
        central.extend_from_slice(&offset.to_le_bytes());
        central.extend_from_slice(name_bytes);
    }
    let cd_offset = out.len() as u32;
    let cd_size = central.len() as u32;
    out.extend_from_slice(&central);

    // End of central directory
    out.extend_from_slice(&0x0605_4B50u32.to_le_bytes());
    out.extend_from_slice(&0u16.to_le_bytes());
    out.extend_from_slice(&0u16.to_le_bytes());
    out.extend_from_slice(&(entries.len() as u16).to_le_bytes());
    out.extend_from_slice(&(entries.len() as u16).to_le_bytes());
    out.extend_from_slice(&cd_size.to_le_bytes());
    out.extend_from_slice(&cd_offset.to_le_bytes());
    out.extend_from_slice(&0u16.to_le_bytes());
    out
}

#[tokio::test]
async fn typed_extensions_snapshot_config_priority_actions_and_logs() {
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| d.as_nanos());
    let dir = std::env::temp_dir().join(format!(
        "sonata_android_ext_typed_{}_{}",
        std::process::id(),
        nanos
    ));
    let cfg = dir.join("cfg");
    let cache = dir.join("cache");
    let engine = SonataAndroidEngine::new(
        cfg.to_string_lossy().into_owned(),
        cache.to_string_lossy().into_owned(),
    )
    .expect("engine");

    let manifest = r#"{
        "name": "typed-test-ext",
        "displayName": "Typed Test Ext",
        "version": "2.1.0",
        "description": "Typed FFI verification",
        "type": ["metadata_provider", "download_provider", "lyrics_provider"],
        "qualityOptions": [
            { "id": "LOSSLESS", "label": "FLAC", "description": "16-bit FLAC", "kind": "lossless" },
            { "id": "HIGH", "label": "AAC", "description": "320kbps", "kind": "lossy" }
        ],
        "searchBehavior": { "enabled": true, "placeholder": "Search..." },
        "urlHandler": { "enabled": true, "patterns": ["https://example.test/track/"] },
        "settings": [
            { "key": "region", "label": "Region", "type": "select", "options": ["US", "GB"], "default": "US" },
            { "key": "strictMode", "label": "Strict", "type": "boolean", "default": true },
            { "key": "apiKey", "label": "API Key", "type": "string", "secret": true },
            { "key": "probeBtn", "label": "Probe", "type": "button", "action": "testConnection" }
        ]
    }"#;
    let script = r#"
        function testConnection() {
            return { ok: true, message: "Gateway reachable" };
        }
        registerExtension({ testConnection: testConnection });
    "#;
    let sflx = build_stored_zip(&[
        ("manifest.json", manifest.as_bytes()),
        ("index.js", script.as_bytes()),
    ]);

    let installed = engine
        .extensions_install_from_bytes(sflx)
        .await
        .expect("install typed sflx");
    assert_eq!(installed.id, "typed-test-ext");
    assert_eq!(installed.display_name, "Typed Test Ext");
    assert!(
        installed.supports_metadata && installed.supports_download && installed.supports_lyrics
    );
    assert!(installed.search_enabled && installed.url_handler_enabled);
    assert_eq!(installed.actions, vec!["testConnection"]);
    assert_eq!(installed.selected_quality.as_deref(), Some("LOSSLESS"));

    let updated = engine
        .extensions_update_config(
            "typed-test-ext".to_string(),
            true,
            AndroidExtensionRoles {
                metadata: true,
                download: true,
                lyrics: false,
                enrichment: true,
                url_handler: true,
            },
            Some("HIGH".to_string()),
            vec![
                AndroidExtensionSettingEntry {
                    key: "region".to_string(),
                    value: AndroidExtensionSettingValue::String {
                        value: "GB".to_string(),
                    },
                },
                AndroidExtensionSettingEntry {
                    key: "strictMode".to_string(),
                    value: AndroidExtensionSettingValue::Bool { value: false },
                },
                AndroidExtensionSettingEntry {
                    key: "maxRetries".to_string(),
                    value: AndroidExtensionSettingValue::Int { value: 3 },
                },
                AndroidExtensionSettingEntry {
                    key: "apiKey".to_string(),
                    value: AndroidExtensionSettingValue::String {
                        value: "secret-abc".to_string(),
                    },
                },
            ],
        )
        .await
        .expect("update config");
    assert!(!updated.roles.lyrics);
    assert!(updated.roles.url_handler);
    assert_eq!(updated.selected_quality.as_deref(), Some("HIGH"));
    assert_eq!(updated.populated_secret_keys, vec!["apiKey"]);
    assert!(!updated.settings.iter().any(|s| s.key == "apiKey"));
    assert!(updated.settings.contains(&AndroidExtensionSettingEntry {
        key: "region".to_string(),
        value: AndroidExtensionSettingValue::String {
            value: "GB".to_string()
        },
    }));
    assert!(updated.settings.contains(&AndroidExtensionSettingEntry {
        key: "strictMode".to_string(),
        value: AndroidExtensionSettingValue::Bool { value: false },
    }));
    assert!(updated.settings.contains(&AndroidExtensionSettingEntry {
        key: "maxRetries".to_string(),
        value: AndroidExtensionSettingValue::Int { value: 3 },
    }));

    let action_res = engine
        .extensions_run_action("typed-test-ext".to_string(), "testConnection".to_string())
        .await
        .expect("run action");
    assert!(action_res.ok);
    assert_eq!(action_res.message.as_deref(), Some("Gateway reachable"));
    assert_eq!(action_res.summary, "Gateway reachable");
    assert!(action_res.detail_json.is_some());

    let snap = engine
        .extensions_set_priority(
            AndroidExtensionRoleKind::Stream,
            vec!["typed-test-ext".to_string()],
        )
        .await
        .expect("set priority");
    assert_eq!(snap.stream_priority, vec!["typed-test-ext"]);

    let snap = engine
        .extensions_set_allow_local_network(true)
        .await
        .expect("allow local net");
    assert!(snap.allow_local_network);

    let logs = engine.extensions_logs().await.expect("logs");
    assert!(logs.is_empty() || logs.iter().all(|l| !l.message.contains("secret-abc")));
    engine.extensions_clear_logs().await;
    assert!(engine
        .extensions_logs()
        .await
        .expect("cleared logs")
        .is_empty());

    let after_uninstall = engine
        .extensions_uninstall("typed-test-ext".to_string())
        .await
        .expect("uninstall");
    assert!(after_uninstall.installed.is_empty());

    let _ = std::fs::remove_dir_all(&dir);
}

#[tokio::test]
async fn extensions_maintain_sessions_handles_foreground_background_and_refresh() {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};

    let listener = tokio::net::TcpListener::bind("127.0.0.1:0")
        .await
        .expect("bind mock gateway");
    let port = listener.local_addr().unwrap().port();
    let refresh_calls = std::sync::Arc::new(std::sync::atomic::AtomicUsize::new(0));
    let bootstrap_calls = std::sync::Arc::new(std::sync::atomic::AtomicUsize::new(0));
    let refresh_calls_srv = refresh_calls.clone();
    let bootstrap_calls_srv = bootstrap_calls.clone();

    let server_task = tokio::spawn(async move {
        loop {
            let Ok((mut stream, _)) = listener.accept().await else {
                break;
            };
            let refresh_cnt = refresh_calls_srv.clone();
            let bootstrap_cnt = bootstrap_calls_srv.clone();
            tokio::spawn(async move {
                let mut buf = vec![0u8; 4096];
                let n = stream.read(&mut buf).await.unwrap_or(0);
                let req = String::from_utf8_lossy(&buf[..n]);
                let first_line = req.lines().next().unwrap_or("");
                let body = if first_line.contains("/bootstrap") {
                    bootstrap_cnt.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
                    format!(
                        r#"{{"challenge_id":"chal_1","auth_url":"http://127.0.0.1:{port}/challenge?id=chal_1"}}"#
                    )
                } else if first_line.contains("/session/exchange") {
                    // Use an already-past refresh_after so background maintenance immediately triggers refresh,
                    // while expires_at stays valid in the far future (2099).
                    r#"{"session_id":"sid_1","session_secret":"ssec_1","expires_at":"2099-01-01T00:00:00Z","refresh_after":"2020-01-01T00:00:00Z"}"#.to_string()
                } else if first_line.contains("/session/refresh") {
                    refresh_cnt.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
                    r#"{"session_id":"sid_2","session_secret":"ssec_2","expires_at":"2099-01-02T00:00:00Z","refresh_after":"2099-01-01T00:00:00Z"}"#.to_string()
                } else {
                    r#"{"error":"not found"}"#.to_string()
                };
                let resp = format!(
                    "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                    body.len(),
                    body
                );
                let _ = stream.write_all(resp.as_bytes()).await;
            });
        }
    });

    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| d.as_nanos());
    let dir = std::env::temp_dir().join(format!(
        "sonata_android_ext_sess_{}_{}",
        std::process::id(),
        nanos
    ));
    let engine = SonataAndroidEngine::new(
        dir.join("cfg").to_string_lossy().into_owned(),
        dir.join("cache").to_string_lossy().into_owned(),
    )
    .expect("engine");

    let manifest = format!(
        r#"{{
            "name": "signed-ext",
            "displayName": "Signed Ext",
            "version": "1.0.0",
            "type": ["download_provider"],
            "signedSession": {{
                "namespace": "signed_test",
                "baseUrl": "http://127.0.0.1:{port}",
                "endpoints": {{
                    "bootstrap": "/bootstrap",
                    "challenge": "/challenge",
                    "exchange": "/session/exchange",
                    "refresh": "/session/refresh"
                }}
            }}
        }}"#
    );
    let sflx = build_stored_zip(&[
        ("manifest.json", manifest.as_bytes()),
        ("index.js", b"registerExtension({});"),
    ]);
    engine
        .extensions_install_from_bytes(sflx)
        .await
        .expect("install signed ext");

    // Fresh unverified extension must be skipped without calling bootstrap.
    let fresh_report = engine
        .extensions_maintain_sessions(true, true)
        .await
        .expect("maintain fresh");
    assert!(fresh_report.has_signed_session_extension);
    assert!(fresh_report.pending_verification.is_none());
    assert!(fresh_report.refreshed_ids.is_empty());
    assert_eq!(bootstrap_calls.load(std::sync::atomic::Ordering::SeqCst), 0);

    // Explicit start_verification creates a pending challenge.
    let pending = engine
        .extensions_start_verification("signed-ext".to_string())
        .await
        .expect("start verification")
        .expect("pending challenge present");
    assert_eq!(pending.extension_id, "signed-ext");
    assert!(pending.auth_url.contains("/challenge"));

    // Background maintenance must never surface interactive challenges.
    let bg_report = engine
        .extensions_maintain_sessions(false, false)
        .await
        .expect("maintain background");
    assert!(bg_report.has_signed_session_extension);
    assert!(bg_report.pending_verification.is_none());

    // Foreground with can_offer_interactive=false suppresses surfacing.
    let suppressed = engine
        .extensions_maintain_sessions(true, false)
        .await
        .expect("maintain suppressed");
    assert!(suppressed.pending_verification.is_none());

    // Foreground with can_offer_interactive=true surfaces the pending challenge.
    let fg_report = engine
        .extensions_maintain_sessions(true, true)
        .await
        .expect("maintain foreground");
    assert_eq!(
        fg_report
            .pending_verification
            .as_ref()
            .map(|p| p.extension_id.as_str()),
        Some("signed-ext")
    );

    // Exchange grant -> authenticated with typed expiry.
    let callback = format!(
        "sonata://session-grant?state={}&grant=gr_ok_1",
        pending.state
    );
    let after_grant = engine
        .extensions_complete_grant("signed-ext".to_string(), callback)
        .await
        .expect("complete grant");
    assert!(after_grant.installed[0].session_authenticated);
    assert_eq!(
        after_grant.installed[0].session_expires_at.as_deref(),
        Some("2099-01-01T00:00:00Z")
    );

    // Background maintenance silently refreshes the due authenticated session.
    let bg_refresh = engine
        .extensions_maintain_sessions(false, false)
        .await
        .expect("background refresh");
    assert!(bg_refresh.has_signed_session_extension);
    assert!(bg_refresh.pending_verification.is_none());
    assert_eq!(bg_refresh.refreshed_ids, vec!["signed-ext"]);
    assert!(bg_refresh.failed_ids.is_empty());
    assert_eq!(refresh_calls.load(std::sync::atomic::Ordering::SeqCst), 1);

    // Clearing the session resets state and subsequent foreground maintenance skips it again.
    let after_clear = engine
        .extensions_clear_session("signed-ext".to_string())
        .await
        .expect("clear session");
    assert!(!after_clear.installed[0].session_authenticated);
    assert!(!after_clear.installed[0].session_present);
    let post_clear_report = engine
        .extensions_maintain_sessions(true, true)
        .await
        .expect("maintain post-clear");
    assert!(post_clear_report.pending_verification.is_none());
    assert!(post_clear_report.refreshed_ids.is_empty());

    server_task.abort();
    let _ = std::fs::remove_dir_all(&dir);
}

#[tokio::test]
async fn canonical_key_liked_batch_sync_and_taste_profile_roundtrip() {
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| d.as_nanos());
    let base_dir = std::env::temp_dir().join(format!(
        "sonata_android_taste_batch_{}_{}",
        std::process::id(),
        nanos
    ));
    let engine = SonataAndroidEngine::new(
        base_dir.join("config").to_string_lossy().into_owned(),
        base_dir.join("cache").to_string_lossy().into_owned(),
    )
    .expect("create android engine");

    let key = engine.canonical_track_key("Midnight City".to_string(), "M83".to_string());
    assert_eq!(
        key,
        sonata_core::stats::canonical_track_key("Midnight City", "M83")
    );

    let t1 = AndroidTrack {
        id: "t-like-1".to_string(),
        title: "Midnight City".to_string(),
        artist: "M83".to_string(),
        album: "Hurry Up".to_string(),
        duration_secs: Some(244),
        thumbnail_url: None,
        liked: true,
        album_id: None,
        is_explicit: false,
    };
    let t2 = AndroidTrack {
        id: "t-dislike-2".to_string(),
        title: "Skip Song".to_string(),
        artist: "Nobody".to_string(),
        album: "Single".to_string(),
        duration_secs: Some(180),
        thumbnail_url: None,
        liked: false,
        album_id: None,
        is_explicit: false,
    };

    engine
        .sync_track_feedback(
            t2.id.clone(),
            t2.title.clone(),
            t2.artist.clone(),
            false,
            true,
        )
        .await
        .expect("sync dislike");

    let inserted = engine
        .sync_liked_tracks_batch(vec![t1.clone(), t2.clone()])
        .await
        .expect("batch sync");
    assert_eq!(inserted, 1);

    // Idempotent second call.
    let inserted_again = engine
        .sync_liked_tracks_batch(vec![t1.clone(), t2.clone()])
        .await
        .expect("batch sync idempotent");
    assert_eq!(inserted_again, 0);

    // Save a CLAP embedding + generate mixes and verify discovery endpoints work cleanly.
    let mut emb = vec![0.0f32; core_automix::CLAP_EMBEDDING_DIM];
    emb[0] = 1.0;
    engine
        .save_clap_embedding(
            t1.id.clone(),
            key.clone(),
            AndroidClapAnalysis {
                model_version: core_automix::CLAP_AUDIO_MODEL_VERSION,
                embedding: emb,
                top_anchors: vec![AndroidAnchorScore {
                    label: "ambient".to_string(),
                    score: 0.85,
                }],
            },
        )
        .await
        .expect("save clap embedding");

    let _ = engine
        .get_personal_mixes(
            vec![t1.clone(), t2.clone()],
            vec![t1.id.clone()],
            vec![t2.id.clone()],
            Some(22),
            true,
            "taste_test".to_string(),
            true,
        )
        .await
        .expect("generate mixes");

    let seeds = engine
        .get_discovery_seeds(5)
        .await
        .expect("discovery seeds");
    assert!(seeds.len() <= 5);
    let pending = engine
        .list_pending_discovery_candidates(10)
        .await
        .expect("list pending discovery candidates");
    assert!(pending.is_empty());
    engine
        .record_mix_exposure(
            "mix-1".to_string(),
            t1.id.clone(),
            key.clone(),
            "impression".to_string(),
        )
        .await
        .expect("record mix exposure");
    engine
        .update_taste_cluster_from_event(t1.id.clone(), "completed".to_string(), 180)
        .await
        .expect("update taste cluster");
    engine
        .update_mix_bandit_reward(0, 1.0)
        .await
        .expect("update bandit reward");

    let _ = fs::remove_dir_all(&base_dir);
}

#[tokio::test]
async fn cluster_vibe_rpc() {
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| d.as_nanos());
    let base_dir = std::env::temp_dir().join(format!(
        "sonata_android_cluster_vibe_{}_{}",
        std::process::id(),
        nanos
    ));
    let engine = SonataAndroidEngine::new(
        base_dir.join("config").to_string_lossy().into_owned(),
        base_dir.join("cache").to_string_lossy().into_owned(),
    )
    .expect("create android engine");

    let mut emb = vec![0.0f32; core_automix::CLAP_EMBEDDING_DIM];
    emb[0] = 1.0;
    engine
        .save_clap_embedding(
            "vibe-track-1".to_string(),
            "night drive|synth".to_string(),
            AndroidClapAnalysis {
                model_version: core_automix::CLAP_AUDIO_MODEL_VERSION,
                embedding: emb,
                top_anchors: vec![AndroidAnchorScore {
                    label: "chill".to_string(),
                    score: 0.9,
                }],
            },
        )
        .await
        .expect("save clap embedding");

    engine
        .update_taste_cluster_from_event("vibe-track-1".to_string(), "completed".to_string(), 180)
        .await
        .expect("update taste cluster");

    let summary = engine
        .get_taste_cluster_summary("missing-scope".to_string())
        .await
        .expect("taste cluster summary");
    assert!(summary.cluster_count >= 1);
    assert!(summary.total_samples >= 1);
    assert_eq!(
        summary.top_moods.first().map(|m| m.label.as_str()),
        Some("chill")
    );

    let _ = fs::remove_dir_all(&base_dir);
}
