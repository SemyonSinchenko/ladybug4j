# Proposal: Fix losses of the measured path choice

Status: draft stub, from the gate of 411-17 (2026-12-30). Not attributed; not implemented. Consolidated on
2027-01-01 with draft 476 (the adaptive cost of many-source walks, from change 440): both are cells where
adaptive mode, the default, loses to the path it could have chosen, because the measured choice
(`PathChoice`, `MeasuredStageTap`) misjudges the paths or costs more than it saves. Case A is the original
446, case B is 476, case C is LDBC q27 from closed draft 445, case D is a fused aggregate argument from 411-12.

## Case A: narrow-integer scan predicates at eight workers

### Why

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
executions. See case C.

### What changes (candidate)

1. Attribute on one AWS host: i8/u8 at 8 workers, adaptive against eager, with the query profile
   (rows on each path per stage) and JFR; check whether the chooser prefers interpreted and why.
2. Depending on the cause: widen the timed region to include the downstream effect of the selection,
   or judge narrow-integer predicates by a different unit, or prefer the generated kernel within the
   margin when its measured cost is equal.
3. A focused gate: types-medium `*-filter-10` at 1 and 8 workers, against interpreted and the
   411-17 tree.


### Evidence after 411-18 (2026-12-31)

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

## Case B: many-source walks (from 476)


The `custom/temporal` walk controls run slower in adaptive mode than interpreted. AWS c7i.4xlarge,
temporal-medium (10 M transfers), 8 workers, one session, the recursive form (`UnrollShortWalks`
off):

| query | interpreted, single-process probe, warm | adaptive, matrix cell, warm median |
|---|---|---|
| c02_paths_k2_count_ctl, serial sources | 5.8 s | 8.0-8.1 s (gates of 438-441 and 440) |
| c02_paths_k2_count_ctl, source-parallel (440) | 1.1 s | 2.8 s |
| c05_paths_k3_count_ctl, source-parallel (440) | 3.0 s | 4.3 s |

The walks run one million sources with small frontiers, so the step predicate
(`r.amount >= 15000.00`) is evaluated in about 1.7 M edge-step calls of a few rows each. A per-call
cost of the adaptive path (the measured choice between the interpreted and generated step, its
timing, or warm-up quanta) would show exactly there. The two harnesses also differ (probe vs
runner), so the first step is a like-for-like measurement.

### What changes (candidate)

Attribute the gap (JFR, the per-region path-choice counters) on the same runner in both modes; then
either batch the choice per source run or per morsel of sources instead of per edge-step call, or
fix whatever the attribution shows.

### Gate

AWS temporal-medium walk controls in both modes, 1 and 8 workers; LDBC-shaped variable-length
queries unchanged.

## Case C: LDBC q27

From closed draft 445 (2026-12-30): q27's generated paths were 1.07-1.10 of interpreted in one session
(0.82 adaptive, 0.80 eager against 0.76 interpreted). Check it under the fix of case A.

## Case D: a fused aggregate argument that loses

From 411-12 (2027-01-01, 411-2's gate, AWS c7i host C, JDK 25, 1 worker, warm, types-small): a fused
`sum` of 16 fallible terms (`sum-k016`, a 5,524-byte `reduce0`) runs 73.4 ms in adaptive mode against
52.4 ms interpreted, and adaptive never switches back to the interpreted path. Suspected, not verified:
the fused argument is evaluated in the aggregate update, outside the region's timed call, so the
measured choice sees the generated region as cheaper than it is. Attribute by timing the update with
and without fused arguments.

## Order

Attribute A, B and D first on one AWS host (the compute workload of 442 as the control set); fix each
by what its attribution shows; gate each case on its own cells plus LDBC and LSQB within noise.

## Scope

The measured path choice (`MeasuredStageTap`, `PathChoice`, `ScanPredicateFilter`, the recursive step's
choice); no change to the operator-stage choice unless the attribution shows the same cause there.
