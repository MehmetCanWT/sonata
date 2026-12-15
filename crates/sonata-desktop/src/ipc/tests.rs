//! Unit tests for desktop IPC DTO projections, revisioned deltas, sanitization, and window bounds.
//!
//! 1. **DTO & Command Roundtrips**: Validates `NavTarget`, direct `BackendCmd` deserialization,
//!    normalization, and playlist export contracts.
//! 2. **Delta & Flat Wire Serialization**: Verifies `UiSnapshotDto` flattens all 129 top-level
//!    keys without collisions and `UiSnapshotDeltaDto::from_diff` omits unchanged slices.
//! 3. **Window & Security Guards**: Tests credential stripping, track art sanitization, tiling WM
//!    detection, and mini-player HiDPI bounds conversion.

use super::library::{is_single_or_ep_release, sanitize_ui_track};
use super::servers::sanitize_server_profile;
use super::system::{
    compute_saved_window_bounds, is_tiling_wm_env, resolve_restore_window_bounds,
    FULL_WINDOW_DEFAULT_HEIGHT, FULL_WINDOW_DEFAULT_WIDTH, FULL_WINDOW_MIN_HEIGHT,
    FULL_WINDOW_MIN_WIDTH,
};
use super::*;
use crate::backend::{NavTarget, PublishedState};
use sonata_core::lyrics::{LyricLine, LyricVoice, LyricsState};
use sonata_core::player::RepeatMode;
use sonata_core::providers::servers::{ServerKind, ServerProfile};
use sonata_core::providers::{ProviderSource, Track};
use sonata_runtime::config::{CustomEqPreset, NormalizationMode};
use sonata_runtime::player::{AudioOutputDevice, AudioPipelineTelemetry};
use std::collections::BTreeSet;
use std::sync::Arc;

fn sample_desktop_snapshot() -> DesktopSnapshot {
    let mut snap = DesktopSnapshot::test_sample();
    let audio = Arc::make_mut(&mut snap.audio);
    audio.audio_devices = vec![AudioOutputDevice::new("auto", "Auto")];
    audio.audio_pipeline = AudioPipelineTelemetry {
        delivery: "stream".to_string(),
        configured_device: "auto".to_string(),
        active_device: "auto".to_string(),
        exclusive_supported: true,
        ..AudioPipelineTelemetry::default()
    };
    snap
}

fn sample_ipc_track(id: impl Into<String>, title: &str) -> Track {
    Track {
        id: id.into(),
        title: title.to_string(),
        artist: "Test Artist".to_string(),
        album: String::new(),
        album_id: None,
        duration_secs: None,
        thumbnail_url: None,
        liked: false,
        set_video_id: None,
        audio_badge: None,
        is_explicit: false,
        source: ProviderSource::YouTubeMusic,
    }
}

#[test]
fn sanitize_server_profile_strips_all_credentials() {
    let profile = ServerProfile {
        id: "srv-1".to_string(),
        name: "Home Jellyfin".to_string(),
        kind: ServerKind::Jellyfin,
        base_url: "https://music.example.com".to_string(),
        username: Some("alice".to_string()),
        password: Some("super-secret".to_string()),
        api_key: Some("api-key-secret".to_string()),
        access_token: Some("access-secret".to_string()),
        user_id: Some("user-1".to_string()),
        bearer_token: Some("bearer-secret".to_string()),
        library_ids: vec!["lib-1".to_string()],
        share: None,
        domain: None,
        local_mount_path: None,
        allow_insecure_lan_http: false,
        enabled: true,
    };
    let sanitized = sanitize_server_profile(&profile);
    assert!(sanitized.password.is_none());
    assert!(sanitized.api_key.is_none());
    assert!(sanitized.access_token.is_none());
    assert!(sanitized.bearer_token.is_none());
    assert_eq!(sanitized.username.as_deref(), Some("alice"));
}

