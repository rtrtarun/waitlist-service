# Test Strategy: Course Waitlist Service

Status: **Implemented.** Designed here and built by milestone T in `docs/implementation/README.md` (tasks T-01 to T-10): T-01 to T-09 are built (T-08 gates and T-09 figures after the submission tag), and T-10 (docs sync) was done as part of the final submission sync for the changed figures. Security tests are specified in `security-design.md` section 10 and built by milestone S1; this document places them in the overall plan and does not repeat them.

## 1. Goals
- Prove every domain invariant and every PDF acceptance criterion at the cheapest level that can prove it, then prove the same journeys once more against the built Docker image.
- Keep the OpenAPI file, the code and the deployed service in agreement automatically: a response that does not match the contract fails a test.
- Make the suite trustworthy: no sleeps, no shared state between tests, no skipped PostgreSQL tests, and measured coverage and mutation scores.
- Tests are an assessment deliverable ("focused automated tests"), so this milestone carries none of the scope risk of the extra layers (submission.md section 4).

## 2. Current state (734 tests, `Failures: 0, Errors: 0, Skipped: 0`; real run, `master` after the external review fixes (2026-12-28))
| Level | What exists | Gap |
|---|---|---|
| Unit | `model` records (27), `HttpStatusMapper` (12), `Json` (20), path decoding (7), `AppConfig` (23), demo CLI (1); security: `AccessPolicyTest` (10), `RoleTest` (11), `LogSanitizerTest` (13), `JwtTokenVerifierTest` (152), `DevTokenCliTest` (45), `SecuredWaitlistServiceTest` (34), `JwtTokenVerifierJwksFactoryTest` (4) | None known against 6.1 |
| Domain behaviour | Abstract `CourseOfferingServiceTest`, 45 tests (20 original, 14 paging and summary, 4 self-status, 2 learner id rule, 5 edge cases: no prerequisites, two prerequisites, a seat left open behind a skipped learner, re-qualification while waitlisted, one learner enrolling from 10 threads), run on both stores, with 3 in-memory and 2 PostgreSQL-specific tests (48 + 47); abstract `IdempotentOfferingServiceTest` (15 in-memory, 13 PostgreSQL); `SecuredWaitlistServiceIdempotencyTest` (7); `IdempotencyContextTest` (2); `InMemoryPromotionLogTest` (4) | Example-based; the property level below adds generated sequences |
| Property | 5 jqwik properties on each store (in-memory 1,000 tries, PostgreSQL 100) against `ReferenceOffering` (T-03) | Sequential only; concurrency is covered by the shared suite, T-04 T-07 |
| PostgreSQL integration | `PostgresPersistenceTest` (14), `PostgresRollbackFailureTest` (3, faked JDBC), `PostgresLeastPrivilegeTest` (8): restart, definition drift, migration, two-instance bursts, store unavailable, key backstop (T-04), app role DML only (H2-08) | Uses the Compose `testdb`, or Testcontainers when `TEST_DATABASE_URL` is unset (H2-06) |
| HTTP integration | `WaitlistHttpApiTest` (52), `RequestIdAccessLogHttpTest` (13), `TelemetryHttpTest` (9), `PagingParametersTest` (33), `IdempotencyHttpTest` (9), real in-process server with real signed tokens, every exchange validated against `openapi.yaml` | End-to-end against the built image is T-07 |
| Contract | `ContractCoverageTest` (9): spec validity, examples, negative self-test, every documented (method, path, status) produced by a scenario (T-05) | None known |
| Architecture | `ArchitectureTest` (14 tests: the eleven T-06 rules, plus the `logging` and `observability` rules added by H2-05 and H2-03) | None known |
| End-to-end | `scripts/e2e.sh` (T-07): the built image, two API containers on one database, three phases with a restart; 13 tests; plus the CI smoke on the built image | None known |
| Quality measures | JaCoCo gate at `verify` (line 93.4%, branch 92.8%); on-demand PIT `mutation` profile (T-08) | CI runs PIT only in the opt-in `mutation` job |

