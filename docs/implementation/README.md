# Implementation Handbook

How the remaining work is built: one task at a time, by an implementer agent working from a brief, checked by `verify` and (for Careful tasks) a reviewer. The designs are fixed in the docs listed below; implementers build them and do not redesign.

## 1. Read first
| Document | What it fixes |
|---|---|
| [../security-design.md](../security-design.md) | Authentication, RBAC + ownership, error contract, logging, test plan (milestone S1) |
| [../architecture.md](../architecture.md) | Current system: components, flows, contracts, cross-cutting concerns |
| [../design-spec.md](../design-spec.md) | Domain policy, invariants, concurrency (must not change) |
| [../production-architecture.md](../production-architecture.md) | Production checklist and gaps (source of milestone H2) |
| [../test-strategy.md](../test-strategy.md) | Test levels, conventions, commands, gates (milestone T) |
| [../submission.md](../submission.md) | Assessment compliance matrix, scope departures, submission cut line (milestone SUB) |
| [../cicd.md](../cicd.md) | CI, versioned release, image publishing and scanning, CodeQL, Dependabot (milestone CI) |
| `src/main/resources/openapi/openapi.yaml` | HTTP contract |

Levels: **Routine** = an implementer (Sonnet) can do it from the brief. **Careful** = concurrency, security or transactions; implementer plus the `reviewer` agent, and the brief asks for the concurrency explanation. **Owner** = needs a decision from the repo owner first.

