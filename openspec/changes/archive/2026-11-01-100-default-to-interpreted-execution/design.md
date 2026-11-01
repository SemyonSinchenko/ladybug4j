# Design

## Context

See proposal.md (Why). Current state at `90b616d`:

- `CodegenOptions.defaults()` returns `Mode.EAGER`. Every default path inherits it:
  `DatabaseOptions.defaults()`, `QueryProfiler` (its `--codegen` default reads
  `CodegenOptions.defaults().mode()`), and `ClientSession.open`, which maps an explicit mode
  name onto `defaults().withMode(...)`.
- The Python package has its own default: `Database.__init__` sends `(codegen or
  "eager").upper()`, and the CLI option table (`cli.py`, `--codegen`) shows `eager` as its
  default. `python/embedding` pins `by default eager`; `python/cli` does not pin a default.
- Generated-stage coverage is decided in one place: `Capabilities.classify` maps a node to
  a `NodeClass` from its `ScalarImplementation`, first-input `PhysicalTypeId`, flatness,
  and the species policy. `StageIRBuilder` turns placeholder families and literals without
  a slot type into `UNSUPPORTED` nodes before classification. Every switch is exhaustive
  without `default` (change 30), so a later change that adds a `ScalarImplementation`
  value must place it in the classifier explicitly.
- Production sources that import `jdk.incubator.vector`: `function/hash/VectorHashFunctions`,
  `function/string/AsciiVectorKernels`, `codegen/{StageCompiler, SpeciesPolicy,
  CodegenTemplates, StageCacheKey}`, `codegen/runtime/VectorOps`, and
  `main/{StartupValidator, MainContracts}`.
- Several tests obtain eager behavior only through `CodegenOptions.defaults()`: for example
  `PipelineFixture` (field named `eager`), `Differential`, `TestStages`,
  `StatementStagesTest`, `StageCacheTest`, `CodegenExplainTest`, `JfrEventsTest`,
  `CodegenModesTest`, and `GeneratedRegionStateTest`.
- `OperatorMorselEvent.timeNanos` is wall time inside the operator's `getNextTuple`,
  **including** its inputs. `ProfileSummary` aggregates it per operator type and does not
  subtract children.
- `profileQuery` has no worker-count argument. Its worker count is
  `ExecutionOptions.defaults()`, which is `Runtime.availableProcessors()`.

## Goals / Non-Goals

**Goals:**
- One default, `INTERPRETED`, for every entry point that does not name a mode: Java
  `DatabaseOptions`, `profileQuery`, and the Python `Database` and CLI.
- A test that turns any coverage growth into a visible spec delta until change 105.
- A recorded Amdahl ceiling for filter/projection codegen on the change 47 regression set,
  as input to change 104.

**Non-Goals:**
- No new `profileQuery` options, no change to the profile summary format, no new JFR event.
- No change to `ClientSession.open`: it already requires an explicit mode name.
- No change to how the template pipeline compiles, caches, or falls back.

## Decisions

### D1. The default lives in `CodegenOptions.defaults()` only

`defaults()` returns `Mode.INTERPRETED`; its Javadoc says so. Every Java entry point
already derives from it, so nothing else in Java changes. The Python package keeps its
own literal default because it must send a mode name across the bridge; it becomes
`"interpreted"`, and the CLI table's displayed default follows.

Alternative: send an empty mode from Python and let Java pick. Rejected: `ClientSession`
requires one of four names (`main/client-session`), and changing that contract is out of
scope.

`CodegenOptions` is not a contract file (`contract/HUMAN_OWNED`), so no contract hash
changes.

### D2. Tests that mean eager say eager

Every test that relies on compilation calls `withMode(Mode.EAGER)` explicitly instead of
relying on `defaults()`. Tests that only need a valid options record keep `defaults()`.
To find them all: switch the default first, run `:codegen:test`, `:main:test`, and
`:benchmark:test`, and fix every failure by naming the mode. A test is never weakened to
pass; if a test asserted generated execution, it keeps that assertion under explicit
eager mode. The generated-versus-scalar differential suites (`Differential`,
`PipelineFixture`, `CodegenModesTest` verification cases) must still run their generated
side; their pass count does not drop.

