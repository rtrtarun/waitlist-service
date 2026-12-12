---
name: task
description: Hand one course-waitlist task ID (for example S1-02) to the implementer agent using the brief template. Use when the user asks to start, dispatch, or build a task or milestone.
argument-hint: <task ID, e.g. S1-02>
---

Task: $ARGUMENTS

1. Find the task row in `docs/implementation/README.md` section 4. If there is no such row, say so and ask what to build. Note its level (Routine, Careful, Owner) and its "After" column.
2. Stop and ask the user if the level is Owner, if an "After" task is not done (section 7), or if the task depends on an open owner action in section 2.
3. Create or confirm the milestone branch, for example `feature/s1-auth`. Independent tasks may run as a parallel wave, each in its own worktree on `task/<ID>` (implementation README section 5); otherwise one agent at a time in the main checkout.
4. Dispatch the `implementer` agent with the brief from section 5, naming this task ID. For a Careful task, dispatch it with a stronger model and add the Careful line from section 5.
5. When it reports back, run the `verify` skill yourself. Do not trust a reported pass without seeing the output.
6. For a Careful task, have the `reviewer` agent check the change. Fix or record every finding.
7. Update section 7 (progress) and record any departure in section 8. Make sure the implementer added an `ai-use-log` entry.
8. Rebase the task branch onto the top of the PR stack, push it, and open its PR with `--base <branch below>` (stacked PRs, implementation README section 5); never merge. Commit messages carry no attribution trailer. Report: the commits, the verify output, review findings, and what was not verified.
