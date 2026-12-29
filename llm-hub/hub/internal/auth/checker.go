package auth

import (
	"context"
	"crypto/sha256"
	"crypto/subtle"
	"fmt"
	"log"
	"net"
	"os"
	"strings"
	"sync/atomic"

	"llm-hub/internal/config"
)

// identity is the resolved proxy-token identity carried on the request
// context: the token id (the audit actor, §10.3) and the agent class
// (§7.4; "" when the token carries none).
type identity struct {
	tokenID string
	class   string
}

// identityCtxKey is the unexported context key of the identity value.
type identityCtxKey struct{}

// WithIdentity stores the resolved proxy-token identity (token id and
// agent class; "" when none) in the request context. Set by the api
// middleware, read by the proxy.
func WithIdentity(ctx context.Context, tokenID string, class string) context.Context {
	return context.WithValue(ctx, identityCtxKey{}, identity{tokenID: tokenID, class: class})
}

// IdentityFrom returns the stored identity ("", "" when absent).
func IdentityFrom(ctx context.Context) (tokenID string, class string) {
	if id, ok := ctx.Value(identityCtxKey{}).(identity); ok {
		return id.tokenID, id.class
	}
	return "", ""
}

// Mask returns the masked form of a secret: "<first 3>…<last 4>";
// secrets shorter than 8 characters mask to "…".
func Mask(secret string) string {
	if len(secret) < 8 {
		return "…"
	}
	return secret[:3] + "…" + secret[len(secret)-4:]
}

// proxyCred is one resolved proxy_tokens[] entry: the audit actor id,
// the agent class ("" when none) and the SHA-256 digest of the token
// value (§10.1: comparisons hash both sides).
type proxyCred struct {
	id     string
	class  string
	digest [sha256.Size]byte
}

// credentials is the fully resolved, immutable credential set. A reload
// swaps the whole set through atomic.Pointer, so a reader never observes
// a half-resolved configuration (the §6.5 immutable-snapshot pattern).
type credentials struct {
	adminDigest   [sha256.Size]byte
	hasAdmin      bool
	monitorDigest [sha256.Size]byte
	hasMonitor    bool
	// monitorRaw keeps the monitor token value for the QR endpoints of
	// batch 3A (§11.6); it is never logged.
	monitorRaw string
	proxy      []proxyCred
	adminIPs   []net.IPNet
}

// Checker verifies the hub credentials: the admin token, the monitor
// token and the proxy tokens (§10.1). All comparisons hash both sides
// with SHA-256 and use crypto/subtle.ConstantTimeCompare; an
// unconfigured credential never verifies (fail-closed, §10.1).
type Checker struct {
	creds atomic.Pointer[credentials]
}

// subscriber is the reload hook of the batch-1A config.Manager
// (Appendix A.1: Subscribe(func(*config.Config))). The Checker does not
// require it — a source without the hook simply never re-resolves — but
// the production Manager implements it.
type subscriber interface {
	Subscribe(func(*config.Config))
}

// NewChecker resolves credentials from the config (files) with env
// fallback (LLM_HUB_ADMIN_TOKEN, LLM_HUB_MONITOR_TOKEN) and re-resolves
// on every config reload. A file set in the config but missing on disk
// (after the env fallback) is a construction error — fail fast (§5.4).
//
// The contract signature carries no error return: a resolution failure
// panics, so the composition root can never start serving with
// unresolved secrets. A nil env defaults to os.Getenv.
//
// Resolution rules (§5.1, §5.4, §10.1):
//
//   - the *_file field wins; the env variable is consulted only when
//     the field is absent;
//   - a set file that is missing or unreadable is an error — the env
//     variable does NOT rescue a set-but-missing file;
//   - file field and env both absent → the credential is not
//     configured: Has* reports false (fail-closed mode, not an error);
//   - an empty resolved value (a file that trims to empty, an empty
//     env value) is treated as not configured — an empty credential
//     must never verify.
//
// On a failed re-resolution after a reload (e.g. a token file deleted
// between reloads) the error is logged and the previous credential set
// stays in effect (§5.5: the last working state is never replaced by a
// broken one).
func NewChecker(cfg config.Source, env func(string) string) *Checker {
	if env == nil {
		env = os.Getenv
	}
	var snap *config.Config
	if cfg != nil {
		snap = cfg.Snapshot()
	}
	if snap == nil {
		snap = &config.Config{}
	}
	creds, err := resolveCredentials(snap, env)
	if err != nil {
		panic("auth: " + err.Error())
	}
	c := &Checker{}
	c.creds.Store(creds)
	if sub, ok := cfg.(subscriber); ok {
		sub.Subscribe(func(newCfg *config.Config) {
			next, err := resolveCredentials(newCfg, env)
			if err != nil {
				log.Printf("auth: config reload: keeping the previous credentials: %v", err)
				return
			}
			c.creds.Store(next)
		})
	}
	return c
}

