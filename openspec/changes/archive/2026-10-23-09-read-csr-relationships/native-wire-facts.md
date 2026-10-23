# Native wire facts for stage 09 (verified against git tag v0.21.1 of ladybug/)

All values little-endian, no alignment. These facts extend the stage-06 metadata notes
(`openspec/changes/archive/2026-10-19-06-read-catalog-and-metadata/native-wire-facts.md`) and the
stage-07 column notes (`openspec/changes/archive/2026-10-21-07-read-node-columns/native-wire-facts.md`)
with what directional CSR reads need. Sources, read with `git -C ladybug show v0.21.1:<path>`:

- `cmake/templates/system_config.h.in` (geometry constants; the built header substitutes the
  configured log2 values, which are 17 and 12 for the pinned release).
- `src/include/common/constants.h` (`StorageConstants::PACKED_CSR_DENSITY`, `RelDataDirection`).
- `src/storage/table/csr_chunked_node_group.cpp` and its header (header semantics, gaps,
  serialization frame).
- `src/storage/table/csr_node_group.cpp` and its header (scan order/packing, checkpoint compaction).
- `src/storage/table/rel_table.cpp` and `src/catalog/catalog_entry/rel_group_catalog_entry.cpp`
  (direction serialization, bound-node sorting).
- `src/storage/table/rel_table_data.cpp` and `src/storage/table/column.cpp` (relationship columns,
  internal-ID bodies).

## Geometry

- Page size 4096, `DEFAULT_VECTOR_CAPACITY` 2048, `NODE_GROUP_SIZE` `1 << 17` = 131,072,
  `CSR_LEAF_REGION_SIZE_LOG2 = min(10, NODE_GROUP_SIZE_LOG2 - 1)` = 10, so
  `CSR_LEAF_REGION_SIZE` = 1024 and a node group has 128 leaf regions.
- `PACKED_CSR_DENSITY = 0.8`; `PACKED_CSR_LEAF_HIGH_DENSITY`-style tuning is checkpoint-only.
- Checkpointed CSR data rows are NOT bounded by `NODE_GROUP_SIZE`: only the header has one value
  per node slot (at most 131,072). The relationship data chunked group may hold more rows than a
  node group through many segments; the node-table row cap does not apply.

## CSR header

- `ChunkedCSRHeader` holds two `UINT64` columns, `offset` and `length`, each with capacity
  `NODE_GROUP_SIZE` (but a checkpointed header may declare fewer values). Neither column has a
  null side-chunk (`requireNullColumn = false`). Header codecs are the ordinary column codecs;
  boolean/ALP header codecs are not produced and are rejected.
- `getStartCSROffset(node)` = `0` when `node == 0` or the header is empty, otherwise
  `offset[node - 1]`, clamped to `offset[numValues - 1]` for nodes past the header.
- `getEndCSROffset(node)` = `offset[node]`, clamped to `offset[numValues - 1]` for nodes past the
  header; `0` when the header is empty.
- `getCSRLength(node)` = `length[node]` for `node < numValues`, else `0`.
- `gap(node) = end(node) - start(node) - length(node)`. Gaps are only produced at the last node of
  each CSR leaf region: after a region the writer advances the next region's start by
  `ceil(lengthSum / 0.8) - lengthSum` rows, and then rewrites the region's last node offset to the
  padded region end. Gap rows are never reachable through `[start, start + length)`.
- `sanityCheck()` requires equal offset/length value counts, `offset[0] >= length[0]`, and for
  `i >= 1`: `offset[i - 1] + length[i] <= offset[i]`. It does not separately demand monotonic
  offsets, but the inequality implies it for valid lengths; readers must still validate every
  addressed window with checked arithmetic because corrupt files can violate it.
- Nodes beyond the header's value count have start = end = the last offset and zero length, so they
  are empty adjacency lists.

## Serialization frame

`NodeGroup::serialize` (CSR format) writes, in order:

1. `u64 nodeGroupIdx`.
2. `bool enableCompression`.
3. `u8 format` (`REGULAR=0`, `CSR=1`).
4. `bool hasCheckpointedData`.
5. When present, `ChunkedCSRNodeGroup::serialize`:
   - `ColumnChunk` csr header offset;
   - `ColumnChunk` csr header length;
   - `ChunkedNodeGroup::serialize`: `u64 numChunks`, one `ColumnChunk` per relationship data
     column, `u64 startRowIdx`, `bool hasVersionInfo`, optional `VersionInfo`.

`ColumnChunk` and nested `ColumnChunkData` frames are exactly the stage-06 layout. The CSR header
chunks are ordinary `ColumnChunk`s of `UINT64`; they are not wrapped in a `ChunkedNodeGroup`.

