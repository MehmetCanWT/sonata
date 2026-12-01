//! Keyboard and mouse event dispatcher for the Ratatui terminal interface.
//!
//! 1. **Key Routing (`handle_key`)**: Intercepts Ctrl+C, routes active modal events to domain handlers, and dispatches search/global bindings.
//! 2. **Submodules**: Organizes settings/audio modals, library modals, servers/ecosystem modals, pane navigation, and mouse handling.

mod ecosystem;
mod library_modals;
mod mouse;
mod navigation;
mod settings;
#[cfg(test)]
mod tests;

use crate::app::{ActiveModal, App, FocusPane};
use crossterm::event::{KeyCode, KeyEvent, KeyModifiers};

pub use mouse::handle_mouse;

pub(super) fn push_plain_char(buf: &mut String, key: KeyEvent, ch: char) {
    if !key
        .modifiers
        .intersects(KeyModifiers::CONTROL | KeyModifiers::ALT)
        && !ch.is_control()
    {
        buf.push(ch);
    }
}

/// Dispatches a terminal key-press event to the active modal, search bar, or main workspace.
pub fn handle_key(app: &mut App, key: KeyEvent) {
    if key.modifiers.contains(KeyModifiers::CONTROL) && key.code == KeyCode::Char('c') {
        app.should_quit = true;
        return;
    }

    match &app.modal {
        ActiveModal::ImageWarning(_) => {
            settings::handle_image_warning_key(app, key);
            return;
        }
        ActiveModal::ThemePicker(_, _) => {
            settings::handle_theme_picker_key(app, key);
            return;
        }
        ActiveModal::Settings(_) => {
            settings::handle_settings_key(app, key);
            return;
        }
        ActiveModal::SpotifyImport(_) => {
            library_modals::handle_spotify_import_key(app, key);
            return;
        }
        ActiveModal::ImportPlaylist { .. } => {
            library_modals::handle_import_playlist_key(app, key);
            return;
        }
        ActiveModal::AddToPlaylist(_) => {
            library_modals::handle_add_to_playlist_key(app, key);
            return;
        }
        ActiveModal::CreatePlaylist { .. } => {
            library_modals::handle_create_playlist_key(app, key);
            return;
        }
        ActiveModal::RenamePersonalPlaylist { .. } => {
            library_modals::handle_rename_personal_playlist_key(app, key);
            return;
        }
        ActiveModal::TextInput { .. } => {
            settings::handle_text_input_key(app, key);
            return;
        }
        ActiveModal::LocalMusicManager(_) => {
            library_modals::handle_local_music_manager_key(app, key);
            return;
        }
        ActiveModal::ServerManager(_) => {
            ecosystem::handle_server_manager_key(app, key);
            return;
        }
        ActiveModal::AddServer(_) => {
            ecosystem::handle_add_server_key(app, key);
            return;
        }
        ActiveModal::ServerBrowser(_) => {
            ecosystem::handle_server_browser_key(app, key);
            return;
        }
        ActiveModal::Help => {
            library_modals::handle_help_key(app, key);
            return;
        }
        ActiveModal::ListeningStats(_) => {
            ecosystem::handle_listening_stats_key(app, key);
            return;
        }
        ActiveModal::LastFmConfig(_) => {
            ecosystem::handle_lastfm_form_key(app, key);
            return;
        }
        ActiveModal::ListenBrainzConfig(_) => {
            ecosystem::handle_listenbrainz_form_key(app, key);
            return;
        }
        ActiveModal::ConnectManager(_) => {
            ecosystem::handle_connect_manager_key(app, key);
            return;
        }
        ActiveModal::Equalizer { .. } => {
            settings::handle_equalizer_key(app, key);
            return;
        }
        ActiveModal::AudioPipeline => {
            settings::handle_audio_pipeline_key(app, key);
            return;
        }
        ActiveModal::None => {
            if app.focus != FocusPane::SearchInput && ecosystem::handle_connect_pair_key(app, key) {
                return;
            }
        }
    }

    if app.focus == FocusPane::SearchInput {
        navigation::handle_search_key(app, key);
        return;
    }

    navigation::handle_global_key(app, key);
}
