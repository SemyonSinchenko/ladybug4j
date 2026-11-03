# Tasks

Design D2 and D3 fix the order: the timing fields first, then the AWS attribution phase, then the
gate. Raw output goes to `.agents-memory/104-6/` only; numbers with their exact scope go into
design.md under a new "Session report".

## 1. Timing fields (design D1)

- [ ] 1.1 Add `queuedNanos` and `setupNanos` to `ladybug4j.TaskWorker`: capture the submission time in `Task` and `StreamingTask` only when the worker event is enabled, and set `setupNanos` from the worker's start to its first morsel claim (or to its end when it claims none). Add a `processor` test for the "Worker and query timings bracket the execution" scenario's worker part. Verify that it passes, and that the existing event tests (`Morsel events match the profile`, `Event granularity`, `Events are correlated`) pass unchanged.
- [ ] 1.2 Add `callerCpuNanos` and `resultWaitNanos` to `ladybug4j.Query`: the calling thread's CPU time from `Connection.execute` to the end of production, and its summed wait in the result stream's take and ready calls, both taken only when the event is enabled. Add a `main` test for the scenario's query part. Verify that it passes.
- [ ] 1.3 Add the test-only option that caps every pipeline at one worker (design D2, setting 2), next to the existing execution test seams; no user-facing option. Verify with a test that a 4-thread database under the cap runs each pipeline with one worker.
- [ ] 1.4 Verify the "Timings cost nothing while disabled" scenario: `ExecutionAllocationBudgetTest`, `ExecutionOwnerBudgetTest`, `ScanAllocationBudgetTest`, `PooledScanAllocationBudgetTest`, and `AggregateAllocationTest` pass unchanged, and a test shows that no timing field is read while the events are disabled.
- [ ] 1.5 Run `timeout 900s ./gradlew :common:test :storage:test :processor:test :codegen:test :main:test --no-daemon`. Verify that it is green; rerun known-flaky tests alone before attributing a failure to this change.

## 2. Attribution phase (design D2)

- [ ] 2.1 Add the attribution phase to `benchmark/harness/remote/session.py`: q01, q03, q08, and q09 through the bench jar, 1 000 measured runs per setting, with `benchmark/perf/ladybug4j.jfc` and the handshake log, in the four settings of design D2, and a script that turns the recordings into one row per query and setting (median wall time, calling-thread CPU, queue wait, worker setup, worker work, result wait, join gap, handshake time, and the unexplained rest). Every step bounded, stdin from `/dev/null`. Verify with a dry run on the laptop over the SF0.1 database that the table is produced and its parts add up within each execution.
- [ ] 2.2 Laptop smoke of the phase: record the table, with its exact local scope, in design.md "Session report" as proportions only. Verify that the parts of q03 at 1 worker explain at least 90 % of its recorded wall time, or name what is missing.

## 3. AWS session and gate (design D3)

- [ ] 3.1 AWS session: ask the maintainer for an instance, then run calibration 1 and the attribution phase over this change's tree. Record the calibration, the attribution table per query and setting, the recorded against unrecorded medians (the change 104.5 JMH scores as the reference), and the instance's frequency facts in design.md "Session report". Verify that the table explains at least 90 % of the median wall time of q03 and q08 in settings 1 and 3; if not, record the unexplained part and what would measure it, and stop and report to the maintainer.
- [ ] 3.2 Decision gate: report the table to the maintainer with a recommendation for the follow-up change, ranked by the share of wall time each part holds. Verify that the maintainer's decision, with its date, is recorded in design.md.

## 4. Final gates

- [ ] 4.1 Final gates: `timeout 600s ./gradlew checkFormat --no-daemon`, `timeout 600s ./gradlew check --no-daemon`, and `git diff --check`. Regenerate `support-matrix.json` and `build-manifest.json` and confirm that no support entry changed status. Verify that all are green and that `git status --porcelain` shows nothing belonging to the change left untracked.

## Workflow follow-up

- This change starts only after change 104.5 is archived (order table of `openspec/README.md`).
- Archive the change (`/openspec-archive-change`) after the maintainer's decision at 3.2, syncing the `benchmark/perf-harness` delta.
- The maintainer commits from the host. The committed tree alone must build and pass its tests.
