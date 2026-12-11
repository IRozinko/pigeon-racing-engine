# Owner clarifications (verbatim, second message, 2026-12-11 ~21:08 +02:00)

Context: the first execution attempt stopped because `TASK.md` was missing from the repository.
The agent asked for it instead of guessing the protocol field names. The owner replied:

> TASK.md has been added to the repository root. Read it completely and resume execution according to the previously provided Master Execution Prompt.
>
> Additional clarifications:
>
> - The continuously running simulator is a mandatory P0 requirement.
> - Java 21 container-based build and testing are approved. Do not modify the host JDK.
> - Do not inspect unrelated repositories, archives, or files outside the assessment workspace.
> - Prioritize a working end-to-end solution over optional features and extensive documentation.
> - Continue autonomously. Do not restart the planning phase.
> - Preserve the original recorded start time.
> - Do not push to GitHub without explicit approval.
>
> Proceed with implementation.
