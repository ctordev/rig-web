//! `RIGWEB_HUB_*` environment configuration — fail fast with the variable
//! named in every error (the mirror of `server/config.py`'s `_env_*` contract:
//! a bad value must stop the start with a readable message, not a cryptic
//! socket error inside a systemd restart loop).

use std::env;
use std::fs;
use std::path::PathBuf;

#[derive(Clone)]
pub struct Config {
    /// `RIGWEB_HUB_HOST` — the VPS address. The runtime never binds to it
    /// (the listener is `0.0.0.0:PORT`); it only feeds the startup log line
    /// and the operator hints. Empty is allowed (dev/localhost runs).
    pub host: String,
    /// `RIGWEB_HUB_PORT` — the single HTTPS port (plan D2).
    pub port: u16,
    /// `RIGWEB_HUB_TUNNEL_TOKEN` — the tunnel-leg secret, compared with the
    /// first `hello` frame in constant time.
    pub tunnel_token: String,
    /// `RIGWEB_HUB_KIOSK_TOKEN` — the kiosk-leg secret (`X-Rigweb-Relay`).
    pub kiosk_token: String,
    /// `RIGWEB_HUB_TLS_CERT` / `RIGWEB_HUB_TLS_KEY` — the leaf and its key.
    pub tls_cert: PathBuf,
    pub tls_key: PathBuf,
    /// `RIGWEB_HUB_CA_FILE` — the CA served by `GET /ca` (the kiosk trust
    /// anchor; deployed next to the leaf by vps-hub/deploy.sh).
    pub ca_file: PathBuf,
    /// `RIGWEB_HUB_MAX_BODY_KB` — the kiosk request body cap (default 1024).
    pub max_body_bytes: usize,
    /// `RIGWEB_HUB_MAX_RESPONSE_MB` — the decoded tunnel response cap
    /// (default 8); also sizes the WebSocket frame/message caps (§5.3).
    pub max_response_mb: usize,
    /// `RIGWEB_HUB_RATE_PER_MIN` — per-IP request limit, fixed minute window
    /// (default 900).
    pub rate_per_min: usize,
}

// A MANUAL Debug impl (the tests need it for `expect_err`): the two tokens
// are masked — a derived Debug would print the secrets into any log that
// ever formats a Config (the cookie/secret hygiene rule).
impl std::fmt::Debug for Config {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Config")
            .field("host", &self.host)
            .field("port", &self.port)
            .field("tunnel_token", &"<masked>")
            .field("kiosk_token", &"<masked>")
            .field("tls_cert", &self.tls_cert)
            .field("tls_key", &self.tls_key)
            .field("ca_file", &self.ca_file)
            .field("max_body_bytes", &self.max_body_bytes)
            .field("max_response_mb", &self.max_response_mb)
            .field("rate_per_min", &self.rate_per_min)
            .finish()
    }
}

fn missing(name: &str) -> String {
    format!("{name}: required — set it in the hub environment (the systemd env file)")
}

fn env_nonempty(name: &str) -> Result<String, String> {
    match env::var(name) {
        Ok(value) if !value.trim().is_empty() => Ok(value),
        Ok(_) => Err(format!("{name}: expected a non-empty value, got an empty one")),
        Err(_) => Err(missing(name)),
    }
}

fn env_path(name: &str) -> Result<PathBuf, String> {
    Ok(PathBuf::from(env_nonempty(name)?))
}

fn env_port(name: &str) -> Result<u16, String> {
    let raw = env::var(name).map_err(|_| missing(name))?;
    let value: u32 = raw
        .trim()
        .parse()
        .map_err(|_| format!("{name}: expected a TCP port in 1..65535, got {raw:?}"))?;
    if !(1..=65535).contains(&value) {
        return Err(format!("{name}: expected a TCP port in 1..65535, got {value}"));
    }
    Ok(value as u16)
}

/// An integer with a default for the unset/empty case; the range check lives
/// at the call site (the bound differs per variable).
fn env_usize(name: &str, default: usize) -> Result<usize, String> {
    let raw = match env::var(name) {
        Ok(value) if !value.trim().is_empty() => value,
        _ => return Ok(default),
    };
    raw.trim()
        .parse()
        .map_err(|_| format!("{name}: expected an integer, got {raw:?}"))
}

