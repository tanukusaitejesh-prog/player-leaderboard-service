// Command gameserver simulates a dedicated game server that hosts exactly one match.
//
// Lifecycle: start -> Ready (readiness probe passes) -> /allocated from the allocator ->
// /match from the matchmaker -> play for a while -> report the result -> exit 0.
//
// If the process gets SIGTERM while a match is running, the match is lost: the server reports it
// as interrupted before exiting. That report is how CI counts interrupted matches.
package main

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"log/slog"
	"math"
	"math/rand"
	"net/http"
	"os"
	"os/signal"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"
)

type player struct {
	PlayerID string  `json:"playerId"`
	Username string  `json:"username"`
	Team     int     `json:"team"`
	Rating   float64 `json:"rating"`
}

type matchRequest struct {
	MatchID string   `json:"matchId"`
	Players []player `json:"players"`
}

type server struct {
	log       *slog.Logger
	api       string
	minPlay   time.Duration
	maxPlay   time.Duration
	allocWait time.Duration
	http      *http.Client
	exit      chan int

	mu        sync.Mutex
	match     *matchRequest
	allocated bool
	stopping  bool
}

func main() {
	log := slog.New(slog.NewJSONHandler(os.Stdout, nil)).With(
		"server", os.Getenv("GAMESERVER_NAME"), "build", os.Getenv("GAMESERVER_BUILD"))
	s := &server{
		log:       log,
		api:       env("MATCH_API", "http://leaderboard-api:8080"),
		minPlay:   envDuration("MATCH_MIN_SECONDS", 30),
		maxPlay:   envDuration("MATCH_MAX_SECONDS", 60),
		allocWait: envDuration("ALLOCATION_TIMEOUT_SECONDS", 30),
		http:      &http.Client{Timeout: 3 * time.Second},
		exit:      make(chan int, 1),
	}

	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", s.healthz)
	mux.HandleFunc("POST /allocated", s.onAllocated)
	mux.HandleFunc("POST /match", s.startMatch)
	srv := &http.Server{Addr: ":" + env("GAMESERVER_PORT", "7654"), Handler: mux, ReadHeaderTimeout: 5 * time.Second}
	go func() {
		if err := srv.ListenAndServe(); err != nil && err != http.ErrServerClosed {
			log.Error("listen", "err", err.Error())
			s.exit <- 1
		}
	}()
	log.Info("ready for allocation")

	sigs := make(chan os.Signal, 1)
	signal.Notify(sigs, syscall.SIGTERM, syscall.SIGINT)
	code := 0
	select {
	case <-sigs:
		code = s.terminate()
	case code = <-s.exit:
	}
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	_ = srv.Shutdown(ctx)
	os.Exit(code)
}

func (s *server) healthz(w http.ResponseWriter, _ *http.Request) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.stopping {
		w.WriteHeader(http.StatusServiceUnavailable)
		return
	}
	w.WriteHeader(http.StatusOK)
}

// allocated starts the allocation lease: if no match arrives in time, the matchmaker gave up on
// this server, so exit and let the Fleet replace it instead of leaking an allocated server.
func (s *server) onAllocated(w http.ResponseWriter, _ *http.Request) {
	s.mu.Lock()
	s.allocated = true
	s.mu.Unlock()
	time.AfterFunc(s.allocWait, func() {
		s.mu.Lock()
		idle := s.match == nil && !s.stopping
		s.mu.Unlock()
		if idle {
			s.log.Warn("allocated but no match arrived; exiting")
			s.exit <- 0
		}
	})
	w.WriteHeader(http.StatusNoContent)
}

