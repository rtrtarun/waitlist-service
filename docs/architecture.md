# Architecture Document: Course Offering Waitlist Service

Status: implemented and verified (46 automated tests passing in Docker, including 20 against PostgreSQL; container smoke-tested).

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

Out of scope: course catalog, multiple offerings or terms, payments, token issuing/login, frontend, notifications, configurable policy engines. Authentication and authorization (bearer JWT, RBAC + ownership) are designed in [security-design.md](security-design.md) and scheduled as tasks S1-01 to S1-09.

## 2. Source Documents and References
| Document | Role |
|---|---|
| [01-problem-statement.md](01-problem-statement.md) | The assessment requirements and acceptance criteria |
| [02-understanding-guide.md](02-understanding-guide.md) | Interpretation, policy decisions, test checklist |
| [04-architecture-contract.md](04-architecture-contract.md) | The fixed Java contract (types, evaluation order, invariants) |
| [design-spec.md](design-spec.md) | Proportionate design specification and test traceability |
| `src/main/resources/openapi/openapi.yaml` | Published HTTP contract (served at `GET /v1/openapi.yaml`) |
| `src/main/resources/db/schema.sql` | Published database schema |
| [ai-use-log.md](ai-use-log.md) | AI prompt/use record and verification evidence |
| [security-design.md](security-design.md) | Authentication and authorization design (RBAC + ownership), error contract, test plan |
| [implementation/README.md](implementation/README.md) | Task backlog (S1, H2), rules, brief template, progress |
| [production-architecture.md](production-architecture.md) | Target production-grade architecture (Spring Boot checklist mapped to current state, gaps, migration path) |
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
| F11 | Learner registration endpoint (setup/test support) | support | Done (unauthenticated) |

## 6. Feature Architecture
```text
F1-F7  domain behavior      -> CourseOfferingService (api) -> two implementations
F8     HTTP exposure         -> WaitlistHttpServer -> maps results to HTTP via HttpStatusMapper
F9     persistence           -> PostgresCourseOfferingService + PostgresLearnerDirectory + Database
F10    packaging             -> Dockerfile (multi-stage), docker-compose.yml (db, api, test profile)
F11    learner setup         -> LearnerRegistry (api) -> InMemory / Postgres learner stores
```
Rule: business behavior lives only in the two service implementations. The HTTP layer parses and maps; the store classes persist; nothing else decides eligibility, capacity or order.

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
6. IDs must be non-blank and equal to their own `strip()`.

