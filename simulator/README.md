# Timer simulator

`simulator.py` is a Python 3.12 program that uses only the standard library. It runs as its own
Docker Compose service. It plays a pigeon-racing season and sends every event to the app through the
public protocol: `POST {TARGET_URL}/events`, one JSON event per request. It never touches the
database.

## Configuration

| Variable | Default | Meaning |
|---|---|---|
| `TARGET_URL` | `http://app:8080` | Base URL of the app. |
| `SIM_SEED` | `42` | The season is a pure function of the seed. Identifiers are namespaced `SIM-S{seed}-`. |
| `SIM_ENABLED` | `true` | `false` logs one line and exits 0. Use it to pause traffic during deterministic verification. |
| `SIM_EVENT_DELAY_SECONDS` | `0.2` | Pause between two deliveries. Keeps the load gentle. |
| `SIM_RACE_PAUSE_SECONDS` | `20` | Pause between races. |
| `SIM_MAX_RACES` | `0` | Stop after race N (by race number, not per run). `0` means it never stops. |
| `SIM_DRY_RUN` | `false` | Generates races 1..N (N = `SIM_MAX_RACES`, or 10 if that is 0). Prints event counts and expected results, runs the generator consistency checks and sends nothing. |

Run the dry run locally with `SIM_DRY_RUN=true SIM_MAX_RACES=20 python3 simulator/simulator.py`.

## Season model

- 6 lofts (`SIM-S42-L01`..`L06`), one timer per loft (`SIM-S42-T-L01`...), and 4–6 birds per loft.
  Ring numbers look like `SIM-S42-B007-0`; the last part is the ring generation.
- Race `k` is `SIM-S42-R{k:04d}`. It is released at `2026-05-02T06:00:00Z + (k-1) days`. Each race
  has its own release point 80–600 km away in a random direction, so every loft has a different
  distance in every race.
- Speeds are about 900–1600 m/min: each bird's ability × the race's weather × noise. Some birds never
  return. The timer also records repeated entries (2–40 min after the first), entries made 1–4 h
  before release and entries of loft birds that were not entered in the race. All of them carry the
  race's `race_id`.
- **Clock faults.** A timer sometimes loses power at a true time `T_out`, usually just before a bird
  arrives. Arrivals in `[T_out, T_on]` are not recorded. At `T_on` the timer sends `power_on`, and
  its clock is reset either to `2000-01-01T00:00:00Z` plus a few seconds or to a time ±1–6 h off.
  From then on the clock runs at the correct rate with that offset. A judge `clock_check` follows
  10–90 min later, inside the same race. A timer sometimes has two outages in one race. The offset is
  kept in the season state because nobody ever corrects the clock; it is only checked. In every
  later race, such a timer gets another `clock_check` about 5 h before release. Every epoch that
  contains arrivals therefore has a check, and every result can be resolved once all events are
  delivered.
- **seq.** For each timer, the events are first sorted by true time. Only then does each event get a
  `seq`, from a per-timer counter that continues across races. Delivery disorder is applied after
  that.
- **Ring replacements between races.** Races 2, 3 and 4 always contain one case each. After that a
  replacement happens with probability 0.03 per bird per race.
  - *prompt*: `ring_replaced` is part of this race's delivery, and the club enters the new ring.
  - *late*: the club still enters the old ring while the timer reads the new one. `ring_replaced` is
    delivered at the very end of the next race's batch, which brings the bird into the earlier
    race's results. The simulator re-checks that race.
  - *forgot*: `ring_replaced` is never sent. The bird is correctly missing from that race's results.
    From the next race on, the club enters the new ring.
- **Delivery disorder.** Each race's events are shuffled, and the `race` registration is shuffled
  with them. About 10% of events are delivered twice. One timer per race holds back all its events
  and sends them in a burst at the end. Late `ring_replaced` events come last.

The first races also always force outages: race 1 has a single outage on L02 and race 2 a double
outage on L03. A short run therefore exercises every kind of fault.

## Self-check (oracle)

After delivering race `k`, the simulator calls `GET /races/{id}/results` and compares the response
with an oracle computed from its **ground truth**. The oracle never reconstructs times from timer
clocks:

- it uses the true times of the arrivals the timer actually recorded;
- it takes the first recorded entry strictly after release, of any ring linked to the entry ring by
  the `ring_replaced` events delivered so far;
