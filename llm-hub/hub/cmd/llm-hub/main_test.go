// main_test.go — the entry-point unit tests: the plain_listen handler
// serves exactly GET /healthz unauthenticated and answers 403 with the
// explanatory envelope on everything else (§14.1).

package main

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"
)

func TestPlainListenHandler(t *testing.T) {
	// GET /healthz answers 200 with a JSON status body.
	rec := httptest.NewRecorder()
	plainListenHandler(rec, httptest.NewRequest("GET", "/healthz", nil))
	if rec.Code != http.StatusOK {
		t.Fatalf("GET /healthz = %d, want 200", rec.Code)
	}
	var healthz map[string]any
	if err := json.Unmarshal(rec.Body.Bytes(), &healthz); err != nil {
		t.Fatalf("healthz body is not JSON: %v (%q)", err, rec.Body.String())
	}
	if healthz["status"] != "ok" {
		t.Fatalf("healthz body = %v, want status ok", healthz)
	}

	// Every other path OR any non-GET method answers 403 with the
	// explanatory JSON envelope.
	cases := []struct{ method, target string }{
		{"GET", "/"},
		{"GET", "/api/status"},
		{"GET", "/v1/models"},
		{"POST", "/healthz"},
		{"PUT", "/healthz"},
		{"DELETE", "/healthz"},
		{"HEAD", "/healthz"},
		{"PATCH", "/healthz"},
	}
	for _, c := range cases {
		rec := httptest.NewRecorder()
		plainListenHandler(rec, httptest.NewRequest(c.method, c.target, nil))
		if rec.Code != http.StatusForbidden {
			t.Fatalf("%s %s = %d, want 403", c.method, c.target, rec.Code)
		}
		var eb struct {
			Error   string `json:"error"`
			Message string `json:"message"`
		}
		if err := json.Unmarshal(rec.Body.Bytes(), &eb); err != nil {
			t.Fatalf("%s %s body is not JSON: %v (%q)", c.method, c.target, err, rec.Body.String())
		}
		if eb.Error != "forbidden" || eb.Message == "" {
			t.Fatalf("%s %s envelope = %+v, want a forbidden error with a message", c.method, c.target, eb)
		}
	}
}
