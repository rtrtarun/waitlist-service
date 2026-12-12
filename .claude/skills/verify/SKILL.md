---
name: verify
description: Run the course waitlist definition-of-done checks locally in Docker (full Maven test suite including PostgreSQL, image build, smoke call). Use before reporting a task done, before committing, or when asked to check that everything passes.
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
6. Smoke call (if HTTP, config or packaging changed): `docker compose up -d --build`, then
   `curl -fs localhost:8080/v1/health` must print `{"status":"UP"}`. Once auth exists (task S1-07), also run the authenticated curl sequence from README.md.
7. If `openapi.yaml` or a route changed: the contract test in step 3 covers it; confirm it ran (`WaitlistHttpApiTest`).

Report each step as pass or fail with the failing output, and paste the `Tests run:` lines. Do not report done while any step fails.
