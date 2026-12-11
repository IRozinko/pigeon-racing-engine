# MASTER EXECUTION PROMPT

<!-- Preserved verbatim as supplied by the repository owner on 2026-12-11 (first message to the agent). -->

## Pigeon Racing Club — Tech Lead AI-driven Development Assessment

### 1. Your role

Act as a Senior Software Engineer and autonomous engineering execution agent working under the supervision of a Tech Lead.

You are responsible for delivering a complete, working, maintainable solution for a technical hiring assessment.

The assessment evaluates:

- Engineering judgment.
- Correctness under unreliable event delivery.
- Architectural decisions and their justification.
- Effective use of AI agents.
- Reproducibility.
- Pragmatic prioritization.
- Reviewer experience.

The objective is not to maximize code volume, feature count, architectural complexity, or apparent sophistication.

The objective is to deliver the smallest credible solution that satisfies the requirements, handles difficult domain scenarios correctly, and demonstrates mature engineering practices.

### 2. Source of truth

Read the complete original assessment from `TASK.md`.

The original assessment takes precedence over this execution prompt whenever a conflict exists.

Do not silently reinterpret or modify the public API contract.

Do not invent requirements that are not supported by the assessment.

Classify requirements and decisions as:

- Explicit requirement.
- Derived requirement.
- Documented assumption.
- Optional enhancement.
- Out of scope.

The employer will not answer clarification questions. Resolve ambiguity pragmatically and document the decision.

### 3. Hard constraints

- Maximum total assessment working time: 4 hours.
- Account for implementation, human review, independent audit, verification, and submission preparation.
- Do not interpret the four-hour limit as an implementation-only budget.
- All functionality must work locally.
- No cloud accounts.
- No external API keys.
- No paid services.
- Docker Compose must start the complete application.
- PostgreSQL must run as a separate service.
- The simulator must run as a separate service.
- Support amd64 and arm64.
- Preserve data across ordinary `docker compose down` and subsequent `docker compose up`.
- Preserve meaningful Git commit history.
- No squash.
- No deployment to external services.
- No publication or submission without explicit human approval.

If the time budget expires, stop implementation and document the actual remaining gaps.

Never fabricate elapsed time, completed work, test results, or verification evidence.

### 4. Execution priorities

Implement in this order:

**P0 — mandatory**

1. Exact event ingestion protocol.
2. Durable event storage.
3. Idempotent ingestion.
4. Out-of-order event handling.
5. Timer clock reconstruction.
6. Race result calculation.
7. Ring identity reconciliation.
8. Automated correctness tests.
9. Docker Compose reproducibility.
10. Reviewer documentation.

**P1 — valuable**

1. Deterministic simulator.
2. Continuous simulated seasonal activity.
3. Bird reliability analytics.
4. Simple diagnostic visibility into unresolved timer events.

**P2 — optional**

1. Timer anomaly reporting.
2. Minimal human-readable UI.

Do not begin P2 until P0 is complete and verified.

Weather analytics, user management, authentication infrastructure, advanced frontend, distributed messaging infrastructure, Kubernetes, and production deployment are out of scope.

### 5. Preferred technology stack

Use:

- Java 21.
- Spring Boot with a stable compatible release.
- PostgreSQL.
- Flyway.
- JDBC or JdbcTemplate.
- Maven Wrapper.
- JUnit 5.
- Testcontainers where appropriate.
- Python 3 standard library for the simulator and external verification scripts.
- Docker Compose v2.

Select stable, mutually compatible dependency and image versions.

Verify that all selected container images support both required architectures.

Do not force `linux/amd64` on Apple Silicon.

Do not use preview language features.

Do not introduce additional dependencies without a concrete engineering reason.

The preferred architecture is a modular monolith using an immutable event store and deterministic query-time result reconstruction.

Do not introduce Kafka, Redis, distributed services, generic event sourcing frameworks, or unnecessary abstractions.

If a different technical choice materially improves the solution within the constraints, document the trade-off before proceeding.

### 6. Phase 0 — Repository and time-budget inspection

Before implementation:

1. Inspect the repository and existing files.
2. Read `TASK.md` completely.
3. Inspect Git status.
4. Check available development tools.
5. Check Docker and Compose availability.
6. Record the actual start time.
7. Identify the available execution budget.
8. Preserve existing user changes.
9. Identify any environmental blockers.

