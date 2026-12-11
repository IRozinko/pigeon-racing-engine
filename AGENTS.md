# Agent instructions (canonical)

These are the working rules for any AI agent (or human) changing this repository.

## Source of truth
1. `TASK.md` — the original assessment. Never change the public protocol it defines.
2. `docs/REQUIREMENTS.md` — traceability matrix and the documented policy for every ambiguity.
3. `docs/DECISIONS.md` — architecture decision records.
4. `docs/prompts/` — the human owner's execution instructions, preserved verbatim.

## Layout
- `app/` — Java 21 / Spring Boot modular monolith.
  - `domain/` — pure result engine (no Spring, no SQL). All correctness lives here.
  - `ingest/` — JSON parsing and structural validation of protocol events.
  - `store/` — PostgreSQL append-only event store (JdbcTemplate + Flyway).
  - `api/` — HTTP controllers.
- `simulator/` — Python 3 stdlib timer simulator; talks to the app only over HTTP.
- `scripts/` — reviewer entry points (`verify.sh`, `test.sh`, `verify-persistence.sh`).

## Rules
- Results are reconstructed from stored events at query time. Do not add projections or caches
  that depend on delivery order.
- Timer chronology is `seq` order within a timer. Never sort by `clock` to detect resets.
- Never invent a timestamp: unresolved stays unresolved. Never use server receive time as arrival time.
- Results always print the `entries` ring.
- Every behaviour change needs a test with an independently computed expected value
  (hand calculation in a comment, not a call into production code).
- Build and test only through Docker (`scripts/test.sh`); the host JDK is not required.
- Simulator identifiers start with `SIM-`; verification scenario identifiers start with `VERIFY-`.
- Keep commits small and meaningful; never squash; never push without explicit human approval.
- Record substantial agent work in `docs/AI_WORKLOG.md` factually (no invented reviews or approvals).
