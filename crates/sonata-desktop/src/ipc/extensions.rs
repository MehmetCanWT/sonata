//! Tauri v2 IPC commands for user-installed JS extensions.

use crate::backend::UiWindowCmd;
use crate::ipc::AppState;
use serde_json::Value;
use sonata_core::extensions::adapter::{
    ExtensionArtistDetail, ExtensionCollectionDetail, ExtensionSearchResult, ExtensionUrlMatch,
};
use sonata_core::extensions::manifest::RegistryDocument;
use sonata_core::extensions::signed_session::PendingSessionVerification;
use sonata_core::extensions::store::ExtensionRoleConfig;
use sonata_core::extensions::{
    ExtensionRoleKind, ExtensionsSnapshot, InstalledExtensionView, ServiceHealthStatus,
};
use std::collections::HashMap;
use std::path::PathBuf;
use tauri::State;

#[tauri::command]
pub(crate) fn extensions_get_snapshot(state: State<'_, AppState>) -> ExtensionsSnapshot {
    state.backend.extensions().snapshot()
}

#[tauri::command]
pub(crate) async fn extensions_add_registry(
    state: State<'_, AppState>,
    url: String,
    name: Option<String>,
) -> Result<RegistryDocument, String> {
    let mgr = state.backend.extensions();
    mgr.add_registry(&url, name)
        .await
        .map_err(|e| e.to_string())
}

#[tauri::command]
pub(crate) fn extensions_remove_registry(
    state: State<'_, AppState>,
    url: String,
) -> Result<ExtensionsSnapshot, String> {
    let mgr = state.backend.extensions();
    mgr.remove_registry(&url).map_err(|e| e.to_string())?;
    Ok(mgr.snapshot())
}

#[tauri::command]
pub(crate) async fn extensions_fetch_registry(
    state: State<'_, AppState>,
    url: String,
) -> Result<RegistryDocument, String> {
    let mgr = state.backend.extensions();
    mgr.fetch_registry(&url).await.map_err(|e| e.to_string())
}

#[tauri::command]
pub(crate) async fn extensions_install_from_registry(
    state: State<'_, AppState>,
    registry_url: String,
    ext_id: String,
) -> Result<InstalledExtensionView, String> {
    let mgr = state.backend.extensions();
    mgr.install_from_registry(&registry_url, &ext_id)
        .await
        .map_err(|e| e.to_string())
}

#[tauri::command]
pub(crate) async fn extensions_install_from_file(
    state: State<'_, AppState>,
    path: String,
) -> Result<InstalledExtensionView, String> {
    let mgr = state.backend.extensions();
    let file_path = PathBuf::from(path);
    let bytes = tokio::fs::read(&file_path)
        .await
        .map_err(|e| format!("Failed to read .sflx file: {e}"))?;
    tokio::task::spawn_blocking(move || mgr.install_from_sflx_bytes(&bytes))
        .await
        .map_err(|e| e.to_string())?
        .map_err(|e| e.to_string())
}

#[tauri::command]
pub(crate) fn extensions_uninstall(
    state: State<'_, AppState>,
    ext_id: String,
) -> Result<ExtensionsSnapshot, String> {
    let mgr = state.backend.extensions();
    mgr.uninstall(&ext_id).map_err(|e| e.to_string())?;
    Ok(mgr.snapshot())
}

#[tauri::command]
pub(crate) fn extensions_update_config(
    state: State<'_, AppState>,
    ext_id: String,
    enabled: bool,
    roles: ExtensionRoleConfig,
    selected_quality: Option<String>,
    settings: HashMap<String, Value>,
) -> Result<InstalledExtensionView, String> {
    let mgr = state.backend.extensions();
    mgr.update_config(&ext_id, enabled, roles, selected_quality, settings)
        .map_err(|e| e.to_string())
}

#[tauri::command]
pub(crate) fn extensions_set_priority(
    state: State<'_, AppState>,
    kind: ExtensionRoleKind,
    ordered_ids: Vec<String>,
) -> Result<ExtensionsSnapshot, String> {
    let mgr = state.backend.extensions();
    mgr.set_priority(kind, ordered_ids)
        .map_err(|e| e.to_string())?;
    Ok(mgr.snapshot())
}

#[tauri::command]
pub(crate) fn extensions_set_allow_local_network(
    state: State<'_, AppState>,
    allow: bool,
) -> Result<ExtensionsSnapshot, String> {
    let mgr = state.backend.extensions();
    mgr.set_allow_local_network(allow)
        .map_err(|e| e.to_string())?;
    Ok(mgr.snapshot())
}

