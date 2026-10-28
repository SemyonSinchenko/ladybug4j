# Proposal

Depends on: 64-add-unwind.

## Why

`OPTIONAL MATCH` needs left hash join on node IDs, which is a placeholder today.

## What Changes

- Left (outer) ID hash join with native null-extension semantics, plus the planner
  and optimizer paths for `OPTIONAL MATCH`.
- Uses the partitioned and spillable join from change 48.
- **Tests:** null extension, chained optional matches, `WHERE` inside optional
  patterns.

## Non-goals

Clauses outside this change.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `binder/query-binding`, `planner/logical-query`, `optimizer/graph-aware`, `processor/pipeline-runtime`.

## Impact

`binder`, `planner`, `optimizer`, `processor`.
