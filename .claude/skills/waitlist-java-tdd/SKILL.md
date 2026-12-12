---
name: waitlist-java-tdd
description: Implement or change the course waitlist Java service using strict red-green-refactor with JUnit 5. Use when writing enroll/drop/promotion code or tests in this project.
---

# Waitlist Java TDD

1. Read CLAUDE.md policy and invariants. Do not widen scope (no Spring/DB/UI/policy engine).
2. Pick ONE acceptance criterion (docs/01-problem-statement.md). Write a failing JUnit 5 test first; run `mvn test` and confirm it fails for the right reason.
3. Write the minimum code to pass; run again.
4. Refactor; keep the service API: `enroll(learnerId)`, `drop(learnerId)` returning a `Result` (status enum + message + affected learner ids).
5. After each criterion, assert invariants in a helper: enrolled<=capacity, no learner in both lists or twice, waitlist order preserved.
6. Required tests: capacity available, full->waitlist, duplicate enroll/join, FIFO promotion, prerequisite failure, ineligible-at-front skipped+retained, invalid drop, repeated drop, invalid input, concurrency (N threads, M seats -> exactly M enrolled, rest waitlisted, no duplicates).
7. Review any AI-generated code line by line before keeping it; then record it via the ai-use-log skill.
