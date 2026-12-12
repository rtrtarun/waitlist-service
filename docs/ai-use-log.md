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

## Entry 3: Security design, implementation handbook, skills cleanup (design only)
- **Prompt (summary):** Check the design docs and Claude configuration, make what is needed for a complete implementation, and add authentication and authorization with RBAC. The owner then redirected: design only (a smaller model will implement), remove unnecessary skills, and use the owner's own skills from their other repositories.
- **AI response summary:** Wrote docs/security-design.md (threat model, bearer JWT validation, RBAC + ownership rule, endpoint matrix, check ordering, RFC 9457 errors, logging, test plan) and docs/implementation/README.md (owner actions, tasks S1-01 to S1-09 and H2-01 to H2-08, brief template, twelve rules). Adopted the owner's `task`/`verify`/code-review skills and `implementer`/`reviewer` agents, adapted to this repo; removed five overlapping project skills; rewrote CLAUDE.md; fixed stale statements in design-spec, the contract doc, the tooling plan, architecture and production-architecture.
- **Decision:** Edited. An auth implementation had been started in code; it was reverted uncommitted when the owner asked for design only. Kept the domain interface security-free (enforcement in an application-layer service) so the verified core does not change. Rejected an "auth disabled" dev mode (dev uses real HS256 tokens instead).
- **Files:** docs/security-design.md, docs/implementation/README.md, CLAUDE.md, .claude/skills/*, .claude/agents/*, docs (stale-line fixes).
- **Verification:** Documentation only; no code changed, so the last verified build (Entry 2: 46 tests green) still applies. Every replaced line was asserted to exist exactly once before editing.

## Entry 4: External architecture review folded into the security design
- **Prompt (summary):** A pasted architecture review raised four traps (JWT algorithm confusion, multi-role union and exact subject matching, HTTP router rejecting edge characters before auth, leak-free public endpoints) and recommendations for owner decisions O1, O2 and O5.
- **AI response summary:** Checked each point against the design and the running server. Algorithm pinning and the role union were already specified; added explicit tests and a JWKS refresh rate limit. Confirmed the router point by probing the running container: the JDK server answers `%zz` with its own HTML 400 before application code, which contradicted the design's "learner gets 403 before 400" claim for that input class.
- **Decision:** Edited. Documented the server-level 400 as an accepted exception (syntax-only, identical for every caller, so not an oracle) with a pinned edge-case table rather than building a workaround. Accepted: roles claim as a name or JSON Pointer (unblocks any identity provider by configuration, simpler than a pluggable extractor interface); self-status endpoint designed as S1-10 but left gated on the owner (O2); idempotency scope and request hash for H2-07. Owner decisions O3 and O4 left to the owner.
- **Files:** docs/security-design.md, docs/implementation/README.md, docs/ai-use-log.md.
- **Verification:** curl against the running API container: `%zz` -> 400 text/html (server), `%2F` -> decoded into the id, empty segment and `%20` -> 400 `INVALID_REQUEST` (domain, no auth yet). Documentation only; no code changed.

## Entry 5: Second architecture review folded into the security design
- **Prompt (summary):** A second pasted review asked for five specification fixes (logging layer split and log sanitization; https-only JWKS with explicit Nimbus builder and timeouts; multiple Authorization headers, token length cap and null role values; allow-list matched on method and path plus decode failures; dual 400 media types), plus cross-document cleanups.
- **AI response summary:** Verified the claims first. `LearnerRegistry` already exists (spec now says reuse it). Probing the running API showed `a%0Ab` is accepted as a learner id containing a newline, so log sanitization is required, not optional; `%FF` decodes to U+FFFD; `POST /v1/health` currently returns 405 unauthenticated. The review's suggestion that `%ZZ` should become a problem+json 400 at route match is moot in practice (the JDK server rejects it earlier, per Entry 4); kept as a defensive rule.
- **Decision:** Accepted all five fixes with chosen semantics: decision logging stays in `SecuredWaitlistService` with protocol-neutral fields (HTTP fields go to the H2-05 access log); `roles: null` = no roles, mixed arrays = 401; allow-list on (method, path) so `POST /v1/health` without a token becomes 401. Did not decide tightening the learner id rule (domain behaviour change): recorded as owner action O6.
- **Files:** docs/security-design.md, docs/implementation/README.md, docs/design-spec.md, docs/ai-use-log.md.
- **Verification:** curl against the running API container for `%FF`, `a%0A`, `%0Aa`, `a%0Ab` and `POST /v1/health`; `ls` of the `api` package. Documentation only; no code changed.

## Entry 6: Submission decision and PDF compliance check
- **Prompt (summary):** Asked whether the repo is still the assessment submission. The owner answered that the application will be submitted, checked against the PDF, as a production-grade solution.
- **AI response summary:** Wrote docs/submission.md: acceptance criteria, deliverables and candidate expectations from the PDF mapped to evidence; the scope boundaries this build goes beyond (PostgreSQL, Docker, planned identity integration) declared with mitigation; a recommended cut line (S1 plus H2-01, H2-02, H2-06); submission tasks SUB-01 to SUB-04.
- **Decision:** Edited. Did not hide the scope departures; stated the grading risk plainly and left accepting it to the owner. Flagged two gaps against the PDF: prompts recorded only as summaries (SUB-02), and the referenced rubric file that was never supplied.
- **Files:** docs/submission.md, docs/implementation/README.md, CLAUDE.md, docs/ai-use-log.md.
- **Verification:** Each acceptance criterion was matched to an existing test name in the repository. Documentation only; no code changed.

## Entry 7: S1-01 security model (Role, Permission, Principal, AccessPolicy)
- **Prompt (summary):** Implement task S1-01: the four security types exactly as security-design 5.2, 5.3 and 6, pin nimbus-jose-jwt 9.40, write the AccessPolicy unit tests from section 10.
- **AI response summary:** Added `Role` (with lenient `parse`), `Permission`, `Principal` (validated, defensive copy), and `AccessPolicy` (single grant table, permission union, exact case-sensitive ownership check, null target denied). 9 unit tests cover each role, multi-role union, no roles, exact ownership (case, leading/trailing space), principal validation and role parsing. Dependency added to pom.xml but unused until S1-02.
- **Decision:** Accepted. Implementation details chosen where the design is silent are recorded in implementation README section 8 (lenient parse meaning, subject validation).
- **Files:** pom.xml, src/main/java/com/assessment/waitlist/security/{Role,Permission,Principal,AccessPolicy}.java, src/test/java/com/assessment/waitlist/security/AccessPolicyTest.java, docs/implementation/README.md, docs/ai-use-log.md.
- **Verification (executed):** `docker compose --profile test run --rm tests` -> AccessPolicyTest 9, WaitlistHttpApiTest 5, PostgresCourseOfferingServiceTest 20, InMemoryCourseOfferingServiceTest 21; total Tests run: 55, Failures: 0, Errors: 0, Skipped: 0, BUILD SUCCESS. `docker compose build api` succeeded.

## Entry 8: Test strategy and milestone T (design only)
- **Prompt (summary):** The owner asked for every kind of test: JUnit unit tests, integration, end-to-end and contract tests, and others needed for a production-grade submission.
- **AI response summary:** Wrote docs/test-strategy.md. It covers: the current state and gaps per test level; a level table (unit, domain behaviour, property, PostgreSQL integration, HTTP, security, contract, architecture, end-to-end, coverage, mutation, performance); conventions; commands; a detailed design for each level; traceability from the PDF acceptance criteria to every level; a definition of done; and what is out of scope with reasons. Added milestone T (T-01 to T-10) to the backlog. T-01, T-02 and T-05 are ordered before S1-02, so contract validation guards the S1 HTTP changes. Added T to the submission cut line.
- **Decision:** Edited. Lead review of S1-01 before this: the lead re-ran the suite (55 tests, 0 failures, 0 skipped), read the four classes against security-design 5.2, 5.3 and 6, and corrected the S1-01 note. Its "lenient parse" choice is security-design 4.4 exactly, so it is not a departure. Rejected Pact contracts (no consumer exists), CI (no remote, O4) and load-test gates (no latency target). Added a warning that `docker compose --profile e2e down -v` would delete the app's database volume.
- **Files:** docs/test-strategy.md, docs/implementation/README.md, docs/submission.md, CLAUDE.md, docs/ai-use-log.md.
- **Verification:** Documentation only. Test names in the traceability table checked against the test sources; the 55-test baseline is from the lead's own run on branch feature/s1-auth.
