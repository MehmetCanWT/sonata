use super::auth::{extract_arl_value, parse_session_from_user_data, DeezerSession};
use super::bf::{
    decrypt_deezer_stripe_in_place, derive_deezer_blowfish_key, parse_flac_streaminfo, Blowfish,
    DEEZER_STRIPE_BYTES, DEEZER_STRIPE_IV,
};
use super::proxy::DeezerDecryptProxy;
use super::stream::{
    deezer_requested_formats, format_deezer_quality_badge, parse_media_get_url_response,
};
use super::{parse_deezer_gw_track, parse_deezer_public_track};
use crate::paths::CorePaths;
use crate::providers::{
    build_http_client, parse_deezer_track_id, ProviderSource, StreamQualityTier,
};
use serde_json::json;
use std::fs;
use std::time::{SystemTime, UNIX_EPOCH};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpListener;

#[test]
fn blowfish_matches_official_schneier_ecb_vectors() {
    let vectors = [
        ("0000000000000000", "0000000000000000", "4ef997456198dd78"),
        ("ffffffffffffffff", "ffffffffffffffff", "51866fd5b85ecb8a"),
        ("0123456789abcdef", "1111111111111111", "61f9c3802281b096"),
        ("fedcba9876543210", "0123456789abcdef", "0aceab0fc6a0a28d"),
    ];
    for (k_hex, p_hex, c_hex) in vectors {
        let key = hex_to_bytes(k_hex);
        let plain: [u8; 8] = hex_to_bytes(p_hex).try_into().expect("8 bytes");
        let expected: [u8; 8] = hex_to_bytes(c_hex).try_into().expect("8 bytes");
        let bf = Blowfish::new(&key);
        let enc = bf.encrypt_block(plain);
        assert_eq!(enc, expected, "encrypt mismatch for key {k_hex}");
        assert_eq!(
            bf.decrypt_block(enc),
            plain,
            "decrypt mismatch for key {k_hex}"
        );
    }
}

#[test]
fn deezer_stripe_decryption_handles_full_and_partial_chunks() {
    let key = derive_deezer_blowfish_key("3135556");
    let bf = Blowfish::new(&key);

    // Chunk 0 (index % 3 == 0, full 2048 bytes) is encrypted and decrypted cleanly.
    let original: Vec<u8> = (0..DEEZER_STRIPE_BYTES).map(|i| (i % 251) as u8).collect();
    let mut chunk0 = original.clone();
    bf.encrypt_cbc_in_place(DEEZER_STRIPE_IV, &mut chunk0);
    assert_ne!(chunk0, original);
    decrypt_deezer_stripe_in_place(&bf, 0, &mut chunk0);
    assert_eq!(chunk0, original);

    // Chunk 1 (index % 3 != 0) must remain untouched.
    let mut chunk1 = original.clone();
    decrypt_deezer_stripe_in_place(&bf, 1, &mut chunk1);
    assert_eq!(chunk1, original);

    // Trailing partial chunk at index 3 (len < 2048) must remain untouched.
    let mut partial = vec![0xABu8; 512];
    let expected_partial = partial.clone();
    decrypt_deezer_stripe_in_place(&bf, 3, &mut partial);
    assert_eq!(partial, expected_partial);
}

#[test]
fn flac_streaminfo_parses_16bit_44k_and_24bit_192k() {
    let hdr_16_44 = make_fake_flac_header(16, 44_100);
    assert_eq!(parse_flac_streaminfo(&hdr_16_44), Some((16, 44_100)));
    assert_eq!(
        format_deezer_quality_badge("FLAC", Some((16, 44_100))),
        "FLAC 16-bit/44.1kHz"
    );

    let hdr_24_192 = make_fake_flac_header(24, 192_000);
    assert_eq!(parse_flac_streaminfo(&hdr_24_192), Some((24, 192_000)));
    assert_eq!(
        format_deezer_quality_badge("FLAC", Some((24, 192_000))),
        "FLAC 24-bit/192kHz"
    );
    assert_eq!(format_deezer_quality_badge("MP3_320", None), "MP3 320kbps");
}

