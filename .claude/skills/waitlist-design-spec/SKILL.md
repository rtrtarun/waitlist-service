---
name: waitlist-design-spec
description: Produce the short design specification (HLD+LLD) for the course waitlist feature in docs/design-spec.md. Use when asked for the design doc or spec.
---

# Waitlist Design Spec

Write docs/design-spec.md, proportionate (about 1-2 pages), with these sections:
1. Service boundary (one offering; what is out of scope)
2. Data model (Offering, Learner, enrolled set, waitlist queue) and API (methods, Result statuses)
3. Invariants (capacity, uniqueness, FIFO, atomic drop+promote, no state change on failure)
4. Promotion rule (earliest eligible; ineligible skipped and retained; re-checked at promotion time)
5. Concurrency (single lock per offering; why) and persistence (in-memory, lost on restart)
6. Assumptions and tradeoffs (prerequisite rule, waitlisted learner drop, no policy engine)
7. Limitations / follow-up risks
Optionally include one Mermaid sequence diagram for drop->promote. Keep it consistent with the code; read the code before writing.

## Required content (enriched)
docs/design-spec.md must contain, in order: 1 scope table (implemented vs out of scope); 2 assumptions/policy (prerequisite rule, live evaluation, ineligible-on-join, ineligible-at-front = skip-and-retain, waitlist drop, deleted learner, ID validity, failure signalling); 3 HLD component diagram + flows for enroll/drop/getSnapshot; 4 LLD (types table, per-learner state machine, data structures incl. the JEP 431 addLast/addFirst repositioning caution, complexity table, 5 invariants); 5 concurrency (ReentrantLock rationale vs synchronized, non-fair, nothing slow inside the lock, rejected alternatives); 6 patterns applied AND omitted; 7 memory notes (label estimates as estimates); 8 limitations/follow-up risks; 9 multi-node evolution (informational only); 10 test traceability table mapping acceptance criteria to test names.
Rules: every claim must match the code (read it first; list real test names); do not state unmeasured numbers as facts; keep scale-out content clearly labelled out of scope; no personal names or local paths.
