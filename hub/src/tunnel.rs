//! The tunnel leg (plan §5.3): ONE rig connection at a time.
//!
//! Lifecycle of a connection:
//! 1. the HTTP head was already peeked by the router (lib.rs) and is
//!    replayed to tungstenite through `PrefixedStream`;
//! 2. the FIRST frame must be `hello` within `hello_timeout`, carrying the
//!    tunnel token — constant-time compared, wrong token closes 4401;
//! 3. the session is installed into the `TunnelHub` slot; a previous
//!    occupant is notified (`Notify::notify_one` keeps a permit even when
//!    its task is not yet parked on `notified()` — no missed wakeups) and
//!    closes 4409 "replaced";
//! 4. the main loop owns the socket: it reads frames (resolving pending
//!    requests), writes dispatched `req` frames, sends keepalive Pings and
//!    watches staleness; EVERY write to the rig socket is bounded by
//!    `RIG_WRITE_TIMEOUT` (a zombie rig must not stall the loop);
//! 5. on ANY exit the hub slot is cleared (if still ours) and every pending
//!    request is answered `Offline` (503) — their `res` can never arrive.
//!
//! Logging: connection-level lines only — never bodies, cookies, tokens or
//! query strings (plan §5.6).

use crate::protocol::{constant_time_eq, decode_body, encode_body, parse_frame, to_text, Frame};
use futures_util::{SinkExt, StreamExt};
use std::borrow::Cow;
use std::collections::BTreeMap;
use std::collections::HashMap;
use std::fmt;
use std::sync::Arc;
use std::sync::Mutex;
use std::time::Duration;
use tokio::time::Instant;
use tokio::io::{AsyncRead, AsyncWrite, ReadBuf};
use tokio::net::TcpStream;
use tokio::sync::{mpsc, oneshot, Notify};
use tokio_native_tls::TlsStream;
use tokio_tungstenite::WebSocketStream;
use tungstenite::protocol::CloseFrame;
use tungstenite::protocol::WebSocketConfig;
// CloseCode lives in the frame coding module in tungstenite 0.21 (no crate
// root re-export); From<u16> maps 4000..=4999 to Library(u16) — the codes
// the hub uses round-trip exactly.
use tungstenite::protocol::frame::coding::CloseCode;
use tungstenite::Message;

/// Timing and concurrency limits of the tunnel leg. Production values mirror
/// the plan §5.2/§5.3; the integration tests inject short durations instead
/// of waiting the real timeouts.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Limits {
    /// The rig must send `hello` within this window after the upgrade.
    pub hello_timeout: Duration,
    /// A dispatched `req` must be answered within this window.
    pub response_timeout: Duration,
    /// Keepalive Ping every this long (mirrors `ping_interval=20` on the
    /// rig client).
    pub ping_interval: Duration,
    /// No frame from the rig for this long — the connection is stale, close.
    pub stale_timeout: Duration,
    /// At most this many concurrent in-flight `req` per tunnel.
    pub max_concurrent: usize,
}

impl Limits {
    /// The production limits (plan §5.2/§5.3).
    pub fn production() -> Self {
        Limits {
            hello_timeout: Duration::from_secs(5),
            response_timeout: Duration::from_secs(30),
            ping_interval: Duration::from_secs(20),
            stale_timeout: Duration::from_secs(60),
            max_concurrent: 8,
        }
    }
}

/// What the kiosk leg asks the tunnel to carry.
pub struct DispatchRequest {
    pub method: String,
    /// The NORMALIZED path (whitelist.rs) — the rig must not answer with a
    /// 307 to itself (plan D3 step 4).
    pub path: String,
    pub query: String,
    /// The real kiosk IP from the TCP peer of the kiosk leg (plan D9).
    pub peer_ip: String,
    /// Only the passthrough headers: cookie, content-type, accept.
    pub headers: BTreeMap<String, String>,
    pub body: Vec<u8>,
}

