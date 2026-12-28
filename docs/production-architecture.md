# Production-Grade Target Architecture (Java 21 / Spring Boot)

Companion to [architecture.md](architecture.md), which describes what is built and verified today. This document maps the production-grade backend checklist onto the waitlist service: the target design, the current state per item, the gap, and the migration path. Nothing here changes the code; status is stated as of the current repository.

## 1. How to read this document
- **Current** = verified in the repository (734 tests passing in Docker, from a real run, `master` after the external review fixes (2026-12-28); breakdown in architecture.md section 12).
- **Target** = what the checklist asks for, applied to this domain.
- **Gap** = what stands between them. "None" means already satisfied.
- The domain rules (eligibility, FIFO, skip-and-retain, atomic drop+promote) are fixed and carry over unchanged. Only the technology around them changes.

Scope note: the original assessment forbade frameworks and extra infrastructure. The owner has since extended scope to HTTP, PostgreSQL and Docker. Adopting Spring Boot is a further, separate decision; the incremental path in section 8 delivers most checklist value without it.

## 2. Target system view
```text
 Client -> API gateway / ingress (TLS, rate limit, authn)
              |
              v
 +--------------------------------------------------------------+
 | waitlist-service (Spring Boot 3, Java 21, virtual threads)   |
 |                                                              |
 |  web      @RestController /api/v1  (records as DTOs, @Valid) |
 |            @RestControllerAdvice -> RFC 9457 ProblemDetail   |
 |  service  @Transactional  OfferingService  (domain rules)    |
 |            LearnerEligibility (reads read-model, cached)     |
 |  domain   Offering, Registration, policy (pure Java)         |
 |  data     Spring Data JPA / jOOQ repositories                |
 |  events   Transactional Outbox -> Kafka (PromotionOccurred)  |
 |  ops      Actuator liveness/readiness, Micrometer, OTel      |
 +------------------+-------------------+-----------------------+
                    |                   |
          PostgreSQL (Flyway)     Kafka / RabbitMQ (optional)
          HikariCP                Redis or Caffeine (read cache)
```
Layer rule: `web` -> `service` -> `data`; `domain` depends on nothing. Entities never cross the `web` boundary.

## 3. Layer 1: Database and persistence
| Checklist item | Current | Target | Gap / priority |
|---|---|---|---|
| Schema migrations, no `ddl-auto=update` | Flyway (H2-04) at startup: `V1__baseline.sql`, `V2__audit_columns.sql`, an advisory lock kept around Flyway, `baselineOnMigrate` with `baselineVersion` 0 so a pre-Flyway database still runs V1; no auto-DDL. The lock is a session lock, so migrations must connect directly or through a session-mode pooler (not PgBouncer transaction pooling) | Flyway versioned migrations, run as a deploy step or on startup with `validate` for Hibernate | The migration-owner role is done (H2-08); running migrations as a separate deploy step, so that the API never holds that password, is not. Low |
| Connection pooling | HikariCP, configurable size, 10 s connection timeout | Add `maxLifetime`, `idleTimeout`, `leakDetectionThreshold`, pool sized from DB connection budget; expose pool metrics | Add leak detection + metrics. Medium |
| ORM and query optimization | Hand-written JDBC (deliberate: tiny schema, exact locking control) | Spring Data JPA for CRUD; keep native/jOOQ for the promotion scan and `FOR UPDATE`; `FetchType.LAZY`, no N+1 | Optional. The lock-critical queries should stay explicit either way. Low |
| Transactions at service layer | Explicit unit of work (`inTransaction`): lock offering row, work, commit/rollback | `@Transactional` on service methods; `@Transactional(readOnly = true)` for snapshot; keep a pessimistic lock via `@Lock(PESSIMISTIC_WRITE)` or native `FOR UPDATE` | Semantics already match. Medium |
| Indexing and auditing | `idx_registrations_queue (offering_id, state, queue_seq)`; PK `(offering_id, learner_id)` | Add `created_at`, `updated_at`, `created_by`; add `registration_events` audit table (who/when/transition) | Add audit columns and event history. Medium |

Domain-specific persistence rules that must survive the migration: one row per learner per offering (primary key), no FK from registrations to learners (a removed learner must stay skippable), `CHECK (state='ENROLLED') = (enrolled_seq IS NOT NULL)`, ordering by `queue_seq`.

