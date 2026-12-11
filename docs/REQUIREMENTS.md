# Requirements, assumptions and policies

Source of truth: [`TASK.md`](../TASK.md) (original assessment, Ukrainian).
Classification: **E** = explicit in TASK.md, **D** = derived from it, **A** = documented assumption,
**O** = optional enhancement, **X** = out of scope.

## 1. Traceability matrix

| # | Requirement | Cls | Implementation | Verification | Status |
|---|---|---|---|---|---|
| R1 | `POST /events`, one JSON event per request, 2xx = accepted | E | `api/EventController`, `ingest/EventParser`, `store/EventStore` | `ApiIntegrationTest`, `scripts/verify.sh` | done |
| R2 | Event types `race`, `arrival`, `power_on`, `clock_check`, `ring_replaced` with exact field names | E | `ingest/EventParser` | `EventParserTest`, `ApiIntegrationTest` | done |
| R3 | `GET /races/{race_id}/results` → bare array `[{ring, speed_m_per_min}]`, fastest first, ring from `entries`, speed rounded to 2 decimals | E | `api/RaceController`, `domain/ResultEngine` | `ResultEngineTest`, `verify.sh` | done |
| R4 | Retries: the same event may arrive several times | E | DB primary keys + `ON CONFLICT DO NOTHING` + semantic comparison | `ApiIntegrationTest` (sequential + concurrent duplicates) | done |
| R5 | Arbitrary delivery order; timers may burst hours later | E | Nothing derived at ingest time; results reconstructed at query time | `PermutationInvarianceTest`, `verify.sh` (shuffled) | done |
| R6 | `(timer_id, seq)` unique; `seq` grows within a timer | E | PK `(timer_id, seq)`; engine orders by `seq`, never by `clock` | `ClockReconstructionTest` | done |
| R7 | Clock correct before first power loss; reset → `power_on`; later `clock_check` | E | `domain/ClockModel` (epochs split by `power_on` in `seq` order) | `ClockReconstructionTest` | done |
| R8 | Flight time = release → **first** entry after release | E | `ResultEngine` (earliest corrected arrival strictly after release) | `ResultEngineTest` | done |
| R9 | Timer records pre-release, repeated, unregistered entries | E | filtered in `ResultEngine` | `ResultEngineTest` | done |
| R10 | Ring replacement, possibly late or never sent; not during races | E | `domain/RingIdentity` (union of replacement graph) | `RingIdentityTest`, `ResultEngineTest` | done |
| R11 | `docker compose up` starts app + PostgreSQL + simulator | E | `compose.yaml` | clean-clone run | see report |
| R12 | Simulator sends events through the same protocol while app runs | E (P0 per owner) | `simulator/simulator.py` | compose logs, simulator self-check | see report |
| R13 | Data survives `docker compose down` / `up` | E | named volume `pgdata` | `scripts/verify-persistence.sh` | see report |
| R14 | amd64 + arm64 | E | multi-arch official images only, no `platform:` pin | manifest inspection (arm64 not executed) | partial |
| R15 | Local, free images, no keys | E | compose defaults | review | done |
| R16 | Durable before 2xx | D | insert committed before response | integration test | done |
| R17 | Results independent of delivery order | D | query-time reconstruction | permutation test | done |
| R18 | One seasonal dispute closed well | E (choice) | bird reliability `GET /birds/reliability` | `ReliabilityTest` | see report |
| R19 | Unresolved-clock diagnostics | O | `GET /races/{id}/diagnostics` | integration test | see report |
| R20 | Weather, auth, UI, multi-tenant | X | — | — | omitted |

## 2. Ambiguities and the policy chosen

