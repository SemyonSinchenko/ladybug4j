# Design

## Context

- 124.10 `execution` phase (instance A, SF0.1, interleaved): one worker per pipeline / shared =
  0.827 (2 workers), 0.896 (4), 0.823 (7). `idle` phase: shallow / default = 0.465 (Ladybug4j,
  4 workers), 0.584 (native, 4 workers); about 1.0 at 1 worker.
- 124.10 attribution (`recordings-a/attribution`): q08 at 1 worker 0.556 ms, joinWait 70 %, joinSetup
  0.088 ms; q09 joinWait 59 %; root setup 15-50 us, production end 20-85 us.
- Code: `TaskScheduler` wraps a fixed `ThreadPoolExecutor`; `Task` submits workers and joins them
  through `BoundedJobJoin` (`Future.get` with a timeout); the coordinator never runs a worker job;
  iterative pipelines already run small levels inline on the coordinator (spec "Iterative work never
  blocks a scheduler thread").

## Decisions

### D1. Caller-runs

A dependency pipeline whose resolved worker count is one runs its single worker body on the
coordinating thread. The body is the same code a scheduler job runs, with the same worker context,
memory credit, profile, cancellation checks, and deadline. Excluded: the streamed root pipeline (its
production must outlive the caller's call for streaming), iterative pipelines (own rule), and any
coordinator that is itself a scheduler thread (it would block a pool thread; it submits as today).
Cancellation: the coordinator observes the cancellation flag between batches as workers do; a deadline
expiry fails the same way as a timed-out join.

### D2. Worker count

`workers = min(threads, ceil(morsels / M))`, at least 1. `morsels` is exact for node scans and
materialized sources; a source that cannot report its count keeps `min(threads, parallelism)`. `M` is
picked from {1, 2, 4, 8} by the laptop attribution and confirmed in the gate; the constant and its
evidence live in this design. `--one-worker-per-pipeline` stays a measurement seam.

### D3. Spin before park

Waits of the coordinator for its jobs and of producers and consumers on the hand-off spin with
`Thread.onSpinWait` for up to S microseconds, re-checking the condition, then park as today; every
wait keeps its finite timeout. S is picked from {0, 20, 50, 100} by the gate with default idle states;
0 keeps today's behaviour if spinning does not pay.

### D4. AWS gate `gate-124-13` (at most 60 minutes)

One instance, profile bound 60 minutes. Base: the 124.12 tree; change: HEAD. Interleaved, first tree
alternating. LDBC SF0.1 all 30 queries.

| Cell | Content | Minutes |
|---|---|---|
| build | jars | 8 |
| shallow | 1, 4, 7 workers, shallow idle states | 24 |
| default | 4 workers, default idle states | 10 |
| load | 4 clients, 1 and 4 workers per query, shallow | 12 |
| restore and closing | idle states restored, calibration | 4 |

Accept: no geomean regression at 1 worker; at 4 and 7 workers at least 10 % faster or within noise
with a smaller default/shallow ratio; load throughput not lower.

## Risks

- **Caller-runs changes failure paths** -> tests for first error, cancellation during the inline run,
  deadline, interrupt of the caller, and cleanup of credits and leases.
- **Fewer workers slow long sources** -> the rule only lowers the count when morsels are few; SF1 and
  typed cells in the 124.15 round check larger sources.
- **Spinning burns CPU under load** -> bounded S, measured in the load cell; S = 0 is a valid outcome.
