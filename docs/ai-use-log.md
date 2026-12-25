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

## Entry 9: T-01 test foundations (JaCoCo report, Failsafe e2e profile)
- **Prompt (summary):** Implement task T-01: JaCoCo report without a gate, Failsafe only in a new `e2e` profile that skips Surefire, the Compose `tests` service running `mvn -B verify`, a minimal `junit-platform.properties`, and the verify skill update.
- **AI response summary:** Added jacoco-maven-plugin 0.8.16 (prepare-agent, report at verify) and an `e2e` profile with Surefire `skipTests` and Failsafe 3.2.5 on `**/*E2EIT.java`. Changed the `tests` command to `mvn -B verify`. Added a comment-only `junit-platform.properties`. Updated verify step 3 with the coverage report path. Recorded both plugins in README section 8.
- **Decision:** Accepted. Chose `skipTests` in the Surefire plugin configuration rather than the property, because Failsafe also reads the property and would be skipped too.
- **Files:** pom.xml, docker-compose.yml, src/test/resources/junit-platform.properties, .claude/skills/verify/SKILL.md, docs/implementation/README.md, docs/ai-use-log.md.
- **Verification (executed):** `docker compose --profile test run --rm tests` -> AccessPolicyTest 9, WaitlistHttpApiTest 5, PostgresCourseOfferingServiceTest 20, InMemoryCourseOfferingServiceTest 21; Tests run: 55, Failures: 0, Errors: 0, Skipped: 0, BUILD SUCCESS. `target/site/jacoco/index.html` produced: line 84.0% (520/619), branch 78.2% (212/271). `mvn -B -Pe2e verify` succeeds (Surefire skipped, Failsafe runs, no E2E tests yet). `docker compose build api` succeeded.

## Entry 10: T-02 unit gaps (model, status mapper, Json, path decoding, AppConfig, demo CLI)
- **Prompt (summary):** Implement task T-02: unit tests from test-strategy 6.1, extract `AppConfig.fromEnv` from `WaitlistApiApplication` with no behaviour change, make `decode` package-private, add a demo CLI smoke test.
- **AI response summary:** Added `AppConfig` (record, same defaults and in-memory vs PostgreSQL choice; errors name the variable and omit the value; `toString` omits secrets) and `WaitlistApiApplication` now uses it. Added `ModelRecordsTest`, `HttpStatusMapperTest` (every enum value against the architecture.md table; codes matched the code), `JsonTest` (exact strings), `PathDecodeTest`, `AppConfigTest`, `WaitlistDemoCliTest` (captured stdout).
- **Decision:** Accepted. Intended rule-10 fix recorded in implementation README section 8 (old parse errors printed the value). A contradiction is reported, not resolved: test-strategy lists an empty `OFFERING_ID` as failing, but current behaviour treats blank as unset.
- **Files:** src/main/java/com/assessment/waitlist/http/{AppConfig,WaitlistApiApplication,WaitlistHttpServer}.java, src/test/java/com/assessment/waitlist/{model/ModelRecordsTest,http/HttpStatusMapperTest,http/JsonTest,http/PathDecodeTest,http/AppConfigTest,cli/WaitlistDemoCliTest}.java, docs/implementation/README.md, docs/ai-use-log.md.
- **Verification (executed):** `docker compose --profile test run --rm tests` -> Tests run: 129, Failures: 0, Errors: 0, Skipped: 0, BUILD SUCCESS (new: model 22, HttpStatusMapper 12, Json 18, PathDecode 5, AppConfig 16, CLI 1; the original 55 unchanged). JaCoCo: line 87.9%, branch 87.3%. `docker compose build api` succeeded; `curl -fs localhost:8080/v1/health` -> `{"status":"UP"}`.

## Entry 11: T-05 contract validation (wave A, parallel worktree)
- **Prompt (summary):** Implement T-05 from the handbook: validate every HTTP exchange against `openapi.yaml`, check spec validity and examples, add a negative self-test, and add a coverage test that ties every documented (method, path, status) to a scenario. Run in its own worktree as part of the first parallel wave.
- **AI response summary:** Added the test-scope Atlassian validator (2.46.1), an `OpenApiContract` helper used at one choke point in `WaitlistHttpApiTest`, and `ContractCoverageTest` (8 tests). It found no mismatch between spec and code. It did find a production bug: the 500 handler never sends a response because `try (ex)` closes the exchange before the `catch` runs.
- **Decision:** Accepted. The lead confirmed the bug in the source and left production code unchanged in this task. The bug is recorded in handbook section 3, and S1-04 fixes it and replaces the test pin. The lead also accepted the two extra exclusions (undocumentable 404/405; response-only validation for blank ids) and recorded them in section 8, together with the Jackson BOM alignment. Rejected validator 3.0.0, which is only a relocation pom.
- **Files:** pom.xml, src/test/java/com/assessment/waitlist/http/{OpenApiContract,ContractCoverageTest,WaitlistHttpApiTest}.java, docs/implementation/README.md, docs/ai-use-log.md.
- **Verification (executed by the lead on the merged branch):** `docker compose --profile test run --rm tests`: Tests run: 137, Failures: 0, Errors: 0, Skipped: 0, BUILD SUCCESS.

## Entry 12: S1-03 secured service and log sanitizer (wave A, stacked PR)
- **Prompt (summary):** Implement S1-03 in a parallel worktree: `AccessDeniedException`, `SecuredWaitlistService` (policy check before every domain call, one protocol-neutral decision line) and the shared `LogSanitizer`, per security-design 5.5, 6, 8 and 10. Explain the behaviour under concurrency and against an attacker.
- **AI response summary:** Three classes and 35 tests (counting decorators prove no domain call happens on a denial, plus a before/after state comparison and a JUL capture of log lines). The concurrency analysis: the service is stateless and the check reads only the immutable principal and target id, so there is no time-of-check to time-of-use gap. A 14-row attacker table covers IDOR, look-alike ids, CRLF and field forgery, flooding and leaks.
- **Decision:** Edited after review. The reviewer agent found no Critical or Major issues and three Minors, all fixed by the same implementer: the ownership label moved into `AccessPolicy` (rule 2); supplementary characters are escaped per UTF-16 unit; exactly one decision line on every path, including `Error`, with ERROR at WARNING. The lead accepted the implementer's choices where the design is silent (outcome labels, line format, extra escaping) and recorded them in section 8. The review's out-of-scope finding (unsanitized ids in a domain debug log) is recorded in section 3 for S1-08.
- **Files:** security/{AccessDeniedException,SecuredWaitlistService,LogSanitizer,AccessPolicy}.java, security/{SecuredWaitlistServiceTest,LogSanitizerTest,AccessPolicyTest}.java, docs/implementation/README.md, .claude/skills/task/SKILL.md, docs/ai-use-log.md.
- **Verification (executed by the lead on the rebased branch):** `docker compose --profile test run --rm tests`: Tests run: 178, Failures: 0, Errors: 0, Skipped: 0, BUILD SUCCESS. Separately, the WebSearch on the nimbus advisory raised in S1-02 found that trackers disagree on whether 9.40 is affected, so the pin moves to 10.x in S1-02.