## 3. Test levels
| Level | Proves | Runs against | Naming and place | Runner | Task |
|---|---|---|---|---|---|
| Unit | One class's rules in isolation | Plain objects | `*Test`, next to the class's package | Surefire (`mvn test`) | T-02, S1 |
| Domain behaviour | Policy and invariants, identical on both stores | In-memory and PostgreSQL | Abstract `CourseOfferingServiceTest` + subclasses | Surefire | exists |
| Property (model-based) | No sequence of operations breaks an invariant or diverges from the reference model | Both stores | `*Properties` in `service` | Surefire (jqwik engine) | T-03 |
| PostgreSQL integration | Durability, migration, drift refusal, cross-instance locking, clean failure | Real PostgreSQL (`testdb`, or Testcontainers when no database URL is set, H2-06) | `persistence/*Test` | Surefire | T-04 |
| HTTP integration | Routing, status mapping, headers, auth order, error bodies | Real `WaitlistHttpServer` in-process | `http/*Test` | Surefire | exists, S1-05, S1-07 |
| Security | Token checks, RBAC matrix, ownership, log sanitizing | Unit and HTTP | `security/*Test`, `http/*Test` | Surefire | S1 (security-design 10) |
| Contract | Every real response matches `openapi.yaml`; every documented response can be produced | HTTP integration and E2E responses | `http/OpenApiContract` helper, `ContractCoverageTest` | Surefire, Failsafe | T-05 |
| Architecture | Package dependencies and rules 2, 4 and 5 hold | Compiled classes | `architecture/ArchitectureTest` | Surefire | T-06 |
| End-to-end | The built image, wired to PostgreSQL with dev auth, serves real journeys; state survives a restart; two instances share one database correctly | Docker Compose profile `e2e` | `e2e/*E2EIT` | Failsafe (`-Pe2e`) | T-07 |
| Coverage | Which lines and branches the suite runs | All Surefire tests | JaCoCo report and gate | `mvn verify` | T-01, T-08 |
| Mutation | The tests fail when the code is wrong | In-memory and unit tests | PIT profile `mutation` | On demand | T-08 |
| Performance | Latency and throughput figures for the record (no gate) | Compose stack | `perf/` | On demand | T-09 |

Concurrency is not a separate level. It is proven at three depths: the shared suite (one store, many threads, existing), two service instances on one database (T-04), and parallel HTTP calls split across two API containers (T-07).

## 4. Conventions (all levels)
1. **Determinism.** No `Thread.sleep` to wait for an outcome: use latches, barriers or polling with a deadline (E2E start-up only). Property tests print their seed; a failing seed is added as a fixed example.
2. **Isolation.** Each test creates the data it needs. PostgreSQL tests truncate in `@BeforeEach` (existing). E2E tests reset the offering through the public API (section 6.7) and run one class at a time.
3. **Names say the behaviour,** for example `ownerCannotDropAnotherLearner`, not `testDrop2`.
4. **One assertion helper per concern.** `assertInvariants` (exists) for snapshots, `OpenApiContract.assertConforms` for HTTP exchanges, `TestTokens` (from S1) for tokens. Tests do not re-implement them.
5. **No secrets in tests.** Unit and HTTP tests generate a random test-only HMAC key when the test starts (it protects nothing). E2E reads `AUTH_HMAC_SECRET` from the environment, which Compose takes from `.env`. Nothing prints it.
6. **Fail loudly on missing infrastructure.** A PostgreSQL or E2E test that cannot reach its database fails with a message naming the variable or service. In the definition of done, a skip counts as a failure.
7. **Test dependencies** are test-scoped, pinned to exact versions and justified in README section 8 (rule 9).

