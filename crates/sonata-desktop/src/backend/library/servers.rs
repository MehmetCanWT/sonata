//! Self-hosted server profile management, health checks, speed tests, and browsing for the desktop backend.
//!
//! 1. **Profile Lifecycle**: `test_server_draft`, `save_server_profile`, `toggle_server_enabled`, and `remove_server_profile`.
//! 2. **Diagnostics**: `probe_all_server_health`, `probe_server_health`, and `run_server_speed_test`.
//! 3. **Browsing**: `load_server_browse` fetches Jellyfin, Subsonic, SMB, and WebDAV libraries and proxies artwork.

use super::art_proxy::{
    proxy_self_hosted_art_map, rewrite_cards_thumbs, rewrite_playlists_thumbs,
    rewrite_tracks_thumbs,
};
use crate::backend::types::InternalEvent;
use crate::backend::BackendEngine;
use sonata_core::providers::servers::{
    jellyfin, parse_server_item_id, save_server_profiles, validate_server_transport, webdav,
    ServerClient, ServerKind, ServerLibrary, ServerProfile,
};
use std::path::PathBuf;

impl BackendEngine {
    pub(in crate::backend) fn probe_all_server_health(&mut self) {
        let ids: Vec<String> = self
            .published
            .servers
            .server_profiles
            .iter()
            .map(|p| p.id.clone())
            .collect();
        for sid in ids {
            self.probe_server_health(sid);
        }
    }

    pub(in crate::backend) fn probe_server_health(&mut self, server_id: String) {
        let Some(profile) = self
            .published
            .servers
            .server_profiles
            .iter()
            .find(|p| p.id == server_id)
            .cloned()
        else {
            return;
        };
        let client = self.server_client.clone();
        let int_tx = self.int_tx.clone();
        tokio::spawn(async move {
            let report = client.probe_server_health(&profile).await;
            let _ = int_tx.send(InternalEvent::ServerHealthProbed { server_id, report });
        });
    }

    pub(in crate::backend) fn run_server_speed_test(&mut self, server_id: String) {
        let Some(profile) = self
            .published
            .servers
            .server_profiles
            .iter()
            .find(|p| p.id == server_id)
            .cloned()
        else {
            return;
        };
        let lang = self.published.config.language;
        self.published
            .servers
            .mutate(|sv| sv.server_speed_testing.insert(server_id.clone()));
        self.published.status.mutate(|st| {
            st.status_line = sonata_runtime::i18n::fmt_speed_test_for(lang, &profile.name);
        });
        let client = self.server_client.clone();
        let int_tx = self.int_tx.clone();
        tokio::spawn(async move {
            let report = client.run_speed_test(&profile).await;
            let _ = int_tx.send(InternalEvent::ServerSpeedTestFinished { server_id, report });
        });
    }

    #[allow(clippy::too_many_arguments)]
    pub(in crate::backend) fn test_server_draft(
        &mut self,
        name: String,
        kind: ServerKind,
        base_url: String,
        username: Option<String>,
        password: Option<String>,
        api_key: Option<String>,
        bearer_token: Option<String>,
        share: Option<String>,
        domain: Option<String>,
        local_mount_path: Option<PathBuf>,
        allow_insecure_lan_http: bool,
    ) {
        self.published
            .servers
            .mutate(|sv| sv.server_test_result = None);
        let int_tx = self.int_tx.clone();
        let lang = self.published.config.language;
        tokio::spawn(async move {
            let mut profile = build_server_profile(
                None,
                &name,
                kind,
                &base_url,
                username,
                password,
                api_key,
                bearer_token,
                share,
                domain,
                local_mount_path,
                allow_insecure_lan_http,
            );
            let res = prepare_and_ping_server(&mut profile, lang).await;
            let _ = int_tx.send(InternalEvent::ServerTested {
                server_id: None,
                result: res,
            });
        });
    }

