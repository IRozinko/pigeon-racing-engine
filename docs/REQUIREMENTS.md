# Requirements, assumptions and policies

Source of truth: [`TASK.md`](../TASK.md) (original assessment, Ukrainian).
Classification: **E** = explicit in TASK.md, **D** = derived from it, **A** = documented assumption,
**O** = optional enhancement, **X** = out of scope.

## 1. Traceability matrix

Status: **PASS** = verified by the named evidence on the final correction-pass run (see `docs/AI_WORKLOG.md`),
**PARTIAL**, **NOT VERIFIED**, **FAIL**, **OPTIONAL / OMITTED**. Code paths are relative to
`app/src/main/java/club/pigeon/`; tests to `app/src/test/java/club/pigeon/`.

| # | Requirement | Cls | Implementation | Evidence | Status |
|---|---|---|---|---|---|
| R1 | `POST /events`, one JSON event per request, 2xx = accepted, any Content-Type | E | `api/ApiController#ingest`, `ingest/EventParser`, `store/EventStore#append` | `ApiIntegrationTest#endToEndExactResponseShape`, `#anyContentTypeIsAccepted`; `scripts/verify_scenario.py` | PASS |
| R2 | 5 event types with exact field names | E | `ingest/EventParser#parse` | `ApiIntegrationTest#malformedEventsAreRejectedWith400`; `verify_scenario.py` s1–s7 | PASS |
| R3 | `GET /races/{race_id}/results`: bare array `[{ring, speed_m_per_min}]`, fastest first, `entries` ring, 2 decimals | E | `api/ApiController#results`, `domain/ResultEngine` | `ApiIntegrationTest#endToEndExactResponseShape`; `ResultEngineTest.BasicRace`; `verify_scenario.py` shape checks | PASS |
| R4 | Retries / duplicates | E | PKs + `ON CONFLICT DO NOTHING` + semantic compare (`store/EventStore`) | `ApiIntegrationTest#retriesAreIdempotentAndConflictsKeepTheFirstEvent`, `#concurrentDuplicateSubmissionsStoreOneEvent` | PASS |
| R5 | Arbitrary delivery order, late bursts | E | query-time reconstruction (`store/RaceQueryService`) | `ApiIntegrationTest#deliveryOrderDoesNotChangeResults_permutationInvariance` (seed 20261211), `RandomizedOracleTest` (300 scenarios × 3 shuffles), `verify_scenario.py` p1–p3 | PASS |
| R6 | Chronology by `(timer_id, seq)` | E | PK `(timer_id, seq)`; `domain/ClockModel` sorts by seq | `ResultEngineTest.ClockReconstruction#seqOrderNotClockOrderDefinesEpochs` | PASS |
| R7 | Clock resets / judge checks | E | `domain/ClockModel` (epochs, nearest check, bounds; linear passes) | `ResultEngineTest.ClockReconstruction` (15 tests incl. `#largeUncalibratedEpochIsReconstructedInOnePass`), `ApiIntegrationTest#lateCalibrationCorrectsProvisionalResult`, `#latePowerOnInvalidatesPreviouslyTrustedTimestamp` | PASS |
| R8 | Flight = release → first entry after release | E | `domain/ResultEngine#scoreEntry` | `ResultEngineTest.BasicRace#firstEntryStrictlyAfterReleaseCounts` | PASS |
| R9 | Pre-release, repeated, unregistered entries | E | `domain/ResultEngine` | `ResultEngineTest.BasicRace#unregisteredRingsAndOtherRacesAreIgnored` | PASS |
| R10 | Ring replacement (late / never) | E | `domain/RingIdentity` | `ResultEngineTest.RingIdentityRules` (5 tests) | PASS |
| R11 | `docker compose up` starts app + PostgreSQL + simulator | E | `compose.yaml` | clean-clone run (AI_WORKLOG) | PASS |
| R12 | Simulator sends events via the protocol while the app runs | E (P0 per owner) | `simulator/simulator.py` | finite simulator run with self-check, exit status; `simulator/test_simulator.py` | PASS |
| R13 | Data survives `docker compose down` / `up` | E | named volume `pgdata` | `scripts/verify-persistence.sh` | PASS |
| R14 | amd64 + arm64 | E | official multi-arch images only, no platform pin | amd64 executed; arm64 only by image manifests (`docker manifest inspect`), **not executed** | PARTIAL |
| R15 | Local, free images, no keys | E | `compose.yaml` | review of compose files and privacy scan | PASS |
| R16 | Durable before 2xx | D | auto-commit insert before response | `ApiIntegrationTest` (rows read back via JDBC) | PASS |
| R17 | One seasonal dispute: bird reliability | E (choice) | `domain/Reliability`, `GET /birds/reliability` | `ReliabilityTest` (4 tests) | PASS |
| R18 | Diagnostics for unresolved clocks | O | `GET /races/{id}/diagnostics` | `ApiIntegrationTest#lateCalibrationCorrectsProvisionalResult` | PASS |
| R19 | Weather, auth, UI, multi-tenancy | X | — | — | OPTIONAL / OMITTED |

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
| Unresolved arrival vs. "first entry" rule | — | **Deliberate provisional best-available-evidence policy.** A bird is scored on its earliest *resolved* arrival after release. If one of its unresolved arrivals cannot be proven (by `seq` bounds against resolved events of the same timer) to be at/before release or after that arrival, the result is still returned and marked `ARRIVED_PROVISIONAL` in `/diagnostics`; a later `clock_check` can change it. The mandatory result schema has no field for uncertainty, so the flag lives only in diagnostics. No claim is made that this is statistically more likely to be correct than withholding; it is chosen so a result is available and corrects itself when evidence arrives. |
| Recorded arrivals, none resolved after release | — | If an unresolved arrival may be after release → `UNDETERMINED_UNRESOLVED_CLOCK` (not in results; "undetermined" in reliability). If all recorded entries are resolved or provably at/before release → `NO_ARRIVAL`. |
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
