# Proposal

Depends on: 135-6-1-measure-steady-state-over-time (time-based measured windows, so whole-fork
states are no longer confused with compile bursts); 135-6-stabilize-jit-steady-states (gate data).

## Why

After change 135.6.1 the remaining fork-to-fork differences are whole-fork steady states: a JVM
settles into one speed for its whole run.

- q10 (LDBC SF0.1, one worker): forks settle at about 0.10 ms or about 0.33 ms. Change 135.6's gate
  had 3 of 8 base forks and 6 of 8 change forks slow. Four forks recorded with JFR and compilation
  logs were all fast.
- q12 (adaptive): most forks settle at 1.23-1.45 ms, but some at 0.91-1.15 ms. That was one of 8 in
  change 135.6.1's gate and two of 8 base forks in change 135.6's gate. A faster state that some
  JVMs find is a speed every JVM could have.

Neither is the compile tail: the slow (or fast) state holds for the whole fork, with a slow share
of 1.0 in q10's slow forks. Change 135.6's suspect for q10 (`RelTableScanState.decodeNodeWindow`
recompiled at C2) also happens in fast forks.

## What Changes

- **Reproduce without observers:** 16 forks each of q10 and q12 with `-XX:+PrintCompilation` only
  (cheap), to measure how often each state occurs without JFR (design D1).
- **Find the discriminator:**
  - compilation logs of slow and fast forks, compared for the hot methods' inlining trees, C2
    versions and uncommon traps;
  - `perf stat` per fork (instructions per execution, IPC, cache and TLB misses), so a state that
    executes different code is told apart from one that executes the same code more slowly
    (design D1).
- **Fix or record:** where the cause is code shape (a profile-dependent compilation of an operator
  method), restructure that method under the 135.6 rule, with a guard test. Otherwise record the
  cause and close the question (design D2).

## Non-goals

- The compile tail (change 135.6.1 measures around it; change 135.9 shrinks it).

## Capabilities

### Modified Capabilities

- `benchmark/perf-harness`: C2 compilations of generated stages are counted for hidden-class names
  (a runner defect this change found; no operator method was found to restructure, design
  Results).

## Impact

- Analysis on AWS; `benchmark` (`BenchmarkWorker.STAGE_CLASS`) and its test.