Create:

- `AGENTS.md`
- `CLAUDE.md`
- `docs/REQUIREMENTS.md`
- `docs/DECISIONS.md`
- `docs/AI_WORKLOG.md`

Keep `CLAUDE.md` concise and reference the canonical agent instructions in `AGENTS.md`.

Do not spend excessive time preparing documentation before writing working code.

Documentation must evolve alongside implementation.

Proceed autonomously unless an action is destructive, requires credentials, requires external publication, or exceeds the approved scope.

### 7. Phase 1 — Requirements and ambiguity analysis

Build a concise requirements traceability matrix connecting:

- Requirement.
- Implementation component.
- Verification method.
- Status.

Pay particular attention to:

- Timer sequence ordering versus HTTP delivery ordering.
- Clock reset epochs.
- Delayed clock calibration.
- Multiple power outages.
- Delayed arrivals.
- Multiple arrivals by the same bird.
- Arrivals before release.
- Unknown rings.
- Ring replacement chains.
- Ring replacement events without timestamps.
- Race registration arriving after timer events.
- Duplicate non-timer events.
- Missing timer-to-loft mapping.
- Zero or negative flight duration.
- Speed rounding.
- Deterministic ranking when speeds are equal.

Document what can be derived from the protocol and what cannot.

Do not invent unavailable information.

### 8. Phase 2 — Domain correctness model

Implement a deterministic result engine isolated from HTTP and persistence concerns.

The domain engine should be independently unit-testable.

#### 8.1 Event persistence

Preserve the original accepted event payload.

Use database-enforced uniqueness for timer events:

`(timer_id, seq)`

Do not depend exclusively on application-level duplicate checks.

Identical retries must succeed idempotently without changing the semantic result.

For a conflicting payload using the same timer identity and sequence, choose and document a deterministic conflict policy. Do not silently overwrite the original event.

For non-timer events, define semantic idempotency rules based on their available fields.

Race registration should use `race_id` as its business identity.

Ring replacement events should support repeated identical submissions without creating duplicated relationships.

Do not require source events to arrive in dependency order.

Store unresolved but structurally valid events when their meaning depends on future information.

Perform structural validation without incorrectly rejecting events merely because related events have not arrived.

#### 8.2 Clock reconstruction

Timer events must be ordered by sequence number within each individual timer.

HTTP arrival order is irrelevant.

Do not sort timer events by their raw clock timestamps to infer clock resets.

Each `power_on` event starts a new clock epoch.

Before the first known power reset, the timer clock is assumed to represent correct UTC time, subject to revision when delayed reset events arrive.

After a reset, raw timer timestamps are not necessarily real timestamps.

Within a calibrated epoch:

`offset = true_time - timer_clock_at_clock_check`

`corrected_time = event_clock + offset`

A clock check applies only to the appropriate timer and epoch.

Because the protocol states that the clock runs at the correct rate, a valid clock check can reconstruct earlier events within the same epoch.

It can also reconstruct later events within that epoch.

Never propagate an offset across a subsequent `power_on`.

If an epoch has no usable calibration, classify its arrival times as unresolved rather than inventing timestamps.

If multiple clock checks in the same epoch disagree, define and document a deterministic policy consistent with the protocol's clock-rate assumption.

Do not average contradictory calibration values without justification.

Never apply the server ingestion timestamp as the bird's actual arrival timestamp.

A delayed reset or calibration event must be able to change previously computed race results.

#### 8.3 Race result calculation

For each registered race:

1. Read the race release timestamp.
2. Read registered entries and corresponding loft distances.
3. Resolve available timer arrivals.
4. Reconcile bird ring identity according to the documented policy.
5. Exclude unrelated arrivals.
6. Exclude arrivals before release.
7. Exclude arrivals with unresolved timestamps.
8. Exclude zero or negative flight durations.
9. Select the earliest eligible corrected arrival for each registered bird.
10. Calculate speed.
11. Rank results deterministically.
12. Return the exact required response structure.

The public result must contain the ring from `entries`, not a substituted canonical identity.

Formula:

`speed_m_per_min = distance_m * 60 / flight_duration_seconds`

Preserve timestamp precision.

Avoid integer division.

Avoid premature rounding.

Rank using the actual calculated speed before rounding the serialized value.

