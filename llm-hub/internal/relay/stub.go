package relay

// stub.go — the batch-0 placeholder replaced by batch 3C (client.go).
// The signatures are frozen: the implementing batch keeps them, so the
// composition root never changes.

import (
	"context"
	"log/slog"
	"net/http"

	"llm-hub/internal/config"
)

// Client is the hub-side tunnel client (§11.2).
type Client struct{}

// New constructs the tunnel client. Stub: never connects.
func New(cfg config.Source, log *slog.Logger) *Client { return &Client{} }

// SetHandler sets the hub's own HTTP router — the in-process dispatch
// target of tunneled requests (§11.2).
func (c *Client) SetHandler(h http.Handler) {}

// ClientIP returns the relay-reported client IP from the request
// context ("" for direct requests, §10.1). Stub: always "".
func ClientIP(ctx context.Context) string { return "" }

// Start connects (and reconnects with backoff). Stub: no-op.
func (c *Client) Start(ctx context.Context) {}

// Stop closes the tunnel.
func (c *Client) Stop() {}

// Status reports the tunnel state. Stub: disabled.
func (c *Client) Status() Status {
	return Status{Enabled: false, Connected: false, Since: nil, URLMasked: "", LastError: ""}
}