`JfrEventsTest` asserts `RegionCompile` events. It opens with `defaults()`, so it moves to
explicit eager mode.

### D3. The coverage pin is a classifier table, not a source scan

The pin test (`codegen` test source set, `CodegenCoveragePinTest`) builds, for every
`ScalarImplementation` × `PhysicalTypeId` × {flat, unflat}, a minimal one-call `StageIR`
and classifies it with `Capabilities.classify` under a species policy that supports every
lane type (so species absence does not hide coverage). It collects the triples whose class
is not `UNSUPPORTED` and compares them with a literal sorted list in the test. On
mismatch, the failure lists the added and removed triples and says that coverage is frozen
until change 105.

The second half of the pin lists the production `.java` files under every subproject's
`src/main` that import `jdk.incubator.vector` and compares them with a literal list. It
follows the existing architecture tests, which read source files from the repository.

Why not hash `CodegenTemplates.java`: a hash fails on every refactoring and says nothing
about coverage. The classifier is what decides whether a template runs, so pinning its
output pins coverage exactly. A new `ScalarImplementation` that a later change classifies
`UNSUPPORTED` passes the pin without edits, which is the intended path during the freeze.

Literal and column types are covered through the classifier too: an operation whose
operand cannot be rendered is `UNSUPPORTED` at the operation's input type. If the
implementer finds a literal or column type that `StageIRBuilder` accepts but that no
classified operation consumes, it is not coverage and stays outside the pin.

Change 105 deletes this test and replaces it with its own coverage rule
(`openspec/README.md`, “Generated-stage coverage is frozen from change 100 until change
105 lands”).

### D4. The smoke measurement uses existing tools plus a scratch script

Scope, fixed before running:
- SF0.1 built by `make ldbc-dataset` (change 47), the 30 queries under
  `benchmark/harness/workload/queries/`;
- local container, the maintainer's laptop or the agent container, whichever runs it,
  recorded with CPU model, core type, and JDK;
- smoke only, one profile per query and mode; not a benchmark.

Single worker without new options: run each `make profile-query` under `taskset -c <cpu>`
on one performance core (on a hybrid CPU, identify one from `lscpu --extended` max MHz).
The JVM then reports one available processor, so the default worker count is 1. Each
`summary.json` records the worker count per pipeline; a profile that shows more than one
worker is discarded.

Runs per query:
1. `CODEGEN=interpreted`, default warmups;
2. `CODEGEN=eager`, default warmups;
3. `CODEGEN=eager WARMUPS=0`, for the first-compile `CODEGEN` prepare phase in a fresh
   JVM. Each `make profile-query` is a new JVM, and with no warmup the recorded prepare
   misses the stage cache. The `RegionCompile` events of that recording must report
   misses; otherwise the run is discarded.

Expression-stage share: an uncommitted scratch script reads `query.jfr` with
`jfr print --json`. For each pipeline it takes the regions from the plan (operator IDs of
each expression-stage region, from `explainCodegen`) and computes region time as the
inclusive time of the region's last operator minus the inclusive time of the operator
feeding its first operator, summed over morsels and workers. The share is region time over
the query's execution time from its `ladybug4j.Query` event. Before trusting the number,
the implementer checks on one query that operator-time attribution is the same shape in
interpreted and eager modes; if a generated region reports its time under a different
operator, the script follows that and this section says so.

The script and raw outputs are uncommitted scratch. This design gets
one table, filled at implementation: query, row count, interpreted wall time, eager wall
time, region share (interpreted), region share (eager), first-compile `CODEGEN` phase time.
It also gets the scope line above and every failure or discarded run. The maximum region
share is the Amdahl ceiling handed to change 104.

#### D4 results

