//! The kiosk leg (plan §5.4): a minimal HTTP/1.1 front for whitelisted
//! kiosk requests, relayed through the tunnel.
//!
//! Check order for every request (plan §5.4, fixed):
//! 1. path+method in the whitelist (with normalization) — else 404; the
//!    local endpoints `/healthz` and `/ca` and the token-free
//!    `POST /api/auth/provision` are the exceptions;
//! 2. `X-Rigweb-Relay` equals the kiosk token (constant time) — else 401;
//! 3. the request body cap (MAX_BODY_KB) — else 413 (checked on the
//!    declared Content-Length AND enforced by the exact read);
//! 4. the per-IP rate limit (RATE_PER_MIN, fixed one-minute window) —
//!    else 429;
//! 5. the tunnel is alive -> a `req` frame travels through it. The kiosk's
//!    `X-Rigweb-Relay` is STRIPPED here and never forwarded; only Cookie,
//!    Content-Type and Accept pass through. The real kiosk IP travels in
//!    the frame's `peer_ip` field (plan D9) — no XFF header is used;
//! 6. the `res` frame becomes the HTTP answer: the rig's status passes
//!    through as-is, only allowlisted response headers go out (Content-Type,
//!    a single Set-Cookie and the APK download's Content-Disposition;
//!    Content-Length is computed from the body we actually write),
//!    hop-by-hop headers are dropped by construction.
//!
//! Every answer closes the connection (`Connection: close`): the kiosk
//! clients are short-lived polls, keep-alive would only add state.
//!
//! Logging: one request line (method, path without the query, peer, final
//! status) — never bodies, cookies, tokens or query strings (plan §5.6).

use crate::tunnel::{DispatchError, DispatchRequest, TunnelHub};
use crate::whitelist::{self, Decision};
use std::collections::BTreeMap;
use std::net::SocketAddr;
use std::sync::Arc;
use std::sync::Mutex;
use std::time::{Duration, SystemTime, UNIX_EPOCH};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};

/// The head (request line + headers) may not exceed this many bytes; a
/// client sending more is dropped without a response.
pub const MAX_HEAD_BYTES: usize = 64 * 1024;

/// Slowloris guard for the body read: an IDLE timeout BETWEEN reads, not a
/// total budget — a slow but steady client is legitimate; only a peer that
/// goes silent mid-body is dropped (kiosk polls are short-lived, so the
/// philosophy matches the tunnel's `hello_timeout`).
const BODY_READ_IDLE_TIMEOUT: Duration = Duration::from_secs(15);

/// Bound on one kiosk-leg response write: a client that stops reading must
/// not park the connection task and its response buffer forever (the same
/// philosophy as `BODY_READ_IDLE_TIMEOUT`; the peer is dropped on expiry).
const RESPONSE_WRITE_TIMEOUT: Duration = Duration::from_secs(15);

/// The headers forwarded from the kiosk request into the tunnel frame
/// (lowercased names; plan §5.4 step 5).
const PASSTHROUGH_REQUEST_HEADERS: &[&str] = &["cookie", "content-type", "accept"];

/// The response headers taken from the rig's `res` frame (lowercased names;
/// everything else — hop-by-hop included — is dropped by construction).
/// Content-Disposition rides along since 2026-12-28 (user decision): the
/// kiosk APK download names itself rig-web-kiosk-<version>.apk and the
/// value comes from the rig's own staged manifest, not from the client.
const PASSTHROUGH_RESPONSE_HEADERS: &[&str] = &["content-type", "set-cookie",
                                                "content-disposition"];

/// Everything the kiosk leg needs that is not per-connection.
#[derive(Clone)]
pub struct KioskCtx {
    pub kiosk_token: String,
    pub max_body_bytes: usize,
    /// The CA PEM served by `GET /ca` (loaded once at startup).
    pub ca_pem: Vec<u8>,
    pub hub: Arc<TunnelHub>,
    pub rate: Arc<RateLimiter>,
}

/// Mirror of the server's `RATE_MAX_TRACKED_IPS` (server/auth.py): past
/// this many tracked keys the limiter evicts — stale-window entries first,
/// then arbitrary ones (see `RateLimiter::allow`).
const RATE_MAX_TRACKED: usize = 4096;

