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

### D4. How the kit reaches setting 2 and computes the table (maintainer, 2026-11-03)

Taken during task 2.1, approved by the maintainer on 2026-11-03:
1. **The cap reaches the bench jar as `--one-worker-per-pipeline`**, a runner flag listed in
   `--help` and recorded in the result's `engineOptions`. It sets
   `ExecutionOptions.singleWorkerPipelines`, the test seam of task 1.3. The bench jar is the
   maintainer's measuring tool, not the library API, so D2's "no user-facing option" holds for the
   library. A hidden system property was rejected as hidden behavior.
2. **Join waits are derived from event timestamps.** Dependency pipelines run and are joined on the
   calling thread (`QueryProcessor.start`, `Task.await`), outside `resultWaitNanos`. Per dependency
   pipeline, the join wait runs from the submission of its last-ending worker (`start -
   queuedNanos`) to the end of its task event. It splits exactly into that worker's queue wait,
   setup, and work, and the join gap. Per execution: wall = caller CPU + result wait + join wait +
   rest. The streamed root's critical path (queue, setup, work, parked, production end) overlaps
   the result wait and explains it; handshake time is shown as a share and is spent inside the
   other parts.
3. **The gate uses the query event's wall time** (from `Connection.execute` to the end of
   production); the table reports the bench median of the same process beside it, so the drain and
   close after production are visible.

The phase is `benchmark/harness/remote/attribution.py` (session phase 12, or standalone). Each
execution's rest is a few microseconds negative where the caller's CPU work is also inside a wait
(waking up and taking the hand-off's lock, merging profiles inside a join window). The laptop dry
run also found the query event reading both clocks after `event.end()`, which let a preempted
committing thread push them past the duration (q03 down to -194 µs). Both are now read before
`end()`, and q03's worst execution is at -5 µs.

## Risks / Trade-offs

- [Measuring changes what is measured: events and the handshake log add work] → The JMH scores
  of change 104.5 are the reference without recording; the report states each part relative to
  the recorded wall time, and compares the recorded and unrecorded medians.
- [The cap option of setting 2 is a new knob] → It is test-only, like the existing test seams,
  and no user-facing option is added.
- [The laptop evidence is noisy] → It only motivates the hypotheses; every reported number comes
  from the AWS instance.

### D5. Decision gate outcome (maintainer, 2026-11-03)

The maintainer closed this change as complete on 2026-11-03: the attribution answered what it was
opened for. No follow-up on per-execution startup or teardown costs is opened now. The SF0.1
evidence is dominated by fixed per-query costs, while the project's intended use is a server over
a Ladybug database with several users and heavy analytical queries. The next change, 104.7,
measures across data scales and concurrency first:
- LDBC SF1, LSQB SF1 (converted to storage version 49), and the temporal medium and large scales,
  next to SF0.1;
- an attribution of fixed and growing parts per scale;
- a server view: throughput and tail latency under concurrent connections.

Choosing the worker count from the input size is the preferred candidate follow-up, deferred until
104.7's data shows at what input size workers pay off. The end of production (the largest part on
SF0.1) and the cost of spreading one query's threads over CPUs stay open, to be revisited only if
104.7 shows them still matter at larger scales. Adaptive execution (worker count, interpreted or
compiled, result shape) is to be informed by 104.7's map before changes 105-107 fix its design.

## Open questions

- Resolved by the session: H1 is small (caller CPU 1-12 % of the wall time), so the calling
  thread's work is not split into admission, drain, and cleanup events.

## Session report

### Laptop smoke (task 2.2, 2026-11-03; proportions only)

Scope: the maintainer's laptop in the dev container, this change's working tree, bench jar
`interpreted`, LDBC SF0.1, `attribution.py run --single 2 --four 2,4,5,6` (one logical CPU each of
physical cores 1-4), one fork per query and setting, warm-up up to 20 s, 1 000 measured runs, the
`ladybug4j.jfc` events and the handshake log enabled. The CPU frequency was not fixed: `cpu2` read
0.4 GHz and the others 3.2 GHz at the start, so wall times are not compared between settings or
to AWS. Raw output is in `.agents-memory/104-6/laptop/` (not authoritative).

