//! Tunnel-leg integration tests (plan §9.2): hello rules, the 4401/4409
//! close codes, replacement with in-flight 503, the frame caps, keepalive,
//! the stale timeout and the concurrency cap. The hub runs in-process with
//! injected limits — no test waits the real 5/30/20/60 second timeouts.

mod common;

use futures_util::{SinkExt, StreamExt};
use common::{lim, spawn_hub, test_config, FakeRig, KioskResponse, TUNNEL_TOKEN};
use rig_web_hub::protocol::{Frame, ReqFrame};
use std::time::{Duration, Instant};
use tungstenite::protocol::frame::coding::CloseCode;
use tungstenite::Message;

#[tokio::test]
async fn wrong_token_closes_4401() {
    let port = spawn_hub(test_config(0), lim(500, 5000, 1000, 5000, 8)).await;
    let mut ws = common::tunnel_connect_raw(port).await;
    let hello = rig_web_hub::protocol::HelloFrame {
        t: "hello".to_string(),
        token: "wrong-token".to_string(),
    };
    ws.send(Message::Text(rig_web_hub::protocol::to_text(&hello)))
        .await
        .unwrap();
    match ws.next().await {
        Some(Ok(Message::Close(Some(frame)))) => {
            assert_eq!(frame.code, CloseCode::from(4401));
        }
        other => panic!("expected close 4401, got {other:?}"),
    }
}

#[tokio::test]
async fn hello_must_be_the_first_frame() {
    let port = spawn_hub(test_config(0), lim(500, 5000, 1000, 5000, 8)).await;
    // a req frame before hello — the rig never sends req
    let mut ws = common::tunnel_connect_raw(port).await;
    let req = r#"{"t":"req","id":"x","method":"GET","path":"/api/models","query":"","peer_ip":"127.0.0.1","headers":{},"body":""}"#;
    ws.send(Message::Text(req.to_string())).await.unwrap();
    match ws.next().await {
        Some(Ok(Message::Close(Some(frame)))) => {
            assert_eq!(frame.code, CloseCode::from(4400));
        }
        other => panic!("expected close 4400, got {other:?}"),
    }
    // non-JSON first frame — also a close
    let mut ws = common::tunnel_connect_raw(port).await;
    ws.send(Message::Text("not json at all".to_string())).await.unwrap();
    match ws.next().await {
        Some(Ok(Message::Close(Some(frame)))) => {
            assert_eq!(frame.code, CloseCode::from(4400));
        }
        other => panic!("expected close 4400 for non-JSON, got {other:?}"),
    }
}

#[tokio::test]
async fn missing_hello_times_out() {
    // the injected hello timeout keeps this hermetic (production: 5 s)
    let port = spawn_hub(test_config(0), lim(300, 5000, 1000, 5000, 8)).await;
    let mut ws = common::tunnel_connect_raw(port).await;
    // send nothing — the hub must close after hello_timeout
    match tokio::time::timeout(Duration::from_secs(5), ws.next()).await {
        Ok(Some(Ok(Message::Close(Some(frame))))) => {
            assert_eq!(frame.code, CloseCode::from(4400));
        }
        other => panic!("expected a close after the hello timeout, got {other:?}"),
    }
}

#[tokio::test]
async fn second_tunnel_replaces_the_first() {
    // a generous response timeout: the in-flight request must still be
    // pending when the replacement lands
    let port = spawn_hub(test_config(0), lim(500, 10_000, 1000, 10_000, 8)).await;
    let mut rig_a = FakeRig::connect(port, TUNNEL_TOKEN).await;

    // kiosk request 1 goes in-flight on rig A (the rig never answers)
    let kiosk1 = tokio::spawn(async move {
        common::kiosk_request(port, "GET", "/api/kiosk/state", Some(common::KIOSK_TOKEN), &[], &[])
            .await
    });
    // synchronize: the req reached rig A
    let frame = rig_a.recv_frame().await;
    match frame {
        Frame::Req(_) => {}
        other => panic!("expected a req frame, got {other:?}"),
    }

    // rig B connects with the same token — it takes the slot
    let mut rig_b = FakeRig::connect(port, TUNNEL_TOKEN).await;
    // rig A must be closed with 4409 "replaced"
    rig_a.expect_close_code(4409).await;

    // the in-flight request on the dead tunnel: 503 "rig offline"
    let resp1: KioskResponse = kiosk1.await.unwrap();
    assert_eq!(resp1.status, 503, "body: {}", resp1.body_str());
    assert!(resp1.body_str().contains("rig offline"), "body: {}", resp1.body_str());

    // a new request now travels through rig B
    let kiosk2 = tokio::spawn(async move {
        common::kiosk_request(port, "GET", "/api/kiosk/state", Some(common::KIOSK_TOKEN), &[], &[])
            .await
    });
    let frame = rig_b.recv_frame().await;
    match frame {
        Frame::Req(req) => {
            assert_eq!(req.path, "/api/kiosk/state");
            rig_b
                .send_res(&req.id, 200, vec![("content-type".into(), "application/json".into())], b"{\"ok\":true}")
                .await;
        }
        other => panic!("expected a req on rig B, got {other:?}"),
    }
    let resp2 = kiosk2.await.unwrap();
    assert_eq!(resp2.status, 200);
}

