#!/usr/bin/env bash
# Runs the gameplay experiments against a deployed kind cluster (see .github/workflows/gameplay.yml)
# while bots play continuously, and writes one JSON file per experiment to $OUT_DIR:
#
#   rollout-matchsafe  new server build, MatchSafe strategy
#   rollout-replace    new server build, Replace strategy (a Deployment-style rolling update)
#   node-drain         kubectl drain of the app node hosting the most allocated servers
#   scale-out          bots doubled; the Fleet grows to keep its Ready buffer
#
# Interrupted matches are counted by the matchmaker (servers report them when terminated mid-match)
# and, independently, by the bots that were in those matches.
set -euo pipefail
cd "$(dirname "$0")/../.."

NS=${NAMESPACE:-leaderboard}
API=${API:-http://localhost:30080}
OUT=${OUT_DIR:-results/gameplay}
BASE_BOTS=${BASE_BOTS:-3}
PEAK_BOTS=${PEAK_BOTS:-6}
mkdir -p "$OUT"

now() { date -u +%Y-%m-%dT%H:%M:%SZ; }
log() { echo "[$(date -u +%H:%M:%S)] $*"; }
stats() { curl -fsS "$API/api/v1/matchmaking/stats?since=$1"; }
fleet() { kubectl -n "$NS" get fleet arena -o json; }

# Samples the Fleet every 5 s into $1 until the file $2 exists.
sample_fleet() {
  local file=$1 stop=$2
  : > "$file"
  while [ ! -f "$stop" ]; do
    fleet | jq -c --arg t "$(now)" '{t: $t} + .status' >> "$file" || true
    sleep 5
  done
}

# Waits until every live server is built from the current template.
wait_rollout() {
  local deadline=$((SECONDS + ${1:-900}))
  while [ "$SECONDS" -lt "$deadline" ]; do
    local s
    s=$(fleet)
    if [ "$(jq '.status.observedGeneration == .metadata.generation and .status.outdatedReplicas == 0' <<<"$s")" = true ]; then
      return 0
    fi
    sleep 5
  done
  log "rollout did not finish in time"
  return 1
}

# Writes the experiment summary: matchmaker stats for the window plus experiment-specific fields.
record() {
  local name=$1 since=$2 extra=$3
  stats "$since" | jq --arg name "$name" --arg since "$since" --argjson extra "$extra" \
    '{experiment: $name, since: $since} + $extra + .' > "$OUT/$name.json"
  jq -c '{experiment, matchesInterrupted, matchesCompleted, matchesFailed, waitP95Seconds}' "$OUT/$name.json"
}

rollout() {
  local name=$1 strategy=$2 build=$3
  local since stop started took
  since=$(now)
  stop=$(mktemp -u)
  sample_fleet "$OUT/$name.fleet.jsonl" "$stop" &
  log "$name: rolling out build $build with strategy $strategy"
  kubectl -n "$NS" patch fleet arena --type=json -p "[
    {\"op\":\"replace\",\"path\":\"/spec/strategy\",\"value\":\"$strategy\"},
    {\"op\":\"replace\",\"path\":\"/spec/template/spec/template/spec/containers/0/env/0/value\",\"value\":\"$build\"}]"
  started=$SECONDS
  wait_rollout 900
  took=$((SECONDS - started))
  log "$name: all servers on the new build after ${took}s; letting in-flight matches finish"
  sleep 75
  touch "$stop"
  wait
  record "$name" "$since" "{\"strategy\":\"$strategy\",\"rolloutSeconds\":$took}"
}

log "warming up with $BASE_BOTS bot pods"
kubectl -n "$NS" scale deployment/bots --replicas="$BASE_BOTS"
kubectl -n "$NS" rollout status deployment/bots --timeout=180s
sleep 150
record warmup "$(date -u -d '-150 seconds' +%Y-%m-%dT%H:%M:%SZ)" '{}'

rollout rollout-matchsafe MatchSafe v2
rollout rollout-replace Replace v3
kubectl -n "$NS" patch fleet arena --type=merge -p '{"spec":{"strategy":"MatchSafe"}}'
sleep 60

# Drain the app node that hosts the most allocated servers.
node=$(kubectl -n "$NS" get gameservers -o json \
  | jq -r '[.items[] | select(.status.state == "Allocated") | .status.nodeName] | group_by(.) | max_by(length) | .[0]')
allocated_on_node=$(kubectl -n "$NS" get gameservers -o json \
  | jq --arg n "$node" '[.items[] | select(.status.state == "Allocated" and .status.nodeName == $n)] | length')
since=$(now)
log "node-drain: draining $node with $allocated_on_node matches in progress"
started=$SECONDS
kubectl drain "$node" --ignore-daemonsets --delete-emptydir-data --timeout=600s > "$OUT/node-drain.log" 2>&1
took=$((SECONDS - started))
log "node-drain: drained in ${took}s"
kubectl uncordon "$node"
sleep 75
record node-drain "$since" "{\"node\":\"$node\",\"allocatedOnNode\":$allocated_on_node,\"drainSeconds\":$took}"

since=$(now)
stop=$(mktemp -u)
sample_fleet "$OUT/scale-out.fleet.jsonl" "$stop" &
log "scale-out: $BASE_BOTS -> $PEAK_BOTS bot pods"
kubectl -n "$NS" scale deployment/bots --replicas="$PEAK_BOTS"
sleep 240
touch "$stop"
wait
peak=$(jq -s 'map(.replicas) | max' "$OUT/scale-out.fleet.jsonl")
start=$(jq -s '.[0].replicas' "$OUT/scale-out.fleet.jsonl")
record scale-out "$since" "{\"botPods\":$PEAK_BOTS,\"fleetReplicasStart\":$start,\"fleetReplicasPeak\":$peak}"

# Second count: what the bots themselves saw over the whole run (last summary line per pod).
sleep 40
for pod in $(kubectl -n "$NS" get pod -l app.kubernetes.io/name=bots -o name); do
  kubectl -n "$NS" logs "$pod" | grep '"bots-summary"' | tail -1
done | jq -s '{botPods: length, interrupted: (map(.interrupted) | add), completed: (map(.completed) | add),
              failed: (map(.failed) | add), matchTimeouts: (map(.matchTimeouts) | add)}' > "$OUT/bots-view.json"
stats "$(jq -r .since "$OUT/warmup.json")" | jq '{experiment: "whole-run"} + .' > "$OUT/whole-run.json"
cat "$OUT/bots-view.json"
