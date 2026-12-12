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