## 5. Commands
| Purpose | Command | Notes |
|---|---|---|
| Everything except E2E and mutation | `docker compose --profile test run --rm tests` | From T-01 the service runs `mvn -B verify` (adds the JaCoCo report and, from T-08, the gate) |
| End-to-end | `bash scripts/e2e.sh` | Builds the image, starts the `e2e` profile, runs the three phases in section 6.7, removes only the e2e containers |
| Mutation | `docker compose --profile test run --rm tests mvn -B -Pmutation test-compile org.pitest:pitest-maven:mutationCoverage` | Slow; run in T-08 and SUB-01, not per task |
| Coverage report | after the test command: `target/site/jacoco/index.html` | Report path quoted in the AI log, not committed |

**Never** run `docker compose --profile e2e down -v`: with a profile, `down` also removes the default services and `-v` deletes the app's `pgdata` volume. The E2E script removes its own containers by name (`docker compose --profile e2e rm -sf e2edb e2eapi e2eapi2`).

## 6. Design by level
### 6.1 Unit (T-02)
| Subject | Cases |
|---|---|
| Records in `model` | Every compact-constructor rule: null, blank, leading or trailing whitespace where rejected, capacity <= 0; defensive copies (mutating the input after construction changes nothing); returned collections are unmodifiable |
| `HttpStatusMapper` | Parameterized over **every** `EnrollStatus` and `DropStatus` value against the table in architecture.md, so a new enum value without a mapping fails |
| `Json` | Escapes quote, backslash, every character U+0000 to U+001F and a non-BMP character; ids `a"b`, `a\b`, `a\nb` give valid JSON. Exact expected strings, no JSON library needed |
| Path decoding | `decode` made package-private for the test: `+` stays literal, `a%2Fb` gives `a/b`, `%FF` gives U+FFFD, `%20a` keeps the space |
| Configuration | Move environment parsing from `WaitlistApiApplication` into a record `AppConfig.fromEnv(Map<String,String>)` with no behaviour change. Tests: defaults; each invalid variable (`PORT`, `CAPACITY`, `DB_POOL_SIZE`, whitespace-padded `OFFERING_ID`; a blank variable means unset and takes its default, as before) fails with a message that names the variable and does **not** contain the value; `PREREQUISITES` with spaces, empty items and duplicates |
| `WaitlistDemoCli` | Runs `main` with captured stdout: no exception, prints an enrollment, a waitlist placement and a promotion |

### 6.2 Property and model-based (T-03)
- Library: jqwik (JUnit Platform engine, test scope).
- A test-only `ReferenceOffering` re-implements the design-spec rules in the most obvious way: plain lists, no lock, no optimisation. It is the oracle.
- Generator: capacity 1 to 4, a prerequisite set of 0 to 2 courses (most scenarios have 1 to 2, because with none everyone is always eligible and nobody can be skipped), 3 to 8 learner ids, and sequences of 1 to 60 actions: register learner (eligible or not), update completed courses, remove learner, enroll, drop.
- After every action, the store's result (status and position) equals the reference's result, and the store's snapshot equals the reference's snapshot. `assertInvariants` also holds.
- Five properties in all: the oracle comparison above; skip-and-retain aimed directly (a full offering with a queue, then revokes, re-grants, drops and enrolls: after every drop the skipped learners are exactly those ahead of the promoted one and keep their order); an action with an invalid id never changes the snapshot; a waitlist drop never changes the enrolled list; enroll after drop of the same learner puts them at the tail. The generator-health checks (jqwik statistics coverage) gate that promotion and skip-and-retain actually occur, so a generator that stops reaching them fails.
- Runs on both stores through an abstract class, like the shared suite: 1,000 tries in memory and 100 on PostgreSQL (truncate per try with `@BeforeTry`).
- jqwik's failure database goes to `target/` (`jqwik.database = target/jqwik-database` in `junit-platform.properties`), so nothing is written to the source tree.

