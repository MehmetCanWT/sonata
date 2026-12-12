//! Extension registry and manifest schema types.

use anyhow::{bail, Result};
use serde::{Deserialize, Serialize};
use serde_json::Value;

/// Top-level `registry.json` document hosted by a user-added extension registry.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct RegistryDocument {
    #[serde(default = "default_registry_version")]
    pub version: u32,
    #[serde(default)]
    pub updated_at: String,
    #[serde(default)]
    pub extensions: Vec<RegistryExtensionEntry>,
}

fn default_registry_version() -> u32 {
    1
}

/// Single extension entry inside a `registry.json` catalog.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct RegistryExtensionEntry {
    pub id: String,
    #[serde(default)]
    pub name: String,
    #[serde(default)]
    pub display_name: String,
    pub version: String,
    #[serde(default)]
    pub description: String,
    pub download_url: String,
    #[serde(default)]
    pub sha256: String,
    #[serde(default)]
    pub icon_url: Option<String>,
    #[serde(default)]
    pub category: String,
    #[serde(default)]
    pub tags: Vec<String>,
    #[serde(default)]
    pub updated_at: String,
    #[serde(default)]
    pub min_app_version: Option<String>,
    /// Optional runtime discriminator (e.g. `"python"` in unified registries). Empty/missing means JS.
    #[serde(default)]
    pub runtime: Option<String>,
}

impl RegistryExtensionEntry {
    /// Returns true if this entry targets the JavaScript `.sflx` runtime supported by Sonata.
    pub fn is_js_runtime(&self) -> bool {
        match self.runtime.as_deref().map(str::trim) {
            None | Some("") | Some("js") | Some("javascript") => true,
            Some(_) => false,
        }
    }

    pub fn label(&self) -> &str {
        if !self.display_name.trim().is_empty() {
            self.display_name.trim()
        } else if !self.name.trim().is_empty() {
            self.name.trim()
        } else {
            self.id.trim()
        }
    }
}

/// Parsed `manifest.json` bundled inside an `.sflx` archive.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ExtensionManifest {
    pub name: String,
    #[serde(default)]
    pub display_name: String,
    pub version: String,
    #[serde(default)]
    pub description: String,
    #[serde(default)]
    pub author: String,
    #[serde(default)]
    pub homepage: String,
    #[serde(default)]
    pub icon: Option<String>,
    #[serde(default, rename = "type")]
    pub types: Vec<String>,
    #[serde(default)]
    pub min_app_version: Option<String>,
    #[serde(default)]
    pub required_runtime_features: Vec<String>,
    #[serde(default)]
    pub skip_lyrics: bool,
    #[serde(default)]
    pub skip_metadata_enrichment: bool,
    #[serde(default)]
    pub skip_built_in_fallback: bool,
    #[serde(default)]
    pub permissions: ManifestPermissions,
    #[serde(default)]
    pub quality_options: Vec<QualityOption>,
    #[serde(default)]
    pub capabilities: ManifestCapabilities,
    #[serde(default)]
    pub search_behavior: Option<SearchBehavior>,
    #[serde(default)]
    pub url_handler: Option<UrlHandler>,
    #[serde(default)]
    pub service_health: Vec<ServiceHealthCheck>,
    #[serde(default)]
    pub settings: Vec<SettingField>,
    #[serde(default)]
    pub signed_session: Option<SignedSessionConfig>,
}

impl ExtensionManifest {
    pub fn label(&self) -> &str {
        if !self.display_name.trim().is_empty() {
            self.display_name.trim()
        } else {
            self.name.trim()
        }
    }

    pub fn supports_metadata(&self) -> bool {
        self.types
            .iter()
            .any(|t| t == "metadata_provider" || t == "metadata")
            || self.search_behavior.as_ref().is_some_and(|s| s.enabled)
    }

    pub fn supports_download(&self) -> bool {
        self.types
            .iter()
            .any(|t| t == "download_provider" || t == "download")
    }

    pub fn supports_lyrics(&self) -> bool {
        !self.skip_lyrics
            && self
                .types
                .iter()
                .any(|t| t == "lyrics_provider" || t == "lyrics")
    }

    pub fn supports_enrichment(&self) -> bool {
        !self.skip_metadata_enrichment && (self.supports_metadata() || self.supports_download())
    }

    pub fn supports_url_handler(&self) -> bool {
        self.url_handler
            .as_ref()
            .is_some_and(|u| u.enabled && !u.patterns.is_empty())
    }

    pub fn supports_home_feed(&self) -> bool {
        self.capabilities.home_feed
    }

    pub fn default_quality_id(&self) -> Option<String> {
        let is_spatial = |q: &QualityOption| -> bool {
            if q.kind
                .as_deref()
                .is_some_and(|k| k.eq_ignore_ascii_case("spatial"))
            {
                return true;
            }
            let up = q.id.trim().to_ascii_uppercase();
            matches!(
                up.as_str(),
                "DOLBY_ATMOS" | "DOLBY-ATMOS" | "ATMOS" | "AC4" | "AC-4" | "EAC3"
            )
        };
        let non_spatial: Vec<&QualityOption> = self
            .quality_options
            .iter()
            .filter(|q| !is_spatial(q))
            .collect();
        non_spatial
            .iter()
            .find(|q| q.id.eq_ignore_ascii_case("HI_RES_LOSSLESS"))
            .or_else(|| {
                non_spatial
                    .iter()
                    .find(|q| q.id.eq_ignore_ascii_case("LOSSLESS"))
            })
            .or_else(|| {
                non_spatial.iter().find(|q| {
                    q.kind
                        .as_deref()
                        .is_some_and(|k| k.eq_ignore_ascii_case("lossless"))
                })
            })
            .or_else(|| non_spatial.first())
            .copied()
            .or_else(|| self.quality_options.first())
            .map(|q| q.id.clone())
    }

