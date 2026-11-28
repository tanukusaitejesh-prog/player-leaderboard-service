# Kubernetes deployment and resilience experiments

The service runs on Kubernetes from the manifests in [`deploy/k8s`](../deploy/k8s). On every push,
the [CD workflow](../.github/workflows/cd.yml) builds the image, creates a four-node kind cluster on
the runner, deploys, smoke tests, and then breaks things on purpose while k6 sends constant traffic.

## Layout

```
deploy/
  kind/cluster.yaml              1 control plane, 1 "data" node, 2 "app" nodes, NodePort 30080 -> host
  k8s/base/                      namespace, API Deployment/Service/PDB/HPA, PostgreSQL, Redis, Kafka
  k8s/overlays/kind/             dev secret, NodePort, node placement, locally loaded image
  k8s/overlays/kind-naive/       kind minus the shutdown hardening (comparison only)
loadtest/k6-resilience.js        constant-rate traffic that records failures instead of aborting
scripts/k8s/experiment.sh        runs k6, applies one disruption mid-run, saves summary and events
```

Run it locally (Docker, kind and kubectl):

```bash
docker build -t player-leaderboard-service:kind .
kind create cluster --name leaderboard --config deploy/kind/cluster.yaml
kind load docker-image player-leaderboard-service:kind --name leaderboard
kubectl apply --server-side -k deploy/k8s/overlays/kind
kubectl -n leaderboard rollout status deployment/leaderboard-api --timeout=8m
SKIP_UP=1 BASE_URL=http://localhost:30080 ./scripts/smoke.sh
scripts/k8s/experiment.sh rolling-update 100 300s 20 \
  "kubectl -n leaderboard rollout restart deployment/leaderboard-api && kubectl -n leaderboard rollout status deployment/leaderboard-api"
```

## Why each piece is there

**Why can three replicas run safely?** The design already allowed it. The outbox publisher locks
rows with `FOR UPDATE SKIP LOCKED`, so replicas take different batches. Kafka's consumer group
splits the 6 partitions across replicas and rebalances when a pod leaves. `ZADD GT` makes
redelivery after a rebalance harmless. Flyway takes a PostgreSQL advisory lock, so three pods
starting at once run the migrations once.

**Zero-downtime rollout.** `maxUnavailable: 0, maxSurge: 1` means capacity never drops below the
desired count. A new pod gets traffic only after `/actuator/health/readiness` passes, and the
startup probe gives the JVM up to 3 minutes before liveness can kill it.

**Shutdown ordering is the hard part.** When a pod is deleted, two things start at the same time:
the kubelet sends SIGTERM, and the endpoint controller removes the pod from the Service. kube-proxy
on every node learns about the removal a little later. Without care, the app stops accepting
connections while some nodes still route to it, and those requests fail. The fix is two settings:

1. `preStop: sleep 10`, so the container keeps serving while the endpoint removal propagates;
2. `server.shutdown: graceful`, so in-flight requests finish before Spring closes the context
   (bounded by `spring.lifecycle.timeout-per-shutdown-phase: 20s`).

`terminationGracePeriodSeconds: 45` covers both. The `kind-naive` overlay removes the two settings,
and CI runs the same rolling update against it, so the effect is measured rather than assumed.

**Readiness does not include dependencies.** Spring's readiness group holds only the app's own
state. If it included Redis, one Redis blip would mark every pod unready at once and the Service
would have no endpoints, which turns a degraded read path into a total outage.

**`enableServiceLinks: false`.** Kubernetes injects Docker-link-style variables for every Service
in the namespace, such as `REDIS_PORT=tcp://10.96.12.34:6379`. `application.yml` reads
`${REDIS_PORT:6379}`, so the injected value would replace the port with a URL. The apache/kafka
image has the same problem in a worse form: it turns every `KAFKA_*` variable into a broker
property, including the injected `KAFKA_PORT`. Both are switched off on every pod.

**PodDisruptionBudget.** `maxUnavailable: 1` makes `kubectl drain` (and node upgrades) evict API
pods one at a time, each going through the same graceful shutdown.

**HPA.** It scales 3 to 6 replicas on CPU (70% of the 250m request), adding up to 2 pods per 30 s and
removing 1 per minute after a 2-minute window. There is no CPU limit on purpose: CFS throttling of
a JVM shows up as p99 spikes. The memory limit stays, since memory cannot be throttled.

**Hardening.** Non-root UID 10001, read-only root filesystem with an emptyDir for `/tmp`, all
capabilities dropped, `RuntimeDefault` seccomp.

**What is development-only.** The secret is generated from literals in the kind overlay, and
PostgreSQL, Redis and Kafka are single instances. Production would use a secret manager and managed
or operator-run data stores with replication.

## Experiments

Each run sends a constant 100 req/s (45% top-10, 45% rank lookup, 10% score writes) through the
NodePort, waits 20 s, applies the disruption, and records every non-2xx or failed connection.

| Experiment | Disruption | CI gate |
|---|---|---|
| `rolling-update` | `kubectl rollout restart` of all API pods | 0 failed requests |
| `pod-kill` | `kubectl delete pod --grace-period=0 --force` on one pod (simulated crash) | recorded only |
| `node-drain` | `kubectl drain` of a node running API pods | 0 failed requests |
| `rolling-update-naive` | same rolling update, no preStop and immediate shutdown | recorded only |
| `hpa-scale-out` | 400 req/s for 4 minutes, replicas sampled every 10 s | recorded only |

Results from [CD run 46157475530](https://github.com/tanukusaitejesh-prog/player-leaderboard-service/actions/runs/46157475530)
(2026-11-28):

| Experiment | Requests | Failed | p99 |
|---|---:|---:|---:|
| `rolling-update` | 30,001 | 0 | 49.5 ms |
| `pod-kill` | 12,001 | 0 | 10.9 ms |
| `node-drain` | 24,001 | 0 | 10.7 ms |
| `rolling-update-naive` | 30,001 | 0 | 53.2 ms |
| `hpa-scale-out` (400 req/s) | 94,662 | 0 | 846 ms (overloaded runner; HPA went from 5 to 6 pods) |

The naive comparison also dropped nothing here. On kind, kube-proxy removes endpoints within
milliseconds on a single machine, so the window the preStop delay covers barely exists. On a real
multi-node cluster with more nodes and slower propagation it is wider. The hardening stays,
but this run does not show a measured difference, and I don't claim one.

The first CD run also found a real bug: the Deployment manifest set `replicas: 3` while the HPA
owned that field, so re-applying the manifest conflicted with the autoscaler (server-side apply)
or would have silently scaled it back (client-side apply). The fix removed `replicas` from the
manifest.

The latest numbers are in the workflow run summary and on the
[`results/k8s`](https://github.com/tanukusaitejesh-prog/player-leaderboard-service/tree/results/k8s) branch. Everything shares one 4-vCPU runner (the cluster,
all dependencies and k6), so treat latency as a floor, not a production claim.