### 6.3 PostgreSQL integration (T-04)
| Test | Proves |
|---|---|
| Restart persistence | Service A builds state (3 enrolled, 2 waitlisted); close its pool; a new pool and service B see the identical snapshot, and a drop through B promotes the first eligible waitlisted learner |
| Definition drift | Stored offering with different prerequisites: startup fails with `IllegalStateException` (a configuration error, not a persistence failure, so not `OfferingStoreException`); the message names the offering, not the database credentials. A different `CAPACITY` does not fail: the stored capacity stays, because an admin can change it at run time |
| Migration | `Database.migrate` (Flyway) twice is a no-op the second time; four threads migrating at once all succeed (advisory lock); a pre-Flyway database is baselined at 0 and upgraded with rows and FIFO order kept, also while a previous-version instance starts; no JDBC URL in the logs |
| Two instances, enroll burst | Two pools and two service objects over one database; 20 threads alternate between them for 5 seats: exactly 5 enrolled, unique waitlist positions 1 to 15 |
| Two instances, mixed burst | Concurrent enrolls and drops split across both instances: invariants hold and no seat is left open while an eligible learner waits (reuse the existing assertion) |
| Store unavailable | A pool pointed at a closed port: the operation fails with `OfferingStoreException`, the message contains neither the password nor the full JDBC URL, and a following call on a healthy pool shows the state unchanged |
| Database backstop | A direct SQL insert of a duplicate `(offering_id, learner_id)` fails on the primary key: the duplicate guard does not rely on Java alone |

### 6.4 HTTP integration
Existing tests plus S1-05 and S1-07 (token-based versions, every row of the security-design 5.5 edge-case table and the section 7 media-type table). From T-05 every exchange passes through the contract helper automatically.

### 6.5 Contract (T-05)
- Library: Atlassian `swagger-request-validator-core` (validates a request and response pair against an OpenAPI 3.0 file), test scope.
- `OpenApiContract` loads `/openapi/openapi.yaml` from the classpath once and exposes `assertConforms(request, response)`. It checks path, method, status, `Content-Type` and body schema, and fails with the validator's report.
- **One choke point:** the HTTP test client helper calls it on every exchange, so every HTTP test is also a contract test. The E2E client does the same (T-07).
- **Spec validity:** the file parses with no errors.
- **Examples:** every `example` in the file validates against its schema.
- **Negative self-test:** a hand-made response that breaks the schema (for example `"status":"BOGUS"`, or a problem body sent as `application/json`) is rejected. This proves the hook is live.
- **`ContractCoverageTest`:** builds the list of every documented (method, path, status) from the file and has one scenario per entry that produces it. A documented response that no scenario produces fails the test, and so does a scenario whose response is undocumented.
- The existing presence test stays.
- **Documented exception:** the step-0 HTML 400 from the JDK server (security-design 5.5) is noted in `info.description` and excluded by name.
- **Consumer-driven contracts (Pact) are out of scope:** there is no consumer to own a pact. The file plus validation is the provider contract.

### 6.6 Architecture (T-06)
- Library: ArchUnit (JUnit 5 artifact), test scope.
- Rules:
  1. `model` depends on no other project package.
  2. `api` depends only on `model`.
  3. `service` depends only on `api` and `model`.
  4. `persistence` depends only on `api` and `model` (plus JDBC and HikariCP).
  5. `security` does not depend on `http`, `persistence` or `com.sun.net.httpserver`.
  6. `http` does not depend on `persistence` or `service`, except the composition root `WaitlistApiApplication`.
  7. After S1-05, `http` classes other than the composition root do not call `CourseOfferingService` or `LearnerRegistry` directly; only `SecuredWaitlistService` does (rule 2).
  8. Only `SecuredWaitlistService` (and tests) call `AccessPolicy` (rule 2).
  9. No `synchronized` methods or blocks in `service`. The lock is `ReentrantLock`; the rule covers methods (ArchUnit cannot see blocks) and the review covers blocks.
  10. No `System.out` or `System.err` outside `cli`, `DevTokenCli` and `main` methods.
  11. No package cycles.
