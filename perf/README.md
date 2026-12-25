# Performance figures (T-09, docs/test-strategy.md 6.9)

`bash perf/run.sh [requests-per-operation]` (default 2000; needs Docker and `.env`). On demand, no gate.
It starts its own Compose project (`waitlist-perf`, no host ports): one API container (capacity 100, default pool
of 10), PostgreSQL on tmpfs, and the local OTLP collector for the Hikari wait-time metric. For 10, 50 and 100
concurrent clients it registers eligible learners, enrolls them all (100 enrolled, the rest waitlisted), then drops
them all in the same order.

## Figures, 2026-12-25

One run of `bash perf/run.sh`: 2000 requests per operation, one API instance, pool of 10, PostgreSQL on tmpfs.
Developer laptop (Windows, Docker Desktop, 12 CPUs and about 7.6 GiB for Docker).

| Clients | Operation | p50 ms | p95 ms | p99 ms | Requests/s |
|---|---|---|---|---|---|
| 10 | enroll | 150.2 | 333.6 | 540.6 | 58 |
| 10 | drop | 172.6 | 506.2 | 703.7 | 45 |
| 50 | enroll | 772.2 | 1686.5 | 2080.8 | 56 |
| 50 | drop | 408.3 | 871.5 | 1154.6 | 112 |
| 100 | enroll | 824.2 | 1476.3 | 1567.3 | 122 |
| 100 | drop | 855.8 | 1619.2 | 1908.3 | 107 |

Hikari pool wait (per level, includes that level's learner registration, which always runs with 10 clients):

| Clients | Mean wait ms | Acquisitions |
|---|---|---|
| 10 | 0.213 | 6021 |
| 50 | 316.9 | 6016 |
| 100 | 487.9 | 6012 |

**Read these as indicative only.** Other Docker test suites were running on the same machine during the run, and
their load changed while it ran. The levels are therefore not comparable with each other: throughput rising from 10
to 100 clients is not evidence of scaling. Other 10-client runs the same day measured 82 and 97 enroll requests/s and
72 and 33 drop requests/s. Rerun on an idle machine before drawing conclusions. What does stand out is that the mean
pool wait grows from under 1 ms to hundreds of ms once clients outnumber the 10 connections.

## If `up` fails with "all predefined address pools have been fully subnetted"

The host has no free Docker subnet. Remove networks you no longer need, or wait for other Compose runs to finish.
