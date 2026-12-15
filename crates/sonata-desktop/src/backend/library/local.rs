//! Local music library scanning helpers for the desktop backend.
//!
//! 1. **Directory Scanning**: `scan_local_music` offloads recursive audio folder indexing to a blocking worker.
//! 2. **Stale Request Guards**: increments `local_scan_req_id` so outdated scans do not overwrite newer results.

use crate::backend::types::InternalEvent;
use crate::backend::BackendEngine;
use sonata_core::providers::local::scan_directories;

impl BackendEngine {
    pub(in crate::backend) fn scan_local_music(&mut self) {
        if !self.published.config.local_music_enabled {
            self.published.local.mutate(|l| {
                l.local_scanning = false;
                l.local_scan = Default::default();
            });
            return;
        }
        self.local_scan_req_id = self.local_scan_req_id.wrapping_add(1);
        let req_id = self.local_scan_req_id;
        let dirs = self.published.config.effective_local_music_dirs();
        let lang = self.published.config.language;
        self.published.local.mutate(|l| l.local_scanning = true);
        let s = sonata_runtime::i18n::strings(lang);
        self.published
            .status
            .mutate(|st| st.status_line = s.scanning_local_folders.to_string());
        let int_tx = self.int_tx.clone();
        tokio::spawn(async move {
            let scan = tokio::task::spawn_blocking(move || scan_directories(&dirs))
                .await
                .unwrap_or_default();
            let _ = int_tx.send(InternalEvent::LocalMusicScanned { req_id, scan });
        });
    }
}
