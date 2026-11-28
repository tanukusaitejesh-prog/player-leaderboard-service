// Package allocator hands Ready game servers to matches.
//
// Allocation is a compare-and-swap on the GameServer's status: the update carries the
// resourceVersion that was read, so if two matchmakers (or a matchmaker and the Fleet controller
// deleting an idle server) race for the same server, exactly one wins and the other moves on to
// the next candidate. No server is ever handed to two matches.
package allocator

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"math/rand"
	"net/http"
	"sort"
	"time"

	"github.com/prometheus/client_golang/prometheus"
	apierrors "k8s.io/apimachinery/pkg/api/errors"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"sigs.k8s.io/controller-runtime/pkg/client"
	"sigs.k8s.io/controller-runtime/pkg/log"
	"sigs.k8s.io/controller-runtime/pkg/metrics"

	gamesv1 "github.com/tanukusaitejesh-prog/player-leaderboard-service/fleet/api/v1alpha1"
	"github.com/tanukusaitejesh-prog/player-leaderboard-service/fleet/internal/controller"
)

var (
	// ErrNoServers means the fleet has no Ready server right now. Callers should retry with backoff.
	ErrNoServers = errors.New("no ready game servers")
	// ErrNoFleet means the requested fleet does not exist.
	ErrNoFleet = errors.New("fleet not found")

	allocations = prometheus.NewCounterVec(prometheus.CounterOpts{
		Name: "fleet_allocations_total",
		Help: "Allocation requests by result.",
	}, []string{"result"})
	conflicts = prometheus.NewCounter(prometheus.CounterOpts{
		Name: "fleet_allocation_conflicts_total",
		Help: "Candidates lost to a concurrent update (another allocation or a delete).",
	})
)

func init() {
	metrics.Registry.MustRegister(allocations, conflicts)
}

// Allocation is the server a match was given.
type Allocation struct {
	Name    string `json:"name"`
	Address string `json:"address"`
	Port    int32  `json:"port"`
	Node    string `json:"node"`
	Build   string `json:"build"`
}

// Allocator allocates GameServers from Fleets in one namespace.
type Allocator struct {
	Client    client.Client
	Namespace string
	// Notify tells the server it has been allocated. The server starts a timer and exits if no
	// match arrives, so a matchmaker that dies mid-handshake can't leak an allocated server.
	Notify func(ctx context.Context, a Allocation, matchID string) error
	// MaxCandidates bounds how many servers one request tries before giving up.
	MaxCandidates int
}

// Allocate marks one Ready server of the fleet as Allocated to matchID.
func (a *Allocator) Allocate(ctx context.Context, fleetName, matchID string) (*Allocation, error) {
	var fleet gamesv1.Fleet
	if err := a.Client.Get(ctx, client.ObjectKey{Namespace: a.Namespace, Name: fleetName}, &fleet); err != nil {
		if apierrors.IsNotFound(err) {
			allocations.WithLabelValues("no_fleet").Inc()
			return nil, ErrNoFleet
		}
		return nil, err
	}
	var list gamesv1.GameServerList
	if err := a.Client.List(ctx, &list, client.InNamespace(a.Namespace),
		client.MatchingLabels{gamesv1.LabelFleet: fleetName}); err != nil {
		return nil, err
	}

	// Never hand out a server on a cordoned node: the node is being drained, the operator is about
	// to move that server off it, and a match started there would hold the drain up.
	cordoned, err := controller.CordonedNodes(ctx, a.Client)
	if err != nil {
		return nil, err
	}
	candidates := rank(list.Items, controller.TemplateHash(fleet.Spec.Template), cordoned)
	limit := a.MaxCandidates
	if limit <= 0 {
		limit = 8
	}
	for i := 0; i < len(candidates) && i < limit; i++ {
		gs := candidates[i].DeepCopy()
		gs.Status.State = gamesv1.StateAllocated
		gs.Status.MatchID = matchID
		now := metav1.Now()
		gs.Status.AllocatedAt = &now
		if err := a.Client.Status().Update(ctx, gs); err != nil {
			if apierrors.IsConflict(err) || apierrors.IsNotFound(err) {
				conflicts.Inc()
				continue
			}
			return nil, err
		}
		alloc := Allocation{
			Name: gs.Name, Address: gs.Status.Address, Port: gs.Status.Port,
			Node: gs.Status.NodeName, Build: gs.Labels[gamesv1.LabelTemplateHash],
		}
		if a.Notify != nil {
			if err := a.Notify(ctx, alloc, matchID); err != nil {
				// The server didn't answer the handshake. Retire it and try the next one.
				log.FromContext(ctx).Info("allocation handshake failed", "server", gs.Name, "err", err.Error())
				gs.Status.State, gs.Status.Reason = gamesv1.StateError, "allocation handshake failed"
				_ = a.Client.Status().Update(ctx, gs)
				continue
			}
		}
		allocations.WithLabelValues("allocated").Inc()
		return &alloc, nil
	}
	allocations.WithLabelValues("no_servers").Inc()
	return nil, ErrNoServers
}

