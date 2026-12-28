//! The kiosk-leg path whitelist and the path normalization rules (plan D3).
//!
//! Pure functions only — no I/O, no state. The rig-side duplicate in
//! `server/relay.py` implements the SAME table and the SAME normalization
//! order; the parity fixture `hub/whitelist.json` pins both (its Rust half
//! lives in the unit tests below). The fixture is a TEST asset only: the
//! runtime never reads it, the table below is the single source.
//!
//! Normalization order (fixed by the plan review, identical on both sides):
//! 1. the RAW path is rejected when it carries percent-encoded slashes
//!    (`%2F`/`%2f`, `%5C`), NUL (`%00`) or any other percent-encoded control
//!    byte (`%0a`, ...) — control characters are refused even in raw form;
//! 2. one round of percent-decoding (an invalid `%` escape is a refusal);
//! 3. the DECODED path is rejected on `..` segments, `//`, `;` parameters
//!    and control/non-ASCII bytes (double encoding `%252F` survives this
//!    step as the literal text `%2F` and then simply misses the exact
//!    match below — that miss IS the refusal);
//! 4. a trailing slash is not significant — strip it (except for the root);
//! 5. exact match of method+path, case sensitive.

/// One relay entry of the whitelist (plan D3 table).
pub struct Entry {
    pub method: &'static str,
    /// A path pattern; `{id}` stands for exactly ONE non-empty segment.
    pub pattern: &'static str,
    /// `false` — the entry is served without the relay token: provisioning
    /// (the code in the request body IS the credential) and the release APK
    /// (a deliberately public artifact — the rig serves the same GET openly
    /// on the LAN, so the missing token leaks nothing).
    pub token_required: bool,
}

/// The whitelist table — byte-identical to the `entries` array of
/// `hub/whitelist.json` (pinned by the unit tests below).
pub const ENTRIES: &[Entry] = &[
    Entry { method: "GET",  pattern: "/api/kiosk/state",       token_required: true },
    Entry { method: "GET",  pattern: "/api/kiosk/history",     token_required: true },
    Entry { method: "GET",  pattern: "/api/stats",             token_required: true },
    Entry { method: "GET",  pattern: "/api/models",            token_required: true },
    Entry { method: "POST", pattern: "/api/models/{id}/start", token_required: true },
    Entry { method: "POST", pattern: "/api/models/{id}/stop",  token_required: true },
    Entry { method: "POST", pattern: "/api/power",             token_required: true },
    Entry { method: "POST", pattern: "/api/auth/login",        token_required: true },
    Entry { method: "POST", pattern: "/api/auth/provision",    token_required: false },
    // the release APK through the hub (user decision 2026-12-28: «гнать
    // через хаб»): a phone on any network downloads the staged kiosk APK
    // without adb and without a relay token. The response cap (8 MB by
    // default) bounds what flows; the current APK is ~1.2 MB.
    Entry { method: "GET",  pattern: "/api/kiosk/apk",          token_required: false },
    // the self-update manifest through the hub (user decision
    // 2026-12-28, second round): a hub-mode kiosk polls the version at
    // the hub origin — without this row the update check answers 404
    // through the hub and only works on the LAN. The manifest is public
    // information (the rig serves the same GET openly), no token.
    Entry { method: "GET",  pattern: "/api/kiosk/version",       token_required: false },
];

/// Local endpoints: served by the hub itself, never relayed, never need the
/// relay token. Byte-identical to the `local` array of the fixture.
pub const LOCAL: &[(&str, &str)] = &[("GET", "/healthz"), ("GET", "/ca")];

/// What the kiosk leg must do with a request (the fixture's `expect` values).
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Decision {
    /// Relay through the tunnel with the relay token required.
    Relay { normalized: String },
    /// Relay through the tunnel WITHOUT the relay token (provisioning).
    RelayNoToken { normalized: String },
    /// Serve locally (`/healthz`, `/ca`).
    Local,
    /// Not whitelisted — answer 404.
    NotFound,
}

impl Decision {
    /// The normalized path to forward to the rig (the rig must NOT answer
    /// with a 307 to itself, so the normalized form travels, plan D3 step 4).
    pub fn normalized_path(&self) -> Option<&str> {
        match self {
            Decision::Relay { normalized } | Decision::RelayNoToken { normalized } => {
                Some(normalized)
            }
            Decision::Local | Decision::NotFound => None,
        }
    }

