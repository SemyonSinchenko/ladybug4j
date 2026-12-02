# Tasks

## 1. Switches, gate script and base measurement

- [x] 1.1 Add the internal engine options `graph.timeRespecting.sourceBatch`, `.resultForms`, `.dominance` and `.orderedSteps` (D1), as `ExecutionOptions.TimeRespectingSettings` read by `RecursiveExtend` (the optimizer always marks the result form; the switch applies at run time); verify with an options test that unknown values fail the open and that the defaults leave change 150's results unchanged (`TimeRespectingPathsTest` green)
- [x] 1.2 Add `benchmark/harness/remote/gate150-1.sh` with the seven configurations, controls and native subset of D8, and its `make` target if a person runs it; verify a `--dry-run` lists every configuration and engine option, and a local smoke run on temporal small completes with equal checksums

## 2. Source batches (A)

- [x] 2.1 `TimeRespectingSearch`: `SOURCE` column, batch start over up to `S` sources, sort key (table, offset, source, first, last, flags), merge within one source (D2); verify with new hand-checked `TimeRespectingSearchTest` cases where two sources share a node and must not merge
- [x] 2.2 Emission buffer and counting sort by source, so rows keep (source, level, entry) order (D2); verify `TimeRespectingPathsTest` compares rows in order for batch sizes 1, 3 and the default ("Source batches", "Differential across search mechanisms")
- [x] 2.3 Batch-size rule: entry cap 2^20 with halving and doubling, limit batches starting at 1 (D2); verify with a test that lowers the cap through a package-private seam, sees a split in the profile and unchanged rows, and with the "Limit with batched sources" scenario
- [x] 2.4 `RecursiveExtend` drives batches from `forEachSource`, checks cancellation between batches, and records `TIME_RESPECTING_SOURCE_BATCHES` and `TIME_RESPECTING_BATCH_SPLITS`; verify with the "Batched sources honour the input mask" scenario and a cancellation test between batches
- [x] 2.5 Allocation: the warm-batch budget test of the modified "State-carrying walk search", tagged `allocation`, and `HotMethodSizeArchitectureTest` green; verify `./gradlew :graph:test :graph:allocationTest` passes

## 3. Result forms (B)

- [x] 3.1 Optimizer pass marking `distinct-sources` and `distinct-endpoints` after column pruning, with the allow-list of D3; `EXPLAIN` shows `form=...`; verify with plan tests for c01, c02 and c03, the `count(*)`, `sum`, `LIMIT`-below-`DISTINCT`, `SKIP` and `ORDER BY ... LIMIT` cases, and the `WHERE b.id > 5` pass-through (optimizer delta scenarios)
- [x] 3.2 Carry the form from the logical to the physical `RECURSIVE_EXTEND`; one row per passing entry for `distinct-endpoints`; early stop per source and done-source dropping for `distinct-sources`; `TIME_RESPECTING_SOURCES_COMPLETED_EARLY` (D3); verify with the "Existence stops a source early" and "Endpoints without walk copies" scenarios
- [x] 3.3 Extend the differential test to every consumer shape of 3.1 with `resultForms` on and off; verify that the query results are equal and that marked extends emit fewer rows (the "Marked extends keep query results" scenario)

## 4. Dominance (C)

- [x] 4.1 Derive the per-coordinate preference directions, including reversed walks and the normalization of unread coordinates (D4); verify with unit tests over every row of D4's table and over the conflicting order-plus-upper-gap case
- [x] 4.2 Sort by the preferred directions and run the skyline sweep per (node, source) group under marking, skipping null-valued entries, and count `TIME_RESPECTING_DOMINATED_ENTRIES`; verify with the "Window states dominate" and "Conflicting preferences need equality" scenarios and the differential test with dominance on and off

## 5. Ordered steps (D)

