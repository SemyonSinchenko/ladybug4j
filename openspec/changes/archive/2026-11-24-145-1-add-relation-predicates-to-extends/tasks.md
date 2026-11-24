## 1. Decisions

- [x] 1.1 Settle with the maintainer the guard rule, the bound-side scope and the per-parent evaluation, and record them in the design (2026-11-24)
- [x] 1.2 Draft change 159 for relation predicates across groups (sibling lists, planner choices) and leave its place in the order table to the maintainer

## 2. Storage and processor

- [x] 2.1 Add `ServedParentRuns` and the parent-reading stage protocol to `ScanRowFilter`; fill the runs in the native and in-memory relationship scans
- [x] 2.2 Admit bound-side values in the mapper's ownership check, record their inputs on the candidate, and evaluate parent-reading stages per run in `ScanPredicateFilter`
- [x] 2.3 Accept flat bound-side inputs in generated predicate stages and run them per parent range

## 3. Tests

- [x] 3.1 Storage tests of the runs over multi-parent windows, hubs across windows and earlier-stage drops
- [x] 3.2 Mode differential tests over bound-side stages (nulls on both sides, empty lists, hubs, both directions, raising stages behind bound-side guards), EXPLAIN pins for a05 and b01, and the updated guard scenario
- [x] 3.3 Allocation-budget tests for bound-side stages in interpreted and eager modes

## 4. Measurement and finish

- [x] 4.1 AWS session: temporal medium a05, b01, b02 and controls, interpreted and eager, against native; record the results in the design
- [x] 4.2 Regenerate `support-matrix.json` and `build-manifest.json` if they change; run the repository gates