#[test]
fn nav_target_and_cmd_roundtrip_preserve_variants() {
    let target = NavTarget::MoodCategory {
        title: "Focus".to_string(),
        browse_id: "FEmood".to_string(),
        params: "ggMPO".to_string(),
    };
    let json = serde_json::to_string(&target).expect("serialize NavTarget");
    let back: NavTarget = serde_json::from_str(&json).expect("deserialize NavTarget");
    assert!(matches!(back, NavTarget::MoodCategory { title, .. } if title == "Focus"));

    let cmd: BackendCmd = serde_json::from_str(r#"{"type":"SetPlaybackSpeed","speed":1.25}"#)
        .expect("deserialize SetPlaybackSpeed");
    assert!(
        matches!(cmd, BackendCmd::SetPlaybackSpeed { speed } if (speed - 1.25).abs() < f64::EPSILON)
    );
}

#[test]
fn tiling_wm_detection_hides_controls_on_hyprland_and_keeps_on_floating_des() {
    assert!(is_tiling_wm_env(
        Some("abc123"),
        None,
        None,
        None,
        None,
        None,
        None,
        None,
    ));
    assert!(is_tiling_wm_env(
        None,
        None,
        None,
        None,
        None,
        Some("Hyprland"),
        None,
        None,
    ));
    assert!(is_tiling_wm_env(
        None,
        Some("/run/user/1000/sway-ipc.sock"),
        None,
        None,
        None,
        Some("sway"),
        None,
        None,
    ));
    assert!(is_tiling_wm_env(
        None,
        None,
        None,
        None,
        Some("/run/user/1000/umbriel-wayland-0.sock"),
        Some("umbriel"),
        None,
        None,
    ));
    assert!(!is_tiling_wm_env(
        None,
        None,
        None,
        None,
        None,
        Some("GNOME"),
        Some("gnome"),
        None,
    ));
    assert!(!is_tiling_wm_env(
        None,
        None,
        None,
        None,
        None,
        Some("KDE"),
        Some("plasma"),
        None,
    ));
    assert!(!is_tiling_wm_env(
        None, None, None, None, None, None, None, None
    ));
}

#[test]
fn timed_line_from_derives_word_and_line_end_times_from_subsequent_onsets() {
    let lines = vec![
        LyricLine {
            time_secs: 1.0,
            text: "hello world".to_string(),
            voice: LyricVoice::Lead,
            words: vec![
                sonata_core::lyrics::LyricWord {
                    text: "hello".to_string(),
                    start_secs: 1.0,
                    end_secs: None,
                },
                sonata_core::lyrics::LyricWord {
                    text: "world".to_string(),
                    start_secs: 1.85,
                    end_secs: None,
                },
            ],
        },
        LyricLine {
            time_secs: 4.5,
            text: "plain second line".to_string(),
            voice: LyricVoice::Counter,
            words: Vec::new(),
        },
        LyricLine {
            time_secs: 9.0,
            text: "next line".to_string(),
            voice: LyricVoice::Lead,
            words: Vec::new(),
        },
    ];

    let dto = UiLyricsDto::from(&LyricsState::Synced(lines));
    let UiLyricsDto::Synced { lines: dtos } = dto else {
        panic!("expected synced lyrics");
    };
    assert_eq!(dtos.len(), 3);
    // Word 0 end_ms derives from word 1's onset (1850ms) rather than falling back to +400ms.
    assert_eq!(dtos[0].words[0].end_ms, 1850);
    // Last word end_ms derives from line 1's onset (4500ms, clamped to ws + 2600 = 4450ms).
    assert_eq!(dtos[0].words[1].end_ms, 4450);
    // Plain line end_ms derives from line 2's onset (9000ms) rather than hardcoded +3000ms.
    assert_eq!(dtos[1].end_ms, 9000);
    assert_eq!(dtos[1].speaker.as_deref(), Some("Counter"));
    assert!(!dtos[1].background);

    let overlap_lines = vec![
        LyricLine {
            time_secs: 1.0,
            text: "Lead main verse".to_string(),
            voice: LyricVoice::Lead,
            words: Vec::new(),
        },
        LyricLine {
            time_secs: 2.0,
            text: "(who?)".to_string(),
            voice: LyricVoice::Counter,
            words: Vec::new(),
        },
        LyricLine {
            time_secs: 5.5,
            text: "Next lead verse".to_string(),
            voice: LyricVoice::Lead,
            words: Vec::new(),
        },
    ];
    let UiLyricsDto::Synced {
        lines: overlap_dtos,
    } = UiLyricsDto::from(&LyricsState::Synced(overlap_lines))
    else {
        panic!("expected synced lyrics");
    };
    assert_eq!(overlap_dtos[0].end_ms, 5500);
    assert!(!overlap_dtos[0].background);
    assert!(overlap_dtos[1].background);
    assert_eq!(overlap_dtos[1].speaker.as_deref(), Some("Counter"));
}

#[test]
fn set_equalizer_deserializes_persist_default_and_explicit_false() {
    let default_persist_json =
        r#"{"type":"SetEqualizer","enabled":true,"bands_db":[15.0,-20.0,0.5,1.5]}"#;
    let cmd: BackendCmd =
        serde_json::from_str(default_persist_json).expect("deserialize SetEqualizer");
    match cmd {
        BackendCmd::SetEqualizer {
            enabled,
            bands_db,
            persist,
        } => {
            assert!(enabled);
            assert!(persist);
            assert_eq!(
                bands_db,
                [12.0, -12.0, 0.5, 1.5, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0]
            );
        }
        other => panic!("unexpected cmd: {other:?}"),
    }

    let live_drag_json = r#"{"type":"SetEqualizer","enabled":true,"bands_db":[1.0,2.0,3.0,4.0,5.0,99.0],"persist":false}"#;
    let cmd: BackendCmd =
        serde_json::from_str(live_drag_json).expect("deserialize live drag SetEqualizer");
    match cmd {
        BackendCmd::SetEqualizer {
            enabled,
            bands_db,
            persist,
        } => {
            assert!(enabled);
            assert!(!persist);
            assert_eq!(
                bands_db,
                [1.0, 2.0, 3.0, 4.0, 5.0, 12.0, 0.0, 0.0, 0.0, 0.0]
            );
        }
        other => panic!("unexpected cmd: {other:?}"),
    }
}

#[test]
fn set_normalization_mode_deserializes_all_modes() {
    let cases = [
        (
            r#"{"type":"SetNormalizationMode","mode":"off"}"#,
            NormalizationMode::Off,
        ),
        (
            r#"{"type":"SetNormalizationMode","mode":"replaygain_track"}"#,
            NormalizationMode::ReplayGainTrack,
        ),
        (
            r#"{"type":"SetNormalizationMode","mode":"replaygain_album"}"#,
            NormalizationMode::ReplayGainAlbum,
        ),
        (
            r#"{"type":"SetNormalizationMode","mode":"dynamic"}"#,
            NormalizationMode::Dynamic,
        ),
    ];
    for (raw, expected) in cases {
        let cmd: BackendCmd = serde_json::from_str(raw).expect("deserialize norm mode");
        assert!(matches!(cmd, BackendCmd::SetNormalizationMode { mode } if mode == expected));
    }
}

#[test]
fn ui_config_and_snapshot_dto_serialize_dsp_fields() {
    let mut snap = sample_desktop_snapshot();
    {
        let cfg = Arc::make_mut(&mut snap.config);
        cfg.eq_enabled = true;
        cfg.eq_bands_db = [5.0, 4.5, 3.0, 1.5, 0.0, 0.0, 0.5, 0.5, 1.0, 1.0];
        cfg.normalization_mode = NormalizationMode::ReplayGainAlbum;
    }
    Arc::make_mut(&mut snap.playback).bit_transparent_dsp = false;

    let config_json = serde_json::to_value(UiConfigDto::from(snap.config.as_ref()))
        .expect("serialize UiConfigDto");
    assert_eq!(config_json["eq_enabled"], serde_json::json!(true));
    assert_eq!(
        config_json["eq_bands_db"],
        serde_json::json!([5.0, 4.5, 3.0, 1.5, 0.0, 0.0, 0.5, 0.5, 1.0, 1.0])
    );
    assert_eq!(
        config_json["normalization_mode"],
        serde_json::json!("replaygain_album")
    );

    let snap_json =
        serde_json::to_value(UiSnapshotDto::from(&snap)).expect("serialize UiSnapshotDto");
    assert_eq!(snap_json["bit_transparent_dsp"], serde_json::json!(false));
    assert_eq!(snap_json["config"]["eq_enabled"], serde_json::json!(true));
    assert_eq!(
        snap_json["config"]["normalization_mode"],
        serde_json::json!("replaygain_album")
    );
}

#[test]
fn set_sleep_timer_cmd_converts_minutes_to_seconds() {
    let armed: BackendCmd = serde_json::from_str(r#"{"type":"SetSleepTimer","minutes":15}"#)
        .expect("deserialize armed SetSleepTimer");
    assert!(matches!(
        armed,
        BackendCmd::SetSleepTimer { seconds: Some(900) }
    ));

    let off: BackendCmd = serde_json::from_str(r#"{"type":"SetSleepTimer","minutes":null}"#)
        .expect("deserialize off SetSleepTimer");
    assert!(matches!(off, BackendCmd::SetSleepTimer { seconds: None }));

    let omitted: BackendCmd = serde_json::from_str(r#"{"type":"SetSleepTimer"}"#)
        .expect("deserialize omitted minutes SetSleepTimer");
    assert!(matches!(
        omitted,
        BackendCmd::SetSleepTimer { seconds: None }
    ));

    let saturated: BackendCmd = serde_json::from_str(&format!(
        r#"{{"type":"SetSleepTimer","minutes":{}}}"#,
        u64::MAX
    ))
    .expect("deserialize max minutes SetSleepTimer");
    assert!(matches!(
        saturated,
        BackendCmd::SetSleepTimer {
            seconds: Some(u64::MAX)
        }
    ));
}

#[test]
fn snapshot_revision_gate_emits_on_every_structural_bump_and_serializes_dsp_fields() {
    assert!(!should_emit_snapshot(0, 0));
    assert!(should_emit_snapshot(0, 1));
    assert!(!should_emit_snapshot(5, 5));
    assert!(should_emit_snapshot(5, 6));

    let mut snap = sample_desktop_snapshot();
    snap.snapshot_revision = 2;
    Arc::make_mut(&mut snap.playback).bit_transparent_dsp = false;
    {
        let cfg = Arc::make_mut(&mut snap.config);
        cfg.eq_enabled = true;
        cfg.eq_bands_db = [1.5, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0];
        cfg.normalization_mode = NormalizationMode::Dynamic;
        cfg.audio_device = "alsa/hw:CARD=DAC,DEV=0".to_string();
        cfg.audio_exclusive = true;
    }
    {
        let audio = Arc::make_mut(&mut snap.audio);
        audio.audio_devices.push(AudioOutputDevice::new(
            "pipewire/alsa_output.pci",
            "Built-in Audio",
        ));
        audio.audio_pipeline.output_sample_rate_hz = Some(96_000);
        audio.audio_pipeline.device_fallback_active = true;
    }

    let dto_json =
        serde_json::to_value(UiSnapshotDto::from(&snap)).expect("serialize UiSnapshotDto");
    assert_eq!(dto_json["bit_transparent_dsp"], serde_json::json!(false));
    assert_eq!(dto_json["config"]["eq_enabled"], serde_json::json!(true));
    assert_eq!(
        dto_json["config"]["normalization_mode"],
        serde_json::json!("dynamic")
    );
    assert_eq!(
        dto_json["audio_pipeline"]["output_sample_rate_hz"],
        serde_json::json!(96_000)
    );
    assert_eq!(
        dto_json["audio_pipeline"]["device_fallback_active"],
        serde_json::json!(true)
    );
}

#[test]
fn snapshot_delta_omits_unchanged_slices_and_serializes_changed_ones() {
    let mut published = PublishedState::default();
    let initial = published.snapshot_at_current_revision(0.0);
    let mut prev_revs = initial.revisions;

    published.playback.mutate(|p| {
        p.paused = false;
        p.duration_secs = 180.0;
    });
    let snap = published.publish_snapshot(12.5);

    let delta = UiSnapshotDeltaDto::from_diff(&prev_revs, &snap, 12.5, 180.0);
    let val = serde_json::to_value(&delta).expect("serialize SnapshotDelta");
    let obj = val.as_object().expect("delta must be json object");

    assert!(obj.contains_key("playback"));
    assert_eq!(obj["playback"]["position_secs"], serde_json::json!(12.5));
    assert_eq!(obj["playback"]["duration_secs"], serde_json::json!(180.0));
    assert_eq!(obj["playback"]["paused"], serde_json::json!(false));
    assert!(!obj.contains_key("liked"));
    assert!(!obj.contains_key("playlists"));
    assert!(!obj.contains_key("queue"));
    assert!(!obj.contains_key("lyrics"));
    assert!(!obj.contains_key("servers"));

    prev_revs = snap.revisions;
    published.liked.mutate(|liked| {
        liked.liked_track_ids.insert("test-track-1".to_string());
    });
    let liked_snap = published.publish_snapshot(12.5);

    let liked_delta = UiSnapshotDeltaDto::from_diff(&prev_revs, &liked_snap, 12.5, 180.0);
    let liked_val = serde_json::to_value(&liked_delta).expect("serialize liked delta");
    let liked_obj = liked_val.as_object().expect("liked delta json object");
    assert!(liked_obj.contains_key("liked"));
    assert_eq!(
        liked_obj["liked"]["liked_track_ids"],
        serde_json::json!(["test-track-1"])
    );
    assert!(!liked_obj.contains_key("playback"));
    assert!(!liked_obj.contains_key("queue"));
}

#[test]
fn audio_device_and_exclusive_cmds_deserialize_directly() {
    let dev_cmd: BackendCmd =
        serde_json::from_str(r#"{"type":"SetAudioDevice","device":"pipewire/sink-1"}"#)
            .expect("deserialize SetAudioDevice");
    assert!(matches!(
        dev_cmd,
        BackendCmd::SetAudioDevice { device } if device == "pipewire/sink-1"
    ));

    let excl_cmd: BackendCmd =
        serde_json::from_str(r#"{"type":"SetAudioExclusive","enabled":true}"#)
            .expect("deserialize SetAudioExclusive");
    assert!(matches!(
        excl_cmd,
        BackendCmd::SetAudioExclusive { enabled: true }
    ));

    let refresh_cmd: BackendCmd = serde_json::from_str(r#"{"type":"RefreshAudioDevices"}"#)
        .expect("deserialize RefreshAudioDevices");
    assert!(matches!(refresh_cmd, BackendCmd::RefreshAudioDevices));
}

#[test]
fn audio_pipeline_and_device_dtos_serialize_expected_contract() {
    let mut snap = sample_desktop_snapshot();
    {
        let cfg = Arc::make_mut(&mut snap.config);
        cfg.audio_device = "alsa/hw:CARD=DAC,DEV=0".to_string();
        cfg.audio_exclusive = true;
    }
    {
        let audio = Arc::make_mut(&mut snap.audio);
        audio.audio_devices = vec![
            AudioOutputDevice::new("auto", "Auto"),
            AudioOutputDevice::new("alsa/hw:CARD=DAC,DEV=0", "USB DAC"),
        ];
        audio.audio_pipeline = AudioPipelineTelemetry {
            source_label: "Jellyfin".to_string(),
            delivery: "cached".to_string(),
            codec: Some("FLAC".to_string()),
            bitrate_kbps: Some(1411),
            input_sample_rate_hz: Some(44_100),
            input_bit_depth: Some(16),
            input_channels: Some(2),
            output_sample_rate_hz: Some(48_000),
            output_bit_depth: Some(24),
            output_channels: Some(2),
            resampled: true,
            current_ao: Some("alsa".to_string()),
            configured_device: "alsa/hw:CARD=DAC,DEV=0".to_string(),
            active_device: "auto".to_string(),
            device_fallback_active: true,
            audio_exclusive: true,
            exclusive_supported: true,
            ..AudioPipelineTelemetry::default()
        };
    }

    let dto_json =
        serde_json::to_value(UiSnapshotDto::from(&snap)).expect("serialize UiSnapshotDto");
    assert_eq!(
        dto_json["config"]["audio_device"],
        serde_json::json!("alsa/hw:CARD=DAC,DEV=0")
    );
    assert_eq!(
        dto_json["config"]["audio_exclusive"],
        serde_json::json!(true)
    );
    assert_eq!(dto_json["audio_devices"].as_array().map(Vec::len), Some(2));
    assert_eq!(
        dto_json["audio_devices"][1]["description"],
        serde_json::json!("USB DAC")
    );

    let pipe = &dto_json["audio_pipeline"];
    assert_eq!(pipe["source_label"], serde_json::json!("Jellyfin"));
    assert_eq!(pipe["delivery"], serde_json::json!("cached"));
    assert_eq!(pipe["codec"], serde_json::json!("FLAC"));
    assert_eq!(pipe["bitrate_kbps"], serde_json::json!(1411));
    assert_eq!(pipe["input_sample_rate_hz"], serde_json::json!(44_100));
    assert_eq!(pipe["input_bit_depth"], serde_json::json!(16));
    assert_eq!(pipe["input_channels"], serde_json::json!(2));
    assert_eq!(pipe["output_sample_rate_hz"], serde_json::json!(48_000));
    assert_eq!(pipe["output_bit_depth"], serde_json::json!(24));
    assert_eq!(pipe["output_channels"], serde_json::json!(2));
    assert_eq!(pipe["resampled"], serde_json::json!(true));
    assert_eq!(pipe["current_ao"], serde_json::json!("alsa"));
    assert_eq!(
        pipe["configured_device"],
        serde_json::json!("alsa/hw:CARD=DAC,DEV=0")
    );
    assert_eq!(pipe["active_device"], serde_json::json!("auto"));
    assert_eq!(pipe["device_fallback_active"], serde_json::json!(true));
    assert_eq!(pipe["audio_exclusive"], serde_json::json!(true));
    assert_eq!(pipe["exclusive_supported"], serde_json::json!(true));
}

#[test]
fn custom_eq_preset_and_device_auto_eq_cmds_deserialize_and_serialize() {
    let save_cmd: BackendCmd = serde_json::from_str(
        r#"{"type":"SaveCustomEqPreset","name":"Studio","bands_db":[15.0,-20.0,1.5]}"#,
    )
    .expect("deserialize SaveCustomEqPreset");
    match save_cmd {
        BackendCmd::SaveCustomEqPreset { name, bands_db } => {
            assert_eq!(name, "Studio");
            assert_eq!(
                bands_db,
                [12.0, -12.0, 1.5, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0]
            );
        }
        other => panic!("unexpected cmd: {other:?}"),
    }

    let delete_cmd: BackendCmd =
        serde_json::from_str(r#"{"type":"DeleteCustomEqPreset","name":"Studio"}"#)
            .expect("deserialize DeleteCustomEqPreset");
    assert!(matches!(
        delete_cmd,
        BackendCmd::DeleteCustomEqPreset { name } if name == "Studio"
    ));

    let auto_cmd: BackendCmd =
        serde_json::from_str(r#"{"type":"SetDeviceAutoEqEnabled","enabled":false}"#)
            .expect("deserialize SetDeviceAutoEqEnabled");
    assert!(matches!(
        auto_cmd,
        BackendCmd::SetDeviceAutoEqEnabled { enabled: false }
    ));

    let bind_cmd: BackendCmd = serde_json::from_str(
        r#"{"type":"SetDeviceEqProfile","device":"pipewire/dac","preset":"Studio"}"#,
    )
    .expect("deserialize SetDeviceEqProfile bind");
    assert!(matches!(
        bind_cmd,
        BackendCmd::SetDeviceEqProfile { device, preset }
            if device == "pipewire/dac" && preset.as_deref() == Some("Studio")
    ));

    let unbind_cmd: BackendCmd = serde_json::from_str(
        r#"{"type":"SetDeviceEqProfile","device":"pipewire/dac","preset":null}"#,
    )
    .expect("deserialize SetDeviceEqProfile unbind");
    assert!(matches!(
        unbind_cmd,
        BackendCmd::SetDeviceEqProfile { device, preset: None } if device == "pipewire/dac"
    ));

    let mut with_binding = sample_desktop_snapshot();
    {
        let cfg = Arc::make_mut(&mut with_binding.config);
        cfg.custom_eq_presets.push(CustomEqPreset {
            name: "Studio".to_string(),
            bands_db: [1.5, 0.0, -1.0, 2.0, 3.0, 0.0, 0.0, 0.0, 0.0, 0.0],
        });
        cfg.device_eq_profiles
            .insert("pipewire/dac".to_string(), "Studio".to_string());
    }

    let cfg_json = serde_json::to_value(UiConfigDto::from(with_binding.config.as_ref()))
        .expect("serialize UiConfigDto");
    assert_eq!(cfg_json["device_auto_eq_enabled"], serde_json::json!(true));
    assert_eq!(
        cfg_json["custom_eq_presets"],
        serde_json::json!([{"name":"Studio","bands_db":[1.5,0.0,-1.0,2.0,3.0,0.0,0.0,0.0,0.0,0.0]}])
    );
    assert_eq!(
        cfg_json["device_eq_profiles"],
        serde_json::json!({"pipewire/dac":"Studio"})
    );
}

#[test]
fn lyrics_offset_cmds_deserialize_and_serialize_snapshot() {
    let set_cmd: BackendCmd =
        serde_json::from_str(r#"{"type":"SetLyricsOffset","offset_ms":-400}"#)
            .expect("deserialize SetLyricsOffset");
    assert!(matches!(
        set_cmd,
        BackendCmd::SetLyricsOffset { offset_ms: -400 }
    ));

    let step_cmd: BackendCmd =
        serde_json::from_str(r#"{"type":"StepLyricsOffset","delta_ms":100}"#)
            .expect("deserialize StepLyricsOffset");
    assert!(matches!(
        step_cmd,
        BackendCmd::StepLyricsOffset { delta_ms: 100 }
    ));

    let mut shifted = sample_desktop_snapshot();
    Arc::make_mut(&mut shifted.lyrics).lyrics_offset_ms = 300;

    let dto_json =
        serde_json::to_value(UiSnapshotDto::from(&shifted)).expect("serialize UiSnapshotDto");
    assert_eq!(dto_json["lyrics_offset_ms"], serde_json::json!(300));
}

#[test]
fn save_queue_as_personal_playlist_cmd_deserializes() {
    let cmd: BackendCmd =
        serde_json::from_str(r#"{"type":"SaveQueueAsPersonalPlaylist","name":"Night Queue"}"#)
            .expect("deserialize SaveQueueAsPersonalPlaylist");
    assert!(matches!(
        cmd,
        BackendCmd::SaveQueueAsPersonalPlaylist { name } if name == "Night Queue"
    ));
}

#[test]
fn mini_mode_saved_window_bounds_converts_hidpi_and_restores_fallbacks() {
    let saved = compute_saved_window_bounds(Some((2560, 1640)), Some(2.0), Some((120, 80)), true);
    assert_eq!(
        saved,
        SavedWindowBounds {
            width: 1280.0,
            height: 820.0,
            x: Some(120),
            y: Some(80),
            maximized: true,
        }
    );

    assert_eq!(
        resolve_restore_window_bounds(Some(saved)),
        (1280.0, 820.0, Some((120, 80)), true)
    );
    assert_eq!(
        resolve_restore_window_bounds(None),
        (
            FULL_WINDOW_DEFAULT_WIDTH,
            FULL_WINDOW_DEFAULT_HEIGHT,
            None,
            false
        )
    );

    let clamped = compute_saved_window_bounds(Some((400, 300)), Some(0.0), None, false);
    assert_eq!(clamped.width, FULL_WINDOW_MIN_WIDTH);
    assert_eq!(clamped.height, FULL_WINDOW_MIN_HEIGHT);
    assert_eq!(clamped.x, None);
    assert_eq!(clamped.y, None);
    assert!(!clamped.maximized);
}

#[test]
fn playlist_import_dedup_export_cmds_deserialize_and_format_command_works() {
    let import_cmd: BackendCmd = serde_json::from_str(
        r##"{"type":"ImportPersonalPlaylist","content":"#EXTM3U\nhttps://music.youtube.com/watch?v=test-track-1\n","fallback_name":"Imported"}"##,
    )
    .expect("deserialize ImportPersonalPlaylist");
    assert!(matches!(
        import_cmd,
        BackendCmd::ImportPersonalPlaylist { content, fallback_name }
            if content.contains("test-track-1") && fallback_name == "Imported"
    ));

    let dedup_cmd: BackendCmd =
        serde_json::from_str(r#"{"type":"DeduplicatePersonalPlaylist","id":"personal:pl-1"}"#)
            .expect("deserialize DeduplicatePersonalPlaylist");
    assert!(matches!(
        dedup_cmd,
        BackendCmd::DeduplicatePersonalPlaylist { id } if id == "personal:pl-1"
    ));

    let export_cmd: BackendCmd = serde_json::from_str(
        r#"{"type":"ExportPlaylist","name":"Road Mix","tracks":[],"format":"m3u8"}"#,
    )
    .expect("deserialize ExportPlaylist");
    assert!(matches!(
        export_cmd,
        BackendCmd::ExportPlaylist { name, tracks, format }
            if name == "Road Mix" && tracks.is_empty() && format == "m3u8"
    ));

    let track = Track {
        album: "Test Album".to_string(),
        duration_secs: Some(210),
        ..sample_ipc_track("test-track-1", "Test Song")
    };

    let m3u8 = format_playlist_export(
        "Road Mix".to_string(),
        vec![track.clone()],
        "m3u8".to_string(),
    )
    .expect("format m3u8");
    assert!(m3u8.starts_with("#EXTM3U\n#PLAYLIST:Road Mix\n"));
    assert!(m3u8.contains("#EXT-SONATA-ID:test-track-1"));
    assert!(m3u8.contains("https://music.youtube.com/watch?v=test-track-1"));

    let json = format_playlist_export("Road Mix".to_string(), vec![track], "json".to_string())
        .expect("format json");
    let parsed: serde_json::Value = serde_json::from_str(&json).expect("valid json export");
    assert_eq!(parsed["version"], 1);
    assert_eq!(parsed["name"], "Road Mix");
    assert_eq!(parsed["tracks"][0]["id"], "test-track-1");

    let err = format_playlist_export("Road Mix".to_string(), vec![], "csv".to_string())
        .expect_err("unsupported format must error");
    assert!(err.contains("csv"));
}

#[test]
fn automix_dtos_serialize_defaults_and_track_fingerprint() {
    let mut snap = sample_desktop_snapshot();
    assert!(!snap.config.automix_enabled);
    assert!(!snap.connect.automix_models_ready);
    assert!(!snap.connect.automix_models_downloading);

    let dto = UiSnapshotDto::from(&snap);
    let json = serde_json::to_value(&dto).expect("serialize UiSnapshotDto");
    assert_eq!(json["config"]["automix_enabled"], false);
    assert_eq!(json["automix_models_ready"], false);
    assert_eq!(json["automix_models_downloading"], false);
    assert_eq!(json["automix_models_total_bytes"], 0);

    Arc::make_mut(&mut snap.config).automix_enabled = true;
    Arc::make_mut(&mut snap.connect).automix_models_ready = true;
    let updated_json =
        serde_json::to_value(UiSnapshotDto::from(&snap)).expect("serialize updated automix");
    assert_eq!(updated_json["config"]["automix_enabled"], true);
    assert_eq!(updated_json["automix_models_ready"], true);

    let toggle: BackendCmd =
        serde_json::from_str(r#"{"type":"ToggleAutomix"}"#).expect("ToggleAutomix");
    assert!(matches!(toggle, BackendCmd::ToggleAutomix));

    let dl: BackendCmd =
        serde_json::from_str(r#"{"type":"DownloadAutomixModels"}"#).expect("DownloadAutomixModels");
    assert!(matches!(dl, BackendCmd::DownloadAutomixModels));

    let del: BackendCmd =
        serde_json::from_str(r#"{"type":"DeleteAutomixModels"}"#).expect("DeleteAutomixModels");
    assert!(matches!(del, BackendCmd::DeleteAutomixModels));
}

#[test]
fn sanitize_ui_track_strips_unproxied_self_hosted_urls_and_keeps_local_or_public() {
    let mut raw_self_hosted = Track {
        thumbnail_url: Some("https://jf.example/Items/99/Images/Primary".to_string()),
        ..sample_ipc_track(
            sonata_core::providers::servers::encode_server_item_id(
                ServerKind::Jellyfin,
                "jf-1",
                "99",
            ),
            "Track 99",
        )
    };
    assert!(sanitize_ui_track(&raw_self_hosted).thumbnail_url.is_none());

    raw_self_hosted.thumbnail_url = Some("/cache/art/99.png".to_string());
    assert_eq!(
        sanitize_ui_track(&raw_self_hosted).thumbnail_url.as_deref(),
        Some("/cache/art/99.png")
    );

    let ytm_track = Track {
        thumbnail_url: Some("https://lh3.googleusercontent.com/cover".to_string()),
        ..sample_ipc_track("test-track-1", "YTM")
    };
    assert_eq!(
        sanitize_ui_track(&ytm_track).thumbnail_url.as_deref(),
        Some("https://lh3.googleusercontent.com/cover")
    );
}

#[test]
fn should_replace_subscription_rejects_stale_generations() {
    assert_eq!(should_replace_subscription(2, Some(1)), None);
    assert_eq!(should_replace_subscription(2, Some(2)), Some(2));
    assert_eq!(should_replace_subscription(2, Some(3)), Some(3));
    assert_eq!(should_replace_subscription(2, None), Some(2));
}

#[test]
fn artist_release_classifier_avoids_ep_substring_false_positives() {
    assert!(!is_single_or_ep_release("Deep · 2024"));
    assert!(!is_single_or_ep_release("September"));
    assert!(!is_single_or_ep_release("Album · 2024"));
    assert!(is_single_or_ep_release("EP · 2024"));
    assert!(is_single_or_ep_release("Single · 2024"));
}

#[test]
fn repeat_mode_serializes_as_snake_case_across_ipc_dtos() {
    let mut snap = sample_desktop_snapshot();
    for (mode, expected) in [
        (RepeatMode::Off, "\"off\""),
        (RepeatMode::All, "\"all\""),
        (RepeatMode::One, "\"one\""),
    ] {
        Arc::make_mut(&mut snap.playback).repeat = mode;
        Arc::make_mut(&mut snap.config).repeat_mode = mode;

        let playback_slice = UiPlaybackSliceDto::from_snapshot(&snap, 0.0, 0.0);
        let playback_json = serde_json::to_value(&playback_slice).unwrap();
        assert_eq!(
            serde_json::to_string(&playback_json["repeat"]).unwrap(),
            expected
        );

        let config_dto = UiConfigDto::from(snap.config.as_ref());
        let config_json = serde_json::to_value(&config_dto).unwrap();
        assert_eq!(
            serde_json::to_string(&config_json["repeat_mode"]).unwrap(),
            expected
        );

        let cmd_json = format!(r#"{{"type":"SetRepeat","mode":{expected}}}"#);
        let decoded: BackendCmd = serde_json::from_str(&cmd_json).unwrap();
        assert!(matches!(decoded, BackendCmd::SetRepeat { mode: m } if m == mode));
    }
}

#[test]
fn flattened_ui_snapshot_dto_preserves_exact_129_flat_wire_keys() {
    let snap = sample_desktop_snapshot();
    let json = serde_json::to_value(UiSnapshotDto::from(&snap)).expect("serialize UiSnapshotDto");
    let actual_keys: BTreeSet<&str> = json
        .as_object()
        .expect("UiSnapshotDto must serialize to a JSON object")
        .keys()
        .map(String::as_str)
        .collect();

    let expected_keys: BTreeSet<&str> = [
        "config",
        "active_nav",
        "status_line",
        "available_browsers",
        "signed_in_browser",
        "user_profile",
        "user_avatar_path",
        "signing_in",
        "sign_in_error",
        "provider_state",
        "tidal_device_auth",
        "ytm_playlists",
        "library_albums",
        "library_artists",
        "library_extras_loading",
        "home_chips",
        "active_home_chip",
        "home_shelves",
        "home_loading",
        "home_error",
        "explore_shelves",
        "mood_tiles",
        "explore_loading",
        "mood_page_title",
        "mood_page_shelves",
        "mood_page_loading",
        "shelf_detail",
        "radio_shelves",
        "radio_loading",
        "history_tracks",
        "history_loading",
        "last_played_tracks",
        "recent_searches",
        "search_suggestions",
        "search_query",
        "search_results",
        "search_rich",
        "search_loading",
        "playlist_id",
        "playlist_heading",
        "playlist_subtitle",
        "playlist_cover_url",
        "playlist_editable",
        "playlist_tracks",
        "playlist_loading",
        "album_detail",
        "album_loading",
        "album_error",
        "artist_page",
        "artist_banner_url",
        "artist_loading",
        "artist_error",
        "liked_track_ids",
        "queue",
        "current_index",
        "paused",
        "muted",
        "position_secs",
        "duration_secs",
        "volume",
        "shuffle",
        "repeat",
        "autoplay",
        "stream_badge",
        "upgrading_quality",
        "loading_track",
        "playback_speed",
        "skip_silence",
        "bit_transparent_dsp",
        "audio_devices",
        "audio_pipeline",
        "sleep_timer_remaining_secs",
        "video_mode",
        "video_loading",
        "has_music_video_candidate",
        "available_video_qualities",
        "lyrics",
        "lyrics_providers",
        "active_lyrics_provider_id",
        "lyrics_offset_ms",
        "translated_lyrics",
        "romanized_lyrics",
        "art_path",
        "ambient_rgb",
        "has_motion_cover",
        "motion_cover_path",
        "spotify_notice",
        "update_info",
        "checking_updates",
        "downloaded_tracks",
        "downloaded_collections",
        "synced_collection_ids",
        "downloaded_track_ids",
        "downloading_track_ids",
        "upgrading_downloads",
        "downloads_total_bytes",
        "discord_status",
        "server_profiles",
        "server_statuses",
        "server_health",
        "server_speed_tests",
        "server_speed_testing",
        "active_server_id",
        "server_libraries",
        "server_artists",
        "server_albums",
        "server_playlists",
        "server_tracks",
        "server_current_folder",
        "server_loading",
        "server_test_result",
        "local_tracks",
        "local_scanning",
        "personal_playlists",
        "scrobble_status",
        "stats_window",
        "stats_summary",
        "stats_loading",
        "connect_running",
        "connect_http_port",
        "connect_pin",
        "connect_paired_devices",
        "connect_pending_pair",
        "connect_error",
        "automix_models_ready",
        "automix_models_downloading",
        "automix_models_total_bytes",
        "automix_models_error",
        "mixing_state",
    ]
    .into_iter()
    .collect();

    assert_eq!(expected_keys.len(), 129);
    assert_eq!(actual_keys, expected_keys);
}

#[test]
fn backend_cmd_direct_deserialization_normalizes_edge_cases_and_blocks_internal_variants() {
    let edit_cmd: BackendCmd = serde_json::from_str(
        r#"{"type":"EditPlaylist","playlist_id":"pl-1","title":"   ","description":"  Chill mix  "}"#,
    )
    .expect("deserialize EditPlaylist");
    assert!(matches!(
        edit_cmd,
        BackendCmd::EditPlaylist {
            playlist_id,
            title: None,
            description: Some(desc),
            ..
        } if playlist_id == "pl-1" && desc == "Chill mix"
    ));

    let dl_dir_cmd: BackendCmd =
        serde_json::from_str(r#"{"type":"SetDownloadsDir","path":"  /tmp/dl  "}"#)
            .expect("deserialize SetDownloadsDir");
    assert!(matches!(
        dl_dir_cmd,
        BackendCmd::SetDownloadsDir { path: Some(p) } if p == std::path::Path::new("/tmp/dl")
    ));

    let dl_track_cmd: BackendCmd =
        serde_json::from_str(r#"{"type":"DownloadTrack","track":{"id":"v1","title":"Song","artist":"Art","album":"","album_id":null,"duration_secs":null,"thumbnail_url":null,"liked":false,"set_video_id":null,"audio_badge":null,"is_explicit":false,"source":"YouTubeMusic"}}"#)
            .expect("deserialize DownloadTrack without optional collection fields");
    assert!(matches!(
        dl_track_cmd,
        BackendCmd::DownloadTrack {
            collection_id: None,
            collection_title: None,
            ..
        }
    ));

    let select_srv_cmd: BackendCmd =
        serde_json::from_str(r#"{"type":"SelectServer","server_id":"srv-1"}"#)
            .expect("deserialize SelectServer without optional fields");
    assert!(matches!(
        select_srv_cmd,
        BackendCmd::SelectServer {
            server_id,
            library_id: None,
            folder_path: None,
        } if server_id == "srv-1"
    ));

    let add_local_cmd: BackendCmd =
        serde_json::from_str(r#"{"type":"AddLocalMusicDir","path":"/music/flac"}"#)
            .expect("deserialize AddLocalMusicDir");
    assert!(matches!(
        add_local_cmd,
        BackendCmd::AddLocalMusicDir { path } if path == std::path::Path::new("/music/flac")
    ));

    let chip_cmd: BackendCmd = serde_json::from_str(
        r#"{"type":"SelectHomeChip","chip":{"title":"Focus","params":"ggMPO","selected":true}}"#,
    )
    .expect("deserialize SelectHomeChip");
    assert!(matches!(
        chip_cmd,
        BackendCmd::SelectHomeChip { chip: Some(c) } if c.label == "Focus" && c.params == "ggMPO"
    ));

    // Internal lifecycle variants must NOT be deserializable via IPC.
    assert!(serde_json::from_str::<BackendCmd>(r#"{"type":"Shutdown"}"#).is_err());
    assert!(serde_json::from_str::<BackendCmd>(r#"{"type":"SetWindowVisible","0":true}"#).is_err());
    assert!(serde_json::from_str::<BackendCmd>(r#"{"type":"SetWindowVisible"}"#).is_err());
}