#[tokio::test]
async fn oversized_res_body_answers_502_and_the_tunnel_survives() {
    // MAX_RESPONSE_MB=2 -> the decoded cap is 2 MiB; the frame cap is
    // 2*1024*1024*4/3 + 64 KiB = 2,861,738 bytes. A 2,120,000-byte body
    // base64-encodes to ~2,826,668 chars — over the decoded cap, inside
    // the frame cap (plan §5.3: 502 "response too large", NO teardown).
    let port = spawn_hub(test_config(0), lim(500, 5000, 1000, 5000, 8)).await;
    let mut rig = FakeRig::connect(port, TUNNEL_TOKEN).await;

    let kiosk1 = tokio::spawn(async move {
        common::kiosk_request(port, "GET", "/api/kiosk/history", Some(common::KIOSK_TOKEN), &[], &[])
            .await
    });
    let frame = rig.recv_frame().await;
    let ReqFrame { id, .. } = match frame {
        Frame::Req(req) => req,
        other => panic!("expected a req frame, got {other:?}"),
    };
    let body = vec![7u8; 2_120_000];
    rig.send_res(&id, 200, vec![], &body).await;
    let resp1 = kiosk1.await.unwrap();
    assert_eq!(resp1.status, 502, "body: {}", resp1.body_str());
    assert!(
        resp1.body_str().contains("response too large"),
        "body: {}",
        resp1.body_str()
    );

    // the tunnel SURVIVES: the next request works
    let kiosk2 = tokio::spawn(async move {
        common::kiosk_request(port, "GET", "/api/kiosk/state", Some(common::KIOSK_TOKEN), &[], &[])
            .await
    });
    let frame = rig.recv_frame().await;
    match frame {
        Frame::Req(req) => {
            rig.send_res(&req.id, 200, vec![], b"still alive").await;
        }
        other => panic!("expected a req on the surviving tunnel, got {other:?}"),
    }
    let resp2 = kiosk2.await.unwrap();
    assert_eq!(resp2.status, 200);
    assert_eq!(resp2.body, b"still alive");
}

#[tokio::test]
async fn frame_over_the_cap_breaks_the_tunnel() {
    // a res frame larger than the configured frame cap tears the tunnel
    // down (tungstenite MessageTooBig): the in-flight request gets 503 and
    // the rig sees the connection die (plan §5.3: tunnel break -> 503).
    let port = spawn_hub(test_config(0), lim(500, 10_000, 1000, 10_000, 8)).await;
    let mut rig = FakeRig::connect(port, TUNNEL_TOKEN).await;

    let kiosk1 = tokio::spawn(async move {
        common::kiosk_request(port, "GET", "/api/kiosk/history", Some(common::KIOSK_TOKEN), &[], &[])
            .await
    });
    let frame = rig.recv_frame().await;
    let ReqFrame { id, .. } = match frame {
        Frame::Req(req) => req,
        other => panic!("expected a req frame, got {other:?}"),
    };
    // 2,300,000 bytes -> base64 ~3,066,668 chars > the 2,861,738 cap
    let body = vec![9u8; 2_300_000];
    rig.send_res(&id, 200, vec![], &body).await;

    // the in-flight dispatch must answer 503 (the tunnel is gone)
    let resp = kiosk1.await.unwrap();
    assert_eq!(resp.status, 503, "body: {}", resp.body_str());
    assert!(resp.body_str().contains("rig offline"), "body: {}", resp.body_str());

    // and the tunnel is dead: the rig's next read errors or hits EOF
    // (the hub drops on a read error without a close frame)
    match tokio::time::timeout(Duration::from_secs(5), rig.ws.next()).await {
        Ok(Some(Err(_))) | Ok(None) | Err(_) => {}
        Ok(Some(Ok(Message::Close(_)))) => {}
        Ok(Some(Ok(other))) => panic!("expected the tunnel to be dead, got {other:?}"),
    }
}

