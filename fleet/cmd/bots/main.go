// Command bots simulates players: each bot registers, joins the matchmaking queue, waits for its
// match to finish, and queues again. Bots have a hidden true skill (in their username) that only
// the game server uses to decide results, so the matchmaker's ratings can be checked against it.
//
// Every 30 s, and on exit, it prints one JSON line with what the bots saw. CI reads these as a
// second count of interrupted matches, independent of the matchmaker's own numbers.
package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"math"
	"math/rand"
	"net/http"
	"os"
	"os/signal"
	"sort"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"
)

type stats struct {
	mu             sync.Mutex
	Matched        int       `json:"matched"`
	Completed      int       `json:"completed"`
	Interrupted    int       `json:"interrupted"`
	Failed         int       `json:"failed"`
	TicketTimeouts int       `json:"ticketTimeouts"`
	MatchTimeouts  int       `json:"matchTimeouts"`
	Errors         int       `json:"errors"`
	waits          []float64 // seconds from queue to match
}

func (s *stats) add(f func(*stats)) {
	s.mu.Lock()
	defer s.mu.Unlock()
	f(s)
}

func (s *stats) snapshot(bots int, final bool) map[string]any {
	s.mu.Lock()
	defer s.mu.Unlock()
	w := append([]float64(nil), s.waits...)
	sort.Float64s(w)
	return map[string]any{
		"type": "bots-summary", "final": final, "bots": bots, "time": time.Now().UTC().Format(time.RFC3339),
		"matched": s.Matched, "completed": s.Completed, "interrupted": s.Interrupted, "failed": s.Failed,
		"ticketTimeouts": s.TicketTimeouts, "matchTimeouts": s.MatchTimeouts, "errors": s.Errors,
		"waitP50Seconds": pct(w, 0.50), "waitP95Seconds": pct(w, 0.95),
	}
}

func pct(sorted []float64, p float64) float64 {
	if len(sorted) == 0 {
		return 0
	}
	i := int(math.Ceil(p*float64(len(sorted)))) - 1
	if i < 0 {
		i = 0
	}
	return math.Round(sorted[i]*100) / 100
}

type client struct {
	base string
	http *http.Client
}

func (c *client) do(ctx context.Context, method, path string, body, out any) (int, error) {
	var rdr *bytes.Reader
	if body != nil {
		b, _ := json.Marshal(body)
		rdr = bytes.NewReader(b)
	} else {
		rdr = bytes.NewReader(nil)
	}
	req, err := http.NewRequestWithContext(ctx, method, c.base+path, rdr)
	if err != nil {
		return 0, err
	}
	req.Header.Set("Content-Type", "application/json")
	resp, err := c.http.Do(req)
	if err != nil {
		return 0, err
	}
	defer resp.Body.Close()
	if out != nil && resp.StatusCode/100 == 2 {
		if err := json.NewDecoder(resp.Body).Decode(out); err != nil {
			return resp.StatusCode, err
		}
	}
	return resp.StatusCode, nil
}

func main() {
	log := slog.New(slog.NewJSONHandler(os.Stderr, nil))
	n := envInt("BOTS", 50)
	regions := strings.Split(env("REGIONS", "eu,na"), ",")
	c := &client{base: strings.TrimRight(env("API", "http://leaderboard-api:8080"), "/"), http: &http.Client{Timeout: 5 * time.Second}}

	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGTERM, syscall.SIGINT)
	defer stop()

	host := os.Getenv("HOSTNAME")
	if i := strings.LastIndex(host, "-"); i >= 0 {
		host = host[i+1:]
	}
	if len(host) > 5 {
		host = host[len(host)-5:]
	}
	stamp := time.Now().Unix() % 100000

	st := &stats{}
	var wg sync.WaitGroup
	for i := 0; i < n; i++ {
		wg.Add(1)
		go func(i int) {
			defer wg.Done()
			rng := rand.New(rand.NewSource(time.Now().UnixNano() + int64(i)))
			skill := int(math.Max(600, math.Min(2400, 1500+300*rng.NormFloat64())))
			name := fmt.Sprintf("b%s%d_%d_s%d", host, stamp, i, skill)
			region := regions[i%len(regions)]
			// Stagger start-up so 50 bots don't register in the same millisecond.
			sleep(ctx, time.Duration(rng.Intn(5000))*time.Millisecond)
			runBot(ctx, c, st, log, rng, name, region)
		}(i)
	}

	ticker := time.NewTicker(30 * time.Second)
	defer ticker.Stop()
	out := json.NewEncoder(os.Stdout)
	for {
		select {
		case <-ticker.C:
			_ = out.Encode(st.snapshot(n, false))
		case <-ctx.Done():
			wg.Wait()
			_ = out.Encode(st.snapshot(n, true))
			return
		}
	}
}

