# Design

## Context

See `proposal.md` for motivation. Current state the design builds on (working tree after
change 106):

- `codegen/CodegenOptions` is
  `record CodegenOptions(Mode mode, int tieredThreshold, int cacheCapacity, int maxSourceChars, Duration compileTimeout, boolean verify, Fault fault)`
  with `enum Mode { INTERPRETED, EAGER, TIERED }`. The default is `INTERPRETED`; the
  compile timeout is `Limits.CODEGEN_COMPILE_TIMEOUT_MILLIS` (30 s).
- `codegen/StatementStages` holds one prepared statement's `RegionCompilation`s. It
  publishes one immutable `processor/StageBindings` (`Map<Integer, RegionStage>` by first
  operator ID, plus `RegionReport(status, compileNanos)`) through a volatile field.
  `bindingsForExecution()` is read once per execution by `main/Connection.execute`. TIERED
  compiles synchronously on the caller's thread at execution `threshold + 1`.
- `codegen/StageCache` is a database-owned LRU of
  `CompletableFuture<StageCompiler.Outcome>` by `StageCacheKey`. It is single-flight, and
  the compile runs on the requesting thread. `StageCompiler.compile` cooks Janino
  (`SimpleCompiler`, 3.1.12) under a restricted `GeneratedParentLoader`, then loads the
  class through Janino's own class loader, one loader per stage, and audits its fields.
  `CompiledStageFactory` keeps the class and therefore its loader reachable.
- `processor/Task.runWorker` and `processor/StreamingTask.Worker.create` build each worker's
  operator chain once. A region with a binding gets
  `RegionStage.createLocalState(worker, input)`; otherwise its operators (`Filter`,
  `Projection`) build their own states, which call the build-time kernels.
  `codegen/GeneratedRegionState` is the generated path. It allocates its own output
  vectors and installs them into the worker's chunks (`chunk.setVector`,
  `worker.appendChunk`) at construction. `codegen/VerifyingRegionStage` already runs a dry
  `GeneratedRegionState` (`install == false`) beside the scalar operators through a `Tap`.
- Morsels are claimed inside the source operators. Every source calls the worker-local
  `processor/MorselTracker.morselClaimed(...)` (through `WorkerContext.morsels()`), which
  today only feeds JFR. Region states never see morsels.
- Ladybug4j has no statement or plan cache. `ClientSession` and `Connection.query` prepare
  a new statement per query. `PreparedStatement` has no `close()`.
- `TaskScheduler` is the only engine thread pool. `Database.close()` cancels running
  executions, closes the scheduler with the join timeout, then frees memory.
  `CodegenBackend` and `StageCache` are never closed.
- The binding policy numbers come from change 104 (accepted 2026-11-02): a compiled region
  repays its cost only after 20 000–48 000 batches of 2 048 rows. Before C2 the generated
  code runs about 10× slower per batch for 350–530 batches. The tiering policy is “do not
  compile a region before it has processed at least 10 000 batches”. Change 104.7 found
  eager compilation gains nothing at any measured scale (0.86–1.04×).

## Goals / Non-Goals

**Goals:**
- `ADAPTIVE` mode with the batch-count trigger, a background compile service, a switch at
  worker morsel boundaries, hidden-class stages, and profile reporting
  (`specs/codegen/query-specific-simd/spec.md`).
- A morsel counter per worker that operators can read
  (`specs/processor/pipeline-runtime/spec.md`).
- Exposing the mode through `DatabaseOptions`, `ClientSession`, the benchmark runner and
  Python. The measurement setup for the default-mode decision.

**Non-Goals:**
- Switching back from generated to interpreted. Re-compiling with statistics. Switching
  inside a morsel or a batch.
- Switching operators other than expression-stage regions.
- A statement or plan cache. Removing `TIERED` (see Open Questions).
- Changing the ClassFile-API-against-Janino decision (K5). Janino stays the compiler; only
  how its bytecode is defined changes.

## Decisions

### D1. One trigger: evaluated batches accumulated per prepared statement

The proposal's two triggers (statement hit count, rows in the current execution) become
one. Each region of a statement has a shared `long` batch count. It accumulates the
batches its worker states evaluate, over all executions of that statement. Compilation is
requested once when the count reaches `adaptiveBatchThreshold` (new `CodegenOptions` field,
default `10_000`, the change 104 policy).

