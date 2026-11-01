# Proposal

Depends on: 144-add-union-and-cross-product, 36-generalize-hash-table.

## Why

`EXISTS { … }` and `COUNT { … }` subqueries require mark and count joins.

## What Changes

- Mark join and count join, plus binder and planner support for `EXISTS` and `COUNT`
  subqueries with correlated variables, following native plan shapes.
- **Tests:** correlation, nesting, empty subqueries.

## Non-goals

Clauses outside this change.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `binder/query-binding`, `planner/logical-query`, `optimizer/graph-aware`, `processor/pipeline-runtime`.

## Impact

`binder`, `planner`, `optimizer`, `processor`.
