# Course Waitlist Service

One course offering: enroll, drop, FIFO waitlist promotion. Java 21, Maven, JUnit 5, JDK HTTP server, PostgreSQL (JDBC + HikariCP), Docker. No Spring, ORM or frontend (owner action O3 decides any framework change).

## Where things are
| Need | Read |
|---|---|
| The original assessment | docs/01-problem-statement.md |
| Superseded early planning (archived, do not follow) | docs/archive/ |
| Domain policy, invariants, concurrency (fixed) | docs/design-spec.md |
| Current system (components, flows, contracts) | docs/architecture.md |
| Auth and RBAC design (implemented, S1-01 to S1-09) | docs/security-design.md |
| Production target and gaps | docs/production-architecture.md |
| Test levels, conventions, commands, gates | docs/test-strategy.md |
| Assessment compliance, scope departures, submission cut line | docs/submission.md |
| **Task backlog, rules, brief template, progress** | **docs/implementation/README.md** |
| HTTP contract | src/main/resources/openapi/openapi.yaml |
| AI use record (assessment deliverable) | docs/ai-use-log.md |

## How work is done
- One task at a time from docs/implementation/README.md section 4, via the `task` skill: `implementer` agent builds it, `verify` checks it, `reviewer` agent reviews Careful tasks.
- The rules in docs/implementation/README.md section 6 apply to every change. They win over any skill.
- Designs are fixed. If code and a design document disagree, stop and report; do not guess.

## Non-negotiables (summary of section 6)
- Domain policy: prerequisites = all required courses completed, evaluated live; ineligible learners are rejected on enroll and skipped-but-retained at promotion; waitlist drop never promotes; failed operations change nothing.
- Invariants: enrolled <= capacity; one registration per learner; FIFO; drop + promote atomic (in-memory lock / PostgreSQL row lock).
- Security (implemented in S1): identity from the token `sub` only; authorization only in `AccessPolicy` via `SecuredWaitlistService`; default deny.
- No secrets, tokens or personal data in code, logs, prompts or the AI log.

## Commands (no local JDK; everything in Docker)
- Tests: `docker compose --profile test run --rm tests` (needs `.env`, see `.env.example`)
- Run: `docker compose up -d --build` (API on :8080, contract at /v1/openapi.yaml)
- Full definition of done: the `verify` skill.

## Skills and agents
See .claude/skills/README.md: `task`, `verify`, `tarun-code-review`, `ai-use-log`; agents `implementer` and `reviewer`.