## 8. System Architecture
```text
   HTTP client --> :8080
        |
        v
 +--------------------------------------------+
 | api container (eclipse-temurin:21-jre)     |
 |  WaitlistApiApplication (env config)       |
 |  WaitlistHttpServer  (/v1 routes, JSON)    |
 |     |  maps via HttpStatusMapper           |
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
Layers: **adapter** (HTTP) -> **port** (`CourseOfferingService`, `LearnerRegistry`) -> **implementations** (in-memory, PostgreSQL). Dependencies point inward; the `model` package has no dependencies.

Runtime selection: `DATABASE_URL` set -> PostgreSQL; unset -> in-memory.

## 9. Component Inventory
| Component | Package | Responsibility |
|---|---|---|
| `CourseOfferingService` | api | enroll / drop / snapshot contract; thread-safe; no throws for domain failures |
| `LearnerDirectory` | api | Read-only live learner lookup |
| `LearnerRegistry` | api | Directory plus register/update/remove (setup and test support) |
| `EnrollStatus`, `DropStatus` | model | Exhaustive outcome enums |
| `Learner`, `OfferingConfig` | model | Validated immutable records |
| `EnrollResult`, `DropResult`, `OfferingSnapshot` | model | Immutable results with defensive copies |
| `InMemoryCourseOfferingService` | service | Reference implementation; `SequencedSet` state under one `ReentrantLock`; tolerates per-candidate directory failures |
| `InMemoryLearnerDirectory` | service | `ConcurrentHashMap` learner store |
| `PostgresCourseOfferingService` | persistence | One transaction per operation, `FOR UPDATE` on the offering row, single `registrations` table |
| `PostgresLearnerDirectory` | persistence | JDBC learner store; reads on the caller's connection inside offering transactions |
| `Database` | persistence | HikariCP pool; idempotent migration under an advisory lock |
| `OfferingStoreException` | persistence | Unexpected persistence failure (transaction already rolled back) |
| `WaitlistHttpServer` | http | Routing, parameter decoding, error mapping, contract serving |
| `HttpStatusMapper` | http | Domain status -> HTTP status (checked against the OpenAPI file by a test) |
| `Json` | http | Minimal writer for the fixed response shapes |
| `WaitlistApiApplication` | http | Wiring from environment variables; graceful shutdown |
| `WaitlistDemoCli` | cli | Console demo; no logic |
| `Dockerfile`, `docker-compose.yml` | root | Image build, runtime stack, containerized tests |

## 10. End-to-End Flows
### 10.1 Enroll (`PUT /v1/offering/enrollments/{learnerId}`)
```mermaid
sequenceDiagram
  participant C as Client
  participant H as WaitlistHttpServer
  participant S as PostgresCourseOfferingService
  participant DB as PostgreSQL
  C->>H: PUT /v1/offering/enrollments/s3
  H->>S: enroll("s3")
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
  H-->>C: 201 / 202 / 409 / 422 / 404 / 400 + JSON body
