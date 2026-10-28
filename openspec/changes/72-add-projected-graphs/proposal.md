# Proposal

Depends on: 71-add-shortest-paths.

## Why

Upstream's algorithm extension runs on projected graphs (`CALL project_graph(...)`). Projections are the unit of algorithm input and must live under the memory manager.

## What Changes

- A projected-graph catalog object, session-scoped, created and dropped by the native
  `CALL` forms.
- The projected CSR (and any filtered or renumbered view) is built from the native
  CSR into off-heap buffers in the `DERIVED` pool. It is evictable by rebuild and
  reported in `memoryStatus()`.
- Needs the table-function call path for `CALL`, which this change implements
  minimally for projection functions. General table functions come in change 79.
- **Tests:** projection lifecycle, filters, memory accounting, and eviction and
  rebuild.

## Non-goals

Algorithms (changes 73–74); a JGraphT adapter (parked).

## Capabilities

### New Capabilities
- `graph/projected-graph`: projection lifecycle and memory.

### Modified Capabilities
None.

## Impact

`graph`, `binder`, `processor`.