- speed is `distance_m × 60 / seconds`, computed with `Decimal` and rounded HALF_UP to 2 decimals;
- rows are sorted by unrounded speed (descending), then by ring.

The log line is `race SIM-S42-R0003 check OK (19 results)` or
`... MISMATCH expected=[...] actual=[...]`, followed by running totals.

## Restart strategy (determinism)

Nothing depends on the wall clock or on unseeded randomness. Season setup uses
`random.Random(f"{seed}-season")` and race `k` uses `random.Random(f"{seed}-{k}")`. The season state
(seq counters, clock offsets, ring generations, pending late replacements) is advanced by the
generator alone, never by server responses. Regenerating from race 1 therefore always yields
byte-identical events. On start:

1. Wait for `GET /health` to return 200.
2. Probe `GET /races/SIM-S{seed}-R0001/results`, `R0002`, ... one after another until the first 404.
3. Regenerate the season from race 1 without sending anything. Then resend the **last existing race
   in full**. Its events are identical, so the server answers 200 (idempotent duplicate); any events
   a crash left undelivered get 201. Then continue with the next race.

An identifier is therefore never reused with a different payload. Changing `SIM_SEED` starts a
separate namespace (`SIM-S{seed}-`). A late `ring_replaced` is delivered after its race's `race`
event, so if it was already sent, the probe finds that race and resends it.

## Network behaviour

Connection errors, timeouts and 5xx responses are transient: they are retried indefinitely with
exponential backoff (first retry after 1 s, doubling, capped at 30 s), as the protocol expects of
senders. Any 2xx response means the event was accepted (TASK.md: "2xx means accepted"). Any other
response that comes back, in practice a 4xx such as 400 or 409, is a permanent protocol failure and
is never retried. SIGTERM stops the process immediately (exit 0).

## Failure behaviour and exit codes

- **Permanent delivery failure (4xx).** Each rejected event is logged as
  `DELIVERY FAILED race=<id> status=409 body='<response, truncated to 300 chars>' event=<json, truncated to 600 chars>`.
  The simulator still sends the rest of the current race batch, so one log shows every rejected
  event. It then logs `race <id> FAILED: <n> permanent delivery errors`, skips the self-check and
  exits with code 3. It never moves on to the next race. This happens in finite and infinite mode.
- **Self-check MISMATCH.** The mismatch is logged and counted, and every race line shows the
  running totals. In infinite mode (`SIM_MAX_RACES=0`) the simulator keeps running. A finite run
  plays all its races and then exits with code 2.
- A finite run always ends with a summary line, e.g.
  `simulator finished: races=5 ok=6 mismatch=0 -> exit 0`. `races` counts the races delivered by
  this process; after a resume it includes the resent race. `ok` and `mismatch` count checks,
  rechecks after a late `ring_replaced` included. After a delivery failure the line reads
  `simulator stopped: ... -> exit 3`.

| Exit code | Meaning |
|---|---|
| 0 | Finished normally: `SIM_MAX_RACES` reached with no mismatch, `SIM_ENABLED=false`, SIGTERM, or a dry run with no consistency problem. |
| 1 | Unexpected crash (uncaught exception), or a dry run that found generator consistency problems. |
| 2 | Finite run finished, but the self-check saw at least one MISMATCH. |
| 3 | Permanent delivery error: the app rejected at least one event with a non-2xx, non-5xx status. |

The Compose service uses the restart policy `on-failure:3`. A deterministic failure (exit 2 or 3,
which a restart reproduces because the season is regenerated identically) is retried at most three
times, and then the container stays stopped with its exit code. Exit 0 is not restarted.

Tests for this behaviour use only the standard library and a local HTTP stub:
`python3 -m unittest discover -s simulator -v` (from the repository root, a few seconds). They are
not copied into the simulator image.

## Limitations

- The probe on resume is linear: one GET per existing race.
- With `SIM_MAX_RACES` set, the process exits when it is done. A Compose restart policy of `always`
  would then rerun it, which only resends the last race. Under `on-failure:3`, a run that ends with
  exit 2 is rerun up to three times. Each rerun resends only the last race and checks only it (plus
  a recheck of the race before it after a late `ring_replaced`), so its exit code reflects only those
  checks.
- The oracle reproduces the documented policies only for the situations the simulator creates. Every
  epoch is calibrated, a ring is never ambiguous within a race, and no bird has arrivals under both
  an exact and a linked ring in the same race. It does not exercise unresolved-clock diagnostics.