    /// Whether the relay token (`X-Rigweb-Relay`) is required.
    pub fn token_required(&self) -> bool {
        matches!(self, Decision::Relay { .. })
    }
}

fn hex_value(b: u8) -> Option<u8> {
    match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        b'A'..=b'F' => Some(b - b'A' + 10),
        _ => None,
    }
}

/// Step 1: scan the RAW path for percent escapes that must be refused even
/// before decoding: encoded slashes/backslashes and control bytes (`%00`,
/// `%0a`, ...). An invalid escape here is NOT a refusal yet — step 2 owns
/// decode errors.
fn raw_path_refused(raw: &str) -> bool {
    let bytes = raw.as_bytes();
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%' {
            if i + 2 < bytes.len() {
                if let (Some(h), Some(l)) = (hex_value(bytes[i + 1]), hex_value(bytes[i + 2])) {
                    let decoded = h * 16 + l;
                    // encoded slash / backslash / any control byte / DEL
                    if decoded == b'/' || decoded == b'\\' || decoded < 0x20 || decoded == 0x7F {
                        return true;
                    }
                }
            }
            i += 3;
            continue;
        }
        i += 1;
    }
    false
}

/// Step 2: one round of percent-decoding. Returns None on an invalid escape
/// (a lone `%`, `%zz`, a truncated tail) — the caller refuses the path.
fn percent_decode(raw: &str) -> Option<Vec<u8>> {
    let bytes = raw.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%' {
            if i + 2 >= bytes.len() {
                return None;
            }
            let h = hex_value(bytes[i + 1])?;
            let l = hex_value(bytes[i + 2])?;
            out.push(h * 16 + l);
            i += 3;
        } else {
            out.push(bytes[i]);
            i += 1;
        }
    }
    Some(out)
}

/// Step 3: refuse `..` segments, `//`, `;` parameters and control/non-ASCII
/// bytes in the DECODED path. Returns the path as a String on success.
fn decoded_path_refused_or_invalid(decoded: &[u8]) -> Option<String> {
    // control / DEL / non-ASCII bytes
    for &b in decoded {
        if b < 0x20 || b == 0x7F || b > 0x7F {
            return None;
        }
    }
    let path = String::from_utf8(decoded.to_vec()).ok()?;
    if path.contains("//") || path.contains(';') {
        return None;
    }
    // `..` as a whole segment (a segment named exactly "..")
    for segment in path.split('/') {
        if segment == ".." {
            return None;
        }
    }
    Some(path)
}

/// Steps 1–4: normalize a raw request path. None = refuse (the caller
/// answers 404); the Ok value is the canonical path forwarded to the rig.
pub fn normalize_path(raw: &str) -> Option<String> {
    if !raw.starts_with('/') {
        return None;
    }
    if raw_path_refused(raw) {
        return None;
    }
    let decoded = percent_decode(raw)?;
    let path = decoded_path_refused_or_invalid(&decoded)?;
    // step 4: a trailing slash is not significant (the root keeps its slash)
    let normalized = if path.len() > 1 && path.ends_with('/') {
        path.trim_end_matches('/').to_string()
    } else {
        path
    };
    Some(normalized)
}

/// Match one path against one pattern: exact, or `{id}` standing for exactly
/// one non-empty segment. Case sensitive (plan D3 step 5).
fn pattern_matches(pattern: &str, path: &str) -> bool {
    if !pattern.contains('{') {
        return pattern == path;
    }
    let mut pat = pattern.split('/');
    let mut pth = path.split('/');
    loop {
        match (pat.next(), pth.next()) {
            (None, None) => return true,
            (Some(p), Some(q)) => {
                if p == "{id}" {
                    if q.is_empty() {
                        return false;
                    }
                    continue;
                }
                if p != q {
                    return false;
                }
            }
            // one side ran out of segments
            _ => return false,
        }
    }
}

