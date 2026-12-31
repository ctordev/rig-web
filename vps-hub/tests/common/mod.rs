//! Shared harness for the hub integration tests: an in-process hub on an
//! ephemeral port, a TLS-trusting client stack and a fake rig.
//!
//! Trust: native-tls on Linux is OpenSSL and its trust store honours
//! `SSL_CERT_FILE` — pointing it at the test CA once per process makes the
//! self-signed fixture certificate validate without touching the system
//! store (hermetic tests, no system openssl dependency).

#![allow(dead_code)]

use futures_util::{SinkExt, StreamExt};
use rig_web_hub::config::Config;
use rig_web_hub::protocol::{to_text, HelloFrame};
use rig_web_hub::Limits;
use std::path::PathBuf;
use std::sync::Once;
use std::time::Duration;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio_tungstenite::WebSocketStream;
use tungstenite::protocol::frame::coding::CloseCode;
use tungstenite::Message;

pub const TUNNEL_TOKEN: &str = "test-tunnel-token";
pub const KIOSK_TOKEN: &str = "test-kiosk-token";

pub fn fixtures() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures")
}

/// Point the OpenSSL trust store at the test CA (once per process).
pub fn trust_test_ca() {
    static ONCE: Once = Once::new();
    ONCE.call_once(|| {
        let ca = fixtures().join("tls-ca.pem");
        std::env::set_var("SSL_CERT_FILE", &ca);
    });
}

/// A test configuration on the fixture certificates. `port` is unused by
/// `serve` (the listener is handed in), it only fills the struct.
pub fn test_config(port: u16) -> Config {
    let fx = fixtures();
    Config {
        host: "127.0.0.1".to_string(),
        port,
        tunnel_token: TUNNEL_TOKEN.to_string(),
        kiosk_token: KIOSK_TOKEN.to_string(),
        tls_cert: fx.join("tls-cert.pem"),
        tls_key: fx.join("tls-key.pem"),
        ca_file: fx.join("tls-ca.pem"),
        max_body_bytes: 1024 * 1024,
        max_response_mb: 2,
        rate_per_min: 100_000,
    }
}

/// Short, test-friendly limits with the same shape as production.
pub fn lim(
    hello_ms: u64,
    response_ms: u64,
    ping_ms: u64,
    stale_ms: u64,
    max_concurrent: usize,
) -> Limits {
    Limits {
        hello_timeout: Duration::from_millis(hello_ms),
        response_timeout: Duration::from_millis(response_ms),
        ping_interval: Duration::from_millis(ping_ms),
        stale_timeout: Duration::from_millis(stale_ms),
        max_concurrent,
    }
}

/// Start the hub in-process on an ephemeral port; returns the port. The
/// serve task runs until the test process ends.
pub async fn spawn_hub(config: Config, limits: Limits) -> u16 {
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let port = listener.local_addr().unwrap().port();
    tokio::spawn(async move {
        let _ = rig_web_hub::serve(listener, config, limits).await;
    });
    // wait until the listener accepts (serve reads the certificates first)
    for _ in 0..200 {
        if tokio::net::TcpStream::connect(("127.0.0.1", port)).await.is_ok() {
            return port;
        }
        tokio::time::sleep(Duration::from_millis(10)).await;
    }
    panic!("the hub did not start on port {port}");
}

// ---------------------------------------------------------------------------
// the kiosk client: raw HTTP/1.1 over TLS
// ---------------------------------------------------------------------------

pub struct KioskResponse {
    pub status: u16,
    pub headers: Vec<(String, String)>,
    pub body: Vec<u8>,
}

impl KioskResponse {
    pub fn header(&self, name: &str) -> Option<&str> {
        self.headers
            .iter()
            .find(|(h, _)| h.eq_ignore_ascii_case(name))
            .map(|(_, v)| v.as_str())
    }

    pub fn body_str(&self) -> String {
        String::from_utf8_lossy(&self.body).into_owned()
    }
}

/// One kiosk request over TLS; the connection closes after the answer
/// (the hub always answers `Connection: close`).
pub async fn kiosk_request(
    port: u16,
    method: &str,
    target: &str,
    token: Option<&str>,
    extra_headers: &[(&str, &str)],
    body: &[u8],
) -> KioskResponse {
    trust_test_ca();
    let connector =
        tokio_native_tls::TlsConnector::from(native_tls::TlsConnector::new().unwrap());
    let tcp = tokio::net::TcpStream::connect(("127.0.0.1", port)).await.unwrap();
    let mut stream = connector.connect("localhost", tcp).await.unwrap();
    let mut req =
        format!("{method} {target} HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\n").into_bytes();
    for (name, value) in extra_headers {
        req.extend_from_slice(format!("{name}: {value}\r\n").as_bytes());
    }
    if let Some(token) = token {
        req.extend_from_slice(format!("X-Rigweb-Relay: {token}\r\n").as_bytes());
    }
    req.extend_from_slice(format!("Content-Length: {}\r\n\r\n", body.len()).as_bytes());
    // ONE write: the hub peeks the head and may answer before reading the
    // body — a split write could race its close and reset the connection
    req.extend_from_slice(body);
    stream.write_all(&req).await.unwrap();
    let mut raw = Vec::new();
    // a reset after the answer is possible on early-close paths; the
    // response bytes that arrived are what the test asserts on
    let _ = stream.read_to_end(&mut raw).await;
    parse_response(&raw)
}

