# AI worklog

Factual log of how AI agents were used. Times are local (+02:00) on 2026-12-11.
Agent: Claude Code (model Claude Opus 5.5) running in VS Code, called "main agent" below.
Subagents were started from the main agent with the Agent tool. They are other instances of the same model
with a narrower brief. They are not independent humans.

| Time | Who | Activity | Outcome / evidence |
|---|---|---|---|
| 21:04 | owner → main agent | Owner supplied the master execution prompt (`docs/prompts/01-master-execution-prompt.md`). | Start time recorded: 21:04:55. |
| 21:05 | main agent | Phase 0 inspection: repo held only `README.md`, so `TASK.md` was missing. Host has JDK 17 (not 21), Docker 29.9 + Compose v5.6, x86_64. | Stopped and asked for `TASK.md` instead of guessing the protocol field names. |
| 21:08 | owner | Added `TASK.md` and clarifications (`docs/prompts/02-owner-clarifications.md`): simulator is P0, Java 21 only inside containers, do not inspect files outside the workspace, no push without approval. | — |
| 21:10 | main agent | Checked image manifests (`docker manifest inspect`): postgres:17-alpine, eclipse-temurin:21-jre, maven:3.9-eclipse-temurin-21 and python:3.12-slim all publish linux/amd64 + linux/arm64. Wrote `docs/REQUIREMENTS.md` with a policy for every ambiguity before writing code. | Policies are the contract for the subagents below. |
