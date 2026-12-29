// Package auth holds credential verification (admin, monitor,
// proxy/class tokens), web sessions, auth throttling, masking and the
// request-context identity helpers (plan §10.1, §10.2). The batch-0
// file carries the package clause only: the three identity/masking
// functions belong to the implementing batch (the batch-1D listing
// below and §17.5), because a Go function declaration requires a body.
package auth