/// Fixed one-minute-window per-IP rate limiter (plan §5.2: RATE_PER_MIN).
/// The window resets when the minute changes; the map is keyed by the TCP
/// peer IP and bounded by construction (`RATE_MAX_TRACKED`): an attacker
/// rotating source addresses cannot grow it until MemoryMax.
pub struct RateLimiter {
    limit: usize,
    state: Mutex<std::collections::HashMap<String, (u64, usize)>>,
}

impl RateLimiter {
    pub fn new(limit: usize) -> Self {
        RateLimiter {
            limit,
            state: Mutex::new(std::collections::HashMap::new()),
        }
    }

    /// Count one request for `key`; false when the window is full.
    pub fn allow(&self, key: &str) -> bool {
        let minute = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_secs() / 60)
            .unwrap_or(0);
        let mut state = self.state.lock().unwrap_or_else(|e| e.into_inner());
        let entry = state.entry(key.to_string()).or_insert((minute, 0));
        if entry.0 != minute {
            entry.0 = minute;
            entry.1 = 0;
        }
        let allowed = entry.1 < self.limit;
        if allowed {
            entry.1 += 1;
        }
        // Bound the map after every update (mirror of the server's
        // _evict_failures_locked). Stage 1 drops the entries whose window
        // moved on — they would be reset on their next request anyway, so
        // dropping them is safe. Stage 2 (still over the cap) drops
        // arbitrary entries: a HashMap has no insertion order, so under a
        // flood of more than RATE_MAX_TRACKED distinct keys within one
        // minute the eviction is arbitrary — the same residual risk the
        // server accepts (a per-IP limit is pointless against such a pool
        // anyway).
        if state.len() > RATE_MAX_TRACKED {
            state.retain(|_, (entry_minute, _)| *entry_minute == minute);
            while state.len() > RATE_MAX_TRACKED {
                if let Some(key) = state.keys().next().cloned() {
                    state.remove(&key);
                } else {
                    break;
                }
            }
        }
        allowed
    }
}

#[cfg(test)]
impl RateLimiter {
    /// Test seam: how many keys the map tracks right now.
    fn tracked_len(&self) -> usize {
        self.state
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .len()
    }

    /// Test seam: seed one entry with an explicit minute and hit count
    /// (production `allow` always stamps the current minute).
    fn seed(&self, key: &str, minute: u64, hits: usize) {
        self.state
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .insert(key.to_string(), (minute, hits));
    }

    /// Test seam: the tracked entry of `key`, if any.
    fn tracked(&self, key: &str) -> Option<(u64, usize)> {
        self.state
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .get(key)
            .copied()
    }
}

/// Read from the stream until the end of the HTTP head (`\r\n\r\n`), at
/// most MAX_HEAD_BYTES. None on EOF before the head end or on overflow —
/// the caller drops the connection. The returned buffer INCLUDES the
/// terminator; bytes behind it are the beginning of the body.
pub async fn peek_head<S>(stream: &mut S) -> std::io::Result<Option<Vec<u8>>>
where
    S: AsyncRead + Unpin,
{
    let mut buf: Vec<u8> = Vec::with_capacity(4096);
    let mut chunk = [0u8; 4096];
    // only the last few bytes of the previous read can hide a new terminator
    let mut scanned_from = 0usize;
    loop {
        if find_head_end(&buf, scanned_from).is_some() {
            // the WHOLE buffer travels back — the bytes behind the
            // terminator were read from the socket already and are the
            // beginning of the body; dropping them would strand the body
            // read of every request with one
            return Ok(Some(buf));
        }
        if buf.len() >= MAX_HEAD_BYTES {
            return Ok(None);
        }
        let n = stream.read(&mut chunk).await?;
        if n == 0 {
            return Ok(None);
        }
        scanned_from = buf.len().saturating_sub(3);
        buf.extend_from_slice(&chunk[..n]);
    }
}

/// The position of the first `\r\n\r\n` at or after `from`, if any.
fn find_head_end(buf: &[u8], from: usize) -> Option<usize> {
    if buf.len() < 4 || from + 4 > buf.len() {
        return None;
    }
    (from..=buf.len() - 4).find(|&i| &buf[i..i + 4] == b"\r\n\r\n")
}

