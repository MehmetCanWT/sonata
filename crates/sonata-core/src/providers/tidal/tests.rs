//! Unit tests for native Tidal OAuth2 PKCE, JSON catalog parsers, artist pages, and BTS/DASH stream manifests.

use super::auth::{compute_pkce_challenge, extract_oauth_code, generate_pkce_pair, TidalSession};
use super::browse::parse_tidal_artist_page;
use super::feeds::{
    diversify_provider_radio, parse_tidal_category_tiles, parse_tidal_page_shelves,
};
use super::library::parse_tidal_playlists;
use super::stream::{
    format_tidal_quality_badge, parse_playback_info_manifest, ParsedTidalManifest,
};
use super::{parse_tidal_track, tidal_image_url};
use crate::paths::CorePaths;
use crate::providers::catalog::HomeCardKind;
use crate::providers::{ProviderSource, TrackOrigin};
use base64::engine::general_purpose::STANDARD;
use base64::Engine as _;
use serde_json::json;

#[test]
fn pkce_s256_matches_rfc7636_and_extracts_redirect_codes() {
    // RFC 7636 Appendix B test vector
    let verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk";
    assert_eq!(
        compute_pkce_challenge(verifier),
        "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"
    );

    let (rand_v, rand_c) = generate_pkce_pair().expect("pkce pair");
    assert!(rand_v.len() >= 43);
    assert_eq!(compute_pkce_challenge(&rand_v), rand_c);

    assert_eq!(
        extract_oauth_code("https://tidal.com/android/login/auth?code=abc_123&lang=en"),
        Some("abc_123".to_string())
    );
    assert_eq!(
        extract_oauth_code("raw_code_token"),
        Some("raw_code_token".to_string())
    );
    assert_eq!(
        extract_oauth_code("https://tidal.com/android/login/auth?error=access_denied"),
        None
    );
}

#[test]
fn tidal_session_persists_atomically_and_checks_expiry() {
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap_or_default()
        .as_nanos();
    let root = std::env::temp_dir().join(format!("sonata_tidal_session_test_{nanos}"));
    let paths = CorePaths::for_app_roots(root.join("cfg"), root.join("cache"));

    let session = TidalSession {
        access_token: "tok_access".to_string(),
        refresh_token: Some("tok_refresh".to_string()),
        expires_at_unix: 2_000,
        user_id: "12345".to_string(),
        country_code: "TR".to_string(),
        username: "Operator".to_string(),
        email: Some("op@example.com".to_string()),
        avatar_url: None,
        client_id: "cid".to_string(),
        client_secret: None,
    };
    session.save(&paths).expect("save session");
    let loaded = TidalSession::load(&paths).expect("load session");
    assert_eq!(loaded, session);
    assert!(!loaded.is_expired(1_500));
    assert!(loaded.is_expired(1_950));
    assert_eq!(loaded.to_account_profile().name, "Operator");

    TidalSession::clear(&paths).expect("clear");
    assert!(TidalSession::load(&paths).is_none());
    let _ = std::fs::remove_dir_all(&root);
}

