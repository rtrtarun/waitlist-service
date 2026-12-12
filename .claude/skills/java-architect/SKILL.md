---
name: java-architect
description: Design-first gate for the waitlist feature. Use BEFORE writing code to confirm boundary, model, invariants, and tradeoffs; then hand off to waitlist-design-spec.
---

# Java Architect (project-local)

Do not write code until these are answered in a few lines each:
1. Boundary: one offering, one service class, in-memory. What is explicitly out (catalog, payments, identity, UI, DB, multi-term)?
2. Model: Offering(capacity, prerequisites), Learner(id, completed courses), enrolled set, ordered waitlist.
3. Operations: enroll, drop (and waitlist leave if chosen), query snapshots. Each returns a Result.
4. Invariants: enrolled <= capacity; learner in at most one place; FIFO; failure = no state change; drop+promote atomic.
5. Promotion rule: scan waitlist in order, first eligible gets the seat; ineligible skipped but retained in place.
6. Concurrency: one lock per offering around every public operation. Alternatives considered and rejected: lock-free/CAS (complex), per-list locks (non-atomic drop+promote).
7. Tradeoffs/limits: no persistence, no eligibility-change events, linear scan on promotion.
Output to docs/design-spec.md via the waitlist-design-spec skill. Reject any scope creep (policy engine, Spring, REST).

## Enriched checks
- Patterns: apply result objects, dependency inversion (LearnerDirectory), immutable records, fail-fast validation, explicit lock guard. Omit strategy/policy engine, observer/event bus, singleton, ReadWriteLock, and say so in the spec.
- Java 21: use SequencedSet over LinkedHashSet but never call addFirst/addLast on an element that may already exist (JEP 431 repositions it); do duplicate checks first and use add().
- Locking: ReentrantLock (not synchronized); no I/O or slow calls inside the lock; directory must never call back into the service (no lock-order deadlock).
- Scale-out story (HLD only, not code): DB row lock per offering, replicated read model for prerequisites, outbox for notifications, single-writer partition for hot offerings.
- Document, do not fix, the passive re-qualification limitation.
