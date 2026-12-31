// monitor.go — the monitor contract (§10.6, B.18): the compact state
// snapshot, the history seed, the SSE stream, the self-update manifest
// and the APK. Read-only: the reads are public since the owner
// decision 2026-12-30 auth split (the scope dispatch ran in the
// middleware); mutations stay rejected. The contract is self-contained:
// it depends on no hub-internal type beyond the wire forms (§1.3).

package api

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"os"
	"time"

	"llm-hub/internal/router"
	"llm-hub/internal/usage"
	"llm-hub/internal/version"
)

// monitorState is the B.18 wire form.
type monitorState struct {
	// Version is the version of the whole llm-hub subproject (the
	// llm-hub/VERSION stamp of the binary; owner directive
	// 2026-12-31): the kiosk shows it on the connection header.
	// Commit is the short git hash, omitted on the wire when the build
	// carries no stamp.
	Version    string               `json:"version"`
	Commit     string               `json:"commit,omitempty"`
	ServerTime string               `json:"server_time"`
	Gateways   []monitorGateway     `json:"gateways"`
	Models     []router.ModelStatus `json:"models"`
	Routes     []router.RouteInfo   `json:"routes"`
	Switches   []SwitchJSON         `json:"switches"`
	StatsBrief usage.DayBrief       `json:"stats_brief"`
}

// monitorGateway is one gateway row of the B.18 state.
type monitorGateway struct {
	ID       string        `json:"id"`
	Name     string        `json:"name"`
	Kind     string        `json:"kind"`
	Status   router.Status `json:"status"`
	Paid     bool          `json:"paid"`
	External bool          `json:"external"`
	Inflight int64         `json:"inflight"`
	TokS     float64       `json:"tok_s"`
	TTFTMs   float64       `json:"ttft_ms"`
}

// apkManifest is the sidecar JSON that names the served APK version
// (§13.8: the manifest fields; the file location is monitor.apk_path,
// the sidecar sits next to it with the ".json" suffix). VersionName is
// informational only: the served manifest answers version_name with the
// embedded subproject version (handleMonitorVersion), so the sidecar can
// never drift from the rolled build.
type apkManifest struct {
	VersionCode int    `json:"version_code"`
	VersionName string `json:"version_name"`
}

// handleMonitorState answers GET /api/monitor/state: the compact
// snapshot of §10.6 (§17.9 step 8).
func (s *Server) handleMonitorState(w http.ResponseWriter, _ *http.Request) {
	snapR := s.deps.Router.Snapshot()

	speeds := map[string]usage.GatewaySpeed{}
	for _, sp := range s.deps.Usage.GatewaySpeeds() {
		speeds[sp.Gateway] = sp
	}
	tokSAgg := s.latestTokSAgg()

	state := monitorState{
		Version:    version.Version,
		Commit:     version.Commit,
		ServerTime: time.Now().Format(time.RFC3339),
		Gateways:   make([]monitorGateway, 0, len(snapR.Gateways)),
		Models:     snapR.Models,
		// The routes block carries the resolved variant of every alias
		// (audit cycle 3, N132): the hidden-models listing filter drops
		// the rows whose model the gateway hides, exactly like the
		// Models rows.
		Routes:     s.dropHiddenRoutes(s.deps.Router.Routes()),
		Switches:   s.switchesJSON(),
		StatsBrief: s.deps.Usage.DayBrief(),
	}
	if state.Models == nil {
		state.Models = []router.ModelStatus{}
	}
	// The hidden-models listing filter (owner decision 2026-12-30): the
	// monitor dashboard hides exactly what GET /v1/models hides — a
	// hidden model stays routable, it is only not listed.
	state.Models = s.dropHiddenModels(state.Models)
	for i := range state.Models {
		state.Models[i].TokSAgg = tokSAgg[state.Models[i].ID]
	}
	for _, gw := range snapR.Gateways {
		row := monitorGateway{
			ID:       gw.ID,
			Name:     gw.Name,
			Kind:     gw.Kind,
			Status:   gw.Status,
			Paid:     gw.Paid,
			External: gw.External,
			Inflight: gw.Inflight,
		}
		if sp, ok := speeds[gw.ID]; ok {
			row.TokS = sp.TokS
			row.TTFTMs = sp.TTFTMs
		}
		state.Gateways = append(state.Gateways, row)
	}
	writeJSON(w, http.StatusOK, state)
}

// sseMonitor serves the monitor SSE stream (§10.5): the injected hub
// handler; the monitor reads are public since the owner decision
// 2026-12-30 auth split (the scope dispatch ran in the middleware).
func (s *Server) sseMonitor(w http.ResponseWriter, r *http.Request) {
	if s.deps.Hub == nil {
		writeError(w, http.StatusServiceUnavailable, "sse_clients_max",
			"too many concurrent SSE clients")
		return
	}
	s.deps.Hub.MonitorHandler().ServeHTTP(w, r)
}

// sseWeb serves the web SSE stream (§10.5): the injected hub handler;
// a public read since the owner decision 2026-12-30 — the dashboard
// stream needs no credential.
func (s *Server) sseWeb(w http.ResponseWriter, r *http.Request) {
	if s.deps.Hub == nil {
		writeError(w, http.StatusServiceUnavailable, "sse_clients_max",
			"too many concurrent SSE clients")
		return
	}
	s.deps.Hub.WebHandler().ServeHTTP(w, r)
}