## 2. Owner actions
| # | Action | Blocks | Until then |
|---|---|---|---|
| O1 | Choose the production identity provider: JWKS URL, issuer, audience, and the roles claim location | Production deployment only. Any provider fits by configuration: `AUTH_ROLES_CLAIM` takes a claim name or a JSON Pointer (security-design 4.3) | Local and test use HS256 dev tokens (security-design 4.6). Also decide whether RFC 9068 access tokens (`typ: at+jwt`) must be accepted: today only an absent `typ` or `JWT` passes (S1-02) |
| O2 | Approve the learner self-status endpoint (security-design 13). Recommended: without it a learner can check their position only by repeating a mutating enroll | S1-10 | Learners learn their status from enroll/drop responses |
| O3 | Decide on the Spring Boot conversion (production-architecture section 8) | Nothing in S1/H2; both milestones are framework-free | Stay on the JDK HTTP server |
| O4 | **Decided 2026-12-12:** remote `origin` = github.com/rtrtarun/waitlist-service (public). `master` is the default branch; milestone work goes to a feature branch with a draft PR (S1 and T: PR #1). The assessment PDF stays out of the repository; commits use the owner's GitHub noreply identity and carry no attribution trailers | PR step of the `task` workflow | - |
| O6 | Decide whether learner ids must reject ISO control characters (for example a newline inside the id). This changes domain behaviour: such ids would get 400 `INVALID_REQUEST` instead of today's domain result | A small domain task with shared tests, if approved | Ids with inner control characters are accepted; logs are sanitized. Related (S1-02): a token `sub` padded with any Unicode space (for example NBSP) is rejected, but the domain id rule accepts NBSP-padded ids, so such a learner could be registered but never authenticate as themselves; decide whether to align the two rules |
| O5 | Decide whether `Idempotency-Key` is needed (are there retrying clients?) | H2-07 | An immediate retry is safe (409, no duplicates), but a stale retry after a state change is not: enroll, then drop, then a delayed network retry of the first enroll re-enrolls the learner |
| O7 | Deployment target for the published image (a container host, Kubernetes, a PaaS), and its secrets (cicd.md 7) | Any deployment beyond the release pipeline | Releases stop at GHCR, the GitHub Release and the `verify-published` job |
| O8 | Repository settings: branch protection on `master` with the required checks `test` and `image` (and `e2e` after T-07); GHCR package visibility (public or private); Dependabot and code scanning alerts on (cicd.md 7) | CI as a merge requirement; anonymous image pulls | Checks run but are not required; the package keeps GitHub's default visibility |

## 3. Open gaps and constraints
- The domain core (`CourseOfferingService`, both implementations, the abstract suite of 20 tests) is verified and must not change behaviour. Security wraps it; it does not modify it (security-design SD6, SD7).
- `GET /v1/offering` returns unbounded lists until H2-01.
- No local JDK: everything builds and tests in Docker (see `verify`).
- **Unsanitized ids in domain debug logs (found in the S1-03 review):** `InMemoryCourseOfferingService` logs the dropped and promoted ids at DEBUG without sanitizing them, so an admin-registered id containing a newline can split a log line when DEBUG is on. `service` must not depend on `security` (test-strategy 6.6 rule 3), so the fix means moving `LogSanitizer` to a neutral package or dropping the ids from that line. Decide in S1-08.
- **Fixed in S1-04 (found by T-05):** `WaitlistHttpServer.handle` used `try (ex)`, which closed the exchange before the `catch` ran, so an unexpected exception sent no response. It now sends a 500 problem+json, closes the exchange in `finally`, and logs the exception class name only (rule 5). `ContractCoverageTest` produces the documented 500s with throwing stubs.
- **HikariCP logging is silent (found in the T-04 review):** HikariCP 5.1.0 brings `slf4j-api` 1.7.36, which wins over 2.0.13 in dependency mediation; slf4j 1.7 cannot find the slf4j-simple 2.x provider, so it falls back to the NOP logger in the app jar too. Pool start, startup connection failures and leak or timeout warnings are not logged. App and pgjdbc logging (JUL) are unaffected. Fix in S1-08 or H2: pin `slf4j-api` 2.0.13 (rule 9) and set the Hikari log level so rule 5 holds (no stack traces).
- **Rollback can mask the original error (found in the T-04 review):** `PostgresCourseOfferingService.inTransaction`, `ensureOffering` and `Database.migrate` call `rollback()` in the `catch`; if the connection is broken, the rollback exception replaces the real cause. `lockOffering`'s missing-row case escapes as `IllegalStateException` rather than `OfferingStoreException`. Fix later: wrap `rollback()` and attach its failure with `addSuppressed`.
- **Test database credentials have defaults (found in the T-04 review):** `PostgresCourseOfferingServiceTest` and `PostgresPersistenceTest` fall back to built-in values when `TEST_DATABASE_*` are unset, against rule 10 and test-strategy 4.6. Fix in a small follow-up: fail naming the missing variable.
- Learner ids may contain inner control characters (for example a newline in `a\nb`): the domain rule only rejects leading and trailing whitespace. Logs are protected by sanitization (rule 5); tightening the id rule is owner action O6.
- The JDK HTTP server answers malformed request URIs (for example `%zz`) with its own HTML 400 before application code runs. Accepted exception, documented in security-design 5.5; do not try to work around it.

## 4. Task backlog
### Milestone S1: Authentication and authorization (security-design.md)
| ID | Task | Files | Done when | Level, size | After |
|---|---|---|---|---|---|
| S1-01 | **Security model.** Add `Role`, `Permission`, `Principal`, `AccessPolicy` exactly as security-design 5.2, 5.3, 6. Pin `nimbus-jose-jwt` 9.40 in `pom.xml` (used from S1-02) | `pom.xml`; `security/Role.java`, `Permission.java`, `Principal.java`, `AccessPolicy.java`; `test/.../security/AccessPolicyTest.java` | AccessPolicy tests from security-design 10 pass; `verify` green | Routine, S | none |
| S1-02 | **Token verification.** `TokenVerifier`, `AuthenticationException`, `JwtTokenVerifier` (HMAC, JWKS, `fromConfig`, test-only in-memory key source factory) per security-design 4 | `security/TokenVerifier.java`, `AuthenticationException.java`, `JwtTokenVerifier.java`; `test/.../security/JwtTokenVerifierTest.java` | Every verifier case in security-design 10 has a passing test, including RS256, `alg: none`, JSON Pointer roles, and the JWKS refresh rate limit configured | Careful, M | S1-01 |
| S1-03 | **Application-layer enforcement.** `AccessDeniedException`, `SecuredWaitlistService` per security-design 5.5 and 6; protocol-neutral decision logs and the shared log sanitizer per 8 | `security/AccessDeniedException.java`, `SecuredWaitlistService.java`, `security/LogSanitizer.java`; `test/.../security/SecuredWaitlistServiceTest.java`, `LogSanitizerTest.java` | Allowed/denied per role for all four methods; a denial leaves domain state unchanged (snapshot before = after); sanitizer tests from security-design 10 pass | Careful, S | S1-01 |
| S1-04 | **Problem Details.** Replace `Json.error` with an RFC 9457 writer; every non-domain error uses `application/problem+json` per security-design 7 (behaviour otherwise unchanged) | `http/Json.java`, `http/WaitlistHttpServer.java`, `openapi.yaml` (`Problem` schema replaces `Error`), `WaitlistHttpApiTest.java` | Existing HTTP tests pass; new assertions on content type and body fields for 404, 405, 400 (learner put), 500 | Routine, S | none |
| S1-05 | **HTTP authentication and wiring.** Bearer parsing, 401 with `WWW-Authenticate`, public allow-list, check order 1-5 from security-design 5.5, all protected routes go through `SecuredWaitlistService`; 403 mapping. Constructor takes `TokenVerifier` and `SecuredWaitlistService` | `http/WaitlistHttpServer.java`, `http/WaitlistApiApplication.java`, `WaitlistHttpApiTest.java` (update to send tokens; add the HTTP cases from security-design 10) | All HTTP cases in security-design 10 pass, including the ordering cases and every row of the path-segment edge-case table in 5.5; no policy logic in `WaitlistHttpServer` | Careful, M | S1-02, S1-03, S1-04 |
| S1-06 | **Contract.** OpenAPI changes from security-design 9; extend the contract test (roles present; 401 and 403 on every protected route) | `openapi.yaml`, `WaitlistHttpApiTest.java` | Contract test passes; the endpoint matrix in the spec descriptions matches security-design 5.4 | Routine, S | S1-05 |
| S1-07 | **Config, dev tokens, packaging.** `JwtTokenVerifier.fromConfig(System.getenv())` at startup with fail-fast messages; `DevTokenCli`; Compose `api` gets `AUTH_ISSUER`, `AUTH_AUDIENCE`, `AUTH_HMAC_SECRET` (required from `.env`); `.env.example` updated; README quick start shows minting tokens and authenticated curl calls | `http/WaitlistApiApplication.java`, `security/DevTokenCli.java`, `docker-compose.yml`, `.env.example`, `README.md` | `docker compose up -d --build` starts; the README curl sequence works (health without token 200, enroll with learner token 201, snapshot with learner token 403, with registrar 200); startup fails with a clear message when auth vars are missing | Routine, S | S1-05 |
| S1-08 | **Security review.** Run the `reviewer` agent and `tarun-code-review` (Java equivalents) over the S1 branch; fix findings or record them in section 8 | as findings require | Reviewer reports no Critical findings; remaining items recorded | Careful, S | S1-07 |
| S1-10 | **Learner self-status.** Endpoint, additive domain read method in both stores, shared tests, OpenAPI, per security-design 13 | services (both), `CourseOfferingServiceTest`, `SecuredWaitlistService`, HTTP, `openapi.yaml` | Shared tests pass on both stores; learner reads own status only (403 otherwise); `NOT_PRESENT` is 200 | Owner (O2), then Careful, M | O2, S1-07 |
| S1-09 | **Docs sync.** Update architecture.md (scope, components, endpoints with roles, cross-cutting security, status, change record), design-spec.md (interface row), production-architecture.md (AuthN row = done), security-design.md status line, ai-use-log.md entry with the verify output | docs only | Every claim matches the code; test counts quoted from a real `verify` run | Routine, S | S1-08 |

### Milestone T: Test suite (test-strategy.md)
Order: T-01, T-02 and T-05 run right after S1-01, so the contract check guards S1-04 to S1-07. The rest run after S1-09. Same local branch as S1.

| ID | Task | Files | Done when | Level, size | After |
|---|---|---|---|---|---|
| T-01 | **Test foundations.** JaCoCo report (no gate yet); Failsafe plugin bound only in a new `e2e` profile that skips Surefire; `tests` Compose service runs `mvn -B verify`; `junit-platform.properties`; update the `verify` skill step 3 command and add the coverage report path | `pom.xml`, `docker-compose.yml`, `src/test/resources/junit-platform.properties`, `.claude/skills/verify/SKILL.md` | `verify` green; `target/site/jacoco/index.html` produced; line and branch figures quoted in the AI log | Routine, S | S1-01 |
| T-02 | **Unit gaps.** test-strategy 6.1: model records, `HttpStatusMapper` over every enum value, `Json` escaping, path decoding (make `decode` package-private), `AppConfig.fromEnv` extracted from `WaitlistApiApplication` with no behaviour change, demo CLI smoke | `model/*Test`, `http/*Test`, `http/AppConfig.java`, `http/WaitlistApiApplication.java`, `http/WaitlistHttpServer.java` (visibility only), `cli/WaitlistDemoCliTest` | Every case in 6.1 exists and passes; existing 55 tests unchanged | Routine, M | T-01 |
| T-05 | **Contract validation.** test-strategy 6.5: `OpenApiContract` helper on every HTTP exchange, spec validity, examples, negative self-test, `ContractCoverageTest` over every documented (method, path, status) | `pom.xml`, `http/OpenApiContract.java` (test), `http/ContractCoverageTest.java`, `WaitlistHttpApiTest.java`, `openapi.yaml` only where a real mismatch is found (report it first) | Every HTTP test exchange is validated; the negative self-test fails a bad response; every documented response is produced by a scenario | Routine, M | T-02 |
| T-03 | **Property tests.** test-strategy 6.2: jqwik, `ReferenceOffering` oracle, abstract properties run on both stores (1,000 / 100 tries) | `pom.xml`, `service/ReferenceOffering.java` (test), `service/CourseOfferingServiceProperties.java` and two subclasses, `junit-platform.properties` | Properties pass on both stores; a deliberately broken FIFO rule (local experiment, not committed) is caught and shrunk, noted in the AI log | Careful, M | S1-09 |
| T-04 | **PostgreSQL integration.** test-strategy 6.3: restart, drift, migration, two-instance bursts, store unavailable, database backstop | `persistence/PostgresPersistenceTest.java` (new), test helpers | All seven tests pass against `testdb`; none skipped | Careful, M | S1-09 |
| T-06 | **Architecture rules.** test-strategy 6.6, all eleven rules with ArchUnit | `pom.xml`, `architecture/ArchitectureTest.java` | All rules pass on current code, or each failure is reported before any change | Routine, S | S1-09 |
| T-07 | **End-to-end.** test-strategy 6.7: `e2e` Compose profile (`e2edb`, `e2eapi`, `e2eapi2`, `e2e`), `scripts/e2e.sh` with three phases, the seven `*E2EIT` classes, contract validation on every exchange; add an E2E step to `verify` | `docker-compose.yml`, `scripts/e2e.sh`, `src/test/java/.../e2e/*`, `pom.xml` (profile), `.claude/skills/verify/SKILL.md`, `.env.example` (auth vars note) | `bash scripts/e2e.sh` passes all phases twice in a row; the app stack and its `pgdata` volume are untouched afterwards | Careful, L | T-05, S1-09 |
| T-08 | **Quality gates.** test-strategy 6.8: JaCoCo gate (bundle line 85 / branch 75; `service`, `security`, `model` branch 90); PIT `mutation` profile (score 75) | `pom.xml`, tests as needed to reach the gates | Gates pass; mutation report summary and surviving mutants recorded in the AI log | Routine, M | T-03, T-04, T-06, T-07 |
| T-10 | **Test docs sync.** README testing section (each command from test-strategy 5), architecture.md testing section, production-architecture.md testing row, submission.md criterion 6 evidence, test-strategy status and section 2 refreshed from a real run, CLAUDE.md commands | docs only | Every count and figure quoted from a real run | Routine, S | T-08 |
| T-09 | **Performance figures.** test-strategy 6.9; no gate | `perf/`, docs | Figures recorded | Routine, S | after submission |

### Milestone H2: Production hardening (production-architecture.md)
| ID | Task | Files | Done when | Level, size | After |
|---|---|---|---|---|---|
| H2-01 | **Paginated waitlist.** Add `GET /v1/offering/waitlist?after=<queueSeq>&limit=<1..100, default 50>` (keyset on `queue_seq`; in-memory uses position) returning ids + `nextAfter`; add `GET /v1/offering/summary` (counts only). Mark the lists in `GET /v1/offering` deprecated in the spec. Both staff-only (`OFFERING_READ`) | services, `SecuredWaitlistService`, HTTP, `openapi.yaml`, tests (both implementations) | Shared tests for paging order, limit bounds (0, 1, 100, 101), empty page; contract test green | Careful, M | S1-09 |
| H2-02 | **Readiness probe.** `GET /v1/health/ready`: 200 `{"status":"READY"}` when the store answers a trivial query within 2 s, else 503 problem+json with fixed detail text (never the database error). Public. Liveness unchanged | HTTP, persistence, compose healthcheck for `api`, `openapi.yaml`, tests | Ready is 503 when PostgreSQL is stopped and 200 after it returns | Routine, S | S1-09 |
| H2-03 | **Metrics.** `GET /v1/metrics` in Prometheus text format: enroll/drop counts by status, promotions, skipped learners, request latency histogram, Hikari pool gauges. Staff-only or bound to a separate port (decide in the brief: separate port `METRICS_PORT`, no auth) | new `observability` package, HTTP, compose, tests | Counters move as expected in an HTTP test; no learner ids in label values | Routine, M | H2-02 |
| H2-04 | **Flyway migrations.** Replace `schema.sql` + advisory lock with Flyway: `V1__baseline.sql` (current schema), `V2__audit_columns.sql` (`created_at`, `updated_at` with defaults on all tables). Baseline-on-migrate for existing databases | `pom.xml`, `resources/db/migration/`, `Database.java`, tests | Fresh and existing (pre-Flyway) databases both migrate; PostgreSQL suite green | Careful, M | S1-09 |
| H2-05 | **Structured logs and request ids.** JSON log lines (one object per line: time, level, logger, message, requestId, subject when known); accept/generate `X-Request-Id` and echo it in responses | HTTP, logging setup, tests | Each request logs one access line with requestId; header echoed; no token in any line | Routine, M | S1-09 |
| H2-06 | **Testcontainers.** Run the PostgreSQL suite via Testcontainers so `mvn test` needs only Docker; keep the Compose test profile working | `pom.xml`, `PostgresCourseOfferingServiceTest.java` | PostgreSQL tests run without `TEST_DATABASE_URL` when Docker is available; skipped with a clear message otherwise | Routine, S | S1-09 |
| H2-07 | **Idempotency keys.** Optional `Idempotency-Key` on enroll/drop, scoped to (`sub`, method, path, key) with a SHA-256 hash of the request; same scope and hash within 24 h replays the stored status and body; same scope with a different hash gets 422. Stored in the same transaction as the operation. Closes the stale-retry case in O5 | persistence (new table), HTTP, `openapi.yaml`, tests | Replay returns the identical status/body; a different request with the same key gets 422 | Owner (O5), then Careful, M | O5, S1-09 |
| H2-08 | **Database least privilege.** Separate migrator role (DDL) from the app role (DML only on the three tables); Compose creates both | compose init script, `Database.java` config, README | App runs with the DML-only role; a DDL attempt by the app role fails | Careful, S | H2-04 |

### Milestone SUB: Assessment submission (submission.md)
Runs after the cut line in submission.md section 5 (S1-01 to S1-09, T-01 to T-08 and T-10, H2-01, H2-02, H2-06) is done.

| ID | Task | Files | Done when | Level, size | After |
|---|---|---|---|---|---|
| SUB-01 | **Final verification and evidence refresh.** Run `verify`; update every test count and "verified" claim in README, design-spec, architecture, submission.md from the real output; refresh the README limitations | docs, `README.md` | Every number in the docs matches the latest verify output; submission.md statuses updated | Routine, S | cut line done |
| SUB-02 | **AI log prompts.** For each AI log entry add a "Prompt (verbatim, sanitized)" line with the owner's actual prompt text from the session, keeping the summary; remove personal names, local paths and secrets | `docs/ai-use-log.md` | Every entry has the verbatim prompt; no personal data | Owner (needs the session prompts), then Routine, S | SUB-01 |
| SUB-03 | **Sensitive-data sweep.** Search the tree and git history for secrets, `.env` values, personal names, emails and local user paths (`grep -rniE` over tracked files; `git log -p` for secrets); `.env` must be untracked | report; fixes as found | Sweep report attached to the AI log; nothing sensitive tracked | Careful, S | SUB-02 |
| SUB-04 | **Tag and package.** README first section states the scope departures and reviewer reading order (submission.md section 4); tag `submission-v1`; create the archive with `git archive --format=zip -o course-waitlist-submission.zip submission-v1` (tracked files only, so no `.env` or `target/`) | `README.md`, tag, zip outside the repo | Zip unpacks, `docker compose --profile test run --rm tests` passes from the unpacked copy | Routine, S | SUB-03 |

## 5. How to hand a task to an implementer
Give each implementer one task ID (or two from the same milestone touching the same files).

**Parallel waves (owner decision, 2026-12-12).** Tasks whose dependencies are done and whose file lists do not overlap run at the same time. Each runs in its own git worktree on branch `task/<ID>`. In a wave:
- implementers do not edit `docs/ai-use-log.md` or sections 7 and 8 of this file; they put that content in their report;
- they create their own `.env` from `.env.example` with a random password;
- they skip the smoke call (port 8080 is shared).

**Stacked pull requests (owner decision, 2026-12-12).** Every stage (one task) is its own PR. Its base is the branch of the stage below it, and the bottom of the stack targets `master`. The owner merges from the bottom up; after a merge, the next PR is retargeted to `master`. When an implementer finishes, the lead:
1. rebases its `task/<ID>` branch onto the current top of the stack;
2. runs the full `verify` on it;
3. adds one bookkeeping commit (log, progress, departures);
4. pushes it and opens the PR with `--base <branch below>`.

The smoke call runs on the top of the stack whenever HTTP, configuration or packaging changed.

Brief template:
```text
Implement task <ID> from docs/implementation/README.md in the course waitlist repository.

Read first:
- the task row, and the rows it lists under After
- the design sections the task names (security-design.md / test-strategy.md / production-architecture.md)
- docs/implementation/README.md sections 3 and 6

Stay inside the files the task names. Write the tests the task lists.
Finish by running the verify skill steps and paste the summary lines.
Report: what you built, test output, departures, and anything in the design
that was unclear or contradictory. Do not resolve a contradiction by guessing.
```
For a Careful task, add: "Explain how the code behaves when two requests (or two API instances) run this at the same time, and what an attacker could try against it."

## 6. Rules (apply to every task)
1. Domain policy (eligibility, capacity, FIFO, skip-and-retain) lives only in the two `CourseOfferingService` implementations. Do not change their behaviour; their shared tests must pass unchanged.
2. Authorization lives only in `AccessPolicy`, enforced through `SecuredWaitlistService`. HTTP handlers parse, call one method, and encode. Default deny; public routes only via the explicit allow-list.
3. Identity comes from the verified token `sub` only, never from a body, query or header.
4. One lock (in-memory) or one transaction holding the offering row lock (PostgreSQL) per operation. No I/O inside the in-memory lock. Never take a second pooled connection inside a transaction.
5. Domain failures are statuses in result records. Non-domain errors are RFC 9457 problem+json with fixed detail text. No stack traces, internal reasons, tokens or secrets in responses or logs. Every caller-controlled value written to a log goes through the shared sanitizer (security-design 8).
6. Records are immutable with defensive copies. Validate ids before any lock, query or collection access; `null` never reaches a collection or SQL parameter.
7. On sequenced sets never call `addFirst`/`addLast` for an element that may exist; promote with `Iterator.remove()`.
8. New domain behaviour gets a test in the abstract `CourseOfferingServiceTest`; HTTP behaviour in `WaitlistHttpApiTest`; security in `security` tests. Change `openapi.yaml` in the same commit as the route or status change.
9. Dependencies pinned to exact versions. A new dependency needs a one-line justification in section 8.
10. Configuration only via environment variables, validated at startup with messages that name variables but never print values. No secret has a default in code.
11. Run `verify` before reporting. Never report done with a failing or skipped PostgreSQL suite.
12. Conventional Commits on the feature branch, with no `Co-Authored-By` or other attribution trailer. Implementers never push; the lead pushes the branch after `verify` passes. Nobody merges without the owner. Append an entry to `docs/ai-use-log.md` (ai-use-log skill) for every task.

## 7. Progress
| Milestone | Status | Notes |
|---|---|---|
| Core (domain, HTTP, PostgreSQL, Docker) | Done | 46 tests green in Docker (see ai-use-log Entry 2) |
| S1 Authentication and authorization | In progress | S1-01 done (55 tests green, verified by the lead); S1-03 done (stacked PR; reviewer: no Critical or Major; 178 tests green on the rebased branch, lead run); S1-04 done (stacked PR; 181 tests green and smoke call on the built image, lead run; the 500 bug is fixed); S1-02 done (stacked PR; reviewer: one Major and eight Minors, all fixed; 325 tests green on the rebased branch, lead run); S1-05 to S1-09 next; S1-10 waits for O2 |
| T Test suite | In progress | T-01 done (55 tests green; JaCoCo line 84.0%, branch 78.2%); T-02 done (129 tests green; JaCoCo line 87.9%, branch 87.3%); T-05 done in wave A (137 tests green on the merged branch, lead run); T-04 done (stacked PR; reviewer: one Major and four Minors, fixed; removing `FOR UPDATE` makes both two-instance bursts fail; 335 tests green on the rebased branch, lead run); T-03 in review; T-03, T-06, T-07, T-08, T-10 after S1-09; T-09 after submission |
| H2 Production hardening | Designed (task level) | H2-01, H2-02, H2-06 are in the submission cut line; the rest after submission |
| SUB Assessment submission | Designed | After the cut line; SUB-02 needs the owner's session prompts |

## 8. Departures
Record here any place where the implementation intentionally differs from a design document, with the reason and the task ID. Empty so far.

- S1-01, dependency (rule 9): `com.nimbusds:nimbus-jose-jwt` 9.40, pinned; chosen by security-design section 4 for JWT signature verification and JWKS handling. Unused until S1-02.
- S1-01, detail: `Role.parse` trims and matches case-insensitively, returning `Optional.empty()` for unknown, blank or null; this is exactly security-design 4.4, not a departure. `Principal` rejects a null or blank subject and null roles, never trims the subject. `AccessPolicy.canActOnEnrollment` returns false for a null target id.
- T-01, dependency (rule 9): `org.jacoco:jacoco-maven-plugin` 0.8.16 (newest release on Maven Central), build plugin only, for the coverage report required by test-strategy 6.8; no gate until T-08. `maven-failsafe-plugin` 3.2.5 (same as Surefire), declared only in the `e2e` profile, to run `*E2EIT` in T-07.
- T-01, detail: the `e2e` profile skips Surefire with `<skipTests>true</skipTests>` in the plugin configuration (not the `skipTests` property, which Failsafe also honours). `src/test/resources/junit-platform.properties` is comment-only because JUnit needs no settings today.
- T-02, intended fix (rule 10): `Integer.parseInt` failures used to surface as `NumberFormatException: For input string: "<value>"`, printing the value. `AppConfig` now throws `IllegalArgumentException("Invalid configuration: <VAR> has an invalid value.")`, naming only the variable.
- T-02, detail: `AppConfig` adds range checks that previously failed later or with a value-bearing message: `PORT` 0..65535 (was `InetSocketAddress` "port out of range:N"), `CAPACITY` >= 1 and padded `OFFERING_ID` (were `OfferingConfig` messages naming the field, not the variable), `DB_POOL_SIZE` >= 1 (was a HikariCP error), unresolvable `BIND_ADDRESS` (was `UnknownHostException` carrying the host). Same failures, now at startup parse time with variable names. `AppConfig.toString` omits the password and URL.
- T-02, unclear design: test-strategy 6.1 lists "empty `OFFERING_ID`" as failing, but current behaviour (kept, "no behaviour change") treats a blank variable as unset and uses the default `CS201`, for every variable. The test asserts the default for blank and the failure for a whitespace-padded value. Owner to decide if a blank `OFFERING_ID` should fail.
- T-05, dependency (rule 9): `com.atlassian.oai:swagger-request-validator-core` 2.46.1, test scope, validates every HTTP exchange against `openapi.yaml` (test-strategy 6.5). 3.0.0 is only a relocation pom, so 2.46.1 is the newest real release under these coordinates.
- T-05, dependency (rule 9): `com.fasterxml.jackson:jackson-bom` 2.21.1 imported in `dependencyManagement`, so the validator's transitive Jackson modules resolve to one version (mixed versions failed with `NoClassDefFoundError`). Production code has no Jackson.
- T-05, detail: two exclusions beyond the HTML 400 in test-strategy 6.5. (1) 404 for an unknown path and 405 for an unsupported method cannot be documented in OpenAPI (no operation exists to attach them to); `assertUndocumented` requires the validator to report exactly `path.missing` or `operation.notAllowed`. (2) Blank or empty `learnerId` requests are rejected by the validator as a missing path parameter, so for those only the response is validated, against the named operation.
- S1-03, detail: `SecuredWaitlistService` writes exactly one decision line per call: `access decision subject="<s>" operation=<SNAPSHOT|ENROLL|DROP|PUT_LEARNER> target="<t>" outcome=<...>`. Values are quoted and sanitized; `target=-` means no target (snapshot), unquoted `target=null` means a null id. Outcomes: `DENIED permission=<P>`, the domain status, `OK` (snapshot), `REGISTERED` (learner put), `INVALID_REQUEST` (registry `IllegalArgumentException`, rethrown, INFO), `ERROR` (any other throwable, rethrown unchanged, WARNING, never its message). Denials and mutations are INFO, a successful snapshot DEBUG. H2-05 may replace the format with JSON.
- S1-03, detail: `LogSanitizer` escapes beyond security-design 8: Unicode line and paragraph separators, format characters (bidi, zero-width, BOM), unpaired surrogates, backslash and double quote, so the escaped form is unambiguous. Other characters become `\uXXXX`, one UTF-16 unit at a time. Output is truncated at 128 characters plus `...[truncated]`, never splitting an escape or a surrogate pair.
- S1-03, review fix: `AccessPolicy.missingEnrollmentPermission(Principal, String)` was added to the S1-01 class, so the ownership comparison used for the denial label stays in the policy (rule 2). It labels a denial and never decides one.
- S1-04, detail: problem `type` is `urn:waitlist:problem:<code in lower case, `_` as `-`>` (for example `method-not-allowed`); `title` is the standard HTTP reason phrase; media type `application/problem+json; charset=utf-8`. The `Problem.code` enum is deliberately not declared in `openapi.yaml`, so S1-05 can add `UNAUTHORIZED` and `FORBIDDEN` without a schema change; tests assert exact codes.
- S1-04, detail: `JsonTest` (outside the task's file list) had one assertion updated because `Json.error` was removed.
- S1-04, accepted risk: the learner-put 400 `detail` is the domain validation message "as today" (security-design 7), which can echo the caller's id. It is JSON-encoded and served as `application/problem+json`, so it is not an injection vector; the id is the caller's own input. Revisit in S1-08 if a fixed text is preferred.
- S1-02, dependency (rule 9): `com.nimbusds:nimbus-jose-jwt` upgraded from 9.40 (pinned in S1-01) to 10.11.1, the newest release. Trackers disagree on whether 9.40 is affected by CVE-2025-53864 (deep JSON nesting, fixed in 10.0.2). No API change was needed; builder defaults, rate-limiter semantics and the `typ` default were re-checked unchanged. No transitive runtime dependencies.
- S1-02, departure from security-design 4.2 (rate limit): Nimbus `rateLimited(30_000)` admits two upstream fetches per 30 s window, opened by the first fetch after the previous window ended. After the initial key load this gives exactly one unknown-kid refresh; in steady state up to two fetches per 30 s per instance, against "at most one per 30 s" in the design. Refused fetches give "unknown signing key" without a network call.
- S1-02, detail (`typ`): the Nimbus default is kept (absent or `JWT`); `at+jwt` and others are rejected with "type not accepted". Open in O1.
- S1-02, detail (`sub`): must be a JSON string; a numeric `sub` is rejected although Nimbus would coerce it. Padding means Java whitespace or any Unicode space separator, so NBSP is rejected (stricter than the domain id rule; see O6).
- S1-02, detail (configuration and headers): an `AUTH_ISSUER` or `AUTH_AUDIENCE` with surrounding whitespace fails startup with "<VAR> has an invalid value.". An HS256 token with a `kid` header is rejected in HMAC mode, so S1-07's dev token tool must not set `kid`. An unknown `crit` parameter gives "invalid signature"; embedded `jwk`, `jku` and `x5u` headers are ignored and keys come only from the configured source. Claims nested beyond the Nimbus limit give "malformed token".
- T-04, design document corrected (lead decision): test-strategy 6.3 said definition drift fails with a generic store exception; the code and architecture.md throw `IllegalStateException` at startup. The lead decided the test-strategy text was wrong and had it corrected in the T-04 commit, not the code.
- T-04, detail: the two-instance bursts warm each HikariCP pool to its full size before racing (HikariCP adds connections on one background thread, so an unwarmed race is mostly serial) and run 5 rounds each. Burst pools are 12 per instance, at most 26 connections at once against PostgreSQL's default `max_connections` of 100. A local experiment with `FOR UPDATE` removed failed both bursts in 3 of 3 runs; it was not committed.
- T-04, detail: failure-path assertions walk causes, suppressed exceptions and `SQLException.getNextException()` for credentials, and the primary-key backstop is asserted through `PSQLException.getServerErrorMessage().getConstraint()`, not the message text.
- S1-01 behaviour change, made in S1-02 (review M1): `Role.parse` now strips, accepts ASCII letters only and compares with `Locale.ROOT`. Before, `trim()` plus `toUpperCase` mapped look-alikes (dotless i, long s) and a leading NUL to roles. This tightens security-design 4.4, which only says trimmed and case-insensitive.
