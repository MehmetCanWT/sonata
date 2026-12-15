//! Key handlers for remote media servers, listening stats, scrobbling forms, and Sonata Connect modals.
//!
//! 1. **Self-Hosted Servers**: Handles server manager, add/edit server form, and remote server browser.
//! 2. **Stats & Scrobbling**: Handles listening stats time windows/playback and Last.fm / ListenBrainz credential forms.
//! 3. **Sonata Connect**: Handles paired device management and incoming pairing approval prompts.

use super::push_plain_char;
use crate::app::{
    ActiveModal, App, LastFmField, ListenBrainzField, ServerBrowserTab, ServerFormField,
    ServerFormState, TextInputTarget,
};
use crate::ui::modals::{settings_row_index, SettingsRow};
use crossterm::event::{KeyCode, KeyEvent, KeyModifiers};
use sonata_core::providers::servers::ServerKind;
use sonata_core::stats::StatsWindow;

pub(super) fn handle_connect_pair_key(app: &mut App, key: KeyEvent) -> bool {
    if app.connect_pending_pair.is_none() {
        return false;
    }
    match key.code {
        KeyCode::Char('y') | KeyCode::Char('Y') | KeyCode::Enter => {
            app.approve_connect_pair();
            true
        }
        KeyCode::Char('n') | KeyCode::Char('N') | KeyCode::Esc => {
            app.reject_connect_pair();
            true
        }
        _ => false,
    }
}

pub(super) fn handle_server_manager_key(app: &mut App, key: KeyEvent) {
    let count = app.server_profiles.len();
    let ActiveModal::ServerManager(ref mut sel) = app.modal else {
        return;
    };
    let cur = *sel;
    match key.code {
        KeyCode::Esc | KeyCode::Char('q') => {
            app.modal = ActiveModal::Settings(settings_row_index(app, SettingsRow::Servers));
        }
        KeyCode::Down | KeyCode::Char('j') if count > 0 => *sel = (cur + 1) % count,
        KeyCode::Up | KeyCode::Char('k') if count > 0 => *sel = (cur + count - 1) % count,
        KeyCode::Char('a') => {
            app.modal = ActiveModal::AddServer(ServerFormState::default());
        }
        KeyCode::Char('e') if count > 0 => {
            let idx = cur.min(count - 1);
            let form = ServerFormState::from_profile(&app.server_profiles[idx]);
            app.modal = ActiveModal::AddServer(form);
        }
        KeyCode::Char('t') if count > 0 => {
            let idx = cur.min(count - 1);
            let id = app.server_profiles[idx].id.clone();
            app.probe_server_health(&id);
        }
        KeyCode::Char('s') if count > 0 => {
            let idx = cur.min(count - 1);
            let id = app.server_profiles[idx].id.clone();
            app.run_server_speed_test(&id);
        }
        KeyCode::Enter | KeyCode::Char(' ') if count > 0 => {
            let idx = cur.min(count - 1);
            let id = app.server_profiles[idx].id.clone();
            app.toggle_server_enabled(&id);
        }
        KeyCode::Char('b') if count > 0 => {
            let idx = cur.min(count - 1);
            let profile = app.server_profiles[idx].clone();
            app.open_server_browser(profile);
        }
        KeyCode::Char('d') | KeyCode::Char('x') | KeyCode::Delete if count > 0 => {
            let idx = cur.min(count - 1);
            let id = app.server_profiles[idx].id.clone();
            app.remove_server_profile(&id);
            let next_len = app.server_profiles.len();
            app.modal = ActiveModal::ServerManager(if next_len == 0 {
                0
            } else {
                idx.min(next_len - 1)
            });
        }
        _ => {}
    }
}

fn cycle_server_kind(kind: ServerKind, forward: bool) -> ServerKind {
    match (kind, forward) {
        (ServerKind::Jellyfin, true) => ServerKind::Subsonic,
        (ServerKind::Subsonic, true) => ServerKind::Smb,
        (ServerKind::Smb, true) => ServerKind::WebDav,
        (ServerKind::WebDav, true) => ServerKind::Jellyfin,
        (ServerKind::Jellyfin, false) => ServerKind::WebDav,
        (ServerKind::Subsonic, false) => ServerKind::Jellyfin,
        (ServerKind::Smb, false) => ServerKind::Subsonic,
        (ServerKind::WebDav, false) => ServerKind::Smb,
    }
}

