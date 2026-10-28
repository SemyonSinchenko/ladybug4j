# Design

## Context

- `build-logic/.../JmhPlugin.kt` (`ladybug4j.jmh`) gives `common`, `function`,
  `storage`, `codegen`, and `main` a `jmh` source set and a per-module `jmhSmoke` task
  (`-Pjmh.include`, results in `<module>/build/jmh/smoke.json`). `check` compiles the
  `jmh` sources but runs nothing. The ten existing benchmark classes stay as they are.
- JMH writes `META-INF/BenchmarkList` per source set. One JVM cannot run several
  modules' lists on one classpath, because only the first resource is read.
- No `jdk.jfr` use exists yet.
- Prepare runs in `Connection.prepare` (`main`): `Parser.parseQuery` → `Binder.bind` →
  `PlannerStatistics.collect` → `Optimizer.optimize` (which calls `Planner.plan`
  internally) → `PhysicalMapper.map` → `CodegenBackend.prepare`. Execution runs in
  `Connection.executeExclusive` → `QueryProcessor.execute` → one `Task` per pipeline →
  `Task.runWorker` per worker.
- Sources claim morsels themselves (`NodeScanMorsels.next`, `FactorizedTableScan`,
  single-claim sources). There is no central dispatcher.
- Counters already exist:
  - `OperatorProfile`: worker-local `long[]` per (metric, operator), merged into
    `QueryProfile` once per worker.
  - `ScanMetrics`: worker-local plain longs, including pins, bytes decoded, and
    `bytesCopied[CopyReason]`.
  - `MemoryMetrics`: shared per execution, atomic. Holds whole-query copies per
    `CopyReason`.
- Codegen: `RegionCompilation.compile` calls `StageCache.getOrCompile`, which returns
  `HIT`, `MISS`, or `TIMEOUT`, and keeps render and compile nanos per region.
- No command runs a query against a database path. `benchmark` is a build-support
  project (Python `Exec` tasks only) and is outside the runtime dependency-edge table.

## Goals / Non-Goals

**Goals:**
- One sequential, bounded JMH command whose results are self-describing files.
- JFR events that cost nothing when off, and that agree with `QueryProfile` when on.
- One command that profiles one query and writes a summary.

**Non-Goals:**
- Replacing `QueryProfile`. It stays the exact, always-on profile, and JFR adds
  time-line attribution next to it.
- New benchmarks or changes to existing benchmark bodies.
- The root `benchmark` task that refuses full LDBC matrix runs stays untouched.
- Regression comparison between result directories, or dashboards.
- An async-profiler or any new dependency. JFR and JMH's built-in `gc` and `jfr`
  profilers are enough.

## Decisions

### D1. Root `jmh` task over per-module run tasks, serialized by a build service
`JmhPlugin` replaces `jmhSmoke` with a `jmhRun` `JavaExec` per module, which is not
documented as a command. The root `jmh` task depends on every `jmhRun`. All `jmhRun`
tasks use one shared `BuildService` with `maxParallelUsages = 1`, so `--parallel`
cannot overlap benchmark JVMs.

The preset, include regex, JFR flag, and the run directory
(`build/perf/<yyyyMMdd-HHmmss>-jmh/`, UTC) are resolved once in the root project and
read by the module tasks. An unknown preset fails at configuration time, so no JVM
starts.

Alternative considered: merge all `jmh` outputs onto one classpath and one JMH
invocation. This breaks on the per-source-set `BenchmarkList`, and it would mix module
classpaths.

### D2. Include filtering before launch
At execution time each `jmhRun` reads its compiled `META-INF/BenchmarkList` and checks
the include regex against the benchmark names, using JMH's `find` semantics. A module
with no match is skipped (`onlyIf`). The root task fails afterwards if no module ran,
naming the regex.

This avoids JMH's own "No matching benchmarks" failure per module. It also avoids
starting a JVM just to list benchmarks.

### D3. Presets as a fixed table in the plugin
| preset | forks | warmup | measurement | timeout per module |
|---|---|---|---|---|
| `smoke` | 1 | 2 × 1 s | 3 × 1 s | 20 min |
| `full` | 3 | 5 × 2 s | 10 × 2 s | 6 h |

Both presets pass `-prof gc -foe true -rf json -rff <dir>/<module>.json`. The values
live in one Kotlin table rather than in properties, so a preset means the same thing
in every run record. `full` is not blocked technically. `AGENTS.md` already makes it
maintainer-run.

