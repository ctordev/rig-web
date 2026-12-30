//! Tunnel wire frames (plan §5.3): text JSON messages between the rig and
//! the hub. `hello` (rig→hub, the very first frame), `req` (hub→rig) and
//! `res` (rig→hub). Bodies travel base64-encoded.

use base64::{engine::general_purpose::STANDARD, Engine as _};
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;
use std::fmt;
use subtle::ConstantTimeEq;

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct HelloFrame {
    pub t: String,
    pub token: String,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct ReqFrame {
    pub t: String,
    pub id: String,
    pub method: String,
    /// The NORMALIZED path (trailing slash stripped, escapes resolved once) —
    /// the rig must not answer the hub with a 307 to itself (plan D3).
    pub path: String,
    pub query: String,
    /// The real kiosk IP from the TCP peer of the kiosk leg (plan D9); the
    /// rig validates it before it reaches the audit log.
    pub peer_ip: String,
    /// Only the passthrough headers travel: cookie, content-type, accept.
    /// The kiosk's `X-Rigweb-Relay` is stripped by the hub and never here.
    pub headers: BTreeMap<String, String>,
    /// base64 of the request body.
    pub body: String,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct ResFrame {
    pub t: String,
    pub id: String,
    pub status: u16,
    /// Header names arrive case-insensitively from the rig; the hub
    /// lowercases them before answering the kiosk.
    pub headers: BTreeMap<String, String>,
    /// base64 of the response body.
    pub body: String,
}

#[derive(Debug, Clone, PartialEq)]
pub enum Frame {
    Hello(HelloFrame),
    Req(ReqFrame),
    Res(ResFrame),
}

#[derive(Debug, Clone, PartialEq)]
pub enum FrameError {
    NotJson,
    MissingType,
    UnknownType(String),
    Malformed(String),
}

impl fmt::Display for FrameError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            FrameError::NotJson => write!(f, "the frame is not valid JSON"),
            FrameError::MissingType => write!(f, "the frame has no \"t\" field"),
            // clipped in Display only — the enum keeps the full value (the
            // `t` field comes from an unauthenticated peer and the tunnel
            // leg logs parse errors before hello; one huge value must not
            // become one huge log line)
            FrameError::UnknownType(t) => write!(f, "unknown frame type {:?}", clip_for_log(t)),
            // the serde error can echo a wrong-typed field value from an
            // unauthenticated peer frame — clip it in Display only
            FrameError::Malformed(why) => {
                write!(f, "malformed frame: {}", clip_for_log(&why))
            }
        }
    }
}

/// Clip a peer-supplied value for a log line: at most 64 characters,
/// longer values get a `...` suffix. Character-based, not byte-based, so
/// the result is always a valid UTF-8 prefix.
pub(crate) fn clip_for_log(value: &str) -> String {
    const MAX_CHARS: usize = 64;
    if value.chars().count() <= MAX_CHARS {
        return value.to_string();
    }
    let head: String = value.chars().take(MAX_CHARS).collect();
    format!("{head}...")
}

/// Parse one text frame. Non-JSON or a missing/unknown `t` is an error — the
/// tunnel leg closes the connection on it (plan §5.3).
pub fn parse_frame(text: &str) -> Result<Frame, FrameError> {
    let value: serde_json::Value =
        serde_json::from_str(text).map_err(|_| FrameError::NotJson)?;
    let t = value
        .get("t")
        .and_then(|v| v.as_str())
        .ok_or(FrameError::MissingType)?;
    let malformed = |e: serde_json::Error| FrameError::Malformed(e.to_string());
    match t {
        "hello" => serde_json::from_value(value).map(Frame::Hello).map_err(malformed),
        "req" => serde_json::from_value(value).map(Frame::Req).map_err(malformed),
        "res" => serde_json::from_value(value).map(Frame::Res).map_err(malformed),
        other => Err(FrameError::UnknownType(other.to_string())),
    }
}

/// Serialize a frame for the wire. Our frames are plain data — serialization
/// cannot fail; a failure here would be a programming bug, so it panics.
pub fn to_text<T: Serialize>(frame: &T) -> String {
    serde_json::to_string(frame).expect("frame serialization cannot fail")
}

pub fn encode_body(data: &[u8]) -> String {
    STANDARD.encode(data)
}

pub fn decode_body(text: &str) -> Result<Vec<u8>, String> {
    STANDARD
        .decode(text)
        .map_err(|e| format!("invalid base64 body: {e}"))
}