#[tokio::test]
async fn res_over_one_mib_passes_with_the_configured_cap() {
    // the Python rig client's default incoming limit is 1 MiB; a 1.5 MiB
    // body must travel when both sides configure the plan's cap (plan
    // §5.3): 1.5 MiB < the 2 MiB decoded cap, its base64 fits the frame.
    let port = spawn_hub(test_config(0), lim(500, 10_000, 1000, 10_000, 8)).await;
    let mut rig = FakeRig::connect(port, TUNNEL_TOKEN).await;

    let kiosk1 = tokio::spawn(async move {
        common::kiosk_request(port, "GET", "/api/kiosk/history", Some(common::KIOSK_TOKEN), &[], &[])
            .await
    });
    let frame = rig.recv_frame().await;
    let ReqFrame { id, .. } = match frame {
        Frame::Req(req) => req,
        other => panic!("expected a req frame, got {other:?}"),
    };
    let body = vec![3u8; 1_572_864]; // 1.5 MiB
    rig.send_res(&id, 200, vec![("content-type".into(), "application/json".into())], &body)
        .await;
    let resp = kiosk1.await.unwrap();
    assert_eq!(resp.status, 200);
    assert_eq!(resp.body.len(), body.len());
    assert!(resp.body.iter().all(|b| *b == 3));
}

#[tokio::test]
async fn keepalive_ping_reaches_the_rig() {
    // a short ping interval (production: 20 s) proves the keepalive loop
    // runs and its Ping frames reach the rig
    let port = spawn_hub(test_config(0), lim(500, 5000, 100, 10_000, 8)).await;
    let mut rig = FakeRig::connect(port, TUNNEL_TOKEN).await;
    let deadline = Instant::now() + Duration::from_secs(5);
    loop {
        let remaining = deadline.saturating_duration_since(Instant::now());
        let msg = tokio::time::timeout(remaining, rig.ws.next())
            .await
            .expect("no Ping within 5 s — the keepalive loop is not running")
            .expect("tunnel read error while waiting for a Ping");
        match msg {
            Ok(Message::Ping(_)) => break,
            Ok(Message::Pong(_)) | Ok(Message::Text(_)) | Ok(Message::Close(_)) => continue,
            Ok(_) => continue,
            Err(e) => panic!("tunnel read error: {e}"),
        }
    }
    // answer the Ping with a Pong: the hub must accept it (staleness reset)
    rig.ws.send(Message::Pong(Vec::new())).await.unwrap();
    // the tunnel is still usable afterwards
    let kiosk1 = tokio::spawn(async move {
        common::kiosk_request(port, "GET", "/api/kiosk/state", Some(common::KIOSK_TOKEN), &[], &[])
            .await
    });
    let frame = rig.recv_frame().await;
    match frame {
        Frame::Req(req) => {
            rig.send_res(&req.id, 200, vec![], b"alive").await;
        }
        other => panic!("expected a req after the Pong, got {other:?}"),
    }
    assert_eq!(kiosk1.await.unwrap().status, 200);
}

