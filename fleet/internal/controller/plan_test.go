package controller

import (
	"fmt"
	"math/rand"
	"testing"
	"time"

	gamesv1 "github.com/tanukusaitejesh-prog/player-leaderboard-service/fleet/api/v1alpha1"
)

var t0 = time.Date(2027, 1, 4, 10, 0, 0, 0, time.UTC)

func srv(name string, current bool, state gamesv1.GameServerState, ageSec int) serverInfo {
	return serverInfo{Name: name, ResourceVersion: "1", Current: current, State: state, Created: t0.Add(time.Duration(-ageSec) * time.Second)}
}

func names(s []serverInfo) []string {
	out := make([]string, len(s))
	for i, x := range s {
		out[i] = x.Name
	}
	return out
}

func TestDesiredReplicas(t *testing.T) {
	fixed := gamesv1.FleetSpec{Replicas: 7}
	if got := desiredReplicas(fixed, 100); got != 7 {
		t.Fatalf("fixed: got %d", got)
	}
	scaled := gamesv1.FleetSpec{Scaling: &gamesv1.FleetScaling{BufferSize: 5, MinReplicas: 8, MaxReplicas: 20}}
	for _, c := range []struct{ allocated, want int }{{0, 8}, {3, 8}, {4, 9}, {10, 15}, {30, 20}} {
		if got := desiredReplicas(scaled, c.allocated); got != c.want {
			t.Errorf("allocated %d: got %d, want %d", c.allocated, got, c.want)
		}
	}
}

func TestScaleUpFromEmptyCreatesEverything(t *testing.T) {
	p := planFleet(nil, 10, gamesv1.StrategyMatchSafe, 2)
	if p.Create != 10 || len(p.Delete) != 0 {
		t.Fatalf("got %+v", p)
	}
}

func TestScaleDownSparesAllocatedUnderMatchSafe(t *testing.T) {
	servers := []serverInfo{
		srv("a1", true, gamesv1.StateAllocated, 50),
		srv("a2", true, gamesv1.StateAllocated, 40),
		srv("r1", true, gamesv1.StateReady, 30),
		srv("r2", true, gamesv1.StateReady, 20),
		srv("c1", true, gamesv1.StateCreating, 10),
	}
	p := planFleet(servers, 2, gamesv1.StrategyMatchSafe, 2)
	if got := fmt.Sprint(names(p.Delete)); got != "[c1 r2 r1]" {
		t.Fatalf("deleted %s, want creating first then newest ready", got)
	}
	if p.Create != 0 {
		t.Fatalf("created %d", p.Create)
	}
}

func TestRolloutStartsWithSurgeAndKeepsIdleOldServers(t *testing.T) {
	var servers []serverInfo
	for i := 0; i < 10; i++ {
		servers = append(servers, srv(fmt.Sprintf("old%d", i), false, gamesv1.StateReady, 100-i))
	}
	p := planFleet(servers, 10, gamesv1.StrategyMatchSafe, 2)
	if p.Create != 2 || len(p.Delete) != 0 {
		t.Fatalf("got create=%d delete=%v; want 2 new and nothing deleted until they are up", p.Create, names(p.Delete))
	}
}

func TestRolloutRetiresOldestIdleOnceNewServersAreUp(t *testing.T) {
	var servers []serverInfo
	for i := 0; i < 10; i++ {
		servers = append(servers, srv(fmt.Sprintf("old%d", i), false, gamesv1.StateReady, 100-i))
	}
	servers = append(servers, srv("new0", true, gamesv1.StateReady, 5), srv("new1", true, gamesv1.StateReady, 4))
	p := planFleet(servers, 10, gamesv1.StrategyMatchSafe, 2)
	if got := fmt.Sprint(names(p.Delete)); got != "[old0 old1]" {
		t.Fatalf("deleted %s", got)
	}
	if p.Create != 2 {
		t.Fatalf("created %d, want 2 more inside the surge", p.Create)
	}
}

