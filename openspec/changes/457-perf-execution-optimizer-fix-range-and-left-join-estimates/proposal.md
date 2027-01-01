# Proposal: Fix range and left-join estimates

Status: draft stub, from the audit of upstream LadybugDB issues against ladybug4j (2026-12-30). Toy
repros were run on a database built by native v0.22.1 and read by ladybug4j; not implemented;
unplaced. Consolidated on 2027-01-01: takes the DECIMAL range residual of the closed draft 431
(audit of change 411-4, 2026-12-29). 431's main point, scan predicate order under default
estimates, was overtaken by change 411-9, which orders scan predicates by measured time
(storage/provider-contract "Measured order of scan predicates"); its `<>` share exists for join
order as the opt-in `NotNullAndInequalityShares` (change 127).

## Why

`CardinalityEstimator` weaknesses ported from native (tree of 2027-01-01):

- #1859: range selectivity assumes values spread uniformly over the persisted [min, max]
  (262,140 rows age 18, one 0, one 100: `age > 18` estimated 82 % instead of about 0).
- #1461: `unwrapCast` (`CardinalityEstimator.java` line 734, "strips single-child functions whose
  name starts with CAST") strips rounding casts: `CAST(n.x AS INT64) >= 1` over DOUBLE x = i/110
  (100 rows) keeps 44, estimated about 1.
- #1458: `literalToDouble` (line 756) compares a timestamp literal with a DATE column's range in
  mixed units (days against microseconds): estimate 1 row (or all rows) for an actual 268 of 1,000.
- DECIMAL ranges with a cast literal (`t.amount < CAST(20000, DECIMAL(18, 2))`, temporal-medium
  q21/q23/q25/q27, types q49/q52/q63) get the default `0.1` in the scan pass estimates
  (storage/provider-contract "Scan predicate pass estimates"), not the share of the persisted range,
  although the comparison is with a folded literal. Since 411-9 this no longer decides the measured
  order, but the pass estimates still decide whether a scan owns its predicates ("Sampled and owned
  scan predicates": a default selectivity is no estimate).
- #1409: a LEFT join behind OPTIONAL MATCH is estimated from its selective build side, below its
  probe cardinality (`hashJoin`, line 1322: only mark joins keep the probe cardinality); on a
  400k-comment toy the planner then picks a primary-key lookup per comment.

## What Changes (candidate)

1. LEFT and COUNT joins estimate at least the probe cardinality (#1409).
2. Convert the literal to the column's unit before the range fraction (#1458); strip only
   order- and value-preserving casts, map the constant into the column domain for rounding casts
   (#1461). Share the unit conversion with item 3 of draft 456 (literal cast to the column's unit).
3. DECIMAL ordered comparisons with a folded literal use the range share in the scan pass estimates
   when the statistics carry the column's decimal `[min, max]`; measure whether owned/sampled
   decisions of the listed queries change and whether that pays.
4. For skew (#1859): per-node-group min/max fractions or a small sampled histogram with the planner
   statistics, measured on LDBC and LSQB before it becomes a default.

## Scope

optimizer/estimate (`CardinalityEstimator`, planner statistics), processor (`ScanPredicates` pass
estimates for item 3). 1 and 2 are small; 3 and 4 need an AWS gate.