/// A parsed HTTP/1.1 request head (the body is read separately).
pub struct ParsedRequest {
    pub method: String,
    /// The raw target (path + optional `?query`).
    pub target: String,
    /// Header names lowercased, in arrival order.
    pub headers: Vec<(String, String)>,
}

/// Parse the request line and the header block of a peeked head. The body
/// bytes behind the terminator are ignored here (the caller reads them from
/// the stream). Chunked encoding is refused: the kiosk and rig clients never
/// use it (plan §5.2 architecture note).
pub fn parse_head(head: &[u8]) -> Result<ParsedRequest, String> {
    let end = find_head_end(head, 0).ok_or("the request head is incomplete")?;
    let block = &head[..end];
    let mut lines = block.split(|b| *b == b'\n');
    let request_line = lines
        .next()
        .map(|l| strip_cr(l))
        .ok_or("the request head is incomplete")?;
    let mut parts = request_line.split(|b| *b == b' ');
    let method = parts
        .next()
        .filter(|m| !m.is_empty())
        .ok_or("the request line has no method")?;
    let target = parts
        .next()
        .filter(|t| !t.is_empty())
        .ok_or("the request line has no target")?;
    // the version token is expected but not enforced; a fourth token means
    // a malformed line
    let _version = parts.next();
    if parts.next().is_some() {
        return Err("the request line has too many tokens".to_string());
    }
    let mut headers = Vec::new();
    for line in lines {
        let line = strip_cr(line);
        if line.is_empty() {
            continue;
        }
        let colon = line
            .iter()
            .position(|b| *b == b':')
            .ok_or("a header line has no colon")?;
        let name = String::from_utf8_lossy(&line[..colon])
            .trim()
            .to_ascii_lowercase();
        if name.is_empty() {
            return Err("a header line has an empty name".to_string());
        }
        let value = String::from_utf8_lossy(&line[colon + 1..]).trim().to_string();
        headers.push((name, value));
    }
    Ok(ParsedRequest {
        method: String::from_utf8_lossy(method).into_owned(),
        target: String::from_utf8_lossy(target).into_owned(),
        headers,
    })
}

fn strip_cr(line: &[u8]) -> &[u8] {
    if line.last() == Some(&b'\r') {
        &line[..line.len() - 1]
    } else {
        line
    }
}

/// Serve one kiosk-leg connection to completion. `head` is the peeked head
/// (including the terminator); the body follows on the stream. The context
/// is borrowed (it lives in an Arc for the whole session — no per-connection
/// clone of the CA PEM).
pub async fn handle<S>(stream: S, head: Vec<u8>, peer: SocketAddr, ctx: &KioskCtx)
where
    S: AsyncRead + AsyncWrite + Unpin,
{
    handle_bounded(stream, head, peer, ctx, RESPONSE_WRITE_TIMEOUT).await
}

