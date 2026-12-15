//! Self-hosted server DTO sanitization and delta slice projections for desktop IPC.
//!
//! 1. **Credential Sanitization (`sanitize_server_profile`)**: Strips secret tokens, API keys,
//!    and passwords before serializing server profiles to the webview.
//! 2. **Delta Slice (`UiServersSliceDto`)**: Emits server libraries, browse items, health/speed
//!    diagnostics, and connection results only when the servers slice revision changes.

use crate::backend::DesktopSnapshot;
use crate::ipc::library::{sanitize_ui_tracks, UiHomeCardDto};
use serde::Serialize;
use sonata_core::providers::servers::{
    ServerHealthReport, ServerLibrary, ServerProfile, ServerSpeedTestReport,
};
use sonata_core::providers::{Playlist, Track};
use std::collections::HashMap;

pub(crate) fn sanitize_server_profile(profile: &ServerProfile) -> ServerProfile {
    let mut clean = profile.clone();
    clean.password = None;
    clean.api_key = None;
    clean.access_token = None;
    clean.bearer_token = None;
    clean
}

#[derive(Debug, Clone, Serialize)]
pub(crate) struct UiServersSliceDto {
    pub server_profiles: Vec<ServerProfile>,
    pub server_statuses: HashMap<String, String>,
    pub server_health: HashMap<String, ServerHealthReport>,
    pub server_speed_tests: HashMap<String, ServerSpeedTestReport>,
    pub server_speed_testing: Vec<String>,
    pub active_server_id: Option<String>,
    pub server_libraries: Vec<ServerLibrary>,
    pub server_artists: Vec<UiHomeCardDto>,
    pub server_albums: Vec<UiHomeCardDto>,
    pub server_playlists: Vec<Playlist>,
    pub server_tracks: Vec<Track>,
    pub server_current_folder: Option<String>,
    pub server_loading: bool,
    pub server_test_result: Option<Result<String, String>>,
}

impl From<&DesktopSnapshot> for UiServersSliceDto {
    fn from(s: &DesktopSnapshot) -> Self {
        let sv = &s.servers;
        Self {
            server_profiles: sv
                .server_profiles
                .iter()
                .map(sanitize_server_profile)
                .collect(),
            server_statuses: sv.server_statuses.clone(),
            server_health: sv.server_health.clone(),
            server_speed_tests: sv.server_speed_tests.clone(),
            server_speed_testing: sv.server_speed_testing.iter().cloned().collect(),
            active_server_id: sv.active_server_id.clone(),
            server_libraries: sv.server_libraries.clone(),
            server_artists: sv.server_artists.iter().map(UiHomeCardDto::from).collect(),
            server_albums: sv.server_albums.iter().map(UiHomeCardDto::from).collect(),
            server_playlists: sv.server_playlists.clone(),
            server_tracks: sanitize_ui_tracks(&sv.server_tracks),
            server_current_folder: sv.server_current_folder.clone(),
            server_loading: sv.server_loading,
            server_test_result: sv.server_test_result.clone(),
        }
    }
}