pub(super) fn handle_add_server_key(app: &mut App, key: KeyEvent) {
    let ActiveModal::AddServer(ref mut form) = app.modal else {
        return;
    };
    if key.modifiers.contains(KeyModifiers::CONTROL) && key.code == KeyCode::Char('t') {
        let snapshot = form.clone();
        app.test_server_form(&snapshot);
        return;
    }
    match key.code {
        KeyCode::Esc => app.modal = ActiveModal::ServerManager(0),
        KeyCode::Tab | KeyCode::Down => form.focused = form.focused.next_for_kind(form.kind),
        KeyCode::BackTab | KeyCode::Up => form.focused = form.focused.prev_for_kind(form.kind),
        KeyCode::Left | KeyCode::Right if form.focused == ServerFormField::Kind => {
            form.kind = cycle_server_kind(form.kind, key.code == KeyCode::Right);
        }
        KeyCode::Left | KeyCode::Right | KeyCode::Char(' ')
            if form.focused == ServerFormField::AllowLanHttp =>
        {
            form.allow_insecure_lan_http = !form.allow_insecure_lan_http;
        }
        KeyCode::Enter => {
            if form.focused == ServerFormField::Kind {
                form.kind = cycle_server_kind(form.kind, true);
            } else if form.focused == ServerFormField::AllowLanHttp {
                form.allow_insecure_lan_http = !form.allow_insecure_lan_http;
            } else {
                let snapshot = form.clone();
                app.modal = ActiveModal::ServerManager(0);
                app.save_server_form(&snapshot);
            }
        }
        KeyCode::Backspace => match form.focused {
            ServerFormField::Kind | ServerFormField::AllowLanHttp => {}
            ServerFormField::Name => {
                form.name.pop();
            }
            ServerFormField::BaseUrl => {
                form.base_url.pop();
            }
            ServerFormField::Share => {
                form.share.pop();
            }
            ServerFormField::Domain => {
                form.domain.pop();
            }
            ServerFormField::MountPath => {
                form.mount_path.pop();
            }
            ServerFormField::Username => {
                form.username.pop();
            }
            ServerFormField::Password => {
                form.password.pop();
            }
            ServerFormField::Token => {
                form.token.pop();
            }
        },
        KeyCode::Char(c) => match form.focused {
            ServerFormField::Kind | ServerFormField::AllowLanHttp => {}
            ServerFormField::Name => push_plain_char(&mut form.name, key, c),
            ServerFormField::BaseUrl => push_plain_char(&mut form.base_url, key, c),
            ServerFormField::Share => push_plain_char(&mut form.share, key, c),
            ServerFormField::Domain => push_plain_char(&mut form.domain, key, c),
            ServerFormField::MountPath => push_plain_char(&mut form.mount_path, key, c),
            ServerFormField::Username => push_plain_char(&mut form.username, key, c),
            ServerFormField::Password => push_plain_char(&mut form.password, key, c),
            ServerFormField::Token => push_plain_char(&mut form.token, key, c),
        },
        _ => {}
    }
}

pub(super) fn handle_server_browser_key(app: &mut App, key: KeyEvent) {
    let ActiveModal::ServerBrowser(ref mut st) = app.modal else {
        return;
    };
    let len = match st.tab {
        ServerBrowserTab::Tracks => app.server_tracks.len(),
        ServerBrowserTab::Playlists => app.server_playlists.len(),
        ServerBrowserTab::Albums => app.server_albums.len(),
        ServerBrowserTab::Artists => app.server_artists.len(),
        ServerBrowserTab::Libraries => app.server_libraries.len(),
    };
    match key.code {
        KeyCode::Esc | KeyCode::Char('q') => app.modal = ActiveModal::None,
        KeyCode::Tab | KeyCode::Right | KeyCode::Char('l') => {
            st.tab = st.tab.next();
            st.selected = 0;
        }
        KeyCode::BackTab | KeyCode::Left | KeyCode::Char('h') => {
            st.tab = st.tab.prev();
            st.selected = 0;
        }
        KeyCode::Down | KeyCode::Char('j') if len > 0 => {
            st.selected = (st.selected + 1) % len;
        }
        KeyCode::Up | KeyCode::Char('k') if len > 0 => {
            st.selected = (st.selected + len - 1) % len;
        }
        KeyCode::Char('r') => {
            let sid = st.server_id.clone();
            let folder = st.folder_path.clone();
            app.load_server_browse(sid, None, folder);
        }
        KeyCode::Backspace => {
            let sid = st.server_id.clone();
            let parent = st.folder_path.as_deref().and_then(|p| {
                let trimmed = p.trim_end_matches('/');
                trimmed.rsplit_once('/').map(|(a, _)| a.to_string())
            });
            app.load_server_browse(sid, None, parent);
        }
        KeyCode::Enter => {
            app.activate_server_browser_item();
        }
        _ => {}
    }
}

