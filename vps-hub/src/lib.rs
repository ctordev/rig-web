//! rig-web hub library: ONE TLS listener, two legs (plan D2).
//!
//! After the TLS accept the router peeks the HTTP head (request line +
//! headers, at most 64 KiB) and decides:
//! - `GET /tunnel` with a WebSocket upgrade -> the tunnel leg (the rig):
//!   the peeked bytes are replayed to tungstenite (`PrefixedStream`);
//! - everything else -> the kiosk leg (whitelisted HTTP relay).
//!
//! The library exists (next to the thin `main.rs`) so the integration tests
//! can run the hub in-process on an ephemeral port with injectable timing
//! limits — no 30-second waits in the test suite.

pub mod config;
pub mod kiosk;
pub mod protocol;
pub mod tunnel;
pub mod whitelist;

pub use config::Config;
pub use tunnel::Limits;

use std::fs;
use std::net::SocketAddr;
use std::sync::Arc;
use std::time::Duration;
use tokio::net::{TcpListener, TcpStream};
use tokio_native_tls::TlsAcceptor;

/// Parse the environment, bind `0.0.0.0:RIGWEB_HUB_PORT` and serve until
/// the process dies. The production entry point (called by main.rs).
pub async fn run(config: Config) -> std::io::Result<()> {
    let listener = TcpListener::bind(("0.0.0.0", config.port)).await?;
    let addr = listener.local_addr()?;
    // RIGWEB_HUB_HOST feeds this line (see Config::host): the listener is
    // 0.0.0.0, the configured host is the operator-facing address hint
    if config.host.is_empty() {
        eprintln!("rig-web-hub: listening on {addr} (TLS 1.2+)");
    } else {
        eprintln!(
            "rig-web-hub: listening on {addr} (configured host {}, TLS 1.2+)",
            config.host
        );
    }
    serve(listener, config, Limits::production()).await
}

/// The accept loop. Split out from `run` so the tests can hand it a
/// listener on an ephemeral port and test-specific limits.
pub async fn serve(
    listener: TcpListener,
    config: Config,
    limits: Limits,
) -> std::io::Result<()> {
    // the TLS material and the CA must be readable now — a missing file
    // stops the start, not the first connection (fail-fast, plan §5.5)
    let cert_pem = read_pem(&config.tls_cert, "RIGWEB_HUB_TLS_CERT")?;
    let key_pem = read_pem(&config.tls_key, "RIGWEB_HUB_TLS_KEY")?;
    let ca_pem = read_pem(&config.ca_file, "RIGWEB_HUB_CA_FILE")?;
    let cert_str = String::from_utf8(cert_pem)
        .map_err(|_| invalid_input("RIGWEB_HUB_TLS_CERT is not valid UTF-8 PEM"))?;
    let key_str = String::from_utf8(key_pem)
        .map_err(|_| invalid_input("RIGWEB_HUB_TLS_KEY is not valid UTF-8 PEM"))?;
    // TLS 1.2+ explicitly (plan §5: the rig's proven TLS stack mirrors;
    // the old kiosk API 19 stack is TLS 1.2-capable). native-tls 0.2 takes
    // ONE Identity (the cert+key pair); the builder is infallible, the PEM
    // parse happens here.
    let identity = native_tls::Identity::from_pkcs8(cert_str.as_bytes(), key_str.as_bytes())
        .map_err(|e| invalid_input(&format!("the TLS certificate/key do not load: {e}")))?;
    let mut builder = native_tls::TlsAcceptor::builder(identity);
    builder.min_protocol_version(Some(native_tls::Protocol::Tlsv12));
    let acceptor = Arc::new(TlsAcceptor::from(
        builder
            .build()
            .map_err(|e| invalid_input(&format!("the TLS acceptor does not build: {e}")))?,
    ));

    let hub = Arc::new(tunnel::TunnelHub::new(limits));
    let ctx = Arc::new(kiosk::KioskCtx {
        kiosk_token: config.kiosk_token.clone(),
        max_body_bytes: config.max_body_bytes,
        ca_pem,
        hub: hub.clone(),
        rate: Arc::new(kiosk::RateLimiter::new(config.rate_per_min)),
    });
    let tunnel_token = config.tunnel_token.clone();
    let frame_cap = config.frame_cap_bytes();
    let max_response_bytes = config.max_response_bytes();

    loop {
        let (tcp, peer) = match listener.accept().await {
            Ok(pair) => pair,
            Err(e) => {
                // a transient accept error must not kill the hub
                eprintln!("rig-web-hub: accept failed: {e}");
                // Throttle the retry: a PERMANENT accept error (EMFILE/ENFILE,
                // reachable when 10 s-held TLS handshakes exhaust the fd
                // budget) makes accept() return Ready(Err) instantly — without
                // this pause the loop hot-spins at 100% core and floods the
                // journal. A fixed short sleep bounds both; the healthy path
                // never reaches this branch.
                tokio::time::sleep(Duration::from_millis(100)).await;
                continue;
            }
        };
        let _ = tcp.set_nodelay(true);
        let acceptor = acceptor.clone();
        let ctx = ctx.clone();
        let hub = hub.clone();
        let tunnel_token = tunnel_token.clone();
        tokio::spawn(async move {
            handle_connection(
                tcp,
                peer,
                acceptor,
                ctx,
                hub,
                tunnel_token,
                limits,
                frame_cap,
                max_response_bytes,
            )
            .await;
        });
    }
}

