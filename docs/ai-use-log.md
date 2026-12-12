# AI Prompt and Use Record

## Entry 1: Planning, skills and architecture contract
- **Prompt (summary):** Understand the assessment PDF; find relevant plugins/skills; create local Java skills; then implement a single-offering waitlist per a supplied architecture contract (Java records/enums, ReentrantLock, LinkedHashSet-based FIFO, skip-and-retain).
- **AI response summary:** Created docs, project skills (java-core, java-architect, java-quality, waitlist-java-tdd, waitlist-design-spec, ai-use-log), pom, model/api/service classes, and JUnit 5 tests.
- **Decision:** Accepted the contract largely as given. Edited: upgraded to Java 21 / SequencedSet per review; added README limitations. Rejected: third-party Spring-oriented Java plugins (out of scope, not installed). Rejected: a Queue-based design (cannot skip-and-retain).
- **Files:** pom.xml, src/main/**, src/test/**, CLAUDE.md, README.md.
- **Verification:** PENDING. JDK/Maven were not installed in the authoring environment, so the code has not been compiled and `mvn test` has not been run. The Red step of TDD was not demonstrated (tests and implementation were written together). Must run `mvn test` and record the result here before submission.

## Review checklist status (java-quality)
Not yet performed; to run after tests are green: `/code-review high`, `/simplify`, mutation checks (remove lock, break FIFO).
