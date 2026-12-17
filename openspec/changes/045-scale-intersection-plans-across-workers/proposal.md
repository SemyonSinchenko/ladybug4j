# Proposal

Draft stub from change 013-2 (2026-12-16); the maintainer places it in the order table.

Depends on: 013-2-revisit-join-order-and-join-methods (intersection candidates, design D4).

## Why

After 013-2, LSQB q3 at SF1 runs on a plan with two intersections. At one worker it takes 0.60x the time of the
hash-join plan, below native. At eight workers it does not move: the intersection plan and the hash-join plan both
take about 2.0 s, while native takes 1.15 s. Scope: AWS host A (c7i), LSQB SF1, warm JVM in jshell, 2 rounds of 4
runs, last runs in ms:

| Plan | t1 | t8 |
|---|---|---|
| hash joins (before 013-2) | 4,541 / 4,461 | 2,002 / 2,000 |
| two intersections (013-2) | 2,704 / 2,702 | 2,032 / 1,984 |

The t1-to-t8 ratio of the intersection plan is 1.35x, against 2.2x for the hash-join plan. LSQB q2's intersection
plan is also 5–10% slower than its hash-join plan at t8, and neutral at t1.

## What Changes

1. **Attribute first.** Profile q3 at t1 and t8 (async-profiler, wall and cpu): find which part of the plan runs
   serially. Candidates are the sorted intersection builds (built once per key node before the probe), the probe's
   morsel source, and the hash joins above the intersections.
2. Parallelize what the profile shows is serial, under processor/intersect's resource and spill contracts.
3. Re-measure q2 and q3 at t1/t4/t8 against native and a same-tree noise cell.

## Impact

processor/intersect and the pipeline scheduling of its builds; no planner change.
