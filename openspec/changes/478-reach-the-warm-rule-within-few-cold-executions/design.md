# Design: Reach the warm rule within a few cold executions

Status: candidates 1 and 2 built as a measurement-only option (2026-12-30); the default stays the
run rule until the AWS gate (stacked session B) decides. Candidate 3 not built.

## Cause, restated

A short statement gives a region one morsel boundary per worker per execution, so one warm-up
quantum (at most 64 evaluations, 2 ms) per execution. The run rule needs 1,500 evaluations: 24
executions, whatever the batch size. The 150 ms compile margin after C2's thresholds is wall time
and passes on its own while executions run. The warm-up share (25 % of the key's interpreted time,
summed over executions) already carries over between executions; what does not is its use: an
execution spends at most one quantum of it per boundary.

## Built: `CodegenOptions.warmUp` (`RUNS` default, `WORK`, `SHARE`, `WORK_AND_SHARE`)

1. `WORK`: `StageDemand.Record.recordWarmUp` also accepts evaluations plus their rows of at least
   `WARM_WORK` = 37,500 (2.5 times `C2_WORK`, as 1,500 is 2.5 times `WARM_THRESHOLD_RUNS`) in place
   of the 1,500 evaluations. Applies to regions, operator stages and scan predicates (all go through
   `recordWarmUp`). One-row batches are unchanged: C2's invocation threshold (5,000) binds first.
2. `SHARE`: `AdaptiveRegionState.warmUp` runs further quanta at a boundary while the class is cold,
   no quantum failed and the key's warm-up time is within its share. Regions only: operator stages
   warm on claimed cold morsels under their own share (requirement "Warm-up of a published operator
   stage"), and scan predicates warm per sampled batch.

The quantum loop moved into `warmUpQuantum`; the default path runs exactly one quantum as before.
Benchmark option `codegen.warmUp` (`runs`, `work`, `share`, `work-and-share`).

## Not built

3. The JIT signal (a level-4 `jdk.Compilation` event for the stage method, 411-13 item 2): it needs
   a JFR recording stream in the engine and a mapping from compiled method to stage class; its cost
   is the open question. Re-open if neither rule above closes the gap.

## Tests

- `StageDemandTest`: quanta 20 ms apart on 2,048-row batches warm after 24 quanta under the run
  rule and 18 under the work rule; one-row batches wait for the same quanta under both.
- `AdaptiveRegionStateTest.theShareRuleSpendsTheCarriedShareAtOneBoundary`: four one-batch morsels
  of a key that spent one second interpreted run at most 4 x 64 warm-up evaluations by default and
  more under the share rule.

## Gate (stacked session B)

444's cells: compute and temporal, 4 forks x cold + 20 runs, 1 worker, plus an 8-worker twin,
against min(eager, interpreted) and the current tree (`runs`), for `work`, `share` and
`work-and-share`; warm suites within noise. The winner becomes the default and the losers are
removed; if none wins, the option is removed and candidate 3 decides.

## Gate result (session B)

Scope: AWS c7i.4xlarge host C, 2026-12-31 00:45-05:20 UTC, cpuidle C1E/C6 off, one session. Head = the working tree with 411-18, 411-11, 411-16 and 478 stacked (options at their defaults unless named); base = committed `ee405bb9` (411-17 and 444). Cold cells: 4 forks x (cold execution + 20 runs; LDBC 10 runs), 1 worker on CPUs 2-3 unless named; ratio = geomean over queries of the per-query geomean over forks. Warm cells: matrix kit windows 10 s warm-up, 3 s measure.

| Cell vs head adaptive (`runs`) | temporal first / sum20 | compute first / sum20 / last5 |
|---|---|---|
| twin (noise) | 0.989 / 1.013 | 1.020 / 1.026 / 1.034 |
| base tree | 1.005 / 0.994 | 1.033 / 0.973 / 0.992 |
| `work` | 1.011 / 1.011 | 1.019 / 1.000 / 0.992 |
| `share` | 1.004 / 0.924 | 1.010 / 0.908 / 0.791 |
| `work-and-share` | 1.007 / 0.939 | 1.038 / 0.888 / 0.750 |
| eager | 0.906 / 0.857 | 0.883 / 0.732 / 0.646 |
| interpreted | 0.909 / 0.987 | 0.964 / 0.922 / 1.004 |

Against min(eager, interpreted) on the 20-run sum: `runs` 1.169 / 1.387, `share` 1.080 / 1.260.
8 workers, `work-and-share`/`runs`: temporal 0.957, compute 0.930. A second `share` cell later
in the session differs from the first by -4% (temporal) and +2.5% (compute). LDBC SF1 cold (30
queries, 10 runs): `share`/`runs` 1.008 first, 1.008 sum. Warm suites were run at the default
(`runs`) only. `work` alone has no effect; `share` and `work-and-share` are within noise of each
other. Winner: `share` (the smaller rule). Making it the default and removing `work` and
`work-and-share` is the maintainer's decision.

## Decision after the gate (maintainer, 2026-12-31)

`share` becomes the default. `work` and `work-and-share` are removed with the work rule
(`StageDemand.WARM_WORK`) and its tests: `work` alone moved nothing, and `work-and-share` was
within noise of `share`. `runs` stays selectable as the measurement control
(`codegen.warmUp=runs`). Scope of the default: cold 20-run totals of the temporal and compute
suites at 1 worker on AWS c7i (0.924 and 0.908 of `runs`), neutral on cold LDBC SF1 (1.008); the
warm suites of this session ran at `runs`. Re-open if a warm suite regresses under `share`.
