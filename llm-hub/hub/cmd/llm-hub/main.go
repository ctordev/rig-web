// Command llm-hub runs the local LLM hub. This is the composition root
// (plan §17.9 step 9, Appendix A A.13): the construction order below
// is normative.
package main

import (
	"context"
	"crypto/tls"
	"errors"
	"flag"
	"fmt"
	"log/slog"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"sync"
	"syscall"
	"time"

	"llm-hub/internal/api"
	"llm-hub/internal/auth"
	"llm-hub/internal/config"
	"llm-hub/internal/events"
	"llm-hub/internal/probes"
	"llm-hub/internal/proxy"
	"llm-hub/internal/relay"
	"llm-hub/internal/router"
	"llm-hub/internal/upstream"
	"llm-hub/internal/usage"
	"llm-hub/internal/version"
	"llm-hub/internal/web"
)

const (
	defaultConfigPath = "/etc/llm-hub/config.json"
	defaultDataDir    = "/var/lib/llm-hub"
	// shutdownTimeout bounds the graceful shutdown of both listeners.
	shutdownTimeout = 10 * time.Second
)

func main() {
	if err := run(); err != nil {
		fmt.Fprintln(os.Stderr, "llm-hub: "+err.Error())
		os.Exit(1)
	}
}

func run() error {
	// 1. Parse -config; resolve the path (flag → env LLM_HUB_CONFIG →
	// /etc/llm-hub/config.json); config.NewManager(path).
	configPath := flag.String("config", "",
		"path to the configuration file (flag, then LLM_HUB_CONFIG, then /etc/llm-hub/config.json)")
	// -version prints the rolled build and exits — it works without a
	// configuration file (the check runs before the config resolution
	// below): «llm-hub <version> (<commit>|no-commit)».
	versionFlag := flag.Bool("version", false,
		"print the version and exit")
	flag.Parse()
	if *versionFlag {
		fmt.Printf("llm-hub %s (%s)\n", version.Version, commitDisplay())
		return nil
	}
	path := *configPath
	if path == "" {
		path = os.Getenv("LLM_HUB_CONFIG")
	}
	if path == "" {
		path = defaultConfigPath
	}
	mgr, err := config.NewManager(path)
	if err != nil {
		return err
	}
	snap := mgr.Snapshot()

	// 2. slog logger (JSON handler on stdout).
	logger := slog.New(slog.NewJSONHandler(os.Stdout, nil))
	slog.SetDefault(logger)
	// The startup line carries the version of the rolled build (the
	// llm-hub/VERSION stamp and the git commit), so the journal of a
	// deployed rig always shows which build is running.
	logger.Info("starting", "version", version.Version,
		"commit", version.Commit)

	// 3. auth: checker (file + env resolution) and throttle (failed
	// attempts per minute). The session store is built with the data
	// dir below (step 4): it persists to SQLite (§10.2).
	checker := auth.NewChecker(mgr, os.Getenv)
	throttle := auth.NewThrottle(snap.Limits.AuthThrottle.AttemptsPerMinute)

	// 4. DATA_DIR (0700) + the usage journal + the persisted web
	// session store: sessions.db (0600) keeps login cookies alive
	// across restarts; sessions_max bounds the store and
	// session_ttl_s sets its TTL (§10.2, §5.2; 0 = no forced expiry,
	// owner directive 2026-12-31).
	dataDir := os.Getenv("LLM_HUB_DATA_DIR")
	if dataDir == "" {
		dataDir = defaultDataDir
	}
	if err := os.MkdirAll(dataDir, 0o700); err != nil {
		return fmt.Errorf("data dir %s: %w", dataDir, err)
	}
	journal, err := usage.Open(filepath.Join(dataDir, "usage.db"), mgr)
	if err != nil {
		return err
	}
	sessions, err := auth.OpenSessions(time.Duration(snap.SessionTTLS)*time.Second,
		filepath.Join(dataDir, "sessions.db"), snap.SessionsMax)
	if err != nil {
		return err
	}

	// 5. upstream: the client manager + model discovery.
	clients := upstream.NewManager()
	discovery := upstream.NewDiscovery(clients, mgr,
		secondsOr(snap.Health.ModelsRefreshS, 0))

	// 6. events hub + the publisher its components share.
	hub := events.NewHub(snap.Limits.SSEClientsMax)
	pub := hub.Publisher()

	// 7. router (the journal is its budget source).
	rt := router.New(mgr, journal, pub)

	// 8. proxy handler (/v1/*).
	v1 := proxy.New(proxy.Deps{
		Cfg:       mgr,
		Router:    rt,
		Clients:   clients,
		Discovery: discovery,
		Journal:   journal,
		Pub:       pub,
	})

	// 9. probes scheduler.
	scheduler := probes.New(mgr, clients, discovery, rt, journal, pub)

	// 10. relay tunnel client (the real outbound tunnel, plan §17.11).
	relayClient := relay.New(mgr, logger)

	// 11. web pages (the embedded monitor web UI, plan §17.10).
	var pages api.WebPages = web.New()

	// 12. api server + the composition mux.
	srv := api.NewServer(api.Deps{
		Cfg:       mgr,
		Auth:      checker,
		Sessions:  sessions,
		Throttle:  throttle,
		Router:    rt,
		Usage:     journal,
		Discovery: discovery,
		Probes:    scheduler,
		Proxy:     v1,
		V1:        v1,
		Relay:     relayClient,
		Hub:       hub,
		History:   journal,
	})
	mux := http.NewServeMux()
	srv.Mount(mux)
	mux.Handle("/", pages.Handler())

	// 13. tunneled requests dispatch into the same mux (§11.2).
	relayClient.SetHandler(mux)

	// Signal context: cancelled by SIGTERM/SIGINT.
	ctx, stopSignals := signal.NotifyContext(context.Background(),
		syscall.SIGTERM, syscall.SIGINT)
	defer stopSignals()

	// 15. Config subscription: every reload rebuilds the gateway clients
	// (keys read with config.ReadSecretFile; a missing file marks the
	// gateway misconfigured — §5.4 keeps the server running) and
	// refreshes discovery. Run once with the startup snapshot too.
	// The subscription precedes the background starts below so the
	// gateway clients exist before discovery's first immediate poll.
	applyConfig := func(snap *config.Config) {
		keys := make(map[string]string, len(snap.Gateways))
		for _, gw := range snap.Gateways {
			if gw.APIKeyFile == nil || *gw.APIKeyFile == "" {
				continue
			}
			key, err := config.ReadSecretFile(*gw.APIKeyFile)
			if err != nil {
				rt.ReportMisconfigured(gw.ID, err.Error())
				continue
			}
			keys[gw.ID] = key
		}
		clients.Apply(snap.Gateways, keys)
		// The refresh polls every gateway over the network; the reload
		// callback must not block on it (Refresh coalesces concurrent
		// cycles with its try-lock).
		go discovery.Refresh(ctx)
	}
	mgr.Subscribe(applyConfig)
	applyConfig(mgr.Snapshot())

	// 14. Background starts.
	go discovery.Start(ctx)
	go scheduler.Start(ctx)
	journal.StartSampler(ctx, rt, pub)
	// T-M gray rig line: the 1 s rig-web state poll (no new config —
	// it reuses the state_url/state_ca_file pair of the rig gateways;
	// gateways without it contribute nothing).
	usage.StartRigPoll(ctx, mgr)
	relayClient.Start(ctx)

	// 16. The main listener: TLS on `listen` (§14.1) or plain HTTP when
	// tls.enabled is false; the optional plain_listen debug listener
	// serves exactly GET /healthz.
	mainSrv := &http.Server{
		Addr:              snap.Listen,
		Handler:           mux,
		ReadHeaderTimeout: secondsOr(snap.Limits.ReadHeaderTimeoutS, 10),
		IdleTimeout:       secondsOr(snap.Limits.IdleTimeoutS, 120),
	}
	if snap.TLS.Enabled {
		mainSrv.TLSConfig = hubTLSConfig(snap)
	}

	serverErr := make(chan error, 1)
	go func() {
		var err error
		if snap.TLS.Enabled {
			// The certificate comes from the TLSConfig's GetCertificate
			// (reload on file change, §5.5).
			err = mainSrv.ListenAndServeTLS("", "")
		} else {
			err = mainSrv.ListenAndServe()
		}
		if err != nil && !errors.Is(err, http.ErrServerClosed) {
			serverErr <- err
		}
	}()
	logger.Info("listening", "addr", snap.Listen, "tls", snap.TLS.Enabled)

	var plainSrv *http.Server
	if snap.TLS.PlainListen != nil && *snap.TLS.PlainListen != "" {
		plainSrv = &http.Server{
			Addr:              *snap.TLS.PlainListen,
			Handler:           http.HandlerFunc(plainListenHandler),
			ReadHeaderTimeout: secondsOr(snap.Limits.ReadHeaderTimeoutS, 10),
		}
		go func() {
			if err := plainSrv.ListenAndServe(); err != nil && !errors.Is(err, http.ErrServerClosed) {
				logger.Error("plain_listen server", "err", err)
			}
		}()
		logger.Info("plain_listen listening", "addr", *snap.TLS.PlainListen)
	}

	// SIGHUP → config.Reload (§5.5).
	sighup := make(chan os.Signal, 1)
	signal.Notify(sighup, syscall.SIGHUP)
	defer signal.Stop(sighup)
	go func() {
		for {
			select {
			case <-ctx.Done():
				return
			case <-sighup:
				if err := mgr.Reload(); err != nil {
					logger.Error("config reload failed", "err", err)
				} else {
					logger.Info("config reloaded")
				}
			}
		}
	}()

	// Graceful shutdown on SIGTERM/SIGINT (or a fatal listener error).
	select {
	case <-ctx.Done():
		logger.Info("shutting down")
	case err := <-serverErr:
		return err
	}
	shutdownCtx, cancel := context.WithTimeout(context.Background(), shutdownTimeout)
	defer cancel()
	if err := mainSrv.Shutdown(shutdownCtx); err != nil {
		logger.Error("main listener shutdown", "err", err)
	}
	if plainSrv != nil {
		if err := plainSrv.Shutdown(shutdownCtx); err != nil {
			logger.Error("plain listener shutdown", "err", err)
		}
	}
	relayClient.Stop()
	if err := sessions.Close(); err != nil {
		logger.Error("sessions close", "err", err)
	}
	if err := journal.Close(); err != nil {
		logger.Error("journal close", "err", err)
	}
	logger.Info("shutdown complete")
	return nil
}

