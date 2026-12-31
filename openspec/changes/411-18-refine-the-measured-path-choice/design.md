# Design: Refine the measured path choice

Scope: two of the proposal's candidates, each with a measured cause; the rest stay in the proposal
for a later part (see "Not taken"). Draft 446's fix is item 1. Gated with the stacked codegen
session (411-18, 411-11, 411-16, 478; joint-gate exception of 2026-12-30).

## 1. The first timed batch of each path in a worker's execution is a warm-in

Cause (446, AWS c7i host C, Session A, types-medium `i8-filter-10`, 8 workers): adaptive ran the
generated predicate only on 3 explored morsels (192 batches) at 4.4 us per timed batch against
3.6 us interpreted, while eager implies about 2.3 us per batch steady, so adaptive stayed
interpreted (3.7 ms against eager 2.95 ms). Run 0 had reached C2 40 ms after the region compile, so
the JIT is not the cause. `MeasuredStageTap` times batch 0 of each path (`pathBatches` starts at 0)
and then every 16th, and a tap lives for one worker's execution: `ScanPredicateFilter.open` creates
it, and its first switch to the generated path creates a new `GeneratedScanPredicate` whose scratch
lease is fresh native memory (first touch on the first batch). With 64 batches per morsel, one of
the four generated samples of an explored morsel is that first call. `AdaptiveRegionState` has the
same schedule and is also per worker and execution.

Rule: the first timed batch of each path in a tap or region state still counts for the compile
demand, the cold warm-up and the profile, but not for the path choice; the second batch of each
path is timed too, so a path still gets its first counted sample at its second batch (one extra
clock pair per path and execution). Both paths get the rule, because the interpreted evaluators are
per execution as well.

Rejected: keeping generated instances per worker across executions. Their scratch is execution
region memory, which must not outlive the execution (memory contract), and the instances would
need a cache keyed by worker and statement; the warm-in rule removes the bias without either.

## 2. The averages decay once per morsel, not once per flush

Cause (proposal; LSQB q2, laptop container, 1 worker, base tree, one measured run): the
`INTERSECT_BUILD` stage of q2 runs one-row batches, about 127,000 per morsel, so a morsel is about
124 flushes. `PathChoice` decayed a path's sums by 0.9 on every flush, so each average held about
its latest morsel only. Per batch the two paths measured close (interpreted 260 ns, generated
270 ns, inside or near the 3 % margin) and morsels differ in cost, so the preference flipped
(switched back 5 times in one execution) and 52 % of batches ran generated; adaptive took 1,916 ms
against interpreted 1,708 ms. The proposal's gate run 3 on AWS had q2 at 1.05 of interpreted.

Rule: `PathChoice.add` decays only on a flush that ends a morsel (the tap's and the region's flush
at a morsel boundary and at close); flushes every 1,024 batches inside a morsel only add. Each
average then spans about ten morsels of its path.

A later local rerun of both trees under heavy external load (load average 11) gave per-batch times
that flipped between runs; it decides nothing, and the AWS gate is the decision.

## Not taken (stay open in the proposal's list, with their status)

- Exploration bounded by a time share: no measured case yet.
- Averages split by an exact batch fact (selection form, count): no measured case yet.
- Per-planned-form memory, kernel flavours as variants (411-15 owns the vector flavour), reasons
  for switches in the profile.

## Tests

- `OperatorStageTest.theFirstCallOfANewStageIsNotGivenToThePathChoice` (1 and 4 workers).
- `PathChoiceTest.flushesInsideAMorselAddWithoutDecay`,
  `PathChoiceTest.oneCheapMorselOfManyFlushesDoesNotOutweighEarlierMorsels`.
- Existing exploring-morsel tests updated: each path spends one more morsel (its warm-in) before
  its first counted sample in one-batch-per-morsel tests.

## Gate (stacked session B)

AWS c7i, cpuidle C1E/C6 off, one host. Head = this change, base = the merged tree before it
(`ebb997c4` or later; 439's short-walk unrolling is on in both).

- 446 cells: types-medium `i8-filter-10`, `u8-filter-10`, plus `f`/`d`/`i32`/`dt` `-filter-10`
  controls, at 1 and 8 workers, adaptive head and base, eager and interpreted, 3 rounds. Pass:
  i8/u8 at 8 workers within 1.05 of eager; no control above 1.03 of base.
- q2 cell: LSQB SF1 q2, 1 worker, adaptive head and base, interpreted; 3 rounds. Pass: within 1.03
  of interpreted.
- Regression: LDBC SF1 and LSQB SF1 adaptive head against base, 1 worker, 2 rounds; geomean within
  1.02, no query above 1.05 beyond a HEAD-vs-HEAD noise cell.
- Profile counters of one measured run per cell: generated share and switches back.

## Gate result (session B)

Scope: AWS c7i.4xlarge host C, 2026-12-31 00:45-05:20 UTC, cpuidle C1E/C6 off, one session. Head = the working tree with 411-18, 411-11, 411-16 and 478 stacked (options at their defaults unless named); base = committed `ee405bb9` (411-17 and 444). Cold cells: 4 forks x (cold execution + 20 runs; LDBC 10 runs), 1 worker on CPUs 2-3 unless named; ratio = geomean over queries of the per-query geomean over forks. Warm cells: matrix kit windows 10 s warm-up, 3 s measure.

| Cell | Result | Pass |
|---|---|---|
| types-medium 8 workers, head/base, six filters | 0.994 | |
| i8 / u8 filter-10, 8 workers, head/eager | 1.301 / 1.264 (base 1.315 / 1.231) | no (1.05) |
| controls d / dt / f / i32, head/base | 0.937 / 1.024 / 0.984 / 1.008 | yes (1.03) |
| types-medium 1 worker, head/base | 1.008 | |
| LSQB SF1 q2, 1 worker, head/interpreted | 1.112 (base 1.071; head/base 1.039) | no (1.03) |
| LDBC SF1 regression, head/base (twin/head) | 0.997 (1.000), no query above 1.05 | yes |
| LSQB SF1 regression, head/base (twin/head) | 1.008 (0.995) | yes |

q2's `INTERSECT_BUILD` #9, measured run: base mixes paths (5 switches back; 1.84 M batches
interpreted at 0.32 us, 1.97 M generated at 0.33 us). Head no longer mixes: one exploring morsel,
no switch back, 131 K batches interpreted at 0.29 us and 3.68 M generated at 0.34 us. The change
ends the mixing but keeps the generated path although its own profile totals favour interpreted by
about 15%. Not yet explained: the choice compares sampled times after the warm-in exclusion, not the
profile totals. The 446 filters are unchanged against base. Both decision cells fail; the regression
passes. Decision for the maintainer.