fn env_usize_range(name: &str, default: usize, min: usize, max: usize) -> Result<usize, String> {
    let value = env_usize(name, default)?;
    if value < min || value > max {
        return Err(format!("{name}: expected {min}..={max}, got {value}"));
    }
    Ok(value)
}

impl Config {
    /// Parse and validate the whole environment; every error names the
    /// variable. The TLS material and the CA file must exist and be readable
    /// here — a missing file stops the start, not the first connection.
    pub fn from_env() -> Result<Config, String> {
        let host = env::var("RIGWEB_HUB_HOST").unwrap_or_default();
        let port = env_port("RIGWEB_HUB_PORT")?;
        let tunnel_token = env_nonempty("RIGWEB_HUB_TUNNEL_TOKEN")?;
        let kiosk_token = env_nonempty("RIGWEB_HUB_KIOSK_TOKEN")?;
        let tls_cert = env_path("RIGWEB_HUB_TLS_CERT")?;
        let tls_key = env_path("RIGWEB_HUB_TLS_KEY")?;
        let ca_file = env_path("RIGWEB_HUB_CA_FILE")?;
        let max_body_bytes = env_usize_range("RIGWEB_HUB_MAX_BODY_KB", 1024, 1, 65536)? * 1024;
        let max_response_mb = env_usize_range("RIGWEB_HUB_MAX_RESPONSE_MB", 8, 1, 1024)?;
        let rate_per_min = env_usize_range("RIGWEB_HUB_RATE_PER_MIN", 900, 1, 1_000_000)?;
        for (name, path) in [
            ("RIGWEB_HUB_TLS_CERT", &tls_cert),
            ("RIGWEB_HUB_TLS_KEY", &tls_key),
            ("RIGWEB_HUB_CA_FILE", &ca_file),
        ] {
            if !path.is_file() {
                return Err(format!("{name}: file not found: {}", path.display()));
            }
            fs::read(path)
                .map_err(|e| format!("{name}: cannot read {}: {e}", path.display()))?;
        }
        Ok(Config {
            host,
            port,
            tunnel_token,
            kiosk_token,
            tls_cert,
            tls_key,
            ca_file,
            max_body_bytes,
            max_response_mb,
            rate_per_min,
        })
    }

    /// The decoded response budget in bytes (`MAX_RESPONSE_MB` MiB).
    pub fn max_response_bytes(&self) -> usize {
        (self.max_response_mb as u64)
            .checked_shl(20)
            .unwrap_or(usize::MAX as u64) as usize
    }