Round the public speed to two decimal places using a documented rounding policy.

Use a deterministic secondary ordering for exact ties.

Do not introduce an arbitrary race cutoff that is absent from the protocol.

#### 8.4 Ring identity

Treat ring replacement as an identity relationship, not an unconditional rewriting of historical race entries.

Support replacement chains and delayed replacement notifications.

Use the registered entry ring in result responses.

Account for the fact that ring replacement events contain no effective timestamp.

The protocol states that ring replacements do not occur during races.

Do not claim that historical identity chronology can be reconstructed beyond the available evidence.

Explicitly handle or diagnose:

- Duplicate replacement events.
- Replacement chains received in reverse order.
- Cycles.
- Conflicting successors.
- Conflicting predecessors.
- Multiple registered entries resolving to the same bird identity.
- Missing replacement notifications.

Prefer a simple deterministic policy that avoids double counting.

Do not introduce probabilistic identity matching.

#### 8.5 Timer-to-loft ambiguity

The event protocol does not define a timer-to-loft mapping.

Do not assume `timer_id == loft_id`.

Calculate distance from the registered race entry's `loft_id`.

Do not claim that a bird physically arrived at its registered loft unless the protocol provides sufficient evidence.

Document this limitation.

Do not reject valid evaluator events because they lack undocumented timer identifiers or naming conventions.

#### 8.6 Result consistency

Results must reflect the set of accepted events, not the order in which they arrived.

A later event can legitimately change an earlier provisional result.

Use a consistent database read boundary for result calculation.

Do not implement unnecessary materialized projections or complex cache invalidation.

Document the query-time reconstruction scalability trade-off.

### 9. Phase 3 — API implementation

Implement the exact required endpoints:

`POST /events`

`GET /races/{race_id}/results`

Support these event types:

- `race`
- `arrival`
- `power_on`
- `clock_check`
- `ring_replaced`

Use the exact JSON field names defined in `TASK.md`.

Do not add mandatory fields.

Do not wrap the race results array in an additional response object.

Required response example:

```json
[
  {
    "ring": "UA-26-0001",
    "speed_m_per_min": 1234.56
  }
]
```

Ensure speed is serialized as a JSON number, not a string.

An accepted event must be durable before returning a successful response.

Identical retries must return a successful 2xx response.

Use consistent error responses for malformed payloads.

Document behavior for unknown races and conflicting event identities.

An existing race with no resolved arrivals should return an empty results array.

Provide a lightweight health endpoint.

Additional endpoints must not modify the mandatory protocol.

### 10. Phase 4 — Test-first correctness verification

Create independently derived expected results.

Do not merely test that implementation outputs match its own internal calculations.

Build a deterministic scenario suite.

At minimum, cover:

**Basic race behavior**

- One bird with known distance and flight duration.
- Multiple birds from different lofts.
- Ranking by speed rather than arrival time.
- Earliest eligible arrival.
- Repeated arrivals.
- Arrival before release.
- Arrival exactly at release.
- Unknown ring.
- Race with no arrivals.
- Subsecond timestamps.
- Two-decimal speed rounding.
- Deterministic ties.

**Delivery reliability**

- Identical event retry.
- Duplicate race registration.
- Duplicate ring replacement.
- Conflicting timer sequence payload.
- Arrival received before race registration.
- Events delivered in reverse order.
- Events delivered in randomized order.
- Concurrent duplicate submissions.

**Clock reconstruction**

- Correct timer before first reset.
- Arrival after reset without calibration.
- Calibration received after arrival.
- Calibration received before earlier-sequence arrival.
- Positive clock offset.
- Negative clock offset.
- Multiple clock resets.
- Independent timer epochs.
- Reset delivered after its related arrivals.
- Arrival whose corrected timestamp precedes release.
- Contradictory clock checks according to documented policy.
- No accidental calibration propagation across epochs.

**Bird identity**

- Direct ring replacement.
- Delayed ring replacement.
- Replacement chain.
- Reverse-order replacement chain.
- Duplicate replacement.
- Cycle or conflict handling.
- Original registered ring in the response.
- No accidental duplicate result rows.

**Infrastructure**

- Application readiness.
- Database migrations.
- Persistence after container restart.
- Persistence after ordinary Compose down/up.
- Actual HTTP ingestion and retrieval.
- Simulator interaction through the public API.

