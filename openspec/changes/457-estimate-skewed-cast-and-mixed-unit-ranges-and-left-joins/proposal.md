# Proposal: Estimate skewed, cast and mixed-unit ranges and left joins

Status: draft stub, from the audit of upstream LadybugDB issues against ladybug4j (2026-12-30). Toy repros were run on a database built by native v0.22.1 and read by ladybug4j; not implemented; unplaced.

## Why

`CardinalityEstimator` weaknesses ported from native:

- #1859: range selectivity assumes values spread uniformly over the persisted [min, max]
  (262,140 rows age 18, one 0, one 100: `age > 18` estimated 82 % instead of about 0).
- #1461: `unwrapCast` strips rounding casts: `CAST(n.x AS INT64) >= 1` over DOUBLE x = i/110
  (100 rows) keeps 44, estimated about 1.
- #1458: `literalToDouble` compares a timestamp literal with a DATE column's range in mixed units
  (days against microseconds): estimate 1 row (or all rows) for an actual 268 of 1,000.
- #1409: a LEFT join behind OPTIONAL MATCH is estimated from its selective build side, below its
  probe cardinality; on a 400k-comment toy the planner then picks a primary-key lookup per comment.

## What Changes (candidate)

1. LEFT and COUNT joins estimate at least the probe cardinality (#1409).
2. Convert the literal to the column's unit before the range fraction (#1458); strip only
   order- and value-preserving casts, map the constant into the column domain for rounding casts
   (#1461).
3. For skew (#1859): per-node-group min/max fractions or a small sampled histogram with the planner
   statistics, measured on LDBC and LSQB before it becomes a default.

## Scope

optimizer/estimate (`CardinalityEstimator`, planner statistics). Related to draft 431. 1 and 2 are small; 3 needs an AWS gate.