// rank orders Ready servers for allocation: servers on the current build first, then servers on
// the nodes that already host the most matches ("packed"), so lightly used nodes drain and can be
// scaled away. Servers on cordoned nodes are left out. Packing alone would prefer them: the node
// being drained is usually the busiest. Ties are shuffled so concurrent requests don't all fight
// over the same server.
func rank(items []gamesv1.GameServer, currentHash string, cordoned map[string]bool) []gamesv1.GameServer {
	perNode := map[string]int{}
	var ready []gamesv1.GameServer
	for _, gs := range items {
		if !gs.DeletionTimestamp.IsZero() {
			continue
		}
		switch gs.Status.State {
		case gamesv1.StateAllocated:
			perNode[gs.Status.NodeName]++
		case gamesv1.StateReady:
			if !cordoned[gs.Status.NodeName] {
				ready = append(ready, gs)
			}
		}
	}
	rand.Shuffle(len(ready), func(i, j int) { ready[i], ready[j] = ready[j], ready[i] })
	sort.SliceStable(ready, func(i, j int) bool {
		ci := ready[i].Labels[gamesv1.LabelTemplateHash] == currentHash
		cj := ready[j].Labels[gamesv1.LabelTemplateHash] == currentHash
		if ci != cj {
			return ci
		}
		return perNode[ready[i].Status.NodeName] > perNode[ready[j].Status.NodeName]
	})
	return ready
}

// HTTPNotifier posts the allocation to the game server's control API.
func HTTPNotifier(c *http.Client) func(context.Context, Allocation, string) error {
	return func(ctx context.Context, a Allocation, matchID string) error {
		body, _ := json.Marshal(map[string]string{"matchId": matchID})
		url := fmt.Sprintf("http://%s:%d/allocated", a.Address, a.Port)
		req, err := http.NewRequestWithContext(ctx, http.MethodPost, url, bytes.NewReader(body))
		if err != nil {
			return err
		}
		req.Header.Set("Content-Type", "application/json")
		resp, err := c.Do(req)
		if err != nil {
			return err
		}
		defer resp.Body.Close()
		if resp.StatusCode/100 != 2 {
			return fmt.Errorf("server answered %d", resp.StatusCode)
		}
		return nil
	}
}

// Handler serves POST /v1/allocate {"fleet": "...", "matchId": "..."}.
func (a *Allocator) Handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("POST /v1/allocate", func(w http.ResponseWriter, r *http.Request) {
		var req struct {
			Fleet   string `json:"fleet"`
			MatchID string `json:"matchId"`
		}
		if err := json.NewDecoder(r.Body).Decode(&req); err != nil || req.Fleet == "" || req.MatchID == "" {
			writeJSON(w, http.StatusBadRequest, map[string]string{"error": "fleet and matchId are required"})
			return
		}
		ctx, cancel := context.WithTimeout(r.Context(), 5*time.Second)
		defer cancel()
		alloc, err := a.Allocate(ctx, req.Fleet, req.MatchID)
		switch {
		case errors.Is(err, ErrNoServers):
			writeJSON(w, http.StatusServiceUnavailable, map[string]string{"error": err.Error()})
		case errors.Is(err, ErrNoFleet):
			writeJSON(w, http.StatusNotFound, map[string]string{"error": err.Error()})
		case err != nil:
			writeJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
		default:
			writeJSON(w, http.StatusOK, alloc)
		}
	})
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, _ *http.Request) {
		w.WriteHeader(http.StatusOK)
	})
	return mux
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}