func runBot(ctx context.Context, c *client, st *stats, log *slog.Logger, rng *rand.Rand, name, region string) {
	var p struct {
		ID string `json:"id"`
	}
	for p.ID == "" {
		if code, err := c.do(ctx, http.MethodPost, "/api/v1/players", map[string]string{"username": name}, &p); err != nil || code != 201 {
			if ctx.Err() != nil {
				return
			}
			st.add(func(s *stats) { s.Errors++ })
			sleep(ctx, 2*time.Second)
		}
	}

	for ctx.Err() == nil {
		matchID, waited, err := queue(ctx, c, p.ID, region)
		switch {
		case ctx.Err() != nil:
			return
		case errors.Is(err, errTimeout):
			st.add(func(s *stats) { s.TicketTimeouts++ })
			continue
		case err != nil:
			st.add(func(s *stats) { s.Errors++ })
			sleep(ctx, 2*time.Second)
			continue
		}
		st.add(func(s *stats) { s.Matched++; s.waits = append(s.waits, waited.Seconds()) })

		outcome, err := awaitMatch(ctx, c, matchID)
		if ctx.Err() != nil {
			return
		}
		st.add(func(s *stats) {
			switch {
			case errors.Is(err, errTimeout):
				s.MatchTimeouts++
			case err != nil:
				s.Errors++
			case outcome == "COMPLETED":
				s.Completed++
			case outcome == "INTERRUPTED":
				s.Interrupted++
			case outcome == "FAILED":
				s.Failed++
			}
		})
		if outcome == "INTERRUPTED" {
			log.Info("match interrupted", "bot", name, "match", matchID)
		}
		sleep(ctx, time.Duration(1000+rng.Intn(3000))*time.Millisecond) // back to the menu
	}
}

var errTimeout = errors.New("timed out")

func queue(ctx context.Context, c *client, playerID, region string) (string, time.Duration, error) {
	start := time.Now()
	var t struct {
		ID      string `json:"id"`
		Status  string `json:"status"`
		MatchID string `json:"matchId"`
	}
	code, err := c.do(ctx, http.MethodPost, "/api/v1/matchmaking/tickets",
		map[string]string{"playerId": playerID, "region": region}, &t)
	if err != nil {
		return "", 0, err
	}
	if code != 201 {
		return "", 0, fmt.Errorf("enqueue: status %d", code)
	}
	deadline := time.Now().Add(3 * time.Minute)
	for time.Now().Before(deadline) {
		sleep(ctx, time.Second)
		if ctx.Err() != nil {
			return "", 0, ctx.Err()
		}
		if _, err := c.do(ctx, http.MethodGet, "/api/v1/matchmaking/tickets/"+t.ID, nil, &t); err != nil {
			continue
		}
		switch t.Status {
		case "MATCHED":
			return t.MatchID, time.Since(start), nil
		case "CANCELLED":
			return "", 0, errors.New("ticket cancelled")
		}
	}
	_, _ = c.do(ctx, http.MethodDelete, "/api/v1/matchmaking/tickets/"+t.ID, nil, nil)
	return "", 0, errTimeout
}

func awaitMatch(ctx context.Context, c *client, matchID string) (string, error) {
	var m struct {
		Status string `json:"status"`
	}
	deadline := time.Now().Add(5 * time.Minute)
	for time.Now().Before(deadline) {
		sleep(ctx, 2*time.Second)
		if ctx.Err() != nil {
			return "", ctx.Err()
		}
		if _, err := c.do(ctx, http.MethodGet, "/api/v1/matches/"+matchID, nil, &m); err != nil {
			continue
		}
		switch m.Status {
		case "COMPLETED", "INTERRUPTED", "FAILED":
			return m.Status, nil
		}
	}
	return "", errTimeout
}

func sleep(ctx context.Context, d time.Duration) {
	select {
	case <-ctx.Done():
	case <-time.After(d):
	}
}

func env(k, def string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return def
}

func envInt(k string, def int) int {
	if v, err := strconv.Atoi(os.Getenv(k)); err == nil && v > 0 {
		return v
	}
	return def
}
