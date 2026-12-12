# AI Prompt and Use Record

## Entry 1: Planning, skills and architecture contract
- **Prompt (summary):** Understand the assessment PDF; find relevant plugins/skills; create local Java skills; then implement a single-offering waitlist per a supplied architecture contract (Java records/enums, ReentrantLock, LinkedHashSet-based FIFO, skip-and-retain).
- **AI response summary:** Created docs, project skills (java-core, java-architect, java-quality, waitlist-java-tdd, waitlist-design-spec, ai-use-log), pom, model/api/service classes, and JUnit 5 tests.
- **Decision:** Accepted the contract largely as given. Edited: upgraded to Java 21 / SequencedSet per review; added README limitations. Rejected: third-party Spring-oriented Java plugins (out of scope, not installed). Rejected: a Queue-based design (cannot skip-and-retain).
- **Files:** pom.xml, src/main/**, src/test/**, CLAUDE.md, README.md.
- **Verification:** Initially PENDING (no JDK on the host). Superseded by Entry 2 (tests run in Docker). The Red step of TDD was never demonstrated (tests and implementation were written together).

## Review checklist status (java-quality)
Not yet performed; to run after tests are green: `/code-review high`, `/simplify`, mutation checks (remove lock, break FIFO).

## Entry 2: HTTP/OpenAPI, PostgreSQL layer, Docker, containerized verification
- **Prompt (summary):** Expose the service as an API with an OpenAPI contract; use PostgreSQL as the persistence layer; make it a runnable Docker container; write a detailed architecture document.
- **AI response summary:** Added a JDK-only HTTP adapter, OpenAPI file, PostgreSQL service/directory/migration (row-lock transactions), a shared abstract test suite, Dockerfile and Compose stack, and docs/architecture.md.
- **Decision:** Accepted the design. Edited/self-corrected: moved the directory-failure test to the in-memory subclass because the Postgres service reads learners on its own connection; avoided a second pooled connection inside a transaction (pool-exhaustion deadlock risk); added a separate throwaway test database after the first test run left a different offering definition in the app database and the startup definition check correctly refused to start. Rejected: Spring/ORM, a JSON library (small fixed shapes), unmeasured memory figures.
- **Files:** pom.xml, src/main/**/http, persistence, resources/openapi, resources/db, Dockerfile, docker-compose.yml, tests.
- **Verification (executed):** `docker compose --profile test run --rm tests` -> Tests run: 46, Failures: 0, Errors: 0, Skipped: 0, BUILD SUCCESS (21 in-memory, 20 PostgreSQL, 5 HTTP/contract). `docker compose up -d --build` -> health 200; manual curl of the 201/422/200/404 paths; state persisted across an API container restart. The WARNING stack trace in test output is the intended logged directory-failure case.
- **Not yet done:** `/code-review high`, `/simplify`, mutation checks (removing the lock / FOR UPDATE), authentication.
