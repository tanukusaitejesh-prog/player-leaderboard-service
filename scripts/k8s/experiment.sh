#!/usr/bin/env bash
# Runs constant-rate k6 traffic against the cluster and applies one disruption while it runs.
#
#   scripts/k8s/experiment.sh <label> <rate/s> <duration> <delay-seconds> '<disruption command>'
#
# Writes to $OUT_DIR (default results/k8s): <label>.json (k6 summary), <label>.k6.log,
# <label>.action.log, <label>.events.txt and <label>.pods.txt.
set -euo pipefail
cd "$(dirname "$0")/../.."

label=$1 rate=$2 duration=$3 delay=$4 action=${5:-}
out=${OUT_DIR:-results/k8s}
ns=${NAMESPACE:-leaderboard}
mkdir -p "$out" && chmod 777 "$out"
log="$out/$label.k6.log"

kubectl -n "$ns" get pods -o wide > "$out/$label.pods.txt"
echo "api replicas at start: $(kubectl -n "$ns" get deploy leaderboard-api -o jsonpath='{.status.readyReplicas}')" \
  | tee -a "$out/$label.pods.txt"

docker run --rm --network host \
  -v "$PWD/$out:/out" -v "$PWD/loadtest:/scripts:ro" \
  -e BASE_URL="${BASE_URL:-http://localhost:30080}" -e RATE="$rate" -e DURATION="$duration" \
  -e LABEL="$label" -e OUT=/out \
  grafana/k6:1.8.2 run --quiet /scripts/k6-resilience.js > "$log" 2>&1 &
k6=$!

for _ in $(seq 1 240); do
  grep -q LOAD_STARTED "$log" 2>/dev/null && break
  kill -0 "$k6" 2>/dev/null || break
  sleep 1
done
if ! grep -q LOAD_STARTED "$log"; then
  cat "$log"; echo "[$label] k6 never reached the load phase"; exit 1
fi

since=$(date -u +%Y-%m-%dT%H:%M:%SZ)
sleep "$delay"
if [ -n "$action" ]; then
  echo "[$label] t+${delay}s: $action"
  started=$SECONDS
  bash -euo pipefail -c "$action" 2>&1 | tee "$out/$label.action.log"
  took=$((SECONDS - started))
  echo "[$label] disruption finished in ${took}s" | tee -a "$out/$label.action.log"
fi

wait "$k6" || true
[ -f "$out/$label.json" ] || { cat "$log"; echo "[$label] no k6 summary"; exit 1; }

kubectl -n "$ns" get events --sort-by=.lastTimestamp -o custom-columns=TIME:.lastTimestamp,REASON:.reason,OBJECT:.involvedObject.name,MESSAGE:.message \
  | awk -v since="$since" 'NR == 1 || $1 >= since' > "$out/$label.events.txt"
cat "$out/$label.json"
