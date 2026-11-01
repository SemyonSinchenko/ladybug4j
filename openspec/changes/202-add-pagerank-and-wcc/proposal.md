# Proposal

Depends on: 201-add-projected-graphs.

Status: deferred. Not in the order table since the 2026-10-31 replan; the graph-algorithm
layer, the graph layout view and the Valhalla spike wait for a maintainer decision. The
`Depends on` line above reflects the pre-replan order and is re-set when the change is
scheduled again.

## Why

PageRank and weakly connected components are the most-used algorithms of the upstream algorithm extension.

## What Changes

- `page_rank` and `weakly_connected_components` as table functions over projected
  graphs.
  - Parameters, defaults, and output schema match the upstream algorithm extension
    for the pinned version, as captured fixtures.
  - The implementation is primitive SoA over the change 200 framework.
- Results stream as normal query results, so they work with Arrow export, the TUI,
  and further Cypher.
- **Tests:** small graphs with known answers (unit), convergence tolerance, and
  compatibility captures.

## Non-goals

Other algorithms (change 203).

## Capabilities

### New Capabilities
- `graph/algorithms`: algorithm table functions.

### Modified Capabilities
None.

## Impact

`graph`, `function`.
