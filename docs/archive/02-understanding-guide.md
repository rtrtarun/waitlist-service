> **Archived 2026-12-13.** Early interpretation of the assignment, written before the design. Superseded by [design-spec.md](../design-spec.md) (policy and invariants) and [submission.md](../submission.md) (compliance). Kept as a record of the starting point; do not follow it where it differs.

# Understanding the Assignment

## In one sentence
Build a tiny, correct enrollment service for **one course**: students enroll until capacity, extras go on a FIFO waitlist, and when someone drops, the first *eligible* waitlisted student is promoted. Then prove it with tests and document how you used AI.

## What is actually being graded
Not feature count. The evaluators look for:
1. **Correctness** of capacity and queue behavior (never over capacity, no duplicates, strict FIFO).
2. **Focused tests** that map to the acceptance criteria.
3. **Clear assumptions** (the policy decisions below).
4. **Honest AI usage record**: prompts, what AI said, what you accepted/edited/rejected, how you verified.
5. **Proportionate docs**: short design spec, run instructions, limitations.

## The starter project
None was supplied (the folder was empty), so the PDF's fallback applies: *a small service or CLI prototype with an in-memory store*. No frontend, no DB.

## Decisions you must make and write down
| Decision | Options | Suggested choice |
|---|---|---|
| Prerequisite rule | e.g. learner must have completed a set of course IDs | Learner has a set of `completed` courses; the offering has `prerequisites`; eligible iff prerequisites ⊆ completed. |
| Ineligible learner at front of queue | **Skip** (stay in queue, next eligible gets the seat) vs **Remove** vs **Block** the queue | **Skip and retain** position: they remain waiting, keep their original place, and are promoted later if they become eligible. Never block the queue. |
| Ineligible learner tries to join | Reject vs allow onto waitlist | **Reject** up front (criteria 4: not enrolled or promoted), so the waitlist only holds eligible-at-join learners; still re-check at promotion time since eligibility can change. |
| Already enrolled / already waitlisted request | Error vs idempotent | Return a clear `ALREADY_ENROLLED` / `ALREADY_WAITLISTED` result; no new records. |
| Drop of a non-enrolled learner / repeat drop | Error vs no-op | Clear `NOT_ENROLLED` result, state unchanged. Decide if a waitlisted learner dropping means leaving the waitlist (reasonable extension, state it). |
| Invalid input | empty ID, unknown learner | Clear `INVALID_REQUEST` result. |

## Core invariants (what tests should defend)
- `len(enrolled) <= capacity` always.
- A learner appears at most once across enrolled + waitlist.
- Waitlist order = order of join time (FIFO); promotion picks the earliest *eligible*.
- Failed/invalid operations leave state unchanged.
- Drop + promotion is atomic (seat never visible as free while someone eligible waits).

## Concurrency
Without a starter, there is no existing locking pattern to preserve. If you use a threaded service, guard state with one lock (`threading.Lock`) around each operation, and add one focused test: many threads enrolling into a course with N seats ends with exactly N enrolled and the rest waitlisted, no duplicates. If it's single-threaded CLI, state that explicitly as an assumption.

## Test checklist (maps to criterion 6)
- [ ] Enroll with capacity available
- [ ] Enroll when full → waitlisted
- [ ] Duplicate enroll / duplicate waitlist join
- [ ] FIFO promotion on drop
- [ ] Prerequisite failure (enroll and waitlist)
- [ ] Ineligible learner at queue front skipped, next eligible promoted, skipped learner retained
- [ ] Invalid drop, repeated drop
- [ ] Concurrency test (optional but encouraged)

## Deliverables checklist
- [ ] Runnable code + tests
- [ ] Design spec (service boundary, data/API, invariants, promotion rule, concurrency, assumptions/tradeoffs)
- [ ] AI prompt & use record (prompt, response summary, accepted/edited/rejected, files affected, verification)
- [ ] Setup/run instructions incl. test command
- [ ] Limitations / follow-up risks

## Suggested plan
1. Write down assumptions (above table).
2. Pick a language (Python + pytest is the lightest) and define `Offering` state: capacity, prerequisites, enrolled list, waitlist deque.
3. Implement `enroll`, `drop`, `_promote` returning structured result objects.
4. Write tests per checklist; use AI to propose edge cases, then review them.
5. Keep a running log of every AI prompt and your accept/edit/reject decision as you go (don't reconstruct afterward).
6. Write the short design spec and limitations.

## Notes
- Don't put secrets or personal data in prompts you log.
- `Course-Registration-Rubric-Score.md` is referenced but not provided; ask for it if you can.
