# Proposal

Depends on: 76-add-pagerank-and-wcc.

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