Scope: smoke only, one profile per query and mode, not a benchmark. SF0.1 built by
`make ldbc-dataset`, passing `make ldbc-compatibility THREADS=1` (65 passed, 0 failed) before
the runs; the 30 queries of `benchmark/harness/workload/queries/`; the agent dev container on
the maintainer's laptop, Intel Core i5-1335U (hybrid: performance cores are CPUs 0–3), every
profiled JVM pinned with `taskset -c 2` to one performance core; Temurin 25.0.4.1+1; the code
at `90b616d`, with its runtime class path frozen before any edit of this change; 2026-11-01.
JFR and GC threads share the pinned core with the single worker, so wall times are inflated
and comparable only within this table.

How the runs deviate from the plan above, and why:
- Each run starts the profiler's JVM directly (`QueryProfiler`, same arguments and JVM flags
  as `make profile-query`) from a scratch wrapper, so that Gradle is not pinned to the measured
  core. Each run is still a fresh JVM, as `make profile-query` is.
- Region time does not come from the JFR operator events. The attribution check on q20
  showed that `OperatorMorselEvent` loses the last `getNextTuple` call of every streaming
  operator: `MorselTracker` commits from inside the source's call to `sourceExhausted()`, while
  every downstream call is still running, so that call's time is never recorded. For a
  selective filter, which pulls many morsels per call, that is most of its time (q20: the last
  region operator recorded about 0 ms of a 40 ms scan). The wrapper therefore runs the query
  once more in the same JVM, after at least three unrecorded warmups and with the same mode,
  and reads the engine's `QueryProfile` `TIME_NANOS` totals, which include every call. Region
  time is the last region operator's inclusive time minus the inclusive time of the operator
  that feeds the first one; the share divides it by that execution's wall time. Attribution has
  the same shape in both modes: interpreted operators nest inclusively, and a generated region
  charges its whole time to each of its operators, so the subtraction measures the region in
  either mode. The JFR recording still supplies the wall time columns (the `ladybug4j.Query`
  event), the worker count, the `RegionCompile` events, and the `CODEGEN` phase.
- Regions whose status is `EMPTY` (pass-through projections, no expression evaluated) are left
  out of the share; they run the same operators in both modes.

Checks: all 90 runs succeeded; every `summary.json` shows one worker per pipeline; both modes
return the same row count for every query; in interpreted mode every region reports
`NOT_COMPILED` or `EMPTY`, and in eager mode every query except q03 runs at least one region
`GENERATED`.

Discarded: q03 with `CODEGEN=eager WARMUPS=0`. Its only region is `EMPTY`, so the recording
has no `RegionCompile` event and no first compile to report.

Below the 10 ms floor (no share reported): q03 in both modes, q04 interpreted, and q14, q16,
and q21 eager.

