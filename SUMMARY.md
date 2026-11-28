| Experiment | Requests | Failed | Failed % | Conn. errors | 5xx | p99 ms | max ms |
|---|---:|---:|---:|---:|---:|---:|---:|
| hpa-scale-out | 95973 | 0 | 0 | 0 | 0 | 47.16 | 2239.85 |
| node-drain | 24000 | 0 | 0 | 0 | 0 | 6.45 | 398.51 |
| pod-kill | 12001 | 0 | 0 | 0 | 0 | 7.36 | 440.77 |
| rolling-update-naive | 30001 | 0 | 0 | 0 | 0 | 23.23 | 1592.85 |
| rolling-update | 30001 | 0 | 0 | 0 | 0 | 13.21 | 1524.16 |

HPA: peak ready replicas 6 (from 4)
