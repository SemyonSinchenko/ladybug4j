# Tasks

## 1. JMH entry point and presets

- [x] 1.1 Verify that JMH 1.37's `jfr` profiler accepts a `.jfc` file path in `configName`. Record the finding and the fallback chosen (design D5 risk) in `openspec/changes/27-add-jmh-jfr-harness/notes.md`. Done when the note exists and names the exact profiler option string used.
- [x] 1.2 Add `benchmark/perf/ladybug4j.jfc`: the JDK `default` settings plus every `ladybug4j.*` event enabled. Done when `jfr configure`/`jfr summary` on the JDK accepts the file.
- [x] 1.3 In `JmhPlugin.kt`, replace `jmhSmoke` with a per-module `jmhRun` `JavaExec` (D1–D3). It uses the preset table, `-prof gc`, JSON output to `<run dir>/<module>.json`, the per-preset timeout, the shared single-use `BuildService`, and `onlyIf` include filtering over the compiled `META-INF/BenchmarkList`. Done when `./gradlew tasks --all` lists `jmhRun` and no `jmhSmoke` in each of the five JMH modules.
- [x] 1.4 Register the root `jmh` task (D1, D4). It resolves `-Ppreset` (default `smoke`; an unknown preset fails at configuration time), `-Pinclude`, and `-Pjfr`. It creates `build/perf/<ts>-jmh/` and writes `run.json`. It depends on every `jmhRun` and fails when no module ran. Done when `timeout 900s ./gradlew jmh -Pinclude=VectorIdHashBenchmark --no-daemon` writes `function.json` and a complete `run.json`, and starts no other module's JVM.
- [x] 1.5 Add a TestKit test in `build-logic`, wired into root `check`, with a 5-minute timeout. It covers: unknown preset fails before any JVM; an include matching nothing fails naming the regex; a non-matching module is skipped; a `smoke` run of one trivial benchmark writes JMH JSON plus a run record with every field in the spec; two runs leave two directories. Done when the test passes under `./gradlew check`.
- [x] 1.6 Run `timeout 900s ./gradlew jmh -Pinclude=PipelineBenchmark -Pjfr=true --no-daemon` and confirm that JFR files appear under `<run dir>/jfr/`. They contain no `ladybug4j` events yet; event presence is checked in 4.4.

## 2. Prepare-phase and query events (main, optimizer)

- [x] 2.1 Add the `Optimizer.optimize(BoundStatement, LogicalPlan, Optional<PlannerStatistics>, long)` overload. Route the existing overloads through it (D7). Done when the `optimizer` tests pass unchanged.
- [x] 2.2 Add the `PreparePhaseEvent` and `QueryEvent` JFR classes in `main` (D6). Add statement and execution ID counters on `Database`, and carry the execution ID in `ExecutionContext`. Done when the classes compile and `ExecutionContext` exposes the ID to processor code.
- [x] 2.3 Time and emit the seven phases in `Connection.prepare`, marking a failed phase and emitting no later phases. Emit `QueryEvent` at the end of `executeExclusive`, with copies per `CopyReason` from the `MemoryMetrics` snapshot. Done when `JfrEventsTest` covers phase/query correlation, row count, and the failed-bind scenario, and passes.

## 3. Codegen events

- [x] 3.1 Add `RegionCompileEvent` in `codegen`. Emit it from `RegionCompilation.compile` with the region, first operator, cache status, generated or scalar outcome, and render and compile nanos. Done when `JfrEventsTest` covers the eager miss-then-hit scenario (nonzero compile time only on misses) and passes.

## 4. Pipeline, worker, and morsel events (processor)

