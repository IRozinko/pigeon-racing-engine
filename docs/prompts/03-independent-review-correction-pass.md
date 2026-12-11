# Owner instruction: independent review correction pass (verbatim, 2026-12-11 ~22:24 +02:00)

<!-- Preserved verbatim as supplied by the repository owner. The review itself was a ChatGPT static review
     performed by the owner outside this repository; its findings reached the agent only through this text. -->

# INDEPENDENT REVIEW — FINAL CORRECTION PASS

## Context

An independent ChatGPT static review was performed against the GitHub repository:

https://github.com/IRozinko/pigeon-racing-engine

Reviewed baseline:

- Branch: main
- HEAD: 35e0a771fd64c3799662fbcf9a941262330eeb95
- Commit count: 9

The existing architecture is accepted.

Do not redesign the application.

The purpose of this correction pass is to address concrete correctness, testing, documentation and reproducibility findings, not to increase the feature count.

## Execution constraints

- Preserve the original assessment start time.
- Account for the time already spent.
- Target a focused correction pass within 30 minutes, subject to the remaining overall assessment budget.
- Do not exceed the original four-hour limit.
- Do not add new dependencies unless essential.
- Do not add a frontend, new infrastructure or unrelated features.
- Preserve the existing Git history.
- Do not amend, rebase, squash or force-push existing commits.
- Do not push without explicit owner approval.
- Verify the current local HEAD before modifying anything.
- If HEAD differs from the reviewed baseline, inspect the differences before proceeding.

## AUD-01 — Unresolved arrival classification

Priority: P1.

Currently ResultEngine returns NO_ARRIVAL when a bird has recorded arrivals but their timestamps remain unresolved.

Reliability then counts such outcomes as races_no_arrival_observed.

This conflates missing arrival evidence with known arrival events whose eligibility cannot yet be established.

Required:

- Distinguish unresolved arrival time from an absence of eligible arrival evidence.
- Consider whether unresolved arrivals can be proven to precede release.
- Use an explicit undetermined outcome when appropriate.
- Exclude unresolved-only arrivals from mandatory race results.
- Aggregate undetermined outcomes correctly in seasonal reliability.
- Add regression tests.
- Keep the mandatory API response shape unchanged.

## AUD-02 — Duplicate bird participation in reliability

Priority: P1.

Reliability.summarise currently aggregates EntryOutcome records rather than distinct race and bird identity pairs.

Two linked rings registered in the same race can therefore inflate races_entered and related statistics.

Required:

- Aggregate seasonal participation by unique (race_id, reconciled bird identity).
- Define deterministic handling of multiple outcomes for the same bird within one race.
- Do not count one race as two participations.
- Do not count two completed flights for one bird in one race.
- Treat genuinely ambiguous or conflicting evidence explicitly.
- Add dedicated reliability tests covering ring replacement across races and duplicate identity within a race.

Do not change mandatory race-result matching for ambiguous duplicate registrations without a concrete justification.

## AUD-03 — Provisional result policy

Priority: P1.

Keep the current policy of returning the earliest resolved post-release arrival when an unresolved arrival may be earlier.

However:

- Remove unsupported claims that this policy is statistically more likely to be correct.
- Document it as a deliberate provisional best-available-evidence policy.
- Explain that the mandatory result schema cannot carry uncertainty metadata.
- Preserve ARRIVED_PROVISIONAL in diagnostics.
- Document how provisional outcomes affect seasonal reliability and speed averages.
- Add an HTTP-level regression test demonstrating result correction after late calibration.

Example:

Race release: 06:00 UTC.

Distance: 60,000 meters.

One resolved arrival at 06:30 produces 2000.00 m/min.

Another arrival exists in an uncalibrated epoch and may be earlier.

After a late clock_check establishes that the unresolved arrival actually occurred at 06:20, the result must become 3000.00 m/min.

Verify both the intermediate and final responses and diagnostic outcomes.

Also verify the complementary case where a late power_on invalidates a previously trusted timestamp.

Do not claim that any intermediate result is final.

## AUD-04 — ClockModel algorithmic complexity

Priority: P2.

The current offsetFor implementation scans neighbouring events for every event, which is quadratic in large uncalibrated epochs.

If feasible without destabilising the engine:

- Replace repeated scans with linear passes after sorting.
- Preserve epoch boundaries.
- Preserve the documented nearest-preceding, otherwise nearest-following calibration policy.
- Preserve anomaly reporting.
- Preserve unresolved event bounds.
- Maintain total complexity O(n log n), including sorting.

Run the existing deterministic and randomized tests after the change.

Add a bounded large-history test if useful. Do not make fragile wall-clock performance assertions.

If the change is risky or consumes disproportionate time, document and defer it.

## AUD-05 — Traceability and documentation accuracy

Priority: P1.

Review docs/REQUIREMENTS.md against actual repository contents.

Fix references to nonexistent or incorrectly named classes, including:

- EventController
- RaceController
- EventParserTest
- PermutationInvarianceTest
- ClockReconstructionTest
- RingIdentityTest
- ReliabilityTest, unless added during this correction pass.

