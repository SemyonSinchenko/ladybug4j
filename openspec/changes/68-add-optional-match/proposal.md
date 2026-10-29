# Proposal

Depends on: 67-add-unwind, 36-generalize-hash-table.

## Why

`OPTIONAL MATCH` needs left hash join on node IDs, which is a placeholder today.

## What Changes

- Left (outer) ID hash join with native null-extension semantics, plus the planner
  and optimizer paths for `OPTIONAL MATCH`.
- Adds the left probe to the shared hash-table core (change 36) and uses the
  spillable join from change 51.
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
