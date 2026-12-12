# Course Waitlist (single offering)

Java 21, Maven, JUnit 5. No Spring, no database, no UI. In-memory store.

## Setup
Install JDK 21 and Maven 3.9+, then verify: `java -version`, `mvn -v`.

## Run
- Tests: `mvn test`
- Demo: `mvn -q compile` then `java -cp target/classes com.assessment.waitlist.cli.WaitlistDemoCli`

## Policy (assumptions)
- Prerequisite: learner must have completed ALL offering prerequisites, evaluated live via `LearnerDirectory` at enroll and at promotion.
- Ineligible learner tries to enroll/join: rejected (`PREREQUISITE_NOT_MET`), never waitlisted.
- Ineligible learner at queue front at promotion time (eligibility changed): skipped, retains position; next eligible is promoted.
- Waitlisted learner dropping: `REMOVED_FROM_WAITLIST`, no promotion. Re-enroll goes to the tail.
- Domain failures return status codes; only invalid config/learner construction throws.

## Docs
`docs/` contains the problem, guide, tooling plan, architecture contract; design spec and AI log are tracked in `docs/design-spec.md` and `docs/ai-use-log.md`.

## Limitations and follow-up risks
- In-memory only: state is lost on restart; no persistence or cross-process locking.
- One coarse lock per offering; fine here, a bottleneck at scale (would need DB transactions / row locks).
- Promotion scans the waitlist linearly (O(n)).
- No event when a waitlisted learner becomes eligible; they are only considered at the next drop.
- Learner IDs must be pre-trimmed; no identity integration.
- A directory failure for one waitlisted candidate during promotion is logged (System.Logger, WARNING) and treated as ineligible-for-now; failures during enroll propagate with no state change.
- Tests have not been executed yet in the authoring environment (no JDK); see AI log.
