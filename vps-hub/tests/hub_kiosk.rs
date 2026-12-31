//! Kiosk-leg integration tests (plan §9.2): the local endpoints, the
//! whitelist gate, the relay token, the body cap, the rate limit, the
//! tunnel-down/timeout statuses and the header rules (X-Rigweb-Relay
//! stripped, allowlist in, Set-Cookie out, hop-by-hop dropped).

mod common;

use common::{lim, spawn_hub, test_config, FakeRig, KioskResponse, KIOSK_TOKEN, TUNNEL_TOKEN};
use rig_web_hub::protocol::Frame;

#[tokio::test]
async fn healthz_and_ca_need_no_token_and_no_tunnel() {
    // no rig connected: the local endpoints still answer
    let port = spawn_hub(test_config(0), lim(500, 5000, 1000, 5000, 8)).await;

    let resp = common::kiosk_request(port, "GET", "/healthz", None, &[], &[]).await;
    assert_eq!(resp.status, 200);
    assert_eq!(resp.header("content-type"), Some("application/json"));
    assert!(resp.body_str().contains("alive"), "body: {}", resp.body_str());

    let resp = common::kiosk_request(port, "GET", "/ca", None, &[], &[]).await;
    assert_eq!(resp.status, 200);
    assert_eq!(resp.header("content-type"), Some("application/x-pem-file"));
    assert!(
        resp.header("content-disposition")
            .unwrap_or("")
            .contains("rigweb_hub_ca.pem"),
        "headers: {:?}",
        resp.headers
    );
    // the body is exactly the configured CA file
    let expected = std::fs::read(common::fixtures().join("tls-ca.pem")).unwrap();
    assert_eq!(resp.body, expected);

    // a trailing slash still reaches the local endpoint (normalization)
    let resp = common::kiosk_request(port, "GET", "/healthz/", None, &[], &[]).await;
    assert_eq!(resp.status, 200);

    // the method must match: POST /healthz is not whitelisted -> 404
    let resp = common::kiosk_request(port, "POST", "/healthz", None, &[], &[]).await;
    assert_eq!(resp.status, 404);
}

#[tokio::test]
async fn non_whitelisted_paths_are_404_without_a_token() {
    // the whitelist runs BEFORE the token check (plan §5.4 order): a
    // non-whitelisted path is a 404 even without any token
    let port = spawn_hub(test_config(0), lim(500, 5000, 1000, 5000, 8)).await;
    for path in [
        "/api/state",
        "/ws/log",
        "/API/KIOSK/STATE",
        "/api/kiosk/state;x=1",
        "/api/kiosk/%2Fstate",
        "/api/kiosk/state%00",
        "/api//kiosk/state",
        "/api/kiosk/../state",
    ] {
        let resp = common::kiosk_request(port, "GET", path, None, &[], &[]).await;
        assert_eq!(resp.status, 404, "{path} must be 404, body: {}", resp.body_str());
        assert!(resp.body_str().contains("not found"), "{path}: {}", resp.body_str());
    }
    // a whitelisted path with the WRONG method is a 404 too (not a 405)
    let resp = common::kiosk_request(
        port,
        "GET",
        "/api/models/m1/start",
        Some(KIOSK_TOKEN),
        &[],
        &[],
    )
    .await;
    assert_eq!(resp.status, 404);
}

