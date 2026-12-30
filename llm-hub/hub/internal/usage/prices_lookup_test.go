// prices_lookup_test.go — the per-gateway price lookup (owner decision
// 2026-12-30: «цены задаются под каждую модель каждого шлюза»): the
// qualified "gateway/model" key wins, a bare model key is the default
// for gateways without their own price, a missing entry costs 0.

package usage

import (
	"testing"
	"time"

	"llm-hub/internal/config"
)

// TestPriceForPairBeatsBare: the lookup contract of priceFor — the pair
// key wins over a bare key of the same model name; the bare key is the
// fallback for gateways without their own price; a fully missing entry
// is the zero price (§5.2: missing entry = 0).
func TestPriceForPairBeatsBare(t *testing.T) {
	cfg := testConfig()
	cfg.Prices = map[string]config.Price{
		"model-pro":           {InPerM: 1.0, OutPerM: 2.0, CachePerM: 0.1},
		"gateway-a/model-pro": {InPerM: 3.0, OutPerM: 15.0, CachePerM: 0.3},
	}
	j, _ := newTestJournal(t, cfg)

	// The pair key wins over the bare key of the same model name.
	if p := j.priceFor("gateway-a", "model-pro"); p != (config.Price{InPerM: 3.0, OutPerM: 15.0, CachePerM: 0.3}) {
		t.Errorf("pair price = %v, want the gateway-a entry", p)
	}
	// A gateway without its own price falls back to the bare key.
	if p := j.priceFor("gateway-b", "model-pro"); p != (config.Price{InPerM: 1.0, OutPerM: 2.0, CachePerM: 0.1}) {
		t.Errorf("bare fallback = %v, want the bare model-pro entry", p)
	}
	// A model with neither a pair key nor a bare key costs 0.
	if p := j.priceFor("gateway-b", "model-x"); p != (config.Price{}) {
		t.Errorf("missing price = %v, want zero", p)
	}
}

// TestPriceBareFallbackStatsCost: the fallback reaches the stats cost
// path — a bare key prices every gateway that has no pair entry of its
// own, the pair entry wins where it exists, and the totals add up. The
// by-model breakdown keeps the qualified «gateway/model» keys
// unchanged.
func TestPriceBareFallbackStatsCost(t *testing.T) {
	cfg := testConfig()
	cfg.Prices = map[string]config.Price{
		"model-pro":           {InPerM: 1.0, OutPerM: 2.0, CachePerM: 0.0},
		"gateway-a/model-pro": {InPerM: 3.0, OutPerM: 15.0, CachePerM: 0.0},
	}
	j, _ := newTestJournal(t, cfg)
	now := time.Now().Unix()
	seedRecords(t, j,
		Record{TS: now, Gateway: "gateway-a", Model: "model-pro", Source: "real", Status: 200,
			PromptTokens: 1_000_000, CompletionTokens: 1_000_000},
		Record{TS: now, Gateway: "gateway-b", Model: "model-pro", Source: "real", Status: 200,
			PromptTokens: 1_000_000, CompletionTokens: 1_000_000},
	)

	res, err := j.Stats(StatsQuery{Window: "today"})
	if err != nil {
		t.Fatalf("Stats: %v", err)
	}
	// gateway-a bills at the pair price (3 + 15), gateway-b falls back
	// to the bare default (1 + 2): the total is 21.
	if diff := res.Totals.CostUSD - 21.0; diff > 1e-9 || diff < -1e-9 {
		t.Errorf("totals cost = %v, want 21", res.Totals.CostUSD)
	}
	cost := map[string]float64{}
	for _, m := range res.ByModel {
		cost[m.Model] = m.CostUSD
	}
	if diff := cost["gateway-a/model-pro"] - 18.0; diff > 1e-9 || diff < -1e-9 {
		t.Errorf("gateway-a/model-pro cost = %v, want 18 (the pair price)", cost["gateway-a/model-pro"])
	}
	if diff := cost["gateway-b/model-pro"] - 3.0; diff > 1e-9 || diff < -1e-9 {
		t.Errorf("gateway-b/model-pro cost = %v, want 3 (the bare fallback)", cost["gateway-b/model-pro"])
	}
}
