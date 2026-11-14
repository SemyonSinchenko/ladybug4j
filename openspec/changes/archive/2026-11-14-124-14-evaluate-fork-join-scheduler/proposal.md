# Proposal

Depends on: 124-13-cut-scheduler-hand-offs (caller-runs, worker counts, its gate; its spin before park lost the gate and was removed).

## Why

Change 124.13 removes the hand-offs that its rules can avoid; the rest still pass through a
`ThreadPoolExecutor` with one shared `LinkedBlockingQueue`. The JDK's work-stealing `ForkJoinPool` is
Java's counterpart of the runtimes other engines use (DataFusion uses Tokio): per-worker deques, no
shared queue lock, and threads that can help with queued work instead of parking. Whether it helps
this engine's short queries is an open, measurable question, and the scheduler sits behind one
boundary (`TaskScheduler`), so it can be measured without touching operators.

## What Changes

- **A second scheduler implementation** on `ForkJoinPool` behind `TaskScheduler`, with every existing
  guarantee: fixed thread count, bounded waits, cancellation, first error, shutdown as cancellation,
  no scheduler job waiting for another, interrupt handling. Selected by a measurement seam in
  `ExecutionOptions` and the runner allowlist (`scheduler.forkJoin`), not a user setting.
- **The pipeline-runtime test suite runs against both implementations.**
- **A short AWS gate (at most 1 hour)** comparing both in one tree, interleaved.
- **A decision:** the winner by the gate's acceptance rule becomes the only implementation; the loser,
  its seam and its allowlist entry are removed in this change.

## Non-goals

- Virtual threads (they target blocking I/O and run on a `ForkJoinPool` anyway), external
  dependencies, or a new execution model.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `processor/pipeline-runtime`: the scheduler implementation is a measured decision with one
  implementation kept.
- `benchmark/perf-harness`: the allowlist gained `scheduler.forkJoin` during the experiment; the
  executor stayed, so the entry and its delta were removed (design "Gate and decision").

## Impact

- `processor` (`TaskScheduler` and a `ForkJoinPool` variant, `ExecutionOptions` seam), `benchmark`
  (allowlist entry), tests parameterized over both implementations.
- `benchmark/harness/remote/checkpoint2.py`: profile `gate-124-14`.
- `openspec/README.md`: row 124.14.
