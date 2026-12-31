# Design Specification: Course Offering Waitlist Service

Stack: Java 21, Maven, JUnit 5. Scope: one course offering.

This is the **core domain and in-memory reference specification**: policy, invariants, concurrency and the domain tests. The HTTP adapter, PostgreSQL store and Docker packaging that wrap this core are documented in `architecture.md`; authentication and authorization in `security-design.md`. Those layers must not change anything specified here.
Companion docs: `04-architecture-contract.md` (fixed contract), `ai-use-log.md`, `README.md`.

## 1. Scope and boundaries

| Dimension | Implemented now | Out of scope (production evolution, see section 9) |
|---|---|---|
| Domain | One offering (`CourseOfferingService`), read-only `LearnerDirectory` | Multi-offering registry, terms, catalog, prerequisite graphs |
| Persistence | In-memory reference implementation, plus PostgreSQL behind the same interface (see architecture.md) | Audit log (versioned Flyway migrations are built, H2-04) |
| Concurrency | In-memory: one `ReentrantLock` per offering. PostgreSQL: one transaction holding `FOR UPDATE` on the offering row | Partitioned ownership for hot offerings |
| Eligibility | Fixed policy: reject on join, skip-and-retain on promotion | Configurable rules, external transcript service |
| Interface | Java API, demo CLI, HTTP API with OpenAPI contract, bearer JWT authentication with RBAC + ownership (security-design.md, tasks S1; implemented in a wrapper, so this core is unchanged) | gRPC, async notifications |

## 2. Key assumptions and policy (stated as the task requires)

1. **Prerequisite rule:** a learner is eligible iff they have completed **all** offering prerequisites (`prerequisites subset of completedCourses`). An empty prerequisite set means everyone is eligible.
2. **Live evaluation:** eligibility is read from `LearnerDirectory` at `enroll` time and again at promotion time, so a transcript change while waiting is honored.
3. **Ineligible learner requests enrollment:** rejected with `PREREQUISITE_NOT_MET` and the missing set; never enrolled and never waitlisted, whether seats are open or not.
4. **Ineligible learner reaches the front of the queue (eligibility lost while waiting):** **skipped and retained**. They keep their exact FIFO position; the next eligible learner is promoted; they are reconsidered at every later promotion and win it if they have regained eligibility (ahead of anyone who joined after them). The queue is never blocked and nobody is silently removed.
5. **Waitlisted learner drops:** `REMOVED_FROM_WAITLIST`; no seat opened so no promotion. Re-enrolling joins the **tail**.
6. **Learner removed from the directory while waitlisted:** treated as ineligible (skip-and-retain); no exception.
7. **Identifiers:** a learner id is non-null, non-empty, has no leading or trailing whitespace and contains no ISO control character (`Character.isISOControl`: U+0000-U+001F, U+007F-U+009F) anywhere (owner decision O6). Whitespace means `Character.isWhitespace` or `Character.isSpaceChar`, so NBSP and every other Unicode space or separator counts; the token `sub` uses the same padding predicate. Inner spaces (NBSP included) and zero-width characters such as U+200B are valid. Invalid IDs return `INVALID_REQUEST` (no throw), which also prevents `"s1"` vs `" s1 "` silent duplicates. Ids are compared exactly, with no case folding or other normalization: `"ada"` and `"Ada"` are two learners. Course ids are compared exactly too; `PREREQUISITES` is split on commas, each part is stripped, empty parts are ignored and duplicates count once. Ids stored before O6: architecture.md.
8. **Directory failure:** a runtime failure of the directory for one waitlisted candidate during promotion is logged via `System.Logger` and treated as not-eligible-now (skip-and-retain), so a freed seat is never lost and the drop still completes. A failure during `enroll` propagates before any mutation.
9. **Failure signalling:** expected domain outcomes are status codes in result records. `IllegalArgumentException` is thrown only for invalid `OfferingConfig` / `Learner` construction or updating an unregistered learner in the in-memory directory (setup errors).

## 3. High-level design

```text
Callers (tests / demo CLI)  enroll | drop | getSnapshot
            |  depends on interface only
            v
<<interface>> CourseOfferingService (api)
            ^ implements
InMemoryCourseOfferingService (service)
   ReentrantLock (one per offering)
   enrolled : SequencedSet<String>   (LinkedHashSet)  invariant: size <= capacity
   waitlist : SequencedSet<String>   (LinkedHashSet)  invariant: strict FIFO
   atomic drop + promotion of earliest live-eligible waitlisted learner
            |  live prerequisite lookup
            v
<<interface>> LearnerDirectory (api)
            ^ implements
InMemoryLearnerDirectory (service)  ConcurrentHashMap<String, Learner>
```

Boundary rule: capacity checks, eligibility, FIFO ordering, promotion and locking live only in `InMemoryCourseOfferingService`. Callers see immutable records and never the internal collections.

### Request flows

**enroll(learnerId)**: validate ID (outside the lock, touches no state) -> lock -> already enrolled? -> already waitlisted (return original 1-based position)? -> directory lookup (`LEARNER_NOT_FOUND`) -> missing prerequisites (`PREREQUISITE_NOT_MET`) -> `ENROLLED` if `size < capacity` -> otherwise append to tail, `WAITLISTED` with position = waitlist size.