| Topic | What the protocol gives | Policy (A) |
|---|---|---|
| Timestamp format | ISO 8601 UTC, e.g. `2026-06-01T07:12:30Z` | Accept any ISO-8601 instant with `Z` or offset, fractional seconds kept (nanosecond precision). A value without offset is read as UTC. |
| Timer chronology | `seq` grows | Timer history is ordered by `seq` only. HTTP order and raw `clock` order are ignored. Gaps in `seq` are allowed (protocol says "grows", not "+1"). |
| Epochs | `power_on` after each reset | Epoch 0 = events before the first `power_on` (by seq). Each `power_on` opens a new epoch that contains itself and following events up to the next `power_on`. |
| Epoch 0 offset | "before first power loss the clock is correct" | Offset 0. A `clock_check` in epoch 0 is **not** used to shift time; a non-zero one is reported as an anomaly (it is evidence of an undelivered `power_on`). |
| Calibration | `clock_check` = (`clock`, `true_time`) | `offset = true_time − clock`, applied to every event of the same timer **and** epoch, before or after the check (clock rate is correct). Never crosses a `power_on`. |
| Several checks in one epoch disagree | not covered | For each event use the nearest check **preceding** it by `seq` in that epoch, else the nearest following one. No averaging. Disagreement is reported in diagnostics. |
| Epoch without any check | not covered | Times are **unresolved**; no time is invented; server receive time is never used. |
| Unresolved arrival vs. "first entry" rule | — | A bird is scored on its earliest **resolved** arrival after release. If an unresolved arrival of that bird cannot be proven (by `seq` bounds between resolved neighbours of the same timer) to be before release or after that arrival, the result is still returned but marked `ARRIVED_PROVISIONAL` in `/diagnostics`. *Changed after red-team review:* the first version withheld such birds. Withholding is wrong whenever the unresolved entry was not first, and scoring is wrong only when it was. |
| Does a `clock_check` set the clock? | "суддя звіряє годинник" (= compares) | **No.** The check is a comparison; the timer keeps its wrong clock, so the offset also applies to later events of the epoch. If judges did set the clock, post-check events would need offset 0. That reading is rejected because "звіряє" means compare, and the protocol never says that the clock changes. |
| Arrival ↔ race | `arrival.race_id` | An arrival counts only for the race named in its `race_id`. An arrival with `race_id` null or absent is accepted (2xx) and stored but never scored. |
| Release boundary | "first entry after release" | Arrival must be strictly after `release_at`; duration ≤ 0 is excluded. No race cutoff (none in protocol). |
| Timer ↔ loft | not given | Not assumed. Distance comes from the entry's `loft_id` via `distances_m`. Entry with no distance for its loft is excluded (diagnostic). |
| Ring identity | `ring_replaced(old,new)` without timestamp; never during races | Rings joined by replacements form one bird (connected component, undirected). Handles chains, reverse order, duplicates, cycles. An arrival matches an entry if its ring is in the entry ring's component. Exact ring match wins; if a non-exact ring matches several entries of the same race it is ignored (no double counting). Response always uses the `entries` ring. |
| Conflicting successors/predecessors | not covered | Still merged (rings are globally unique physical objects, so a shared ring means the same bird); reported as anomaly in `/races/{id}/diagnostics`. |
| Same bird entered twice in one race | not covered | Each entry only gets arrivals with its exact ring or unambiguous component matches; one arrival is never used for two entries. |
| Speed | `distance / time`, m/min, 2 decimals | `distance_m × 60 / seconds` with `BigDecimal` (nanosecond durations). Ranking uses full precision; output `HALF_UP` to 2 decimals as JSON number. Exact tie → `ring` ascending. |
| Duplicate timer event, same content | retries | 200, no change. Content compared semantically (parsed values, not raw text). |
| Same `(timer_id, seq)`, different content | protocol says unique | **First accepted wins**; 409 Conflict, original kept. |
| Race re-sent with different content | — | First accepted wins; 409. (No version field to order corrections; delivery order is arbitrary.) |
| `ring_replaced` duplicate | retries | Idempotent on `(old_ring, new_ring)`. `old == new` → 400. |
| Race arrives after its arrivals | arbitrary order | Supported; arrivals are stored regardless of race existence. |
| Unknown race in GET | — | 404 with JSON error. Known race without valid arrivals → `[]`. |
| Malformed event | — | 400 `{"error": "..."}`; unknown fields ignored, no extra mandatory fields. Also 400: trailing garbage after the JSON object, NUL characters, timestamps outside 1900..2200 (these previously caused 500s). `seq` may be an integer, an integral decimal (`4.0`) or a numeric string. |
| Content-Type of `POST /events` | not specified | Any. The raw body is read, so `curl -d` (form-urlencoded) and `text/plain` work. *Fixed after review:* both reviewers found that form-urlencoded bodies were mangled. |
| Timestamp formats | ISO 8601 UTC | Extended format with seconds (`2026-06-01T07:12:30Z`, fractions, `±hh:mm` offsets, no offset → UTC). Not accepted: missing seconds, `+0300`, basic format. |
