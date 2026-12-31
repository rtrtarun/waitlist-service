# Course Waitlist Service

[![CI](https://github.com/rtrtarun/waitlist-service/actions/workflows/ci.yml/badge.svg?branch=master)](https://github.com/rtrtarun/waitlist-service/actions/workflows/ci.yml)
[![Release](https://github.com/rtrtarun/waitlist-service/actions/workflows/release.yml/badge.svg?branch=master)](https://github.com/rtrtarun/waitlist-service/actions/workflows/release.yml)
[![CodeQL](https://github.com/rtrtarun/waitlist-service/actions/workflows/codeql.yml/badge.svg?branch=master)](https://github.com/rtrtarun/waitlist-service/actions/workflows/codeql.yml)
![Java](https://img.shields.io/badge/Java-21-ED8B00?logo=openjdk&logoColor=white)
![Maven](https://img.shields.io/badge/Maven-3.9-C71A36?logo=apachemaven&logoColor=white)
![JUnit](https://img.shields.io/badge/JUnit-5-25A162?logo=junit5&logoColor=white)
![PostgreSQL](https://img.shields.io/badge/PostgreSQL-16-4169E1?logo=postgresql&logoColor=white)
![OpenAPI](https://img.shields.io/badge/OpenAPI-3.0.3-6BA539?logo=openapiinitiative&logoColor=white)
![Docker](https://img.shields.io/badge/Docker-Compose-2496ED?logo=docker&logoColor=white)

> **A seat is either taken, waiting, or free, never two of those at once.** This service runs enrollment for one course offering: it enforces capacity and prerequisites, keeps a fair first-come waitlist, and promotes the earliest eligible learner the moment a seat opens, safely under concurrent requests.

Status (2026-12-28): the **domain core, HTTP API, PostgreSQL store, Docker packaging, bearer-token authentication and role-based authorization, structured logs with request ids, OTLP telemetry (logs, metrics, traces), a paginated waitlist and an end-to-end suite on the built image are complete and verified**: 734 tests, 0 failures, 0 skipped, in Docker (line coverage 93.4%, branch 92.8%, `master` after the external review fixes (2026-12-28)), plus an end-to-end suite of 13 tests across a restart. The coverage gate (T-08), performance figures (T-09), Flyway migrations (H2-04) learner self-status (S1-10), idempotency keys (H2-07), database least privilege (H2-08) and the stricter learner id rule (O6) were added after the `submission-v1` tag; see [Roadmap and known issues](#roadmap-and-known-issues). [What is done and what is next](docs/implementation/README.md#7-progress) is written down, not hidden.

Update (2026-12-31): seat refill, a run-time capacity change and a one-command launcher (`dev`, `shell`, `demo`, `token`) are added. 772 tests, 0 failures, 0 skipped, with a local JDK 21 and PostgreSQL 16 (line coverage 93.2%, branch 91.3%). The per-class tables below are from the 734-test run.

> **For assessors.** This repository answers the Course Waitlist assessment (brief in [docs/01-problem-statement.md](docs/01-problem-statement.md)). The scoped feature, the in-memory core and its tests meet every acceptance criterion on their own. PostgreSQL, Docker and the bearer-token identity layer go beyond the brief's boundaries. They are declared, with reasons, in [submission.md section 4](docs/submission.md#4-scope-boundaries-where-this-build-goes-beyond-the-brief). Suggested reading order:
> 1. [design-spec.md](docs/design-spec.md)
> 2. [CourseOfferingServiceTest](src/test/java/com/assessment/waitlist/service/CourseOfferingServiceTest.java)
> 3. [InMemoryCourseOfferingService](src/main/java/com/assessment/waitlist/service/InMemoryCourseOfferingService.java)
> 4. [ai-use-log.md](docs/ai-use-log.md)
> 5. [submission.md](docs/submission.md): acceptance criteria traced to tests, scope departures, and what is **not** built (section 7)
> 6. Everything else.
>
> To run the tests (Docker only, no local JDK, no `.env` needed): `bash scripts/test.sh` (772 tests expected). The script gives the throwaway test database random passwords for that run only. To run the API: copy `.env.example` to `.env` and set `POSTGRES_PASSWORD`, `DB_APP_PASSWORD`, `DB_MIGRATOR_PASSWORD` and `AUTH_HMAC_SECRET` to your own values, then `docker compose up -d --build`; the token and `curl` steps are in the quick start below.

## Run it in one command

You need only Java 21. You do not need Docker, a database or a `.env` file.

```bash
mvn -q -DskipTests package                       # once: builds target/course-waitlist.jar
java -jar target/course-waitlist.jar dev         # the API on http://127.0.0.1:8080, with sample tokens
java -jar target/course-waitlist.jar shell       # or: a console for one offering, no tokens
```

The `dev` command makes a new signing key for each run and prints tokens for an admin, a registrar and the learner `alice`, with `curl` lines to try. The data is in memory: it is lost when you stop the program. For a real deployment use `serve` (the default command) with PostgreSQL, as [Running the service](#running-the-service) tells. `java -jar target/course-waitlist.jar help` lists all the commands.

---

## Table of contents

1. [About the project](#about-the-project)
2. [Key features](#key-features)
3. [Tech stack](#tech-stack)
4. [Project structure](#project-structure)
5. [Getting started](#getting-started)
6. [Usage examples](#usage-examples)
7. [Testing](#testing)
8. [Documentation map](#documentation-map)
9. [Roadmap and known issues](#roadmap-and-known-issues)
10. [Contributing](#contributing)
11. [Acknowledgements](#acknowledgements)

---

## About the project

### What it does

A course offering has a capacity and a set of prerequisite courses. Learners ask to enroll:
- If they meet every prerequisite and a seat is free, they are **enrolled**.
- If they are eligible but the course is full, they join the **waitlist** and are told their position.
- If they are not eligible, they are **rejected** with the missing courses listed.

When an enrolled learner drops, the seat goes to the **earliest waitlisted learner who is still eligible**, in the same atomic step.

```mermaid
flowchart LR
    C["Client<br/>(curl, app, CLI)"] --> H["HTTP adapter<br/>JDK HttpServer, /v1/*<br/>parse, call one method, encode"]
    H --> S{"CourseOfferingService"}
    S --> M["In-memory store<br/>one ReentrantLock per offering"]
    S --> P["PostgreSQL store<br/>one transaction,<br/>SELECT ... FOR UPDATE on the offering row"]
    M --> D["LearnerDirectory<br/>(completed courses, read live)"]
    P --> D
    P --> DB[("PostgreSQL 16<br/>registrations")]
```

**The rules that never bend:**
- Enrolled never exceeds capacity.
- A learner holds at most one place.
- The waitlist is strictly first come, first served.
- A drop and its promotion happen together or not at all.
- A failed operation changes nothing.

Both stores pass the same 20-test behavioural suite, including concurrency tests that race 20 threads for 5 seats.

### Policy decisions (the brief left these open)

| Situation | Decision |
|---|---|
| What "eligible" means | Every prerequisite completed, checked **live** at enroll time and again at promotion time |
| Ineligible learner tries to enroll | Rejected (`PREREQUISITE_NOT_MET`) with the missing courses; never waitlisted |
| Learner at the front of the waitlist is no longer eligible when a seat opens | **Skipped but keeps their place**; the next eligible learner is promoted |
| Waitlisted learner drops | `REMOVED_FROM_WAITLIST`; nobody is promoted (no seat opened). Re-enrolling goes to the back |
| Invalid id, unknown learner, repeated drop | A clear status (`INVALID_REQUEST`, `LEARNER_NOT_FOUND`, `NOT_ENROLLED`), never an exception, never a state change |

Reasons and alternatives are in [design-spec.md](docs/design-spec.md).

---

## Key features

**Domain**
- Capacity, all-of prerequisites, FIFO waitlist with positions, skip-and-retain promotion.
- Seat refill: staff give open seats to eligible waitlisted learners in queue order (`POST /v1/offering/promotions`), for example after a learner gets a missing prerequisite.
- Capacity change at run time (admin): an increase fills the new seats from the waitlist at once. A decrease below the enrolled count is refused, so a change never removes an enrolled learner.
- Results are records with a status enum. Domain failures never throw, and invalid input leaves state untouched.
- Immutable snapshots with defensive copies; ids are validated before any lock or query.

**API**
- Versioned REST endpoints under `/v1`. The **OpenAPI 3.0.3 contract** is served at `/v1/openapi.yaml`, and a test keeps it in step with the code.
- One status code per outcome: 201 enrolled, 202 waitlisted, 409 duplicate, 422 prerequisites missing, 404 unknown, 400 invalid.
- Virtual-thread executor, request body limit, and decoding where `+` in a path stays a literal `+`.

**Persistence**
- PostgreSQL through JDBC and HikariCP. Each operation is one transaction holding a row lock on the offering, so drop and promotion are atomic across API instances.
- Flyway applies versioned schema migrations at start-up, one instance at a time (an advisory lock is held around the run).
- The service refuses to start if the stored prerequisites differ from its configuration. The stored capacity wins over `CAPACITY`, because an admin can change it at run time.
- Without `DATABASE_URL` it runs fully in memory.

**Security** (milestone S1, implemented)
- OAuth2 bearer JWTs: JWKS (RS256 or ES256, https only) in production, HS256 dev tokens locally.
- Roles LEARNER, REGISTRAR and ADMIN, mapped to five permissions. A learner may act only on their own id (`sub`).
- Errors use RFC 9457 `application/problem+json`. Default deny, and log lines are sanitized against injection.

**Operate**
- Multi-stage Docker image that runs as a non-root user.
- Compose stack (API and PostgreSQL), plus an isolated, throwaway test database.
- Configuration comes from environment variables only. There is a liveness endpoint (`GET /v1/health`) and a public readiness probe that checks the store (`GET /v1/health/ready`, H2-02).

---

## Tech stack

| Area | Technology |
|---|---|
| Language | Java 21 (records, `SequencedSet`, virtual threads) |
| HTTP | JDK `com.sun.net.httpserver` (no framework) |
| Persistence | PostgreSQL 16, JDBC (driver 42.7.3), HikariCP 7.1.0 |
| Security | `nimbus-jose-jwt` 10.11.1 |
| Contract | OpenAPI 3.0.3, hand-written and contract-tested |
| Build | Maven 3.9, shaded runnable jar |
| Tests | JUnit 5, jqwik properties, ArchUnit rules, an OpenAPI request validator, Testcontainers, an end-to-end suite on the built image, a JaCoCo coverage gate, an on-demand PIT mutation profile ([test strategy](docs/test-strategy.md)) |
| Ops | Docker, Docker Compose |

No Spring, no ORM and no UI, by design. Owner action O3 records the option of a later Spring Boot conversion ([production architecture](docs/production-architecture.md)).

---

## Project structure

```text
.
├── src/main/java/com/assessment/waitlist/
│   ├── api/            Interfaces: CourseOfferingService, LearnerDirectory, LearnerRegistry
│   ├── model/          Records and enums: OfferingConfig, Learner, EnrollResult, DropResult, OfferingSnapshot
│   ├── service/        In-memory store (the reference implementation)
│   ├── persistence/    PostgreSQL store, connection pool, migration
│   ├── security/       Token verification, roles, permissions, access policy, SecuredWaitlistService
│   ├── http/           HTTP server, status mapping, JSON, application entry point
│   └── cli/            A runnable demo of the whole flow
├── src/main/resources/
│   ├── openapi/openapi.yaml   The HTTP contract
│   └── db/migration/          Flyway scripts for the PostgreSQL schema
├── src/test/java/...          Shared behavioural suite, both store tests, HTTP and contract tests, security tests
├── docs/                      Problem, design, architecture, security, tests, submission, AI use log, archive/ (superseded planning docs)
├── .claude/                   The AI workflow used to build this (skills and agents)
├── .github/                   CI, release and CodeQL workflows; Dependabot
├── Dockerfile
├── VERSION                    The release number (pom.xml must match)
├── docker-compose.yml         db + api; profile "test" adds testdb + tests
└── pom.xml
```

Handlers in `http` only parse, call one service method and encode. All domain policy lives in the two `CourseOfferingService` implementations; SQL lives only in `persistence`.

---

## Getting started

### Prerequisites

| Need | For | Version |
|---|---|---|
| Docker and Docker Compose | Running the API with PostgreSQL, and running every test without a local JDK | Recent |
| JDK and Maven (optional) | Building and testing without Docker | JDK 21, Maven 3.9+ |
| curl | The usage examples | Any |

### Install

```bash
git clone https://github.com/rtrtarun/waitlist-service.git
cd waitlist-service
cp .env.example .env
# Edit .env: set POSTGRES_PASSWORD, DB_APP_PASSWORD and DB_MIGRATOR_PASSWORD, and replace AUTH_HMAC_SECRET with a random secret of your own:
openssl rand -base64 48     # copy the output into AUTH_HMAC_SECRET
```

The `AUTH_HMAC_SECRET` placeholder in `.env.example` is deliberately too short: the API refuses to start until you replace it. Never commit `.env`.

### Configure

The service reads **environment variables** only. Docker Compose sets them from `.env`.

| Variable | Default | Purpose |
|---|---|---|
| `OFFERING_ID` | `CS201` | The offering this instance serves |
| `CAPACITY` | `30` | Seats (must be at least 1) |
| `PREREQUISITES` | none | Comma-separated course ids, for example `CS101,MATH101` |
| `DATABASE_URL` | unset | JDBC URL. Unset means the in-memory store (state is lost on restart) |
| `DB_USER`, `DB_PASSWORD` | `waitlist`, none | Database account of the connection pool. Needs DML only when the migrator is set |
| `DB_MIGRATOR_USER`, `DB_MIGRATOR_PASSWORD` | none | Account for the start-up schema migration (DDL). Set both or neither: one alone stops the start-up. With neither, migrations run as `DB_USER` (a warning is logged), which then needs DDL rights. Do not mix the two modes against one database: objects created by another owner get no app grants |
| `DB_POOL_SIZE` | `10` | HikariCP pool size |
| `IDEMPOTENCY_MAX_ENTRIES` | `10000` | In-memory store only: stored `Idempotency-Key` responses kept, oldest evicted first |
| `PORT` | `8080` | Listen port |
| `BIND_ADDRESS` | loopback | Set to `0.0.0.0` in containers (the image does this) |
| `POSTGRES_PASSWORD` | none | Compose only: password of the bundled PostgreSQL's bootstrap superuser, which the API does not use |
| `DB_APP_PASSWORD`, `DB_MIGRATOR_PASSWORD` | none | Compose only: passwords of the roles `waitlist_app` (becomes `DB_PASSWORD`) and `waitlist_migrator` |
| `AUTH_ISSUER` | none (required) | The exact `iss` the API accepts |
| `AUTH_AUDIENCE` | none (required) | The `aud` the API accepts |
| `AUTH_HMAC_SECRET` | none | Development: HS256 shared secret, at least 32 bytes. Set this **or** `AUTH_JWKS_URL`, never both. Compose requires it |
| `AUTH_JWKS_URL` | none | Production: an `https://` JWKS endpoint (RS256 or ES256 keys). Not set by the bundled Compose file |
| `AUTH_ROLES_CLAIM` | `roles` | Where the token carries its roles: a claim name or a JSON Pointer such as `/realm_access/roles` |
| `OTEL_EXPORTER_OTLP_ENDPOINT` | empty (off) | Telemetry: when set, the OpenTelemetry Java agent is attached and exports logs, metrics and traces over OTLP to this endpoint (use https in production). Empty means no agent and no export |
| `OTEL_EXPORTER_OTLP_HEADERS` | none | Telemetry: auth headers for the collector, if it needs them. A secret: set it in the environment only, never in a file or log |
| `OTEL_SERVICE_NAME`, `OTEL_RESOURCE_ATTRIBUTES` | `course-waitlist-service`, `service.version` from `VERSION` | Telemetry resource; any other standard `OTEL_*` variable also applies |

The API refuses to start, with a message that names the variable and never its value, if the issuer or audience is missing, if both or neither of `AUTH_JWKS_URL` and `AUTH_HMAC_SECRET` is set, if the secret is shorter than 32 bytes, or if the JWKS URL is not `https`. Details: [security-design.md section 4.5](docs/security-design.md#45-configuration-fail-fast-at-startup).

**Telemetry (OTLP).** Logs, metrics and traces leave the service over OTLP using the [OpenTelemetry Java agent](https://opentelemetry.io/docs/zero-code/java/agent/) (pinned, checksum-verified in the image build) and the OpenTelemetry API. Set `OTEL_EXPORTER_OTLP_ENDPOINT` to turn it on; with it unset the image runs the plain JVM and exports nothing. Custom metrics: `waitlist.enroll.requests{status}`, `waitlist.drop.requests{status}`, `waitlist.promotions`, `waitlist.skipped_learners` and the histogram `waitlist.http.server.duration` by route template; the agent adds HikariCP and JVM metrics and JDBC spans. No learner ids, subjects, tokens or raw paths are used as attributes or labels. To see it locally: `OTEL_EXPORTER_OTLP_ENDPOINT=http://otel-collector:4318 docker compose --profile observability up -d --build`, then read the collector's debug output with `docker compose logs otel-collector`. If the collector is unreachable, requests are not affected, but the agent writes an error with a stack trace to standard error for each failed export batch.

### Running the service

**With PostgreSQL (Docker):**

```bash
docker compose up -d --build
curl localhost:8080/v1/health                    # {"status":"UP"}  (no token needed)
curl localhost:8080/v1/health/ready               # {"status":"READY"} or 503 when the store is down  (no token needed)
curl localhost:8080/v1/openapi.yaml              # the contract     (no token needed)
```

Every other route needs a bearer token. Mint development tokens with `DevTokenCli`, which reads the same `AUTH_*` settings as the service (so run it through the `api` service definition):

```bash
# usage: DevTokenCli <subject> <ROLE[,ROLE]> [ttlMinutes=60]   (roles: LEARNER, REGISTRAR, ADMIN)
mint() { docker compose run --rm -T --no-deps --entrypoint java api \
           -cp /app/app.jar com.assessment.waitlist.security.DevTokenCli "$@"; }
ADMIN=$(mint admin1 ADMIN)
REGISTRAR=$(mint reg1 REGISTRAR)
ADA=$(mint ada LEARNER)           # the token subject is the learner id
```

The token is the only thing the tool prints. It is signed with `AUTH_HMAC_SECRET`, expires after the given minutes (default 60, at most 1440), and is for local development only. With a JDK on the host you can run the same class straight from the jar. Load the settings from `.env` into the shell, so the secret never appears on a command line: `set -a; . ./.env; set +a; java -cp target/course-waitlist.jar com.assessment.waitlist.security.DevTokenCli ada LEARNER`.

**Without Docker** (needs JDK 21 and Maven). The jar has one entry point with these commands:

| Command | What it does |
|---|---|
| `serve` (default) | The HTTP API, configured by the environment variables above. The container image uses this command. |
| `dev` | The HTTP API on `127.0.0.1` with the in-memory store. It ignores `DATABASE_URL`. If no `AUTH_*` key is set, it makes a new HS256 key for this run only and prints tokens for an admin, a registrar and the learner `alice`. `CAPACITY`, `PREREQUISITES` and `PORT` still apply. |
| `shell` | A console for one offering, in memory, with no tokens. Options: `--offering ID`, `--capacity N` (default 2), `--prereq COURSE[,COURSE]`. It reads one command per line, so `shell < script.txt` also works. |
| `demo` | Prints a full enroll, waitlist and promotion run. |
| `token` | Mints one development token: `token <subject> <ROLE[,ROLE]> [ttlMinutes]` (reads the `AUTH_*` settings). |

```bash
mvn -q -DskipTests package
CAPACITY=2 PREREQUISITES=CS101 java -jar target/course-waitlist.jar dev
java -jar target/course-waitlist.jar shell --capacity 2 --prereq CS101
```

A `shell` session:

```text
> learner ada CS101
ada: completed courses CS101
> enroll ada
ada: ENROLLED. Enrolled.
> capacity 3
CHANGED. Capacity set to 3; promoted 0.
> show
CS201: capacity 3, 2 open
  enrolled: ada
  waitlist: (none)
```

Type `help` for all commands: `learner`, `enroll`, `drop`, `status`, `show`, `fill`, `capacity`, `quit`. The shell has no access control. It is a tool for one person on their own computer.

The Compose file publishes the API on `127.0.0.1:8080` only (loopback), so it is reachable from this machine and not from the network. **Warning: do not expose this dev-token setup beyond your machine** (no port forwarding, tunnels or `0.0.0.0` binding): anyone holding `AUTH_HMAC_SECRET` can mint an ADMIN token.

Stop the stack with `docker compose down`. **Do not add `-v`** unless you mean to delete the database volume.

#### Database roles

Compose creates two roles besides the bootstrap superuser ([docker/postgres/roles.sql](docker/postgres/roles.sql)): `waitlist_migrator` owns the schema and runs Flyway at start-up, and `waitlist_app`, used by the connection pool, can only read and write rows (`SELECT`, `INSERT`, `UPDATE`, `DELETE`, sequence use), including in tables added by later migrations. It cannot create, alter, drop or truncate anything, and cannot write Flyway's history table.

PostgreSQL runs the role script only on an **empty** data volume. **To upgrade an existing `pgdata` volume** (the data is kept), add `DB_APP_PASSWORD` and `DB_MIGRATOR_PASSWORD` to `.env`, then:

```bash
docker compose stop api
docker compose up -d --wait db      # recreates db with the new variables and script
docker compose exec db sh /docker-entrypoint-initdb.d/10-roles.sh
docker compose up -d --build
```

The two passwords must differ: the script refuses equal ones, such as two unchanged `change-me` placeholders. If that happens on the very first start, the `db` container stops with the volume already initialised; set different values in `.env` and run the same four commands.

The script also removes `waitlist_app`'s membership in the migrator, the superuser and PostgreSQL's predefined data and server-access roles. Other memberships granted by hand are not cleared.

The script hands the existing tables to the migrator and grants the app role its rights. It is safe to run again, for example after changing either password in `.env` (repeat the four commands). On a database that Compose does not manage, run `roles.sql` as a superuser that owns the existing tables, with the four `roles.*` settings set in the session as `init-roles.sh` does.

---

## Usage examples

The examples run against `docker compose up` with the defaults (`CS201`, capacity 30, prerequisite `CS101`), after you have minted the `$ADMIN`, `$REGISTRAR` and `$ADA` tokens (see [Running the service](#running-the-service)). Every call except health and the contract sends `Authorization: Bearer <token>`. Who may do what:

| Call | LEARNER | REGISTRAR | ADMIN |
|---|---|---|---|
| `GET /v1/offering` | 403 | yes | yes |
| `GET`, `PUT` or `DELETE /v1/offering/enrollments/{id}` | own id only | any id | any id |
| `PUT /v1/learners/{id}` | 403 | 403 | yes |
| `POST /v1/offering/promotions` | 403 | yes | yes |
| `PUT /v1/offering/capacity` | 403 | 403 | yes |

**Safe retries.** `PUT` and `DELETE` on an enrollment accept an optional `Idempotency-Key` header (1 to 255 visible ASCII characters, a new random value such as a UUID for each intended operation). For 24 hours the same caller, method, learner and key get the stored status and body again and nothing runs, so a delayed retry of an enroll cannot re-enroll a learner who has since dropped. The same key with a different query string or body gets 422; an invalid key gets 400. Domain outcomes are stored (also 404, 409 and 422); 401, 403 and 500 are not. The in-memory store keeps at most `IDEMPOTENCY_MAX_ENTRIES` responses; an evicted key behaves like a new one.

```bash
curl -X PUT -H "Authorization: Bearer $ADA" -H "Idempotency-Key: 6f1c2c0e-9a3b-4a5e-9d2e-0b7c1f4a8e21" localhost:8080/v1/offering/enrollments/ada
```

No token or a bad one gets 401 with `WWW-Authenticate: Bearer`; a valid token without the right role or target gets 403. Errors are `application/problem+json`.

**Without a token** only the public routes work:

```bash
curl -i localhost:8080/v1/health
# 200 {"status":"UP"}
curl -i localhost:8080/v1/offering
# 401 WWW-Authenticate: Bearer ...
```

**Check your own status** (read-only; `ENROLLED`, `WAITLISTED` with the 1-based position, or `NOT_PRESENT`, always 200):

```bash
curl -H "Authorization: Bearer $ADA" localhost:8080/v1/offering/enrollments/ada
# 200 {"learnerId":"ada","state":"NOT_PRESENT","waitlistPosition":null}
```

**Register learners** (a setup endpoint; admin only):

```bash
curl -X PUT -H "Authorization: Bearer $ADMIN" "localhost:8080/v1/learners/ada?completedCourses=CS101"
# 200 {"learnerId":"ada","completedCourses":["CS101"]}
curl -X PUT -H "Authorization: Bearer $ADMIN" "localhost:8080/v1/learners/lin"
# 200 {"learnerId":"lin","completedCourses":[]}
```

**Enroll, and the duplicate and prerequisite cases** (a learner token acts on its own id; a registrar token on any id):

```bash
curl -X PUT -H "Authorization: Bearer $ADA" localhost:8080/v1/offering/enrollments/ada
# 201 {"status":"ENROLLED","learnerId":"ada","waitlistPosition":null,"missingPrerequisites":[],"reason":"Enrolled."}
curl -X PUT -H "Authorization: Bearer $ADA" localhost:8080/v1/offering/enrollments/ada
# 409 {"status":"ALREADY_ENROLLED", ... ,"reason":"Learner is already enrolled."}
curl -X PUT -H "Authorization: Bearer $REGISTRAR" localhost:8080/v1/offering/enrollments/lin
# 422 {"status":"PREREQUISITE_NOT_MET","learnerId":"lin", ... ,"missingPrerequisites":["CS101"], ...}
curl -X PUT -H "Authorization: Bearer $ADA" localhost:8080/v1/offering/enrollments/lin
# 403 (a learner cannot act for someone else)
```

When the offering is full, an eligible learner gets `202 {"status":"WAITLISTED","waitlistPosition":1, ...}`.

**Read the offering:**

```bash
curl -H "Authorization: Bearer $ADA" localhost:8080/v1/offering
# 403 (learners cannot read the whole offering)
curl -H "Authorization: Bearer $REGISTRAR" localhost:8080/v1/offering
# 200 {"offeringId":"CS201","capacity":30,"availableSeats":29,"enrolledIds":["ada"],"waitlistIds":[]}
```

**Drop** (promotes the earliest eligible waitlisted learner, if there is one):

```bash
curl -X DELETE -H "Authorization: Bearer $ADA" localhost:8080/v1/offering/enrollments/ada
# 200 {"status":"DROPPED","learnerId":"ada","promotedLearnerId":null,"skippedLearnerIds":[],"reason":"Dropped; no eligible waitlisted learner to promote."}
curl -X DELETE -H "Authorization: Bearer $ADA" localhost:8080/v1/offering/enrollments/ada
# 404 {"status":"NOT_ENROLLED", ... ,"reason":"Learner is neither enrolled nor waitlisted."}
```

When someone was promoted, `promotedLearnerId` names them, and `skippedLearnerIds` lists any ineligible learners passed over (they keep their places).

**Fill open seats** (registrar or admin). A seat stays open when no waitlisted learner is eligible at the drop. After you update a learner record, call this to give the open seats to eligible learners in queue order:

```bash
curl -X POST -H "Authorization: Bearer $REGISTRAR" localhost:8080/v1/offering/promotions
# 200 {"promotedLearnerIds":["lin"],"skippedLearnerIds":[],"availableSeats":0}
```

**Change the capacity** (admin only). An increase fills the new seats from the waitlist at once:

```bash
curl -X PUT -H "Authorization: Bearer $ADMIN" "localhost:8080/v1/offering/capacity?capacity=40"
# 200 {"status":"CHANGED","capacity":40,"promotedLearnerIds":[...],"skippedLearnerIds":[],"reason":"Capacity set to 40; promoted 2."}
curl -X PUT -H "Authorization: Bearer $ADMIN" "localhost:8080/v1/offering/capacity?capacity=1"
# 409 {"status":"BELOW_ENROLLED", ... ,"reason":"Capacity cannot be less than the 3 enrolled learners."}
```

A value that is not one integer from 1 to 100000 gets 400. With PostgreSQL the new capacity stays after a restart; `CAPACITY` sets only the first value of a new offering.

---

## Testing

There is no need for a local JDK: tests run in containers against a throwaway PostgreSQL that is separate from the app's database.

```bash
# Everything: unit, shared behavioural suite on both stores, PostgreSQL, HTTP and contract tests, coverage gate.
# No .env needed: the script gives the throwaway test database random passwords for this run only.
bash scripts/test.sh

# The same with the values from your own .env
docker compose --profile test run --rm tests
docker compose --profile test stop testdb

# End to end: the built image, two API instances and a restart in the middle (needs bash and Docker)
bash scripts/e2e.sh

# With a local JDK (PostgreSQL tests need TEST_DATABASE_URL, TEST_DATABASE_USER, TEST_DATABASE_PASSWORD)
mvn verify
```

What to expect, from the last run, `master` after the external review fixes (2026-12-28) (734 tests):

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

The coverage report is at `target/site/jacoco/index.html`: 93.5% of lines (1,666 of 1,782) and 92.5% of branches (839 of 907). `mvn verify` fails below 85% of lines or 75% of branches, or below 90% of branches in `service`, `security` and `model` (T-08). PIT mutation testing is an on-demand `mutation` profile, also run by the opt-in `mutation` job in CI.

**End-to-end suite** (`bash scripts/e2e.sh`): builds the image, starts one PostgreSQL and two API containers (nothing published to the host), runs three phases (11 journey and concurrency tests, seed 1, and verify 1 after a restart of both APIs) and removes its own containers. It never touches the app stack or its data volume. CI runs it on every pull request.

Load figures (T-09, indicative only) are in [perf/README.md](perf/README.md).

Every PDF acceptance criterion is traced to its tests in [submission.md](docs/submission.md#1-acceptance-criteria) and [test-strategy.md section 7](docs/test-strategy.md#7-traceability-pdf-acceptance-criteria-to-test-levels).

### CI/CD

GitHub Actions runs the same checks as the local test command. The design is in [docs/cicd.md](docs/cicd.md).

| Workflow | Runs on | What it does |
|---|---|---|
| [CI](.github/workflows/ci.yml) | Every pull request (stacked ones too) and every push to `master` | `mvn -B verify` on a throwaway PostgreSQL 16. The build fails if any test is skipped. A job summary shows per-class counts and JaCoCo line and branch coverage. Then it builds the image and smoke-tests it (`/v1/health`, `/v1/openapi.yaml`) |
| [Release](.github/workflows/release.yml) | Pushes to `master` that touch `src/`, `pom.xml`, `Dockerfile`, `VERSION` or the workflow; manual run | Checks `VERSION` against `pom.xml`, reruns CI as a gate, then publishes the image, scans it with Trivy, creates the GitHub Release for a new version, and pulls and runs the published image against PostgreSQL to prove it serves |
| [CodeQL](.github/workflows/codeql.yml) | Pull requests, pushes to `master`, weekly | Static analysis for Java (`security-and-quality` queries) |
| [Dependabot](.github/dependabot.yml) | Weekly | Update PRs for Maven, GitHub Actions and the Dockerfile base images |

**Cutting a release.** The number lives in [`VERSION`](VERSION) only, and `pom.xml` `<version>` must equal it. Bump both in one PR, optionally add release notes as `docs/releases/<version>.md`, and merge. Versions `0.x` are published as pre-releases.

**Version tags are immutable.** Once a version is released, its image tags (`<version>`, `<major.minor>`, `latest`) and its GitHub Release never change. A merge that does not bump `VERSION` is still built, scanned and verified, but it is published only as `sha-<commit>` and the moving `edge` tag, with no new GitHub Release.

**Where releases live.**
- Images: `ghcr.io/rtrtarun/waitlist-service:<version>` (also `<major.minor>`, `latest` and `sha-<commit>`; `edge` is the newest unreleased build of `master`). They are built for linux/amd64 and linux/arm64, with an SBOM and a build provenance attestation (`gh attestation verify oci://ghcr.io/rtrtarun/waitlist-service:<version> -R rtrtarun/waitlist-service`).
- Jar: on the [GitHub Releases](https://github.com/rtrtarun/waitlist-service/releases) page, as `course-waitlist-<version>.jar` with its SHA-256.

---

## Documentation map

| I want to… | Read |
|---|---|
| Know the original problem | [Problem statement](docs/01-problem-statement.md), [Understanding guide (archived)](docs/archive/02-understanding-guide.md) |
| Understand the domain rules and why | [Design spec](docs/design-spec.md) |
| See how the system is built | [Architecture](docs/architecture.md) |
| See the authentication and authorization design | [Security design](docs/security-design.md) |
| See how it is tested (and what is not built) | [Test strategy](docs/test-strategy.md) |
| See how CI checks, versions and publishes it | [CI/CD design](docs/cicd.md) |
| See what production would still need | [Production architecture](docs/production-architecture.md) |
| Check the build against the assessment | [Submission readiness](docs/submission.md) |
| Follow or pick up the work | [Implementation handbook](docs/implementation/README.md) (backlog, rules, progress, departures) |
| See how AI was used, and how its output was checked | [AI use log](docs/ai-use-log.md) |
| Call the API | [`openapi.yaml`](src/main/resources/openapi/openapi.yaml), also served at `/v1/openapi.yaml` |

---

## Roadmap and known issues

**Not in this submission** (details in the [implementation handbook](docs/implementation/README.md#4-task-backlog)):

1. **Deprecated lists**: `GET /v1/offering` still returns both lists (deprecated); the waitlist is paged at `GET /v1/offering/waitlist` and counted at `GET /v1/offering/summary`. Removing the lists is an owner decision.

**Known issues**

- **Development tokens only.** The Compose stack uses a shared HS256 secret from `.env` and `DevTokenCli` mints tokens from it. Production must use `AUTH_JWKS_URL` with a real identity provider (owner action O1) and never set `AUTH_HMAC_SECRET`.
- `GET /v1/offering` still returns the full lists (deprecated, staff-only). Use `GET /v1/offering/waitlist?after=&limit=` (1 to 100, default 50) and `GET /v1/offering/summary`.
- A learner who becomes eligible while waitlisted gets an open seat only at the next drop, capacity increase or `POST /v1/offering/promotions`. There is no eligibility-change event. Until staff call promotions, a new learner can take an open seat before that waitlisted learner. To prevent this, call `POST /v1/offering/promotions` after each learner update.
- Promotion scans the waitlist linearly. One lock or row lock per offering serializes its operations: correct, but a hot offering is a single queue.
- The in-memory store's `Idempotency-Key` cap (`IDEMPOTENCY_MAX_ENTRIES`, default 10000) is global, so one subject can evict other callers' stored responses. That store is single-instance and for development only. PostgreSQL has no in-app cap; a per-subject rate limit at the gateway is required before production (owner decision O5).
- Learner ids reject control characters and whitespace padding, but accept zero-width and look-alike characters (for example U+200B), so two ids can look identical.
- A malformed URL escape such as `%zz` gets a plain-HTML 400 from the JDK server itself, before application code runs (an accepted exception; see security-design 5.5).
- Migrations run at start-up inside the API process, so the API's environment holds the migrator password as well as the app password: database least privilege limits a leaked app credential or an injection through the pool, not a compromised API container.

---

## Contributing

Work happens one task at a time from the [backlog](docs/implementation/README.md#4-task-backlog):

1. Branch from `master` (`feature/<milestone>`).
2. Follow the twelve rules in [section 6 of the handbook](docs/implementation/README.md#6-rules-apply-to-every-task). Domain behaviour must not change, and the shared suite must pass unchanged on both stores.
3. Put new domain behaviour in the shared `CourseOfferingServiceTest`. Change `openapi.yaml` in the same commit as the route it describes.
4. Run the full test command above. A skipped PostgreSQL test counts as a failure.
5. Use Conventional Commits. Record intentional departures from a design in handbook section 8, and AI-assisted work in the [AI use log](docs/ai-use-log.md).

---

## Acknowledgements

Built with AI assistance (Claude Code). Each step, the prompt behind it, what was accepted, edited or rejected, and how it was verified, is recorded in [docs/ai-use-log.md](docs/ai-use-log.md).
