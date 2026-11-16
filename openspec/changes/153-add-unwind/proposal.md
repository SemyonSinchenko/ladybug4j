# Proposal

Depends on: 115-add-with-clause.

## Why

`UNWIND` is a core read clause and a prerequisite for list-driven queries.

## What Changes

- `UNWIND` of literal and parameter lists over the supported element types, with the
  native unwind operator.
- `UNWIND` over list columns (change 109 lands first) and over list parameters (change 120).
- **Tests:** empty lists, null lists, nested `WITH`.

## Non-goals

Clauses outside this change.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `binder/query-binding`, `planner/logical-query`, `optimizer/graph-aware`, `processor/pipeline-runtime`.

## Impact

`binder`, `planner`, `optimizer`, `processor`.