    /// The WebSocket frame/message cap (plan §5.3): the decoded budget times
    /// 4/3 (base64 overhead) plus 64 KiB of JSON/headers slack. Both the
    /// message limit and the frame limit use it, so a `res` frame at the cap
    /// cannot tear the tunnel down.
    pub fn frame_cap_bytes(&self) -> usize {
        let budget = self.max_response_bytes() as u64;
        (budget * 4 / 3 + 64 * 1024) as usize
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::path::Path;
    use std::sync::Mutex;

    // The env is process-global: serialize the config tests among themselves.
    static LOCK: Mutex<()> = Mutex::new(());

    fn fixtures() -> PathBuf {
        Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures")
    }

    fn set_full_env(port: &str) {
        let fx = fixtures();
        env::set_var("RIGWEB_HUB_HOST", "203.0.113.10");
        env::set_var("RIGWEB_HUB_PORT", port);
        env::set_var("RIGWEB_HUB_TUNNEL_TOKEN", "tunnel-secret");
        env::set_var("RIGWEB_HUB_KIOSK_TOKEN", "kiosk-secret");
        env::set_var("RIGWEB_HUB_TLS_CERT", fx.join("tls-cert.pem"));
        env::set_var("RIGWEB_HUB_TLS_KEY", fx.join("tls-key.pem"));
        env::set_var("RIGWEB_HUB_CA_FILE", fx.join("tls-ca.pem"));
    }

    fn clear_env() {
        for name in [
            "RIGWEB_HUB_HOST",
            "RIGWEB_HUB_PORT",
            "RIGWEB_HUB_TUNNEL_TOKEN",
            "RIGWEB_HUB_KIOSK_TOKEN",
            "RIGWEB_HUB_TLS_CERT",
            "RIGWEB_HUB_TLS_KEY",
            "RIGWEB_HUB_CA_FILE",
            "RIGWEB_HUB_MAX_BODY_KB",
            "RIGWEB_HUB_MAX_RESPONSE_MB",
            "RIGWEB_HUB_RATE_PER_MIN",
        ] {
            env::remove_var(name);
        }
    }

    #[test]
    fn defaults_and_explicit_values() {
        let _lock = LOCK.lock().unwrap_or_else(|e| e.into_inner());
        clear_env();
        set_full_env("8443");
        let cfg = Config::from_env().expect("full env must parse");
        assert_eq!(cfg.host, "203.0.113.10");
        assert_eq!(cfg.port, 8443);
        assert_eq!(cfg.tunnel_token, "tunnel-secret");
        assert_eq!(cfg.kiosk_token, "kiosk-secret");
        // defaults (plan §5.2)
        assert_eq!(cfg.max_body_bytes, 1024 * 1024);
        assert_eq!(cfg.max_response_mb, 8);
        assert_eq!(cfg.rate_per_min, 900);

        env::set_var("RIGWEB_HUB_MAX_BODY_KB", "2048");
        env::set_var("RIGWEB_HUB_MAX_RESPONSE_MB", "16");
        env::set_var("RIGWEB_HUB_RATE_PER_MIN", "120");
        let cfg = Config::from_env().expect("overrides must parse");
        assert_eq!(cfg.max_body_bytes, 2048 * 1024);
        assert_eq!(cfg.max_response_mb, 16);
        assert_eq!(cfg.rate_per_min, 120);
        clear_env();
    }

    #[test]
    fn missing_required_names_the_variable() {
        let _lock = LOCK.lock().unwrap_or_else(|e| e.into_inner());
        clear_env();
        let err = Config::from_env().expect_err("empty env must fail");
        assert!(err.contains("RIGWEB_HUB_PORT"), "got: {err}");

        set_full_env("8443");
        env::remove_var("RIGWEB_HUB_TUNNEL_TOKEN");
        let err = Config::from_env().expect_err("missing token must fail");
        assert!(err.contains("RIGWEB_HUB_TUNNEL_TOKEN"), "got: {err}");

        env::set_var("RIGWEB_HUB_TUNNEL_TOKEN", "  ");
        let err = Config::from_env().expect_err("blank token must fail");
        assert!(err.contains("RIGWEB_HUB_TUNNEL_TOKEN"), "got: {err}");
        clear_env();
    }

    #[test]
    fn bad_numbers_and_files_fail_with_names() {
        let _lock = LOCK.lock().unwrap_or_else(|e| e.into_inner());
        clear_env();
        set_full_env("abc");
        let err = Config::from_env().expect_err("non-numeric port must fail");
        assert!(err.contains("RIGWEB_HUB_PORT"), "got: {err}");

        set_full_env("70000");
        let err = Config::from_env().expect_err("out-of-range port must fail");
        assert!(err.contains("RIGWEB_HUB_PORT"), "got: {err}");

        set_full_env("8443");
        env::set_var("RIGWEB_HUB_RATE_PER_MIN", "0");
        let err = Config::from_env().expect_err("zero rate limit must fail");
        assert!(err.contains("RIGWEB_HUB_RATE_PER_MIN"), "got: {err}");

        set_full_env("8443");
        env::remove_var("RIGWEB_HUB_RATE_PER_MIN");
        env::set_var("RIGWEB_HUB_CA_FILE", "/nonexistent/rig-web-hub-ca.pem");
        let err = Config::from_env().expect_err("missing CA file must fail");
        assert!(err.contains("RIGWEB_HUB_CA_FILE"), "got: {err}");
        clear_env();
    }

    #[test]
    fn frame_cap_formula() {
        let cfg = Config {
            host: String::new(),
            port: 8443,
            tunnel_token: String::new(),
            kiosk_token: String::new(),
            tls_cert: PathBuf::new(),
            tls_key: PathBuf::new(),
            ca_file: PathBuf::new(),
            max_body_bytes: 1024 * 1024,
            max_response_mb: 8,
            rate_per_min: 900,
        };
        // 8 MiB * 4/3 + 64 KiB (plan §5.3 formula, integer arithmetic)
        assert_eq!(cfg.frame_cap_bytes(), (8 * 1024 * 1024 * 4 / 3) + 64 * 1024);
        assert_eq!(cfg.max_response_bytes(), 8 * 1024 * 1024);
        let cfg2 = Config { max_response_mb: 2, ..cfg };
        assert_eq!(cfg2.frame_cap_bytes(), (2 * 1024 * 1024 * 4 / 3) + 64 * 1024);
    }
}
