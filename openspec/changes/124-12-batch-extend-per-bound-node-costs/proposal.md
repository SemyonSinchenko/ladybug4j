# Proposal

Depends on: 124-11-stabilize-kernel-compilation (stable one-worker measurements);
124-10-run-second-performance-checkpoint (the fan-out ladder, its fit, the recordings).

## Why

Extend is the largest per-row gap of the engine and has not moved since change 124.1. The fan-out
ladder of change 124.10 separates it: Ladybug4j pays 610-860 ns per bound node against native's
56-64 ns (about 10x); the per-edge part is much closer. Typed extend queries are 9-11x native at every
scale. The 124.10 recordings (typed `medium` extend, interpreted) show why: each bound node runs a
whole output batch's protocol:

- `ScanRelTable` flattens its input and calls `RelTableScanState.init` with one bound node, so a
  degree-1 bucket emits one-row batches, although the scan state can pack many parents into one batch
  (`servedParents`, `prefixOffsets`, the existing "Multiple parents pack into one batch" scenario).
- Every batch calls `output.reset(0)`, and `ValueVector.resetForReuse()` fills each nullable vector's
  validity over its whole capacity (2,048 bits) whatever was written: 25 % of extend CPU
  (`Validity.fillRange`).
- Every batch allocates `VectorView` objects (`boundIds.view()`, `openWriteView`, `bound.view()`,
  publication checks): 98.7 % of extend's heap, 250-340 MB per execution and up to 2.6 GB for a
  two-hop count.
- Every batch also pays argument checks, decode setup, selection and base resets, packed-descriptor
  publication, a page-pin window, and `SelectionEdits.tupleCount` for the profile.

## What Changes

- **Reset proportional to the rows written:** a vector reset clears only the validity range written
  since the last reset; a never-written vector costs nothing.
- **No view object per call on the extend path:** views of a vector are reusable shells refilled on
  request; obtaining a view in steady state allocates nothing.
- **Cheap profile accounting:** `OUTPUT_ROWS` for a flat or single-domain chunk is computed without
  walking the chunk state; the full walk remains for factorized chunks.
- **Packed expansion from the operator:** `ScanRelTable` hands the scan state every selected bound
  node of an unflat bound chunk at once, so one output batch serves many bound nodes, each with its
  ordered parent slice. Flat bound chunks, optional-match null bound nodes, several relationship tables
  per bound table, semi-masks, and multiplicity keep their current semantics; per-table bound subsets
  are selections, not copies.
- **Allocation-budget and equivalence tests**, and a short AWS gate (at most 1 hour).

## Non-goals

- Generated extend kernels (change 134), recursive extend, or a new CSR decoder.
- Changing the order of produced rows relative to a row-by-row reference expansion of the same bound
  nodes.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `common/vector-memory`: reset cost proportional to written rows; reusable view shells.
- `processor/pipeline-runtime`: extend serves an unflat bound batch per call; no object per bound node.

## Impact

- `common` (`ValueVector.resetForReuse`, `DataChunk.reset`, `VectorView` reuse), `storage`
  (`RelTableScanState` init over a bound selection, its per-batch work), `processor`
  (`ScanRelTable` local state, `SelectionEdits.tupleCount` use, profile accounting).
- Tests: allocation budgets per bound node, flattened equivalence on LDBC fragments, typed extend and
  the fan-out ladder, optional-match and multi-table extend tests.
- `benchmark/harness/remote/checkpoint2.py`: profile `gate-124-12`.
- `openspec/README.md`: row 124.12.
