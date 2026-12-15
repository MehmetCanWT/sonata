//! Typed UniFFI record and enum DTOs for extensions management, configuration,
//! catalog browsing, signed-session verification, maintenance, actions, and logs.

use serde::{Deserialize, Serialize};
use serde_json::Value;
use sonata_core::extensions::manifest::{
    QualityOption, RegistryDocument, RegistryExtensionEntry, SettingField,
};
use sonata_core::extensions::signed_session::PendingSessionVerification;
use sonata_core::extensions::store::{ExtensionRegistrySource, ExtensionRoleConfig};
use sonata_core::extensions::{
    ExtensionLogEntry, ExtensionMaintenanceReport, ExtensionRoleKind, ExtensionsSnapshot,
    InstalledExtensionView,
};
use std::collections::HashMap;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize, uniffi::Enum)]
pub enum AndroidExtensionRoleKind {
    Metadata,
    Stream,
    Lyrics,
}

impl From<ExtensionRoleKind> for AndroidExtensionRoleKind {
    fn from(kind: ExtensionRoleKind) -> Self {
        match kind {
            ExtensionRoleKind::Metadata => Self::Metadata,
            ExtensionRoleKind::Stream => Self::Stream,
            ExtensionRoleKind::Lyrics => Self::Lyrics,
        }
    }
}