- Why: `openspec/README.md` fixes “compiles a region only after it has processed at least
  10 000 batches”. A hit-count trigger would compile short repeated queries, which change
  104 (K4) and change 104.7 show never repays. There is no statement cache to hold a hit
  count, and Python prepares per query. Accumulating per prepared statement covers both a
  long one-off query and a short statement reused many times.
- The cross-statement case is covered by the stage cache instead. At prepare, an adaptive
  statement peeks the cache by key without compiling (`StageCache.peek(key)`: completed
  successful outcome or nothing, and no LRU insertion on a miss). A hit binds the region
  generated from the first batch: its class already ran past the threshold elsewhere, so
  it is likely past C2 as well.
- Counting cost: a worker counts batches in a local `long` and adds the delta to the
  region's shared `AtomicLong` at each morsel boundary, and also every 1 024 local batches,
  so that a single long morsel still triggers. This gives at most one atomic add per
  morsel or per 1 024 batches. The request is a CAS on the region's state
  (`IDLE → REQUESTED`), so exactly one request is made per statement region until it is
  reset (D3).
- Alternatives rejected:
  - per-execution counting only: misses the reused short statement;
  - per-batch atomics: violate the hot-path rules.

The key must be computed at prepare for the peek. `StageCacheKey.of(ir, options)` needs only
the IR, not rendered source. Rendering and compiling move to the compile thread.

### D2. Adaptive region state and the hand-off tap

A new `codegen/AdaptiveRegionStage implements RegionStage` is bound for every eligible
region in adaptive mode. It is `IMMUTABLE_PLAN`-shaped, but it references the statement's
shared `AdaptiveRegion` (D3). Its `createLocalState(worker, input)` builds:

1. a `HandOffTap` over `input`;
2. the region's scalar operator states over the tap, exactly as `VerifyingRegionStage` builds
   them (`plan.operator(id).createLocalState(worker, state)` in region order). They install
   their result vectors as today;
3. if the region's compiled stage is already published, a `GeneratedRegionState` in a new
   **adopt** construction mode, created immediately (the worker starts generated).
   Otherwise this is created lazily at the switch.

**Adopt mode** (new `GeneratedRegionState` construction mode next to install/dry): it
allocates no output vectors and no flat output chunks. It writes into the vectors and chunks
that the region's scalar operator states already installed at the region's output
positions (`worker.chunk(target.chunkPosition()).vector(target.vectorPosition())`, and the
flat chunk at `target.chunkPosition()`). It still owns its scratch and frame. Adoption
checks that each adopted vector's layout equals `GeneratedRegionStage.outputLayout(...)` of
its node and its capacity is sufficient. A mismatch is an invariant failure at switch time
that leaves the worker interpreted, with the reason recorded once in the region's profile.
It does not fail the query. Ownership stays visible: the scalar states own and close the
output vectors; the generated state closes only its own scratch.
- Why adopt rather than re-install: downstream operators may hold the vectors they bound at
  worker start. Replacing vectors in a chunk mid-execution would be a hidden aliasing
  change. Adopting keeps the chunk layout identical before and after the switch.

**The switch.** The scalar `Filter` loops internally: it pulls again after a batch with no
surviving row. So the decision cannot be made only above the region. The tap makes it:
- `HandOffTap.getNextTuple()` pulls `input`, then compares `worker.morselCount()` (D4) with
  the count it saw last.
- If the count changed, the tap reads the region's published factory once (one volatile
  read per morsel). If the worker is interpreted and the factory exists, the tap stashes the
  pulled batch, marks `handOff`, and returns `false` to the scalar operators.
- `false` unwinds the scalar chain without evaluation. Filters restore their refined
  selections before pulling (requirement “Selection refinement is undone before the next
  pull”), so the stashed batch carries its input's selection.
- `AdaptiveRegionState.getNextTuple()` sees `false` with `handOff` set. It creates the
  adopt-mode `GeneratedRegionState` over the tap, sets `current` to it, and calls it. The
  tap replays the stashed batch on that state's first pull. After that, the tap forwards
  directly and stops checking: one switch per worker and region.
- Every batch of a morsel therefore runs on one path, and the first batch of the new morsel
  is the first generated batch.

The implementer must check that every operator that can be part of an expression-stage
region returns `false` without side effects when its input does, and is never called again
afterwards without harm. Today these are `Filter` and `Projection` (verify against
`PhysicalMapper.expressionStages`). This needs a unit test per operator kind.

