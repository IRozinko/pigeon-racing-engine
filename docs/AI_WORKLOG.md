# AI worklog

Factual log of how AI agents were used. Times are local (+02:00) on 2026-12-11. They come from command output (`date`), container logs (UTC, +2 h) and commit timestamps. Rows marked ~ are approximate within a few minutes.
Agent: Claude Code (model Claude Opus 5.5) running in VS Code, called "main agent" below.
Subagents were started from the main agent with the Agent tool. They are other instances of the same model
with a narrower brief. They are not independent humans.

| Time | Who | Activity | Outcome / evidence |
|---|---|---|---|
| 21:04 | owner → main agent | Owner supplied the master execution prompt (`docs/prompts/01-master-execution-prompt.md`). | Start time recorded: 21:04:55. |
| 21:05 | main agent | Phase 0 inspection: repo held only `README.md`, so `TASK.md` was missing. Host has JDK 17 (not 21), Docker 29.9 + Compose v5.6, x86_64. | Stopped and asked for `TASK.md` instead of guessing the protocol field names. |
| 21:08 | owner | Added `TASK.md` and clarifications (`docs/prompts/02-owner-clarifications.md`): simulator is P0, Java 21 only inside containers, do not inspect files outside the workspace, no push without approval. | — |
| 21:10 | main agent | Checked image manifests (`docker manifest inspect`): postgres:17-alpine, eclipse-temurin:21-jre, maven:3.9-eclipse-temurin-21 and python:3.12-slim all publish linux/amd64 + linux/arm64. Wrote `docs/REQUIREMENTS.md` with a policy for every ambiguity before writing code. | Policies are the contract for the subagents below. |
| ~21:12 | main agent → **subagent "simulator implementation"** (background) | Brief: write only `simulator/`; stdlib Python; namespaced, seed-deterministic, restart by probing existing races; self-check against ground truth (true times, not reconstructed clocks). | Delivered `simulator.py` (546 lines), Dockerfile, README. Agent reported: py_compile, byte-identical dry runs with two `PYTHONHASHSEED`s, generator consistency over 500 races (`problems=0`), live runs against **its own stand-in server**, including kill/resume. It hit the same broken Docker credential helper and used an isolated `DOCKER_CONFIG`. Main agent changed compose `restart` to `on-failure` after the agent pointed out that `SIM_ENABLED=false` exits 0. |
| ~21:12 | main agent → **subagent "independent verification author"** (background) | Brief: write only `scripts/verify_scenario.py` from `TASK.md` + `REQUIREMENTS.md`, **without reading `app/`**, with expected values computed by hand. | Delivered 7 scenarios + 3 permutation runs (seed 20261211), `--self-test` with its own Decimal model, and listed 10 ambiguities it had to resolve. |
| 21:12–21:22 | main agent | Wrote the Java app (domain engine, parser, store, API), the hand-calculated `ResultEngineTest`, the ground-truth `RandomizedOracleTest` (300 scenarios, seed 20261211), and `ApiIntegrationTest`. | — |
| 21:19 | main agent | Environment defect: the host `~/.docker/config.json` names the `docker-credential-desktop` helper, which is not installed, so every pull failed. Workaround for agent commands only: `DOCKER_CONFIG` pointing at an empty config in the session scratchpad. The user's config was not modified. A reviewer's machine is not affected. | — |
| 21:20 | main agent | Self-review before the first run found 2 defects: (1) the app healthcheck used bash `/dev/tcp` under `CMD-SHELL` (dash on Ubuntu), switched to `CMD bash -c`; (2) a Maven cache mount meant the test image had no dependencies, so dependencies are now baked into a layer. Also switched the parser to `USE_BIG_DECIMAL_FOR_FLOATS` so float distances are not rounded through `double`. | — |
| 21:26 | main agent | `./scripts/test.sh` (Java 21 in Docker): **38 tests, 0 failures** on the first run (ResultEngineTest 29, RandomizedOracleTest 1, ApiIntegrationTest 8). A second, parallel invocation was killed (exit 143) because both used the same compose project. That was operator error, not a test failure. | log excerpt in final report |
| 21:26 | main agent | `docker compose up -d --build`: db healthy, app healthy, simulator started. `./scripts/verify.sh` against the live API: **49 passed, 0 failed** (the independent oracle agreed with the implementation on every scenario, first try). | — |
| ~21:27 | main agent → **subagents "domain red-team" and "infra/reproducibility reviewer"** (background, read-only) | Separate briefs; neither saw the main agent's reasoning, only the code and specs. | Findings and corrections recorded below. |
| ~21:31 | infra/reproducibility reviewer (subagent) | Read-only review plus probes on copies in the scratchpad. **P0 (Windows only):** CRLF checkout breaks `mvnw` and the scripts, because there was no `.gitattributes`. It reproduced this with CRLF copies. **P1:** the test image downloaded artifacts at runtime (shown with `--network none`); curl `-d` without a JSON Content-Type got a 400; Git Bash path conversion breaks `verify.sh`. **P2:** a `pg_isready` socket race, inconsistent restart policies, leftover images. | Main agent fixed all of these: `.gitattributes` (LF); unit tests run at image build time to bake in test dependencies; raw-body ingestion; `MSYS_NO_PATHCONV`; `pg_isready -h 127.0.0.1`; `restart` on db; `--rmi local`; README precision. Not done: lenient timestamp formats (documented instead). |
| ~21:32 | domain red-team (subagent) | Read-only review plus live probes with `REDTEAM-` ids. **P0:** the same form-urlencoded body bug, found independently. **P1:** the "withhold" rule drops determinable birds and can never match an answer key that includes them. The "the judge does not set the clock" assumption was undocumented. **P2:** inputs that caused 500 (Duration nanos overflow, Instant overflow, trailing tokens, NUL); `seq` of `4.0` rejected; arrival with `race_id` null rejected; race correction → 409 (policy). | Main agent decision (agent recommendation accepted): withheld → `ARRIVED_PROVISIONAL`, which is scored and flagged. Fixed the 500s (BigDecimal duration, 1900..2200 timestamp range, `FAIL_ON_TRAILING_TOKENS`, NUL → 400), accepted integral `seq` decimals and a null `race_id`, documented the clock-check reading. Not done: tighter in-epoch bounds (only affects the provisional flag). The race-conflict policy is kept and documented. |
| ~21:33 | main agent | `./scripts/test.sh`: **39 tests, 0 failures** after the fixes (new: any Content-Type, 500→400 inputs, provisional outcome). | — |
| 21:33 | main agent | Main stack run (pre-fix image): the simulator logged 15 races and 17 ground-truth checks OK (including 2 re-checks after late `ring_replaced`), **0 mismatches**. Stack stopped with `down` (volume kept). | — |
| 21:34–21:38 | main agent | **Clean-clone verification**: `git clone` of the local repo into the scratchpad, compose project `pigeon-clean`, `APP_PORT=18090`. `up -d --build --wait`: all healthy. `verify.sh`: 49/49. `test.sh`: 39/39. `down` + `up`: SIM race results identical. Simulator resumed ("found races 1..2; resending R0002", 37×200 + 6×201, check OK). `verify-persistence.sh`: PERSISTENCE OK. Clean-up: that project's containers, volume and images, the test project's images, and the clone directory. Note: the Docker layer cache on this host was reused, so this was not a cold-cache build. | — |
| 21:39 | main agent | Correction to this log: earlier rows had been written with estimated times (21:33/21:35/21:41) that turned out later than reality. They were re-anchored to commit timestamps (both review-fix commits are 21:33:53). | — |

