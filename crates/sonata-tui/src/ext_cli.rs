//! CLI subcommands (`sonata ext ...`) for managing user-installed extensions from the terminal.

use anyhow::{bail, Result};
use sonata_core::providers::build_http_client;
use sonata_runtime::config::AppConfig;
use sonata_runtime::extensions::create_runtime_extension_manager;
use std::collections::HashMap;
use std::path::Path;

pub(crate) async fn run_ext_cli(args: &[String]) -> Result<()> {
    let paths = AppConfig::default_core_paths();
    let mgr = create_runtime_extension_manager(paths, build_http_client());

    match args.first().map(String::as_str) {
        None | Some("-h") | Some("--help") | Some("help") => {
            print_ext_help();
            Ok(())
        }
        Some("list") => {
            let snap = mgr.snapshot();
            println!("Registries ({}):", snap.registries.len());
            for r in &snap.registries {
                println!("  - {}", r.url);
            }
            println!("\nInstalled Extensions ({}):", snap.installed.len());
            for e in &snap.installed {
                println!(
                    "  - {} v{} [{}] roles(metadata={}, stream={}, lyrics={}, enrichment={}, url={}) quality={}",
                    e.id,
                    e.manifest.version,
                    if e.enabled { "enabled" } else { "disabled" },
                    e.roles.metadata,
                    e.roles.download,
                    e.roles.lyrics,
                    e.roles.enrichment,
                    e.roles.url_handler,
                    e.selected_quality.as_deref().unwrap_or("-"),
                );
            }
            println!("\nAllow Local Network: {}", snap.allow_local_network);
            Ok(())
        }
        Some("add-registry") => {
            let url = args
                .get(1)
                .ok_or_else(|| anyhow::anyhow!("usage: sonata ext add-registry <https-url>"))?;
            let doc = mgr.add_registry(url, None).await?;
            println!(
                "Added registry ({} extensions available):",
                doc.extensions.len()
            );
            for entry in &doc.extensions {
                println!("  - {} ({}) v{}", entry.id, entry.label(), entry.version);
            }
            Ok(())
        }
        Some("remove-registry") => {
            let url = args
                .get(1)
                .ok_or_else(|| anyhow::anyhow!("usage: sonata ext remove-registry <url>"))?;
            mgr.remove_registry(url)?;
            println!("Removed registry: {url}");
            Ok(())
        }
        Some("browse") => {
            let url = args
                .get(1)
                .ok_or_else(|| anyhow::anyhow!("usage: sonata ext browse <https-url>"))?;
            let doc = mgr.fetch_registry(url).await?;
            for entry in &doc.extensions {
                println!(
                    "{:<22} v{:<10} {} — {}",
                    entry.id,
                    entry.version,
                    entry.label(),
                    entry.description
                );
            }
            Ok(())
        }
        Some("install") => {
            let (reg_url, ext_id) = match (args.get(1), args.get(2)) {
                (Some(r), Some(id)) => (r, id),
                _ => bail!("usage: sonata ext install <registry-url> <ext-id>"),
            };
            let installed = mgr.install_from_registry(reg_url, ext_id).await?;
            println!(
                "Installed {} v{}",
                installed.manifest.label(),
                installed.manifest.version
            );
            Ok(())
        }
        Some("install-file") => {
            let path = args
                .get(1)
                .ok_or_else(|| anyhow::anyhow!("usage: sonata ext install-file <path>"))?;
            let bytes = tokio::fs::read(Path::new(path)).await?;
            let installed = mgr.install_from_sflx_bytes(&bytes)?;
            println!(
                "Installed {} v{}",
                installed.manifest.label(),
                installed.manifest.version
            );
            Ok(())
        }
        Some("uninstall") => {
            let ext_id = args
                .get(1)
                .ok_or_else(|| anyhow::anyhow!("usage: sonata ext uninstall <ext-id>"))?;
            mgr.uninstall(ext_id)?;
            println!("Uninstalled {ext_id}");
            Ok(())
        }
        Some("role") => {
            let (ext_id, role_name, val_str) = match (args.get(1), args.get(2), args.get(3)) {
                (Some(a), Some(b), Some(c)) => (a, b, c),
                _ => bail!("usage: sonata ext role <ext-id> <metadata|stream|lyrics|enrichment|url> <on|off>"),
            };
            let enable = matches!(val_str.as_str(), "on" | "true" | "1");
            let snap = mgr.snapshot();
            let current = snap
                .installed
                .into_iter()
                .find(|e| e.id == *ext_id)
                .ok_or_else(|| anyhow::anyhow!("extension '{ext_id}' is not installed"))?;
            let mut roles = current.roles;
            match role_name.as_str() {
                "metadata" => roles.metadata = enable,
                "stream" => roles.download = enable,
                "lyrics" => roles.lyrics = enable,
                "enrichment" => roles.enrichment = enable,
                "url" => roles.url_handler = enable,
                other => {
                    bail!("unknown role '{other}' (expected metadata|stream|lyrics|enrichment|url)")
                }
            }
            let updated = mgr.update_config(
                ext_id,
                current.enabled,
                roles,
                current.selected_quality,
                HashMap::new(),
            )?;
            println!("Updated {} roles: {:?}", updated.id, updated.roles);
            Ok(())
        }
        Some("quality") => {
            let (ext_id, quality_id) = match (args.get(1), args.get(2)) {
                (Some(a), Some(b)) => (a, b),
                _ => bail!("usage: sonata ext quality <ext-id> <quality-id>"),
            };
            let snap = mgr.snapshot();
            let current = snap
                .installed
                .into_iter()
                .find(|e| e.id == *ext_id)
                .ok_or_else(|| anyhow::anyhow!("extension '{ext_id}' is not installed"))?;
            let updated = mgr.update_config(
                ext_id,
                current.enabled,
                current.roles,
                Some(quality_id.clone()),
                HashMap::new(),
            )?;
            println!(
                "Updated {} quality -> {}",
                updated.id,
                updated.selected_quality.as_deref().unwrap_or("-")
            );
            Ok(())
        }
        Some("set") => {
            let (ext_id, key, val) = match (args.get(1), args.get(2), args.get(3)) {
                (Some(a), Some(b), Some(c)) => (a, b, c),
                _ => bail!("usage: sonata ext set <ext-id> <key> <value>"),
            };
            let snap = mgr.snapshot();
            let current = snap
                .installed
                .into_iter()
                .find(|e| e.id == *ext_id)
                .ok_or_else(|| anyhow::anyhow!("extension '{ext_id}' is not installed"))?;
            let mut patch = HashMap::new();
            patch.insert(key.clone(), serde_json::Value::String(val.clone()));
            mgr.update_config(
                ext_id,
                current.enabled,
                current.roles,
                current.selected_quality,
                patch,
            )?;
            println!("Saved setting '{key}' for {ext_id}");
            Ok(())
        }
        Some("local-network") => {
            let val = args
                .get(1)
                .ok_or_else(|| anyhow::anyhow!("usage: sonata ext local-network <on|off>"))?;
            let allow = matches!(val.as_str(), "on" | "true" | "1");
            mgr.set_allow_local_network(allow)?;
            println!("Allow Local Network Access: {allow}");
            Ok(())
        }
        Some("resolve") => {
            let ext_id = args
                .get(1)
                .ok_or_else(|| anyhow::anyhow!("usage: sonata ext resolve <ext-id> <native-id>"))?;
            let native_id = args
                .get(2)
                .ok_or_else(|| anyhow::anyhow!("usage: sonata ext resolve <ext-id> <native-id>"))?;
            let track = sonata_core::providers::Track {
                id: format!("ext:{ext_id}:{native_id}"),
                title: "Test".to_string(),
                artist: "Test".to_string(),
                album: String::new(),
                duration_secs: None,
                source: sonata_core::providers::ProviderSource::YouTubeMusic,
                thumbnail_url: None,
                audio_badge: None,
                set_video_id: None,
                liked: false,
                album_id: None,
                is_explicit: false,
            };
            let stream = mgr.resolve_stream_for_track(&track).await?;
            match stream {
                Some(s) => println!(
                    "Resolved: url={} badge={} headers={}",
                    s.url,
                    s.badge,
                    s.headers.len()
                ),
                None => println!("Resolved: None"),
            }
            Ok(())
        }
        Some("search") => {
            let ext_id = args
                .get(1)
                .ok_or_else(|| anyhow::anyhow!("usage: sonata ext search <ext-id> <query>"))?;
            let query = args.iter().skip(2).cloned().collect::<Vec<_>>().join(" ");
            if query.trim().is_empty() {
                bail!("usage: sonata ext search <ext-id> <query>");
            }
            let res = mgr.search(ext_id, &query, Some("track"), 10).await?;
            println!(
                "Results ({} tracks, {} albums, {} artists):",
                res.tracks.len(),
                res.albums.len(),
                res.artists.len()
            );
            for t in res.tracks.iter().take(5) {
                println!("  - [{}] {} — {}", t.id, t.title, t.artist);
            }
            Ok(())
        }
        Some(other) => bail!("unknown ext subcommand '{other}'. Run `sonata ext --help`."),
    }
}

fn print_ext_help() {
    println!(
        "sonata ext — Manage user-installed JS extensions\n\n\
         USAGE:\n\
           sonata ext list\n\
           sonata ext add-registry <https-url>\n\
           sonata ext remove-registry <url>\n\
           sonata ext browse <https-url>\n\
           sonata ext install <registry-url> <ext-id>\n\
           sonata ext install-file <path>\n\
           sonata ext uninstall <ext-id>\n\
           sonata ext role <ext-id> <metadata|stream|lyrics|enrichment|url> <on|off>\n\
           sonata ext quality <ext-id> <quality-id>\n\
           sonata ext set <ext-id> <key> <value>\n\
           sonata ext local-network <on|off>\n\n\
         TIP: In TUI search, prefix a query with `ext:<ext-id> <query>` to search a specific metadata extension."
    );
}