## Cause of the q2 lock-in (local, 2026-12-31)

Found with logging of every `PathChoice` update in a scratch copy (laptop container, LSQB SF1 q2, 1
worker, adaptive; times there are noisy, the order of events is not):

- The per-morsel decay never runs for q2's `INTERSECT_BUILD`. `add` decays only when the flush that
  ends a morsel carries timed samples. A q2 morsel is exactly 128 x `FLUSH_BATCHES` (131,072
  one-row batches), so the periodic flush at its last batch empties the window and the boundary
  flush adds nothing: 9 decays in a whole fork, all from the execution's 21-batch tail. The
  per-morsel `settled` report to the stage profile is skipped the same way.
- Morsel 0 runs interpreted before the stage exists, while the interpreter's own code is still
  warming up (4,884 ns per timed batch falling to about 1,100); its 16,384 samples become the
  interpreted history (734.8 ns). Interpreted only gets new samples on an explore, every 32nd
  morsel, and a path's sums decay only on its own flushes, so even a working decay would fade that
  history once per explore rather than once per morsel.
- Result: every explore measured interpreted at 234-277 ns per batch against a generated average of
  305-340, yet the stored interpreted average went 734.8, 577.2, 502.2, ... 358.9 over 256 morsels
  and never fell below the generated one: no switch. Base decayed on every flush and so forgot the
  cold start, which is why it mixed instead.

Prototype (scratch copy only): `PathChoice.endMorsel()` decays both paths' sums at every morsel
boundary, whether or not the boundary flush carries samples, and reports the settled path there;
`add` no longer decays. The tap and the region state call it in `flush(true)`. With it the stored
interpreted average follows each explore (an explore at 609 ns leaves 620; the choice switches to
interpreted). Whether interpreted then wins q2 on AWS, and whether the same lock-in explains the
446 i8/u8 cells at 8 workers, is not measured.

## Rerun with the boundary decay (session B2)

AWS c7i.4xlarge host C, 2026-12-31 10:35-12:11 UTC, cpuidle C1E/C6 off. Head = the working tree
with the fix above (and 478's `share` default, 411-16 removed); base = `ee405bb9` as before.
Windows and plans as in session B.

| Cell | Result | Pass |
|---|---|---|
| LSQB SF1 q2, 1 worker, head/interpreted (3 rounds) | 1.017 (base 1.085; head/base 0.938) | yes (1.03) |
| i8 / u8 filter-10, 8 workers, head/eager (3 rounds) | 1.337 / 1.248 (base 1.320 / 1.355) | no (1.05) |
| controls d / dt / f / i32, head/base | 1.021 / 1.006 / 1.005 / 1.011 | yes (1.03) |
| types-medium six filters, 8 workers / 1 worker, head/base | 0.995 / 0.992 | |
| LSQB SF1 regression, head/base (twin/head), 2 rounds | 0.999 (0.987), no query above 1.02 | yes |
| LDBC SF1 regression, head/base, 1 round, no twin | 1.004; q03 1.10, q04 1.07, q24 1.08 | geomean yes |

q2's build now settles on the interpreted path after one generated explore (3.68 M batches
interpreted, no switch back); base still mixes (6 switches back per run). The LDBC outliers are
statements of 0.09-0.24 ms whose measured runs show no switch and no exploring morsel in either
tree, so the path choice is not active in them; both trees ran slower than in session B, whose twin
moved q04 by 1.09. Not proven noise: one round and no twin here.

The i8/u8 cells are not this bug. In both trees the scan predicate explores the generated path on
2 morsels (128 batches) per measured run at about 5.0 us per batch against 4.1 us interpreted, so it
stays interpreted, while eager (all generated) spends 26 ms of worker CPU against 33 ms
interpreted. The explore samples undervalue the generated kernel at 8 workers; that stays with
draft 446, which this change therefore does not close.
