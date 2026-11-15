# Proposal

Depends on: 136-run-fourth-performance-checkpoint (its predecessor in the order since the
maintainer put the runtime model first and the fixes of the 124.15 findings before it,
2026-11-15; spilling needs none of the temporal changes).

## Why

With a real budget, blocking state larger than memory must spill rather than fail.
Execution buffers are Arrow-owned and in the Arrow physical layout, and operator
state is off-heap SoA by contract. Arrow IPC is therefore a ready-made spill format:
no object serializer, and one reader/writer pair for every operator.

Upstream spills only bulk-load node groups (verified at `v0.22.1`: only in-memory chunked node groups register with the spiller, `chunked_node_group.cpp:747-774`),
so operator spilling is a disclosed Ladybug4j addition.

## What Changes

- **`SpillManager`** per database:
  - a spill directory (`--spill-dir`) and disk quota (`--max-spill`);
  - one subdirectory per query, deleted on close, failure or cancellation;
  - stale spill directories removed at open, using a name pattern that can never
    match database files;
  - no spill path may escape the spill root, which a test checks.
- **Writer:** writes `ArrowRecordBatch` messages built from Arrow-owned buffers
  through `MessageSerializer`, with no `VectorSchemaRoot` adaptation.
  - LZ4 frame compression from `arrow-compression`, which is pure Java.
  - Bytes are counted per operator.
- **Reader:** reads into buffers leased from `EXECUTION`.
  - Validates message lengths, buffer counts, offset monotonicity and validity tails,
    because spill files are hostile input after crashes or disk errors.
  - Checks a per-file checksum.
- **Protocol:** a denied reservation asks the query's spillable consumers to spill,
  largest first, before waiting. The protocol is cancellation-safe and bounded by
  timeouts.
- **Tests:**
  - round-trip of every supported type with nulls, slices and empty batches;
  - corrupt, truncated and over-quota files;
  - cleanup paths;
  - writer and reader allocation budgets.

## Non-goals

Operator spilling algorithms (changes 138–140); spilling across queries; ZSTD (it needs native zstd-jni).

## Capabilities

### New Capabilities
- `common/spill`: the spill directory, file format, validation, quota and protocol.

### Modified Capabilities
- `common/memory-manager`: reservations trigger spill requests.

## Impact

`common`, `main` (options), and the `arrow-compression` dependency (pinned).
