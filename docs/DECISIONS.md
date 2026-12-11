# Architecture decisions

Short ADRs. The policy for each protocol ambiguity is in [REQUIREMENTS.md](REQUIREMENTS.md) §2.

## ADR-1 Modular monolith: Java 21 + Spring Boot + PostgreSQL
**Context.** One club, a season of races, a few dozen timers. The load is small. Correctness under faulty
delivery is what gets evaluated.
**Decision.** One Spring Boot service in four packages: `domain` (pure engine, no framework), `ingest`
(parsing and validation), `store` (JdbcTemplate + Flyway) and `api`. PostgreSQL is the only infrastructure.
**Alternatives.** Microservices, Kafka or Redis (they add failure modes and need hours of setup, and solve nothing
at this scale). SQLite (not a separate database service, and TASK.md asks for one). An ORM (it hides the
SQL that does the idempotency work).
**Trade-offs.** Spring adds startup time and image size (measured on the development machine: app image
344 MB, container reported healthy about 6 s after start). In return the stack is one that most reviewers know.
**Consequences.** All domain logic can be tested without Spring or a database. The 300-scenario randomized
oracle test ran in 0.25 s (measured, surefire report).

## ADR-2 Immutable event store with reconstruction at query time
**Context.** Events arrive in any order, possibly hours late. A late `power_on`, `clock_check` or
`ring_replaced` changes the meaning of events that arrived earlier.
**Decision.** Store every accepted event as it arrived (three append-only tables, original JSON in `payload`).
Compute results on every `GET` from the full event set inside one `REPEATABLE READ` snapshot.
Nothing is derived at ingest time.
**Alternatives.** Incremental projections updated on ingest. That needs every late event to invalidate and
recompute earlier conclusions, which is exactly where order-dependent bugs hide.
**Trade-offs.** Each results query re-reads the full histories of the timers involved in the race. For one club
(estimate: about 10^4 events per season) this is expected to be cheap. It is **not benchmarked**; the only evidence
is a unit test with a 100 000-event epoch that completes inside the normal test run. `ClockModel` is
O(n log n) per timer (sort plus linear passes).
**Consequences.** Results depend only on the set of events, not on arrival order (tested by permutation
tests). A delayed event automatically corrects an earlier provisional result.
**At larger scale** I would keep the same engine but cache per-race results, keyed by a per-race "event
watermark" (the max `received_at` of the race's timers and the ring table), or recompute in a worker when
related events arrive. I would also partition timer events by season.

## ADR-3 Idempotency enforced by the database
**Context.** Senders retry, so the same event can arrive concurrently.
**Decision.** Primary keys `(timer_id, seq)`, `race_id` and `(old_ring, new_ring)`, plus
`INSERT … ON CONFLICT DO NOTHING`. If the insert affected no row, the stored event is re-parsed and compared
*semantically* (parsed values, so `06:00:00Z` equals `06:00:00.000Z`). Equal returns 200. Different returns
409 and the first accepted event is kept.
**Alternatives.** Check-then-insert in the application, which races under concurrency. Last-write-wins, which
is meaningless when delivery order is arbitrary and would let a corrupted retry overwrite good data.
**Consequences.** A concurrent duplicate test (32 parallel posts) stores exactly one row and returns one 201.
The insert is auto-committed before the response, so a 2xx means the event is durable.

## ADR-4 Clock epochs follow timer `seq`, and unresolved time is never guessed
**Context.** After a power loss the clock is wrong until a judge's `clock_check`. Raw clock values can go
backwards at a reset, so sorting by them would scramble the timeline.
**Decision.** For each timer, sort by `seq`. Each `power_on` starts an epoch. Epoch 0 is trusted
(TASK.md: "until the first power loss it shows the correct time"). In later epochs a check's
`true_time − clock` applies to the whole epoch, both before and after the check, because the clock rate is
correct. It never crosses a `power_on`. An epoch without a check is *unresolved*: no time is invented and
the server receive time is never used. A bird is scored on its earliest resolved arrival after release. If one
of its unresolved arrivals might be earlier (seq order bounds it between resolved neighbours of the same timer),
the result is returned but flagged `ARRIVED_PROVISIONAL` in diagnostics. This is a deliberate provisional,
best-available-evidence policy, not a claim of higher statistical accuracy: the mandatory schema cannot carry
uncertainty, and a later `clock_check` corrects the result automatically. A bird with recorded arrivals but
none resolved after release is `UNDETERMINED_UNRESOLVED_CLOCK` (not in results), which is different from
`NO_ARRIVAL` (no evidence of an entry after release).
**Alternatives.** Infer resets from clock jumps (unreliable). Interpolate from neighbours (invents data).
Average disagreeing checks (unjustified: under a correct clock rate, disagreement means bad data).
**Consequences.** Results can be provisional until the judge's check arrives. `GET /races/{id}/diagnostics`
shows why a bird is missing.

## ADR-5 Ring identity as an undirected relation
**Context.** `ring_replaced` has no timestamp, may arrive late or never, and is never sent during a race.
**Decision.** Rings linked by replacements are the same bird (union-find, independent of order, so chains,
duplicates and cycles all work). An arrival counts for the entry whose ring is in the same component.
An exact ring match wins. A linked ring that matches several entries of the same race is ignored, which
avoids double counting. The response always shows the `entries` ring.
**What cannot be solved.** Without timestamps we cannot tell which ring a bird wore on a given day. A
forgotten replacement makes the bird invisible under its new ring, and no data can fix that. Conflicting
successors or predecessors are merged (a physical ring identifies one bird) and reported as anomalies.

## ADR-6 Timer ↔ loft mapping is not assumed
The protocol has no mapping, so distance comes from the entry's `loft_id`. Arrival matching uses
`race_id` + ring and ignores which timer recorded it. We cannot detect a bird recorded at a foreign loft.

## ADR-7 Speed arithmetic
`BigDecimal`, durations in nanoseconds: `distance × 60·10⁹ / nanos`. Ranking uses scale 30; the output is
rounded once, directly from the exact fraction, with `HALF_UP` to 2 decimals, and serialized as a JSON
number. Exact ties are ordered by ring ascending. Arrivals at or before release are excluded, so a duration
is never zero or negative.

## ADR-8 Simulator as a separate Python container
**Decision.** A Python standard-library process (`simulator/`) that only speaks the public HTTP protocol.
It is deterministic from a seed, its ids are namespaced `SIM-S{seed}-`, and it resumes by probing which
races already exist (re-sending identical events is idempotent). It checks itself against its own ground
truth (true arrival times, not reconstructed clocks) and logs `check OK` or `MISMATCH` per race.
**Why separate.** It has to exercise the same protocol the evaluator uses, so it can share no code or
database access with the app.

## ADR-9 Seasonal dispute: bird reliability
`GET /birds/reliability` reports, per bird (ring replacements merged): races entered, races with a valid
arrival (of which provisional), races with no arrival observed, races undetermined (unresolved clock, no
distance, or conflicting linked entries), arrival rate and mean speed. Participation is counted once per
(race, bird). Two linked entries of one bird in one race count once; if both were scored, the race counts as
undetermined and no speed is used. Provisional arrivals count as arrivals, and their speeds enter the average. With no race-closing event in the protocol, "no arrival observed" is reported, never
"lost". Weather is not attempted (no data). Timers are not labelled as cheating because of resets.

## ADR-10 Deliberately omitted
UI, authentication, multi-club tenancy, weather, metrics stack, message brokers. The service binds to
127.0.0.1 and the database is not published to the host. This is a trusted local assessment
environment, and production hardening (auth, TLS, rate limiting) is out of scope.
