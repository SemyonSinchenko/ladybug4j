# Tasks

Paths are relative to the repository root. Java sources are under
`<module>/src/main/java/io/github/semyonsinchenko/ladybug4j/<module>/`, and tests mirror
them under `src/test`. Run focused tests with
`timeout 600s ./gradlew :<module>:test --tests '<Class>' --no-daemon`.

## 1. Options and mode plumbing

- [x] 1.1 Extend `codegen/CodegenOptions`:
  - add `Mode.ADAPTIVE`, and the fields `adaptiveBatchThreshold` (default 10 000),
    `compileThreads` (1) and `compileQueueCapacity` (16), with validation in the compact
    constructor and the withers `withAdaptiveBatchThreshold`, `withCompileThreads` and
    `withCompileQueueCapacity` (design D7);
  - update every constructor call site (main, benchmark, tests, JMH);
  - give every switch or `if` chain over `Mode` an explicit `ADAPTIVE` arm, with no
    `default`.

  Verify: `:codegen:test` and `:main:test --tests '*CodegenModesTest'` pass, and a new
  `CodegenOptionsTest` case rejects threshold, threads and capacity of 0.
- [x] 1.2 Add `ADAPTIVE` to `main/client/ClientSession.OpenMode` and its error text, and
  `adaptive` to the benchmark `RunnerOptions --modes` and `QueryProfiler` parsing.

  Verify: `ClientSessionOpenOptionsTest` gains `adaptiveModeOpensAdaptive`, the unknown-mode
  message lists `INTERPRETED, EAGER, TIERED, ADAPTIVE, VERIFY`, and `RunnerArgumentsTest`
  and `QueryProfilerTest` accept `adaptive`.
- [x] 1.3 Python:
  - add `"adaptive"` to `CODEGEN_MODES` in `python/src/ladybug4j/database.py`;
  - write people-facing docstring and `--codegen` help text with no internals (design D7);
  - update `python/tests/test_database_options.py` (parametrize, invalid-mode message) and
    `python/tests/test_cli_options.py`.

  Verify: the Python test suite for those files passes (`make` target for Python tests, or
  `timeout 600s uv run pytest python/tests/test_database_options.py python/tests/test_cli_options.py`).

## 2. Worker morsel count (processor)

- [x] 2.1 Add a worker-local `long` morsel count to `processor/MorselTracker`. Increment it
  in `morselClaimed(...)` before the JFR early return, and expose it as public
  `WorkerContext.morselCount()` (design D4).

  Verify: a new `processor` test drives a node scan of three morsels with an operator above
  it that records `morselCount()` after each pull. The count changes exactly three times,
  each on a morsel's first batch (spec scenario “First batch of a morsel”). A streaming
  test parks and resumes inside a morsel, and the count does not change (“Parked worker
  keeps its morsel”).
- [x] 2.2 Add the `processor/RegionStatusSource` interface, the third `StageBindings`
  component `Map<Integer, RegionStatusSource> live` (empty in `NONE` and in non-adaptive
  modes), and the `QueryProfile` fields and metrics:
  - `codegenQueueWaitNanos`;
  - `Metric.INTERPRETED_BATCHES`;
  - `Metric.SWITCHED_WORKERS`.

  At the end of production, `ExecutionContext` copies each live source into
  `recordRegion`. `QueryProfile.render` prints `queue=`, `switched=` and `interpreted=` for
  adaptive regions only (design D6). Update `ProcessorContracts.STAGE_BINDINGS` scope text
  (“fixed per execution, or per worker and morsel in adaptive mode”).

  Verify: the existing profile and render tests are unchanged for non-adaptive modes, and a
  new unit test renders an adaptive region line.

## 3. Hidden-class definition (codegen)

- [x] 3.1 Extract the `GeneratedParentLoader` admission rule into one static predicate.
  Add the package-private host class
  `codegen/generated/HiddenStageHost` (package `StageEmitter.PACKAGE`). In
  `StageCompiler.compile`, after `cook`, take `getBytecodes()`:
  - with exactly one class: parse it with `java.lang.classfile.ClassFile`, reject any
    constant-pool `ClassEntry` the predicate does not admit (existing forbidden-reference
    failure reason), then call `lookup.defineHiddenClass(bytes, true)` with no `STRONG`
    option;
  - otherwise: keep the loader-per-stage path.

  Record the class form (`HIDDEN` or `LOADER`) in `CompiledStageFactory`, and print
  `class form <FORM>` in the explain report (design D5).

  Verify:
  - `StageCompilerTest` gains `aSingleClassStageIsHidden` (`Class.isHidden()`) and
    `aForbiddenConstantPoolReferenceFails`;
  - the existing audit tests pass;
  - `CodegenExplainTest` goldens are regenerated, showing `class form HIDDEN` and nothing
    else changed.
- [x] 3.2 Change `StageCacheTest.anEvictedUnusedStageLoaderIsReclaimed` to hold a weak
  reference to the evicted stage's `Class` (hidden form) and assert that it clears after GC
  (spec scenario “Eviction”). Keep a second case for the loader form via a stage that
  forces two classes, or via a test seam that disables the hidden path.

  Verify: `:codegen:test --tests '*StageCacheTest'` passes.

