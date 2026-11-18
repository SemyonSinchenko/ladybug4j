# Design

## Context

How the order is set today (2026-11-18 tree):

- **Filter order.** The planner adds one filter per WHERE conjunct in native order
  (`PlanBuilder.java:240-247`). Pushdown's `reapply` (`FilterPushDownOptimizer.java:415-453`)
  stacks the filters above an operator by ascending `CardinalityEstimator.filterCardinality`.
  Ties, and every filter when there are no statistics, keep native order (`:395`): equalities
  first, then the others top-down, the first one lowest (optimizer/graph-aware "Filter pushdown").
- **Estimates.** Equality uses `1/NDV` or `0.01`. An ordered comparison of a property with a folded
  literal uses the fraction of the persisted `[min, max]`. Anything else uses `0.1`
  (`CardinalityEstimator.java:315-388`). Ranges and distinct counts come from node tables only
  (`:462-472`, `:942`; `PlannerStatisticsCollector.java:354-380`). Relationship groups carry only
  row counts, active bound nodes and maximum degree (`:425-446`). Timestamp literals give `NaN`
  (`:444`, change 124 D9), so they keep `0.1`. Native's `literalToDouble` converts them
  (`cardinality_estimator.cpp:349-385`). Native builds no storage statistics for relationship
  tables either (`planner_stats.cpp:71-110`, the REL case fills only direction statistics).
- **Scan predicates.** `PhysicalMapper.collectScanPredicates` (`:2667-2705`) walks the filters
  from the one nearest the scan upward and stops at the first conjunct that may raise.
  `ScanPredicates.of` drops nested and ID slots and stably moves predicates that read a string slot
  last (`ScanPredicates.java:40-61`). One stage per conjunct: node scans in
  `ChunkedNodeGroup.decodeFiltered` (`:454-509`), extends in `RelTableScanState.applyRowFilter`
  (`:995-1062`). A slot that an earlier stage decoded stays current (`current[]`), so a second
  stage over the same column does not decode it again.
- **Unused statistics.** `StorageMetadata.RelDirectionStorage.stats` is a `TableStatsMetadata` with
  per-column HLL and `ColumnRange` (`StorageMetadata.java:227-255`, `:424-437`), and every column
  chunk has `CompressionMetadata` min and max (`:197-210`). The planner reads neither for
  relationship properties.

`a01_window_sum_1pct`:
`WHERE t.ts >= timestamp('2024-10-01 00:00:00') AND t.ts < timestamp('2024-10-03 00:00:00') AND t.amount * 1.08 > 10000`.
All three conjuncts estimate `0.1`, so native order puts `t.amount * 1.08 > 10000` nearest the
extend. The extend's stages are amount (54 % pass), then `ts >=`, then `ts <` (together 1 %).
Native ranks its filters the same way, but native's filters run above a scan that emits every
relationship. Only our staged scans make the order matter.

## Decisions

### D1. Where relationship pass estimates come from

The first task verifies, on the temporal `medium` database, LDBC SF0.1 and the CSR fixtures,
whether the relationship directions' `TableStatsMetadata` has ranges and distinct counts for
relationship properties after a native `COPY`. It also records the result in the CSR fixture
manifest, since this is a native format fact.

- **If the persisted statistics hold them:** the planner statistics collector reads them per
  relationship table and direction, next to the existing direction statistics. They feed
  `ScanPredicates` only (D3).
- **If they do not:** the collector takes each column's range as the union of its chunks'
  `CompressionMetadata` min and max over the node groups. This costs one pass over metadata
  already loaded at open, once per database and table, and is cached with the other planner
  statistics. Distinct counts then stay unknown, and equalities keep `0.01`.

A missing or unusable range (string columns, floats whose metadata carries no range, a column
with deletions or row versions the range does not cover) leaves the conjunct with native's fixed
selectivity.

### D2. Stage order

