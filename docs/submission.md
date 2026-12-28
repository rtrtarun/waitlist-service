# Submission Readiness: Course Waitlist Assessment

Checks this repository against the assessment PDF (transcribed in `docs/01-problem-statement.md`; the PDF itself is kept out of the public repository). The owner has decided to submit a production-grade build of the scoped feature; section 4 explains how that sits against the brief's scope boundaries.

Status key: **Done** (verified), **Planned** (designed, task ID given), **Gap** (needs action before submission).

## 1. Acceptance criteria
| # | Criterion (PDF) | Status | Evidence |
|---|---|---|---|
| 1 | Enrollment succeeds with capacity and prerequisites met | Done | `eligibleLearnerEnrollsWhenSeatsAvailable` (in-memory and PostgreSQL) |
| 2 | Full: eligible learner waitlisted once; duplicates create no records | Done | `learnersBeyondCapacityAreWaitlistedWithPositions`, `duplicateEnrollmentsCreateNoDuplicateRecords`; DB primary key `(offering_id, learner_id)` |
| 3 | Drop opens a seat and promotes the earliest eligible learner | Done | `dropPromotesEarliestWaitlistedLearner`, `dropWithEmptyWaitlistOpensSeat` |
| 4 | Ineligible learner not enrolled or promoted; skip/retain policy consistent | Done | Policy stated in design-spec section 2 (reject on enroll; skip-and-retain at promotion); `ineligibleLearnerAtFrontIsSkippedButRetainedThenPromotedLater`, `whenEveryWaitlistedLearnerIsIneligibleNobodyIsPromoted`, `removedLearnerOnWaitlistIsSkipped` |
| 5 | Invalid requests and duplicate drops: clear results, no corruption | Done | `invalidIdsReturnInvalidRequestAndLeaveStateUnchanged`, `unknownAndRepeatedDropsReturnNotEnrolled`; snapshot equality before/after |
| 6 | Tests for capacity, full, duplicates, FIFO, prerequisite failure, invalid/repeated drops; concurrency test | Done | Shared suite of 20 tests run against both stores, plus start-latch concurrency tests (20 threads for 5 seats; mixed enroll/drop), five jqwik properties per store, a PostgreSQL integration suite and 14 architecture tests; 734 tests green in Docker, 0 failures, 0 skipped (`master` after the external review fixes (2026-12-28)), plus an end-to-end suite on the built image |
| 7 | AI used; prompts, responses, accept/edit/reject, verification recorded | Done | `docs/ai-use-log.md` (Entries 1 to 44): each entry records the prompt as a summary, the response, accept/edit/reject and the verification. SUB-02 was closed by owner decision (2026-12-13): the prompts are summaries, not verbatim text |

## 2. Deliverables
| Deliverable (PDF) | Status | Where |
|---|---|---|
| Runnable code and focused automated tests | Done | `src/`, `docker compose --profile test run --rm tests` |
| Design specification (boundary, data/API, invariants, promotion rule, concurrency/persistence, assumptions/trade-offs), proportionate | Done | `docs/design-spec.md` (core, proportionate). Wider layers: `docs/architecture.md`, `docs/security-design.md` |
| AI prompt and use record with verification evidence | Done (SUB-02 closed; prompts recorded as summaries) | `docs/ai-use-log.md` |
| Setup and run instructions with test commands | Done | `README.md` (quick start with token steps, testing section with the 2026-12-25 run) |
| Limitations and follow-up risks | Done | `README.md` and design-spec section 8; refreshed in SUB-01 |

## 3. Candidate expectations
| Expectation (PDF) | Status | Note |
|---|---|---|
| Understand the starter first; fallback if none | Done | No starter was supplied; recorded in `docs/archive/02-understanding-guide.md` |
| State prerequisite and waitlist assumptions, including ineligible learner at the front | Done | design-spec section 2, items 1 to 6 |
| Use AI, review and verify independently; be candid | Done | AI log records rejected suggestions, self-corrections (for example the test database that polluted the app database) and the TDD red step that was never shown |
| No credentials, secrets or unnecessary sensitive data in prompts or records | Done (SUB-03 sweep, AI log Entry 24) | Tracked tree and git history contain no secrets, tokens, local paths or email addresses; `.env` is untracked. Residual item for the owner: commit author metadata (name and a personal email) in history; the submission zip is made with `git archive`, so it carries no history |
| Prioritise correct capacity and queue behaviour, focused tests, evidence of review | Done | Domain core and its shared suite are frozen; every later layer wraps it (implementation rule 1) |
| Submit implementation and all deliverables together | Done | SUB-04: release v0.3.0, tag `submission-v1`, `course-waitlist-submission.zip` (tracked files only) |
| AI-Assisted scorecard `Course-Registration-Rubric-Score.md` | Gap (external) | Referenced by the PDF but never supplied. Ask the assessor for it; self-score against it if received |

## 4. Scope boundaries: where this build goes beyond the brief
The brief says: implement only one offering's slice; no frontend, catalog, payments, identity integrations, multi-term registration, deployment, or new database unless a starter requires it; no configurable policy engine.

