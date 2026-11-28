| Experiment | Matches completed | Interrupted | Failed | Queue wait p95 (s) | Notes |
|---|---:|---:|---:|---:|---|
| warmup | 97 | 0 | 0 | 4.9 |  |
| rollout-matchsafe | 100 | 0 | 0 | 6.5 | rollout 61s |
| rollout-replace | 44 | 34 | 0 | 4.7 | rollout 16s |
| node-drain | 102 | 0 | 0 | 4.9 | drain 61s, 24 matches on node |
| scale-out | 353 | 0 | 0 | 2.2 | fleet 43 -> 82 servers |

Whole run (matchmaker): 805 completed, 34 interrupted, rating vs hidden skill r = 0.6469438236576772
Whole run (bots, per player): 3089 completed, 136 interrupted (34 matches x 4 players), 0 timed out
