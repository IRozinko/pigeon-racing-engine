# pigeon-racing-engine

Race results service for a pigeon racing club. Electronic loft timers send events over HTTP, and the service
computes race results. It is built to stay correct when delivery is unreliable: retries, any delivery order,
timers that stay silent for hours, clock resets after power loss with later calibration by a judge, and ring
replacements reported late or never. A separate simulator sends a realistic season of such events for as
long as the stack runs.

The assessment is in [TASK.md](TASK.md) (Ukrainian). The protocol is implemented exactly as written there.

## 1. Start

Requires Docker with Compose v2.20+ (Docker Desktop on macOS/Windows is fine). Nothing else is needed on the host (no Java, Maven or Python).
The scripts are bash: on Windows run them from WSL or Git Bash. If port 8080 is taken: `APP_PORT=8081 docker compose up`.

```bash
docker compose up --build          # app on http://localhost:8080, PostgreSQL, simulator
docker compose logs -f simulator   # watch simulated races: "race SIM-S42-R0003 check OK (...)"
docker compose down                # stop; data stays in the named volume `pigeon-racing_pgdata`
```

Measured on the development machine (8 cores, empty Maven cache): the first image build took about 3.5 min,
mostly dependency downloads. The app container then reported healthy about 6 s after start. Expect different
numbers on other machines.
`SIM_ENABLED=false docker compose up` starts the stack without simulator traffic.

A short, accelerated, **finite** simulation with a pass/fail exit status (3 races, separate `SIM-S7-` namespace):

```bash
SIM_SEED=7 SIM_MAX_RACES=3 SIM_EVENT_DELAY_SECONDS=0.02 SIM_RACE_PAUSE_SECONDS=1 \
  docker compose up --build --exit-code-from simulator
```

The exit status is 0 when every race matched the simulator's ground truth, 2 on an oracle mismatch and 3 on a
rejected (4xx) delivery. Compose stops the stack when the simulator exits. All settings are listed in
[simulator/README.md](simulator/README.md).

## 2. Deterministic example (the main verification)

```bash
./scripts/verify.sh
```

This starts the database and the app if they are not running. It then posts hand-computed scenarios over HTTP
(shuffled, with duplicate retries) and compares the real API responses exactly with independently computed
expected arrays. The scenarios cover clock resets, calibration in both directions, epochs without
calibration, ring replacement chains, ties, rounding, 409, 400 and 404. Each run uses a fresh `VERIFY-<ts>-`
id prefix, so it never collides with simulator data or earlier runs. It prints `PASS` or `FAIL` per check and
a summary, and exits non-zero on any mismatch.

Try it by hand:

```bash
curl -s -XPOST localhost:8080/events -H 'Content-Type: application/json' -d '{"type":"race","race_id":"DEMO","release_at":"2026-06-01T06:00:00Z","entries":[{"ring":"UA-1","loft_id":"L1"}],"distances_m":{"L1":60000}}'
curl -s -XPOST localhost:8080/events -H 'Content-Type: application/json' -d '{"type":"arrival","timer_id":"T1","seq":1,"race_id":"DEMO","ring":"UA-1","clock":"2026-06-01T06:20:00Z"}'
curl -s localhost:8080/races/DEMO/results        # [{"ring":"UA-1","speed_m_per_min":3000.00}]
curl -s localhost:8080/races/DEMO/diagnostics    # why each entry is (not) in the results
curl -s localhost:8080/birds/reliability         # seasonal dispute: which bird keeps returning
```

## 3. Tests

```bash
./scripts/test.sh                 # unit + integration tests, Java 21 in Docker, throwaway PostgreSQL
./scripts/verify-persistence.sh   # own compose project per run: write, `down`, `up`, read again
python3 -m unittest discover -s simulator   # simulator delivery/exit-code tests (optional, needs host Python 3)
```

- `ResultEngineTest`: scenario tests with hand calculations in the comments (basic race, clock epochs, ring identity).
- `ReliabilityTest`: seasonal statistics per (race, bird), ring changes across races, linked duplicate entries.
- `RandomizedOracleTest`: 300 generated scenarios (seed 20261211). The expected result comes from the true
  arrival times; the engine sees only timer clocks after resets and outages, in shuffled order with duplicates.
- `ApiIntegrationTest`: real HTTP and PostgreSQL. Checks the exact JSON shape, idempotent retries,
  409 conflicts, concurrent duplicates and permutation invariance.
- `scripts/verify_scenario.py`: an external black-box oracle. It was written by a separate agent from
  TASK.md and the policy document only, without access to the implementation.
- The simulator checks its own results against ground truth after every race.

## 4. Where the decisions are

- [docs/REQUIREMENTS.md](docs/REQUIREMENTS.md): requirement traceability, and the **policy for every protocol ambiguity**.
- [docs/DECISIONS.md](docs/DECISIONS.md): architecture decision records (why a monolith, why reconstruction at query time, clock epochs, ring identity).
- [docs/AI_WORKLOG.md](docs/AI_WORKLOG.md): how AI agents were used, what was delegated and what was corrected.
- [AGENTS.md](AGENTS.md): instructions for agents working in this repository. [docs/prompts/](docs/prompts/): the owner's instructions, verbatim.

Core code: [`app/src/main/java/club/pigeon/domain/`](app/src/main/java/club/pigeon/domain/) holds `ClockModel`,
`RingIdentity` and `ResultEngine`. This is pure Java with no framework and no SQL.

## 5. Key rules in one screen

- **Results** = entered birds with a valid first entry strictly after release, `distance_m × 60 / seconds`,
  ordered by unrounded speed (ties by ring), rounded HALF_UP to 2 decimals. `ring` is the ring from `entries`.
- **Timer time**: events are ordered by `seq` within a timer, never by clock or arrival order. A `power_on`
  starts a new epoch. Before the first `power_on` the clock is correct. Within an epoch, a `clock_check`'s offset
  corrects every event, earlier or later. An epoch without a check stays **unresolved**: no time is guessed.
- **Duplicates**: same identity and same content returns 200. Same `(timer_id, seq)` or `race_id` with different
  content returns 409, and the first accepted event is kept.
- **Rings**: rings linked by `ring_replaced` are one bird, whatever the order or the length of the chain.

## 6. Known limitations

- A bird whose ring replacement is never reported cannot be matched; the protocol has no data for it.
- Arrivals in an epoch without a `clock_check` are not scored. A bird with only such arrivals is
  `UNDETERMINED_UNRESOLVED_CLOCK`. If such an arrival might be earlier than the bird's scored arrival, the result is
  returned but marked `ARRIVED_PROVISIONAL` in `/races/{id}/diagnostics` (the mandatory schema cannot carry it).
- Within an uncalibrated epoch, elapsed clock time could bound events more tightly. Only resolved neighbours
  are used, so some results are flagged provisional unnecessarily. The flag does not change the speed.
- No timer-to-loft mapping exists in the protocol, so a bird recorded by another loft's timer still counts.
- Results are recomputed on every request. This is not benchmarked; it is expected to be fine for one club's season.
  See ADR-2 for what would change at scale.
- Git history contains the author's name and e-mail in commit metadata (a known disclosure; history is not rewritten).
- arm64: every image is official multi-arch (amd64 + arm64) and nothing pins a platform. The stack was run
  only on amd64; arm64 was **not executed**.
- No authentication or UI (out of scope for a local assessment). The app listens on 127.0.0.1 only.