Reference actual files and test methods.

Use explicit evidence-based status values:

- PASS
- PARTIAL
- NOT VERIFIED
- FAIL
- OPTIONAL / OMITTED

Do not mark requirements as verified without evidence.

Correct stale comments in ApiController and other files referring to the old withholding policy.

Review README.md and ADRs for unsupported startup or performance claims. Label measurements as measurements and estimates as estimates.

Keep the documentation concise.

## AUD-06 — Strengthen ranking regression test

Priority: P1.

The test exactTieOrderedByRingAndRankingUsesUnroundedSpeed currently expects A, B, C, D.

All four displayed speeds are equal, so an incorrect implementation sorting only by rounded speed and ring can pass.

Change identifiers so that the correct unrounded-speed ranking intentionally differs from alphabetical order.

Example:

- Z: 60,000 m in 1199.999 seconds.
- B and C: 30,000 m in 600 seconds.
- A: 60,000 m in 1200.001 seconds.

All serialize as 3000.00.

Expected order: Z, B, C, A.

Confirm the test fails if the comparator is deliberately changed to rounded speed, then restore the correct comparator.

Record the actual result of this mutation check if performed.

## AUD-07 — Simulator delivery failures

Priority: P1.

The simulator currently logs non-200/201 responses and continues.

Required:

- Treat any 2xx as accepted, consistent with TASK.md.
- Preserve retry behavior for transient network failures and 5xx.
- Treat permanent protocol failures such as 400 and 409 as explicit failed deliveries.
- Do not silently continue to a subsequent race as if the batch succeeded.
- Avoid an endless automatic restart loop on deterministic protocol errors.
- Document the chosen failure behavior.
- Add a small verification test where practical.

Preserve deterministic restart and replay behavior.

## AUD-08 — Simulator configuration through Compose

Priority: P1.

Expose the existing supported simulator settings through compose.yaml, with unchanged defaults:

- SIM_SEED
- SIM_ENABLED
- SIM_EVENT_DELAY_SECONDS
- SIM_RACE_PAUSE_SECONDS
- SIM_MAX_RACES

Allow a reviewer to run a short, accelerated and finite simulation without editing the Compose file.

Document one exact command.

Do not change the default continuous simulation behavior.

## AUD-09 — Simulator self-check exit status

Priority: P2.

A finite simulator run should return a nonzero exit status if its oracle detects mismatches or permanent delivery errors.

Ensure Compose restart behavior does not create an endless loop for a completed finite verification run.

A mismatch must be visible in both logs and automation exit status.

## AUD-10 — Isolated verification executions

Priority: P2.

Review scripts/test.sh and scripts/verify-persistence.sh.

Concurrent executions currently risk sharing project names, containers or volumes.

If practical:

- Generate unique default test project names.
- Allow explicit override.
- Isolate persistence-check resources.
- Avoid deleting resources belonging to another verification run.
- Keep the main application data untouched.
- Preserve simple reviewer commands.

Do not introduce elaborate infrastructure for this.

## Privacy and Git gate

GitHub currently contains the reviewed baseline, and the repository is public.

The owner has not authorised history rewriting.

- Preserve all existing commits.
- Do not attempt to remove existing author email metadata.
- Do not change repository visibility.
- Scan all newly created files and staged changes for credentials and unrelated personal data.
- Record the existing Git author metadata exposure as a known disclosure.
- Do not include CV files.

## Independent review evidence

Add a concise factual record of this correction pass to docs/AI_WORKLOG.md.

Record that an independent ChatGPT static review was performed against the specified GitHub commit.

Do not claim ChatGPT executed Docker or ran the repository test suite.

Preserve this correction prompt under docs/prompts/.

For each finding, record:

- Finding ID.
- Confirmed, rejected, fixed or deferred.
- Implementation change.
- Regression test.
- Actual verification evidence.

If you disagree with a finding, explain why with concrete code or protocol evidence.

Do not blindly implement incorrect reviewer recommendations.

## Final acceptance gate

Run:

1. Full Java unit and integration test suite.
2. External HTTP verification scenario.
3. New targeted regression tests.
4. Finite simulator verification.
5. Persistence verification.
6. Clean clone of the corrected committed HEAD.
7. Complete Compose startup from that clone.
8. Final privacy and Git status checks.

Where time or environment prevents verification, disclose it explicitly.

Do not claim native arm64 execution unless actually performed.

Do not perform destructive global Docker cache pruning merely to demonstrate a cold build.

## Final report

Return:

- Baseline HEAD and final HEAD.
- Actual elapsed assessment time.
- Findings disposition table for AUD-01 through AUD-10, plus documentation/performance claims from AUD-11.
- Meaningful new commits.
- Actual test commands and outcomes.
- Clean-clone verification outcome.
- Simulator verification outcome.
- Persistence verification outcome.
- Remaining limitations.
- Git working tree status.
- Privacy status.
- Whether anything was pushed.

Final status:

READY FOR OWNER ACCEPTANCE

or

NOT READY — with specific blockers.

Stop after the correction pass and verification.

Do not begin another development iteration.

Proceed.