| Query | Rows | Interpreted ms | Eager ms | Region share, interpreted | Region share, eager | First-compile `CODEGEN` ms |
|---|---:|---:|---:|---:|---:|---:|
| q01 | 0 | 54.1 | 48.6 | 2.6% | 2.4% | 259.7 |
| q02 | 0 | 35.4 | 32.2 | 26.6% | 2.6% | 263.0 |
| q03 | 0 | 6.4 | 7.1 | below floor | below floor | discarded |
| q04 | 0 | 17.0 | 14.8 | below floor | 2.6% | 325.3 |
| q05 | 0 | 57.3 | 45.2 | 2.7% | 3.0% | 280.6 |
| q06 | 0 | 42.4 | 39.6 | 17.6% | 1.8% | 298.6 |
| q07 | 0 | 47.2 | 61.2 | 9.0% | 2.5% | 295.1 |
| q08 | 1 | 33.2 | 35.8 | 1.6% | 2.4% | 250.4 |
| q09 | 0 | 25.5 | 22.5 | 3.5% | 1.4% | 268.2 |
| q10 | 0 | 43.0 | 44.4 | 2.5% | 5.0% | 272.7 |
| q11 | 1 | 78.9 | 75.4 | 7.5% | 0.8% | 260.8 |
| q12 | 1 | 39.7 | 39.1 | 2.4% | 2.3% | 294.6 |
| q13 | 1 | 14.7 | 12.7 | 66.9% | 29.8% | 269.0 |
| q14 | 1 | 13.2 | 16.6 | 0.9% | below floor | 287.5 |
| q15 | 1 | 43.3 | 38.4 | 16.2% | 2.0% | 240.6 |
| q16 | 1 | 23.3 | 21.4 | 4.3% | below floor | 294.4 |
| q17 | 1 | 84.9 | 70.0 | 0.6% | 0.9% | 242.0 |
| q18 | 1 | 69.0 | 67.1 | 3.0% | 9.3% | 299.5 |
| q19 | 1 | 93.3 | 103.2 | 1.4% | 9.8% | 244.5 |
| q20 | 1 | 71.7 | 68.4 | 14.1% | 21.5% | 337.2 |
| q21 | 1 | 9.3 | 6.0 | 0.1% | below floor | 331.8 |
| q22 | 1 | 21.6 | 16.8 | 41.7% | 2.4% | 284.9 |
| q23 | 1 | 58.1 | 60.5 | 9.7% | 3.3% | 276.3 |
| q24 | 1 | 55.9 | 54.3 | 2.4% | 3.2% | 331.1 |
| q25 | 1 | 16.4 | 17.4 | 38.8% | 33.7% | 334.0 |
| q26 | 1 | 56.4 | 55.6 | 15.7% | 5.6% | 309.6 |
| q27 | 1 | 46.5 | 49.6 | 2.2% | 3.0% | 292.2 |
| q28 | 1 | 17.7 | 15.7 | 2.6% | 2.4% | 285.0 |
| q29 | 1 | 21.4 | 18.3 | 38.5% | 37.6% | 291.5 |
| q30 | 1 | 181.9 | 184.9 | 0.0% | 0.1% | 335.5 |

Interpreted and eager wall times are single executions, so differences between the two
columns are within run-to-run noise and are not a speedup measurement. Region shares above
the floor have a median of 3.2% interpreted (28 values) and 2.6% eager (26 values). The
first-compile `CODEGEN` phase takes 241–337 ms (median 288 ms) per query; after a cache hit
it is at most 7.6 ms. Every first compile costs more than the whole execution of its query.

Amdahl ceiling for change 104: the maximum interpreted region share is 66.9% (q13), so
filter/projection code generation can at most remove two thirds of any single query's
execution time on this workload. Only q13, q22, q25, and q29 exceed 30%; for 24 of the 28
queries above the floor the share is at most 26.6%.

### D5. Support-matrix text

`CodegenContracts.CODEGEN_BACKEND` gets a clause stating that interpreted is the default
mode and eager, tiered, and verification are opt-in, and `CODEGEN_OPTIONS` says
“interpreted (default), eager, and tiered modes”. `support-matrix.json` is regenerated, not
hand-edited.

## Risks / Trade-offs

- [A test relied silently on eager mode and now passes vacuously, e.g. a differential
  check comparing scalar with scalar] → D2: run the suites before and after with the
  generated-region counters; any differential test whose generated side ran before must
  still report generated batches. `CodegenModesTest.generatedBatches` already exists for
  this.
- [Users and the maintainer's own measurements now see interpreted numbers by default] →
  intended. The profile summary already records the codegen mode.
- [`taskset` single-core runs make JFR and GC threads compete with the worker] → the
  profile is a share measurement, not an absolute time; record it in the scope line.
- [Operator inclusive-time subtraction is noisy for very short operators] → report shares
  only for queries whose execution exceeds 10 ms; list the others as below the floor.
- [The freeze blocks a correctness fix inside an existing template] → the pin is on
  coverage, not on template text, so a fix inside an existing template passes it.

## Migration Plan

None. Prototype: callers and tests are updated in the same change.