Add a permutation-invariance test:

For the same valid event set, deliver events in several reproducibly shuffled orders, including retries.

The final results must be identical.

Use a fixed seed and report it.

Where practical, implement a small independent reference oracle for valid synthetic scenarios.

Do not duplicate the production algorithm line for line in the oracle.

Use Testcontainers for integration tests where the environment supports it.

Do not silently skip integration failures caused by the implementation.

If Docker is unavailable, report the verification limitation explicitly.

### 11. Phase 5 — Timer simulator

Implement a separate Python simulator using the standard library where practical.

The simulator must communicate exclusively through the public HTTP API.

Do not insert simulator events directly into PostgreSQL.

The simulator should generate realistic seasonal activity:

- Multiple lofts.
- Multiple birds.
- Different race distances.
- Different flight durations.
- Birds that fail to return.
- Repeated loft entries.
- Pre-release entries.
- Unregistered bird entries.
- Timer outages.
- Clock resets.
- Delayed calibrations.
- Duplicate deliveries.
- Out-of-order deliveries.
- Occasional ring replacements between races.

Use reproducible random seeds.

Generate event sequence numbers from simulated timer chronology before applying delivery disorder.

Support configurable simulation pacing.

Wait until the application is ready.

Continue generating or delivering events while the application runs.

Use a separate simulator identity namespace to avoid collisions with external evaluator scenarios.

Avoid overwhelming the database or API.

Provide a documented strategy for simulator restart behavior so that previously used identifiers are not accidentally reused with different payloads.

Include a way to disable or pause simulator traffic during deterministic verification.

Default Docker Compose startup must include the simulator.

### 12. Phase 6 — One meaningful seasonal dispute

Only after mandatory behavior is implemented and tested, implement one additional useful feature:

**Bird reliability over the season.**

Prefer a simple API endpoint rather than a frontend.

Use stable bird identities reconciled through known ring replacement relationships.

Possible metrics:

- Number of registered races.
- Number of races with resolved arrivals.
- Number of races without resolved arrivals.
- Return rate based on observed results.
- Average speed for completed flights.

Distinguish missing evidence from confirmed failure to return.

Because the protocol has no explicit race closure event, do not claim that a bird is permanently lost merely because no arrival is currently known.

Document the provisional nature of these statistics.

If this feature threatens the mandatory verification budget, omit it and document the decision.

Do not implement weather analytics without weather data.

Do not label timer operators as dishonest based solely on clock resets or missing calibration.

### 13. Phase 7 — Docker Compose and reproducibility

Provide:

- Application Dockerfile.
- Simulator Dockerfile.
- `compose.yaml`.
- Database health check.
- Application health check.
- Service startup dependencies.
- Named PostgreSQL volume.
- `.dockerignore`.
- `.gitignore`.
- Maven Wrapper.
- Reproducible migration setup.

Ensure that:

`docker compose up`

starts the application, database, and simulator.

Use documented local development defaults.

Do not require an external `.env` file or secret provisioning for the default local startup.

Do not include real credentials.

Do not bind the database to a public host interface unless required.

Verify image architecture compatibility.

Distinguish:

- Native architecture execution verified.
- Architecture compatibility established from image manifests.
- Architecture execution not tested.

Never claim actual arm64 execution unless it was performed.

Do not use destructive volume removal against unrelated user environments.

Any persistence test must use an isolated Compose project and dedicated test volume.

### 14. Phase 8 — Reviewer experience

The reviewer has 30 minutes and a clean machine with Docker.

Optimize for that situation.

The repository must explain itself without requiring access to the original AI conversation.

Create a concise English `README.md` unless the human owner requests another language.

The README must start with:

1. What this application does.
2. How to start it.
3. How to run a deterministic example.
4. How to run tests.
5. Where to inspect the architectural decisions.
6. Known limitations.

Provide simple commands for:

- Start.
- Stop.
- Inspect logs.
- Run the deterministic verification scenario.
- Run unit and integration tests.
- Verify persistence.

Where possible, provide a container-based test command so reviewers do not need Java, Maven, or Python installed on the host.

Prefer a single verification entry point such as:

`./scripts/verify.sh`

The verification mechanism must:

- Fail with a nonzero exit code on an incorrect result.
- Print a concise result summary.
- Verify actual API responses.
- Use independently calculated expected values.
- Avoid modifying unrelated data.
- Not depend on simulator event timing.

