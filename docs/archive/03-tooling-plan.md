> **Archived 2026-12-13.** Early tooling plan, replaced by the project's own skills and agents (see [.claude/skills/README.md](../../.claude/skills/README.md)). Kept as a record only.

# Tooling Plan: Skills and Plugins

Findings from searching the local plugin directory cache and the available skill list.

## Already available (no install)
| Skill | Use here? | Why |
|---|---|---|
| `code-review` | Yes | Review diff for correctness/concurrency bugs; record result in AI log |
| `simplify` | Yes | Cleanup after green tests |
| `security-review` | Optional | Minimal attack surface here (in-memory, no I/O) |
| `docx` / `pdf` | If asked | Only to export docs for submission |
| `init` | Done manually | CLAUDE.md already written |
| `skill-creator` | No | Project skills already written |
| `dataviz`, `pptx`, `xlsx`, browser/computer-use, Google, `claude-api`, `loop`, `schedule`, `ship-local`, `steward`, `run` | No | Out of scope (`run` is possible later for a CLI demo) |

## Official plugins worth installing (Anthropic `claude-plugins-official`, found in directory)
Install yourself in an interactive Claude Code session via `/plugin`:
- **jdtls-lsp**: Java language server (diagnostics, navigation). Needs JDK 21 first. Recommended.
- **code-review**, **commit-commands**: only if you put the project in git/GitHub.
- **security-guidance**: optional.
- **Superpowers** (obra, partner-reviewed in the directory): TDD/debugging workflow. Optional; overlaps with `waitlist-java-tdd`.
Not needed: feature-dev, pr-review-toolkit (heavier than this task needs).

## Third-party from the pasted text
`java-core`, `java-spring`, `java-quality`, `java-architect` (`ducpm2303/claude-java-plugins`) were NOT found in the directory, and are Spring-oriented. Skipped installing; instead recreated locally as `.claude/skills/java-core`, `java-architect`, `java-quality` (no Spring). Their useful ideas (design before code, TDD, concurrency review) are covered by the project skills.
A different third-party "Java Backend Skills" plugin exists in the directory but is unreviewed by us and unnecessary.

## Prerequisite
JDK 21 and Maven are not installed on this machine; builds and tests run in Docker.

## Update (current state)
The project skills listed above were later replaced by the owner's own workflow: `task`, `verify`, `tarun-code-review`, `ai-use-log`, plus `implementer` and `reviewer` agents. See `.claude/skills/README.md`.
