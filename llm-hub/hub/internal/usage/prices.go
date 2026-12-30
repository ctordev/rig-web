package usage

import (
	"llm-hub/internal/config"
)

// loadPricesFromSnapshot seeds the in-memory price map the cost
// computation reads from the config snapshot at Open (§17.4 step 5).
// The config file is the single source of truth for prices: a restart
// re-seeds the map from the snapshot (a restart without a prior
// SetPrices still serves costs); a config reload does not re-sync the
// map — the canonical write path is SetPrices (PUT /api/stats/prices,
// §9.3), which swaps the map right after the config file was written.
func (j *Journal) loadPricesFromSnapshot() {
	snap := j.snapshot()
	if len(snap.Prices) == 0 {
		return
	}
	prices := make(map[string]config.Price, len(snap.Prices))
	for k, v := range snap.Prices {
		prices[k] = v
	}
	j.pricesMu.Lock()
	j.prices = prices
	j.pricesMu.Unlock()
}

// SetPrices swaps the in-memory price map the cost computation reads
// (used by PUT /api/stats/prices, §9.3, right after the config file was
// written). The map replaces the previous one wholesale: a key absent
// from the new map loses its price (cost becomes 0 for it, §5.2
// "missing entry = 0"). Prices have no table of their own — the config
// snapshot is the source of truth — so the swap cannot fail; the error
// return is kept for the exported contract.
func (j *Journal) SetPrices(prices map[string]config.Price) error {
	next := make(map[string]config.Price, len(prices))
	for k, v := range prices {
		next[k] = v
	}
	j.pricesMu.Lock()
	j.prices = next
	j.pricesMu.Unlock()
	return nil
}

// priceFor returns the price entry of one (gateway, model) pair
// (owner decision 2026-12-30: prices are set per model of each gateway,
// not one per model name): the qualified "gateway/model" key wins; a
// bare model key is the default for gateways without their own price; a
// missing entry is the zero price (§5.2: missing entry = 0).
func (j *Journal) priceFor(gateway, model string) config.Price {
	j.pricesMu.RLock()
	defer j.pricesMu.RUnlock()
	if p, ok := j.prices[gateway+"/"+model]; ok {
		return p
	}
	return j.prices[model]
}

// costUSD computes the USD cost of one token triple at the given price
// (§5.2 prices: USD per million tokens; cached tokens are a subset of
// prompt tokens and are priced at the cache rate instead of the input
// rate).
func costUSD(prompt, cached, completion int64, p config.Price) float64 {
	input := prompt - cached
	if input < 0 {
		input = 0
	}
	return (float64(input)*p.InPerM + float64(cached)*p.CachePerM + float64(completion)*p.OutPerM) / 1e6
}

// tokensOf is the wire "tokens" measure of one record: prompt plus
// completion (cached tokens are a subset of prompt and counted once).
func tokensOf(r *Record) int64 {
	return r.PromptTokens + r.CompletionTokens
}
