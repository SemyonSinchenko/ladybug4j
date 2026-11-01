# Proposal

Depends on: 143-add-optional-match.

## Why

`UNION`/`UNION ALL` and disconnected patterns (cross product) are core read constructs.

## What Changes

- `UNION ALL`, and `UNION` as DISTINCT over the union, reusing change 44.
- A cross-product operator for disconnected patterns, with bounded build-side memory
  from `EXECUTION`.
- **Tests:** column compatibility errors, empty sides, duplicates.

## Non-goals

Clauses outside this change.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `binder/query-binding`, `planner/logical-query`, `optimizer/graph-aware`, `processor/pipeline-runtime`.

## Impact

`binder`, `planner`, `optimizer`, `processor`.
