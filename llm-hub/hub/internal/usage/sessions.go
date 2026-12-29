package usage

import (
	"sort"
	"time"
)

// sessionsLimit caps the top-dialog list (§9.1: window aggregates over
// the masked hash prefixes — the plan fixes no size; 100 keeps the
// payload bounded for every window).
const sessionsLimit = 100

// SessionAggregates returns the top dialogs of the query window (§9.1,
// §17.4 step 7): requests, tokens and cost per masked hash prefix, no
// content. The alias and the agent class come from the most recent row
// of each session. Rows without a session prefix (session affinity off,
// §7.1) are excluded. include_probes is honored like everywhere else.
func (j *Journal) SessionAggregates(q StatsQuery) []SessionAggregate {
	now := time.Now()
	from, to, _, err := resolveWindow(q, now)
	if err != nil {
		logf("usage: session aggregates: %v", err)
		return []SessionAggregate{}
	}
	sources := []string{sourceReal}
	if q.IncludeProbes {
		sources = append(sources, sourceProbe)
	}
	cond := "source IN (" + placeholders(len(sources)) + ")"
	args := make([]any, 0, len(sources)+2)
	args = append(args, from, to)
	for _, s := range sources {
		args = append(args, s)
	}
	rows, err := j.db.Query(`SELECT session, gateway, model, alias, agent_class,
		MAX(ts), COUNT(*),
		COALESCE(SUM(prompt_tokens), 0), COALESCE(SUM(completion_tokens), 0), COALESCE(SUM(cached_tokens), 0)
		FROM requests
		WHERE ts >= ? AND ts < ? AND session <> '' AND `+cond+`
		GROUP BY session, gateway, model, alias, agent_class`, args...)
	if err != nil {
		logf("usage: session aggregates query: %v", err)
		return []SessionAggregate{}
	}
	defer rows.Close()

	type sessAcc struct {
		sa     SessionAggregate
		lastTS int64
	}
	accs := make(map[string]*sessAcc)
	for rows.Next() {
		var (
			session                                   string
			gateway, model, alias, class              string
			lastTS, count, prompt, completion, cached int64
		)
		if err := rows.Scan(&session, &gateway, &model, &alias, &class,
			&lastTS, &count, &prompt, &completion, &cached); err != nil {
			logf("usage: session aggregates scan: %v", err)
			return []SessionAggregate{}
		}
		a := accs[session]
		if a == nil {
			a = &sessAcc{sa: SessionAggregate{Session: session}}
			accs[session] = a
		}
		a.sa.Requests += count
		a.sa.Tokens += prompt + completion
		a.sa.CostUSD += costUSD(prompt, cached, completion, j.priceFor(gateway+"/"+model))
		if lastTS >= a.lastTS {
			a.lastTS = lastTS
			a.sa.Alias = alias
			a.sa.Class = class
		}
	}
	if err := rows.Err(); err != nil {
		logf("usage: session aggregates rows: %v", err)
	}

	out := make([]SessionAggregate, 0, len(accs))
	for _, a := range accs {
		out = append(out, a.sa)
	}
	sort.Slice(out, func(i, k int) bool {
		if out[i].Requests != out[k].Requests {
			return out[i].Requests > out[k].Requests
		}
		if out[i].Tokens != out[k].Tokens {
			return out[i].Tokens > out[k].Tokens
		}
		return out[i].Session < out[k].Session
	})
	if len(out) > sessionsLimit {
		out = out[:sessionsLimit]
	}
	return out
}
