# Proposal

Depends on: 144-add-shortest-paths.

Status: deferred. Not in the order table since the 2026-10-31 replan; the graph-algorithm
layer, the graph layout view and the Valhalla spike wait for a maintainer decision. The
`Depends on` line above reflects the pre-replan order and is re-set when the change is
scheduled again.

## Why

Native variable-length paths, shortest paths, and the graph algorithms all run on one
frontier-based framework (`src/function/gds`): frontiers, morsel dispatch over CSR,
and per-node state. Building it once, under the memory manager, serves Cypher parity
(changes 111–114 and 136–144) and algorithms (changes 202–203).

## What Changes

- Frontier representations (dense bitmap and sparse list, switched by size), morsel
  dispatch over CSR node ranges, and per-node primitive state arrays. Everything is
  off-heap and leased from `EXECUTION`.
- Iteration control (convergence and max-iteration checks) with cancellation and
  bounded waits.
- No per-node or per-edge Java objects. Allocation budgets cover steady-state
  iterations.
- **Tests:** frontier switching, parallel BFS levels against a reference on small
  graphs, and cancellation.

## Non-goals

Exposing any Cypher feature or algorithm (changes 111–117 and 136–203).

## Capabilities

### New Capabilities
- `graph/gds-framework`: frontiers, morsels, state, and iteration control.

### Modified Capabilities
None.

## Impact

`graph` (gaining real content) and `processor`.
