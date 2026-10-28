# Proposal

Depends on: 68-decide-wal-replay.

## Why

Native variable-length paths, shortest paths, and the graph algorithms all run on one
frontier-based framework (`src/function/gds`): frontiers, morsel dispatch over CSR,
and per-node state. Building it once, under the memory manager, serves Cypher parity
(changes 70–71) and algorithms (changes 73–74).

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

Exposing any Cypher feature or algorithm (changes 70–74).

## Capabilities

### New Capabilities
- `graph/gds-framework`: frontiers, morsels, state, and iteration control.

### Modified Capabilities
None.

## Impact

`graph` (gaining real content) and `processor`.
