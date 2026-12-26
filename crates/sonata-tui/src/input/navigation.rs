//! Main workspace, search input, and cursor navigation key handlers.
//!
//! 1. **Search Input (`handle_search_key`)**: Edits and submits the search bar query and switches pane focus.
//! 2. **Global Shortcuts (`handle_global_key`)**: Handles playback transport, lyrics sync, downloads, playlist actions, and modal triggers.
//! 3. **List Navigation (`move_cursor`, `jump_cursor`)**: Moves selection safely inside sidebar or track list bounds.

use super::push_plain_char;
use crate::app::{ActiveModal, App, FocusPane, SidebarEntry, StatsModalState, TuiLibrarySource};
use crossterm::event::{KeyCode, KeyEvent};

pub(super) fn handle_search_key(app: &mut App, key: KeyEvent) {
    match key.code {
        KeyCode::Esc => app.focus = FocusPane::Tracks,
        KeyCode::Tab => app.focus = FocusPane::Sidebar,
        KeyCode::Backspace => {
            app.search_query.pop();
        }
        KeyCode::Enter => {
            app.trigger_search();
            app.focus = FocusPane::Tracks;
        }
        KeyCode::Char(c) => push_plain_char(&mut app.search_query, key, c),
        _ => {}
    }
}

pub(super) fn handle_global_key(app: &mut App, key: KeyEvent) {
    match key.code {
        KeyCode::Char('q') => app.should_quit = true,
        KeyCode::Char('k') | KeyCode::Char('K') | KeyCode::Char('?') => {
            app.modal = ActiveModal::Help;
        }
        KeyCode::Char('/') => app.focus = FocusPane::SearchInput,
        KeyCode::Tab => {
            app.focus = match app.focus {
                FocusPane::Sidebar => FocusPane::Tracks,
                FocusPane::Tracks | FocusPane::SearchInput => FocusPane::Sidebar,
            };
        }
        KeyCode::Left | KeyCode::Char('h') => app.focus = FocusPane::Tracks,
        KeyCode::Right | KeyCode::Char('l') => app.focus = FocusPane::Sidebar,
        KeyCode::Char('H') => app.adjust_focused_pane_width(-2),
        KeyCode::Char('L') => app.adjust_focused_pane_width(2),
        KeyCode::Down | KeyCode::Char('j') => move_cursor(app, 1),
        KeyCode::Up => move_cursor(app, -1),
        KeyCode::Char('g') => jump_cursor(app, true),
        KeyCode::Char('G') => jump_cursor(app, false),
        KeyCode::Enter => match app.focus {
            FocusPane::Sidebar => app.activate_sidebar_selection(),
            FocusPane::Tracks => app.play_selected_track(),
            FocusPane::SearchInput => {}
        },
        KeyCode::Char(' ') => app.toggle_pause(),
        KeyCode::Char('n') => app.play_next_track(),
        KeyCode::Char('p') => app.play_prev_track(),
        KeyCode::Char('>') | KeyCode::Char('.') => app.seek(5.0),
        KeyCode::Char('<') | KeyCode::Char(',') => app.seek(-5.0),
        KeyCode::Char(']') => app.step_playback_speed(true),
        KeyCode::Char('[') => app.step_playback_speed(false),
        KeyCode::Char('{') => {
            app.step_lyrics_offset(-sonata_core::cache::LYRIC_OFFSET_STEP_MS);
        }
        KeyCode::Char('}') => {
            app.step_lyrics_offset(sonata_core::cache::LYRIC_OFFSET_STEP_MS);
        }
        KeyCode::Char('\\') => app.reset_lyrics_offset(),
        KeyCode::Char('T') => app.toggle_lyrics_translate(),
        KeyCode::Char('O') => app.toggle_lyrics_romanize(),
        KeyCode::Char('P') => app.modal = ActiveModal::LyricsProviders(0),
        KeyCode::Char('+') | KeyCode::Char('=') => app.adjust_volume(5),
        KeyCode::Char('-') | KeyCode::Char('_') => app.adjust_volume(-5),
        KeyCode::Char('s') => app.toggle_shuffle(),
        KeyCode::Char('r') => app.cycle_repeat(),
        KeyCode::Char('E') => app.toggle_autoplay(),
        KeyCode::Char('t') => {
            let cur_idx = app
                .themes
                .iter()
                .position(|t| t.name == app.theme.name)
                .unwrap_or(0);
            app.modal = ActiveModal::ThemePicker(cur_idx, app.theme.name.clone());
        }
        KeyCode::Char('i') => app.modal = ActiveModal::SpotifyImport(String::new()),
        KeyCode::Char('u') => app.modal = ActiveModal::ImportPlaylist { buf: String::new() },
        KeyCode::Char('M') => app.export_active_playlist("m3u8"),
        KeyCode::Char('J') => app.export_active_playlist("json"),
        KeyCode::Char('U') => app.deduplicate_active_personal_playlist(),
        KeyCode::Char('d') => app.toggle_download_selected_track(),
        KeyCode::Char('D') => app.toggle_download_visible_collection(),
        KeyCode::Char('y') => app.toggle_like_selected(),
        KeyCode::Char('a') => app.open_add_to_playlist_modal(),
        KeyCode::Char('v') => app.cycle_library_source(true),
        KeyCode::Char('e') => {
            if let Some(SidebarEntry::PersonalPlaylist(ppl)) =
                app.sidebar_items.get(app.sidebar_idx).cloned()
            {
                app.modal = ActiveModal::RenamePersonalPlaylist {
                    playlist_id: ppl.id,
                    buf: ppl.name,
                };
            }
        }
        KeyCode::Char('x') | KeyCode::Delete => {
            if app.focus == FocusPane::Sidebar {
                match app.sidebar_items.get(app.sidebar_idx).cloned() {
                    Some(SidebarEntry::PersonalPlaylist(ppl)) => {
                        app.delete_personal_playlist(&ppl.id);
                        return;
                    }
                    Some(SidebarEntry::Playlist(pl)) if pl.is_owned => {
                        app.delete_remote_playlist(&pl.id);
                        return;
                    }
                    _ => {}
                }
            }
            app.remove_selected_from_playlist();
        }
        KeyCode::Char('c') => {
            let personal = app.config.personal_only_mode
                || !app.catalog.is_active_signed_in()
                || app.active_source != TuiLibrarySource::YouTube;
            app.modal = ActiveModal::CreatePlaylist {
                buf: String::new(),
                personal,
            };
        }
        KeyCode::Char('S') => app.modal = ActiveModal::Settings(0),
        KeyCode::Char('A') => app.open_equalizer_modal(),
        KeyCode::Char('I') => {
            app.audio_pipeline_opened_from_settings = false;
            app.modal = ActiveModal::AudioPipeline;
        }
        KeyCode::Char('W') => {
            app.refresh_listening_stats(app.stats_window);
            app.modal = ActiveModal::ListeningStats(StatsModalState {
                tab: 0,
                selected: 0,
            });
        }
        KeyCode::Char('X') => {
            if app.personal_mixes.is_empty() {
                app.refresh_desktop_mixes(false);
            }
            app.modal = ActiveModal::PersonalMixes {
                selected: 0,
                open_mix_idx: None,
                track_cursor: 0,
            };
        }
        KeyCode::Char('m') => app.toggle_mini_mode(),
        KeyCode::Char('R') => app.refresh_account(),
        _ => {}
    }
}

pub(super) fn move_cursor(app: &mut App, delta: isize) {
    match app.focus {
        FocusPane::Sidebar => {
            if app.sidebar_items.is_empty() {
                return;
            }
            let len = app.sidebar_items.len() as isize;
            app.sidebar_idx = ((app.sidebar_idx as isize + delta).clamp(0, len - 1)) as usize;
        }
        FocusPane::Tracks => {
            if app.visible_tracks.is_empty() {
                return;
            }
            let len = app.visible_tracks.len() as isize;
            let cur = app.track_table_state.selected().unwrap_or(0) as isize;
            let next = (cur + delta).clamp(0, len - 1) as usize;
            app.track_table_state.select(Some(next));
        }
        FocusPane::SearchInput => {}
    }
}

fn jump_cursor(app: &mut App, top: bool) {
    match app.focus {
        FocusPane::Sidebar if !app.sidebar_items.is_empty() => {
            app.sidebar_idx = if top { 0 } else { app.sidebar_items.len() - 1 };
        }
        FocusPane::Tracks if !app.visible_tracks.is_empty() => {
            let idx = if top { 0 } else { app.visible_tracks.len() - 1 };
            app.track_table_state.select(Some(idx));
        }
        _ => {}
    }
}