**Verification mode across a switch.** With `verify` on in adaptive mode, the switch does
not replace the scalar chain. It attaches a dry `GeneratedRegionState` to the tap, the way
`VerifyingRegionStage` does, from the next morsel on. The tap logic is shared or extracted
from `VerifyingRegionStage.Tap`. The scalar operators keep driving, and each later batch is
compared.

**Cleanup.** `AdaptiveRegionState.close()` closes the generated state (if created) first,
then the scalar states in reverse order. It does this once, on every path. The tap holds no
buffer.

- Alternatives rejected:
  - Switching above the region only: breaks the per-morsel guarantee when a filter drops
    the first batch of a morsel.
  - A morsel callback from `MorselTracker` into region states: the call arrives in the
    middle of the scalar chain's pull, with the same problem, and adds per-worker
    registration.
  - Rebuilding the whole pipeline chain at a boundary: too invasive, and it breaks
    factorized state above the region.

### D3. Shared region state and the compile service

`AdaptiveRegion` (codegen, one per eligible region of an adaptive `StatementStages`) holds:
- the `StageCacheKey`;
- `AtomicLong batches`;
- an `AtomicInteger state`: `IDLE`, `REQUESTED`, `COMPILING`, `GENERATED`, `FAILED`,
  `QUEUE_FULL`;
- `volatile GeneratedRegionStage published`;
- the last outcome's `compileNanos`, `queueWaitNanos` and fallback reason.

Writes to `published` happen on the compile thread after the stage object is fully built.
The volatile write and read give the happens-before edge required by the
pipeline-runtime delta.

`codegen/CompileService` is new, one per database, created by `CodegenBackend`:
- a `ThreadPoolExecutor` with `compileThreads` (new option, default 1) daemon threads named
  `ladybug4j-compile-N`;
- an `ArrayBlockingQueue` of `compileQueueCapacity` (new option, default 16), using
  `AbortPolicy`;
- `request(AdaptiveRegion region, ExecutionContext execution)`:
  - asks `StageCache` for the key's entry. If it is completed, the service publishes at
    once.
  - if it is in flight, the service attaches the region as a further waiter.
  - otherwise it inserts a new incomplete future (the existing single-flight map) and
    submits a task that renders, compiles (`StageCompiler`), and completes the future.
  - Waiters are the `AdaptiveRegion`s and the executions that requested. On completion each
    waiting region publishes its own `GeneratedRegionStage` (constants from its own IR)
    and moves to `GENERATED` or `FAILED`.
- **Rejection** (queue full): the cache entry is removed, the region goes back to
  `QUEUE_FULL`, and its batch counter is reset to 0. The next request comes after another
  threshold of batches, which may be in a later execution.
- **Timeout:** the shared future is armed with `completeOnTimeout` when the request is
  queued, so `compileTimeout` bounds queue wait plus compile; a task records its start for
  the queue-wait metric. The timeout completes the cache future with a `COMPILE_TIMEOUT`
  failure outcome, so a request that never starts also fails deterministically. A Janino
  `cook` that finishes later finds the future already complete and discards its result.
  Janino cannot be interrupted safely, so the thread runs to completion; the pool bound
  limits the cost. The failure is cached like any compile failure, so no later request
  waits on it.
- **Cancellation:** the service keeps, per queued task, the set of requesting executions.
  When an execution is cancelled (its `ExecutionContext` cancel path calls
  `CompileService.executionCancelled(executionId)`), it is removed from every set. A task
  whose set becomes empty while still queued is removed from the queue
  (`executor.remove`). Its cache future is cancelled and removed, and its regions go back
  to `IDLE` with their counts kept. A running task is never interrupted. An execution that
  ends normally is not removed, so its compile still completes for later executions
  (proposal; scenario “Compile finishes after the query ends”). A cancelled execution's
  region states check the execution's cancellation flag before requesting, so their
  close-time flush adds the count but never queues a request that no further cancellation
  event would drop.
- **Close:** `CodegenBackend.close(Duration)` is new and is called from `Database.close()`
  after the scheduler stops and before memory is closed. Cancellation stays cooperative: it
  drains and cancels the queue without interrupting a thread, calls `shutdown()`, then
  `awaitTermination(joinTimeout)`. A compile thread
  still alive after the timeout is reported the same way as workers that do not stop. The
  compile threads own no native memory: Janino and class definition are heap only, so
  close order relative to `MemoryManager` is safe.
- Queue wait is the time from submit to task start. Compile time is the existing
  `Outcome.compileNanos` plus render time.