#[tokio::test]
async fn relay_token_gates_the_whitelisted_paths() {
    let port = spawn_hub(test_config(0), lim(500, 5000, 1000, 5000, 8)).await;
    // no token -> 401 with the exact error body (plan §5.4)
    let resp = common::kiosk_request(port, "GET", "/api/kiosk/state", None, &[], &[]).await;
    assert_eq!(resp.status, 401);
    assert_eq!(
        resp.body_str(),
        r#"{"ok": false, "error": "relay token required"}"#
    );
    // wrong token -> 401
    let resp = common::kiosk_request(port, "GET", "/api/kiosk/state", Some("wrong"), &[], &[])
        .await;
    assert_eq!(resp.status, 401);
    // right token, tunnel down -> 503 "rig offline"
    let resp = common::kiosk_request(port, "GET", "/api/kiosk/state", Some(KIOSK_TOKEN), &[], &[])
        .await;
    assert_eq!(resp.status, 503, "body: {}", resp.body_str());
    assert_eq!(resp.body_str(), r#"{"ok": false, "error": "rig offline"}"#);
}

#[tokio::test]
async fn provisioning_is_exempt_from_the_token() {
    // POST /api/auth/provision carries its own credential (the code), so
    // the relay token is waived — with the tunnel down it must reach the
    // dispatch and answer 503, NOT 401 (plan §5.4)
    let port = spawn_hub(test_config(0), lim(500, 5000, 1000, 5000, 8)).await;
    let resp = common::kiosk_request(
        port,
        "POST",
        "/api/auth/provision",
        None,
        &[("content-type", "application/json")],
        br#"{"code": "ABCD1234"}"#,
    )
    .await;
    assert_eq!(resp.status, 503, "body: {}", resp.body_str());
    // the other whitelisted paths still require the token
    let resp = common::kiosk_request(port, "POST", "/api/power", None, &[], &[]).await;
    assert_eq!(resp.status, 401);
}

#[tokio::test]
async fn apk_is_relaid_without_a_token() {
    // the release APK download carries NO relay token (user decision
    // 2026-12-28: a phone on any network installs the kiosk without adb):
    // with the tunnel down the request must reach the dispatch (503 "rig
    // offline"), never 401 (token gate) and never 404 (whitelist)
    let port = spawn_hub(test_config(0), lim(500, 5000, 1000, 5000, 8)).await;
    let resp = common::kiosk_request(port, "GET", "/api/kiosk/apk", None, &[], &[]).await;
    assert_eq!(resp.status, 503, "body: {}", resp.body_str());
    assert_eq!(resp.body_str(), r#"{"ok": false, "error": "rig offline"}"#);

    // and with a connected fake rig the body streams straight back: the
    // normalized path arrives at the rig, the rig's bytes reach the phone
    let mut rig = FakeRig::connect(port, TUNNEL_TOKEN).await;
    let kiosk = tokio::spawn(async move {
        common::kiosk_request(port, "GET", "/api/kiosk/apk", None, &[], &[]).await
    });
    let frame = rig.recv_frame().await;
    let req = match frame {
        Frame::Req(req) => req,
        other => panic!("expected a req frame, got {other:?}"),
    };
    assert_eq!(req.method, "GET");
    assert_eq!(req.path, "/api/kiosk/apk");
    let body = b"PK-fake-apk-bytes".to_vec();
    rig.send_res(
        &req.id,
        200,
        vec![(
            "content-type".to_string(),
            "application/vnd.android.package-archive".to_string(),
        )],
        &body,
    )
    .await;
    let resp = kiosk.await.unwrap();
    assert_eq!(resp.status, 200, "body: {}", resp.body_str());
    assert_eq!(resp.body, body);
}

#[tokio::test]
async fn body_cap_answers_413() {
    // a small body cap for the test; the DECLARED length trips the check
    // before the body is read (plan §5.4 step 3)
    let mut config = test_config(0);
    config.max_body_bytes = 1024;
    let port = spawn_hub(config, lim(500, 5000, 1000, 5000, 8)).await;
    let resp = common::kiosk_request(
        port,
        "POST",
        "/api/models/m1/start",
        Some(KIOSK_TOKEN),
        &[],
        &vec![0u8; 2000],
    )
    .await;
    assert_eq!(resp.status, 413, "body: {}", resp.body_str());
    assert!(resp.body_str().contains("too large"), "body: {}", resp.body_str());
    // a body AT the cap passes the gate (the tunnel is down -> 503)
    let resp = common::kiosk_request(
        port,
        "POST",
        "/api/models/m1/start",
        Some(KIOSK_TOKEN),
        &[],
        &vec![0u8; 1024],
    )
    .await;
    assert_eq!(resp.status, 503, "body: {}", resp.body_str());
}

#[tokio::test]
async fn rate_limit_answers_429() {
    // a tiny per-minute window: the third request in the window is refused
    let mut config = test_config(0);
    config.rate_per_min = 2;
    let port = spawn_hub(config, lim(500, 5000, 1000, 5000, 8)).await;
    // the tunnel is down, so each allowed request answers 503 — the rate
    // limiter counts it either way (it runs BEFORE the dispatch)
    for i in 1..=2 {
        let resp =
            common::kiosk_request(port, "GET", "/api/kiosk/state", Some(KIOSK_TOKEN), &[], &[])
                .await;
        assert_eq!(resp.status, 503, "request {i}: {}", resp.body_str());
    }
    let resp = common::kiosk_request(port, "GET", "/api/kiosk/state", Some(KIOSK_TOKEN), &[], &[])
        .await;
    assert_eq!(resp.status, 429, "body: {}", resp.body_str());
    assert!(
        resp.body_str().contains("rate limit exceeded"),
        "body: {}",
        resp.body_str()
    );
}

#[tokio::test]
async fn rig_timeout_answers_504() {
    // the rig is connected but never answers; the injected response
    // timeout keeps this hermetic (production: 30 s)
    let port = spawn_hub(test_config(0), lim(500, 300, 1000, 5000, 8)).await;
    let mut rig = FakeRig::connect(port, TUNNEL_TOKEN).await;
    let resp = common::kiosk_request(port, "GET", "/api/kiosk/state", Some(KIOSK_TOKEN), &[], &[])
        .await;
    assert_eq!(resp.status, 504, "body: {}", resp.body_str());
    assert_eq!(resp.body_str(), r#"{"ok": false, "error": "rig timeout"}"#);
    // the rig did receive the request (it just did not answer in time)
    match rig.recv_frame().await {
        Frame::Req(_) => {}
        other => panic!("expected a req frame, got {other:?}"),
    }
}

#[tokio::test]
async fn request_headers_allowlist_and_normalized_path() {
    // only Cookie/Content-Type/Accept travel; X-Rigweb-Relay is stripped;
    // the trailing slash is normalized before the frame; peer_ip is the
    // real TCP peer (plan §5.4 step 5, D9)
    let port = spawn_hub(test_config(0), lim(500, 10_000, 1000, 10_000, 8)).await;
    let mut rig = FakeRig::connect(port, TUNNEL_TOKEN).await;

    let kiosk = tokio::spawn(async move {
        common::kiosk_request(
            port,
            "GET",
            "/api/kiosk/state/",
            Some(KIOSK_TOKEN),
            &[
                ("Cookie", "rigweb_session=abc123"),
                ("Accept", "application/json"),
                ("X-Forwarded-For", "1.2.3.4"),
                ("User-Agent", "rigweb-kiosk/1.0"),
            ],
            &[],
        )
        .await
    });
    let frame = rig.recv_frame().await;
    let req = match frame {
        Frame::Req(req) => req,
        other => panic!("expected a req frame, got {other:?}"),
    };
    assert_eq!(req.method, "GET");
    assert_eq!(req.path, "/api/kiosk/state", "the trailing slash must be gone");
    assert_eq!(req.query, "");
    assert_eq!(req.peer_ip, "127.0.0.1", "the TCP peer of the kiosk leg");
    assert!(req.body.is_empty());
    assert_eq!(
        req.headers.get("cookie").map(String::as_str),
        Some("rigweb_session=abc123")
    );
    assert_eq!(
        req.headers.get("accept").map(String::as_str),
        Some("application/json")
    );
    assert!(
        !req.headers.contains_key("x-rigweb-relay"),
        "the relay token must never travel: {:?}",
        req.headers
    );
    assert!(!req.headers.contains_key("x-forwarded-for"));
    assert!(!req.headers.contains_key("user-agent"));
    assert_eq!(req.headers.len(), 2, "only the allowlist travels");

    rig.send_res(
        &req.id,
        200,
        vec![("content-type".to_string(), "application/json".to_string())],
        b"{\"ok\":true}",
    )
    .await;
    let resp = kiosk.await.unwrap();
    assert_eq!(resp.status, 200);
    assert_eq!(resp.body, b"{\"ok\":true}");
}

#[tokio::test]
async fn response_headers_allowlist_and_status_passthrough() {
    // the rig's status passes through as-is; only Content-Type, a single
    // Set-Cookie and the APK download's Content-Disposition go out;
    // hop-by-hop and everything else is dropped; Content-Length is computed
    // from the body we write (plan §5.4 step 6)
    let port = spawn_hub(test_config(0), lim(500, 10_000, 1000, 10_000, 8)).await;
    let mut rig = FakeRig::connect(port, TUNNEL_TOKEN).await;

    let kiosk = tokio::spawn(async move {
        common::kiosk_request(
            port,
            "POST",
            "/api/models/m1/start",
            Some(KIOSK_TOKEN),
            &[("Cookie", "rigweb_session=abc123")],
            b"{}",
        )
        .await
    });
    let frame = rig.recv_frame().await;
    let req = match frame {
        Frame::Req(req) => req,
        other => panic!("expected a req frame, got {other:?}"),
    };
    // the request body travelled base64-encoded in the frame and the cookie
    // with it (the rig side decodes it before answering)
    assert_eq!(
        rig_web_hub::protocol::decode_body(&req.body).unwrap(),
        b"{}".to_vec()
    );
    assert_eq!(
        req.headers.get("cookie").map(String::as_str),
        Some("rigweb_session=abc123")
    );

    rig.send_res(
        &req.id,
        418,
        vec![
            ("content-type".to_string(), "text/plain".to_string()),
            (
                "set-cookie".to_string(),
                "rigweb_session=xyz; Path=/; HttpOnly".to_string(),
            ),
            (
                "content-disposition".to_string(),
                "attachment; filename=\"rig-web-kiosk-0.8.5.apk\"".to_string(),
            ),
            // everything below must NOT reach the kiosk
            ("connection".to_string(), "keep-alive".to_string()),
            ("keep-alive".to_string(), "timeout=5".to_string()),
            ("transfer-encoding".to_string(), "chunked".to_string()),
            ("proxy-connection".to_string(), "keep-alive".to_string()),
            ("te".to_string(), "trailers".to_string()),
            ("trailer".to_string(), "x".to_string()),
            ("upgrade".to_string(), "websocket".to_string()),
            ("x-custom".to_string(), "leak".to_string()),
        ],
        b"tea",
    )
    .await;

    let resp: KioskResponse = kiosk.await.unwrap();
    assert_eq!(resp.status, 418, "the rig status passes through as-is");
    assert_eq!(resp.header("content-type"), Some("text/plain"));
    assert_eq!(
        resp.header("set-cookie"),
        Some("rigweb_session=xyz; Path=/; HttpOnly")
    );
    // the APK download name rides through (user decision 2026-12-28)
    assert_eq!(
        resp.header("content-disposition"),
        Some("attachment; filename=\"rig-web-kiosk-0.8.5.apk\"")
    );
    // OUR Connection: close — not the rig's keep-alive
    assert_eq!(resp.header("connection"), Some("close"));
    assert_eq!(resp.header("content-length"), Some("3"));
    assert_eq!(resp.body, b"tea");
    for dropped in [
        "keep-alive",
        "transfer-encoding",
        "proxy-connection",
        "te",
        "trailer",
        "upgrade",
        "x-custom",
    ] {
        assert!(
            resp.header(dropped).is_none(),
            "{dropped} must be dropped, headers: {:?}",
            resp.headers
        );
    }
}

#[tokio::test]
async fn bad_base64_in_res_answers_502_rig_error() {
    // a res frame whose body is not base64: 502 "rig error", the tunnel
    // survives (plan §5.3)
    let port = spawn_hub(test_config(0), lim(500, 5000, 1000, 5000, 8)).await;
    let mut rig = FakeRig::connect(port, TUNNEL_TOKEN).await;

    let kiosk1 = tokio::spawn(async move {
        common::kiosk_request(port, "GET", "/api/kiosk/state", Some(KIOSK_TOKEN), &[], &[])
            .await
    });
    let frame = rig.recv_frame().await;
    let req = match frame {
        Frame::Req(req) => req,
        other => panic!("expected a req frame, got {other:?}"),
    };
    // hand-build a res frame with an invalid base64 body
    let bad = format!(
        r#"{{"t":"res","id":"{}","status":200,"headers":{{}},"body":"not base64!!"}}"#,
        req.id
    );
    rig.send_text(&bad).await;
    let resp1 = kiosk1.await.unwrap();
    assert_eq!(resp1.status, 502, "body: {}", resp1.body_str());
    assert!(resp1.body_str().contains("rig error"), "body: {}", resp1.body_str());

    // the tunnel survives
    let kiosk2 = tokio::spawn(async move {
        common::kiosk_request(port, "GET", "/api/kiosk/state", Some(KIOSK_TOKEN), &[], &[])
            .await
    });
    let frame = rig.recv_frame().await;
    match frame {
        Frame::Req(req) => {
            rig.send_res(&req.id, 200, vec![], b"ok").await;
        }
        other => panic!("expected a req on the surviving tunnel, got {other:?}"),
    }
    assert_eq!(kiosk2.await.unwrap().status, 200);
}
