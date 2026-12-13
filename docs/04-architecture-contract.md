# Architecture Contract (fixed)

Domain contract. Java 21, Maven, JUnit 5. Package `com.assessment.waitlist`: `api` (LearnerDirectory, LearnerRegistry, CourseOfferingService, StoreReadiness), `model` (EnrollStatus, DropStatus, Learner, OfferingConfig, EnrollResult, DropResult, OfferingSnapshot), `service` (in-memory implementations), `persistence` (PostgreSQL implementations), `http` (adapter), `security` (authentication and authorization), `cli` (demo only). The adapters and security layers (architecture.md, security-design.md) wrap this contract and must not change it.

## Invariants
1. enrolled.size() <= capacity. 2. enrolled and waitlist disjoint, no duplicates. 3. Strict FIFO; skipped learners keep position. 4. Drop + promotion atomic under one ReentrantLock. 5. Failed requests change nothing.

## ID validity
non-null, non-blank, equals its strip(). Invalid -> INVALID_REQUEST (no throw).

## enroll order (under lock)
validate -> ALREADY_ENROLLED / ALREADY_WAITLISTED (1-based position) -> LEARNER_NOT_FOUND -> PREREQUISITE_NOT_MET (missing set; never waitlisted) -> ENROLLED if size < capacity -> WAITLISTED (position = waitlist size).

## drop order (under lock)
validate -> if enrolled: remove, scan waitlist head-to-tail with Iterator, promote first live-eligible (it.remove + enrolled.add), skip+retain others (skippedLearnerIds), DROPPED -> else if waitlisted: REMOVED_FROM_WAITLIST (no promotion) -> else NOT_ENROLLED.

## Concurrency
One ReentrantLock per service; ConcurrentHashMap in InMemoryLearnerDirectory (immutable Learner records). Scaling out would need DB transactions / row locks.

## Test matrix
Config validation, available capacity, full+waitlist positions, duplicates, FIFO promotion, prerequisite failure (open and full), skip-and-retain + requalification, all-ineligible, waitlist drop + tail re-enroll, invalid/repeat drops, CountDownLatch concurrency (20 threads/cap 5; mixed enroll+drop).

## Review traps
finally-unlock; Iterator.remove during promotion; defensive copies; null IDs; strip() vs trim(); real contention via start latch.