#[tokio::test]
async fn concurrency_cap_answers_429() {
    // max_concurrent=2: two unanswered requests fill the tunnel, the third
    // gets 429 "too many concurrent requests" without touching the rig
    let port = spawn_hub(test_config(0), lim(500, 10_000, 1000, 10_000, 2)).await;
    let mut rig = FakeRig::connect(port, TUNNEL_TOKEN).await;

    let k1 = tokio::spawn(async move {
        common::kiosk_request(port, "GET", "/api/kiosk/state", Some(common::KIOSK_TOKEN), &[], &[])
            .await
    });
    let f1 = rig.recv_frame().await;
    let k2 = tokio::spawn(async move {
        common::kiosk_request(port, "GET", "/api/kiosk/state", Some(common::KIOSK_TOKEN), &[], &[])
            .await
    });
    let f2 = rig.recv_frame().await;
    let (id1, id2) = match (f1, f2) {
        (Frame::Req(a), Frame::Req(b)) => (a.id, b.id),
        other => panic!("expected two req frames, got {other:?}"),
    };

    // the third request: the cap is full
    let resp3 =
        common::kiosk_request(port, "GET", "/api/kiosk/state", Some(common::KIOSK_TOKEN), &[], &[])
            .await;
    assert_eq!(resp3.status, 429, "body: {}", resp3.body_str());
    assert!(
        resp3.body_str().contains("too many concurrent requests"),
        "body: {}",
        resp3.body_str()
    );

    // free one slot — the next request dispatches again
    rig.send_res(&id1, 200, vec![], b"one").await;
    assert_eq!(k1.await.unwrap().status, 200);
    let k4 = tokio::spawn(async move {
        common::kiosk_request(port, "GET", "/api/kiosk/state", Some(common::KIOSK_TOKEN), &[], &[])
            .await
    });
    let f4 = rig.recv_frame().await;
    match f4 {
        Frame::Req(req) => {
            assert_ne!(req.id, id2);
            rig.send_res(&req.id, 200, vec![], b"four").await;
        }
        other => panic!("expected a req after freeing a slot, got {other:?}"),
    }
    assert_eq!(k4.await.unwrap().status, 200);
    // clean up the still-pending second request
    rig.send_res(&id2, 200, vec![], b"two").await;
    assert_eq!(k2.await.unwrap().status, 200);
}

#[tokio::test]
async fn silent_rig_is_closed_by_the_stale_timeout_and_drains_503() {
    // The rig connects, says hello and then never sends a single frame.
    // The stale watchdog must reap it: every write path is bounded
    // (RIG_WRITE_TIMEOUT), so the connection loop stays alive and polls
    // the stale sleep. Also closes the stale-timeout coverage gap (H9).
    //
    // The keepalive ping is scheduled OUTSIDE the test window (60 s vs the
    // 3 s stale limit) on purpose: a tungstenite rig answers delivered
    // Pings automatically (the reply is flushed on the next read), and
    // answering a keepalive is proof of life BY DESIGN — the hub resets
    // the stale deadline on any incoming frame. The zombie case stale
    // exists for is a peer that sends NOTHING, not even keepalive replies.
    // The injected limits keep the whole test hermetic (production: 60 s).
    let port = spawn_hub(test_config(0), lim(500, 10_000, 60_000, 3000, 2)).await;
    let mut rig = FakeRig::connect(port, TUNNEL_TOKEN).await;

    // fill the concurrency window: two requests go in-flight and the rig
    // never answers them
    let k1 = tokio::spawn(async move {
        common::kiosk_request(port, "GET", "/api/kiosk/state", Some(common::KIOSK_TOKEN), &[], &[])
            .await
    });
    let k2 = tokio::spawn(async move {
        common::kiosk_request(port, "GET", "/api/kiosk/state", Some(common::KIOSK_TOKEN), &[], &[])
            .await
    });
    // synchronize: both req frames reached the rig before the stale fire
    for _ in 0..2 {
        let frame = tokio::time::timeout(Duration::from_secs(2), rig.recv_frame())
            .await
            .expect("no req frame within 2 s — the dispatch never reached the rig");
        assert!(matches!(frame, Frame::Req(_)), "expected a req frame, got {frame:?}");
    }

    // the stale watchdog reaps the silent tunnel: close 4400. The guard
    // turns a regression (a stalled connection loop) into a failure, not a
    // hang; the response timeout is 10 s, so a dead watchdog would also
    // surface as 504s instead of the drained 503s below.
    tokio::time::timeout(Duration::from_secs(10), rig.expect_close_code(4400))
        .await
        .expect("the hub never closed the silent tunnel with 4400 — the stale watchdog is dead");

    // the drained in-flight dispatches: 503 "rig offline" (not 504 — the
    // tunnel died before their response timeout)
    let resp1 = k1.await.unwrap();
    let resp2 = k2.await.unwrap();
    assert_eq!(resp1.status, 503, "body: {}", resp1.body_str());
    assert!(
        resp1.body_str().contains("rig offline"),
        "body: {}",
        resp1.body_str()
    );
    assert_eq!(resp2.status, 503, "body: {}", resp2.body_str());
    assert!(
        resp2.body_str().contains("rig offline"),
        "body: {}",
        resp2.body_str()
    );
}