/// `handle` with an injectable response-write bound (the tests use a short
/// one instead of waiting the production 15 s).
async fn handle_bounded<S>(
    mut stream: S,
    head: Vec<u8>,
    peer: SocketAddr,
    ctx: &KioskCtx,
    response_timeout: Duration,
) where
    S: AsyncRead + AsyncWrite + Unpin,
{
    let peer_ip = peer.ip().to_string();
    let parsed = match parse_head(&head) {
        Ok(parsed) => parsed,
        Err(why) => {
            eprintln!("kiosk: malformed request from {peer}: {why}");
            let _ = write_bounded(
                response_timeout,
                write_json_error(&mut stream, 400, "malformed request"),
            )
            .await;
            return;
        }
    };
    // split the target into path and query (the query never reaches the log)
    let (raw_path, query) = match parsed.target.find('?') {
        Some(i) => (parsed.target[..i].to_string(), parsed.target[i + 1..].to_string()),
        None => (parsed.target.clone(), String::new()),
    };
    eprintln!(
        "kiosk: {} {} peer={}",
        method_for_log(&parsed.method),
        crate::protocol::clip_for_log(&sanitize_for_log(&raw_path)),
        peer_ip
    );

    // chunked bodies are not supported (plan §5.2)
    let content_length = match header_value(&parsed.headers, "content-length") {
        Some(value) => match value.parse::<usize>() {
            Ok(n) => n,
            Err(_) => {
                let _ = write_bounded(
                    response_timeout,
                    write_json_error(&mut stream, 400, "malformed request"),
                )
                .await;
                return;
            }
        },
        None => 0,
    };
    if header_value(&parsed.headers, "transfer-encoding").is_some() {
        let _ = write_bounded(
            response_timeout,
            write_json_error(&mut stream, 400, "chunked encoding is not supported"),
        )
        .await;
        return;
    }

    // 1. whitelist (with normalization) — the local endpoints answer here
    let decision = whitelist::classify(&parsed.method, &raw_path);
    match &decision {
        Decision::Local => {
            // /healthz and /ca: local answers, no relay token, no tunnel.
            // The LOCAL match ran on the NORMALIZED path, so compare that.
            let canonical = whitelist::normalize_path(&raw_path).unwrap_or_default();
            if canonical == "/healthz" {
                let _ = write_bounded(
                    response_timeout,
                    write_response(
                        &mut stream,
                        200,
                        &[("Content-Type".to_string(), "application/json".to_string())],
                        br#"{"ok": true, "status": "alive"}"#,
                    ),
                )
                .await;
            } else if canonical == "/ca" {
                let _ = write_bounded(
                    response_timeout,
                    write_response(
                        &mut stream,
                        200,
                        &[
                            (
                                "Content-Type".to_string(),
                                "application/x-pem-file".to_string(),
                            ),
                            (
                                "Content-Disposition".to_string(),
                                "attachment; filename=\"rigweb_hub_ca.pem\"".to_string(),
                            ),
                        ],
                        &ctx.ca_pem,
                    ),
                )
                .await;
            } else {
                // unreachable while the whitelist and LOCAL agree
                let _ = write_bounded(
                    response_timeout,
                    write_json_error(&mut stream, 404, "not found"),
                )
                .await;
            }
            return;
        }
        Decision::NotFound => {
            let _ = write_bounded(
                response_timeout,
                write_json_error(&mut stream, 404, "not found"),
            )
            .await;
            return;
        }
        Decision::Relay { .. } | Decision::RelayNoToken { .. } => {}
    }
    let normalized = decision
        .normalized_path()
        .map(|p| p.to_string())
        .unwrap_or_default();

    // 2. the relay token (constant time), waived for provisioning
    if decision.token_required() {
        let presented = header_value(&parsed.headers, "x-rigweb-relay").unwrap_or("");
        if !crate::protocol::constant_time_eq(
            presented.as_bytes(),
            ctx.kiosk_token.as_bytes(),
        ) {
            let _ = write_bounded(
                response_timeout,
                write_json_error(&mut stream, 401, "relay token required"),
            )
            .await;
            return;
        }
    }

    // 3. the body cap on the DECLARED length (the exact read below cannot
    // exceed it; a client sending fewer bytes hits the EOF branch)
    if content_length > ctx.max_body_bytes {
        let _ = write_bounded(
            response_timeout,
            write_json_error(&mut stream, 413, "request body too large"),
        )
        .await;
        return;
    }
    let mut body = Vec::with_capacity(content_length.min(ctx.max_body_bytes));
    let head_end = find_head_end(&head, 0).unwrap_or(head.len());
    // the peek may already have read body bytes behind the terminator
    if head.len() > head_end + 4 {
        body.extend_from_slice(&head[head_end + 4..]);
        body.truncate(content_length);
    }
    while body.len() < content_length {
        let mut chunk = [0u8; 8192];
        // the bound applies per read (idle between reads), not to the whole
        // body: a slow but steady client keeps flowing
        let read =
            match tokio::time::timeout(BODY_READ_IDLE_TIMEOUT, stream.read(&mut chunk)).await {
                Ok(read) => read,
                Err(_elapsed) => {
                    // slowloris guard: one line per connection, then drop
                    eprintln!("kiosk: body read from {peer} timed out, dropping the connection");
                    return;
                }
            };
        let n = match read {
            Ok(0) => break, // the client vanished mid-body
            Ok(n) => n,
            Err(_) => {
                let _ = write_bounded(
                    response_timeout,
                    write_json_error(&mut stream, 400, "malformed request"),
                )
                .await;
                return;
            }
        };
        let want = (content_length - body.len()).min(n);
        body.extend_from_slice(&chunk[..want]);
        if want < n {
            // the client sent more than it declared — the extra bytes are
            // ignored; the connection closes right after the answer
            break;
        }
    }
    if body.len() < content_length {
        let _ = write_bounded(
            response_timeout,
            write_json_error(&mut stream, 400, "malformed request"),
        )
        .await;
        return;
    }

    // 4. the per-IP rate limit
    if !ctx.rate.allow(&peer_ip) {
        let _ = write_bounded(
            response_timeout,
            write_json_error(&mut stream, 429, "rate limit exceeded"),
        )
        .await;
        return;
    }

    // 5. dispatch through the tunnel — only the passthrough headers travel,
    // first occurrence wins; X-Rigweb-Relay was never added to this list
    let mut frame_headers = BTreeMap::new();
    for (name, value) in &parsed.headers {
        if PASSTHROUGH_REQUEST_HEADERS.contains(&name.as_str()) && !frame_headers.contains_key(name)
        {
            frame_headers.insert(name.clone(), value.clone());
        }
    }
    let request = DispatchRequest {
        method: parsed.method.clone(),
        path: normalized.clone(),
        query,
        peer_ip: peer_ip.clone(),
        headers: frame_headers,
        body,
    };
    match ctx.hub.dispatch(request).await {
        Ok(response) => {
            // 6. the answer: the rig's status passes through as-is; only the
            // allowlisted response headers go out, Content-Length is computed
            // from the body we actually write
            let mut out_headers = Vec::new();
            for name in PASSTHROUGH_RESPONSE_HEADERS {
                if let Some(value) = response.headers.get(*name) {
                    out_headers.push((name.to_string(), value.clone()));
                }
            }
            let _ = write_bounded(
                response_timeout,
                write_response(
                    &mut stream,
                    response.status,
                    &out_headers,
                    &response.body,
                ),
            )
            .await;
            eprintln!(
                "kiosk: {} {} peer={} -> {} (relayed)",
                parsed.method,
                sanitize_for_log(&normalized),
                peer_ip,
                response.status
            );
        }
        Err(error) => {
            let (status, message) = match error {
                DispatchError::Offline => (503, "rig offline"),
                DispatchError::Timeout => (504, "rig timeout"),
                DispatchError::TooMany => (429, "too many concurrent requests"),
                DispatchError::RigError => (502, "rig error"),
                DispatchError::ResponseTooLarge => (502, "response too large"),
            };
            let _ = write_bounded(
                response_timeout,
                write_json_error(&mut stream, status, message),
            )
            .await;
            eprintln!(
                "kiosk: {} {} peer={} -> {} ({error})",
                parsed.method,
                sanitize_for_log(&normalized),
                peer_ip,
                status
            );
        }
    }
}