Document expected runtime and prerequisites.

Do not require a reviewer to manually submit dozens of JSON requests.

### 15. Architecture documentation

Maintain `docs/DECISIONS.md` with concise, meaningful architecture decision records.

Explain:

- Why a modular monolith.
- Why immutable event preservation.
- Why query-time reconstruction.
- Why database-enforced idempotency.
- Why timer sequences define clock epochs.
- Why unresolved clock events are not guessed.
- Why certain ring replacement ambiguities cannot be solved from the protocol.
- Why PostgreSQL.
- Why the simulator is separate.
- Why additional infrastructure and frontend were omitted.
- Which limitations are acceptable at the expected scale.
- What would change if the application needed substantially greater throughput.

Each meaningful decision should include:

- Context.
- Decision.
- Alternatives considered.
- Trade-offs.
- Consequences.

Keep the documentation proportional to the project.

Do not generate generic enterprise architecture boilerplate.

### 16. AI-driven development evidence

The assessment explicitly evaluates how AI agents were used.

Maintain a factual `docs/AI_WORKLOG.md`.

For each substantial activity, record:

- Actual date and time where available.
- Agent or tool used.
- Task delegated.
- Material decisions made by the agent.
- Human instructions or feedback actually received.
- Tests and validation actually performed.
- Defects discovered.
- Corrective actions.
- Remaining uncertainties.

Preserve the initial execution instructions in the repository.

When delegating to subagents, use distinct responsibilities where available:

- Domain correctness reviewer.
- Implementation agent.
- Adversarial test reviewer.
- Infrastructure and reproducibility reviewer.

Avoid multiple agents editing the same files concurrently.

Use read-only review agents unless implementation responsibilities are explicitly separated.

If subagents are unavailable, record that fact and perform separate review passes.

Do not claim that a separate model or independent human performed a review unless that actually happened.

Do not invent human approvals.

Do not fabricate agent transcripts.

Distinguish the repository owner's supplied decisions from agent-generated recommendations.

The AI worklog is evidence, not marketing material.

### 17. Git workflow

Preserve meaningful incremental commits.

Suggested logical boundaries:

1. Requirements, assumptions, and agent instructions.
2. Domain model and correctness tests.
3. Event persistence and API.
4. Clock and identity reconstruction.
5. Simulator and Docker Compose.
6. Integration tests and reviewer verification.
7. Documentation and final corrections.

Adjust these boundaries to actual implementation progress.

Do not fabricate commit history.

Do not create empty commits simply to suggest progress.

Do not modify Git author identity without approval.

Do not commit:

- Secrets.
- Personal information.
- CV files.
- Other employers' proprietary materials.
- Local AI tool caches.
- Database dumps.
- Build artifacts.
- Unnecessary generated files.

Do not push or publish the repository.

### 18. Security and privacy gate

Before final verification:

- Inspect tracked files.
- Inspect staged changes.
- Inspect relevant Git history.
- Search for accidental credentials.
- Review Docker configuration.
- Ensure the application does not contact external services at runtime.
- Verify that the solution does not contain material from unrelated projects.
- Verify that synthetic data is clearly identified.

Keep the implementation appropriate for a trusted local assessment environment.

Document that authentication and production deployment hardening are outside the assessment scope.

Do not add superficial security features that compromise delivery time.

### 19. Independent red-team review

After implementation, perform an adversarial review.

Assume the evaluator is deliberately attempting to break the result engine.

Review:

- Whether late events change previously incorrect results.
- Whether sequence ordering is respected independently of timestamp ordering.
- Whether clock calibration leaks into incorrect epochs.
- Whether unresolved times produce false winners.
- Whether duplicates change results.
- Whether ring reconciliation corrupts historical entries.
- Whether valid events are rejected due to missing dependencies.
- Whether rounding changes ranking.
- Whether the simulator interferes with external scenarios.
- Whether the response contract matches exactly.
- Whether database persistence is real.
- Whether clean installation requires undocumented tooling.
- Whether architecture claims exceed implementation reality.

Classify findings as:

- P0: incorrect mandatory behavior.
- P1: meaningful quality or reproducibility issue.
- P2: optional improvement.

Fix P0 findings first.

Do not expand the feature set during the final review.