## 4. Layer 2: Application and business logic
| Checklist item | Current | Target | Gap / priority |
|---|---|---|---|
| Separation of concerns | `http` adapter, `service`/`persistence` implementations behind `CourseOfferingService` port; HTTP layer holds no policy | `web` / `service` / `data` packages, policy in `domain` | Mostly there; rename and split the Postgres service into service + repository. Medium |
| DTOs and mapping | Domain results are immutable records, serialized by a small hand-written `Json` class | Request/response records in `web.dto`; MapStruct between domain/entities and DTOs; Jackson serialization | Adopt with the framework. Medium |
| Resilience | No outbound calls today | Needed once learner eligibility comes from a transcript service: Resilience4j circuit breaker, bounded retries, bulkhead, strict timeouts; never call out while holding the offering lock | Required before integrating any external service. High (conditional) |
| Caching | None | Cache learner eligibility read-model (Caffeine, or Redis if multi-node); never cache registration state | Only if lookups become remote. Low |
| Async and eventing | Virtual-thread executor for requests; no events | Transactional Outbox table written in the promotion transaction, relayed to Kafka/RabbitMQ (`PromotionOccurred`, `Dropped`); virtual threads stay enabled (`spring.threads.virtual.enabled=true`) | Add outbox when notifications are needed. Medium |

## 5. Layer 3: API and edge
| Checklist item | Current | Target | Gap / priority |
|---|---|---|---|
| Input validation | Manual: IDs checked in the service before any lock or DB access; records validate in constructors | Bean Validation on request DTOs (`@Valid`, `@NotBlank`, `@Size`, `@Pattern` for no leading/trailing whitespace), with the domain check retained as defense in depth | Add. Medium |
| Error handling | **Done in the current stack** (S1-04): every non-domain error is RFC 9457 `application/problem+json` (`type`, `title`, `status`, `detail`, `code`) with fixed detail text and no stack traces; domain outcomes keep status-in-body | `@RestControllerAdvice` returning the same shape, plus `instance`; keep status-in-body for domain outcomes | Port to the framework only. Low |
| Pagination | **Done (H2-01):** keyset-paged `GET /v1/offering/waitlist` (max 100) and counts-only `GET /v1/offering/summary`; the lists in `GET /v1/offering` are deprecated | `GET /api/v1/offerings/{id}/waitlist?page&size&sort` with an enforced max page size; a counts-only summary endpoint | Real risk for large waitlists. High |
| Versioning and contracts | `/v1/...`; hand-maintained OpenAPI served at `/v1/openapi.yaml`; contract test keeps it honest | Springdoc generates the spec and Swagger UI from controllers; keep the contract test (compare generated vs committed spec in CI) | Adopt with the framework. Medium |
| Rate limiting and idempotency | **Idempotency done (H2-07):** optional `Idempotency-Key` on `PUT` enroll / `DELETE` drop, stored response replayed for 24 h. No rate limit. PostgreSQL has no cap on stored responses, so any authenticated caller can add one row per request for 24 h (the in-memory store is capped by `IDEMPOTENCY_MAX_ENTRIES`) | Rate limit per subject at the gateway (or Bucket4j), which also bounds the `idempotency_keys` table | Owner decision 2026-12-25: no in-app cap; a per-subject rate limit at the gateway/ingress is required before production. Medium |

## 6. Layer 4: Security
| Checklist item | Current | Target | Gap / priority |
|---|---|---|---|
| AuthN/AuthZ | **Done** (S1-01 to S1-07, per [security-design.md](security-design.md)): bearer JWTs verified locally with Nimbus (HS256 for development, RS256 or ES256 from an https JWKS URL for production), no "auth off" mode; RBAC + ownership in `AccessPolicy`, enforced by `SecuredWaitlistService`; `LEARNER` acts only on the token `sub`, `REGISTRAR` on any learner and reads the snapshot, `ADMIN` also manages learners (`PUT /v1/learners/{id}` is ADMIN only) | Spring Security resource server (OAuth2/OIDC JWT) with the same roles; replace the learner endpoint with an upstream identity/transcript source | Remaining: choose the production identity provider and set `AUTH_JWKS_URL` (owner action O1); JWKS mode is unit-tested with an in-memory key source, not against a real provider. Rate limiting and revocation stay at the gateway or provider. Medium |
| Secrets | Env vars only, never logged, `.env` ignored, Compose requires the passwords. Separate database roles (H2-08): `waitlist_migrator` owns the schema and migrates at start-up, the pool uses `waitlist_app` with DML only | Secret manager / Kubernetes secrets / Vault injected at runtime; separate DB roles (migration owner vs app user with DML only; done) | Secret manager; move the migration (and its password) out of the API process. Medium |
| Network and transport | Plain HTTP; no CORS config; parameterized queries everywhere (`PreparedStatement`) | TLS at ingress (or in-app), strict CORS allow-list, security headers, parameterized queries retained | Add TLS and CORS. High |