    #[allow(clippy::too_many_arguments)]
    pub(in crate::backend) fn save_server_profile(
        &mut self,
        id: Option<String>,
        name: String,
        kind: ServerKind,
        base_url: String,
        username: Option<String>,
        password: Option<String>,
        api_key: Option<String>,
        bearer_token: Option<String>,
        share: Option<String>,
        domain: Option<String>,
        local_mount_path: Option<PathBuf>,
        allow_insecure_lan_http: bool,
    ) {
        let int_tx = self.int_tx.clone();
        let lang = self.published.config.language;
        let existing = id
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .and_then(|eid| {
                self.published
                    .servers
                    .server_profiles
                    .iter()
                    .find(|p| p.id == eid)
            });
        let mut profile = build_saved_server_profile(
            existing,
            id.as_deref(),
            &name,
            kind,
            &base_url,
            username,
            password,
            api_key,
            bearer_token,
            share,
            domain,
            local_mount_path,
            allow_insecure_lan_http,
        );
        tokio::spawn(async move {
            if let Err(err) = validate_server_transport(&profile).await {
                let _ = int_tx.send(InternalEvent::ServerTested {
                    server_id: None,
                    result: Err(err.to_string()),
                });
                return;
            }
            let ping_res = prepare_and_ping_server(&mut profile, lang).await;
            let message = match ping_res {
                Ok(msg) => sonata_runtime::i18n::fmt_saved_server(lang, &profile.name, &msg),
                Err(err) => {
                    sonata_runtime::i18n::fmt_saved_server_warning(lang, &profile.name, &err)
                }
            };
            let _ = int_tx.send(InternalEvent::ServerSaved { profile, message });
        });
    }

    pub(in crate::backend) fn toggle_server_enabled(&mut self, server_id: String) {
        let toggled = self.published.servers.mutate(|sv| {
            if let Some(profile) = sv.server_profiles.iter_mut().find(|p| p.id == server_id) {
                profile.enabled = !profile.enabled;
                true
            } else {
                false
            }
        });
        if !toggled {
            return;
        }
        let profiles = self.published.servers.server_profiles.clone();
        let paths = self.paths.clone();
        tokio::spawn(async move {
            let _ =
                tokio::task::spawn_blocking(move || save_server_profiles(&paths, &profiles)).await;
        });
    }

    pub(in crate::backend) fn remove_server_profile(&mut self, server_id: String) {
        let next_active = self.published.servers.mutate(|sv| {
            sv.server_profiles.retain(|p| p.id != server_id);
            sv.server_statuses.remove(&server_id);
            if sv.active_server_id.as_deref() == Some(server_id.as_str()) {
                sv.active_server_id = sv.server_profiles.first().map(|p| p.id.clone());
                sv.server_libraries.clear();
                sv.server_artists.clear();
                sv.server_albums.clear();
                sv.server_playlists.clear();
                sv.server_tracks.clear();
                sv.server_current_folder = None;
                sv.active_server_id.clone()
            } else {
                None
            }
        });
        if let Some(next_id) = next_active {
            self.load_server_browse(next_id, None, None);
        }
        let profiles = self.published.servers.server_profiles.clone();
        let paths = self.paths.clone();
        tokio::spawn(async move {
            let _ =
                tokio::task::spawn_blocking(move || save_server_profiles(&paths, &profiles)).await;
        });
        let s = sonata_runtime::i18n::strings(self.published.config.language);
        self.published
            .status
            .mutate(|st| st.status_line = s.removed_server_profile.to_string());
    }