pub(super) fn handle_listening_stats_key(app: &mut App, key: KeyEvent) {
    let ActiveModal::ListeningStats(ref mut st) = app.modal else {
        return;
    };
    let row_len = match st.tab {
        1 => app.stats_summary.top_artists.len(),
        2 => app.stats_summary.top_albums.len(),
        _ => app.stats_summary.top_tracks.len(),
    };
    match key.code {
        KeyCode::Esc | KeyCode::Char('q') => app.modal = ActiveModal::None,
        KeyCode::Char('1') => {
            st.selected = 0;
            app.refresh_listening_stats(StatsWindow::Week);
        }
        KeyCode::Char('2') => {
            st.selected = 0;
            app.refresh_listening_stats(StatsWindow::Month);
        }
        KeyCode::Char('3') => {
            st.selected = 0;
            app.refresh_listening_stats(StatsWindow::Year);
        }
        KeyCode::Char('4') => {
            st.selected = 0;
            app.refresh_listening_stats(StatsWindow::AllTime);
        }
        KeyCode::Tab | KeyCode::Right | KeyCode::Char('l') => {
            st.tab = (st.tab + 1) % 3;
            st.selected = 0;
        }
        KeyCode::BackTab | KeyCode::Left | KeyCode::Char('h') => {
            st.tab = (st.tab + 2) % 3;
            st.selected = 0;
        }
        KeyCode::Down | KeyCode::Char('j') if row_len > 0 => {
            st.selected = (st.selected + 1) % row_len;
        }
        KeyCode::Up | KeyCode::Char('k') if row_len > 0 => {
            st.selected = (st.selected + row_len - 1) % row_len;
        }
        KeyCode::Char('r') => app.refresh_listening_stats(app.stats_window),
        KeyCode::Enter if st.tab == 0 && row_len > 0 => {
            let idx = st.selected.min(row_len - 1);
            if let Some(stat) = app.stats_summary.top_tracks.get(idx) {
                let source = match stat.source_tag.trim().to_ascii_uppercase().as_str() {
                    "SPF" => sonata_core::providers::ProviderSource::Spotify,
                    "DZR" => sonata_core::providers::ProviderSource::Deezer,
                    "TDL" => sonata_core::providers::ProviderSource::Tidal,
                    "QBZ" => sonata_core::providers::ProviderSource::Qobuz,
                    "EXT" => sonata_core::providers::ProviderSource::Extension,
                    _ => sonata_core::providers::ProviderSource::YouTubeMusic,
                };
                let tr = sonata_core::providers::Track {
                    id: stat.track_id.clone(),
                    title: stat.title.clone(),
                    artist: stat.artist.clone(),
                    album: stat.album.clone(),
                    duration_secs: None,
                    thumbnail_url: None,
                    source,
                    audio_badge: (!stat.source_tag.is_empty()).then(|| stat.source_tag.clone()),
                    set_video_id: None,
                    liked: false,
                    album_id: None,
                    is_explicit: false,
                };
                if crate::app::can_play_tui_track(
                    &tr,
                    app.config.personal_only_mode,
                    app.downloaded_track_ids.contains(&tr.id),
                ) {
                    app.modal = ActiveModal::None;
                    app.enqueue_session_cmd(sonata_runtime::player::SessionCommand::PlayQueue {
                        tracks: vec![tr],
                        start_index: 0,
                        push_history: false,
                    });
                } else {
                    let s = sonata_runtime::i18n::strings(app.config.language);
                    app.status_line = s.personal_only_streaming_disabled.to_string();
                }
            }
        }
        _ => {}
    }
}