/// What the rig answered (a `res` frame, decoded).
pub struct RigResponse {
    pub status: u16,
    /// Header names lowercased by the hub (the rig may send any case).
    pub headers: BTreeMap<String, String>,
    pub body: Vec<u8>,
}

/// Why a dispatch could not be fulfilled. The kiosk leg maps each variant to
/// its status/error pair (plan §5.4); see the variant docs.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum DispatchError {
    /// No tunnel, or it died: 503 "rig offline".
    Offline,
    /// The rig did not answer in time: 504 "rig timeout".
    Timeout,
    /// The concurrency cap is full: 429 "too many concurrent requests".
    TooMany,
    /// The rig sent something unusable (bad base64, invalid status):
    /// 502 "rig error".
    RigError,
    /// The decoded response body exceeded MAX_RESPONSE_MB (the frame itself
    /// fit the cap): 502 "response too large", the tunnel survives.
    ResponseTooLarge,
}

impl fmt::Display for DispatchError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            DispatchError::Offline => write!(f, "rig offline"),
            DispatchError::Timeout => write!(f, "rig timeout"),
            DispatchError::TooMany => write!(f, "too many concurrent requests"),
            DispatchError::RigError => write!(f, "rig error"),
            DispatchError::ResponseTooLarge => write!(f, "response too large"),
        }
    }
}

/// The hub-side handle of one installed tunnel session.
struct Session {
    id: uuid::Uuid,
    /// Signalled when a newer tunnel takes the slot. `notify_one` stores a
    /// permit when no task is parked on `notified()` yet, so a replacement
    /// landing between the task's loop iterations is never missed.
    replaced: Arc<Notify>,
    /// Dispatched `req` frames travel through this channel into the task
    /// that owns the socket.
    jobs: mpsc::UnboundedSender<ReqJob>,
    /// id -> the dispatch that waits for its `res`.
    pending: Mutex<HashMap<uuid::Uuid, oneshot::Sender<Result<RigResponse, DispatchError>>>>,
}

/// One dispatched request travelling to the connection task.
struct ReqJob {
    id: uuid::Uuid,
    method: String,
    path: String,
    query: String,
    peer_ip: String,
    headers: BTreeMap<String, String>,
    body_base64: String,
}

/// The single-owner slot: at most ONE tunnel session at a time (plan §5.3).
pub struct TunnelHub {
    inner: Mutex<Option<Arc<Session>>>,
    limits: Limits,
}

impl TunnelHub {
    pub fn new(limits: Limits) -> Self {
        TunnelHub {
            inner: Mutex::new(None),
            limits,
        }
    }

    /// Send one request through the current tunnel. The errors map to the
    /// kiosk statuses (plan §5.4); see the `DispatchError` docs.
    pub async fn dispatch(&self, req: DispatchRequest) -> Result<RigResponse, DispatchError> {
        let session = {
            let inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
            match inner.as_ref() {
                Some(session) => session.clone(),
                None => return Err(DispatchError::Offline),
            }
        };
        let id = uuid::Uuid::new_v4();
        let (tx, rx) = oneshot::channel();
        {
            // The cap check AND the insert happen under one lock hold, so
            // the concurrency cap cannot be raced past.
            let mut pending = session.pending.lock().unwrap_or_else(|e| e.into_inner());
            if pending.len() >= self.limits.max_concurrent {
                return Err(DispatchError::TooMany);
            }
            pending.insert(id, tx);
        }
        let job = ReqJob {
            id,
            method: req.method,
            path: req.path,
            query: req.query,
            peer_ip: req.peer_ip,
            headers: req.headers,
            body_base64: encode_body(&req.body),
        };
        if session.jobs.send(job).is_err() {
            // the connection task is already gone
            self.forget(&session, id);
            return Err(DispatchError::Offline);
        }
        // The connection task may exit between our clone and the send; its
        // drain may already have run. Re-check that we are still the current
        // session — if not, our pending entry could be orphaned (nobody will
        // ever resolve it), so remove it and report offline. A replacement
        // landing right after this check is covered by the drain plus the
        // response timeout.
        if !self.is_current(&session.id) {
            self.forget(&session, id);
            return Err(DispatchError::Offline);
        }
        match tokio::time::timeout(self.limits.response_timeout, rx).await {
            Ok(Ok(result)) => result,
            // the sender was dropped: the tunnel died and drained its
            // pending map, so this dispatch is offline
            Ok(Err(_)) => Err(DispatchError::Offline),
            Err(_elapsed) => {
                self.forget(&session, id);
                Err(DispatchError::Timeout)
            }
        }
    }

