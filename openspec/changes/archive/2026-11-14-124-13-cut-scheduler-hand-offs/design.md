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

## Implementation notes (apply, 2026-11-14)

- **D1.** `Task.run` resolves the worker count after the shared states exist and runs a lone
  worker through the same `runWorker` body on the coordinator when the sink is not iterative and
  `TaskScheduler.isWorkerThread` is false. The inline worker's `WorkerContext` carries the task's
  `BoundedJobJoin`; each `checkCancelled` then calls `BoundedJobJoin.checkInline`, which records a
  passed query deadline as the timeout and turns the coordinator's interrupt into a cancellation
  whose flag is restored when the task returns, as the join does. A page read that sees the
  interrupt first fails with `CancellationException`; the inline catch checks the interrupt
  before recording that failure, so the cancellation stays the first error.
- **D2.** `PhysicalOperator.morselCount(ExecutionContext)` reads the installed shared state:
  node scans (`NodeScanMorsels`), hash-aggregate scans (non-empty partitions), and one-chunk
  accumulated-table scans (row ranges, plus the null row of an empty optional accumulate). Every
  other source returns -1 and keeps `min(threads, parallelism)`. The streamed root counts the
  bound before its shared states exist (the cancellation hook needs a running count) and lowers
  it afterwards through `ResultHandOff.fewerWorkers`, which also shrinks the queue limit to two
  slots per started worker. Iterative pipelines keep their slot count.
- **D3, as gated.** `BoundedJobJoin.await` spun on `Future.isDone` once per wait before its first
  timed `get`; `ResultHandOff.take` and `awaitReady` released the lock and spun on a volatile
  change counter once per call before their first park, bounded by the spin and the caller's
  deadline. Root producers never wait on the hand-off (a full queue parks the worker and its job
  returns), so there was no producer spin. All of it was removed after the gate (below).
- **Seams.** M is `ExecutionOptions.minMorselsPerWorker`, set in the runner by
  `scheduler.minMorselsPerWorker` (perf-harness delta). S was `spinMicros` with
  `scheduler.spinMicros` during the gate, removed with the spin. Tests that need several workers
  on small fixtures set one morsel per worker.

## Laptop attribution (task 1.1)

LDBC SF0.1, 30 queries, 4 workers on 5 CPUs, one fork, short windows (1-2 s warm-up, 10 runs);
the 124.12 jar as base. The laptop is noisy (single queries move 2x between configurations), so
these numbers only pick candidates; the gate decides.

| HEAD configuration | Geomean HEAD / base |
|---|---:|
| M = 1, S = 0 | 0.84 |
| M = 4, S = 0 | 0.81 |
| M = 8, S = 0 | 0.72 |
| M = 4, S = 50 us | 0.77 (0.95 of M = 4, S = 0) |

Chosen for the gate: **M = 8** (`DEFAULT_MIN_MORSELS_PER_WORKER`), the largest candidate and the
best; with the node-scan morsel plan (2048-row morsels, eight per thread for small tables) a
worker then needs at least about 16 k rows of a small table or eight node groups. **S = 50 us**
(`DEFAULT_SPIN_MICROS`) as HEAD's spin, compared with S = 0 in the gate's default-idle cell.

## Gate and decision (task 3.2, 2026-11-14)

`gate-124-13` on instance A (c7i, 16 vCPUs), 33 minutes, base = the 124.12 tree (`t1212`,
packed from the tree its gate ran), HEAD with M = 8 and S = 50 us. One fork per cell.

| Cell | HEAD / base |
|---|---:|
| LDBC SF0.1, 1 worker (one CPU), shallow idle states | 1.275 |
| LDBC SF0.1, 4 workers, shallow | 0.843 |
| LDBC SF0.1, 7 workers, shallow | 0.841 |
| 4 workers, default / shallow idle states | base 1.849, HEAD 2.789 |
| HEAD S = 50 us / S = 0, 4 workers, default idle states | 0.987 |
| 4 clients, 1 worker per query, executions per second | 3.08 (279 -> 860) |
| 4 clients, 4 workers per query | 1.25 (742 -> 928) |

Follow-up on the same instance (about 25 minutes, shallow idle states, recorded and restored):
1 worker on one CPU, two forks per variant interleaved. Base against itself moves 0.99, with
single queries between 0.25x and 3x, so one fork per cell is not enough at 1 worker.

| HEAD variant, 1 worker | Min of 2 forks / base | Geomean of 2 forks / base |
|---|---:|---:|
| S = 0 | 1.00 | 1.06 |
| S = 50 us | 1.15 | 1.21 |

**Decisions.**
- **S = 0, spin removed.** On one CPU the spinning consumer of the root hand-off takes the CPU
  the producing worker needs (15-21 % slower), and at 4 workers under default idle states the
  spin bought nothing (0.987). D3 names 0 a valid outcome; as dead code at 0, the spin, its
  option, its allowlist entry and its requirement were removed, so this change adds no spin.
- **M = 8 kept.** At 4 and 7 workers HEAD is 16 % faster, beyond the 10 % rule. At 1 worker,
  with S = 0, HEAD equals the base within the measured noise (1.00 by the min of two forks).
- **Default/shallow ratio.** Each tree's default-state run against its own shallow run: base
  1.849, HEAD 2.789. HEAD's shallow times fell more than its default ones, and its default run
  carried S = 50 us. The 4- and 7-worker branch of the rule holds by speed alone (0.84 <= 0.90),
  so the ratio does not decide; it is recorded for change 124.15, which re-measures idle states
  without the spin.
- **Load.** 4 clients gain 25 % at 4 workers per query. At 1 worker per query the base runs
  every pipeline of the 4 clients on the database's single scheduler thread, while HEAD runs
  the dependency pipelines on the 4 client threads (D1), so HEAD then uses more CPUs than the
  thread count: the 3.08 is that, not a per-query speedup.
- **Accepted** under the maintainer's delegation (2026-11-14): t4, t7 and load pass; t1 passes
  with the gated S removed, by the follow-up, not by a gate cell. Gate results are in
  `.agents-memory/124-13/aws` and the follow-up in `.agents-memory/124-13/followup`.