- [x] 5.1 `RelTableScanState`: per-bound-position ranges with inclusiveness, served through `TemporalAdjacency.rangePositions`; the fixed class A window as the case of equal ranges (D5); verify with the storage delta's "Different ranges in one batch" and "Requested columns at ranged edges" scenarios, and with the class A adjacency tests (`TemporalAdjacencyExtendTest`) unchanged
- [x] 5.2 The search computes each node's hull from its entries with saturating arithmetic and normalized interval bounds, reads every edge at level 0, and is used only with a pairwise conjunct (D5); verify with the "Fewer edges read" and "Adjacency unavailable" scenarios, plus a hand-checked range test near `Long.MIN_VALUE` and `Long.MAX_VALUE`
- [x] 5.3 Pin the adjacency for the whole search, fall back to every edge when it is unavailable at open, and report `REBUILT` or `SCAN` (D5); verify with the "Pinned for the whole search" scenario under derived-pool pressure

## 6. Wider forms (F)

- [x] 6.1 Check `DATE - DATE` at the tag (pinned source, and `liblbug` if the error text matters) and in the kernel definitions, then decide whether `DATE` gaps and windows are taken (D7); record the outcome in this design's D7; verify the decline or apply with an `EXPLAIN` test
- [x] 6.2 Recognize the `range(2, length(p))` form and `INT32` and `DATE` orders, and decline integer gaps and windows (D7); verify with the "Index form from 2", "Integer and date orders are rewritten" and "A declined form says why" scenarios
- [x] 6.3 Parameter bounds: an `INTERVAL` parameter slot on the condition, read once per execution, with a null value giving an empty result and ordered-step ranges taken from the value (D7); verify with the "Parameter window" scenario on a prepared statement run three times
- [x] 6.4 Extend the differential test to `TIMESTAMP`, `DATE`, `INT32` and `INT64` properties, parameter bounds and the index form, across every switch; verify that the whole of "Differential across search mechanisms" passes

## 7. Gate and step-kernel decision

- [x] 7.1 Run `gate150-1.sh` on AWS and record a results table in a "Gate results" section of the design, together with each mechanism's keep or remove decision under D8's rule; verify that every checksum equals base and native
- [x] 7.2 Apply the gate decision (maintainer, 2026-12-02: B and C stay on, D stays opt-in with `orderedSteps` off by default and its short lists checked before any range lookup) and edit the spec deltas to match; verify that `openspec validate 150-1-time-respecting-dominance-and-step-kernel --strict`, the "Off by default" scenario test and the remaining tests pass
- [x] 7.3 Profile c02, c05 and c08 on the kept configuration (JFR plus async-profiler), record the share of the step predicate and pairwise test, and decide the kernel by D6's ceiling; verify that the design records the share, the decision, and the profile scope
- [x] 7.4 Only if 7.3 builds the kernel: emit it from the kernel emitter's definitions, run its eager gate, and keep it only if it wins, with its decision record in `docs/not-for-humans/kernel-decisions.md` and its `support-matrix.json` entry; verify the "Generated and build-time steps agree" scenario. If it is not built, verify the "No kept kernel" scenario instead

- [x] 7.5 Regime gate (maintainer request): `benchmark/harness/remote/gate150-1b.sh` with the power-law graph of `hubgraph150-1.py`, 1 % and no filter on temporal medium, configurations A, ABC, ABCD; record it in the design's "Regime gate"; verify every checksum is equal across configurations

## 8. Completion

- [x] 8.1 Update the `supportedScope` of `TimeRespectingSearch` and `TimeRespectingCondition` in `support-matrix.json`, regenerate it and `build-manifest.json`; verify that the support-matrix check task passes
- [x] 8.2 Run `timeout 600s ./gradlew checkFormat --no-daemon`, `timeout 900s ./gradlew check --no-daemon` and `git diff --check`; verify they pass, apart from failures already present at HEAD, which are named in the report

## Workflow follow-up

- The maintainer reviews the gate table before archive; archive syncs the four deltas.
- Record the follow-ups the design names (parallel source batches, dominance across levels, a large-scale gate) as unnumbered drafts for the maintainer.
