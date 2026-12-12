# Course Waitlist (single offering)

Java 21, Maven, JUnit 5. No Spring, no database, no UI. In-memory store.

## Quick start with Docker (API + PostgreSQL)
```bash
cp .env.example .env              # set POSTGRES_PASSWORD
docker compose up -d --build      # API on http://localhost:8080, contract at /v1/openapi.yaml
curl -X PUT "localhost:8080/v1/learners/a?completedCourses=CS101"
curl -X PUT localhost:8080/v1/offering/enrollments/a
curl localhost:8080/v1/offering
```
Run all tests (incl. PostgreSQL) in containers: `docker compose --profile test run --rm tests`.
Without `DATABASE_URL` the API uses the in-memory store. Architecture: `docs/architecture.md`.

## Local setup (no Docker)
Install JDK 21 and Maven 3.9+, then verify: `java -version`, `mvn -v`. PostgreSQL tests are skipped unless `TEST_DATABASE_URL` is set.

## Run
- Tests: `mvn test`
- Demo: `mvn -q compile` then `java -cp target/classes com.assessment.waitlist.cli.WaitlistDemoCli`

## Policy (assumptions)
- Prerequisite: learner must have completed ALL offering prerequisites, evaluated live via `LearnerDirectory` at enroll and at promotion.
- Ineligible learner tries to enroll/join: rejected (`PREREQUISITE_NOT_MET`), never waitlisted.
- Ineligible learner at queue front at promotion time (eligibility changed): skipped, retains position; next eligible is promoted.
- Waitlisted learner dropping: `REMOVED_FROM_WAITLIST`, no promotion. Re-enroll goes to the tail.
- Domain failures return status codes; only invalid config/learner construction throws.

## Docs
`docs/` contains the problem, guide, tooling plan, architecture contract; design spec and AI log are tracked in `docs/design-spec.md` and `docs/ai-use-log.md`.

## Limitations and follow-up risks
- In-memory mode loses state on restart; use the PostgreSQL mode (Docker Compose) for persistence.
- One coarse lock per offering; fine here, a bottleneck at scale (would need DB transactions / row locks).
- Promotion scans the waitlist linearly (O(n)).
- No event when a waitlisted learner becomes eligible; they are only considered at the next drop.
- Learner IDs must be pre-trimmed; no identity integration.
- A directory failure for one waitlisted candidate during promotion is logged (System.Logger, WARNING) and treated as ineligible-for-now; failures during enroll propagate with no state change.
- The HTTP API has no authentication and `PUT /v1/learners/{id}` is an open setup endpoint; put it behind a gateway or remove it before real use.
- Schema migration is a single create-if-not-exists script (no versioned migrations).
