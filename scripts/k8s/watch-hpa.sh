#!/usr/bin/env bash
# Samples the HPA and the deployment every 10 s for <seconds> (default 240).
set -euo pipefail
seconds=${1:-240}
out=${OUT_DIR:-results/k8s}/hpa-timeline.txt
ns=${NAMESPACE:-leaderboard}
: > "$out"
end=$((SECONDS + seconds))
while [ "$SECONDS" -lt "$end" ]; do
  {
    echo "t=${SECONDS}s"
    kubectl -n "$ns" get hpa leaderboard-api --no-headers
    echo "replicas $(kubectl -n "$ns" get deploy leaderboard-api -o jsonpath='{.status.readyReplicas}')"
  } | tee -a "$out"
  sleep 10
done