#[test]
fn parses_tidal_tracks_home_shelves_moods_playlists_and_artist_pages() {
    assert_eq!(
        tidal_image_url(Some("1234-5678-abcd"), "640x640").as_deref(),
        Some("https://resources.tidal.com/images/1234/5678/abcd/640x640.jpg")
    );

    let track_json = json!({
        "id": 98765432,
        "title": "Instant Crush",
        "version": "Remastered",
        "duration": 337,
        "explicit": true,
        "artists": [{"name": "Daft Punk"}, {"name": "Julian Casablancas"}],
        "album": {"id": 445566, "title": "Random Access Memories", "cover": "aa-bb-cc"},
        "mediaMetadata": {"tags": ["HIRES_LOSSLESS", "LOSSLESS"]}
    });
    let track = parse_tidal_track(&track_json).expect("parse tidal track");
    assert_eq!(track.id, "tidal:track:98765432");
    assert_eq!(track.title, "Instant Crush (Remastered)");
    assert_eq!(track.artist, "Daft Punk, Julian Casablancas");
    assert_eq!(track.album_id.as_deref(), Some("tidal:album:445566"));
    assert_eq!(track.source, ProviderSource::Tidal);
    assert_eq!(track.origin(), TrackOrigin::Tidal);
    assert!(!track.is_ytm_native());
    assert_eq!(track.source_tag(), "TDL");
    assert!(track.is_explicit);
    assert_eq!(track.audio_badge.as_deref(), Some("FLAC Hi-Res"));

    let home_json = json!({
        "rows": [{
            "modules": [
                {
                    "title": "My Mixes",
                    "type": "MIX_LIST",
                    "pagedList": {
                        "items": [{
                            "id": "mix_001",
                            "title": "My Mix 1",
                            "subTitle": "Daft Punk, Justice",
                            "mixType": "ARTIST_MIX",
                            "images": {"MEDIUM": {"url": "https://resources.tidal.com/mix1.jpg"}}
                        }]
                    }
                },
                {
                    "title": "Suggested Tracks",
                    "type": "TRACK_LIST",
                    "pagedList": { "items": [track_json] }
                }
            ]
        }]
    });
    let shelves = parse_tidal_page_shelves(&home_json);
    assert_eq!(shelves.len(), 2);
    assert_eq!(shelves[0].cards[0].id, "tidal:mix:mix_001");
    assert_eq!(shelves[0].cards[0].kind, HomeCardKind::Playlist);
    assert_eq!(shelves[1].tracks[0].id, "tidal:track:98765432");

    let moods_json = json!({
        "rows": [{
            "modules": [{
                "pagedList": {
                    "items": [
                        {"title": "Focus", "apiPath": "moods/focus"},
                        {"title": "Electronic", "apiPath": "genres/electronic"}
                    ]
                }
            }]
        }]
    });
    let tiles = parse_tidal_category_tiles(&moods_json, 0);
    assert_eq!(tiles.len(), 2);
    assert_eq!(tiles[0].browse_id, "tidal:genre:moods/focus");

    let playlists_json = json!({
        "items": [{
            "uuid": "550e8400-e29b-41d4-a716-446655440000",
            "title": "Late Night FLAC",
            "numberOfTracks": 24,
            "squareImage": "11-22-33"
        }]
    });
    let playlists = parse_tidal_playlists(&playlists_json, true);
    assert_eq!(playlists.len(), 1);
    assert_eq!(
        playlists[0].id,
        "tidal:playlist:550e8400-e29b-41d4-a716-446655440000"
    );
    assert_eq!(playlists[0].source, ProviderSource::Tidal);

    let artist_page = parse_tidal_artist_page(
        "777",
        &json!({"id": 777, "name": "Daft Punk", "picture": "aa-bb"}),
        Some(&json!({"text": "French [wimpLink artistId=\"1\"]electronic[/wimpLink] duo."})),
        &json!({"items": [track_json]}),
        &json!({"items": [{"id": 445566, "title": "RAM", "releaseDate": "2013-05-17", "cover": "aa-bb", "artists": [{"name": "Daft Punk"}]}]}),
        &json!({"items": [{"id": 888, "name": "Justice", "picture": "cc-dd"}]}),
    );
    assert_eq!(artist_page.id, "tidal:artist:777");
    assert_eq!(
        artist_page.radio_playlist_id.as_deref(),
        Some("tidal:artist_radio:777")
    );
    assert_eq!(
        artist_page.description.as_deref(),
        Some("French electronic duo.")
    );
    assert_eq!(artist_page.releases[0].id, "tidal:album:445566");
    assert_eq!(artist_page.related_artists[0].id, "tidal:artist:888");
}