```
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

### 10.3 Startup
Read environment -> create pool -> `Database.migrate` (advisory-locked, idempotent) -> create service (insert/verify offering row) -> start HTTP server -> register shutdown hook (stop server, close pool).

## 11. The Data Contracts
| Contract | Location | Guarantee |
|---|---|---|
| HTTP | `openapi.yaml` (OpenAPI 3.0.3), served at `/v1/openapi.yaml` | Routes, statuses, schemas. A test asserts every route, every enum value and every mapped HTTP status appears in the file |
| Database | `db/schema.sql` | `PRIMARY KEY (offering_id, learner_id)` (uniqueness and disjointness); `CHECK state IN (...)`; `CHECK (state='ENROLLED') = (enrolled_seq IS NOT NULL)`; `capacity >= 1` |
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
| any | unexpected failure | 500 (`{"error":{"code","message"}}`) |
| any | wrong method / unknown path | 405 (with `Allow`) / 404 |

Ordering columns: `queue_seq` (assigned on join, never changes: waitlist order) and `enrolled_seq` (assigned when a seat is taken: enrolled order), both from the sequence `registration_seq`. Re-enrolling after a drop deletes the old row and inserts a new one, so the learner gets a fresh `queue_seq` (tail).

## 12. What Has Been Delivered
- Domain model, two service implementations, HTTP adapter, PostgreSQL layer, migration, Docker image and Compose stack.
- 46 automated tests: a shared abstract behavioral suite (20 tests) executed against the in-memory service (plus 1 implementation-specific test, 21 total) and against PostgreSQL (20), plus 5 HTTP/contract tests. Includes start-latch concurrency tests (20 threads racing for 5 seats; a mixed enroll/drop wave).
- Verified by running `docker compose --profile test run --rm tests` (BUILD SUCCESS, 0 failures, 0 skipped) and by a manual smoke test of the running stack, including state surviving an API container restart.
- Not yet done: `/code-review` and `/simplify` passes, a database-aware readiness check, authentication.

## 13. Forward Roadmap
| Priority | Item | Why |
|---|---|---|
| High | Authentication/authorization (designed: security-design.md, tasks S1) | The API is currently open |
| High | Re-promotion trigger when a skipped learner regains eligibility while a seat is open | Closes the documented passive re-qualification gap |
| Medium | Multiple offerings (`/v1/offerings/{id}/...`) | Schema already keys by `offering_id` |
| Medium | Outbox table + notifications on promotion | At-least-once delivery without dual writes |
| Medium | Readiness probe that checks the database; metrics (counts, lock wait, promotion latency) | Operability |
| Low | Versioned migrations (Flyway/Liquibase) | Current script is create-if-not-exists only |
| Low | Indexed waitlist position / paginated waitlist reads | O(W) position lookups |

## 14. Architecture Delta Summary
| Stage | Change | Effect |
|---|---|---|
| 1 | In-memory service, `ReentrantLock`, `LinkedHashSet` state | Correct single-JVM behavior, shared test suite |
| 2 | Hardening: directory failure during promotion skipped, logging, javadoc | A freed seat is never lost to a lookup failure |
| 3 | HTTP adapter + OpenAPI contract + contract test | Service exposed; contract published and enforced |
| 4 | PostgreSQL implementation behind the same interface; abstract suite reused | Persistence and multi-node-safe concurrency with proven parity |
| 5 | Docker image, Compose stack, isolated test database | One-command run and test |

Behavioral difference between implementations: if the learner store fails while evaluating one waitlisted candidate, the in-memory service skips that candidate; the PostgreSQL service aborts the entire drop (rolled back), because a failed statement poisons the transaction. Either way no seat is lost and no partial state is written.

## 15. ER Diagram (Entity Relationship)
```mermaid
erDiagram
  OFFERINGS ||--o{ REGISTRATIONS : has
  LEARNERS ||..o{ REGISTRATIONS : "referenced by id, no FK"
  OFFERINGS {
    text offering_id PK
    int capacity "CHECK >= 1"
    text_array prerequisites
  }
  LEARNERS {
    text learner_id PK
    text_array completed_courses
  }
  REGISTRATIONS {
    text offering_id PK
    text learner_id PK
    text state "ENROLLED or WAITLISTED"
    bigint queue_seq "waitlist order"
    bigint enrolled_seq "NOT NULL iff ENROLLED"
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
  CourseOfferingService <|.. InMemoryCourseOfferingService
  CourseOfferingService <|.. PostgresCourseOfferingService
  LearnerRegistry <|.. InMemoryLearnerDirectory
  LearnerRegistry <|.. PostgresLearnerDirectory
  InMemoryCourseOfferingService --> LearnerDirectory : live eligibility
  PostgresCourseOfferingService --> PostgresLearnerDirectory : same-connection reads
  PostgresCourseOfferingService --> OfferingConfig
  InMemoryCourseOfferingService --> OfferingConfig
  WaitlistHttpServer --> CourseOfferingService
  WaitlistHttpServer --> LearnerRegistry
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
| Fail-fast configuration | Offering definition check on startup | Prevents silent invariant drift |
| Idempotent migration | `schema.sql` under an advisory lock | Safe concurrent starts |

Deliberately not used: strategy/policy engine, observer/event bus, singleton, ORM, dependency-injection framework.

## 19. Key API Endpoints
| Method and path | Purpose | Success | Key errors |
|---|---|---|---|
| `PUT /v1/offering/enrollments/{learnerId}` | Enroll or join waitlist | 201 / 202 | 400, 404, 409, 422 |
| `DELETE /v1/offering/enrollments/{learnerId}` | Drop (promotes) or leave waitlist | 200 | 400, 404 |
| `GET /v1/offering` | Snapshot | 200 | |
| `PUT /v1/learners/{learnerId}?completedCourses=A,B` | Register/replace a learner (setup/test support) | 200 | 400 |
| `GET /v1/health` | Liveness | 200 | |
| `GET /v1/openapi.yaml` | Published contract | 200 | |

Quick start:
```bash
cp .env.example .env            # set POSTGRES_PASSWORD
docker compose up -d --build
curl -X PUT "localhost:8080/v1/learners/a?completedCourses=CS101"
curl -X PUT localhost:8080/v1/offering/enrollments/a
curl localhost:8080/v1/offering
```

## 20. Cross-Cutting Concerns
| Concern | Approach |
|---|---|
| Concurrency | In-memory: one `ReentrantLock` around every public operation. PostgreSQL: one transaction per operation with `FOR UPDATE` on the offering row (serializes writers per offering across nodes); uniqueness backed by the primary key. Tests: start-latch races (20 threads for 5 seats; mixed enroll/drop) assert invariants |
| Transactions | Commit on any domain outcome; roll back on any exception; no partial state |
| Validation | IDs checked before any lock or database access; records validate on construction; HTTP path segments percent-decoded (`+` kept literal) |
| Error handling | Domain failures are statuses; unexpected errors become `500` with a generic body (details only in logs); request body reads bounded to 8 KB |
| Security | Runs as non-root (uid 10001); binds loopback unless `BIND_ADDRESS` is set (the image sets `0.0.0.0` for the container); credentials only via environment, never logged, `.env` git-ignored, Compose refuses to start without `POSTGRES_PASSWORD`. **Gaps:** no authentication; `PUT /v1/learners` is open; plain HTTP |
| Observability | `System.Logger` (DEBUG on promotion, WARNING on a skipped lookup, ERROR on unhandled request errors); `/v1/health` liveness. No metrics yet |
| Configuration | Environment variables only (see `WaitlistApiApplication` javadoc) |
| Performance | Operations are O(P) typically; promotion scans the waitlist (O(W) worst case); pool size via `DB_POOL_SIZE`. A hot single offering serializes on its lock by design |
| Packaging | Multi-stage Dockerfile, shaded jar with `ServicesResourceTransformer` (JDBC driver registration), JRE-only runtime image, `-XX:MaxRAMPercentage=75` |
| Testing | One abstract behavioral suite x two implementations, HTTP integration tests, OpenAPI-vs-code contract test, containerized test profile with a throwaway database |
| AI governance | Every AI-assisted step recorded in `ai-use-log.md` with accept/edit/reject and verification evidence |

## 21. Guidance Per Role
| Role | Start here | Rules of thumb |
|---|---|---|
| Developer | `service` / `persistence` classes and the abstract test | Add a shared test first; it must pass on both implementations. Never put policy in the HTTP layer |
| API consumer | `/v1/openapi.yaml` | Read the body `status`, not only the HTTP code; 409/404/422 are expected outcomes |
| Reviewer | `design-spec.md` section 10 and section 20 here | Check lock/transaction scope, failure atomicity, spec-to-code agreement |
| Operator | `docker-compose.yml`, README | Set `POSTGRES_PASSWORD`; the offering definition cannot be changed by editing env vars alone (startup check) |
| Tester | `docker compose --profile test run --rm tests` | Uses a throwaway database; never point `TEST_DATABASE_URL` at real data (tests TRUNCATE) |
| Product owner | Sections 5, 7, 13 | Policy is fixed by design; changes are roadmap items |

## 22. Status-at-a-Glance
| Area | Status | Evidence |
|---|---|---|
| Domain behavior (F1-F7) | Done | Shared suite passes on both implementations |
| HTTP API and contract (F8) | Done | 5 HTTP tests incl. contract-vs-code check; manual curl smoke |
| PostgreSQL (F9) | Done | 20 tests against postgres:16; restart persistence verified manually |
| Docker (F10) | Done | Image built; compose stack ran; containerized tests green |
| Authentication / RBAC | Designed, not implemented | security-design.md; tasks S1-01 to S1-09 |
| Code review / simplify passes | Not done | Planned |
| Migration tooling, metrics, notifications | Not started | Roadmap |

## 23. Change Record
| Date | Change |
|---|---|
| 2026-12-12 | Added security design (RBAC + ownership) and the implementation handbook; docs only |
| 2026-12-12 | Linked the production-grade target architecture (docs only; no code change) |
| 2026-12-12 | Initial architecture document covering the in-memory core, HTTP/OpenAPI layer, PostgreSQL layer, and Docker packaging |
