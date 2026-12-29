package usage

import (
	"database/sql"
	"encoding/json"
	"fmt"
	"strings"
	"time"
)

const (
	// recordChanCap is the capacity of the async record channel (§6.5):
	// deep enough to absorb bursts, bounded so memory stays predictable.
	recordChanCap = 1024
	// journalBatchSize is the maximum number of records written per
	// transaction; under sustained load the worker batches up to this
	// many records into one SQLite transaction.
	journalBatchSize = 256
)

// Record hands one request record to the async journal worker; it never
// blocks. On a full channel (or after Close) the record is dropped and
// the `meta` drop counter increments — the response is never blocked
// (§6.5, §17.4 step 2).
func (j *Journal) Record(r Record) {
	// The worker marshals ToolCalls asynchronously; copy the slice so a
	// producer that reuses its backing array cannot race the journal.
	if len(r.ToolCalls) > 0 {
		calls := make([]string, len(r.ToolCalls))
		copy(calls, r.ToolCalls)
		r.ToolCalls = calls
	}
	if j.closed.Load() {
		j.dropRecord()
		return
	}
	select {
	case j.recCh <- r:
	default:
		j.dropRecord()
	}
}

// dropRecord counts one dropped record: the in-memory mirror plus the
// `meta` counter (§9.1). The meta write is synchronous per drop — drops
// only happen under sustained overload, where the counter matters more
// than the write cost.
func (j *Journal) dropRecord() {
	j.dropped.Add(1)
	if err := j.metaAdd(metaDropped, 1); err != nil {
		logf("usage: failed to count a dropped record: %v", err)
	}
}

// worker is the single background journal writer (§6.5): it batches the
// buffered records into one transaction each and keeps the aggregates
// and the internal windows up to date. On stop it drains whatever is
// still buffered and performs a final flush.
func (j *Journal) worker() {
	defer close(j.doneCh)
	var batch []Record
	for {
		select {
		case r := <-j.recCh:
			batch = append(batch, r)
			batch = j.drainInto(batch)
			j.flushBatch(&batch)
		case <-j.stopCh:
			for {
				select {
				case r := <-j.recCh:
					batch = append(batch, r)
					if len(batch) >= journalBatchSize {
						j.flushBatch(&batch)
					}
				default:
					j.flushBatch(&batch)
					return
				}
			}
		}
	}
}

// drainInto appends every record currently buffered without blocking,
// until the batch is full or the channel is empty.
func (j *Journal) drainInto(batch []Record) []Record {
	for len(batch) < journalBatchSize {
		select {
		case r := <-j.recCh:
			batch = append(batch, r)
		default:
			return batch
		}
	}
	return batch
}

func (j *Journal) flushBatch(batch *[]Record) {
	if len(*batch) == 0 {
		return
	}
	if err := j.writeBatch(*batch); err != nil {
		logf("usage: journal write failed (%d records): %v", len(*batch), err)
	}
	*batch = (*batch)[:0]
}

// writeBatch writes one batch of records in a single transaction: the
// raw rows of `requests` plus the aggregate upserts of agg_hour/agg_day
// (§17.4 step 4). The internal sliding windows (ring.go) are updated
// after the commit, so a failed write never pollutes them.
func (j *Journal) writeBatch(rs []Record) error {
	tx, err := j.db.Begin()
	if err != nil {
		return fmt.Errorf("usage: begin write batch: %w", err)
	}
	defer tx.Rollback()
	if err := insertRequests(tx, rs); err != nil {
		return err
	}
	if err := upsertAggregates(tx, rs); err != nil {
		return err
	}
	if err := tx.Commit(); err != nil {
		return fmt.Errorf("usage: commit write batch: %w", err)
	}
	j.win.noteRecords(rs)
	return nil
}

const insertRequestSQL = `INSERT INTO requests (
	ts, gateway, model, alias, source, status, error,
	prompt_tokens, completion_tokens, cached_tokens, tokens_estimated,
	ttft_ms, total_ms, tok_s,
	failover_from, session, reason, agent_class, paid, external,
	tool_calls, tool_blocked
) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`

func insertRequests(tx *sql.Tx, rs []Record) error {
	stmt, err := tx.Prepare(insertRequestSQL)
	if err != nil {
		return fmt.Errorf("usage: prepare request insert: %w", err)
	}
	defer stmt.Close()
	for i := range rs {
		r := &rs[i]
		var toolCalls any
		if len(r.ToolCalls) > 0 {
			b, err := json.Marshal(r.ToolCalls)
			if err != nil {
				return fmt.Errorf("usage: marshal tool calls: %w", err)
			}
			toolCalls = string(b)
		}
		var toolBlocked any
		if r.ToolBlocked != "" {
			toolBlocked = r.ToolBlocked
		}
		if _, err := stmt.Exec(
			r.TS, r.Gateway, r.Model, r.Alias, r.Source, r.Status, r.Error,
			r.PromptTokens, r.CompletionTokens, r.CachedTokens, boolInt(r.TokensEstimated),
			r.TTFTMs, r.TotalMs, r.TokS,
			r.FailoverFrom, r.Session, r.Reason, r.AgentClass, boolInt(r.Paid), boolInt(r.External),
			toolCalls, toolBlocked,
		); err != nil {
			return fmt.Errorf("usage: insert request: %w", err)
		}
	}
	return nil
}

func boolInt(b bool) int {
	if b {
		return 1
	}
	return 0
}

// isErrRecord reports whether one record counts as an error in the
// statistics: any upstream/client-visible status (>= 400) or a recorded
// transport error (status 0 with a non-empty error text). Other 4xx are
// errors here too — the health failure definition (§8.3: 5xx, 429,
// network errors) is the router's business, statistics count every
// non-success attempt.
func isErrRecord(r *Record) bool {
	return r.Status >= 400 || r.Error != ""
}

// parseToolBlocked splits the `tool_blocked` column into its parts.
//
// Storage format (defined here so batch 2B follows it): the producer
// writes "tool|rule|reason" — §6.4 journals blocked attempts with
// (name, rule, reason) and the blocks list of /api/toolcalls (B.12)
// reports all three. Splitting takes the first two pipes; a string with
// fewer parts degrades gracefully (missing parts stay empty), so older
// or hand-written rows never break the query.
func parseToolBlocked(s string) (tool, rule, reason string) {
	if s == "" {
		return "", "", ""
	}
	parts := strings.SplitN(s, "|", 3)
	switch len(parts) {
	case 3:
		return parts[0], parts[1], parts[2]
	case 2:
		return parts[0], parts[1], ""
	default:
		return "", "", parts[0]
	}
}

// localDayStart returns the unix seconds of the local midnight starting
// the local calendar day of t.
func localDayStart(t time.Time) int64 {
	return time.Date(t.Year(), t.Month(), t.Day(), 0, 0, 0, 0, t.Location()).Unix()
}

// localMonthStart returns the unix seconds of the local midnight of the
// first day of t's local month.
func localMonthStart(t time.Time) int64 {
	return time.Date(t.Year(), t.Month(), 1, 0, 0, 0, 0, t.Location()).Unix()
}

// localDayKey renders the local calendar date of t as YYYY-MM-DD (the
// probe-spend day key, §8.2).
func localDayKey(t time.Time) string {
	return fmt.Sprintf("%04d-%02d-%02d", t.Year(), int(t.Month()), t.Day())
}
