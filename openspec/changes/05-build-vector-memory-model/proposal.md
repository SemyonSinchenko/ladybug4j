# Proposal

## Why

Ladybug’s execution semantics depend on vectors, shared selection state, flat/unflat groups, and reusable result storage. Java must preserve those concepts while using explicit off-heap ownership and buffers suitable for FFM, Arrow interop, and generated Vector API access.

## What Changes

- Implement native-shaped `ValueVector`, `DataChunk`, `DataChunkState`, `SelectionVector`, `ResultSet`, vector state, null/validity, auxiliary buffer, multiplicity, and factorization-domain contracts. `ValueVector` supplies the concept-level `ColumnView` role, `DataChunk` is one batch/row domain, and `ResultSet` groups chunks and factorization domains; do not introduce a second owning `Batch` hierarchy.
- Use configurable capacity with 2,048 as the compatibility default. Capacity is never embedded as a generated-code constant without a cache-key/version input.
- Store fixed-width values and UTF-8 bytes in little-endian off-heap buffers exposed through bounded `MemorySegment` views. Java objects are metadata; fixed-width paths allocate no object per row.
- Adopt Arrow validity polarity internally and invert native Ladybug null bits once at decode. Support contiguous `ALL`, ordered `INDEXED`, and `BITMASK` selections with explicit conversion/compaction costs.
- Implement one `MemoryOwner` and retainable `BufferLease` model for every allocation, including query, worker, reusable batch, sink, page pin, and client result lifetimes. Generated stages borrow and never own buffers. `MemoryOwner.close()` is idempotent, marks the owner closed to new leases, releases its root reference, and defers physical release until the final retained lease closes; scope-close diagnostics treat remaining non-result leases as leaks.
- Use Arrow-compatible physical data/offset/validity layouts directly inside native-shaped `ValueVector`s, not a private execution layout converted at API boundaries. Prove Arrow-owned buffer → bounded FFM view → Vector API → the same buffer and Arrow result view without copying for fixed-width data.
- Implement per-worker/pipeline pools for vector/result reuse, geometric growth under a memory governor, deterministic close, cross-thread retain, cancellation cleanup, and leak diagnostics.
- Carry factorization groups, flat/unflat state, multiplicity, and packed parent/child slice metadata as first-class state. Internal IDs are logically `(tableId, offset)`, decode native AoS bytes in `(offset, tableId)` order, and use named table-ID/offset struct-of-arrays execution buffers. Unsupported nested vectors have correct contracts and explicit placeholders.
- Instrument allocation, retain/release, high-water bytes, page pins, selection conversion, compaction, and copies by reason.
- Test tails, slices, misalignment, nulls, every selection form, close ordering, result transfer, cancellation, concurrency, reuse stress, and allocator return to baseline.

Acceptance requires zero fixed-width copies at Arrow/FFM/generated-stage boundaries, bounded repeated-batch allocation, and all native-shaped vector state invariants to hold under multi-worker tests.

## Capabilities

### New Capabilities
- `common/vector-memory`: Ladybug-shaped off-heap vectors, chunks, selections, factorization state, ownership, reuse, and Arrow-compatible boundary views.

### Modified Capabilities
None.

## Impact

Implements the common data model shared by storage scans, expression evaluation, physical operators, code generation, indexes, and results.
