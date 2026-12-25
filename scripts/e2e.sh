#!/usr/bin/env bash
# End-to-end suite (docs/test-strategy.md section 6.7).
#
# Builds the image and starts the Compose profile e2e: e2edb (PostgreSQL on tmpfs) and two API containers on it,
# e2eapi and e2eapi2. Nothing is published to host ports and the stack has its own network, so it runs beside the
# app stack and beside other checkouts' stacks. Then three Failsafe phases in the e2e runner container:
#   1. -Dgroups=e2e             the scenarios
#   2. -Dgroups=restart-seed    reset, then a known state
#      restart e2eapi and e2eapi2 (e2edb keeps running) and check that both containers really restarted
#   3. -Dgroups=restart-verify  the seeded state survived and queue order still holds
# A phase passes only if Maven succeeds and its total shows at least one test and 0 failures, errors and skipped.
#
# Exits non-zero on the first failing phase. Always removes its own containers and network (EXIT trap). Never
# touches the app stack (db, api) or its pgdata volume: no `docker compose down`, no named volume removed.
# Needs Docker with Compose v2 and the variables of .env (see .env.example). Prints no secret: no `set -x`, no
# interpolated `docker compose config`, no environment dump.
#
# Usage: bash scripts/e2e.sh
set -euo pipefail

cd "$(dirname "$0")/.."

readonly STACK=(e2edb e2eapi e2eapi2)
readonly SERVICES=(e2e e2edb e2eapi e2eapi2)

# The e2e database is empty on every run, so its two roles (H2-08) get throwaway passwords, never printed. They
# override .env and reach only the containers this script starts.
DB_APP_PASSWORD="$(openssl rand -hex 24)"
DB_MIGRATOR_PASSWORD="$(openssl rand -hex 24)"
export DB_APP_PASSWORD DB_MIGRATOR_PASSWORD

compose() { docker compose --profile e2e "$@"; }
say() { printf 'e2e: %s\n' "$*"; }

# This checkout's Compose project (its directory name unless COMPOSE_PROJECT_NAME says otherwise). Read without
# interpolation, so no value from .env is expanded, and only the name line is kept.
project="$(docker compose config --no-interpolate 2>/dev/null | sed -n 's/^name: *//p' | head -n 1)"
if [ -z "${project}" ]; then
  say "cannot read the Compose project name (is Docker running? is docker-compose.yml valid?)" >&2
  exit 1
fi

phase_log=""
summaries=()

# Container ids of the e2e services of this project, one-off runner containers included.
e2e_containers() {
  local service
  for service in "${SERVICES[@]}"; do
    docker ps -aq --filter "label=com.docker.compose.project=${project}" \
      --filter "label=com.docker.compose.service=${service}"
  done
}

teardown() {
  local status=$?
  trap - EXIT INT TERM
  set +e
  say "removing the e2e containers and network of project ${project} (the app stack and its volumes are not touched)"
  compose rm -sfv "${STACK[@]}"
  # Anything left, for example a runner container of an interrupted `run`. `docker rm -v` removes only anonymous
  # volumes, never a named one such as pgdata or m2.
  local leftovers
  leftovers="$(e2e_containers)"
  if [ -n "${leftovers}" ]; then
    # shellcheck disable=SC2086 # one id per word
    docker rm -fv ${leftovers} >/dev/null
  fi
  local networks
  networks="$(docker network ls -q --filter "label=com.docker.compose.project=${project}" \
    --filter "label=com.docker.compose.network=e2e")"
  if [ -n "${networks}" ]; then
    # shellcheck disable=SC2086 # one id per word
    docker network rm ${networks} >/dev/null
  fi
  if [ -n "${phase_log}" ]; then
    rm -f "${phase_log}"
  fi
  if [ -n "$(e2e_containers)" ]; then
    say "e2e containers are still present after teardown" >&2
    [ "${status}" -eq 0 ] && status=1
  fi
  if [ "${status}" -eq 0 ]; then
    local line
    for line in "${summaries[@]}"; do
      say "${line}"
    done
    say "PASSED (all three phases)"
  else
    say "FAILED (exit ${status})" >&2
  fi
  exit "${status}"
}
trap teardown EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

show_api_logs() {
  say "last lines of the API logs:" >&2
  compose logs --no-color --tail 40 e2eapi e2eapi2 >&2 || true
}

# run_phase <number> <tag>: one Failsafe run in the e2e runner container, selected by JUnit tag.
run_phase() {
  local number="$1" tag="$2" summary
  say "phase ${number}: mvn -Pe2e -Dgroups=${tag} verify"
  phase_log="$(mktemp)"
  if ! compose run --rm -T e2e mvn -B -ntp -Pe2e -Dgroups="${tag}" verify 2>&1 | tee "${phase_log}"; then
    say "phase ${number} (${tag}) failed" >&2
    show_api_logs
    return 1
  fi
  # Failsafe's total line (the per-class lines go on with ", Time elapsed").
  summary="$(tr -d '\r' < "${phase_log}" \
    | grep -oE 'Tests run: [0-9]+, Failures: [0-9]+, Errors: [0-9]+, Skipped: [0-9]+$' | tail -n 1 || true)"
  rm -f "${phase_log}"
  phase_log=""
  if [ -z "${summary}" ] || [[ "${summary}" == "Tests run: 0,"* ]]; then
    say "phase ${number} (${tag}) ran no tests" >&2
    return 1
  fi
  if [[ "${summary}" != *", Failures: 0, Errors: 0, Skipped: 0" ]]; then
    say "phase ${number} (${tag}) did not pass cleanly (a skipped test is a failure): ${summary}" >&2
    return 1
  fi
  summaries+=("phase ${number} (${tag}): ${summary}")
}

started_at() {
  local id
  id="$(compose ps -q "$1")"
  if [ -z "${id}" ]; then
    say "$1 is not running" >&2
    return 1
  fi
  docker inspect -f '{{.State.StartedAt}}' "${id}"
}

say "project ${project}: building the image for e2eapi and e2eapi2"
compose build e2eapi e2eapi2

say "starting ${STACK[*]} (no host ports)"
if ! compose up -d --wait --wait-timeout 180 "${STACK[@]}"; then
  say "the e2e stack did not become healthy" >&2
  show_api_logs
  exit 1
fi

run_phase 1 e2e
run_phase 2 restart-seed

before_1="$(started_at e2eapi)"
before_2="$(started_at e2eapi2)"
say "restarting e2eapi and e2eapi2 (e2edb keeps running, so the state is only in PostgreSQL)"
compose restart e2eapi e2eapi2
after_1="$(started_at e2eapi)"
after_2="$(started_at e2eapi2)"
if [ "${before_1}" = "${after_1}" ] || [ "${before_2}" = "${after_2}" ]; then
  say "the API containers were not restarted: phase 3 would prove nothing" >&2
  exit 1
fi

run_phase 3 restart-verify