/// Constant-time equality (the Rust mirror of `hmac.compare_digest`): the
/// token comparison must not leak its length-dependent prefix behaviour.
pub fn constant_time_eq(a: &[u8], b: &[u8]) -> bool {
    a.ct_eq(b).unwrap_u8() == 1
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn hello_roundtrip() {
        let text = to_text(&HelloFrame {
            t: "hello".to_string(),
            token: "secret".to_string(),
        });
        assert_eq!(parse_frame(&text).unwrap(), Frame::Hello(HelloFrame {
            t: "hello".to_string(),
            token: "secret".to_string(),
        }));
    }

    #[test]
    fn req_roundtrip_with_base64_body() {
        let frame = ReqFrame {
            t: "req".to_string(),
            id: "550e8400-e29b-41d4-a716-446655440000".to_string(),
            method: "POST".to_string(),
            path: "/api/models/m1/start".to_string(),
            query: String::new(),
            peer_ip: "203.0.113.5".to_string(),
            headers: {
                let mut h = BTreeMap::new();
                h.insert("cookie".to_string(), "rigweb_session=abc".to_string());
                h.insert("content-type".to_string(), "application/json".to_string());
                h
            },
            body: encode_body(b"{\"x\": 1}"),
        };
        let text = to_text(&frame);
        match parse_frame(&text).unwrap() {
            Frame::Req(parsed) => {
                assert_eq!(parsed, frame);
                assert_eq!(decode_body(&parsed.body).unwrap(), b"{\"x\": 1}");
            }
            other => panic!("expected Req, got {other:?}"),
        }
    }

    #[test]
    fn res_roundtrip() {
        let frame = ResFrame {
            t: "res".to_string(),
            id: "id-1".to_string(),
            status: 200,
            headers: {
                let mut h = BTreeMap::new();
                h.insert("content-type".to_string(), "application/json".to_string());
                h.insert("set-cookie".to_string(), "rigweb_session=xyz; HttpOnly".to_string());
                h
            },
            body: encode_body(&[0u8; 300]),
        };
        let text = to_text(&frame);
        match parse_frame(&text).unwrap() {
            Frame::Res(parsed) => {
                assert_eq!(parsed, frame);
                assert_eq!(decode_body(&parsed.body).unwrap(), vec![0u8; 300]);
            }
            other => panic!("expected Res, got {other:?}"),
        }
    }

    #[test]
    fn non_json_and_bad_frames() {
        assert_eq!(parse_frame("not json at all"), Err(FrameError::NotJson));
        assert_eq!(parse_frame("[1,2,3]"), Err(FrameError::MissingType));
        assert_eq!(
            parse_frame(r#"{"t":"nonsense"}"#),
            Err(FrameError::UnknownType("nonsense".to_string()))
        );
        // valid JSON but missing required fields
        assert!(matches!(
            parse_frame(r#"{"t":"hello"}"#),
            Err(FrameError::Malformed(_))
        ));
        assert!(matches!(
            parse_frame(r#"{"t":"res","id":"x"}"#),
            Err(FrameError::Malformed(_))
        ));
    }

    #[test]
    fn malformed_display_is_clipped() {
        // a small frame with a multi-KB wrong-typed field: serde echoes the
        // value in its error text, which the Display must clip for the log
        let huge = "x".repeat(64 * 1024);
        let text = format!(r#"{{"t":"res","id":"id-1","status":"{huge}"}}"#);
        let err = parse_frame(&text).expect_err("a wrong-typed status is malformed");
        assert!(matches!(err, FrameError::Malformed(_)));
        let shown = err.to_string();
        let max_chars = "malformed frame: ".len() + 64 + 3;
        assert!(
            shown.chars().count() <= max_chars,
            "malformed Display must be clipped, got {} chars",
            shown.chars().count()
        );
        assert!(shown.starts_with("malformed frame: "));
        assert!(shown.ends_with("..."), "clipped value carries the ellipsis");
    }

    #[test]
    fn base64_helpers() {
        assert_eq!(decode_body(&encode_body(b"hello world")).unwrap(), b"hello world");
        // the JPEG magic bytes: the canonical base64 prefix
        assert_eq!(encode_body(b"\xff\xd8\xff"), "/9j/");
        assert!(decode_body("not base64!!").is_err());
    }

    #[test]
    fn constant_time_eq_basics() {
        assert!(constant_time_eq(b"token", b"token"));
        assert!(!constant_time_eq(b"token", b"token "));
        assert!(!constant_time_eq(b"token", b"TOKEN"));
        assert!(!constant_time_eq(b"", b"x"));
        assert!(constant_time_eq(b"", b""));
    }
}