func TestMatchSafeKeepsOutdatedAllocatedServersAndTheirSlots(t *testing.T) {
	servers := []serverInfo{
		srv("oldA", false, gamesv1.StateAllocated, 90),
		srv("oldB", false, gamesv1.StateAllocated, 80),
		srv("n1", true, gamesv1.StateReady, 10),
		srv("n2", true, gamesv1.StateReady, 9),
	}
	p := planFleet(servers, 4, gamesv1.StrategyMatchSafe, 2)
	if len(p.Delete) != 0 || p.Create != 0 {
		t.Fatalf("got %+v; the matches on oldA/oldB must be left to finish", p)
	}
}

func TestOutdatedCreatingServersAreDroppedImmediately(t *testing.T) {
	servers := []serverInfo{srv("oldC", false, gamesv1.StateCreating, 5), srv("n1", true, gamesv1.StateReady, 10)}
	p := planFleet(servers, 2, gamesv1.StrategyMatchSafe, 1)
	if got := fmt.Sprint(names(p.Delete)); got != "[oldC]" {
		t.Fatalf("deleted %s", got)
	}
	if p.Create != 1 {
		t.Fatalf("created %d", p.Create)
	}
}

func TestReplaceDeletesOutdatedServersEvenWhenAllocated(t *testing.T) {
	servers := []serverInfo{
		srv("oldA", false, gamesv1.StateAllocated, 90),
		srv("oldR", false, gamesv1.StateReady, 80),
		srv("n1", true, gamesv1.StateReady, 10),
		srv("n2", true, gamesv1.StateReady, 9),
	}
	p := planFleet(servers, 2, gamesv1.StrategyReplace, 2)
	if got := fmt.Sprint(names(p.Delete)); got != "[oldA oldR]" {
		t.Fatalf("deleted %s; Replace should retire the oldest outdated servers regardless of state", got)
	}
}

// simulate drives the planner through a rollout with random allocations and match endings, the
// way the real controller and allocator interleave, and checks the invariants on every step.
func simulate(t *testing.T, seed int64, strategy gamesv1.FleetStrategy) (allocatedDeleted int) {
	t.Helper()
	rng := rand.New(rand.NewSource(seed))
	type gs struct {
		info serverInfo
	}
	servers := map[string]*gs{}
	next := 0
	now := t0
	spec := gamesv1.FleetSpec{Scaling: &gamesv1.FleetScaling{BufferSize: 3, MinReplicas: 4, MaxReplicas: 30}, MaxSurge: 3}
	currentHash := 1
	hashOf := map[string]int{}

	for step := 0; step < 600; step++ {
		now = now.Add(time.Second)
		if step == 60 {
			currentHash = 2 // a new server build is rolled out
		}
		var infos []serverInfo
		allocated := 0
		for name, s := range servers {
			s.info.Current = hashOf[name] == currentHash
			infos = append(infos, s.info)
			if s.info.State == gamesv1.StateAllocated {
				allocated++
			}
		}
		desired := desiredReplicas(spec, allocated)
		p := planFleet(infos, desired, strategy, int(spec.MaxSurge))

		for _, d := range p.Delete {
			if servers[d.Name].info.State == gamesv1.StateAllocated {
				if strategy == gamesv1.StrategyMatchSafe {
					t.Fatalf("seed %d step %d: MatchSafe deleted allocated server %s", seed, step, d.Name)
				}
				allocatedDeleted++
			}
			delete(servers, d.Name)
		}
		for i := 0; i < p.Create; i++ {
			name := fmt.Sprintf("gs%d", next)
			next++
			servers[name] = &gs{serverInfo{Name: name, State: gamesv1.StateCreating, Created: now}}
			hashOf[name] = currentHash
		}
		if limit := desired + int(spec.MaxSurge) + allocated; len(servers) > limit {
			t.Fatalf("seed %d step %d: %d servers, more than desired+surge+allocated=%d", seed, step, len(servers), limit)
		}

		// The world moves on: pods become ready, players get matched, matches end.
		demand := step < 450 // traffic stops near the end so every old match can finish
		for name, s := range servers {
			switch s.info.State {
			case gamesv1.StateCreating:
				if rng.Float64() < 0.4 {
					s.info.State = gamesv1.StateReady
				}
			case gamesv1.StateReady:
				if demand && rng.Float64() < 0.15 {
					s.info.State = gamesv1.StateAllocated
				}
			case gamesv1.StateAllocated:
				if rng.Float64() < 0.04 {
					delete(servers, name) // match over, server exits
				}
			}
		}
	}
	for name := range servers {
		if hashOf[name] != currentHash {
			t.Fatalf("seed %d: outdated server %s still running after the rollout", seed, name)
		}
	}
	return allocatedDeleted
}

