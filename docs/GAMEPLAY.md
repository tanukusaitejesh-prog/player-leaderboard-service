# Gameplay services: matchmaking and a match-safe game-server fleet

## The problem

Live-service multiplayer games run each match on a dedicated server process. A match lasts minutes,
and if its server dies the players are thrown out mid-game. That makes two everyday operations
dangerous:

- **Shipping a new server build.** A Kubernetes Deployment's rolling update replaces pods without
  knowing whether one is hosting a match.
- **Moving or shrinking capacity.** `kubectl drain`, node upgrades and scale-downs evict pods the
  same way.

Players also need to be matched quickly *and* fairly, and the fleet has to have a free server ready
the moment a match forms, without paying for hundreds of idle servers.

This repository solves that end to end. Agones (Google and Ubisoft) is the production system for
the fleet half; this is a from-scratch implementation of the same ideas, measured in CI.

## Architecture

```mermaid
flowchart LR
  B[Bots: simulated players] -->|queue, poll| API
  subgraph API[Java service: players, matchmaking, ratings, leaderboards]
    Q[Ticket queue<br/>PostgreSQL] --> M[Matcher<br/>advisory lock per region]
    M --> W[Allocation worker<br/>SKIP LOCKED + backoff]
    R[Results -> Elo ratings]
  end
  W -->|POST /v1/allocate| A[Allocator<br/>in the Go operator]
  A -->|CAS on GameServer status| K[(Kubernetes API)]
  O[Fleet + GameServer controllers] --> K
  K --> GS[Game server pods]
  W -->|POST /match| GS
  GS -->|result or interrupted| R
  PDB[PDB: state=allocated<br/>maxUnavailable 0] -.protects.-> GS
```

| Piece | Where | What it guarantees |
|---|---|---|
| `GameServer` CRD + controller | `fleet/internal/controller/gameserver_controller.go` | One pod per server, `restartPolicy: Never`. State follows the pod: Creating, Ready, Allocated, Shutdown. The state is mirrored as a pod label. |
| `Fleet` CRD + controller | `fleet/internal/controller/fleet_controller.go`, `plan.go` | Keeps `allocated + buffer` servers (clamped to min/max). Under **MatchSafe**, a rollout replaces only idle servers, after their replacements are up, and an allocated server keeps its slot until its match ends. |
| Allocator | `fleet/internal/allocator` | Allocation is a compare-and-swap on the GameServer's `resourceVersion`. Two matchmakers, or a matchmaker and a scale-down, can never get the same server. It prefers the current build and packs nodes. |
| Allocation lease | `fleet/cmd/gameserver` | An allocated server with no match after 30 s exits, so a matchmaker that crashes mid-handshake can't leak capacity. |
| PodDisruptionBudget + drain handling | `deploy/k8s/fleet/operator.yaml`, `plan.go` | No game-server pod can be evicted. When a node is cordoned, the operator deletes its idle servers (guarded by `resourceVersion`) and replaces them elsewhere. Allocated servers finish their match, and the allocator never picks a server on a cordoned node. |
| Matcher | `src/main/java/.../matchmaking/MatchFormer.java` | A rating window that widens with wait time. Both players must accept each other, and teams are balanced by snake draft. One matcher per region across all replicas (`pg_try_advisory_xact_lock`). |
| Allocation worker | `MatchAllocationWorker.java` | Claims formed matches with `FOR UPDATE SKIP LOCKED` and retries with exponential backoff when the fleet is empty. A match fails only after 150 attempts. |
| Ratings | `Elo.java`, `MatchService.complete` | Team Elo, updated in one transaction. Rating rows are locked in id order to avoid deadlocks. Result reports are idempotent. |

## Races that had to be designed out

- **Allocating a server while it is being deleted.** The Fleet controller deletes idle servers with a
  `resourceVersion` precondition. If the allocator took the server in between, the delete fails
  and the server stays.
- **Two allocations of one server.** The allocator's status update carries the `resourceVersion` it
  read. The loser gets a conflict and moves to the next candidate (`fleet_allocation_conflicts_total`).
