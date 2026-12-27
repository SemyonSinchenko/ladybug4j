# Proposal: COLLECT and graph values in lists

Status: draft stub from change 320 (2026-12-27), split from the original numeric-library stub;
scope to be designed.

## Why

`COLLECT` and graph values (nodes, relationships, paths) inside lists have no owner (legacy
changes 113-115).

## What Changes

- `COLLECT` over every value type, including `collect(DISTINCT)`.
- Node, relationship and path values as list elements, through the nested-value layout.

## Capabilities

### Modified Capabilities
- `function/nested`, `function/graph-values`, `processor/hash-aggregate`

## Impact

`function`, `processor`, `common` vectors.
