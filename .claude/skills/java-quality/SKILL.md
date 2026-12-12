---
name: java-quality
description: Concurrency, correctness and test-quality review checklist for the waitlist Java code. Use before declaring a feature done or when reviewing AI-generated code.
---

# Java Quality Review (project-local)

Check each item and note findings in docs/ai-use-log.md:
**Concurrency**
- Every public method takes the same lock; no state read/written outside it.
- Drop and promotion occur in one critical section; no intermediate visible state.
- No lock held while calling out to unknown code; no nested locks.
- Returned collections are copies, not live views.
**Correctness**
- Capacity check uses `>=`/`<` correctly (off-by-one test at capacity-1, capacity, capacity+1).
- Duplicate checks cover enrolled AND waitlist before any mutation.
- Skipped ineligible learners keep original order; promoted learner removed exactly once.
- Failed paths mutate nothing (verify with before/after snapshots).
**Tests**
- One behavior per test, descriptive names, no sleeps; concurrency test uses CountDownLatch/ExecutorService and asserts invariants (exactly capacity enrolled, no duplicates).
- Mutate the code (e.g. remove the lock, change FIFO) and confirm a test fails.
**AI-output review**
- Treat suggestions as untrusted: read every line, run `mvn test`, then run `/code-review high`.

## Enriched checks
- No addFirst/addLast on sequenced sets for existing members; promotion uses Iterator.remove, never waitlist.remove inside for-each.
- Validate ID before using it as a collection key; null must never reach contains/remove.
- Tests assert invariants after every concurrent step and use a ready/start latch so threads truly contend.
- Spec-to-code audit: every statement in docs/design-spec.md (statuses, complexity, test names) must match the code; fix whichever is wrong.
- Verification honesty: never mark verification done unless `mvn test` output was actually seen; paste the pass/fail summary into docs/ai-use-log.md.