## 4. Compile service (codegen)

- [x] 4.1 Add `StageCache.peek(key)`, which returns only a completed successful outcome and
  makes no insertion. Add the asynchronous entry used by the service: insert an incomplete
  future, complete it, remove a cancelled or rejected entry. Keep `getOrCompile` for
  EAGER and TIERED unchanged.

  Verify: new `StageCacheTest` cases: a peek miss does not grow the cache, and a peek hit
  returns the stage.
- [x] 4.2 Implement `codegen/CompileService` (design D3):
  - a bounded `ThreadPoolExecutor` with daemon threads `ladybug4j-compile-N`, an
    `ArrayBlockingQueue` and `AbortPolicy`;
  - dedup by key through the cache future, with waiters per task;
  - `completeOnTimeout` with `COMPILE_TIMEOUT`;
  - `executionCancelled(executionId)` removes queued tasks with no remaining requester;
  - queue-wait and compile timing;
  - `close(Duration)`.

  Add `CodegenBackend.close(Duration)` and call it from `Database.close()` after
  `scheduler.close(...)` and before `memory.close()`. A compile thread that is still alive
  is reported like workers that do not stop. Add a test seam (a compile latch in the same
  style as the existing `Fault` or `compileLock`) so that tests can hold a compile.

  Verify: a new `CompileServiceTest` covers these spec scenarios:
  - “Deduplicated requests”: one compile for two regions with the same key;
  - “Compile timeout”: held compile, timeout 100 ms, outcome `COMPILE_TIMEOUT`, no later
    wait;
  - “Pool saturation”: 1 thread, queue 1, three distinct keys, the third is `QUEUE_FULL`
    and its count is reset;
  - “Cancellation during compile”: a queued task is removed, and no compile runs for it;
  - “Database close”: `Thread.getAllStackTraces()` shows no `ladybug4j-compile-` thread
    afterwards.

  Every wait in the tests is bounded.
- [x] 4.3 Wire execution cancellation: when an `ExecutionContext` is cancelled (including
  by `Database.close()`), call `CompileService.executionCancelled(executionId)` through a
  `processor`-side hook that `codegen` registers. This keeps the module direction
  `codegen → processor`.

  Verify: covered by the main-level cancellation test in 6.3.

## 5. Adaptive region (codegen)

- [x] 5.1 Add `codegen/AdaptiveRegion`: the key, batch `AtomicLong`, state machine
  `IDLE/REQUESTED/COMPILING/GENERATED/FAILED/QUEUE_FULL`, volatile `published`, timings,
  and `implements RegionStatusSource`. Then change `StatementStages`:
  - in ADAPTIVE, prepare builds IR, classification and key for each region, and does not
    render;
  - prepare peeks the cache and publishes on a hit;
  - `bindingsForExecution()` binds every eligible region to its `AdaptiveRegionStage` and
    fills `live`;
  - the explain header shows `mode=adaptive`, and each adaptive region prints its
    `adaptive …` line (design D6). Keep `CodegenExplainTest` warm-cache determinism by
    treating that line as a timing field.

  Verify: `StatementStagesTest` gains cases for these spec scenarios:
  - “Prepare does not compile”: no source is rendered, and the cache size is unchanged;
  - “Stage already cached”: after an EAGER statement compiled the same region, an
    ADAPTIVE prepare publishes without any request.
- [x] 5.2 Add the adopt construction mode to `GeneratedRegionState`: it takes outputs and
  flat chunks from the worker's chunks at the region's output positions, owns only its
  scratch, and checks layout and capacity (design D2). A mismatch throws a dedicated
  internal exception that the caller turns into a recorded reason.

  Verify: `GeneratedRegionStateTest` gains:
  - `adoptModeWritesIntoInstalledVectors`: results are equal to install mode, no vector is
    allocated, and close leaves the adopted vectors open;
  - `adoptModeRejectsAMismatchedLayout`.
- [x] 5.3 Implement `AdaptiveRegionStage`, `AdaptiveRegionState` and `HandOffTap`
  (design D2):
  - local batch counting, with a flush to `AdaptiveRegion.batches` at each morsel change
    and every 1 024 batches;
  - the request through `CompileService` when the threshold is crossed (CAS from `IDLE` or
    `QUEUE_FULL`);
  - one volatile read per morsel change, then stash, `false`, and switch;
  - verify mode attaches a dry state, reusing or extracting `VerifyingRegionStage.Tap`
    logic rather than copying it;
  - metrics: `GENERATED_*` from the generated state, `INTERPRETED_BATCHES` while
    interpreted, `SWITCHED_WORKERS` once per switch;
  - `close()` closes the generated state, then the scalar states in reverse order, exactly
    once.

  Verify: new `AdaptiveRegionStateTest`, over in-memory sources (`TestRegions` and
  `TestStages` helpers):
  - a hand-off at a morsel boundary with a filter that drops the morsel's first batch:
    that batch is evaluated generated, and no morsel has batches on both paths;
  - a pull after the hand-off on each region operator kind (`Filter`, `Projection`)
    publishes and finalizes nothing;
  - the counters add up (spec “Adaptive binding per morsel”);
  - leak-free close on success, error and cancellation (spec “Cleanup after a switch”).
