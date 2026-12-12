//! Per-extension network permission enforcement (`manifest.permissions.network`, `grantsNetwork`, `allowHttp`).

use crate::extensions::manifest::ExtensionManifest;
use anyhow::{bail, Result};
use serde_json::Value;
use std::collections::HashMap;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr};

/// Evaluates whether an extension is permitted to make an HTTP request to a given URL.
#[derive(Debug, Clone)]
pub struct NetworkGuard {
    allowed_patterns: Vec<String>,
    dynamic_hosts: Vec<String>,
    allow_http: bool,
    allow_local_network: bool,
}

impl NetworkGuard {
    pub fn new(
        manifest: &ExtensionManifest,
        effective_settings: &HashMap<String, Value>,
        allow_local_network: bool,
    ) -> Self {
        let mut dynamic_hosts = Vec::new();
        for field in &manifest.settings {
            if field.grants_network {
                if let Some(raw) = effective_settings.get(&field.key).and_then(Value::as_str) {
                    if let Ok(parsed) = reqwest::Url::parse(raw.trim()) {
                        if let Some(host) = parsed.host_str() {
                            dynamic_hosts.push(host.to_ascii_lowercase());
                        }
                    }
                }
            }
        }
        Self {
            allowed_patterns: manifest
                .permissions
                .network
                .iter()
                .map(|p| p.trim().to_ascii_lowercase())
                .filter(|p| !p.is_empty())
                .collect(),
            dynamic_hosts,
            allow_http: manifest.permissions.allow_http,
            allow_local_network,
        }
    }

    pub fn check_url(&self, raw_url: &str) -> Result<reqwest::Url> {
        let parsed =
            reqwest::Url::parse(raw_url.trim()).map_err(|e| anyhow::anyhow!("invalid URL: {e}"))?;

        let scheme = parsed.scheme();
        let host = parsed
            .host_str()
            .ok_or_else(|| anyhow::anyhow!("URL missing host"))?
            .to_ascii_lowercase();

        let host_in_dynamic = self.dynamic_hosts.iter().any(|h| h == &host);
        let host_allowed = host_in_dynamic
            || self
                .allowed_patterns
                .iter()
                .any(|pattern| host_matches_pattern(&host, pattern));

        if !host_allowed {
            bail!("network access denied for host '{host}' (not in manifest.permissions.network)");
        }

        let is_local = is_local_or_private_host(&host);
        if is_local && !self.allow_local_network {
            bail!(
                "local network access denied for host '{host}' (enable 'Allow Local Network Access' in extension settings)"
            );
        }

        match scheme {
            "https" => {}
            "http" => {
                let http_permitted =
                    self.allow_http || (host_in_dynamic && self.allow_local_network);
                if !http_permitted {
                    bail!(
                        "plain HTTP denied for host '{host}' (manifest does not declare allowHttp)"
                    );
                }
            }
            other => bail!("unsupported URL scheme '{other}'"),
        }

        Ok(parsed)
    }
}

fn host_matches_pattern(host: &str, pattern: &str) -> bool {
    if pattern == "*" {
        return true;
    }
    if let Some(suffix) = pattern.strip_prefix("*.") {
        return host == suffix || host.ends_with(&format!(".{suffix}"));
    }
    host == pattern
}

fn is_local_or_private_host(host: &str) -> bool {
    let bare = host.trim_start_matches('[').trim_end_matches(']');
    if bare == "localhost"
        || bare.ends_with(".local")
        || bare.ends_with(".internal")
        || bare.ends_with(".lan")
    {
        return true;
    }
    if let Ok(ip) = bare.parse::<IpAddr>() {
        return match ip {
            IpAddr::V4(v4) => is_private_v4(v4),
            IpAddr::V6(v6) => is_private_v6(v6),
        };
    }
    false
}

fn is_private_v4(ip: Ipv4Addr) -> bool {
    ip.is_private()
        || ip.is_loopback()
        || ip.is_link_local()
        || ip.is_broadcast()
        || ip.is_unspecified()
        || ip.is_multicast()
        || (ip.octets()[0] == 100 && (ip.octets()[1] & 0b1100_0000) == 64) // CGNAT 100.64.0.0/10
}

fn is_private_v6(ip: Ipv6Addr) -> bool {
    ip.is_loopback()
        || ip.is_unspecified()
        || ip.is_multicast()
        || (ip.segments()[0] & 0xfe00) == 0xfc00 // ULA fc00::/7
        || (ip.segments()[0] & 0xffc0) == 0xfe80 // link-local fe80::/10
}
