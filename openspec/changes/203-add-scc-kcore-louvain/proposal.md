# Proposal

Depends on: 202-add-pagerank-and-wcc.

Status: deferred. Not in the order table since the 2026-10-31 replan; the graph-algorithm
layer, the graph layout view and the Valhalla spike wait for a maintainer decision. The
`Depends on` line above reflects the pre-replan order and is re-set when the change is
scheduled again.

## Why

Strongly connected components, k-core, and Louvain complete the upstream algorithm set commonly used.

## What Changes

- `strongly_connected_components` (with native variants where they exist),
  `k_core_decomposition` and `louvain`, with upstream parameters and output schemas.
- Louvain's nondeterminism is documented; tests check modularity bounds and
  invariants rather than exact labels.
- **Tests:** known-answer unit graphs, invariants, and compatibility captures where
  deterministic.

## Non-goals

Algorithms not in the upstream extension.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `graph/algorithms`.

## Impact

`graph`.
