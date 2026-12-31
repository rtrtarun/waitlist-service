# Architecture Document: Course Offering Waitlist Service

Status: implemented and verified. Core, HTTP, PostgreSQL with Flyway migrations (H2-04), Docker and the authentication and authorization layer (S1-01 to S1-10) are built, with H2-01 to H2-08, the O6 learner id rule and test layers T-01 to T-09; 734 automated tests pass in Docker (`Failures: 0, Errors: 0, Skipped: 0`, including the PostgreSQL suites), `master` after the external review fixes (2026-12-28).

## Table of Contents
1. [Purpose and Scope](#1-purpose-and-scope)
2. [Source Documents and References](#2-source-documents-and-references)
3. [Executive Summary](#3-executive-summary)
4. [Terminology Reconciliation](#4-terminology-reconciliation)
5. [Feature Inventory](#5-feature-inventory)
6. [Feature Architecture](#6-feature-architecture)
7. [Definition Model](#7-definition-model)
8. [System Architecture](#8-system-architecture)
9. [Component Inventory](#9-component-inventory)
10. [End-to-End Flows](#10-end-to-end-flows)
11. [The Data Contracts](#11-the-data-contracts)
12. [What Has Been Delivered](#12-what-has-been-delivered)
13. [Forward Roadmap](#13-forward-roadmap)
14. [Architecture Delta Summary](#14-architecture-delta-summary)
15. [ER Diagram](#15-er-diagram-entity-relationship)
16. [UML: Key Class Relationships](#16-uml-key-class-relationships)
17. [Registration Lifecycle: State Machine](#17-registration-lifecycle-state-machine)
18. [Design Patterns Used](#18-design-patterns-used)
19. [Key API Endpoints](#19-key-api-endpoints)
20. [Cross-Cutting Concerns](#20-cross-cutting-concerns)
21. [Guidance Per Role](#21-guidance-per-role)
22. [Status-at-a-Glance](#22-status-at-a-glance)
23. [Change Record](#23-change-record)

---

## 1. Purpose and Scope
This document is the single architectural reference for the course waitlist service: what it does, how it is built, how its parts fit together, and what is deliberately left out. It covers one course offering's enrollment, drop and FIFO waitlist promotion, exposed as an HTTP API backed by PostgreSQL (or an in-memory store), and packaged as a Docker image.

Out of scope: course catalog, multiple offerings or terms, payments, token issuing or login (an identity provider does that; `DevTokenCli` mints development tokens only), frontend, notifications, configurable policy engines. Authentication (bearer JWT) and authorization (RBAC + ownership) are in scope and implemented as designed in [security-design.md](security-design.md) (tasks S1-01 to S1-10, all done; see [implementation/README.md](implementation/README.md) section 7).

## 2. Source Documents and References
| Document | Role |
|---|---|
| [01-problem-statement.md](01-problem-statement.md) | The assessment requirements and acceptance criteria |
| [archive/02-understanding-guide.md](archive/02-understanding-guide.md) | Archived: early interpretation and test checklist (superseded by design-spec.md) |
| [04-architecture-contract.md](04-architecture-contract.md) | The fixed Java contract (types, evaluation order, invariants) |
| [design-spec.md](design-spec.md) | Proportionate design specification and test traceability |
| `src/main/resources/openapi/openapi.yaml` | Published HTTP contract (served at `GET /v1/openapi.yaml`) |
| `src/main/resources/db/migration/` | Database schema as Flyway scripts: V1 baseline, V2 audit columns, V3 idempotency keys |
| [ai-use-log.md](ai-use-log.md) | AI prompt/use record and verification evidence |
| [security-design.md](security-design.md) | Authentication and authorization design (RBAC + ownership), error contract, test plan |
| [implementation/README.md](implementation/README.md) | Task backlog (S1, T, H2, SUB), rules, brief template, progress, departures |
| [production-architecture.md](production-architecture.md) | Target production-grade architecture (Spring Boot checklist mapped to current state, gaps, migration path) |
| [test-strategy.md](test-strategy.md) | Test levels, conventions, commands, gates (milestone T) |
| [cicd.md](cicd.md) | CI, release, image publishing and scanning, CodeQL, Dependabot |
| [../README.md](../README.md) | Run instructions and limitations |

## 3. Executive Summary
A learner may hold at most one registration in the offering. If a seat is free and the learner has completed every prerequisite, they are enrolled; if the offering is full, an eligible learner joins the tail of a FIFO waitlist; ineligible learners are rejected outright. When an enrolled learner drops, the earliest *currently eligible* waitlisted learner is promoted in the same atomic step. Ineligible waitlisted learners are skipped but keep their place.

The core is a transport-agnostic Java interface (`CourseOfferingService`) with two interchangeable implementations: in-memory (one `ReentrantLock`) and PostgreSQL (one transaction holding `SELECT ... FOR UPDATE` on the offering row). An HTTP adapter built on the JDK's own server exposes it under `/v1`, documents itself with OpenAPI 3.0.3, and ships as a non-root Docker image alongside PostgreSQL via Docker Compose. One shared abstract test suite runs unchanged against both implementations, so behavior parity is enforced by tests rather than convention.

## 4. Terminology Reconciliation
| Term | Meaning here | Notes |
|---|---|---|
| Offering | The single course section being registered for (`offeringId`, capacity, prerequisites) | Not a catalog "course"; no terms |
| Learner | A person with an id and a set of completed course ids | "Student" is not used in code |
| Registration | A learner's row in an offering: `ENROLLED` or `WAITLISTED` | Absence of a row means "not present" |
| Enrolled | Holds a seat | |
| Waitlisted | Waiting in FIFO order for a seat | |
| Eligible | Has completed **all** offering prerequisites, evaluated live | An empty prerequisite set makes everyone eligible |
| Promotion | Moving the earliest eligible waitlisted learner to enrolled when a seat opens | Triggered only by dropping an *enrolled* learner |
| Skip-and-retain | Ineligible waitlisted learner is passed over but keeps position | The single, fixed policy; not configurable |
| Snapshot | Immutable point-in-time view of enrolled, waitlist, free seats | |
| Contract | OpenAPI document + DB schema + Java interfaces/records | |

## 5. Feature Inventory
| ID | Feature | Acceptance criterion | Status |
|---|---|---|---|
| F1 | Enroll when a seat is free and prerequisites are met | 1 | Done |
| F2 | Join FIFO waitlist when full; no duplicate records | 2 | Done |
| F3 | Drop enrolled learner; promote earliest eligible | 3 | Done |
| F4 | Ineligible learner never enrolled or promoted; skip-and-retain applied consistently | 4 | Done |
| F5 | Invalid requests and repeat drops return clear results; state intact | 5 | Done |
| F6 | Waitlisted learner can leave (no promotion); re-enroll goes to tail | extension | Done |
| F7 | Snapshot of offering state | support | Done |
| F8 | HTTP API with published OpenAPI contract | extension | Done |
| F9 | PostgreSQL persistence with cross-node safe concurrency | extension | Done |
| F10 | Docker image and Compose stack; containerized test run | extension | Done |
| F11 | Learner registration endpoint (setup/test support) | support | Done (ADMIN only) |
| F12 | Bearer JWT authentication, RBAC + ownership, RFC 9457 error bodies (security-design.md) | extension | Done (S1-01 to S1-10) |

## 6. Feature Architecture
```text
F1-F7  domain behavior      -> CourseOfferingService (api) -> two implementations
F8     HTTP exposure         -> WaitlistHttpServer -> SecuredWaitlistService -> CourseOfferingService; results mapped via HttpStatusMapper
F9     persistence           -> PostgresCourseOfferingService + PostgresLearnerDirectory + Database
F10    packaging             -> Dockerfile (multi-stage), docker-compose.yml (db, api, test profile)
F11    learner setup         -> LearnerRegistry (api) -> InMemory / Postgres learner stores (reached only through SecuredWaitlistService, ADMIN only)
F12    authn / authz         -> JwtTokenVerifier (token -> Principal); AccessPolicy (grants + ownership) enforced by SecuredWaitlistService
```
Rule: business behavior lives only in the two service implementations. The HTTP layer authenticates, parses, calls one `SecuredWaitlistService` method and maps; `AccessPolicy` is the only place that decides who may do what; the store classes persist; nothing else decides eligibility, capacity or order.

## 7. Definition Model
The "definition" of the system is the offering definition plus the policy it runs under.

**Offering definition** (`OfferingConfig`, immutable): `offeringId` (non-blank, trimmed), `capacity >= 1`, `prerequisites` (set of course ids). Supplied by environment variables at startup (`OFFERING_ID`, `CAPACITY`, `PREREQUISITES`).

**Stored vs configured:** in PostgreSQL mode the definition is stored in `offerings`. On startup the service inserts it if absent and **refuses to start** if the stored capacity or prerequisites differ from configuration. This prevents a configuration change from silently violating the invariants of existing registrations. Changing capacity is a deliberate migration, not a restart side effect. (This check fired for real during development when a test run left a different definition in the shared database; see the AI log.)

**Policy (fixed):**
1. Eligible iff all prerequisites completed, read live at enroll and at promotion.
2. Ineligible on enroll: rejected, never waitlisted.
3. Ineligible at promotion: skipped, retained in place.
4. Dropping from the waitlist never promotes. Re-enrolling joins the tail.
5. Learner deleted while waitlisted: treated as ineligible.
6. Learner ids must be non-blank, carry no leading or trailing Unicode whitespace (NBSP included) and contain no ISO control character (design-spec 2, rule 7).

**Ids stored before O6.** A PostgreSQL row written earlier may hold an id that is now invalid. `enroll`, `drop`, `status` and the learner PUT refuse it; the reads still list it, and promotion still promotes it in FIFO order. A response stored under an `Idempotency-Key` for such an id is not replayed: validation precedes the lookup, so the retry gets 400 (stored responses expire after 24 h). To remove one, rename it (renaming keeps its state and queue position), then drop the new id through the API so that promotion runs. Find such ids with (the regex assumes a UTF8 database and `standard_conforming_strings = on`, the default):

```sql
SELECT offering_id, learner_id, state FROM registrations
WHERE learner_id ~ '[\u0001-\u001F\u007F-\u009F]|^[\u0020\u00A0\u1680\u2000-\u200A\u2028\u2029\u202F\u205F\u3000]|[\u0020\u00A0\u1680\u2000-\u200A\u2028\u2029\u202F\u205F\u3000]$';
```

Then, with the stored value written as an escape string (here a newline) and an unused new id, lock every offering that holds the id (in `offering_id` order), because the learner row is shared by all of them and is renamed separately:

```sql
BEGIN;
SELECT 1 FROM offerings
WHERE offering_id IN (SELECT offering_id FROM registrations WHERE learner_id = E'a\nb')
ORDER BY offering_id FOR UPDATE;
UPDATE registrations SET learner_id = 'legacy-1' WHERE learner_id = E'a\nb';
UPDATE learners SET learner_id = 'legacy-1' WHERE learner_id = E'a\nb';
COMMIT;
```

## 8. System Architecture
```text
   HTTP client --> :8080   (Authorization: Bearer <JWT>)
        |
        v
 +--------------------------------------------+
 | api container (eclipse-temurin:21-jre)     |
 |  WaitlistApiApplication (env config)       |
 |  WaitlistHttpServer  (/v1 routes, JSON)    |
 |     |  authenticates via TokenVerifier     |
 |     |  (JwtTokenVerifier), maps results    |
 |     v                                      |
 |  SecuredWaitlistService + AccessPolicy     |
 |     |  (RBAC + ownership, decision log)    |
 |     v                                      |
 |  <<interface>> CourseOfferingService       |
 |     |                    |                 |
 |  InMemory...Service   Postgres...Service   |
 |  (ReentrantLock)      (txn + row lock)     |
 |                          |  HikariCP pool  |
 +--------------------------+-----------------+
                            | JDBC
               +------------v-------------+
               | db container             |
               | postgres:16-alpine       |
               | offerings / learners /   |
               | registrations (+ volume) |
               +--------------------------+
```
Layers: **adapter** (HTTP: parse, authenticate, encode) -> **application security** (`SecuredWaitlistService`, `AccessPolicy`) -> **port** (`CourseOfferingService`, `LearnerRegistry`) -> **implementations** (in-memory, PostgreSQL). Dependencies point inward; the `model` package has no dependencies. The domain interface stays security-free (security-design SD7). These package rules are enforced by the ArchUnit test (T-06).

Runtime selection: `DATABASE_URL` set -> PostgreSQL; unset -> in-memory.

## 9. Component Inventory
| Component | Package | Responsibility |
|---|---|---|
| `CourseOfferingService` | api | enroll / drop / snapshot contract; thread-safe; no throws for domain failures |
| `IdempotentOfferingService` | api | enroll / drop with a stored response per idempotency scope, atomic with the operation (H2-07); implemented by both stores |
| `LearnerDirectory` | api | Read-only live learner lookup |
| `LearnerRegistry` | api | Directory plus register/update/remove (setup and test support) |
| `EnrollStatus`, `DropStatus` | model | Exhaustive outcome enums |
| `Learner`, `OfferingConfig` | model | Validated immutable records |
| `EnrollResult`, `DropResult`, `OfferingSnapshot` | model | Immutable results with defensive copies |
| `InMemoryCourseOfferingService` | service | Reference implementation; `SequencedSet` state under one `ReentrantLock`; tolerates per-candidate directory failures |
| `InMemoryLearnerDirectory` | service | `ConcurrentHashMap` learner store |
| `PostgresCourseOfferingService` | persistence | One transaction per operation, `FOR UPDATE` on the offering row, single `registrations` table |
| `PostgresLearnerDirectory` | persistence | JDBC learner store; reads on the caller's connection inside offering transactions |
| `Database` | persistence | HikariCP pool; Flyway migrations under an advisory lock |
| `OfferingStoreException` | persistence | Unexpected persistence failure (transaction already rolled back) |
| `WaitlistHttpServer` | http | Routing, path decoding, bearer authentication (401), method check (405), one `SecuredWaitlistService` call per request, 403 mapping, problem+json errors, contract serving. Holds no policy |
| `HttpStatusMapper` | http | Domain status -> HTTP status (checked against the OpenAPI file by a test) |
| `Json` | http | Minimal writer for the fixed response shapes and RFC 9457 problem bodies |
| `AppConfig` | http | Parses and validates the non-auth environment variables (`AppConfig.fromEnv`); messages name the variable, never its value |
| `WaitlistApiApplication` | http | Wiring from environment variables (`AppConfig`, then `JwtTokenVerifier.fromConfig`, then the store); graceful shutdown |
| `Role`, `Permission`, `Principal` | security | The three roles (lenient ASCII parse), the four permissions, and the verified identity (`subject` plus roles) |
| `AccessPolicy` | security | The only grant table (role to permissions, union over roles) and the ownership rule (`sub` equals the target id, exact comparison). Pure and static |
| `TokenVerifier`, `JwtTokenVerifier`, `AuthenticationException` | security | Nimbus-based verification: HS256 in HMAC mode (development), RS256 and ES256 in JWKS mode (https only, cached, refresh rate-limited); exact issuer, audience, `exp`, `iat`, `sub`; roles from a claim name or JSON Pointer; fixed failure reasons |
| `SecuredWaitlistService`, `AccessDeniedException` | security | Application-layer enforcement: policy check before every domain call, one sanitized decision log line per call, then delegation to the unchanged domain services |
| `LogSanitizer` | security | Shared escaping and truncation of every caller-controlled value that is logged |
| `DevTokenCli` | security | Mints HS256 development tokens from the `AUTH_*` variables (ttl at most 1440 minutes; roles LEARNER, REGISTRAR, ADMIN) |
| `WaitlistDemoCli` | cli | Console demo; no logic |
| `Dockerfile`, `docker-compose.yml` | root | Image build, runtime stack, containerized tests |

## 10. End-to-End Flows
### 10.1 Enroll (`PUT /v1/offering/enrollments/{learnerId}`)
```mermaid
sequenceDiagram
  participant C as Client
  participant H as WaitlistHttpServer
  participant A as SecuredWaitlistService
  participant S as PostgresCourseOfferingService
  participant DB as PostgreSQL
  C->>H: PUT /v1/offering/enrollments/s3 (Authorization: Bearer token)
  H->>H: match route, then verify the token (401 if missing or invalid)
  H->>A: enroll(principal, "s3")
  A->>A: AccessPolicy check, log the decision (403 if denied, no domain call)
  A->>S: enroll("s3")
  S->>S: validate id (no DB access if invalid)
  S->>DB: BEGIN; lock offering row (FOR UPDATE)
  S->>DB: existing registration? learner lookup (same connection)
  alt already present
    S-->>H: ALREADY_ENROLLED / ALREADY_WAITLISTED (position)
  else missing prerequisites or unknown learner
    S-->>H: PREREQUISITE_NOT_MET / LEARNER_NOT_FOUND
  else seat free
    S->>DB: INSERT registration ENROLLED
  else full
    S->>DB: INSERT registration WAITLISTED
  end
  S->>DB: COMMIT
  S-->>A: result
  A-->>H: result
  H-->>C: 201 / 202 / 409 / 422 / 404 / 400 + JSON body
```
Check order in the adapter (security-design 5.5): unknown path 404, then the public allow-list (`GET /v1/health`, `GET /v1/health/ready`, `GET /v1/openapi.yaml`), then authentication 401, then method 405, then one `SecuredWaitlistService` call (403 on denial). Token verification, including any JWKS fetch, runs before the domain call, so it never happens inside the in-memory lock or the PostgreSQL transaction.
### 10.2 Drop with atomic promotion (`DELETE /v1/offering/enrollments/{learnerId}`)
```mermaid
sequenceDiagram
  participant C as Client
  participant S as Service (Postgres)
  participant DB as PostgreSQL
  C->>S: drop("s1")
  S->>DB: BEGIN; lock offering row
  S->>DB: DELETE registration WHERE state=ENROLLED
  alt deleted (was enrolled)
    S->>DB: SELECT waitlist ORDER BY queue_seq (LEFT JOIN learners)
    loop head to tail
      S->>S: eligible? yes: stop. no: add to skipped (row untouched)
    end
    S->>DB: UPDATE promoted row to ENROLLED
  else DELETE registration WHERE state=WAITLISTED
    S-->>C: REMOVED_FROM_WAITLIST (no promotion)
  else
    S-->>C: NOT_ENROLLED
  end
  S->>DB: COMMIT
```
The in-memory implementation performs the same steps under its `ReentrantLock`, scanning an `Iterator` and calling `it.remove()` for the promoted learner only.

**Idempotency-Key (H2-07), enroll and drop.** The handler hashes the query string and body and passes every `Idempotency-Key` value it got. `SecuredWaitlistService` checks the permission first (403), then the key syntax (400 if there is not exactly one well-formed key), so a caller without permission never learns whether its key was valid. Then it builds the scope digest from the token subject, operation, learnerId and key. Inside the operation's own transaction, after the offering row lock (in memory: under the same lock), the store deletes up to 100 expired rows, looks up a row younger than 24 hours, and either replays it, refuses it (other request hash: 422) or runs the operation and stores status and body before committing. Two requests with one key, on one instance or two, therefore queue on the lock: one runs, the other replays. A failure rolls both back.

### 10.3 Startup
Read environment (`AppConfig.fromEnv`) -> build the token verifier (`JwtTokenVerifier.fromConfig`; fails fast, before any database work, naming the variable and never the value) -> create pool -> `Database.migrate` (Flyway, advisory-locked; migrates as `DB_MIGRATOR_USER` if set, otherwise as `DB_USER`) -> create service (insert/verify offering row) -> wrap it in `SecuredWaitlistService` -> start HTTP server -> register shutdown hook (stop server, close pool). Startup prints the auth mode and issuer (never the secret) and the store in use to standard output.

## 11. The Data Contracts
| Contract | Location | Guarantee |
|---|---|---|
| HTTP | `openapi.yaml` (OpenAPI 3.0.3), served at `/v1/openapi.yaml` | Routes, statuses, media types, schemas, the bearer security scheme and roles per operation. Tests assert every route, enum value and mapped status appears in the file; every HTTP test exchange is validated against it; `ContractCoverageTest` ties every documented (method, path, status) to a scenario that produces it |
| Database | `db/migration/` | `PRIMARY KEY (offering_id, learner_id)` (uniqueness and disjointness); `CHECK state IN (...)`; `CHECK (state='ENROLLED') = (enrolled_seq IS NOT NULL)`; `capacity >= 1` |
| Java | `api` + `model` packages | Records validate in compact constructors; results are immutable |

HTTP status mapping:
| Operation | Domain status | HTTP |
|---|---|---|
| enroll | ENROLLED | 201 |
| enroll | WAITLISTED | 202 |
| enroll | ALREADY_ENROLLED, ALREADY_WAITLISTED | 409 |
| enroll | PREREQUISITE_NOT_MET | 422 |
| enroll | LEARNER_NOT_FOUND | 404 |
| enroll / drop | INVALID_REQUEST | 400 |
| drop | DROPPED, REMOVED_FROM_WAITLIST | 200 |
| drop | NOT_ENROLLED | 404 |
| change capacity | CHANGED, UNCHANGED | 200 |
| change capacity | BELOW_ENROLLED | 409 |
| change capacity | INVALID_REQUEST (capacity missing, not one integer, or not 1 to 100000) | 400 problem+json (`BAD_REQUEST`) |
| fill open seats | (always) | 200 |
| enroll / drop with `Idempotency-Key` | invalid key | 400 problem+json (`BAD_REQUEST`) |
| enroll / drop with `Idempotency-Key` | key reused with a different request | 422 problem+json (`IDEMPOTENCY_KEY_REUSED`) |
| any protected route | missing or invalid bearer token | 401 problem+json (`WWW-Authenticate`) |
| any protected route | authenticated but not allowed | 403 problem+json |
| `PUT /v1/learners/{learnerId}` | invalid learner input | 400 problem+json (`BAD_REQUEST`) |
| any | unexpected failure | 500 problem+json (`INTERNAL_ERROR`, fixed text) |
| any | wrong method / unknown path | 405 problem+json (with `Allow`) / 404 problem+json |

Media types are split on purpose (security-design 7): domain outcomes (`EnrollResult`, `DropResult`, `PromotionResult`, `CapacityResult`, including their 400, 404, 409 and 422) are `application/json` and clients read the body `status`; every non-domain error is RFC 9457 `application/problem+json` with the `Problem` schema (`type`, `title`, `status`, `detail`, `code`) and fixed detail text. One exception is documented in the OpenAPI file: a malformed request URI (for example `%zz`) gets a plain-HTML 400 from the JDK server itself, before application code and identically for every caller.

Ordering columns: `queue_seq` (assigned on join, never changes: waitlist order) and `enrolled_seq` (assigned when a seat is taken: enrolled order), both from the sequence `registration_seq`. Re-enrolling after a drop deletes the old row and inserts a new one, so the learner gets a fresh `queue_seq` (tail).

## 12. What Has Been Delivered
- Domain model, two service implementations, HTTP adapter, PostgreSQL layer, migration, Docker image and Compose stack.
- Authentication and authorization (S1-01 to S1-10): bearer JWT verification, RBAC + ownership through `AccessPolicy` and `SecuredWaitlistService`, RFC 9457 error bodies, bearer security and roles in `openapi.yaml`, `DevTokenCli`, `AUTH_*` configuration in Compose, the S1-08 review fixes and learner self-status (S1-10).
- Test layers T-01 to T-09 (JaCoCo report and gate, PIT mutation profile, unit gaps, contract validation of every HTTP exchange, jqwik property tests on both stores, PostgreSQL integration suite run through Testcontainers when no database URL is given, 14 ArchUnit tests, performance figures), and the readiness probe `GET /v1/health/ready` (H2-02, public) and the CI, release, CodeQL and Dependabot workflows ([cicd.md](cicd.md)).
- Idempotency keys on enroll and drop (H2-07), database least privilege with separate migrator and app roles (H2-08), and learner ids that reject control characters and Unicode-space padding (O6).
- **734 automated tests** (`bash scripts/test.sh`, which runs `docker compose --profile test run --rm tests`, which runs `mvn -B verify`; `Tests run: 734, Failures: 0, Errors: 0, Skipped: 0`, `All coverage checks have been met.`, `BUILD SUCCESS`, `master` after the external review fixes (2026-12-28)), plus the end-to-end suite (`bash scripts/e2e.sh`: 11 + 1 + 1 tests):

| Group | Tests |
|---|---|
| Shared domain suite on the in-memory store (45: 20 original, 14 paging and summary, 4 self-status, 2 learner id rule, 5 edge cases from the 2026-12-28 review) plus 3 in-memory-specific tests | 48 |
| Shared domain suite on PostgreSQL (the same 45) plus 2 PostgreSQL-specific tests | 47 |
| Model-based properties (5 properties on each store: in-memory 1,000 tries, PostgreSQL 100) | 10 |
| Idempotency keys (`InMemoryIdempotentOfferingServiceTest` 15, `PostgresIdempotentOfferingServiceTest` 13, `IdempotencyHttpTest` 9, `SecuredWaitlistServiceIdempotencyTest` 7, `IdempotencyContextTest` 2) | 46 |
| PostgreSQL integration (`PostgresPersistenceTest` 14, `PostgresRollbackFailureTest` 3, which fakes JDBC) and readiness (`PostgresReadinessTest` 6, `ReadinessHttpTest` 7, `ReadinessPostgresHttpTest` 2) | 32 |
| Database least privilege (`PostgresLeastPrivilegeTest`) | 8 |
| HTTP integration with real tokens (`WaitlistHttpApiTest` 52, `RequestIdAccessLogHttpTest` 13, `TelemetryHttpTest` 9, `PagingParametersTest` 33), every exchange contract-validated | 107 |
| Contract (`ContractCoverageTest`) | 9 |
| Logging (`JsonLogFormatterTest` 13, `JsonLoggingTest` 4, `RequestContextTest` 4, `RequestIdsTest` 4, `JsonLogFormatterTraceTest` 3) and promotion logging (`InMemoryPromotionLogTest` 4) | 32 |
| Observability (`TelemetryTest` 15, `SecuredWaitlistServiceTracingTest` 7) | 22 |
| Architecture (`ArchitectureTest`, 14 ArchUnit tests) | 14 |
| HTTP unit (`HttpStatusMapperTest` 12, `JsonTest` 20, `PathDecodeTest` 7, `AppConfigTest` 23) | 62 |
| Model records (27) and demo CLI (1) | 28 |
| Security (`JwtTokenVerifierTest` 152, `DevTokenCliTest` 45, `SecuredWaitlistServiceTest` 34, `LogSanitizerTest` 13, `RoleTest` 11, `AccessPolicyTest` 10, `JwtTokenVerifierJwksFactoryTest` 4) | 269 |
| **Total** | **734** |

- JaCoCo coverage gate at `verify` (T-08): line 93.4% (1,673 of 1,791), branch 92.8% (845 of 911) in the same run. PIT mutation testing is an on-demand profile (threshold 75); CI runs it only in the opt-in `mutation` job.
- The earlier figure of 46 tests was the domain, HTTP and PostgreSQL core; the shared domain suite is unchanged and still passes on both stores. The core was also smoke-tested by hand (including state surviving an API container restart); the authenticated smoke sequence is in the root README.
- Reviews after S1-08: a read-only review of `v0.3.0..master` before release 0.4.0 (no Critical findings; follow-ups merged as the H2-08 follow-up) and an external review of the submission on 2026-12-28 (doc fixes, `updated_at` maintenance and new edge-case tests; [ai-use-log.md](ai-use-log.md) entry 44).

## 13. Forward Roadmap
| Priority | Item | Why |
|---|---|---|
| High | Production identity provider: set `AUTH_JWKS_URL` and the roles claim (owner action O1); decide whether `at+jwt` access tokens must be accepted | Local and test use HS256 development tokens only; JWKS mode is unit-tested with an in-memory key source, not against a real provider |
| High | Re-promotion trigger when a skipped learner regains eligibility while a seat is open | Closes the documented passive re-qualification gap |
| Medium | Multiple offerings (`/v1/offerings/{id}/...`) | Schema already keys by `offering_id` |
| Medium | Outbox table + notifications on promotion | At-least-once delivery without dual writes |
| Medium | Lock-wait and promotion-latency metrics (counts, request latency and pool metrics are done, H2-03) | Operability |
| Low | Status read takes the exclusive offering row lock on PostgreSQL; consider a single-statement read or `FOR SHARE` | Status polling queues with writers (S1-10) |
| Low | Indexed waitlist position | O(W) position lookups (paginated reads are done, H2-01) |

## 14. Architecture Delta Summary
| Stage | Change | Effect |
|---|---|---|
| 1 | In-memory service, `ReentrantLock`, `LinkedHashSet` state | Correct single-JVM behavior, shared test suite |
| 2 | Hardening: directory failure during promotion skipped, logging, javadoc | A freed seat is never lost to a lookup failure |
| 3 | HTTP adapter + OpenAPI contract + contract test | Service exposed; contract published and enforced |
| 4 | PostgreSQL implementation behind the same interface; abstract suite reused | Persistence and multi-node-safe concurrency with proven parity |
| 5 | Docker image, Compose stack, isolated test database | One-command run and test |
| 6 | Authentication and authorization (S1-01 to S1-07): `Role`, `Permission`, `Principal`, `AccessPolicy`, `JwtTokenVerifier`, `SecuredWaitlistService`, RFC 9457 errors, bearer security in the contract, `DevTokenCli`, `AUTH_*` in Compose | Every route except health and the contract needs a verified token; breaking change for clients that send none |
| 7 | Test layers and CI (T-01 to T-07, CI): JaCoCo report, unit gaps, contract validation of every HTTP exchange, property tests on both stores, PostgreSQL integration suite, ArchUnit rules; CI, release, CodeQL and Dependabot workflows | The suite grew from 46 to the figure in section 12; at this stage coverage was reported only (the gate came in stage 8) |
| 8 | After `submission-v1`: JaCoCo gate and PIT (T-08), performance figures (T-09), Flyway migrations (H2-04), learner self-status (S1-10), idempotency keys (H2-07), database least privilege (H2-08), stricter learner ids (O6) | Coverage is gated at `verify`; release 0.4.0 |

Behavioral difference between implementations: if the learner store fails while evaluating one waitlisted candidate, the in-memory service skips that candidate; the PostgreSQL service aborts the entire drop (rolled back), because a failed statement poisons the transaction. Either way no seat is lost and no partial state is written.

## 15. ER Diagram (Entity Relationship)
```mermaid
erDiagram
  OFFERINGS ||--o{ REGISTRATIONS : has
  LEARNERS ||..o{ REGISTRATIONS : "referenced by id, no FK"
  IDEMPOTENCY_KEYS {
    text offering_id PK
    text scope_hash PK "SHA-256 of subject, operation, learnerId, key"
    text request_hash
    smallint status
    text body
    timestamptz created_at "replayed for 24 h"
    timestamptz updated_at
  }
  OFFERINGS {
    text offering_id PK
    int capacity "CHECK >= 1"
    text_array prerequisites
    timestamptz created_at
    timestamptz updated_at "rows are never updated"
  }
  LEARNERS {
    text learner_id PK
    text_array completed_courses
    timestamptz created_at
    timestamptz updated_at "set on every UPDATE"
  }
  REGISTRATIONS {
    text offering_id PK
    text learner_id PK
    text state "ENROLLED or WAITLISTED"
    bigint queue_seq "waitlist order"
    bigint enrolled_seq "NOT NULL iff ENROLLED"
    timestamptz created_at
    timestamptz updated_at "set on every UPDATE"
  }
```
`registrations.learner_id` deliberately has no foreign key to `learners`: removing a learner while they are waitlisted must not fail or cascade; promotion treats the missing learner as ineligible.

## 16. UML: Key Class Relationships
```mermaid
classDiagram
  class CourseOfferingService {
    <<interface>>
    +enroll(String) EnrollResult
    +drop(String) DropResult
    +getSnapshot() OfferingSnapshot
    +getWaitlistPage(long, int) WaitlistPage
    +getSummary() OfferingSummary
    +statusOf(String) RegistrationStatus
  }
  class IdempotentOfferingService {
    <<interface>>
    +enroll(String, IdempotencyContext, Function) IdempotentOutcome
    +drop(String, IdempotencyContext, Function) IdempotentOutcome
  }
  class StoreReadiness {
    <<interface>>
    +isReady() boolean
  }
  class LearnerDirectory {
    <<interface>>
    +findLearner(String) Optional~Learner~
  }
  class LearnerRegistry {
    <<interface>>
    +registerLearner(String, Set) Learner
    +updateCompletedCourses(String, Set) Learner
    +removeLearner(String) boolean
  }
  LearnerRegistry --|> LearnerDirectory
  CourseOfferingService <|-- IdempotentOfferingService
  IdempotentOfferingService <|.. InMemoryCourseOfferingService
  IdempotentOfferingService <|.. PostgresCourseOfferingService
  StoreReadiness <|.. InMemoryCourseOfferingService
  StoreReadiness <|.. PostgresCourseOfferingService
  LearnerRegistry <|.. InMemoryLearnerDirectory
  LearnerRegistry <|.. PostgresLearnerDirectory
  InMemoryCourseOfferingService --> LearnerDirectory : live eligibility
  PostgresCourseOfferingService --> PostgresLearnerDirectory : same-connection reads
  PostgresCourseOfferingService --> OfferingConfig
  InMemoryCourseOfferingService --> OfferingConfig
  class SecuredWaitlistService {
    +snapshot(Principal) OfferingSnapshot
    +waitlistPage(Principal, long, int) WaitlistPage
    +summary(Principal) OfferingSummary
    +status(Principal, String) RegistrationStatus
    +enroll(Principal, String) EnrollResult
    +drop(Principal, String) DropResult
    +enroll(Principal, String, List, String, Function) IdempotentOutcome
    +drop(Principal, String, List, String, Function) IdempotentOutcome
    +putLearner(Principal, String, Set) Learner
  }
  class TokenVerifier {
    <<interface>>
    +verify(String) Principal
  }
  class AccessPolicy {
    +permissionsOf(Principal) Set
    +canViewOffering(Principal) boolean
    +canActOnEnrollment(Principal, String) boolean
    +missingEnrollmentPermission(Principal, String) Permission
    +canManageLearners(Principal) boolean
  }
  TokenVerifier <|.. JwtTokenVerifier
  WaitlistHttpServer --> TokenVerifier
  WaitlistHttpServer --> SecuredWaitlistService
  SecuredWaitlistService --> AccessPolicy : every call
  SecuredWaitlistService --> CourseOfferingService
  SecuredWaitlistService ..> IdempotentOfferingService : keyed enroll and drop
  SecuredWaitlistService --> LearnerRegistry
  WaitlistHttpServer ..> HttpStatusMapper
  WaitlistHttpServer ..> Json
  WaitlistApiApplication ..> Database
  WaitlistApiApplication --> WaitlistHttpServer
```

## 17. Registration Lifecycle: State Machine
```mermaid
stateDiagram-v2
  [*] --> NOT_PRESENT
  NOT_PRESENT --> ENROLLED : enroll (eligible, seat free)
  NOT_PRESENT --> WAITLISTED : enroll (eligible, full)
  NOT_PRESENT --> NOT_PRESENT : enroll rejected
  WAITLISTED --> ENROLLED : promoted when an enrolled learner drops (if live-eligible)
  WAITLISTED --> WAITLISTED : skipped while ineligible, or repeat enroll
  WAITLISTED --> NOT_PRESENT : drop (REMOVED_FROM_WAITLIST)
  ENROLLED --> NOT_PRESENT : drop (may promote another learner)
  ENROLLED --> ENROLLED : repeat enroll (ALREADY_ENROLLED)
```
Every transition that is not a success leaves state unchanged (failure atomicity).

## 18. Design Patterns Used
| Pattern | Where | Why |
|---|---|---|
| Ports and adapters | `CourseOfferingService`, `LearnerDirectory` ports; HTTP and storage adapters | Swap transport and storage without touching behavior |
| Result object | `EnrollResult`, `DropResult` with status enums | Domain outcomes are data, not exceptions |
| Immutable value objects | Java records with compact-constructor validation | Thread safety, no aliasing |
| Abstract test suite | `CourseOfferingServiceTest` + per-implementation subclasses | Behavioral parity proven, not assumed |
| Critical section / pessimistic lock | `ReentrantLock`; `SELECT ... FOR UPDATE` | Atomic check-then-act per offering |
| Unit of work | `inTransaction` in the Postgres service | Commit/rollback boundary per operation |
| Fail-fast configuration | Offering definition check and auth configuration check on startup | Prevents silent invariant drift and an API running without working authentication |
| Application service (guard) | `SecuredWaitlistService` around the domain services | Policy enforced once, outside the verified core and outside the HTTP adapter |
| Default deny, central policy | `AccessPolicy` (one grant table) behind `SecuredWaitlistService`; public routes only via an explicit allow-list | A new route is protected unless it is deliberately made public |
| Versioned migration | Flyway (V1 baseline, V2 audit columns, V3 idempotency keys, `baselineVersion` 0 for pre-Flyway databases) under an advisory lock | Schema history is recorded; safe concurrent starts |

Deliberately not used: strategy/policy engine, observer/event bus, singleton, ORM, dependency-injection framework.

## 19. Key API Endpoints
Every route except the three public ones needs `Authorization: Bearer <token>`. Roles come from the verified token; a principal's permissions are the union over its roles (security-design 5.2, 5.4).

| Method and path | Purpose | Who may call | Success | Key errors |
|---|---|---|---|---|
| `GET /v1/offering/enrollments/{learnerId}` | Own status: `ENROLLED`, `WAITLISTED` with position, or `NOT_PRESENT` (S1-10) | LEARNER (own id only), REGISTRAR, ADMIN | 200 | 400, 401, 403 |
| `PUT /v1/offering/enrollments/{learnerId}` | Enroll or join waitlist | LEARNER (own id only), REGISTRAR, ADMIN | 201 / 202 | 400, 401, 403, 404, 409, 422 (`Idempotency-Key` optional) |
| `DELETE /v1/offering/enrollments/{learnerId}` | Drop (promotes) or leave waitlist | LEARNER (own id only), REGISTRAR, ADMIN | 200 | 400, 401, 403, 404, 422 (`Idempotency-Key` optional) |
| `GET /v1/offering` | Snapshot (lists other learners' ids; both lists deprecated) | REGISTRAR, ADMIN | 200 | 401, 403 |
| `GET /v1/offering/waitlist?after=&limit=` | Keyset-paged waitlist ids in FIFO order, `nextAfter` cursor; limit 1 to 100, default 50 (H2-01) | REGISTRAR, ADMIN | 200 | 400, 401, 403 |
| `GET /v1/offering/summary` | Counts only: capacity, enrolled, waitlisted, available seats (H2-01) | REGISTRAR, ADMIN | 200 | 401, 403 |
| `PUT /v1/learners/{learnerId}?completedCourses=A,B` | Register/replace a learner (setup/test support) | ADMIN | 200 | 400, 401, 403 |
| `POST /v1/offering/promotions` | Give open seats to eligible waitlisted learners in queue order; skip-and-retain | REGISTRAR, ADMIN | 200 | 401, 403 |
| `PUT /v1/offering/capacity?capacity=N` | Change the capacity; an increase fills the new seats, a decrease below the enrolled count is refused | ADMIN | 200 | 400, 401, 403, 409 |
| `GET /v1/health` | Liveness (static `{"status":"UP"}`) | public | 200 | |
| `GET /v1/health/ready` | Readiness: 200 `{"status":"READY"}` when the store answers `SELECT 1` within 2 s, else 503 problem+json with fixed text | public | 200, 503 | |
| `GET /v1/openapi.yaml` | Published contract | public | 200 | |

A learner acting on another learner's id gets 403 (ownership is an exact, case-sensitive comparison of the decoded path segment with the token `sub`). Domain outcomes keep their codes for authorized callers: an admin sending a blank or padded id gets the domain 400 `INVALID_REQUEST`, a learner gets 403 first. Unknown paths are 404 for everyone; `POST` to a protected path is 401 without a token and 405 with one.

Quick start (the full token flow, with the `mint` helper, is in the root [README.md](../README.md)):
```bash
cp .env.example .env            # set POSTGRES_PASSWORD, DB_APP_PASSWORD, DB_MIGRATOR_PASSWORD and a random AUTH_HMAC_SECRET (openssl rand -base64 48)
docker compose up -d --build
curl localhost:8080/v1/health                                   # public
# mint dev tokens with DevTokenCli (README), then:
curl -X PUT "localhost:8080/v1/learners/ada?completedCourses=CS101" -H "Authorization: Bearer $ADMIN"
curl -X PUT localhost:8080/v1/offering/enrollments/ada          -H "Authorization: Bearer $ADA"   # subject ada, role LEARNER
curl localhost:8080/v1/offering                                 -H "Authorization: Bearer $REGISTRAR"
```

## 20. Cross-Cutting Concerns
| Concern | Approach |
|---|---|
| Concurrency | In-memory: one `ReentrantLock` around every public operation. PostgreSQL: one transaction per operation with `FOR UPDATE` on the offering row (serializes writers per offering across nodes); uniqueness backed by the primary key. Tests: start-latch races (20 threads for 5 seats; mixed enroll/drop) assert invariants |
| Transactions | Commit on any domain outcome; roll back on any exception; no partial state |
| Validation | IDs checked before any lock or database access; records validate on construction; HTTP path segments percent-decoded (`+` kept literal) |
| Error handling | Domain failures are statuses in result bodies. Every non-domain error (401, 403, 404, 405, learner-input 400, 500) is RFC 9457 `application/problem+json` with fixed detail text: no reason, stack trace, token or secret in a response. An unexpected exception becomes a 500 and only its class name is logged; request body reads bounded to 8 KB |
| Security | **Authentication:** OAuth2 bearer JWTs verified locally (Nimbus). HMAC mode (HS256, secret of at least 32 bytes) is for development and tests; JWKS mode (RS256 or ES256, https URL only) is the production mode. Exact `iss`, `aud`, `exp`, `iat` and `sub`; 60 s skew; one `Authorization` header only; tokens over 16 KB rejected unparsed; no "auth off" mode. **Authorization:** `AccessPolicy` is the only grant table; `SecuredWaitlistService` enforces it before every domain call (default deny; public allow-list is exactly `GET /v1/health`, `GET /v1/health/ready` and `GET /v1/openapi.yaml`); identity is the token `sub` only. **Logging:** one sanitized decision line per call (subject, operation, target, outcome); never the token, header, secret or claims. **Deployment:** non-root (uid 10001); binds loopback unless `BIND_ADDRESS` is set (the image sets `0.0.0.0` for the container); credentials only via environment, `.env` git-ignored, Compose refuses to start without `POSTGRES_PASSWORD`, `DB_APP_PASSWORD`, `DB_MIGRATOR_PASSWORD` and the `AUTH_*` variables. **Gaps:** plain HTTP (TLS terminates at the ingress, security-design SD10); no rate limiting, token revocation or machine clients; development tokens only until a production identity provider is chosen (O1); zero-width and look-alike characters are accepted in learner ids (O6 rejects control characters only); the JDK server answers a malformed URI such as `%zz` with its own HTML 400 before the application runs (accepted, security-design 5.5) |
| Observability | Structured logs (H2-05): one JSON object per line on standard output (`time`, `level`, `logger`, `message`, `requestId`, `subject` when known; exceptions as class name only), written by a lock-based `java.util.logging` handler in the `logging` package, which `System.Logger` and, through `slf4j-jdk14`, HikariCP and the driver all feed. `X-Request-Id`: one inbound header matching `[A-Za-z0-9._-]{1,64}` is kept, anything else is replaced by a UUID; it is on every response the handler writes (the JDK server's own plain-HTML 400 is the one exception) and on every log line of the request. One access line per request (method, route template, status, duration; DEBUG for 2xx on the health routes). Access decisions are logged by `SecuredWaitlistService` as before. `/v1/health` is liveness, `/v1/health/ready` readiness. A request id is a correlation aid chosen by the caller, never an identity or a trust signal. Telemetry (H2-03): the OpenTelemetry Java agent (pinned, checksum-verified) is attached only when `OTEL_EXPORTER_OTLP_ENDPOINT` is set and ships logs, metrics and traces over OTLP; the application adds one SERVER span per request and one span per secured operation, counters for enroll, drop, promotion and skipped learners, and a duration histogram by route template, through the OpenTelemetry API wrapped in `observability.Telemetry`. The agent's own JDK HTTP server instrumentation is disabled because it records raw paths, queries and the user agent. No learner id, subject, token or raw path is used as an attribute or label; JSON log lines carry `trace_id` and `span_id`. OTLP log bodies repeat the sanitized decision lines. |
| Configuration | Environment variables only (see `WaitlistApiApplication` javadoc), validated at startup with messages that name the variable and never the value. Auth: `AUTH_ISSUER`, `AUTH_AUDIENCE` (required), exactly one of `AUTH_JWKS_URL` or `AUTH_HMAC_SECRET`, optional `AUTH_ROLES_CLAIM` (claim name or JSON Pointer, default `roles`). Compose requires the `AUTH_*` variables for every command, including the test profile |
| Performance | Operations are O(P) typically; promotion scans the waitlist (O(W) worst case); pool size via `DB_POOL_SIZE`. A hot single offering serializes on its lock by design |
| Packaging | Multi-stage Dockerfile, shaded jar with `ServicesResourceTransformer` (JDBC driver registration), JRE-only runtime image, `-XX:MaxRAMPercentage=75` |
| Testing | One abstract behavioral suite x two implementations, model-based property tests (jqwik) on both stores, PostgreSQL integration tests, security unit tests, HTTP tests with real signed tokens in which every exchange is validated against `openapi.yaml`, ArchUnit architecture rules, an end-to-end suite on the built image (T-07), JaCoCo coverage gate, on-demand PIT mutation profile, Testcontainers or the Compose test profile for the database. See [test-strategy.md](test-strategy.md). CI runs the suite on every PR ([cicd.md](cicd.md)) |
| AI governance | Every AI-assisted step recorded in `ai-use-log.md` with accept/edit/reject and verification evidence |

## 21. Guidance Per Role
| Role | Start here | Rules of thumb |
|---|---|---|
| Developer | `service` / `persistence` classes and the abstract test | Add a shared test first; it must pass on both implementations. Never put policy in the HTTP layer |
| API consumer | `/v1/openapi.yaml` | Send a bearer token; read the body `status`, not only the HTTP code; 409/404/422 are expected outcomes; 401 means no valid token, 403 means a valid token without the right role or target |
| Reviewer | `design-spec.md` section 10 and section 20 here | Check lock/transaction scope, failure atomicity, spec-to-code agreement |
| Operator | `docker-compose.yml`, README | Set `POSTGRES_PASSWORD`, `DB_APP_PASSWORD`, `DB_MIGRATOR_PASSWORD` and the `AUTH_*` variables (a random `AUTH_HMAC_SECRET` for development; `AUTH_JWKS_URL` in production, never both); the offering definition cannot be changed by editing env vars alone (startup check) |
| Tester | `docker compose --profile test run --rm tests` | Needs `.env` with `POSTGRES_PASSWORD`, `DB_APP_PASSWORD`, `DB_MIGRATOR_PASSWORD` and the `AUTH_*` variables; uses a throwaway database; never point `TEST_DATABASE_URL` at real data (tests TRUNCATE); a skipped PostgreSQL test counts as a failure |
| Product owner | Sections 5, 7, 13 | Policy is fixed by design; changes are roadmap items |

## 22. Status-at-a-Glance
| Area | Status | Evidence |
|---|---|---|
| Domain behavior (F1-F7) | Done | Shared suite passes on both implementations (43 in-memory, 41 PostgreSQL tests) and as 10 property runs against a reference model |
| HTTP API and contract (F8) | Done | 52 HTTP API tests and 9 contract tests; every exchange validated against `openapi.yaml`; `ContractCoverageTest` produces every documented response |
| PostgreSQL (F9) | Done | 40 shared tests plus 14 persistence tests against postgres:16 (restart, drift, migration, two-instance bursts, outage, backstop) |
| Docker (F10) | Done | Image builds (`docker compose build api`); compose stack and containerized tests green; CI builds the image and smoke-tests it |
| Authentication / RBAC (F12) | Done (S1-01 to S1-09) | 269 security unit tests, HTTP tests for every role, ordering and path-segment case. Open: production identity provider (O1). S1-08 review: no Critical findings, fixes merged |
| Learner self-status (S1-10) | Done | Owner action O2 approved 2026-12-25 |
| Idempotency keys on enroll and drop | Done (H2-07) | 34 tests on both stores and over HTTP; a gateway rate limit is required before production (O5) |
| Database least privilege | Done (H2-08) | `PostgresLeastPrivilegeTest`, 6 tests |
| Learner id rule | Done (O6) | Shared, PostgreSQL and HTTP tests |
| Architecture rules | Done (T-06) | 14 architecture tests (layering, logging and observability rules) |
| Paginated waitlist and summary | Done (H2-01) | Keyset on `queue_seq` (PostgreSQL), stable join numbers (in-memory) |
| End-to-end suite on the built image | Done (T-07) | `scripts/e2e.sh`: two API containers, one database, a restart; 13 tests |
| Coverage and mutation gates | Done (T-08) | JaCoCo gate at `verify`; PIT profile on demand |
| Code review / simplify passes | Partly done | Reviewer agent on the careful S1 and T tasks; no `/simplify` pass yet |
| OTLP logs, metrics and traces | Done (H2-03) | OpenTelemetry Java agent plus API, off unless `OTEL_EXPORTER_OTLP_ENDPOINT` is set |
| Migration tooling (Flyway) | Done | H2-04: fresh, pre-Flyway and concurrent-start migration tests |
| Notifications | Not started | Roadmap (H2) |

## 23. Change Record
| Date | Change |
|---|---|
| 2026-12-31 | Seat refill (`POST /v1/offering/promotions`), capacity change (`PUT /v1/offering/capacity`, new permission `OFFERING_MANAGE`), stored capacity wins over `CAPACITY`, one jar entry point with `dev` and `shell`: 772 tests, line 93.2%, branch 91.3% (local JDK 21 and PostgreSQL 16) |
| 2026-12-25 | Synced after H2-07, H2-08, O6, T-08c, the Jackson 3 pin and the CI mutation job: 708 tests, line 93.5%, branch 92.5% (`master` after PR #57). Docs only |
| 2026-12-28 | External review fixes: stale S1/T status text, public allow-list in section 20, Idempotency-Key check order, audit columns in the ER diagram, current interfaces in the UML diagram, stage 8 in section 14; 734 tests, line 93.4%, branch 92.8% |
| 2026-12-25 | Synced after S1-10, H2-04, T-08 and T-09: 647 tests, line 92.8%, branch 92.7% (`master` after PR #54) | Docs only |
| 2026-12-13 | Final submission sync: 623 tests, line 91.9%, branch 92.6%; H2-01, H2-03, H2-05 and T-07 recorded; only T-08 and T-09 remain unbuilt | Docs only |
| 2026-12-13 | Submission refresh (SUB-01): test figures from a real run (464 tests, line 90.8%, branch 92.2%), T-06 ArchUnit rules and H2-02 readiness recorded, unbuilt items (T-07, T-08, H2-01) listed as not done. | Docs only |
| 2026-12-12 | Synced with the implemented authentication and authorization layer (S1-01 to S1-07) and test layers T-01 to T-05: scope, components, flows, contracts, endpoints with roles, cross-cutting concerns, status and test counts (411 tests, from a real run) |
| 2026-12-12 | Added security design (RBAC + ownership) and the implementation handbook; docs only |
| 2026-12-12 | Linked the production-grade target architecture (docs only; no code change) |
| 2026-12-12 | Initial architecture document covering the in-memory core, HTTP/OpenAPI layer, PostgreSQL layer, and Docker packaging |
