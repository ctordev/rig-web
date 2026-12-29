package usage

import (
	"database/sql"
	"encoding/json"
	"fmt"
	"time"
)

// hourStart floors ts to the start of its local hour (unix seconds).
func hourStart(ts int64) int64 {
	t := time.Unix(ts, 0)
	return time.Date(t.Year(), t.Month(), t.Day(), t.Hour(), 0, 0, 0, t.Location()).Unix()
}

// aggAcc accumulates the §9.1 measures of one (hour, gateway, model)
// group while a batch is being written.
type aggAcc struct {
	requests, errors   int64
	prompt, completion int64
	cached             int64
	ttftSum            float64
	ttftCount          int64
	toksSum            float64
	toksCount          int64
}

func (a *aggAcc) add(r *Record) {
	a.requests++
	if isErrRecord(r) {
		a.errors++
	}
	a.prompt += r.PromptTokens
	a.completion += r.CompletionTokens
	a.cached += r.CachedTokens
	if r.TTFTMs > 0 {
		a.ttftSum += r.TTFTMs
		a.ttftCount++
	}
	if r.TokS > 0 {
		a.toksSum += r.TokS
		a.toksCount++
	}
}

// upsertAggregates folds one batch of records into agg_hour and agg_day
// (source=real records only — probes never enter the aggregates; the
// include_probes delta is merged from `requests` at query time). The
// batch is grouped in Go first so each (gateway, model, hour) key is
// upserted once per table.
func upsertAggregates(tx *sql.Tx, rs []Record) error {
	type key struct {
		hour    int64
		gateway string
		model   string
	}
	accs := make(map[key]*aggAcc)
	order := make([]key, 0, 16)
	for i := range rs {
		r := &rs[i]
		if r.Source == sourceProbe {
			// Aggregates cover real records only; probe rows still land
			// in `requests` (they are counted by the include_probes path
			// and by the probe budget of §8.2).
			continue
		}
		k := key{hour: hourStart(r.TS), gateway: r.Gateway, model: r.Model}
		a := accs[k]
		if a == nil {
			a = &aggAcc{}
			accs[k] = a
			order = append(order, k)
		}
		a.add(r)
	}
	if len(order) == 0 {
		return nil
	}
	const upsertSQL = `INSERT INTO %s (%s, gateway, model,
		requests, errors, prompt_tokens, completion_tokens, cached_tokens,
		ttft_sum, ttft_count, toks_sum, toks_count)
	VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
	ON CONFLICT(%s, gateway, model) DO UPDATE SET
		requests = requests + excluded.requests,
		errors = errors + excluded.errors,
		prompt_tokens = prompt_tokens + excluded.prompt_tokens,
		completion_tokens = completion_tokens + excluded.completion_tokens,
		cached_tokens = cached_tokens + excluded.cached_tokens,
		ttft_sum = ttft_sum + excluded.ttft_sum,
		ttft_count = ttft_count + excluded.ttft_count,
		toks_sum = toks_sum + excluded.toks_sum,
		toks_count = toks_count + excluded.toks_count`
	hourStmt, err := tx.Prepare(fmt.Sprintf(upsertSQL, "agg_hour", "hour", "hour"))
	if err != nil {
		return fmt.Errorf("usage: prepare agg_hour upsert: %w", err)
	}
	defer hourStmt.Close()
	dayStmt, err := tx.Prepare(fmt.Sprintf(upsertSQL, "agg_day", "day", "day"))
	if err != nil {
		return fmt.Errorf("usage: prepare agg_day upsert: %w", err)
	}
	defer dayStmt.Close()
	for _, k := range order {
		a := accs[k]
		args := []any{
			k.hour, k.gateway, k.model,
			a.requests, a.errors, a.prompt, a.completion, a.cached,
			a.ttftSum, a.ttftCount, a.toksSum, a.toksCount,
		}
		if _, err := hourStmt.Exec(args...); err != nil {
			return fmt.Errorf("usage: upsert agg_hour: %w", err)
		}
		dayArgs := append([]any{dayStartOf(k.hour)}, args[1:]...)
		if _, err := dayStmt.Exec(dayArgs...); err != nil {
			return fmt.Errorf("usage: upsert agg_day: %w", err)
		}
	}
	return nil
}

// sourceReal / sourceProbe are the `requests.source` values (§9.1).
const (
	sourceReal  = "real"
	sourceProbe = "probe"
)

// dayStartOf returns the local midnight of the local day containing the
// given hour-start unix seconds.
func dayStartOf(hourTS int64) int64 {
	return localDayStart(time.Unix(hourTS, 0))
}

// aggRow is one row of the agg_hour read side (§17.4 step 4: the
// statistics queries read the aggregates, not the raw rows).
type aggRow struct {
	hour                       int64
	gateway, model             string
	requests, errors           int64
	prompt, completion, cached int64
	ttftSum                    float64
	ttftCount                  int64
	toksSum                    float64
	toksCount                  int64
}

