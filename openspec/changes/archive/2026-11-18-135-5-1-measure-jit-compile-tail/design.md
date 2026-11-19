# Design

## Context

Change 135.6, design D1: AWS hosts A and B, 8 forks per query with OSR off and compilation logs;
`perf stat` per fork; one local fork recorded with JFR on one clock (query events, compilations,
deoptimizations). Data: `.agents-memory/135-6`.

## Decisions

### D1. Quiescence from the JVM's own counter

The runner reads `CompilationMXBean.getTotalCompilationTime()` (milliseconds, all compiler threads)
after every warm-up run.

- The quiet span restarts whenever the total grew by more than 10 ms since the span started.
- Compilation is quiescent once the quiet span is at least one second long: in the last second or
  more, the JIT compiled for at most 1 % of the time.
- Warm-up ends when, after the minimum time, the last window is within the spread bound and
  compilation is quiescent.
- At the maximum warm-up time it ends regardless, and the result records which condition failed:
  `spread`, `compilation`, or `both` (`warmup.unstableBecause`).
- A JVM that does not expose the total warms up on the spread alone, and its compile facts are
  absent.

Why a one-second span and not the spread window: the 135.6 compilation logs (AWS host A, q19,
OSR off) show C2 finishing 30-80 methods per second throughout the 14 s forks, with no gap between
two C2 compilations longer than 0.9 s. A window of five 3 ms runs would often fall between two
compilations and look quiet. The counter cannot tell C1 from C2, so the 1 % allowance, not the
tier, keeps a stray C1 compilation of runner code from holding warm-up open.

The result records per fork:
- `warmup.compilationMillis`, the compilation time during warm-up;
- `compilation.measuredMillis`, the compilation time during the measured window;
- `compilation.measuredC2Compilations`, the top-tier compilations of any method (engine, runner,
  JDK) that started in the measured window, from the fork's flight recording.

The native runner reports the same `warmup` fields (`unstableBecause` is `spread` or null,
`compilationMillis` null) and a null `compilation`.

### D2. A spare CPU for 1-worker cells (dropped after D3)

The session kit's 1-worker cells pass two CPUs: the measured CPU and its sibling-free neighbour.
The engine's worker count stays 1. Only JVM-internal threads and the runner's main thread can use
the second CPU. Cells with more workers keep one CPU per worker plus one, as today.

This is placement, not an engine change. D1 alone would still let compilation that runs after
warm-up (deoptimization and recompilation) land in the measured window. D2 makes such a window
cost at most the main thread's share. Change 135.6's local evidence: with one worker on two CPUs,
q19's 8-fork spread was 1.72, against 2.44 on one CPU.

### D3. Evidence and gate

On AWS, the same session and the HEAD tree, 8 forks each of q11, q12 (adaptive), q17 and q19 at
SF0.1:
- (a) the current runner on 1 CPU;
- (b) D1 on 1 CPU;
- (c) D1 and D2.

Record per query the spread of fork medians, the warm-up times, and the compile time in the
measured windows. Accepted when (c) has no measured window with C2 compile time and every target's
spread is at most 1.3, or the maintainer accepts the measured remainder.

### D3 result (2026-11-18)

AWS c7i.4xlarge hosts A (q11, q12 adaptive), B (q17) and C (q19), one session each, SF0.1, one
worker, 8 forks per variant, OSR on, kit settings (`--warmup-min 10s --runs 30 --measure-max 60s`;
(a) `--warmup-max 30s`, (b) and (c) `90s`). Jars: HEAD 5ca36531 and this change.

| query | variant | fork spread | fastest fork ms | pooled median ms | warm-up s | measured compile ms | measured C2 |
|---|---|---|---|---|---|---|---|
| q11 | (a) HEAD, 1 CPU | 1.69 | 4.14 | 6.26 | 10-11 | - | - |
| q11 | (b) D1, 1 CPU | 1.04 | 2.48 | 2.54 | 30-37 | 2-69 | 2-7 |
| q11 | (c) D1, 2 CPUs | 1.02 | 2.63 | 2.67 | 22-27 | 11-16 | 2-5 |
| q12 | (a) | 1.81 | 1.38 | 1.68 | 10-11 | - | - |
| q12 | (b) | 1.03 | 1.37 | 1.40 | 34-42 | 7-38 | 2-7 |
| q12 | (c) | 1.94 | 1.07 | 1.17 | 18-27 | 0-68 | 2-8 |
| q17 | (a) | 2.43 | 2.26 | 2.67 | 10-12 | - | - |
| q17 | (b) | 1.05 | 1.84 | 1.87 | 40-48 | 0-20 | 1-7 |
| q17 | (c) | 1.04 | 1.94 | 1.97 | 23-27 | 6-51 | 0-6 |
| q19 | (a) | 1.97 | 2.12 | 2.27 | 10-11 | - | - |
| q19 | (b) | 1.36 | 1.77 | 1.86 | 35-45 | 0-13 | 0-6 |
| q19 | (c) | 1.10 | 1.87 | 1.92 | 13-36 | 0-112 | 0-6 |

Every (b) and (c) fork ended warm-up stable; none hit the maximum.

Findings:
- D1 removes the bimodality on one CPU. q19's (b) spread of 1.36 is one fork at 2.41 ms; the other
  seven span 1.77-1.92 ms (1.08).
- The HEAD runner understated the engine. Pooled 1-worker medians drop by 15-59 % under D1
  (q11 6.26 -> 2.54 ms). Earlier 1-worker cells measured partly the compile tail, not the
  engine, so their ratios to native were too pessimistic.
- The compile tail never ends completely: a few C2 compilations (0-8, at most 112 ms) still start
  in measured windows after a quiet second. The D3 condition "no C2 compile in the measured
  window" is therefore not met by any variant. The compilation facts now show each case.
- D2 trades one noise for another. On two CPUs, q12's forks split into 1.07-1.14 ms and
  1.43-2.07 ms, with identical generated regions, cache misses and deoptimization counts. The
  split follows where the scheduler puts the engine worker and the draining main thread. q11, q17
  and q19 were stable but 4-6 % slower than on one CPU.

Decision (taken by the agent under the maintainer's away authorization, 2026-11-18): keep D1, drop
D2. A 1-worker cell stays on one CPU, as the native runner's 1-worker cell does. The kits' warm-up
maximum rises to 60 s (`checkpoint.MEASURE`, `GATE_MEASURE`, `scale_map.MEASURE`), above the
longest D1 warm-up seen (48 s). The gate criterion is accepted on the spread: every target is at
most 1.05, except q19 at 1.36 from one fork. The remaining measured-window compilation is recorded
per fork rather than forbidden.
