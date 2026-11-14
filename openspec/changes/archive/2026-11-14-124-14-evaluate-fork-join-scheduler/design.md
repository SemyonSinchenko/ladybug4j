# Design

## Decisions

### D1. Variant behind the existing boundary

`TaskScheduler` keeps its API (`submit`, `execute`, `close`, worker-thread checks, allocation
diagnostics). The variant creates a `ForkJoinPool` with the same fixed parallelism, named daemon
worker threads, `asyncMode = true` (FIFO for submitted jobs, matching today's queue order), and no
compensation threads (`maximumPoolSize` equal to the parallelism, a saturate predicate that refuses
growth), so per-worker pools and memory credits stay bounded. Jobs stay `FutureTask`s, so cancellation
and the bounded join are unchanged; the coordinator remains outside the pool.

### D2. Measurement seam

`ExecutionOptions.forkJoinScheduler` (default false) and the runner allowlist entry
`scheduler.forkJoin=true|false`. The database creates the scheduler from it at open.

### D3. Tests

The `processor` scheduler, task, streaming, iterative, saturation and shutdown tests, and the `main`
cancellation and interrupt tests, run for both implementations (parameterized). Allocation budgets
are checked for both.

### D4. AWS gate `gate-124-14` (at most 60 minutes)

One instance, HEAD only, the two implementations interleaved by cell with the first alternating.

| Cell | Content | Minutes |
|---|---|---|
| build | jar | 6 |
| ldbc | SF0.1, 1, 4 and 7 workers, shallow idle states | 24 |
| default | SF0.1, 4 workers, default idle states | 8 |
| load | SF0.1, 8 and 16 clients, 1 and 4 workers per query | 16 |
| restore and closing | idle states restored, calibration | 4 |

Accept `ForkJoinPool` only with a geomean win of at least 5 % at 4 or 7 workers or under load, and no
loss beyond the noise rule elsewhere. Otherwise keep `ThreadPoolExecutor`.

### D5. After the decision

The loser's code, the seam, and the allowlist entry are removed, the parameterized tests return to one
implementation, and the spec delta is reduced to the outcome (the allowlist delta is dropped if the
executor stays).

## Implementation notes (apply, 2026-11-14)

- **D1.** `TaskScheduler.create(threads, forkJoin)` builds either the executor or a
  `ForkJoinPool(threads, factory, null, asyncMode = true, core = max = minimumRunnable = threads,
  saturate = always, keepAlive = 365 days)`: no compensation thread can start, and idle threads
  never time out, so the worker threads stay the same `threads` named daemon threads (created
  lazily by the pool, eagerly by the executor). Jobs stay `FutureTask`s; the pool's are tracked
  in a concurrent set from submission until they start, so `close` cancels the queued ones on the
  closing thread, as the executor's queue drain does, and a cancelled job does nothing when the
  pool later dequeues it.
- **D2.** `ExecutionOptions.forkJoinScheduler` (default false), set by the runner's
  `scheduler.forkJoin`; `Database` passes it to `TaskScheduler.create` at open.
- **D3.** Every processor test, and the scheduler-sensitive `main` tests (interrupt safety,
  connection close, database memory, execution allocation budgets, pipeline execution, path probe
  cancellation, count-chain allocation), obtain their scheduler or execution options through the
  `TestSchedulers` test fixture; the `forkJoinSchedulerTest` tasks of `processor` and `main` run
  them once more with `-Dladybug4j.test.forkJoinScheduler=true`, and `check` depends on both.
  `TaskSchedulerImplementationsTest` checks both implementations directly: a fixed thread count
  while every thread blocks, FIFO order, cancellation of queued jobs on the closing thread, and
  rejection after close. One assertion is implementation-specific: a parked root worker resumes
  on another thread under the executor's shared queue, while the pool may reuse its one started
  thread (`ResultStreamTest`), which the contract allows.
- Results: processor 470 tests on each implementation, main 62 on the pool, all passing; the
  queued-job cancellation case failed once on the pool under a full parallel run and passed in
  every rerun (6 of 6), recorded as a possible flake.

## Gate and decision (task 2.2, 2026-11-14)

`gate-124-14` on instance A, 43 minutes, HEAD only (the archived 124.13 tree), the two
implementations interleaved per cell with the first alternating; LDBC SF0.1, 30 queries.

| Cell | ForkJoinPool / executor |
|---|---:|
| 1 worker on one CPU, faster of two forks per query | 1.143 |
| 4 workers, shallow idle states | 1.074 (16 of 30 queries > 5 % slower, 4 faster) |
| 7 workers, shallow | 1.030 (median 1.009) |
| 4 workers, default idle states | 0.908 (14 faster, 12 slower) |
| Load 8 clients, 1 / 4 workers per query (throughput) | 1.019 / 1.000 |
| Load 16 clients, 1 / 4 workers per query (throughput) | 1.019 / 1.020 |

**Decision: the executor stays** (maintainer, 2026-11-14). The rule (a win of at least 5 % at 4
or 7 workers or under load, no loss beyond 3 % elsewhere) fails: the pool's only win is under
the default idle states, and it loses 7 % at 4 workers and 14 % at 1 worker under shallow ones;
throughput is a draw. The pool's default-idle win, a possible effect of its threads staying out
of deep idle states between jobs, is one fork per cell and is left to change 124.15, which
re-measures idle-state sensitivity.

**Not a reason for the pool: async I/O.** A future remote reader (for example S3) gains nothing
from owning a `ForkJoinPool`: the coroutine part of runtimes such as Tokio is the JDK's virtual
threads, which run on the JDK's own pool, while this scheduler forbids compensation threads, so
a blocking read stalls a pool thread as it stalls an executor thread. Remote I/O needs its own
design (I/O on virtual threads or an async client, CPU work on the fixed workers, bounded waits
on prefetched pages) with either scheduler.

**Removed (D5):** the `ForkJoinPool` variant of `TaskScheduler`, `ExecutionOptions`'s
`forkJoinScheduler`, the runner's `scheduler.forkJoin` with its allowlist delta, the
`TestSchedulers` fixture and the `forkJoinSchedulerTest` tasks of `processor` and `main`, and the
runnable `gate-124-14` profile (its report section reads the recorded results). Kept: the
implementation test, as `TaskSchedulerGuaranteesTest` for the executor. Results are in
`.agents-memory/124-14/aws`.

**Test timing after change 124.13.** `CodegenModesTest.adaptiveSwitchesAtMorselBoundariesWithFourWorkers`
failed 3 of 12 runs alone on the laptop with the 124.13 code and 0 of 6 on the 124.12 tree (and
3 of 3 on both trees on instance A). The filter compiles in the hash-join build pipeline, which
runs about 60 ms warm on 4 workers over 30 morsels; the test's 50 ms compile delay plus about
15 ms of compiling then often lands after that pipeline ended, so no worker can switch. The delay
is now 10 ms (5 of 5 passing).
