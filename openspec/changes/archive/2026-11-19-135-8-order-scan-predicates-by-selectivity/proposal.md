# Proposal

Depends on: 135-2-add-extend-step-kernels (owned extend predicates, evaluated in stages);
135-2-1-cut-relationship-column-decode-cost (dense spans, survivor compaction). Requested by the
maintainer on 2026-11-18 from change 135.2.1's question D5.1.

## Why

A scan's predicates run in stages: each stage decodes the columns it reads at the rows still alive,
evaluates, and drops the rows that fail. Today the stage order is the order of the filters above
the scan, re-sorted only so that string predicates run last (`ScanPredicates.of`,
`ScanPredicates.java:40-61`). That order comes from filter pushdown, which ranks filters by
estimated output. But the estimator has no statistics for relationship properties: like native,
it reads ranges and distinct counts of node tables only (`CardinalityEstimator.java:462-472`, `:942`).
It also gives no estimate for timestamp literals, a non-goal of change 124 (design D9) that native
does not share (`cardinality_estimator.cpp:349-385`). So every conjunct over a relationship
property ties at `0.1`, and native's tie order decides.

In temporal `a01_window_sum_1pct` that order puts `t.amount * 1.08 > 10000` (54 % pass) before the
two `t.ts` comparisons (together 1 %). The extend therefore evaluates a decimal product at every
relationship and decodes `ts` at half of them as 2.2 million short runs (change 135.2.1 design D1,
findings 1 and 6). Owned predicates and node-scan predicates are error-free by construction
(native-node-scan "Scan predicates never change errors"), so their stage order cannot change a
result or an error. It is a free physical choice that the scan currently makes blindly.

## What Changes

- **Stage order by estimated pass fraction:** within a cost class (fixed-width before string, as
  now), a scan's predicate stages run in ascending estimated pass fraction. Ties keep application
  order. `EXPLAIN` keeps listing them in evaluation order.
- **One range per column:** the ordered comparisons of one column against folded literals are
  estimated together, as one interval (`ts >= a AND ts < b`). They run as adjacent stages, so the
  column decodes once.
- **Relationship property estimates:** pass fractions of conjuncts over relationship properties
  come from the relationship table's persisted column statistics (ranges and distinct counts per
  direction, `StorageMetadata.RelDirectionStorage.stats`). Where those are missing, they come from
  the column chunks' min and max (design D1). They feed only the stage order: logical estimates,
  join order and filter order stay native's, since native has no relationship property
  statistics.
- **Timestamp range estimates (native parity):** the estimator converts timestamp literals to
  their physical value, as native does, so range selectivity covers timestamp node properties too.
  This can change logical filter order to native's order.
- **Tests:** stage-order unit tests, differential tests against the application-order plan,
  updated `EXPLAIN` goldens, and native estimate parity for timestamp ranges.
- **Measurement:** an AWS gate against the change 135.2.1 tree in one session (temporal `medium`,
  typed extend, fan-out, LDBC SF0.1 and SF1), with native for `a01`. Each step is kept only with a
  measured win.

## Non-goals

- Reordering stages at run time from observed pass rates (design D6, declined by the maintainer on
  2026-11-18 unless the gate shows a badly misordered query).
- Estimates for arithmetic expressions such as `t.amount * 1.08 > 10000` (design D6).
- Relationship statistics in logical estimates or join order (native has none).
- Zone-map skipping in relationship scans (`RelTableScanState` has none; the extend's pushed
  hints stay unused). Window-bounded decode over time-ordered adjacency remains change 149.
- Predicates over bound-side values (change 145.1).

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `storage/native-node-scan`: "Scan predicates with late materialization" (stage order); new
  "Scan predicate pass estimates".
- `optimizer/graph-aware`: new "Timestamp range selectivity".

## Impact

`optimizer` (estimator, timestamp literals), `processor` (`ScanPredicates`, `PhysicalMapper`),
`main` (planner statistics collector: relationship column statistics), `storage` (read access to
relationship column statistics). Golden `EXPLAIN` and plan files whose predicate order changes.