**drop(learnerId)**: validate ID -> lock -> if enrolled: remove, then scan waitlist head to tail with an `Iterator`; first live-eligible learner is unlinked with `it.remove()` and added to `enrolled`; ineligible learners seen first are recorded in `skippedLearnerIds` and left in place; result `DROPPED` (promoted id empty if none eligible, seat stays open) -> else if waitlisted: `REMOVED_FROM_WAITLIST` -> else `NOT_ENROLLED` with no change.

**getSnapshot()**: lock -> copy both sets into lists -> `availableSeats = capacity - enrolled.size()`.

## 4. Low-level design

### 4.1 Types

| Type | Purpose |
|---|---|
| `EnrollStatus` | ENROLLED, WAITLISTED, ALREADY_ENROLLED, ALREADY_WAITLISTED, PREREQUISITE_NOT_MET, LEARNER_NOT_FOUND, INVALID_REQUEST |
| `DropStatus` | DROPPED, REMOVED_FROM_WAITLIST, NOT_ENROLLED, INVALID_REQUEST |
| `Learner` (record) | id + immutable `completedCourses` (`Set.copyOf`), validated in compact constructor |
| `OfferingConfig` (record) | id, capacity >= 1, immutable prerequisites, validated |
| `EnrollResult` / `DropResult` (records) | status, learner id, waitlist position / promoted + skipped ids, human-readable reason |
| `OfferingSnapshot` (record) | id, capacity, enrolled ids, waitlist ids, available seats (immutable lists) |

### 4.2 Per-learner state machine

```text
NOT_PRESENT --enroll (eligible, seat free)--> ENROLLED
NOT_PRESENT --enroll (eligible, full)-------> WAITLISTED
WAITLISTED  --promoted on another's drop----> ENROLLED   (only if live-eligible)
WAITLISTED  --drop-------------------------> NOT_PRESENT (REMOVED_FROM_WAITLIST)
ENROLLED    --drop-------------------------> NOT_PRESENT (may promote someone)
any state   --repeat enroll / invalid / unknown--> unchanged state, status code
```

### 4.3 Data structures

- `SequencedSet<String>` backed by `LinkedHashSet`: uniqueness, O(1) contains/add/remove, stable insertion order, and `Iterator.remove()` for removal mid-queue without index shifting. A plain `Queue` was rejected because it cannot skip-and-retain.
- **Java 21 caution (JEP 431):** on `LinkedHashSet`, `addFirst`/`addLast` on an element already present *moves* it. The service therefore always runs duplicate checks first and uses plain `add`, which never repositions.
- `ConcurrentHashMap<String, Learner>` with immutable `Learner` values: lock-free reads, and since the directory never calls into the offering service, no lock-ordering deadlock is possible.

### 4.4 Complexity (C capacity, W waitlist size, P prerequisites, S skipped)

| Operation | Time | Notes |
|---|---|---|
| enroll (enrolled / waitlisted / rejected) | O(P) | hash lookups O(1), subset check O(P) |
| enroll (already waitlisted) | O(W) | linear scan for 1-based position |
| drop enrolled | O((S+1) * P), worst O(W * P) | worst case only when everyone waiting is ineligible |
| drop waitlisted | O(1) | |
| drop absent / invalid | O(1) | no mutation |
| getSnapshot | O(C + W) | defensive copy |

### 4.5 Invariants (asserted in tests)

1. `0 <= enrolled.size() <= capacity`.
2. `enrolled` and `waitlist` are disjoint, with no duplicates in either.
3. FIFO: if A joined before B, A stays ahead of B across all operations, including skips.
4. Atomic drop + promotion: no caller observes a free seat while a live-eligible learner waits. Caveat: a skipped learner who regains eligibility is only considered at the next drop (section 8).
5. Failure atomicity: every non-success status (`INVALID_REQUEST`, `LEARNER_NOT_FOUND`, `PREREQUISITE_NOT_MET`, `ALREADY_*`, `NOT_ENROLLED`) performs zero mutation.

## 5. Concurrency approach

- One `ReentrantLock` per `InMemoryCourseOfferingService`, each public operation using `lock(); try { ... } finally { unlock(); }`. This makes every check-then-act (capacity check + insert, remove + promote) atomic.
- `ReentrantLock` over `synchronized`: explicit scope, `tryLock`/interruptible options for future load shedding, and no virtual-thread carrier pinning on Java 21-23 if blocking work is ever added (fixed in Java 24, JEP 491). Non-fair (default) for throughput; FIFO fairness is an application-level property of the waitlist, not of thread scheduling.
- Nothing slow or external runs inside the lock; the directory lookup is an in-memory map read.
- Per-offering locks mean no contention across offerings if many services exist in one JVM.
- Rejected alternatives: lock-free/CAS (compound invariants make it error-prone), separate locks per set (drop + promote not atomic), `ReadWriteLock` (snapshot reads are cheap and rare; extra complexity for no gain).