    /// Remove a pending entry (a timed-out dispatch — a late `res` for it
    /// is ignored by the connection task).
    fn forget(&self, session: &Arc<Session>, id: uuid::Uuid) {
        session
            .pending
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .remove(&id);
    }

    fn is_current(&self, id: &uuid::Uuid) -> bool {
        let inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        inner
            .as_ref()
            .is_some_and(|session| session.id == *id)
    }

    /// Install a fresh session, signalling (and returning) the previous one.
    fn install(&self, session: Arc<Session>) {
        let previous = {
            let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
            inner.replace(session)
        };
        if let Some(previous) = previous {
            // notify_one: keeps a permit even when the old task is not
            // parked on notified() yet — no missed wakeup
            previous.replaced.notify_one();
        }
    }

    fn clear_if_mine(&self, id: &uuid::Uuid) {
        let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        if inner.as_ref().is_some_and(|session| session.id == *id) {
            *inner = None;
        }
    }
}

/// Replays the already-read HTTP head bytes in front of the live stream, so
/// tungstenite sees the complete upgrade request without the router having
/// to give it back. The write side goes straight to the inner stream: the
/// request head was consumed, tungstenite never writes it back.
pub struct PrefixedStream<S> {
    prefix: std::io::Cursor<Vec<u8>>,
    inner: S,
}

impl<S> PrefixedStream<S> {
    pub fn new(prefix: Vec<u8>, inner: S) -> Self {
        PrefixedStream {
            prefix: std::io::Cursor::new(prefix),
            inner,
        }
    }
}

impl<S> AsyncRead for PrefixedStream<S>
where
    S: AsyncRead + Unpin,
{
    fn poll_read(
        self: std::pin::Pin<&mut Self>,
        cx: &mut std::task::Context<'_>,
        buf: &mut ReadBuf<'_>,
    ) -> std::task::Poll<std::io::Result<()>> {
        let this = self.get_mut();
        let total = this.prefix.get_ref().len();
        let pos = this.prefix.position() as usize;
        if pos < total {
            let src = &this.prefix.get_ref()[pos..total];
            let n = src.len().min(buf.remaining());
            buf.put_slice(&src[..n]);
            this.prefix.set_position((pos + n) as u64);
            return std::task::Poll::Ready(Ok(()));
        }
        std::pin::Pin::new(&mut this.inner).poll_read(cx, buf)
    }
}

impl<S> AsyncWrite for PrefixedStream<S>
where
    S: AsyncWrite + Unpin,
{
    fn poll_write(
        self: std::pin::Pin<&mut Self>,
        cx: &mut std::task::Context<'_>,
        buf: &[u8],
    ) -> std::task::Poll<std::io::Result<usize>> {
        std::pin::Pin::new(&mut self.get_mut().inner).poll_write(cx, buf)
    }

    fn poll_flush(
        self: std::pin::Pin<&mut Self>,
        cx: &mut std::task::Context<'_>,
    ) -> std::task::Poll<std::io::Result<()>> {
        std::pin::Pin::new(&mut self.get_mut().inner).poll_flush(cx)
    }

    fn poll_shutdown(
        self: std::pin::Pin<&mut Self>,
        cx: &mut std::task::Context<'_>,
    ) -> std::task::Poll<std::io::Result<()>> {
        std::pin::Pin::new(&mut self.get_mut().inner).poll_shutdown(cx)
    }
}

