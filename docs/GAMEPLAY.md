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
  PDB[PDB: all game servers<br/>maxUnavailable 0] -.protects.-> GS
```

| Piece | Where | What it guarantees |
|---|---|---|
| `GameServer` CRD + controller | `fleet/internal/controller/gameserver_controller.go` | One pod per server, `restartPolicy: Never`. State follows the pod: Creating, Ready, Allocated, Shutdown. The state is mirrored as a pod label. |
| `Fleet` CRD + controller | `fleet/internal/controller/fleet_controller.go`, `plan.go` | Keeps `allocated + buffer` servers (clamped to min/max). Under **MatchSafe**, a rollout replaces only idle servers, after their replacements are up, and an allocated server keeps its slot until its match ends. |
| Allocator | `fleet/internal/allocator` | Allocation is a compare-and-swap on the GameServer's `resourceVersion`. Two matchmakers, or a matchmaker and a scale-down, can never get the same server. It prefers the current build and packs nodes. |
| Allocation lease | `fleet/cmd/gameserver` | An allocated server with no match after 30 s exits, so a matchmaker that crashes mid-handshake can't leak capacity. |
| PodDisruptionBudget + drain handling | `deploy/k8s/fleet/operator.yaml`, `plan.go` | The PDB refuses eviction of running game-server pods (see Limits). When a node is cordoned, the operator deletes its idle servers (guarded by `resourceVersion`) and replaces them elsewhere. Allocated servers finish their match, and the allocator never picks a server on a cordoned node. |
| Matcher | `src/main/java/.../matchmaking/MatchFormer.java` | A rating window that widens with wait time. Both players must accept each other, and teams are balanced greedily (strongest first, to the team with the lower total). One matcher per region across all replicas (`pg_try_advisory_xact_lock`). |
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
- **Draining a node while matches are being allocated on it.** The CI gate failed here: 2 of 5
  drains on the first version interrupted 1 match each. That version protected only pods labelled
  `state=allocated`, a label written just after the allocation, and it could still allocate servers
  on a cordoned node. That gap is the likely cause, but game-server logs were not collected, so
  the lost match was never traced to a specific pod. Now the PodDisruptionBudget covers every game
  server, the operator moves idle servers off cordoned nodes, and the allocator skips those nodes.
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

The matchmaker counts interrupted matches from the reports of game servers terminated mid-match.
The bots keep their own tally, but they read each outcome from the matchmaker's API, so it checks
delivery and is not an independent count. The rating system is checked by correlating final ratings
with the bots' hidden skill.

### Results

All 8 runs that reached the drain (2026-11-28), on a 4-vCPU GitHub runner. "Drain handling" is the
version of the code: the first one, or the current operator-driven one. Cells show interrupted
matches out of matches that ended, or, for the drain, out of matches running on the node.

| Run | Drain handling | Rollout, MatchSafe | Rollout, Replace (baseline) | Node drain |
|---|---|---:|---:|---:|
| [46157475470](https://github.com/tanukusaitejesh-prog/player-leaderboard-service/actions/runs/46157475470) | first | 0 of 109 | 33 of 81 | 0 of 31 |
| [46164893954](https://github.com/tanukusaitejesh-prog/player-leaderboard-service/actions/runs/46164893954) | first | 0 of 107 | 36 of 83 | 0 of 29 |
| [46166035797](https://github.com/tanukusaitejesh-prog/player-leaderboard-service/actions/runs/46166035797) | first | 0 of 105 | 34 of 91 | 0 of 28 |
| [46166077367](https://github.com/tanukusaitejesh-prog/player-leaderboard-service/actions/runs/46166077367) | first | 0 of 104 | 33 of 72 | 1 of 35 |
| [46173015002](https://github.com/tanukusaitejesh-prog/player-leaderboard-service/actions/runs/46173015002) | first | 0 of 98 | 37 of 86 | 1 of 29 |
| [46174266401](https://github.com/tanukusaitejesh-prog/player-leaderboard-service/actions/runs/46174266401) | current | 0 of 105 | 39 of 78 | 0 of 30 |
| [46177644476](https://github.com/tanukusaitejesh-prog/player-leaderboard-service/actions/runs/46177644476) | current | 0 of 101 | 30 of 78 | 0 of 26 |
| [46177647306](https://github.com/tanukusaitejesh-prog/player-leaderboard-service/actions/runs/46177647306) | current | 0 of 98 | 29 of 77 | 0 of 27 |
| **Total** | | **0 of 827** | **271 of 646 (42%)** | first: 2 of 152, current: **0 of 83** |

Run 46164893954 was cancelled by a newer push after its drain had finished.

Three passing drains are encouraging, not proof. The first version also passed 3 of its 5, so three
passes in a row would happen about 1 time in 5 even without the fix.

Replace is this operator's own imitation of a Deployment rolling update (delete outdated servers as
new ones become ready, whatever they are doing). It is not a Deployment.

In run 46174266401, 784 matches completed and 0 failed, queue wait was p50 0.4 s and p95 4.4 s, and
the fleet grew from 44 to 82 servers when the bots doubled from 150 to 300. Final ratings correlate
with hidden skill at r = 0.68 (284 players with at least 5 matches). The MatchSafe rollout took 56 s
against 16 s for Replace, because outdated servers keep running until their matches end.

## Limits

- The data stores are single instances in CI. Production would use managed or operator-run
  replicated stores, and a fleet per region.
- Elo has no uncertainty term. A new player's first matches are as noisy as anyone's. Glicko-2 or
  TrueSkill would fix that.
- A server killed with SIGKILL (node crash) can't report its interruption. Its match stays ACTIVE in
  the matchmaker, and a bot gives up on it only after 5 minutes.
- The PodDisruptionBudget fails closed rather than working as intended: `GameServer` has no scale
  subresource, so Kubernetes can't count its pods (`CalculateExpectedPodCountFailed`) and allows no
  disruptions. Kubernetes also ignores budgets for Pending pods, so a server that is still
  starting can be evicted. It has no match yet.
- Everything runs on one machine: the four kind nodes are containers on the CI runner.
