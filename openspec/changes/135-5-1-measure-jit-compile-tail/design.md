# Design

## Context

Change 135.6, design D1: AWS hosts A and B, 8 forks per query with OSR off and compilation logs;
`perf stat` per fork; one local fork recorded with JFR on one clock (query events, compilations,
deoptimizations). Data: `.agents-memory/135-6`.

## Decisions

### D1. Quiescence from the JVM's own counter

The runner reads `CompilationMXBean.getTotalCompilationTime()` (milliseconds, all compiler threads)
before and after each warm-up window.

- A window is quiescent when that total did not grow during it.
- Warm-up ends when, after the minimum time, the last window is both within the spread bound and
  quiescent.
- At the maximum warm-up time it ends regardless, and the result records which condition failed:
  `spread`, `compilation`, or both.

The total includes C1 compilations, which are short. A window of the existing size during which
only C1 compiled for under 1 % of its duration still counts as quiescent, so that a stray C1
compile of runner code does not keep warm-up running.

The result records per fork:
- the compilation time during warm-up and during the measured window;
- the C2 compilation count during the measured window, when JFR or the JVM exposes it, else absent.

### D2. A spare CPU for 1-worker cells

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