| Boundary | This build | Status |
|---|---|---|
| One offering's enroll/drop/promotion only | Kept | Within scope |
| No frontend, catalog, payments, multi-term | Kept | Within scope |
| No configurable policy engine | Kept; policy is fixed in code | Within scope |
| No new database | PostgreSQL store added behind the same interface | **Beyond scope (owner decision)** |
| No deployment | Dockerfile and Compose stack | **Beyond scope (owner decision)** |
| No identity integrations | Bearer JWT authentication with RBAC (S1, implemented); development tokens only, no identity provider connected | **Beyond scope (owner decision)** |

How the submission keeps the brief's intent visible to a reviewer:
1. **The core stands alone.** The domain service, the in-memory store and the shared test suite meet every acceptance criterion with no database, HTTP or identity provider. `docs/design-spec.md` specifies only that core.
2. **Layers are optional at runtime.** Without `DATABASE_URL` the API uses the in-memory store; the CLI demo needs nothing.
3. **Departures are declared, not hidden.** The README's first section and this table state each one and why (production-grade requirement from the owner).
4. **Reading order for reviewers** (README): design-spec -> domain code and shared tests -> AI log -> then architecture, security design and production architecture.

Risk, stated plainly: an assessor grading strictly against the scope boundaries may count the extra layers against the submission. The mitigation is points 1 to 4; the decision to accept the risk is the owner's.

## 5. Recommended cut line for the submission
| Include before submitting | Why |
|---|---|
| S1-01 to S1-09 (authentication and authorization) | The API is otherwise open; a production-grade claim without auth does not hold |
| T-01 to T-08, T-10 (test suite: unit, property, PostgreSQL integration, contract validation, architecture, end-to-end, coverage and mutation gates) | Tests are an assessment deliverable, so this is the lowest-risk way to show production quality; see test-strategy.md |
| H2-01 (paginated waitlist) | Unbounded list responses are the other high-severity gap |
| H2-02 (readiness probe) | Cheap; completes the operational story |
| H2-06 (Testcontainers) | Lets an assessor run all tests with `mvn test` and Docker, no Compose profile |

| Leave for after submission | Why |
|---|---|
| T-09 performance figures | No latency target in the brief. Built after submission (`perf/README.md`) |
| ~~H2-03 metrics and OTLP export~~ | Built anyway at the owner's request (section 7) |
| ~~H2-04 Flyway~~ | Built: versioned migrations V1 (baseline) and V2 (audit columns) |
| ~~H2-08 DB roles~~ | Built: a migrator role owns the schema; the API serves requests with a DML-only role |
| ~~H2-07 idempotency keys~~ | Owner action O5 approved 2026-12-25; built after submission (PR #55) |
| S1-10 self-status | Owner action O2 approved 2026-12-25; built after submission (PR #51) and merged |

## 6. Submission tasks
Defined in `docs/implementation/README.md` section 4, milestone SUB:
- **SUB-01** Final verification and evidence refresh. **Done** (2026-12-13, 623 tests).
- **SUB-02** AI log: add the verbatim (sanitized) prompts. **Done** (closed by owner decision, 2026-12-13): the log keeps the prompt summaries; verbatim prompts were not added.
- **SUB-03** Sensitive-data sweep. **Done** (AI log Entry 24).
- **SUB-04** Tag and package. **Done** (2026-12-13): release v0.3.0 published; tag `submission-v1` on the commit that carries this line; the zip is made with `git archive` and was unpacked and tested (see AI log Entry 29).

## 7. What the submission includes against the cut line (2026-12-13)
The owner chose to submit before the whole cut line in section 5 was built. Stated plainly:

| Cut-line item | Status in the submission |
|---|---|
| S1-01 to S1-09 authentication and authorization | Included |
| T-01 to T-05 (foundations, unit gaps, property, PostgreSQL integration, contract validation) | Included |
| T-06 ArchUnit rules | Included (14 architecture tests with the H2-05 and H2-03 rules) |
| H2-02 readiness probe, H2-06 Testcontainers | Included |
| T-07 end-to-end suite | Included: `bash scripts/e2e.sh`, the built image with two API containers and a restart, passed twice in a row |
| **T-08 coverage and mutation gates** | **Not built.** JaCoCo reports 91.9% line and 92.6% branch, but no gate enforces it and PIT was not run |
| H2-01 paginated waitlist | Included: `GET /v1/offering/waitlist` (keyset paging) and `/summary`; the lists in `GET /v1/offering` are deprecated, not removed |
| H2-03 OTLP telemetry | Included: logs, metrics and traces over OTLP through the OpenTelemetry Java agent and API; off unless `OTEL_EXPORTER_OTLP_ENDPOINT` is set |
| T-10 test documentation sync | Done as part of SUB-01 for the figures that changed |

Built after the submission tag, on `master` (2026-12-25), and so not in the `submission-v1` archive: the T-08 coverage and mutation gates, the T-09 performance figures, H2-04 Flyway migrations, S1-10 self-status, H2-07 idempotency keys, H2-08 database roles and the O6 learner id rule.

None of the missing items is an assessment acceptance criterion; all are production-hardening extras the owner had added beyond the brief.
