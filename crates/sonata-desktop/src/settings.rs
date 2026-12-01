//! Persistent cross-platform desktop UI preferences stored in `desktop-ui.json`.
//!
//! 1. **Appearance**: `ThemeModePref` and `adaptive_art_color`.
//! 2. **Layout & Behavior**: Queue/lyrics panel visibility, double-click behavior, and pinned collections.
//! 3. **Persistence**: Atomic read/write under the OS config directory (`desktop-ui.json`), ignoring unknown legacy keys.

use serde::{Deserialize, Serialize};
use sonata_runtime::i18n::AppLanguage;
use std::fs;
use std::path::PathBuf;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "lowercase")]
pub enum ThemeModePref {
    System,
    #[default]
    Dark,
    Light,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct PinnedCollection {
    pub id: String,
    pub title: String,
    pub subtitle: String,
    pub thumbnail_url: Option<String>,
    #[serde(default)]
    pub is_album: bool,
    #[serde(default)]
    pub is_artist: bool,
}

pub fn normalize_collection_id(id: &str) -> String {
    let trimmed = id.trim();
    trimmed.strip_prefix("VL").unwrap_or(trimmed).to_string()
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(default)]
pub struct DesktopSettings {
    #[serde(default)]
    pub language: AppLanguage,
    pub theme_mode: ThemeModePref,
    pub adaptive_art_color: bool,
    pub show_queue_panel: bool,
    pub show_lyrics_panel: bool,
    pub double_click_to_play: bool,
    #[serde(default)]
    pub pinned_collections: Vec<PinnedCollection>,
}

impl Default for DesktopSettings {
    fn default() -> Self {
        Self {
            language: AppLanguage::En,
            theme_mode: ThemeModePref::Dark,
            adaptive_art_color: true,
            show_queue_panel: true,
            show_lyrics_panel: false,
            double_click_to_play: false,
            pinned_collections: Vec::new(),
        }
    }
}

impl DesktopSettings {
    pub fn config_path() -> PathBuf {
        dirs::config_dir()
            .unwrap_or_else(|| PathBuf::from("."))
            .join("sonata")
            .join("desktop-ui.json")
    }

    pub fn load() -> Self {
        let path = Self::config_path();
        let Ok(raw) = fs::read_to_string(&path) else {
            return Self::default();
        };
        let mut loaded = serde_json::from_str::<Self>(&raw).unwrap_or_default();
        loaded.sanitize();
        loaded
    }

    pub fn sanitize(&mut self) {
        fn truncate_chars(s: &mut String, max_chars: usize) {
            if let Some((idx, _)) = s.char_indices().nth(max_chars) {
                s.truncate(idx);
            }
        }
        fn sanitize_collections(items: &mut Vec<PinnedCollection>) {
            items.truncate(200);
            for item in items.iter_mut() {
                truncate_chars(&mut item.id, 256);
                truncate_chars(&mut item.title, 256);
                truncate_chars(&mut item.subtitle, 256);
                if let Some(ref mut url) = item.thumbnail_url {
                    truncate_chars(url, 1024);
                }
            }
        }

        sanitize_collections(&mut self.pinned_collections);
    }

    pub fn save(&self) {
        let mut cleaned = self.clone();
        cleaned.sanitize();
        let Ok(json) = serde_json::to_string_pretty(&cleaned) else {
            return;
        };
        let path = Self::config_path();

        use std::sync::{Arc, Condvar, Mutex, OnceLock};
        struct SaveQueue {
            pending: Option<(PathBuf, String)>,
        }
        static WORKER: OnceLock<Arc<(Mutex<SaveQueue>, Condvar)>> = OnceLock::new();
        let shared = WORKER.get_or_init(|| {
            let state = Arc::new((Mutex::new(SaveQueue { pending: None }), Condvar::new()));
            let worker_state = Arc::clone(&state);
            let _ = std::thread::Builder::new()
                .name("sonata-settings-save".into())
                .spawn(move || {
                    let (mtx, cond) = &*worker_state;
                    loop {
                        let next = {
                            let Ok(mut guard) = mtx.lock() else {
                                break;
                            };
                            while guard.pending.is_none() {
                                guard = match cond.wait(guard) {
                                    Ok(g) => g,
                                    Err(_) => return,
                                };
                            }
                            guard.pending.take()
                        };
                        if let Some((target_path, payload)) = next {
                            let _ = sonata_core::auth::write_private_file(
                                &target_path,
                                payload.as_bytes(),
                            );
                        }
                    }
                });
            state
        });
        let (lock, cv) = &**shared;
        if let Ok(mut guard) = lock.lock() {
            guard.pending = Some((path, json));
            cv.notify_one();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn defaults_use_matte_dark_with_queue_panel() {
        let settings = DesktopSettings::default();
        assert_eq!(settings.theme_mode, ThemeModePref::Dark);
        assert!(settings.adaptive_art_color);
        assert!(settings.show_queue_panel);
        assert!(!settings.show_lyrics_panel);
    }

    #[test]
    fn deserialize_ignores_unknown_legacy_fields() {
        let legacy_json = r#"{
            "language": "tr",
            "theme_mode": "light",
            "dark_theme": "Obsidian Dark",
            "light_theme": "Matte Light",
            "opacity": 0.75,
            "blur": true,
            "card_outline": false,
            "corners": "sharp",
            "compositor_corners": true,
            "scroll_fades": false,
            "adaptive_art_color": false,
            "sidebar_width": 240.0,
            "panel_width": 360.0,
            "show_queue_panel": false,
            "show_lyrics_panel": true,
            "double_click_to_play": true,
            "sidebar_playlist_order": ["pl-1"],
            "pinned_collections": [],
            "saved_external_playlists": []
        }"#;
        let mut parsed: DesktopSettings =
            serde_json::from_str(legacy_json).expect("legacy desktop-ui.json must deserialize");
        parsed.sanitize();
        assert_eq!(parsed.language, AppLanguage::Tr);
        assert_eq!(parsed.theme_mode, ThemeModePref::Light);
        assert!(!parsed.adaptive_art_color);
        assert!(!parsed.show_queue_panel);
        assert!(parsed.show_lyrics_panel);
        assert!(parsed.double_click_to_play);
    }

    #[test]
    fn normalize_collection_id_strips_vl_prefix() {
        assert_eq!(normalize_collection_id("VLPL123"), "PL123");
        assert_eq!(normalize_collection_id("  PL456  "), "PL456");
    }
}