// queryAggHour reads the agg_hour rows overlapping [from, to).
func (j *Journal) queryAggHour(from, to int64) ([]aggRow, error) {
	rows, err := j.db.Query(`SELECT hour, gateway, model, requests, errors,
		prompt_tokens, completion_tokens, cached_tokens,
		ttft_sum, ttft_count, toks_sum, toks_count
		FROM agg_hour WHERE hour >= ? AND hour < ?`, from, to)
	if err != nil {
		return nil, fmt.Errorf("usage: query agg_hour: %w", err)
	}
	defer rows.Close()
	var out []aggRow
	for rows.Next() {
		var r aggRow
		if err := rows.Scan(&r.hour, &r.gateway, &r.model, &r.requests, &r.errors,
			&r.prompt, &r.completion, &r.cached,
			&r.ttftSum, &r.ttftCount, &r.toksSum, &r.toksCount); err != nil {
			return nil, fmt.Errorf("usage: scan agg_hour: %w", err)
		}
		out = append(out, r)
	}
	if err := rows.Err(); err != nil {
		return nil, fmt.Errorf("usage: query agg_hour: %w", err)
	}
	return out, nil
}

// rawGroup is one (gateway, model, agent class, external, paid) group of
// raw request rows — the dimensions the aggregates do not carry
// (failovers, external share, class breakdown). The measure sums ride
// along because the external share and the class breakdown need cost.
type rawGroup struct {
	gateway, model, class string
	external, paid        bool
	requests              int64
	prompt, completion    int64
	cached                int64
	toksSum               float64
	toksCount             int64
	failovers             int64
}

// queryAuxGroups reads the raw request rows of [from, to) grouped by the
// dimensions the aggregates lack. sources selects which records count:
// always {"real"}; {"real", "probe"} only when the caller explicitly
// wants the probe delta merged (the aggregates stay real-only).
func (j *Journal) queryAuxGroups(from, to int64, sources []string) ([]rawGroup, error) {
	cond := "source IN (" + placeholders(len(sources)) + ")"
	args := make([]any, 0, len(sources)+2)
	args = append(args, from, to)
	for _, s := range sources {
		args = append(args, s)
	}
	rows, err := j.db.Query(`SELECT gateway, model, agent_class, external, paid,
		COUNT(*),
		COALESCE(SUM(prompt_tokens), 0),
		COALESCE(SUM(completion_tokens), 0),
		COALESCE(SUM(cached_tokens), 0),
		SUM(CASE WHEN failover_from <> '' THEN 1 ELSE 0 END),
		COALESCE(SUM(CASE WHEN tok_s > 0 THEN tok_s END), 0),
		COALESCE(SUM(CASE WHEN tok_s > 0 THEN 1 ELSE 0 END), 0)
		FROM requests WHERE ts >= ? AND ts < ? AND `+cond+`
		GROUP BY gateway, model, agent_class, external, paid`, args...)
	if err != nil {
		return nil, fmt.Errorf("usage: query request groups: %w", err)
	}
	defer rows.Close()
	var out []rawGroup
	for rows.Next() {
		var g rawGroup
		if err := rows.Scan(&g.gateway, &g.model, &g.class, &g.external, &g.paid,
			&g.requests, &g.prompt, &g.completion, &g.cached, &g.failovers,
			&g.toksSum, &g.toksCount); err != nil {
			return nil, fmt.Errorf("usage: scan request groups: %w", err)
		}
		out = append(out, g)
	}
	if err := rows.Err(); err != nil {
		return nil, fmt.Errorf("usage: query request groups: %w", err)
	}
	return out, nil
}

// queryProbeRows reads the probe rows of [from, to) — the include_probes
// delta (§9.3). Probe volume is bounded by design (one request per model
// per probe interval, §8.2), so this raw read stays small; everything
// else in the statistics path reads the aggregates.
func (j *Journal) queryProbeRows(from, to int64) ([]Record, error) {
	rows, err := j.db.Query(`SELECT ts, gateway, model, alias, source, status, error,
		prompt_tokens, completion_tokens, cached_tokens, tokens_estimated,
		ttft_ms, total_ms, tok_s, failover_from, session, reason, agent_class,
		paid, external, tool_calls, tool_blocked
		FROM requests WHERE ts >= ? AND ts < ? AND source = ?`,
		from, to, sourceProbe)
	if err != nil {
		return nil, fmt.Errorf("usage: query probe rows: %w", err)
	}
	defer rows.Close()
	var out []Record
	for rows.Next() {
		var r Record
		var estimated, paid, external int
		var toolCalls, toolBlocked *string
		if err := rows.Scan(&r.TS, &r.Gateway, &r.Model, &r.Alias, &r.Source, &r.Status, &r.Error,
			&r.PromptTokens, &r.CompletionTokens, &r.CachedTokens, &estimated,
			&r.TTFTMs, &r.TotalMs, &r.TokS, &r.FailoverFrom, &r.Session, &r.Reason, &r.AgentClass,
			&paid, &external, &toolCalls, &toolBlocked); err != nil {
			return nil, fmt.Errorf("usage: scan probe rows: %w", err)
		}
		r.TokensEstimated = estimated != 0
		r.Paid = paid != 0
		r.External = external != 0
		if toolCalls != nil && *toolCalls != "" {
			if err := json.Unmarshal([]byte(*toolCalls), &r.ToolCalls); err != nil {
				return nil, fmt.Errorf("usage: decode probe tool calls: %w", err)
			}
		}
		if toolBlocked != nil {
			r.ToolBlocked = *toolBlocked
		}
		out = append(out, r)
	}
	if err := rows.Err(); err != nil {
		return nil, fmt.Errorf("usage: query probe rows: %w", err)
	}
	return out, nil
}

func placeholders(n int) string {
	s := ""
	for i := 0; i < n; i++ {
		if i > 0 {
			s += ", "
		}
		s += "?"
	}
	return s
}