EAGER and TIERED keep compiling synchronously through `StageCache.getOrCompile`. The service
is used only by ADAPTIVE, so the existing modes' observable behavior stays as it is.

### D4. Morsel count per worker

`WorkerContext` gains `long morselCount()`, backed by a worker-local `long` that
`MorselTracker.morselClaimed(...)` increments before its JFR early return. It is public on
`WorkerContext`, because `codegen` reads it. It adds no allocation and no synchronization.
Sources that hand out a single morsel (primary-key scan, `DummyScan`) increment it once.
A streaming worker that parks keeps it, because the tracker is worker-local and survives
parking.

### D5. Hidden classes

`StageCompiler` keeps cooking with Janino under `GeneratedParentLoader`. Cooking resolves
every referenced type through that restricted parent, so a forbidden reference still fails
at compile time (requirement “Generated classes own no state”, scenario “Forbidden
reference”). Then:
- `compiler.getBytecodes()` (Janino 3.1.12 has it). If it yields exactly one class, the
  stage is defined with
  `MethodHandles.lookup()` of a new package-private host class
  `codegen.generated.HiddenStageHost`, via
  `lookup.defineHiddenClass(bytes, true)` (no `STRONG` option). The class is then unloaded
  when unreachable, without a loader of its own. The host class must live in
  `StageEmitter.PACKAGE` (`io.github.semyonsinchenko.ladybug4j.codegen.generated`), because
  a hidden class must be in the lookup class's package. The stage's simple name stays as
  emitted; the JVM appends the hidden suffix.
- A hidden class resolves symbols through the codegen module's loader, not the restricted
  one. So before definition, the bytes are checked with `java.lang.classfile`
  (`ClassFile.of().parse(bytes)`): every `ClassEntry` in the constant pool must be allowed
  by the same predicate as `GeneratedParentLoader`. Extract that predicate into one static
  method that both use. A violation is a compile failure with the existing
  forbidden-reference reason.
- If Janino yields more than one class (inner or anonymous classes), the existing
  loader-per-stage path is used, and `CompiledStageFactory` records the class form
  `LOADER`. The explain report prints `class form HIDDEN|LOADER`.
- The audit (`StageCompiler.audit`) runs unchanged on the defined class.
- `CompiledStageFactory` holds the `Class<?>`. The eviction test changes from a weak
  reference to the loader to a weak reference to the class (hidden) or loader (fallback).

All modes use this definition path, not only ADAPTIVE: there is one compiler.

### D6. Bindings and the execution-start path

`StatementStages.bindingsForExecution()` in ADAPTIVE returns `StageBindings` whose map
binds every eligible region to its `AdaptiveRegionStage`. The `AdaptiveRegionStage` decides
per worker whether to start generated (published) or interpreted. The execution's
`ExecutionContext` id is passed to the stage through `WorkerContext.execution()`, so a
request names its execution for cancellation (D3).