/// Hard bound on ANY write to the rig socket (req frames, Ping/Pong, close
/// frames). A zombie rig (alive but not reading) or a half-open TCP fills
/// the send buffer; an unbounded `send` inside a `select!` branch would
/// stall the whole connection loop — the stale watchdog would never be
/// polled and the dead slot would stay occupied. On bound expiry the caller
/// treats the tunnel as dead and exits the loop (the drain then answers the
/// in-flight dispatches 503). Well below the production `stale_timeout`
/// (60 s) so a stalled write can never outlive the watchdog, and generous
/// enough for a slow-but-alive rig.
const RIG_WRITE_TIMEOUT: Duration = Duration::from_secs(10);

/// Send one message to the rig and flush it, bounded by `timeout`.
/// `Err(())` on a write error OR on bound expiry — both mean the tunnel is
/// dead: the callers break out of the connection loop and take the drain
/// path, never leaving a write hanging inside a `select!` branch. `peer`
/// is logged when the bound expires: the zombie-rig death mode is the one
/// operators need to see, the exit line alone cannot tell it apart from a
/// clean EOF.
async fn send_bounded<S>(
    ws: &mut WebSocketStream<S>,
    peer: &str,
    message: Message,
    timeout: Duration,
) -> Result<(), ()>
where
    S: AsyncRead + AsyncWrite + Unpin,
{
    let outcome = tokio::time::timeout(
        timeout,
        async {
            ws.send(message).await.map_err(|_| ())?;
            ws.flush().await.map_err(|_| ())
        },
    )
    .await;
    match outcome {
        Ok(Ok(())) => Ok(()),
        // write errors stay silent: the old code never logged them either,
        // and the verdict for the loop is the same
        Ok(Err(())) => Err(()),
        Err(_elapsed) => {
            eprintln!("tunnel: write to {peer} timed out, closing the tunnel");
            Err(())
        }
    }
}

/// Send a close frame and flush it out; errors are ignored (the peer is
/// gone or the socket is already dying — the TCP FIN still follows, and TCP
/// orders the close frame before it). The write is bounded like every other
/// rig-socket write: a zombie peer must not hang the closing path itself
/// (the stale-timeout branch relies on this call returning). The bounds are
/// the ones tokio-tungstenite's Sink/Stream impls require of the inner
/// stream.
async fn send_close<S>(ws: &mut WebSocketStream<S>, peer: &str, code: u16, reason: &str)
where
    S: AsyncRead + AsyncWrite + Unpin,
{
    let frame = Message::Close(Some(CloseFrame {
        code: CloseCode::from(code),
        // tungstenite 0.21: CloseFrame carries Cow<'static, str> — own the
        // reason (the close path is cold, the allocation is irrelevant)
        reason: Cow::Owned(reason.to_string()),
    }));
    let _ = send_bounded(ws, peer, frame, RIG_WRITE_TIMEOUT).await;
}

/// The log shape of one received message: variant + size only, never
/// content. The frame cap is ~10.7 MiB and the peer is unauthenticated
/// before hello, so Debug-printing a frame would amplify attacker bytes
/// into the hub's log (Binary prints ~4x its size); plan §5.6 forbids
/// bodies in logs.
fn frame_shape(msg: &Message) -> String {
    match msg {
        Message::Text(text) => format!("Text ({} bytes)", text.len()),
        Message::Binary(data) => format!("Binary ({} bytes)", data.len()),
        Message::Ping(_) => "Ping".to_string(),
        Message::Pong(_) => "Pong".to_string(),
        Message::Close(_) => "Close".to_string(),
        // tungstenite never yields this variant while reading messages;
        // logged honestly if it ever reaches a read path
        Message::Frame(_) => "Frame".to_string(),
    }
}

/// Everything the connection task needs from the configuration.
pub struct TunnelLegConfig {
    pub tunnel_token: String,
    pub limits: Limits,
    /// The WebSocket frame/message cap (plan §5.3 formula, computed by
    /// `Config::frame_cap_bytes`).
    pub frame_cap: usize,
    /// The decoded response budget in bytes (`Config::max_response_bytes`).
    pub max_response_bytes: usize,
}

