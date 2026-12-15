//! Localhost (`127.0.0.1`) HTTP/1.1 streaming Blowfish-CBC decrypt proxy for Deezer audio.
//!
//! Translates `HEAD`, `GET`, and arbitrary `Range: bytes=start-end` requests from ExoPlayer/Media3,
//! desktop players, and offline downloaders into stripe-aligned upstream fetches, decrypts every
//! 3rd 2048-byte chunk on the fly, and serves plain FLAC/MP3 bytes with accurate `Content-Range`
//! and `Content-Length` headers.

use super::bf::{decrypt_deezer_stripe_in_place, Blowfish, DEEZER_STRIPE_BYTES};
use anyhow::{anyhow, Result};
use reqwest::Client;
use std::collections::HashMap;
use std::sync::{Arc, OnceLock};
use std::time::{Duration, Instant};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::RwLock;

const MAX_PROXY_ENTRIES: usize = 64;
const ENTRY_TTL: Duration = Duration::from_secs(2 * 60 * 60);
const MAX_REQUEST_HEADER_BYTES: usize = 16 * 1024;
const MAX_UPSTREAM_CONNECT_RETRIES: usize = 2;
const MAX_UPSTREAM_MIDSTREAM_RESUMES: usize = 3;

#[derive(Clone)]
struct ProxyStreamEntry {
    http: Client,
    upstream_url: String,
    bf: Option<Arc<Blowfish>>,
    content_type: &'static str,
    total_len: Option<u64>,
    created_at: Instant,
}

pub struct DeezerDecryptProxy {
    port: u16,
    streaming_http: Client,
    entries: Arc<RwLock<HashMap<String, ProxyStreamEntry>>>,
}

static GLOBAL_PROXY: OnceLock<tokio::sync::OnceCell<Arc<DeezerDecryptProxy>>> = OnceLock::new();

impl DeezerDecryptProxy {
    /// Returns the process-wide loopback decrypt proxy, binding lazily on `127.0.0.1:0`.
    pub async fn global() -> Result<Arc<Self>> {
        let cell = GLOBAL_PROXY.get_or_init(tokio::sync::OnceCell::new);
        let proxy = cell
            .get_or_try_init(|| async { Self::start().await.map(Arc::new) })
            .await?;
        Ok(Arc::clone(proxy))
    }

    /// Starts a standalone decrypt proxy instance (also used directly in unit tests).
    pub async fn start() -> Result<Self> {
        let listener = TcpListener::bind(("127.0.0.1", 0))
            .await
            .map_err(|err| anyhow!("Failed to bind Deezer decrypt proxy: {err}"))?;
        let port = listener.local_addr()?.port();
        let entries: Arc<RwLock<HashMap<String, ProxyStreamEntry>>> =
            Arc::new(RwLock::new(HashMap::new()));
        let accept_entries = Arc::clone(&entries);
        tokio::spawn(async move {
            loop {
                let Ok((socket, _addr)) = listener.accept().await else {
                    break;
                };
                let entries_ref = Arc::clone(&accept_entries);
                tokio::spawn(async move {
                    let _ = handle_connection(socket, entries_ref).await;
                });
            }
        });
        let streaming_http = crate::providers::build_streaming_http_client();
        Ok(Self {
            port,
            streaming_http,
            entries,
        })
    }

    /// Registers a Deezer upstream audio URL and returns its authenticated loopback stream URL.
    pub async fn register_stream(
        &self,
        _http: Client,
        upstream_url: String,
        bf_key: Option<[u8; 16]>,
        content_type: &'static str,
        extension: &str,
        total_len: Option<u64>,
    ) -> Result<String> {
        let token = generate_random_token()?;
        let entry = ProxyStreamEntry {
            http: self.streaming_http.clone(),
            upstream_url,
            bf: bf_key.map(|k| Arc::new(Blowfish::new(&k))),
            content_type,
            total_len,
            created_at: Instant::now(),
        };
        {
            let mut guard = self.entries.write().await;
            let now = Instant::now();
            guard.retain(|_, v| now.duration_since(v.created_at) < ENTRY_TTL);
            if guard.len() >= MAX_PROXY_ENTRIES {
                if let Some(oldest_key) = guard
                    .iter()
                    .min_by_key(|(_, v)| v.created_at)
                    .map(|(k, _)| k.clone())
                {
                    guard.remove(&oldest_key);
                }
            }
            guard.insert(token.clone(), entry);
        }
        let clean_ext = extension.trim_start_matches('.');
        Ok(format!(
            "http://127.0.0.1:{}/deezer/{token}.{clean_ext}",
            self.port
        ))
    }
}

