# Design

## Context

See `proposal.md` (Why). The current state this design starts from:

- **Optimizer.** `ExistenceRewriter` turns a keyless `COUNT(...) > 0` into
  `Aggregate → Limit 1 → MultiplicityReducer → input`. `LimitPushDownOptimizer` records
  `skip + limit` on a distinct as its cap. Both stay unchanged.
- **Pipelines.** `Pipeline.operators()` is a linear chain from the source (index 0) to the
  sink (last). Pipelines below the root run serially on the calling thread (`Task.run`). The
  root pipeline streams through `StreamingTask`, and its workers may park and resume.
- **Limit.** `Limit` keeps one shared `AtomicLong` per execution and does one `getAndAdd` per
  batch. The overshooting batch keeps only its prefix. A worker whose batch starts at or past
  the limit returns `false`. Native `limit.cpp` behaves the same way. Every other worker keeps
  pulling its input until a batch reaches its own limit operator. Under a filter that rejects
  almost everything, as in existence checks, that can mean scanning the whole table.
- **Distinct cap.** `HashAggregate`'s worker breaks out of its pull loop when
  `entriesSinceReset() >= cap` and counts `AGGREGATE_LIMIT_STOPS`. Other workers continue, as
  the main spec currently requires.
- **Cancellation machinery.** `ExecutionContext.cancelled` is a volatile flag.
  `WorkerContext.checkCancelled` reads it once per `StreamingState.getNextTuple`, and sources
  read it once per morsel. Raising it always goes with a recorded first error
  (`recordFailure`/`cancel`), ends governor waits, and runs the stream's cancel hook. So it
  cannot carry a successful completion.
- **Morsel tracking.** `MorselTracker.workerFinished` already closes a morsel left open by a
  worker that stopped before its source ran out (a distinct cap or a limit).
- **Generated regions.** `GeneratedRegionState` and `VerifyingRegionStage` implement
  `getNextTuple` themselves, not through `StreamingState`. Each call consumes one input batch,
  and they have no continuation state.
- **Empty input.** `SimpleAggregate` over an empty input emits one row with `COUNT = 0`. The
  projection `0 > 0` then yields `false`. The optimizer tests cover this only on the logical
  interpreter (`RewritePassesTest.existenceQueriesKeepTheirResultsWithAndWithoutMatches`). No
  test covers the physical runtime.

## Goals / Non-Goals

**Goals:**
- One per-pipeline completion signal, raised by a limit or a distinct cap, that every worker
  observes at the existing per-batch and per-morsel check points.
- Completion is a successful end: combine, finalize, end-of-stream, and dependent pipelines
  run as for natural exhaustion.
- Physical-runtime coverage of existence checks, including empty input.

**Non-Goals:**
- Native parity of which rows a multi-worker `LIMIT` returns. Only the count is fixed,
  as before.
- Early completion for top-k, grouped aggregates, or hash-join builds. Each of these needs
  its whole input.
- Stopping a worker in the middle of a batch, or interrupting threads.
- Changes to JFR events. The profile counters are the diagnostic.

## Decisions

### D1. One "completed through" position per pipeline, not the cancellation flag

Each pipeline execution gets one completion cell. It holds a volatile `int completedThrough`,
initially `-1`. An operator at pipeline index `i` completes the pipeline by raising the cell to
`max(completedThrough, i)` with a compare-and-set loop. Monotonic, so concurrent completers
race safely. An operator at index `j` stops when `j <= completedThrough`.

- Why a position, not a boolean: operators **above** the completing operator must drain the
  rows they already received. For example, an extend or probe above a limit can turn its last
  input batch into several output batches. With two limits, satisfying the lower one must not
  stop the operators between them. Taking the max gives exactly that: satisfying the upper
  limit stops everything below it, which is correct because nothing below it can contribute
  any more.
- Why not reuse `ExecutionContext.cancelled`: raising it records a first error, ends memory
  waits, and runs the stream's cancel hook. All three are wrong for a successful query.
  "Uses the existing cancellation machinery" from the proposal is met by reusing the same
  observation points, the same cooperative stop, and the same bounded joins. The flag itself
  is not reused.
- Where the cell lives: `ExecutionContext` holds one cell per pipeline ID, created when the
  execution starts. Pipelines run serially, but per-pipeline cells keep a completed child
  pipeline from affecting its parent without any reset step. Each `WorkerContext` borrows its
  pipeline's cell.
- Alternative considered: one flag per limit operator, which each lower operator checks.
  Rejected because a lower operator would have to check a list of flags. The max position
  encodes the same thing in one read.

### D2. Observation points