/// Run one tunnel-leg connection to completion. Called by the router (lib.rs)
/// after the TLS accept and the head peek proved this is the `/tunnel`
/// WebSocket upgrade.
pub async fn handle_connection(
    stream: TlsStream<TcpStream>,
    head: Vec<u8>,
    hub: Arc<TunnelHub>,
    config: TunnelLegConfig,
    peer: std::net::SocketAddr,
) {
    // the send helpers take the peer as a string for their log line
    // (SocketAddr formats the same as every other tunnel log line)
    let peer_str = peer.to_string();
    let ws_config = WebSocketConfig {
        // BOTH limits must move together (plan §5.3): a `res` frame at the
        // cap has to fit, or the tunnel tears down on every large response.
        max_message_size: Some(config.frame_cap),
        max_frame_size: Some(config.frame_cap),
        ..Default::default()
    };
    let mut ws = match tokio_tungstenite::accept_async_with_config(
        PrefixedStream::new(head, stream),
        Some(ws_config),
    )
    .await
    {
        Ok(ws) => ws,
        Err(e) => {
            eprintln!("tunnel: websocket handshake failed from {peer}: {e}");
            return;
        }
    };

    // 1. hello — the very first frame, within hello_timeout (plan §5.3)
    let first = match tokio::time::timeout(config.limits.hello_timeout, ws.next()).await {
        Ok(Some(Ok(Message::Text(text)))) => text,
        Ok(Some(Ok(other))) => {
            eprintln!(
                "tunnel: closing {peer}: the first frame must be hello, got {}",
                frame_shape(&other)
            );
            send_close(&mut ws, &peer_str, 4400, "the first frame must be hello").await;
            return;
        }
        Ok(Some(Err(e))) => {
            eprintln!("tunnel: read error from {peer} before hello: {e}");
            return;
        }
        Ok(None) => {
            eprintln!("tunnel: {peer} disconnected before hello");
            return;
        }
        Err(_elapsed) => {
            eprintln!("tunnel: {peer} sent no hello within the timeout");
            send_close(&mut ws, &peer_str, 4400, "hello timeout").await;
            return;
        }
    };
    let hello = match parse_frame(&first) {
        Ok(Frame::Hello(hello)) => hello,
        Ok(other) => {
            // only the variant NAME reaches the log: the Debug format of a
            // frame would print the whole base64 body (up to the frame cap)
            let variant = match other {
                Frame::Req(_) => "req",
                Frame::Res(_) => "res",
                Frame::Hello(_) => "hello",
            };
            eprintln!("tunnel: closing {peer}: expected hello, got {variant}");
            send_close(&mut ws, &peer_str, 4400, "the first frame must be hello").await;
            return;
        }
        Err(e) => {
            eprintln!("tunnel: closing {peer}: malformed hello: {e}");
            send_close(&mut ws, &peer_str, 4400, "the first frame must be hello").await;
            return;
        }
    };
    // constant-time comparison (the Rust mirror of hmac.compare_digest)
    if !constant_time_eq(hello.token.as_bytes(), config.tunnel_token.as_bytes()) {
        eprintln!("tunnel: closing {peer}: invalid tunnel token");
        send_close(&mut ws, &peer_str, 4401, "invalid token").await;
        return;
    }

    // 2. install the session; a previous one is notified and closes 4409
    let id = uuid::Uuid::new_v4();
    let (jobs_tx, mut jobs_rx) = mpsc::unbounded_channel();
    let session = Arc::new(Session {
        id,
        replaced: Arc::new(Notify::new()),
        jobs: jobs_tx,
        pending: Mutex::new(HashMap::new()),
    });
    hub.install(session.clone());
    eprintln!("tunnel: connected from {peer} (session {id})");

    // 3. the main loop — this task owns the socket for the whole session
    let mut stale_deadline = Instant::now() + config.limits.stale_timeout;
    // Box::pin: the Sleep must survive the loop iterations and be reset
    // when a frame arrives (a bare `pin!` statement would not keep it)
    let mut stale_sleep = Box::pin(tokio::time::sleep_until(stale_deadline));
    let mut ping_ticker = tokio::time::interval(config.limits.ping_interval);
    // the first tick of an interval fires immediately; consume it so the
    // first Ping goes out a full interval after the connect (the rig just
    // proved itself alive with hello)
    ping_ticker.tick().await;

    loop {
        // fresh each iteration: a permit stored by notify_one while no task
        // was parked completes the future immediately (no missed wakeup)
        let mut replaced = Box::pin(session.replaced.notified());
        tokio::select! {
            incoming = ws.next() => {
                match incoming {
                    Some(Ok(Message::Text(text))) => {
                        stale_deadline = Instant::now() + config.limits.stale_timeout;
                        stale_sleep.as_mut().reset(stale_deadline);
                        match parse_frame(&text) {
                            Ok(Frame::Res(res)) => {
                                resolve_res(&session, &res, config.max_response_bytes);
                            }
                            Ok(Frame::Hello(_)) => {
                                eprintln!("tunnel: closing {peer}: hello is not the first frame");
                                send_close(&mut ws, &peer_str, 4400, "hello is not the first frame").await;
                                break;
                            }
                            Ok(Frame::Req(_)) => {
                                eprintln!("tunnel: closing {peer}: the rig must not send req");
                                send_close(&mut ws, &peer_str, 4400, "the rig must not send req").await;
                                break;
                            }
                            Err(e) => {
                                eprintln!("tunnel: closing {peer}: protocol violation: {e}");
                                send_close(&mut ws, &peer_str, 4400, "protocol violation").await;
                                break;
                            }
                        }
                    }
                    Some(Ok(Message::Ping(payload))) => {
                        stale_deadline = Instant::now() + config.limits.stale_timeout;
                        stale_sleep.as_mut().reset(stale_deadline);
                        // answer explicitly: a queued Pong would only go out
                        // on the next write/flush (plan §5.3 keepalive note);
                        // the bound keeps a zombie rig from stalling the loop
                        if send_bounded(&mut ws, &peer_str, Message::Pong(payload), RIG_WRITE_TIMEOUT)
                            .await
                            .is_err()
                        {
                            break;
                        }
                    }
                    Some(Ok(Message::Pong(_))) => {
                        stale_deadline = Instant::now() + config.limits.stale_timeout;
                        stale_sleep.as_mut().reset(stale_deadline);
                    }
                    Some(Ok(Message::Close(frame))) => {
                        eprintln!("tunnel: closed by the rig {peer}: {frame:?}");
                        break;
                    }
                    Some(Ok(other)) => {
                        eprintln!(
                            "tunnel: closing {peer}: text frames only, got {}",
                            frame_shape(&other)
                        );
                        send_close(&mut ws, &peer_str, 4400, "text frames only").await;
                        break;
                    }
                    Some(Err(e)) => {
                        eprintln!("tunnel: read error from {peer}: {e}");
                        break;
                    }
                    None => {
                        eprintln!("tunnel: closed by the rig {peer} (EOF)");
                        break;
                    }
                }
            }
            job = jobs_rx.recv() => {
                match job {
                    Some(job) => {
                        let frame = crate::protocol::ReqFrame {
                            t: "req".to_string(),
                            id: job.id.to_string(),
                            method: job.method,
                            path: job.path,
                            query: job.query,
                            peer_ip: job.peer_ip,
                            headers: job.headers,
                            body: job.body_base64,
                        };
                        // the bound keeps a zombie rig from stalling the loop
                        // (a full send buffer would hang this branch forever)
                        if send_bounded(
                            &mut ws,
                            &peer_str,
                            Message::Text(to_text(&frame)),
                            RIG_WRITE_TIMEOUT,
                        )
                        .await
                        .is_err()
                        {
                            break;
                        }
                    }
                    // every sender dropped — cannot happen while we hold the
                    // session Arc, but treat it as a dead tunnel
                    None => break,
                }
            }
            _ = &mut replaced => {
                eprintln!("tunnel: replaced by a newer tunnel, closing {peer} with 4409");
                send_close(&mut ws, &peer_str, 4409, "replaced").await;
                break;
            }
            _ = ping_ticker.tick() => {
                // the bound keeps a zombie rig from stalling the loop
                if send_bounded(&mut ws, &peer_str, Message::Ping(Vec::new()), RIG_WRITE_TIMEOUT)
                    .await
                    .is_err()
                {
                    break;
                }
            }
            _ = &mut stale_sleep => {
                eprintln!("tunnel: stale from {peer} (no frames within the timeout), closing");
                send_close(&mut ws, &peer_str, 4400, "keepalive timeout").await;
                break;
            }
        }
    }

    // 4. exit: free the slot (if still ours) and answer every in-flight
    // dispatch — their res can never arrive (plan §5.3: 503 rig offline)
    hub.clear_if_mine(&id);
    let mut pending = session.pending.lock().unwrap_or_else(|e| e.into_inner());
    let stranded = pending.len();
    for (_, sender) in pending.drain() {
        let _ = sender.send(Err(DispatchError::Offline));
    }
    drop(pending);
    if stranded > 0 {
        eprintln!("tunnel: {stranded} in-flight request(s) answered 503 (tunnel gone)");
    }
    eprintln!("tunnel: disconnected {peer} (session {id})");
}