## Entry 13: S1-04 RFC 9457 problem details and the 500 fix (wave B, stacked PR)
- **Prompt (summary):** Implement S1-04 in a parallel worktree. Replace `Json.error` with an RFC 9457 writer for every non-domain error, using the fixed texts in security-design 7. Fix the handler bug T-05 found, logging the exception class only. Update `openapi.yaml` (`Problem` replaces `Error`, per-response media types, the note about the server's HTML 400), and replace the three test pins with real 500 scenarios.
- **AI response summary:** `handle` now routes inside `try`, sends a 500 problem+json from `catch` if no headers have gone out, and closes the exchange in `finally`. 404, 405 (with `Allow`), learner-put 400 and 500 are problem+json; domain results are unchanged `application/json`. Three new HTTP tests, and the contract coverage test now produces the 500s with throwing stubs.
- **Decision:** Accepted. The lead recorded the implementer's choices (type slug, titles, no `code` enum yet) and the accepted risk that the learner-put 400 detail echoes the caller's own id, to revisit in S1-08. The touch to `JsonTest` outside the file list was necessary for compilation and is recorded.
- **Files:** http/{Json,WaitlistHttpServer}.java, openapi.yaml, http/{WaitlistHttpApiTest,ContractCoverageTest,JsonTest}.java, docs/implementation/README.md, docs/ai-use-log.md.
- **Verification (executed by the lead on the rebased branch):** `docker compose --profile test run --rm tests`: Tests run: 181, Failures: 0, Errors: 0, Skipped: 0, BUILD SUCCESS. The smoke call on the built image (`docker compose up -d --build`) gave health 200 `{"status":"UP"}`, unknown path 404 `application/problem+json` with code `NOT_FOUND`, and `POST /v1/offering` 405 with `Allow: GET` and code `METHOD_NOT_ALLOWED`.

## Entry 14: S1-02 token verification (wave A, stacked PR)
- **Prompt (summary):** Implement S1-02 in a parallel worktree: `TokenVerifier`, `AuthenticationException` and `JwtTokenVerifier` with HMAC (HS256) and JWKS (RS256, ES256) modes, `fromConfig`, a test-only in-memory key source, and every verifier case in security-design 10, including `alg: none`, JSON Pointer roles and the JWKS refresh rate limit. Then fix the review findings and move the library to the newest 10.x release.
- **AI response summary:** A verifier on nimbus-jose-jwt with fixed reason texts, exact issuer and audience match, a 16 KB token cap and an https-only JWKS source (2 s timeouts, 50 KB limit, rate limited). 133 verifier tests and 11 role tests, covering algorithm confusion, embedded `jwk`/`jku`/`x5u` headers, unknown `crit`, unknown-kid floods, deep nesting, non-string and padded `sub`, and look-alike role names. The library behaviour the design relies on (rate limiter, cache defaults, nesting limit, `sub` coercion) was checked against the jar.
- **Decision:** Edited after review. The reviewer agent found one Major (`Role.parse` mapped Unicode look-alikes and a leading NUL to roles) and eight Minors (test precision, reason mapping for rate-limited fetches, non-string `sub`, `kid` in HMAC mode, padded issuer and audience, Javadoc); the same implementer fixed all of them. The lead decided to upgrade from 9.40 to 10.11.1 because advisory trackers disagree on 9.40, and recorded the rate-limit departure, the kept `typ` default (owner action O1) and the `sub`/learner-id mismatch (owner action O6) in the handbook.
- **Files:** pom.xml, security/{TokenVerifier,AuthenticationException,JwtTokenVerifier,Role}.java, security/{JwtTokenVerifierTest,RoleTest}.java, docs/implementation/README.md, docs/ai-use-log.md.
- **Verification (executed by the lead on the rebased branch):** `docker compose --profile test run --rm tests`: Tests run: 325, Failures: 0, Errors: 0, Skipped: 0, BUILD SUCCESS.

## Entry 15: T-04 PostgreSQL integration suite (wave B, stacked PR)
- **Prompt (summary):** Implement T-04 in a parallel worktree: PostgreSQL integration tests for restart survival, definition drift, concurrent migration, two service instances on one database, store outage and the primary-key backstop (test-strategy 6.3), with no credentials in any failure message.
- **AI response summary:** `PostgresPersistenceTest` with 10 tests, reusing the shared invariant assertions. The implementer found that test-strategy 6.3 named the wrong exception for drift; the code and architecture.md agree on `IllegalStateException`.
- **Decision:** Edited after review. The lead decided to correct test-strategy 6.3 rather than the code. The reviewer agent found one Major: the two-instance bursts were mostly serialized because HikariCP fills its pool slowly, so the tests would not reliably catch a missing row lock. The same implementer warmed the pools, added 5 rounds, reshaped the mixed burst so newcomers race drops for freed seats, walked the full exception graph for credentials and asserted the constraint name instead of message text. A local experiment removing `FOR UPDATE` then failed both bursts in 3 of 3 runs (not committed). Out-of-scope findings (silent HikariCP logging from an slf4j version clash, rollback masking the original error, test credential defaults) are recorded in section 3.
- **Files:** persistence/PostgresPersistenceTest.java, docs/test-strategy.md, docs/implementation/README.md, docs/ai-use-log.md.
- **Verification (executed by the lead on the rebased branch):** `docker compose --profile test run --rm tests`: Tests run: 335, Failures: 0, Errors: 0, Skipped: 0, BUILD SUCCESS (`PostgresPersistenceTest` 10 tests, 8.3 s).

## Entry 16: S1-05 HTTP authentication and wiring (stacked PR #23, with S1-06 and S1-07)
- **Prompt (summary):** Implement S1-05: bearer parsing, 401 with `WWW-Authenticate`, the public allow-list, check order 1 to 5 from security-design 5.5, every protected route through `SecuredWaitlistService`, 403 mapping, and the HTTP cases and path-segment edge-case table from security-design 10. Explain the behaviour under concurrency and against an attacker.
- **AI response summary:** `WaitlistHttpServer` now takes a `TokenVerifier` and a `SecuredWaitlistService`; the handler matches the route (404), serves the two public routes, authenticates (401), checks the method (405) and makes one secured call (403 on denial). `WaitlistHttpApiTest` sends real HS256 tokens and pins the ordering cases and each row of the edge-case table.
- **Decision:** Edited after review. The reviewer agent found no Critical or Major issues and six Minors, all fixed in a second commit. Three choices where the design is silent or differs are recorded in implementation README section 8: the `invalid_token` challenge is also used for several `Authorization` headers and for an empty bearer token, a decode failure gives a fixed "Malformed request path." 400, and `%zz` escapes get the JDK server's plain 400 before the handler. The PR was merged with S1-06 and S1-07 as one stack because the CI image check needs all three.
- **Files:** http/{WaitlistHttpServer,WaitlistApiApplication}.java, http/WaitlistHttpApiTest.java and its test auth helper, docs/implementation/README.md, docs/ai-use-log.md.
- **Verification:** Not recorded per task at the time. This entry was written in the S1-09 bookkeeping from the lead's notes and the merged code, not at the time of the work. The merged result is covered by the 411-test run in Entry 23 (`WaitlistHttpApiTest`: 35 tests).

## Entry 17: S1-06 contract changes for authentication (stacked PR #23)
- **Prompt (summary):** Implement S1-06: the OpenAPI changes from security-design 9 and an extended contract test (roles present, 401 and 403 on every protected route, the endpoint matrix in the spec descriptions matching security-design 5.4).
- **AI response summary:** Added `bearerAuth`, a top-level `security` requirement, `security: []` on health and `openapi.yaml`, the `Role` schema, a "Roles:" line per operation derived in the test from `AccessPolicy` rather than retyped, and the breaking-change note in `info.description`. A test pins that the request validator does not enforce the security requirement, so unauthenticated exchanges still validate.
- **Decision:** Accepted. `info.version` stays 1.0.0: security-design 11.2 asks for a note, not a version bump. A future validator upgrade that enforces the requirement will need the test helper to model the `Authorization` header (recorded in section 8).
- **Files:** openapi.yaml, http/WaitlistHttpApiTest.java, docs/implementation/README.md, docs/ai-use-log.md.
- **Verification:** Not recorded per task at the time; written in the S1-09 bookkeeping from the lead's notes and the merged code. Covered by the 411-test run in Entry 23, including the contract tests (`ContractCoverageTest` 8, the contract section of `WaitlistHttpApiTest`).

## Entry 18: S1-07 configuration, dev token CLI and packaging (stacked PR #23)
- **Prompt (summary):** Implement S1-07: `JwtTokenVerifier.fromConfig` at startup with fail-fast messages, `DevTokenCli`, `AUTH_*` in Compose, an updated `.env.example`, and the README token flow.
- **AI response summary:** `WaitlistApiApplication` builds the verifier before any database work. `DevTokenCli` validates the whole configuration through `fromConfig`, mints an HS256 token with no `kid`, verifies it once before printing, and prints only the token on standard output. Compose `api` gets `AUTH_ISSUER`, `AUTH_AUDIENCE`, `AUTH_HMAC_SECRET` (all required with `:?`) and `AUTH_ROLES_CLAIM`. The `.env.example` secret placeholder is deliberately too short so the API refuses to start until it is replaced.
- **Decision:** Edited. The tool caps the ttl at 1440 minutes and accepts only LEARNER, REGISTRAR and ADMIN, which the design does not state; both are recorded in section 8. A side effect is recorded too: Compose evaluates the whole file, so `AUTH_*` are required for every Compose command, including the test profile.
- **Files:** http/WaitlistApiApplication.java, security/DevTokenCli.java, security/DevTokenCliTest.java, docker-compose.yml, .env.example, README.md, docs/implementation/README.md, docs/ai-use-log.md.
- **Verification:** Not recorded per task at the time; written in the S1-09 bookkeeping from the lead's notes and the merged code. Covered by the 411-test run in Entry 23 (`DevTokenCliTest`: 39 tests).

## Entry 19: CI changes for authentication
- **Prompt (summary):** After S1-05 the image no longer starts without `AUTH_*`, so make the CI image smoke test and the release `verify-published` job pass auth configuration, and keep the pipelines free of stored secrets.
- **AI response summary:** `ci.yml` and `release.yml` now generate a throwaway HMAC key in the job, mask it, and pass it with an issuer and audience to the container; `verify-published` mints admin and learner dev tokens with `DevTokenCli` from the published image and masks them. CI concurrency runs only the newest non-Dependabot PR (cicd.md 3) and released version tags are immutable (cicd.md 4).
- **Decision:** Accepted. Nothing is stored or printed. Merging workflow changes needs a token with the `workflow` scope; recorded in section 8.
- **Files:** .github/workflows/ci.yml, .github/workflows/release.yml, docs/cicd.md, docs/implementation/README.md, docs/ai-use-log.md.
- **Verification:** Not re-run in the S1-09 session (the workflows run on GitHub). Entry written from the lead's notes and the merged workflow files.

## Entry 20: T-03 property tests, review and follow-up
- **Prompt (summary):** Implement T-03 (jqwik properties with a `ReferenceOffering` oracle on both stores, 1,000 tries in memory and 100 on PostgreSQL), then fix the review findings.
- **AI response summary:** An abstract `CourseOfferingServiceProperties` with two subclasses. The follow-up PR added a fifth property aimed at skip-and-retain, with statistics gates so a generator that stops reaching promotion or skipping fails; made `TestDatabaseEnv` fail naming a missing variable; and imported `junit-bom` so every JUnit artifact shares one version.
- **Decision:** Edited after review. Dependencies recorded in section 8 (jqwik 1.10.2; JUnit 5.10.2 to 5.14.4 to match jqwik's Platform 1.14.4). test-strategy 6.2 now says five properties and that most scenarios have 1 to 2 prerequisites.
- **Files:** pom.xml, service/{CourseOfferingServiceProperties,InMemoryCourseOfferingServiceProperties,ReferenceOffering}.java, persistence/{PostgresCourseOfferingServiceProperties,TestDatabaseEnv}.java, docs/test-strategy.md, docs/implementation/README.md, docs/ai-use-log.md.
- **Verification:** Not recorded per task at the time. In the S1-09 run both property classes ran 5 properties each, 0 failures, 0 skipped (in-memory 1.2 s, PostgreSQL 29.5 s).

## Entry 21: Dependency changes (rule 9)
- **Prompt (summary):** Record every dependency added or bumped since the S1 stack began, with the reason.
- **AI response summary:** Added jqwik 1.10.2 (test scope). JUnit 5.10.2 to 5.14.4 to match jqwik's Platform. Dependabot bumps merged: HikariCP 5.1.0 to 7.1.0, jackson-bom 2.21.1 to 2.23.0, slf4j-simple 2.0.13 to 2.0.20. Open Dependabot PRs deliberately not merged: swagger-request-validator 3.0.0 (only a relocation pom), eclipse-temurin 24 and Maven 3.10 / Java 27 images (the project is Java 21), maven-compiler-plugin 3.16.0 (the CodeQL analyze job failed).
- **Decision:** Accepted the merged bumps; rejected the open ones for the reasons above. The HikariCP bump also ended the silent Hikari logging recorded in section 3 (pool start lines now appear in the test output).
- **Files:** pom.xml, docs/implementation/README.md, docs/ai-use-log.md.
- **Verification:** The full suite passes on the merged result (Entry 23).

## Entry 22: S1-08 security review
- **Prompt (summary):** Run the `reviewer` agent and the code-review skill over the S1 branch; fix findings or record them.
- **AI response summary:** No Critical findings. One Major: the CI image job failed without `AUTH_*` (fixed, Entry 19). The Minors are being fixed on branch `task/S1-08fix`.
- **Decision:** Accepted the review. The lead will update this entry and the section 7 and 8 lines when `task/S1-08fix` merges. Section 3 items: the S1-04 accepted risk (400 detail echo) is closed in the S1-09 sync because `registerLearner` is ADMIN-only and its messages are fixed text; the unsanitized domain log ids are being fixed in the same branch; the Hikari logging item is mostly resolved by the dependency bump; rollback masking and owner action O6 stay open.
- **Files:** docs/implementation/README.md, docs/ai-use-log.md.
- **Verification:** Review only; no run of its own. The fixes run in their own branch.

## Entry 23: S1-09 documentation sync
- **Prompt (summary):** Implement S1-09: update architecture.md, design-spec.md, production-architecture.md and the security-design.md status line so no document says the API has no authentication; quote test counts only from a real run; do not describe unbuilt work (T-06 ArchUnit, T-07 end-to-end, T-08 gates, H2) as done; if code and a design document disagree, stop and report.
- **AI response summary:** Read the code before writing every claim. architecture.md: scope, F11 and F12, components, diagram, flows (token verification before the domain call), HTTP status table and media types, endpoints with roles, cross-cutting rows (security, errors, observability, configuration, testing), delivered work with a count table, roadmap, delta, status and change record. design-spec.md interface row and verification status; production-architecture.md AuthN row (done), error-handling row (done), testing row; security-design.md status line; test-strategy.md (five properties, current state, status, CI row). One contradiction found and recorded, not resolved: security-design 8 says startup logs the auth mode at INFO, the code prints it to standard output. test-strategy 4.5 says tests use a random per-run HMAC key while `HttpTestAuth` has a fixed test-only secret; this is being fixed in `task/S1-08fix`.
- **Decision:** Accepted. Edited beyond the task's file list only for test-strategy.md, at the lead's request. submission.md criterion 6 (still 46 tests) is left for T-10. Counts are from the run below, measured on master at the S1-09 docs sync, and will move when `task/S1-08fix` merges.
- **Files:** docs/architecture.md, docs/design-spec.md, docs/production-architecture.md, docs/security-design.md, docs/test-strategy.md, docs/implementation/README.md, docs/ai-use-log.md.
- **Verification (executed):** `docker compose --profile test run --rm tests` -> `Tests run: 411, Failures: 0, Errors: 0, Skipped: 0`, `BUILD SUCCESS` (per class: JwtTokenVerifierTest 133, DevTokenCliTest 39, WaitlistHttpApiTest 35, SecuredWaitlistServiceTest 27, ModelRecordsTest 22, InMemoryCourseOfferingServiceTest 21, PostgresCourseOfferingServiceTest 20, JsonTest 18, AppConfigTest 16, LogSanitizerTest 13, HttpStatusMapperTest 12, RoleTest 11, AccessPolicyTest 10, PostgresPersistenceTest 10, ContractCoverageTest 8, PathDecodeTest 5, the two properties classes 5 each, WaitlistDemoCliTest 1). JaCoCo: line 91.6% (926/1,011), branch 91.5% (462/505), report only. `docker compose --profile test stop testdb` done. `docker compose build api` succeeded. No smoke call (docs only; port 8080 is shared in the wave). Every number in the docs was checked against this output, and every behavioural claim against the code.

## Entry 24: T-06 ArchUnit rules, submission refresh (SUB-01) and sensitive-data sweep (SUB-03)
- **Prompt (summary):** "What is the present state, can we submit?" then "do option 2: leave T-07, T-08 and H2-01, complete and send". Claude reported the state against docs/submission.md, the owner chose the minimal submission, and Claude pushed T-06, refreshed the docs from a real run and swept the repository.
- **AI response summary:** Verified T-06 (already based on master, 11 ArchUnit rules, one production change so rule 10 passes) and pushed it as PR #31. Rebuilt the figures in README, architecture, test-strategy, production-architecture and submission.md from the real run. Added submission.md section 7 stating plainly that T-07, T-08 and H2-01 are not built. Recorded the owed departures in the handbook. Ran the sweep below. A background-task notification claiming a suite run had completed was not relied on, because Claude had not started it; the suite was re-run directly.
- **Decision:** Accepted. The minimal submission was chosen by the owner; the unbuilt cut-line items are declared, not hidden.
- **Files:** docs/ai-use-log.md, docs/architecture.md, docs/implementation/README.md, docs/production-architecture.md, docs/submission.md, docs/test-strategy.md, README.md (T-06 itself: pom.xml, ArchitectureTest.java, WaitlistApiApplication.java).
- **Verification (executed):** `docker compose --profile test run --rm tests` on the T-06 branch -> `Tests run: 464, Failures: 0, Errors: 0, Skipped: 0`, `BUILD SUCCESS` (per class: JwtTokenVerifierTest 150, DevTokenCliTest 45, WaitlistHttpApiTest 36, SecuredWaitlistServiceTest 27, ModelRecordsTest 22, InMemoryCourseOfferingServiceTest 22, PostgresCourseOfferingServiceTest 20, JsonTest 18, AppConfigTest 16, LogSanitizerTest 13, HttpStatusMapperTest 12, ArchitectureTest 11, RoleTest 11, AccessPolicyTest 10, PostgresPersistenceTest 10, ContractCoverageTest 8, PathDecodeTest 7, ReadinessHttpTest 7, PostgresReadinessTest 6, the two properties classes 5 each, ReadinessPostgresHttpTest 2, WaitlistDemoCliTest 1). JaCoCo: line 90.8% (976/1,075), branch 92.2% (495/537), report only. `testdb` stopped afterwards.
- **Sensitive-data sweep (SUB-03):** `git grep` over tracked files for names, email addresses, local user paths, key material, token-shaped strings and password or secret assignments: nothing found except the skill name `tarun-code-review` (a tool name, not personal data). `.env` is untracked; `.env.example` holds only the placeholders `change-me`. The same patterns over all commits' added lines found only the `POSTGRES_PASSWORD=change-me` placeholder. Residual item for the owner: commit author metadata contains a name and a personal email address on part of the history; `git archive` for the submission zip carries no history.
- **SUB-02:** closed by owner decision (2026-12-13). Prompts in this log stay as summaries; verbatim prompts were not added.

## Entry 25: H2-05 structured JSON logs and request ids, with review
- **Prompt (summary):** After the owner noted that observability was missing, Claude dispatched H2-05 to the `implementer` agent: one JSON object per log line, an `X-Request-Id` accepted only when safe and echoed on every response, one access line per request, no tokens or ids in logs, no new dependency. The `reviewer` agent then reviewed the change, and the findings were fixed in a second commit.
- **AI response summary:** New `logging` package (lock-based JSON `java.util.logging` handler, formatter with full escaping, request context, request-id rules); route matching refactored into `Route.of`; `X-Request-Id` declared in `openapi.yaml`. Review: no Critical findings. One Major (the first handler used a `synchronized` method, which can pin virtual-thread carriers on JDK 21 if standard output blocks) and several Minors (the `logging` package was not covered by the architecture rules, the response header was optional so the contract tests never checked it, health probes logged at INFO, startup failures could print a plain stack trace, HikariCP logged in plain text). All were fixed in commit two; the dependency change (`slf4j-simple` to `slf4j-jdk14`) is recorded in handbook section 8.
- **Decision:** Accepted after review. The first draft was edited, not kept: the handler design changed because of the review finding. A request id chosen by the caller is documented as a correlation aid only, never an identity.
- **Files:** `logging/*` (new), `http/WaitlistHttpServer.java`, `http/WaitlistApiApplication.java`, `openapi.yaml`, `pom.xml`, tests (`RequestIdAccessLogHttpTest`, `JsonLogFormatterTest`, `JsonLoggingTest`, `RequestContextTest`, `RequestIdsTest`, `ArchitectureTest`, `OpenApiContract` and the HTTP tests), docs.
- **Verification (executed):** I ran `docker compose --profile test run --rm tests` on the branch after both commits: `Tests run: 504, Failures: 0, Errors: 0, Skipped: 0`, `BUILD SUCCESS`; `testdb` stopped. The implementer also ran the built image by hand: startup and a failed database connection both produced single JSON lines with no stack trace. The architecture suite now has 12 rules.
- **SUB-02:** closed by owner decision (2026-12-13); the prompts in this log stay as summaries.

## Entry 26: H2-01 paginated waitlist and counts-only summary, with review
- **Prompt (summary):** Dispatch H2-01 to the `implementer` agent (Careful): keyset-paged `GET /v1/offering/waitlist` and `GET /v1/offering/summary`, staff-only, both stores, contract, shared tests, concurrency and attacker analysis. A short `reviewer` pass followed.
- **AI response summary:** Two additive read methods on the service interface, `WaitlistPage` and `OfferingSummary`, a keyset query under the offering row lock, stable join numbers in memory, a strict query parser, both routes in `openapi.yaml`. Review: no Critical or Major findings; one Minor fixed (request-header parameter missing on the two new paths), one optional (in-memory page cost grows with cursor depth). After rebasing onto master the new tests did not compile, because H2-05's review had made the response headers mandatory in every contract check; fixed at the two call sites.
- **Decision:** Accepted. The in-memory design differs from the backlog wording (join number, not position) to keep paging stable; recorded in handbook section 8. Removing the deprecated lists is left to the owner.
- **Files:** `api/CourseOfferingService`, `model/WaitlistPage`, `WaitlistPageStatus`, `OfferingSummary`, both services, `SecuredWaitlistService`, `http/*`, `openapi.yaml`, shared and HTTP tests, docs.
- **Verification (executed):** `docker compose --profile test run --rm tests` after the rebase and fixes: `Tests run: 588, Failures: 0, Errors: 0, Skipped: 0`, `BUILD SUCCESS`; `testdb` stopped.

## Entry 27: H2-03 OTLP telemetry (logs, metrics, traces) through the OpenTelemetry agent
- **Prompt (summary):** The owner asked for logs and metrics to go out over OTLP, then chose the OpenTelemetry Java agent plus the OpenTelemetry API, replacing the Prometheus scrape port in the H2-03 row. The first H2-03 agent (Prometheus) was stopped and its partial work discarded; a second `implementer` agent built the OTLP version.
- **AI response summary:** Pinned, checksum-verified agent in the image, attached only when `OTEL_EXPORTER_OTLP_ENDPOINT` is set; an `observability.Telemetry` wrapper over the OpenTelemetry API (counters, histogram, manual spans); `trace_id` and `span_id` in the JSON logs; a Compose `observability` profile with a collector that prints what it receives. Real-run evidence from the collector: service resource, `waitlist.*` metrics, HikariCP and JVM metrics, 19 server spans with JDBC children, logs with trace ids, and no learner id, token or raw path in any attribute.
- **Decision:** Accepted with one change forced by evidence: the agent's JDK HTTP server instrumentation was found to record the raw path, query and user agent, so it is disabled and the application creates its own server span. Manual spans replace `@WithSpan`, which records exception messages. Risks are recorded in handbook section 8. After rebasing onto master one test needed the mandatory response-headers argument; fixed.
- **Files:** `Dockerfile`, `docker/entrypoint.sh`, `docker-compose.yml`, `observability/otel-collector.yaml`, `.env.example`, `pom.xml`, `observability/Telemetry`, `WaitlistHttpServer`, `SecuredWaitlistService`, `JsonLogFormatter`, tests, docs.
- **Verification (executed):** `docker compose --profile test run --rm tests` after the rebase: `Tests run: 623, Failures: 0, Errors: 0, Skipped: 0`, `BUILD SUCCESS` (`ArchitectureTest` 14); `testdb` stopped. The implementer's collector run is the evidence for the telemetry itself.

## Entry 28: T-07 end-to-end suite and the final submission sync
- **Prompt (summary):** Dispatch T-07 to the `implementer` agent (Careful): the `e2e` Compose profile, `scripts/e2e.sh` with three phases and a restart, seven `*E2EIT` classes with contract validation on every exchange. Later the owner asked to close the work today: rebase, final docs sync, version bump and package.
- **AI response summary:** The e2e stack (one PostgreSQL on tmpfs, two API containers, nothing published to the host), the script with its safety gates (per-phase zero-test and skipped checks, a restart check, teardown that never touches the app stack), a CI `e2e` job. The agent hit a rate limit and was resumed. After master moved (H2-05, H2-01, H2-03) the branch needed two conflict resolutions, and one resolution attempt of mine committed conflict markers by mistake; this was caught before any push, fixed and amended.
- **Decision:** Accepted. Docs were synced once, from one real run, instead of per pull request (counts, rule counts, test table, not-built lists).
- **Files:** `docker-compose.yml`, `scripts/e2e.sh`, `.gitattributes`, `pom.xml` (e2e profile), `.github/workflows/ci.yml`, `.claude/skills/verify/SKILL.md`, `.env.example`, `src/test/.../e2e/*`, `OpenApiContract`, `HttpTestAuth`, docs.
- **Verification (executed):** `docker compose --profile test run --rm tests`: `Tests run: 623, Failures: 0, Errors: 0, Skipped: 0`, `BUILD SUCCESS` (per class counts in README Testing); JaCoCo line 91.9% (1,408/1,532), branch 92.6% (749/809), report only. `bash scripts/e2e.sh`: phase 1 `Tests run: 11`, phase 2 `Tests run: 1`, phase 3 `Tests run: 1`, all `Failures: 0, Errors: 0, Skipped: 0`, `e2e: PASSED (all three phases)`; no e2e container, volume or network left behind.

## Entry 29: Release 0.3.0 and SUB-04 packaging
- **Prompt (summary):** The owner asked to do the final version bump and complete the remaining steps, after approving the merges of the open pull requests.
- **AI response summary:** Merged H2-03 and T-07 after their checks passed, bumped `VERSION` and `pom.xml` to 0.3.0 with release notes, merged the release pull request and watched the pipeline: gate (test, image, e2e), publish, Trivy scan, verify-published and the GitHub Release all succeeded. Then updated the submission docs, tagged `submission-v1` and built the zip with `git archive`.
- **Decision:** Accepted. The version bump was authorised by the owner; tags for released versions stay immutable.
- **Files:** `VERSION`, `pom.xml`, `docs/releases/0.3.0.md`, `docs/submission.md`, `docs/implementation/README.md`, `docs/ai-use-log.md`.
- **Verification (executed):** release run: version, gate (test, image, e2e), publish, scan, verify-published and release all `success`. The zip result is recorded in the pull request that merged this entry and in the final report.

## Entry 30: T-08 coverage gate and mutation profile
- **Prompt (summary):** Dispatch T-08 to the `implementer` agent: the JaCoCo gate and the PIT `mutation` profile of test-strategy 6.8.
- **AI response summary:** JaCoCo `check` at `verify` (bundle line 0.85, branch 0.75; `service`, `security` and `model` branch 0.90) and a `mutation` profile (pitest-maven 1.31.1, pitest-junit5-plugin 1.2.3, threshold 75). PIT: 345 mutants, 326 killed, 4 timed out, 11 survived, 4 not covered (about 95.7%). Survivors include the removal of the `requirePrincipal` call in `SecuredWaitlistService`; follow-up T-08b is in progress.
- **Decision:** Accepted (merged, PR #43). The surviving mutants are not all listed here with reasons, which test-strategy 6.8 asks for.
- **Files:** `pom.xml`; this log and handbook sections 7 and 8.
- **Verification (reported by the implementer, not re-run for this entry):** local run `Tests run: 623, Failures: 0, Errors: 0, Skipped: 0`, "All coverage checks have been met"; bundle line 91.9%, branch 92.6%; line/branch `service` 97.5/94.6, `security` 95.9/96.4, `model` 100/98.6. The PIT figures come from `mutations.xml`; the threshold check itself was not observed because the client timed out.

## Entry 31: Keep the original error when a PostgreSQL rollback fails
- **Prompt (summary):** Fix the rollback-masking gap of handbook section 3 (found in the T-04 review) in `PostgresCourseOfferingService`.
- **AI response summary:** `inTransaction` and `ensureOffering` attach a failing rollback to the original error with `addSuppressed`; a missing offering row throws `OfferingStoreException`. New `PostgresRollbackFailureTest` (3 tests, faked JDBC). `Database.migrate` is left to H2-04 (PR #46).
- **Decision:** Accepted (merged, PR #44).
- **Files:** `persistence/PostgresCourseOfferingService.java`, `persistence/PostgresRollbackFailureTest.java`; handbook section 3.
- **Verification (executed):** CI on PR #44: `test`, `e2e`, `image` and CodeQL passed.

## Entry 32: One CI concurrency group per pull request
- **Prompt (summary):** Checks on open pull requests were showing as cancelled; find the cause and fix it.
- **AI response summary:** CI and CodeQL put every non-Dependabot pull request into one shared `latest-pr` group, so a push to any of them cancelled the checks of the others. The group is now per pull request (per ref for branch pushes).
- **Decision:** Accepted; per-pull-request groups were the owner decision of 2026-12-25 (merged, PR #47).
- **Files:** `.github/workflows/ci.yml`, `.github/workflows/codeql.yml`, `docs/cicd.md`, `docs/implementation/README.md`.
- **Verification (executed):** checks on PR #47: `test`, `e2e`, `image`, `analyze` and CodeQL passed.

## Entry 33: H2-04 Flyway migrations, with review fixes
- **Prompt (summary):** Dispatch H2-04 (Careful) to the `implementer` agent: replace `schema.sql` with Flyway (V1 baseline, V2 audit columns), baseline existing databases. A second run merged `master`, fixed the CodeQL concatenated-SQL alerts and addressed the `reviewer` findings.
- **AI response summary:** Flyway 12.11.0 behind the existing advisory lock; `baselineVersion` 0. Review: no Critical findings. Fixed: Flyway logged the JDBC URL at INFO (`org.flywaydb` now WARNING in `JsonLogging`); `migrate` takes only a `HikariDataSource` and wraps every failure; `lock_timeout` in V2; stronger pre-Flyway, mixed-version and unreachable-store tests; docs. Not done: a deadline for the advisory lock wait (optional).
- **Decision:** Edited. The first draft was not kept as written: it logged the URL and had a non-pool fallback that contradicted its own comment. While fixing, the new unreachable-store check showed Flyway's connection error quotes the URL, so the lock connection is opened first with `DriverManager`. A first rerun failed with a V2 checksum mismatch because the worktree's test database still held the earlier V2; the container was recreated.
- **Files:** `pom.xml`, `persistence/Database.java`, `logging/JsonLogging.java`, `db/migration/*`, `PostgresPersistenceTest`, `README.md`, `docs/*`.
- **Verification (executed):** `docker compose --profile test run --rm tests`: `Tests run: 630, Failures: 0, Errors: 0, Skipped: 0`, `All coverage checks have been met`, `BUILD SUCCESS`. `docker compose build api` succeeded. `bash scripts/e2e.sh`: phases `Tests run: 11`, `1`, `1`, all without failures or skips, `e2e: PASSED (all three phases)`. No smoke call (port 8080 shared).

## Entry 34: S1-10 learner self-status
- **Prompt (summary):** The owner approved O2. An agent was asked to build S1-10 exactly as security-design 13 specifies (Careful task), then to fix the reviewer's Minor findings.
- **AI response summary:** `GET /v1/offering/enrollments/{learnerId}` under the enroll and drop ownership rule, an additive `statusOf` read in both stores, `openapi.yaml`, shared, security, HTTP and contract tests. Review: no Critical or Major findings; it agreed with the four choices the design leaves open. The Minor findings (documentation gaps and missing tests, and a concurrency test whose reads might not overlap the drop) were fixed.
- **Decision:** Edited. The first full run failed 4 HTTP tests whose route and role tables did not include `GET`; the tests were updated, not the behaviour. The four choices are recorded in handbook section 8. The read takes the offering row lock as the design says; a lighter read is listed as future work.
- **Files:** `api/CourseOfferingService`, `model/RegistrationStatus`, `RegistrationState`, both services, `SecuredWaitlistService`, `http/*`, `openapi.yaml`, tests, docs.
- **Verification (executed):** `docker compose --profile test run --rm tests` after the review fixes: `Tests run: 640, Failures: 0, Errors: 0, Skipped: 0`, `All coverage checks have been met.`, `BUILD SUCCESS`; `testdb` stopped.

## Entry 35: H2-07 Idempotency-Key on enroll and drop
- **Prompt (summary):** Dispatch H2-07 (Careful; O5 approved 2026-12-25) to the `implementer` agent: optional `Idempotency-Key` on PUT and DELETE enrollment, scoped SHA-256, replay for 24 h, 422 on a different request, stored in the same transaction. A second run merged `master` (H2-04, S1-10) into the branch.
- **AI response summary:** new `IdempotentOfferingService` implemented by both stores, migration V3, authorization before any lookup, `openapi.yaml`, docs and tests. The status route of S1-10 ignores the header. Open: no per-subject quota on PostgreSQL, so keyed requests grow the table for 24 h.
- **Decision:** Edited after review (no Critical). Fixed: an invalid key was answered 400 before the permission check (now 403 first); the in-memory store grew without bound (now capped, `IDEMPOTENCY_MAX_ENTRIES`); security-design 7 and 8, the encoder contract and contract coverage. Owner decision 2026-12-25: no in-app cap on the PostgreSQL table; a per-subject gateway rate limit is required before production.
- **Files:** `api/IdempotentOfferingService`, `model/Idempotency*`, `model/StoredResponse`, both offering services, `SecuredWaitlistService`, `WaitlistHttpServer`, `db/migration/V3__idempotency_keys.sql`, `openapi.yaml`, tests, `README.md`, `docs/*`.
- **Verification (executed):** `docker compose --profile test run --rm tests`: `Tests run: 681, Failures: 0, Errors: 0, Skipped: 0`, `All coverage checks have been met`, `BUILD SUCCESS`. `docker compose build api` succeeded. `bash scripts/e2e.sh`: `e2e: PASSED (all three phases)`. No smoke call.

## Entry 36: H2-08 database least privilege
- **Prompt (summary):** An agent was asked to build H2-08 (Careful): a migrator role for DDL and a DML-only app role, both created by Compose, including tables added by later migrations, then to merge `master` and verify again.
- **AI response summary:** `docker/postgres/roles.sql` (default privileges, hand-over of existing objects) with `init-roles.sh`; `DB_MIGRATOR_USER`/`DB_MIGRATOR_PASSWORD` used only by `Database.migrate`; `scripts/e2e.sh` generates the role passwords; `PostgresLeastPrivilegeTest` runs the real SQL file.
- **Decision:** Edited, merged (PR #57). The first full run had one error, a bug in the new test (it deleted `offerings` before `registrations`, which the foreign key rejects); the test was fixed, not the grants. Then the `reviewer` run on PR #57 (no Critical) and CodeQL led to fixes: the concatenated SQL in the new test, a password that a failing `ALTER ROLE` would have reported, risky memberships of the app role not cleared on a rerun, equal role passwords now refused, the fallback-mode warning and stale docs. With `master` (H2-07) merged again, the suite gave `Tests run: 694, Failures: 0, Errors: 0, Skipped: 0`, `All coverage checks have been met`, `BUILD SUCCESS`; `docker compose build api` succeeded and `bash scripts/e2e.sh` passed all three phases. The verification below is from before the review.
- **Files:** `docker-compose.yml`, `docker/postgres/*`, `.env.example`, `scripts/e2e.sh`, `http/AppConfig.java`, `http/WaitlistApiApplication.java`, `persistence/Database.java`, tests, `README.md`, `docs/production-architecture.md`, handbook section 8.
- **Verification (executed, after merging `master`):** `docker compose --profile test run --rm tests`: `Tests run: 656, Failures: 0, Errors: 0, Skipped: 0`, `BUILD SUCCESS`; `testdb` stopped. `docker compose build api` succeeded. `bash scripts/e2e.sh`: phases `Tests run: 11`, `1`, `1`, all without failures or skips, `e2e: PASSED (all three phases)`. Before the merge, the upgrade of an existing volume was rehearsed in a throwaway Compose project: the script ran twice, the data stayed, the migrator owned the objects and the app role's `CREATE TABLE` was refused. No smoke call (port 8080 shared).
## Entry 37: T-08b tests for surviving mutants
- **Prompt (summary):** Follow up T-08: add tests for the PIT survivors in token verification and the summary lock.
- **AI response summary:** Tests now pin the JWT clock skew (60 s), the maximum token length (16384), the JSON Pointer `/groups/0` for roles, and that `getSummary` releases the lock. Removing `requirePrincipal` and removing `setMaxClockSkew` are equivalent mutants: `AccessPolicy` dereferences the principal first, and the Nimbus default skew is also 60 s.
- **Decision:** Accepted (merged, PR #49).
- **Files:** `JwtTokenVerifierTest`, `InMemoryCourseOfferingServiceTest`.
- **Verification (reported by the implementer, not re-run for this entry):** `Tests run: 629`, `BUILD SUCCESS`; PIT 345 mutants, 332 killed (96%), test strength 97%. Checks on PR #49 passed.

## Entry 38: T-09 performance figures
- **Prompt (summary):** Finish T-09: record figures at 10, 50 and 100 concurrent clients (the load script came with PR #45).
- **AI response summary:** One run of `bash perf/run.sh`: 2000 requests per operation, one API instance, pool of 10, PostgreSQL on tmpfs. From `perf/README.md`:

  | Clients | Operation | p50 ms | p95 ms | p99 ms | Requests/s |
  |---|---|---|---|---|---|
  | 10 | enroll | 150.2 | 333.6 | 540.6 | 58 |
  | 10 | drop | 172.6 | 506.2 | 703.7 | 45 |
  | 50 | enroll | 772.2 | 1686.5 | 2080.8 | 56 |
  | 50 | drop | 408.3 | 871.5 | 1154.6 | 112 |
  | 100 | enroll | 824.2 | 1476.3 | 1567.3 | 122 |
  | 100 | drop | 855.8 | 1619.2 | 1908.3 | 107 |

  Mean Hikari pool wait was 0.213, 316.9 and 487.9 ms at 10, 50 and 100 clients.
- **Decision:** Accepted (merged, PR #50), as indicative only: other Docker test suites were running on the same laptop, their load changed during the run, and the levels are not comparable with each other.
- **Files:** `perf/README.md`, `docs/production-architecture.md`, `docs/test-strategy.md`.
- **Verification:** the figures are those of the single run in `perf/README.md`, not re-run for this entry. Checks on PR #50 passed.

## Entry 39: Readiness test flake
- **Prompt (summary):** A CI run failed in `ReadinessPostgresHttpTest.aHangingStoreAnswers503WithinTheBound`; find the cause and fix it.
- **AI response summary:** The timer also covered contract validation, whose first use loads the OpenAPI file; on a cold runner this took 3511 ms against a 3.5 s bound. The test now times only the HTTP exchange. In the same period a CodeQL run failed because Maven Central answered 429 while resolving a plugin, and attempt 1 of Release run 51778599332 failed at `gate / image` on a Maven Central 502 (jackson-dataformat-yaml); both are transient (the re-run passed that step), and resolver retry hardening is in progress (branch `task/CI-mutation`).
- **Decision:** Accepted (merged, PR #53). The bound was not raised.
- **Files:** `ReadinessPostgresHttpTest.java`.
- **Verification (executed by CI):** checks on PR #53 passed.

## Entry 40: Release image scan findings
- **Prompt (summary):** The release Trivy scan failed with HIGH findings; fix the image.
- **AI response summary:** Removed the unused `/usr/bin/pebble` (Go stdlib v1.27.3, 5 HIGH CVEs) from the runtime image. The `passwd` and `login.defs` findings were hidden behind the GitHub Actions layer cache, which kept an old `apt-get upgrade` layer; `release.yml` now sets `no-cache-filters: runtime`.
- **Decision:** Accepted (merged, PR #54).
- **Files:** `Dockerfile`, `.github/workflows/release.yml`, `docs/cicd.md`.
- **Verification (reported by the implementer, not re-run for this entry):** local Trivy scan from 7 HIGH findings to 0; the end-to-end suite passed. Checks on PR #54 passed; they do not include the release scan. Release run 51778599332 attempt 2 on master (`e9aa1f3`): gate, publish and verify-published passed; the scan no longer reports the OS findings (pebble, passwd) but fails on new HIGH findings in Jackson 3.1.4 (`tools.jackson`, brought in by Flyway in H2-04), fixed on branch `task/fix-jackson3-cve`.

## Entry 41: Documentation sync after the 2026-12-25 merges
- **Prompt (summary):** Bring the log, the handbook and stale documents up to date with `master` after PR #54, and record the owner decisions of 2026-12-25 (O2, O5, O6, O8, release 0.4.0). Docs only.
- **AI response summary:** Added entries 37 to 40, updated progress, open gaps, owner actions and stale status text, and requoted test counts from one full run.
- **Decision:** Edited. The brief attributed the CodeQL and Release failures to Maven Central 429/502; the logs show one CodeQL run failing on a 429, one Release attempt failing on a 502, and the other failed Release runs failing at the Trivy scan, so the text says that.
- **Files:** `README.md`, `docs/*`.
- **Verification (executed):** `docker compose --profile test run --rm tests` on `master` after PR #54: `Tests run: 647, Failures: 0, Errors: 0, Skipped: 0`, `All coverage checks have been met.`, `BUILD SUCCESS`; `testdb` stopped. No image build or end-to-end run (documentation only).
## Entry 42: O6 learner ids reject control characters
- **Prompt (summary):** Implement owner decision O6 (2026-12-25) and align the padding rule of learner ids with the token `sub` rule (Careful: domain and security). A second instruction merged `master` (H2-07) into the branch.
- **AI response summary:** shared `model/LearnerIds` predicate used by both stores, the `Learner` record and the token verifier; shared, PostgreSQL and HTTP tests; docs and `openapi.yaml`; SQL in `docs/architecture.md` for ids stored earlier.
- **Decision:** Edited, merged (PR #58). The first full run failed one test that pinned the old rejection message; the test was updated. The merge kept both features and moved the H2-07 keyed operations to `LearnerIds.isValid`.
- **Files:** `model/LearnerIds`, `model/Learner`, both offering services, `security/JwtTokenVerifier`, `openapi.yaml`, tests, `README.md`, `docs/*`.
- **Verification (executed):** on the merged tree with the review fixes (`5ddea2e`): `docker compose --profile test run --rm tests` gave `Tests run: 690, Failures: 0, Errors: 0, Skipped: 0`, `All coverage checks have been met.`, `BUILD SUCCESS`; `docker compose build api` exit 0; `bash scripts/e2e.sh` gave phase 1 `Tests run: 11`, phases 2 and 3 `Tests run: 1` each, no failures, `e2e: PASSED (all three phases)`. An earlier draft of this line stated the suite result before that run had finished; it was replaced with this output.
- **Review follow-up:** learner lookup guarded for ids that break the rule, keyed requests with invalid ids pinned in the in-memory store test, documented rename SQL locks every affected offering.

## Entry 43: CI mutation job and retries, T-08c, Jackson 3 CVE pin
- **Prompt (summary):**
  - #59: run PIT in the opt-in CI `mutation` job (still a placeholder), and stop transient Maven Central errors failing builds.
  - #61 (T-08c): add tests for the PIT survivors left after T-08b.
  - #60: fix the HIGH Jackson CVEs that failed the release Trivy scan.
- **AI response summary:**
  - #59: the `mutation` job runs the PIT profile and uploads its report; `.mvn/maven.config` retries 429 and 502 to 504; the image build keeps dependencies in a cached layer with a cache mount seeding it.
  - #61: tests for promotion logging, readiness, the JWKS factory and the `DevTokenCli` usage line and one-minute lifetime. Four survivors accepted with reasons in the PR; 28 mutants in H2-07 code are listed as a follow-up.
  - #60: `tools.jackson:jackson-bom` 3.1.10 imported in `dependencyManagement`.
- **Decision:**
  - #59: Accepted (merged, PR #59).
  - #61: Accepted (merged, PR #61).
  - #60: Accepted (merged, PR #60).
- **Files:**
  - #59: `.github/workflows/ci.yml`, `.mvn/maven.config`, `Dockerfile`, `docs/cicd.md`.
  - #61: `DevTokenCliTest`, `JwtTokenVerifierJwksFactoryTest`, `InMemoryPromotionLogTest`.
  - #60: `pom.xml`, `docs/implementation/README.md`.
- **Verification (quoted from the PR bodies, not re-run for this entry):**
  - #59: actionlint exit 0; a fake repository answering 429 then 502 was retried; PIT 353 of 365 killed; `Tests run: 647`, `BUILD SUCCESS`; image built; e2e passed. Not run on GitHub at PR time.
  - #61: `Tests run: 690, Failures: 0, Errors: 0, Skipped: 0`, `BUILD SUCCESS`; PIT 394 of 426 killed (gate 75%).
  - #60: `Tests run: 683`, 0 failures, `BUILD SUCCESS`; Trivy 0.70.0, 0 fixable CRITICAL or HIGH findings; e2e passed.
- **Verification (executed for this documentation sync):** `docker compose --profile test run --rm tests` on `master` after PR #57 (`5ee1791`): `Tests run: 708, Failures: 0, Errors: 0, Skipped: 0`, `All coverage checks have been met.`, `BUILD SUCCESS`; `testdb` stopped and removed. No image build or end-to-end run (documentation only).

## Entry 44: T-08d tests for the H2-07 mutation survivors
- **Prompt (summary):** Write tests that kill the 28 PIT survivors from H2-07. Do not change the production code.
- **AI response summary:** The agent added direct tests for these items:
  - the keyed operations of `SecuredWaitlistService`;
  - the digest of `IdempotencyContext`;
  - in the in-memory store: a limit of 1, the purge of expired entries, the lock release and the promotion log of a keyed drop.
- **Decision:** Accepted (merged, PR #66). The first test run did not compile, because a new test used an incorrect accessor name. The agent corrected the name and did the test run again.
- **Files:** `security/SecuredWaitlistServiceIdempotencyTest`, `model/IdempotencyContextTest`, `service/InMemoryIdempotentOfferingServiceTest`, `service/InMemoryPromotionLogTest`.
- **Verification (executed):**
  - `docker compose --profile test run --rm tests`: `Tests run: 721, Failures: 0, Errors: 0, Skipped: 0`, `All coverage checks have been met.`, `BUILD SUCCESS`.
  - PIT `mutation` profile: `Generated 429 mutations Killed 425 (99%)`.
  - `docker compose build api`: exit 0.
  - Four mutants survive, and they are not in H2-07 code. Removing `requirePrincipal` in `waitlistPage` and `summary` has no effect, because a null principal still causes an exception. Removing `setMaxClockSkew` has no effect, because 60 s is also the library default. A test cannot call `System.exit` in `DevTokenCli`, because it stops the test JVM.
  - The agent did not run the end-to-end suite. The auto-mode permission check of the session stopped it. The `e2e` check of CI on PR #66 did this test.

## Entry 45: CodeQL code-scanning alerts
- **Prompt (summary):** Resolve the 18 open CodeQL alerts on `master` (owner request). Correct the real alerts. Give a reason to dismiss each of the other alerts. Do not change the domain or the authorization behaviour.
- **AI response summary:** The agent corrected 9 alerts:
  - unused `KeyReused` bindings;
  - an unused local variable in a test;
  - one shared `SecureRandom` for each test class;
  - a bulk `write` method in the slow test stream.

  The agent gave a dismissal reason for the other 9 alerts:
  - six records already make immutable defensive copies;
  - a regex limits the value before `parseInt`;
  - the standard output stream must stay open;
  - Java 21 must have a name for one switch binding.
- **Decision:** Edited. The lead examined each dismissal reason against the code. The owner approved the dismissals. The lead dismissed 7 alerts as "false positive" and 2 alerts as "won't fix" on GitHub, with these reasons. PR #64 (merged) contains the code corrections.
- **Files:** `http/WaitlistHttpServer`, `security/SecuredWaitlistService`, tests in `http`, `logging`, `persistence`, `security` and `service`.
- **Verification (executed):**
  - `docker compose --profile test run --rm tests`: `Tests run: 708, Failures: 0, Errors: 0, Skipped: 0`, `All coverage checks have been met.`, `BUILD SUCCESS`.
  - `docker compose build api`: exit 0.
  - `bash scripts/e2e.sh`: phase 1 `Tests run: 11`, phases 2 and 3 `Tests run: 1`, no failures, `e2e: PASSED (all three phases)`.

## Entry 46: H2-08 follow-up, three least-privilege gaps
- **Prompt (summary):** Correct three findings from a read-only review of H2-08 (Careful: security and database).
  - Duration logging can write the role passwords to the server log.
  - After a failed migration, the API does not remove the write access of the app role to the history table.
  - The `verify-published` job does not use the migrator mode.
- **AI response summary:**
  - `init-roles.sh` also stops duration logging and transaction sampling.
  - `Database.migrate` also removes the history write access after a failure. It keeps the initial error.
  - `verify-published` creates the two roles with masked passwords and starts the image in migrator mode.
  - The agent added two tests. The lead updated the `verify-published` row in `docs/cicd.md`.
- **Decision:** Accepted (merged by the owner, PR #65, because it changes a workflow). A read-only `reviewer` run over `v0.3.0..master` found the three gaps. That review found no Critical findings.
- **Files:** `docker/postgres/init-roles.sh`, `persistence/Database`, `.github/workflows/release.yml`, `PostgresLeastPrivilegeTest`, `docs/cicd.md`.
- **Verification (executed):** on the tree of `9773a3b`:
  - `docker compose --profile test run --rm tests`: `Tests run: 710, Failures: 0, Errors: 0, Skipped: 0`, `All coverage checks have been met.`, `BUILD SUCCESS`.
  - `docker compose build api`: exit 0.
  - `bash scripts/e2e.sh`: phase 1 `Tests run: 11`, phases 2 and 3 `Tests run: 1`, no failures, `e2e: PASSED (all three phases)`.
  - actionlint: exit 0.
  - The failed-migration test fails on the previous `Database.java`.

## Entry 47: Release 0.4.0
- **Prompt (summary):** The owner approved version 0.4.0 after the merges of H2-07 and H2-08. The owner asked for parallel agents ("swarm") for the remaining work, and for the final documents in ASD-STE100. The owner merges the release pull request last.
- **AI response summary:**
  - The agent changed `VERSION` and `pom.xml` to 0.4.0 and wrote `docs/releases/0.4.0.md`.
  - The notes have an upgrade procedure from 0.3.0: the new role passwords, the manual role procedure, the Flyway baseline and the rejected learner ids.
  - The review asked for the upgrade procedure. The agent did a test of the start-up failure. The result was `HikariPool$PoolInitializationException`, not `OfferingStoreException` as the review said.
  - The owner merged PR #63 at its first commit (`223d11f`), with the earlier notes, together with PRs #62 and #64 to #66.
  - After these merges, the lead added entries 44 to 47 and two section 8 lines in PR #67. The lead also wrote the release notes again in ASD-STE100.
- **Decision:** Accepted (PR #63 merged). The 0.4.0 GitHub Release uses the notes of `223d11f`. PR #67 gives the final notes in the repository, with the follow-up PRs and the final figures.
- **Files:** `VERSION`, `pom.xml`, `docs/releases/0.4.0.md`, `README.md`, `docs/ai-use-log.md`, `docs/implementation/README.md`.
- **Verification (executed):** on the release branch after the merge of `master` (`4054668`): `docker compose --profile test run --rm tests` gave `Tests run: 723, Failures: 0, Errors: 0, Skipped: 0`, `All coverage checks have been met.`, `BUILD SUCCESS`. JaCoCo line coverage was 93.4% (1673 of 1791) and branch coverage was 92.8% (845 of 911). The lead did not run the end-to-end suite. The `e2e` check of CI and the gate of the release pipeline run it.