- **Creating servers twice.** The Fleet controller plans from the API server directly
  (`mgr.GetAPIReader()`), not from the informer cache, which can lag behind its own creates.
- **Draining a node while matches are being allocated on it.** CI found this one. The first
  version protected only pods labelled `state=allocated`, but that label is written just after
  the allocation. One run evicted a server inside that gap and interrupted 1 of the 35 matches on
  the node. Allocation packing made it worse, because the node being drained is usually the
  busiest. Now the PodDisruptionBudget covers every game server, the operator moves idle servers
  off cordoned nodes itself, and the allocator skips cordoned nodes.
- **Two "find match" clicks.** A partial unique index (`player_id WHERE status = 'SEARCHING'`)
  lets a player hold one searching ticket.
- **Two replicas matching the same queue.** A transaction-scoped advisory lock per region.

## Experiments (CI: `.github/workflows/gameplay.yml`)

Bots play 2v2 matches of 30-60 s continuously on a 4-node kind cluster. Each bot has a hidden true
skill that only the game server uses to decide results. During the run, CI does the following:

| Experiment | Disruption | Gate |
|---|---|---|
| `rollout-matchsafe` | new server build, MatchSafe | 0 interrupted matches |
| `rollout-replace` | new server build, Replace (Deployment-style) | baseline, recorded only |
| `node-drain` | `kubectl drain` of the node hosting the most matches | 0 interrupted matches |
| `scale-out` | player count doubled | recorded: fleet growth, queue wait p95 |

Interrupted matches are counted twice, independently: the matchmaker counts the reports from game
servers terminated mid-match, and the bots count the matches they were in. The rating system is
checked by correlating final ratings with the bots' hidden skill.

### Results

Latest run with the race-free drain,
[workflow run 46174266401](https://github.com/tanukusaitejesh-prog/player-leaderboard-service/actions/runs/46174266401)
(2026-11-28). 150 bots, rising to 300 for the scale-out, on a 4-vCPU GitHub runner:

| Experiment | Matches completed | Interrupted | Queue wait p95 | Notes |
|---|---:|---:|---:|---|
| Warm-up | 92 | 0 | 5.9 s | |
| Rollout, **MatchSafe** | 105 | **0** | 6.4 s | every server on the new build after 56 s |
| Rollout, **Replace** (baseline) | 39 | **39** | 6.2 s | 16 s rollout; half of the 78 matches that ended were interrupted |
| Node drain | 103 | **0** | 4.8 s | 30 matches running on the node; drain finished in 57 s |
| Scale-out (players doubled) | 338 | 0 | 2.4 s | fleet grew from 44 to 82 servers, 0 failed matches |

Whole run: 784 matches completed, 0 failed, queue wait p50 0.4 s and p95 4.4 s. Final ratings
correlate with the bots' hidden skill at r = 0.68 (284 players with at least 5 matches).

The two counts of interrupted matches agree. The matchmaker recorded 39, all in the Replace
rollout. The bots recorded 156 interrupted player-matches, which is 39 matches with 4 players each.

**History of the drain gate.** The first run
([46157475470](https://github.com/tanukusaitejesh-prog/player-leaderboard-service/actions/runs/46157475470))
passed: 0 of 31 matches were interrupted. The next two runs on `main` each interrupted 1 match
during the drain (35 and 34 matches on the node). That is the eviction race described above, which
the first version only narrowed. Since the fix, the drain has interrupted no matches.

The trade-off is visible: MatchSafe took 56 s to move every server to the new build, against
16 s for Replace, because outdated servers keep running until their matches end. Players pay
nothing for that; the old build simply lives a match longer.

## Limits

- The data stores are single instances in CI. Production would use managed or operator-run
  replicated stores, and a fleet per region.
- Elo has no uncertainty term. A new player's first matches are as noisy as anyone's. Glicko-2 or
  TrueSkill would fix that.
- A server killed with SIGKILL (node crash) can't report its interruption. The bots still count it,
  as a match timeout.
