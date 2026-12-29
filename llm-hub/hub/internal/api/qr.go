// qr.go — the provisioning QR payloads (§11.5, B.15). These two
// endpoints are the ONLY ones that return a credential value in clear
// (the monitor token), admin scope only (§11.6).

package api

import (
	"errors"
	"net/http"
	"net/url"
)

// errBadRelayURL marks a relay.url the config validation should have
// rejected (defensive: the QR endpoint never trusts the snapshot).
var errBadRelayURL = errors.New("scheme must be wss or ws")

// qrLanJSON is the LAN/direct profile payload (§11.5).
type qrLanJSON struct {
	V      int    `json:"v"`
	Server string `json:"server"`
	Token  string `json:"token"`
}

// qrRelayJSON is the shared relay profile payload (§11.5).
type qrRelayJSON struct {
	V      int    `json:"v"`
	Relay  string `json:"relay"`
	Token  string `json:"token"`
	Header string `json:"header"`
}

// handleQRLan answers GET /api/qr/lan: the server origin is "https://"
// + r.Host of the request that renders the QR page — the web UI is
// reachable only through the TLS listener, so the scheme is fixed and
// the Host is exactly the address the admin's browser used (§17.9
// step 7, §14.4).
func (s *Server) handleQRLan(w http.ResponseWriter, r *http.Request) {
	token := s.deps.Auth.MonitorToken()
	if token == "" {
		writeError(w, http.StatusServiceUnavailable, "no_monitor_token",
			"no monitor token configured; the monitor API is disabled")
		return
	}
	writeJSON(w, http.StatusOK, qrLanJSON{V: 1, Server: "https://" + r.Host, Token: token})
}

// handleQRRelay answers GET /api/qr/relay: the relay origin derives
// from relay.url (wss:// → https://, same host:port, path dropped),
// the token is the shared monitor token, the header is the client
// header name (§11.5).
func (s *Server) handleQRRelay(w http.ResponseWriter, r *http.Request) {
	token := s.deps.Auth.MonitorToken()
	if token == "" {
		writeError(w, http.StatusServiceUnavailable, "no_monitor_token",
			"no monitor token configured; the monitor API is disabled")
		return
	}
	snap := s.deps.Cfg.Snapshot()
	if snap.Relay.URL == "" {
		writeError(w, http.StatusNotFound, "not_found", "relay is not configured")
		return
	}
	origin, err := relayOrigin(snap.Relay.URL)
	if err != nil {
		writeErrorf(w, http.StatusInternalServerError, "internal",
			"relay.url %q is not usable: %v", snap.Relay.URL, err)
		return
	}
	header := snap.Relay.ClientHeader
	if header == "" {
		header = "X-Hub-Relay" // §5.2 default
	}
	writeJSON(w, http.StatusOK, qrRelayJSON{V: 1, Relay: origin, Token: token, Header: header})
}

// relayOrigin derives the HTTPS origin of a relay URL: wss:// →
// https:// (ws:// loopback development → http://), same host and port,
// path dropped (§11.5).
func relayOrigin(raw string) (string, error) {
	u, err := url.Parse(raw)
	if err != nil {
		return "", err
	}
	if u.Host == "" {
		return "", errBadRelayURL
	}
	scheme := "https"
	switch u.Scheme {
	case "wss":
	case "ws":
		scheme = "http"
	default:
		return "", errBadRelayURL
	}
	return scheme + "://" + u.Host, nil
}
