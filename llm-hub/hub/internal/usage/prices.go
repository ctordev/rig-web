package usage

import (
	"database/sql"
	"fmt"

	"llm-hub/internal/config"
)

// loadPricesFromSnapshot loads the `prices` table from the config
// snapshot at Open (§17.4 step 5) and seeds the in-memory price map the
// cost computation reads. A config reload does not re-sync the map: the
// canonical write path is SetPrices (PUT /api/stats/prices, §9.3).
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
	// Persist the snapshot prices so the table and the memory map agree
	// from the first request on (a restart without a prior SetPrices
	// still serves costs).
	tx, err := j.db.Begin()
	if err != nil {
		logf("usage: persist prices at open: %v", err)
		return
	}
	if err := writePricesTable(tx, snap.Prices); err != nil {
		tx.Rollback() // best-effort path
		logf("usage: persist prices at open: %v", err)
		return
	}
	if err := tx.Commit(); err != nil {
		logf("usage: commit prices at open: %v", err)
	}
}

// SetPrices writes the `prices` table (used by PUT /api/stats/prices,
// §9.3) and swaps the in-memory map the cost computation reads. The map
// replaces the previous one wholesale: a key absent from the new map
// loses its price (cost becomes 0 for it, §5.2 "missing entry = 0").
func (j *Journal) SetPrices(prices map[string]config.Price) error {
	next := make(map[string]config.Price, len(prices))
	for k, v := range prices {
		next[k] = v
	}
	tx, err := j.db.Begin()
	if err != nil {
		return fmt.Errorf("usage: begin set prices: %w", err)
	}
	defer tx.Rollback()
	if err := writePricesTable(tx, next); err != nil {
		return err
	}
	if err := tx.Commit(); err != nil {
		return fmt.Errorf("usage: commit set prices: %w", err)
	}
	j.pricesMu.Lock()
	j.prices = next
	j.pricesMu.Unlock()
	return nil
}

func writePricesTable(tx *sql.Tx, prices map[string]config.Price) error {
	if _, err := tx.Exec(`DELETE FROM prices`); err != nil {
		return fmt.Errorf("usage: clear prices: %w", err)
	}
	stmt, err := tx.Prepare(`INSERT INTO prices (model_key, in_per_m, out_per_m, cache_per_m)
		VALUES (?, ?, ?, ?)`)
	if err != nil {
		return fmt.Errorf("usage: prepare price insert: %w", err)
	}
	defer stmt.Close()
	for key, p := range prices {
		if _, err := stmt.Exec(key, p.InPerM, p.OutPerM, p.CachePerM); err != nil {
			return fmt.Errorf("usage: insert price %s: %w", key, err)
		}
	}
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
