#!/usr/bin/env bash
# Turns the k6 summaries in results/k8s into a Markdown table (stdout).
set -euo pipefail
dir=${1:-results/k8s}

echo '| Experiment | Requests | Failed | Failed % | Conn. errors | 5xx | p99 ms | max ms |'
echo '|---|---:|---:|---:|---:|---:|---:|---:|'
for f in "$dir"/*.json; do
  jq -r '"| \(.label) | \(.requests) | \(.failed) | \(.failedPercent) | \(.connectionErrors) | \(.serverErrors) | \(.latencyMs.p99) | \(.latencyMs.max) |"' "$f"
done
if [ -f "$dir/hpa-timeline.txt" ]; then
  echo
  echo "HPA: peak ready replicas $(awk '/^replicas/ {print $2}' "$dir/hpa-timeline.txt" | sort -n | tail -1)" \
       "(from $(awk '/^replicas/ {print $2}' "$dir/hpa-timeline.txt" | head -1))"
fi