fn parse_response(raw: &[u8]) -> KioskResponse {
    let sep = raw
        .windows(4)
        .position(|w| w == b"\r\n\r\n")
        .expect("the hub sent no complete response");
    let head = String::from_utf8_lossy(&raw[..sep]).into_owned();
    let body = raw[sep + 4..].to_vec();
    let mut lines = head.lines();
    let status_line = lines.next().expect("no status line");
    let status: u16 = status_line
        .split(' ')
        .nth(1)
        .unwrap_or_else(|| panic!("malformed status line {status_line:?}"))
        .parse()
        .unwrap();
    let headers = lines
        .filter_map(|line| {
            line.split_once(':')
                .map(|(n, v)| (n.trim().to_string(), v.trim().to_string()))
        })
        .collect();
    KioskResponse {
        status,
        headers,
        body,
    }
}

// ---------------------------------------------------------------------------
// the fake rig: a WebSocket client that plays the rig side of the protocol
// ---------------------------------------------------------------------------

pub type RigWs = WebSocketStream<tokio_tungstenite::MaybeTlsStream<tokio::net::TcpStream>>;

/// Connect to `/tunnel` WITHOUT sending hello (the protocol-violation and
/// timeout tests need the raw socket).
pub async fn tunnel_connect_raw(port: u16) -> RigWs {
    trust_test_ca();
    let connector = tokio_tungstenite::Connector::NativeTls(
        native_tls::TlsConnector::new().unwrap(),
    );
    let uri = format!("wss://localhost:{port}/tunnel");
    let config = tungstenite::protocol::WebSocketConfig {
        // the test client reads only small frames; a generous cap keeps the
        // oversized-FRAME test (sending) unaffected by client-side limits
        max_message_size: Some(64 * 1024 * 1024),
        max_frame_size: Some(64 * 1024 * 1024),
        ..Default::default()
    };
    let (ws, _response) = tokio_tungstenite::connect_async_tls_with_config(
        uri.as_str(),
        Some(config),
        false,
        Some(connector),
    )
    .await
    .unwrap();
    ws
}

pub struct FakeRig {
    pub ws: RigWs,
}

impl FakeRig {
    /// Connect and send a valid hello.
    pub async fn connect(port: u16, token: &str) -> Self {
        let mut ws = tunnel_connect_raw(port).await;
        let hello = HelloFrame {
            t: "hello".to_string(),
            token: token.to_string(),
        };
        ws.send(Message::Text(to_text(&hello))).await.unwrap();
        FakeRig { ws }
    }

    /// The next TEXT frame as a parsed protocol frame (Ping/Pong skipped).
    pub async fn recv_frame(&mut self) -> rig_web_hub::protocol::Frame {
        rig_web_hub::protocol::parse_frame(&self.recv_text().await).unwrap()
    }

    /// The next TEXT frame as raw JSON.
    pub async fn recv_text(&mut self) -> String {
        loop {
            match self.ws.next().await {
                Some(Ok(Message::Text(text))) => return text,
                Some(Ok(Message::Close(frame))) => {
                    panic!("unexpected close frame from the hub: {frame:?}")
                }
                Some(Ok(_)) => continue,
                Some(Err(e)) => panic!("tunnel read error: {e}"),
                None => panic!("tunnel EOF"),
            }
        }
    }

    /// Wait for a Close frame carrying `code` (the hub's 4401/4409/4400).
    pub async fn expect_close_code(&mut self, code: u16) {
        loop {
            match self.ws.next().await {
                Some(Ok(Message::Close(Some(frame)))) => {
                    assert_eq!(
                        frame.code,
                        CloseCode::from(code),
                        "wrong close code (reason: {})",
                        frame.reason
                    );
                    return;
                }
                Some(Ok(Message::Close(None))) => panic!("closed without a code, expected {code}"),
                Some(Ok(_)) => continue,
                Some(Err(e)) => panic!("read error while waiting for close {code}: {e}"),
                None => panic!("EOF while waiting for close {code}"),
            }
        }
    }

    /// Answer a dispatched request. Write errors are tolerated: on the
    /// tunnel-teardown tests the hub may close before the big frame lands,
    /// and the test asserts on the hub-side outcome, not on this write.
    pub async fn send_res(
        &mut self,
        id: &str,
        status: u16,
        headers: Vec<(String, String)>,
        body: &[u8],
    ) {
        use rig_web_hub::protocol::{encode_body, ResFrame};
        let frame = ResFrame {
            t: "res".to_string(),
            id: id.to_string(),
            status,
            headers: headers.into_iter().collect(),
            body: encode_body(body),
        };
        let _ = self.ws.send(Message::Text(to_text(&frame))).await;
        let _ = SinkExt::flush(&mut self.ws).await;
    }

    /// Send arbitrary text (protocol-violation tests).
    pub async fn send_text(&mut self, text: &str) {
        let _ = self.ws.send(Message::Text(text.to_string())).await;
        let _ = SinkExt::flush(&mut self.ws).await;
    }
}