#[test]
fn arl_extraction_and_session_persistence_roundtrip() {
    assert_eq!(
        extract_arl_value("  abc123token  ").as_deref(),
        Some("abc123token")
    );
    assert_eq!(
        extract_arl_value("sid=foo; arl=my_secret_arl_99; dzr_uniq_id=bar").as_deref(),
        Some("my_secret_arl_99")
    );

    let sample = json!({
        "USER": {
            "USER_ID": 424242,
            "BLOG_NAME": "Operator",
            "EMAIL": "op@example.com",
            "USER_PICTURE": "deadbeef",
            "LOVEDTRACKS_ID": "999888",
            "OPTIONS": {
                "license_token": "lic_tok_123",
                "web_lossless": true,
                "web_hq": true
            }
        },
        "OFFER_NAME": "Deezer Premium",
        "COUNTRY": "TR"
    });
    let session = parse_session_from_user_data("arl_val", &sample).expect("parse session");
    assert_eq!(session.user_id, "424242");
    assert!(session.can_stream_lossless);
    assert_eq!(session.favorites_playlist_id.as_deref(), Some("999888"));

    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_nanos();
    let root = std::env::temp_dir().join(format!("sonata_deezer_session_test_{nanos}"));
    let paths = CorePaths::for_app_roots(root.join("cfg"), root.join("cache"));
    session.save(&paths).expect("save session");
    assert_eq!(DeezerSession::load(&paths), Some(session));
    DeezerSession::clear(&paths).expect("clear session");
    assert_eq!(DeezerSession::load(&paths), None);
    let _ = fs::remove_dir_all(&root);
}

#[test]
fn parses_deezer_public_and_gw_tracks_and_media_response() {
    let pub_json = json!({
        "id": 3135556,
        "title": "Harder, Better, Faster, Stronger",
        "duration": 224,
        "explicit_lyrics": false,
        "artist": { "id": 27, "name": "Daft Punk" },
        "album": {
            "id": 302127,
            "title": "Discovery",
            "cover_xl": "https://cdn-images.dzcdn.net/images/cover/abc/1000x1000.jpg"
        }
    });
    let t1 = parse_deezer_public_track(&pub_json, None).expect("public track");
    assert_eq!(t1.id, "deezer:track:3135556");
    assert_eq!(t1.source, ProviderSource::Deezer);
    assert_eq!(parse_deezer_track_id(&t1.id), Some("3135556"));

    let gw_json = json!({
        "SNG_ID": "3135556",
        "SNG_TITLE": "One More Time",
        "ART_NAME": "Daft Punk",
        "ALB_TITLE": "Discovery",
        "ALB_ID": "302127",
        "ALB_PICTURE": "2e018122cb56986277102d2041a592c8",
        "DURATION": "320",
        "FILESIZE_FLAC": "35000000"
    });
    let t2 = parse_deezer_gw_track(&gw_json).expect("gw track");
    assert_eq!(t2.id, "deezer:track:3135556");
    assert_eq!(t2.audio_badge.as_deref(), Some("FLAC"));

    let media_resp = json!({
        "data": [{
            "media": [{
                "format": "FLAC",
                "cipher": { "type": "BF_CBC_STRIPE" },
                "sources": [{ "url": "https://e-cdns-proxy-1.dzcdn.net/mobile/1/test" }]
            }]
        }]
    });
    let parsed = parse_media_get_url_response(&media_resp).expect("media url");
    assert_eq!(parsed.format, "FLAC");
    assert!(parsed.encrypted);
}

