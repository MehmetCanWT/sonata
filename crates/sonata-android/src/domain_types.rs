//! UniFFI record/enum DTOs for self-hosted servers, personal playlists, scrobbling, stats, and Automix.
//!
//! 1. **Self-Hosted Servers & Playlists**: `AndroidServerProfile`, health/speed reports, libraries,
//!    WebDAV listings, and `AndroidPersonalPlaylist`.
//! 2. **Scrobbling & Listening Stats**: `AndroidScrobbleConfig`, `AndroidStatsWindow`, and summaries.
//! 3. **Cipher & Automix Records**: `AndroidSolvedCipher`, `AndroidTrackAnalysis`, DSP buffers, and
//!    `AndroidTransitionPlan`.

use crate::media_types::{AndroidHomeCard, AndroidTrack};
use serde::{Deserialize, Serialize};
use sonata_core::automix::{
    ClapAnalysis, HfUpdateCheckResult, HfUpdateStatus, TrackAnalysis, TransitionKind,
    TransitionPlan,
};
use sonata_core::mixes::{MixKind, MixReason, MixSnapshot, MixTrack, TimeBucket};
use sonata_core::playlists::PersonalPlaylist;
use sonata_core::providers::servers::{
    ServerHealthReport, ServerKind, ServerLibrary, ServerProfile, ServerSearchResult,
    ServerSpeedTestReport,
};
use sonata_core::scrobble::{
    LastFmConfig, ListenBrainzConfig, ScrobbleCheckResult, ScrobbleConfig,
};
use sonata_core::stats::{
    AlbumStat, ArtistStat, MixExclusion, SourceStat, StatsSummary, StatsWindow,
    TasteClusterSummary, TrackStat,
};
use std::path::PathBuf;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize, uniffi::Enum)]
pub enum AndroidServerKind {
    Jellyfin,
    Subsonic,
    WebDav,
    Smb,
}

impl From<ServerKind> for AndroidServerKind {
    fn from(kind: ServerKind) -> Self {
        match kind {
            ServerKind::Jellyfin => Self::Jellyfin,
            ServerKind::Subsonic => Self::Subsonic,
            ServerKind::WebDav => Self::WebDav,
            ServerKind::Smb => Self::Smb,
        }
    }
}

impl From<AndroidServerKind> for ServerKind {
    fn from(kind: AndroidServerKind) -> Self {
        match kind {
            AndroidServerKind::Jellyfin => Self::Jellyfin,
            AndroidServerKind::Subsonic => Self::Subsonic,
            AndroidServerKind::WebDav => Self::WebDav,
            AndroidServerKind::Smb => Self::Smb,
        }
    }
}

#[derive(Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidServerProfile {
    pub id: String,
    pub name: String,
    pub kind: AndroidServerKind,
    pub base_url: String,
    pub enabled: bool,
    pub username: Option<String>,
    pub password: Option<String>,
    pub api_key: Option<String>,
    pub access_token: Option<String>,
    pub user_id: Option<String>,
    pub bearer_token: Option<String>,
    pub library_ids: Vec<String>,
    #[serde(default)]
    #[uniffi(default = None)]
    pub share: Option<String>,
    #[serde(default)]
    #[uniffi(default = None)]
    pub domain: Option<String>,
    #[serde(default)]
    #[uniffi(default = None)]
    pub local_mount_path: Option<String>,
    #[serde(default)]
    #[uniffi(default = false)]
    pub allow_insecure_lan_http: bool,
}