// hubTLSConfig builds the §14.1 TLS config: the minimum version from
// tls.min_version (floor 1.2), the explicit cipher list (nothing else
// is negotiated) and certificate reload on file change without a
// restart (§5.5).
func hubTLSConfig(snap *config.Config) *tls.Config {
	minVersion := uint16(tls.VersionTLS12)
	if snap.TLS.MinVersion == "1.3" {
		minVersion = uint16(tls.VersionTLS13)
	}
	reloader := &certReloader{certFile: snap.TLS.CertFile, keyFile: snap.TLS.KeyFile}
	return &tls.Config{
		MinVersion: minVersion,
		CipherSuites: []uint16{
			tls.TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256,
			tls.TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384,
			tls.TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256,
			tls.TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384,
		},
		GetCertificate: reloader.getCertificate,
	}
}

// certReloader serves the certificate pair and re-reads it when
// cert_file changes on disk (§5.5: without a restart). A reload failure
// keeps serving the previous pair.
type certReloader struct {
	mu       sync.Mutex
	certFile string
	keyFile  string
	cert     *tls.Certificate
	modTime  time.Time
}

func (c *certReloader) getCertificate(*tls.ClientHelloInfo) (*tls.Certificate, error) {
	c.mu.Lock()
	defer c.mu.Unlock()
	info, err := os.Stat(c.certFile)
	if err != nil {
		if c.cert != nil {
			return c.cert, nil
		}
		return nil, err
	}
	if c.cert != nil && !info.ModTime().After(c.modTime) {
		return c.cert, nil
	}
	cert, err := tls.LoadX509KeyPair(c.certFile, c.keyFile)
	if err != nil {
		if c.cert != nil {
			return c.cert, nil
		}
		return nil, err
	}
	c.cert = &cert
	c.modTime = info.ModTime()
	return c.cert, nil
}

// plainListenHandler serves exactly GET /healthz unauthenticated and
// answers 403 with an explanatory body on every other path (§14.1).
func plainListenHandler(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Content-Type", "application/json")
	if r.Method == http.MethodGet && r.URL.Path == "/healthz" {
		w.WriteHeader(http.StatusOK)
		fmt.Fprintln(w, `{"status":"ok"}`)
		return
	}
	w.WriteHeader(http.StatusForbidden)
	fmt.Fprintln(w, `{"error":"forbidden","message":"plain_listen serves only GET /healthz"}`)
}

// commitDisplay renders the commit for the -version line: "no-commit"
// when the build carries no git stamp (a stripped checkout, a build
// without git).
func commitDisplay() string {
	if version.Commit == "" {
		return "no-commit"
	}
	return version.Commit
}

// secondsOr converts a positive duration in seconds, else the default.
func secondsOr(seconds, def float64) time.Duration {
	if seconds > 0 {
		return time.Duration(seconds * float64(time.Second))
	}
	return time.Duration(def * float64(time.Second))
}