Shares of the median query-event wall time per execution (medians per part). Caller CPU, result
wait, join wait, and rest add up to the wall time; root production end and handshakes are inside
them. Every row attributes all 1 000 measured executions, with no missing events, and the join
split matches its parts exactly in every execution.

| Setting / query | Workers | Caller CPU | Result wait | Join wait | Rest | Root production end | Handshakes | Arena closes | Bench wall / wall |
|---|---|---|---|---|---|---|---|---|---|
| 1-worker/q01 | 1 | 4% | 70% | 18% | -0% | 21% | 11% | 50 | 1.07 |
| 1-worker/q03 | 1 | 9% | 89% | 0% | -0% | 67% | 29% | 20 | 1.12 |
| 1-worker/q08 | 1 | 10% | 33% | 52% | -1% | 30% | 21% | 77 | 1.06 |
| 1-worker/q09 | 1 | 5% | 56% | 34% | -1% | 42% | 19% | 68 | 1.05 |
| 1-worker-4-idle/q01 | 1 | 5% | 78% | 20% | -1% | 28% | 11% | 50 | 1.04 |
| 1-worker-4-idle/q03 | 1 | 8% | 92% | 0% | -0% | 77% | 21% | 20 | 1.11 |
| 1-worker-4-idle/q08 | 1 | 18% | 29% | 55% | -1% | 31% | 18% | 77 | 1.04 |
| 1-worker-4-idle/q09 | 1 | 5% | 62% | 34% | -1% | 48% | 18% | 68 | 1.05 |
| 4-workers/q01 | 4 | 4% | 70% | 24% | -1% | 37% | 33% | 157 | 1.03 |
| 4-workers/q03 | 1 | 8% | 92% | 0% | -0% | 77% | 21% | 20 | 1.10 |
| 4-workers/q08 | 4 | 12% | 18% | 70% | -1% | 18% | 27% | 175 | 1.03 |
| 4-workers/q09 | 4 | 4% | 66% | 32% | -0% | 46% | 27% | 167 | 1.02 |
| 4-workers-1-cpu/q01 | 4 | 2% | 62% | 13% | 3% | 23% | 26% | 155 | 1.03 |
| 4-workers-1-cpu/q03 | 1 | 6% | 92% | 0% | -0% | 77% | 34% | 20 | 1.08 |
| 4-workers-1-cpu/q08 | 4 | 4% | 18% | 76% | -0% | 14% | 25% | 173 | 1.01 |
| 4-workers-1-cpu/q09 | 4 | 2% | 62% | 29% | -0% | 52% | 24% | 167 | 1.02 |

Reading (laptop only; the AWS session decides):
- **Task 2.2 check: q03 at 1 worker is explained.** Caller CPU and result wait cover the median wall
  time (rest -0.2 %; mean rest share 3 %, from a positive tail).
- **The calling thread is mostly waiting, not working.** Caller CPU is 2-18 % of the wall time
  everywhere, so H1 is small here.
- **For single-pipeline q03 the wait is mostly the production end.** That is the time from the
  root worker's last segment to the end of production: closing shared states, scopes, transaction,
  and governor on the worker thread while the caller waits. It is 67-77 % of q03's wall time, and
  the root worker's own work is about 3 %. Handshakes (20 arena closes) are 21-34 % of the wall
  time, inside that end.