#[tokio::test]
async fn decrypt_proxy_serves_full_and_arbitrary_range_requests() {
    // Build a 7000-byte synthetic plaintext file (3 full 2048-byte chunks + 856-byte tail).
    let mut plaintext = vec![0u8; 7000];
    plaintext[..42].copy_from_slice(&make_fake_flac_header(24, 96_000));
    for (i, b) in plaintext.iter_mut().enumerate().skip(42) {
        *b = ((i * 31 + 7) % 251) as u8;
    }

    let key = derive_deezer_blowfish_key("3135556");
    let bf = Blowfish::new(&key);
    let mut encrypted = plaintext.clone();
    for (chunk_idx, chunk) in encrypted.chunks_mut(DEEZER_STRIPE_BYTES).enumerate() {
        if chunk_idx % 3 == 0 && chunk.len() == DEEZER_STRIPE_BYTES {
            bf.encrypt_cbc_in_place(DEEZER_STRIPE_IV, chunk);
        }
    }
    assert_ne!(
        &encrypted[..DEEZER_STRIPE_BYTES],
        &plaintext[..DEEZER_STRIPE_BYTES]
    );

    // Spin up a tiny mock upstream HTTP server supporting Range requests.
    let upstream_listener = TcpListener::bind(("127.0.0.1", 0)).await.expect("bind");
    let upstream_port = upstream_listener.local_addr().unwrap().port();
    let upstream_bytes = encrypted.clone();
    tokio::spawn(async move {
        while let Ok((mut sock, _)) = upstream_listener.accept().await {
            let data = upstream_bytes.clone();
            tokio::spawn(async move {
                let mut buf = [0u8; 2048];
                let n = sock.read(&mut buf).await.unwrap_or(0);
                let req = String::from_utf8_lossy(&buf[..n]);
                let range_line = req
                    .lines()
                    .find(|l| l.to_ascii_lowercase().starts_with("range:"));
                if let Some(rl) = range_line {
                    let spec = rl
                        .split(':')
                        .nth(1)
                        .unwrap()
                        .trim()
                        .strip_prefix("bytes=")
                        .unwrap();
                    let (s, e) = spec.split_once('-').unwrap();
                    let start: usize = s.parse().unwrap();
                    let end: usize = if e.is_empty() {
                        data.len() - 1
                    } else {
                        e.parse::<usize>().unwrap().min(data.len() - 1)
                    };
                    let slice = &data[start..=end];
                    let hdr = format!(
                        "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes {start}-{end}/{}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                        data.len(),
                        slice.len()
                    );
                    let _ = sock.write_all(hdr.as_bytes()).await;
                    let _ = sock.write_all(slice).await;
                } else {
                    let hdr = format!(
                        "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                        data.len()
                    );
                    let _ = sock.write_all(hdr.as_bytes()).await;
                    let _ = sock.write_all(&data).await;
                }
            });
        }
    });

    let proxy = DeezerDecryptProxy::start().await.expect("start proxy");
    let http = build_http_client();
    let proxy_url = proxy
        .register_stream(
            http.clone(),
            format!("http://127.0.0.1:{upstream_port}/track.flac"),
            Some(key),
            "audio/flac",
            "flac",
            Some(plaintext.len() as u64),
        )
        .await
        .expect("register");

    // 1. Full GET matches plaintext byte-for-byte.
    let full = http.get(&proxy_url).send().await.expect("full get");
    assert_eq!(full.status(), reqwest::StatusCode::OK);
    let body = full.bytes().await.expect("full bytes");
    assert_eq!(body.as_ref(), plaintext.as_slice());

    // 2. Unaligned mid-stripe Range request crossing stripe boundary (500..=3000).
    let mid = http
        .get(&proxy_url)
        .header(reqwest::header::RANGE, "bytes=500-3000")
        .send()
        .await
        .expect("mid range");
    assert_eq!(mid.status(), reqwest::StatusCode::PARTIAL_CONTENT);
    assert_eq!(
        mid.headers()
            .get(reqwest::header::CONTENT_RANGE)
            .and_then(|v| v.to_str().ok()),
        Some("bytes 500-3000/7000")
    );
    let mid_bytes = mid.bytes().await.expect("mid bytes");
    assert_eq!(mid_bytes.as_ref(), &plaintext[500..=3000]);

    // 3. Tail Range request inside partial final chunk (6200..=6999).
    let tail = http
        .get(&proxy_url)
        .header(reqwest::header::RANGE, "bytes=6200-6999")
        .send()
        .await
        .expect("tail range");
    assert_eq!(tail.status(), reqwest::StatusCode::PARTIAL_CONTENT);
    let tail_bytes = tail.bytes().await.expect("tail bytes");
    assert_eq!(tail_bytes.as_ref(), &plaintext[6200..=6999]);
}

