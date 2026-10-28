# Proposal

Depends on: 72-add-projected-graphs.

## Why

PageRank and weakly connected components are the most-used algorithms of the upstream algorithm extension.

## What Changes

- `page_rank` and `weakly_connected_components` as table functions over projected
  graphs.
  - Parameters, defaults, and output schema match the upstream algorithm extension
    for the pinned version, as captured fixtures.
  - The implementation is primitive SoA over the change 69 framework.
- Results stream as normal query results, so they work with Arrow export, the TUI,
  and further Cypher.
- **Tests:** small graphs with known answers (unit), convergence tolerance, and
  compatibility captures.

## Non-goals

Other algorithms (change 74).

## Capabilities

### New Capabilities
- `graph/algorithms`: algorithm table functions.

### Modified Capabilities
None.

## Impact

`graph`, `function`.
