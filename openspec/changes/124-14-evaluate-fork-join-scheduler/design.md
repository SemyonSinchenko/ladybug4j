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
