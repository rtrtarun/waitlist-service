#!/bin/sh
# Creates the database roles of H2-08 (roles.sql next to this file). PostgreSQL runs it once, on an empty data
# volume. For an existing volume run it by hand, see the README ("Database roles"). Passwords come from the
# environment and are read by psql itself, so they never appear on a command line or in the server log.
# A subshell, because the image's entrypoint sources scripts that are not executable.
init_roles() (
    set -eu
    : "${DB_APP_PASSWORD:?DB_APP_PASSWORD is not set}"
    : "${DB_MIGRATOR_PASSWORD:?DB_MIGRATOR_PASSWORD is not set}"
    psql -q -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" <<'SQL'
SET log_statement = 'none';
SET log_min_error_statement = 'panic';
-- Duration logging and transaction sampling write the statement text too, whatever log_statement says.
SET log_min_duration_statement = -1;
SET log_min_duration_sample = -1;
SET log_transaction_sample_rate = 0;
SET log_duration = off;
\getenv app_password DB_APP_PASSWORD
\getenv migrator_password DB_MIGRATOR_PASSWORD
\o /dev/null
SELECT set_config('roles.app_user', 'waitlist_app', false),
       set_config('roles.app_password', :'app_password', false),
       set_config('roles.migrator_user', 'waitlist_migrator', false),
       set_config('roles.migrator_password', :'migrator_password', false);
\o
\i /opt/waitlist/roles.sql
SQL
)
init_roles
