# Course Waitlist Assessment

Task: see docs/01-problem-statement.md. Guide: docs/02-understanding-guide.md.

## Stack (no starter supplied -> minimal fallback)
- Java 21, Maven, JUnit 5. No Spring/ORM/frontend. Scope extended by the owner: JDK-only HTTP API (OpenAPI at src/main/resources/openapi/openapi.yaml), PostgreSQL (JDBC + HikariCP), Docker. The in-memory store remains the reference implementation.
- Run everything: `docker compose --profile test run --rm tests` (no local JDK needed). Run app: `docker compose up -d --build`.
- New behavior = new test in the abstract CourseOfferingServiceTest (must pass on both implementations); keep openapi.yaml and HttpStatusMapper in sync (a contract test enforces it). Architecture: docs/architecture.md.
- In-memory store; one `ReentrantLock` per `InMemoryCourseOfferingService` (not `synchronized`: avoids virtual-thread pinning, explicit scope); `ConcurrentHashMap` inside `InMemoryLearnerDirectory`; state in `SequencedSet` backed by `LinkedHashSet`.
- Package: `com.assessment.waitlist`. Tests mirror the package under `src/test/java`.

## Rules
- Policy (fixed, do not make configurable): prerequisites = learner completed all required courses; ineligible learner is rejected on join, and SKIPPED-but-RETAINED (keeps position) at promotion.
- Waitlist drop: a waitlisted learner who drops gets `REMOVED_FROM_WAITLIST`; no promotion. Re-enroll goes to the tail.
- Live eligibility: prerequisites are evaluated live via `LearnerDirectory` on both `enroll` and promotion.
- Full contract: docs/04-architecture-contract.md. Full design: docs/design-spec.md (code and spec must agree).
- Operations return a result object with a clear status code; never throw for normal business failures; failed ops leave state unchanged.
- Invariants: enrolled <= capacity; learner appears once across enrolled+waitlist; FIFO; drop+promote atomic.
- Test first (red-green-refactor). Run: `mvn test`.
- Log every AI-assisted step in docs/ai-use-log.md as it happens (use the ai-use-log skill). Never put secrets/personal data in prompts or logs.

## Project skills (.claude/skills)
- waitlist-java-tdd: implement + test workflow
- waitlist-design-spec: write the design spec
- ai-use-log: maintain the prompt/use record
- java-core / java-architect / java-quality: local equivalents of the third-party Java plugins, scoped to this task

## Which existing skill/plugin to use when (see docs/03-tooling-plan.md)
| Phase | Use |
|---|---|
| Design gate (before code) | project skill `java-architect` |
| Java style | project skill `java-core` |
| Review checklist | project skill `java-quality` (then `/code-review high`) |
| Design spec | project skill `waitlist-design-spec` (export to Word/PDF only if asked: `docx` / `pdf` skills) |
| Implement + tests | project skill `waitlist-java-tdd` |
| Concurrency/bug review | `/code-review high` on the diff (focus: lock scope, atomic drop+promote) |
| Cleanup | `/simplify` after tests are green |
| Security pass (optional, light) | `/security-review` |
| AI record | project skill `ai-use-log` |
Not used (out of scope): dataviz, browser/computer-use, pptx, xlsx, Google skills, claude-api, loop/schedule, ship/steward (no git/GitHub yet).

## Submission checklist
Code+tests, docs/design-spec.md, docs/ai-use-log.md, README.md (setup + `mvn test`), Limitations section. Keep personal names/paths out of the AI log and prompts.