    pub(in crate::backend) fn load_server_browse(
        &mut self,
        server_id: String,
        library_id: Option<String>,
        folder_path: Option<String>,
    ) {
        let Some(profile) = self
            .published
            .servers
            .server_profiles
            .iter()
            .find(|p| p.id == server_id)
            .cloned()
        else {
            return;
        };
        self.server_req_id = self.server_req_id.wrapping_add(1);
        let req_id = self.server_req_id;
        self.published.servers.mutate(|sv| {
            sv.active_server_id = Some(server_id.clone());
            sv.server_loading = true;
        });
        let client = self.server_client.clone();
        let int_tx = self.int_tx.clone();
        let paths = self.paths.clone();
        let cache_limit = self.published.config.cache_limit_bytes();
        tokio::spawn(async move {
            if profile.kind == ServerKind::WebDav {
                let raw_folder = folder_path.as_deref().map(|raw| {
                    parse_server_item_id(raw)
                        .map(|r| r.item_id)
                        .unwrap_or_else(|| raw.to_string())
                });
                match webdav::browse_folder(&profile, raw_folder.as_deref()).await {
                    Ok(mut listing) => {
                        let libs = listing
                            .folders
                            .into_iter()
                            .map(|f| ServerLibrary {
                                id: sonata_core::providers::servers::encode_server_item_id(
                                    ServerKind::WebDav,
                                    &profile.id,
                                    &f.path,
                                ),
                                name: f.name,
                                kind: "folder".to_string(),
                            })
                            .collect();
                        let urls: Vec<String> = listing
                            .tracks
                            .iter()
                            .filter_map(|t| t.thumbnail_url.clone())
                            .collect();
                        let map =
                            proxy_self_hosted_art_map(&client, &profile, urls, &paths, cache_limit)
                                .await;
                        rewrite_tracks_thumbs(&mut listing.tracks, &map);
                        let _ = int_tx.send(InternalEvent::ServerBrowseLoaded {
                            req_id,
                            server_id,
                            folder_path: raw_folder,
                            libraries: libs,
                            artists: Vec::new(),
                            albums: Vec::new(),
                            playlists: Vec::new(),
                            tracks: listing.tracks,
                            error: None,
                        });
                    }
                    Err(err) => {
                        let _ = int_tx.send(InternalEvent::ServerBrowseLoaded {
                            req_id,
                            server_id,
                            folder_path,
                            libraries: Vec::new(),
                            artists: Vec::new(),
                            albums: Vec::new(),
                            playlists: Vec::new(),
                            tracks: Vec::new(),
                            error: Some(err.to_string()),
                        });
                    }
                }
                return;
            }

            let lib_arg = library_id.as_deref();
            let (libs_res, artists_res, albums_res, playlists_res) = tokio::join!(
                client.list_libraries(&profile),
                client.list_artists(&profile, lib_arg),
                client.list_albums(&profile, lib_arg, None),
                client.list_playlists(&profile),
            );
            let tracks = if profile.kind == ServerKind::Smb {
                if let Some(lid) = lib_arg {
                    client
                        .get_playlist_tracks(&profile, lid)
                        .await
                        .unwrap_or_default()
                } else {
                    client
                        .get_playlist_tracks(&profile, ".")
                        .await
                        .unwrap_or_default()
                }
            } else {
                Vec::new()
            };
            let error = libs_res
                .as_ref()
                .err()
                .or(albums_res.as_ref().err())
                .or(playlists_res.as_ref().err())
                .map(|e| e.to_string());
            let mut artists = artists_res.unwrap_or_default();
            let mut albums = albums_res.unwrap_or_default();
            let mut playlists = playlists_res.unwrap_or_default();
            let mut tracks = tracks;
            let mut urls = Vec::new();
            for c in artists.iter().chain(albums.iter()) {
                if let Some(u) = &c.thumbnail_url {
                    urls.push(u.clone());
                }
            }
            for p in &playlists {
                if let Some(u) = &p.thumbnail_url {
                    urls.push(u.clone());
                }
            }
            for t in &tracks {
                if let Some(u) = &t.thumbnail_url {
                    urls.push(u.clone());
                }
            }
            let map = proxy_self_hosted_art_map(&client, &profile, urls, &paths, cache_limit).await;
            rewrite_cards_thumbs(&mut artists, &map, &profile);
            rewrite_cards_thumbs(&mut albums, &map, &profile);
            rewrite_playlists_thumbs(&mut playlists, &map, &profile);
            rewrite_tracks_thumbs(&mut tracks, &map);
            let _ = int_tx.send(InternalEvent::ServerBrowseLoaded {
                req_id,
                server_id,
                folder_path: None,
                libraries: libs_res.unwrap_or_default(),
                artists,
                albums,
                playlists,
                tracks,
                error,
            });
        });
    }
}