- [x] 4.1 Add the `PipelineTaskEvent`, `TaskWorkerEvent`, `MorselEvent`, and `OperatorMorselEvent` classes, and the worker-local `MorselTracker` with its per-worker gate (D8), reachable from `WorkerContext`. Done when `MorselTrackerAllocationTest` shows zero bytes per claim and per exhaust with the gate off.
- [x] 4.2 Call the tracker from every morsel source: `ScanNodeTable` (through `NodeScanMorsels`), `FactorizedTableScan`, `PrimaryKeyScanNodeTable`, and `DummyScan`, plus any other source found by searching for morsel claims. Diff `OperatorProfile` and `ScanMetrics` at boundaries. Done when, for a scan–extend–result plan with 1 and 4 workers, the `JfrEventsTest` counts of morsel events equal the profile's `MORSELS`, and per-operator output rows summed over `OperatorMorsel` equal the profile.
- [x] 4.3 Emit `PipelineTaskEvent` from `Task.run` and `TaskWorkerEvent` from `Task.runWorker`. Every processor event carries the execution ID. Done when `JfrEventsTest` checks that two consecutive queries' events carry distinct, matching execution IDs, and no event count scales with batches.
- [x] 4.4 Re-run `PipelineRuntimeTest` (`perBatchBytes`), `HashJoinTest`, `SemiMaskerTest`, and the `main` pipeline allocation tests, and confirm per-batch bytes are unchanged. Repeat the 1.6 smoke run and confirm that the JFR files now contain `ladybug4j.Query` events.

## 5. Single-query profile command (benchmark)

- [x] 5.1 Give `benchmark` a Java source set (`ladybug4j.jvm`, `ladybug4j.incubator-vector`, dependency on `:main`). Confirm that `checkDependencyEdges` and the native-process gate stay green. Done when `./gradlew :benchmark:compileJava` passes and `NativeProcessGateTest` reports the benchmark classes as scanned.
- [x] 5.2 Implement `QueryProfiler` and `ProfileSummary` (D9). This covers argument validation (missing `db` or `query` fails before opening), `@file` queries, codegen mode, warmups, the recorded run, allocation and GC, top allocating types, and the JSON and text summaries. Done when `QueryProfilerTest` covers summary-vs-profile rows, every phase present, the GC/allocation fields, a missing argument, and an unsupported query writing no summary, and passes.
- [x] 5.3 Register `:benchmark:profileQuery` as a `JavaExec` with a 10-minute timeout, outside `check`. Done when `timeout 300s ./gradlew :benchmark:profileQuery -Pdb=fixtures/native-v47/optimizer/benchmark-small-db -Pquery='MATCH (a:Person)-[:knows]->(b:Person) RETURN a.ID' --no-daemon` writes `query.jfr`, `summary.json`, and `summary.txt`, and the fixture's checksum is unchanged.

## 6. Documentation and integration

- [x] 6.1 Update the root `README.md` standard-commands table with the `jmh` and `profileQuery` rows. Replace the `jmhSmoke` and `-Pjmh.include` mentions in `JmhPlugin.kt` KDoc, `AGENTS.md`-referenced docs, and the benchmark READMEs. Done when `grep -rn "jmhSmoke\|jmh.include"` outside `openspec/changes/archive` and `ladybug/` finds nothing.
- [x] 6.2 Confirm that the task graphs of `check`, `build`, `test`, and `integrationTest` contain no `jmh`, `jmhRun`, or `profileQuery` task (for example with `--dry-run`). Done when the dry-run output is recorded in `notes.md`.
- [x] 6.3 Regenerate `build-manifest.json` and `support-matrix.json`, and confirm that the support matrix has no change in capability claims. Run `timeout 600s ./gradlew checkFormat --no-daemon`, `timeout 600s ./gradlew check --no-daemon`, and `git diff --check`. Done when all pass. Record the commands and the 1.4/1.6/5.3 smoke results (exact scope, not a benchmark conclusion) in `notes.md`.

## Workflow follow-up

- The maintainer commits the change from the host; the container cannot commit.
- Archive the change and sync the `benchmark/perf-harness` and `project/baseline` deltas.
- Verify that the committed tree alone builds and passes `check`.