fn generate_random_token() -> Result<String> {
    let mut bytes = [0u8; 16];
    getrandom::fill(&mut bytes).map_err(|err| anyhow!("CSPRNG failed: {err}"))?;
    let mut hex = String::with_capacity(32);
    for b in bytes {
        use std::fmt::Write as _;
        let _ = write!(&mut hex, "{b:02x}");
    }
    Ok(hex)
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum ParsedRange {
    /// `bytes=start-end` (inclusive)
    StartEnd(u64, u64),
    /// `bytes=start-`
    FromStart(u64),
    /// `bytes=-suffix`
    Suffix(u64),
}

fn parse_range_header(raw: &str) -> Option<ParsedRange> {
    let spec = raw.trim().strip_prefix("bytes=")?.trim();
    // Single range only (multi-range not needed for media players).
    let first = spec.split(',').next()?.trim();
    let (start_str, end_str) = first.split_once('-')?;
    let start_str = start_str.trim();
    let end_str = end_str.trim();
    if start_str.is_empty() {
        let suffix = end_str.parse::<u64>().ok()?;
        return (suffix > 0).then_some(ParsedRange::Suffix(suffix));
    }
    let start = start_str.parse::<u64>().ok()?;
    if end_str.is_empty() {
        return Some(ParsedRange::FromStart(start));
    }
    let end = end_str.parse::<u64>().ok()?;
    (end >= start).then_some(ParsedRange::StartEnd(start, end))
}

pub(crate) fn parse_content_range_total(header_val: &str) -> Option<u64> {
    let total_str = header_val.trim().rsplit('/').next()?.trim();
    if total_str == "*" {
        return None;
    }
    total_str.parse::<u64>().ok().filter(|&n| n > 0)
}

async fn handle_connection(
    mut socket: TcpStream,
    entries: Arc<RwLock<HashMap<String, ProxyStreamEntry>>>,
) -> Result<()> {
    let mut req_buf = Vec::with_capacity(1024);
    let mut tmp = [0u8; 1024];
    let header_end = loop {
        let n = socket.read(&mut tmp).await?;
        if n == 0 {
            return Ok(());
        }
        req_buf.extend_from_slice(&tmp[..n]);
        if let Some(pos) = find_header_end(&req_buf) {
            break pos;
        }
        if req_buf.len() >= MAX_REQUEST_HEADER_BYTES {
            write_simple_response(&mut socket, "431 Request Header Fields Too Large").await?;
            return Ok(());
        }
    };

    let header_text = String::from_utf8_lossy(&req_buf[..header_end]);
    let mut lines = header_text.lines();
    let Some(request_line) = lines.next() else {
        return Ok(());
    };
    let mut parts = request_line.split_whitespace();
    let method = parts.next().unwrap_or_default();
    let raw_path = parts.next().unwrap_or_default();
    let path = raw_path.split('?').next().unwrap_or(raw_path);

    if method != "GET" && method != "HEAD" {
        write_simple_response(&mut socket, "405 Method Not Allowed").await?;
        return Ok(());
    }

    let Some(token_file) = path.strip_prefix("/deezer/") else {
        write_simple_response(&mut socket, "404 Not Found").await?;
        return Ok(());
    };
    let token = token_file.split('.').next().unwrap_or_default();
    let mut range_header: Option<String> = None;
    for line in lines {
        if let Some((k, v)) = line.split_once(':') {
            if k.trim().eq_ignore_ascii_case("range") {
                range_header = Some(v.trim().to_string());
            }
        }
    }

    let Some(mut entry) = entries.read().await.get(token).cloned() else {
        write_simple_response(&mut socket, "404 Not Found").await?;
        return Ok(());
    };

    let parsed_range = range_header.as_deref().and_then(parse_range_header);

    // Ensure total length is known for HEAD or Range calculations.
    if entry.total_len.is_none() && (method == "HEAD" || parsed_range.is_some()) {
        if let Ok(len) = probe_upstream_total_len(&entry.http, &entry.upstream_url).await {
            entry.total_len = Some(len);
            if let Some(slot) = entries.write().await.get_mut(token) {
                slot.total_len = Some(len);
            }
        }
    }

    if method == "HEAD" {
        let mut resp = format!(
            "HTTP/1.1 200 OK\r\nContent-Type: {}\r\nAccept-Ranges: bytes\r\nConnection: close\r\n",
            entry.content_type
        );
        if let Some(len) = entry.total_len {
            resp.push_str(&format!("Content-Length: {len}\r\n"));
        }
        resp.push_str("\r\n");
        socket.write_all(resp.as_bytes()).await?;
        return Ok(());
    }

    // Resolve requested byte span.
    let (is_partial, req_start, req_end_opt) = match (parsed_range, entry.total_len) {
        (Some(ParsedRange::StartEnd(s, e)), Some(total)) => {
            if s >= total {
                write_range_not_satisfiable(&mut socket, total).await?;
                return Ok(());
            }
            (true, s, Some(e.min(total - 1)))
        }
        (Some(ParsedRange::StartEnd(s, e)), None) => (true, s, Some(e)),
        (Some(ParsedRange::FromStart(s)), Some(total)) => {
            if s >= total {
                write_range_not_satisfiable(&mut socket, total).await?;
                return Ok(());
            }
            (true, s, Some(total - 1))
        }
        (Some(ParsedRange::FromStart(s)), None) => (true, s, None),
        (Some(ParsedRange::Suffix(suf)), Some(total)) => {
            let s = total.saturating_sub(suf);
            (true, s, Some(total.saturating_sub(1)))
        }
        (Some(ParsedRange::Suffix(_)), None) => (false, 0, None),
        (None, Some(total)) => (false, 0, Some(total.saturating_sub(1))),
        (None, None) => (false, 0, None),
    };

    let stripe = DEEZER_STRIPE_BYTES as u64;
    let aligned_start = (req_start / stripe) * stripe;
    let aligned_end_opt = req_end_opt.map(|end| {
        let next_boundary = ((end / stripe) + 1) * stripe - 1;
        match entry.total_len {
            Some(total) if total > 0 => next_boundary.min(total - 1),
            _ => next_boundary,
        }
    });

    let mut upstream_resp = match fetch_upstream_range(
        &entry.http,
        &entry.upstream_url,
        aligned_start,
        aligned_end_opt,
    )
    .await
    {
        Ok(r) => r,
        Err(_) => {
            write_simple_response(&mut socket, "502 Bad Gateway").await?;
            return Ok(());
        }
    };

    let upstream_is_partial = upstream_resp.status() == reqwest::StatusCode::PARTIAL_CONTENT;
    let discovered_total = upstream_resp
        .headers()
        .get(reqwest::header::CONTENT_RANGE)
        .and_then(|v| v.to_str().ok())
        .and_then(parse_content_range_total)
        .or_else(|| {
            (!upstream_is_partial)
                .then(|| upstream_resp.content_length())
                .flatten()
        });
    let total_len = entry.total_len.or(discovered_total);
    if let Some(len) = total_len {
        if entry.total_len.is_none() {
            if let Some(slot) = entries.write().await.get_mut(token) {
                slot.total_len = Some(len);
            }
        }
    }

    let effective_end = req_end_opt.or_else(|| total_len.map(|t| t.saturating_sub(1)));
    let mut resp_headers = String::new();
    if is_partial {
        resp_headers.push_str("HTTP/1.1 206 Partial Content\r\n");
    } else {
        resp_headers.push_str("HTTP/1.1 200 OK\r\n");
    }
    resp_headers.push_str(&format!("Content-Type: {}\r\n", entry.content_type));
    resp_headers.push_str("Accept-Ranges: bytes\r\n");
    if let (Some(end), Some(total)) = (effective_end, total_len) {
        let clamped_end = end.min(total.saturating_sub(1));
        if clamped_end >= req_start {
            let content_len = clamped_end - req_start + 1;
            resp_headers.push_str(&format!("Content-Length: {content_len}\r\n"));
            if is_partial {
                resp_headers.push_str(&format!(
                    "Content-Range: bytes {req_start}-{clamped_end}/{total}\r\n"
                ));
            }
        }
    } else if !is_partial {
        if let Some(total) = total_len {
            resp_headers.push_str(&format!("Content-Length: {total}\r\n"));
        }
    }
    resp_headers.push_str("Connection: close\r\n\r\n");
    socket.write_all(resp_headers.as_bytes()).await?;

    // Stream and decrypt 2048-byte stripes on the fly, seamlessly resuming upstream if the CDN
    // drops an idle connection mid-track (e.g. while paused or seeking).
    let mut stream_offset = if upstream_is_partial {
        aligned_start
    } else {
        0
    };
    let mut stripe_buf = Vec::with_capacity(DEEZER_STRIPE_BYTES);
    let mut resumes_used = 0usize;

    loop {
        let mut upstream_errored = false;
        loop {
            match upstream_resp.chunk().await {
                Ok(Some(net_chunk)) => {
                    let mut cursor = &net_chunk[..];
                    while !cursor.is_empty() {
                        let need = DEEZER_STRIPE_BYTES - stripe_buf.len();
                        let take = need.min(cursor.len());
                        stripe_buf.extend_from_slice(&cursor[..take]);
                        cursor = &cursor[take..];

                        if stripe_buf.len() == DEEZER_STRIPE_BYTES {
                            let chunk_index = stream_offset / stripe;
                            if let Some(bf) = &entry.bf {
                                decrypt_deezer_stripe_in_place(bf, chunk_index, &mut stripe_buf);
                            }
                            if !write_overlapping_slice(
                                &mut socket,
                                &stripe_buf,
                                stream_offset,
                                req_start,
                                effective_end,
                            )
                            .await?
                            {
                                return Ok(());
                            }
                            stream_offset += stripe;
                            stripe_buf.clear();
                            if effective_end.is_some_and(|end| stream_offset > end) {
                                return Ok(());
                            }
                        }
                    }
                }
                Ok(None) => break,
                Err(_) => {
                    upstream_errored = true;
                    break;
                }
            }
        }

        let delivered_end = stream_offset + stripe_buf.len() as u64;
        let expected_end_exclusive = effective_end.map(|e| e + 1);
        let truncated = expected_end_exclusive.is_some_and(|exp| delivered_end < exp);
        if (upstream_errored || truncated) && resumes_used < MAX_UPSTREAM_MIDSTREAM_RESUMES {
            // Re-fetch starting from the current stripe boundary so CBC decryption stays exact.
            stripe_buf.clear();
            let resume_start = (stream_offset / stripe) * stripe;
            let resume_end = effective_end.map(|end| {
                let next_boundary = ((end / stripe) + 1) * stripe - 1;
                match total_len {
                    Some(total) if total > 0 => next_boundary.min(total - 1),
                    _ => next_boundary,
                }
            });
            resumes_used += 1;
            if let Ok(next_resp) =
                fetch_upstream_range(&entry.http, &entry.upstream_url, resume_start, resume_end)
                    .await
            {
                let next_partial = next_resp.status() == reqwest::StatusCode::PARTIAL_CONTENT;
                if next_partial || resume_start == 0 {
                    stream_offset = if next_partial { resume_start } else { 0 };
                    upstream_resp = next_resp;
                    continue;
                }
            }
        }
        break;
    }

    // Trailing partial stripe (< 2048 bytes) is never Blowfish-encrypted in Deezer's BF_CBC_STRIPE.
    if !stripe_buf.is_empty() {
        let _ = write_overlapping_slice(
            &mut socket,
            &stripe_buf,
            stream_offset,
            req_start,
            effective_end,
        )
        .await;
    }

    Ok(())
}

async fn fetch_upstream_range(
    http: &Client,
    upstream_url: &str,
    aligned_start: u64,
    aligned_end_opt: Option<u64>,
) -> Result<reqwest::Response> {
    let mut last_err = anyhow!("Upstream fetch failed");
    for attempt in 0..=MAX_UPSTREAM_CONNECT_RETRIES {
        let mut req = http.get(upstream_url);
        if aligned_start > 0 || aligned_end_opt.is_some() {
            let range_val = match aligned_end_opt {
                Some(end) => format!("bytes={aligned_start}-{end}"),
                None => format!("bytes={aligned_start}-"),
            };
            req = req.header(reqwest::header::RANGE, range_val);
        }
        match req.send().await {
            Ok(resp) if resp.status().is_success() => return Ok(resp),
            Ok(resp) => {
                let status = resp.status();
                last_err = anyhow!("Upstream returned HTTP {status}");
                if !status.is_server_error() && status != reqwest::StatusCode::TOO_MANY_REQUESTS {
                    break;
                }
            }
            Err(err) => {
                last_err = anyhow!("Upstream transport error: {err}");
            }
        }
        if attempt < MAX_UPSTREAM_CONNECT_RETRIES {
            tokio::time::sleep(Duration::from_millis(150 * (attempt as u64 + 1))).await;
        }
    }
    Err(last_err)
}

async fn write_overlapping_slice(
    socket: &mut TcpStream,
    buf: &[u8],
    buf_start: u64,
    req_start: u64,
    req_end: Option<u64>,
) -> Result<bool> {
    let buf_end = buf_start + buf.len() as u64 - 1;
    if buf_end < req_start {
        return Ok(true);
    }
    if let Some(end) = req_end {
        if buf_start > end {
            return Ok(false);
        }
    }
    let slice_start = req_start.saturating_sub(buf_start) as usize;
    let slice_end_inclusive = match req_end {
        Some(end) => (end.min(buf_end) - buf_start) as usize,
        None => buf.len() - 1,
    };
    if slice_start <= slice_end_inclusive && slice_end_inclusive < buf.len() {
        socket
            .write_all(&buf[slice_start..=slice_end_inclusive])
            .await?;
    }
    Ok(true)
}

async fn probe_upstream_total_len(http: &Client, url: &str) -> Result<u64> {
    let resp = http
        .get(url)
        .timeout(Duration::from_secs(10))
        .header(reqwest::header::RANGE, "bytes=0-0")
        .send()
        .await?;
    if !resp.status().is_success() {
        return Err(anyhow!("Upstream probe failed with {}", resp.status()));
    }
    if let Some(total) = resp
        .headers()
        .get(reqwest::header::CONTENT_RANGE)
        .and_then(|v| v.to_str().ok())
        .and_then(parse_content_range_total)
    {
        return Ok(total);
    }
    resp.content_length()
        .filter(|&n| n > 0)
        .ok_or_else(|| anyhow!("Upstream missing content length"))
}

fn find_header_end(buf: &[u8]) -> Option<usize> {
    buf.windows(4).position(|w| w == b"\r\n\r\n").map(|i| i + 4)
}

async fn write_simple_response(socket: &mut TcpStream, status: &str) -> Result<()> {
    let resp = format!("HTTP/1.1 {status}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
    socket.write_all(resp.as_bytes()).await?;
    Ok(())
}

async fn write_range_not_satisfiable(socket: &mut TcpStream, total: u64) -> Result<()> {
    let resp = format!(
        "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */{total}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
    );
    socket.write_all(resp.as_bytes()).await?;
    Ok(())
}