- [x] 5.4 Add an allocation-budget test, following `GeneratedStageAllocationTest`: an
  adaptive region over warmed batches, both before and after its switch, stays within the
  steady-state budget, and the governor records no allocation after the first batch (design
  D8; pipeline-runtime scenario “No per-batch synchronization”).

  Verify: the test passes under `:codegen:test`.
- [x] 5.5 Update the `CodegenContracts` scope texts (`CODEGEN_BACKEND`, `CODEGEN_OPTIONS`,
  `STATEMENT_STAGES`) to name the adaptive mode, the compile service, hidden classes and the
  per-morsel binding, with interpreted still the default. Regenerate with
  `timeout 600s ./gradlew :main:writeSupportMatrix --no-daemon` (or `make support-matrix`).

  Verify: `SupportMatrixTest` and `CodegenContractsTest` pass, and the `support-matrix.json`
  diff touches only those scope texts.

## 6. End-to-end behavior (main)

- [x] 6.1 Add these `CodegenModesTest` cases, using `DatabaseOptions` with
  `Mode.ADAPTIVE` and a small threshold over the benchmark fixture database or an in-memory
  test source with many morsels:
  - `adaptiveShortQueryNeverCompiles`;
  - `adaptiveLongExecutionRequestsOnce`;
  - `adaptiveCountAccumulatesOverExecutions` (threshold such that each execution gives
    40 %);
  - `explicitAdaptiveModeSwitchesAndNextExecutionStartsGenerated`;
  - `adaptiveSingleMorselPipelineSwitchesOnNextExecution`.

  Results must equal INTERPRETED in every case.

  Verify: the listed spec scenarios under “Adaptive compile trigger”, “Compilation modes”
  and “Morsel-boundary switch” pass.
- [x] 6.2 Add a multi-worker switch test, `adaptiveSwitchAtMorselBoundaryWithFourWorkers`,
  that uses the compile latch to publish while morsels remain:
  - the result multiset equals scalar;
  - `SWITCHED_WORKERS` ≥ 1;
  - `GENERATED_BATCHES + INTERPRETED_BATCHES` equals the input batches.

  Repeat it 20 times with a fixed seed. Add the verification-mode variant with
  `Fault.WRONG_RESULT`, which must fail with `CodegenVerificationException` naming the
  region. Extend the existing selection-refinement regression (`csr-deletes-db` query,
  spec “Flattened sibling group in every mode”) to adaptive mode with threshold 1 and the
  answer `17`.

  Verify: the spec scenarios “Switch in multi-worker execution”, “Verification across a
  switch”, “Adaptive counters” and “Binding publication between morsels” pass.
- [x] 6.3 Add lifecycle tests:
  - `aCompileFinishingAfterTheQueryServesTheNextExecution`;
  - `cancellingTheOnlyWaiterDropsTheQueuedCompile`: native bytes, leases and scopes are back
    at baseline;
  - `closingTheDatabaseStopsCompileThreads`;
  - `profileReportsCompilingWhenTheQueryEndsFirst` (spec “Compile still running at the
    end”).

  Verify: they pass under `:main:test` with bounded waits.
- [x] 6.4 Check that `JfrEventsTest` and `CodegenExplainTest` pass. If a compile in
  adaptive mode is emitted as a JFR event, emit `RegionCompileEvent` from the compile
  thread with the same fields, and add the queue wait as a field.

  Verify: `:main:test --tests '*JfrEventsTest' --tests '*CodegenExplainTest'` passes.

## 7. Measurement setup and default decision

- [x] 7.1 Make the change 102 runner able to run the D9 matrix: modes
  `interpreted,eager,adaptive`, the change 47 regression queries and the change 103
  class A queries, cold and warm, at 1 and 4 workers. Add a `make` target if the command
  is new. Run a local smoke: two queries, one fork, all three modes. Record the numbers in
  `.agents-memory/`, not in the change.

  Verify: the smoke completes, and the command is reproducible from the Makefile or the
  runner's documented arguments.
- 7.2 (moved, not tracked here) The maintainer's AWS measurement and the default-mode
  decision by the D9 rule moved to change 127 (maintainer decision, 2026-11-04).

## 8. Final gates

- [x] 8.1 Run `git diff --check`,
  `timeout 600s ./gradlew checkFormat --no-daemon` and
  `timeout 600s ./gradlew check --no-daemon`, plus the Python tests touched in 1.3. All
  must pass.
- [x] 8.2 Run `openspec validate 107-add-adaptive-tiered-compilation --strict` and confirm
  it passes. Run `git status --porcelain` and confirm that no file belonging to the change
  is untracked. The operator commits.

## Workflow follow-up

- Archive the change after review, syncing both spec deltas into the main specs.
