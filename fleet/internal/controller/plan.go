package controller

import (
	"sort"
	"time"

	gamesv1 "github.com/tanukusaitejesh-prog/player-leaderboard-service/fleet/api/v1alpha1"
)

// serverInfo is the part of a live GameServer the planner needs. Servers that are Shutdown, in
// Error or already being deleted are not passed in: they no longer count as capacity.
type serverInfo struct {
	Name            string
	ResourceVersion string
	Current         bool // built from the Fleet's current template
	State           gamesv1.GameServerState
	Created         time.Time
	// Draining means the server's node is cordoned (kubectl drain, a node upgrade). Idle draining
	// servers are deleted and replaced elsewhere; allocated ones finish their match first.
	Draining bool
}

// fleetPlan is what one reconcile should do. Deletions carry the resourceVersion that was seen, so
// the API server rejects the delete if the allocator changed the server in the meantime.
type fleetPlan struct {
	Create int
	Delete []serverInfo
}

// desiredReplicas sizes the pool: a fixed count, or allocated servers plus a Ready buffer.
func desiredReplicas(spec gamesv1.FleetSpec, allocated int) int {
	if spec.Scaling == nil {
		return int(spec.Replicas)
	}
	s := spec.Scaling
	want := allocated + int(s.BufferSize)
	if want < int(s.MinReplicas) {
		want = int(s.MinReplicas)
	}
	if want > int(s.MaxReplicas) {
		want = int(s.MaxReplicas)
	}
	return want
}

// planFleet decides which servers to create and delete to move toward `desired` servers built from
// the current template.
//
// MatchSafe never deletes an Allocated server. Outdated idle servers are removed only after
// enough servers are up (Ready or Allocated) to stay at the desired count without them, so Ready
// capacity doesn't dip during a rollout. Outdated Allocated servers keep their slot until their
// match ends and the server exits.
//
// Replace models a Deployment rolling update with maxUnavailable 0: an outdated server is deleted
// as soon as an up-to-date one is up to take its place, whatever it is doing.
func planFleet(servers []serverInfo, desired int, strategy gamesv1.FleetStrategy, maxSurge int) fleetPlan {
	if maxSurge < 1 {
		maxSurge = 1
	}
	var plan fleetPlan
	deleted := map[string]bool{}
	del := func(s serverInfo) {
		plan.Delete = append(plan.Delete, s)
		deleted[s.Name] = true
	}
	live := func() []serverInfo {
		out := make([]serverInfo, 0, len(servers))
		for _, s := range servers {
			if !deleted[s.Name] {
				out = append(out, s)
			}
		}
		return out
	}

	// 0. Idle servers on a cordoned node move off it. The PodDisruptionBudget stops kubectl drain
	//    from evicting any game server, so this delete (guarded by resourceVersion, which loses to
	//    a concurrent allocation) is the only way a server leaves a draining node while idle.
	for _, s := range servers {
		if s.Draining && s.State != gamesv1.StateAllocated {
			del(s)
		}
	}

	// 1. An outdated server that isn't ready yet is never worth waiting for.
	for _, s := range servers {
		if !deleted[s.Name] && !s.Current && s.State == gamesv1.StateCreating {
			del(s)
		}
	}

	// 2. Retire outdated servers once enough servers are up to cover them.
	up := 0
	for _, s := range live() {
		if s.State == gamesv1.StateReady || s.State == gamesv1.StateAllocated {
			up++
		}
	}
	excess := up - desired
	retirable := filter(live(), func(s serverInfo) bool {
		if s.Current {
			return false
		}
		return strategy == gamesv1.StrategyReplace || s.State == gamesv1.StateReady
	})
	sortOldestFirst(retirable)
	for _, s := range retirable {
		if excess <= 0 {
			break
		}
		del(s)
		excess--
	}

	// 3. With no idle outdated servers left, trim any surplus (scale-down). MatchSafe spares
	//    Allocated servers; Replace does not know about matches and removes the newest first.
	rolling := len(filter(live(), func(s serverInfo) bool {
		return !s.Current && (strategy == gamesv1.StrategyReplace || s.State != gamesv1.StateAllocated)
	})) > 0
	if !rolling {
		over := len(live()) - desired
		var victims []serverInfo
		if strategy == gamesv1.StrategyReplace {
			victims = live()
			sortNewestFirst(victims)
		} else {
			creating := filter(live(), func(s serverInfo) bool { return s.State == gamesv1.StateCreating })
			ready := filter(live(), func(s serverInfo) bool { return s.State == gamesv1.StateReady })
			sortNewestFirst(creating)
			sortNewestFirst(ready)
			victims = append(creating, ready...)
		}
		for _, s := range victims {
			if over <= 0 {
				break
			}
			del(s)
			over--
		}
	}

	// 4. Create up-to-date servers. Outdated Allocated servers keep their slot under MatchSafe.
	remaining := live()
	current := len(filter(remaining, func(s serverInfo) bool { return s.Current }))
	heldByOld := 0
	if strategy != gamesv1.StrategyReplace {
		heldByOld = len(filter(remaining, func(s serverInfo) bool {
			return !s.Current && s.State == gamesv1.StateAllocated
		}))
	}
	need := desired - current - heldByOld
	if rolling {
		// Surge is the only room while outdated servers are still being replaced.
		if room := desired + maxSurge - len(remaining); need > room {
			need = room
		}
	}
	if need > 0 {
		plan.Create = need
	}
	return plan
}

func filter(in []serverInfo, keep func(serverInfo) bool) []serverInfo {
	var out []serverInfo
	for _, s := range in {
		if keep(s) {
			out = append(out, s)
		}
	}
	return out
}

func sortOldestFirst(s []serverInfo) {
	sort.SliceStable(s, func(i, j int) bool {
		if !s[i].Created.Equal(s[j].Created) {
			return s[i].Created.Before(s[j].Created)
		}
		return s[i].Name < s[j].Name
	})
}

func sortNewestFirst(s []serverInfo) {
	sort.SliceStable(s, func(i, j int) bool {
		if !s[i].Created.Equal(s[j].Created) {
			return s[i].Created.After(s[j].Created)
		}
		return s[i].Name > s[j].Name
	})
}
