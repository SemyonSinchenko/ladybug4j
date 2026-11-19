# Proposal

Depends on: 135-6-stabilize-jit-steady-states (design D1, which this change serves and which waits
for it); 132-2-name-per-fork-slow-modes (per-fork medians); 124-10 (the runner's process facts).

## Why

Change 135.6's D1 found that the "slow steady states" of the 1-worker cells are not slow code. They
are the C2 compile tail sharing the measured CPU:

- the runner pins the whole JVM, compiler threads included, to the single CPU of a 1-worker cell;
- C2 keeps compiling once-per-execution code (query setup, the Arrow C export, the runner's own
  result drain, operator setup and close) for 60-70 s, because that code reaches the C2 thresholds
  only after thousands of executions;
- in one recorded fork, 90 % of the slow executions overlapped a running C2 compilation, against
  1 % of the fast ones, and the slow state is about twice the fast one.

The warm-up rule ("relative spread of the last window within the bound") ends in either state.
So which state a fork's median lands in is random: q19's medians span 2.4-5.9 ms over 8 forks.
Every 1-worker number since change 104 carries this noise, and change 135.6's gate (spread below
1.3 over 8 forks) cannot be judged without fixing it. The maintainer accepted fixing it in the
harness as its own change (2026-11-18).

## What Changes

- **Compile facts per fork:** the runner records the JIT compilation time spent during warm-up,
  during the last warm-up window, and during the measured window. These come from the JVM's total
  compilation time and, where the JVM provides them, the compilation counts.
- **Warm-up waits for compile quiescence:** warm-up ends only when the spread rule holds *and* no
  compilation time accrued in the last window, or at the maximum warm-up time, which is recorded as
  not stable (design D1).
- **Room for the JIT in 1-worker cells:** proposed as design D2 (two CPUs for a 1-worker cell) and
  dropped after the D3 measurement: it made q12 bimodal and slowed the other targets by about 5 %.
- **Session warm-up maximum:** the remote kits' warm-up maximum rises from 30 s to 60 s, because a
  compile-quiescent warm-up of a 1-worker cell ends after 30-48 s.
- **Evidence:** 8-fork spreads of q11, q12, q17 and q19 before and after, on AWS (design D3).

## Non-goals

- Changing engine code to compile sooner or less (change 135.6 keeps the narrow OSR part).
- The native runner, which has no JIT.

## Capabilities

### Modified Capabilities

- `benchmark/perf-harness`: warm-up until stable also requires compile quiescence; compile facts per
  fork.

## Impact

- `benchmark` (`BenchmarkWorker` warm-up loop and result document, `RunnerOptions` help),
  `benchmark/harness/remote` (warm-up maximum), the native runner's result fields, runner tests.
