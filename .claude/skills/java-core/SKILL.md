---
name: java-core
description: Java 21 idioms and clean-code rules for this project (records, enums, immutability, Optional, no Spring). Use when writing or refactoring any Java class here.
---

# Java Core (project-local)

- Java 21, plain JDK + JUnit 5. No Spring, no Lombok, no DB.
- Value types as `record` (e.g. `Learner(String id, Set<String> completedCourses)`); defensive-copy collections with `Set.copyOf`.
- Result statuses as an `enum` (ENROLLED, WAITLISTED, ALREADY_ENROLLED, ALREADY_WAITLISTED, PREREQUISITE_NOT_MET, NOT_ENROLLED, INVALID_REQUEST, DROPPED); results as a `record Result(Status status, String message, Optional<String> promotedLearnerId)`.
- Business failures return a Result; throw only for programmer errors (e.g. constructor with capacity <= 0).
- Validate inputs at the public method boundary (null/blank ids) before touching state.
- Mutable state is private and never exposed; expose read-only snapshots (`List.copyOf`).
- Waitlist = `LinkedHashMap`/`ArrayList` preserving insertion order (need skip-and-retain, so plain `Queue.poll` is not enough).
- Small methods, intention-revealing names, no commented-out code, no unused abstractions or config flags.
