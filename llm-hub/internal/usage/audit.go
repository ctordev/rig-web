package usage

import (
	"encoding/json"
	"time"
)

// Audit writes one audit row synchronously — never dropped (§10.3,
// §17.4 step 3). Every mutation under /api/* (except the documented
// exemptions) writes exactly one row through this method; the row goes
// into its own transaction immediately, independently of the async
// record worker. Actor is a credential identifier ("admin" or "web"),
// never a token value. A zero TS defaults to now; the diff is stored as
// compact JSON ({} when empty).
func (j *Journal) Audit(e AuditEntry) {
	if e.TS == 0 {
		e.TS = time.Now().Unix()
	}
	diff := "{}"
	if len(e.Diff) > 0 {
		b, err := json.Marshal(e.Diff)
		if err != nil {
			// A diff that cannot be marshalled must not lose the row:
			// the mutation still needs its audit trail (§10.3).
			logf("usage: audit diff marshal failed for %s %s: %v", e.Method, e.Path, err)
		} else {
			diff = string(b)
		}
	}
	if _, err := j.db.Exec(`INSERT INTO audit_log (ts, actor, ip, method, path, diff)
		VALUES (?, ?, ?, ?, ?, ?)`,
		e.TS, e.Actor, e.IP, e.Method, e.Path, diff); err != nil {
		logf("usage: audit write failed for %s %s: %v", e.Method, e.Path, err)
	}
}
