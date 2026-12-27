# Proposal: Inner joins on value equality

Status: draft stub from change 321 (2026-12-27); scope to be designed.

## Why

Change 321 maps value-keyed `LEFT`, `MARK` and `COUNT` joins, but `MATCH (a:P), (b:Q) WHERE a.x =
b.x` still plans a cross product with a filter above it: the planner never builds an `INNER` hash
join on a value, and `PlanValidator` rejects one. On disconnected patterns joined by a property this
is quadratic. The value-keyed build and probe of change 321 already serve the execution side.

## What Changes

- Plan an equality conjunct between two disconnected query graphs as an `INNER` hash join on its
  value keys, costed against the cross product.
- Let the validator count the join condition as the applied conjunct for `INNER` joins too.
- Decide whether type-mismatched keys (`INT32 = INT64`) cast to the common type below the join.

## Capabilities

### Modified Capabilities
- `planner/logical-query`, `optimizer/rules`, `processor/id-hash-join`

## Impact

`planner`, `optimizer`, `processor`; benchmark queries joining on properties (318).