/// Classify a request: whitelist decision + the normalized path to forward.
/// `method` is compared as given (HTTP methods arrive upper case from every
/// real client; the comparison itself is exact, plan D3 step 5).
pub fn classify(method: &str, raw_path: &str) -> Decision {
    let normalized = match normalize_path(raw_path) {
        Some(p) => p,
        None => return Decision::NotFound,
    };
    for (local_method, local_path) in LOCAL {
        if method == *local_method && normalized == *local_path {
            return Decision::Local;
        }
    }
    for entry in ENTRIES {
        if method == entry.method && pattern_matches(entry.pattern, &normalized) {
            if entry.token_required {
                return Decision::Relay { normalized };
            }
            return Decision::RelayNoToken { normalized };
        }
    }
    Decision::NotFound
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde::Deserialize;
    use std::fs;
    use std::path::PathBuf;

    /// The parity fixture — the same file `server/tests/test_qa14_relay.py`
    /// reads on the rig side. Format is frozen.
    #[derive(Deserialize)]
    struct Fixture {
        entries: Vec<FixtureEntry>,
        local: Vec<FixtureLocal>,
        vectors: Vec<FixtureVector>,
    }

    #[derive(Deserialize)]
    struct FixtureEntry {
        method: String,
        path: String,
        token: bool,
    }

    #[derive(Deserialize)]
    struct FixtureLocal {
        method: String,
        path: String,
    }

    #[derive(Deserialize)]
    struct FixtureVector {
        method: String,
        path: String,
        expect: String,
        /// Present only where the fixture carries it (the trailing-slash
        /// vector); None elsewhere.
        #[serde(default)]
        normalized: Option<Option<String>>,
    }

    fn fixture() -> Fixture {
        let path = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("whitelist.json");
        let text = fs::read_to_string(&path).expect("whitelist.json must exist");
        serde_json::from_str(&text).expect("whitelist.json must be valid")
    }

    #[test]
    fn table_matches_fixture_entries() {
        let fx = fixture();
        assert_eq!(
            fx.entries.len(),
            ENTRIES.len(),
            "the fixture must carry exactly the runtime table size"
        );
        for (fx_entry, entry) in fx.entries.iter().zip(ENTRIES) {
            assert_eq!(fx_entry.method, entry.method, "method mismatch");
            assert_eq!(fx_entry.path, entry.pattern, "path mismatch");
            assert_eq!(
                fx_entry.token, entry.token_required,
                "token flag mismatch for {}",
                entry.pattern
            );
        }
    }

    #[test]
    fn local_matches_fixture() {
        let fx = fixture();
        assert_eq!(fx.local.len(), LOCAL.len());
        for (fx_local, (method, path)) in fx.local.iter().zip(LOCAL) {
            assert_eq!(&fx_local.method, method);
            assert_eq!(&fx_local.path, path);
        }
    }

    #[test]
    fn all_fixture_vectors() {
        let fx = fixture();
        assert_eq!(fx.vectors.len(), 22, "the fixture must carry 22 vectors");
        for vector in &fx.vectors {
            let decision = classify(&vector.method, &vector.path);
            match vector.expect.as_str() {
                "relay" => {
                    assert!(
                        matches!(decision, Decision::Relay { .. }),
                        "{} {} must be relay, got {:?}",
                        vector.method,
                        vector.path,
                        decision
                    );
                }
                "relay-no-token" => {
                    assert!(
                        matches!(decision, Decision::RelayNoToken { .. }),
                        "{} {} must be relay-no-token, got {:?}",
                        vector.method,
                        vector.path,
                        decision
                    );
                }
                "local" => assert_eq!(
                    decision,
                    Decision::Local,
                    "{} {} must be local",
                    vector.method,
                    vector.path
                ),
                "404" => assert_eq!(
                    decision,
                    Decision::NotFound,
                    "{} {} must be 404",
                    vector.method,
                    vector.path
                ),
                other => panic!("unknown expect value {other:?} in fixture"),
            }
            // the normalized form the hub would forward (when the fixture
            // pins it, check it exactly)
            if let Some(expected) = vector.normalized.as_ref().and_then(|o| o.as_ref()) {
                assert_eq!(
                    decision.normalized_path(),
                    Some(expected.as_str()),
                    "normalized path mismatch for {}",
                    vector.path
                );
            }
            // every relay decision must carry a normalized path
            if matches!(decision, Decision::Relay { .. } | Decision::RelayNoToken { .. }) {
                assert!(decision.normalized_path().is_some());
            }
        }
    }

    #[test]
    fn excluded_paths_are_404() {
        // deliberately excluded from the whitelist (plan D3)
        for path in [
            "/api/state",
            "/ws/log",
            "/api/tls/ca",
            "/api/settings",
        ] {
            assert_eq!(
                classify("GET", path),
                Decision::NotFound,
                "{path} must not be relayed"
            );
        }
    }

    #[test]
    fn apk_is_relaid_without_a_token() {
        // the phone has no relay token and cannot send one: the APK entry
        // must classify as relay-no-token (user decision 2026-12-28); the
        // version manifest rides along (user decision 2026-12-28, second
        // round) — without it a hub-mode kiosk's update check would
        // answer 404 through the hub
        assert_eq!(
            classify("GET", "/api/kiosk/apk"),
            Decision::RelayNoToken {
                normalized: "/api/kiosk/apk".to_string()
            }
        );
        assert_eq!(
            classify("GET", "/api/kiosk/version"),
            Decision::RelayNoToken {
                normalized: "/api/kiosk/version".to_string()
            }
        );
        // POST is not the download method
        assert_eq!(
            classify("POST", "/api/kiosk/apk"),
            Decision::NotFound
        );
    }

    #[test]
    fn method_must_match_exactly() {
        // /api/models/x/start — POST only, a GET is a 404 (not a 405)
        assert_eq!(classify("GET", "/api/models/m1/start"), Decision::NotFound);
        assert!(matches!(
            classify("POST", "/api/models/m1/start"),
            Decision::Relay { .. }
        ));
        // case sensitive on both sides
        assert_eq!(classify("get", "/api/models"), Decision::NotFound);
        assert_eq!(classify("GET", "/API/MODELS"), Decision::NotFound);
    }

    #[test]
    fn id_segment_is_one_non_empty_segment() {
        assert!(matches!(
            classify("POST", "/api/models/abc-123/start"),
            Decision::Relay { .. }
        ));
        // empty segment — refused by normalization (`//`)
        assert_eq!(classify("POST", "/api/models//start"), Decision::NotFound);
        // two segments where {id} stands — no match
        assert_eq!(classify("POST", "/api/models/a/b/start"), Decision::NotFound);
        // the literal {id} text IS a non-empty segment: the placeholder matches
        // it exactly like a regex [^/]+ would (parity with the rig-side
        // matcher; harmless — the rig answers 404 for an unknown model id)
        assert!(matches!(
            classify("POST", "/api/models/{id}/start"),
            Decision::Relay { .. }
        ));
    }

    #[test]
    fn normalization_details() {
        // trailing slash normalized, root untouched
        assert_eq!(normalize_path("/api/kiosk/state/").as_deref(), Some("/api/kiosk/state"));
        assert_eq!(normalize_path("/").as_deref(), Some("/"));
        // double trailing slash — refused earlier by the `//` rule
        assert_eq!(normalize_path("/api/kiosk/state//"), None);
        // encoded slash refused in the RAW form
        assert_eq!(normalize_path("/api/kiosk/%2Fstate"), None);
        assert_eq!(normalize_path("/api/kiosk/%2fstate"), None);
        // NUL and control escapes refused in the RAW form
        assert_eq!(normalize_path("/api/kiosk/state%00"), None);
        assert_eq!(normalize_path("/api/kiosk/state%0A"), None);
        // backslash escape refused
        assert_eq!(normalize_path("/api/kiosk%5Cstate"), None);
        // single decode only: %252F survives decoding as the text %2F and
        // then misses the exact match (404), it never becomes a real slash
        assert_eq!(
            normalize_path("/api/kiosk/%252Fstate").as_deref(),
            Some("/api/kiosk/%252Fstate".replace("%252F", "%2F").as_str())
        );
        // invalid escapes are refused
        assert_eq!(normalize_path("/api/kiosk/%zz"), None);
        assert_eq!(normalize_path("/api/kiosk/%2"), None);
        assert_eq!(normalize_path("/api/kiosk/%"), None);
        // decoded control bytes / non-ASCII refused
        assert_eq!(normalize_path("/api/kiosk/%00state"), None);
        assert_eq!(normalize_path("/api/kiosk/%C0%80"), None); // overlong/NUL-ish
        // `;` parameters refused
        assert_eq!(normalize_path("/api/kiosk/state;x=1"), None);
        // `..` segments refused, both raw and encoded
        assert_eq!(normalize_path("/api/kiosk/../state"), None);
        assert_eq!(normalize_path("/api/kiosk/%2e%2e/state"), None);
        // `//` refused
        assert_eq!(normalize_path("/api//kiosk/state"), None);
        // a path not starting with '/' is refused
        assert_eq!(normalize_path("api/kiosk/state"), None);
        // a dot-segment that is NOT `..` (e.g. a leading `.`) is harmless
        assert_eq!(normalize_path("/api/./kiosk/state").as_deref(), Some("/api/./kiosk/state"));
    }
}