// resolveCredentials resolves the whole credential set of one config
// snapshot. A non-nil error is a fail-fast condition (§5.4).
func resolveCredentials(cfg *config.Config, env func(string) string) (*credentials, error) {
	creds := &credentials{}

	adminRaw, hasAdmin, err := resolveSecret(cfg.AdminTokenFile, env, "LLM_HUB_ADMIN_TOKEN", "admin_token_file")
	if err != nil {
		return nil, err
	}
	if hasAdmin {
		creds.hasAdmin = true
		creds.adminDigest = sha256.Sum256([]byte(adminRaw))
	}

	monitorRaw, hasMonitor, err := resolveSecret(cfg.MonitorTokenFile, env, "LLM_HUB_MONITOR_TOKEN", "monitor_token_file")
	if err != nil {
		return nil, err
	}
	if hasMonitor {
		creds.hasMonitor = true
		creds.monitorDigest = sha256.Sum256([]byte(monitorRaw))
		creds.monitorRaw = monitorRaw
	}

	// Proxy tokens (§5.2 proxy_tokens[]): file-based only, no env
	// fallback; a missing or unreadable file is a fail-fast error (§5.4).
	for _, pt := range cfg.ProxyTokens {
		if pt.TokenFile == "" {
			return nil, fmt.Errorf("proxy token %q: empty token_file", pt.ID)
		}
		raw, err := readSecretFile(pt.TokenFile)
		if err != nil {
			return nil, fmt.Errorf("proxy token %q (token_file %q): %w", pt.ID, pt.TokenFile, err)
		}
		if raw == "" {
			log.Printf("auth: proxy token %q: token file %q resolved to an empty value; skipping the entry", pt.ID, pt.TokenFile)
			continue
		}
		class := ""
		if pt.Class != nil {
			class = *pt.Class
		}
		creds.proxy = append(creds.proxy, proxyCred{
			id:     pt.ID,
			class:  class,
			digest: sha256.Sum256([]byte(raw)),
		})
	}

	// admin_ips (§5.2, §10.1): bare IPs and CIDRs; an empty list allows
	// any source. Config validation rejects invalid entries earlier;
	// failing here too keeps a broken entry from silently widening
	// access (an unparseable list would degrade to "any").
	for _, entry := range cfg.AdminIPs {
		n, err := parseAdminIP(entry)
		if err != nil {
			return nil, err
		}
		creds.adminIPs = append(creds.adminIPs, n)
	}

	return creds, nil
}

// resolveSecret resolves one token credential: the file path (when set)
// wins; the env variable is consulted only when the file field is
// absent (§5.1). A set file that is missing or unreadable is an error
// (fail fast, §5.4); both absent yields ("", false) — the fail-closed
// mode of §10.1, not an error. An empty resolved value (e.g. a file
// that trims to empty) is treated as not configured: an empty
// credential must never verify (secure by default).
func resolveSecret(file *string, env func(string) string, envName, fieldName string) (string, bool, error) {
	if file != nil && *file != "" {
		raw, err := readSecretFile(*file)
		if err != nil {
			return "", false, fmt.Errorf("%s: %w", fieldName, err)
		}
		if raw == "" {
			log.Printf("auth: %s: file %q resolved to an empty value; treating the credential as not configured", fieldName, *file)
			return "", false, nil
		}
		return raw, true, nil
	}
	if v := trimASCII(env(envName)); v != "" {
		return v, true, nil
	}
	return "", false, nil
}

