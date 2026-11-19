# Proposal

Depends on: 135-5-1-measure-jit-compile-tail (compile-quiescent warm-up, per-run series facts);
135-6-stabilize-jit-steady-states (its D3 gate data, which found the problem).

## Why

Change 135.6's gate (AWS, 8 forks per query, compile-quiescent warm-up) still showed "slow forks":
three q11 forks of the change at 5.9 ms against 2.6 ms, one q17 fork of the base at 5.0 ms. The
per-run series show that these are not slow JVMs:

- every q11 fork, fast or slow, runs 13-30 % of its late warm-up executions at about 2.3 times
  its typical time, in streaks of 10-22 consecutive executions; q12 and q17 do so for 7-16 % of
  their executions;
- the measured window is 30 executions, about 80 ms for q11, so one streak decides a fork's
  median: the slow q11 forks had 19-26 slow executions out of 30 in the measured window, after a
  fast end of warm-up;
- over the second half of warm-up plus the measured runs (thousands of executions per fork), the
  fork medians agree within 4-8 % for every target in both trees.

So two problems remain. First, the per-fork median of a short query samples too little time, and
every 1-worker fork spread since change 104 carries this. Second, the engine has intermittent slow
streaks inside one JVM, whose cause was unknown when this change was proposed (design D2 found it:
the JIT compile tail).

## What Changes

- **Measured window by time:** a fork measures until it has both the configured runs and a
  minimum measured time (new runner option, kits at 5 s), so a fork median spans many streaks
  (design D1).
- **Streak facts:** the result records per fork the share of measured runs above 1.5 times the
  fork median, and the longest such streak (design D1).
- **The q10 fork state:** q10 at SF0.1 runs whole forks at about 0.10 or 0.33 ms in both trees of
  change 135.6's gate; every slow fork recompiled `RelTableScanState.decodeNodeWindow` at C2 3-5
  times. Its cause is attributed with the streaks (design D2).
- **Attribution of the streaks:** q11 and q17 at SF0.1, one worker, with JFR execution events,
  thread CPU time, context switches and page faults per execution, and `perf` counters split by
  fast and slow executions; the cause recorded in design.md, with a follow-up change if the engine
  is responsible (design D2).

## Non-goals

- Fixing the cause of the streaks in this change.

## Capabilities

### Modified Capabilities

- `benchmark/perf-harness`: measured executions run for a minimum time; streak facts per fork.

## Impact

- `benchmark` (`BenchmarkWorker`, `RunnerOptions`, native runner parity), `benchmark/harness/remote`
  (kit settings), analysis on AWS.