- **Multi-pipeline queries spend 18-76 % in dependency joins,** mostly the last worker's work. The
  join gap and queue waits are small (H2's wake-up latency is not dominant on the laptop).
- Rest has a negative tail in multi-pipeline queries (worst executions -35 to -146 µs) from caller
  CPU inside join windows; the medians stay within ±1 % of the wall time.

### AWS session (task 3.1, 2026-11-03)

Scope: `c7i.4xlarge` (Intel Xeon Platinum 8488C, 8 cores x 2 threads, one NUMA node, us-east-1f,
on-demand, Ubuntu 26.04.1, kernel 7.0.0-1016-aws, JDK 25.0.4.1+1), the change 104.5 instance after
a reboot. Tree: HEAD c5dc092 plus this change's 27 uncommitted paths, synced by `remote.sh sync`.
Session `~/session-1046b`, phases 0, 2, and 12; placement: single CPU 1, four CPUs 1-4 (one logical
CPU each of physical cores 1-4), controller on core 0. Bench jar `interpreted`, LDBC SF0.1, one
fork per query and setting, warm-up 10-30 s, 1 000 measured runs, recorded with `ladybug4j.jfc`
and the handshake log, and the same runs again unrecorded. Raw data: `.agents-memory/104-6/aws/`.

Frequency facts: the VM exposes only the nominal 2.4 GHz (TSC, `/proc/cpuinfo`); it has no cpufreq
or intel_pstate interface, so the turbo frequency per setting is not observable from the guest.

Calibration 1: JMH `GridBenchmark` median 4 377 ns/op (spread 0.16 %), native median 287.7 ms
(spread 0.16 %), stable. A first session 20 minutes earlier (`~/session-1046`, calibration 4 409
ns/op) is discarded: the bench's stability rule ended some warm-ups after 1-2 s (1-worker q01 at
4.3 ms against 1.39 ms in JMH), so the kit now warms up for at least 10 s, as JMH's `full` preset
does, and adds the unrecorded runs.

Shares are of the median query-event wall time per execution (Connection.execute to the end of
production). Caller CPU, result wait, join wait, and rest add up to it; root production end, the
last dependency worker's work, and handshakes are inside them. Times in µs. Every row attributes
all 1 000 measured executions, with no missing events, and the join split matches its parts
exactly in every execution.

| Setting / query | Unrecorded bench | Recorded bench | Recorded / unrecorded | 104.5 JMH | Query wall | Caller CPU | Result wait | Join wait | Rest | Root production end | Last join worker's work | Handshakes | Arena closes |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| 1-worker/q01 | 1,352 | 1,484 | 1.10 | 1387 | 1,437 | 3% | 80% | 17% | -0% | 24% | 15% | 11% | 50 |
| 1-worker/q03 | 194 | 220 | 1.13 | 196 | 210 | 3% | 95% | 0% | -0% | 86% | 0% | 26% | 20 |
| 1-worker/q08 | 1,074 | 1,278 | 1.19 | 1059 | 1,206 | 12% | 35% | 54% | -1% | 31% | 46% | 22% | 78 |
| 1-worker/q09 | 989 | 1,142 | 1.16 | 1021 | 1,099 | 3% | 63% | 34% | -0% | 50% | 30% | 22% | 76 |
| 1-worker-4-idle/q01 | 1,987 | 2,051 | 1.03 | - | 2,029 | 1% | 78% | 20% | -0% | 38% | 18% | 13% | 50 |
| 1-worker-4-idle/q03 | 482 | 483 | 1.00 | - | 468 | 2% | 98% | 0% | -0% | 91% | 0% | 21% | 20 |
| 1-worker-4-idle/q08 | 2,418 | 2,708 | 1.12 | - | 2,414 | 12% | 31% | 59% | -3% | 32% | 44% | 19% | 78 |
| 1-worker-4-idle/q09 | 1,867 | 1,937 | 1.04 | - | 1,915 | 2% | 71% | 28% | -0% | 64% | 26% | 19% | 76 |
| 4-workers/q01 | 2,738 | 3,088 | 1.13 | 2834 | 3,047 | 2% | 75% | 24% | -0% | 55% | 22% | 29% | 158 |
| 4-workers/q03 | 609 | 576 | 0.95 | 464 | 484 | 6% | 96% | 0% | -0% | 89% | 0% | 19% | 20 |
| 4-workers/q08 | 3,192 | 3,619 | 1.13 | 3171 | 3,545 | 6% | 26% | 69% | -1% | 23% | 65% | 28% | 177 |
| 4-workers/q09 | 3,115 | 3,455 | 1.11 | 3151 | 3,413 | 2% | 68% | 31% | -0% | 56% | 29% | 27% | 175 |
| 4-workers-1-cpu/q01 | 3,500 | 3,755 | 1.07 | - | 3,695 | 2% | 76% | 19% | -0% | 44% | 18% | 27% | 155 |
| 4-workers-1-cpu/q03 | 210 | 240 | 1.14 | - | 229 | 3% | 86% | 0% | 13% | 85% | 0% | 35% | 20 |
| 4-workers-1-cpu/q08 | 3,079 | 3,326 | 1.08 | - | 3,279 | 5% | 18% | 75% | -0% | 14% | 68% | 25% | 173 |
| 4-workers-1-cpu/q09 | 3,027 | 3,244 | 1.07 | - | 3,187 | 2% | 66% | 28% | -0% | 56% | 26% | 25% | 175 |