#[tokio::test]
async fn decrypt_proxy_resumes_seamlessly_after_upstream_midstream_drop() {
    use std::sync::atomic::{AtomicUsize, Ordering};
    use std::sync::Arc;

    let mut plaintext = vec![0u8; 9000];
    for (i, b) in plaintext.iter_mut().enumerate() {
        *b = ((i * 19 + 13) % 251) as u8;
    }
    let key = derive_deezer_blowfish_key("3135556");
    let bf = Blowfish::new(&key);
    let mut encrypted = plaintext.clone();
    for (chunk_idx, chunk) in encrypted.chunks_mut(DEEZER_STRIPE_BYTES).enumerate() {
        if chunk_idx % 3 == 0 && chunk.len() == DEEZER_STRIPE_BYTES {
            bf.encrypt_cbc_in_place(DEEZER_STRIPE_IV, chunk);
        }
    }

    let upstream_listener = TcpListener::bind(("127.0.0.1", 0)).await.expect("bind");
    let upstream_port = upstream_listener.local_addr().unwrap().port();
    let upstream_bytes = encrypted.clone();
    let req_count = Arc::new(AtomicUsize::new(0));
    let req_count_srv = Arc::clone(&req_count);
    tokio::spawn(async move {
        while let Ok((mut sock, _)) = upstream_listener.accept().await {
            let data = upstream_bytes.clone();
            let count = req_count_srv.fetch_add(1, Ordering::SeqCst);
            tokio::spawn(async move {
                let mut buf = [0u8; 2048];
                let n = sock.read(&mut buf).await.unwrap_or(0);
                let req = String::from_utf8_lossy(&buf[..n]);
                let range_line = req
                    .lines()
                    .find(|l| l.to_ascii_lowercase().starts_with("range:"));
                let (start, end) = if let Some(rl) = range_line {
                    let spec = rl
                        .split(':')
                        .nth(1)
                        .unwrap()
                        .trim()
                        .strip_prefix("bytes=")
                        .unwrap();
                    let (s, e) = spec.split_once('-').unwrap();
                    let s: usize = s.parse().unwrap();
                    let e: usize = if e.is_empty() {
                        data.len() - 1
                    } else {
                        e.parse::<usize>().unwrap().min(data.len() - 1)
                    };
                    (s, e)
                } else {
                    (0, data.len() - 1)
                };
                let slice = &data[start..=end];
                let hdr = format!(
                    "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes {start}-{end}/{}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                    data.len(),
                    slice.len()
                );
                let _ = sock.write_all(hdr.as_bytes()).await;
                if count == 0 {
                    // Simulate CDN dropping connection mid-stream after 3000 bytes.
                    let _ = sock.write_all(&slice[..3000.min(slice.len())]).await;
                } else {
                    let _ = sock.write_all(slice).await;
                }
            });
        }
    });

    let proxy = DeezerDecryptProxy::start().await.expect("start proxy");
    let http = build_http_client();
    let proxy_url = proxy
        .register_stream(
            http.clone(),
            format!("http://127.0.0.1:{upstream_port}/track.flac"),
            Some(key),
            "audio/flac",
            "flac",
            Some(plaintext.len() as u64),
        )
        .await
        .expect("register");

    let resp = http.get(&proxy_url).send().await.expect("get");
    assert_eq!(resp.status(), reqwest::StatusCode::OK);
    let body = resp.bytes().await.expect("body");
    assert_eq!(body.as_ref(), plaintext.as_slice());
    assert!(
        req_count.load(Ordering::SeqCst) >= 2,
        "proxy must resume upstream seamlessly after mid-stream drop"
    );
}

fn hex_to_bytes(s: &str) -> Vec<u8> {
    (0..s.len())
        .step_by(2)
        .map(|i| u8::from_str_radix(&s[i..i + 2], 16).expect("hex"))
        .collect()
}

fn make_fake_flac_header(bits_per_sample: u8, sample_rate: u32) -> [u8; 42] {
    let mut hdr = [0u8; 42];
    hdr[0..4].copy_from_slice(b"fLaC");
    hdr[4] = 0x80; // last metadata block, type 0 (STREAMINFO)
    hdr[7] = 34; // length = 34
    let channels_minus_1: u32 = 1; // stereo
    let bps_minus_1 = u32::from(bits_per_sample - 1);
    hdr[18] = ((sample_rate >> 12) & 0xFF) as u8;
    hdr[19] = ((sample_rate >> 4) & 0xFF) as u8;
    hdr[20] =
        (((sample_rate & 0x0F) << 4) | (channels_minus_1 << 1) | ((bps_minus_1 >> 4) & 1)) as u8;
    hdr[21] = ((bps_minus_1 & 0x0F) << 4) as u8;
    hdr
}