/// Strip control and non-ASCII bytes from a path before it reaches the log
/// (log-injection defense; the query never reaches the log at all).
fn sanitize_for_log(path: &str) -> String {
    path.chars()
        .map(|c| if c.is_ascii_graphic() || c == ' ' { c } else { '?' })
        .collect()
}

/// The request method as it reaches the log: the same sanitization as the
/// path plus a clip. The method is the raw token up to the first space of
/// the request line — pre-auth it can carry up to MAX_HEAD_BYTES of
/// control characters; methods are short, so 16 characters is generous.
fn method_for_log(method: &str) -> String {
    const MAX_LOG_LEN: usize = 16;
    sanitize_for_log(method).chars().take(MAX_LOG_LEN).collect()
}

/// The value of the first header with this (lowercased) name.
fn header_value<'a>(headers: &'a [(String, String)], name: &str) -> Option<&'a str> {
    headers
        .iter()
        .find(|(h, _)| h == name)
        .map(|(_, v)| v.as_str())
}

/// Sanitize a header value for the wire: CR/LF cannot appear inside a
/// header value — replace them with spaces (response-splitting defense).
fn sanitize_header_value(value: &str) -> String {
    value
        .chars()
        .map(|c| if c == '\r' || c == '\n' { ' ' } else { c })
        .collect()
}

