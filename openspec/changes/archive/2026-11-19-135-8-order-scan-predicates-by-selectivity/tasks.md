# Tasks

## 1. Statistics facts

- [x] 1.1 D1: check whether the relationship directions' `TableStatsMetadata` hold ranges and distinct counts for relationship properties (temporal `small`, LDBC SF0.1, CSR fixtures); pin the fact (a storage test, since the CSR manifest is generated); choose the persisted or the chunk-metadata source (chunk metadata).

## 2. Timestamp literals (step 1)

- [x] 2.1 D4: `CardinalityEstimator.literalToDouble` converts timestamp literals in their physical unit; native estimate case with a timestamp range in the optimizer fixture manifest; parity and plan goldens updated where native's order changes.

## 3. Stage order (steps 2 and 3)

- [x] 3.1 D2: stage-order helper over the estimator's per-conjunct selectivity; `ScanPredicates.of` orders by cost class, estimated pass fraction (column-range groups adjacent), application order.
- [x] 3.2 D1: relationship property statistics in the planner statistics, used only by the helper (D3); no change to logical estimates (parity tests unchanged).
- [x] 3.3 Tests: unit tests for the order (range group, ties, string class, missing statistics, parameters); differential tests of node scans and extends against application order with nulls, hubs, empty lists and both directions; `EXPLAIN` goldens; allocation budgets unchanged.

## 4. Measurement

- [x] 4.1 D5 AWS gate per step against the tree before it (temporal `medium`, typed extend, fan-out, LDBC SF0.1 and SF1; native `a01`); keep or revert each step; numbers into design.md.

## 5. Gates and archive

- [x] 5.1 Run `checkFormat`, `check`, `git diff --check`; regenerate `support-matrix.json` and `build-manifest.json`; archive with the deltas synced.