// handleMonitorVersion answers GET /api/monitor/version with the
// self-update manifest (§13.8, B.18): version_code comes from the
// sidecar JSON next to the APK, version_name carries the embedded
// subproject version (the llm-hub/VERSION stamp of the binary — owner
// directive 2026-12-31: one version for the whole subproject, so the
// self-update comparison never regresses against a stale sidecar name),
// and sha256 + size_bytes are computed from the APK bytes — cached on
// the file's (mtime, size) (audit cycle 3, N129), so the whole-APK hash
// runs only when the file changes and anonymous polls never re-hash it
// per request. A missing or unreadable configuration answers 404 with
// an explanatory body (§5.4: no startup failure).
func (s *Server) handleMonitorVersion(w http.ResponseWriter, _ *http.Request) {
	apkPath, manifest, err := s.loadAPK()
	if err != nil {
		writeErrorf(w, http.StatusNotFound, "not_found", "%v", err)
		return
	}
	if sum, size, ok := s.apkHashCached(apkPath); ok {
		writeJSON(w, http.StatusOK, map[string]any{
			"version_code": manifest.VersionCode,
			"version_name": version.Version,
			"sha256":       sum,
			"size_bytes":   size,
		})
		return
	}
	f, err := os.Open(apkPath)
	if err != nil {
		writeError(w, http.StatusNotFound, "not_found",
			"the monitor APK is not readable; reinstall monitor.apk_path")
		return
	}
	defer f.Close()
	hash := sha256.New()
	if _, err := io.Copy(hash, f); err != nil {
		writeError(w, http.StatusInternalServerError, "internal", "reading the monitor APK failed")
		return
	}
	info, err := f.Stat()
	if err != nil {
		writeError(w, http.StatusInternalServerError, "internal", "stat of the monitor APK failed")
		return
	}
	hexSum := hex.EncodeToString(hash.Sum(nil))
	s.apkHashStore(info, hexSum)
	writeJSON(w, http.StatusOK, map[string]any{
		"version_code": manifest.VersionCode,
		"version_name": version.Version,
		"sha256":       hexSum,
		"size_bytes":   info.Size(),
	})
}

// apkHashCached reports the cached sha256/size of the APK when the
// cache key — the file's (mtime, size) — still describes the file at
// path (audit cycle 3, N129).
func (s *Server) apkHashCached(path string) (sum string, size int64, ok bool) {
	info, err := os.Stat(path)
	if err != nil {
		return "", 0, false
	}
	s.apkMu.Lock()
	defer s.apkMu.Unlock()
	if s.apkSum != "" && s.apkMtime.Equal(info.ModTime()) && s.apkSize == info.Size() {
		return s.apkSum, info.Size(), true
	}
	return "", 0, false
}

// apkHashStore caches a freshly computed sha256 under the file's
// (mtime, size) key (the post-read stat — the key describes the bytes
// that were hashed): the next request with an unchanged file hits the
// cache; a changed file (new mtime or size) recomputes.
func (s *Server) apkHashStore(info os.FileInfo, sum string) {
	s.apkMu.Lock()
	defer s.apkMu.Unlock()
	s.apkMtime = info.ModTime()
	s.apkSize = info.Size()
	s.apkSum = sum
}

// handleMonitorAPK answers GET /api/monitor/apk: the APK bytes as
// application/octet-stream (§13.8); 404 when not configured or not
// readable.
func (s *Server) handleMonitorAPK(w http.ResponseWriter, _ *http.Request) {
	apkPath, _, err := s.loadAPK()
	if err != nil {
		writeErrorf(w, http.StatusNotFound, "not_found", "%v", err)
		return
	}
	f, err := os.Open(apkPath)
	if err != nil {
		writeError(w, http.StatusNotFound, "not_found",
			"the monitor APK is not readable; reinstall monitor.apk_path")
		return
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil {
		writeError(w, http.StatusInternalServerError, "internal", "stat of the monitor APK failed")
		return
	}
	w.Header().Set("Content-Type", "application/octet-stream")
	w.Header().Set("Content-Length", fmt.Sprintf("%d", info.Size()))
	if _, err := io.Copy(w, f); err != nil {
		// The headers are already out: the stream simply ends.
		log.Printf("api: monitor APK stream: %v", err)
	}
}

// loadAPK resolves monitor.apk_path and its sidecar manifest. The
// errors carry the explanatory body of the 404 (§5.4).
func (s *Server) loadAPK() (apkPath string, manifest apkManifest, err error) {
	snap := s.deps.Cfg.Snapshot()
	if snap.Monitor.APKPath == nil || *snap.Monitor.APKPath == "" {
		return "", apkManifest{}, errors.New("monitor.apk_path is not configured")
	}
	apkPath = *snap.Monitor.APKPath
	if _, err := os.Stat(apkPath); err != nil {
		return "", apkManifest{}, errors.New("the monitor APK is not readable; reinstall monitor.apk_path")
	}
	data, err := os.ReadFile(apkPath + ".json")
	if err != nil {
		return "", apkManifest{}, errors.New("the monitor APK manifest (apk_path + \".json\") is missing or unreadable")
	}
	if err := json.Unmarshal(data, &manifest); err != nil {
		return "", apkManifest{}, errors.New("the monitor APK manifest is not valid JSON")
	}
	return apkPath, manifest, nil
}
