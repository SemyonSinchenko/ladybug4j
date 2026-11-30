## 1. Recognition and rewrite

- [x] 1.1 `binder.TimeRespectingCondition` and `BoundMatchClause.timeRespecting` (D1)
- [x] 1.2 `planner.TimeRespectingRewrite`: forms, error-free declines, the path-use fixpoint, applied in `Planner.supportedQuery` (D1, D2)
- [x] 1.3 `LogicalOperator.RecursiveExtend.timeRespecting`, carried by the optimizer's rewrites; the plan validator's untracked-walk check

## 2. Search

- [x] 2.1 `graph.TimeRespectingSearch`: level entries, merging, window pruning, nulls, reversed walks (D3, D4)
- [x] 2.2 Physical mapping: the property column per step, the runtime condition, `timeRespecting=[...]` on the explain line, declined reasons (D2, D6)
- [x] 2.3 `RecursiveExtend` time-respecting mode, level events, profile counters (D6)

## 3. Tests

- [x] 3.1 `TimeRespectingSearchTest`: hand-checked levels, merging, gap, window, nulls, reversed walks, stop, allocation budget
- [x] 3.2 `TimeRespectingPathsTest`: differential against enumerate-then-filter, declined forms, profile counters, limit
- [x] 3.3 `ValueWriterTest` for the found defect; hot-method list and contract entries

## 4. Measurement

- [x] 4.1 `benchmark/harness/remote/gate150.sh` (D8)
- [x] 4.2 Run the gate on AWS and record the results in design "Gate results"

## 5. Completion

- [x] 5.1 `checkFormat` and `check` (only the long-standing `checkDatasetManifest` fails); README order-table row; 150.1 draft for D7