- `StreamingState.getNextTuple` checks the cell right after `checkCancelled`, so cancellation
  keeps priority. Each instance knows its pipeline index from creation. When stopped, it
  returns `false` without calling `next()` and counts one `EARLY_COMPLETION_STOPS` under its
  operator. Stopping at the topmost stopped operator ends that worker's pull chain like
  natural exhaustion.
- Sources that loop over morsels inside `next()` (`ScanNodeTable`, `FactorizedTableScan`,
  `HashAggregateScan`, `OrderByScan`, `PrimaryKeyScanNodeTable`) check the cell before claiming
  the next morsel, next to their existing `checkCancelled`. A source that stops there returns
  `false`, and `workerFinished` closes its open morsel.
- Generated region states do not check. They consume one input batch per call, and their
  input, a `StreamingState` source or operator, stops. So they agree with the scalar path:
  the same results and the same stops, counted under the input operator.
- Sinks do not check. They see their input end.

Cost: one volatile read per batch and per morsel. That is the same order as the existing
cancellation read, with no allocation and no shared write, except the single
compare-and-set loop at completion.

### D3. Who completes

- **Limit.** After its `getAndAdd`, when `before + available >= limit`, it completes the
  pipeline at its own index. That covers both the batch that reaches the limit exactly and the
  overshooting batch, which is truncated as now. It also covers the `keep <= 0` path. Its
  current batch is still returned and drains above it. It counts `EARLY_COMPLETIONS` once,
  only when its compare-and-set actually raised the cell, so the count is at most one per
  execution.
- **Distinct cap.** When a worker's `HashAggregate` hits `entriesSinceReset() >= cap`, it
  completes the pipeline at the sink's index, keeps counting `AGGREGATE_LIMIT_STOPS`, and
  counts `EARLY_COMPLETIONS` like the limit. This is safe: that worker's directory alone holds
  `cap` pairwise-distinct groups, all of which survive the merge. So the global result has at
  least `cap` groups, and the `LIMIT` above selects the rows.
- **Skip** never completes. **Limit 0** completes after pulling its first batch, as it stops
  today. Skipping that first pull would save one batch per worker and is not worth a special
  case.

### D4. Completion is a successful end

Nothing in `Task` or `StreamingTask` changes control flow. Workers stopped by completion return
normally from `sink.execute()`, combine, and close. `Task.run` sees no first error and
finalizes once. `StreamingTask` publishes end-of-stream after the usual fingerprint
validation. The coordinator's waits stay as they are: bounded by the query deadline while the
execution is not cancelled. A stopping worker finishes at most its current batch, so no new
timeout is introduced.

- Alternative considered: apply the join timeout from the moment of completion. Rejected,
  because a slow but correct last batch would turn a successful query into a timeout failure.

### D5. Semi maskers below a completing operator stay correct

A masker below a limit records every batch that reaches the limit, because completion happens
after the completing batch has passed the masker. So its mask is still a superset of the keys
that the limited rows carry, which is what a build-to-probe mask needs. Completion only removes
batches that never reached the limit. The existing per-worker stop already removed a
nondeterministic subset of those.

### D6. Profile and support metadata

- Two new `QueryProfile.Metric` values, appended at the end:
  - `EARLY_COMPLETIONS`, under the completing limit or distinct sink;
  - `EARLY_COMPLETION_STOPS`, under the operator where a worker observed the completion.
- Both are worker-local counters, merged like the others.
- The `ProcessorContracts` scope texts of `Limit`, `Distinct`, `Task`, and `QueryProfile`
  change, and `support-matrix.json` is regenerated. The spec's "native stops only the worker
  that sees the limit" is recorded there as an execution-only divergence.

## Risks / Trade-offs

- [The completing worker also counts a stop when it next calls its own limit] → The spec
  bounds the stops at one per worker. Tests assert `<= workers` and `>= 1` only when another
  worker was provably still running. They never assert an exact multi-worker count.
- [An operator with continuation below the limit, such as a high-degree extend, ignores the
  cell between its own batches] → It goes through `StreamingState.getNextTuple` per output
  batch, so it stops at its next batch like everything else.
- [Multi-worker `LIMIT` rows differ from run to run] → They already did. Tests compare counts,
  membership in the unlimited result, and single-worker order.
- [Hot-path regression from the extra volatile read] → The allocation-budget test for
  skip/limit is extended, and `StreamingState` gets a no-allocation assertion. If a smoke JMH
  case shows a measurable per-batch cost, the read can move to a plain field refreshed per
  morsel. That would not change the specs.
- [A test expected the old distinct behaviour, "other workers continue"]
  → `PipelineExecutionTest.anEarlyStoppedDistinctReleasesItsInputsResources` asserts
  `1 <= stops <= threads`. That still holds, and it gains an early-completion assertion.
