# Proposal

Depends on: 94-add-node-and-rel-values, 35-1-mid-run-follow-ups.

## Why

Multi-part queries (`WITH`) are the most common construct missing; today the binder accepts only single-part `MATCH … RETURN`.

## What Changes

- On the multi-part binder and planner structure from change 35.1, binding, planning
  and optimization of `WITH` follow native behavior: projection
  scopes, aggregation and DISTINCT in `WITH`, and `WITH … WHERE`.
- Mapping onto the existing operators. Pipeline cuts happen only where the native
  plan has them.
- **Tests:** scoping errors with native messages (compatibility), plus unit tests for
  results.

## Non-goals

Clauses outside this change.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `binder/query-binding`, `planner/logical-query`, `optimizer/graph-aware`, `processor/pipeline-runtime`.

## Impact

`binder`, `planner`, `optimizer`, `processor`.