Gate (D3): met. The median wall time of q03 and q08 in settings 1 and 3 is explained to within
1 % (rest -0.2, -10.7, -1.0, and -32.4 µs). Mean rest shares: q03 6.4 % and q08 0.9 % at 1 worker
(positive tails), q03 -0.1 % and q08 -0.8 % at 4 workers.

Recorded against unrecorded: recording adds 0-19 % to the bench median (q03 at 4 workers is 5 %
faster recorded, within this setting's run-to-run spread). The unrecorded bench medians are within
4 % of the change 104.5 JMH scores, except q03 at 4 workers (609 against 464 µs).

Reading, by hypothesis:
- **H1, calling-thread work: rejected.** Caller CPU is 1-12 % of the wall time in every row. The
  calling thread mostly waits.
- **H2, hand-offs: small.** Queue waits are 2-30 µs per pipeline (66 µs for q08's last join worker
  on one CPU, 427 µs for q01's root on one CPU, where four workers share it). Join gaps are 5-21
  µs, except q08 with one worker on four CPUs (276 µs).
- **H3, handshakes per live thread: a minor part.** Handshakes are 11-35 % of the wall time. Per
  close they cost 2.8 µs (q03, 1 worker) and 4.9 µs (q03, 1 worker with 4 idle threads), so they
  explain 42 of q03's 258 µs growth from setting 1 to setting 2.
- **The end of production is the largest single part for single-pipeline and root-heavy queries.**
  From the root worker's last segment to the end of production (finalize, end-of-stream
  validation, closing the shared states, the query scope, the transaction, and the governor, on
  the worker's thread while the caller waits): 86 % of q03 at 1 worker (180 µs, against 2.5 µs of
  root work), 89-91 % at four CPUs, and 24-64 % of q01 and q09.
- **H5, CPU spread, not the worker count, doubles q03.** q03 runs one worker in every setting. It
  takes 210 µs on one CPU, 468 µs with 4 idle scheduler threads on four CPUs, 484 µs with 4
  workers on four CPUs, and 229 µs with 4 workers on one CPU. The growth sits in the end of
  production (180 to 425 µs). The same holds for one-worker q08 (1 206 to 2 414 µs), whose last
  join worker's own work also doubles (559 to 1 059 µs). Handshakes explain a sixth of it; what
  costs more when the process's threads span CPUs is not measured yet. Candidates are TLB
  shootdown interrupts from unmapping native memory, which reach every CPU the process ran on
  and are expensive in a VM, and cross-CPU cache traffic.
- **H4, fan-out on small inputs, adds to q08.** On one CPU, four workers instead of one make q08
  2.7 times slower (1 206 to 3 279 µs), almost all in the last join worker's work (559 to 2 239 µs)
  and 2.2 times as many arena closes (78 to 173).

What would measure the open part: per-phase events inside the end of production (finalize,
end-of-stream validation, shared-state closes, scope close, transaction close, governor close),
and the TLB shootdown interrupts per execution (`/proc/interrupts` TLB line, before and after the
measured runs) in settings 1 and 2.
