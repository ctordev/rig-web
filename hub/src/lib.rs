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
use tokio::net::{TcpListener, TcpStream};
use tokio_native_tls::TlsAcceptor;

/// Parse the environment, bind `0.0.0.0:RIGWEB_HUB_PORT` and serve until
/// the process dies. The production entry point (called by main.rs).
pub async fn run(config: Config) -> std::io::Result<()> {
    let listener = TcpListener::bind(("0.0.0.0", config.port)).await?;
    let addr = listener.local_addr()?;
    eprintln!("rig-web-hub: listening on {addr} (TLS 1.2+)");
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
    let stream = match acceptor.accept(tcp).await {
        Ok(stream) => stream,
        Err(e) => {
            // most of these are scanners probing the port — one line, no
            // panic, the hub keeps serving
            eprintln!("rig-web-hub: TLS handshake failed from {peer}: {e}");
            return;
        }
    };
    let mut stream = stream;
    let head = match kiosk::peek_head(&mut stream).await {
        Ok(Some(head)) => head,
        Ok(None) => return, // EOF or an oversized head before the terminator
        Err(e) => {
            eprintln!("rig-web-hub: head read failed from {peer}: {e}");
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
        kiosk::handle(stream, head, peer, (*ctx).clone()).await;
    }
}

/// Is this head a WebSocket upgrade for `/tunnel`? (plan D2: the tunnel leg
/// is distinguished from the kiosk leg by the request itself — one port,
/// one certificate, no second listener.)
fn is_tunnel_upgrade(head: &[u8]) -> bool {
    let end = match kiosk::find_head_end_pub(head) {
        Some(end) => end,
        None => return false,
    };
    let block = &head[..end];
    let mut lines = block.split(|b| *b == b'\n');
    let request_line = lines.next().map(strip_cr).unwrap_or(b"");
    let mut parts = request_line.split(|b| *b == b' ');
    if parts.next() != Some(b"GET".as_slice()) {
        return false;
    }
    let target = match parts.next() {
        Some(target) => target,
        None => return false,
    };
    // the path part before the query must be exactly /tunnel
    let path = match target.iter().position(|b| *b == b'?') {
        Some(i) => &target[..i],
        None => target,
    };
    if path != b"/tunnel" {
        return false;
    }
    // Upgrade: websocket + Connection containing upgrade, case-insensitive
    let mut has_upgrade = false;
    let mut has_connection_upgrade = false;
    for line in lines {
        let line = strip_cr(line);
        if line.is_empty() {
            continue;
        }
        let colon = match line.iter().position(|b| *b == b':') {
            Some(colon) => colon,
            None => continue,
        };
        let name = String::from_utf8_lossy(&line[..colon])
            .trim()
            .to_ascii_lowercase();
        let value = String::from_utf8_lossy(&line[colon + 1..])
            .trim()
            .to_ascii_lowercase();
        if name == "upgrade" && value == "websocket" {
            has_upgrade = true;
        }
        if name == "connection" && value.split(',').any(|part| part.trim() == "upgrade") {
            has_connection_upgrade = true;
        }
    }
    has_upgrade && has_connection_upgrade
}

fn strip_cr(line: &[u8]) -> &[u8] {
    if line.last() == Some(&b'\r') {
        &line[..line.len() - 1]
    } else {
        line
    }
}
