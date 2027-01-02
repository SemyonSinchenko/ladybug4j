# Design: Degree moments, closure samples and negated edge density on by default

## Decision

`DegreeMomentEstimates`, `ClosureSampleEstimates` and `NegatedEdgeDensity` become built-in rules on
by default, switched off by name. The maintainer decided on 2027-01-01 that moments become a default
only together with closure samples (part B of the proposal); the gate below measured that pair and
the pair with the density rule, and the triple wins the corpus. `EmptyListCosts` stays opt-in
(EMPTY_LIST_DECISION).

Part A of the proposal (sample the negated edge's share for LSQB q8) is not built: with the three
rules q8 is 1.08x (8 workers) and 1.09x (1 worker) the old default, down from 1.66x and 1.49x
without the density rule, and the remaining gap is not attributed. It moves to draft
`536-perf-execution-planner-optimizer-sample-negated-edge-shares`.

## Gate

Scope: AWS c7i.4xlarge (16 vCPUs, 32 GiB), C1E and C6 off, workers pinned to CPUs 2-9; warm,
adaptive, 4 rounds of one fork per cell, 10-20 s warm-up, 3-15 s measurement; median of round
medians, ratio to the old default (`MaskedCorrelatedDomains` and the other rules on by default
before this change), with a noise twin of the old default. Queries: those whose SF1 plans the rules
change. LSQB SF1 (`hf-lsqb-sf1`), LDBC SNB SF1 regression queries and shapes (`ldbc-snb-sf1`),
benchmark-project SNB queries on the benchmark-project schema at SF1. `mc` is moments and closure
samples, `mcd` adds `NegatedEdgeDensity` (the new default).

| query | old default (ms) | noise | mc | mcd |
|---|---|---|---|---|
| lsqb-q3 t8 / t1 | 348 / 2,323 | 1.02 / 0.99 | 0.43 / 0.43 | 0.42 / 0.44 |
| lsqb-q4 t8 / t1 | 22.1 / 161 | 0.99 / 1.00 | 1.85 / 1.84 | 1.84 / 1.86 |
| lsqb-q8 t8 / t1 | 1,305 / 8,616 | 1.00 / 1.00 | 1.66 / 1.49 | 1.08 / 1.09 |
| LSQB geomean t8 / t1 | | 1.00 / 1.00 | 1.10 / 1.06 | 0.95 / 0.96 |
| LDBC regression q01 q07 q21 q23 q26 q27, geomean t8 / t1 | | 1.00 / 0.99 | 0.61 / 0.61 | 0.61 / 0.61 |
| LDBC shapes ic03 ic04 ic05 ic06 ic09 ic12 bi06, geomean t8 | | 1.01 | 0.56 | 0.56 |
| benchmark SNB (11 queries), geomean t8 | | 1.00 | 0.81 | 0.82 |

LDBC regression per query at 8 workers (mcd): q01 0.62, q07 0.24, q21 1.05, q23 0.71, q26 0.57,
q27 0.79. Shapes (mcd): ic03 0.38, ic04 0.56, ic05 0.47, ic06 0.62, ic09 0.83, ic12 0.48, bi06
0.71. Benchmark SNB (mcd): bi10 0.17, bi13 0.47, bi14 1.02, bi16 7.99, bi18 0.74, bi2 0.92, bi3
0.66, bi4 0.83, ic4 1.06, ic6 0.97, is3 0.45. bi17 failed in every cell, the old default included,
with the query memory limit (draft `537-bug-runtime-processor-benchmark-bi17-memory-at-sf1`); ic12
failed in every cell in the runner's checksum of a list column (draft
`540-chore-benchmark-benchmark-checksum-list-columns`). Checksums agreed across cells for every
other query.

Losses kept with the default: lsqb-q4 1.85x (EMPTY_LIST_DECISION) and bi16 7-8x, 9 ms to about
65 ms. A single-process timing on the same host (15 runs, plan cache off) attributes bi16 to
moments alone (old default 69 ms, moments 134 ms, closure samples 71 ms, both 132 ms): moments
build the first `MATCH`'s `message1` hash table from an unmasked scan of every `HAS_CREATOR` edge
instead of the tag-masked one; draft `541-perf-execution-planner-optimizer-mask-builds-under-degree-moments`.

Cold cost (same host, one process per run, open, first and second execution): bi16 on the SNB
database 2.1-2.3 s first execution with the old default and 2.55 s with moments and closure
samples; LSQB q3 2.35 s and 2.13-2.16 s. Open time is unchanged (about 230 ms): the statistics are
collected at a table's first prepare.

What would reopen the decision: a corpus query whose plan the rules change getting slower than the
old default by more than bi16 or q4 on another host class, scale or worker count; a gate on SF10;
or a memory-constrained deployment where the statistics passes are routinely denied.

## Robustness the default needs

Two defects of the opt-in path surfaced when the rules became default, and both are fixed here:

- A collection running while the database closes leaked the leases of its moment pass: storage
  close did not wait for it, and the database scope reported the pass's decode scratch as leaked
  (`ClientSessionTest.aPrepareRacingTheCloseOfAnOwnedDatabaseLeavesNoHandleBehind` under the new
  default). Storage close now marks the collector closed and waits, at most the collector's lock
  wait, for a running collection.
- A moment pass, cycle sample or seed sample denied by the memory budget or a query limit failed
  the statement, where the same statement without the rules planned on native estimates (a denied
  index rebuild already degrades to a scan). These statistics only refine estimates, so a denied
  pass now leaves its statistic out for that statement, uncached, and the next collection computes
  it again. Tests with deliberately tiny budgets (`DatabaseMemoryTest`, `ConnectionCloseTest`,
  `PlanCacheTest`) pass again unchanged, except the admission test that calibrates its budget on
  one query's execution, which now switches the two statistics rules off.
- Not fixed: the Python TUI tests that hold the whole budget with an `EXECUTION` holder and expect a
  query to wait for it found the page cache at 0 frames and failed the query on its first page
  with the two statistics rules on; the test helper (`python/tests/_blocking.py`) switches them
  off, and the unattributed cause is draft
  `538-bug-runtime-memory-main-statistics-passes-starve-the-page-cache`.

Tests that isolate one rule's plan change against "the default" now use the default rules without
the three estimate rules (`PlannerFixtures.nativeEstimateRules()`); the triangle case that reads
struct properties through an intersect switches moments and closure samples off, since under them
the small triangle closes with a hash join.
