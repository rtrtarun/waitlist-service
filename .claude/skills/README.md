# Skills and agents

Workflows for contributors and AI agents. Project rules in `CLAUDE.md` and `docs/implementation/README.md` take precedence over any skill.

| Skill | Use when |
| --- | --- |
| [task](task/SKILL.md) | Handing a task ID (for example S1-02) to the implementer |
| [verify](verify/SKILL.md) | Running the definition-of-done checks in Docker |
| [tarun-code-review](tarun-code-review/SKILL.md) | Reviewing a diff or branch. Its checklist is Python-flavoured: apply the Java equivalents and mark Python-only items N/A |
| [ai-use-log](ai-use-log/SKILL.md) | Recording every AI-assisted step in `docs/ai-use-log.md` (an assessment deliverable) |

| Agent | Role |
| --- | --- |
| [implementer](../agents/implementer.md) | Sonnet. Builds one task from its brief and reports back |
| [reviewer](../agents/reviewer.md) | Opus, read-only. Reviews Careful tasks and finished branches |

## Sources
- `task`, `verify`, `implementer`, `reviewer`: adapted from the owner's taskify repo for this project.
- `tarun-code-review`: the owner's skill, copied unchanged.
- `ai-use-log`: written for this repo.
- Removed (superseded by the above and by `docs/implementation/README.md` section 6): `java-architect`, `java-core`, `java-quality`, `waitlist-design-spec`, `waitlist-java-tdd`.