fn reason_phrase(status: u16) -> &'static str {
    match status {
        200 => "OK",
        201 => "Created",
        202 => "Accepted",
        204 => "No Content",
        301 => "Moved Permanently",
        302 => "Found",
        304 => "Not Modified",
        400 => "Bad Request",
        401 => "Unauthorized",
        403 => "Forbidden",
        404 => "Not Found",
        405 => "Method Not Allowed",
        409 => "Conflict",
        413 => "Payload Too Large",
        429 => "Too Many Requests",
        500 => "Internal Server Error",
        501 => "Not Implemented",
        502 => "Bad Gateway",
        503 => "Service Unavailable",
        504 => "Gateway Timeout",
        // the reason phrase is ignorable per RFC 9110; unknown codes get
        // an empty one rather than a wrong guess
        _ => "",
    }
}

/// Bound one kiosk-leg response write with `bound`. On expiry the write
/// future is dropped and the caller drops the connection (the peer stopped
/// reading). Every call site ignores the error and returns.
async fn write_bounded<F>(bound: Duration, write: F) -> std::io::Result<()>
where
    F: std::future::Future<Output = std::io::Result<()>>,
{
    match tokio::time::timeout(bound, write).await {
        Ok(result) => result,
        Err(_elapsed) => Err(std::io::Error::new(
            std::io::ErrorKind::TimedOut,
            "kiosk response write timed out",
        )),
    }
}

/// Write one complete HTTP answer: the status line, the allowlisted headers,
/// the computed Content-Length and `Connection: close`, then the body. All
/// in one write; write errors are ignored (the client is gone).
async fn write_response<S>(
    stream: &mut S,
    status: u16,
    headers: &[(String, String)],
    body: &[u8],
) -> std::io::Result<()>
where
    S: AsyncWrite + Unpin,
{
    let mut buf = Vec::with_capacity(256 + body.len());
    buf.extend_from_slice(
        format!("HTTP/1.1 {} {}\r\n", status, reason_phrase(status)).as_bytes(),
    );
    for (name, value) in headers {
        buf.extend_from_slice(format!("{}: {}\r\n", name, sanitize_header_value(value)).as_bytes());
    }
    buf.extend_from_slice(format!("Content-Length: {}\r\n", body.len()).as_bytes());
    buf.extend_from_slice(b"Connection: close\r\n\r\n");
    buf.extend_from_slice(body);
    stream.write_all(&buf).await?;
    stream.flush().await
}

