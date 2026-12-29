package usage

import (
	"context"
	"database/sql"
	"fmt"
	"strconv"
	"time"

	"llm-hub/internal/config"
)

// Exhausted implements router.BudgetSource (§7.5): it reports whether
// the gateway's budget is exhausted — daily tokens spent (the journal
// sums of the local day, source=real plus source=probe) at or above the
// `daily_tokens` cap, or the monthly cost (tokens × prices for the local
// month) at or above the `monthly_cost_usd` cap. A gateway without a
// budget entry is unlimited (never exhausted); null limits are unlimited
// (§5.2 policy).
func (j *Journal) Exhausted(gatewayID string) bool {
	snap := j.snapshot()
	now := time.Now()
	var usage *budgetUsage
	for _, b := range snap.Policy.Budgets {
		if b.Scope != gatewayID {
			continue
		}
		if usage == nil {
			u := j.budgetUsage(gatewayID, now)
			usage = &u
		}
		if budgetExhausted(b, *usage) {
			return true
		}
	}
	return false
}

// Budgets returns the remainder view of every `policy.budgets` entry
// (§7.5, /api/status): the daily tokens used against the cap and the
// monthly cost against the cap; -1 marks an unlimited limit.
func (j *Journal) Budgets() []BudgetStatus {
	snap := j.snapshot()
	now := time.Now()
	out := make([]BudgetStatus, 0, len(snap.Policy.Budgets))
	used := make(map[string]budgetUsage, len(snap.Policy.Budgets))
	for _, b := range snap.Policy.Budgets {
		u, ok := used[b.Scope]
		if !ok {
			u = j.budgetUsage(b.Scope, now)
			used[b.Scope] = u
		}
		st := BudgetStatus{
			Scope:               b.Scope,
			DailyTokensUsed:     u.dailyTokens,
			DailyTokensLimit:    -1,
			MonthlyCostUsedUSD:  u.monthlyCost,
			MonthlyCostLimitUSD: -1,
		}
		if b.DailyTokens != nil {
			st.DailyTokensLimit = *b.DailyTokens
		}
		if b.MonthlyCostUSD != nil {
			st.MonthlyCostLimitUSD = *b.MonthlyCostUSD
		}
		st.Exhausted = budgetExhausted(b, u)
		out = append(out, st)
	}
	return out
}

// budgetUsage is one gateway's spend against its budgets.
type budgetUsage struct {
	dailyTokens int64
	monthlyCost float64
}

func budgetExhausted(b config.Budget, u budgetUsage) bool {
	if b.DailyTokens != nil && u.dailyTokens >= *b.DailyTokens {
		return true
	}
	if b.MonthlyCostUSD != nil && u.monthlyCost >= *b.MonthlyCostUSD {
		return true
	}
	return false
}