impl std::fmt::Debug for AndroidServerProfile {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        let redact = |opt: &Option<String>| -> &'static str {
            if opt.as_deref().is_some_and(|v| !v.is_empty()) {
                "[redacted]"
            } else {
                "<none>"
            }
        };
        f.debug_struct("AndroidServerProfile")
            .field("id", &self.id)
            .field("name", &self.name)
            .field("kind", &self.kind)
            .field(
                "base_url",
                &sonata_core::redaction::stream_url(&self.base_url),
            )
            .field("enabled", &self.enabled)
            .field("username", &self.username)
            .field("password", &redact(&self.password))
            .field("api_key", &redact(&self.api_key))
            .field("access_token", &redact(&self.access_token))
            .field("user_id", &self.user_id)
            .field("bearer_token", &redact(&self.bearer_token))
            .field("library_ids", &self.library_ids)
            .field("share", &self.share)
            .field("domain", &self.domain)
            .field("local_mount_path", &self.local_mount_path)
            .field("allow_insecure_lan_http", &self.allow_insecure_lan_http)
            .finish()
    }
}

impl From<ServerProfile> for AndroidServerProfile {
    fn from(p: ServerProfile) -> Self {
        Self {
            id: p.id,
            name: p.name,
            kind: p.kind.into(),
            base_url: p.base_url,
            enabled: p.enabled,
            username: p.username,
            password: p.password,
            api_key: p.api_key,
            access_token: p.access_token,
            user_id: p.user_id,
            bearer_token: p.bearer_token,
            library_ids: p.library_ids,
            share: p.share,
            domain: p.domain,
            local_mount_path: p
                .local_mount_path
                .map(|path| path.to_string_lossy().into_owned()),
            allow_insecure_lan_http: p.allow_insecure_lan_http,
        }
    }
}

