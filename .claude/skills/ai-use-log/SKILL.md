---
name: ai-use-log
description: Append an entry to docs/ai-use-log.md recording an AI-assisted step (prompt, response summary, accepted/edited/rejected, files, verification). Use after any AI-assisted change in this project.
---

# AI Use Log

Append to docs/ai-use-log.md (create with a header if missing). One entry per step:

## Entry N: <activity>
- **Prompt** (sanitized, no secrets/personal data):
- **AI response summary:**
- **Decision:** Accepted | Edited | Rejected, and why
- **What I changed:**
- **Files/decisions informed:**
- **Verification:** exact command + result (e.g. `mvn test` -> N passed), plus manual review notes

Be candid: include rejected suggestions and bugs the AI introduced. Do not reconstruct entries after the fact.
