# Tasks

## 1. Attribution

- [x] 1.1 Map what exists after change 135.1 and profile the target shapes on AWS on that tree (design D1, D2).
- [x] 1.2 Present D2-D4 to the maintainer; record the answers (scope of relation predicates, neighbour aggregates, raising predicates, decode cost).

## 2. Steps (design D3)

- [x] 2.1 Step 1, survivor values compacted, not decoded again (`RelTableScanState.applyRowFilter`, `compactDecodedSlots`); `RelScanRowFilterTest` two-stage and null cases.
- [x] 2.2 Step 2, owned extend predicates: the mapper drops the owned filters, the extend always applies them, `EXPLAIN` lists them; goldens; differential tests against the unfused plan (both directions, several tables, hubs, empty lists, nulls, a raising filter above).
- [x] 2.3 Step 3, generated extend predicate kernel: implemented and gated, no win (eager temporal 1.05, fan-out 1.00); reverted (design D5).
- [x] 2.4 Allocation-budget test for steady-state extend batches with owned predicates.

## 3. Gate

- [x] 3.1 AWS gate per step against the tree before it in one session (fan-out filter cells, typed `extend`, temporal-medium a01-a03 and a06, LDBC SF0.1 and SF1); keep or revert; results in design.md.
- [x] 3.2 Run `checkFormat`, `check`, `git diff --check`.

## 4. Archive

- [x] 4.1 Regenerate `support-matrix.json` and `build-manifest.json`; archive with the deltas synced.