pub(super) fn handle_lastfm_form_key(app: &mut App, key: KeyEvent) {
    let ActiveModal::LastFmConfig(ref mut form) = app.modal else {
        return;
    };
    match key.code {
        KeyCode::Esc => {
            app.modal = ActiveModal::Settings(settings_row_index(app, SettingsRow::LastFm))
        }
        KeyCode::Tab | KeyCode::Down => form.focused = form.focused.next(),
        KeyCode::BackTab | KeyCode::Up => form.focused = form.focused.prev(),
        KeyCode::Left | KeyCode::Right | KeyCode::Char(' ')
            if form.focused == LastFmField::Enabled =>
        {
            form.enabled = !form.enabled;
        }
        KeyCode::Enter => {
            let snapshot = form.clone();
            app.modal = ActiveModal::Settings(settings_row_index(app, SettingsRow::LastFm));
            app.save_lastfm_form(&snapshot);
        }
        KeyCode::Backspace => match form.focused {
            LastFmField::Enabled => {}
            LastFmField::Username => {
                form.username.pop();
            }
            LastFmField::ApiKey => {
                form.api_key.pop();
            }
            LastFmField::ApiSecret => {
                form.api_secret.pop();
            }
            LastFmField::SessionKey => {
                form.session_key.pop();
            }
        },
        KeyCode::Char(c) => match form.focused {
            LastFmField::Enabled => {}
            LastFmField::Username => push_plain_char(&mut form.username, key, c),
            LastFmField::ApiKey => push_plain_char(&mut form.api_key, key, c),
            LastFmField::ApiSecret => push_plain_char(&mut form.api_secret, key, c),
            LastFmField::SessionKey => push_plain_char(&mut form.session_key, key, c),
        },
        _ => {}
    }
}

pub(super) fn handle_listenbrainz_form_key(app: &mut App, key: KeyEvent) {
    let ActiveModal::ListenBrainzConfig(ref mut form) = app.modal else {
        return;
    };
    match key.code {
        KeyCode::Esc => {
            app.modal = ActiveModal::Settings(settings_row_index(app, SettingsRow::ListenBrainz))
        }
        KeyCode::Tab | KeyCode::Down => form.focused = form.focused.next(),
        KeyCode::BackTab | KeyCode::Up => form.focused = form.focused.prev(),
        KeyCode::Left | KeyCode::Right | KeyCode::Char(' ')
            if form.focused == ListenBrainzField::Enabled =>
        {
            form.enabled = !form.enabled;
        }
        KeyCode::Enter => {
            let snapshot = form.clone();
            app.modal = ActiveModal::Settings(settings_row_index(app, SettingsRow::ListenBrainz));
            app.save_listenbrainz_form(&snapshot);
        }
        KeyCode::Backspace => match form.focused {
            ListenBrainzField::Enabled => {}
            ListenBrainzField::Username => {
                form.username.pop();
            }
            ListenBrainzField::Token => {
                form.token.pop();
            }
        },
        KeyCode::Char(c) => match form.focused {
            ListenBrainzField::Enabled => {}
            ListenBrainzField::Username => push_plain_char(&mut form.username, key, c),
            ListenBrainzField::Token => push_plain_char(&mut form.token, key, c),
        },
        _ => {}
    }
}

pub(super) fn handle_connect_manager_key(app: &mut App, key: KeyEvent) {
    if handle_connect_pair_key(app, key) {
        return;
    }
    let count = app.connect_paired_devices.len();
    let ActiveModal::ConnectManager(ref mut sel) = app.modal else {
        return;
    };
    let cur = *sel;
    match key.code {
        KeyCode::Esc | KeyCode::Char('q') => {
            app.modal = ActiveModal::Settings(settings_row_index(app, SettingsRow::Connect));
        }
        KeyCode::Down | KeyCode::Char('j') if count > 0 => *sel = (cur + 1) % count,
        KeyCode::Up | KeyCode::Char('k') if count > 0 => *sel = (cur + count - 1) % count,
        KeyCode::Char('t') | KeyCode::Char(' ') => app.toggle_connect(),
        KeyCode::Char('r') => app.regenerate_connect_pin(),
        KeyCode::Char('n') => {
            let s = sonata_runtime::i18n::strings(app.config.language);
            let buf = app.config.effective_connect_device_name().to_string();
            app.modal = ActiveModal::TextInput {
                title: s.connect_device_name.to_string(),
                prompt: s.connect_name_prompt.to_string(),
                buf,
                target: TextInputTarget::ConnectDeviceName,
            };
        }
        KeyCode::Char('d') | KeyCode::Char('x') | KeyCode::Delete if count > 0 => {
            let idx = cur.min(count - 1);
            let dev_id = app.connect_paired_devices[idx].device_id.clone();
            app.unpair_connect_device(&dev_id);
            let next_len = app.connect_paired_devices.len();
            app.modal = ActiveModal::ConnectManager(if next_len == 0 {
                0
            } else {
                idx.min(next_len - 1)
            });
        }
        _ => {}
    }
}