#[tauri::command]
pub(crate) async fn extensions_run_action(
    state: State<'_, AppState>,
    ext_id: String,
    action: String,
) -> Result<Value, String> {
    let mgr = state.backend.extensions();
    mgr.run_action(&ext_id, &action)
        .await
        .map_err(|e| e.to_string())
}

#[tauri::command]
pub(crate) async fn extensions_check_health(
    state: State<'_, AppState>,
    ext_id: String,
) -> Result<Vec<ServiceHealthStatus>, String> {
    let mgr = state.backend.extensions();
    mgr.check_health(&ext_id).await.map_err(|e| e.to_string())
}

#[tauri::command]
pub(crate) async fn extensions_search(
    state: State<'_, AppState>,
    ext_id: String,
    query: String,
    filter: Option<String>,
    limit: Option<usize>,
) -> Result<ExtensionSearchResult, String> {
    let mgr = state.backend.extensions();
    let res = mgr
        .search(&ext_id, &query, filter.as_deref(), limit.unwrap_or(25))
        .await;
    if let Err(ref err) = res {
        if sonata_core::extensions::is_verification_required_error(&err.to_string()) {
            if let Some(pending) = mgr.pending_verification(Some(&ext_id)) {
                let _ = state.win_tx.send(UiWindowCmd::OpenExtensionVerification {
                    ext_id: pending.extension_id,
                    auth_url: pending.auth_url,
                });
            }
        }
    }
    res.map_err(|e| e.to_string())
}

#[tauri::command]
pub(crate) async fn extensions_get_album(
    state: State<'_, AppState>,
    ext_id: String,
    album_id: String,
) -> Result<Option<ExtensionCollectionDetail>, String> {
    let mgr = state.backend.extensions();
    mgr.get_album(&ext_id, &album_id)
        .await
        .map_err(|e| e.to_string())
}

#[tauri::command]
pub(crate) async fn extensions_get_playlist(
    state: State<'_, AppState>,
    ext_id: String,
    playlist_id: String,
) -> Result<Option<ExtensionCollectionDetail>, String> {
    let mgr = state.backend.extensions();
    mgr.get_playlist(&ext_id, &playlist_id)
        .await
        .map_err(|e| e.to_string())
}

#[tauri::command]
pub(crate) async fn extensions_get_artist(
    state: State<'_, AppState>,
    ext_id: String,
    artist_id: String,
) -> Result<Option<ExtensionArtistDetail>, String> {
    let mgr = state.backend.extensions();
    mgr.get_artist(&ext_id, &artist_id)
        .await
        .map_err(|e| e.to_string())
}

#[tauri::command]
pub(crate) async fn extensions_handle_url(
    state: State<'_, AppState>,
    url: String,
) -> Result<Option<ExtensionUrlMatch>, String> {
    let mgr = state.backend.extensions();
    mgr.handle_url(&url).await.map_err(|e| e.to_string())
}

#[tauri::command]
pub(crate) async fn extensions_start_verification(
    state: State<'_, AppState>,
    ext_id: String,
) -> Result<Option<PendingSessionVerification>, String> {
    let mgr = state.backend.extensions();
    let pending = mgr
        .start_session_verification(&ext_id)
        .await
        .map_err(|e| e.to_string())?;
    if let Some(ref p) = pending {
        let _ = state.win_tx.send(UiWindowCmd::OpenExtensionVerification {
            ext_id: p.extension_id.clone(),
            auth_url: p.auth_url.clone(),
        });
    }
    Ok(pending)
}

#[tauri::command]
pub(crate) fn extensions_pending_verification(
    state: State<'_, AppState>,
    ext_id: Option<String>,
) -> Option<PendingSessionVerification> {
    state
        .backend
        .extensions()
        .pending_verification(ext_id.as_deref())
}

#[tauri::command]
pub(crate) async fn extensions_complete_grant(
    state: State<'_, AppState>,
    ext_id: String,
    grant_or_url: String,
) -> Result<ExtensionsSnapshot, String> {
    let mgr = state.backend.extensions();
    mgr.complete_session_grant(&ext_id, &grant_or_url)
        .await
        .map_err(|e| e.to_string())?;
    Ok(mgr.snapshot())
}

#[tauri::command]
pub(crate) fn extensions_clear_session(
    state: State<'_, AppState>,
    ext_id: String,
) -> Result<ExtensionsSnapshot, String> {
    let mgr = state.backend.extensions();
    mgr.clear_session(&ext_id).map_err(|e| e.to_string())?;
    Ok(mgr.snapshot())
}