Record findings and actual corrections.

### 20. Clean-clone verification

Before claiming completion:

1. Verify the intended working tree changes are committed.
2. Clone the local repository into a new temporary directory.
3. Use an isolated Compose project name.
4. Build and start the complete system from the clone.
5. Wait for application readiness.
6. Execute the external verification scenario.
7. Execute the test suite.
8. Verify database persistence across ordinary Compose down/up.
9. Confirm the simulator starts and produces events.
10. Record actual commands and results.
11. Clean up only assessment-specific temporary resources.

Do not use files or build outputs from the original working directory to make the clean-clone verification pass.

If clean-clone verification cannot be performed, state that explicitly and provide exact reproduction commands.

Do not claim the assessment is ready for submission without disclosing failed or unexecuted mandatory checks.

### 21. Time allocation

Target the following maximum engineering budget, adjusted for time already spent:

- Requirements and critical design: 15 minutes.
- Domain correctness and tests: 50 minutes.
- Persistence and API: 40 minutes.
- Simulator and Docker Compose: 25 minutes.
- Integration tests and verification scripts: 25 minutes.
- Documentation and agent evidence: 15 minutes.

Target agent implementation and verification budget: 170 minutes.

Reserve approximately 70 minutes of the total four-hour assessment budget for independent review, human decisions, final corrections, and submission preparation.

Use actual elapsed time, not invented estimates, to decide when to stop.

When approaching the time limit:

- Freeze feature development.
- Remove unnecessary complexity.
- Prioritize failing mandatory tests.
- Preserve a runnable repository.
- Document incomplete work.

Do not exceed the agreed assessment limit merely to complete optional functionality.

### 22. Definition of done

The assessment is ready for human review when:

- The mandatory API contract is implemented.
- Valid events are accepted independently of delivery order.
- Duplicate events are handled correctly.
- Clock reconstruction works across reset epochs.
- Race results use corrected flight durations.
- Registered ring identifiers are preserved in responses.
- PostgreSQL persistence is implemented.
- Compose starts all required services.
- The simulator sends events through the real API.
- Automated correctness tests pass.
- A clean-clone verification has been attempted and its actual outcome documented.
- Architecture decisions and assumptions are documented.
- Actual AI-assisted development evidence is preserved.
- Git history is incremental and unsquashed.
- Privacy review has been performed.
- Remaining limitations are explicit.

Optional features are not required for completion.

### 23. Final delivery report

Return a factual report containing:

**A. Executive summary**

What was implemented and what remains incomplete.

**B. Architecture**

Major decisions and trade-offs.

**C. Requirements coverage**

Each mandatory requirement marked:

- PASS
- FAIL
- NOT VERIFIED
- PARTIAL

Include supporting evidence.

**D. Tests**

- Actual test commands.
- Actual results.
- Unit and integration test counts where available.
- Important scenarios covered.
- Scenarios not verified.

**E. Git evidence**

- Current branch.
- HEAD commit.
- Commit history summary.
- Working tree status.

**F. Reproducibility**

- Docker Compose verification.
- Clean-clone verification.
- Persistence verification.
- amd64 verification status.
- arm64 verification status.

**G. Known limitations**

All unresolved technical and domain issues.

**H. AI involvement**

What was delegated, how results were verified, and what corrections were made.

**I. Human review package**

Provide concise preparation material for a technical interview:

- Why this architecture.
- Why not Kafka or microservices.
- Why results are reconstructed from events.
- How clock epochs work.
- How duplicate delivery is handled.
- Which protocol ambiguities cannot be resolved.
- What would change at production scale.
- What was intentionally omitted.
- What you would implement with another day.

**J. Final status**

Choose one:

- READY FOR INDEPENDENT REVIEW
- READY WITH DOCUMENTED LIMITATIONS
- NOT READY

Do not select a successful status merely because code was generated.

### 24. Execution behavior

Start by inspecting the repository and reading `TASK.md`.

Then proceed through implementation and verification.

Do not stop after presenting an implementation plan.

Do not wait for approval of routine reversible engineering decisions.

Do not repeatedly ask questions that can be resolved through documented assumptions.

Do not produce placeholder implementations.

Do not hide defects.

Do not optimize for appearing impressive.

Optimize for correctness, clarity, reproducibility, and defensible engineering judgment.

Begin execution.