- If a rule fails on existing code, stop and report it. Never weaken a rule to make it pass; a necessary exception is recorded in README section 8.

### 6.7 End-to-end (T-07)
**Stack** (`docker-compose.yml`, profile `e2e`; nothing published to host ports, so it can run beside the app stack):
- `e2edb`: PostgreSQL 16 on tmpfs, like `testdb`.
- `e2eapi` and `e2eapi2`: two containers built from the same `Dockerfile` and pointed at `e2edb`.
  - Fixed offering: `OFFERING_ID=E2E101`, `CAPACITY=3`, `PREREQUISITES=CS101`.
  - HMAC dev auth: `AUTH_ISSUER`, `AUTH_AUDIENCE` and `AUTH_HMAC_SECRET` from `.env`.
- `e2e`: Maven image that runs `mvn -B -Pe2e verify` with `E2E_BASE_URL=http://e2eapi:8080`, `E2E_BASE_URL_2=http://e2eapi2:8080` and the same three auth variables.
  - Profile `e2e` runs Failsafe on `*E2EIT` and skips Surefire.
  - Before the first test it polls `/v1/health` on both APIs, with a 60-second deadline.

**Client:** `java.net.http.HttpClient`. Every exchange goes through `OpenApiContract.assertConforms`. Tokens are minted with `TestTokens` from the shared secret; one test mints its token by invoking `DevTokenCli` in-process, which proves the dev tool works.

**Reset:** a helper empties the offering through the API. As admin it reads the snapshot, drops every waitlisted learner first (no promotions), then every enrolled learner, and repeats until both lists are empty. Learner ids carry a per-class prefix.

**Scenarios** (phase 1, tag `e2e`):
| Class | Journey |
|---|---|
| `SmokeE2EIT` | Health and OpenAPI public; unauthenticated offering read is 401 problem+json; admin read works |
| `EnrollmentJourneyE2EIT` | Admin registers learners with and without CS101. Learners enroll themselves: 3 ENROLLED, then WAITLISTED with positions 1 and 2. Duplicate is 409. Ineligible is 422. A drop promotes the first eligible waitlisted learner. A waitlist drop does not promote. A repeated drop is 404. The final snapshot is checked by `assertInvariants` |
| `PromotionSkipE2EIT` | Front of the waitlist loses eligibility (admin replaces its completed courses); a drop promotes the next learner; the skipped learner keeps its place and is promoted once eligible again |
| `AuthorizationE2EIT` | A thin black-box slice of the matrix (the full matrix is in S1-07): learner acts on another id gives 403; learner reads offering gives 403; registrar puts a learner gives 403; expired token gives 401 with `WWW-Authenticate` |
| `ConcurrencyE2EIT` | 40 eligible learners enroll in parallel, alternating between `e2eapi` and `e2eapi2`: exactly 3 ENROLLED, 37 WAITLISTED with unique positions. Then 20 parallel mixed drops and re-enrolls across both instances; afterwards invariants hold, and no seat is open while an eligible learner waits |

**Restart** (`scripts/e2e.sh` runs three Failsafe invocations by tag):
1. Phase 1, `-Dgroups=e2e`: the scenarios above.
2. Phase 2, `-Dgroups=restart-seed`: `RestartSeedE2EIT` resets, then builds a known state (3 enrolled, 2 waitlisted in a known order).
3. The script runs `docker compose --profile e2e restart e2eapi e2eapi2`.
4. Phase 3, `-Dgroups=restart-verify`: `RestartVerifyE2EIT` checks that the snapshot equals the seeded state and that a drop promotes the first seeded waitlisted learner. This proves queue order survived the restart.

The script exits non-zero on the first failing phase and always removes its own containers.