#[allow(clippy::too_many_arguments)]
fn build_server_profile(
    existing_id: Option<&str>,
    name: &str,
    kind: ServerKind,
    base_url: &str,
    username: Option<String>,
    password: Option<String>,
    api_key: Option<String>,
    bearer_token: Option<String>,
    share: Option<String>,
    domain: Option<String>,
    local_mount_path: Option<PathBuf>,
    allow_insecure_lan_http: bool,
) -> ServerProfile {
    let clean_name = if name.trim().is_empty() {
        kind.display_name().to_string()
    } else {
        name.trim().to_string()
    };
    let id = existing_id
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string)
        .unwrap_or_else(|| {
            let slug: String = clean_name
                .chars()
                .filter(|c| c.is_ascii_alphanumeric())
                .map(|c| c.to_ascii_lowercase())
                .take(12)
                .collect();
            let nanos = std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .map(|d| d.as_millis() % 100_000)
                .unwrap_or(0);
            format!("{}-{slug}-{nanos}", kind.short_tag().to_ascii_lowercase())
        });
    let opt = |v: Option<String>| {
        v.and_then(|s| {
            let t = s.trim().to_string();
            if t.is_empty() {
                None
            } else {
                Some(t)
            }
        })
    };
    let mut profile = ServerProfile::new(id, clean_name, kind, base_url.trim());
    profile.username = opt(username);
    profile.password = opt(password);
    profile.api_key = opt(api_key);
    profile.bearer_token = opt(bearer_token);
    profile.share = opt(share);
    profile.domain = opt(domain);
    profile.local_mount_path = local_mount_path.filter(|p| !p.as_os_str().is_empty());
    profile.allow_insecure_lan_http = allow_insecure_lan_http;
    profile
}

#[allow(clippy::too_many_arguments)]
pub(in crate::backend) fn build_saved_server_profile(
    existing: Option<&ServerProfile>,
    existing_id: Option<&str>,
    name: &str,
    kind: ServerKind,
    base_url: &str,
    username: Option<String>,
    password: Option<String>,
    api_key: Option<String>,
    bearer_token: Option<String>,
    share: Option<String>,
    domain: Option<String>,
    local_mount_path: Option<PathBuf>,
    allow_insecure_lan_http: bool,
) -> ServerProfile {
    let mut profile = build_server_profile(
        existing_id,
        name,
        kind,
        base_url,
        username,
        password,
        api_key,
        bearer_token,
        share,
        domain,
        local_mount_path,
        allow_insecure_lan_http,
    );
    if let Some(prev) = existing {
        profile.enabled = prev.enabled;
        if profile.domain.is_none() {
            profile.domain = prev.domain.clone();
        }
        if profile.local_mount_path.is_none() {
            profile.local_mount_path = prev.local_mount_path.clone();
        }
        if prev.kind == profile.kind && prev.normalized_base_url() == profile.normalized_base_url()
        {
            let no_new_secret = profile.password.is_none()
                && profile.api_key.is_none()
                && profile.bearer_token.is_none();
            if profile.password.is_none() {
                profile.password = prev.password.clone();
            }
            if profile.api_key.is_none() {
                profile.api_key = prev.api_key.clone();
            }
            if profile.bearer_token.is_none() {
                profile.bearer_token = prev.bearer_token.clone();
            }
            if profile.share.is_none() {
                profile.share = prev.share.clone();
            }
            if no_new_secret {
                profile.access_token = prev.access_token.clone();
                profile.user_id = prev.user_id.clone();
            }
        }
    }
    profile
}

async fn prepare_and_ping_server(
    profile: &mut ServerProfile,
    lang: sonata_runtime::i18n::AppLanguage,
) -> Result<String, String> {
    if profile.normalized_base_url().is_empty()
        && !(profile.kind == ServerKind::Smb && profile.local_mount_path.is_some())
    {
        return Err(sonata_runtime::i18n::strings(lang)
            .server_url_required
            .to_string());
    }
    validate_server_transport(profile)
        .await
        .map_err(|err| err.to_string())?;
    if profile.kind == ServerKind::Jellyfin
        && profile
            .api_key
            .as_deref()
            .is_none_or(|s| s.trim().is_empty())
        && profile
            .access_token
            .as_deref()
            .is_none_or(|s| s.trim().is_empty())
    {
        let user = profile.username.as_deref().unwrap_or("").trim();
        let pass = profile.password.as_deref().unwrap_or("");
        if !user.is_empty() {
            let auth = jellyfin::authenticate_by_name_with_policy(
                &profile.normalized_base_url(),
                user,
                pass,
                &profile.id,
                profile.allow_insecure_lan_http,
            )
            .await
            .map_err(|err| err.to_string())?;
            profile.access_token = Some(auth.access_token);
            profile.user_id = Some(auth.user_id);
        }
    }
    let client = ServerClient::new();
    client.ping(profile).await.map_err(|err| err.to_string())
}
