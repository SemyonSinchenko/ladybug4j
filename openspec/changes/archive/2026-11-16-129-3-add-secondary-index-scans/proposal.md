# Proposal

Depends on: 127-fix-plan-and-access-paths (the native facts in
`fixtures/native-v49/provenance/plan-and-access-path-native-facts.md`);
129-2-keep-extend-pins-across-bound-batches (the tree its gate measures against).

## Why

Change 127 found that native `v0.22.1` starts 12 of the 15 analysed LDBC queries from a secondary
ART index scan. These include q01, q02, q04, q07, q09, q10, q13, q16, q18, q21, q25 and q29. On
each of these Ladybug4j scans and filters the whole table. The fact is verified at the tag:
`FilterPushDownOptimizer::visitScanNodeTableReplace` with `popSecondaryARTEqualityComparison`,
`filter_push_down_optimizer.cpp:216-329`. The LDBC dataset build declares six ART indexes:
`Place.name`, `Tag.name`, `Person.firstName`, `Person.lastName`, `Person.birthday` and
`Comment.length`.

Ladybug4j's storage already validates and traverses native ART indexes (`storage/indexes`:
"Native ART layout validation", "Native ART equality and range traversal"). It also looks up a
secondary key's visible offsets (`NodeTable.lookupSecondary`). The optimizer has the rule only as
a placeholder sub-rule of filter push-down. The physical `SecondaryIndexScan` is a `PLACEHOLDER`
contract, and `planner/logical-query` requires `SECONDARY_INDEX_SCAN` to fail through the
unsupported-plan entry. The maintainer authorized this change on 2026-11-15, as 127's
recommended follow-up.

## What Changes

- **Optimizer:** the native rewrite in filter push-down. It applies to a scan of one node table
  whose type is still a plain scan after the primary-key rewrites. The first equality conjunct
  between a non-primary-key property of the scanned node and a constant (a literal, a parameter,
  or a cast of one) is removed from the predicate set, if that property has a non-primary ART
  index. The scan becomes `SECONDARY_INDEX_SCAN` with the index name and the constant. Later
  equalities stay filters, as in native. Cardinality estimation is unchanged, as native's
  estimator keeps the node domain.
- **Physical operator:** `SecondaryIndexScan` evaluates the key once per execution. It looks up
  every visible offset through the index in ascending offset order, and emits the scan's
  properties for those rows in batches of at most one vector. The index mode follows
  `storage/indexes`: native ART when loadable, otherwise rebuilt or refused as that capability
  decides, reported in `EXPLAIN`.
- **Plans:** `EXPLAIN` and the plan goldens of the affected LDBC queries show the index scan.
  Results stay equal to native's on the LDBC regression set at SF0.1 and SF1.
- **Gate (at most one hour):** LDBC SF0.1 and SF1 at 1 and 4 workers, the 129.2 tree against
  HEAD.

## Non-goals

- Secondary range scans (native rewrites only equality); hash secondary indexes; index creation.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `optimizer/graph-aware`: the secondary-index rewrite of filter push-down.
- `planner/logical-query`: `SECONDARY_INDEX_SCAN` is a supported scan type.
- `processor/pipeline-runtime`: the secondary index scan operator.

## Impact

- `optimizer`, `planner` (logical scan type and validator), `processor` (mapper, operator, support
  entry), plan goldens, `support-matrix.json`, the kit's gate profile.
