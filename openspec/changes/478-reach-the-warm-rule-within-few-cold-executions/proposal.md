# Proposal: Reach the warm rule within a few cold executions

Status: draft stub, from change 444 (2026-12-30), item 3 of its proposal. Codegen block; may be
stacked with the neighbouring 411-N changes under the joint-gate exception.

## Why

444's attribution (AWS c7i host C, cpuidle C1E/C6 off, 4 cold forks x cold + 20 runs, 1 worker)
found adaptive slower than the best fixed mode on compute over the first 20 runs (sum: b1 1.36,
b3 1.65, m1 1.39; run 20 still b3 2.07, m1 1.69, b1 1.59), while temporal converged to 1.05-1.12.
The region class of b3's FILTER is compiled in run 0; what holds it back is the warm rule. Each
execution gives the stage about one warm-up quantum (`AdaptiveRegionState.WARM_RUNS_PER_QUANTUM` 64
runs within `WARM_SHARE` 0.25 of interpreted time), and `StageDemand` needs 1,500 warm-up runs
(`WARM_RUNS`) plus 150 ms after the C2 threshold (`WARM_COMPILE_NANOS`), so a stage with few batches
per execution is never warm within 20 executions and runs interpreted. The constants were guessed in
411-6 (approved as provisional) and 411-13's warm-signal comparison was not taken.

## What Changes (candidate, measured one at a time)

1. Count warm-up progress by work (runs plus rows, as the C2 threshold does) rather than by runs,
   so a stage over large batches is warm after fewer calls.
2. Let the warm-up share carry over between executions of the same key: interpreted time spent in
   earlier executions buys warm-up quanta in the next one.
3. Replace the fixed 1,500-run rule by a JIT signal for the stage method (a level-4 `jdk.Compilation`
   event, 411-13 item 2), if its cost with a recording stream is within noise.

## Gate

AWS, one host: compute and temporal cold forks (4 forks x cold + 20 runs, 1 worker) against
min(eager, interpreted) and the current tree; an 8-worker twin; warm suites within noise.

## Capabilities

codegen/fused-stages (modified: the warm-up and warm rule of adaptive stages).
