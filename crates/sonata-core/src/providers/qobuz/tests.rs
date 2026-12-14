//! Unit tests for Qobuz RFC 1321 MD5, request signing, bundle extractor, catalog parsers, and stream resolution.

use super::auth::{build_session_from_login_json, QobuzSession};
use super::browse::parse_qobuz_artist_page;
use super::feeds::{
    diversify_qobuz_radio, parse_qobuz_album_cards, parse_qobuz_genre_tiles,
    parse_qobuz_playlist_cards,
};
use super::library::parse_qobuz_user_playlists;
use super::parse_qobuz_track;
use super::signing::{compute_request_sig, extract_credentials_from_bundle_js, md5_hex};
use super::stream::{format_qobuz_quality_badge, parse_qobuz_file_url, QobuzFormatId};
use crate::paths::CorePaths;
use crate::providers::catalog::HomeCardKind;
use crate::providers::{ProviderSource, TrackOrigin};
use base64::engine::general_purpose::STANDARD;
use base64::Engine as _;
use serde_json::json;

#[test]
fn md5_matches_rfc1321_test_vectors() {
    assert_eq!(md5_hex(b""), "d41d8cd98f00b204e9800998ecf8427e");
    assert_eq!(md5_hex(b"a"), "0cc175b9c0f1b6a831c399e269772661");
    assert_eq!(md5_hex(b"abc"), "900150983cd24fb0d6963f7d28e17f72");
    assert_eq!(
        md5_hex(b"message digest"),
        "f96b697d7cb7938d525a2f31aaf161d0"
    );
    assert_eq!(
        md5_hex(b"abcdefghijklmnopqrstuvwxyz"),
        "c3fcd3d76192e4007dfb496cca67e13b"
    );
    assert_eq!(
        md5_hex(b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"),
        "d174ab98d277d9f5a5611c2c9f419d9f"
    );
    assert_eq!(
        md5_hex(
            b"12345678901234567890123456789012345678901234567890123456789012345678901234567890"
        ),
        "57edf4a22be3c955ac49da2e2107b67a"
    );
}

#[test]
fn computes_qobuz_request_sig_and_extracts_bundle_secrets() {
    let sig = compute_request_sig(
        "track/getFileUrl",
        &[
            ("track_id", "19512574"),
            ("format_id", "27"),
            ("intent", "stream"),
        ],
        1_700_000_000,
        "test_secret_1234567890",
    );
    let expected = md5_hex(
        b"trackgetFileUrlformat_id27intentstreamtrack_id195125741700000000test_secret_1234567890",
    );
    assert_eq!(sig, expected);

    // Construct a synthetic play.qobuz.com bundle snippet matching real extraction structure
    let raw_secret = "abcdef0123456789abcdef0123456789";
    let encoded_secret = STANDARD.encode(raw_secret.as_bytes());
    let padding_44 = "A".repeat(44);
    let combined = format!("{encoded_secret}{padding_44}");
    let seed = &combined[..10];
    let info = &combined[10..26];
    let extras = &combined[26..];
    let bundle_js = format!(
        r#"production:{{api:{{appId:"950096963",appSecret:""}}}} a.initialSeed("{seed}",window.utimezone.berlin) {{name:"Europe/Berlin",info:"{info}",extras:"{extras}"}}"#
    );
    let discovered = extract_credentials_from_bundle_js(&bundle_js).expect("bundle extract");
    assert_eq!(discovered.app_id, "950096963");
    assert_eq!(discovered.candidate_secrets, vec![raw_secret.to_string()]);
}

#[test]
fn qobuz_session_persists_atomically_and_parses_profile() {
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap_or_default()
        .as_nanos();
    let root = std::env::temp_dir().join(format!("sonata_qobuz_session_test_{nanos}"));
    let paths = CorePaths::for_app_roots(root.join("cfg"), root.join("cache"));

    let login_json = json!({
        "user_auth_token": "qbz_tok_secret",
        "user": {
            "id": 778899,
            "display_name": "Audiophile Op",
            "email": "op@qobuz.example",
            "credential": { "label": "Qobuz Studio" }
        }
    });
    let session = build_session_from_login_json(
        &login_json,
        "qbz_tok_secret".to_string(),
        "950096963".to_string(),
        Some("secret_xyz".to_string()),
    );
    session.save(&paths).expect("save qobuz");
    let loaded = QobuzSession::load(&paths).expect("load qobuz");
    assert_eq!(loaded, session);
    assert_eq!(loaded.to_account_profile().name, "Audiophile Op");
    assert_eq!(
        loaded.to_account_profile().handle.as_deref(),
        Some("Qobuz Studio")
    );

    QobuzSession::clear(&paths).expect("clear qobuz");
    assert!(QobuzSession::load(&paths).is_none());
    let _ = std::fs::remove_dir_all(&root);
}

#[test]
fn parses_qobuz_catalog_artist_playlists_and_file_urls() {
    let track_json = json!({
        "id": 55443322,
        "title": "Giorgio by Moroder",
        "duration": 544,
        "parental_warning": false,
        "maximum_bit_depth": 24,
        "maximum_sampling_rate": 88.2,
        "performer": { "id": 1001, "name": "Daft Punk" },
        "album": {
            "id": "0886443927087",
            "title": "Random Access Memories",
            "image": { "large": "https://static.qobuz.com/images/covers/ram.jpg" }
        }
    });
    let track = parse_qobuz_track(&track_json, None).expect("qobuz track");
    assert_eq!(track.id, "qobuz:track:55443322");
    assert_eq!(track.source, ProviderSource::Qobuz);
    assert_eq!(track.origin(), TrackOrigin::Qobuz);
    assert!(!track.is_ytm_native());
    assert_eq!(track.source_tag(), "QBZ");
    assert_eq!(track.audio_badge.as_deref(), Some("FLAC 24-bit/88.2kHz"));

    let albums_json = json!({
        "albums": {
            "items": [{
                "id": "0886443927087",
                "title": "Random Access Memories",
                "release_date_original": "2013-05-17",
                "artist": { "name": "Daft Punk" },
                "image": { "large": "https://static.qobuz.com/ram.jpg" }
            }]
        }
    });
    let album_cards = parse_qobuz_album_cards(&albums_json);
    assert_eq!(album_cards.len(), 1);
    assert_eq!(album_cards[0].id, "qobuz:album:0886443927087");
    assert_eq!(album_cards[0].kind, HomeCardKind::Album);

    let playlists_json = json!({
        "playlists": {
            "items": [{
                "id": 123456,
                "name": "Hi-Res Essentials",
                "tracks_count": 40,
                "owner": { "id": 778899 },
                "images300": ["https://static.qobuz.com/pl.jpg"]
            }]
        }
    });
    assert_eq!(
        parse_qobuz_playlist_cards(&playlists_json)[0].id,
        "qobuz:playlist:123456"
    );
    let user_pls = parse_qobuz_user_playlists(&playlists_json, "778899");
    assert_eq!(user_pls.len(), 1);
    assert!(user_pls[0].is_owned);

    let genres_json = json!({
        "genres": { "items": [{ "id": 64, "name": "Electronic" }, { "id": 80, "name": "Jazz" }] }
    });
    let tiles = parse_qobuz_genre_tiles(&genres_json);
    assert_eq!(tiles.len(), 2);
    assert_eq!(tiles[0].browse_id, "qobuz:genre:64");

    let artist = parse_qobuz_artist_page(
        "1001",
        &json!({
            "id": 1001,
            "name": "Daft Punk",
            "biography": { "summary": "<p>French <b>duo</b>.</p>" },
            "tracks_appears_on": { "items": [track_json] },
            "albums": albums_json["albums"]
        }),
        &json!({ "artists": { "items": [{ "id": 2002, "name": "Justice" }] } }),
    );
    assert_eq!(artist.id, "qobuz:artist:1001");
    assert_eq!(
        artist.radio_playlist_id.as_deref(),
        Some("qobuz:artist_radio:1001")
    );
    assert_eq!(artist.description.as_deref(), Some("French duo."));
    assert_eq!(artist.related_artists[0].id, "qobuz:artist:2002");

    // Stream parsing: Hi-Res FLAC passes, sample preview rejected
    let hires = parse_qobuz_file_url(
        &json!({
            "url": "https://streaming-qobuz-std.akamaized.net/file.flac",
            "format_id": 27,
            "bit_depth": 24,
            "sampling_rate": 192.0,
            "sample": false
        }),
        QobuzFormatId::HiRes192,
    )
    .expect("hires stream");
    assert_eq!(hires.badge, "FLAC 24-bit/192kHz");

    let sample_err = parse_qobuz_file_url(
        &json!({
            "url": "https://streaming-qobuz-std.akamaized.net/preview.mp3",
            "format_id": 5,
            "sample": true
        }),
        QobuzFormatId::Mp3320,
    );
    assert!(sample_err.is_err());

    assert_eq!(format_qobuz_quality_badge(5, None, None), "MP3 320kbps");
    assert_eq!(
        format_qobuz_quality_badge(6, Some(16), Some(44.1)),
        "FLAC 16-bit/44.1kHz"
    );

    // Diversification
    let q1 = parse_qobuz_track(
        &json!({"id": 1, "title": "A", "performer": {"name": "Art1"}}),
        None,
    )
    .unwrap();
    let q2 = parse_qobuz_track(
        &json!({"id": 2, "title": "B", "performer": {"name": "Art2"}}),
        None,
    )
    .unwrap();
    let out = diversify_qobuz_radio(vec![q1, q2], &["qobuz:track:1".to_string()], &[], &[], 10);
    assert_eq!(out.len(), 1);
    assert_eq!(out[0].id, "qobuz:track:2");
}

#[test]
fn parses_qobuz_favorite_artist_ids_numbers_and_strings() {
    use super::library::parse_qobuz_favorite_artist_ids;
    let payload = json!({
        "artists": [4242, "9999"],
        "albums": ["ab12"]
    });
    let ids = parse_qobuz_favorite_artist_ids(&payload);
    assert!(ids.contains("4242"));
    assert!(ids.contains("9999"));
    assert!(!ids.contains("ab12"));
}

#[test]
fn qobuz_quality_ladders_match_requested_tiers() {
    use super::stream::{qobuz_format_ladder, QobuzFormatId};
    use crate::providers::StreamQualityTier;

    assert_eq!(
        qobuz_format_ladder(StreamQualityTier::Lossless),
        &[
            QobuzFormatId::HiRes192,
            QobuzFormatId::HiRes96,
            QobuzFormatId::Flac16,
            QobuzFormatId::Mp3320,
        ]
    );
    for tier in [
        StreamQualityTier::High,
        StreamQualityTier::Medium,
        StreamQualityTier::Low,
    ] {
        assert_eq!(qobuz_format_ladder(tier), &[QobuzFormatId::Mp3320]);
    }
}
