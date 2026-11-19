# Design

## Context

Change 135.6 gate data: `q11`, `q12` (adaptive), `q17`, `q19` at LDBC SF0.1, 8 forks per tree, one
worker on one CPU, `--warmup-min 10s --warmup-max 60s --runs 30 --measure-max 60s`. The per-run
series (`series[].nanos`) hold every warm-up and measured execution.

## Decisions

### D1. Measured window by time

- A new `--measure-min <time>` (default 0, today's behaviour): the measured loop ends when it has
  `--runs` executions and has run for `--measure-min`, or at `--measure-max`.
- The kits (`checkpoint.MEASURE`, `GATE_MEASURE`, `scale_map.MEASURE`) use `--measure-min 5s`, which
  holds about 2000 executions of q11; `--runs` stays the minimum count for slow queries.
- The native runner gets the same option, so both engines' fork medians cover the same time.
- New per-fork facts: `slowShare` (measured runs above 1.5 times the fork median) and
  `longestSlowStreak`.

### D2. Attribution of the streaks

One AWS host, q11 and q17, two forks each with a JFR recording of the project's query events plus
`jdk.ThreadCPULoad`, `jdk.GCPhasePause`, `jdk.SafepointBegin`, `jdk.Deoptimization`,
`jdk.Compilation`, and per-execution context switches and page faults from `/proc/self/task`.

- Executions are split into fast and slow by 1.5 times the fork median.
- For each event type: its rate in slow and in fast executions.
- If none explains the streaks, `perf stat` per execution window (cycles, instructions, cache and
  TLB misses) and the operator split of slow executions from the query profile.

The result names the cause, or lists what was excluded.

A second phenomenon from the same gate goes into D2: q10 at SF0.1 settles per fork at about
0.10 ms or about 0.33 ms for the whole fork (3/8 base and 6/8 change forks slow), and every slow fork
C2-compiled `RelTableScanState.decodeNodeWindow` 3-5 times. D2 records per fork, for q10, the
compilation log of that method (inlining tree, tier transitions, uncommon traps) and names the
slow state's cause.

### D3. Gate

The 135.6 targets, 8 forks per query, HEAD with D1: the fork spread of medians at most 1.1 for
every target, or the maintainer accepts the remainder.

## Results (2026-11-19)

### D1

`--measure-min` in the Java runner (`RunnerOptions`, `WorkerSpec`, `BenchmarkWorker.measured`) and in
the native runner. A fork measures until it has `--runs` executions and `--measure-min` has
passed, or until `--measure-max`. `measuredWindow` gains `slowShare` and `longestSlowStreak` in
both runners (`BenchmarkWorker.slowStreaks`, `native_runner.slow_streaks`). The kits use
`--measure-min 5s`. A native smoke run on benchmark-small measured 7325 runs in its 1 s minimum.

### D3 (AWS hosts A and B, HEAD 5ca36531 plus changes 135.5.1-135.6.1, 8 forks, one worker on CPU 2)

| query | fork spread | pooled median ms | runs | slowShare per fork | longest streak |
|---|---|---|---|---|---|
| q11 | 1.05 | 2.367 | 14971 | 0.03-0.13 | 6-8 |
| q12 (adaptive) | 1.40 | 1.238 | 31845 | 0.00-0.05 | 1-4 |
| q17 | 1.03 | 1.809 | 20303 | 0.03-0.08 | 3-6 |
| q19 | 1.08 | 2.059 | 17192 | 0.02-0.24 | 4-7 |

With 5 s windows, every target but q12 is within 1.1. q12's spread is one fork at 0.91 ms against
1.23-1.27 ms for the other seven: a whole-fork faster state. Change 135.6's gate saw it too (two of
eight base forks at 1.10-1.15 ms).

### D2 (AWS host C, fork recordings with the project's operator events)

The streaks are the JIT compile tail sharing the measured CPU. The proposal's guess that no
compilation coincides with them was wrong: it rested on per-window counts, not per-execution
overlap.

| fork | slow executions | slow overlapping a compilation | fast overlapping a compilation | slow / fast duration |
|---|---|---|---|---|
| q11 f1 | 10.5 % | 99.6 % | 4.9 % | 5.59 / 2.59 ms |
| q17 f1 | 5.2 % | 96.0 % | 8.9 % | 4.26 / 1.83 ms |

- GC pauses, safepoints and deoptimizations overlap under 5 % of slow executions.
- Every operator is slower in a slow execution: by 1.13-1.83 times, with no single operator
  standing out.
- The top frames of slow and fast executions are the same methods in similar shares.

The compile tail does not end. In q11 f1 the second half of the fork (17 s) still holds 394
compilations: about 4.6 s of compiler wall time, 99 % of it C2. The largest are once-per-execution
paths:
- the runner's Arrow import of each result (`ArrayStreamExporter...getNext`,
  `ArrowReader.initialize`, `Data.importIntoVectorSchemaRoot`) and `BenchmarkWorker.execute`,
  `ResultDrain.drain`;
- `Connection.open` and `Connection.execute`, `StreamingExecution.commitQueryEvent`,
  `StreamingTask.endProduction`;
- operator local-state constructors (`ScanRelTable$LocalState.<init>`,
  `HashAggregate$LocalState.<init>`, `QueryPrimaryKeyLookup$LocalState.<init>`, `HashTable.<init>`).

Compile time per second of fork time falls from about 2 s/s at the start to 100-500 ms/s at
40-48 s. Warm-up ended at 43.2 s after the first quiet second (second 39: 1 ms), and compilation
resumed at 120-500 ms/s in the measured window. So 135.5.1's one-second quiet span ends warm-up in
a gap of the tail, not after it.

What follows:
- The time-based measured window is the remedy for the measurement. Fork spreads fall to
  1.03-1.08 because each fork median now spans many compile bursts.
- The tail comes from code that runs once per execution and therefore reaches C2 thresholds only
  after thousands of executions. Change 135.9 (statement-retained worker state) removes most of the
  local-state construction from that code. The runner's own Arrow import is part of every
  measured time by design (full drain through the Arrow stream) and competes in the same way.

The q10 fork state was not reproduced: all four recorded forks were fast (0.109-0.119 ms), against
9 of 16 slow forks in change 135.6's gate. Its suspected cause is excluded:
`RelTableScanState.decodeNodeWindow` received three C2 versions (34-50 KB) within 2-3 s in every
recorded fork, fast ones included. The recording or the compilation log may also change the
outcome. Change 135.6.2 takes over the whole-fork states of q10 (3.3 times slower) and q12
(1.35 times faster).

Decision (agent, under the maintainer's away authorization, 2026-11-19): accepted. The D3 spread
holds for q11, q17 and q19. The q12 remainder is a whole-fork state, not measurement noise, and
moves to change 135.6.2 with q10.