/// Write one JSON error answer (`{"ok": false, "error": "..."}`, plan §5.4).
async fn write_json_error<S>(stream: &mut S, status: u16, message: &str) -> std::io::Result<()>
where
    S: AsyncWrite + Unpin,
{
    // the messages are fixed constants from this module — no user input ever
    // reaches them, so no JSON escaping is needed
    let body = format!(r#"{{"ok": false, "error": "{message}"}}"#);
    write_response(
        stream,
        status,
        &[("Content-Type".to_string(), "application/json".to_string())],
        body.as_bytes(),
    )
    .await
}

#[cfg(test)]
mod tests {
    use super::{handle_bounded, method_for_log, KioskCtx, RateLimiter, RATE_MAX_TRACKED};
    use crate::tunnel::{Limits, TunnelHub};
    use std::io;
    use std::net::SocketAddr;
    use std::pin::Pin;
    use std::sync::Arc;
    use std::task::{Context, Poll};
    use std::time::{Duration, SystemTime, UNIX_EPOCH};
    use tokio::io::{AsyncRead, AsyncWrite, ReadBuf};

    /// Test stream whose writes NEVER complete (the shape of a kiosk client
    /// that stopped reading while the send buffer is full). Reads are not
    /// exercised: `GET /healthz` has no body.
    struct StalledWriter;

    impl AsyncRead for StalledWriter {
        fn poll_read(
            self: Pin<&mut Self>,
            _cx: &mut Context<'_>,
            _buf: &mut ReadBuf<'_>,
        ) -> Poll<io::Result<()>> {
            Poll::Pending
        }
    }

    impl AsyncWrite for StalledWriter {
        fn poll_write(
            self: Pin<&mut Self>,
            _cx: &mut Context<'_>,
            _buf: &[u8],
        ) -> Poll<io::Result<usize>> {
            Poll::Pending
        }

        fn poll_flush(self: Pin<&mut Self>, _cx: &mut Context<'_>) -> Poll<io::Result<()>> {
            Poll::Ready(Ok(()))
        }

        fn poll_shutdown(self: Pin<&mut Self>, _cx: &mut Context<'_>) -> Poll<io::Result<()>> {
            Poll::Ready(Ok(()))
        }
    }

    /// The same minute `RateLimiter::allow` stamps.
    fn current_minute() -> u64 {
        SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_secs() / 60)
            .unwrap_or(0)
    }

    /// Mirror of the server's `test_failure_dict_stays_bounded`: the
    /// tracked map cannot grow without limit — the stale-window entries
    /// are evicted, the current ones survive.
    #[test]
    fn rate_limiter_map_stays_bounded() {
        let limiter = RateLimiter::new(5);
        let minute = current_minute();
        // more stale entries than the cap (the previous minute)
        for i in 0..RATE_MAX_TRACKED + 8 {
            limiter.seed(&format!("stale::{i}"), minute.saturating_sub(1), 0);
        }
        // a few current entries
        for i in 0..3 {
            limiter.seed(&format!("live::{i}"), minute, 2);
        }
        assert_eq!(limiter.tracked_len(), RATE_MAX_TRACKED + 11);

        // counting one current key triggers the eviction after the update
        assert!(limiter.allow("live::0"));

        // bounded: the stale entries are gone, the current ones survived
        assert!(limiter.tracked_len() <= RATE_MAX_TRACKED + 1);
        assert_eq!(limiter.tracked_len(), 3);
        for i in 0..RATE_MAX_TRACKED + 8 {
            assert!(limiter.tracked(&format!("stale::{i}")).is_none());
        }
        for i in 0..3 {
            let hits = if i == 0 { 3 } else { 2 }; // live::0 just counted
            assert_eq!(
                limiter.tracked(&format!("live::{i}")),
                Some((minute, hits))
            );
        }
        // the limiter still works after the eviction: a fresh key counts
        assert!(limiter.allow("fresh::0"));
        assert_eq!(limiter.tracked("fresh::0"), Some((minute, 1)));
    }

    /// The request method reaches the log sanitized and clipped — the
    /// pre-auth token can carry up to MAX_HEAD_BYTES of control characters.
    #[test]
    fn method_for_log_sanitizes_and_clips() {
        assert_eq!(method_for_log("POST"), "POST");
        // control characters never reach the log raw
        assert_eq!(method_for_log("PO\nST"), "PO?ST");
        // a pathological method is clipped to the cap
        assert_eq!(method_for_log(&"P".repeat(100)), "P".repeat(16));
        assert_eq!(method_for_log(""), "");
    }

    /// A stalled response write is bounded: `handle_bounded` must return once
    /// the bound expires instead of parking the connection task forever.
    #[tokio::test]
    async fn response_write_gives_up_on_a_stalled_client() {
        let ctx = KioskCtx {
            kiosk_token: "token".to_string(),
            max_body_bytes: 4096,
            ca_pem: b"pem".to_vec(),
            hub: Arc::new(TunnelHub::new(Limits::production())),
            rate: Arc::new(RateLimiter::new(100)),
        };
        let head = b"GET /healthz HTTP/1.1\r\nHost: hub\r\n\r\n".to_vec();
        let peer: SocketAddr = "127.0.0.1:40000".parse().expect("valid peer addr");
        // outer guard: without the bound inside handle the stalled socket
        // would hang the task and this guard would fire
        let outcome = tokio::time::timeout(
            Duration::from_secs(2),
            handle_bounded(StalledWriter, head, peer, &ctx, Duration::from_millis(50)),
        )
        .await;
        assert!(
            outcome.is_ok(),
            "the response write must be bounded — the task parked on a stalled client"
        );
    }
}
