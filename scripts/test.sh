#!/usr/bin/env bash
# Full test suite with no setup: no .env to write and no secret to make up.
#
# Runs `docker compose --profile test run --rm tests` (unit, contract, property, architecture and PostgreSQL tests;
# the JaCoCo gate runs at verify). The test database lives on tmpfs, so it gets random throwaway values for this
# run only: POSTGRES_PASSWORD, DB_APP_PASSWORD, DB_MIGRATOR_PASSWORD and AUTH_HMAC_SECRET. They are exported to
# Compose only, never written to a file and never printed. They override the same names in an existing .env for
# this run; the app stack (db, api) and its data are not touched.
#
# Needs Docker with Compose v2 and openssl. Usage: bash scripts/test.sh
set -euo pipefail

cd "$(dirname "$0")/.."

POSTGRES_PASSWORD="$(openssl rand -hex 24)"
DB_APP_PASSWORD="$(openssl rand -hex 24)"
DB_MIGRATOR_PASSWORD="$(openssl rand -hex 24)"
AUTH_HMAC_SECRET="$(openssl rand -hex 32)"
AUTH_ISSUER="${AUTH_ISSUER:-http://localhost/waitlist-test}"
AUTH_AUDIENCE="${AUTH_AUDIENCE:-waitlist-api}"
export POSTGRES_PASSWORD DB_APP_PASSWORD DB_MIGRATOR_PASSWORD AUTH_HMAC_SECRET AUTH_ISSUER AUTH_AUDIENCE

# A test database left from an earlier run still has that run's password: remove it first and after.
remove_testdb() { docker compose --profile test rm --force --stop testdb >/dev/null 2>&1 || true; }
remove_testdb
trap remove_testdb EXIT

docker compose --profile test run --rm tests