`ScanPredicates.of` orders the candidates by:

1. **Cost class**, as now: predicates over fixed-width slots before predicates that read a string
   slot. This keeps "Scan predicates with late materialization" ("length before `CONTAINS`").
2. **Estimated pass fraction**, ascending. Each conjunct's estimate is native's selectivity
   formula (`1/NDV`, the range fraction, `0.01`, `0.1`) evaluated with D1's statistics for
   relationship properties and the existing ones for node properties.
3. **Application order**, the current tie-break.

**Column ranges.** Ordered comparisons of the same slot against folded literals form one group.
Its pass fraction is the fraction of `[min, max]` inside the intersection of their intervals, and
its members run as adjacent stages in application order. In `a01` the two `ts` comparisons
estimate a 2-day window of the column's span together. Each alone keeps a large part of the
span, so estimated separately they would rank behind amount's fixed `0.1`.

**Single conjuncts.** A conjunct that is not a property-literal comparison (`t.amount * 1.08 > 10000`,
`IS NULL`, a function of several slots) keeps native's fixed estimate. No new estimation formula
is introduced.

Owned and node-scan predicates are error-free and every filter above a node scan still applies its
conjunct, so no order changes a result or an error. The order is fixed at plan time and shown by
`EXPLAIN`. It is a physical plan choice, not an execution-time variant (the K7 rule in
`openspec/README.md`, "Accepted outcomes", change 104).

### D3. Logical estimates stay native

Relationship property statistics do not enter `filterCardinality`, join order or filter pushdown.
Native has none, and the optimizer's parity tests (`NativeEstimateParityTest`,
`BenchmarkNativePlanTest`, the optimizer fixture manifest) pin native's estimates and plans. The
stage-order estimate is a separate helper that reuses the estimator's per-conjunct selectivity
with an extra statistics source.

### D4. Timestamp literals

`CardinalityEstimator.literalToDouble` returns a timestamp literal's physical value (microseconds
for `TIMESTAMP` and `TIMESTAMP_TZ`; seconds, milliseconds and nanoseconds in their own units), as
native does. This closes change 124's D9 non-goal and is a parity fix. It can move filters over
timestamp node properties, and it gives stage order (D2) timestamp ranges. A native estimate case
with a timestamp range is added to the optimizer fixture manifest.

### D5. Steps and measurement

1. D4 (timestamp literals). Measured only for parity: plans and estimates equal native's.
2. D2 with node-property estimates only. This affects node-scan predicates in LDBC and the typed
   workload.
3. D1 plus D2 for relationship properties. This is the `a01` step.

Each step is measured on AWS against the tree before it, in one session, interleaved, two rounds,
with the noise rule of change 135.2.1 D4. The cells are temporal `medium`
(`a01`–`a06` and their controls), the typed extend cell, the fan-out cell, and LDBC SF0.1 and SF1.
Native is measured on `a01` in the same session. A step without a win beyond noise is reverted.
Checksums must be equal in every cell.

### D6. Maintainer decisions (2026-11-18)

Both recommendations below were accepted on 2026-11-18: no run-time reordering in this change,
and no estimates for arithmetic expressions.

1. **Run-time reordering.** When a plan-time estimate is wrong or missing (parameters,
   expressions, correlated columns), a worker could reorder its stages from the pass rates it
   observes, as node scans already sample their predicates (native-node-scan "Scan predicates
   that keep most rows are sampled"). That is an execution choice from measured data, which K7
   (as narrowed by change 124.9) allows only on exact batch facts. Recommendation: leave it out of
   this change, and propose it only if the gate shows a query whose plan-time order is wrong by a
   large margin.
2. **Estimates for expressions.** `t.amount * 1.08 > 10000` could be estimated as a range on
   `amount` by inverting a monotone arithmetic over a literal. That would be a new formula with no
   native counterpart. Recommendation: not now; with D2 the window already runs first in `a01`.
