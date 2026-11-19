# Proposal

Depends on: 135-5-1-measure-jit-compile-tail (compile-quiescent warm-up), 135-6-1-measure-steady-state-over-time
(time-based measured windows). Requested by the maintainer on 2026-11-19, from change 135.9's first gate.

## Why

Change 135.9's first gate ran `q03h` on one CPU. Most forks of the change ended warm-up at the
10 s minimum and then had 6.5-10.8 s of JIT compilation inside their measured window, so their
medians (250-430 us) measured the compiler, not the engine. Fully warmed forks of the same jar ran
114-130 us, against base's 181-196 us.

The JVM's total compilation time grows only when a compilation completes. On one CPU, single C2
compilations last up to about 0.6 s of wall time. Several of them can overlap and leave a whole
second without a completion, which the one-second quiet span of change 135.5.1 takes for the end
of compilation.

## What Changes

- **Longer quiet span:** warm-up ends only after three seconds with at most 30 ms of compilation
  (1 % of the span), instead of one second with 10 ms.
- **Longer kit warm-up minimum:** the kits' runner cells warm up for at least 20 s instead of 10 s
  (`checkpoint.MEASURE`, `GATE_MEASURE`, `scale_map.MEASURE`). In change 135.9's gate, fully warmed
  forks ended warm-up after 21-25 s.
- **Evidence:** change 135.9's second gate, run with this runner, records the measured-window
  compile time of every fork (design D1).

## Capabilities

### Modified Capabilities

- `benchmark/perf-harness`: the quiet span of compile-quiescent warm-up.

## Impact

- `benchmark` (`BenchmarkWorker` constants, help text, one runner test), `benchmark/harness/remote`
  (kit settings).
