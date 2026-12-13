---
name: verify
description: Run the course waitlist definition-of-done checks locally in Docker (full Maven test suite including PostgreSQL, image build, end-to-end suite, smoke call). Use before reporting a task done, before committing, or when asked to check that everything passes.
---

Run from the repo root in Git Bash. There is no local JDK or Maven: everything runs in Docker.

1. Docker is up: `docker info >/dev/null && echo ok`. If not, start Docker Desktop and wait.
2. `.env` exists (copy `.env.example` and fill it in if not). Never print its contents.
3. Full test suite, including the PostgreSQL tests, against a throwaway database:
   `docker compose --profile test run --rm tests 2>&1 | grep -E "Tests run:|FAIL|ERROR|BUILD"`
   Pass only if the last summary shows `Failures: 0, Errors: 0, Skipped: 0` and `BUILD SUCCESS`.
   The `tests` service runs `mvn -B verify`, which also writes the JaCoCo coverage report to `target/site/jacoco/index.html` (figures in `target/site/jacoco/jacoco.csv`; report only, no gate until T-08).
   `Skipped` above 0 means the PostgreSQL suite did not run: that is a failure.
   A `WARNING ... directory down` stack trace is the intended output of one test.
4. Stop the test database: `docker compose --profile test stop testdb`.
5. Image builds: `docker compose build api`.
6. End-to-end suite (T-07), against the built image with two API containers on one database:
   `bash scripts/e2e.sh 2>&1 | grep -E "^e2e:|Tests run:|FAIL|BUILD"`
   Pass only if the output ends with `e2e: PASSED (all three phases)` after one `e2e: phase N (...)` total line per phase (`e2e`, `restart-seed`, `restart-verify`), each with `Failures: 0, Errors: 0, Skipped: 0`. A phase that runs no tests or skips one fails the script.
   The script publishes no host ports and uses no fixed container names, so it runs beside the app stack and other checkouts. It removes only its own containers and network; the app stack and its `pgdata` volume are untouched. Never run `docker compose --profile e2e down -v`: that removes the app stack and deletes `pgdata`.
7. Smoke call (if HTTP, config or packaging changed): `docker compose up -d --build`, then
   `curl -fs localhost:8080/v1/health` must print `{"status":"UP"}`. Once auth exists (task S1-07), also run the authenticated curl sequence from README.md.
8. If `openapi.yaml` or a route changed: the contract test in step 3 covers it; confirm it ran (`WaitlistHttpApiTest`).

Report each step as pass or fail with the failing output, and paste the `Tests run:` lines. Do not report done while any step fails.