#[test]
fn parses_bts_and_dash_manifests_and_rejects_drm() {
    let bts_payload = json!({
        "mimeType": "audio/flac",
        "codecs": "flac",
        "encryptionType": "NONE",
        "urls": ["https://sp-pr-fa.audio.tidal.com/mediatracks/sample.flac"]
    });
    let playback_bts = json!({
        "audioQuality": "LOSSLESS",
        "bitDepth": 16,
        "sampleRate": 44100,
        "manifestMimeType": "application/vnd.tidal.bts",
        "manifest": STANDARD.encode(bts_payload.to_string().as_bytes())
    });
    match parse_playback_info_manifest(&playback_bts).expect("bts ok") {
        ParsedTidalManifest::Direct { url, badge } => {
            assert!(url.contains("sample.flac"));
            assert_eq!(badge, "FLAC 16-bit/44.1kHz");
        }
        other => panic!("expected direct BTS manifest, got {other:?}"),
    }

    let drm_bts = json!({
        "audioQuality": "LOSSLESS",
        "manifestMimeType": "application/vnd.tidal.bts",
        "manifest": STANDARD.encode(
            json!({"encryptionType": "OLD_AES", "urls": ["https://example.com/a.flac"]})
                .to_string()
                .as_bytes()
        )
    });
    assert!(parse_playback_info_manifest(&drm_bts).is_err());

    let mpd = r#"<?xml version="1.0" encoding="UTF-8"?>
<MPD xmlns="urn:mpeg:dash:schema:mpd:2011">
  <Period>
    <AdaptationSet mimeType="audio/mp4">
      <Representation id="0" codecs="flac" audioSamplingRate="192000">
        <SegmentTemplate initialization="https://audio.tidal.com/init.mp4" media="https://audio.tidal.com/$Number$.m4s" startNumber="1"/>
      </Representation>
    </AdaptationSet>
  </Period>
</MPD>"#;
    let playback_dash = json!({
        "audioQuality": "HI_RES_LOSSLESS",
        "bitDepth": 24,
        "sampleRate": 192000,
        "manifestMimeType": "application/dash+xml",
        "manifest": STANDARD.encode(mpd.as_bytes())
    });
    match parse_playback_info_manifest(&playback_dash).expect("dash ok") {
        ParsedTidalManifest::DashMpd {
            direct_base_url,
            badge,
            ..
        } => {
            assert!(direct_base_url.is_none());
            assert_eq!(badge, "FLAC 24-bit/192kHz");
        }
        other => panic!("expected DASH manifest, got {other:?}"),
    }

    let drm_mpd = r#"<MPD><Period><AdaptationSet><ContentProtection schemeIdUri="urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed"/></AdaptationSet></Period></MPD>"#;
    let playback_drm_dash = json!({
        "audioQuality": "HI_RES_LOSSLESS",
        "manifestMimeType": "application/dash+xml",
        "manifest": STANDARD.encode(drm_mpd.as_bytes())
    });
    assert!(parse_playback_info_manifest(&playback_drm_dash).is_err());

    assert_eq!(
        format_tidal_quality_badge("mp4a.40.2", "HIGH", None, None),
        "AAC 320kbps"
    );
    assert_eq!(
        format_tidal_quality_badge("mp4a.40.5", "LOW", None, None),
        "AAC 96kbps"
    );

    // Radio diversification excludes seeds & caps repeats per artist
    let t1 =
        parse_tidal_track(&json!({"id": 1, "title": "A", "artists": [{"name": "X"}]})).unwrap();
    let t2 =
        parse_tidal_track(&json!({"id": 2, "title": "B", "artists": [{"name": "X"}]})).unwrap();
    let t3 =
        parse_tidal_track(&json!({"id": 3, "title": "C", "artists": [{"name": "X"}]})).unwrap();
    let t4 =
        parse_tidal_track(&json!({"id": 4, "title": "D", "artists": [{"name": "Y"}]})).unwrap();
    let diversified = diversify_provider_radio(
        vec![t1, t2, t3, t4],
        &["tidal:track:1".to_string()],
        &[],
        &["y".to_string()],
        10,
    );
    assert_eq!(diversified.len(), 3);
    assert_eq!(diversified[0].id, "tidal:track:4");
}

#[test]
fn parses_tidal_favorite_artist_ids_numbers_and_strings() {
    use super::library::parse_tidal_favorite_artist_ids;
    let payload = json!({
        "ARTIST": [12345, "67890"],
        "ALBUM": [111]
    });
    let ids = parse_tidal_favorite_artist_ids(&payload);
    assert!(ids.contains("12345"));
    assert!(ids.contains("67890"));
    assert!(!ids.contains("111"));
}

#[test]
fn tidal_quality_ladders_match_requested_tiers() {
    use super::stream::{tidal_quality_ladder, TidalAudioQuality};
    use crate::providers::StreamQualityTier;

    assert_eq!(
        tidal_quality_ladder(StreamQualityTier::Lossless),
        &[
            TidalAudioQuality::HiResLossless,
            TidalAudioQuality::Lossless,
            TidalAudioQuality::High,
            TidalAudioQuality::Low,
        ]
    );
    assert_eq!(
        tidal_quality_ladder(StreamQualityTier::High),
        &[TidalAudioQuality::High, TidalAudioQuality::Low]
    );
    assert_eq!(
        tidal_quality_ladder(StreamQualityTier::Medium),
        &[TidalAudioQuality::Low, TidalAudioQuality::High]
    );
    assert_eq!(
        tidal_quality_ladder(StreamQualityTier::Low),
        &[TidalAudioQuality::Low, TidalAudioQuality::High]
    );
}
