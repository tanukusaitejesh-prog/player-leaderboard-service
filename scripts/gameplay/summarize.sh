#!/usr/bin/env bash
# Markdown summary of results/gameplay (stdout).
set -euo pipefail
dir=${1:-results/gameplay}

echo '| Experiment | Matches completed | Interrupted | Failed | Queue wait p95 (s) | Notes |'
echo '|---|---:|---:|---:|---:|---|'
for e in warmup rollout-matchsafe rollout-replace node-drain scale-out; do
  f="$dir/$e.json"
  [ -f "$f" ] || continue
  jq -r '"| \(.experiment) | \(.matchesCompleted) | \(.matchesInterrupted) | \(.matchesFailed) | \(.waitP95Seconds * 10 | round / 10) | " +
    ([ (if .rolloutSeconds then "rollout \(.rolloutSeconds)s" else empty end),
       (if .drainSeconds then "drain \(.drainSeconds)s, \(.allocatedOnNode) matches on node" else empty end),
       (if .fleetReplicasPeak then "fleet \(.fleetReplicasStart) -> \(.fleetReplicasPeak) servers" else empty end) ] | join(", ")) + " |"' "$f"
done
if [ -f "$dir/whole-run.json" ] && [ -f "$dir/bots-view.json" ]; then
  echo
  jq -r '"Whole run (matchmaker): \(.matchesCompleted) completed, \(.matchesInterrupted) interrupted, rating vs hidden skill r = \(.ratingSkillCorrelation // "n/a")"' "$dir/whole-run.json"
  # Bots count per player, and every 2v2 match has four of them.
  jq -r '"Whole run (bots, per player): \(.completed) completed, \(.interrupted) interrupted (\(.interrupted / 4) matches x 4 players), \(.matchTimeouts) timed out"' "$dir/bots-view.json"
fi
