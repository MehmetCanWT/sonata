//! Key handlers for library, playlist, local-music, and help modals.
//!
//! 1. **Playlist Modals**: Handles Spotify import, playlist file import, add-to-playlist, create playlist, and rename playlist.
//! 2. **Local Music & Help**: Handles local music folder management and keybinding help dismissal.

use super::push_plain_char;
use crate::app::{ActiveModal, App, TextInputTarget};
use crate::ui::modals::{settings_row_index, SettingsRow};
use crossterm::event::{KeyCode, KeyEvent};

pub(super) fn handle_spotify_import_key(app: &mut App, key: KeyEvent) {
    let ActiveModal::SpotifyImport(ref mut buf) = app.modal else {
        return;
    };
    match key.code {
        KeyCode::Esc => app.modal = ActiveModal::None,
        KeyCode::Backspace => {
            buf.pop();
        }
        KeyCode::Enter => {
            let url = buf.clone();
            app.modal = ActiveModal::None;
            app.import_spotify_playlist(&url);
        }
        KeyCode::Char(c) => push_plain_char(buf, key, c),
        _ => {}
    }
}

pub(super) fn handle_import_playlist_key(app: &mut App, key: KeyEvent) {
    let ActiveModal::ImportPlaylist { ref mut buf } = app.modal else {
        return;
    };
    match key.code {
        KeyCode::Esc => app.modal = ActiveModal::None,
        KeyCode::Backspace => {
            buf.pop();
        }
        KeyCode::Enter => {
            let path = buf.clone();
            app.modal = ActiveModal::None;
            app.import_playlist_from_path(&path);
        }
        KeyCode::Char(c) => push_plain_char(buf, key, c),
        _ => {}
    }
}

pub(super) fn handle_add_to_playlist_key(app: &mut App, key: KeyEvent) {
    let writable_pl_count = app.playlist_add_target_count_for_selected();
    let ActiveModal::AddToPlaylist(ref mut sel) = app.modal else {
        return;
    };
    match key.code {
        KeyCode::Esc | KeyCode::Char('q') => app.modal = ActiveModal::None,
        KeyCode::Down | KeyCode::Char('j') if writable_pl_count > 0 => {
            *sel = (*sel + 1) % writable_pl_count;
        }
        KeyCode::Up | KeyCode::Char('k') if writable_pl_count > 0 => {
            *sel = (*sel + writable_pl_count - 1) % writable_pl_count;
        }
        KeyCode::Enter => {
            let idx = *sel;
            app.modal = ActiveModal::None;
            app.confirm_add_to_playlist(idx);
        }
        _ => {}
    }
}

pub(super) fn handle_create_playlist_key(app: &mut App, key: KeyEvent) {
    let can_switch = !app.config.personal_only_mode && app.ytm.is_authenticated();
    let ActiveModal::CreatePlaylist {
        ref mut buf,
        ref mut personal,
    } = app.modal
    else {
        return;
    };
    match key.code {
        KeyCode::Esc => app.modal = ActiveModal::None,
        KeyCode::Tab => {
            if can_switch {
                *personal = !*personal;
            }
        }
        KeyCode::Backspace => {
            buf.pop();
        }
        KeyCode::Enter => {
            let title = buf.clone();
            let is_personal = *personal;
            app.modal = ActiveModal::None;
            if is_personal {
                app.create_personal_playlist(&title);
            } else {
                app.create_ytm_playlist(&title);
            }
        }
        KeyCode::Char(c) => push_plain_char(buf, key, c),
        _ => {}
    }
}

pub(super) fn handle_rename_personal_playlist_key(app: &mut App, key: KeyEvent) {
    let ActiveModal::RenamePersonalPlaylist {
        ref playlist_id,
        ref mut buf,
    } = app.modal
    else {
        return;
    };
    match key.code {
        KeyCode::Esc => app.modal = ActiveModal::None,
        KeyCode::Backspace => {
            buf.pop();
        }
        KeyCode::Enter => {
            let pid = playlist_id.clone();
            let name = buf.clone();
            app.modal = ActiveModal::None;
            app.rename_personal_playlist(&pid, &name);
        }
        KeyCode::Char(c) => push_plain_char(buf, key, c),
        _ => {}
    }
}

pub(super) fn handle_local_music_manager_key(app: &mut App, key: KeyEvent) {
    let count = app.config.effective_local_music_dirs().len();
    let ActiveModal::LocalMusicManager(ref mut sel) = app.modal else {
        return;
    };
    let cur = *sel;
    match key.code {
        KeyCode::Esc | KeyCode::Char('q') => {
            app.modal = ActiveModal::Settings(settings_row_index(app, SettingsRow::LocalMusic));
        }
        KeyCode::Down | KeyCode::Char('j') if count > 0 => *sel = (cur + 1) % count,
        KeyCode::Up | KeyCode::Char('k') if count > 0 => *sel = (cur + count - 1) % count,
        KeyCode::Enter | KeyCode::Char(' ') => app.toggle_local_music_enabled(),
        KeyCode::Char('s') => app.scan_local_music(),
        KeyCode::Char('a') => {
            let s = sonata_runtime::i18n::strings(app.config.language);
            app.modal = ActiveModal::TextInput {
                title: s.folders.to_string(),
                prompt: s.local_folder_prompt.to_string(),
                buf: String::new(),
                target: TextInputTarget::LocalMusicDir,
            };
        }
        KeyCode::Char('d') | KeyCode::Char('x') | KeyCode::Delete if count > 0 => {
            let idx = cur.min(count - 1);
            app.remove_local_music_dir(idx);
            let next_len = app.config.effective_local_music_dirs().len();
            app.modal = ActiveModal::LocalMusicManager(if next_len == 0 {
                0
            } else {
                idx.min(next_len - 1)
            });
        }
        _ => {}
    }
}

pub(super) fn handle_help_key(app: &mut App, key: KeyEvent) {
    if matches!(
        key.code,
        KeyCode::Esc
            | KeyCode::Char('q')
            | KeyCode::Char('?')
            | KeyCode::Char('k')
            | KeyCode::Char('K')
            | KeyCode::Enter
    ) {
        app.modal = ActiveModal::None;
    }
}