/// Resolve one `res` frame against the pending map. Unknown ids (timed out
/// dispatches) are ignored. Body decoding enforces the MAX_RESPONSE_MB cap:
/// over the cap — 502 "response too large", the frame is dropped and the
/// tunnel SURVIVES (plan §5.3); invalid base64 or an invalid status —
/// 502 "rig error".
fn resolve_res(session: &Arc<Session>, res: &crate::protocol::ResFrame, max_response_bytes: usize) {
    let id = match uuid::Uuid::parse_str(&res.id) {
        Ok(id) => id,
        Err(_) => {
            eprintln!("tunnel: ignoring a res frame with a malformed id");
            return;
        }
    };
    let sender = {
        let mut pending = session.pending.lock().unwrap_or_else(|e| e.into_inner());
        pending.remove(&id)
    };
    let Some(sender) = sender else {
        // unknown or already timed out — ignore
        return;
    };
    if !(100..=999).contains(&res.status) {
        eprintln!("tunnel: res for {id} carries an invalid status {}", res.status);
        let _ = sender.send(Err(DispatchError::RigError));
        return;
    }
    match decode_body(&res.body) {
        Err(e) => {
            eprintln!("tunnel: res for {id} carries an invalid body: {e}");
            let _ = sender.send(Err(DispatchError::RigError));
        }
        Ok(bytes) => {
            if bytes.len() > max_response_bytes {
                eprintln!("tunnel: res for {id} exceeds the response cap, dropped");
                let _ = sender.send(Err(DispatchError::ResponseTooLarge));
            } else {
                let headers = res
                    .headers
                    .iter()
                    .map(|(name, value)| (name.to_lowercase(), value.clone()))
                    .collect();
                let _ = sender.send(Ok(RigResponse {
                    status: res.status,
                    headers,
                    body: bytes,
                }));
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::send_bounded;
    use std::io;
    use std::pin::Pin;
    use std::task::{Context, Poll};
    use std::time::Duration;
    use tokio::io::{AsyncRead, AsyncWrite, ReadBuf};
    use tungstenite::protocol::Role;
    use tungstenite::Message;

    /// Test stream: reads stall after the optional head bytes; writes
    /// succeed for the first `budget` bytes and then NEVER complete —
    /// `poll_write` parks forever, the shape of a socket whose send buffer
    /// is full against a zombie peer.
    struct StallAfterBudget {
        head: std::io::Cursor<Vec<u8>>,
        written: usize,
        budget: usize,
    }

    impl StallAfterBudget {
        fn new(head: Vec<u8>, budget: usize) -> Self {
            StallAfterBudget {
                head: std::io::Cursor::new(head),
                written: 0,
                budget,
            }
        }
    }

    impl AsyncRead for StallAfterBudget {
        fn poll_read(
            self: Pin<&mut Self>,
            _cx: &mut Context<'_>,
            buf: &mut ReadBuf<'_>,
        ) -> Poll<io::Result<()>> {
            let this = self.get_mut();
            let total = this.head.get_ref().len();
            let pos = this.head.position() as usize;
            if pos >= total || buf.remaining() == 0 {
                // the read side stalls too: nothing else ever arrives
                return Poll::Pending;
            }
            let src = &this.head.get_ref()[pos..total];
            let n = src.len().min(buf.remaining());
            buf.put_slice(&src[..n]);
            this.head.set_position((pos + n) as u64);
            Poll::Ready(Ok(()))
        }
    }

    impl AsyncWrite for StallAfterBudget {
        fn poll_write(
            self: Pin<&mut Self>,
            _cx: &mut Context<'_>,
            buf: &[u8],
        ) -> Poll<io::Result<usize>> {
            let this = self.get_mut();
            if this.written >= this.budget {
                // park forever WITHOUT a wakeup: only the bound can free the
                // caller (the future is dropped when the bound fires)
                return Poll::Pending;
            }
            let n = buf.len().min(this.budget - this.written);
            this.written += n;
            Poll::Ready(Ok(n))
        }

        fn poll_flush(self: Pin<&mut Self>, _cx: &mut Context<'_>) -> Poll<io::Result<()>> {
            Poll::Ready(Ok(()))
        }

        fn poll_shutdown(self: Pin<&mut Self>, _cx: &mut Context<'_>) -> Poll<io::Result<()>> {
            Poll::Ready(Ok(()))
        }
    }

    /// A WebSocketStream over the mock WITHOUT a handshake: every write the
    /// test performs goes straight to the mock's poll_write.
    async fn ws_over(stream: StallAfterBudget) -> tokio_tungstenite::WebSocketStream<StallAfterBudget> {
        tokio_tungstenite::WebSocketStream::from_raw_socket(
            stream,
            Role::Server,
            Some(tungstenite::protocol::WebSocketConfig::default()),
        )
        .await
    }

    #[tokio::test]
    async fn send_bounded_gives_up_on_a_stalled_socket() {
        // budget 0: EVERY write hits the never-completing poll_write — the
        // shape of a zombie rig whose send buffer is full
        let mut ws = ws_over(StallAfterBudget::new(vec![], 0)).await;
        // outer guard: if the bound inside send_bounded were ever removed,
        // the stalled socket would hang the test instead of failing it
        let outcome = tokio::time::timeout(
            Duration::from_secs(2),
            send_bounded(
                &mut ws,
                "mock-peer",
                Message::Ping(Vec::new()),
                Duration::from_millis(50),
            ),
        )
        .await;
        match outcome {
            Ok(Err(())) => {} // the bound fired: the expected verdict
            Ok(Ok(())) => panic!("a stalled socket must not report a successful write"),
            Err(_) => panic!("send_bounded hung past its bound — the timeout wrapper is gone"),
        }
    }

    #[tokio::test]
    async fn send_bounded_passes_a_writable_socket() {
        // an unlimited budget: the write completes inside the bound
        let mut ws = ws_over(StallAfterBudget::new(vec![], usize::MAX)).await;
        let _ = tokio::time::timeout(
            Duration::from_secs(2),
            send_bounded(
                &mut ws,
                "mock-peer",
                Message::Ping(Vec::new()),
                Duration::from_secs(5),
            ),
        )
        .await
        .expect("the write must not hang")
        .expect("a writable socket must report success");
    }
}