func (s *server) startMatch(w http.ResponseWriter, r *http.Request) {
	var m matchRequest
	if err := json.NewDecoder(r.Body).Decode(&m); err != nil || m.MatchID == "" || len(m.Players) == 0 {
		http.Error(w, "matchId and players are required", http.StatusBadRequest)
		return
	}
	s.mu.Lock()
	switch {
	case s.stopping:
		s.mu.Unlock()
		http.Error(w, "shutting down", http.StatusServiceUnavailable)
		return
	case s.match != nil && s.match.MatchID == m.MatchID:
		s.mu.Unlock()
		w.WriteHeader(http.StatusAccepted) // a retried start for the same match
		return
	case s.match != nil:
		s.mu.Unlock()
		http.Error(w, "already hosting a match", http.StatusConflict)
		return
	}
	s.match = &m
	s.mu.Unlock()

	play := s.minPlay + time.Duration(rand.Int63n(int64(s.maxPlay-s.minPlay)+1))
	s.log.Info("match started", "match", m.MatchID, "players", len(m.Players), "duration", play.String())
	go func() {
		time.Sleep(play)
		s.mu.Lock()
		if s.stopping {
			s.mu.Unlock()
			return
		}
		s.mu.Unlock()
		winner := decideWinner(m.Players, rand.Float64())
		s.report(m.MatchID, "result", map[string]int{"winningTeam": winner}, 8)
		s.log.Info("match finished", "match", m.MatchID, "winningTeam", winner)
		s.exit <- 0
	}()
	w.WriteHeader(http.StatusAccepted)
}

// terminate handles SIGTERM. An idle server just exits. A server mid-match loses the match.
func (s *server) terminate() int {
	s.mu.Lock()
	s.stopping = true
	m := s.match
	s.mu.Unlock()
	if m == nil {
		s.log.Info("terminated while idle")
		return 0
	}
	s.log.Warn("terminated mid-match; match interrupted", "match", m.MatchID)
	s.report(m.MatchID, "interrupted", map[string]string{"reason": "server terminated"}, 3)
	return 0
}

func (s *server) report(matchID, kind string, body any, attempts int) {
	b, _ := json.Marshal(body)
	url := fmt.Sprintf("%s/api/v1/matches/%s/%s", strings.TrimRight(s.api, "/"), matchID, kind)
	for i := 0; i < attempts; i++ {
		resp, err := s.http.Post(url, "application/json", bytes.NewReader(b))
		if err == nil {
			resp.Body.Close()
			if resp.StatusCode/100 == 2 || resp.StatusCode == http.StatusConflict {
				return
			}
			err = fmt.Errorf("status %d", resp.StatusCode)
		}
		s.log.Warn("report failed", "kind", kind, "match", matchID, "attempt", i+1, "err", err.Error())
		time.Sleep(time.Duration(200*(1<<i)) * time.Millisecond)
	}
}

// decideWinner plays the match. Bots carry a hidden true skill in their username ("..._s1730"),
// which stands in for how well they actually play; the matchmaker only ever sees its own rating
// estimate. Team 0 wins with the Elo probability given the true skills.
func decideWinner(players []player, roll float64) int {
	var sum [2]float64
	var n [2]int
	for _, p := range players {
		if p.Team < 0 || p.Team > 1 {
			continue
		}
		sum[p.Team] += trueSkill(p)
		n[p.Team]++
	}
	if n[0] == 0 || n[1] == 0 {
		return 0
	}
	diff := sum[1]/float64(n[1]) - sum[0]/float64(n[0])
	pTeam0 := 1 / (1 + math.Pow(10, diff/400))
	if roll < pTeam0 {
		return 0
	}
	return 1
}

func trueSkill(p player) float64 {
	if i := strings.LastIndex(p.Username, "_s"); i >= 0 {
		if v, err := strconv.Atoi(p.Username[i+2:]); err == nil {
			return float64(v)
		}
	}
	return p.Rating
}

func env(k, def string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return def
}

func envDuration(k string, defSeconds int) time.Duration {
	v, err := strconv.Atoi(os.Getenv(k))
	if err != nil || v <= 0 {
		v = defSeconds
	}
	return time.Duration(v) * time.Second
}
