//! Persistent state, per-capability toggles, priorities, and private secret storage for extensions.
//!
//! 1. **Configuration**: Persists installed manifests, enabled roles, settings, and priorities.
//! 2. **Secrets**: Reuses atomic private-file creation for credentials and session records.

use crate::extensions::manifest::ExtensionManifest;
use crate::paths::CorePaths;
use anyhow::{Context, Result};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::collections::HashMap;
use std::fs;
use std::path::Path;

/// Per-extension feature/capability enablement flags.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ExtensionRoleConfig {
    pub metadata: bool,
    pub download: bool,
    pub lyrics: bool,
    pub enrichment: bool,
    pub url_handler: bool,
}

impl ExtensionRoleConfig {
    /// Derives default enabled roles directly from the capabilities declared in `manifest`.
    pub fn defaults_for(manifest: &ExtensionManifest) -> Self {
        Self {
            metadata: manifest.supports_metadata(),
            download: manifest.supports_download(),
            lyrics: manifest.supports_lyrics(),
            enrichment: manifest.supports_enrichment(),
            url_handler: manifest.supports_url_handler(),
        }
    }

    /// Clamps requested toggles so unsupported capabilities cannot be enabled.
    pub fn clamped_to(self, manifest: &ExtensionManifest) -> Self {
        Self {
            metadata: self.metadata && manifest.supports_metadata(),
            download: self.download && manifest.supports_download(),
            lyrics: self.lyrics && manifest.supports_lyrics(),
            enrichment: self.enrichment && manifest.supports_enrichment(),
            url_handler: self.url_handler && manifest.supports_url_handler(),
        }
    }
}

/// User-added extension registry source (e.g. a `registry.json` HTTPS URL).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ExtensionRegistrySource {
    pub url: String,
    #[serde(default)]
    pub name: Option<String>,
    #[serde(default)]
    pub added_at: String,
}

/// Persisted metadata and user configuration for an installed `.sflx` extension.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct InstalledExtensionRecord {
    pub id: String,
    pub manifest: ExtensionManifest,
    #[serde(default)]
    pub registry_url: Option<String>,
    #[serde(default)]
    pub registry_entry_id: Option<String>,
    #[serde(default)]
    pub sha256: String,
    #[serde(default)]
    pub installed_at: String,
    #[serde(default = "default_true")]
    pub enabled: bool,
    #[serde(default)]
    pub roles: ExtensionRoleConfig,
    #[serde(default)]
    pub selected_quality: Option<String>,
    /// Non-secret user settings values. Secret settings are stored separately in `extensions_secrets.json`.
    #[serde(default)]
    pub settings: HashMap<String, Value>,
    /// Per-extension sandboxed KV storage (`storage.get`/`storage.set`).
    #[serde(default)]
    pub kv_storage: HashMap<String, String>,
}

fn default_true() -> bool {
    true
}

/// Root persisted state written to `CorePaths::extensions_state_path()`.
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ExtensionsState {
    #[serde(default)]
    pub registries: Vec<ExtensionRegistrySource>,
    #[serde(default)]
    pub installed: HashMap<String, InstalledExtensionRecord>,
    /// Priority order of extension IDs for stream resolution (`download_provider`).
    #[serde(default)]
    pub stream_priority: Vec<String>,
    /// Priority order of extension IDs for lyrics lookup (`lyrics_provider`).
    #[serde(default)]
    pub lyrics_priority: Vec<String>,
    /// Priority order of extension IDs for metadata/search (`metadata_provider`).
    #[serde(default)]
    pub metadata_priority: Vec<String>,
    /// Whether extensions may connect to private/RFC1918/localhost endpoints (opt-in).
    #[serde(default)]
    pub allow_local_network: bool,
}

impl ExtensionsState {
    /// Ensures priority lists contain every installed extension capable of each role and drop removed IDs.
    pub fn normalize_priorities(&mut self) {
        let sync_list = |list: &mut Vec<String>,
                         installed: &HashMap<String, InstalledExtensionRecord>,
                         pred: fn(&ExtensionManifest) -> bool| {
            list.retain(|id| installed.get(id).is_some_and(|rec| pred(&rec.manifest)));
            let mut missing: Vec<String> = installed
                .iter()
                .filter(|(id, rec)| pred(&rec.manifest) && !list.contains(id))
                .map(|(id, _)| id.clone())
                .collect();
            missing.sort();
            list.extend(missing);
        };

        sync_list(
            &mut self.stream_priority,
            &self.installed,
            ExtensionManifest::supports_download,
        );
        sync_list(
            &mut self.lyrics_priority,
            &self.installed,
            ExtensionManifest::supports_lyrics,
        );
        sync_list(
            &mut self.metadata_priority,
            &self.installed,
            ExtensionManifest::supports_metadata,
        );
    }

    pub fn load(paths: &CorePaths) -> Self {
        let path = paths.extensions_state_path();
        let Ok(raw) = fs::read_to_string(&path) else {
            return Self::default();
        };
        let mut state: Self = serde_json::from_str(&raw).unwrap_or_default();
        state.normalize_priorities();
        state
    }

    pub fn save(&self, paths: &CorePaths) -> Result<()> {
        let json = serde_json::to_string_pretty(self).context("serialize extensions state")?;
        write_atomic_private(&paths.extensions_state_path(), json.as_bytes())
    }
}

/// Private secret settings (`secret: true` fields in `manifest.settings`), stored `0o600`.
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct ExtensionsSecrets {
    #[serde(default)]
    pub secrets: HashMap<String, HashMap<String, String>>,
}

impl ExtensionsSecrets {
    pub fn load(paths: &CorePaths) -> Self {
        let path = paths.extensions_secrets_path();
        let Ok(raw) = fs::read_to_string(&path) else {
            return Self::default();
        };
        serde_json::from_str(&raw).unwrap_or_default()
    }

    pub fn save(&self, paths: &CorePaths) -> Result<()> {
        let json = serde_json::to_string_pretty(self).context("serialize extensions secrets")?;
        write_atomic_private(&paths.extensions_secrets_path(), json.as_bytes())
    }

    /// Merges default manifest settings, non-secret user values, and stored secrets for JS runtime config.
    pub fn build_effective_config(
        &self,
        record: &InstalledExtensionRecord,
    ) -> HashMap<String, Value> {
        let mut config = HashMap::new();
        for field in &record.manifest.settings {
            if let Some(default_val) = &field.default {
                config.insert(field.key.clone(), default_val.clone());
            }
        }
        for (k, v) in &record.settings {
            config.insert(k.clone(), v.clone());
        }
        if let Some(ext_secrets) = self.secrets.get(&record.id) {
            for (k, v) in ext_secrets {
                config.insert(k.clone(), Value::String(v.clone()));
            }
        }
        config
    }

    /// Returns the list of secret setting keys that currently have a non-empty value stored.
    pub fn populated_secret_keys(&self, ext_id: &str) -> Vec<String> {
        self.secrets
            .get(ext_id)
            .map(|m| {
                m.iter()
                    .filter(|(_, v)| !v.is_empty())
                    .map(|(k, _)| k.clone())
                    .collect()
            })
            .unwrap_or_default()
    }
}

/// Atomically writes bytes to `path` with `0o600` permissions on Unix.
pub(crate) fn write_atomic_private(path: &Path, bytes: &[u8]) -> Result<()> {
    crate::auth::write_private_file_atomic(path, bytes).context("write private extension state")
}
