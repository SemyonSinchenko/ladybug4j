# Proposal: Choose narrow-integer predicate kernels at eight workers

Status: draft stub, from the gate of 411-17 (2026-12-30). Not attributed; not implemented; unplaced.

## Why

In the 411-17 gate (g417, AWS c7i host C, cpuidle C1E/C6 disabled, types-medium, three rounds), the
measured path choice for scan predicates removed every 8-worker loss of the always-generated
predicate of 411-32, but lost two of its 8-worker wins:

| query, 8 workers | interpreted (ms) | 411-32 adaptive (ms) | 411-17 adaptive (ms) |
|---|---|---|---|
| i8-filter-10 | 3.80 / 3.70 / 3.71 | 2.94 / 2.89 / 2.89 | 3.77 / 3.78 / 3.84 |
| u8-filter-10 | 3.69 / 3.76 / 3.73 | 2.86 / 2.84 / 2.84 | 3.82 / 3.89 / 3.76 |

At 1 worker 411-17 keeps the win (i8 0.885, u8 0.925 of interpreted, as 411-32). Both paths are timed
over the same predicate call in `ScanPredicateFilter`, so at 8 workers the chooser sees no per-row
advantage for the generated kernel, while end to end it is 23 % faster: the win lies outside the
timed region (candidates: the selection the kernel writes and its cost downstream, memory traffic of
the 1-byte column shared by 8 workers, or timing overhead at 8 workers). The maintainer accepted 411-17
with this follow-up.

## What Changes (candidate)

1. Attribute on one AWS host: i8/u8 at 8 workers, adaptive against eager, with the query profile
   (rows on each path per stage) and JFR; check whether the chooser prefers interpreted and why.
2. Depending on the cause: widen the timed region to include the downstream effect of the selection,
   or judge narrow-integer predicates by a different unit, or prefer the generated kernel within the
   margin when its measured cost is equal.
3. A focused gate: types-medium `*-filter-10` at 1 and 8 workers, against interpreted and the
   411-17 tree.

## Scope

Scan-predicate path choice (`MeasuredStageTap`, `PathChoice`, `ScanPredicateFilter`); no change to the
operator-stage choice unless the attribution shows the same cause there.