    pub fn requires_signed_session(&self) -> bool {
        self.signed_session.is_some()
            || self
                .required_runtime_features
                .iter()
                .any(|f| f.starts_with("signedSession") || f.starts_with("sessionGrant"))
    }

    /// Validates that manifest identifiers and paths are safe against traversal or injection.
    pub fn validate(&self) -> Result<()> {
        validate_extension_id(&self.name)?;
        if self.version.trim().is_empty() {
            bail!("extension manifest missing version");
        }
        if let Some(icon) = self.icon.as_deref() {
            if icon.is_empty()
                || icon.contains('/')
                || icon.contains('\\')
                || icon == "."
                || icon == ".."
                || icon.contains("..")
            {
                bail!("extension manifest has invalid icon filename: {icon}");
            }
        }
        Ok(())
    }
}

/// Validates that an extension ID is a safe lowercase slug without path separators.
pub fn validate_extension_id(id: &str) -> Result<()> {
    let trimmed = id.trim();
    if trimmed.is_empty() || trimmed.len() > 64 {
        bail!("extension id must be 1..=64 characters");
    }
    let valid = trimmed
        .bytes()
        .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.'));
    if !valid
        || trimmed.starts_with('.')
        || trimmed.contains("..")
        || trimmed.contains('/')
        || trimmed.contains('\\')
    {
        bail!("invalid extension id: {trimmed}");
    }
    Ok(())
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ManifestPermissions {
    #[serde(default)]
    pub network: Vec<String>,
    #[serde(default)]
    pub storage: bool,
    #[serde(default)]
    pub file: bool,
    #[serde(default)]
    pub allow_http: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct QualityOption {
    pub id: String,
    pub label: String,
    #[serde(default)]
    pub description: String,
    #[serde(default)]
    pub kind: Option<String>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ManifestCapabilities {
    #[serde(default)]
    pub home_feed: bool,
    #[serde(default)]
    pub browse_categories: bool,
    #[serde(default)]
    pub related_tracks: bool,
    #[serde(default)]
    pub download_fallback_tier: Option<String>,
    #[serde(default)]
    pub network_timeout_seconds: Option<u64>,
    #[serde(default)]
    pub requires_native_container_conversion: bool,
    #[serde(default)]
    pub download_output_extension: Option<String>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SearchBehavior {
    #[serde(default)]
    pub enabled: bool,
    #[serde(default)]
    pub primary: bool,
    #[serde(default)]
    pub placeholder: String,
    #[serde(default)]
    pub icon: Option<String>,
    #[serde(default)]
    pub thumbnail_ratio: Option<String>,
    #[serde(default)]
    pub filters: Vec<SearchFilter>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SearchFilter {
    pub id: String,
    pub label: String,
    #[serde(default)]
    pub icon: Option<String>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct UrlHandler {
    #[serde(default)]
    pub enabled: bool,
    #[serde(default)]
    pub patterns: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ServiceHealthCheck {
    pub id: String,
    pub label: String,
    pub url: String,
    #[serde(default = "default_health_method")]
    pub method: String,
    #[serde(default)]
    pub service_key: Option<String>,
    #[serde(default = "default_health_timeout_ms")]
    pub timeout_ms: u64,
    #[serde(default = "default_health_ttl_secs")]
    pub cache_ttl_seconds: u64,
    #[serde(default)]
    pub required: bool,
}

fn default_health_method() -> String {
    "GET".to_string()
}
fn default_health_timeout_ms() -> u64 {
    4000
}
fn default_health_ttl_secs() -> u64 {
    60
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SettingField {
    pub key: String,
    pub label: String,
    #[serde(default = "default_setting_type", rename = "type")]
    pub field_type: String,
    #[serde(default)]
    pub default: Option<Value>,
    #[serde(default)]
    pub required: bool,
    #[serde(default)]
    pub secret: bool,
    #[serde(default)]
    pub options: Vec<String>,
    #[serde(default)]
    pub grants_network: bool,
    #[serde(default)]
    pub action: Option<String>,
    #[serde(default)]
    pub description: String,
}

fn default_setting_type() -> String {
    "string".to_string()
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SignedSessionEndpoints {
    #[serde(default)]
    pub bootstrap: String,
    #[serde(default)]
    pub challenge: String,
    #[serde(default)]
    pub exchange: String,
    #[serde(default)]
    pub refresh: String,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SignedSessionConfig {
    #[serde(default)]
    pub namespace: String,
    #[serde(default)]
    pub base_url: String,
    #[serde(default)]
    pub app_version: String,
    #[serde(default)]
    pub platform: String,
    #[serde(default)]
    pub callback_url: String,
    #[serde(default)]
    pub scheme_label: String,
    #[serde(default)]
    pub header_prefix: String,
    #[serde(default)]
    pub time_window_seconds: u64,
    #[serde(default)]
    pub endpoints: SignedSessionEndpoints,
}