// budgetUsage computes the gateway's daily token spend (local day,
// source=real from agg_day plus source=probe from the raw rows — §17.4
// step 6 counts both) and its monthly cost (tokens × prices for the
// local month, real plus probe).
func (j *Journal) budgetUsage(gatewayID string, now time.Time) budgetUsage {
	var u budgetUsage
	dayStart := localDayStart(now)
	dayEnd := localDayStart(now.AddDate(0, 0, 1))
	monthStart := localMonthStart(now)
	monthEnd := localMonthStart(now.AddDate(0, 1, 0))

	// Daily tokens: real from the day aggregate, probe from the raw rows.
	if err := j.db.QueryRow(`SELECT COALESCE(SUM(prompt_tokens + completion_tokens), 0)
		FROM agg_day WHERE day = ? AND gateway = ?`, dayStart, gatewayID).
		Scan(&u.dailyTokens); err != nil {
		logf("usage: budget daily tokens (%s): %v", gatewayID, err)
	}
	probeDaily, err := j.sumProbeTokens(gatewayID, dayStart, dayEnd)
	if err != nil {
		logf("usage: budget daily probe tokens (%s): %v", gatewayID, err)
	}
	u.dailyTokens += probeDaily

	// Monthly cost: per-model token sums (real from agg_day, probe from
	// the raw rows) priced at the current prices — cost is linear in the
	// token counts, so summing tokens per model is exact.
	type tokenSums struct {
		model              string
		prompt, completion int64
		cached             int64
	}
	sums := make(map[string]*tokenSums)
	rows, err := j.db.Query(`SELECT model,
		COALESCE(SUM(prompt_tokens), 0), COALESCE(SUM(completion_tokens), 0), COALESCE(SUM(cached_tokens), 0)
		FROM agg_day WHERE gateway = ? AND day >= ? AND day < ?
		GROUP BY model`, gatewayID, monthStart, monthEnd)
	if err != nil {
		logf("usage: budget monthly aggregates (%s): %v", gatewayID, err)
	} else {
		for rows.Next() {
			var t tokenSums
			if err := rows.Scan(&t.model, &t.prompt, &t.completion, &t.cached); err != nil {
				logf("usage: budget monthly scan (%s): %v", gatewayID, err)
				break
			}
			sums[t.model] = &t
		}
		if err := rows.Err(); err != nil {
			logf("usage: budget monthly rows (%s): %v", gatewayID, err)
		}
		rows.Close()
	}
	prows, err := j.db.Query(`SELECT model,
		COALESCE(SUM(prompt_tokens), 0), COALESCE(SUM(completion_tokens), 0), COALESCE(SUM(cached_tokens), 0)
		FROM requests WHERE gateway = ? AND source = 'probe' AND ts >= ? AND ts < ?
		GROUP BY model`, gatewayID, monthStart, monthEnd)
	if err != nil {
		logf("usage: budget monthly probe (%s): %v", gatewayID, err)
	} else {
		for prows.Next() {
			var t tokenSums
			if err := prows.Scan(&t.model, &t.prompt, &t.completion, &t.cached); err != nil {
				logf("usage: budget monthly probe scan (%s): %v", gatewayID, err)
				break
			}
			if s := sums[t.model]; s != nil {
				s.prompt += t.prompt
				s.completion += t.completion
				s.cached += t.cached
			} else {
				sums[t.model] = &t
			}
		}
		if err := prows.Err(); err != nil {
			logf("usage: budget monthly probe rows (%s): %v", gatewayID, err)
		}
		prows.Close()
	}
	for model, t := range sums {
		u.monthlyCost += costUSD(t.prompt, t.cached, t.completion, j.priceFor(gatewayID+"/"+model))
	}
	return u
}

// sumProbeTokens sums the probe tokens of one gateway inside [from, to).
func (j *Journal) sumProbeTokens(gatewayID string, from, to int64) (int64, error) {
	var sum int64
	err := j.db.QueryRow(`SELECT COALESCE(SUM(prompt_tokens + completion_tokens), 0)
		FROM requests WHERE gateway = ? AND source = 'probe' AND ts >= ? AND ts < ?`,
		gatewayID, from, to).Scan(&sum)
	if err != nil {
		return 0, fmt.Errorf("usage: probe token sum: %w", err)
	}
	return sum, nil
}