## Directions

- `RelDataDirection` is `u8`: `FWD = 0`, `BWD = 1`, `INVALID = 255`.
- The catalog's `storageDirection` (`ExtendDirection`: `FWD=0`, `BWD=1`, `BOTH=2`) maps to the
  materialized set: `FWD -> {FWD}`, `BWD -> {BWD}`, `BOTH -> {FWD, BWD}` in that order.
- `RelTable::serialize` writes `u64 nextRelOffset` and then only the `RelTableData` objects that
  exist, with no direction tag per record. The serializer order is `directedRelData`, built in
  `getRelDataDirections()` order. A one-direction table therefore serializes ONE direction record;
  the stage-06 reader's fixed FWD+BWD pair was correct only for the fixture corpus's `BOTH`
  tables. Deserialization consumes exactly `directedRelData.size()` records.
- A foreign/scan-function relationship group builds no `RelTableData`: the serialized direction
  set is empty (only `nextRelOffset`). Its storage format is not the native CSR layout.
- `RelDirectionUtils::getNbrTableID(direction, src, dst)` is `dst` for `FWD` and `src` for `BWD`.
  For a self-relationship the two collections still exist independently.

## Relationship data columns

- Column 0 is the implicit neighbor-ID column (`NBR_ID`); column 1 is the catalog `_ID` property.
  The catalog's `PropertyDefinitionCollection` starts at `nextColumnID = 1`, and the binder inserts
  `_ID` as the first relationship property definition, so `_ID`'s catalog column ID is 1 and user
  properties follow in property order.
- Columns 0 and 1 are `InternalIDColumn`s with logical `INTERNAL_ID` / physical 14. Their on-disk
  body is one `u64` node/relationship offset per row, compressed as `UINT64`
  (`getPhysicalTypeSize(INTERNAL_ID) = sizeof(offset_t)`); the two `u64`s of the in-memory
  `internalID_t` are NOT stored. The column carries one common table ID injected after decode:
  the neighbor table ID for column 0 and the relationship table ID for column 1.
- `InternalIDColumn` requests no null side-column.
- Other the relationship columns are ordinary columns whose types come from the catalog; the
  neighbor and `_ID` columns are not user null-able.

## Scan order, packing, and cursor

- `RelTable::initScanState` copies the bound batch's selected positions, sorts them by the bound
  node offset read from the bound internal-ID vector, and partitions them by
  `nodeGroupIdx = offset / NODE_GROUP_SIZE`. When the sorted order differs from the input selection
  order, the sorted positions are cached and used as the bound selection; the scan state's
  `nodeIDVector` selection keeps the caller's domain where possible.
- `CSRNodeGroupScanState::tryScanCachedTuplesPacked` walks the sorted bound parents in ascending
  offset order. It serves a parent's list `[start, start + length)` contiguously, skips zero-length
  parents (they get no parent entry), and packs children until the output capacity (2,048) is
  reached.
- The output selection is the packed child domain; `packedChildOffsets` starts at `0`, gets one
  entry per served parent (the running child count after that parent), and ends at the child count.
  A single served parent is reported flat with a `{0, childCount}` slice; several served parents are
  reported unflat with one position per served parent and one slice per parent.
- Duplicate bound node IDs at distinct selected positions are served once per occurrence.
- When a list is only partially served because the output is full, the parent cursor and the next
  relationship row are kept, so the following call resumes inside the same list before advancing to
  the next parent.
- A non-empty batch does not span node groups: `RelTableScanState::scanNext` returns as soon as a
  group produces rows, and the next call advances to the next group's positions.

## Checkpointed deletes and statistics

- A checkpoint recomputes each affected node's `length` by subtracting its persistent deletions,
  then rebuilds start offsets with packed-density gaps and rewrites region-end offsets. Deleted
  rows therefore leave the declared list range; surviving rows are compacted toward the list start.
- When every tuple in a node group is deleted the persistent chunked group is dropped
  (`hasCheckpointedData = false`), which is a valid empty group with zero data rows.
- With no region changes the checkpoint resets version/update info on the persistent group; new
  persistent groups are created from the old header/chunks with fresh version state. A clean
  checkpointed file therefore normally carries no deletion version records for CSR data, but the
  reader still applies `CommittedVisibility` when records survive (synthesized tests cover this).
- Relationship `TableStats.cardinality` is written as `0` even for populated directions and more
  generally "is not always up-to-date" (native `TableStats` comment). Header lengths and data
  geometry govern reads; statistics never add or remove rows.
- Gaps after the last list in a leaf region are padding, not rows; scans address only
  `[start, start + length)`.