#[test]
fn deezer_artist_follow_unfollow_uses_valid_gw_methods() {
    use super::library::{deezer_artist_favorite_method, parse_deezer_gw_followed_artists};
    use serde_json::json;

    assert_eq!(deezer_artist_favorite_method(true), "artist.addFavorite");
    assert_eq!(
        deezer_artist_favorite_method(false),
        "artist.deleteFavorite"
    );

    let gw = json!({
        "TAB": {
            "artists": {
                "data": [
                    { "ART_ID": "27", "ART_NAME": "Daft Punk", "ART_PICTURE": "abc123" }
                ]
            }
        }
    });
    let cards = parse_deezer_gw_followed_artists(&gw);
    assert_eq!(cards.len(), 1);
    assert_eq!(cards[0].id, "deezer:artist:27");
    assert_eq!(cards[0].title, "Daft Punk");
}

#[test]
fn deezer_quality_tiers_and_hires_metadata_work() {
    let fmt_names = |tier: StreamQualityTier| -> Vec<String> {
        deezer_requested_formats(tier)
            .into_iter()
            .filter_map(|v| v.get("format").and_then(|f| f.as_str()).map(str::to_string))
            .collect()
    };
    assert_eq!(
        fmt_names(StreamQualityTier::Lossless),
        vec!["FLAC_24", "FLAC", "MP3_320", "MP3_128"]
    );
    assert_eq!(
        fmt_names(StreamQualityTier::High),
        vec!["MP3_320", "MP3_128"]
    );
    assert_eq!(
        fmt_names(StreamQualityTier::Medium),
        vec!["MP3_128", "MP3_320"]
    );
    assert_eq!(
        fmt_names(StreamQualityTier::Low),
        vec!["MP3_64", "AAC_64", "MP3_128"]
    );
    assert_eq!(format_deezer_quality_badge("MP3_64", None), "MP3 64kbps");
    assert_eq!(format_deezer_quality_badge("AAC_64", None), "AAC 64kbps");
    let classic_names: Vec<String> = super::stream::deezer_classic_lossless_formats()
        .into_iter()
        .filter_map(|v| v.get("format").and_then(|f| f.as_str()).map(str::to_string))
        .collect();
    assert_eq!(classic_names, vec!["FLAC", "MP3_320", "MP3_128"]);

    assert_eq!(format_deezer_quality_badge("FLAC_24", None), "FLAC 24-bit");
    assert_eq!(
        format_deezer_quality_badge("FLAC_24", Some((24, 192_000))),
        "FLAC 24-bit/192kHz"
    );

    let gw_hires = json!({
        "SNG_ID": "998877",
        "SNG_TITLE": "Hi-Res Song",
        "ART_NAME": "Artist",
        "FILESIZE_FLAC_24": "84510760",
        "FILESIZE_FLAC": "35000000"
    });
    let t_hires = parse_deezer_gw_track(&gw_hires).expect("hires track");
    assert_eq!(t_hires.audio_badge.as_deref(), Some("FLAC Hi-Res"));

    let nested_options = json!({
        "USER": {
            "USER_ID": 77,
            "OPTIONS": {
                "license_token": "tok",
                "web_sound_quality": { "lossless": true, "high": true }
            }
        }
    });
    let parsed_sess = parse_session_from_user_data("arl_x", &nested_options).expect("sess");
    assert!(parsed_sess.can_stream_lossless);
    assert!(parsed_sess.can_stream_hq);
}

#[test]
fn deezer_chart_artist_and_album_extraction_work() {
    use super::feeds::{extract_chart_album_cards, extract_chart_artist_seeds};

    let playlist_tracks = json!({
        "data": [
            {
                "id": 1,
                "title": "Song 1",
                "artist": { "id": 10, "name": "Artist One" },
                "album": { "id": 100, "title": "Album One", "cover_big": "https://cdn/100.jpg" }
            },
            {
                "id": 2,
                "title": "Song 2",
                "artist": { "id": 20, "name": "Artist Two" },
                "album": { "id": 200, "title": "Album Two", "cover_big": "https://cdn/200.jpg" }
            },
            {
                "id": 3,
                "title": "Song 3",
                "artist": { "id": 20, "name": "Artist Two" },
                "album": { "id": 200, "title": "Album Two", "cover_big": "https://cdn/200.jpg" }
            }
        ]
    });

    let seeds = extract_chart_artist_seeds(&playlist_tracks, "/data", 5);
    assert_eq!(seeds.len(), 2);
    // Artist Two appears twice at ranks #2 and #3 (49 + 48 = 97) > Artist One at rank #1 (50).
    assert_eq!(seeds[0].0, "20");
    assert_eq!(seeds[0].1, "Artist Two");
    assert_eq!(seeds[1].0, "10");

    let albums = extract_chart_album_cards(&playlist_tracks, "/data", 5);
    assert_eq!(albums.len(), 2);
    assert_eq!(albums[0].id, "deezer:album:100");
    assert_eq!(albums[0].title, "Album One");
    assert_eq!(albums[1].id, "deezer:album:200");
}