// SpendProbeTokens accounts probe token spend against the daily cap
// (§8.2): the `meta` probe counters reset by local date.
//
// The spend runs inside a BEGIN IMMEDIATE transaction on a pinned
// connection: the SQLite write lock is taken BEFORE the probe day is
// read. A deferred transaction cannot be used here — its read snapshot
// is established by the day read, and any concurrent commit (a worker
// batch flush, another spend, an audit or meta write) before the spend's
// own write makes the snapshot stale: SQLite then refuses the write
// immediately — SQLITE_BUSY (5) while another writer holds the lock,
// SQLITE_BUSY_SNAPSHOT (517) once the WAL has advanced past the
// snapshot. busy_timeout does not help (waiting cannot refresh a stale
// snapshot) and the refusal used to drop the spend silently,
// under-counting the daily probe cap. Under BEGIN IMMEDIATE the busy
// timeout covers the lock wait (the journal's longest transaction is one
// batch, ≤256 rows) and no writer can commit between the read and the
// write.
//
// The failure path stays log-only: the spend is dropped only when the
// write lock stays unavailable for the whole busy_timeout (5 s, set in
// the DSN) — practically unreachable given the journal's transaction
// sizes.
func (j *Journal) SpendProbeTokens(n int64) {
	if n <= 0 {
		return
	}
	today := localDayKey(time.Now())
	if err := j.spendProbeTokens(n, today); err != nil {
		logf("usage: %v", err)
	}
}

// spendProbeTokens runs one spend inside a BEGIN IMMEDIATE transaction on
// a pinned connection (see SpendProbeTokens for why the write lock must
// precede the day read). The transaction is managed manually (no
// *sql.Tx): database/sql always begins deferred transactions, and a
// deferred BEGIN would reopen the stale-snapshot window.
func (j *Journal) spendProbeTokens(n int64, today string) error {
	ctx := context.Background()
	conn, err := j.db.Conn(ctx)
	if err != nil {
		return fmt.Errorf("probe spend pin connection: %w", err)
	}
	defer conn.Close()

	if _, err := conn.ExecContext(ctx, "BEGIN IMMEDIATE"); err != nil {
		return fmt.Errorf("probe spend begin immediate: %w", err)
	}
	committed := false
	defer func() {
		if !committed {
			_, _ = conn.ExecContext(ctx, "ROLLBACK")
		}
	}()

	var day string
	err = conn.QueryRowContext(ctx, `SELECT value FROM meta WHERE key = ?`, metaProbeDay).Scan(&day)
	if err != nil && err != sql.ErrNoRows {
		return fmt.Errorf("probe spend read day: %w", err)
	}
	if err == sql.ErrNoRows || day != today {
		// New local day: restart the counter (§8.2).
		if _, err := conn.ExecContext(ctx, `INSERT OR REPLACE INTO meta (key, value) VALUES (?, ?)`, metaProbeDay, today); err != nil {
			return fmt.Errorf("probe spend set day: %w", err)
		}
		if _, err := conn.ExecContext(ctx, `INSERT OR REPLACE INTO meta (key, value) VALUES (?, ?)`, metaProbeSpent, strconv.FormatInt(n, 10)); err != nil {
			return fmt.Errorf("probe spend set spent: %w", err)
		}
	} else {
		if _, err := conn.ExecContext(ctx, `UPDATE meta SET value = CAST(value AS INTEGER) + ? WHERE key = ?`, n, metaProbeSpent); err != nil {
			return fmt.Errorf("probe spend add: %w", err)
		}
	}
	if _, err := conn.ExecContext(ctx, "COMMIT"); err != nil {
		return fmt.Errorf("probe spend commit: %w", err)
	}
	committed = true
	return nil
}

// ProbeBudgetLeft returns the probe tokens left for the current local
// day against `health.probe_daily_token_cap` (§8.2); never negative.
func (j *Journal) ProbeBudgetLeft() int64 {
	limit := j.snapshot().Health.ProbeDailyTokenCap
	today := localDayKey(time.Now())
	day, err := j.metaGet(metaProbeDay)
	if err != nil {
		logf("usage: probe left read day: %v", err)
		day = ""
	}
	spentStr, err := j.metaGet(metaProbeSpent)
	if err != nil {
		logf("usage: probe left read spent: %v", err)
		spentStr = "0"
	}
	var spent int64
	if day == today {
		spent, _ = strconv.ParseInt(spentStr, 10, 64)
	}
	left := limit - spent
	if left < 0 {
		left = 0
	}
	return left
}