`RegionReport` stays the execution-start snapshot for non-adaptive modes. For adaptive
regions, `QueryProfile` gets per-region fields filled when production ends:
- `codegenStatus` (the region state's name);
- `codegenCompileNanos`;
- new `codegenQueueWaitNanos`;
- new `Metric.INTERPRETED_BATCHES`;
- new `Metric.SWITCHED_WORKERS` (each worker adds 1 when it switches).

The `ExecutionContext` end-of-production path reads the `AdaptiveRegion` snapshot through a
new `processor` interface, because `processor` cannot depend on `codegen`:
`public interface RegionStatusSource { String status(); long compileNanos(); long queueWaitNanos(); }`.
`AdaptiveRegion` implements it. `StageBindings` gains a third component,
`Map<Integer, RegionStatusSource> live`, keyed by first operator ID and empty outside
adaptive mode. At the end of production, `ExecutionContext` overwrites the region's
start-time report with the live values. `QueryProfile.render` prints
`codegen=<STATUS> compile=…ms queue=…ms switched=N interpreted=N`, the last three for
adaptive regions only.

The explain header becomes `CODEGEN mode=adaptive verify=<bool>`. Each adaptive region
prints `adaptive batches=<n> threshold=<t> state=<STATE>` in addition to the existing
lines. Determinism: the batch count is a run-dependent field. It is printed on a line that
`CodegenExplainTest` treats as a timing field, or omitted from the warm-cache determinism
comparison in the same way as timing fields.

### D7. Options and surfaces

- `CodegenOptions`:
  - add `Mode.ADAPTIVE` and the fields `adaptiveBatchThreshold` (default 10 000),
    `compileThreads` (1) and `compileQueueCapacity` (16);
  - add withers `withAdaptiveBatchThreshold`, `withCompileThreads`,
    `withCompileQueueCapacity`;
  - validate in the compact constructor: threshold ≥ 1, threads ≥ 1, capacity ≥ 1.
  - Every exhaustive switch over `Mode` gets its `ADAPTIVE` arm. There is no `default`;
    this is a contract-style enum, although it is not in the human-owned `contract`
    package.
- `ClientSession.OpenMode` adds `ADAPTIVE`. `VERIFY` stays `EAGER` + verify, so adaptive
  verification is reachable only through `DatabaseOptions` (tests).
- The benchmark runner (`RunnerOptions --modes`, `QueryProfiler`) accepts `adaptive`.
- Python: `CODEGEN_MODES` gains `"adaptive"`. Its docstring and the CLI `--codegen` help
  describe it for people: “compiles a query part in the background once it has run long
  enough, and switches to it while the query runs”, with no internals.
- `support-matrix.json` is regenerated from the edited `CodegenContracts` (`CODEGEN_BACKEND`,
  `CODEGEN_OPTIONS`, `STATEMENT_STAGES`) and `ProcessorContracts.STAGE_BINDINGS` scope
  texts. No status changes.

### D8. Allocation and hot-path budget

The interpreted path of an adaptive region adds, per batch: one tap call, one worker-local
`long` comparison, and one local batch increment. Per morsel it adds one volatile read and
one atomic add. Nothing is allocated per batch. The switch allocates the generated state
once per worker. The allocation-budget test (ThreadMXBean, existing
`GeneratedStageAllocationTest` pattern) covers an adaptive region before and after a
switch.

### D9. Default-mode decision

The default stays `INTERPRETED` in this change's code until the maintainer accepts a
measurement. Proposed decision rule (the “stated bound” of the proposal): ADAPTIVE becomes
the default when, on the change 47 regression queries and the change 103 class A queries,
cold and warm, at 1 and 4 workers:
- the geometric mean of ADAPTIVE / INTERPRETED wall time is at most 1.02;
- no cell that is a fact under the change 104 noise rule exceeds 1.05.

The implementer adds the runner configuration (the `--modes interpreted,eager,adaptive`
matrix through the change 102 runner, with a `make` target if a new command is needed). The
implementer runs only a smoke check: two queries, one fork. The full matrix is
maintainer-run on AWS.

On 2026-11-04 the maintainer moved the measurement and the decision to change 127
(`127-measure-scan-predicate-gate`), which runs the same three modes after changes 108–126,
in one long AWS session on two instances. This change therefore archives with
`INTERPRETED` as the default. Change 127 applies the rule above, and flips the default
through its own spec delta of `codegen/query-specific-simd` (`Compilation modes`) only if
the rule holds.

## Risks / Trade-offs

- [The hand-off returns `false` through the scalar chain; an operator could treat `false`
  as final and release or finalize state] → Region operators are only `Filter` and
  `Projection`. A unit test per kind pulls after a hand-off and checks that nothing is
  published or finalized. A new region operator kind must pass the same test.
- [Adopted vector layout differs from the generated output layout] → It is checked at
  switch time. The worker stays interpreted, with the reason recorded. A test pins the
  equality for every output type the emitter supports.
- [Janino output with several classes cannot be a hidden class] → The loader-per-stage
  fallback is kept, and the class form is visible in explain.
- [A hidden class sees the codegen loader] → The constant-pool allowlist check runs before
  definition, with the same predicate as the restricted loader. A test injects a forbidden
  reference.
- [A timed-out Janino compile keeps its thread busy] → The pool is bounded (1 thread by
  default), the queue is bounded, and saturation degrades to interpreted with a visible
  status.
- [Single-morsel pipelines cannot switch within an execution] → This is accepted. The
  statement's next execution starts generated, and the scenario pins the behavior.
- [Generated code before C2 is about 10× slower for several hundred batches (change 104)]
  → The 10 000-batch threshold absorbs this by the change 104 replay. The measurement in D9
  checks it end to end.

## Migration Plan

None. This is an internal prototype API (AGENTS.md). Callers and tests are updated in the
same change.

## Open Questions

- Whether `TIERED` should be removed in favor of `ADAPTIVE` later. It is kept here because
  the proposal adds a mode and does not replace one, and because existing scenarios use it.
  This does not change this change's specs or tasks.
