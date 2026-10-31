# Proposal

Depends on: 73-add-variable-length-paths.

## Why

Shortest-path patterns (single, all-shortest, weighted) are part of native read parity and use the same framework.

## What Changes

- `SHORTEST`, `ALL SHORTEST` and weighted shortest-path variants, as supported by
  native `v0.22.1`, with native semantics for ties, unreachable targets and weight
  validation.
- **Tests:** unweighted and weighted graphs, ties, unreachable targets, negative or
  invalid weights (native error text).

## Non-goals

Graph algorithms and projected graphs (deferred).

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `binder/query-binding`, `processor/pipeline-runtime`.

## Impact

`binder`, `processor`, `graph`.