impl From<AndroidExtensionRoleKind> for ExtensionRoleKind {
    fn from(kind: AndroidExtensionRoleKind) -> Self {
        match kind {
            AndroidExtensionRoleKind::Metadata => Self::Metadata,
            AndroidExtensionRoleKind::Stream => Self::Stream,
            AndroidExtensionRoleKind::Lyrics => Self::Lyrics,
        }
    }
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidExtensionRoles {
    pub metadata: bool,
    pub download: bool,
    pub lyrics: bool,
    pub enrichment: bool,
    pub url_handler: bool,
}

impl From<ExtensionRoleConfig> for AndroidExtensionRoles {
    fn from(r: ExtensionRoleConfig) -> Self {
        Self {
            metadata: r.metadata,
            download: r.download,
            lyrics: r.lyrics,
            enrichment: r.enrichment,
            url_handler: r.url_handler,
        }
    }
}

impl From<AndroidExtensionRoles> for ExtensionRoleConfig {
    fn from(r: AndroidExtensionRoles) -> Self {
        Self {
            metadata: r.metadata,
            download: r.download,
            lyrics: r.lyrics,
            enrichment: r.enrichment,
            url_handler: r.url_handler,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidExtensionRegistry {
    pub url: String,
    pub name: Option<String>,
    pub added_at: String,
}

impl From<ExtensionRegistrySource> for AndroidExtensionRegistry {
    fn from(r: ExtensionRegistrySource) -> Self {
        Self {
            url: r.url,
            name: r.name,
            added_at: r.added_at,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidExtensionCatalogEntry {
    pub id: String,
    pub name: String,
    pub display_name: String,
    pub version: String,
    pub description: String,
    pub download_url: String,
    pub sha256: String,
    pub icon_url: Option<String>,
    pub category: String,
    pub tags: Vec<String>,
    pub updated_at: String,
    pub min_app_version: Option<String>,
    pub runtime: Option<String>,
}

impl From<RegistryExtensionEntry> for AndroidExtensionCatalogEntry {
    fn from(e: RegistryExtensionEntry) -> Self {
        let display_name = e.label().to_string();
        Self {
            id: e.id,
            name: e.name,
            display_name,
            version: e.version,
            description: e.description,
            download_url: e.download_url,
            sha256: e.sha256,
            icon_url: e.icon_url,
            category: e.category,
            tags: e.tags,
            updated_at: e.updated_at,
            min_app_version: e.min_app_version,
            runtime: e.runtime,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidExtensionCatalog {
    pub version: u32,
    pub updated_at: String,
    pub extensions: Vec<AndroidExtensionCatalogEntry>,
}

impl From<RegistryDocument> for AndroidExtensionCatalog {
    fn from(doc: RegistryDocument) -> Self {
        Self {
            version: doc.version,
            updated_at: doc.updated_at,
            extensions: doc.extensions.into_iter().map(Into::into).collect(),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidExtensionQualityOption {
    pub id: String,
    pub label: String,
    pub description: String,
    pub kind: Option<String>,
}

impl From<QualityOption> for AndroidExtensionQualityOption {
    fn from(q: QualityOption) -> Self {
        Self {
            id: q.id,
            label: q.label,
            description: q.description,
            kind: q.kind,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Enum)]
pub enum AndroidExtensionSettingValue {
    String { value: String },
    Bool { value: bool },
    Int { value: i64 },
    Float { value: f64 },
    Null,
}

impl From<Value> for AndroidExtensionSettingValue {
    fn from(val: Value) -> Self {
        match val {
            Value::Null => Self::Null,
            Value::Bool(value) => Self::Bool { value },
            Value::Number(num) => {
                if let Some(value) = num.as_i64() {
                    Self::Int { value }
                } else if let Some(value) = num.as_f64() {
                    Self::Float { value }
                } else {
                    Self::String {
                        value: num.to_string(),
                    }
                }
            }
            Value::String(value) => Self::String { value },
            other => Self::String {
                value: other.to_string(),
            },
        }
    }
}

impl From<AndroidExtensionSettingValue> for Value {
    fn from(val: AndroidExtensionSettingValue) -> Self {
        match val {
            AndroidExtensionSettingValue::String { value } => Value::String(value),
            AndroidExtensionSettingValue::Bool { value } => Value::Bool(value),
            AndroidExtensionSettingValue::Int { value } => Value::Number(value.into()),
            AndroidExtensionSettingValue::Float { value } => serde_json::Number::from_f64(value)
                .map(Value::Number)
                .unwrap_or(Value::Null),
            AndroidExtensionSettingValue::Null => Value::Null,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidExtensionSettingEntry {
    pub key: String,
    pub value: AndroidExtensionSettingValue,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidExtensionSettingField {
    pub key: String,
    pub label: String,
    pub field_type: String,
    pub default_value: Option<AndroidExtensionSettingValue>,
    pub required: bool,
    pub secret: bool,
    pub options: Vec<String>,
    pub grants_network: bool,
    pub action: Option<String>,
    pub description: String,
}

impl From<SettingField> for AndroidExtensionSettingField {
    fn from(f: SettingField) -> Self {
        Self {
            key: f.key,
            label: f.label,
            field_type: f.field_type,
            default_value: f.default.map(Into::into),
            required: f.required,
            secret: f.secret,
            options: f.options,
            grants_network: f.grants_network,
            action: f.action,
            description: f.description,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidInstalledExtension {
    pub id: String,
    pub display_name: String,
    pub version: String,
    pub description: String,
    pub author: String,
    pub homepage: String,
    pub registry_url: Option<String>,
    pub registry_entry_id: Option<String>,
    pub sha256: String,
    pub installed_at: String,
    pub enabled: bool,
    pub types: Vec<String>,
    pub supports_metadata: bool,
    pub supports_download: bool,
    pub supports_lyrics: bool,
    pub supports_enrichment: bool,
    pub supports_url_handler: bool,
    pub search_enabled: bool,
    pub url_handler_enabled: bool,
    pub roles: AndroidExtensionRoles,
    pub selected_quality: Option<String>,
    pub quality_options: Vec<AndroidExtensionQualityOption>,
    pub settings_fields: Vec<AndroidExtensionSettingField>,
    pub settings: Vec<AndroidExtensionSettingEntry>,
    pub populated_secret_keys: Vec<String>,
    pub requires_signed_session: bool,
    pub session_present: bool,
    pub session_authenticated: bool,
    pub session_expires_at: Option<String>,
    pub pending_auth_url: Option<String>,
    pub actions: Vec<String>,
}

impl From<InstalledExtensionView> for AndroidInstalledExtension {
    fn from(ext: InstalledExtensionView) -> Self {
        let display_name = ext.manifest.label().to_string();
        let supports_metadata = ext.manifest.supports_metadata();
        let supports_download = ext.manifest.supports_download();
        let supports_lyrics = ext.manifest.supports_lyrics();
        let supports_enrichment = ext.manifest.supports_enrichment();
        let supports_url_handler = ext.manifest.supports_url_handler();
        let search_enabled = ext
            .manifest
            .search_behavior
            .as_ref()
            .is_some_and(|s| s.enabled);
        let url_handler_enabled = ext.manifest.url_handler.as_ref().is_some_and(|u| u.enabled);
        let actions = ext
            .manifest
            .settings
            .iter()
            .filter_map(|f| f.action.clone().filter(|a| !a.trim().is_empty()))
            .collect();

        let mut settings: Vec<AndroidExtensionSettingEntry> = ext
            .settings
            .into_iter()
            .map(|(key, value)| AndroidExtensionSettingEntry {
                key,
                value: value.into(),
            })
            .collect();
        settings.sort_by(|a, b| a.key.cmp(&b.key));

        let mut populated_secret_keys = ext.populated_secret_keys;
        populated_secret_keys.sort();

        Self {
            id: ext.id,
            display_name,
            version: ext.manifest.version,
            description: ext.manifest.description,
            author: ext.manifest.author,
            homepage: ext.manifest.homepage,
            registry_url: ext.registry_url,
            registry_entry_id: ext.registry_entry_id,
            sha256: ext.sha256,
            installed_at: ext.installed_at,
            enabled: ext.enabled,
            types: ext.manifest.types,
            supports_metadata,
            supports_download,
            supports_lyrics,
            supports_enrichment,
            supports_url_handler,
            search_enabled,
            url_handler_enabled,
            roles: ext.roles.into(),
            selected_quality: ext.selected_quality,
            quality_options: ext
                .manifest
                .quality_options
                .into_iter()
                .map(Into::into)
                .collect(),
            settings_fields: ext.manifest.settings.into_iter().map(Into::into).collect(),
            settings,
            populated_secret_keys,
            requires_signed_session: ext.requires_signed_session,
            session_present: ext.session_present,
            session_authenticated: ext.session_authenticated,
            session_expires_at: ext.session_expires_at,
            pending_auth_url: ext.pending_auth_url,
            actions,
        }
    }
}

#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidExtensionsSnapshot {
    pub registries: Vec<AndroidExtensionRegistry>,
    pub installed: Vec<AndroidInstalledExtension>,
    pub stream_priority: Vec<String>,
    pub lyrics_priority: Vec<String>,
    pub metadata_priority: Vec<String>,
    pub allow_local_network: bool,
}

impl From<ExtensionsSnapshot> for AndroidExtensionsSnapshot {
    fn from(s: ExtensionsSnapshot) -> Self {
        Self {
            registries: s.registries.into_iter().map(Into::into).collect(),
            installed: s.installed.into_iter().map(Into::into).collect(),
            stream_priority: s.stream_priority,
            lyrics_priority: s.lyrics_priority,
            metadata_priority: s.metadata_priority,
            allow_local_network: s.allow_local_network,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidPendingExtensionVerification {
    pub extension_id: String,
    pub auth_url: String,
    pub callback_url: String,
    pub state: String,
    pub created_at_secs: u64,
    pub scope: String,
    pub revision: u64,
}

impl From<PendingSessionVerification> for AndroidPendingExtensionVerification {
    fn from(p: PendingSessionVerification) -> Self {
        Self {
            extension_id: p.extension_id,
            auth_url: p.auth_url,
            callback_url: p.callback_url,
            state: p.state,
            created_at_secs: p.created_at_secs,
            scope: p.scope,
            revision: p.revision,
        }
    }
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidExtensionMaintenanceReport {
    pub has_signed_session_extension: bool,
    pub pending_verification: Option<AndroidPendingExtensionVerification>,
    pub refreshed_ids: Vec<String>,
    pub failed_ids: Vec<String>,
}

impl From<ExtensionMaintenanceReport> for AndroidExtensionMaintenanceReport {
    fn from(r: ExtensionMaintenanceReport) -> Self {
        Self {
            has_signed_session_extension: r.has_signed_session_extension,
            pending_verification: r.pending_verification.map(Into::into),
            refreshed_ids: r.refreshed_ids,
            failed_ids: r.failed_ids,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidExtensionActionResult {
    pub ok: bool,
    pub message: Option<String>,
    pub summary: String,
    pub detail_json: Option<String>,
}

impl From<Value> for AndroidExtensionActionResult {
    fn from(val: Value) -> Self {
        match val {
            Value::Null => Self {
                ok: false,
                message: None,
                summary: "null".to_string(),
                detail_json: None,
            },
            Value::Bool(ok) => Self {
                ok,
                message: None,
                summary: if ok { "OK" } else { "Failed" }.to_string(),
                detail_json: None,
            },
            Value::String(s) => {
                let ok = !s.trim().is_empty();
                Self {
                    ok,
                    message: Some(s.clone()),
                    summary: s,
                    detail_json: None,
                }
            }
            Value::Number(n) => {
                let s = n.to_string();
                Self {
                    ok: true,
                    message: None,
                    summary: s,
                    detail_json: None,
                }
            }
            Value::Object(ref map) => {
                let ok = map
                    .get("ok")
                    .or_else(|| map.get("success"))
                    .and_then(Value::as_bool)
                    .unwrap_or(true);
                let message = map
                    .get("message")
                    .or_else(|| map.get("error"))
                    .or_else(|| map.get("status"))
                    .and_then(Value::as_str)
                    .map(str::to_string);
                let detail_json = serde_json::to_string(&val).ok();
                let summary = message
                    .clone()
                    .or_else(|| detail_json.clone())
                    .unwrap_or_else(|| if ok { "OK" } else { "Failed" }.to_string());
                Self {
                    ok,
                    message,
                    summary,
                    detail_json,
                }
            }
            Value::Array(_) => {
                let detail_json = serde_json::to_string(&val).ok();
                let summary = detail_json.clone().unwrap_or_else(|| "[]".to_string());
                Self {
                    ok: true,
                    message: None,
                    summary,
                    detail_json,
                }
            }
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct AndroidExtensionLogEntry {
    pub timestamp_ms: u64,
    pub level: String,
    pub ext_id: String,
    pub message: String,
}

impl From<ExtensionLogEntry> for AndroidExtensionLogEntry {
    fn from(e: ExtensionLogEntry) -> Self {
        Self {
            timestamp_ms: e.timestamp_ms,
            level: e.level,
            ext_id: e.ext_id,
            message: e.message,
        }
    }
}

pub(crate) fn settings_entries_to_map(
    entries: Vec<AndroidExtensionSettingEntry>,
) -> HashMap<String, Value> {
    entries
        .into_iter()
        .map(|entry| (entry.key, entry.value.into()))
        .collect()
}