## 7. Layer 5: Observability and operations
| Checklist item | Current | Target | Gap / priority |
|---|---|---|---|
| Health and metrics | `/v1/health` liveness, `/v1/health/ready` readiness (H2-02), OTLP metrics (H2-03: counts by status, promotions, skipped learners, request duration, pool and JVM metrics) | Actuator `/actuator/health/liveness` and `/readiness` (readiness includes DB), Prometheus metrics: enroll/drop counts by status, promotions, skipped-learner count, lock wait time, pool usage | Add readiness + metrics. High |
| Logging and tracing | JSON logs on standard output with `requestId` (H2-05) and OTLP logs, metrics and traces with `trace_id` and `span_id` (H2-03), both done | JSON logs (Logback + Logstash encoder) with `traceId`/`spanId` and `offeringId`/`learnerId` as fields; Micrometer Tracing + OpenTelemetry | Add. Medium |
| Testing pyramid | JUnit 5; abstract behavioral suite on both implementations; jqwik property tests against a reference model on both stores; PostgreSQL integration tests (restart, drift, migration, two-instance bursts, outage); security unit tests; HTTP tests with every exchange validated against the OpenAPI file; real PostgreSQL via Compose test profile; ArchUnit rules; Testcontainers for the PostgreSQL suite; end-to-end suite on the built image (T-07); JaCoCo coverage gate and an on-demand PIT mutation profile (T-08); CI on every PR; on-demand load figures, no gate (T-09, `perf/README.md`: 2026-12-25, one instance, pool 10, shared laptop, indicative only; at 10/50/100 clients enroll p95 334/1687/1476 ms, drop p95 506/872/1619 ms, mean pool wait 0.2/317/488 ms) | Keep unit/behavioral suite; Mockito only at true boundaries; replace the Compose-based DB tests with Testcontainers so CI needs only Docker; add a high-contention concurrency test against PostgreSQL | Swap to Testcontainers. Medium |
| Containerization | Multi-stage build, JRE-only image, non-root user, `-XX:MaxRAMPercentage=75` | Distroless or Alpine JRE (or Cloud Native Buildpacks), read-only root filesystem, container health probe against readiness, SBOM/image scan in CI | Minor hardening. Low |

## 8. Migration path
Order is by risk reduction per unit of work. Each step keeps the abstract behavioral suite green on both implementations.

**Incremental path (no framework change)**
1. Authentication and authorization per security-design.md (tasks S1-01 to S1-09): implemented (S1-01 to S1-09), including the S1-08 security review. H2-01 to H2-08 there are done, including idempotency keys (H2-07) and database least privilege (H2-08).
2. Pagination on the waitlist, counts-only snapshot (done, H2-01).
3. RFC 9457 error bodies (done, S1-04); readiness probe with a DB check (done, H2-02); metrics over OTLP (done, H2-03).
4. Flyway versioned migrations and audit columns (done, H2-04).
5. JSON logging with request ids (done, H2-05); trace ids and pool metrics (done, H2-03); Hikari leak detection.
6. Testcontainers for the PostgreSQL suite (done, H2-06; the Compose test database is still supported).
7. Idempotency-Key support (done, H2-07); outbox table when notifications are required.

**Spring Boot conversion (optional, after the above or instead of it)**
1. Create the Spring Boot project (Boot 3.x, Java 21, virtual threads on); move `model` and the eligibility/promotion rules into a framework-free `domain` package.
2. Implement `OfferingService` with `@Transactional` and a `RegistrationRepository` (JPA or jOOQ) preserving `SELECT ... FOR UPDATE` on the offering row.
3. Controllers + DTO records + MapStruct; `@RestControllerAdvice`; Springdoc; keep the contract test.
4. Port the abstract behavioral suite as-is to run against the Spring service via the same `CourseOfferingService` interface (parity proof).
5. Actuator, Micrometer, Security, Flyway, Testcontainers; retire the hand-written HTTP server and `Json`.

The interface `CourseOfferingService` and the shared behavioral suite are the safety net: any new implementation or framework is accepted only when that suite passes unchanged.

## 9. Package layout after conversion
```text
com.assessment.waitlist
  web/        OfferingController, dto/ (records), ProblemDetailsAdvice, IdempotencyFilter
  service/    OfferingService (@Transactional), EligibilityService
  domain/     Offering, Registration, RegistrationState, PromotionPolicy  (no framework imports)
  data/       RegistrationRepository, OfferingRepository, LearnerReadModelRepository, OutboxRepository
  events/     OutboxRelay, PromotionOccurredEvent
  config/     SecurityConfig, DataSourceConfig, OpenApiConfig
resources/db/migration/   V1__baseline.sql, V2__audit_columns.sql, V3__outbox.sql
```

## 10. Risks and trade-offs of converting
- **Lock semantics must not be diluted.** The correctness of atomic drop+promote rests on the offering-row lock. JPA convenience features (optimistic versioning only, lazy flush ordering) can weaken it; keep pessimistic locking and test under contention.
- **Framework weight vs problem size.** For one offering the current JDK-only service is small and fully verified; Spring adds dependencies, startup time and surface area in exchange for the operational features above.
- **Assessment fit.** The original brief rewards a focused, proportionate slice. Everything here is beyond it; keep the assessment deliverables (spec, AI log, tests) pointing at the verified core.
- **Unverified targets.** Section 3-7 "Target" columns are design intent. None of it is implemented or tested yet.
