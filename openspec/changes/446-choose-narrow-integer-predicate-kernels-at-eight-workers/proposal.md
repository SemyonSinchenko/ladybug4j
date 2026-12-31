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

**Session A note (AWS c7i host C, cpuidle C1E/C6 off, 2026-12-30, 2 rounds, 8 workers):** the loss
holds on one host (i8: base 411-32 2.93 ms, adaptive 3.7, interpreted 3.9; u8: 2.89, 3.9, 3.8). JFR
of one measured i8 run: the generated predicate ran only on 3 explored morsels (192 batches) at
4.4 us per batch against 3.6 us interpreted (4,691 batches); eager implies about 2.3 us steady. Run 0
reached C2 40 ms after the region compile, so it is not the JIT. Hypothesis: `MeasuredStageTap`
times batch 0 of each path per tap (`pathBatches` starts at 0, `TIME_EVERY` 16), and the tap and the
generated instance are created per worker per execution, so 1 of 4 generated samples is a first
call. Candidate fix: skip the first sample of a fresh instance, or keep instances per worker across
executions. Also from closed draft 445: LDBC q27's generated paths were 1.07-1.10 of interpreted in
the same session (0.82 adaptive, 0.80 eager against 0.76); check it under the same fix.

## What Changes (candidate)

1. Attribute on one AWS host: i8/u8 at 8 workers, adaptive against eager, with the query profile
   (rows on each path per stage) and JFR; check whether the chooser prefers interpreted and why.
2. Depending on the cause: widen the timed region to include the downstream effect of the selection,
   or judge narrow-integer predicates by a different unit, or prefer the generated kernel within the
   margin when its measured cost is equal.
3. A focused gate: types-medium `*-filter-10` at 1 and 8 workers, against interpreted and the
   411-17 tree.


## Evidence after 411-18 (2026-12-31)

411-18 excluded each path's first timed batch per worker execution and made both paths decay at
every morsel end; neither moved these cells. AWS c7i host C, cpuidle C1E/C6 off, types-medium,
8 workers, 3 rounds (session B2): adaptive / eager i8 `filter-10` 1.337, u8 1.248 (the tree before
411-18: 1.320 / 1.355). In both trees the scan predicate explores the generated path on 2 morsels
(128 batches) per measured run at about 5.0 us per timed batch against 4.1 us interpreted and stays
interpreted, while eager (generated throughout) spends 26 ms of worker CPU against 33 ms
interpreted. So the explore samples undervalue the generated kernel at 8 workers; the decay and the
warm-in batch are ruled out as the cause. Next suspects: explore morsels run on cold caches or a
not-yet-C2 kernel (the explore is the only time the generated path runs), and the per-batch clock
pair at 64-batch morsels.

## Scope

Scan-predicate path choice (`MeasuredStageTap`, `PathChoice`, `ScanPredicateFilter`); no change to the
operator-stage choice unless the attribution shows the same cause there.