### D4. Run record written by the build, not by JMH
The root `jmh` task writes `<dir>/run.json` before the module tasks start. The record
holds:
- the preset, include regex, JFR flag, and exact JMH argument list;
- the toolchain JDK's vendor and version, taken from the resolved `JavaLauncher`
  metadata;
- the JVM flags passed to forks;
- the CPU model from `/proc/cpuinfo` (`unknown` when unreadable);
- the logical CPU count, `os.name`/`os.version`/`os.arch`, and the start time.

JMH's own JSON already records `jdkVersion`, `vmName`, and `jvmArgs` for each
benchmark, and the record does not duplicate them.

### D5. JFR in JMH through JMH's `jfr` profiler and a committed settings file
`-Pjfr=true` adds `-prof jfr:dir=<dir>/jfr;configName=<settings>`. The settings file
is `benchmark/perf/ladybug4j.jfc`: the JDK `default` settings plus every
`ladybug4j.*` event enabled. JMH writes one recording per benchmark and parameter
combination.

### D6. Event set and names
All events use `@Name("ladybug4j.<Event>")` and `@Category({"Ladybug4j", <layer>})`,
with stack traces disabled.

| Event | Module | Emitted | Key fields |
|---|---|---|---|
| `PreparePhase` | main | per phase per prepare | statementId, phase (`PARSE`, `BIND`, `STATISTICS`, `PLAN`, `OPTIMIZE`, `MAP`, `CODEGEN`), failed |
| `Query` | main | per execution | executionId, statementId, workers, rows, pipelines, memory high water, copied bytes per `CopyReason` (from the `MemoryMetrics` snapshot, read once at the end) |
| `RegionCompile` | codegen | per region compilation request | regionId, first operator, cacheStatus, generated or scalar, renderNanos, compileNanos |
| `PipelineTask` | processor | per `Task.run` | executionId, pipelineId, workers, cpuNanos |
| `TaskWorker` | processor | per `Task.runWorker` | executionId, pipelineId, worker index, morsels, allocated bytes of the worker thread |
| `Morsel` | processor | per claimed morsel | executionId, pipelineId, worker, source operator ID and type, range start/end, source rows, sink rows, bytes decoded, pages pinned, copied bytes per `CopyReason` |
| `OperatorMorsel` | processor | per morsel × operator of the pipeline | executionId, pipelineId, operatorId, operator type, rows in, rows out, timeNanos |

Mapping to the proposal's terms:
- **query:** `Query`.
- **pipeline:** `PipelineTask`. The native-shaped `Task` executes exactly one
  pipeline.
- **task:** `TaskWorker`, one worker's share of the task.
- **morsel:** `Morsel` and `OperatorMorsel`.
- **operator kind:** `PhysicalOperatorType`. The coarser `PhysicalOperatorKind` is a
  capability tag, not a per-operator identity.

There is one `OperatorMorsel` event per operator rather than array fields, because
JFR events only have scalar fields. Its count is bounded by morsels × plan size, which
the hot-path rules allow per morsel.

Statement and execution IDs come from per-`Database` `AtomicLong` counters, read once
per prepare or execute. `ExecutionContext` carries the execution ID to the processor.

### D7. Split `Planner.plan` out of `Optimizer.optimize`
`Optimizer` gains `optimize(BoundStatement, LogicalPlan reference, statistics,
snapshotId)`. The existing overloads plan first and then delegate to it.
`Connection.prepare` calls `Planner.plan` and the new overload, so `PLAN` and
`OPTIMIZE` are timed separately. Behavior is unchanged, and the optimizer tests keep
passing.

### D8. Worker-level gate, worker-local deltas
At the start of `Task.runWorker`, one probe decides whether recording is on, for
example `new MorselEvent().isEnabled()`. The result is a final boolean in the
worker's `MorselTracker`. Inside `WorkerContext`, the tracker is the only object
sources call:
- `morselClaimed(sourceOperator, start, end)` when a morsel is claimed;
- `sourceExhausted()` at the end.

When the gate is off, both calls return after a single branch. There is no field
write, no allocation, and no shared access.

When the gate is on, the tracker does the following:
- At worker start it allocates one scratch `long[]` per worker, the same shape as
  `OperatorProfile`'s counters.
- At each morsel boundary it diffs the worker's `OperatorProfile` and the source's
  `ScanMetrics` against the scratch.