## 6. Patterns applied and omitted

Applied: result objects (domain outcomes are not exceptions); dependency inversion via `LearnerDirectory` (makes live eligibility changes testable and swappable); immutable records and defensive copies; fail-fast compact-constructor validation; explicit critical-section guard.
Omitted on purpose: strategy/policy engine (forbidden by the task), observer/event bus (promotion is visible in `DropResult`), singleton (breaks parallel tests), read-write lock.

## 7. Memory and resources

State is proportional to current learners only: two linked hash sets of ids plus the directory map. Removing a learner unlinks their entry immediately; there is no history or tombstones. Rough order of magnitude is a few hundred bytes per learner across the structures (not measured; treat as an estimate, so tens of thousands of learners fit in a small heap). `getSnapshot()` allocates O(C + W) on demand; hot polling of huge offerings should use a counts-only method in a production API. An optional `maxWaitlistSize` would be a backpressure option in production; it is not implemented because the task does not ask for it.

## 8. Limitations and follow-up risks

1. **Passive re-qualification:** if a skipped learner regains eligibility while a seat is open, nothing promotes them until the next drop. If that learner calls `enroll`, the result is `ALREADY_WAITLISTED` with their position: the check order in section 4 finds them on the waitlist before it looks at seats, and they keep their place. A new eligible learner who enrolls in the meantime takes the open seat. Both cases are tested in the shared suite. Production would sweep waitlists on a `TranscriptUpdated` event. Since 2026-12-31, staff can call `fillOpenSeats` (`POST /v1/offering/promotions`) to give open seats to eligible waitlisted learners in queue order, under the same lock.
2. **Position lookup is O(W)** for `ALREADY_WAITLISTED`; fine in memory, would need an indexed structure at scale.
3. **Volatile state (in-memory reference implementation):** lost on restart. The PostgreSQL implementation (architecture.md) persists state behind the same interface.
4. **Capacity change (added 2026-12-31):** `changeCapacity` sets a new capacity and fills the new seats from the waitlist in the same lock or transaction, with skip-and-retain. A capacity below the enrolled count is refused (`BELOW_ENROLLED`), so a change never removes an enrolled learner.
5. **Linear promotion scan** if many head-of-queue learners are ineligible.
6. **Directory vs service race:** a learner's eligibility can change between the directory read and the seat assignment; accepted because both happen within the same lock acquisition and eligibility is a point-in-time check.
7. **Verification status:** the full suite of 734 tests passes in Docker (`bash scripts/test.sh`, `Failures: 0, Errors: 0, Skipped: 0`, `master` after the external review fixes (2026-12-28)), including the shared suite against PostgreSQL; the end-to-end suite runs in CI on the built image. The shared domain suite described in this document keeps its 20 original tests on each store; 14 paging and summary, 4 self-status, 2 learner id rule and 5 edge-case tests were added beside them, with 3 in-memory-specific and 2 PostgreSQL-specific tests, and it is also run as model-based properties against a reference model. See architecture.md section 12 for the breakdown and ai-use-log Entry 2 for the original 46-test run.

## 9. Evolution to a multi-node system (informational, not implemented)

Interfaces stay the same. Persist `offerings`, `enrollments` (unique on offering+learner) and `waitlist` (monotonic sequence per offering, indexed for FIFO). Replace the in-memory lock with a transaction that locks the offering row (`SELECT ... FOR UPDATE`), giving identical per-offering serialization across nodes. Avoid calling external services while holding the row lock: keep a locally replicated read model of completed courses fed by events. For flash-crowd hot offerings, route by offering id to a single writer partition. Write promotion notifications to an outbox table in the same transaction for at-least-once delivery.

## 10. Test traceability

| Acceptance criterion | Tests in `CourseOfferingServiceTest` |
|---|---|
| 1 Enroll with capacity and prerequisites | `eligibleLearnerEnrollsWhenSeatsAvailable` |
| 2 Full -> waitlist once, no duplicates | `learnersBeyondCapacityAreWaitlistedWithPositions`, `duplicateEnrollmentsCreateNoDuplicateRecords` |
| 3 Drop promotes earliest eligible | `dropPromotesEarliestWaitlistedLearner`, `dropWithEmptyWaitlistOpensSeat` |
| 4 Ineligible not enrolled/promoted, policy consistent | `ineligibleLearnerIsRejectedWhenSeatsOpenOrFull`, `ineligibleLearnerAtFront...`, `whenEveryWaitlistedLearnerIsIneligible...`, `removedLearnerOnWaitlistIsSkipped`, `directoryFailureForOneCandidate...` |
| 5 Invalid requests and repeated drops are clean | `invalidIdsReturnInvalidRequest...`, `unknownAndRepeatedDrops...`, `droppingWaitlistedLearner...` |
| 6 Concurrency | `concurrentEnrollsRespectCapacity`, `concurrentEnrollAndDrop...` (start-latch contention) |
| Model validation | `invalidConfigIsRejected`, `invalidLearnerIsRejected`, `directoryDefensivelyCopiesCompletedCourses`, `updatingUnregisteredLearnerThrows`, `snapshotIsImmutable` |