fn invalid_input(message: &str) -> std::io::Error {
    std::io::Error::new(std::io::ErrorKind::InvalidInput, message)
}

fn read_pem(path: &std::path::Path, var: &str) -> std::io::Result<Vec<u8>> {
    fs::read(path)
        .map_err(|e| invalid_input(&format!("{var}: cannot read {}: {e}", path.display())))
}

/// Slowloris guards for the connection front door — the same philosophy as
/// the tunnel's `hello_timeout`: a peer that never completes the TLS
/// handshake or never delivers the head would pin a connection task, its
/// TLS buffers and its fd forever. Generous limits — legitimate rig/kiosk
/// connections finish both steps far faster; only silent peers hit them.
const TLS_ACCEPT_TIMEOUT: Duration = Duration::from_secs(10);
const HEAD_READ_TIMEOUT: Duration = Duration::from_secs(15);

/// One connection: TLS accept, head peek, leg routing.
async fn handle_connection(
    tcp: TcpStream,
    peer: SocketAddr,
    acceptor: Arc<TlsAcceptor>,
    ctx: Arc<kiosk::KioskCtx>,
    hub: Arc<tunnel::TunnelHub>,
    tunnel_token: String,
    limits: Limits,
    frame_cap: usize,
    max_response_bytes: usize,
) {
    let stream = match tokio::time::timeout(TLS_ACCEPT_TIMEOUT, acceptor.accept(tcp)).await {
        Ok(Ok(stream)) => stream,
        Ok(Err(e)) => {
            // most of these are scanners probing the port — one line, no
            // panic, the hub keeps serving
            eprintln!("rig-web-hub: TLS handshake failed from {peer}: {e}");
            return;
        }
        Err(_elapsed) => {
            // slowloris guard: one line per connection (the task ends here),
            // then the connection is dropped
            eprintln!("rig-web-hub: TLS handshake from {peer} timed out, dropping the connection");
            return;
        }
    };
    let mut stream = stream;
    let head = match tokio::time::timeout(HEAD_READ_TIMEOUT, kiosk::peek_head(&mut stream)).await {
        Ok(Ok(Some(head))) => head,
        Ok(Ok(None)) => return, // EOF or an oversized head before the terminator
        Ok(Err(e)) => {
            eprintln!("rig-web-hub: head read failed from {peer}: {e}");
            return;
        }
        Err(_elapsed) => {
            // slowloris guard: one line per connection, then drop
            eprintln!("rig-web-hub: head read from {peer} timed out, dropping the connection");
            return;
        }
    };
    if is_tunnel_upgrade(&head) {
        eprintln!("rig-web-hub: tunnel upgrade from {peer}");
        tunnel::handle_connection(
            stream,
            head,
            hub,
            tunnel::TunnelLegConfig {
                tunnel_token,
                limits,
                frame_cap,
                max_response_bytes,
            },
            peer,
        )
        .await;
    } else {
        // the ctx lives in an Arc for the whole session — borrow it, never
        // clone the ~1-2 KB ca_pem per connection
        kiosk::handle(stream, head, peer, &ctx).await;
    }
}

/// Is this head a WebSocket upgrade for `/tunnel`? (plan D2: the tunnel leg
/// is distinguished from the kiosk leg by the request itself — one port,
/// one certificate, no second listener.)
///
/// The head is parsed with `kiosk::parse_head` — the SAME parser the kiosk
/// leg uses — so the routing decision and the receiving parsers always see
/// the head the same way. A head the kiosk leg would reject (a parse error,
/// e.g. a header line without a colon) is not a tunnel either: it falls
/// through to the kiosk leg, which answers 400. `parse_head` returns header
/// names lowercased; values keep their case and are compared
/// case-insensitively here.
fn is_tunnel_upgrade(head: &[u8]) -> bool {
    let parsed = match kiosk::parse_head(head) {
        Ok(parsed) => parsed,
        Err(_) => return false,
    };
    if parsed.method != "GET" {
        return false;
    }
    // the path part before the query must be exactly /tunnel
    let path = match parsed.target.find('?') {
        Some(i) => &parsed.target[..i],
        None => parsed.target.as_str(),
    };
    if path != "/tunnel" {
        return false;
    }
    // Upgrade: websocket + Connection containing upgrade
    let mut has_upgrade = false;
    let mut has_connection_upgrade = false;
    for (name, value) in &parsed.headers {
        if name == "upgrade" && value.eq_ignore_ascii_case("websocket") {
            has_upgrade = true;
        }
        if name == "connection"
            && value
                .split(',')
                .any(|part| part.trim().eq_ignore_ascii_case("upgrade"))
        {
            has_connection_upgrade = true;
        }
    }
    has_upgrade && has_connection_upgrade
}
