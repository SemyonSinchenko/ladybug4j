# Proposal

Draft stub from change 046 (2026-12-18); the maintainer places it in the order table.

Depends on: 046-cost-lookup-joins-with-index-access (design D1, D2).

## Why

046 measured a plan-time lookup join over a filtered inner with a fair prototype (index-served equalities
excluded). It wins when the real outer is small and loses when it is not, and planning cannot tell which. Scope:
host A (c7i.4xlarge, C1E/C6 off), LDBC SF1, warm (8 s warm-up, 8 s measured), 2 interleaved rounds:

- Wins with at most about 100 probes: q04 (28 probes) 0.40x at 1 worker and 0.56x at 8; q29 (17) 0.66x and 0.53x;
  q06 (20) 0.90x and 0.67x; q25 (99) 0.88x and 0.79x.
- Losses from about 700 probes: q16 (754) 2.4x, q18 (920) 1.5x, q02 (2,364) 5.3x and 6.4x, q12 (3,229) 1.4x and
  4.9x.
- q02 and q29 have the same estimated outer (1,014 probes) and real outers of 2,364 and 17.

In the hash-join plan of q04, the masked probe-side scan (0.083 ms) costs about what the 28 lookups cost
(0.079 ms). The rest of the gap (0.216 against 0.096 ms) is the hash join's fixed cost: a second pipeline, a
246 KB join table for 28 rows, the semi masker and the probe.

The decision needs the exact size of the small side, which the engine has at run time: a hash join's build side
is complete before its probe pipeline starts (q04: 28 rows; its semi mask holds the same 28 offsets).

## What Changes

1. When a hash join's build is complete and holds at most a calibrated number of rows, and its probe side is a
   node scan joined on its internal ID (with filters or pushed predicates above it), look the build's keys up in
   the probe's node table instead of scanning, and probe the hash table with the looked-up rows. Alternatively,
   skip the hash table and emit build rows joined with their looked-up properties.
2. Calibrate the threshold from the per-probe cost (046: about 1 us per one-row read, plus the batch handed on)
   against the masked scan's cost per window and the hash join's fixed cost.
3. Measure q04, q29, q06, q25 and the losing queries of 046 D1, LDBC SF1 and LSQB SF1, at 1, 4 and 8 workers,
   against native and a same-tree noise cell.

## Impact

processor (hash join build and probe, node-scan source), a run-time switch with its own counters in PROFILE, and
pipeline-runtime if the probe pipeline is reshaped at run time.
