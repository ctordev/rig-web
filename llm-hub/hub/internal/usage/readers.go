package usage

// readers.go — the read side of the two stores batch 1C shipped with a
// write side only (plan §17.9 batch 3A sanctioned extension): the
// prices table and the audit log. Both methods are sanctioned
// extensions of the usage package's exported surface (A.3 fence plus
// exactly these two names); every batch-1 usage file stays
// byte-identical.

import (
	"encoding/json"
	"llm-hub/internal/config"
)

// Prices returns the current price table (empty map when unset).
// Read side of the prices store; SetPrices is the write side.
// Sanctioned extension of batch 3A (GET /api/stats/prices).
func (j *Journal) Prices() map[string]config.Price {
	j.pricesMu.RLock()
	defer j.pricesMu.RUnlock()
	out := make(map[string]config.Price, len(j.prices))
	for k, v := range j.prices {
		out[k] = v
	}
	return out
}

// AuditRows returns the newest audit rows, newest first, at most
// limit rows. Read side of the audit log; Audit is the write side.
// Sanctioned extension of batch 3A (GET /api/audit).
//
// Rows sharing a timestamp keep insertion order reversed (the id
// tie-break), so the newest row of a same-second batch comes first. A
// row whose stored diff cannot be decoded reports an empty diff — the
// audit trail is read-only here and never fails on a legacy row.
func (j *Journal) AuditRows(limit int) []AuditEntry {
	if limit <= 0 {
		return []AuditEntry{}
	}
	rows, err := j.db.Query(`SELECT ts, actor, ip, method, path, diff
		FROM audit_log ORDER BY ts DESC, id DESC LIMIT ?`, limit)
	if err != nil {
		logf("usage: audit rows query: %v", err)
		return []AuditEntry{}
	}
	defer rows.Close()
	out := make([]AuditEntry, 0, limit)
	for rows.Next() {
		var (
			e    AuditEntry
			diff string
		)
		if err := rows.Scan(&e.TS, &e.Actor, &e.IP, &e.Method, &e.Path, &diff); err != nil {
			logf("usage: audit rows scan: %v", err)
			return out
		}
		e.Diff = map[string]DiffField{}
		if diff != "" {
			if err := json.Unmarshal([]byte(diff), &e.Diff); err != nil {
				logf("usage: audit row %d: undecodable diff (%v)", e.TS, err)
				e.Diff = map[string]DiffField{}
			}
		}
		out = append(out, e)
	}
	if err := rows.Err(); err != nil {
		logf("usage: audit rows: %v", err)
	}
	return out
}
