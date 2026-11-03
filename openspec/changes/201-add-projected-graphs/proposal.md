# Proposal

Depends on: 144-add-shortest-paths.

Status: deferred. Not in the order table since the 2026-10-31 replan; the graph-algorithm
layer, the graph layout view and the Valhalla spike wait for a maintainer decision. The
`Depends on` line above reflects the pre-replan order and is re-set when the change is
scheduled again.

## Why

Upstream's algorithm extension runs on projected graphs (`CALL project_graph(...)`). Projections are the unit of algorithm input and must live under the memory manager.

## What Changes

- A projected-graph catalog object, session-scoped, created and dropped by the native
  `CALL` forms.
- The projected CSR (and any filtered or renumbered view) is built from the native
  CSR into off-heap buffers in the `DERIVED` pool. It is evictable by rebuild and
  reported in `memoryStatus()`.
- Needs the table-function call path for `CALL`, which this change implements
  minimally for projection functions. General table functions come in change 151.
- **Tests:** projection lifecycle, filters, memory accounting, and eviction and
  rebuild.

## Non-goals

Algorithms (changes 202–203); a JGraphT adapter (parked).

## Capabilities

### New Capabilities
- `graph/projected-graph`: projection lifecycle and memory.

### Modified Capabilities
None.

## Impact

`graph`, `binder`, `processor`.
