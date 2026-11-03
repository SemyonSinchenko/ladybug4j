# Design

## Evidence

**AWS, change 104.5 night (2026-11-03; 104.5 design, "Session report").** `LdbcExecutionBenchmark`,
`full` preset, tree C of change 104.5, µs per execution. The 1-worker run used CPU 1, the 4-worker
run CPUs 1–4 (`threads` = 4).

| Query | 1 worker | 4 workers | 4 / 1 |
|---|---|---|---|
| q01 | 1,387 ±9.3 % | 2,834 ±1.1 % | 2.04 |
| q03 | 196 ±0.7 % | 464 ±1.8 % | 2.37 |
| q08 | 1,059 ±9.8 % | 3,171 ±1.2 % | 2.99 |
| q09 | 1,021 ±10.9 % | 3,151 ±0.5 % | 3.09 |
| q17 | 13,737 ±7.0 % | 16,860 ±1.1 % | 1.23 |
| q20 | 17,054 ±4.4 % | 7,083 ±1.4 % | 0.42 |
| q26 | 1,210 ±7.1 % | 2,300 ±1.0 % | 1.90 |

Native warm medians at 1 thread in the same session: q01 56 µs, q03 12 µs, q08 169 µs, q09 47 µs.

Arena closes per execution (handshake log, bench jar, same night), tree A of change 104.5 at 1
and 4 workers: q03 32 and 32, mean handshake 2.9 µs and 5.1 µs; q08 220 and 351, 3.1 µs and
5.2 µs. Tree C at 4 workers: q03 20, q08 177.

**Laptop, one recording per setting (2026-11-03; proportions only).** Bench jar, tree C of change
104.5, the last execution of 300, `ladybug4j.Query`, `PipelineTask`, and `TaskWorker` events.
Raw data: `.agents-memory/104-5/local-workers-1-vs-4/` (not authoritative).

| Run | Pipelines × workers | Query wall | Pipeline walls | Workers' CPU |
|---|---|---|---|---|
| q03, 1 thread | 1 × 1 | 0.166 ms | 0.158 ms | 0.021 ms |
| q03, 4 threads | 1 × 1 | 0.377 ms | 0.338 ms | 0.100 ms |
| q08, 1 thread | 3 × 1 | 2.58 ms | 0.92, 0.71, 0.25 ms | 0.98 ms |
| q08, 4 threads | 3 × 4 | 3.99 ms | 0.89, 1.71, 0.52 ms | 4.31 ms |

Reading:
- **q03 does not fan out.** Its one pipeline gets one worker at either setting
  (`Pipeline.workerCount` is `min(maxThreads, source parallelism)`, and its source has a
  parallelism of 1). Its wall time still doubles, and the worker's CPU grows fivefold.
- **The worker's CPU is a small part of q03's wall time.** At 1 thread, 21 µs of worker CPU sit in
  166 µs of wall time. The rest is the calling thread (admission, transaction, scopes, shared
  states, the result drain, and cleanup) or a thread waiting for another one. Neither is measured.
- **q08 fans out.** All three pipelines run 4 workers on a small input, and the workers' CPU
  grows 4.4×. Each worker builds every operator state of its pipeline (`Task.runWorker`).
- **Arena handshakes grow with live threads.** A shared-arena close is a handshake with every JVM
  thread, run by the closing thread itself. For q03, 32 closes at 2.2 µs more each are about 70 µs,
  close to the 79 µs growth of the worker's CPU. The 4-worker database also keeps three more
  scheduler threads alive even when one worker runs.

## Hypotheses

Each hypothesis names its measurement; the session report gives each a share of the wall time.

- **H1, calling-thread work.** Admission, the transaction, scope and shared-state creation, the
  result drain, and cleanup on the calling thread are a large fixed cost per execution. Measured
  by the calling thread's CPU time per execution.
- **H2, cross-thread hand-offs.** Each execution wakes a scheduler thread per worker
  (`ThreadPoolExecutor` over a `LinkedBlockingQueue`) and wakes the caller for results
  (`ResultHandOff`) and joins (`Task.await`); each wake-up is a park and unpark. Measured by the
  worker's queue wait (submission to start), the caller's result wait, and the gap between the last
  worker's end and the task's end.
- **H3, handshake cost per live thread.** Every arena close costs more when the JVM has more
  threads, whether or not they work. Measured by the handshake log at 1 and 4 workers, and by an
  ablation: a 1-worker query on a database with 4 idle scheduler threads.
- **H4, fan-out on small inputs.** Every pipeline of a small query starts `maxThreads` workers,
  each building all operator states, and their merge (for example 16 hash partitions per worker)
  grows with the worker count. Measured by the worker's setup time (start to first morsel), its
  morsel count, and the finalize time after the join.
- **H5, CPU effects.** Four active cores lower the per-core frequency, and workers on different
  cores share page-cache frames and hash-table chunks across caches. Measured by an ablation: 4
  workers pinned to one CPU against four CPUs, and the instance's frequency facts.

## Decisions

### D1. Timing fields on existing events, read only when enabled

Four fields are added: `queuedNanos` and `setupNanos` on `ladybug4j.TaskWorker`, `callerCpuNanos`
and `resultWaitNanos` on `ladybug4j.Query`. The submission time is captured when a job is
submitted only if the worker event is enabled, and so are the thread CPU readings, so a disabled
event costs one `isEnabled` check per worker and per execution, as the existing events do. No new
event type is added: the existing four already bracket the parts (query, pipeline task, worker,
morsel), and their timestamps give the join gap.

Alternatives considered:
- **A profiler only (JFR execution samples, async-profiler).** Rejected as the primary method:
  samples see where CPU goes, not wait time, and JFR does not sample handshakes (change 104.3).
- **New per-phase events (admission, drain, cleanup).** Deferred: H1 is first measured as one
  calling-thread total; per-phase events follow only if that total is large.

### D2. One attribution phase in the kit, with ablations

A new kit phase runs q01, q03, q08, and q09 through the bench jar with the events and the
handshake log enabled, 1 000 measured runs per setting, in these settings:
1. 1 worker on a 1-thread database (CPU 1);
2. 1 worker on a 4-thread database (CPUs 1–4), which adds idle scheduler threads only (H3), using
   a test-only option that caps each pipeline at one worker;
3. 4 workers on a 4-thread database (CPUs 1–4);
4. 4 workers on a 4-thread database pinned to CPU 1 (H5).

Wall, CPU, and wait parts are computed per execution from the events and summed into a table per
query and setting. The phase's script lives in the kit, so the report is reproducible.

### D3. The gate

The session report must explain at least 90 % of the median wall time per execution of q03 and
q08 in settings 1 and 3, as the sum of the measured parts. If it does not, the unexplained part
is reported with what would measure it, and the maintainer decides whether to extend the
instrumentation within this change. The maintainer then picks the follow-up change from the table.

## Risks / Trade-offs

- [Measuring changes what is measured: events and the handshake log add work] → The JMH scores
  of change 104.5 are the reference without recording; the report states each part relative to
  the recorded wall time, and compares the recorded and unrecorded medians.
- [The cap option of setting 2 is a new knob] → It is test-only, like the existing test seams,
  and no user-facing option is added.
- [The laptop evidence is noisy] → It only motivates the hypotheses; every reported number comes
  from the AWS instance.

## Open questions

- Whether the calling thread's work (H1) should be split into admission, drain, and cleanup
  events now, or only after the first table shows its size (D1 defers it).