// readSecretFile reads a key/token file and trims ASCII whitespace
// (the secret-file semantics of §17.2; implemented here so
// internal/auth stays independent of the batch-1A implementation
// files). A file mode other than 0600 is logged as a warning, not an
// error. The file contents are never logged.
func readSecretFile(path string) (string, error) {
	info, err := os.Stat(path)
	if err != nil {
		return "", err
	}
	if perm := info.Mode().Perm(); perm != 0o600 {
		log.Printf("auth: secret file %q has mode %o, expected 0600", path, perm)
	}
	data, err := os.ReadFile(path)
	if err != nil {
		return "", err
	}
	return trimASCII(string(data)), nil
}

// trimASCII trims ASCII whitespace (" \t\v\f\n\r") from both ends —
// the trimming contract of the secret-file helper (plan §17.2).
func trimASCII(s string) string {
	return strings.Trim(s, " \t\v\f\n\r")
}

// parseAdminIP parses one admin_ips entry: a bare IP (stored as a /32
// or /128 network) or a CIDR.
func parseAdminIP(entry string) (net.IPNet, error) {
	if ip := net.ParseIP(entry); ip != nil {
		if ip.To4() != nil {
			return net.IPNet{IP: ip.To4(), Mask: net.CIDRMask(32, 32)}, nil
		}
		return net.IPNet{IP: ip.To16(), Mask: net.CIDRMask(128, 128)}, nil
	}
	_, n, err := net.ParseCIDR(entry)
	if err != nil {
		return net.IPNet{}, fmt.Errorf("invalid admin_ips entry %q", entry)
	}
	return *n, nil
}

// HasAdmin reports whether the admin token is configured. False puts
// the server in the fail-closed mode of §10.1 (mutations → 503).
func (c *Checker) HasAdmin() bool {
	return c.creds.Load().hasAdmin
}

// HasMonitor reports whether the monitor token is configured. False
// puts /api/monitor/* in the fail-closed mode of §10.1 (→ 503).
func (c *Checker) HasMonitor() bool {
	return c.creds.Load().hasMonitor
}

// VerifyAdmin reports whether token is the configured admin token.
// Both sides are hashed with SHA-256 and compared in constant time
// (§10.1). An unconfigured admin token never verifies.
func (c *Checker) VerifyAdmin(token string) bool {
	creds := c.creds.Load()
	if !creds.hasAdmin {
		return false
	}
	return digestEqual(sha256.Sum256([]byte(token)), creds.adminDigest)
}

// VerifyMonitor reports whether token is the configured monitor token.
// Both sides are hashed with SHA-256 and compared in constant time
// (§10.1). An unconfigured monitor token never verifies.
func (c *Checker) VerifyMonitor(token string) bool {
	creds := c.creds.Load()
	if !creds.hasMonitor {
		return false
	}
	return digestEqual(sha256.Sum256([]byte(token)), creds.monitorDigest)
}

// VerifyProxy returns the token id and class ("" when none) of the
// matching proxy token; ok is false when no configured token matches.
func (c *Checker) VerifyProxy(token string) (id string, class string, ok bool) {
	creds := c.creds.Load()
	digest := sha256.Sum256([]byte(token))
	for _, p := range creds.proxy {
		if digestEqual(digest, p.digest) {
			return p.id, p.class, true
		}
	}
	return "", "", false
}

// AdminIPAllowed reports whether ip matches the configured admin_ips
// (IPs and CIDRs). An empty list allows any source (§5.2, §10.1).
func (c *Checker) AdminIPAllowed(ip string) bool {
	creds := c.creds.Load()
	if len(creds.adminIPs) == 0 {
		return true
	}
	addr := net.ParseIP(ip)
	if addr == nil {
		return false
	}
	for _, n := range creds.adminIPs {
		if n.Contains(addr) {
			return true
		}
	}
	return false
}

// MonitorToken returns the raw monitor token value — used ONLY by the
// QR endpoints of batch 3A (admin scope); never logged (§11.6). Empty
// when no monitor token is configured.
func (c *Checker) MonitorToken() string {
	return c.creds.Load().monitorRaw
}

// digestEqual compares two digests in constant time (§10.1).
func digestEqual(a, b [sha256.Size]byte) bool {
	return subtle.ConstantTimeCompare(a[:], b[:]) == 1
}