func TestMatchSafeRolloutNeverDeletesAllocatedServersAndCompletes(t *testing.T) {
	for seed := int64(1); seed <= 300; seed++ {
		simulate(t, seed, gamesv1.StrategyMatchSafe)
	}
}

func TestReplaceRolloutDoesInterruptMatches(t *testing.T) {
	total := 0
	for seed := int64(1); seed <= 50; seed++ {
		total += simulate(t, seed, gamesv1.StrategyReplace)
	}
	if total == 0 {
		t.Fatal("the Replace baseline never deleted an allocated server; the comparison would be meaningless")
	}
}

func TestDrainingIdleServersAreReplacedAndAllocatedOnesFinish(t *testing.T) {
	servers := []serverInfo{
		{Name: "d-alloc", Current: true, State: gamesv1.StateAllocated, Created: t0, Draining: true},
		{Name: "d-ready", Current: true, State: gamesv1.StateReady, Created: t0, Draining: true},
		{Name: "d-creating", Current: true, State: gamesv1.StateCreating, Created: t0, Draining: true},
		{Name: "ok-ready", Current: true, State: gamesv1.StateReady, Created: t0},
	}
	p := planFleet(servers, 4, gamesv1.StrategyMatchSafe, 2)
	if got := fmt.Sprint(names(p.Delete)); got != "[d-ready d-creating]" {
		t.Fatalf("deleted %s; idle servers on the draining node should go, the match should stay", got)
	}
	if p.Create != 2 {
		t.Fatalf("created %d, want 2 replacements on other nodes", p.Create)
	}
}

// A drain under load: random cordons while servers are allocated and matches end. MatchSafe must
// never delete an allocated server, and every idle server must leave a cordoned node.
func TestDrainNeverDeletesAllocatedServers(t *testing.T) {
	rng := rand.New(rand.NewSource(42))
	for round := 0; round < 200; round++ {
		var servers []serverInfo
		for i := 0; i < 30; i++ {
			state := []gamesv1.GameServerState{gamesv1.StateCreating, gamesv1.StateReady, gamesv1.StateAllocated}[rng.Intn(3)]
			servers = append(servers, serverInfo{
				Name: fmt.Sprintf("s%d", i), Current: rng.Intn(4) > 0, State: state,
				Created: t0.Add(time.Duration(i) * time.Second), Draining: rng.Intn(3) == 0,
			})
		}
		p := planFleet(servers, 10+rng.Intn(25), gamesv1.StrategyMatchSafe, 3)
		gone := map[string]bool{}
		for _, d := range p.Delete {
			if d.State == gamesv1.StateAllocated {
				t.Fatalf("round %d: deleted allocated server %s", round, d.Name)
			}
			gone[d.Name] = true
		}
		for _, s := range servers {
			if s.Draining && s.State != gamesv1.StateAllocated && !gone[s.Name] {
				t.Fatalf("round %d: idle server %s left on a cordoned node", round, s.Name)
			}
		}
	}
}
