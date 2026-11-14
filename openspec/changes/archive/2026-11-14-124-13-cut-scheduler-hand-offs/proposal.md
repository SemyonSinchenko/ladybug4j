# Proposal

Depends on: 124-12-batch-extend-per-bound-node-costs; 124-11-stabilize-kernel-compilation;
124-10-run-second-performance-checkpoint (the execution and idle-state data).

## Why

Change 124.10 measured the scheduler's cost on short queries:

- Running each pipeline on one worker is 10-18 % faster than sharing the pipeline's work over 2, 4
  or 7 workers on LDBC SF0.1 (interleaved cells, instance A).
- Deep CPU idle states double the 4-worker times (shallow / default: 0.47 for Ladybug4j, 0.58 for
  native); Ladybug4j is the more sensitive engine.
- In the change 104.6 attribution, hash-join builds take 50-78 % of q08 and q09 wall time, and the
  root pipeline's queue, setup and production end cost tens of microseconds each.

The scheduler is the JDK `ThreadPoolExecutor` with a `LinkedBlockingQueue`. Each pipeline submits
`min(threads, source parallelism)` jobs, and the coordinating thread parks on their futures without
running work (native's model). A query therefore pays two cross-thread hand-offs per pipeline, with a
wake-up latency that idle states amplify, and fans small sources out to workers that cost more than
they save.

## What Changes

- **Caller-runs for one-worker dependency pipelines:** a non-root pipeline whose worker count resolves
  to one runs on the coordinating thread, with no submission and no wait. The streamed root pipeline,
  iterative pipelines, and pipelines started from a scheduler thread keep their current paths.
- **Worker count from the exact morsel count:** a pipeline gets
  `min(threads, ceil(morsels / M))` workers, where `morsels` is the exact morsel count its source
  reports before the pipeline starts and `M` the minimum morsels per worker, chosen by measurement
  (design D2). This is an exact batch fact, not an estimate (README invariant on variant choice).
- **Bounded spin before park** in the coordinator's job wait and the hand-off waits: up to a measured
  bound (design D3) with `Thread.onSpinWait`, then the existing timed park. Outcome: the gate chose
  S = 0, so the spin was removed again with its requirement (design "Gate and decision").
- **Tests** for each path (cancellation, timeouts, first error, interrupt, saturation) and a short AWS
  gate (at most 1 hour) with default and shallow idle states.

## Non-goals

- Replacing the executor (change 124.14 measures `ForkJoinPool`).
- Changing results, row order of one-worker plans, cancellation or timeout semantics.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `processor/pipeline-runtime`: one-worker dependency pipelines on the coordinator; worker count from
  the exact morsel count.
- `benchmark/perf-harness`: the engine-option allowlist gains `scheduler.minMorselsPerWorker`
  (added during apply; tests and later checkpoints set M with it).

## Impact

- `processor` (`Task`, `BoundedJobJoin`, `StreamingTask` hand-off waits, `TaskScheduler` use, pipeline
  worker-count resolution), `common/contract` untouched (constants live with the scheduler).
- Tests in `processor` and `main` for every path; allocation budgets unchanged.
- `benchmark/harness/remote/checkpoint2.py`: profile `gate-124-13`.
- `openspec/README.md`: row 124.13.