### 6.8 Coverage and mutation (T-01, T-08)
- **JaCoCo:** report from T-01. T-08 turns on the gate at **line >= 85% and branch >= 75%** for the bundle, and **branch >= 90%** for the `service`, `security` and `model` packages. The gate measures the Surefire suite only; E2E is not instrumented.
- If a target is missed, add tests. Lowering a target needs the owner's approval and an entry in README section 8.
- **PIT** (with the JUnit 5 plugin), profile `mutation`:
  - Targets: `service.InMemoryCourseOfferingService`, `security.*`, `model.*`, `http.HttpStatusMapper`.
  - Runs the unit, domain-behaviour and property tests only. PostgreSQL tests are excluded for speed; the shared suite gives the same domain coverage in memory.
  - Gate: mutation score >= 75%. Surviving mutants are listed in the AI log entry with a reason or a new test.

### 6.9 Performance (T-09)
- An on-demand load script against the `e2e` stack. It reports p50, p95 and p99 latency and throughput for enroll and drop at 10, 50 and 100 concurrent clients, plus Hikari pool wait.
- No gate: the brief sets no latency target. Figures go to the AI log and production-architecture.md.
- Status: recorded 2026-12-25 in `perf/README.md`, measured on a shared machine (indicative only).

## 7. Traceability: PDF acceptance criteria to test levels
| # | Criterion | Domain (both stores) | Property | PostgreSQL integration | HTTP and contract | E2E |
|---|---|---|---|---|---|---|
| 1 | Enroll with capacity and prerequisites | `eligibleLearnerEnrollsWhenSeatsAvailable` | reference model | restart persistence | `enrollWaitlistDuplicateAndPromotionOverHttp` | `EnrollmentJourneyE2EIT` |
| 2 | Full: waitlisted once, no duplicates | `learnersBeyondCapacityAreWaitlistedWithPositions`, `duplicateEnrollmentsCreateNoDuplicateRecords` | reference model | database backstop, two-instance burst | same HTTP test (409) | `EnrollmentJourneyE2EIT`, `ConcurrencyE2EIT` |
| 3 | Drop opens a seat, earliest eligible promoted | `dropPromotesEarliestWaitlistedLearner`, `dropWithEmptyWaitlistOpensSeat` | reference model | two-instance mixed burst | same HTTP test | `EnrollmentJourneyE2EIT`, `RestartVerifyE2EIT` |
| 4 | Ineligible never enrolled or promoted; skip and retain | `ineligibleLearnerAtFrontIsSkippedButRetainedThenPromotedLater` and two more | reference model | - | `rejectionsAndInvalidRequests` (422) | `PromotionSkipE2EIT` |
| 5 | Invalid requests and duplicate drops are clean | `invalidIdsReturnInvalidRequestAndLeaveStateUnchanged`, `unknownAndRepeatedDropsReturnNotEnrolled` | invalid-id property | store unavailable | `repeatedAndUnknownDropsReturnNotFoundWithoutChangingState` | `EnrollmentJourneyE2EIT` |
| 6 | Tests incl. concurrency | `concurrentEnrollsRespectCapacity`, `concurrentEnrollAndDrop...` | - | two-instance bursts | - | `ConcurrencyE2EIT` |

## 8. Definition of done for the test suite
- `docker compose --profile test run --rm tests` passes with `Failures: 0, Errors: 0, Skipped: 0`, and from T-08 the coverage gate passes.
- `bash scripts/e2e.sh` passes all three phases.
- The mutation run meets its threshold. It is recorded at T-08 and again at SUB-01.
- Every test count quoted in the docs comes from a real run (SUB-01).

## 9. Out of scope
| Item | Why |
|---|---|
| Consumer-driven contracts (Pact) | No consumer exists to own a pact |
| Browser or UI tests | No UI |
| Chaos and fault injection beyond "store unavailable" | Single database, no network partitions to model at this size |
| Load-test gates | No latency target in the brief (T-09 records figures only) |
