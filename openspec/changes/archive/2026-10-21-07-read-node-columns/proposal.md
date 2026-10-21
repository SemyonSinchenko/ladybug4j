# Proposal

## Why

The benchmark requires projected, visibility-aware reads of millions of native node rows. Decoding whole tables or converting values to Java objects would erase Ladybug’s columnar advantages before query-specific execution begins.

## What Changes

- Implement native-shaped node table, node group, chunked group, column, column chunk, scan state, table scan state, and morsel contracts.
- Read dense internal node IDs and projected `INT64`, `DATE`, and metadata-required fixed-width columns from version-47 pages.
- Implement required compression decoders after source/fixture confirmation: uncompressed, constant, integer bit-packing, boolean bit-packing, and native null-mask inversion. Keep ALP and unrelated codecs behind descriptors/placeholders unless encountered in required fixtures.
- Implement UTF-8 string column dictionary/offset/data decoding into byte-oriented column views; do not instantiate Java `String` during scans. Stage 08 supplies predicates.
- Intersect committed visibility, deletes, pushed selections, and semi masks before avoidable property decoding. Transaction-local rows and update overlays remain placeholders for clean read-only files.
- Use node-group morsels and execution batches, decoding only referenced predicate/projection columns. Keep native page pins only for the required lifetime and copy only when native layout cannot safely back an execution view.
- Apply confirmed zone-map/min-max checks before decode and report pages/chunks/bytes skipped, read, decompressed, and copied.
- Validate chunk counts, page ranges, value counts, codec metadata, dictionary offsets, null lengths, and node-group geometry before publishing rows.
- Add native fixtures covering multiple groups, nulls, each required codec, strings crossing pages, deleted rows, all/partial projections, zone-map skips, semi-mask skips, and corrupt metadata.
- Keep write columns, local storage, checkpoint merging, nested columns, and arbitrary codecs as correctly placed placeholders.

Acceptance requires projected benchmark-table scans to match native results and counters to prove that unprojected and metadata-skipped columns are not decoded.

## Capabilities

### New Capabilities
- `storage/native-node-scan`: Projected, compressed, visibility-aware, morsel-driven reads of required version-47 node columns.

### Modified Capabilities
None.

## Impact

Implements native node storage scan behavior and codec subset on top of catalog/page/vector contracts. It supplies the principal source operator for query execution.
