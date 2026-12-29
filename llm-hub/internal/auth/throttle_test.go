package auth

import (
	"fmt"
	"sync"
	"testing"
	"time"
)

func TestThrottleTenthFailureBlocks(t *testing.T) {
	th := NewThrottle(10)
	t0 := time.Date(2026, 12, 28, 12, 0, 0, 0, time.UTC)
	for i := 1; i <= 9; i++ {
		th.Fail("192.0.2.1", t0)
		if th.Blocked("192.0.2.1", t0) {
			t.Fatalf("blocked at %d failures; the threshold is 10", i)
		}
	}
	th.Fail("192.0.2.1", t0)
	if !th.Blocked("192.0.2.1", t0) {
		t.Error("the 10th failure must block the source (§10.1)")
	}
}

func TestThrottleWindowSlides(t *testing.T) {
	th := NewThrottle(10)
	t0 := time.Date(2026, 12, 28, 12, 0, 0, 0, time.UTC)
	for i := 0; i < 10; i++ {
		th.Fail("192.0.2.1", t0)
	}
	if !th.Blocked("192.0.2.1", t0.Add(59*time.Second)) {
		t.Error("the failures must stay counted inside the trailing window")
	}
	// An attempt exactly 60 s old is outside the trailing window.
	if th.Blocked("192.0.2.1", t0.Add(60*time.Second)) {
		t.Error("once every failure is older than 60 s the source unblocks")
	}
	if th.Blocked("192.0.2.1", t0.Add(61*time.Second)) {
		t.Error("a long-expired window must not block")
	}
}

func TestThrottleWindowSlidesPartially(t *testing.T) {
	th := NewThrottle(10)
	t0 := time.Date(2026, 12, 28, 12, 0, 0, 0, time.UTC)
	th.Fail("192.0.2.1", t0) // 1 failure, ages out first
	for i := 0; i < 9; i++ {
		th.Fail("192.0.2.1", t0.Add(50*time.Second)) // 9 failures, later
	}
	if !th.Blocked("192.0.2.1", t0.Add(55*time.Second)) {
		t.Error("all ten failures are inside the window at t0+55s")
	}
	// At t0+61s the t0 failure is out; nine remain → below the threshold.
	if th.Blocked("192.0.2.1", t0.Add(61*time.Second)) {
		t.Error("the window slides: the oldest failure left, nine remain (< 10)")
	}
}

func TestThrottlePerIPSolation(t *testing.T) {
	th := NewThrottle(10)
	t0 := time.Date(2026, 12, 28, 12, 0, 0, 0, time.UTC)
	for i := 0; i < 10; i++ {
		th.Fail("192.0.2.1", t0)
	}
	if !th.Blocked("192.0.2.1", t0) {
		t.Fatal("precondition: the failing source must be blocked")
	}
	if th.Blocked("192.0.2.2", t0) {
		t.Error("another source must not be blocked by another source's failures")
	}
}

func TestThrottleCustomLimit(t *testing.T) {
	th := NewThrottle(3)
	t0 := time.Date(2026, 12, 28, 12, 0, 0, 0, time.UTC)
	th.Fail("192.0.2.1", t0)
	th.Fail("192.0.2.1", t0)
	if th.Blocked("192.0.2.1", t0) {
		t.Error("two failures must not block at threshold 3")
	}
	th.Fail("192.0.2.1", t0)
	if !th.Blocked("192.0.2.1", t0) {
		t.Error("the third failure must block at threshold 3")
	}
}

func TestThrottleNonPositiveLimitDisables(t *testing.T) {
	t0 := time.Date(2026, 12, 28, 12, 0, 0, 0, time.UTC)
	for _, limit := range []int{0, -1} {
		th := NewThrottle(limit)
		for i := 0; i < 20; i++ {
			th.Fail("192.0.2.1", t0)
		}
		if th.Blocked("192.0.2.1", t0) {
			t.Error("a non-positive threshold disables throttling")
		}
	}
}

func TestThrottleSweepsEmptiedSources(t *testing.T) {
	th := NewThrottle(10)
	t0 := time.Date(2026, 12, 28, 12, 0, 0, 0, time.UTC)
	for i := 0; i < throttleIPsSoftCap+10; i++ {
		ip := fmt.Sprintf("10.0.%d.%d", i/256, i%256)
		th.Fail(ip, t0)
	}
	// An hour later every recorded failure is out of its window; one new
	// failure triggers the sweep and drops the emptied sources.
	now := t0.Add(time.Hour)
	th.Fail("192.0.2.1", now)
	th.mu.Lock()
	n := len(th.attempts)
	th.mu.Unlock()
	if n != 1 {
		t.Errorf("the sweep must drop sources whose window fully expired; %d entries remain", n)
	}
}

func TestThrottleConcurrent(t *testing.T) {
	th := NewThrottle(10)
	t0 := time.Date(2026, 12, 28, 12, 0, 0, 0, time.UTC)
	var wg sync.WaitGroup
	for g := 0; g < 8; g++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for i := 0; i < 50; i++ {
				at := t0.Add(time.Duration(i) * time.Millisecond)
				th.Fail("192.0.2.1", at)
				th.Blocked("192.0.2.1", at)
				th.Blocked("192.0.2.2", at)
			}
		}()
	}
	wg.Wait()
}