impl From<AndroidServerProfile> for ServerProfile {
    fn from(p: AndroidServerProfile) -> Self {
        let clean_opt = |opt: Option<String>| -> Option<String> {
            opt.and_then(|s| {
                let trimmed = s.trim().to_string();
                (!trimmed.is_empty()).then_some(trimmed)
            })
        };
        Self {
            id: p.id,
            name: p.name,
            kind: p.kind.into(),
            base_url: p.base_url,
            enabled: p.enabled,
            username: p.username,
            password: p.password,
            api_key: p.api_key,
            access_token: p.access_token,
            user_id: p.user_id,
            bearer_token: p.bearer_token,
            library_ids: p.library_ids,
            share: clean_opt(p.share),
            domain: clean_opt(p.domain),
            local_mount_path: clean_opt(p.local_mount_path).map(PathBuf::from),
            allow_insecure_lan_http: p.allow_insecure_lan_http,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidServerHealthReport {
    pub alive: bool,
    pub latency_ms: Option<u64>,
    pub message: String,
}

impl From<ServerHealthReport> for AndroidServerHealthReport {
    fn from(report: ServerHealthReport) -> Self {
        Self {
            alive: report.alive,
            latency_ms: report.latency_ms,
            message: report.message,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidServerSpeedTestReport {
    pub alive: bool,
    pub latency_ms: u64,
    pub download_mbps: Option<f64>,
    pub bytes_tested: u64,
    pub sample_note: String,
}

impl From<ServerSpeedTestReport> for AndroidServerSpeedTestReport {
    fn from(report: ServerSpeedTestReport) -> Self {
        Self {
            alive: report.alive,
            latency_ms: report.latency_ms,
            download_mbps: report.download_mbps,
            bytes_tested: report.bytes_tested,
            sample_note: report.sample_note,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidPersonalPlaylist {
    pub id: String,
    pub name: String,
    pub tracks: Vec<AndroidTrack>,
    pub created_at_epoch_secs: u64,
    pub updated_at_epoch_secs: u64,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct AndroidDeduplicateResult {
    pub playlist: AndroidPersonalPlaylist,
    pub removed_count: u32,
}

impl From<PersonalPlaylist> for AndroidPersonalPlaylist {
    fn from(playlist: PersonalPlaylist) -> Self {
        Self {
            id: playlist.id,
            name: playlist.name,
            tracks: playlist
                .tracks
                .into_iter()
                .map(AndroidTrack::from)
                .collect(),
            created_at_epoch_secs: playlist.created_at_epoch_secs,
            updated_at_epoch_secs: playlist.updated_at_epoch_secs,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidServerLibrary {
    pub id: String,
    pub name: String,
    pub kind: String,
}

impl From<ServerLibrary> for AndroidServerLibrary {
    fn from(lib: ServerLibrary) -> Self {
        Self {
            id: lib.id,
            name: lib.name,
            kind: lib.kind,
        }
    }
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct AndroidServerAlbum {
    pub id: String,
    pub title: String,
    pub subtitle: String,
    pub year: Option<String>,
    pub cover_url: Option<String>,
    pub tracks: Vec<AndroidTrack>,
}

#[derive(Debug, Clone, Default, uniffi::Record)]
pub struct AndroidServerSearchResult {
    pub tracks: Vec<AndroidTrack>,
    pub albums: Vec<AndroidHomeCard>,
    pub artists: Vec<AndroidHomeCard>,
    pub playlists: Vec<AndroidHomeCard>,
}

impl From<ServerSearchResult> for AndroidServerSearchResult {
    fn from(res: ServerSearchResult) -> Self {
        Self {
            tracks: res.tracks.into_iter().map(AndroidTrack::from).collect(),
            albums: res.albums.into_iter().map(AndroidHomeCard::from).collect(),
            artists: res.artists.into_iter().map(AndroidHomeCard::from).collect(),
            playlists: res
                .playlists
                .into_iter()
                .map(AndroidHomeCard::from)
                .collect(),
        }
    }
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct AndroidWebDavListing {
    pub folders: Vec<AndroidServerLibrary>,
    pub tracks: Vec<AndroidTrack>,
}

#[derive(Clone, Default, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidLastFmConfig {
    pub enabled: bool,
    pub api_key: String,
    pub api_secret: String,
    pub session_key: String,
    pub username: String,
}

impl std::fmt::Debug for AndroidLastFmConfig {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        let redact = |v: &str| -> &'static str {
            if v.trim().is_empty() {
                "<none>"
            } else {
                "[redacted]"
            }
        };
        f.debug_struct("AndroidLastFmConfig")
            .field("enabled", &self.enabled)
            .field("api_key", &redact(&self.api_key))
            .field("api_secret", &redact(&self.api_secret))
            .field("session_key", &redact(&self.session_key))
            .field("username", &self.username)
            .finish()
    }
}

impl From<LastFmConfig> for AndroidLastFmConfig {
    fn from(c: LastFmConfig) -> Self {
        Self {
            enabled: c.enabled,
            api_key: c.api_key,
            api_secret: c.api_secret,
            session_key: c.session_key,
            username: c.username,
        }
    }
}

impl From<AndroidLastFmConfig> for LastFmConfig {
    fn from(c: AndroidLastFmConfig) -> Self {
        Self {
            enabled: c.enabled,
            api_key: c.api_key.trim().to_string(),
            api_secret: c.api_secret.trim().to_string(),
            session_key: c.session_key.trim().to_string(),
            username: c.username.trim().to_string(),
        }
    }
}

#[derive(Clone, Default, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidListenBrainzConfig {
    pub enabled: bool,
    pub token: String,
    pub username: String,
}

impl std::fmt::Debug for AndroidListenBrainzConfig {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        let token_status = if self.token.trim().is_empty() {
            "<none>"
        } else {
            "[redacted]"
        };
        f.debug_struct("AndroidListenBrainzConfig")
            .field("enabled", &self.enabled)
            .field("token", &token_status)
            .field("username", &self.username)
            .finish()
    }
}

impl From<ListenBrainzConfig> for AndroidListenBrainzConfig {
    fn from(c: ListenBrainzConfig) -> Self {
        Self {
            enabled: c.enabled,
            token: c.token,
            username: c.username,
        }
    }
}

impl From<AndroidListenBrainzConfig> for ListenBrainzConfig {
    fn from(c: AndroidListenBrainzConfig) -> Self {
        Self {
            enabled: c.enabled,
            token: c.token.trim().to_string(),
            username: c.username.trim().to_string(),
        }
    }
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidScrobbleConfig {
    pub lastfm: AndroidLastFmConfig,
    pub listenbrainz: AndroidListenBrainzConfig,
}

impl From<ScrobbleConfig> for AndroidScrobbleConfig {
    fn from(c: ScrobbleConfig) -> Self {
        Self {
            lastfm: AndroidLastFmConfig::from(c.lastfm),
            listenbrainz: AndroidListenBrainzConfig::from(c.listenbrainz),
        }
    }
}

impl From<AndroidScrobbleConfig> for ScrobbleConfig {
    fn from(c: AndroidScrobbleConfig) -> Self {
        Self {
            lastfm: LastFmConfig::from(c.lastfm),
            listenbrainz: ListenBrainzConfig::from(c.listenbrainz),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidScrobbleCheckResult {
    pub ok: bool,
    pub service: String,
    pub username: String,
    pub message: String,
}

impl From<ScrobbleCheckResult> for AndroidScrobbleCheckResult {
    fn from(r: ScrobbleCheckResult) -> Self {
        Self {
            ok: r.ok,
            service: r.service,
            username: r.username,
            message: r.message,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize, uniffi::Enum)]
pub enum AndroidStatsWindow {
    Week,
    Month,
    Year,
    AllTime,
}

impl From<AndroidStatsWindow> for StatsWindow {
    fn from(w: AndroidStatsWindow) -> Self {
        match w {
            AndroidStatsWindow::Week => Self::Week,
            AndroidStatsWindow::Month => Self::Month,
            AndroidStatsWindow::Year => Self::Year,
            AndroidStatsWindow::AllTime => Self::AllTime,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidArtistStat {
    pub artist: String,
    pub plays: u64,
    pub minutes: u64,
}

impl From<ArtistStat> for AndroidArtistStat {
    fn from(s: ArtistStat) -> Self {
        Self {
            artist: s.artist,
            plays: s.plays,
            minutes: s.minutes,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidTrackStat {
    pub track_id: String,
    pub title: String,
    pub artist: String,
    pub album: String,
    pub source_tag: String,
    pub plays: u64,
    pub minutes: u64,
}

impl From<TrackStat> for AndroidTrackStat {
    fn from(s: TrackStat) -> Self {
        Self {
            track_id: s.track_id,
            title: s.title,
            artist: s.artist,
            album: s.album,
            source_tag: s.source_tag,
            plays: s.plays,
            minutes: s.minutes,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidAlbumStat {
    pub album: String,
    pub artist: String,
    pub plays: u64,
    pub minutes: u64,
}

impl From<AlbumStat> for AndroidAlbumStat {
    fn from(s: AlbumStat) -> Self {
        Self {
            album: s.album,
            artist: s.artist,
            plays: s.plays,
            minutes: s.minutes,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidSourceStat {
    pub source_tag: String,
    pub plays: u64,
    pub minutes: u64,
}

impl From<SourceStat> for AndroidSourceStat {
    fn from(s: SourceStat) -> Self {
        Self {
            source_tag: s.source_tag,
            plays: s.plays,
            minutes: s.minutes,
        }
    }
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidStatsSummary {
    pub total_plays: u64,
    pub total_minutes: u64,
    pub unique_tracks: u64,
    pub unique_artists: u64,
    pub streak_days: u64,
    pub top_artists: Vec<AndroidArtistStat>,
    pub top_tracks: Vec<AndroidTrackStat>,
    pub top_albums: Vec<AndroidAlbumStat>,
    pub source_breakdown: Vec<AndroidSourceStat>,
}

impl From<StatsSummary> for AndroidStatsSummary {
    fn from(s: StatsSummary) -> Self {
        Self {
            total_plays: s.total_plays,
            total_minutes: s.total_minutes,
            unique_tracks: s.unique_tracks,
            unique_artists: s.unique_artists,
            streak_days: s.streak_days,
            top_artists: s
                .top_artists
                .into_iter()
                .map(AndroidArtistStat::from)
                .collect(),
            top_tracks: s
                .top_tracks
                .into_iter()
                .map(AndroidTrackStat::from)
                .collect(),
            top_albums: s
                .top_albums
                .into_iter()
                .map(AndroidAlbumStat::from)
                .collect(),
            source_breakdown: s
                .source_breakdown
                .into_iter()
                .map(AndroidSourceStat::from)
                .collect(),
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidSolvedCipher {
    pub sig: Option<String>,
    pub n: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidModelAnalysisCounts {
    pub analyzed_track_count: u64,
    pub clap_count: u64,
    pub discovery_candidate_count: u64,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidTrackAnalysis {
    pub track_id: String,
    pub analysis_version: u32,
    pub duration_secs: f64,
    pub bpm: Option<f64>,
    pub beats_secs: Vec<f64>,
    pub downbeats_secs: Vec<f64>,
    pub vocal_activity: Vec<f32>,
    pub intro_end_secs: Option<f64>,
    pub outro_start_secs: Option<f64>,
    pub loudness_rms_db: f64,
    pub camelot_key: Option<String>,
    pub model_version: Option<u32>,
    pub analyzed_at: i64,
}

impl From<TrackAnalysis> for AndroidTrackAnalysis {
    fn from(a: TrackAnalysis) -> Self {
        Self {
            track_id: a.track_id,
            analysis_version: a.analysis_version,
            duration_secs: a.duration_secs,
            bpm: a.bpm,
            beats_secs: a.beats,
            downbeats_secs: a.downbeats,
            vocal_activity: a.vocal_activity,
            intro_end_secs: a.intro_end_secs,
            outro_start_secs: a.outro_start_secs,
            loudness_rms_db: a.loudness_rms_db,
            camelot_key: a.camelot_key,
            model_version: a.model_version,
            analyzed_at: a.analyzed_at,
        }
    }
}

impl From<AndroidTrackAnalysis> for TrackAnalysis {
    fn from(a: AndroidTrackAnalysis) -> Self {
        Self {
            track_id: a.track_id,
            analysis_version: a.analysis_version,
            duration_secs: a.duration_secs,
            bpm: a.bpm,
            beats: a.beats_secs,
            downbeats: a.downbeats_secs,
            vocal_activity: a.vocal_activity,
            intro_end_secs: a.intro_end_secs,
            outro_start_secs: a.outro_start_secs,
            loudness_rms_db: a.loudness_rms_db,
            camelot_key: a.camelot_key,
            model_version: a.model_version,
            analyzed_at: a.analyzed_at,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidAnchorScore {
    pub label: String,
    pub score: f32,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidClapAnalysis {
    pub model_version: u32,
    pub embedding: Vec<f32>,
    pub top_anchors: Vec<AndroidAnchorScore>,
}

impl From<ClapAnalysis> for AndroidClapAnalysis {
    fn from(c: ClapAnalysis) -> Self {
        Self {
            model_version: c.model_version,
            embedding: c.embedding,
            top_anchors: c
                .top_anchors
                .into_iter()
                .map(|(label, score)| AndroidAnchorScore { label, score })
                .collect(),
        }
    }
}

impl From<AndroidClapAnalysis> for ClapAnalysis {
    fn from(c: AndroidClapAnalysis) -> Self {
        Self {
            model_version: c.model_version,
            embedding: c.embedding,
            top_anchors: c
                .top_anchors
                .into_iter()
                .map(|a| (a.label, a.score))
                .collect(),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidMelFeatures {
    pub frames: u32,
    pub n_mels: u32,
    pub sample_rate: u32,
    pub data: Vec<f32>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidHfModelStatus {
    pub kind: String,
    pub display_name: String,
    pub license: String,
    pub hf_repo: String,
    pub hf_file_path: String,
    pub filename: String,
    pub installed: bool,
    pub verified: bool,
    pub revision_sha: Option<String>,
    pub size_bytes: u64,
    pub last_checked_unix: Option<i64>,
    pub error: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidHfUpdateResult {
    pub kind: String,
    pub status: String,
    pub installed_revision: Option<String>,
    pub remote_revision: Option<String>,
    pub size_bytes: u64,
    pub message: String,
}

pub(crate) fn hf_update_status_key(status: HfUpdateStatus) -> &'static str {
    match status {
        HfUpdateStatus::UpToDate => "up_to_date",
        HfUpdateStatus::Updated => "updated",
        HfUpdateStatus::Installed => "installed",
        HfUpdateStatus::SkippedCooldown => "skipped_cooldown",
        HfUpdateStatus::Failed => "failed",
    }
}

impl From<HfUpdateCheckResult> for AndroidHfUpdateResult {
    fn from(r: HfUpdateCheckResult) -> Self {
        Self {
            kind: r.kind.as_key().to_string(),
            status: hf_update_status_key(r.status).to_string(),
            installed_revision: r.installed_revision,
            remote_revision: r.remote_revision,
            size_bytes: r.size_bytes,
            message: r.message,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidDiscoverySeed {
    pub canonical_key: String,
    pub title: String,
    pub artist: String,
    pub artist_key: String,
    pub recording_mbid: Option<String>,
    pub artist_mbid: Option<String>,
    pub weight: f32,
    pub cluster_id: Option<i64>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidDiscoveryCandidate {
    pub candidate_key: String,
    pub title: String,
    pub artist: String,
    pub artist_key: String,
    pub recording_mbid: Option<String>,
    pub artist_mbid: Option<String>,
    pub source: String,
    pub seed_key: Option<String>,
    pub seed_cluster_id: Option<i64>,
    pub collab_score: f32,
    pub global_popularity: f32,
    pub tags: Vec<String>,
    pub resolved_track_id: Option<String>,
    pub resolve_state: String,
}

pub(crate) fn f32_slice_to_le_bytes(samples: &[f32]) -> Vec<u8> {
    let mut out = Vec::with_capacity(samples.len().saturating_mul(4));
    for &sample in samples {
        out.extend_from_slice(&sample.to_le_bytes());
    }
    out
}

pub(crate) fn le_bytes_to_f32_vec(bytes: &[u8]) -> Vec<f32> {
    bytes
        .as_chunks::<4>()
        .0
        .iter()
        .map(|&chunk| f32::from_le_bytes(chunk))
        .collect()
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidSonataMel {
    pub frames: u32,
    pub n_mels: u32,
    pub data: Vec<u8>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidIntroOutroAndRms {
    pub intro_end_secs: Option<f64>,
    pub outro_start_secs: Option<f64>,
    pub loudness_rms_db: f64,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidTransitionPlan {
    pub kind: String,
    pub out_cue_secs: f64,
    pub in_cue_secs: f64,
    pub overlap_secs: f64,
    pub tempo_ratio: f64,
    pub tempo_ramp_start_ratio: f64,
    pub vocal_clash_avoided: bool,
    pub out_bpm: Option<f64>,
    pub in_bpm: Option<f64>,
    pub loop_mix_bars: Option<u8>,
    pub loop_start_secs: Option<f64>,
    pub loop_end_secs: Option<f64>,
    pub out_camelot_key: Option<String>,
    pub in_camelot_key: Option<String>,
    pub harmonic_compatible: Option<bool>,
    pub reason: String,
}

impl From<TransitionPlan> for AndroidTransitionPlan {
    fn from(plan: TransitionPlan) -> Self {
        let kind = match plan.kind {
            TransitionKind::BeatAlignedCrossfade => "beat_aligned_crossfade".to_string(),
            TransitionKind::LoopMix => "loop_mix".to_string(),
            TransitionKind::PlainCrossfadeFallback => "plain_crossfade_fallback".to_string(),
            TransitionKind::Bypass(_) => "bypass".to_string(),
        };
        let (loop_mix_bars, loop_start_secs, loop_end_secs) = match plan.loop_mix {
            Some(lm) => (
                Some(lm.bar_count),
                Some(lm.loop_start_secs),
                Some(lm.loop_end_secs),
            ),
            None => (None, None, None),
        };
        Self {
            kind,
            out_cue_secs: plan.out_cue_secs,
            in_cue_secs: plan.in_cue_secs,
            overlap_secs: plan.overlap_secs,
            tempo_ratio: plan.tempo_ratio,
            tempo_ramp_start_ratio: plan.tempo_ramp_start_ratio,
            vocal_clash_avoided: plan.vocal_clash_avoided,
            out_bpm: plan.out_bpm,
            in_bpm: plan.in_bpm,
            loop_mix_bars,
            loop_start_secs,
            loop_end_secs,
            out_camelot_key: plan.out_camelot_key,
            in_camelot_key: plan.in_camelot_key,
            harmonic_compatible: plan.harmonic_compatible,
            reason: plan.reason,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize, uniffi::Enum)]
pub enum AndroidMixKind {
    OnRepeat,
    ForgottenFavorites,
    Discovery,
    TimeOfDay,
    TasteCluster,
    ChillFocus,
    EnergyBoost,
}

impl From<MixKind> for AndroidMixKind {
    fn from(k: MixKind) -> Self {
        match k {
            MixKind::OnRepeat => Self::OnRepeat,
            MixKind::ForgottenFavorites => Self::ForgottenFavorites,
            MixKind::Discovery => Self::Discovery,
            MixKind::TimeOfDay => Self::TimeOfDay,
            MixKind::TasteCluster => Self::TasteCluster,
            MixKind::ChillFocus => Self::ChillFocus,
            MixKind::EnergyBoost => Self::EnergyBoost,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize, uniffi::Enum)]
pub enum AndroidTimeBucket {
    Morning,
    Afternoon,
    Evening,
    LateNight,
}

impl From<TimeBucket> for AndroidTimeBucket {
    fn from(b: TimeBucket) -> Self {
        match b {
            TimeBucket::Morning => Self::Morning,
            TimeBucket::Afternoon => Self::Afternoon,
            TimeBucket::Evening => Self::Evening,
            TimeBucket::LateNight => Self::LateNight,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Enum)]
pub enum AndroidMixReason {
    PlayedRecently {
        count: u32,
        days: u32,
    },
    ForgottenFavorite {
        days_since_last: u32,
        total_completed: u32,
    },
    LikedFavorite,
    SessionNeighbor {
        seed_title: String,
    },
    SimilarArtistInLibrary {
        seed_artist: String,
    },
    AcousticMatch {
        bpm: Option<u32>,
    },
    TimeOfDayFit {
        bucket: AndroidTimeBucket,
    },
    DiscoveredFromSeed {
        seed_title: String,
    },
    MoodClusterMatch {
        mood_label: String,
    },
    ListenBrainzExplore,
    ColdStartRecentlyAdded,
}

impl From<MixReason> for AndroidMixReason {
    fn from(r: MixReason) -> Self {
        match r {
            MixReason::PlayedRecently { count, days } => Self::PlayedRecently { count, days },
            MixReason::ForgottenFavorite {
                days_since_last,
                total_completed,
            } => Self::ForgottenFavorite {
                days_since_last,
                total_completed,
            },
            MixReason::LikedFavorite => Self::LikedFavorite,
            MixReason::SessionNeighbor { seed_title } => Self::SessionNeighbor { seed_title },
            MixReason::SimilarArtistInLibrary { seed_artist } => {
                Self::SimilarArtistInLibrary { seed_artist }
            }
            MixReason::AcousticMatch { bpm } => Self::AcousticMatch { bpm },
            MixReason::TimeOfDayFit { bucket } => Self::TimeOfDayFit {
                bucket: bucket.into(),
            },
            MixReason::DiscoveredFromSeed { seed_title } => Self::DiscoveredFromSeed { seed_title },
            MixReason::MoodClusterMatch { mood_label } => Self::MoodClusterMatch { mood_label },
            MixReason::ListenBrainzExplore => Self::ListenBrainzExplore,
            MixReason::ColdStartRecentlyAdded => Self::ColdStartRecentlyAdded,
        }
    }
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct AndroidMixTrack {
    pub track: AndroidTrack,
    pub score: f32,
    pub reason: AndroidMixReason,
    pub cluster_id: Option<u16>,
}

impl From<MixTrack> for AndroidMixTrack {
    fn from(mt: MixTrack) -> Self {
        Self {
            track: mt.track.into(),
            score: mt.score,
            reason: mt.reason.into(),
            cluster_id: mt.cluster_id,
        }
    }
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct AndroidPersonalMix {
    pub id: String,
    pub kind: AndroidMixKind,
    pub title: String,
    pub subtitle: String,
    pub seed: u64,
    pub generated_at_unix: u64,
    pub is_personalized: bool,
    pub skipped_missing_count: u32,
    pub used_clap_count: u32,
    pub used_listening_events: u32,
    pub tracks: Vec<AndroidMixTrack>,
}

impl From<MixSnapshot> for AndroidPersonalMix {
    fn from(s: MixSnapshot) -> Self {
        Self {
            id: s.id,
            kind: s.kind.into(),
            title: s.title,
            subtitle: s.subtitle,
            seed: s.seed,
            generated_at_unix: s.generated_at_unix,
            is_personalized: s.is_personalized,
            skipped_missing_count: s.skipped_missing_count,
            used_clap_count: s.used_clap_count,
            used_listening_events: s.used_listening_events,
            tracks: s.tracks.into_iter().map(AndroidMixTrack::from).collect(),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidTasteClusterSummary {
    pub cluster_count: u32,
    pub total_samples: u64,
    pub top_moods: Vec<AndroidAnchorScore>,
}

impl From<TasteClusterSummary> for AndroidTasteClusterSummary {
    fn from(summary: TasteClusterSummary) -> Self {
        Self {
            cluster_count: summary.cluster_count,
            total_samples: summary.total_samples,
            top_moods: summary
                .top_moods
                .into_iter()
                .map(|(label, score)| AndroidAnchorScore { label, score })
                .collect(),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidMixExclusion {
    pub scope: String,
    pub key: String,
    pub display_label: String,
    pub created_at_unix: u64,
}

impl From<MixExclusion> for AndroidMixExclusion {
    fn from(ex: MixExclusion) -> Self {
        Self {
            scope: ex.scope,
            key: ex.key,
            display_label: ex.display_label,
            created_at_unix: ex.created_at_unix,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidLocalTrackTags {
    pub title: String,
    pub artist: String,
    pub album: String,
    pub album_artist: String,
    pub genre: String,
    pub year: Option<u32>,
    pub track_number: Option<u32>,
    pub disc_number: Option<u32>,
    pub comment: String,
    pub has_cover: bool,
}

impl From<sonata_core::providers::local_tags::LocalTrackTags> for AndroidLocalTrackTags {
    fn from(t: sonata_core::providers::local_tags::LocalTrackTags) -> Self {
        Self {
            title: t.title,
            artist: t.artist,
            album: t.album,
            album_artist: t.album_artist,
            genre: t.genre,
            year: t.year,
            track_number: t.track_number,
            disc_number: t.disc_number,
            comment: t.comment,
            has_cover: t.has_cover,
        }
    }
}

impl From<AndroidLocalTrackTags> for sonata_core::providers::local_tags::LocalTrackTags {
    fn from(t: AndroidLocalTrackTags) -> Self {
        Self {
            title: t.title,
            artist: t.artist,
            album: t.album,
            album_artist: t.album_artist,
            genre: t.genre,
            year: t.year,
            track_number: t.track_number,
            disc_number: t.disc_number,
            comment: t.comment,
            has_cover: t.has_cover,
        }
    }
}