#[test]
fn deezer_pure_taste_ranking_and_diversification_work() {
    use super::feeds::{
        build_taste_artist_weights, diversify_taste_tracks, rank_cards_for_taste,
        rank_regional_tracks_for_taste,
    };
    use crate::providers::catalog::{HomeCard, HomeCardKind};
    use crate::providers::{ProviderSource, Track};
    use std::collections::HashSet;

    let mk = |id: &str, title: &str, artist: &str| Track {
        id: id.to_string(),
        title: title.to_string(),
        artist: artist.to_string(),
        album: "Test Album".to_string(),
        duration_secs: Some(180),
        thumbnail_url: None,
        source: ProviderSource::Deezer,
        audio_badge: None,
        set_video_id: None,
        liked: false,
        album_id: None,
        is_explicit: false,
    };

    let history = vec![mk("deezer:track:1", "Test Fav", "Test Artist Alpha")];
    let favorites = vec![mk("deezer:track:2", "Test Liked", "Test Artist Beta")];
    let flow = vec![mk("deezer:track:3", "Test Flow", "Test Artist Delta")];
    let (weights, seed_ids) = build_taste_artist_weights(&history, &favorites, &flow);
    assert_eq!(
        seed_ids,
        vec!["1".to_string(), "2".to_string(), "3".to_string()]
    );
    assert!(weights.get("test artist alpha").copied().unwrap_or(0) > 0);
    assert!(weights.get("test artist beta").copied().unwrap_or(0) > 0);

    let related: HashSet<String> = ["test artist gamma".to_string()].into_iter().collect();
    let pool = vec![
        mk(
            "deezer:track:10",
            "Merry Christmas Test",
            "Test Artist Holiday",
        ),
        mk("deezer:track:11", "Test Track Hit", "Test Artist Neutral"),
        mk("deezer:track:12", "Test Related Hit", "Test Artist Gamma"),
        mk("deezer:track:13", "Test Taste Hit", "Test Artist Alpha"),
    ];
    let ranked = rank_regional_tracks_for_taste(pool.clone(), &weights, &related, false);
    assert_eq!(ranked[0].id, "deezer:track:13");
    assert_eq!(ranked[1].id, "deezer:track:12");
    assert_eq!(ranked[2].id, "deezer:track:11");
    assert_eq!(ranked[3].id, "deezer:track:10");

    let exclude: HashSet<String> = ["deezer:track:11".to_string()].into_iter().collect();
    let diverse = diversify_taste_tracks(
        vec![
            mk(
                "deezer:track:10",
                "Merry Christmas Test",
                "Test Artist Holiday",
            ),
            mk("deezer:track:11", "Excluded Track", "Test Artist Neutral"),
            mk("deezer:track:21", "One", "Test Artist Same"),
            mk("deezer:track:22", "Two", "Test Artist Same"),
            mk("deezer:track:23", "Three", "Test Artist Same"),
        ],
        &exclude,
        false,
        10,
    );
    assert_eq!(diverse.len(), 2);
    assert_eq!(diverse[0].id, "deezer:track:21");
    assert_eq!(diverse[1].id, "deezer:track:22");

    let cards = vec![
        HomeCard {
            kind: HomeCardKind::Artist,
            id: "deezer:artist:1".to_string(),
            title: "Test Artist Neutral".to_string(),
            subtitle: "Artist".to_string(),
            thumbnail_url: None,
            track: None,
        },
        HomeCard {
            kind: HomeCardKind::Artist,
            id: "deezer:artist:2".to_string(),
            title: "Test Artist Alpha".to_string(),
            subtitle: "Artist".to_string(),
            thumbnail_url: None,
            track: None,
        },
    ];
    let ranked_cards = rank_cards_for_taste(cards, &weights, &related);
    assert_eq!(ranked_cards[0].id, "deezer:artist:2");
}
