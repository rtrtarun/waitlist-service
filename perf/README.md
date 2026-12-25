# Performance figures (T-09, docs/test-strategy.md 6.9)

`bash perf/run.sh [requests-per-operation]` (default 2000; needs Docker and `.env`). On demand, no gate.
It starts its own Compose project (`waitlist-perf`, no host ports): one API container (capacity 100, default pool
of 10), PostgreSQL on tmpfs, and the local OTLP collector for the Hikari wait-time metric. For 10, 50 and 100
concurrent clients it registers eligible learners, enrolls them all (100 enrolled, the rest waitlisted), then drops
them all in the same order.

## Figures, 2026-12-25 (partial)

Developer laptop (Windows, Docker Desktop) with other containers running, 2000 requests per operation.

| Clients | Operation | p50 ms | p95 ms | p99 ms | Requests/s |
|---|---|---|---|---|---|
| 10 | enroll | 108.0 | 227.0 | 420.5 | 82 |
| 10 | drop | 100.4 | 338.9 | 474.3 | 72 |
| 50 | enroll, drop | not recorded | | | |
| 100 | enroll, drop | not recorded | | | |

Hikari pool wait at 10 clients: mean 0.147 ms over 6016 acquisitions (includes learner registration).

The 50 and 100 client levels were not run to completion (session time limit). Figures are not yet copied to
production-architecture.md or the AI log.