| 21:45 | main agent (owner request) | Review handoff: verified git bundle + ZIP of HEAD `35e0a77` placed outside the repo; privacy scan of history. No repository changes. | — |

## Independent review correction pass (2026-12-11, from 22:24)

**Input.** The owner ran an **independent ChatGPT static review** of the public GitHub repository at commit
`35e0a771fd64c3799662fbcf9a941262330eeb95` (9 commits) and passed its findings to the agent as
`docs/prompts/03-independent-review-correction-pass.md`. ChatGPT reviewed the code statically. It did **not** run
Docker or the test suite, and the agent saw only the findings text, not the review itself. The local HEAD was
checked first and equalled the baseline (also `origin/main`).

**Work split.** The main agent did the Java, Compose, scripts and docs. One subagent ("simulator
implementation") did AUD-07 and AUD-09, editing only `simulator/`. Its claims were re-checked by the main
agent: `python3 -m unittest discover -s simulator` gave 8 tests OK, and the finite Compose run below passed.

| ID | Disposition | Change | Regression test / evidence |
|---|---|---|---|
| AUD-01 | Confirmed, fixed | New outcome `UNDETERMINED_UNRESOLVED_CLOCK`: recorded arrivals, none resolved after release, at least one unresolved and not provably (seq bounds) at/before release. `NO_ARRIVAL` now means there is no such evidence. Reliability counts it as undetermined. Results shape unchanged. | `ResultEngineTest.ClockReconstruction#epochWithoutCalibrationIsUnresolvedNotGuessed` (now expects UNDETERMINED), `#unresolvedOnlyArrivalProvablyBeforeReleaseIsNoArrival`; `ReliabilityTest#unresolvedClockIsUndeterminedNotNoArrival_andProvisionalIsCountedSeparately`; `ApiIntegrationTest#latePowerOnInvalidatesPreviouslyTrustedTimestamp` |
| AUD-02 | Confirmed, fixed | Reliability aggregates per (race_id, bird). Collapse rule: one scored flight → that flight; two or more scored flights → undetermined (conflict, no speed); otherwise undetermined beats no-arrival. New field `races_with_linked_duplicate_entries`. Mandatory result matching is unchanged (it never gives one arrival to two entries). | `ReliabilityTest` (4 tests): ring change across races, linked duplicate counted once, two scored flights = conflict, provisional counted separately |
| AUD-03 | Confirmed, fixed | Policy kept. Wording changed to "deliberate provisional best-available-evidence policy" in REQUIREMENTS, ADR-4, the `Outcome` javadoc and the README. The earlier sentence that withholding "can only match an answer key that excludes such birds" was an argument presented as fact, and was removed. The effect on reliability and averages is documented (ADR-9). | `ApiIntegrationTest#lateCalibrationCorrectsProvisionalResult`: intermediate `2000.00` + `ARRIVED_PROVISIONAL`, then after the late check `3000.00` + `ARRIVED`. `#latePowerOnInvalidatesPreviouslyTrustedTimestamp`: `3000.00` → `[]` + `UNDETERMINED_UNRESOLVED_CLOCK` → `2000.00` after the check. |
| AUD-04 | Confirmed, fixed | `ClockModel`: per-event scans replaced by two linear passes (nearest preceding check, else nearest following, both reset at epoch boundaries). Anomalies and bounds unchanged. O(n log n) including the sort. | All existing clock tests plus the 300-scenario oracle pass. New `#largeUncalibratedEpochIsReconstructedInOnePass` (100 000 arrivals, only check is last, no timing assertion). |
| AUD-05 | Confirmed, fixed | The REQUIREMENTS matrix names classes and test methods that actually exist, with PASS/PARTIAL/OPTIONAL statuses (arm64 = PARTIAL). Stale "withheld" comment fixed in `ApiController`. | `git grep` for the nonexistent names returns nothing outside `docs/prompts/`. |
| AUD-06 | Confirmed, fixed | Test renamed `rankingUsesUnroundedSpeedNotRingOrder_exactTieByRing`, expected order Z, B, C, A. | **Mutation check performed** on a scratch copy of `src` (repo untouched): comparator changed to `speedRounded`, `mvn -o test -Dtest='ResultEngineTest*'` → 1 failure, `expected "Z=3000.00" but was "A=3000.00"`. The repo comparator was never changed. |
| AUD-07 | Confirmed, fixed (subagent) | Any 2xx accepted. Network errors, timeouts and 5xx retried with backoff. 4xx is a permanent failure, logged as `DELIVERY FAILED ...`, not retried. The rest of the batch is still delivered, then `race … FAILED`, then exit 3, without moving to the next race. | `simulator/test_simulator.py`: 202 accepted, 409/400 not retried, 503→201 retried, all-400 run exits 3. 20-race dry-run output byte-identical before and after (sha256 `ea8a2263…`). |
| AUD-08 | Confirmed, fixed | `compose.yaml` passes through `SIM_SEED`, `SIM_ENABLED`, `SIM_EVENT_DELAY_SECONDS`, `SIM_RACE_PAUSE_SECONDS` and `SIM_MAX_RACES` with unchanged defaults. The README documents one finite command. | `docker compose config` shows the defaults 42/true/0.2/20/0. Finite run below. |
| AUD-09 | Confirmed, fixed | Exit codes 0 ok, 2 oracle mismatch (finite run), 3 permanent delivery error, 1 crash. Final summary line. Compose `restart: on-failure:3`, so a deterministic failure restarts at most 3 times, and exit 0 never restarts. | `test_simulator.py`: wrong results → exit 2; correct → exit 0. |
| AUD-10 | Confirmed, fixed | `test.sh` defaults to a unique project `pigeon-racing-tests-<ts>-<pid>` (`TEST_PROJECT` overrides). Cleanup removes only that project's containers, volume and image. `verify-persistence.sh` uses a unique project (`PERSIST_PROJECT` overrides) and a random host port. | Both scripts were **run concurrently**: 47 tests OK, PERSISTENCE OK. Afterwards no leftover containers, images or volumes; the main `pigeon-racing_pgdata` is untouched. |
| AUD-11 | Confirmed, fixed | Quantitative claims are labelled. "About 250 MB" was **wrong**: measured 344 MB (`docker image ls`). Startup about 6 s and first build about 3.5 min are labelled as single measurements on this machine. The results-query cost is labelled "not benchmarked". The unmeasured verify/test durations were removed. | — |

No finding was rejected.

**Final gate in the working tree (22:29–22:33):**
- `./scripts/test.sh` gave 47 tests, 0 failures. The suites are ResultEngineTest (31, nested), RandomizedOracleTest (1), ReliabilityTest (4) and ApiIntegrationTest (11).
- `./scripts/verify.sh` gave 49 passed, 0 failed.
- The finite simulator command from the README (`SIM_SEED=7 SIM_MAX_RACES=3 …`) exited 0: 3 races `check OK`, `simulator finished: races=3 ok=3 mismatch=0 -> exit 0`.
- The default continuous stack restarted with the new images.
- Clean-clone results are recorded below.

**Clean clone of committed HEAD `23d69b9` (22:32–22:33).** `git clone` of the local repo, compose
project `pigeon-clean2`, `APP_PORT=18090`:
- `up -d --build --wait`: db, app and simulator up, app healthy.
- `verify.sh`: 49/49.
- `test.sh`: 47/47.
- `verify-persistence.sh`: PERSISTENCE OK.
- Simulator: `SIM-S42-R0001`/`R0002` check OK, 0 mismatch.
- `down` + `up`: R0001 results byte-identical.
- Clean-up: that project's containers, volume and images, and the clone directory.

The Docker layer cache on this host was reused, so this was not a cold-cache build. No global prune was done.
The commit that adds this paragraph changes only this file.

**Known disclosure.** Git commit metadata (author/committer name and e-mail) is public in the GitHub
history. The owner has not authorised a history rewrite, so it remains.

## Not done / open
- arm64 was not executed. Only the image manifests were checked.
- Lenient timestamp formats (missing seconds, `+0300`) are rejected with 400 (documented).
- In-epoch elapsed-time bounds for unresolved events are not implemented (affects only the provisional/undetermined classification).
- `clock_check` before any `power_on` with a non-zero offset is ignored for correction (protocol says that clock is correct) and is reported as an anomaly.