- It commits one `Morsel` and N `OperatorMorsel` events, then copies the current
  values into the scratch.

Sink rows are the sink operator's rows in. Non-scan sources report zero bytes decoded
and pinned. Whole-query copies per reason come from the `Query` event.

Alternative considered: check `isEnabled()` per morsel. That costs one object per
morsel when off and depends on escape analysis, so the gate is evaluated per worker
instead. A recording that starts while a worker runs misses that worker's morsels.
This is acceptable, and the spec only promises queries that start after the recording.

### D9. `profileQuery` lives in a new `benchmark` Java source set
`benchmark` applies `ladybug4j.jvm` and `ladybug4j.incubator-vector` and depends on
`:main`. This is allowed because `benchmark` is a build-support project outside the
edge table. `QueryProfiler` (main class) and `ProfileSummary` (a record plus JSON and
text writers) use only `Database`/`Connection`/`QueryResult` and `jdk.jfr`.

Flow:
1. Validate the arguments and open the database read-only.
2. Run the warmups (default 3).
3. Read the start values of `ThreadMXBean.getThreadAllocatedBytes` over all live
   threads.
4. Start a `jdk.jfr.Recording` with `ladybug4j.jfc` settings, execute once, and stop
   the recording.
5. Read the end allocation values.
6. Dump to `build/perf/<ts>-profile/query.jfr`.
7. Parse the dump with `RecordingFile`, aggregate it, and write `summary.json` and
   `summary.txt`.

What the summary takes from the recording:
- GC counts and pauses from `jdk.GarbageCollection`;
- the top 10 allocating types from `jdk.ObjectAllocationSample` weights;
- operator time and rows from `OperatorMorsel`.

`profileQuery` is a `JavaExec` with a 10-minute timeout and no dependency from `check`.
The summary does its JSON writing by hand, the same way `SupportMatrix` does, with no
new dependency.

### D10. Tests
New test classes, and the tier each belongs to:
- `JfrEventsTest` (main): unit. It runs over the committed `benchmark-small-db`, which
  is used only as input, so it is a migration target for change 52. It runs an
  in-process `Recording`, then:
  - checks that the phase events and the query event correlate;
  - checks morsel and operator events against `QueryProfile`, with 1 and 4 workers;
  - checks a failed bind;
  - checks a cache miss followed by a hit.
- `MorselTrackerAllocationTest` (processor): unit, using `AllocationBudget`. It checks
  zero bytes per claim/exhaust when the gate is off.
- `PipelineRuntimeTest.perBatchBytes`: unchanged, and must still pass.
- `QueryProfilerTest` (benchmark): unit, over the same fixture. It checks the summary
  against `QueryProfile`, the missing-argument failures, and the unsupported-query
  failure. It runs in process and starts no `JavaExec`, so the native-process gate
  stays clean.

The Gradle-level behavior is checked by `JmhPluginTest`, a build-logic `TestKit`
test. It covers the unknown preset, the include that matches nothing, skipped modules,
and the run record fields. Each case runs against a tiny generated project with one
trivial benchmark under the real `smoke` preset (about 5 s of measurement), so no
test-only preset override exists.

## Risks / Trade-offs

- **`OperatorMorsel` volume:** large plans over many small morsels produce many
  events. → These events are only on when a recording enables them; the JDK `default`
  settings do not. `ladybug4j.jfc` is opt-in through `-Pjfr` and `profileQuery`.
- **Probing `isEnabled()` per worker misses a recording that starts mid-worker.** →
  This is documented in D8, and the spec only covers recordings started before the
  query.
- **JMH's `configName` might not accept a file path in 1.37.** → Check this during
  task 1. If it does not, use the `default` config and pass the `ladybug4j.*`
  enablement through `-XX:FlightRecorderOptions`/`jvmArgsAppend` instead. The spec
  only requires the events to be present.
- **Timing a phase adds two `nanoTime` calls and one event per phase per prepare.**
  → This is per prepare, not on a hot path.
- **TestKit runs of JMH are slow.** → Only one TestKit case starts a benchmark JVM
  (one trivial benchmark, smoke preset); the others fail before launch. The test task
  has a 5-minute timeout.
- **`ThreadMXBean` allocated bytes over all threads include JFR's own threads.** → The
  summary labels the number "JVM allocated bytes during the recorded run" and uses the
  JFR samples for attribution.
