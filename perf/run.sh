#!/usr/bin/env bash
# Performance figures (docs/test-strategy.md 6.9): on demand, no gate. Needs Docker and .env (see .env.example).
# Uses its own Compose project, publishes no host port and removes its containers on exit.
# Usage: bash perf/run.sh [requests-per-operation]   (default 2000)
set -euo pipefail
cd "$(dirname "$0")/.."
export MSYS_NO_PATHCONV=1
requests="${1:-2000}"

compose() { docker compose -p waitlist-perf -f docker-compose.yml -f perf/compose.perf.yml --profile e2e "$@"; }
trap 'compose rm -sfv e2edb e2eapi otel-collector >/dev/null 2>&1; docker network rm waitlist-perf_e2e >/dev/null 2>&1 || true' EXIT

compose build e2eapi
compose up -d --wait --wait-timeout 120 e2edb e2eapi otel-collector

load() { compose run --rm -T --no-deps e2e java /work/perf/Load.java "$@"; }

# Cumulative "count sum unit" of Hikari's connection wait histogram, from the collector's latest export.
pool_wait() {
  sleep 7
  compose logs --no-color --no-log-prefix otel-collector | awk '
    /-> Name: / { on = ($0 ~ /db\.client\.connections?\.wait_time/) }
    on && /-> Unit: / { unit = $NF }
    on && /^Count: / { count = $2 }
    on && /^Sum: / { sum = $2 }
    END { printf "%d %.6f %s\n", count, sum, unit }'
}

load 10 500 "warm$$-" >/dev/null   # warm-up, discarded
for clients in 10 50 100; do
  read -r c0 s0 _ <<<"$(pool_wait)"
  load "$clients" "$requests" "c${clients}r$$-"
  read -r c1 s1 unit <<<"$(pool_wait)"
  awk -v n="$clients" -v c="$((c1 - c0))" -v s0="$s0" -v s1="$s1" -v u="${unit:-?}" 'BEGIN {
    if (c > 0) printf "RESULT pool-wait clients=%d acquisitions=%d mean=%.4f%s\n", n, c, (s1 - s0) / c, u
    else print "RESULT pool-wait clients=" n " not captured" }'
done
