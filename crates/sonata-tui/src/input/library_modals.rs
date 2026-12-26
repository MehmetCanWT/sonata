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

pub(super) fn handle_personal_mixes_key(app: &mut App, key: KeyEvent) {
    let mixes_len = app.personal_mixes.len();
    let ActiveModal::PersonalMixes {
        mut selected,
        mut open_mix_idx,
        mut track_cursor,
    } = app.modal.clone()
    else {
        return;
    };

    if let Some(mix_idx) = open_mix_idx {
        let Some(mix) = app.personal_mixes.get(mix_idx).cloned() else {
            app.modal = ActiveModal::PersonalMixes {
                selected: 0,
                open_mix_idx: None,
                track_cursor: 0,
            };
            return;
        };
        let track_len = mix.tracks.len();
        match key.code {
            KeyCode::Esc | KeyCode::Char('q') => {
                open_mix_idx = None;
                track_cursor = 0;
            }
            KeyCode::Down | KeyCode::Char('j') if track_len > 0 => {
                track_cursor = (track_cursor + 1) % track_len;
            }
            KeyCode::Up | KeyCode::Char('k') if track_len > 0 => {
                track_cursor = (track_cursor + track_len - 1) % track_len;
            }
            KeyCode::Char('r') => {
                app.rotate_desktop_mix(&mix.id);
                return;
            }
            KeyCode::Enter if track_len > 0 => {
                let tracks: Vec<sonata_core::providers::Track> =
                    mix.tracks.iter().map(|i| i.track.clone()).collect();
                let start_index = track_cursor.min(tracks.len() - 1);
                if let Some(picked) = tracks.get(start_index) {
                    app.record_mix_track_exposure(picked, &mix.id, "play");
                }
                app.modal = ActiveModal::None;
                app.enqueue_session_cmd(sonata_runtime::player::SessionCommand::PlayQueue {
                    tracks,
                    start_index,
                    push_history: true,
                });
                return;
            }
            _ => {}
        }
    } else {
        match key.code {
            KeyCode::Esc | KeyCode::Char('q') => {
                app.modal = ActiveModal::None;
                return;
            }
            KeyCode::Down | KeyCode::Char('j') if mixes_len > 0 => {
                selected = (selected + 1) % mixes_len;
            }
            KeyCode::Up | KeyCode::Char('k') if mixes_len > 0 => {
                selected = (selected + mixes_len - 1) % mixes_len;
            }
            KeyCode::Char('s') => {
                app.refresh_desktop_mixes(true);
                return;
            }
            KeyCode::Char('r') if mixes_len > 0 => {
                if let Some(mix) = app.personal_mixes.get(selected) {
                    let id = mix.id.clone();
                    app.rotate_desktop_mix(&id);
                }
                return;
            }
            KeyCode::Enter if mixes_len > 0 => {
                open_mix_idx = Some(selected.min(mixes_len - 1));
                track_cursor = 0;
            }
            _ => {}
        }
    }

    app.modal = ActiveModal::PersonalMixes {
        selected,
        open_mix_idx,
        track_cursor,
    };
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
