// strategy.go — the five balancing strategies of §7.3 (priority,
// round_robin, least_inflight, weighted, fastest) and the EWMA state of
// the `fastest` strategy. All strategies pick over the eligible set in
// chain order; ties keep chain order.

package router

import (
	"math"
	"time"

	"llm-hub/internal/config"
)

// ewmaHalfLifeS is the EWMA half-life of the `fastest` strategy (§7.3).
const ewmaHalfLifeS = 60.0

// ewmaState is the per-gateway EWMA state of `fastest`: the observed
// value and its last update time.
type ewmaState struct {
	val  float64
	last time.Time
}

// strategyName normalises the alias strategy ("" means the §5.2 default
// "priority").
func strategyName(alias *config.Alias) string {
	if alias.Strategy == "" {
		return "priority"
	}
	return alias.Strategy
}

// pickStrategy runs the alias strategy over the eligible set and
// returns the chosen candidate.
func (r *Router) pickStrategy(alias *config.Alias, set candSet) cand {
	switch strategyName(alias) {
	case "round_robin":
		return r.pickRoundRobin(alias.ID, set)
	case "least_inflight":
		return pickLeastInflight(set)
	case "weighted":
		return r.pickWeighted(set)
	case "fastest":
		return r.pickFastest(set)
	default: // "priority" and anything unknown
		return pickPriority(set)
	}
}

// pickPriority: the first eligible element in chain order; `up` elements
// sort before `degraded` ones (§7.3, §8.3).
func pickPriority(set candSet) cand {
	for _, c := range set.all {
		if !c.degraded {
			return c
		}
	}
	return set.all[0] // all degraded: first in chain order
}

// pickRoundRobin: a carousel pointer over the eligible set (§7.3). The
// pointer is per alias and persists across requests; it is reduced over
// the current eligible-set size at every pick.
func (r *Router) pickRoundRobin(aliasID string, set candSet) cand {
	ptr := r.rrPtr[aliasID] % len(set.all)
	c := set.all[ptr]
	r.rrPtr[aliasID] = (ptr + 1) % len(set.all)
	return c
}

// pickLeastInflight: the minimum current in-flight count per gateway,
// tie → chain order (§7.3).
func pickLeastInflight(set candSet) cand {
	best := &set.all[0]
	for i := range set.all {
		if set.all[i].inflight < best.inflight {
			best = &set.all[i]
		}
	}
	return *best
}

// pickWeighted runs one smooth-WRR selection over the distinct gateways
// of the eligible set, exactly per the §7.3 pseudocode (state per
// gateway; the eligible set contributes each distinct gateway once, in
// chain order):
//
//	for every g in E:            cw[g] += w[g]
//	best = argmax(cw[g]);        tie → earliest in chain order
//	cw[best] -= sum(w[g] for g in E)
//
// The chosen gateway's variant is its first eligible variant in chain
// order (a chain may hold several models of one gateway).
func (r *Router) pickWeighted(set candSet) cand {
	type gwAcc struct {
		id    string
		w     int
		first int // index of the gateway's first eligible variant
	}
	var accs []*gwAcc
	index := map[string]*gwAcc{}
	for i, c := range set.all {
		if _, ok := index[c.gwID]; ok {
			continue
		}
		acc := &gwAcc{id: c.gwID, w: c.weight, first: i}
		index[c.gwID] = acc
		accs = append(accs, acc)
	}
	total := 0
	for _, acc := range accs {
		total += acc.w
	}
	for _, acc := range accs {
		r.wrr[acc.id] += acc.w
	}
	best := accs[0]
	for _, acc := range accs[1:] {
		if r.wrr[acc.id] > r.wrr[best.id] {
			best = acc
		}
	}
	r.wrr[best.id] -= total
	return set.all[best.first]
}

// pickFastest picks the highest EWMA of the observed generation speed
// (§7.3 `fastest`: the maximum tok/s EWMA). Gateways with no data sort
// last (chain order among themselves); ties keep chain order.
func (r *Router) pickFastest(set candSet) cand {
	bestIdx := -1
	var bestVal float64
	for i, c := range set.all {
		st, ok := r.ewma[c.gwID]
		if !ok {
			continue // no data sorts last
		}
		if bestIdx < 0 || st.val > bestVal {
			bestIdx = i
			bestVal = st.val
		}
	}
	if bestIdx < 0 {
		return set.all[0] // nobody has data: chain order
	}
	return set.all[bestIdx]
}

// noteSpeed applies the §7.3 EWMA update for one completed observation
// (real or probe) at time t:
//
//	dt = t - last_update
//	ewma += (x - ewma) * (1 - 2^(-dt/60))
//	last_update = t
//
// The first observation initialises the state. Callers hold the lock.
func (r *Router) noteSpeed(gwID string, x float64, t time.Time) {
	st := r.ewma[gwID]
	if st == nil {
		r.ewma[gwID] = &ewmaState{val: x, last: t}
		return
	}
	if d := t.Sub(st.last).Seconds(); d > 0 {
		st.val += (x - st.val) * (1 - math.Pow(2, -d/ewmaHalfLifeS))
	}
	st.last = t
}
